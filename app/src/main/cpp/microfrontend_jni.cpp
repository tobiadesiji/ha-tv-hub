// JNI bridge to TensorFlow's micro audio frontend, configured exactly as microWakeWord expects
// (same settings as ESPHome's micro_wake_word and rhasspy/pymicro-features).
#include <jni.h>
#include <cstdlib>

extern "C" {
#include "tensorflow/lite/experimental/microfrontend/lib/frontend.h"
#include "tensorflow/lite/experimental/microfrontend/lib/frontend_util.h"
}

namespace {
constexpr int kSampleRate = 16000;

struct Handle {
    FrontendConfig cfg;
    FrontendState st;
};

void InitConfig(FrontendConfig* cfg) {
    cfg->window.size_ms = 30;
    cfg->window.step_size_ms = 10;
    cfg->filterbank.num_channels = 40;
    cfg->filterbank.lower_band_limit = 125.0f;
    cfg->filterbank.upper_band_limit = 7500.0f;
    cfg->noise_reduction.smoothing_bits = 10;
    cfg->noise_reduction.even_smoothing = 0.025f;
    cfg->noise_reduction.odd_smoothing = 0.06f;
    cfg->noise_reduction.min_signal_remaining = 0.05f;
    cfg->pcan_gain_control.enable_pcan = 1;
    cfg->pcan_gain_control.strength = 0.95f;
    cfg->pcan_gain_control.offset = 80.0f;
    cfg->pcan_gain_control.gain_bits = 21;
    cfg->log_scale.enable_log = 1;
    cfg->log_scale.scale_shift = 6;
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_uk_co_tsasystems_tvhub_voice_MicroFrontend_nativeCreate(JNIEnv*, jclass) {
    auto* h = static_cast<Handle*>(calloc(1, sizeof(Handle)));
    if (!h) return 0;
    InitConfig(&h->cfg);
    if (!FrontendPopulateState(&h->cfg, &h->st, kSampleRate)) {
        free(h);
        return 0;
    }
    return reinterpret_cast<jlong>(h);
}

extern "C" JNIEXPORT void JNICALL
Java_uk_co_tsasystems_tvhub_voice_MicroFrontend_nativeFree(JNIEnv*, jclass, jlong ptr) {
    auto* h = reinterpret_cast<Handle*>(ptr);
    if (!h) return;
    FrontendFreeStateContents(&h->st);
    free(h);
}

extern "C" JNIEXPORT void JNICALL
Java_uk_co_tsasystems_tvhub_voice_MicroFrontend_nativeReset(JNIEnv*, jclass, jlong ptr) {
    auto* h = reinterpret_cast<Handle*>(ptr);
    if (!h) return;
    FrontendReset(&h->st);
}

/**
 * Feeds 10 ms of 16 kHz mono PCM (160 samples). Writes 40 raw feature values into `out` and
 * returns 40 when a frame is ready, 0 otherwise.
 */
extern "C" JNIEXPORT jint JNICALL
Java_uk_co_tsasystems_tvhub_voice_MicroFrontend_nativeProcess(
        JNIEnv* env, jclass, jlong ptr, jshortArray samples, jint offset, jint count, jintArray out) {
    auto* h = reinterpret_cast<Handle*>(ptr);
    if (!h) return 0;
    jshort* audio = env->GetShortArrayElements(samples, nullptr);
    size_t read = 0;
    FrontendOutput fo = FrontendProcessSamples(
            &h->st, reinterpret_cast<const int16_t*>(audio + offset), static_cast<size_t>(count), &read);
    env->ReleaseShortArrayElements(samples, audio, JNI_ABORT);
    if (fo.size == 0) return 0;
    jint n = static_cast<jint>(fo.size);
    jint values[64];
    for (jint i = 0; i < n && i < 64; i++) values[i] = fo.values[i];
    env->SetIntArrayRegion(out, 0, n < 64 ? n : 64, values);
    return n;
}
