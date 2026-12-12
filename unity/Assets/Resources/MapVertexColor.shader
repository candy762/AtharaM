Shader "Map/VertexColorLit" {
  SubShader { Tags { "RenderType"="Opaque" }
    CGPROGRAM
    #pragma surface surf Lambert vertex:vert addshadow
    struct Input { float4 col; };
    void vert(inout appdata_full v, out Input o) { UNITY_INITIALIZE_OUTPUT(Input, o); o.col = v.color; }
    void surf(Input IN, inout SurfaceOutput o) { o.Albedo = IN.col.rgb; }
    ENDCG
  }
}
