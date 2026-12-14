#include "cp_crypto.h"

#include "third_party/monocypher/monocypher.h"
#include "third_party/monocypher/monocypher-ed25519.h"

#include <errno.h>
#include <fcntl.h>
#include <string.h>
#include <unistd.h>

void cp_hkdf_sha512(uint8_t *out, size_t out_len,
                    const uint8_t *ikm, size_t ikm_len,
                    const char *salt, size_t salt_len,
                    const char *info, size_t info_len) {
    crypto_sha512_hkdf(out, out_len, ikm, ikm_len,
                       (const uint8_t *)salt, salt_len,
                       (const uint8_t *)info, info_len);
}

// ---- 64x64 ChaCha20-Poly1305 (RFC 8439 construction, djb 8-byte nonce) ---------------------------
// The MAC is Poly1305 over:  aad || pad16(aad) || ct || pad16(ct) || le64(aad_len) || le64(ct_len).
// The one-time Poly1305 key is keystream block 0; the data is encrypted from block 1. Only Monocypher
// primitives (crypto_chacha20_djb, crypto_poly1305_*) do the actual cipher and MAC arithmetic here.

static void poly_pad16(crypto_poly1305_ctx *ctx, size_t len) {
    static const uint8_t zeros[16] = {0};
    size_t rem = len & 15;
    if (rem) crypto_poly1305_update(ctx, zeros, 16 - rem);
}

static void poly_le64(crypto_poly1305_ctx *ctx, uint64_t v) {
    uint8_t b[8];
    for (int i = 0; i < 8; i++) b[i] = (uint8_t)(v >> (8 * i));
    crypto_poly1305_update(ctx, b, 8);
}

static void aead64_tag(uint8_t tag[16], const uint8_t key[32], const uint8_t nonce[8],
                       const uint8_t *aad, size_t aad_len, const uint8_t *ct, size_t ct_len) {
    uint8_t poly_key[64];
    crypto_chacha20_djb(poly_key, NULL, 64, key, nonce, 0);   // block 0 keystream = one-time MAC key
    crypto_poly1305_ctx ctx;
    crypto_poly1305_init(&ctx, poly_key);                     // uses the first 32 bytes
    if (aad_len) { crypto_poly1305_update(&ctx, aad, aad_len); poly_pad16(&ctx, aad_len); }
    if (ct_len)  { crypto_poly1305_update(&ctx, ct, ct_len);   poly_pad16(&ctx, ct_len); }
    poly_le64(&ctx, aad_len);
    poly_le64(&ctx, ct_len);
    crypto_poly1305_final(&ctx, tag);
    crypto_wipe(poly_key, sizeof poly_key);
}

void cp_aead64_seal(uint8_t *ct, uint8_t tag[16],
                    const uint8_t key[32], const uint8_t nonce[8],
                    const uint8_t *aad, size_t aad_len,
                    const uint8_t *plain, size_t plain_len) {
    crypto_chacha20_djb(ct, plain, plain_len, key, nonce, 1); // plaintext starts at block 1
    aead64_tag(tag, key, nonce, aad, aad_len, ct, plain_len);
}

int cp_aead64_open(uint8_t *plain,
                   const uint8_t key[32], const uint8_t nonce[8],
                   const uint8_t *aad, size_t aad_len,
                   const uint8_t *ct, size_t ct_len, const uint8_t tag[16]) {
    uint8_t want[16];
    aead64_tag(want, key, nonce, aad, aad_len, ct, ct_len);
    if (crypto_verify16(want, tag) != 0) return -1;
    crypto_chacha20_djb(plain, ct, ct_len, key, nonce, 1);
    return 0;
}

// ---- asymmetric ----------------------------------------------------------------------------------

void cp_x25519_base(uint8_t pub[32], const uint8_t scalar[32]) {
    crypto_x25519_public_key(pub, scalar);
}

void cp_x25519(uint8_t shared[32], const uint8_t scalar[32], const uint8_t peer_pub[32]) {
    crypto_x25519(shared, scalar, peer_pub);
}

void cp_ed25519_pub(uint8_t pub[32], const uint8_t seed[32]) {
    uint8_t sk[64], s[32];
    memcpy(s, seed, 32);
    crypto_ed25519_key_pair(sk, pub, s);   // wipes its seed argument; we pass a copy
    crypto_wipe(sk, sizeof sk);
}

void cp_ed25519_sign(uint8_t sig[64], const uint8_t seed[32], const uint8_t *msg, size_t n) {
    uint8_t sk[64], pub[32], s[32];
    memcpy(s, seed, 32);
    crypto_ed25519_key_pair(sk, pub, s);
    crypto_ed25519_sign(sig, sk, msg, n);
    crypto_wipe(sk, sizeof sk);
}

int cp_ed25519_verify(const uint8_t sig[64], const uint8_t pub[32], const uint8_t *msg, size_t n) {
    return crypto_ed25519_check(sig, pub, msg, n);   // 0 = ok
}

void cp_sha512(uint8_t out[64], const uint8_t *msg, size_t n) {
    crypto_sha512(out, msg, n);
}

void cp_random(uint8_t *out, size_t n) {
    // /dev/urandom is available on Android and macOS and needs no libc version. A short read is retried.
    int fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd < 0) { memset(out, 0, n); return; }   // caller treats all-zero keys as a failure upstream
    size_t got = 0;
    while (got < n) {
        ssize_t r = read(fd, out + got, n - got);
        if (r <= 0) { if (r < 0 && errno == EINTR) continue; break; }
        got += (size_t)r;
    }
    close(fd);
}
