// cp_aac.h — the AAC codec the engine uses, kept behind an interface so the core stays codec-free. On
// the device this is implemented over the libAAC.so already in the APK (fdk-aac, proven byte-identical
// in tools/libtest); on the host a stub lets the rest of the engine build and the wire paths be tested.
//
// Media out is AAC-LC 44.1 kHz stereo; the car microphone is AAC-ELD 24 kHz mono.
#ifndef CP_AAC_H
#define CP_AAC_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct cp_aac_enc cp_aac_enc;
typedef struct cp_aac_dec cp_aac_dec;

// profile: 2 = AAC-LC, 39 = AAC-ELD (fdk AOT numbers).
cp_aac_enc *cp_aac_enc_open(int profile, int sample_rate, int channels);
// Encode one frame of `samples` interleaved int16 PCM per channel. Returns encoded bytes (<= cap), or -1.
int         cp_aac_enc_frame(cp_aac_enc *, const int16_t *pcm, int samples, uint8_t *out, size_t cap);
int         cp_aac_enc_frame_size(cp_aac_enc *);   // PCM samples per channel per frame (1024 LC / 480 ELD)
void        cp_aac_enc_close(cp_aac_enc *);

cp_aac_dec *cp_aac_dec_open(int profile, int sample_rate, int channels);
// Decode one encoded frame to interleaved int16 PCM. Returns samples per channel, or -1.
int         cp_aac_dec_frame(cp_aac_dec *, const uint8_t *in, size_t n, int16_t *pcm, int max_samples);
void        cp_aac_dec_close(cp_aac_dec *);

// 1 if a real codec is linked (device), 0 for the host stub.
int         cp_aac_available(void);

#ifdef __cplusplus
}
#endif

#endif // CP_AAC_H
