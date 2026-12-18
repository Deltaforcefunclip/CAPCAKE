#include <jni.h>
#include <android/native_window_jni.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaFormat.h>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <cstdint>
#include <mutex>
#include <memory>
#include <string>
#include <thread>
#include <unistd.h>
#include <sys/stat.h>
#include <vector>
#include <android/log.h>

#define TAG "CupcakeScrub"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {
struct Decoder {
    AMediaExtractor* extractor = nullptr;
    AMediaCodec* codec = nullptr;
    ANativeWindow* window = nullptr;
    int ownedFd = -1;
    std::thread worker;
    std::atomic<bool> stopping{false};
    std::atomic<jlong> generation{0};
    std::atomic<jlong> targetUs{0};
    std::atomic<jlong> decoded{0};
    std::atomic<jlong> rendered{0};
    std::atomic<jlong> dropped{0};
    std::atomic<jlong> lastRenderedPtsUs{-1};
    std::atomic<jlong> lastRenderedGeneration{-1};
    std::atomic<int> workerError{0};
    std::mutex commandMutex;
    std::mutex frameMutex;
    std::condition_variable frameCondition;
    bool seekPending = false;
    int videoTrack = -1;
    int64_t durationUs = 0;
};

std::mutex g_mutex;
std::vector<std::pair<jlong, std::shared_ptr<Decoder>>> g_decoders;
std::atomic<jlong> g_nextHandle{1};

std::shared_ptr<Decoder> findDecoder(jlong handle) {
    std::lock_guard<std::mutex> lock(g_mutex);
    for (auto& item : g_decoders) if (item.first == handle) return item.second;
    return {};
}

void signalFrame(Decoder* d) {
    std::lock_guard<std::mutex> lock(d->frameMutex);
    d->frameCondition.notify_all();
}

bool configureDecoder(Decoder* d, int fd, jlong offset, jlong length, ANativeWindow* window) {
    // SAF providers can report UNKNOWN_LENGTH. Resolve regular-file size rather
    // than passing a negative/zero range into MediaExtractor.
    if (offset < 0) return false;
    if (length <= 0) {
        struct stat st {};
        if (fstat(fd, &st) != 0 || st.st_size <= offset) {
            LOGE("invalid descriptor range: offset=%lld length=%lld size=%lld errno=%d",
                 static_cast<long long>(offset), static_cast<long long>(length),
                 static_cast<long long>(st.st_size), errno);
            return false;
        }
        length = static_cast<jlong>(st.st_size) - offset;
    }
    if (length <= 0) return false;
    d->extractor = AMediaExtractor_new();
    if (!d->extractor) return false;
    const media_status_t sourceStatus = AMediaExtractor_setDataSourceFd(d->extractor, fd, offset, length);
    if (sourceStatus != AMEDIA_OK) {
        LOGE("setDataSourceFd failed: status=%d offset=%lld length=%lld",
             static_cast<int>(sourceStatus), static_cast<long long>(offset),
             static_cast<long long>(length));
        return false;
    }
    const size_t tracks = AMediaExtractor_getTrackCount(d->extractor);
    AMediaFormat* selected = nullptr;
    for (size_t i = 0; i < tracks; ++i) {
        AMediaFormat* format = AMediaExtractor_getTrackFormat(d->extractor, i);
        const char* mime = nullptr;
        if (format && AMediaFormat_getString(format, AMEDIAFORMAT_KEY_MIME, &mime) &&
            mime && strncmp(mime, "video/", 6) == 0) {
            d->videoTrack = static_cast<int>(i);
            selected = format;
            break;
        }
        if (format) AMediaFormat_delete(format);
    }
    if (!selected) return false;
    int64_t duration = 0;
    if (AMediaFormat_getInt64(selected, AMEDIAFORMAT_KEY_DURATION, &duration)) d->durationUs = duration;
    const char* mime = nullptr;
    if (!AMediaFormat_getString(selected, AMEDIAFORMAT_KEY_MIME, &mime) || !mime) {
        AMediaFormat_delete(selected);
        return false;
    }
    d->codec = AMediaCodec_createDecoderByType(mime);
    if (!d->codec || AMediaExtractor_selectTrack(d->extractor, d->videoTrack) != AMEDIA_OK ||
        AMediaCodec_configure(d->codec, selected, window, nullptr, 0) != AMEDIA_OK) {
        AMediaFormat_delete(selected);
        return false;
    }
    AMediaFormat_delete(selected);
    if (AMediaCodec_start(d->codec) != AMEDIA_OK) return false;
    d->window = window;
    return true;
}

void decoderLoop(Decoder* d) {
    AMediaCodecBufferInfo info{};
    bool inputEos = false;
    bool frameDelivered = false;
    while (!d->stopping.load(std::memory_order_acquire)) {
        jlong requestedGeneration = d->generation.load(std::memory_order_acquire);
        bool doSeek = false;
        jlong seekUs = 0;
        {
            std::lock_guard<std::mutex> lock(d->commandMutex);
            if (d->seekPending) {
                doSeek = true;
                seekUs = d->targetUs.load(std::memory_order_relaxed);
                requestedGeneration = d->generation.load(std::memory_order_relaxed);
                d->seekPending = false;
            }
        }
        if (doSeek) {
            const media_status_t flushStatus = AMediaCodec_flush(d->codec);
            if (flushStatus != AMEDIA_OK) {
                d->workerError.store(static_cast<int>(flushStatus), std::memory_order_release);
                signalFrame(d);
                LOGE("codec flush failed: %d", static_cast<int>(flushStatus));
                break;
            }
            const media_status_t seekStatus = AMediaExtractor_seekTo(
                    d->extractor, seekUs, AMEDIAEXTRACTOR_SEEK_CLOSEST_SYNC);
            if (seekStatus != AMEDIA_OK) {
                d->workerError.store(static_cast<int>(seekStatus), std::memory_order_release);
                signalFrame(d);
                LOGE("extractor seek failed: %d", static_cast<int>(seekStatus));
                break;
            }
            // AMediaCodec_flush() returns an executing codec to the executing
            // state. Calling AMediaCodec_start() here is invalid on Android
            // implementations and can terminate the decoder before its first
            // post-seek frame. Resume dequeue directly after the extractor seek.
            inputEos = false;
            frameDelivered = false;
        }

        if (frameDelivered) {
            std::this_thread::sleep_for(std::chrono::milliseconds(2));
            continue;
        }

        if (!inputEos) {
            const ssize_t inputIndex = AMediaCodec_dequeueInputBuffer(d->codec, 4000);
            if (inputIndex >= 0) {
                size_t capacity = 0;
                uint8_t* input = AMediaCodec_getInputBuffer(d->codec, static_cast<size_t>(inputIndex), &capacity);
                const ssize_t sampleSize = input ? AMediaExtractor_readSampleData(d->extractor, input, capacity) : -1;
                if (sampleSize < 0) {
                    AMediaCodec_queueInputBuffer(d->codec, static_cast<size_t>(inputIndex), 0, 0, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
                    inputEos = true;
                } else {
                    const int64_t pts = AMediaExtractor_getSampleTime(d->extractor);
                    AMediaCodec_queueInputBuffer(d->codec, static_cast<size_t>(inputIndex), 0,
                        static_cast<size_t>(sampleSize), pts, 0);
                    AMediaExtractor_advance(d->extractor);
                }
            }
        }

        const ssize_t outputIndex = AMediaCodec_dequeueOutputBuffer(d->codec, &info, 4000);
        if (outputIndex >= 0) {
            const jlong target = d->targetUs.load(std::memory_order_acquire);
            const bool reachedTarget = info.presentationTimeUs >= target;
            const bool finalFrameFallback = d->durationUs > 0 && target >= d->durationUs;
            const bool endOfStream = (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) != 0;
            bool render = false;
            media_status_t releaseStatus = AMEDIA_OK;
            // Serialize the final generation check and Surface hand-off against
            // nativeSeek(), so a newly submitted request cannot slip between
            // the stale check and releaseOutputBuffer(render=true).
            {
                std::lock_guard<std::mutex> lock(d->commandMutex);
                render = requestedGeneration == d->generation.load(std::memory_order_acquire)
                        && info.size > 0 && (reachedTarget || finalFrameFallback);
                releaseStatus = AMediaCodec_releaseOutputBuffer(
                        d->codec, static_cast<size_t>(outputIndex), render);
            }
            if (releaseStatus != AMEDIA_OK) {
                d->workerError.store(static_cast<int>(releaseStatus), std::memory_order_release);
                signalFrame(d);
                LOGE("release output buffer failed: %d", static_cast<int>(releaseStatus));
            }
            d->decoded.fetch_add(1, std::memory_order_relaxed);
            if (render && releaseStatus == AMEDIA_OK) {
                d->rendered.fetch_add(1, std::memory_order_relaxed);
                d->lastRenderedPtsUs.store(info.presentationTimeUs, std::memory_order_release);
                // For an out-of-range request, keep rendering decoded frames
                // until EOS so the Surface retains the actual final frame.
                if (!finalFrameFallback) {
                    d->lastRenderedGeneration.store(requestedGeneration, std::memory_order_release);
                    frameDelivered = true;
                    signalFrame(d);
                }
            } else if (info.size > 0) {
                d->dropped.fetch_add(1, std::memory_order_relaxed);
            }
            if (endOfStream) {
                inputEos = true;
                frameDelivered = true;
                if (finalFrameFallback
                        && requestedGeneration == d->generation.load(std::memory_order_acquire)) {
                    d->lastRenderedGeneration.store(requestedGeneration, std::memory_order_release);
                    signalFrame(d);
                }
            }
        }
    }
}

void destroyDecoder(const std::shared_ptr<Decoder>& d) {
    if (!d) return;
    d->stopping.store(true, std::memory_order_release);
    signalFrame(d.get());
    if (d->worker.joinable()) d->worker.join();
    if (d->codec) { AMediaCodec_stop(d->codec); AMediaCodec_delete(d->codec); }
    if (d->extractor) AMediaExtractor_delete(d->extractor);
    if (d->ownedFd >= 0) { close(d->ownedFd); d->ownedFd = -1; }
    if (d->window) {
        ANativeWindow_release(d->window);
        d->window = nullptr;
    }
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_kanzz_editor_NativeScrubDecoder_nativeCreate(
        JNIEnv* env, jobject, jint fd, jlong offset, jlong length, jobject surface) {
    if (fd < 0 || offset < 0 || !surface) return 0;
    const int ownedFd = dup(fd);
    if (ownedFd < 0) {
        LOGE("dup failed: errno=%d", errno);
        return 0;
    }
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (!window) { close(ownedFd); return 0; }
    auto d = std::make_shared<Decoder>();
    d->ownedFd = ownedFd;
    const bool configured = configureDecoder(d.get(), d->ownedFd, offset, length, window);
    if (!configured) {
        if (d->codec) AMediaCodec_delete(d->codec);
        if (d->extractor) AMediaExtractor_delete(d->extractor);
        if (d->ownedFd >= 0) { close(d->ownedFd); d->ownedFd = -1; }
        ANativeWindow_release(window);
        return 0;
    }
    try {
        d->worker = std::thread(decoderLoop, d.get());
    } catch (const std::exception& error) {
        LOGE("worker thread creation failed: %s", error.what());
        AMediaCodec_stop(d->codec);
        AMediaCodec_delete(d->codec);
        AMediaExtractor_delete(d->extractor);
        close(d->ownedFd);
        ANativeWindow_release(window);
        return 0;
    }
    const jlong handle = g_nextHandle.fetch_add(1, std::memory_order_relaxed);
    { std::lock_guard<std::mutex> lock(g_mutex); g_decoders.emplace_back(handle, d); }
    return handle;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_kanzz_editor_NativeScrubDecoder_nativeSeek(JNIEnv*, jobject, jlong handle, jlong positionMs) {
    auto d = findDecoder(handle);
    if (!d || d->stopping.load(std::memory_order_acquire)) return 0;
    jlong gen = 0;
    {
        std::lock_guard<std::mutex> lock(d->commandMutex);
        if (d->stopping.load(std::memory_order_acquire)) return 0;
        gen = d->generation.fetch_add(1, std::memory_order_acq_rel) + 1;
        const jlong safePositionMs = positionMs < 0 ? 0 : positionMs;
        const jlong maxPositionMs = d->durationUs > 0 ? d->durationUs / 1000 : INT64_MAX / 1000;
        const bool atOrBeyondEnd = d->durationUs > 0 && safePositionMs >= maxPositionMs;
        const jlong clampedPositionMs = safePositionMs > maxPositionMs ? maxPositionMs : safePositionMs;
        const jlong targetUs = atOrBeyondEnd ? d->durationUs : clampedPositionMs * 1000;
        d->targetUs.store(targetUs, std::memory_order_release);
        d->seekPending = true;
    }
    signalFrame(d.get());
    return gen;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_kanzz_editor_NativeScrubDecoder_nativeWaitForFrame(
        JNIEnv*, jobject, jlong handle, jlong generation, jlong timeoutMs) {
    auto d = findDecoder(handle);
    if (!d || timeoutMs < 0) return JNI_FALSE;
    std::unique_lock<std::mutex> lock(d->frameMutex);
    const auto timeout = std::chrono::milliseconds(timeoutMs);
    const bool completed = d->frameCondition.wait_for(lock, timeout, [&] {
        return d->lastRenderedGeneration.load(std::memory_order_acquire) == generation
                || d->generation.load(std::memory_order_acquire) != generation
                || d->stopping.load(std::memory_order_acquire)
                || d->workerError.load(std::memory_order_acquire) != 0;
    });
    return completed
            && d->lastRenderedGeneration.load(std::memory_order_acquire) == generation
            ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_kanzz_editor_NativeScrubDecoder_nativeStats(JNIEnv* env, jobject, jlong handle) {
    auto d = findDecoder(handle);
    if (!d) return env->NewStringUTF("decoder=missing");
    char buffer[224];
    snprintf(buffer, sizeof(buffer), "generation=%lld;decoded=%lld;rendered=%lld;dropped=%lld;durationUs=%lld;lastRenderedPtsUs=%lld;lastRenderedGeneration=%lld;workerError=%d",
        static_cast<long long>(d->generation.load()), static_cast<long long>(d->decoded.load()),
        static_cast<long long>(d->rendered.load()), static_cast<long long>(d->dropped.load()),
        static_cast<long long>(d->durationUs),
        static_cast<long long>(d->lastRenderedPtsUs.load()),
        static_cast<long long>(d->lastRenderedGeneration.load()),
        d->workerError.load(std::memory_order_acquire));
    return env->NewStringUTF(buffer);
}

extern "C" JNIEXPORT void JNICALL
Java_com_kanzz_editor_NativeScrubDecoder_nativeRelease(JNIEnv*, jobject, jlong handle) {
    std::shared_ptr<Decoder> d;
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        for (auto it = g_decoders.begin(); it != g_decoders.end(); ++it) {
            if (it->first == handle) { d = it->second; g_decoders.erase(it); break; }
        }
    }
    destroyDecoder(d);
}
