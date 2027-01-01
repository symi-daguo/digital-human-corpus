plugins {
    alias(libs.plugins.android.application)
    // 不声明 org.jetbrains.kotlin.android：AGP 9 内置 Kotlin，
    // 重复声明会报 "Cannot add extension with name 'kotlin'"。
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// 发布签名配置（不入库）：keystore.properties 存在则启用，缺失时回退 debug 签名
val keystoreProps: Map<String, String> = rootProject.file("keystore.properties").let { f ->
    if (!f.exists()) emptyMap()
    else f.readLines()
        .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
        .mapNotNull { line ->
            val i = line.indexOf('=')
            if (i > 0) line.substring(0, i).trim() to line.substring(i + 1).trim() else null
        }
        .toMap()
}

// 出厂默认服务端主机（**不入库**）：与 keystore.properties 同一套路。
// 内网地址属于「本机部署事实」——写进仓库既会随网络变化而失效，也没有必要外泄。
// 读取 app/dh.properties 的 defaultMacHost；文件缺失时退回空串，空串在
// MacClient / GuardService 里都是被显式处理的（提示「还没填 Mac IP 地址」），
// 不会静默失败。字段含义见 app/dh.properties.example。
val dhProps: Map<String, String> = rootProject.file("dh.properties").let { f ->
    if (!f.exists()) emptyMap()
    else f.readLines()
        .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
        .mapNotNull { line ->
            val i = line.indexOf('=')
            if (i > 0) line.substring(0, i).trim() to line.substring(i + 1).trim() else null
        }
        .toMap()
}
val defaultMacHost: String = dhProps["defaultMacHost"].orEmpty().replace("\"", "")

android {
    namespace = "com.symi.digitalhuman"
    // Compose BOM 2026.12.00 起要求 API 37.1+；AGP 9.5 用小版本 DSL 指定 37.2
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.symi.digitalhuman"
        // 28 = Android 9。面向低端机顶盒/电视盒（Android 9、2GB 内存级别）向下兼容；
        // 代码侧已用 lintRelease 验证：minSdk=28 时 NewApi 类问题为 0。
        // ⚠️ 改这一行后必须重新构建：release 开 isMinifyEnabled 时 R8 会按 minSdk
        // 折叠 SDK_INT 判断，拿 minSdk=29 编出的包在 Android 9 上会 NoSuchMethodError。
        minSdk = 28
        // 刻意保持 36：Play 强制要求为 36，升到 37 会引入 Android 17 行为变更，
        // 属于独立变更，不与本次工具链升级混做。
        targetSdk = 36
        // versionCode 每次发新包必须 +1（同签名可覆盖安装、不丢数据）。
        // 三路审查（ponytail / UI-UX / 技术栈）修复 + 依赖升级。
        // 手机上已装 versionCode=115（旧仓 1.3.50），新包必须更大才能覆盖安装；
        // 从新仓 0.0.x 重新从 2 起算会导致降级——Room 无降级迁移时 App 起不来。
        versionCode = 161
        versionName = "0.4.1"
        // 出厂默认服务端地址：取自不入库的 dh.properties（见文件顶部说明），
        // 缺文件时为空串 —— 仓库里不出现任何内网/公网地址字面量。
        // 发布包默认地址强制为空：绝不把构建机 dh.properties 里的内网 IP 编译进 release APK。
        buildConfigField("String", "DEFAULT_MAC_HOST", "\"\"")
    }

    // 发布签名：keystore.properties 存在则用它；不存在回退 debug 签名
    // （保证他人 clone 仓库后仍能构建，密钥与密码文件均不入库）
    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getValue("storeFile"))
                storePassword = keystoreProps.getValue("storePassword")
                keyAlias = keystoreProps.getValue("keyAlias")
                keyPassword = keystoreProps.getValue("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            buildConfigField("String", "DEFAULT_MAC_HOST", "\"\"")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    // ABI 拆分默认只出 arm64-v8a（当前主流真机与 arm64 模拟器通用），避免每次构建额外产出
    // universal / x86_64 / armv7 三个包把构建目录撑到 1.4GB。需要其它架构时显式传：
    //   ./gradlew :app:assembleRelease -PabiFilters=arm64-v8a,x86_64 -PuniversalApk=true
    val abiList = (project.findProperty("abiFilters") as String? ?: "arm64-v8a")
        .split(",").map { it.trim() }.filter { it.isNotEmpty() }
    val universalEnabled = (project.findProperty("universalApk") as String?)?.toBoolean() ?: false
    splits {
        abi {
            isEnable = true
            reset()
            include(*abiList.toTypedArray())
            isUniversalApk = universalEnabled
        }
    }

    // 双保险：即便有人把模型分片误放进 assets，打包时也强制排除，防止重复打包体积翻倍。
    packaging {
        resources {
            excludes += "**/*.b64part*"
        }
    }

    // 0.4.0：基础包只内置轻量流式 ASR；SenseVoice / 声纹改为手机端按需下载的增强包，
    // 因此不再在 preBuild 强制要求 assets 下存在 speaker_ecapa.onnx（缺失时 VoiceprintEngine 自动降级）。
    val lightAsrFiles = listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt")
        .map { layout.projectDirectory.file("src/main/assets/asr_light/$it").asFile }
    tasks.preBuild.configure {
        doLast {
            lightAsrFiles.forEach { f ->
                if (!f.isFile || f.length() == 0L) {
                    throw GradleException(
                        "缺少轻量 ASR 资源 src/main/assets/asr_light/${f.name}，请从 k2-fsa/sherpa-onnx 的 streaming-zipformer-zh-14M-2023-02-23-mobile 包恢复"
                    )
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        // 纯 JVM 单测直接跑 MacClient/OkHttp：android.util.Log 等桩方法返回默认值，不抛未 mock 异常
        unitTests.isReturnDefaultValues = true
    }
    // SenseVoice 228MB 模型若被 aapt 压缩，首次加载要解压到内存，慢且爆内存
    androidResources {
        noCompress += listOf("onnx", "bin")
    }

    // 清洗用强改写 prompt 作为静态 asset 放在 src/main/assets/clean_strong_v1.txt

    packaging {
        resources.excludes += "META-INF/{AL2.0,LGPL2.1}"
    }
}

// AGP 9 内置 Kotlin 后，android.kotlinOptions{} 已移除，改用 kotlin.compilerOptions{}
kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation(platform(libs.compose.bom))

    // Compose UI（版本全部由 BOM 决定）
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    // 响应式布局（WindowSizeClass：手机/平板/横屏自适应）
    implementation(libs.compose.material3.windowsize)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.navigation.compose)
    debugImplementation(libs.compose.ui.tooling)

    // Data
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.datastore.preferences)
    implementation(libs.serialization.json)

    // Work & service
    implementation(libs.work.runtime.ktx)
    implementation(libs.core.ktx)
    implementation(libs.core.splashscreen)

    // Network
    implementation(libs.okhttp)

    // 本地 HTTP 服务（契约 P1：127.0.0.1:8089，OpenAI 兼容 + 业务 API，需 TLS）
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.cors)
    implementation(libs.okhttp.logging.interceptor)

    // VAD（sherpa-onnx 提供 Silero VAD Kotlin API；官方以 GitHub Releases AAR 分发）
    implementation(files("libs/sherpa-onnx-android.aar"))

    // Test
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    androidTestImplementation(libs.androidx.junit)
}
