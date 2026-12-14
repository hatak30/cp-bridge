// cp_session.c — the engine: implements carplay_engine.h. Owns the control connection, drives the
// handshake through RECORD, and runs the event / timing / keep-alive channels. Screen and audio are
// added on top (cp_screen.c, cp_audio.c). Crypto, framing, plist, TLV and pairing are the cp_* modules.
#include "carplay_engine.h"

#include "cp_rtsp.h"
#include "cp_pair.h"
#include "cp_crypto.h"
#include "cp_frame.h"
#include "cp_plist.h"
#include "cp_screen.h"
#include "cp_audio.h"
#include "cp_srp.h"
#include "cp_aac.h"
#include "cp_tlv.h"

#include <arpa/inet.h>
#include <netinet/in.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <sys/time.h>

#ifndef MSG_NOSIGNAL   // macOS (desk builds): no such flag
#define MSG_NOSIGNAL 0
#endif
#include <time.h>
#include <unistd.h>

#define NTP_UNIX_OFFSET 0x83AA7E80ULL   // 2208988800: Unix epoch -> NTP epoch

struct cp_engine {
    cp_config    cfg;
    cp_callbacks cb;
    char         cfg_strings[6][128];   // backing store for the config's const char* fields
    char         dev_hdr[96];           // "X-Apple-Device-ID: <id>\r\n", added to every SETUP

    cp_rtsp     *ctrl;
    pthread_mutex_t ctrl_mx;
    cp_pair      pair;
    char         car_host[46];

    // negotiated ports
    int          event_port, timing_port_remote, keepalive_port_remote;
    char         session_uri[80];   // rtsp://<car>/<session id>, reused for stream SETUPs

    // our timing UDP socket (local port goes in SETUP as timingPort)
    int          timing_fd;
    uint16_t     timing_local_port;

    // event channel (framed; the car sends POST /command to us)
    int          event_fd;
    uint8_t      ev_tx[32], ev_rx[32];
    uint64_t     ev_tx_ctr, ev_rx_ctr;
    pthread_mutex_t ev_tx_mx;

    // screen stream (cp_screen.c); keyed from the pair-verify shared secret
    cp_screen    screen;
    int          screen_up;
    int          screen_failed;

    // media audio stream (cp_audio.c) + its AAC-LC encoder and a PCM accumulator for frame alignment
    cp_audio     audio;
    int          audio_up;
    int          audio_failed;

    // Media is gated on iAP2-over-Wi-Fi. After RECORD the car moves iAP2 onto the session and withholds
    // the stream SETUP response until its iAP2 detect is answered; if we send the screen SETUP first it
    // blocks the control link (and the detect echo behind it) and deadlocks -> black screen. So hold the
    // screen/audio SETUP until Kotlin's Wi-Fi Iap2LinkEngine reports the link up (cp_engine_notify_iap_ready),
    // matching the box order (iAP2-over-WiFi, then SETUP). vcfg caches the encoder's SPS/PPS so we can send
    // the avcC the instant the (deferred) screen stream opens, even though the encoder emits config only once.
    int          iap_up;

    uint8_t     *vcfg;
    size_t       vcfg_n;
    pthread_mutex_t media_mx;   // serializes cp_engine_start_screen across the iap-ready and encoder threads
    pthread_mutex_t audio_mx;   // serializes cp_engine_send_audio: one audio SETUP, one encoder, one PCM buffer
    int          audio_starting;   // the audio SETUP is running on its own thread (see cp_engine_send_audio)
    int          speech_active;    // voice session: media torn down, speech stream up (box order)
    int          car_audio;        // the car has main audio for its own source: media torn down until we claim it
    volatile int mic_running;      // mic_loop keeps reading while set
    pthread_t    th_audio_start;

    // current resource ownership entity (1 = phone/controller, 2 = car), tracked across the car's
    // changeModes so we only re-assert a modesChanged when it actually changes.
    int          mode_screen_ent;   // resourceID 1
    int          mode_audio_ent;    // resourceID 2
    cp_aac_enc  *aac_enc;
    int16_t     *pcm_acc;
    size_t       pcm_n;       // samples (per channel * channels) buffered

    volatile int running;
    int          stopping;   // stop_threads began (atomic): a dead control link then is ours, not the car leaving
    int          ended;      // on_session_ended already reported
    pthread_t    th_timing, th_keepalive, th_event, th_feedback;
    int          timing_steps;

    // iAP2 messages the car sent on the session, queued for cp_engine_take_iap
    struct iap_msg *iap_head, *iap_tail;
    pthread_mutex_t iap_mx;

    // the _carplay-ctrl listener (:49431) the car opens GET /ctrl-int/1/connect on during pair-verify
    int          listen_fd;
    pthread_t    th_listen;

    // car microphone (speech stream, AAC-ELD 24k mono): receive socket, key, decrypted-frame queue
    int          mic_fd;
    uint64_t     mic_stream_id;
    uint8_t      mic_key[32];
    pthread_t    th_mic;
    pthread_mutex_t micctl_mx;          // serialises start_mic / stop_mic / stop_threads around th_mic + mic_fd
    int          mic_queued;            // frames in the mic queue (capped)
    int          mic_up;
    struct iap_msg *mic_head, *mic_tail;   // reuse the FIFO node for decrypted mic frames
    pthread_mutex_t mic_mx;
};

struct iap_msg { struct iap_msg *next; size_t n; uint8_t data[]; };

// ---- small helpers -------------------------------------------------------------------------------

static int send_command(cp_engine *e, cp_val *dict);   // POST /command on control (defined below)
static int start_audio(cp_engine *e);                  // media audio SETUP + open (defined below)
static int start_mic(cp_engine *e);                    // speech SETUP + receive thread (defined below)
static void send_modes_full(cp_engine *e, int screen_ent, int audio_ent);   // modesChanged (defined below)

#ifndef CP_RELEASE
static void englog_impl(cp_engine *e, const char *fmt, ...) {
    if (!e->cb.on_log) return;
    char line[512];
    va_list ap; va_start(ap, fmt); vsnprintf(line, sizeof line, fmt, ap); va_end(ap);
    e->cb.on_log(e->cb.ctx, line);
}
#define englog(e, ...) englog_impl((e), __VA_ARGS__)
#else
// Release (CP_HARDEN): the log format strings — "license: valid for this car", etc. — must NOT ship in the
// binary (they'd map out the licensing logic for an attacker). Discard them at the preprocessor, so nothing
// is compiled in. Release logging is off on the Kotlin side anyway (LogBus is debug-only).
#define englog(e, ...) ((void)(e))
#endif


// ---- lifecycle -----------------------------------------------------------------------------------

cp_engine *cp_engine_create(const cp_config *cfg, const cp_callbacks *cb) {
    cp_engine *e = (cp_engine *)calloc(1, sizeof *e);
    if (!e) return NULL;
    e->cfg = *cfg;
    e->cb = *cb;
    // copy the config strings we keep referencing
    const char *src[6] = { cfg->device_id, cfg->name, cfg->model, cfg->os_build, cfg->source_version, NULL };
    const char **dst[6] = { &e->cfg.device_id, &e->cfg.name, &e->cfg.model, &e->cfg.os_build, &e->cfg.source_version, NULL };
    for (int i = 0; i < 5; i++) {
        if (src[i]) { strncpy(e->cfg_strings[i], src[i], sizeof e->cfg_strings[i] - 1); *dst[i] = e->cfg_strings[i]; }
        else *dst[i] = NULL;
    }
    pthread_mutex_init(&e->ctrl_mx, NULL);
    pthread_mutex_init(&e->ev_tx_mx, NULL);
    pthread_mutex_init(&e->iap_mx, NULL);
    pthread_mutex_init(&e->mic_mx, NULL);
    pthread_mutex_init(&e->media_mx, NULL);
    pthread_mutex_init(&e->audio_mx, NULL);
    pthread_mutex_init(&e->micctl_mx, NULL);
    e->timing_fd = e->event_fd = e->mic_fd = e->listen_fd = -1;
    e->mode_screen_ent = e->mode_audio_ent = 1;   // phone owns the resources once set up
    snprintf(e->dev_hdr, sizeof e->dev_hdr, "X-Apple-Device-ID: %s\r\n", e->cfg.device_id ? e->cfg.device_id : "");
    return e;
}

static void stop_threads(cp_engine *e) {
    __atomic_store_n(&e->stopping, 1, __ATOMIC_SEQ_CST);   // before cp_rtsp_fail, so the monitor can tell
    e->running = 0;
    // Unblock any thread (e.g. the event reader auto-echoing iAP2) that is parked in cp_rtsp_request on
    // the full-duplex control link; otherwise the joins below would wait on a response that never comes.
    if (e->ctrl) cp_rtsp_fail(e->ctrl);
    if (e->th_timing)    pthread_join(e->th_timing, NULL);
    if (e->th_keepalive) pthread_join(e->th_keepalive, NULL);
    if (e->th_feedback)  pthread_join(e->th_feedback, NULL);
    if (e->th_event)     pthread_join(e->th_event, NULL);
    pthread_mutex_lock(&e->micctl_mx);   // stop_mic may be joining it too: one joiner only
    e->mic_running = 0;
    if (e->th_mic) { pthread_join(e->th_mic, NULL); e->th_mic = 0; }
    pthread_mutex_unlock(&e->micctl_mx);
    pthread_mutex_lock(&e->audio_mx);    // no feeder creates a new one: they check `stopping` under this lock
    pthread_t as = e->th_audio_start; e->th_audio_start = 0;
    pthread_mutex_unlock(&e->audio_mx);
    if (as) pthread_join(as, NULL);      // unblocked by cp_rtsp_fail above
    if (e->listen_fd >= 0) { close(e->listen_fd); e->listen_fd = -1; }
    if (e->th_listen)    pthread_join(e->th_listen, NULL);
    e->th_timing = e->th_keepalive = e->th_event = e->th_listen = 0;
    e->th_feedback = 0;
}

// The _carplay-ctrl listener the car opens GET /ctrl-int/1/connect on during pair-verify. Answer 200 so
// the car continues. Plaintext, one short request per connection. Advertised via Bonjour by Kotlin.
static void *listen_loop(void *arg) {
    cp_engine *e = (cp_engine *)arg;
    struct timeval tv = { 1, 0 };
    setsockopt(e->listen_fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    while (e->running || e->listen_fd >= 0) {
        struct sockaddr_in a; socklen_t al = sizeof a;
        int c = accept(e->listen_fd, (struct sockaddr *)&a, &al);
        if (c < 0) { if (!e->running && e->listen_fd < 0) break; continue; }
        struct timeval ct = { 2, 0 };
        setsockopt(c, SOL_SOCKET, SO_RCVTIMEO, &ct, sizeof ct);
        char req[1024]; ssize_t n = recv(c, req, sizeof req - 1, 0);
        if (n > 0) {
            req[n] = 0;
            englog(e, "listener: %.*s", (int)(strchr(req, '\r') ? strchr(req, '\r') - req : 0), req);
        }
        const char *ok = "RTSP/1.0 200 OK\r\nServer: AirPlay/620.8.2\r\nContent-Length: 0\r\n\r\n";
        send(c, ok, strlen(ok), MSG_NOSIGNAL);
        close(c);
    }
    return NULL;
}

static int start_listener(cp_engine *e) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    int one = 1; setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a; memset(&a, 0, sizeof a);
    a.sin_family = AF_INET; a.sin_addr.s_addr = htonl(INADDR_ANY);
    a.sin_port = htons(e->cfg.listen_port ? e->cfg.listen_port : 49431);
    if (bind(fd, (struct sockaddr *)&a, sizeof a) != 0) { close(fd); return -1; }
    if (listen(fd, 4) != 0) { close(fd); return -1; }
    e->listen_fd = fd;
    e->running = 1;
    pthread_create(&e->th_listen, NULL, listen_loop, e);
    englog(e, "ctrl listener up on :%d", e->cfg.listen_port ? e->cfg.listen_port : 49431);
    return 0;
}

// Make every engine call return soon and fail from now on, without freeing anything: the app calls this
// first, waits until no thread is inside the engine, then cp_engine_destroy. (In-process, a destroy under a
// thread still sending video / audio / iAP2 was a use-after-free that killed the app.)
void cp_engine_shutdown(cp_engine *e) {
    if (!e) return;
    __atomic_store_n(&e->stopping, 1, __ATOMIC_SEQ_CST);
    __atomic_store_n(&e->ended, 1, __ATOMIC_SEQ_CST);
    e->running = 0;
    if (e->ctrl) { cp_rtsp_fail(e->ctrl); shutdown(cp_rtsp_fd(e->ctrl), SHUT_RDWR); }
    if (e->screen_up && e->screen.fd >= 0) shutdown(e->screen.fd, SHUT_RDWR);   // a blocked video send returns
    if (e->event_fd >= 0) shutdown(e->event_fd, SHUT_RDWR);
}

void cp_engine_destroy(cp_engine *e) {
    if (!e) return;
    cp_engine_shutdown(e);
    stop_threads(e);
    if (e->aac_enc) cp_aac_enc_close(e->aac_enc);
    free(e->pcm_acc);
    if (e->audio_up) cp_audio_close(&e->audio);
    if (e->screen_up) cp_screen_close(&e->screen);
    if (e->timing_fd >= 0) close(e->timing_fd);
    if (e->event_fd >= 0) close(e->event_fd);
    if (e->ctrl) cp_rtsp_close(e->ctrl);
    if (e->mic_fd >= 0) close(e->mic_fd);
    for (struct iap_msg *m = e->iap_head; m; ) { struct iap_msg *n = m->next; free(m); m = n; }
    for (struct iap_msg *m = e->mic_head; m; ) { struct iap_msg *n = m->next; free(m); m = n; }
    free(e->vcfg);
    pthread_mutex_destroy(&e->media_mx);
    pthread_mutex_destroy(&e->audio_mx);
    pthread_mutex_destroy(&e->mic_mx);
    pthread_mutex_destroy(&e->ctrl_mx);
    pthread_mutex_destroy(&e->ev_tx_mx);
    pthread_mutex_destroy(&e->iap_mx);
    pthread_mutex_destroy(&e->micctl_mx);
    free(e);
}

// ---- a control request under the mutex -----------------------------------------------------------

static int ctrl_req(cp_engine *e, const char *method, const char *uri, const char *ctype,
                    const char *headers, const uint8_t *body, size_t blen, cp_rtsp_resp *resp) {
    // No mutex here: the armed control connection is full-duplex (cp_rtsp.c) and serializes its own writes
    // while letting several requests be outstanding. Serializing a whole request/response here would block
    // the iAP2 ACKs behind the screen SETUP the car withholds until those ACKs arrive -> deadlock.
    return cp_rtsp_request(e->ctrl, method, uri, ctype, headers, body, blen, resp);
}

// ---- handshake steps -----------------------------------------------------------------------------

// HomeKit pair-setup (SRP): three plaintext round trips that register our identity and learn the car's
// long-term key, which pair-verify then checks. The real car requires this; the fake car also runs it.
// The box sends these on every pair-setup POST; a stricter real car routes on them. Content-Type is the
// binary-plist type even though the body is TLV (that is what the box does).
static int pair_setup_post(cp_engine *e, const uint8_t *body, int n, cp_rtsp_resp *resp) {
    char hdr[160];
    snprintf(hdr, sizeof hdr, "X-Apple-HKP: 0\r\nX-Apple-Device-ID: %s\r\nX-Apple-Client-Name: CarPlayPhone\r\n",
             e->cfg.device_id ? e->cfg.device_id : "");
    return cp_rtsp_request(e->ctrl, "POST", "/pair-setup", "application/x-apple-binary-plist", hdr, body, (size_t)n, resp);
}

static int do_pair_setup(cp_engine *e, const uint8_t seed[32]) {
    cp_srp srp;
    cp_srp_init(&srp, seed, e->cfg.device_id ? e->cfg.device_id : "", "3939");
    uint8_t out[512];
    cp_rtsp_resp resp;
    int n = cp_srp_m1(&srp, out, sizeof out);
    if (pair_setup_post(e, out, n, &resp) != 0) { englog(e, "pair-setup M1: no response"); return -1; }
    englog(e, "pair-setup M2: status %d, %zu bytes, state %d, error %d", resp.status, resp.body_len,
           cp_tlv_get_u8(resp.body, resp.body_len, CP_TLV_STATE, -1),
           cp_tlv_get_u8(resp.body, resp.body_len, CP_TLV_ERROR, -1));
    n = cp_srp_m3(&srp, resp.body, resp.body_len, out, sizeof out);
    cp_rtsp_free_resp(&resp);
    if (n < 0) { englog(e, "pair-setup M3 build failed: %d (-10 state -11 salt -12 pubkey)", n); return -1; }
    if (pair_setup_post(e, out, n, &resp) != 0) return -1;
    n = cp_srp_m5(&srp, resp.body, resp.body_len, out, sizeof out);
    cp_rtsp_free_resp(&resp);
    if (n < 0) { englog(e, "pair-setup M5 build failed (proof %d)", n); return -1; }
    if (pair_setup_post(e, out, n, &resp) != 0) return -1;
    int ok = cp_srp_m6(&srp, resp.body, resp.body_len);
    cp_rtsp_free_resp(&resp);
    if (ok != 0) { englog(e, "pair-setup M6 failed: %d", ok); return -1; }
    cp_srp_into_pair(&srp, &e->pair);
    englog(e, "pair-setup ok; car identity '%s'", srp.car_id);
    return 0;
}

static int do_pair_verify(cp_engine *e) {
    uint8_t m1[256], m3[512];
    cp_rtsp_resp resp;
    const char *pv_hdr = "X-Apple-HKP: 2\r\nX-Apple-PD: 1\r\n";   // box's pair-verify headers
    int n = cp_pair_verify_m1(&e->pair, m1, sizeof m1);
    if (cp_rtsp_request(e->ctrl, "POST", "/pair-verify", "application/octet-stream", pv_hdr, m1, n, &resp) != 0) return -1;
    englog(e, "pair-verify M2: status %d, %zu bytes", resp.status, resp.body_len);
    int m3n = cp_pair_verify_m3(&e->pair, resp.body, resp.body_len, m3, sizeof m3);
    cp_rtsp_free_resp(&resp);
    if (m3n < 0) { englog(e, "pair-verify M3 build failed: %d", m3n); return -1; }
    if (cp_rtsp_request(e->ctrl, "POST", "/pair-verify", "application/octet-stream", pv_hdr, m3, m3n, &resp) != 0) return -1;
    int ok = cp_pair_verify_m4(&e->pair, resp.body, resp.body_len);
    cp_rtsp_free_resp(&resp);
    if (ok != 0) { englog(e, "pair-verify M4 failed: %d", ok); return -1; }
    uint8_t w[32], r[32];
    cp_pair_channel_keys(&e->pair, "Control-Salt", w, r);
    cp_rtsp_arm(e->ctrl, w, r);                 // we send with Control-Write, receive with Control-Read
    englog(e, "pair-verify ok; control armed");
    return 0;
}

static void do_auth_setup(cp_engine *e) {
    // MFi-SAP: we offer an X25519 public key; the car signs. On the desk the reply is not checked.
    uint8_t scalar[32], body[33];
    cp_random(scalar, 32);
    body[0] = 0x01;
    cp_x25519_base(body + 1, scalar);
    cp_rtsp_resp resp;
    if (ctrl_req(e, "POST", "/auth-setup", "application/octet-stream", NULL, body, sizeof body, &resp) == 0) {
        englog(e, "auth-setup -> %d (%zu bytes)", resp.status, resp.body_len);
        cp_rtsp_free_resp(&resp);
    }
}

static int open_timing_socket(cp_engine *e) {
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) return -1;
    struct sockaddr_in a; memset(&a, 0, sizeof a); a.sin_family = AF_INET; a.sin_addr.s_addr = htonl(INADDR_ANY);
    if (bind(fd, (struct sockaddr *)&a, sizeof a) != 0) { close(fd); return -1; }
    socklen_t l = sizeof a; getsockname(fd, (struct sockaddr *)&a, &l);
    e->timing_local_port = ntohs(a.sin_port);
    e->timing_fd = fd;
    return 0;
}

// One line per dict: its number/string fields ("k=v"), nested dicts/arrays of dicts one level down. For the
// car's display entry, so a car log shows exactly what it reports (size, view areas, safe areas...).
static void log_display_dict(cp_engine *e, const char *what, const cp_val *d) {
    if (!d || d->type != CP_V_DICT) return;
    char line[480]; size_t o = 0;
    for (size_t i = 0; i < d->u.dict.n && o < sizeof line - 64; i++) {
        const cp_val *v = d->u.dict.vals[i]; const char *k = d->u.dict.keys[i];
        if (v->type == CP_V_INT) o += snprintf(line + o, sizeof line - o, " %s=%lld", k, (long long)v->u.i);
        else if (v->type == CP_V_REAL) o += snprintf(line + o, sizeof line - o, " %s=%.1f", k, v->u.r);
        else if (v->type == CP_V_BOOL) o += snprintf(line + o, sizeof line - o, " %s=%d", k, v->u.b);
        else if (v->type == CP_V_STR && strcmp(k, "uuid") != 0) o += snprintf(line + o, sizeof line - o, " %s='%.40s'", k, v->u.s.p);
        else if (v->type == CP_V_ARRAY) o += snprintf(line + o, sizeof line - o, " %s=[%zu]", k, v->u.arr.n);
        else if (v->type == CP_V_DICT) o += snprintf(line + o, sizeof line - o, " %s={..}", k);
    }
    englog(e, "car %s:%s", what, line);
    for (size_t i = 0; i < d->u.dict.n; i++) {
        const cp_val *v = d->u.dict.vals[i]; char sub[64];
        if (v->type == CP_V_DICT) { snprintf(sub, sizeof sub, "%s.%s", what, d->u.dict.keys[i]); log_display_dict(e, sub, v); }
        else if (v->type == CP_V_ARRAY)
            for (size_t j = 0; j < v->u.arr.n && j < 6; j++) {
                snprintf(sub, sizeof sub, "%s.%s[%zu]", what, d->u.dict.keys[i], j);
                log_display_dict(e, sub, v->u.arr.items[j]);
            }
    }
}

static int do_session_setup(cp_engine *e) {
    cp_val *b = cp_dict();
    cp_dict_set(b, "deviceID", cp_str(""));
    cp_val *feat = cp_array();
    const char *fs[] = { "uiContext", "viewAreas", "altScreen", "cornerMasks", "enhancedSiri", "focusTransfer" };
    for (int i = 0; i < 6; i++) cp_array_add(feat, cp_str(fs[i]));
    cp_dict_set(b, "features", feat);
    cp_dict_set(b, "keepAliveLowPower", cp_int(1));        // the box sends these two as integers, not booleans
    cp_dict_set(b, "macAddress", cp_str(""));
    cp_dict_set(b, "model", cp_str(e->cfg.model ? e->cfg.model : "iPhone9,4"));
    cp_dict_set(b, "name", cp_str(""));
    cp_dict_set(b, "osBuildVersion", cp_str(e->cfg.os_build ? e->cfg.os_build : "19H380"));
    cp_dict_set(b, "sourceVersion", cp_str(e->cfg.source_version ? e->cfg.source_version : "620.8.2"));
    cp_dict_set(b, "statsCollectionEnabled", cp_int(1));
    cp_dict_set(b, "timingPort", cp_int(e->timing_local_port));
    cp_dict_set(b, "updateSessionRequest", cp_int(0));
    char uuid[40];
    uint8_t rb[16]; cp_random(rb, 16);
    rb[6] = (uint8_t)((rb[6] & 0x0F) | 0x40);   // RFC 4122 version 4, like the box's sessionUUID
    rb[8] = (uint8_t)((rb[8] & 0x3F) | 0x80);   // variant 10
    snprintf(uuid, sizeof uuid, "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x",
             rb[0],rb[1],rb[2],rb[3],rb[4],rb[5],rb[6],rb[7],rb[8],rb[9],rb[10],rb[11],rb[12],rb[13],rb[14],rb[15]);
    cp_dict_set(b, "sessionUUID", cp_str(uuid));
    size_t bn; uint8_t *body = cp_plist_write(b, &bn); cp_free(b);

    uint64_t sid; cp_random((uint8_t *)&sid, 8);
    snprintf(e->session_uri, sizeof e->session_uri, "rtsp://%s/%llu", e->car_host, (unsigned long long)sid);

    cp_rtsp_resp resp;
    int rc = ctrl_req(e, "SETUP", e->session_uri, "application/x-apple-binary-plist", e->dev_hdr, body, bn, &resp);
    free(body);
    if (rc != 0) return -1;
    cp_val *r = cp_plist_read(resp.body, resp.body_len);
    cp_rtsp_free_resp(&resp);
    if (!r) return -1;
    e->event_port          = (int)cp_int_get(r, "eventPort", 0);
    e->timing_port_remote  = (int)cp_int_get(r, "timingPort", 0);
    e->keepalive_port_remote = (int)cp_int_get(r, "keepAlivePort", 0);
    cp_free(r);
    englog(e, "SETUP: eventPort %d timingPort %d keepAlivePort %d",
           e->event_port, e->timing_port_remote, e->keepalive_port_remote);
    return e->event_port > 0 ? 0 : -1;
}

static int connect_event(cp_engine *e) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    struct sockaddr_in a; memset(&a, 0, sizeof a);
    a.sin_family = AF_INET; a.sin_port = htons((uint16_t)e->event_port);
    inet_pton(AF_INET, e->car_host, &a.sin_addr);
    if (connect(fd, (struct sockaddr *)&a, sizeof a) != 0) { close(fd); return -1; }
    e->event_fd = fd;
    // On the event channel the car sends with Events-Write and we reply with Events-Read (the mirror of
    // control). cp_pair_channel_keys(Events-Salt) returns (write, read).
    uint8_t ev_write[32], ev_read[32];
    cp_pair_channel_keys(&e->pair, "Events-Salt", ev_write, ev_read);
    memcpy(e->ev_rx, ev_write, 32);   // decrypt the car's frames
    memcpy(e->ev_tx, ev_read, 32);    // encrypt our replies
    e->ev_tx_ctr = e->ev_rx_ctr = 0;
    return 0;
}

static int do_get_info(cp_engine *e) {
    cp_val *req = cp_dict();
    cp_val *urls = cp_array();
    const char *u[] = { "maps:", "mobilephone:", "nowplaying:", "messages:" };
    for (int i = 0; i < 4; i++) cp_array_add(urls, cp_str(u[i]));
    cp_dict_set(req, "uiContextURLs", urls);
    size_t rn; uint8_t *rb = cp_plist_write(req, &rn); cp_free(req);
    cp_rtsp_resp resp;
    int rc = ctrl_req(e, "GET", "/info", "application/x-apple-binary-plist",
                      "X-Apple-ProtocolVersion: 1\r\n", rb, rn, &resp);
    free(rb);
    if (rc != 0) return -1;
    cp_val *info = cp_plist_read(resp.body, resp.body_len);
    cp_rtsp_free_resp(&resp);
    if (!info) return -1;
    cp_val *disp = cp_dict_get(info, "displays");
    if (disp && disp->type == CP_V_ARRAY && disp->u.arr.n) {
        cp_val *d0 = disp->u.arr.items[0];
        int w = (int)cp_int_get(d0, "widthPixels", 0), h = (int)cp_int_get(d0, "heightPixels", 0);
        const char *uuid = cp_str_get(d0, "uuid", "");
        log_display_dict(e, "display", d0);
        cp_screen_set_display(&e->screen, w, h, uuid);
        if (e->cb.on_display) e->cb.on_display(e->cb.ctx, w, h, uuid);
        englog(e, "car display %dx%d uuid %s", w, h, uuid);
    }
    // Hand the car's HID devices (touch screen, knob, buttons) to the integration layer so it can decode
    // the reports that later arrive as hidSendReport.
    cp_val *hids = cp_dict_get(info, "hidDevices");
    if (hids && hids->type == CP_V_ARRAY && e->cb.on_command) {
        for (size_t i = 0; i < hids->u.arr.n; i++) {
            cp_val *hd = hids->u.arr.items[i];
            cp_val *desc = cp_dict_get(hd, "hidDescriptor");
            if (desc && desc->type == CP_V_DATA) {
                // str = "uuid\nname\ndisplayUUID" (name and display are for logs and display matching).
                char id[256];
                snprintf(id, sizeof id, "%s\n%s\n%s", cp_str_get(hd, "uuid", ""), cp_str_get(hd, "name", ""),
                         cp_str_get(hd, "displayUUID", ""));
                e->cb.on_command(e->cb.ctx, CP_CMD_HID_DEVICE, 0, id, desc->u.d.p, desc->u.d.n);
            }
        }
        englog(e, "car HID devices: %zu", hids->u.arr.n);
    }
    cp_free(info);
    return 0;
}

// ---- channel threads -----------------------------------------------------------------------------

static void put_be64(uint8_t *p, uint64_t v) { for (int i = 0; i < 8; i++) p[i] = (uint8_t)(v >> (8 * (7 - i))); }
static uint64_t get_be64(const uint8_t *p) { uint64_t v = 0; for (int i = 0; i < 8; i++) v = (v << 8) | p[i]; return v; }

// One timing packet as the box sends it (box-ref timing.bin): 80 D3 00 07, then origin = the peer's last
// transmit time, receive = when we got that packet, transmit = now — all on the session clock in NTP form.
static uint64_t timing_send(cp_engine *e, const struct sockaddr_in *to, uint64_t origin, uint64_t recv_at) {
    uint8_t pkt[32] = { 0x80, 0xD3, 0x00, 0x07 };
    put_be64(pkt + 8, origin);
    put_be64(pkt + 16, recv_at);
    uint64_t xmit = cp_clock_ntp();
    put_be64(pkt + 24, xmit);
    sendto(e->timing_fd, pkt, sizeof pkt, 0, (const struct sockaddr *)to, sizeof *to);
    return xmit;
}

// Timing channel. An Apple receiver negotiates timing while it sets up the first stream: it exchanges
// packets with the source's timingPort and does not answer that stream SETUP until the replies echo its
// timestamps. Our old loop sent origin = receive = 0 on a Unix-seconds clock, so the car could never
// lock on our clock and sat on the screen SETUP. Now: answer every car packet at once (to the address it
// came from) with its transmit time as origin, and probe the car ourselves — a fast burst like the box's,
// then once a second.
static void *timing_loop(void *arg) {
    cp_engine *e = (cp_engine *)arg;
    struct sockaddr_in car; memset(&car, 0, sizeof car);
    car.sin_family = AF_INET; car.sin_port = htons((uint16_t)e->timing_port_remote);
    inet_pton(AF_INET, e->car_host, &car.sin_addr);
    struct timeval tv = { 0, 20000 };
    setsockopt(e->timing_fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);

    uint64_t peer_xmit = 0, rx_at = cp_clock_ntp();   // box's first probe: origin 0, receive = clock start
    uint64_t last_xmit = 0, next_probe = 0;           // 0 = probe now
    int car_requests = 0;
    const uint64_t ONE_SEC = 1ULL << 32;
    while (e->running) {
        uint64_t now = cp_clock_now();
        if (now >= next_probe) {
            last_xmit = timing_send(e, &car, peer_xmit, rx_at);
            next_probe = now + ONE_SEC;               // retry in 1 s if the car does not answer
        }
        uint8_t rep[64]; struct sockaddr_in src; socklen_t sl = sizeof src;
        ssize_t n = recvfrom(e->timing_fd, rep, sizeof rep, 0, (struct sockaddr *)&src, &sl);
        if (n < 32 || rep[0] != 0x80 || (rep[1] != 0xD2 && rep[1] != 0xD3)) continue;
        uint64_t t_rx = cp_clock_ntp();
        uint64_t their_origin = get_be64(rep + 8), their_xmit = get_be64(rep + 24);
        peer_xmit = their_xmit; rx_at = t_rx;
        if (last_xmit && their_origin == last_xmit) {
            // The car answered our probe.
            if (e->timing_steps == 0) englog(e, "timing: first reply to our probe, clock syncing");
            e->timing_steps++;
            next_probe = e->timing_steps < 8 ? cp_clock_now() : cp_clock_now() + ONE_SEC;   // box-style burst
        } else {
            // The car is probing us (receiver-side negotiation): answer straight away to where it came from.
            timing_send(e, &src, their_xmit, t_rx);
            if (car_requests++ == 0) englog(e, "timing: car is negotiating our clock, answering its requests");
        }
    }
    return NULL;
}
static void *keepalive_loop(void *arg) {
    cp_engine *e = (cp_engine *)arg;
    if (e->keepalive_port_remote <= 0) return NULL;
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) return NULL;
    struct sockaddr_in car; memset(&car, 0, sizeof car);
    car.sin_family = AF_INET; car.sin_port = htons((uint16_t)e->keepalive_port_remote);
    inet_pton(AF_INET, e->car_host, &car.sin_addr);
    // The box sends the same 4 bytes every time (00 04 eb 91 in box-ref): a fixed per-session value, not a
    // counter. Pick one at random for this session and repeat it.
    uint8_t k[2]; cp_random(k, 2);
    uint8_t pkt[4] = { 0x00, 0x04, k[0], k[1] };
    while (e->running) {
        sendto(fd, pkt, sizeof pkt, 0, (struct sockaddr *)&car, sizeof car);
        sleep(1);
    }
    close(fd);
    return NULL;
}

static void event_reply_200(cp_engine *e, int cseq);
static void event_handle_request(cp_engine *e, const char *head, const uint8_t *body, size_t blen, int on_event);

static void *event_loop(void *arg) {
    cp_engine *e = (cp_engine *)arg;
    struct timeval tv = { 1, 0 };
    setsockopt(e->event_fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    uint8_t raw[16384]; size_t raw_n = 0;
    uint8_t plain[65536]; size_t plain_n = 0;
    while (e->running) {
        uint8_t tmp[8192];
        ssize_t got = recv(e->event_fd, tmp, sizeof tmp, 0);
        if (got == 0) break;
        if (got < 0) continue;      // timeout; keep looping so we can stop
        if (raw_n + got > sizeof raw) { raw_n = 0; continue; }
        memcpy(raw + raw_n, tmp, got); raw_n += got;
        // open as many frames as present
        size_t off = 0;
        for (;;) {
            uint8_t out[CP_FRAME_MAX]; size_t pl, consumed;
            int fr = cp_frame_open(e->ev_rx, &e->ev_rx_ctr, raw + off, raw_n - off, out, sizeof out, &pl, &consumed);
            if (fr == 0) break;
            if (fr < 0) { raw_n = 0; off = 0; break; }
            if (plain_n + pl <= sizeof plain) { memcpy(plain + plain_n, out, pl); plain_n += pl; }
            off += consumed;
        }
        if (off) { memmove(raw, raw + off, raw_n - off); raw_n -= off; }
        // parse complete HTTP messages out of plain
        for (;;) {
            uint8_t *he = NULL;
            for (size_t i = 0; i + 4 <= plain_n; i++) if (memcmp(plain + i, "\r\n\r\n", 4) == 0) { he = plain + i + 4; break; }
            if (!he) break;
            size_t head_len = (size_t)(he - plain);
            char head[2048]; size_t hl = head_len < sizeof head - 1 ? head_len : sizeof head - 1;
            memcpy(head, plain, hl); head[hl] = 0;
            long clen = 0; const char *cl = strcasestr(head, "content-length:");
            if (cl) clen = atol(cl + 15);
            if (plain_n < head_len + (size_t)clen) break;
            event_handle_request(e, head, plain + head_len, (size_t)clen, 1);
            size_t total = head_len + (size_t)clen;
            memmove(plain, plain + total, plain_n - total); plain_n -= total;
        }
    }
    return NULL;
}

static void event_send(cp_engine *e, const uint8_t *data, size_t n) {
    pthread_mutex_lock(&e->ev_tx_mx);
    cp_frame_buf fb = {0};
    if (cp_frame_seal(&fb, e->ev_tx, &e->ev_tx_ctr, data, n) == 0) {
        size_t off = 0; while (off < fb.n) { ssize_t w = send(e->event_fd, fb.p + off, fb.n - off, MSG_NOSIGNAL); if (w <= 0) break; off += w; }
    }
    cp_frame_buf_free(&fb);
    pthread_mutex_unlock(&e->ev_tx_mx);
}

static void event_reply_200(cp_engine *e, int cseq) {
    char r[192];
    // Same header set and order as the box: Content-Length, Date, CSeq.
    char date[64]; time_t now = time(NULL); struct tm g; gmtime_r(&now, &g);
    strftime(date, sizeof date, "%a, %d %b %Y %H:%M:%S GMT", &g);
    int n = snprintf(r, sizeof r, "RTSP/1.0 200 OK\r\nContent-Length: 0\r\nDate: %s\r\nCSeq: %d\r\n\r\n", date, cseq);
    event_send(e, (const uint8_t *)r, n);
}

static void event_handle_request(cp_engine *e, const char *head, const uint8_t *body, size_t blen, int on_event) {
    const char *cl = strcasestr(head, "cseq:");
    int cseq = cl ? atoi(cl + 5) : 0;
    // Acknowledge the car's request immediately, before acting on it. Acting can mean a control-link
    // request (the iAP2 detect echo); if we answered only afterwards, a slow control reply would leave the
    // car's own event request hanging too. The box's AirPlay core replies first and dispatches after.
    if (on_event) event_reply_200(e, cseq);   // control-channel requests are answered by cp_rtsp itself
    // The car's commands are POST /command bplists; dispatch the ones the engine surfaces.
    cp_val *obj = (blen && memcmp(body, "bplist00", 8) == 0) ? cp_plist_read(body, blen) : NULL;
    if (!obj && blen) {   // never drop a car command silently: log what we could not read
        char hx[2 * 96 + 1]; size_t k = blen < 96 ? blen : 96;
        for (size_t i = 0; i < k; i++) snprintf(hx + 2 * i, 3, "%02x", body[i]);
        englog(e, "car command we could not parse (%zu B): %.40s | %s", blen, head, hx);
    }
    if (obj) {
        const char *type = cp_str_get(obj, "type", "");
        cp_val *params = cp_dict_get(obj, "params");
        if (strcmp(type, "iAPSendMessage") == 0 && params) {
            cp_val *d = cp_dict_get(params, "data");
            if (d && d->type == CP_V_DATA) {
                // Auto-echo the car's iAP2 detect (FF 55 02 00 EE 10) on the control link so the session
                // survives past ten seconds even before Kotlin's Iap2LinkEngine takes over. Harmless if
                // Kotlin also echoes. The full link (identification, now-playing) still goes via on_command.
                if (d->u.d.n >= 6 && d->u.d.p[0] == 0xFF && d->u.d.p[1] == 0x55 &&
                    d->u.d.p[2] == 0x02 && d->u.d.p[3] == 0x00 && d->u.d.p[4] == 0xEE && d->u.d.p[5] == 0x10)
                    cp_engine_send_iap(e, d->u.d.p, d->u.d.n);
                // Surfaced via the callback only. (They used to be queued for cp_engine_take_iap too, which
                // nothing calls: the queue grew for the whole session.)
                if (e->cb.on_command) e->cb.on_command(e->cb.ctx, CP_CMD_IAP_MESSAGE, 0, NULL, d->u.d.p, d->u.d.n);
            }
        } else if (strcmp(type, "requestSiri") == 0 && params) {
            if (e->cb.on_command) e->cb.on_command(e->cb.ctx, CP_CMD_REQUEST_SIRI, cp_int_get(params, "siriAction", 0), NULL, NULL, 0);
        } else if (strcmp(type, "hidSendReport") == 0 && e->cb.on_command) {
            // Apple's accessory code (SendHIDReport) sends this FLAT: {type, uuid, hidReport} on one dict, no
            // params. We read only params.hidReport, so every touch / knob / wheel report arrived empty and was
            // dropped (car test 2026-10-17 22:30: only requestUI/requestSiri buttons worked). Accept both, like
            // the old engine's cpbridge did.
            cp_val *src = (params && cp_dict_get(params, "hidReport")) ? params : obj;
            cp_val *rep = cp_dict_get(src, "hidReport");
            const uint8_t *rp = (rep && rep->type == CP_V_DATA) ? rep->u.d.p : NULL;
            size_t rn = rp ? rep->u.d.n : 0;
            static int logged = 0;
            if (logged < 5 || !rp) {
                logged++;
                englog(e, "hidSendReport %s uuid=%s %zu B%s", src == obj ? "(flat)" : "(params)",
                       cp_str_get(src, "uuid", "?"), rn, rp ? "" : " — NO hidReport");
            }
            if (rp) e->cb.on_command(e->cb.ctx, CP_CMD_HID_REPORT, 0, cp_str_get(src, "uuid", ""), rp, rn);
        } else if (strcmp(type, "changeModes") == 0 && params) {
            // The car asks the phone to take/release a resource. Apply it and, only if the ownership
            // actually changed, re-assert the full modes on the control link (as the box does).
            int old_s = e->mode_screen_ent, old_a = e->mode_audio_ent;
            cp_val *res = cp_dict_get(params, "resources");
            if (res && res->type == CP_V_ARRAY) {
                for (size_t i = 0; i < res->u.arr.n; i++) {
                    cp_val *r = res->u.arr.items[i];
                    int rid = (int)cp_int_get(r, "resourceID", 0);
                    int tt = (int)cp_int_get(r, "transferType", 0);     // 1 take, 2 untake, 3 borrow, 4 unborrow
                    // The transfer is the car's own (it asks; the phone arbitrates and answers with modesChanged):
                    // switching to the radio sends {resourceID 2, transferType 1 take, reasonStr "user"} (car log
                    // 2026-10-29 20:03). So take/borrow = the car has it, untake/unborrow = it gives it back.
                    int ent = (tt == 1 || tt == 3) ? 2 : 1;
                    englog(e, "changeModes from car: resource %d transferType %d priority %d", rid, tt,
                           (int)cp_int_get(r, "transferPriority", -1));
                    if (rid == 1) e->mode_screen_ent = ent;
                    else if (rid == 2) e->mode_audio_ent = ent;
                }
            }
            if (e->mode_screen_ent != old_s || e->mode_audio_ent != old_a)
                englog(e, "changeModes from car -> screen=%d audio=%d", e->mode_screen_ent, e->mode_audio_ent);
            // Tell the app who has main audio now (arg 2 = the car), so it can ask for it back when the
            // phone plays again, as an iPhone does.
            if (e->mode_audio_ent != old_a && e->cb.on_command)
                e->cb.on_command(e->cb.ctx, CP_CMD_CHANGE_MODES, e->mode_audio_ent, "audio", NULL, 0);
            {   // Raw, every time: which side a transferType means isn't settled (radio switch, 2026-10-29).
                char hx[2 * 256 + 1]; size_t k = blen < 256 ? blen : 256;
                for (size_t i = 0; i < k; i++) snprintf(hx + 2 * i, 3, "%02x", body[i]);
                englog(e, "changeModes raw (%zu B) %s", blen, hx);
            }
            // We acked with 200 on the event channel (above). We do NOT send a modesChanged back on the
            // control link from this thread: that would block the event reader on the control mutex and
            // re-create the very stall this reader is here to avoid. (The 200 ack is what the car needs.)
        } else if (strcmp(type, "requestUI") == 0) {
            // The car asks the phone to show its UI (a car key: Media, Phone, Nav, the CarPlay key...), with
            // an optional app URL (e.g. "mobilephone:"). An iPhone takes the screen and opens that app; the
            // integration layer does both (cp_engine_take_screen + Android Auto key). Not done on this thread.
            // arg = the screen's owner as we know it (2 = the car): a car that left CarPlay for its own menu
            // (BMW G31 user report 2026-10-29) waits for the phone to take the screen back.
            const char *url = params ? cp_str_get(params, "url", "") : "";
            englog(e, "car requestUI url='%s' (screen owner %d)", url, e->mode_screen_ent);
            if (e->cb.on_command) e->cb.on_command(e->cb.ctx, CP_CMD_REQUEST_UI, e->mode_screen_ent, url, NULL, 0);
        } else {
            // Unknown car command: log the raw bplist so a car test shows exactly what was sent.
            char hx[2 * 192 + 1]; size_t k = blen < 192 ? blen : 192;
            for (size_t i = 0; i < k; i++) snprintf(hx + 2 * i, 3, "%02x", body[i]);
            englog(e, "event command '%s' (%zu B) %s", type, blen, hx);
        }
        cp_free(obj);
    }
}

static void rtsp_log(void *ctx, const char *line) { englog((cp_engine *)ctx, "%s", line); }

static int do_record(cp_engine *e) {
    cp_rtsp_resp resp;
    if (ctrl_req(e, "RECORD", "*", NULL, NULL, NULL, 0, &resp) != 0) return -1;
    int st = resp.status;
    cp_rtsp_free_resp(&resp);
    return st == 200 ? 0 : -1;
}

// The car sending a request on the CONTROL connection (rather than on the event channel): dispatch it
// like an event command so nothing it sends is lost. cp_rtsp has already answered 200 on control.
// Runs on its own thread: the RTSP reader that received it must keep reading — the handler can send control
// requests itself (the iAP2 detect echo, the voice button's mic SETUP), whose replies only the reader delivers.
struct ctrl_req_job { cp_engine *e; size_t n; char head[256]; uint8_t body[]; };
static void *control_request_thread(void *arg) {
    struct ctrl_req_job *j = (struct ctrl_req_job *)arg;
    if (!__atomic_load_n(&j->e->stopping, __ATOMIC_SEQ_CST)) event_handle_request(j->e, j->head, j->body, j->n, 0);
    free(j);
    return NULL;
}
static void on_control_request(void *ctx, const char *head, const uint8_t *body, size_t n) {
    cp_engine *e = (cp_engine *)ctx;
    englog(e, "car request on control: %.40s", head);
    struct ctrl_req_job *j = (struct ctrl_req_job *)malloc(sizeof *j + n);
    if (!j) return;
    j->e = e; j->n = n; snprintf(j->head, sizeof j->head, "%s", head); if (n) memcpy(j->body, body, n);
    pthread_t t;
    if (pthread_create(&t, NULL, control_request_thread, j) != 0) { free(j); return; }
    pthread_detach(t);
}

// The box's heartbeat: an empty POST /feedback every 2 s from right after the screen SETUP for the whole
// session (box-ref capture). We never sent it; a receiver can use it to tell an active, presenting source.
// The control connection died while we were not stopping: the car is gone (ignition off, its Wi-Fi out of
// range, or it closed the session). Report it once so the app ends the session, instead of streaming into
// a dead link (car test 2026-10-18: ~75 s of heartbeats "on dead connection" after the car's Wi-Fi left).
static void session_lost(cp_engine *e) {
    if (__atomic_load_n(&e->stopping, __ATOMIC_SEQ_CST) || __atomic_exchange_n(&e->ended, 1, __ATOMIC_SEQ_CST)) return;
    englog(e, "control connection to the car lost — session ended");
    if (e->cb.on_session_ended) e->cb.on_session_ended(e->cb.ctx);
}

// Also the session monitor: polls the control link every 100 ms and reports the session end when it dies.
static void *feedback_loop(void *arg) {
    cp_engine *e = (cp_engine *)arg;
    int n = 0;
    while (e->running) {
        for (int i = 0; i < 20 && e->running; i++) {
            usleep(100000);
            if (cp_rtsp_dead(e->ctrl)) { session_lost(e); return NULL; }
        }
        if (!e->running || !e->screen_up) continue;
        cp_rtsp_resp resp;
        int rc = ctrl_req(e, "POST", "/feedback", NULL, NULL, NULL, 0, &resp);
        if (rc == 0) cp_rtsp_free_resp(&resp);
        if (n++ == 0) englog(e, "feedback heartbeat started (POST /feedback every 2 s) -> %d", rc == 0 ? resp.status : rc);
    }
    return NULL;
}

int cp_engine_connect(cp_engine *e, const cp_peer *peer) {
    e->stopping = 0; e->ended = 0;
    strncpy(e->car_host, peer->host, sizeof e->car_host - 1);
    uint8_t seed[32]; cp_random(seed, 32);
    cp_pair_init(&e->pair, seed, e->cfg.device_id ? e->cfg.device_id : "");
    cp_screen_init(&e->screen, &e->pair);

    start_listener(e);   // up before pair-verify, when the car opens GET /ctrl-int/1/connect on it

    e->ctrl = cp_rtsp_connect(peer->host, peer->port);
    if (!e->ctrl) { englog(e, "connect %s:%u failed", peer->host, peer->port); return -1; }
    cp_rtsp_set_logger(e->ctrl, rtsp_log, e);

    if (do_pair_setup(e, seed) != 0) { englog(e, "pair-setup failed"); return -2; }
    if (do_pair_verify(e) != 0)   { englog(e, "pair-verify failed"); return -2; }
    do_auth_setup(e);
    if (open_timing_socket(e) != 0) { englog(e, "timing socket failed"); return -3; }
    if (do_session_setup(e) != 0) { englog(e, "session SETUP failed"); return -4; }
    if (connect_event(e) != 0)    { englog(e, "event connect failed"); return -5; }
    cp_rtsp_set_request_handler(e->ctrl, on_control_request, e);
    // Start the event reader NOW, before get-info/record/screen-SETUP. The car pushes commands on this
    // channel (e.g. setNightMode) right at screen-SETUP time and withholds the screen SETUP response
    // until the phone acks them; if nothing is reading the channel, the SETUP times out and the car
    // waits on us (black screen). The box starts its event reader before the screen SETUP too.
    e->running = 1;   // already 1 from start_listener, but be explicit
    pthread_create(&e->th_event, NULL, event_loop, e);

    if (do_get_info(e) != 0)      { englog(e, "get-info failed"); return -6; }
    if (do_record(e) != 0)        { englog(e, "RECORD failed"); return -7; }

    // Timing must be progressing for the car to drive video; start it before the screen SETUP.
    pthread_create(&e->th_timing, NULL, timing_loop, e);
    pthread_create(&e->th_keepalive, NULL, keepalive_loop, e);
    pthread_create(&e->th_feedback, NULL, feedback_loop, e);

    // Set up the screen stream now, right after RECORD + the modes handshake, exactly like the box
    // (box-ref: RECORD -> modesChanged -> disableBluetooth -> modesChanged -> screen SETUP at CSeq 12).
    // Over Wi-Fi the car's iAP2 is just the 6-byte detect, which the event reader auto-echoes; we do NOT
    // drive a re-identification (that is what made the real car withhold this SETUP). The full-duplex
    // control link keeps the detect echo flowing even while this SETUP is outstanding.
    e->iap_up = 1;
    cp_engine_start_screen(e);

    englog(e, "AirPlay session started");
    if (e->cb.on_session_started) e->cb.on_session_started(e->cb.ctx);
    return 0;
}

// ---- media / iap (screen implemented; others land in later stages) -------------------------------

int cp_engine_start_screen(cp_engine *e);   // defined below

int cp_engine_send_video(cp_engine *e, const uint8_t *annex_b, size_t n, int is_config) {
    if (__atomic_load_n(&e->ended, __ATOMIC_SEQ_CST)) return -1;   // the car is gone: nothing more to it
    // Cache the SPS/PPS config so cp_engine_start_screen can send the avcC the moment the stream opens.
    // The encoder emits config only once, up front — before iAP2 is up and the SETUP is allowed — so
    // without this the avcC would be lost and the car would get frames it cannot decode (black).
    if (is_config && n) {
        uint8_t *c = (uint8_t *)realloc(e->vcfg, n);
        if (c) { memcpy(c, annex_b, n); e->vcfg = c; e->vcfg_n = n; }
    }
    // The screen stream is opened by cp_engine_notify_iap_ready (after iAP2-over-Wi-Fi), not here. Until
    // then drop frames; the car would not grant the stream anyway.
    if (!e->screen_up) return -1;
    return cp_screen_send(&e->screen, annex_b, n, is_config);
}

// PCM in (44.1 kHz interleaved stereo); buffer to the encoder's frame size (1024 samples/ch), encode
// AAC-LC, and send each frame as one RTP datagram. `frames` is samples per channel.
static void *audio_start_thread(void *arg) {
    cp_engine *e = (cp_engine *)arg;
    int rc = start_audio(e);              // network + upcalls happen here, never under audio_mx
    pthread_mutex_lock(&e->audio_mx);
    if (rc != 0) e->audio_failed = 1;     // start_audio sets audio_up itself; publish it under the lock below
    e->audio_starting = 0;
    pthread_mutex_unlock(&e->audio_mx);
    return NULL;
}

// PCM arrives from more than one thread (the AA ticker and its audio callback both feed it). Without a lock
// each caller saw audio_up == 0 and sent its own audio SETUP — four in 80 ms on the car, the duplicates got
// 400, one re-initialised the stream under another thread, and the car dropped the session. Serialize all of
// it: one SETUP, one encoder, one PCM accumulator.
static int send_audio_locked(cp_engine *e, const int16_t *pcm, int frames) {
    if (!e->audio_up) {
        if (!e->iap_up || e->audio_failed || e->speech_active || e->car_audio || __atomic_load_n(&e->stopping, __ATOMIC_SEQ_CST))
            return -1;   // not yet / failed / voice session on / the car's own source / shutting down
        // Never run the SETUP on the feeding thread. PCM arrives via NativeHost posts; a post's upcalls
        // (our englog) are routed to the app thread that posted it, which has already moved on and won't
        // serve them — car test 2026-10-17 20:50: start_audio sent its modesChanged, then hung in an upcall
        // holding audio_mx; all audio stalled and the car dropped the session. An engine-owned thread's
        // upcalls get their own mirror thread, so the SETUP runs there; PCM is dropped until it is open.
        if (!e->audio_starting) {
            // The previous SETUP thread (after each voice session) has finished — audio_starting is 0 — but
            // was never joined: join it now instead of leaking one thread per Assistant use.
            if (e->th_audio_start) { pthread_join(e->th_audio_start, NULL); e->th_audio_start = 0; }
            e->audio_starting = 1;
            if (pthread_create(&e->th_audio_start, NULL, audio_start_thread, e) != 0) { e->audio_starting = 0; e->audio_failed = 1; }
        }
        return -1;
    }
    if (!e->aac_enc) return -2;                       // no codec (host stub)
    int fsz = cp_aac_enc_frame_size(e->aac_enc);      // samples per channel per frame
    int ch = 2;
    size_t incoming = (size_t)frames * ch;
    size_t cap = e->pcm_n + incoming;
    int16_t *buf = (int16_t *)realloc(e->pcm_acc, cap * sizeof(int16_t));
    if (!buf) return -1;
    e->pcm_acc = buf;
    memcpy(e->pcm_acc + e->pcm_n, pcm, incoming * sizeof(int16_t));
    e->pcm_n += incoming;

    size_t off = 0;
    while (e->pcm_n - off >= (size_t)fsz * ch) {
        uint8_t aac[2048];
        int n = cp_aac_enc_frame(e->aac_enc, e->pcm_acc + off, fsz, aac, sizeof aac);
        if (n > 0) cp_audio_send_frame(&e->audio, aac, (size_t)n, fsz);
        off += (size_t)fsz * ch;
    }
    if (off) { memmove(e->pcm_acc, e->pcm_acc + off, (e->pcm_n - off) * sizeof(int16_t)); e->pcm_n -= off; }
    return 0;
}
int cp_engine_send_audio(cp_engine *e, const int16_t *pcm, int frames) {
    if (__atomic_load_n(&e->ended, __ATOMIC_SEQ_CST)) return -1;   // the car is gone (or shutting down)
    pthread_mutex_lock(&e->audio_mx);
    int rc = send_audio_locked(e, pcm, frames);
    pthread_mutex_unlock(&e->audio_mx);
    return rc;
}
int cp_engine_start_mic(cp_engine *e) { return start_mic(e); }

// Pop one decrypted mic frame (AAC-ELD 24 kHz mono) into `dst` as raw bytes. Returns bytes written, 0 if
// none. (The engine leaves the ELD->PCM decode to the integration layer, like the box path; `dst` is a
// byte buffer, not PCM, despite the int16 type on the formal API.)
int cp_engine_read_car_mic(cp_engine *e, int16_t *dst, int max_frames) {
    pthread_mutex_lock(&e->mic_mx);
    struct iap_msg *m = e->mic_head;
    if (m) { e->mic_head = m->next; if (!e->mic_head) e->mic_tail = NULL; e->mic_queued--; }
    pthread_mutex_unlock(&e->mic_mx);
    if (!m) return 0;
    size_t cap = (size_t)max_frames * 2;   // bytes available in dst
    int rc = 0;
    if (m->n <= cap) { memcpy(dst, m->data, m->n); rc = (int)m->n; }
    free(m);
    return rc;
}

int cp_engine_car_mic_format(cp_engine *e, cp_audio_fmt *out) {
    (void)e;
    if (!out) return -1;
    out->format = 0x08000000; out->sample_rate = 24000; out->channels = 1; out->bits = 16;
    return 0;
}

// Pop the oldest queued iAP2 message into `dst`. Returns bytes written, 0 if none, -1 if it did not fit.
int cp_engine_take_iap(cp_engine *e, uint8_t *dst, size_t cap) {
    pthread_mutex_lock(&e->iap_mx);
    struct iap_msg *m = e->iap_head;
    if (m) { e->iap_head = m->next; if (!e->iap_head) e->iap_tail = NULL; }
    pthread_mutex_unlock(&e->iap_mx);
    if (!m) return 0;
    int rc = -1;
    if (m->n <= cap) { memcpy(dst, m->data, m->n); rc = (int)m->n; }
    free(m);
    return rc;
}

// Send iAP2 bytes to the car as POST /command {type:iAPSendMessage, params:{data}} on the control link.
int cp_engine_send_iap(cp_engine *e, const uint8_t *data, size_t n) {
    cp_val *root = cp_dict();
    cp_dict_set(root, "type", cp_str("iAPSendMessage"));
    cp_val *params = cp_dict();
    cp_dict_set(params, "data", cp_data(data, n));
    cp_dict_set(root, "params", params);
    return send_command(e, root);
}

// Build and send a modesChanged taking/untaking the screen and audio resources and the speech mode.
int cp_engine_set_modes(cp_engine *e, const cp_modes *m) {
    cp_val *root = cp_dict();
    cp_dict_set(root, "type", cp_str("modesChanged"));
    cp_val *params = cp_dict();
    cp_val *app = cp_array();
    cp_val *a1 = cp_dict();
    cp_dict_set(a1, "appStateID", cp_int(1)); cp_dict_set(a1, "entity", cp_int(0)); cp_dict_set(a1, "speechMode", cp_int(m->speech_mode));
    cp_array_add(app, a1);
    cp_dict_set(params, "appStates", app);
    cp_val *res = cp_array();
    if (m->screen) { cp_val *r = cp_dict(); int ent = m->screen == 1 ? 1 : 2;
        cp_dict_set(r, "entity", cp_int(ent)); cp_dict_set(r, "permanentEntity", cp_int(ent)); cp_dict_set(r, "resourceID", cp_int(1)); cp_array_add(res, r); }
    if (m->main_audio) { cp_val *r = cp_dict(); int ent = m->main_audio == 1 ? 1 : 2;
        cp_dict_set(r, "entity", cp_int(ent)); cp_dict_set(r, "permanentEntity", cp_int(ent)); cp_dict_set(r, "resourceID", cp_int(2)); cp_array_add(res, r); }
    cp_dict_set(params, "resources", res);
    cp_dict_set(root, "params", params);
    return send_command(e, root);
}

// Ask the car to open a URL (NULL = home).
int cp_engine_request_ui(cp_engine *e, const char *url) {
    cp_val *root = cp_dict();
    cp_dict_set(root, "type", cp_str("requestUI"));
    if (url) { cp_val *params = cp_dict(); cp_dict_set(params, "url", cp_str(url)); cp_dict_set(root, "params", params); }
    return send_command(e, root);
}

// Send a POST /command with a bplist body on the control connection.
static int send_command(cp_engine *e, cp_val *dict) {
    char type[48];   // copied: the dict (which owns the string) is freed before the log line below
    snprintf(type, sizeof type, "%s", cp_str_get(dict, "type", "?"));
    size_t n; uint8_t *body = cp_plist_write(dict, &n); cp_free(dict);
    cp_rtsp_resp resp;
    int rc = ctrl_req(e, "POST", "/command", "application/x-apple-binary-plist", NULL, body, n, &resp);
    free(body);
    englog(e, "command '%s' -> %s %d", type, rc == 0 ? "status" : "FAILED rc", rc == 0 ? resp.status : rc);
    if (rc == 0) cp_rtsp_free_resp(&resp);
    return rc;
}

// The HomeKit app-state array the car expects in every modesChanged (phone = controller / entity 1).
static cp_val *build_app_states(void) {
    cp_val *app = cp_array();
    cp_val *a1 = cp_dict(); cp_dict_set(a1, "appStateID", cp_int(1)); cp_dict_set(a1, "entity", cp_int(0)); cp_dict_set(a1, "speechMode", cp_int(-1)); cp_array_add(app, a1);
    cp_val *a2 = cp_dict(); cp_dict_set(a2, "appStateID", cp_int(2)); cp_dict_set(a2, "entity", cp_int(0)); cp_array_add(app, a2);
    cp_val *a3 = cp_dict(); cp_dict_set(a3, "appStateID", cp_int(3)); cp_dict_set(a3, "entity", cp_int(0)); cp_array_add(app, a3);
    return app;
}

// A full modesChanged assigning the screen (resourceID 1) and audio (resourceID 2) to an owner entity
// (1 = phone/controller, 2 = car). Matches the box's bytes exactly.
static void send_modes_full(cp_engine *e, int screen_ent, int audio_ent) {
    cp_val *root = cp_dict();
    cp_dict_set(root, "type", cp_str("modesChanged"));
    cp_val *params = cp_dict();
    cp_dict_set(params, "appStates", build_app_states());
    cp_val *res = cp_array();
    cp_val *r1 = cp_dict(); cp_dict_set(r1, "entity", cp_int(screen_ent)); cp_dict_set(r1, "permanentEntity", cp_int(screen_ent)); cp_dict_set(r1, "resourceID", cp_int(1)); cp_array_add(res, r1);
    cp_val *r2 = cp_dict(); cp_dict_set(r2, "entity", cp_int(audio_ent)); cp_dict_set(r2, "permanentEntity", cp_int(audio_ent)); cp_dict_set(r2, "resourceID", cp_int(2)); cp_array_add(res, r2);
    cp_dict_set(params, "resources", res);
    cp_dict_set(root, "params", params);
    send_command(e, root);
}

static void send_disable_bt(cp_engine *e) {
    cp_val *root = cp_dict();
    cp_dict_set(root, "type", cp_str("disableBluetooth"));
    cp_val *params = cp_dict(); cp_dict_set(params, "deviceID", cp_str(""));
    cp_dict_set(root, "params", params);
    send_command(e, root);
}

// Offer the screen (take resource 1 as the controller) via modesChanged.
// Screen SETUP + stream open, driven once the session is up and an encoder is producing frames.
int cp_engine_start_screen(cp_engine *e) {
    // May be called from both the iap-ready thread and the encoder thread; serialize and re-check.
    pthread_mutex_lock(&e->media_mx);
    if (e->screen_up) { pthread_mutex_unlock(&e->media_mx); return 0; }
    // The box's exact pre-screen handshake: acknowledge the car owns both resources, disable Bluetooth,
    // then take the screen as the controller. A stricter car ignores the screen SETUP without it.
    send_modes_full(e, 2, 2);
    send_disable_bt(e);
    send_modes_full(e, 1, 2);
    size_t bn; uint8_t *body = cp_screen_setup_body(&e->screen, &bn);
    cp_rtsp_resp resp;
    int rc = ctrl_req(e, "SETUP", e->session_uri, "application/x-apple-binary-plist", e->dev_hdr, body, bn, &resp);
    free(body);
    if (rc != 0) { englog(e, "screen SETUP failed"); pthread_mutex_unlock(&e->media_mx); return -1; }
    cp_val *r = cp_plist_read(resp.body, resp.body_len);
    cp_rtsp_free_resp(&resp);
    int data_port = 0;
    if (r) {
        cp_val *streams = cp_dict_get(r, "streams");
        if (streams && streams->type == CP_V_ARRAY && streams->u.arr.n)
            data_port = (int)cp_int_get(streams->u.arr.items[0], "dataPort", 0);
        cp_free(r);
    }
    if (data_port <= 0) { englog(e, "screen SETUP: no dataPort"); pthread_mutex_unlock(&e->media_mx); return -1; }
    if (cp_screen_open(&e->screen, e->car_host, data_port) != 0) { englog(e, "screen data connect failed"); pthread_mutex_unlock(&e->media_mx); return -1; }
    e->screen_up = 1;
    englog(e, "screen stream open, dataPort %d id %llu", data_port, (unsigned long long)e->screen.stream_id);
    // Send the avcC now from the cached SPS/PPS; the encoder emitted config once, before the stream opened.
    if (e->vcfg && e->vcfg_n) {
        if (cp_screen_send(&e->screen, e->vcfg, e->vcfg_n, 1) == 0) englog(e, "screen avcC sent from cached config");
        else englog(e, "screen avcC send from cache failed");
    }
    pthread_mutex_unlock(&e->media_mx);
    return 0;
}

// Called once Kotlin's Wi-Fi Iap2LinkEngine reports the iAP2-over-Wi-Fi link up (or by the desk driver,
// which has no iAP2 stack). Unblocks media and opens the screen stream; audio opens on the first PCM frame.
void cp_engine_notify_iap_ready(cp_engine *e) {
    if (!e || e->iap_up) return;
    e->iap_up = 1;
    englog(e, "iAP2-over-Wi-Fi established; starting media SETUP");
    cp_engine_start_screen(e);
}

// Take the main audio resource (entity 1, resourceID 2) before the audio SETUP.
// Start the media audio stream: take the audio resource, SETUP (AAC-LC 44.1k, type 102), open the socket.
// modesChanged as the box sends it around voice (box real-car log 2026-10-16 14:31): appState 1 (speech)
// owned by the phone with speechMode 1 while listening, back to entity 0 / speechMode -1 afterwards, and the
// screen + main audio resources kept by the phone throughout. Our old voice modesChanged sent appState 1 as
// entity 0 / speechMode 2 and an EMPTY resources list; the car answered the speech SETUP with 400.
static void send_modes_speech(cp_engine *e, int speech_ent, int speech_mode) {
    cp_val *root = cp_dict();
    cp_dict_set(root, "type", cp_str("modesChanged"));
    cp_val *params = cp_dict();
    cp_val *app = cp_array();
    cp_val *a1 = cp_dict(); cp_dict_set(a1, "appStateID", cp_int(1)); cp_dict_set(a1, "entity", cp_int(speech_ent)); cp_dict_set(a1, "speechMode", cp_int(speech_mode)); cp_array_add(app, a1);
    cp_val *a2 = cp_dict(); cp_dict_set(a2, "appStateID", cp_int(2)); cp_dict_set(a2, "entity", cp_int(0)); cp_array_add(app, a2);
    cp_val *a3 = cp_dict(); cp_dict_set(a3, "appStateID", cp_int(3)); cp_dict_set(a3, "entity", cp_int(0)); cp_array_add(app, a3);
    cp_dict_set(params, "appStates", app);
    cp_val *res = cp_array();
    cp_val *r1 = cp_dict(); cp_dict_set(r1, "entity", cp_int(1)); cp_dict_set(r1, "permanentEntity", cp_int(1)); cp_dict_set(r1, "resourceID", cp_int(1)); cp_array_add(res, r1);
    cp_val *r2 = cp_dict(); cp_dict_set(r2, "entity", cp_int(1)); cp_dict_set(r2, "permanentEntity", cp_int(1)); cp_dict_set(r2, "resourceID", cp_int(2)); cp_array_add(res, r2);
    cp_dict_set(params, "resources", res);
    cp_dict_set(root, "params", params);
    send_command(e, root);
}

// RTSP TEARDOWN of one stream, body as the box sends it: {streams:[{audioType, type, streamConnectionID}]}.
static int teardown_stream(cp_engine *e, const char *audio_type, int type, uint64_t id) {
    cp_val *root = cp_dict(); cp_val *streams = cp_array(); cp_val *st = cp_dict();
    cp_dict_set(st, "audioType", cp_str(audio_type));
    cp_dict_set(st, "type", cp_int(type));
    cp_dict_set(st, "streamConnectionID", cp_int((int64_t)id));
    cp_array_add(streams, st); cp_dict_set(root, "streams", streams);
    size_t bn; uint8_t *body = cp_plist_write(root, &bn); cp_free(root);
    cp_rtsp_resp resp;
    int rc = ctrl_req(e, "TEARDOWN", e->session_uri, "application/x-apple-binary-plist", e->dev_hdr, body, bn, &resp);
    free(body);
    int status = rc == 0 ? resp.status : rc;
    if (rc == 0) cp_rtsp_free_resp(&resp);
    englog(e, "TEARDOWN %s stream (type %d) -> %d", audio_type, type, status);
    return status == 200 ? 0 : -1;
}

// Tear the media stream down (voice session start). Feeders stop touching it first.
static void stop_media_audio(cp_engine *e) {
    pthread_mutex_lock(&e->audio_mx);
    int was_up = e->audio_up;
    e->audio_up = 0;
    pthread_mutex_unlock(&e->audio_mx);
    if (!was_up) return;
    teardown_stream(e, "media", 102, e->audio.stream_id);
    pthread_mutex_lock(&e->audio_mx);
    cp_audio_close(&e->audio);
    if (e->aac_enc) { cp_aac_enc_close(e->aac_enc); e->aac_enc = NULL; }
    e->pcm_n = 0;
    pthread_mutex_unlock(&e->audio_mx);
}

static int start_audio(cp_engine *e) {
    if (e->audio_up) return 0;
    send_modes_full(e, 1, 1);   // phone now owns screen + audio
    int fmt = 0x400000;   // AAC-LC 44.1k stereo (the BMW's media format)
    int latency = e->cfg.media_latency_ms > 0 ? e->cfg.media_latency_ms : 1000;
    cp_audio_init(&e->audio, &e->pair, 102, fmt, latency);
    size_t bn; uint8_t *body = cp_audio_setup_body(&e->audio, &bn);
    cp_rtsp_resp resp;
    int rc = ctrl_req(e, "SETUP", e->session_uri, "application/x-apple-binary-plist", e->dev_hdr, body, bn, &resp);
    free(body);
    if (rc != 0) { englog(e, "audio SETUP failed"); cp_audio_close(&e->audio); return -1; }
    cp_val *r = cp_plist_read(resp.body, resp.body_len);
    cp_rtsp_free_resp(&resp);
    int data_port = 0;
    if (r) {
        cp_val *streams = cp_dict_get(r, "streams");
        if (streams && streams->type == CP_V_ARRAY && streams->u.arr.n)
            data_port = (int)cp_int_get(streams->u.arr.items[0], "dataPort", 0);
        cp_free(r);
    }
    if (data_port <= 0) { englog(e, "audio SETUP: no dataPort"); cp_audio_close(&e->audio); return -1; }
    if (cp_audio_open(&e->audio, e->car_host, data_port, e->cfg.swap_sender_keys) != 0) {
        englog(e, "audio data connect failed"); cp_audio_close(&e->audio); return -1;
    }
    e->aac_enc = cp_aac_enc_open(2 /* AAC-LC */, 44100, 2);   // NULL on the host stub
    pthread_mutex_lock(&e->audio_mx);     // publish after the stream + encoder are fully set up
    int voice = e->speech_active;         // the voice button came while this SETUP ran: don't bring media back
    if (!voice) e->audio_up = 1;
    pthread_mutex_unlock(&e->audio_mx);
    if (voice) {
        englog(e, "audio stream set up during a voice session — tearing it down again");
        teardown_stream(e, "media", 102, e->audio.stream_id);
        cp_audio_close(&e->audio);
        if (e->aac_enc) { cp_aac_enc_close(e->aac_enc); e->aac_enc = NULL; }
        return -1;
    }
    englog(e, "audio stream open, dataPort %d id %llu, encoder %s",
           data_port, (unsigned long long)e->audio.stream_id, e->aac_enc ? "ready" : "none (host stub)");
    send_modes_full(e, 1, 1);   // box: one more modesChanged ("interactive") right after the media stream starts
    return 0;
}

// Desk validation: start audio and send `nframes` synthetic frames so the fake car exercises the RTP
// framing, key direction and tag. Real audio comes from cp_engine_send_audio once fdk-aac is wired.
int cp_engine_test_audio(cp_engine *e, int nframes) {
    if (start_audio(e) != 0) return -1;
    uint8_t payload[400];
    for (size_t i = 0; i < sizeof payload; i++) payload[i] = (uint8_t)(i * 37 + 11);
    for (int k = 0; k < nframes; k++) {
        payload[0] = (uint8_t)k;
        if (cp_audio_send_frame(&e->audio, payload, sizeof payload, 1024) != 0) return -1;
        usleep(22000);   // ~one AAC-LC frame of 1024 samples at 44.1 kHz
    }
    englog(e, "audio test: sent %d frames", nframes);
    return 0;
}

// ---- car microphone (speech stream, AAC-ELD 24 kHz mono) -----------------------------------------
// The car seals mic audio and sends it to the recvDataPort we advertise in the speech SETUP. We decrypt
// (receive key; Input by default, Output when swap_receiver_keys is set) and queue the AAC-ELD frames
// for cp_engine_read_car_mic. Decoding to PCM is done by the integration layer (as the box path does).
// This path cannot be desk-validated — the fake car has no microphone source — so it is car-gated.

static void *mic_loop(void *arg) {
    cp_engine *e = (cp_engine *)arg;
    struct timeval tv = { 1, 0 };
    setsockopt(e->mic_fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    while (e->running && e->mic_running) {
        uint8_t dg[2048];
        ssize_t n = recv(e->mic_fd, dg, sizeof dg, 0);
        if (n < 12 + 16 + 8) continue;
        // datagram = RTP header(12) || ciphertext || tag(16) || nonce(8); AAD = RTP[4..12].
        const uint8_t *nonce = dg + n - 8, *tag = dg + n - 24;
        size_t ct_len = (size_t)n - 12 - 16 - 8;
        uint8_t plain[2048];
        if (cp_aead64_open(plain, e->mic_key, nonce, dg + 4, 8, dg + 12, ct_len, tag) != 0) continue;
        struct iap_msg *m = (struct iap_msg *)malloc(sizeof *m + ct_len);
        if (!m) continue;
        m->next = NULL; m->n = ct_len; memcpy(m->data, plain, ct_len);
        pthread_mutex_lock(&e->mic_mx);
        if (e->mic_tail) e->mic_tail->next = m; else e->mic_head = m;
        e->mic_tail = m;
        if (++e->mic_queued > 50) {   // ~1 s nobody read: drop the oldest
            struct iap_msg *o = e->mic_head; e->mic_head = o->next; free(o); e->mic_queued--;
        }
        pthread_mutex_unlock(&e->mic_mx);
    }
    return NULL;
}

// Start the car microphone: take speech focus, bind a receive socket, SETUP the speech stream.
// Voice session, in the box's order (real-car log 2026-10-16 14:31:06..11): tear the media stream down,
// modesChanged with speech owned by the phone, then the speech SETUP. The old code kept media up, sent an
// empty-resources modesChanged, and ignored the car's 400 — the car then dropped the session every time.
static void mic_flush(cp_engine *e) {   // a new voice session must not hear the last one's leftovers
    pthread_mutex_lock(&e->mic_mx);
    for (struct iap_msg *m = e->mic_head; m; ) { struct iap_msg *n = m->next; free(m); m = n; }
    e->mic_head = e->mic_tail = NULL; e->mic_queued = 0;
    pthread_mutex_unlock(&e->mic_mx);
}

static int start_mic_locked(cp_engine *e);
static int start_mic(cp_engine *e) {
    if (__atomic_load_n(&e->stopping, __ATOMIC_SEQ_CST)) return -1;
    pthread_mutex_lock(&e->micctl_mx);
    int rc = start_mic_locked(e);
    pthread_mutex_unlock(&e->micctl_mx);
    return rc;
}
static int start_mic_locked(cp_engine *e) {
    if (e->mic_up) return 0;
    mic_flush(e);
    pthread_mutex_lock(&e->audio_mx);
    e->speech_active = 1;                    // feeders stop and won't set media up again until stop_mic
    // A media SETUP still waiting for the car's reply: wait for it (it sees speech_active and tears the stream
    // down again) — a speech SETUP while the car still has the media stream gets 400, and the BMW drops the
    // session (device_races.sh: the voice button 0.1 s into a held media SETUP).
    for (int i = 0; e->audio_starting && i < 500 && !__atomic_load_n(&e->stopping, __ATOMIC_SEQ_CST); i++) {
        pthread_mutex_unlock(&e->audio_mx);
        usleep(10000);
        pthread_mutex_lock(&e->audio_mx);
    }
    pthread_mutex_unlock(&e->audio_mx);
    stop_media_audio(e);
    send_modes_speech(e, 1, 1);

    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) goto fail;
    struct sockaddr_in a; memset(&a, 0, sizeof a); a.sin_family = AF_INET; a.sin_addr.s_addr = htonl(INADDR_ANY);
    if (bind(fd, (struct sockaddr *)&a, sizeof a) != 0) { close(fd); goto fail; }
    socklen_t l = sizeof a; getsockname(fd, (struct sockaddr *)&a, &l);
    int recv_port = ntohs(a.sin_port);

    e->mic_stream_id = 9209106407472805279ULL;   // the box's fixed speech streamConnectionID
    cp_val *root = cp_dict();
    cp_val *streams = cp_array();
    cp_val *st = cp_dict();
    cp_dict_set(st, "audioFormat", cp_int(0x08000000));   // AAC-ELD 24k mono
    cp_dict_set(st, "input", cp_bool(1));
    cp_dict_set(st, "audioType", cp_str("speechRecognition"));
    cp_dict_set(st, "supportsHighAccuracyTimestamps", cp_bool(1));
    cp_dict_set(st, "type", cp_int(100));
    cp_dict_set(st, "streamConnectionID", cp_int((int64_t)e->mic_stream_id));
    cp_dict_set(st, "dataPort", cp_int(recv_port));
    cp_dict_set(st, "audioLatencyMs", cp_int(0));
    cp_array_add(streams, st);
    cp_dict_set(root, "streams", streams);
    size_t bn; uint8_t *body = cp_plist_write(root, &bn); cp_free(root);
    cp_rtsp_resp resp;
    int rc = ctrl_req(e, "SETUP", e->session_uri, "application/x-apple-binary-plist", e->dev_hdr, body, bn, &resp);
    free(body);
    int status = rc == 0 ? resp.status : rc;
    if (rc == 0) cp_rtsp_free_resp(&resp);
    if (status != 200) { englog(e, "mic SETUP refused (%d)", status); close(fd); goto fail; }
    e->mic_fd = fd;

    // Car -> phone: the receive direction uses the input key (mirror of the output key the car expects
    // on what we send). Overridable with swap_receiver_keys.
    const char *info = e->cfg.swap_receiver_keys ? "DataStream-Output-Encryption-Key" : "DataStream-Input-Encryption-Key";
    char salt[48]; int sl = snprintf(salt, sizeof salt, "DataStream-Salt%llu", (unsigned long long)e->mic_stream_id);
    cp_hkdf_sha512(e->mic_key, 32, cp_pair_shared(&e->pair), 32, salt, (size_t)sl, info, (size_t)strlen(info));

    e->mic_up = 1;
    e->mic_running = 1;
    // (Not `running = 1` here: during a destroy that turned the stopped loops back on, and its joins hung.)
    pthread_create(&e->th_mic, NULL, mic_loop, e);
    englog(e, "car mic started, recvPort %d id %llu", recv_port, (unsigned long long)e->mic_stream_id);
    return 0;
fail:
    send_modes_speech(e, 0, -1);
    pthread_mutex_lock(&e->audio_mx);
    e->speech_active = 0; e->audio_failed = 0;   // let media come back on the next PCM block
    pthread_mutex_unlock(&e->audio_mx);
    return -1;
}

// End of the voice session (box: speech TEARDOWN, then media set up again).
// Ask the car for the main screen, as the box asks for a resource: POST /command changeModes
// {resources:[{transferPriority 2, takeConstraint 1, resourceID 1, transferType 1 (take), borrowConstraint 1}]}
// (box-ref capture: the same request for resourceID 2), then re-assert our modes.
// The phone arbitrates the screen and main audio: the car asks with changeModes, the phone announces the
// result with modesChanged. A phone changeModes is refused (422, car log 2026-10-29 20:19), so the phone
// claims a resource by announcing it, as at session start.
int cp_engine_take_screen(cp_engine *e) {
    if (!e || !e->ctrl) return -1;
    e->mode_screen_ent = 1;
    send_modes_full(e, 1, e->car_audio ? 2 : (e->audio_up ? 1 : 2));
    englog(e, "took the main screen (modesChanged screen -> phone)");
    return 0;
}

// The car took main audio for its own source: stop our media stream and confirm the car has it (the box's
// libAppStub does both on the car's take). Off the event thread (control-link round trips).
int cp_engine_release_audio(cp_engine *e) {
    if (!e || !e->ctrl || __atomic_load_n(&e->stopping, __ATOMIC_SEQ_CST)) return -1;
    pthread_mutex_lock(&e->audio_mx);
    e->car_audio = 1;
    pthread_mutex_unlock(&e->audio_mx);
    if (!e->speech_active) stop_media_audio(e);
    send_modes_full(e, e->mode_screen_ent, 2);
    englog(e, "released main audio to the car (media stream down, modesChanged audio -> car)");
    return 0;
}

// Claim main audio back (the driver chose CarPlay as the source, or played on the phone): the next PCM
// block sets the media stream up again, with its modesChanged (phone owns screen + audio), as at start.
int cp_engine_take_audio(cp_engine *e) {
    if (!e || !e->ctrl) return -1;
    pthread_mutex_lock(&e->audio_mx);
    int was = e->car_audio;
    e->car_audio = 0; e->audio_failed = 0;
    pthread_mutex_unlock(&e->audio_mx);
    e->mode_audio_ent = 1;
    englog(e, "claiming main audio (%s) — media stream restarts with the next audio", was ? "from the car" : "already ours");
    return 0;
}

int cp_engine_stop_mic(cp_engine *e) {
    if (!e || __atomic_load_n(&e->stopping, __ATOMIC_SEQ_CST)) return -1;
    pthread_mutex_lock(&e->micctl_mx);
    int was = e->mic_up;
    if (was) {
        e->mic_running = 0;
        if (e->th_mic) { pthread_join(e->th_mic, NULL); e->th_mic = 0; }
        if (e->mic_fd >= 0) { close(e->mic_fd); e->mic_fd = -1; }
        e->mic_up = 0;
    }
    pthread_mutex_unlock(&e->micctl_mx);
    mic_flush(e);
    if (was) {
        teardown_stream(e, "speechRecognition", 100, e->mic_stream_id);
        englog(e, "car mic stopped");
    }
    send_modes_speech(e, 0, -1);
    pthread_mutex_lock(&e->audio_mx);
    e->speech_active = 0; e->audio_failed = 0;   // media SETUP again on the next PCM block (audio_start_thread)
    pthread_mutex_unlock(&e->audio_mx);
    return 0;
}
