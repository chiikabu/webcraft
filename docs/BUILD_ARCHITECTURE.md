# Webcraft build architecture

Run commands from the repository root. `python build.py all` runs **preflight → sources → jar → compiler → link → site**. Run `scripts/make_offline.py` separately to pack the result. Named steps assume their inputs already exist.

## First build

Start Minecraft 26.4.1 once in the official launcher for the client JAR, libraries and assets. Use `--minecraft-dir` to change that location or `--jar` to override just the client. Run `python3 build.py preflight` to check the launcher inputs. `--metadata-only` checks the repository configuration without the game. The `263` module and runtime filenames are shared; generated client artifacts live under `build/26.4.1/` and `site-26.4.1/`.

Use Git, Python 3.12 with NumPy and Pillow, Node 24 and the Gradle wrapper. JDK 17 hosts Gradle and TeaVM. JDK 25 compiles the game and web target. Adjust the JDK directories below.

**Windows PowerShell**

```powershell
$env:JDK17_HOME = "$HOME\Tools\jdk-17"
$env:JDK25_HOME = "$HOME\Tools\jdk-25"
$env:JAVA_HOME = $env:JDK17_HOME
python -m pip install -r scripts/requirements-ci.txt
python build.py all --fast
python scripts/serve_minecraft_web.py --web site-26.4.1
```

**POSIX bash**

```bash
export JDK17_HOME="$HOME/Tools/jdk-17" JDK25_HOME="$HOME/Tools/jdk-25"
export JAVA_HOME="$JDK17_HOME"
python3 -m pip install -r scripts/requirements-ci.txt
python3 build.py all --fast
python3 scripts/serve_minecraft_web.py --web site-26.4.1
```

Open `http://127.0.0.1:8262/`. Use `python3` for Python commands on POSIX.

`build.py link` sets `JAVA_TOOL_OPTIONS=-Xss32m` and requests a **12 GiB TeaVM heap** (`--link-memory-mb 12288`) in a separate JVM. Budget for Gradle's 4 GiB heap and the OS too. The default `--no-daemon` releases Gradle memory between builds. On hosts with at least 24 GB RAM and free memory to spare, use `python build.py link --daemon --fast` for repeated links. Compiler bootstrap always uses `--no-daemon`. For a release candidate that has enough memory and link time, `--wasm-full` enables TeaVM's aggressive WasmGC optimizer before Binaryen. Measure it against the balanced profile because it trades link time for output size and runtime speed.

## Which step to rerun

| Change | Commands in order |
| --- | --- |
| Page JS, CSS or HTML in `target_teavm_263/wasm-gc/` | `python build.py site --fast` reuses `build/26.4.1/engine/`. Warm staging can take seconds and skips the link. |
| Platform Java in `target_teavm_263/src/main/java/` | Check `:target_teavm_263:compileJava` below, then `python build.py link --fast` and `python build.py site --fast`. Compose generated twins into patches first. |
| Mojang edits in `patches/` | `python build.py sources` → `python build.py jar` → `python build.py link` → `python build.py site`. Warm builds rerun only affected decompiler groups and edits. |
| `patches/compiler.patch` | Update its manifest checksum, run `python build.py compiler`, then link and stage. |
| Offline packer | `python scripts/make_offline.py --web site-26.4.1` writes to `dist/`. Install Zig for decoder builds. |

`--fast` keeps mandatory Wasm splitting, skips Binaryen and defaults Brotli quality to 4 instead of 11. `--no-wasm-opt` skips only Binaryen. For release measurements, omit both flags and check that `wasm-opt` succeeded.

## Package a page-only change

After a successful vanilla link and, for mod builds, a matching mod link and pack preparation, run

```powershell
python build.py package --mod-engine build/mod-engine
```

Omit `--mod-engine` for a vanilla site. This command takes the existing TeaVM outputs as inputs. It does not run Gradle or detect edits to Java sources. After a Java, patch, compiler, weaving or bridge signature change, rebuild the affected links and packs first. Keep the linked modules, engine table and symbol maps. Install Zig, Binaryen, Node and Python Brotli on the packaging host.

`package` is for release builds only: the feed's `minecraftVersion` must match the exact port target. For an unpublished port use `build.py site` and `scripts/make_offline.py` instead. `package` checks the release feed against its newest entry, verifies or rebuilds the vanilla split and Binaryen speed output, checks the requested mod engine, then stages once at Brotli 11. It requires successful `-O3` optimization and uses no built-in relays. It packs both HTML variants into `dist/` with `--profile extreme --xz-preset 9`. It never edits the feed or publishes a release.

For an already staged site, use `python scripts/make_offline.py --web site-26.4.1 --formats html --profile extreme --no-relays`. Keep `SOURCE_DATE_EPOCH` fixed for exact comparisons. Otherwise the archive records midnight on the staged Webcraft release date, falling back to the Unix epoch for old sites without a feed.

* `build/ogvp_v7/` holds the native tools and the verified metadata, audio and deduplication summary. Each build checks the loose objects and hashes the ordered corpus. Only a complete native SHA-256 round trip populates the cache.
* `build/26.4.1/offline-cache/` holds the verified Wasm container, asset and LIMG data, language stream, individual PPMd7 members, variant XZ streams and transport encodings. `build/26.4.1/stage-cache/` covers hosted compression and the shared XZ loader. Each new record binds the inputs, tools, options and output bytes to a SHA-256 digest. Invalid records are rebuilt. Use `make_offline.py --no-cache` to bypass the archive records.
* The archive total starts before the transform and audio passes. The separate stream timers overlap. Compare elapsed wall time for the whole command. A JS-only change to the translator usually changes the two `js_all` members and their transport encodings. Both solid XZ streams can stay unchanged.

**New vanilla class twin.** Register the JSON edits and output hashes in `patches/manifest.json` with `"isolated": true` on the family. Ignore the generated Java file in `.gitignore`. Add `package/Name.class` and `package/Name$*.class` to `gradle/game263/flipped-jar-excludes.txt` so the game JAR cannot shadow the twin. Run `python scripts/verify_patches_composition.py`, then follow the Mojang edits row.

### Compile Java without linking

Run `sources`, `jar` and `compiler` once first. Direct Gradle calls need the local TeaVM repository, toolchains and reconstructed JAR.

```powershell
.\gradlew.bat --no-daemon `
  "-Dmaven.repo.local=$PWD/build/26.4.1/teavm/maven" `
  "-Porg.gradle.java.installations.paths=$env:JDK17_HOME,$env:JDK25_HOME" `
  "-Pgame263.reconstructedJar=$PWD/build/26.4.1/client-26.4.1-patched.jar" `
  :target_teavm_263:compileJava
```

```bash
./gradlew --no-daemon \
  "-Dmaven.repo.local=$PWD/build/26.4.1/teavm/maven" \
  "-Porg.gradle.java.installations.paths=$JDK17_HOME,$JDK25_HOME" \
  "-Pgame263.reconstructedJar=$PWD/build/26.4.1/client-26.4.1-patched.jar" \
  :target_teavm_263:compileJava
```

## Build steps and caches

`build.py` validates the launcher JAR against `patches/manifest.json`. In `scripts/buildlib/`, `io_utils.py` handles hashing, stamps and atomic writes. `tools.py` discovers executables and fingerprints tools and ordered libraries.

With builds stopped, the generated outputs below can be removed and recreated by rerunning their step. Save edits to generated Java as patches first.

| Step | Inputs, outputs and recovery |
| --- | --- |
| `sources` | `scripts/buildlib/sources.py` caches Vineflower output by family group in `build/26.4.1/raw/` with tool and source hashes. The shared group runs alone, then isolated families run with `--source-workers 2` by default. Each JVM gets up to 4 GiB. Use `python build.py sources --source-workers 1` to limit memory. |
| Patch replay within `sources` | `scripts/source_edits.py` applies JSON edits to produce `port263/java/` and web twins. `build/26.4.1/sources.json` tracks patcher, raw, edit and output hashes. Delete this stamp to replay edits from verified raw sources. Replay overwrites modified generated files. |
| `jar` | JDK 25 compiles `port263/java/` in a temporary directory under `build/26.4.1/`. Assembly strips signatures and appends sorted replacements to produce `build/26.4.1/client-26.4.1-patched.jar`. Its `.stamp` checks sources, compiler, libraries, flags, assembly and output SHA-256. Remove the stamp to recompile. |
| `compiler` | Applies `patches/compiler.patch` to the pinned TeaVM commit and runs `publishToMavenLocal` into `build/26.4.1/teavm/maven`. `settings.gradle.kts` resolves the plugin via `mavenLocal()`. Removing `build/26.4.1/teavm/built.txt` forces a fresh fetch and replaces all of `build/26.4.1/teavm/`. |
| `link` | `:target_teavm_263:buildWasmGC` writes to `target_teavm_263/javascript-wasm-gc/wasm-gc/`. `scripts/buildlib/engine_cache.py` runs `port263/split_huge_wasm.py` (7,000,000-byte function limit), then optionally `scripts/optimize_engine.py`. It publishes `classes263.wasm`, runtime JS and any symbol map to `build/26.4.1/engine/`. |
| Engine reuse | `build/26.4.1/engine-cache/` stores split and optimized modules separately by input and script hashes. Optimization also keys on mode and tool identities. Cache hits verify output hashes and function sizes. A failed optimization falls back to the split module and retries next link. |
| `site` | `scripts/stage_site.py` recreates `site-26.4.1/` from page templates, engine, launcher assets, ViaVersion data and release metadata. `build/26.4.1/stage-cache/` holds shader, minification and compression results. |

`--force` bypasses Python reuse for sources, JAR assembly, engine processing and the WGSL stamp. Staging receives `--no-cache`. Compiler bootstrap and Gradle have independent checks. For stale Gradle output, add `--rerun-tasks --no-build-cache` to the affected wrapper invocation.

**Optional inputs**

- Staging attempts `tools/wgsl-translator/` with Cargo and `wasm32-unknown-unknown`, falling back to a prebuilt module or skipping it. Run `python build.py wgsl-translator` to require it.
- With `rustc` and the `wasm32-unknown-unknown` target, staging embeds the class marker scanner from `tools/class-guard/` into the translator before minification. Hosted and offline builds use the same script. The JavaScript scanner handles classes over 64 KiB and clients where Wasm initialization fails. Set `WEBCRAFT_CLASS_GUARD=0` for JS only or `WEBCRAFT_CLASS_GUARD=1` to require a successful Wasm build.
- On a packing cache miss, WSC05 can use the Rust instruction scanner and both WSC04 and WSC05 can use the Rust opcode pair counter. The host executables are cached in `build/wsc-native/` and stay out of the browser payload. Set `WEBCRAFT_WSC_NATIVE=0` for the Python implementation or `WEBCRAFT_WSC_NATIVE=1` to require native tools. Use `--no-cache` when comparing full archive runs. The same byte-for-byte validation runs in both modes.
- The [Blood decoder experiment](../scripts/bench/blood/README.md) compares standalone transport decoder sizes. It runs separately from staging and packaging.
- For Java mods, [link the mod engine and prepare matching packs](../scripts/mod_engine/README.md#build-a-matching-set-of-files) with `scripts/mod_engine/prepare.py`. Stage alongside the plain engine with `python build.py site --mod-engine build/mod-engine`.

## Gradle modules

`gradle.properties` enables parallel builds, task output caching and file watching. Root `build.gradle.kts` sets repository and Java defaults. Gradle tracks task inputs and restores eligible outputs. ViaVersion uses current timestamps and the async compiler patch embeds checkout paths, so those tasks stay local.

`game263/build.gradle.kts` runs `scripts/fabric_bake/FlipClassVersions.java` for `:game263:flippedJar`. It changes class major 69 to 68 per `port_version.json`, runs `scripts/fabric_bake/BakeDefaultMethods.java`, then applies `gradle/game263/flipped-jar-excludes.txt`. The reconstructed build writes `game263/build/libs/game263-reconstructed-flipped.jar`. Use `:game263:flipClassVersions` for directory output.

`target_teavm_263/build.gradle.kts` configures web sources, Java release 24, the compiler classpath, WasmGC entry points and optional mod weaving. It applies four scripts from `gradle/web263/`.

| Script | Responsibility |
| --- | --- |
| `jar-utils.gradle.kts` | Writes sorted overlays and filtered upstream entries with fixed timestamps and no compression. |
| `dependency-patches.gradle.kts` | Registers `patchClasslib`, `patchGson`, `patchGuava`, `patchDfu` and `patchViaVersion`. Java tools in `tools/dfu/` defer codec names. `tools/viaversion/` rewrites classes and extracts data to `target_teavm_263/build/viaversion-assets/`. |
| `teavm-compiler-patches.gradle.kts` | Generates `compiler-*-source/` including dispatch edits. `patchTeaVMCore` and `patchTeaVMTooling` supply the compiler process. |
| `wasm-runtime-patch.gradle.kts` | `patchWasmGCRuntime` finalizes `copyWasmGCRuntime` and `buildWasmGC` with weak-reference, linear-memory and fiber fixes. |

## Verification

**Local** — Run `python scripts/dev_check.py`. Use `--list` or select groups with `--only patches-composition java-es5-audit`.

**CI** — `.github/workflows/ci.yml` runs `python3 scripts/dev_check.py --ci` on Ubuntu with Python 3.12 and Node 24 for pushes and PRs to `main`, excluding documentation-only changes. It targets under a minute with no game JAR or Gradle build. Coverage includes tracked Python and JS syntax, patch composition, tracked ES5 and version audits, WebGPU, translator wiring, relay privacy, Python tests, Node self-checks and selected mod fixtures.

**Release** — Follow [AGENTS.md](../AGENTS.md#4-code-patching--build-safety-rules) after bootstrap. The full translator check reads generated twins. The compile audit uses `JAVA_HOME` and looks for JDK 25 under `~/Tools/jdk-25` or via Gradle discovery.

```bash
python3 scripts/verify_patches_composition.py
python3 scripts/java_es5_audit.py --compile
python3 scripts/webgpu_selfcheck.py
python3 scripts/jvm_translator_selfcheck.py
python3 scripts/wasm_simd/simd_kernels_selfcheck.py
python3 build.py link
python3 build.py site
python3 scripts/make_offline.py --web site-26.4.1
```

If Windows Clang lacks `wasm32`, pass `--clang` a Zig or Wasm Clang executable. If Zig 0.16 emits a stack access in `simd_cull_aabb_frustum_fog`, try this PowerShell command with your Zig path.

```powershell
$zig = "$HOME/Tools/zig-0.16.0/zig.exe".Replace('\', '/')
python scripts/wasm_simd/simd_kernels_selfcheck.py --clang "$zig cc -mllvm -unroll-threshold=600"
```

Test the served site and offline HTML in a browser. Check cold and warm startup, world entry, leave and rejoin, and console errors. Use `?testupdate=1` to check Ignore persistence and reopening from the main menu.

## Measure changes

Run both revisions sequentially on the same idle host with matching build flags, browser and renderer. Use Node and Playwright Chromium. Save separate JSON files per revision.

```bash
python3 scripts/bench/neon_bench.py --mode kernels --runs 5 --out build/kernels.json
python3 scripts/bench/neon_bench.py --mode app --site site --enter-world --runs 1 --rejoin-cycles 2 --out build/app.json
```

Compare medians and p95, separating worker kernel time from round-trip time. App defaults are WebGL, seed `123456789`, render distance 8 and simulation distance 6. Compare cold and warm startup separately and check memory after both rejoins. Label SwiftShader runs `SOFTWARE_RENDERED` and keep their FPS separate from hardware results.

**Build equivalence** — Snapshot after linking, rebuild the same targets, then compare.

```powershell
python scripts/bench/build_snapshot.py --root . --write "$env:TEMP\webcraft-before.json"
# Rebuild the same targets here.
python scripts/bench/build_snapshot.py --root . --compare "$env:TEMP\webcraft-before.json"
```

The helper records present outputs. A full build has the client and flipped JARs, seven patched JARs, generated patch sources and ViaVersion assets. Missing, extra, reordered or changed payloads fail. ZIP timestamp and compression differences are reported separately. Expect timestamp drift in the client and ViaVersion JARs. Across worktrees, `--allow-path-diff` permits only the checkout prefixes in `AsyncMethodFinder` literals for `async-cut.txt` and `build/async-report.txt`.
