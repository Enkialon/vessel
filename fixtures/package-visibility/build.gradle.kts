plugins { alias(libs.plugins.android.application) }

android {
    namespace = "org.example.packagevisibilityfixture"
    compileSdk = 36
    defaultConfig {
        applicationId = "org.example.packagevisibilityfixture"
        minSdk = 36
        targetSdk = 36
        versionCode = 7
        versionName = "fixture-7"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
