"""Run the SDL resize path, hosted/offline canvas listeners and WebGPU presentation guard."""

from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))

import make_offline
import webgpu_selfcheck

TARGET = ROOT / "target_teavm_263"
SDL = TARGET / "vendor/lwjgl/org/lwjgl/sdl"
GPU = webgpu_selfcheck.WEBGPU_DIR
BROWSER = (SDL / "SDLBrowser.java").read_text(encoding="utf-8")
EVENTS = (SDL / "SDLEvents.java").read_text(encoding="utf-8")
QUEUE = (SDL / "SDLEventQueue.java").read_text(encoding="utf-8")


def section(source, start, end):
    pos = source.index(start)
    return source[pos:source.index(end, pos)]


def run_node(js):
    result = subprocess.run(["node", "-"], input="const assert = require('node:assert/strict');\n" + js,
                            capture_output=True, encoding="utf-8", timeout=20)
    if result.returncode:
        raise AssertionError(result.stderr)


class CanvasResizeTests(unittest.TestCase):
    def test_sdl_wiring(self):
        self.assertIn("static boolean pushWindow(", QUEUE)
        self.assertIn("SDLBrowser.reconcileGeometry();", section(EVENTS, "void SDL_PumpEvents()", "\n\t}"))
        self.assertIn("checkResize();", section(BROWSER, "canvas = fresh;", "return fresh;"))
        self.assertIn("observeResize(target, SDLBrowser::checkResize)", BROWSER)
        resize = section(BROWSER, "void checkResize()", "HTMLCanvasElement replaceCanvas()")
        self.assertLess(resize.index("width <= 0 || height <= 0"), resize.index("syncCanvasBackingStore("))
        self.assertNotIn("recordGeometry();", resize[resize.index("SDLEventQueue.pushWindow"):])

    @unittest.skipUnless(shutil.which("java"), "JDK required to exercise the SDL queue")
    def test_full_queue_and_partial_retries(self):
        # Run the real queue, pump and geometry methods without a TeaVM build.
        queue = section(QUEUE, "final class SDLEventQueue", "static void pushDisplay(")
        events = section(EVENTS, "final class SDLEvents", "public static boolean SDL_WaitEvent(")
        geometry = section(BROWSER, "private static int reportedWidth", "static int screenWidth()")
        geometry += section(BROWSER, "private static void recordGeometry()", "public static HTMLCanvasElement replaceCanvas()")
        code = SDL_FIXTURE.replace("/* queue */", queue).replace("/* events */", events)
        code = code.replace("/* geometry */", geometry)
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "SDLBrowser.java"
            path.write_text(code, encoding="utf-8")
            result = subprocess.run(["java", "-ea", str(path)], capture_output=True, text=True, timeout=30)
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_hosted_offline_parity_and_notifications(self):
        index = (TARGET / "wasm-gc/index.html").read_text(encoding="utf-8")
        with patch.object(make_offline, "SRC", str(TARGET / "wasm-gc")):
            make_offline._check_index_html()
        # Stage minification strips spaces around comparisons and listener arguments.
        with patch.object(make_offline, "text", return_value=re.sub(r"\s+", "", index)):
            make_offline._check_index_html()

        def canvas_script(source):
            block = re.search(r"^(\t+)var coarseMql = .*?^\1fitCanvas\(\);", source, re.M | re.S)
            self.assertIsNotNone(block)
            return textwrap.dedent(block.group())

        hosted = canvas_script(index)
        self.assertEqual(hosted, canvas_script(make_offline.BOOT_MAIN))
        bodies = {tuple(params): js for _, params, js in webgpu_selfcheck.extract_jsbodies(SDL / "SDLBrowser.java")}
        observe = bodies["canvas", "callback"]
        sync = bodies["canvas", "highDensity"]
        for js in (observe, sync):
            webgpu_selfcheck.check_es5_and_html_safety("SDLBrowser", js)
        run_node(CANVAS_FIXTURE.replace("/* observe */", observe).replace("/* sync */", sync)
                 .replace("/* script */", hosted))

    def test_surface_configuration(self):
        surface = (GPU / "WebGpuSurface.java").read_text(encoding="utf-8")
        configure = section(surface, "void configure(", "\n\t}")
        suboptimal = section(surface, "boolean isSuboptimal()", "\n\t}")
        for dim in ("Width", "Height"):
            self.assertIn(f"configured{dim} = config.{dim.lower()}()", configure)
            self.assertIn(f"configured{dim} > 0", suboptimal)
            self.assertIn(f"SDLBrowser.pixel{dim}() != configured{dim}", suboptimal)
            self.assertIn(f"public static int pixel{dim}()", BROWSER)

    def test_webgpu_blit(self):
        helper = webgpu_selfcheck.extract_helper_js((GPU / "WebGpuNatives.java").read_text(encoding="utf-8"))
        run_node("var window = {}, location = {search: ''};\n" + helper + "\n" + BLIT_FIXTURE)


SDL_FIXTURE = r"""
import java.nio.ByteBuffer;

class SDLBrowser {
    static class SDLTimer { static long SDL_GetTicksNS() { return 0; } }
    static class SDLLog {
        static int SDL_LOG_CATEGORY_INPUT, SDL_LOG_PRIORITY_WARN;
        static void log(int cat, int priority, String text) {}
    }
    static class SDL_Event { long address() { return 0; } }
    static /* queue */
        static boolean poll(long address) { throw new AssertionError(); }
    }
    static /* events */
    }

    static class Canvas {
        int w = 800, h = 600, pw = 800, ph = 600, scale = 1;
        int getClientWidth() { return w; }
        int getClientHeight() { return h; }
        int getWidth() { return pw; }
        int getHeight() { return ph; }
    }
    static Canvas canvas = new Canvas();
    static final int DEFAULT_WIDTH = 854, DEFAULT_HEIGHT = 480;
    static boolean active = true, highPixelDensity = true;
    static float mouseX, mouseY;
    static int warnings;
    static int canvasWindowId() { return 1; }
    static float clamp(float v, int extent) { return v; }
    static void warnAspectRepair(int w, int h, int ow, int oh, int nw, int nh) { warnings++; }
    static void syncCanvasBackingStore(Canvas c, boolean high) {
        assert c.w > 0 && c.h > 0;
        c.pw = c.w * c.scale;
        c.ph = c.h * c.scale;
    }
    /* geometry */

    public static void main(String[] args) {
        recordGeometry();
        int limit = SDLEventQueue.MAX_EVENTS;
        for (int i = 0; i < limit; i++) {
            assert SDLEventQueue.pushWindow(1, 1, 0, 0);
        }
        assert !SDLEventQueue.pushWindow(1, 1, 0, 0);
        canvas.w = 1000; canvas.h = 750; canvas.scale = 2;
        checkResize();
        assert resizeDirty && reportedWidth == 800 && reportedHeight == 600;
        assert reportedPixelWidth == 800 && reportedPixelHeight == 600 && reportedDensity == 1;
        assert warnings == 0;

        // Make room for exactly one event at a time, then drain the queue.
        SDLEventQueue.count--;
        SDLEvents.SDL_PumpEvents();
        assert SDLEventQueue.type[limit - 1] == SDLEvents.SDL_EVENT_WINDOW_RESIZED;
        assert resizeDirty && reportedWidth == 1000 && reportedHeight == 750;
        assert reportedPixelWidth == 800 && reportedPixelHeight == 600 && reportedDensity == 1;
        SDLEventQueue.count--;
        SDLEvents.SDL_PumpEvents();
        assert SDLEventQueue.type[limit - 1] == SDLEvents.SDL_EVENT_WINDOW_PIXEL_SIZE_CHANGED;
        assert resizeDirty && reportedPixelWidth == 2000 && reportedPixelHeight == 1500 && reportedDensity == 1;
        SDLEventQueue.count = 0;
        assert SDLEvents.SDL_PollEvent(null);
        assert SDLEventQueue.size() == 1 && SDLEventQueue.type[0] == SDLEvents.SDL_EVENT_WINDOW_DISPLAY_SCALE_CHANGED;
        assert !resizeDirty && reportedDensity == 2;

        canvas.w = 0;
        checkResize();
        canvas.w = 900; canvas.h = 0;
        checkResize();
        assert canvas.pw == 2000 && canvas.ph == 1500 && reportedWidth == 1000 && reportedHeight == 750;
        assert SDLEventQueue.size() == 1;
        canvas.h = 675;
        SDLEvents.SDL_PumpEvents();
        assert reportedWidth == 900 && reportedHeight == 675 && warnings == 0;

        // No observer callback: CSS drift, rounding, then two real backing-store repairs.
        canvas.w = 1200; canvas.h = 900;
        for (int i = 0; i < 30; i++) SDLEvents.SDL_PumpEvents();
        assert reportedPixelWidth == 2400 && reportedPixelHeight == 1800;
        canvas.pw--;
        SDLEvents.SDL_PumpEvents();
        assert warnings == 0 && canvas.pw == 2400;
        for (int i = 0; i < 2; i++) {
            canvas.ph = 1200;
            SDLEvents.SDL_PumpEvents();
            assert canvas.ph == 1800 && warnings == 1;
        }
    }
}
"""


CANVAS_FIXTURE = r"""
const c = {clientWidth: 640, clientHeight: 360, width: 800, height: 600, style: {}};
const events = {}, viewport = {};
const window = {devicePixelRatio: 2, addEventListener(k, f) { events[k] = f; },
    visualViewport: {addEventListener(k, f) { viewport[k] = f; }}};
const document = {getElementById: () => c, addEventListener: window.addEventListener};
const forcedScale = NaN, isWeakGpu = () => false;
let calls = 0;
function observe(canvas, callback) { /* observe */ }
function sync(canvas, highDensity) { /* sync */ }
observe(c, () => { calls++; assert.equal(c.width, c.clientWidth * 2); assert.equal(c.height, c.clientHeight * 2); });
/* script */
assert.equal(calls, 1);
for (const fn of [events.resize, events.orientationchange, events.fullscreenchange,
                  viewport.resize, events["minecraft-web:shaderpack"], events.storage]) {
    const before = calls;
    c.clientWidth++;
    fn();
    fn();
    assert.equal(calls, before + 2);
}
const saved = [c.width, c.height];
for (const [w,h] of [[0, 400], [800, 0], [0, 0]]) {
    c.clientWidth = w; c.clientHeight = h;
    viewport.resize();
    sync(c, true);
    assert.deepEqual([c.width, c.height], saved);
}
"""


BLIT_FIXTURE = r"""
const canvas = {width: 1312, height: 709, clientWidth: 656, clientHeight: 355};
const warnings = [];
console.warn = message => warnings.push(message);
let calls = 0, viewport, draws = 0, overrides = 0;
window.__minecraftSdlCheckResize = () => calls++;
function texture(width, height) {
    return {width, height, createView() { return {width, height}; }};
}
G.ctx = {canvas, getCurrentTexture() { return texture(canvas.width, canvas.height); }};
G.dev = {
    createShaderModule() {}, createBindGroupLayout() {}, createRenderPipeline() {},
    createPipelineLayout() {}, createSampler() {}, createBindGroup() {},
    createCommandEncoder() { return {beginRenderPass(desc) {
        const att = desc.colorAttachments[0];
        assert.equal(att.loadOp, 'clear');
        assert.deepEqual(att.clearValue, {r:0, g:0, b:0, a:1});
        // Each WebGPU render pass starts with its full attachment as the viewport.
        viewport = [0, 0, att.view.width, att.view.height, 0, 1];
        return {setViewport(...v) { overrides++; viewport = v; }, setPipeline() {}, setBindGroup() {},
                draw() { draws++; }, end() {}};
    }}; }
};
function blit(w, h) {
    const before = draws;
    assert.equal(G.blit(G.view(texture(w, h), 0, 1, '2d')), true);
    assert.equal(draws, before + 1);
}
const full = [0, 0, 1312, 709, 0, 1];
for (const [w,h] of [[1312,709], [1206,652], [1312,711]]) {
    blit(w, h);
    assert.deepEqual(viewport, full);
}
assert.equal(calls, 0);
assert.equal(overrides, 0);
assert.equal(warnings.length, 0);
for (const [w,h] of [[960,720], [1920,720]]) {
    blit(w, h);
    const [x,y,vw,vh,near,far] = viewport;
    assert.ok(Math.abs(vw / vh - w / h) < 0.01);
    assert.ok(x >= 0 && y >= 0 && (x > 0 || y > 0) && (x === 0 || y === 0));
    assert.equal(2*x + vw, canvas.width);
    assert.equal(2*y + vh, canvas.height);
    assert.deepEqual([near,far], [0,1]);
}
assert.equal(calls, 2);
assert.equal(warnings.length, 1);
assert.match(warnings[0], /\[webgpu\] aspect mismatch.*960x720.*1312x709.*656x355.*1312x709/);
blit(1312, 709);
assert.deepEqual(viewport, full);
assert.equal(calls, 2);
assert.equal(overrides, 2);
window.__minecraftSdlCheckResize = () => { canvas.width = 960; canvas.height = 720; };
blit(960, 720);
assert.deepEqual(viewport, [0, 0, 960, 720, 0, 1]);
"""


if __name__ == "__main__":
    unittest.main()
