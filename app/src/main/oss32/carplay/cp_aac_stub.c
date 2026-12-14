// cp_aac_stub.c — host build of the AAC interface: no codec. The wire paths (SETUP, RTP, encryption)
// are tested against the fake car with synthetic frames; real PCM<->AAC is exercised on the device,
// where cp_aac_fdk.c replaces this stub. Everything here reports "no codec" so callers degrade cleanly.
#include "cp_aac.h"

cp_aac_enc *cp_aac_enc_open(int profile, int sample_rate, int channels) {
    (void)profile; (void)sample_rate; (void)channels; return 0;
}
int  cp_aac_enc_frame(cp_aac_enc *e, const int16_t *pcm, int samples, uint8_t *out, size_t cap) {
    (void)e; (void)pcm; (void)samples; (void)out; (void)cap; return -1;
}
int  cp_aac_enc_frame_size(cp_aac_enc *e) { (void)e; return 0; }
void cp_aac_enc_close(cp_aac_enc *e) { (void)e; }

cp_aac_dec *cp_aac_dec_open(int profile, int sample_rate, int channels) {
    (void)profile; (void)sample_rate; (void)channels; return 0;
}
int  cp_aac_dec_config(cp_aac_dec *d, const uint8_t *asc, size_t n) { (void)d; (void)asc; (void)n; return -1; }
int  cp_aac_dec_frame(cp_aac_dec *d, const uint8_t *in, size_t n, int16_t *pcm, int max_samples) {
    (void)d; (void)in; (void)n; (void)pcm; (void)max_samples; return -1;
}
void cp_aac_dec_close(cp_aac_dec *d) { (void)d; }

int  cp_aac_available(void) { return 0; }
