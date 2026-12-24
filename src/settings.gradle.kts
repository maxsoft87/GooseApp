pluginManagement {
    repositories {
        // maven.google.com доступен даже там, где dl.google.com cut off по IPv6.
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "goose-mobile"

include(":acp")
include(":app")
