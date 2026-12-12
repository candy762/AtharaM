using System.Collections;
using System.Collections.Generic;
using UnityEngine;
using UnityEngine.Networking;

/// Drop-in bootstrap: no scene setup needed. Streams terrain+building tiles from StreamingAssets/map/ (or persistentDataPath/map/).
public class MapController : MonoBehaviour {
    public const int Zoom = 14, Radius = 1;                  // 3x3 tiles resident; unload beyond Radius+1
    public double startLon = 0.02, startLat = 0.02;          // demo data centre; change to your region

    class Tile { public TerrainTile terrain; public GameObject buildings; public bool loading; }
    readonly Dictionary<Vector2Int, Tile> tiles = new();
    public MapOrigin origin; Material mat; public OrbitCamera cam; Vector2Int lastCentre = new(int.MinValue, 0);

    [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.AfterSceneLoad)]
    static void Boot() { new GameObject("Map").AddComponent<MapController>(); }

    void Start() {
        Application.targetFrameRate = 60;
        origin = new MapOrigin(startLon, startLat);
        gameObject.name = "Map"; gameObject.AddComponent<MapBridge>();   // UnitySendMessage target
        mat = new Material(Resources.Load<Shader>("MapVertexColor") ?? Shader.Find("Sprites/Default"));
        var camGo = Camera.main ? Camera.main.gameObject : new GameObject("Cam", typeof(Camera)) { tag = "MainCamera" };
        cam = camGo.GetComponent<OrbitCamera>() ?? camGo.AddComponent<OrbitCamera>();
        var c = camGo.GetComponent<Camera>(); c.clearFlags = CameraClearFlags.SolidColor; c.backgroundColor = new Color(.6f, .78f, .95f); c.farClipPlane = 40000;
        RenderSettings.fog = true; RenderSettings.fogMode = FogMode.Linear; RenderSettings.fogColor = c.backgroundColor;
        RenderSettings.fogStartDistance = 3000; RenderSettings.fogEndDistance = 9000;
        var sun = new GameObject("Sun").AddComponent<Light>(); sun.type = LightType.Directional; sun.transform.rotation = Quaternion.Euler(50, -30, 0);
        sun.shadows = LightShadows.Soft; RenderSettings.ambientLight = new Color(.45f, .45f, .5f);
    }

    /// Re-centre the world (also resets float precision) - used when a downloaded region is far from the current one.
    public void SetCentre(double lon, double lat, float dist) {
        StopAllCoroutines();
        foreach (var kv in tiles) { Destroy(kv.Value.terrain?.go); Destroy(kv.Value.buildings); }
        tiles.Clear(); lastCentre = new Vector2Int(int.MinValue, 0);
        origin = new MapOrigin(lon, lat); cam.focus = Vector3.zero; cam.groundY = 0; cam.dist = dist;
    }

    void Update() {
        origin.ToMerc(cam.focus, out double mx, out double my);
        var centre = MapMath.MercToTile(mx, my, Zoom);
        if (centre != lastCentre) {
            lastCentre = centre;
            for (int dx = -Radius; dx <= Radius; dx++) for (int dy = -Radius; dy <= Radius; dy++) {
                var k = centre + new Vector2Int(dx, dy);
                if (!tiles.ContainsKey(k)) { tiles[k] = new Tile { loading = true }; StartCoroutine(Load(k)); }
            }
            var drop = new List<Vector2Int>();
            foreach (var kv in tiles) if (!kv.Value.loading && Mathf.Max(Mathf.Abs(kv.Key.x - centre.x), Mathf.Abs(kv.Key.y - centre.y)) > Radius + 1) drop.Add(kv.Key);
            foreach (var k in drop) { Destroy(tiles[k].terrain?.go); Destroy(tiles[k].buildings); tiles.Remove(k); }
        }
        if (tiles.TryGetValue(centre, out var t) && t.terrain != null) cam.groundY = t.terrain.Sample(mx, my);
    }

    IEnumerator Load(Vector2Int k) {
        var png = new Fetch(); yield return png.Get($"map/terrain/{Zoom}/{k.x}/{k.y}.png");
        var t = tiles.TryGetValue(k, out var cur) ? cur : null; if (t == null) yield break;   // unloaded meanwhile
        t.loading = false;
        if (png.data == null) yield break;
        t.terrain = TerrainTile.Build(k.x, k.y, Zoom, png.data, mat, transform, origin);
        if (t.terrain == null) yield break;
        var bld = new Fetch(); yield return bld.Get($"map/buildings/{Zoom}/{k.x}/{k.y}.geojson");
        if (bld.data == null || !tiles.ContainsKey(k)) yield break;
        t.buildings = BuildingMesh.Build(System.Text.Encoding.UTF8.GetString(bld.data), t.terrain, mat, transform, origin, $"bld_{k.x}_{k.y}");
    }

    class Fetch {
        public byte[] data;
        public IEnumerator Get(string rel) {
            foreach (var root in new[] { Application.persistentDataPath, Application.streamingAssetsPath }) {
                string p = System.IO.Path.Combine(root, rel); if (!p.Contains("://")) p = "file://" + p;
                using var r = UnityWebRequest.Get(p); yield return r.SendWebRequest();
                if (r.result == UnityWebRequest.Result.Success) { data = r.downloadHandler.data; yield break; }
            }
        }
    }
}
