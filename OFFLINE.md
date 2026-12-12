# Offline setup

1. **Libraries (once, needs internet):** `gradle fetchOfflineAssets`
   (Android Studio: Gradle panel > app > Tasks > offline). Builds fail with a clear message until this is done.
2. **Models:** bundled demo models are in `app/src/main/assets/map/models/`. Extra models can be pushed to the
   device at `<app files dir>/offline/models/*.glb` and referenced as `/offline/models/x.glb` in the catalog.
3. **Offline basemap:** put these in `<app files dir>/offline/` (e.g. via `adb push` or an in-app downloader):
   - `style.json`: MapLibre style; its vector source must be
     `pmtiles://https://appassets.androidplatform.net/offline/<area>.pmtiles`
   - `<area>.pmtiles`: vector tile archive for your region
   - glyphs/sprite referenced by the style, e.g. `/offline/fonts/{fontstack}/{range}.pbf`, `/offline/sprite`
   Without these the page falls back to the online OpenFreeMap style.

Model compression: Meshopt (recommended) and Draco are both decoded locally; KTX2 textures are not supported yet.

## Detail overlay (live OSM / Overpass)
At street level (zoom 16+) the map page fetches building footprints, entrances, pedestrian paths and parking
areas from Overpass (per z16 tile, around the camera) and draws them on top of the basemap. This needs internet,
even when an offline basemap is installed; offline it simply shows "OSM detail unavailable" and retries.
Tune `DETAIL` in `assets/map/index.html` (min zoom, mirrors, concurrency, cache size). With no saved camera the
page opens at the user's location at zoom 17 (needs location permission); otherwise it restores the last camera.

## 3D pins on the native screen (Pins3D.kt)
Basemap POIs, entrances and parking points are drawn as upright 3D pins on the native map; footprints, paths and
parking areas are drawn flat (zoom 16+), all from live Overpass data (internet needed for the OSM part; POI pins
come from the basemap tiles). Native MapLibre cannot render glTF, so the pin is a stack of extruded discs that
follows the outline measured from the supplied pin image. Tune sizes/colours in `Detail` / `Pin3D`.
