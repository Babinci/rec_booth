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
rootProject.name = "rec_booth"
include(":app")
// Emulator-test helper only: a tiny music player in two variants (allows playback capture / opts out). Never shipped.
include(":testplayer")
project(":testplayer").projectDir = file("tools/testplayer")
