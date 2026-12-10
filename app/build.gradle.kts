/*
 * Vulkan map skeleton. AGP 9 built-in Kotlin: do NOT apply the
 * org.jetbrains.kotlin.android plugin. No Compose, no AndroidX deps:
 * a plain Activity hosts a SurfaceView that the C++ renderer draws into.
 */
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "org.example.vkmap"
    compileSdk = 37
    ndkVersion = "28.2.13676358"   // pinned: CI writes glslc.dir for exactly this NDK

    defaultConfig {
        applicationId = "org.example.vkmap"
        minSdk = 30            // Vulkan 1.1 is guaranteed on API 30+ devices that declare it
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"

        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // GLSL in src/main/shaders/ is compiled to SPIR-V by AGP (NDK's glslc)
    // and packaged as assets/shaders/<name>.spv, e.g. shaders/terrain.vert.spv
    buildFeatures { shaders = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_21) }
}
