#pragma once
#include <vulkan/vulkan.h>
#include <android/asset_manager.h>
#include <android/native_window.h>

#include <atomic>
#include <mutex>
#include <vector>

#include "camera.h"

class Renderer {
public:
    bool init(ANativeWindow* window, AAssetManager* assets);
    void destroy();

    void drawFrame();                                   // render thread only
    void requestResize() { resizePending_ = true; }     // any thread

    // Input (UI thread). Camera is mutex-guarded against the render thread.
    void pan(float dxPx, float dyPx);
    void zoom(float scale);
    void rotate(float radians);
    void tilt(float radians);

private:
    static constexpr int kFramesInFlight = 2;

    struct PushConstants {            // 96 bytes, under the 128-byte guaranteed minimum
        float viewProj[16];
        float lightDir[4];
        float params[4];
    };

    bool createInstance();
    bool createSurface();
    bool pickPhysicalDevice();
    bool createDevice();
    bool createCommandResources();
    bool createSwapchain();
    bool createDepth();
    bool createRenderPass();
    bool createFramebuffers();
    bool createPipeline();
    bool uploadTerrain();
    bool recreateSwapchain();
    void destroySwapchainResources();

    bool createBuffer(VkDeviceSize size, VkBufferUsageFlags usage, VkBuffer& buf, VkDeviceMemory& mem, const void* data);
    bool findMemoryType(uint32_t typeBits, VkMemoryPropertyFlags props, uint32_t& out) const;
    VkShaderModule loadShader(const char* assetPath);
    void record(VkCommandBuffer cmd, uint32_t imageIndex);

    ANativeWindow* window_ = nullptr;
    AAssetManager* assets_ = nullptr;

    VkInstance       instance_ = VK_NULL_HANDLE;
    VkSurfaceKHR     surface_  = VK_NULL_HANDLE;
    VkPhysicalDevice phys_     = VK_NULL_HANDLE;
    VkDevice         device_   = VK_NULL_HANDLE;
    VkQueue          queue_    = VK_NULL_HANDLE;
    uint32_t         queueFamily_ = 0;

    VkSwapchainKHR swapchain_ = VK_NULL_HANDLE;
    VkFormat       colorFormat_ = VK_FORMAT_UNDEFINED;
    VkExtent2D     extent_{};
    std::vector<VkImage>       images_;
    std::vector<VkImageView>   views_;
    std::vector<VkFramebuffer> framebuffers_;
    std::vector<VkSemaphore>   renderDone_;      // one per swapchain image

    VkFormat       depthFormat_ = VK_FORMAT_UNDEFINED;
    VkImage        depthImage_  = VK_NULL_HANDLE;
    VkDeviceMemory depthMem_    = VK_NULL_HANDLE;
    VkImageView    depthView_   = VK_NULL_HANDLE;

    VkRenderPass     renderPass_ = VK_NULL_HANDLE;
    VkPipelineLayout pipelineLayout_ = VK_NULL_HANDLE;
    VkPipeline       pipeline_ = VK_NULL_HANDLE;

    VkCommandPool   cmdPool_ = VK_NULL_HANDLE;
    VkCommandBuffer cmds_[kFramesInFlight]{};
    VkSemaphore     imageAvailable_[kFramesInFlight]{};
    VkFence         inFlight_[kFramesInFlight]{};
    uint32_t        frame_ = 0;

    VkBuffer       vertexBuf_ = VK_NULL_HANDLE, indexBuf_ = VK_NULL_HANDLE;
    VkDeviceMemory vertexMem_ = VK_NULL_HANDLE, indexMem_ = VK_NULL_HANDLE;
    uint32_t       indexCount_ = 0;
    float          maxHeight_ = 1400.f;

    bool ready_ = false;
    std::atomic<bool>     resizePending_{false};
    std::atomic<uint32_t> viewportH_{1};

    std::mutex  camMutex_;
    OrbitCamera camera_;
};
