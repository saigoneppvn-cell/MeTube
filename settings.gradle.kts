pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "MeTube"

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

include(":subtitle-core", ":app")
