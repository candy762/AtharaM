using System.Collections.Generic;
using Newtonsoft.Json.Linq;
using UnityEngine;

/// GeoJSON (lon/lat) buildings -> one extruded mesh per tile. Outer rings only; flat roofs.
public static class BuildingMesh {
    public static GameObject Build(string geojson, TerrainTile terrain, Material mat, Transform parent, MapOrigin o, string name) {
        var feats = JObject.Parse(geojson)["features"] as JArray; if (feats == null) return null;
        var V = new List<Vector3>(); var C = new List<Color>(); var T = new List<int>();
        int seed = 0;
        foreach (var f in feats) {
            var g = f["geometry"]; if (g == null) continue;
            string type = (string)g["type"];
            var polys = new List<JToken>();
            if (type == "Polygon") polys.Add(g["coordinates"][0]);
            else if (type == "MultiPolygon") foreach (var p in g["coordinates"]) polys.Add(p[0]);
            var pr = f["properties"];
            float height = pr?["render_height"]?.Value<float>() ?? pr?["height"]?.Value<float>() ?? (pr?["levels"]?.Value<float>() ?? 2f) * 3f;
            foreach (var ring in polys) AddBuilding(ring, Mathf.Max(height, 3f), seed++, terrain, o, V, C, T);
        }
        if (V.Count == 0) return null;
        var m = new Mesh { indexFormat = UnityEngine.Rendering.IndexFormat.UInt32 };
        m.SetVertices(V); m.SetColors(C); m.SetTriangles(T, 0); m.RecalculateNormals(); m.RecalculateBounds();
        var go = new GameObject(name); go.transform.SetParent(parent, false);
        go.AddComponent<MeshFilter>().sharedMesh = m; go.AddComponent<MeshRenderer>().sharedMaterial = mat;
        return go;
    }

    static void AddBuilding(JToken ring, float height, int seed, TerrainTile t, MapOrigin o, List<Vector3> V, List<Color> C, List<int> T) {
        var p = new List<Vector2>(); var elev = new List<float>();
        foreach (var c in ring) {
            MapMath.LonLatToMerc((double)c[0], (double)c[1], out double mx, out double my);
            var w = o.ToWorld(mx, my);
            if (p.Count > 0 && (p[p.Count - 1] - w).sqrMagnitude < 0.01f) continue;
            p.Add(w); elev.Add(t.Sample(mx, my));
        }
        if (p.Count > 1 && (p[0] - p[p.Count - 1]).sqrMagnitude < 0.01f) { p.RemoveAt(p.Count - 1); elev.RemoveAt(elev.Count - 1); }
        if (p.Count < 3) return;
        float area = 0; for (int i = 0; i < p.Count; i++) { var a = p[i]; var b = p[(i + 1) % p.Count]; area += a.x * b.y - b.x * a.y; }
        if (area > 0) { p.Reverse(); elev.Reverse(); }                       // force clockwise seen from above (Unity front face)
        float lo = float.MaxValue, hi = float.MinValue; foreach (var e in elev) { lo = Mathf.Min(lo, e); hi = Mathf.Max(hi, e); }
        float roofY = hi + height;
        var rng = new System.Random(seed * 7919 + 13); float tone = .72f + (float)rng.NextDouble() * .2f;
        var wall = new Color(tone, tone * .95f, tone * .88f); var roof = new Color(tone * .6f, tone * .55f, tone * .55f);
        for (int i = 0; i < p.Count; i++) {                                   // walls
            var a = p[i]; var b = p[(i + 1) % p.Count]; int s = V.Count;
            V.Add(new Vector3(a.x, lo, a.y)); V.Add(new Vector3(b.x, lo, b.y)); V.Add(new Vector3(b.x, roofY, b.y)); V.Add(new Vector3(a.x, roofY, a.y));
            for (int k = 0; k < 4; k++) C.Add(wall);
            T.AddRange(new[] { s, s + 1, s + 2, s, s + 2, s + 3 });
        }
        int rs = V.Count;                                                     // roof
        foreach (var q in p) { V.Add(new Vector3(q.x, roofY, q.y)); C.Add(roof); }
        EarClip(p, T, rs);
    }

    static float Cross(Vector2 a, Vector2 b, Vector2 c) => (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x);
    static float Side(Vector2 p, Vector2 a, Vector2 b) => (p.x - b.x) * (a.y - b.y) - (a.x - b.x) * (p.y - b.y);
    static bool Inside(Vector2 p, Vector2 a, Vector2 b, Vector2 c) {
        float d1 = Side(p, a, b), d2 = Side(p, b, c), d3 = Side(p, c, a);
        return !((d1 < 0 || d2 < 0 || d3 < 0) && (d1 > 0 || d2 > 0 || d3 > 0));
    }
    static void EarClip(List<Vector2> p, List<int> T, int baseIdx) {
        var r = new List<int>(); for (int i = 0; i < p.Count; i++) r.Add(i);
        while (r.Count > 3) {
            bool cut = false;
            for (int i = 0; i < r.Count && !cut; i++) {
                int a = r[(i + r.Count - 1) % r.Count], b = r[i], c = r[(i + 1) % r.Count];
                if (Cross(p[a], p[b], p[c]) >= 0) continue;                    // reflex or degenerate (CW polygon)
                bool ok = true;
                foreach (int q in r) if (q != a && q != b && q != c && Inside(p[q], p[a], p[b], p[c])) { ok = false; break; }
                if (!ok) continue;
                T.Add(baseIdx + a); T.Add(baseIdx + b); T.Add(baseIdx + c); r.RemoveAt(i); cut = true;
            }
            if (!cut) return;                                                 // malformed ring: skip remainder
        }
        T.Add(baseIdx + r[0]); T.Add(baseIdx + r[1]); T.Add(baseIdx + r[2]);
    }
}
