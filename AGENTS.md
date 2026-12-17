# AGENTS.md — Webcraft Engineering & Release Rules

This document defines the versioning, auto-update, changelog, and build invariants that future changes and AI agents must follow so updates never break existing hosted or offline builds.

---

## 1. Versioning Standard

Webcraft uses a strict SemVer-compatible scheme tied to the Minecraft release:

```text
<mc_major>.<mc_minor>.<release>[-<prerelease>]
```

- **`mc_major.mc_minor`**: Matches the target Minecraft version (currently `26.3`).
- **`release`**: Monotonic integer starting at `1` (`26.3.1`, `26.3.2`, ...). Increment on every user-facing release, fix, or update. Reset to `1` only when porting to a new Minecraft version.
- **`-prerelease`** (optional): `-beta.N` or `-rc.N`. Sorts strictly lower than the same numeric release without suffix (e.g. `26.3.2-rc.1 < 26.3.2`).

### Source of Truth — Do NOT Confuse the Three Version Files

| File | Purpose | Touch when shipping a Webcraft update? |
|---|---|---|
| `webcraft-version.json` (repo root) | **Webcraft app version, updater feed, and release changelog.** | **YES — update this every release.** |
| `port_version.json` (repo root) | Build-system metadata matching the Mojang client JAR (`"version": "26.3"`). | **NO** (only change on MC version ports). |
| `site/version.json` (generated) | Vanilla Minecraft `version.json` extracted from the MC JAR by `stage_site.py`. | **NEVER** overwrite or collide with it. |

`scripts/stage_site.py` copies `webcraft-version.json` into `site/webcraft-version.json` and stamps `<meta name="webcraft-version">` into staged HTML. `scripts/make_offline.py` embeds the same metadata into single-file offline builds. Never hardcode mismatched version strings across scripts.

---

## 2. Auto-Updater Compatibility Contract

The client checks for updates on opening via `target_teavm_263/wasm-gc/minecraft-web-updater.js` and exposes state to the main menu (`TitleScreen.java` + `WebUpdater.java`).

To ensure older deployed builds and offline HTML files can ALWAYS parse future updates without crashing or missing updates:

1. **Preserve `webcraft-version.json` schema (`schemaVersion: 1`)**:
   - Required top-level fields: `schemaVersion` (`1`), `version` (valid `MAJOR.MINOR.PATCH[-pre]`), `minecraftVersion`, `releaseDate` (`YYYY-MM-DD`), `feedUrl`, `downloadUrl`, `offlineHtmlUrl`, `releases` (array).
   - Required `releases[]` entry fields: `version`, `date` (`YYYY-MM-DD`), `changes` (array of non-empty strings).
   - You may add new optional fields, but **never remove or rename** existing keys or change their types.
2. **Keep historical releases in `releases[]`**:
   - Prepend each new release at the top of `releases[]` (newest first).
   - Do not delete recent previous entries — users skipping multiple versions (e.g. `26.3.1 -> 26.3.4`) see the aggregated changelog of every version between theirs and latest.
3. **Preserve offline & error resilience**:
   - Update checks must remain non-blocking (triggered post-TitleScreen) with a short network timeout.
   - Network failures, CORS blocks, or truly offline `file://` launches must fail silently without throwing or blocking startup.
   - Clicking **Ignore** stores only `webcraft.updater.ignoredVersion` in `localStorage`; a newer version must still prompt, and the Main Menu top-right `"Update available (vX.Y.Z)"` text must remain clickable to reopen the modal.
4. **Testing**:
   - Append `?testupdate=1` (or `?testupdate=26.3.9`) to the URL of either a staged site or offline `.html` file to test the prompt, changelog rendering, Ignore persistence, Main Menu corner button, and Update action without modifying `webcraft-version.json`.

---

## 3. Changelog Writing Standards (Concise, Non-AI-Slop)

Every entry in `webcraft-version.json -> releases[].changes` is shown directly to players in the update popup. Write like a terse human engineer writing patch notes:

### Rules
- **3 to 8 bullets per release** (1–2 for hotfixes).
- **1 sentence / fragment per bullet**, ideally **6–16 words** (hard cap ~110 characters).
- **Start with a concrete verb**: `Fixed`, `Added`, `Reduced`, `Optimized`, `Removed`, `Updated`, `Changed`.
- **State the concrete change and observable result**, not vague marketing prose.
- **No filler, no hype, no AI-slop adjectives.** Never use words/phrases like:
  - *"seamlessly"*, *"robust"*, *"comprehensive"*, *"cutting-edge"*, *"elevate"*, *"leverage"*, *"streamlined experience"*, *"delve"*, *"holistic"*, *"under-the-hood enhancements"*, *"various improvements and bug fixes"*.
- **No markdown formatting** (`**bold**`, backticks, headings) inside JSON change strings — they render as plain text list items.

### Examples

Good:
- `Fixed subtitles not showing in offline HTML builds`
- `Reduced cold startup time by deferring entity models past the title screen`
- `Fixed Mixin @ModifyExpressionValue targeting bridged MC methods`
- `Cut offline warm-boot RAM by loading structure NBT lazily from IndexedDB`

Bad (DO NOT WRITE):
- `Comprehensively overhauled and seamlessly elevated the subtitle subsystem for a more robust user experience`
- `Various performance optimizations and stability improvements under the hood`
- `Leveraged cutting-edge caching paradigms to streamline boot workflows`

---

## 4. Code, Patching & Build Safety Rules

1. **Mojang source patches (`patches/`)**:
   - Never commit decompiled Mojang `.java` files, `.jar` files, `.wasm` binaries, `site/`, `dist/`, or generated offline `.html` files.
   - Any edit to a patch-generated file under `port263/java/` or a TeaVM twin under `target_teavm_263/src/main/java/net/minecraft/` or `com/mojang/` must be composed into `patches/**/*.json`, updated in `patches/manifest.json`, and proven with:
     ```bash
     python3 scripts/verify_patches_composition.py
     ```
   - New TeaVM twins of previously unpatched MC classes must use `"isolated": true` in `patches/manifest.json`, be listed in `.gitignore`, AND have both `.class` and `$*.class` excluded from `flippedJar` in `gradle/game263/flipped-jar-excludes.txt` (otherwise `flippedJar` shadows the twin at TeaVM link time). `game263/build.gradle.kts` passes this file to `scripts/fabric_bake/FlipClassVersions.java` after declaring it as a task input.
2. **TeaVM `@JSBody` strict ES5**:
   - Every `@JSBody` script in Java must be strict ES5: use `var` and `function() {}` only.
   - Forbidden in `@JSBody`: `const`, `let`, `=>`, `Object.assign`, template literals, `.innerHTML`, `</script`, `<!--`, `]]>`.
3. **HTML/XML safety in `target_teavm_263/wasm-gc/*.js` and `scripts/make_offline.py`**:
   - Never emit raw `</script`, `<!--`, or `]]>` in JS strings or comments.
   - Never use `.innerHTML` for UI modals or overlays; build DOM elements with `document.createElement` and `textContent`.
   - Keep `scripts/make_offline.py` needle checks (`_check_index_html()`) and `PACKED_SCRIPTS` in sync with `target_teavm_263/wasm-gc/index.html` and `scripts/stage_site.py`.
4. **Fast iteration**:
   - Run `python scripts/dev_check.py` for the JAR-free checks. GitHub Actions runs `python3 scripts/dev_check.py --ci`.
   - See [Build architecture](docs/BUILD_ARCHITECTURE.md) for the Gradle and Python modules, which steps to rerun, and when to use `--fast`, `--daemon` and `--source-workers`.
5. **Full local verification before commit / release**:
   - `python3 scripts/verify_patches_composition.py`
   - `python3 scripts/jvm_translator_selfcheck.py`
   - `python3 scripts/webgpu_selfcheck.py`
   - `python3 scripts/wasm_simd/simd_kernels_selfcheck.py` (on Windows, add `--clang <path-to-zig-or-wasm-clang>` if system Clang lacks the `wasm32` target).
   - Run `python3 scripts/java_es5_audit.py --compile` on a bootstrapped checkout, then verify the link and test the staged and offline builds in a browser.
   - `node --check` on all edited `.js` files and `python3 -m py_compile` on all edited `.py` files.
   - Validate `webcraft-version.json` parses cleanly and its `version` matches the top entry in `releases[]`.
