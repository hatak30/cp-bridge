#include "cp_audio.h"

#include "cp_crypto.h"
#include "cp_plist.h"

#include <arpa/inet.h>
#include <netinet/in.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#ifndef MSG_NOSIGNAL   // macOS (desk builds): no such flag
#define MSG_NOSIGNAL 0
#endif

void cp_audio_init(cp_audio *a, const cp_pair *pair, int type, int format, int latency_ms) {
    memset(a, 0, sizeof *a);
    a->pair = pair;
    a->type = type;
    a->format = format;
    a->latency_ms = latency_ms;
    a->fd = a->control_fd = -1;
}

uint8_t *cp_audio_setup_body(cp_audio *a, size_t *len) {
    a->stream_id = 9209106407472805277ULL;       // the box's fixed media-audio streamConnectionID

    // A local control socket; the car replies with its controlPort. We don't drive RTCP yet.
    a->control_fd = socket(AF_INET, SOCK_DGRAM, 0);
    struct sockaddr_in c; memset(&c, 0, sizeof c); c.sin_family = AF_INET; c.sin_addr.s_addr = htonl(INADDR_ANY);
    if (a->control_fd >= 0 && bind(a->control_fd, (struct sockaddr *)&c, sizeof c) == 0) {
        socklen_t l = sizeof c; getsockname(a->control_fd, (struct sockaddr *)&c, &l);
        a->control_port = ntohs(c.sin_port);
    }

    cp_val *root = cp_dict();
    cp_val *streams = cp_array();
    cp_val *st = cp_dict();
    cp_dict_set(st, "audioFormat", cp_int(a->format));
    cp_dict_set(st, "audioType", cp_str(a->type == 102 ? "media" : "default"));
    cp_dict_set(st, "supportsHighAccuracyTimestamps", cp_bool(1));
    cp_dict_set(st, "type", cp_int(a->type));
    cp_dict_set(st, "streamConnectionID", cp_int((int64_t)a->stream_id));
    cp_dict_set(st, "audioLatencyMs", cp_int(a->latency_ms));
    if (a->type == 102) { cp_dict_set(st, "spf", cp_int(1024)); cp_dict_set(st, "controlPort", cp_int(a->control_port)); }
    cp_array_add(streams, st);
    cp_dict_set(root, "streams", streams);
    uint8_t *body = cp_plist_write(root, len);
    cp_free(root);
    return body;
}

int cp_audio_open(cp_audio *a, const char *car_host, int data_port, int swap) {
    // Source -> car audio is sealed with the OUTPUT key, like the screen. The box's audio packets open with
    // the output key (fake car capture of the box engine playing AA music, 2026-10-17); we used the input key,
    // which the fake car also accepted (it tries both) but the BMW cannot decrypt -> stream up, total silence.
    const char *info = swap ? "DataStream-Input-Encryption-Key" : "DataStream-Output-Encryption-Key";
    char salt[48];
    int sl = snprintf(salt, sizeof salt, "DataStream-Salt%llu", (unsigned long long)a->stream_id);
    cp_hkdf_sha512(a->key, 32, cp_pair_shared(a->pair), 32, salt, (size_t)sl, info, (size_t)strlen(info));

    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) return -1;
    struct sockaddr_in d; memset(&d, 0, sizeof d);
    d.sin_family = AF_INET; d.sin_port = htons((uint16_t)data_port);
    inet_pton(AF_INET, car_host, &d.sin_addr);
    if (connect(fd, (struct sockaddr *)&d, sizeof d) != 0) { close(fd); return -1; }
    a->fd = fd;
    a->seq = 0; a->rtp_ts = 0; a->nonce = 0;
    return 0;
}

int cp_audio_send_frame(cp_audio *a, const uint8_t *payload, size_t len, int samples) {
    if (a->fd < 0) return -1;
    uint8_t hdr[12];
    hdr[0] = 0x80;
    hdr[1] = (uint8_t)(a->type & 0x7F);
    hdr[2] = (uint8_t)(a->seq >> 8); hdr[3] = (uint8_t)a->seq;
    hdr[4] = (uint8_t)(a->rtp_ts >> 24); hdr[5] = (uint8_t)(a->rtp_ts >> 16);
    hdr[6] = (uint8_t)(a->rtp_ts >> 8);  hdr[7] = (uint8_t)a->rtp_ts;
    hdr[8] = hdr[9] = hdr[10] = hdr[11] = 0;   // SSRC 0

    uint8_t nonce[8]; for (int i = 0; i < 8; i++) nonce[i] = (uint8_t)(a->nonce >> (8 * i));

    // datagram = RTP header || ciphertext || tag || nonce
    size_t dg_len = 12 + len + 16 + 8;
    uint8_t *dg = (uint8_t *)malloc(dg_len);
    if (!dg) return -1;
    memcpy(dg, hdr, 12);
    cp_aead64_seal(dg + 12, dg + 12 + len, a->key, nonce, hdr + 4, 8, payload, len);  // AAD = ts+ssrc
    memcpy(dg + 12 + len + 16, nonce, 8);

    ssize_t w = send(a->fd, dg, dg_len, MSG_NOSIGNAL);
    free(dg);
    a->seq++;
    a->rtp_ts += (uint32_t)samples;
    a->nonce++;
    return w == (ssize_t)dg_len ? 0 : -1;
}

void cp_audio_close(cp_audio *a) {
    if (a->fd >= 0) close(a->fd);
    if (a->control_fd >= 0) close(a->control_fd);
    a->fd = a->control_fd = -1;
}
