// minecraft-web by chiikabu (https://github.com/chiikabu)

package net.minecraft.client.web;

import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Int8Array;

public final class WebWorkerTransport {

	public static final String CH_PACKET = "NET";

	public static final String CH_PACKET_BATCH = "NETB";

	public static final String CH_LOD = "LOD";

	private WebWorkerTransport() {
	}

	public static JSObject startServer(final String moduleUrl, final boolean embedded) {
		if (packagedWorkers()) {
			return startPackagedServer(baseHref(), pageChunkTransportDebugRequested(),
				pageGenWorkersRequested(), pageFixedSeed());
		}
		if (sharedModuleAvailable(embedded)) {
			return spawnWithSharedModule(sharedModuleBootstrap());
		}
		return embedded ? spawnWithEmbeddedAssets(embeddedBootstrapFor(moduleUrl)) : spawn(bootstrapFor(moduleUrl));
	}

	@JSBody(params = {"embedded"}, script =
		"var hasMod = (globalThis.__minecraftWebSharedModule instanceof WebAssembly.Module)"
		+ " || (globalThis.__minecraftClientModule instanceof WebAssembly.Module);"
		+ "if (!hasMod || /[?&]splitwasm(?:[=&]|$)/.test(location.search || '')) return false;"
		+ "if (embedded && typeof globalThis.__minecraftWorkerServerRuntime !== 'string') return false;"
		+ "return true;")
	private static native boolean sharedModuleAvailable(boolean embedded);

	private static String sharedModuleBootstrap() {
		return "self.__minecraftBase = " + quote(baseHref()) + ";\n"
			+ "self.__minecraftEmbeddedWorker = true;\n"
			+ "self.__minecraftChunkTransportDebug = " + pageChunkTransportDebugRequested() + ";\n"
			+ pageFlagsForWorker()
			+ "self.onmessage = function(e) {\n"
			+ "  var d = e.data;\n"
			+ "  if (!d || !d.__minecraftWebSharedBoot) return;\n"
			+ "  self.onmessage = null;\n"
			+ "  self.__minecraftDeobf = !!d.deobf;\n"
			+ "  if (d.engineData) { self.__minecraftWorkerEngineData = d.engineData; }\n"
			+ "  if (d.assets && d.index) { self.__minecraftAssetsIndex = d.index; self.__minecraftAssetsBinRaw = d.assets; if (self.__minecraftGenWorkers !== 0) { self.__minecraftGenAssets = d.assets; self.__minecraftGenIndex = d.index; } }\n"
			+ "  if (d.extraAssets && d.extraIndex) { self.__minecraftExtraAssetsIndex = d.extraIndex; self.__minecraftExtraAssetsRaw = d.extraAssets; }\n"
			+ "  self.__minecraftStructuresPending = false;\n"
			+ "  self.__minecraftStructuresPromise = null;\n"
			+ "  if (d.structAssets && d.structIndex) {\n"
			+ "    self.__minecraftStructuresIndex = d.structIndex;\n"
			+ "    self.__minecraftStructuresBinRaw = d.structAssets;\n"
			+ "  } else if (d.expectStructures) {\n"
			+ "    self.__minecraftStructuresPending = true;\n"
			+ "    var finishStructures;\n"
			+ "    var waitStructures = function() {\n"
			+ "      self.__minecraftStructuresRequested = false;\n"
			+ "      self.__minecraftStructuresPromise = new Promise(function(resolve) { finishStructures = resolve; });\n"
			+ "    };\n"
			+ "    waitStructures();\n"
			+ "    var onStruct = function(e2) {\n"
			+ "      var d2 = e2.data;\n"
			+ "      if (!d2 || !d2.__minecraftWebStructures) return;\n"
			+ "      if (!d2.assets || !d2.index) { finishStructures(null); waitStructures(); return; }\n"
			+ "      self.removeEventListener('message', onStruct);\n"
			+ "      self.__minecraftStructuresPending = false;\n"
			+ "      self.__minecraftStructuresIndex = d2.index;\n"
			+ "      self.__minecraftStructuresBinRaw = d2.assets;\n"
			+ "      if (typeof self.__minecraftOnStructuresArrived === 'function') {\n"
			+ "        try { self.__minecraftOnStructuresArrived(); } catch (errS) {}\n"
			+ "      }\n"
			+ "      finishStructures(true);\n"
			+ "    };\n"
			+ "    self.addEventListener('message', onStruct);\n"
			+ "  }\n"
			+ "  var loadOpts;\n"
			+ "  if (d.serverRuntime) {\n"
			+ "    self.__minecraftServerRuntimeSource = d.serverRuntime;\n"
			+ "    self.__minecraftGenRuntimeSource = d.genRuntime || null;\n"
			+ "    (0, eval)(d.serverRuntime);\n"
			+ "    loadOpts = { stackDeobfuscator: { enabled: false } };\n"
			+ "  } else {\n"
			+ "    var base = new URL('wasm-gc/', self.__minecraftBase).href;\n"
			+ "    try { importScripts(new URL('minecraft-web-simd-kernels.js', self.__minecraftBase).href); } catch (err) {}\n"
			+ "    importScripts(base + 'classes263.wasm-runtime.js');\n"
			+ "    loadOpts = {\n"
			+ "      stackDeobfuscator: {\n"
			+ "        enabled: self.__minecraftDeobf === true,\n"
			+ "        infoLocation: 'external',\n"
			+ "        path: base + 'classes263.wasm-deobfuscator.wasm',\n"
			+ "        externalInfoPath: base + 'classes263.wasm.teadbg'\n"
			+ "      }\n"
			+ "    };\n"
			+ "  }\n"
			+ "  var fail = function(error) { setTimeout(function() { throw error; }, 0); };\n"
			+ compilePassthroughShim()
			+ webengNoopHelper()
			+ "  try {\n"
			+ "    self.__minecraftServerModule = d.module;\n"
			+ "    Promise.resolve(self.TeaVM.wasmGC.load(d.module, installNoopWebeng(d.module, loadOpts))).then(function(teavm) {\n"
			+ "      try { var s = self.__mcWebSimd || self.__twitSimd; var m = self.__teavmMemory || (teavm && teavm.exports && teavm.exports['teavm.memory']); if (s && m) { s.bind(m); } } catch (err2) {}\n"
			+ "      if (d.genWasm && d.genRuntime) { WebAssembly.compile(d.genWasm, {builtins: ['js-string']}).then(function(gm) { self.__minecraftGenModule = gm; d.genWasm = null; }).catch(fail); }\n"
			+ "      return teavm.exports.main([]);\n"
			+ "    }).catch(fail);\n"
			+ "  } catch (error) { fail(error); }\n"
			+ "};\n";
	}

	@JSBody(params = {"source"}, script =
		"var mod = (globalThis.__minecraftWebSharedModule instanceof WebAssembly.Module)"
		+ " ? globalThis.__minecraftWebSharedModule : globalThis.__minecraftClientModule;"
		+ "var raw = globalThis.__minecraftWorkerAssetsRaw || globalThis.__minecraftAssetsBinRaw;"
		+ "var indexVal = globalThis.__minecraftWorkerAssetsIndex || globalThis.__minecraftAssetsIndex;"
		+ "var extraRaw = globalThis.__minecraftWorkerExtraAssetsRaw || globalThis.__minecraftExtraAssetsRaw || null;"
		+ "var extraIdxVal = globalThis.__minecraftWorkerExtraAssetsIndex || globalThis.__minecraftExtraAssetsIndex || null;"
		+ "var preParsed = globalThis.__minecraftParsedAssetsIndex || null;"
		+ "var serverRuntime = typeof globalThis.__minecraftWorkerServerRuntime === 'string' ? globalThis.__minecraftWorkerServerRuntime : null;"
		+ "var engineData = globalThis.__minecraftWorkerEngineData || null;"
		+ "var genRuntime = typeof globalThis.__minecraftWorkerGenRuntime === 'string' ? globalThis.__minecraftWorkerGenRuntime : null;"
		+ "var genWasm = globalThis.__minecraftWorkerGenWasm || null;"
		+ "globalThis.__minecraftWorkerAssetsRaw = undefined;"
		+ "globalThis.__minecraftWorkerAssetsIndex = undefined;"
		+ "globalThis.__minecraftWorkerExtraAssetsRaw = undefined;"
		+ "globalThis.__minecraftWorkerExtraAssetsIndex = undefined;"
		+ "globalThis.__minecraftWorkerServerRuntime = undefined;"
		+ "globalThis.__minecraftWorkerServerWasm = undefined;"
		+ "globalThis.__minecraftWorkerGenRuntime = undefined;"
		+ "globalThis.__minecraftWorkerGenWasm = undefined;"
		+ "var extraServerKeys = null, extraServerOffs = null, extraServerLens = null, extraServerTotal = 0, extraOverride = null;"
		+ "if (extraRaw && extraRaw.buffer && (typeof extraIdxVal === 'string' || (extraIdxVal && typeof extraIdxVal === 'object'))) {"
		+ "  try {"
		+ "    var exParsed = typeof extraIdxVal === 'string' ? JSON.parse(extraIdxVal) : extraIdxVal;"
		+ "    var exKeys = Object.keys(exParsed), exCur = 0;"
		+ "    for (var ei = 0; ei < exKeys.length; ei++) {"
		+ "      var ek = exKeys[ei], ee = exParsed[ek], eo, el;"
		+ "      if (Array.isArray(ee)) { eo = ee[0] | 0; el = ee[1] | 0; }"
		+ "      else { eo = exCur; el = ee | 0; exCur += el; }"
		+ "      if (ek.indexOf('assets/minecraft/') !== 0 || ek.indexOf('assets/minecraft/lang/') === 0) {"
		+ "        if (!extraServerKeys) { extraServerKeys = []; extraServerOffs = []; extraServerLens = []; extraOverride = {}; }"
		+ "        extraServerKeys.push(ek); extraServerOffs.push(eo); extraServerLens.push(el);"
		+ "        extraOverride[ek] = true; extraServerTotal += el;"
		+ "      }"
		+ "    }"
		+ "  } catch (eEx) { extraServerKeys = null; extraServerTotal = 0; extraOverride = null; }"
		+ "}"
		+ "var serverAssets = null, serverIndex = null, serverExtraAssets = null, serverExtraIndex = null, transfer = [], parsed = null, keys = null, offs = null, lens = null, structBytes = 0, clientTotal = 0;"
		+ "if (raw && raw.buffer && (preParsed || typeof indexVal === 'string' || (indexVal && typeof indexVal === 'object'))) {"
		+ "  try {"
		+ "    var outIdx = {}, total = 0;"
		+ "    if (preParsed && preParsed.keys && preParsed.offs && preParsed.lens) {"
		+ "      keys = preParsed.keys; offs = preParsed.offs; lens = preParsed.lens;"
		+ "      structBytes = preParsed.structBytes | 0; clientTotal = preParsed.clientTotal | 0; total = preParsed.serverTotal | 0;"
		+ "      parsed = preParsed.obj || true;"
		+ "    } else {"
		+ "      parsed = typeof indexVal === 'string' ? JSON.parse(indexVal) : indexVal;"
		+ "      if (typeof indexVal === 'string' && globalThis.__minecraftAssetsIndex === indexVal) { globalThis.__minecraftAssetsIndex = parsed; }"
		+ "      keys = Object.keys(parsed);"
		+ "      offs = new Int32Array(keys.length); lens = new Int32Array(keys.length); var cur = 0;"
		+ "      for (var i = 0; i < keys.length; i++) {"
		+ "        var k = keys[i], e = parsed[k], o0, l0;"
		+ "        if (Array.isArray(e)) { o0 = e[0] | 0; l0 = e[1] | 0; }"
		+ "        else { o0 = cur; l0 = e | 0; cur += l0; }"
		+ "        offs[i] = o0; lens[i] = l0;"
		+ "        if (k.indexOf('assets/minecraft/') !== 0 || k.indexOf('assets/minecraft/lang/') === 0) { total += l0; }"
		+ "        if (k.indexOf('data/minecraft/structure/') === 0) { structBytes += l0; } else { clientTotal += l0; }"
		+ "      }"
		+ "    }"
		+ "    var allocTotal = total + extraServerTotal;"
		+ "    if (extraOverride) {"
		+ "      for (var oj = 0; oj < keys.length; oj++) {"
		+ "        var ok = keys[oj];"
		+ "        if (extraOverride[ok] && (ok.indexOf('assets/minecraft/') !== 0 || ok.indexOf('assets/minecraft/lang/') === 0)) { allocTotal -= lens[oj]; }"
		+ "      }"
		+ "    }"
		+ "    var compact = new Uint8Array(allocTotal), pos = 0;"
		+ "    for (var j = 0; j < keys.length; j++) {"
		+ "      var k2 = keys[j];"
		+ "      if ((k2.indexOf('assets/minecraft/') !== 0 || k2.indexOf('assets/minecraft/lang/') === 0) && !(extraOverride && extraOverride[k2])) {"
		+ "        var off = offs[j], len = lens[j];"
		+ "        compact.set(raw.subarray(off, off + len), pos);"
		+ "        outIdx[k2] = len;"
		+ "        pos += len;"
		+ "      }"
		+ "    }"
		+ "    if (extraServerKeys) {"
		+ "      for (var ej = 0; ej < extraServerKeys.length; ej++) {"
		+ "        var ek2 = extraServerKeys[ej], eo2 = extraServerOffs[ej], el2 = extraServerLens[ej];"
		+ "        compact.set(extraRaw.subarray(eo2, eo2 + el2), pos);"
		+ "        outIdx[ek2] = el2;"
		+ "        pos += el2;"
		+ "      }"
		+ "    }"
		+ "    serverAssets = compact; serverIndex = outIdx; transfer.push(compact.buffer);"
		+ "  } catch (e) {"
		+ "    serverAssets = raw; serverIndex = indexVal; parsed = null; keys = null;"
		+ "    if (extraServerKeys) {"
		+ "      var exFb = new Uint8Array(extraServerTotal), exFbIdx = {}, exPos = 0;"
		+ "      for (var ef = 0; ef < extraServerKeys.length; ef++) {"
		+ "        var ekf = extraServerKeys[ef], eof = extraServerOffs[ef], elf = extraServerLens[ef];"
		+ "        exFb.set(extraRaw.subarray(eof, eof + elf), exPos); exFbIdx[ekf] = elf; exPos += elf;"
		+ "      }"
		+ "      serverExtraAssets = exFb; serverExtraIndex = exFbIdx; transfer.push(exFb.buffer);"
		+ "    }"
		+ "  }"
		+ "}"
		+ "if (genWasm && genWasm.buffer) { transfer.push(genWasm.buffer); }"
		+ "var readyStruct = globalThis.__minecraftStructuresReady || null;"
		+ "var readyStructBin = readyStruct && readyStruct.bin ? readyStruct.bin : null;"
		+ "if (readyStructBin && !globalThis.__minecraftStructuresTransferBlocked"
		+ "    && readyStructBin.buffer instanceof ArrayBuffer"
		+ "    && readyStructBin.byteOffset === 0"
		+ "    && readyStructBin.byteLength === readyStructBin.buffer.byteLength) {"
		+ "  transfer.push(readyStructBin.buffer);"
		+ "}"
		+ "var needStructAsync = !readyStruct && structBytes === 0 && typeof globalThis.__minecraftEnsureStructures === 'function';"
		+ "var blob = new Blob([source], {type: 'text/javascript'});"
		+ "var url = URL.createObjectURL(blob);"
		+ "var w; try { w = new Worker(url); } catch(e) { URL.revokeObjectURL(url); throw e; }"
		+ "w.__minecraftSourceUrl = url;"
		+ "var deobf = /[?&]deobf=1(?:[&]|$)/.test(location.search || '');"
		+ "try { w.postMessage({__minecraftWebSharedBoot: true, module: mod, index: serverIndex, assets: serverAssets,"
		+ "  extraIndex: serverExtraIndex, extraAssets: serverExtraAssets,"
		+ "  structIndex: readyStruct ? readyStruct.index : null, structAssets: readyStructBin,"
		+ "  expectStructures: needStructAsync,"
		+ "  serverRuntime: serverRuntime, engineData: engineData, genRuntime: genRuntime, genWasm: genWasm, deobf: deobf}, transfer); }"
		+ "catch(e) { w.terminate(); URL.revokeObjectURL(url); throw e; }"
		+ "if (readyStruct && typeof globalThis.__minecraftReleaseStructures === 'function') {"
		+ "  globalThis.__minecraftReleaseStructures();"
		+ "}"
		+ "if (needStructAsync) {"
		+ "  var structSent = false;"
		+ "  var structAttempt = 0;"
		+ "  var deliverStructures = function() {"
		+ "    if (structSent) { return; }"
		+ "    var attempt = ++structAttempt;"
		+ "    var deliveryFailed = function() {"
		+ "      if (attempt !== structAttempt) { return; }"
		+ "      try { w.postMessage({__minecraftWebStructures: true, index: null, assets: null}); } catch (ignored) {}"
		+ "    };"
		+ "    Promise.resolve().then(function() { return globalThis.__minecraftEnsureStructures(); }).then(function(s) {"
		+ "      if (attempt !== structAttempt) { return; }"
		+ "      try {"
		+ "        if (!s || !s.index || !s.bin) { deliveryFailed(); return; }"
		+ "        var sb = s.bin;"
		+ "        var xfer = [];"
		+ "        if (sb && !globalThis.__minecraftStructuresTransferBlocked"
		+ "            && sb.buffer instanceof ArrayBuffer"
		+ "            && sb.byteOffset === 0"
		+ "            && sb.byteLength === sb.buffer.byteLength) {"
		+ "          xfer.push(sb.buffer);"
		+ "        }"
		+ "        w.postMessage({__minecraftWebStructures: true, index: s.index, assets: sb}, xfer);"
		+ "        structSent = true;"
		+ "      } catch (e3) { deliveryFailed(); return; }"
		+ "      if (typeof globalThis.__minecraftReleaseStructures === 'function') { globalThis.__minecraftReleaseStructures(); }"
		+ "    }, deliveryFailed);"
		+ "  };"
		+ "  w.__minecraftDeliverStructures = deliverStructures;"
		+ "  globalThis.__minecraftDeliverWorkerStructures = deliverStructures;"
		+ "  if (globalThis.MinecraftWeb && globalThis.MinecraftWeb.titleSeen) { deliverStructures(); }"
		+ "}"
		+ "if (parsed && keys && structBytes > 8 * 1024 * 1024 && globalThis.__minecraftAssetsBinRaw === raw) {"
		+ "  try {"
		+ "    var canInPlace = !globalThis.__minecraftPendingAssetsCache && !/[?&]profile=/.test(location.search || '') && raw.byteOffset === 0 && raw.buffer && typeof raw.buffer.transfer === 'function';"
		+ "    if (canInPlace) {"
		+ "      var prevEnd = 0;"
		+ "      for (var mi = 0; mi < keys.length; mi++) {"
		+ "        if (keys[mi].indexOf('data/minecraft/structure/') !== 0) {"
		+ "          var mo = offs[mi], ml = lens[mi];"
		+ "          if (mo < prevEnd) { canInPlace = false; break; }"
		+ "          prevEnd = mo + ml;"
		+ "        }"
		+ "      }"
		+ "    }"
		+ "    var cIdx = {}, cPos = 0, cBin;"
		+ "    if (canInPlace) {"
		+ "      for (var ci = 0; ci < keys.length; ci++) {"
		+ "        var ck = keys[ci];"
		+ "        if (ck.indexOf('data/minecraft/structure/') !== 0) {"
		+ "          var cOff = offs[ci], cLen = lens[ci];"
		+ "          if (cOff !== cPos && cLen > 0) { raw.copyWithin(cPos, cOff, cOff + cLen); }"
		+ "          cIdx[ck] = cLen;"
		+ "          cPos += cLen;"
		+ "        }"
		+ "      }"
		+ "      cBin = new Uint8Array(raw.buffer.transfer(cPos));"
		+ "    } else {"
		+ "      cBin = new Uint8Array(clientTotal);"
		+ "      for (var ci2 = 0; ci2 < keys.length; ci2++) {"
		+ "        var ck2 = keys[ci2];"
		+ "        if (ck2.indexOf('data/minecraft/structure/') !== 0) {"
		+ "          var cOff2 = offs[ci2], cLen2 = lens[ci2];"
		+ "          cBin.set(raw.subarray(cOff2, cOff2 + cLen2), cPos);"
		+ "          cIdx[ck2] = cLen2;"
		+ "          cPos += cLen2;"
		+ "        }"
		+ "      }"
		+ "    }"
		+ "    raw = null;"
		+ "    globalThis.__minecraftAssetsBinRaw = cBin;"
		+ "    globalThis.__minecraftAssetsIndex = cIdx;"
		+ "    globalThis.__minecraftParsedAssetsIndex = undefined;"
		+ "  } catch (e2) {}"
		+ "}"
		+ "return w;")
	private static native JSObject spawnWithSharedModule(String source);

	public static JSObject startGeneration() {
		return packagedWorkers() ? startPackagedGeneration() : spawn(genBootstrap());
	}

	@JSBody(script = "return !!globalThis.__minecraftPackagedWorkers;")
	private static native boolean packagedWorkers();

	@JSBody(params = {"base", "debug", "workers", "seed"},
		script = "return globalThis.__minecraftPackagedWorkers.server(base, debug, workers, seed);")
	private static native JSObject startPackagedServer(String base, boolean debug, int workers, String seed);

	@JSBody(script = "return globalThis.__minecraftPackagedWorkers.generation();")
	private static native JSObject startPackagedGeneration();

	@JSBody(script = "return typeof Worker === 'function' && typeof Blob === 'function';")
	public static native boolean supported();

	public static String bootstrapFor(final String moduleUrl) {
		return "self.__minecraftBase = " + quote(baseHref()) + ";\n"
			+ "self.__minecraftChunkTransportDebug = " + pageChunkTransportDebugRequested() + ";\n"
			+ pageFlagsForWorker()
			+ "self.__minecraftServerModuleUrl = " + quote(moduleUrl) + ";\n"
			+ "importScripts(" + quote(moduleUrl) + ");\n"
			+ invokeMain();
	}

	public static String embeddedBootstrapFor(final String moduleUrl) {
		return "self.__minecraftBase = " + quote(baseHref()) + ";\n"
			+ "self.__minecraftEmbeddedWorker = true;\n"
			+ "self.__minecraftChunkTransportDebug = " + pageChunkTransportDebugRequested() + ";\n"
			+ pageFlagsForWorker()
			+ "self.onmessage = function(e) {\n"
			+ "  var d = e.data;\n"
			+ "  if (!d || !d.__minecraftWorkerAssets) return;\n"
			+ "  self.onmessage = null;\n"
			+ "  self.__minecraftAssetsIndex = d.index;\n"
			+ "  self.__minecraftAssetsBinRaw = d.assets;\n"
			+ "  if (self.__minecraftGenWorkers !== 0) { self.__minecraftGenAssets = d.assets; self.__minecraftGenIndex = d.index; }\n"
			+ "  if (d.extraAssets && d.extraIndex) { self.__minecraftExtraAssetsIndex = d.extraIndex; self.__minecraftExtraAssetsRaw = d.extraAssets; }\n"
			+ "  self.__minecraftServerRuntimeSource = d.serverRuntime;\n"
			+ "  self.__minecraftGenRuntimeSource = d.genRuntime || null;\n"
			+ "  if (d.engineData) { self.__minecraftWorkerEngineData = d.engineData; }\n"
			+ "  (0, eval)(d.serverRuntime);\n"
			+ "  if (!self.TeaVM || !self.TeaVM.wasmGC) throw new Error('TeaVM server WASM-GC runtime did not load');\n"
			+ "  var fail = function(error) { setTimeout(function() { throw error; }, 0); };\n"
			+ compilePassthroughShim()
			+ webengNoopHelper()
			+ "  try { Promise.resolve(WebAssembly.compile(d.serverWasm, {builtins: ['js-string']}).then(function(module) {\n"
			+ "    self.__minecraftServerModule = module;\n"
			+ "    d.serverWasm = null;\n"
			+ "    return self.TeaVM.wasmGC.load(module, installNoopWebeng(module, {stackDeobfuscator: {enabled: false}}));\n"
			+ "  }).then(function(teavm) {\n"
			+ "    if (typeof teavm.exports.main !== 'function') throw new Error('TeaVM server WASM-GC module did not export main');\n"
			+ "    if (d.genWasm && d.genRuntime) { WebAssembly.compile(d.genWasm, {builtins: ['js-string']}).then(function(m) { self.__minecraftGenModule = m; d.genWasm = null; }).catch(fail); }\n"
			+ "    return teavm.exports.main([]);\n"
			+ "  })).catch(fail); } catch (error) { fail(error); }\n"
			+ "};\n";
	}

	@JSBody(script = "if (typeof self !== 'undefined') { self.__minecraftGenAssets = null; self.__minecraftGenIndex = null; self.__minecraftGenSliced = false; }")
	public static native void releaseGenAssets();

	private static String pageFlagsForWorker() {
		return "self.__minecraftGenWorkers = " + pageGenWorkersRequested() + ";\n"
			+ "self.__minecraftFixedSeed = " + quote(pageFixedSeed()) + ";\n"
			+ "self.__minecraftServerDrainMs = " + pageServerDrainMs() + ";\n"
			+ "self.__minecraftQuery = " + quote(pageQuery()) + ";\n"
			+ "self.__minecraftPageCores = " + pageCores() + ";\n";
	}

	@JSBody(script = "if (typeof self !== 'undefined' && typeof self.__minecraftQuery === 'string') return self.__minecraftQuery;"
		+ "try { return String(location.search || ''); } catch (e) { return ''; }")
	private static native String pageQuery();

	@JSBody(script = "if (typeof self !== 'undefined' && typeof self.__minecraftPageCores === 'number') return self.__minecraftPageCores;"
		+ "return (typeof navigator !== 'undefined' && navigator.hardwareConcurrency) || 2;")
	public static native int pageCores();

	public static int queryInt(final String name, final int fallback) {
		String query = pageQuery();
		int at = query.startsWith("?") ? 1 : 0;
		while (at < query.length()) {
			int end = query.indexOf('&', at);
			if (end < 0) {
				end = query.length();
			}
			if (query.startsWith(name + "=", at)) {
				try {
					return Integer.parseInt(query.substring(at + name.length() + 1, end));
				} catch (NumberFormatException e) {
					return fallback;
				}
			}
			at = end + 1;
		}
		return fallback;
	}

	public static String genBootstrap() {
		return "self.__minecraftBase = " + quote(baseUrlOrEmpty()) + ";\n"
			+ "self.__minecraftGenWorker = true;\n"
			+ "self.__minecraftGenWorkers = 0;\n"
			+ "self.__minecraftChunkTransportDebug = false;\n"
			// The page's URL flags, as the server worker got them: a blob worker has no location.search of its own.
			+ "self.__minecraftQuery = " + quote(pageQuery()) + ";\n"
			+ "self.onmessage = function(e) {\n"
			+ "  var d = e.data;\n"
			+ "  if (!d || !d.__minecraftGenInit) return;\n"
			+ "  self.onmessage = null;\n"
			+ "  self.__minecraftGenWorkerIndex = d.workerIndex | 0;\n"
			+ "  if (d.assets) { self.__minecraftEmbeddedWorker = true; self.__minecraftAssetsIndex = d.index; self.__minecraftAssetsBinRaw = d.assets; }\n"
			+ "  var fail = function(error) { setTimeout(function() { throw error; }, 0); };\n"
			+ "  try {\n"
			+ "    if (d.module) {\n"
			+ "      if (d.runtime) { (0, eval)(d.runtime); }\n"
			+ "      else { try { importScripts(new URL('minecraft-web-simd-kernels.js', self.__minecraftBase).href); } catch (e) {} importScripts(new URL('wasm-gc/classes263.wasm-runtime.js', self.__minecraftBase).href); }\n"
			+ compilePassthroughShim()
			+ webengNoopHelper()
			+ "      Promise.resolve(self.TeaVM.wasmGC.load(d.module, installNoopWebeng(d.module, {stackDeobfuscator: {enabled: false}})).then(function(teavm) {\n"
			+ "        try { var s = self.__mcWebSimd || self.__twitSimd; var m = self.__teavmMemory || (teavm && teavm.exports && teavm.exports['teavm.memory']); if (s && m) { s.bind(m); } } catch (e) {}\n"
			+ "        return teavm.exports.main([]);\n"
			+ "      })).catch(fail);\n"
			+ "    } else if (d.moduleUrl) {\n"
			+ "      importScripts(d.moduleUrl);\n"
			+ "      Promise.resolve(main([])).catch(fail);\n"
			+ "    } else { throw new Error('gen worker got neither a module nor a module URL'); }\n"
			+ "  } catch (error) { fail(error); }\n"
			+ "};\n";
	}

	private static String compilePassthroughShim() {
		return "  var compile = WebAssembly.compile;\n"
			+ "  WebAssembly.compile = function(src, opts) { return src instanceof WebAssembly.Module ? Promise.resolve(src) : compile.call(WebAssembly, src, opts); };\n";
	}

	private static String webengNoopHelper() {
		return "  var installNoopWebeng = function(mod, opts) {\n"
			+ "    if (!(mod instanceof WebAssembly.Module)) return opts;\n"
			+ "    var imps = WebAssembly.Module.imports(mod), need = [];\n"
			+ "    for (var i = 0; i < imps.length; i++) { if (imps[i].module === 'webeng') need.push(imps[i].name); }\n"
			+ "    if (need.length === 0) return opts;\n"
			+ "    var o = opts || {};\n"
			+ "    var prev = o.installImports;\n"
			+ "    o.installImports = function(imp) {\n"
			+ "      if (prev) prev(imp);\n"
			+ "      if (!imp.webeng) {\n"
			+ "        var we = {}, noop = function() { return 0; }, retNull = function() { return null; }, retNeg = function() { return -1; };\n"
			+ "        for (var j = 0; j < need.length; j++) {\n"
			+ "          var n = need[j];\n"
			+ "          we[n] = (n === 'fileSize') ? retNeg : (n === 'fileList' || n === 'fileRead' || n === 'inLine') ? retNull : noop;\n"
			+ "        }\n"
			+ "        imp.webeng = we;\n"
			+ "      }\n"
			+ "    };\n"
			+ "    return o;\n"
			+ "  };\n";
	}

	@JSBody(script = "return (typeof self !== 'undefined' && self.__minecraftBase) ? self.__minecraftBase : '';")
	private static native String baseUrlOrEmpty();

	@JSBody(script = "if (typeof self !== 'undefined' && typeof self.__minecraftGenWorkers === 'number') return self.__minecraftGenWorkers;"
		+ "try { var m = /[?&]genworkers=(\\d+)/.exec(location.search); return m ? parseInt(m[1], 10) : -1; } catch (e) { return -1; }")
	public static native int pageGenWorkersRequested();

	@JSBody(script = "if (typeof self !== 'undefined' && typeof self.__minecraftServerDrainMs === 'number') return self.__minecraftServerDrainMs;"
		+ "try { var m = /[?&]serverdrain=(\\d+)/.exec(location.search); if (m) return parseInt(m[1], 10); } catch (e) {}"
		+ "if (typeof window === 'undefined') return -1;"
		+ "return (navigator.hardwareConcurrency || 2) <= 2 ? 25 : 40;")
	public static native int pageServerDrainMs();

	@JSBody(script = "if (typeof self !== 'undefined' && typeof self.__minecraftFixedSeed === 'string') return self.__minecraftFixedSeed;"
		+ "try { var m = /[?&]seed=(-?\\d+)/.exec(location.search); return m ? m[1] : ''; } catch (e) { return ''; }")
	public static native String pageFixedSeed();

	private static String invokeMain() {
		return "  var fail = function(error) { setTimeout(function() { throw error; }, 0); };\n"
			+ "  try { Promise.resolve(main([])).catch(fail); } catch (error) { fail(error); }\n";
	}

	@JSBody(script = "return new URL('.', location.href).href;")
	private static native String baseHref();

	@JSBody(script = "return /(?:^|[?&])chunknetdebug(?:[=&]|$)/.test(location.search || '');")
	private static native boolean pageChunkTransportDebugRequested();

	@JSBody(script = "return typeof self !== 'undefined' && !!self.__minecraftChunkTransportDebug;")
	public static native boolean chunkTransportDebugEnabled();

	public static String resolve(final String path) {
		if (path == null || path.isEmpty() || path.indexOf(':') >= 0 || path.charAt(0) == '/') {
			return path;
		}
		String base = baseUrl();
		return base == null ? path : base + path;
	}

	@JSBody(script = "return typeof self !== 'undefined' && self.__minecraftBase ? self.__minecraftBase : null;")
	private static native String baseUrl();

	@JSBody(params = {"source"}, script =
		"var blob = new Blob([source], {type: 'text/javascript'});"
		+ "var url = URL.createObjectURL(blob);"
		+ "var w; try { w = new Worker(url); } catch(e) { URL.revokeObjectURL(url); throw e; }"
		+ "w.__minecraftSourceUrl = url;"
		+ "return w;")
	public static native JSObject spawn(String source);

	@JSBody(params = {"source"}, script =
		"var raw = globalThis.__minecraftWorkerAssetsRaw || globalThis.__minecraftAssetsBinRaw;"
		+ "var index = globalThis.__minecraftWorkerAssetsIndex || globalThis.__minecraftAssetsIndex;"
		+ "var extraRaw = globalThis.__minecraftWorkerExtraAssetsRaw || globalThis.__minecraftExtraAssetsRaw || null;"
		+ "var extraIdxVal = globalThis.__minecraftWorkerExtraAssetsIndex || globalThis.__minecraftExtraAssetsIndex || null;"
		+ "var serverRuntime = globalThis.__minecraftWorkerServerRuntime;"
		+ "var engineData = globalThis.__minecraftWorkerEngineData || null;"
		+ "var serverWasm = globalThis.__minecraftWorkerServerWasm;"
		+ "if (!raw || !raw.buffer || typeof raw.byteOffset !== 'number'"
		+ "    || typeof raw.byteLength !== 'number' || typeof index === 'undefined'"
		+ "    || typeof serverRuntime !== 'string' || !serverWasm || !serverWasm.buffer) {"
		+ "  throw new Error('embedded worker assets are not ready');"
		+ "}"
		+ "var genRuntime = globalThis.__minecraftWorkerGenRuntime, genWasm = globalThis.__minecraftWorkerGenWasm;"
		+ "var preParsed = globalThis.__minecraftParsedAssetsIndex || null;"
		+ "var extraServerKeys = null, extraServerOffs = null, extraServerLens = null, extraServerTotal = 0, extraOverride = null;"
		+ "if (extraRaw && extraRaw.buffer && (typeof extraIdxVal === 'string' || (extraIdxVal && typeof extraIdxVal === 'object'))) {"
		+ "  try {"
		+ "    var exParsed = typeof extraIdxVal === 'string' ? JSON.parse(extraIdxVal) : extraIdxVal;"
		+ "    var exKeys = Object.keys(exParsed), exCur = 0;"
		+ "    for (var ei = 0; ei < exKeys.length; ei++) {"
		+ "      var ek = exKeys[ei], ee = exParsed[ek], eo, el;"
		+ "      if (Array.isArray(ee)) { eo = ee[0] | 0; el = ee[1] | 0; }"
		+ "      else { eo = exCur; el = ee | 0; exCur += el; }"
		+ "      if (ek.indexOf('assets/minecraft/') !== 0 || ek.indexOf('assets/minecraft/lang/') === 0) {"
		+ "        if (!extraServerKeys) { extraServerKeys = []; extraServerOffs = []; extraServerLens = []; extraOverride = {}; }"
		+ "        extraServerKeys.push(ek); extraServerOffs.push(eo); extraServerLens.push(el);"
		+ "        extraOverride[ek] = true; extraServerTotal += el;"
		+ "      }"
		+ "    }"
		+ "  } catch (eEx) { extraServerKeys = null; extraServerTotal = 0; extraOverride = null; }"
		+ "}"
		+ "var serverAssets = raw, serverIndex = index, serverExtraAssets = null, serverExtraIndex = null, parsed = null, keys = null, offs = null, lens = null, structBytes = 0, clientTotal = 0;"
		+ "var transfer = [serverWasm.buffer]; if (genWasm && genWasm.buffer) transfer.push(genWasm.buffer);"
		+ "try {"
		+ "  var outIdx = {}, total = 0;"
		+ "  if (preParsed && preParsed.keys && preParsed.offs && preParsed.lens) {"
		+ "    keys = preParsed.keys; offs = preParsed.offs; lens = preParsed.lens;"
		+ "    structBytes = preParsed.structBytes | 0; clientTotal = preParsed.clientTotal | 0; total = preParsed.serverTotal | 0;"
		+ "    parsed = preParsed.obj || true;"
		+ "  } else {"
		+ "    parsed = typeof index === 'string' ? JSON.parse(index) : index;"
		+ "    if (typeof index === 'string' && globalThis.__minecraftAssetsIndex === index) { globalThis.__minecraftAssetsIndex = parsed; }"
		+ "    keys = Object.keys(parsed);"
		+ "    offs = new Int32Array(keys.length); lens = new Int32Array(keys.length); var cur = 0;"
		+ "    for (var i = 0; i < keys.length; i++) {"
		+ "      var k = keys[i], e = parsed[k], o0, l0;"
		+ "      if (Array.isArray(e)) { o0 = e[0] | 0; l0 = e[1] | 0; }"
		+ "      else { o0 = cur; l0 = e | 0; cur += l0; }"
		+ "      offs[i] = o0; lens[i] = l0;"
		+ "      if (k.indexOf('assets/minecraft/') !== 0 || k.indexOf('assets/minecraft/lang/') === 0) { total += l0; }"
		+ "      if (k.indexOf('data/minecraft/structure/') === 0) { structBytes += l0; } else { clientTotal += l0; }"
		+ "    }"
		+ "  }"
		+ "  var allocTotal = total + extraServerTotal;"
		+ "  if (extraOverride) {"
		+ "    for (var oj = 0; oj < keys.length; oj++) {"
		+ "      var ok = keys[oj];"
		+ "      if (extraOverride[ok] && (ok.indexOf('assets/minecraft/') !== 0 || ok.indexOf('assets/minecraft/lang/') === 0)) { allocTotal -= lens[oj]; }"
		+ "    }"
		+ "  }"
		+ "  var compact = new Uint8Array(allocTotal), pos = 0;"
		+ "  for (var j = 0; j < keys.length; j++) {"
		+ "    var k2 = keys[j];"
		+ "    if ((k2.indexOf('assets/minecraft/') !== 0 || k2.indexOf('assets/minecraft/lang/') === 0) && !(extraOverride && extraOverride[k2])) {"
		+ "      var off = offs[j], len = lens[j];"
		+ "      compact.set(raw.subarray(off, off + len), pos);"
		+ "      outIdx[k2] = len;"
		+ "      pos += len;"
		+ "    }"
		+ "  }"
		+ "  if (extraServerKeys) {"
		+ "    for (var ej = 0; ej < extraServerKeys.length; ej++) {"
		+ "      var ek2 = extraServerKeys[ej], eo2 = extraServerOffs[ej], el2 = extraServerLens[ej];"
		+ "      compact.set(extraRaw.subarray(eo2, eo2 + el2), pos);"
		+ "      outIdx[ek2] = el2;"
		+ "      pos += el2;"
		+ "    }"
		+ "  }"
		+ "  serverAssets = compact; serverIndex = outIdx; transfer.push(compact.buffer);"
		+ "} catch (e) {"
		+ "  parsed = null; keys = null;"
		+ "  if (extraServerKeys) {"
		+ "    var exFb = new Uint8Array(extraServerTotal), exFbIdx = {}, exPos = 0;"
		+ "    for (var ef = 0; ef < extraServerKeys.length; ef++) {"
		+ "      var ekf = extraServerKeys[ef], eof = extraServerOffs[ef], elf = extraServerLens[ef];"
		+ "      exFb.set(extraRaw.subarray(eof, eof + elf), exPos); exFbIdx[ekf] = elf; exPos += elf;"
		+ "    }"
		+ "    serverExtraAssets = exFb; serverExtraIndex = exFbIdx; transfer.push(exFb.buffer);"
		+ "  }"
		+ "}"
		+ "var blob = new Blob([source], {type: 'text/javascript'});"
		+ "var url = URL.createObjectURL(blob);"
		+ "var w; try { w = new Worker(url); } catch(e) { URL.revokeObjectURL(url); throw e; }"
		+ "w.__minecraftSourceUrl = url;"
		+ "try { w.postMessage({__minecraftWorkerAssets: true, index: serverIndex, assets: serverAssets,"
		+ "  extraIndex: serverExtraIndex, extraAssets: serverExtraAssets,"
		+ "  serverRuntime: serverRuntime, engineData: engineData, serverWasm: serverWasm,"
		+ "  genRuntime: genRuntime || null, genWasm: genWasm || null}, transfer);"
		+ "} catch(e) { w.terminate(); URL.revokeObjectURL(url); throw e; }"
		+ "globalThis.__minecraftWorkerGenRuntime = undefined;"
		+ "globalThis.__minecraftWorkerGenWasm = undefined;"
		+ "globalThis.__minecraftWorkerAssetsRaw = undefined;"
		+ "globalThis.__minecraftWorkerAssetsIndex = undefined;"
		+ "globalThis.__minecraftWorkerExtraAssetsRaw = undefined;"
		+ "globalThis.__minecraftWorkerExtraAssetsIndex = undefined;"
		+ "globalThis.__minecraftWorkerServerRuntime = undefined;"
		+ "globalThis.__minecraftWorkerServerWasm = undefined;"
		+ "if (parsed && keys && structBytes > 8 * 1024 * 1024 && globalThis.__minecraftAssetsBinRaw === raw) {"
		+ "  try {"
		+ "    var canInPlace = !globalThis.__minecraftPendingAssetsCache && !/[?&]profile=/.test(location.search || '') && raw.byteOffset === 0 && raw.buffer && typeof raw.buffer.transfer === 'function';"
		+ "    if (canInPlace) {"
		+ "      var prevEnd = 0;"
		+ "      for (var mi = 0; mi < keys.length; mi++) {"
		+ "        if (keys[mi].indexOf('data/minecraft/structure/') !== 0) {"
		+ "          var mo = offs[mi], ml = lens[mi];"
		+ "          if (mo < prevEnd) { canInPlace = false; break; }"
		+ "          prevEnd = mo + ml;"
		+ "        }"
		+ "      }"
		+ "    }"
		+ "    var cIdx = {}, cPos = 0, cBin;"
		+ "    if (canInPlace) {"
		+ "      for (var ci = 0; ci < keys.length; ci++) {"
		+ "        var ck = keys[ci];"
		+ "        if (ck.indexOf('data/minecraft/structure/') !== 0) {"
		+ "          var cOff = offs[ci], cLen = lens[ci];"
		+ "          if (cOff !== cPos && cLen > 0) { raw.copyWithin(cPos, cOff, cOff + cLen); }"
		+ "          cIdx[ck] = cLen;"
		+ "          cPos += cLen;"
		+ "        }"
		+ "      }"
		+ "      cBin = new Uint8Array(raw.buffer.transfer(cPos));"
		+ "    } else {"
		+ "      cBin = new Uint8Array(clientTotal);"
		+ "      for (var ci2 = 0; ci2 < keys.length; ci2++) {"
		+ "        var ck2 = keys[ci2];"
		+ "        if (ck2.indexOf('data/minecraft/structure/') !== 0) {"
		+ "          var cOff2 = offs[ci2], cLen2 = lens[ci2];"
		+ "          cBin.set(raw.subarray(cOff2, cOff2 + cLen2), cPos);"
		+ "          cIdx[ck2] = cLen2;"
		+ "          cPos += cLen2;"
		+ "        }"
		+ "      }"
		+ "    }"
		+ "    raw = null;"
		+ "    globalThis.__minecraftAssetsBinRaw = cBin;"
		+ "    globalThis.__minecraftAssetsIndex = cIdx;"
		+ "    globalThis.__minecraftParsedAssetsIndex = undefined;"
		+ "  } catch (e2) {}"
		+ "}"
		+ "return w;")
	public static native JSObject spawnWithEmbeddedAssets(String source);

	@JSBody(script = "return typeof (globalThis.__minecraftWorkerAssetsIndex || globalThis.__minecraftAssetsIndex) !== 'undefined'"
		+ " && !!(globalThis.__minecraftWorkerAssetsRaw || globalThis.__minecraftAssetsBinRaw);")
	public static native boolean embeddedAssetsAvailable();

	@JSBody(params = {"js"}, script =
		"return URL.createObjectURL(new Blob([js], {type: 'text/javascript'}));")
	public static native String blobUrl(String js);

	private static final int IPC_STAGE_MAX_RETAIN = 262_144;
	private static long ipcStagePtr;
	private static int ipcStageCap;

	private static void copyBytesToLinear(final byte[] src, final int srcOff, final long dstPtr, final int len) {
		int i = 0;
		int limit8 = len & ~7;
		long p = dstPtr;
		while (i < limit8) {
			int idx = srcOff + i;
			long lo = ((long)(src[idx] & 0xFF))
				| (((long)(src[idx + 1] & 0xFF)) << 8)
				| (((long)(src[idx + 2] & 0xFF)) << 16)
				| (((long)(src[idx + 3] & 0xFF)) << 24);
			long hi = ((long)(src[idx + 4] & 0xFF))
				| (((long)(src[idx + 5] & 0xFF)) << 8)
				| (((long)(src[idx + 6] & 0xFF)) << 16)
				| (((long)(src[idx + 7] & 0xFF)) << 24);
			org.lwjgl.system.MemoryUtil.memPutLong(p, lo | (hi << 32));
			p += 8L;
			i += 8;
		}
		if ((len - i) >= 4) {
			int idx = srcOff + i;
			int word = (src[idx] & 0xFF)
				| ((src[idx + 1] & 0xFF) << 8)
				| ((src[idx + 2] & 0xFF) << 16)
				| ((src[idx + 3] & 0xFF) << 24);
			org.lwjgl.system.MemoryUtil.memPutInt(p, word);
			p += 4L;
			i += 4;
		}
		while (i < len) {
			org.lwjgl.system.MemoryUtil.memPutByte(p, src[srcOff + i]);
			p += 1L;
			i++;
		}
	}

	public static Int8Array copySliceToInt8(final byte[] data, final int offset, final int length) {
		if (length <= 0) {
			return Int8Array.create(0);
		}
		if (offset == 0 && length == data.length) {
			return Int8Array.copyFromJavaArray(data);
		}
		if (org.lwjgl.system.MemoryUtil.LINEAR && hasTeavmMemory()) {
			boolean temp = length > IPC_STAGE_MAX_RETAIN;
			long ptr;
			if (temp) {
				ptr = org.lwjgl.system.MemoryUtil.nmemAlloc(length);
			} else {
				if (ipcStagePtr == org.lwjgl.system.MemoryUtil.NULL || ipcStageCap < length) {
					if (ipcStagePtr != org.lwjgl.system.MemoryUtil.NULL) {
						org.lwjgl.system.MemoryUtil.nmemFree(ipcStagePtr);
					}
					int cap = ipcStageCap > 0 ? ipcStageCap : 4096;
					while (cap < length) {
						cap <<= 1;
					}
					if (cap > IPC_STAGE_MAX_RETAIN) {
						cap = IPC_STAGE_MAX_RETAIN;
					}
					ipcStagePtr = org.lwjgl.system.MemoryUtil.nmemAlloc(cap);
					ipcStageCap = cap;
				}
				ptr = ipcStagePtr;
			}
			try {
				copyBytesToLinear(data, offset, ptr, length);
				return sliceLinearToInt8((int)ptr, length);
			} finally {
				if (temp) {
					org.lwjgl.system.MemoryUtil.nmemFree(ptr);
				}
			}
		}
		byte[] trimmed = new byte[length];
		System.arraycopy(data, offset, trimmed, 0, length);
		return Int8Array.copyFromJavaArray(trimmed);
	}

	@JSBody(script = "return !!(globalThis.__teavmMemory && globalThis.__teavmMemory.buffer);")
	private static native boolean hasTeavmMemory();

	@JSBody(params = {"ptr", "len"}, script =
		"var out = new Int8Array(len | 0);"
		+ "out.set(new Int8Array(globalThis.__teavmMemory.buffer, ptr >>> 0, len | 0));"
		+ "return out;")
	private static native Int8Array sliceLinearToInt8(int ptr, int len);

	public static void send(final JSObject worker, final String channel, final byte[] data) {
		postTransfer(worker, channel, Int8Array.copyFromJavaArray(data));
	}

	public static void send(final JSObject worker, final String channel, final byte[] data, final int offset, final int length) {
		postTransfer(worker, channel, copySliceToInt8(data, offset, length));
	}

	@JSBody(params = {"worker", "ch", "view"}, script =
		"worker.postMessage({ch: ch, dat: view.buffer}, [view.buffer]);")
	private static native void postTransfer(JSObject worker, String ch, Int8Array view);

	public static void receive(final JSObject worker, final WebWorkerInbox inbox) {
		attach(worker, dispatcher(inbox));
	}

	@JSBody(params = {"worker", "handler"}, script =
		"worker.onmessage = function(e) {"
		+ "  var d = e.data;"
		+ "  if (!d) { return; }"
		+ "  if (d.__minecraftNeedStructures) { if (worker.__minecraftDeliverStructures) { worker.__minecraftDeliverStructures(); } return; }"
		+ "  if (!d.ch) {"
		+ "    if (d.__webcraftModFailure && window.MinecraftWeb && window.MinecraftWeb.modFailure) {"
		+ "      window.MinecraftWeb.modFailure(d.__webcraftModFailure);"
		+ "    }"
		+ "    return;"
		+ "  }"
		+ "  handler(d.ch, d.dat);"
		+ "};")
	private static native void attach(JSObject worker, Handler handler);

	@JSBody(params = {"worker"}, script =
		"try { worker.onmessage = null; worker.onerror = null; worker.onmessageerror = null; } catch(e) {}"
		+ "worker.terminate();"
		+ "if (worker.__minecraftSourceUrl) { URL.revokeObjectURL(worker.__minecraftSourceUrl); delete worker.__minecraftSourceUrl; }")
	public static native void terminate(JSObject worker);

	public static void onError(final JSObject worker, final Runnable onError) {
		attachError(worker, onError::run);
	}

	@JSBody(params = {"worker", "handler"}, script =
		"worker.onerror = function(e) { if (e && e.preventDefault) { e.preventDefault(); } handler(); };"
		+ "worker.onmessageerror = function() { handler(); };")
	private static native void attachError(JSObject worker, ErrorHandler handler);

	@JSFunctor
	private interface ErrorHandler extends JSObject {
		void run();
	}

	public static void selfSend(final String channel, final byte[] data) {
		selfPostTransfer(channel, Int8Array.copyFromJavaArray(data));
	}

	public static void selfSend(final String channel, final byte[] data, final int offset, final int length) {
		selfPostTransfer(channel, copySliceToInt8(data, offset, length));
	}

	@JSBody(params = {"ch", "view"}, script =
		"self.postMessage({ch: ch, dat: view.buffer}, [view.buffer]);")
	private static native void selfPostTransfer(String ch, Int8Array view);

	public static void selfReceive(final WebWorkerInbox inbox) {
		selfAttach(dispatcher(inbox));
	}

	@JSBody(params = {"handler"}, script =
		"self.onmessage = function(e) {"
		+ "  var d = e.data;"
		+ "  if (!d || !d.ch) { return; }"
		+ "  handler(d.ch, d.dat);"
		+ "};")
	private static native void selfAttach(Handler handler);

	@JSBody(script = "return typeof window === 'undefined' && typeof self !== 'undefined';")
	public static native boolean inWorker();

	private static Handler dispatcher(final WebWorkerInbox inbox) {
		return (channel, data) -> {
			if (channel != null && data != null) {
				if (CH_PACKET_BATCH.equals(channel)) {
					inbox.offerBatch(CH_PACKET, asInt8(data).copyToJavaArray());
				} else {
					inbox.offer(channel, asInt8(data).copyToJavaArray());
				}
			}
		};
	}

	@JSFunctor
	private interface Handler extends JSObject {
		void message(String channel, JSObject data);
	}

	@JSBody(params = {"data"}, script = "return new Int8Array(data);")
	private static native Int8Array asInt8(JSObject data);

	private static String quote(final String s) {
		StringBuilder out = new StringBuilder(s.length() + 2).append('"');
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '"' || c == '\\') {
				out.append('\\');
			}
			out.append(c);
		}
		return out.append('"').toString();
	}
}
