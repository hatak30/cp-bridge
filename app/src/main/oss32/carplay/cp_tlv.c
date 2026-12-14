#include "cp_tlv.h"

#include <stdlib.h>
#include <string.h>

void cp_tlv_put(cp_tlv_buf *b, uint8_t type, const uint8_t *val, size_t len) {
    // Each fragment carries at most 255 bytes; an empty value is one zero-length record.
    size_t off = 0;
    do {
        size_t chunk = len - off;
        if (chunk > 255) chunk = 255;
        size_t need = b->n + 2 + chunk;
        if (need > b->cap) {
            size_t nc = b->cap ? b->cap : 64;
            while (nc < need) nc *= 2;
            uint8_t *np = (uint8_t *)realloc(b->p, nc);
            if (!np) return;
            b->p = np; b->cap = nc;
        }
        b->p[b->n++] = type;
        b->p[b->n++] = (uint8_t)chunk;
        if (chunk) { memcpy(b->p + b->n, val + off, chunk); b->n += chunk; }
        off += chunk;
    } while (off < len);
}

void cp_tlv_put_u8(cp_tlv_buf *b, uint8_t type, uint8_t v) {
    cp_tlv_put(b, type, &v, 1);
}

void cp_tlv_free(cp_tlv_buf *b) {
    free(b->p);
    b->p = NULL; b->n = b->cap = 0;
}

int cp_tlv_get(const uint8_t *data, size_t len, uint8_t type, uint8_t *out, size_t cap) {
    size_t i = 0, written = 0;
    int found = 0;
    int in_run = 0;     // tracking whether we are mid-value for `type`, to stop at a gap
    while (i + 2 <= len) {
        uint8_t t = data[i], l = data[i + 1];
        if (i + 2 + l > len) break;
        if (t == type) {
            found = 1;
            in_run = 1;
            if (out) {
                size_t take = l;
                if (written + take > cap) take = cap - written;
                memcpy(out + written, data + i + 2, take);
                written += take;
            } else {
                written += l;
            }
            // A fragment shorter than 255 ends the value.
            if (l < 255) { i += 2 + l; break; }
        } else if (in_run) {
            // `type`'s value was a single run; a different type after it ends it.
            break;
        }
        i += 2 + l;
    }
    return found ? (int)written : -1;
}

int cp_tlv_get_u8(const uint8_t *data, size_t len, uint8_t type, int dflt) {
    uint8_t v;
    int n = cp_tlv_get(data, len, type, &v, 1);
    return n == 1 ? v : dflt;
}
