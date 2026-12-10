// Terrain mesh generation. HeightSource is the seam where real DEM tiles plug in later.
#pragma once
#include <cstdint>
#include <vector>

struct TerrainVertex {
    float pos[3];
    float normal[3];
};

struct TerrainMesh {
    std::vector<TerrainVertex> vertices;
    std::vector<uint32_t> indices;
    float maxHeight = 1.f;
};

class HeightSource {
public:
    virtual ~HeightSource() = default;
    // World-space metres in, height in metres out.
    virtual float sample(double x, double z) const = 0;
};

// Stand-in for a DEM: deterministic fBm value noise with a flat "sea" below a threshold.
// TODO(milestone 2): DemTileHeight : HeightSource reading real elevation tiles,
//                    with this noise as the sub-resolution detail amplifier.
class ProceduralHeight : public HeightSource {
public:
    explicit ProceduralHeight(uint32_t seed = 1337u, float maxHeight = 1400.f)
        : seed_(seed), maxHeight_(maxHeight) {}
    float sample(double x, double z) const override;
    float maxHeight() const { return maxHeight_; }
private:
    uint32_t seed_;
    float maxHeight_;
};

// res x res vertices covering [-halfExtent, +halfExtent] on both X and Z.
TerrainMesh buildTerrainMesh(const HeightSource& src, int res, float halfExtent, float maxHeight);
