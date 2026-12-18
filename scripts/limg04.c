// LIMG04: Production 100% Bit-Exact Lossless Gray / RGB / RGBA Codec
// - Freestanding zero-WASI-import WASM32 decoder (~3.9 KB XZ, ~20 MB peak arena)
// - Native C encoder with single-image & high-speed stdin --batch multi-flag selector + bit-exact verify
//
// Format header (5 bytes):
//   [0..1] uint16 LE width  (1..16384)
//   [2..3] uint16 LE height (1..16384)
//   [4]    uint8 flags:
//            bits 0..1: cc_mode (0=online LMS, 1=TileCC 16x16, 2=TileCC 32x32, 3=None/Gray)
//            bit 2 (4): use_hash (4 context hashes: H3(W,NW,N), H2(W,N), H_W2(W,WW), H_N2(N,NN))
//            bit 3 (8): 12 spatial 2D candidate offsets (else 8)
//            bit 4 (16): post-(W,N) candidate match gate
//            bits 5..6: channels (0=RGB 3ch, 1=Gray 1ch [32], 2=RGBA 4ch [64])
//            bit 7 (128): fast residual model adaptation (step=6, max_tot=3072 vs 4/2048)
//   [5..]  32-bit carry-propagating range-coded bitstream

#pragma STDC FP_CONTRACT OFF
#include <stdint.h>
#include <stddef.h>

#ifdef LIMG_WASM
extern unsigned char __heap_base;
static uintptr_t g_heap_ptr = 0;

static void arena_reset(void) {
    g_heap_ptr = ((uintptr_t)&__heap_base + 15u) & ~(uintptr_t)15u;
}
static void *arena_alloc(size_t n) {
    if (!g_heap_ptr) arena_reset();
    size_t aligned = (n + 15u) & ~(size_t)15u;
    void *p = (void *)g_heap_ptr;
    g_heap_ptr += aligned;
    uintptr_t cur_bytes = (uintptr_t)__builtin_wasm_memory_size(0) << 16;
    if (g_heap_ptr > cur_bytes) {
        size_t need_pages = (size_t)((g_heap_ptr - cur_bytes + 65535u) >> 16);
        if (__builtin_wasm_memory_grow(0, need_pages) == (size_t)-1) return NULL;
    }
    return p;
}
static void *arena_calloc(size_t cnt, size_t sz) {
    size_t tot = cnt * sz;
    uint8_t *p = (uint8_t *)arena_alloc(tot);
    if (!p) return NULL;
    for (size_t i = 0; i < tot; i++) p[i] = 0;
    return p;
}
__attribute__((export_name("limg_reset"))) void limg_reset(void) { arena_reset(); }
__attribute__((export_name("limg_alloc"))) void *limg_alloc(size_t n) { return arena_alloc(n); }
#else
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
static void *arena_alloc(size_t n) { return malloc(n); }
static void *arena_calloc(size_t c, size_t s) { return calloc(c, s); }
#endif

// ---- 32-bit Carry-Propagating Range Coder ----
#define RC_TOP (1u << 24)

typedef struct {
    uint8_t *buf;
    size_t pos;
    uint64_t low;
    uint32_t range;
    uint32_t cache_sz;
    uint8_t cache;
    int started;
} RangeEnc;

typedef struct {
    const uint8_t *buf;
    size_t pos, len;
    uint32_t range, code;
} RangeDec;

#ifndef LIMG_WASM
static inline void rc_enc_init(RangeEnc *e, uint8_t *buf) {
    e->buf = buf; e->pos = 0; e->low = 0; e->range = 0xFFFFFFFFu;
    e->cache_sz = 1; e->cache = 0; e->started = 0;
}
static inline void rc_enc_shift(RangeEnc *e) {
    if ((uint32_t)e->low < 0xFF000000u || (e->low >> 32) != 0) {
        uint8_t carry = (uint8_t)(e->low >> 32);
        if (e->started) {
            e->buf[e->pos++] = (uint8_t)(e->cache + carry);
            while (--e->cache_sz > 0) e->buf[e->pos++] = (uint8_t)(0xFFu + carry);
        } else {
            e->started = 1;
            while (--e->cache_sz > 0) e->buf[e->pos++] = (uint8_t)(0xFFu + carry);
        }
        e->cache = (uint8_t)((e->low >> 24) & 0xFFu);
        e->cache_sz = 1;
    } else {
        e->cache_sz++;
    }
    e->low = (e->low & 0x00FFFFFFu) << 8;
}
static inline void rc_enc_norm(RangeEnc *e) {
    while (e->range < RC_TOP) { e->range <<= 8; rc_enc_shift(e); }
}
static inline void rc_enc_sym(RangeEnc *e, uint32_t cum, uint32_t freq, uint32_t tot) {
    uint32_t step = e->range / tot;
    e->low += (uint64_t)cum * step;
    e->range = (cum + freq == tot) ? (e->range - cum * step) : (freq * step);
    rc_enc_norm(e);
}
static inline void rc_enc_bit(RangeEnc *e, uint16_t *p12, int bit) {
    uint32_t bound = (e->range >> 12) * (*p12);
    if (bit == 0) {
        e->range = bound;
        *p12 += (uint16_t)((4096 - *p12) >> 5);
    } else {
        e->low += bound;
        e->range -= bound;
        *p12 -= (uint16_t)(*p12 >> 5);
    }
    rc_enc_norm(e);
}
static inline void rc_enc_bits(RangeEnc *e, uint32_t val, int nbits) {
    if (!nbits) return;
    uint32_t step = e->range >> nbits;
    e->low += (uint64_t)val * step;
    e->range = step;
    rc_enc_norm(e);
}
static inline size_t rc_enc_finish(RangeEnc *e) {
    for (int i = 0; i < 5; i++) rc_enc_shift(e);
    return e->pos;
}
#endif

static inline void rc_dec_init(RangeDec *d, const uint8_t *buf, size_t len) {
    d->buf = buf; d->pos = 0; d->len = len; d->range = 0xFFFFFFFFu; d->code = 0;
    for (int i = 0; i < 4; i++) d->code = (d->code << 8) | (d->pos < d->len ? d->buf[d->pos++] : 0);
}
static inline void rc_dec_norm(RangeDec *d) {
    while (d->range < RC_TOP) {
        d->code = (d->code << 8) | (d->pos < d->len ? d->buf[d->pos++] : 0);
        d->range <<= 8;
    }
}
static inline int rc_dec_bit(RangeDec *d, uint16_t *p12) {
    uint32_t bound = (d->range >> 12) * (*p12);
    int bit;
    if (d->code < bound) {
        bit = 0;
        d->range = bound;
        *p12 += (uint16_t)((4096 - *p12) >> 5);
    } else {
        bit = 1;
        d->code -= bound;
        d->range -= bound;
        *p12 -= (uint16_t)(*p12 >> 5);
    }
    rc_dec_norm(d);
    return bit;
}
static inline uint32_t rc_dec_bits(RangeDec *d, int nbits) {
    if (!nbits) return 0;
    uint32_t step = d->range >> nbits;
    uint32_t val = d->code / step;
    uint32_t mask = (1u << nbits) - 1u;
    if (val > mask) val = mask;
    d->code -= val * step;
    d->range = step;
    rc_dec_norm(d);
    return val;
}

// ---- Adaptive Multi-Symbol Model ----
#define MAX_SYMS 18
typedef struct {
    uint16_t freq[MAX_SYMS];
    uint32_t tot;
    uint16_t nsyms, step, max_tot;
} AdaptModel;

static void am_init(AdaptModel *m, int nsyms, uint16_t step, uint16_t max_tot) {
    m->nsyms = (uint16_t)nsyms; m->step = step; m->max_tot = max_tot;
    m->tot = (uint32_t)nsyms;
    for (int i = 0; i < nsyms; i++) m->freq[i] = 1;
}
static inline void am_update(AdaptModel *m, int sym) {
    m->freq[sym] += m->step;
    m->tot += m->step;
    if (m->tot >= m->max_tot) {
        uint32_t t = 0;
        for (int i = 0; i < m->nsyms; i++) {
            uint16_t f = (m->freq[i] + 1) >> 1;
            m->freq[i] = f;
            t += f;
        }
        m->tot = t;
    }
}
#ifndef LIMG_WASM
static inline void am_encode(RangeEnc *e, AdaptModel *m, int sym) {
    uint32_t cum = 0;
    for (int i = 0; i < sym; i++) cum += m->freq[i];
    rc_enc_sym(e, cum, m->freq[sym], m->tot);
    am_update(m, sym);
}
#endif
static inline int am_decode(RangeDec *d, AdaptModel *m) {
    uint32_t step = d->range / m->tot;
    uint32_t target = d->code / step;
    if (target >= m->tot) target = m->tot - 1;
    uint32_t cum = 0;
    int sym = 0;
    const uint16_t *fr = m->freq;
    int last = m->nsyms - 1;
    while (sym < last) {
        uint32_t f = fr[sym];
        if (cum + f > target) break;
        cum += f;
        sym++;
    }
    d->code -= cum * step;
    d->range = (cum + fr[sym] == m->tot) ? (d->range - cum * step) : (fr[sym] * step);
    rc_dec_norm(d);
    am_update(m, sym);
    return sym;
}

#ifndef LIMG_WASM
static inline void enc_bounded_err(RangeEnc *e, AdaptModel *m_mag, uint16_t *p_sign, int pred, int val) {
    int diff = val - pred, neg = (diff < 0);
    uint32_t mag = (uint32_t)(neg ? -diff : diff);
    if (mag < 8) {
        am_encode(e, m_mag, (int)mag);
    } else {
        int msb = 31 - __builtin_clz(mag), eb = msb - 1;
        am_encode(e, m_mag, 8 + (msb - 3) * 2 + (int)((mag >> eb) & 1u));
        rc_enc_bits(e, mag & ((1u << eb) - 1u), eb);
    }
    if (mag > 0 && pred + (int)mag <= 255 && pred - (int)mag >= 0) rc_enc_bit(e, p_sign, neg);
}
static inline void enc_i8(RangeEnc *e, AdaptModel *m_mag, uint16_t *p_sign, int8_t err) {
    int v = (int)err, neg = (v < 0);
    uint32_t mag = (uint32_t)(neg ? -v : v);
    if (mag < 8) am_encode(e, m_mag, (int)mag);
    else if (mag == 128) { am_encode(e, m_mag, 16); return; }
    else {
        int msb = 31 - __builtin_clz(mag), eb = msb - 1;
        am_encode(e, m_mag, 8 + (msb - 3) * 2 + (int)((mag >> eb) & 1u));
        rc_enc_bits(e, mag & ((1u << eb) - 1u), eb);
    }
    if (mag > 0) rc_enc_bit(e, p_sign, neg);
}
#endif

static inline int dec_bounded_err(RangeDec *d, AdaptModel *m_mag, uint16_t *p_sign, int pred) {
    int tok = am_decode(d, m_mag);
    uint32_t mag;
    if (tok < 8) mag = (uint32_t)tok;
    else {
        int k = tok - 8, msb = 3 + (k >> 1), eb = msb - 1;
        mag = ((2u + (uint32_t)(k & 1)) << eb) | rc_dec_bits(d, eb);
    }
    if (mag == 0) return pred;
    int cp = (pred + (int)mag <= 255), cn = (pred - (int)mag >= 0);
    int neg = (cp && cn) ? rc_dec_bit(d, p_sign) : (cn ? 1 : 0);
    return neg ? (pred - (int)mag) : (pred + (int)mag);
}
static inline int8_t dec_i8(RangeDec *d, AdaptModel *m_mag, uint16_t *p_sign) {
    int tok = am_decode(d, m_mag);
    uint32_t mag;
    if (tok < 8) mag = (uint32_t)tok;
    else if (tok == 16) return (int8_t)-128;
    else {
        int k = tok - 8, msb = 3 + (k >> 1), eb = msb - 1;
        mag = ((2u + (uint32_t)(k & 1)) << eb) | rc_dec_bits(d, eb);
    }
    if (mag == 0) return 0;
    return (int8_t)(rc_dec_bit(d, p_sign) ? -(int)mag : (int)mag);
}

static inline int iabs(int x) { return x < 0 ? -x : x; }
static inline int iclamp(int x, int lo, int hi) { return x < lo ? lo : (x > hi ? hi : x); }
static inline int med3(int W, int N, int NW) {
    int mx = W > N ? W : N, mn = W < N ? W : N;
    return (NW >= mx) ? mn : ((NW <= mn) ? mx : (W + N - NW));
}
static inline int bin6(int v, int t0, int t1, int t2, int t3, int t4) {
    return (v >= t0) + (v >= t1) + (v >= t2) + (v >= t3) + (v >= t4);
}
static inline int sign3(int v) { return (v > 0) ? 2 : ((v < 0) ? 0 : 1); }

#define CTX_HASH_BITS 14
#define CTX_HASH_SIZE (1 << CTX_HASH_BITS)
static inline uint32_t hash2(uint32_t a, uint32_t b) {
    return ((a * 0x9e3779b1u) ^ (b * 0x85ebca77u)) >> (32 - CTX_HASH_BITS);
}
static inline uint32_t hash3(uint32_t a, uint32_t b, uint32_t c) {
    return ((a * 0x9e3779b1u) ^ (b * 0x85ebca77u) ^ (c * 0xc2b2ae3du)) >> (32 - CTX_HASH_BITS);
}

#define MAX_CANDS 16

static inline uint32_t load_ptr(const uint8_t *p, int chs) {
    if (chs == 3) return 0xFF000000u | ((uint32_t)p[0] << 16) | ((uint32_t)p[1] << 8) | p[2];
    if (chs == 4) return ((uint32_t)p[3] << 24) | ((uint32_t)p[0] << 16) | ((uint32_t)p[1] << 8) | p[2];
    return (uint32_t)p[0];
}

// Fast candidate gather using already-loaded primary neighbors & hoisted row pointers!
#define PUSH_CAND(VAL, ID) do { \
    uint32_t _v = (VAL); int _dup = 0; \
    for (int _j = 0; _j < n; _j++) { if (c_px[_j] == _v) { _dup = 1; break; } } \
    if (!_dup) { c_px[n] = _v; c_id[n] = (uint8_t)(ID); n++; } \
} while (0)

static inline int gather_cands_fast(
    const uint8_t *r0, const uint8_t *r1, const uint8_t *r2, const uint8_t *r3,
    int w, int chs, int x, int y, int n_spat, int use_hash,
    uint32_t pW, uint32_t pN, uint32_t pNW, uint32_t pWW, uint32_t pNN,
    uint32_t pH3, uint32_t pH2, uint32_t pHW2, uint32_t pHN2,
    uint32_t *c_px, uint8_t *c_id
) {
    int n = 0;
    int xc = x * chs;
    if (x > 0) { c_px[0] = pW; c_id[0] = 0; n = 1; }
    if (y > 0) { PUSH_CAND(pN, 1); }
    if (x > 0 && y > 0) { PUSH_CAND(pNW, 2); }
    if (y > 0 && x + 1 < w) { PUSH_CAND(load_ptr(r1 + xc + chs, chs), 3); }
    if (x >= 2) { PUSH_CAND(pWW, 4); }
    if (y >= 2) { PUSH_CAND(pNN, 5); }
    if (y > 0) {
        if (x >= 2) { PUSH_CAND(load_ptr(r1 + xc - 2 * chs, chs), 6); }
        if (x + 2 < w) { PUSH_CAND(load_ptr(r1 + xc + 2 * chs, chs), 7); }
    }
    if (n_spat > 8) {
        if (y >= 2) {
            if (x > 0) { PUSH_CAND(load_ptr(r2 + xc - chs, chs), 8); }
            if (x + 1 < w) { PUSH_CAND(load_ptr(r2 + xc + chs, chs), 9); }
        }
        if (x >= 3) { PUSH_CAND(load_ptr(r0 + xc - 3 * chs, chs), 10); }
        if (y >= 3) { PUSH_CAND(load_ptr(r3 + xc, chs), 11); }
    }
    if (use_hash) {
        if (x > 0 && y > 0) { PUSH_CAND(pH3, 12); PUSH_CAND(pH2, 13); }
        if (x >= 2) { PUSH_CAND(pHW2, 14); }
        if (y >= 2) { PUSH_CAND(pHN2, 15); }
    }
    return n;
}
#undef PUSH_CAND

#ifndef LIMG_WASM
static void compute_tile_cc_reg(const uint8_t *img, int w, int h, int chs, int tshift, int reg_prior,
                                int8_t *k_gr, int8_t *k_gb, int8_t *k_rb) {
    int ts = 1 << tshift, tw = (w + ts - 1) >> tshift, th = (h + ts - 1) >> tshift;
    for (int ty = 0; ty < th; ty++) {
        for (int tx = 0; tx < tw; tx++) {
            int ti = ty * tw + tx;
            int pr_gr = (tx > 0) ? k_gr[ti - 1] : (ty > 0 ? k_gr[ti - tw] : 32);
            int pr_gb = (tx > 0) ? k_gb[ti - 1] : (ty > 0 ? k_gb[ti - tw] : 32);
            int pr_rb = (tx > 0) ? k_rb[ti - 1] : (ty > 0 ? k_rb[ti - tw] : 0);
            double prior = (double)reg_prior, gg = prior, rg = prior * (pr_gr / 32.0), bg = prior * (pr_gb / 32.0);
            int y0 = ty << tshift, y1 = (y0 + ts < h) ? y0 + ts : h;
            int x0 = tx << tshift, x1 = (x0 + ts < w) ? x0 + ts : w;
            for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) {
                int idx = (y * w + x) * chs;
                int rW = x ? img[idx-chs] : 0, gW = x ? img[idx-chs+1] : 0, bW = x ? img[idx-chs+2] : 0;
                int rN = y ? img[idx-w*chs] : 0, gN = y ? img[idx-w*chs+1] : 0, bN = y ? img[idx-w*chs+2] : 0;
                int rNW = (x&&y) ? img[idx-w*chs-chs] : 0, gNW = (x&&y) ? img[idx-w*chs-chs+1] : 0, bNW = (x&&y) ? img[idx-w*chs-chs+2] : 0;
                int er = img[idx] - med3(rW, rN, rNW), eg = img[idx+1] - med3(gW, gN, gNW), eb = img[idx+2] - med3(bW, bN, bNW);
                gg += (double)eg * eg; rg += (double)er * eg; bg += (double)eb * eg;
            }
            int kgr = iclamp((int)(32.0 * rg / gg + (rg >= 0 ? 0.5 : -0.5)), -64, 63);
            int kgb = iclamp((int)(32.0 * bg / gg + (bg >= 0 ? 0.5 : -0.5)), -64, 63);
            double r2r2 = prior, b1r2 = prior * (pr_rb / 32.0);
            for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) {
                int idx = (y * w + x) * chs;
                int rW = x ? img[idx-chs] : 0, gW = x ? img[idx-chs+1] : 0, bW = x ? img[idx-chs+2] : 0;
                int rN = y ? img[idx-w*chs] : 0, gN = y ? img[idx-w*chs+1] : 0, bN = y ? img[idx-w*chs+2] : 0;
                int rNW = (x&&y) ? img[idx-w*chs-chs] : 0, gNW = (x&&y) ? img[idx-w*chs-chs+1] : 0, bNW = (x&&y) ? img[idx-w*chs-chs+2] : 0;
                int er = img[idx] - med3(rW, rN, rNW), eg = img[idx+1] - med3(gW, gN, gNW), eb = img[idx+2] - med3(bW, bN, bNW);
                int r2 = er - ((kgr * eg + 16) >> 5), b1 = eb - ((kgb * eg + 16) >> 5);
                r2r2 += (double)r2 * r2; b1r2 += (double)b1 * r2;
            }
            k_gr[ti] = (int8_t)kgr; k_gb[ti] = (int8_t)kgb;
            k_rb[ti] = (int8_t)iclamp((int)(32.0 * b1r2 / r2r2 + (b1r2 >= 0 ? 0.5 : -0.5)), -64, 63);
        }
    }
}

size_t limg4_encode(const uint8_t *img, int w, int h, int flags, int reg_prior, uint8_t *out) {
    int cc_mode = flags & 3, use_hash = (flags & 4) != 0, n_spat = (flags & 8) ? 12 : 8, use_gate = (flags & 16) != 0;
    int ch_code = (flags >> 5) & 3, chs = (ch_code == 1) ? 1 : ((ch_code == 2) ? 4 : 3);
    uint16_t am_step = (flags & 128) ? 6 : 4, am_max = (flags & 128) ? 3072 : 2048;
    int tshift = (cc_mode == 1) ? 4 : 5;
    out[0] = (uint8_t)(w & 255); out[1] = (uint8_t)(w >> 8);
    out[2] = (uint8_t)(h & 255); out[3] = (uint8_t)(h >> 8);
    out[4] = (uint8_t)flags;

    RangeEnc rc; rc_enc_init(&rc, out + 5);
    int tw = (w + (1 << tshift) - 1) >> tshift, th = (h + (1 << tshift) - 1) >> tshift;
    int8_t *k_gr_t = NULL, *k_gb_t = NULL, *k_rb_t = NULL;
    if (chs >= 3 && (cc_mode == 1 || cc_mode == 2)) {
        k_gr_t = (int8_t *)arena_alloc((size_t)tw * th);
        k_gb_t = (int8_t *)arena_alloc((size_t)tw * th);
        k_rb_t = (int8_t *)arena_alloc((size_t)tw * th);
        compute_tile_cc_reg(img, w, h, chs, tshift, reg_prior, k_gr_t, k_gb_t, k_rb_t);
        AdaptModel mcc; am_init(&mcc, 17, 4, 2048); uint16_t ps_cc = 2048;
        for (int ch = 0; ch < 3; ch++) {
            int8_t *arr = (ch == 0) ? k_gr_t : (ch == 1 ? k_gb_t : k_rb_t);
            for (int ty = 0; ty < th; ty++) for (int tx = 0; tx < tw; tx++) {
                int ti = ty * tw + tx;
                int pr = (tx > 0) ? arr[ti - 1] : (ty > 0 ? arr[ti - tw] : (ch == 2 ? 0 : 32));
                enc_i8(&rc, &mcc, &ps_cc, (int8_t)(arr[ti] - pr));
            }
        }
    }

    int p_stride = MAX_CANDS + 1;
    uint16_t *p_cand = (uint16_t *)arena_alloc((size_t)96 * p_stride * sizeof(uint16_t));
    for (int i = 0; i < 96 * p_stride; i++) p_cand[i] = 2048;
    AdaptModel m_g[36], m_r[36], m_b[36], m_a[12];
    uint16_t ps_g[36 * 9], ps_r[36 * 9], ps_b[36 * 9], ps_a[12];
    for (int i = 0; i < 36; i++) {
        am_init(&m_g[i], 18, am_step, am_max);
        am_init(&m_r[i], 18, am_step, am_max);
        am_init(&m_b[i], 18, am_step, am_max);
    }
    for (int i = 0; i < 36 * 9; i++) { ps_g[i] = 2048; ps_r[i] = 2048; ps_b[i] = 2048; }
    for (int i = 0; i < 12; i++) { am_init(&m_a[i], 18, am_step, am_max); ps_a[i] = 2048; }

    uint8_t *hit_row = (uint8_t *)arena_calloc((size_t)w * 2, 1);
    int16_t *eg_row = (int16_t *)arena_calloc((size_t)w * 2, sizeof(int16_t));
    int16_t *er_row = (int16_t *)arena_calloc((size_t)w * 2, sizeof(int16_t));
    int16_t *eb_row = (int16_t *)arena_calloc((size_t)w * 2, sizeof(int16_t));
    uint32_t *h2_tbl = use_hash ? (uint32_t *)arena_calloc(CTX_HASH_SIZE, sizeof(uint32_t)) : NULL;
    uint32_t *h3_tbl = use_hash ? (uint32_t *)arena_calloc(CTX_HASH_SIZE, sizeof(uint32_t)) : NULL;
    uint32_t *hw2_tbl = use_hash ? (uint32_t *)arena_calloc(CTX_HASH_SIZE, sizeof(uint32_t)) : NULL;
    uint32_t *hn2_tbl = use_hash ? (uint32_t *)arena_calloc(CTX_HASH_SIZE, sizeof(uint32_t)) : NULL;
    int32_t lms_gr = 256, lms_gb = 256, lms_rb = 0;
    int stride = w * chs;

    for (int y = 0; y < h; y++) {
        int cr = (y & 1) * w, pr = ((y ^ 1) & 1) * w;
        const uint8_t *r0 = img + (size_t)y * stride;
        const uint8_t *r1 = y ? r0 - stride : NULL;
        const uint8_t *r2 = (y >= 2) ? r1 - stride : NULL;
        const uint8_t *r3 = (y >= 3) ? r2 - stride : NULL;
        uint32_t pW = 0, pWW = 0;
        for (int x = 0; x < w; x++) {
            int xc = x * chs;
            uint32_t px = load_ptr(r0 + xc, chs);
            uint32_t pN = y ? load_ptr(r1 + xc, chs) : 0;
            uint32_t pNW = (x && y) ? load_ptr(r1 + xc - chs, chs) : 0;
            uint32_t pNN = (y >= 2) ? load_ptr(r2 + xc, chs) : pN;
            uint32_t h2k = 0, h3k = 0, hw2k = 0, hn2k = 0, pH2 = 0, pH3 = 0, pHW2 = 0, pHN2 = 0;
            if (use_hash) {
                if (x > 0 && y > 0) { h2k = hash2(pW, pN); pH2 = h2_tbl[h2k]; h3k = hash3(pW, pNW, pN); pH3 = h3_tbl[h3k]; }
                if (x >= 2) { hw2k = hash2(pW, pWW); pHW2 = hw2_tbl[hw2k]; }
                if (y >= 2) { hn2k = hash2(pN, pNN); pHN2 = hn2_tbl[hn2k]; }
            }
            uint32_t c_px[MAX_CANDS]; uint8_t c_id[MAX_CANDS];
            int nc = gather_cands_fast(r0, r1, r2, r3, w, chs, x, y, n_spat, use_hash,
                                       pW, pN, pNW, pWW, pNN, pH3, pH2, pHW2, pHN2, c_px, c_id);

            int gW, gN, gNW, gNE, rW=0, rN=0, rNW=0, rNE=0, bW=0, bN=0, bNW=0, bNE=0, aW=255, aN=255, aNW=255, aNE=255;
            int G, R=0, B=0, A=255;
            if (chs == 1) {
                G = r0[x]; gW = x ? r0[x-1] : 0; gN = y ? r1[x] : 0; gNW = (x&&y) ? r1[x-1] : 0; gNE = (x+1<w&&y) ? r1[x+1] : gN;
            } else {
                R = r0[xc]; G = r0[xc+1]; B = r0[xc+2]; A = (chs == 4) ? r0[xc+3] : 255;
                rW = x ? r0[xc-chs] : 0; gW = x ? r0[xc-chs+1] : 0; bW = x ? r0[xc-chs+2] : 0; aW = (chs==4&&x) ? r0[xc-chs+3] : 255;
                rN = y ? r1[xc] : 0; gN = y ? r1[xc+1] : 0; bN = y ? r1[xc+2] : 0; aN = (chs==4&&y) ? r1[xc+3] : 255;
                rNW = (x&&y) ? r1[xc-chs] : 0; gNW = (x&&y) ? r1[xc-chs+1] : 0; bNW = (x&&y) ? r1[xc-chs+2] : 0; aNW = (chs==4&&x&&y) ? r1[xc-chs+3] : 255;
                rNE = (x+1<w&&y) ? r1[xc+chs] : rN; gNE = (x+1<w&&y) ? r1[xc+chs+1] : gN; bNE = (x+1<w&&y) ? r1[xc+chs+2] : bN; aNE = (chs==4&&x+1<w&&y) ? r1[xc+chs+3] : aN;
            }

            int gg = iabs(gW - gNW) + iabs(gN - gNW) + iabs(gNE - gN);
            int gr = (chs >= 3) ? (iabs(rW - rNW) + iabs(rN - rNW) + iabs(rNE - rN)) : 0;
            int gb = (chs >= 3) ? (iabs(bW - bNW) + iabs(bN - bNW) + iabs(bNE - bN)) : 0;
            int gtot = gg + gr + gb, gtier = (gtot == 0) ? 0 : ((gtot < (chs == 1 ? 10 : 30)) ? 1 : 2);
            int hW = x ? hit_row[cr + x - 1] : 3, hN = y ? hit_row[pr + x] : 3;
            int base_ctx = (((hW * 4 + hN) * 3 + gtier) * 2 + (pW == pN)) * p_stride;

            int matched_cid = -1, ci = 0;
            while (ci < nc && c_id[ci] <= 1) {
                int hit = (c_px[ci] == px); rc_enc_bit(&rc, &p_cand[base_ctx + c_id[ci]], hit);
                if (hit) { matched_cid = c_id[ci]; break; }
                ci++;
            }
            if (matched_cid < 0 && ci < nc) {
                int do_rest = 1;
                if (use_gate) {
                    int any_rest = 0; for (int k = ci; k < nc; k++) if (c_px[k] == px) { any_rest = 1; break; }
                    rc_enc_bit(&rc, &p_cand[base_ctx + MAX_CANDS], any_rest); do_rest = any_rest;
                }
                if (do_rest) {
                    for (; ci < nc; ci++) {
                        if (use_gate && ci == nc - 1) { matched_cid = c_id[ci]; break; }
                        int hit = (c_px[ci] == px); rc_enc_bit(&rc, &p_cand[base_ctx + c_id[ci]], hit);
                        if (hit) { matched_cid = c_id[ci]; break; }
                    }
                }
            }
            hit_row[cr + x] = (matched_cid == 0) ? 0 : ((matched_cid == 1) ? 1 : ((matched_cid >= 0) ? 2 : 3));

            int prG = med3(gW, gN, gNW), eg = G - prG, er2 = 0, eb2 = 0;
            if (chs >= 3) {
                int kgr = 32, kgb = 32, krb = 0;
                if (cc_mode == 1 || cc_mode == 2) { int ti = (y >> tshift) * tw + (x >> tshift); kgr = k_gr_t[ti]; kgb = k_gb_t[ti]; krb = k_rb_t[ti]; }
                else if (cc_mode == 0) { kgr = lms_gr >> 3; kgb = lms_gb >> 3; krb = lms_rb >> 3; }
                int prR_eff = iclamp(med3(rW, rN, rNW) + ((kgr * eg + 16) >> 5), 0, 255); er2 = R - prR_eff;
                int prB_eff = iclamp(med3(bW, bN, bNW) + ((kgb * eg + krb * er2 + 16) >> 5), 0, 255); eb2 = B - prB_eff;
                if (matched_cid < 0) {
                    int egW = x ? eg_row[cr + x - 1] : 0, egN = y ? eg_row[pr + x] : 0;
                    int erW = x ? er_row[cr + x - 1] : 0, erN = y ? er_row[pr + x] : 0;
                    int ebW = x ? eb_row[cr + x - 1] : 0, ebN = y ? eb_row[pr + x] : 0;
                    int gmax = gg; if (gr > gmax) gmax = gr; if (gb > gmax) gmax = gb;
                    int cg = bin6((gg * 3 + gmax) >> 2, 1, 4, 12, 32, 80) * 6 + bin6(iabs(egW) > iabs(egN) ? iabs(egW) : iabs(egN), 1, 2, 5, 11, 25);
                    enc_bounded_err(&rc, &m_g[cg], &ps_g[cg * 9 + sign3(egW) * 3 + sign3(egN)], prG, G);
                    int gabs = iabs(eg), pre = iabs(erW) > iabs(erN) ? iabs(erW) : iabs(erN);
                    int cr_c = bin6(gabs, 1, 3, 7, 16, 36) * 6 + bin6(pre > (gr >> 2) ? pre : (gr >> 2), 1, 2, 5, 11, 25);
                    enc_bounded_err(&rc, &m_r[cr_c], &ps_r[cr_c * 9 + sign3(erW) * 3 + sign3(eg)], prR_eff, R);
                    int rabs = iabs(er2), maxgr = gabs > rabs ? gabs : rabs, pbe = iabs(ebW) > iabs(ebN) ? iabs(ebW) : iabs(ebN);
                    int cb_c = bin6(maxgr, 1, 3, 7, 16, 36) * 6 + bin6(pbe > (gb >> 2) ? pbe : (gb >> 2), 1, 2, 5, 11, 25);
                    enc_bounded_err(&rc, &m_b[cb_c], &ps_b[cb_c * 9 + sign3(ebW) * 3 + sign3(er2)], prB_eff, B);
                    if (chs == 4) {
                        int ca = bin6(iabs(aW - aNW) + iabs(aN - aNW) + iabs(aNE - aN), 1, 4, 12, 32, 80);
                        enc_bounded_err(&rc, &m_a[ca], &ps_a[ca], med3(aW, aN, aNW), A);
                    }
                    if (cc_mode == 0) {
                        if (eg > 0) { lms_gr += (er2 > 0 ? 4 : (er2 < 0 ? -4 : 0)); lms_gb += (eb2 > 0 ? 4 : (eb2 < 0 ? -4 : 0)); }
                        else if (eg < 0) { lms_gr += (er2 < 0 ? 4 : (er2 > 0 ? -4 : 0)); lms_gb += (eb2 < 0 ? 4 : (eb2 > 0 ? -4 : 0)); }
                        if (er2 > 0) lms_rb += (eb2 > 0 ? 4 : (eb2 < 0 ? -4 : 0));
                        else if (er2 < 0) lms_rb += (eb2 < 0 ? 4 : (eb2 > 0 ? -4 : 0));
                        lms_gr = iclamp(lms_gr, -512, 512); lms_gb = iclamp(lms_gb, -512, 512); lms_rb = iclamp(lms_rb, -512, 512);
                    }
                }
            } else if (matched_cid < 0) {
                int egW = x ? eg_row[cr + x - 1] : 0, egN = y ? eg_row[pr + x] : 0;
                int cg = bin6(gg, 1, 4, 12, 32, 80) * 6 + bin6(iabs(egW) > iabs(egN) ? iabs(egW) : iabs(egN), 1, 2, 5, 11, 25);
                enc_bounded_err(&rc, &m_g[cg], &ps_g[cg * 9 + sign3(egW) * 3 + sign3(egN)], prG, G);
            }
            eg_row[cr + x] = (int16_t)eg; er_row[cr + x] = (int16_t)er2; eb_row[cr + x] = (int16_t)eb2;
            if (use_hash) {
                if (x > 0 && y > 0) { h2_tbl[h2k] = px; h3_tbl[h3k] = px; }
                if (x >= 2) hw2_tbl[hw2k] = px;
                if (y >= 2) hn2_tbl[hn2k] = px;
            }
            pWW = pW; pW = px;
        }
    }
    size_t sz = 5 + rc_enc_finish(&rc);
    free(p_cand); free(hit_row); free(eg_row); free(er_row); free(eb_row);
    free(h2_tbl); free(h3_tbl); free(hw2_tbl); free(hn2_tbl); free(k_gr_t); free(k_gb_t); free(k_rb_t);
    return sz;
}
#endif

#ifdef LIMG_WASM
__attribute__((export_name("limg4_decode")))
#endif
int limg4_decode(const uint8_t *in, size_t in_len, uint8_t *img) {
    if (in_len < 5) return -1;
    int w = in[0] | ((int)in[1] << 8), h = in[2] | ((int)in[3] << 8), flags = in[4];
    if (w <= 0 || h <= 0 || w > 16384 || h > 16384) return -1;
    int cc_mode = flags & 3, use_hash = (flags & 4) != 0, n_spat = (flags & 8) ? 12 : 8, use_gate = (flags & 16) != 0;
    int ch_code = (flags >> 5) & 3, chs = (ch_code == 1) ? 1 : ((ch_code == 2) ? 4 : 3);
    uint16_t am_step = (flags & 128) ? 6 : 4, am_max = (flags & 128) ? 3072 : 2048;
    int tshift = (cc_mode == 1) ? 4 : 5;

    RangeDec rc; rc_dec_init(&rc, in + 5, in_len - 5);
    int tw = (w + (1 << tshift) - 1) >> tshift, th = (h + (1 << tshift) - 1) >> tshift;
    int8_t *k_gr_t = NULL, *k_gb_t = NULL, *k_rb_t = NULL;
    if (chs >= 3 && (cc_mode == 1 || cc_mode == 2)) {
        k_gr_t = (int8_t *)arena_alloc((size_t)tw * th);
        k_gb_t = (int8_t *)arena_alloc((size_t)tw * th);
        k_rb_t = (int8_t *)arena_alloc((size_t)tw * th);
        if (!k_gr_t || !k_gb_t || !k_rb_t) return -2;
        AdaptModel mcc; am_init(&mcc, 17, 4, 2048); uint16_t ps_cc = 2048;
        for (int ch = 0; ch < 3; ch++) {
            int8_t *arr = (ch == 0) ? k_gr_t : (ch == 1 ? k_gb_t : k_rb_t);
            for (int ty = 0; ty < th; ty++) for (int tx = 0; tx < tw; tx++) {
                int ti = ty * tw + tx;
                int pr = (tx > 0) ? arr[ti - 1] : (ty > 0 ? arr[ti - tw] : (ch == 2 ? 0 : 32));
                arr[ti] = (int8_t)(pr + dec_i8(&rc, &mcc, &ps_cc));
            }
        }
    }

    int p_stride = MAX_CANDS + 1;
    uint16_t *p_cand = (uint16_t *)arena_alloc((size_t)96 * p_stride * sizeof(uint16_t));
    if (!p_cand) return -2;
    for (int i = 0; i < 96 * p_stride; i++) p_cand[i] = 2048;
    AdaptModel m_g[36], m_r[36], m_b[36], m_a[12];
    uint16_t ps_g[36 * 9], ps_r[36 * 9], ps_b[36 * 9], ps_a[12];
    for (int i = 0; i < 36; i++) {
        am_init(&m_g[i], 18, am_step, am_max);
        am_init(&m_r[i], 18, am_step, am_max);
        am_init(&m_b[i], 18, am_step, am_max);
    }
    for (int i = 0; i < 36 * 9; i++) { ps_g[i] = 2048; ps_r[i] = 2048; ps_b[i] = 2048; }
    for (int i = 0; i < 12; i++) { am_init(&m_a[i], 18, am_step, am_max); ps_a[i] = 2048; }

    uint8_t *hit_row = (uint8_t *)arena_calloc((size_t)w * 2, 1);
    int16_t *eg_row = (int16_t *)arena_calloc((size_t)w * 2, sizeof(int16_t));
    int16_t *er_row = (int16_t *)arena_calloc((size_t)w * 2, sizeof(int16_t));
    int16_t *eb_row = (int16_t *)arena_calloc((size_t)w * 2, sizeof(int16_t));
    uint32_t *h2_tbl = use_hash ? (uint32_t *)arena_calloc(CTX_HASH_SIZE, sizeof(uint32_t)) : NULL;
    uint32_t *h3_tbl = use_hash ? (uint32_t *)arena_calloc(CTX_HASH_SIZE, sizeof(uint32_t)) : NULL;
    uint32_t *hw2_tbl = use_hash ? (uint32_t *)arena_calloc(CTX_HASH_SIZE, sizeof(uint32_t)) : NULL;
    uint32_t *hn2_tbl = use_hash ? (uint32_t *)arena_calloc(CTX_HASH_SIZE, sizeof(uint32_t)) : NULL;
    if (!hit_row || !eg_row || !er_row || !eb_row) return -2;
    if (use_hash && (!h2_tbl || !h3_tbl || !hw2_tbl || !hn2_tbl)) return -2;
    int32_t lms_gr = 256, lms_gb = 256, lms_rb = 0;
    int stride = w * chs;

    for (int y = 0; y < h; y++) {
        int cr = (y & 1) * w, pr = ((y ^ 1) & 1) * w;
        uint8_t *r0 = img + (size_t)y * stride;
        const uint8_t *r1 = y ? r0 - stride : NULL;
        const uint8_t *r2 = (y >= 2) ? r1 - stride : NULL;
        const uint8_t *r3 = (y >= 3) ? r2 - stride : NULL;
        uint32_t pW = 0, pWW = 0;
        for (int x = 0; x < w; x++) {
            int xc = x * chs;
            uint32_t pN = y ? load_ptr(r1 + xc, chs) : 0;
            uint32_t pNW = (x && y) ? load_ptr(r1 + xc - chs, chs) : 0;
            uint32_t pNN = (y >= 2) ? load_ptr(r2 + xc, chs) : pN;
            uint32_t h2k = 0, h3k = 0, hw2k = 0, hn2k = 0, pH2 = 0, pH3 = 0, pHW2 = 0, pHN2 = 0;
            if (use_hash) {
                if (x > 0 && y > 0) { h2k = hash2(pW, pN); pH2 = h2_tbl[h2k]; h3k = hash3(pW, pNW, pN); pH3 = h3_tbl[h3k]; }
                if (x >= 2) { hw2k = hash2(pW, pWW); pHW2 = hw2_tbl[hw2k]; }
                if (y >= 2) { hn2k = hash2(pN, pNN); pHN2 = hn2_tbl[hn2k]; }
            }
            uint32_t c_px[MAX_CANDS]; uint8_t c_id[MAX_CANDS];
            int nc = gather_cands_fast(r0, r1, r2, r3, w, chs, x, y, n_spat, use_hash,
                                       pW, pN, pNW, pWW, pNN, pH3, pH2, pHW2, pHN2, c_px, c_id);

            int gW, gN, gNW, gNE, rW=0, rN=0, rNW=0, rNE=0, bW=0, bN=0, bNW=0, bNE=0, aW=255, aN=255, aNW=255, aNE=255;
            if (chs == 1) {
                gW = x ? r0[x-1] : 0; gN = y ? r1[x] : 0; gNW = (x&&y) ? r1[x-1] : 0; gNE = (x+1<w&&y) ? r1[x+1] : gN;
            } else {
                rW = x ? r0[xc-chs] : 0; gW = x ? r0[xc-chs+1] : 0; bW = x ? r0[xc-chs+2] : 0; aW = (chs==4&&x) ? r0[xc-chs+3] : 255;
                rN = y ? r1[xc] : 0; gN = y ? r1[xc+1] : 0; bN = y ? r1[xc+2] : 0; aN = (chs==4&&y) ? r1[xc+3] : 255;
                rNW = (x&&y) ? r1[xc-chs] : 0; gNW = (x&&y) ? r1[xc-chs+1] : 0; bNW = (x&&y) ? r1[xc-chs+2] : 0; aNW = (chs==4&&x&&y) ? r1[xc-chs+3] : 255;
                rNE = (x+1<w&&y) ? r1[xc+chs] : rN; gNE = (x+1<w&&y) ? r1[xc+chs+1] : gN; bNE = (x+1<w&&y) ? r1[xc+chs+2] : bN; aNE = (chs==4&&x+1<w&&y) ? r1[xc+chs+3] : aN;
            }

            int gg = iabs(gW - gNW) + iabs(gN - gNW) + iabs(gNE - gN);
            int gr = (chs >= 3) ? (iabs(rW - rNW) + iabs(rN - rNW) + iabs(rNE - rN)) : 0;
            int gb = (chs >= 3) ? (iabs(bW - bNW) + iabs(bN - bNW) + iabs(bNE - bN)) : 0;
            int gtot = gg + gr + gb, gtier = (gtot == 0) ? 0 : ((gtot < (chs == 1 ? 10 : 30)) ? 1 : 2);
            int hW = x ? hit_row[cr + x - 1] : 3, hN = y ? hit_row[pr + x] : 3;
            int base_ctx = (((hW * 4 + hN) * 3 + gtier) * 2 + (pW == pN)) * p_stride;

            int matched_cid = -1, ci = 0; uint32_t px = 0;
            while (ci < nc && c_id[ci] <= 1) {
                if (rc_dec_bit(&rc, &p_cand[base_ctx + c_id[ci]])) { matched_cid = c_id[ci]; px = c_px[ci]; break; }
                ci++;
            }
            if (matched_cid < 0 && ci < nc) {
                int do_rest = use_gate ? rc_dec_bit(&rc, &p_cand[base_ctx + MAX_CANDS]) : 1;
                if (do_rest) {
                    for (; ci < nc; ci++) {
                        if (use_gate && ci == nc - 1) { matched_cid = c_id[ci]; px = c_px[ci]; break; }
                        if (rc_dec_bit(&rc, &p_cand[base_ctx + c_id[ci]])) { matched_cid = c_id[ci]; px = c_px[ci]; break; }
                    }
                }
            }
            hit_row[cr + x] = (matched_cid == 0) ? 0 : ((matched_cid == 1) ? 1 : ((matched_cid >= 0) ? 2 : 3));

            int prG = med3(gW, gN, gNW), eg, er2 = 0, eb2 = 0;
            if (chs == 1) {
                int G;
                if (matched_cid >= 0) G = (int)(px & 255u);
                else {
                    int egW = x ? eg_row[cr + x - 1] : 0, egN = y ? eg_row[pr + x] : 0;
                    int cg = bin6(gg, 1, 4, 12, 32, 80) * 6 + bin6(iabs(egW) > iabs(egN) ? iabs(egW) : iabs(egN), 1, 2, 5, 11, 25);
                    G = dec_bounded_err(&rc, &m_g[cg], &ps_g[cg * 9 + sign3(egW) * 3 + sign3(egN)], prG);
                    px = (uint32_t)G;
                }
                eg = G - prG;
                r0[x] = (uint8_t)G;
            } else {
                int R, G, B, A;
                int kgr = 32, kgb = 32, krb = 0;
                if (cc_mode == 1 || cc_mode == 2) { int ti = (y >> tshift) * tw + (x >> tshift); kgr = k_gr_t[ti]; kgb = k_gb_t[ti]; krb = k_rb_t[ti]; }
                else if (cc_mode == 0) { kgr = lms_gr >> 3; kgb = lms_gb >> 3; krb = lms_rb >> 3; }
                if (matched_cid >= 0) {
                    A = (px >> 24) & 255; R = (px >> 16) & 255; G = (px >> 8) & 255; B = px & 255;
                    eg = G - prG;
                    er2 = R - iclamp(med3(rW, rN, rNW) + ((kgr * eg + 16) >> 5), 0, 255);
                    eb2 = B - iclamp(med3(bW, bN, bNW) + ((kgb * eg + krb * er2 + 16) >> 5), 0, 255);
                } else {
                    int egW = x ? eg_row[cr + x - 1] : 0, egN = y ? eg_row[pr + x] : 0;
                    int erW = x ? er_row[cr + x - 1] : 0, erN = y ? er_row[pr + x] : 0;
                    int ebW = x ? eb_row[cr + x - 1] : 0, ebN = y ? eb_row[pr + x] : 0;
                    int gmax = gg; if (gr > gmax) gmax = gr; if (gb > gmax) gmax = gb;
                    int cg = bin6((gg * 3 + gmax) >> 2, 1, 4, 12, 32, 80) * 6 + bin6(iabs(egW) > iabs(egN) ? iabs(egW) : iabs(egN), 1, 2, 5, 11, 25);
                    G = dec_bounded_err(&rc, &m_g[cg], &ps_g[cg * 9 + sign3(egW) * 3 + sign3(egN)], prG); eg = G - prG;
                    int prR_eff = iclamp(med3(rW, rN, rNW) + ((kgr * eg + 16) >> 5), 0, 255);
                    int gabs = iabs(eg), pre = iabs(erW) > iabs(erN) ? iabs(erW) : iabs(erN);
                    int cr_c = bin6(gabs, 1, 3, 7, 16, 36) * 6 + bin6(pre > (gr >> 2) ? pre : (gr >> 2), 1, 2, 5, 11, 25);
                    R = dec_bounded_err(&rc, &m_r[cr_c], &ps_r[cr_c * 9 + sign3(erW) * 3 + sign3(eg)], prR_eff); er2 = R - prR_eff;
                    int prB_eff = iclamp(med3(bW, bN, bNW) + ((kgb * eg + krb * er2 + 16) >> 5), 0, 255);
                    int rabs = iabs(er2), maxgr = gabs > rabs ? gabs : rabs, pbe = iabs(ebW) > iabs(ebN) ? iabs(ebW) : iabs(ebN);
                    int cb_c = bin6(maxgr, 1, 3, 7, 16, 36) * 6 + bin6(pbe > (gb >> 2) ? pbe : (gb >> 2), 1, 2, 5, 11, 25);
                    B = dec_bounded_err(&rc, &m_b[cb_c], &ps_b[cb_c * 9 + sign3(ebW) * 3 + sign3(er2)], prB_eff); eb2 = B - prB_eff;
                    if (chs == 4) {
                        int ca = bin6(iabs(aW - aNW) + iabs(aN - aNW) + iabs(aNE - aN), 1, 4, 12, 32, 80);
                        A = dec_bounded_err(&rc, &m_a[ca], &ps_a[ca], med3(aW, aN, aNW));
                    } else A = 255;
                    px = ((uint32_t)A << 24) | ((uint32_t)R << 16) | ((uint32_t)G << 8) | (uint32_t)B;
                    if (cc_mode == 0) {
                        if (eg > 0) { lms_gr += (er2 > 0 ? 4 : (er2 < 0 ? -4 : 0)); lms_gb += (eb2 > 0 ? 4 : (eb2 < 0 ? -4 : 0)); }
                        else if (eg < 0) { lms_gr += (er2 < 0 ? 4 : (er2 > 0 ? -4 : 0)); lms_gb += (eb2 < 0 ? 4 : (eb2 > 0 ? -4 : 0)); }
                        if (er2 > 0) lms_rb += (eb2 > 0 ? 4 : (eb2 < 0 ? -4 : 0));
                        else if (er2 < 0) lms_rb += (eb2 < 0 ? 4 : (eb2 > 0 ? -4 : 0));
                        lms_gr = iclamp(lms_gr, -512, 512); lms_gb = iclamp(lms_gb, -512, 512); lms_rb = iclamp(lms_rb, -512, 512);
                    }
                }
                r0[xc] = (uint8_t)R; r0[xc+1] = (uint8_t)G; r0[xc+2] = (uint8_t)B;
                if (chs == 4) r0[xc+3] = (uint8_t)A;
            }
            eg_row[cr + x] = (int16_t)eg; er_row[cr + x] = (int16_t)er2; eb_row[cr + x] = (int16_t)eb2;
            if (use_hash) {
                if (x > 0 && y > 0) { h2_tbl[h2k] = px; h3_tbl[h3k] = px; }
                if (x >= 2) hw2_tbl[hw2k] = px;
                if (y >= 2) hn2_tbl[hn2k] = px;
            }
            pWW = pW; pW = px;
        }
    }
#ifndef LIMG_WASM
    free(p_cand); free(hit_row); free(eg_row); free(er_row); free(eb_row);
    free(h2_tbl); free(h3_tbl); free(hw2_tbl); free(hn2_tbl); free(k_gr_t); free(k_gb_t); free(k_rb_t);
#endif
    return w * h * chs;
}

#ifndef LIMG_WASM
static int run_best_job(const char *in_p, int w, int h, const char *out_p, const char *spec, size_t *out_sz, int *out_fl) {
    // Parse spec: "flag1:prior1,flag2:prior2,..." (prior optional, defaults to 256)
    int flags_list[16], priors_list[16], nspecs = 0;
    const char *p = spec;
    while (*p && nspecs < 16) {
        int fl = (int)strtol(p, (char **)&p, 10);
        int pr = 256;
        if (*p == ':') { p++; pr = (int)strtol(p, (char **)&p, 10); }
        flags_list[nspecs] = fl; priors_list[nspecs] = pr; nspecs++;
        if (*p == ',') p++;
    }
    if (nspecs == 0) return 2;
    int ch_code = (flags_list[0] >> 5) & 3;
    int chs = (ch_code == 1) ? 1 : ((ch_code == 2) ? 4 : 3);
    size_t raw_sz = (size_t)w * h * chs;
    uint8_t *img = (uint8_t *)malloc(raw_sz);
    if (!img) return 5;
    FILE *f = fopen(in_p, "rb");
    if (!f || fread(img, 1, raw_sz, f) != raw_sz) { if (f) fclose(f); free(img); return 3; }
    fclose(f);

    size_t cap = raw_sz * 2 + 65536;
    uint8_t *enc = (uint8_t *)malloc(cap);
    uint8_t *best = (uint8_t *)malloc(cap);
    uint8_t *dec = (uint8_t *)malloc(raw_sz);
    size_t best_sz = (size_t)-1;
    int best_fl = flags_list[0];
    for (int i = 0; i < nspecs; i++) {
        size_t sz = limg4_encode(img, w, h, flags_list[i], priors_list[i], enc);
        if (sz < best_sz) {
            best_sz = sz; best_fl = flags_list[i];
            memcpy(best, enc, sz);
        }
    }
    int dlen = limg4_decode(best, best_sz, dec);
    if (dlen != (int)raw_sz || memcmp(img, dec, raw_sz) != 0) {
        fprintf(stderr, "LIMG04 MISMATCH on %s (%dx%d fl=%d)\n", in_p, w, h, best_fl);
        free(img); free(enc); free(best); free(dec);
        return 4;
    }
    f = fopen(out_p, "wb");
    if (!f || fwrite(best, 1, best_sz, f) != best_sz) { if (f) fclose(f); free(img); free(enc); free(best); free(dec); return 6; }
    fclose(f);
    *out_sz = best_sz; *out_fl = best_fl;
    free(img); free(enc); free(best); free(dec);
    return 0;
}

int main(int argc, char **argv) {
    if (argc == 2 && strcmp(argv[1], "--batch") == 0) {
        // Stdin lines: "<in_raw>\t<w>\t<h>\t<out_limg>\t<flag1[:prior1],...>\n"
        char line[4096];
        while (fgets(line, sizeof(line), stdin)) {
            size_t len = strlen(line);
            while (len && (line[len-1] == '\n' || line[len-1] == '\r')) line[--len] = 0;
            if (!len) continue;
            char *t1 = strchr(line, '\t'); if (!t1) return 2; *t1++ = 0;
            char *t2 = strchr(t1, '\t'); if (!t2) return 2; *t2++ = 0;
            char *t3 = strchr(t2, '\t'); if (!t3) return 2; *t3++ = 0;
            char *t4 = strchr(t3, '\t'); if (!t4) return 2; *t4++ = 0;
            size_t sz = 0; int fl = 0;
            int rc = run_best_job(line, atoi(t1), atoi(t2), t3, t4, &sz, &fl);
            if (rc != 0) return rc;
            printf("%zu\t%d\n", sz, fl);
            fflush(stdout);
        }
        return 0;
    }
    if (argc >= 6 && strcmp(argv[1], "--best") == 0) {
        size_t sz = 0; int fl = 0;
        int rc = run_best_job(argv[2], atoi(argv[3]), atoi(argv[4]), argv[5], argv[6], &sz, &fl);
        if (rc != 0) return rc;
        printf("%zu\t%d\n", sz, fl);
        return 0;
    }
    if (argc < 6) return 2;
    char spec[64];
    snprintf(spec, sizeof(spec), "%s:%s", argv[4], (argc >= 7) ? argv[6] : "256");
    size_t sz = 0; int fl = 0;
    int rc = run_best_job(argv[1], atoi(argv[2]), atoi(argv[3]), argv[5], spec, &sz, &fl);
    if (rc != 0) return rc;
    printf("%zu\n", sz);
    return 0;
}
#endif
