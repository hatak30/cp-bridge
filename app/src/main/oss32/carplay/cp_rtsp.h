// cp_rtsp.h — one RTSP/HTTP control connection to the car (or the desk fake car).
//
// Before pair-verify the connection is plaintext. After cp_rtsp_arm() it is encrypted: every request
// and response is carried in cp_frame transport frames, each direction with its own key and counter.
// Request/response bodies are raw bytes (the caller builds and parses the bplist/TLV).
#ifndef CP_RTSP_H
#define CP_RTSP_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct cp_rtsp cp_rtsp;

typedef struct {
    int    status;             // RTSP status code (200, ...)
    uint8_t *body;             // malloc'd; caller frees with cp_rtsp_free_resp
    size_t   body_len;
    char   content_type[64];
    int    cseq;               // the response's CSeq (-1 if it had none)
} cp_rtsp_resp;

// Connect to host:port (IPv4). Returns NULL on failure.
cp_rtsp *cp_rtsp_connect(const char *host, uint16_t port);
void     cp_rtsp_close(cp_rtsp *);

// Switch to the encrypted channel: tx_key seals what we send, rx_key opens what we receive, each with
// its own counter starting at 0. Call after pair-verify succeeds. In armed mode the connection becomes
// full-duplex (a reader thread delivers responses), so several requests may be outstanding at once.
void     cp_rtsp_arm(cp_rtsp *, const uint8_t tx_key[32], const uint8_t rx_key[32]);

// Fail every outstanding request now (rc<0) and mark the connection dead so new requests fail fast,
// without closing the socket or joining the reader. Call before joining threads that may be blocked in
// cp_rtsp_request, so they unblock and exit; cp_rtsp_close() still does the final teardown.
void     cp_rtsp_fail(cp_rtsp *);
// Whether the connection has failed (car closed/reset it, a send failed, or a request went unanswered past the
// watchdog), or cp_rtsp_fail was called.
int      cp_rtsp_dead(cp_rtsp *);

// Requests the car sends US on the control connection (not responses to ours). Called on the reader
// thread with the header block and body; the connection answers 200 itself. Without a handler such a
// message is logged and answered, never mistaken for the reply to one of our requests.
typedef void (*cp_rtsp_request_cb)(void *ctx, const char *head, const uint8_t *body, size_t n);
void     cp_rtsp_set_request_handler(cp_rtsp *, cp_rtsp_request_cb cb, void *ctx);

// Where the connection's diagnostic lines go (one line, no newline). Unset: stderr.
typedef void (*cp_rtsp_log_cb)(void *ctx, const char *line);
void     cp_rtsp_set_logger(cp_rtsp *, cp_rtsp_log_cb cb, void *ctx);

// Send one request and read the response. `method` and `uri` form the request line; `headers` is extra
// header lines (each "Key: value\r\n", or NULL); `body`/`body_len` may be empty. Content-Length and
// CSeq are added automatically. Returns 0 on success (fills `resp`), negative on I/O or protocol error.
int      cp_rtsp_request(cp_rtsp *, const char *method, const char *uri,
                         const char *content_type, const char *headers,
                         const uint8_t *body, size_t body_len, cp_rtsp_resp *resp);
void     cp_rtsp_free_resp(cp_rtsp_resp *resp);

// The local and peer addresses (for building SETUP / timing). host buffers >= 46 bytes.
int      cp_rtsp_local_ip(cp_rtsp *, char *out, size_t cap);
int      cp_rtsp_peer_ip(cp_rtsp *, char *out, size_t cap);
int      cp_rtsp_fd(cp_rtsp *);

#ifdef __cplusplus
}
#endif

#endif // CP_RTSP_H
