plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.vhyng.virtualengine.runtime"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        minSdk = 36
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":android:engine-api"))
    implementation(libs.apk.parser)
    implementation(libs.hidden.api.bypass)
    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
}
