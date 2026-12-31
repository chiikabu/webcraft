"""World selection, integrated-server startup and servers.dat regression tests."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

from scripts.buildlib import paths
from scripts.buildlib.tools import default_minecraft_dir
from scripts.java_es5_audit import extract_jsbody_blocks


ROOT = Path(__file__).resolve().parents[1]
PORT = ROOT / "port263/java/net/minecraft"
CLIENT = ROOT / "target_teavm_263/src/main/java/net/minecraft/client"
WEB = CLIENT / "web"
MULTI = CLIENT / "gui/screens/multiplayer"
WORLDS = PORT / "client/gui/screens/worldselection"


def read(path):
    return path.read_text(encoding="utf-8")


def between(text, start, end):
    pos = text.index(start)
    return text[pos:text.index(end, pos + len(start))]


def run(command, *, cwd=ROOT, stdin=None):
    result = subprocess.run(command, cwd=cwd, text=True, input=stdin, encoding="utf-8",
                            errors="replace", stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=90)
    if result.returncode:
        raise AssertionError(f"{command[0]} returned {result.returncode}\n{result.stdout}")
    return result.stdout


class SourceTests(unittest.TestCase):
    def test_patch_outputs(self):
        # Also runs on CI without generated Mojang sources.
        manifest = json.loads(read(ROOT / "patches/manifest.json"))
        expected = {
            "WorldSelectionList": "No worlds yet. Create or import a world.",
            "CreateWorldScreen": "handleOpenFailure",
            "ServerList": "loadChecked",
            "LevelLoadTracker": "ServerTimedOut",
            "MappedRegistry": "allTagsBound",
            "Connection": "Local connection exception",
            "ClientHandshakePacketListenerImpl": "Remote login disconnect",
            "JoinMultiplayerScreen": "activeGeneration",
            "ServerSelectionList": "saveSingleServer",
        }
        for name, marker in expected.items():
            family, = (v for k, v in manifest["classes"].items() if k.endswith("/" + name))
            twin = name in ("JoinMultiplayerScreen", "ServerSelectionList")
            output, = (o for o in family["outputs"] if o["edits"].startswith("twins/") == twin)
            patch = read(ROOT / "patches" / output["edits"])
            self.assertIn(marker, patch, name)
            if name == "CreateWorldScreen":
                for guard in ("guardWorldLoad", "worldLoadExecutor", "result.completeExceptionally"):
                    self.assertIn(guard, patch)

    def test_worker_boot_crash_and_save_handoff(self):
        main = read(WEB / "WebMain.java")
        start = between(main, "void ensureWorkerStarted()", "public static void main")
        self.assertIn('markStartupFailed("Web Workers are unavailable in this browser")', start)
        self.assertIn("markStartupFailed", start.split("catch (Throwable t)")[1])
        net = read(WEB / "WebWorkerNet.java")
        self.assertIn("failed = true", between(net, "void markStartupFailed", "public static void startPage"))
        crash = between(net, "void onWorkerError()", "void disableWorker()")
        self.assertLess(crash.index("hasPendingOpen()"), crash.index("WebWorkerLifecycle.active()"))
        self.assertIn("disableWorker();", crash[:crash.index("onWorkerCrashed")])
        life = read(WEB / "WebWorkerLifecycle.java")
        self.assertIn("pending != null && !open && !stopping", life)
        self.assertIn("onFatal(", between(life, "void onWorkerCrashed", "public static void requestOpen"))
        fatal = between(life, "void onFatal(", "void onProgress(")
        for statement in ("pendingAfterStop = null", "pending = null", "loadTracker = null", "new AlertScreen"):
            self.assertIn(statement, fatal)
        opening = between(life, "public static void requestOpen(", "public static void updateDistances")
        self.assertLess(opening.index("WebWorkerNet.hasFailed()"), opening.index("queuedOpen = spec"))
        self.assertIn("showWorkerUnavailable(WebWorkerNet.failureReason())", opening)
        queue = between(opening, "if (stopping || stopFailure != null)", "if (WebWorkerNet.hasFailed())")
        self.assertLess(queue.index("collectUserDataPacks(spec)"), queue.index("pendingAfterStop = spec"))
        self.assertLess(queue.index("pendingAfterStop = spec"), queue.index("requestStop()"))
        self.assertIn("Finishing saving previous world...", queue)
        stopped = between(life, "void onStopped(", "void onFatal(")
        self.assertLess(stopped.index("pendingAfterStop = null"), stopped.index("requestOpen(next)"))
        self.assertLess(stopped.index("isReloading()"), stopped.index("requestOpen(next)"))

    def test_worker_boot_diagnostics_sources(self):
        boot = read(WEB / "WebWorkerBoot.java")
        for token in ("private static final byte STAGE = 6;", "public static byte[] stage(",
                      "public static byte[] timeout(final String lastStage)",
                      "public static String timeoutDetail(", "public static String sanitizeDetail("):
            self.assertIn(token, boot)
        transport = read(WEB / "WebWorkerTransport.java")
        for token in ("self.onmessageerror", "worker.onmessageerror", "consumeStartError",
                      "Worker constructor failed", "DataCloneError", "WebAssembly compilation failed",
                      "WebAssembly instantiation failed", "Worker message deserialization failed"):
            self.assertIn(token, transport)
        srv_main = read(WEB / "WebServerMain.java")
        for stage in ("bootstrapping registries", "initializing storage", "starting server channels"):
            self.assertIn(stage, srv_main)
        saves = read(WEB / "WebSaves.java")
        self.assertIn('WebWorkerNet.announceWorkerFailed("initializing storage", e)', saves)
        life = read(WEB / "WebWorkerLifecycle.java")
        self.assertIn("static String formatWorkerUnavailableMessage(", life)

    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires javac/java")
    def test_worker_boot_stage_timeout_and_sanitization_jvm(self):
        harness = r"""
package net.minecraft.client.web;

public final class WorkerBootDiagnosticsCheck {
    static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
    public static void main(String[] args) {
        var boot = new WebWorkerBoot();
        long ms = 1_000_000L;
        boot.begin(0L);
        check(boot.lastStage().isEmpty(), "initial stage must be empty");

        // Stage updates never extend the boot deadline.
        check(boot.receive(WebWorkerBoot.stage("loading worker runtime"), 50_000L * ms, 50_000L) == WebWorkerBoot.IGNORE, "stage must return IGNORE");
        check("loading worker runtime".equals(boot.lastStage()), "stage not recorded");
        check(boot.remainingMillis(50_000L * ms) == 130_000, "stage must not extend deadline");

        check(boot.receive(WebWorkerBoot.stage("instantiating WebAssembly"), 100_000L * ms, 100_000L) == WebWorkerBoot.IGNORE, "second stage must return IGNORE");
        check("instantiating WebAssembly".equals(boot.lastStage()), "latest stage not updated");
        check(boot.remainingMillis(180_000L * ms) == 0, "deadline should still expire at 180s");

        byte[] timedOut = WebWorkerBoot.timeout(boot.lastStage());
        check(WebWorkerBoot.isTimeout(timedOut), "expected timeout op");
        check(boot.receive(timedOut, 180_000L * ms, 180_000L) == WebWorkerBoot.ACCEPT_FAILED, "timeout must fail boot");
        check("Worker READY timeout (last stage: instantiating WebAssembly).".equals(WebWorkerBoot.failureDetail(timedOut)),
            "unexpected timeout detail: " + WebWorkerBoot.failureDetail(timedOut));

        byte[] bareTimeout = WebWorkerBoot.timeout();
        check("Worker READY timeout (no startup stage reported).".equals(WebWorkerBoot.failureDetail(bareTimeout)),
            "unexpected bare timeout detail: " + WebWorkerBoot.failureDetail(bareTimeout));

        // Secret/URL/control sanitization.
        String scrubbed = WebWorkerBoot.sanitizeDetail(
            "Worker script error:\nFailed https://host.test/app/rt.js?token=secret123#frag\tBearer eyJhbGci.sig access_token=xyz999 (blob:https://host.test/uuid-1) file:///Users/alice/mc.html");
        check(!scrubbed.contains("secret123"), "query token leaked: " + scrubbed);
        check(!scrubbed.contains("eyJhbGci"), "bearer token leaked: " + scrubbed);
        check(!scrubbed.contains("xyz999"), "access_token leaked: " + scrubbed);
        check(!scrubbed.contains("uuid-1"), "blob uuid leaked: " + scrubbed);
        check(!scrubbed.contains("Users/alice"), "local path leaked: " + scrubbed);
        check(scrubbed.contains("https://host.test/app/rt.js"), "base url stripped too much: " + scrubbed);
        check(scrubbed.contains("Bearer [redacted]"), "bearer not redacted: " + scrubbed);
        check(scrubbed.contains("access_token=[redacted]"), "access_token not redacted: " + scrubbed);
        check(scrubbed.contains("(blob:worker)"), "blob not normalized: " + scrubbed);
        check(scrubbed.contains("mc.html"), "file basename missing: " + scrubbed);

        String longInput = "X".repeat(400);
        String capped = WebWorkerBoot.sanitizeDetail(longInput);
        check(capped.length() == 240 && capped.endsWith("..."), "long detail not capped: " + capped.length());
        System.out.println("PASS WorkerBootDiagnosticsCheck");
    }
}
"""
        with tempfile.TemporaryDirectory() as directory:
            out_dir = Path(directory) / "classes"
            out_dir.mkdir()
            probe = Path(directory) / "WorkerBootDiagnosticsCheck.java"
            probe.write_text(harness, encoding="utf-8")
            run(["javac", "-d", str(out_dir),
                 str(WEB / "WebWorkerBoot.java"),
                 str(ROOT / "scripts/mod_engine/probe/WorkerBootCheck.java"),
                 str(probe)])
            run(["java", "-cp", str(out_dir), "net.minecraft.client.web.WorkerBootCheck"])
            run(["java", "-cp", str(out_dir), "net.minecraft.client.web.WorkerBootDiagnosticsCheck"])

    def test_structure_timeout_and_list_watchdog(self):
        server = read(WEB / "WebWorkerServer.java")
        self.assertIn("OPEN_STRUCTURES_TIMEOUT_MS = 15000", server)

    def test_existing_worlds_reenable_conventional_tags_pack(self):
        server = read(WEB / "WebWorkerServer.java")
        self.assertIn('packId.equals("file/" + net.minecraft.client.web.mods.WebModConventionalTags.PACK_FILE_NAME)', server)
        self.assertIn("scheduleStructureTimeout(", between(server, "case WebLifecycleMsg.OPEN:", "case WebLifecycleMsg.STOP:"))
        wait = between(server, "void finishStructureWait", "void handleOpenSpec")
        self.assertLess(wait.index("generation != openGeneration"), wait.index("awaitingOpenStructures = null"))
        self.assertIn("spec == null", wait)
        self.assertIn("WebLifecycleMsg.encodeFatal", wait)
        self.assertIn("allowStructureRetry()", wait)
        self.assertIn("WebSavesIpc.expectInitialList()", read(WEB / "WebWorkerNet.java"))

    def test_registry_cleanup_is_isolated(self):
        src = read(WEB / "mods/WebModDynamicRegistry.java")
        thawed = re.findall(r"(\w+)\.webSetFrozen\(false\)", src[:src.index("private static void safeRefreeze")])
        self.assertIn("entityReg", thawed)
        self.assertEqual(thawed, re.findall(r'safeRefreeze\((\w+), "', src))
        helper = between(src, "void safeRefreeze", "void bindDynamicItemComponents")
        self.assertRegex(helper, r"try \{\s*reg\.webSetFrozen\(true\);\s*} catch \(Throwable")

    def test_driver_waits_for_button(self):
        probe = read(ROOT / "scripts/mod_engine/screen_probe.mjs")
        self.assertIn('createButton:button(createButton)', probe)
        live = between(read(ROOT / "scripts/mod_engine/live_check.mjs"), "const picker =", "await shot(\"create\")")
        self.assertLess(live.index("b?.active"), live.index("click(...point)"))
        self.assertEqual(live.count("click(...point)"), 1)
        for script in ("chrome_smoke_gate.py", "bench/neon_bench.py"):
            src = read(ROOT / "scripts" / script)
            self.assertIn("worlds_ready", src)
            self.assertIn("page.mouse.click(585, 396)", src)


@unittest.skipUnless((WORLDS / "WorldSelectionList.java").is_file(), "requires build.py sources")
class ReplayedSourceTests(unittest.TestCase):
    def test_empty_world_picker(self):
        src = read(WORLDS / "WorldSelectionList.java")
        body = between(src, "void handleNewLevels", "private CompletableFuture<List<LevelSummary>> loadLevels")
        self.assertNotIn("CreateWorldScreen.openFresh", body)
        self.assertLess(body.index("levels.isEmpty() && worldListPending()"), body.index("this.clearEntries()"))
        self.assertLess(body.index("new WorldSelectionList.NoWorldsEntry"), body.index("this.currentlyDisplayedLevels = levels"))
        for token in ("this.setSelected(null)", "this.notifyListUpdated()", "!this.currentlyDisplayedLevels.isEmpty()",
                      'Component.translatable("mco.upload.select.world.none")'):
            self.assertIn(token, body)
        reload = between(src, "public void reloadWorldList", "void extractWidgetRenderState")
        self.assertIn("this.hasPolled = false", reload)
        self.assertIn("this.currentlyDisplayedLevels = null", reload)

    def test_creation_uses_one_guarded_completion(self):
        src = read(WORLDS / "CreateWorldScreen.java")
        self.assertNotIn("delayCrash(", src)
        opening = between(src, "void openCreateWorldScreen(", "void handleOpenFailure(")
        self.assertIn("++web263OpenGen", opening)
        self.assertIn("? pending : loadWorldContext(", opening)
        callback = opening.split("loadResult.whenCompleteAsync")[1]
        self.assertIn("generation != web263OpenGen", callback)
        self.assertIn("minecraft.gui.screen() != loading", callback)
        guarded = between(callback, "try {", "catch (Throwable t)")
        for expr in ("error != null", "context == null", "context.withOptions", "minecraft.gui.setScreen(new CreateWorldScreen"):
            self.assertIn(expr, guarded)
        self.assertIn("handleOpenFailure(minecraft, onClose, t)", callback)
        failure = between(src, "void handleOpenFailure(", "CompletableFuture<WorldCreationContext> loadWorldContext")
        self.assertIn("clearCachedVanillaContext()", failure)
        self.assertIn('LOGGER.error("Failed to prepare world data", error)', failure)
        self.assertIn("new AlertScreen", failure)
        clear = between(src, "void clearCachedVanillaContext()", "void prewarmVanillaContext(")
        self.assertIn("web263VanillaContext = null", clear)
        self.assertIn("web263VanillaPrewarm = null", clear)

    def test_creation_and_pack_validation_guard_both_executors(self):
        src = read(WORLDS / "CreateWorldScreen.java")
        opening = between(src, "CompletableFuture<WorldCreationContext> loadWorldContext(", "private static Executor worldLoadExecutor")
        validation = between(src, "private void applyNewPackConfig(", "private static InitConfig createDefaultLoadConfig")
        for body in (opening, validation):
            self.assertLess(body.index("guardWorldLoad(result ->"), body.index("WorldLoader."))
            self.assertIn("worldLoadExecutor(result, Util.backgroundExecutor()", body)
            self.assertRegex(body, r"worldLoadExecutor\(result, (?:this\.)?minecraft\)")
        self.assertIn(".thenAcceptAsync(this.uiState::setSettings, apply)", validation)
        self.assertLess(validation.index(".handleAsync("), validation.index("new ConfirmScreen("))

    @unittest.skipUnless(shutil.which("java"), "requires Java")
    def test_creation_task_failure_completes_even_when_event_loop_swallows_errors(self):
        src = read(WORLDS / "CreateWorldScreen.java")
        methods = between(src, "private static Executor worldLoadExecutor(", "public static CreateWorldScreen createFromExisting(")
        code = """
import java.util.concurrent.*;
import java.util.function.Function;
class WorldLoadCheck {
""" + methods + """
    public static void main(String[] args) {
        var failure = new AssertionError("Registry Loading");
        var queue = new java.util.ArrayDeque<Runnable>();
        for (Executor executor : new Executor[]{queue::add, Runnable::run, r -> { throw failure; }}) {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> result = guardWorldLoad(f -> {
                worldLoadExecutor(f, executor).execute(() -> { throw failure; });
                return source;
            });
            int[] notices = {0};
            result.whenComplete((value, error) -> { if (error == failure) notices[0]++; });
            while (!queue.isEmpty()) {
                try { queue.remove().run(); } catch (Throwable ignored) {}
            }
            assert result.isCompletedExceptionally() && notices[0] == 1;
            source.complete("late success");
            assert result.isCompletedExceptionally() && notices[0] == 1;
        }
        assert guardWorldLoad(f -> { throw failure; }).isCompletedExceptionally();
        assert guardWorldLoad(f -> CompletableFuture.failedFuture(failure)).isCompletedExceptionally();
        assert "ok".equals(guardWorldLoad(f -> CompletableFuture.completedFuture("ok")).join());
    }
}
"""
        with tempfile.TemporaryDirectory() as directory:
            harness = Path(directory) / "WorldLoadCheck.java"
            harness.write_text(code, encoding="utf-8")
            run(["java", "-ea", str(harness)], cwd=directory)

    def test_stale_ping_and_session_notice(self):
        screen = read(MULTI / "JoinMultiplayerScreen.java")
        self.assertIn("this.screenGeneration = ++activeGeneration", screen)
        self.assertIn("this.screenRemoved = true", between(screen, "void removed()", "void refreshServerList()"))
        guard = between(screen, "boolean canSaveIcon", "void removed()")
        for token in ("!this.screenRemoved", "generation == this.screenGeneration", "this.screenGeneration == activeGeneration"):
            self.assertIn(token, guard)
        entries = read(MULTI / "ServerSelectionList.java")
        self.assertIn("this.updateServerList(generation)", entries)
        save = between(entries, "void updateServerList()", "void extractIcon(")
        self.assertNotIn("getServers().save()", save)
        self.assertLess(save.index("canSaveIcon(generation)"), save.index("ServerList.saveSingleServer(this.serverData)"))
        self.assertIn("this.servers.saveChecked()", screen)
        self.assertIn("SystemToast.add", screen)
        self.assertIn("saved for this session only", screen)
        for action, following in (("edit", "addServer"), ("add", "directJoin")):
            body = between(screen, f"void {action}ServerCallback", f"void {following}Callback")
            self.assertEqual(body.count("this.saveServerList()"), 1)


@unittest.skipUnless(shutil.which("node"), "requires Node")
class BrowserTests(unittest.TestCase):
    def test_create_button_probe_without_any_world_rows(self):
        run(["node", "--input-type=module", "-"], stdin=r"""
import assert from "node:assert/strict";
import {screenProbe} from "./scripts/mod_engine/screen_probe.mjs";
globalThis.innerWidth=854;
globalThis.innerHeight=480;
const screen={width:427,height:240,title:"Worlds",createButton:{
    visible:true,active:false,x:217,y:188,width:150,height:20,message:"Create New World"
}};
const runtime={
    invokeStatic:()=>({gui:{screen}}),
    getField:(o,owner,k)=>o[k],
    invokeVirtual:(o,method)=>method==="screen" ? o.screen : o[method[3].toLowerCase()+method.slice(4)],
    invokeInterface:o=>o,
    isInstanceOf:(o,type)=>o===screen && type.endsWith("/SelectWorldScreen")
};
assert.equal(screenProbe("createButton",runtime).createButton.active,false);
screen.createButton.active=true;
assert.deepEqual(screenProbe("createButton",runtime).createButton,
    {point:[584,396],active:true,label:"Create New World"});
""")

    def test_storage_failures_and_readback(self):
        blocks = extract_jsbody_blocks(read(CLIENT / "OptionsStorage.java"))
        persist, = (b for b in blocks if "setItem(" in b["script"])
        run(["node", "-"], stdin="const save = Function(..."+json.dumps(persist["params"] + [persist["script"]])+");\n" + r"""
const assert = require("node:assert/strict");
global.window = {get localStorage() { throw Error("SecurityError"); }};
assert.equal(save("k", "v"), false);
global.window = {localStorage:{setItem(){throw Error("QuotaExceededError");}}};
assert.equal(save("k", "v"), false);
window.localStorage = {setItem(){}, getItem(){return "old";}};
assert.equal(save("k", "v"), false);
window.localStorage = {setItem(k,v){this[k]=v;}, getItem(k){return this[k];}};
assert.equal(save("k", "v"), true);
""")

    def test_structure_failure_notification_retry_and_release(self):
        src = read(WEB / "WebWorkerTransport.java")
        # Run the actual shared-worker bootstrap and the page delivery closure together.
        def literals(part):
            return "".join(json.loads(x) for x in re.findall(r'"(?:[^"\\]|\\.)*"', part))
        boot = literals(between(src, '"    self.__minecraftStructuresPending = true;', '"  }\\n"\n\t\t\t+ "  var loadOpts;'))
        deliver = literals(between(src, '"  var structSent = false;', '"  if (globalThis.MinecraftWeb && globalThis.MinecraftWeb.titleSeen)'))
        block, = (b for b in extract_jsbody_blocks(read(WEB / "WebPackResources.java")) if "__minecraftNeedStructures" in b["script"])
        code = "const [boot, deliver, request] = " + json.dumps([boot, deliver, block["script"]]) + ";\n"
        run(["node", "-"], stdin=code + r"""
const assert = require("node:assert/strict");
const tick = () => new Promise(resolve => setImmediate(resolve));
(async function() {
    let listener, attempts = 0, callbacks = 0, releases = 0, posts = 0;
    global.self = global;
    self.addEventListener = (n,f) => listener=f;
    self.removeEventListener = () => listener=null;
    Function(boot)();
    const w = {postMessage(data) {
        if (data.assets && ++posts === 1) throw Error("transfer failed");
        listener({data});
    }};
    self.__minecraftEnsureStructures = function() {
        if (++attempts === 1) throw Error("synchronous fetch failure");
        if (attempts === 2) return Promise.reject(Error("offline"));
        if (attempts === 3) return null;
        return {bin:new Uint8Array([42]), index:"index"};
    };
    self.__minecraftReleaseStructures = () => ++releases;
    Function("w",deliver)(w);
    // A title-screen fetch can still be in flight when OPEN requests delivery.
    const fetch = self.__minecraftEnsureStructures;
    let rejectOld;
    self.__minecraftEnsureStructures = () => new Promise((resolve,reject) => rejectOld=reject);
    w.__minecraftDeliverStructures();
    await tick();
    self.__minecraftEnsureStructures = fetch;
    const awaitAssets = Function("cb",request);
    self.postMessage = () => { throw Error("worker post failed"); };
    awaitAssets(() => ++callbacks);
    assert.equal(callbacks,1);
    assert.equal(self.__minecraftStructuresRequested,false);
    self.postMessage = () => w.__minecraftDeliverStructures();
    for (let i=0; i<5; ++i) {
        awaitAssets(() => ++callbacks);
        await tick();
        assert.equal(callbacks,i+2);
        assert.equal(self.__minecraftStructuresPending,i<4);
        assert.equal(releases,i<4 ? 0 : 1);
    }
    rejectOld(Error("late failure"));
    w.__minecraftDeliverStructures();
    await tick();
    assert.equal(self.__minecraftStructuresBinRaw[0],42);
    assert.equal(attempts,5);
    assert.equal(releases,1);
})().catch(e=>{ console.error(e); process.exitCode=1; });
""")


# Replace only the game singleton, network endpoint and browser timer/UI for headless JVM tests.
STUBS = {
    "Minecraft": """package net.minecraft.client;
        import net.minecraft.client.multiplayer.*;
        public class Minecraft {
            static final Minecraft INSTANCE = new Minecraft();
            public static Minecraft getInstance() { return INSTANCE; }
            public final java.io.File gameDirectory = new java.io.File(".");
            public net.minecraft.client.player.LocalPlayer player;
            public ClientLevel level;
            public ClientPacketListener getConnection() { return new ClientPacketListener(); }
        }""",
    "ClientPacketListener": """package net.minecraft.client.multiplayer;
        public class ClientPacketListener {
            public net.minecraft.network.Connection getConnection() { return new net.minecraft.network.Connection(); }
        }""",
    "Connection": """package net.minecraft.network;
        public class Connection {
            public static int disconnects;
            public boolean isConnected() { return true; }
            public void disconnect(net.minecraft.network.chat.Component reason) { disconnects++; }
        }""",
    "Window": """package org.teavm.jso.browser;
        public class Window {
            public static final java.util.ArrayDeque<TimerHandler> timers = new java.util.ArrayDeque<>();
            public static int setTimeout(TimerHandler callback, int delay) {
                if (delay < 1000 || delay > 30000) throw new AssertionError(delay);
                timers.add(callback);
                return timers.size();
            }
        }""",
    "WebSaves": """package net.minecraft.client.web;
        import java.io.IOException;
        import java.util.HashMap;
        import java.util.Map;
        public class WebSaves {
            public static final String SAVES = "/saves";
            private static final Map<String, byte[]> FILES = new HashMap<>();
            public static void writeFile(String path, byte[] bytes) throws IOException {
                FILES.put(path, bytes.clone());
            }
            public static void deleteFile(String path) {
                FILES.remove(path);
            }
            public static byte[] readFile(String path) {
                byte[] bytes = FILES.get(path);
                return bytes == null ? null : bytes.clone();
            }
        }""",
    "WebWorlds": """package net.minecraft.client.web;
        public class WebWorlds {
            public static final String[] SHADOW_FILES = {
                "data/minecraft/world_gen_settings.dat",
                "data/minecraft/game_rules.dat",
                "webcraft-world-mods.json"
            };
            public static void deleteTree(String path) {}
            public static byte[] levelFile(String id, String path) { return null; }
            public static byte[] levelDat(String id) { return null; }
            public static java.util.List<String> levelIds() { return java.util.List.of(); }
            public static String levelName(byte[] bytes) { return null; }
            public static void download(String name, byte[] bytes) {}
            public static boolean deleteLevel(String id) { return true; }
            public static boolean renameLevel(String id, String name) { return true; }
            public static byte[] buildArchive(String id) { return null; }
            public static String importArchive(String name, byte[] zip) { return null; }
            public static void refreshWorldList() {}
        }""",
    "WebMods": """package net.minecraft.client.web.mods;
        public class WebMods {
            public static int warnings;
            public static void toast(String title, String detail) { warnings++; }
        }""",
}

HARNESS = r"""
package net.minecraft.client.web;
import com.mojang.serialization.Lifecycle;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionsStorage;
import net.minecraft.client.multiplayer.*;
import net.minecraft.client.web.mods.WebMods;
import net.minecraft.core.*;
import net.minecraft.nbt.*;
import net.minecraft.network.Connection;
import net.minecraft.resources.*;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Util;
import net.minecraft.util.thread.ConsecutiveExecutor;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.teavm.jso.browser.Window;
import static net.minecraft.client.multiplayer.ServerList.LoadStatus.*;

public class WorldServerCheck {
    static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
    static class Store implements ServerList.Storage {
        byte[] data;
        int reads, writes, quota = Integer.MAX_VALUE;
        boolean broken;
        public byte[] read(File file) throws IOException {
            reads++;
            if (broken) throw new IOException("failed read");
            return data;
        }
        public boolean write(File file, byte[] bytes) {
            writes++;
            if (bytes.length > quota) return false;
            data = bytes;
            return true;
        }
    }
    static ServerList list() { return new ServerList(Minecraft.getInstance()); }
    static ServerData server(String name) { return new ServerData(name, name+".test", ServerData.Type.OTHER); }
    static void single(ServerData data) throws Exception {
        ServerList.saveSingleServer(data);
        var field = ServerList.class.getDeclaredField("IO_EXECUTOR");
        field.setAccessible(true);
        var done = new CountDownLatch(1);
        ((ConsecutiveExecutor)field.get(null)).schedule(done::countDown);
        check(done.await(10, TimeUnit.SECONDS), "server list write timed out");
    }
    static void servers() throws Exception {
        Store store = new Store();
        ServerList.storage = store;
        var list = list();
        var a = server("visible");
        var b = server("hidden");
        list.add(a,false);
        list.add(b,true);
        check(list.loadChecked()==ABSENT && list.size()==1, "absent erased list");
        single(a);
        check(store.writes==0 && store.reads==2, "saved over absent storage");
        store.broken = true;
        single(a);
        check(store.writes==0 && store.reads==3, "saved over failed read");
        store.broken = false;
        var tags = new ListTag();
        tags.add(server("partial").write());
        tags.add(new CompoundTag());
        var root = new CompoundTag();
        root.put("servers",tags);
        var out = new ByteArrayOutputStream();
        NbtIo.write(root,new DataOutputStream(out));
        store.data = out.toByteArray();
        check(list.loadChecked()==FAILED && list.size()==1 && list.get(0)==a && list.get(b.ip)==b, "partial decode");
        single(a);
        check(store.writes==0 && Arrays.equals(store.data,out.toByteArray()), "rewrote malformed list");
        store.data = new byte[]{10,0};
        list.load();
        check(list.size()==1 && list.get(b.ip)==b,"truncated NBT erased list");
        a.setIconBytes(new byte[65536]);
        b.setIconBytes(new byte[32768]);
        check(list.saveChecked() && store.writes==1, "oversized icon broke save");
        var copy = list();
        check(copy.loadChecked()==LOADED && copy.size()==1, "round trip");
        check(copy.get(0).getIconBytes()==null && a.getIconBytes().length==65536, "oversized icon strip");
        check(copy.get(b.ip).getIconBytes().length==32768, "valid hidden icon lost");
        store.quota = 512;
        a.setIconBytes(new byte[1024]);
        check(list.saveChecked() && store.writes==3 && store.data.length<=512,"quota retry");
        check(copy.loadChecked()==LOADED && copy.get(0).getIconBytes()==null && copy.get(b.ip).getIconBytes()==null,
              "retry kept icons");
        store.quota = Integer.MAX_VALUE;
        single(server("missing"));
        check(store.writes==3, "saved unmatched server");
        copy.add(server("new"),false);
        copy.save();
        b.setIconBytes(new byte[]{1,2,3});
        single(b);
        check(list.loadChecked()==LOADED && list.size()==2 && list.get("new.test")!=null, "stale ping erased addition");
        check(Arrays.equals(list.get(b.ip).getIconBytes(),b.getIconBytes()),"hidden icon update");
    }
    static void session() throws Exception {
        File file = new File("fallback.dat");
        Files.write(file.toPath(),new byte[]{1});
        check(OptionsStorage.readBytes(file)[0]==1, "VFS read");
        check(!OptionsStorage.writeBytesChecked(file,new byte[]{2}), "JVM reported browser persistence");
        check(OptionsStorage.readBytes(file)[0]==2, "session lost to stale VFS");
        OptionsStorage.writeBytes(file,new byte[]{3});
        check(OptionsStorage.readBytesStatus(file)[0]==3, "legacy byte write");
        OptionsStorage.write(file,"updated");
        check(OptionsStorage.read(file).equals("updated"), "legacy text write");
        ServerList.storage = new WebMain.BrowserServerStorage();
        var list = list();
        list.add(server("session"),false);
        check(!list.saveChecked(), "reported session as durable");
        var refreshed = list();
        check(refreshed.loadChecked()==LOADED && refreshed.get(0).name.equals("session"), "refresh lost server");
    }
    static void timeout() {
        Util.setTimeSource(() -> 0L);
        var tracker = new LevelLoadTracker();
        tracker.startClientLoad(null,null);
        Util.setTimeSource(() -> 30_000_000_000L);
        tracker.tickClientLoad();
        check(!tracker.isLevelReady() && Connection.disconnects==0, "disconnected early");
        Util.setTimeSource(() -> 30_001_000_000L);
        tracker.tickClientLoad();
        tracker.loadingPacketsReceived();
        tracker.tickClientLoad();
        check(Connection.disconnects==1 && !tracker.isLevelReady(), "late packet revived timed-out level");
        check(tracker.getPlayerCompiledSectionCallback()==null, "timed-out level waits for chunks");
        tracker.startClientLoad(null,null);
        tracker.loadingPacketsReceived();
        check(tracker.getPlayerCompiledSectionCallback()!=null, "normal packet did not advance state");
    }
    static void registry() throws Exception {
        ResourceKey<Registry<String>> key = ResourceKey.createRegistryKey(Identifier.parse("test:registry"));
        TagKey<String> tag = TagKey.create(key,Identifier.parse("test:unbound"));
        var normal = new MappedRegistry<String>(key,Lifecycle.stable());
        normal.createRegistrationLookup().getOrThrow(tag);
        try {
            normal.freeze();
            throw new AssertionError("freeze swallowed unbound tag");
        } catch (IllegalStateException e) {
            check(e.getMessage().startsWith("Unbound tags in registry "),e.toString());
        }
        var dynamic = new MappedRegistry<String>(key,Lifecycle.stable());
        dynamic.freeze();
        dynamic.webSetFrozen(false);
        var holder = dynamic.createRegistrationLookup().getOrThrow(tag);
        check(!holder.isBound(), "tag already bound");
        var refreeze = net.minecraft.client.web.mods.WebModDynamicRegistry.class
            .getDeclaredMethod("safeRefreeze", MappedRegistry.class, String.class);
        refreeze.setAccessible(true);
        var broken = new MappedRegistry<String>(key,Lifecycle.stable()) {
            @Override public void webSetFrozen(boolean freeze) { throw new AssertionError("broken registry"); }
        };
        refreeze.invoke(null,broken,"broken");
        refreeze.invoke(null,dynamic,"dynamic");
        check(holder.isBound() && holder.size()==0,"unbound tag after dynamic registration");
    }
    static void worker() throws Exception {
        WebWorkerNet.markStartupFailed("no workers");
        check(WebWorkerNet.hasFailed() && !WebWorkerNet.savesOwnedByWorker(), "unavailable worker owns saves");
        check(WebWorkerNet.failureReason().equals("no workers"), "startup failure reason lost");
        check(WebWorkerNet.formatWorkerThrowable("initializing storage", new IllegalStateException("idb failed"))
            .equals("Storage initialization failed: java.lang.IllegalStateException: idb failed"), "storage error prefix");
        check(WebWorkerLifecycle.formatWorkerUnavailableMessage("")
            .equals("The integrated server worker failed to start. Check the browser console for details, or reload the page."),
            "empty fallback message");
        check(WebWorkerLifecycle.formatWorkerUnavailableMessage("Worker constructor failed (SecurityError: blocked)")
            .equals("The integrated server worker failed to start: Worker constructor failed (SecurityError: blocked). Reload the page to retry."),
            "constructor failure formatting");
        check(WebWorkerLifecycle.formatWorkerUnavailableMessage("Worker READY timeout (last stage: initializing storage).")
            .equals("The integrated server worker failed to start: Worker READY timeout (last stage: initializing storage). Reload the page to retry."),
            "timeout formatting punctuation");
        check(WebWorkerLifecycle.formatWorkerUnavailableMessage("The integrated server worker crashed. Reload the page to retry.")
            .equals("The integrated server worker crashed. Reload the page to retry."),
            "runtime crash should not double prefix");
        var pending = WebWorkerLifecycle.class.getDeclaredField("pending");
        pending.setAccessible(true);
        check(!WebWorkerLifecycle.hasPendingOpen(),"no request");
        pending.set(null,new WebLifecycleMsg.OpenSpec());
        check(WebWorkerLifecycle.hasPendingOpen(),"missing pending open");
        for (String name : List.of("open","stopping")) {
            var state = WebWorkerLifecycle.class.getDeclaredField(name);
            state.setAccessible(true);
            state.setBoolean(null,true);
            check(!WebWorkerLifecycle.hasPendingOpen(),"unsafe recovery while " + name);
            state.setBoolean(null,false);
        }
    }
    static void worlds() throws Exception {
        List<byte[]> sent = new ArrayList<>();
        WebSavesIpc.attach(sent::add);
        String folder = WebSaves.SAVES + "/world/";
        WebSaves.writeFile(folder + WebWorlds.SHADOW_FILES[0], new byte[]{1});
        WebSaves.writeFile(folder + WebWorlds.SHADOW_FILES[1], new byte[]{2});
        WebSaves.writeFile(folder + WebWorlds.SHADOW_FILES[2], new byte[]{3});
        WebSavesIpc.receive(WebSavesIpc.listResult(
            List.of("world"), List.of(new byte[]{9}),
            java.util.Collections.singletonList(new byte[][]{null, new byte[0], new byte[]{4}})));
        check(WebSaves.readFile(folder + WebWorlds.SHADOW_FILES[0]) == null,
            "null shadow was retained");
        check(WebSaves.readFile(folder + WebWorlds.SHADOW_FILES[1]) == null,
            "empty shadow was retained");
        check(Arrays.equals(WebSaves.readFile(folder + WebWorlds.SHADOW_FILES[2]), new byte[]{4}),
            "present shadow was not written");
        WebSavesIpc.expectInitialList();
        WebSavesIpc.receive(new byte[]{WebSavesIpc.LIST_RESULT,1});
        check(sent.size()==1 && Arrays.equals(sent.get(0),WebSavesIpc.listRequest()),"missing list retry");
        Window.timers.remove().onTimer();
        check(!WebSavesIpc.listKnown(),"stale initial timer ended retry");
        Window.timers.remove().onTimer();
        check(WebSavesIpc.listKnown() && sent.size()==1 && WebMods.warnings==1,"retry hung");
        WebSavesIpc.expectInitialList();
        Window.timers.remove().onTimer();
        check(sent.size()==2 && !WebSavesIpc.listKnown(),"timeout did not retry");
        WebSavesIpc.receive(WebSavesIpc.listResult(List.of(),List.of()));
        Window.timers.remove().onTimer();
        check(WebSavesIpc.listKnown() && sent.size()==2 && WebMods.warnings==1,"valid empty list rejected");
        WebSavesIpc.expectInitialList();
        WebSavesIpc.receive(null);
        WebSavesIpc.receive(null);
        check(WebSavesIpc.listKnown() && sent.size()==3 && WebMods.warnings==2, "malformed retry hung");
    }
    static void generation() {
        net.minecraft.server.Bootstrap.bootStrap();
        var registry = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        net.minecraft.data.registries.VanillaRegistries.createWorldLookup().lookupOrThrow(Registries.BIOME)
            .listElements().forEach(h -> registry.register(h.key(), h.value(), RegistrationInfo.BUILT_IN));
        registry.freeze();
        var factory = PalettedContainerFactory.create(registry);
        var forest = registry.getOrThrow(Biomes.FOREST);
        var desert = registry.getOrThrow(Biomes.DESERT);
        var height = LevelHeightAccessor.create(-64, 384);
        var pos = new ChunkPos(-3, 7);
        var src = new ProtoChunk(pos, UpgradeData.EMPTY, height, factory, null);
        var dst = new ProtoChunk(pos, UpgradeData.EMPTY, height, factory, null);
        src.fillNoiseBiomesFromNoise(factory, (x,y,z) -> y < 0 || (x & 3) == 3 ? forest : desert);
        var buf = WebGenCodec.buf();
        try {
            WebGenCodec.writeNoiseBiomes(buf, src);
            WebGenCodec.readNoiseBiomes(buf, dst, factory);
            check(!buf.isReadable(), "noise palette framing");
            var noise = dst.getNoiseBiomeChunk();
            check(noise.getNoiseBiome(-12,-16,28) == forest, "negative section");
            check(noise.getNoiseBiome(-12,79,28) == desert && noise.getNoiseBiome(-9,79,28) == forest, "top noise palette");
            src.fillBiomes((x,y,z) -> (x & 15) == 15 ? forest : desert);
            WebGenCodec.writeBiomes(buf, src);
            WebGenCodec.readBiomes(buf, dst);
            dst.setPersistedStatus(ChunkStatus.BIOMES);
            check(!buf.isReadable() && dst.getBiome(-34,319,112) == desert && dst.getBiome(-33,319,112) == forest, "per-block terrain palette");
            buf.writeVarInt(1);
            try {
                WebGenCodec.readNoiseBiomes(buf, dst, factory);
                throw new AssertionError("wrong noise section count accepted");
            } catch (IllegalStateException expected) {}
        } finally {
            buf.release();
        }
    }
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        switch (args[0]) {
            case "generation" -> generation();
            case "servers" -> servers();
            case "session" -> session();
            case "timeout" -> timeout();
            case "registry" -> registry();
            case "worker" -> worker();
            case "worlds" -> worlds();
            default -> throw new AssertionError(args[0]);
        }
        System.out.println("PASS " + args[0]);
    }
}
"""


class CompiledTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        jar = ROOT / paths.CLIENT
        classes = ROOT / "target_teavm_263/build/classes/java/main"
        if not jar.exists() or not (classes / "net/minecraft/client/OptionsStorage.class").is_file():
            raise unittest.SkipTest("requires build.py jar and :target_teavm_263:compileJava")
        for home in (os.getenv("JDK25_HOME"), Path.home() / "Tools/jdk-25", os.getenv("JAVA_HOME"), None):
            javac = shutil.which("javac", path=str(Path(home) / "bin") if home else None)
            if javac and int(re.search(r"javac (\d+)", run([javac, "-version"]))[1]) >= 25:
                break
        else:
            raise unittest.SkipTest("requires JDK 25")
        cls.java = str(Path(javac).with_name("java" + Path(javac).suffix))
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        cls.directory = Path(temp.name)
        libs = [classes, jar]
        if (ROOT / "build/mclib-full").is_dir():
            libs.append(ROOT / "build/mclib-full/*")
        else:
            game = Path(default_minecraft_dir())
            libs.extend(game / "libraries" / path for path in json.loads(read(ROOT / "patches/manifest.json"))["libraries"])
        libs.extend(p for p in (ROOT / paths.MAVEN).rglob("teavm-jso*.jar")
                    if not p.name.endswith(("-sources.jar", "-javadoc.jar")))
        cls.cp = os.pathsep.join(map(str, [cls.directory, *libs]))
        sources = []
        for name, code in {**STUBS, "WorldServerCheck": HARNESS}.items():
            source = cls.directory / (name + ".java")
            source.write_text(code, encoding="utf-8")
            sources.append(source)
        sources.append(WEB / "WebSavesIpc.java")
        run([javac, "-proc:none", "-encoding", "UTF-8", "-cp", cls.cp, "-d", cls.directory, *sources], cwd=cls.directory)

    def exercise(self, name):
        text = run([self.java, "-cp", self.cp, "net.minecraft.client.web.WorldServerCheck", name], cwd=self.directory)
        self.assertIn("PASS " + name, text)

    def test_servers_transactional_read_icon_limits_and_merged_writes(self):
        self.exercise("servers")

    def test_session_fallback_and_refresh(self):
        self.exercise("session")

    def test_server_timeout_is_terminal(self):
        self.exercise("timeout")

    def test_generation_worker_biome_round_trip(self):
        self.exercise("generation")

    def test_normal_and_dynamic_freeze(self):
        self.exercise("registry")

    def test_unavailable_worker_and_pending_open_safety(self):
        self.exercise("worker")

    def test_world_list_missing_malformed_retried_and_late(self):
        self.exercise("worlds")


if __name__ == "__main__":
    unittest.main()
