// Orbit camera: look-at target on the ground plane, with distance (zoom), yaw (rotate)
// and pitch (tilt, 90 deg = straight down). All gesture math lives here.
#pragma once
#include <algorithm>
#include <cmath>
#include "vkmath.h"

struct OrbitCamera {
    Vec3  target{0.f, 300.f, 0.f};   // TODO: follow terrain height under target
    float distance = 6000.f;         // metres
    float yaw      = 0.f;            // radians
    float pitch    = 55.f * kDeg2Rad;
    float fovY     = 45.f * kDeg2Rad;

    static constexpr float kMinDist  = 150.f;
    static constexpr float kMaxDist  = 60000.f;
    static constexpr float kMinPitch = 8.f * kDeg2Rad;
    static constexpr float kMaxPitch = 89.f * kDeg2Rad;
    static constexpr float kWorldLimit = 12000.f;

    Vec3 eye() const {
        float cp = std::cos(pitch);
        return target + Vec3{cp * std::sin(yaw), std::sin(pitch), cp * std::cos(yaw)} * distance;
    }

    // dx, dy in screen pixels (finger movement). Content follows the finger.
    void pan(float dx, float dy, float viewportH) {
        float metresPerPx = 2.f * distance * std::tan(fovY * 0.5f) / std::max(viewportH, 1.f);
        Vec3 fwd{-std::sin(yaw), 0.f, -std::cos(yaw)};
        Vec3 right{std::cos(yaw), 0.f, -std::sin(yaw)};
        float foreshortening = 1.f / std::max(std::sin(pitch), 0.25f);
        target = target - right * (dx * metresPerPx) + fwd * (dy * metresPerPx * foreshortening);
        target.x = std::clamp(target.x, -kWorldLimit, kWorldLimit);
        target.z = std::clamp(target.z, -kWorldLimit, kWorldLimit);
    }

    void zoom(float scale) {
        if (scale > 0.f) distance = std::clamp(distance / scale, kMinDist, kMaxDist);
    }
    void rotate(float radians) { yaw += radians; }   // flip sign here if twist feels inverted
    void tilt(float radians)   { pitch = std::clamp(pitch + radians, kMinPitch, kMaxPitch); }

    Mat4 viewProj(float aspect) const {
        float nearP = std::max(10.f, distance * 0.02f);
        float farP  = 250000.f;
        Mat4 v = lookAt(eye(), target, Vec3{0.f, 1.f, 0.f});
        Mat4 p = perspectiveVk(fovY, aspect, nearP, farP);
        return mul(p, v);
    }
};
