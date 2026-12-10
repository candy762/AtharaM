#include "vk_renderer.h"
#include "terrain.h"

#include <android/log.h>

#include <algorithm>
#include <cstddef>
#include <chrono>
#include <cstring>
#include <thread>

#define LOG_TAG "VkMap"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define VK_CHECK(x)                                                                  \
    do {                                                                             \
        VkResult r_ = (x);                                                           \
        if (r_ != VK_SUCCESS) {                                                      \
            LOGE("%s failed: VkResult=%d (%s:%d)", #x, (int)r_, __FILE__, __LINE__); \
            return false;                                                            \
        }                                                                            \
    } while (0)

// ---------------------------------------------------------------------------------------
// Lifecycle
// ---------------------------------------------------------------------------------------

bool Renderer::init(ANativeWindow* window, AAssetManager* assets) {
    window_ = window;
    assets_ = assets;

    if (!createInstance())         return false;
    if (!createSurface())          return false;
    if (!pickPhysicalDevice())     return false;
    if (!createDevice())           return false;
    if (!createCommandResources()) return false;
    if (!createSwapchain())        return false;
    if (!createRenderPass())       return false;
    if (!createDepth())            return false;
    if (!createFramebuffers())     return false;
    if (!createPipeline())         return false;
    if (!uploadTerrain())          return false;

    ready_ = (swapchain_ != VK_NULL_HANDLE);
    LOGI("Renderer ready: %ux%u", extent_.width, extent_.height);
    return true;
}

// Safe on a partially initialised renderer. The object is discarded afterwards.
void Renderer::destroy() {
    ready_ = false;
    if (device_ != VK_NULL_HANDLE) {
        vkDeviceWaitIdle(device_);
        destroySwapchainResources();

        if (vertexBuf_) vkDestroyBuffer(device_, vertexBuf_, nullptr);
        if (vertexMem_) vkFreeMemory(device_, vertexMem_, nullptr);
        if (indexBuf_)  vkDestroyBuffer(device_, indexBuf_, nullptr);
        if (indexMem_)  vkFreeMemory(device_, indexMem_, nullptr);
        if (pipeline_)       vkDestroyPipeline(device_, pipeline_, nullptr);
        if (pipelineLayout_) vkDestroyPipelineLayout(device_, pipelineLayout_, nullptr);
        if (renderPass_)     vkDestroyRenderPass(device_, renderPass_, nullptr);

        for (int i = 0; i < kFramesInFlight; ++i) {
            if (imageAvailable_[i]) vkDestroySemaphore(device_, imageAvailable_[i], nullptr);
            if (inFlight_[i])       vkDestroyFence(device_, inFlight_[i], nullptr);
        }
        if (cmdPool_) vkDestroyCommandPool(device_, cmdPool_, nullptr);
        vkDestroyDevice(device_, nullptr);
        device_ = VK_NULL_HANDLE;
    }
    if (instance_ != VK_NULL_HANDLE) {
        if (surface_) vkDestroySurfaceKHR(instance_, surface_, nullptr);
        vkDestroyInstance(instance_, nullptr);
        instance_ = VK_NULL_HANDLE;
        surface_ = VK_NULL_HANDLE;
    }
}

// ---------------------------------------------------------------------------------------
// Input (UI thread)
// ---------------------------------------------------------------------------------------

void Renderer::pan(float dx, float dy) {
    std::lock_guard<std::mutex> lock(camMutex_);
    camera_.pan(dx, dy, static_cast<float>(viewportH_.load()));
}
void Renderer::zoom(float s)   { std::lock_guard<std::mutex> l(camMutex_); camera_.zoom(s); }
void Renderer::rotate(float r) { std::lock_guard<std::mutex> l(camMutex_); camera_.rotate(r); }
void Renderer::tilt(float r)   { std::lock_guard<std::mutex> l(camMutex_); camera_.tilt(r); }

// ---------------------------------------------------------------------------------------
// Device setup
// ---------------------------------------------------------------------------------------

bool Renderer::createInstance() {
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "VkMap";
    app.apiVersion = VK_API_VERSION_1_1;

    // TODO: enable VK_LAYER_KHRONOS_validation in debug builds (package the layer in jniLibs).
    const char* exts[] = {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_ANDROID_SURFACE_EXTENSION_NAME};

    VkInstanceCreateInfo ci{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ci.pApplicationInfo = &app;
    ci.enabledExtensionCount = 2;
    ci.ppEnabledExtensionNames = exts;
    VK_CHECK(vkCreateInstance(&ci, nullptr, &instance_));
    return true;
}

bool Renderer::createSurface() {
    VkAndroidSurfaceCreateInfoKHR ci{VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
    ci.window = window_;
    VK_CHECK(vkCreateAndroidSurfaceKHR(instance_, &ci, nullptr, &surface_));
    return true;
}

bool Renderer::pickPhysicalDevice() {
    uint32_t n = 0;
    VK_CHECK(vkEnumeratePhysicalDevices(instance_, &n, nullptr));
    if (n == 0) { LOGE("No Vulkan devices"); return false; }
    std::vector<VkPhysicalDevice> devs(n);
    VK_CHECK(vkEnumeratePhysicalDevices(instance_, &n, devs.data()));

    for (VkPhysicalDevice d : devs) {
        uint32_t qn = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(d, &qn, nullptr);
        std::vector<VkQueueFamilyProperties> props(qn);
        vkGetPhysicalDeviceQueueFamilyProperties(d, &qn, props.data());
        for (uint32_t i = 0; i < qn; ++i) {
            VkBool32 present = VK_FALSE;
            vkGetPhysicalDeviceSurfaceSupportKHR(d, i, surface_, &present);
            if ((props[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) && present) {
                phys_ = d;
                queueFamily_ = i;
                VkPhysicalDeviceProperties dp;
                vkGetPhysicalDeviceProperties(d, &dp);
                LOGI("GPU: %s (Vulkan %u.%u)", dp.deviceName,
                     VK_VERSION_MAJOR(dp.apiVersion), VK_VERSION_MINOR(dp.apiVersion));
                return true;
            }
        }
    }
    LOGE("No suitable queue family");
    return false;
}

bool Renderer::createDevice() {
    float prio = 1.f;
    VkDeviceQueueCreateInfo qi{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    qi.queueFamilyIndex = queueFamily_;
    qi.queueCount = 1;
    qi.pQueuePriorities = &prio;

    const char* exts[] = {VK_KHR_SWAPCHAIN_EXTENSION_NAME};
    VkDeviceCreateInfo ci{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    ci.queueCreateInfoCount = 1;
    ci.pQueueCreateInfos = &qi;
    ci.enabledExtensionCount = 1;
    ci.ppEnabledExtensionNames = exts;
    VK_CHECK(vkCreateDevice(phys_, &ci, nullptr, &device_));
    vkGetDeviceQueue(device_, queueFamily_, 0, &queue_);
    return true;
}

bool Renderer::createCommandResources() {
    VkCommandPoolCreateInfo pi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pi.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    pi.queueFamilyIndex = queueFamily_;
    VK_CHECK(vkCreateCommandPool(device_, &pi, nullptr, &cmdPool_));

    VkCommandBufferAllocateInfo ai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    ai.commandPool = cmdPool_;
    ai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    ai.commandBufferCount = kFramesInFlight;
    VK_CHECK(vkAllocateCommandBuffers(device_, &ai, cmds_));

    VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    VkFenceCreateInfo fi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    fi.flags = VK_FENCE_CREATE_SIGNALED_BIT;
    for (int i = 0; i < kFramesInFlight; ++i) {
        VK_CHECK(vkCreateSemaphore(device_, &si, nullptr, &imageAvailable_[i]));
        VK_CHECK(vkCreateFence(device_, &fi, nullptr, &inFlight_[i]));
    }
    return true;
}

// ---------------------------------------------------------------------------------------
// Swapchain and size-dependent resources
// ---------------------------------------------------------------------------------------

bool Renderer::createSwapchain() {
    VkSurfaceCapabilitiesKHR caps;
    VK_CHECK(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(phys_, surface_, &caps));

    extent_ = caps.currentExtent;
    if (extent_.width == 0xFFFFFFFFu) {
        extent_.width  = static_cast<uint32_t>(ANativeWindow_getWidth(window_));
        extent_.height = static_cast<uint32_t>(ANativeWindow_getHeight(window_));
    }
    extent_.width  = std::clamp(extent_.width,  caps.minImageExtent.width,  caps.maxImageExtent.width);
    extent_.height = std::clamp(extent_.height, caps.minImageExtent.height, caps.maxImageExtent.height);
    viewportH_ = std::max(extent_.height, 1u);
    if (extent_.width == 0 || extent_.height == 0) { swapchain_ = VK_NULL_HANDLE; return true; }

    // Prefer an sRGB 8-bit format (shader output is treated as linear)
    uint32_t fn = 0;
    VK_CHECK(vkGetPhysicalDeviceSurfaceFormatsKHR(phys_, surface_, &fn, nullptr));
    std::vector<VkSurfaceFormatKHR> formats(fn);
    VK_CHECK(vkGetPhysicalDeviceSurfaceFormatsKHR(phys_, surface_, &fn, formats.data()));
    VkSurfaceFormatKHR chosen = formats[0];
    for (const auto& f : formats) {
        if (f.format == VK_FORMAT_R8G8B8A8_SRGB || f.format == VK_FORMAT_B8G8R8A8_SRGB) { chosen = f; break; }
    }
    colorFormat_ = chosen.format;

    VkCompositeAlphaFlagBitsKHR alpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
    if (!(caps.supportedCompositeAlpha & alpha)) alpha = VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;

    // Portrait-locked app: ask for identity. TODO: honour caps.currentTransform (pre-rotation)
    // to support landscape without a compositor blit.
    VkSurfaceTransformFlagBitsKHR pre = (caps.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR)
        ? VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR : caps.currentTransform;

    uint32_t count = caps.minImageCount + 1;
    if (caps.maxImageCount > 0) count = std::min(count, caps.maxImageCount);

    VkSwapchainCreateInfoKHR ci{VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
    ci.surface = surface_;
    ci.minImageCount = count;
    ci.imageFormat = chosen.format;
    ci.imageColorSpace = chosen.colorSpace;
    ci.imageExtent = extent_;
    ci.imageArrayLayers = 1;
    ci.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    ci.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ci.preTransform = pre;
    ci.compositeAlpha = alpha;
    ci.presentMode = VK_PRESENT_MODE_FIFO_KHR;   // vsync, always available
    ci.clipped = VK_TRUE;
    VK_CHECK(vkCreateSwapchainKHR(device_, &ci, nullptr, &swapchain_));

    uint32_t in = 0;
    VK_CHECK(vkGetSwapchainImagesKHR(device_, swapchain_, &in, nullptr));
    images_.resize(in);
    VK_CHECK(vkGetSwapchainImagesKHR(device_, swapchain_, &in, images_.data()));

    views_.resize(in);
    renderDone_.resize(in);
    VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    for (uint32_t i = 0; i < in; ++i) {
        VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
        vi.image = images_[i];
        vi.viewType = VK_IMAGE_VIEW_TYPE_2D;
        vi.format = colorFormat_;
        vi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        VK_CHECK(vkCreateImageView(device_, &vi, nullptr, &views_[i]));
        VK_CHECK(vkCreateSemaphore(device_, &si, nullptr, &renderDone_[i]));
    }
    return true;
}

bool Renderer::createDepth() {
    if (swapchain_ == VK_NULL_HANDLE) return true;

    if (depthFormat_ == VK_FORMAT_UNDEFINED) {
        const VkFormat candidates[] = {VK_FORMAT_D32_SFLOAT, VK_FORMAT_D32_SFLOAT_S8_UINT, VK_FORMAT_D24_UNORM_S8_UINT};
        for (VkFormat f : candidates) {
            VkFormatProperties p;
            vkGetPhysicalDeviceFormatProperties(phys_, f, &p);
            if (p.optimalTilingFeatures & VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) { depthFormat_ = f; break; }
        }
        if (depthFormat_ == VK_FORMAT_UNDEFINED) { LOGE("No depth format"); return false; }
    }

    VkImageCreateInfo ii{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ii.imageType = VK_IMAGE_TYPE_2D;
    ii.format = depthFormat_;
    ii.extent = {extent_.width, extent_.height, 1};
    ii.mipLevels = 1;
    ii.arrayLayers = 1;
    ii.samples = VK_SAMPLE_COUNT_1_BIT;
    ii.tiling = VK_IMAGE_TILING_OPTIMAL;
    ii.usage = VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
    ii.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ii.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    VK_CHECK(vkCreateImage(device_, &ii, nullptr, &depthImage_));

    VkMemoryRequirements req;
    vkGetImageMemoryRequirements(device_, depthImage_, &req);
    uint32_t type = 0;
    if (!findMemoryType(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, type)) return false;
    VkMemoryAllocateInfo mi{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    mi.allocationSize = req.size;
    mi.memoryTypeIndex = type;
    VK_CHECK(vkAllocateMemory(device_, &mi, nullptr, &depthMem_));
    VK_CHECK(vkBindImageMemory(device_, depthImage_, depthMem_, 0));

    bool hasStencil = depthFormat_ != VK_FORMAT_D32_SFLOAT;
    VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    vi.image = depthImage_;
    vi.viewType = VK_IMAGE_VIEW_TYPE_2D;
    vi.format = depthFormat_;
    vi.subresourceRange = {VK_IMAGE_ASPECT_DEPTH_BIT | (hasStencil ? VK_IMAGE_ASPECT_STENCIL_BIT : 0u), 0, 1, 0, 1};
    VK_CHECK(vkCreateImageView(device_, &vi, nullptr, &depthView_));
    return true;
}

bool Renderer::createRenderPass() {
    if (renderPass_ != VK_NULL_HANDLE) return true;   // format never changes across recreation
    // Depth format must be known before the render pass is built.
    if (depthFormat_ == VK_FORMAT_UNDEFINED) {
        const VkFormat candidates[] = {VK_FORMAT_D32_SFLOAT, VK_FORMAT_D32_SFLOAT_S8_UINT, VK_FORMAT_D24_UNORM_S8_UINT};
        for (VkFormat f : candidates) {
            VkFormatProperties p;
            vkGetPhysicalDeviceFormatProperties(phys_, f, &p);
            if (p.optimalTilingFeatures & VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) { depthFormat_ = f; break; }
        }
        if (depthFormat_ == VK_FORMAT_UNDEFINED) { LOGE("No depth format"); return false; }
    }
    if (colorFormat_ == VK_FORMAT_UNDEFINED) return true;   // surface had zero size; retry later

    VkAttachmentDescription att[2]{};
    att[0].format = colorFormat_;
    att[0].samples = VK_SAMPLE_COUNT_1_BIT;
    att[0].loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
    att[0].storeOp = VK_ATTACHMENT_STORE_OP_STORE;
    att[0].stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    att[0].stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    att[0].initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    att[0].finalLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;

    att[1].format = depthFormat_;
    att[1].samples = VK_SAMPLE_COUNT_1_BIT;
    att[1].loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
    att[1].storeOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    att[1].stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    att[1].stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    att[1].initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    att[1].finalLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;

    VkAttachmentReference colorRef{0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
    VkAttachmentReference depthRef{1, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL};

    VkSubpassDescription sub{};
    sub.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
    sub.colorAttachmentCount = 1;
    sub.pColorAttachments = &colorRef;
    sub.pDepthStencilAttachment = &depthRef;

    VkSubpassDependency dep{};
    dep.srcSubpass = VK_SUBPASS_EXTERNAL;
    dep.dstSubpass = 0;
    dep.srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT;
    dep.dstStageMask = dep.srcStageMask;
    dep.srcAccessMask = 0;
    dep.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;

    VkRenderPassCreateInfo ci{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
    ci.attachmentCount = 2;
    ci.pAttachments = att;
    ci.subpassCount = 1;
    ci.pSubpasses = &sub;
    ci.dependencyCount = 1;
    ci.pDependencies = &dep;
    VK_CHECK(vkCreateRenderPass(device_, &ci, nullptr, &renderPass_));
    return true;
}

bool Renderer::createFramebuffers() {
    if (swapchain_ == VK_NULL_HANDLE || renderPass_ == VK_NULL_HANDLE) return true;
    framebuffers_.resize(views_.size());
    for (size_t i = 0; i < views_.size(); ++i) {
        VkImageView atts[] = {views_[i], depthView_};
        VkFramebufferCreateInfo fi{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
        fi.renderPass = renderPass_;
        fi.attachmentCount = 2;
        fi.pAttachments = atts;
        fi.width = extent_.width;
        fi.height = extent_.height;
        fi.layers = 1;
        VK_CHECK(vkCreateFramebuffer(device_, &fi, nullptr, &framebuffers_[i]));
    }
    return true;
}

void Renderer::destroySwapchainResources() {
    for (auto fb : framebuffers_) vkDestroyFramebuffer(device_, fb, nullptr);
    framebuffers_.clear();
    if (depthView_)  { vkDestroyImageView(device_, depthView_, nullptr);  depthView_ = VK_NULL_HANDLE; }
    if (depthImage_) { vkDestroyImage(device_, depthImage_, nullptr);     depthImage_ = VK_NULL_HANDLE; }
    if (depthMem_)   { vkFreeMemory(device_, depthMem_, nullptr);         depthMem_ = VK_NULL_HANDLE; }
    for (auto v : views_) vkDestroyImageView(device_, v, nullptr);
    views_.clear();
    for (auto s : renderDone_) vkDestroySemaphore(device_, s, nullptr);
    renderDone_.clear();
    images_.clear();
    if (swapchain_) { vkDestroySwapchainKHR(device_, swapchain_, nullptr); swapchain_ = VK_NULL_HANDLE; }
}

bool Renderer::recreateSwapchain() {
    vkDeviceWaitIdle(device_);
    destroySwapchainResources();
    if (!createSwapchain())    return false;
    if (!createRenderPass())   return false;
    if (!createDepth())        return false;
    if (!createFramebuffers()) return false;
    return true;
}

// ---------------------------------------------------------------------------------------
// Pipeline, buffers, terrain upload
// ---------------------------------------------------------------------------------------

VkShaderModule Renderer::loadShader(const char* path) {
    AAsset* a = AAssetManager_open(assets_, path, AASSET_MODE_BUFFER);
    if (!a) { LOGE("Missing shader asset: %s", path); return VK_NULL_HANDLE; }
    size_t len = AAsset_getLength(a);
    std::vector<uint32_t> code((len + 3) / 4);
    std::memcpy(code.data(), AAsset_getBuffer(a), len);
    AAsset_close(a);

    VkShaderModuleCreateInfo ci{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
    ci.codeSize = len;
    ci.pCode = code.data();
    VkShaderModule m = VK_NULL_HANDLE;
    if (vkCreateShaderModule(device_, &ci, nullptr, &m) != VK_SUCCESS) {
        LOGE("vkCreateShaderModule failed: %s", path);
        return VK_NULL_HANDLE;
    }
    return m;
}

bool Renderer::createPipeline() {
    if (renderPass_ == VK_NULL_HANDLE) { LOGE("No render pass"); return false; }

    VkShaderModule vs = loadShader("shaders/terrain.vert.spv");
    VkShaderModule fs = loadShader("shaders/terrain.frag.spv");
    if (!vs || !fs) {
        if (vs) vkDestroyShaderModule(device_, vs, nullptr);
        if (fs) vkDestroyShaderModule(device_, fs, nullptr);
        return false;
    }

    VkPipelineShaderStageCreateInfo stages[2]{};
    stages[0].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
    stages[0].module = vs;
    stages[0].pName = "main";
    stages[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
    stages[1].module = fs;
    stages[1].pName = "main";

    VkVertexInputBindingDescription bind{0, sizeof(TerrainVertex), VK_VERTEX_INPUT_RATE_VERTEX};
    VkVertexInputAttributeDescription attrs[2] = {
        {0, 0, VK_FORMAT_R32G32B32_SFLOAT, offsetof(TerrainVertex, pos)},
        {1, 0, VK_FORMAT_R32G32B32_SFLOAT, offsetof(TerrainVertex, normal)},
    };
    VkPipelineVertexInputStateCreateInfo vin{VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
    vin.vertexBindingDescriptionCount = 1;
    vin.pVertexBindingDescriptions = &bind;
    vin.vertexAttributeDescriptionCount = 2;
    vin.pVertexAttributeDescriptions = attrs;

    VkPipelineInputAssemblyStateCreateInfo ia{VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO};
    ia.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;

    VkPipelineViewportStateCreateInfo vp{VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO};
    vp.viewportCount = 1;
    vp.scissorCount = 1;

    VkPipelineRasterizationStateCreateInfo rs{VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO};
    rs.polygonMode = VK_POLYGON_MODE_FILL;
    rs.cullMode = VK_CULL_MODE_NONE;    // TODO: enable back-face culling once winding is verified
    rs.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
    rs.lineWidth = 1.f;

    VkPipelineMultisampleStateCreateInfo ms{VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO};
    ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;

    VkPipelineDepthStencilStateCreateInfo ds{VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO};
    ds.depthTestEnable = VK_TRUE;
    ds.depthWriteEnable = VK_TRUE;
    ds.depthCompareOp = VK_COMPARE_OP_LESS;

    VkPipelineColorBlendAttachmentState cba{};
    cba.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT |
                         VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;
    VkPipelineColorBlendStateCreateInfo cb{VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO};
    cb.attachmentCount = 1;
    cb.pAttachments = &cba;

    VkDynamicState dyn[] = {VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR};
    VkPipelineDynamicStateCreateInfo dy{VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO};
    dy.dynamicStateCount = 2;
    dy.pDynamicStates = dyn;

    VkPushConstantRange pcr{VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(PushConstants)};
    VkPipelineLayoutCreateInfo li{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    li.pushConstantRangeCount = 1;
    li.pPushConstantRanges = &pcr;
    if (vkCreatePipelineLayout(device_, &li, nullptr, &pipelineLayout_) != VK_SUCCESS) {
        LOGE("vkCreatePipelineLayout failed");
        vkDestroyShaderModule(device_, vs, nullptr);
        vkDestroyShaderModule(device_, fs, nullptr);
        return false;
    }

    VkGraphicsPipelineCreateInfo pi{VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
    pi.stageCount = 2;
    pi.pStages = stages;
    pi.pVertexInputState = &vin;
    pi.pInputAssemblyState = &ia;
    pi.pViewportState = &vp;
    pi.pRasterizationState = &rs;
    pi.pMultisampleState = &ms;
    pi.pDepthStencilState = &ds;
    pi.pColorBlendState = &cb;
    pi.pDynamicState = &dy;
    pi.layout = pipelineLayout_;
    pi.renderPass = renderPass_;
    pi.subpass = 0;
    VkResult r = vkCreateGraphicsPipelines(device_, VK_NULL_HANDLE, 1, &pi, nullptr, &pipeline_);

    vkDestroyShaderModule(device_, vs, nullptr);
    vkDestroyShaderModule(device_, fs, nullptr);
    if (r != VK_SUCCESS) { LOGE("vkCreateGraphicsPipelines failed: %d", (int)r); return false; }
    return true;
}

bool Renderer::findMemoryType(uint32_t bits, VkMemoryPropertyFlags props, uint32_t& out) const {
    VkPhysicalDeviceMemoryProperties mp;
    vkGetPhysicalDeviceMemoryProperties(phys_, &mp);
    for (uint32_t i = 0; i < mp.memoryTypeCount; ++i) {
        if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & props) == props) { out = i; return true; }
    }
    LOGE("No memory type for props 0x%x", (unsigned)props);
    return false;
}

// Host-visible upload for simplicity. TODO: staging buffer + device-local memory (and a real
// allocator, e.g. VMA) once tiles stream in.
bool Renderer::createBuffer(VkDeviceSize size, VkBufferUsageFlags usage,
                            VkBuffer& buf, VkDeviceMemory& mem, const void* data) {
    VkBufferCreateInfo bi{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    bi.size = size;
    bi.usage = usage;
    bi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    VK_CHECK(vkCreateBuffer(device_, &bi, nullptr, &buf));

    VkMemoryRequirements req;
    vkGetBufferMemoryRequirements(device_, buf, &req);
    uint32_t type = 0;
    if (!findMemoryType(req.memoryTypeBits,
                        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, type))
        return false;

    VkMemoryAllocateInfo mi{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    mi.allocationSize = req.size;
    mi.memoryTypeIndex = type;
    VK_CHECK(vkAllocateMemory(device_, &mi, nullptr, &mem));
    VK_CHECK(vkBindBufferMemory(device_, buf, mem, 0));

    void* p = nullptr;
    VK_CHECK(vkMapMemory(device_, mem, 0, size, 0, &p));
    std::memcpy(p, data, static_cast<size_t>(size));
    vkUnmapMemory(device_, mem);
    return true;
}

bool Renderer::uploadTerrain() {
    ProceduralHeight height(1337u, 1400.f);
    maxHeight_ = height.maxHeight();
    TerrainMesh mesh = buildTerrainMesh(height, 257, 10000.f, maxHeight_);
    indexCount_ = static_cast<uint32_t>(mesh.indices.size());
    LOGI("Terrain: %zu verts, %zu tris", mesh.vertices.size(), mesh.indices.size() / 3);

    if (!createBuffer(mesh.vertices.size() * sizeof(TerrainVertex), VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
                      vertexBuf_, vertexMem_, mesh.vertices.data())) return false;
    if (!createBuffer(mesh.indices.size() * sizeof(uint32_t), VK_BUFFER_USAGE_INDEX_BUFFER_BIT,
                      indexBuf_, indexMem_, mesh.indices.data())) return false;
    return true;
}

// ---------------------------------------------------------------------------------------
// Frame
// ---------------------------------------------------------------------------------------

void Renderer::record(VkCommandBuffer cmd, uint32_t imageIndex) {
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    vkBeginCommandBuffer(cmd, &bi);

    VkClearValue clears[2];
    clears[0].color = {{0.30f, 0.50f, 0.75f, 1.f}};     // sky
    clears[1].depthStencil = {1.f, 0};

    VkRenderPassBeginInfo rp{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
    rp.renderPass = renderPass_;
    rp.framebuffer = framebuffers_[imageIndex];
    rp.renderArea = {{0, 0}, extent_};
    rp.clearValueCount = 2;
    rp.pClearValues = clears;
    vkCmdBeginRenderPass(cmd, &rp, VK_SUBPASS_CONTENTS_INLINE);

    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline_);

    VkViewport vp{0.f, 0.f, static_cast<float>(extent_.width), static_cast<float>(extent_.height), 0.f, 1.f};
    VkRect2D sc{{0, 0}, extent_};
    vkCmdSetViewport(cmd, 0, 1, &vp);
    vkCmdSetScissor(cmd, 0, 1, &sc);

    PushConstants pc{};
    {
        std::lock_guard<std::mutex> lock(camMutex_);
        Mat4 vpm = camera_.viewProj(static_cast<float>(extent_.width) / static_cast<float>(extent_.height));
        std::memcpy(pc.viewProj, vpm.m, sizeof(pc.viewProj));
    }
    Vec3 l = normalize(Vec3{0.5f, 0.8f, 0.3f});
    pc.lightDir[0] = l.x; pc.lightDir[1] = l.y; pc.lightDir[2] = l.z;
    pc.params[0] = maxHeight_;
    vkCmdPushConstants(cmd, pipelineLayout_, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT,
                       0, sizeof(pc), &pc);

    VkDeviceSize off = 0;
    vkCmdBindVertexBuffers(cmd, 0, 1, &vertexBuf_, &off);
    vkCmdBindIndexBuffer(cmd, indexBuf_, 0, VK_INDEX_TYPE_UINT32);
    vkCmdDrawIndexed(cmd, indexCount_, 1, 0, 0, 0);

    vkCmdEndRenderPass(cmd);
    vkEndCommandBuffer(cmd);
}

void Renderer::drawFrame() {
    if (resizePending_.exchange(false)) {
        if (!recreateSwapchain()) { LOGE("Swapchain recreation failed"); ready_ = false; }
        else ready_ = (swapchain_ != VK_NULL_HANDLE);
    }
    if (!ready_) {
        std::this_thread::sleep_for(std::chrono::milliseconds(16));
        if (swapchain_ == VK_NULL_HANDLE) resizePending_ = true;   // surface was 0-sized, retry
        return;
    }

    vkWaitForFences(device_, 1, &inFlight_[frame_], VK_TRUE, UINT64_MAX);

    uint32_t imageIndex = 0;
    VkResult r = vkAcquireNextImageKHR(device_, swapchain_, UINT64_MAX, imageAvailable_[frame_],
                                       VK_NULL_HANDLE, &imageIndex);
    if (r == VK_ERROR_OUT_OF_DATE_KHR) { resizePending_ = true; return; }
    if (r != VK_SUCCESS && r != VK_SUBOPTIMAL_KHR) { LOGE("Acquire failed: %d", (int)r); return; }

    vkResetFences(device_, 1, &inFlight_[frame_]);
    vkResetCommandBuffer(cmds_[frame_], 0);
    record(cmds_[frame_], imageIndex);

    VkPipelineStageFlags waitStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.waitSemaphoreCount = 1;
    si.pWaitSemaphores = &imageAvailable_[frame_];
    si.pWaitDstStageMask = &waitStage;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmds_[frame_];
    si.signalSemaphoreCount = 1;
    si.pSignalSemaphores = &renderDone_[imageIndex];
    if (vkQueueSubmit(queue_, 1, &si, inFlight_[frame_]) != VK_SUCCESS) { LOGE("Submit failed"); return; }

    VkPresentInfoKHR pi{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
    pi.waitSemaphoreCount = 1;
    pi.pWaitSemaphores = &renderDone_[imageIndex];
    pi.swapchainCount = 1;
    pi.pSwapchains = &swapchain_;
    pi.pImageIndices = &imageIndex;
    r = vkQueuePresentKHR(queue_, &pi);
    if (r == VK_ERROR_OUT_OF_DATE_KHR || r == VK_SUBOPTIMAL_KHR) resizePending_ = true;

    frame_ = (frame_ + 1) % kFramesInFlight;
}
