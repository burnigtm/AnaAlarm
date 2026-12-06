pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Google's Maven Central mirror first: GitHub runners get HTTP 429 from Maven Central.
        // Artifacts the mirror lacks (404) still resolve from mavenCentral(); checksums are verified
        // against gradle/verification-metadata.xml either way.
        maven("https://maven-central.storage-download.googleapis.com/maven2") { name = "MavenCentralMirror" }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Google's Maven Central mirror first: GitHub runners get HTTP 429 from Maven Central.
        // Artifacts the mirror lacks (404) still resolve from mavenCentral(); checksums are verified
        // against gradle/verification-metadata.xml either way.
        maven("https://maven-central.storage-download.googleapis.com/maven2") { name = "MavenCentralMirror" }
        mavenCentral()
    }
}
rootProject.name = "AnaAlarm"
include(":app")
