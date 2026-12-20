# Building outlines under dropped pins (auto-detected from imagery)

Every dropped pin gets a building outline that stays on the map (teal fill + line, just under the pin symbols).
Code: `Footprints.kt`. The outline is stored on the pin (`Pin.outline`, "lon,lat;lon,lat;...") in SharedPreferences.

**Status: not compiled or run on a device.** The polygon geometry (trace / simplify / snap to right angles) was prototyped
and checked on synthetic masks; the model and imagery parts need a first run on a phone.

## Order of sources
1. The map's own building under the pin (OSM detail overlay, Overture suggested buildings, then the basemap's building layer) is
   used at once, with no model and no network. It needs the pin on screen. The card says which source an outline came from.
2. If the detector is set up, imagery detection then runs and **replaces** it when it succeeds.
Without models you only get step 1. Imagery tiles are cached on the phone (`imagery-cache/`, 300 MB cap, oldest tiles dropped first),
so a spot that was outlined once can be re-detected offline. Check your imagery licence allows caching (Esri's default terms may not).

## When it runs
- A pin is dropped (long-press, or a picked search result): detection starts in the background, outline appears a few seconds later.
- A pin is dragged off its building: the old outline is removed and the new spot is detected. Dragged within the building: kept.
- Card buttons: **Detect outline / Re-detect / Clear outline**.
- Imagery detection needs the two model files below. Automatic runs stay silent when nothing can be found; the buttons show why.

## Pipeline
1. 3x3 imagery tiles around the pin (zoom 19, falls back to 18) are stitched into a 768 px square.
2. SAM (promptable segmentation, ONNX Runtime, on device) is run with the pin as a positive click.
3. The mask region under the pin -> outer outline -> Douglas-Peucker (`SIMPLIFY_PX`) -> edges near the building's own axes
   are snapped to them (`SNAP_RAD`) -> lon/lat.
4. Rejected when: nothing under the pin, shape touches the imagery edge, area < 12 m2 or > 30,000 m2.

## One-time setup
**Models** (~50 MB+). Easiest: put the two files in `app/src/main/assets/models/` and rebuild. They are bundled in the APK and copied
out on first use (stored uncompressed). For a quick test without rebuilding, push them to the phone instead, which overrides the bundled
ones: put two files in `<app files dir>/offline/models/` or, easier,
`/sdcard/Android/data/org.example.test/files/offline/models/` (adb push, no root):
- `sam_encoder.onnx`: input = normalized float32 `1x3x1024x1024` (mean 123.675/116.28/103.53, std 58.395/57.12/57.375, no built-in
  preprocessing); output = image embeddings (`1x256x64x64`).
- `sam_decoder.onnx`: the standard SAM prompt-decoder export: inputs `image_embeddings, point_coords, point_labels, mask_input,
  has_mask_input, orig_im_size`; outputs `masks` (+ optional `iou_predictions`).
A small SAM variant (MobileSAM, EdgeSAM) is the right size for a phone; export it with a SAM ONNX exporter such as
`samexporter` and check the two specs above. Encoder inference is a few seconds on a mid-range phone.

**Imagery.** Default tiles are Esri World Imagery (`DEFAULT_IMAGERY`). That is fine for trying it out, but check Esri's terms
before shipping (production use needs an ArcGIS licence / key). Do **not** use Google or Bing imagery: their terms forbid
machine-extracting data from it. Use licensed imagery, or open aerial where it exists (national orthophoto programmes, NAIP in the US).
Put your own `{z}/{x}/{y}` template on one line in `offline/imagery.txt` next to the `models` folder; no rebuild needed.

## Limits worth knowing
- Imagery is taken from straight above, so tall buildings are outlined at roof level, shifted from the true footprint.
- Shadows, trees over roofs, and tightly packed or attached buildings produce merged / partial shapes: tap Re-detect after nudging
  the pin to the middle of the roof. There is no hand-editing of the outline yet.
- First detection of an area needs internet for the imagery; after that its tiles are cached.
- Outlines are drawn under the pin symbols but may sit beneath the basemap's 3D buildings where the basemap already has one.
- Detected outlines are model output, not survey data. Don't present them as official boundaries.

## Reviewing and editing outlines (on this phone only)
- Every auto-detected outline starts as a **draft**: dashed amber on the map, "Unreviewed" on the pin card.
- **Looks right** confirms it ("Confirmed by owner"). A confirmed outline with its own geometry is drawn like the basemap's
  buildings: solid light gray, flat and extruded (6 m by default: `Footprints.DEFAULT_HEIGHT_M`). Before confirming, the app cross-checks and shows warnings
  (it never blocks): the outline's own shape (too small / too large / crosses itself), pin outside the outline, another pin
  within 10 m (duplicate?), phone GPS more than 100 m away (needs a recent fix), and the optional **address** typed in the editor
  (geocoded with Android's Geocoder; skipped silently when offline or unavailable; flagged when > 250 m away).
- **Edit outline / Trace outline** opens the corner editor: drag a white corner, tap a small dot on an edge to add a corner,
  long-press a corner to delete it (minimum 3). **Save outline** runs the same checks, then confirms.
- Dragging a pin off its building drops the outline (and detects the new building); dragging within it keeps it.
- "Confirmed by owner" is a local label: there are no accounts, no server and no review queue yet, so nothing proves who confirmed it.

## No overlap with existing buildings
Before an outline is confirmed it is compared (JTS, in metres) with: the OSM overlay, the suggested (Overture) buildings, the
basemap's flat building layers, and other pins' confirmed outlines. Slivers where neighbours touch are ignored (< 4 m² or < 3 %).
If it overlaps, the app asks each time:
- **Use the existing shape**: the pin takes that building's outline; nothing new is drawn (the map already shows it).
- **Trim mine**: the outline minus all existing buildings (largest remaining piece, if it is at least 12 m²).
- **Keep editing / Edit outline**: back to the editor.
The check reads what is drawn on screen, so it first zooms to the building (zoom 18.5) when needed and waits for the OSM tiles.
If the OSM data hasn't loaded in time (slow network) an overlap with an OSM-only building can be missed.
Two pins in one building are fine: pick "Use the existing shape" on the second pin and they share one outline.
