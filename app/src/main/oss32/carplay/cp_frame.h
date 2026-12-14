// cp_frame.h — the encrypted transport framing for the CarPlay control and event channels.
//
// After pair-verify, each RTSP message is sent as one or more frames:
//     [len:u16 little-endian][ciphertext:len][tag:16]
// The 64x64 ChaCha20-Poly1305 nonce is a little-endian uint64 message counter that starts at 0 and
// increments once per frame; the AAD is the 2-byte length field. A message longer than 0x4000 is split
// into several frames. Each direction keeps its own key and counter. This is glue over cp_aead64.
#ifndef CP_FRAME_H
#define CP_FRAME_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define CP_FRAME_MAX 0x4000   // largest plaintext per frame

// A growable byte buffer the sealer appends to.
typedef struct { uint8_t *p; size_t n, cap; } cp_frame_buf;
void cp_frame_buf_free(cp_frame_buf *b);

// Seal `plain` into back-to-back frames appended to `out`, advancing *counter once per frame.
// Returns 0 on success, -1 on allocation failure.
int cp_frame_seal(cp_frame_buf *out, const uint8_t key[32], uint64_t *counter,
                  const uint8_t *plain, size_t len);

// Try to open one frame at the front of `wire` (wire_len bytes available). On success writes the
// plaintext to `out` (up to `out_cap`), sets *plain_len and *consumed (bytes of wire used), advances
// *counter, and returns 1. Returns 0 if `wire` does not yet hold a complete frame (nothing consumed).
// Returns -1 if a complete frame failed to authenticate or did not fit in out_cap.
int cp_frame_open(const uint8_t key[32], uint64_t *counter,
                  const uint8_t *wire, size_t wire_len,
                  uint8_t *out, size_t out_cap, size_t *plain_len, size_t *consumed);

#ifdef __cplusplus
}
#endif

#endif // CP_FRAME_H
