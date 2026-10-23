import org.gradle.api.GradleException
import org.gradle.api.tasks.Exec

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.vhyng.virtualengine.host"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        minSdk = 36
        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":android:engine-api"))
    implementation(project(":android:engine-runtime"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.apksig)
    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
}

val cargoExecutable = File(System.getProperty("user.home"), ".cargo/bin/cargo")
val ndkRevision = "28.2.13676358"

fun androidSdkDir(): File {
    val local = rootProject.file("local.properties")
    if (local.exists()) {
        val line = local.readLines().firstOrNull { it.startsWith("sdk.dir=") }
        if (line != null) {
            return File(line.substringAfter("sdk.dir=").trim())
        }
    }
    val env = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    if (!env.isNullOrBlank()) {
        return File(env)
    }
    throw GradleException("未配置 Android SDK。请在 local.properties 设置 sdk.dir，或设置 ANDROID_HOME。")
}

val rustJniLibsDir = layout.projectDirectory.dir("src/main/jniLibs").asFile

tasks.register<Exec>("buildRustAndroid") {
    group = "build"
    description = "用 NDK r28 为 arm64-v8a 构建 libvirtual_engine.so。"
    workingDir = rootProject.file("rust")
    val outputDir = rustJniLibsDir
    inputs.files(
        fileTree(rootProject.file("rust")) {
            include("**/Cargo.toml", "**/Cargo.lock", "**/*.rs", "**/.cargo/config.toml")
            exclude("target/**")
        },
    )
    outputs.dir(outputDir)
    val ndkDir = File(androidSdkDir(), "ndk/$ndkRevision")
    environment("ANDROID_NDK_HOME", ndkDir.absolutePath)
    environment("ANDROID_NDK_ROOT", ndkDir.absolutePath)
    environment("NDK_HOME", ndkDir.absolutePath)
    doFirst {
        val cargoNdk = File(cargoExecutable.parentFile, "cargo-ndk")
        if (!cargoExecutable.isFile || !cargoNdk.isFile) {
            throw GradleException("未找到 cargo 或 cargo-ndk。请安装 Rust，并执行 cargo install cargo-ndk。")
        }
        if (!ndkDir.isDirectory) {
            throw GradleException("未找到 NDK ${ndkDir.absolutePath}")
        }
    }
    // NDK r28 的 sysroot 最高到 API 35。应用仍 targetSdk 36；这个库不使用 API 36 符号。
    commandLine(
        cargoExecutable.absolutePath,
        "ndk",
        "--target",
        "arm64-v8a",
        "--platform",
        "35",
        "--output-dir",
        outputDir.absolutePath,
        "build",
        "--release",
        "--package",
        "engine-jni",
    )
}

tasks.register<Exec>("cargoBuildHostJni") {
    group = "verification"
    description = "为当前开发机构建宿主 JNI 库，供往返检查使用。"
    workingDir = rootProject.file("rust")
    commandLine(cargoExecutable.absolutePath, "build", "--package", "engine-jni")
}

val hostJniClasses = layout.buildDirectory.dir("hostJniCheck")
val hostJavac = File(System.getProperty("java.home"), "bin/javac").absolutePath
val hostJava = File(System.getProperty("java.home"), "bin/java").absolutePath

tasks.register<Exec>("compileHostJniCheck") {
    dependsOn("cargoBuildHostJni")
    val classes = hostJniClasses.get().asFile
    doFirst { classes.mkdirs() }
    commandLine(
        hostJavac,
        "-encoding",
        "UTF-8",
        "-d",
        classes.absolutePath,
        file("src/main/java/dev/vhyng/virtualengine/host/NativeEngine.java").absolutePath,
        file("src/main/java/dev/vhyng/virtualengine/host/NativeEngineException.java").absolutePath,
        file("src/hostJniCheck/java/dev/vhyng/virtualengine/host/HostJniCheck.java").absolutePath,
    )
}

tasks.register<Exec>("verifyHostJni") {
    group = "verification"
    description = "在开发机 JVM 上验证 Java 与 Rust 的握手和错误往返。"
    dependsOn("compileHostJniCheck")
    val classes = hostJniClasses.get().asFile
    val rustLib = rootProject.file("rust/target/debug")
    commandLine(
        hostJava,
        "-Djava.library.path=${rustLib.absolutePath}",
        "-cp",
        classes.absolutePath,
        "dev.vhyng.virtualengine.host.HostJniCheck",
    )
}

tasks.named("buildRustAndroid") {
    mustRunAfter("cargoBuildHostJni")
}

tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("JniLibFolders")) {
        dependsOn("buildRustAndroid")
    }
}

tasks.named("check").configure {
    dependsOn("verifyHostJni")
}
