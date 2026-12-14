// cp_crypto.h — crypto the CarPlay session needs, all delegated to Monocypher (src/monocypher.c and
// src/optional/monocypher-ed25519.c). This header is only declarations; cp_crypto.c is thin glue over
// Monocypher's documented calls (crypto_chacha20_djb, crypto_poly1305, crypto_x25519, crypto_ed25519_*,
// crypto_sha512*, crypto_sha512_hkdf). No primitive is implemented here.
//
// The AEAD is Apple's "64x64" ChaCha20-Poly1305: an 8-byte nonce and a 64-bit block counter (the djb
// nonce, not the 12-byte IETF one). Block 0 of the keystream is the Poly1305 key; the plaintext starts
// at block 1; the tag covers aad then ciphertext with the RFC 8439 padding and length trailer. This is
// the same construction the desk fake car implements in Python (tools/fakecar/fakecar.py: aead64_*).
#ifndef CP_CRYPTO_H
#define CP_CRYPTO_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// HKDF-SHA512. salt/info are the ASCII label strings (no NUL). out up to 64 bytes.
void cp_hkdf_sha512(uint8_t *out, size_t out_len,
                    const uint8_t *ikm, size_t ikm_len,
                    const char *salt, size_t salt_len,
                    const char *info, size_t info_len);

// 64x64 ChaCha20-Poly1305. nonce is 8 bytes. Writes `plain_len` ciphertext bytes to `ct` and the
// 16-byte tag to `tag`. aad may be NULL/0. ct may alias plain.
void cp_aead64_seal(uint8_t *ct, uint8_t tag[16],
                    const uint8_t key[32], const uint8_t nonce[8],
                    const uint8_t *aad, size_t aad_len,
                    const uint8_t *plain, size_t plain_len);

// Returns 0 if the tag verifies (and writes `ct_len` plaintext bytes to `plain`), -1 otherwise.
int  cp_aead64_open(uint8_t *plain,
                    const uint8_t key[32], const uint8_t nonce[8],
                    const uint8_t *aad, size_t aad_len,
                    const uint8_t *ct, size_t ct_len, const uint8_t tag[16]);

// X25519: public key from a 32-byte scalar, and the shared secret.
void cp_x25519_base(uint8_t pub[32], const uint8_t scalar[32]);
void cp_x25519(uint8_t shared[32], const uint8_t scalar[32], const uint8_t peer_pub[32]);

// Ed25519 over a 32-byte seed: derive the public key, sign, verify.
void cp_ed25519_pub(uint8_t pub[32], const uint8_t seed[32]);
void cp_ed25519_sign(uint8_t sig[64], const uint8_t seed[32], const uint8_t *msg, size_t n);
int  cp_ed25519_verify(const uint8_t sig[64], const uint8_t pub[32], const uint8_t *msg, size_t n);

void cp_sha512(uint8_t out[64], const uint8_t *msg, size_t n);
void cp_random(uint8_t *out, size_t n);   // fills with CSPRNG bytes

#ifdef __cplusplus
}
#endif

#endif // CP_CRYPTO_H
