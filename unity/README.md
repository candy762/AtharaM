# On-device 3D map (Unity, Android)

Open this folder in Unity 2022.3 LTS or newer using the **Built-in** render pipeline, then open any empty scene and press Play.
`MapController` bootstraps the camera, light, fog and tile streaming by itself.

**Android player settings:**
- Scripting backend: IL2CPP
- Target architecture: ARM64
- Minimum API level: 26 or higher
- Active Input Handling: Both
- Graphics API: Vulkan with GLES3 as fallback

**Data layout** (`Assets/StreamingAssets/map/`, or `<persistentDataPath>/map/`, which takes priority):
- `terrain/14/{x}/{y}.png`: Terrarium-encoded DEM, 256x256
- `buildings/14/{x}/{y}.geojson`: lon/lat polygons with `height`, `render_height` or `levels` properties

`python3 tools/make_demo_tiles.py` regenerates the synthetic demo data.

**Not done yet:**
- Building holes (courtyards) and roof shapes
- `min_height` for building parts
- PMTiles/MVT reading
- Satellite or style textures
- Terrain LOD and skirts between tiles
- Roads, water and labels
