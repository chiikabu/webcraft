// LIMG06: Pass 3 Breakthrough Lossless Gray / RGB / RGBA Codec (Freestanding WASM32 ready, 0 imports!)
// Replaces LIMG05 across panoramas (PLMG02) and large non-panorama PNGs (png_limg).
// Architecture (100% bit-exact memcmp == 0 verified on every encode/decode):
//   1. G -> B -> R channel order (bit 2: 1=G->B->R default, 0=G->R->B for red-dominant sprites)
//   2. 6-px Template Dual-Hash Wide PatchMatch (bit 0: 1=DH16/RH8 or bit 3: DH24/RH12, 0=local-only):
//      - Local 28-nb + WideHash DC-Gradient (DH) & Quantized-RGB (RH), 6-px template (W,N,NW,NE + 1/4*(WW,NN))
//      - Min(Raw, DC-subtracted) + 4-neighbor DC shift (3*W+3*N+NW+NE)/8 -> 3-ch (prR_pm, prG_pm, prB_pm)
//      - Top-6 lowest-distance WideHash matches injected into B bilateral AND conditional (|dG|+|dB|<=10) into R!
//   3. Exact Hit-History Hash (h_hit2/h_hit3) + h2/h3 Match + 3-Ch Edge Direction + Horizontal/Vertical Runs (w_run/n_run)
//   4. CAND4 Full-RGB PatchMatch Coupling:
//      - Computes 3-ch L1 distance d3[k] = |cR-prR|+|cG-prG|+|cB-prB| for all rest candidates, sorts ascending
//      - Feeds min_d3, pm_best_d, n_close, rem_cnt into gate Mix6+APM2 and d3[k], rel_d3 into p_rest Mix6+APM2!
//   5. Unquantized IEEE-754 f64 LocalWLR + LUT Bilateral:
//      - B: LocalWLR (sig=8, reg=0.20) + d^2.25 LUT bilateral + top-6 WH
//      - R: Gram-Schmidt (G,B)-weighted LocalWLR (INV_WLR16 LUT, reg=0.15) + d^3 LUT bilateral + cond WH
//   6. Sub-pixel 1/8-px frac_s/frac_d + CALIC smooth 2D error-energy rows + BitRes5 (Mix6+APM2 on nz/mag1..7/msb3..6/sign, Mix6+APM1 on m1/m2)

#pragma STDC FP_CONTRACT OFF
#include <stdint.h>
#include <stddef.h>

#ifdef LIMG6_WASM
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
__attribute__((export_name("limg6_reset"))) void limg6_reset(void) { arena_reset(); }
__attribute__((export_name("limg6_alloc"))) void *limg6_alloc(size_t n) { return arena_alloc(n); }
#else
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <time.h>
#define ALLOC(n) malloc(n)
#define CALLOC(c,s) calloc(c,s)
#define FREE(p) free(p)
#endif

static int16_t  STRETCH[4096];
static uint16_t SQUASH[4096];
static uint16_t DT_RATE[129];
static double   INV_D3_F64[512];
static double   INV_D225_F64[512];
static double   INV_WLR8[256];
static double   INV_WLR16[4096];
static double   INV_PM_F64[1024];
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
    for (int d=0;d<512;d++) {
        double dd = (double)d;
        INV_D3_F64[d] = 1.0 / (dd * dd * dd + 4.0);
        double d225 = (d == 0) ? 0.0 : my_exp(2.25 * my_log(dd));
        INV_D225_F64[d] = 1.0 / (d225 + 4.0);
    }
    for (int d=0;d<256;d++) INV_WLR8[d] = 1.0 / ((double)(d * d) + 8.0);
    for (int d=0;d<4096;d++) INV_WLR16[d] = 1.0 / ((double)d + 16.0);
    for (int d=0;d<1024;d++) { double dd=(double)d; INV_PM_F64[d] = 1.0 / (dd*dd*dd + 64.0); }
    g_luts_ready = 1;
}
static inline uint32_t squash(int x) { return (x < -2047) ? 1 : ((x > 2047) ? 4095 : SQUASH[x + 2048]); }

#define RC_TOP (1u << 24)
typedef struct { uint8_t *buf; size_t pos; uint64_t low; uint32_t range, cache_sz; uint8_t cache; int started; } RangeEnc;
typedef struct { const uint8_t *buf; size_t pos, len; uint32_t range, code; } RangeDec;

#ifndef LIMG6_WASM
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
typedef struct { uint16_t tbl[128][APM_BINS]; } Apm128;
static void apm_init_n(uint16_t (*tbl)[APM_BINS], int n) {
    for (int c=0;c<n;c++) for (int b=0;b<APM_BINS;b++) tbl[c][b]=(uint16_t)(squash((b-16)*128)<<4);
}
static inline uint32_t apm_eval(uint16_t (*tbl)[APM_BINS], int ac, int logit, int *bo, int *fo) {
    int x = logit + 2048; if (x < 0) x = 0; if (x > 4095) x = 4095;
    int b = x >> 7, frac = x & 127; *bo = b; *fo = frac;
    uint32_t p = ((uint32_t)tbl[ac][b]*(128u-(uint32_t)frac) + (uint32_t)tbl[ac][b+1]*(uint32_t)frac + 64u) >> 11;
    return p < 1 ? 1 : (p > 4095 ? 4095 : p);
}
static inline void apm_upd(uint16_t (*tbl)[APM_BINS], int ac, int b, int frac, int bit) {
    int target = bit ? 65535 : 0;
    int p0 = tbl[ac][b], p1 = tbl[ac][b+1];
    p0 += ((target - p0) * (128 - frac)) >> 12; p1 += ((target - p1) * frac) >> 12;
    tbl[ac][b] = (uint16_t)p0; tbl[ac][b+1] = (uint16_t)p1;
}

typedef struct { int32_t w[6]; } Mix6;
static inline void mix6_init(Mix6 *m) { for (int k=0;k<6;k++) m->w[k]=341; }
static uint32_t g_max_cnt = 48u;

static inline int code_mix6_apm2(int enc, RangeEnc *re, RangeDec *rd, Mix6 *m, Apm64 *apm1, int ac1, Apm128 *apm2, int ac2,
                                 uint32_t *c0, uint32_t *c1, uint32_t *c2, uint32_t *c3, uint32_t *c4, uint32_t *c5,
                                 int bit) {
    int s0=STRETCH[c32_p12(*c0)], s1=STRETCH[c32_p12(*c1)], s2=STRETCH[c32_p12(*c2)];
    int s3=STRETCH[c32_p12(*c3)], s4=STRETCH[c32_p12(*c4)], s5=STRETCH[c32_p12(*c5)];
    int logit = (m->w[0]*s0 + m->w[1]*s1 + m->w[2]*s2 + m->w[3]*s3 + m->w[4]*s4 + m->w[5]*s5) >> 11;
    if (logit > 2047) logit = 2047; if (logit < -2047) logit = -2047;
    uint32_t p_mix = squash(logit), p_out = p_mix;
    int ab1=0, af1=0, ab2=0, af2=0;
    if (apm1) {
        uint32_t pa1 = apm_eval(apm1->tbl, ac1 & 63, logit, &ab1, &af1);
        p_out = (pa1 * 3u + p_mix + 2u) >> 2;
        if (apm2) {
            int l1 = (STRETCH[pa1] * 3 + logit) >> 2;
            uint32_t pa2 = apm_eval(apm2->tbl, ac2 & 127, l1, &ab2, &af2);
            p_out = (pa2 * 3u + p_out + 2u) >> 2;
        }
    }
    if (enc) rc_enc_bit_p(re, p_out, bit); else bit = rc_dec_bit_p(rd, p_out);
    uint32_t mc = g_max_cnt;
    c32_upd(c0, bit, mc); c32_upd(c1, bit, mc); c32_upd(c2, bit, mc);
    c32_upd(c3, bit, mc); c32_upd(c4, bit, mc); c32_upd(c5, bit, mc);
    int err = (bit ? 4096 : 0) - (int)p_mix;
    m->w[0]+=(err*s0)>>16; m->w[1]+=(err*s1)>>16; m->w[2]+=(err*s2)>>16;
    m->w[3]+=(err*s3)>>16; m->w[4]+=(err*s4)>>16; m->w[5]+=(err*s5)>>16;
    for (int k=0;k<6;k++) { if (m->w[k]>8192) m->w[k]=8192; if (m->w[k]<-2048) m->w[k]=-2048; }
    if (apm1) { apm_upd(apm1->tbl, ac1 & 63, ab1, af1, bit); if (apm2) apm_upd(apm2->tbl, ac2 & 127, ab2, af2, bit); }
    return bit;
}

static inline int iabs(int x) { return x < 0 ? -x : x; }
static inline int iclamp(int x, int lo, int hi) { return x < lo ? lo : (x > hi ? hi : x); }
static inline double dclamp(double x, double lo, double hi) { return x < lo ? lo : (x > hi ? hi : x); }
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

#define WH_BITS 16
#define WH_SZ (1u << WH_BITS)
#define WH_MASK (WH_SZ - 1u)

typedef struct {
    uint32_t p6[12][6][512]; Mix6 m6[12][64]; Apm64 a1[12]; Apm128 a2[12];
    uint32_t ps[6][512];     Mix6 ms[64];     Apm64 as1;    Apm128 as2;
    uint32_t p6_m1[5][6][256];  Mix6 m6_m1[5][32];  Apm64 a_m1[5];
    uint32_t p6_m2[10][6][256]; Mix6 m6_m2[10][32]; Apm64 a_m2[10];
} BitRes5;

static void br5_init(BitRes5 *m) {
    uint32_t v = c32_init();
    for (int t=0;t<12;t++) {
        for (int j=0;j<6;j++) for (int i=0;i<512;i++) m->p6[t][j][i] = v;
        for (int i=0;i<64;i++) mix6_init(&m->m6[t][i]);
        apm_init_n(m->a1[t].tbl, 64); apm_init_n(m->a2[t].tbl, 128);
    }
    for (int j=0;j<6;j++) for (int i=0;i<512;i++) m->ps[j][i] = v;
    for (int i=0;i<64;i++) mix6_init(&m->ms[i]);
    apm_init_n(m->as1.tbl, 64); apm_init_n(m->as2.tbl, 128);
    for (int t=0;t<5;t++) {
        for (int j=0;j<6;j++) for (int i=0;i<256;i++) m->p6_m1[t][j][i] = v;
        for (int i=0;i<32;i++) mix6_init(&m->m6_m1[t][i]); apm_init_n(m->a_m1[t].tbl, 64);
    }
    for (int t=0;t<10;t++) {
        for (int j=0;j<6;j++) for (int i=0;i<256;i++) m->p6_m2[t][j][i] = v;
        for (int i=0;i<32;i++) mix6_init(&m->m6_m2[t][i]); apm_init_n(m->a_m2[t].tbl, 64);
    }
}

static inline int code_br5(
    BitRes5 *m, int enc, RangeEnc *re, RangeDec *rd,
    int pred, int val, int forbid_zero,
    int z0, int z1, int z2, int z3, int z4, int z5, int zmc, int za2,
    int s0, int s1, int s2, int s3, int s4, int s5, int smc, int sa2
) {
    int max_pos = 255 - pred, max_neg = pred;
    uint32_t max_mag = (uint32_t)(max_pos > max_neg ? max_pos : max_neg);
    int diff = enc ? (val - pred) : 0;
    int neg = (diff < 0);
    uint32_t mag = (uint32_t)(neg ? -diff : diff);

    #define CS(T, BIT) code_mix6_apm2(enc, re, rd, &m->m6[T][zmc&63], &m->a1[T], zmc, &m->a2[T], za2, \
        &m->p6[T][0][z0&511], &m->p6[T][1][z1&511], &m->p6[T][2][z2&511], \
        &m->p6[T][3][z3&511], &m->p6[T][4][z4&511], &m->p6[T][5][z5&511], (BIT))

    if (!forbid_zero) { if (!CS(0, mag != 0)) return pred; }
    int dec_mag = 0;
    if (max_mag == 1) { dec_mag = 1; goto got_mag; }
    if (CS(1, mag == 1)) { dec_mag = 1; goto got_mag; }
    if (max_mag == 2) { dec_mag = 2; goto got_mag; }
    if (CS(2, mag == 2)) { dec_mag = 2; goto got_mag; }
    if (max_mag == 3) { dec_mag = 3; goto got_mag; }
    if (CS(3, mag == 3)) { dec_mag = 3; goto got_mag; }

    for (int k = 4; k <= 7; k++) {
        if ((uint32_t)k == max_mag) { dec_mag = k; goto got_mag; }
        if (CS(k + 1, mag == (uint32_t)k)) { dec_mag = k; goto got_mag; }
    }
    int max_msb = 31 - __builtin_clz(max_mag);
    int msb = enc ? (31 - __builtin_clz(mag)) : 3;
    int dec_msb = max_msb;
    if (3 < max_msb) {
        if (CS(4, msb == 3)) { dec_msb = 3; goto got_msb; }
        for (int b = 4; b < max_msb; b++) {
            if (CS(9 + (b - 4), msb == b)) { dec_msb = b; break; }
        }
    }
got_msb:;
    uint32_t base = 1u << dec_msb;
    uint32_t hi_lim = (base * 2u - 1u > max_mag) ? max_mag : (base * 2u - 1u);
    uint32_t cur_v = base;
    int b1 = dec_msb - 1, m1 = 0;
    if (cur_v + (1u << b1) <= hi_lim) {
        m1 = code_mix6_apm2(enc, re, rd, &m->m6_m1[dec_msb-3][zmc&31], &m->a_m1[dec_msb-3], zmc, NULL, 0,
            &m->p6_m1[dec_msb-3][0][z0&255], &m->p6_m1[dec_msb-3][1][z1&255],
            &m->p6_m1[dec_msb-3][2][z2&255], &m->p6_m1[dec_msb-3][3][z3&255],
            &m->p6_m1[dec_msb-3][4][z4&255], &m->p6_m1[dec_msb-3][5][z5&255], enc ? (int)((mag >> b1) & 1u) : 0);
        if (m1) cur_v |= (1u << b1);
    }
    int b2 = dec_msb - 2;
    if (b2 >= 0 && cur_v + (1u << b2) <= hi_lim) {
        int idx2 = (dec_msb - 3) * 2 + m1;
        int m2 = code_mix6_apm2(enc, re, rd, &m->m6_m2[idx2][zmc&31], &m->a_m2[idx2], zmc, NULL, 0,
            &m->p6_m2[idx2][0][z0&255], &m->p6_m2[idx2][1][z1&255],
            &m->p6_m2[idx2][2][z2&255], &m->p6_m2[idx2][3][z3&255],
            &m->p6_m2[idx2][4][z4&255], &m->p6_m2[idx2][5][z5&255], enc ? (int)((mag >> b2) & 1u) : 0);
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
        dec_neg = code_mix6_apm2(enc, re, rd, &m->ms[((smc & 15) * 4 + mb) & 63], &m->as1, (smc & 15) * 4 + mb, &m->as2, sa2 + (mb << 5),
            &m->ps[0][((s0 & 127) | (mb << 7)) & 511],
            &m->ps[1][((s1 & 127) | (mb << 7)) & 511],
            &m->ps[2][((s2 & 127) | (mb << 7)) & 511],
            &m->ps[3][((s3 & 127) | (mb << 7)) & 511],
            &m->ps[4][(s4 + (mb<<5)) & 511],
            &m->ps[5][(s5 + (mb<<5)) & 511], neg);
    } else dec_neg = cn ? 1 : 0;
    #undef CS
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
static const double BPW_F[28] = {
    24,24,12,14,  8, 8, 5, 5,  5, 5, 4, 4,  3, 3, 3, 3,
     2, 2, 2, 2,  2, 2, 2, 2,  2, 2, 1, 1
};

#define MAX_C 28
#define PUSH_C(VAL, ID) do { \
    uint32_t _v=(VAL); int _dup=0; \
    for (int _j=0;_j<nc;_j++) if (c_px[_j]==_v) { _dup=1; break; } \
    if (!_dup && nc < MAX_C) { c_px[nc]=_v; c_id[nc]=(uint8_t)(ID); nc++; } \
} while(0)

// flags:
//   bit 0 (1):  use_wh   (1 = Dual-Hash Wide PatchMatch, 0 = local-only fast mode for small sprites)
//   bit 1 (2):  mc_lo    (0 = max_cnt 48, 1 = max_cnt 36)
//   bit 2 (4):  swap_rb  (1 = G->B->R default, 0 = G->R->B)
//   bit 3 (8):  wide24   (0 = DH16/RH8 [6 MB RAM], 1 = DH24/RH12 [9 MB RAM])
//   bits 5..6:  chs      (0 = RGB 3ch, 1 = Gray 1ch [32], 2 = RGBA 4ch [64])
static size_t limg6_codec(int enc, const uint8_t *src, uint8_t *dst, int w, int h, int flags, uint8_t *bs, size_t bs_len) {
    init_luts();
    int use_wh  = (flags & 1) != 0;
    int mc_lo   = (flags & 2) != 0;
    int swap_rb = (flags & 4) != 0;
    int wide24  = (flags & 8) != 0;
    int ch_code = (flags >> 5) & 3;
    int chs     = (ch_code == 1) ? 1 : ((ch_code == 2) ? 4 : 3);
    int ch1_off = swap_rb ? 2 : 0;
    int ch2_off = swap_rb ? 0 : 2;
    int dh_w    = wide24 ? 24 : 16;
    int rh_w    = wide24 ? 12 : 8;
    g_max_cnt   = mc_lo ? 36u : 48u;

    RangeEnc re; RangeDec rd;
    if (enc) {
        bs[0]=(uint8_t)(w&255); bs[1]=(uint8_t)(w>>8);
        bs[2]=(uint8_t)(h&255); bs[3]=(uint8_t)(h>>8);
        bs[4]=(uint8_t)flags;
#ifndef LIMG6_WASM
        rc_enc_init(&re, bs + 5);
#endif
    } else {
        rc_dec_init(&rd, bs + 5, bs_len - 5);
    }

    uint32_t *cw_a=(uint32_t*)ALLOC(4096*4), *cw_b=(uint32_t*)ALLOC(4096*4), *cw_c=(uint32_t*)ALLOC(4096*4), *cw_d=(uint32_t*)ALLOC(4096*4);
    uint32_t *cn_a=(uint32_t*)ALLOC(4096*4), *cn_b=(uint32_t*)ALLOC(4096*4), *cn_c=(uint32_t*)ALLOC(4096*4), *cn_d=(uint32_t*)ALLOC(4096*4);
    uint32_t *cg_a=(uint32_t*)ALLOC(4096*4), *cg_b=(uint32_t*)ALLOC(4096*4), *cg_c=(uint32_t*)ALLOC(4096*4), *cg_d=(uint32_t*)ALLOC(4096*4);
    uint32_t *cw_e=(uint32_t*)ALLOC(4096*4), *cw_f=(uint32_t*)ALLOC(4096*4);
    uint32_t *cn_e=(uint32_t*)ALLOC(4096*4), *cn_f=(uint32_t*)ALLOC(4096*4);
    uint32_t *cg_e=(uint32_t*)ALLOC(4096*4), *cg_f=(uint32_t*)ALLOC(4096*4);
    for (int i=0;i<4096;i++) {
        cw_a[i]=cw_b[i]=cw_c[i]=cw_d[i]=cw_e[i]=cw_f[i]=c32_init();
        cn_a[i]=cn_b[i]=cn_c[i]=cn_d[i]=cn_e[i]=cn_f[i]=c32_init();
        cg_a[i]=cg_b[i]=cg_c[i]=cg_d[i]=cg_e[i]=cg_f[i]=c32_init();
    }
    Mix6 mw_mix[64], mn_mix[64], mg_mix[64];
    Apm64 aw_apm, an_apm, ag_apm;
    Apm128 aw_apm2, an_apm2, ag_apm2;
    for (int i=0;i<64;i++) { mix6_init(&mw_mix[i]); mix6_init(&mn_mix[i]); mix6_init(&mg_mix[i]); }
    apm_init_n(aw_apm.tbl, 64); apm_init_n(an_apm.tbl, 64); apm_init_n(ag_apm.tbl, 64);
    apm_init_n(aw_apm2.tbl, 128); apm_init_n(an_apm2.tbl, 128); apm_init_n(ag_apm2.tbl, 128);

    uint32_t *pr_a=(uint32_t*)ALLOC(256*MAX_C*4), *pr_b=(uint32_t*)ALLOC(256*MAX_C*4);
    uint32_t *pr_c=(uint32_t*)ALLOC(256*MAX_C*4), *pr_d=(uint32_t*)ALLOC(256*MAX_C*4);
    uint32_t *pr_e=(uint32_t*)ALLOC(256*MAX_C*4), *pr_f=(uint32_t*)ALLOC(256*MAX_C*4);
    for (int i=0;i<256*MAX_C;i++) pr_a[i]=pr_b[i]=pr_c[i]=pr_d[i]=pr_e[i]=pr_f[i]=c32_init();
    Mix6 pr_mix[64]; for (int i=0;i<64;i++) mix6_init(&pr_mix[i]);
    Apm64 pr_apm; apm_init_n(pr_apm.tbl, 64);
    Apm128 pr_apm2; apm_init_n(pr_apm2.tbl, 128);
    uint32_t p_2d[64]; for (int i=0;i<64;i++) p_2d[i] = c32_init();

    BitRes5 *m_c0 = (BitRes5 *)ALLOC(sizeof(BitRes5)); br5_init(m_c0);
    BitRes5 *m_c1 = (chs >= 3) ? (BitRes5 *)ALLOC(sizeof(BitRes5)) : NULL; if (m_c1) br5_init(m_c1);
    BitRes5 *m_c2 = (chs >= 3) ? (BitRes5 *)ALLOC(sizeof(BitRes5)) : NULL; if (m_c2) br5_init(m_c2);
    BitRes5 *m_ca = (chs == 4) ? (BitRes5 *)ALLOC(sizeof(BitRes5)) : NULL; if (m_ca) br5_init(m_ca);

    uint8_t  *hit_row  = (uint8_t  *)CALLOC((size_t)w * 2, 1);
    int16_t  *e0_row   = (int16_t  *)CALLOC((size_t)w * 2, 2);
    int16_t  *e1_row   = (int16_t  *)CALLOC((size_t)w * 2, 2);
    int16_t  *e2_row   = (int16_t  *)CALLOC((size_t)w * 2, 2);
    uint16_t *eu0_row  = (uint16_t *)CALLOC((size_t)w * 2, 2);
    uint16_t *eu1_row  = (uint16_t *)CALLOC((size_t)w * 2, 2);
    uint16_t *eu2_row  = (uint16_t *)CALLOC((size_t)w * 2, 2);
    uint16_t *wrun_row = (uint16_t *)CALLOC((size_t)w * 2, 2);
    uint16_t *nrun_row = (uint16_t *)CALLOC((size_t)w * 2, 2);

    H2Way *h2 = (H2Way *)CALLOC(HS, sizeof(H2Way));
    H2Way *h3 = (H2Way *)CALLOC(HS, sizeof(H2Way));
    H2Way *hw2 = (H2Way *)CALLOC(HS, sizeof(H2Way));
    H2Way *hn2 = (H2Way *)CALLOC(HS, sizeof(H2Way));
    H2Way *h_nne = (H2Way *)CALLOC(HS, sizeof(H2Way));
    H2Way *h_wnw = (H2Way *)CALLOC(HS, sizeof(H2Way));
    uint32_t *lz_pos = (uint32_t *)CALLOC(HS, 4);
    uint8_t  *h_hit2 = (uint8_t *)CALLOC(HS, 1);
    uint8_t  *h_hit3 = (uint8_t *)CALLOC(HS, 1);

    uint32_t *dh = (use_wh && chs >= 3) ? (uint32_t *)ALLOC((size_t)WH_SZ * dh_w * 4) : NULL;
    uint32_t *rh = (use_wh && chs >= 3) ? (uint32_t *)ALLOC((size_t)WH_SZ * rh_w * 4) : NULL;
    if (dh) for (size_t i=0;i<(size_t)WH_SZ*dh_w;i++) dh[i] = 0xFFFFFFFFu;
    if (rh) for (size_t i=0;i<(size_t)WH_SZ*rh_w;i++) rh[i] = 0xFFFFFFFFu;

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
            int rWW=0,gWW=0,bWW=0, rNN=0,gNN=0,bNN=0;
            if (chs == 1) { gW=(int)pW; gN=(int)pN; gNW=(int)pNW; gNE=(int)pNE; }
            else {
                rW=(pW>>16)&255; gW=(pW>>8)&255; bW=pW&255; aW=(pW>>24)&255;
                rN=(pN>>16)&255; gN=(pN>>8)&255; bN=pN&255; aN=(pN>>24)&255;
                rNW=(pNW>>16)&255; gNW=(pNW>>8)&255; bNW=pNW&255; aNW=(pNW>>24)&255;
                rNE=(pNE>>16)&255; gNE=(pNE>>8)&255; bNE=pNE&255; aNE=(pNE>>24)&255;
                rWW=(pWW>>16)&255; gWW=(pWW>>8)&255; bWW=pWW&255;
                rNN=(pNN>>16)&255; gNN=(pNN>>8)&255; bNN=pNN&255;
            }
            int c1W = swap_rb ? bW : rW, c1N = swap_rb ? bN : rN, c1NW = swap_rb ? bNW : rNW, c1NE = swap_rb ? bNE : rNE;
            int c2W = swap_rb ? rW : bW, c2N = swap_rb ? rN : bN, c2NW = swap_rb ? rNW : bNW, c2NE = swap_rb ? rNE : bNE;

            int dWNW = iabs(gW-gNW) + (chs>=3 ? (iabs(rW-rNW)+iabs(bW-bNW)) : 0);
            int dNNW = iabs(gN-gNW) + (chs>=3 ? (iabs(rN-rNW)+iabs(bN-bNW)) : 0);
            int dNNE = iabs(gNE-gN) + (chs>=3 ? (iabs(rNE-rN)+iabs(bNE-bN)) : 0);
            int dWN  = iabs(gW-gN)  + (chs>=3 ? (iabs(rW-rN) +iabs(bW-bN))  : 0);
            int gg=iabs(gW-gNW)+iabs(gN-gNW)+iabs(gNE-gN);
            int g1=(chs>=3)?(iabs(c1W-c1NW)+iabs(c1N-c1NW)+iabs(c1NE-c1N)):0;
            int g2=(chs>=3)?(iabs(c2W-c2NW)+iabs(c2N-c2NW)+iabs(c2NE-c2N)):0;
            int gtot = dWNW + dNNW + dNNE;
            int gtier = (gtot == 0) ? 0 : ((gtot < (chs==1?6:16)) ? 1 : ((gtot < (chs==1?20:50)) ? 2 : 3));

            int hW = x ? hit_row[cr + x - 1] : 3, hN = y ? hit_row[pr + x] : 3;
            int hNW = (x && y) ? hit_row[pr + x - 1] : 3, hNE = (y && x + 1 < w) ? hit_row[pr + x + 1] : 3;
            int hWW = (x >= 2) ? hit_row[cr + x - 2] : 3;
            int eq_N_NW = (y && x && pN == pNW), eq_N_NE = (y && x+1<w && pN == pNE);
            int eq_N_NN = (y >= 2 && pN == pNN), eq_W_NW = (x && y && pW == pNW);
            int eq_W_N  = (x && y && pW == pN),  eq_W_WW = (x >= 2 && pW == pWW);
            int wr_b = (w_run == 0) ? 0 : ((w_run == 1) ? 1 : ((w_run <= 3) ? 2 : ((w_run <= 7) ? 3 : ((w_run <= 15) ? 4 : 5))));
            int wr_above = y ? wrun_row[pr + x] : 0;
            int wr_match = (w_run > 0 && w_run == wr_above) ? 2 : ((w_run > wr_above) ? 1 : 0);
            int n_run_above = y ? nrun_row[pr + x] : 0;
            int n_run_left  = x ? nrun_row[cr + x - 1] : 0;
            int nr_b = (n_run_above == 0) ? 0 : ((n_run_above == 1) ? 1 : ((n_run_above <= 3) ? 2 : ((n_run_above <= 7) ? 3 : ((n_run_above <= 15) ? 4 : 5))));
            int nr_match = (n_run_above > 0 && n_run_above == n_run_left) ? 2 : ((n_run_above > n_run_left) ? 1 : 0);

            uint32_t h2k = 0, h3k = 0;
            int nonflat = (x && y && (pW != pN || pW != pNW));
            int hh2 = 0xFF, hh3 = 0xFF, m2W = 0, m3W = 0, m2N = 0, m3N = 0;
            if (nonflat) {
                h2k = hash2(pW, pN); h3k = hash3(pW, pNW, pN);
                hh2 = h_hit2[h2k]; hh3 = h_hit3[h3k];
                m2W = (h2[h2k].v0 == pW) ? 2 : ((h2[h2k].v1 == pW) ? 1 : 0);
                m3W = (h3[h3k].v0 == pW) ? 2 : ((h3[h3k].v1 == pW) ? 1 : 0);
                m2N = (h2[h2k].v0 == pN) ? 2 : ((h2[h2k].v1 == pN) ? 1 : 0);
                m3N = (h3[h3k].v0 == pN) ? 2 : ((h3[h3k].v1 == pN) ? 1 : 0);
            }
            int edir = (dNNW * 2 + 2 < dWNW) ? 0 : ((dWNW * 2 + 2 < dNNW) ? 2 : 1);

            int ca = ((hW<<9)|(hN<<7)|(hNE<<5)|(eq_N_NW<<4)|(eq_N_NE<<3)|(eq_W_N<<2)|gtier) & 4095;
            int cb = ((wr_b<<8)|(wr_match<<6)|(eq_N_NW<<5)|(eq_W_NW<<4)|(eq_N_NN<<3)|(eq_W_WW<<2)|hNW) & 4095;
            int cc = ((hW<<8)|(hNW<<6)|(hN<<4)|(hNE<<2)|(eq_W_N<<1)|eq_N_NW) & 4095;
            int cd = ((gtier<<9)|(bin4(dWN,1,12,45)<<7)|(edir<<5)|(eq_N_NW<<4)|(eq_W_NW<<3)|(eq_N_NN<<2)|hN) & 4095;
            int ce = (((hh2&15)<<8)|((hh3&15)<<4)|(m2W<<2)|m3W) & 4095;
            int cf = ((wr_b<<9)|(bin4(dWNW,1,10,36)<<7)|(bin4(dNNW,1,10,36)<<5)|(edir<<3)|(eq_W_N<<2)|hWW) & 4095;
            int ca2_w = (((hh2&3)<<5)|(edir<<3)|(m2W>0?4:0)|(m3W>0?2:0)|(wr_b>0)) & 127;
            int cmix = ((eq_N_NW<<5)|(eq_W_N<<4)|(gtier<<2)|(hW==0?2:0)|(hN==0?1:0)) & 63;

            int matched_cid = -1; uint32_t dec_px = 0;
            if (x > 0) {
                if (code_mix6_apm2(enc, &re, &rd, &mw_mix[cmix], &aw_apm, cmix, &aw_apm2, ca2_w,
                                   &cw_a[ca], &cw_b[cb], &cw_c[cc], &cw_d[cd], &cw_e[ce], &cw_f[cf],
                                   enc ? (pW == px) : 0)) {
                    matched_cid = 0; dec_px = pW;
                }
            }
            if (matched_cid < 0 && y > 0 && (x == 0 || pN != pW)) {
                int cb_n = ((nr_b<<8)|(nr_match<<6)|(eq_N_NW<<5)|(eq_W_NW<<4)|(eq_N_NN<<3)|(eq_W_WW<<2)|hNW) & 4095;
                int ce_n = (((hh2&15)<<8)|((hh3&15)<<4)|(m2N<<2)|m3N) & 4095;
                int cf_n = ((nr_b<<9)|(bin4(dWNW,1,10,36)<<7)|(bin4(dNNW,1,10,36)<<5)|(edir<<3)|(eq_W_N<<2)|hWW) & 4095;
                int ca2_n = (((hh2&3)<<5)|(edir<<3)|(nr_b>0?4:0)|(m2N>0?2:0)|(m3N>0)) & 127;
                if (code_mix6_apm2(enc, &re, &rd, &mn_mix[cmix], &an_apm, cmix, &an_apm2, ca2_n,
                                   &cn_a[ca], &cn_b[cb_n], &cn_c[cc], &cn_d[cd], &cn_e[ce_n], &cn_f[cf_n],
                                   enc ? (pN == px) : 0)) {
                    matched_cid = 1; dec_px = pN;
                }
            }

            uint32_t dhk = 0, rhk = 0;
            if (use_wh && chs >= 3 && x && y) {
                int q1 = iclamp(((gW - gN) >> 2) + 8, 0, 15);
                int q2 = iclamp(((gW - gNW) >> 2) + 8, 0, 15);
                int q3 = iclamp(((gNE - gN) >> 2) + 8, 0, 15);
                int q4 = iclamp(((rW - rN) >> 3) + 4, 0, 7);
                int q5 = iclamp(((bW - bN) >> 3) + 4, 0, 7);
                dhk = (uint32_t)((((q1<<12)|(q2<<8)|(q3<<4)|(q4<<1)|(q5>>2)) ^ (q5 << 13))) & WH_MASK;
                uint32_t qrW=((rW>>3)<<10)|((gW>>3)<<5)|(bW>>3);
                uint32_t qrN=((rN>>3)<<10)|((gN>>3)<<5)|(bN>>3);
                uint32_t qrNW=((rNW>>3)<<10)|((gNW>>3)<<5)|(bNW>>3);
                rhk = (((qrW*0x9e3779b1u)^(qrN*0x85ebca77u)^(qrNW*0xc2b2ae3du)) >> (32 - WH_BITS)) & WH_MASK;
            }

            int medG = med3(gW, gN, gNW);
            uint32_t hw2k=0,hn2k=0,hnnek=0,hwnwk=0;
            uint32_t c_px[MAX_C]; uint8_t c_id[MAX_C]; int nc = 0;
            int have_hashes = 0;
            int pm_best_d = 99999, prG = medG, prG_q8 = medG * 8, spr_g = 0;
            int prR_pm = med3(rW, rN, rNW), prB_pm = med3(bW, bN, bNW);
            uint32_t pm_best_px = 0, wh_best_px = 0;
            int pm_local_d = 99999, wh_best_raw = 99999;
            int wh_c0[6], wh_c1[6], wh_c2[6], wh_d[6]; int n_wh = 0;

            if (matched_cid < 0) {
                have_hashes = 1;
                if (x && y) { if (!nonflat) { h2k=hash2(pW,pN); h3k=hash3(pW,pNW,pN); } hwnwk=hash2(pW,pNW); }
                if (x >= 2) hw2k = hash2(pW, pWW);
                if (y >= 2) hn2k = hash2(pN, pNN);
                if (y && x + 1 < w) hnnek = hash2(pN, pNE);

                if (x > 0) { c_px[nc]=pW; c_id[nc]=0; nc++; }
                if (y > 0 && (x == 0 || pN != pW)) { c_px[nc]=pN; c_id[nc]=1; nc++; }
                int ci = nc;

                int has_lz = 0; uint32_t p_lz = 0;
                if (lz_run > 0) {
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

                // ---- 3-Channel Dual-Hash + Local 28-nb 6-px PatchMatch ----
                if (matched_cid < 0 && chs >= 3) {
                    int mR=(rW+rN)>>1, mG=(gW+gN)>>1, mB=(bW+bN)>>1;
                    int dWr=rW-mR, dWg=gW-mG, dWb=bW-mB, dNr=rN-mR, dNg=gN-mG, dNb=bN-mB;
                    int dNWr=rNW-mR, dNWg=gNW-mG, dNWb=bNW-mB, dNEr=rNE-mR, dNEg=gNE-mG, dNEb=bNE-mB;
                    double r_num = 0.0, g_num = 0.0, b_num = 0.0, g_den = 0.0;
                    int g_lo = 256, g_hi = -1;

                    if (x >= 6 && y >= 6 && x + 5 < w) {
                        for (int k=0; k<28; k++) {
                            int xx = x + BOX[k], yy = y + BOY[k];
                            const uint8_t *p = img_r + ((size_t)yy * w + xx) * chs;
                            const uint8_t *pWk = p - chs, *pNk = p - stride, *pNWk = p - stride - chs, *pNEk = p - stride + chs;
                            const uint8_t *pWWk = p - 2*chs, *pNNk = p - 2*stride;
                            int d_raw = iabs(pWk[0]-rW)+iabs(pWk[1]-gW)+iabs(pWk[2]-bW)
                                      + iabs(pNk[0]-rN)+iabs(pNk[1]-gN)+iabs(pNk[2]-bN)
                                      + ((iabs(pNWk[0]-rNW)+iabs(pNWk[1]-gNW)+iabs(pNWk[2]-bNW))>>1)
                                      + ((iabs(pNEk[0]-rNE)+iabs(pNEk[1]-gNE)+iabs(pNEk[2]-bNE))>>1)
                                      + ((iabs(pWWk[0]-rWW)+iabs(pWWk[1]-gWW)+iabs(pWWk[2]-bWW)
                                        + iabs(pNNk[0]-rNN)+iabs(pNNk[1]-gNN)+iabs(pNNk[2]-bNN)) >> 2);
                            int mRk=(pWk[0]+pNk[0])>>1, mGk=(pWk[1]+pNk[1])>>1, mBk=(pWk[2]+pNk[2])>>1;
                            int d_dc = iabs((pWk[0]-mRk)-dWr)+iabs((pWk[1]-mGk)-dWg)+iabs((pWk[2]-mBk)-dWb)
                                     + iabs((pNk[0]-mRk)-dNr)+iabs((pNk[1]-mGk)-dNg)+iabs((pNk[2]-mBk)-dNb)
                                     + ((iabs((pNWk[0]-mRk)-dNWr)+iabs((pNWk[1]-mGk)-dNWg)+iabs((pNWk[2]-mBk)-dNWb))>>1)
                                     + ((iabs((pNEk[0]-mRk)-dNEr)+iabs((pNEk[1]-mGk)-dNEg)+iabs((pNEk[2]-mBk)-dNEb))>>1)
                                     + ((iabs((pWWk[0]-mRk)-(rWW-mR))+iabs((pWWk[1]-mGk)-(gWW-mG))+iabs((pWWk[2]-mBk)-(bWW-mB))
                                       + iabs((pNNk[0]-mRk)-(rNN-mR))+iabs((pNNk[1]-mGk)-(gNN-mG))+iabs((pNNk[2]-mBk)-(bNN-mB))) >> 2)
                                     + ((iabs(mRk-mR)+iabs(mGk-mG)+iabs(mBk-mB)) >> 2);
                            int dm = d_raw < d_dc ? d_raw : d_dc;
                            if (d_raw < pm_local_d) { pm_local_d = d_raw; pm_best_px = load_px(p, chs); }
                            if (dm < pm_best_d) pm_best_d = dm;
                            double r_h = dclamp((double)p[0] + 0.125 * (double)(3*(rW-pWk[0]) + 3*(rN-pNk[0]) + (rNW-pNWk[0]) + (rNE-pNEk[0])), 0.0, 255.0);
                            double g_h = dclamp((double)p[1] + 0.125 * (double)(3*(gW-pWk[1]) + 3*(gN-pNk[1]) + (gNW-pNWk[1]) + (gNE-pNEk[1])), 0.0, 255.0);
                            double b_h = dclamp((double)p[2] + 0.125 * (double)(3*(bW-pWk[2]) + 3*(bN-pNk[2]) + (bNW-pNWk[2]) + (bNE-pNEk[2])), 0.0, 255.0);
                            double wt = INV_PM_F64[dm > 1023 ? 1023 : dm];
                            r_num += wt * r_h; g_num += wt * g_h; b_num += wt * b_h; g_den += wt;
                            if (dm <= pm_best_d + 12) { int gi=(int)(g_h+0.5); if (gi<g_lo) g_lo=gi; if (gi>g_hi) g_hi=gi; }
                        }
                    }
                    if (use_wh && x >= 2 && y >= 2) {
                        for (int pass=0; pass<2; pass++) {
                            int nw = pass ? rh_w : dh_w;
                            uint32_t *tbl = pass ? &rh[rhk * rh_w] : &dh[dhk * dh_w];
                            for (int s=0; s<nw; s++) {
                                uint32_t cp = tbl[s];
                                if (cp == 0xFFFFFFFFu) break;
                                int cx = (int)(cp & 65535u), cy = (int)(cp >> 16);
                                if (cx < 2 || cx + 1 >= w || cy < 2 || cy > y || (cy == y && cx >= x)) continue;
                                const uint8_t *p = img_r + ((size_t)cy * w + cx) * chs;
                                const uint8_t *pWk = p - chs, *pNk = p - stride, *pNWk = p - stride - chs, *pNEk = p - stride + chs;
                                const uint8_t *pWWk = p - 2*chs, *pNNk = p - 2*stride;
                                int d_raw = iabs(pWk[0]-rW)+iabs(pWk[1]-gW)+iabs(pWk[2]-bW)
                                          + iabs(pNk[0]-rN)+iabs(pNk[1]-gN)+iabs(pNk[2]-bN)
                                          + ((iabs(pNWk[0]-rNW)+iabs(pNWk[1]-gNW)+iabs(pNWk[2]-bNW))>>1)
                                          + ((iabs(pNEk[0]-rNE)+iabs(pNEk[1]-gNE)+iabs(pNEk[2]-bNE))>>1)
                                          + ((iabs(pWWk[0]-rWW)+iabs(pWWk[1]-gWW)+iabs(pWWk[2]-bWW)
                                            + iabs(pNNk[0]-rNN)+iabs(pNNk[1]-gNN)+iabs(pNNk[2]-bNN)) >> 2);
                                int d_score = d_raw;
                                if (!pass) {
                                    int mRk=(pWk[0]+pNk[0])>>1, mGk=(pWk[1]+pNk[1])>>1, mBk=(pWk[2]+pNk[2])>>1;
                                    int d_dc = iabs((pWk[0]-mRk)-dWr)+iabs((pWk[1]-mGk)-dWg)+iabs((pWk[2]-mBk)-dWb)
                                             + iabs((pNk[0]-mRk)-dNr)+iabs((pNk[1]-mGk)-dNg)+iabs((pNk[2]-mBk)-dNb)
                                             + ((iabs((pNWk[0]-mRk)-dNWr)+iabs((pNWk[1]-mGk)-dNWg)+iabs((pNWk[2]-mBk)-dNWb))>>1)
                                             + ((iabs((pNEk[0]-mRk)-dNEr)+iabs((pNEk[1]-mGk)-dNEg)+iabs((pNEk[2]-mBk)-dNEb))>>1)
                                             + ((iabs((pWWk[0]-mRk)-(rWW-mR))+iabs((pWWk[1]-mGk)-(gWW-mG))+iabs((pWWk[2]-mBk)-(bWW-mB))
                                               + iabs((pNNk[0]-mRk)-(rNN-mR))+iabs((pNNk[1]-mGk)-(gNN-mG))+iabs((pNNk[2]-mBk)-(bNN-mB))) >> 2)
                                             + ((iabs(mRk-mR)+iabs(mGk-mG)+iabs(mBk-mB)) >> 2);
                                    if (d_dc < d_score) d_score = d_dc;
                                }
                                int dm = d_score + 3;
                                if (d_raw < wh_best_raw) { wh_best_raw = d_raw; wh_best_px = load_px(p, chs); }
                                if (dm < pm_best_d) pm_best_d = dm;
                                double r_h = dclamp((double)p[0] + 0.125 * (double)(3*(rW-pWk[0]) + 3*(rN-pNk[0]) + (rNW-pNWk[0]) + (rNE-pNEk[0])), 0.0, 255.0);
                                double g_h = dclamp((double)p[1] + 0.125 * (double)(3*(gW-pWk[1]) + 3*(gN-pNk[1]) + (gNW-pNWk[1]) + (gNE-pNEk[1])), 0.0, 255.0);
                                double b_h = dclamp((double)p[2] + 0.125 * (double)(3*(bW-pWk[2]) + 3*(bN-pNk[2]) + (bNW-pNWk[2]) + (bNE-pNEk[2])), 0.0, 255.0);
                                double wt = INV_PM_F64[dm > 1023 ? 1023 : dm];
                                r_num += wt * r_h; g_num += wt * g_h; b_num += wt * b_h; g_den += wt;
                                if (dm <= pm_best_d + 12) { int gi=(int)(g_h+0.5); if (gi<g_lo) g_lo=gi; if (gi>g_hi) g_hi=gi; }
                                if (d_score <= 36) {
                                    int ins = n_wh;
                                    if (n_wh < 6) n_wh++;
                                    else if (d_score >= wh_d[5]) ins = -1;
                                    else ins = 5;
                                    if (ins >= 0) {
                                        int c1_h = iclamp((int)((swap_rb ? b_h : r_h) + 0.5), 0, 255);
                                        int c2_h = iclamp((int)((swap_rb ? r_h : b_h) + 0.5), 0, 255);
                                        int gh_i = iclamp((int)(g_h + 0.5), 0, 255);
                                        while (ins > 0 && d_score < wh_d[ins-1]) {
                                            wh_d[ins]=wh_d[ins-1]; wh_c0[ins]=wh_c0[ins-1]; wh_c1[ins]=wh_c1[ins-1]; wh_c2[ins]=wh_c2[ins-1]; ins--;
                                        }
                                        wh_d[ins]=d_score; wh_c0[ins]=gh_i; wh_c1[ins]=c1_h; wh_c2[ins]=c2_h;
                                    }
                                }
                            }
                        }
                    }
                    if (g_den > 0.0) {
                        double alpha = 900.0 / (900.0 + (double)pm_best_d * (double)pm_best_d);
                        double gf = alpha * (g_num / g_den) + (1.0 - alpha) * (double)medG;
                        double rf = alpha * (r_num / g_den) + (1.0 - alpha) * (double)med3(rW, rN, rNW);
                        double bf = alpha * (b_num / g_den) + (1.0 - alpha) * (double)med3(bW, bN, bNW);
                        prG_q8 = iclamp((int)(gf * 8.0 + 0.5), 0, 255 * 8);
                        prG = iclamp((prG_q8 + 4) >> 3, 0, 255);
                        prR_pm = iclamp((int)(rf + 0.5), 0, 255);
                        prB_pm = iclamp((int)(bf + 0.5), 0, 255);
                        spr_g = (g_hi >= g_lo) ? (g_hi - g_lo) : 0;
                    }
                }

                if (matched_cid < 0) {
                    int cand_lz_dx = 0, cand_lz_dy = 0; uint32_t p_lz_new = 0; int has_lz_new = 0;
                    if (!has_lz && x && y) {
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
                    if (pm_local_d <= 20 && pm_best_px) PUSH_C(pm_best_px, 22);
                    if (wh_best_raw <= 14 && wh_best_raw < pm_local_d && wh_best_px) PUSH_C(wh_best_px, 23);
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
                        int d3[MAX_C]; int min_d3 = 99999, n_close = 0;
                        for (int k=ci; k<nc; k++) {
                            int dk;
                            if (chs == 1) dk = iabs((int)c_px[k] - prG) * 3;
                            else {
                                int cR=(c_px[k]>>16)&255, cG=(c_px[k]>>8)&255, cB=c_px[k]&255;
                                dk = iabs(cR - prR_pm) + iabs(cG - prG) + iabs(cB - prB_pm);
                            }
                            d3[k] = dk;
                            if (dk < min_d3) min_d3 = dk;
                            if (dk <= 8) n_close++;
                        }
                        for (int i=ci+1; i<nc; i++) {
                            int dk = d3[i]; uint32_t pv = c_px[i]; uint8_t iv = c_id[i];
                            int j = i - 1;
                            while (j >= ci && d3[j] > dk) {
                                d3[j+1]=d3[j]; c_px[j+1]=c_px[j]; c_id[j+1]=c_id[j]; j--;
                            }
                            d3[j+1]=dk; c_px[j+1]=pv; c_id[j+1]=iv;
                        }

                        int any = 0;
                        if (enc) for (int k=ci; k<nc; k++) if (c_px[k] == px) { any = 1; break; }
                        int b_md3 = bin6(min_d3, 1, 4, 9, 18, 36);
                        int b_nc  = bin4(n_close, 1, 2, 4);
                        int b_pm  = bin4(pm_best_d, 8, 18, 36);
                        int b_cnt = bin4(nc - ci, 3, 7, 13);
                        int gd = ((b_md3<<9)|(b_pm<<7)|(b_nc<<5)|(gtier<<3)|(hW==2?4:0)|(hN==2?2:0)|(eq_N_NW)) & 4095;
                        int ge = (((hh2&15)<<8)|(b_md3<<5)|(b_cnt<<3)|(b_nc<<1)|(hNW==2)) & 4095;
                        int gf = ((b_md3<<8)|(b_pm<<6)|(hW<<4)|(hN<<2)|gtier) & 4095;
                        int gmix = ((b_md3>=3?32:0)|(b_md3==0?16:0)|(gtier<<2)|(hW==2?2:0)|(hN==2?1:0)) & 63;
                        int ga2  = ((b_md3<<4)|(b_pm<<2)|b_nc) & 127;
                        any = code_mix6_apm2(enc, &re, &rd, &mg_mix[gmix], &ag_apm, gmix, &ag_apm2, ga2,
                                             &cg_a[ca], &cg_b[cb], &cg_c[cc], &cg_d[gd], &cg_e[ge], &cg_f[gf], any);
                        if (any) {
                            int rbase0 = (((hW * 4 + hN) * 4 + gtier) * 4 + (eq_N_NW * 2 + eq_W_N)) * MAX_C;
                            int rbase1 = (((eq_N_NW * 2 + eq_N_NE) * 4 + (eq_W_NW * 2 + eq_W_N)) * 16 + (hNW * 4 + hNE)) * MAX_C;
                            int rem_rem = nc - ci;
                            for (int pos_i = 0; ci < nc; ci++, pos_i++, rem_rem--) {
                                if (ci == nc - 1) { matched_cid = c_id[ci]; dec_px = c_px[ci]; break; }
                                int idc = c_id[ci];
                                int dk = d3[ci];
                                int b_d3 = bin4(dk, 2, 7, 18);
                                int min_other = 99999;
                                for (int q=ci+1; q<nc; q++) if (d3[q] < min_other) min_other = d3[q];
                                int rel_d3 = (dk + 4 <= min_other) ? 0 : ((dk <= min_other) ? 1 : ((dk <= min_other + 6) ? 2 : 3));
                                int rbase2 = ((bin4(rem_rem, 2, 5, 10) * 4 + b_d3) * 16 + (hW * 4 + hN)) * MAX_C;
                                int rbase3 = ((b_d3 * 4 + bin4(pos_i, 1, 3, 7)) * 16 + (gtier * 4 + (eq_W_N*2 + eq_N_NW))) * MAX_C;
                                int rbase4 = ((rel_d3 * 4 + b_d3) * 16 + (bin4(rem_rem, 2, 5, 10) * 4 + b_pm)) * MAX_C;
                                int rbase5 = ((rel_d3 * 4 + bin4(pos_i, 1, 3, 7)) * 16 + (hW * 4 + gtier)) * MAX_C;
                                int pmc = ((b_d3 << 4) | (rel_d3 << 2) | (idc < 8 ? 0 : (idc < 18 ? 1 : (idc < 22 ? 2 : 3)))) & 63;
                                int pa2 = ((rel_d3 << 5) | (b_d3 << 3) | (bin4(rem_rem, 2, 5, 10) << 1) | (pos_i == 0)) & 127;
                                if (code_mix6_apm2(enc, &re, &rd, &pr_mix[pmc], &pr_apm, pmc, &pr_apm2, pa2,
                                    &pr_a[rbase0 + idc], &pr_b[rbase1 + idc], &pr_c[rbase2 + idc],
                                    &pr_d[rbase3 + idc], &pr_e[rbase4 + idc], &pr_f[rbase5 + idc],
                                    enc ? (c_px[ci] == px) : 0)) {
                                    matched_cid = idc; dec_px = c_px[ci]; break;
                                }
                            }
                        }
                    }
                    if (matched_cid == 3) { lz_dx = cand_lz_dx; lz_dy = cand_lz_dy; lz_run = 1; }
                    else lz_run = 0;
                } else { if (lz_run < 15) lz_run++; }
            } else { lz_run = 0; }

            int C0=0, C1=0, C2=0, A=255;
            int e0=0, e1=0, e2=0;
            if (matched_cid >= 0) {
                if (chs == 1) { C0 = (int)dec_px; e0 = C0 - medG; }
                else {
                    int Rv=(dec_px>>16)&255, Gv=(dec_px>>8)&255, Bv=dec_px&255; A=(dec_px>>24)&255;
                    C0 = Gv; C1 = swap_rb ? Bv : Rv; C2 = swap_rb ? Rv : Bv;
                    e0 = C0 - medG;
                    e1 = C1 - iclamp(med3(c1W, c1N, c1NW) + e0, 0, 255);
                    e2 = C2 - iclamp(med3(c2W, c2N, c2NW) + e0, 0, 255);
                }
            } else {
                int e0W = x?e0_row[cr+x-1]:0, e0N = y?e0_row[pr+x]:0;
                int e1W = x?e1_row[cr+x-1]:0, e1N = y?e1_row[pr+x]:0;
                int e2W = x?e2_row[cr+x-1]:0, e2N = y?e2_row[pr+x]:0;
                int eu0_n = ((x?eu0_row[cr+x-1]:0) + (y?eu0_row[pr+x]:0)) >> 1;
                int eu1_n = ((x?eu1_row[cr+x-1]:0) + (y?eu1_row[pr+x]:0)) >> 1;
                int eu2_n = ((x?eu2_row[cr+x-1]:0) + (y?eu2_row[pr+x]:0)) >> 1;
                int gmax = gg; if (g1 > gmax) gmax = g1; if (g2 > gmax) gmax = g2;
                int pm_bin = (pm_best_d < 10) ? 0 : ((pm_best_d < 22) ? 1 : ((pm_best_d < 40) ? 2 : 3));

                int gf_s = iclamp((prG_q8 - prG * 8) + 4, 0, 7);
                int gf_d = iabs(prG_q8 - prG * 8); if (gf_d > 3) gf_d = 3;
                int b_gg = bin6((gg*3 + gmax) >> 2, 1, 4, 12, 30, 75);
                int maxe0 = iabs(e0W) > iabs(e0N) ? iabs(e0W) : iabs(e0N);
                int b_e0 = bin6((maxe0 * 2 + eu0_n) / 3, 1, 2, 5, 11, 25);
                int b_dg = bin4(iabs(medG - prG), 1, 4, 12);
                int b_eu3 = bin4((eu0_n + eu1_n + eu2_n), 4, 14, 38);

                int z0 = (b_gg * 6 + b_e0) * 4 + pm_bin;
                int z1 = (pm_bin << 6) | (gtier << 4) | (b_dg << 2) | (iabs(e0W)>0?2:0) | (iabs(e0N)>0?1:0);
                int z2 = (bin4(eu0_n, 2, 6, 16) << 6) | (b_eu3 << 4) | (hW << 2) | hN;
                int z3 = (b_e0 << 5) | (b_dg << 3) | ((sign3(e0W) * 3 + sign3(e0N)) & 7);
                int z4 = (bin6(spr_g, 1, 3, 7, 15, 32) << 5) | (gf_d << 3) | (pm_bin << 1) | (hW==3);
                int z5 = (bin4(iabs(e0W)+iabs(e0N), 1, 6, 18) << 6) | (b_dg << 4) | (b_gg << 1) | (gf_d >= 2);
                int zmc = (gtier << 4) | (b_gg << 1) | (pm_best_d < 28);
                int za2 = (b_e0 << 4) | (gf_d << 2) | pm_bin;

                int s0 = (b_gg * 9 + sign3(e0W) * 3 + sign3(e0N)) & 127;
                int s1 = (sign3(medG - prG) * 27 + sign3(gW - prG) * 9 + sign3(gN - prG) * 3 + sign3(e0W)) & 127;
                int s2 = (b_e0 * 9 + sign3(gW - gNW) * 3 + sign3(gN - gNW)) & 127;
                int s3 = (gtier * 27 + sign3(e0W) * 9 + sign3(e0N) * 3 + sign3(gNE - gN)) & 127;
                int s4 = (gf_s << 2) | gtier;
                int s5 = (gf_s << 2) | sign3(medG - prG);
                int smc = (gtier << 2) | (sign3(e0W) + (sign3(e0N) == 2 ? 1 : 0));
                int sa2 = (gf_s << 2) | gtier;

                int forbid_0z = 0;
                if (chs == 1) { for (int k=0;k<nc;k++) if (c_px[k]==(uint32_t)prG) { forbid_0z=1; break; } }
                C0 = code_br5(m_c0, enc, &re, &rd, prG, enc ? (chs==1 ? r0[x] : r0[xc+1]) : 0, forbid_0z,
                              z0, z1, z2, z3, z4, z5, zmc, za2, s0, s1, s2, s3, s4, s5, smc, sa2);
                e0 = C0 - prG;

                if (chs >= 3) {
                    int n0[28], n1[28], n2[28];
                    for (int k=0; k<28; k++) {
                        int xx = x + BOX[k], yy = y + BOY[k];
                        if (xx >= 0 && xx < w && yy >= 0) {
                            const uint8_t *p = img_r + ((size_t)yy * w + xx) * chs;
                            n0[k]=p[1]; n1[k]=p[ch1_off]; n2[k]=p[ch2_off];
                        } else { n0[k]=k?n0[0]:0; n1[k]=k?n1[0]:0; n2[k]=k?n2[0]:0; }
                    }

                    // ---- Channel 1 (B when swap_rb) ----
                    double sw1=0.0, s0_w=0.0, s1_w=0.0, s00_w=0.0, s01_w=0.0;
                    for (int k=0; k<28; k++) {
                        int d0 = C0 - n0[k], ad0 = iabs(d0);
                        double wl = BPW_F[k] * INV_WLR8[ad0];
                        double v0 = (double)n0[k], v1 = (double)n1[k];
                        sw1 += wl; s0_w += wl*v0; s1_w += wl*v1; s00_w += wl*v0*v0; s01_w += wl*v0*v1;
                    }
                    double k1 = 1.0;
                    if (sw1 > 1e-9) {
                        double m0 = s0_w/sw1, m1 = s1_w/sw1;
                        double c00 = s00_w - sw1*m0*m0; if (c00 < 0.0) c00 = 0.0;
                        double c01 = s01_w - sw1*m0*m1;
                        k1 = dclamp((c01 + 0.20) / (c00 + 0.20), -2.0, 2.5);
                    }
                    double num1 = 0.0, den1 = 0.0;
                    int min_d0 = 256, lo1 = 256, hi1 = -1;
                    for (int k=0; k<28; k++) {
                        int d0 = C0 - n0[k], ad0 = iabs(d0);
                        if (ad0 < min_d0) min_d0 = ad0;
                        double wt = BPW_F[k] * INV_D225_F64[ad0];
                        double pk = dclamp((double)n1[k] + k1 * (double)d0, 0.0, 255.0);
                        if (k < 6 && ad0 <= min_d0 + 8) { int pki=(int)(pk+0.5); if (pki<lo1) lo1=pki; if (pki>hi1) hi1=pki; }
                        num1 += wt * pk; den1 += wt;
                    }
                    for (int s=0; s<n_wh; s++) {
                        int d0 = C0 - wh_c0[s], ad0 = iabs(d0);
                        if (ad0 < min_d0) min_d0 = ad0;
                        double wt = (24.0 / (1.0 + 0.05 * (double)wh_d[s])) * INV_D225_F64[ad0];
                        double pk = dclamp((double)wh_c1[s] + k1 * (double)d0, 0.0, 255.0);
                        num1 += wt * pk; den1 += wt;
                    }
                    int p1_q8 = iclamp((int)((num1 / den1) * 8.0 + 0.5), 0, 255 * 8);
                    int pr1 = iclamp((p1_q8 + 4) >> 3, 0, 255);
                    int p1_med = iclamp((int)((double)med3(c1W, c1N, c1NW) + k1 * (double)(C0 - medG) + 0.5), 0, 255);
                    int spr_1 = (hi1 >= lo1) ? (hi1 - lo1) : 0;
                    int f1_s = iclamp((p1_q8 - pr1 * 8) + 4, 0, 7);
                    int f1_d = iabs(p1_q8 - pr1 * 8); if (f1_d > 3) f1_d = 3;
                    int d_p1m = bin4(iabs(p1_med - pr1), 1, 3, 9);

                    int b_md0 = bin6(min_d0, 1, 3, 7, 16, 36);
                    int pe1 = iabs(e1W) > iabs(e1N) ? iabs(e1W) : iabs(e1N);
                    int b_1e = bin6((pe1 * 2 + eu1_n) / 3 > (spr_1 >> 1) ? ((pe1 * 2 + eu1_n) / 3) : (spr_1 >> 1), 1, 2, 5, 11, 25);
                    int z0_1 = (b_md0 * 6 + b_1e) * 4 + bin4(spr_1, 1, 5, 16);
                    int z1_1 = (bin4(iabs(e0), 1, 5, 16) << 6) | (b_md0 << 3) | (bin4(spr_1, 1, 5, 16) << 1) | (pe1 == 0);
                    int z2_1 = (bin4(eu1_n, 2, 6, 16) << 6) | (gtier << 4) | (d_p1m << 2) | (iabs(e1W)>0?2:0) | (iabs(e1N)>0?1:0);
                    int z3_1 = (b_1e << 5) | (d_p1m << 3) | ((sign3(p1_med - pr1) * 3 + sign3(e1W)) & 7);
                    int z4_1 = (bin4(iabs(e0), 1, 4, 14) << 6) | (f1_d << 4) | (b_md0 << 1) | (spr_1 == 0);
                    int z5_1 = (bin6(iabs(e1W)+iabs(e1N), 1, 3, 7, 16, 36) << 5) | (d_p1m << 3) | (f1_d << 1) | (min_d0 == 0);
                    int zmc1 = (gtier << 4) | (b_md0 << 1) | (min_d0 == 0);
                    int za21 = (b_1e << 4) | (f1_d << 2) | d_p1m;

                    int s0_1 = (b_md0 * 9 + sign3(e1W) * 3 + sign3(e1N)) & 127;
                    int s1_1 = (sign3(p1_med - pr1) * 27 + sign3(e0) * 9 + sign3(e1W) * 3 + sign3(e1N)) & 127;
                    int s2_1 = (b_1e * 9 + sign3(c1W - pr1) * 3 + sign3(c1N - pr1)) & 127;
                    int s3_1 = (gtier * 27 + sign3(e1W) * 9 + sign3(e1N) * 3 + sign3(p1_med - pr1)) & 127;
                    int s4_1 = (f1_s << 2) | gtier;
                    int s5_1 = (f1_s << 2) | sign3(p1_med - pr1);
                    int smc1 = (gtier << 2) | (sign3(p1_med - pr1) + (sign3(e1W) == 2 ? 1 : 0));
                    int sa21 = (f1_s << 2) | gtier;

                    C1 = code_br5(m_c1, enc, &re, &rd, pr1, enc ? r0[xc + ch1_off] : 0, 0,
                                  z0_1, z1_1, z2_1, z3_1, z4_1, z5_1, zmc1, za21,
                                  s0_1, s1_1, s2_1, s3_1, s4_1, s5_1, smc1, sa21);
                    e1 = C1 - pr1;

                    // ---- Channel 2 (R when swap_rb) ----
                    double rw=0,rg=0,rb=0,rr=0,rgg=0,rgb=0,rgr=0,rbb=0,rbr=0;
                    for (int k=0; k<28; k++) {
                        int d0 = C0 - n0[k], d1k = C1 - n1[k];
                        int d2s = d0 * d0 + d1k * d1k;
                        double invw = (d2s < 4096) ? INV_WLR16[d2s] : (1.0 / ((double)d2s + 16.0));
                        double wl = BPW_F[k] * invw;
                        double v0=(double)n0[k], v1=(double)n1[k], v2=(double)n2[k];
                        rw+=wl; rg+=wl*v0; rb+=wl*v1; rr+=wl*v2;
                        rgg+=wl*v0*v0; rgb+=wl*v0*v1; rgr+=wl*v0*v2; rbb+=wl*v1*v1; rbr+=wl*v1*v2;
                    }
                    double kba = 1.0, kra = 1.0, krba = 0.0;
                    if (rw > 1e-9) {
                        double reg2 = 0.15;
                        double mgx=rg/rw, mbx=rb/rw, mrx=rr/rw;
                        double ggx=rgg-rw*mgx*mgx; if (ggx<0.0) ggx=0.0;
                        double gbx=rgb-rw*mgx*mbx, grx=rgr-rw*mgx*mrx;
                        double bbx=rbb-rw*mbx*mbx; if (bbx<0.0) bbx=0.0;
                        double brx=rbr-rw*mbx*mrx;
                        kba  = dclamp((gbx + reg2) / (ggx + reg2), -2.0, 2.5);
                        kra  = dclamp((grx + reg2) / (ggx + reg2), -2.0, 2.5);
                        double vbx = bbx - 2.0*kba*gbx + kba*kba*ggx; if (vbx<0.0) vbx=0.0;
                        double vrx = brx - kba*grx - kra*gbx + kba*kra*ggx;
                        krba = dclamp(vrx / (vbx + reg2), -2.0, 2.5);
                    }
                    double num2 = 0.0, den2 = 0.0;
                    int min_d01 = 512, lo2 = 256, hi2 = -1;
                    for (int k=0; k<28; k++) {
                        int d0 = C0 - n0[k], d1k = C1 - n1[k];
                        int d1 = iabs(d0) + iabs(d1k);
                        if (d1 < min_d01) min_d01 = d1;
                        double wt = BPW_F[k] * INV_D3_F64[d1];
                        double pk = dclamp((double)n2[k] + kra * (double)d0 + krba * ((double)d1k - kba * (double)d0), 0.0, 255.0);
                        if (k < 6 && d1 <= min_d01 + 10) { int pki=(int)(pk+0.5); if (pki<lo2) lo2=pki; if (pki>hi2) hi2=pki; }
                        num2 += wt * pk; den2 += wt;
                    }
                    for (int s=0; s<n_wh; s++) {
                        int d0 = C0 - wh_c0[s], d1k = C1 - wh_c1[s];
                        int d1 = iabs(d0) + iabs(d1k);
                        if (d1 <= 10 && wh_d[s] <= 24) {
                            if (d1 < min_d01) min_d01 = d1;
                            double wt = (12.0 / (1.0 + 0.08 * (double)wh_d[s])) * INV_D3_F64[d1];
                            double pk = dclamp((double)wh_c2[s] + kra * (double)d0 + krba * ((double)d1k - kba * (double)d0), 0.0, 255.0);
                            num2 += wt * pk; den2 += wt;
                        }
                    }
                    int p2_q8 = iclamp((int)((num2 / den2) * 8.0 + 0.5), 0, 255 * 8);
                    int pr2 = iclamp((p2_q8 + 4) >> 3, 0, 255);
                    int p2_med = iclamp((int)((double)med3(c2W, c2N, c2NW) + kra*(double)(C0 - medG) + krba*(double)e1 + 0.5), 0, 255);
                    int spr_2 = (hi2 >= lo2) ? (hi2 - lo2) : 0;
                    int f2_s = iclamp((p2_q8 - pr2 * 8) + 4, 0, 7);
                    int f2_d = iabs(p2_q8 - pr2 * 8); if (f2_d > 3) f2_d = 3;
                    int d_p2m = bin4(iabs(p2_med - pr2), 1, 3, 9);

                    int forbid_2z = 0;
                    if (chs == 3) {
                        int Rc = swap_rb ? pr2 : C1, Bc = swap_rb ? C1 : pr2;
                        uint32_t cand_px = 0xFF000000u | ((uint32_t)Rc << 16) | ((uint32_t)C0 << 8) | (uint32_t)Bc;
                        for (int k=0; k<nc; k++) if (c_px[k] == cand_px) { forbid_2z = 1; break; }
                    }
                    int b_md01 = bin6(min_d01, 1, 3, 8, 18, 42);
                    int pe2 = iabs(e2W) > iabs(e2N) ? iabs(e2W) : iabs(e2N);
                    int b_2e = bin6((pe2 * 2 + eu2_n) / 3 > (spr_2 >> 1) ? ((pe2 * 2 + eu2_n) / 3) : (spr_2 >> 1), 1, 2, 5, 11, 25);
                    int z0_2 = (b_md01 * 6 + b_2e) * 4 + bin4(spr_2, 1, 5, 16);
                    int z1_2 = (bin4(iabs(e1), 1, 4, 14) << 6) | (b_md01 << 3) | (bin4(spr_2, 1, 5, 16) << 1) | (pe2 == 0);
                    int z2_2 = (bin4(eu2_n, 2, 6, 16) << 6) | (gtier << 4) | (d_p2m << 2) | (iabs(e2W)>0?2:0) | (iabs(e2N)>0?1:0);
                    int z3_2 = (b_2e << 5) | (d_p2m << 3) | ((sign3(p2_med - pr2) * 3 + sign3(e2W)) & 7);
                    int z4_2 = (bin4(iabs(e1), 1, 4, 14) << 6) | (f2_d << 4) | (b_md01 << 1) | (spr_2 == 0);
                    int z5_2 = (bin6(iabs(e2W)+iabs(e2N), 1, 3, 7, 16, 36) << 5) | (d_p2m << 3) | (f2_d << 1) | (min_d01 == 0);
                    int zmc2 = (gtier << 4) | (b_md01 << 1) | (min_d01 == 0);
                    int za22 = (b_2e << 4) | (f2_d << 2) | d_p2m;

                    int s0_2 = (b_md01 * 9 + sign3(e2W) * 3 + sign3(e2N)) & 127;
                    int s1_2 = (sign3(p2_med - pr2) * 27 + sign3(e1) * 9 + sign3(e2W) * 3 + sign3(e2N)) & 127;
                    int s2_2 = (b_2e * 9 + sign3(c2W - pr2) * 3 + sign3(c2N - pr2)) & 127;
                    int s3_2 = (gtier * 27 + sign3(e2W) * 9 + sign3(e2N) * 3 + sign3(p2_med - pr2)) & 127;
                    int s4_2 = (f2_s << 2) | gtier;
                    int s5_2 = (f2_s << 2) | sign3(p2_med - pr2);
                    int smc2 = (gtier << 2) | (sign3(p2_med - pr2) + (sign3(e2W) == 2 ? 1 : 0));
                    int sa22 = (f2_s << 2) | gtier;

                    C2 = code_br5(m_c2, enc, &re, &rd, pr2, enc ? r0[xc + ch2_off] : 0, forbid_2z,
                                  z0_2, z1_2, z2_2, z3_2, z4_2, z5_2, zmc2, za22,
                                  s0_2, s1_2, s2_2, s3_2, s4_2, s5_2, smc2, sa22);
                    e2 = C2 - pr2;

                    int R_f = swap_rb ? C2 : C1, B_f = swap_rb ? C1 : C2;
                    if (chs == 4) {
                        int prA = med3(aW, aN, aNW);
                        int ga = iabs(aW-aNW)+iabs(aN-aNW)+iabs(aNE-aN);
                        int ca_i = bin6(ga, 1, 4, 12, 32, 80);
                        uint32_t cand_prA = ((uint32_t)prA << 24) | ((uint32_t)R_f << 16) | ((uint32_t)C0 << 8) | (uint32_t)B_f;
                        int forbid_az = 0;
                        for (int k=0;k<nc;k++) if (c_px[k] == cand_prA) { forbid_az = 1; break; }
                        A = code_br5(m_ca, enc, &re, &rd, prA, enc ? r0[xc+3] : 0, forbid_az,
                                     ca_i, ca_i, ca_i, ca_i, ca_i, ca_i, ca_i, ca_i,
                                     ca_i, ca_i, ca_i, ca_i, ca_i, ca_i, ca_i, ca_i);
                    }
                    dec_px = ((uint32_t)A << 24) | ((uint32_t)R_f << 16) | ((uint32_t)C0 << 8) | (uint32_t)B_f;
                } else {
                    dec_px = (uint32_t)C0;
                }
            }

            if (!enc) {
                if (chs == 1) r0_w[x] = (uint8_t)C0;
                else {
                    r0_w[xc]=(uint8_t)((dec_px>>16)&255); r0_w[xc+1]=(uint8_t)((dec_px>>8)&255); r0_w[xc+2]=(uint8_t)(dec_px&255);
                    if (chs == 4) r0_w[xc+3]=(uint8_t)((dec_px>>24)&255);
                }
            }
            e0_row[cr+x]=(int16_t)e0; e1_row[cr+x]=(int16_t)e1; e2_row[cr+x]=(int16_t)e2;
            int ae0=iabs(e0), ae1=iabs(e1), ae2=iabs(e2);
            eu0_row[cr+x]=(uint16_t)((2*ae0 + (x?eu0_row[cr+x-1]:0) + (y?eu0_row[pr+x]:0)) >> 2);
            eu1_row[cr+x]=(uint16_t)((2*ae1 + (x?eu1_row[cr+x-1]:0) + (y?eu1_row[pr+x]:0)) >> 2);
            eu2_row[cr+x]=(uint16_t)((2*ae2 + (x?eu2_row[cr+x-1]:0) + (y?eu2_row[pr+x]:0)) >> 2);
            uint8_t hcode = (matched_cid == 0) ? 0 : ((matched_cid == 1) ? 1 : ((matched_cid >= 0) ? 2 : 3));
            hit_row[cr+x] = hcode;
            if (matched_cid == 0) w_run++; else w_run = 0;
            wrun_row[cr + x] = (uint16_t)w_run;
            nrun_row[cr + x] = (matched_cid == 1) ? (uint16_t)(n_run_above + 1) : 0;

            if (nonflat) {
                h2_push(&h2[h2k], dec_px);
                h2_push(&h3[h3k], dec_px);
                lz_pos[h2k] = (uint32_t)((((uint32_t)y << 14) | (uint32_t)x) + 1u);
                h_hit2[h2k] = (uint8_t)((h_hit2[h2k] << 2) | hcode);
                h_hit3[h3k] = (uint8_t)((h_hit3[h3k] << 2) | hcode);
            }
            if (have_hashes) {
                if (x && y) { h2_push(&h_wnw[hwnwk], dec_px); if (!nonflat) { h2_push(&h2[h2k], dec_px); h2_push(&h3[h3k], dec_px); lz_pos[h2k] = (uint32_t)((((uint32_t)y << 14) | (uint32_t)x) + 1u); } }
                if (x >= 2) h2_push(&hw2[hw2k], dec_px);
                if (y >= 2) h2_push(&hn2[hn2k], dec_px);
                if (y && x + 1 < w) h2_push(&h_nne[hnnek], dec_px);
            }
            if (use_wh && chs >= 3 && x && y && (have_hashes || nonflat)) {
                uint32_t pos_id = ((uint32_t)y << 16) | (uint32_t)x;
                uint32_t *dp = &dh[dhk * dh_w];
                for (int s=dh_w-1; s>0; s--) dp[s] = dp[s-1];
                dp[0] = pos_id;
                uint32_t *rp = &rh[rhk * rh_w];
                for (int s=rh_w-1; s>0; s--) rp[s] = rp[s-1];
                rp[0] = pos_id;
            }
            pWW = pW; pW = dec_px;
        }
    }
    size_t esz = 0;
#ifndef LIMG6_WASM
    if (enc) esz = 5 + rc_enc_finish(&re);
#endif
    FREE(cw_a); FREE(cw_b); FREE(cw_c); FREE(cw_d); FREE(cw_e); FREE(cw_f);
    FREE(cn_a); FREE(cn_b); FREE(cn_c); FREE(cn_d); FREE(cn_e); FREE(cn_f);
    FREE(cg_a); FREE(cg_b); FREE(cg_c); FREE(cg_d); FREE(cg_e); FREE(cg_f);
    FREE(pr_a); FREE(pr_b); FREE(pr_c); FREE(pr_d); FREE(pr_e); FREE(pr_f);
    FREE(m_c0); FREE(m_c1); FREE(m_c2); FREE(m_ca);
    FREE(hit_row); FREE(e0_row); FREE(e1_row); FREE(e2_row);
    FREE(eu0_row); FREE(eu1_row); FREE(eu2_row); FREE(wrun_row); FREE(nrun_row);
    FREE(h2); FREE(h3); FREE(hw2); FREE(hn2); FREE(h_nne); FREE(h_wnw); FREE(lz_pos);
    FREE(h_hit2); FREE(h_hit3);
    FREE(dh); FREE(rh);
    return enc ? esz : (size_t)w * h * chs;
}

#ifdef LIMG6_WASM
__attribute__((export_name("limg6_decode")))
int limg6_decode(const uint8_t *in, size_t in_len, uint8_t *out) {
    if (in_len < 5) return -1;
    int w = in[0] | ((int)in[1] << 8), h = in[2] | ((int)in[3] << 8), flags = in[4];
    if (w <= 0 || h <= 0) return -1;
    return (int)limg6_codec(0, NULL, out, w, h, flags, (uint8_t *)in, in_len);
}
#else
static int run_best_one(const char *raw_path, int w, int h, const char *spec, const char *out_path) {
    int f_list[16], nf = 0;
    const char *p = spec;
    while (*p && nf < 16) {
        f_list[nf++] = atoi(p);
        while (*p && *p != ',') p++;
        if (*p == ',') p++;
    }
    if (nf == 0) f_list[nf++] = 5;
    int ch_code = (f_list[0] >> 5) & 3;
    int chs = (ch_code == 1) ? 1 : ((ch_code == 2) ? 4 : 3);
    size_t nb = (size_t)w * h * chs;
    uint8_t *img = (uint8_t *)malloc(nb), *dec = (uint8_t *)malloc(nb);
    uint8_t *bs  = (uint8_t *)malloc(nb * 2 + 65536), *best_bs = (uint8_t *)malloc(nb * 2 + 65536);
    if (!img || !dec || !bs || !best_bs) return 2;
    FILE *f = fopen(raw_path, "rb");
    if (!f || fread(img, 1, nb, f) != nb) { if (f) fclose(f); return 3; }
    fclose(f);
    size_t best_sz = (size_t)-1; int best_fl = f_list[0];
    for (int i=0; i<nf; i++) {
        size_t sz = limg6_codec(1, img, NULL, w, h, f_list[i], bs, 0);
        if (sz < best_sz) { best_sz = sz; best_fl = f_list[i]; memcpy(best_bs, bs, sz); }
    }
    size_t dlen = limg6_codec(0, NULL, dec, w, h, best_fl, best_bs, best_sz);
    if (dlen != nb || memcmp(img, dec, nb) != 0) { fprintf(stderr, "MISMATCH %s fl=%d\n", raw_path, best_fl); return 4; }
    FILE *of = fopen(out_path, "wb");
    if (!of || fwrite(best_bs, 1, best_sz, of) != best_sz) { if (of) fclose(of); return 5; }
    fclose(of);
    printf("%zu\t%d\n", best_sz, best_fl);
    free(img); free(dec); free(bs); free(best_bs);
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "--batch") == 0) {
        char line[4096];
        while (fgets(line, sizeof(line), stdin)) {
            char *rp = strtok(line, "\t\r\n"); if (!rp) continue;
            char *ws = strtok(NULL, "\t\r\n"), *hs = strtok(NULL, "\t\r\n");
            char *op = strtok(NULL, "\t\r\n"), *sp = strtok(NULL, "\t\r\n");
            if (!ws || !hs || !op || !sp) continue;
            int rc = run_best_one(rp, atoi(ws), atoi(hs), sp, op);
            if (rc != 0) return rc;
            fflush(stdout);
        }
        return 0;
    }
    if (argc >= 7 && strcmp(argv[1], "--one") == 0) {
        return run_best_one(argv[2], atoi(argv[3]), atoi(argv[4]), argv[5], argv[6]);
    }
    int flags = atoi(argv[1]);
    size_t l5_ref[6] = {367808, 623998, 506887, 413474, 399493, 130055};
    uint8_t *img=(uint8_t*)malloc(1024*1024*3), *dec=(uint8_t*)malloc(1024*1024*3), *bs=(uint8_t*)malloc(1024*1024*3+65536);
    size_t tot=0, tot_ref=0; double dt=0;
    for (int i=0;i<6;i++) {
        FILE *f=fopen(argv[i+2],"rb"); fread(img,1,1024*1024*3,f); fclose(f);
        size_t sz = limg6_codec(1, img, NULL, 1024, 1024, flags, bs, 0);
        clock_t t0=clock();
        limg6_codec(0, NULL, dec, 1024, 1024, flags, bs, sz);
        dt += (double)(clock()-t0)/CLOCKS_PER_SEC;
        if (memcmp(img, dec, 1024*1024*3) != 0) { fprintf(stderr, "MISMATCH p%d fl=%d\n", i, flags); return 4; }
        tot += sz; tot_ref += l5_ref[i];
        printf("  p%d:%7zu (%+7ld)", i, sz, (long)sz - (long)l5_ref[i]);
    }
    printf("\nLIMG06 final fl=%3d: TOTAL=%7zu B (%+7ld B vs LIMG05 %zu!!) | dec=%.2fs\n",
           flags, tot, (long)tot - (long)tot_ref, tot_ref, dt);
    return 0;
}
#endif
