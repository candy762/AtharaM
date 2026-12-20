#!/usr/bin/env python3
"""Build the "suggested buildings" tile archive that ships inside the APK.

Reads Overture Maps building footprints straight from their public S3 bucket (DuckDB, no full download),
keeps only buildings that have NO OpenStreetMap source (i.e. detected by Microsoft / Google / Esri but not
yet in OSM), and converts them to a single PMTiles file with tippecanoe.

    python scripts/build_missing_buildings.py --print-release
    python scripts/build_missing_buildings.py --bbox 120.90,14.35,121.20,14.80 \
        --out app/src/main/assets/map/data/missing-buildings.pmtiles

Requires: `pip install duckdb`, and `tippecanoe` (>= 2.17, PMTiles output) on PATH unless --skip-tiles.
Data licence: Overture buildings are ODbL; the app shows the attribution on the map.
"""
import argparse
import collections
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request

S3_ROOT = "s3://overturemaps-us-west-2/release"
STAC_CATALOG = "https://stac.overturemaps.org/catalog.json"
RELEASE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}(\.\d+)?(-alpha\.\d+|-beta\.\d+)?$")
LAYER = "missing_buildings"
DEFAULT_BBOX = "121.45,9.00,123.70,12.05"  # Western Visayas (Panay, Guimaras, Negros Occidental): west,south,east,north


def log(msg):
    print(msg, file=sys.stderr, flush=True)


# --------------------------------------------------------------------------- release
def release_from_stac():
    try:
        with urllib.request.urlopen(STAC_CATALOG, timeout=30) as r:
            latest = json.load(r).get("latest")
        return latest if latest and RELEASE_RE.match(latest) else None
    except Exception as e:  # network / format problems fall through to the S3 listing
        log(f"STAC lookup failed: {e}")
        return None


def release_from_s3(con):
    rows = con.execute(
        f"SELECT file FROM glob('{S3_ROOT}/*/theme=buildings/type=building/*')"
    ).fetchall()
    found = {m.group(1) for (f,) in rows if (m := re.search(r"/release/([^/]+)/theme=buildings", f))}
    found = sorted(v for v in found if RELEASE_RE.match(v))
    return found[-1] if found else None


def connect():
    import duckdb  # imported late so --help works without it

    con = duckdb.connect()
    con.execute("INSTALL httpfs; LOAD httpfs; INSTALL spatial; LOAD spatial;")
    con.execute("SET s3_region='us-west-2';")
    return con


def resolve_release(explicit, con=None):
    if explicit:
        if not RELEASE_RE.match(explicit):
            sys.exit(f"Unrecognised Overture release '{explicit}'")
        return explicit
    rel = release_from_stac()
    if rel:
        return rel
    rel = release_from_s3(con or connect())
    if not rel:
        sys.exit("Could not determine the latest Overture release; pass --release YYYY-MM-DD.N")
    return rel


# --------------------------------------------------------------------------- query
def build_sql(release, geom_expr):
    path = f"{S3_ROOT}/{release}/theme=buildings/type=building/*"
    return f"""
        SELECT id,
               sources[1].dataset                AS src,
               sources[1].confidence             AS conf,
               height, num_floors,
               {geom_expr}                       AS gj,
               len(sources)                      AS nsrc,
               list_distinct(list_transform(sources, x -> x.dataset)) AS ds
        FROM read_parquet('{path}', hive_partitioning = 1)
        WHERE bbox.xmin <= ? AND bbox.xmax >= ? AND bbox.ymin <= ? AND bbox.ymax >= ?
          AND NOT list_contains(list_transform(sources, x -> x.dataset), 'OpenStreetMap')
          AND coalesce(sources[1].confidence, 1.0) >= ?
          AND (bbox.xmax - bbox.xmin) * (bbox.ymax - bbox.ymin) >= ?
    """


def confidence_score(conf, nsrc):
    """0..1 trust in a suggested building: the detector's own confidence (0.5 if unknown),
    plus 0.15 for every additional dataset that lists the same building."""
    base = 0.5 if conf is None else float(conf)
    return round(min(1.0, base + 0.15 * max(0, (nsrc or 1) - 1)), 2)


def dataset_codes(ds):
    """All datasets listing a building as one short string: G Google, M Microsoft, E Esri, X any other (OSM never appears here)."""
    out = set()
    for d in ds or []:
        low = (d or "").lower()
        out.add("G" if "google" in low else "M" if "microsoft" in low else "E" if "esri" in low else "X")
    return "".join(sorted(out))


def feature_lines(rows):
    """Overture rows -> newline-delimited GeoJSON features (kept tiny: this ships in the APK)."""
    for id_, src, conf, height, floors, gj, nsrc, ds in rows:
        if not gj:
            continue
        props = {"id": id_, "src": src, "n": int(nsrc or 1), "score": confidence_score(conf, nsrc),
                 "srcs": dataset_codes(ds)}
        if conf is not None:
            props["conf"] = round(float(conf), 2)
        if height is not None:
            props["h"] = round(float(height), 1)
        if floors is not None:
            props["floors"] = int(floors)
        yield f'{{"type":"Feature","properties":{json.dumps(props, separators=(",", ":"))},"geometry":{gj}}}\n'


def export_geojsonl(release, bbox, min_conf, min_area, dest, datasets=()):
    import duckdb

    west, south, east, north = bbox
    params = [east, west, north, south, min_conf, min_area]
    con = connect()
    res = None
    # geometry is a GEOMETRY column in newer DuckDB builds and a WKB BLOB in older ones
    for expr in ("ST_AsGeoJSON(geometry)", "ST_AsGeoJSON(ST_GeomFromWKB(geometry))"):
        try:
            res = con.execute(build_sql(release, expr), params)
            break
        except duckdb.Error as e:
            log(f"geometry expression {expr} failed ({e}); trying next")
    if res is None:
        sys.exit("Overture query failed")
    n = 0
    seen = collections.Counter()  # buildings per source dataset, before the --datasets filter
    wanted = [d.lower() for d in datasets]
    with open(dest, "w", encoding="utf-8") as f:
        while True:
            rows = res.fetchmany(50_000)
            if not rows:
                break
            for r in rows:
                seen[r[1]] += 1
            if wanted:
                rows = [r for r in rows if r[1] and any(w in r[1].lower() for w in wanted)]
            for line in feature_lines(rows):
                f.write(line)
                n += 1
            log(f"  ...{n} buildings")
    log("Buildings missing from OSM, by source dataset:")
    for name, c in seen.most_common():
        log(f"  {c:>9}  {name}" + ("" if not wanted or any(w in (name or '').lower() for w in wanted) else "  (excluded)"))
    return n


# --------------------------------------------------------------------------- tiles
def run_tippecanoe(src, out, minzoom, maxzoom):
    if not shutil.which("tippecanoe"):
        sys.exit("tippecanoe not found on PATH (needed to write PMTiles). See .github/workflows.")
    cmd = ["tippecanoe", "-o", out, "-f", "-q", "-l", LAYER, f"-Z{minzoom}", f"-z{maxzoom}",
           "--drop-densest-as-needed", "--read-parallel", src]
    log("$ " + " ".join(cmd))
    subprocess.run(cmd, check=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--print-release", action="store_true", help="print the Overture release that would be used and exit")
    ap.add_argument("--release", default=os.environ.get("OVERTURE_RELEASE") or None)
    ap.add_argument("--bbox", default=os.environ.get("FOOTPRINT_BBOX") or DEFAULT_BBOX, help="west,south,east,north")
    ap.add_argument("--out", default="app/src/main/assets/map/data/missing-buildings.pmtiles")
    ap.add_argument("--min-confidence", type=float, default=0.7, help="drop ML detections below this (default 0.7)")
    ap.add_argument("--min-area-deg2", type=float, default=1e-9, help="drop tiny shapes (~12 m2 at the default)")
    ap.add_argument("--datasets", default=os.environ.get("FOOTPRINT_DATASETS", ""),
                    help="comma-separated source names to keep, matched case-insensitively as substrings, "
                         "e.g. 'google,microsoft' (default: all non-OSM sources)")
    ap.add_argument("--minzoom", type=int, default=14)
    ap.add_argument("--maxzoom", type=int, default=16)
    ap.add_argument("--skip-tiles", action="store_true", help="only write <out>.geojsonl (debugging)")
    a = ap.parse_args()

    if a.print_release:
        print(resolve_release(a.release))
        return

    try:
        bbox = [float(x) for x in a.bbox.split(",")]
        assert len(bbox) == 4 and bbox[0] < bbox[2] and bbox[1] < bbox[3]
    except Exception:
        sys.exit(f"--bbox must be west,south,east,north (got '{a.bbox}')")

    release = resolve_release(a.release)
    log(f"Overture release {release}, bbox {bbox}")

    with tempfile.TemporaryDirectory() as tmp:
        geojsonl = os.path.join(tmp, "buildings.geojsonl")
        datasets = [d.strip() for d in a.datasets.split(",") if d.strip()]
        n = export_geojsonl(release, bbox, a.min_confidence, a.min_area_deg2, geojsonl, datasets)
        if n == 0:
            sys.exit("No buildings matched; refusing to write an empty archive")
        log(f"{n} buildings lack an OpenStreetMap source in this area")
        os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
        if a.skip_tiles:
            shutil.copy(geojsonl, a.out + ".geojsonl")
            return
        tmp_out = os.path.join(tmp, "out.pmtiles")
        run_tippecanoe(geojsonl, tmp_out, a.minzoom, a.maxzoom)
        shutil.move(tmp_out, a.out)
    log(f"wrote {a.out} ({os.path.getsize(a.out) / 1e6:.1f} MB), release {release}")
    with open(os.path.join(os.path.dirname(os.path.abspath(a.out)), "missing-buildings.meta.json"), "w") as f:
        json.dump({"release": release, "bbox": bbox, "datasets": datasets, "count": n}, f)


if __name__ == "__main__":
    main()
