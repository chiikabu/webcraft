// minecraft-web by chiikabu (https://github.com/chiikabu)
// Auto-updater: checks webcraft-version.json on opening, asks the game to show its update screen
// (WebUpdateScreen, with the changelog), supports Ignore persistence, and exposes state for the
// TitleScreen corner button.
(function (root) {
	"use strict";
	if (!root || root.WebcraftUpdater) { return; }

	var LS_IGNORED = "webcraft.updater.ignoredVersion";
	var LS_PENDING = "webcraft.ota.pendingBoot";
	var DEFAULT_OTA = "https://chiikabu.moe/dl/ota/manifest.json";
	var DEFAULT_GITHUB = "https://github.com/chiikabu/webcraft";
	var DEFAULT_FEED = "https://raw.githubusercontent.com/chiikabu/webcraft/main/webcraft-version.json";
	var DEFAULT_DOWNLOAD = "https://chiikabu.moe/minecraft/download";
	var DEFAULT_OFFLINE_HTML = "https://chiikabu.moe/minecraft/download";
	var DEFAULT_OFFLINE_SILENT_HTML = "https://chiikabu.moe/minecraft/download-silent";
	var FETCH_TIMEOUT_MS = 6000;
	var SEMVER_RE = /^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$/;

	function readMeta(name, fallback) {
		try {
			if (typeof document !== "undefined" && document.querySelector) {
				var el = document.querySelector('meta[name="' + name + '"]');
				if (el && el.content) { return String(el.content).trim(); }
			}
		} catch (e) {}
		return fallback || "";
	}

	function getQueryParam(key) {
		try {
			if (typeof location !== "undefined" && location.search && typeof URLSearchParams === "function") {
				return new URLSearchParams(location.search).get(key);
			}
		} catch (e) {}
		return null;
	}

	function parseVersion(ver) {
		if (typeof ver !== "string") { return null; }
		var m = SEMVER_RE.exec(ver.trim());
		if (!m) { return null; }
		return {
			major: parseInt(m[1], 10),
			minor: parseInt(m[2], 10),
			patch: parseInt(m[3], 10),
			pre: m[4] ? m[4].split(".") : null
		};
	}

	function compareVersions(aStr, bStr) {
		var a = parseVersion(aStr);
		var b = parseVersion(bStr);
		if (!a || !b) { return NaN; }
		if (a.major !== b.major) { return a.major > b.major ? 1 : -1; }
		if (a.minor !== b.minor) { return a.minor > b.minor ? 1 : -1; }
		if (a.patch !== b.patch) { return a.patch > b.patch ? 1 : -1; }
		if (!a.pre && !b.pre) { return 0; }
		if (!a.pre) { return 1; }
		if (!b.pre) { return -1; }
		var len = Math.max(a.pre.length, b.pre.length);
		for (var i = 0; i < len; i++) {
			if (i >= a.pre.length) { return -1; }
			if (i >= b.pre.length) { return 1; }
			var ap = a.pre[i], bp = b.pre[i];
			if (ap === bp) { continue; }
			var an = /^\d+$/.test(ap), bn = /^\d+$/.test(bp);
			if (an && bn) {
				var ai = parseInt(ap, 10), bi = parseInt(bp, 10);
				if (ai !== bi) { return ai > bi ? 1 : -1; }
			} else if (an !== bn) {
				return an ? -1 : 1;
			} else {
				return ap > bp ? 1 : -1;
			}
		}
		return 0;
	}

	function getIgnoredVersion() {
		try {
			return (typeof localStorage !== "undefined" && localStorage.getItem(LS_IGNORED)) || "";
		} catch (e) { return ""; }
	}

	function setIgnoredVersion(v) {
		try {
			if (typeof localStorage !== "undefined") {
				if (v) { localStorage.setItem(LS_IGNORED, String(v)); }
				else { localStorage.removeItem(LS_IGNORED); }
			}
		} catch (e) {}
	}

	function collectChangelog(manifest, currentVer) {
		var out = [];
		var latest = manifest && typeof manifest.version === "string" ? manifest.version.trim() : "";
		if (manifest && Array.isArray(manifest.releases)) {
			for (var i = 0; i < manifest.releases.length; i++) {
				var rel = manifest.releases[i];
				if (!rel || typeof rel.version !== "string") { continue; }
				var rv = rel.version.trim();
				var cmpCur = compareVersions(rv, currentVer);
				var cmpMax = latest ? compareVersions(rv, latest) : 0;
				if (cmpCur > 0 && !(cmpMax > 0)) {
					var items = [];
					if (Array.isArray(rel.changes)) {
						for (var j = 0; j < rel.changes.length; j++) {
							var line = String(rel.changes[j] == null ? "" : rel.changes[j]).trim();
							if (line) { items.push(line); }
						}
					}
					out.push({
						version: rv,
						date: typeof rel.date === "string" ? rel.date.trim() : "",
						changes: items
					});
				}
			}
			out.sort(function (x, y) {
				var c = compareVersions(y.version, x.version);
				return isNaN(c) ? 0 : c;
			});
		}
		if (out.length === 0 && latest) {
			var fallbackChanges = [];
			if (manifest && Array.isArray(manifest.changes)) {
				for (var k = 0; k < manifest.changes.length; k++) {
					var fl = String(manifest.changes[k] == null ? "" : manifest.changes[k]).trim();
					if (fl) { fallbackChanges.push(fl); }
				}
			}
			out.push({
				version: latest,
				date: manifest && typeof manifest.releaseDate === "string" ? manifest.releaseDate.trim() : "",
				changes: fallbackChanges.length ? fallbackChanges : ["Includes bug fixes and performance updates."]
			});
		}
		return out;
	}

	function isHostedHttp() {
		return typeof location !== "undefined" && (location.protocol === "http:" || location.protocol === "https:");
	}

	function isFileProtocol() {
		return typeof location !== "undefined" && location.protocol === "file:";
	}

	function canUpdateInPlace() {
		try {
			return !!(isFileProtocol() && readMeta("webcraft-ota-pubkey") && root.__webcraftOtaCrypto &&
				typeof indexedDB !== "undefined" && indexedDB && state.otaManifestUrl);
		} catch (e) { return false; }
	}

	function isOfflineBuild() {
		try {
			if (root.__minecraftOfflineMode) { return true; }
			if (isFileProtocol()) { return true; }
			if (typeof document !== "undefined" && document.getElementById && (document.getElementById("p-wasm") || document.getElementById("p-xz"))) {
				return true;
			}
		} catch (e) {}
		return false;
	}

	function isSilentBuild() {
		try {
			// The bootloader chooses the variant before any sound index is decoded.
			if (canUpdateInPlace()) { return !readMeta("minecraft-has-sfx"); }
			if (root.__minecraftHasSounds === false) { return true; }
			if (root.__minecraftHasSounds === true) { return false; }
			var buildMeta = readMeta("minecraft-build", "").toLowerCase();
			if (buildMeta.indexOf("silent") >= 0) { return true; }
			if (buildMeta.indexOf("sound") >= 0) { return false; }
			if (readMeta("minecraft-has-sfx", "") === "1") { return false; }
		} catch (e) {}
		return false;
	}

	function fetchJsonWithTimeout(url, timeoutMs) {
		if (typeof fetch !== "function") { return Promise.reject(new Error("fetch unavailable")); }
		var ctrl = typeof AbortController === "function" ? new AbortController() : null;
		var timer = null;
		if (ctrl && timeoutMs > 0) {
			timer = setTimeout(function () { try { ctrl.abort(); } catch (e) {} }, timeoutMs);
		}
		var opts = { cache: "no-store", mode: "cors" };
		if (ctrl) { opts.signal = ctrl.signal; }
		// Publish the shared check promise before calling any host-provided fetch shim.
		return Promise.resolve().then(function () { return fetch(url, opts); }).then(function (resp) {
			if (!resp || !resp.ok) { throw new Error("HTTP " + (resp ? resp.status : 0)); }
			return resp.json();
		}).finally(function () {
			if (timer) { clearTimeout(timer); }
		});
	}

	async function configuredRelay() {
		try {
			if (!root.MinecraftWebModrinth && typeof root.__minecraftEnsureModrinth === "function") {
				await root.__minecraftEnsureModrinth();
			}
			var module = root.MinecraftWebModrinth;
			if (module && typeof module.hasConfiguredRelay === "function" && module.hasConfiguredRelay() &&
				typeof module.relayFetchOtaBytes === "function") return module;
		} catch (e) {}
		return null;
	}

	function httpsUrl(value, fallback, host) {
		try {
			var url = new URL(value);
			if (url.protocol === "https:" && !url.username && !url.password &&
				(!host || url.host === host)) return url.href;
		} catch (e) {}
		return fallback;
	}

	var currentVersion = root.__webcraftVersion || readMeta("webcraft-version", "26.3.1");
	var configuredFeed = root.__webcraftUpdateFeed || readMeta("webcraft-update-feed", DEFAULT_FEED);
	var configuredDownload = root.__webcraftDownloadUrl || readMeta("webcraft-download-url", DEFAULT_DOWNLOAD);
	var configuredOfflineHtml = root.__webcraftOfflineHtmlUrl || readMeta("webcraft-offline-url", DEFAULT_OFFLINE_HTML);
	var configuredOfflineSilentHtml = root.__webcraftOfflineSilentHtmlUrl || readMeta("webcraft-offline-silent-url", DEFAULT_OFFLINE_SILENT_HTML);
	var configuredOta = httpsUrl(readMeta("webcraft-ota-url"), DEFAULT_OTA);
	var configuredGithub = httpsUrl(readMeta("webcraft-github-url"), DEFAULT_GITHUB, "github.com");

	var state = {
		checked: false,
		checking: false,
		available: false,
		currentVersion: currentVersion,
		latestVersion: "",
		releaseDate: "",
		releases: [],
		downloadUrl: configuredDownload,
		offlineHtmlUrl: configuredOfflineHtml,
		offlineSilentHtmlUrl: configuredOfflineSilentHtml,
		otaManifestUrl: configuredOta,
		githubUrl: configuredGithub,
		ignored: false,
		error: ""
	};

	root.__webcraftVersion = currentVersion;
	root.__webcraftUpdateAvailable = false;
	root.__webcraftUpdateVersion = "";

	// The prompt is a screen of the game: it takes this request when its title screen is up.
	var promptRequested = false;
	// What a started update is doing, shown on that screen.
	var statusNote = "";
	var applying = false;

	function syncGlobals() {
		root.__webcraftUpdateAvailable = !!state.available;
		root.__webcraftUpdateVersion = state.available ? state.latestVersion : "";
	}

	function buildMockManifest(testParam) {
		var cur = parseVersion(currentVersion) || { major: 26, minor: 3, patch: 1 };
		var mockVer = (testParam && parseVersion(testParam))
			? testParam.trim()
			: (cur.major + "." + cur.minor + "." + (cur.patch + 1));
		return {
			schemaVersion: 1,
			version: mockVer,
			minecraftVersion: cur.major + "." + cur.minor,
			releaseDate: new Date().toISOString().slice(0, 10),
			downloadUrl: configuredDownload,
			offlineHtmlUrl: configuredOfflineHtml,
			offlineSilentHtmlUrl: configuredOfflineSilentHtml,
			releases: [
				{
					version: mockVer,
					date: new Date().toISOString().slice(0, 10),
					changes: [
						"Test update preview triggered via ?testupdate",
						"Verified changelog scrolling, Ignore persistence, and main menu corner button",
						"Confirm Update button reloads hosted builds or downloads updated offline HTML"
					]
				}
			]
		};
	}

	function applyManifest(manifest, forceShow) {
		if (!manifest || typeof manifest !== "object" || typeof manifest.version !== "string") {
			return false;
		}
		var remoteVer = manifest.version.trim();
		state.otaManifestUrl = httpsUrl(manifest.otaManifestUrl, configuredOta);
		state.githubUrl = httpsUrl(manifest.githubUrl, configuredGithub, "github.com");
		var cmp = compareVersions(remoteVer, currentVersion);
		if (!(cmp > 0)) {
			state.available = false;
			state.latestVersion = remoteVer;
			state.releases = [];
			syncGlobals();
			return false;
		}
		state.available = true;
		state.latestVersion = remoteVer;
		state.releaseDate = typeof manifest.releaseDate === "string" ? manifest.releaseDate.trim() : "";
		state.releases = collectChangelog(manifest, currentVersion);
		if (typeof manifest.downloadUrl === "string" && manifest.downloadUrl.trim()) {
			state.downloadUrl = manifest.downloadUrl.trim();
		}
		if (typeof manifest.offlineHtmlUrl === "string" && manifest.offlineHtmlUrl.trim()) {
			state.offlineHtmlUrl = manifest.offlineHtmlUrl.trim();
		}
		if (typeof manifest.offlineSilentHtmlUrl === "string" && manifest.offlineSilentHtmlUrl.trim()) {
			state.offlineSilentHtmlUrl = manifest.offlineSilentHtmlUrl.trim();
		}
		var ignoredVer = getIgnoredVersion();
		state.ignored = (ignoredVer === remoteVer);
		syncGlobals();
		if (forceShow || !state.ignored) {
			openPrompt();
		}
		return true;
	}

	function resolveCandidateUrls() {
		var custom = getQueryParam("updateurl");
		if (custom) { return [custom]; }
		var urls = [];
		// Standalone offline bundles have no sibling webcraft-version.json; skip the
		// same-origin probe there so self-hosted copies do not log a 404 before the feed.
		if (isHostedHttp() && readMeta("webcraft-local-version", "1") !== "0") {
			try {
				var localUrl = new URL("webcraft-version.json", location.href);
				localUrl.searchParams.set("t", String(Date.now()));
				urls.push(localUrl.href);
			} catch (e) {}
		}
		if (configuredFeed) {
			var sep = configuredFeed.indexOf("?") >= 0 ? "&" : "?";
			urls.push(configuredFeed + sep + "t=" + Date.now());
		}
		return urls;
	}

	var checkingPromise = null, forcePrompt = false;
	function checkNow(forceShow) {
		if (state.checking) {
			if (forceShow) { forcePrompt = true; }
			return checkingPromise;
		}
		if (state.checked && !forceShow) { return Promise.resolve(state.available); }
		var testParam = getQueryParam("testupdate");
		if (testParam !== null && testParam !== "0" && testParam !== "false") {
			state.checked = true;
			state.error = "";
			return Promise.resolve(applyManifest(buildMockManifest(testParam === "1" ? "" : testParam), !!forceShow));
		}
		if (getQueryParam("noupdate") === "1") {
			state.checked = true;
			return Promise.resolve(false);
		}
		var urls = resolveCandidateUrls();
		if (!urls.length) {
			state.checked = true;
			return Promise.resolve(false);
		}
		state.checking = true;
		forcePrompt = !!forceShow;
		state.error = "";

		async function fetchFeed() {
			// Checks are direct first. Load the optional tunnel only after all feeds fail.
			for (var pass = 0; pass < 2; pass++) {
				var relay = pass ? await configuredRelay() : null;
				if (pass && !relay) break;
				for (var url of urls) {
					try {
						var data;
						if (relay) {
							var res = await relay.relayFetchOtaBytes(url, { timeoutMs: FETCH_TIMEOUT_MS, maxBytes: 1048576 });
							if (!(res.status >= 200 && res.status < 300)) continue;
							data = JSON.parse(new TextDecoder().decode(res.bytes));
						} else {
							data = await fetchJsonWithTimeout(url, FETCH_TIMEOUT_MS);
						}
						if (data && typeof data.version === "string" && parseVersion(data.version)) {
							state.error = "";
							return data;
						}
					} catch (err) {
						state.error = err && err.message ? String(err.message) : "Network error";
					}
				}
			}
			return null;
		}

		checkingPromise = fetchFeed().then(function (manifest) {
			state.checking = false;
			state.checked = true;
			checkingPromise = null;
			return applyManifest(manifest, forcePrompt);
		});
		return checkingPromise;
	}

	function closePrompt() {
		promptRequested = false;
	}

	function ignoreUpdate() {
		if (state.latestVersion) {
			setIgnoredVersion(state.latestVersion);
			state.ignored = true;
		}
		closePrompt();
	}

	function clearCacheStore(dbName) {
		return new Promise(function (resolve) {
			try {
				if (typeof indexedDB === "undefined" || !indexedDB || !indexedDB.deleteDatabase) {
					resolve();
					return;
				}
				var req = indexedDB.deleteDatabase(dbName);
				var done = false;
				var finish = function () { if (!done) { done = true; resolve(); } };
				req.onsuccess = finish;
				req.onerror = finish;
				req.onblocked = finish;
				setTimeout(finish, 800);
			} catch (e) { resolve(); }
		});
	}

	async function fetchOtaResource(url, opts) {
		var relay = await configuredRelay();
		var progress = opts.onProgress || function () {};
		if (relay) {
			try {
				progress("relay", 0);
				var result = await relay.relayFetchOtaBytes(url, {
					maxBytes: opts.maxBytes, timeoutMs: opts.timeoutMs,
					onProgress: function (n) { progress("relay", n); }
				});
				if (result.status >= 200 && result.status < 300 && result.bytes.length <= opts.maxBytes) {
					progress("relay", result.bytes.length);
					return result.bytes;
				}
			} catch (e) {}
		}
		progress("direct", 0);
		var ctrl = typeof AbortController === "function" ? new AbortController() : null;
		var timer = ctrl && setTimeout(function () { ctrl.abort(); }, opts.timeoutMs);
		try {
			var resp = await fetch(url, { mode: "cors", cache: "no-store", signal: ctrl && ctrl.signal });
			if (!resp.ok) throw new Error("HTTP " + resp.status);
			if (!resp.body || typeof resp.body.getReader !== "function") {
				var bytes = new Uint8Array(await resp.arrayBuffer());
				if (bytes.length > opts.maxBytes) throw new Error("oversized response");
				progress("direct", bytes.length);
				return bytes;
			}
			var reader = resp.body.getReader(), out = new Uint8Array(opts.maxBytes), offset = 0;
			for (;;) {
				var part = await reader.read();
				if (part.done) return out.subarray(0, offset);
				if (offset + part.value.length > out.length) {
					if (ctrl) ctrl.abort();
					throw new Error("oversized response");
				}
				out.set(part.value, offset);
				offset += part.value.length;
				progress("direct", offset);
			}
		} finally { clearTimeout(timer); }
	}

	function writeTransaction(db, stores, write) {
		return new Promise(function (resolve, reject) {
			var tx = db.transaction(stores, "readwrite");
			tx.oncomplete = function () { resolve(); };
			tx.onabort = function () { reject(tx.error || new Error("OTA storage transaction aborted")); };
			try { write(tx); } catch (e) { tx.abort(); reject(e); }
		});
	}

	async function installChunks(db, manifest, variant, chunks, baseUrl) {
		var crypto = root.__webcraftOtaCrypto, store = root.__webcraftOtaStore;
		var active = root.__webcraftOtaActive;
		var embedded = active ? active.embeddedHashes : JSON.parse(readMeta("webcraft-ota-hashes", "{}"));
		var needed = new Map(), total = 0, done = 0;
		for (const [id, chunk] of Object.entries(chunks)) {
			const hash = chunk.sha256;
			const current = active && active.chunks[id] ? active.chunks[id].sha256 : embedded[id];
			// Only the original HTML survives storage eviction. Recheck cached
			// chunks even when the currently running version used the same hash.
			if (hash === embedded[id] || needed.has(hash)) continue;
			needed.set(hash, chunk);
			const cached = await store.get(db, "chunks", hash);
			if (cached) {
				const bytes = cached instanceof Uint8Array ? cached : new Uint8Array(cached);
				if (bytes.length === chunk.size && crypto.sha256Hex(bytes) === hash) {
					needed.set(hash, null);
					continue;
				}
			}
			if (current === hash) statusNote = "Restoring missing update data...";
			total += chunk.size;
		}
		function progress(via, n) {
			statusNote = (via === "relay" ? "Updating via relay" : "Updating directly") +
				" (" + ((done + n) / 1e6).toFixed(1) + " / " + (total / 1e6).toFixed(1) + " MB)...";
		}
		for (const [digest, part] of needed) {
			if (!part) continue;
			const raw = await fetchOtaResource(new URL(part.path, baseUrl).href, {
				maxBytes: part.size, timeoutMs: 120000, onProgress: progress
			});
			if (raw.length !== part.size) throw new Error("chunk size mismatch");
			if (crypto.sha256Hex(raw) !== digest) throw new Error("chunk SHA-256 mismatch");
			await writeTransaction(db, "chunks", function (tx) {
				tx.objectStore("chunks").put(raw, digest);
			});
			done += raw.length;
		}

		// Activation and pruning must commit together. Recheck the key set
		// inside the transaction in case another tab also finished an update.
		await writeTransaction(db, ["meta", "chunks"], function (tx) {
			var cache = tx.objectStore("chunks"), keys = cache.getAllKeys();
			keys.onsuccess = function () {
				var present = new Set(keys.result);
				for (var key of needed.keys()) {
					if (!present.has(key)) { tx.abort(); return; }
				}
				for (var old of present) {
					if (!needed.has(old)) cache.delete(old);
				}
				tx.objectStore("meta").put({ ...manifest, variant }, "active");
			};
		});
	}

	function openDownload(url, filename) {
		try {
			var a = document.createElement("a");
			a.href = url;
			a.target = "_blank";
			a.rel = "noopener noreferrer";
			if (filename) a.download = filename;
			document.body.appendChild(a);
			try { a.click(); } finally { document.body.removeChild(a); }
		} catch (e) {
			try { root.open(url, "_blank", "noopener,noreferrer"); } catch (e2) {}
		}
	}

	// Loaded after the vault capability was claimed. Only a live update can
	// issue this notification. Neither the event nor the API carries a vault callback.
	var pendingReload = null;
	function reloadUpdated(url) {
		var shell = root.MinecraftWeb;
		if (shell && shell.inWorld) {
			statusNote = "Update ready. Exit the world and reload to finish.";
			return;
		}
		if (root.__webcraftAuthVault && typeof root.dispatchEvent === "function" && typeof Event === "function") {
			var event = new Event("webcraft:update-reload", { cancelable: true });
			pendingReload = { event: event, version: url ? state.latestVersion : "" };
			try {
				if (!root.dispatchEvent(event)) return;
			} finally {
				pendingReload = null;
			}
		}
		if (shell && typeof shell.allowUnload === "function") shell.allowUnload();
		if (url) location.replace(url);
		else location.reload();
	}

	async function applyInPlaceOtaUpdate() {
		applying = true;
		try {
			statusNote = "Checking signed update...";
			var baseUrl = state.otaManifestUrl;
			var bytes = await fetchOtaResource(baseUrl, { maxBytes: 65536, timeoutMs: FETCH_TIMEOUT_MS });
			var manifest = JSON.parse(new TextDecoder().decode(bytes));
			var parsed = root.__webcraftOtaCrypto.verifyManifest(manifest, readMeta("webcraft-ota-pubkey"));
			if (!parsed) throw new Error("invalid Ed25519 signature");
			var variant = isSilentBuild() ? "silent" : "sound";
			var store = root.__webcraftOtaStore;
			var data = store.variantData(parsed, variant, currentVersion);
			var db = await store.open();
			try {
				await installChunks(db, manifest, variant, data.chunks, baseUrl);
			} finally { db.close(); }
			setIgnoredVersion("");
			try {
				localStorage.removeItem(LS_PENDING);
				localStorage.removeItem("minecraft-offline-cache.shards_v1");
				if (typeof root.__minecraftClearCacheHints === "function") {
					root.__minecraftClearCacheHints("minecraft-offline-cache.shards_v1");
				}
			} catch (e) {}
			try {
				if (typeof sessionStorage !== "undefined" && sessionStorage) {
					sessionStorage.removeItem("minecraft-web.webgpuFailed");
				}
			} catch (e) {}
			await clearCacheStore("minecraft-offline-cache");
			statusNote = "Updated to v" + parsed.version + "! Reloading...";
			reloadUpdated();
		} catch (err) {
			var reason = String(err && err.message || "unknown error").slice(0, 80);
			statusNote = "In-place update failed (" + reason + "). Opening GitHub page...";
			applying = false;
			openDownload(state.githubUrl || DEFAULT_GITHUB);
		}
	}

	function applyUpdate() {
		if (applying || !state.available) return;
		if (canUpdateInPlace()) return applyInPlaceOtaUpdate();
		if (!isHostedHttp() && isOfflineBuild()) {
			var silent = isSilentBuild();
			var targetUrl = silent
				? (state.offlineSilentHtmlUrl || DEFAULT_OFFLINE_SILENT_HTML)
				: (state.offlineHtmlUrl || state.downloadUrl || DEFAULT_DOWNLOAD);
			statusNote = "Replace the existing HTML file (same name and folder) to keep saves and Microsoft login.";
			var filename = /\.html(?:[?#]|$)/i.test(targetUrl)
				? (silent ? "webcraft-silent-" : "webcraft-") + state.latestVersion + ".html" : "";
			openDownload(targetUrl, filename);
			return;
		}
		applying = true;
		statusNote = "Clearing cached assets and reloading v" + state.latestVersion + "...";
		try {
			localStorage.removeItem("minecraft-web.shards_v1");
			localStorage.removeItem("minecraft-offline-cache.shards_v1");
			localStorage.removeItem(LS_IGNORED);
			if (typeof root.__minecraftClearCacheHints === "function") {
				root.__minecraftClearCacheHints("minecraft-web.shards_v1");
				root.__minecraftClearCacheHints("minecraft-offline-cache.shards_v1");
			}
		} catch (e) {}
		try {
			if (typeof sessionStorage !== "undefined" && sessionStorage) {
				sessionStorage.removeItem("minecraft-web.webgpuFailed");
			}
		} catch (e) {}
		return Promise.all([
			clearCacheStore("minecraft-web"),
			clearCacheStore("minecraft-offline-cache")
		]).then(function () {
			var u = new URL(location.href);
			u.searchParams.set("updated", state.latestVersion || String(Date.now()));
			reloadUpdated(u.href);
		});
	}

	function openPrompt() {
		if (!state.available) { return false; }
		promptRequested = true;
		return true;
	}

	function takePromptRequest() {
		var asked = promptRequested;
		promptRequested = false;
		return asked;
	}

	var api = {
		currentVersion: currentVersion,
		compareVersions: compareVersions,
		collectChangelog: collectChangelog,
		isAvailable: function () { return !!state.available; },
		getAvailableVersion: function () { return state.available ? state.latestVersion : ""; },
		getStatus: function () {
			return {
				checked: state.checked,
				checking: state.checking,
				available: state.available,
				currentVersion: state.currentVersion,
				latestVersion: state.latestVersion,
				releaseDate: state.releaseDate,
				releases: state.releases.slice(),
				downloadUrl: state.downloadUrl,
				offlineHtmlUrl: state.offlineHtmlUrl,
				offlineSilentHtmlUrl: state.offlineSilentHtmlUrl,
				isSilent: isSilentBuild(),
				ignored: state.ignored,
				isOffline: isOfflineBuild() && !isHostedHttp() && !canUpdateInPlace(),
				isOfflineFile: isOfflineBuild(),
				canInPlaceUpdate: canUpdateInPlace(),
				otaActive: !!root.__webcraftOtaActive,
				otaManifestUrl: state.otaManifestUrl,
				githubUrl: state.githubUrl,
				note: statusNote,
				error: state.error
			};
		},
		checkNow: checkNow,
		openPrompt: openPrompt,
		takePromptRequest: takePromptRequest,
		closePrompt: closePrompt,
		ignoreUpdate: ignoreUpdate,
		applyUpdate: applyUpdate
	};

	Object.defineProperty(api, "reloadVersion", {
		value: function (event) {
			return pendingReload && pendingReload.event === event ? pendingReload.version : null;
		}
	});
	Object.defineProperty(root, "WebcraftUpdater", { value: api, enumerable: true });

	// Schedule non-blocking check on opening once TitleScreen appears (with a safe fallback timer)
	try {
		var scheduled = false;
		var runInitialCheck = function () {
			if (scheduled) { return; }
			scheduled = true;
			setTimeout(function () { checkNow(false); }, 150);
		};
		if (root.MinecraftWeb && typeof root.MinecraftWeb.on === "function") {
			root.MinecraftWeb.on("title", function () {
				if (root.__webcraftOtaActive) {
					try { localStorage.removeItem(LS_PENDING); } catch (e) {}
				}
				runInitialCheck();
			});
		}
		if (typeof setTimeout === "function") {
			setTimeout(runInitialCheck, 4500);
		}
	} catch (e) {}
})(typeof window !== "undefined" ? window : (typeof globalThis !== "undefined" ? globalThis : null));
