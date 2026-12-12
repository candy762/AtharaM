/*
 * Root build file. Declares the Android Gradle plugin version for the
 * whole project; the app module below applies it without re-specifying
 * the version.
 */

plugins {
    alias(libs.plugins.android.application) apply false
    // Puts Kotlin 2.4.x on the build classpath (Haze 2.x is compiled with it).
    alias(libs.plugins.kotlin.compose) apply false
}
