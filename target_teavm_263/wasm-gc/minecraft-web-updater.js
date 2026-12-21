// minecraft-web by chiikabu (https://github.com/chiikabu)
// Auto-updater: checks webcraft-version.json on opening, asks the game to show its update screen
// (WebUpdateScreen, with the changelog), supports Ignore persistence, and exposes state for the
// TitleScreen corner button.
(function (root) {
	"use strict";
	if (!root || root.WebcraftUpdater) { return; }

	var LS_IGNORED = "webcraft.updater.ignoredVersion";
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

	function isOfflineBuild() {
		try {
			if (root.__minecraftOfflineMode) { return true; }
			if (typeof location !== "undefined" && location.protocol === "file:") { return true; }
			if (typeof document !== "undefined" && document.getElementById && (document.getElementById("p-wasm") || document.getElementById("p-xz"))) {
				return true;
			}
		} catch (e) {}
		return false;
	}

	function isSilentBuild() {
		try {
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
			if (timer) { clearTimeout(timer); }
			if (!resp || !resp.ok) { throw new Error("HTTP " + (resp ? resp.status : 0)); }
			return resp.json();
		}, function (err) {
			if (timer) { clearTimeout(timer); }
			throw err;
		});
	}

	var currentVersion = root.__webcraftVersion || readMeta("webcraft-version", "26.3.1");
	var configuredFeed = root.__webcraftUpdateFeed || readMeta("webcraft-update-feed", DEFAULT_FEED);
	var configuredDownload = root.__webcraftDownloadUrl || readMeta("webcraft-download-url", DEFAULT_DOWNLOAD);
	var configuredOfflineHtml = root.__webcraftOfflineHtmlUrl || readMeta("webcraft-offline-url", DEFAULT_OFFLINE_HTML);
	var configuredOfflineSilentHtml = root.__webcraftOfflineSilentHtmlUrl || readMeta("webcraft-offline-silent-url", DEFAULT_OFFLINE_SILENT_HTML);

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
		var hosted = false;
		try {
			hosted = typeof location !== "undefined" && (location.protocol === "http:" || location.protocol === "https:");
		} catch (e) {}
		if (hosted && !isOfflineBuild()) {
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

		function tryIndex(idx) {
			if (idx >= urls.length) { return null; }
			return fetchJsonWithTimeout(urls[idx], FETCH_TIMEOUT_MS).then(function (data) {
				if (data && typeof data.version === "string" && parseVersion(data.version)) {
					return data;
				}
				return tryIndex(idx + 1);
			}, function (err) {
				state.error = err && err.message ? String(err.message) : "Network error";
				return tryIndex(idx + 1);
			});
		}

		checkingPromise = tryIndex(0).then(function (manifest) {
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

	function applyUpdate() {
		var offline = isOfflineBuild();
		if (offline) {
			var silent = isSilentBuild();
			var targetUrl = silent
				? (state.offlineSilentHtmlUrl || DEFAULT_OFFLINE_SILENT_HTML)
				: (state.offlineHtmlUrl || state.downloadUrl || DEFAULT_DOWNLOAD);
			statusNote = "Opening download for v" + state.latestVersion + ". Open the downloaded file to finish updating.";
			try {
				var a = document.createElement("a");
				a.href = targetUrl;
				a.target = "_blank";
				a.rel = "noopener noreferrer";
				if (/\.html(?:[?#]|$)/i.test(targetUrl)) {
					a.download = (silent ? "webcraft-silent-" : "webcraft-") + state.latestVersion + ".html";
				}
				document.body.appendChild(a);
				a.click();
				document.body.removeChild(a);
			} catch (e) {
				try { window.open(targetUrl, "_blank", "noopener,noreferrer"); } catch (e2) {}
			}
			return;
		}
		statusNote = "Clearing cached assets and reloading v" + state.latestVersion + "...";
		try {
			if (typeof localStorage !== "undefined") {
				localStorage.removeItem("minecraft-web.shards_v1");
				localStorage.removeItem("minecraft-offline-cache.shards_v1");
				localStorage.removeItem(LS_IGNORED);
			}
		} catch (e) {}
		Promise.all([
			clearCacheStore("minecraft-web"),
			clearCacheStore("minecraft-offline-cache")
		]).then(function () {
			try {
				if (window.MinecraftWeb && typeof window.MinecraftWeb.allowUnload === "function") {
					window.MinecraftWeb.allowUnload();
				} else {
					window.__minecraftUnloadArmed = false;
				}
			} catch (e0) {}
			try {
				var u = new URL(location.href);
				u.searchParams.set("updated", state.latestVersion || String(Date.now()));
				location.replace(u.href);
			} catch (e) {
				location.reload();
			}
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
				isOffline: isOfflineBuild(),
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

	root.WebcraftUpdater = api;

	// Schedule non-blocking check on opening once TitleScreen appears (with a safe fallback timer)
	try {
		var scheduled = false;
		var runInitialCheck = function () {
			if (scheduled) { return; }
			scheduled = true;
			setTimeout(function () { checkNow(false); }, 150);
		};
		if (root.MinecraftWeb && typeof root.MinecraftWeb.on === "function") {
			root.MinecraftWeb.on("title", runInitialCheck);
		}
		if (typeof setTimeout === "function") {
			setTimeout(runInitialCheck, 4500);
		}
	} catch (e) {}
})(typeof window !== "undefined" ? window : (typeof globalThis !== "undefined" ? globalThis : null));
