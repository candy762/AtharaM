using UnityEngine;

/// Terrarium-encoded DEM PNG (height = R*256 + G + B/256 - 32768) -> 129x129 mesh.
public class TerrainTile {
    public const int N = 256, G = 129;
    public float[] h = new float[N * N];
    public double x0, top, size;
    public GameObject go;

    public static TerrainTile Build(int tx, int ty, int z, byte[] png, Material mat, Transform parent, MapOrigin o) {
        var t = new TerrainTile { x0 = MapMath.TileX0(tx, z), top = MapMath.TileTop(ty, z), size = MapMath.TileSize(z) };
        var tex = new Texture2D(2, 2, TextureFormat.RGBA32, false, true);
        if (!tex.LoadImage(png) || tex.width != N || tex.height != N) { Object.Destroy(tex); return null; }
        var px = tex.GetPixels32(); Object.Destroy(tex);
        for (int row = 0; row < N; row++)           // GetPixels32 is bottom-up; DEM row 0 = north
            for (int c = 0; c < N; c++) {
                var p = px[(N - 1 - row) * N + c];
                t.h[row * N + c] = p.r * 256f + p.g + p.b / 256f - 32768f;
            }
        var v = new Vector3[G * G]; var col = new Color[G * G]; var idx = new int[(G - 1) * (G - 1) * 6];
        for (int j = 0; j < G; j++) for (int i = 0; i < G; i++) {
            double mx = t.x0 + t.size * i / (G - 1), my = t.top - t.size * j / (G - 1);
            var w = o.ToWorld(mx, my);
            float e = t.SampleUV(i * (N - 1f) / (G - 1), j * (N - 1f) / (G - 1));
            v[j * G + i] = new Vector3(w.x, e, w.y);
            col[j * G + i] = Shade(e);
        }
        int n = 0;
        for (int j = 0; j < G - 1; j++) for (int i = 0; i < G - 1; i++) {
            int a = j * G + i, b = a + 1, c = a + G, d = c + 1;
            idx[n++] = a; idx[n++] = b; idx[n++] = d; idx[n++] = a; idx[n++] = d; idx[n++] = c;
        }
        var m = new Mesh { indexFormat = UnityEngine.Rendering.IndexFormat.UInt32, vertices = v, colors = col, triangles = idx };
        m.RecalculateNormals(); m.RecalculateBounds();
        t.go = new GameObject($"terrain_{z}_{tx}_{ty}");
        t.go.transform.SetParent(parent, false);
        t.go.AddComponent<MeshFilter>().sharedMesh = m;
        t.go.AddComponent<MeshRenderer>().sharedMaterial = mat;
        return t;
    }

    static Color Shade(float e) {
        if (e < 1f) return new Color(.25f, .45f, .65f);                       // water / sea level
        if (e < 400f) return Color.Lerp(new Color(.35f, .55f, .28f), new Color(.45f, .5f, .3f), e / 400f);
        if (e < 1500f) return Color.Lerp(new Color(.45f, .5f, .3f), new Color(.5f, .45f, .4f), (e - 400f) / 1100f);
        return Color.Lerp(new Color(.5f, .45f, .4f), Color.white, Mathf.Clamp01((e - 1500f) / 1000f));
    }

    public float SampleUV(float u, float v) {
        u = Mathf.Clamp(u, 0, N - 1.001f); v = Mathf.Clamp(v, 0, N - 1.001f);
        int i = (int)u, j = (int)v; float fu = u - i, fv = v - j;
        float a = h[j * N + i], b = h[j * N + i + 1], c = h[(j + 1) * N + i], d = h[(j + 1) * N + i + 1];
        return Mathf.Lerp(Mathf.Lerp(a, b, fu), Mathf.Lerp(c, d, fu), fv);
    }
    public float Sample(double mx, double my) => SampleUV((float)((mx - x0) / size * (N - 1)), (float)((top - my) / size * (N - 1)));
}
