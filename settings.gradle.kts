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
    ":fixtures:package-visibility",
)
