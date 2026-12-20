# Outdoor footprint capture (Scan button)

Users stand **outside**, aim the camera at where a wall meets the ground, and tap each corner. Each tap becomes
latitude/longitude. Taps can also measure building height. Result is saved on the device and drawn on the map
(orange buildings, blue parking, green paths, purple other). Tap a captured shape on the map for its card (Zoom/Delete).

## How a tap becomes a coordinate (CaptureGeo.kt)
1. GPS fix (smoothed) = where the phone is. Rotation-vector sensor (smoothed) = where it points.
2. Tap pixel -> ray (using the lens field of view read from Camera2) -> world ray via the rotation matrix.
3. Intersect the ray with the ground plane `phone height` below the phone (default 1.5 m, adjustable).
4. East/north offset from the GPS fix -> lat/lon.
Height: tap the wall base (gives horizontal distance r), then the roofline: `h = phoneHeight + r * tan(elevation)`.
"Square up" snaps near-90 degree walls and rebuilds corners from the wall lines (needs 4+ corners).

## Expected accuracy (this is a physics limit, not a bug)
Error = GPS + range (tilt error is amplified at shallow angles) + lateral (compass). Typical, 3 m GPS, 4 deg compass:
5 m away +-3 m, 10 m +-4 m, 20 m +-8 m, 40 m +-28 m. The UI shows the estimate per capture. Stand close (under ~10 m),
use open sky, and calibrate the compass (figure 8) when asked. Taps below 3 degrees under the horizon or beyond 40 m are rejected.
Better accuracy needs an external RTK GNSS receiver or ARCore Geospatial/Depth (see "Next steps").

## Privacy
Camera frames are processed in memory only. Stored/exported data is just the polygon + attributes
(`CaptureStore.toGeoJson`: id, name, kind, accuracy, height, source="camera").

## Files
- `CaptureGeo.kt`: geometry (ray -> ground, projection, error model, square-up) and Canny edge/mono rendering
- `CaptureStore.kt`: Capture model, JSON storage (`files/user_captures.json`), MapLibre layers (`UserCaptures`)
- `CaptureScreen.kt`: CameraX screen, sensors, tap handling, save dialog
- `tools/geo_check.py`: Python port of the math used to verify it (run `python3 tools/geo_check.py`)

## Next steps
Backend upload + multi-capture verification; ARCore Geospatial for ~1 m outdoor pose; ARCore Depth for measured
(not assumed) ground distance; RTK Bluetooth input; point-cloud/wireframe views.
