#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <atomic>
#include <memory>
#include <thread>

#include "vk_renderer.h"

// All JNI calls arrive on the UI thread, so start/stop/input never race each other.
// The render thread only touches the Renderer through drawFrame().
namespace {
std::unique_ptr<Renderer> g_renderer;
std::thread g_thread;
std::atomic<bool> g_running{false};
ANativeWindow* g_window = nullptr;

void stopInternal() {
    g_running = false;
    if (g_thread.joinable()) g_thread.join();
    if (g_renderer) { g_renderer->destroy(); g_renderer.reset(); }
    if (g_window) { ANativeWindow_release(g_window); g_window = nullptr; }
}
} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_org_example_vkmap_NativeBridge_start(JNIEnv* env, jobject, jobject surface, jobject assetManager) {
    stopInternal();
    g_window = ANativeWindow_fromSurface(env, surface);
    AAssetManager* assets = AAssetManager_fromJava(env, assetManager);

    g_renderer = std::make_unique<Renderer>();
    if (!g_renderer->init(g_window, assets)) {
        __android_log_print(ANDROID_LOG_ERROR, "VkMap", "Renderer init failed");
        stopInternal();
        return;
    }
    g_running = true;
    g_thread = std::thread([] {
        while (g_running) g_renderer->drawFrame();
    });
}

JNIEXPORT void JNICALL
Java_org_example_vkmap_NativeBridge_resize(JNIEnv*, jobject, jint, jint) {
    if (g_renderer) g_renderer->requestResize();
}

JNIEXPORT void JNICALL
Java_org_example_vkmap_NativeBridge_stop(JNIEnv*, jobject) { stopInternal(); }

JNIEXPORT void JNICALL
Java_org_example_vkmap_NativeBridge_pan(JNIEnv*, jobject, jfloat dx, jfloat dy) {
    if (g_renderer) g_renderer->pan(dx, dy);
}
JNIEXPORT void JNICALL
Java_org_example_vkmap_NativeBridge_zoom(JNIEnv*, jobject, jfloat s) {
    if (g_renderer) g_renderer->zoom(s);
}
JNIEXPORT void JNICALL
Java_org_example_vkmap_NativeBridge_rotate(JNIEnv*, jobject, jfloat r) {
    if (g_renderer) g_renderer->rotate(r);
}
JNIEXPORT void JNICALL
Java_org_example_vkmap_NativeBridge_tilt(JNIEnv*, jobject, jfloat r) {
    if (g_renderer) g_renderer->tilt(r);
}

} // extern "C"
