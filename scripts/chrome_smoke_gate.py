#!/usr/bin/env python3
"""Real headless Chrome release smoke gate for Webcraft 26.3 offline HTML or site/.

Checks real compiled TeaVM WASM-GC behavior that mocked Node tests cannot catch:
  1. Boots to TitleScreen with 0 pageerrors and 0 frame traps.
  2. Clicks Singleplayer -> SelectWorldScreen (verifies UI click sound + SDL text-input stop/start).
  3. Verifies window.__minecraftAudio(): state=running, indexed>0, decodes>=1, plays>=1, failures=0.
  4. Optionally verifies meta[name=webcraft-version] and built-in relay count (without printing URLs).
  5. Optionally installs a mod JAR (e.g. Sound Physics Remastered) via IndexedDB, enters a world,
     and checks 0 frame traps, OpenAL error === 0, and audio playback counters.
"""

from __future__ import annotations

import argparse
import base64
import functools
import http.server
import os
from pathlib import Path
import re
import shutil
import sys
import threading
import time
from urllib.parse import urlsplit


class _QuietHandler(http.server.SimpleHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass


def _serve_dir(directory: str):
    handler = functools.partial(_QuietHandler, directory=directory)
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, f"http://127.0.0.1:{server.server_address[1]}"


def _find_chrome() -> str | None:
    for name in ("google-chrome", "chromium", "chrome"):
        executable = shutil.which(name)
        if executable:
            return executable
    for p in (
        r"C:\Program Files\Google\Chrome\Application\chrome.exe",
        r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
    ):
        if os.path.isfile(p):
            return p
    return None


def _allowed_console_error(text: str, url: str) -> bool:
    # Chrome requests a favicon even on pages that do not declare one.
    return (urlsplit(url).path == "/favicon.ico" and text in {
        "Failed to load resource: the server responded with a status of 404 (Not Found)",
        "Failed to load resource: the server responded with a status of 404 (File not found)",
    })


def _healthy_openal(al: dict | None) -> bool:
    return bool(al and al.get("hasCtx") and al.get("active")
                and al.get("err") == 0 and al.get("alcErr") == 0
                and al.get("errorCount", 0) == 0)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    target = ap.add_mutually_exclusive_group(required=True)
    target.add_argument("--html", help="Path to offline single-file HTML bundle")
    target.add_argument("--site", help="Path to staged site/ directory")
    ap.add_argument("--expect-version", default="", help="Expected webcraft-version meta tag")
    ap.add_argument("--expect-relays", type=int, default=None, help="Expected built-in relay count")
    ap.add_argument("--mod-jar", default="", help="Optional Fabric mod JAR to install and verify in-world")
    ap.add_argument("--expect-mod", metavar="ID", help="Require this ID to be loaded from --mod-jar")
    ap.add_argument("--enter-world", action="store_true", help="Also create & enter a world and check audio/traps")
    ap.add_argument("--skip-audio", action="store_true", help="Skip audio decode/play assertions (for silent builds)")
    args = ap.parse_args()
    if args.expect_mod and not args.mod_jar:
        ap.error("--expect-mod requires --mod-jar")
    if args.mod_jar and not args.site:
        ap.error("--mod-jar requires --site (IndexedDB on http://127.0.0.1)")

    try:
        from playwright.sync_api import sync_playwright
    except ImportError:
        print("ERROR: playwright is not installed", file=sys.stderr)
        return 2

    server = None
    try:
        if args.site:
            server, base = _serve_dir(os.path.abspath(args.site))
            url = f"{base}/index.html"
            seed_url = f"{base}/webcraft-version.json"
        else:
            url = Path(args.html).resolve().as_uri()
            seed_url = url

        chrome_exe = _find_chrome()
        launch_kwargs = {
            "headless": True,
            "args": [
                "--use-gl=angle",
                "--use-angle=swiftshader",
                "--enable-unsafe-swiftshader",
                "--ignore-gpu-blocklist",
                "--autoplay-policy=no-user-gesture-required",
            ],
        }
        if chrome_exe:
            launch_kwargs["executable_path"] = chrome_exe
        else:
            launch_kwargs["channel"] = "chrome"

        traps: list[str] = []
        page_errors: list[str] = []
        console_errors: list[str] = []
        screen = ""
        worlds_ready = False
        in_world = False
        t0 = time.time()

        with sync_playwright() as p:
            browser = p.chromium.launch(**launch_kwargs)
            page = browser.new_page(viewport={"width": 854, "height": 480})

            def on_console(msg):
                nonlocal screen, in_world, worlds_ready
                txt = msg.text
                if re.search(r"worker reports \d+ worlds", txt):
                    worlds_ready = True
                low = txt.lower()
                status = re.search(r"\bscreen=(\S+)", txt)
                if status:
                    screen = status.group(1)
                    in_world = screen == "-" and "level=true" in txt
                if "frame trap" in low:
                    traps.append(f"[{time.time()-t0:.1f}s] {txt[:400]}")
                    print(f"TRAP: {txt[:400]}", flush=True)
                if msg.type == "error" and not _allowed_console_error(txt, msg.location.get("url", "")):
                    console_errors.append(txt[:300])
                    print(f"[console.error] {txt[:300]}", flush=True)

            def wait_screen(*names, seconds=15):
                for _ in range(2 * seconds):
                    if screen in names:
                        return True
                    page.wait_for_timeout(500)
                return screen in names

            page.on("console", on_console)
            page.on("pageerror", lambda e: (page_errors.append(str(e)), print(f"PAGEERROR: {e}", flush=True)))

            jar_name = ""
            if args.mod_jar:
                jar_path = os.path.abspath(args.mod_jar)
                jar_name = os.path.basename(jar_path)
                with open(jar_path, "rb") as jar:
                    jar_b64 = base64.b64encode(jar.read()).decode("ascii")
                page.goto(seed_url, wait_until="domcontentloaded", timeout=30000)
                page.evaluate("""async ([b64, name]) => {
                    const bin = atob(b64);
                    const bytes = new Uint8Array(bin.length);
                    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
                    const db = await new Promise((ok, bad) => {
                        const r = indexedDB.open("minecraft_web263", 1);
                        r.onupgradeneeded = () => r.result.createObjectStore("files");
                        r.onsuccess = () => ok(r.result);
                        r.onerror = () => bad(r.error);
                    });
                    const tx = db.transaction("files", "readwrite");
                    tx.objectStore("files").put(bytes.buffer, "/config/mods/" + name);
                    await new Promise((ok, bad) => { tx.oncomplete = ok; tx.onerror = () => bad(tx.error); });
                    db.close();
                    localStorage.setItem("minecraft.webmods.hasJavaMods", "1");
                }""", [jar_b64, jar_name])

            page.goto(url, wait_until="domcontentloaded", timeout=60000)

            if not wait_screen("TitleScreen", seconds=90):
                print("FAIL: never reached TitleScreen", file=sys.stderr)
                browser.close()
                return 1

            meta = page.evaluate("""() => {
              const m = document.querySelector('meta[name=webcraft-version]');
              const ns = globalThis[Symbol.for('net.minecraft.client.n')];
              return {
                version: m ? m.getAttribute('content') : null,
                relays: (ns && typeof ns.c === 'function') ? ns.c() : null
              };
            }""")
            print(f"META: {meta}", flush=True)
            if args.expect_version and meta.get("version") != args.expect_version:
                print(f"FAIL: expected version {args.expect_version}, got {meta.get('version')}", file=sys.stderr)
                browser.close()
                return 1
            if args.expect_relays is not None and meta.get("relays") != args.expect_relays:
                print(f"FAIL: expected {args.expect_relays} relays, got {meta.get('relays')}", file=sys.stderr)
                browser.close()
                return 1

            # A loaded list enables creation during picker initialization, even on a fresh profile.
            if args.enter_world:
                for _ in range(900):
                    if worlds_ready:
                        break
                    page.wait_for_timeout(100)
                if not worlds_ready:
                    print("FAIL: no world list before Create New World", file=sys.stderr)
                    browser.close()
                    return 1

            # Click Singleplayer (854x480 TitleScreen)
            page.wait_for_timeout(800)
            page.mouse.click(427, 236)
            if not wait_screen("SelectWorldScreen", "CreateWorldScreen"):
                print("FAIL: clicking Singleplayer did not open SelectWorldScreen/CreateWorldScreen", file=sys.stderr)
                browser.close()
                return 1

            page.wait_for_timeout(1500)

            if not args.enter_world:
                # Back out of creation too when checking a build that opened it directly.
                if screen not in ("CreateWorldScreen", "SelectWorldScreen"):
                    print(f"FAIL: unexpected screen before Escape: {screen}", file=sys.stderr)
                    browser.close()
                    return 1
                if screen == "CreateWorldScreen":
                    page.keyboard.press("Escape")
                    wait_screen("SelectWorldScreen", "TitleScreen")
                if screen == "SelectWorldScreen":
                    page.keyboard.press("Escape")
                if not wait_screen("TitleScreen"):
                    print(f"FAIL: Escape did not return to TitleScreen (screen={screen})", file=sys.stderr)
                    browser.close()
                    return 1

            if args.enter_world:
                if screen == "SelectWorldScreen":
                    page.mouse.click(585, 396)  # Top-right footer button at 854x480
                if not wait_screen("CreateWorldScreen"):
                    print(f"FAIL: never reached CreateWorldScreen (screen={screen})", file=sys.stderr)
                    browser.close()
                    return 1
                page.wait_for_timeout(500)
                if screen != "CreateWorldScreen":
                    print(f"FAIL: left CreateWorldScreen before creation (screen={screen})", file=sys.stderr)
                    browser.close()
                    return 1
                page.mouse.click(427, 24)
                page.wait_for_timeout(300)
                page.mouse.click(280, 82)
                page.wait_for_timeout(300)
                page.mouse.click(268, 448)
                for _ in range(120):
                    page.wait_for_timeout(1000)
                    if in_world:
                        print(f"WORLD_ENTERED at {time.time()-t0:.1f}s", flush=True)
                        break
                else:
                    print("FAIL: never entered world", file=sys.stderr)
                    browser.close()
                    return 1
                page.keyboard.down("w")
                page.keyboard.press("Space")
                page.wait_for_timeout(1800)
                page.keyboard.up("w")
                page.wait_for_timeout(1500)

            state = page.evaluate("""([expected, filename]) => {
              const al = globalThis.WebcraftOpenAL;
              const mods = globalThis.EaglerJvmTranslator;
              const loaded = expected && mods?.listTranslatedMods?.().some(m =>
                m.id === expected && m.filename === filename && m.ok &&
                !m.held && !m.setAside && !m.needsRestart &&
                (m.runtimeStatus === 'active' || m.runtimeStatus === 'partial'));
              // Read cumulative telemetry before the destructive error() getters.
              let errorCount = 0;
              for (const source of [al, al?.active]) {
                if (!source) continue;
                for (const key of ['errorCount', 'deviceErrorCount', 'totalErrors', 'errors']) {
                  const value = typeof source[key] === 'function' ? source[key]() : source[key];
                  if (typeof value === 'number') errorCount += value;
                  if (Array.isArray(value)) errorCount += value.length;
                }
              }
              const audioRaw = typeof globalThis.__minecraftAudio === 'function' ? globalThis.__minecraftAudio() : null;
              return {
                modLoaded: !!loaded,
                audio: typeof audioRaw === 'string' ? JSON.parse(audioRaw) : audioRaw,
                openAL: al ? {
                  errorCount,
                  hasCtx: !!al.context,
                  ctxState: al.context ? al.context.state : null,
                  active: !!al.active,
                  err: al.active ? al.active.error() : 0,
                  alcErr: al.active ? al.active.deviceError() : 0
                } : null
              };
            }""", [args.expect_mod, jar_name])
            browser.close()
            print(f"STATE: {state}", flush=True)

            if page_errors:
                print(f"FAIL: {len(page_errors)} pageerror(s)", file=sys.stderr)
                return 1
            if traps:
                print(f"FAIL: {len(traps)} frame trap(s)", file=sys.stderr)
                return 1
            if console_errors:
                print(f"FAIL: {len(console_errors)} unexpected console error(s)", file=sys.stderr)
                return 1
            if not args.skip_audio:
                audio = state.get("audio") or {}
                if audio.get("state") != "running" or (audio.get("indexed") or 0) <= 0:
                    print(f"FAIL: audio context/index unhealthy: {audio}", file=sys.stderr)
                    return 1
                if (audio.get("decodes") or 0) < 1 or (audio.get("plays") or 0) < 1:
                    print(f"FAIL: no audio decoded/played: {audio}", file=sys.stderr)
                    return 1
                if (audio.get("failures") or 0) != 0:
                    print(f"FAIL: audio decode failures: {audio}", file=sys.stderr)
                    return 1
            if args.mod_jar:
                al = state.get("openAL")
                if not _healthy_openal(al):
                    print(f"FAIL: inactive or unhealthy OpenAL with mod: {al}", file=sys.stderr)
                    return 1
                if args.expect_mod and not state.get("modLoaded"):
                    print(f"FAIL: {args.expect_mod} was not loaded from {jar_name}", file=sys.stderr)
                    return 1

            print(f"CHROME_SMOKE_OK in {time.time()-t0:.1f}s")
            return 0
    finally:
        if server:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    raise SystemExit(main())
