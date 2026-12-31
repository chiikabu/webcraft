// minecraft-web by chiikabu (https://github.com/chiikabu)

(function () {
	"use strict";
	if (typeof WebGL2RenderingContext === "undefined") return;
	var P = WebGL2RenderingContext.prototype, bind = P.bindBufferRange, data = P.bufferData;
	if (!bind || bind.__std140) return;
	var sizes = new WeakMap();
	var fixed = function (target, index, buffer, offset, size) {
		if (this.__engineStd140) {
			this.bindBufferRange = bind;
			return bind.call(this, target, index, buffer, offset, size);
		}
		if (target === 0x8A11 && buffer && (size & 15)) {
			var padded = (size + 15) & ~15;
			var total = sizes.get(buffer);
			if (total !== undefined) {
				return bind.call(this, target, index, buffer, offset, offset + padded <= total ? padded : size);
			}
			var r = bind.call(this, target, index, buffer, offset, size);
			total = this.getBufferParameter(0x8A11, 0x8764) || 0;
			sizes.set(buffer, total);
			if (offset + padded <= total) {
				bind.call(this, target, index, buffer, offset, padded);
			}
			return r;
		}
		return bind.call(this, target, index, buffer, offset, size);
	};
	fixed.__std140 = true;
	fixed.__rawBindBufferRange = bind;
	P.__rawBindBufferRange = bind;
	P.bindBufferRange = fixed;
	function allocBytes(src, srcOffset, length) {
		if (typeof src === "number") return src;
		if (src instanceof ArrayBuffer) return src.byteLength;
		if (ArrayBuffer.isView(src)) {
			var unit = src.BYTES_PER_ELEMENT || 1;
			return length ? length * unit : src.byteLength - (srcOffset || 0) * unit;
		}
		return -1;
	}
	if (data) {
		P.__rawBufferData = data;
		P.bufferData = function (target, src, usage, srcOffset, length) {
			if (this.__engineStd140) {
				this.bufferData = data;
				return arguments.length === 3 ? data.call(this, target, src, usage) : data.apply(this, arguments);
			}
			if (target !== 0x8892 && target !== 0x8893) {
				var bytes = allocBytes(src, srcOffset, length);
				var finalBytes = bytes;
				var padded = 0;
				if (bytes > 0 && (bytes & 15)) {
					padded = (bytes + 15) & ~15;
					finalBytes = padded;
				}
				if (target === 0x8A11) {
					var buffer = this.getParameter(0x8A28);
					if (buffer) {
						if (finalBytes >= 0) {
							sizes.set(buffer, finalBytes);
						} else {
							sizes.delete(buffer);
						}
					}
				}
				if (padded) {
					if (typeof src === "number") return data.call(this, target, padded, usage);
					data.call(this, target, padded, usage);
					if (ArrayBuffer.isView(src) && arguments.length > 3) {
						if (length === undefined) { this.bufferSubData(target, 0, src, srcOffset || 0); }
						else { this.bufferSubData(target, 0, src, srcOffset || 0, length); }
					} else {
						this.bufferSubData(target, 0, src);
					}
					return;
				}
			}
			return arguments.length === 3 ? data.call(this, target, src, usage) : data.apply(this, arguments);
		};
	}
})();

(function () {
	"use strict";

	var T = window.MinecraftWeb = window.MinecraftWeb || {};
	T.credit = { author: "chiikabu", github: "https://github.com/chiikabu" };
	console.info("minecraft-web by " + T.credit.author + " - " + T.credit.github);
	T.config = Object.assign({
		name: "Minecraft"
	}, T.config || {});

	var params = new URLSearchParams(location.search);
	T.base = new URL(".", location.href).href;

	var CLEAN_HOST = "[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}[A-Za-z0-9])?)*";
	var CLEAN_PORT = "(?::\\d{1,5})?";
	var CLEAN_PLAIN = new RegExp("^" + CLEAN_HOST + CLEAN_PORT + "$");
	var CLEAN_WS = new RegExp("^wss?://" + CLEAN_HOST + CLEAN_PORT + "(?:/[A-Za-z0-9._~%/-]*)?$");

	T.cleanServer = function (value) {
		if (typeof value !== "string") { return null; }
		value = value.trim();
		if (!value || value.length > 200) { return null; }
		return CLEAN_PLAIN.test(value) || CLEAN_WS.test(value) ? value : null;
	};

	T.serverLink = function (server) {
		return T.base + "play/" + encodeURIComponent(server);
	};

	T.linkServer = T.cleanServer(params.get("server"));
	T.linkWorld = (params.get("world") || "").replace(/[^A-Za-z0-9_-]/g, "").slice(0, 32) || null;
	if (T.linkServer) {
		window.__minecraftWebServer = T.linkServer;
	}
	T.currentServer = T.linkServer;

	function parseExperimentTags() {
		var tags = [];
		var seen = Object.create(null);
		function addList(raw) {
			if (!raw) { return; }
			var parts = String(raw).split(",");
			for (var i = 0; i < parts.length; i++) {
				var t = parts[i].trim().toLowerCase().replace(/[^a-z0-9._-]/g, "");
				if (t && t !== "none" && t !== "0" && t !== "false" && !seen[t]) {
					seen[t] = true;
					tags.push(t);
				}
			}
		}
		try {
			var metaEl = document.querySelector('meta[name="webcraft-experiments"]');
			if (metaEl && metaEl.content) { addList(metaEl.content); }
		} catch (e) {}
		try {
			if (typeof params.getAll === "function") {
				var qAll = params.getAll("experiment");
				for (var qi = 0; qi < qAll.length; qi++) { addList(qAll[qi]); }
				var qAll2 = params.getAll("experiments");
				for (var qj = 0; qj < qAll2.length; qj++) { addList(qAll2[qj]); }
			} else {
				addList(params.get("experiment"));
				addList(params.get("experiments"));
			}
		} catch (e) {}
		return tags;
	}
	var activeExperiments = parseExperimentTags();
	T.experiments = activeExperiments;
	T.hasExperiment = function (tag) {
		return activeExperiments.indexOf(String(tag || "").trim().toLowerCase()) >= 0;
	};
	window.__webcraftExperiments = activeExperiments.slice();
	if (activeExperiments.length) {
		console.info("[webcraft-experiment] active: " + activeExperiments.join(", "));
	}

	function el(tag, attrs, children) {
		var node = document.createElement(tag);
		Object.keys(attrs || {}).forEach(function (k) {
			if (k === "text") { node.textContent = attrs[k]; }
			else if (k.slice(0, 2) === "on") { node.addEventListener(k.slice(2), attrs[k]); }
			else { node.setAttribute(k, attrs[k]); }
		});
		(children || []).forEach(function (c) { if (c) { node.appendChild(c); } });
		return node;
	}
	T.el = el;

	function ready(fn) {
		if (document.body) { fn(); } else { document.addEventListener("DOMContentLoaded", fn); }
	}
	T.ready = ready;

	var booting = true;
	var shownPct = 0;

	T.bootStage = function (text, pct) {
		var stageEl = document.getElementById("stage");
		var fillEl = document.getElementById("fill");
		var bootEl = document.getElementById("boot");
		if (stageEl && text != null) { stageEl.textContent = text; }
		if (pct != null) {
			shownPct = Math.max(shownPct, Math.min(100, pct));
			if (fillEl) { fillEl.style.width = shownPct + "%"; }
			if (bootEl) { bootEl.setAttribute("aria-valuenow", String(Math.round(shownPct))); }
		}
	};

	T.guiUnit = function (cssWidth, cssHeight) {
		var canvas = document.getElementById("game_frame");
		var dpr = (window.__minecraftWebPixelRatio && canvas && window.__minecraftWebPixelRatio(canvas)) || window.devicePixelRatio || 1;
		var fw = cssWidth * dpr, fh = cssHeight * dpr, s = 1;
		while (fw / (s + 1) >= 320 && fh / (s + 1) >= 240) { s++; }
		return s / dpr;
	};

	function layoutBoot() {
		var bootEl = document.getElementById("boot");
		if (!bootEl) { return; }
		var w = bootEl.clientWidth || window.innerWidth, h = bootEl.clientHeight || window.innerHeight;
		var gu = T.guiUnit(w, h);
		var lh = Math.floor(Math.min(w / gu * 0.75, h / gu) * 0.25) * gu;
		bootEl.style.setProperty("--lh", lh + "px");
		bootEl.style.setProperty("--gu", gu + "px");
	}
	window.addEventListener("resize", layoutBoot);

	ready(function () {
		layoutBoot();
		if (T.linkServer) {
			var j = document.getElementById("joining");
			if (j) { j.textContent = "Joining " + T.linkServer; j.hidden = false; }
		}
		if (activeExperiments.length && !document.getElementById("wc-exp-badge")) {
			var expBadge = el("div", {
				id: "wc-exp-badge",
				role: "status",
				title: "Experimental build/runtime flags active: " + activeExperiments.join(", ")
			}, [
				el("span", { class: "wc-exp-tag", text: "EXP" }),
				el("span", { class: "wc-exp-list", text: activeExperiments.join(", ") }),
				el("button", {
					type: "button",
					class: "wc-exp-close",
					"aria-label": "Dismiss experiment badge",
					text: "x",
					onclick: function () { expBadge.hidden = true; }
				})
			]);
			document.body.appendChild(expBadge);
		}
	});

	var nativeFetch = window.fetch;
	var progress = { read: 0, expect: 0 };
	var lastProgressPaint = 0;
	function encodedRatio(encoding) {
		if (encoding === "br" || encoding === "zstd") { return 4; }
		if (encoding === "gzip" || encoding === "deflate") { return 3.3; }
		return 1;
	}
	function updateDownload(force) {
		if (!booting || progress.expect <= 0) { return; }
		var now = performance.now();
		if (!force && now - lastProgressPaint < 80) { return; }
		lastProgressPaint = now;
		var mb = progress.read / 1048576;
		T.bootStage("Downloading " + mb.toFixed(mb < 10 ? 1 : 0) + " MB", 2 + 93 * Math.min(1, progress.read / progress.expect));
	}
	window.fetch = function (input) {
		var pending = nativeFetch.apply(this, arguments);
		if (!booting || typeof TransformStream === "undefined") { return pending; }
		var reqUrl = typeof input === "string" ? input : (input && typeof input.url === "string" ? input.url : "");
		// Leave .wasm fetches unwrapped so Chrome/V8 HTTP WebAssembly code caching works on compileStreaming.
		if (/\.wasm(?:[?#]|$)/i.test(reqUrl)) { return pending; }
		return pending.then(function (response) {
			try {
				if (!response.ok || !response.body) { return response; }
				var contentType = response.headers.get("content-type") || "";
				var resUrl = response.url || reqUrl;
				if (/application\/wasm/i.test(contentType) || /\.wasm(?:[?#]|$)/i.test(resUrl)) { return response; }
				var length = +response.headers.get("content-length") || 0;
				var expect = Math.round(length * encodedRatio(response.headers.get("content-encoding")));
				var seen = 0;
				progress.expect += expect;
				var counter = new TransformStream({
					transform: function (chunk, controller) {
						seen += chunk.byteLength;
						progress.read += chunk.byteLength;
						if (seen > expect) { progress.expect += chunk.byteLength; expect = seen; }
						updateDownload(false);
						controller.enqueue(chunk);
					},
					flush: function () {
						updateDownload(true);
					}
				});
				return new Response(response.body.pipeThrough(counter), {
					status: response.status, statusText: response.statusText, headers: response.headers
				});
			} catch (e) {
				return response;
			}
		});
	};

	var splashTimer = 0;
	T.engineStarting = function () {
		T.mark("main");
		T.bootStage("Starting", 96);
		window.fetch = nativeFetch;
		splashTimer = setTimeout(hideSplash, 20000);
	};

	function hideSplash() {
		clearTimeout(splashTimer);
		booting = false;
		window.removeEventListener("resize", layoutBoot);
		var bootEl = document.getElementById("boot");
		if (!bootEl || bootEl.classList.contains("gone")) { return; }
		shownPct = 100;
		var doneFill = document.getElementById("fill");
		if (doneFill) { doneFill.style.width = "100%"; }
		bootEl.setAttribute("aria-valuenow", "100");
		bootEl.classList.add("gone");
		setTimeout(function () { bootEl.style.display = "none"; }, 400);
		T.emit("ready");
	}

	function isGenericErrText(s) {
		if (!s) return true;
		var t = String(s).trim();
		return !t || t === "Error" || t === "JavaError" || t === "Exception" || t === "Throwable"
			|| t === "(could not fetch message)" || t === "[object Object]" || t === "undefined" || t === "null";
	}
	function isSecondaryInitErrText(s) {
		if (!s) return false;
		var t = String(s).trim();
		if (/(?:\[caused by |Caused by:)/i.test(t) && !/caused by[:\s]+(?:java\.lang\.NoClassDefFoundError:\s*)?(?:Class initialization previously failed|Could not initialize class\b)/i.test(t)) {
			return false;
		}
		return /Class initialization previously failed/i.test(t)
			|| /NoClassDefFoundError:\s*Could not initialize class\b/i.test(t);
	}
	function extractBootErrorDetail(error) {
		var parts = [];
		var secondaryParts = [];
		function pushUniq(arr, s) {
			for (var i = 0; i < arr.length; i++) {
				if (arr[i].indexOf(s) >= 0 || s.indexOf(arr[i]) >= 0) {
					if (s.length > arr[i].length) arr[i] = s;
					return;
				}
			}
			arr.push(s);
		}
		function add(v) {
			if (!v) return;
			var s = String(v).trim();
			if (isGenericErrText(s)) return;
			pushUniq(isSecondaryInitErrText(s) ? secondaryParts : parts, s);
		}
		if (typeof error === "string") {
			add(error);
		} else if (error && typeof error === "object") {
			var cls = error.__cls ? String(error.__cls).replace(/\//g, ".") : "";
			var msg = error.detailMessage != null ? String(error.detailMessage) : (error.message != null ? String(error.message) : "");
			if (cls && !isGenericErrText(msg)) add(cls + ": " + msg);
			else if (cls) add(cls);
			else add(msg);
			if (error.cause) {
				var c = error.cause;
				var cText = typeof c === "string" ? c : (c.__cls ? String(c.__cls).replace(/\//g, ".") + (c.detailMessage ? ": " + c.detailMessage : "") : (c.message || ""));
				if (!isGenericErrText(cText)) add("Caused by: " + cText);
			}
			if (error.javaException && error.javaException !== error) {
				var je = error.javaException;
				var jeText = je.__cls ? String(je.__cls).replace(/\//g, ".") + (je.detailMessage ? ": " + je.detailMessage : "") : (je.message || "");
				add(jeText);
			}
		}
		if (window.__minecraftEngineSite && window.__minecraftEngineSite.detail) add(window.__minecraftEngineSite.detail);
		if (window.__minecraftLastModError) add(window.__minecraftLastModError);
		if (window.__minecraftLastModCulprit && window.__minecraftLastModCulprit.detail) add(window.__minecraftLastModCulprit.detail);
		if (window.__minecraftLastConsoleError) add(window.__minecraftLastConsoleError);
		// If we only have a bare Java exception class (e.g. "java.lang.AssertionError") with no message or location,
		// also append top JS/JVM stack frames so the error is always actionable.
		var needsMoreDetail = (parts.length === 0 && secondaryParts.length === 0) || (parts.length === 1 && /^[a-z0-9_$.]+$/i.test(parts[0]));
		if (needsMoreDetail && error && typeof error === "object" && error.stack) {
			var lines = String(error.stack).split(/\r?\n/);
			for (var li = 0; li < lines.length && parts.length < 3; li++) {
				var ln = lines[li].trim();
				if (!isGenericErrText(ln)) add(ln);
			}
		}
		if (parts.length === 0 && secondaryParts.length === 0 && error && typeof error === "object" && error.name && !isGenericErrText(error.name)) {
			add(error.name);
		}
		var chosen = parts.length > 0 ? parts : secondaryParts;
		return chosen.length > 0 ? chosen.slice(0, 3).join(" | ") : "Unhandled Java exception during mod startup (open browser console F12 for full stack)";
	}
	function captureConsoleError(joined) {
		if (joined && /(?:Caused by:|ReportedException:|AssertionError|NoSuchMethodError|NoClassDefFoundError|LinkageError|VerifyError|IllegalStateException|NullPointerException|ClassCastException|java\.lang\.(?:Error|Exception|RuntimeException))/i.test(joined)) {
			if (!isSecondaryInitErrText(joined) || !window.__minecraftLastConsoleError) {
				window.__minecraftLastConsoleError = joined.slice(0, 600);
			}
		}
	}
	var authGuard = window.__webcraftAuthGuard;
	var useScrubbedConsole = authGuard && typeof authGuard.onScrubbedConsoleLine === "function";
	try {
		if (!useScrubbedConsole && typeof console !== "undefined" && typeof console.error === "function" && !console.__mcwebErrHook) {
			var desc = Object.getOwnPropertyDescriptor(console, "error");
			if (!desc || desc.writable || desc.configurable) {
				var origConsoleErr = console.error;
				console.__mcwebErrHook = true;
				console.error = function () {
					try {
						var joined = Array.prototype.slice.call(arguments).map(function (a) {
							if (typeof a === "string") return a;
							if (a && typeof a === "object" && a.message && !isGenericErrText(a.message)) return String(a.message);
							return "";
						}).join(" ").trim();
						captureConsoleError(joined);
					} catch (_ce) {}
					return origConsoleErr.apply(console, arguments);
				};
			}
		}
	} catch (_ch) {}

	T.bootFailed = function (error) {
		booting = false;
		T._bootFailed = true;
		window.fetch = nativeFetch;
		var message = extractBootErrorDetail(error);
		if (/out of memory/i.test(message) && /Firefox\//.test(navigator.userAgent)) {
			T.bootStage("Firefox runs out of memory loading the game. Use Chrome, Edge, Brave, Opera or Safari.", null);
		} else {
			T.bootStage("Couldn't start: " + message, null);
		}
		var bootEl = document.getElementById("boot");
		if (bootEl) { bootEl.classList.add("failed"); }
		if (T.modFailures && T.modFailures.count() > 0) {
			T.modFailures.showFallbackHtml();
		}
	};

	var recoveryNotice = null;
	T.bootRecovery = function (profile, message) {
		T._bootFailed = false;
		var text = message || ("Mod profile '" + profile + "' failed to boot \u2014 falling back to Vanilla 26.3...");
		recoveryNotice = text;
		clearTimeout(splashTimer);
		booting = true;
		window.addEventListener("resize", layoutBoot);
		if (shownPct > 5) {
			shownPct = 5;
			var fillEl = document.getElementById("fill");
			if (fillEl) { fillEl.style.width = "5%"; }
		}
		ready(function () {
			layoutBoot();
			var bootEl = document.getElementById("boot");
			if (bootEl) {
				bootEl.classList.remove("gone");
				bootEl.classList.remove("failed");
				bootEl.style.display = "";
				var noticeEl = document.getElementById("boot-notice") || bootEl.appendChild(el("div", { id: "boot-notice", role: "status" }));
				noticeEl.textContent = text;
				noticeEl.hidden = false;
			}
			T.bootStage(text, null);
		});
	};

	var listeners = Object.create(null);
	T.on = function (name, fn) {
		if (typeof fn !== "function") { return; }
		var list = listeners[name];
		if (!list) { listeners[name] = [fn]; }
		else if (list.indexOf(fn) < 0) { list.push(fn); }
	};
	T.off = function (name, fn) {
		var list = listeners[name];
		if (!list) { return; }
		var idx = list.indexOf(fn);
		if (idx >= 0) { list.splice(idx, 1); }
	};
	T.emit = function (name, data) {
		var list = listeners[name];
		if (!list || !list.length) { return; }
		if (list.length === 1) {
			try { list[0](data); } catch (e) { console.error(e); }
			return;
		}
		var snap = list.slice();
		for (var i = 0; i < snap.length; i++) {
			try { snap[i](data); } catch (e) { console.error(e); }
		}
	};

	var LOADING_SCREENS = /screen=(GenericMessageScreen|ConnectScreen|LevelLoadingScreen|ReceivingLevelScreen|ProgressScreen)|overlay=LoadingOverlay/;
	var TITLE_RE = / screen=TitleScreen overlay=- /;
	var IN_WORLD_RE = / level=true player=true/;
	var SCREEN_RE = / screen=(\S+)/;
	var loading = true;
	T.quickPlaySupported = false;

	var marks = [];
	T.mark = function (name) {
		marks.push(name + " " + (performance.now() / 1000).toFixed(1) + "s");
		if (name === "title") {
			console.info("[minecraft-web] boot: " + marks.join(", "));
			T.emit("title");
		}
	};
	T.marks = marks;

	function onLogLine(text) {
		if (text.indexOf("[26.3-web] frame ") >= 0 && text.indexOf(" screen=") >= 0) {
			if (!T.titleSeen && TITLE_RE.test(text)) { T.titleSeen = true; T.mark("title"); }
			loading = LOADING_SCREENS.test(text);
			T.inWorld = IN_WORLD_RE.test(text);
			var screen = SCREEN_RE.exec(text);
			T.screen = screen ? screen[1] : "-";
			T.menuOpen = T.screen !== "-";
			T.emit("status", text);
		}
		if (text.indexOf("MILESTONE 4: first client frame") >= 0) {
			T.mark("firstFrame");
			hideSplash();
		} else if (text.indexOf("[26.3-web] quick play: joining") >= 0) {
			T.quickPlaySupported = true;
		} else if (text.indexOf("Resource reload finished") >= 0) {
			T.mark("resourcesLoaded");
			T.emit("reloaded");
		}
	}
	if (useScrubbedConsole) {
		authGuard.onScrubbedConsoleLine(function (line, level) {
			try {
				if (level === "error") { captureConsoleError(line); }
				else if (typeof line === "string" && line.length < 400) { onLogLine(line); }
			} catch (e) {}
		});
	} else {
		["log", "info"].forEach(function (level) {
			try {
				var original = console[level];
				console[level] = function () {
					try {
						var first = arguments[0];
						if (typeof first === "string" && first.length < 400) { onLogLine(first); }
					} catch (e) {}
					return original.apply(this, arguments);
				};
			} catch (e) {}
		});
	}

	var nativeRaf = window.requestAnimationFrame;
	var nativeCancel = window.cancelAnimationFrame;
	var boostTimers = new Map();
	var boostDeadline = performance.now() + 240000;
	window.cancelAnimationFrame = function (id) {
		if (boostTimers.has(id)) {
			clearTimeout(boostTimers.get(id));
			boostTimers.delete(id);
		}
		nativeCancel.call(window, id);
	};
	window.requestAnimationFrame = function (callback) {
		// Restore native rAF immediately once initial boot reaches TitleScreen (avoids 4 min per-frame
		// performance.now() overhead and prevents 20ms timer racing vsync on 30fps Chromebooks).
		if ((T.titleSeen && !loading) || performance.now() > boostDeadline) {
			window.requestAnimationFrame = nativeRaf;
			window.cancelAnimationFrame = nativeCancel;
			// Pending native frames still run and can be cancelled normally.
			boostTimers.forEach(function (timer) { clearTimeout(timer); });
			boostTimers.clear();
			return nativeRaf.call(window, callback);
		}
		if (!loading || document.hidden) {
			return nativeRaf.call(window, callback);
		}
		var id = nativeRaf.call(window, function (t) {
			boostTimers.delete(id);
			clearTimeout(timer);
			callback(t);
		});
		var timer = setTimeout(function () {
			if (!boostTimers.delete(id)) { return; }
			nativeCancel.call(window, id);
			callback(performance.now());
		}, 20);
		boostTimers.set(id, timer);
		return id;
	};

	var NativeWebSocket = window.WebSocket;
	if (NativeWebSocket) {
		var Wrapped = function (url, protocols) {
			var socket = protocols === undefined ? new NativeWebSocket(url) : new NativeWebSocket(url, protocols);
			try {
				var urlStr = String(url);
				var isRelay = /\/socket\/?(?:\?|$)/i.test(urlStr);
				var clean = !isRelay && T.cleanServer(urlStr);
				if (clean) {
					T.currentServer = clean;
					T.emit("server", clean);
				}
			} catch (e) {}
			return socket;
		};
		Wrapped.prototype = NativeWebSocket.prototype;
		["CONNECTING", "OPEN", "CLOSING", "CLOSED"].forEach(function (k) { Wrapped[k] = NativeWebSocket[k]; });
		window.WebSocket = Wrapped;
	}

	// Startup can fail before the translator is available. A failed engine site
	// already reported its exception to the player.
	T.modBootFailure = function (stage, error, profile) {
		if (!profile && window.__minecraftEngineSite && window.__minecraftEngineSite.mode === "failed") return;
		var detail = extractBootErrorDetail(error);
		T.modFailure({ mod: profile || "Mod loader", stage: stage, detail: detail });
	};

	// Only structured mod diagnostics enter the report. Copying is explicit.
	// The invite is a plain external link without the report or a referrer.
	// During normal launches errors queue for the native in-game popup once the
	// title screen is ready; the HTML fallback only opens if boot itself fails.
	(function () {
		var panel, list, status, manual, count, revision = 0, seen = new Map(), items = [], pending = false, overflowed = false;
		function clean(value, limit) {
			return (typeof value === "string" ? value : "").slice(0, 2048)
				.replace(/[\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]+/g, " ")
				.replace(/\b(?:https?|wss?|turns?|stuns?|file|blob|data):\S+/gi, "[address]")
				.replace(/(?:\b[a-z]:[\\/]|\/(?:home|Users|workspace|private|tmp|var|etc|root)\/)\S+/gi, "[path]")
				.replace(/\b[\w.+-]+@[\w.-]+\.[a-z]{2,}\b/gi, "[email]")
				.replace(/\beyJ[\w-]+\.[\w-]+\.[\w-]+/g, "[private]")
				.replace(/\b(?:bearer|authorization|cookie|session[_-]?token|client[_-]?secret|(?:access|refresh|msa|mc|xbl|xsts|id)[_-]?token|token|sessionid|password|secret|api[_-]?key)\b["'\s:=]+[^\n]*/gi, "[private]")
				.replace(/[a-z0-9+_-]{64,}={0,2}/gi, "[private]")
				.replace(/\s+/g, " ").trim().slice(0, limit);
		}
		function buildReport() {
			var version = document.querySelector('meta[name="webcraft-version"]');
			var lines = [];
			for (var i = 0; i < items.length; i++) {
				var it = items[i];
				lines.push(it.mod + " (" + it.side + ")\n" + it.stage + "\n" + it.detail);
			}
			return "Webcraft " + clean(window.__webcraftVersion || (version && version.content), 48) +
				"\n" + lines.join("\n\n");
		}
		function copy() {
			var at = revision;
			var report = buildReport();
			function fallback() {
				if (at !== revision || !panel || panel.hidden) return;
				manual.value = report;
				manual.hidden = false;
				manual.focus();
				manual.select();
				status.textContent = "Clipboard unavailable. Select and copy the report below.";
			}
			try {
				navigator.clipboard.writeText(report).then(function () {
					if (at === revision && status) status.textContent = "Report copied. Review it before sharing.";
				}, fallback);
			} catch (e) { fallback(); }
		}
		function clearAll() {
			revision++;
			items.length = 0;
			pending = false;
			overflowed = false;
			if (panel) {
				panel.hidden = true;
				list.textContent = "";
				manual.value = "";
				manual.hidden = true;
			}
		}
		function buildPanel() {
			count = el("strong", { id: "tc-mod-title" });
			list = el("div", { class: "tc-mod-list", "aria-live": "polite", tabindex: "0" });
			status = el("div", { class: "tc-mod-status", role: "status" });
			manual = el("textarea", { readonly: "", "aria-label": "Mod error report", rows: "4" });
			panel = el("section", { id: "tc-mod-error", class: "tc-toast", "aria-labelledby": count.id }, [
				el("div", { class: "tc-mod-heading" }, [count, el("button", {
					type: "button", text: "\u00d7", "aria-label": "Dismiss mod errors", onclick: clearAll
				})]),
				list, status, manual,
				el("div", { class: "tc-toast-actions" }, [
					el("button", { type: "button", class: "tc-btn tc-small", text: "Copy report", onclick: copy }),
					el("a", { class: "tc-btn tc-small", href: "https://discord.gg/NraC6mKXZj",
						text: "Join Webcraft Discord", target: "_blank", rel: "noopener noreferrer" })
				])
			]);
			["keydown", "keyup", "pointerdown", "mousedown", "mouseup", "click", "wheel"].forEach(function (name) {
				panel.addEventListener(name, function (e) {
					if (name === "keydown" && e.key === "Escape") clearAll();
					e.stopPropagation();
				});
			});
			document.body.appendChild(panel);
		}
		function explainModFailure(phase, detail) {
			var p = phase;
			var d = detail;
			var lowP = p.toLowerCase();
			var lowD = d.toLowerCase();
			var alreadyPlain = lowD.indexOf("browsers block") >= 0
				|| lowD.indexOf("cannot run in a browser") >= 0
				|| lowD.indexOf("browsers cannot") >= 0
				|| lowD.indexOf("browser renderer") >= 0
				|| lowD.indexOf("pc-only") >= 0;

			if (!alreadyPlain) {
				if (/unsatisfiedlinkerror|system\.loadlibrary|java\.library\.path|failed to load.*native/i.test(d)) {
					if (lowP === "loading" || lowP.indexOf("init") >= 0 || lowP.indexOf("running") >= 0) {
						p = "Cannot run in browser (native code)";
					}
					d = "This mod needs desktop-only native code that browsers block (" + d + ")";
				} else if (/datagramsocket|multicastsocket|datagramchannel|raw udp/i.test(d)) {
					if (lowP === "loading" || lowP.indexOf("init") >= 0 || lowP.indexOf("running") >= 0) {
						p = "Cannot run in browser (UDP networking)";
					}
					d = "This mod needs raw UDP networking that browsers block (" + d + ")";
				} else if (/sun\.misc\.unsafe\.\w+\s+raw address access is disabled/i.test(d)) {
					if (lowP === "loading" || lowP.indexOf("init") >= 0 || lowP.indexOf("running") >= 0) {
						p = "Cannot run in browser (raw memory)";
					}
					d = "This mod uses direct PC memory access that browsers block (" + d + ")";
				} else if (/(?:org\.lwjgl\.vulkan|net\.caffeinemc\.mods\.sodium|me\.jellysquid\.mods\.sodium|net\.irisshaders\.iris)/i.test(d)) {
					if (lowP === "loading" || lowP.indexOf("init") >= 0 || lowP.indexOf("running") >= 0) {
						p = "Cannot run in browser (desktop renderer)";
					}
					d = "This mod needs a desktop-only renderer mod (Sodium, Iris, or VulkanMod) (" + d + ")";
				} else if (/discord[_-]?ipc|com\.jagrosh\.discordipc|discord_game_sdk/i.test(d)) {
					if (lowP === "loading" || lowP.indexOf("init") >= 0 || lowP.indexOf("running") >= 0) {
						p = "Cannot run in browser (Discord app)";
					}
					d = "This mod tries to connect to the local Discord desktop app, which browsers block (" + d + ")";
				}
			}

			var checkP = p.toLowerCase();
			var checkD = d.toLowerCase();
			var kind = "runtime";
			var badge = "Mod error";
			if (checkP.indexOf("incompatible") >= 0 || checkP.indexOf("cannot run in browser") >= 0
				|| checkP.indexOf("renderer unavailable") >= 0
				|| checkD.indexOf("cannot run in a browser") >= 0 || checkD.indexOf("cannot run in webcraft") >= 0
				|| checkD.indexOf("browsers block") >= 0 || checkD.indexOf("browsers cannot") >= 0
				|| checkD.indexOf("pc-only") >= 0 || checkD.indexOf("server plugin") >= 0
				|| checkD.indexOf("native desktop") >= 0) {
				kind = "unsupported";
				badge = "Not supported";
			} else if (checkD.indexOf("built for minecraft") >= 0 || checkD.indexOf("made for minecraft") >= 0
				|| checkD.indexOf("old forge") >= 0) {
				kind = "version";
				badge = "Wrong version";
			} else if (checkD.indexOf("needs ") === 0 || checkD.indexOf("missing ") >= 0
				|| checkD.indexOf("not installed") >= 0) {
				kind = "missing";
				badge = "Missing mod";
			}
			return { stage: clean(p, 170) || "Loading", detail: clean(d, 1200) || "Unknown error", kind: kind, badge: badge };
		}
		function syncFallbackPanel() {
			if (!panel || panel.hidden) return;
			list.textContent = "";
			manual.hidden = true;
			var unsupportedCount = 0;
			for (var u = 0; u < items.length; u++) {
				if (items[u].kind === "unsupported" || items[u].kind === "version") unsupportedCount++;
			}
			count.textContent = items.length === 1
				? (unsupportedCount === 1 ? "Mod cannot run in browser" : "Mod error")
				: (unsupportedCount === items.length
					? (items.length + " unsupported mods")
					: (items.length + " mod issues"));
			status.textContent = overflowed
				? "Showing the first 12 issues. See the browser console for more."
				: (unsupportedCount > 0
					? "Remove or turn off unsupported mods in Mods to stop this warning."
					: "Need help? Copy the report and share it in Discord.");
			for (var i = 0; i < items.length; i++) {
				var it = items[i];
				var kind = it.kind || "runtime";
				list.appendChild(el("div", { class: "tc-mod-item tc-mod-item-" + kind }, [
					el("div", { class: "tc-mod-item-head" }, [
						el("strong", { text: it.mod }),
						el("span", { class: "tc-mod-side", text: it.side }),
						el("span", { class: "tc-mod-badge tc-mod-badge-" + kind, text: it.badge || "Mod error" })
					]),
					el("div", { class: "tc-mod-stage", text: it.stage }),
					el("div", { class: "tc-mod-detail", text: it.detail })
				]));
			}
		}
		function showFallbackHtml() {
			if (!items.length) return;
			ready(function () {
				if (!panel) buildPanel();
				panel.hidden = false;
				syncFallbackPanel();
			});
		}
		T.modFailure = function (issue) {
			if (!issue || typeof issue.detail !== "string" || !issue.detail) return;
			var mod = clean(issue.mod, 100) || "Mod loader";
			if (issue.version && issue.version !== "unknown") mod += " " + clean(issue.version, 48);
			var rawPhase = clean(issue.stage, 170) || "Loading";
			var rawDetail = clean(issue.detail, 1200) || "Unknown error";
			var explained = explainModFailure(rawPhase, rawDetail);
			var phase = explained.stage;
			var detail = explained.detail;
			var side = issue.side === "server" ? "Server" : "Client";
			var baseKey = mod + "\n" + phase + "\n" + detail;
			var sideKey = baseKey + "\n" + side;
			var now = Date.now();
			if (seen.has(sideKey) && now - seen.get(sideKey) < 30000) return;
			if (seen.size >= 64) seen.delete(seen.keys().next().value);
			seen.set(sideKey, now);
			for (var i = 0; i < items.length; i++) {
				if (items[i].key === baseKey) {
					if (items[i].side !== side && items[i].side !== "Client & Server") {
						items[i].side = "Client & Server";
						revision++;
						if (panel && !panel.hidden) syncFallbackPanel();
					}
					return;
				}
			}
			if (items.length >= 12) {
				overflowed = true;
				if (panel && !panel.hidden && status) status.textContent = "Showing the first 12 issues. See the browser console for more.";
				return;
			}
			items.push({ key: baseKey, mod: mod, side: side, stage: phase, detail: detail, kind: explained.kind, badge: explained.badge });
			pending = true;
			revision++;
			if (panel && !panel.hidden) syncFallbackPanel();
		};
		T.modFailures = {
			hasPending: function () { return pending && items.length > 0; },
			markShown: function () { pending = false; },
			count: function () { return items.length; },
			overflowed: function () { return overflowed; },
			revision: function () { return revision; },
			items: function () {
				var out = [];
				for (var i = 0; i < items.length; i++) {
					var it = items[i];
					out.push({ mod: it.mod, side: it.side, stage: it.stage, detail: it.detail, kind: it.kind, badge: it.badge });
				}
				return out;
			},
			report: buildReport,
			clear: clearAll,
			showFallbackHtml: showFallbackHtml
		};
	})();

	var pendingGameToasts = [];
	T._flushGameToasts = function () {
		if (typeof T._inGameToast !== "function" || !pendingGameToasts.length) { return; }
		var queued = pendingGameToasts.splice(0, pendingGameToasts.length);
		for (var qi = 0; qi < queued.length; qi++) {
			try { T._inGameToast(queued[qi][0], queued[qi][1]); } catch (e) {}
		}
	};

	T.toast = function (title, body, actions, ms) {
		if ((!actions || !actions.length) && !T._bootFailed) {
			var tStr = String(title || "Notice");
			var bStr = String(body || "");
			if (typeof T._inGameToast === "function") {
				try {
					T._inGameToast(tStr, bStr);
					return;
				} catch (e) {}
			}
			if (pendingGameToasts.length < 8) {
				pendingGameToasts.push([tStr, bStr]);
				return;
			}
		}
		ready(function () {
			var stack = document.getElementById("tc-toasts") || document.body.appendChild(el("div", { id: "tc-toasts", "aria-live": "polite" }));
			var row = el("div", { class: "tc-toast-actions" });
			var toast = el("div", { class: "tc-toast", role: "status" }, [
				el("div", { class: "tc-toast-title", text: title }),
				body ? el("div", { class: "tc-toast-body", text: body }) : null,
				row
			]);
			(actions || []).forEach(function (a) {
				row.appendChild(el("button", { class: "tc-btn tc-small", text: a.label, onclick: function () { a.run(); close(); } }));
			});
			var closed = false;
			var autoTimer = 0;
			function close() {
				if (closed) { return; }
				closed = true;
				clearTimeout(autoTimer);
				toast.classList.add("out");
				setTimeout(function () { toast.remove(); }, 300);
			}
			stack.appendChild(toast);
			autoTimer = setTimeout(close, ms || 6000);
		});
	};

	// Ask before closing or leaving the tab (both online and offline HTML) unless
	// an intentional internal reload disarms the guard or ?noconfirmclose=1 is set.
	(function () {
		var confirmClose = !/[?&]noconfirmclose=1(?:[&]|$)/.test(location.search || "");
		var wasmUnloadArmed = false;
		var unloadAllowed = false;
		var bypassUntil = 0;

		try {
			wasmUnloadArmed = !!window.__minecraftUnloadArmed;
			Object.defineProperty(window, "__minecraftUnloadArmed", {
				configurable: true,
				enumerable: true,
				get: function () {
					return !unloadAllowed && confirmClose && wasmUnloadArmed;
				},
				set: function (v) {
					var next = !!v;
					if (!next) {
						// Compiled Wasm reload paths (e.g. WebMods.jsReloadPage) clear
						// __minecraftUnloadArmed immediately before location.reload().
						// Allow that synchronous reload while keeping close-confirmation
						// active afterward on the Title Screen.
						bypassUntil = Date.now() + 350;
					} else {
						bypassUntil = 0;
						unloadAllowed = false;
					}
					wasmUnloadArmed = next;
				}
			});
		} catch (e) {}

		T.setConfirmClose = function (enabled) {
			confirmClose = !!enabled;
			if (confirmClose) {
				unloadAllowed = false;
				bypassUntil = 0;
			}
		};
		T.isConfirmCloseEnabled = function () {
			return confirmClose;
		};
		T.allowUnload = function () {
			unloadAllowed = true;
			wasmUnloadArmed = false;
		};

		window.addEventListener("beforeunload", function (e) {
			if (unloadAllowed || !confirmClose) { return; }
			if (!wasmUnloadArmed && Date.now() < bypassUntil) { return; }
			e.preventDefault();
			e.returnValue = "";
		});
		window.addEventListener("pageshow", function () {
			unloadAllowed = false;
		});
	})();

	// SDL_StartTextInput / SDL_StopTextInput follow Minecraft's focused editor.
	// The DOM field holds only the current composition, never a copy of game text.
	(function () {
		var field, send, composing = false, echo = null;
		// Give soft keyboards something to delete even when the game caret moves.
		var pad = "\u200b";

		function reset() {
			field.value = pad;
			field.setSelectionRange(1, 1);
		}
		function cancel() {
			if (composing && send) { send("", true); }
			composing = false;
			echo = null;
			reset();
		}
		function inserted(e) {
			if (e.data != null) { return e.data; }
			return field.value.startsWith(pad) ? field.value.slice(pad.length) : field.value;
		}
		function tap(key) {
			var opts = { key: key, code: key, bubbles: true, cancelable: true };
			document.dispatchEvent(new KeyboardEvent("keydown", opts));
			document.dispatchEvent(new KeyboardEvent("keyup", opts));
		}
		function editKey(type) {
			if (type === "deleteContentBackward") { return "Backspace"; }
			if (type === "deleteContentForward") { return "Delete"; }
			if (type === "insertLineBreak" || type === "insertParagraph") { return "Enter"; }
		}

		// Leave the default action to the IME, including the first/last 229 key
		// outside the composition events. Never mask keyup for a previously held key.
		window.addEventListener("keydown", function (e) {
			if (!e.isComposing && e.keyCode !== 229 && !composing) { return; }
			if (e.target === field || e.target === document || e.target === document.body || e.target.id === "game_frame") {
				e.stopImmediatePropagation();
			}
		}, true);

		function createField() {
			field = T.el("textarea", { class: "tc-field", rows: "1", tabindex: "-1", autocomplete: "off",
				autocapitalize: "off", autocorrect: "off", spellcheck: "false", "aria-label": "Type into the game" });
			field.addEventListener("compositionstart", function () {
				echo = null;
				composing = true;
			});
			field.addEventListener("compositionupdate", function (e) {
				if (composing && send) { send(e.data || "", true); }
			});
			field.addEventListener("compositionend", function (e) {
				if (!composing) { return; }
				composing = false;
				var text = inserted(e);
				// Empty data cancels preedit. Keep multi-code-point commits together for SDL.
				if (send) { send(text, !text); }
				reset();
				// A trailing input may report the same commit as plain insertText.
				// Only match that echo in this turn, never the next keystroke.
				var commit = echo = { text: text, immediate: true };
				setTimeout(function () { commit.immediate = false; }, 0);
			});
			field.addEventListener("keydown", function (e) {
				echo = null;
				// The game owns selection, navigation and editing commands.
				if ((e.ctrlKey || e.metaKey) && e.code === "KeyA") { e.preventDefault(); }
				if (e.key === "Enter" || e.key === "Backspace" || e.key === "Delete" || e.key === "Tab") {
					e.preventDefault();
					if (!e.code || e.code === "Unidentified") {
						e.stopPropagation();
						tap(e.key);
					}
				}
			});
			field.addEventListener("beforeinput", function (e) {
				if (!send || composing || e.isComposing || !e.cancelable) { return; }
				var key = editKey(e.inputType);
				if (key) { e.preventDefault(); tap(key); }
			});
			field.addEventListener("input", function (e) {
				if (composing || e.isComposing) { return; }
				var key = editKey(e.inputType), text = inserted(e);
				var duplicate = echo && echo.text === text && (echo.immediate ||
					e.inputType === "insertFromComposition" || e.inputType === "insertCompositionText");
				if (send && key) { tap(key); }
				else if (send && text && !duplicate) { send(text, false); }
				echo = null;
				reset();
			});
			field.addEventListener("blur", cancel);
			document.body.appendChild(field);
			reset();
		}

		T.openKeyboard = function (openingChat) {
			if (!send && !openingChat) { return; }
			if (!field) { createField(); }
			var active = document.activeElement;
			if (active === field && !composing) {
				// A dismissed soft keyboard can leave its textarea focused.
				field.blur();
			}
			if (!active || active === document.body || active.id === "game_frame" || active === field) {
				field.focus({ preventScroll: true });
			}
			// Touch Chat must focus within the user gesture, before SDL polls T.
			// Release it again if chat was disabled or the key was rebound.
			if (openingChat) { setTimeout(function () { if (!send) { field.blur(); } }, 1000); }
		};
		T.setTextInput = function (sink) {
			if (!sink) {
				if (!field) { return null; }
				cancel();
				send = null;
				field.blur();
				return null;
			}
			send = sink;
			if (document.activeElement !== field) { T.openKeyboard(false); }
			return field;
		};
		T.positionTextInput = function (x, y, height) {
			if (!field) { return; }
			field.style.left = x + "px";
			field.style.top = y + "px";
			field.style.height = Math.max(1, height) + "px";
		};
	})();

	// Browsers reserve Ctrl+W before dispatching a key event in a tab. Keyboard
	// Lock can deliver it in page fullscreen. Lock Escape during fullscreen so a
	// single tap toggles the pause menu/screens instead of exiting fullscreen
	// (holding Escape, F11, or Alt+Enter still exits fullscreen).
	(function () {
		var canvas = null, knownCanvas = null, request = null, lockMode = null, hinted = false;
		var wakeSentinel = null, wakePending = false, wakeGen = 0;
		var lockCodes = [
			"KeyW", "KeyA", "KeyS", "KeyD", "KeyQ", "KeyE", "KeyF", "KeyT",
			"KeyR", "KeyN", "KeyH", "KeyL", "KeyP", "KeyB", "KeyG", "KeyO", "KeyU",
			"Digit0", "Digit1", "Digit2", "Digit3", "Digit4", "Digit5", "Digit6", "Digit7", "Digit8", "Digit9",
			"Minus", "Equal"
		];
		var escapeOnlyCodes = ["Escape"];
		var fullLockCodes = lockCodes.concat(escapeOnlyCodes);
		var fnCodes = ["F1", "F2", "F3", "F4", "F5", "F6", "F7", "F8", "F9", "F10"];
		var ctrlCodes = lockCodes.concat(["KeyK", "NumpadAdd", "NumpadSubtract", "Numpad0", "Space"], fnCodes);
		// Block Ctrl+J (Downloads) without blocking Ctrl+Shift+J (DevTools Console).
		var ctrlOnlyCodes = ["KeyJ"];

		function gameCanvas() {
			if (canvas && canvas.isConnected) { return canvas; }
			if (knownCanvas && knownCanvas.isConnected) { return knownCanvas; }
			return typeof document.getElementById === "function" ? document.getElementById("game_frame") : null;
		}

		function isGameFullscreen() {
			var full = document.fullscreenElement;
			if (!full) { return false; }
			return full === document.documentElement || full === gameCanvas();
		}

		function playing() {
			return canvas && canvas.isConnected && !document.hidden && document.hasFocus()
				&& (document.activeElement === canvas || document.activeElement === document.body);
		}

		function releaseWakeLock() {
			wakeGen++;
			wakePending = false;
			if (!wakeSentinel) { return; }
			var s = wakeSentinel;
			wakeSentinel = null;
			try {
				var p = s.release();
				if (p && p.catch) { p.catch(function () {}); }
			} catch (e) {}
		}

		function syncWakeLock() {
			if (!playing()) {
				releaseWakeLock();
				return;
			}
			var wl = navigator.wakeLock;
			if (!wl || typeof wl.request !== "function" || wakeSentinel || wakePending) { return; }
			var gen = ++wakeGen;
			wakePending = true;
			try {
				var p = wl.request("screen");
				if (p && p.then) {
					p.then(function onWake(sentinel) {
						if (gen !== wakeGen || !playing()) {
							if (gen === wakeGen) { wakePending = false; }
							if (sentinel && typeof sentinel.release === "function") {
								try {
									var rp = sentinel.release();
									if (rp && rp.catch) { rp.catch(function () {}); }
								} catch (e) {}
							}
							return;
						}
						wakePending = false;
						wakeSentinel = sentinel;
						if (sentinel && typeof sentinel.addEventListener === "function") {
							sentinel.addEventListener("release", function onWakeReleased() {
								if (wakeSentinel === sentinel) { wakeSentinel = null; }
							});
						}
					}, function onWakeError() {
						if (gen === wakeGen) { wakePending = false; }
					});
				} else {
					wakePending = false;
				}
			} catch (e) {
				wakePending = false;
			}
		}

		function releaseKeyboard() {
			if (!request) { return; }
			request = null;
			lockMode = null;
			try { navigator.keyboard.unlock(); } catch (e) {}
		}

		function release() {
			releaseKeyboard();
			releaseWakeLock();
		}

		function warn() {
			T.toast("Sprint controls", "Ctrl+W can close this tab. Double-tap W or rebind Sprint in Controls.");
		}

		function applyKeyboardLock(keyboard, mode, codes) {
			if (request && lockMode === mode) { return; }
			var attempt = request = {};
			lockMode = mode;
			function refused() {
				if (request !== attempt) { return; }
				request = null;
				lockMode = null;
				if (mode === "full") { warn(); }
			}
			try {
				var p = keyboard.lock(codes);
				if (p && p.catch) { p.catch(refused); }
			} catch (e) { refused(); }
		}

		function sync() {
			syncWakeLock();
			var activePlay = playing();
			var pointerLocked = activePlay && document.pointerLockElement === canvas;
			if (pointerLocked && document.activeElement !== canvas) {
				if (!canvas.hasAttribute("tabindex")) { canvas.tabIndex = -1; }
				canvas.focus({ preventScroll: true });
			}
			var keyboard = navigator.keyboard;
			var available = keyboard && typeof keyboard.lock === "function";
			var full = document.fullscreenElement;
			var inFull = isGameFullscreen();
			var tabActive = !document.hidden && document.hasFocus();
			if (!available || !inFull || !tabActive) {
				releaseKeyboard();
				if (pointerLocked && !hinted && !full) {
					hinted = true;
					setTimeout(function showSprintHint() {
						if (!playing() || document.pointerLockElement !== canvas || document.fullscreenElement) { return; }
						if (available && document.fullscreenEnabled) {
							T.toast("Sprint controls", "Ctrl+W can close this tab. Press Alt+Enter for fullscreen.");
						} else {
							warn();
						}
					}, 2200);
				}
				return;
			}
			if (pointerLocked) {
				applyKeyboardLock(keyboard, "full", fullLockCodes);
			} else {
				applyKeyboardLock(keyboard, "escape", escapeOnlyCodes);
			}
		}

		T.setGameInput = function (target, active) {
			if (target) { knownCanvas = target; }
			canvas = active ? target : null;
			sync();
		};
		function shortcut(e) {
			if (e.metaKey || e.isComposing) { return; }
			var surface = gameCanvas();
			if (e.target !== surface && e.target !== document.body) { return; }
			if (e.altKey && !e.ctrlKey && e.code === "Enter" && document.fullscreenEnabled
				&& (playing() || isGameFullscreen())) {
				// Use the original gesture. A queued game frame can miss its activation.
				e.preventDefault();
				if (e.type !== "keydown" || e.repeat) { return; }
				try {
					var p = document.fullscreenElement ? document.exitFullscreen() : document.documentElement.requestFullscreen();
					if (p && p.catch) { p.catch(warn); }
				} catch (err) { warn(); }
				return;
			}
			if (!playing()) { return; }
			if (e.ctrlKey && !e.altKey && (ctrlCodes.indexOf(e.code) >= 0 || (!e.shiftKey && ctrlOnlyCodes.indexOf(e.code) >= 0))) {
				// Never stop propagation. SDL/GLFW needs both transitions and repeats.
				e.preventDefault();
			} else if (e.altKey && !e.ctrlKey && (e.code === "ArrowLeft" || e.code === "ArrowRight" || e.code === "Home")) {
				e.preventDefault();
			} else if (fnCodes.indexOf(e.code) >= 0) {
				// Keep F11 (fullscreen) and F12 (DevTools) free while blocking F1-F10 defaults.
				e.preventDefault();
			} else if (e.code === "ContextMenu" || (!e.ctrlKey && (e.code === "AltLeft" || e.code === "AltRight"))) {
				e.preventDefault();
			}
		}
		function blockZoom(e) {
			if (e.ctrlKey && playing() && (e.target === canvas || e.target === document.body)) {
				e.preventDefault();
			}
		}
		function blockNavButton(e) {
			if ((e.button === 1 || e.button === 3 || e.button === 4) && playing()
				&& (e.target === canvas || e.target === document.body)) {
				e.preventDefault();
			}
		}
		function blockContextMenu(e) {
			if (playing() && (e.target === canvas || e.target === document.body)) {
				e.preventDefault();
			}
		}
		window.addEventListener("keydown", shortcut, true);
		window.addEventListener("keyup", shortcut, true);
		window.addEventListener("wheel", blockZoom, { capture: true, passive: false });
		window.addEventListener("mousedown", blockNavButton, true);
		window.addEventListener("mouseup", blockNavButton, true);
		window.addEventListener("auxclick", blockNavButton, true);
		window.addEventListener("contextmenu", blockContextMenu, true);
		window.addEventListener("blur", release);
		window.addEventListener("focus", sync);
		document.addEventListener("focusin", sync);
		document.addEventListener("visibilitychange", sync);
		document.addEventListener("pointerlockchange", sync);
		document.addEventListener("fullscreenchange", sync);
	})();

	T.on("title", function () {
		if (T.linkServer && !T.quickPlaySupported) {
			T.toast("Server link", T.linkServer + " — Multiplayer → Direct Connection", null, 15000);
		}
		if (recoveryNotice) {
			T.toast("Mod profile fallback", recoveryNotice, null, 9000);
			recoveryNotice = null;
		}
	});

	(function () {
		var gameFiles, flush, closeActive;
		// The plain game has no mod engine. The linked engine already shares these files with the bridge.
		T.bindVfs = function (stat, list, read, write, remove, save) {
			flush = save;
			gameFiles = {
				isDirectory: function (p) { return stat(p) === -2; },
				size: stat,
				list: function (p) { var names = list(p); return names ? names.split("\n").sort() : []; },
				readBytes: read,
				writeBytes: function (p, bytes) { return write(p, new Int8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength)); },
				deleteEntry: remove
			};
		};

		function directory(path) {
			if (typeof path !== "string" || !path.trim() || /^(?:[a-z][a-z0-9+.-]*:|[\\/]{2})|[\x00-\x1f]/i.test(path)) return null;
			var parts = [], names = path.trim().split(/[\\/]/);
			for (var i = 0; i < names.length; i++) {
				if (!names[i] || names[i] === ".") continue;
				if (names[i] === "..") {
					if (!parts.length) return null;
					parts.pop();
				} else parts.push(names[i]);
			}
			return "/" + parts.join("/");
		}
		function hidden(path) {
			return /(^\/_modjar(?:\/|$)|auth[-_]vault|webcraft_vault|ms_token|microsoft_token|launcher_accounts)/i.test(path);
		}
		function fileSize(bytes) {
			if (bytes < 1024) return bytes + " B";
			return bytes < 1048576 ? (bytes / 1024).toFixed(1) + " KiB" : (bytes / 1048576).toFixed(1) + " MiB";
		}
		function button(text, action) {
			return el("button", { type: "button", class: "tc-btn tc-small", text: text, onclick: action });
		}
		T.openVfsDirectory = function (path) {
			if (typeof document === "undefined" || !document.body) return false;
			var bridge = window.EaglerJvmBridge && window.EaglerJvmBridge.fs;
			var fs = bridge && bridge.hasEngine() ? bridge : gameFiles || bridge;
			var dir = directory(path);
			if (!fs || !dir || hidden(dir)) return false;
			try { if (!fs.isDirectory(dir)) return false; } catch (e) { return false; }
			if (closeActive) closeActive();
			if (document.pointerLockElement && document.exitPointerLock) document.exitPointerLock();

			var title = el("strong", { id: "tc-files-path" });
			var up = button(".. Up", function () { show(dir.slice(0, dir.lastIndexOf("/")) || "/"); });
			var list = el("div", { class: "tc-files-list", tabindex: "0" });
			var status = el("div", { role: "status" });
			var picker = el("input", { type: "file", multiple: "", hidden: "" });
			var uploadButton = button("Upload Files", function () { picker.click(); });
			var drop = el("div", { class: "tc-files-drop" }, [uploadButton, el("span", { text: "or drop files here" }), picker]);
			var dialog = el("dialog", { id: "tc-files", tabindex: "-1", "aria-labelledby": title.id }, [
				el("div", { class: "tc-files-row" }, [up, title, button("Close", close)]), list, drop, status
			]);
			function close() {
				if (dialog.close) dialog.close();
				dialog.remove();
				closeActive = null;
			}
			function download(path, name) {
				var bytes = fs.readBytes(path);
				if (!bytes) { status.textContent = "Could not read " + name; return; }
				var url = URL.createObjectURL(new Blob([bytes], { type: "application/octet-stream" }));
				var link = el("a", { href: url, download: name });
				dialog.appendChild(link);
				link.click();
				link.remove();
				setTimeout(function () { URL.revokeObjectURL(url); }, 1000);
			}
			function remove(path, name) {
				if (!window.confirm("Delete " + path + "?")) return;
				try {
					if (fs.size(path) < 0 || !fs.deleteEntry(path)) { status.textContent = "Could not delete " + name; return; }
					show(dir);
					if (flush) flush();
					status.textContent = "Deleted " + name;
				} catch (e) { status.textContent = "Could not save deletion"; }
			}
			function show(next) {
				dir = next;
				title.textContent = dir;
				up.disabled = dir === "/";
				list.textContent = status.textContent = "";
				fs.list(dir).forEach(function (name) {
					var child = (dir === "/" ? "/" : dir + "/") + name;
					if (hidden(child) || /[\\/]/.test(name) || directory(child) !== child) return;
					if (fs.isDirectory(child)) {
						list.appendChild(button(name + "/", function () { show(child); }));
						return;
					}
					var size = fs.size(child);
					if (size < 0) return;
					list.appendChild(el("div", { class: "tc-files-row" }, [
						el("span", { text: name }), el("small", { text: fileSize(size) }),
						button("Download", function () { download(child, name); }),
						button("Delete", function () { remove(child, name); })
					]));
				});
				if (!list.firstChild) list.textContent = "This directory is empty.";
				list.scrollTop = 0;
				// Removing a focused row or disabling Up at the root can return focus to the game.
				if (dialog.open && document.activeElement === document.body) list.focus();
			}
			async function upload(files) {
				if (!files.length || uploadButton.disabled) return;
				var target = dir, count = 0;
				if (document.activeElement === uploadButton) list.focus();
				uploadButton.disabled = true;
				status.textContent = "Uploading…";
				for (var file of files) {
					var name = file.name.split(/[\\/]/).pop().replace(/[\x00-\x1f]/g, "").replace(/\.{2,}/g, "").trim();
					var dest = (target === "/" ? "/" : target + "/") + name;
					if (!name || name === "." || hidden(dest)) continue;
					try {
						var bytes = new Uint8Array(await file.arrayBuffer());
						if (fs.isDirectory(dest) || (fs.size(dest) >= 0 && !window.confirm("Replace " + dest + "?"))) continue;
						if (fs.writeBytes(dest, bytes, false)) count++;
					} catch (e) { /* Count failed reads and refused writes below. */ }
				}
				uploadButton.disabled = false;
				if (dir === target) show(dir);
				status.textContent = "Uploaded " + count + (count === 1 ? " file" : " files")
					+ (count < files.length ? ", skipped " + (files.length - count) : "");
				try { if (count && flush) flush(); } catch (e) { status.textContent = "Uploaded, but could not save changes"; }
			}
			picker.addEventListener("change", function () {
				var files = Array.from(picker.files);
				picker.value = "";
				upload(files);
			});
			["dragenter", "dragleave", "dragover", "drop"].forEach(function (name) {
				dialog.addEventListener(name, function (e) {
					e.stopPropagation();
					e.preventDefault();
					drop.classList.toggle("active", name === "dragenter" || name === "dragover");
					if (name === "drop" && e.dataTransfer) upload(Array.from(e.dataTransfer.files));
				});
			});
			["keydown", "keyup", "keypress", "input", "mousedown", "mouseup", "click", "wheel", "cancel"].forEach(function (name) {
				dialog.addEventListener(name, function (e) {
					e.stopPropagation();
					if (name === "cancel" || (name === "keydown" && e.key === "Escape")) {
						e.preventDefault();
						close();
					}
				});
			});
			show(dir);
			document.body.appendChild(dialog);
			dialog.showModal();
			closeActive = close;
			uploadButton.focus();
			return true;
		};
	})();

	var dropOverlay = null;
	var dragDepth = 0;

	function isFileDrag(e) {
		var dt = e && e.dataTransfer;
		if (!dt) { return false; }
		var types = dt.types;
		if (!types) { return true; }
		if (typeof types.indexOf === "function") { return types.indexOf("Files") >= 0; }
		for (var i = 0; i < types.length; i++) {
			if (types[i] === "Files") { return true; }
		}
		return false;
	}

	function ensureDropOverlay() {
		if (dropOverlay && document.body && document.body.contains(dropOverlay)) { return dropOverlay; }
		if (!document.body) { return null; }
		dropOverlay = document.getElementById("eagler-drop-overlay") || document.body.appendChild(
			el("div", { id: "eagler-drop-overlay", "aria-hidden": "true" }, [
				el("div", { class: "eagler-drop-card" }, [
					el("div", { class: "eagler-drop-title", text: "Drop Mod (.jar / .js), Shader Pack, or Resource Pack" }),
					el("div", { class: "eagler-drop-sub", text: "Release anywhere on the game window to install" })
				])
			])
		);
		return dropOverlay;
	}

	function showDropOverlay() {
		var node = ensureDropOverlay();
		if (node) { node.classList.add("visible"); }
	}

	function hideDropOverlay() {
		dragDepth = 0;
		if (dropOverlay) { dropOverlay.classList.remove("visible"); }
	}

	ready(function () {
		ensureDropOverlay();
		document.addEventListener("dragenter", function (e) {
			if (!isFileDrag(e)) { return; }
			dragDepth++;
			showDropOverlay();
		});
		document.addEventListener("dragover", function (e) {
			if (!isFileDrag(e)) { return; }
			e.preventDefault();
			if (e.dataTransfer) {
				try { e.dataTransfer.dropEffect = "copy"; } catch (err) {}
			}
			if (dragDepth <= 0) { dragDepth = 1; }
			showDropOverlay();
		});
		document.addEventListener("dragleave", function (e) {
			if (dragDepth > 0) { dragDepth--; }
			var leftWindow = !e.relatedTarget && (
				e.clientX <= 0 || e.clientY <= 0
				|| e.clientX >= window.innerWidth || e.clientY >= window.innerHeight
			);
			if (dragDepth <= 0 || leftWindow) {
				hideDropOverlay();
			}
		});
		document.addEventListener("drop", function (e) {
			if (isFileDrag(e)) { e.preventDefault(); }
			hideDropOverlay();
			var modDrop = window.MinecraftWebMods && typeof window.MinecraftWebMods.handleDrop === "function"
				? window.MinecraftWebMods.handleDrop : null;
			if (modDrop && isFileDrag(e)) {
				try { modDrop(e); } catch (err) { console.error("[minecraft-web] mod drop hook failed", err); }
			}
		});
		window.addEventListener("dragend", hideDropOverlay);
		window.addEventListener("blur", hideDropOverlay);
		document.addEventListener("visibilitychange", function () {
			if (document.hidden) { hideDropOverlay(); }
		});
		window.addEventListener("keydown", function (e) {
			if (e && e.key === "Escape" && dragDepth > 0) { hideDropOverlay(); }
		});
	});
})();
