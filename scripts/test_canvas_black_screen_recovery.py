"""Regression tests for permanent black-canvas recovery (WebGPU, WebGL2, and frame traps)."""

from pathlib import Path
import subprocess
import sys
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))

import webgpu_selfcheck

TARGET = ROOT / "target_teavm_263/src/main/java"
GPU = TARGET / "com/mojang/blaze3d/webgpu"
WEB_MAIN = TARGET / "net/minecraft/client/web/WebMain.java"
FRONTEND_RECOVERY = TARGET / "com/mojang/renderpearl/frontend/Web263FrontendRecovery.java"
GL_API = ROOT / "game263-teavm/src/main/java/com/mojang/renderpearl/backend/opengl/GlApi.java"


def run_node(js: str) -> None:
    result = subprocess.run(
        ["node", "-"],
        input="const assert = require('node:assert/strict');\n" + js,
        capture_output=True,
        encoding="utf-8",
        timeout=20,
    )
    if result.returncode:
        raise AssertionError(result.stderr or result.stdout)


def section(source: str, start: str, end: str) -> str:
    pos = source.index(start)
    return source[pos : source.index(end, pos)]


class BlackScreenRecoveryTests(unittest.TestCase):
    def test_webgpu_midgame_sustained_error_fallback_and_pass_isolation(self):
        backend = (GPU / "WebGpuBackend.java").read_text(encoding="utf-8")
        encoder = (GPU / "WebGpuCommandEncoder.java").read_text(encoding="utf-8")
        natives = (GPU / "WebGpuNatives.java").read_text(encoding="utf-8")

        self.assertIn("public static final int SUSTAINED_ERROR_STREAK = 15;", backend)
        healthy = section(backend, "public static boolean startupHealthy(", "public static void reloadWithWebGl(")
        self.assertIn("WebGpuNatives.errorStreak()", healthy)
        self.assertIn("streak >= SUSTAINED_ERROR_STREAK", healthy)
        self.assertIn("reloadWithWebGl(", healthy)
        self.assertIn("public static void recoverAfterFrameFailure()", backend)

        submit_pass = section(encoder, "public void submitRenderPass()", "public void clearColorTexture(")
        self.assertIn("WebGpuNatives.shouldIsolatePasses()", submit_pass)
        self.assertIn("WebGpuNatives.flushEncoder();", submit_pass)
        self.assertIn("void abortFrameForRecovery()", encoder)

        blit_java = section(natives, "static boolean blit(", "private static native boolean blitNative(")
        self.assertIn("WebGpuDevice.current.flushBeforeBlit();", blit_java)

    def test_frame_trap_recovery_and_surface_release_wiring(self):
        web_main = WEB_MAIN.read_text(encoding="utf-8")
        recovery_cls = FRONTEND_RECOVERY.read_text(encoding="utf-8")

        self.assertIn("wrapFrameCallback(PUMP, WebMain::recoverAfterFrameFailure)", web_main)
        rec_body = section(web_main, "private static void recoverAfterFrameFailure()", "private static void reportStatus()")
        self.assertIn("WebGpuBackend.recoverAfterFrameFailure();", rec_body)
        self.assertIn("GlStateManager._colorMask(15);", rec_body)
        self.assertIn("GlApi.invalidateDrawStateShadow();", rec_body)
        self.assertIn("Web263FrontendRecovery.closeOpenRenderPass(encoder);", rec_body)
        self.assertIn("surface.isAcquired()", rec_body)
        self.assertIn("surface.blitFromTexture(encoder, colorTex);", rec_body)
        self.assertIn("surface.present();", rec_body)
        self.assertIn("encoder.submit();", rec_body)

        self.assertIn("package com.mojang.renderpearl.frontend;", recovery_cls)
        self.assertIn("fce.isInRenderPass()", recovery_cls)
        self.assertIn("fce.submitRenderPass()", recovery_cls)

        bodies = {tuple(params): js for _, params, js in webgpu_selfcheck.extract_jsbodies(WEB_MAIN)}
        wrap_js = bodies[("fn", "onTrap")]
        webgpu_selfcheck.check_es5_and_html_safety("WebMain.wrapFrameCallback", wrap_js)
        run_node(WRAP_FRAME_FIXTURE.replace("/* wrap */", wrap_js))

    def test_webgl_context_loss_visible_tab_fallback(self):
        bodies = {tuple(params): js for _, params, js in webgpu_selfcheck.extract_jsbodies(WEB_MAIN)}
        loss_js = bodies[("canvas", "lost", "restored")]
        webgpu_selfcheck.check_es5_and_html_safety("WebMain.installGlContextLossGuard", loss_js)
        run_node(GL_LOSS_FIXTURE.replace("/* loss */", loss_js))

    def test_gl_present_forces_and_restores_color_mask(self):
        bodies = {tuple(params): js for _, params, js in webgpu_selfcheck.extract_jsbodies(GL_API)}
        present_params = (
            "gl", "tex", "copyW", "copyH", "destY", "needClear",
            "prevProg", "prevVao", "prevTex0", "prevActiveUnit", "prevSampler0",
            "prevBlend", "prevCull", "prevDepth", "prevScissor", "prevColorMask",
        )
        present_js = bodies[present_params]
        webgpu_selfcheck.check_es5_and_html_safety("GlApi.jsPresentColorTexture", present_js)
        run_node(GL_PRESENT_FIXTURE.replace("/* present */", present_js))


WRAP_FRAME_FIXTURE = r"""
let rafCalls = 0;
const window = { requestAnimationFrame(cb) { rafCalls++; } };
const origError = console.error;
console.error = () => {};
function wrap(fn, onTrap) { /* wrap */ }
let trapped = 0, recovered = 0;
const run = wrap(
    () => { trapped++; if (trapped === 1) { throw new Error('wasm trap'); } },
    () => { recovered++; }
);
run();
assert.equal(trapped, 1);
assert.equal(recovered, 1, 'JS/WASM trap must run recovery before rescheduling rAF');
assert.equal(rafCalls, 1);
run();
assert.equal(trapped, 2);
assert.equal(recovered, 1, 'clean frame must not invoke trap recovery');
console.error = origError;
"""


GL_LOSS_FIXTURE = r"""
const origWarn = console.warn;
console.warn = () => {};
function makeEnv(hiddenInitially) {
    let nextId = 1;
    const timers = new Map();
    const docListeners = {};
    const canvasListeners = {};
    const window = {
        setTimeout(fn, ms) { const id = nextId++; timers.set(id, {fn, ms}); return id; },
        clearTimeout(id) { timers.delete(id); },
    };
    const document = {
        hidden: hiddenInitially,
        addEventListener(ev, fn) { docListeners[ev] = fn; },
    };
    const canvas = {
        addEventListener(ev, fn) { canvasListeners[ev] = fn; },
    };
    let lostCalls = 0, restoredCalls = 0;
    function install(canvas, lost, restored) { /* loss */ }
    install(canvas, () => { lostCalls++; }, () => { restoredCalls++; });
    return {
        window, document, canvas, timers, docListeners, canvasListeners,
        get lostCalls() { return lostCalls; },
        get restoredCalls() { return restoredCalls; },
    };
}

// 1. Visible tab context loss without webglcontextrestored triggers fallback recovery once.
{
    const env = makeEnv(false);
    let prevented = false;
    env.canvasListeners.webglcontextlost({ preventDefault() { prevented = true; } });
    assert.equal(prevented, true);
    assert.equal(env.lostCalls, 1);
    assert.equal(env.timers.size, 1);
    const [entry] = [...env.timers.values()];
    assert.equal(entry.ms, 5000);
    entry.fn();
    assert.equal(env.restoredCalls, 1);
    // Subsequent webglcontextrestored must not fire recovery twice.
    env.canvasListeners.webglcontextrestored();
    assert.equal(env.restoredCalls, 1);
}

// 2. Normal webglcontextrestored cancels fallback timer and recovers once.
{
    const env = makeEnv(false);
    env.canvasListeners.webglcontextlost({ preventDefault() {} });
    assert.equal(env.timers.size, 1);
    env.canvasListeners.webglcontextrestored();
    assert.equal(env.timers.size, 0);
    assert.equal(env.restoredCalls, 1);
}

// 3. Hidden tab waits until visibilitychange before arming fallback timer.
{
    const env = makeEnv(true);
    env.canvasListeners.webglcontextlost({ preventDefault() {} });
    assert.equal(env.timers.size, 0);
    env.document.hidden = false;
    env.docListeners.visibilitychange();
    assert.equal(env.timers.size, 1);
    const [entry] = [...env.timers.values()];
    assert.equal(entry.ms, 3000);
    entry.fn();
    assert.equal(env.restoredCalls, 1);
}
console.warn = origWarn;
"""


GL_PRESENT_FIXTURE = r"""
function present(
    gl, tex, copyW, copyH, destY, needClear,
    prevProg, prevVao, prevTex0, prevActiveUnit, prevSampler0,
    prevBlend, prevCull, prevDepth, prevScissor, prevColorMask
) { /* present */ }

const ops = [];
let curColorMask = [false, false, false, false];
const gl = {
    createShader() { return {}; },
    shaderSource() {},
    compileShader() {},
    createProgram() { return {}; },
    attachShader() {},
    linkProgram() {},
    getProgramParameter() { return true; },
    deleteShader() {},
    useProgram() {},
    uniform1i() {},
    uniform2i() {},
    getUniformLocation() { return {}; },
    createVertexArray() { return {}; },
    bindFramebuffer() {},
    disable() {},
    enable() {},
    colorMask(r, g, b, a) { curColorMask = [r, g, b, a]; ops.push(['colorMask', r, g, b, a]); },
    clearColor() {},
    clear() { ops.push(['clear', [...curColorMask]]); },
    viewport() {},
    bindVertexArray() {},
    activeTexture() {},
    bindSampler() {},
    bindTexture() {},
    drawArrays() { ops.push(['draw', [...curColorMask]]); },
};

// When prevColorMask === 0 (all channels masked off), present must force all true before clear/draw, then restore.
assert.equal(present(gl, {}, 800, 600, 0, true, null, null, null, 0, null, false, false, false, false, 0), true);
assert.deepEqual(ops.find(o => o[0] === 'clear')[1], [true, true, true, true]);
assert.deepEqual(ops.find(o => o[0] === 'draw')[1], [true, true, true, true]);
assert.deepEqual(curColorMask, [false, false, false, false]);

// When prevColorMask === -1 (unknown), present forces all true and leaves all true.
ops.length = 0;
assert.equal(present(gl, {}, 800, 600, 0, false, null, null, null, 0, null, false, false, false, false, -1), true);
assert.deepEqual(ops.find(o => o[0] === 'draw')[1], [true, true, true, true]);
assert.deepEqual(curColorMask, [true, true, true, true]);
"""


if __name__ == "__main__":
    unittest.main()
