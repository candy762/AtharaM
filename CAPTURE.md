# Outdoor footprint scan (Scan button)

Users stand **outside** and walk around the area pointing the camera at buildings. The app finds building outlines on
its own, draws them live on a mini map and on the camera wireframe, and at the end shows a **Review** list: the outlines
the user confirms are saved together on the device and drawn on the map (orange buildings, blue parking, green paths,
purple other). Tap a captured shape on the map for its card (Zoom/Delete). There are no manual corner taps any more.

## How an outline is found
1. GPS fix (smoothed) = where the phone is. Rotation-vector sensor (smoothed) = where it points.
2. Each camera frame: Canny edges -> in every image column the highest edge that lies on the ground is a candidate
   **wall base** (ray -> ground plane `phone height` below the phone, default 1.5 m, adjustable). It is kept only if
   edges rise at least 2.5 m above it (a wall, not bare ground).
3. Wall-base points go into 0.5 m world cells. A cell counts after it was seen in 4+ different frames. Touching cells
   (gaps up to 2 m) form a cluster = one building (`AutoFootprint.kt`).
4. A cluster becomes a rectangle: the hull-edge angle whose rectangle sides carry most of the points wins (so two visible
   walls give the whole building), smallest area breaks ties. Height = median roofline height of the cluster.
   Under 3 m thin (one wall seen so far) = **partial**: drawn grey/dashed, cannot be saved until more is seen.
5. Review: untick or Discard outlines, then Save. Discarded or saved areas are not proposed again in this scan.

## Expected accuracy (this is a physics limit, not a bug)
Error = GPS + range (tilt error is amplified at shallow angles) + lateral (compass). Typical, 3 m GPS, 4 deg compass:
5 m away +-3 m, 10 m +-4 m, 20 m +-8 m, 40 m +-28 m. The UI shows the estimate per capture. Stand close (under ~10 m),
use open sky, and calibrate the compass (figure 8) when asked. Points below 3 degrees under the horizon or beyond 40 m are rejected.
Better accuracy needs an external RTK GNSS receiver or ARCore Geospatial/Depth (see "Next steps").

## 3D wireframe view (WireScan.kt)
The scan screen shows no camera picture: it draws a white-on-black 3D wireframe of the surroundings plus a 2 m ground grid
(brighter every 10 m). Per frame: Canny edges -> traced chains -> straight segments (Douglas-Peucker) -> lifted to 3D.
Pixels below the horizon hit the ground plane; pixels above it are placed on a vertical wall at the distance of the highest
ground edge in the same image column (the wall base). Depth = min(ground range, wall range); segments across a depth jump
(>35%) are dropped. Segments live in a world-fixed ENU frame (origin = first GPS fix), are de-duplicated on a 0.4 m grid
and kept in a 9000-segment ring buffer, so turning around builds a 360 degree scan. "Clear scan" resets it; it is also
reset whenever the screen opens or closes. Depth is inferred (no LiDAR/ARCore Depth): rough beyond ~15 m, wrong for
sloped or curved surfaces, and the cloud shifts with GPS error if you walk.
The detected buildings are drawn on top as orange boxes (grey if partial).

### Noise control (clean architectural look)
- Frames taken while the phone turns faster than ~3 degrees per frame are skipped (motion blur, sensor lag).
- Canny: two blur passes, high threshold = top 4% of gradients but never below a fixed floor (110), low = high/2,
  and edge fragments under 12 pixels are removed.
- Only chains of 10+ pixels and straight pieces of 8+ pixels are lifted to 3D; world segments under 1.2 m are dropped.
- Segments must be vertical or horizontal in the world; they are snapped exactly vertical/horizontal. Diagonals are dropped.
- A segment is only drawn after it reappeared in the same 1 m cell in 3 frames (positions are averaged).
- Tuning knobs: `NOISE_FLOOR`, `MIN_COMPONENT` (CaptureGeo.kt); `CONFIRM_HITS`, `MIN_SEG_M`, `COS_MAX_TURN` (WireScan.kt).

## Privacy
Camera frames are processed in memory only (and are no longer even displayed). Stored/exported data is just the polygon + attributes
(`CaptureStore.toGeoJson`: id, name, kind, accuracy, height, source="camera").

## Files
- `CaptureGeo.kt`: geometry (ray -> ground, projection, error model, square-up) and the Canny edge/grayscale frame input
- `WireScan.kt`: 3D wireframe (edges lifted to 3D, accumulated 360 degree scan) and wall-base extraction
- `AutoFootprint.kt`: clusters wall-base points into building rectangles, camera overlay, conversion to `Capture`
- `CaptureStore.kt`: Capture model, JSON storage (`files/user_captures.json`), MapLibre layers (`UserCaptures`)
- `CaptureScreen.kt`: CameraX screen, sensors, wireframe + mini map, review dialog
- `tools/geo_check.py`: Python port of the math used to verify it (run `python3 tools/geo_check.py`)

## Known limits of the automatic outlines
Only walls whose base is visible and has an edge are found; trees, cars, fences and shadows can create false outlines
(use Review to discard them). Unseen sides are assumed rectangular, so L-shaped or curved buildings come out as a
rectangle. The mini map is a plan view (no map tiles). If you walk, GPS error shifts earlier evidence a little.

## Next steps
Backend upload + multi-capture verification; ARCore Geospatial for ~1 m outdoor pose; ARCore Depth for measured
(not assumed) ground distance; RTK Bluetooth input; point-cloud/wireframe views.
