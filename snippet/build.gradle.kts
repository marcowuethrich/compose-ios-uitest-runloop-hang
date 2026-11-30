// The plain Kotlin/Native snippet from the issue: no Compose at all.
plugins {
    kotlin("multiplatform")
}

kotlin {
    macosArm64 {
        binaries.executable {
            entryPoint = "main"
            baseName = "repro"
        }
    }
}
