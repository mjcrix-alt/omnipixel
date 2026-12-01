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
        // Classic Xposed API (compileOnly). LSPosed / Vector provide it at runtime.
        maven("https://api.xposed.info/")
    }
}

rootProject.name = "OmniPixel"
include(":app")
include(":stubs")
