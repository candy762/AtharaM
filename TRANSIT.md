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
- Terminals: `amenity=bus_station`, `public_transport=station` + bus/share_taxi/minibus=yes, `amenity=taxi`, and
  anything (e.g. `amenity=parking`) whose NAME mentions tricycle / trike / TODA / jeep / PUJ / UV Express / terminal
  (buildings, shops and airport terminals excluded).
- A status label under the search bar says what the search is doing ("Zoom in…", "N terminals in view",
  "No terminals are mapped in OpenStreetMap here", "Couldn't load terminal data").
- Type is guessed from name/operator/description keywords; a bare `amenity=taxi` is treated as a tricycle stand.
- Routes: `type=route` relations with `route=share_taxi|bus|minibus|trolleybus` that have a stop or road within
  120 m of the terminal (`ROUTE_SEARCH_RADIUS_M`). Both directions of one `ref` are merged into one chip.
  Because it matches roads too, a route that merely passes the terminal can appear; tighten the radius if noisy.

Needs internet (Overpass). Not yet compiled or run on a device.
