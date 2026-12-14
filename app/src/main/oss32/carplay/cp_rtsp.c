#include "cp_rtsp.h"
#include "cp_frame.h"

#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>
#include <stdarg.h>

#ifndef MSG_NOSIGNAL   // macOS (desk builds): no such flag
#define MSG_NOSIGNAL 0
#endif

// One waiter per outstanding request in the armed (full-duplex) mode. The sender appends it to the FIFO
// under wr_mx in send order; the reader thread pops the head when a response arrives and wakes it. RTSP
// responses on one connection come back in request order, so FIFO order == CSeq order.
struct waiter {
    struct waiter *next;
    int            done;
    int            rc;           // 0 ok, -1 failed
    int            cseq;         // the request's CSeq: the response is matched by it, not by order
    cp_rtsp_resp   resp;         // filled by the reader (ownership of resp.body passes to the sender)
    struct timespec enq;         // when enqueued (for the idle-timeout watchdog)
    pthread_cond_t cv;
};

struct cp_rtsp {
    int      fd;
    cp_rtsp_log_cb log; void *log_ctx;   // diagnostics (stderr if unset: in-process, stderr goes nowhere)
    int      armed;
    uint8_t  tx_key[32], rx_key[32];
    uint64_t tx_ctr, rx_ctr;
    int      cseq;

    uint8_t *raw;   size_t raw_n, raw_cap;     // ciphertext bytes read but not yet opened (armed mode)
    uint8_t *plain; size_t plain_n, plain_cap; // decrypted (or plaintext) bytes awaiting HTTP parse

    // Full-duplex layer (armed). Lets a slow request (e.g. the screen SETUP the car withholds until the
    // iAP2 link is serviced) stay outstanding while other requests (the iAP2 ACKs the car is waiting for)
    // are sent and answered — the single serialized request/response model deadlocks that exchange.
    int             duplex;      // reader thread running
    int             shutting;    // close requested
    int             dead;        // connection failed; new requests fail fast
    pthread_t       reader;
    pthread_mutex_t wr_mx;       // serialize writes + FIFO append (keeps send order == FIFO order)
    pthread_mutex_t q_mx;        // protects the waiter FIFO and all cv signaling
    struct waiter  *q_head, *q_tail;
    cp_rtsp_request_cb on_request;   // car -> phone requests arriving on control
    void           *on_request_ctx;
};

static int buf_push(uint8_t **p, size_t *n, size_t *cap, const uint8_t *src, size_t len) {
    if (*n + len > *cap) {
        size_t nc = *cap ? *cap : 4096;
        while (nc < *n + len) nc *= 2;
        uint8_t *np = (uint8_t *)realloc(*p, nc);
        if (!np) return -1;
        *p = np; *cap = nc;
    }
    memcpy(*p + *n, src, len);
    *n += len;
    return 0;
}

cp_rtsp *cp_rtsp_connect(const char *host, uint16_t port) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return NULL;
    struct sockaddr_in a;
    memset(&a, 0, sizeof a);
    a.sin_family = AF_INET;
    a.sin_port = htons(port);
    if (inet_pton(AF_INET, host, &a.sin_addr) != 1) { close(fd); return NULL; }
    struct timeval tv = { 6, 0 };
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
    if (connect(fd, (struct sockaddr *)&a, sizeof a) != 0) { close(fd); return NULL; }
    cp_rtsp *r = (cp_rtsp *)calloc(1, sizeof *r);
    if (!r) { close(fd); return NULL; }
    r->fd = fd;
    pthread_mutex_init(&r->wr_mx, NULL);
    pthread_mutex_init(&r->q_mx, NULL);
    return r;
}

static void *reader_loop(void *arg);

void cp_rtsp_close(cp_rtsp *r) {
    if (!r) return;
    if (r->duplex) {
        pthread_mutex_lock(&r->q_mx);
        r->shutting = 1;
        pthread_mutex_unlock(&r->q_mx);
        if (r->fd >= 0) shutdown(r->fd, SHUT_RDWR);
        pthread_join(r->reader, NULL);
    }
    if (r->fd >= 0) close(r->fd);
    pthread_mutex_destroy(&r->wr_mx);
    pthread_mutex_destroy(&r->q_mx);
    free(r->raw); free(r->plain);
    free(r);
}

void cp_rtsp_arm(cp_rtsp *r, const uint8_t tx_key[32], const uint8_t rx_key[32]) {
    memcpy(r->tx_key, tx_key, 32);
    memcpy(r->rx_key, rx_key, 32);
    r->tx_ctr = r->rx_ctr = 0;
    r->armed = 1;
    // Go full-duplex: a 1s recv timeout lets the reader poll the shutdown flag and the request watchdog.
    struct timeval tv = { 1, 0 };
    setsockopt(r->fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    r->duplex = 1;
    if (pthread_create(&r->reader, NULL, reader_loop, r) != 0) { r->duplex = 0; }
}

int cp_rtsp_fd(cp_rtsp *r) { return r ? r->fd : -1; }

static void fail_all_waiters(cp_rtsp *r);   // defined below (q_mx held by caller)

void cp_rtsp_set_logger(cp_rtsp *r, cp_rtsp_log_cb cb, void *ctx) { if (r) { r->log = cb; r->log_ctx = ctx; } }

static void rlog(cp_rtsp *r, const char *fmt, ...) {
    char line[512];
    va_list ap; va_start(ap, fmt); vsnprintf(line, sizeof line, fmt, ap); va_end(ap);
    if (r && r->log) r->log(r->log_ctx, line); else fprintf(stderr, "%s\n", line);
}

void cp_rtsp_set_request_handler(cp_rtsp *r, cp_rtsp_request_cb cb, void *ctx) {
    if (!r) return;
    pthread_mutex_lock(&r->q_mx); r->on_request = cb; r->on_request_ctx = ctx; pthread_mutex_unlock(&r->q_mx);
}

int cp_rtsp_dead(cp_rtsp *r) {
    if (!r) return 1;
    pthread_mutex_lock(&r->q_mx);
    int d = r->dead;
    pthread_mutex_unlock(&r->q_mx);
    return d;
}

void cp_rtsp_fail(cp_rtsp *r) {
    if (!r) return;
    pthread_mutex_lock(&r->q_mx);
    fail_all_waiters(r);
    pthread_mutex_unlock(&r->q_mx);
}

static int send_all(int fd, const uint8_t *p, size_t n) {
    while (n) {
        ssize_t w = send(fd, p, n, MSG_NOSIGNAL);
        if (w <= 0) return -1;
        p += w; n -= (size_t)w;
    }
    return 0;
}

// Send `plain` on the connection, sealing into frames if armed. Caller holds wr_mx in duplex mode.
static int send_plain(cp_rtsp *r, const uint8_t *plain, size_t n) {
    if (!r->armed) return send_all(r->fd, plain, n);
    cp_frame_buf fb = {0};
    if (cp_frame_seal(&fb, r->tx_key, &r->tx_ctr, plain, n) != 0) { cp_frame_buf_free(&fb); return -1; }
    int rc = send_all(r->fd, fb.p, fb.n);
    cp_frame_buf_free(&fb);
    return rc;
}

// Push freshly read bytes into the parse buffer, decrypting transport frames when armed. Returns 0 on
// success, -1 on a frame auth failure. A partial frame stays buffered in `raw`.
static int feed_bytes(cp_rtsp *r, const uint8_t *tmp, size_t got) {
    if (!r->armed)
        return buf_push(&r->plain, &r->plain_n, &r->plain_cap, tmp, got) == 0 ? 0 : -1;
    if (buf_push(&r->raw, &r->raw_n, &r->raw_cap, tmp, got) != 0) return -1;
    size_t off = 0;
    for (;;) {
        uint8_t out[CP_FRAME_MAX];
        size_t pl, consumed;
        int fr = cp_frame_open(r->rx_key, &r->rx_ctr, r->raw + off, r->raw_n - off, out, sizeof out, &pl, &consumed);
        if (fr == 0) break;               // need more bytes for the next frame
        if (fr < 0) return -1;            // auth failure
        if (buf_push(&r->plain, &r->plain_n, &r->plain_cap, out, pl) != 0) return -1;
        off += consumed;
    }
    if (off) { memmove(r->raw, r->raw + off, r->raw_n - off); r->raw_n -= off; }
    return 0;
}

// Try to pull one complete HTTP/RTSP message from `plain`. Returns 1 and fills `resp` (removing the
// message), or 0 if more bytes are needed. -1 on a malformed Content-Length.
static int extract_response(cp_rtsp *r, cp_rtsp_resp *resp) {
    uint8_t *hdr_end = NULL;
    for (size_t i = 0; i + 4 <= r->plain_n; i++)
        if (memcmp(r->plain + i, "\r\n\r\n", 4) == 0) { hdr_end = r->plain + i + 4; break; }
    if (!hdr_end) return 0;
    size_t head_len = (size_t)(hdr_end - r->plain);
    char head[4096];
    size_t hl = head_len < sizeof head - 1 ? head_len : sizeof head - 1;
    memcpy(head, r->plain, hl); head[hl] = 0;
    int status = 0;
    const char *sp = strchr(head, ' ');
    if (sp) status = atoi(sp + 1);
    long clen = 0;
    int cseq = -1;
    char ctype[64] = {0};
    for (char *line = head; line && *line; ) {
        char *nl = strstr(line, "\r\n");
        size_t ll = nl ? (size_t)(nl - line) : strlen(line);
        if (ll > 15 && strncasecmp(line, "Content-Length:", 15) == 0) clen = atol(line + 15);
        else if (ll > 5 && strncasecmp(line, "CSeq:", 5) == 0) cseq = atoi(line + 5);
        else if (ll > 13 && strncasecmp(line, "Content-Type:", 13) == 0) {
            const char *v = line + 13; while (*v == ' ') v++;
            size_t vn = (size_t)((nl ? nl : line + ll) - v);
            if (vn >= sizeof ctype) vn = sizeof ctype - 1;
            memcpy(ctype, v, vn); ctype[vn] = 0;
        }
        line = nl ? nl + 2 : NULL;
    }
    if (clen < 0) return -1;
    if (r->plain_n < head_len + (size_t)clen) return 0;   // body not all here yet
    resp->status = status;
    resp->cseq = cseq;
    resp->body_len = (size_t)clen;
    resp->body = (uint8_t *)malloc(clen ? (size_t)clen : 1);
    if (!resp->body) return -1;
    if (clen) memcpy(resp->body, r->plain + head_len, (size_t)clen);
    strncpy(resp->content_type, ctype, sizeof resp->content_type - 1);
    resp->content_type[sizeof resp->content_type - 1] = 0;
    size_t total = head_len + (size_t)clen;
    memmove(r->plain, r->plain + total, r->plain_n - total);
    r->plain_n -= total;
    return 1;
}

// ---- blocking (pre-arm) request/response, used for pair-setup and pair-verify -------------------

static int recv_more_blocking(cp_rtsp *r) {
    uint8_t tmp[8192];
    ssize_t got = recv(r->fd, tmp, sizeof tmp, 0);
    if (got <= 0) return -1;
    return feed_bytes(r, tmp, (size_t)got) == 0 ? (int)got : -1;
}

static int read_response_blocking(cp_rtsp *r, cp_rtsp_resp *resp) {
    for (;;) {
        int e = extract_response(r, resp);
        if (e == 1) return 0;
        if (e < 0) return -1;
        if (recv_more_blocking(r) < 0) return -1;
    }
}

// ---- full-duplex (armed) reader thread + waiter FIFO --------------------------------------------

#define CP_RTSP_REQ_TIMEOUT 12   // seconds the car may take to answer the oldest outstanding request

static void fail_all_waiters(cp_rtsp *r) {   // call with q_mx held
    r->dead = 1;
    for (struct waiter *w = r->q_head; w; w = w->next) { w->rc = -1; w->done = 1; pthread_cond_signal(&w->cv); }
    r->q_head = r->q_tail = NULL;
}

static void *reader_loop(void *arg) {
    cp_rtsp *r = (cp_rtsp *)arg;
    for (;;) {
        // Deliver every complete response currently buffered to the FIFO heads, in order.
        for (;;) {
            cp_rtsp_resp resp; memset(&resp, 0, sizeof resp);
            // A message that does not start with a status line is a REQUEST from the car, not a reply to ours.
            if (r->plain_n >= 5 && memcmp(r->plain, "RTSP/", 5) != 0 && memcmp(r->plain, "HTTP/", 5) != 0) {
                char head[2048] = {0};
                uint8_t *he = NULL;
                for (size_t i = 0; i + 4 <= r->plain_n; i++)
                    if (memcmp(r->plain + i, "\r\n\r\n", 4) == 0) { he = r->plain + i + 4; break; }
                if (he) {
                    size_t hl = (size_t)(he - r->plain); memcpy(head, r->plain, hl < sizeof head - 1 ? hl : sizeof head - 1);
                }
                if (extract_response(r, &resp) == 1) {   // same framing; resp.body = the request body
                    const char *cs = strcasestr(head, "cseq:"); int cseq = cs ? atoi(cs + 5) : 0;
                    rlog(r, "cp_rtsp: car REQUEST on control: %.60s (body %zu)", head, resp.body_len);
                    // Answer first, then hand it over (the handler runs it on its own thread: this reader must
                    // keep delivering replies).
                    char rep[96]; int rn = snprintf(rep, sizeof rep, "RTSP/1.0 200 OK\r\nCSeq: %d\r\nContent-Length: 0\r\n\r\n", cseq);
                    pthread_mutex_lock(&r->wr_mx); send_plain(r, (const uint8_t *)rep, (size_t)rn); pthread_mutex_unlock(&r->wr_mx);
                    cp_rtsp_request_cb cb = r->on_request; void *ctx = r->on_request_ctx;
                    if (cb) cb(ctx, head, resp.body, resp.body_len);
                    cp_rtsp_free_resp(&resp);
                    continue;
                }
                break;   // incomplete; read more
            }
            pthread_mutex_lock(&r->q_mx);
            int e = extract_response(r, &resp);
            if (e == 1) {
                // Match by CSeq: a car may answer out of order (it withholds the screen SETUP reply until
                // timing is negotiated, answering later requests meanwhile). Order is only the fallback
                // for a response without CSeq.
                struct waiter *w = r->q_head, *prev = NULL;
                if (resp.cseq >= 0) while (w && w->cseq != resp.cseq) { prev = w; w = w->next; }
                if (w) {
                    if (prev) prev->next = w->next; else r->q_head = w->next;
                    if (r->q_tail == w) r->q_tail = prev;
                    if (prev) rlog(r, "cp_rtsp: response cseq %d arrived before cseq %d's", resp.cseq, r->q_head->cseq);
                    w->resp = resp; w->rc = 0; w->done = 1;
                    pthread_cond_signal(&w->cv);
                } else {
                    rlog(r, "cp_rtsp: response (status %d, cseq %d) with no waiting request — dropped", resp.status, resp.cseq);
                    cp_rtsp_free_resp(&resp);
                }
                pthread_mutex_unlock(&r->q_mx);
                continue;
            }
            if (e < 0) { fail_all_waiters(r); pthread_mutex_unlock(&r->q_mx); return NULL; }
            pthread_mutex_unlock(&r->q_mx);
            break;   // need more bytes
        }

        pthread_mutex_lock(&r->q_mx);
        if (r->shutting) { fail_all_waiters(r); pthread_mutex_unlock(&r->q_mx); return NULL; }
        pthread_mutex_unlock(&r->q_mx);

        uint8_t tmp[8192];
        ssize_t got = recv(r->fd, tmp, sizeof tmp, 0);
        if (got > 0) {
            if (feed_bytes(r, tmp, (size_t)got) != 0) {
                pthread_mutex_lock(&r->q_mx); fail_all_waiters(r); pthread_mutex_unlock(&r->q_mx);
                return NULL;
            }
            continue;
        }
        if (got == 0) {   // clean EOF: car closed control
            pthread_mutex_lock(&r->q_mx); fail_all_waiters(r); pthread_mutex_unlock(&r->q_mx);
            return NULL;
        }
        // got < 0
        if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) {
            // Idle tick. If the oldest outstanding request has gone unanswered too long, give up.
            pthread_mutex_lock(&r->q_mx);
            if (r->shutting) { fail_all_waiters(r); pthread_mutex_unlock(&r->q_mx); return NULL; }
            if (r->q_head) {
                struct timespec now; clock_gettime(CLOCK_MONOTONIC, &now);
                if (now.tv_sec - r->q_head->enq.tv_sec >= CP_RTSP_REQ_TIMEOUT) {
                    fail_all_waiters(r); pthread_mutex_unlock(&r->q_mx); return NULL;
                }
            }
            pthread_mutex_unlock(&r->q_mx);
            continue;
        }
        pthread_mutex_lock(&r->q_mx); fail_all_waiters(r); pthread_mutex_unlock(&r->q_mx);
        return NULL;
    }
}

static void build_request(cp_rtsp *r, char *head, size_t cap, int *phn, int cseq,
                          const char *method, const char *uri, const char *ctype,
                          const char *headers, size_t body_len) {
    int hn = snprintf(head, cap,
                      "%s %s RTSP/1.0\r\nCSeq: %d\r\nUser-Agent: AirPlay/620.8.2\r\n",
                      method, uri, cseq);
    if (ctype)   hn += snprintf(head + hn, cap - hn, "Content-Type: %s\r\n", ctype);
    if (headers) hn += snprintf(head + hn, cap - hn, "%s", headers);
    hn += snprintf(head + hn, cap - hn, "Content-Length: %zu\r\n\r\n", body_len);
    *phn = hn;
}

int cp_rtsp_request(cp_rtsp *r, const char *method, const char *uri,
                    const char *content_type, const char *headers,
                    const uint8_t *body, size_t body_len, cp_rtsp_resp *resp) {
    memset(resp, 0, sizeof *resp);

    if (!r->duplex) {
        // Pre-arm: strictly sequential plaintext (pair-setup / pair-verify).
        char head[1024]; int hn;
        build_request(r, head, sizeof head, &hn, r->cseq++, method, uri, content_type, headers, body_len);
        uint8_t *msg = (uint8_t *)malloc((size_t)hn + body_len);
        if (!msg) return -1;
        memcpy(msg, head, (size_t)hn);
        if (body_len) memcpy(msg + hn, body, body_len);
        int rc = send_plain(r, msg, (size_t)hn + body_len);
        free(msg);
        if (rc != 0) { rlog(r, "cp_rtsp: %s %s send failed", method, uri); return -1; }
        rlog(r, "cp_rtsp: -> %s %s (body %zu)", method, uri, body_len);
        int rr = read_response_blocking(r, resp);
        if (rr == 0) rlog(r, "cp_rtsp: <- %s %s = %d (%zu bytes)", method, uri, resp->status, resp->body_len);
        else         rlog(r, "cp_rtsp: <- %s %s = NO RESPONSE (read rc %d)", method, uri, rr);
        return rr;
    }

    // Full-duplex: append a waiter and send under wr_mx so send order matches the FIFO, then block on the
    // waiter until the reader delivers this request's response (or the connection fails).
    if (r->dead) { rlog(r, "cp_rtsp: %s %s on dead connection", method, uri); return -1; }

    struct waiter *w = (struct waiter *)calloc(1, sizeof *w);
    if (!w) return -1;
    pthread_cond_init(&w->cv, NULL);

    char head[1024]; int hn;
    pthread_mutex_lock(&r->wr_mx);
    int cseq = r->cseq++;
    build_request(r, head, sizeof head, &hn, cseq, method, uri, content_type, headers, body_len);
    uint8_t *msg = (uint8_t *)malloc((size_t)hn + body_len);
    if (!msg) { pthread_mutex_unlock(&r->wr_mx); pthread_cond_destroy(&w->cv); free(w); return -1; }
    memcpy(msg, head, (size_t)hn);
    if (body_len) memcpy(msg + hn, body, body_len);

    pthread_mutex_lock(&r->q_mx);
    if (r->dead) { pthread_mutex_unlock(&r->q_mx); pthread_mutex_unlock(&r->wr_mx);
                   free(msg); pthread_cond_destroy(&w->cv); free(w); return -1; }
    clock_gettime(CLOCK_MONOTONIC, &w->enq);
    w->cseq = cseq;
    if (r->q_tail) r->q_tail->next = w; else r->q_head = w;
    r->q_tail = w;
    pthread_mutex_unlock(&r->q_mx);

    int src = send_plain(r, msg, (size_t)hn + body_len);
    free(msg);
    pthread_mutex_unlock(&r->wr_mx);

    rlog(r, "cp_rtsp: -> %s %s (body %zu, cseq %d)", method, uri, body_len, cseq);
    if (src != 0) {
        // Send failed: the reader cannot match a response, so tear the connection down.
        pthread_mutex_lock(&r->q_mx); fail_all_waiters(r); pthread_mutex_unlock(&r->q_mx);
        rlog(r, "cp_rtsp: %s %s send failed", method, uri);
        pthread_cond_destroy(&w->cv); free(w);
        return -1;
    }

    pthread_mutex_lock(&r->q_mx);
    while (!w->done) pthread_cond_wait(&w->cv, &r->q_mx);
    int rc = w->rc;
    if (rc == 0) *resp = w->resp;   // ownership of resp.body transfers to the caller
    pthread_mutex_unlock(&r->q_mx);
    pthread_cond_destroy(&w->cv);
    free(w);

    if (rc == 0) rlog(r, "cp_rtsp: <- %s %s = %d (%zu bytes, cseq %d)", method, uri, resp->status, resp->body_len, cseq);
    else         rlog(r, "cp_rtsp: <- %s %s = NO RESPONSE (cseq %d)", method, uri, cseq);
    return rc;
}

void cp_rtsp_free_resp(cp_rtsp_resp *resp) {
    if (resp) { free(resp->body); resp->body = NULL; resp->body_len = 0; }
}

static int sock_ip(int fd, int peer, char *out, size_t cap) {
    struct sockaddr_in a; socklen_t l = sizeof a;
    if ((peer ? getpeername : getsockname)(fd, (struct sockaddr *)&a, &l) != 0) return -1;
    return inet_ntop(AF_INET, &a.sin_addr, out, (socklen_t)cap) ? 0 : -1;
}
int cp_rtsp_local_ip(cp_rtsp *r, char *out, size_t cap) { return sock_ip(r->fd, 0, out, cap); }
int cp_rtsp_peer_ip(cp_rtsp *r, char *out, size_t cap)  { return sock_ip(r->fd, 1, out, cap); }
