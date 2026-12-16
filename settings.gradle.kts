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

rootProject.name = "AstrBotMobile"

// Architecture (docs: docs/architecture/architecture.md):
// app -> feature-* -> core-runtime -> core-storage / core-config / core-logging -> core-model
// feature-* modules must never depend on each other.
include(":app")
include(":core-model")
include(":core-logging")
include(":core-storage")
include(":core-config")
include(":core-runtime")
include(":core-design")
include(":feature-home")
include(":feature-qq")
include(":feature-astrbot")
include(":feature-desktop")
include(":feature-settings")
