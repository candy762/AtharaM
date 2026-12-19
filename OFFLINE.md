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

## Building display (Buildings.kt, and tweakStyle() in assets/map/index.html)
One definition for all buildings: real height from `render_height` (base from `render_min_height`, `hide_3d` stays flat),
solid opaque cool gray that darkens with height (#DDE2E8 low -> #B4BEC9 towers; edit `TONES`), shaded walls via vertical
gradient, soft contact shadow on the ground, flat light-gray footprints below zoom 14, and a gray underlay that hides roof
glitches. Extrusions stay on at every zoom. Indoor mode still hides every layer whose id contains "building".

## Add my business (OwnerBuildings.kt, OwnerCapture.kt)
Button "Add my business" (bottom-left of the map). Step 1: trace the outline by tapping corners on the map (view goes flat and
close) or by standing at a corner and tapping "I'm at a corner" (refused when GPS accuracy is worse than 25 m). Needs 3+
corners, 6 m2 to 30,000 m2, no self-crossing. Step 2: name, category, storeys (3 m each), roof (flat / gabled / hip, drawn as
stacked shrinking slabs), entrance (snaps to the outline), with a live 3D preview in the normal building style.
Save puts a business pin at the entrance (else the centre) and keeps the building in SharedPreferences `owner_buildings`
(this phone only; every record has `verified=false` and `source` so a future sync + business-badge check can use the same format).
Tap a saved building to Edit or Delete. Imported buildings fully inside the traced outline (grown by 2.5 m) are hidden with the
style `within` filter in `Buildings.hideWithin`; if a renderer rejects that filter the imported shape just stays visible.
Not built yet: dragging corners, GPS averaging, AR walk-around, photo/video reconstruction, sync, verification.

## Radar scan (ScanScreen.kt, ScanGeometry.kt)
Step 1 of "Add my business" has "Scan surroundings (radar)": full-screen camera (CameraX) + radar. Stand still, aim the crosshair at the
BOTTOM of a wall and press "Mark wall base" for each visible corner of a building, in order; aim at the roof edge and press "Mark roofline"
for the height; "Finish building" closes it. Turn 360 degrees (the radar ring fills as you look around) or do one building at a time.
Maths: distance = phone height / tan(depression angle) (crosshair at least 2 degrees below the horizon, so under 45 m), direction = compass + magnetic
declination, wall height = phone height + distance x tan(elevation). Hidden sides are guessed by a back edge pushed away from you.
Everything comes back as proposals (confidence High/Medium/Low from distance, GPS accuracy, compass, measured height). The owner picks
per shape: "This is mine" (loads it into the outline tool), "Add nearby" (saved as unverified "Nearby building"), or "Discard".
Not wired: ARCore depth (`DepthSource` hook exists, unused) and the AI wall detector (marking is manual for now). Needs CAMERA permission.
