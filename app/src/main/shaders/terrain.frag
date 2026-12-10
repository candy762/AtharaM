#version 450

layout(push_constant) uniform PC {
    mat4 viewProj;
    vec4 lightDir;
    vec4 params;
} pc;

layout(location = 0) in vec3 vNormal;
layout(location = 1) in float vHeight;

layout(location = 0) out vec4 outColor;

void main() {
    vec3 n = normalize(vNormal);
    float h = clamp(vHeight / pc.params.x, 0.0, 1.0);

    // Placeholder hypsometric tint. This is where real land-cover / style data plugs in later.
    vec3 c = mix(vec3(0.06, 0.22, 0.05), vec3(0.30, 0.22, 0.12), smoothstep(0.15, 0.50, h));
    c = mix(c, vec3(0.85, 0.87, 0.90), smoothstep(0.65, 0.90, h));
    c = mix(c, vec3(0.20, 0.18, 0.16), smoothstep(0.25, 0.55, 1.0 - n.y));   // steep = rock
    c = mix(c, vec3(0.01, 0.08, 0.25), step(vHeight, 1.0));                   // sea level

    float diff = max(dot(n, normalize(pc.lightDir.xyz)), 0.0);
    outColor = vec4(c * (0.25 + 0.85 * diff), 1.0);
}
