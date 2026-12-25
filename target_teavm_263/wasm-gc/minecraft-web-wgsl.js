// minecraft-web by chiikabu (https://github.com/chiikabu)
(function () {
	"use strict";
	var g = typeof window !== "undefined" ? window : (typeof globalThis !== "undefined" ? globalThis : this);
	if (g.__mcwgsl) { return; }

	var isLowEndHost = (function () {
		try {
			if (g && typeof g.__minecraftWebWeakGpu === "function" && g.__minecraftWebWeakGpu()) { return true; }
			var nav = typeof navigator !== "undefined" ? navigator : null;
			if (!nav) { return false; }
			if (/\bCrOS\b/i.test(String(nav.userAgent || ""))) { return true; }
			if (typeof nav.deviceMemory === "number" && nav.deviceMemory > 0 && nav.deviceMemory <= 4) { return true; }
			if (typeof nav.hardwareConcurrency === "number" && nav.hardwareConcurrency > 0 && nav.hardwareConcurrency <= 4) { return true; }
		} catch (eLow) {}
		return false;
	})();
	var WORKER_COUNT = isLowEndHost ? 1 : 2;
	var DEFAULT_WASM_PATH = "wasm-gc/minecraft_web_wgsl.wasm";
	var MAX_WASM_HEAP_BYTES = (isLowEndHost ? 16 : 24) * 1024 * 1024;
	var IDLE_RELEASE_MS = 20000;
	var idleReleaseTimer = 0;
	var inflightCount = 0;

	var compiledModule = null;
	var compilePromise = null;
	var workerBlobUrl = null;
	var workers = [];
	var mainExports = null;
	var mainMemBuf = null;
	var mainMemU8 = null;
	var mainMemDv = null;
	var mainInPtr = 0;
	var mainInCap = 0;
	var useMainThread = false;
	var initState = 0; // 0 = idle, 1 = loading, 2 = ready
	var pendingReady = [];
	var pendingError = [];
	var nextWorker = 0;
	var nextSeq = 1;
	var inflight = Object.create(null);

	var textEncoder = typeof TextEncoder === "function" ? new TextEncoder() : null;
	var textDecoder = typeof TextDecoder === "function" ? new TextDecoder() : null;

	function encodeUtf8(str) {
		if (textEncoder) { return textEncoder.encode(str); }
		var out = [];
		for (var i = 0; i < str.length; i++) {
			var c = str.charCodeAt(i);
			if (c < 0x80) {
				out.push(c);
			} else if (c < 0x800) {
				out.push(0xC0 | (c >> 6), 0x80 | (c & 0x3F));
			} else if (c >= 0xD800 && c <= 0xDBFF && i + 1 < str.length) {
				var c2 = str.charCodeAt(++i);
				var cp = 0x10000 + (((c & 0x3FF) << 10) | (c2 & 0x3FF));
				out.push(0xF0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3F), 0x80 | ((cp >> 6) & 0x3F), 0x80 | (cp & 0x3F));
			} else {
				out.push(0xE0 | (c >> 12), 0x80 | ((c >> 6) & 0x3F), 0x80 | (c & 0x3F));
			}
		}
		return new Uint8Array(out);
	}

	function decodeUtf8(bytes) {
		if (textDecoder) { return textDecoder.decode(bytes); }
		var out = "";
		var i = 0;
		var n = bytes.length;
		while (i < n) {
			var b0 = bytes[i++];
			if (b0 < 0x80) {
				out += String.fromCharCode(b0);
			} else if ((b0 & 0xE0) === 0xC0 && i < n) {
				out += String.fromCharCode(((b0 & 0x1F) << 6) | (bytes[i++] & 0x3F));
			} else if ((b0 & 0xF0) === 0xE0 && i + 1 < n) {
				out += String.fromCharCode(((b0 & 0x0F) << 12) | ((bytes[i++] & 0x3F) << 6) | (bytes[i++] & 0x3F));
			} else if ((b0 & 0xF8) === 0xF0 && i + 2 < n) {
				var cp = (((b0 & 0x07) << 18) | ((bytes[i++] & 0x3F) << 12) | ((bytes[i++] & 0x3F) << 6) | (bytes[i++] & 0x3F)) - 0x10000;
				out += String.fromCharCode(0xD800 + (cp >> 10), 0xDC00 + (cp & 0x3FF));
			}
		}
		return out;
	}

	function decodeBase64ToBytes(b64) {
		var bin = atob(b64);
		var arr = new Uint8Array(bin.length);
		for (var i = 0; i < bin.length; i++) {
			arr[i] = bin.charCodeAt(i) & 0xFF;
		}
		return arr;
	}

	function errorJson(msg) {
		return JSON.stringify({ ok: false, error: String(msg || "WGSL translator error") });
	}

	function invokeSafe(fn, a, b) {
		if (typeof fn !== "function") { return; }
		try {
			fn(a, b);
		} catch (e) {
			if (typeof console !== "undefined" && console.error) {
				console.error("[minecraft-web] __mcwgsl callback error:", e);
			}
		}
	}

	function flushWaiters(ok, errMsg) {
		var okList = pendingReady;
		var errList = pendingError;
		pendingReady = [];
		pendingError = [];
		var i;
		if (ok) {
			for (i = 0; i < okList.length; i++) { invokeSafe(okList[i]); }
			if (inflightCount === 0) { scheduleIdleRelease(); }
		} else {
			for (i = 0; i < errList.length; i++) { invokeSafe(errList[i], errMsg); }
		}
	}

	function workerScriptSource() {
		return [
			"\"use strict\";",
			"var MAX_HEAP = " + MAX_WASM_HEAP_BYTES + ";",
			"var wasmMod = null;",
			"var ex = null;",
			"var memBuf = null;",
			"var memU8 = null;",
			"var memDv = null;",
			"var inPtr = 0;",
			"var inCap = 0;",
			"var enc = new TextEncoder();",
			"var dec = new TextDecoder();",
			"var hasEncodeInto = typeof enc.encodeInto === \"function\";",
			"function resetInst() {",
			"  ex = null; memBuf = null; memU8 = null; memDv = null; inPtr = 0; inCap = 0;",
			"}",
			"function initInst() {",
			"  resetInst();",
			"  ex = new WebAssembly.Instance(wasmMod, {}).exports;",
			"}",
			"function syncMem() {",
			"  var b = ex.memory.buffer;",
			"  if (b !== memBuf) { memBuf = b; memU8 = new Uint8Array(b); memDv = new DataView(b); }",
			"}",
			"function ensureIn(need) {",
			"  if (need < 16) { need = 16; }",
			"  if (inPtr && inCap >= need) { return; }",
			"  if (inPtr) { ex.mcw_free(inPtr, inCap); inPtr = 0; inCap = 0; }",
			"  var cap = (need + 4095) & ~4095;",
			"  inPtr = ex.mcw_alloc(cap);",
			"  inCap = cap;",
			"}",
			"function runTranslate(vs, fs) {",
			"  if (!ex) { initInst(); }",
			"  var s1 = vs || \"\", s2 = fs || \"\";",
			"  var vaLen, fbLen, pa, pb;",
			"  if (hasEncodeInto) {",
			"    var maxNeed = (s1.length + s2.length) * 3 + 16;",
			"    ensureIn(maxNeed);",
			"    syncMem();",
			"    pa = inPtr;",
			"    var r1 = enc.encodeInto(s1, memU8.subarray(pa, pa + s1.length * 3 + 4));",
			"    vaLen = r1.written;",
			"    pb = pa + vaLen;",
			"    var r2 = enc.encodeInto(s2, memU8.subarray(pb, pb + s2.length * 3 + 4));",
			"    fbLen = r2.written;",
			"  } else {",
			"    var va = enc.encode(s1), fb = enc.encode(s2);",
			"    vaLen = va.length; fbLen = fb.length;",
			"    ensureIn(vaLen + fbLen);",
			"    syncMem();",
			"    pa = inPtr; pb = pa + vaLen;",
			"    memU8.set(va, pa); memU8.set(fb, pb);",
			"  }",
			"  var r = ex.mcw_translate(2, pa, vaLen, pb, fbLen);",
			"  syncMem();",
			"  var len = memDv.getUint32(r, true);",
			"  var json = dec.decode(memU8.subarray(r + 4, r + 4 + len));",
			"  ex.mcw_free_result(r);",
			"  if (ex.memory.buffer.byteLength > MAX_HEAP) { resetInst(); }",
			"  return json;",
			"}",
			"self.onmessage = function (ev) {",
			"  var d = ev.data;",
			"  if (!d) { return; }",
			"  if (d.type === \"init\") {",
			"    try {",
			"      wasmMod = d.module;",
			"      initInst();",
			"      self.postMessage({ type: \"ready\" });",
			"    } catch (err) {",
			"      self.postMessage({ type: \"initError\", error: String(err) });",
			"    }",
			"    return;",
			"  }",
			"  if (d.type === \"translate\") {",
			"    var json;",
			"    try {",
			"      json = runTranslate(d.vs, d.fs);",
			"    } catch (err) {",
			"      resetInst();",
			"      try { initInst(); } catch (e2) {}",
			"      json = JSON.stringify({ ok: false, error: \"translator trapped: \" + String(err) });",
			"    }",
			"    self.postMessage({ type: \"result\", seq: d.seq, json: json });",
			"  }",
			"};"
		].join("\n");
	}

	function resetMainInstance() {
		mainExports = null;
		mainMemBuf = null;
		mainMemU8 = null;
		mainMemDv = null;
		mainInPtr = 0;
		mainInCap = 0;
	}

	function syncMainMem() {
		var b = mainExports.memory.buffer;
		if (b !== mainMemBuf) {
			mainMemBuf = b;
			mainMemU8 = new Uint8Array(b);
			mainMemDv = new DataView(b);
		}
	}

	function ensureMainIn(need) {
		if (need < 16) { need = 16; }
		if (mainInPtr && mainInCap >= need) { return; }
		if (mainInPtr) {
			mainExports.mcw_free(mainInPtr, mainInCap);
			mainInPtr = 0;
			mainInCap = 0;
		}
		var cap = (need + 4095) & ~4095;
		mainInPtr = mainExports.mcw_alloc(cap);
		mainInCap = cap;
	}

	function ensureMainExportsSync() {
		if (mainExports) { return null; }
		if (!compiledModule) {
			var embedded = g.__minecraftWgslTranslatorBytes;
			if (embedded) {
				try {
					var raw = null;
					if (embedded instanceof Uint8Array) { raw = embedded; }
					else if (embedded instanceof ArrayBuffer) { raw = new Uint8Array(embedded); }
					else if (typeof embedded === "string") { raw = decodeBase64ToBytes(embedded); }
					if (raw && raw.byteLength > 0) {
						compiledModule = new WebAssembly.Module(raw);
						g.__minecraftWgslTranslatorBytes = null;
					}
				} catch (eEmb) {
					return "WGSL WASM compile failed: " + String(eEmb);
				}
			}
		}
		if (!compiledModule) {
			try {
				if (typeof XMLHttpRequest === "function") {
					var xhr = new XMLHttpRequest();
					xhr.open("GET", resolveWasmUrl(), false);
					if (typeof xhr.overrideMimeType === "function") {
						xhr.overrideMimeType("text/plain; charset=x-user-defined");
					}
					xhr.send(null);
					if (xhr.status === 200 || xhr.status === 0) {
						var txt = xhr.responseText || "";
						var len = txt.length;
						if (len > 0) {
							var buf = new Uint8Array(len);
							for (var i = 0; i < len; i++) { buf[i] = txt.charCodeAt(i) & 0xFF; }
							compiledModule = new WebAssembly.Module(buf);
						}
					}
				}
			} catch (eXhr) {
				return "WGSL WASM sync load failed: " + String(eXhr);
			}
		}
		if (!compiledModule) {
			return "WGSL WASM module unavailable";
		}
		try {
			mainExports = new WebAssembly.Instance(compiledModule, {}).exports;
			return null;
		} catch (eInst) {
			resetMainInstance();
			return "WGSL WASM instantiate failed: " + String(eInst);
		}
	}

	function translateGlsl450Sync(isFragment, glslSource) {
		var err = ensureMainExportsSync();
		if (err) { return errorJson(err); }
		try {
			var src = typeof glslSource === "string" ? glslSource : String(glslSource || "");
			var srcLen, pa;
			if (textEncoder && typeof textEncoder.encodeInto === "function") {
				var maxNeed = src.length * 3 + 16;
				ensureMainIn(maxNeed);
				syncMainMem();
				pa = mainInPtr;
				srcLen = textEncoder.encodeInto(src, mainMemU8.subarray(pa, pa + src.length * 3 + 4)).written;
			} else {
				var bytes = encodeUtf8(src);
				srcLen = bytes.length;
				ensureMainIn(srcLen);
				syncMainMem();
				pa = mainInPtr;
				mainMemU8.set(bytes, pa);
			}
			var r = mainExports.mcw_translate(isFragment ? 1 : 0, pa, srcLen, 0, 0);
			syncMainMem();
			var len = mainMemDv.getUint32(r, true);
			var json = decodeUtf8(mainMemU8.subarray(r + 4, r + 4 + len));
			mainExports.mcw_free_result(r);
			if (isFragment && json.indexOf("derivative_uniformity") < 0) {
				try {
					var parsed = JSON.parse(json);
					if (parsed && parsed.ok && parsed.stage && typeof parsed.stage.wgsl === "string") {
						parsed.stage.wgsl = "diagnostic(off, derivative_uniformity);\n" + parsed.stage.wgsl;
						json = JSON.stringify(parsed);
					}
				} catch (eDiag) {}
			}
			if (mainExports.memory.buffer.byteLength > MAX_WASM_HEAP_BYTES) {
				resetMainInstance();
			}
			return json;
		} catch (ex) {
			resetMainInstance();
			try { mainExports = new WebAssembly.Instance(compiledModule, {}).exports; } catch (e2) {}
			return errorJson("translator trapped: " + String(ex));
		}
	}

	function preloadModule() {
		if (compiledModule || compilePromise) { return; }
		try {
			var p = compileWasmModule();
			if (p && typeof p.catch === "function") {
				p.catch(function () {});
			}
		} catch (e) {}
	}

	function runMainThread(vs, fs) {
		if (!mainExports) {
			mainExports = new WebAssembly.Instance(compiledModule, {}).exports;
		}
		try {
			var s1 = vs || "", s2 = fs || "";
			var vaLen, fbLen, pa, pb;
			if (textEncoder && typeof textEncoder.encodeInto === "function") {
				var maxNeed = (s1.length + s2.length) * 3 + 16;
				ensureMainIn(maxNeed);
				syncMainMem();
				pa = mainInPtr;
				var r1 = textEncoder.encodeInto(s1, mainMemU8.subarray(pa, pa + s1.length * 3 + 4));
				vaLen = r1.written;
				pb = pa + vaLen;
				var r2 = textEncoder.encodeInto(s2, mainMemU8.subarray(pb, pb + s2.length * 3 + 4));
				fbLen = r2.written;
			} else {
				var va = encodeUtf8(s1);
				var fb = encodeUtf8(s2);
				vaLen = va.length;
				fbLen = fb.length;
				ensureMainIn(vaLen + fbLen);
				syncMainMem();
				pa = mainInPtr;
				pb = pa + vaLen;
				mainMemU8.set(va, pa);
				mainMemU8.set(fb, pb);
			}
			var r = mainExports.mcw_translate(2, pa, vaLen, pb, fbLen);
			syncMainMem();
			var len = mainMemDv.getUint32(r, true);
			var json = decodeUtf8(mainMemU8.subarray(r + 4, r + 4 + len));
			mainExports.mcw_free_result(r);
			if (mainExports.memory.buffer.byteLength > MAX_WASM_HEAP_BYTES) {
				resetMainInstance();
			}
			return json;
		} catch (err) {
			resetMainInstance();
			try { mainExports = new WebAssembly.Instance(compiledModule, {}).exports; } catch (e2) {}
			return errorJson("translator trapped: " + String(err));
		}
	}

	function resolveWasmUrl() {
		var rel = g.__minecraftWgslTranslatorUrl || DEFAULT_WASM_PATH;
		try {
			if (typeof URL === "function" && typeof location !== "undefined" && location.href) {
				return new URL(rel, location.href).href;
			}
		} catch (e) {}
		return rel;
	}

	function compileWasmModule() {
		if (compiledModule) {
			return Promise.resolve(compiledModule);
		}
		if (compilePromise) {
			return compilePromise;
		}
		if (typeof WebAssembly !== "object" || typeof WebAssembly.compile !== "function") {
			return Promise.reject(new Error("WebAssembly is unavailable"));
		}

		var embedded = g.__minecraftWgslTranslatorBytes;
		if (embedded) {
			try {
				var raw = null;
				if (embedded instanceof Uint8Array) {
					raw = embedded;
				} else if (embedded instanceof ArrayBuffer) {
					raw = new Uint8Array(embedded);
				} else if (typeof embedded === "string") {
					raw = decodeBase64ToBytes(embedded);
				}
				if (raw && raw.byteLength > 0) {
					compilePromise = WebAssembly.compile(raw).then(function (mod) {
						compiledModule = mod;
						compilePromise = null;
						g.__minecraftWgslTranslatorBytes = null;
						return mod;
					}, function (err) {
						compilePromise = null;
						throw err;
					});
					return compilePromise;
				}
			} catch (e) {
				return Promise.reject(e);
			}
		}

		if (typeof fetch !== "function") {
			return Promise.reject(new Error("fetch is unavailable to load " + DEFAULT_WASM_PATH));
		}

		var url = resolveWasmUrl();
		function fetchModule() {
			return fetch(url).then(function (resp) {
				if (!resp || !resp.ok) {
					throw new Error("Failed to fetch " + url + " (HTTP " + (resp ? resp.status : "?") + ")");
				}
				return resp;
			});
		}
		function compileBytes(resp) {
			return resp.arrayBuffer().then(function (buf) { return WebAssembly.compile(buf); });
		}
		compilePromise = fetchModule().then(function (resp) {
			if (typeof WebAssembly.compileStreaming !== "function") { return compileBytes(resp); }
			return WebAssembly.compileStreaming(resp).catch(function () {
				return fetchModule().then(compileBytes);
			});
		}).then(function (mod) {
			compiledModule = mod;
			compilePromise = null;
			return mod;
		}, function (err) {
			compilePromise = null;
			throw err;
		});
		return compilePromise;
	}

	function clearIdleReleaseTimer() {
		if (idleReleaseTimer) {
			clearTimeout(idleReleaseTimer);
			idleReleaseTimer = 0;
		}
	}

	function scheduleIdleRelease() {
		clearIdleReleaseTimer();
		if (inflightCount > 0 || typeof setTimeout !== "function") { return; }
		idleReleaseTimer = setTimeout(function () {
			idleReleaseTimer = 0;
			if (inflightCount > 0) { return; }
			destroyWorkersOnly();
			resetMainInstance();
			useMainThread = false;
			if (initState === 2) { initState = 0; }
		}, IDLE_RELEASE_MS);
		if (idleReleaseTimer && typeof idleReleaseTimer.unref === "function") {
			idleReleaseTimer.unref();
		}
	}

	function destroyWorkersOnly() {
		for (var i = 0; i < workers.length; i++) {
			var slot = workers[i];
			if (slot && slot.w) {
				try { slot.w.onmessage = null; } catch (e1) {}
				try { slot.w.onerror = null; } catch (e2) {}
				try { slot.w.terminate(); } catch (e3) {}
			}
		}
		workers = [];
		nextWorker = 0;
		if (workerBlobUrl) {
			try { URL.revokeObjectURL(workerBlobUrl); } catch (e4) {}
			workerBlobUrl = null;
		}
	}

	function activateMainThreadFallback() {
		destroyWorkersOnly();
		resetMainInstance();
		useMainThread = true;
		try {
			mainExports = new WebAssembly.Instance(compiledModule, {}).exports;
			initState = 2;
			flushWaiters(true);
		} catch (err) {
			resetMainInstance();
			useMainThread = false;
			initState = 0;
			flushWaiters(false, "WGSL WASM instantiation failed: " + String(err));
		}
	}

	function pickHealthyWorker() {
		var count = workers.length;
		if (!count) { return null; }
		for (var i = 0; i < count; i++) {
			var idx = (nextWorker + i) % count;
			var slot = workers[idx];
			if (slot && slot.ready && !slot.dead) {
				nextWorker = (idx + 1) % count;
				return slot;
			}
		}
		return null;
	}

	function dispatchJob(job) {
		var slot = useMainThread ? null : pickHealthyWorker();
		if (slot) {
			job.slot = slot;
			try {
				slot.w.postMessage({ type: "translate", seq: job.seq, vs: job.vs, fs: job.fs });
			} catch (e) {
				handleWorkerFailure(slot, String(e));
			}
			return;
		}
		setTimeout(function () {
			if (!inflight[job.seq]) { return; }
			delete inflight[job.seq];
			if (inflightCount > 0) { inflightCount--; }
			var json;
			if (!compiledModule) {
				json = errorJson("WGSL translator not initialized");
			} else {
				json = runMainThread(job.vs, job.fs);
			}
			job.vs = null;
			job.fs = null;
			if (inflightCount === 0) { scheduleIdleRelease(); }
			invokeSafe(job.cb, job.id, json);
		}, 0);
	}

	function handleWorkerFailure(slot, errMsg) {
		if (slot.dead) { return; }
		slot.dead = true;
		slot.ready = false;
		if (slot.w) {
			try { slot.w.onmessage = null; } catch (e0) {}
			try { slot.w.onerror = null; } catch (e1) {}
			try { slot.w.terminate(); } catch (e2) {}
		}

		var seqKeys = Object.keys(inflight);
		for (var i = 0; i < seqKeys.length; i++) {
			var job = inflight[seqKeys[i]];
			if (job && job.slot === slot) {
				job.slot = null;
				dispatchJob(job);
			}
		}

		if (initState === 1) {
			var anyAlive = false;
			var allDone = true;
			for (var j = 0; j < workers.length; j++) {
				if (!workers[j].dead) {
					anyAlive = true;
					if (!workers[j].ready) { allDone = false; }
				}
			}
			if (!anyAlive) {
				activateMainThreadFallback();
			} else if (allDone) {
				if (workerBlobUrl) {
					try { URL.revokeObjectURL(workerBlobUrl); } catch (e3) {}
					workerBlobUrl = null;
				}
				initState = 2;
				flushWaiters(true);
			}
		}
	}

	function spawnWorkers() {
		if (typeof Worker !== "function" || typeof Blob !== "function" || typeof URL === "undefined" || !URL || typeof URL.createObjectURL !== "function") {
			activateMainThreadFallback();
			return;
		}
		destroyWorkersOnly();
		useMainThread = false;
		try {
			workerBlobUrl = URL.createObjectURL(new Blob([workerScriptSource()], { type: "text/javascript" }));
		} catch (e) {
			activateMainThreadFallback();
			return;
		}

		var count = WORKER_COUNT;
		var readyCount = 0;
		for (var i = 0; i < count; i++) {
			(function () {
				var slot = { w: null, ready: false, dead: false };
				try {
					slot.w = new Worker(workerBlobUrl);
				} catch (e) {
					slot.dead = true;
					workers.push(slot);
					return;
				}
				slot.w.onmessage = function (ev) {
					var d = ev.data;
					if (!d) { return; }
					if (d.type === "ready") {
						if (slot.dead) { return; }
						slot.ready = true;
						readyCount++;
						if (initState === 1) {
							var allSettled = true;
							for (var k = 0; k < workers.length; k++) {
								if (!workers[k].dead && !workers[k].ready) { allSettled = false; break; }
							}
							if (allSettled && readyCount > 0) {
								if (workerBlobUrl) {
									try { URL.revokeObjectURL(workerBlobUrl); } catch (e3) {}
									workerBlobUrl = null;
								}
								initState = 2;
								flushWaiters(true);
							}
						}
						return;
					}
					if (d.type === "initError") {
						handleWorkerFailure(slot, d.error);
						return;
					}
					if (d.type === "result") {
						var job = inflight[d.seq];
						if (!job) { return; }
						delete inflight[d.seq];
						if (inflightCount > 0) { inflightCount--; }
						if (inflightCount === 0) { scheduleIdleRelease(); }
						invokeSafe(job.cb, job.id, d.json);
					}
				};
				slot.w.onerror = function (ev) {
					handleWorkerFailure(slot, ev && ev.message ? ev.message : "worker error");
				};
				workers.push(slot);
				try {
					slot.w.postMessage({ type: "init", module: compiledModule });
				} catch (e) {
					handleWorkerFailure(slot, String(e));
				}
			})();
		}

		var alive = 0;
		for (var m = 0; m < workers.length; m++) {
			if (!workers[m].dead) { alive++; }
		}
		if (alive === 0) {
			activateMainThreadFallback();
		}
	}

	function isReady() {
		if (initState !== 2 || !compiledModule) { return false; }
		if (useMainThread) { return !!mainExports; }
		for (var i = 0; i < workers.length; i++) {
			if (workers[i] && workers[i].ready && !workers[i].dead) { return true; }
		}
		return false;
	}

	function ensureReady(onReady, onError) {
		if (isReady()) {
			invokeSafe(onReady);
			return;
		}
		if (typeof onReady === "function") { pendingReady.push(onReady); }
		if (typeof onError === "function") { pendingError.push(onError); }
		if (initState === 1) { return; }
		initState = 1;

		compileWasmModule().then(function () {
			if (initState !== 1) { return; }
			spawnWorkers();
		}, function (err) {
			if (initState !== 1) { return; }
			initState = 0;
			flushWaiters(false, String(err && err.message ? err.message : err));
		});
	}

	function translateProgram(id, vsGlsl, fsGlsl, callback) {
		clearIdleReleaseTimer();
		var seq = nextSeq++;
		var job = {
			seq: seq,
			id: id,
			vs: typeof vsGlsl === "string" ? vsGlsl : String(vsGlsl || ""),
			fs: typeof fsGlsl === "string" ? fsGlsl : String(fsGlsl || ""),
			cb: callback,
			slot: null
		};
		inflight[seq] = job;
		inflightCount++;
		if (isReady()) {
			dispatchJob(job);
			return;
		}
		ensureReady(function () {
			if (!inflight[seq]) { return; }
			dispatchJob(job);
		}, function (errMsg) {
			if (!inflight[seq]) { return; }
			delete inflight[seq];
			if (inflightCount > 0) { inflightCount--; }
			if (inflightCount === 0) { scheduleIdleRelease(); }
			invokeSafe(callback, id, errorJson(errMsg));
		});
	}

	function releaseWorkers() {
		clearIdleReleaseTimer();
		inflightCount = 0;
		var seqKeys = Object.keys(inflight);
		for (var i = 0; i < seqKeys.length; i++) {
			var job = inflight[seqKeys[i]];
			delete inflight[seqKeys[i]];
			if (job) {
				job.vs = null;
				job.fs = null;
				invokeSafe(job.cb, job.id, errorJson("WGSL translator workers released"));
			}
		}
		destroyWorkersOnly();
		resetMainInstance();
		useMainThread = false;
		if (initState === 1) {
			initState = 0;
			flushWaiters(false, "WGSL translator workers released");
		} else {
			initState = 0;
		}
	}

	g.__mcwgsl = {
		ready: isReady,
		ensureReady: ensureReady,
		preloadModule: preloadModule,
		translateProgram: translateProgram,
		translateGlsl450Sync: translateGlsl450Sync,
		releaseWorkers: releaseWorkers
	};
})();
