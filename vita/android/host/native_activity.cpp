#include <android/log.h>
#include <android/native_activity.h>

namespace {

constexpr char kTag[] = "VitaAndroidHost";

void on_start(ANativeActivity*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "NativeActivity started; Vita runtime is not connected yet.");
}

void on_resume(ANativeActivity*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "NativeActivity resumed.");
}

void on_pause(ANativeActivity*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "NativeActivity paused.");
}

void on_stop(ANativeActivity*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "NativeActivity stopped.");
}

void on_destroy(ANativeActivity*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "NativeActivity destroyed.");
}

void on_window_created(ANativeActivity*, ANativeWindow*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "Native window created.");
}

void on_window_destroyed(ANativeActivity*, ANativeWindow*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "Native window destroyed.");
}

void on_input_created(ANativeActivity*, AInputQueue*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "Input queue created.");
}

void on_input_destroyed(ANativeActivity*, AInputQueue*) {
    __android_log_print(ANDROID_LOG_INFO, kTag, "Input queue destroyed.");
}

}  // namespace

extern "C" __attribute__((visibility("default")))
void ANativeActivity_onCreate(ANativeActivity* activity, void*, size_t) {
    if (!activity || !activity->callbacks) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Invalid NativeActivity initialization.");
        return;
    }

    activity->callbacks->onStart = on_start;
    activity->callbacks->onResume = on_resume;
    activity->callbacks->onPause = on_pause;
    activity->callbacks->onStop = on_stop;
    activity->callbacks->onDestroy = on_destroy;
    activity->callbacks->onNativeWindowCreated = on_window_created;
    activity->callbacks->onNativeWindowDestroyed = on_window_destroyed;
    activity->callbacks->onInputQueueCreated = on_input_created;
    activity->callbacks->onInputQueueDestroyed = on_input_destroyed;

    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "Vita Android host shell loaded (arm64-v8a). No Vita modules are loaded.");
}
