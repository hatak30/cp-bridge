// carplay_engine.h — the C API the app's JNI layer (cpbridge.cpp) calls instead of the Shark libraries.
//
// The phone is the CarPlay *source* (the "iPhone"); the car is the AirPlay receiver. This engine owns
// the Wi-Fi session: the RTSP control connection to car:7000, pair-setup / pair-verify / auth-setup,
// the event, timing and keep-alive channels, the screen and audio streams, and the iAP2 tunnel the car
// moves onto the session after RECORD. Bluetooth iAP2, Wi-Fi join, Bonjour and H.264 encoding stay in
// Kotlin. No CoreFoundation types cross this boundary; everything is plain C.
//
// See docs/ALTERNATIVE_ENGINE.md (plan), docs/CARPLAY_ENGINE_SPEC.md (session sequence) and
// docs/SCREEN_PACKET_FORMAT.md (screen/audio wire format).
#ifndef CARPLAY_ENGINE_H
#define CARPLAY_ENGINE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// The engine is built with -fvisibility=hidden (internal cp_* stay private); this public API is exported.
#pragma GCC visibility push(default)

typedef struct cp_engine cp_engine;

// ---- configuration -------------------------------------------------------------------------------

typedef struct {
    int   format;        // AirPlay audio format mask (e.g. 0x400000 AAC-LC 44.1k, 0x1000000 AAC-ELD 44.1k)
    int   sample_rate;   // Hz
    int   channels;      // 1 or 2
    int   bits;          // bits per sample (16)
} cp_audio_fmt;

// Settings that replace cpbridge's GOT hooks: values the BMW needs that differ from Apple's defaults.
typedef struct {
    const char *device_id;      // the id the car ties to the iAP2 session (phone BT MAC, "AA:BB:..")
    const char *name;           // Bonjour / SETUP name, e.g. "CarPlayPhone"
    const char *model;          // source model string, e.g. "iPhone9,4"
    const char *os_build;       // source osBuildVersion, e.g. "19H380"
    const char *source_version; // e.g. "620.8.2"
    uint16_t    listen_port;    // our _carplay-ctrl listener (49431)

    int alt_format;             // alt-stream audioFormat default (BMW: 0x1000000). 0 = library default.
    int media_latency_ms;       // media stream latency the car reported (BMW: 1000)
    int swap_sender_keys;       // DataStream key direction experiment for the send path (default 0)
    int swap_receiver_keys;     // same for the receive (car mic) path (default 0)
} cp_config;

// The car found by NsdManager / the Bonjour resolve in Kotlin.
typedef struct {
    const char *host;           // dotted IPv4 or resolved hostname, e.g. "172.16.224.1"
    uint16_t    port;           // 7000
    const char *txt_device_id;  // car's TXT deviceid, if known (else NULL)
} cp_peer;

// ---- callbacks: set before connect, so the engine never calls JNI itself --------------------------

typedef enum {
    CP_CMD_HID_REPORT = 1,      // car -> phone HID report  (data = {uuid, report bytes})
    CP_CMD_IAP_MESSAGE,         // car -> phone iAP2 bytes on the session
    CP_CMD_REQUEST_SIRI,        // voice button (arg0 = siriAction; 2 = button press)
    CP_CMD_REQUEST_UI,          // car asks to open a URL (str = url, NULL = home)
    CP_CMD_CHANGE_MODES,        // resource take/untake/borrow
    CP_CMD_SET_NIGHT_MODE,      // arg0 = night mode on/off
    CP_CMD_AUDIO_LATENCY,       // car reported an audio latency (arg0 = ms)
    CP_CMD_HID_DEVICE,          // a HID device the car declared (str = uuid, data = descriptor)
} cp_command;

typedef struct {
    void *ctx;
    void (*on_session_started)(void *ctx);
    void (*on_session_ended)(void *ctx);
    // A car -> phone command. `str` and `data`/`n` are valid only for the duration of the call.
    void (*on_command)(void *ctx, cp_command cmd, long arg0, const char *str, const uint8_t *data, size_t n);
    // The display the car offered: size and the uuid to copy into the screen SETUP.
    void (*on_display)(void *ctx, int width, int height, const char *uuid);
    void (*on_log)(void *ctx, const char *line);
} cp_callbacks;

// ---- lifecycle -----------------------------------------------------------------------------------

cp_engine *cp_engine_create(const cp_config *cfg, const cp_callbacks *cb);
// Make every engine call return soon and fail from now on, without freeing: call it, wait until no thread
// is inside the engine, then cp_engine_destroy (which calls it too).
void       cp_engine_shutdown(cp_engine *);
void       cp_engine_destroy(cp_engine *);

// Connect, pair, set up the session through RECORD. 0 = session started, negative = failed before RECORD.
int  cp_engine_connect(cp_engine *, const cp_peer *peer);

// ---- media ---------------------------------------------------------------------------------------

// Screen. is_config != 0: `annex_b` is "00000001 SPS 00000001 PPS". Otherwise one Annex-B access unit.
// The first config frame opens the screen stream automatically.
int  cp_engine_send_video(cp_engine *, const uint8_t *annex_b, size_t n, int is_config);
int  cp_engine_start_screen(cp_engine *);   // opened by cp_engine_notify_iap_ready, not the first frame

// Signal that iAP2-over-Wi-Fi is established (Kotlin's Iap2LinkEngine auth success, or the desk driver).
// Media (screen/audio) SETUP is held until this fires: the car withholds the stream SETUP response until
// its on-session iAP2 detect is answered, so starting media earlier deadlocks the control link.
void cp_engine_notify_iap_ready(cp_engine *);

// PCM from Kotlin; the engine encodes (fdk-aac) and sends on the stream the config selected.
int  cp_engine_send_audio(cp_engine *, const int16_t *pcm, int frames);
// Desk validation: start the media audio stream and send synthetic frames (exercises RTP + crypto).
int  cp_engine_test_audio(cp_engine *, int nframes);

// Car microphone: start the speech stream, then pull decrypted AAC-ELD frames (the integration layer
// decodes to PCM). cp_engine_read_car_mic returns bytes written, 0 if none pending.
int  cp_engine_start_mic(cp_engine *);
int  cp_engine_stop_mic(cp_engine *);    // voice session over: speech TEARDOWN, media resumes on next PCM
// Ask the car for the main screen (changeModes take, resource 1) — the reply to a car requestUI.
int  cp_engine_take_screen(cp_engine *);
int  cp_engine_take_audio(cp_engine *);
int  cp_engine_release_audio(cp_engine *);
int  cp_engine_read_car_mic(cp_engine *, int16_t *dst, int max_frames);
int  cp_engine_car_mic_format(cp_engine *, cp_audio_fmt *out);

// ---- modes / focus / Siri ------------------------------------------------------------------------

typedef struct {
    int screen;      // 0 none, 1 take, 2 untake
    int main_audio;  // same
    int speech_mode; // -1 none, 1 speaking, 2 recognizing
    int night_mode;
} cp_modes;

int  cp_engine_set_modes(cp_engine *, const cp_modes *m);
int  cp_engine_request_ui(cp_engine *, const char *url);   // NULL = home

// ---- iAP2 tunnel on the session ------------------------------------------------------------------

// Bytes the car sent inside the session, for Kotlin's Iap2LinkEngine. Returns bytes written, 0 if none.
int  cp_engine_take_iap(cp_engine *, uint8_t *dst, size_t cap);
// Bytes Iap2LinkEngine wants sent on the session.
int  cp_engine_send_iap(cp_engine *, const uint8_t *data, size_t n);

#pragma GCC visibility pop

#ifdef __cplusplus
}
#endif

#endif // CARPLAY_ENGINE_H
