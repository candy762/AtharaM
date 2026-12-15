#!/usr/bin/env python3
"""
Downloads Philippine public-transport terminals (jeepney / tricycle / UV Express / other) and the bus /
jeepney route relations that pass them from OpenStreetMap (Overpass), and writes the file the app loads:

    app/src/main/assets/map/transit/transit_ph.json

Needs only Python 3 and an internet connection (no pip packages). Run once, rebuild the app.

    python3 tools/fetch_ph_transit.py --bbox 14.35,120.90,14.80,121.20      # Metro Manila test (fast, ~1-3 min)
    python3 tools/fetch_ph_transit.py                                       # whole Philippines (slow: 20-60+ min)

Be kind to the public Overpass servers: the script works in small cells, pauses between requests and retries.
"""
import argparse, json, math, os, re, sys, time, urllib.parse, urllib.request

ENDPOINTS = [
    "https://overpass-api.de/api/interpreter",
    "https://overpass.private.coffee/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
]
PH_BBOX = (4.5, 116.0, 21.5, 127.0)   # south, west, north, east
CELL = 1.0                            # degrees per request cell
MATCH_RADIUS_M = 120                  # a route "serves" a terminal if it has a vertex this close
MAX_ROUTES_PER_TERMINAL = 14
NAMES = "tricycle|trike|TODA|jeep|PUJ|UV Express|UV Exp|terminal"
ROUTE_FILTER = '["type"="route"]["route"~"^(share_taxi|bus|minibus|trolleybus)$"]'


def overpass(query, tries=6):
    body = urllib.parse.urlencode({"data": query}).encode()
    last = None
    for a in range(tries):
        ep = ENDPOINTS[a % len(ENDPOINTS)]
        try:
            req = urllib.request.Request(ep, body, {"User-Agent": "mpa-transit-export/1.0"})
            with urllib.request.urlopen(req, timeout=300) as r:
                return json.load(r)
        except Exception as e:  # 429 / 504 / timeouts: wait and try the next mirror
            last = e
            wait = 5 * (a + 1)
            print(f"   retry in {wait}s ({e})", file=sys.stderr)
            time.sleep(wait)
    raise RuntimeError(f"Overpass failed: {last}")


def terminal_query(b):
    bb = "(%f,%f,%f,%f)" % b
    return ("[out:json][timeout:240];("
            f'nwr["amenity"="bus_station"]{bb};'
            f'nwr["public_transport"="station"]["bus"="yes"]{bb};'
            f'nwr["public_transport"="station"]["share_taxi"="yes"]{bb};'
            f'nwr["public_transport"="station"]["minibus"="yes"]{bb};'
            f'nwr["amenity"="taxi"]{bb};'
            f'nwr["name"~"{NAMES}",i][!"building"][!"aeroway"][!"shop"]{bb};'
            ");out geom;")


def route_query(b):
    return "[out:json][timeout:240];rel%s(%f,%f,%f,%f);out geom;" % ((ROUTE_FILTER,) + tuple(b))


# ---- same classification rules as Transit.kt
def classify(tags):
    text = " ".join(tags.get(k, "") for k in
                    ("name", "name:en", "operator", "description", "taxi", "vehicle", "network", "note")).lower()
    if re.search(r"tricycle|trike|\btoda\b|pedicab|padyak", text): return "tricycle"
    if re.search(r"uv express|\buv\b|\bfx\b|\bvan\b", text): return "uv"
    if re.search(r"jeep|\bpuj\b|\bpuv\b", text): return "jeepney"
    return "terminal"


def pts(geom):
    return [[round(p["lon"], 5), round(p["lat"], 5)] for p in geom if p]


def dedupe(line):
    out = []
    for p in line:
        if not out or out[-1] != p: out.append(p)
    return out


def centre(points):
    xs = [p[0] for p in points]; ys = [p[1] for p in points]
    return [round((min(xs) + max(xs)) / 2, 5), round((min(ys) + max(ys)) / 2, 5)]


def parse_terminals(elements):
    out = {}
    for el in elements:
        tags = el.get("tags", {})
        kind = el["type"]; tid = kind[0] + str(el["id"])
        ring = None
        if kind == "node":
            c = [round(el["lon"], 5), round(el["lat"], 5)]
        elif kind == "way":
            g = pts(el.get("geometry") or [])
            if not g: continue
            if len(g) >= 4 and g[0] == g[-1]: ring = g
            c = centre(g)
        elif kind == "relation":
            allp = []
            for m in el.get("members", []):
                g = pts(m.get("geometry") or [])
                allp += g
                if ring is None and len(g) >= 4 and g[0] == g[-1]: ring = g
            if not allp: continue
            c = centre(allp)
        else:
            continue
        name = tags.get("name") or tags.get("name:en") or ""
        out[tid] = {"id": tid, "name": name, "type": classify(tags), "lon": c[0], "lat": c[1],
                    "operator": tags.get("operator", ""), "lot": ring}
    return out


def parse_routes(elements):
    out = {}
    for el in elements:
        if el["type"] != "relation": continue
        t = el.get("tags", {})
        lines, stops = [], []
        for m in el.get("members", []):
            if m["type"] == "way" and m.get("geometry"):
                ln = dedupe(pts(m["geometry"]))
                if len(ln) >= 2: lines.append(ln)
            elif m["type"] == "node" and "lat" in m and (m.get("role", "").startswith(("stop", "platform"))):
                stops.append([round(m["lon"], 5), round(m["lat"], 5)])
        if lines:
            out[str(el["id"])] = {"id": str(el["id"]), "ref": t.get("ref", ""), "name": t.get("name", ""),
                                  "from": t.get("from", ""), "to": t.get("to", ""), "lines": lines, "stops": stops}
    return out


def dist_m(lon1, lat1, lon2, lat2):
    dx = (lon2 - lon1) * 111320 * math.cos(math.radians((lat1 + lat2) / 2))
    dy = (lat2 - lat1) * 110574
    return math.hypot(dx, dy)


def match(terminals, routes):
    """terminal id -> list of route ids, nearest first, at most MAX_ROUTES_PER_TERMINAL distinct refs."""
    grid = {}
    for rid, r in routes.items():
        for ln in r["lines"]:
            for lon, lat in ln:
                grid.setdefault((int(lon * 1000), int(lat * 1000)), set()).add(rid)
        for lon, lat in r["stops"]:
            grid.setdefault((int(lon * 1000), int(lat * 1000)), set()).add(rid)
    res = {}
    for tid, t in terminals.items():
        if t["type"] == "tricycle": continue          # no fixed routes; the app draws a service zone
        cx, cy = int(t["lon"] * 1000), int(t["lat"] * 1000)
        cand = set()
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                cand |= grid.get((cx + dx, cy + dy), set())
        best = {}
        for rid in cand:
            r = routes[rid]
            d = min(dist_m(t["lon"], t["lat"], lon, lat)
                    for ln in r["lines"] + [r["stops"]] for lon, lat in ln)
            if d <= MATCH_RADIUS_M: best[rid] = d
        picked, seen = [], set()
        for rid, d in sorted(best.items(), key=lambda kv: kv[1]):
            key = routes[rid]["ref"] or routes[rid]["name"] or rid
            if key not in seen and len(seen) >= MAX_ROUTES_PER_TERMINAL: continue
            seen.add(key); picked.append(rid)
        if picked: res[tid] = picked
    return res


def cells(b):
    s, w, n, e = b
    y = s
    while y < n:
        x = w
        while x < e:
            yield (y, x, min(y + CELL, n), min(x + CELL, e))
            x += CELL
        y += CELL


def fetch(kind, c, depth=0):
    """Elements for cell c. If Overpass keeps failing, split the cell in four and retry (up to 2 levels).
    Returns (elements, failed_cells)."""
    q = terminal_query if kind == "terminals" else route_query
    try:
        return overpass(q(c), tries=3).get("elements", []), []
    except Exception as ex:
        if depth >= 2:
            print(f"   GIVING UP on {kind} cell {c}: {ex}", file=sys.stderr)
            return [], [(kind, c)]
        s, w, n, e = c; ms, mw = (s + n) / 2, (w + e) / 2
        print(f"   splitting {kind} cell {tuple(round(v, 3) for v in c)} into 4 ({ex})", file=sys.stderr)
        els, bad = [], []
        for sub in ((s, w, ms, mw), (s, mw, ms, e), (ms, w, n, mw), (ms, mw, n, e)):
            time.sleep(3)
            a, b = fetch(kind, sub, depth + 1)
            els += a; bad += b
        return els, bad


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--bbox", help="south,west,north,east (default: whole Philippines)")
    ap.add_argument("--skip-failed", action="store_true",
                    help="keep going when a cell fails after all retries (CI); failed cells are listed at the end")
    ap.add_argument("--out", default=os.path.join(os.path.dirname(__file__), "..", "app", "src", "main",
                                                    "assets", "map", "transit", "transit_ph.json"))
    a = ap.parse_args()
    bbox = tuple(float(v) for v in a.bbox.split(",")) if a.bbox else PH_BBOX
    todo = list(cells(bbox))
    terminals, routes, failed = {}, {}, []
    for i, c in enumerate(todo, 1):
        print(f"[{i}/{len(todo)}] cell {c[0]:.1f},{c[1]:.1f}", flush=True)
        els, bad = fetch("terminals", c); terminals.update(parse_terminals(els)); failed += bad
        time.sleep(3)
        els, bad = fetch("routes", c); routes.update(parse_routes(els)); failed += bad
        time.sleep(3)
    if failed and not a.skip_failed:
        sys.exit(f"{len(failed)} cell(s) failed: {failed}")
    if not terminals:
        sys.exit("No terminals downloaded: not writing a file (the app will fall back to live Overpass).")
    matched = match(terminals, routes)
    used = {rid for ids in matched.values() for rid in ids}
    data = {
        "generated": time.strftime("%Y-%m-%d"), "source": "OpenStreetMap contributors (ODbL)",
        "terminals": [dict(t, routes=matched.get(tid, [])) for tid, t in terminals.items()],
        "routes": [routes[r] for r in used],
    }
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    with open(a.out, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, separators=(",", ":"))
    kb = os.path.getsize(a.out) / 1024
    by = {}
    for t in terminals.values(): by[t["type"]] = by.get(t["type"], 0) + 1
    if failed: print(f"WARNING: {len(failed)} cell(s) failed, data for them is missing: {failed}")
    withr = sum(1 for t in matched.values() if t)
    print(f"  route relations downloaded: {len(routes)}; terminals with at least one route: {withr}")
    print(f"Wrote {a.out}  ({kb:.0f} KB)\n  terminals: {len(terminals)} {by}\n  routes kept: {len(used)}")


if __name__ == "__main__":
    main()
