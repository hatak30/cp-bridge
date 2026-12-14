#include "cp_screen.h"

#include "cp_crypto.h"
#include "cp_plist.h"

#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/uio.h>
#include <errno.h>

#ifndef MSG_NOSIGNAL   // macOS (desk builds): no such flag
#define MSG_NOSIGNAL 0
#endif
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

// Session clock (see cp_screen.h). The box's timing packets read 2208988800 + ~1 s and its frame headers
// ~4 s: one monotonic clock starting near zero, with the NTP epoch added only on the timing channel.
static struct timespec clock_base;
static pthread_once_t clock_once = PTHREAD_ONCE_INIT;
static void clock_init(void) { clock_gettime(CLOCK_MONOTONIC, &clock_base); }

uint64_t cp_clock_now(void) {
    pthread_once(&clock_once, clock_init);   // the first caller fixes the origin
    struct timespec now; clock_gettime(CLOCK_MONOTONIC, &now);
    time_t s = now.tv_sec - clock_base.tv_sec;
    long ns = now.tv_nsec - clock_base.tv_nsec;
    if (ns < 0) { s -= 1; ns += 1000000000L; }
    uint64_t frac = ((uint64_t)ns << 32) / 1000000000ULL;
    return ((uint64_t)s << 32) | (frac & 0xFFFFFFFF);
}
uint64_t cp_clock_ntp(void) { return cp_clock_now() + (2208988800ULL << 32); }

static uint64_t cp_screen_clock(void) { return cp_clock_now(); }

void cp_screen_init(cp_screen *s, const cp_pair *pair) {
    memset(s, 0, sizeof *s);
    s->pair = pair;
    s->fd = -1;
}

void cp_screen_set_display(cp_screen *s, int w, int h, const char *uuid) {
    s->width = w; s->height = h;
    strncpy(s->uuid, uuid ? uuid : "", sizeof s->uuid - 1);
}

uint8_t *cp_screen_setup_body(cp_screen *s, size_t *len) {
    s->stream_id = 542165359262875319ULL;       // the box's fixed MainScreen streamConnectionID
    cp_val *root = cp_dict();
    cp_val *streams = cp_array();
    cp_val *st = cp_dict();
    cp_dict_set(st, "latencyMs", cp_int(75));
    cp_dict_set(st, "uuid", cp_str(s->uuid));
    cp_val *ts = cp_array();
    const char *names[] = { "SubSu", "BePxT", "AfPxT", "BefEn", "EmEnc" };
    for (int i = 0; i < 5; i++) { cp_val *d = cp_dict(); cp_dict_set(d, "name", cp_str(names[i])); cp_array_add(ts, d); }
    cp_dict_set(st, "timestampInfo", ts);
    cp_dict_set(st, "type", cp_int(110));
    cp_dict_set(st, "streamConnectionID", cp_int((int64_t)s->stream_id));
    cp_array_add(streams, st);
    cp_dict_set(root, "streams", streams);
    uint8_t *body = cp_plist_write(root, len);
    cp_free(root);
    return body;
}

int cp_screen_open(cp_screen *s, const char *car_host, int data_port) {
    // Output key: HKDF(shared, "DataStream-Salt"<decimal id>, "DataStream-Output-Encryption-Key").
    char salt[48];
    int sl = snprintf(salt, sizeof salt, "DataStream-Salt%llu", (unsigned long long)s->stream_id);
    cp_hkdf_sha512(s->out_key, 32, cp_pair_shared(s->pair), 32,
                   salt, (size_t)sl, "DataStream-Output-Encryption-Key", 32);

    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    struct sockaddr_in a; memset(&a, 0, sizeof a);
    a.sin_family = AF_INET; a.sin_port = htons((uint16_t)data_port);
    inet_pton(AF_INET, car_host, &a.sin_addr);
    int one = 1; setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
    if (connect(fd, (struct sockaddr *)&a, sizeof a) != 0) { close(fd); return -1; }
    s->fd = fd;
    s->nonce = 0;
    s->avcc_sent = 0;
    return 0;
}

static int write_all(int fd, const uint8_t *p, size_t n) {
    while (n) { ssize_t w = send(fd, p, n, MSG_NOSIGNAL); if (w <= 0) return -1; p += w; n -= (size_t)w; }
    return 0;
}

// Find the next 4-byte start code (00 00 00 01) at or after `from`; returns its offset or -1.
static long next_start(const uint8_t *p, size_t n, size_t from) {
    for (size_t i = from; i + 4 <= n; i++)
        if (p[i] == 0 && p[i+1] == 0 && p[i+2] == 0 && p[i+3] == 1) return (long)i;
    return -1;
}

// Build the avcC from "00000001 SPS 00000001 PPS".
static int build_avcc(const uint8_t *in, size_t n, uint8_t *out, size_t *out_len) {
    long s1 = next_start(in, n, 0);
    if (s1 != 0) return -1;
    long s2 = next_start(in, n, 4);
    if (s2 < 0) return -1;
    const uint8_t *sps = in + 4; size_t sps_len = (size_t)s2 - 4;
    const uint8_t *pps = in + s2 + 4; size_t pps_len = n - (size_t)s2 - 4;
    if (sps_len < 4 || (sps[0] & 0x1F) != 7 || (pps[0] & 0x1F) != 8) return -1;
    size_t o = 0;
    out[o++] = 1; out[o++] = sps[1]; out[o++] = sps[2]; out[o++] = sps[3];
    out[o++] = 0xFF; out[o++] = 0xE1;
    out[o++] = (uint8_t)(sps_len >> 8); out[o++] = (uint8_t)sps_len;
    memcpy(out + o, sps, sps_len); o += sps_len;
    out[o++] = 1;
    out[o++] = (uint8_t)(pps_len >> 8); out[o++] = (uint8_t)pps_len;
    memcpy(out + o, pps, pps_len); o += pps_len;
    *out_len = o;
    return 0;
}

// Convert an Annex-B access unit to length-prefixed NALs (4-byte big-endian length per NAL).
static size_t annexb_to_lp(const uint8_t *in, size_t n, uint8_t *out, size_t out_cap) {
    size_t o = 0;
    long start = next_start(in, n, 0);
    if (start < 0) return 0;
    while (start >= 0) {
        size_t nal_off = (size_t)start + 4;
        long nxt = next_start(in, n, nal_off);
        size_t nal_len = (nxt < 0 ? n : (size_t)nxt) - nal_off;
        if (o + 4 + nal_len > out_cap) break;
        out[o++] = (uint8_t)(nal_len >> 24); out[o++] = (uint8_t)(nal_len >> 16);
        out[o++] = (uint8_t)(nal_len >> 8);  out[o++] = (uint8_t)nal_len;
        memcpy(out + o, in + nal_off, nal_len); o += nal_len;
        start = nxt;
    }
    return o;
}

static void put_u32le(uint8_t *p, uint32_t v) { p[0]=v; p[1]=v>>8; p[2]=v>>16; p[3]=v>>24; }

int cp_screen_send(cp_screen *s, const uint8_t *annex_b, size_t n, int is_config) {
    if (s->fd < 0) return -1;
    uint8_t header[128];

    if (is_config) {
        uint8_t avcc[1024]; size_t avcc_len;
        if (build_avcc(annex_b, n, avcc, &avcc_len) != 0) return -2;
        memset(header, 0, sizeof header);
        put_u32le(header, (uint32_t)avcc_len);     // bodySize
        header[4] = 1;                              // opcode 1 (codec config)
        header[6] = 0x02;                           // latched flag
        float w = (float)s->width, h = (float)s->height;
        memcpy(header + 16, &w, 4); memcpy(header + 20, &h, 4);   // width, height
        memcpy(header + 40, &w, 4); memcpy(header + 44, &h, 4);   // view width, view height (origin 0)
        if (write_all(s->fd, header, 128) != 0) return -1;
        if (write_all(s->fd, avcc, avcc_len) != 0) return -1;
        s->avcc_sent = 1;
        return 0;
    }

    if (!s->avcc_sent) return -3;
    static uint8_t lp[CP_SCREEN_MAX_AU];
    size_t pt = annexb_to_lp(annex_b, n, lp, sizeof lp);
    if (pt == 0) return -4;

    memset(header, 0, sizeof header);
    put_u32le(header, (uint32_t)(pt + 16));        // bodySize = plaintext + tag
    header[4] = 0;                                 // opcode 0 (frame)
    uint64_t ts = cp_screen_clock();
    for (int i = 0; i < 8; i++) header[8 + i] = (uint8_t)(ts >> (8 * i));   // little-endian timestamp

    static uint8_t ctbuf[CP_SCREEN_MAX_AU]; uint8_t tag[16];
    uint8_t nonce[8]; for (int i = 0; i < 8; i++) nonce[i] = (uint8_t)(s->nonce >> (8 * i));
    cp_aead64_seal(ctbuf, tag, s->out_key, nonce, header, 128, lp, pt);
    s->nonce++;

    // One write for header + frame + tag (three made three TCP segments per frame on the car's Wi-Fi).
    struct iovec v[3] = { { header, 128 }, { ctbuf, pt }, { tag, 16 } };
    size_t left = 128 + pt + 16;
    struct msghdr mh; memset(&mh, 0, sizeof mh); mh.msg_iov = v; mh.msg_iovlen = 3;
    while (left) {
        ssize_t w = sendmsg(s->fd, &mh, MSG_NOSIGNAL);
        if (w < 0 && errno == EINTR) continue;
        if (w <= 0) return -1;
        left -= (size_t)w;
        while (w > 0 && mh.msg_iovlen) {   // advance past what went out
            if ((size_t)w >= mh.msg_iov[0].iov_len) { w -= (ssize_t)mh.msg_iov[0].iov_len; mh.msg_iov++; mh.msg_iovlen--; }
            else { mh.msg_iov[0].iov_base = (uint8_t *)mh.msg_iov[0].iov_base + w; mh.msg_iov[0].iov_len -= (size_t)w; w = 0; }
        }
    }
    return 0;
}

void cp_screen_close(cp_screen *s) {
    if (s->fd >= 0) close(s->fd);
    s->fd = -1;
}
