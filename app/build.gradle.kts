plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.vhyng.virtualengine"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "dev.vhyng.virtualengine"
        minSdk = 36
        targetSdk = 36
        versionCode = 1
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    sourceSets.named("main") {
        assets.srcDir(layout.buildDirectory.dir("generated/guestAssets").get().asFile)
    }
}

val guestAssetDir = layout.buildDirectory.dir("generated/guestAssets")

tasks.register<Copy>("copyGuestSdkDemo") {
    dependsOn(":guest:sdk-demo:assembleDebug")
    from(rootProject.file("guest/sdk-demo/build/outputs/apk/debug/sdk-demo-debug.apk"))
    into(guestAssetDir)
    rename { "guest-sdk-demo.apk" }
}

tasks.register<Copy>("copyGuestStandardActivity") {
    dependsOn(":guest:standard-activity:assembleDebug")
    from(rootProject.file("guest/standard-activity/build/outputs/apk/debug/standard-activity-debug.apk"))
    into(guestAssetDir)
    rename { "guest-standard-activity.apk" }
}

tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) {
        dependsOn("copyGuestSdkDemo", "copyGuestStandardActivity")
    }
}

dependencies {
    implementation(project(":android:engine-host"))
    implementation(project(":android:engine-runtime"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
}
