cmake_minimum_required(VERSION 3.22.1)
project(vkmap LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(vkmap SHARED
    jni_bridge.cpp
    vk_renderer.cpp
    terrain.cpp)

# Pulls in the Android surface entry points from <vulkan/vulkan.h>
target_compile_definitions(vkmap PRIVATE VK_USE_PLATFORM_ANDROID_KHR=1)

target_link_libraries(vkmap android log vulkan)

# Android 15+ devices may use 16 KB pages
target_link_options(vkmap PRIVATE -Wl,-z,max-page-size=16384)
