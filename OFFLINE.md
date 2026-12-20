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

## Pins on the native screen (Pins3D.kt, PinImages.kt)
Places (POIs) are the basemap style's own POI layers, so the style's collision rules and zoom thresholds decide
what shows, as before. `PoiPins.restyle` only swaps each icon for the category pin (light teardrop, coloured
centre disc, white glyph) and colours the name to match. Dropped pins, OSM entrances (zoom 18+) and parking points
use a separate symbol layer. Footprints, paths and parking areas are flat layers from live Overpass data.
Pins are images drawn at runtime and always face the camera (native MapLibre can't tilt textured 3D models).
Unknown POI classes fall back to a gray "other" pin; edit `PoiPins.CLASSES` to map more.

## Pin select animation (PinAnim.kt)
Tapping a pin tilts it in 3D (perspective lean, hinged at the tip, small spring + lift); tap it again or the empty
map to tilt it back. Frames are pre-rendered per selection and swapped on an overlay layer. Taps do nothing else.
Tune `TILT_X`, `TILT_Y`, `LIFT`, `FRAMES`, `FRAME_MS` in PinAnim.kt.
While selected, the pin keeps a gentle idle sway (`SWAY_*` in PinAnim.kt), about 14 frames/s on one overlay feature.

## Map palette (MapPalette.kt, and applyPalette() in assets/map/index.html)
Slate-blue highways/arterials, white local streets with light-gray borders, light-cyan water, mint parks,
cool off-white background and land blocks. Applied on top of Liberty by matching layer ids / source-layers;
edit the colour constants at the top of either file.

## Place sheet (PlaceSheet.kt)
Selecting a pin opens a light bottom sheet (about keyboard height, rounded top corners, X at the top right) with a
picture, the name, a plain-language category and the distance from you. The picture is a category illustration; when
online it is replaced by a photo if the place's OpenStreetMap entry has an `image` or `wikimedia_commons` tag
(looked up by name via Overpass; no photo or no internet just keeps the illustration). The X, tapping the empty map,
or tapping the selected pin again closes the sheet and un-selects the pin. Transit terminals keep their own card.
Pins you dropped also show "Remove this pin". Height: `PlaceSheetSpec.heightDp`.

## Building polygons / pin footprints (Footprints.kt)
The pin button under the my-location button opens the footprint tool: tap points, **Done** closes the shape, then drag
points, tap a midpoint (○) to add one, select a point and **Remove point**, drag the black dot to move the whole polygon,
Undo/Redo. Tapping an OSM building outline (zoom 16+) copies it into the editor; tapping a saved polygon re-opens it.
Each polygon stores name, business name, type (building / infrastructure), floors and height (height wins; floors x 3.2 m)
and is extruded in 3D when it has a height. Polygons are saved locally (SharedPreferences key `footprints`, JSON).

### Walk mode (GPS corners)
In the footprint tool, **Walk mode** starts GPS: walk to each corner and tap **Mark corner**. Each corner stores latitude,
longitude, accuracy (± m), UTC timestamp, altitude and fixes averaged (currently 1: the current fix is taken as is).
The path you walk is drawn as a blue guide line (not saved). GPS corners have a blue ring; select one to see its data.
Dragging a corner or moving the polygon clears that corner's GPS metadata. Saved format: ring entries are
`[lat, lon]` or `[lat, lon, accuracyM, timeMs, altitudeM, fixes]`.
