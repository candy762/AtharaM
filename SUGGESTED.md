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

## Default area and cross-check (Western Visayas)
- Default tile area is Western Visayas (`121.45,9.00,123.70,12.05`: Panay, Guimaras, Negros Occidental). Override with `FOOTPRINT_BBOX` / the workflow input.
  Check the APK size after the first CI run; if it is too large, narrow the bbox, raise `--min-confidence`, or use `--datasets google,microsoft`.
- Tiles now carry `srcs`: every dataset listing the building (G Google, M Microsoft, E Esri, X other). `missing-buildings.meta.json` (bbox) is read by
  `Suggested.covers()` so the app knows where its data applies.
- When an outline is saved, `FootprintFit` counts independent sources that show a building where it was drawn: OpenStreetMap (OSM overlay or the
  OSM-derived basemap, counted once) + each of Google / Microsoft / Esri from these tiles. A source agrees when its building covers >= 50% of the smaller shape.
  0 sources -> warning "may be new or may not exist"; 1 -> "a second source would make it more reliable"; 2+ -> no warning.
  Outside the tiles' area only OSM can be checked; the label says so. Warnings never block. Result is stored on the pin (`outlineSeen`) and shown on the card.
- Limits: the OSM overlay needs internet (offline, only the basemap counts); tippecanoe's `--drop-densest-as-needed` can drop buildings in very dense
  tiles, which would show as "not found"; imagery behind Microsoft/Google data can be years old, so "no source" means "needs a look", not "fake".
