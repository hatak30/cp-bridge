#include "cp_plist.h"

#include <stdlib.h>
#include <string.h>

// ================================================================ build

static cp_val *vnew(cp_vtype t) {
    cp_val *v = (cp_val *)calloc(1, sizeof *v);
    if (v) v->type = t;
    return v;
}

cp_val *cp_bool(int b) { cp_val *v = vnew(CP_V_BOOL); if (v) v->u.b = !!b; return v; }
cp_val *cp_int(int64_t x) { cp_val *v = vnew(CP_V_INT); if (v) v->u.i = x; return v; }
cp_val *cp_real(double r) { cp_val *v = vnew(CP_V_REAL); if (v) v->u.r = r; return v; }

cp_val *cp_str(const char *s) {
    cp_val *v = vnew(CP_V_STR);
    if (!v) return NULL;
    size_t n = s ? strlen(s) : 0;
    v->u.s.p = (char *)malloc(n + 1);
    if (!v->u.s.p) { free(v); return NULL; }
    if (n) memcpy(v->u.s.p, s, n);
    v->u.s.p[n] = 0;
    v->u.s.n = n;
    return v;
}

cp_val *cp_data(const uint8_t *p, size_t n) {
    cp_val *v = vnew(CP_V_DATA);
    if (!v) return NULL;
    v->u.d.p = (uint8_t *)malloc(n ? n : 1);
    if (!v->u.d.p) { free(v); return NULL; }
    if (n) memcpy(v->u.d.p, p, n);
    v->u.d.n = n;
    return v;
}

cp_val *cp_array(void) { return vnew(CP_V_ARRAY); }
cp_val *cp_dict(void)  { return vnew(CP_V_DICT); }

void cp_array_add(cp_val *a, cp_val *v) {
    if (!a || a->type != CP_V_ARRAY || !v) { cp_free(v); return; }
    cp_val **n = (cp_val **)realloc(a->u.arr.items, (a->u.arr.n + 1) * sizeof *n);
    if (!n) { cp_free(v); return; }
    a->u.arr.items = n;
    a->u.arr.items[a->u.arr.n++] = v;
}

void cp_dict_set(cp_val *d, const char *key, cp_val *v) {
    if (!d || d->type != CP_V_DICT || !key || !v) { cp_free(v); return; }
    char **nk = (char **)realloc(d->u.dict.keys, (d->u.dict.n + 1) * sizeof *nk);
    if (!nk) { cp_free(v); return; }
    d->u.dict.keys = nk;
    cp_val **nv = (cp_val **)realloc(d->u.dict.vals, (d->u.dict.n + 1) * sizeof *nv);
    if (!nv) { cp_free(v); return; }
    d->u.dict.vals = nv;
    d->u.dict.keys[d->u.dict.n] = strdup(key);
    d->u.dict.vals[d->u.dict.n] = v;
    d->u.dict.n++;
}

void cp_free(cp_val *v) {
    if (!v) return;
    switch (v->type) {
        case CP_V_STR:  free(v->u.s.p); break;
        case CP_V_DATA: free(v->u.d.p); break;
        case CP_V_ARRAY:
            for (size_t i = 0; i < v->u.arr.n; i++) cp_free(v->u.arr.items[i]);
            free(v->u.arr.items);
            break;
        case CP_V_DICT:
            for (size_t i = 0; i < v->u.dict.n; i++) { free(v->u.dict.keys[i]); cp_free(v->u.dict.vals[i]); }
            free(v->u.dict.keys);
            free(v->u.dict.vals);
            break;
        default: break;
    }
    free(v);
}

// ================================================================ read accessors

cp_val *cp_dict_get(const cp_val *d, const char *key) {
    if (!d || d->type != CP_V_DICT || !key) return NULL;
    for (size_t i = 0; i < d->u.dict.n; i++)
        if (strcmp(d->u.dict.keys[i], key) == 0) return d->u.dict.vals[i];
    return NULL;
}

const char *cp_str_get(const cp_val *d, const char *key, const char *dflt) {
    cp_val *v = cp_dict_get(d, key);
    return (v && v->type == CP_V_STR) ? v->u.s.p : dflt;
}

int64_t cp_int_get(const cp_val *d, const char *key, int64_t dflt) {
    cp_val *v = cp_dict_get(d, key);
    if (!v) return dflt;
    if (v->type == CP_V_INT)  return v->u.i;
    if (v->type == CP_V_BOOL) return v->u.b;
    if (v->type == CP_V_REAL) return (int64_t)v->u.r;
    return dflt;
}

int cp_bool_get(const cp_val *d, const char *key, int dflt) {
    cp_val *v = cp_dict_get(d, key);
    if (!v) return dflt;
    if (v->type == CP_V_BOOL) return v->u.b;
    if (v->type == CP_V_INT)  return v->u.i != 0;
    return dflt;
}

// ================================================================ serialize

typedef struct {
    int      kind;        // cp_vtype; strings serve as dict keys too
    uint8_t *enc;         // leaf: fully-encoded bytes
    size_t   enc_len;
    size_t  *refs;        // container: child object indices (dict = n keys then n vals)
    size_t   nrefs;
} obj_t;

typedef struct { obj_t *o; size_t n, cap; int err; } flat_t;

static size_t flat_reserve(flat_t *f) {
    if (f->n == f->cap) {
        size_t nc = f->cap ? f->cap * 2 : 16;
        obj_t *no = (obj_t *)realloc(f->o, nc * sizeof *no);
        if (!no) { f->err = 1; return 0; }
        f->o = no;
        f->cap = nc;
    }
    size_t idx = f->n++;
    memset(&f->o[idx], 0, sizeof(obj_t));
    return idx;
}

// A growable byte buffer.
typedef struct { uint8_t *p; size_t n, cap; } buf_t;
static void bput(buf_t *b, const void *p, size_t n) {
    if (b->n + n > b->cap) {
        size_t nc = b->cap ? b->cap : 64;
        while (nc < b->n + n) nc *= 2;
        uint8_t *np = (uint8_t *)realloc(b->p, nc);
        if (!np) return;        // caller checks final length against expectation implicitly
        b->p = np;
        b->cap = nc;
    }
    memcpy(b->p + b->n, p, n);
    b->n += n;
}
static void bbyte(buf_t *b, uint8_t x) { bput(b, &x, 1); }

// Encode an integer object (marker 0x1X + big-endian bytes).
static void enc_int(buf_t *b, int64_t v) {
    if (v >= 0 && v <= 0xFF)            { bbyte(b, 0x10); uint8_t x = (uint8_t)v; bput(b, &x, 1); }
    else if (v >= 0 && v <= 0xFFFF)     { bbyte(b, 0x11); uint8_t t[2]; t[0]=v>>8; t[1]=v; bput(b,t,2); }
    else if (v >= 0 && v <= 0xFFFFFFFFLL){ bbyte(b, 0x12); uint8_t t[4]; for(int i=0;i<4;i++) t[i]=v>>(8*(3-i)); bput(b,t,4); }
    else { bbyte(b, 0x13); uint8_t t[8]; for(int i=0;i<8;i++) t[i]=(uint8_t)(v>>(8*(7-i))); bput(b,t,8); }
}

// marker high nibble + count, with the 0xF extension for count >= 15.
static void enc_marker(buf_t *b, uint8_t hi, size_t count) {
    if (count < 15) bbyte(b, (uint8_t)((hi << 4) | count));
    else { bbyte(b, (uint8_t)((hi << 4) | 0x0F)); enc_int(b, (int64_t)count); }
}

static uint8_t *leaf_bytes(const cp_val *v, size_t *out) {
    buf_t b = {0};
    switch (v->type) {
        case CP_V_BOOL: bbyte(&b, v->u.b ? 0x09 : 0x08); break;
        case CP_V_INT:  enc_int(&b, v->u.i); break;
        case CP_V_REAL: {
            bbyte(&b, 0x23);
            uint64_t bits; double d = v->u.r; memcpy(&bits, &d, 8);
            uint8_t t[8]; for (int i = 0; i < 8; i++) t[i] = (uint8_t)(bits >> (8 * (7 - i)));
            bput(&b, t, 8);
            break;
        }
        case CP_V_DATA: enc_marker(&b, 0x4, v->u.d.n); bput(&b, v->u.d.p, v->u.d.n); break;
        case CP_V_STR: {
            int ascii = 1;
            for (size_t i = 0; i < v->u.s.n; i++) if ((uint8_t)v->u.s.p[i] >= 0x80) { ascii = 0; break; }
            if (ascii) { enc_marker(&b, 0x5, v->u.s.n); bput(&b, v->u.s.p, v->u.s.n); }
            else {
                // UTF-8 -> UTF-16BE (handles the BMP; CarPlay strings are ASCII in practice).
                size_t units = 0; for (size_t i = 0; i < v->u.s.n; ) { uint8_t c = v->u.s.p[i];
                    i += c < 0x80 ? 1 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : 4; units++; }
                enc_marker(&b, 0x6, units);
                for (size_t i = 0; i < v->u.s.n; ) {
                    uint8_t c = v->u.s.p[i]; uint32_t cp;
                    if (c < 0x80) { cp = c; i += 1; }
                    else if (c < 0xE0) { cp = ((c & 0x1F) << 6) | (v->u.s.p[i+1] & 0x3F); i += 2; }
                    else if (c < 0xF0) { cp = ((c & 0x0F) << 12) | ((v->u.s.p[i+1] & 0x3F) << 6) | (v->u.s.p[i+2] & 0x3F); i += 3; }
                    else { cp = '?'; i += 4; }
                    uint8_t t[2] = { (uint8_t)(cp >> 8), (uint8_t)cp }; bput(&b, t, 2);
                }
            }
            break;
        }
        default: break;
    }
    *out = b.n;
    return b.p;
}

// Flatten the tree; the root becomes object 0. Returns the object's index, or (size_t)-1 on error.
static size_t flatten(flat_t *f, const cp_val *v) {
    if (f->err || !v) { f->err = 1; return (size_t)-1; }
    if (v->type == CP_V_ARRAY) {
        size_t idx = flat_reserve(f);
        if (f->err) return (size_t)-1;
        size_t n = v->u.arr.n;
        size_t *refs = (size_t *)calloc(n ? n : 1, sizeof(size_t));
        for (size_t i = 0; i < n; i++) {
            size_t ci = flatten(f, v->u.arr.items[i]);
            if (f->err) { free(refs); return (size_t)-1; }
            refs[i] = ci;
        }
        f->o[idx].kind = CP_V_ARRAY; f->o[idx].refs = refs; f->o[idx].nrefs = n;
        return idx;
    }
    if (v->type == CP_V_DICT) {
        size_t idx = flat_reserve(f);
        if (f->err) return (size_t)-1;
        size_t n = v->u.dict.n;
        size_t *refs = (size_t *)calloc(2 * (n ? n : 1), sizeof(size_t));
        for (size_t i = 0; i < n; i++) {    // keys first
            cp_val *k = cp_str(v->u.dict.keys[i]);
            size_t ki = flatten(f, k);
            cp_free(k);
            if (f->err) { free(refs); return (size_t)-1; }
            refs[i] = ki;
        }
        for (size_t i = 0; i < n; i++) {    // then values
            size_t vi = flatten(f, v->u.dict.vals[i]);
            if (f->err) { free(refs); return (size_t)-1; }
            refs[n + i] = vi;
        }
        f->o[idx].kind = CP_V_DICT; f->o[idx].refs = refs; f->o[idx].nrefs = 2 * n;
        return idx;
    }
    // leaf — deduplicate identical leaves (as CoreFoundation does) so, e.g., the repeated "name" key in
    // an array of like dicts becomes one object. Some strict CFLite parsers reject the non-shared form.
    size_t len = 0;
    uint8_t *enc = leaf_bytes(v, &len);
    for (size_t k = 0; k < f->n; k++) {
        if (f->o[k].enc && f->o[k].enc_len == len && memcmp(f->o[k].enc, enc, len) == 0) {
            free(enc);
            return k;
        }
    }
    size_t idx = flat_reserve(f);
    if (f->err) { free(enc); return (size_t)-1; }
    f->o[idx].kind = v->type; f->o[idx].enc = enc; f->o[idx].enc_len = len;
    return idx;
}

static void put_be(buf_t *b, uint64_t v, int size) {
    uint8_t t[8];
    for (int i = 0; i < size; i++) t[i] = (uint8_t)(v >> (8 * (size - 1 - i)));
    bput(b, t, size);
}

uint8_t *cp_plist_write(const cp_val *root, size_t *out_len) {
    flat_t f = {0};
    flatten(&f, root);
    if (f.err) { for (size_t i = 0; i < f.n; i++) { free(f.o[i].enc); free(f.o[i].refs); } free(f.o); return NULL; }

    size_t nobj = f.n;
    int ref_size = nobj <= 0xFF ? 1 : nobj <= 0xFFFF ? 2 : 4;

    buf_t body = {0};
    bput(&body, "bplist00", 8);
    size_t *offsets = (size_t *)calloc(nobj ? nobj : 1, sizeof(size_t));
    for (size_t i = 0; i < nobj; i++) {
        offsets[i] = body.n;
        obj_t *o = &f.o[i];
        if (o->kind == CP_V_ARRAY || o->kind == CP_V_DICT) {
            uint8_t hi = o->kind == CP_V_ARRAY ? 0xA : 0xD;
            size_t count = o->kind == CP_V_ARRAY ? o->nrefs : o->nrefs / 2;
            enc_marker(&body, hi, count);
            for (size_t r = 0; r < o->nrefs; r++) put_be(&body, o->refs[r], ref_size);
        } else {
            bput(&body, o->enc, o->enc_len);
        }
    }

    size_t table_off = body.n;
    int off_size = table_off <= 0xFF ? 1 : table_off <= 0xFFFF ? 2 : table_off <= 0xFFFFFF ? 3 : 4;
    for (size_t i = 0; i < nobj; i++) put_be(&body, offsets[i], off_size);

    uint8_t trailer[32] = {0};
    trailer[6] = (uint8_t)off_size;
    trailer[7] = (uint8_t)ref_size;
    for (int i = 0; i < 8; i++) trailer[8 + i]  = (uint8_t)((uint64_t)nobj     >> (8 * (7 - i)));
    // top object index = 0 (bytes 16..23 already zero)
    for (int i = 0; i < 8; i++) trailer[24 + i] = (uint8_t)((uint64_t)table_off >> (8 * (7 - i)));
    bput(&body, trailer, 32);

    free(offsets);
    for (size_t i = 0; i < f.n; i++) { free(f.o[i].enc); free(f.o[i].refs); }
    free(f.o);

    *out_len = body.n;
    return body.p;
}

// ================================================================ parse

typedef struct {
    const uint8_t *buf;
    size_t len;
    size_t table_off;
    int off_size, ref_size;
    size_t nobj;
    int depth;
    size_t budget;   // objects still allowed: shared references can't blow a tiny plist up exponentially
} pctx;

// n elements of k bytes starting at p fit before the offset table (no overflow for a hostile n).
static int fits(const pctx *c, size_t p, size_t n, size_t k) {
    return p <= c->table_off && n <= (c->table_off - p) / k;
}

static uint64_t rd_be(const uint8_t *p, int size) {
    uint64_t v = 0;
    for (int i = 0; i < size; i++) v = (v << 8) | p[i];
    return v;
}

// Offset of object `idx` from the offset table.
static int obj_offset(pctx *c, size_t idx, size_t *off) {
    if (idx >= c->nobj) return -1;
    size_t pos = c->table_off + idx * (size_t)c->off_size;
    if (pos + c->off_size > c->len) return -1;
    *off = (size_t)rd_be(c->buf + pos, c->off_size);
    return *off < c->table_off ? 0 : -1;
}

// Read a marker's element count. On entry *p points at the marker byte; on exit at the payload.
static int rd_count(pctx *c, size_t *p, size_t *count) {
    if (*p >= c->len) return -1;
    uint8_t lo = c->buf[*p] & 0x0F;
    (*p)++;
    if (lo != 0x0F) { *count = lo; return 0; }
    if (*p >= c->len) return -1;
    uint8_t m = c->buf[*p];
    if ((m & 0xF0) != 0x10) return -1;
    if ((m & 0x0F) > 3) return -1;   // counts are 1..8 bytes
    int nb = 1 << (m & 0x0F);
    (*p)++;
    if (*p + nb > c->len) return -1;
    *count = (size_t)rd_be(c->buf + *p, nb);
    *p += nb;
    return 0;
}

static cp_val *parse_obj(pctx *c, size_t idx);

static cp_val *parse_at(pctx *c, size_t off) {
    if (off >= c->table_off) return NULL;
    uint8_t marker = c->buf[off];
    uint8_t hi = marker >> 4, lo = marker & 0x0F;
    switch (hi) {
        case 0x0:
            if (marker == 0x08) return cp_bool(0);
            if (marker == 0x09) return cp_bool(1);
            if (marker == 0x00) return cp_bool(0);   // null -> false (unused by CarPlay)
            return NULL;
        case 0x1: {
            if (lo > 3) return NULL;   // ints are 1..8 bytes
            int nb = 1 << lo;
            if (off + 1 + nb > c->table_off) return NULL;
            int64_t v;
            if (nb == 8) v = (int64_t)rd_be(c->buf + off + 1, 8);
            else v = (int64_t)rd_be(c->buf + off + 1, nb);
            return cp_int(v);
        }
        case 0x2: {
            if (lo > 3) return NULL;
            int nb = 1 << lo;
            if (off + 1 + nb > c->table_off) return NULL;
            if (nb == 8) { uint64_t b = rd_be(c->buf + off + 1, 8); double d; memcpy(&d, &b, 8); return cp_real(d); }
            if (nb == 4) { uint32_t b = (uint32_t)rd_be(c->buf + off + 1, 4); float fl; memcpy(&fl, &b, 4); return cp_real(fl); }
            return NULL;
        }
        case 0x4: {
            size_t p = off, n;
            if (rd_count(c, &p, &n) != 0 || !fits(c, p, n, 1)) return NULL;
            return cp_data(c->buf + p, n);
        }
        case 0x5: {
            size_t p = off, n;
            if (rd_count(c, &p, &n) != 0 || !fits(c, p, n, 1)) return NULL;
            cp_val *v = vnew(CP_V_STR);
            if (!v) return NULL;
            v->u.s.p = (char *)malloc(n + 1);
            if (!v->u.s.p) { free(v); return NULL; }
            memcpy(v->u.s.p, c->buf + p, n); v->u.s.p[n] = 0; v->u.s.n = n;
            return v;
        }
        case 0x6: {   // UTF-16BE -> UTF-8
            size_t p = off, n;
            if (rd_count(c, &p, &n) != 0 || !fits(c, p, n, 2)) return NULL;
            buf_t out = {0};
            for (size_t i = 0; i < n; i++) {
                uint32_t cpv = (c->buf[p + 2*i] << 8) | c->buf[p + 2*i + 1];
                if (cpv < 0x80) bbyte(&out, (uint8_t)cpv);
                else if (cpv < 0x800) { bbyte(&out, 0xC0 | (cpv >> 6)); bbyte(&out, 0x80 | (cpv & 0x3F)); }
                else { bbyte(&out, 0xE0 | (cpv >> 12)); bbyte(&out, 0x80 | ((cpv >> 6) & 0x3F)); bbyte(&out, 0x80 | (cpv & 0x3F)); }
            }
            cp_val *v = vnew(CP_V_STR);
            if (!v) { free(out.p); return NULL; }
            uint8_t z = 0; bput(&out, &z, 1);
            v->u.s.p = (char *)out.p; v->u.s.n = out.n - 1;
            return v;
        }
        case 0xA: {   // array
            size_t p = off, n;
            if (rd_count(c, &p, &n) != 0 || !fits(c, p, n, (size_t)c->ref_size)) return NULL;
            cp_val *arr = cp_array();
            if (!arr) return NULL;
            for (size_t i = 0; i < n; i++) {
                size_t ref = (size_t)rd_be(c->buf + p + i * c->ref_size, c->ref_size);
                cp_val *child = parse_obj(c, ref);
                if (!child) { cp_free(arr); return NULL; }
                cp_array_add(arr, child);
            }
            return arr;
        }
        case 0xD: {   // dict
            size_t p = off, n;
            if (rd_count(c, &p, &n) != 0 || !fits(c, p, n, 2 * (size_t)c->ref_size)) return NULL;
            cp_val *d = cp_dict();
            if (!d) return NULL;
            for (size_t i = 0; i < n; i++) {
                size_t kref = (size_t)rd_be(c->buf + p + i * c->ref_size, c->ref_size);
                size_t vref = (size_t)rd_be(c->buf + p + (n + i) * c->ref_size, c->ref_size);
                cp_val *kv = parse_obj(c, kref);
                cp_val *vv = parse_obj(c, vref);
                if (!kv || kv->type != CP_V_STR || !vv) { cp_free(kv); cp_free(vv); cp_free(d); return NULL; }
                cp_dict_set(d, kv->u.s.p, vv);
                cp_free(kv);
            }
            return d;
        }
        default: return NULL;
    }
}

static cp_val *parse_obj(pctx *c, size_t idx) {
    if (++c->depth > 32 || c->budget == 0) { c->depth--; return NULL; }
    c->budget--;
    size_t off;
    cp_val *v = obj_offset(c, idx, &off) == 0 ? parse_at(c, off) : NULL;
    c->depth--;
    return v;
}

cp_val *cp_plist_read(const uint8_t *data, size_t len) {
    if (!data || len < 8 + 32 || memcmp(data, "bplist00", 8) != 0) return NULL;
    const uint8_t *tr = data + len - 32;
    pctx c = {0};
    c.buf = data; c.len = len;
    c.off_size = tr[6];
    c.ref_size = tr[7];
    c.nobj = (size_t)rd_be(tr + 8, 8);
    size_t top = (size_t)rd_be(tr + 16, 8);
    c.table_off = (size_t)rd_be(tr + 24, 8);
    if (c.off_size < 1 || c.off_size > 8 || c.ref_size < 1 || c.ref_size > 8) return NULL;
    if (c.table_off < 8 || c.table_off > len - 32) return NULL;
    if (c.nobj == 0 || c.nobj > (len - 32 - c.table_off) / (size_t)c.off_size) return NULL;
    c.budget = 4 * c.nobj + 64;   // a real plist visits each object about once
    if (top >= c.nobj) return NULL;
    return parse_obj(&c, top);
}
