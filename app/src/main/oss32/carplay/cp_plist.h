// cp_plist.h — minimal Apple binary property list (bplist00) reader and writer.
//
// CarPlay carries every SETUP body, /info answer and /command as a bplist. This is a small DOM: build a
// tree of cp_val, serialize it; or parse bytes into a tree and read fields out. Only the types the
// protocol uses are supported: dict, array, string (ASCII/UTF-16), integer, real, bool, data.
// Not a general plist library; no UID, date, or set types.
#ifndef CP_PLIST_H
#define CP_PLIST_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef enum {
    CP_V_NULL = 0, CP_V_BOOL, CP_V_INT, CP_V_REAL, CP_V_STR, CP_V_DATA, CP_V_ARRAY, CP_V_DICT
} cp_vtype;

typedef struct cp_val cp_val;

struct cp_val {
    cp_vtype type;
    union {
        int        b;              // CP_V_BOOL
        int64_t    i;              // CP_V_INT
        double     r;              // CP_V_REAL
        struct { char   *p; size_t n; } s;   // CP_V_STR  (UTF-8, NUL-terminated at p[n])
        struct { uint8_t *p; size_t n; } d;  // CP_V_DATA
        struct { cp_val **items; size_t n; } arr;             // CP_V_ARRAY
        struct { char **keys; cp_val **vals; size_t n; } dict; // CP_V_DICT
    } u;
};

// ---- build (each returns a heap node owned by its parent once added) -----------------------------
cp_val *cp_bool(int b);
cp_val *cp_int(int64_t v);
cp_val *cp_real(double v);
cp_val *cp_str(const char *s);                 // copies
cp_val *cp_data(const uint8_t *p, size_t n);   // copies
cp_val *cp_array(void);
cp_val *cp_dict(void);
void    cp_array_add(cp_val *arr, cp_val *v);          // takes ownership of v
void    cp_dict_set(cp_val *dict, const char *key, cp_val *v);  // takes ownership of v
void    cp_free(cp_val *v);                            // frees the whole tree

// ---- read ----------------------------------------------------------------------------------------
cp_val     *cp_dict_get(const cp_val *dict, const char *key);  // NULL if absent / not a dict
const char *cp_str_get(const cp_val *dict, const char *key, const char *dflt);
int64_t     cp_int_get(const cp_val *dict, const char *key, int64_t dflt);
int         cp_bool_get(const cp_val *dict, const char *key, int dflt);

// ---- serialize / parse ---------------------------------------------------------------------------
// Serialize `root` to a bplist00. Returns malloc'd bytes (caller frees) and sets *out_len; NULL on error.
uint8_t *cp_plist_write(const cp_val *root, size_t *out_len);
// Parse a bplist00. Returns a tree (caller cp_free) or NULL on malformed input.
cp_val  *cp_plist_read(const uint8_t *data, size_t len);

#ifdef __cplusplus
}
#endif

#endif // CP_PLIST_H
