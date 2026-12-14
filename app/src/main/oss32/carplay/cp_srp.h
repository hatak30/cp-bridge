// cp_srp.h — HomeKit pair-setup (SRP-6a, 3072-bit group, SHA-512, PIN "3939") for the CarPlay source.
//
// Three round trips over POST /pair-setup, then the car's long-term key is handed to pair-verify:
//   M1 (we send):  state=1, method=0
//   M2 (car):      state=2, salt, SRP public B
//   M3 (we send):  state=3, our SRP public A, proof M1
//   M4 (car):      state=4, proof M2  (we verify)
//   M5 (we send):  state=5, encrypted {our id, our Ed25519 public, signature}
//   M6 (car):      state=6, encrypted {car id, car Ed25519 public, signature} (we verify, keep the key)
//
// All big-number arithmetic is libtommath (mp_exptmod, mp_mulmod, ...); all hashing, HKDF, AEAD and
// Ed25519 are cp_crypto (Monocypher). This module writes/parses the TLV bodies; the engine drives HTTP.
#ifndef CP_SRP_H
#define CP_SRP_H

#include <stddef.h>
#include <stdint.h>
#include "cp_pair.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    uint8_t  id_seed[32];       // our long-term Ed25519 seed
    char     device_id[64];     // our pairing identifier
    char     pin[16];           // setup code ("3939")

    uint8_t  a[32];             // SRP private exponent
    uint8_t  A[384], B[384];    // SRP publics
    uint8_t  salt[16];
    uint8_t  K[64];             // SRP session key H(S)
    uint8_t  M1[64];
    uint8_t  encrypt_key[32];   // HKDF Pair-Setup-Encrypt

    uint8_t  car_ltpk[32];      // filled from M6
    char     car_id[64];
    int      have_car_ltpk;
} cp_srp;

void cp_srp_init(cp_srp *s, const uint8_t id_seed[32], const char *device_id, const char *pin);

int  cp_srp_m1(cp_srp *s, uint8_t *out, size_t cap);
// Consume M2 (salt, B), build M3 (A, proof). Returns M3 length, or <0 on error.
int  cp_srp_m3(cp_srp *s, const uint8_t *m2, size_t m2_len, uint8_t *out, size_t cap);
// Consume M4 (verify the car's proof), build M5 (our encrypted identity). <0 on error / proof mismatch.
int  cp_srp_m5(cp_srp *s, const uint8_t *m4, size_t m4_len, uint8_t *out, size_t cap);
// Consume M6: decrypt, verify the car's signature, keep its long-term key. 0 = paired.
int  cp_srp_m6(cp_srp *s, const uint8_t *m6, size_t m6_len);

// Copy the car's long-term key into a cp_pair so pair-verify can check the car's signature.
void cp_srp_into_pair(const cp_srp *s, cp_pair *p);

#ifdef __cplusplus
}
#endif

#endif // CP_SRP_H
