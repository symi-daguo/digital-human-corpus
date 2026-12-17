plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.symi.digitalhuman.runtime"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.symi.digitalhuman.runtime"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        // 只发 arm64：rootfs 与 proot 都是 aarch64
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    // 让 libproot.so 落地到 nativeLibraryDir —— ProotLauncher 要用 ProcessBuilder
    // 直接 exec 这个文件，不是 System.loadLibrary，所以必须是真实文件。
    // AGP 8+ 不允许在 Manifest 里写 extractNativeLibs，改用这个开关。
    packaging {
        jniLibs { useLegacyPackaging = true }
    }

    // rootfs 压缩包不参与 aapt 压缩（否则 APK 内会再压一遍，安装慢且无收益）
    androidResources {
        noCompress += listOf("bin", "xz", "teb")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
}

dependencies {
    implementation(libs.core.ktx)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
}
