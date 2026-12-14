// cp_desk — host CLI driving the engine (carplay_engine.h) against the desk fake car or a real car.
//
//   cp_desk <host> <port> [stream.h264 | audio | tone | tone2 | drive [secs]]
//
// Connects, runs the handshake through RECORD, and prints the car's display. If an Annex-B H.264 file is
// given, it is streamed through the screen path (the first SPS/PPS becomes the config packet, each access
// unit a frame), so the fake car decrypts and reassembles it. pair-setup (SRP) is not done yet; the fake
// car accepts pair-verify without it in its default mode.
#include "carplay_engine.h"

#include <math.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static cp_engine *g_engine;   // for the callback to echo iAP2 (a real app passes the engine as ctx)

static void on_log(void *ctx, const char *line) { (void)ctx; printf("[engine] %s\n", line); }
static void on_display(void *ctx, int w, int h, const char *uuid) { (void)ctx; printf("[display] %dx%d %s\n", w, h, uuid); }
static void on_started(void *ctx) { (void)ctx; printf("[session] started\n"); }
static volatile int g_ended;
static void on_ended(void *ctx) { (void)ctx; g_ended = 1; printf("[session] ended\n"); fflush(stdout); }
static void on_command(void *ctx, cp_command cmd, long a, const char *s, const uint8_t *d, size_t n) {
    (void)ctx; (void)s;
    printf("[command] %d arg %ld (%zu bytes)\n", cmd, a, n);
    // Echo the iAP2 detect the way Kotlin's Iap2LinkEngine would, to keep the session's iAP tunnel alive.
    if (cmd == CP_CMD_IAP_MESSAGE && g_engine && n >= 6 &&
        d[0] == 0xFF && d[1] == 0x55 && d[2] == 0x02 && d[3] == 0x00 && d[4] == 0xEE && d[5] == 0x10) {
        cp_engine_send_iap(g_engine, d, n);
        printf("[iap] echoed detect\n");
    }
}

// Find the next 4-byte start code at/after `from`; -1 if none.
static long next_sc(const uint8_t *p, size_t n, size_t from) {
    for (size_t i = from; i + 4 <= n; i++) if (!p[i] && !p[i+1] && !p[i+2] && p[i+3] == 1) return (long)i;
    return -1;
}

// Feed a raw Annex-B file: config = the leading SPS(7)+PPS(8); then one access unit per IDR/VCL boundary.
static void stream_h264(cp_engine *e, const char *path) {
    FILE *f = fopen(path, "rb");
    if (!f) { perror(path); return; }
    fseek(f, 0, SEEK_END); long sz = ftell(f); fseek(f, 0, SEEK_SET);
    uint8_t *buf = malloc(sz); if (fread(buf, 1, sz, f) != (size_t)sz) { fclose(f); free(buf); return; }
    fclose(f);

    // Gather SPS + PPS for the config packet.
    uint8_t cfg[256]; size_t cfg_n = 0;
    long a = next_sc(buf, sz, 0);
    while (a >= 0 && cfg_n < sizeof cfg - 8) {
        long b = next_sc(buf, sz, (size_t)a + 4);
        size_t nal_off = (size_t)a + 4, nal_end = b < 0 ? (size_t)sz : (size_t)b;
        int type = buf[nal_off] & 0x1F;
        if (type == 7 || type == 8) {
            memcpy(cfg + cfg_n, "\x00\x00\x00\x01", 4); cfg_n += 4;
            memcpy(cfg + cfg_n, buf + nal_off, nal_end - nal_off); cfg_n += nal_end - nal_off;
            a = b;
        } else break;
    }
    if (cfg_n == 0) { printf("no SPS/PPS in %s\n", path); free(buf); return; }
    if (cp_engine_send_video(e, cfg, cfg_n, 1) != 0) { printf("config send failed\n"); free(buf); return; }
    printf("[stream] config %zu bytes sent\n", cfg_n);

    // Feed each VCL access unit (start at the first non-SPS/PPS NAL). One NAL per call is fine.
    int frames = 0;
    while (a >= 0) {
        long b = next_sc(buf, sz, (size_t)a + 4);
        size_t end = b < 0 ? (size_t)sz : (size_t)b;
        if (cp_engine_send_video(e, buf + a, end - (size_t)a, 0) == 0) frames++;
        a = b;
        if (frames % 2 == 0) usleep(16000);   // ~pace it a little
    }
    printf("[stream] %d frames sent\n", frames);
    free(buf);
}

// Two threads feeding PCM at once, like the app (the AA ticker and its audio callback both call send_audio).
// The engine must still issue exactly one audio SETUP and keep one coherent stream.
static void *tone_feeder(void *arg) {
    cp_engine *e = (cp_engine *)arg;
    static int16_t pcm[1024 * 2];   // silence is enough: the point is concurrent first calls
    for (int blk = 0; blk < 100; blk++) { cp_engine_send_audio(e, pcm, 1024); usleep(5000); }
    return NULL;
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IOLBF, 0);   // line-buffered: the log survives a crash and interleaves with stderr
    if (argc < 3) { fprintf(stderr, "usage: cp_desk <host> <port> [stream.h264]\n"); return 2; }

    cp_config cfg = {0};
    cfg.device_id = "5C:46:B0:E0:7D:C7";
    cfg.name = "CarPlayPhone";
    cfg.model = "iPhone9,4";
    cfg.os_build = "19H380";
    cfg.source_version = "620.8.2";
    cfg.listen_port = 49431;

    cp_callbacks cb = {0};
    cb.on_log = on_log; cb.on_display = on_display;
    cb.on_session_started = on_started; cb.on_session_ended = on_ended; cb.on_command = on_command;

    cp_engine *e = cp_engine_create(&cfg, &cb);
    if (!e) { fprintf(stderr, "engine create failed\n"); return 1; }
    g_engine = e;

    cp_peer peer = { .host = argv[1], .port = (uint16_t)atoi(argv[2]), .txt_device_id = NULL };
    int rc = cp_engine_connect(e, &peer);
    if (rc != 0) { fprintf(stderr, "connect failed rc=%d\n", rc); cp_engine_destroy(e); return 1; }

    // The engine holds media SETUP until iAP2-over-Wi-Fi is up (driven by Kotlin's Iap2LinkEngine on a
    // real phone). The desk driver has no iAP2 stack, so declare it ready now to open the screen/audio.
    cp_engine_notify_iap_ready(e);

    if (argc >= 4 && strcmp(argv[3], "audio") == 0) {
        if (cp_engine_test_audio(e, 100) != 0) printf("audio test failed\n");
    } else if (argc >= 4 && strcmp(argv[3], "tone") == 0) {
        // Real PCM through the encoder: a 440 Hz / 660 Hz stereo tone, 44.1 kHz, in 1024-sample blocks.
        static int16_t pcm[1024 * 2];
        long t = 0; int ok = 0;
        for (int blk = 0; blk < 200; blk++) {
            for (int i = 0; i < 1024; i++, t++) {
                pcm[i*2]   = (int16_t)(10000.0 * sin(2*3.14159265*440*t/44100.0));
                pcm[i*2+1] = (int16_t)(10000.0 * sin(2*3.14159265*660*t/44100.0));
            }
            if (cp_engine_send_audio(e, pcm, 1024) == 0) ok++;
            usleep(23000);
        }
        printf("[tone] fed %d PCM blocks through the AAC encoder\n", ok);
    } else if (argc >= 4 && strcmp(argv[3], "tone2") == 0) {
        pthread_t t1, t2;
        pthread_create(&t1, NULL, tone_feeder, e); pthread_create(&t2, NULL, tone_feeder, e);
        pthread_join(t1, NULL); pthread_join(t2, NULL);
        printf("[tone2] two concurrent PCM feeders done\n");
    } else if (argc >= 4 && strcmp(argv[3], "drive") == 0) {
        // Like the app on a drive: stream music until the session ends (the app then restarts) or N s pass.
        int secs = argc >= 5 ? atoi(argv[4]) : 30, blk = 0;
        static int16_t pcm[1024 * 2];
        for (long t = 0; !g_ended && blk < secs * 43; blk++) {
            for (int i = 0; i < 1024; i++, t++) pcm[i*2] = pcm[i*2+1] = (int16_t)(8000.0 * sin(2*3.14159265*440*t/44100.0));
            cp_engine_send_audio(e, pcm, 1024);
            usleep(23000);
        }
        printf("[drive] %s after %d blocks\n", g_ended ? "stopped: session ended" : "time up, session still on", blk);
    } else if (argc >= 4) {
        stream_h264(e, argv[3]);
    }

    sleep(2);   // let timing/keepalive/event run a moment
    cp_engine_destroy(e);
    printf("done\n");
    return 0;
}
