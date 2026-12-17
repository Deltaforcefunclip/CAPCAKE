#include <jni.h>
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <mutex>

namespace {
std::atomic<jlong> g_generation{0};
std::atomic<jlong> g_latest_position_ms{0};
std::atomic<jlong> g_submitted{0};
std::atomic<jlong> g_cancelled{0};
std::mutex g_scheduler_mutex;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_kanzz_editor_NativeScrubScheduler_nativeSubmit(
        JNIEnv*, jobject, jlong position_ms) {
    std::lock_guard<std::mutex> lock(g_scheduler_mutex);
    const jlong generation = g_generation.fetch_add(1, std::memory_order_acq_rel) + 1;
    g_latest_position_ms.store(position_ms < 0 ? 0 : position_ms, std::memory_order_release);
    g_submitted.fetch_add(1, std::memory_order_relaxed);
    return generation;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_kanzz_editor_NativeScrubScheduler_nativeIsCurrent(
        JNIEnv*, jobject, jlong generation) {
    std::lock_guard<std::mutex> lock(g_scheduler_mutex);
    return g_generation.load(std::memory_order_acquire) == generation ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_kanzz_editor_NativeScrubScheduler_nativeCancel(
        JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_scheduler_mutex);
    const jlong generation = g_generation.fetch_add(1, std::memory_order_acq_rel) + 1;
    g_cancelled.fetch_add(1, std::memory_order_relaxed);
    return generation;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_kanzz_editor_NativeScrubScheduler_nativeStats(
        JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lock(g_scheduler_mutex);
    const jlong generation = g_generation.load(std::memory_order_acquire);
    const jlong position = g_latest_position_ms.load(std::memory_order_acquire);
    const jlong submitted = g_submitted.load(std::memory_order_relaxed);
    const jlong cancelled = g_cancelled.load(std::memory_order_relaxed);
    char buffer[192];
    snprintf(buffer, sizeof(buffer),
             "generation=%lld;latestPositionMs=%lld;submitted=%lld;cancelled=%lld",
             static_cast<long long>(generation),
             static_cast<long long>(position),
             static_cast<long long>(submitted),
             static_cast<long long>(cancelled));
    return env->NewStringUTF(buffer);
}
