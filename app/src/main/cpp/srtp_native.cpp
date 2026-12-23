// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0
//
// Fast native SRTP/SRTCP (AES_CM_256_HMAC_SHA1_80) acceleration for Android.
// Uses ARMv8 Crypto Extensions (AES + SHA1) when present via runtime HWCAP dispatch,
// with a portable C fallback for x86_64 and ARMv8 CPUs without crypto extensions.

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <mutex>

#if defined(__aarch64__)
#include <arm_neon.h>
#include <sys/auxv.h>
#include <asm/hwcap.h>
#endif

#define SRTP_LOG_TAG "BlizkoSrtp"
#define SRTP_LOGI(...) __android_log_print(ANDROID_LOG_INFO, SRTP_LOG_TAG, __VA_ARGS__)
#define SRTP_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, SRTP_LOG_TAG, __VA_ARGS__)

namespace {

// ============================================================================
// Portable SHA-1 + ARMv8 Hardware SHA-1
// ============================================================================

inline uint32_t loadBE32(const uint8_t* p) {
    return (static_cast<uint32_t>(p[0]) << 24) |
           (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) |
           static_cast<uint32_t>(p[3]);
}

inline void storeBE32(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>(v >> 24);
    p[1] = static_cast<uint8_t>(v >> 16);
    p[2] = static_cast<uint8_t>(v >> 8);
    p[3] = static_cast<uint8_t>(v);
}

inline uint32_t rol32(uint32_t v, int bits) {
    return (v << bits) | (v >> (32 - bits));
}

void sha1TransformPortable(uint32_t state[5], const uint8_t block[64]) {
    uint32_t w[80];
    for (int i = 0; i < 16; ++i) w[i] = loadBE32(block + i * 4);
    for (int i = 16; i < 80; ++i) w[i] = rol32(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);

    uint32_t a = state[0], b = state[1], c = state[2], d = state[3], e = state[4];
    for (int i = 0; i < 80; ++i) {
        uint32_t f, k;
        if (i < 20) {
            f = (b & c) | ((~b) & d);
            k = 0x5A827999u;
        } else if (i < 40) {
            f = b ^ c ^ d;
            k = 0x6ED9EBA1u;
        } else if (i < 60) {
            f = (b & c) | (b & d) | (c & d);
            k = 0x8F1BBCDCu;
        } else {
            f = b ^ c ^ d;
            k = 0xCA62C1D6u;
        }
        uint32_t t = rol32(a, 5) + f + e + k + w[i];
        e = d; d = c; c = rol32(b, 30); b = a; a = t;
    }
    state[0] += a; state[1] += b; state[2] += c; state[3] += d; state[4] += e;
}

#if defined(__aarch64__)
__attribute__((target("+crypto")))
void sha1TransformArmv8(uint32_t state[5], const uint8_t block[64]) {
    const uint32x4_t k0 = vdupq_n_u32(0x5A827999u);
    const uint32x4_t k1 = vdupq_n_u32(0x6ED9EBA1u);
    const uint32x4_t k2 = vdupq_n_u32(0x8F1BBCDCu);
    const uint32x4_t k3 = vdupq_n_u32(0xCA62C1D6u);

    uint32x4_t abcd = vld1q_u32(state);
    uint32_t e0 = state[4];
    uint32_t e1;

    uint32x4_t msg0 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block + 0)));
    uint32x4_t msg1 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block + 16)));
    uint32x4_t msg2 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block + 32)));
    uint32x4_t msg3 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block + 48)));

    uint32x4_t tmp0 = vaddq_u32(msg0, k0);
    uint32x4_t tmp1 = vaddq_u32(msg1, k0);

    // Rounds 0..3
    e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1cq_u32(abcd, e0, tmp0);
    msg0 = vsha1su1q_u32(vsha1su0q_u32(msg0, msg1, msg2), msg3);

    // Rounds 4..7
    e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1cq_u32(abcd, e1, tmp1);
    tmp0 = vaddq_u32(msg2, k0);
    msg1 = vsha1su1q_u32(vsha1su0q_u32(msg1, msg2, msg3), msg0);

    // Rounds 8..11
    e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1cq_u32(abcd, e0, tmp0);
    tmp1 = vaddq_u32(msg3, k0);
    msg2 = vsha1su1q_u32(vsha1su0q_u32(msg2, msg3, msg0), msg1);

    // Rounds 12..15
    e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1cq_u32(abcd, e1, tmp1);
    tmp0 = vaddq_u32(msg0, k0);
    msg3 = vsha1su1q_u32(vsha1su0q_u32(msg3, msg0, msg1), msg2);

    // Rounds 16..19
    e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1cq_u32(abcd, e0, tmp0);
    tmp1 = vaddq_u32(msg1, k1);
    msg0 = vsha1su1q_u32(vsha1su0q_u32(msg0, msg1, msg2), msg3);

    // Rounds 20..23
    e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1pq_u32(abcd, e1, tmp1);
    tmp0 = vaddq_u32(msg2, k1);
    msg1 = vsha1su1q_u32(vsha1su0q_u32(msg1, msg2, msg3), msg0);

    // Rounds 24..27
    e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1pq_u32(abcd, e0, tmp0);
    tmp1 = vaddq_u32(msg3, k1);
    msg2 = vsha1su1q_u32(vsha1su0q_u32(msg2, msg3, msg0), msg1);

    // Rounds 28..31
    e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1pq_u32(abcd, e1, tmp1);
    tmp0 = vaddq_u32(msg0, k1);
    msg3 = vsha1su1q_u32(vsha1su0q_u32(msg3, msg0, msg1), msg2);

    // Rounds 32..35
    e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1pq_u32(abcd, e0, tmp0);
    tmp1 = vaddq_u32(msg1, k1);
    msg0 = vsha1su1q_u32(vsha1su0q_u32(msg0, msg1, msg2), msg3);

    // Rounds 36..39
    e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1pq_u32(abcd, e1, tmp1);
    tmp0 = vaddq_u32(msg2, k2);
    msg1 = vsha1su1q_u32(vsha1su0q_u32(msg1, msg2, msg3), msg0);

    // Rounds 40..43
    e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1mq_u32(abcd, e0, tmp0);
    tmp1 = vaddq_u32(msg3, k2);
    msg2 = vsha1su1q_u32(vsha1su0q_u32(msg2, msg3, msg0), msg1);

    // Rounds 44..47
    e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1mq_u32(abcd, e1, tmp1);
    tmp0 = vaddq_u32(msg0, k2);
    msg3 = vsha1su1q_u32(vsha1su0q_u32(msg3, msg0, msg1), msg2);

    // Rounds 48..51
    e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1mq_u32(abcd, e0, tmp0);
    tmp1 = vaddq_u32(msg1, k2);
    msg0 = vsha1su1q_u32(vsha1su0q_u32(msg0, msg1, msg2), msg3);

    // Rounds 52..55
    e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1mq_u32(abcd, e1, tmp1);
    tmp0 = vaddq_u32(msg2, k2);
    msg1 = vsha1su1q_u32(vsha1su0q_u32(msg1, msg2, msg3), msg0);

    // Rounds 56..59
    e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1mq_u32(abcd, e0, tmp0);
    tmp1 = vaddq_u32(msg3, k3);
    msg2 = vsha1su1q_u32(vsha1su0q_u32(msg2, msg3, msg0), msg1);

    // Rounds 60..63
    e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1pq_u32(abcd, e1, tmp1);
    tmp0 = vaddq_u32(msg0, k3);
    msg3 = vsha1su1q_u32(vsha1su0q_u32(msg3, msg0, msg1), msg2);

    // Rounds 64..67
    e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1pq_u32(abcd, e0, tmp0);
    tmp1 = vaddq_u32(msg1, k3);

    // Rounds 68..71
    e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1pq_u32(abcd, e1, tmp1);
    tmp0 = vaddq_u32(msg2, k3);

    // Rounds 72..75
    e1 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1pq_u32(abcd, e0, tmp0);
    tmp1 = vaddq_u32(msg3, k3);

    // Rounds 76..79
    e0 = vsha1h_u32(vgetq_lane_u32(abcd, 0));
    abcd = vsha1pq_u32(abcd, e1, tmp1);

    abcd = vaddq_u32(abcd, vld1q_u32(state));
    vst1q_u32(state, abcd);
    state[4] += e0;
}
#endif

bool gHasHwAes = false;
bool gHasHwSha1 = false;

inline void sha1Transform(uint32_t state[5], const uint8_t block[64]) {
#if defined(__aarch64__)
    if (gHasHwSha1) {
        sha1TransformArmv8(state, block);
        return;
    }
#endif
    sha1TransformPortable(state, block);
}

struct HmacSha1Ctx {
    uint32_t ipadState[5];
    uint32_t opadState[5];

    void init(const uint8_t key[20]) {
        uint8_t ipad[64], opad[64];
        std::memset(ipad, 0x36, 64);
        std::memset(opad, 0x5c, 64);
        for (int i = 0; i < 20; ++i) {
            ipad[i] ^= key[i];
            opad[i] ^= key[i];
        }
        ipadState[0] = 0x67452301u; ipadState[1] = 0xEFCDAB89u;
        ipadState[2] = 0x98BADCFEu; ipadState[3] = 0x10325476u; ipadState[4] = 0xC3D2E1F0u;
        opadState[0] = 0x67452301u; opadState[1] = 0xEFCDAB89u;
        opadState[2] = 0x98BADCFEu; opadState[3] = 0x10325476u; opadState[4] = 0xC3D2E1F0u;
        sha1Transform(ipadState, ipad);
        sha1Transform(opadState, opad);
    }

    // Computes HMAC-SHA1(data[0..len) || suffix[0..suffixLen)) -> out[20]
    void compute(const uint8_t* data, size_t len, const uint8_t* suffix, size_t suffixLen, uint8_t out[20]) const {
        uint32_t st[5];
        std::memcpy(st, ipadState, sizeof(st));

        uint8_t tail[64];
        size_t pos = 0;
        while (pos + 64 <= len) {
            sha1Transform(st, data + pos);
            pos += 64;
        }
        size_t rem = len - pos;
        if (rem > 0) std::memcpy(tail, data + pos, rem);

        size_t spos = 0;
        while (spos < suffixLen) {
            size_t take = std::min(64 - rem, suffixLen - spos);
            std::memcpy(tail + rem, suffix + spos, take);
            rem += take;
            spos += take;
            if (rem == 64) {
                sha1Transform(st, tail);
                rem = 0;
            }
        }

        const uint64_t totalBits = (64ULL + len + suffixLen) * 8ULL;
        tail[rem++] = 0x80;
        if (rem > 56) {
            std::memset(tail + rem, 0, 64 - rem);
            sha1Transform(st, tail);
            rem = 0;
        }
        std::memset(tail + rem, 0, 56 - rem);
        storeBE32(tail + 56, static_cast<uint32_t>(totalBits >> 32));
        storeBE32(tail + 60, static_cast<uint32_t>(totalBits));
        sha1Transform(st, tail);

        // Outer hash: opadState + 20-byte inner digest + padding (single 64-byte block)
        uint8_t outer[64];
        for (int i = 0; i < 5; ++i) storeBE32(outer + i * 4, st[i]);
        outer[20] = 0x80;
        std::memset(outer + 21, 0, 64 - 21 - 8);
        // (64 + 20) * 8 = 672 bits = 0x2a0
        storeBE32(outer + 56, 0);
        storeBE32(outer + 60, 672u);

        uint32_t ost[5];
        std::memcpy(ost, opadState, sizeof(ost));
        sha1Transform(ost, outer);
        for (int i = 0; i < 5; ++i) storeBE32(out + i * 4, ost[i]);
    }
};

// ============================================================================
// Portable AES-256 + ARMv8 Hardware AES-256-CTR
// ============================================================================

static const uint8_t kSbox[256] = {
    0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
    0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
    0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
    0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
    0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
    0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
    0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
    0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
    0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
    0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
    0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
    0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
    0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
    0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
    0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
    0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16,
};

static const uint8_t kRcon[10] = {0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36};

struct Aes256Ctx {
    alignas(16) uint8_t rk[15][16];

    void init(const uint8_t key[32]) {
        uint8_t w[240];
        std::memcpy(w, key, 32);
        int rconIdx = 0;
        for (int i = 32; i < 240; i += 4) {
            uint8_t t0 = w[i - 4], t1 = w[i - 3], t2 = w[i - 2], t3 = w[i - 1];
            if (i % 32 == 0) {
                uint8_t tmp = t0;
                t0 = kSbox[t1] ^ kRcon[rconIdx++];
                t1 = kSbox[t2];
                t2 = kSbox[t3];
                t3 = kSbox[tmp];
            } else if (i % 32 == 16) {
                t0 = kSbox[t0]; t1 = kSbox[t1]; t2 = kSbox[t2]; t3 = kSbox[t3];
            }
            w[i + 0] = w[i - 32 + 0] ^ t0;
            w[i + 1] = w[i - 32 + 1] ^ t1;
            w[i + 2] = w[i - 32 + 2] ^ t2;
            w[i + 3] = w[i - 32 + 3] ^ t3;
        }
        std::memcpy(rk, w, 240);
    }

    static inline uint8_t xtime(uint8_t x) {
        return static_cast<uint8_t>((x << 1) ^ ((x & 0x80) ? 0x1b : 0x00));
    }

    void encryptBlockPortable(const uint8_t in[16], uint8_t out[16]) const {
        uint8_t s[16];
        for (int i = 0; i < 16; ++i) s[i] = in[i] ^ rk[0][i];
        for (int r = 1; r <= 14; ++r) {
            // SubBytes + ShiftRows
            uint8_t t[16];
            t[0]  = kSbox[s[0]];  t[1]  = kSbox[s[5]];  t[2]  = kSbox[s[10]]; t[3]  = kSbox[s[15]];
            t[4]  = kSbox[s[4]];  t[5]  = kSbox[s[9]];  t[6]  = kSbox[s[14]]; t[7]  = kSbox[s[3]];
            t[8]  = kSbox[s[8]];  t[9]  = kSbox[s[13]]; t[10] = kSbox[s[2]];  t[11] = kSbox[s[7]];
            t[12] = kSbox[s[12]]; t[13] = kSbox[s[1]];  t[14] = kSbox[s[6]];  t[15] = kSbox[s[11]];
            if (r < 14) {
                for (int c = 0; c < 4; ++c) {
                    int b = c * 4;
                    uint8_t a0 = t[b], a1 = t[b + 1], a2 = t[b + 2], a3 = t[b + 3];
                    uint8_t xo = a0 ^ a1 ^ a2 ^ a3;
                    s[b + 0] = a0 ^ xo ^ xtime(a0 ^ a1) ^ rk[r][b + 0];
                    s[b + 1] = a1 ^ xo ^ xtime(a1 ^ a2) ^ rk[r][b + 1];
                    s[b + 2] = a2 ^ xo ^ xtime(a2 ^ a3) ^ rk[r][b + 2];
                    s[b + 3] = a3 ^ xo ^ xtime(a3 ^ a0) ^ rk[r][b + 3];
                }
            } else {
                for (int i = 0; i < 16; ++i) out[i] = t[i] ^ rk[14][i];
            }
        }
    }

#if defined(__aarch64__)
    __attribute__((target("+crypto")))
    void ctrXorArmv8(const uint8_t iv[16], const uint8_t* src, uint8_t* dst, size_t len) const {
        uint8x16_t k[15];
        for (int r = 0; r < 15; ++r) k[r] = vld1q_u8(rk[r]);

        uint8_t ctr[16];
        std::memcpy(ctr, iv, 16);
        auto incCtr = [](uint8_t c[16]) {
            for (int i = 15; i >= 0; --i) {
                if (++c[i] != 0) break;
            }
        };

        size_t pos = 0;
        // Process 4 AES blocks (64 bytes) at a time to hide instruction latency
        while (pos + 64 <= len) {
            uint8x16_t b0 = vld1q_u8(ctr); incCtr(ctr);
            uint8x16_t b1 = vld1q_u8(ctr); incCtr(ctr);
            uint8x16_t b2 = vld1q_u8(ctr); incCtr(ctr);
            uint8x16_t b3 = vld1q_u8(ctr); incCtr(ctr);
            for (int r = 0; r < 13; ++r) {
                b0 = vaesmcq_u8(vaeseq_u8(b0, k[r]));
                b1 = vaesmcq_u8(vaeseq_u8(b1, k[r]));
                b2 = vaesmcq_u8(vaeseq_u8(b2, k[r]));
                b3 = vaesmcq_u8(vaeseq_u8(b3, k[r]));
            }
            b0 = veorq_u8(vaeseq_u8(b0, k[13]), k[14]);
            b1 = veorq_u8(vaeseq_u8(b1, k[13]), k[14]);
            b2 = veorq_u8(vaeseq_u8(b2, k[13]), k[14]);
            b3 = veorq_u8(vaeseq_u8(b3, k[13]), k[14]);
            vst1q_u8(dst + pos + 0,  veorq_u8(b0, vld1q_u8(src + pos + 0)));
            vst1q_u8(dst + pos + 16, veorq_u8(b1, vld1q_u8(src + pos + 16)));
            vst1q_u8(dst + pos + 32, veorq_u8(b2, vld1q_u8(src + pos + 32)));
            vst1q_u8(dst + pos + 48, veorq_u8(b3, vld1q_u8(src + pos + 48)));
            pos += 64;
        }
        while (pos < len) {
            uint8x16_t b = vld1q_u8(ctr);
            incCtr(ctr);
            for (int r = 0; r < 13; ++r) b = vaesmcq_u8(vaeseq_u8(b, k[r]));
            b = veorq_u8(vaeseq_u8(b, k[13]), k[14]);
            if (pos + 16 <= len) {
                vst1q_u8(dst + pos, veorq_u8(b, vld1q_u8(src + pos)));
                pos += 16;
            } else {
                uint8_t ks[16];
                vst1q_u8(ks, b);
                size_t rem = len - pos;
                for (size_t i = 0; i < rem; ++i) dst[pos + i] = src[pos + i] ^ ks[i];
                pos = len;
            }
        }
    }
#endif

    void ctrXor(const uint8_t iv[16], const uint8_t* src, uint8_t* dst, size_t len) const {
        if (len == 0) return;
#if defined(__aarch64__)
        if (gHasHwAes) {
            ctrXorArmv8(iv, src, dst, len);
            return;
        }
#endif
        uint8_t ctr[16], ks[16];
        std::memcpy(ctr, iv, 16);
        size_t pos = 0;
        while (pos < len) {
            encryptBlockPortable(ctr, ks);
            for (int i = 15; i >= 0; --i) {
                if (++ctr[i] != 0) break;
            }
            size_t take = std::min(static_cast<size_t>(16), len - pos);
            for (size_t i = 0; i < take; ++i) dst[pos + i] = src[pos + i] ^ ks[i];
            pos += take;
        }
    }
};

struct NativeSrtpCtx {
    Aes256Ctx rtpAes;
    HmacSha1Ctx rtpHmac;
    uint8_t rtpSalt[14];

    Aes256Ctx rtcpAes;
    HmacSha1Ctx rtcpHmac;
    uint8_t rtcpSalt[14];
};

inline void fillRtpIv(uint8_t iv[16], const uint8_t salt[14], uint32_t ssrc, uint64_t index) {
    std::memcpy(iv, salt, 14);
    iv[14] = 0; iv[15] = 0;
    iv[4] ^= static_cast<uint8_t>(ssrc >> 24);
    iv[5] ^= static_cast<uint8_t>(ssrc >> 16);
    iv[6] ^= static_cast<uint8_t>(ssrc >> 8);
    iv[7] ^= static_cast<uint8_t>(ssrc);
    for (int shift = 0; shift <= 5; ++shift) {
        iv[13 - shift] ^= static_cast<uint8_t>(index >> (8 * shift));
    }
}

inline void fillRtcpIv(uint8_t iv[16], const uint8_t salt[14], uint32_t ssrc, uint32_t index) {
    std::memcpy(iv, salt, 14);
    iv[14] = 0; iv[15] = 0;
    iv[4] ^= static_cast<uint8_t>(ssrc >> 24);
    iv[5] ^= static_cast<uint8_t>(ssrc >> 16);
    iv[6] ^= static_cast<uint8_t>(ssrc >> 8);
    iv[7] ^= static_cast<uint8_t>(ssrc);
    iv[10] ^= static_cast<uint8_t>((index >> 24) & 0x7f);
    iv[11] ^= static_cast<uint8_t>(index >> 16);
    iv[12] ^= static_cast<uint8_t>(index >> 8);
    iv[13] ^= static_cast<uint8_t>(index);
}

inline bool tagEquals10(const uint8_t* a, const uint8_t* b) {
    uint8_t diff = 0;
    for (int i = 0; i < 10; ++i) diff |= (a[i] ^ b[i]);
    return diff == 0;
}

void initHardwareCapsOnce() {
    static std::once_flag once;
    std::call_once(once, [] {
#if defined(__aarch64__)
        unsigned long hwcap = getauxval(AT_HWCAP);
        gHasHwAes = (hwcap & HWCAP_AES) != 0;
        gHasHwSha1 = (hwcap & HWCAP_SHA1) != 0;
#endif
        // Self-test AES-256 (NIST FIPS 197 Appendix C.3) and HMAC-SHA1 (RFC 2202 Case 1)
        const uint8_t aesKey[32] = {
            0x00,0x01,0x02,0x03,0x04,0x05,0x06,0x07,0x08,0x09,0x0a,0x0b,0x0c,0x0d,0x0e,0x0f,
            0x10,0x11,0x12,0x13,0x14,0x15,0x16,0x17,0x18,0x19,0x1a,0x1b,0x1c,0x1d,0x1e,0x1f
        };
        const uint8_t aesIv[16] = {
            0x00,0x11,0x22,0x33,0x44,0x55,0x66,0x77,0x88,0x99,0xaa,0xbb,0xcc,0xdd,0xee,0xff
        };
        const uint8_t aesExpected[16] = {
            0x8e,0xa2,0xb7,0xca,0x51,0x67,0x45,0xbf,0xea,0xfc,0x49,0x90,0x4b,0x49,0x60,0x89
        };
        const uint8_t zeros[16] = {0};
        uint8_t aesOut[16] = {0};
        Aes256Ctx aesCtx;
        aesCtx.init(aesKey);
        aesCtx.ctrXor(aesIv, zeros, aesOut, 16);
        if (std::memcmp(aesOut, aesExpected, 16) != 0) {
            SRTP_LOGE("AES-256 self-test FAILED! Disabling HW AES");
            gHasHwAes = false;
        }

        const uint8_t hmacKey[20] = {
            0x0b,0x0b,0x0b,0x0b,0x0b,0x0b,0x0b,0x0b,0x0b,0x0b,
            0x0b,0x0b,0x0b,0x0b,0x0b,0x0b,0x0b,0x0b,0x0b,0x0b
        };
        const uint8_t hmacMsg[8] = {'H','i',' ','T','h','e','r','e'};
        const uint8_t hmacExpected[20] = {
            0xb6,0x17,0x31,0x86,0x55,0x05,0x72,0x64,0xe2,0x8b,
            0xc0,0xb6,0xfb,0x37,0x8c,0x8e,0xf1,0x46,0xbe,0x00
        };
        uint8_t hmacOut[20] = {0};
        HmacSha1Ctx hmacCtx;
        hmacCtx.init(hmacKey);
        hmacCtx.compute(hmacMsg, 8, nullptr, 0, hmacOut);
        if (std::memcmp(hmacOut, hmacExpected, 20) != 0) {
            SRTP_LOGE("HMAC-SHA1 self-test FAILED! Disabling HW SHA1");
            gHasHwSha1 = false;
        }
        SRTP_LOGI("Native SRTP ready: hwAes=%d hwSha1=%d", gHasHwAes ? 1 : 0, gHasHwSha1 ? 1 : 0);
    });
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_app_bystarlight_blizko_crypto_NativeSrtp_nativeCreate(
        JNIEnv* env, jclass,
        jbyteArray rtpEncKey, jbyteArray rtpAuthKey, jbyteArray rtpSalt,
        jbyteArray rtcpEncKey, jbyteArray rtcpAuthKey, jbyteArray rtcpSalt) {
    initHardwareCapsOnce();
    if (!rtpEncKey || !rtpAuthKey || !rtpSalt || !rtcpEncKey || !rtcpAuthKey || !rtcpSalt) return 0;
    uint8_t re[32], ra[20], ce[32], ca[20];
    auto* ctx = new NativeSrtpCtx();
    env->GetByteArrayRegion(rtpEncKey, 0, 32, reinterpret_cast<jbyte*>(re));
    env->GetByteArrayRegion(rtpAuthKey, 0, 20, reinterpret_cast<jbyte*>(ra));
    env->GetByteArrayRegion(rtpSalt, 0, 14, reinterpret_cast<jbyte*>(ctx->rtpSalt));
    env->GetByteArrayRegion(rtcpEncKey, 0, 32, reinterpret_cast<jbyte*>(ce));
    env->GetByteArrayRegion(rtcpAuthKey, 0, 20, reinterpret_cast<jbyte*>(ca));
    env->GetByteArrayRegion(rtcpSalt, 0, 14, reinterpret_cast<jbyte*>(ctx->rtcpSalt));
    ctx->rtpAes.init(re);
    ctx->rtpHmac.init(ra);
    ctx->rtcpAes.init(ce);
    ctx->rtcpHmac.init(ca);
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_app_bystarlight_blizko_crypto_NativeSrtp_nativeDestroy(JNIEnv*, jclass, jlong handle) {
    auto* ctx = reinterpret_cast<NativeSrtpCtx*>(handle);
    delete ctx;
}

extern "C" JNIEXPORT jlong JNICALL
Java_app_bystarlight_blizko_crypto_NativeSrtp_nativeUnprotectRtp(
        JNIEnv* env, jclass, jlong handle,
        jbyteArray packetArr, jint length, jint headerLen,
        jlong ssrc, jint seq, jlong guessedRoc, jlong jumpStartRoc, jint maxJumpSteps,
        jbyteArray outArr) {
    auto* ctx = reinterpret_cast<NativeSrtpCtx*>(handle);
    if (!ctx || !packetArr || !outArr || length < 22 || length > 65535) return -1;
    const int authLen = length - 10;
    if (headerLen < 12 || headerLen > authLen) return -1;

    uint8_t stackBuf[2048];
    uint8_t* buf = stackBuf;
    uint8_t* heapBuf = nullptr;
    if (length > static_cast<int>(sizeof(stackBuf))) {
        heapBuf = new uint8_t[length];
        buf = heapBuf;
    }
    env->GetByteArrayRegion(packetArr, 0, length, reinterpret_cast<jbyte*>(buf));

    int64_t chosenRoc = -1;
    uint8_t rocBe[4];
    uint8_t tag[20];
    if (guessedRoc >= 0) {
        storeBE32(rocBe, static_cast<uint32_t>(guessedRoc));
        ctx->rtpHmac.compute(buf, static_cast<size_t>(authLen), rocBe, 4, tag);
        if (tagEquals10(buf + authLen, tag)) chosenRoc = guessedRoc;
    }
    if (chosenRoc < 0 && maxJumpSteps > 0) {
        for (int step = 0; step <= maxJumpSteps; ++step) {
            int64_t cand = jumpStartRoc + step;
            if (cand < 0 || cand == guessedRoc) continue;
            storeBE32(rocBe, static_cast<uint32_t>(cand));
            ctx->rtpHmac.compute(buf, static_cast<size_t>(authLen), rocBe, 4, tag);
            if (tagEquals10(buf + authLen, tag)) { chosenRoc = cand; break; }
        }
    }
    if (chosenRoc < 0) {
        delete[] heapBuf;
        return -1;
    }

    const int payloadLen = authLen - headerLen;
    if (payloadLen > 0) {
        const uint64_t index = (static_cast<uint64_t>(chosenRoc) << 16) | static_cast<uint32_t>(seq & 0xffff);
        uint8_t iv[16];
        fillRtpIv(iv, ctx->rtpSalt, static_cast<uint32_t>(ssrc), index);
        ctx->rtpAes.ctrXor(iv, buf + headerLen, buf + headerLen, static_cast<size_t>(payloadLen));
    }
    env->SetByteArrayRegion(outArr, 0, authLen, reinterpret_cast<const jbyte*>(buf));
    delete[] heapBuf;
    return static_cast<jlong>(chosenRoc);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_app_bystarlight_blizko_crypto_NativeSrtp_nativeProtectRtp(
        JNIEnv* env, jclass, jlong handle,
        jbyteArray packetArr, jint length, jint headerLen,
        jlong ssrc, jint seq, jlong roc,
        jbyteArray outArr) {
    auto* ctx = reinterpret_cast<NativeSrtpCtx*>(handle);
    if (!ctx || !packetArr || !outArr || length < 12 || length > 65525 || headerLen > length) return JNI_FALSE;

    uint8_t stackBuf[2064];
    uint8_t* buf = stackBuf;
    uint8_t* heapBuf = nullptr;
    if (length + 10 > static_cast<int>(sizeof(stackBuf))) {
        heapBuf = new uint8_t[length + 10];
        buf = heapBuf;
    }
    env->GetByteArrayRegion(packetArr, 0, length, reinterpret_cast<jbyte*>(buf));
    const int payloadLen = length - headerLen;
    if (payloadLen > 0) {
        const uint64_t index = (static_cast<uint64_t>(roc) << 16) | static_cast<uint32_t>(seq & 0xffff);
        uint8_t iv[16];
        fillRtpIv(iv, ctx->rtpSalt, static_cast<uint32_t>(ssrc), index);
        ctx->rtpAes.ctrXor(iv, buf + headerLen, buf + headerLen, static_cast<size_t>(payloadLen));
    }
    uint8_t rocBe[4], tag[20];
    storeBE32(rocBe, static_cast<uint32_t>(roc));
    ctx->rtpHmac.compute(buf, static_cast<size_t>(length), rocBe, 4, tag);
    std::memcpy(buf + length, tag, 10);
    env->SetByteArrayRegion(outArr, 0, length + 10, reinterpret_cast<const jbyte*>(buf));
    delete[] heapBuf;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_app_bystarlight_blizko_crypto_NativeSrtp_nativeUnprotectRtcp(
        JNIEnv* env, jclass, jlong handle,
        jbyteArray packetArr, jint length, jlong ssrc, jlong index, jboolean encrypted,
        jbyteArray outArr) {
    auto* ctx = reinterpret_cast<NativeSrtpCtx*>(handle);
    if (!ctx || !packetArr || !outArr || length < 22 || length > 65535) return JNI_FALSE;
    const int trailerPos = length - 14;
    const int tagPos = length - 10;

    uint8_t stackBuf[2048];
    uint8_t* buf = stackBuf;
    uint8_t* heapBuf = nullptr;
    if (length > static_cast<int>(sizeof(stackBuf))) {
        heapBuf = new uint8_t[length];
        buf = heapBuf;
    }
    env->GetByteArrayRegion(packetArr, 0, length, reinterpret_cast<jbyte*>(buf));
    uint8_t tag[20];
    ctx->rtcpHmac.compute(buf, static_cast<size_t>(tagPos), nullptr, 0, tag);
    if (!tagEquals10(buf + tagPos, tag)) {
        delete[] heapBuf;
        return JNI_FALSE;
    }
    const int bodyLen = trailerPos - 8;
    if (encrypted && bodyLen > 0) {
        uint8_t iv[16];
        fillRtcpIv(iv, ctx->rtcpSalt, static_cast<uint32_t>(ssrc), static_cast<uint32_t>(index));
        ctx->rtcpAes.ctrXor(iv, buf + 8, buf + 8, static_cast<size_t>(bodyLen));
    }
    env->SetByteArrayRegion(outArr, 0, trailerPos, reinterpret_cast<const jbyte*>(buf));
    delete[] heapBuf;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_app_bystarlight_blizko_crypto_NativeSrtp_nativeProtectRtcp(
        JNIEnv* env, jclass, jlong handle,
        jbyteArray packetArr, jint length, jlong ssrc, jlong index,
        jbyteArray outArr) {
    auto* ctx = reinterpret_cast<NativeSrtpCtx*>(handle);
    if (!ctx || !packetArr || !outArr || length < 8 || length > 65521) return JNI_FALSE;

    uint8_t stackBuf[2064];
    uint8_t* buf = stackBuf;
    uint8_t* heapBuf = nullptr;
    if (length + 14 > static_cast<int>(sizeof(stackBuf))) {
        heapBuf = new uint8_t[length + 14];
        buf = heapBuf;
    }
    env->GetByteArrayRegion(packetArr, 0, length, reinterpret_cast<jbyte*>(buf));
    const int bodyLen = length - 8;
    if (bodyLen > 0) {
        uint8_t iv[16];
        fillRtcpIv(iv, ctx->rtcpSalt, static_cast<uint32_t>(ssrc), static_cast<uint32_t>(index));
        ctx->rtcpAes.ctrXor(iv, buf + 8, buf + 8, static_cast<size_t>(bodyLen));
    }
    storeBE32(buf + length, 0x80000000u | static_cast<uint32_t>(index));
    uint8_t tag[20];
    ctx->rtcpHmac.compute(buf, static_cast<size_t>(length + 4), nullptr, 0, tag);
    std::memcpy(buf + length + 4, tag, 10);
    env->SetByteArrayRegion(outArr, 0, length + 14, reinterpret_cast<const jbyte*>(buf));
    delete[] heapBuf;
    return JNI_TRUE;
}
