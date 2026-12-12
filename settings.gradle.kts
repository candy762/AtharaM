/*
 * Root settings file. Updated to add the repositories AGP needs
 * (Google's Maven repo for the Android Gradle plugin + AndroidX artifacts).
 */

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

rootProject.name = "test"
include("app")

// Unity as a Library: export from Unity into ./unityLibrary (see docs/UNITY_INTEGRATION.md). Absent = app builds without Unity.
if (file("unityLibrary").exists()) include(":unityLibrary")
