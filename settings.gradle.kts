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

rootProject.name = "vos"

include(":actuator", ":session", ":vtb-sdk", ":ipc")

// Test fixtures (debug only): eval/fixtures/<name>.
include(":fixture-auth", ":fixture-vtb")
project(":fixture-auth").projectDir = file("eval/fixtures/auth")
project(":fixture-vtb").projectDir = file("eval/fixtures/vtb")
