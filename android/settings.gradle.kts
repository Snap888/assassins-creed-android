pluginManagement {
    repositories {
        google()
        // Google-hosted mirror of Maven Central avoids intermittent 429 rate limits
        // from repo.maven.apache.org in clean-room CI runners.
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Prefer the Google-hosted Central mirror; retain Maven Central as fallback.
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
    }
}
rootProject.name = "AssassinsCreedRecomp"
include(":app")
