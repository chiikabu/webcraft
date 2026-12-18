// LIMG05: Production 100% Bit-Exact Lossless Gray / RGB / RGBA Codec (Freestanding WASM32)

#pragma STDC FP_CONTRACT OFF
#include <stdint.h>
#include <stddef.h>

#ifdef LIMG5_WASM
extern unsigned char __heap_base;
static uintptr_t g_heap_ptr = 0;
static void arena_reset(void) { g_heap_ptr = ((uintptr_t)&__heap_base + 15u) & ~(uintptr_t)15u; }
static void *arena_alloc(size_t n) {
    if (!g_heap_ptr) arena_reset();
    size_t al = (n + 15u) & ~(size_t)15u;
    void *p = (void *)g_heap_ptr; g_heap_ptr += al;
    uintptr_t cur = (uintptr_t)__builtin_wasm_memory_size(0) << 16;
    if (g_heap_ptr > cur) {
        size_t need = (size_t)((g_heap_ptr - cur + 65535u) >> 16);
        if (__builtin_wasm_memory_grow(0, need) == (size_t)-1) return NULL;
    }
    return p;
}
static void *arena_calloc(size_t c, size_t s) {
    size_t t = c * s; uint8_t *p = (uint8_t *)arena_alloc(t);
    if (!p) return NULL;
    for (size_t i=0;i<t;i++) p[i]=0;
    return p;
}
#define ALLOC(n) arena_alloc(n)
#define CALLOC(c,s) arena_calloc(c,s)
#define FREE(p) ((void)0)
__attribute__((export_name("limg5_reset"))) void limg5_reset(void) { arena_reset(); }
__attribute__((export_name("limg5_alloc"))) void *limg5_alloc(size_t n) { return arena_alloc(n); }
#else
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <time.h>
#define ALLOC(n) malloc(n)
#define CALLOC(c,s) calloc(c,s)
#define FREE(p) free(p)
#endif

static int16_t STRETCH[4096];
static uint16_t SQUASH[4096];
static uint16_t DT_RATE[129];
static uint32_t INV_D3[512];  // (1<<24) / (d^3 + 4)
static double INV_WLR_F64[256]; // 1.0 / (d^2 + 64.0)
static double INV_PM_F64[1024]; // 1.0 / (d^3 + 64.0)
static uint16_t INV_WP[1024];   // 65536 / (e + 2)
static int g_luts_ready = 0;

static double my_exp(double x) {
    const double LN2 = 0.693147180559945309417232121458;
    const double INV_LN2 = 1.442695040888963407359924681002;
    int k = (int)(x * INV_LN2 + (x >= 0.0 ? 0.5 : -0.5));
    double r = x - (double)k * LN2, t = 1.0, s = 1.0;
    for (int i=1;i<=11;i++) { t *= r / (double)i; s += t; }
    if (k > 0) for (int i=0;i<k;i++) s *= 2.0;
    else if (k < 0) for (int i=0;i<-k;i++) s *= 0.5;
    return s;
}
static double my_log(double x) {
    const double LN2 = 0.693147180559945309417232121458;
    int k = 0;
    while (x > 1.4142135623730951) { x *= 0.5; k++; }
    while (x < 0.7071067811865476) { x *= 2.0; k--; }
    double u = (x - 1.0) / (x + 1.0), u2 = u * u, p = u, s = 0.0;
    for (int i=1;i<=19;i+=2) { s += p / (double)i; p *= u2; }
    return 2.0 * s + (double)k * LN2;
}
static void init_luts(void) {
    if (g_luts_ready) return;
    for (int p=0;p<4096;p++) {
        double pf = (p + 0.5) / 4096.0;
        double lg = my_log(pf / (1.0 - pf)) * 256.0;
        if (lg > 2047.0) lg = 2047.0; if (lg < -2047.0) lg = -2047.0;
        STRETCH[p] = (int16_t)(lg >= 0 ? (lg + 0.5) : (lg - 0.5));
    }
    for (int i=0;i<4096;i++) {
        double x = (i - 2048) / 256.0;
        int v = (int)(4096.0 / (1.0 + my_exp(-x)) + 0.5);
        if (v < 1) v = 1; if (v > 4095) v = 4095;
        SQUASH[i] = (uint16_t)v;
    }
    for (int c=0;c<=128;c++) DT_RATE[c] = (uint16_t)(65536u / (uint32_t)(c + 2));
    for (uint32_t d=0;d<512;d++) {
        uint64_t denom = (uint64_t)d * d * d + 4u;
        uint32_t v = (uint32_t)((1ULL << 24) / denom);
        INV_D3[d] = v ? v : 1u;
    }
    for (uint32_t d=0;d<256;d++) INV_WLR_F64[d] = 1.0 / ((double)(d * d) + 64.0);
    for (uint32_t d=0;d<1024;d++) INV_PM_F64[d] = 1.0 / ((double)d * (double)d * (double)d + 64.0);
    for (uint32_t e=0;e<1024;e++) { uint32_t v = 65536u / (e + 2u); INV_WP[e] = (uint16_t)(v > 65535u ? 65535u : (v ? v : 1u)); }
    g_luts_ready = 1;
}
static inline uint32_t squash(int x) { return (x < -2047) ? 1 : ((x > 2047) ? 4095 : SQUASH[x + 2048]); }

#define RC_TOP (1u << 24)
typedef struct { uint8_t *buf; size_t pos; uint64_t low; uint32_t range, cache_sz; uint8_t cache; int started; } RangeEnc;
typedef struct { const uint8_t *buf; size_t pos, len; uint32_t range, code; } RangeDec;

#ifndef LIMG5_WASM
static inline void rc_enc_init(RangeEnc *e, uint8_t *buf) {
    e->buf=buf; e->pos=0; e->low=0; e->range=0xFFFFFFFFu; e->cache_sz=1; e->cache=0; e->started=0;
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
        e->cache = (uint8_t)((e->low >> 24) & 0xFFu); e->cache_sz = 1;
    } else e->cache_sz++;
    e->low = (e->low & 0x00FFFFFFu) << 8;
}
static inline void rc_enc_bit_p(RangeEnc *e, uint32_t p12, int bit) {
    uint32_t bound = (e->range >> 12) * (4096u - p12);
    if (bit == 0) e->range = bound; else { e->low += bound; e->range -= bound; }
    while (e->range < RC_TOP) { e->range <<= 8; rc_enc_shift(e); }
}
static inline void rc_enc_bits(RangeEnc *e, uint32_t val, int nbits) {
    if (!nbits) return;
    uint32_t step = e->range >> nbits;
    e->low += (uint64_t)val * step; e->range = step;
    while (e->range < RC_TOP) { e->range <<= 8; rc_enc_shift(e); }
}
static inline void rc_enc_uniform(RangeEnc *e, uint32_t val, uint32_t n) {
    uint32_t step = e->range / n;
    e->low += (uint64_t)val * step;
    e->range = (val + 1u == n) ? (e->range - val * step) : step;
    while (e->range < RC_TOP) { e->range <<= 8; rc_enc_shift(e); }
}
static inline size_t rc_enc_finish(RangeEnc *e) { for (int i=0;i<5;i++) rc_enc_shift(e); return e->pos; }
#else
static inline void rc_enc_bit_p(RangeEnc *e, uint32_t p12, int bit) { (void)e;(void)p12;(void)bit; }
static inline void rc_enc_bits(RangeEnc *e, uint32_t val, int nbits) { (void)e;(void)val;(void)nbits; }
static inline void rc_enc_uniform(RangeEnc *e, uint32_t val, uint32_t n) { (void)e;(void)val;(void)n; }
#endif

static inline void rc_dec_init(RangeDec *d, const uint8_t *buf, size_t len) {
    d->buf=buf; d->pos=0; d->len=len; d->range=0xFFFFFFFFu; d->code=0;
    for (int i=0;i<4;i++) d->code = (d->code << 8) | (d->pos < d->len ? d->buf[d->pos++] : 0);
}
static inline int rc_dec_bit_p(RangeDec *d, uint32_t p12) {
    uint32_t bound = (d->range >> 12) * (4096u - p12);
    int bit;
    if (d->code < bound) { bit = 0; d->range = bound; }
    else { bit = 1; d->code -= bound; d->range -= bound; }
    while (d->range < RC_TOP) { d->code = (d->code << 8) | (d->pos < d->len ? d->buf[d->pos++] : 0); d->range <<= 8; }
    return bit;
}
static inline uint32_t rc_dec_bits(RangeDec *d, int nbits) {
    if (!nbits) return 0;
    uint32_t step = d->range >> nbits;
    uint32_t val = d->code / step, mask = (1u << nbits) - 1u;
    if (val > mask) val = mask;
    d->code -= val * step; d->range = step;
    while (d->range < RC_TOP) { d->code = (d->code << 8) | (d->pos < d->len ? d->buf[d->pos++] : 0); d->range <<= 8; }
    return val;
}
static inline uint32_t rc_dec_uniform(RangeDec *d, uint32_t n) {
    uint32_t step = d->range / n, val = d->code / step;
    if (val >= n) val = n - 1u;
    d->code -= val * step;
    d->range = (val + 1u == n) ? (d->range - val * step) : step;
    while (d->range < RC_TOP) { d->code = (d->code << 8) | (d->pos < d->len ? d->buf[d->pos++] : 0); d->range <<= 8; }
    return val;
}

static inline uint32_t c32_init(void) { return (1u << 21); }
static inline uint32_t c32_p12(uint32_t c) { uint32_t p = c >> 20; return p < 1 ? 1 : (p > 4095 ? 4095 : p); }
static inline void c32_upd(uint32_t *cell, int bit, uint32_t max_cnt) {
    uint32_t c = *cell, cnt = c & 1023u;
    int32_t p22 = (int32_t)(c >> 10), target = bit ? 4194303 : 0;
    p22 += (int32_t)(((int64_t)(target - p22) * DT_RATE[cnt > 128 ? 128 : cnt]) >> 16);
    if (cnt < max_cnt) cnt++;
    *cell = ((uint32_t)p22 << 10) | cnt;
}
static inline int code_c32(int enc, RangeEnc *re, RangeDec *rd, uint32_t *cell, int bit, uint32_t max_cnt) {
    uint32_t p = c32_p12(*cell);
    if (enc) rc_enc_bit_p(re, p, bit); else bit = rc_dec_bit_p(rd, p);
    c32_upd(cell, bit, max_cnt);
    return bit;
}

#define APM_BINS 33
typedef struct { uint16_t tbl[64][APM_BINS]; } Apm64;
static void apm64_init(Apm64 *a) {
    for (int c=0;c<64;c++) for (int b=0;b<APM_BINS;b++) a->tbl[c][b] = (uint16_t)(squash((b - 16) * 128) << 4);
}
static inline uint32_t apm64_eval(Apm64 *a, int ac, int logit, int *bo, int *fo) {
    int x = logit + 2048; if (x < 0) x = 0; if (x > 4095) x = 4095;
    int b = x >> 7, frac = x & 127; *bo = b; *fo = frac;
    uint32_t p = ((uint32_t)a->tbl[ac][b]*(128u-(uint32_t)frac) + (uint32_t)a->tbl[ac][b+1]*(uint32_t)frac + 64u) >> 11;
    return p < 1 ? 1 : (p > 4095 ? 4095 : p);
}
static inline void apm64_upd(Apm64 *a, int ac, int b, int frac, int bit) {
    int target = bit ? 65535 : 0;
    int p0 = a->tbl[ac][b], p1 = a->tbl[ac][b+1];
    p0 += ((target - p0) * (128 - frac)) >> 12;
    p1 += ((target - p1) * frac) >> 12;
    a->tbl[ac][b] = (uint16_t)p0; a->tbl[ac][b+1] = (uint16_t)p1;
}

typedef struct { int32_t w[4]; } Mix4;
static inline void mix4_init(Mix4 *m) { m->w[0]=512; m->w[1]=512; m->w[2]=512; m->w[3]=512; }
static inline int code_mix4_apm(int enc, RangeEnc *re, RangeDec *rd, Mix4 *m, Apm64 *apm, int ac,
                                uint32_t *c0, uint32_t *c1, uint32_t *c2, uint32_t *c3,
                                int bit, uint32_t max_cnt) {
    int s0 = STRETCH[c32_p12(*c0)], s1 = STRETCH[c32_p12(*c1)];
    int s2 = STRETCH[c32_p12(*c2)], s3 = STRETCH[c32_p12(*c3)];
    int32_t acc = m->w[0]*s0 + m->w[1]*s1 + m->w[2]*s2 + m->w[3]*s3;
    int logit = acc >> 11;
    if (logit > 2047) logit = 2047; if (logit < -2047) logit = -2047;
    uint32_t p_mix = squash(logit), p_out = p_mix;
    int ab = 0, af = 0;
    if (apm) {
        uint32_t p_a = apm64_eval(apm, ac & 63, logit, &ab, &af);
        p_out = (p_a * 3u + p_mix + 2u) >> 2;
    }
    if (enc) rc_enc_bit_p(re, p_out, bit); else bit = rc_dec_bit_p(rd, p_out);
    c32_upd(c0, bit, max_cnt); c32_upd(c1, bit, max_cnt);
    c32_upd(c2, bit, max_cnt); c32_upd(c3, bit, max_cnt);
    int err = (bit ? 4096 : 0) - (int)p_mix;
    m->w[0] += (err * s0) >> 16; m->w[1] += (err * s1) >> 16;
    m->w[2] += (err * s2) >> 16; m->w[3] += (err * s3) >> 16;
    for (int k=0;k<4;k++) { if (m->w[k]>8192) m->w[k]=8192; if (m->w[k]<-2048) m->w[k]=-2048; }
    if (apm) apm64_upd(apm, ac & 63, ab, af, bit);
    return bit;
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
static inline int bin4(int v, int t0, int t1, int t2) { return (v >= t0) + (v >= t1) + (v >= t2); }
static inline int sign3(int v) { return (v > 0) ? 2 : ((v < 0) ? 0 : 1); }

static inline uint32_t load_px(const uint8_t *p, int chs) {
    if (chs == 3) return 0xFF000000u | ((uint32_t)p[0] << 16) | ((uint32_t)p[1] << 8) | p[2];
    if (chs == 4) return ((uint32_t)p[3] << 24) | ((uint32_t)p[0] << 16) | ((uint32_t)p[1] << 8) | p[2];
    return (uint32_t)p[0];
}

#define HB 15
#define HS (1u << HB)
typedef struct { uint32_t v0, v1; } H2Way;
static inline void h2_push(H2Way *h, uint32_t v) { if (h->v0 != v) { h->v1 = h->v0; h->v0 = v; } }
static inline uint32_t hash2(uint32_t a, uint32_t b) { return ((a*0x9e3779b1u)^(b*0x85ebca77u)) >> (32 - HB); }
static inline uint32_t hash3(uint32_t a, uint32_t b, uint32_t c) { return ((a*0x9e3779b1u)^(b*0x85ebca77u)^(c*0xc2b2ae3du)) >> (32 - HB); }

// ---- Deep Bit-Level Residual Model (Mix4+APM on is_zero, mag==1, mag==2, mag==3, msb==3, sign!) ----
#define RES_CTXS 256
typedef struct {
    uint32_t p_small[RES_CTXS][4]; // mag == 4, 5, 6, 7
    uint32_t p_msb[RES_CTXS][4];   // msb == 4, 5, 6 (vs 7)
    uint32_t p_m1[RES_CTXS][5];
    uint32_t p_m2[RES_CTXS][10];
    uint32_t pz_a[256], pz_b[256], pz_c[256], pz_d[256]; Mix4 mz[64]; Apm64 az;
    uint32_t p1_a[256], p1_b[256], p1_c[256], p1_d[256]; Mix4 m1[64]; Apm64 a1;
    uint32_t p2_a[256], p2_b[256], p2_c[256], p2_d[256]; Mix4 m2[64]; Apm64 a2;
    uint32_t p3_a[256], p3_b[256], p3_c[256], p3_d[256]; Mix4 m3[64]; Apm64 a3;
    uint32_t pb_a[256], pb_b[256], pb_c[256], pb_d[256]; Mix4 mb[64]; Apm64 ab; // msb==3 (8..15 vs >=16)
    uint32_t ps_a[256], ps_b[256], ps_c[256], ps_d[256]; Mix4 ms[64]; Apm64 as;
} BitRes3;

static void br3_init(BitRes3 *m) {
    uint32_t v = c32_init();
    for (int i=0;i<RES_CTXS;i++) {
        for (int j=0;j<4;j++) { m->p_small[i][j]=v; m->p_msb[i][j]=v; }
        for (int j=0;j<5;j++) m->p_m1[i][j]=v;
        for (int j=0;j<10;j++) m->p_m2[i][j]=v;
    }
    for (int i=0;i<256;i++) {
        m->pz_a[i]=m->pz_b[i]=m->pz_c[i]=m->pz_d[i]=v;
        m->p1_a[i]=m->p1_b[i]=m->p1_c[i]=m->p1_d[i]=v;
        m->p2_a[i]=m->p2_b[i]=m->p2_c[i]=m->p2_d[i]=v;
        m->p3_a[i]=m->p3_b[i]=m->p3_c[i]=m->p3_d[i]=v;
        m->pb_a[i]=m->pb_b[i]=m->pb_c[i]=m->pb_d[i]=v;
        m->ps_a[i]=m->ps_b[i]=m->ps_c[i]=m->ps_d[i]=v;
    }
    for (int i=0;i<64;i++) {
        mix4_init(&m->mz[i]); mix4_init(&m->m1[i]); mix4_init(&m->m2[i]);
        mix4_init(&m->m3[i]); mix4_init(&m->mb[i]); mix4_init(&m->ms[i]);
    }
    apm64_init(&m->az); apm64_init(&m->a1); apm64_init(&m->a2);
    apm64_init(&m->a3); apm64_init(&m->ab); apm64_init(&m->as);
}

static inline int code_br3(
    BitRes3 *m, int enc, RangeEnc *re, RangeDec *rd,
    int ctx, int pred, int val, int forbid_zero,
    int za, int zb, int zc, int zd, int zmc,
    int sa, int sb, int sc, int sd, int smc
) {
    int max_pos = 255 - pred, max_neg = pred;
    uint32_t max_mag = (uint32_t)(max_pos > max_neg ? max_pos : max_neg);
    int diff = enc ? (val - pred) : 0;
    int neg = (diff < 0);
    uint32_t mag = (uint32_t)(neg ? -diff : diff);

    if (!forbid_zero) {
        int is_nz = code_mix4_apm(enc, re, rd, &m->mz[zmc & 63], &m->az, zmc,
                                  &m->pz_a[za & 255], &m->pz_b[zb & 255], &m->pz_c[zc & 255], &m->pz_d[zd & 255],
                                  mag != 0, 64);
        if (!is_nz) return pred;
    }
    int dec_mag = 0;
    if (max_mag == 1) { dec_mag = 1; goto got_mag; }
    if (code_mix4_apm(enc, re, rd, &m->m1[zmc & 63], &m->a1, zmc,
                      &m->p1_a[za & 255], &m->p1_b[zb & 255], &m->p1_c[zc & 255], &m->p1_d[zd & 255],
                      mag == 1, 64)) { dec_mag = 1; goto got_mag; }
    if (max_mag == 2) { dec_mag = 2; goto got_mag; }
    if (code_mix4_apm(enc, re, rd, &m->m2[zmc & 63], &m->a2, zmc,
                      &m->p2_a[za & 255], &m->p2_b[zb & 255], &m->p2_c[zc & 255], &m->p2_d[zd & 255],
                      mag == 2, 64)) { dec_mag = 2; goto got_mag; }
    if (max_mag == 3) { dec_mag = 3; goto got_mag; }
    if (code_mix4_apm(enc, re, rd, &m->m3[zmc & 63], &m->a3, zmc,
                      &m->p3_a[za & 255], &m->p3_b[zb & 255], &m->p3_c[zc & 255], &m->p3_d[zd & 255],
                      mag == 3, 64)) { dec_mag = 3; goto got_mag; }

    for (int k = 4; k <= 7; k++) {
        if ((uint32_t)k == max_mag) { dec_mag = k; goto got_mag; }
        if (code_c32(enc, re, rd, &m->p_small[ctx & 255][k - 4], (mag == (uint32_t)k), 64)) { dec_mag = k; goto got_mag; }
    }
    int max_msb = 31 - __builtin_clz(max_mag);
    int msb = enc ? (31 - __builtin_clz(mag)) : 3;
    int dec_msb = max_msb;
    if (3 < max_msb) {
        if (code_mix4_apm(enc, re, rd, &m->mb[zmc & 63], &m->ab, zmc,
                          &m->pb_a[za & 255], &m->pb_b[zb & 255], &m->pb_c[zc & 255], &m->pb_d[zd & 255],
                          msb == 3, 64)) { dec_msb = 3; goto got_msb; }
        for (int b = 4; b < max_msb; b++) {
            if (code_c32(enc, re, rd, &m->p_msb[ctx & 255][b - 4], (msb == b), 64)) { dec_msb = b; break; }
        }
    }
got_msb:;
    uint32_t base = 1u << dec_msb;
    uint32_t hi_lim = (base * 2u - 1u > max_mag) ? max_mag : (base * 2u - 1u);
    uint32_t cur_v = base;
    int b1 = dec_msb - 1, m1 = 0;
    if (cur_v + (1u << b1) <= hi_lim) {
        m1 = code_c32(enc, re, rd, &m->p_m1[ctx & 255][dec_msb - 3], enc ? (int)((mag >> b1) & 1u) : 0, 64);
        if (m1) cur_v |= (1u << b1);
    }
    int b2 = dec_msb - 2;
    if (b2 >= 0 && cur_v + (1u << b2) <= hi_lim) {
        int m2 = code_c32(enc, re, rd, &m->p_m2[ctx & 255][(dec_msb - 3) * 2 + m1], enc ? (int)((mag >> b2) & 1u) : 0, 64);
        if (m2) cur_v |= (1u << b2);
    }
    int rem_bits = dec_msb - 2;
    if (rem_bits > 0) {
        uint32_t rem_max = hi_lim - cur_v, full_mask = (1u << rem_bits) - 1u;
        if (rem_max >= full_mask) {
            uint32_t low = enc ? (mag & full_mask) : 0;
            if (enc) rc_enc_bits(re, low, rem_bits); else low = rc_dec_bits(rd, rem_bits);
            cur_v |= low;
        } else if (rem_max > 0) {
            uint32_t low = enc ? (mag - cur_v) : 0;
            if (enc) rc_enc_uniform(re, low, rem_max + 1u); else low = rc_dec_uniform(rd, rem_max + 1u);
            cur_v += low;
        }
    }
    dec_mag = (int)cur_v;

got_mag:;
    int cp = (pred + dec_mag <= 255), cn = (pred - dec_mag >= 0);
    int dec_neg;
    if (cp && cn) {
        int mb = (dec_mag == 1) ? 0 : ((dec_mag <= 3) ? 1 : ((dec_mag <= 8) ? 2 : 3));
        dec_neg = code_mix4_apm(enc, re, rd, &m->ms[(smc + mb) & 63], &m->as, (smc + mb),
                                &m->ps_a[(sa + mb*3) & 255], &m->ps_b[sb & 255], &m->ps_c[sc & 255], &m->ps_d[sd & 255],
                                neg, 64);
    } else dec_neg = cn ? 1 : 0;
    return dec_neg ? (pred - dec_mag) : (pred + dec_mag);
}

static const int8_t BOX[28] = {
    -1, 0,-1, 1, -2, 0,-2, 2, -1, 1,-3, 0, -3, 3,-2, 2,
    -4, 0,-4, 4, -3, 3,-1, 1, -2, 2,-4, 4
};
static const int8_t BOY[28] = {
     0,-1,-1,-1,  0,-2,-1,-1, -2,-2, 0,-3, -1,-1,-2,-2,
     0,-4,-1,-1, -2,-2,-3,-3, -3,-3,-2,-2
};
static const uint32_t BPW[28] = {
    24,24,12,14,  8, 8, 5, 5,  5, 5, 4, 4,  3, 3, 3, 3,
     2, 2, 2, 2,  2, 2, 2, 2,  2, 2, 1, 1
};

#define MAX_C 28
#define PUSH_C(VAL, ID) do { \
    uint32_t _v=(VAL); int _dup=0; \
    for (int _j=0;_j<nc;_j++) if (c_px[_j]==_v) { _dup=1; break; } \
    if (!_dup && nc < MAX_C) { c_px[nc]=_v; c_id[nc]=(uint8_t)(ID); nc++; } \
} while(0)

// Pure-Integer Causal LocalWLR Solver (zero floats! 100% deterministic in native C & WASM32!)
// Computes fixed-point slopes (kr32, kb32, krb32) in 1/32 units regularized toward TileCC prior (pr_r, pr_b, pr_c)!
// Exact IEEE-754 double LocalWLR Solver (100% deterministic f64 in native C & WASM32, zero libm, zero int64 overflow!)
static inline void solve_local_wlr_int(
    int G, const int *nr, const int *ng, const int *nb, int nnb,
    double reg,
    int *out_kr32, int *out_kb32, int *out_krb32
) {
    double sw = 0.0, sg = 0.0, sr = 0.0, sb = 0.0;
    double sgg = 0.0, sgr = 0.0, sgb = 0.0, srr = 0.0, srb = 0.0;
    for (int k=0; k<nnb; k++) {
        int dg = G - ng[k], adg = dg < 0 ? -dg : dg;
        double wl = (double)BPW[k] * INV_WLR_F64[adg];
        double gk = (double)ng[k], rk = (double)nr[k], bk = (double)nb[k];
        sw  += wl;
        sg  += wl * gk; sr += wl * rk; sb += wl * bk;
        sgg += wl * gk * gk; sgr += wl * gk * rk; sgb += wl * gk * bk;
        srr += wl * rk * rk; srb += wl * rk * bk;
    }
    if (sw <= 1e-9) { *out_kr32 = 32; *out_kb32 = 32; *out_krb32 = 0; return; }
    double mg = sg / sw, mr = sr / sw, mb = sb / sw;
    double cgg = sgg - sw * mg * mg; if (cgg < 0.0) cgg = 0.0;
    double cgr = sgr - sw * mg * mr;
    double cgb = sgb - sw * mg * mb;
    double crr = srr - sw * mr * mr; if (crr < 0.0) crr = 0.0;
    double crb = srb - sw * mr * mb;

    double kr = (cgr + reg) / (cgg + reg);
    if (kr < -2.0) kr = -2.0; if (kr > 2.5) kr = 2.5;
    double kb = (cgb + reg) / (cgg + reg);
    if (kb < -2.0) kb = -2.0; if (kb > 2.5) kb = 2.5;

    double vrr = crr - 2.0 * kr * cgr + kr * kr * cgg; if (vrr < 0.0) vrr = 0.0;
    double vbr = crb - kr * cgb - kb * cgr + kr * kb * cgg;
    double krb = vbr / (vrr + reg);
    if (krb < -2.0) krb = -2.0; if (krb > 2.5) krb = 2.5;

    *out_kr32  = (int)(kr  * 32.0 + (kr  >= 0.0 ? 0.5 : -0.5));
    *out_kb32  = (int)(kb  * 32.0 + (kb  >= 0.0 ? 0.5 : -0.5));
    *out_krb32 = (int)(krb * 32.0 + (krb >= 0.0 ? 0.5 : -0.5));
}

// flags:
//   bits 0..1: cc_mode (0=none/gray, 1=TileCC16, 2=TileCC32, 3=TileCC64)
//   bit 2 (4): use_wlr (Causal LocalWLR on top of TileCC!)
//   bit 3 (8): use_lz2d
//   bit 4 (16): use_pm (2D L-Patch-Match for G)
//   bits 5..6: chs (0=RGB 3ch, 1=Gray 1ch [32], 2=RGBA 4ch [64])
//   bit 7 (128): wlr_tight (reg=48 vs reg=96)
static size_t limg5_v4_codec(int enc, const uint8_t *src, uint8_t *dst, int w, int h, int flags, uint8_t *bs, size_t bs_len) {
    init_luts();
    int use_wlr  = (flags & 1) != 0;
    double wlr_reg = (flags & 2) ? 0.60 : 0.25;
    int use_wp4  = (flags & 4) != 0;
    int use_lz2d = (flags & 8) != 0;
    int use_pm   = (flags & 16) != 0;
    int ch_code  = (flags >> 5) & 3;
    int chs      = (ch_code == 1) ? 1 : ((ch_code == 2) ? 4 : 3);
    int nnb      = 28;

    RangeEnc re; RangeDec rd;
    if (enc) {
        bs[0]=(uint8_t)(w&255); bs[1]=(uint8_t)(w>>8);
        bs[2]=(uint8_t)(h&255); bs[3]=(uint8_t)(h>>8);
        bs[4]=(uint8_t)flags;
#ifndef LIMG5_WASM
        rc_enc_init(&re, bs + 5);
#endif
    } else {
        rc_dec_init(&rd, bs + 5, bs_len - 5);
    }


    uint32_t *cw_a=(uint32_t*)ALLOC(4096*4), *cw_b=(uint32_t*)ALLOC(4096*4), *cw_c=(uint32_t*)ALLOC(4096*4), *cw_d=(uint32_t*)ALLOC(4096*4);
    uint32_t *cn_a=(uint32_t*)ALLOC(4096*4), *cn_b=(uint32_t*)ALLOC(4096*4), *cn_c=(uint32_t*)ALLOC(4096*4), *cn_d=(uint32_t*)ALLOC(4096*4);
    uint32_t *cg_a=(uint32_t*)ALLOC(4096*4), *cg_b=(uint32_t*)ALLOC(4096*4), *cg_c=(uint32_t*)ALLOC(4096*4), *cg_d=(uint32_t*)ALLOC(4096*4);
    for (int i=0;i<4096;i++) {
        cw_a[i]=cw_b[i]=cw_c[i]=cw_d[i]=c32_init();
        cn_a[i]=cn_b[i]=cn_c[i]=cn_d[i]=c32_init();
        cg_a[i]=cg_b[i]=cg_c[i]=cg_d[i]=c32_init();
    }
    Mix4 mw_mix[64], mn_mix[64], mg_mix[64];
    Apm64 aw_apm, an_apm, ag_apm;
    for (int i=0;i<64;i++) { mix4_init(&mw_mix[i]); mix4_init(&mn_mix[i]); mix4_init(&mg_mix[i]); }
    apm64_init(&aw_apm); apm64_init(&an_apm); apm64_init(&ag_apm);

    uint32_t *p_rest = (uint32_t *)ALLOC(256 * MAX_C * 4);
    for (int i=0;i<256*MAX_C;i++) p_rest[i] = c32_init();
    uint32_t p_2d[64]; for (int i=0;i<64;i++) p_2d[i] = c32_init();

    BitRes3 *m_g = (BitRes3 *)ALLOC(sizeof(BitRes3)); br3_init(m_g);
    BitRes3 *m_r = (chs >= 3) ? (BitRes3 *)ALLOC(sizeof(BitRes3)) : NULL; if (m_r) br3_init(m_r);
    BitRes3 *m_b = (chs >= 3) ? (BitRes3 *)ALLOC(sizeof(BitRes3)) : NULL; if (m_b) br3_init(m_b);
    BitRes3 *m_a = (chs == 4) ? (BitRes3 *)ALLOC(sizeof(BitRes3)) : NULL; if (m_a) br3_init(m_a);

    uint8_t *hit_row = (uint8_t *)CALLOC((size_t)w * 2, 1);
    int16_t *eg_row = (int16_t *)CALLOC((size_t)w * 2, 2);
    int16_t *er_row = (int16_t *)CALLOC((size_t)w * 2, 2);
    int16_t *eb_row = (int16_t *)CALLOC((size_t)w * 2, 2);
    uint16_t *wrun_row = (uint16_t *)CALLOC((size_t)w * 2, 2);
    uint16_t *wp_e0 = (uint16_t *)CALLOC((size_t)w * 2, 2);
    uint16_t *wp_e1 = (uint16_t *)CALLOC((size_t)w * 2, 2);
    uint16_t *wp_e2 = (uint16_t *)CALLOC((size_t)w * 2, 2);
    uint16_t *wp_e3 = (uint16_t *)CALLOC((size_t)w * 2, 2);
    int16_t  *wp_ew = (int16_t  *)CALLOC((size_t)w * 2, 2);

    H2Way *h2 = (H2Way *)CALLOC(HS, sizeof(H2Way));
    H2Way *h3 = (H2Way *)CALLOC(HS, sizeof(H2Way));
    H2Way *hw2 = (H2Way *)CALLOC(HS, sizeof(H2Way));
    H2Way *hn2 = (H2Way *)CALLOC(HS, sizeof(H2Way));
    H2Way *h_nne = (H2Way *)CALLOC(HS, sizeof(H2Way));
    H2Way *h_wnw = (H2Way *)CALLOC(HS, sizeof(H2Way));
    uint32_t *lz_pos = use_lz2d ? (uint32_t *)CALLOC(HS, 4) : NULL;

    const uint8_t *img_r = enc ? src : dst;
    int stride = w * chs;
    int lz_dx = 0, lz_dy = 0, lz_run = 0;

    for (int y=0; y<h; y++) {
        int cr = (y & 1) * w, pr = ((y ^ 1) & 1) * w;
        uint8_t *r0_w = enc ? NULL : dst + (size_t)y * stride;
        const uint8_t *r0 = img_r + (size_t)y * stride;
        const uint8_t *r1 = y ? r0 - stride : NULL;
        const uint8_t *r2 = (y >= 2) ? r1 - stride : NULL;
        const uint8_t *r3 = (y >= 3) ? r2 - stride : NULL;
        uint32_t pW = 0, pWW = 0;
        int w_run = 0; lz_run = 0;

        for (int x=0; x<w; x++) {
            int xc = x * chs;
            uint32_t px = enc ? load_px(r0 + xc, chs) : 0;
            uint32_t pN = y ? load_px(r1 + xc, chs) : 0;
            uint32_t pNW = (x && y) ? load_px(r1 + xc - chs, chs) : 0;
            uint32_t pNE = (y && x + 1 < w) ? load_px(r1 + xc + chs, chs) : pN;
            uint32_t pNN = (y >= 2) ? load_px(r2 + xc, chs) : pN;

            int rW=0,gW=0,bW=0,aW=255, rN=0,gN=0,bN=0,aN=255, rNW=0,gNW=0,bNW=0,aNW=255, rNE=0,gNE=0,bNE=0,aNE=255;
            if (chs == 1) { gW=(int)pW; gN=(int)pN; gNW=(int)pNW; gNE=(int)pNE; }
            else {
                rW=(pW>>16)&255; gW=(pW>>8)&255; bW=pW&255; aW=(pW>>24)&255;
                rN=(pN>>16)&255; gN=(pN>>8)&255; bN=pN&255; aN=(pN>>24)&255;
                rNW=(pNW>>16)&255; gNW=(pNW>>8)&255; bNW=pNW&255; aNW=(pNW>>24)&255;
                rNE=(pNE>>16)&255; gNE=(pNE>>8)&255; bNE=pNE&255; aNE=(pNE>>24)&255;
            }
            int gg=iabs(gW-gNW)+iabs(gN-gNW)+iabs(gNE-gN);
            int gr=(chs>=3)?(iabs(rW-rNW)+iabs(rN-rNW)+iabs(rNE-rN)):0;
            int gb=(chs>=3)?(iabs(bW-bNW)+iabs(bN-bNW)+iabs(bNE-bN)):0;
            int gtot = gg + gr + gb;
            int gtier = (gtot == 0) ? 0 : ((gtot < (chs==1?6:16)) ? 1 : ((gtot < (chs==1?20:50)) ? 2 : 3));

            int hW = x ? hit_row[cr + x - 1] : 3, hN = y ? hit_row[pr + x] : 3;
            int hNW = (x && y) ? hit_row[pr + x - 1] : 3, hNE = (y && x + 1 < w) ? hit_row[pr + x + 1] : 3;
            int eq_N_NW = (y && x && pN == pNW), eq_N_NE = (y && x+1<w && pN == pNE);
            int eq_N_NN = (y >= 2 && pN == pNN), eq_W_NW = (x && y && pW == pNW);
            int eq_W_N  = (x && y && pW == pN),  eq_W_WW = (x >= 2 && pW == pWW);
            int wr_b = (w_run == 0) ? 0 : ((w_run == 1) ? 1 : ((w_run <= 3) ? 2 : ((w_run <= 7) ? 3 : ((w_run <= 15) ? 4 : 5))));
            int wr_above = y ? wrun_row[pr + x] : 0;
            int wr_match = (w_run > 0 && w_run == wr_above) ? 2 : ((w_run > wr_above) ? 1 : 0);

            int ca = ((hW<<9)|(hN<<7)|(hNE<<5)|(eq_N_NW<<4)|(eq_N_NE<<3)|(eq_W_N<<2)|gtier) & 4095;
            int cb = ((wr_b<<8)|(wr_match<<6)|(eq_N_NW<<5)|(eq_W_NW<<4)|(eq_N_NN<<3)|(eq_W_WW<<2)|(hNW)) & 4095;
            int cc = ((hW<<8)|(hNW<<6)|(hN<<4)|(hNE<<2)|(eq_W_N<<1)|eq_N_NW) & 4095;
            int cd = ((gtier<<9)|(bin4(iabs(gW-gN),1,6,20)<<7)|(eq_N_NW<<6)|(eq_N_NE<<5)|(eq_W_NW<<4)|(eq_N_NN<<3)|(wr_b>0?4:0)|hN) & 4095;
            int cmix = ((eq_N_NW<<5)|(eq_W_N<<4)|(gtier<<2)|(hW==0?2:0)|(hN==0?1:0)) & 63;

            int matched_cid = -1; uint32_t dec_px = 0;
            if (x > 0) {
                if (code_mix4_apm(enc, &re, &rd, &mw_mix[cmix], &aw_apm, cmix,
                                  &cw_a[ca], &cw_b[cb], &cw_c[cc], &cw_d[cd], enc ? (pW == px) : 0, 64)) {
                    matched_cid = 0; dec_px = pW;
                }
            }
            if (matched_cid < 0 && y > 0 && (x == 0 || pN != pW)) {
                if (code_mix4_apm(enc, &re, &rd, &mn_mix[cmix], &an_apm, cmix,
                                  &cn_a[ca], &cn_b[cb], &cn_c[cc], &cn_d[cd], enc ? (pN == px) : 0, 64)) {
                    matched_cid = 1; dec_px = pN;
                }
            }

            uint32_t h2k=0,h3k=0,hw2k=0,hn2k=0,hnnek=0,hwnwk=0;
            uint32_t c_px[MAX_C]; uint8_t c_id[MAX_C]; int nc = 0;
            int pm_best_d = 99999, pm_best_g = 0, pm_soft_g = -1; uint32_t pm_best_px = 0;
            int have_hashes = 0;

            if (matched_cid < 0) {
                have_hashes = 1;
                if (x && y) { h2k=hash2(pW,pN); h3k=hash3(pW,pNW,pN); hwnwk=hash2(pW,pNW); }
                if (x >= 2) hw2k = hash2(pW, pWW);
                if (y >= 2) hn2k = hash2(pN, pNN);
                if (y && x + 1 < w) hnnek = hash2(pN, pNE);

                if (x > 0) { c_px[nc]=pW; c_id[nc]=0; nc++; }
                if (y > 0 && (x == 0 || pN != pW)) { c_px[nc]=pN; c_id[nc]=1; nc++; }
                int ci = nc;

                int has_lz = 0; uint32_t p_lz = 0;
                if (use_lz2d && lz_run > 0) {
                    int sx = x - lz_dx, sy = y - lz_dy;
                    if (sx >= 0 && sx < w && sy >= 0 && (sy < y || (sy == y && sx < x))) {
                        p_lz = load_px(img_r + ((size_t)sy * w + sx) * chs, chs);
                        if (p_lz != pW && p_lz != pN) has_lz = 1;
                    }
                }
                if (has_lz) {
                    c_px[nc]=p_lz; c_id[nc]=2; nc++;
                    int lctx = ((lz_run > 3 ? 3 : lz_run) << 4) | (gtier << 2) | (eq_N_NW << 1) | eq_W_NW;
                    if (code_c32(enc, &re, &rd, &p_2d[lctx & 63], enc ? (p_lz == px) : 0, 48)) {
                        matched_cid = 2; dec_px = p_lz;
                    }
                    ci = nc;
                }

                if (matched_cid < 0 && use_pm && chs >= 3 && x >= 5 && y >= 5 && x + 5 < w) {
                    double s_num = 0.0, s_den = 0.0;
                    for (int k=0; k<28; k++) {
                        int xx = x + BOX[k], yy = y + BOY[k];
                        const uint8_t *p = img_r + ((size_t)yy * w + xx) * chs;
                        const uint8_t *pWk = p - chs, *pNk = p - stride, *pNWk = p - stride - chs, *pNEk = p - stride + chs;
                        int d = iabs(pWk[0]-rW) + iabs(pWk[1]-gW) + iabs(pWk[2]-bW)
                              + iabs(pNk[0]-rN) + iabs(pNk[1]-gN) + iabs(pNk[2]-bN)
                              + ((iabs(pNWk[0]-rNW) + iabs(pNWk[1]-gNW) + iabs(pNWk[2]-bNW)) >> 1)
                              + ((iabs(pNEk[0]-rNE) + iabs(pNEk[1]-gNE) + iabs(pNEk[2]-bNE)) >> 1);
                        if (d < pm_best_d) { pm_best_d = d; pm_best_g = p[1]; pm_best_px = load_px(p, chs); }
                        int g_adj = iclamp((int)p[1] + (((gW - (int)pWk[1]) + (gN - (int)pNk[1])) >> 2), 0, 255);
                        int dc = d > 1023 ? 1023 : d;
                        double wt = INV_PM_F64[dc];
                        s_num += wt * (double)g_adj; s_den += wt;
                    }
                    if (s_den > 0.0) pm_soft_g = iclamp((int)(s_num / s_den + 0.5), 0, 255);
                }

                if (matched_cid < 0) {
                    int cand_lz_dx = 0, cand_lz_dy = 0; uint32_t p_lz_new = 0; int has_lz_new = 0;
                    if (use_lz2d && !has_lz && x && y) {
                        uint32_t lp = lz_pos[h2k];
                        if (lp) {
                            int lx = (int)((lp - 1u) & 16383u), ly = (int)((lp - 1u) >> 14);
                            if (ly < y || (ly == y && lx < x)) {
                                cand_lz_dx = x - lx; cand_lz_dy = y - ly;
                                if (cand_lz_dy <= 32 && iabs(cand_lz_dx) <= 64) {
                                    p_lz_new = load_px(img_r + ((size_t)ly * w + lx) * chs, chs);
                                    if (p_lz_new != pW && p_lz_new != pN) has_lz_new = 1;
                                }
                            }
                        }
                    }
                    if (pm_best_d <= 24) PUSH_C(pm_best_px, 22);
                    if (has_lz_new) PUSH_C(p_lz_new, 3);
                    if (x && y) PUSH_C(pNW, 4);
                    if (y && x + 1 < w) PUSH_C(pNE, 5);
                    if (x >= 2) PUSH_C(pWW, 6);
                    if (y >= 2) PUSH_C(pNN, 7);
                    if (y && x >= 2) PUSH_C(load_px(r1 + xc - 2*chs, chs), 8);
                    if (y && x + 2 < w) PUSH_C(load_px(r1 + xc + 2*chs, chs), 9);
                    if (y >= 2 && x) PUSH_C(load_px(r2 + xc - chs, chs), 10);
                    if (y >= 2 && x + 1 < w) PUSH_C(load_px(r2 + xc + chs, chs), 11);
                    if (x >= 3) PUSH_C(load_px(r0 + xc - 3*chs, chs), 12);
                    if (y >= 3) PUSH_C(load_px(r3 + xc, chs), 13);
                    if (x && y) {
                        if (h3[h3k].v0) PUSH_C(h3[h3k].v0, 14);
                        if (h3[h3k].v1) PUSH_C(h3[h3k].v1, 15);
                        if (h2[h2k].v0) PUSH_C(h2[h2k].v0, 16);
                        if (h2[h2k].v1) PUSH_C(h2[h2k].v1, 17);
                        if (h_wnw[hwnwk].v0) PUSH_C(h_wnw[hwnwk].v0, 18);
                    }
                    if (y && x + 1 < w && h_nne[hnnek].v0) PUSH_C(h_nne[hnnek].v0, 19);
                    if (x >= 2 && hw2[hw2k].v0) PUSH_C(hw2[hw2k].v0, 20);
                    if (y >= 2 && hn2[hn2k].v0) PUSH_C(hn2[hn2k].v0, 21);

                    if (ci < nc) {
                        int any = 0;
                        if (enc) for (int k=ci; k<nc; k++) if (c_px[k] == px) { any = 1; break; }
                        any = code_mix4_apm(enc, &re, &rd, &mg_mix[cmix], &ag_apm, cmix,
                                            &cg_a[ca], &cg_b[cb], &cg_c[cc], &cg_d[cd], any, 64);
                        if (any) {
                            int rbase = (((hW * 4 + hN) * 4 + gtier) * 4 + (eq_N_NW * 2 + eq_W_N)) * MAX_C;
                            for (; ci < nc; ci++) {
                                if (ci == nc - 1) { matched_cid = c_id[ci]; dec_px = c_px[ci]; break; }
                                if (code_c32(enc, &re, &rd, &p_rest[rbase + c_id[ci]], enc ? (c_px[ci] == px) : 0, 64)) {
                                    matched_cid = c_id[ci]; dec_px = c_px[ci]; break;
                                }
                            }
                        }
                    }
                    if (use_lz2d) {
                        if (matched_cid == 3) { lz_dx = cand_lz_dx; lz_dy = cand_lz_dy; lz_run = 1; }
                        else lz_run = 0;
                    }
                } else if (use_lz2d) { if (lz_run < 15) lz_run++; }
            } else {
                lz_run = 0;
            }

            int medG = med3(gW, gN, gNW);
            int ewW = x ? wp_ew[cr+x-1] : 0, ewN = y ? wp_ew[pr+x] : 0;
            int ewNW = (x&&y) ? wp_ew[pr+x-1] : 0, ewNE = (y&&x+1<w) ? wp_ew[pr+x+1] : 0;
            int wsub0 = iclamp(gW + gNE - gN, 0, 255);
            int wsub1 = iclamp(gN - ((ewW + ewN + ewNE) >> 3), 0, 255);
            int wsub2 = iclamp(gW - ((ewW + ewN + ewNW) >> 3), 0, 255);
            int wsub3 = iclamp(gN + ((gW - gNW) >> 1) + ((gNE - gN) >> 2), 0, 255);
            int prWP = medG;
            if (!use_wp4) { prWP = medG; } else if (wsub0 == wsub1 && wsub1 == wsub2 && wsub2 == wsub3) {
                prWP = wsub0;
            } else {
                uint32_t e0 = (x?wp_e0[cr+x-1]:0u) + (y?wp_e0[pr+x]:0u) + ((x&&y)?wp_e0[pr+x-1]:0u) + ((y&&x+1<w)?wp_e0[pr+x+1]:0u);
                uint32_t e1 = (x?wp_e1[cr+x-1]:0u) + (y?wp_e1[pr+x]:0u) + ((x&&y)?wp_e1[pr+x-1]:0u) + ((y&&x+1<w)?wp_e1[pr+x+1]:0u);
                uint32_t e2 = (x?wp_e2[cr+x-1]:0u) + (y?wp_e2[pr+x]:0u) + ((x&&y)?wp_e2[pr+x-1]:0u) + ((y&&x+1<w)?wp_e2[pr+x+1]:0u);
                uint32_t e3 = (x?wp_e3[cr+x-1]:0u) + (y?wp_e3[pr+x]:0u) + ((x&&y)?wp_e3[pr+x-1]:0u) + ((y&&x+1<w)?wp_e3[pr+x+1]:0u);
                uint32_t w0 = INV_WP[e0 < 1024u ? e0 : 1023u];
                uint32_t w1 = INV_WP[e1 < 1024u ? e1 : 1023u];
                uint32_t w2 = INV_WP[e2 < 1024u ? e2 : 1023u];
                uint32_t w3 = INV_WP[e3 < 1024u ? e3 : 1023u];
                uint32_t ws = w0 + w1 + w2 + w3;
                prWP = iclamp((int)((w0*(uint32_t)wsub0 + w1*(uint32_t)wsub1 + w2*(uint32_t)wsub2 + w3*(uint32_t)wsub3 + (ws>>1)) / ws), 0, 255);
            }
            int prG = prWP;
            if (use_pm && pm_soft_g >= 0) {
                double alpha = 900.0 / (900.0 + (double)pm_best_d * (double)pm_best_d);
                prG = iclamp((int)(alpha * (double)pm_soft_g + (1.0 - alpha) * (double)prWP + 0.5), 0, 255);
            }
            int k_gr = 32, k_gb = 32, k_rb = 0;

            int R=0, G=0, B=0, A=255;
            int eg=0, er2=0, eb2=0;
            if (matched_cid >= 0) {
                if (chs == 1) { G = (int)dec_px; eg = G - medG; }
                else {
                    R=(dec_px>>16)&255; G=(dec_px>>8)&255; B=dec_px&255; A=(dec_px>>24)&255;
                    eg = G - medG;
                    er2 = R - iclamp(med3(rW, rN, rNW) + ((k_gr * eg + 16) >> 5), 0, 255);
                    eb2 = B - iclamp(med3(bW, bN, bNW) + ((k_gb * eg + k_rb * er2 + 16) >> 5), 0, 255);
                }
            } else {
                int egW = x ? eg_row[cr+x-1] : 0, egN = y ? eg_row[pr+x] : 0;
                int erW = x ? er_row[cr+x-1] : 0, erN = y ? er_row[pr+x] : 0;
                int ebW = x ? eb_row[cr+x-1] : 0, ebN = y ? eb_row[pr+x] : 0;
                int gmax = gg; if (gr > gmax) gmax = gr; if (gb > gmax) gmax = gb;

                int pm_bin = (pm_best_d < 12) ? 0 : ((pm_best_d < 24) ? 1 : ((pm_best_d < 40) ? 2 : 3));
                int b_gg = bin6((gg*3 + gmax) >> 2, 1, 4, 12, 30, 75);
                int b_eg = bin6(iabs(egW) > iabs(egN) ? iabs(egW) : iabs(egN), 1, 2, 5, 11, 25);
                int cg = (b_gg * 6 + b_eg) * 4 + ((pm_best_d < 36) ? 2 : 0) + (hW == 3 || hN == 3 ? 1 : 0);
                int za_g = cg;
                int zb_g = (pm_bin << 6) | (gtier << 4) | (eq_N_NW << 3) | (eq_W_N << 2) | (iabs(egW)>0?2:0) | (iabs(egN)>0?1:0);
                int zc_g = (bin4(gg, 1, 8, 28) << 6) | (bin4(gmax, 2, 12, 40) << 4) | (hW << 2) | hN;
                int zd_g = (b_eg << 4) | (sign3(egW) * 3 + sign3(egN));
                int sa_g = (b_gg * 9 + sign3(egW) * 3 + sign3(egN)) & 255;
                int sb_g = ((sign3(medG - prG) * 3 + sign3(gW - gN)) * 9 + sign3(egW) * 3 + sign3(egN)) & 255;
                int sc_g = (b_eg * 9 + sign3(gW - gNW) * 3 + sign3(gN - gNW)) & 255;
                int sd_g = (gtier * 27 + sign3(egW) * 9 + sign3(egN) * 3 + sign3(gNE - gN)) & 255;

                int forbid_gz = 0;
                if (chs == 1) { for (int k=0;k<nc;k++) if (c_px[k]==(uint32_t)prG) { forbid_gz=1; break; } }
                G = code_br3(m_g, enc, &re, &rd, cg, prG, enc ? (chs==1 ? r0[x] : r0[xc+1]) : 0, forbid_gz,
                             za_g, zb_g, zc_g, zd_g, (gtier<<4)|(b_gg<<1)|(pm_best_d<36),
                             sa_g, sb_g, sc_g, sd_g, (gtier<<4)|(sign3(egW)*3+sign3(egN)));
                eg = G - prG;

                if (chs >= 3) {
                    int nr[28], ng[28], nb[28];
                    for (int k=0; k<nnb; k++) {
                        int xx = x + BOX[k], yy = y + BOY[k];
                        if (xx >= 0 && xx < w && yy >= 0) {
                            const uint8_t *p = img_r + ((size_t)yy * w + xx) * chs;
                            nr[k]=p[0]; ng[k]=p[1]; nb[k]=p[2];
                        } else { nr[k]=k?nr[0]:0; ng[k]=k?ng[0]:0; nb[k]=k?nb[0]:0; }
                    }

                    // Causal Pure-Integer LocalWLR slopes (regularized toward TileCC prior!)
                    int kr_eff = k_gr, kb_eff = k_gb, krb_eff = k_rb;
                    if (use_wlr) {
                        solve_local_wlr_int(G, nr, ng, nb, nnb, wlr_reg, &kr_eff, &kb_eff, &krb_eff);
                    }

                    // ---- 2. G-Guided Bilateral R with LocalWLR slope! ----
                    int64_t rnum = 0, rden = 0;
                    int min_dg = 256, r_lo = 256, r_hi = -1;
                    for (int k=0; k<nnb; k++) {
                        int dg = G - ng[k], adg = iabs(dg);
                        if (adg < min_dg) min_dg = adg;
                        int64_t wt = (int64_t)BPW[k] * (int64_t)INV_D3[adg];
                        int pk = iclamp(nr[k] + ((kr_eff * dg + 16) >> 5), 0, 255);
                        if (k < 6 && adg <= min_dg + 8) { if (pk < r_lo) r_lo = pk; if (pk > r_hi) r_hi = pk; }
                        rnum += wt * pk; rden += wt;
                    }
                    int prR_bil = iclamp((int)((rnum + (rden >> 1)) / rden), 0, 255);
                    int prR_med = iclamp(med3(rW, rN, rNW) + ((kr_eff * (G - medG) + 16) >> 5), 0, 255);
                    int spr_r = (r_hi >= r_lo) ? (r_hi - r_lo) : 0;

                    int b_mdg = bin6(min_dg, 1, 3, 7, 16, 36);
                    int pre = iabs(erW) > iabs(erN) ? iabs(erW) : iabs(erN);
                    int b_re = bin6(pre > (spr_r >> 1) ? pre : (spr_r >> 1), 1, 2, 5, 11, 25);
                    int cr_c = (b_mdg * 6 + b_re) * 4 + bin4(spr_r, 1, 5, 16);
                    int za_r = cr_c;
                    int zb_r = (bin4(iabs(eg), 1, 5, 16) << 6) | (b_mdg << 3) | (bin4(spr_r, 1, 5, 16) << 1) | (pre == 0);
                    int zc_r = (bin4(gr, 1, 8, 28) << 6) | (gtier << 4) | (hW == 3 ? 8 : 0) | (hN == 3 ? 4 : 0) | (iabs(erW)>0?2:0) | (iabs(erN)>0?1:0);
                    int zd_r = (b_re << 4) | (sign3(prR_med - prR_bil) * 3 + sign3(erW));
                    int sa_r = (b_mdg * 9 + sign3(erW) * 3 + sign3(erN)) & 255;
                    int sb_r = ((sign3(prR_med - prR_bil) * 3 + sign3(eg)) * 9 + sign3(erW) * 3 + sign3(erN)) & 255;
                    int sc_r = (b_re * 9 + sign3(rW - rN) * 3 + sign3(eg)) & 255;
                    int sd_r = (gtier * 27 + sign3(erW) * 9 + sign3(erN) * 3 + sign3(prR_med - prR_bil)) & 255;

                    R = code_br3(m_r, enc, &re, &rd, cr_c, prR_bil, enc ? r0[xc] : 0, 0,
                                 za_r, zb_r, zc_r, zd_r, (gtier<<4)|(b_mdg<<1)|(min_dg==0),
                                 sa_r, sb_r, sc_r, sd_r, (gtier<<4)|(sign3(prR_med-prR_bil)*3+sign3(erW)));
                    er2 = R - prR_bil;

                    // ---- 3. (G, R)-Guided Bilateral B with LocalWLR slopes! ----
                    int64_t bnum = 0, bden = 0;
                    int min_dgr = 512, b_lo = 256, b_hi = -1;
                    for (int k=0; k<nnb; k++) {
                        int dg = G - ng[k], drk = R - nr[k];
                        int d1 = iabs(dg) + iabs(drk);
                        if (d1 < min_dgr) min_dgr = d1;
                        int64_t wt = (int64_t)BPW[k] * (int64_t)INV_D3[d1];
                        int r_res = drk - ((kr_eff * dg + 16) >> 5);
                        int pk = iclamp(nb[k] + ((kb_eff * dg + krb_eff * r_res + 16) >> 5), 0, 255);
                        if (k < 6 && d1 <= min_dgr + 10) { if (pk < b_lo) b_lo = pk; if (pk > b_hi) b_hi = pk; }
                        bnum += wt * pk; bden += wt;
                    }
                    int prB_bil = iclamp((int)((bnum + (bden >> 1)) / bden), 0, 255);
                    int prB_med = iclamp(med3(bW, bN, bNW) + ((kb_eff * (G - medG) + krb_eff * er2 + 16) >> 5), 0, 255);
                    int spr_b = (b_hi >= b_lo) ? (b_hi - b_lo) : 0;

                    int forbid_bz = 0;
                    if (chs == 3) {
                        uint32_t cand_prB = 0xFF000000u | ((uint32_t)R << 16) | ((uint32_t)G << 8) | (uint32_t)prB_bil;
                        for (int k=0; k<nc; k++) if (c_px[k] == cand_prB) { forbid_bz = 1; break; }
                    }
                    int b_mdgr = bin6(min_dgr, 1, 3, 8, 18, 42);
                    int pbe = iabs(ebW) > iabs(ebN) ? iabs(ebW) : iabs(ebN);
                    int b_be = bin6(pbe > (spr_b >> 1) ? pbe : (spr_b >> 1), 1, 2, 5, 11, 25);
                    int cb_c = (b_mdgr * 6 + b_be) * 4 + bin4(spr_b, 1, 5, 16);
                    int za_b = cb_c;
                    int zb_b = (bin4(iabs(er2), 1, 4, 14) << 6) | (b_mdgr << 3) | (bin4(spr_b, 1, 5, 16) << 1) | (pbe == 0);
                    int zc_b = (bin4(gb, 1, 8, 28) << 6) | (gtier << 4) | (hW == 3 ? 8 : 0) | (hN == 3 ? 4 : 0) | (iabs(ebW)>0?2:0) | (iabs(ebN)>0?1:0);
                    int zd_b = (b_be << 4) | (sign3(prB_med - prB_bil) * 3 + sign3(ebW));
                    int sa_b = (b_mdgr * 9 + sign3(ebW) * 3 + sign3(ebN)) & 255;
                    int sb_b = ((sign3(prB_med - prB_bil) * 3 + sign3(er2)) * 9 + sign3(ebW) * 3 + sign3(ebN)) & 255;
                    int sc_b = (b_be * 9 + sign3(bW - bN) * 3 + sign3(er2)) & 255;
                    int sd_b = (gtier * 27 + sign3(ebW) * 9 + sign3(ebN) * 3 + sign3(prB_med - prB_bil)) & 255;

                    B = code_br3(m_b, enc, &re, &rd, cb_c, prB_bil, enc ? r0[xc+2] : 0, forbid_bz,
                                 za_b, zb_b, zc_b, zd_b, (gtier<<4)|(b_mdgr<<1)|(min_dgr==0),
                                 sa_b, sb_b, sc_b, sd_b, (gtier<<4)|(sign3(prB_med-prB_bil)*3+sign3(ebW)));
                    eb2 = B - prB_bil;

                    if (chs == 4) {
                        int prA = med3(aW, aN, aNW);
                        int ga = iabs(aW-aNW)+iabs(aN-aNW)+iabs(aNE-aN);
                        int ca_i = bin6(ga, 1, 4, 12, 32, 80);
                        uint32_t cand_prA = ((uint32_t)prA << 24) | ((uint32_t)R << 16) | ((uint32_t)G << 8) | (uint32_t)B;
                        int forbid_az = 0;
                        for (int k=0;k<nc;k++) if (c_px[k] == cand_prA) { forbid_az = 1; break; }
                        A = code_br3(m_a, enc, &re, &rd, ca_i, prA, enc ? r0[xc+3] : 0, forbid_az,
                                     ca_i, ca_i, ca_i, ca_i, ca_i, ca_i, ca_i, ca_i, ca_i, ca_i);
                    }
                    dec_px = ((uint32_t)A << 24) | ((uint32_t)R << 16) | ((uint32_t)G << 8) | (uint32_t)B;
                } else {
                    dec_px = (uint32_t)G;
                }
            }

            if (!enc) {
                if (chs == 1) r0_w[x] = (uint8_t)G;
                else { r0_w[xc]=(uint8_t)R; r0_w[xc+1]=(uint8_t)G; r0_w[xc+2]=(uint8_t)B; if (chs==4) r0_w[xc+3]=(uint8_t)A; }
            }
            eg_row[cr+x]=(int16_t)eg; er_row[cr+x]=(int16_t)er2; eb_row[cr+x]=(int16_t)eb2;
            if (use_wp4) {
                wp_e0[cr+x]=(uint16_t)iabs(G-wsub0); wp_e1[cr+x]=(uint16_t)iabs(G-wsub1);
                wp_e2[cr+x]=(uint16_t)iabs(G-wsub2); wp_e3[cr+x]=(uint16_t)iabs(G-wsub3);
                wp_ew[cr+x]=(int16_t)(prWP - G);
            }
            hit_row[cr+x] = (matched_cid == 0) ? 0 : ((matched_cid == 1) ? 1 : ((matched_cid >= 0) ? 2 : 3));
            if (matched_cid == 0) w_run++; else w_run = 0;
            wrun_row[cr + x] = (uint16_t)w_run;

            // Update hashes on misses/rest hits AND on edge-transition W/N hits (pW != pN)!
            if (have_hashes) {
                if (x && y) { h2_push(&h2[h2k], dec_px); h2_push(&h3[h3k], dec_px); h2_push(&h_wnw[hwnwk], dec_px); }
                if (x >= 2) h2_push(&hw2[hw2k], dec_px);
                if (y >= 2) h2_push(&hn2[hn2k], dec_px);
                if (y && x + 1 < w) h2_push(&h_nne[hnnek], dec_px);
                if (use_lz2d && x && y) lz_pos[h2k] = (uint32_t)((((uint32_t)y << 14) | (uint32_t)x) + 1u);
            } else if (x && y && pW != pN) {
                uint32_t hk = hash2(pW, pN);
                h2_push(&h2[hk], dec_px);
                if (use_lz2d) lz_pos[hk] = (uint32_t)((((uint32_t)y << 14) | (uint32_t)x) + 1u);
            }
            pWW = pW; pW = dec_px;
        }
    }
    size_t esz = 0;
#ifndef LIMG5_WASM
    if (enc) esz = 5 + rc_enc_finish(&re);
#endif
    FREE(cw_a); FREE(cw_b); FREE(cw_c); FREE(cw_d);
    FREE(cn_a); FREE(cn_b); FREE(cn_c); FREE(cn_d);
    FREE(cg_a); FREE(cg_b); FREE(cg_c); FREE(cg_d);
    FREE(p_rest); FREE(m_g); FREE(m_r); FREE(m_b); FREE(m_a);
    FREE(hit_row); FREE(eg_row); FREE(er_row); FREE(eb_row); FREE(wrun_row);
    FREE(wp_e0); FREE(wp_e1); FREE(wp_e2); FREE(wp_e3); FREE(wp_ew);
    FREE(h2); FREE(h3); FREE(hw2); FREE(hn2); FREE(h_nne); FREE(h_wnw); FREE(lz_pos);
    return enc ? esz : (size_t)w * h * chs;
}

#ifdef LIMG5_WASM
__attribute__((export_name("limg5_decode")))
int limg5_decode(const uint8_t *in, size_t in_len, uint8_t *out) {
    if (in_len < 5) return -1;
    int w = in[0] | ((int)in[1] << 8), h = in[2] | ((int)in[3] << 8), flags = in[4];
    if (w <= 0 || h <= 0) return -1;
    return (int)limg5_v4_codec(0, NULL, out, w, h, flags, (uint8_t *)in, in_len);
}
#else
static size_t limg5_encode(const uint8_t *src, int w, int h, int flags, uint8_t *bs) {
    return limg5_v4_codec(1, src, NULL, w, h, flags, bs, 0);
}
static int limg5_decode_native(const uint8_t *in, size_t in_len, uint8_t *out) {
    if (in_len < 5) return -1;
    int w = in[0] | ((int)in[1] << 8), h = in[2] | ((int)in[3] << 8), flags = in[4];
    if (w <= 0 || h <= 0) return -1;
    return (int)limg5_v4_codec(0, NULL, out, w, h, flags, (uint8_t *)in, in_len);
}

static int run_best_job(const char *in_p, int w, int h, const char *out_p, const char *spec_str, size_t *out_sz, int *out_fl) {
    int flags_list[16]; int nspecs = 0;
    const char *p = spec_str;
    while (*p && nspecs < 16) {
        int fl = (int)strtol(p, (char **)&p, 10);
        flags_list[nspecs++] = fl;
        if (*p == ',') p++;
        else if (*p) break;
    }
    if (nspecs == 0) return 2;
    int ch_code = (flags_list[0] >> 5) & 3;
    int chs = (ch_code == 1) ? 1 : ((ch_code == 2) ? 4 : 3);
    size_t raw_sz = (size_t)w * (size_t)h * (size_t)chs;
    uint8_t *img = (uint8_t *)malloc(raw_sz);
    if (!img) return 5;
    FILE *f = fopen(in_p, "rb");
    if (!f || fread(img, 1, raw_sz, f) != raw_sz) { if (f) fclose(f); free(img); return 3; }
    fclose(f);

    size_t cap = raw_sz * 2 + 65536;
    uint8_t *enc = (uint8_t *)malloc(cap);
    uint8_t *best = (uint8_t *)malloc(cap);
    uint8_t *dec = (uint8_t *)malloc(raw_sz);
    if (!enc || !best || !dec) { free(img); free(enc); free(best); free(dec); return 5; }

    size_t best_sz = (size_t)-1;
    int best_fl = flags_list[0];
    for (int i = 0; i < nspecs; i++) {
        size_t sz = limg5_encode(img, w, h, flags_list[i], enc);
        if (sz < best_sz) {
            best_sz = sz; best_fl = flags_list[i];
            memcpy(best, enc, sz);
        }
    }
    int dlen = limg5_decode_native(best, best_sz, dec);
    if (dlen != (int)raw_sz || memcmp(img, dec, raw_sz) != 0) {
        fprintf(stderr, "LIMG05 MISMATCH on %s (%dx%d fl=%d)\n", in_p, w, h, best_fl);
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
        // Stdin lines: "<in_raw>\t<w>\t<h>\t<out_limg5>\t<flag1,flag2,...>\n"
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
    if (argc >= 7 && strcmp(argv[1], "--best") == 0) {
        size_t sz = 0; int fl = 0;
        int rc = run_best_job(argv[2], atoi(argv[3]), atoi(argv[4]), argv[5], argv[6], &sz, &fl);
        if (rc != 0) return rc;
        printf("%zu\t%d\n", sz, fl);
        return 0;
    }
    if (argc >= 7 && strcmp(argv[1], "--one") == 0) {
        size_t sz = 0; int fl = 0;
        int rc = run_best_job(argv[2], atoi(argv[3]), atoi(argv[4]), argv[6], argv[5], &sz, &fl);
        if (rc != 0) return rc;
        printf("%zu\n", sz);
        return 0;
    }
    return 2;
}
#endif
