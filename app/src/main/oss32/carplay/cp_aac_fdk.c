// cp_aac_fdk.c — the AAC codec over fdk-aac (libAAC.so), built for the device. Follows the exact fdk
// usage proven byte-identical in tools/libtest/aactest.c. Raw AAC (TT_MP4_RAW), AAC-LC for media out
// (1024-sample frames), AAC-ELD for the car mic (480-sample frames).
#include "cp_aac.h"

#include "aacenc_lib.h"
#include "aacdecoder_lib.h"

#include <stdlib.h>
#include <string.h>

struct cp_aac_enc { HANDLE_AACENCODER h; int ch; int frame; };
struct cp_aac_dec { HANDLE_AACDECODER h; int ch; int configured; };

cp_aac_enc *cp_aac_enc_open(int profile, int sample_rate, int channels) {
    HANDLE_AACENCODER h;
    if (aacEncOpen(&h, 0, channels) != AACENC_OK) return NULL;
    aacEncoder_SetParam(h, AACENC_AOT, profile);               // 2 LC, 39 ELD
    aacEncoder_SetParam(h, AACENC_SAMPLERATE, sample_rate);
    aacEncoder_SetParam(h, AACENC_CHANNELMODE, channels == 1 ? MODE_1 : MODE_2);
    aacEncoder_SetParam(h, AACENC_BITRATE, channels == 1 ? 64000 : 256000);
    aacEncoder_SetParam(h, AACENC_TRANSMUX, TT_MP4_RAW);
    if (profile == AOT_ER_AAC_ELD) aacEncoder_SetParam(h, AACENC_GRANULE_LENGTH, 480);
    if (aacEncEncode(h, NULL, NULL, NULL, NULL) != AACENC_OK) { aacEncClose(&h); return NULL; }
    AACENC_InfoStruct info; aacEncInfo(h, &info);
    cp_aac_enc *e = (cp_aac_enc *)calloc(1, sizeof *e);
    if (!e) { aacEncClose(&h); return NULL; }
    e->h = h; e->ch = channels; e->frame = info.frameLength;
    return e;
}

int cp_aac_enc_frame_size(cp_aac_enc *e) { return e ? e->frame : 0; }

int cp_aac_enc_frame(cp_aac_enc *e, const int16_t *pcm, int samples, uint8_t *out, size_t cap) {
    void *inPtr = (void *)pcm; int inId = IN_AUDIO_DATA, inSize = samples * e->ch * 2, inEl = 2;
    void *outPtr = out; int outId = OUT_BITSTREAM_DATA, outSize = (int)cap, outEl = 1;
    AACENC_BufDesc ib = { 1, &inPtr, &inId, &inSize, &inEl };
    AACENC_BufDesc ob = { 1, &outPtr, &outId, &outSize, &outEl };
    AACENC_InArgs ia = { samples * e->ch, 0 }; AACENC_OutArgs oa; memset(&oa, 0, sizeof oa);
    if (aacEncEncode(e->h, &ib, &ob, &ia, &oa) != AACENC_OK) return -1;
    return oa.numOutBytes;
}

void cp_aac_enc_close(cp_aac_enc *e) { if (e) { aacEncClose(&e->h); free(e); } }

cp_aac_dec *cp_aac_dec_open(int profile, int sample_rate, int channels) {
    (void)profile; (void)sample_rate;
    HANDLE_AACDECODER h = aacDecoder_Open(TT_MP4_RAW, 1);
    if (!h) return NULL;
    cp_aac_dec *d = (cp_aac_dec *)calloc(1, sizeof *d);
    if (!d) { aacDecoder_Close(h); return NULL; }
    d->h = h; d->ch = channels;
    // A raw decoder needs the stream's ASC; the engine sets it once the car's audio format is known via
    // cp_aac_dec_config. Until then DecodeFrame returns an error, which the caller treats as no PCM.
    return d;
}

// Supply the raw Audio Specific Config (from the stream setup) before decoding.
int cp_aac_dec_config(cp_aac_dec *d, const uint8_t *asc, size_t n) {
    UCHAR *p = (UCHAR *)asc; UINT len = (UINT)n;
    if (aacDecoder_ConfigRaw(d->h, &p, &len) != AAC_DEC_OK) return -1;
    d->configured = 1;
    return 0;
}

int cp_aac_dec_frame(cp_aac_dec *d, const uint8_t *in, size_t n, int16_t *pcm, int max_samples) {
    if (!d->configured) return -1;
    UCHAR *bp = (UCHAR *)in; UINT bl = (UINT)n, valid = (UINT)n;
    if (aacDecoder_Fill(d->h, &bp, &bl, &valid) != AAC_DEC_OK) return -1;
    if (aacDecoder_DecodeFrame(d->h, (INT_PCM *)pcm, max_samples, 0) != AAC_DEC_OK) return -1;
    CStreamInfo *si = aacDecoder_GetStreamInfo(d->h);
    return si ? si->frameSize : -1;
}

void cp_aac_dec_close(cp_aac_dec *d) { if (d) { aacDecoder_Close(d->h); free(d); } }

int cp_aac_available(void) { return 1; }
