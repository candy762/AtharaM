# Suggested buildings (Overture, built in CI)

`scripts/build_missing_buildings.py` (run by the CI workflow) writes `app/src/main/assets/map/data/missing-buildings.pmtiles`:
Overture building footprints that have **no OpenStreetMap source** (Microsoft / Google / Esri detections).

- Shown on both screens: WebView map (`index.html`, `addSuggestedBuildings`) and native map (`Suggested.kt`), zoom 15+.
- Colour = source dataset (Google teal, Microsoft purple, Esri pink, other violet).
- Opacity = `score` (0..1): detector confidence (0.5 if unknown) + 0.15 per additional dataset listing the same building.
- Tile properties: `src`, `score`, `n` (datasets), `conf`, `h`, `floors`, `id`.
- Native MapLibre reads PMTiles from a file, so `Suggested.prepare()` copies the asset to `filesDir/suggested/` once
  (again when its size changes).
- Data is ODbL (Overture / Microsoft / Google). Show credits somewhere in the app: "Suggested buildings © Overture Maps
  Foundation, Microsoft, Google (ODbL)". The WebView map shows this automatically; the native map does not yet.
- Not yet compiled or run on a device. If the native layer stays empty, check logcat for PMTiles / source errors.
