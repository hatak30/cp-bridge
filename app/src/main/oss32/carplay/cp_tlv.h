// cp_tlv.h — HomeKit TLV8, the type-length-value encoding pair-setup and pair-verify bodies use.
//
// Each record is [type:u8][len:u8][value:len]. A value longer than 255 is split into back-to-back
// records of the same type, 255 bytes then the remainder; the reader concatenates consecutive records
// that share a type. A separator record (type 0xFF, len 0) divides items and is skipped on read.
#ifndef CP_TLV_H
#define CP_TLV_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// HomeKit pairing TLV types.
enum {
    CP_TLV_METHOD      = 0x00,
    CP_TLV_IDENTIFIER  = 0x01,
    CP_TLV_SALT        = 0x02,
    CP_TLV_PUBLIC_KEY  = 0x03,
    CP_TLV_PROOF       = 0x04,
    CP_TLV_ENCRYPTED   = 0x05,
    CP_TLV_STATE       = 0x06,
    CP_TLV_ERROR       = 0x07,
    CP_TLV_SIGNATURE   = 0x0A,
    CP_TLV_FLAGS       = 0x11,
    CP_TLV_SEPARATOR   = 0xFF,
};

// ---- writer --------------------------------------------------------------------------------------
typedef struct { uint8_t *p; size_t n, cap; } cp_tlv_buf;

void cp_tlv_put(cp_tlv_buf *b, uint8_t type, const uint8_t *val, size_t len);
void cp_tlv_put_u8(cp_tlv_buf *b, uint8_t type, uint8_t v);
void cp_tlv_free(cp_tlv_buf *b);

// ---- reader --------------------------------------------------------------------------------------
// Find the value for `type`, concatenating fragments. Returns bytes written to `out` (up to `cap`), or
// -1 if the type is absent. Pass out=NULL to query the total length.
int  cp_tlv_get(const uint8_t *data, size_t len, uint8_t type, uint8_t *out, size_t cap);
// Convenience: the first byte of a single-byte record (state/error), or `dflt` if absent.
int  cp_tlv_get_u8(const uint8_t *data, size_t len, uint8_t type, int dflt);

#ifdef __cplusplus
}
#endif

#endif // CP_TLV_H
