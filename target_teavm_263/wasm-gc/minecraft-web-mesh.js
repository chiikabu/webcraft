// minecraft-web by chiikabu (https://github.com/chiikabu)

(function () {
	"use strict";
	var search = "";
	try { search = location.search || ""; } catch (e) {  }
	var flag = function (name) { return new RegExp("(?:^|[?&])" + name + "(?:[=&]|$)").test(search); };
	var param = function (name) { var m = new RegExp("[?&]" + name + "=([^&]*)").exec(search); return m ? decodeURIComponent(m[1]) : null; };
	if (flag("nomeshworker") || typeof Worker !== "function") { return; }

	var CAP_ACTIVE = 1, CAP_VERIFY = 2, CAP_AO = 4, NEED_MASK = 0x3FFFFF00;
	var NEED_NAMES = { 8: "non-cube model", 9: "tint", 10: "partial occlusion shape", 11: "fluid", 12: "translucent", 13: "random offset",
		14: "custom model seed", 15: "cutout", 17: "dynamic-shape neighbour (smooth light)", 29: "off-grid occlusion shape", 30: "unsupported block" };
	var verify = flag("meshverify");
	var capMask = -1;
	var capsParam = param("meshcaps");
	if (capsParam === "cube") { capMask = 0; } else if (capsParam) { capMask = parseInt(capsParam, 16) | 0; }
	var nav = typeof navigator !== "undefined" ? navigator : null;
	var cores = Math.max(1, Number(nav && nav.hardwareConcurrency) || 4);
	var memGb = Number(nav && nav.deviceMemory) || 8;
	var isCrOS = !!(nav && /\bCrOS\b/.test(nav.userAgent || ""));
	var lowEnd = cores <= 4 || memGb <= 4 || isCrOS;
	var defaultMeshWorkers = lowEnd ? 1 : Math.min(4, Math.max(1, Math.floor((cores - 2) / 2)));
	var workerCount = Math.max(1, Math.min(12, parseInt(param("meshworkers") || String(defaultMeshWorkers), 10) || defaultMeshWorkers));
	var defaultMaxInflight = Math.max(10, workerCount * 4);
	var maxInflight = Math.max(1, parseInt(param("meshinflight") || String(defaultMaxInflight), 10) || defaultMaxInflight);
	var killAfter = parseInt(param("meshkillafter") || "0", 10) || 0;

	var workers = [], resBufs = [], resLens = [], resHead = 0, jobs = new Map(), references = new Map(), names = new Map();
	var queuedBytes = 0, MAX_QUEUED_BYTES = (lowEnd ? 16 : 32) * 1024 * 1024;
	var bufPool = [], MAX_POOL = lowEnd ? Math.min(8, maxInflight) : Math.max(16, maxInflight * 2), MIN_POOL_BYTES = 4096, MAX_POOL_BYTES = lowEnd ? 196608 : 524288;
	var cachedMem = null, cachedMemU8 = null, cachedMemI32 = null;
	var kernelCaps = 0, kernelCapsHalo2 = 0, engineHalo = 20, ready = 0, dead = 0, kernelTags = false;
	var lastTagBuf = null;
	var wasmFallbackEpoch = 0;
	var stats = {
		submitted: 0, jobsPosted: 0, completed: 0, fallback: 0, stale: 0, declined: 0, errors: 0, parkedPeak: 0, resets: 0,
		snapshotMicros: 0, publishMicros: 0, kernelMicros: 0, roundTripMs: 0, resultBytes: 0, jobBytes: 0, defBytes: 0,
		verifyOk: 0, verifyBad: 0, fallbackByNeed: {}, offenders: {}, declineReasons: {}
	};

	function syncMem(memory) {
		if (cachedMem !== memory) {
			cachedMem = memory;
			cachedMemU8 = new Uint8Array(memory);
			cachedMemI32 = new Int32Array(memory);
		}
	}

	function recycleBuf(buf) {
		if (!buf) { return; }
		var n = buf.byteLength;
		if (n < MIN_POOL_BYTES || n > MAX_POOL_BYTES) { return; }
		if (bufPool.length < MAX_POOL) {
			bufPool.push(buf);
			return;
		}
		var minIdx = -1, minSz = n;
		for (var i = 0; i < bufPool.length; i++) {
			var sz = bufPool[i].byteLength;
			if (sz < minSz) { minSz = sz; minIdx = i; }
		}
		if (minIdx >= 0) { bufPool[minIdx] = buf; }
	}

	function acquireBuf(need, lastOutput) {
		// Both kernels write into the input slab when it fits. Otherwise the small
		// input comes back alongside a larger result and can starve it of reuse.
		// Prefer a recycled slab fitting both, but never grow a fresh allocation.
		var target = Math.max(need, lastOutput);
		var bestIdx = -1, bestSize = Infinity, fallbackIdx = -1;
		for (var i = 0; i < bufPool.length; i++) {
			var sz = bufPool[i].byteLength;
			if (sz >= target && sz < bestSize) {
				bestSize = sz;
				bestIdx = i;
				if (sz === target) { break; }
			} else if (bestIdx < 0 && sz >= need && (fallbackIdx < 0 || sz < bufPool[fallbackIdx].byteLength)) {
				fallbackIdx = i;
			}
		}
		if (bestIdx < 0) { bestIdx = fallbackIdx; }
		if (bestIdx >= 0) {
			var got = bufPool[bestIdx];
			var last = bufPool.length - 1;
			if (bestIdx !== last) { bufPool[bestIdx] = bufPool[last]; }
			bufPool.length = last;
			return got;
		}
		var minSlab = lowEnd ? 65536 : 131072;
		var alloc = need <= MAX_POOL_BYTES ? Math.min(MAX_POOL_BYTES, Math.max(minSlab, (need + 32767) & ~32767)) : need;
		return new ArrayBuffer(alloc);
	}

	function acquireLargeBuf(minBytes) {
		var bestIdx = -1, bestSize = 0;
		for (var i = 0; i < bufPool.length; i++) {
			var sz = bufPool[i].byteLength;
			if (sz >= minBytes && sz > bestSize) {
				bestSize = sz;
				bestIdx = i;
			}
		}
		if (bestIdx >= 0) {
			var got = bufPool[bestIdx];
			var last = bufPool.length - 1;
			if (bestIdx !== last) { bufPool[bestIdx] = bufPool[last]; }
			bufPool.length = last;
			return got;
		}
		return null;
	}

	function pushResult(buf, len) {
		queuedBytes += buf.byteLength;
		resBufs.push(buf);
		resLens.push(len);
	}

	function declineResult(jobId, epoch) {
		var out = new ArrayBuffer(64), h = new Int32Array(out);
		h[0] = 2; h[1] = jobId; h[2] = epoch; h[3] = 1;
		return out;
	}

	function onResult(slot, buf, len, ret, poolUsed) {
		if (ret) { recycleBuf(ret); }
		if (poolUsed) { slot.outCredit = Math.max(0, slot.outCredit - 1); }
		var h = new Int32Array(buf, 0, 16), jobId = h[1], job = jobs.get(jobId);
		if (!job || job.epoch !== h[2] || job.slot !== slot) { recycleBuf(buf); return; }
		jobs.delete(jobId);
		slot.inflight = Math.max(0, slot.inflight - 1);
		stats.completed++;
		stats.kernelMicros += h[11];
		stats.roundTripMs += performance.now() - job.t0;
		stats.resultBytes += len;
		if (h[3] !== 0) { stats.declined++; }
		else { slot.lastOutput = len <= MAX_POOL_BYTES ? len : 0; }
		if (job.verify) {
			var ref = references.get(jobId);
			if (ref) {
				references.delete(jobId);
				compare(jobId, job, ref, buf);
				job.bytes = null;
				recycleBuf(buf);
			} else {
				job.result = buf;
				references.set(-jobId, job);
			}
			return;
		}
		pushResult(buf, len);
	}

	function maybeRevokeWorkerUrl() {
		if (ready + dead >= workerCount && typeof window !== "undefined" && window.__minecraftWebMeshWorkerUrl) {
			var u = window.__minecraftWebMeshWorkerUrl;
			window.__minecraftWebMeshWorkerUrl = null;
			if (typeof u === "string" && u.indexOf("blob:") === 0) {
				try { URL.revokeObjectURL(u); } catch (e) {}
			}
		}
	}

	function start(index) {
		var slot = { w: null, inflight: 0, outCredit: 0, lastOutput: 0, ready: false, dead: false, sendNames: verify && index === 0 };
		try {
			var meshWorkerPath = (typeof window !== "undefined" && typeof window.__minecraftAssetUrl === "function")
				? window.__minecraftAssetUrl("minecraft-web-mesh-worker.js")
				: "minecraft-web-mesh-worker.js";
			slot.w = new Worker((typeof window !== "undefined" && window.__minecraftWebMeshWorkerUrl) || new URL(meshWorkerPath, location.href));
		} catch (e) {
			console.warn("[minecraft-web] mesh worker failed to start:", e);
			slot.dead = true; dead++;
			maybeRevokeWorkerUrl();
			return slot;
		}
		if (!slot.sendNames) {
			try { slot.w.postMessage({ sendNames: false }); } catch (e0) {}
		}
		slot.w.onmessage = function (e) {
			var d = e.data;
			if (d instanceof ArrayBuffer) { onResult(slot, d, d.byteLength, null, false); return; }
			if (d && d.buf instanceof ArrayBuffer) { onResult(slot, d.buf, d.len | 0, d.ret || null, !!d.poolUsed); return; }
			if (d && d.ready) {
				kernelCaps = d.caps | 0; kernelCapsHalo2 = d.capsHalo2 | 0; kernelTags = !!d.tags;
				if (lastTagBuf !== null && d.tags) {
					var tagCopy = lastTagBuf.slice(0);
					slot.w.postMessage(tagCopy, [tagCopy]);
				}
				slot.ready = true; ready++;
				maybeRevokeWorkerUrl();
				console.log("[minecraft-web] mesh worker " + index + " ready, caps 0x" + (kernelCaps >>> 0).toString(16) + (d.wasm ? " [wasm-simd]" : "") + (verify ? " (verify mode)" : ""));
			} else if (d && d.wasmFallback) {
				wasmFallbackEpoch++;
				console.warn("[minecraft-web] mesh worker " + index + " switched from WASM to JS kernel; requesting def resync");
			} else if (d && d.names) {
				for (var i = 0; i < d.names.length; i++) { names.set(d.names[i][0], d.names[i]); }
			} else if (d && d.declined) {
				var key = String(d.declined).slice(0, 120);
				stats.declineReasons[key] = (stats.declineReasons[key] || 0) + 1;
				if (stats.declined < 5) { console.warn("[minecraft-web] mesh worker declined job " + d.job + ": " + d.declined); }
			}
		};
		slot.fail = function (why) {
			console.warn("[minecraft-web] mesh worker " + index + " died: " + why + "; its sections go back to the main thread");
			if (!slot.dead) { slot.dead = true; dead++; if (slot.ready) { ready--; } slot.ready = false; }
			maybeRevokeWorkerUrl();
			if (slot.w) {
				try { slot.w.onmessage = null; slot.w.onerror = null; } catch (e1) {}
			}
			if (verify && slot.sendNames) {
				slot.sendNames = false;
				for (var wi = 0; wi < workers.length; wi++) {
					if (!workers[wi].dead && workers[wi].w) {
						workers[wi].sendNames = true;
						try { workers[wi].w.postMessage({ sendNames: true }); } catch (e2) {}
						break;
					}
				}
			}
			jobs.forEach(function (job, jobId) {
				if (job.slot === slot) {
					jobs.delete(jobId);
					if (job.verify) {
						references.delete(jobId);
						references.delete(-jobId);
						job.bytes = null;
						if (job.result) { recycleBuf(job.result); job.result = null; }
					} else {
						pushResult(declineResult(jobId, job.epoch), 64);
					}
				}
			});
			slot.inflight = 0;
			slot.outCredit = 0;
		};
		slot.w.onerror = function (e) {
			if (e && e.preventDefault) { e.preventDefault(); }
			slot.fail(e && e.message || String(e));
		};
		return slot;
	}
	var spawned = false;
	var bootDeferred = !!(typeof window !== "undefined" && window.MinecraftWeb && typeof window.MinecraftWeb.on === "function");
	var onBootReload = null, onBootStatus = null;
	function ensureWorkers() {
		bootDeferred = false;
		if (spawned) { return; }
		spawned = true;
		var T = typeof window !== "undefined" && window.MinecraftWeb;
		if (T && typeof T.off === "function") {
			T.off("title", ensureWorkers);
			if (onBootReload) { T.off("reloaded", onBootReload); onBootReload = null; }
			if (onBootStatus) { T.off("status", onBootStatus); onBootStatus = null; }
		}
		for (var i = 0; i < workerCount; i++) { workers.push(start(i)); }
		maybeRevokeWorkerUrl();
	}
	if (bootDeferred) {
		var T = window.MinecraftWeb;
		if (T.titleSeen || T.inWorld) {
			ensureWorkers();
		} else {
			onBootReload = function () { setTimeout(ensureWorkers, 50); };
			onBootStatus = function () {
				if (T.inWorld || T.screen === "LevelLoadingScreen" || T.screen === "ReceivingLevelScreen") {
					ensureWorkers();
				}
			};
			T.on("title", ensureWorkers);
			T.on("reloaded", onBootReload);
			T.on("status", onBootStatus);
		}
	}

	var LAYER_NAMES = ["solid", "cutout", "translucent"];
	function quadText(i32, f32, at) {
		var parts = [];
		for (var v = 0; v < 4; v++) {
			var o = at + v * 7;
			parts.push("(" + f32[o].toFixed(4) + "," + f32[o + 1].toFixed(4) + "," + f32[o + 2].toFixed(4) + " c=" + (i32[o + 3] >>> 0).toString(16)
				+ " uv=" + f32[o + 4].toFixed(5) + "," + f32[o + 5].toFixed(5) + " l=" + (i32[o + 6] >>> 0).toString(16) + ")");
		}
		return parts.join(" ");
	}
	function stateAt(job, x, y, z) {
		var h = new Int32Array(job.bytes, 0, 16), halo = h[14] || 18, pad = (halo - 16) >> 1;
		if (x < -pad || y < -pad || z < -pad || x >= 16 + pad || y >= 16 + pad || z >= 16 + pad) { return "?"; }
		var id = new Uint16Array(job.bytes, 64, halo * halo * halo)[((y + pad) * halo + (z + pad)) * halo + x + pad];
		var n = names.get(id);
		return n ? n[1] : "#" + id;
	}
	function quadKey(i32, at) {
		var k = "";
		for (var i = 0; i < 28; i++) { k += i32[at + i] + ","; }
		return k;
	}
	function compare(jobId, job, refBuf, gotBuf) {
		var r = new Int32Array(refBuf, 0, 16), g = new Int32Array(gotBuf, 0, 16), problems = [];
		var origin = new Int32Array(job.bytes, 40, 3);
		if (g[3] !== 0) { stats.verifyBad++; if (stats.verifyBad <= 20) { console.warn("[meshverify] job " + jobId + " declined by the kernel"); } return; }
		if (r[4] !== g[4] || (r[5] & 15) !== (g[5] & 15)) { problems.push("visibility " + (g[4] >>> 0).toString(16) + "/" + (g[5] & 15) + " != " + (r[4] >>> 0).toString(16) + "/" + (r[5] & 15)); }
		var ra = new Int32Array(refBuf, 64, r[9]), ga = new Int32Array(gotBuf, 64, g[9]);
		var rs = Array.from(ra).sort().join(","), gs = Array.from(ga).sort().join(",");
		if (rs !== gs) { problems.push("animated sprites [" + gs + "] != [" + rs + "]"); }
		var rAt = 64 + r[9] * 4, gAt = 64 + g[9] * 4;
		for (var layer = 0; layer < 3; layer++) {
			var rn = r[6 + layer], gn = g[6 + layer];
			var ri = new Int32Array(refBuf, rAt, rn >> 2), gi = new Int32Array(gotBuf, gAt, gn >> 2);
			var rf = new Float32Array(refBuf, rAt, rn >> 2), gf = new Float32Array(gotBuf, gAt, gn >> 2);
			rAt += rn; gAt += gn;
			var same = rn === gn;
			if (same) { for (var i = 0; i < ri.length; i++) { if (ri[i] !== gi[i]) { same = false; break; } } }
			if (same) { continue; }
			var count = new Map(), q;
			for (q = 0; q + 28 <= ri.length; q += 28) { var k1 = quadKey(ri, q); count.set(k1, (count.get(k1) || 0) + 1); }
			var extra = 0, firstExtra = -1;
			for (q = 0; q + 28 <= gi.length; q += 28) {
				var k2 = quadKey(gi, q), c = count.get(k2) || 0;
				if (c > 0) { count.set(k2, c - 1); } else { extra++; if (firstExtra < 0) { firstExtra = q; } }
			}
			var missing = 0;
			count.forEach(function (c2) { missing += c2; });
			var first = 0;
			while (first < ri.length && first < gi.length && ri[first] === gi[first]) { first++; }
			var fq = Math.floor(first / 28) * 28;
			var msg = LAYER_NAMES[layer] + ": " + (gn / 112) + " quads vs " + (rn / 112) + " expected, " + extra + " not in the reference, " + missing + " missing"
				+ (extra === 0 && missing === 0 ? " (same quads, different order)" : "");
			var at = firstExtra >= 0 ? firstExtra : fq, src = firstExtra >= 0 || fq < gi.length ? gf : rf, srcI = firstExtra >= 0 || fq < gi.length ? gi : ri;
			if (at + 28 <= srcI.length) {
				var cx = Math.floor((src[at] + src[at + 14]) / 2), cy = Math.floor((src[at + 1] + src[at + 15]) / 2), cz = Math.floor((src[at + 2] + src[at + 16]) / 2);
				cx = Math.max(0, Math.min(15, cx)); cy = Math.max(0, Math.min(15, cy)); cz = Math.max(0, Math.min(15, cz));
				msg += "\n  near block " + (origin[0] + cx) + "," + (origin[1] + cy) + "," + (origin[2] + cz) + " (" + stateAt(job, cx, cy, cz) + ")";
				if (at + 28 <= gi.length) { msg += "\n  worker: " + quadText(gi, gf, at); }
				if (fq + 28 <= ri.length) { msg += "\n  main  : " + quadText(ri, rf, firstExtra >= 0 ? Math.min(fq, ri.length - 28) : fq); }
			}
			problems.push(msg);
		}
		if (problems.length === 0) { stats.verifyOk++; return; }
		stats.verifyBad++;
		if (stats.verifyBad <= 12) {
			console.warn("[meshverify] section " + (origin[0] >> 4) + "," + (origin[1] >> 4) + "," + (origin[2] >> 4) + " job " + jobId + " differs:\n " + problems.join("\n "));
		}
	}

	function broadcast(buf, replayTags) {
		var last = workers.length - 1;
		while (last >= 0 && workers[last].dead) { last--; }
		for (var i = 0; i <= last; i++) {
			if (workers[i].dead) { continue; }
			var copy = i === last ? buf : buf.slice(0);
			workers[i].w.postMessage(copy, [copy]);
			if (replayTags && lastTagBuf !== null) {
				var tagCopy = lastTagBuf.slice(0);
				workers[i].w.postMessage(tagCopy, [tagCopy]);
			}
		}
	}

	var api = {
		stats: stats,
		ensureWorkers: ensureWorkers,
		caps: function () {
			if (!bootDeferred) { ensureWorkers(); }
			if (ready === 0) { return 0; }
			var caps = kernelCaps & NEED_MASK & capMask;
			if (engineHalo >= 20 && capMask !== 0) { caps |= kernelCapsHalo2 & CAP_AO; }
			return caps | CAP_ACTIVE | (verify ? CAP_VERIFY : 0);
		},
		canTag: function () { return ready > 0 && kernelTags; },
		setTags: function (bytes) {
			if (!bytes || !bytes.byteLength) { lastTagBuf = null; return; }
			var buf = bytes.slice().buffer;
			var h = buf.byteLength >= 8 ? new Int32Array(buf, 0, 2) : null;
			// WebMeshWorker passes a fresh Int8Array copy. Keep it for replay, never a larger backing store.
			lastTagBuf = null;
			if (h && h[0] === 4 && h[1] !== 0) {
				lastTagBuf = bytes.byteLength === bytes.buffer.byteLength ? bytes.buffer : buf.slice(0);
			}
			broadcast(buf, false);
		},
		capacity: function () {
			if (!bootDeferred) { ensureWorkers(); }
			if (verify) { return 1 << 20; }
			if (queuedBytes >= MAX_QUEUED_BYTES) { return 0; }
			var free = 0;
			for (var i = 0; i < workers.length; i++) {
				if (workers[i].ready) { free += Math.max(0, maxInflight - workers[i].inflight); }
			}
			return Math.max(0, free - (resBufs.length - resHead));
		},
		post: function (memory, address, length) {
			ensureWorkers();
			syncMem(memory);
			var kind, jobId, epoch, i;
			if ((address & 3) === 0 && length >= 12) {
				var base32 = address >>> 2;
				kind = cachedMemI32[base32];
				jobId = cachedMemI32[base32 + 1];
				epoch = cachedMemI32[base32 + 2];
			} else {
				var dv = new DataView(memory, address, Math.min(12, length));
				kind = dv.getInt32(0, true);
				jobId = length >= 8 ? dv.getInt32(4, true) : 0;
				epoch = length >= 12 ? dv.getInt32(8, true) : 0;
			}
			if (kind !== 2) {
				if (kind === 3) {
					names.clear();
					references.clear();
					// Java still owns these sections until it takes a completion, even across epochs.
					jobs.forEach(function (job, id) {
						if (!job.verify) { pushResult(declineResult(id, job.epoch), 64); }
					});
					jobs.clear();
					bufPool.length = 0;
					for (i = 0; i < workers.length; i++) {
						workers[i].inflight = 0;
						workers[i].outCredit = 0;
						workers[i].lastOutput = 0;
					}
				}
				var defBytes = cachedMemU8.slice(address, address + length).buffer;
				stats.defBytes += length;
				broadcast(defBytes, kind === 3);
				return;
			}
			var best = null;
			for (i = 0; i < workers.length; i++) {
				if (workers[i].ready && (best === null || workers[i].inflight < best.inflight)) { best = workers[i]; }
			}
			stats.jobBytes += length;
			if (best === null) { if (!verify) { pushResult(declineResult(jobId, epoch), 64); } return; }
			var bytes = acquireBuf(length, best.lastOutput);
			new Uint8Array(bytes, 0, length).set(cachedMemU8.subarray(address, address + length));
			var verifyCopy = verify ? cachedMemU8.slice(address, address + length).buffer : null;
			var job = { slot: best, t0: performance.now(), verify: verify, epoch: epoch, bytes: verifyCopy, result: null };
			jobs.set(jobId, job);
			best.inflight++;
			var spareOut = (bytes.byteLength < 65536 && best.outCredit < 2) ? acquireLargeBuf(65536) : null;
			if (spareOut !== null) {
				best.outCredit++;
				best.w.postMessage({ buf: bytes, len: length, out: spareOut }, [bytes, spareOut]);
			} else {
				best.w.postMessage({ buf: bytes, len: length }, [bytes]);
			}
			if (killAfter > 0 && stats.jobsPosted + 1 >= killAfter) {
				killAfter = 0;
				for (i = 0; i < workers.length; i++) { if (!workers[i].dead) { workers[i].w.terminate(); workers[i].fail("?meshkillafter"); } }
			}
			stats.jobsPosted++;
		},
		reference: function (memory, address, length) {
			syncMem(memory);
			var bytes = cachedMemU8.slice(address, address + length).buffer;
			var jobId = new Int32Array(bytes, 4, 1)[0], waiting = references.get(-jobId);
			if (waiting) {
				references.delete(-jobId);
				compare(jobId, waiting, bytes, waiting.result);
				waiting.bytes = null;
				recycleBuf(waiting.result);
				waiting.result = null;
			} else {
				references.set(jobId, bytes);
			}
		},
		peek: function () { return resHead < resBufs.length ? resLens[resHead] : -1; },
		take: function (memory, address) {
			if (resHead >= resBufs.length) { return; }
			var buf = resBufs[resHead], len = resLens[resHead];
			queuedBytes -= buf.byteLength;
			resBufs[resHead] = null;
			resHead++;
			if (resHead >= resBufs.length) {
				resBufs.length = 0;
				resLens.length = 0;
				resHead = 0;
			} else if (resHead >= 256 && resHead * 2 >= resBufs.length) {
				resBufs.splice(0, resHead);
				resLens.splice(0, resHead);
				resHead = 0;
			}
			if (buf) {
				syncMem(memory);
				cachedMemU8.set(new Uint8Array(buf, 0, len), address);
				recycleBuf(buf);
			}
		},
		dispose: function () {
			names.clear();
			jobs.clear();
			references.clear();
			resBufs.length = 0;
			resLens.length = 0;
			resHead = 0;
			queuedBytes = 0;
			bufPool.length = 0;
			for (var i = 0; i < workers.length; i++) {
				workers[i].inflight = 0;
				workers[i].outCredit = 0;
				workers[i].lastOutput = 0;
				if (!workers[i].dead) {
					var resetBuf = new ArrayBuffer(16);
					var resetView = new Int32Array(resetBuf);
					resetView[0] = 3;
					resetView[1] = -1;
					try { workers[i].w.postMessage(resetBuf, [resetBuf]); } catch (e) {}
				}
			}
		},
		resyncEpoch: function () { return wasmFallbackEpoch; },
		note: function (kind, a, b) {
			if (kind === 1) { stats.submitted++; }
			else if (kind === 2) {
				stats.fallback++;
				var missing = a & ~api.caps() & (NEED_MASK | 1 << 30);
				stats.fallbackByNeed[missing] = (stats.fallbackByNeed[missing] || 0) + 1;
				if (b >= 0) { stats.offenders[b] = (stats.offenders[b] || 0) + 1; }
			}
			else if (kind === 3) { stats.stale++; }
			else if (kind === 5) { stats.errors++; }
			else if (kind === 6) { if (a > stats.parkedPeak) { stats.parkedPeak = a; } }
			else if (kind === 7) { stats.resets++; }
			else if (kind === 8) { stats.snapshotMicros += a; }
			else if (kind === 9) { stats.publishMicros += a; }
			else if (kind === 10) { engineHalo = b; }
		},
		report: function (quiet) {
			var needText = function (bits) {
				var out = [];
				for (var bit = 8; bit < 31; bit++) { if (bits >> bit & 1) { out.push(NEED_NAMES[bit] || "bit " + bit); } }
				return out.join(" + ") || "none";
			};
			var total = stats.submitted + stats.fallback;
			var byNeed = Object.keys(stats.fallbackByNeed).map(function (k) { return { why: needText(k | 0), sections: stats.fallbackByNeed[k] }; })
				.sort(function (x, y) { return y.sections - x.sections; });
			var offenders = Object.keys(stats.offenders).map(function (k) {
				var n = names.get(k | 0);
				return { state: n ? n[1] : "#" + k, need: n ? needText(n[2]) : "?", sections: stats.offenders[k] };
			}).sort(function (x, y) { return y.sections - x.sections; }).slice(0, 25);
			var done = Math.max(1, stats.completed);
			var seenByNeed = {}, blocks = {};
			names.forEach(function (n) {
				for (var bit = 8; bit < 31; bit++) { if (n[2] >> bit & 1) { var key = NEED_NAMES[bit] || "bit " + bit; seenByNeed[key] = (seenByNeed[key] || 0) + 1; } }
				var m = /\{([^}]*)\}/.exec(n[1]);
				blocks[m ? m[1].replace("minecraft:", "") : n[1]] = 1;
			});
			var summary = {
				workers: ready, verify: verify, caps: "0x" + (api.caps() >>> 0).toString(16), engineHalo: engineHalo,
				sectionsToWorker: stats.submitted, sectionsOnMainThread: stats.fallback,
				workerShare: total ? Math.round(1000 * stats.submitted / total) / 10 : 0,
				completed: stats.completed, stale: stats.stale, declined: stats.declined, errors: stats.errors, parkedPeak: stats.parkedPeak,
				snapshotMsPerSection: Math.round(stats.snapshotMicros / Math.max(1, stats.submitted)) / 1000,
				publishMsPerSection: Math.round(stats.publishMicros / done) / 1000,
				kernelMsPerSection: Math.round(stats.kernelMicros / done) / 1000,
				roundTripMsPerSection: Math.round(10 * stats.roundTripMs / done) / 10,
				resultKbPerSection: Math.round(stats.resultBytes / done / 102.4) / 10,
				definitionKb: Math.round(stats.defBytes / 102.4) / 10,
				verifyOk: stats.verifyOk, verifyBad: stats.verifyBad,
				statesSeen: names.size, statesSeenByNeed: seenByNeed, blocksSeen: Object.keys(blocks).sort(),
				fallbackReasons: byNeed, fallbackStates: offenders, declineReasons: stats.declineReasons
			};
			if (!quiet) {
				console.log("[minecraft-web] mesh worker report", summary);
				if (byNeed.length) { console.table(byNeed); }
				if (offenders.length) { console.table(offenders); }
			}
			return summary;
		}
	};
	globalThis.__twitMesh = api;
})();
