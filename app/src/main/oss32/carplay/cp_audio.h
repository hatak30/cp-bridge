// cp_audio.h — an outgoing audio stream to the car (media type 102 AAC-LC, or alt type 101 AAC-ELD).
//
// Each encoded frame goes out as one UDP datagram per docs/SCREEN_PACKET_FORMAT.md "Audio RTP":
//     RTP header (12 bytes) || ciphertext || 16-byte tag || 8-byte nonce (clear)
// 64x64 ChaCha20-Poly1305, key = DataStream-{Input|Output}-Encryption-Key for the stream id, nonce = a
// per-datagram little-endian counter from 0, AAD = RTP header bytes 4..12 (timestamp + SSRC) for a peer
// newer than iOS 13A1. The PCM->AAC encode is the caller's (fdk-aac, proven in tools/libtest); this
// module does the RTP framing, encryption and socket.
#ifndef CP_AUDIO_H
#define CP_AUDIO_H

#include <stddef.h>
#include <stdint.h>
#include "cp_pair.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    const cp_pair *pair;
    int       type;           // AirPlay stream type (102 media, 101 alt)
    int       format;         // audioFormat mask (0x400000 AAC-LC 44.1k, 0x1000000 AAC-ELD 44.1k)
    int       latency_ms;
    uint64_t  stream_id;
    uint8_t   key[32];        // send key (Input by default; swap flips to Output)
    int       fd;             // UDP data socket to the car
    int       control_fd;     // local control/RTCP socket (bound, unused for now)
    uint16_t  control_port;
    uint16_t  seq;
    uint32_t  rtp_ts;
    uint64_t  nonce;
} cp_audio;

void cp_audio_init(cp_audio *a, const cp_pair *pair, int type, int format, int latency_ms);

// Build the audio SETUP body (bplist), choosing a fresh stream id and binding the control socket.
uint8_t *cp_audio_setup_body(cp_audio *a, size_t *len);

// After the SETUP response gives dataPort: derive the key (swap!=0 uses the Output label) and open UDP.
int  cp_audio_open(cp_audio *a, const char *car_host, int data_port, int swap);

// Send one encoded AAC frame covering `samples` PCM samples (per channel). Returns 0 on success.
int  cp_audio_send_frame(cp_audio *a, const uint8_t *payload, size_t len, int samples);

void cp_audio_close(cp_audio *a);

#ifdef __cplusplus
}
#endif

#endif // CP_AUDIO_H
