<div align="center">

<img src="docs/media/banner.webp" alt="webcraft" width="100%" />

**Minecraft: Java Edition 26.4.1, playable in a browser tab.**

[![GitHub stars](https://img.shields.io/github/stars/chiikabu/webcraft?style=for-the-badge&color=4c9a6e&labelColor=111827)](https://github.com/chiikabu/webcraft/stargazers)
[![Last commit](https://img.shields.io/github/last-commit/chiikabu/webcraft?style=for-the-badge&color=7c6ce6&labelColor=111827)](https://github.com/chiikabu/webcraft/commits)

<p align="center">
  <a href="https://discord.gg/2DJyqZBRC7">
    <img src="docs/media/discord-button.svg" alt="Join our Discord" width="352" />
  </a>
</p>

<img src="docs/media/shaders-dusk.webp" alt="webcraft running Complementary Unbound shaders at 4K and 32-chunk render distance on WebGPU" width="800" />

*Complementary Unbound r5.10 at 32-chunk render distance on WebGPU (4K)*

</div>

---

webcraft compiles Minecraft: Java Edition 26.4.1 to WebAssembly (`WasmGC` + `SIMD`) with a WebGPU renderer and a WebGL 2 fallback. It runs in Chromium browsers and Safari.

## Shaders

Iris and OptiFine shader packs run on WebGPU and WebGL 2. You can install packs from the built-in Modrinth browser or drop a `.zip` onto the page.

<p align="center">
  <img src="docs/media/shaders.webp" alt="Built-in Modrinth shader browser" width="640" />
</p>

## Mods

Fabric, Quilt, and Mixin `.jar` mods plus `.mrpack` modpacks load and run in the browser through an in-browser JVM translator, with Modrinth search built in. Open **Mods...** from the Title Screen, Pause Menu, or Create New World (or drag and drop `.jar` / `.mrpack` files onto the page) — mods work both offline and when hosted locally with `python scripts/serve_minecraft_web.py --web site-26.4.1` (which includes the built-in `/__mod_proxy` for Modrinth downloads).

<p align="center">
  <img src="docs/media/mods.webp" alt="Built-in Modrinth mod browser" width="640" />
</p>

## Multiplayer & LAN

You can host a singleplayer world from the browser using Open to LAN and join friends in LAN Worlds. Eaglercraft `wss://` servers work directly in the server list. For regular Java servers, LAN discovery, and Microsoft auth, point the in-game Relays menu (or `scripts/encode_relays.py`) at a [vex](https://github.com/chiikabu/vex) relay.

<p align="center">
  <img src="docs/media/lan.webp" alt="Hosting a LAN world from the browser" width="640" />
</p>

<p align="center">
  <img src="docs/media/multiplayer.webp" alt="Multiplayer server list with Eaglercraft wss:// support" width="640" />
</p>

## Profiles & Skins

Supports offline and Microsoft accounts, custom `.png` skin uploads, and all 16 Legacy Console Edition skins.

<p align="center">
  <img src="docs/media/skins.webp" alt="Profile and Legacy Console Edition skin picker" width="640" />
</p>

## Build

You need Minecraft 26.4.1 (started once from the official launcher), JDK 17 and JDK 25, Python 3.10+ with `pillow`, Git, Node.js, and 16 GB of RAM. `wasm-opt` and [Zig](https://ziglang.org) are optional (for smaller builds and single-file offline HTML bundles).

This development port uses `build/26.4.1/` and `site-26.4.1/`. The `263` module names are shared with the previous port. `webcraft-version.json` describes the published Webcraft release, not the Minecraft version used to build locally.

```sh
python build.py preflight
python build.py all --jdk17 /path/to/jdk-17 --jdk25 /path/to/jdk-25
python scripts/serve_minecraft_web.py --web site-26.4.1
```

Open `http://127.0.0.1:8262`. To pack a finished build into a single offline HTML file, run `python scripts/make_offline.py --web site-26.4.1`.

For a nonstandard launcher location, set `WEBCRAFT_MINECRAFT_DIR` to the folder containing `versions/`, `libraries/` and `assets/`. This lets `build.py` and the bootstrapped checks use the same installation. An explicit `--minecraft-dir` takes precedence.

For Java mods, [prepare the linked mod engine](scripts/mod_engine/README.md#build-a-matching-set-of-files) and stage with `python build.py site --mod-engine build/mod-engine` before packaging. The same staged files support hosted and single-file builds.

## Performance

<p align="center">
  <img src="docs/media/perf-f3.webp" alt="267 FPS at 32-chunk render distance on WebGPU with no shaders" width="800" />
  <br />
  <em>267 FPS at 32-chunk render distance on WebGPU, no shaders</em>
</p>

<p align="center">
  <img src="docs/media/shaders-f3.webp" alt="127 FPS at 32-chunk render distance with Complementary Unbound r5.10 on WebGPU" width="800" />
  <br />
  <em>127 FPS in the same spot with Complementary Unbound r5.10 on WebGPU</em>
</p>

## Legal

There is no Minecraft code and there are no Minecraft assets in this repository. It only holds the browser platform layer, build tooling, and patches; the build reads your own 26.4.1 install from the official launcher. Don't host your build for other people, since it contains Mojang's game. This project is not affiliated with Mojang or Microsoft.

## License

Apache-2.0. Third-party notices are in [NOTICE](NOTICE).
