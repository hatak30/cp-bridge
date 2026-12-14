#include "cp_frame.h"
#include "cp_crypto.h"

#include <stdlib.h>
#include <string.h>

void cp_frame_buf_free(cp_frame_buf *b) {
    free(b->p);
    b->p = NULL; b->n = b->cap = 0;
}

static int buf_reserve(cp_frame_buf *b, size_t extra) {
    if (b->n + extra <= b->cap) return 0;
    size_t nc = b->cap ? b->cap : 256;
    while (nc < b->n + extra) nc *= 2;
    uint8_t *np = (uint8_t *)realloc(b->p, nc);
    if (!np) return -1;
    b->p = np; b->cap = nc;
    return 0;
}

static void nonce_le(uint8_t out[8], uint64_t v) {
    for (int i = 0; i < 8; i++) out[i] = (uint8_t)(v >> (8 * i));
}

int cp_frame_seal(cp_frame_buf *out, const uint8_t key[32], uint64_t *counter,
                  const uint8_t *plain, size_t len) {
    size_t off = 0;
    do {
        size_t chunk = len - off;
        if (chunk > CP_FRAME_MAX) chunk = CP_FRAME_MAX;
        if (buf_reserve(out, 2 + chunk + 16) != 0) return -1;
        uint8_t *hdr = out->p + out->n;
        hdr[0] = (uint8_t)chunk;          // little-endian u16 length (AAD)
        hdr[1] = (uint8_t)(chunk >> 8);
        uint8_t nonce[8];
        nonce_le(nonce, *counter);
        cp_aead64_seal(hdr + 2, hdr + 2 + chunk, key, nonce, hdr, 2, plain + off, chunk);
        out->n += 2 + chunk + 16;
        (*counter)++;
        off += chunk;
    } while (off < len);   // a zero-length message still emits one empty frame
    return 0;
}

int cp_frame_open(const uint8_t key[32], uint64_t *counter,
                  const uint8_t *wire, size_t wire_len,
                  uint8_t *out, size_t out_cap, size_t *plain_len, size_t *consumed) {
    if (wire_len < 2) { *consumed = 0; return 0; }
    size_t n = (size_t)wire[0] | ((size_t)wire[1] << 8);
    if (n > CP_FRAME_MAX) return -1;                 // not a valid frame length
    if (wire_len < 2 + n + 16) { *consumed = 0; return 0; }   // frame not fully arrived
    if (n > out_cap) return -1;
    uint8_t nonce[8];
    nonce_le(nonce, *counter);
    if (cp_aead64_open(out, key, nonce, wire, 2, wire + 2, n, wire + 2 + n) != 0) return -1;
    (*counter)++;
    *plain_len = n;
    *consumed = 2 + n + 16;
    return 1;
}
