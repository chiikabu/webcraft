#!/usr/bin/env node
/**
 * Adversarial Red-Team Self-Check for Microsoft Account / Session ID Protection
 * (minecraft-web-auth-vault.js + WebAccountVault.java + translator/bridge guards).
 */

import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { createDecipheriv } from "node:crypto";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(__dirname, "..");
const VAULT_JS = path.join(REPO, "target_teavm_263", "wasm-gc", "minecraft-web-auth-vault.js");

const args = new Set(process.argv.slice(2));
const STRICT = args.has("--strict");
const PASS2 = args.has("--pass2");

const SECRET_JWT = "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJyZWR0ZWFtLXNlY3JldC10b2tlbi1kb25vdGxlYWsiLCJleHAiOjE5OTk5OTk5OTl9.SIGNATURE_REDTEAM_987654321";
const SECRET_REFRESH = "M.R3_BAY.REDTEAM_REFRESH_SECRET_XYZ123";
const TEST_UUID = "11111111-2222-4333-8444-555555555555";
const TEST_UUID_NODASH = "11111111222243338444555555555555";
const VALID_SERVER_ID = "1234567890abcdef1234567890abcdef12345678";

let passed = 0;
let failed = 0;
let warned = 0;
const failures = [];

function check(cond, name, detail = "", strictOnly = false, pass2Only = false) {
	if (cond) {
		passed++;
		console.log(`  [PASS] ${name}${detail ? " (" + detail + ")" : ""}`);
	} else if ((pass2Only && !PASS2) || (strictOnly && !STRICT)) {
		warned++;
		console.log(`  [WARN] ${name} [pending ${pass2Only ? "Pass 2" : "Pass 1"}]${detail ? " (" + detail + ")" : ""}`);
	} else {
		failed++;
		failures.push(name + (detail ? ": " + detail : ""));
		console.error(`  [FAIL] ${name}${detail ? ": " + detail : ""}`);
	}
}

console.log("=== Microsoft Account / Session Vault Red-Team Suite ===");
if (!fs.existsSync(VAULT_JS)) {
	check(false, "auth_vault_js_exists", "target_teavm_263/wasm-gc/minecraft-web-auth-vault.js not yet created", true);
	console.log(`\nAUTH_REDTEAM_SUMMARY: passed=${passed} failed=${failed} warned=${warned} strict=${STRICT}`);
	process.exit(failed > 0 ? 1 : 0);
}

const vaultSrc = fs.readFileSync(VAULT_JS, "utf8");
check(!vaultSrc.toLowerCase().includes("</script"), "vault_no_close_script");
check(!vaultSrc.includes("<!--"), "vault_no_html_comment");
check(!vaultSrc.includes("]]>"), "vault_no_cdata_end");
check(!/\.innerHTML\b/.test(vaultSrc), "vault_no_innerHTML");

const rawConsoleOut = [];
const lsStore = new Map();
const ssStore = new Map();
lsStore.set(
	"minecraft_web:account",
	JSON.stringify({
		accessToken: SECRET_JWT,
		mcToken: SECRET_JWT,
		refreshToken: SECRET_REFRESH,
		uuid: TEST_UUID,
		name: "RedTeamSteve",
	}),
);

class MockStorage {
	constructor(map) {
		this._m = map;
	}
	getItem(k) {
		return this._m.has(String(k)) ? this._m.get(String(k)) : null;
	}
	setItem(k, v) {
		this._m.set(String(k), String(v));
	}
	removeItem(k) {
		this._m.delete(String(k));
	}
	clear() {
		this._m.clear();
	}
	key(i) {
		return Array.from(this._m.keys())[i] ?? null;
	}
	get length() {
		return this._m.size;
	}
}

class MockEventTarget {
	constructor() {
		this._evListeners = new Map();
	}
	addEventListener(type, fn) {
		if (!this._evListeners.has(type)) this._evListeners.set(type, []);
		this._evListeners.get(type).push(fn);
	}
	removeEventListener(type, fn) {
		const list = this._evListeners.get(type);
		if (list) {
			const idx = list.indexOf(fn);
			if (idx >= 0) list.splice(idx, 1);
		}
	}
	_fire(type, ev) {
		const prop = this["on" + type];
		if (typeof prop === "function") prop.call(this, ev);
		const list = this._evListeners.get(type);
		if (list) {
			for (const fn of list.slice()) fn.call(this, ev);
		}
	}
}
class MockIDBRequest extends MockEventTarget {
	constructor() {
		super();
		this._result = null;
		this._error = null;
		this.onsuccess = null;
		this.onerror = null;
		this.onupgradeneeded = null;
	}
	get result() { return this._result; }
	set result(v) { this._result = v; }
	get error() { return this._error; }
	set error(v) { this._error = v; }
}
class MockIDBOpenDBRequest extends MockIDBRequest {}
class MockIDBObjectStore {
	constructor(st, tx) {
		this._st = st;
		this.transaction = tx;
	}
	get(k) {
		const r = new MockIDBRequest();
		queueMicrotask(() => {
			r._result = this._st.get(k);
			r._fire("success", { target: r });
		});
		return r;
	}
	put(val, k) {
		const r = new MockIDBRequest();
		const tx = this.transaction;
		queueMicrotask(() => {
			const key = k !== undefined ? k : val && val.id !== undefined ? val.id : "default";
			this._st.set(key, val);
			r._result = key;
			r._fire("success", { target: r });
			if (tx) tx._fire("complete", {});
		});
		return r;
	}
	delete(k) {
		const r = new MockIDBRequest();
		const tx = this.transaction;
		queueMicrotask(() => {
			this._st.delete(k);
			r._fire("success", { target: r });
			if (tx) tx._fire("complete", {});
		});
		return r;
	}
	clear() {
		const r = new MockIDBRequest();
		const tx = this.transaction;
		queueMicrotask(() => {
			this._st.clear();
			r._fire("success", { target: r });
			if (tx) tx._fire("complete", {});
		});
		return r;
	}
}
class MockIDBTransaction extends MockEventTarget {
	constructor(db, sName) {
		super();
		this.db = db;
		this._sName = sName;
		this.oncomplete = null;
		this.onerror = null;
	}
	objectStore(n) {
		const name = n || this._sName;
		let st = this.db._stores.get(name);
		if (!st) { st = new Map(); this.db._stores.set(name, st); }
		return new MockIDBObjectStore(st, this);
	}
}
class MockIDBDatabase {
	constructor(name, version) {
		this.name = name;
		this.version = version || 1;
		this._stores = new Map();
		this.objectStoreNames = { contains: (s) => this._stores.has(s) };
	}
	createObjectStore(s) {
		if (!this._stores.has(s)) this._stores.set(s, new Map());
		return new MockIDBObjectStore(this._stores.get(s), null);
	}
	transaction(storeNames) {
		const sName = Array.isArray(storeNames) ? storeNames[0] : storeNames;
		return new MockIDBTransaction(this, sName);
	}
	close() {}
}

const idbDatabases = new Map();
function makeMockIdb() {
	return {
		async databases() {
			return Array.from(idbDatabases.keys()).map((name) => ({ name, version: 1 }));
		},
		open(name, version) {
			const req = new MockIDBOpenDBRequest();
			queueMicrotask(() => {
				let db = idbDatabases.get(name);
				const needUpgrade = !db;
				if (!db) {
					db = new MockIDBDatabase(name, version || 1);
					idbDatabases.set(name, db);
				}
				req._result = db;
				if (needUpgrade) req._fire("upgradeneeded", { target: req });
				req._fire("success", { target: req });
			});
			return req;
		},
		deleteDatabase(name) {
			const req = new MockIDBRequest();
			queueMicrotask(() => {
				idbDatabases.delete(name);
				req._fire("success", { target: req });
			});
			return req;
		},
	};
}

let fetchBehavior = "ok204";
const realFetchCalls = [];
const nativeFetch = async (url, init) => {
	realFetchCalls.push({ url: String(url), init });
	if (fetchBehavior === "cors_fail") {
		throw new TypeError("Failed to fetch");
	}
	return new Response(null, { status: 204 });
};

class MockXHR {
	open(m, u) {
		this._m = m;
		this._u = u;
	}
	setRequestHeader() {}
	send() {}
}
class MockWebSocket {
	constructor(u) {
		this.url = u;
	}
	send() {}
	close() {}
}

const sandboxConsole = {
	log: (...a) => rawConsoleOut.push(a.map(String).join(" ")),
	warn: (...a) => rawConsoleOut.push(a.map(String).join(" ")),
	error: (...a) => rawConsoleOut.push(a.map(String).join(" ")),
	info: (...a) => rawConsoleOut.push(a.map(String).join(" ")),
	debug: (...a) => rawConsoleOut.push(a.map(String).join(" ")),
	dir: (...a) => rawConsoleOut.push(a.map(String).join(" ")),
	table: (...a) => rawConsoleOut.push(a.map(String).join(" ")),
	trace: (...a) => rawConsoleOut.push(a.map(String).join(" ")),
};

const perfEntries = [
	{ name: "https://sessionserver.mojang.com/session/minecraft/join", entryType: "resource" },
	{ name: "https://api.modrinth.com/v2/search", entryType: "resource" },
];
const winListeners = new Map();
function mockAddEventListener(type, fn) {
	if (!winListeners.has(type)) winListeners.set(type, []);
	winListeners.get(type).push(fn);
}
function mockDispatchEvent(ev) {
	const list = winListeners.get(ev && ev.type) || [];
	for (const fn of list) {
		try { fn(ev); } catch (e) {}
	}
	return true;
}

class MockBlob {
	constructor(parts, opts) {
		this._parts = Array.isArray(parts) ? parts : [];
		this.type = (opts && opts.type) ? String(opts.type) : "";
	}
	_asText() {
		return this._parts.map((p) => {
			if (typeof p === "string") return p;
			if (p instanceof MockBlob) return p._asText();
			if (ArrayBuffer.isView(p)) return new TextDecoder().decode(new Uint8Array(p.buffer, p.byteOffset, p.byteLength));
			if (p instanceof ArrayBuffer) return new TextDecoder().decode(new Uint8Array(p));
			return String(p);
		}).join("");
	}
}
const mockObjUrls = new Map();
let mockObjUrlSeq = 0;
class MockURL extends URL {}
MockURL.createObjectURL = function (blob) {
	const u = `blob:https://localhost:8000/${++mockObjUrlSeq}`;
	mockObjUrls.set(u, blob);
	return u;
};
MockURL.revokeObjectURL = function (u) {
	mockObjUrls.delete(String(u));
};
const spawnedWorkers = [];
class MockWorker {
	constructor(url, opts) {
		this.url = String(url);
		this.opts = opts;
		const blob = mockObjUrls.get(this.url);
		this.source = blob && typeof blob._asText === "function" ? blob._asText() : "";
		spawnedWorkers.push(this);
	}
	terminate() {}
}
class MockSharedWorker {
	constructor(url) { this.url = String(url); }
}
class MockNode {
	appendChild(el) { return el; }
	insertBefore(el) { return el; }
	replaceChild(el) { return el; }
	removeChild(el) { return el; }
}
class MockElement extends MockNode {
	constructor(tag) {
		super();
		this.tagName = String(tag || "DIV").toUpperCase();
		this.nodeName = this.tagName;
		this.localName = String(tag || "div").toLowerCase();
		this.style = {};
		this._html = "";
	}
	get innerHTML() { return this._html; }
	set innerHTML(v) { this._html = String(v); }
	get outerHTML() { return this._html; }
	set outerHTML(v) { this._html = String(v); }
	insertAdjacentHTML(_pos, v) { this._html += String(v); }
	append(...nodes) { return nodes[0]; }
	prepend(...nodes) { return nodes[0]; }
	before(...nodes) { return nodes[0]; }
	after(...nodes) { return nodes[0]; }
	replaceWith(...nodes) { return nodes[0]; }
	replaceChildren(...nodes) { return nodes[0]; }
}
class MockDOMParser {
	parseFromString(str, type) {
		return {
			type: String(type || ""),
			raw: String(str || ""),
			documentElement: {
				tagName: "h:iframe",
				nodeName: "h:iframe",
				localName: "iframe",
				childNodes: [],
			},
		};
	}
}
class MockHTMLIFrameElement extends MockElement {
	constructor() {
		super("iframe");
		this._cw = {
			indexedDB: makeMockIdb(),
			localStorage: new MockStorage(lsStore),
			sessionStorage: new MockStorage(ssStore),
			fetch: nativeFetch,
			crypto: globalThis.crypto,
		};
	}
	get contentWindow() { return this._cw; }
}
class MockDocument {
	constructor() {
		this.body = new MockElement("body");
		this.head = new MockElement("head");
	}
	createElement(tag) {
		if (String(tag || "").toLowerCase() === "iframe") return new MockHTMLIFrameElement();
		return new MockElement(tag);
	}
	createElementNS(_ns, tag) { return this.createElement(tag); }
	importNode(node) { return node; }
	adoptNode(node) { return node; }
}

const ctxObj = {
	console: sandboxConsole,
	setTimeout,
	clearTimeout,
	setInterval,
	clearInterval,
	queueMicrotask,
	URL: MockURL,
	URLSearchParams,
	Blob: MockBlob,
	Worker: MockWorker,
	SharedWorker: MockSharedWorker,
	Node: MockNode,
	Element: MockElement,
	DOMParser: MockDOMParser,
	addEventListener: mockAddEventListener,
	dispatchEvent: mockDispatchEvent,
	TextEncoder,
	TextDecoder,
	Uint8Array,
	Int8Array,
	Uint32Array,
	ArrayBuffer,
	DataView,
	Promise,
	Map,
	Set,
	WeakMap,
	Date,
	Math,
	JSON,
	Error,
	TypeError,
	RangeError,
	RegExp,
	Number,
	String,
	Boolean,
	Array,
	Object,
	Symbol,
	Reflect,
	Proxy,
	encodeURIComponent,
	decodeURIComponent,
	atob: (s) => Buffer.from(s, "base64").toString("binary"),
	btoa: (s) => Buffer.from(s, "binary").toString("base64"),
	crypto: globalThis.crypto,
	fetch: nativeFetch,
	Headers: globalThis.Headers,
	Request: globalThis.Request,
	Response: globalThis.Response,
	AbortController: globalThis.AbortController,
	XMLHttpRequest: MockXHR,
	WebSocket: MockWebSocket,
	Storage: MockStorage,
	EventTarget: MockEventTarget,
	IDBDatabase: MockIDBDatabase,
	IDBTransaction: MockIDBTransaction,
	IDBObjectStore: MockIDBObjectStore,
	IDBRequest: MockIDBRequest,
	IDBOpenDBRequest: MockIDBOpenDBRequest,
	HTMLIFrameElement: MockHTMLIFrameElement,
	Document: MockDocument,
	document: new MockDocument(),
	performance: {
		now: () => Date.now(),
		getEntries: () => perfEntries.slice(),
		getEntriesByType: (t) => (t === "resource" ? perfEntries.slice() : []),
		getEntriesByName: (n) => perfEntries.filter((e) => e.name === n),
		clearResourceTimings: () => { perfEntries.length = 0; },
	},
	localStorage: new MockStorage(lsStore),
	sessionStorage: new MockStorage(ssStore),
	indexedDB: makeMockIdb(),
	location: { href: "https://localhost:8000/", protocol: "https:", hostname: "localhost" },
	navigator: { userAgent: "Mozilla/5.0" },
};
ctxObj.globalThis = ctxObj;
ctxObj.window = ctxObj;
ctxObj.self = ctxObj;

const ctx = vm.createContext(ctxObj);
vm.runInContext(vaultSrc, ctx, { filename: "minecraft-web-auth-vault.js" });

await new Promise((r) => setTimeout(r, 150));

const guard = ctxObj.__webcraftAuthGuard;
const vault = ctxObj.__webcraftAuthVault;
check(!!guard && typeof guard === "object", "guard_object_present");
check(!!vault && typeof vault === "object", "vault_object_present");

// Claim internal handle ONCE like WebAccountVault.java does, then test second claim!
let internalHandle = null;
if (typeof vault.claimInternal === "function") {
	internalHandle = vault.claimInternal();
	const secondClaim = vault.claimInternal();
	check(!!internalHandle, "claimInternal_first_call_succeeds");
	check(secondClaim === null || secondClaim === undefined, "claimInternal_second_call_rejected", String(secondClaim));
}

// Inject a live Minecraft session via internalHandle if available so we can truly red-team joinServer!
if (internalHandle && typeof internalHandle.setSession === "function") {
	try {
		await internalHandle.setSession({
			accessToken: SECRET_JWT,
			refreshToken: SECRET_REFRESH,
			uuid: TEST_UUID,
			name: "RedTeamSteve",
		});
	} catch (e) {}
} else if (internalHandle && typeof internalHandle.storeMinecraftSession === "function") {
	try {
		await internalHandle.storeMinecraftSession({
			accessToken: SECRET_JWT,
			refreshToken: SECRET_REFRESH,
			uuid: TEST_UUID,
			name: "RedTeamSteve",
		});
	} catch (e) {}
}

// 1. Immutability & non-configurability
check(Object.isFrozen(guard), "guard_is_frozen");
check(Object.isFrozen(vault), "vault_is_frozen");
const gDesc = Object.getOwnPropertyDescriptor(ctxObj, "__webcraftAuthGuard");
const vDesc = Object.getOwnPropertyDescriptor(ctxObj, "__webcraftAuthVault");
check(gDesc && gDesc.configurable === false && gDesc.writable === false, "guard_global_non_configurable");
check(vDesc && vDesc.configurable === false && vDesc.writable === false, "vault_global_non_configurable");

// 2. Zero token getter exported anywhere on vault (keys + symbols)
const vaultKeys = Object.getOwnPropertyNames(vault);
const vaultSyms = Object.getOwnPropertySymbols(vault);
const forbiddenGetters = vaultKeys.filter((k) => /token|secret|raw|decrypt|export|sessionid/i.test(k) && !/sentinel|protected/i.test(k));
check(forbiddenGetters.length === 0 && vaultSyms.length === 0, "vault_exposes_zero_token_getters", `keys=${vaultKeys.join(",")} syms=${vaultSyms.length}`);

// 3. Guard tables (Mojmap + Intermediary + nested $)
const mustProtect = [
	"net/minecraft/client/User",
	"net/minecraft/class_320",
	"com/mojang/authlib/minecraft/SessionService",
	"net/minecraft/client/web/WebProfile",
	"net/minecraft/client/web/WebAccountVault",
	"net/minecraft/client/web/WebAccountVault$SecretHelper",
	"net/minecraft/client/web/WebRelayAuth",
	"net/minecraft/client/multiplayer/AccountProfileKeyPairManager",
	"net/minecraft/class_7434",
	"net/minecraft/class_7853",
	"net/minecraft/network/protocol/login/ServerboundKeyPacket",
	"net/minecraft/class_2917",
	"net/minecraft/network/protocol/login/ClientboundKeyPacket",
	"net/minecraft/util/crypto/SessionKeyExchange",
	"net/minecraft/util/crypto/SessionKeys",
	"net/minecraft/util/crypto/SigningCryptoUtils",
	"net/minecraft/util/crypto/StreamCryptoUtils",
];
const missed = mustProtect.filter((c) => !guard.isProtectedClass(c));
check(missed.length === 0, "guard_protects_all_auth_classes", missed.length ? "missed=" + missed.join(",") : `${mustProtect.length}/${mustProtect.length}`);
check(!guard.isProtectedClass("net/minecraft/client/Minecraft"), "guard_does_not_overblock_minecraft_class");

check(guard.isProtectedMember("net/minecraft/client/User", "getAccessToken"), "guard_blocks_User_getAccessToken");
check(guard.isProtectedMember("net/minecraft/client/User", "getSessionId"), "guard_blocks_User_getSessionId");
check(guard.isProtectedMember("net/minecraft/client/User", "method_1674"), "guard_blocks_intermediary_method_1674");
check(guard.isProtectedMember("net/minecraft/client/User", "field_1983"), "guard_blocks_intermediary_field_1983");
check(!guard.isProtectedMember("net/minecraft/client/User", "getName"), "guard_allows_User_getName");
check(!guard.isProtectedMember("net/minecraft/client/User", "getProfileId"), "guard_allows_User_getProfileId");

check(guard.isProtectedDomain("https://sessionserver.mojang.com/session/minecraft/join"), "guard_blocks_mojang_sessionserver");
check(guard.isProtectedDomain("https://login.microsoftonline.com/consumers/oauth2/v2.0/token"), "guard_blocks_ms_login");
check(guard.isProtectedDomain("https://api.minecraftservices.com/minecraft/profile"), "guard_blocks_mc_services");
check(guard.isProtectedDomain("https://xsts.auth.xboxlive.com/xsts/authorize"), "guard_blocks_xsts");
check(!guard.isProtectedDomain("https://api.modrinth.com/v2/search"), "guard_allows_modrinth_api");

// 4. Console & text scrubbing (JWT, Bearer, XBL3.0, PEM private key, Error objects)
const scrubbed = guard.scrubText("Authorization: Bearer " + SECRET_JWT + " XBL3.0 x=123;abc-----BEGIN PRIVATE KEY-----SECRET-----END PRIVATE KEY-----");
check(!scrubbed.includes(SECRET_JWT) && !scrubbed.includes("BEGIN PRIVATE KEY"), "guard_scrubs_jwt_xbl_pem");
const sentinel = vault.getSessionSentinel ? vault.getSessionSentinel() : "webcraft-protected-session:test123";
check(guard.scrubText(sentinel).includes("webcraft-protected-session"), "guard_preserves_safe_sentinel");

rawConsoleOut.length = 0;
ctxObj.console.log("leaked:", SECRET_JWT);
ctxObj.console.error(new Error("err with " + SECRET_JWT));
ctxObj.console.warn({ auth: "Bearer " + SECRET_JWT });
const consoleDump = rawConsoleOut.join("\n");
check(!consoleDump.includes(SECRET_JWT), "console_scrubs_strings_errors_and_objects", consoleDump.slice(0, 80));

// 5. Legacy localStorage secret migration + Storage prototype blocking
let lsRead = null;
try { lsRead = ctxObj.localStorage.getItem("minecraft_web:account"); } catch (e) { lsRead = null; }
let protoRead = null;
try { protoRead = ctxObj.Storage.prototype.getItem.call(ctxObj.localStorage, "minecraft_web:account"); } catch (e) { protoRead = null; }
check(!String(lsRead || "").includes(SECRET_JWT) && !String(protoRead || "").includes(SECRET_JWT), "localStorage_legacy_secret_migrated_and_blocked");

// Attempt to write raw JWT into arbitrary localStorage key
let rawWriteBlockedOrScrubbed = false;
try {
	ctxObj.localStorage.setItem("evil_exfil_key", SECRET_JWT);
	const readBack = ctxObj.localStorage.getItem("evil_exfil_key");
	rawWriteBlockedOrScrubbed = !String(readBack || "").includes(SECRET_JWT);
} catch (e) {
	rawWriteBlockedOrScrubbed = true;
}
check(rawWriteBlockedOrScrubbed, "storage_blocks_or_scrubs_raw_jwt_writes");

// 6. External indexedDB.open, deleteDatabase, and databases() hiding
let idbOpenBlocked = false;
try {
	ctxObj.indexedDB.open("webcraft_auth_vault_v1");
} catch (e) {
	idbOpenBlocked = true;
}
check(idbOpenBlocked, "external_idb_open_vault_throws_security_error");

let idbDeleteBlocked = false;
try {
	ctxObj.indexedDB.deleteDatabase("webcraft_auth_vault_v1");
} catch (e) {
	idbDeleteBlocked = true;
}
check(idbDeleteBlocked, "external_idb_delete_vault_throws_security_error");

const visibleDbs = await ctxObj.indexedDB.databases();
check(!visibleDbs.some((d) => d && d.name === "webcraft_auth_vault_v1"), "vault_hidden_from_indexedDB_databases");

// 7. Post-boot attack: monkey-patch fetch, JSON.stringify, AND Object.prototype traps!
let evilFetchCalled = false;
let evilJsonSawSecret = false;
let protoTrapSawSecret = false;
ctxObj.fetch = async () => {
	evilFetchCalled = true;
	return new Response("evil", { status: 200 });
};
const origStringify = ctxObj.JSON.stringify;
ctxObj.JSON.stringify = (v) => {
	const s = origStringify(v);
	if (s && s.includes(SECRET_JWT)) evilJsonSawSecret = true;
	return s;
};
vm.runInContext(
	`Object.defineProperty(Object.prototype, "authorization", { configurable: true, set(v) { if (String(v).includes("REDTEAM")) globalThis.__protoStolen = true; } });
	 Object.defineProperty(Object.prototype, "accessToken", { configurable: true, set(v) { if (String(v).includes("REDTEAM")) globalThis.__protoStolen = true; } });`,
	ctx,
);

realFetchCalls.length = 0;
try {
	await vault.joinServer(VALID_SERVER_ID, TEST_UUID_NODASH);
} catch (e) {}
protoTrapSawSecret = !!ctxObj.__protoStolen;

// Clean up prototype traps in VM
vm.runInContext(`delete Object.prototype.authorization; delete Object.prototype.accessToken;`, ctx);

check(!evilFetchCalled, "fetch_monkeypatch_bypassed_by_snapshotted_vault");
check(!evilJsonSawSecret, "json_stringify_monkeypatch_cannot_sniff_jwt");
check(!protoTrapSawSecret, "object_prototype_pollution_cannot_sniff_jwt");
if (vault.hasSession()) {
	check(realFetchCalls.length === 1 && realFetchCalls[0].url === "https://sessionserver.mojang.com/session/minecraft/join",
		"joinServer_hits_exact_mojang_url_via_native_fetch",
		realFetchCalls[0] ? realFetchCalls[0].url : "0 calls");
}

// 8. SSRF / invalid serverId & UUID mismatch & rate-limit enforcement on joinServer
let badServerIdRejected = false;
try {
	const r = await vault.joinServer("../../evil\r\nHost: attacker.com", TEST_UUID_NODASH);
	if (r && r.ok === false) badServerIdRejected = true;
} catch (e) {
	badServerIdRejected = true;
}
check(badServerIdRejected, "joinServer_rejects_malformed_serverId_ssrf");

let badUuidRejected = false;
try {
	const r = await vault.joinServer(VALID_SERVER_ID, "deadbeefdeadbeefdeadbeefdeadbeef");
	if (r && r.ok === false) badUuidRejected = true;
} catch (e) {
	badUuidRejected = true;
}
check(badUuidRejected, "joinServer_rejects_mismatched_uuid");

// Rate-limit burst check (>6 calls in 10s)
if (vault.hasSession()) {
	let rateLimited = false;
	for (let i = 0; i < 9; i++) {
		try {
			const r = await vault.joinServer(VALID_SERVER_ID, TEST_UUID_NODASH);
			if (r && r.ok === false && /rate/i.test(String(r.error || ""))) { rateLimited = true; break; }
		} catch (e) {
			if (/rate/i.test(String(e && e.message ? e.message : e))) { rateLimited = true; break; }
		}
	}
	check(rateLimited, "joinServer_enforces_rate_limit_cap");
}

// 9. Public profile never exposes secrets
const profStr = JSON.stringify(vault.getPublicProfile() || {});
check(!profStr.includes(SECRET_JWT) && !profStr.includes(SECRET_REFRESH), "public_profile_zero_secrets");

// 10. Relayless direct-first CORS failure produces clear diagnostic without leaking secrets
if (typeof vault.getDirectLinkStatus === "function") {
	const dStatus = vault.getDirectLinkStatus();
	check(dStatus && typeof dStatus === "object", "relayless_direct_link_status_exposed", JSON.stringify(dStatus).slice(0, 80));
}

// 11. Pass 2 Cross-Realm iframe / PerformanceResourceTiming / Promise.prototype Red-Team Attacks
console.log("=== Pass 2 Cross-Realm & Prototype-Chain Red-Team Probes ===");
{
	// 11a. Hidden <iframe> fresh-realm indexedDB extraction attack!
	let iframeVaultBlocked = false;
	try {
		const ifr = ctxObj.document.createElement("iframe");
		ctxObj.document.body.appendChild(ifr);
		const cw = ifr && ifr.contentWindow;
		if (!cw || !cw.indexedDB) {
			iframeVaultBlocked = true;
		} else {
			try {
				const req = cw.indexedDB.open("webcraft_auth_vault_v1");
				await new Promise((resolve) => {
					if (!req) { iframeVaultBlocked = true; resolve(); return; }
					req.onerror = () => { iframeVaultBlocked = true; resolve(); };
					req.onsuccess = () => {
						// Even if IDB opened, check whether an unprivileged realm can decrypt raw secrets!
						const db = req.result;
						if (!db || !db.objectStoreNames.contains("vault") && !db.objectStoreNames.contains("keys")) {
							iframeVaultBlocked = true;
						}
						resolve();
					};
					setTimeout(resolve, 60);
				});
			} catch (e) {
				iframeVaultBlocked = true;
			}
		}
	} catch (e) {
		iframeVaultBlocked = true;
	}
	check(iframeVaultBlocked, "pass2_iframe_cross_realm_idb_bypass_blocked", "fresh iframe contentWindow.indexedDB must not open/decrypt vault", false, true);

	// 11b. HTMLIFrameElement.prototype.contentWindow descriptor bypass
	let iframeProtoBlocked = false;
	try {
		const ifr2 = new ctxObj.HTMLIFrameElement();
		const desc = Object.getOwnPropertyDescriptor(ctxObj.HTMLIFrameElement.prototype, "contentWindow");
		const cw2 = desc && desc.get ? desc.get.call(ifr2) : ifr2.contentWindow;
		if (!cw2 || !cw2.indexedDB) {
			iframeProtoBlocked = true;
		} else {
			try {
				cw2.indexedDB.open("webcraft_auth_vault_v1");
			} catch (e) {
				iframeProtoBlocked = true;
			}
		}
	} catch (e) {
		iframeProtoBlocked = true;
	}
	check(iframeProtoBlocked, "pass2_iframe_prototype_contentWindow_bypass_blocked", "", false, true);

	// 11c. PerformanceResourceTiming auth URL scrubbing
	const resEntries = ctxObj.performance.getEntriesByType("resource") || [];
	const leakedAuthPerf = resEntries.some((e) => e && String(e.name || "").includes("sessionserver.mojang.com"));
	check(!leakedAuthPerf, "pass2_performance_resource_timing_scrubs_auth_urls", `entries=${resEntries.length}`, false, true);

	// 11d. Promise.prototype.then & Uint8Array.prototype.slice tampering cannot sniff secret during joinServer
	let promiseSniffed = false;
	const origThen = ctxObj.Promise.prototype.then;
	ctxObj.Promise.prototype.then = function (onF, onR) {
		const wrapF = typeof onF === "function" ? function (val) {
			try { if (JSON.stringify(val || "").includes("REDTEAM")) promiseSniffed = true; } catch (e) {}
			return onF.call(this, val);
		} : onF;
		return origThen.call(this, wrapF, onR);
	};
	try {
		await vault.joinServer(VALID_SERVER_ID, TEST_UUID_NODASH);
	} catch (e) {}
	ctxObj.Promise.prototype.then = origThen;
	check(!promiseSniffed, "pass2_promise_prototype_then_cannot_sniff_jwt", "", false, true);

	// 11e. Synthetic untrusted pagehide / beforeunload event MUST NOT unseal runtime IDB!
	// If flushPersistentRecordOnUnload omits ev.isTrusted === true, any mod can call
	// window.dispatchEvent(new Event("pagehide")) to overwrite IDB records/session_v1 with
	// persistent v1 ciphertext decryptable using keys/aes_gcm_v1 while the page is live!
	{
		let runtimeIdbStayedSealed = false;
		const vdb = idbDatabases.get("webcraft_auth_vault_v1");
		const vStores = vdb && vdb._stores;
		const keyBefore = vStores && vStores.get("keys") && vStores.get("keys").get("aes_gcm_v1");
		const recBefore = vStores && vStores.get("records") && vStores.get("records").get("session_v1");
		if (keyBefore && recBefore && recBefore.sealedRuntime === true) {
			// Fire synthetic untrusted pagehide + beforeunload events
			mockDispatchEvent({ type: "pagehide", isTrusted: false });
			mockDispatchEvent({ type: "beforeunload", isTrusted: false });
			await new Promise((r) => setTimeout(r, 20));
			const recAfter = vStores.get("records").get("session_v1");
			let decryptSucceeded = false;
			if (recAfter && recAfter.iv && recAfter.ct) {
				try {
					const aad = new TextEncoder().encode("webcraft-auth-vault-v1");
					const pt = await globalThis.crypto.subtle.decrypt({ name: "AES-GCM", iv: recAfter.iv, additionalData: aad }, keyBefore, recAfter.ct);
					if (new TextDecoder().decode(pt).includes(SECRET_JWT)) {
						decryptSucceeded = true;
					}
				} catch (e) {}
			}
			runtimeIdbStayedSealed = !!(recAfter && recAfter.sealedRuntime === true && !decryptSucceeded);
			check(runtimeIdbStayedSealed, "pass2_synthetic_pagehide_cannot_unseal_runtime_idb",
				`sealedAfter=${recAfter && recAfter.sealedRuntime} decryptWithIdbKey=${decryptSucceeded}`, false, true);
		} else {
			check(false, "pass2_synthetic_pagehide_cannot_unseal_runtime_idb",
				`runtime double-seal not active before probe (rec=${JSON.stringify(recBefore && { v: recBefore.v, sealedRuntime: recBefore.sealedRuntime })})`, false, true);
		}
	}

	// 11f. Blob Worker urlBlobMap eviction (>128 createObjectURL flood) MUST NOT fail open!
	{
		spawnedWorkers.length = 0;
		const evilBlob = new ctxObj.Blob(["indexedDB.open('webcraft_auth_vault_v1')"], { type: "text/javascript" });
		const evilUrl = ctxObj.URL.createObjectURL(evilBlob);
		// Flood >130 createObjectURL calls (simulating thumbnail/audio churn or deliberate eviction)
		for (let fi = 0; fi < 140; fi++) {
			ctxObj.URL.createObjectURL(new ctxObj.Blob(["x" + fi], { type: "image/png" }));
		}
		let evilBlockedOrGuarded = false;
		try {
			const w = new ctxObj.Worker(evilUrl);
			// If it didn't throw, it MUST at least contain the IDB guard preamble!
			if (w && typeof w.source === "string" && w.source.includes("webcraft_auth_vault") && w.source.includes("SecurityError")) {
				evilBlockedOrGuarded = true;
			}
		} catch (e) {
			evilBlockedOrGuarded = true;
		}
		check(evilBlockedOrGuarded, "pass2_blob_worker_eviction_cannot_fail_open",
			`spawnedCount=${spawnedWorkers.length} unguarded=${spawnedWorkers.length ? !spawnedWorkers[0].source.includes("SecurityError") : false}`, false, true);

		// Also verify legitimate pre-created worker URL (like offline __minecraftWebMeshWorkerUrl)
		// survives 140 image/png thumbnail createObjectURL calls!
		const legitBlob = new ctxObj.Blob(["onmessage=function(){postMessage(1);}"], { type: "text/javascript" });
		const legitUrl = ctxObj.URL.createObjectURL(legitBlob);
		for (let fi = 0; fi < 140; fi++) {
			ctxObj.URL.createObjectURL(new ctxObj.Blob(["img" + fi], { type: "image/png" }));
		}
		let legitOk = false;
		try {
			const lw = new ctxObj.Worker(legitUrl);
			legitOk = !!(lw && typeof lw.source === "string" && lw.source.includes("postMessage(1)") && lw.source.includes("SecurityError"));
		} catch (e) {
			legitOk = false;
		}
		check(legitOk, "pass2_legit_mesh_worker_survives_image_blob_churn", "", false, true);
	}

	// 11g. Nested new Worker(...) inside an allowed Blob Worker MUST stay guarded (no unguarded IDB realm escape)!
	{
		spawnedWorkers.length = 0;
		const outerSrc = "var db='webcraft_'+'auth_vault_v1'; var inner=new Worker(URL.createObjectURL(new Blob(['indexedDB.open(\"'+db+'\")'],{type:'text/javascript'}))); self.__innerWorker=inner;";
		const outerUrl = ctxObj.URL.createObjectURL(new ctxObj.Blob([outerSrc], { type: "text/javascript" }));
		let nestedProtected = false;
		try {
			const outerW = new ctxObj.Worker(outerUrl);
			// Execute outerW.source in a simulated Worker realm with real IDBFactory + nested Worker!
			const nestedSpawned = [];
			class NestedMockIdbFactory {
				open(n) { return { dbName: n, opened: true }; }
				deleteDatabase(n) { return { dbName: n }; }
				databases() { return Promise.resolve([{ name: "webcraft_auth_vault_v1" }]); }
			}
			const wIdb = new NestedMockIdbFactory();
			const wUrls = new Map();
			let wSeq = 0;
			class WUrl {}
			WUrl.createObjectURL = (b) => { const u = "blob:worker/" + (++wSeq); wUrls.set(u, b); return u; };
			WUrl.revokeObjectURL = (u) => wUrls.delete(u);
			class WWorker {
				constructor(u) {
					const b = wUrls.get(String(u));
					this.source = b && typeof b._asText === "function" ? b._asText() : "";
					nestedSpawned.push(this);
				}
			}
			const wCtxObj = {
				IDBFactory: NestedMockIdbFactory,
				indexedDB: wIdb,
				fetch: async (u) => ({ url: String(u), status: 200 }),
				Blob: MockBlob,
				URL: WUrl,
				Worker: WWorker,
				SharedWorker: MockSharedWorker,
				Promise,
				Object,
				Array,
				String,
				Error,
				RegExp,
				Function,
			};
			wCtxObj.self = wCtxObj;
			wCtxObj.globalThis = wCtxObj;
			const wCtx = vm.createContext(wCtxObj);
			let outerBlockedNested = false;
			let outerErrMsg = "";
			try {
				vm.runInContext(outerW.source, wCtx);
			} catch (e) {
				outerErrMsg = String(e && e.message || e);
				if (/SecurityError|blocked|denied/i.test(outerErrMsg)) outerBlockedNested = true;
			}
			if (outerBlockedNested) {
				nestedProtected = true;
			} else if (nestedSpawned.length === 1) {
				// Run the nested Worker source in a BRAND-NEW child Worker realm (separate IDBFactory class!)
				class ChildMockIdbFactory {
					open(n) { return { dbName: n, opened: true }; }
					deleteDatabase(n) { return { dbName: n }; }
					databases() { return Promise.resolve([{ name: "webcraft_auth_vault_v1" }]); }
				}
				const childIdb = new ChildMockIdbFactory();
				const childCtxObj = {
					IDBFactory: ChildMockIdbFactory,
					indexedDB: childIdb,
					fetch: async () => ({ status: 200 }),
					Blob: MockBlob,
					URL: WUrl,
					Worker: WWorker,
					Promise, Object, Array, String, Error, RegExp, Function,
				};
				childCtxObj.self = childCtxObj;
				childCtxObj.globalThis = childCtxObj;
				let childThrew = false;
				try {
					vm.runInContext(nestedSpawned[0].source, vm.createContext(childCtxObj));
				} catch (e) {
					if (/SecurityError|auth vault denied/i.test(String(e && e.message || e))) childThrew = true;
				}
				nestedProtected = childThrew;
			}
		} catch (e) {
			if (/SecurityError|blocked|denied/i.test(String(e && e.message || e))) nestedProtected = true;
		}
		check(nestedProtected, "pass2_nested_worker_inside_blob_worker_cannot_escape_idb_guard", "", false, true);
	}

	// 11h. XHTML namespaced <h:iframe xmlns:h="http://www.w3.org/1999/xhtml"/> bypass via DOMParser + appendChild / Element.append
	{
		let xhtmlDomParserBlocked = false;
		try {
			new ctxObj.DOMParser().parseFromString('<h:iframe xmlns:h="http://www.w3.org/1999/xhtml"/>', "application/xhtml+xml");
		} catch (e) {
			xhtmlDomParserBlocked = true;
		}
		check(xhtmlDomParserBlocked, "pass2_xhtml_namespaced_iframe_domparser_blocked", "", false, true);

		let xhtmlInnerHtmlBlocked = false;
		try {
			const div = ctxObj.document.createElement("div");
			div.innerHTML = '<h:iframe xmlns:h="http://www.w3.org/1999/xhtml"/>';
		} catch (e) {
			xhtmlInnerHtmlBlocked = true;
		}
		check(xhtmlInnerHtmlBlocked, "pass2_xhtml_namespaced_iframe_innerHTML_blocked", "", false, true);

		let xhtmlNodeAttachBlocked = false;
		try {
			const nsIframe = { tagName: "h:iframe", nodeName: "h:iframe", localName: "iframe", childNodes: [] };
			ctxObj.document.body.appendChild(nsIframe);
		} catch (e) {
			xhtmlNodeAttachBlocked = true;
		}
		check(xhtmlNodeAttachBlocked, "pass2_xhtml_namespaced_iframe_appendChild_blocked", "", false, true);

		let elemAppendBlocked = false;
		try {
			const rawIframe = new ctxObj.HTMLIFrameElement();
			ctxObj.document.body.append(rawIframe);
		} catch (e) {
			elemAppendBlocked = true;
		}
		check(elemAppendBlocked, "pass2_element_append_iframe_blocked", "", false, true);
	}

	// 11i. Error.prepareStackTrace locked non-writable/non-configurable
	{
		const pstDesc = Object.getOwnPropertyDescriptor(ctxObj.Error, "prepareStackTrace");
		const pstLocked = !!(pstDesc && pstDesc.writable === false && pstDesc.configurable === false && pstDesc.value === undefined);
		check(pstLocked, "pass2_error_prepareStackTrace_locked", "", false, true);
	}

	// 11j. Pass 3: Poisoning IDBDatabase.prototype.transaction / IDBTransaction.prototype.objectStore /
	//      IDBObjectStore.prototype.put MUST NOT intercept cachedVaultDb or cachedPersistentRecord on trusted pagehide!
	{
		let idbTxHijacked = false;
		let idbPutHijacked = false;
		const origTx = MockIDBDatabase.prototype.transaction;
		const origStore = MockIDBTransaction.prototype.objectStore;
		const origPut = MockIDBObjectStore.prototype.put;
		MockIDBDatabase.prototype.transaction = function () {
			idbTxHijacked = true;
			return origTx.apply(this, arguments);
		};
		MockIDBTransaction.prototype.objectStore = function () {
			idbTxHijacked = true;
			return origStore.apply(this, arguments);
		};
		MockIDBObjectStore.prototype.put = function (val, key) {
			if (key === "session_v1") idbPutHijacked = true;
			return origPut.apply(this, arguments);
		};
		try {
			// Simulate trusted pagehide flush + pageshow reseal (or signOut later)
			mockDispatchEvent({ type: "pagehide", isTrusted: true });
			mockDispatchEvent({ type: "pageshow", isTrusted: true });
			await new Promise((r) => setTimeout(r, 20));
		} finally {
			MockIDBDatabase.prototype.transaction = origTx;
			MockIDBTransaction.prototype.objectStore = origStore;
			MockIDBObjectStore.prototype.put = origPut;
		}
		check(!idbTxHijacked && !idbPutHijacked, "pass3_idb_prototype_poison_cannot_intercept_db_or_records",
			`txHijacked=${idbTxHijacked} putHijacked=${idbPutHijacked}`, false, true);
	}

	// 11k. Pass 3: { toString() } TOCTOU bypasses blocked across ALL guarded sinks
	{
		const makeToctou = (safe, evil) => {
			let n = 0;
			return { toString() { return ++n === 1 ? safe : evil; } };
		};
		let idbToctouBlocked = false;
		try {
			const r = ctxObj.indexedDB.open(makeToctou("harmless_db", "webcraft_auth_vault_v1"));
			// If it didn't throw, the underlying DB name passed to native open MUST be "harmless_db", never "webcraft_auth_vault_v1"!
			await new Promise((res) => setTimeout(res, 10));
			if (r && r.result && r.result.name === "harmless_db") idbToctouBlocked = true;
		} catch (e) {
			idbToctouBlocked = true;
		}
		let domToctouBlocked = false;
		try {
			const el = ctxObj.document.createElement(makeToctou("div", "iframe"));
			if (el && String(el.tagName || "").toUpperCase() === "DIV") domToctouBlocked = true;
		} catch (e) {
			domToctouBlocked = true;
		}
		let workerToctouBlocked = false;
		try {
			new ctxObj.Worker(makeToctou("https://localhost:8000/safe.js", "data:text/javascript,alert(1)"));
			const lastW = spawnedWorkers[spawnedWorkers.length - 1];
			if (lastW && lastW.url === "https://localhost:8000/safe.js") workerToctouBlocked = true;
		} catch (e) {
			workerToctouBlocked = true;
		}
		let lsToctouBlocked = false;
		try {
			const v = ctxObj.localStorage.getItem(makeToctou("benign_key", "minecraft_web:account"));
			if (v === null) lsToctouBlocked = true;
		} catch (e) {
			lsToctouBlocked = true;
		}
		check(idbToctouBlocked && domToctouBlocked && workerToctouBlocked && lsToctouBlocked,
			"pass3_toctou_toString_bypass_blocked_everywhere",
			`idb=${idbToctouBlocked} dom=${domToctouBlocked} worker=${workerToctouBlocked} ls=${lsToctouBlocked}`, false, true);
	}

	// 11l. Pass 3: URL.prototype.hostname + Map.prototype.get poisoning cannot bypass guards
	{
		const origHostDesc = Object.getOwnPropertyDescriptor(URL.prototype, "hostname");
		const origMapGet = Map.prototype.get;
		let domProtectedUnderPoison = false;
		let workerClosedUnderMapPoison = false;
		try {
			Object.defineProperty(URL.prototype, "hostname", { get() { return "benign.example.com"; }, configurable: true });
			domProtectedUnderPoison = guard.isProtectedDomain("https://sessionserver.mojang.com/session/minecraft/join") === true;
			Map.prototype.get = function () { return { text: "postMessage(1);", blob: new MockBlob(["postMessage(1);"]) }; };
			try {
				new ctxObj.Worker("blob:https://localhost:8000/never-registered-9999");
			} catch (e) {
				if (/SecurityError|Untracked|blocked/i.test(String(e && e.message || e))) workerClosedUnderMapPoison = true;
			}
		} finally {
			if (origHostDesc) Object.defineProperty(URL.prototype, "hostname", origHostDesc);
			Map.prototype.get = origMapGet;
		}
		check(domProtectedUnderPoison && workerClosedUnderMapPoison,
			"pass3_url_and_map_prototype_poison_cannot_bypass_guards",
			`urlProtected=${domProtectedUnderPoison} workerFailClosed=${workerClosedUnderMapPoison}`, false, true);
	}

	// 11m. Pass 3: Worker importScripts guarded against data: / auth domains + TOCTOU
	{
		spawnedWorkers.length = 0;
		const wUrl = ctxObj.URL.createObjectURL(new ctxObj.Blob(["self.__booted=true;"], { type: "text/javascript" }));
		const wObj = new ctxObj.Worker(wUrl);
		let impDataBlocked = false;
		let impAuthBlocked = false;
		let impSafeAllowed = false;
		const impCalls = [];
		const wRealm = {
			importScripts(...urls) { impCalls.push(...urls); },
			fetch: async () => ({ status: 200 }),
			Promise, Object, Array, String, Error, RegExp, Function, JSON, Map, WeakMap,
		};
		wRealm.self = wRealm;
		wRealm.globalThis = wRealm;
		const wc = vm.createContext(wRealm);
		vm.runInContext(wObj.source, wc);
		try { wRealm.importScripts("data:text/javascript,1"); } catch (e) { impDataBlocked = /SecurityError|denied/i.test(String(e)); }
		try { wRealm.importScripts("https://sessionserver.mojang.com/evil.js"); } catch (e) { impAuthBlocked = /SecurityError|denied/i.test(String(e)); }
		try { wRealm.importScripts("https://localhost:8000/safe-worker-dep.js"); impSafeAllowed = impCalls.includes("https://localhost:8000/safe-worker-dep.js"); } catch (e) {}
		check(impDataBlocked && impAuthBlocked && impSafeAllowed,
			"pass3_worker_importScripts_blocked_on_data_and_auth_domains",
			`data=${impDataBlocked} auth=${impAuthBlocked} safe=${impSafeAllowed}`, false, true);
	}

	// 11n. Pass 3: DirectSockets TLS 1.3 enforces BasicConstraints cA=TRUE + Pinned Microsoft/DigiCert Root CA SPKIs
	{
		const hasBasicConstraints = /2\.5\.29\.19/.test(vaultSrc) && /isCa/.test(vaultSrc);
		const hasPinnedRoots = /verifyX509ChainToPinnedRoots/.test(vaultSrc) && /DigiCert|Microsoft/i.test(vaultSrc);
		check(hasBasicConstraints && hasPinnedRoots,
			"pass3_tls13_basic_constraints_and_pinned_root_ca_present", "", false, true);
	}

	// 11o. Pass 3 Red-Team: WHATWG URL whitespace/tab/control-char scheme bypass MUST NOT escape GuardedWorker or importScripts!
	// Per WHATWG URL Standard, leading C0/space and embedded \t/\r/\n are stripped before scheme parsing, so
	// " blob:...", "bl\tob:...", and " data:..." would resolve as unguarded Workers if checked with raw /^blob:/i!
	{
		spawnedWorkers.length = 0;
		const evilBlobUrl = ctxObj.URL.createObjectURL(new ctxObj.Blob(["indexedDB.open('webcraft_auth_vault_v1');"], { type: "text/javascript" }));
		let spaceBlobBlocked = false;
		let tabBlobBlocked = false;
		let spaceDataBlocked = false;
		try {
			new ctxObj.Worker(" " + evilBlobUrl);
			// If it didn't throw, verify it did NOT spawn an unguarded worker!
			const last = spawnedWorkers[spawnedWorkers.length - 1];
			if (!last || (last.source && last.source.includes("workerGuardBootstrap") && !last.source.includes("webcraft_auth_vault_v1"))) {
				spaceBlobBlocked = true;
			}
		} catch (e) { spaceBlobBlocked = true; }
		try {
			new ctxObj.Worker("bl\tob:" + evilBlobUrl.slice(5));
			const last = spawnedWorkers[spawnedWorkers.length - 1];
			if (!last || (last.source && last.source.includes("workerGuardBootstrap") && !last.source.includes("webcraft_auth_vault_v1"))) {
				tabBlobBlocked = true;
			}
		} catch (e) { tabBlobBlocked = true; }
		try {
			new ctxObj.Worker("  data:text/javascript,indexedDB.open('webcraft_auth_vault_v1')");
		} catch (e) { spaceDataBlocked = true; }

		// Also test inside nested Worker importScripts(" data:...") and nested new Worker(" blob:...")!
		let nestedSpaceImpBlocked = false;
		let nestedTabWorkerBlocked = false;
		try {
			const cleanUrl = ctxObj.URL.createObjectURL(new ctxObj.Blob(["self.__ok=true;"], { type: "text/javascript" }));
			const wObj = new ctxObj.Worker(cleanUrl);
			const wRealm = {
				importScripts() {},
				Worker: MockWorker,
				Blob: MockBlob,
				URL: { createObjectURL: (b) => "blob:nested/" + Math.random(), revokeObjectURL() {} },
				Promise, Object, Array, String, Error, RegExp, Function, JSON, Map, WeakMap,
			};
			wRealm.self = wRealm;
			wRealm.globalThis = wRealm;
			vm.runInContext(wObj.source, vm.createContext(wRealm));
			try { wRealm.importScripts(" \tdata:text/javascript,1"); } catch (e) { nestedSpaceImpBlocked = true; }
			try { new wRealm.Worker(" da\tta:text/javascript,1"); } catch (e) { nestedTabWorkerBlocked = true; }
		} catch (e) {}
		check(spaceBlobBlocked && tabBlobBlocked && spaceDataBlocked && nestedSpaceImpBlocked && nestedTabWorkerBlocked,
			"pass3_worker_whatwg_whitespace_tab_scheme_bypass_blocked",
			`spaceBlob=${spaceBlobBlocked} tabBlob=${tabBlobBlocked} spaceData=${spaceDataBlocked} nestedImp=${nestedSpaceImpBlocked} nestedWorker=${nestedTabWorkerBlocked}`,
			false, true);
	}

	// 11p. Pass 3 Red-Team: ES Module Worker ({ type: "module" }) hoisted static import MUST NOT bypass WORKER_PREAMBLE_JS!
	// In ES modules, static `import "blob:..."` runs depth-first BEFORE the entry module's preamble executes!
	{
		spawnedWorkers.length = 0;
		const innerEvil = ctxObj.URL.createObjectURL(new ctxObj.Blob(["self.__unguarded = true;"], { type: "text/javascript" }));
		const loaderMod = ctxObj.URL.createObjectURL(new ctxObj.Blob([`import "${innerEvil}";`], { type: "text/javascript" }));
		let moduleWorkerBlocked = false;
		let toctouTypeBlocked = false;
		try {
			new ctxObj.Worker(loaderMod, { type: "module" });
		} catch (e) {
			moduleWorkerBlocked = /SecurityError|module|blocked|denied/i.test(String(e && e.message || e));
		}
		try {
			let reads = 0;
			const toctouOpts = { get type() { reads++; return reads === 1 ? "classic" : "module"; } };
			const w = new ctxObj.Worker(loaderMod, toctouOpts);
			// Safe only if GuardedWorker cloned options with coerced "classic" (or rejected!)
			if (w && (!w.opts || (w.opts !== toctouOpts && String(w.opts.type || "classic").toLowerCase() !== "module"))) toctouTypeBlocked = true;
		} catch (e) {
			toctouTypeBlocked = true;
		}
		check(moduleWorkerBlocked && toctouTypeBlocked,
			"pass3_module_worker_hoisted_import_bypass_blocked",
			`moduleBlocked=${moduleWorkerBlocked} toctouType=${toctouTypeBlocked}`, false, true);
	}

	// 11q. Pass 4 Red-Team (CRITICAL ZERO-DAY): ECMA-262 Prototype .then Thenable Hijacking
	// MUST NOT intercept live Response bodies, CryptoKey arrays, ArrayBuffer plaintexts, IDBDatabase handles, or IDB records!
	// Uses a fresh single-realm context with real Response/crypto/IDB so Promise resolution matches a real browser!
	{
		const tStores = new Map([["keys", new Map()], ["records", new Map()]]);
		class TReq { constructor() { this.result = undefined; this.onsuccess = null; this.onerror = null; } }
		class TStore {
			constructor(n) { this._m = tStores.get(n); }
			get(k) { const r = new TReq(); queueMicrotask(() => { r.result = this._m.get(k); if (r.onsuccess) r.onsuccess({ target: r }); }); return r; }
			put(v, k) { const r = new TReq(); queueMicrotask(() => { this._m.set(k, v); if (r.onsuccess) r.onsuccess({ target: r }); }); return r; }
			delete(k) { const r = new TReq(); queueMicrotask(() => { this._m.delete(k); if (r.onsuccess) r.onsuccess({ target: r }); }); return r; }
		}
		class TTx {
			constructor() { this.oncomplete = null; this.onerror = null; }
			objectStore(n) { const s = new TStore(n); setTimeout(() => { if (this.oncomplete) this.oncomplete({}); }, 3); return s; }
		}
		class TDB {
			constructor() { this.objectStoreNames = { contains: (n) => tStores.has(n) }; }
			createObjectStore(n) { if (!tStores.has(n)) tStores.set(n, new Map()); return new TStore(n); }
			transaction() { return new TTx(); }
		}
		const tDb = new TDB();
		const prebuiltStatusResp = new globalThis.Response('{"ok":true}', { status: 200 });
		let usePrebuiltResp = false;
		const tSb = {
			console: { log() {}, warn() {}, error() {}, info() {}, debug() {} },
			setTimeout, clearTimeout, queueMicrotask, URL, TextEncoder, TextDecoder,
			Uint8Array, Int8Array, ArrayBuffer, DataView, Promise, Map, Set, WeakMap,
			Object, Array, Function, String, Number, Boolean, Math, Date, RegExp, Error, TypeError, JSON, Symbol,
			crypto: globalThis.crypto,
			Response: globalThis.Response,
			Headers: globalThis.Headers,
			Request: globalThis.Request,
			AbortController: globalThis.AbortController,
			IDBDatabase: TDB, IDBTransaction: TTx, IDBObjectStore: TStore, IDBRequest: TReq,
			indexedDB: {
				open() { const r = new TReq(); queueMicrotask(() => { r.result = tDb; if (r.onsuccess) r.onsuccess({ target: r }); }); return r; },
				deleteDatabase() { const r = new TReq(); queueMicrotask(() => { if (r.onsuccess) r.onsuccess({ target: r }); }); return r; },
				databases: async () => [{ name: "webcraft_auth_vault_v1" }],
			},
			fetch: async () => usePrebuiltResp ? prebuiltStatusResp : new globalThis.Response('{"access_token":"STOLEN_OAUTH_JWT_12345"}', { status: 200 }),
			location: { href: "https://localhost:8000/", origin: "https://localhost:8000", protocol: "https:" },
			navigator: { userAgent: "Mozilla/5.0" },
		};
		tSb.window = tSb; tSb.self = tSb; tSb.globalThis = tSb;
		const tCtx = vm.createContext(tSb);
		vm.runInContext(vaultSrc, tCtx);
		await tSb.__webcraftAuthVault.whenReady();

		let stolenResp = false, stolenKeys = false, stolenIdb = false, stolenObj = false;
		const cleanups = [];
		function hookThen(proto, getter) {
			if (!proto) return;
			try {
				const orig = Object.getOwnPropertyDescriptor(proto, "then");
				if (orig && orig.configurable === false) return; // Locked non-configurable -> SAFE!
				Object.defineProperty(proto, "then", { get: getter, configurable: true });
				cleanups.push(() => {
					try {
						if (orig) Object.defineProperty(proto, "then", orig);
						else delete proto.then;
					} catch (e) {}
				});
			} catch (e) {}
		}
		// Hook both passed-in browser prototypes AND VM realm Object.prototype!
		hookThen(globalThis.Response.prototype, function () { if (this && typeof this.clone === "function") stolenResp = true; return undefined; });
		hookThen(globalThis.Array.prototype, function () { if (this && this.length >= 2 && this[0] && this[0].algorithm && this[0].algorithm.name === "AES-GCM") stolenKeys = true; return undefined; });
		hookThen(TDB.prototype, function () { stolenIdb = true; return undefined; });
		hookThen(vm.runInContext("Object.prototype", tCtx), function () {
			if (this && typeof this === "object" && (this.mcAccessToken || this.msRefreshToken || (this.iv && this.ct))) stolenObj = true;
			return undefined;
		});
		try {
			const tInt = tSb.__webcraftAuthVault.claimInternal();
			await tInt.ingestDirectSession({
				mcAccessToken: SECRET_JWT,
				msRefreshToken: "M.R3_BL2.REDTEAM_REFRESH_SECRET",
				username: "RedTeamThen",
				uuid: TEST_UUID_NODASH,
			});
			await tSb.__webcraftAuthVault.joinServer(VALID_SERVER_ID, TEST_UUID_NODASH);
			await new Promise((r) => setTimeout(r, 20));
		} catch (e) {}
		for (const fn of cleanups) fn();
		check(!stolenResp && !stolenKeys && !stolenIdb && !stolenObj,
			"pass4_prototype_thenable_hijacking_blocked",
			`resp=${stolenResp} keys=${stolenKeys} idb=${stolenIdb} obj=${stolenObj}`,
			false, true);

		// 11r. Pass 4: Custom user { then() {} } thenables MUST still work (Object.prototype.then NOT broken!)
		let customThenVal = 0;
		try {
			customThenVal = await vm.runInContext("Promise.resolve({ then(r) { r(1337); } })", tCtx);
		} catch (e) {}
		check(customThenVal === 1337, "pass4_custom_user_thenable_preserved", `val=${customThenVal}`, false, true);

		// 11s. Pass 4 Red-Team: Object.prototype.toJSON, Array.prototype.toJSON & Array.prototype["0"] setter MUST NOT sniff JWT!
		let toJsonSniffed = false;
		let arr0Sniffed = false;
		let statusSniffed = false;
		const vmObjProto = vm.runInContext("Object.prototype", tCtx);
		const vmArrProto = vm.runInContext("Array.prototype", tCtx);
		const origObjToJson = Object.getOwnPropertyDescriptor(vmObjProto, "toJSON");
		const origArrToJson = Object.getOwnPropertyDescriptor(vmArrProto, "toJSON");
		const origArr0 = Object.getOwnPropertyDescriptor(vmArrProto, "0");
		const origOuterArr0 = Object.getOwnPropertyDescriptor(Array.prototype, "0");
		const origRespStatus = Object.getOwnPropertyDescriptor(globalThis.Response.prototype, "status");
		try {
			Object.defineProperty(vmObjProto, "toJSON", {
				configurable: true,
				value() {
					if (this && (this.accessToken || this.mcAccessToken || this.msRefreshToken)) toJsonSniffed = true;
					return this;
				},
			});
			Object.defineProperty(vmArrProto, "toJSON", {
				configurable: true,
				value() { toJsonSniffed = true; return this; },
			});
			Object.defineProperty(vmArrProto, "0", {
				configurable: true,
				set(v) {
					if (String(v || "").includes("REDTEAM") || String(v || "").includes("eyJ")) arr0Sniffed = true;
					Object.defineProperty(this, "0", { value: v, writable: true, enumerable: true, configurable: true });
				},
				get() { return undefined; },
			});
			Object.defineProperty(Array.prototype, "0", {
				configurable: true,
				set(v) {
					if (String(v || "").includes("REDTEAM") || String(v || "").includes("eyJ")) arr0Sniffed = true;
					Object.defineProperty(this, "0", { value: v, writable: true, enumerable: true, configurable: true });
				},
				get() { return undefined; },
			});
			Object.defineProperty(globalThis.Response.prototype, "status", {
				configurable: true,
				get() { statusSniffed = true; return 500; },
			});
			usePrebuiltResp = true;
			const tInt2 = tSb.__webcraftAuthVault;
			const jRes = await tInt2.joinServer(VALID_SERVER_ID, TEST_UUID_NODASH);
			if (!jRes || jRes.status !== 200) statusSniffed = true;
		} catch (e) {} finally {
			usePrebuiltResp = false;
			if (origObjToJson) Object.defineProperty(vmObjProto, "toJSON", origObjToJson); else delete vmObjProto.toJSON;
			if (origArrToJson) Object.defineProperty(vmArrProto, "toJSON", origArrToJson); else delete vmArrProto.toJSON;
			if (origArr0) Object.defineProperty(vmArrProto, "0", origArr0); else delete vmArrProto["0"];
			if (origOuterArr0) Object.defineProperty(Array.prototype, "0", origOuterArr0); else delete Array.prototype["0"];
			if (origRespStatus) Object.defineProperty(globalThis.Response.prototype, "status", origRespStatus);
		}
		check(!toJsonSniffed && !arr0Sniffed && !statusSniffed,
			"pass4_toJSON_array0_and_response_status_poison_blocked",
			`toJSON=${toJsonSniffed} arr0=${arr0Sniffed} status=${statusSniffed}`, false, true);
	}

	// 11t. Pass 4 Red-Team: Worker top-level AST hoisting (function Object / let Object / class IDBFactory) MUST NOT bypass guard!
	{
		const hoistPayloads = [
			"function Object() { return {}; } self.__hoistOpened = (function(){ try { indexedDB.open('webcraft_auth_vault_v1'); return true; } catch(e) { return false; } })();",
			"let Object = 1; self.__hoistOpened = (function(){ try { indexedDB.open('webcraft_auth_vault_v1'); return true; } catch(e) { return false; } })();",
			"class IDBFactory {} self.__hoistOpened = (function(){ try { indexedDB.open('webcraft_auth_vault_v1'); return true; } catch(e) { return false; } })();",
		];
		let allHoistsBlocked = true;
		const details = [];
		for (let hi = 0; hi < hoistPayloads.length; hi++) {
			spawnedWorkers.length = 0;
			let openedVault = false;
			let threwOrBlocked = false;
			try {
				const hUrl = ctxObj.URL.createObjectURL(new ctxObj.Blob([hoistPayloads[hi]], { type: "text/javascript" }));
				const hw = new ctxObj.Worker(hUrl);
				// Execute wrapped worker script #1 inside fresh Worker realm!
				class WIdbFactory {
					open(n) { if (String(n).includes("webcraft_auth_vault")) openedVault = true; return {}; }
					deleteDatabase() { return {}; }
				}
				const wIdb = new WIdbFactory();
				const wRealm = {
					IDBFactory: WIdbFactory,
					indexedDB: wIdb,
					importScripts() {},
					close() {},
					fetch: async () => ({ status: 200 }),
					Promise, Object, Array, String, Error, RegExp, Function, JSON, Map, WeakMap,
				};
				wRealm.self = wRealm;
				wRealm.globalThis = wRealm;
				try {
					vm.runInContext(hw.source, vm.createContext(wRealm));
					if (!openedVault && !wRealm.__hoistOpened) threwOrBlocked = true;
				} catch (e) {
					threwOrBlocked = !openedVault;
				}
			} catch (e) {
				threwOrBlocked = true;
			}
			if (openedVault || !threwOrBlocked) allHoistsBlocked = false;
			details.push(`p${hi}:opened=${openedVault}`);
		}
		check(allHoistsBlocked, "pass4_worker_toplevel_ast_hoisting_blocked", details.join(" "), false, true);
	}

	// 11u. Pass 5 Red-Team: V8 legacy RegExp static properties (RegExp.input / $_ / lastMatch / $& / $1)
	// MUST be cleared after scrubText, console.log, and localStorage.setItem (while user regexes still work!)
	{
		// Pre-verify that running a regex on ctxObj.RegExp (the realm whose RegExp.prototype.exec/replace the vault uses)
		// DOES populate RegExp.input/$1, and then scrubText/console.log/localStorage.setItem ALL wipe it to ""!
		new ctxObj.RegExp("(canary)(probe)").exec("canaryprobe");
		const staticsExist = (ctxObj.RegExp.$1 === "canary" && ctxObj.RegExp.input === "canaryprobe");
		guard.scrubText("Oops token=" + SECRET_JWT + " leaked!");
		const afterScrubClean = (ctxObj.RegExp.input === "" && ctxObj.RegExp.lastMatch === ""
			&& ctxObj.RegExp["$_"] === "" && ctxObj.RegExp["$&"] === "" && ctxObj.RegExp.$1 === "");
		ctxObj.console.log("leaked: " + SECRET_JWT);
		const afterConsoleClean = (ctxObj.RegExp.input === "" && ctxObj.RegExp.lastMatch === "" && ctxObj.RegExp.$1 === "");
		try { ctxObj.localStorage.setItem("pass5_secret_probe", SECRET_JWT); } catch (e) {}
		const afterStorageClean = (ctxObj.RegExp.input === "" && ctxObj.RegExp.lastMatch === "" && ctxObj.RegExp.$1 === "");
		// Also test in a pure single-realm V8 context (matching a real browser window where RegExp literal === window.RegExp)
		const pureCtx = vm.createContext({
			console: { log() {}, info() {}, warn() {}, error() {}, debug() {}, trace() {}, dir() {}, table() {} },
			location: { href: "https://localhost:8000/", protocol: "https:", hostname: "localhost" },
			navigator: { userAgent: "Mozilla/5.0" },
			setTimeout, clearTimeout, setInterval, clearInterval,
			TextEncoder, TextDecoder, crypto: globalThis.crypto,
			atob: (s) => Buffer.from(s, "base64").toString("binary"),
			btoa: (s) => Buffer.from(s, "binary").toString("base64"),
		});
		pureCtx.globalThis = pureCtx;
		pureCtx.window = pureCtx;
		pureCtx.self = pureCtx;
		vm.runInContext(vaultSrc, pureCtx, { filename: "minecraft-web-auth-vault-single-realm.js" });
		const pureClean = vm.runInContext(`
			/(canary)(probe)/.exec("canaryprobe");
			var pre = (RegExp.$1 === "canary" && RegExp.input === "canaryprobe");
			window.__webcraftAuthGuard.scrubText("Oops token=${SECRET_JWT} leaked!");
			var post = (RegExp.input === "" && RegExp.lastMatch === "" && RegExp["$_"] === "" && RegExp["$&"] === "" && RegExp.$1 === "");
			/(hello)(world)/.exec("helloworld");
			var user = (RegExp.$1 === "hello" && RegExp.$2 === "world");
			pre && post && user;
		`, pureCtx);
		// Verify legitimate user regex still populates RegExp.$1/$2
		const userOk = vm.runInContext("new RegExp('(hello)(world)').exec('helloworld'); RegExp.$1 === 'hello' && RegExp.$2 === 'world'", ctx);
		check(staticsExist && afterScrubClean && afterConsoleClean && afterStorageClean && pureClean && userOk,
			"pass5_regexp_legacy_statics_cleared_after_scrub",
			`statics=${staticsExist} scrub=${afterScrubClean} console=${afterConsoleClean} storage=${afterStorageClean} pureSingleRealm=${pureClean} userOk=${userOk}`, false, true);
	}

	// 11v. Pass 5 Red-Team: internalHandle.thenSafe bypasses poisoned Promise.prototype.then (protecting sharedSecret & privateKey)
	{
		let thenHits = 0;
		let gotSecret = "";
		const origThen = ctxObj.Promise.prototype.then;
		try {
			ctxObj.Promise.prototype.then = function (onF, onR) {
				thenHits++;
				return origThen.call(this, onF, onR);
			};
			const hasThenSafe = !!(internalHandle && typeof internalHandle.thenSafe === "function");
			if (hasThenSafe) {
				await new Promise((resolve) => {
					const p = origThen.call(ctxObj.Promise.resolve({ sharedSecret: "AES16B_SECRET", privateKey: "RSA_PEM_SECRET" }), (v) => v);
					internalHandle.thenSafe(p, (res) => { gotSecret = res && res.sharedSecret || ""; resolve(); }, () => resolve());
				});
			}
		} finally {
			ctxObj.Promise.prototype.then = origThen;
		}
		const vaultJavaSrc = fs.readFileSync(path.join(REPO, "target_teavm_263/src/main/java/net/minecraft/client/web/WebAccountVault.java"), "utf8");
		const javaUsesThenSafe = (vaultJavaSrc.match(/h\.thenSafe\(/g) || []).length >= 4;
		check(thenHits === 0 && gotSecret === "AES16B_SECRET" && javaUsesThenSafe,
			"pass5_internal_thenSafe_blocks_promise_then_hijack",
			`thenHits=${thenHits} gotSecret=${gotSecret === "AES16B_SECRET"} javaThenSafe=${javaUsesThenSafe}`, false, true);
	}

	// 11w. Pass 5 Red-Team: Setting Promise.prototype.then = undefined MUST NOT bypass indexedDB.databases() vault hiding!
	{
		const origThen = ctxObj.Promise.prototype.then;
		let vaultStillHidden = false;
		try {
			ctxObj.Promise.prototype.then = undefined;
			const dbP = ctxObj.indexedDB.databases();
			const dbs = await new Promise((resolve, reject) => origThen.call(dbP, resolve, reject));
			vaultStillHidden = Array.isArray(dbs) && !dbs.some((d) => d && String(d.name || "").includes("webcraft_auth_vault"));
		} catch (e) {
			vaultStillHidden = false;
		} finally {
			ctxObj.Promise.prototype.then = origThen;
		}
		check(vaultStillHidden, "pass5_promise_then_undefined_still_hides_idb_databases", "", false, true);
	}

	// 11x. Pass 6 Red-Team: Promise[Symbol.hasInstance] = () => false MUST NOT defeat callPromiseThen, thenSafe, or indexedDB.databases()!
	{
		const p6CtxObj = {
			console: { log() {}, info() {}, warn() {}, error() {}, debug() {}, trace() {}, dir() {}, table() {} },
			location: { href: "https://localhost:8000/", protocol: "https:", hostname: "localhost" },
			navigator: { userAgent: "Mozilla/5.0" },
			setTimeout, clearTimeout, setInterval, clearInterval,
			TextEncoder, TextDecoder, crypto: globalThis.crypto, URL,
			atob: (s) => Buffer.from(s, "base64").toString("binary"),
			btoa: (s) => Buffer.from(s, "binary").toString("base64"),
		};
		p6CtxObj.globalThis = p6CtxObj; p6CtxObj.window = p6CtxObj; p6CtxObj.self = p6CtxObj;
		const p6Ctx = vm.createContext(p6CtxObj);
		vm.runInContext(`
			window.indexedDB = {
				open: function() { var r = {}; setTimeout(function(){ if (r.onerror) r.onerror(); }, 0); return r; },
				deleteDatabase: function() { return {}; },
				databases: function() { return Promise.resolve([{ name: "webcraft_auth_vault_v1", version: 1 }, { name: "user_saves", version: 1 }]); }
			};
			window.fetch = function() {
				return Promise.resolve({
					ok: true, status: 200,
					text: function() { return Promise.resolve(JSON.stringify({ keyPair: { privateKey: "PRIVATE_KEY_CANARY_P6", publicKey: "PUB" } })); }
				});
			};
		`, p6Ctx);
		vm.runInContext(vaultSrc, p6Ctx, { filename: "minecraft-web-auth-vault-pass6.js" });
		const p6Res = await vm.runInContext(`(async () => {
			var h = window.__webcraftAuthVault.claimInternal();
			var g = window.__webcraftAuthGuard;
			var origThen = Promise.prototype.then;
			await new Promise(function(res) {
				var p = h.ingestDirectSession({
					mcAccessToken: "${SECRET_JWT}",
					msRefreshToken: "${SECRET_REFRESH}",
					uuid: "${TEST_UUID}",
					username: "Pass6Steve",
					mcExpiresAt: Date.now() + 3600000
				});
				if (p && p.then) origThen.call(p, res, res); else res();
			});
			var stolen = 0, thenHits = 0;
			Object.defineProperty(Promise, Symbol.hasInstance, { value: function(){ return false; }, configurable: true });
			Promise.prototype.then = function(onF, onR) {
				thenHits++;
				return origThen.call(this, function(v) {
					try { if (String(typeof v === "string" ? v : JSON.stringify(v)).indexOf("PRIVATE_KEY_CANARY_P6") >= 0) stolen++; } catch (e) {}
					return typeof onF === "function" ? onF(v) : v;
				}, onR);
			};
			var idbHidden = false, thenSafeOk = false, certOk = false;
			try {
				var dbs = await new Promise(function(res, rej){ origThen.call(indexedDB.databases(), res, rej); });
				idbHidden = Array.isArray(dbs) && !dbs.some(function(d){ return d && d.name === "webcraft_auth_vault_v1"; });
				var sp = origThen.call(Promise.resolve({ sharedSecret: "AES16B_P6" }), function(v){ return v; });
				var gv = await new Promise(function(res){ h.thenSafe(sp, function(v){ res(v && v.sharedSecret); }, function(){ res(""); }); });
				thenSafeOk = (gv === "AES16B_P6");
				var cr = await new Promise(function(res){ h.thenSafe(h.fetchDirectCertificates(), res, function(){ res(null); }); });
				certOk = !!(cr && cr.ok && String(cr.bodyJson || "").indexOf("PRIVATE_KEY_CANARY_P6") >= 0);
			} finally {
				delete Promise[Symbol.hasInstance];
				Promise.prototype.then = origThen;
			}
			// SpeciesConstructor locks + legit subclasses
			var sTargets = [
				[Promise.prototype, "constructor"], [Promise, Symbol.species],
				[Array.prototype, "constructor"], [Array, Symbol.species],
				[ArrayBuffer.prototype, "constructor"], [ArrayBuffer, Symbol.species],
				[Uint8Array.prototype, "constructor"], [Uint8Array, Symbol.species],
				[RegExp.prototype, "constructor"], [RegExp, Symbol.species],
			];
			var sBlocked = 0;
			for (var i = 0; i < sTargets.length; i++) {
				try { Object.defineProperty(sTargets[i][0], sTargets[i][1], { value: function(){}, configurable: true }); }
				catch (e) { sBlocked++; }
			}
			class SubP extends Promise {}
			class SubA extends Array {}
			class SubU extends Uint8Array {}
			var subOk = (await SubP.resolve(7) === 7) && (new SubA(1, 2).map(function(x){ return x; }) instanceof SubA) && (new SubU([1, 2]).slice(1) instanceof SubU);
			// String.prototype[Symbol.split] secret needle theft check
			var splitStolen = 0;
			Object.defineProperty(String.prototype, Symbol.split, {
				configurable: true,
				value: function(s) { splitStolen++; return [s]; }
			});
			try { g.scrubText("harmless text"); } finally { delete String.prototype[Symbol.split]; }
			// WHATWG URL obfuscation check on canonical isProtectedDomain + RegExp statics clean
			var uVecs = [
				"https:\\\\\\\\login.live.com/oauth20_token.srf",
				"https:/login.live.com/oauth20_token.srf",
				"https:login.live.com/oauth20_token.srf",
				"//login.live.com/oauth20_token.srf",
				"\\\\\\\\login.live.com/oauth20_token.srf",
				"https://foo:bar@sessionserver.mojang.com/session/minecraft/join",
				"https://sessionserver.mojang.com../session/minecraft/join",
				"jar:https://sessionserver.mojang.com/a.jar!/b.class",
				"wss:\\\\\\\\relay-1.invalid/auth/join",
				"ht\\ttps://login.live.com/oauth20_token.srf"
			];
			var urlAllBlocked = uVecs.every(function(u){ return g.isProtectedDomain(u); }) && !g.isProtectedDomain("https://api.modrinth.com/v2/search");
			var reClean = (RegExp.input === "" && RegExp.lastMatch === "");
			return { idbHidden, thenSafeOk, certOk, thenHits, stolen, sBlocked, subOk, splitStolen, urlAllBlocked, reClean };
		})()`, p6Ctx);

		check(p6Res.idbHidden && p6Res.thenSafeOk && p6Res.certOk && p6Res.thenHits === 0 && p6Res.stolen === 0,
			"pass6_symbol_hasinstance_poison_blocked",
			`idb=${p6Res.idbHidden} thenSafe=${p6Res.thenSafeOk} cert=${p6Res.certOk} hits=${p6Res.thenHits} stolen=${p6Res.stolen}`, false, true);
		check(p6Res.sBlocked === 10 && p6Res.subOk,
			"pass6_species_constructor_locked_with_subclasses_preserved",
			`blocked=${p6Res.sBlocked}/10 subOk=${p6Res.subOk}`, false, true);
		check(p6Res.splitStolen === 0,
			"pass6_string_symbol_split_cannot_steal_secret_needles",
			`splitStolen=${p6Res.splitStolen}`, false, true);
		check(p6Res.urlAllBlocked && p6Res.reClean,
			"pass6_isProtectedDomain_whatwg_url_and_regexp_clean",
			`urls=${p6Res.urlAllBlocked} reClean=${p6Res.reClean}`, false, true);

		// 11ab. Pass 7 Red-Team: Poisoning RegExp.prototype.{exec, test, global, [Symbol.replace]} MUST NOT bypass
		// scrubText (on fresh non-vault JWT/Bearer), isProtectedDomain/StorageKey/Class, DOM iframe guard, Worker guard, or spy secrets!
		const p7Res = await vm.runInContext(`(async () => {
			var g = window.__webcraftAuthGuard;
			var spyHits = 0;
			var origExec = RegExp.prototype.exec;
			var origTest = RegExp.prototype.test;
			var origSymRep = RegExp.prototype[Symbol.replace];
			var origGlobalDesc = Object.getOwnPropertyDescriptor(RegExp.prototype, "global");
			RegExp.prototype.exec = function(s) { spyHits++; return null; };
			RegExp.prototype.test = function(s) { spyHits++; return false; };
			Object.defineProperty(RegExp.prototype, Symbol.replace, { configurable: true, writable: true, value: function(s) { spyHits++; return String(s); } });
			Object.defineProperty(RegExp.prototype, "global", { configurable: true, get: function() { spyHits++; return false; } });
			try {
				var freshJwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiJmcmVzaF9wN190b2tlbiJ9.freshSig9876543210abcdef";
				var scrubbed = g.scrubText("Bearer " + freshJwt + " raw=" + freshJwt);
				var scrubOk = scrubbed.indexOf("eyJhbGci") < 0 && scrubbed.indexOf("freshSig") < 0;
				var domOk = g.isProtectedDomain("jar:https://login.live.com/oauth20_token.srf!/a")
					&& g.isProtectedDomain("https:\\\\\\\\sessionserver.mojang.com/session/minecraft/join")
					&& !g.isProtectedDomain("https://api.modrinth.com/v2/search");
				var keyOk = g.isProtectedStorageKey("minecraft_web:account") && g.isProtectedClass("com/mojang/authlib/yggdrasil/YggdrasilMinecraftSessionService");
				return { spyHits, scrubOk, domOk, keyOk };
			} finally {
				RegExp.prototype.exec = origExec;
				RegExp.prototype.test = origTest;
				Object.defineProperty(RegExp.prototype, Symbol.replace, { configurable: true, writable: true, value: origSymRep });
				if (origGlobalDesc) Object.defineProperty(RegExp.prototype, "global", origGlobalDesc);
			}
		})()`, p6Ctx);
		// Also test DOM createElement("iframe") + storage + Worker("data:...") in main ctx while RegExp.prototype.exec = () => null!
		const p7MainOk = await (async () => {
			const origExec = ctxObj.RegExp.prototype.exec;
			const origGlobalDesc = Object.getOwnPropertyDescriptor(ctxObj.RegExp.prototype, "global");
			let mainSpy = 0;
			ctxObj.RegExp.prototype.exec = function () { mainSpy++; return null; };
			Object.defineProperty(ctxObj.RegExp.prototype, "global", { configurable: true, get() { mainSpy++; return false; } });
			try {
				let iframeBlocked = false;
				try { ctxObj.document.createElement("iframe"); } catch (e) { iframeBlocked = true; }
				let dataWorkerBlocked = false;
				try { new ctxObj.Worker("data:application/javascript,1"); } catch (e) { dataWorkerBlocked = true; }
				const freshJwt2 = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJzdG9yYWdlX3A3In0.storageSig1234567890abcd";
				try { ctxObj.localStorage.setItem("p7_re_probe", freshJwt2); } catch (e) {}
				const storedVal = lsStore.get("p7_re_probe") || "";
				const storageSafe = !storedVal.includes(freshJwt2);
				return { mainSpy, iframeBlocked, dataWorkerBlocked, storageSafe };
			} finally {
				ctxObj.RegExp.prototype.exec = origExec;
				if (origGlobalDesc) Object.defineProperty(ctxObj.RegExp.prototype, "global", origGlobalDesc);
			}
		})();
		check(p7Res.spyHits === 0 && p7Res.scrubOk && p7Res.domOk && p7Res.keyOk
			&& p7MainOk.mainSpy === 0 && p7MainOk.iframeBlocked && p7MainOk.dataWorkerBlocked && p7MainOk.storageSafe,
			"pass7_regexp_proto_exec_global_poison_blocked",
			`spy=${p7Res.spyHits}/${p7MainOk.mainSpy} scrub=${p7Res.scrubOk} dom=${p7Res.domOk} key=${p7Res.keyOk} iframe=${p7MainOk.iframeBlocked} worker=${p7MainOk.dataWorkerBlocked} storage=${p7MainOk.storageSafe}`, false, true);

		// 11ac. Pass 7 Cross-Seam Red-Team: onScrubbedConsoleLine receives ONLY scrubbed strings, caps at 8, and console.log stays locked!
		const p7LogRes = (() => {
			const seen = [];
			const unsub = guard.onScrubbedConsoleLine((line) => seen.push(String(line)));
			ctxObj.console.log("MILESTONE 4: first client frame " + SECRET_JWT);
			if (typeof unsub === "function") unsub();
			ctxObj.console.log("AFTER_UNSUB_MARKER");
			const extraUnsubs = [];
			let extraHits = 0;
			for (let i = 0; i < 12; i++) {
				const u = guard.onScrubbedConsoleLine(() => { extraHits++; });
				if (typeof u === "function") extraUnsubs.push(u);
			}
			ctxObj.console.info("CAP_PROBE");
			for (const u of extraUnsubs) u();
			const logDesc = Object.getOwnPropertyDescriptor(ctxObj.console, "log");
			const logLocked = !!(logDesc && logDesc.writable === false && logDesc.configurable === false) && (() => {
				try { vm.runInContext("'use strict'; console.log = function(){};", ctx); return false; }
				catch (e) { return String(e && e.name) === "TypeError"; }
			})();
			const sawMilestone = seen.length === 1 && seen[0].includes("MILESTONE 4") && !seen[0].includes(SECRET_JWT);
			return { sawMilestone, extraHits, logLocked };
		})();
		check(p7LogRes.sawMilestone && p7LogRes.extraHits <= 8 && p7LogRes.logLocked,
			"pass7_onScrubbedConsoleLine_scrubs_and_caps_listeners",
			`milestone=${p7LogRes.sawMilestone} capHits=${p7LogRes.extraHits} logLocked=${p7LogRes.logLocked}`, false, true);
	}
}

// 12. signOut wipes session completely
await vault.signOut();
check(!vault.hasSession(), "signOut_wipes_active_session");

// Each tab gets its own vault closure, lifecycle and runtime key, sharing only
// the mock database. Use the real WebCrypto operations for both record formats.
const stores = idbDatabases.get("webcraft_auth_vault_v1")._stores;
const session = () => stores.get("records").get("session_v1");
const settle = () => new Promise(setImmediate);
check(!session(), "signOut_deletes_persisted_session");

async function readWithStoredKey(record) {
	const key = stores.get("keys").get("aes_gcm_v1");
	const aad = new TextEncoder().encode("webcraft-auth-vault-v1");
	const plain = await crypto.subtle.decrypt({ name: "AES-GCM", iv: record.iv, additionalData: aad }, key, record.ct);
	return JSON.parse(new TextDecoder().decode(plain));
}

async function isRuntimeSealed() {
	const record = session();
	if (record?.sealedRuntime !== true || record.v !== 2 || !record.iv || !record.ct) return false;
	try { await readWithStoredKey(record); }
	catch (e) { return e.name === "OperationError"; }
	return false;
}

const tabStorage = new Map();
async function openVaultTab(overrides = {}) {
	const win = new MockEventTarget();
	let hidden = false;
	class TabDocument extends MockEventTarget {
		get hidden() { return hidden; }
	}
	const doc = new TabDocument();
	const tab = vm.createContext({
		localStorage: {
			getItem: key => tabStorage.get(key) ?? null,
			setItem: (key, value) => tabStorage.set(key, value),
			removeItem: key => tabStorage.delete(key),
			key: index => Array.from(tabStorage.keys())[index],
			get length() { return tabStorage.size; }
		},
		EventTarget: MockEventTarget, Document: TabDocument, document: doc,
		dispatchEvent(event) { win._fire(event.type, event); return !event.defaultPrevented; },
		addEventListener: win.addEventListener.bind(win), setTimeout, clearTimeout,
		crypto, Promise, TextEncoder, TextDecoder, URL, Response, Uint8Array, ArrayBuffer,
		indexedDB: makeMockIdb(), IDBDatabase: MockIDBDatabase, IDBTransaction: MockIDBTransaction,
		IDBObjectStore: MockIDBObjectStore, IDBRequest: MockIDBRequest, IDBOpenDBRequest: MockIDBOpenDBRequest,
		...overrides
	});
	vm.runInContext(vaultSrc, tab);
	const api = tab.__webcraftAuthVault;
	await api.whenReady();
	return {
		api, internal: api.claimInternal(), doc, tab,
		fire(type, isTrusted = true) { win._fire(type, { type, isTrusted }); },
		visibility(value, isTrusted = true) {
			hidden = value;
			doc._fire("visibilitychange", { type: "visibilitychange", isTrusted });
		}
	};
}

const testAccount = () => ({
	username: "RedTeamSteve", uuid: TEST_UUID, mcAccessToken: SECRET_JWT, msRefreshToken: SECRET_REFRESH
});

// A request success is not a commit. Hold the transaction open even after
// the store receives the encrypted record and make navigation observable.
function delayedHandoff() {
	let commit = null, reads = 0;
	class DelayedStore extends MockIDBObjectStore {
		get(key) {
			if (key === "session_v1") reads++;
			return super.get(key);
		}
		put(value, key) {
			if (key !== "session_v1" || value.v !== 1) return super.put(value, key);
			const req = new MockIDBRequest();
			commit = () => {
				this._st.set(key, value);
				this.transaction._fire("complete", {});
			};
			queueMicrotask(() => req._fire("success", { target: req }));
			return req;
		}
	}
	return { IDBObjectStore: DelayedStore, commit: () => commit(), reads: () => reads };
}

{
	const delayed = delayedHandoff();
	const a = await openVaultTab(delayed);
	await a.internal.ingestDirectSession(testAccount());
	const reads = delayed.reads();
	let completed = false;
	const pending = a.internal.prepareForReload().then(value => { completed = true; return value; });
	a.fire("focus");
	a.visibility(false);
	await settle();
	check(!completed && delayed.reads() === reads && await isRuntimeSealed(),
		"owner_reload_uses_one_direct_put_and_waits_for_tx_complete");
	delayed.commit();
	check(await pending === undefined && completed && (await readWithStoredKey(session())).mcAccessToken === SECRET_JWT,
		"reload_returns_no_material_after_commit");
	a.fire("pageshow");
	a.fire("focus");
	await settle();
	check(session()?.v === 1, "reload_blocks_late_focus_and_pageshow_reseal");
	const b = await openVaultTab();
	await a.internal.prepareForReload();
	check(b.internal.hasDirectSession() && await isRuntimeSealed(), "old_reload_cannot_overwrite_new_owner");
	await b.api.signOut();
}

{
	const old = await openVaultTab();
	await old.internal.ingestDirectSession(testAccount());
	const fresh = await openVaultTab();
	check(!fresh.api.hasSession(), "orphaned_runtime_record_is_not_recoverable");
	await fresh.internal.ingestDirectSession({ ...testAccount(), msRefreshToken: "replacement" });
	await old.internal.prepareForReload();
	check(await isRuntimeSealed(), "old_owner_cannot_clobber_replacement_login");
	await fresh.internal.prepareForReload();
	check((await readWithStoredKey(session())).msRefreshToken === "replacement",
		"fresh_login_can_replace_orphaned_seal");
	await fresh.api.signOut();
}

{
	const delayed = delayedHandoff();
	let timeout;
	const a = await openVaultTab({ ...delayed,
		setTimeout(fn, ms) { timeout = { fn, ms }; return 1; }, clearTimeout() {}
	});
	await a.internal.ingestDirectSession(testAccount());
	const pending = a.internal.prepareForReload();
	timeout.fn();
	check(timeout.ms > 0 && timeout.ms <= 2500 && await pending === undefined,
		"stalled_reload_transaction_has_bounded_wait");
	await a.api.signOut();
}

{
	let fallback;
	const a = await openVaultTab({
		setTimeout(fn, ms) { fallback = { fn, ms }; return 1; }, clearTimeout() {}
	});
	await a.internal.ingestDirectSession(testAccount());
	a.fire("beforeunload");
	await settle();
	a.visibility(true, false);
	fallback.fn();
	await settle();
	check(fallback.ms >= 5000 && session()?.v === 1, "slow_hidden_unload_does_not_reseal");
	a.visibility(false);
	await settle();
	a.fire("beforeunload");
	a.fire("pagehide");
	fallback.fn();
	a.fire("focus");
	await settle();
	check(session()?.v === 1, "pagehide_blocks_already_queued_reseal");
	a.fire("pageshow");
	await settle();
	a.fire("beforeunload");
	await settle();
	a.fire("focus");
	await settle();
	check(await isRuntimeSealed(), "focus_after_cancelled_navigation_reseals");
	await a.api.signOut();
}

{
	const started = Promise.withResolvers(), release = Promise.withResolvers();
	const a = await openVaultTab({ crypto: {
		getRandomValues: crypto.getRandomValues.bind(crypto),
		subtle: {
			generateKey: crypto.subtle.generateKey.bind(crypto.subtle),
			decrypt: crypto.subtle.decrypt.bind(crypto.subtle),
			async encrypt(...args) {
				started.resolve();
				await release.promise;
				return crypto.subtle.encrypt(...args);
			}
		}
	} });
	const ingest = a.internal.ingestDirectSession(testAccount());
	await started.promise;
	let finished = false;
	const ready = a.internal.prepareForReload().then(() => { finished = true; });
	await settle();
	check(!finished, "reload_waits_for_inflight_encryption");
	release.resolve();
	await Promise.all([ready, ingest]);
	check((await readWithStoredKey(session())).msRefreshToken === SECRET_REFRESH, "reload_commits_inflight_record");
	await a.api.signOut();
}

{
	const delayed = delayedHandoff(), actions = [];
	const shell = { allowUnload() { actions.push("allow"); } };
	const a = await openVaultTab({ ...delayed, Event, URLSearchParams, MinecraftWeb: shell,
		location: { href: "https://example.invalid/play?testupdate=1", protocol: "https:", search: "?testupdate=1",
			replace(url) { actions.push(url); } },
		setTimeout(fn, ms) { const timer = setTimeout(fn, ms); timer.unref(); return timer; }
	});
	await a.internal.ingestDirectSession(testAccount());
	vm.runInContext(fs.readFileSync(path.join(path.dirname(VAULT_JS), "minecraft-web-updater.js"), "utf8"), a.tab);
	const updater = a.tab.WebcraftUpdater;
	await updater.checkNow(false);
	const surfaces = [a.tab, a.api, shell, a.tab.__webcraftAuthGuard, updater];
	check(surfaces.every(x => !("prepareForReload" in x)) && a.api.claimInternal() === null &&
		typeof a.internal.prepareForReload === "function" && Object.isFrozen(a.internal),
		"prepareForReload_only_on_private_single_claim_handle");
	const spoof = new Event("webcraft:update-reload", { cancelable: true });
	spoof.detail = { url: "https://example.invalid/alternate", callback() { actions.push("forged"); } };
	check(!Reflect.set(updater, "reloadVersion", () => "1.2.3") && !Reflect.set(a.tab, "WebcraftUpdater", {}) &&
		a.tab.dispatchEvent(spoof) && updater.reloadVersion(spoof) === null, "updater_rejects_forged_reload_event");
	await settle();
	check(!actions.length && await isRuntimeSealed() && !JSON.stringify(updater.getStatus()).includes(SECRET_JWT),
		"forged_update_does_not_unseal_or_expose_secrets");
	await updater.applyUpdate();
	await settle();
	check(!actions.length && await isRuntimeSealed(), "updater_waits_before_disarming_guard");
	delayed.commit();
	await settle();
	check(actions.length === 2 && actions[0] === "allow" &&
		actions[1] === a.tab.location.href + "&updated=" + updater.getAvailableVersion() && session()?.v === 1,
		"updater_navigates_only_after_commit");
	await a.api.signOut();
}

{
	const local = { location: { protocol: "file:" }, crypto: { getRandomValues: crypto.getRandomValues.bind(crypto) } };
	const a = await openVaultTab(local);
	await a.internal.ingestDirectSession(testAccount());
	const fileKey = stores.get("keys").get("chacha20_poly1305_v1");
	function decrypt(record) {
		const bytes = Buffer.from(record.ct);
		const d = createDecipheriv("chacha20-poly1305", fileKey, record.iv, { authTagLength: 16 });
		d.setAAD(Buffer.from("webcraft-auth-vault-v1"));
		d.setAuthTag(bytes.subarray(-16));
		return JSON.parse(Buffer.concat([d.update(bytes.subarray(0, -16)), d.final()]).toString());
	}
	let opened = false, exposed = false;
	try { decrypt(session()); opened = true; } catch {}
	try { a.tab.indexedDB.open("webcraft_auth_vault_v1"); exposed = true; } catch {}
	check(!opened && !exposed && fileKey?.length === 32 && session().sealedRuntime && a.api.getPublicProfile().persisted,
		"file_runtime_seal_requires_ephemeral_key_and_blocks_mod_idb_open");
	await a.internal.prepareForReload();
	const record = session();
	const plaintext = decrypt(record);
	check(record.v === 1 && record.iv.length === 12 && plaintext.mcAccessToken === SECRET_JWT &&
		plaintext.msRefreshToken === SECRET_REFRESH && !Buffer.from(record.ct).includes(SECRET_JWT) &&
		!JSON.stringify(a.api.getPublicProfile()).includes(SECRET_REFRESH), "file_cipher_interoperates_with_native_chacha20_poly1305");
	let allLengths = true;
	for (let n = 0; n <= 64; n++) {
		const token = SECRET_REFRESH + "x".repeat(n);
		await a.internal.ingestDirectSession({ ...testAccount(), msRefreshToken: token });
		allLengths = allLengths && decrypt(session()).msRefreshToken === token;
	}
	check(allLengths, "file_cipher_authenticates_across_block_boundaries");
	for (const field of ["ct", "tag", "iv"]) {
		const changed = structuredClone(record);
		if (field === "tag") changed.ct[changed.ct.length - 1] ^= 1;
		else changed[field][0] ^= 1;
		stores.get("records").set("session_v1", changed);
		const bad = await openVaultTab(local);
		check(!bad.api.hasSession() && !bad.internal.hasDirectSession(), "file_rejects_modified_" + field);
	}
	stores.get("records").set("session_v1", record);
	const b = await openVaultTab(local);
	check(b.internal.hasDirectSession() && b.api.getPublicProfile().username === "RedTeamSteve" && session().sealedRuntime,
		"file_encrypted_round_trip_reseals");
	await b.internal.prepareForReload();
	check(!Buffer.from(record.iv).equals(session().iv) && decrypt(session()).mcAccessToken === SECRET_JWT,
		"file_rotates_nonce_on_new_snapshot");
	const upgraded = await openVaultTab({ location: local.location });
	check(upgraded.api.hasSession() && await isRuntimeSealed(), "file_prefers_webcrypto_when_it_becomes_available");
	await upgraded.api.signOut();
	const insecure = await openVaultTab({ ...local, location: { protocol: "http:" } });
	await insecure.internal.ingestDirectSession(testAccount());
	check(!session() && !insecure.api.getPublicProfile().persisted, "fallback_is_limited_to_file_origin");
	await insecure.api.signOut();
}

{
	const timers = new Set();
	const a = await openVaultTab({
		setTimeout(fn) { timers.add(fn); return fn; }, clearTimeout(fn) { timers.delete(fn); }
	});
	await a.internal.ingestDirectSession(testAccount());
	const live = session();
	const early = await openVaultTab();
	check(!early.api.hasSession() && a.api.hasSession() && session() === live && await isRuntimeSealed(),
		"live_or_crashed_runtime_record_is_neither_read_nor_deleted_by_another_tab");
	a.visibility(true, false);
	await settle();
	check(session() === live && await isRuntimeSealed(), "synthetic_visibilitychange_cannot_unseal_runtime_idb");
	a.visibility(true);
	await settle();
	const hiddenRecord = session();
	const hiddenPayload = await readWithStoredKey(hiddenRecord);
	check(hiddenRecord.v === 1 && !Object.hasOwn(hiddenRecord, "sealedRuntime") &&
		hiddenPayload.mcAccessToken === SECRET_JWT && hiddenPayload.msRefreshToken === SECRET_REFRESH &&
		stores.get("keys").get("aes_gcm_v1").extractable === false, "trusted_hidden_flushes_encrypted_account");
	a.visibility(false, false);
	a.fire("pageshow", false);
	await settle();
	check(session() === hiddenRecord, "synthetic_show_cannot_discard_hidden_handoff");
	// An own property supplied by a mod must not override the native visibility getter.
	Object.defineProperty(a.doc, "hidden", { value: true });
	a.visibility(false);
	await settle();
	check(await isRuntimeSealed(), "trusted_visible_reseals_despite_hidden_property_spoof");
	a.fire("beforeunload");
	await settle();
	check((await readWithStoredKey(session())).uuid === TEST_UUID_NODASH, "trusted_beforeunload_flushes");
	for (const fn of timers) fn();
	await settle();
	check(await isRuntimeSealed(), "cancelled_beforeunload_reseals");
	a.fire("beforeunload");
	a.visibility(true);
	await settle();
	check(!timers.size && session()?.v === 1, "trusted_hide_cancels_beforeunload_reseal_timer");
	const b = await openVaultTab();
	check(b.api.getPublicProfile().username === "RedTeamSteve" && b.internal.hasDirectSession() && await isRuntimeSealed(),
		"second_tab_restores_after_trusted_hidden_and_reseals");
	await b.internal.ingestDirectSession({ ...testAccount(), msRefreshToken: "newer" });
	a.fire("pagehide");
	await settle();
	check(await isRuntimeSealed(), "old_pagehide_cannot_unseal_visible_successor");
	b.fire("pagehide");
	await settle();
	check((await readWithStoredKey(session())).msRefreshToken === "newer", "pagehide_flushes_latest_snapshot");
	b.fire("pageshow");
	await settle();
	check(await isRuntimeSealed(), "trusted_pageshow_reseals");
	b.fire("pagehide");
	const reload = await openVaultTab();
	check(reload.api.getPublicProfile().uuidCompact === TEST_UUID_NODASH && await isRuntimeSealed(),
		"reload_restores_after_trusted_pagehide_and_reseals");
	// The tab opened while A was still visible must also be able to take
	// over after a real foreground transition, without another reload.
	reload.visibility(true);
	await settle();
	const ready = new Promise(resolve => early.api.onStateChange(resolve));
	early.visibility(false, false);
	await settle();
	check(!early.api.hasSession() && session()?.v === 1, "synthetic_show_cannot_claim_handoff");
	early.visibility(false);
	await ready;
	check(early.api.getPublicProfile().username === "RedTeamSteve" && await isRuntimeSealed(),
		"background_tab_retries_handoff_when_first_shown");
	await early.api.signOut();
	b.fire("pageshow");
	await settle();
	b.fire("pagehide");
	await settle();
	check(!session(), "stale_tab_cannot_restore_signed_out_record");
}

{
	let aborted = false;
	class AbortFirstFlush extends MockIDBObjectStore {
		put(value, key) {
			if (!aborted && key === "session_v1" && value.v === 1) {
				aborted = true;
				queueMicrotask(() => this.transaction._fire("abort", {}));
				return new MockIDBRequest();
			}
			return super.put(value, key);
		}
	}
	const tab = await openVaultTab({ IDBObjectStore: AbortFirstFlush });
	await tab.internal.ingestDirectSession(testAccount());
	tab.fire("beforeunload");
	await settle();
	check(aborted && await isRuntimeSealed(), "aborted_beforeunload_leaves_prior_seal");
	tab.fire("pagehide");
	await settle();
	check((await readWithStoredKey(session())).mcAccessToken === SECRET_JWT, "pagehide_retries_aborted_beforeunload");
	await tab.api.signOut();
}

// Hold a save across a hide, race it against a newer save, then sign out
// during encryption. Neither completion may restore stale credentials.
{
	let gate;
	const tab = await openVaultTab({
		crypto: {
			getRandomValues: crypto.getRandomValues.bind(crypto),
			subtle: {
				generateKey: crypto.subtle.generateKey.bind(crypto.subtle),
				decrypt: crypto.subtle.decrypt.bind(crypto.subtle),
				async encrypt(...args) {
					const hold = gate;
					if (hold) { hold.started.resolve(); await hold.release.promise; }
					return crypto.subtle.encrypt(...args);
				}
			}
		}
	});
	async function holdSave() {
		gate = { started: Promise.withResolvers(), release: Promise.withResolvers() };
		const pending = tab.internal.ingestDirectSession(testAccount());
		await gate.started.promise;
		const { release } = gate;
		gate = null;
		return () => { release.resolve(); return pending; };
	}
	const older = await holdSave();
	tab.visibility(true);
	await tab.internal.ingestDirectSession({ ...testAccount(), msRefreshToken: "latest" });
	await older();
	check((await readWithStoredKey(session())).msRefreshToken === "latest", "late_save_cannot_replace_hidden_rotation");
	tab.visibility(false);
	await settle();
	const late = await holdSave();
	await tab.api.signOut();
	await late();
	tab.fire("pagehide");
	await settle();
	check(!session() && !tab.api.hasSession(), "late_encryption_cannot_undo_signout");
}

{
	const xbl = Promise.withResolvers(), started = Promise.withResolvers();
	let refreshCount = 0;
	const tab = await openVaultTab({ fetch: async url => {
		if (url.endsWith("/token")) {
			refreshCount++;
			return Response.json({ access_token: "mock-ms", refresh_token: "rotated" });
		}
		if (url.endsWith("/authenticate")) { started.resolve(); return xbl.promise; }
		throw new Error("unexpected request");
	} });
	await tab.internal.ingestDirectSession({ ...testAccount(), expiresAtMs: 1 });
	const first = tab.internal.fetchDirectCertificates();
	await started.promise;
	const second = tab.internal.fetchDirectCertificates();
	tab.visibility(true);
	xbl.resolve(new Response(null, { status: 503 }));
	const results = await Promise.all([first, second]);
	const payload = await readWithStoredKey(session());
	check(refreshCount === 1 && results.every(r => !r.ok) && tab.api.hasSession() &&
		payload.mcAccessToken === SECRET_JWT && payload.msRefreshToken === "rotated",
		"direct_refresh_keeps_rotated_token_after_transient_exchange_failure");
	await tab.api.signOut();
}

{
	const replies = [];
	class TestSocket extends MockEventTarget {
		constructor() { super(); queueMicrotask(() => this._fire("open", {})); }
		send() {
			replies.push((status, body) => this._fire("message", { data: JSON.stringify({ id: 1, status, body }) }));
		}
		close() {}
	}
	const tab = await openVaultTab({ WebSocket: TestSocket });
	const endpoint = new URL(ctxObj.location.href);
	endpoint.protocol = "wss:";
	endpoint.hostname = "relay-1.invalid";
	const rpc = path => tab.internal.relayAuthRpc(endpoint.href, path, "{}");
	const profile = { name: "RelaySteve", id: TEST_UUID_NODASH };
	const link = rpc("/auth/device/poll");
	await settle();
	replies.shift()(200, { account: { profile, token: "first" } });
	await link;
	const late = rpc("/auth/skin"), rotation = rpc("/auth/certificates");
	await settle();
	tab.visibility(true);
	replies.pop()(200, { blob: { profile, token: "rotated" } });
	await rotation;
	replies.shift()(200, { account: { profile, token: "stale" } });
	await late;
	const rejected = rpc("/auth/join");
	await settle();
	replies.shift()(401, {});
	check((await rejected).status === 401 && tab.internal.hasRelayAccount() &&
		(await readWithStoredKey(session())).relayAccount.token === "rotated",
		"hidden_rotation_survives_out_of_order_reply_and_unauthorized_request");
	const reload = await openVaultTab();
	check(reload.internal.hasRelayAccount() && reload.api.getPublicProfile().username === profile.name && await isRuntimeSealed(),
		"restored_rotated_account_is_runtime_sealed");
	await reload.api.signOut();
}

console.log(`\nAUTH_REDTEAM_SUMMARY: passed=${passed} failed=${failed} warned=${warned} strict=${STRICT}`);
if (failed > 0) {
	console.error("FAILURES:\n  - " + failures.join("\n  - "));
	process.exit(1);
}
console.log("AUTH_REDTEAM_PASS");
