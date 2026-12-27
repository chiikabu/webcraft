# Offline transport decoder size experiment

Run `python3 -B scripts/bench/blood/bench.py` from the repository root with [Blood 0.0.25](https://github.com/anomalyco/blood/releases/tag/v0.0.25), Clang with wasm32 support, wasm-ld, Binaryen (wasm-metadce and wasm-opt), and Node on PATH. The benchmark builds inside a temporary directory. The regular Webcraft build does not require Blood.

Both modules expose `decode(mode, input, inputLength, output, capacity)` and decode a whole UUTF4 or XUTF3 stream into a host-provided buffer. The C wrapper uses the codec from `scripts/uutf4.c`. The Blood version uses arithmetic for ASCII ranks and a single UTF-8 loop. This compares two implementations, so the difference includes algorithm and compiler choices.

## Results in bytes

Linux x86-64, Clang and LLD 21.1.8, Binaryen 120, Node 24.21.0. Each module passed 62 round trips against the Python encoder, plus checks for truncated input, short output buffers and writes past the output boundaries.

| Variant | Wasm | gzip 9 | Brotli 11 | Base64 |
| --- | ---: | ---: | ---: | ---: |
| C | 2,042 | 1,309 | 1,213 | 2,724 |
| Blood | 3,360 | 1,986 | 1,878 | 4,480 |
| C after trimming | 1,933 | 1,197 | 1,130 | 2,580 |
| Blood after trimming | 1,448 | 1,017 | 972 | 1,932 |

Blood starts larger. Keeping only `decode` and `memory` as roots lets Binaryen drop its unused allocator exports. After applying that step and `wasm-opt -Oz` to both, Blood saves 485 bytes of Wasm or 158 bytes with Brotli.

These numbers apply to the standalone decoder. The offline page uses a streaming C decoder linked with XZ and PPMd7. A production change would need to retain streaming, measure peak memory and throughput, and compare the final embedded page sizes.
