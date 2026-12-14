#include "cp_pair.h"

#include "cp_crypto.h"
#include "cp_tlv.h"

#include <stdio.h>
#include <string.h>

// Pair-verify labels. Each is the 8-byte nonce for the AEAD blob in that step; the HKDF salt/info are
// the fixed HomeKit strings. No AAD on these blobs.
#define PV_ENCRYPT_SALT "Pair-Verify-Encrypt-Salt"
#define PV_ENCRYPT_INFO "Pair-Verify-Encrypt-Info"
#define PV_NONCE_M2     "PV-Msg02"
#define PV_NONCE_M3     "PV-Msg03"

void cp_pair_init(cp_pair *p, const uint8_t id_seed[32], const char *device_id) {
    memset(p, 0, sizeof *p);
    memcpy(p->id_seed, id_seed, 32);
    if (device_id) { strncpy(p->device_id, device_id, sizeof p->device_id - 1); }
}

int cp_pair_verify_m1(cp_pair *p, uint8_t *out, size_t cap) {
    cp_random(p->eph_scalar, 32);
    cp_x25519_base(p->eph_pub, p->eph_scalar);
    cp_tlv_buf b = {0};
    cp_tlv_put_u8(&b, CP_TLV_STATE, 1);
    cp_tlv_put(&b, CP_TLV_PUBLIC_KEY, p->eph_pub, 32);
    int rc = -1;
    if (b.p && b.n <= cap) { memcpy(out, b.p, b.n); rc = (int)b.n; }
    cp_tlv_free(&b);
    p->state = 1;
    return rc;
}

int cp_pair_verify_m3(cp_pair *p, const uint8_t *m2, size_t m2_len, uint8_t *out, size_t cap) {
    if (cp_tlv_get_u8(m2, m2_len, CP_TLV_STATE, -1) != 2) return -1;

    uint8_t car_eph[32];
    if (cp_tlv_get(m2, m2_len, CP_TLV_PUBLIC_KEY, car_eph, 32) != 32) return -1;

    // The encrypted sub-TLV is {identifier, signature}, up to a couple hundred bytes.
    uint8_t blob[512];
    int blob_len = cp_tlv_get(m2, m2_len, CP_TLV_ENCRYPTED, blob, sizeof blob);
    if (blob_len < 16) return -1;

    cp_x25519(p->shared, p->eph_scalar, car_eph);
    cp_hkdf_sha512(p->verify_key, 32, p->shared, 32,
                   PV_ENCRYPT_SALT, sizeof PV_ENCRYPT_SALT - 1,
                   PV_ENCRYPT_INFO, sizeof PV_ENCRYPT_INFO - 1);

    // Decrypt: ciphertext is blob[:-16], tag is the last 16 bytes; nonce is the label.
    uint8_t inner[512];
    size_t ct_len = (size_t)blob_len - 16;
    if (cp_aead64_open(inner, p->verify_key, (const uint8_t *)PV_NONCE_M2,
                       NULL, 0, blob, ct_len, blob + ct_len) != 0) return -2;

    char car_id[64] = {0};
    int idn = cp_tlv_get(inner, ct_len, CP_TLV_IDENTIFIER, (uint8_t *)car_id, sizeof car_id - 1);
    uint8_t car_sig[64];
    int sign = cp_tlv_get(inner, ct_len, CP_TLV_SIGNATURE, car_sig, sizeof car_sig);
    if (idn < 0 || sign != 64) return -1;
    memcpy(p->car_id, car_id, sizeof p->car_id);

    // The car signs (carEph || carId || ourEph) with its long-term key. We can only check it when
    // pair-setup gave us the car's LTPK; on the desk it is skipped.
    if (p->have_car_ltpk) {
        uint8_t msg[32 + 64 + 32];
        size_t n = 0;
        memcpy(msg + n, car_eph, 32); n += 32;
        memcpy(msg + n, car_id, (size_t)idn); n += (size_t)idn;
        memcpy(msg + n, p->eph_pub, 32); n += 32;
        if (cp_ed25519_verify(car_sig, p->car_ltpk, msg, n) != 0) return -3;
    }

    // Build M3: our signature over (ourEph || ourId || carEph), encrypted with the same key, PV-Msg03.
    size_t idlen = strlen(p->device_id);
    uint8_t sig_msg[32 + 64 + 32];
    size_t sn = 0;
    memcpy(sig_msg + sn, p->eph_pub, 32); sn += 32;
    memcpy(sig_msg + sn, p->device_id, idlen); sn += idlen;
    memcpy(sig_msg + sn, car_eph, 32); sn += 32;
    uint8_t our_sig[64];
    cp_ed25519_sign(our_sig, p->id_seed, sig_msg, sn);

    cp_tlv_buf sub = {0};
    cp_tlv_put(&sub, CP_TLV_IDENTIFIER, (const uint8_t *)p->device_id, idlen);
    cp_tlv_put(&sub, CP_TLV_SIGNATURE, our_sig, 64);

    uint8_t enc[512]; uint8_t tag[16];
    if (!sub.p || sub.n + 16 > sizeof enc) { cp_tlv_free(&sub); return -1; }
    cp_aead64_seal(enc, tag, p->verify_key, (const uint8_t *)PV_NONCE_M3, NULL, 0, sub.p, sub.n);
    size_t enc_total = sub.n + 16;
    memcpy(enc + sub.n, tag, 16);
    cp_tlv_free(&sub);

    cp_tlv_buf b = {0};
    cp_tlv_put_u8(&b, CP_TLV_STATE, 3);
    cp_tlv_put(&b, CP_TLV_ENCRYPTED, enc, enc_total);
    int rc = -1;
    if (b.p && b.n <= cap) { memcpy(out, b.p, b.n); rc = (int)b.n; }
    cp_tlv_free(&b);
    p->state = 3;
    return rc;
}

int cp_pair_verify_m4(cp_pair *p, const uint8_t *m4, size_t m4_len) {
    if (cp_tlv_get_u8(m4, m4_len, CP_TLV_ERROR, 0) != 0) return -1;
    if (cp_tlv_get_u8(m4, m4_len, CP_TLV_STATE, -1) != 4) return -1;
    p->state = 4;
    return 0;
}

void cp_pair_channel_keys(const cp_pair *p, const char *salt,
                          uint8_t write_key[32], uint8_t read_key[32]) {
    // The info label shares the salt's prefix: "Control-Salt" -> "Control-Write/Read-Encryption-Key",
    // "Events-Salt" -> "Events-Write/Read-Encryption-Key".
    size_t sl = strlen(salt);
    const char *dash = strstr(salt, "-Salt");
    size_t prefix = dash ? (size_t)(dash - salt) : sl;   // "Control" / "Events"
    char info[64];
    int wn = snprintf(info, sizeof info, "%.*s-Write-Encryption-Key", (int)prefix, salt);
    cp_hkdf_sha512(write_key, 32, p->shared, 32, salt, sl, info, (size_t)wn);
    int rn = snprintf(info, sizeof info, "%.*s-Read-Encryption-Key", (int)prefix, salt);
    cp_hkdf_sha512(read_key, 32, p->shared, 32, salt, sl, info, (size_t)rn);
}

const uint8_t *cp_pair_shared(const cp_pair *p) { return p->shared; }
