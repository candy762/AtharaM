# Transit terminals (jeepney / tricycle / UV Express)

Files: `Transit.kt` (data, layers, route loading), `TransitCard.kt` (bottom card), small hooks in
`MainActivity.kt`, `Pins3D.kt` (`Detail.setTransitPins`) and `PinImages.kt` (4 new pin categories + glyphs).

What the user sees
- Zoom 14+: each terminal's lot is shaded (yellow = jeepney, green = tricycle, violet = UV Express,
  pink = other terminal). Lighter shading = OSM only had a point, so the lot is an approximate 22 m circle.
- Zoom 15+: a pin (with a vehicle glyph) on every terminal. It uses the existing 3D pin + tilt-on-select.
- Tap a pin: the lot gets a white outline, a card opens, and every OSM route that passes the terminal is drawn
  as a coloured line with its stops. Tap a route chip to focus it (others dim); "Show all" re-fits the camera.
- Tricycle terminals have no fixed routes: a dashed ~1 km service zone is drawn instead (`TRICYCLE_ZONE_RADIUS_M`).
- Tap empty map or Close: route is cleared.

Data (all live from OpenStreetMap via Overpass, same mirrors as `Detail`)
- Terminals: `amenity=bus_station`, `public_transport=station` + bus/share_taxi/minibus=yes, `amenity=taxi` (generic), and
  anything (e.g. `amenity=parking`) whose NAME mentions tricycle / trike / TODA / jeep / PUJ / UV Express / terminal
  (buildings, shops and airport terminals excluded).
- A status label under the search bar says what the search is doing ("Zoom in…", "N terminals in view",
  "No terminals are mapped in OpenStreetMap here", "Couldn't load terminal data").
- Type is guessed from name/operator/description keywords; a bare `amenity=taxi` is a generic (pink) terminal.
- Routes: `type=route` relations with `route=share_taxi|bus|minibus|trolleybus` that have a stop or road within
  120 m of the terminal (`ROUTE_SEARCH_RADIUS_M`). Both directions of one `ref` are merged into one chip.
  Because it matches roads too, a route that merely passes the terminal can appear; tighten the radius if noisy.

Needs internet (Overpass). Not yet compiled or run on a device.

## Bundling the data (recommended: offline, instant, no Overpass at runtime)
1. `python3 tools/fetch_ph_transit.py --bbox 14.35,120.90,14.80,121.20`  (Metro Manila test; drop `--bbox` for the whole country)
2. It writes `app/src/main/assets/map/transit/transit_ph.json` (terminals + the routes that pass each one).
3. Rebuild. If that file exists the app uses it and never calls Overpass for terminals or routes; the status label
   then reads "N terminals in view". If the file is missing the app falls back to live Overpass as before.
Re-run the script whenever you want fresher OSM data. Data (c) OpenStreetMap contributors, ODbL: keep the attribution.

## GitHub Actions
`build21.yaml` downloads the data before `./gradlew check`, so it is packed into the APK. It is cached per ISO week
(and per area), so most runs skip the download; if a refresh fails, the last cached copy is used; if there is none,
the build still succeeds and the app uses live Overpass. Run the workflow manually to choose the area (`all` = Philippines).

CI default area: Western Visayas (bbox 9.0,121.8,12.2,123.6: Panay, Guimaras, Negros Occidental; a rectangle, so it also catches edges of Negros Oriental).

## Pin icons
Jeepney and tricycle pins use the icons in `tools/icons/` (white, drawn on the coloured pin disc). To change one,
replace the PNG (dark icon on transparent background) and run `python3 tools/make_pin_icons.py` (needs Pillow); it
regenerates `PinIcons.kt`. UV and generic terminals still use the built-in vector glyphs.

## Nearest terminal buttons
Bottom-left: "Nearest jeepney" and "Nearest tricycle". They measure from the CENTRE OF THE SCREEN (camera target), not GPS.
Tap: the camera flies to that terminal and its card opens (distance from map centre shown). Tap again while a card is
open (after Close, or via a pin) to get the next nearest. "Jeepney" searches jeepney + generic terminals (many PH
jeepney terminals are plain amenity=bus_station); "Tricycle" searches tricycle terminals only. Buttons hide while a card is open.
In live (no bundled file) mode only terminals already loaded around the view are searched.
