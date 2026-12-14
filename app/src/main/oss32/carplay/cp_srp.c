#include "cp_srp.h"

#include "cp_crypto.h"
#include "cp_tlv.h"
#include "third_party/libtommath/tommath.h"

#include <stdlib.h>
#include <string.h>

// RFC 5054 3072-bit group, generator 5. The group and k = H(PAD(N)|PAD(g)) are the public parameters;
// all exponentiation is libtommath's mp_exptmod. SHA-512, HKDF, AEAD and Ed25519 are cp_crypto.
static const char *N_HEX =
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1"
    "29024E088A67CC74020BBEA63B139B22514A08798E3404DD"
    "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245"
    "E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
    "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D"
    "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F"
    "83655D23DCA3AD961C62F356208552BB9ED529077096966D"
    "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"
    "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9"
    "DE2BCBF6955817183995497CEA956AE515D2261898FA0510"
    "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64"
    "ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7"
    "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6B"
    "F12FFA06D98A0864D87602733EC86A64521F2B18177B200C"
    "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB31"
    "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF";

#define SRP_N_BYTES 384

// ---- libtommath helpers --------------------------------------------------------------------------

static void mp_load(mp_int *a, const uint8_t *b, size_t n) { mp_from_ubin(a, b, n); }

static void mp_pad(const mp_int *a, uint8_t *out, size_t len) {   // fixed-width big-endian
    size_t sz = mp_ubin_size((mp_int *)a);
    memset(out, 0, len);
    if (sz <= len) mp_to_ubin((mp_int *)a, out + (len - sz), sz, NULL);
}

static size_t mp_min(const mp_int *a, uint8_t *out) {            // minimal big-endian
    size_t sz = mp_ubin_size((mp_int *)a), w = 0;
    mp_to_ubin((mp_int *)a, out, sz, &w);
    return w;
}

// ---- SHA-512 of concatenated parts ---------------------------------------------------------------

typedef struct { const uint8_t *p; size_t n; } part;
static void sha_parts(uint8_t out[64], const part *parts, int np) {
    // One buffer then cp_sha512 (Monocypher). Sizes here are small and bounded (<= ~1.2 KB).
    uint8_t buf[2048]; size_t o = 0;
    for (int i = 0; i < np; i++) { if (o + parts[i].n > sizeof buf) return; memcpy(buf + o, parts[i].p, parts[i].n); o += parts[i].n; }
    cp_sha512(out, buf, o);
}

void cp_srp_init(cp_srp *s, const uint8_t id_seed[32], const char *device_id, const char *pin) {
    memset(s, 0, sizeof *s);
    memcpy(s->id_seed, id_seed, 32);
    if (device_id) strncpy(s->device_id, device_id, sizeof s->device_id - 1);
    strncpy(s->pin, pin ? pin : "3939", sizeof s->pin - 1);
}

int cp_srp_m1(cp_srp *s, uint8_t *out, size_t cap) {
    cp_tlv_buf b = {0};
    cp_tlv_put_u8(&b, CP_TLV_METHOD, 0);
    cp_tlv_put_u8(&b, CP_TLV_STATE, 1);
    int rc = (b.p && b.n <= cap) ? (memcpy(out, b.p, b.n), (int)b.n) : -1;
    cp_tlv_free(&b);
    return rc;
}

int cp_srp_m3(cp_srp *s, const uint8_t *m2, size_t m2_len, uint8_t *out, size_t cap) {
    // Granular errors so the integration log can pinpoint a stricter real car: -10 bad/absent state
    // (the car may have put an error TLV here), -11 no 16-byte salt, -12 no SRP public key B.
    if (cp_tlv_get_u8(m2, m2_len, CP_TLV_STATE, -1) != 2) return -10;
    if (cp_tlv_get(m2, m2_len, CP_TLV_SALT, s->salt, 16) != 16) return -11;
    int bn = cp_tlv_get(m2, m2_len, CP_TLV_PUBLIC_KEY, s->B, sizeof s->B);
    if (bn <= 0) return -12;
    // left-pad B to 384
    if (bn < SRP_N_BYTES) { memmove(s->B + (SRP_N_BYTES - bn), s->B, bn); memset(s->B, 0, SRP_N_BYTES - bn); }

    mp_int N, g, k, A, B, x, u, gx, kgx, base, S, exp, ux, amp;
    mp_init_multi(&N, &g, &k, &A, &B, &x, &u, &gx, &kgx, &base, &S, &exp, &ux, &amp, NULL);
    mp_read_radix(&N, N_HEX, 16);
    mp_set(&g, 5);

    // k = H(PAD(N) | PAD(g))
    uint8_t padN[SRP_N_BYTES], padg[SRP_N_BYTES], hk[64];
    mp_pad(&N, padN, SRP_N_BYTES); mp_pad(&g, padg, SRP_N_BYTES);
    { part p[2] = { {padN, SRP_N_BYTES}, {padg, SRP_N_BYTES} }; sha_parts(hk, p, 2); }
    mp_load(&k, hk, 64);

    // a random, A = g^a mod N
    cp_random(s->a, 32);
    mp_load(&amp, s->a, 32);
    mp_exptmod(&g, &amp, &N, &A);
    mp_pad(&A, s->A, SRP_N_BYTES);

    // u = H(PAD(A) | PAD(B))
    uint8_t hu[64];
    { part p[2] = { {s->A, SRP_N_BYTES}, {s->B, SRP_N_BYTES} }; sha_parts(hu, p, 2); }
    mp_load(&u, hu, 64);

    // x = H(salt | H("Pair-Setup:" | pin))
    uint8_t inner[64], hx[64];
    { uint8_t ip[80]; size_t il = 0;
      memcpy(ip, "Pair-Setup:", 11); il = 11;
      memcpy(ip + il, s->pin, strlen(s->pin)); il += strlen(s->pin);
      cp_sha512(inner, ip, il); }
    { part p[2] = { {s->salt, 16}, {inner, 64} }; sha_parts(hx, p, 2); }
    mp_load(&x, hx, 64);

    // S = (B - k * g^x)^(a + u*x) mod N
    mp_load(&B, s->B, SRP_N_BYTES);
    mp_exptmod(&g, &x, &N, &gx);
    mp_mulmod(&k, &gx, &N, &kgx);
    mp_submod(&B, &kgx, &N, &base);
    mp_mul(&u, &x, &ux);
    mp_add(&amp, &ux, &exp);
    mp_exptmod(&base, &exp, &N, &S);

    // K = H(PAD(S))
    uint8_t padS[SRP_N_BYTES];
    mp_pad(&S, padS, SRP_N_BYTES);
    cp_sha512(s->K, padS, SRP_N_BYTES);

    // M1 = H( (H(PAD(N)) xor H(g_byte)) | H("Pair-Setup") | salt | A_min | B_min | K )
    uint8_t hN[64], hg[64], hI[64], xorNg[64];
    cp_sha512(hN, padN, SRP_N_BYTES);
    { uint8_t gb = 5; cp_sha512(hg, &gb, 1); }
    cp_sha512(hI, (const uint8_t *)"Pair-Setup", 10);
    for (int i = 0; i < 64; i++) xorNg[i] = hN[i] ^ hg[i];
    uint8_t Amin[SRP_N_BYTES], Bmin[SRP_N_BYTES];
    size_t Aml = mp_min(&A, Amin), Bml = mp_min(&B, Bmin);
    { part p[6] = { {xorNg,64},{hI,64},{s->salt,16},{Amin,Aml},{Bmin,Bml},{s->K,64} }; sha_parts(s->M1, p, 6); }

    mp_clear_multi(&N, &g, &k, &A, &B, &x, &u, &gx, &kgx, &base, &S, &exp, &ux, &amp, NULL);

    cp_tlv_buf b = {0};
    cp_tlv_put_u8(&b, CP_TLV_STATE, 3);
    cp_tlv_put(&b, CP_TLV_PUBLIC_KEY, s->A, SRP_N_BYTES);
    cp_tlv_put(&b, CP_TLV_PROOF, s->M1, 64);
    int rc = (b.p && b.n <= cap) ? (memcpy(out, b.p, b.n), (int)b.n) : -1;
    cp_tlv_free(&b);
    return rc;
}

int cp_srp_m5(cp_srp *s, const uint8_t *m4, size_t m4_len, uint8_t *out, size_t cap) {
    if (cp_tlv_get_u8(m4, m4_len, CP_TLV_ERROR, 0) != 0) return -2;
    if (cp_tlv_get_u8(m4, m4_len, CP_TLV_STATE, -1) != 4) return -1;
    uint8_t m2proof[64];
    if (cp_tlv_get(m4, m4_len, CP_TLV_PROOF, m2proof, 64) != 64) return -1;
    // Verify M2 = H(A | M1 | K).
    uint8_t want[64];
    { part p[3] = { {s->A, SRP_N_BYTES}, {s->M1, 64}, {s->K, 64} }; sha_parts(want, p, 3); }
    if (memcmp(want, m2proof, 64) != 0) return -3;

    // encrypt_key = HKDF(K, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info")
    cp_hkdf_sha512(s->encrypt_key, 32, s->K, 64,
                   "Pair-Setup-Encrypt-Salt", 23, "Pair-Setup-Encrypt-Info", 23);

    // device signature over (device_x | id | ourLTPK)
    uint8_t device_x[32], our_ltpk[32], sig[64];
    cp_hkdf_sha512(device_x, 32, s->K, 64,
                   "Pair-Setup-Controller-Sign-Salt", 31, "Pair-Setup-Controller-Sign-Info", 31);
    cp_ed25519_pub(our_ltpk, s->id_seed);
    size_t idl = strlen(s->device_id);
    { uint8_t msg[32 + 64 + 32]; size_t n = 0;
      memcpy(msg+n, device_x, 32); n += 32;
      memcpy(msg+n, s->device_id, idl); n += idl;
      memcpy(msg+n, our_ltpk, 32); n += 32;
      cp_ed25519_sign(sig, s->id_seed, msg, n); }

    cp_tlv_buf sub = {0};
    cp_tlv_put(&sub, CP_TLV_IDENTIFIER, (const uint8_t *)s->device_id, idl);
    cp_tlv_put(&sub, CP_TLV_PUBLIC_KEY, our_ltpk, 32);
    cp_tlv_put(&sub, CP_TLV_SIGNATURE, sig, 64);

    uint8_t enc[512], tag[16];
    if (!sub.p || sub.n + 16 > sizeof enc) { cp_tlv_free(&sub); return -1; }
    cp_aead64_seal(enc, tag, s->encrypt_key, (const uint8_t *)"PS-Msg05", NULL, 0, sub.p, sub.n);
    size_t enc_total = sub.n + 16;
    memcpy(enc + sub.n, tag, 16);
    cp_tlv_free(&sub);

    cp_tlv_buf b = {0};
    cp_tlv_put_u8(&b, CP_TLV_STATE, 5);
    cp_tlv_put(&b, CP_TLV_ENCRYPTED, enc, enc_total);
    int rc = (b.p && b.n <= cap) ? (memcpy(out, b.p, b.n), (int)b.n) : -1;
    cp_tlv_free(&b);
    return rc;
}

int cp_srp_m6(cp_srp *s, const uint8_t *m6, size_t m6_len) {
    if (cp_tlv_get_u8(m6, m6_len, CP_TLV_ERROR, 0) != 0) return -2;
    if (cp_tlv_get_u8(m6, m6_len, CP_TLV_STATE, -1) != 6) return -1;
    uint8_t blob[512];
    int bl = cp_tlv_get(m6, m6_len, CP_TLV_ENCRYPTED, blob, sizeof blob);
    if (bl < 16) return -1;
    uint8_t inner[512]; size_t ct = (size_t)bl - 16;
    if (cp_aead64_open(inner, s->encrypt_key, (const uint8_t *)"PS-Msg06", NULL, 0, blob, ct, blob + ct) != 0) return -3;

    char car_id[64] = {0};
    int idl = cp_tlv_get(inner, ct, CP_TLV_IDENTIFIER, (uint8_t *)car_id, sizeof car_id - 1);
    uint8_t car_ltpk[32], car_sig[64];
    if (idl < 0) return -1;
    if (cp_tlv_get(inner, ct, CP_TLV_PUBLIC_KEY, car_ltpk, 32) != 32) return -1;
    if (cp_tlv_get(inner, ct, CP_TLV_SIGNATURE, car_sig, 64) != 64) return -1;

    // Verify the car's signature over (accessory_x | car_id | car_ltpk).
    uint8_t acc_x[32];
    cp_hkdf_sha512(acc_x, 32, s->K, 64,
                   "Pair-Setup-Accessory-Sign-Salt", 30, "Pair-Setup-Accessory-Sign-Info", 30);
    uint8_t msg[32 + 64 + 32]; size_t n = 0;
    memcpy(msg+n, acc_x, 32); n += 32;
    memcpy(msg+n, car_id, (size_t)idl); n += (size_t)idl;
    memcpy(msg+n, car_ltpk, 32); n += 32;
    if (cp_ed25519_verify(car_sig, car_ltpk, msg, n) != 0) return -4;

    memcpy(s->car_ltpk, car_ltpk, 32);
    memcpy(s->car_id, car_id, sizeof s->car_id);
    s->have_car_ltpk = 1;
    return 0;
}

void cp_srp_into_pair(const cp_srp *s, cp_pair *p) {
    if (s->have_car_ltpk) { memcpy(p->car_ltpk, s->car_ltpk, 32); p->have_car_ltpk = 1; }
}
