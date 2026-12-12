using System;
using UnityEngine;

/// Android <-> Unity bridge. Kotlin calls UnityPlayer.UnitySendMessage("Map", "FlyTo", "lat,lon,dist").
/// Unity reports back through UnityMapActivity.onMapEvent(json): {"e":"ready"} and {"e":"tap","lat":..,"lon":..,"alt":..}.
public class MapBridge : MonoBehaviour {
    MapController map; Vector2 downPos; float downTime;

    void Start() { map = GetComponent<MapController>(); Emit("{\"e\":\"ready\"}"); }

    public void FlyTo(string arg) {                              // "lat,lon,dist"
        var p = arg.Split(',');
        map.SetCentre(double.Parse(p[1], System.Globalization.CultureInfo.InvariantCulture),
                      double.Parse(p[0], System.Globalization.CultureInfo.InvariantCulture),
                      p.Length > 2 ? float.Parse(p[2], System.Globalization.CultureInfo.InvariantCulture) : 900f);
    }
    public void SetPitch(string deg) { map.cam.pitch = float.Parse(deg, System.Globalization.CultureInfo.InvariantCulture); }

    void Update() {                                              // tap = short, small-movement touch (or LMB click in editor)
        bool down = Input.touchCount == 1 ? Input.GetTouch(0).phase == TouchPhase.Began : Input.GetMouseButtonDown(0);
        bool up = Input.touchCount == 1 ? Input.GetTouch(0).phase == TouchPhase.Ended : Input.GetMouseButtonUp(0);
        Vector2 pos = Input.touchCount == 1 ? Input.GetTouch(0).position : (Vector2)Input.mousePosition;
        if (down) { downPos = pos; downTime = Time.unscaledTime; }
        if (!up || (pos - downPos).magnitude > 25f || Time.unscaledTime - downTime > .3f) return;
        var ray = Camera.main.ScreenPointToRay(pos);
        var plane = new Plane(Vector3.up, new Vector3(0, map.cam.groundY, 0));
        if (!plane.Raycast(ray, out float d)) return;
        var w = ray.GetPoint(d); map.origin.ToMerc(w, out double mx, out double my);
        double lon = mx / MapMath.R * 180 / Math.PI, lat = (2 * Math.Atan(Math.Exp(my / MapMath.R)) - Math.PI / 2) * 180 / Math.PI;
        var ci = System.Globalization.CultureInfo.InvariantCulture;
        Emit($"{{\"e\":\"tap\",\"lat\":{lat.ToString("F6", ci)},\"lon\":{lon.ToString("F6", ci)},\"alt\":{w.y.ToString("F1", ci)}}}");
    }

    static void Emit(string json) {
#if UNITY_ANDROID && !UNITY_EDITOR
        try {
            using var up = new AndroidJavaClass("com.unity3d.player.UnityPlayer");
            using var act = up.GetStatic<AndroidJavaObject>("currentActivity");
            act.Call("onMapEvent", json);
        } catch (Exception e) { Debug.LogWarning("onMapEvent: " + e.Message); }
#else
        Debug.Log("[MapBridge] " + json);
#endif
    }
}
