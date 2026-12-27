"use strict";

// minecraft-web by chiikabu (https://github.com/chiikabu)

(function (root, factory) {
  var api = factory();
  if (typeof module !== "undefined" && module.exports) { module.exports = api; }
  if (typeof root !== "undefined") {
    root.__minecraftInstallWebStore = function () {
      if (!root.__minecraftWebStore && typeof root.indexedDB !== "undefined" && root.indexedDB) {
        try { root.__minecraftWebStore = api.idbBackendMulti(root.indexedDB, "minecraft-web", "blobs"); }
        catch (e) { root.__minecraftWebStore = null; }
      }
      return root.__minecraftWebStore || null;
    };
    root.__minecraftIdbBackendMulti = api.idbBackendMulti;
    root.__minecraftInstallOfflineCache = function () {
      if (!root.__minecraftOfflineCache && typeof root.indexedDB !== "undefined" && root.indexedDB) {
        try { root.__minecraftOfflineCache = api.idbBackendMulti(root.indexedDB, "minecraft-offline-cache", "blobs"); }
        catch (e) { root.__minecraftOfflineCache = null; }
      }
      return root.__minecraftOfflineCache || null;
    };
    root.__minecraftFetchThenCache = api.fetchThenCache;
    root.__minecraftPruneStore = api.prune;
    root.__minecraftHasCacheHints = api.hasHints;
    root.__minecraftAddCacheHint = api.addHint;
    root.__minecraftAddCacheHints = api.addHints;
    root.__minecraftRemoveCacheHint = api.removeHint;
    root.__minecraftClearCacheHints = api.clearHints;
    root.__minecraftSetCacheWritesDeferred = api.setWritesDeferred;
    root.__minecraftFlushCacheWrites = api.flushDeferredWrites;
    root.__minecraftHasPendingCacheWrites = api.hasPendingDeferredWrites;
  }
})(typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  function req(r) {
    return new Promise(function (resolve, reject) {
      r.onsuccess = function () { resolve(r.result); };
      r.onerror = function () { reject(r.error); };
    });
  }

  function open(idb, dbName, storeName) {
    return new Promise(function (resolve, reject) {
      var o = idb.open(dbName, 1);
      o.onupgradeneeded = function () {
        var db = o.result;
        if (!db.objectStoreNames.contains(storeName)) { db.createObjectStore(storeName); }
      };
      o.onsuccess = function () { resolve(o.result); };
      o.onerror = function () { reject(o.error); };
    });
  }

  function cachedDb(idb, dbName, storeName) {
    var dbPromise = null;
    function reset() { dbPromise = null; }
    function getDb() {
      if (!dbPromise) {
        dbPromise = open(idb, dbName, storeName).then(function (db) {
          db.onclose = reset;
          db.onversionchange = function () {
            reset();
            try { db.close(); } catch (e) {}
          };
          return db;
        }, function (err) {
          reset();
          throw err;
        });
      }
      return dbPromise;
    }
    return function withDb(fn) {
      return getDb().then(function (db) {
        try {
          return fn(db);
        } catch (e) {
          reset();
          return getDb().then(fn);
        }
      });
    };
  }

  // Chromium IndexedDB stores Blob values >64 KiB out-of-band as raw files (~2x faster reads than inline LevelDB ArrayBuffers),
  // while small <=64 KiB entries avoid per-file blob overhead when stored directly as ArrayBuffer.
  var BLOB_THRESHOLD = 65536;

  function toStorablePayload(bytes) {
    if (bytes === undefined || bytes === null) { return bytes; }
    if (typeof Blob !== "undefined" && bytes instanceof Blob) { return bytes; }
    var useBlob = typeof Blob !== "undefined";
    if (bytes instanceof ArrayBuffer) {
      return (useBlob && bytes.byteLength > BLOB_THRESHOLD) ? new Blob([bytes]) : bytes;
    }
    if (typeof ArrayBuffer !== "undefined" && ArrayBuffer.isView && ArrayBuffer.isView(bytes)) {
      var isSab = typeof SharedArrayBuffer !== "undefined" && bytes.buffer instanceof SharedArrayBuffer;
      if (useBlob && bytes.byteLength > BLOB_THRESHOLD) {
        if (!isSab) {
          return new Blob([bytes]);
        }
        var sabCopy = new Uint8Array(bytes.byteLength);
        sabCopy.set(new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength));
        return new Blob([sabCopy]);
      }
      if (!isSab && bytes.byteOffset === 0 && bytes.byteLength === bytes.buffer.byteLength) {
        return bytes.buffer;
      }
      var tight = new Uint8Array(bytes.byteLength);
      tight.set(new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength));
      return tight.buffer;
    }
    return bytes;
  }

  function unwrapBytes(v) {
    if (v === undefined || v === null) { return null; }
    if (typeof Blob !== "undefined" && v instanceof Blob) {
      return v.arrayBuffer().then(function (b) { return new Uint8Array(b); });
    }
    return v instanceof Uint8Array ? v : new Uint8Array(v);
  }

  function idbBackendMulti(idb, dbName, storeName) {
    var withDb = cachedDb(idb, dbName, storeName);
    var pendingPuts = null;

    function openRwTx(db) {
      try {
        return db.transaction(storeName, "readwrite", { durability: "relaxed" });
      } catch (e) {
        return db.transaction(storeName, "readwrite");
      }
    }

    function flushPuts() {
      var batch = pendingPuts;
      pendingPuts = null;
      if (!batch || !batch.length) { return; }
      withDb(function (db) {
        return new Promise(function (resolve, reject) {
          var tx = openRwTx(db);
          var os = tx.objectStore(storeName);
          for (var i = 0; i < batch.length; i++) {
            os.put(batch[i].payload, batch[i].key);
            batch[i].payload = null;
          }
          tx.oncomplete = function () { resolve(); };
          tx.onerror = function () { reject(tx.error); };
          tx.onabort = function () { reject(tx.error || new Error("IndexedDB transaction aborted")); };
        });
      }).then(function () {
        for (var j = 0; j < batch.length; j++) { batch[j].resolve(); }
      }, function (err) {
        for (var k = 0; k < batch.length; k++) { batch[k].reject(err); }
      });
    }

    function putMany(entries) {
      if (!entries || !entries.length) { return Promise.resolve(); }
      if (pendingPuts) { flushPuts(); }
      var prepared = new Array(entries.length);
      for (var i = 0; i < entries.length; i++) {
        var e = entries[i];
        var k = Array.isArray(e) ? e[0] : e.key;
        var b = Array.isArray(e) ? e[1] : e.bytes;
        prepared[i] = [k, toStorablePayload(b)];
      }
      return withDb(function (db) {
        return new Promise(function (resolve, reject) {
          var tx = openRwTx(db);
          var os = tx.objectStore(storeName);
          for (var j = 0; j < prepared.length; j++) {
            os.put(prepared[j][1], prepared[j][0]);
            prepared[j][1] = null;
          }
          prepared = null;
          tx.oncomplete = function () { resolve(); };
          tx.onerror = function () { reject(tx.error); };
          tx.onabort = function () { reject(tx.error || new Error("IndexedDB transaction aborted")); };
        });
      });
    }

    function delMany(keys) {
      if (!keys || !keys.length) { return Promise.resolve(); }
      if (pendingPuts) { flushPuts(); }
      var list = keys.slice();
      return withDb(function (db) {
        return new Promise(function (resolve, reject) {
          var tx = openRwTx(db);
          var os = tx.objectStore(storeName);
          for (var i = 0; i < list.length; i++) {
            os.delete(list[i]);
          }
          tx.oncomplete = function () { resolve(); };
          tx.onerror = function () { reject(tx.error); };
          tx.onabort = function () { reject(tx.error || new Error("IndexedDB transaction aborted")); };
        });
      });
    }

    return {
      _hintKey: dbName ? (dbName + ".shards_v1") : null,
      get: function (key) {
        return withDb(function (db) {
          var tx = db.transaction(storeName, "readonly");
          return req(tx.objectStore(storeName).get(key)).then(unwrapBytes);
        });
      },
      put: function (key, bytes) {
        var payload = toStorablePayload(bytes);
        return new Promise(function (resolve, reject) {
          if (!pendingPuts) {
            pendingPuts = [];
            Promise.resolve().then(flushPuts);
          }
          pendingPuts.push({ key: key, payload: payload, resolve: resolve, reject: reject });
        });
      },
      putMany: putMany,
      keys: function () {
        return withDb(function (db) {
          var tx = db.transaction(storeName, "readonly");
          return req(tx.objectStore(storeName).getAllKeys()).then(function (ks) {
            return ks || [];
          });
        });
      },
      del: function (key) {
        return delMany([key]);
      },
      delMany: delMany
    };
  }

  var hintCache = Object.create(null);

  function readHints(hintKey) {
    if (!hintKey || typeof localStorage === "undefined" || !localStorage) { return null; }
    if (Object.prototype.hasOwnProperty.call(hintCache, hintKey)) { return hintCache[hintKey]; }
    var raw;
    try { raw = localStorage.getItem(hintKey); } catch (e) { return null; }
    var map = {};
    if (raw) {
      try {
        var parsed = JSON.parse(raw);
        if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) { map = parsed; }
      } catch (e) {}
    }
    hintCache[hintKey] = map;
    return map;
  }

  function writeHints(hintKey, map) {
    if (!hintKey || typeof localStorage === "undefined" || !localStorage) { return; }
    hintCache[hintKey] = map;
    try { localStorage.setItem(hintKey, JSON.stringify(map)); } catch (e) {}
  }

  function addHint(hintKey, key) {
    var h = readHints(hintKey);
    if (h === null || h[key] === 1) { return; }
    h[key] = 1;
    writeHints(hintKey, h);
  }

  function addHints(hintKey, keys) {
    if (!hintKey || !keys || !keys.length) { return; }
    var h = readHints(hintKey);
    if (h === null) { return; }
    var changed = false;
    for (var i = 0; i < keys.length; i++) {
      var k = keys[i];
      if (k && h[k] !== 1) {
        h[k] = 1;
        changed = true;
      }
    }
    if (changed) { writeHints(hintKey, h); }
  }

  function removeHint(hintKey, key) {
    var h = readHints(hintKey);
    if (h === null || !Object.prototype.hasOwnProperty.call(h, key)) { return; }
    delete h[key];
    writeHints(hintKey, h);
  }

  function clearHints(hintKey) {
    if (!hintKey) { return; }
    delete hintCache[hintKey];
    if (typeof localStorage !== "undefined" && localStorage) {
      try { localStorage.removeItem(hintKey); } catch (e) {}
    }
  }

  function pruneHints(hintKey, keepSet) {
    var h = readHints(hintKey);
    if (h === null) { return; }
    var changed = false;
    var keys = Object.keys(h);
    for (var i = 0; i < keys.length; i++) {
      if (!keepSet[keys[i]]) { delete h[keys[i]]; changed = true; }
    }
    if (changed) { writeHints(hintKey, h); }
  }

  var writesDeferred = false;
  var deferredPutQueue = [];
  var deferredDraining = false;
  var deferredDrainPromise = null;

  function flushHintGroups(hintsByKey) {
    var hks = Object.keys(hintsByKey);
    for (var i = 0; i < hks.length; i++) {
      addHints(hks[i], hintsByKey[hks[i]]);
    }
  }

  function drainDeferredPuts() {
    if (deferredDraining) { return deferredDrainPromise || Promise.resolve(); }
    deferredDraining = true;
    function step() {
      if (!deferredPutQueue.length) {
        deferredDraining = false;
        deferredDrainPromise = null;
        return Promise.resolve();
      }
      var batch = deferredPutQueue;
      deferredPutQueue = [];
      var groups = [];
      for (var i = 0; i < batch.length; i++) {
        var it = batch[i];
        var grp = null;
        for (var g = 0; g < groups.length; g++) {
          if (groups[g].store === it.store) { grp = groups[g]; break; }
        }
        if (!grp) {
          grp = { store: it.store, items: [] };
          groups.push(grp);
        }
        grp.items.push(it);
      }
      batch = null;

      var gi = 0;
      function nextGroup() {
        if (gi >= groups.length) {
          return step();
        }
        var group = groups[gi++];
        var items = group.items;
        group.items = null;
        var store = group.store;
        var entries = new Array(items.length);
        var hintsByKey = Object.create(null);
        for (var j = 0; j < items.length; j++) {
          entries[j] = [items[j].key, items[j].bytes];
          if (items[j].hintKey) {
            if (!hintsByKey[items[j].hintKey]) { hintsByKey[items[j].hintKey] = []; }
            hintsByKey[items[j].hintKey].push(items[j].key);
          }
        }
        var fallbackPerItem = function () {
          var okHints = Object.create(null);
          var idx = 0;
          function putNext() {
            if (!items || idx >= items.length) {
              items = null;
              entries = null;
              flushHintGroups(okHints);
              return Promise.resolve();
            }
            var item = items[idx++];
            var b = item.bytes;
            item.bytes = null;
            try {
              return Promise.resolve(store.put(item.key, b)).then(function () {
                if (item.hintKey) {
                  if (!okHints[item.hintKey]) { okHints[item.hintKey] = []; }
                  okHints[item.hintKey].push(item.key);
                }
              }, function () {}).then(putNext, putNext);
            } catch (e) {
              return putNext();
            }
          }
          return putNext();
        };
        if (typeof store.putMany === "function") {
          try {
            return Promise.resolve(store.putMany(entries)).then(function () {
              for (var m = 0; m < items.length; m++) { items[m].bytes = null; }
              items = null;
              entries = null;
              flushHintGroups(hintsByKey);
            }, function () {
              if (items.length > 1) { return fallbackPerItem(); }
              items[0].bytes = null;
              items = null;
              entries = null;
            }).then(nextGroup, nextGroup);
          } catch (e) {
            return fallbackPerItem().then(nextGroup, nextGroup);
          }
        }
        return fallbackPerItem().then(nextGroup, nextGroup);
      }
      return nextGroup();
    }
    deferredDrainPromise = step();
    return deferredDrainPromise;
  }

  function setWritesDeferred(flag) {
    writesDeferred = !!flag;
    if (!writesDeferred && deferredPutQueue.length) {
      drainDeferredPuts();
    }
  }

  function flushDeferredWrites() {
    writesDeferred = false;
    if (deferredPutQueue.length) {
      return drainDeferredPuts();
    }
    return deferredDrainPromise || Promise.resolve();
  }

  function hasPendingDeferredWrites() {
    return deferredPutQueue.length > 0 || deferredDraining;
  }

  var SHA256_RE = /^[0-9a-f]{64}$/i;

  function digestSha256Hex(bytes) {
    try {
      var g = typeof globalThis !== "undefined" ? globalThis : (typeof self !== "undefined" ? self : null);
      var subtle = g && g.crypto && g.crypto.subtle;
      if (!subtle || typeof subtle.digest !== "function" || !bytes) { return Promise.resolve(null); }
      var view = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
      var buf = (view.byteOffset === 0 && view.byteLength === view.buffer.byteLength)
        ? view.buffer
        : view.buffer.slice(view.byteOffset, view.byteOffset + view.byteLength);
      return subtle.digest("SHA-256", buf).then(function (hashBuf) {
        var arr = new Uint8Array(hashBuf);
        var hex = "";
        for (var i = 0; i < arr.length; i++) {
          hex += (arr[i] < 16 ? "0" : "") + arr[i].toString(16);
        }
        return hex;
      }, function () { return null; });
    } catch (e) {
      return Promise.resolve(null);
    }
  }

  function bustUrls(urls) {
    var stamp = String(Date.now());
    var out = new Array(urls.length);
    for (var i = 0; i < urls.length; i++) {
      var u = String(urls[i]);
      out[i] = u + (u.indexOf("?") >= 0 ? "&_cb=" : "?_cb=") + stamp;
    }
    return out;
  }

  function fetchVerified(urls, decompress, cacheMode, expectedSha) {
    return fetchFirst(urls, 0, decompress, cacheMode).then(function (bytes) {
      if (!expectedSha) { return bytes; }
      return digestSha256Hex(bytes).then(function (actual) {
        if (!actual || actual === expectedSha) { return bytes; }
        if (typeof console !== "undefined" && console.warn) {
          console.warn("[minecraft-web] shard SHA-256 mismatch (got " + actual.slice(0, 12) + ", expected " + expectedSha.slice(0, 12) + "); retrying with cache bypass");
        }
        return fetchFirst(bustUrls(urls), 0, decompress, "reload").then(function (freshBytes) {
          return digestSha256Hex(freshBytes).then(function (freshActual) {
            if (freshActual && freshActual !== expectedSha) {
              throw new Error("Shard SHA-256 mismatch for " + expectedSha.slice(0, 12));
            }
            return freshBytes;
          });
        });
      });
    });
  }

  function fetchThenCache(store, key, urls, opts) {
    opts = opts || {};
    var hintKey = (store && store._hintKey) ? store._hintKey : null;
    var hints = hintKey ? readHints(hintKey) : null;
    var expectedSha = (typeof opts.expectedSha256 === "string" && SHA256_RE.test(opts.expectedSha256))
      ? opts.expectedSha256.toLowerCase()
      : null;
    function downloadAndStore() {
      return fetchVerified(urls, !!opts.decompress, opts.cache, expectedSha).then(function (bytes) {
        if (store) {
          var toStore = (opts.snapshot && bytes && typeof bytes.slice === "function") ? bytes.slice() : bytes;
          if (writesDeferred) {
            deferredPutQueue.push({ store: store, key: key, bytes: toStore, hintKey: hintKey });
          } else {
            var doPut = function () {
              var payload = toStore;
              toStore = null;
              try {
                Promise.resolve(store.put(key, payload)).then(function () {
                  if (hintKey) { addHint(hintKey, key); }
                }, function () {});
              } catch (e) {}
            };
            if (typeof setTimeout === "function") { setTimeout(doPut, 60); } else { doPut(); }
          }
        }
        return bytes;
      });
    }
    if (hints !== null && !hints[key]) {
      return downloadAndStore();
    }
    return Promise.resolve(store ? store.get(key) : null)
      .catch(function () { return null; })
      .then(function (cached) {
        if (cached && cached.length) { return cached; }
        if (hintKey) { removeHint(hintKey, key); }
        return downloadAndStore();
      });
  }

  var GATEWAY_TIMEOUT_MS = 12000;

  function fetchFirst(urls, i, decompress, cacheMode) {
    if (!urls || i >= urls.length) { return Promise.reject(new Error("no gateway succeeded")); }
    return fetchOne(urls[i], decompress, cacheMode).catch(function (e) {
      if (i + 1 >= urls.length) { throw e; }
      return fetchFirst(urls, i + 1, decompress, cacheMode);
    });
  }

  function fetchOne(url, decompress, cacheMode) {
    var ctrl = (typeof AbortController !== "undefined") ? new AbortController() : null;
    var timer = ctrl ? setTimeout(function () { ctrl.abort(); }, GATEWAY_TIMEOUT_MS) : null;
    var fetchOpts = undefined;
    if (ctrl || cacheMode) {
      fetchOpts = {};
      if (ctrl) { fetchOpts.signal = ctrl.signal; }
      if (cacheMode) { fetchOpts.cache = cacheMode; }
    }
    return fetch(url, fetchOpts).then(function (res) {
      if (timer) { clearTimeout(timer); timer = null; }
      if (!res.ok) { throw new Error("HTTP " + res.status + " for " + url); }
      if (!decompress) {
        return res.arrayBuffer().then(function (b) { return new Uint8Array(b); });
      }
      if (typeof DecompressionStream === "undefined") { throw new Error("DecompressionStream unavailable"); }
      var stream = res.body.pipeThrough(new DecompressionStream("gzip"));
      return new Response(stream).arrayBuffer().then(function (b) { return new Uint8Array(b); });
    }).catch(function (e) {
      if (timer) { clearTimeout(timer); timer = null; }
      throw e;
    });
  }

  function prune(store, keep) {
    if (!store || !store.keys || (!store.del && !store.delMany)) { return Promise.resolve(); }
    var set = {};
    for (var i = 0; i < keep.length; i++) { set[keep[i]] = true; }
    if (store._hintKey) { pruneHints(store._hintKey, set); }
    return Promise.resolve(store.keys()).then(function (ks) {
      var toDel = [];
      for (var j = 0; j < ks.length; j++) {
        if (!set[ks[j]]) { toDel.push(ks[j]); }
      }
      if (!toDel.length) { return; }
      if (typeof store.delMany === "function") {
        return store.delMany(toDel);
      }
      var dels = [];
      for (var k = 0; k < toDel.length; k++) {
        dels.push(store.del(toDel[k]));
      }
      return Promise.all(dels);
    }).catch(function () {});
  }

  function storeHasHints(store, keys) {
    if (!store || !store._hintKey) { return true; }
    var h = readHints(store._hintKey);
    if (h === null) { return true; }
    for (var i = 0; i < keys.length; i++) {
      if (!h[keys[i]]) { return false; }
    }
    return true;
  }

  function storeAddHint(store, key) {
    if (store && store._hintKey) { addHint(store._hintKey, key); }
  }

  function storeAddHints(store, keys) {
    if (store && store._hintKey) { addHints(store._hintKey, keys); }
  }

  function storeRemoveHint(store, key) {
    if (store && store._hintKey) { removeHint(store._hintKey, key); }
  }

  function storeClearHints(storeOrKey) {
    var hintKey = typeof storeOrKey === "string" ? storeOrKey : (storeOrKey && storeOrKey._hintKey);
    if (hintKey) { clearHints(hintKey); }
  }

  return {
    idbBackendMulti: idbBackendMulti,
    fetchThenCache: fetchThenCache,
    prune: prune,
    hasHints: storeHasHints,
    addHint: storeAddHint,
    addHints: storeAddHints,
    removeHint: storeRemoveHint,
    clearHints: storeClearHints,
    setWritesDeferred: setWritesDeferred,
    flushDeferredWrites: flushDeferredWrites,
    hasPendingDeferredWrites: hasPendingDeferredWrites
  };
});
