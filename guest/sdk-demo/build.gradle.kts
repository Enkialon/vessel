plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.vhyng.guest.demo"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.vhyng.guest.demo"
        minSdk = 36
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly(project(":android:engine-runtime"))
}
