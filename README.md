# VkMap – Vulkan terrain skeleton (Milestone 1)

Standalone Android project (AGP 9.2, Kotlin built-in, NDK/CMake, Vulkan 1.1). Mirrors the
Gradle setup of your `mPa` project, but has no Compose/MapLibre so the renderer stays isolated.

## What works (by design)
- Vulkan init on a `SurfaceView` (instance, surface, device, swapchain, depth, render pass, 2 frames in flight)
- Swapchain recreation on resize / out-of-date
- Procedural terrain (257x257 grid, 20 km) with normals, height/slope/sea shading
- Orbit camera: 1-finger pan, pinch zoom, twist rotate, 2-finger vertical drag tilt
- GLSL compiled by AGP -> `assets/shaders/*.spv`

## Status: NOT yet compiled on a device
Written without access to the Android SDK/NDK. Camera/terrain math was host-tested; the Vulkan
code is unverified. Expect small fixes on first build. Run on a real device (emulator Vulkan is flaky)
and watch `adb logcat -s VkMap`.

## Layout
    app/src/main/kotlin/.../VkMapView.kt   gestures + JNI declarations
    app/src/main/cpp/vk_renderer.*         all Vulkan code
    app/src/main/cpp/camera.h              orbit camera + gesture math
    app/src/main/cpp/terrain.*             HeightSource interface + mesh builder
    app/src/main/shaders/terrain.{vert,frag}

## Extension points for the next milestones
| Goal | Where |
|---|---|
| Real DEM tiles | implement `HeightSource` (terrain.h); keep `ProceduralHeight` as sub-resolution detail |
| LOD / tile streaming | replace the single mesh in `Renderer::uploadTerrain` with a tile quadtree |
| Terrain-following camera target | `OrbitCamera::target.y` (camera.h) |
| Buildings / roads (OSM) | new pipeline + instanced draw in `Renderer::record` |
| Fiction layer toggle | separate render pass/pipeline, skipped when toggled off |
| Labels | SDF text pass (biggest unknown) |

## Known shortcuts (TODO)
- Host-visible vertex/index memory, no staging buffer or allocator (use VMA)
- Portrait-locked; no swapchain pre-rotation
- No validation layers packaged; back-face culling off
- If AGP rejects `buildFeatures { shaders = true }`, compile the GLSL with the NDK's `glslc`
  and put the `.spv` files in `app/src/main/assets/shaders/`

## Build note (AGP 9)
AGP 9 requires `glslc.dir` in `local.properties` to compile shaders. Locally add, e.g.:

    glslc.dir=/path/to/Android/sdk/ndk/28.2.13676358/shader-tools/<linux-x86_64|darwin-x86_64|windows-x86_64>

CI does this in the "Install NDK and point AGP at glslc" step (see build21.yaml).
