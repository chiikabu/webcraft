# AGENTS.md — Webcraft Engineering & Release Rules

This document defines the versioning, auto-update, changelog, build, PR, and mod-engine invariants that contributors and AI agents must follow so changes never break hosted or offline builds.

---

## 1. Versioning Standard

Webcraft uses a strict SemVer-compatible scheme tied to the Minecraft release:

```text
<mc_major>.<mc_minor>.<release>[-<prerelease>]
```

- **`mc_major.mc_minor`**: Matches the target Minecraft version (currently `26.3`).
- **`release`**: Monotonic integer starting at `1` (`26.3.1`, `26.3.2`, ...). Increment only when cutting a published Webcraft release. Reset to `1` only when porting to a new Minecraft version.
- **`-prerelease`** (optional): `-beta.N` or `-rc.N`. Sorts strictly lower than the same numeric release without suffix (e.g. `26.3.2-rc.1 < 26.3.2`).

### Source of Truth — Do NOT Confuse the Three Version Files

| File | Purpose | Touch when shipping? |
|---|---|---|
| `webcraft-version.json` (repo root) | **Webcraft app version, updater feed, and release changelog.** | **Only when publishing a release build** to `chiikabu.moe/minecraft/download` (not on intermediate PRs, or live users get premature update prompts). |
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

- **3 to 8 bullets per release** (1–2 for hotfixes).
- **1 sentence / fragment per bullet**, ideally **6–16 words** (hard cap ~110 characters).
- **Start with a concrete verb**: `Fixed`, `Added`, `Reduced`, `Optimized`, `Removed`, `Updated`, `Changed`.
- **State the concrete change and observable result**, not vague marketing prose.
- **No filler, no hype, no AI-slop adjectives** (*"seamlessly"*, *"robust"*, *"comprehensive"*, *"cutting-edge"*, *"elevate"*, *"leverage"*, *"streamlined"*, *"holistic"*, *"under-the-hood enhancements"*, *"various improvements and bug fixes"*).
- **No markdown formatting** (`**bold**`, backticks, headings) inside JSON change strings — they render as plain text list items.

Examples:
- Good: `Fixed subtitles not showing in offline HTML builds`
- Good: `Reduced cold startup time by deferring entity models past the title screen`
- Bad: `Comprehensively overhauled and seamlessly elevated the subtitle subsystem for a more robust user experience`

---

## 4. Code, Patching & Build Safety Rules

1. **Mojang source patches (`patches/`)**:
   - Never commit decompiled Mojang `.java` files, `.jar` files, `.wasm` binaries, `site/`, `dist/`, or generated offline `.html` files.
   - Any edit to a patch-generated file under `port263/java/` or a TeaVM twin under `target_teavm_263/src/main/java/net/minecraft/` or `com/mojang/` must be composed into `patches/**/*.json`, updated in `patches/manifest.json`, and proven with `python3 scripts/verify_patches_composition.py`.
   - New TeaVM twins of previously unpatched MC classes must use `"isolated": true` in `patches/manifest.json`, be listed in `.gitignore`, AND have both `.class` and `$*.class` excluded from `flippedJar` in `gradle/game263/flipped-jar-excludes.txt` (otherwise `flippedJar` shadows the twin at TeaVM link time).
2. **TeaVM `@JSBody` strict ES5**:
   - Every `@JSBody` script in Java must be strict ES5 (`var` and `function() {}` only).
   - Forbidden in `@JSBody`: `const`, `let`, `=>`, `Object.assign`, template literals, `.innerHTML`, `</script`, `<!--`, `]]>`.
   - Enforced by `scripts/java_es5_audit.py`.
3. **HTML/XML safety in `target_teavm_263/wasm-gc/*.js` and `scripts/make_offline.py`**:
   - Never emit raw `</script`, `<!--`, or `]]>` in JS strings or comments.
   - Never use `.innerHTML` for UI modals or overlays; build DOM elements with `document.createElement` and `textContent`.
   - Keep `scripts/make_offline.py` needle checks (`_check_index_html()`) and `PACKED_SCRIPTS` in sync with `target_teavm_263/wasm-gc/index.html` and `scripts/stage_site.py`.
4. **Browser unload guard & gameplay QoL**:
   - Call `window.MinecraftWeb.allowUnload()` immediately before intentional `location.reload()` / `location.replace()` calls (inside timer callbacks, not ahead of async delays).
   - Never disarm the unload guard or reload out from under an active singleplayer world without flushing/disconnecting via `WebMods.reloadNow()`.
   - Gameplay shortcut blocking must keep DevTools (`F12`, `Ctrl+Shift+I/J/C`), `F11`, `Esc`, `Tab`, and `Ctrl+C/V/X` usable.
5. **Offline HTML (`file://`) & WebGL2**:
   - Offline single-file HTML runs outside a secure context (`navigator.gpu` and `crypto.subtle` are unavailable), so it always runs on WebGL2. Keep WebGL2 pacing, context-loss recovery, and local storage paths resilient on `file://`.

---

## 5. Mod Engine, Modrinth & Datapack Invariants

1. **Impossible mods policy (keep translator & Modrinth in sync)**:
   - `ENGINE_IMPOSSIBLE_MODS` in `target_teavm_263/wasm-gc/minecraft-web-jvm-translator.js` and `IMPOSSIBLE_MODS_BY_SLUG` / `IMPOSSIBLE_MODS_BY_ID` in `target_teavm_263/wasm-gc/minecraft-web-modrinth.js` must stay synchronized.
   - Only list **truly impossible** browser mods: native desktop OpenGL/Vulkan renderer replacements (Sodium, Iris, VulkanMod, Nvidium, Voxy, Canvas, Embeddium, Rubidium, OptiFabric, etc. and their hard addons), OS-thread GLFW hooks (Ixeris), or native desktop C++/JNI binaries (Physics Mod, Axiom, MCEF, WebDisplays).
   - **Never** block mods that have blanket Webcraft patches or work in the browser — notably `distanthorizons`, `bobby`, `vivecraft`, shader packs, and normal Fabric mods.
   - Modrinth search must hide impossible mods (auto-advancing filtered pages) and reject them — plus any mod requiring or bundling non-renderer impossible mods via JiJ — **before downloading JARs**. Mods not themselves on the impossible list that declare `sodium` / `indium` / `embeddium` / `rubidium` as a dependency (e.g. Continuity- or Particle Rain-style visual mods) should skip Sodium and still install and try to run with `isModLoaded("sodium") === false`. Resource/shader packs must exclude unusable transitive mods cleanly without failing the root pack.
   - Locally dropped impossible mods must appear RED with their reason in the Mods screen, must not trigger reload prompts, and must never steal crash culprit attribution from running mods.
2. **Datapack extraction (`ModJarInspector.java`)**:
   - Apply vanilla `pack.mcmeta` `"overlays"` using full `(major, minor)` pack format bounds, and strip `"overlays"` from the flattened extracted `pack.mcmeta`.
   - **Never** blindly merge loader-conditional `"fabric:overlays"` or `"neoforge:overlays"`.
   - Only auto-extract a single primary builtin datapack under `resourcepacks/<pack>/data/` when top-level `data/` is empty and `<pack>` either matches the mod ID or is the sole builtin datapack — never merge optional or multi-preset builtin packs alongside existing `data/`.
   - Bump `DATA_PACK_REVISION` or `ASSET_PACK_REVISION` whenever extraction output changes so stale cached zips in IndexedDB auto-regenerate.

---

## 6. Git, Pull Requests & Windows PowerShell Rules

1. **PR text hygiene (no mangled backticks or control characters)**:
   - On Windows PowerShell, **never** pass markdown with backticks inside double-quoted here-strings (`@" ... "@`) or double-quoted strings — PowerShell treats backtick (`` ` ``) as an escape character (`` `a `` -> BEL/`^G`, `` `b `` -> BS, `` `f `` -> FF, `` `n `` -> LF, `` `r `` -> CR, `` `v `` -> VT, `` `0 `` -> NUL truncation) and strips every backtick.
   - Always write PR descriptions using a **single-quoted here-string (`@' ... '@`)** piped to `gh pr create --body-file -` (or `gh pr edit <n> --body-file -`), or a UTF-8 file without BOM via `--body-file`.
   - Enforced automatically on every PR by `.github/workflows/pr-hygiene.yml` (`scripts/check_pr_text.py`).
2. **Branch & worktree hygiene**:
   - Never push experimental work directly to `main`. Develop in a clean feature branch/worktree branched from `main`, open a PR, wait for all CI checks (`verify` and `pr-metadata`) to pass, and squash-merge with `--delete-branch`.
   - Keep `main` as the **only** remote branch on GitHub and clean up temporary local worktrees/branches after merging.
3. **Windows PowerShell 5.1 shell notes**:
   - Do not chain commands with `&&` or `||`; use `;` and check `$LASTEXITCODE`.
   - Write source files as UTF-8 **without BOM** (`Set-Content -Encoding UTF8` in PowerShell 5.1 writes a UTF-8 BOM that breaks `javac` and parsers).

---

## 7. Verification & Testing

1. **Fast offline gate (run before every PR)**:
   ```bash
   python scripts/dev_check.py
   ```
   GitHub Actions runs `python3 scripts/dev_check.py --ci` on every push and PR. Keep `scripts/test_*.py` and `scripts/mod_engine/*.test.mjs` updated when adding invariants or fixing regressions.
2. **Build architecture**:
   - See [Build architecture](docs/BUILD_ARCHITECTURE.md) for Gradle/Python build modules, which steps to rerun, and `--fast`, `--daemon`, and `--source-workers`.
3. **Full local verification before cutting a release**:
   - `python3 scripts/verify_patches_composition.py`
   - `python3 scripts/jvm_translator_selfcheck.py`
   - `python3 scripts/webgpu_selfcheck.py`
   - `python3 scripts/wasm_simd/simd_kernels_selfcheck.py` (on Windows, add `--clang <path-to-zig-or-wasm-clang>` if system Clang lacks `wasm32`).
   - `python3 scripts/java_es5_audit.py --compile` on a bootstrapped checkout, then link and smoke-test both staged and offline HTML builds in a browser.
   - Validate `webcraft-version.json` parses cleanly and its `version` matches the top entry in `releases[]`.
