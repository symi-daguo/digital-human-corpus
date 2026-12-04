# keep sherpa-onnx JNI（实际包名为 com.k2fsa.sherpa.onnx）
-keep class com.k2fsa.sherpa.onnx.** { *; }

# Ktor 3.x：io.ktor.util.debug.IntellijIdeaDebugDetector 引用 JVM 专属类
# （java.lang.management.ManagementFactory），Android 上不存在，R8 会报 Missing class。
# 只影响调试检测逻辑，不影响运行时。
-dontwarn java.lang.management.**
-dontwarn io.ktor.util.debug.**
-dontwarn io.ktor.server.cio.**
-keep class io.ktor.** { *; }
-keep class kotlinx.coroutines.** { *; }
# kotlinx.serialization 的 @Serializable 类需要保留
-keepclassmembers class **$$serializer { *; }
-keepclasseswithmembers class * { kotlinx.serialization.KSerializer serializer(...); }

# Ktor 3.x 在 Android 上的已知 Missing class（都只影响 JVM 专属的调试/热重载逻辑）
# - com.sun.nio.file.SensitivityWatchEventModifier：ReloadingZipFileSystem（开发期热重载）
# - java.lang.management.ManagementFactory：IntellijIdeaDebugDetector
# - 其余 com.sun.* / jdk.* 只在 JVM 上存在
-dontwarn com.sun.**
-dontwarn jdk.**
-dontwarn sun.**
-dontwarn javax.**
-dontwarn org.slf4j.**
-dontwarn io.ktor.**
