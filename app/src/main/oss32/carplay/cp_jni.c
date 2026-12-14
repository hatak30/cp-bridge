// cp_jni.c — JNI bridge from the app (Kotlin) to the engine, exported by libcarplay_engine64.so.
//
// Kotlin (dev.hatak.carplayprobe.NativeEngine) calls these functions directly, and the engine's callbacks
// upcall static methods on the same class. The engine runs in-process and 64-bit (no box libs, no 32-bit
// helper); engine threads that upcall into the JVM attach via AttachCurrentThread.
#include "carplay_engine.h"

#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

static JavaVM *g_vm;
static jclass  g_cls;          // global ref to NativeEngine
static jmethodID m_log, m_display, m_started, m_ended, m_command;
static volatile int g_log = 1; // NativeEngine.nativeSetLog: release builds keep no log, so don't build lines

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    return JNI_VERSION_1_6;
}

// Engine threads attach once and stay attached until they exit: attaching per upcall created (and dropped) a
// java.lang.Thread for every log line and HID report. The key's destructor detaches at thread exit (ART aborts if
// an attached native thread exits attached). Threads that were Java threads already are never detached here.
static pthread_key_t g_detach_key;
static pthread_once_t g_detach_once = PTHREAD_ONCE_INIT;
static void detach_at_exit(void *v) { (void)v; if (g_vm) (*g_vm)->DetachCurrentThread(g_vm); }
static void make_detach_key(void) { pthread_key_create(&g_detach_key, detach_at_exit); }

static JNIEnv *env_for_upcall(void) {
    JNIEnv *env = NULL;
    if (!g_vm) return NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) return env;
    JavaVMAttachArgs args = { JNI_VERSION_1_6, "cp-engine", NULL };
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, &args) != 0) return NULL;
    pthread_once(&g_detach_once, make_detach_key);
    pthread_setspecific(g_detach_key, (void *)1);
    return env;
}

// A Kotlin exception must not stay pending: the next JNI call on this thread would abort the app (CheckJNI),
// and one left at thread exit is fatal.
static void clear_exc(JNIEnv *e) { if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionDescribe(e); (*e)->ExceptionClear(e); } }

// NewStringUTF accepts only Modified UTF-8; engine strings can carry car-sent bytes (bplist ASCII strings with
// high bytes, truncated multi-byte sequences, raw request lines). Pass valid sequences, '?' for anything else.
static jstring jstr(JNIEnv *e, const char *s) {
    if (!s) s = "";
    size_t n = strlen(s);
    char stackbuf[600]; char *o = n < sizeof stackbuf ? stackbuf : (char *)malloc(n + 1);
    if (!o) return NULL;
    const unsigned char *p = (const unsigned char *)s; size_t k = 0;
    for (size_t i = 0; i < n; ) {
        unsigned char c = p[i];
        int len = c < 0x80 ? 1 : (c & 0xE0) == 0xC0 ? 2 : (c & 0xF0) == 0xE0 ? 3 : 0;   // no 4-byte forms in MUTF-8
        int ok = len > 0 && i + (size_t)len <= n;
        for (int j = 1; ok && j < len; j++) ok = (p[i + j] & 0xC0) == 0x80;
        if (ok && len == 2 && c < 0xC2) ok = 0;   // overlong
        if (ok) { memcpy(o + k, p + i, (size_t)len); k += (size_t)len; i += (size_t)len; }
        else { o[k++] = '?'; i++; }
    }
    o[k] = 0;
    jstring js = (*e)->NewStringUTF(e, o);
    if (o != stackbuf) free(o);
    if (!js) clear_exc(e);
    return js;
}

// ---- engine callbacks -> Kotlin static methods ---------------------------------------------------

static void cb_log(void *ctx, const char *line) {
    (void)ctx; if (!g_cls || !m_log || !g_log) return;
    JNIEnv *e = env_for_upcall(); if (!e) return;
    jstring s = jstr(e, line); if (!s) return;
    (*e)->CallStaticVoidMethod(e, g_cls, m_log, s);
    clear_exc(e);
    (*e)->DeleteLocalRef(e, s);
}
static void cb_display(void *ctx, int w, int h, const char *uuid) {
    (void)ctx; if (!g_cls || !m_display) return;
    JNIEnv *e = env_for_upcall(); if (!e) return;
    jstring s = jstr(e, uuid); if (!s) return;
    (*e)->CallStaticVoidMethod(e, g_cls, m_display, (jint)w, (jint)h, s);
    clear_exc(e);
    (*e)->DeleteLocalRef(e, s);
}
static void cb_started(void *ctx) {
    (void)ctx; if (!g_cls || !m_started) return;
    JNIEnv *e = env_for_upcall(); if (!e) return;
    (*e)->CallStaticVoidMethod(e, g_cls, m_started);
    clear_exc(e);
}
static void cb_ended(void *ctx) {
    (void)ctx; if (!g_cls || !m_ended) return;
    JNIEnv *e = env_for_upcall(); if (!e) return;
    (*e)->CallStaticVoidMethod(e, g_cls, m_ended);
    clear_exc(e);
}
static void cb_command(void *ctx, cp_command cmd, long arg0, const char *str, const uint8_t *data, size_t n) {
    (void)ctx; if (!g_cls || !m_command) return;
    JNIEnv *e = env_for_upcall(); if (!e) return;
    jbyteArray arr = NULL;
    if (data && n) {
        arr = (*e)->NewByteArray(e, (jsize)n);
        if (!arr) { clear_exc(e); return; }
        (*e)->SetByteArrayRegion(e, arr, 0, (jsize)n, (const jbyte *)data);
    }
    jstring js = jstr(e, str);
    if (!js) { if (arr) (*e)->DeleteLocalRef(e, arr); return; }
    (*e)->CallStaticVoidMethod(e, g_cls, m_command, (jint)cmd, (jlong)arg0, js, arr);
    clear_exc(e);
    (*e)->DeleteLocalRef(e, js);
    if (arr) (*e)->DeleteLocalRef(e, arr);
}

// ---- JNI entry points --------------------------------------------------------------------------

#define NE(name) Java_dev_hatak_carplayprobe_NativeEngine_##name

JNIEXPORT jlong JNICALL NE(nativeCreate)(JNIEnv *env, jclass cls, jstring jdev, jstring jmodel) {
    if (!g_cls) {
        g_cls = (jclass)(*env)->NewGlobalRef(env, cls);
        m_log     = (*env)->GetStaticMethodID(env, cls, "onLog", "(Ljava/lang/String;)V");
        m_display = (*env)->GetStaticMethodID(env, cls, "onDisplay", "(IILjava/lang/String;)V");
        m_started = (*env)->GetStaticMethodID(env, cls, "onStarted", "()V");
        m_ended   = (*env)->GetStaticMethodID(env, cls, "onEnded", "()V");
        m_command = (*env)->GetStaticMethodID(env, cls, "onCommand", "(IJLjava/lang/String;[B)V");
    }
    cp_config cfg; memset(&cfg, 0, sizeof cfg);
    const char *dev = jdev ? (*env)->GetStringUTFChars(env, jdev, NULL) : NULL;
    const char *model = jmodel ? (*env)->GetStringUTFChars(env, jmodel, NULL) : NULL;
    static char devbuf[64], modelbuf[64];
    if (dev) { strncpy(devbuf, dev, sizeof devbuf - 1); cfg.device_id = devbuf; }
    cfg.name = "CarPlayPhone";
    cfg.model = model ? (strncpy(modelbuf, model, sizeof modelbuf - 1), modelbuf) : "iPhone9,4";
    cfg.os_build = "19H380"; cfg.source_version = "620.8.2"; cfg.listen_port = 49431;
    cfg.media_latency_ms = 1000;
    if (dev) (*env)->ReleaseStringUTFChars(env, jdev, dev);
    if (model) (*env)->ReleaseStringUTFChars(env, jmodel, model);

    cp_callbacks cb; memset(&cb, 0, sizeof cb);
    cb.on_log = cb_log; cb.on_display = cb_display;
    cb.on_session_started = cb_started; cb.on_session_ended = cb_ended; cb.on_command = cb_command;
    return (jlong)(intptr_t)cp_engine_create(&cfg, &cb);
}

JNIEXPORT jint JNICALL NE(nativeConnect)(JNIEnv *env, jclass cls, jlong h, jstring jhost, jint port) {
    (void)cls;
    cp_engine *e = (cp_engine *)(intptr_t)h; if (!e) return -1;
    const char *host = (*env)->GetStringUTFChars(env, jhost, NULL);
    cp_peer peer; memset(&peer, 0, sizeof peer); peer.host = host; peer.port = (uint16_t)port;
    int rc = cp_engine_connect(e, &peer);
    (*env)->ReleaseStringUTFChars(env, jhost, host);
    return rc;
}

JNIEXPORT jint JNICALL NE(nativeSendVideo)(JNIEnv *env, jclass cls, jlong h, jbyteArray data, jint isConfig) {
    (void)cls;
    cp_engine *e = (cp_engine *)(intptr_t)h; if (!e || !data) return -1;
    jsize n = (*env)->GetArrayLength(env, data);
    jbyte *p = (*env)->GetByteArrayElements(env, data, NULL);
    if (!p) return -1;
    int rc = cp_engine_send_video(e, (const uint8_t *)p, (size_t)n, isConfig);
    (*env)->ReleaseByteArrayElements(env, data, p, JNI_ABORT);
    return rc;
}

JNIEXPORT jint JNICALL NE(nativeSendAudio)(JNIEnv *env, jclass cls, jlong h, jbyteArray pcm, jint frames) {
    (void)cls;
    cp_engine *e = (cp_engine *)(intptr_t)h; if (!e || !pcm || frames <= 0) return -1;
    if ((jlong)frames * 4 > (*env)->GetArrayLength(env, pcm)) return -1;   // stereo s16: never read past the array
    jbyte *p = (*env)->GetByteArrayElements(env, pcm, NULL);   // interleaved int16 PCM, little-endian
    if (!p) return -1;
    int rc = cp_engine_send_audio(e, (const int16_t *)p, frames);
    (*env)->ReleaseByteArrayElements(env, pcm, p, JNI_ABORT);
    return rc;
}

JNIEXPORT jintArray JNICALL NE(nativeCarMicFormat)(JNIEnv *env, jclass cls, jlong h) {
    (void)cls;
    cp_audio_fmt f; memset(&f, 0, sizeof f);
    cp_engine *e = (cp_engine *)(intptr_t)h;
    if (e) cp_engine_car_mic_format(e, &f);
    jint v[3] = { (jint)f.format, (jint)f.sample_rate, (jint)f.channels };
    jintArray a = (*env)->NewIntArray(env, 3);
    if (a) (*env)->SetIntArrayRegion(env, a, 0, 3, v);
    return a;
}

JNIEXPORT jint JNICALL NE(nativeTakeScreen)(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    cp_engine *e = (cp_engine *)(intptr_t)h; return e ? cp_engine_take_screen(e) : -1;
}

JNIEXPORT jint JNICALL NE(nativeTakeAudio)(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    cp_engine *e = (cp_engine *)(intptr_t)h; return e ? cp_engine_take_audio(e) : -1;
}

JNIEXPORT jint JNICALL NE(nativeReleaseAudio)(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    cp_engine *e = (cp_engine *)(intptr_t)h; return e ? cp_engine_release_audio(e) : -1;
}

JNIEXPORT jint JNICALL NE(nativeStopMic)(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    cp_engine *e = (cp_engine *)(intptr_t)h; return e ? cp_engine_stop_mic(e) : -1;
}

JNIEXPORT jint JNICALL NE(nativeStartMic)(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls; cp_engine *e = (cp_engine *)(intptr_t)h; return e ? cp_engine_start_mic(e) : -1;
}

JNIEXPORT jint JNICALL NE(nativeReadMic)(JNIEnv *env, jclass cls, jlong h, jbyteArray out) {
    (void)cls;
    cp_engine *e = (cp_engine *)(intptr_t)h; if (!e || !out) return 0;
    jsize cap = (*env)->GetArrayLength(env, out);
    static __thread uint8_t buf[8192];   // one frame (AAC-ELD, far smaller); copy back only what was read
    if (cap > (jsize)sizeof buf) cap = (jsize)sizeof buf;
    int n = cp_engine_read_car_mic(e, (int16_t *)buf, (int)(cap / 2));
    if (n > 0) (*env)->SetByteArrayRegion(env, out, 0, n, (const jbyte *)buf);
    return n;
}

JNIEXPORT jint JNICALL NE(nativeSendIap)(JNIEnv *env, jclass cls, jlong h, jbyteArray data) {
    (void)cls;
    cp_engine *e = (cp_engine *)(intptr_t)h; if (!e || !data) return -1;
    jsize n = (*env)->GetArrayLength(env, data);
    jbyte *p = (*env)->GetByteArrayElements(env, data, NULL);
    if (!p) return -1;
    int rc = cp_engine_send_iap(e, (const uint8_t *)p, (size_t)n);
    (*env)->ReleaseByteArrayElements(env, data, p, JNI_ABORT);
    return rc;
}

JNIEXPORT void JNICALL NE(nativeNotifyIapReady)(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    cp_engine *e = (cp_engine *)(intptr_t)h; if (e) cp_engine_notify_iap_ready(e);
}

JNIEXPORT void JNICALL NE(nativeShutdown)(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    cp_engine *e = (cp_engine *)(intptr_t)h; if (e) cp_engine_shutdown(e);
}

JNIEXPORT void JNICALL NE(nativeSetLog)(JNIEnv *env, jclass cls, jboolean on) {
    (void)env; (void)cls; g_log = on ? 1 : 0;
}

JNIEXPORT void JNICALL NE(nativeDestroy)(JNIEnv *env, jclass cls, jlong h) {
    (void)env; (void)cls;
    cp_engine *e = (cp_engine *)(intptr_t)h; if (e) cp_engine_destroy(e);
}
