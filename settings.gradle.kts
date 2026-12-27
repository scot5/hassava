pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "hassava"
include(":core")
include(":cli")
include(":apps:android")
include(":apps:wear")
include(":apps:vad")
