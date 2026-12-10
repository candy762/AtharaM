#version 450

layout(location = 0) in vec3 inPos;
layout(location = 1) in vec3 inNormal;

layout(push_constant) uniform PC {
    mat4 viewProj;
    vec4 lightDir;   // xyz = direction TO the light
    vec4 params;     // x = max terrain height (for color ramp)
} pc;

layout(location = 0) out vec3 vNormal;
layout(location = 1) out float vHeight;

void main() {
    gl_Position = pc.viewProj * vec4(inPos, 1.0);
    vNormal = inNormal;
    vHeight = inPos.y;
}
