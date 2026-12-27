// SPDX-License-Identifier: Apache-2.0
// Match the input and output slices exposed by the Blood one-shot decoder.
#include "uutf4.c"
int32_t decode(int32_t mode, const uint8_t *src, uint32_t len, uint8_t *dst, uint32_t cap) {
    U4DecState state;
    if (len < 5) return -1;
    int32_t target = u4_dec_init_state(&state, mode, src);
    if (target < 0 || (uint32_t)target > cap) return -1;
    int32_t n = u4_dec_feed_state(&state, src + 5, len - 5, dst);
    return n < 0 || n == target ? n : -4;
}
