pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "virtual-engine"

include(
    ":app",
    ":android:engine-api",
    ":android:engine-host",
    ":android:engine-runtime",
    ":guest:sdk-demo",
    ":guest:standard-activity",
)
