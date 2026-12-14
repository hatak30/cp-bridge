// cp_screen.h — the MainScreen (type 110) H.264 stream to the car, per docs/SCREEN_PACKET_FORMAT.md.
//
// Each packet is a 128-byte header then a body. The opcode-1 packet (sent once) carries the avcC in the
// clear; opcode-0 packets carry one access unit as length-prefixed NALs, encrypted with 64x64
// ChaCha20-Poly1305 under DataStream-Output-Encryption-Key, nonce = a per-frame counter from 0, AAD =
// the 128-byte header. The engine opens the TCP data socket after the screen SETUP returns its dataPort.
#ifndef CP_SCREEN_H
#define CP_SCREEN_H

#include <stddef.h>
#include <stdint.h>
#include "cp_pair.h"

#ifdef __cplusplus
extern "C" {
#endif

#define CP_SCREEN_MAX_AU (1u << 20)   // largest H.264 access unit we packetize (1 MiB)

typedef struct {
    const cp_pair *pair;        // for the pair-verify shared secret
    int      width, height;
    char     uuid[40];
    uint64_t stream_id;         // streamConnectionID (SETUP + HKDF salt suffix)
    uint8_t  out_key[32];       // DataStream output key
    int      fd;                // TCP data socket to the car
    uint64_t nonce;             // frame counter
    int      avcc_sent;
} cp_screen;

void cp_screen_init(cp_screen *s, const cp_pair *pair);
void cp_screen_set_display(cp_screen *s, int w, int h, const char *uuid);

// Build the screen SETUP request body (bplist), choosing a fresh stream_id. Returns malloc'd bytes and
// sets *len; the caller sends it on the control connection.
uint8_t *cp_screen_setup_body(cp_screen *s, size_t *len);

// After the SETUP response gives the car's dataPort: derive the output key and connect the data socket.
int  cp_screen_open(cp_screen *s, const char *car_host, int data_port);

// Feed H.264. is_config: `annex_b` is "00000001 SPS 00000001 PPS" (sent once, plaintext). Otherwise one
// Annex-B access unit, encrypted. Returns 0 on success, negative on error.
int  cp_screen_send(cp_screen *s, const uint8_t *annex_b, size_t n, int is_config);

void cp_screen_close(cp_screen *s);

// The session clock shared by the timing channel and the screen stream, as the box uses it: 32.32
// fixed-point seconds on a monotonic clock that starts near zero for the process. Screen frame headers
// carry it as-is; timing packets carry it plus the NTP epoch offset (cp_clock_ntp). Using one clock is
// what lets the car map frame timestamps through the offset it learns on the timing channel.
uint64_t cp_clock_now(void);
uint64_t cp_clock_ntp(void);

#ifdef __cplusplus
}
#endif

#endif // CP_SCREEN_H
