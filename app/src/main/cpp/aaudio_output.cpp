#include <aaudio/AAudio.h>
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "Flx4AAudio", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "Flx4AAudio", __VA_ARGS__)

namespace {

// AAudio API function table loaded dynamically from libaaudio.so so the APK
// stays compatible with minSdk 26 (Android 8.0) and avoids hard-linking newer APIs.
struct AAudioApi {
    bool attempted = false;
    bool ok = false;

    aaudio_result_t (*createStreamBuilder)(AAudioStreamBuilder**) = nullptr;
    aaudio_result_t (*builderDelete)(AAudioStreamBuilder*) = nullptr;
    void (*setDeviceId)(AAudioStreamBuilder*, int32_t) = nullptr;
    void (*setDirection)(AAudioStreamBuilder*, aaudio_direction_t) = nullptr;
    void (*setSampleRate)(AAudioStreamBuilder*, int32_t) = nullptr;
    void (*setChannelCount)(AAudioStreamBuilder*, int32_t) = nullptr;
    void (*setFormat)(AAudioStreamBuilder*, aaudio_format_t) = nullptr;
    void (*setSharingMode)(AAudioStreamBuilder*, aaudio_sharing_mode_t) = nullptr;
    void (*setPerformanceMode)(AAudioStreamBuilder*, aaudio_performance_mode_t) = nullptr;
    void (*setDataCallback)(AAudioStreamBuilder*, AAudioStream_dataCallback, void*) = nullptr;
    void (*setErrorCallback)(AAudioStreamBuilder*, AAudioStream_errorCallback, void*) = nullptr;
    void (*setUsage)(AAudioStreamBuilder*, int32_t) = nullptr;
    void (*setContentType)(AAudioStreamBuilder*, int32_t) = nullptr;
    void (*setSpatializationBehavior)(AAudioStreamBuilder*, int32_t) = nullptr;
    aaudio_result_t (*openStream)(AAudioStreamBuilder*, AAudioStream**) = nullptr;

    aaudio_result_t (*closeStream)(AAudioStream*) = nullptr;
    aaudio_result_t (*requestStart)(AAudioStream*) = nullptr;
    aaudio_result_t (*requestStop)(AAudioStream*) = nullptr;
    int32_t (*getSampleRate)(AAudioStream*) = nullptr;
    int32_t (*getChannelCount)(AAudioStream*) = nullptr;
    aaudio_format_t (*getFormat)(AAudioStream*) = nullptr;
    aaudio_performance_mode_t (*getPerformanceMode)(AAudioStream*) = nullptr;
    aaudio_sharing_mode_t (*getSharingMode)(AAudioStream*) = nullptr;
    int32_t (*getDeviceId)(AAudioStream*) = nullptr;
    int32_t (*getFramesPerBurst)(AAudioStream*) = nullptr;
    int32_t (*getBufferCapacityInFrames)(AAudioStream*) = nullptr;
    int32_t (*getBufferSizeInFrames)(AAudioStream*) = nullptr;
    aaudio_result_t (*setBufferSizeInFrames)(AAudioStream*, int32_t) = nullptr;
    int32_t (*getXRunCount)(AAudioStream*) = nullptr;
    aaudio_result_t (*getTimestamp)(AAudioStream*, clockid_t, int64_t*, int64_t*) = nullptr;
    int64_t (*getFramesWritten)(AAudioStream*) = nullptr;
};

static AAudioApi gApi;
static pthread_mutex_t gApiLock = PTHREAD_MUTEX_INITIALIZER;
static JavaVM* gVm = nullptr;
static pthread_key_t gEnvKey;
static pthread_once_t gKeyOnce = PTHREAD_ONCE_INIT;

template <typename Fn>
static bool loadSym(void* handle, const char* name, Fn& out) {
    out = reinterpret_cast<Fn>(dlsym(handle, name));
    return out != nullptr;
}

static bool ensureApiLoaded() {
    pthread_mutex_lock(&gApiLock);
    if (!gApi.attempted) {
        gApi.attempted = true;
        void* lib = dlopen("libaaudio.so", RTLD_NOW);
        if (lib) {
            bool required =
                loadSym(lib, "AAudio_createStreamBuilder", gApi.createStreamBuilder) &&
                loadSym(lib, "AAudioStreamBuilder_delete", gApi.builderDelete) &&
                loadSym(lib, "AAudioStreamBuilder_setDeviceId", gApi.setDeviceId) &&
                loadSym(lib, "AAudioStreamBuilder_setDirection", gApi.setDirection) &&
                loadSym(lib, "AAudioStreamBuilder_setSampleRate", gApi.setSampleRate) &&
                loadSym(lib, "AAudioStreamBuilder_setChannelCount", gApi.setChannelCount) &&
                loadSym(lib, "AAudioStreamBuilder_setFormat", gApi.setFormat) &&
                loadSym(lib, "AAudioStreamBuilder_setSharingMode", gApi.setSharingMode) &&
                loadSym(lib, "AAudioStreamBuilder_setPerformanceMode", gApi.setPerformanceMode) &&
                loadSym(lib, "AAudioStreamBuilder_setDataCallback", gApi.setDataCallback) &&
                loadSym(lib, "AAudioStreamBuilder_setErrorCallback", gApi.setErrorCallback) &&
                loadSym(lib, "AAudioStreamBuilder_openStream", gApi.openStream) &&
                loadSym(lib, "AAudioStream_close", gApi.closeStream) &&
                loadSym(lib, "AAudioStream_requestStart", gApi.requestStart) &&
                loadSym(lib, "AAudioStream_requestStop", gApi.requestStop) &&
                loadSym(lib, "AAudioStream_getSampleRate", gApi.getSampleRate) &&
                loadSym(lib, "AAudioStream_getChannelCount", gApi.getChannelCount) &&
                loadSym(lib, "AAudioStream_getFormat", gApi.getFormat) &&
                loadSym(lib, "AAudioStream_getPerformanceMode", gApi.getPerformanceMode) &&
                loadSym(lib, "AAudioStream_getSharingMode", gApi.getSharingMode) &&
                loadSym(lib, "AAudioStream_getDeviceId", gApi.getDeviceId) &&
                loadSym(lib, "AAudioStream_getFramesPerBurst", gApi.getFramesPerBurst) &&
                loadSym(lib, "AAudioStream_getBufferCapacityInFrames", gApi.getBufferCapacityInFrames) &&
                loadSym(lib, "AAudioStream_getBufferSizeInFrames", gApi.getBufferSizeInFrames) &&
                loadSym(lib, "AAudioStream_setBufferSizeInFrames", gApi.setBufferSizeInFrames) &&
                loadSym(lib, "AAudioStream_getXRunCount", gApi.getXRunCount) &&
                loadSym(lib, "AAudioStream_getTimestamp", gApi.getTimestamp) &&
                loadSym(lib, "AAudioStream_getFramesWritten", gApi.getFramesWritten);

            // Optional newer APIs (API 28 / API 32): used when present on device.
            loadSym(lib, "AAudioStreamBuilder_setUsage", gApi.setUsage);
            loadSym(lib, "AAudioStreamBuilder_setContentType", gApi.setContentType);
            loadSym(lib, "AAudioStreamBuilder_setSpatializationBehavior", gApi.setSpatializationBehavior);
            gApi.ok = required;
        }
    }
    bool ok = gApi.ok;
    pthread_mutex_unlock(&gApiLock);
    return ok;
}

static void detachEnv(void* ptr) {
    if (ptr && gVm) gVm->DetachCurrentThread();
}

static void initKey() {
    pthread_key_create(&gEnvKey, detachEnv);
}

static JNIEnv* callbackEnv() {
    pthread_once(&gKeyOnce, initKey);
    if (!gVm) return nullptr;
    JNIEnv* env = nullptr;
    if (gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) {
        return env;
    }
    if (gVm->AttachCurrentThread(&env, nullptr) == JNI_OK) {
        pthread_setspecific(gEnvKey, env);
        return env;
    }
    return nullptr;
}

static int64_t monotonicNs() {
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

template <typename T>
static inline T minVal(T a, T b) { return a < b ? a : b; }

template <typename T>
static inline T maxVal(T a, T b) { return a > b ? a : b; }

struct StreamCtx {
    AAudioStream* stream = nullptr;
    jobject kotlinSink = nullptr;
    jmethodID midRender = nullptr;
    jmethodID midDisconnect = nullptr;
    uint8_t* directBuf = nullptr;
    int32_t maxBufFrames = 0;

    int32_t sampleRate = 48000;
    int32_t channels = 2;
    bool isFloat = true;
    int32_t profile = 0; // 0=direct, 1=usb, 2=bluetooth
    int32_t burstFrames = 192;
    int32_t capacityFrames = 1920;
    int32_t maxTargetFrames = 1536;
    int32_t floorFrames = 384;

    int32_t curBufferFrames = 0;
    int32_t dropouts = 0;
    int32_t latencyMs = 0;
    uint8_t playing = 0;
    uint8_t closing = 0;

    // Written by the real-time callback, read by the control thread polling stats.
    int32_t callbacks = 0;
    int64_t lastCallbackNs = 0;
    int32_t maxGapMs = 0;
    int32_t maxRenderUs = 0;
    // Control thread only, in nativePollStats.
    int32_t lastCallbacks = 0;
    int32_t lastXRun = 0;
    int32_t xRunAtStart = 0;
    int64_t calmFrames = 0;
    bool polled = false;
};

static aaudio_data_callback_result_t onData(
    AAudioStream* /*stream*/,
    void* userData,
    void* audioData,
    int32_t numFrames
) {
    auto* ctx = static_cast<StreamCtx*>(userData);
    if (!ctx || __atomic_load_n(&ctx->closing, __ATOMIC_ACQUIRE) != 0) {
        return AAUDIO_CALLBACK_RESULT_STOP;
    }
    // Cheap vDSO clock reads: they tell, later, how late this callback was and how
    // long it ran, the numbers a freeze leaves behind. Only while a deck plays, so a
    // backgrounded app is not counted as a stall.
    const int64_t beganNs = monotonicNs();
    const int64_t previous = ctx->lastCallbackNs;
    ctx->lastCallbackNs = beganNs;
    const bool playing = __atomic_load_n(&ctx->playing, __ATOMIC_RELAXED) != 0;
    if (previous != 0 && playing) {
        const int32_t gapMs = static_cast<int32_t>((beganNs - previous) / 1000000LL);
        if (gapMs > __atomic_load_n(&ctx->maxGapMs, __ATOMIC_RELAXED)) {
            __atomic_store_n(&ctx->maxGapMs, gapMs, __ATOMIC_RELAXED);
        }
    }
    JNIEnv* env = callbackEnv();
    if (!env) {
        memset(audioData, 0, static_cast<size_t>(numFrames) * ctx->channels * (ctx->isFloat ? 4 : 2));
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    const int32_t sampleBytes = ctx->isFloat ? 4 : 2;
    uint8_t* outBytes = static_cast<uint8_t*>(audioData);
    int32_t offset = 0;
    while (offset < numFrames) {
        int32_t chunk = minVal(numFrames - offset, ctx->maxBufFrames);
        env->CallVoidMethod(ctx->kotlinSink, ctx->midRender, chunk, ctx->channels, static_cast<jboolean>(ctx->isFloat));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            memset(audioData, 0, static_cast<size_t>(numFrames) * ctx->channels * sampleBytes);
            return AAUDIO_CALLBACK_RESULT_CONTINUE;
        }
        memcpy(
            outBytes + static_cast<size_t>(offset) * ctx->channels * sampleBytes,
            ctx->directBuf,
            static_cast<size_t>(chunk) * ctx->channels * sampleBytes
        );
        offset += chunk;
    }

    // Nothing else here: every AAudio call below is done by nativePollStats on the
    // control thread. A lock or a binder call on this thread would be heard as a glitch.
    const int32_t renderUs = static_cast<int32_t>((monotonicNs() - beganNs) / 1000LL);
    if (renderUs > __atomic_load_n(&ctx->maxRenderUs, __ATOMIC_RELAXED)) {
        __atomic_store_n(&ctx->maxRenderUs, renderUs, __ATOMIC_RELAXED);
    }
    __atomic_add_fetch(&ctx->callbacks, 1, __ATOMIC_RELAXED);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void onError(AAudioStream* /*stream*/, void* userData, aaudio_result_t error) {
    auto* ctx = static_cast<StreamCtx*>(userData);
    if (!ctx || __atomic_load_n(&ctx->closing, __ATOMIC_ACQUIRE) != 0) return;
    LOGW("AAudio stream error: %d", error);
    if (error == AAUDIO_ERROR_DISCONNECTED) {
        JNIEnv* env = callbackEnv();
        if (env && ctx->kotlinSink && ctx->midDisconnect) {
            env->CallVoidMethod(ctx->kotlinSink, ctx->midDisconnect);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    gVm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT jboolean JNICALL
Java_io_github_timotheegrollier_flx4pocket_AAudioNative_nativeAvailable(JNIEnv* /*env*/, jobject /*thiz*/) {
    return ensureApiLoaded() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_io_github_timotheegrollier_flx4pocket_AAudioNative_nativeOpen(
    JNIEnv* env,
    jobject /*thiz*/,
    jobject sinkObj,
    jobject directBuffer,
    jint maxBufFrames,
    jint deviceId,
    jint channels,
    jint sampleRate,
    jboolean isFloat,
    jint sharingMode,
    jint usage,
    jint profile,
    jintArray metricsOut
) {
    if (!ensureApiLoaded()) return 0;
    auto* directPtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(directBuffer));
    if (!directPtr) return 0;

    jclass cls = env->GetObjectClass(sinkObj);
    jmethodID midRender = env->GetMethodID(cls, "onRenderAudio", "(IIZ)V");
    jmethodID midDisconnect = env->GetMethodID(cls, "onStreamDisconnected", "()V");
    env->DeleteLocalRef(cls);
    if (!midRender || !midDisconnect) return 0;

    auto* ctx = static_cast<StreamCtx*>(calloc(1, sizeof(StreamCtx)));
    if (!ctx) return 0;
    ctx->kotlinSink = env->NewGlobalRef(sinkObj);
    ctx->midRender = midRender;
    ctx->midDisconnect = midDisconnect;
    ctx->directBuf = directPtr;
    ctx->maxBufFrames = maxBufFrames;
    ctx->profile = profile;

    AAudioStreamBuilder* builder = nullptr;
    if (gApi.createStreamBuilder(&builder) != AAUDIO_OK || !builder) {
        env->DeleteGlobalRef(ctx->kotlinSink);
        free(ctx);
        return 0;
    }

    if (deviceId != 0) gApi.setDeviceId(builder, deviceId);
    gApi.setDirection(builder, 0); // AAUDIO_DIRECTION_OUTPUT
    gApi.setChannelCount(builder, channels);
    if (sampleRate > 0) gApi.setSampleRate(builder, sampleRate);
    gApi.setFormat(builder, isFloat ? AAUDIO_FORMAT_PCM_FLOAT : AAUDIO_FORMAT_PCM_I16);
    gApi.setSharingMode(builder, sharingMode);
    gApi.setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    if (gApi.setUsage) gApi.setUsage(builder, usage);
    if (gApi.setContentType) gApi.setContentType(builder, 2); // AAUDIO_CONTENT_TYPE_MUSIC
    if (gApi.setSpatializationBehavior) gApi.setSpatializationBehavior(builder, 2); // NEVER
    gApi.setDataCallback(builder, onData, ctx);
    gApi.setErrorCallback(builder, onError, ctx);

    AAudioStream* stream = nullptr;
    aaudio_result_t res = gApi.openStream(builder, &stream);
    gApi.builderDelete(builder);
    if (res != AAUDIO_OK || !stream) {
        env->DeleteGlobalRef(ctx->kotlinSink);
        free(ctx);
        return 0;
    }

    ctx->stream = stream;
    ctx->sampleRate = gApi.getSampleRate(stream);
    ctx->channels = gApi.getChannelCount(stream);
    aaudio_format_t actualFmt = gApi.getFormat(stream);
    ctx->isFloat = (actualFmt == AAUDIO_FORMAT_PCM_FLOAT);
    int32_t actualPerf = gApi.getPerformanceMode(stream);
    int32_t actualSharing = gApi.getSharingMode(stream);
    int32_t actualDevId = gApi.getDeviceId(stream);
    ctx->burstFrames = maxVal<int32_t>(16, gApi.getFramesPerBurst(stream));
    ctx->capacityFrames = maxVal<int32_t>(ctx->burstFrames * 2, gApi.getBufferCapacityInFrames(stream));
    const bool btProfile = (profile == 2);
    const bool directLowLat = (profile == 0 && actualPerf == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    const int32_t maxCeil = btProfile
        ? maxVal<int32_t>(ctx->burstFrames * 3, ctx->sampleRate / 20)
        : maxVal<int32_t>(ctx->burstFrames * 6, ctx->sampleRate / 25);
    ctx->maxTargetFrames = minVal<int32_t>(ctx->capacityFrames, maxCeil);

    // Bluetooth & low-latency direct start on 1 burst (~4 ms floor) to avoid inflating already-sufficient periods;
    // USB / fallback keep 2 hardware bursts (~8-10 ms on USB) for solid glitch-free headroom.
    const int32_t initialBursts = (btProfile || directLowLat) ? 1 : 2;
    const int32_t minMsDiv = (btProfile || directLowLat) ? 250 : 160;
    int32_t minInitial = maxVal<int32_t>(ctx->burstFrames * initialBursts, ctx->sampleRate / minMsDiv);
    int32_t wanted = minVal<int32_t>(
        ctx->capacityFrames,
        ((minInitial + ctx->burstFrames - 1) / ctx->burstFrames) * ctx->burstFrames
    );
    aaudio_result_t tuned = gApi.setBufferSizeInFrames(stream, wanted);
    if (btProfile && tuned <= 0) {
        // The Bluetooth HAL often refuses a buffer below its own minimum: step up a burst
        // at a time and take the smallest size it accepts.
        for (int32_t w = wanted + ctx->burstFrames; w <= ctx->maxTargetFrames; w += ctx->burstFrames) {
            tuned = gApi.setBufferSizeInFrames(stream, w);
            if (tuned > 0) break;
        }
    }
    int32_t curBuf = tuned > 0 ? tuned : gApi.getBufferSizeInFrames(stream);
    __atomic_store_n(&ctx->curBufferFrames, curBuf, __ATOMIC_RELAXED);
    ctx->floorFrames = curBuf;

    if (actualFmt != AAUDIO_FORMAT_PCM_FLOAT && actualFmt != AAUDIO_FORMAT_PCM_I16) {
        gApi.closeStream(stream);
        env->DeleteGlobalRef(ctx->kotlinSink);
        free(ctx);
        return 0;
    }

    jint m[9] = {
        ctx->sampleRate,
        ctx->channels,
        ctx->isFloat ? 1 : 0,
        actualPerf,
        actualSharing,
        ctx->burstFrames,
        curBuf,
        ctx->capacityFrames,
        actualDevId
    };
    env->SetIntArrayRegion(metricsOut, 0, 9, m);

    LOGI("AAudio opened: dev=%d rate=%d ch=%d fmt=%d perf=%d share=%d burst=%d buf=%d/%d",
         actualDevId, ctx->sampleRate, ctx->channels, actualFmt, actualPerf, actualSharing,
         ctx->burstFrames, curBuf, ctx->capacityFrames);
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT jint JNICALL
Java_io_github_timotheegrollier_flx4pocket_AAudioNative_nativeStart(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* ctx = reinterpret_cast<StreamCtx*>(handle);
    if (!ctx || !ctx->stream) return -1;
    return gApi.requestStart(ctx->stream);
}

JNIEXPORT void JNICALL
Java_io_github_timotheegrollier_flx4pocket_AAudioNative_nativeClose(JNIEnv* env, jobject /*thiz*/, jlong handle) {
    auto* ctx = reinterpret_cast<StreamCtx*>(handle);
    if (!ctx) return;
    __atomic_store_n(&ctx->closing, static_cast<uint8_t>(1), __ATOMIC_RELEASE);
    if (ctx->stream) {
        gApi.requestStop(ctx->stream);
        gApi.closeStream(ctx->stream);
        ctx->stream = nullptr;
    }
    if (ctx->kotlinSink) {
        env->DeleteGlobalRef(ctx->kotlinSink);
        ctx->kotlinSink = nullptr;
    }
    free(ctx);
}

JNIEXPORT void JNICALL
Java_io_github_timotheegrollier_flx4pocket_AAudioNative_nativePollStats(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jboolean playing,
    jintArray statsOut
) {
    auto* ctx = reinterpret_cast<StreamCtx*>(handle);
    if (!ctx) return;
    __atomic_store_n(&ctx->playing, static_cast<uint8_t>(playing == JNI_TRUE ? 1 : 0), __ATOMIC_RELAXED);

    AAudioStream* stream = ctx->stream;
    if (stream && gApi.ok && __atomic_load_n(&ctx->closing, __ATOMIC_ACQUIRE) == 0) {
        // Control work, never in the data callback: AAudio queries and buffer resizing
        // are not real-time safe, and a stall there is heard as a glitch or a stuck buffer.
        int32_t callbacks = __atomic_load_n(&ctx->callbacks, __ATOMIC_RELAXED);
        if (!ctx->polled) {
            ctx->polled = true;
            int32_t actualBuf = gApi.getBufferSizeInFrames(stream);
            if (actualBuf > ctx->floorFrames) {
                aaudio_result_t set = gApi.setBufferSizeInFrames(stream, ctx->floorFrames);
                if (set > 0) __atomic_store_n(&ctx->curBufferFrames, set, __ATOMIC_RELAXED);
            }
            ctx->xRunAtStart = gApi.getXRunCount(stream);
            ctx->lastXRun = ctx->xRunAtStart;
        } else {
            int32_t xrun = gApi.getXRunCount(stream);
            if (xrun > ctx->lastXRun) {
                ctx->lastXRun = xrun;
                __atomic_store_n(&ctx->dropouts, xrun - ctx->xRunAtStart, __ATOMIC_RELAXED);
                ctx->calmFrames = 0;
                int32_t cur = __atomic_load_n(&ctx->curBufferFrames, __ATOMIC_RELAXED);
                if (cur < ctx->maxTargetFrames) {
                    int32_t grown = minVal(ctx->maxTargetFrames, cur + ctx->burstFrames);
                    aaudio_result_t set = gApi.setBufferSizeInFrames(stream, grown);
                    if (set > 0) {
                        __atomic_store_n(&ctx->curBufferFrames, set, __ATOMIC_RELAXED);
                        cur = set;
                    }
                }
                // A size that underran is needed: the calm shrink stays at or above it, so the
                // buffer cannot drop back and glitch again every calm period.
                ctx->floorFrames = maxVal(ctx->floorFrames, cur);
            } else {
                ctx->calmFrames += static_cast<int64_t>(callbacks - ctx->lastCallbacks) * ctx->burstFrames;
                bool isPlaying = __atomic_load_n(&ctx->playing, __ATOMIC_RELAXED) != 0;
                int64_t thresholdFrames = static_cast<int64_t>(ctx->sampleRate) * (isPlaying ? 30 : 10);
                int32_t cur = __atomic_load_n(&ctx->curBufferFrames, __ATOMIC_RELAXED);
                if (cur > ctx->floorFrames && ctx->calmFrames >= thresholdFrames) {
                    ctx->calmFrames = 0;
                    int32_t smaller = maxVal(ctx->floorFrames, cur - ctx->burstFrames);
                    aaudio_result_t set = gApi.setBufferSizeInFrames(stream, smaller);
                    if (set > 0) __atomic_store_n(&ctx->curBufferFrames, set, __ATOMIC_RELAXED);
                }
            }
        }
        ctx->lastCallbacks = callbacks;

        int64_t framePos = 0;
        int64_t timeNs = 0;
        if (gApi.getTimestamp(stream, CLOCK_MONOTONIC, &framePos, &timeNs) == AAUDIO_OK) {
            int64_t now = monotonicNs();
            int64_t heard = framePos + (now - timeNs) * ctx->sampleRate / 1000000000LL;
            int64_t written = gApi.getFramesWritten(stream);
            int64_t ms = (written - heard) * 1000 / ctx->sampleRate;
            if (ms >= 1 && ms <= 999) {
                __atomic_store_n(&ctx->latencyMs, static_cast<int32_t>(ms), __ATOMIC_RELAXED);
            }
        }
    }

    jint s[6] = {
        __atomic_load_n(&ctx->curBufferFrames, __ATOMIC_RELAXED),
        __atomic_load_n(&ctx->dropouts, __ATOMIC_RELAXED),
        __atomic_load_n(&ctx->latencyMs, __ATOMIC_RELAXED),
        ctx->burstFrames,
        __atomic_load_n(&ctx->maxGapMs, __ATOMIC_RELAXED),
        __atomic_load_n(&ctx->maxRenderUs, __ATOMIC_RELAXED)
    };
    env->SetIntArrayRegion(statsOut, 0, 6, s);
}

} // extern "C"
