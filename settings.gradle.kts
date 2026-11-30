pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
        // For COMPOSE_VERSION set to a dev build, or to a local build published with publishToMavenLocal.
        maven("https://packages.jetbrains.team/maven/p/cmp/dev")
        mavenLocal()
    }
}
rootProject.name = "compose-ios-uitest-runloop-hang"
include(":snippet")
