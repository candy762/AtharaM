import java.net.URI

/*
 * App module. Uses Jetpack Compose for UI.
 *
 * No separate org.jetbrains.kotlin.android plugin is applied: AGP 9's
 * built-in Kotlin support handles Kotlin sources automatically, and
 * errors out if that plugin is applied alongside it. The Compose
 * compiler, however, is a distinct Kotlin compiler plugin
 * (org.jetbrains.kotlin.plugin.compose) and must still be applied
 * explicitly, pinned to a Kotlin version compatible with AGP 9's
 * bundled Kotlin compiler.
 */

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "org.example.test"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.example.test"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    buildFeatures {
        compose = true
    }

    // Suggested-buildings tiles (assets/map/data/*.pmtiles) are read with HTTP Range requests,
    // which needs the asset stored uncompressed in the APK.
    androidResources {
        noCompress += "pmtiles"
        noCompress += "onnx" // bundled models (assets/models): stored as-is, so the APK size = the model size
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.maplibre.android)
    implementation(libs.androidx.webkit)
    implementation(libs.jts.core) // polygon overlap / cut-out when an outline is saved (FootprintFit.kt)
    implementation(libs.onnxruntime.android) // on-device building-outline detector (Footprints.kt)
    debugImplementation(libs.androidx.ui.tooling)
}

// ---------------------------------------------------------------- offline map libraries
// The glTF map page runs entirely from assets/map/lib (no CDN at runtime). Fetch them once:
//   gradle fetchOfflineAssets      (Android Studio: Gradle panel > app > Tasks > offline)
val offlineLibDir = layout.projectDirectory.dir("src/main/assets/map/lib")
val offlineLibs = mapOf(
    "maplibre-gl@4.7.1/dist/maplibre-gl.js" to "maplibre-gl.js",
    "maplibre-gl@4.7.1/dist/maplibre-gl.css" to "maplibre-gl.css",
    "pmtiles@3.2.0/dist/pmtiles.js" to "pmtiles.js",
    "three@0.160.0/build/three.module.js" to "three/build/three.module.js",
    "three@0.160.0/examples/jsm/loaders/GLTFLoader.js" to "three/examples/jsm/loaders/GLTFLoader.js",
    "three@0.160.0/examples/jsm/loaders/DRACOLoader.js" to "three/examples/jsm/loaders/DRACOLoader.js",
    "three@0.160.0/examples/jsm/utils/BufferGeometryUtils.js" to "three/examples/jsm/utils/BufferGeometryUtils.js",
    "three@0.160.0/examples/jsm/utils/SkeletonUtils.js" to "three/examples/jsm/utils/SkeletonUtils.js",
    "three@0.160.0/examples/jsm/environments/RoomEnvironment.js" to "three/examples/jsm/environments/RoomEnvironment.js",
    "three@0.160.0/examples/jsm/libs/meshopt_decoder.module.js" to "three/examples/jsm/libs/meshopt_decoder.module.js",
    "three@0.160.0/examples/jsm/libs/draco/gltf/draco_decoder.js" to "three/examples/jsm/libs/draco/gltf/draco_decoder.js",
    "three@0.160.0/examples/jsm/libs/draco/gltf/draco_decoder.wasm" to "three/examples/jsm/libs/draco/gltf/draco_decoder.wasm",
    "three@0.160.0/examples/jsm/libs/draco/gltf/draco_wasm_wrapper.js" to "three/examples/jsm/libs/draco/gltf/draco_wasm_wrapper.js",
)

tasks.register("fetchOfflineAssets") {
    group = "offline"
    description = "Downloads maplibre-gl, three.js and the glTF decoders into assets/map/lib (needs internet once)."
    val libs = offlineLibs
    val dir = offlineLibDir.asFile
    doLast {
        libs.forEach { (src, dest) ->
            val out = File(dir, dest)
            out.parentFile.mkdirs()
            URI("https://cdn.jsdelivr.net/npm/$src").toURL().openStream().use { input ->
                out.outputStream().use { input.copyTo(it) }
            }
            println("fetched $dest")
        }
    }
}

val checkOfflineAssets by tasks.registering {
    val marker = offlineLibDir.file("three/build/three.module.js").asFile
    doLast {
        if (!marker.exists()) {
            throw GradleException("Offline map libraries are missing. Run: gradle fetchOfflineAssets (once, with internet).")
        }
    }
}
tasks.configureEach { if (name == "preBuild") dependsOn(checkOfflineAssets) }
