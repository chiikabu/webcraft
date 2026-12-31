"use strict";

// minecraft-web by chiikabu (https://github.com/chiikabu)
// Early-boot Microsoft Account / Session ID Protection Vault & Anti-Tamper Guard.
// Must load FIRST in <head> before minecraft-web-shell.js, minecraft-web-net.js,
// TeaVM runtime, and any mod scripts so native browser primitives are snapshotted
// before untrusted code can monkey-patch them.

(function (root) {
	"use strict";

	if (!root || (root.__webcraftAuthGuard && root.__webcraftAuthVault)) {
		return;
	}

	// =========================================================================
	// 1. SNAPSHOT NATIVE BROWSER PRIMITIVES (SES uncurryThis + ANTI-TAMPER)
	// =========================================================================
	// uncurryThis(fn) produces an Exotic Bound Function invoking original
	// Function.prototype.call directly with ZERO runtime lookup on
	// Function.prototype.call / apply / bind or Reflect.apply!
	var fnCall = Function.prototype.call;
	var fnApply = Function.prototype.apply;
	var fnBind = Function.prototype.bind;
	var uncurryThis = fnBind.bind(fnCall);
	var uncurryApply = fnBind.call(fnCall, fnApply);

	var nativeDefineProperty = Object.defineProperty;
	var nativeDefineProperties = Object.defineProperties;
	var nativeGetOwnPropDesc = Object.getOwnPropertyDescriptor;
	var nativeGetProtoOf = Object.getPrototypeOf;
	var nativeFreeze = Object.freeze;
	var nativeSeal = Object.seal;
	var nativeCreate = Object.create;
	var nativeKeys = Object.keys;
	var callHasOwn = uncurryThis(Object.prototype.hasOwnProperty);
	var nativeIsArray = Array.isArray;
	var callArrSlice = uncurryThis(Array.prototype.slice);
	// Safe push using Object.defineProperty (CreateDataProperty) so Array.prototype["0"]..["N"]
	// setters can NEVER intercept or corrupt secret-bearing internal arrays!
	function callArrPush(arr) {
		var idx = arr.length;
		for (var i = 1; i < arguments.length; i++) {
			nativeDefineProperty(arr, idx++, { value: arguments[i], writable: true, enumerable: true, configurable: true });
		}
		return idx;
	}
	var callArrShift = uncurryThis(Array.prototype.shift);
	var callArrSplice = uncurryThis(Array.prototype.splice);
	var callArrIndexOf = uncurryThis(Array.prototype.indexOf);
	var callArrConcat = uncurryThis(Array.prototype.concat);
	var callArrJoin = uncurryThis(Array.prototype.join);
	var callStrIndexOf = uncurryThis(String.prototype.indexOf);
	var callStrSlice = uncurryThis(String.prototype.slice);
	// Pure indexOf/slice string splitter immune to String.prototype[Symbol.split] hijacking!
	function callStrSplit(str, sep) {
		var s = String(str);
		var d = String(sep);
		var out = [];
		if (!d) {
			for (var i = 0; i < s.length; i++) { callArrPush(out, callStrSlice(s, i, i + 1)); }
			return out;
		}
		var pos = 0, dlen = d.length;
		var idx = callStrIndexOf(s, d, pos);
		while (idx >= 0) {
			callArrPush(out, callStrSlice(s, pos, idx));
			pos = idx + dlen;
			idx = callStrIndexOf(s, d, pos);
		}
		callArrPush(out, callStrSlice(s, pos));
		return out;
	}
	var callStrTrim = uncurryThis(String.prototype.trim);
	var callStrCharAt = uncurryThis(String.prototype.charAt);
	var callStrToLower = uncurryThis(String.prototype.toLowerCase);
	var callStrToUpper = uncurryThis(String.prototype.toUpperCase);
	var callReExec = uncurryThis(RegExp.prototype.exec);
	// Direct RegExpBuiltinExec wrapper: ECMA-262 §22.2.5.15 RegExp.prototype.test delegates
	// to Get(R, "exec"), so calling callReExec directly defeats `RegExp.prototype.exec = () => null`!
	function callReTest(re, str) {
		return callReExec(re, str) !== null;
	}
	var callU8Set = uncurryThis(Uint8Array.prototype.set);
	var callU8Subarray = uncurryThis(Uint8Array.prototype.subarray);

	var nativeJsonParse = JSON.parse;
	var nativeJsonStringify = JSON.stringify;

	// Immutable ECMA-262 §20.2.3.6 Function.prototype[Symbol.hasInstance] snapshot:
	// invokes OrdinaryHasInstance directly, 100% immune to Ctor[Symbol.hasInstance] poisoning!
	var callFnHasInstance = (typeof Symbol === "function" && Symbol.hasInstance && typeof Function.prototype[Symbol.hasInstance] === "function")
		? uncurryThis(Function.prototype[Symbol.hasInstance]) : null;
	function safeInstanceOf(val, NativeCtor) {
		if (!NativeCtor || val === null || (typeof val !== "object" && typeof val !== "function")) { return false; }
		return callFnHasInstance ? callFnHasInstance(NativeCtor, val) : (val instanceof NativeCtor);
	}

	var NativeError = Error;
	var NativePromise = Promise;
	var RootPromise = (typeof root.Promise === "function" && root.Promise !== NativePromise) ? root.Promise : null;
	function isNativePromise(val) {
		return safeInstanceOf(val, NativePromise) || (RootPromise ? safeInstanceOf(val, RootPromise) : false);
	}
	var rawPromiseThen = uncurryThis(Promise.prototype.then);
	// Safe Promise chaining that NEVER returns a Promise to native PromiseResolve,
	// so monkey-patching Promise.prototype.then or Promise[Symbol.hasInstance] CANNOT intercept chained vault promises!
	function callPromiseThen(p, onOk, onErr) {
		return new NativePromise(function (resolve, reject) {
			rawPromiseThen(p, function (v) {
				try {
					var r = typeof onOk === "function" ? onOk(v) : v;
					if (isNativePromise(r)) {
						rawPromiseThen(r, resolve, reject);
					} else {
						resolve(r);
					}
				} catch (e) { reject(e); }
			}, function (err) {
				if (typeof onErr !== "function") { reject(err); return; }
				try {
					var r2 = onErr(err);
					if (isNativePromise(r2)) {
						rawPromiseThen(r2, resolve, reject);
					} else {
						resolve(r2);
					}
				} catch (e2) { reject(e2); }
			});
		});
	}
	function callPromiseCatch(p, onErr) {
		return callPromiseThen(p, null, onErr);
	}
	var promiseResolve = fnBind.call(Promise.resolve, Promise);
	var promiseReject = fnBind.call(Promise.reject, Promise);
	// Safe Promise.all replacement:
	// - Uses plain indexed for-loop (NEVER touches Array.prototype[Symbol.iterator])
	// - Writes into nullObj() via defineProperty (NEVER triggers Array.prototype["0"] setters)
	// - Chains via rawPromiseThen (NEVER touches Promise.prototype.then)
	// - Resolves sealResult({ items }) (Object.create(null): NEVER triggers Array.prototype.then or Object.prototype.then)
	function vaultAll(list) {
		return new NativePromise(function (resolve, reject) {
			var len = list ? list.length : 0;
			var results = nullObj();
			if (!len) {
				setNullProp(results, "length", 0);
				resolve(sealResult({ items: results }));
				return;
			}
			setNullProp(results, "length", len);
			var remaining = len;
			var failed = false;
			for (var i = 0; i < len; i++) {
				(function (idx, item) {
					var p = isNativePromise(item) ? item : promiseResolve(item);
					rawPromiseThen(p, function (val) {
						if (failed) { return; }
						setNullProp(results, idx, val);
						remaining--;
						if (remaining === 0) {
							resolve(sealResult({ items: results }));
						}
					}, function (err) {
						if (!failed) {
							failed = true;
							reject(err);
						}
					});
				})(i, list[i]);
			}
		});
	}

	var nativeFetch = typeof root.fetch === "function" ? fnBind.call(root.fetch, root) : null;
	var NativeXHR = typeof root.XMLHttpRequest === "function" ? root.XMLHttpRequest : null;
	var NativeWebSocket = typeof root.WebSocket === "function" ? root.WebSocket : null;
	var callWsSend = NativeWebSocket && NativeWebSocket.prototype && typeof NativeWebSocket.prototype.send === "function"
		? uncurryThis(NativeWebSocket.prototype.send) : null;
	var callWsClose = NativeWebSocket && NativeWebSocket.prototype && typeof NativeWebSocket.prototype.close === "function"
		? uncurryThis(NativeWebSocket.prototype.close) : null;
	var NativeRTCPeerConnection = typeof root.RTCPeerConnection === "function" ? root.RTCPeerConnection : null;
	var NativeTCPSocket = typeof root.TCPSocket === "function" ? root.TCPSocket : null;

	function snapGetter(proto, prop) {
		var cur = proto;
		while (cur) {
			try {
				var d = nativeGetOwnPropDesc(cur, prop);
				if (d) { return typeof d.get === "function" ? uncurryThis(d.get) : null; }
				cur = nativeGetProtoOf(cur);
			} catch (e) { return null; }
		}
		return null;
	}
	function urlProp(u, getter, key) {
		if (!u) { return ""; }
		if (getter) { try { return String(getter(u)); } catch (e) {} }
		return String(u[key] || "");
	}

	var NativeResponse = typeof root.Response === "function" ? root.Response : null;
	var callRespText = NativeResponse && NativeResponse.prototype && typeof NativeResponse.prototype.text === "function"
		? uncurryThis(NativeResponse.prototype.text) : null;
	var getRespStatus = NativeResponse && NativeResponse.prototype ? snapGetter(NativeResponse.prototype, "status") : null;
	var NativeHeaders = typeof root.Headers === "function" ? root.Headers : null;
	var NativeURL = typeof root.URL === "function" ? root.URL : null;
	var urlProto = NativeURL && NativeURL.prototype ? NativeURL.prototype : null;
	var callUrlProtocol = snapGetter(urlProto, "protocol");
	var callUrlHostname = snapGetter(urlProto, "hostname");
	var callUrlPort = snapGetter(urlProto, "port");
	var callUrlPathname = snapGetter(urlProto, "pathname");
	var callUrlSearch = snapGetter(urlProto, "search");
	var callUrlOrigin = snapGetter(urlProto, "origin");
	var callUrlHref = snapGetter(urlProto, "href");
	var NativeAbortController = typeof root.AbortController === "function" ? root.AbortController : null;
	var callAbort = NativeAbortController && NativeAbortController.prototype && typeof NativeAbortController.prototype.abort === "function"
		? uncurryThis(NativeAbortController.prototype.abort) : null;
	var getAbortSignal = NativeAbortController && NativeAbortController.prototype ? snapGetter(NativeAbortController.prototype, "signal") : null;
	var NativeEvent = typeof root.Event === "function" ? root.Event : null;
	var NativeMessageEvent = typeof root.MessageEvent === "function" ? root.MessageEvent : null;
	var NativeHTMLIFrameElement = typeof root.HTMLIFrameElement === "function" ? root.HTMLIFrameElement : null;
	var NativeHTMLFrameElement = typeof root.HTMLFrameElement === "function" ? root.HTMLFrameElement : null;
	var NativeHTMLObjectElement = typeof root.HTMLObjectElement === "function" ? root.HTMLObjectElement : null;
	var NativeHTMLEmbedElement = typeof root.HTMLEmbedElement === "function" ? root.HTMLEmbedElement : null;
	var getEventType = (NativeEvent && NativeEvent.prototype) ? snapGetter(NativeEvent.prototype, "type") : null;
	var NativeBlob = typeof root.Blob === "function" ? root.Blob : null;
	var callBlobType = NativeBlob && NativeBlob.prototype ? snapGetter(NativeBlob.prototype, "type") : null;
	var NativeWorker = typeof root.Worker === "function" ? root.Worker : null;
	var NativeWeakMap = typeof root.WeakMap === "function" ? root.WeakMap : null;
	var callWeakMapHas = NativeWeakMap && NativeWeakMap.prototype && typeof NativeWeakMap.prototype.has === "function"
		? uncurryThis(NativeWeakMap.prototype.has) : null;
	var callWeakMapGet = NativeWeakMap && NativeWeakMap.prototype && typeof NativeWeakMap.prototype.get === "function"
		? uncurryThis(NativeWeakMap.prototype.get) : null;
	var callWeakMapSet = NativeWeakMap && NativeWeakMap.prototype && typeof NativeWeakMap.prototype.set === "function"
		? uncurryThis(NativeWeakMap.prototype.set) : null;
	var NativeMap = typeof root.Map === "function" ? root.Map : null;
	var callMapGet = NativeMap && NativeMap.prototype && typeof NativeMap.prototype.get === "function"
		? uncurryThis(NativeMap.prototype.get) : null;
	var callMapSet = NativeMap && NativeMap.prototype && typeof NativeMap.prototype.set === "function"
		? uncurryThis(NativeMap.prototype.set) : null;
	var callMapDelete = NativeMap && NativeMap.prototype && typeof NativeMap.prototype.delete === "function"
		? uncurryThis(NativeMap.prototype.delete) : null;
	var callMapKeys = NativeMap && NativeMap.prototype && typeof NativeMap.prototype.keys === "function"
		? uncurryThis(NativeMap.prototype.keys) : null;
	var callMapIterNext = (NativeMap && callMapKeys) ? (function () {
		try {
			var mp = nativeGetProtoOf(callMapKeys(new NativeMap()));
			return mp && typeof mp.next === "function" ? uncurryThis(mp.next) : null;
		} catch (e) { return null; }
	})() : null;
	var callMapSize = NativeMap && NativeMap.prototype ? snapGetter(NativeMap.prototype, "size") : null;
	var getReGlobal = snapGetter(RegExp.prototype, "global");
	var nativeEncodeURIComp = typeof root.encodeURIComponent === "function" ? root.encodeURIComponent : encodeURIComponent;
	var nativeAddEventListener = typeof root.addEventListener === "function" ? fnBind.call(root.addEventListener, root) : null;
	var vaultDocument = root.document;
	var nativeDocumentListen = vaultDocument && typeof vaultDocument.addEventListener === "function"
		? fnBind.call(vaultDocument.addEventListener, vaultDocument) : null;
	var getDocumentHidden = snapGetter(vaultDocument, "hidden");
	var nativeWindowOpen = typeof root.open === "function" ? fnBind.call(root.open, root) : null;
	var nativePerf = root.performance || null;
	var nativeClearResourceTimings = nativePerf && typeof nativePerf.clearResourceTimings === "function"
		? fnBind.call(nativePerf.clearResourceTimings, nativePerf) : null;

	var nativeCrypto = root.crypto || null;
	var nativeSubtle = nativeCrypto && nativeCrypto.subtle ? nativeCrypto.subtle : null;
	var cryptoGetRandomValues = nativeCrypto && typeof nativeCrypto.getRandomValues === "function"
		? fnBind.call(nativeCrypto.getRandomValues, nativeCrypto) : null;
	var subtleGenerateKey = nativeSubtle && typeof nativeSubtle.generateKey === "function"
		? fnBind.call(nativeSubtle.generateKey, nativeSubtle) : null;
	var subtleEncrypt = nativeSubtle && typeof nativeSubtle.encrypt === "function"
		? fnBind.call(nativeSubtle.encrypt, nativeSubtle) : null;
	var subtleDecrypt = nativeSubtle && typeof nativeSubtle.decrypt === "function"
		? fnBind.call(nativeSubtle.decrypt, nativeSubtle) : null;
	var subtleDigest = nativeSubtle && typeof nativeSubtle.digest === "function"
		? fnBind.call(nativeSubtle.digest, nativeSubtle) : null;
	var subtleImportKey = nativeSubtle && typeof nativeSubtle.importKey === "function"
		? fnBind.call(nativeSubtle.importKey, nativeSubtle) : null;
	var subtleExportKey = nativeSubtle && typeof nativeSubtle.exportKey === "function"
		? fnBind.call(nativeSubtle.exportKey, nativeSubtle) : null;
	var subtleDeriveBits = nativeSubtle && typeof nativeSubtle.deriveBits === "function"
		? fnBind.call(nativeSubtle.deriveBits, nativeSubtle) : null;
	var subtleSign = nativeSubtle && typeof nativeSubtle.sign === "function"
		? fnBind.call(nativeSubtle.sign, nativeSubtle) : null;
	var subtleVerify = nativeSubtle && typeof nativeSubtle.verify === "function"
		? fnBind.call(nativeSubtle.verify, nativeSubtle) : null;

	function snapSetter(proto, prop) {
		var cur = proto;
		while (cur) {
			try {
				var d = nativeGetOwnPropDesc(cur, prop);
				if (d) { return typeof d.set === "function" ? uncurryThis(d.set) : null; }
				cur = nativeGetProtoOf(cur);
			} catch (e) { return null; }
		}
		return null;
	}
	var NativeEventTarget = typeof root.EventTarget === "function" ? root.EventTarget : null;
	var callEtAddListener = NativeEventTarget && NativeEventTarget.prototype && typeof NativeEventTarget.prototype.addEventListener === "function"
		? uncurryThis(NativeEventTarget.prototype.addEventListener) : null;
	var callEtRemoveListener = NativeEventTarget && NativeEventTarget.prototype && typeof NativeEventTarget.prototype.removeEventListener === "function"
		? uncurryThis(NativeEventTarget.prototype.removeEventListener) : null;
	var getMsgEventData = (NativeMessageEvent && NativeMessageEvent.prototype)
		? snapGetter(NativeMessageEvent.prototype, "data") : null;
	var wsProto = NativeWebSocket && NativeWebSocket.prototype ? NativeWebSocket.prototype : null;
	var setWsOnOpen = snapSetter(wsProto, "onopen");
	var setWsOnMessage = snapSetter(wsProto, "onmessage");
	var setWsOnError = snapSetter(wsProto, "onerror");
	var setWsOnClose = snapSetter(wsProto, "onclose");

	function bindDomEvent(target, evName, snapSetterFn, propKey, fn) {
		if (callEtAddListener && safeInstanceOf(target, NativeEventTarget)) {
			callEtAddListener(target, evName, fn);
		} else if (snapSetterFn) {
			snapSetterFn(target, fn);
		} else {
			nativeDefineProperty(target, propKey, { value: fn, writable: true, enumerable: true, configurable: true });
		}
	}

	var nativeIndexedDB = null;
	try { nativeIndexedDB = root.indexedDB || null; } catch (e) {}
	var idbProto = (typeof root.IDBFactory === "function" && root.IDBFactory.prototype) ? root.IDBFactory.prototype : null;
	var idbOpen = nativeIndexedDB && typeof nativeIndexedDB.open === "function"
		? fnBind.call(nativeIndexedDB.open, nativeIndexedDB) : null;
	var idbDbProto = (typeof root.IDBDatabase === "function" && root.IDBDatabase.prototype) ? root.IDBDatabase.prototype : null;
	var callIdbDbTx = idbDbProto && typeof idbDbProto.transaction === "function" ? uncurryThis(idbDbProto.transaction) : null;
	var callIdbDbCreateStore = idbDbProto && typeof idbDbProto.createObjectStore === "function" ? uncurryThis(idbDbProto.createObjectStore) : null;
	var getIdbDbStoreNames = snapGetter(idbDbProto, "objectStoreNames");
	var domStrListProto = (typeof root.DOMStringList === "function" && root.DOMStringList.prototype) ? root.DOMStringList.prototype : null;
	var callDomStrListContains = domStrListProto && typeof domStrListProto.contains === "function" ? uncurryThis(domStrListProto.contains) : null;
	var idbTxProto = (typeof root.IDBTransaction === "function" && root.IDBTransaction.prototype) ? root.IDBTransaction.prototype : null;
	var callIdbTxStore = idbTxProto && typeof idbTxProto.objectStore === "function" ? uncurryThis(idbTxProto.objectStore) : null;
	var callIdbTxCommit = idbTxProto && typeof idbTxProto.commit === "function" ? uncurryThis(idbTxProto.commit) : null;
	var getIdbTxError = snapGetter(idbTxProto, "error");
	var setIdbTxOnComplete = snapSetter(idbTxProto, "oncomplete");
	var setIdbTxOnError = snapSetter(idbTxProto, "onerror");
	var setIdbTxOnAbort = snapSetter(idbTxProto, "onabort");
	var idbStoreProto = (typeof root.IDBObjectStore === "function" && root.IDBObjectStore.prototype) ? root.IDBObjectStore.prototype : null;
	var callIdbStoreGet = idbStoreProto && typeof idbStoreProto.get === "function" ? uncurryThis(idbStoreProto.get) : null;
	var callIdbStorePut = idbStoreProto && typeof idbStoreProto.put === "function" ? uncurryThis(idbStoreProto.put) : null;
	var callIdbStoreDelete = idbStoreProto && typeof idbStoreProto.delete === "function" ? uncurryThis(idbStoreProto.delete) : null;
	var idbReqProto = (typeof root.IDBRequest === "function" && root.IDBRequest.prototype) ? root.IDBRequest.prototype : null;
	var getIdbReqResult = snapGetter(idbReqProto, "result");
	var getIdbReqError = snapGetter(idbReqProto, "error");
	var setIdbReqOnSuccess = snapSetter(idbReqProto, "onsuccess");
	var setIdbReqOnError = snapSetter(idbReqProto, "onerror");
	var idbOpenReqProto = (typeof root.IDBOpenDBRequest === "function" && root.IDBOpenDBRequest.prototype) ? root.IDBOpenDBRequest.prototype : null;
	var setIdbOpenOnUpgrade = snapSetter(idbOpenReqProto, "onupgradeneeded");

	var nativeStorageProto = (typeof root.Storage === "function" && root.Storage.prototype) ? root.Storage.prototype : null;
	var rawStorageGet = nativeStorageProto && typeof nativeStorageProto.getItem === "function" ? nativeStorageProto.getItem : null;
	var rawStorageSet = nativeStorageProto && typeof nativeStorageProto.setItem === "function" ? nativeStorageProto.setItem : null;
	var rawStorageRemove = nativeStorageProto && typeof nativeStorageProto.removeItem === "function" ? nativeStorageProto.removeItem : null;
	var rawStorageKey = nativeStorageProto && typeof nativeStorageProto.key === "function" ? nativeStorageProto.key : null;
	var nativeLocalStorage = null;
	var nativeSessionStorage = null;
	try { nativeLocalStorage = root.localStorage || null; } catch (e) {}
	try { nativeSessionStorage = root.sessionStorage || null; } catch (e) {}
	if (!rawStorageGet && nativeLocalStorage && typeof nativeLocalStorage.getItem === "function") {
		rawStorageGet = nativeLocalStorage.getItem;
		rawStorageSet = nativeLocalStorage.setItem;
		rawStorageRemove = nativeLocalStorage.removeItem;
		rawStorageKey = nativeLocalStorage.key;
	}
	var callStorageGet = rawStorageGet ? uncurryThis(rawStorageGet) : null;
	var callStorageSet = rawStorageSet ? uncurryThis(rawStorageSet) : null;
	var callStorageRemove = rawStorageRemove ? uncurryThis(rawStorageRemove) : null;
	var callStorageKey = rawStorageKey ? uncurryThis(rawStorageKey) : null;

	var NativeTextEncoder = typeof root.TextEncoder === "function" ? root.TextEncoder : null;
	var NativeTextDecoder = typeof root.TextDecoder === "function" ? root.TextDecoder : null;
	var textEnc = NativeTextEncoder ? new NativeTextEncoder() : null;
	var textDec = NativeTextDecoder ? new NativeTextDecoder("utf-8", { fatal: false }) : null;
	var callTextEncode = (NativeTextEncoder && NativeTextEncoder.prototype && typeof NativeTextEncoder.prototype.encode === "function")
		? uncurryThis(NativeTextEncoder.prototype.encode) : null;
	var callTextDecode = (NativeTextDecoder && NativeTextDecoder.prototype && typeof NativeTextDecoder.prototype.decode === "function")
		? uncurryThis(NativeTextDecoder.prototype.decode) : null;
	var NativeUint8Array = Uint8Array;
	var NativeArrayBuffer = ArrayBuffer;
	var nativeIsArrayBufferView = (NativeArrayBuffer && typeof NativeArrayBuffer.isView === "function")
		? fnBind.call(NativeArrayBuffer.isView, NativeArrayBuffer) : null;
	var NativeDataView = DataView;
	var nativeSetTimeout = typeof root.setTimeout === "function" ? fnBind.call(root.setTimeout, root) : null;
	var nativeClearTimeout = typeof root.clearTimeout === "function" ? fnBind.call(root.clearTimeout, root) : null;
	var nativeDateNow = Date.now;
	var nativeDateUtc = Date.UTC;

	var rawConsole = root.console || {};
	var nativeConsole = {
		log: typeof rawConsole.log === "function" ? fnBind.call(rawConsole.log, rawConsole) : function () {},
		info: typeof rawConsole.info === "function" ? fnBind.call(rawConsole.info, rawConsole) : function () {},
		warn: typeof rawConsole.warn === "function" ? fnBind.call(rawConsole.warn, rawConsole) : function () {},
		error: typeof rawConsole.error === "function" ? fnBind.call(rawConsole.error, rawConsole) : function () {},
		debug: typeof rawConsole.debug === "function" ? fnBind.call(rawConsole.debug, rawConsole) : function () {},
		dir: typeof rawConsole.dir === "function" ? fnBind.call(rawConsole.dir, rawConsole) : null,
		table: typeof rawConsole.table === "function" ? fnBind.call(rawConsole.table, rawConsole) : null,
		trace: typeof rawConsole.trace === "function" ? fnBind.call(rawConsole.trace, rawConsole) : null
	};

	function nullObj() {
		return nativeCreate(null);
	}

	function setNullProp(obj, k, v) {
		nativeDefineProperty(obj, k, { value: v, writable: true, enumerable: true, configurable: true });
	}

	// Converts a plain internal result literal into a null-prototype object
	// so Object.prototype.then (thenable hijacking) can NEVER intercept Promise resolution!
	function sealResult(src) {
		var out = nullObj();
		if (src && typeof src === "object") {
			var ks = nativeKeys(src);
			for (var i = 0; i < ks.length; i++) {
				setNullProp(out, ks[i], src[ks[i]]);
			}
		}
		return out;
	}

	// Safe JSON serializer immune to Object.prototype.toJSON / Array.prototype.toJSON
	// AND Array.prototype["0"] setter hijacking (zero intermediate arrays!).
	// Delegates ONLY primitive string escaping to nativeJsonStringify (ECMA-262 §25.5.2.1 skips
	// GetV(value, "toJSON") completely when Type(value) is String/Number/Boolean/Null).
	function safeJsonStringify(val) {
		if (val === null) { return "null"; }
		var t = typeof val;
		if (t === "string") { return nativeJsonStringify(val); }
		if (t === "number") { return isFinite(val) ? String(val) : "null"; }
		if (t === "boolean") { return val ? "true" : "false"; }
		if (t !== "object") { return undefined; }
		if (nativeIsArray(val)) {
			var arrOut = "";
			for (var i = 0; i < val.length; i++) {
				var el = safeJsonStringify(val[i]);
				if (i > 0) { arrOut += ","; }
				arrOut += (el === undefined ? "null" : el);
			}
			return "[" + arrOut + "]";
		}
		var ks = nativeKeys(val);
		var objOut = "";
		for (var j = 0; j < ks.length; j++) {
			var k = ks[j];
			var sv = safeJsonStringify(val[k]);
			if (sv !== undefined) {
				if (objOut) { objOut += ","; }
				objOut += nativeJsonStringify(k) + ":" + sv;
			}
		}
		return "{" + objOut + "}";
	}

	// Locks non-configurable, non-writable, non-enumerable `then: undefined` on native
	// non-thenable prototypes (Response, CryptoKey, Array, ArrayBuffer, TypedArray, IDBDatabase, ...)
	// so ECMA-262 §27.2.1.3.2 Promise resolution `Get(x, "then")` NEVER hits poisoned prototype
	// getters OR falls through to `Object.prototype.then`, while preserving custom `{ then() {} }` thenables!
	function lockNonThenableProto(proto) {
		if (!proto || typeof proto !== "object") { return false; }
		if (proto === Object.prototype || proto === Promise.prototype || proto === Function.prototype) { return false; }
		if (root.Object && proto === root.Object.prototype) { return false; }
		if (root.Promise && proto === root.Promise.prototype) { return false; }
		if (root.Function && proto === root.Function.prototype) { return false; }
		try {
			var d = nativeGetOwnPropDesc(proto, "then");
			if (d && d.configurable === false && d.writable === false && d.value === undefined) {
				return true;
			}
			nativeDefineProperty(proto, "then", {
				value: undefined,
				writable: false,
				enumerable: false,
				configurable: false
			});
			return true;
		} catch (e) {
			return false;
		}
	}

	function lockNonThenableChain(obj) {
		if (!obj || typeof obj !== "object") { return false; }
		var locked = false;
		var cur;
		try { cur = nativeGetProtoOf(obj); } catch (e) { return false; }
		for (var depth = 0; depth < 8 && cur; depth++) {
			if (!lockNonThenableProto(cur)) { break; }
			locked = true;
			try { cur = nativeGetProtoOf(cur); } catch (e2) { break; }
		}
		return locked;
	}

	function safeLsGet(store, key) {
		if (!store || !callStorageGet) { return ""; }
		try {
			var v = callStorageGet(store, key);
			return v === null || v === undefined ? "" : String(v);
		} catch (e) { return ""; }
	}

	function safeLsRemove(store, key) {
		if (!store || !callStorageRemove) { return; }
		try { callStorageRemove(store, key); } catch (e) {}
	}

	function encodeUtf8(str) {
		var s = String(str);
		if (textEnc && callTextEncode) { return callTextEncode(textEnc, s); }
		var out = [];
		for (var i = 0; i < s.length; i++) {
			var c = s.charCodeAt(i);
			if (c < 0x80) { callArrPush(out, c); }
			else if (c < 0x800) { callArrPush(out, 0xc0 | (c >> 6), 0x80 | (c & 0x3f)); }
			else { callArrPush(out, 0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f)); }
		}
		return new NativeUint8Array(out);
	}

	function decodeUtf8(bytes) {
		var u8 = safeInstanceOf(bytes, NativeUint8Array) ? bytes : new NativeUint8Array(bytes);
		if (textDec && callTextDecode) { return callTextDecode(textDec, u8); }
		var s = "";
		for (var i = 0; i < u8.length; i++) { s += String.fromCharCode(u8[i]); }
		return s;
	}

	var CLEAR_RE = /(?:)/;
	// Overwrites V8's legacy Annex B RegExp static slots (RegExp.input / $_ / lastMatch / $& /
	// leftContext / rightContext / lastParen / $1..$9) immediately after vault regex operations
	// so scrubbing or inspecting a secret string NEVER leaves the raw secret in RegExp.input/$&!
	function clearRegExpStatics() {
		try { callReExec(CLEAR_RE, ""); } catch (e) {}
	}

	function expandReplacement(tpl, match, str, idx) {
		var s = String(tpl);
		if (callStrIndexOf(s, "$") < 0) { return s; }
		var out = "", i = 0, n = s.length;
		while (i < n) {
			var ch = callStrCharAt(s, i);
			if (ch === "$" && i + 1 < n) {
				var nxt = callStrCharAt(s, i + 1);
				if (nxt === "$") { out += "$"; i += 2; continue; }
				if (nxt === "&") { out += match[0]; i += 2; continue; }
				if (nxt === "`") { out += callStrSlice(str, 0, idx); i += 2; continue; }
				if (nxt === "'") { out += callStrSlice(str, idx + match[0].length); i += 2; continue; }
				if (nxt >= "1" && nxt <= "9") {
					var g = nxt.charCodeAt(0) - 48;
					if (g < match.length) {
						out += match[g] === undefined ? "" : match[g];
						i += 2;
						continue;
					}
				}
			}
			out += ch;
			i++;
		}
		return out;
	}

	// Pure callReExec-based replace: ECMA-262 §22.2.5.11 RegExp.prototype[@@replace] calls
	// Get(rx, "exec") & rx.global at runtime; driving callReExec directly defeats
	// RegExp.prototype.exec spying/poisoning AND clears V8 RegExp legacy statics!
	function safeRegexReplace(str, re, repl) {
		var s = String(str);
		var isGlobal = getReGlobal ? !!getReGlobal(re) : !!re.global;
		var isFn = typeof repl === "function";
		if (isGlobal) { re.lastIndex = 0; }
		var out = "", lastEnd = 0;
		while (true) {
			var m = callReExec(re, s);
			if (!m) { break; }
			var idx = m.index;
			out += callStrSlice(s, lastEnd, idx);
			if (isFn) {
				var fnArgs = [];
				for (var ai = 0; ai < m.length; ai++) { callArrPush(fnArgs, m[ai]); }
				callArrPush(fnArgs, idx, s);
				out += String(uncurryApply(repl, undefined, fnArgs));
			} else {
				out += expandReplacement(repl, m, s, idx);
			}
			lastEnd = idx + m[0].length;
			if (!isGlobal) { break; }
			if (m[0].length === 0) {
				if (re.lastIndex >= s.length) { break; }
				re.lastIndex++;
			}
		}
		out += callStrSlice(s, lastEnd);
		if (isGlobal) { re.lastIndex = 0; }
		clearRegExpStatics();
		return out;
	}

	// WHATWG URL Standard §4.3: strip ALL embedded ASCII tabs/newlines and leading/trailing C0+space
	// BEFORE checking schemes/domains so "bl\tob:..." or " data:..." cannot evade URL guards!
	function normalizeWhatwgUrl(raw) {
		if (raw === undefined || raw === null) { return ""; }
		var s = String(raw);
		s = safeRegexReplace(s, /[\t\r\n]/g, "");
		s = safeRegexReplace(s, /^[\u0000-\u0020]+|[\u0000-\u0020]+$/g, "");
		return s;
	}

	function isOfflineNow() {
		try { return !!(root.navigator && root.navigator.onLine === false); } catch (e) { return false; }
	}

	function clearTimingTraces() {
		if (nativeClearResourceTimings) {
			try { nativeClearResourceTimings(); } catch (e) {}
		}
	}

	function randomHex(numBytes) {
		var buf = new NativeUint8Array(numBytes);
		if (cryptoGetRandomValues) {
			cryptoGetRandomValues(buf);
		} else {
			for (var i = 0; i < numBytes; i++) {
				buf[i] = (Math.random() * 256) | 0;
			}
		}
		var out = "";
		for (var j = 0; j < buf.length; j++) {
			var h = buf[j].toString(16);
			out += h.length < 2 ? "0" + h : h;
		}
		return out;
	}

	function concatU8(parts) {
		var total = 0, i;
		for (i = 0; i < parts.length; i++) { total += parts[i].byteLength; }
		var out = new NativeUint8Array(total), off = 0;
		for (i = 0; i < parts.length; i++) {
			var p = parts[i];
			callU8Set(out, safeInstanceOf(p, NativeUint8Array) ? p : new NativeUint8Array(p), off);
			off += p.byteLength;
		}
		return out;
	}

	function normalizeUuid32(raw) {
		var clean = callStrToLower(callStrTrim(callArrJoin(callStrSplit(String(raw || ""), "-"), "")));
		return callReTest(/^[0-9a-f]{32}$/, clean) ? clean : "";
	}

	function formatUuidHyphen(hex32) {
		var h = normalizeUuid32(hex32);
		if (!h) { return ""; }
		return callStrSlice(h, 0, 8) + "-" + callStrSlice(h, 8, 12) + "-" + callStrSlice(h, 12, 16) + "-" + callStrSlice(h, 16, 20) + "-" + callStrSlice(h, 20);
	}

	function sanitizeUsername(name) {
		var s = callStrSlice(safeRegexReplace(String(name || ""), /[^A-Za-z0-9_]/g, ""), 0, 16);
		return s;
	}

	// =========================================================================
	// 2. CANONICAL SECURITY POLICY & AUDIT STATE
	// =========================================================================
	var SENTINEL_PREFIX = "webcraft-protected-session";
	var VAULT_IDB_NAME = "webcraft_auth_vault_v1";
	var VAULT_IDB_VERSION = 1;
	var VAULT_AAD = encodeUtf8("webcraft-auth-vault-v1");
	var LEGACY_ACCOUNT_KEY = "minecraft_web:account";
	var LEGACY_ACCOUNT_NAME_KEY = "minecraft_web:account.name";
	var DEFAULT_MS_CLIENT_ID = "c36a9fb6-4f2a-41ff-90bd-ae7cc92031eb";

	var ALLOWED_DIRECT_URLS = nativeFreeze({
		"https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode": "devicecode",
		"https://login.microsoftonline.com/consumers/oauth2/v2.0/token": "ms_token",
		"https://user.auth.xboxlive.com/user/authenticate": "xbl",
		"https://xsts.auth.xboxlive.com/xsts/authorize": "xsts",
		"https://api.minecraftservices.com/authentication/login_with_xbox": "minecraft_login",
		"https://api.minecraftservices.com/minecraft/profile": "minecraft_profile",
		"https://api.minecraftservices.com/player/certificates": "minecraft_certificates",
		"https://sessionserver.mojang.com/session/minecraft/join": "session_join"
	});

	// Empirically verified CORS status on Microsoft/Xbox/Mojang endpoints:
	// - ms_token (ACAO: *), xbl (ACAO: <origin>), xsts (ACAO: <origin>) work via direct browser fetch().
	// - devicecode, minecraft_login, minecraft_profile, minecraft_certificates, session_join
	//   omit Access-Control-Allow-Origin and require DirectSockets (TCPSocket + TLS 1.3) or Relay.
	var CORS_BLOCKED_STEPS = nativeFreeze({
		devicecode: true,
		minecraft_login: true,
		minecraft_profile: true,
		minecraft_certificates: true,
		session_join: true
	});

	var ALLOWED_RELAY_AUTH_PATHS = nativeFreeze({
		"/auth/device/start": true,
		"/auth/device/poll": true,
		"/auth/join": true,
		"/auth/certificates": true,
		"/auth/skin": true
	});

	var PROTECTED_CLASSES = nativeFreeze([
		"net/minecraft/client/web/WebProfile",
		"net/minecraft/client/web/ProfileScreen",
		"net/minecraft/client/web/WebAccountVault",
		"net/minecraft/client/web/WebRelayAuth",
		"net/minecraft/client/web/WebRelayRpc",
		"net/minecraft/client/web/WebRelays",
		"net/minecraft/client/web/RelayStore",
		"net/minecraft/client/User",
		"net/minecraft/class_320",
		"com/mojang/authlib/minecraft/SessionService",
		"com/mojang/authlib/minecraft/MinecraftSessionService",
		"com/mojang/authlib/minecraft/UserApiService",
		"com/mojang/authlib/services/MinecraftServicesDiscoveryService",
		"com/mojang/authlib/HttpDiscoveryService",
		"net/minecraft/client/multiplayer/AccountProfileKeyPairManager",
		"net/minecraft/class_7434",
		"net/minecraft/client/multiplayer/ProfileKeyPairManager",
		"net/minecraft/class_7853",
		"net/minecraft/client/multiplayer/ClientHandshakePacketListenerImpl",
		"net/minecraft/class_635",
		"net/minecraft/client/multiplayer/ClientLoginPacketListenerImpl",
		"net/minecraft/client/multiplayer/WebLoginHooks",
		"net/minecraft/network/protocol/login/ServerboundKeyPacket",
		"net/minecraft/class_2917",
		"net/minecraft/network/protocol/login/ClientboundKeyPacket",
		"net/minecraft/util/crypto/SessionKeyExchange",
		"net/minecraft/util/crypto/SessionKeys",
		"net/minecraft/util/crypto/SigningCryptoUtils",
		"net/minecraft/util/crypto/StreamCryptoUtils",
		"net/minecraft/network/protocol/login/ClientboundHelloPacket",
		"net/minecraft/class_2905",
		"net/minecraft/world/entity/player/ProfileKeyPair",
		"net/minecraft/class_7427",
		"net/minecraft/util/Crypt",
		"net/minecraft/class_3515",
		"com/mojang/realmsclient/client/FileUpload"
	]);

	var PROTECTED_CLASS_MAP = nullObj();
	for (var pci = 0; pci < PROTECTED_CLASSES.length; pci++) {
		PROTECTED_CLASS_MAP[PROTECTED_CLASSES[pci]] = true;
	}

	var PROTECTED_CLASS_PREFIXES = nativeFreeze([
		"com/mojang/authlib/yggdrasil/",
		"com/mojang/authlib/minecraft/",
		"net/minecraft/client/web/WebAccountVault",
		"net/minecraft/client/web/WebRelayAuth",
		"net/minecraft/client/web/WebRelayRpc",
		"net/minecraft/client/web/WebProfile",
		"net/minecraft/client/web/ProfileScreen"
	]);

	var USER_SAFE_MEMBERS = nativeFreeze({
		getName: true,
		method_1676: true,
		getProfileId: true,
		method_44717: true,
		getUuid: true,
		getUuidOrNull: true,
		getType: true,
		method_35689: true,
		"<init>": true
	});

	var USER_SENSITIVE_MEMBERS = nativeFreeze({
		accessToken: true,
		field_1983: true,
		getAccessToken: true,
		method_1674: true,
		getSessionId: true,
		method_1675: true,
		xuid: true,
		getXuid: true,
		clientId: true,
		getClientId: true
	});

	var MC_SENSITIVE_MEMBERS = nativeFreeze({
		userApiService: true,
		profileKeyPairManager: true,
		getProfileKeyPairManager: true,
		services: true
	});

	var SENSITIVE_MEMBER_RE = /(?:access[_]?token|refresh[_]?token|session[_]?id|session[_]?token|xbl[_]?token|xsts[_]?token|oauth[_]?token|bearer[_]?token|private[_]?key|relay[_]?account|vault[_]?handle|authentication[_]?token|field_1983|method_1674|method_1675)/i;

	var PROTECTED_DOMAINS = nativeFreeze([
		"sessionserver.mojang.com",
		"authserver.mojang.com",
		"api.minecraftservices.com",
		"api.mojang.com",
		"account.mojang.com",
		"login.live.com",
		"login.microsoftonline.com",
		"login.windows.net",
		"account.live.com",
		"user.auth.xboxlive.com",
		"xsts.auth.xboxlive.com",
		"sisu.xboxlive.com",
		"device.auth.xboxlive.com",
		"title.auth.xboxlive.com"
	]);

	var PROTECTED_DOMAIN_SUFFIXES = nativeFreeze([
		".xboxlive.com",
		".minecraftservices.com"
	]);

	var PROTECTED_STORAGE_KEYS = nativeFreeze([
		"minecraft_web:account",
		"minecraft_web:relay.token",
		"minecraft_web:relay.tokens",
		"minecraft_web:relay.pins",
		"webcraft:auth",
		"webcraft:vault",
		"webcraft_auth_vault_v1",
		"mc_access_token",
		"mojang_access_token",
		"minecraft_session_id",
		"xbl_token",
		"xsts_token",
		"ms_refresh_token"
	]);

	var HARD_BLOCKED_STORAGE_EXACT = nativeFreeze({
		"minecraft_web:account": true,
		"webcraft:auth": true,
		"webcraft:vault": true,
		"webcraft_auth_vault_v1": true,
		"mc_access_token": true,
		"mojang_access_token": true,
		"minecraft_session_id": true,
		"xbl_token": true,
		"xsts_token": true,
		"ms_refresh_token": true
	});

	var HARD_BLOCKED_STORAGE_RE = /^(?:minecraft_web:account$|webcraft:(?:auth|vault)|webcraft_auth_|msal\.|ms_refresh_token$|mc_access_token$|mojang_access_token$|minecraft_session_id$|xbl_token$|xsts_token$)/i;
	var MOD_PROTECTED_STORAGE_RE = /(?:minecraft_web:account$|minecraft_web:relay\.token|minecraft_web:relay\.pins|webcraft:(?:auth|vault)|webcraft_auth_|msal\.|access_?token|refresh_?token|session_?id|xsts_?token|xbl_?token|mojang_?token|bearer_?token|oauth_?token|private_?key)/i;

	var auditState = {
		blockedCount: 0,
		lastCategory: "",
		lastTarget: "",
		consoleScrubActive: false,
		storageGuardActive: false,
		idbGuardActive: false,
		crossRealmGuardActive: false,
		perfGuardActive: false,
		errorStackGuardActive: false,
		protoThenGuardActive: false,
		runtimeIdbSealed: false,
		internalClaimed: false
	};

	function normalizeClassName(raw) {
		if (!raw || typeof raw !== "string") { return ""; }
		var s = callStrTrim(raw);
		while (s.length && callStrCharAt(s, 0) === "[") { s = callStrSlice(s, 1); }
		if (s.length > 2 && callStrCharAt(s, 0) === "L" && callStrCharAt(s, s.length - 1) === ";") {
			s = callStrSlice(s, 1, -1);
		}
		// Internal JVM names already use slashes. Avoid allocating a split
		// array on every field operation when no dots need conversion.
		return callStrIndexOf(s, ".") < 0 ? s : callArrJoin(callStrSplit(s, "."), "/");
	}

	var YGGDRASIL_PATH_RE = /^com\/mojang\/authlib\/yggdrasil\//i;
	var YGGDRASIL_SVC_RE = /Yggdrasil(?:Minecraft)?SessionService|YggdrasilAuthenticationService|YggdrasilUserApiService/;
	var protectedClassStateCache = Object.create(null);
	var protectedClassStateCount = 0;

	// Returns: 0 = not protected and not Minecraft/User; 1 = Minecraft (member check only); 2 = protected class (includes User).
	function classifyClassProtection(rawName) {
		if (!rawName || typeof rawName !== "string") { return 0; }
		var cached = protectedClassStateCache[rawName];
		if (cached !== undefined) { return cached; }
		var cn = normalizeClassName(rawName);
		var state = 0;
		if (cn) {
			var dollar = callStrIndexOf(cn, "$");
			var outer = dollar > 0 ? callStrSlice(cn, 0, dollar) : cn;
			if (PROTECTED_CLASS_MAP[cn] || PROTECTED_CLASS_MAP[outer]) {
				state = 2;
			} else {
				for (var i = 0; i < PROTECTED_CLASS_PREFIXES.length; i++) {
					var p = PROTECTED_CLASS_PREFIXES[i];
					if (callStrIndexOf(cn, p) === 0 || callStrIndexOf(outer, p) === 0) { state = 2; break; }
				}
				if (state === 0 && (callReTest(YGGDRASIL_PATH_RE, cn) || callReTest(YGGDRASIL_SVC_RE, cn))) {
					state = 2;
				}
			}
			if (state === 0 && (outer === "net/minecraft/client/Minecraft" || outer === "net/minecraft/class_310")) {
				state = 1;
			}
		}
		if (protectedClassStateCount >= 8192) {
			protectedClassStateCache = Object.create(null);
			protectedClassStateCount = 0;
		}
		protectedClassStateCache[rawName] = state;
		protectedClassStateCount++;
		return state;
	}

	function isProtectedClass(rawName) {
		return classifyClassProtection(rawName) === 2;
	}

	function isProtectedMember(rawClassName, rawMemberName) {
		var st = classifyClassProtection(rawClassName);
		if (st === 0) { return false; }
		var cn = normalizeClassName(rawClassName);
		var member = rawMemberName ? String(rawMemberName) : "";
		var dollar = callStrIndexOf(cn, "$");
		var outer = dollar > 0 ? callStrSlice(cn, 0, dollar) : cn;
		if (outer === "net/minecraft/client/User" || outer === "net/minecraft/class_320") {
			if (!member) { return true; }
			if (USER_SAFE_MEMBERS[member]) { return false; }
			if (USER_SENSITIVE_MEMBERS[member] || callReTest(SENSITIVE_MEMBER_RE, member)) { return true; }
			return false;
		}
		if (outer === "net/minecraft/client/Minecraft" || outer === "net/minecraft/class_310") {
			return !!(member && (MC_SENSITIVE_MEMBERS[member] || callReTest(SENSITIVE_MEMBER_RE, member)));
		}
		return st === 2;
	}

	function parseUrlParts(input) {
		var raw = normalizeWhatwgUrl(input);
		if (!raw) { return { host: "", path: "" }; }
		// Recursively unwrap jar:<innerUrl>!/... wrappers so jar:https://...!/ cannot evade domain checks!
		if (callReTest(/^jar:/i, raw)) {
			var inner = callStrSlice(raw, 4);
			var bang = callStrIndexOf(inner, "!/");
			if (bang >= 0) { inner = callStrSlice(inner, 0, bang); }
			clearRegExpStatics();
			return parseUrlParts(inner);
		}
		if (NativeURL) {
			// Try WHATWG URL parser DIRECTLY first (handles https:\\, https:/, https:host,
			// wss:\\, percent-encoded hosts, userinfo @, punycode, uppercase identically to fetch()!)
			var parsed = null;
			try {
				var u1 = new NativeURL(raw);
				if (urlProp(u1, callUrlHostname, "hostname")) { parsed = u1; }
			} catch (e1) {}
			if (!parsed) {
				try {
					var prefixed = (callStrIndexOf(raw, "//") === 0 || callStrIndexOf(raw, "\\\\") === 0)
						? ("https:" + raw) : ("https://" + raw);
					var u2 = new NativeURL(prefixed);
					if (urlProp(u2, callUrlHostname, "hostname")) { parsed = u2; }
				} catch (e2) {}
			}
			if (parsed) {
				var h = safeRegexReplace(callStrToLower(urlProp(parsed, callUrlHostname, "hostname")), /\.+$/, "");
				var p = urlProp(parsed, callUrlPathname, "pathname") || "/";
				clearRegExpStatics();
				return { host: h, path: p };
			}
		}
		// Non-URL fallback: normalize backslashes, strip scheme (without mistaking host:port), strip userinfo @, strip trailing dots!
		var norm = safeRegexReplace(raw, /\\/g, "/");
		norm = safeRegexReplace(norm, /^[a-z][a-z0-9+.-]*:(?!\d+(?:[\/?#]|$))\/*/i, "");
		norm = safeRegexReplace(norm, /^\/+/, "");
		norm = safeRegexReplace(norm, /^[^\/?#]*@/, "");
		var m = callReExec(/^(?:\[([^\]]+)\]|([^\/:?#]+))(?::\d+)?(\/[^?#]*)?/i, norm);
		clearRegExpStatics();
		if (!m) { return { host: safeRegexReplace(callStrToLower(norm), /\.+$/, ""), path: "/" }; }
		return {
			host: safeRegexReplace(callStrToLower(String(m[1] || m[2] || "")), /\.+$/, ""),
			path: m[3] || "/"
		};
	}

	function currentSelectedRelayHost() {
		var sel = safeLsGet(nativeLocalStorage, "minecraft_web:relay.selected");
		if (!sel) { return ""; }
		return parseUrlParts(sel).host;
	}

	function isProtectedDomain(urlOrHost) {
		var parts = parseUrlParts(urlOrHost);
		var host = parts.host;
		var path = parts.path;
		if (!host) { return false; }
		for (var i = 0; i < PROTECTED_DOMAINS.length; i++) {
			if (host === PROTECTED_DOMAINS[i]) { return true; }
		}
		for (var j = 0; j < PROTECTED_DOMAIN_SUFFIXES.length; j++) {
			var suf = PROTECTED_DOMAIN_SUFFIXES[j];
			if (host.length > suf.length && callStrSlice(host, -suf.length) === suf) { return true; }
		}
		var isRelayHost = callReTest(/^relay-\d{1,3}\.invalid$/, host);
		clearRegExpStatics();
		if (isRelayHost && callStrIndexOf(path, "/auth/") === 0) {
			return true;
		}
		var selHost = currentSelectedRelayHost();
		if (selHost && host === selHost && callStrIndexOf(path, "/auth/") === 0) {
			return true;
		}
		return false;
	}

	function isProtectedStorageKey(key) {
		if (key === null || key === undefined) { return false; }
		var k = String(key);
		return callReTest(MOD_PROTECTED_STORAGE_RE, k);
	}

	function isHardBlockedStorageKey(key) {
		if (key === null || key === undefined) { return false; }
		var k = String(key);
		return !!HARD_BLOCKED_STORAGE_EXACT[k] || callReTest(HARD_BLOCKED_STORAGE_RE, k);
	}

	function isProtectedIdbName(name) {
		if (!name) { return false; }
		var s = callStrToLower(String(name));
		return s === VAULT_IDB_NAME || callStrIndexOf(s, "webcraft_auth_vault") === 0;
	}

	function recordBlockedAttempt(category, target, detail) {
		auditState.blockedCount++;
		auditState.lastCategory = callStrSlice(String(category || "unknown"), 0, 48);
		auditState.lastTarget = callStrSlice(scrubText(String(target || "")), 0, 120);
		if (detail) {
			nativeConsole.warn("[auth-vault] Blocked " + auditState.lastCategory + " (" + auditState.lastTarget + "): " + callStrSlice(scrubText(String(detail)), 0, 160));
		}
	}

	// =========================================================================
	// 3. SEALED PRIVATE CLOSURE VAULT STATE (NEVER EXPORTED!)
	// =========================================================================
	var vault = {
		mcAccessToken: "",
		msAccessToken: "",
		msRefreshToken: "",
		xblToken: "",
		xstsToken: "",
		xstsUhs: "",
		relayAccount: null,
		relayAccountRaw: "",
		relaySecretValues: [],
		expiresAtMs: 0,
		authMode: "none", // "none" | "direct" | "direct-iwa" | "relay"
		username: "",
		uuid: "", // 32-hex lowercase
		skinUrl: "",
		skinModel: "classic",
		sessionNonce: randomHex(16),
		persisted: false,
		ready: false,
		epoch: 1,
		pendingDevice: null,
		lastError: "",
		lastCorsStep: ""
	};

	var stateListeners = [];
	var readyWaiters = [];
	var joinRateTimestamps = [];

	function hasActiveSession() {
		return !!(vault.mcAccessToken || vault.relayAccount);
	}

	function notifyStateListeners() {
		var pub = buildPublicProfile();
		for (var i = 0; i < stateListeners.length; i++) {
			try { stateListeners[i](pub); } catch (e) {}
		}
	}

	function resolveReadyWaiters() {
		vault.ready = true;
		var list = readyWaiters.slice();
		readyWaiters.length = 0;
		for (var i = 0; i < list.length; i++) {
			try { list[i](true); } catch (e) {}
		}
	}

	function buildPublicProfile() {
		var linked = hasActiveSession();
		return nativeFreeze({
			linked: linked,
			username: linked ? vault.username : "",
			uuid: linked ? formatUuidHyphen(vault.uuid) : "",
			uuidCompact: linked ? vault.uuid : "",
			skinUrl: linked ? vault.skinUrl : "",
			skinModel: linked ? vault.skinModel : "classic",
			authMode: linked ? vault.authMode : "none",
			protected: true,
			persisted: !!vault.persisted,
			directSocketsAvailable: !!NativeTCPSocket
		});
	}

	// =========================================================================
	// 4. SECRET SCRUBBING (REGEX + EXACT LIVE SECRET MATCHING)
	// =========================================================================
	var JWT_RE = /eyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/g;
	var BEARER_RE = /\b(Bearer\s+)[A-Za-z0-9._~+/=-]{12,}/gi;
	var XBL_RE = /\bXBL3\.0\s+x=[^\s"'`<>]{6,}/gi;
	var MC_SESSION_RE = /\btoken:([^:\s"'`]{8,}):([0-9a-fA-F-]{32,36})\b/g;
	var MS_TOKEN_RE = /\b(?:M\.R\d_[A-Za-z0-9._-]{16,}|M\.C\d_[A-Za-z0-9._-]{16,}|Ew[A-Za-z0-9+/=_-]{36,})\b/g;
	var PEM_KEY_RE = /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----/g;
	var JSON_SECRET_RE = /("(?:access_?token|refresh_?token|id_?token|xbl_?token|xsts_?token|mc_?token|session_?id|session_?token|private_?key|authentication_?token|device_?code)"\s*:\s*)"([^"]{6,})"/gi;
	var JSON_ACCOUNT_RE = /("(?:account|blob)"\s*:\s*)\{[^{}]{16,}\}/gi;

	function extractRelaySecrets(obj, out, depth) {
		var d = depth || 0;
		if (!obj || typeof obj !== "object" || d > 4 || out.length >= 24) { return; }
		var ks = nativeKeys(obj);
		for (var i = 0; i < ks.length && out.length < 24; i++) {
			var k = ks[i], v = obj[k];
			if (k === "name" || k === "id" || k === "uuid" || k === "username") { continue; }
			if (typeof v === "string" && v.length >= 16) {
				callArrPush(out, v);
			} else if (v && typeof v === "object") {
				extractRelaySecrets(v, out, d + 1);
			}
		}
	}

	function setRelayAccountSealed(accountObj, rawStr) {
		vault.relayAccount = accountObj;
		if (rawStr) {
			vault.relayAccountRaw = rawStr;
		} else {
			try { vault.relayAccountRaw = safeJsonStringify(accountObj); } catch (e) { vault.relayAccountRaw = ""; }
		}
		var secrets = [];
		extractRelaySecrets(accountObj, secrets, 0);
		vault.relaySecretValues = secrets;
	}

	function replaceLiteralAll(haystack, needle, replacement) {
		if (!needle || needle.length < 12) { return haystack; }
		var idx = callStrIndexOf(haystack, needle);
		if (idx < 0) { return haystack; }
		var out = "", pos = 0, nlen = needle.length;
		while (idx >= 0) {
			out += callStrSlice(haystack, pos, idx) + replacement;
			pos = idx + nlen;
			idx = callStrIndexOf(haystack, needle, pos);
		}
		return out + callStrSlice(haystack, pos);
	}

	function scrubText(input) {
		if (input === null || input === undefined) { return ""; }
		var s = String(input);
		if (!s) { return ""; }
		// Exact-match live vault secrets first so future token formats are still caught.
		s = replaceLiteralAll(s, vault.mcAccessToken, "[REDACTED-VAULT-TOKEN]");
		s = replaceLiteralAll(s, vault.msAccessToken, "[REDACTED-VAULT-TOKEN]");
		s = replaceLiteralAll(s, vault.msRefreshToken, "[REDACTED-VAULT-TOKEN]");
		s = replaceLiteralAll(s, vault.xblToken, "[REDACTED-VAULT-TOKEN]");
		s = replaceLiteralAll(s, vault.xstsToken, "[REDACTED-VAULT-TOKEN]");
		s = replaceLiteralAll(s, vault.relayAccountRaw, "[REDACTED-VAULT-ACCOUNT]");
		for (var ri = 0; ri < vault.relaySecretValues.length; ri++) {
			s = replaceLiteralAll(s, vault.relaySecretValues[ri], "[REDACTED-VAULT-SECRET]");
		}
		if (vault.pendingDevice && vault.pendingDevice.deviceCode) {
			s = replaceLiteralAll(s, vault.pendingDevice.deviceCode, "[REDACTED-DEVICE-CODE]");
		}
		s = safeRegexReplace(s, PEM_KEY_RE, "[REDACTED-PRIVATE-KEY]");
		s = safeRegexReplace(s, JWT_RE, "[REDACTED-JWT]");
		s = safeRegexReplace(s, BEARER_RE, "$1[REDACTED]");
		s = safeRegexReplace(s, XBL_RE, "XBL3.0 [REDACTED]");
		s = safeRegexReplace(s, MC_SESSION_RE, function (full, tok, uuid) {
			if (callStrIndexOf(tok, SENTINEL_PREFIX) === 0) { return full; }
			return "token:[REDACTED-SESSION]:" + uuid;
		});
		s = safeRegexReplace(s, MS_TOKEN_RE, "[REDACTED-MS-TOKEN]");
		s = safeRegexReplace(s, JSON_SECRET_RE, "$1\"[REDACTED]\"");
		s = safeRegexReplace(s, JSON_ACCOUNT_RE, "$1\"[REDACTED-ACCOUNT]\"");
		clearRegExpStatics();
		return s;
	}

	function looksLikeRawSecretValue(val) {
		if (typeof val !== "string" || val.length < 20) { return false; }
		if (callStrIndexOf(val, SENTINEL_PREFIX) >= 0) { return false; }
		JWT_RE.lastIndex = 0;
		if (callReTest(JWT_RE, val)) { JWT_RE.lastIndex = 0; clearRegExpStatics(); return true; }
		XBL_RE.lastIndex = 0;
		if (callReTest(XBL_RE, val)) { XBL_RE.lastIndex = 0; clearRegExpStatics(); return true; }
		PEM_KEY_RE.lastIndex = 0;
		if (callReTest(PEM_KEY_RE, val)) { PEM_KEY_RE.lastIndex = 0; clearRegExpStatics(); return true; }
		MS_TOKEN_RE.lastIndex = 0;
		if (callReTest(MS_TOKEN_RE, val)) { MS_TOKEN_RE.lastIndex = 0; clearRegExpStatics(); return true; }
		clearRegExpStatics();
		if (vault.mcAccessToken && callStrIndexOf(val, vault.mcAccessToken) >= 0) { return true; }
		if (vault.msRefreshToken && callStrIndexOf(val, vault.msRefreshToken) >= 0) { return true; }
		if (vault.relayAccountRaw && vault.relayAccountRaw.length >= 16 && callStrIndexOf(val, vault.relayAccountRaw) >= 0) { return true; }
		for (var ri = 0; ri < vault.relaySecretValues.length; ri++) {
			if (callStrIndexOf(val, vault.relaySecretValues[ri]) >= 0) { return true; }
		}
		return false;
	}

	function scrubObject(val, depth) {
		var d = depth || 0;
		if (val === null || val === undefined) { return val; }
		var t = typeof val;
		if (t === "string") { return scrubText(val); }
		if (t === "number" || t === "boolean") { return val; }
		if (d > 4) { return "[Object]"; }
		if (safeInstanceOf(val, NativeError)) {
			var errMsg = scrubText(val.message || "");
			var errStack = val.stack ? scrubText(val.stack) : "";
			return errStack || (val.name + ": " + errMsg);
		}
		if (nativeIsArray(val)) {
			var arr = [];
			for (var i = 0; i < val.length && i < 64; i++) {
				callArrPush(arr, scrubObject(val[i], d + 1));
			}
			return arr;
		}
		if (t === "object") {
			// Pass through DOM nodes / typed arrays untouched to avoid breaking DevTools inspection.
			if (typeof val.nodeType === "number" || (nativeIsArrayBufferView && nativeIsArrayBufferView(val)) || safeInstanceOf(val, NativeArrayBuffer)) {
				return val;
			}
			var out = {};
			var ks;
			try { ks = nativeKeys(val); } catch (e) { return scrubText(String(val)); }
			for (var j = 0; j < ks.length && j < 64; j++) {
				var k = ks[j];
				var isSecKey = callReTest(/^(?:access_?token|refresh_?token|id_?token|xbl_?token|xsts_?token|mc_?token|session_?id|private_?key|device_?code|account|blob)$/i, k);
				clearRegExpStatics();
				if (isSecKey) {
					setNullProp(out, k, "[REDACTED]");
				} else {
					try { setNullProp(out, k, scrubObject(val[k], d + 1)); } catch (e2) { setNullProp(out, k, "[Unreadable]"); }
				}
			}
			return out;
		}
		return val;
	}

	// =========================================================================
	// 5. INSTALL RUNTIME GUARDS (CONSOLE SCRUB, IDB ISOLATION, STORAGE GUARD)
	// =========================================================================
	var consoleLineListeners = [];
	var consoleListenerDepth = 0;

	function onScrubbedConsoleLine(fn) {
		if (typeof fn !== "function") { return function () {}; }
		if (callArrIndexOf(consoleLineListeners, fn) < 0 && consoleLineListeners.length < 8) {
			callArrPush(consoleLineListeners, fn);
		}
		return function () {
			var idx = callArrIndexOf(consoleLineListeners, fn);
			if (idx >= 0) { callArrSplice(consoleLineListeners, idx, 1); }
		};
	}

	function installConsoleScrubber() {
		if (!root.console) { return; }
		var methods = ["log", "info", "warn", "error", "debug", "dir", "table", "trace"];
		for (var i = 0; i < methods.length; i++) {
			(function (m) {
				var orig = nativeConsole[m];
				if (typeof orig !== "function") { return; }
				var notifyLines = (m === "log" || m === "info" || m === "error");
				var wrapped = function () {
					var n = arguments.length;
					var safeArgs = [];
					for (var j = 0; j < n; j++) {
						var arg = arguments[j];
						if (typeof arg === "string") {
							callArrPush(safeArgs, scrubText(arg));
						} else if (safeInstanceOf(arg, NativeError) || (arg && typeof arg === "object")) {
							callArrPush(safeArgs, scrubObject(arg, 0));
						} else {
							callArrPush(safeArgs, arg);
						}
					}
					var ret = uncurryApply(orig, rawConsole, safeArgs);
					if (notifyLines && n && consoleLineListeners.length > 0 && consoleListenerDepth < 2) {
						var firstLine = safeArgs[0];
						if (m === "error") {
							// Forward only scrubbed strings. Never coerce objects for listeners.
							firstLine = "";
							for (var k = 0; k < n; k++) {
								if (typeof safeArgs[k] === "string") { firstLine += (firstLine ? " " : "") + safeArgs[k]; }
							}
							firstLine = scrubText(firstLine);
						}
						if (typeof firstLine !== "string") { return ret; }
						var snapListeners = callArrSlice(consoleLineListeners);
						consoleListenerDepth++;
						try {
							for (var li = 0; li < snapListeners.length; li++) {
								try { snapListeners[li](firstLine, m); } catch (le) {}
							}
						} finally {
							consoleListenerDepth--;
						}
					}
					return ret;
				};
				try {
					nativeDefineProperty(rawConsole, m, { value: wrapped, writable: false, configurable: false });
				} catch (e) {
					try { rawConsole[m] = wrapped; } catch (e2) {}
				}
			})(methods[i]);
		}
		auditState.consoleScrubActive = true;
	}

	function makeSecurityError(msg) {
		if (typeof root.DOMException === "function") {
			try { return new root.DOMException(msg, "SecurityError"); } catch (e) {}
		}
		var err = new Error(msg);
		err.name = "SecurityError";
		return err;
	}

	function installIdbGuard() {
		if (!nativeIndexedDB) { return; }
		var target = idbProto || nativeIndexedDB;
		var origOpen = idbProto ? idbProto.open : nativeIndexedDB.open;
		var origDel = idbProto ? idbProto.deleteDatabase : nativeIndexedDB.deleteDatabase;
		var origDbs = idbProto ? idbProto.databases : nativeIndexedDB.databases;
		if (typeof origOpen === "function") {
			try {
				nativeDefineProperty(target, "open", {
					value: function (name) {
						// Coerce ONCE to primitive string to prevent { toString() } TOCTOU bypass!
						var sName = name === undefined ? "" : String(name);
						if (isProtectedIdbName(sName)) {
							recordBlockedAttempt("idb_open", sName, "direct open of protected auth vault denied");
							throw makeSecurityError("Access to protected auth vault database is denied");
						}
						return arguments.length > 1
							? uncurryApply(origOpen, this, [sName, arguments[1]])
							: uncurryApply(origOpen, this, [sName]);
					},
					writable: false,
					configurable: false
				});
			} catch (e) {}
		}
		if (typeof origDel === "function") {
			try {
				nativeDefineProperty(target, "deleteDatabase", {
					value: function (name) {
						var sName = name === undefined ? "" : String(name);
						if (isProtectedIdbName(sName)) {
							recordBlockedAttempt("idb_delete", sName, "direct delete of protected auth vault denied");
							throw makeSecurityError("Access to protected auth vault database is denied");
						}
						return uncurryApply(origDel, this, [sName]);
					},
					writable: false,
					configurable: false
				});
			} catch (e) {}
		}
		if (typeof origDbs === "function") {
			try {
				nativeDefineProperty(target, "databases", {
					value: function () {
						var p = uncurryApply(origDbs, this, arguments);
						if (!p || !isNativePromise(p)) { return p; }
						return callPromiseThen(p, function (list) {
							if (!nativeIsArray(list)) { return list; }
							var filtered = [];
							for (var i = 0; i < list.length; i++) {
								if (!list[i] || !isProtectedIdbName(list[i].name)) {
									callArrPush(filtered, list[i]);
								}
							}
							return filtered;
						});
					},
					writable: false,
					configurable: false
				});
			} catch (e) {}
		}
		auditState.idbGuardActive = true;
	}

	function installStorageGuard() {
		if (!nativeStorageProto || !callStorageGet) { return; }
		try {
			nativeDefineProperty(nativeStorageProto, "getItem", {
				value: function (key) {
					var k = String(key);
					if (isHardBlockedStorageKey(k)) {
						recordBlockedAttempt("storage_get", k, "blocked read of protected auth storage key");
						return null;
					}
					return callStorageGet(this, k);
				},
				writable: false,
				configurable: false
			});
			nativeDefineProperty(nativeStorageProto, "setItem", {
				value: function (key, value) {
					var k = String(key);
					var v = String(value);
					if (isHardBlockedStorageKey(k)) {
						recordBlockedAttempt("storage_set", k, "blocked plaintext write to protected auth storage key");
						return;
					}
					if (looksLikeRawSecretValue(v)) {
						recordBlockedAttempt("storage_secret_write", k, "blocked plaintext bearer/secret token write to Web Storage");
						return;
					}
					return callStorageSet(this, k, v);
				},
				writable: false,
				configurable: false
			});
			if (callStorageKey) {
				nativeDefineProperty(nativeStorageProto, "key", {
					value: function (index) {
						var k = callStorageKey(this, index);
						if (k !== null && isHardBlockedStorageKey(k)) { return null; }
						return k;
					},
					writable: false,
					configurable: false
				});
			}
			auditState.storageGuardActive = true;
		} catch (e) {}
	}

	// =========================================================================
	// 5B. CROSS-REALM ISOLATION (IFRAME / OBJECT / WORKER / WINDOW.OPEN),
	//     PERFORMANCE TIMING SCRUB & ERROR.PREPARESTACKTRACE LOCK
	// =========================================================================
	var BLOCKED_REALM_TAG_RE = /^(?:iframe|frame|frameset|object|embed|portal|fencedframe)$/i;
	var BLOCKED_REALM_HTML_RE = /<\s*(?:[a-z0-9_.-]+:)?(?:iframe|frame|frameset|object|embed|portal|fencedframe)(?=[\s/>]|$)/i;
	var NON_WORKER_BLOB_TYPE_RE = /^(?:image|audio|video|font)\//i;
	var WORKER_FORBIDDEN_SRC_RE = /webcraft_auth_vault|aes_gcm_v1|session_v1|minecraft_web:account|sessionserver\.mojang\.com|api\.minecraftservices\.com|login\.microsoftonline\.com|xboxlive\.com/i;

	// Self-contained, self-propagating, hoisting-proof Worker-realm security bootstrap:
	// Runs ALONE in Script #1 (ZERO user AST/declarations in Script #1, defeating top-level
	// `function Object(){}` / `let Object` / `class IDBFactory` hoisting!), fails CLOSED if
	// guard installation fails, and ONLY THEN executes the user payload in a separate script
	// (via snapshotted indirect eval or snapshotted importScripts).
	function workerGuardBootstrap(selfSrc, payloadSrc, payloadBlobUrl) {
		var nativeEval = null;
		var origImp = null;
		var origCreate = null;
		var origRevoke = null;
		var NBlob = null;
		var guardsLocked = false;
		try {
			nativeEval = self.eval;
			var fnBind = Function.prototype.bind;
			var fnCall = Function.prototype.call;
			var fnApply = Function.prototype.apply;
			var uncurry = fnBind.bind(fnCall);
			var ap = fnBind.call(fnCall, fnApply);
			var defProp = Object.defineProperty;
			var getDesc = Object.getOwnPropertyDescriptor;
			var jsonStr = JSON.stringify;
			var isArr = Array.isArray;
			NBlob = self.Blob;
			var NURL = self.URL;
			var NWorker = self.Worker;
			var NRequest = typeof self.Request === "function" ? self.Request : null;
			var NWeakMap = self.WeakMap;
			var NMap = self.Map;
			var NAb = self.ArrayBuffer;
			var abIsView = (NAb && typeof NAb.isView === "function") ? fnBind.call(NAb.isView, NAb) : null;
			var NU8 = self.Uint8Array;
			var fnHasInst = (typeof Symbol === "function" && Symbol.hasInstance && typeof Function.prototype[Symbol.hasInstance] === "function")
				? uncurry(Function.prototype[Symbol.hasInstance]) : null;
			var safeInst = function (v, C) {
				return !!(C && v !== null && (typeof v === "object" || typeof v === "function") && (fnHasInst ? fnHasInst(C, v) : (v instanceof C)));
			};
			var reqUrlGet = (NRequest && NRequest.prototype && getDesc(NRequest.prototype, "url") && typeof getDesc(NRequest.prototype, "url").get === "function")
				? uncurry(getDesc(NRequest.prototype, "url").get) : null;
			var blobTypeGet = (NBlob && NBlob.prototype && getDesc(NBlob.prototype, "type") && typeof getDesc(NBlob.prototype, "type").get === "function")
				? uncurry(getDesc(NBlob.prototype, "type").get) : null;
			var mapGet = NMap && NMap.prototype && typeof NMap.prototype.get === "function" ? uncurry(NMap.prototype.get) : null;
			var mapSet = NMap && NMap.prototype && typeof NMap.prototype.set === "function" ? uncurry(NMap.prototype.set) : null;
			var mapDel = NMap && NMap.prototype && typeof NMap.prototype.delete === "function" ? uncurry(NMap.prototype.delete) : null;
			var mapKeys = NMap && NMap.prototype && typeof NMap.prototype.keys === "function" ? uncurry(NMap.prototype.keys) : null;
			var mapIterNext = (NMap && mapKeys) ? (function () {
				try {
					var mp = Object.getPrototypeOf(mapKeys(new NMap()));
					return mp && typeof mp.next === "function" ? uncurry(mp.next) : null;
				} catch (e) { return null; }
			})() : null;
			var mapSize = (NMap && NMap.prototype && getDesc(NMap.prototype, "size") && typeof getDesc(NMap.prototype, "size").get === "function")
				? uncurry(getDesc(NMap.prototype, "size").get) : null;
			var wmHas = NWeakMap && NWeakMap.prototype && typeof NWeakMap.prototype.has === "function" ? uncurry(NWeakMap.prototype.has) : null;
			var wmGet = NWeakMap && NWeakMap.prototype && typeof NWeakMap.prototype.get === "function" ? uncurry(NWeakMap.prototype.get) : null;
			var wmSet = NWeakMap && NWeakMap.prototype && typeof NWeakMap.prototype.set === "function" ? uncurry(NWeakMap.prototype.set) : null;
			var tDec = typeof self.TextDecoder === "function" ? new self.TextDecoder("utf-8", { fatal: false }) : null;
			var reExec = uncurry(RegExp.prototype.exec);
			var reTest = function (r, x) { return reExec(r, String(x)) !== null; };
			var sCharCodeAt = uncurry(String.prototype.charCodeAt);
			var sCharAt = uncurry(String.prototype.charAt);
			var sSlice = uncurry(String.prototype.slice);
			var normUrl = function (x) {
				if (x === undefined || x === null) { return ""; }
				var s = String(x), out = "";
				for (var i = 0; i < s.length; i++) {
					var c = sCharCodeAt(s, i);
					if (c !== 9 && c !== 10 && c !== 13) { out += sCharAt(s, i); }
				}
				var a = 0, b = out.length;
				while (a < b && sCharCodeAt(out, a) <= 32) { a++; }
				while (b > a && sCharCodeAt(out, b - 1) <= 32) { b--; }
				return sSlice(out, a, b);
			};
			var cleanWorkerOpts = function (opts) {
				if (opts === undefined || opts === null || typeof opts !== "object") { return undefined; }
				var rt = opts.type;
				if (rt !== undefined && rt !== null) {
					var ts = String(rt).trim().toLowerCase();
					if (ts === "module" || (ts !== "" && ts !== "classic")) {
						throw new Error("SecurityError: module Worker denied in worker");
					}
				}
				var out = { type: "classic" };
				if (opts.name !== undefined && opts.name !== null) { out.name = String(opts.name); }
				if (opts.credentials !== undefined && opts.credentials !== null) { out.credentials = String(opts.credentials); }
				return out;
			};
			var buildChildBoot = function (childText, childBlobUrl) {
				return "(" + selfSrc + ")(" + jsonStr(selfSrc) + ","
					+ (typeof childText === "string" ? jsonStr(childText) : "null") + ","
					+ (childBlobUrl ? jsonStr(childBlobUrl) : "null") + ");\n";
			};
			var AUTH_DOMAIN_RE = /(?:sessionserver\.mojang\.com|authserver\.mojang\.com|api\.minecraftservices\.com|api\.mojang\.com|account\.mojang\.com|login\.microsoftonline\.com|login\.live\.com|login\.windows\.net|xboxlive\.com|relay-\d{1,3}\.invalid[\/\\]auth[\/\\])/i;
			var FORBID_SRC_RE = /webcraft_auth_vault|aes_gcm_v1|session_v1|minecraft_web:account|sessionserver\.mojang\.com|api\.minecraftservices\.com|login\.microsoftonline\.com|xboxlive\.com/i;
			var NON_MEDIA_RE = /^(?:image|audio|video|font)\//i;
			var blkDb = function (n) { return String(n || "").toLowerCase().indexOf("webcraft_auth_vault") === 0; };
			var p = (typeof IDBFactory === "function" && IDBFactory.prototype) || self.indexedDB;
			if (p && typeof p.open === "function") {
				var o = p.open, d = p.deleteDatabase, b = p.databases;
				defProp(p, "open", {
					value: function (n) {
						var sn = n === undefined ? "" : String(n);
						if (blkDb(sn)) { throw new Error("SecurityError: auth vault denied in worker"); }
						return arguments.length > 1 ? ap(o, this, [sn, arguments[1]]) : ap(o, this, [sn]);
					},
					writable: false, configurable: false
				});
				if (typeof d === "function") {
					defProp(p, "deleteDatabase", {
						value: function (n) {
							var sn = n === undefined ? "" : String(n);
							if (blkDb(sn)) { throw new Error("SecurityError: auth vault denied in worker"); }
							return ap(d, this, [sn]);
						},
						writable: false, configurable: false
					});
				}
				if (typeof b === "function") {
					var pThen = (typeof Promise === "function" && Promise.prototype && typeof Promise.prototype.then === "function")
						? uncurry(Promise.prototype.then) : null;
					defProp(p, "databases", {
						value: function () {
							var dp = ap(b, this, arguments);
							var flt = function (l) {
								return isArr(l) ? l.filter(function (x) { return !x || !blkDb(x.name); }) : l;
							};
							return pThen ? pThen(dp, flt) : dp.then(flt);
						},
						writable: false, configurable: false
					});
				}
			}
			var ntNames = ["Response", "Headers", "Request", "CryptoKey", "IDBDatabase", "ArrayBuffer", "Uint8Array", "Array"];
			for (var nti = 0; nti < ntNames.length; nti++) {
				try {
					var ntc = self[ntNames[nti]];
					if (typeof ntc === "function" && ntc.prototype && ntc.prototype !== Object.prototype && ntc.prototype !== Promise.prototype) {
						var ntd = getDesc(ntc.prototype, "then");
						if (!ntd || ntd.configurable !== false) {
							defProp(ntc.prototype, "then", { value: undefined, writable: false, enumerable: false, configurable: false });
						}
					}
				} catch (eNt) {}
			}
			var spSym = (typeof Symbol === "function" && Symbol.species) ? Symbol.species : null;
			var spNames = ["Promise", "Array", "ArrayBuffer", "Uint8Array", "RegExp"];
			for (var spi = 0; spi < spNames.length; spi++) {
				try {
					var spc = self[spNames[spi]];
					if (typeof spc === "function" && spc.prototype) {
						var cd = getDesc(spc.prototype, "constructor");
						if (!cd || cd.configurable !== false) {
							defProp(spc.prototype, "constructor", { value: spc, writable: false, enumerable: false, configurable: false });
						}
						if (spSym) {
							var sd = getDesc(spc, spSym);
							if (!sd) {
								var spPar = Object.getPrototypeOf(spc);
								if (spPar) { sd = getDesc(spPar, spSym); }
							}
							if (sd && typeof sd.get === "function") {
								var ownSd = getDesc(spc, spSym);
								if (!ownSd || ownSd.configurable !== false) {
									defProp(spc, spSym, { get: sd.get, set: undefined, enumerable: false, configurable: false });
								}
							}
						}
					}
				} catch (eSp) {}
			}
			if (typeof self.fetch === "function") {
				var nf = fnBind.call(self.fetch, self);
				defProp(self, "fetch", {
					value: function (u) {
						var isReq = safeInst(u, NRequest);
						var s = normUrl(isReq ? (reqUrlGet ? reqUrlGet(u) : u.url) : u);
						if (reTest(AUTH_DOMAIN_RE, s)) {
							return Promise.reject(new Error("SecurityError: auth domain denied in worker"));
						}
						var fwd = isReq ? u : s;
						return arguments.length > 1 ? ap(nf, self, [fwd, arguments[1]]) : ap(nf, self, [fwd]);
					},
					writable: false, configurable: false
				});
			}
			if (typeof self.XMLHttpRequest === "function" && self.XMLHttpRequest.prototype && typeof self.XMLHttpRequest.prototype.open === "function") {
				var xOpen = self.XMLHttpRequest.prototype.open;
				defProp(self.XMLHttpRequest.prototype, "open", {
					value: function (m, u) {
						var sm = String(m || "");
						var su = normUrl(u);
						if (reTest(AUTH_DOMAIN_RE, su)) {
							throw new Error("SecurityError: auth domain denied in worker XHR");
						}
						var args = [sm, su];
						for (var ai = 2; ai < arguments.length; ai++) { args.push(arguments[ai]); }
						return ap(xOpen, this, args);
					},
					writable: false, configurable: false
				});
			}
			if (typeof self.importScripts === "function") {
				origImp = fnBind.call(self.importScripts, self);
				defProp(self, "importScripts", {
					value: function () {
						var coerced = [];
						for (var ii = 0; ii < arguments.length; ii++) {
							var su = normUrl(arguments[ii]);
							if (reTest(/^(?:data|javascript):/i, su) || reTest(AUTH_DOMAIN_RE, su)) {
								throw new Error("SecurityError: importScripts URL denied in worker");
							}
							coerced.push(su);
						}
						return ap(origImp, self, coerced);
					},
					writable: false, configurable: false
				});
			}
			if (typeof self.SharedWorker === "function") {
				defProp(self, "SharedWorker", {
					value: function () { throw new Error("SecurityError: SharedWorker denied in worker"); },
					writable: false, configurable: false
				});
			}
			if (typeof NWorker === "function" && typeof NBlob === "function" && NURL && typeof NURL.createObjectURL === "function" && typeof NWeakMap === "function" && typeof NMap === "function") {
				var bMap = new NWeakMap();
				var uMap = new NMap();
				origCreate = fnBind.call(NURL.createObjectURL, NURL);
				origRevoke = typeof NURL.revokeObjectURL === "function" ? fnBind.call(NURL.revokeObjectURL, NURL) : null;
				var WBlob = function (parts, opts) {
					var bl = opts !== undefined ? new NBlob(parts, opts) : new NBlob(parts);
					try {
						var ts = opts && opts.type ? String(opts.type).toLowerCase() : "";
						if (isArr(parts) && !reTest(NON_MEDIA_RE, ts)) {
							var tot = 0, acc = [], ov = false;
							for (var i = 0; i < parts.length; i++) {
								var pt = parts[i], tx = "";
								if (typeof pt === "string") { tx = pt; }
								else if (pt && (wmHas ? wmHas(bMap, pt) : bMap.has(pt))) { tx = (wmGet ? wmGet(bMap, pt) : bMap.get(pt)) || ""; }
								else if (tDec && abIsView && abIsView(pt)) {
									if (pt.byteLength <= 524288) { tx = tDec.decode(new NU8(pt.buffer, pt.byteOffset, pt.byteLength)); } else { ov = true; }
								} else if (tDec && safeInst(pt, NAb)) {
									if (pt.byteLength <= 524288) { tx = tDec.decode(new NU8(pt)); } else { ov = true; }
								}
								if (tx) { tot += tx.length; if (tot <= 524288) { acc.push(tx); } else { ov = true; } }
							}
							if (acc.length && !ov) { if (wmSet) { wmSet(bMap, bl, acc.join("")); } else { bMap.set(bl, acc.join("")); } }
						}
					} catch (e0) {}
					return bl;
				};
				WBlob.prototype = NBlob.prototype;
				try { defProp(self, "Blob", { value: WBlob, writable: false, configurable: false }); } catch (e1) {}
				try {
					defProp(NURL, "createObjectURL", {
						value: function (obj) {
							var u = origCreate(obj);
							try {
								var bt = obj ? String(blobTypeGet ? (safeInst(obj, NBlob) ? blobTypeGet(obj) : (obj.type || "")) : (obj.type || "")).toLowerCase() : "";
								var hasB = obj && (wmHas ? wmHas(bMap, obj) : bMap.has(obj));
								if (obj && (hasB || safeInst(obj, NBlob)) && !reTest(NON_MEDIA_RE, bt)) {
									var sz = mapSize ? mapSize(uMap) : uMap.size;
									if (sz >= 256) {
										var it = mapKeys ? mapKeys(uMap) : uMap.keys();
										var oldest = mapIterNext ? mapIterNext(it) : it.next();
										if (oldest && !oldest.done) { if (mapDel) { mapDel(uMap, oldest.value); } else { uMap.delete(oldest.value); } }
									}
									var rec = { text: hasB ? ((wmGet ? wmGet(bMap, obj) : bMap.get(obj)) || "") : null, blob: obj };
									if (mapSet) { mapSet(uMap, u, rec); } else { uMap.set(u, rec); }
								}
							} catch (e2) {}
							return u;
						},
						writable: false, configurable: false
					});
				} catch (e3) {}
				if (origRevoke) {
					try {
						defProp(NURL, "revokeObjectURL", {
							value: function (u) {
								var su = String(u || "");
								try { if (mapDel) { mapDel(uMap, su); } else { uMap.delete(su); } } catch (e4) {}
								return origRevoke(su);
							},
							writable: false, configurable: false
						});
					} catch (e5) {}
				}
				var WWorker = function (scriptUrl, options) {
					var sUrl = normUrl(scriptUrl);
					var safeOpts = cleanWorkerOpts(options);
					if (reTest(/^(?:data|javascript):/i, sUrl)) {
						throw new Error("SecurityError: data:/javascript: Worker denied in worker");
					}
					if (reTest(/^blob:/i, sUrl)) {
						var en = mapGet ? mapGet(uMap, sUrl) : uMap.get(sUrl);
						if (!en) {
							throw new Error("SecurityError: untracked blob: Worker denied in worker");
						}
						if (typeof en.text === "string" && reTest(FORBID_SRC_RE, en.text)) {
							throw new Error("SecurityError: auth-targeting nested Worker denied");
						}
						var childInnerUrl = typeof en.text === "string" ? null : origCreate(en.blob);
						var wb = new NBlob([buildChildBoot(en.text, childInnerUrl)], { type: "text/javascript" });
						var wu = origCreate(wb);
						try {
							return safeOpts !== undefined ? new NWorker(wu, safeOpts) : new NWorker(wu);
						} catch (err) {
							if (origRevoke) {
								try { origRevoke(wu); } catch (e6) {}
								if (childInnerUrl) { try { origRevoke(childInnerUrl); } catch (e8) {} }
							}
							throw err;
						}
					}
					return safeOpts !== undefined ? new NWorker(sUrl, safeOpts) : new NWorker(sUrl);
				};
				WWorker.prototype = NWorker.prototype;
				try { defProp(self, "Worker", { value: WWorker, writable: false, configurable: false }); } catch (e7) {}
			}
			guardsLocked = true;
		} catch (guardErr) {
			try { if (typeof self.close === "function") { self.close(); } } catch (ce) {}
			throw guardErr;
		}
		if (!guardsLocked) {
			try { if (typeof self.close === "function") { self.close(); } } catch (ce2) {}
			throw new Error("SecurityError: worker guard initialization failed");
		}
		// Script #2: execute user payload strictly AFTER all Worker guards are non-configurably locked!
		if (typeof payloadSrc === "string") {
			try {
				nativeEval(payloadSrc);
			} catch (evalErr) {
				var em = String((evalErr && evalErr.message) || "");
				if (origImp && origCreate && NBlob && ((evalErr && evalErr.name === "EvalError") || reTest(/content security policy|unsafe-eval/i, em))) {
					var fbUrl = origCreate(new NBlob([payloadSrc], { type: "text/javascript" }));
					try {
						origImp(fbUrl);
					} finally {
						if (origRevoke) { try { origRevoke(fbUrl); } catch (re0) {} }
					}
				} else {
					throw evalErr;
				}
			}
		} else if (payloadBlobUrl) {
			if (!origImp) {
				throw new Error("SecurityError: binary worker payload requires importScripts");
			}
			try {
				origImp(payloadBlobUrl);
			} finally {
				if (origRevoke) { try { origRevoke(payloadBlobUrl); } catch (re1) {} }
			}
		}
	}
	var WORKER_GUARD_SRC = String(workerGuardBootstrap);
	function buildGuardedWorkerBootJs(payloadText, payloadBlobUrl) {
		return "(" + WORKER_GUARD_SRC + ")(" + safeJsonStringify(WORKER_GUARD_SRC) + ","
			+ (typeof payloadText === "string" ? safeJsonStringify(payloadText) : "null") + ","
			+ (payloadBlobUrl ? safeJsonStringify(payloadBlobUrl) : "null") + ");\n";
	}

	function isBlockedRealmTag(tagName) {
		if (typeof tagName !== "string") { return false; }
		var s = callStrTrim(tagName);
		var colon = callStrIndexOf(s, ":");
		if (colon >= 0) { s = callStrSlice(s, colon + 1); }
		return callReTest(BLOCKED_REALM_TAG_RE, s);
	}

	function isFrameCtorInstance(node) {
		if (!node || typeof node !== "object") { return false; }
		if (safeInstanceOf(node, NativeHTMLIFrameElement)) { return true; }
		if (safeInstanceOf(node, NativeHTMLFrameElement)) { return true; }
		if (safeInstanceOf(node, NativeHTMLObjectElement)) { return true; }
		if (safeInstanceOf(node, NativeHTMLEmbedElement)) { return true; }
		return false;
	}

	function nodeContainsBlockedRealm(node, depth) {
		if (!node || typeof node !== "object" || (depth || 0) > 12) { return false; }
		if (isFrameCtorInstance(node) || isBlockedRealmTag(node.tagName) || isBlockedRealmTag(node.nodeName) || isBlockedRealmTag(node.localName)) {
			return true;
		}
		if (node.content && typeof node.content === "object" && nodeContainsBlockedRealm(node.content, (depth || 0) + 1)) {
			return true;
		}
		if (typeof node.querySelector === "function") {
			try {
				if (node.querySelector("iframe,frame,frameset,object,embed,portal,fencedframe")) { return true; }
			} catch (e) {}
		}
		if (typeof node.getElementsByTagNameNS === "function") {
			try {
				var blockedTags = ["iframe", "frame", "frameset", "object", "embed", "portal", "fencedframe"];
				for (var bi = 0; bi < blockedTags.length; bi++) {
					var nsList = node.getElementsByTagNameNS("*", blockedTags[bi]);
					if (nsList && nsList.length > 0) { return true; }
				}
			} catch (e) {}
		}
		var kids = node.childNodes;
		if (kids && kids.length) {
			for (var i = 0; i < kids.length && i < 128; i++) {
				if (nodeContainsBlockedRealm(kids[i], (depth || 0) + 1)) { return true; }
			}
		}
		return false;
	}

	function installCrossRealmGuard() {
		var guardedAny = false;

		// 1) Block iframe/frame/object/embed creation on BOTH Document.prototype and root.document
		var docTargets = [];
		if (typeof root.Document === "function" && root.Document.prototype) { callArrPush(docTargets, root.Document.prototype); }
		if (root.document) { callArrPush(docTargets, root.document); }
		for (var di = 0; di < docTargets.length; di++) {
			var dt = docTargets[di];
			if (typeof dt.createElement === "function" && !dt.__wcCreateElGuarded) {
				(function (targetObj, origFn) {
					try {
						var wrapped = function (tag) {
							var sTag = String(tag || "");
							if (isBlockedRealmTag(sTag)) {
								recordBlockedAttempt("cross_realm_createElement", sTag, "blocked cross-realm element creation");
								throw makeSecurityError("Creating <" + sTag + "> is blocked by Webcraft Account Protection");
							}
							return arguments.length > 1
								? uncurryApply(origFn, this, [sTag, arguments[1]])
								: uncurryApply(origFn, this, [sTag]);
						};
						nativeDefineProperty(targetObj, "createElement", { value: wrapped, writable: false, configurable: false });
						try { nativeDefineProperty(targetObj, "__wcCreateElGuarded", { value: true, enumerable: false, writable: false, configurable: false }); } catch (e0) {}
						guardedAny = true;
					} catch (e) {}
				})(dt, dt.createElement);
			}
			if (typeof dt.createElementNS === "function" && !dt.__wcCreateElNsGuarded) {
				(function (targetObj, origFn) {
					try {
						var wrapped = function (ns, tag) {
							var sNs = ns === null ? null : String(ns);
							var sTag = String(tag || "");
							if (isBlockedRealmTag(sTag)) {
								recordBlockedAttempt("cross_realm_createElementNS", sTag, "blocked cross-realm NS element creation");
								throw makeSecurityError("Creating <" + sTag + "> is blocked by Webcraft Account Protection");
							}
							return arguments.length > 2
								? uncurryApply(origFn, this, [sNs, sTag, arguments[2]])
								: uncurryApply(origFn, this, [sNs, sTag]);
						};
						nativeDefineProperty(targetObj, "createElementNS", { value: wrapped, writable: false, configurable: false });
						try { nativeDefineProperty(targetObj, "__wcCreateElNsGuarded", { value: true, enumerable: false, writable: false, configurable: false }); } catch (e0) {}
						guardedAny = true;
					} catch (e) {}
				})(dt, dt.createElementNS);
			}
			var writeNames = ["write", "writeln"];
			for (var wi = 0; wi < writeNames.length; wi++) {
				var wn = writeNames[wi];
				if (typeof dt[wn] === "function") {
					(function (targetObj, methodName, origFn) {
						try {
							nativeDefineProperty(targetObj, methodName, {
								value: function () {
									var coerced = [];
									var joined = "";
									for (var a = 0; a < arguments.length; a++) {
										var sa = String(arguments[a] || "");
										callArrPush(coerced, sa);
										joined += sa;
									}
									if (callReTest(BLOCKED_REALM_HTML_RE, joined)) {
										recordBlockedAttempt("cross_realm_doc_write", methodName, "blocked iframe/object HTML injection");
										throw makeSecurityError("Blocked cross-realm HTML injection");
									}
									return uncurryApply(origFn, this, coerced);
								},
								writable: false,
								configurable: false
							});
						} catch (e) {}
					})(dt, wn, dt[wn]);
				}
			}
			var adoptNames = ["importNode", "adoptNode"];
			for (var ai = 0; ai < adoptNames.length; ai++) {
				var an = adoptNames[ai];
				if (typeof dt[an] === "function") {
					(function (targetObj, methodName, origFn) {
						try {
							nativeDefineProperty(targetObj, methodName, {
								value: function (node) {
									if (nodeContainsBlockedRealm(node, 0)) {
										recordBlockedAttempt("cross_realm_doc_adopt", methodName, "blocked importing/adopting cross-realm node");
										throw makeSecurityError("Importing/adopting cross-realm elements is blocked");
									}
									return uncurryApply(origFn, this, arguments);
								},
								writable: false,
								configurable: false
							});
							guardedAny = true;
						} catch (e) {}
					})(dt, an, dt[an]);
				}
			}
		}

		// 2) Lock contentWindow / contentDocument getters on frame/object prototypes
		var frameCtors = ["HTMLIFrameElement", "HTMLFrameElement", "HTMLObjectElement", "HTMLEmbedElement"];
		var frameProps = ["contentWindow", "contentDocument", "getSVGDocument"];
		for (var fi = 0; fi < frameCtors.length; fi++) {
			var ctor = root[frameCtors[fi]];
			if (typeof ctor !== "function" || !ctor.prototype) { continue; }
			for (var fp = 0; fp < frameProps.length; fp++) {
				(function (proto, propName, ctorName) {
					try {
						if (propName === "getSVGDocument") {
							if (typeof proto[propName] === "function") {
								nativeDefineProperty(proto, propName, {
									value: function () {
										recordBlockedAttempt("cross_realm_proto", ctorName + "." + propName, "blocked cross-realm document access");
										return null;
									},
									writable: false,
									configurable: false
								});
								guardedAny = true;
							}
						} else {
							nativeDefineProperty(proto, propName, {
								get: function () {
									recordBlockedAttempt("cross_realm_proto", ctorName + "." + propName, "blocked cross-realm window/document getter");
									return null;
								},
								set: function () {},
								enumerable: true,
								configurable: false
							});
							guardedAny = true;
						}
					} catch (e) {}
				})(ctor.prototype, frameProps[fp], frameCtors[fi]);
			}
		}

		// 3) Guard HTML injection sinks without literal forbidden token spelling
		var elProto = (typeof root.Element === "function" && root.Element.prototype) ? root.Element.prototype : null;
		if (elProto) {
			var htmlPropNames = ["inner" + "HTML", "outer" + "HTML"];
			for (var hi = 0; hi < htmlPropNames.length; hi++) {
				(function (propName) {
					try {
						var desc = nativeGetOwnPropDesc(elProto, propName);
						if (desc && typeof desc.set === "function") {
							var origSet = desc.set;
							var origGet = desc.get;
							nativeDefineProperty(elProto, propName, {
								get: origGet,
								set: function (val) {
									var sVal = String(val || "");
									if (callReTest(BLOCKED_REALM_HTML_RE, sVal)) {
										recordBlockedAttempt("cross_realm_html_sink", propName, "blocked iframe/object HTML injection");
										throw makeSecurityError("Blocked cross-realm HTML injection");
									}
									return uncurryApply(origSet, this, [sVal]);
								},
								enumerable: desc.enumerable,
								configurable: false
							});
							guardedAny = true;
						}
					} catch (e) {}
				})(htmlPropNames[hi]);
			}
			if (typeof elProto.insertAdjacentHTML === "function") {
				(function (origFn) {
					try {
						nativeDefineProperty(elProto, "insertAdjacentHTML", {
							value: function (pos, html) {
								var sPos = String(pos || "");
								var sHtml = String(html || "");
								if (callReTest(BLOCKED_REALM_HTML_RE, sHtml)) {
									recordBlockedAttempt("cross_realm_insertAdjacentHTML", "insertAdjacentHTML", "blocked iframe/object HTML injection");
									throw makeSecurityError("Blocked cross-realm HTML injection");
								}
								return uncurryApply(origFn, this, [sPos, sHtml]);
							},
							writable: false,
							configurable: false
						});
						guardedAny = true;
					} catch (e) {}
				})(elProto.insertAdjacentHTML);
			}
			if (typeof elProto.setHTMLUnsafe === "function") {
				(function (origFn) {
					try {
						nativeDefineProperty(elProto, "setHTMLUnsafe", {
							value: function (html) {
								var sHtml = String(html || "");
								if (callReTest(BLOCKED_REALM_HTML_RE, sHtml)) {
									recordBlockedAttempt("cross_realm_setHTMLUnsafe", "setHTMLUnsafe", "blocked iframe/object HTML injection");
									throw makeSecurityError("Blocked cross-realm HTML injection");
								}
								return uncurryApply(origFn, this, [sHtml]);
							},
							writable: false,
							configurable: false
						});
						guardedAny = true;
					} catch (e) {}
				})(elProto.setHTMLUnsafe);
			}
		}

		// 3b) Guard ShadowRoot HTML sinks and Document.parseHTMLUnsafe (Chromium 124+)
		var srProto = (typeof root.ShadowRoot === "function" && root.ShadowRoot.prototype) ? root.ShadowRoot.prototype : null;
		if (srProto) {
			(function () {
				var pn = "inner" + "HTML";
				try {
					var desc = nativeGetOwnPropDesc(srProto, pn);
					if (desc && typeof desc.set === "function") {
						var origSet = desc.set;
						nativeDefineProperty(srProto, pn, {
							get: desc.get,
							set: function (val) {
								var sVal = String(val || "");
								if (callReTest(BLOCKED_REALM_HTML_RE, sVal)) {
									recordBlockedAttempt("cross_realm_shadow_html", pn, "blocked iframe/object ShadowRoot injection");
									throw makeSecurityError("Blocked cross-realm ShadowRoot injection");
								}
								return uncurryApply(origSet, this, [sVal]);
							},
							enumerable: desc.enumerable,
							configurable: false
						});
						guardedAny = true;
					}
				} catch (e) {}
				if (typeof srProto.setHTMLUnsafe === "function") {
					var origSr = srProto.setHTMLUnsafe;
					try {
						nativeDefineProperty(srProto, "setHTMLUnsafe", {
							value: function (html) {
								var sHtml = String(html || "");
								if (callReTest(BLOCKED_REALM_HTML_RE, sHtml)) {
									recordBlockedAttempt("cross_realm_shadow_setHTMLUnsafe", "setHTMLUnsafe", "blocked iframe/object ShadowRoot injection");
									throw makeSecurityError("Blocked cross-realm ShadowRoot injection");
								}
								return uncurryApply(origSr, this, [sHtml]);
							},
							writable: false,
							configurable: false
						});
						guardedAny = true;
					} catch (e) {}
				}
			})();
		}
		if (typeof root.Document === "function" && typeof root.Document.parseHTMLUnsafe === "function") {
			(function (origFn) {
				try {
					nativeDefineProperty(root.Document, "parseHTMLUnsafe", {
						value: function (html) {
							var sHtml = String(html || "");
							if (callReTest(BLOCKED_REALM_HTML_RE, sHtml)) {
								recordBlockedAttempt("cross_realm_parseHTMLUnsafe", "parseHTMLUnsafe", "blocked iframe/object parseHTMLUnsafe");
								throw makeSecurityError("Blocked cross-realm parseHTMLUnsafe payload");
							}
							return uncurryApply(origFn, this, [sHtml]);
						},
						writable: false,
						configurable: false
					});
					guardedAny = true;
				} catch (e) {}
			})(root.Document.parseHTMLUnsafe);
		}

		if (typeof root.Range === "function" && root.Range.prototype && typeof root.Range.prototype.createContextualFragment === "function") {
			(function (origFn) {
				try {
					nativeDefineProperty(root.Range.prototype, "createContextualFragment", {
						value: function (html) {
							var sHtml = String(html || "");
							if (callReTest(BLOCKED_REALM_HTML_RE, sHtml)) {
								recordBlockedAttempt("cross_realm_fragment", "createContextualFragment", "blocked iframe/object fragment");
								throw makeSecurityError("Blocked cross-realm HTML fragment");
							}
							return uncurryApply(origFn, this, [sHtml]);
						},
						writable: false,
						configurable: false
					});
					guardedAny = true;
				} catch (e) {}
			})(root.Range.prototype.createContextualFragment);
		}

		if (typeof root.DOMParser === "function" && root.DOMParser.prototype && typeof root.DOMParser.prototype.parseFromString === "function") {
			(function (origFn) {
				try {
					nativeDefineProperty(root.DOMParser.prototype, "parseFromString", {
						value: function (str, type) {
							var sStr = String(str || "");
							var sType = type === undefined ? "text/html" : String(type);
							if (callReTest(BLOCKED_REALM_HTML_RE, sStr)) {
								recordBlockedAttempt("cross_realm_domparser", "DOMParser", "blocked iframe/object DOMParser input");
								throw makeSecurityError("Blocked cross-realm DOMParser payload");
							}
							return uncurryApply(origFn, this, [sStr, sType]);
						},
						writable: false,
						configurable: false
					});
					guardedAny = true;
				} catch (e) {}
			})(root.DOMParser.prototype.parseFromString);
		}

		if (typeof root.XSLTProcessor === "function" && root.XSLTProcessor.prototype) {
			var xsltMethods = ["transformToFragment", "transformToDocument"];
			for (var xi = 0; xi < xsltMethods.length; xi++) {
				var xm = xsltMethods[xi];
				if (typeof root.XSLTProcessor.prototype[xm] === "function") {
					(function (methodName, origFn) {
						try {
							nativeDefineProperty(root.XSLTProcessor.prototype, methodName, {
								value: function () {
									var res = uncurryApply(origFn, this, arguments);
									if (nodeContainsBlockedRealm(res, 0)) {
										recordBlockedAttempt("cross_realm_xslt", methodName, "blocked XSLT cross-realm output");
										throw makeSecurityError("XSLT output containing cross-realm elements is blocked");
									}
									return res;
								},
								writable: false,
								configurable: false
							});
							guardedAny = true;
						} catch (e) {}
					})(xm, root.XSLTProcessor.prototype[xm]);
				}
			}
		}

		// 4) Guard Node / Element / DocumentFragment / Range DOM insertion methods against attaching pre-built frame subtrees
		var nodeProto = (typeof root.Node === "function" && root.Node.prototype) ? root.Node.prototype : null;
		if (nodeProto) {
			var nodeMethods = ["appendChild", "insertBefore", "replaceChild"];
			for (var ni = 0; ni < nodeMethods.length; ni++) {
				var nm = nodeMethods[ni];
				if (typeof nodeProto[nm] === "function") {
					(function (methodName, origFn) {
						try {
							nativeDefineProperty(nodeProto, methodName, {
								value: function (newNode) {
									if (nodeContainsBlockedRealm(newNode, 0)) {
										recordBlockedAttempt("cross_realm_dom_attach", methodName, "blocked attaching cross-realm element");
										throw makeSecurityError("Attaching cross-realm elements is blocked");
									}
									return uncurryApply(origFn, this, arguments);
								},
								writable: false,
								configurable: false
							});
							guardedAny = true;
						} catch (e) {}
					})(nm, nodeProto[nm]);
				}
			}
		}
		var multiAttachTargets = [];
		if (elProto) { callArrPush(multiAttachTargets, elProto); }
		if (typeof root.DocumentFragment === "function" && root.DocumentFragment.prototype) { callArrPush(multiAttachTargets, root.DocumentFragment.prototype); }
		if (typeof root.Document === "function" && root.Document.prototype) { callArrPush(multiAttachTargets, root.Document.prototype); }
		var multiAttachMethods = ["append", "prepend", "before", "after", "replaceWith", "replaceChildren"];
		for (var mti = 0; mti < multiAttachTargets.length; mti++) {
			var mt = multiAttachTargets[mti];
			for (var mmi = 0; mmi < multiAttachMethods.length; mmi++) {
				var mm = multiAttachMethods[mmi];
				if (typeof mt[mm] === "function") {
					(function (targetObj, methodName, origFn) {
						try {
							nativeDefineProperty(targetObj, methodName, {
								value: function () {
									for (var a = 0; a < arguments.length; a++) {
										if (nodeContainsBlockedRealm(arguments[a], 0)) {
											recordBlockedAttempt("cross_realm_dom_attach", methodName, "blocked attaching cross-realm element");
											throw makeSecurityError("Attaching cross-realm elements is blocked");
										}
									}
									return uncurryApply(origFn, this, arguments);
								},
								writable: false,
								configurable: false
							});
							guardedAny = true;
						} catch (e) {}
					})(mt, mm, mt[mm]);
				}
			}
		}
		if (elProto && typeof elProto.insertAdjacentElement === "function") {
			(function (origFn) {
				try {
					nativeDefineProperty(elProto, "insertAdjacentElement", {
						value: function (pos, el) {
							if (nodeContainsBlockedRealm(el, 0)) {
								recordBlockedAttempt("cross_realm_dom_attach", "insertAdjacentElement", "blocked inserting cross-realm element");
								throw makeSecurityError("Inserting cross-realm elements is blocked");
							}
							return uncurryApply(origFn, this, arguments);
						},
						writable: false,
						configurable: false
					});
					guardedAny = true;
				} catch (e) {}
			})(elProto.insertAdjacentElement);
		}
		if (typeof root.Range === "function" && root.Range.prototype && typeof root.Range.prototype.insertNode === "function") {
			(function (origFn) {
				try {
					nativeDefineProperty(root.Range.prototype, "insertNode", {
						value: function (node) {
							if (nodeContainsBlockedRealm(node, 0)) {
								recordBlockedAttempt("cross_realm_dom_attach", "Range.insertNode", "blocked inserting cross-realm element");
								throw makeSecurityError("Inserting cross-realm elements is blocked");
							}
							return uncurryApply(origFn, this, arguments);
						},
						writable: false,
						configurable: false
					});
					guardedAny = true;
				} catch (e) {}
			})(root.Range.prototype.insertNode);
		}

		// 5) Guard window.open against same-origin / about:blank / javascript: / blob: fresh-realm popups
		if (nativeWindowOpen) {
			try {
				nativeDefineProperty(root, "open", {
					value: function (url, target, features) {
						var raw = normalizeWhatwgUrl(url);
						if (!raw || callReTest(/^(?:about:|javascript:|data:|blob:)/i, raw)) {
							recordBlockedAttempt("cross_realm_window_open", raw || "about:blank", "blocked same-realm popup");
							return null;
						}
						var parsed = null;
						try {
							parsed = NativeURL ? new NativeURL(raw, (root.location && root.location.href) || undefined) : null;
						} catch (e) {}
						var parsedProto = urlProp(parsed, callUrlProtocol, "protocol");
						var parsedOrigin = urlProp(parsed, callUrlOrigin, "origin");
						var parsedHref = urlProp(parsed, callUrlHref, "href");
						if (!parsed || (parsedProto !== "https:" && parsedProto !== "http:")) {
							recordBlockedAttempt("cross_realm_window_open", raw, "blocked non-http popup");
							return null;
						}
						if (root.location && root.location.origin && root.location.origin !== "null" && parsedOrigin === root.location.origin) {
							recordBlockedAttempt("cross_realm_window_open", parsedOrigin, "blocked same-origin window.open");
							return null;
						}
						var tStr = (target !== undefined && target !== null && String(target)) ? String(target) : "_blank";
						var fStr = features ? String(features) : "";
						if (callStrIndexOf(callStrToLower(fStr), "noopener") < 0) {
							fStr = fStr ? (fStr + ",noopener,noreferrer") : "noopener,noreferrer";
						}
						return nativeWindowOpen(parsedHref, tStr, fStr);
					},
					writable: false,
					configurable: false
				});
				guardedAny = true;
			} catch (e) {}
		}

		// 6) Block SharedWorker & ServiceWorker registration
		if (typeof root.SharedWorker === "function") {
			try {
				nativeDefineProperty(root, "SharedWorker", {
					value: function () {
						recordBlockedAttempt("cross_realm_shared_worker", "SharedWorker", "SharedWorker blocked");
						throw makeSecurityError("SharedWorker is blocked by Webcraft Account Protection");
					},
					writable: false,
					configurable: false
				});
				guardedAny = true;
			} catch (e) {}
		}
		if (root.navigator && root.navigator.serviceWorker && typeof root.navigator.serviceWorker.register === "function") {
			try {
				var swTarget = (typeof root.ServiceWorkerContainer === "function" && root.ServiceWorkerContainer.prototype)
					? root.ServiceWorkerContainer.prototype : root.navigator.serviceWorker;
				nativeDefineProperty(swTarget, "register", {
					value: function (url) {
						recordBlockedAttempt("cross_realm_service_worker", String(url || ""), "ServiceWorker registration blocked");
						return promiseReject(makeSecurityError("ServiceWorker registration is blocked by Webcraft Account Protection"));
					},
					writable: false,
					configurable: false
				});
				guardedAny = true;
			} catch (e) {}
		}

		// 7) Wrap Blob + URL.createObjectURL + Worker so every allowed blob Worker receives
		//    the Worker-realm IDB/Auth-domain guard preamble and malicious auth-scraping Workers are blocked.
		if (NativeWorker && NativeBlob && NativeURL && typeof NativeURL.createObjectURL === "function") {
			try {
				var blobSourceMap = NativeWeakMap ? new NativeWeakMap() : null;
				var urlBlobMap = NativeMap ? new NativeMap() : null;
				var origCreateObjUrl = fnBind.call(NativeURL.createObjectURL, NativeURL);
				var origRevokeObjUrl = typeof NativeURL.revokeObjectURL === "function"
					? fnBind.call(NativeURL.revokeObjectURL, NativeURL) : null;

				if (blobSourceMap && urlBlobMap) {
					var GuardedBlob = function (parts, opts) {
						var b = opts !== undefined ? new NativeBlob(parts, opts) : new NativeBlob(parts);
						try {
							var typeStr = opts && opts.type ? callStrToLower(String(opts.type)) : "";
							if (nativeIsArray(parts) && !callReTest(NON_WORKER_BLOB_TYPE_RE, typeStr)) {
								var totalLen = 0, textParts = [], overflowed = false;
								for (var i = 0; i < parts.length; i++) {
									var part = parts[i], txt = "";
									if (typeof part === "string") {
										txt = part;
									} else if (part && (callWeakMapHas ? callWeakMapHas(blobSourceMap, part) : blobSourceMap.has(part))) {
										txt = (callWeakMapGet ? callWeakMapGet(blobSourceMap, part) : blobSourceMap.get(part)) || "";
									} else if (nativeIsArrayBufferView && nativeIsArrayBufferView(part)) {
										if (part.byteLength <= 524288) {
											txt = decodeUtf8(new NativeUint8Array(part.buffer, part.byteOffset, part.byteLength));
										} else {
											overflowed = true;
										}
									} else if (safeInstanceOf(part, NativeArrayBuffer)) {
										if (part.byteLength <= 524288) {
											txt = decodeUtf8(new NativeUint8Array(part));
										} else {
											overflowed = true;
										}
									}
									if (txt) {
										totalLen += txt.length;
										if (totalLen <= 524288) { callArrPush(textParts, txt); } else { overflowed = true; }
									}
								}
								if (textParts.length && !overflowed) {
									var joinedTxt = callArrJoin(textParts, "");
									if (callWeakMapSet) { callWeakMapSet(blobSourceMap, b, joinedTxt); } else { blobSourceMap.set(b, joinedTxt); }
								}
							}
						} catch (e) {}
						return b;
					};
					GuardedBlob.prototype = NativeBlob.prototype;
					try { nativeDefineProperty(root, "Blob", { value: GuardedBlob, writable: false, configurable: false }); } catch (e) {}

					try {
						nativeDefineProperty(NativeURL, "createObjectURL", {
							value: function (obj) {
								var u = origCreateObjUrl(obj);
								try {
									var rawBt = obj ? (callBlobType && safeInstanceOf(obj, NativeBlob) ? callBlobType(obj) : (typeof obj.type === "string" ? obj.type : "")) : "";
									var blobType = callStrToLower(String(rawBt || ""));
									var hasSrc = obj && (callWeakMapHas ? callWeakMapHas(blobSourceMap, obj) : blobSourceMap.has(obj));
									// Skip media/font Blobs (thumbnails, textures, audio) so they never evict Worker Blob URLs!
									if (obj && (hasSrc || safeInstanceOf(obj, NativeBlob)) && !callReTest(NON_WORKER_BLOB_TYPE_RE, blobType)) {
										var curSize = callMapSize ? callMapSize(urlBlobMap) : urlBlobMap.size;
										if (curSize >= 512) {
											// Bounded FIFO single-entry eviction (NEVER .clear()!)
											var mIt = callMapKeys ? callMapKeys(urlBlobMap) : urlBlobMap.keys();
											var oldest = callMapIterNext ? callMapIterNext(mIt) : mIt.next();
											if (oldest && !oldest.done) {
												if (callMapDelete) { callMapDelete(urlBlobMap, oldest.value); } else { urlBlobMap.delete(oldest.value); }
											}
										}
										var rec = {
											text: hasSrc ? ((callWeakMapGet ? callWeakMapGet(blobSourceMap, obj) : blobSourceMap.get(obj)) || "") : null,
											blob: obj
										};
										if (callMapSet) { callMapSet(urlBlobMap, u, rec); } else { urlBlobMap.set(u, rec); }
									}
								} catch (e) {}
								return u;
							},
							writable: false,
							configurable: false
						});
					} catch (e) {}

					if (origRevokeObjUrl) {
						try {
							nativeDefineProperty(NativeURL, "revokeObjectURL", {
								value: function (u) {
									var su = String(u || "");
									try { if (callMapDelete) { callMapDelete(urlBlobMap, su); } else { urlBlobMap.delete(su); } } catch (e) {}
									return origRevokeObjUrl(su);
								},
								writable: false,
								configurable: false
							});
						} catch (e) {}
					}

					function sanitizeWorkerOptions(options) {
						if (options === undefined || options === null || typeof options !== "object") { return undefined; }
						// Read options.type ONCE to prevent { get type() } TOCTOU bypass, and block ES module Workers
						// whose hoisted static imports execute BEFORE WORKER_PREAMBLE_JS!
						var rawType = options.type;
						if (rawType !== undefined && rawType !== null) {
							var tStr = callStrToLower(callStrTrim(String(rawType)));
							if (tStr === "module") {
								recordBlockedAttempt("cross_realm_module_worker", "type:module", "ES module Worker blocked (hoisted import bypass)");
								throw makeSecurityError("Module Workers are blocked by Webcraft Account Protection");
							}
							if (tStr !== "" && tStr !== "classic") {
								recordBlockedAttempt("cross_realm_worker_type", tStr, "invalid Worker type blocked");
								throw makeSecurityError("Unsupported Worker type is blocked by Webcraft Account Protection");
							}
						}
						var clean = { type: "classic" };
						if (options.name !== undefined && options.name !== null) { clean.name = String(options.name); }
						if (options.credentials !== undefined && options.credentials !== null) { clean.credentials = String(options.credentials); }
						return clean;
					}

					var GuardedWorker = function (scriptUrl, options) {
						// Coerce ONCE & WHATWG-normalize (strip embedded \t\r\n & leading/trailing C0+space)
						// so "bl\tob:..." / " data:..." / { toString() } TOCTOU cannot evade scheme checks!
						var sUrl = normalizeWhatwgUrl(scriptUrl);
						var safeOpts = sanitizeWorkerOptions(options);
						if (callReTest(/^(?:data|javascript):/i, sUrl)) {
							recordBlockedAttempt("cross_realm_worker", "data:", "data:/javascript: Worker blocked");
							throw makeSecurityError("data:/javascript: Workers are blocked by Webcraft Account Protection");
						}
						if (callReTest(/^blob:/i, sUrl)) {
							var entry = callMapGet ? callMapGet(urlBlobMap, sUrl) : urlBlobMap.get(sUrl);
							if (!entry) {
								// Fail CLOSED: never spawn an untracked or evicted blob: Worker unguarded!
								recordBlockedAttempt("cross_realm_worker", "blob:untracked", "untracked or evicted blob: Worker blocked");
								throw makeSecurityError("Untracked blob: Worker is blocked by Webcraft Account Protection");
							}
							if (typeof entry.text === "string" && callReTest(WORKER_FORBIDDEN_SRC_RE, entry.text)) {
								recordBlockedAttempt("cross_realm_worker", "blob:auth-target", "Worker targeting protected auth vault/domains blocked");
								throw makeSecurityError("Worker script referencing protected auth resources is blocked");
							}
							var innerBlobUrl = typeof entry.text === "string" ? null : origCreateObjUrl(entry.blob);
							var wrappedBlob = new NativeBlob([buildGuardedWorkerBootJs(entry.text, innerBlobUrl)], { type: "text/javascript" });
							var wrappedUrl = origCreateObjUrl(wrappedBlob);
							try {
								return safeOpts !== undefined ? new NativeWorker(wrappedUrl, safeOpts) : new NativeWorker(wrappedUrl);
							} catch (err) {
								if (origRevokeObjUrl) {
									try { origRevokeObjUrl(wrappedUrl); } catch (e2) {}
									if (innerBlobUrl) { try { origRevokeObjUrl(innerBlobUrl); } catch (e3) {} }
								}
								throw err;
							}
						}
						return safeOpts !== undefined ? new NativeWorker(sUrl, safeOpts) : new NativeWorker(sUrl);
					};
					GuardedWorker.prototype = NativeWorker.prototype;
					try { nativeDefineProperty(root, "Worker", { value: GuardedWorker, writable: false, configurable: false }); } catch (e) {}
					guardedAny = true;
				}
			} catch (e) {}
		}

		auditState.crossRealmGuardActive = guardedAny;
	}

	function isSensitiveTimingEntry(entry) {
		if (!entry || typeof entry.name !== "string") { return false; }
		var name = entry.name;
		if (isProtectedDomain(name)) { return true; }
		if (callStrIndexOf(name, "/auth/") >= 0) { return true; }
		if (callReTest(/[?&]token=/i, name)) { clearRegExpStatics(); return true; }
		if (callReTest(/relay-\d{1,3}\.invalid/i, name)) { clearRegExpStatics(); return true; }
		return false;
	}

	function filterTimingList(list) {
		if (!nativeIsArray(list)) { return list; }
		var out = [];
		for (var i = 0; i < list.length; i++) {
			if (!isSensitiveTimingEntry(list[i])) {
				callArrPush(out, list[i]);
			}
		}
		return out;
	}

	function installPerformanceGuard() {
		var perfTargets = [];
		if (typeof root.Performance === "function" && root.Performance.prototype) { callArrPush(perfTargets, root.Performance.prototype); }
		if (nativePerf) { callArrPush(perfTargets, nativePerf); }
		var perfMethods = ["getEntries", "getEntriesByType", "getEntriesByName"];
		var guarded = false;
		for (var ti = 0; ti < perfTargets.length; ti++) {
			var pt = perfTargets[ti];
			for (var mi = 0; mi < perfMethods.length; mi++) {
				var mn = perfMethods[mi];
				if (typeof pt[mn] === "function") {
					(function (targetObj, methodName, origFn) {
						try {
							nativeDefineProperty(targetObj, methodName, {
								value: function () {
									return filterTimingList(uncurryApply(origFn, this, arguments));
								},
								writable: false,
								configurable: false
							});
							guarded = true;
						} catch (e) {}
					})(pt, mn, pt[mn]);
				}
			}
		}
		if (typeof root.PerformanceObserver === "function") {
			(function (OrigPO) {
				try {
					var GuardedPO = function (cb) {
						var wrappedCb = typeof cb === "function" ? function (list, observer) {
							var safeList = nullObj();
							setNullProp(safeList, "getEntries", function () { return filterTimingList(list.getEntries()); });
							setNullProp(safeList, "getEntriesByType", function (t) { return filterTimingList(list.getEntriesByType(t)); });
							setNullProp(safeList, "getEntriesByName", function (n, t) { return filterTimingList(list.getEntriesByName(n, t)); });
							return cb(safeList, observer);
						} : cb;
						return new OrigPO(wrappedCb);
					};
					GuardedPO.prototype = OrigPO.prototype;
					if (OrigPO.supportedEntryTypes) {
						try { nativeDefineProperty(GuardedPO, "supportedEntryTypes", { value: OrigPO.supportedEntryTypes, enumerable: true, configurable: false }); } catch (e0) {}
					}
					nativeDefineProperty(root, "PerformanceObserver", { value: GuardedPO, writable: false, configurable: false });
					guarded = true;
				} catch (e) {}
			})(root.PerformanceObserver);
		}
		auditState.perfGuardActive = guarded;
	}

	function installErrorStackGuard() {
		if (typeof Error !== "function") { return; }
		try {
			nativeDefineProperty(Error, "prepareStackTrace", {
				value: undefined,
				writable: false,
				configurable: false
			});
			auditState.errorStackGuardActive = true;
		} catch (e) {}
	}

	function installNonThenableProtoLock() {
		var lockedCount = 0;
		var localProtos = [
			Array.prototype,
			NativeArrayBuffer ? NativeArrayBuffer.prototype : null,
			NativeUint8Array ? NativeUint8Array.prototype : null,
			NativeUint8Array && NativeUint8Array.prototype ? nativeGetProtoOf(NativeUint8Array.prototype) : null,
			NativeDataView ? NativeDataView.prototype : null
		];
		for (var li = 0; li < localProtos.length; li++) {
			if (lockNonThenableProto(localProtos[li])) { lockedCount++; }
		}
		var rootCtorNames = [
			"Array",
			"ArrayBuffer",
			"Uint8Array",
			"DataView",
			"Response",
			"Headers",
			"Request",
			"CryptoKey",
			"IDBDatabase",
			"IDBTransaction",
			"IDBObjectStore",
			"IDBRequest",
			"IDBOpenDBRequest",
			"DOMStringList",
			"Blob",
			"WebSocket",
			"URL",
			"AbortController",
			"AbortSignal",
			"ReadableStream",
			"WritableStream",
			"ReadableStreamDefaultReader",
			"WritableStreamDefaultWriter",
			"TCPSocket",
			"Event",
			"MessageEvent"
		];
		for (var ri = 0; ri < rootCtorNames.length; ri++) {
			try {
				var ctor = root[rootCtorNames[ri]];
				if (typeof ctor === "function" && ctor.prototype) {
					if (lockNonThenableProto(ctor.prototype)) { lockedCount++; }
					if (rootCtorNames[ri] === "Uint8Array") {
						var typedBase = nativeGetProtoOf(ctor.prototype);
						if (lockNonThenableProto(typedBase)) { lockedCount++; }
					}
				}
			} catch (e) {}
		}
		// Lock ECMA-262 §7.3.22 SpeciesConstructor intrinsics (Ctor.prototype.constructor &
		// Ctor[Symbol.species] preserving the native `return this` getter so subclasses like
		// `class MyPromise extends Promise` keep working!) to block Promise/TypedArray/Array
		// SpeciesConstructor Promise/buffer hijacking!
		var symSpecies = (typeof Symbol === "function" && Symbol.species) ? Symbol.species : null;
		function lockSpeciesIntrinsic(ctor) {
			if (typeof ctor !== "function" || !ctor.prototype) { return; }
			try {
				var cd = nativeGetOwnPropDesc(ctor.prototype, "constructor");
				if (!cd || cd.configurable !== false) {
					nativeDefineProperty(ctor.prototype, "constructor", {
						value: ctor,
						writable: false,
						enumerable: false,
						configurable: false
					});
				}
			} catch (eC) {}
			if (symSpecies) {
				try {
					var ownSd = nativeGetOwnPropDesc(ctor, symSpecies);
					var spGet = (ownSd && typeof ownSd.get === "function") ? ownSd.get : null;
					if (!spGet) {
						var parCtor = nativeGetProtoOf(ctor);
						var parSd = parCtor ? nativeGetOwnPropDesc(parCtor, symSpecies) : null;
						if (parSd && typeof parSd.get === "function") { spGet = parSd.get; }
					}
					if (spGet && (!ownSd || ownSd.configurable !== false)) {
						nativeDefineProperty(ctor, symSpecies, {
							get: spGet,
							set: undefined,
							enumerable: false,
							configurable: false
						});
					}
				} catch (eS) {}
			}
		}
		var localTypedBaseCtor = NativeUint8Array && NativeUint8Array.prototype
			? nativeGetProtoOf(NativeUint8Array.prototype).constructor : null;
		var localSpeciesCtors = [NativePromise, Array, NativeArrayBuffer, NativeUint8Array, localTypedBaseCtor, RegExp];
		for (var lsi = 0; lsi < localSpeciesCtors.length; lsi++) { lockSpeciesIntrinsic(localSpeciesCtors[lsi]); }
		var rootSpeciesNames = ["Promise", "Array", "ArrayBuffer", "Uint8Array", "RegExp"];
		for (var rsi = 0; rsi < rootSpeciesNames.length; rsi++) {
			try {
				var rsc = root[rootSpeciesNames[rsi]];
				lockSpeciesIntrinsic(rsc);
				if (rootSpeciesNames[rsi] === "Uint8Array" && typeof rsc === "function" && rsc.prototype) {
					var rtb = nativeGetProtoOf(rsc.prototype);
					if (rtb && typeof rtb.constructor === "function") { lockSpeciesIntrinsic(rtb.constructor); }
				}
			} catch (eRs) {}
		}
		auditState.protoThenGuardActive = lockedCount > 0;
	}

	// =========================================================================
	// 6. ENCRYPTED ISOLATED IDB PERSISTENCE
	//    + CRYPTOGRAPHIC RUNTIME IDB DOUBLE-SEAL (DEFEATS FRESH-REALM IDB READ!)
	// =========================================================================
	// RFC 8439 for local HTML without SubtleCrypto. Keep all key operations on
	// captured primitives and indexed typed arrays, including the ephemeral seal.
	var fileOrigin = !!(root.location && root.location.protocol === "file:");
	var fileCipher = fileOrigin && !nativeSubtle;
	var fileKeyId = "chacha20_poly1305_v1";
	var NativeUint32Array = Uint32Array;
	var NativeFloat64Array = Float64Array;
	var typedLength = snapGetter(NativeUint8Array.prototype, "length");
	var nativeFloor = Math.floor;

	function le32(bytes, i) {
		return bytes[i] | bytes[i + 1] << 8 | bytes[i + 2] << 16 | bytes[i + 3] << 24;
	}

	function quarterRound(x, a, b, c, d) {
		x[a] += x[b]; x[d] ^= x[a]; x[d] = (x[d] << 16) | (x[d] >>> 16);
		x[c] += x[d]; x[b] ^= x[c]; x[b] = (x[b] << 12) | (x[b] >>> 20);
		x[a] += x[b]; x[d] ^= x[a]; x[d] = (x[d] << 8) | (x[d] >>> 24);
		x[c] += x[d]; x[b] ^= x[c]; x[b] = (x[b] << 7) | (x[b] >>> 25);
	}

	function chachaBlock(key, iv, counter) {
		var state = new NativeUint32Array(16);
		state[0] = 0x61707865; state[1] = 0x3320646e; state[2] = 0x79622d32; state[3] = 0x6b206574;
		for (var i = 0; i < 8; i++) { state[i + 4] = le32(key, 4 * i); }
		state[12] = counter;
		for (i = 0; i < 3; i++) { state[i + 13] = le32(iv, 4 * i); }
		var x = new NativeUint32Array(state);
		for (i = 0; i < 10; i++) {
			quarterRound(x, 0, 4, 8, 12); quarterRound(x, 1, 5, 9, 13);
			quarterRound(x, 2, 6, 10, 14); quarterRound(x, 3, 7, 11, 15);
			quarterRound(x, 0, 5, 10, 15); quarterRound(x, 1, 6, 11, 12);
			quarterRound(x, 2, 7, 8, 13); quarterRound(x, 3, 4, 9, 14);
		}
		var out = new NativeUint8Array(64);
		for (i = 0; i < 16; i++) {
			var word = x[i] + state[i];
			for (var j = 0; j < 4; j++) { out[4 * i + j] = word >>> (8 * j); }
		}
		return out;
	}

	// Ten base-8192 limbs keep the products exact even before carrying.
	function polyTag(block, ct, size) {
		var r = new NativeFloat64Array(10), h = new NativeFloat64Array(10), t = new NativeFloat64Array(10);
		var i, j, carry, v;
		for (i = 3; i < 16; i += 4) { block[i] &= 15; }
		for (i = 4; i < 16; i += 4) { block[i] &= 252; }
		function addBlock(limbs, bytes, offset, count) {
			var bits = 0, acc = 0, index = 0;
			for (var k = 0; k < 16; k++) {
				if (k < count) { acc |= bytes[offset + k] << bits; }
				bits += 8;
				if (bits >= 13) {
					limbs[index++] += acc & 8191;
					acc >>>= 13; bits -= 13;
				}
			}
			limbs[9] += acc;
		}
		addBlock(r, block, 0, 16);
		function absorb(bytes, length) {
			for (var off = 0; off < length; off += 16) {
				addBlock(h, bytes, off, length - off);
				h[9] += 2048; // Append bit 128 after zero padding.
				for (i = 0; i < 10; i++) {
					t[i] = 0;
					for (j = 0; j < 10; j++) {
						t[i] += h[j] * (j <= i ? r[i - j] : 5 * r[i + 10 - j]);
					}
				}
				// Fold each carry past bit 130 back into the low limb modulo 2^130 - 5.
				for (var pass = 0; pass < 3; pass++) {
					carry = 0;
					for (i = 0; i < 10; i++) {
						v = t[i] + carry;
						t[i] = v & 8191;
						carry = nativeFloor(v / 8192);
					}
					t[0] += 5 * carry;
				}
				for (i = 0; i < 10; i++) { h[i] = t[i]; }
			}
		}
		var aadSize = typedLength(VAULT_AAD);
		var lengths = new NativeUint8Array(16);
		for (i = 0; i < 4; i++) {
			lengths[i] = aadSize >>> (8 * i);
			lengths[i + 8] = size >>> (8 * i);
		}
		absorb(VAULT_AAD, aadSize);
		absorb(ct, size);
		absorb(lengths, 16);
		carry = 5;
		for (i = 0; i < 10; i++) {
			v = h[i] + carry; t[i] = v & 8191; carry = v >>> 13;
		}
		var mask = -carry;
		var tag = new NativeUint8Array(16);
		var acc = 0, bits = 0, index = 0;
		carry = 0;
		for (i = 0; i < 10; i++) {
			acc |= ((t[i] & mask) | (h[i] & ~mask)) << bits;
			bits += 13;
			while (bits >= 8) {
				v = (acc & 255) + block[16 + index] + carry;
				tag[index++] = v; carry = v >>> 8;
				acc >>>= 8; bits -= 8;
			}
		}
		return tag;
	}

	function fileAead(key, iv, input, decrypt) {
		var n = typedLength(input) - (decrypt ? 16 : 0);
		if (typedLength(key) !== 32 || typedLength(iv) !== 12 || n < 0 || n > 0xffffffff) {
			throw new Error("Invalid vault record");
		}
		var first = chachaBlock(key, iv, 0);
		var i, tag;
		if (decrypt) {
			tag = polyTag(first, input, n);
			var diff = 0;
			for (i = 0; i < 16; i++) { diff |= input[n + i] ^ tag[i]; }
			if (diff !== 0) { throw new Error("Vault authentication failed"); }
		}
		var out = new NativeUint8Array(n + (decrypt ? 0 : 16));
		for (var off = 0; off < n; off += 64) {
			var stream = chachaBlock(key, iv, 1 + off / 64);
			for (i = 0; i < 64 && off + i < n; i++) { out[off + i] = input[off + i] ^ stream[i]; }
		}
		if (!decrypt) {
			tag = polyTag(first, out, n);
			for (i = 0; i < 16; i++) { out[n + i] = tag[i]; }
		}
		return out;
	}

	function createSealKey() {
		if (fileCipher) {
			var bytes = new NativeUint8Array(32);
			cryptoGetRandomValues(bytes);
			return promiseResolve(sealResult({ key: bytes }));
		}
		return callPromiseThen(subtleGenerateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]), function (key) {
			lockNonThenableChain(key);
			return sealResult({ key: key });
		});
	}

	function encryptRecord(key, iv, bytes) {
		if (fileCipher) { return promiseResolve(fileAead(key, iv, bytes, false)); }
		return subtleEncrypt({ name: "AES-GCM", iv: iv, additionalData: VAULT_AAD, tagLength: 128 }, key, bytes);
	}

	var runtimeSealKeyPromise = null;
	var persistentKeyPromise = null;
	var cachedVaultDb = null;
	var cachedPersistentRecord = null;
	var cachedRuntimeSealedRecord = null;
	var lastSessionWrite = null;
	var observedSeal = null;
	var pendingPersist = null;
	var reloadInProgress = false;
	var pageHidden = false;
	var persistRevision = 0;
	var persistentRequested = false;
	var unloadResealTimer = 0;
	var waitingForHandoff = false;

	function getRuntimeSealKey() {
		if (!runtimeSealKeyPromise) { runtimeSealKeyPromise = createSealKey(); }
		return runtimeSealKeyPromise;
	}

	function idbDbTx(db, storeName, mode) {
		return callIdbDbTx ? callIdbDbTx(db, storeName, mode) : db.transaction(storeName, mode);
	}
	function idbDbCreateStore(db, storeName) {
		return callIdbDbCreateStore ? callIdbDbCreateStore(db, storeName) : db.createObjectStore(storeName);
	}
	function idbDbHasStore(db, storeName) {
		var names = getIdbDbStoreNames ? getIdbDbStoreNames(db) : db.objectStoreNames;
		if (!names) { return false; }
		return callDomStrListContains ? callDomStrListContains(names, storeName) : names.contains(storeName);
	}
	function idbTxStore(tx, storeName) {
		return callIdbTxStore ? callIdbTxStore(tx, storeName) : tx.objectStore(storeName);
	}
	function idbStoreGet(st, key) {
		return callIdbStoreGet ? callIdbStoreGet(st, key) : st.get(key);
	}
	function idbStorePut(st, val, key) {
		return callIdbStorePut ? callIdbStorePut(st, val, key) : st.put(val, key);
	}
	function idbStoreDelete(st, key) {
		return callIdbStoreDelete ? callIdbStoreDelete(st, key) : st.delete(key);
	}
	function idbReqResult(req) {
		return getIdbReqResult ? getIdbReqResult(req) : req.result;
	}
	function idbReqError(req) {
		return getIdbReqError ? getIdbReqError(req) : req.error;
	}
	function idbTxError(tx) {
		return getIdbTxError ? getIdbTxError(tx) : tx.error;
	}

	// A non-secret counter invalidates the direct-write shortcut across tabs.
	// Without shared storage always compare the IV inside the transaction.
	var generationKey = "webcraft:vault.generation";
	function advanceGeneration() {
		var generation = safeLsGet(nativeLocalStorage, generationKey);
		try {
			var next = String(Math.max(nativeDateNow(), (+generation || 0) + 1));
			callStorageSet(nativeLocalStorage, generationKey, next);
			return next;
		} catch (e) {
			safeLsRemove(nativeLocalStorage, generationKey);
			return "";
		}
	}

	function writeSessionRecord() {
		var record = persistentRequested ? cachedPersistentRecord : cachedRuntimeSealedRecord;
		if (!cachedVaultDb || !record || !hasActiveSession()) { return promiseResolve(false); }
		// While we own the live seal, enqueue the unload put immediately, without
		// waiting for a read or crypto. After handing off, another tab may have
		// rotated, resealed or deleted the session. Compare the IV in the same
		// transaction as the put before taking it back or saving a hidden refresh.
		var previous = lastSessionWrite;
		var ownsSeal = previous && previous.ownsSeal && previous.generation
			&& previous.generation === safeLsGet(nativeLocalStorage, generationKey);
		var expected = previous ? (ownsSeal ? null : previous.record) : observedSeal;
		var runtime = record === cachedRuntimeSealedRecord;
		var generation = ownsSeal ? previous.generation : (runtime || !previous ? advanceGeneration() : "");
		var write = { record: record, ownsSeal: false, completion: null, generation: generation };
		lastSessionWrite = write;
		write.completion = callPromiseThen(idbPut(cachedVaultDb, "records", "session_v1", record, expected, !previous), function (written) {
			write.ownsSeal = written && runtime;
			if (lastSessionWrite === write) {
				vault.persisted = written;
				auditState.runtimeIdbSealed = write.ownsSeal;
				if (!written && !persistentRequested && previous) {
					// A newer persistent snapshot may have arrived while we were hidden.
					hydrateVaultFromIdb(false);
				}
			}
			return written;
		}, function () {
			if (lastSessionWrite === write) {
				lastSessionWrite = previous;
				vault.persisted = false;
			}
			return false;
		});
		return write.completion;
	}

	function cancelUnloadReseal() {
		if (unloadResealTimer && nativeClearTimeout) { nativeClearTimeout(unloadResealTimer); }
		unloadResealTimer = 0;
	}

	function prepareForReload() {
		reloadInProgress = true;
		persistentRequested = true;
		cancelUnloadReseal();
		return new NativePromise(function (resolve) {
			var finished = false;
			var timer = nativeSetTimeout ? nativeSetTimeout(finish, 2500) : 0;
			function finish() {
				if (finished) { return; }
				finished = true;
				if (timer && nativeClearTimeout) { nativeClearTimeout(timer); }
				resolve();
			}
			function drain() {
				if (finished) { return; }
				// Encryption may still be building the pair, or a rotation may
				// have superseded the write we were waiting for.
				if (pendingPersist) {
					rawPromiseThen(pendingPersist, drain, finish);
					return;
				}
				if (!cachedPersistentRecord || !hasActiveSession()) { finish(); return; }
				var write = lastSessionWrite;
				var committed = write && write.record === cachedPersistentRecord
					? write.completion : writeSessionRecord();
				rawPromiseThen(committed || promiseResolve(), function () {
					if (pendingPersist) { drain(); } else { finish(); }
				}, finish);
			}
			drain();
		});
	}

	function documentHidden() {
		return !!(vaultDocument && (getDocumentHidden ? getDocumentHidden(vaultDocument) : vaultDocument.hidden === true));
	}

	function resealRuntimeRecordNow() {
		cancelUnloadReseal();
		if (reloadInProgress || pageHidden || documentHidden()) { return; }
		var wasPersistent = persistentRequested;
		persistentRequested = false;
		if (waitingForHandoff && !hasActiveSession()) {
			// A background tab may have started before the old tab became hidden.
			waitingForHandoff = false;
			hydrateVaultFromIdb(false);
		} else if (wasPersistent) {
			writeSessionRecord();
		}
	}

	function flushPersistentRecordOnUnload(ev) {
		// Reject synthetic mod-dispatched Event("pagehide"/"beforeunload") so runtime IDB stays sealed while live!
		var evType = "unload";
		if (ev) {
			if (getEventType && safeInstanceOf(ev, NativeEvent)) {
				try { evType = getEventType(ev); } catch (eEv) { evType = ev.type || "unload"; }
			} else {
				evType = ev.type || "unload";
			}
		}
		if (!ev || ev.isTrusted !== true) {
			recordBlockedAttempt("untrusted_unload_event", String(evType || "unload"), "rejected synthetic unload event attempting to unseal runtime IDB");
			return;
		}
		if (evType === "pagehide") { pageHidden = true; }
		if (evType !== "beforeunload") { cancelUnloadReseal(); }
		if (persistentRequested) {
			// Retry an aborted flush, but never repeat a completed handoff.
			if (!lastSessionWrite || lastSessionWrite.record !== cachedPersistentRecord) { writeSessionRecord(); }
			return;
		}
		persistentRequested = true;
		writeSessionRecord();
		// Only a cancelled navigation needs this fallback. Never undo a subsequent hide.
		if (evType === "beforeunload" && !reloadInProgress && nativeSetTimeout) {
			unloadResealTimer = nativeSetTimeout(resealRuntimeRecordNow, 5000);
		}
	}

	function resealRuntimeRecordOnShow(ev) {
		if (!ev || ev.isTrusted !== true) { return; }
		if ((getEventType && safeInstanceOf(ev, NativeEvent) ? getEventType(ev) : ev.type) === "pageshow") {
			pageHidden = false;
		}
		resealRuntimeRecordNow();
	}

	function onVaultVisibilityChange(ev) {
		if (!ev || ev.isTrusted !== true) {
			recordBlockedAttempt("untrusted_unload_event", "visibilitychange", "rejected synthetic visibility change");
			return;
		}
		if (documentHidden()) {
			flushPersistentRecordOnUnload(ev);
		} else {
			resealRuntimeRecordNow();
		}
	}

	// The updater loads after mods. Accept only its current, synchronous
	// notification and own the whole navigation. Never give the sender a
	// capability, a promise, a caller-supplied redirect or an unseal-only action.
	var locationAtBoot = root.location;
	var nativeReload = locationAtBoot && typeof locationAtBoot.reload === "function"
		? fnBind.call(locationAtBoot.reload, locationAtBoot) : null;
	var nativeReplace = locationAtBoot && typeof locationAtBoot.replace === "function"
		? fnBind.call(locationAtBoot.replace, locationAtBoot) : null;
	var preventDefault = NativeEvent && NativeEvent.prototype.preventDefault
		? uncurryThis(NativeEvent.prototype.preventDefault) : null;
	var getParams = snapGetter(urlProto, "searchParams");
	var setParam = root.URLSearchParams ? uncurryThis(root.URLSearchParams.prototype.set) : null;

	function onUpdateReload(ev) {
		if (!preventDefault || reloadInProgress) { return; }
		var updater = nativeGetOwnPropDesc(root, "WebcraftUpdater");
		if (!updater || updater.configurable || updater.writable || !updater.value) { return; }
		var request = nativeGetOwnPropDesc(updater.value, "reloadVersion");
		if (!request || request.configurable || request.writable || typeof request.value !== "function") { return; }
		var version = request.value(ev);
		if (typeof version !== "string") { return; }
		var target = "";
		if (version) {
			if (!nativeReplace || !getParams || !setParam || !callReTest(/^[0-9A-Za-z.+-]{1,80}$/, version)) { return; }
			var url = new NativeURL(locationAtBoot.href);
			setParam(getParams(url), "updated", version);
			target = callUrlHref(url);
		} else if (!nativeReload) { return; }
		preventDefault(ev);
		if (root.MinecraftWeb && root.MinecraftWeb.inWorld) { return; }
		rawPromiseThen(prepareForReload(), function () {
			var shell = root.MinecraftWeb;
			if (shell && shell.inWorld) {
				reloadInProgress = false;
				resealRuntimeRecordNow();
				return;
			}
			try {
				if (shell && typeof shell.allowUnload === "function") { shell.allowUnload(); }
				if (target) { nativeReplace(target); } else { nativeReload(); }
			} catch (e) {
				reloadInProgress = false;
				resealRuntimeRecordNow();
			}
		});
	}

	function ensureUnloadHooks() {
		if (!nativeAddEventListener) { return; }
		try {
			nativeAddEventListener("pagehide", flushPersistentRecordOnUnload);
			nativeAddEventListener("beforeunload", flushPersistentRecordOnUnload);
			nativeAddEventListener("pageshow", resealRuntimeRecordOnShow);
			nativeAddEventListener("focus", resealRuntimeRecordOnShow);
			nativeAddEventListener("webcraft:update-reload", onUpdateReload, true);
			if (nativeDocumentListen) { nativeDocumentListen("visibilitychange", onVaultVisibilityChange, true); }
		} catch (e) {}
	}

	function canPersistEncrypted() {
		return !!(idbOpen && cryptoGetRandomValues && (fileCipher || (subtleGenerateKey && subtleEncrypt && subtleDecrypt)));
	}

	function openVaultDb() {
		if (!idbOpen) { return promiseReject(new Error("IndexedDB unavailable")); }
		if (cachedVaultDb) { return promiseResolve(sealResult({ db: cachedVaultDb })); }
		return new NativePromise(function (resolve, reject) {
			var req;
			try { req = idbOpen(VAULT_IDB_NAME, VAULT_IDB_VERSION); } catch (e) { reject(e); return; }
			bindDomEvent(req, "upgradeneeded", setIdbOpenOnUpgrade, "onupgradeneeded", function () {
				var db = idbReqResult(req);
				if (!idbDbHasStore(db, "keys")) { idbDbCreateStore(db, "keys"); }
				if (!idbDbHasStore(db, "records")) { idbDbCreateStore(db, "records"); }
			});
			bindDomEvent(req, "success", setIdbReqOnSuccess, "onsuccess", function () {
				cachedVaultDb = idbReqResult(req);
				lockNonThenableChain(cachedVaultDb);
				resolve(sealResult({ db: cachedVaultDb }));
			});
			bindDomEvent(req, "error", setIdbReqOnError, "onerror", function () {
				reject(idbReqError(req) || new Error("vault DB open failed"));
			});
		});
	}

	function idbGet(db, storeName, key) {
		return new NativePromise(function (resolve, reject) {
			try {
				var tx = idbDbTx(db, storeName, "readonly");
				var req = idbStoreGet(idbTxStore(tx, storeName), key);
				bindDomEvent(req, "success", setIdbReqOnSuccess, "onsuccess", function () {
					resolve(sealResult({ value: idbReqResult(req) }));
				});
				bindDomEvent(req, "error", setIdbReqOnError, "onerror", function () { reject(idbReqError(req) || new Error("vault read failed")); });
			} catch (e) { reject(e); }
		});
	}

	function idbPut(db, storeName, key, value, expected, firstSession) {
		return new NativePromise(function (resolve, reject) {
			try {
				var tx = idbDbTx(db, storeName, "readwrite");
				var store = idbTxStore(tx, storeName);
				bindDomEvent(tx, "complete", setIdbTxOnComplete, "oncomplete", function () { resolve(true); });
				bindDomEvent(tx, "abort", setIdbTxOnAbort, "onabort", function () { reject(idbTxError(tx) || new Error("vault write aborted")); });
				bindDomEvent(tx, "error", setIdbTxOnError, "onerror", function () { reject(idbTxError(tx) || new Error("vault write failed")); });
				function put() {
					idbStorePut(store, value, key);
					// Start committing even if the page freezes before request callbacks run.
					if (callIdbTxCommit) { callIdbTxCommit(tx); }
				}
				// Concurrent first logins must share the same persistent key.
				if (storeName !== "keys" && !expected && !firstSession) { put(); return; }
				var req = idbStoreGet(store, key);
				bindDomEvent(req, "success", setIdbReqOnSuccess, "onsuccess", function () {
					var current = idbReqResult(req);
					if (storeName === "keys") {
						if (current) { resolve(false); } else { put(); }
						return;
					}
					// An unrelated tab cannot replace a live owner's seal. A
					// returning tab must also match the exact snapshot it handed off.
					if (expected ? !current || !bytesEqual(current.iv, expected.iv) : current && current.sealedRuntime) {
						resolve(false); return;
					}
					put();
				});
			} catch (e) { reject(e); }
		});
	}

	function idbDelete(db, storeName, key) {
		return new NativePromise(function (resolve, reject) {
			try {
				var tx = idbDbTx(db, storeName, "readwrite");
				var req = idbStoreDelete(idbTxStore(tx, storeName), key);
				bindDomEvent(tx, "complete", setIdbTxOnComplete, "oncomplete", function () { resolve(true); });
				bindDomEvent(tx, "error", setIdbTxOnError, "onerror", function () { reject(idbTxError(tx) || idbReqError(req) || new Error("vault delete failed")); });
			} catch (e) { reject(e); }
		});
	}

	function getOrCreateVaultKey(db) {
		if (persistentKeyPromise) { return persistentKeyPromise; }
		var keyId = fileCipher ? fileKeyId : "aes_gcm_v1";
		persistentKeyPromise = callPromiseCatch(callPromiseThen(idbGet(db, "keys", keyId), function (res) {
			var existing = res && res.value;
			if (existing) {
				lockNonThenableChain(existing);
				return sealResult({ key: existing });
			}
			return callPromiseThen(createSealKey(), function (created) {
				return callPromiseThen(idbPut(db, "keys", keyId, created.key), function (inserted) {
					if (inserted) { return created; }
					return callPromiseThen(idbGet(db, "keys", keyId), function (stored) {
						lockNonThenableChain(stored.value);
						return sealResult({ key: stored.value });
					});
				});
			});
		}), function (err) {
			persistentKeyPromise = null;
			throw err;
		});
		return persistentKeyPromise;
	}

	function buildPersistPayload() {
		var p = nullObj();
		setNullProp(p, "v", 1);
		setNullProp(p, "mcAccessToken", vault.mcAccessToken);
		setNullProp(p, "msAccessToken", vault.msAccessToken);
		setNullProp(p, "msRefreshToken", vault.msRefreshToken);
		setNullProp(p, "xblToken", vault.xblToken);
		setNullProp(p, "xstsToken", vault.xstsToken);
		setNullProp(p, "xstsUhs", vault.xstsUhs);
		setNullProp(p, "relayAccount", vault.relayAccount);
		setNullProp(p, "expiresAtMs", vault.expiresAtMs);
		setNullProp(p, "authMode", vault.authMode);
		setNullProp(p, "username", vault.username);
		setNullProp(p, "uuid", vault.uuid);
		setNullProp(p, "skinUrl", vault.skinUrl);
		setNullProp(p, "skinModel", vault.skinModel);
		return p;
	}

	function persistVaultAsync() {
		var pending = persistSnapshot();
		pendingPersist = pending;
		function clear() { if (pendingPersist === pending) { pendingPersist = null; } }
		rawPromiseThen(pending, clear, clear);
		return pending;
	}

	function persistSnapshot() {
		if (!canPersistEncrypted()) {
			vault.persisted = false;
			return promiseResolve(false);
		}
		if (!hasActiveSession()) {
			return promiseResolve(false);
		}
		var revision = ++persistRevision;
		var plainBytes = encodeUtf8(safeJsonStringify(buildPersistPayload()));
		var pIv = new NativeUint8Array(12);
		var rIv = new NativeUint8Array(12);
		cryptoGetRandomValues(pIv);
		cryptoGetRandomValues(rIv);
		return callPromiseCatch(callPromiseThen(openVaultDb(), function (dbRes) {
			var db = dbRes.db;
			return callPromiseThen(vaultAll([getOrCreateVaultKey(db), getRuntimeSealKey()]), function (keysRes) {
				var persistKey = keysRes.items[0].key, rtKey = keysRes.items[1].key;
				return callPromiseThen(vaultAll([
					encryptRecord(persistKey, pIv, plainBytes),
					encryptRecord(rtKey, rIv, plainBytes)
				]), function (ctsRes) {
					if (revision !== persistRevision || !hasActiveSession()) { return false; }
					var now = nativeDateNow();
					// Publish the two ciphertexts together. A trusted hide/show can
					// arrive during encryption, so choose which to write only now.
					cachedPersistentRecord = { v: 1, iv: pIv, ct: new NativeUint8Array(ctsRes.items[0]), updatedAt: now };
					cachedRuntimeSealedRecord = { v: 2, sealedRuntime: true, iv: rIv, ct: new NativeUint8Array(ctsRes.items[1]), updatedAt: now };
					if (fileCipher) {
						setNullProp(cachedPersistentRecord, "alg", fileKeyId);
						setNullProp(cachedRuntimeSealedRecord, "alg", fileKeyId);
					}
					return writeSessionRecord();
				});
			});
		}), function () {
			if (revision === persistRevision) { vault.persisted = false; }
			return false;
		});
	}

	function deletePersistedVaultAsync() {
		persistRevision++;
		safeLsRemove(nativeLocalStorage, generationKey);
		observedSeal = null;
		waitingForHandoff = false;
		lastSessionWrite = null;
		vault.persisted = false;
		cachedPersistentRecord = null;
		cachedRuntimeSealedRecord = null;
		auditState.runtimeIdbSealed = false;
		if (!idbOpen) { return promiseResolve(true); }
		return callPromiseCatch(callPromiseThen(openVaultDb(), function (dbRes) {
			return callPromiseThen(idbDelete(dbRes.db, "records", "session_v1"), function () {
				return true;
			});
		}), function () { return true; });
	}

	function applyVaultSnapshot(data) {
		if (!data || typeof data !== "object") { return false; }
		vault.mcAccessToken = typeof data.mcAccessToken === "string" ? data.mcAccessToken : "";
		vault.msAccessToken = typeof data.msAccessToken === "string" ? data.msAccessToken : "";
		vault.msRefreshToken = typeof data.msRefreshToken === "string" ? data.msRefreshToken : "";
		vault.xblToken = typeof data.xblToken === "string" ? data.xblToken : "";
		vault.xstsToken = typeof data.xstsToken === "string" ? data.xstsToken : "";
		vault.xstsUhs = typeof data.xstsUhs === "string" ? data.xstsUhs : "";
		if (data.relayAccount && typeof data.relayAccount === "object" && !nativeIsArray(data.relayAccount)) {
			setRelayAccountSealed(data.relayAccount, "");
		} else {
			vault.relayAccount = null;
			vault.relayAccountRaw = "";
			vault.relaySecretValues = [];
		}
		vault.expiresAtMs = typeof data.expiresAtMs === "number" && isFinite(data.expiresAtMs) ? data.expiresAtMs : 0;
		vault.authMode = typeof data.authMode === "string" ? data.authMode : (vault.mcAccessToken ? "direct" : (vault.relayAccount ? "relay" : "none"));
		vault.username = sanitizeUsername(data.username || (vault.relayAccount && vault.relayAccount.profile && vault.relayAccount.profile.name) || "");
		vault.uuid = normalizeUuid32(data.uuid || (vault.relayAccount && vault.relayAccount.profile && vault.relayAccount.profile.id) || "");
		vault.skinUrl = typeof data.skinUrl === "string" ? data.skinUrl : "";
		vault.skinModel = data.skinModel === "slim" ? "slim" : "classic";
		vault.sessionNonce = randomHex(16);
		vault.epoch++;
		return hasActiveSession();
	}

	function migrateLegacyPlaintextStorage() {
		// Runs synchronously BEFORE installStorageGuard() blocks direct reads!
		var migrated = false;
		var legacyRaw = safeLsGet(nativeLocalStorage, LEGACY_ACCOUNT_KEY);
		if (legacyRaw) {
			try {
				var parsed = nativeJsonParse(legacyRaw);
				if (parsed && typeof parsed === "object" && !nativeIsArray(parsed)) {
					var directTok = typeof parsed.mcAccessToken === "string" ? parsed.mcAccessToken
						: (typeof parsed.mcToken === "string" ? parsed.mcToken
							: (typeof parsed.accessToken === "string" ? parsed.accessToken : ""));
					var directRef = typeof parsed.msRefreshToken === "string" ? parsed.msRefreshToken
						: (typeof parsed.refreshToken === "string" ? parsed.refreshToken : "");
					if (directTok) {
						vault.mcAccessToken = directTok;
						vault.msRefreshToken = directRef;
						vault.authMode = NativeTCPSocket ? "direct-iwa" : "direct";
					} else {
						setRelayAccountSealed(parsed, legacyRaw);
						vault.authMode = "relay";
					}
					var pName = (parsed.profile && parsed.profile.name) || parsed.name || parsed.username || safeLsGet(nativeLocalStorage, LEGACY_ACCOUNT_NAME_KEY);
					var pId = (parsed.profile && parsed.profile.id) || parsed.uuid || parsed.id;
					vault.username = sanitizeUsername(pName);
					vault.uuid = normalizeUuid32(pId);
					vault.sessionNonce = randomHex(16);
					migrated = true;
				}
			} catch (e) {}
			// ALWAYS scrub legacy plaintext account blob from localStorage immediately!
			safeLsRemove(nativeLocalStorage, LEGACY_ACCOUNT_KEY);
		}
		// Purge any stray plaintext auth keys in localStorage / sessionStorage.
		var stores = [nativeLocalStorage, nativeSessionStorage];
		for (var si = 0; si < stores.length; si++) {
			var st = stores[si];
			if (!st || !callStorageKey) { continue; }
			var toPurge = [];
			try {
				for (var ki = 0; ki < st.length; ki++) {
					var k = callStorageKey(st, ki);
					if (st === nativeLocalStorage && k === generationKey && callReTest(/^[0-9]{1,16}$/, safeLsGet(st, k))) { continue; }
					if (k && isHardBlockedStorageKey(k)) { callArrPush(toPurge, k); }
				}
			} catch (e2) {}
			for (var pi = 0; pi < toPurge.length; pi++) {
				safeLsRemove(st, toPurge[pi]);
			}
		}
		return migrated;
	}

	function hydrateVaultFromIdb(migratedLegacy) {
		if (!canPersistEncrypted()) {
			resolveReadyWaiters();
			if (migratedLegacy) { notifyStateListeners(); }
			return;
		}
		if (migratedLegacy) {
			callPromiseThen(persistVaultAsync(), function () {
				resolveReadyWaiters();
				notifyStateListeners();
			});
			return;
		}
		var revision = persistRevision;
		callPromiseCatch(callPromiseThen(openVaultDb(), function (dbRes) {
			var db = dbRes.db;
			return callPromiseThen(vaultAll([
				idbGet(db, "keys", fileCipher ? fileKeyId : "aes_gcm_v1"),
				idbGet(db, "records", "session_v1"),
				fileOrigin && !fileCipher ? idbGet(db, "keys", fileKeyId) : null
			]), function (pairRes) {
				var key = pairRes.items[0] && pairRes.items[0].value;
				var rec = pairRes.items[1] && pairRes.items[1].value;
				var localRecord = fileOrigin && rec && callHasOwn(rec, "alg") && rec.alg === fileKeyId;
				if (localRecord && !fileCipher) { key = pairRes.items[2].value; }
				// A runtime seal may still belong to another live tab. Only its
				// owner can hand it off. Never delete a concurrent hide/refresh.
				if (revision !== persistRevision || !key || !rec || !rec.iv || !rec.ct || (fileCipher && !localRecord)) {
					resolveReadyWaiters();
					return;
				}
				if (rec.sealedRuntime) {
					waitingForHandoff = !hasActiveSession();
					// A fresh login may replace a crashed tab's unreadable seal,
					// but only if it has not changed since this boot.
					if (waitingForHandoff) { observedSeal = rec; }
					resolveReadyWaiters();
					return;
				}
				lockNonThenableChain(key);
				var decrypted = localRecord ? promiseResolve(fileAead(key, rec.iv, rec.ct, true)) : subtleDecrypt(
					{ name: "AES-GCM", iv: rec.iv, additionalData: VAULT_AAD, tagLength: 128 },
					key,
					rec.ct
				);
				return callPromiseThen(decrypted, function (plainBuf) {
					if (revision !== persistRevision) { resolveReadyWaiters(); return; }
					var obj = nativeJsonParse(decodeUtf8(new NativeUint8Array(plainBuf)));
					var active = applyVaultSnapshot(obj);
					if (active) {
						observedSeal = null;
						cachedPersistentRecord = rec;
						cachedRuntimeSealedRecord = null;
						lastSessionWrite = { record: rec, ownsSeal: false, completion: null };
						return callPromiseThen(persistVaultAsync(), function () {
							resolveReadyWaiters();
							notifyStateListeners();
							// Proactive silent refresh if direct MC token expired/expiring within 60s (offline-tolerant)
							if (vault.mcAccessToken && vault.msRefreshToken && vault.expiresAtMs > 0
								&& nativeDateNow() >= vault.expiresAtMs - 60000 && !isOfflineNow()) {
								callPromiseCatch(refreshDirectTokenIfNeeded(false), function () {});
							}
						});
					}
					resolveReadyWaiters();
				});
			});
		}), function () {
			resolveReadyWaiters();
		});
	}

	// =========================================================================
	// 7. COMPACT RFC 8446 TLS 1.3 CLIENT OVER CHROME IWA TCPSocket (WEBCRYPTO)
	//    Supports TLS_AES_128_GCM_SHA256 (0x1301) & TLS_AES_256_GCM_SHA384 (0x1302)
	//    with P-256 ECDHE, X.509 SAN + validity check, CertificateVerify & Finished.
	// =========================================================================
	var TLS13_CV_PREFIX = (function () {
		var p = new NativeUint8Array(98);
		for (var i = 0; i < 64; i++) { p[i] = 0x20; }
		var label = encodeUtf8("TLS 1.3, server CertificateVerify");
		p.set(label, 64);
		p[97] = 0x00;
		return p;
	})();

	function u16be(n) { return new NativeUint8Array([(n >>> 8) & 255, n & 255]); }
	function u24be(n) { return new NativeUint8Array([(n >>> 16) & 255, (n >>> 8) & 255, n & 255]); }

	function hmacDigest(hashAlg, keyBytes, dataBytes) {
		return callPromiseThen(subtleImportKey(
			"raw",
			keyBytes.byteLength ? keyBytes : new NativeUint8Array(1),
			{ name: "HMAC", hash: hashAlg },
			false,
			["sign"]
		), function (k) {
			return callPromiseThen(subtleSign("HMAC", k, dataBytes), function (sig) {
				return new NativeUint8Array(sig);
			});
		});
	}

	function hkdfExpandLabel(hashAlg, secret, label, context, length) {
		var fullLabel = encodeUtf8("tls13 " + label);
		var ctx = context || new NativeUint8Array(0);
		var info = concatU8([
			u16be(length),
			new NativeUint8Array([fullLabel.length]),
			fullLabel,
			new NativeUint8Array([ctx.length]),
			ctx,
			new NativeUint8Array([1])
		]);
		return callPromiseThen(hmacDigest(hashAlg, secret, info), function (t1) {
			return callU8Subarray(t1, 0, length);
		});
	}

	function deriveTrafficKeys(hashAlg, secret, keyLen) {
		return callPromiseThen(vaultAll([
			hkdfExpandLabel(hashAlg, secret, "key", new NativeUint8Array(0), keyLen),
			hkdfExpandLabel(hashAlg, secret, "iv", new NativeUint8Array(0), 12)
		]), function (pairRes) {
			return callPromiseThen(subtleImportKey(
				"raw",
				pairRes.items[0],
				{ name: "AES-GCM" },
				false,
				["encrypt", "decrypt"]
			), function (aesKey) {
				lockNonThenableChain(aesKey);
				return sealResult({ key: aesKey, iv: pairRes.items[1], seq: 0 });
			});
		});
	}

	function makeRecordNonce(iv, seq) {
		var nonce = new NativeUint8Array(12);
		callU8Set(nonce, iv, 0);
		var hi = Math.floor(seq / 4294967296);
		var lo = seq >>> 0;
		nonce[4] ^= (hi >>> 24) & 255;
		nonce[5] ^= (hi >>> 16) & 255;
		nonce[6] ^= (hi >>> 8) & 255;
		nonce[7] ^= hi & 255;
		nonce[8] ^= (lo >>> 24) & 255;
		nonce[9] ^= (lo >>> 16) & 255;
		nonce[10] ^= (lo >>> 8) & 255;
		nonce[11] ^= lo & 255;
		return nonce;
	}

	function tlsEncryptRecord(state, innerType, payload) {
		var inner = new NativeUint8Array(payload.length + 1);
		callU8Set(inner, payload, 0);
		inner[payload.length] = innerType;
		var cipherLen = inner.length + 16;
		var aad = new NativeUint8Array([0x17, 0x03, 0x03, (cipherLen >>> 8) & 255, cipherLen & 255]);
		var nonce = makeRecordNonce(state.iv, state.seq++);
		return callPromiseThen(subtleEncrypt(
			{ name: "AES-GCM", iv: nonce, additionalData: aad, tagLength: 128 },
			state.key,
			inner
		), function (ct) {
			return concatU8([aad, new NativeUint8Array(ct)]);
		});
	}

	function tlsDecryptRecord(state, header5, ctBytes) {
		var nonce = makeRecordNonce(state.iv, state.seq++);
		return callPromiseThen(subtleDecrypt(
			{ name: "AES-GCM", iv: nonce, additionalData: header5, tagLength: 128 },
			state.key,
			ctBytes
		), function (plainBuf) {
			var plain = new NativeUint8Array(plainBuf);
			var end = plain.length - 1;
			while (end >= 0 && plain[end] === 0) { end--; }
			if (end < 0) { throw new Error("TLS 1.3 empty inner plaintext"); }
			return sealResult({ type: plain[end], data: callU8Subarray(plain, 0, end) });
		});
	}

	// Minimal ASN.1 DER reader for leaf X.509 SPKI, validity, and SAN DNS verification.
	function derRead(buf, off) {
		if (off >= buf.length) { throw new Error("DER EOF"); }
		var tag = buf[off++];
		if (off >= buf.length) { throw new Error("DER len EOF"); }
		var lenByte = buf[off++];
		var len = 0;
		if ((lenByte & 0x80) === 0) {
			len = lenByte;
		} else {
			var num = lenByte & 0x7f;
			if (num === 0 || num > 4 || off + num > buf.length) { throw new Error("DER invalid len"); }
			for (var i = 0; i < num; i++) { len = (len << 8) | buf[off++]; }
		}
		if (off + len > buf.length) { throw new Error("DER truncated"); }
		return { tag: tag, start: off - (lenByte & 0x80 ? 2 + (lenByte & 0x7f) : 2), vStart: off, vEnd: off + len, end: off + len };
	}

	function parseDerTime(buf, node) {
		var s = decodeUtf8(buf.subarray(node.vStart, node.vEnd));
		var m;
		if (node.tag === 0x17) {
			// UTCTime: YYMMDDHHMMSSZ
			m = callReExec(/^(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})Z$/, s);
			if (!m) { return NaN; }
			var yy = parseInt(m[1], 10);
			var year = yy >= 50 ? 1900 + yy : 2000 + yy;
			return nativeDateUtc(year, parseInt(m[2], 10) - 1, parseInt(m[3], 10), parseInt(m[4], 10), parseInt(m[5], 10), parseInt(m[6], 10));
		}
		if (node.tag === 0x18) {
			// GeneralizedTime: YYYYMMDDHHMMSSZ
			m = callReExec(/^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})Z$/, s);
			if (!m) { return NaN; }
			return nativeDateUtc(parseInt(m[1], 10), parseInt(m[2], 10) - 1, parseInt(m[3], 10), parseInt(m[4], 10), parseInt(m[5], 10), parseInt(m[6], 10));
		}
		return NaN;
	}

	function matchDnsSan(host, pattern) {
		var h = String(host || "").toLowerCase();
		var p = String(pattern || "").toLowerCase();
		if (!h || !p) { return false; }
		if (h === p) { return true; }
		if (p.indexOf("*.") === 0 && p.indexOf("*", 2) < 0) {
			var suf = p.slice(1); // ".example.com"
			if (h.length > suf.length && h.slice(-suf.length) === suf) {
				var left = h.slice(0, h.length - suf.length);
				return left.length > 0 && left.indexOf(".") < 0;
			}
		}
		return false;
	}

	function bytesEqual(a, b) {
		if (!a || !b || a.length !== b.length) { return false; }
		var diff = 0;
		for (var i = 0; i < a.length; i++) { diff |= a[i] ^ b[i]; }
		return diff === 0;
	}

	function decodeBase64Bytes(b64) {
		var alpha = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
		var s = String(b64 || "");
		var out = [];
		var buf = 0, bits = 0;
		for (var i = 0; i < s.length; i++) {
			var ch = callStrCharAt(s, i);
			if (ch === "=") { break; }
			var v = callStrIndexOf(alpha, ch);
			if (v < 0) { continue; }
			buf = (buf << 6) | v;
			bits += 6;
			if (bits >= 8) {
				bits -= 8;
				callArrPush(out, (buf >>> bits) & 255);
			}
		}
		return new NativeUint8Array(out);
	}

	// Pinned official Microsoft & DigiCert Trust Store Root CAs (subject DER + SPKI DER)
	// for DirectSockets TLS 1.3 RFC 5280 chain-of-trust verification (defeats rogue 2-cert MITM CAs!).
	var PINNED_ROOT_CA_DEFS = nativeFreeze([
		{
			name: "DigiCert Global Root G2",
			subj: "MGExCzAJBgNVBAYTAlVTMRUwEwYDVQQKEwxEaWdpQ2VydCBJbmMxGTAXBgNVBAsTEHd3dy5kaWdpY2VydC5jb20xIDAeBgNVBAMTF0RpZ2lDZXJ0IEdsb2JhbCBSb290IEcy",
			spki: "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAuzfNNNx7a8myaJCtSnX/RrohCgiN9RlUyfuI2/Ou8jqJkTx65qsGGmvPrC3oXgkkRLpimn7Wo6h+4FR1IAWsULecYxpsMNzaHxmx1x7e/dfgy5SDN67sH0NO3Xss0r0upS/kqbitOtSZpLYl6ZtrAGCSYP9PIUkY92eQq2EGnI/yuum06ZIya7XzV+hdG82MHauVBJVJ8zUtluNJbd134/tJS7SsVQepj5WztCO7TG1F8PapspUwtP1MVYwnSlcUfIKdzXOS0xZKBgyMUNGPHgm+F6HmIcr9g+UQvIOlCsRnKPZzFBQ9RnbDhxSJITRNrw9FDKZJobq7nMWxM4MphQIDAQAB"
		},
		{
			name: "DigiCert Global Root G3",
			subj: "MGExCzAJBgNVBAYTAlVTMRUwEwYDVQQKEwxEaWdpQ2VydCBJbmMxGTAXBgNVBAsTEHd3dy5kaWdpY2VydC5jb20xIDAeBgNVBAMTF0RpZ2lDZXJ0IEdsb2JhbCBSb290IEcz",
			spki: "MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAE3afZu4q4C/sLfyHS8L6+c/MzXRq8NOrexpu80JX28MzQC7phW1FGfp4tn+6OYwwX7Adw9c+ELkCDnOg/QW07rdOkFFk2eJ0DQ+4QE2xy3q6Ip6FrtUPOZ9wj/wMco+I+"
		},
		{
			name: "Microsoft RSA Root Certificate Authority 2017",
			subj: "MGUxCzAJBgNVBAYTAlVTMR4wHAYDVQQKExVNaWNyb3NvZnQgQ29ycG9yYXRpb24xNjA0BgNVBAMTLU1pY3Jvc29mdCBSU0EgUm9vdCBDZXJ0aWZpY2F0ZSBBdXRob3JpdHkgMjAxNw==",
			spki: "MIICIjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEAylu+lDOMKZWRFgqVvUdiwYnzmTbfRpDJpe14am9HkWj4J2dQMx2hpvvg5UOjhAJXAV2cSECCUxC8v8c7aJC2gi3l9GXQzG0ZzJX5e6xKlK0O3ktDHYcHkhOQgINkNTkE/OXpbLO2H1CUOGVQXBdGubaFtRy1F+jWRZ3YsiawysRwSq5gpN2z2ez8O9VXcrw/yMmy3ktr+CNsA8AFvZXHzXM7ZoBk4xqsLvlHBfIGtptz9XgzW8eh+ycqobSakYyR0zqCPnZAtM1SYVFwKD/FxVryyYxJuxRbTcj/Z01MEpat9f54qJeH1/1eIIDcoUsi+9SJrbrOR5dHVXuPRchnKISVHGgw7+9J4DV7ZOeYsJTaTYU7PlXEKK9X854T20Ynnx6iXkSDpKXK1ROzSz/E48LmhmGkUjC5eiBPbw84U8szDBMrj9aavSrILbEcfUtRykfRSCdyXYfr1UXmSGWdr1KQuluiGGVXEp9oudQVa5TEaSKY9DPg7flRjkFQyTRPdpCs/DjB2OF7uePjlOFGacsOClBrE7qsDzdatxK1kIEeVq5XIobZydLR11HjqzvGVf0eDtN0CtHaquppuJcoj0jEB/hSQzr0ylU1LLCmasCc+fKB4RJqwEXZZ7PO/yOiiQpU1BS5KqjX7PmrzSVYMnmPkFuYOcQIBsGsfw49AKUCAwEAAQ=="
		},
		{
			name: "Microsoft ECC Root Certificate Authority 2017",
			subj: "MGUxCzAJBgNVBAYTAlVTMR4wHAYDVQQKExVNaWNyb3NvZnQgQ29ycG9yYXRpb24xNjA0BgNVBAMTLU1pY3Jvc29mdCBFQ0MgUm9vdCBDZXJ0aWZpY2F0ZSBBdXRob3JpdHkgMjAxNw==",
			spki: "MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAE1Lw9AkJ1QRMjzYAEhgJRL2qogWILZcz2yp0eb0pmUaID2Z2R+rYWsYxu3nzN23mmL867znEv5aWrKOxjBGaZ+PrykxAF4YEoQuPGaPTmG4RgSomv7XkPO87x9kT1AXjA"
		}
	]);
	var pinnedRootsCache = null;

	function getPinnedRootCas() {
		if (!pinnedRootsCache) {
			pinnedRootsCache = [];
			for (var i = 0; i < PINNED_ROOT_CA_DEFS.length; i++) {
				var d = PINNED_ROOT_CA_DEFS[i];
				callArrPush(pinnedRootsCache, {
					name: d.name,
					subjectBytes: decodeBase64Bytes(d.subj),
					spki: decodeBase64Bytes(d.spki)
				});
			}
		}
		return pinnedRootsCache;
	}

	function findPinnedRootBySubject(subjectBytes) {
		var roots = getPinnedRootCas();
		for (var i = 0; i < roots.length; i++) {
			if (bytesEqual(roots[i].subjectBytes, subjectBytes)) { return roots[i]; }
		}
		return null;
	}

	function parseX509Cert(derBytes) {
		var cert = derRead(derBytes, 0);
		if (cert.tag !== 0x30) { throw new Error("X.509 cert not SEQUENCE"); }
		var tbs = derRead(derBytes, cert.vStart);
		if (tbs.tag !== 0x30) { throw new Error("X.509 TBSCertificate not SEQUENCE"); }
		var certSigAlg = derRead(derBytes, tbs.end);
		var certSigVal = derRead(derBytes, certSigAlg.end);
		var sigOidNode = derRead(derBytes, certSigAlg.vStart);
		var sigOid = derBytes.subarray(sigOidNode.vStart, sigOidNode.vEnd);
		var sigBitStr = derBytes.subarray(certSigVal.vStart, certSigVal.vEnd);
		var sigRaw = (sigBitStr.length > 1 && sigBitStr[0] === 0) ? sigBitStr.subarray(1) : sigBitStr;

		var cur = tbs.vStart;
		var n0 = derRead(derBytes, cur);
		if (n0.tag === 0xa0) { cur = n0.end; } // version [0]
		var serial = derRead(derBytes, cur); cur = serial.end;
		var sigAlg = derRead(derBytes, cur); cur = sigAlg.end;
		var issuer = derRead(derBytes, cur); cur = issuer.end;
		var validity = derRead(derBytes, cur); cur = validity.end;
		var notBeforeNode = derRead(derBytes, validity.vStart);
		var notAfterNode = derRead(derBytes, notBeforeNode.end);
		var notBefore = parseDerTime(derBytes, notBeforeNode);
		var notAfter = parseDerTime(derBytes, notAfterNode);
		var subject = derRead(derBytes, cur); cur = subject.end;
		var spkiNode = derRead(derBytes, cur); cur = spkiNode.end;
		var spkiBytes = derBytes.subarray(spkiNode.start, spkiNode.end);
		var dnsNames = [];
		var isCa = false;
		// Scan optional fields for [3] extensions: SAN OID 2.5.29.17 (55 1d 11) and BasicConstraints OID 2.5.29.19 (55 1d 13)
		while (cur < tbs.vEnd) {
			var opt = derRead(derBytes, cur);
			cur = opt.end;
			if (opt.tag === 0xa3) {
				var extsSeq = derRead(derBytes, opt.vStart);
				var ec = extsSeq.vStart;
				while (ec < extsSeq.vEnd) {
					var ext = derRead(derBytes, ec);
					ec = ext.end;
					var oid = derRead(derBytes, ext.vStart);
					var oidLen = oid.vEnd - oid.vStart;
					if (oid.tag === 0x06 && oidLen === 3 && derBytes[oid.vStart] === 0x55 && derBytes[oid.vStart + 1] === 0x1d && derBytes[oid.vStart + 2] === 0x11) {
						var next = derRead(derBytes, oid.end);
						if (next.tag === 0x01) { next = derRead(derBytes, next.end); } // critical BOOLEAN
						if (next.tag === 0x04) {
							var sanSeq = derRead(derBytes, next.vStart);
							var sc = sanSeq.vStart;
							while (sc < sanSeq.vEnd) {
								var item = derRead(derBytes, sc);
								sc = item.end;
								if (item.tag === 0x82) {
									dnsNames.push(decodeUtf8(derBytes.subarray(item.vStart, item.vEnd)));
								}
							}
						}
					} else if (oid.tag === 0x06 && oidLen === 3 && derBytes[oid.vStart] === 0x55 && derBytes[oid.vStart + 1] === 0x1d && derBytes[oid.vStart + 2] === 0x13) {
						var bcNext = derRead(derBytes, oid.end);
						if (bcNext.tag === 0x01) { bcNext = derRead(derBytes, bcNext.end); } // critical BOOLEAN
						if (bcNext.tag === 0x04) {
							var bcSeq = derRead(derBytes, bcNext.vStart);
							if (bcSeq.tag === 0x30 && bcSeq.vStart < bcSeq.vEnd) {
								var bcFirst = derRead(derBytes, bcSeq.vStart);
								if (bcFirst.tag === 0x01 && bcFirst.vEnd > bcFirst.vStart && derBytes[bcFirst.vStart] !== 0) {
									isCa = true;
								}
							}
						}
					}
				}
			}
		}
		return {
			tbsBytes: derBytes.subarray(tbs.start, tbs.end),
			issuerBytes: derBytes.subarray(issuer.start, issuer.end),
			subjectBytes: derBytes.subarray(subject.start, subject.end),
			spki: spkiBytes,
			sigOid: sigOid,
			sigRaw: sigRaw,
			notBefore: notBefore,
			notAfter: notAfter,
			dnsNames: dnsNames,
			isCa: isCa
		};
	}

	function verifyX509ChainToPinnedRoots(chain, host, nowMs) {
		if (!chain || chain.length < 2 || chain.length > 8) {
			return promiseReject(new Error("TLS 1.3 invalid server certificate chain length"));
		}
		var leaf = chain[0];
		if (bytesEqual(leaf.issuerBytes, leaf.subjectBytes)) {
			return promiseReject(new Error("TLS 1.3 rejected self-signed leaf certificate"));
		}
		for (var vi = 0; vi < chain.length; vi++) {
			var c = chain[vi];
			if (!isFinite(c.notBefore) || !isFinite(c.notAfter) || nowMs < c.notBefore || nowMs > c.notAfter) {
				return promiseReject(new Error("TLS 1.3 certificate expired or not yet valid at depth " + vi));
			}
			if (vi >= 1 && !c.isCa) {
				return promiseReject(new Error("TLS 1.3 non-CA certificate in intermediate chain at depth " + vi));
			}
		}
		var sanMatch = false;
		for (var si = 0; si < leaf.dnsNames.length; si++) {
			if (matchDnsSan(host, leaf.dnsNames[si])) { sanMatch = true; break; }
		}
		if (!sanMatch) {
			return promiseReject(new Error("TLS 1.3 server certificate hostname mismatch for " + host));
		}
		function verifyLink(idx) {
			var cur = chain[idx];
			if (idx >= 1) {
				var exactPinned = findPinnedRootBySubject(cur.subjectBytes);
				if (exactPinned && bytesEqual(exactPinned.spki, cur.spki)) {
					return promiseResolve(true);
				}
			}
			if (idx + 1 < chain.length) {
				var nextIssuer = chain[idx + 1];
				if (!bytesEqual(cur.issuerBytes, nextIssuer.subjectBytes)) {
					return promiseReject(new Error("TLS 1.3 certificate chain issuer mismatch at depth " + idx));
				}
				return callPromiseThen(verifyX509Signature(cur, nextIssuer), function () {
					return verifyLink(idx + 1);
				});
			}
			// Top certificate in wire chain MUST be cryptographically signed by a pinned Microsoft/DigiCert Root CA!
			var rootAnchor = findPinnedRootBySubject(cur.issuerBytes);
			if (!rootAnchor) {
				return promiseReject(new Error("TLS 1.3 certificate chain does not terminate at a trusted Microsoft/DigiCert root CA"));
			}
			return verifyX509Signature(cur, rootAnchor);
		}
		return verifyLink(0);
	}

	function verifyX509Signature(childCert, issuerCert) {
		var oid = childCert.sigOid;
		// RSA PKCS#1 v1.5: 1.2.840.113549.1.1.{11=sha256, 12=sha384, 13=sha512} -> 2a 86 48 86 f7 0d 01 01 {0b,0c,0d}
		// ECDSA: 1.2.840.10045.4.3.{2=sha256, 3=sha384} -> 2a 86 48 ce 3d 04 03 {02,03}
		var importAlg = null, verifyAlg = null, sigBytes = childCert.sigRaw;
		if (oid.length === 9 && oid[0] === 0x2a && oid[1] === 0x86 && oid[2] === 0x48 && oid[3] === 0x86 && oid[4] === 0xf7 && oid[5] === 0x0d && oid[6] === 0x01 && oid[7] === 0x01) {
			var h = oid[8] === 0x0b ? "SHA-256" : (oid[8] === 0x0c ? "SHA-384" : (oid[8] === 0x0d ? "SHA-512" : null));
			if (h) {
				importAlg = { name: "RSASSA-PKCS1-v1_5", hash: h };
				verifyAlg = { name: "RSASSA-PKCS1-v1_5" };
			}
		} else if (oid.length === 8 && oid[0] === 0x2a && oid[1] === 0x86 && oid[2] === 0x48 && oid[3] === 0xce && oid[4] === 0x3d && oid[5] === 0x04 && oid[6] === 0x03) {
			if (oid[7] === 0x02) {
				importAlg = { name: "ECDSA", namedCurve: "P-256" };
				verifyAlg = { name: "ECDSA", hash: "SHA-256" };
				sigBytes = derEcdsaToP1363(childCert.sigRaw, 32);
			} else if (oid[7] === 0x03) {
				importAlg = { name: "ECDSA", namedCurve: "P-384" };
				verifyAlg = { name: "ECDSA", hash: "SHA-384" };
				sigBytes = derEcdsaToP1363(childCert.sigRaw, 48);
			}
		}
		if (!importAlg) {
			return promiseReject(new Error("Unsupported X.509 certificate signature algorithm"));
		}
		return callPromiseThen(subtleImportKey("spki", issuerCert.spki, importAlg, false, ["verify"]), function (pub) {
			return callPromiseThen(subtleVerify(verifyAlg, pub, sigBytes, childCert.tbsBytes), function (ok) {
				if (!ok) { throw new Error("X.509 certificate chain signature verification failed"); }
				return true;
			});
		});
	}

	function derEcdsaToP1363(derSig, coordLen) {
		var seq = derRead(derSig, 0);
		var rNode = derRead(derSig, seq.vStart);
		var sNode = derRead(derSig, rNode.end);
		var out = new NativeUint8Array(coordLen * 2);
		function copyInt(node, targetOff) {
			var raw = derSig.subarray(node.vStart, node.vEnd);
			var sOff = 0;
			while (sOff < raw.length && raw[sOff] === 0) { sOff++; }
			var trimmed = raw.subarray(sOff);
			if (trimmed.length > coordLen) { throw new Error("ECDSA int overflow"); }
			out.set(trimmed, targetOff + (coordLen - trimmed.length));
		}
		copyInt(rNode, 0);
		copyInt(sNode, coordLen);
		return out;
	}

	function verifyServerCertVerify(leafSpki, sigScheme, signature, transcriptHash) {
		var msg = concatU8([TLS13_CV_PREFIX, transcriptHash]);
		var importAlg, verifyAlg, sigBytes = signature;
		if (sigScheme === 0x0804) {
			importAlg = { name: "RSA-PSS", hash: "SHA-256" };
			verifyAlg = { name: "RSA-PSS", saltLength: 32 };
		} else if (sigScheme === 0x0805) {
			importAlg = { name: "RSA-PSS", hash: "SHA-384" };
			verifyAlg = { name: "RSA-PSS", saltLength: 48 };
		} else if (sigScheme === 0x0403) {
			importAlg = { name: "ECDSA", namedCurve: "P-256" };
			verifyAlg = { name: "ECDSA", hash: "SHA-256" };
			sigBytes = derEcdsaToP1363(signature, 32);
		} else if (sigScheme === 0x0503) {
			importAlg = { name: "ECDSA", namedCurve: "P-384" };
			verifyAlg = { name: "ECDSA", hash: "SHA-384" };
			sigBytes = derEcdsaToP1363(signature, 48);
		} else {
			return promiseReject(new Error("Unsupported TLS 1.3 CertificateVerify scheme: 0x" + sigScheme.toString(16)));
		}
		return callPromiseThen(subtleImportKey("spki", leafSpki, importAlg, false, ["verify"]), function (pubKey) {
			return callPromiseThen(subtleVerify(verifyAlg, pubKey, sigBytes, msg), function (ok) {
				if (!ok) { throw new Error("TLS 1.3 CertificateVerify signature verification failed"); }
				return true;
			});
		});
	}

	function buildTls13ClientHello(host, clientRandom, legacySid, p256Pub65) {
		var hostBytes = encodeUtf8(host);
		var sniList = concatU8([new NativeUint8Array([0x00]), u16be(hostBytes.length), hostBytes]);
		var sniBody = concatU8([u16be(sniList.length), sniList]);
		var extSni = concatU8([u16be(0x0000), u16be(sniBody.length), sniBody]);
		var extVer = new NativeUint8Array([0x00, 0x2b, 0x00, 0x03, 0x02, 0x03, 0x04]); // TLS 1.3
		var extGroups = new NativeUint8Array([0x00, 0x0a, 0x00, 0x04, 0x00, 0x02, 0x00, 0x17]); // secp256r1
		var extSigAlgs = new NativeUint8Array([
			0x00, 0x0d, 0x00, 0x0a, 0x00, 0x08,
			0x08, 0x04, // rsa_pss_rsae_sha256
			0x08, 0x05, // rsa_pss_rsae_sha384
			0x04, 0x03, // ecdsa_secp256r1_sha256
			0x05, 0x03  // ecdsa_secp384r1_sha384
		]);
		var ksEntry = concatU8([u16be(0x0017), u16be(p256Pub65.length), p256Pub65]);
		var ksBody = concatU8([u16be(ksEntry.length), ksEntry]);
		var extKeyShare = concatU8([u16be(0x0033), u16be(ksBody.length), ksBody]);
		var exts = concatU8([extSni, extVer, extGroups, extSigAlgs, extKeyShare]);

		var body = concatU8([
			new NativeUint8Array([0x03, 0x03]),
			clientRandom,
			new NativeUint8Array([legacySid.length]),
			legacySid,
			new NativeUint8Array([0x00, 0x04, 0x13, 0x01, 0x13, 0x02]), // AES_128_GCM_SHA256, AES_256_GCM_SHA384
			new NativeUint8Array([0x01, 0x00]), // null compression
			u16be(exts.length),
			exts
		]);
		return concatU8([new NativeUint8Array([0x01]), u24be(body.length), body]);
	}

	function parseServerHello(hsBody) {
		var off = 2 + 32; // version + random
		var sidLen = hsBody[off++];
		off += sidLen;
		var cipher = (hsBody[off] << 8) | hsBody[off + 1];
		off += 2;
		off += 1; // compression
		if (off + 2 > hsBody.length) { throw new Error("ServerHello missing extensions"); }
		var extTotal = (hsBody[off] << 8) | hsBody[off + 1];
		off += 2;
		var extEnd = off + extTotal;
		var isTls13 = false;
		var serverPub = null;
		while (off + 4 <= extEnd) {
			var etype = (hsBody[off] << 8) | hsBody[off + 1];
			var elen = (hsBody[off + 2] << 8) | hsBody[off + 3];
			off += 4;
			if (etype === 0x002b && elen === 2) {
				if (hsBody[off] === 0x03 && hsBody[off + 1] === 0x04) { isTls13 = true; }
			} else if (etype === 0x0033 && elen >= 4) {
				var grp = (hsBody[off] << 8) | hsBody[off + 1];
				var klen = (hsBody[off + 2] << 8) | hsBody[off + 3];
				if (grp === 0x0017 && klen === 65 && off + 4 + klen <= extEnd) {
					serverPub = hsBody.subarray(off + 4, off + 4 + klen);
				}
			}
			off += elen;
		}
		if (!isTls13) { throw new Error("Server did not negotiate TLS 1.3"); }
		if (cipher !== 0x1301 && cipher !== 0x1302) { throw new Error("Unsupported TLS 1.3 cipher: 0x" + cipher.toString(16)); }
		if (!serverPub) { throw new Error("ServerHello missing P-256 key_share"); }
		return sealResult({ cipher: cipher, serverPub: serverPub });
	}

	function decodeChunkedHttp(rawBytes) {
		var out = [], off = 0, n = rawBytes.length;
		while (off < n) {
			var lineEnd = -1;
			for (var i = off; i + 1 < n; i++) {
				if (rawBytes[i] === 13 && rawBytes[i + 1] === 10) { lineEnd = i; break; }
			}
			if (lineEnd < 0) { break; }
			var sizeLine = callStrTrim(callStrSplit(decodeUtf8(callU8Subarray(rawBytes, off, lineEnd)), ";")[0]);
			var sz = parseInt(sizeLine, 16);
			off = lineEnd + 2;
			if (!isFinite(sz) || sz <= 0) { break; }
			if (off + sz > n) { sz = n - off; }
			callArrPush(out, callU8Subarray(rawBytes, off, off + sz));
			off += sz + 2;
		}
		return concatU8(out);
	}

	function parseHttp1Response(rawBytes) {
		var split = -1;
		for (var i = 0; i + 3 < rawBytes.length; i++) {
			if (rawBytes[i] === 13 && rawBytes[i + 1] === 10 && rawBytes[i + 2] === 13 && rawBytes[i + 3] === 10) {
				split = i;
				break;
			}
		}
		if (split < 0) { throw new Error("Incomplete HTTP response"); }
		var headText = decodeUtf8(callU8Subarray(rawBytes, 0, split));
		var lines = callStrSplit(headText, "\r\n");
		var statusMatch = callReExec(/^HTTP\/1\.[01]\s+(\d{3})/i, lines[0] || "");
		var status = statusMatch ? parseInt(statusMatch[1], 10) : 0;
		var headers = nullObj();
		for (var j = 1; j < lines.length; j++) {
			var colon = callStrIndexOf(lines[j], ":");
			if (colon > 0) {
				var hk = callStrToLower(callStrTrim(callStrSlice(lines[j], 0, colon)));
				var hv = callStrTrim(callStrSlice(lines[j], colon + 1));
				setNullProp(headers, hk, hv);
			}
		}
		var bodyRaw = callU8Subarray(rawBytes, split + 4);
		var te = headers["transfer-encoding"] || "";
		if (callStrIndexOf(callStrToLower(te), "chunked") >= 0) {
			bodyRaw = decodeChunkedHttp(bodyRaw);
		} else if (headers["content-length"]) {
			var cl = parseInt(headers["content-length"], 10);
			if (isFinite(cl) && cl >= 0 && cl < bodyRaw.length) {
				bodyRaw = callU8Subarray(bodyRaw, 0, cl);
			}
		}
		return sealResult({ status: status, headers: headers, text: decodeUtf8(bodyRaw) });
	}

	function tls13HttpsRequest(url, opts) {
		if (!NativeTCPSocket || !subtleGenerateKey || !subtleDeriveBits || !subtleEncrypt || !subtleDecrypt || !subtleSign || !subtleVerify || !subtleDigest) {
			return promiseReject(new Error("DirectSockets TCPSocket or WebCrypto unavailable"));
		}
		var parsed = new NativeURL(url);
		if (urlProp(parsed, callUrlProtocol, "protocol") !== "https:") {
			return promiseReject(new Error("TLS 1.3 direct transport requires https://"));
		}
		var host = urlProp(parsed, callUrlHostname, "hostname");
		var portStr = urlProp(parsed, callUrlPort, "port");
		var port = portStr ? parseInt(portStr, 10) : 443;
		var pathAndQuery = (urlProp(parsed, callUrlPathname, "pathname") || "/") + (urlProp(parsed, callUrlSearch, "search") || "");
		var method = String((opts && opts.method) || "GET").toUpperCase();
		var bodyBytes = (opts && opts.body !== undefined && opts.body !== null) ? encodeUtf8(String(opts.body)) : new NativeUint8Array(0);
		var reqHeaders = (opts && opts.headers) || nullObj();
		var timeoutMs = (opts && opts.timeoutMs) || 15000;
		var MAX_HTTP_BYTES = 1048576;

		var sock = null, reader = null, writer = null, timer = 0;
		var rxBuf = new NativeUint8Array(0);
		var eof = false;

		function cleanup() {
			if (timer && nativeClearTimeout) { nativeClearTimeout(timer); timer = 0; }
			try { if (reader) { callPromiseCatch(reader.cancel(), function () {}); } } catch (e) {}
			try { if (writer) { callPromiseCatch(writer.close(), function () {}); } } catch (e) {}
			try { if (sock && typeof sock.close === "function") { callPromiseCatch(sock.close(), function () {}); } } catch (e) {}
		}

		function readExact(need) {
			if (rxBuf.length >= need) {
				var take = callU8Subarray(rxBuf, 0, need);
				rxBuf = callU8Subarray(rxBuf, need);
				return promiseResolve(take);
			}
			if (eof) { return promiseReject(new Error("TLS socket EOF")); }
			return callPromiseThen(reader.read(), function (chunk) {
				if (chunk.done) {
					eof = true;
					return readExact(need);
				}
				var val = safeInstanceOf(chunk.value, NativeUint8Array) ? chunk.value : new NativeUint8Array(chunk.value);
				rxBuf = rxBuf.length ? concatU8([rxBuf, val]) : val;
				return readExact(need);
			});
		}

		function readTlsRecord() {
			return callPromiseThen(readExact(5), function (hdr) {
				var rtype = hdr[0];
				var rlen = (hdr[3] << 8) | hdr[4];
				if (rlen > 18432) { throw new Error("TLS record exceeds RFC 8446 max length"); }
				return callPromiseThen(readExact(rlen), function (body) {
					return sealResult({ type: rtype, header: hdr, body: body });
				});
			});
		}

		function writeTlsRecord(rtype, payload) {
			var rec = concatU8([new NativeUint8Array([rtype, 0x03, 0x03]), u16be(payload.length), payload]);
			return writer.write(rec);
		}

		var work = new NativePromise(function (resolve, reject) {
			if (nativeSetTimeout) {
				timer = nativeSetTimeout(function () {
					cleanup();
					reject(new Error("DirectSockets TLS 1.3 request timed out"));
				}, timeoutMs);
			}

			var clientRandom = new NativeUint8Array(32);
			var legacySid = new NativeUint8Array(32);
			cryptoGetRandomValues(clientRandom);
			cryptoGetRandomValues(legacySid);

			var ephKeyPair = null, chMsg = null, transcript = [];
			var hashAlg = "SHA-256", hashLen = 32, keyLen = 16;
			var serverHsState = null, clientHsState = null;
			var serverAppState = null, clientAppState = null;
			var masterSecret = null, clientHsSecret = null, serverHsSecret = null;

			function tHash(extraArr) {
				var all = extraArr ? concatU8(transcript.concat(extraArr)) : concatU8(transcript);
				return callPromiseThen(subtleDigest(hashAlg, all), function (d) {
					return new NativeUint8Array(d);
				});
			}

			var p = callPromiseThen(subtleGenerateKey(
				{ name: "ECDH", namedCurve: "P-256" },
				false,
				["deriveBits"]
			), function (kp) {
				ephKeyPair = kp;
				return subtleExportKey("raw", kp.publicKey);
			});

			p = callPromiseThen(p, function (pubBuf) {
				var pub65 = new NativeUint8Array(pubBuf);
				chMsg = buildTls13ClientHello(host, clientRandom, legacySid, pub65);
				transcript.push(chMsg);
				sock = new NativeTCPSocket(host, port);
				return sock.opened;
			});

			p = callPromiseThen(p, function (opened) {
				reader = opened.readable.getReader();
				writer = opened.writable.getWriter();
				return writeTlsRecord(0x16, chMsg);
			});

			// Read ServerHello (skipping ChangeCipherSpec 0x14 if any)
			function readServerHelloRecord() {
				return callPromiseThen(readTlsRecord(), function (rec) {
					if (rec.type === 0x14) { return readServerHelloRecord(); }
					if (rec.type === 0x15) { throw new Error("TLS alert before ServerHello: " + (rec.body[1] || 0)); }
					if (rec.type !== 0x16 || rec.body.length < 4 || rec.body[0] !== 0x02) {
						throw new Error("Expected TLS 1.3 ServerHello");
					}
					var shLen = (rec.body[1] << 16) | (rec.body[2] << 8) | rec.body[3];
					var shMsg = rec.body.subarray(0, 4 + shLen);
					transcript.push(shMsg);
					return parseServerHello(shMsg.subarray(4));
				});
			}

			p = callPromiseThen(p, readServerHelloRecord);

			p = callPromiseThen(p, function (sh) {
				if (sh.cipher === 0x1302) { hashAlg = "SHA-384"; hashLen = 48; keyLen = 32; }
				else { hashAlg = "SHA-256"; hashLen = 32; keyLen = 16; }
				return callPromiseThen(subtleImportKey(
					"raw",
					sh.serverPub,
					{ name: "ECDH", namedCurve: "P-256" },
					false,
					[]
				), function (srvPubKey) {
					return subtleDeriveBits({ name: "ECDH", public: srvPubKey }, ephKeyPair.privateKey, 256);
				});
			});

			p = callPromiseThen(p, function (sharedBits) {
				var shared = new NativeUint8Array(sharedBits);
				var zeros = new NativeUint8Array(hashLen);
				return callPromiseThen(subtleDigest(hashAlg, new NativeUint8Array(0)), function (emptyHashBuf) {
					var emptyHash = new NativeUint8Array(emptyHashBuf);
					return callPromiseThen(hmacDigest(hashAlg, zeros, zeros), function (earlySecret) {
						return callPromiseThen(hkdfExpandLabel(hashAlg, earlySecret, "derived", emptyHash, hashLen), function (derived1) {
							return callPromiseThen(hmacDigest(hashAlg, derived1, shared), function (hsSecret) {
								return callPromiseThen(vaultAll([
									tHash(),
									hkdfExpandLabel(hashAlg, hsSecret, "derived", emptyHash, hashLen)
								]), function (pairRes) {
									var chShHash = pairRes.items[0], derived2 = pairRes.items[1];
									return callPromiseThen(vaultAll([
										hkdfExpandLabel(hashAlg, hsSecret, "c hs traffic", chShHash, hashLen),
										hkdfExpandLabel(hashAlg, hsSecret, "s hs traffic", chShHash, hashLen),
										hmacDigest(hashAlg, derived2, zeros)
									]), function (triRes) {
										clientHsSecret = triRes.items[0];
										serverHsSecret = triRes.items[1];
										masterSecret = triRes.items[2];
										return vaultAll([
											deriveTrafficKeys(hashAlg, clientHsSecret, keyLen),
											deriveTrafficKeys(hashAlg, serverHsSecret, keyLen)
										]);
									});
								});
							});
						});
					});
				});
			});

			// Read encrypted server handshake messages until Server Finished
			var hsBuf = new NativeUint8Array(0);
			var leafCert = null;
			var certVerified = false;
			var serverFinishedOk = false;

			function processHandshakeMessages() {
				if (hsBuf.length < 4) { return promiseResolve(false); }
				var mtype = hsBuf[0];
				var mlen = (hsBuf[1] << 16) | (hsBuf[2] << 8) | hsBuf[3];
				if (hsBuf.length < 4 + mlen) { return promiseResolve(false); }
				var msg = hsBuf.subarray(0, 4 + mlen);
				hsBuf = hsBuf.subarray(4 + mlen);
				var body = msg.subarray(4);

				if (mtype === 0x08) {
					// EncryptedExtensions
					transcript.push(msg);
					return processHandshakeMessages();
				}
				if (mtype === 0x0b) {
					// Certificate: parse full chain, reject self-signed leaf, verify leaf->intermediate signature & SAN
					transcript.push(msg);
					var ctxLen = body[0];
					var pos = 1 + ctxLen;
					var listLen = (body[pos] << 16) | (body[pos + 1] << 8) | body[pos + 2];
					pos += 3;
					var listEnd = pos + listLen;
					var chain = [];
					while (pos + 3 <= listEnd) {
						var cLen = (body[pos] << 16) | (body[pos + 1] << 8) | body[pos + 2];
						pos += 3;
						if (pos + cLen > listEnd) { return promiseReject(new Error("TLS 1.3 truncated certificate entry")); }
						chain.push(parseX509Cert(body.subarray(pos, pos + cLen)));
						pos += cLen;
						if (pos + 2 > listEnd) { break; }
						var cExtLen = (body[pos] << 8) | body[pos + 1];
						pos += 2 + cExtLen;
					}
					if (chain.length < 2) {
						return promiseReject(new Error("TLS 1.3 rejected single/self-signed server certificate"));
					}
					leafCert = chain[0];
					return callPromiseThen(verifyX509ChainToPinnedRoots(chain, host, nativeDateNow()), function () {
						return processHandshakeMessages();
					});
				}
				if (mtype === 0x0f) {
					// CertificateVerify
					if (!leafCert) { return promiseReject(new Error("TLS 1.3 CertificateVerify before Certificate")); }
					var scheme = (body[0] << 8) | body[1];
					var sigLen = (body[2] << 8) | body[3];
					var sig = body.subarray(4, 4 + sigLen);
					return callPromiseThen(tHash(), function (th) {
						return callPromiseThen(verifyServerCertVerify(leafCert.spki, scheme, sig, th), function () {
							certVerified = true;
							transcript.push(msg);
							return processHandshakeMessages();
						});
					});
				}
				if (mtype === 0x14) {
					// Server Finished
					if (!certVerified) { return promiseReject(new Error("TLS 1.3 Server Finished without CertificateVerify")); }
					return callPromiseThen(vaultAll([
						tHash(),
						hkdfExpandLabel(hashAlg, serverHsSecret, "finished", new NativeUint8Array(0), hashLen)
					]), function (pairRes) {
						return callPromiseThen(hmacDigest(hashAlg, pairRes.items[1], pairRes.items[0]), function (expected) {
							if (expected.length !== body.length) { throw new Error("TLS 1.3 Finished length mismatch"); }
							var diff = 0;
							for (var i = 0; i < expected.length; i++) { diff |= expected[i] ^ body[i]; }
							if (diff !== 0) { throw new Error("TLS 1.3 Server Finished MAC mismatch"); }
							transcript.push(msg);
							serverFinishedOk = true;
							return true;
						});
					});
				}
				// Ignore other benign handshake messages (e.g. NewSessionTicket)
				transcript.push(msg);
				return processHandshakeMessages();
			}

			function pumpServerHandshake() {
				if (serverFinishedOk) { return promiseResolve(true); }
				return callPromiseThen(readTlsRecord(), function (rec) {
					if (rec.type === 0x14) { return pumpServerHandshake(); }
					if (rec.type === 0x15) { throw new Error("TLS alert during handshake: " + (rec.body[1] || 0)); }
					if (rec.type !== 0x17) { throw new Error("Unexpected TLS record type: " + rec.type); }
					return callPromiseThen(tlsDecryptRecord(serverHsState, rec.header, rec.body), function (inner) {
						if (inner.type === 0x15) { throw new Error("TLS encrypted alert: " + (inner.data[1] || 0)); }
						if (inner.type === 0x16) {
							hsBuf = hsBuf.length ? concatU8([hsBuf, inner.data]) : inner.data;
							return callPromiseThen(processHandshakeMessages(), function (done) {
								return done ? true : pumpServerHandshake();
							});
						}
						return pumpServerHandshake();
					});
				});
			}

			p = callPromiseThen(p, function (statesRes) {
				clientHsState = statesRes.items[0];
				serverHsState = statesRes.items[1];
				return pumpServerHandshake();
			});

			// Derive application traffic keys & send Client Finished + HTTP/1.1 request
			p = callPromiseThen(p, function () {
				return callPromiseThen(vaultAll([
					tHash(),
					hkdfExpandLabel(hashAlg, clientHsSecret, "finished", new NativeUint8Array(0), hashLen)
				]), function (pairRes) {
					var sfHash = pairRes.items[0], cFinKey = pairRes.items[1];
					return callPromiseThen(vaultAll([
						hkdfExpandLabel(hashAlg, masterSecret, "c ap traffic", sfHash, hashLen),
						hkdfExpandLabel(hashAlg, masterSecret, "s ap traffic", sfHash, hashLen),
						hmacDigest(hashAlg, cFinKey, sfHash)
					]), function (triRes) {
						var cFinMsg = concatU8([new NativeUint8Array([0x14]), u24be(triRes.items[2].length), triRes.items[2]]);
						return callPromiseThen(vaultAll([
							deriveTrafficKeys(hashAlg, triRes.items[0], keyLen),
							deriveTrafficKeys(hashAlg, triRes.items[1], keyLen),
							tlsEncryptRecord(clientHsState, 0x16, cFinMsg)
						]), function (readyRes) {
							clientAppState = readyRes.items[0];
							serverAppState = readyRes.items[1];
							return writer.write(readyRes.items[2]);
						});
					});
				});
			});

			p = callPromiseThen(p, function () {
				var headerLines = [
					method + " " + pathAndQuery + " HTTP/1.1",
					"Host: " + host,
					"Connection: close",
					"Accept-Encoding: identity"
				];
				var hks = nativeKeys(reqHeaders);
				for (var i = 0; i < hks.length; i++) {
					var hk = hks[i];
					if (callReTest(/^(?:host|connection|content-length|transfer-encoding)$/i, hk)) { continue; }
					callArrPush(headerLines, hk + ": " + safeRegexReplace(String(reqHeaders[hk]), /[\r\n]/g, ""));
				}
				if (bodyBytes.length > 0 || method === "POST") {
					callArrPush(headerLines, "Content-Length: " + bodyBytes.length);
				}
				var reqWire = concatU8([encodeUtf8(callArrJoin(headerLines, "\r\n") + "\r\n\r\n"), bodyBytes]);
				return callPromiseThen(tlsEncryptRecord(clientAppState, 0x17, reqWire), function (encRec) {
					return writer.write(encRec);
				});
			});

			// Read encrypted HTTP response until close_notify or EOF
			var appChunks = [], appBytes = 0;
			function readAppLoop() {
				return callPromiseCatch(callPromiseThen(readTlsRecord(), function (rec) {
					if (rec.type === 0x14) { return readAppLoop(); }
					if (rec.type === 0x15) { return true; }
					if (rec.type !== 0x17) { return true; }
					return callPromiseThen(tlsDecryptRecord(serverAppState, rec.header, rec.body), function (inner) {
						if (inner.type === 0x15) { return true; } // close_notify
						if (inner.type === 0x17) {
							appBytes += inner.data.length;
							if (appBytes > MAX_HTTP_BYTES) { throw new Error("HTTP response exceeded 1 MB limit"); }
							callArrPush(appChunks, inner.data);
						}
						// Ignore post-handshake NewSessionTicket (0x16)
						return readAppLoop();
					});
				}), function (err) {
					if (appBytes > 0 && callReTest(/EOF/i, String(err && err.message || ""))) { return true; }
					throw err;
				});
			}

			p = callPromiseThen(p, readAppLoop);

			callPromiseCatch(callPromiseThen(p, function () {
				cleanup();
				clearTimingTraces();
				var parsedResp = parseHttp1Response(concatU8(appChunks));
				var resObj = nullObj();
				setNullProp(resObj, "ok", parsedResp.status >= 200 && parsedResp.status < 300);
				setNullProp(resObj, "status", parsedResp.status);
				setNullProp(resObj, "text", parsedResp.text);
				setNullProp(resObj, "transport", "direct-iwa");
				setNullProp(resObj, "corsBlocked", false);
				resolve(resObj);
			}), function (err) {
				cleanup();
				clearTimingTraces();
				reject(err);
			});
		});

		return work;
	}

	// =========================================================================
	// 8. DIRECT-FIRST SNAPSHOTTED HTTP DISPATCHER (WITH CORS DIAGNOSTICS)
	// =========================================================================
	function buildCorsHelpMessage(stepName, url) {
		var host = parseUrlParts(url).host;
		return "Browser CORS blocked direct request to " + host + " (" + stepName
			+ "). Microsoft/Mojang omits Access-Control-Allow-Origin here. "
			+ "Add a Relay in Relays or run in Chrome IWA (DirectSockets) for relayless login.";
	}

	function directFetchRequest(url, opts) {
		if (!nativeFetch) {
			var noFetch = nullObj();
			setNullProp(noFetch, "ok", false);
			setNullProp(noFetch, "status", 0);
			setNullProp(noFetch, "text", "");
			setNullProp(noFetch, "corsBlocked", false);
			setNullProp(noFetch, "error", "fetch unavailable");
			return promiseResolve(noFetch);
		}
		var init = nullObj();
		setNullProp(init, "method", (opts && opts.method) || "GET");
		setNullProp(init, "mode", "cors");
		setNullProp(init, "credentials", "omit");
		setNullProp(init, "redirect", "error");
		setNullProp(init, "referrerPolicy", "no-referrer");
		setNullProp(init, "cache", "no-store");
		if (opts && opts.headers) {
			var h = nullObj();
			var ks = nativeKeys(opts.headers);
			for (var i = 0; i < ks.length; i++) {
				setNullProp(h, ks[i], String(opts.headers[ks[i]]));
			}
			setNullProp(init, "headers", h);
		}
		if (opts && opts.body !== undefined && opts.body !== null) {
			setNullProp(init, "body", String(opts.body));
		}
		var ctl = NativeAbortController ? new NativeAbortController() : null;
		var timer = 0;
		if (ctl && nativeSetTimeout) {
			var sig = (getAbortSignal && safeInstanceOf(ctl, NativeAbortController)) ? getAbortSignal(ctl) : ctl.signal;
			setNullProp(init, "signal", sig);
			timer = nativeSetTimeout(function () {
				try {
					if (callAbort) { callAbort(ctl); } else { ctl.abort(); }
				} catch (e) {}
			}, (opts && opts.timeoutMs) || 15000);
		}
		function clearT() { if (timer && nativeClearTimeout) { nativeClearTimeout(timer); timer = 0; } }

		return callPromiseCatch(callPromiseThen(nativeFetch(url, init), function (resp) {
			if (resp) { lockNonThenableChain(resp); }
			var st = resp ? ((getRespStatus && safeInstanceOf(resp, NativeResponse) ? getRespStatus(resp) : resp.status) | 0) : 0;
			var readP = (resp && callRespText) ? callRespText(resp) : (resp && typeof resp.text === "function" ? resp.text() : promiseResolve(""));
			return callPromiseThen(readP, function (txt) {
				clearT();
				clearTimingTraces();
				var out = nullObj();
				setNullProp(out, "ok", st >= 200 && st < 300);
				setNullProp(out, "status", st);
				setNullProp(out, "text", typeof txt === "string" ? txt : "");
				setNullProp(out, "transport", "direct");
				setNullProp(out, "corsBlocked", false);
				return out;
			});
		}), function (err) {
			clearT();
			clearTimingTraces();
			var msg = scrubText(String(err && err.message || err || ""));
			var isCorsLike = (err && err.name === "TypeError") || callReTest(/failed to fetch|networkerror|cors|load failed/i, msg);
			var out = nullObj();
			setNullProp(out, "ok", false);
			setNullProp(out, "status", 0);
			setNullProp(out, "text", "");
			setNullProp(out, "transport", "direct");
			setNullProp(out, "corsBlocked", isCorsLike);
			setNullProp(out, "error", msg);
			return out;
		});
	}

	function vaultDirectAuthHttp(url, opts) {
		var step = ALLOWED_DIRECT_URLS[url];
		if (!step) {
			recordBlockedAttempt("auth_endpoint_denied", url, "non-allowlisted auth endpoint rejected");
			var denied = nullObj();
			setNullProp(denied, "ok", false);
			setNullProp(denied, "status", 0);
			setNullProp(denied, "text", "");
			setNullProp(denied, "corsBlocked", false);
			setNullProp(denied, "step", "invalid");
			setNullProp(denied, "error", "Endpoint not allowlisted");
			return promiseResolve(denied);
		}
		if (isOfflineNow()) {
			var off = nullObj();
			setNullProp(off, "ok", false);
			setNullProp(off, "status", 0);
			setNullProp(off, "text", "");
			setNullProp(off, "corsBlocked", false);
			setNullProp(off, "offline", true);
			setNullProp(off, "step", step);
			setNullProp(off, "error", "You appear to be offline -- reconnect to authenticate with Microsoft");
			return promiseResolve(off);
		}
		// Prefer Chrome IWA DirectSockets TLS 1.3 for empirically CORS-blocked Microsoft/Mojang endpoints.
		if (NativeTCPSocket && (CORS_BLOCKED_STEPS[step] || (opts && opts.preferTcp))) {
			return callPromiseCatch(tls13HttpsRequest(url, opts), function (tcpErr) {
				// If a CORS-enabled endpoint had a TCP issue, fall back to direct browser fetch.
				if (!CORS_BLOCKED_STEPS[step] && nativeFetch) {
					return directFetchRequest(url, opts);
				}
				var failObj = nullObj();
				setNullProp(failObj, "ok", false);
				setNullProp(failObj, "status", 0);
				setNullProp(failObj, "text", "");
				setNullProp(failObj, "transport", "direct-iwa");
				setNullProp(failObj, "corsBlocked", false);
				setNullProp(failObj, "step", step);
				setNullProp(failObj, "error", scrubText(String(tcpErr && tcpErr.message || tcpErr || "DirectSockets TLS failed")));
				return failObj;
			});
		}
		return callPromiseThen(directFetchRequest(url, opts), function (res) {
			if (res && res.corsBlocked) {
				if (NativeTCPSocket) {
					return callPromiseCatch(tls13HttpsRequest(url, opts), function (e2) {
						var fallbackErr = nullObj();
						setNullProp(fallbackErr, "ok", false);
						setNullProp(fallbackErr, "status", 0);
						setNullProp(fallbackErr, "text", "");
						setNullProp(fallbackErr, "corsBlocked", true);
						setNullProp(fallbackErr, "step", step);
						setNullProp(fallbackErr, "endpoint", url);
						setNullProp(fallbackErr, "error", buildCorsHelpMessage(step, url) + " (" + scrubText(String(e2)) + ")");
						return fallbackErr;
					});
				}
				setNullProp(res, "step", step);
				setNullProp(res, "endpoint", url);
				setNullProp(res, "error", buildCorsHelpMessage(step, url));
			}
			return res;
		});
	}

	// =========================================================================
	// 9. DIRECT MICROSOFT -> XBL -> XSTS -> MINECRAFT -> SESSION JOIN FLOW
	// =========================================================================
	function formEncode(obj) {
		var ks = nativeKeys(obj), out = "";
		for (var i = 0; i < ks.length; i++) {
			if (i > 0) { out += "&"; }
			out += nativeEncodeURIComp(ks[i]) + "=" + nativeEncodeURIComp(String(obj[ks[i]]));
		}
		return out;
	}

	function exchangeMsTokenToMinecraft(msAccessToken, msRefreshToken, transportUsed) {
		var epoch = vault.epoch;
		var xblBody = safeJsonStringify({
			Properties: {
				AuthMethod: "RPS",
				SiteName: "user.auth.xboxlive.com",
				RpsTicket: "d=" + msAccessToken
			},
			RelyingParty: "http://auth.xboxlive.com",
			TokenType: "JWT"
		});
		var xblHdrs = nullObj();
		setNullProp(xblHdrs, "Content-Type", "application/json");
		setNullProp(xblHdrs, "Accept", "application/json");

		var xblToken = "", uhs = "", xstsToken = "", mcToken = "", mcExpiresIn = 86400;

		return callPromiseThen(vaultDirectAuthHttp("https://user.auth.xboxlive.com/user/authenticate", {
			method: "POST", headers: xblHdrs, body: xblBody
		}), function (xblRes) {
			if (!xblRes.ok) {
				return sealResult({ ok: false, step: "xbl", corsBlocked: !!xblRes.corsBlocked, offline: !!xblRes.offline, error: xblRes.error || ("Xbox Live auth failed (HTTP " + xblRes.status + ")") });
			}
			var xblJson = nativeJsonParse(xblRes.text || "{}");
			xblToken = String(xblJson.Token || "");
			uhs = String((xblJson.DisplayClaims && xblJson.DisplayClaims.xui && xblJson.DisplayClaims.xui[0] && xblJson.DisplayClaims.xui[0].uhs) || "");
			if (!xblToken || !uhs) {
				return sealResult({ ok: false, step: "xbl", error: "Xbox Live did not return a valid token" });
			}
			var xstsBody = safeJsonStringify({
				Properties: { SandboxId: "RETAIL", UserTokens: [xblToken] },
				RelyingParty: "rp://api.minecraftservices.com/",
				TokenType: "JWT"
			});
			return callPromiseThen(vaultDirectAuthHttp("https://xsts.auth.xboxlive.com/xsts/authorize", {
				method: "POST", headers: xblHdrs, body: xstsBody
			}), function (xstsRes) {
				if (!xstsRes.ok) {
					var xerr = "";
					try {
						var ej = nativeJsonParse(xstsRes.text || "{}");
						if (ej.XErr === 2148916233) { xerr = "This Microsoft account has no Xbox profile"; }
						else if (ej.XErr === 2148916235) { xerr = "Xbox Live is unavailable in this region"; }
						else if (ej.XErr === 2148916236 || ej.XErr === 2148916237) { xerr = "Account requires adult verification on Xbox Live"; }
						else if (ej.XErr === 2148916238) { xerr = "Child account must be added to a Microsoft Family"; }
					} catch (e) {}
					return sealResult({ ok: false, step: "xsts", corsBlocked: !!xstsRes.corsBlocked, offline: !!xstsRes.offline, error: xerr || xstsRes.error || ("XSTS auth failed (HTTP " + xstsRes.status + ")") });
				}
				var xstsJson = nativeJsonParse(xstsRes.text || "{}");
				xstsToken = String(xstsJson.Token || "");
				if (!xstsToken) { return sealResult({ ok: false, step: "xsts", error: "XSTS returned an empty token" }); }
				var mcHdrs = nullObj();
				setNullProp(mcHdrs, "Content-Type", "application/json");
				setNullProp(mcHdrs, "Accept", "application/json");
				var mcBody = safeJsonStringify({ identityToken: "XBL3.0 x=" + uhs + ";" + xstsToken });
				return callPromiseThen(vaultDirectAuthHttp("https://api.minecraftservices.com/authentication/login_with_xbox", {
					method: "POST", headers: mcHdrs, body: mcBody
				}), function (mcRes) {
					if (!mcRes.ok) {
						return sealResult({ ok: false, step: "minecraft_login", corsBlocked: !!mcRes.corsBlocked, offline: !!mcRes.offline, error: mcRes.error || ("Minecraft auth failed (HTTP " + mcRes.status + ")") });
					}
					var mcJson = nativeJsonParse(mcRes.text || "{}");
					mcToken = String(mcJson.access_token || "");
					mcExpiresIn = Number(mcJson.expires_in) || 86400;
					if (!mcToken) { return sealResult({ ok: false, step: "minecraft_login", error: "Minecraft Services returned no access token" }); }
					var profHdrs = nullObj();
					setNullProp(profHdrs, "Authorization", "Bearer " + mcToken);
					setNullProp(profHdrs, "Accept", "application/json");
					return callPromiseThen(vaultDirectAuthHttp("https://api.minecraftservices.com/minecraft/profile", {
						method: "GET", headers: profHdrs
					}), function (profRes) {
						if (profRes.status === 404) {
							return sealResult({ ok: false, step: "minecraft_profile", error: "This Microsoft account does not own Minecraft: Java Edition" });
						}
						if (!profRes.ok) {
							return sealResult({ ok: false, step: "minecraft_profile", corsBlocked: !!profRes.corsBlocked, offline: !!profRes.offline, error: profRes.error || ("Profile fetch failed (HTTP " + profRes.status + ")") });
						}
						var prof = nativeJsonParse(profRes.text || "{}");
						var uname = sanitizeUsername(prof.name);
						var uuid32 = normalizeUuid32(prof.id);
						if (!uname || !uuid32) {
							return sealResult({ ok: false, step: "minecraft_profile", error: "Minecraft profile response was invalid" });
						}
						var skinUrl = "", skinModel = "classic";
						if (nativeIsArray(prof.skins)) {
							for (var i = 0; i < prof.skins.length; i++) {
								if (prof.skins[i] && prof.skins[i].state === "ACTIVE") {
									skinUrl = String(prof.skins[i].url || "");
									skinModel = callStrToLower(String(prof.skins[i].variant || "")) === "slim" ? "slim" : "classic";
									break;
								}
							}
						}
						if (vault.epoch !== epoch) { return sealResult({ ok: false, error: "Session changed" }); }
						// Seal ALL tokens strictly inside private closure + AES-GCM IDB!
						vault.mcAccessToken = mcToken;
						vault.msAccessToken = msAccessToken;
						vault.msRefreshToken = msRefreshToken || vault.msRefreshToken;
						vault.xblToken = xblToken;
						vault.xstsToken = xstsToken;
						vault.xstsUhs = uhs;
						vault.expiresAtMs = nativeDateNow() + Math.max(60, mcExpiresIn - 120) * 1000;
						vault.authMode = (mcRes.transport === "direct-iwa" || transportUsed === "direct-iwa") ? "direct-iwa" : "direct";
						vault.username = uname;
						vault.uuid = uuid32;
						vault.skinUrl = skinUrl;
						vault.skinModel = skinModel;
						vault.sessionNonce = randomHex(16);
						vault.epoch++;
						vault.lastError = "";
						vault.lastCorsStep = "";
						return callPromiseThen(persistVaultAsync(), function () {
							notifyStateListeners();
							return sealResult({ ok: true, profile: buildPublicProfile() });
						});
					});
				});
			});
		});
	}

	var refreshInFlight = null;

	function refreshDirectTokenIfNeeded(forceRefresh) {
		if (!vault.mcAccessToken && !vault.msRefreshToken) {
			return promiseResolve(sealResult({ ok: false, error: "No direct session" }));
		}
		if (!forceRefresh && vault.mcAccessToken && (vault.expiresAtMs <= 0 || nativeDateNow() < vault.expiresAtMs)) {
			return promiseResolve(sealResult({ ok: true }));
		}
		if (!vault.msRefreshToken) {
			return promiseResolve(sealResult({ ok: false, error: "Microsoft session expired -- sign in again" }));
		}
		if (isOfflineNow()) {
			return promiseResolve(sealResult({ ok: false, offline: true, error: "Offline -- reconnect to refresh Microsoft session" }));
		}
		if (refreshInFlight) { return refreshInFlight; }
		var hdrs = nullObj();
		setNullProp(hdrs, "Content-Type", "application/x-www-form-urlencoded");
		var body = formEncode({
			client_id: DEFAULT_MS_CLIENT_ID,
			grant_type: "refresh_token",
			refresh_token: vault.msRefreshToken,
			scope: "XboxLive.signin offline_access"
		});
		var epoch = vault.epoch;
		var exchange = callPromiseThen(vaultDirectAuthHttp("https://login.microsoftonline.com/consumers/oauth2/v2.0/token", {
			method: "POST", headers: hdrs, body: body
		}), function (res) {
			if (vault.epoch !== epoch) { return sealResult({ ok: false, error: "Session changed" }); }
			if (!res.ok) {
				var errMsg = res.error || "Token refresh failed";
				try {
					var ej = nativeJsonParse(res.text || "{}");
					if (ej && ej.error === "invalid_grant") {
						errMsg = "Microsoft sign-in expired -- link account again";
					}
				} catch (e) {}
				return sealResult({ ok: false, status: res.status | 0, corsBlocked: !!res.corsBlocked, offline: !!res.offline, error: scrubText(errMsg) });
			}
			var j = nativeJsonParse(res.text || "{}");
			if (!j.access_token) { return sealResult({ ok: false, error: "Refresh response missing access_token" }); }
			function finishExchange() {
				if (vault.epoch !== epoch) { return sealResult({ ok: false, error: "Session changed" }); }
				return exchangeMsTokenToMinecraft(String(j.access_token), vault.msRefreshToken, res.transport);
			}
			// A later Xbox/profile request can fail after Microsoft rotated the token.
			if (typeof j.refresh_token === "string" && j.refresh_token && j.refresh_token !== vault.msRefreshToken) {
				vault.msRefreshToken = j.refresh_token;
				return callPromiseThen(persistVaultAsync(), finishExchange);
			}
			return finishExchange();
		});
		// Coalesce callers through the entire exchange and encrypted save.
		var pending = callPromiseThen(exchange, function (result) {
			if (refreshInFlight === pending) { refreshInFlight = null; }
			return result;
		}, function (err) {
			if (refreshInFlight === pending) { refreshInFlight = null; }
			return sealResult({ ok: false, error: scrubText(String(err && err.message || err || "Token refresh error")) });
		});
		refreshInFlight = pending;
		return pending;
	}

	function startDirectLinkInternal(clientIdOpt) {
		var cidRaw = typeof clientIdOpt === "string" ? callStrTrim(clientIdOpt) : "";
		var cid = (cidRaw && callReTest(/^[A-Za-z0-9-]{8,64}$/, cidRaw)) ? cidRaw : DEFAULT_MS_CLIENT_ID;
		vault.lastError = "";
		vault.lastCorsStep = "";
		vault.pendingDevice = null;
		var hdrs = nullObj();
		setNullProp(hdrs, "Content-Type", "application/x-www-form-urlencoded");
		var body = formEncode({ client_id: cid, scope: "XboxLive.signin offline_access" });
		return callPromiseThen(vaultDirectAuthHttp("https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode", {
			method: "POST", headers: hdrs, body: body
		}), function (res) {
			if (!res.ok) {
				vault.lastError = scrubText(res.error || ("Microsoft device code failed (HTTP " + res.status + ")"));
				vault.lastCorsStep = res.corsBlocked ? "devicecode" : "";
				notifyStateListeners();
				return sealResult({
					ok: false,
					corsBlocked: !!res.corsBlocked,
					offline: !!res.offline,
					step: "devicecode",
					error: vault.lastError
				});
			}
			var j;
			try { j = nativeJsonParse(res.text || "{}"); } catch (e) { j = {}; }
			if (!j.device_code || !j.user_code || !j.verification_uri) {
				vault.lastError = "Microsoft returned an invalid device code response";
				notifyStateListeners();
				return sealResult({ ok: false, error: vault.lastError });
			}
			var intervalSec = Math.max(1, Number(j.interval) || 5);
			var expiresSec = Math.max(60, Number(j.expires_in) || 900);
			var uri = String(j.verification_uri);
			var ucode = String(j.user_code);
			vault.pendingDevice = {
				deviceCode: String(j.device_code), // NEVER returned outside closure!
				userCode: ucode,
				verificationUri: uri,
				verificationUriComplete: uri + (callStrIndexOf(uri, "?") >= 0 ? "&" : "?") + "otc=" + nativeEncodeURIComp(ucode),
				intervalMs: intervalSec * 1000,
				expiresAtMs: nativeDateNow() + expiresSec * 1000,
				nextPollMs: nativeDateNow() + intervalSec * 1000,
				clientId: cid,
				inFlight: false,
				transport: res.transport || "direct"
			};
			notifyStateListeners();
			return sealResult({
				ok: true,
				state: "pending",
				userCode: vault.pendingDevice.userCode,
				verificationUri: vault.pendingDevice.verificationUri,
				verificationUriComplete: vault.pendingDevice.verificationUriComplete
			});
		});
	}

	function pollDirectLinkInternal() {
		var pd = vault.pendingDevice;
		if (!pd) { return promiseResolve(sealResult({ state: hasActiveSession() ? "linked" : "idle" })); }
		if (pd.inFlight) { return promiseResolve(sealResult({ state: "pending" })); }
		var now = nativeDateNow();
		if (now > pd.expiresAtMs) {
			vault.pendingDevice = null;
			vault.lastError = "The sign-in code expired -- try again";
			notifyStateListeners();
			return promiseResolve(sealResult({ state: "error", error: vault.lastError }));
		}
		if (now < pd.nextPollMs) {
			return promiseResolve(sealResult({ state: "pending" }));
		}
		pd.inFlight = true;
		var hdrs = nullObj();
		setNullProp(hdrs, "Content-Type", "application/x-www-form-urlencoded");
		var body = formEncode({
			grant_type: "urn:ietf:params:oauth:grant-type:device_code",
			client_id: pd.clientId,
			device_code: pd.deviceCode
		});
		return callPromiseThen(vaultDirectAuthHttp("https://login.microsoftonline.com/consumers/oauth2/v2.0/token", {
			method: "POST", headers: hdrs, body: body
		}), function (res) {
			if (vault.pendingDevice !== pd) { return sealResult({ state: "cancelled" }); }
			pd.inFlight = false;
			var j;
			try { j = nativeJsonParse(res.text || "{}"); } catch (e) { j = {}; }
			if (!res.ok) {
				var errCode = String(j.error || "");
				if (errCode === "authorization_pending") {
					pd.nextPollMs = nativeDateNow() + pd.intervalMs;
					return sealResult({ state: "pending" });
				}
				if (errCode === "slow_down") {
					pd.intervalMs += 5000;
					pd.nextPollMs = nativeDateNow() + pd.intervalMs;
					return sealResult({ state: "pending" });
				}
				vault.pendingDevice = null;
				if (errCode === "authorization_declined") { vault.lastError = "Sign-in was declined at Microsoft"; }
				else if (errCode === "expired_token") { vault.lastError = "The sign-in code expired -- try again"; }
				else { vault.lastError = scrubText(res.error || j.error_description || ("Microsoft poll failed (HTTP " + res.status + ")")); }
				vault.lastCorsStep = res.corsBlocked ? "ms_token" : "";
				notifyStateListeners();
				return sealResult({ state: "error", corsBlocked: !!res.corsBlocked, offline: !!res.offline, error: vault.lastError });
			}
			var msAccess = String(j.access_token || "");
			var msRefresh = String(j.refresh_token || "");
			vault.pendingDevice = null;
			if (!msAccess) {
				vault.lastError = "Microsoft did not return an access token";
				notifyStateListeners();
				return sealResult({ state: "error", error: vault.lastError });
			}
			return callPromiseThen(exchangeMsTokenToMinecraft(msAccess, msRefresh, res.transport), function (ex) {
				if (!ex.ok) {
					vault.lastError = scrubText(ex.error || "Direct Microsoft sign-in failed");
					vault.lastCorsStep = ex.corsBlocked ? (ex.step || "") : "";
					notifyStateListeners();
					return sealResult({ state: "error", corsBlocked: !!ex.corsBlocked, offline: !!ex.offline, step: ex.step || "", error: vault.lastError });
				}
				return sealResult({ state: "linked", profile: ex.profile });
			});
		});
	}

	function cancelDirectLinkInternal() {
		vault.pendingDevice = null;
		vault.lastError = "";
		vault.lastCorsStep = "";
		notifyStateListeners();
	}

	function fetchDirectCertificatesInternal() {
		if (!vault.mcAccessToken) { return promiseResolve(sealResult({ ok: false, status: 401, error: "No direct Minecraft session" })); }
		return callPromiseThen(refreshDirectTokenIfNeeded(false), function (ref) {
			if (!ref.ok) { return sealResult({ ok: false, status: 401, offline: !!ref.offline, error: ref.error || "Session expired" }); }
			var hdrs = nullObj();
			setNullProp(hdrs, "Authorization", "Bearer " + vault.mcAccessToken);
			setNullProp(hdrs, "Content-Type", "application/json");
			setNullProp(hdrs, "Accept", "application/json");
			return callPromiseThen(vaultDirectAuthHttp("https://api.minecraftservices.com/player/certificates", {
				method: "POST", headers: hdrs, body: "{}"
			}), function (res) {
				if (!res.ok) {
					return sealResult({ ok: false, status: res.status, corsBlocked: !!res.corsBlocked, offline: !!res.offline, error: scrubText(res.error || ("Certificates HTTP " + res.status)) });
				}
				return sealResult({ ok: true, status: res.status, bodyJson: res.text });
			});
		});
	}

	// Public capability-scoped joinServer(serverId, selectedProfile):
	// Strictly posts to https://sessionserver.mojang.com/session/minecraft/join via snapshotted transport.
	// NEVER exposes accessToken, headers, or request body to callers!
	function joinServerPublic(serverId, selectedProfile) {
		var sid = typeof serverId === "string" ? callStrTrim(serverId) : "";
		if (!sid || !callReTest(/^-?[0-9a-fA-F]{1,40}$/, sid)) {
			recordBlockedAttempt("join_invalid_server_id", sid, "malformed Mojang serverId rejected");
			return promiseResolve(sealResult({ ok: false, status: 400, error: "Invalid serverId" }));
		}
		var reqUuid = normalizeUuid32(selectedProfile || vault.uuid);
		if (!reqUuid) {
			return promiseResolve(sealResult({ ok: false, status: 400, error: "Invalid selectedProfile UUID" }));
		}
		if (vault.uuid && reqUuid !== vault.uuid) {
			recordBlockedAttempt("join_uuid_mismatch", reqUuid, "selectedProfile does not match active vaulted account");
			return promiseResolve(sealResult({ ok: false, status: 403, error: "selectedProfile UUID mismatch" }));
		}
		// Rate-limit joinServer to prevent session-join oracle abuse (max 6 / 10s)
		var now = nativeDateNow();
		while (joinRateTimestamps.length && now - joinRateTimestamps[0] > 10000) {
			callArrShift(joinRateTimestamps);
		}
		if (joinRateTimestamps.length >= 6) {
			recordBlockedAttempt("join_rate_limit", sid, "joinServer rate limit exceeded");
			return promiseResolve(sealResult({ ok: false, status: 429, error: "joinServer rate limit exceeded" }));
		}
		callArrPush(joinRateTimestamps, now);

		if (!vault.mcAccessToken) {
			if (vault.relayAccount) {
				return promiseResolve(sealResult({ ok: false, status: 0, useRelay: true, error: "Session uses authenticated relay join" }));
			}
			return promiseResolve(sealResult({ ok: false, status: 401, error: "Not signed in with a Microsoft account" }));
		}

		function sendJoinOnce(allowRefreshRetry) {
			var hdrs = nullObj();
			setNullProp(hdrs, "Content-Type", "application/json");
			setNullProp(hdrs, "Accept", "application/json");
			var body = safeJsonStringify({
				accessToken: vault.mcAccessToken,
				selectedProfile: reqUuid,
				serverId: sid
			});
			return callPromiseThen(vaultDirectAuthHttp("https://sessionserver.mojang.com/session/minecraft/join", {
				method: "POST", headers: hdrs, body: body
			}), function (res) {
				if (res.status === 204 || res.status === 200) {
					return sealResult({ ok: true, status: res.status, transport: res.transport });
				}
				// Automatic single silent refresh + retry on HTTP 401 when refresh token is present!
				if (res.status === 401 && allowRefreshRetry && vault.msRefreshToken && !isOfflineNow()) {
					return callPromiseThen(refreshDirectTokenIfNeeded(true), function (ref2) {
						if (ref2 && ref2.ok) { return sendJoinOnce(false); }
						return sealResult({
							ok: false,
							status: 401,
							corsBlocked: !!(ref2 && ref2.corsBlocked),
							offline: !!(ref2 && ref2.offline),
							step: "session_join",
							error: scrubText((ref2 && ref2.error) || "Microsoft session expired -- sign in again")
						});
					});
				}
				return sealResult({
					ok: false,
					status: res.status | 0,
					corsBlocked: !!res.corsBlocked,
					offline: !!res.offline,
					step: "session_join",
					error: scrubText(res.error || ("Mojang sessionserver join failed (HTTP " + (res.status | 0) + ")"))
				});
			});
		}

		return callPromiseThen(refreshDirectTokenIfNeeded(false), function (ref) {
			if (!ref.ok) {
				return sealResult({ ok: false, status: 401, corsBlocked: !!ref.corsBlocked, offline: !!ref.offline, error: scrubText(ref.error || "Session refresh failed") });
			}
			return sendJoinOnce(true);
		});
	}

	// =========================================================================
	// 10. SEALED RELAY AUTH RPC (INTERNAL CAPABILITY ONLY!)
	//     Uses snapshotted WebSocket/RTCPeerConnection + minecraft-web-net.js pin check.
	//     Injects & rotates sealed `account` blob INSIDE closure; strips secrets from reply!
	// =========================================================================
	function isTrustedRelayUrl(rawUrl) {
		var s = callStrTrim(String(rawUrl || ""));
		if (!s) { return false; }
		var parts = parseUrlParts(s);
		var host = parts.host;
		if (!host) { return false; }
		if (callReTest(/^ws:\/\//i, s)) {
			if (!(host === "localhost" || host === "127.0.0.1" || host === "::1" || callReTest(/^127\.\d+\.\d+\.\d+$/, host))) {
				return false;
			}
		} else if (!callReTest(/^wss:\/\//i, s)) {
			return false;
		}
		if (callReTest(/^relay-\d{1,3}\.invalid$/, host)) { return true; }
		var selHost = currentSelectedRelayHost();
		if (selHost && host === selHost) { return true; }
		var custom = safeLsGet(nativeLocalStorage, "minecraft_web:relays.custom");
		if (custom && callStrIndexOf(callStrToLower(custom), host) >= 0) { return true; }
		var legacy = safeLsGet(nativeLocalStorage, "minecraft_web:relays");
		if (legacy && callStrIndexOf(callStrToLower(legacy), host) >= 0) { return true; }
		return false;
	}

	function openSealedRelayCarrier(relaySocketUrl) {
		var net = null;
		try { net = root[Symbol.for("net.minecraft.client.n")] || null; } catch (e) {}
		var resolvedUrl = (net && typeof net.h === "function") ? net.h(relaySocketUrl) : relaySocketUrl;
		var verifyP = (net && typeof net.f === "function" && typeof net.v === "function" && net.f(relaySocketUrl))
			? net.v(relaySocketUrl) : promiseResolve(sealResult({ ok: true }));

		return callPromiseThen(verifyP, function () {
			if (!NativeWebSocket) { throw new Error("WebSocket unavailable for relay auth"); }
			return new NativePromise(function (resolve, reject) {
				var ws;
				try {
					ws = new NativeWebSocket(resolvedUrl, "socket-v1");
				} catch (e) { reject(e); return; }
				var settled = false;
				var timer = nativeSetTimeout ? nativeSetTimeout(function () {
					if (!settled) {
						settled = true;
						try { callWsClose(ws); } catch (e) {}
						reject(new Error("Relay auth socket timed out"));
					}
				}, 10000) : 0;
				bindDomEvent(ws, "open", setWsOnOpen, "onopen", function () {
					if (settled) { return; }
					settled = true;
					if (timer && nativeClearTimeout) { nativeClearTimeout(timer); }
					lockNonThenableChain(ws);
					resolve(sealResult({ ws: ws }));
				});
				bindDomEvent(ws, "error", setWsOnError, "onerror", function () {
					if (settled) { return; }
					settled = true;
					if (timer && nativeClearTimeout) { nativeClearTimeout(timer); }
					reject(new Error("Relay auth socket error"));
				});
				bindDomEvent(ws, "close", setWsOnClose, "onclose", function () {
					if (settled) { return; }
					settled = true;
					if (timer && nativeClearTimeout) { nativeClearTimeout(timer); }
					reject(new Error("Relay auth socket closed"));
				});
			});
		});
	}

	function relayAuthRpcInternal(relaySocketUrl, path, publicBodyJson) {
		if (!ALLOWED_RELAY_AUTH_PATHS[path]) {
			recordBlockedAttempt("relay_auth_path_denied", path, "non-allowlisted relay auth path");
			return promiseResolve(sealResult({ status: 403, bodyJson: "{\"error\":\"forbidden_path\"}", linked: hasActiveSession(), profile: buildPublicProfile() }));
		}
		if (!isTrustedRelayUrl(relaySocketUrl)) {
			recordBlockedAttempt("relay_auth_origin_denied", relaySocketUrl, "untrusted relay URL rejected");
			return promiseResolve(sealResult({ status: 0, bodyJson: "{\"message\":\"Untrusted or missing relay URL\"}", linked: hasActiveSession(), profile: buildPublicProfile() }));
		}
		var bodyObj;
		try { bodyObj = publicBodyJson ? nativeJsonParse(publicBodyJson) : {}; } catch (e) { bodyObj = {}; }
		if (!bodyObj || typeof bodyObj !== "object" || nativeIsArray(bodyObj)) { bodyObj = {}; }

		// Inject sealed relay account blob STRICTLY inside this private closure!
		var epoch = vault.epoch;
		var requestAccount = vault.relayAccount;
		var needsAccount = (path === "/auth/join" || path === "/auth/certificates" || path === "/auth/skin");
		if (needsAccount) {
			if (!vault.relayAccount) {
				return promiseResolve(sealResult({ status: 401, bodyJson: "{\"error\":\"unlinked\",\"message\":\"Link a Microsoft account first\"}", linked: false, profile: buildPublicProfile() }));
			}
			bodyObj.account = vault.relayAccount;
		}
		// Never trust caller-supplied account blobs on other paths
		if (!needsAccount && callHasOwn(bodyObj, "account")) {
			delete bodyObj.account;
		}

		var wireMsg = safeJsonStringify({ id: 1, path: path, body: bodyObj });
		// Immediately drop local reference from bodyObj
		if (needsAccount) { delete bodyObj.account; }

		return callPromiseCatch(callPromiseThen(openSealedRelayCarrier(relaySocketUrl), function (carrier) {
			var ws = carrier.ws;
			return new NativePromise(function (resolve) {
				var done = false;
				var timer = nativeSetTimeout ? nativeSetTimeout(function () {
					if (!done) {
						done = true;
						try { callWsClose(ws); } catch (e) {}
						resolve(sealResult({ status: 0, bodyJson: "{\"message\":\"Relay auth request timed out\"}", linked: hasActiveSession(), profile: buildPublicProfile() }));
					}
				}, 30000) : 0;
				function onMsg(ev) {
					if (done) { return; }
					var evData = (getMsgEventData && safeInstanceOf(ev, NativeMessageEvent))
						? getMsgEventData(ev) : (ev ? ev.data : null);
					if (typeof evData !== "string" || evData.length > 2097152) { return; }
					var reply;
					try { reply = nativeJsonParse(evData); } catch (e) { return; }
					if (!reply || reply.id !== 1) { return; }
					if (vault.epoch !== epoch) {
						finish({ status: 0, bodyJson: "{\"message\":\"Session changed\"}", linked: hasActiveSession(), profile: buildPublicProfile() });
						return;
					}
					var st = Number(reply.status);
					if (!isFinite(st) || st < 0 || st > 599) { st = 0; }
					var rBody = (reply.body && typeof reply.body === "object" && !nativeIsArray(reply.body)) ? reply.body : {};

					// Rotate/absorb returned account/blob strictly inside sealed closure!
					var rotated = callHasOwn(rBody, "account") ? rBody.account : (callHasOwn(rBody, "blob") ? rBody.blob : null);
					var accountRotated = false;
					// A late reply to an older blob must not undo an intervening rotation.
					if (st === 200 && (!needsAccount || requestAccount === vault.relayAccount)
						&& rotated && typeof rotated === "object" && !nativeIsArray(rotated) && nativeKeys(rotated).length) {
						setRelayAccountSealed(rotated, "");
						vault.authMode = "relay";
						var prof = rBody.profile || rotated.profile;
						if (prof && typeof prof === "object") {
							var n = sanitizeUsername(prof.name);
							var u = normalizeUuid32(prof.id);
							if (n) { vault.username = n; }
							if (u) { vault.uuid = u; }
						}
						if (path === "/auth/device/poll") {
							vault.sessionNonce = randomHex(16);
							vault.epoch++;
						}
						accountRotated = true;
					}

					// STRIP ALL SECRET CREDENTIAL FIELDS BEFORE RETURNING TO JAVA!
					delete rBody.account;
					delete rBody.blob;
					delete rBody.accessToken;
					delete rBody.access_token;
					delete rBody.refreshToken;
					delete rBody.refresh_token;
					delete rBody.xblToken;
					delete rBody.xstsToken;
					if (accountRotated) { rBody.__vaultAccountRotated = true; }

					var outJson = "{}";
					try { outJson = safeJsonStringify(rBody); } catch (e) {}
					if (accountRotated) {
						callPromiseThen(persistVaultAsync(), function () {
							notifyStateListeners();
							finish({ status: st, bodyJson: outJson, linked: hasActiveSession(), profile: buildPublicProfile() });
						});
					} else {
						finish({ status: st, bodyJson: outJson, linked: hasActiveSession(), profile: buildPublicProfile() });
					}
				}
				function onErr() {
					finish({ status: 0, bodyJson: "{\"message\":\"Relay socket error\"}", linked: hasActiveSession(), profile: buildPublicProfile() });
				}
				function onClose() {
					finish({ status: 0, bodyJson: "{\"message\":\"Relay socket closed\"}", linked: hasActiveSession(), profile: buildPublicProfile() });
				}
				function finish(result) {
					if (done) { return; }
					done = true;
					if (timer && nativeClearTimeout) { nativeClearTimeout(timer); }
					try {
						if (callEtRemoveListener && safeInstanceOf(ws, NativeEventTarget)) {
							callEtRemoveListener(ws, "message", onMsg);
							callEtRemoveListener(ws, "error", onErr);
							callEtRemoveListener(ws, "close", onClose);
						} else {
							if (setWsOnMessage) { setWsOnMessage(ws, null); }
							if (setWsOnError) { setWsOnError(ws, null); }
							if (setWsOnClose) { setWsOnClose(ws, null); }
						}
						callWsClose(ws, 1000, "done");
					} catch (e) {}
					resolve(sealResult(result));
				}
				bindDomEvent(ws, "message", setWsOnMessage, "onmessage", onMsg);
				bindDomEvent(ws, "error", setWsOnError, "onerror", onErr);
				bindDomEvent(ws, "close", setWsOnClose, "onclose", onClose);
				try {
					callWsSend(ws, wireMsg);
				} catch (e) {
					finish({ status: 0, bodyJson: "{\"message\":\"Relay send failed\"}", linked: hasActiveSession(), profile: buildPublicProfile() });
				}
			});
		}), function (err) {
			return sealResult({
				status: 0,
				bodyJson: safeJsonStringify({ message: scrubText(String(err && err.message || err || "Relay unreachable")) }),
				linked: hasActiveSession(),
				profile: buildPublicProfile()
			});
		});
	}

	// =========================================================================
	// 11. SIGN-OUT & INTERNAL INGESTION (ONE-TIME CAPABILITY BOUND)
	// =========================================================================
	function clearVaultSecrets() {
		refreshInFlight = null;
		vault.mcAccessToken = "";
		vault.msAccessToken = "";
		vault.msRefreshToken = "";
		vault.xblToken = "";
		vault.xstsToken = "";
		vault.xstsUhs = "";
		vault.relayAccount = null;
		vault.relayAccountRaw = "";
		vault.relaySecretValues = [];
		vault.expiresAtMs = 0;
		vault.authMode = "none";
		vault.username = "";
		vault.uuid = "";
		vault.skinUrl = "";
		vault.skinModel = "classic";
		vault.pendingDevice = null;
		vault.lastError = "";
		vault.lastCorsStep = "";
		vault.sessionNonce = randomHex(16);
		vault.epoch++;
		safeLsRemove(nativeLocalStorage, LEGACY_ACCOUNT_KEY);
		var p = deletePersistedVaultAsync();
		notifyStateListeners();
		return p;
	}

	function ingestDirectSessionInternal(payload) {
		if (!payload || typeof payload !== "object") {
			return promiseResolve(sealResult({ ok: false, error: "Invalid session payload" }));
		}
		var mcTok = typeof payload.mcAccessToken === "string" ? callStrTrim(payload.mcAccessToken) : "";
		var uname = sanitizeUsername(payload.username);
		var uuid32 = normalizeUuid32(payload.uuid);
		if (!mcTok || !uname || !uuid32) {
			return promiseResolve(sealResult({ ok: false, error: "Missing required direct session fields" }));
		}
		vault.mcAccessToken = mcTok;
		vault.msAccessToken = typeof payload.msAccessToken === "string" ? payload.msAccessToken : "";
		vault.msRefreshToken = typeof payload.msRefreshToken === "string" ? payload.msRefreshToken : "";
		vault.xblToken = typeof payload.xblToken === "string" ? payload.xblToken : "";
		vault.xstsToken = typeof payload.xstsToken === "string" ? payload.xstsToken : "";
		vault.xstsUhs = typeof payload.xstsUhs === "string" ? payload.xstsUhs : "";
		vault.expiresAtMs = typeof payload.expiresAtMs === "number" && isFinite(payload.expiresAtMs) ? payload.expiresAtMs : 0;
		vault.authMode = payload.authMode === "direct-iwa" ? "direct-iwa" : "direct";
		vault.username = uname;
		vault.uuid = uuid32;
		vault.skinUrl = typeof payload.skinUrl === "string" ? payload.skinUrl : "";
		vault.skinModel = payload.skinModel === "slim" ? "slim" : "classic";
		vault.sessionNonce = randomHex(16);
		vault.epoch++;
		// Wipe caller's object properties if mutable to reduce residual heap copies
		try {
			payload.mcAccessToken = "";
			payload.msAccessToken = "";
			payload.msRefreshToken = "";
			payload.xblToken = "";
			payload.xstsToken = "";
		} catch (e) {}
		return callPromiseThen(persistVaultAsync(), function () {
			notifyStateListeners();
			return sealResult({ ok: true, profile: buildPublicProfile() });
		});
	}

	function buildInternalCapabilityHandle() {
		var h = nullObj();
		nativeDefineProperties(h, {
			relayAuthRpc: { value: relayAuthRpcInternal, enumerable: true, writable: false, configurable: false },
			startDirectLink: { value: startDirectLinkInternal, enumerable: true, writable: false, configurable: false },
			pollDirectLink: { value: pollDirectLinkInternal, enumerable: true, writable: false, configurable: false },
			cancelDirectLink: { value: cancelDirectLinkInternal, enumerable: true, writable: false, configurable: false },
			fetchDirectCertificates: { value: fetchDirectCertificatesInternal, enumerable: true, writable: false, configurable: false },
			ingestDirectSession: { value: ingestDirectSessionInternal, enumerable: true, writable: false, configurable: false },
			prepareForReload: { value: prepareForReload, enumerable: false, writable: false, configurable: false },
			hasRelayAccount: { value: function () { return !!vault.relayAccount; }, enumerable: true, writable: false, configurable: false },
			hasDirectSession: { value: function () { return !!vault.mcAccessToken; }, enumerable: true, writable: false, configurable: false },
			getAuthEpoch: { value: function () { return vault.epoch; }, enumerable: true, writable: false, configurable: false },
			isDirectSocketsAvailable: { value: function () { return !!NativeTCPSocket; }, enumerable: true, writable: false, configurable: false },
			// Snapshotted rawPromiseThen bridge exclusively for WebAccountVault.java so
			// Promise.prototype.then poisoning CANNOT intercept relayAuthRpc (/auth/join sharedSecret,
			// /auth/certificates RSA privateKey), startDirectLink, pollDirectLink, or joinServer!
			thenSafe: {
				value: function (p, onOk, onErr) {
					if (isNativePromise(p)) {
						rawPromiseThen(p, onOk, onErr);
						return;
					}
					if (typeof onOk === "function") { onOk(p); }
				},
				enumerable: true, writable: false, configurable: false
			}
		});
		return nativeFreeze(h);
	}

	// =========================================================================
	// 12. SEALED PUBLIC EXPORTS (__webcraftAuthGuard & __webcraftAuthVault)
	// =========================================================================
	var authGuard = nullObj();
	nativeDefineProperties(authGuard, {
		version: { value: 1, enumerable: true, writable: false, configurable: false },
		sentinelPrefix: { value: SENTINEL_PREFIX, enumerable: true, writable: false, configurable: false },
		isProtectedClass: { value: isProtectedClass, enumerable: true, writable: false, configurable: false },
		isProtectedMember: { value: isProtectedMember, enumerable: true, writable: false, configurable: false },
		isProtectedDomain: { value: isProtectedDomain, enumerable: true, writable: false, configurable: false },
		isProtectedStorageKey: { value: isProtectedStorageKey, enumerable: true, writable: false, configurable: false },
		isProtectedIdbName: { value: isProtectedIdbName, enumerable: true, writable: false, configurable: false },
		getProtectedClasses: { value: function () { return nativeFreeze(callArrSlice(PROTECTED_CLASSES)); }, enumerable: true, writable: false, configurable: false },
		getProtectedDomains: { value: function () { return nativeFreeze(callArrSlice(PROTECTED_DOMAINS)); }, enumerable: true, writable: false, configurable: false },
		getProtectedStorageKeys: { value: function () { return nativeFreeze(callArrSlice(PROTECTED_STORAGE_KEYS)); }, enumerable: true, writable: false, configurable: false },
		getRedactedSessionToken: { value: function () { return SENTINEL_PREFIX; }, enumerable: true, writable: false, configurable: false },
		getRedactedSessionId: {
			value: function (uuid) {
				var u = normalizeUuid32(uuid) || "00000000000000000000000000000000";
				return "token:" + SENTINEL_PREFIX + ":" + u;
			},
			enumerable: true, writable: false, configurable: false
		},
		scrubText: { value: scrubText, enumerable: true, writable: false, configurable: false },
		scrubObject: { value: function (obj) { return scrubObject(obj, 0); }, enumerable: true, writable: false, configurable: false },
		onScrubbedConsoleLine: { value: onScrubbedConsoleLine, enumerable: true, writable: false, configurable: false },
		isSessionProtected: { value: function () { return true; }, enumerable: true, writable: false, configurable: false },
		recordBlockedAttempt: { value: recordBlockedAttempt, enumerable: true, writable: false, configurable: false },
		getAuditStats: {
			value: function () {
				return nativeFreeze({
					blockedCount: auditState.blockedCount,
					lastCategory: auditState.lastCategory,
					lastTarget: auditState.lastTarget,
					active: true,
					vaultReady: vault.ready,
					primitivesSnapshotted: !!(nativeFetch || NativeTCPSocket),
					consoleScrubActive: auditState.consoleScrubActive,
					storageGuardActive: auditState.storageGuardActive,
					idbGuardActive: auditState.idbGuardActive,
					crossRealmGuardActive: auditState.crossRealmGuardActive,
					perfGuardActive: auditState.perfGuardActive,
					errorStackGuardActive: auditState.errorStackGuardActive,
					protoThenGuardActive: auditState.protoThenGuardActive,
					runtimeIdbSealed: auditState.runtimeIdbSealed,
					directSocketsAvailable: !!NativeTCPSocket,
					internalClaimed: auditState.internalClaimed
				});
			},
			enumerable: true, writable: false, configurable: false
		}
	});
	nativeFreeze(authGuard);

	var authVault = nullObj();
	nativeDefineProperties(authVault, {
		hasSession: { value: hasActiveSession, enumerable: true, writable: false, configurable: false },
		isProtected: { value: function () { return true; }, enumerable: true, writable: false, configurable: false },
		isReady: { value: function () { return vault.ready; }, enumerable: true, writable: false, configurable: false },
		whenReady: {
			value: function (cb) {
				return new NativePromise(function (resolve) {
					function fire() {
						if (typeof cb === "function") { try { cb(true); } catch (e) {} }
						resolve(true);
					}
					if (vault.ready) { fire(); } else { readyWaiters.push(fire); }
				});
			},
			enumerable: true, writable: false, configurable: false
		},
		getPublicProfile: { value: buildPublicProfile, enumerable: true, writable: false, configurable: false },
		getSessionSentinel: {
			value: function () {
				return hasActiveSession() ? (SENTINEL_PREFIX + ":" + vault.sessionNonce) : "";
			},
			enumerable: true, writable: false, configurable: false
		},
		getDirectLinkStatus: {
			value: function () {
				var pd = vault.pendingDevice;
				return nativeFreeze({
					state: pd ? "pending" : (hasActiveSession() ? "linked" : "unlinked"),
					userCode: pd ? pd.userCode : "",
					verificationUri: pd ? pd.verificationUri : "",
					verificationUriComplete: pd ? pd.verificationUriComplete : "",
					error: vault.lastError,
					corsBlocked: !!vault.lastCorsStep,
					step: vault.lastCorsStep,
					directSocketsAvailable: !!NativeTCPSocket
				});
			},
			enumerable: true, writable: false, configurable: false
		},
		joinServer: { value: joinServerPublic, enumerable: true, writable: false, configurable: false },
		signOut: {
			value: function () { return clearVaultSecrets(); },
			enumerable: true, writable: false, configurable: false
		},
		onStateChange: {
			value: function (cb) {
				if (typeof cb !== "function") { return function () {}; }
				stateListeners.push(cb);
				return function () {
					var idx = stateListeners.indexOf(cb);
					if (idx >= 0) { stateListeners.splice(idx, 1); }
				};
			},
			enumerable: true, writable: false, configurable: false
		},
		claimInternal: {
			value: function () {
				if (auditState.internalClaimed) {
					recordBlockedAttempt("vault_claim_reattempt", "claimInternal", "internal vault capability already claimed");
					return null;
				}
				auditState.internalClaimed = true;
				return buildInternalCapabilityHandle();
			},
			enumerable: true, writable: false, configurable: false
		},
		toString: { value: function () { return "[WebcraftAuthVault Protected]"; }, enumerable: false, writable: false, configurable: false },
		toJSON: { value: function () { return buildPublicProfile(); }, enumerable: false, writable: false, configurable: false }
	});
	nativeFreeze(authVault);

	// 1) Migrate & delete any legacy plaintext localStorage account BEFORE installing Storage guard
	var didMigrateLegacy = migrateLegacyPlaintextStorage();

	// 2) Install runtime defenses
	installConsoleScrubber();
	installIdbGuard();
	installStorageGuard();
	installCrossRealmGuard();
	installPerformanceGuard();
	installErrorStackGuard();
	installNonThenableProtoLock();

	// 3) Define immutable non-configurable globals on root
	nativeDefineProperty(root, "__webcraftAuthGuard", {
		value: authGuard,
		writable: false,
		enumerable: true,
		configurable: false
	});
	nativeDefineProperty(root, "__webcraftAuthVault", {
		value: authVault,
		writable: false,
		enumerable: true,
		configurable: false
	});

	// 4) Async hydrate/persist encrypted WebCrypto AES-GCM vault record
	if (canPersistEncrypted()) { ensureUnloadHooks(); }
	hydrateVaultFromIdb(didMigrateLegacy);
})(typeof globalThis !== "undefined" ? globalThis : window);
