plugins {
    kotlin("multiplatform") version "2.4.20"
    kotlin("plugin.compose") version "2.4.20"
}

val composeVersion = providers.gradleProperty("composeVersion").get()

kotlin {
    // ui-test's run loop code is darwinMain: the same on iOS and macOS, so the host runs it.
    macosArm64()
    sourceSets {
        macosTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.compose.ui:ui-test:$composeVersion")
            implementation("org.jetbrains.compose.runtime:runtime:$composeVersion")
        }
    }
}
