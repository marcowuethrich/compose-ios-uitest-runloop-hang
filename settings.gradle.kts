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
        maven("https://maven.pkg.jetbrains.space/public/p/compose/dev")
        mavenLocal()
    }
}
rootProject.name = "compose-ios-uitest-runloop-hang"
include(":snippet")
