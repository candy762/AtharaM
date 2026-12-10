#include "terrain.h"
#include "vkmath.h"
#include <algorithm>
#include <cmath>

namespace {

uint32_t hash2(int x, int y, uint32_t seed) {
    uint32_t h = static_cast<uint32_t>(x) * 374761393u + static_cast<uint32_t>(y) * 668265263u + seed * 2246822519u;
    h = (h ^ (h >> 13)) * 1274126177u;
    return h ^ (h >> 16);
}

float corner(int x, int y, uint32_t seed) {
    return static_cast<float>(hash2(x, y, seed)) / 4294967295.f;
}

float valueNoise(float x, float y, uint32_t seed) {
    int xi = static_cast<int>(std::floor(x));
    int yi = static_cast<int>(std::floor(y));
    float xf = x - xi, yf = y - yi;
    float u = xf * xf * (3.f - 2.f * xf);
    float v = yf * yf * (3.f - 2.f * yf);
    float a = corner(xi, yi, seed),     b = corner(xi + 1, yi, seed);
    float c = corner(xi, yi + 1, seed), d = corner(xi + 1, yi + 1, seed);
    return (a + (b - a) * u) + ((c + (d - c) * u) - (a + (b - a) * u)) * v;
}

} // namespace

float ProceduralHeight::sample(double x, double z) const {
    float px = static_cast<float>(x) / 5000.f;
    float pz = static_cast<float>(z) / 5000.f;
    float amp = 0.5f, sum = 0.f, norm = 0.f;
    for (int o = 0; o < 6; ++o) {
        sum += amp * valueNoise(px, pz, seed_ + o);
        norm += amp;
        amp *= 0.5f;
        px *= 2.f; pz *= 2.f;
    }
    float h = sum / norm;                          // ~0..1
    h = std::max(h - 0.38f, 0.f) / 0.62f;          // flat sea below threshold
    return std::pow(h, 1.5f) * maxHeight_;
}

TerrainMesh buildTerrainMesh(const HeightSource& src, int res, float halfExtent, float maxHeight) {
    TerrainMesh mesh;
    mesh.maxHeight = maxHeight;
    mesh.vertices.resize(static_cast<size_t>(res) * res);

    const float step = 2.f * halfExtent / (res - 1);
    for (int j = 0; j < res; ++j) {
        for (int i = 0; i < res; ++i) {
            double x = -halfExtent + i * step;
            double z = -halfExtent + j * step;
            float h  = src.sample(x, z);

            // Central-difference normal, sampled from the source (no neighbour lookups needed)
            float hl = src.sample(x - step, z), hr = src.sample(x + step, z);
            float hd = src.sample(x, z - step), hu = src.sample(x, z + step);
            Vec3 n = normalize(Vec3{-(hr - hl) / (2.f * step), 1.f, -(hu - hd) / (2.f * step)});

            TerrainVertex& v = mesh.vertices[static_cast<size_t>(j) * res + i];
            v.pos[0] = static_cast<float>(x); v.pos[1] = h; v.pos[2] = static_cast<float>(z);
            v.normal[0] = n.x; v.normal[1] = n.y; v.normal[2] = n.z;
        }
    }

    mesh.indices.reserve(static_cast<size_t>(res - 1) * (res - 1) * 6);
    for (int j = 0; j < res - 1; ++j) {
        for (int i = 0; i < res - 1; ++i) {
            uint32_t i0 = j * res + i, i1 = i0 + 1, i2 = i0 + res, i3 = i2 + 1;
            mesh.indices.insert(mesh.indices.end(), {i0, i2, i1, i1, i2, i3});
        }
    }
    return mesh;
}
