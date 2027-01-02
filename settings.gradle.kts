pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Google's copy of Maven Central, asked first: Maven Central limits how often one address may ask (HTTP 429),
        // and CI's shared runners reach that. Maven Central then answers only for what the copy does not have yet.
        // (Gradle goes on to the next repository when a file is missing, not when a repository fails.)
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "GoogleMavenCentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    @Suppress("UnstableApiUsage")
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // As above: Google's copy first, for Maven Central's limit
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "GoogleMavenCentralMirror" }
        mavenCentral()
    }
}

rootProject.name = "chaya"
include(":app")
