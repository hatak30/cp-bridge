// cp_pair.h — HomeKit pair-verify for the CarPlay source (the controller/"iPhone" side).
//
// Two round trips over POST /pair-verify. The engine drives the HTTP; this module only builds request
// bodies and consumes response bodies, so it has no socket dependency.
//
//   M1 (we send):  state=1, our X25519 ephemeral public key
//   M2 (car sends): state=2, car ephemeral public key, and an encrypted {carId, signature} that proves
//                   the car holds the long-term key from pair-setup
//   M3 (we send):  state=3, an encrypted {ourId, signature} over (ourEph || ourId || carEph)
//   M4 (car sends): state=4 (or an error)
//
// After M4 the X25519 shared secret keys the control and event channels (Control-Salt / Events-Salt).
// pair-setup (SRP) is a separate module; on the desk the fake car accepts pair-verify without it.
#ifndef CP_PAIR_H
#define CP_PAIR_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    uint8_t  id_seed[32];     // our long-term Ed25519 seed (the identity the car pairs with)
    char     device_id[64];   // our pairing identifier string (the id the car knows us by)

    uint8_t  car_ltpk[32];    // car's long-term Ed25519 public key (from pair-setup M6); optional
    int      have_car_ltpk;   // 0 on the desk when pair-setup was skipped -> M2 signature not checked

    // pair-verify working state
    uint8_t  eph_scalar[32], eph_pub[32];
    uint8_t  shared[32];
    uint8_t  verify_key[32];
    char     car_id[64];      // the car's identifier, learned from M2
    int      state;           // last M-state we completed
} cp_pair;

void cp_pair_init(cp_pair *p, const uint8_t id_seed[32], const char *device_id);

// Build the M1 request body. Returns bytes written to `out` (<= cap), or -1.
int  cp_pair_verify_m1(cp_pair *p, uint8_t *out, size_t cap);

// Consume the car's M2 body and build the M3 request body. Returns bytes of M3 written (>=0), or a
// negative error: -1 malformed, -2 decrypt/auth failed, -3 car signature rejected (only when a
// car_ltpk is set).
int  cp_pair_verify_m3(cp_pair *p, const uint8_t *m2, size_t m2_len, uint8_t *out, size_t cap);

// Consume the car's M4 body. Returns 0 if pairing verified (state 4), negative otherwise.
int  cp_pair_verify_m4(cp_pair *p, const uint8_t *m4, size_t m4_len);

// After success: derive the per-direction channel keys from the shared secret.
//   salt = "Control-Salt" or "Events-Salt". We send with the Write key and receive with the Read key.
void cp_pair_channel_keys(const cp_pair *p, const char *salt,
                          uint8_t write_key[32], uint8_t read_key[32]);

// The raw 32-byte pair-verify shared secret (DataStream stream keys are derived from it).
const uint8_t *cp_pair_shared(const cp_pair *p);

#ifdef __cplusplus
}
#endif

#endif // CP_PAIR_H
