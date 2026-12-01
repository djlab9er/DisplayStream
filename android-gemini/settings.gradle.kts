pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google(); mavenCentral()
        // Google Home APIs SDK, checked out from the private djlab9er/home-sdk repo by CI.
        maven { url = uri("home-sdk/m2") }
    }
}
rootProject.name = "GeminiGlasses"
include(":app")
