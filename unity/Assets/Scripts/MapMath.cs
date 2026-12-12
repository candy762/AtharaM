using System;
using UnityEngine;

public static class MapMath {
    public const double R = 6378137.0;
    public static double TileSize(int z) => 2 * Math.PI * R / (1 << z);
    public static double TileX0(int x, int z) => -Math.PI * R + x * TileSize(z);
    public static double TileTop(int y, int z) => Math.PI * R - y * TileSize(z);
    public static void LonLatToMerc(double lon, double lat, out double mx, out double my) {
        mx = lon * Math.PI / 180 * R;
        my = Math.Log(Math.Tan(Math.PI / 4 + lat * Math.PI / 360)) * R;
    }
    public static Vector2Int MercToTile(double mx, double my, int z) =>
        new Vector2Int((int)Math.Floor((mx + Math.PI * R) / TileSize(z)), (int)Math.Floor((Math.PI * R - my) / TileSize(z)));
}

/// World origin: 1 Unity unit = 1 metre (mercator metres scaled by cos(lat) so heights stay proportional).
public class MapOrigin {
    public double ox, oy, k;
    public MapOrigin(double lon, double lat) {
        MapMath.LonLatToMerc(lon, lat, out ox, out oy);
        k = Math.Cos(lat * Math.PI / 180);
    }
    public Vector2 ToWorld(double mx, double my) => new Vector2((float)((mx - ox) * k), (float)((my - oy) * k));
    public void ToMerc(Vector3 w, out double mx, out double my) { mx = ox + w.x / k; my = oy + w.z / k; }
}
