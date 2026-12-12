# Embedding Unity in the Kotlin app (Unity as a Library)

1. Unity: File > Build Settings > Android, tick **Export Project**, IL2CPP, ARM64 only, then Export into `./unityExport/`.
   This gives `unityExport/unityLibrary/` (plus a launcher module you can ignore).
2. Copy `unityExport/unityLibrary` to `./unityLibrary` (repo root). `settings.gradle.kts` and `app/build.gradle.kts` pick it up automatically when it exists.
3. Unity 2022.3 LTS is assumed (`UnityPlayer` is a `FrameLayout`). Unity 6 wraps the player differently: use `UnityPlayerForActivityOrService`.

Risk: your project uses AGP 9.2 and Kotlin 2.1, and Unity's exported library targets older Gradle/AGP. If `:unityLibrary` fails to sync,
the usual fixes are bumping `compileSdk` in its `build.gradle`, or temporarily dropping the app to AGP 8.x. I could not test this here.

Region packs: zip with `region.json` {"name","lat","lon"}, `terrain/14/{x}/{y}.png`, `buildings/14/{x}/{y}.geojson`.
`RegionManager` unpacks to `<externalFilesDir>/map/`, which Unity reads first (persistentDataPath).

## Already wired in this repo
- `settings.gradle.kts` includes `:unityLibrary` only if the folder exists.
- `app/build.gradle.kts` then adds the dependency, the arm64 ABI filter and `app/src/unity/kotlin` (the Unity host Kotlin files).
- `AndroidManifest.xml` declares `UnityMapActivity`.
- You only need to start it: `startActivity(Intent(this, Class.forName("org.example.test.UnityMapActivity")))` or a direct reference once the library exists.
- CI note: the workflow installs NDK 28.2; the exported IL2CPP project compiles native code with Gradle, so match the NDK version Unity tells you to use.
