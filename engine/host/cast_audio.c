// SPDX-License-Identifier: GPL-3.0-only
// Lock-free low-latency PCM16 UDP audio tap for Peanuts TV Cast.
//
// nxhost_cast_audio_tap() is called from the real-time AAudio callback in hle_audio.c:
// zero locks, zero heap allocations, zero syscalls. A background pthread mixes active
// streams and sends 5 ms (240-frame) stereo 48 kHz PCM16 packets on UDP port 5006.

#include <arpa/inet.h>
#include <errno.h>
#include <netdb.h>
#include <netinet/in.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

enum {
    CAST_MAGIC_AUDIO = 0x504E4155u, // "PNAU"
    CAST_HEADER_BYTES = 16,
    CAST_SAMPLE_RATE = 48000,
    CAST_CHANNELS = 2,
    CAST_CHUNK_FRAMES = 240, // 5 ms at 48 kHz
    CAST_CHUNK_SAMPLES = CAST_CHUNK_FRAMES * CAST_CHANNELS, // 480 int16 = 960 bytes
    CAST_PACKET_BYTES = CAST_HEADER_BYTES + CAST_CHUNK_SAMPLES * 2, // 976 bytes
    CAST_MAX_STREAMS = 4,
    CAST_RING_SAMPLES = 16384, // power of 2; ~170 ms stereo at 48 kHz
    CAST_MAX_BACKLOG_SAMPLES = CAST_CHUNK_SAMPLES * 8, // 40 ms cap before trimming
    CAST_DOWNMIX_CHUNK_FRAMES = 128,
    CAST_IP_TOS_AC_VI = 0xA0 // WMM AC_VI / DSCP CS5
};

// Default Q15 6-channel -> stereo downmix coefficients (matches hle_audio.c / hle_audren.c).
enum {
    CAST_CF_Q15 = 32768,
    CAST_CC_Q15 = 23167,
    CAST_CL_Q15 = 8224,
    CAST_CB_Q15 = 23167
};

typedef struct {
    int16_t buf[CAST_RING_SAMPLES];
    _Atomic size_t read;
    _Atomic size_t write;
} cast_ring_t;

static cast_ring_t g_rings[CAST_MAX_STREAMS];
static _Atomic int g_enabled;
static _Atomic int g_thread_started;
static pthread_mutex_t g_target_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_has_target;
static struct sockaddr_in g_target;

static int16_t clamp_i16(int64_t v) {
    if (v > INT16_MAX) return INT16_MAX;
    if (v < INT16_MIN) return INT16_MIN;
    return (int16_t)v;
}

static size_t downmix_6_to_2(const int16_t *src, size_t src_samples, int16_t *dst, size_t dst_samples) {
    size_t frames = src_samples / 6;
    size_t max_dst = dst_samples / 2;
    if (frames > max_dst) frames = max_dst;
    for (size_t i = 0; i < frames; i++) {
        const int16_t *p = src + i * 6;
        int64_t c = (int64_t)p[2] * CAST_CC_Q15 + (int64_t)p[3] * CAST_CL_Q15;
        int64_t l = ((int64_t)p[0] * CAST_CF_Q15 + c + (int64_t)p[4] * CAST_CB_Q15) >> 15;
        int64_t r = ((int64_t)p[1] * CAST_CF_Q15 + c + (int64_t)p[5] * CAST_CB_Q15) >> 15;
        dst[i * 2] = clamp_i16(l);
        dst[i * 2 + 1] = clamp_i16(r);
    }
    return frames;
}

static size_t upmix_1_to_2(const int16_t *src, size_t src_samples, int16_t *dst, size_t dst_samples) {
    size_t frames = dst_samples / 2;
    if (src_samples < frames) frames = src_samples;
    for (size_t i = 0; i < frames; i++) {
        int16_t s = src[i];
        dst[i * 2] = s;
        dst[i * 2 + 1] = s;
    }
    return frames;
}

static void ring_push(cast_ring_t *rg, const int16_t *src, size_t count) {
    size_t w = atomic_load_explicit(&rg->write, memory_order_relaxed);
    size_t r = atomic_load_explicit(&rg->read, memory_order_acquire);
    size_t used = w - r;
    size_t free = used < CAST_RING_SAMPLES ? CAST_RING_SAMPLES - used : 0;
    size_t n = count < free ? count : free;
    size_t mask = CAST_RING_SAMPLES - 1;
    for (size_t i = 0; i < n; i++) {
        rg->buf[(w + i) & mask] = src[i];
    }
    atomic_store_explicit(&rg->write, w + n, memory_order_release);
}

static int ring_pop(cast_ring_t *rg, int16_t *dst, size_t count) {
    size_t r = atomic_load_explicit(&rg->read, memory_order_relaxed);
    size_t w = atomic_load_explicit(&rg->write, memory_order_acquire);
    if (w - r < count) return 0;
    size_t mask = CAST_RING_SAMPLES - 1;
    for (size_t i = 0; i < count; i++) {
        dst[i] = rg->buf[(r + i) & mask];
    }
    atomic_store_explicit(&rg->read, r + count, memory_order_release);
    return 1;
}

static void ring_trim_to(cast_ring_t *rg, size_t max_samples) {
    size_t w = atomic_load_explicit(&rg->write, memory_order_acquire);
    size_t r = atomic_load_explicit(&rg->read, memory_order_relaxed);
    if (w - r > max_samples) {
        atomic_store_explicit(&rg->read, w - max_samples, memory_order_release);
    }
}

static void ring_clear(cast_ring_t *rg) {
    size_t w = atomic_load_explicit(&rg->write, memory_order_acquire);
    atomic_store_explicit(&rg->read, w, memory_order_release);
}

static void sleep_ms(int ms) {
    struct timespec ts = { ms / 1000, (long)(ms % 1000) * 1000000L };
    nanosleep(&ts, NULL);
}

static void write_be32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v >> 24);
    p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);
    p[3] = (uint8_t)v;
}

static void write_be16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v >> 8);
    p[1] = (uint8_t)v;
}

static void encode_pnau_packet(uint8_t *pkt, uint32_t seq, const int16_t *mix) {
    write_be32(pkt, CAST_MAGIC_AUDIO);
    write_be32(pkt + 4, seq);
    write_be32(pkt + 8, CAST_SAMPLE_RATE);
    pkt[12] = (uint8_t)CAST_CHANNELS;
    pkt[13] = 0;
    write_be16(pkt + 14, (uint16_t)CAST_CHUNK_FRAMES);
    for (int i = 0; i < CAST_CHUNK_SAMPLES; i++) {
        uint16_t u = (uint16_t)mix[i];
        int off = CAST_HEADER_BYTES + i * 2;
        pkt[off] = (uint8_t)(u & 0xFFu);
        pkt[off + 1] = (uint8_t)((u >> 8) & 0xFFu);
    }
}

static void *cast_audio_sender(void *arg) {
    (void)arg;
#ifdef __ANDROID__
    pthread_setname_np(pthread_self(), "pn-cast-aud");
#endif
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) return NULL;
#ifdef IP_TOS
    int tos = CAST_IP_TOS_AC_VI;
    (void)setsockopt(fd, IPPROTO_IP, IP_TOS, &tos, (socklen_t)sizeof(tos));
#endif
    int16_t mix[CAST_CHUNK_SAMPLES];
    int16_t aux[CAST_CHUNK_SAMPLES];
    uint8_t pkt[CAST_PACKET_BYTES];
    uint32_t seq = 0;

    for (;;) {
        if (!atomic_load_explicit(&g_enabled, memory_order_acquire)) {
            sleep_ms(20);
            continue;
        }
        struct sockaddr_in dst;
        int ok = 0;
        pthread_mutex_lock(&g_target_mu);
        if (g_has_target) { dst = g_target; ok = 1; }
        pthread_mutex_unlock(&g_target_mu);
        if (!ok) {
            sleep_ms(10);
            continue;
        }

        ring_trim_to(&g_rings[0], CAST_MAX_BACKLOG_SAMPLES);
        int got_any = ring_pop(&g_rings[0], mix, CAST_CHUNK_SAMPLES);
        if (got_any) {
            for (int s = 1; s < CAST_MAX_STREAMS; s++) {
                ring_trim_to(&g_rings[s], CAST_MAX_BACKLOG_SAMPLES);
                if (ring_pop(&g_rings[s], aux, CAST_CHUNK_SAMPLES)) {
                    for (int i = 0; i < CAST_CHUNK_SAMPLES; i++) {
                        mix[i] = clamp_i16((int64_t)mix[i] + (int64_t)aux[i]);
                    }
                }
            }
        } else {
            for (int s = 1; s < CAST_MAX_STREAMS; s++) {
                ring_trim_to(&g_rings[s], CAST_MAX_BACKLOG_SAMPLES);
                if (ring_pop(&g_rings[s], mix, CAST_CHUNK_SAMPLES)) {
                    got_any = 1;
                    break;
                }
            }
        }

        if (!got_any) {
            sleep_ms(1);
            continue;
        }

        encode_pnau_packet(pkt, seq++, mix);
        (void)sendto(fd, pkt, sizeof(pkt), 0, (const struct sockaddr *)&dst, sizeof(dst));
    }
}

static void spawn_sender_if_needed(void) {
    if (atomic_exchange_explicit(&g_thread_started, 1, memory_order_acq_rel)) return;
    pthread_t th;
    if (pthread_create(&th, NULL, cast_audio_sender, NULL) == 0) {
        pthread_detach(th);
    } else {
        atomic_store_explicit(&g_thread_started, 0, memory_order_release);
    }
}

int nxhost_cast_audio_active(void) {
    return atomic_load_explicit(&g_enabled, memory_order_relaxed) ? 1 : 0;
}

void nxhost_cast_audio_tap(int stream_id, int16_t *pcm, uint32_t frames, uint32_t rate, uint32_t ch) {
    if (!atomic_load_explicit(&g_enabled, memory_order_relaxed) || !pcm || !frames || !ch) return;
    size_t total_samples = (size_t)frames * (size_t)ch;
    if (rate == CAST_SAMPLE_RATE) {
        int slot = stream_id < 0 ? 0 : (stream_id >= CAST_MAX_STREAMS ? CAST_MAX_STREAMS - 1 : stream_id);
        cast_ring_t *rg = &g_rings[slot];
        if (ch == CAST_CHANNELS) {
            ring_push(rg, pcm, total_samples);
        } else if (ch == 6) {
            int16_t tmp[CAST_DOWNMIX_CHUNK_FRAMES * CAST_CHANNELS];
            size_t off = 0;
            while (off < frames) {
                size_t chunk = (size_t)frames - off;
                if (chunk > CAST_DOWNMIX_CHUNK_FRAMES) chunk = CAST_DOWNMIX_CHUNK_FRAMES;
                size_t n = downmix_6_to_2(pcm + off * 6, chunk * 6, tmp, chunk * 2);
                ring_push(rg, tmp, n * 2);
                off += chunk;
            }
        } else if (ch == 1) {
            int16_t tmp[CAST_DOWNMIX_CHUNK_FRAMES * CAST_CHANNELS];
            size_t off = 0;
            while (off < frames) {
                size_t chunk = (size_t)frames - off;
                if (chunk > CAST_DOWNMIX_CHUNK_FRAMES) chunk = CAST_DOWNMIX_CHUNK_FRAMES;
                size_t n = upmix_1_to_2(pcm + off, chunk, tmp, chunk * 2);
                ring_push(rg, tmp, n * 2);
                off += chunk;
            }
        }
    }
    memset(pcm, 0, total_samples * sizeof(int16_t));
}

__attribute__((visibility("default")))
void nxhost_cast_audio_set(const char *host, uint16_t port) {
    if (!host || !host[0] || port == 0) {
        atomic_store_explicit(&g_enabled, 0, memory_order_release);
        pthread_mutex_lock(&g_target_mu);
        g_has_target = 0;
        memset(&g_target, 0, sizeof(g_target));
        pthread_mutex_unlock(&g_target_mu);
        return;
    }

    struct sockaddr_in resolved;
    memset(&resolved, 0, sizeof(resolved));
    resolved.sin_family = AF_INET;
    resolved.sin_port = htons(port);
    if (inet_pton(AF_INET, host, &resolved.sin_addr) != 1) {
        struct addrinfo hints, *res = NULL;
        memset(&hints, 0, sizeof(hints));
        hints.ai_family = AF_INET;
        hints.ai_socktype = SOCK_DGRAM;
        char port_str[16];
        snprintf(port_str, sizeof(port_str), "%u", (unsigned)port);
        if (getaddrinfo(host, port_str, &hints, &res) != 0 || !res) return;
        memcpy(&resolved, res->ai_addr, sizeof(resolved));
        freeaddrinfo(res);
    }

    for (int i = 0; i < CAST_MAX_STREAMS; i++) ring_clear(&g_rings[i]);
    pthread_mutex_lock(&g_target_mu);
    g_target = resolved;
    g_has_target = 1;
    pthread_mutex_unlock(&g_target_mu);
    atomic_store_explicit(&g_enabled, 1, memory_order_release);
    spawn_sender_if_needed();
}
