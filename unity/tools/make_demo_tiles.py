"""Dev-time only: writes synthetic Terrarium DEM + building GeoJSON tiles so the Unity project runs with no data.
Real data: replace with Terrarium PNGs (z14) + building GeoJSON per tile (e.g. from OSM via ogr2ogr/tippecanoe)."""
import json, math, os, random, numpy as np
from PIL import Image
Z, CX, CY = 14, 8192, 8192
out = "Assets/StreamingAssets/map"
def lonlat(x, y):
    return x / 2**Z * 360 - 180, math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * y / 2**Z))))
for tx in range(CX - 3, CX + 4):
    for ty in range(CY - 3, CY + 4):
        yy, xx = np.mgrid[0:256, 0:256]; gx, gy = (tx + xx / 256) * 6.0, (ty + yy / 256) * 6.0
        e = 120 + 90 * np.sin(gx * .9) * np.cos(gy * .7) + 40 * np.sin(gx * 2.3 + gy * 1.7)
        v = (e + 32768).clip(0, 65535); r = (v // 256).astype(np.uint8); g = (v % 256).astype(np.uint8); b = ((v % 1) * 256).astype(np.uint8)
        os.makedirs(f"{out}/terrain/{Z}/{tx}", exist_ok=True)
        Image.fromarray(np.dstack([r, g, b, np.full_like(r, 255)]), "RGBA").save(f"{out}/terrain/{Z}/{tx}/{ty}.png")
        rnd = random.Random(tx * 1000 + ty); w0, n0 = lonlat(tx, ty); e0, s0 = lonlat(tx + 1, ty + 1); feats = []
        for gi in range(8):
            for gj in range(8):
                if rnd.random() < .35: continue
                lo = w0 + (e0 - w0) * (gi + .2 + rnd.random() * .1) / 8; la = n0 + (s0 - n0) * (gj + .2 + rnd.random() * .1) / 8
                dx, dy = (e0 - w0) / 8 * rnd.uniform(.3, .6), (s0 - n0) / 8 * rnd.uniform(.3, .6)
                ring = [[lo, la], [lo + dx, la], [lo + dx, la + dy * .5], [lo + dx * .5, la + dy * .5], [lo + dx * .5, la + dy], [lo, la + dy], [lo, la]]  # L-shape
                feats.append({"type": "Feature", "properties": {"height": rnd.choice([6, 9, 12, 20, 35, 60])}, "geometry": {"type": "Polygon", "coordinates": [ring]}})
        os.makedirs(f"{out}/buildings/{Z}/{tx}", exist_ok=True)
        json.dump({"type": "FeatureCollection", "features": feats}, open(f"{out}/buildings/{Z}/{tx}/{ty}.geojson", "w"))
