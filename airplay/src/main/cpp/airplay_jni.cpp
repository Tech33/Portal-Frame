#include <android/log.h>
#include <jni.h>
#include <pthread.h>

#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>

extern "C" {
#include "alac_decoder.h"
#include "dmap.h"
#include "dnssd.h"
#include "logger.h"
#include "raop.h"
#include "stream.h"
}

#define LOG_TAG "AirPlayJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int AUDIO_CT_PCM = 0;
constexpr int AUDIO_CT_ALAC = 2;
constexpr int AUDIO_CT_AAC_LC = 4;
constexpr int AUDIO_CT_AAC_ELD = 8;

constexpr unsigned short DEFAULT_AIRPLAY_PORT = 7000;

pthread_key_t g_tls_key;
std::once_flag g_tls_once;
JavaVM* g_vm = nullptr;

// Lenient java.lang.String(byte[], "UTF-8") constructor avoids CheckJNI aborts on invalid UTF-8.
jclass g_string_class = nullptr;
jmethodID g_string_from_bytes = nullptr;
jstring g_utf8_charset = nullptr;

void tls_detach(void* /* arg */) {
    if (g_vm != nullptr) {
        g_vm->DetachCurrentThread();
    }
}

void ensure_tls_key() {
    std::call_once(g_tls_once, []() {
        pthread_key_create(&g_tls_key, tls_detach);
    });
}

JNIEnv* env_for_thread() {
    if (g_vm == nullptr) return nullptr;
    ensure_tls_key();
    JNIEnv* env = nullptr;
    if (g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
            return nullptr;
        }
        if (pthread_setspecific(g_tls_key, reinterpret_cast<void*>(1)) != 0) {
            g_vm->DetachCurrentThread();
            return nullptr;
        }
    }
    return env;
}

std::string jstringToUtf8(JNIEnv* env, jstring value) {
    if (value == nullptr) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

jstring utf8_jstring(JNIEnv* env, const char* s) {
    const char* safe = (s != nullptr) ? s : "";
    const auto len = static_cast<jsize>(std::strlen(safe));
    jbyteArray bytes = env->NewByteArray(len);
    if (bytes == nullptr) {
        env->ExceptionClear();
        return nullptr;
    }
    if (len > 0) {
        env->SetByteArrayRegion(bytes, 0, len, reinterpret_cast<const jbyte*>(safe));
    }
    jstring str = (g_string_class && g_string_from_bytes && g_utf8_charset)
        ? static_cast<jstring>(env->NewObject(g_string_class, g_string_from_bytes, bytes, g_utf8_charset))
        : env->NewStringUTF(safe);
    env->DeleteLocalRef(bytes);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return str;
}

float raopDbToLinear01(float db) {
    if (db <= -140.0f) return 0.0f;
    if (db >= 0.0f) return 1.0f;
    float linear = std::pow(10.0f, db / 20.0f);
    if (linear < 0.0f) return 0.0f;
    if (linear > 1.0f) return 1.0f;
    return linear;
}

float linear01ToRaopDb(float volume01) {
    if (volume01 <= 0.001f) return -144.0f;
    if (volume01 >= 1.0f) return 0.0f;
    float db = 20.0f * std::log10(volume01);
    if (db < -30.0f) return -30.0f;
    if (db > 0.0f) return 0.0f;
    return db;
}

void deriveHardwareId(const std::string& name, unsigned char hw[6], std::string& hexOut) {
    // Deterministic locally administered MAC derived from deviceName (FNV-1a 64-bit).
    uint64_t hash = 14695981039346656037ULL;
    for (unsigned char c : name) {
        hash ^= c;
        hash *= 1099511628211ULL;
    }
    for (int i = 0; i < 6; ++i) {
        hw[i] = static_cast<unsigned char>((hash >> (i * 8)) & 0xFFu);
    }
    hw[0] = static_cast<unsigned char>((hw[0] | 0x02u) & 0xFEu);
    char buf[13];
    std::snprintf(buf, sizeof(buf), "%02x%02x%02x%02x%02x%02x",
                  hw[0], hw[1], hw[2], hw[3], hw[4], hw[5]);
    hexOut.assign(buf);
}

struct AirPlayContext {
    std::mutex listenerMutex;
    jobject listenerGlobalRef = nullptr;
    std::atomic<bool> released{false};

    // Cached AirPlayListener method IDs
    jmethodID onConnectionState = nullptr;
    jmethodID onPlaybackState = nullptr;
    jmethodID onMetadata = nullptr;
    jmethodID onArtwork = nullptr;
    jmethodID onVolumeChanged = nullptr;
    jmethodID onAudioFrame = nullptr;
    jmethodID onAudioFlush = nullptr;
    jmethodID onDacpInfo = nullptr;

    std::string deviceName;
    std::string deviceIdHex;
    unsigned char hwAddr[6]{};

    std::mutex serverMutex;
    raop_t* raop = nullptr;
    dnssd_t* dnssd = nullptr;
    std::atomic<bool> running{false};

    // Audio decoder state
    std::mutex audioMutex;
    int audioCt = AUDIO_CT_ALAC;
    unsigned short audioSpf = 352;
    alac_decoder_t* alac = nullptr;
    int16_t* pcmBuf = nullptr;
    size_t pcmSamples = 0;
    int alacErrors = 0;

    // Metadata cache so progress updates preserve title/artist/album
    std::mutex metaMutex;
    std::string lastTitle;
    std::string lastArtist;
    std::string lastAlbum;
    jlong lastDurationMs = 0;
    jlong lastPositionMs = 0;

    // DACP remote-control metadata reported by sender
    std::mutex dacpMutex;
    std::string dacpId;
    std::string activeRemote;

    // Tracks stale connections being evicted by UxPlay's nohold handoff so their
    // delayed conn_destroy does not wipe the incoming client's state.
    std::atomic<int> suppressNextConnDestroy{0};

    std::atomic<float> volume01{1.0f};
    std::atomic<float> volumeDb{0.0f};

    jobject snapshotListener(JNIEnv* env) {
        if (released.load()) return nullptr;
        std::lock_guard<std::mutex> lock(listenerMutex);
        if (released.load() || listenerGlobalRef == nullptr) return nullptr;
        return env->NewLocalRef(listenerGlobalRef);
    }

    void releaseAudioDecoderLocked() {
        if (alac != nullptr) {
            alac_decoder_destroy(alac);
            alac = nullptr;
        }
        if (pcmBuf != nullptr) {
            std::free(pcmBuf);
            pcmBuf = nullptr;
        }
        pcmSamples = 0;
    }

    void clearMetadataCache() {
        std::lock_guard<std::mutex> lock(metaMutex);
        lastTitle.clear();
        lastArtist.clear();
        lastAlbum.clear();
        lastDurationMs = 0;
        lastPositionMs = 0;
    }

    void emitConnectionState(bool connected, const char* senderName) {
        JNIEnv* env = env_for_thread();
        if (!env || !onConnectionState) return;
        jobject listener = snapshotListener(env);
        if (!listener) return;
        jstring jSender = connected ? utf8_jstring(env, senderName ? senderName : "Apple Device") : nullptr;
        env->CallVoidMethod(listener, onConnectionState, connected ? JNI_TRUE : JNI_FALSE, jSender);
        if (jSender) env->DeleteLocalRef(jSender);
        env->DeleteLocalRef(listener);
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
    }

    void emitPlaybackState(bool playing) {
        JNIEnv* env = env_for_thread();
        if (!env || !onPlaybackState) return;
        jobject listener = snapshotListener(env);
        if (!listener) return;
        env->CallVoidMethod(listener, onPlaybackState, playing ? JNI_TRUE : JNI_FALSE);
        env->DeleteLocalRef(listener);
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
    }

    void emitMetadataSnapshot() {
        JNIEnv* env = env_for_thread();
        if (!env || !onMetadata) return;
        jobject listener = snapshotListener(env);
        if (!listener) return;

        std::string title, artist, album;
        jlong dur = 0, pos = 0;
        {
            std::lock_guard<std::mutex> lock(metaMutex);
            title = lastTitle;
            artist = lastArtist;
            album = lastAlbum;
            dur = lastDurationMs;
            pos = lastPositionMs;
        }
        jstring jTitle = utf8_jstring(env, title.c_str());
        jstring jArtist = utf8_jstring(env, artist.c_str());
        jstring jAlbum = utf8_jstring(env, album.c_str());
        env->CallVoidMethod(listener, onMetadata, jTitle, jArtist, jAlbum, dur, pos);
        if (jTitle) env->DeleteLocalRef(jTitle);
        if (jArtist) env->DeleteLocalRef(jArtist);
        if (jAlbum) env->DeleteLocalRef(jAlbum);
        env->DeleteLocalRef(listener);
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
    }

    void emitArtwork(const unsigned char* bytes, int len, const char* mime) {
        JNIEnv* env = env_for_thread();
        if (!env || !onArtwork) return;
        jobject listener = snapshotListener(env);
        if (!listener) return;
        jbyteArray jBytes = env->NewByteArray(len);
        if (!jBytes) {
            env->ExceptionClear();
            env->DeleteLocalRef(listener);
            return;
        }
        env->SetByteArrayRegion(jBytes, 0, len, reinterpret_cast<const jbyte*>(bytes));
        jstring jMime = utf8_jstring(env, mime);
        env->CallVoidMethod(listener, onArtwork, jBytes, jMime);
        if (jMime) env->DeleteLocalRef(jMime);
        env->DeleteLocalRef(jBytes);
        env->DeleteLocalRef(listener);
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
    }

    void emitVolume(float linear01) {
        JNIEnv* env = env_for_thread();
        if (!env || !onVolumeChanged) return;
        jobject listener = snapshotListener(env);
        if (!listener) return;
        env->CallVoidMethod(listener, onVolumeChanged, static_cast<jfloat>(linear01));
        env->DeleteLocalRef(listener);
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
    }

    void emitAudioFlush() {
        JNIEnv* env = env_for_thread();
        if (!env || !onAudioFlush) return;
        jobject listener = snapshotListener(env);
        if (!listener) return;
        env->CallVoidMethod(listener, onAudioFlush);
        env->DeleteLocalRef(listener);
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
    }

    void emitDacpInfo(const std::string& id, const std::string& active) {
        if (id.empty() || active.empty()) return;
        JNIEnv* env = env_for_thread();
        if (!env || !onDacpInfo) return;
        jobject listener = snapshotListener(env);
        if (!listener) return;
        jstring jId = utf8_jstring(env, id.c_str());
        jstring jActive = utf8_jstring(env, active.c_str());
        if (jId && jActive) {
            env->CallVoidMethod(listener, onDacpInfo, jId, jActive);
        }
        if (jId) env->DeleteLocalRef(jId);
        if (jActive) env->DeleteLocalRef(jActive);
        env->DeleteLocalRef(listener);
        if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
    }
};

// --- UxPlay audio-only callbacks ---

void cb_log(void* /* cls */, int level, const char* msg) {
    int prio = (level <= LOGGER_ERR) ? ANDROID_LOG_ERROR
        : (level == LOGGER_WARNING ? ANDROID_LOG_WARN : ANDROID_LOG_INFO);
    __android_log_print(prio, "uxplay", "%s", msg ? msg : "");
}

void cb_report_client_request(void* cls, char* /* deviceid */, char* model, char* name, bool* admit) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    *admit = true;
    LOGI("client connected: %s (%s)", name ? name : "?", model ? model : "?");
    if (ctx) ctx->emitConnectionState(true, name ? name : "Apple Device");
}

void cb_conn_destroy(void* cls) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    LOGI("control connection closed");
    if (!ctx) return;
    int prev = ctx->suppressNextConnDestroy.load();
    while (prev > 0) {
        if (ctx->suppressNextConnDestroy.compare_exchange_weak(prev, prev - 1)) {
            LOGI("control connection closed (suppressed stale nohold eviction)");
            return;
        }
    }
    ctx->clearMetadataCache();
    ctx->emitConnectionState(false, nullptr);
}

void cb_conn_reset(void* /* cls */, int reason) {
    LOGW("connection reset (reason=%d)", reason);
}

int cb_video_set_codec(void* /* cls */, video_codec_t /* codec */) {
    // Audio-only receiver: reject all video mirroring codecs.
    LOGI("rejecting video codec (audio-only AirPlay receiver)");
    return -1;
}

void cb_video_process(void* /* cls */, raop_ntp_t* /* ntp */, video_decode_struct* /* data */) {
    // Intentionally discarded (audio-only).
}

void cb_video_reset(void* cls, reset_type_t type) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    if (ctx && type == RESET_TYPE_NOHOLD) {
        LOGI("nohold reset: evicting stale connection for incoming AirPlay client");
        ctx->clearMetadataCache();
        ctx->suppressNextConnDestroy.fetch_add(1);
    }
}
void cb_video_report_size(void* /* cls */, float*, float*, float*, float*) {}
void cb_mirror_video_running(void* /* cls */, bool /* running */) {}
void cb_video_stub_void(void* /* cls */) {}
void cb_video_play(void* /* cls */, const char*, const float) {}
void cb_video_scrub(void* /* cls */, const float) {}
void cb_video_rate(void* /* cls */, const float) {}
void cb_video_info(void* /* cls */, playback_info_t*) {}
float cb_video_playlist_remove(void* /* cls */) { return 0.0f; }

void cb_audio_get_format(
    void* cls,
    unsigned char* ct,
    unsigned short* spf,
    bool* usingScreen,
    bool* isMedia,
    uint64_t* audioFormat) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    if (!ctx) return;
    int negotiatedCt = ct ? *ct : AUDIO_CT_ALAC;
    unsigned short negotiatedSpf = (spf && *spf) ? *spf : (negotiatedCt == AUDIO_CT_ALAC ? 352 : 480);
    LOGI("audio format: ct=%d spf=%u usingScreen=%d isMedia=%d fmt=0x%llx",
         negotiatedCt, negotiatedSpf, usingScreen ? *usingScreen : 0, isMedia ? *isMedia : 0,
         audioFormat ? static_cast<unsigned long long>(*audioFormat) : 0ULL);
    std::lock_guard<std::mutex> lock(ctx->audioMutex);
    ctx->audioCt = negotiatedCt;
    ctx->audioSpf = negotiatedSpf;
}

void cb_audio_running(void* cls, bool running) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    if (!ctx) return;
    int ct = 0;
    {
        std::lock_guard<std::mutex> lock(ctx->audioMutex);
        ct = ctx->audioCt;
        ctx->releaseAudioDecoderLocked();
        ctx->alacErrors = 0;
        if (running && ct == AUDIO_CT_ALAC) {
            // AirPlay ALAC is 16-bit stereo 44.1 kHz; frame length comes from SETUP/fmtp.
            unsigned int fmtp[12] = { 96, ctx->audioSpf, 0, 16, 40, 10, 14, 2, 255, 0, 0, 44100 };
            ctx->alac = alac_decoder_create(fmtp);
            if (ctx->alac) {
                ctx->pcmSamples = static_cast<size_t>(ctx->audioSpf) * 2;
                ctx->pcmBuf = static_cast<int16_t*>(std::malloc(ctx->pcmSamples * sizeof(int16_t)));
                if (!ctx->pcmBuf) {
                    ctx->releaseAudioDecoderLocked();
                }
            }
            if (!ctx->alac) {
                LOGE("ALAC decoder init failed (spf=%u)", ctx->audioSpf);
            }
        }
    }
    LOGI("audio stream %s (ct=%d)", running ? "started" : "stopped", ct);
    ctx->emitPlaybackState(running);
}

void cb_audio_process(void* cls, raop_ntp_t* /* ntp */, audio_decode_struct* data) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    if (!ctx || !data || !data->data || data->data_len <= 0) return;
    if (ctx->released.load()) return;

    const void* payload = data->data;
    int payloadLen = data->data_len;
    int ct = data->ct;

    std::unique_lock<std::mutex> audioLock(ctx->audioMutex);
    if (ct == AUDIO_CT_ALAC) {
        if (!ctx->alac || !ctx->pcmBuf) return;
        int frames = alac_decoder_decode(
            ctx->alac,
            reinterpret_cast<const uint8_t*>(data->data),
            static_cast<size_t>(data->data_len),
            ctx->pcmBuf,
            ctx->pcmSamples);
        if (frames <= 0) {
            if (ctx->alacErrors++ < 5) {
                LOGW("ALAC decode failed (%d) on %d byte packet", frames, data->data_len);
            }
            return;
        }
        payload = ctx->pcmBuf;
        payloadLen = frames * alac_decoder_channels(ctx->alac) * static_cast<int>(sizeof(int16_t));
        ct = AUDIO_CT_PCM;
    }

    JNIEnv* env = env_for_thread();
    if (!env || !ctx->onAudioFrame) return;
    jobject listener = ctx->snapshotListener(env);
    if (!listener) return;
    jbyteArray frame = env->NewByteArray(payloadLen);
    if (!frame) {
        env->ExceptionClear();
        env->DeleteLocalRef(listener);
        return;
    }
    env->SetByteArrayRegion(frame, 0, payloadLen, reinterpret_cast<const jbyte*>(payload));
    audioLock.unlock();

    env->CallVoidMethod(listener, ctx->onAudioFrame, frame, static_cast<jint>(ct));
    env->DeleteLocalRef(frame);
    env->DeleteLocalRef(listener);
    if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
}

void cb_audio_flush(void* cls) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    if (ctx) ctx->emitAudioFlush();
}

void cb_audio_set_volume(void* cls, float volumeDb) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    if (!ctx) return;
    ctx->volumeDb.store(volumeDb);
    float linear = raopDbToLinear01(volumeDb);
    ctx->volume01.store(linear);
    ctx->emitVolume(linear);
}

double cb_audio_get_volume(void* cls) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    return ctx ? static_cast<double>(ctx->volumeDb.load()) : 0.0;
}

void cb_audio_set_metadata(void* cls, const void* buf, int len) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    if (!ctx || !buf || len <= 0) return;
    dmap_meta_t meta;
    dmap_parse(reinterpret_cast<const unsigned char*>(buf), static_cast<size_t>(len), &meta);
    {
        std::lock_guard<std::mutex> lock(ctx->metaMutex);
        if (meta.have_title) ctx->lastTitle.assign(meta.title);
        if (meta.have_artist) ctx->lastArtist.assign(meta.artist);
        if (meta.have_album) ctx->lastAlbum.assign(meta.album);
    }
    LOGI("DMAP metadata: title='%s' artist='%s' album='%s'",
         meta.have_title ? meta.title : "",
         meta.have_artist ? meta.artist : "",
         meta.have_album ? meta.album : "");
    ctx->emitMetadataSnapshot();
}

void cb_audio_set_coverart(void* cls, const void* buf, int len) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    if (!ctx || !buf || len <= 0) return;
    const auto* b = reinterpret_cast<const unsigned char*>(buf);
    const bool isPng = (len >= 8 && b[0] == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G');
    LOGI("cover art received: %d bytes (%s)", len, isPng ? "image/png" : "image/jpeg");
    ctx->emitArtwork(b, len, isPng ? "image/png" : "image/jpeg");
}

void cb_audio_set_progress(void* cls, uint32_t* start, uint32_t* curr, uint32_t* end) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    if (!ctx || !start || !curr || !end) return;
    int32_t posSamples = static_cast<int32_t>(*curr - *start);
    int32_t durSamples = static_cast<int32_t>(*end - *start);
    jlong posMs = (posSamples > 0) ? (static_cast<jlong>(posSamples) * 1000LL / 44100LL) : 0LL;
    jlong durMs = (durSamples > 0) ? (static_cast<jlong>(durSamples) * 1000LL / 44100LL) : 0LL;
    {
        std::lock_guard<std::mutex> lock(ctx->metaMutex);
        ctx->lastPositionMs = posMs;
        ctx->lastDurationMs = durMs;
    }
    ctx->emitMetadataSnapshot();
}

void cb_audio_remote_control_id(void* cls, const char* dacp_id, const char* active_remote_header) {
    auto* ctx = static_cast<AirPlayContext*>(cls);
    if (!ctx) return;
    std::string id = dacp_id ? dacp_id : "";
    std::string active = active_remote_header ? active_remote_header : "";
    {
        std::lock_guard<std::mutex> lock(ctx->dacpMutex);
        ctx->dacpId = id;
        ctx->activeRemote = active;
    }
    LOGI("DACP registered (id='%s', activeRemote='%s')", id.c_str(), active.c_str());
    ctx->emitDacpInfo(id, active);
}

// Note: raop.h export_dacp has reversed parameter order (active_remote, dacp_id).
void cb_export_dacp(void* cls, const char* active_remote, const char* dacp_id) {
    cb_audio_remote_control_id(cls, dacp_id, active_remote);
}

const char* cb_passwd(void* /* cls */, int* /* len */) { return nullptr; }
void cb_register_client(void* /* cls */, const char*, const char*, const char*) {}
bool cb_check_register(void* /* cls */, const char*) { return true; }
void cb_display_pin(void* /* cls */, char*) {}

void stopContextLocked(AirPlayContext* ctx) {
    if (ctx->raop != nullptr) {
        raop_stop_httpd(ctx->raop);
    }
    if (ctx->dnssd != nullptr) {
        dnssd_unregister_raop(ctx->dnssd);
        dnssd_unregister_airplay(ctx->dnssd);
        dnssd_destroy(ctx->dnssd);
        ctx->dnssd = nullptr;
    }
    if (ctx->raop != nullptr) {
        raop_destroy(ctx->raop);
        ctx->raop = nullptr;
    }
    {
        std::lock_guard<std::mutex> audioLock(ctx->audioMutex);
        ctx->releaseAudioDecoderLocked();
    }
    ctx->suppressNextConnDestroy.store(0);
    ctx->running.store(false);
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /* reserved */) {
    g_vm = vm;
    ensure_tls_key();
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    jclass strCls = env->FindClass("java/lang/String");
    if (strCls) {
        g_string_class = static_cast<jclass>(env->NewGlobalRef(strCls));
        env->DeleteLocalRef(strCls);
        g_string_from_bytes = env->GetMethodID(g_string_class, "<init>", "([BLjava/lang/String;)V");
        jstring utf8 = env->NewStringUTF("UTF-8");
        g_utf8_charset = utf8 ? static_cast<jstring>(env->NewGlobalRef(utf8)) : nullptr;
        if (utf8) env->DeleteLocalRef(utf8);
    }
    return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL
Java_com_portalhacks_frame_airplay_AirPlayNative_nativeInit(
    JNIEnv* env,
    jobject /* thiz */,
    jstring deviceName,
    jobject listener) {
    auto* ctx = new AirPlayContext();
    ctx->deviceName = jstringToUtf8(env, deviceName);
    if (ctx->deviceName.empty()) {
        ctx->deviceName = "Portal Go";
    }
    deriveHardwareId(ctx->deviceName, ctx->hwAddr, ctx->deviceIdHex);

    if (listener != nullptr) {
        ctx->listenerGlobalRef = env->NewGlobalRef(listener);
        jclass cls = env->GetObjectClass(listener);
        if (cls != nullptr) {
            ctx->onConnectionState = env->GetMethodID(cls, "onConnectionState", "(ZLjava/lang/String;)V");
            ctx->onPlaybackState = env->GetMethodID(cls, "onPlaybackState", "(Z)V");
            ctx->onMetadata = env->GetMethodID(cls, "onMetadata", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JJ)V");
            ctx->onArtwork = env->GetMethodID(cls, "onArtwork", "([BLjava/lang/String;)V");
            ctx->onVolumeChanged = env->GetMethodID(cls, "onVolumeChanged", "(F)V");
            ctx->onAudioFrame = env->GetMethodID(cls, "onAudioFrame", "([BI)V");
            ctx->onAudioFlush = env->GetMethodID(cls, "onAudioFlush", "()V");
            ctx->onDacpInfo = env->GetMethodID(cls, "onDacpInfo", "(Ljava/lang/String;Ljava/lang/String;)V");
            env->DeleteLocalRef(cls);
        }
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
    }

    LOGI("nativeInit ready (deviceName='%s', id=%s, handle=%p)",
         ctx->deviceName.c_str(), ctx->deviceIdHex.c_str(), ctx);
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT jboolean JNICALL
Java_com_portalhacks_frame_airplay_AirPlayNative_nativeStart(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<AirPlayContext*>(handle);
    if (!ctx || ctx->released.load()) {
        LOGW("nativeStart called with invalid handle");
        return JNI_FALSE;
    }

    std::lock_guard<std::mutex> lock(ctx->serverMutex);
    if (ctx->running.load()) {
        return JNI_TRUE;
    }

    raop_callbacks_t callbacks{};
    callbacks.cls = ctx;
    callbacks.audio_process = cb_audio_process;
    callbacks.video_process = cb_video_process;
    callbacks.video_pause = cb_video_stub_void;
    callbacks.video_resume = cb_video_stub_void;
    callbacks.conn_feedback = cb_video_stub_void;
    callbacks.conn_reset = cb_conn_reset;
    callbacks.video_reset = cb_video_reset;
    callbacks.conn_init = cb_video_stub_void;
    callbacks.conn_destroy = cb_conn_destroy;
    callbacks.audio_flush = cb_audio_flush;
    callbacks.video_flush = cb_video_stub_void;
    callbacks.audio_set_client_volume = cb_audio_get_volume;
    callbacks.audio_set_volume = cb_audio_set_volume;
    callbacks.audio_set_metadata = cb_audio_set_metadata;
    callbacks.audio_set_coverart = cb_audio_set_coverart;
    callbacks.audio_stop_coverart_rendering = cb_video_stub_void;
    callbacks.audio_remote_control_id = cb_audio_remote_control_id;
    callbacks.audio_set_progress = cb_audio_set_progress;
    callbacks.audio_get_format = cb_audio_get_format;
    callbacks.audio_running = cb_audio_running;
    callbacks.video_report_size = cb_video_report_size;
    callbacks.mirror_video_running = cb_mirror_video_running;
    callbacks.report_client_request = cb_report_client_request;
    callbacks.display_pin = cb_display_pin;
    callbacks.register_client = cb_register_client;
    callbacks.check_register = cb_check_register;
    callbacks.passwd = cb_passwd;
    callbacks.export_dacp = cb_export_dacp;
    callbacks.video_set_codec = cb_video_set_codec;
    callbacks.on_video_play = cb_video_play;
    callbacks.on_video_scrub = cb_video_scrub;
    callbacks.on_video_rate = cb_video_rate;
    callbacks.on_video_stop = cb_video_stub_void;
    callbacks.on_video_acquire_playback_info = cb_video_info;
    callbacks.on_video_playlist_remove = cb_video_playlist_remove;

    raop_t* raop = raop_init(&callbacks);
    if (!raop) {
        LOGE("raop_init failed");
        return JNI_FALSE;
    }
    raop_set_log_callback(raop, cb_log, ctx);
    raop_set_log_level(raop, LOGGER_INFO);

    // Enable nohold (1) so a reconnecting or new AirPlay client can evict a stale/half-open
    // RAOP connection instead of being permanently rejected with HTTP 409 Conflict.
    // Passing "" for keyfile tells UxPlay's ed25519_key_generate (which calls strlen)
    // to generate an ephemeral in-memory Ed25519 key without dereferencing nullptr.
    int rc = raop_init2(raop, 1, ctx->deviceIdHex.c_str(), "");
    if (rc < 0) {
        LOGE("raop_init2 failed (rc=%d)", rc);
        raop_destroy(raop);
        return JNI_FALSE;
    }

    int dnssdError = 0;
    dnssd_t* dnssd = dnssd_init(
        ctx->deviceName.c_str(),
        static_cast<int>(ctx->deviceName.size()),
        reinterpret_cast<const char*>(ctx->hwAddr),
        6,
        0,
        &dnssdError);
    if (!dnssd || dnssdError != 0) {
        LOGE("dnssd_init failed (err=%d)", dnssdError);
        if (dnssd) dnssd_destroy(dnssd);
        raop_destroy(raop);
        return JNI_FALSE;
    }

    // Audio-only: keep video mirroring / HEVC features disabled.
    dnssd_set_airplay_features(dnssd, 0, 0);   // Video bit off
    dnssd_set_airplay_features(dnssd, 42, 0);  // HEVC bit off
    raop_set_dnssd(raop, dnssd);

    unsigned short tcpPorts[2] = { 7100, DEFAULT_AIRPLAY_PORT };
    unsigned short udpPorts[3] = { 7011, 7001, 7101 };
    raop_set_tcp_ports(raop, tcpPorts);
    raop_set_udp_ports(raop, udpPorts);

    unsigned short port = DEFAULT_AIRPLAY_PORT;
    int rcRaop = dnssd_register_raop(dnssd, port);
    int rcAirplay = dnssd_register_airplay(dnssd, port);
    if (rcRaop != 0 || rcAirplay != 0) {
        LOGE("mDNS register failed (raop=%d airplay=%d)", rcRaop, rcAirplay);
        dnssd_unregister_raop(dnssd);
        dnssd_unregister_airplay(dnssd);
        dnssd_destroy(dnssd);
        raop_destroy(raop);
        return JNI_FALSE;
    }

    rc = raop_start_httpd(raop, &port);
    if (rc < 0) {
        LOGE("raop_start_httpd failed (rc=%d port=%u)", rc, port);
        raop_stop_httpd(raop);
        dnssd_unregister_raop(dnssd);
        dnssd_unregister_airplay(dnssd);
        dnssd_destroy(dnssd);
        raop_destroy(raop);
        return JNI_FALSE;
    }
    raop_set_port(raop, port);

    ctx->dnssd = dnssd;
    ctx->raop = raop;
    ctx->running.store(true);
    LOGI("AirPlay audio-only receiver advertising '%s' on port %u (_raop._tcp / _airplay._tcp)",
         ctx->deviceName.c_str(), port);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_portalhacks_frame_airplay_AirPlayNative_nativeStop(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<AirPlayContext*>(handle);
    if (!ctx) return;
    std::lock_guard<std::mutex> lock(ctx->serverMutex);
    stopContextLocked(ctx);
    LOGI("AirPlay receiver stopped for '%s'", ctx->deviceName.c_str());
}

JNIEXPORT void JNICALL
Java_com_portalhacks_frame_airplay_AirPlayNative_nativeSetVolume(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jfloat volume01) {
    auto* ctx = reinterpret_cast<AirPlayContext*>(handle);
    if (!ctx) return;
    float clamped = volume01 < 0.0f ? 0.0f : (volume01 > 1.0f ? 1.0f : volume01);
    float db = linear01ToRaopDb(clamped);
    ctx->volume01.store(clamped);
    ctx->volumeDb.store(db);
    LOGI("nativeSetVolume %.2f -> %.1f dB", clamped, db);
}

JNIEXPORT void JNICALL
Java_com_portalhacks_frame_airplay_AirPlayNative_nativeSendCommand(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jstring command) {
    auto* ctx = reinterpret_cast<AirPlayContext*>(handle);
    if (!ctx) return;
    std::string cmd = jstringToUtf8(env, command);
    std::string id, active;
    {
        std::lock_guard<std::mutex> lock(ctx->dacpMutex);
        id = ctx->dacpId;
        active = ctx->activeRemote;
    }
    LOGI("nativeSendCommand cmd='%s' (dacpId='%s', activeRemote='%s')",
         cmd.c_str(), id.c_str(), active.c_str());
    // UxPlay core does not expose a direct DACP HTTP client; when a sender provides
    // dacp_id + Active-Remote, reverse control requires resolving _dacp._tcp.
}

JNIEXPORT void JNICALL
Java_com_portalhacks_frame_airplay_AirPlayNative_nativeRelease(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<AirPlayContext*>(handle);
    if (!ctx) return;
    ctx->released.store(true);
    {
        std::lock_guard<std::mutex> lock(ctx->serverMutex);
        stopContextLocked(ctx);
    }
    {
        std::lock_guard<std::mutex> lock(ctx->listenerMutex);
        if (ctx->listenerGlobalRef != nullptr) {
            env->DeleteGlobalRef(ctx->listenerGlobalRef);
            ctx->listenerGlobalRef = nullptr;
        }
    }
    LOGI("nativeRelease complete (handle=%p)", ctx);
    delete ctx;
}

}  // extern "C"
