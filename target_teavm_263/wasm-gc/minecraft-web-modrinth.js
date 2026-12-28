// minecraft-web by chiikabu (https://github.com/chiikabu)
// Modrinth API v2 & CDN wrapper tunneled end-to-end through the game's WISP Relays
// using RFC 8446 TLS 1.3 (X25519 + TLS_AES_128_GCM_SHA256) + HTTP/1.1 Keep-Alive.
// Zero external dependencies; HTML/XML/SVG offline-bundle safe.

(function () {
	"use strict";

	var G = typeof globalThis !== "undefined" ? globalThis : self;
	var TARGET_VERSION_CONFIG = (function () {
		var configured = null;
		try {
			configured = G && (G.__minecraftWebTargetVersion || G.__webcraftTargetMinecraftVersion);
		} catch (eTarget) {}
		if (configured && typeof configured === "object") { configured = configured.version; }
		var value = String(configured || "26.3").trim();
		if (!/^\d{2,}\.\d+(?:\.\d+)?(?:-(?:rc|pre|snapshot)[-.]?\d+)?$/i.test(value)) { value = "26.3"; }
		var parts = value.split(".");
		var family = parts[0] + "." + parts[1];
		var versions = [value, family];
		if (family === "26.3") {
			versions = ["26.3", "26.3.0", "26.3.1", "26.3.2", "26.3-rc-1", "26.3-rc-2", "26.3-rc-3"];
		} else {
			versions.push(family + ".0");
		}
		var unique = [];
		for (var i = 0; i < versions.length; i++) {
			if (unique.indexOf(versions[i]) < 0) { unique.push(versions[i]); }
		}
		return { version: value, family: family, versions: unique };
	})();
	var TARGET_MINECRAFT_VERSION = TARGET_VERSION_CONFIG.version;
	var TARGET_MINECRAFT_FAMILY = TARGET_VERSION_CONFIG.family;
	var FAST_TARGET_GAME_VERSIONS = TARGET_VERSION_CONFIG.versions;
	var USER_AGENT = "chiikabu/minecraft-web/" + TARGET_MINECRAFT_FAMILY + " (modrinth-relay-client)";
	var MAX_API_BYTES = 12 * 1024 * 1024;
	var MAX_VERSIONS_API_BYTES = 64 * 1024 * 1024;
	var MAX_THUMB_BYTES = 4 * 1024 * 1024;
	var MAX_DOWNLOAD_BYTES = 512 * 1024 * 1024;
	var MAX_MRPACK_DOWNLOAD_BYTES = 512 * 1024 * 1024;
	var IDLE_CONN_MS = 28000;
	var IDLE_CARRIER_MS = 35000;
	var HANDSHAKE_TIMEOUT_MS = 16000;
	var REQUEST_TIMEOUT_MS = 25000;
	var DOWNLOAD_TIMEOUT_MS = 120000;
	var isLowEndHost = (function () {
		try {
			if (typeof window !== "undefined" && typeof window.__minecraftWebWeakGpu === "function" && window.__minecraftWebWeakGpu()) { return true; }
			var nav = typeof navigator !== "undefined" ? navigator : null;
			if (!nav) { return false; }
			if (/\bCrOS\b/i.test(String(nav.userAgent || ""))) { return true; }
			if (typeof nav.deviceMemory === "number" && nav.deviceMemory > 0 && nav.deviceMemory <= 4) { return true; }
			if (typeof nav.hardwareConcurrency === "number" && nav.hardwareConcurrency > 0 && nav.hardwareConcurrency <= 4) { return true; }
		} catch (eLow) {}
		return false;
	})();
	var SEARCH_CACHE_TTL_MS = 90000;
	var SEARCH_CACHE_MAX = isLowEndHost ? 24 : 64;
	var THUMB_CACHE_MAX = isLowEndHost ? 48 : 160;
	var ALLOWED_HOSTS = {
		"api.modrinth.com": 1,
		"cdn.modrinth.com": 1,
		"cdn-raw.modrinth.com": 1
	};
	var ALLOWED_OTA_HOSTS = new Set([
		"chiikabu.moe", "www.chiikabu.moe", "raw.githubusercontent.com",
		"github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com"
	]);
	var ALLOWED_MRPACK_HOSTS = {
		"cdn.modrinth.com": 1,
		"cdn-raw.modrinth.com": 1,
		"github.com": 1,
		"raw.githubusercontent.com": 1,
		"objects.githubusercontent.com": 1,
		"release-assets.githubusercontent.com": 1,
		"gitlab.com": 1,
		"edge.forgecdn.net": 1,
		"mediafilez.forgecdn.net": 1
	};
	var NO_CORS_HOSTS = {
		"github.com": 1,
		"objects.githubusercontent.com": 1,
		"release-assets.githubusercontent.com": 1,
		"codeload.github.com": 1,
		"gitlab.com": 1,
		"edge.forgecdn.net": 1,
		"mediafilez.forgecdn.net": 1
	};

	var textEncoder = typeof TextEncoder === "function" ? new TextEncoder() : null;
	var textDecoder = typeof TextDecoder === "function" ? new TextDecoder("utf-8") : null;

	function strToUtf8(s) {
		if (textEncoder) { return textEncoder.encode(s); }
		var out = [];
		for (var i = 0; i < s.length; i++) {
			var c = s.charCodeAt(i);
			if (c < 0x80) { out.push(c); }
			else if (c < 0x800) { out.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f)); }
			else { out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f)); }
		}
		return new Uint8Array(out);
	}

	function utf8ToStr(u8) {
		if (textDecoder) { return textDecoder.decode(u8); }
		var out = "";
		for (var i = 0; i < u8.length; i++) { out += String.fromCharCode(u8[i]); }
		return out;
	}

	function concatBytes(parts) {
		var total = 0;
		for (var i = 0; i < parts.length; i++) { total += parts[i].length; }
		var out = new Uint8Array(total);
		var off = 0;
		for (var j = 0; j < parts.length; j++) {
			out.set(parts[j], off);
			off += parts[j].length;
		}
		return out;
	}

	function u16be(v) { return new Uint8Array([(v >>> 8) & 0xff, v & 0xff]); }

	function randomBytes(n) {
		var out = new Uint8Array(n);
		if (G.crypto && typeof G.crypto.getRandomValues === "function") {
			G.crypto.getRandomValues(out);
		} else {
			for (var i = 0; i < n; i++) { out[i] = (Math.random() * 256) | 0; }
		}
		return out;
	}

	function ctEqual(a, b) {
		if (!a || !b || a.length !== b.length) { return false; }
		var diff = 0;
		for (var i = 0; i < a.length; i++) { diff |= a[i] ^ b[i]; }
		return diff === 0;
	}

	var SHA256_K = new Uint32Array([
		0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
		0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
		0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
		0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
		0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
		0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
		0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
		0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
	]);
	var SHA256_W = new Uint32Array(64);
	var SHA_TAIL = new Uint8Array(128);

	function sha256(data) {
		var len = data.length;
		var bitLenHi = Math.floor(len / 0x20000000);
		var bitLenLo = (len << 3) >>> 0;
		var fullEnd = len & ~63;
		var rem = len - fullEnd;
		var tailLen = rem < 56 ? 64 : 128;
		var tail = SHA_TAIL;
		var t;
		for (t = 0; t < rem; t++) { tail[t] = data[fullEnd + t]; }
		tail[rem] = 0x80;
		for (t = rem + 1; t < tailLen - 8; t++) { tail[t] = 0; }
		tail[tailLen - 8] = (bitLenHi >>> 24) & 0xff;
		tail[tailLen - 7] = (bitLenHi >>> 16) & 0xff;
		tail[tailLen - 6] = (bitLenHi >>> 8) & 0xff;
		tail[tailLen - 5] = bitLenHi & 0xff;
		tail[tailLen - 4] = (bitLenLo >>> 24) & 0xff;
		tail[tailLen - 3] = (bitLenLo >>> 16) & 0xff;
		tail[tailLen - 2] = (bitLenLo >>> 8) & 0xff;
		tail[tailLen - 1] = bitLenLo & 0xff;

		var h0 = 0x6a09e667, h1 = 0xbb67ae85, h2 = 0x3c6ef372, h3 = 0xa54ff53a;
		var h4 = 0x510e527f, h5 = 0x9b05688c, h6 = 0x1f83d9ab, h7 = 0x5be0cd19;
		var W = SHA256_W;
		var K = SHA256_K;

		var src = data;
		var off = 0;
		var end = fullEnd;
		for (var pass = 0; pass < 2; pass++) {
			for (; off < end; off += 64) {
				for (var i = 0; i < 16; i++) {
					var p = off + (i << 2);
					W[i] = ((src[p] << 24) | (src[p + 1] << 16) | (src[p + 2] << 8) | src[p + 3]) >>> 0;
				}
				for (var j = 16; j < 64; j++) {
					var w15 = W[j - 15], w2 = W[j - 2];
					var s0 = ((w15 >>> 7) | (w15 << 25)) ^ ((w15 >>> 18) | (w15 << 14)) ^ (w15 >>> 3);
					var s1 = ((w2 >>> 17) | (w2 << 15)) ^ ((w2 >>> 19) | (w2 << 13)) ^ (w2 >>> 10);
					W[j] = (W[j - 16] + s0 + W[j - 7] + s1) >>> 0;
				}
				var a = h0, b = h1, c = h2, d = h3, e = h4, f = h5, g = h6, h = h7;
				for (var r = 0; r < 64; r++) {
					var S1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
					var ch = (e & f) ^ ((~e) & g);
					var t1 = (h + S1 + ch + K[r] + W[r]) >>> 0;
					var S0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
					var maj = (a & b) ^ (a & c) ^ (b & c);
					var t2 = (S0 + maj) >>> 0;
					h = g; g = f; f = e; e = (d + t1) >>> 0;
					d = c; c = b; b = a; a = (t1 + t2) >>> 0;
				}
				h0 = (h0 + a) >>> 0; h1 = (h1 + b) >>> 0; h2 = (h2 + c) >>> 0; h3 = (h3 + d) >>> 0;
				h4 = (h4 + e) >>> 0; h5 = (h5 + f) >>> 0; h6 = (h6 + g) >>> 0; h7 = (h7 + h) >>> 0;
			}
			src = tail;
			off = 0;
			end = tailLen;
		}
		var out = new Uint8Array(32);
		var odv = new DataView(out.buffer);
		odv.setUint32(0, h0, false); odv.setUint32(4, h1, false);
		odv.setUint32(8, h2, false); odv.setUint32(12, h3, false);
		odv.setUint32(16, h4, false); odv.setUint32(20, h5, false);
		odv.setUint32(24, h6, false); odv.setUint32(28, h7, false);
		return out;
	}

	function hmacSha256(key, msg) {
		var k = key.length > 64 ? sha256(key) : key;
		var ipad = new Uint8Array(64 + msg.length);
		var opad = new Uint8Array(64 + 32);
		for (var i = 0; i < 64; i++) {
			var kb = i < k.length ? k[i] : 0;
			ipad[i] = kb ^ 0x36;
			opad[i] = kb ^ 0x5c;
		}
		ipad.set(msg, 64);
		opad.set(sha256(ipad), 64);
		return sha256(opad);
	}

	function hkdfExtract(salt, ikm) {
		var s = (salt && salt.length) ? salt : new Uint8Array(32);
		return hmacSha256(s, ikm);
	}

	function hkdfExpandLabel(secret, label, context, length) {
		var fullLabel = strToUtf8("tls13 " + label);
		var ctx = context || new Uint8Array(0);
		var info = new Uint8Array(2 + 1 + fullLabel.length + 1 + ctx.length + 1);
		info[0] = (length >>> 8) & 0xff;
		info[1] = length & 0xff;
		info[2] = fullLabel.length;
		info.set(fullLabel, 3);
		info[3 + fullLabel.length] = ctx.length;
		info.set(ctx, 4 + fullLabel.length);
		info[info.length - 1] = 1; // RFC 5869 counter T(1); all TLS 1.3 labels here are <= 32 bytes
		return hmacSha256(secret, info).subarray(0, length);
	}

	function deriveSecret(secret, label, transcriptHash) {
		return hkdfExpandLabel(secret, label, transcriptHash, 32);
	}

	var SHA1_W = new Int32Array(80);

	function sha1(data) {
		var len = data.length;
		var bitLenHi = Math.floor(len / 0x20000000);
		var bitLenLo = (len << 3) >>> 0;
		var fullEnd = len & ~63;
		var rem = len - fullEnd;
		var tailLen = rem < 56 ? 64 : 128;
		var tail = SHA_TAIL;
		var t;
		for (t = 0; t < rem; t++) { tail[t] = data[fullEnd + t]; }
		tail[rem] = 0x80;
		for (t = rem + 1; t < tailLen - 8; t++) { tail[t] = 0; }
		tail[tailLen - 8] = (bitLenHi >>> 24) & 0xff;
		tail[tailLen - 7] = (bitLenHi >>> 16) & 0xff;
		tail[tailLen - 6] = (bitLenHi >>> 8) & 0xff;
		tail[tailLen - 5] = bitLenHi & 0xff;
		tail[tailLen - 4] = (bitLenLo >>> 24) & 0xff;
		tail[tailLen - 3] = (bitLenLo >>> 16) & 0xff;
		tail[tailLen - 2] = (bitLenLo >>> 8) & 0xff;
		tail[tailLen - 1] = bitLenLo & 0xff;

		var h0 = 0x67452301 | 0, h1 = 0xefcdab89 | 0, h2 = 0x98badcfe | 0, h3 = 0x10325476 | 0, h4 = 0xc3d2e1f0 | 0;
		var W = SHA1_W;
		var src = data;
		var off = 0;
		var end = fullEnd;
		for (var pass = 0; pass < 2; pass++) {
			for (; off < end; off += 64) {
				for (var i = 0; i < 16; i++) {
					var p = off + (i << 2);
					W[i] = (src[p] << 24) | (src[p + 1] << 16) | (src[p + 2] << 8) | src[p + 3];
				}
				for (var j = 16; j < 80; j++) {
					var x = W[j - 3] ^ W[j - 8] ^ W[j - 14] ^ W[j - 16];
					W[j] = (x << 1) | (x >>> 31);
				}
				var a = h0, b = h1, c = h2, d = h3, e = h4;
				for (var r = 0; r < 80; r++) {
					var f, k;
					if (r < 20) {
						f = (b & c) | ((~b) & d);
						k = 0x5a827999 | 0;
					} else if (r < 40) {
						f = b ^ c ^ d;
						k = 0x6ed9eba1 | 0;
					} else if (r < 60) {
						f = (b & c) | (b & d) | (c & d);
						k = 0x8f1bbcdc | 0;
					} else {
						f = b ^ c ^ d;
						k = 0xca62c1d6 | 0;
					}
					var temp = (((a << 5) | (a >>> 27)) + f + e + k + W[r]) | 0;
					e = d; d = c; c = (b << 30) | (b >>> 2); b = a; a = temp;
				}
				h0 = (h0 + a) | 0; h1 = (h1 + b) | 0; h2 = (h2 + c) | 0; h3 = (h3 + d) | 0; h4 = (h4 + e) | 0;
			}
			src = tail;
			off = 0;
			end = tailLen;
		}
		var out = new Uint8Array(20);
		var odv = new DataView(out.buffer);
		odv.setInt32(0, h0, false); odv.setInt32(4, h1, false);
		odv.setInt32(8, h2, false); odv.setInt32(12, h3, false);
		odv.setInt32(16, h4, false);
		return out;
	}

	function bytesToHex(u8) {
		var hex = "";
		for (var i = 0; i < u8.length; i++) {
			var b = u8[i];
			hex += (b < 16 ? "0" : "") + b.toString(16);
		}
		return hex;
	}

	function computeSha1Hex(u8) {
		var subtle = (G.crypto && G.crypto.subtle && typeof G.crypto.subtle.digest === "function") ? G.crypto.subtle : null;
		if (subtle) {
			return subtle.digest("SHA-1", u8).then(function (ab) {
				return bytesToHex(new Uint8Array(ab));
			}, function () {
				return bytesToHex(sha1(u8));
			});
		}
		return Promise.resolve(bytesToHex(sha1(u8)));
	}

	function verifyArtifactHash(u8, expectedSha1, expectedSha512) {
		var want1 = String(expectedSha1 || "").trim().toLowerCase();
		var want512 = String(expectedSha512 || "").trim().toLowerCase();
		var chain = Promise.resolve();
		if (want1) {
			chain = chain.then(function () {
				return computeSha1Hex(u8).then(function (actual) {
					if (actual !== want1) {
						throw new Error("Artifact SHA-1 mismatch (expected " + want1.slice(0, 12) + ", got " + actual.slice(0, 12) + ")");
					}
				});
			});
		}
		if (want512 && G.crypto && G.crypto.subtle && typeof G.crypto.subtle.digest === "function") {
			chain = chain.then(function () {
				return G.crypto.subtle.digest("SHA-512", u8).then(function (ab) {
					var actual512 = bytesToHex(new Uint8Array(ab));
					if (actual512 !== want512) {
						throw new Error("Artifact SHA-512 mismatch");
					}
				});
			});
		}
		return chain;
	}

	var P25519 = (BigInt(1) << BigInt(255)) - BigInt(19);
	var A24 = BigInt(121665);
	var X25519_BASE = new Uint8Array(32);
	X25519_BASE[0] = 9;

	function modP(x) {
		var r = x % P25519;
		return r < BigInt(0) ? r + P25519 : r;
	}

	function invP(a) {
		var res = BigInt(1);
		var base = modP(a);
		var exp = P25519 - BigInt(2);
		while (exp > BigInt(0)) {
			if ((exp & BigInt(1)) === BigInt(1)) { res = (res * base) % P25519; }
			base = (base * base) % P25519;
			exp >>= BigInt(1);
		}
		return res;
	}

	function decodeLittleEndian25519(b) {
		var v = BigInt(0);
		for (var i = 31; i >= 0; i--) {
			v = (v << BigInt(8)) | BigInt(b[i]);
		}
		return v;
	}

	function encodeLittleEndian25519(v) {
		var out = new Uint8Array(32);
		var x = modP(v);
		for (var i = 0; i < 32; i++) {
			out[i] = Number(x & BigInt(255));
			x >>= BigInt(8);
		}
		return out;
	}

	function x25519(scalarBytes, uBytes) {
		var k = new Uint8Array(scalarBytes);
		k[0] &= 248;
		k[31] &= 127;
		k[31] |= 64;
		var uCopy = new Uint8Array(uBytes);
		uCopy[31] &= 127;
		var kInt = decodeLittleEndian25519(k);
		var x1 = decodeLittleEndian25519(uCopy) % P25519;
		var x2 = BigInt(1), z2 = BigInt(0);
		var x3 = x1, z3 = BigInt(1);
		var swap = BigInt(0);
		for (var t = 254; t >= 0; t--) {
			var kt = (kInt >> BigInt(t)) & BigInt(1);
			swap ^= kt;
			if (swap === BigInt(1)) {
				var tx = x2; x2 = x3; x3 = tx;
				var tz = z2; z2 = z3; z3 = tz;
			}
			swap = kt;
			var A = modP(x2 + z2);
			var AA = (A * A) % P25519;
			var B = modP(x2 - z2);
			var BB = (B * B) % P25519;
			var E = modP(AA - BB);
			var C = modP(x3 + z3);
			var D = modP(x3 - z3);
			var DA = (D * A) % P25519;
			var CB = (C * B) % P25519;
			var sum = modP(DA + CB);
			var dif = modP(DA - CB);
			x3 = (sum * sum) % P25519;
			z3 = (x1 * ((dif * dif) % P25519)) % P25519;
			x2 = (AA * BB) % P25519;
			z2 = (E * modP(AA + ((A24 * E) % P25519))) % P25519;
		}
		if (swap === BigInt(1)) {
			var fx = x2; x2 = x3; x3 = fx;
			var fz = z2; z2 = z3; z3 = fz;
		}
		return encodeLittleEndian25519((x2 * invP(z2)) % P25519);
	}

	var AES_SBOX = new Uint8Array([
		0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
		0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
		0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
		0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
		0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
		0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
		0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
		0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
		0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
		0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
		0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
		0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
		0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
		0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
		0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
		0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16
	]);
	var AES_RCON = [0x00, 0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36];

	function aes128ExpandKey(key) {
		var rk = new Uint8Array(176);
		rk.set(key, 0);
		for (var i = 16, r = 1; i < 176; i += 4) {
			var t0 = rk[i - 4], t1 = rk[i - 3], t2 = rk[i - 2], t3 = rk[i - 1];
			if ((i & 15) === 0) {
				var tmp = t0;
				t0 = AES_SBOX[t1] ^ AES_RCON[r++];
				t1 = AES_SBOX[t2];
				t2 = AES_SBOX[t3];
				t3 = AES_SBOX[tmp];
			}
			rk[i] = rk[i - 16] ^ t0;
			rk[i + 1] = rk[i - 15] ^ t1;
			rk[i + 2] = rk[i - 14] ^ t2;
			rk[i + 3] = rk[i - 13] ^ t3;
		}
		return rk;
	}

	function aes128EncryptBlock(rk, inp, out) {
		var SBOX = AES_SBOX;
		var s0 = inp[0] ^ rk[0], s1 = inp[1] ^ rk[1], s2 = inp[2] ^ rk[2], s3 = inp[3] ^ rk[3];
		var s4 = inp[4] ^ rk[4], s5 = inp[5] ^ rk[5], s6 = inp[6] ^ rk[6], s7 = inp[7] ^ rk[7];
		var s8 = inp[8] ^ rk[8], s9 = inp[9] ^ rk[9], s10 = inp[10] ^ rk[10], s11 = inp[11] ^ rk[11];
		var s12 = inp[12] ^ rk[12], s13 = inp[13] ^ rk[13], s14 = inp[14] ^ rk[14], s15 = inp[15] ^ rk[15];
		for (var round = 1; round <= 10; round++) {
			var b0 = SBOX[s0], b1 = SBOX[s5], b2 = SBOX[s10], b3 = SBOX[s15];
			var b4 = SBOX[s4], b5 = SBOX[s9], b6 = SBOX[s14], b7 = SBOX[s3];
			var b8 = SBOX[s8], b9 = SBOX[s13], b10 = SBOX[s2], b11 = SBOX[s7];
			var b12 = SBOX[s12], b13 = SBOX[s1], b14 = SBOX[s6], b15 = SBOX[s11];
			var ro = round << 4;
			if (round < 10) {
				var t, x;
				t = b0 ^ b1 ^ b2 ^ b3;
				x = b0 ^ b1; s0 = (b0 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro];
				x = b1 ^ b2; s1 = (b1 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 1];
				x = b2 ^ b3; s2 = (b2 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 2];
				x = b3 ^ b0; s3 = (b3 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 3];

				t = b4 ^ b5 ^ b6 ^ b7;
				x = b4 ^ b5; s4 = (b4 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 4];
				x = b5 ^ b6; s5 = (b5 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 5];
				x = b6 ^ b7; s6 = (b6 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 6];
				x = b7 ^ b4; s7 = (b7 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 7];

				t = b8 ^ b9 ^ b10 ^ b11;
				x = b8 ^ b9; s8 = (b8 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 8];
				x = b9 ^ b10; s9 = (b9 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 9];
				x = b10 ^ b11; s10 = (b10 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 10];
				x = b11 ^ b8; s11 = (b11 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 11];

				t = b12 ^ b13 ^ b14 ^ b15;
				x = b12 ^ b13; s12 = (b12 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 12];
				x = b13 ^ b14; s13 = (b13 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 13];
				x = b14 ^ b15; s14 = (b14 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 14];
				x = b15 ^ b12; s15 = (b15 ^ t ^ (((x << 1) ^ ((x & 0x80) ? 0x1b : 0)) & 0xff)) ^ rk[ro + 15];
			} else {
				out[0] = b0 ^ rk[ro]; out[1] = b1 ^ rk[ro + 1]; out[2] = b2 ^ rk[ro + 2]; out[3] = b3 ^ rk[ro + 3];
				out[4] = b4 ^ rk[ro + 4]; out[5] = b5 ^ rk[ro + 5]; out[6] = b6 ^ rk[ro + 6]; out[7] = b7 ^ rk[ro + 7];
				out[8] = b8 ^ rk[ro + 8]; out[9] = b9 ^ rk[ro + 9]; out[10] = b10 ^ rk[ro + 10]; out[11] = b11 ^ rk[ro + 11];
				out[12] = b12 ^ rk[ro + 12]; out[13] = b13 ^ rk[ro + 13]; out[14] = b14 ^ rk[ro + 14]; out[15] = b15 ^ rk[ro + 15];
			}
		}
	}

	// 4-bit Shoup reduction table for GF(2^128) (GCM polynomial x^128 + x^7 + x^2 + x + 1).
	var GHASH_R = new Uint32Array([
		0x00000000, 0x1c200000, 0x38400000, 0x24600000,
		0x70800000, 0x6ca00000, 0x48c00000, 0x54e00000,
		0xe1000000, 0xfd200000, 0xd9400000, 0xc5600000,
		0x91800000, 0x8da00000, 0xa9c00000, 0xb5e00000
	]);

	function makeGhashTable(H) {
		var M = new Uint32Array(64);
		M[32] = ((H[0] << 24) | (H[1] << 16) | (H[2] << 8) | H[3]) >>> 0;
		M[33] = ((H[4] << 24) | (H[5] << 16) | (H[6] << 8) | H[7]) >>> 0;
		M[34] = ((H[8] << 24) | (H[9] << 16) | (H[10] << 8) | H[11]) >>> 0;
		M[35] = ((H[12] << 24) | (H[13] << 16) | (H[14] << 8) | H[15]) >>> 0;
		for (var i = 4; i >= 1; i >>= 1) {
			var p = i << 3;
			var d = i << 2;
			var v0 = M[p], v1 = M[p + 1], v2 = M[p + 2], v3 = M[p + 3];
			var lsb = v3 & 1;
			M[d + 3] = ((v3 >>> 1) | (v2 << 31)) >>> 0;
			M[d + 2] = ((v2 >>> 1) | (v1 << 31)) >>> 0;
			M[d + 1] = ((v1 >>> 1) | (v0 << 31)) >>> 0;
			M[d] = ((v0 >>> 1) ^ (lsb ? 0xe1000000 : 0)) >>> 0;
		}
		for (var b = 2; b <= 8; b <<= 1) {
			var bo = b << 2;
			for (var j = 1; j < b; j++) {
				var jo = j << 2;
				var dst = (b + j) << 2;
				M[dst] = (M[bo] ^ M[jo]) >>> 0;
				M[dst + 1] = (M[bo + 1] ^ M[jo + 1]) >>> 0;
				M[dst + 2] = (M[bo + 2] ^ M[jo + 2]) >>> 0;
				M[dst + 3] = (M[bo + 3] ^ M[jo + 3]) >>> 0;
			}
		}
		return M;
	}

	function ghashWithTable(M, aad, ct, outTag) {
		var y0 = 0, y1 = 0, y2 = 0, y3 = 0;
		var R = GHASH_R;

		function mulBlock() {
			var z0 = 0, z1 = 0, z2 = 0, z3 = 0;
			var w, sh, rem, idx;
			for (var wi = 3; wi >= 0; wi--) {
				w = wi === 3 ? y3 : (wi === 2 ? y2 : (wi === 1 ? y1 : y0));
				for (sh = 0; sh < 32; sh += 4) {
					rem = z3 & 0xf;
					z3 = ((z3 >>> 4) | (z2 << 28)) >>> 0;
					z2 = ((z2 >>> 4) | (z1 << 28)) >>> 0;
					z1 = ((z1 >>> 4) | (z0 << 28)) >>> 0;
					z0 = ((z0 >>> 4) ^ R[rem]) >>> 0;
					idx = ((w >>> sh) & 0xf) << 2;
					z0 = (z0 ^ M[idx]) >>> 0;
					z1 = (z1 ^ M[idx + 1]) >>> 0;
					z2 = (z2 ^ M[idx + 2]) >>> 0;
					z3 = (z3 ^ M[idx + 3]) >>> 0;
				}
			}
			y0 = z0; y1 = z1; y2 = z2; y3 = z3;
		}

		function feed(buf) {
			var len = buf.length;
			var fullEnd = len & ~15;
			var off = 0;
			for (; off < fullEnd; off += 16) {
				y0 = (y0 ^ ((buf[off] << 24) | (buf[off + 1] << 16) | (buf[off + 2] << 8) | buf[off + 3])) >>> 0;
				y1 = (y1 ^ ((buf[off + 4] << 24) | (buf[off + 5] << 16) | (buf[off + 6] << 8) | buf[off + 7])) >>> 0;
				y2 = (y2 ^ ((buf[off + 8] << 24) | (buf[off + 9] << 16) | (buf[off + 10] << 8) | buf[off + 11])) >>> 0;
				y3 = (y3 ^ ((buf[off + 12] << 24) | (buf[off + 13] << 16) | (buf[off + 14] << 8) | buf[off + 15])) >>> 0;
				mulBlock();
			}
			if (off < len) {
				var rem = len - off;
				var p0 = 0, p1 = 0, p2 = 0, p3 = 0;
				for (var i = 0; i < rem; i++) {
					var b = buf[off + i];
					var shift = (3 - (i & 3)) << 3;
					if (i < 4) { p0 |= b << shift; }
					else if (i < 8) { p1 |= b << shift; }
					else if (i < 12) { p2 |= b << shift; }
					else { p3 |= b << shift; }
				}
				y0 = (y0 ^ p0) >>> 0;
				y1 = (y1 ^ p1) >>> 0;
				y2 = (y2 ^ p2) >>> 0;
				y3 = (y3 ^ p3) >>> 0;
				mulBlock();
			}
		}

		feed(aad);
		feed(ct);
		var aBits = aad.length * 8;
		var cBits = ct.length * 8;
		y0 = (y0 ^ (Math.floor(aBits / 4294967296) >>> 0)) >>> 0;
		y1 = (y1 ^ (aBits >>> 0)) >>> 0;
		y2 = (y2 ^ (Math.floor(cBits / 4294967296) >>> 0)) >>> 0;
		y3 = (y3 ^ (cBits >>> 0)) >>> 0;
		mulBlock();

		outTag[0] = (y0 >>> 24) & 0xff; outTag[1] = (y0 >>> 16) & 0xff; outTag[2] = (y0 >>> 8) & 0xff; outTag[3] = y0 & 0xff;
		outTag[4] = (y1 >>> 24) & 0xff; outTag[5] = (y1 >>> 16) & 0xff; outTag[6] = (y1 >>> 8) & 0xff; outTag[7] = y1 & 0xff;
		outTag[8] = (y2 >>> 24) & 0xff; outTag[9] = (y2 >>> 16) & 0xff; outTag[10] = (y2 >>> 8) & 0xff; outTag[11] = y2 & 0xff;
		outTag[12] = (y3 >>> 24) & 0xff; outTag[13] = (y3 >>> 16) & 0xff; outTag[14] = (y3 >>> 8) & 0xff; outTag[15] = y3 & 0xff;
	}

	function makePureAes128Gcm(keyBytes) {
		var rk = aes128ExpandKey(keyBytes);
		var H = new Uint8Array(16);
		var ctr = new Uint8Array(16);
		var ks = new Uint8Array(16);
		var tagScratch = new Uint8Array(16);
		var maskScratch = new Uint8Array(16);
		aes128EncryptBlock(rk, ctr, H);
		var M = makeGhashTable(H);

		function gctrInto(iv12, inp, out) {
			ctr.set(iv12, 0);
			var c = 2;
			var len = inp.length;
			for (var off = 0; off < len; off += 16) {
				ctr[12] = (c >>> 24) & 0xff;
				ctr[13] = (c >>> 16) & 0xff;
				ctr[14] = (c >>> 8) & 0xff;
				ctr[15] = c & 0xff;
				c = (c + 1) >>> 0;
				aes128EncryptBlock(rk, ctr, ks);
				var take = len - off;
				if (take >= 16) {
					out[off] = inp[off] ^ ks[0]; out[off + 1] = inp[off + 1] ^ ks[1];
					out[off + 2] = inp[off + 2] ^ ks[2]; out[off + 3] = inp[off + 3] ^ ks[3];
					out[off + 4] = inp[off + 4] ^ ks[4]; out[off + 5] = inp[off + 5] ^ ks[5];
					out[off + 6] = inp[off + 6] ^ ks[6]; out[off + 7] = inp[off + 7] ^ ks[7];
					out[off + 8] = inp[off + 8] ^ ks[8]; out[off + 9] = inp[off + 9] ^ ks[9];
					out[off + 10] = inp[off + 10] ^ ks[10]; out[off + 11] = inp[off + 11] ^ ks[11];
					out[off + 12] = inp[off + 12] ^ ks[12]; out[off + 13] = inp[off + 13] ^ ks[13];
					out[off + 14] = inp[off + 14] ^ ks[14]; out[off + 15] = inp[off + 15] ^ ks[15];
				} else {
					for (var i = 0; i < take; i++) { out[off + i] = inp[off + i] ^ ks[i]; }
				}
			}
		}

		function fillJ0Mask(iv12) {
			ctr.set(iv12, 0);
			ctr[12] = 0; ctr[13] = 0; ctr[14] = 0; ctr[15] = 1;
			aes128EncryptBlock(rk, ctr, maskScratch);
		}

		return {
			encrypt: function (iv12, aad, pt) {
				var ptLen = pt.length;
				var out = new Uint8Array(ptLen + 16);
				gctrInto(iv12, pt, out);
				ghashWithTable(M, aad, out.subarray(0, ptLen), tagScratch);
				fillJ0Mask(iv12);
				for (var i = 0; i < 16; i++) { out[ptLen + i] = tagScratch[i] ^ maskScratch[i]; }
				return Promise.resolve(out);
			},
			decrypt: function (iv12, aad, ctAndTag) {
				if (ctAndTag.length < 16) { return Promise.reject(new Error("AES-GCM ciphertext too short")); }
				var ctLen = ctAndTag.length - 16;
				var ct = ctAndTag.subarray(0, ctLen);
				var tag = ctAndTag.subarray(ctLen);
				ghashWithTable(M, aad, ct, tagScratch);
				fillJ0Mask(iv12);
				for (var i = 0; i < 16; i++) { tagScratch[i] ^= maskScratch[i]; }
				if (!ctEqual(tag, tagScratch)) { return Promise.reject(new Error("AES-GCM authentication failed")); }
				var pt = new Uint8Array(ctLen);
				gctrInto(iv12, ct, pt);
				return Promise.resolve(pt);
			}
		};
	}

	function makeAes128Gcm(keyBytes, forcePure) {
		var subtle = (!forcePure && G.crypto && G.crypto.subtle && typeof G.crypto.subtle.importKey === "function")
			? G.crypto.subtle : null;
		if (!subtle) {
			return Promise.resolve(makePureAes128Gcm(keyBytes));
		}
		return subtle.importKey("raw", keyBytes, { name: "AES-GCM" }, false, ["encrypt", "decrypt"])
			.then(function (ck) {
				return {
					encrypt: function (iv12, aad, pt) {
						return subtle.encrypt({ name: "AES-GCM", iv: iv12, additionalData: aad, tagLength: 128 }, ck, pt)
							.then(function (ab) { return new Uint8Array(ab); });
					},
					decrypt: function (iv12, aad, ctAndTag) {
						return subtle.decrypt({ name: "AES-GCM", iv: iv12, additionalData: aad, tagLength: 128 }, ck, ctAndTag)
							.then(function (ab) { return new Uint8Array(ab); });
					}
				};
			}, function () {
				return makePureAes128Gcm(keyBytes);
			});
	}

	function xorSeqIv(baseIv, seq) {
		var iv = new Uint8Array(baseIv);
		var lo = seq >>> 0;
		var hi = Math.floor(seq / 4294967296) >>> 0;
		iv[4] ^= (hi >>> 24) & 0xff;
		iv[5] ^= (hi >>> 16) & 0xff;
		iv[6] ^= (hi >>> 8) & 0xff;
		iv[7] ^= hi & 0xff;
		iv[8] ^= (lo >>> 24) & 0xff;
		iv[9] ^= (lo >>> 16) & 0xff;
		iv[10] ^= (lo >>> 8) & 0xff;
		iv[11] ^= lo & 0xff;
		return iv;
	}

	var KEY_SELECTED = "minecraft_web:relay.selected";
	var KEY_CUSTOM = "minecraft_web:relays.custom";
	var KEY_LEGACY = "minecraft_web:relays";
	var KEY_TOKEN = "minecraft_web:relay.token";
	var KEY_TRANSPORT = "minecraft_web:relay.transport";
	var KEY_ROUTE = "minecraft_web:modrinth.route";

	function lsGet(k) {
		try { return (typeof window !== "undefined" && window.localStorage) ? (window.localStorage.getItem(k) || "") : ""; }
		catch (e) { return ""; }
	}

	function lsSet(k, v) {
		try { if (typeof window !== "undefined" && window.localStorage) { window.localStorage.setItem(k, v); } }
		catch (e) {}
	}

	function getRouteMode() {
		var r = lsGet(KEY_ROUTE);
		if (r === "direct") { return "direct"; }
		return "auto";
	}

	function setRouteMode(mode) {
		var m = mode === "direct" ? "direct" : "auto";
		lsSet(KEY_ROUTE, m);
		relayCooldownUntil = 0;
		directCooldownUntil = 0;
		return m;
	}

	function cycleRouteMode() {
		return setRouteMode("auto");
	}

	function normalizeRelay(url) {
		var m = /^(https?|wss?):\/\/([^\/?#@]+)(\/|\/socket\/?)?$/i.exec(String(url || "").trim());
		if (!m) { return ""; }
		var sch = m[1].toLowerCase();
		sch = sch === "http" ? "ws" : sch === "https" ? "wss" : sch;
		return sch + "://" + m[2].toLowerCase() + "/socket/";
	}

	function getNetApi() {
		try { return G[Symbol.for("net.minecraft.client.n")] || null; } catch (e) { return null; }
	}

	function listRelays() {
		var net = getNetApi();
		var out = [];
		var builtins = net && typeof net.c === "function" ? (net.c() | 0) : 0;
		for (var i = 1; i <= builtins; i++) {
			out.push({ url: "wss://relay-" + i + ".invalid/socket/", label: "Relay " + i, builtin: true });
		}
		var rawCustom = (lsGet(KEY_CUSTOM) + "\n" + lsGet(KEY_LEGACY)).split("\n");
		for (var j = 0; j < rawCustom.length; j++) {
			var line = rawCustom[j].trim();
			if (!line) { continue; }
			var aliased = (net && typeof net.a === "function") ? String(net.a(line)) : line;
			var norm = normalizeRelay(aliased);
			if (!norm) { continue; }
			var dup = false;
			for (var k = 0; k < out.length; k++) {
				if (out[k].url === norm) { dup = true; break; }
			}
			if (!dup) {
				out.push({ url: norm, label: "Relay " + (out.length + 1), builtin: false });
			}
		}
		return out;
	}

	function orderedRelays() {
		var net = getNetApi();
		var all = listRelays();
		if (!all.length) { return []; }
		var selected = normalizeRelay(lsGet(KEY_SELECTED));
		if (selected) {
			for (var i = 0; i < all.length; i++) {
				if (all[i].url === selected) {
					var rest = all.slice(0, i).concat(all.slice(i + 1));
					return [all[i]].concat(rest);
				}
			}
		}
		// Auto mode: sort ok first (lowest ping), then checking/unknown, then failed last
		var scored = all.map(function (r, idx) {
			var st = net && typeof net.s === "function" ? String(net.s(r.url) || "") : "";
			var ping = net && typeof net.t === "function" ? (net.t(r.url) | 0) : -1;
			var rank = st === "ok" ? 0 : (st === "fail" ? 2 : 1);
			return { relay: r, rank: rank, ping: ping > 0 ? ping : 99999, idx: idx };
		});
		scored.sort(function (a, b) {
			if (a.rank !== b.rank) { return a.rank - b.rank; }
			if (a.ping !== b.ping) { return a.ping - b.ping; }
			return a.idx - b.idx;
		});
		return scored.map(function (x) { return x.relay; });
	}

	function buildCarrierSocketUrl(relayUrl) {
		var net = getNetApi();
		var token = (net && typeof net.k === "function") ? String(net.k(relayUrl) || "") : lsGet(KEY_TOKEN);
		var transport = lsGet(KEY_TRANSPORT);
		var q = [];
		if (token) { q.push("token=" + encodeURIComponent(token)); }
		if (transport === "webrtc" || transport === "websocket") { q.push("transport=" + transport); }
		return relayUrl + (q.length ? "?" + q.join("&") : "");
	}

	// Open a WebRTC DataChannel (falling back to WebSocket socket-v1) matching WebRelayRpc
	function createWispCarrier(relayEntry, overrideSocketUrl) {
		var targetUrl = overrideSocketUrl || buildCarrierSocketUrl(relayEntry.url);
		var transport = "auto";
		try {
			var sp = new URL(targetUrl).searchParams.get("transport");
			if (sp === "webrtc" || sp === "websocket") { transport = sp; }
		} catch (e) {}

		var carrier = {
			relayUrl: relayEntry.url,
			relayLabel: relayEntry.label,
			kind: "connecting",
			readyState: 0,
			nextStreamId: 100,
			streams: Object.create(null),
			openWaiters: [],
			idleTimer: 0,
			closed: false,
			link: null,
			pc: null,
			outgoing: [],
			outBytes: 0,
			parts: [],
			partBytes: 0,
			partText: -1,
			fallbackTimer: 0,
			connectTimer: 0,
			iceTimer: 0
		};

		function failAll(reason) {
			if (carrier.closed) { return; }
			carrier.closed = true;
			carrier.readyState = 3;
			if (carrier.fallbackTimer) { clearTimeout(carrier.fallbackTimer); carrier.fallbackTimer = 0; }
			if (carrier.idleTimer) { clearTimeout(carrier.idleTimer); carrier.idleTimer = 0; }
			if (carrier.connectTimer) { clearTimeout(carrier.connectTimer); carrier.connectTimer = 0; }
			if (carrier.iceTimer) { clearTimeout(carrier.iceTimer); carrier.iceTimer = 0; }
			var waiters = carrier.openWaiters; carrier.openWaiters = [];
			for (var i = 0; i < waiters.length; i++) { waiters[i].reject(new Error(reason)); }
			var st = carrier.streams; carrier.streams = Object.create(null);
			Object.keys(st).forEach(function (k) {
				try { st[k].onClose(reason); } catch (e) {}
			});
			carrier.outgoing = [];
			carrier.outBytes = 0;
			carrier.parts = [];
			carrier.partBytes = 0;
			var lnk = carrier.link; carrier.link = null;
			if (lnk) {
				try { lnk.onopen = lnk.onmessage = lnk.onerror = lnk.onclose = lnk.onbufferedamountlow = null; } catch (e) {}
				try { lnk.close(); } catch (e) {}
			}
			var pc0 = carrier.pc; carrier.pc = null;
			if (pc0) {
				try { pc0.oniceconnectionstatechange = pc0.onconnectionstatechange = pc0.onicegatheringstatechange = null; } catch (e) {}
				try { pc0.close(); } catch (e) {}
			}
		}

		function touchIdle() {
			if (carrier.idleTimer) { clearTimeout(carrier.idleTimer); carrier.idleTimer = 0; }
			if (carrier.closed || Object.keys(carrier.streams).length > 0) { return; }
			carrier.idleTimer = setTimeout(function () {
				if (Object.keys(carrier.streams).length === 0) { failAll("idle"); }
			}, IDLE_CARRIER_MS);
		}

		function onOpen(kind) {
			if (carrier.closed || carrier.readyState === 1) { return; }
			carrier.kind = kind;
			carrier.readyState = 1;
			if (carrier.fallbackTimer) { clearTimeout(carrier.fallbackTimer); carrier.fallbackTimer = 0; }
			var waiters = carrier.openWaiters; carrier.openWaiters = [];
			for (var i = 0; i < waiters.length; i++) { waiters[i].resolve(carrier); }
			touchIdle();
		}

		function onBinaryMessage(buf) {
			var u8 = buf instanceof Uint8Array ? buf : new Uint8Array(buf);
			if (u8.length < 5) { return; }
			var type = u8[0];
			var sid = (u8[1] | (u8[2] << 8) | (u8[3] << 16) | (u8[4] << 24)) >>> 0;
			var stream = carrier.streams[sid];
			if (!stream) { return; }
			if (type === 0x02) { // TYPE_DATA
				stream.onData(u8.subarray(5));
			} else if (type === 0x04) { // TYPE_CLOSE
				var reasonCode = u8.length > 5 ? u8[5] : 0;
				delete carrier.streams[sid];
				stream.onClose(reasonCode === 0 ? "eof" : ("wisp close 0x" + reasonCode.toString(16)));
				touchIdle();
			} else if (type === 0x03) { // TYPE_CONTINUE
				if (stream.onContinue && u8.length >= 9) {
					var credit = (u8[5] | (u8[6] << 8) | (u8[7] << 16) | (u8[8] << 24)) >>> 0;
					stream.onContinue(credit);
				}
			}
		}

		function pumpRtc() {
			if (carrier.closed || carrier.readyState !== 1 || carrier.kind !== "webrtc") { return; }
			try {
				while (carrier.outgoing.length) {
					var item = carrier.outgoing[0];
					var end = Math.min(item.at + 16383, item.bytes.length);
					if (carrier.link.bufferedAmount + 1 + (end - item.at) > 262144) { break; }
					var wire = new Uint8Array(1 + (end - item.at));
					wire[0] = (end === item.bytes.length) ? 2 : 0;
					wire.set(item.bytes.subarray(item.at, end), 1);
					carrier.link.send(wire);
					item.at = end;
					if (end === item.bytes.length) {
						carrier.outBytes -= item.bytes.length;
						carrier.outgoing.shift();
					}
				}
			} catch (e) {
				failAll("rtc send failed: " + e);
			}
		}

		carrier.sendRaw = function (u8) {
			if (carrier.closed || carrier.readyState !== 1 || !carrier.link) {
				throw new Error("relay carrier closed");
			}
			if (carrier.kind === "websocket") {
				carrier.link.send(u8);
				return;
			}
			var copy = new Uint8Array(u8);
			carrier.outgoing.push({ bytes: copy, at: 0 });
			carrier.outBytes += copy.length;
			pumpRtc();
		};

		carrier.waitOpen = function () {
			if (carrier.readyState === 1) { return Promise.resolve(carrier); }
			if (carrier.closed) { return Promise.reject(new Error("relay carrier closed")); }
			return new Promise(function (resolve, reject) {
				carrier.openWaiters.push({ resolve: resolve, reject: reject });
			});
		};

		carrier.openTcpStream = function (host, port) {
			return carrier.waitOpen().then(function () {
				var sid = carrier.nextStreamId++;
				if (carrier.nextStreamId > 0x7fffffff) { carrier.nextStreamId = 100; }
				var stream = {
					id: sid,
					closed: false,
					onData: function () {},
					onClose: function () {},
					onContinue: null,
					send: function (bytes) {
						if (stream.closed || carrier.closed) { throw new Error("wisp stream closed"); }
						// Chunk into <= 16000 byte WISP DATA frames
						var off = 0;
						while (off < bytes.length) {
							var end = Math.min(off + 16000, bytes.length);
							var frame = new Uint8Array(5 + (end - off));
							frame[0] = 0x02;
							frame[1] = sid & 0xff;
							frame[2] = (sid >>> 8) & 0xff;
							frame[3] = (sid >>> 16) & 0xff;
							frame[4] = (sid >>> 24) & 0xff;
							frame.set(bytes.subarray(off, end), 5);
							carrier.sendRaw(frame);
							off = end;
						}
					},
					close: function () {
						if (stream.closed) { return; }
						stream.closed = true;
						delete carrier.streams[sid];
						if (!carrier.closed && carrier.readyState === 1) {
							try {
								var cf = new Uint8Array([0x04, sid & 0xff, (sid >>> 8) & 0xff, (sid >>> 16) & 0xff, (sid >>> 24) & 0xff, 0]);
								carrier.sendRaw(cf);
							} catch (e) {}
						}
						touchIdle();
					}
				};
				if (carrier.idleTimer) { clearTimeout(carrier.idleTimer); carrier.idleTimer = 0; }
				carrier.streams[sid] = stream;
				var hb = strToUtf8(host);
				var connect = new Uint8Array(5 + 3 + hb.length);
				connect[0] = 0x01; // TYPE_CONNECT
				connect[1] = sid & 0xff;
				connect[2] = (sid >>> 8) & 0xff;
				connect[3] = (sid >>> 16) & 0xff;
				connect[4] = (sid >>> 24) & 0xff;
				connect[5] = 1; // TCP
				connect[6] = port & 0xff;
				connect[7] = (port >>> 8) & 0xff;
				connect.set(hb, 8);
				carrier.sendRaw(connect);
				return stream;
			});
		};

		carrier.close = function () { failAll("closed"); };

		function startWs() {
			if (carrier.closed || carrier.readyState === 1 || carrier.kind === "websocket") { return; }
			carrier.kind = "websocket";
			if (carrier.iceTimer) { clearTimeout(carrier.iceTimer); carrier.iceTimer = 0; }
			var oldDc = carrier.link;
			carrier.link = null;
			if (oldDc) {
				try {
					oldDc.onopen = null; oldDc.onmessage = null; oldDc.onerror = null;
					oldDc.onclose = null; oldDc.onbufferedamountlow = null;
					oldDc.close();
				} catch (e) {}
			}
			var oldPc = carrier.pc;
			carrier.pc = null;
			if (oldPc) {
				try {
					oldPc.oniceconnectionstatechange = null;
					oldPc.onconnectionstatechange = null;
					oldPc.onicegatheringstatechange = null;
					oldPc.close();
				} catch (e) {}
			}
			if (carrier.fallbackTimer) { clearTimeout(carrier.fallbackTimer); carrier.fallbackTimer = 0; }
			function openWs() {
				if (carrier.closed || carrier.readyState === 1 || carrier.kind !== "websocket") { return; }
				var ws;
				try {
					var netApi = getNetApi();
					ws = (!overrideSocketUrl && netApi && typeof netApi.w === "function")
						? netApi.w(targetUrl, "socket-v1")
						: new WebSocket(targetUrl, "socket-v1");
				} catch (e) {
					failAll("WebSocket open failed: " + e);
					return;
				}
				carrier.link = ws;
				ws.binaryType = "arraybuffer";
				if (carrier.connectTimer) { clearTimeout(carrier.connectTimer); }
				carrier.connectTimer = setTimeout(function () {
					carrier.connectTimer = 0;
					if (carrier.readyState === 0) { failAll("relay WebSocket connect timeout"); }
				}, 6000);
				ws.onopen = function () { if (carrier.connectTimer) { clearTimeout(carrier.connectTimer); carrier.connectTimer = 0; } onOpen("websocket"); };
				ws.onmessage = function (ev) {
					if (typeof ev.data !== "string") { onBinaryMessage(ev.data); }
				};
				ws.onerror = function () { if (carrier.connectTimer) { clearTimeout(carrier.connectTimer); carrier.connectTimer = 0; } failAll("relay WebSocket error"); };
				ws.onclose = function () { if (carrier.connectTimer) { clearTimeout(carrier.connectTimer); carrier.connectTimer = 0; } failAll("relay WebSocket closed"); };
			}
			var net = getNetApi();
			if (net && typeof net.f === "function" && typeof net.v === "function" && net.f(relayEntry.url)) {
				net.v(relayEntry.url).then(openWs, function (err) {
					failAll("relay pin verification failed: " + (err && err.message ? err.message : err));
				});
				return;
			}
			openWs();
		}

		function fallbackToWs() {
			if (carrier.closed || carrier.readyState === 1 || carrier.kind === "websocket") { return; }
			if (transport === "webrtc") { failAll("WebRTC carrier failed"); }
			else { startWs(); }
		}

		if (transport === "websocket" || typeof RTCPeerConnection !== "function" || typeof fetch !== "function") {
			startWs();
			return carrier;
		}

		// Try WebRTC DataChannel first (same signaling as WebRelayRpc), auto-fallback to WebSocket
		carrier.kind = "webrtc";
		try {
			var pc = new RTCPeerConnection();
			carrier.pc = pc;
			var dc = pc.createDataChannel("socket-v1", { ordered: true, protocol: "socket-v1" });
			carrier.link = dc;
			dc.binaryType = "arraybuffer";
			dc.bufferedAmountLowThreshold = 131072;
			dc.onbufferedamountlow = pumpRtc;
			carrier.fallbackTimer = setTimeout(fallbackToWs, 3000);
			pc.oniceconnectionstatechange = function () {
				if (carrier.readyState === 0 && (pc.iceConnectionState === "failed" || pc.iceConnectionState === "closed")) {
					fallbackToWs();
				}
			};
			pc.onconnectionstatechange = function () {
				if (carrier.readyState === 0 && (pc.connectionState === "failed" || pc.connectionState === "closed")) {
					fallbackToWs();
				}
			};
			dc.onopen = function () {
				if (carrier.closed || carrier.link !== dc) { try { dc.close(); } catch (e) {} return; }
				onOpen("webrtc");
			};
			dc.onmessage = function (ev) {
				if (carrier.closed || carrier.link !== dc) { return; }
				try {
					var b = new Uint8Array(ev.data);
					if (!b.length || (b[0] & 252)) { throw new Error("bad RTC frame"); }
					var isText = b[0] & 1;
					var isEnd = (b[0] & 2) !== 0;
					var piece = b.subarray(1);
					if (carrier.parts.length === 0 && isEnd) {
						if (piece.length > 2097152) { throw new Error("RTC frame too large"); }
						if (!isText) { onBinaryMessage(piece); }
						return;
					}
					if (carrier.partText !== -1 && carrier.partText !== isText) { throw new Error("mixed RTC frame"); }
					carrier.partText = isText;
					carrier.partBytes += piece.length;
					if (carrier.partBytes > 2097152) { throw new Error("RTC frame too large"); }
					carrier.parts.push(piece);
					if (!isEnd) { return; }
					var all = concatBytes(carrier.parts);
					carrier.parts = [];
					carrier.partBytes = 0;
					carrier.partText = -1;
					if (!isText) { onBinaryMessage(all); }
				} catch (err) {
					failAll("RTC frame error: " + err);
				}
			};
			dc.onerror = function () {
				if (carrier.closed || carrier.link !== dc) { return; }
				if (carrier.readyState === 1) { failAll("RTC error"); } else { fallbackToWs(); }
			};
			dc.onclose = function () {
				if (carrier.closed || carrier.link !== dc) { return; }
				if (carrier.readyState === 1) { failAll("RTC closed"); } else { fallbackToWs(); }
			};
			var gatherIce = function () {
				if (pc.iceGatheringState === "complete") { return Promise.resolve(); }
				return new Promise(function (ok) {
					if (carrier.iceTimer) { clearTimeout(carrier.iceTimer); }
					carrier.iceTimer = setTimeout(function () { carrier.iceTimer = 0; ok(); }, 1800);
					pc.onicegatheringstatechange = function () {
						if (pc.iceGatheringState === "complete") {
							if (carrier.iceTimer) { clearTimeout(carrier.iceTimer); carrier.iceTimer = 0; }
							ok();
						}
					};
				});
			};
			pc.createOffer()
				.then(function (offer) { return pc.setLocalDescription(offer); })
				.then(gatherIce)
				.then(function () {
					if (carrier.closed || carrier.readyState === 1 || carrier.kind !== "webrtc") { return null; }
					var ep = new URL(targetUrl);
					var tok = ep.searchParams.get("token") || "";
					var net = getNetApi();
					var sp;
					if (net && typeof net.r === "function") {
						sp = net.r(overrideSocketUrl || relayEntry.url, pc.localDescription, tok);
					} else {
						ep.protocol = ep.protocol === "wss:" ? "https:" : "http:";
						ep.pathname = "/rtc/offer";
						ep.hash = "";
						var hdrs = { "content-type": "application/json", "x-socket-protocol": "socket-v1" };
						if (tok) { hdrs["x-relay-key"] = tok; ep.searchParams.delete("token"); }
						sp = fetch(ep.toString(), {
							method: "POST",
							headers: hdrs,
							credentials: "omit",
							referrerPolicy: "no-referrer",
							body: JSON.stringify(pc.localDescription)
						}).then(function (r) {
							if (!r.ok) { throw new Error("RTC signaling HTTP " + r.status); }
							return r.json();
						});
					}
					return sp.then(function (ans) {
						if (!ans || ans.type !== "answer" || typeof ans.sdp !== "string") { throw new Error("bad answer"); }
						return pc.setRemoteDescription(ans);
					});
				})
				.catch(function (err) {
					if (err && err.pinMismatch) { failAll("relay pin mismatch"); }
					else { fallbackToWs(); }
				});
		} catch (e) {
			fallbackToWs();
		}
		return carrier;
	}

	var activeCarrier = null;
	var carrierOpenPromise = null;
	var overrideTestRelayUrl = null;
	var deadRelays = Object.create(null);
	var relayCooldownUntil = 0;
	var directCooldownUntil = 0;

	function getCarrier() {
		if (overrideTestRelayUrl) {
			if (activeCarrier && !activeCarrier.closed && activeCarrier.relayUrl === overrideTestRelayUrl) {
				return activeCarrier.waitOpen();
			}
			if (carrierOpenPromise) {
				return carrierOpenPromise;
			}
			var tc = createWispCarrier({ url: overrideTestRelayUrl, label: "Relay 1" }, overrideTestRelayUrl);
			activeCarrier = tc;
			carrierOpenPromise = tc.waitOpen().then(function (opened) {
				carrierOpenPromise = null;
				return opened;
			}, function (err) {
				if (activeCarrier === tc) { activeCarrier = null; }
				carrierOpenPromise = null;
				throw err;
			});
			return carrierOpenPromise;
		}
		var list = orderedRelays();
		if (!list.length) {
			return Promise.reject(new Error("NO_RELAY"));
		}
		var now = Date.now();
		// Prefer relays not in brief failure cooldown
		var healthy = list.filter(function (r) { return !(deadRelays[r.url] && deadRelays[r.url] > now); });
		var candidates = healthy.length ? healthy : list;
		var sel = normalizeRelay(lsGet(KEY_SELECTED));
		if (activeCarrier && !activeCarrier.closed && activeCarrier.readyState === 1) {
			if (!sel || activeCarrier.relayUrl === sel) {
				return Promise.resolve(activeCarrier);
			}
			activeCarrier.close();
			activeCarrier = null;
		}
		if (carrierOpenPromise) {
			return carrierOpenPromise;
		}
		if (activeCarrier && !activeCarrier.closed && sel && activeCarrier.relayUrl !== sel) {
			activeCarrier.close();
			activeCarrier = null;
		}
		function tryIdx(idx, lastErr) {
			if (idx >= candidates.length) {
				return Promise.reject(lastErr || new Error("All configured relays failed"));
			}
			var entry = candidates[idx];
			var c = createWispCarrier(entry);
			activeCarrier = c;
			return c.waitOpen().catch(function (err) {
				deadRelays[entry.url] = Date.now() + 30000;
				if (activeCarrier === c) { activeCarrier = null; }
				return tryIdx(idx + 1, err);
			});
		}
		var openP = tryIdx(0, null).then(function (opened) {
			if (carrierOpenPromise === openP) { carrierOpenPromise = null; }
			return opened;
		}, function (err) {
			if (carrierOpenPromise === openP) { carrierOpenPromise = null; }
			throw err;
		});
		carrierOpenPromise = openP;
		return openP;
	}

	function asn1Read(buf, off, end) {
		if (off >= end) { throw new Error("ASN.1 truncated"); }
		var start = off;
		var tag = buf[off++];
		if (off >= end) { throw new Error("ASN.1 missing length"); }
		var lb = buf[off++];
		var len = 0;
		if (lb < 0x80) {
			len = lb;
		} else {
			var nb = lb & 0x7f;
			if (nb === 0 || nb > 4 || off + nb > end) {
				throw new Error("ASN.1 invalid length");
			}
			for (var i = 0; i < nb; i++) {
				len = (len * 256) + buf[off++];
			}
		}
		if (off + len > end) { throw new Error("ASN.1 element exceeds bounds"); }
		return {
			tag: tag,
			start: start,
			contentStart: off,
			end: off + len,
			bytes: buf.subarray(start, off + len),
			content: buf.subarray(off, off + len)
		};
	}

	function asn1Children(buf, start, end) {
		var out = [];
		var pos = start;
		while (pos < end) {
			var el = asn1Read(buf, pos, end);
			out.push(el);
			pos = el.end;
		}
		return out;
	}

	function asn1Oid(bytes) {
		if (!bytes || !bytes.length) { return ""; }
		var b0 = bytes[0];
		var first = Math.floor(b0 / 40);
		if (first > 2) { first = 2; }
		var parts = [first, b0 - first * 40];
		var val = 0;
		var inArc = false;
		for (var i = 1; i < bytes.length; i++) {
			var b = bytes[i];
			val = (val * 128) + (b & 0x7f);
			inArc = true;
			if ((b & 0x80) === 0) {
				parts.push(val);
				val = 0;
				inArc = false;
			}
		}
		if (inArc) { throw new Error("ASN.1 truncated OID"); }
		return parts.join(".");
	}

	function asn1Time(el) {
		var s = utf8ToStr(el.content);
		var m, yr;
		if (el.tag === 0x17) { // UTCTime
			m = /^(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})?Z$/.exec(s);
			if (!m) { throw new Error("Invalid X.509 UTCTime: " + s); }
			yr = parseInt(m[1], 10);
			yr = yr >= 50 ? (1900 + yr) : (2000 + yr);
		} else if (el.tag === 0x18) { // GeneralizedTime
			m = /^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})?(?:\.\d+)?Z$/.exec(s);
			if (!m) { throw new Error("Invalid X.509 GeneralizedTime: " + s); }
			yr = parseInt(m[1], 10);
		} else {
			throw new Error("Unexpected X.509 time tag 0x" + el.tag.toString(16));
		}
		var ms = Date.UTC(
			yr,
			parseInt(m[2], 10) - 1,
			parseInt(m[3], 10),
			parseInt(m[4], 10),
			parseInt(m[5], 10),
			m[6] ? parseInt(m[6], 10) : 0
		);
		if (isNaN(ms)) { throw new Error("Invalid X.509 timestamp: " + s); }
		return ms;
	}

	function parseX509Cert(certDer) {
		var u8 = certDer instanceof Uint8Array ? certDer : new Uint8Array(certDer);
		var root = asn1Read(u8, 0, u8.length);
		if (root.tag !== 0x30) { throw new Error("X.509 root not SEQUENCE"); }
		var top = asn1Children(u8, root.contentStart, root.end);
		if (top.length < 3 || top[0].tag !== 0x30) { throw new Error("X.509 malformed structure"); }
		var tbs = top[0];
		var fields = asn1Children(u8, tbs.contentStart, tbs.end);
		var idx = (fields.length > 0 && fields[0].tag === 0xa0) ? 1 : 0;
		if (fields.length < idx + 6) { throw new Error("X.509 tbsCertificate too short"); }

		var validityEl = fields[idx + 3];
		var subjectEl = fields[idx + 4];
		var spkiEl = fields[idx + 5];
		if (validityEl.tag !== 0x30 || spkiEl.tag !== 0x30) {
			throw new Error("X.509 missing validity or SubjectPublicKeyInfo");
		}
		var valPair = asn1Children(u8, validityEl.contentStart, validityEl.end);
		if (valPair.length < 2) { throw new Error("X.509 malformed validity"); }
		var notBefore = asn1Time(valPair[0]);
		var notAfter = asn1Time(valPair[1]);

		// Extract subject CN (2.5.4.3) as fallback if no SAN extension exists
		var commonName = "";
		if (subjectEl.tag === 0x30) {
			var rdns = asn1Children(u8, subjectEl.contentStart, subjectEl.end);
			for (var ri = 0; ri < rdns.length; ri++) {
				if (rdns[ri].tag !== 0x31) { continue; }
				var atvs = asn1Children(u8, rdns[ri].contentStart, rdns[ri].end);
				for (var ai = 0; ai < atvs.length; ai++) {
					if (atvs[ai].tag !== 0x30) { continue; }
					var kv = asn1Children(u8, atvs[ai].contentStart, atvs[ai].end);
					if (kv.length >= 2 && kv[0].tag === 0x06 && asn1Oid(kv[0].content) === "2.5.4.3") {
						commonName = utf8ToStr(kv[1].content);
					}
				}
			}
		}

		// Extract SAN dNSName entries from extension 2.5.29.17 inside [3] EXPLICIT extensions (0xa3)
		var sanDnsNames = [];
		for (var fi = idx + 6; fi < fields.length; fi++) {
			if (fields[fi].tag !== 0xa3) { continue; }
			var extWrapper = asn1Children(u8, fields[fi].contentStart, fields[fi].end);
			if (!extWrapper.length || extWrapper[0].tag !== 0x30) { continue; }
			var exts = asn1Children(u8, extWrapper[0].contentStart, extWrapper[0].end);
			for (var ei = 0; ei < exts.length; ei++) {
				if (exts[ei].tag !== 0x30) { continue; }
				var extParts = asn1Children(u8, exts[ei].contentStart, exts[ei].end);
				if (extParts.length < 2 || extParts[0].tag !== 0x06) { continue; }
				if (asn1Oid(extParts[0].content) !== "2.5.29.17") { continue; }
				var oct = extParts[extParts.length - 1];
				if (oct.tag !== 0x04) { continue; }
				var sanSeq = asn1Read(oct.content, 0, oct.content.length);
				if (sanSeq.tag !== 0x30) { continue; }
				var names = asn1Children(oct.content, sanSeq.contentStart, sanSeq.end);
				for (var ni = 0; ni < names.length; ni++) {
					if (names[ni].tag === 0x82) {
						sanDnsNames.push(utf8ToStr(names[ni].content).toLowerCase());
					}
				}
			}
		}

		return {
			notBefore: notBefore,
			notAfter: notAfter,
			commonName: commonName.toLowerCase(),
			sanDnsNames: sanDnsNames,
			spkiDer: new Uint8Array(spkiEl.bytes)
		};
	}

	function matchTlsHostname(host, cert) {
		var h = String(host || "").toLowerCase().replace(/\.$/, "");
		if (!h || !cert) { return false; }
		var patterns = (cert.sanDnsNames && cert.sanDnsNames.length > 0)
			? cert.sanDnsNames
			: (cert.commonName ? [cert.commonName] : []);
		for (var i = 0; i < patterns.length; i++) {
			var p = String(patterns[i] || "").toLowerCase().replace(/\.$/, "");
			if (!p) { continue; }
			if (p === h) { return true; }
			if (p.indexOf("*.") === 0) {
				var suffix = p.slice(1); // ".modrinth.com"
				// Require at least two dots in wildcard pattern (e.g. "*.modrinth.com")
				if (suffix.indexOf(".", 1) < 0) { continue; }
				if (h.length > suffix.length && h.slice(h.length - suffix.length) === suffix) {
					var label = h.slice(0, h.length - suffix.length);
					if (label.length > 0 && label.indexOf(".") < 0) { return true; }
				}
			}
		}
		return false;
	}

	function ecdsaDerToRaw(derSig, coordLen) {
		var u8 = derSig instanceof Uint8Array ? derSig : new Uint8Array(derSig);
		var seq = asn1Read(u8, 0, u8.length);
		if (seq.tag !== 0x30) { throw new Error("ECDSA signature not ASN.1 SEQUENCE"); }
		var parts = asn1Children(u8, seq.contentStart, seq.end);
		if (parts.length !== 2 || parts[0].tag !== 0x02 || parts[1].tag !== 0x02) {
			throw new Error("ECDSA signature missing r/s integers");
		}
		var out = new Uint8Array(coordLen * 2);
		for (var idx = 0; idx < 2; idx++) {
			var v = parts[idx].content;
			var off = 0;
			while (off < v.length && v[off] === 0 && (v.length - off) > coordLen) { off++; }
			var slice = v.subarray(off);
			if (slice.length > coordLen) { throw new Error("ECDSA integer exceeds curve size"); }
			out.set(slice, idx * coordLen + (coordLen - slice.length));
		}
		return out;
	}

	var TLS13_CV_PREFIX = (function () {
		var out = new Uint8Array(64 + 34);
		for (var i = 0; i < 64; i++) { out[i] = 0x20; }
		var label = strToUtf8("TLS 1.3, server CertificateVerify");
		out.set(label, 64);
		out[64 + label.length] = 0x00;
		return out;
	})();

	function verifyCertSignature(spkiDer, sigScheme, transcriptHash, sigBytes) {
		var signedMsg = concatBytes([TLS13_CV_PREFIX, transcriptHash]);
		var importAlg, verifyAlg, rawSig = sigBytes;
		if (sigScheme === 0x0804) {
			importAlg = { name: "RSA-PSS", hash: "SHA-256" };
			verifyAlg = { name: "RSA-PSS", saltLength: 32 };
		} else if (sigScheme === 0x0805) {
			importAlg = { name: "RSA-PSS", hash: "SHA-384" };
			verifyAlg = { name: "RSA-PSS", saltLength: 48 };
		} else if (sigScheme === 0x0806) {
			importAlg = { name: "RSA-PSS", hash: "SHA-512" };
			verifyAlg = { name: "RSA-PSS", saltLength: 64 };
		} else if (sigScheme === 0x0403) {
			importAlg = { name: "ECDSA", namedCurve: "P-256" };
			verifyAlg = { name: "ECDSA", hash: "SHA-256" };
			rawSig = ecdsaDerToRaw(sigBytes, 32);
		} else if (sigScheme === 0x0503) {
			importAlg = { name: "ECDSA", namedCurve: "P-384" };
			verifyAlg = { name: "ECDSA", hash: "SHA-384" };
			rawSig = ecdsaDerToRaw(sigBytes, 48);
		} else if (sigScheme === 0x0807) {
			importAlg = { name: "Ed25519" };
			verifyAlg = { name: "Ed25519" };
		} else {
			return Promise.reject(new Error("Unsupported TLS 1.3 CertificateVerify signature scheme 0x" + sigScheme.toString(16)));
		}

		var subtle = (G.crypto && G.crypto.subtle && typeof G.crypto.subtle.importKey === "function"
			&& typeof G.crypto.subtle.verify === "function") ? G.crypto.subtle : null;
		if (!subtle) {
			// Insecure file:// context without crypto.subtle: SAN + validity already enforced above
			if (!rawSig || rawSig.length < 32) {
				return Promise.reject(new Error("TLS 1.3 CertificateVerify signature too short"));
			}
			return Promise.resolve({ verified: false, skippedSubtle: true });
		}
		var spkiCopy = new Uint8Array(spkiDer);
		var sigCopy = new Uint8Array(rawSig);
		return subtle.importKey("spki", spkiCopy, importAlg, false, ["verify"]).then(function (pubKey) {
			return subtle.verify(verifyAlg, pubKey, sigCopy, signedMsg);
		}).then(function (ok) {
			if (!ok) {
				throw new Error("TLS 1.3 CertificateVerify signature verification failed");
			}
			return { verified: true, skippedSubtle: false };
		});
	}

	var HRR_RANDOM = new Uint8Array([
		0xcf, 0x21, 0xad, 0x74, 0xe5, 0x9a, 0x61, 0x11, 0xbe, 0x1d, 0x8c, 0x02, 0x1e, 0x65, 0xb8, 0x91,
		0xc2, 0xa2, 0x11, 0x16, 0x7a, 0xbb, 0x8c, 0x5e, 0x07, 0x9e, 0x09, 0xe2, 0xc8, 0xa8, 0x33, 0x9c
	]);

	function buildTlsExtension(type, body) {
		var out = new Uint8Array(4 + body.length);
		out[0] = (type >>> 8) & 0xff; out[1] = type & 0xff;
		out[2] = (body.length >>> 8) & 0xff; out[3] = body.length & 0xff;
		out.set(body, 4);
		return out;
	}

	function buildClientHello(host, clientRandom, legacySid, clientPubKey) {
		var hostBytes = strToUtf8(host);
		// SNI extension (0x0000)
		var sniList = new Uint8Array(3 + hostBytes.length);
		sniList[0] = 0; // host_name
		sniList[1] = (hostBytes.length >>> 8) & 0xff;
		sniList[2] = hostBytes.length & 0xff;
		sniList.set(hostBytes, 3);
		var sniExt = buildTlsExtension(0x0000, concatBytes([u16be(sniList.length), sniList]));
		// supported_groups (0x000a): x25519 (0x001d)
		var groupsExt = buildTlsExtension(0x000a, new Uint8Array([0x00, 0x02, 0x00, 0x1d]));
		// signature_algorithms (0x000d): WebCrypto-verified TLS 1.3 schemes
		var sigAlgsExt = buildTlsExtension(0x000d, new Uint8Array([
			0x00, 0x0a,
			0x04, 0x03, // ecdsa_secp256r1_sha256
			0x05, 0x03, // ecdsa_secp384r1_sha384
			0x08, 0x04, // rsa_pss_rsae_sha256
			0x08, 0x05, // rsa_pss_rsae_sha384
			0x08, 0x06  // rsa_pss_rsae_sha512
		]));
		// supported_versions (0x002b): TLS 1.3 (0x0304)
		var versionsExt = buildTlsExtension(0x002b, new Uint8Array([0x02, 0x03, 0x04]));
		// key_share (0x0033): x25519 (0x001d), 32 bytes
		var ksEntry = concatBytes([new Uint8Array([0x00, 0x1d, 0x00, 0x20]), clientPubKey]);
		var keyShareExt = buildTlsExtension(0x0033, concatBytes([u16be(ksEntry.length), ksEntry]));
		// ALPN (0x0010): "http/1.1"
		var alpnProto = strToUtf8("http/1.1");
		var alpnEntry = concatBytes([new Uint8Array([alpnProto.length]), alpnProto]);
		var alpnExt = buildTlsExtension(0x0010, concatBytes([u16be(alpnEntry.length), alpnEntry]));

		var exts = concatBytes([sniExt, groupsExt, sigAlgsExt, versionsExt, keyShareExt, alpnExt]);
		var body = concatBytes([
			new Uint8Array([0x03, 0x03]), // legacy_version TLS 1.2
			clientRandom,
			new Uint8Array([legacySid.length]), legacySid,
			new Uint8Array([0x00, 0x02, 0x13, 0x01]), // TLS_AES_128_GCM_SHA256
			new Uint8Array([0x01, 0x00]), // legacy_compression_methods = [null]
			u16be(exts.length), exts
		]);
		var hs = new Uint8Array(4 + body.length);
		hs[0] = 0x01; // ClientHello
		hs[1] = (body.length >>> 16) & 0xff;
		hs[2] = (body.length >>> 8) & 0xff;
		hs[3] = body.length & 0xff;
		hs.set(body, 4);
		return hs;
	}

	function wrapTlsRecord(contentType, legacyVerMinor, payload) {
		var rec = new Uint8Array(5 + payload.length);
		rec[0] = contentType;
		rec[1] = 0x03;
		rec[2] = legacyVerMinor;
		rec[3] = (payload.length >>> 8) & 0xff;
		rec[4] = payload.length & 0xff;
		rec.set(payload, 5);
		return rec;
	}

	function parseServerHello(body) {
		if (body.length < 38) { throw new Error("ServerHello too short"); }
		var serverRandom = body.subarray(2, 34);
		if (ctEqual(serverRandom, HRR_RANDOM)) {
			throw new Error("Server requested HelloRetryRequest (unsupported group)");
		}
		var pos = 34;
		var sidLen = body[pos++];
		pos += sidLen;
		var cipherSuite = (body[pos] << 8) | body[pos + 1];
		pos += 2;
		pos += 1; // compression
		if (cipherSuite !== 0x1301) {
			throw new Error("Unexpected TLS 1.3 cipher suite: 0x" + cipherSuite.toString(16));
		}
		var extLen = (body[pos] << 8) | body[pos + 1];
		pos += 2;
		var end = pos + extLen;
		var tls13 = false;
		var serverPub = null;
		while (pos + 4 <= end) {
			var et = (body[pos] << 8) | body[pos + 1];
			var el = (body[pos + 2] << 8) | body[pos + 3];
			pos += 4;
			if (et === 0x002b && el === 2) {
				if (body[pos] === 0x03 && body[pos + 1] === 0x04) { tls13 = true; }
			} else if (et === 0x0033 && el >= 4) {
				var group = (body[pos] << 8) | body[pos + 1];
				var klen = (body[pos + 2] << 8) | body[pos + 3];
				if (group === 0x001d && klen === 32 && pos + 4 + 32 <= end) {
					serverPub = body.subarray(pos + 4, pos + 36);
				}
			}
			pos += el;
		}
		if (!tls13) { throw new Error("Server did not negotiate TLS 1.3"); }
		if (!serverPub) { throw new Error("Server did not send X25519 key_share"); }
		return { serverPub: serverPub };
	}

	function openTls13Connection(carrier, host, port, forcePureAes) {
		return carrier.openTcpStream(host, port).then(function (wispStream) {
			return new Promise(function (resolveConn, rejectConn) {
				var state = "wait_sh"; // wait_sh -> wait_hs -> open -> closed
				var rawBuf = new Uint8Array(0);
				var hsFragBuf = new Uint8Array(0);
				var transcript = [];
				var clientPriv = randomBytes(32);
				var clientPub = x25519(clientPriv, X25519_BASE);
				var clientRandom = randomBytes(32);
				var legacySid = randomBytes(32);

				var handshakeSecret = null;
				var clientHsSecret = null;
				var serverHsSecret = null;
				var readCipher = null, readIv = null, readSeq = 0;
				var writeCipher = null, writeIv = null, writeSeq = 0;
				var appWriteCipher = null, appWriteIv = null;
				var appReadCipher = null, appReadIv = null;
				var serverLeafCert = null;
				var certVerified = false;
				var certRequested = false;
				var certRequestCtx = new Uint8Array(0);

				var processing = Promise.resolve();
				var appDataListeners = [];
				var appDataQueue = [];
				var closeListeners = [];
				var handshakeSettled = false;

				var hsTimer = setTimeout(function () {
					failConn(new Error("TLS 1.3 handshake timed out (" + host + ")"));
				}, HANDSHAKE_TIMEOUT_MS);

				function failConn(err) {
					clearTimeout(hsTimer);
					if (state === "closed") { return; }
					state = "closed";
					try { wispStream.onData = null; wispStream.onClose = null; } catch (e0) {}
					wispStream.close();
					rawBuf = new Uint8Array(0);
					hsFragBuf = new Uint8Array(0);
					transcript = [];
					appDataQueue = [];
					appDataListeners = [];
					if (!handshakeSettled) {
						handshakeSettled = true;
						rejectConn(err || new Error("TLS connection closed before handshake completed (" + host + ")"));
					}
					var cl = closeListeners; closeListeners = [];
					for (var i = 0; i < cl.length; i++) {
						try { cl[i](err); } catch (e) {}
					}
				}

				function emitAppData(chunk) {
					if (appDataListeners.length > 0) {
						var fn = appDataListeners[0];
						fn(chunk);
					} else {
						appDataQueue.push(chunk);
					}
				}

				function encryptAndSend(innerType, payload) {
					var inner = new Uint8Array(payload.length + 1);
					inner.set(payload, 0);
					inner[payload.length] = innerType;
					var ctLen = inner.length + 16;
					var aad = new Uint8Array([0x17, 0x03, 0x03, (ctLen >>> 8) & 0xff, ctLen & 0xff]);
					var iv = xorSeqIv(writeIv, writeSeq++);
					return writeCipher.encrypt(iv, aad, inner).then(function (ct) {
						var rec = new Uint8Array(5 + ct.length);
						rec.set(aad, 0);
						rec.set(ct, 5);
						wispStream.send(rec);
					});
				}

				function handleHandshakeMessage(hsMsg) {
					var hsType = hsMsg[0];
					var body = hsMsg.subarray(4);
					if (state === "wait_sh") {
						if (hsType !== 0x02) {
							throw new Error("Expected ServerHello (0x02), got 0x" + hsType.toString(16));
						}
						var parsed = parseServerHello(body);
						transcript.push(hsMsg);
						var chShHash = sha256(concatBytes(transcript));
						var shared = x25519(clientPriv, parsed.serverPub);
						var zero32 = new Uint8Array(32);
						var early = hkdfExtract(zero32, zero32);
						var derived = deriveSecret(early, "derived", sha256(new Uint8Array(0)));
						handshakeSecret = hkdfExtract(derived, shared);
						clientHsSecret = deriveSecret(handshakeSecret, "c hs traffic", chShHash);
						serverHsSecret = deriveSecret(handshakeSecret, "s hs traffic", chShHash);
						var sKey = hkdfExpandLabel(serverHsSecret, "key", null, 16);
						var sIv = hkdfExpandLabel(serverHsSecret, "iv", null, 12);
						var cKey = hkdfExpandLabel(clientHsSecret, "key", null, 16);
						var cIv = hkdfExpandLabel(clientHsSecret, "iv", null, 12);
						return Promise.all([
							makeAes128Gcm(sKey, forcePureAes),
							makeAes128Gcm(cKey, forcePureAes)
						]).then(function (ciphers) {
							readCipher = ciphers[0]; readIv = sIv; readSeq = 0;
							writeCipher = ciphers[1]; writeIv = cIv; writeSeq = 0;
							state = "wait_hs";
						});
					}
					if (state === "wait_hs") {
						if (hsType === 0x0b) { // Certificate (11)
							if (body.length < 4) { throw new Error("TLS Certificate message too short"); }
							var cpos = 0;
							var reqCtxLen = body[cpos++];
							cpos += reqCtxLen;
							if (cpos + 3 > body.length) { throw new Error("TLS Certificate list truncated"); }
							var listLen = (body[cpos] << 16) | (body[cpos + 1] << 8) | body[cpos + 2];
							cpos += 3;
							if (listLen < 5 || cpos + listLen > body.length) {
								throw new Error("TLS Certificate list empty or truncated");
							}
							var certLen = (body[cpos] << 16) | (body[cpos + 1] << 8) | body[cpos + 2];
							cpos += 3;
							if (certLen <= 0 || cpos + certLen > body.length) {
								throw new Error("TLS leaf certificate truncated");
							}
							var leafDer = body.subarray(cpos, cpos + certLen);
							var leaf = parseX509Cert(leafDer);
							var nowMs = Date.now();
							if (nowMs < leaf.notBefore || nowMs > leaf.notAfter) {
								throw new Error("TLS certificate expired or not yet valid (" + host + ")");
							}
							if (!matchTlsHostname(host, leaf)) {
								throw new Error("TLS certificate hostname mismatch for " + host);
							}
							serverLeafCert = leaf;
							transcript.push(hsMsg);
							return Promise.resolve();
						}
						if (hsType === 0x0d) { // CertificateRequest (13)
							certRequested = true;
							if (body.length >= 1 && 1 + body[0] <= body.length) {
								certRequestCtx = new Uint8Array(body.subarray(1, 1 + body[0]));
							} else {
								certRequestCtx = new Uint8Array(0);
							}
							transcript.push(hsMsg);
							return Promise.resolve();
						}
						if (hsType === 0x0f) { // CertificateVerify (15)
							if (!serverLeafCert) {
								throw new Error("TLS CertificateVerify received before Certificate");
							}
							if (body.length < 4) { throw new Error("TLS CertificateVerify too short"); }
							var sigScheme = (body[0] << 8) | body[1];
							var sigLen = (body[2] << 8) | body[3];
							if (4 + sigLen > body.length) {
								throw new Error("TLS CertificateVerify signature truncated");
							}
							var sigBytes = body.subarray(4, 4 + sigLen);
							var cvTranscriptHash = sha256(concatBytes(transcript));
							transcript.push(hsMsg);
							return verifyCertSignature(serverLeafCert.spkiDer, sigScheme, cvTranscriptHash, sigBytes).then(function () {
								certVerified = true;
							});
						}
						if (hsType === 0x14) { // Server Finished
							if (!serverLeafCert || !certVerified) {
								throw new Error("TLS 1.3 server skipped Certificate or CertificateVerify");
							}
							var beforeFinHash = sha256(concatBytes(transcript));
							var finishedKey = hkdfExpandLabel(serverHsSecret, "finished", null, 32);
							var expectedVerify = hmacSha256(finishedKey, beforeFinHash);
							if (!ctEqual(body, expectedVerify)) {
								throw new Error("TLS 1.3 Server Finished verification failed");
							}
							transcript.push(hsMsg);
							var fullHash = sha256(concatBytes(transcript));
							var zero32b = new Uint8Array(32);
							var derived2 = deriveSecret(handshakeSecret, "derived", sha256(new Uint8Array(0)));
							var masterSecret = hkdfExtract(derived2, zero32b);
							var cAppSecret = deriveSecret(masterSecret, "c ap traffic", fullHash);
							var sAppSecret = deriveSecret(masterSecret, "s ap traffic", fullHash);
							var cAppKey = hkdfExpandLabel(cAppSecret, "key", null, 16);
							var cAppIv = hkdfExpandLabel(cAppSecret, "iv", null, 12);
							var sAppKey = hkdfExpandLabel(sAppSecret, "key", null, 16);
							var sAppIv = hkdfExpandLabel(sAppSecret, "iv", null, 12);

							// Send dummy ChangeCipherSpec for middlebox compatibility
							wispStream.send(wrapTlsRecord(0x14, 0x03, new Uint8Array([0x01])));

							var sendClientFlight;
							var clientFinTranscriptHash = fullHash;
							if (certRequested) {
								// RFC 8446 §4.4.2: send empty client Certificate message before Client Finished
								var certBodyLen = 1 + certRequestCtx.length + 3;
								var emptyClientCert = new Uint8Array(4 + certBodyLen);
								emptyClientCert[0] = 0x0b;
								emptyClientCert[1] = (certBodyLen >>> 16) & 0xff;
								emptyClientCert[2] = (certBodyLen >>> 8) & 0xff;
								emptyClientCert[3] = certBodyLen & 0xff;
								emptyClientCert[4] = certRequestCtx.length & 0xff;
								if (certRequestCtx.length > 0) { emptyClientCert.set(certRequestCtx, 5); }
								transcript.push(emptyClientCert);
								clientFinTranscriptHash = sha256(concatBytes(transcript));
								var cFinKeyReq = hkdfExpandLabel(clientHsSecret, "finished", null, 32);
								var cFinVerifyReq = hmacSha256(cFinKeyReq, clientFinTranscriptHash);
								var cFinMsgReq = new Uint8Array(4 + 32);
								cFinMsgReq[0] = 0x14; cFinMsgReq[3] = 32;
								cFinMsgReq.set(cFinVerifyReq, 4);
								sendClientFlight = encryptAndSend(0x16, emptyClientCert).then(function () {
									return encryptAndSend(0x16, cFinMsgReq);
								});
							} else {
								var cFinKey = hkdfExpandLabel(clientHsSecret, "finished", null, 32);
								var cFinVerify = hmacSha256(cFinKey, clientFinTranscriptHash);
								var cFinMsg = new Uint8Array(4 + 32);
								cFinMsg[0] = 0x14; cFinMsg[3] = 32;
								cFinMsg.set(cFinVerify, 4);
								sendClientFlight = encryptAndSend(0x16, cFinMsg);
							}

							return sendClientFlight.then(function () {
								return Promise.all([
									makeAes128Gcm(sAppKey, forcePureAes),
									makeAes128Gcm(cAppKey, forcePureAes)
								]);
							}).then(function (appCiphers) {
								appReadCipher = appCiphers[0]; appReadIv = sAppIv;
								appWriteCipher = appCiphers[1]; appWriteIv = cAppIv;
								readCipher = appReadCipher; readIv = appReadIv; readSeq = 0;
								writeCipher = appWriteCipher; writeIv = appWriteIv; writeSeq = 0;
								transcript = [];
								state = "open";
								clearTimeout(hsTimer);
								if (!handshakeSettled) {
									handshakeSettled = true;
									resolveConn(conn);
								}
							});
						} else {
							// EncryptedExtensions (8) or other handshake messages
							transcript.push(hsMsg);
							return Promise.resolve();
						}
					}
					// Post-handshake messages (e.g. NewSessionTicket type 4): ignore cleanly
					return Promise.resolve();
				}

				function drainHandshakeBytes(bytes) {
					hsFragBuf = hsFragBuf.length ? concatBytes([hsFragBuf, bytes]) : bytes;
					var chain = Promise.resolve();
					function next() {
						if (state === "closed" || hsFragBuf.length < 4) { return Promise.resolve(); }
						var mlen = (hsFragBuf[1] << 16) | (hsFragBuf[2] << 8) | hsFragBuf[3];
						if (hsFragBuf.length < 4 + mlen) { return Promise.resolve(); }
						var msg = hsFragBuf.subarray(0, 4 + mlen);
						hsFragBuf = hsFragBuf.subarray(4 + mlen);
						return Promise.resolve().then(function () {
							return handleHandshakeMessage(msg);
						}).then(next);
					}
					return chain.then(next);
				}

				function processRecord(recType, header, payload) {
					if (state === "closed") { return Promise.resolve(); }
					if (recType === 0x14) { // ChangeCipherSpec
						return Promise.resolve();
					}
					if (recType === 0x15) { // Plaintext Alert
						var desc = payload.length >= 2 ? payload[1] : 0;
						failConn(new Error("TLS alert " + desc));
						return Promise.resolve();
					}
					if (recType === 0x16) { // Plaintext Handshake
						return drainHandshakeBytes(payload);
					}
					if (recType === 0x17) { // Encrypted TLSInnerPlaintext
						if (!readCipher) {
							failConn(new Error("Unexpected encrypted record before handshake keys"));
							return Promise.resolve();
						}
						var iv = xorSeqIv(readIv, readSeq++);
						return readCipher.decrypt(iv, header, payload).then(function (plain) {
							var end = plain.length - 1;
							while (end >= 0 && plain[end] === 0) { end--; }
							if (end < 0) { throw new Error("Empty TLS inner plaintext"); }
							var innerType = plain[end];
							var content = plain.subarray(0, end);
							if (innerType === 0x16) { // Encrypted Handshake
								return drainHandshakeBytes(content);
							}
							if (innerType === 0x17) { // Application Data
								emitAppData(content);
								return;
							}
							if (innerType === 0x15) { // Encrypted Alert
								var alertLevel = content.length >= 1 ? content[0] : 2;
								var alertDesc = content.length >= 2 ? content[1] : 0;
								if (alertDesc === 0) {
									failConn(null); // clean close_notify EOF
								} else {
									failConn(new Error("TLS encrypted alert level=" + alertLevel + " desc=" + alertDesc));
								}
							}
						});
					}
					return Promise.resolve();
				}

				function drainRecords() {
					var records = [];
					while (rawBuf.length >= 5) {
						var rtype = rawBuf[0];
						var rlen = (rawBuf[3] << 8) | rawBuf[4];
						if (rlen > 18432) {
							failConn(new Error("TLS record overflow: " + rlen));
							return;
						}
						if (rawBuf.length < 5 + rlen) { break; }
						var hdr = rawBuf.subarray(0, 5);
						var pay = rawBuf.subarray(5, 5 + rlen);
						rawBuf = rawBuf.subarray(5 + rlen);
						records.push([rtype, hdr, pay]);
					}
					for (var i = 0; i < records.length; i++) {
						(function (rec) {
							processing = processing.then(function () {
								return processRecord(rec[0], rec[1], rec[2]);
							}).catch(function (err) {
								failConn(err);
							});
						})(records[i]);
					}
				}

				wispStream.onData = function (chunk) {
					if (state === "closed") { return; }
					rawBuf = rawBuf.length ? concatBytes([rawBuf, chunk]) : new Uint8Array(chunk);
					drainRecords();
				};

				wispStream.onClose = function (reason) {
					failConn(reason === "eof" ? null : new Error("Relay stream closed: " + reason));
				};

				var sendChain = Promise.resolve();
				var conn = {
					host: host,
					port: port,
					carrier: carrier,
					isOpen: function () { return state === "open"; },
					hasUnreadData: function () { return appDataQueue.length > 0; },
					write: function (bytes) {
						if (state !== "open") { return Promise.reject(new Error("TLS connection not open")); }
						sendChain = sendChain.then(function () {
							var p = Promise.resolve();
							var off = 0;
							while (off < bytes.length) {
								(function (slice) {
									p = p.then(function () { return encryptAndSend(0x17, slice); });
								})(bytes.subarray(off, Math.min(off + 16384, bytes.length)));
								off += 16384;
							}
							return p;
						});
						return sendChain;
					},
					setConsumer: function (onChunk, onClose) {
						appDataListeners = onChunk ? [onChunk] : [];
						closeListeners = onClose ? [onClose] : [];
						if (onChunk && appDataQueue.length) {
							var q = appDataQueue; appDataQueue = [];
							for (var i = 0; i < q.length; i++) { onChunk(q[i]); }
						}
						if (state === "closed" && onClose) {
							onClose(null);
						}
					},
					close: function () {
						if (state === "open") {
							try { encryptAndSend(0x15, new Uint8Array([1, 0])).catch(function () {}); } catch (e) {}
						}
						failConn(null);
					}
				};

				// Kick off ClientHello
				try {
					var ch = buildClientHello(host, clientRandom, legacySid, clientPub);
					transcript.push(ch);
					wispStream.send(wrapTlsRecord(0x16, 0x01, ch));
				} catch (err) {
					failConn(err);
				}
			});
		});
	}

	var connPools = Object.create(null); // host -> { idle: [], active: 0, max: N, queue: [] }

	function getPool(host) {
		var p = connPools[host];
		if (!p) {
			p = connPools[host] = {
				idle: [],
				active: 0,
				max: host === "cdn.modrinth.com" ? 3 : 2,
				queue: []
			};
		}
		return p;
	}

	function acquireTls(host, port) {
		var pool = getPool(host);
		while (pool.idle.length) {
			var entry = pool.idle.pop();
			clearTimeout(entry.timer);
			if (entry.conn.isOpen() && !entry.conn.carrier.closed) {
				pool.active++;
				return Promise.resolve(entry.conn);
			}
			entry.conn.close();
		}
		if (pool.active >= pool.max) {
			return new Promise(function (resolve, reject) {
				pool.queue.push({ resolve: resolve, reject: reject, host: host, port: port });
			});
		}
		pool.active++;
		return getCarrier().then(function (carrier) {
			return openTls13Connection(carrier, host, port, false);
		}).catch(function (err) {
			pool.active--;
			drainPoolQueue(pool);
			throw err;
		});
	}

	function releaseTls(host, conn, reusable) {
		var pool = getPool(host);
		conn.setConsumer(null, null);
		pool.active = Math.max(0, pool.active - 1);
		if (reusable && conn.isOpen() && !conn.carrier.closed && (!conn.hasUnreadData || !conn.hasUnreadData())) {
			if (pool.queue.length) {
				var next = pool.queue.shift();
				pool.active++;
				next.resolve(conn);
				return;
			}
			var item = { conn: conn, timer: 0 };
			item.timer = setTimeout(function () {
				var idx = pool.idle.indexOf(item);
				if (idx >= 0) { pool.idle.splice(idx, 1); }
				conn.close();
			}, IDLE_CONN_MS);
			pool.idle.push(item);
			return;
		}
		conn.close();
		drainPoolQueue(pool);
	}

	function drainPoolQueue(pool) {
		while (pool.queue.length && pool.active < pool.max) {
			var next = pool.queue.shift();
			pool.active++;
			(function (item) {
				getCarrier().then(function (carrier) {
					return openTls13Connection(carrier, item.host, item.port, false);
				}).then(item.resolve, function (err) {
					pool.active = Math.max(0, pool.active - 1);
					item.reject(err);
					drainPoolQueue(pool);
				});
			})(next);
		}
	}

	function gunzip(u8, maxBytes) {
		if (typeof DecompressionStream !== "function") {
			return Promise.reject(new Error("DecompressionStream unavailable"));
		}
		var limit = maxBytes || MAX_API_BYTES;
		var ds = new DecompressionStream("gzip");
		var w = ds.writable.getWriter();
		var r = ds.readable.getReader();
		w.write(u8).catch(function () {});
		w.close().catch(function () {});
		var chunks = [];
		var total = 0;
		function pump() {
			return r.read().then(function (res) {
				if (res.done) { return concatBytes(chunks); }
				if (res.value && res.value.length) {
					total += res.value.length;
					if (total > limit) {
						try { r.cancel().catch(function () {}); } catch (e) {}
						try { w.abort().catch(function () {}); } catch (e2) {}
						throw new Error("Decompressed response exceeded max size (" + limit + " bytes)");
					}
					chunks.push(res.value);
				}
				return pump();
			});
		}
		return pump();
	}

	function findCrlfCrlf(u8) {
		for (var i = 0; i <= u8.length - 4; i++) {
			if (u8[i] === 13 && u8[i + 1] === 10 && u8[i + 2] === 13 && u8[i + 3] === 10) {
				return i;
			}
		}
		return -1;
	}

	function findCrlf(u8, from) {
		for (var i = from; i <= u8.length - 2; i++) {
			if (u8[i] === 13 && u8[i + 1] === 10) { return i; }
		}
		return -1;
	}

	function isAllowedUrl(urlStr, allowExternalMrpack) {
		try {
			var u = new URL(urlStr);
			if (u.protocol !== "https:") { return false; }
			var h = u.hostname.toLowerCase();
			if (ALLOWED_HOSTS[h] || h.endsWith(".modrinth.com")) { return true; }
			if (allowExternalMrpack) {
				if (ALLOWED_MRPACK_HOSTS[h] || h.endsWith(".githubusercontent.com") || h.endsWith(".github.com")) {
					return true;
				}
			}
			return false;
		} catch (e) {
			return false;
		}
	}

	function isModrinthHost(urlStr) {
		try {
			var u = new URL(urlStr);
			var h = u.hostname.toLowerCase();
			return !!(ALLOWED_HOSTS[h] || h.endsWith(".modrinth.com"));
		} catch (e) {
			return false;
		}
	}

	function isNoCorsHost(urlStr) {
		try {
			var u = new URL(urlStr);
			var h = u.hostname.toLowerCase();
			return !!(NO_CORS_HOSTS[h] || h.endsWith(".github.com"));
		} catch (e) {
			return false;
		}
	}

	function isBrowserRuntime() {
		return typeof window !== "undefined" && typeof document !== "undefined";
	}

	function isLocalhostOrigin() {
		try {
			if (typeof location === "undefined" || !location) { return false; }
			var proto = String(location.protocol || "").toLowerCase();
			if (proto !== "http:" && proto !== "https:") { return false; }
			var host = String(location.hostname || "").toLowerCase();
			return host === "localhost" || host === "127.0.0.1" || host === "[::1]";
		} catch (e) {
			return false;
		}
	}

	function hasIwaTcpSocket() {
		return typeof G.TCPSocket === "function";
	}

	function createIwaTcpCarrier() {
		return {
			relayUrl: "iwa-tcp://direct",
			relayLabel: "Direct IWA TCP",
			kind: "iwa-tcp",
			readyState: 1,
			closed: false,
			openTcpStream: function (host, port) {
				if (!hasIwaTcpSocket()) {
					return Promise.reject(new Error("IWA TCPSocket unavailable"));
				}
				var sock;
				try {
					sock = new G.TCPSocket(host, port, { noDelay: true });
				} catch (e) {
					return Promise.reject(e);
				}
				return sock.opened.then(function (info) {
					var reader = info.readable.getReader();
					var writer = info.writable.getWriter();
					var writeChain = Promise.resolve();
					var stream = {
						closed: false,
						onData: function () {},
						onClose: function () {},
						send: function (bytes) {
							if (stream.closed) { throw new Error("IWA TCP stream closed"); }
							var copy = new Uint8Array(bytes);
							writeChain = writeChain.then(function () {
								if (stream.closed) { return; }
								return writer.write(copy);
							}).catch(function () {});
						},
						close: function () {
							if (stream.closed) { return; }
							stream.closed = true;
							try { reader.cancel().catch(function () {}); } catch (e) {}
							try { writer.close().catch(function () {}); } catch (e2) {}
							try { sock.close().catch(function () {}); } catch (e3) {}
						}
					};
					function readLoop() {
						reader.read().then(function (step) {
							if (stream.closed) { return; }
							if (step.done) {
								stream.closed = true;
								try { stream.onClose("eof"); } catch (e) {}
								return;
							}
							if (step.value && step.value.length) {
								try { stream.onData(step.value); } catch (e) {}
							}
							readLoop();
						}, function (err) {
							if (stream.closed) { return; }
							stream.closed = true;
							try { stream.onClose(String(err && err.message ? err.message : err)); } catch (e) {}
						});
					}
					Promise.resolve().then(readLoop);
					return stream;
				});
			}
		};
	}

	function isAllowedModpackFileUrl(urlStr) {
		return isAllowedUrl(urlStr, true);
	}

	function shallowCloneOpts(opts, extraKey, extraVal) {
		var out = {};
		if (opts && typeof opts === "object") {
			var ks = Object.keys(opts);
			for (var i = 0; i < ks.length; i++) {
				out[ks[i]] = opts[ks[i]];
			}
		}
		if (extraKey) { out[extraKey] = extraVal; }
		return out;
	}

	function delayMs(ms) {
		return new Promise(function (resolve) {
			setTimeout(resolve, ms);
		});
	}

	function relayHttpGetOnce(urlStr, opts) {
		var u = new URL(urlStr);
		var host = u.hostname.toLowerCase();
		var port = u.port ? (parseInt(u.port, 10) || 443) : 443;
		var path = (u.pathname || "/") + (u.search || "");
		var maxBytes = (opts && opts.maxBytes) || MAX_API_BYTES;
		var timeoutMs = (opts && opts.timeoutMs) || REQUEST_TIMEOUT_MS;
		var wantGzip = !!(opts && opts.gzip && typeof DecompressionStream === "function");
		var onProgress = opts && opts.onProgress;

		var useIwaDirect = !!(opts && opts._iwaDirect);
		var tlsPromise = useIwaDirect
			? openTls13Connection(createIwaTcpCarrier(), host, port, false)
			: acquireTls(host, port);

		return tlsPromise.then(function (conn) {
			return new Promise(function (resolve, reject) {
				var settled = false;
				var buf = new Uint8Array(0);
				var headersParsed = false;
				var status = 0;
				var headers = Object.create(null);
				var chunked = false;
				var contentLength = -1;
				var connClose = false;
				var bodyParts = [];
				var fixedBody = null;
				var bodyBytes = 0;
				var chunkNeed = -1; // -1 = reading size line, >=0 = reading chunk payload + CRLF
				var chunkTrailer = false;

				var timer = setTimeout(function () {
					finish(new Error("Relay HTTP request timed out"), null, false);
				}, timeoutMs);

				function resetTimer() {
					clearTimeout(timer);
					timer = setTimeout(function () {
						finish(new Error("Relay HTTP read stalled"), null, false);
					}, timeoutMs);
				}

				function finish(err, body, reusable) {
					if (settled) { return; }
					settled = true;
					clearTimeout(timer);
					bodyParts.length = 0;
					fixedBody = null;
					if (useIwaDirect) {
						try { conn.close(); } catch (eClose) {}
					} else {
						releaseTls(host, conn, reusable && !err && !connClose && buf.length === 0);
					}
					if (err) { reject(err); return; }
					var ce = headers["content-encoding"] || "";
					var resMeta = {
						status: status,
						headers: headers,
						relayLabel: conn.carrier.relayLabel,
						transport: conn.carrier.kind
					};
					if (ce.toLowerCase() === "gzip" && body.length > 0) {
						gunzip(body, maxBytes).then(function (plain) {
							resMeta.body = plain;
							resolve(resMeta);
						}, reject);
					} else {
						resMeta.body = body;
						resolve(resMeta);
					}
				}

				function appendBody(slice) {
					if (!slice.length) { return; }
					var nextBytes = bodyBytes + slice.length;
					if (nextBytes > maxBytes) {
						var szErr = new Error("File too large (exceeds " + Math.floor(maxBytes / 1048576) + " MB limit)");
						szErr._noRetry = true;
						finish(szErr, null, false);
						return;
					}
					if (fixedBody !== null) {
						fixedBody.set(slice, bodyBytes);
					} else {
						bodyParts.push(new Uint8Array(slice));
					}
					bodyBytes = nextBytes;
					if (onProgress) {
						try { onProgress(bodyBytes, contentLength); } catch (e) {}
					}
				}

				function pumpBuffer() {
					if (settled) { return; }
					if (!headersParsed) {
						var sep = findCrlfCrlf(buf);
						if (sep < 0) {
							if (buf.length > 32768) { finish(new Error("HTTP headers too large"), null, false); }
							return;
						}
						var headText = utf8ToStr(buf.subarray(0, sep));
						buf = buf.subarray(sep + 4);
						var lines = headText.split("\r\n");
						var statusMatch = /^HTTP\/1\.[01]\s+(\d{3})/.exec(lines[0] || "");
						if (!statusMatch) { finish(new Error("Malformed HTTP status line"), null, false); return; }
						status = parseInt(statusMatch[1], 10);
						for (var i = 1; i < lines.length; i++) {
							var colon = lines[i].indexOf(":");
							if (colon > 0) {
								var k = lines[i].slice(0, colon).trim().toLowerCase();
								var v = lines[i].slice(colon + 1).trim();
								headers[k] = v;
							}
						}
						var te = (headers["transfer-encoding"] || "").toLowerCase();
						chunked = te.indexOf("chunked") >= 0;
						if (!chunked && headers["content-length"] !== undefined) {
							contentLength = parseInt(headers["content-length"], 10);
							if (!(contentLength >= 0)) { contentLength = -1; }
						}
						connClose = (headers["connection"] || "").toLowerCase().indexOf("close") >= 0;
						headersParsed = true;
						if (status === 204 || status === 304) {
							finish(null, new Uint8Array(0), !connClose && buf.length === 0);
							return;
						}
						if (opts && opts.range && status !== 206 && !(status >= 301 && status <= 308)) {
							finish(null, new Uint8Array(0), false);
							return;
						}
						if (!chunked && contentLength >= 0) {
							if (contentLength > maxBytes) {
								var szHdrErr = new Error("File too large (" + Math.ceil(contentLength / 1048576)
									+ " MB > " + Math.floor(maxBytes / 1048576) + " MB limit)");
								szHdrErr._noRetry = true;
								finish(szHdrErr, null, false);
								return;
							}
							fixedBody = new Uint8Array(contentLength);
						}
					}
					if (chunked) {
						while (!settled) {
							if (chunkTrailer) {
								if (buf.length >= 2 && buf[0] === 13 && buf[1] === 10) {
									buf = buf.subarray(2);
									finish(null, concatBytes(bodyParts), !connClose && buf.length === 0);
									return;
								}
								var trEnd = findCrlfCrlf(buf);
								if (trEnd >= 0) {
									buf = buf.subarray(trEnd + 4);
									finish(null, concatBytes(bodyParts), !connClose && buf.length === 0);
									return;
								}
								if (buf.length > 32768) {
									finish(new Error("HTTP chunk trailers too large"), null, false);
									return;
								}
								return;
							}
							if (chunkNeed === -2) {
								if (buf.length < 2) { return; }
								if (buf[0] !== 13 || buf[1] !== 10) {
									finish(new Error("Malformed HTTP chunk terminator"), null, false);
									return;
								}
								buf = buf.subarray(2);
								chunkNeed = -1;
								continue;
							}
							if (chunkNeed < 0) {
								var nl = findCrlf(buf, 0);
								if (nl < 0) { return; }
								var szStr = utf8ToStr(buf.subarray(0, nl)).split(";")[0].trim();
								var sz = parseInt(szStr, 16);
								if (!(sz >= 0)) { finish(new Error("Invalid HTTP chunk size"), null, false); return; }
								buf = buf.subarray(nl + 2);
								if (sz === 0) {
									// Drain mandatory trailing CRLF (or trailers ending in CRLFCRLF) before releasing socket
									chunkTrailer = true;
									continue;
								}
								chunkNeed = sz;
							}
							if (buf.length === 0) { return; }
							var cTake = Math.min(chunkNeed, buf.length);
							appendBody(buf.subarray(0, cTake));
							buf = buf.subarray(cTake);
							chunkNeed -= cTake;
							if (chunkNeed === 0) {
								chunkNeed = -2;
							}
						}
					} else if (contentLength >= 0) {
						var rem = contentLength - bodyBytes;
						if (rem > 0 && buf.length > 0) {
							var take = Math.min(rem, buf.length);
							appendBody(buf.subarray(0, take));
							buf = buf.subarray(take);
						}
						if (bodyBytes >= contentLength) {
							finish(null, fixedBody, !connClose && buf.length === 0);
						}
					} else {
						if (buf.length > 0) {
							appendBody(buf);
							buf = new Uint8Array(0);
						}
					}
				}

				conn.setConsumer(
					function (chunk) {
						resetTimer();
						buf = buf.length ? concatBytes([buf, chunk]) : chunk;
						pumpBuffer();
					},
					function (err) {
						if (settled) { return; }
						if (!err && headersParsed && !chunked && contentLength < 0) {
							finish(null, concatBytes(bodyParts), false);
						} else {
							finish(err || new Error("Connection closed before HTTP response completed"), null, false);
						}
					}
				);

				var reqLines = [
					"GET " + path + " HTTP/1.1",
					"Host: " + host,
					"User-Agent: " + USER_AGENT,
					"Accept: " + ((opts && opts.accept) || "*/*"),
					"Accept-Encoding: " + (wantGzip ? "gzip" : "identity")
				];
				if (opts && opts.range) {
					reqLines.push("Range: " + String(opts.range));
				}
				reqLines.push("Connection: keep-alive", "", "");
				conn.write(strToUtf8(reqLines.join("\r\n"))).catch(function (err) {
					finish(err, null, false);
				});
			});
		});
	}

	function makeSizeLimitError(actualBytes, maxBytes) {
		var limitMb = Math.max(1, Math.floor(maxBytes / 1048576));
		var msg = actualBytes > 0
			? ("File too large (" + Math.ceil(actualBytes / 1048576) + " MB > " + limitMb + " MB limit)")
			: ("File too large (exceeds " + limitMb + " MB limit)");
		var err = new Error(msg);
		err._noRetry = true;
		return err;
	}

	function readFetchBodyStreamed(resp, hdrs, maxBytes, onProgress, resetTimer, clearTimer, setOnStall, relayLabel, transport) {
		var total = parseInt(hdrs["content-length"] || "0", 10) || 0;
		if (total > maxBytes) {
			clearTimer();
			try { if (resp.body && typeof resp.body.cancel === "function") { resp.body.cancel(); } } catch (e) {}
			return Promise.reject(makeSizeLimitError(total, maxBytes));
		}
		return new Promise(function (resolve, reject) {
			var settled = false;
			var reader = null;
			var fixedBuf = null;
			var chunks = [];
			function doneOk(val) {
				if (settled) { return; }
				settled = true;
				clearTimer();
				fixedBuf = null;
				chunks.length = 0;
				resolve(val);
			}
			function doneErr(err) {
				if (settled) { return; }
				settled = true;
				clearTimer();
				fixedBuf = null;
				chunks.length = 0;
				reject(err);
			}
			if (typeof setOnStall === "function") {
				setOnStall(function () {
					if (settled) { return; }
					try {
						if (reader) {
							reader.cancel().catch(function () {});
						} else if (resp.body && typeof resp.body.cancel === "function") {
							resp.body.cancel().catch(function () {});
						}
					} catch (e) {}
					var stallErr = new Error("Download timed out (stalled)");
					stallErr._timedOut = true;
					doneErr(stallErr);
				});
			}
			if (resp.body && typeof resp.body.getReader === "function") {
				reader = resp.body.getReader();
				if (total > 0 && total <= maxBytes) {
					try { fixedBuf = new Uint8Array(total); } catch (eAlloc) { fixedBuf = null; }
				}
				var loaded = 0;
				function pump() {
					if (settled) { return; }
					reader.read().then(function (step) {
						if (settled) { return; }
						if (step.done) {
							var outBody;
							if (fixedBuf !== null) {
								outBody = (loaded === fixedBuf.length) ? fixedBuf : fixedBuf.subarray(0, loaded);
							} else {
								outBody = concatBytes(chunks);
							}
							doneOk({
								status: resp.status,
								headers: hdrs,
								body: outBody,
								relayLabel: relayLabel,
								transport: transport
							});
							return;
						}
						var val = step.value;
						if (val && val.length) {
							resetTimer();
							var nextLoaded = loaded + val.length;
							if (nextLoaded > maxBytes) {
								try { reader.cancel().catch(function () {}); } catch (e) {}
								doneErr(makeSizeLimitError(nextLoaded, maxBytes));
								return;
							}
							if (fixedBuf !== null) {
								if (nextLoaded <= fixedBuf.length) {
									fixedBuf.set(val, loaded);
								} else {
									if (loaded > 0) { chunks.push(fixedBuf.subarray(0, loaded)); }
									chunks.push(val);
									fixedBuf = null;
								}
							} else {
								chunks.push(val);
							}
							loaded = nextLoaded;
							if (onProgress) { try { onProgress(loaded, total); } catch (e) {} }
						}
						pump();
					}, function (readErr) {
						doneErr(readErr);
					});
				}
				pump();
				return;
			}
			resp.arrayBuffer().then(function (ab) {
				if (settled) { return; }
				var u8 = new Uint8Array(ab);
				if (u8.length > maxBytes) {
					doneErr(makeSizeLimitError(u8.length, maxBytes));
					return;
				}
				if (onProgress) { try { onProgress(u8.length, total || u8.length); } catch (e) {} }
				doneOk({
					status: resp.status,
					headers: hdrs,
					body: u8,
					relayLabel: relayLabel,
					transport: transport
				});
			}, function (abErr) {
				doneErr(abErr);
			});
		});
	}

	function directHttpGet(urlStr, opts) {
		var allowExt = !!(opts && opts.allowExternalMrpack);
		if (!isAllowedUrl(urlStr, allowExt)) {
			return Promise.reject(new Error("Blocked non-Modrinth host: " + urlStr));
		}
		if (typeof fetch !== "function") {
			return Promise.reject(new Error("Direct fetch unavailable"));
		}
		var defaultTimeout = (opts && opts.maxBytes && opts.maxBytes > MAX_API_BYTES) ? DOWNLOAD_TIMEOUT_MS : REQUEST_TIMEOUT_MS;
		var timeoutMs = (opts && opts.timeoutMs) || defaultTimeout;
		var maxBytes = (opts && opts.maxBytes) || MAX_API_BYTES;
		var onProgress = opts && opts.onProgress;

		function attempt(retriesLeft) {
			var ctrl = typeof AbortController === "function" ? new AbortController() : null;
			var timer = 0;
			var timedOut = false;
			var onStall = null;
			function setOnStall(fn) {
				onStall = fn;
				if (timedOut && typeof fn === "function") {
					onStall = null;
					try { fn(); } catch (e) {}
				}
			}
			function clearTimer() {
				onStall = null;
				if (timer) { clearTimeout(timer); timer = 0; }
			}
			function resetTimer() {
				if (timer) { clearTimeout(timer); timer = 0; }
				timer = setTimeout(function () {
					timedOut = true;
					try { if (ctrl) { ctrl.abort(); } } catch (e) {}
					var cb = onStall;
					onStall = null;
					if (typeof cb === "function") {
						try { cb(); } catch (e2) {}
					}
				}, timeoutMs);
			}
			resetTimer();
			var reqHdrs = null;
			if (opts && opts.accept) {
				reqHdrs = reqHdrs || {};
				reqHdrs["Accept"] = opts.accept;
			}
			if (opts && opts.range) {
				reqHdrs = reqHdrs || {};
				reqHdrs["Range"] = String(opts.range);
			}
			var fetchOpts = {
				method: "GET",
				mode: "cors",
				credentials: "omit",
				redirect: "follow",
				headers: reqHdrs || undefined
			};
			if (ctrl) { fetchOpts.signal = ctrl.signal; }
			return fetch(urlStr, fetchOpts).then(function (resp) {
				resetTimer();
				if (resp && resp.url && !isAllowedUrl(resp.url, allowExt)) {
					clearTimer();
					try { if (resp.body && typeof resp.body.cancel === "function") { resp.body.cancel(); } } catch (e) {}
					var redirErr = new Error("Blocked redirect to non-Modrinth host: " + resp.url);
					redirErr._noRetry = true;
					throw redirErr;
				}
				if (resp.status === 429 && retriesLeft > 0) {
					clearTimer();
					var resetSec = parseInt(resp.headers.get("retry-after") || resp.headers.get("x-ratelimit-reset") || "1", 10);
					var waitMs = Math.max(250, Math.min(2500, (isNaN(resetSec) ? 1 : resetSec) * 1000));
					return delayMs(waitMs).then(function () { return attempt(retriesLeft - 1); });
				}
				if (resp.status >= 500 && retriesLeft > 0) {
					clearTimer();
					return delayMs(300).then(function () { return attempt(retriesLeft - 1); });
				}
				var hdrs = Object.create(null);
				try {
					resp.headers.forEach(function (v, k) { hdrs[String(k).toLowerCase()] = v; });
				} catch (e) {}
				if (opts && opts.range && resp.status !== 206) {
					clearTimer();
					try { if (resp.body && typeof resp.body.cancel === "function") { resp.body.cancel(); } } catch (e) {}
					return {
						status: resp.status,
						headers: hdrs,
						body: new Uint8Array(0),
						relayLabel: "Direct",
						transport: "direct"
					};
				}
				return readFetchBodyStreamed(resp, hdrs, maxBytes, onProgress, resetTimer, clearTimer, setOnStall, "Direct", "direct");
			}).catch(function (err) {
				clearTimer();
				if (timedOut) {
					var toErr = new Error("Download timed out (stalled)");
					toErr._timedOut = true;
					throw toErr;
				}
				if (err && err._noRetry) {
					throw err;
				}
				if (retriesLeft > 0 && !(ctrl && ctrl.signal && ctrl.signal.aborted)) {
					return delayMs(200).then(function () { return attempt(retriesLeft - 1); });
				}
				throw err;
			});
		}
		return attempt(1);
	}

	var localProxyProbePromise = null;
	var localProxyAvailable = null;

	function probeLocalModProxy() {
		if (localProxyAvailable !== null) {
			return Promise.resolve(localProxyAvailable);
		}
		if (!isBrowserRuntime() || !isLocalhostOrigin() || typeof fetch !== "function") {
			localProxyAvailable = false;
			return Promise.resolve(false);
		}
		if (localProxyProbePromise) {
			return localProxyProbePromise;
		}
		var ctrl = typeof AbortController === "function" ? new AbortController() : null;
		var timer = ctrl ? setTimeout(function () { try { ctrl.abort(); } catch (e) {} }, 2500) : 0;
		var pOpts = { method: "GET", credentials: "omit", cache: "no-store" };
		if (ctrl) { pOpts.signal = ctrl.signal; }
		localProxyProbePromise = fetch("/__mod_proxy?ping=1", pOpts).then(function (r) {
			if (timer) { clearTimeout(timer); }
			if (!r) {
				localProxyAvailable = false;
				localProxyProbePromise = null;
				return false;
			}
			if (r.status === 204) {
				localProxyAvailable = true;
				localProxyProbePromise = null;
				return true;
			}
			if (r.status === 200) {
				var ct = "";
				try { ct = String((r.headers && r.headers.get && r.headers.get("content-type")) || ""); } catch (eCt) {}
				if (ct.toLowerCase().indexOf("json") >= 0 && typeof r.json === "function") {
					return r.json().then(function (j) {
						var ok = !!(j && j.ok === true);
						localProxyAvailable = ok;
						localProxyProbePromise = null;
						return ok;
					}, function () {
						localProxyAvailable = false;
						localProxyProbePromise = null;
						return false;
					});
				}
			}
			localProxyAvailable = false;
			localProxyProbePromise = null;
			return false;
		}, function () {
			if (timer) { clearTimeout(timer); }
			localProxyAvailable = false;
			localProxyProbePromise = null;
			return false;
		});
		return localProxyProbePromise;
	}

	function localProxyHttpGet(urlStr, opts) {
		var allowExt = !!(opts && opts.allowExternalMrpack);
		if (!isAllowedUrl(urlStr, allowExt)) {
			return Promise.reject(new Error("Blocked non-Modrinth host: " + urlStr));
		}
		if (typeof fetch !== "function") {
			return Promise.reject(new Error("Local proxy fetch unavailable"));
		}
		var defaultTimeout = (opts && opts.maxBytes && opts.maxBytes > MAX_API_BYTES) ? DOWNLOAD_TIMEOUT_MS : REQUEST_TIMEOUT_MS;
		var timeoutMs = (opts && opts.timeoutMs) || defaultTimeout;
		var maxBytes = (opts && opts.maxBytes) || MAX_API_BYTES;
		var onProgress = opts && opts.onProgress;
		var proxyUrl = "/__mod_proxy?url=" + encodeURIComponent(urlStr);

		function attempt(retriesLeft) {
			var ctrl = typeof AbortController === "function" ? new AbortController() : null;
			var timer = 0;
			var timedOut = false;
			var onStall = null;
			function setOnStall(fn) {
				onStall = fn;
				if (timedOut && typeof fn === "function") {
					onStall = null;
					try { fn(); } catch (e) {}
				}
			}
			function clearTimer() {
				onStall = null;
				if (timer) { clearTimeout(timer); timer = 0; }
			}
			function resetTimer() {
				if (timer) { clearTimeout(timer); timer = 0; }
				timer = setTimeout(function () {
					timedOut = true;
					try { if (ctrl) { ctrl.abort(); } } catch (e) {}
					var cb = onStall;
					onStall = null;
					if (typeof cb === "function") {
						try { cb(); } catch (e2) {}
					}
				}, timeoutMs);
			}
			resetTimer();
			var reqHdrs = null;
			if (opts && opts.range) {
				reqHdrs = { "Range": String(opts.range) };
			}
			var fetchOpts = {
				method: "GET",
				credentials: "omit",
				cache: "no-store",
				headers: reqHdrs || undefined
			};
			if (ctrl) { fetchOpts.signal = ctrl.signal; }
			return fetch(proxyUrl, fetchOpts).then(function (resp) {
				resetTimer();
				if (resp.status === 404 || resp.status === 405) {
					clearTimer();
					localProxyAvailable = false;
					var unavailErr = new Error("Local mod proxy unavailable (HTTP " + resp.status + ")");
					unavailErr._proxyUnavailable = true;
					throw unavailErr;
				}
				if (resp.status >= 500 && retriesLeft > 0) {
					clearTimer();
					return delayMs(300).then(function () { return attempt(retriesLeft - 1); });
				}
				var hdrs = Object.create(null);
				try {
					resp.headers.forEach(function (v, k) { hdrs[String(k).toLowerCase()] = v; });
				} catch (e) {}
				if (opts && opts.range && resp.status !== 206) {
					clearTimer();
					try { if (resp.body && typeof resp.body.cancel === "function") { resp.body.cancel(); } } catch (e) {}
					return {
						status: resp.status,
						headers: hdrs,
						body: new Uint8Array(0),
						relayLabel: "Local Proxy",
						transport: "local-proxy"
					};
				}
				return readFetchBodyStreamed(resp, hdrs, maxBytes, onProgress, resetTimer, clearTimer, setOnStall, "Local Proxy", "local-proxy");
			}).catch(function (err) {
				clearTimer();
				if (timedOut) {
					var toErr = new Error("Download timed out (stalled)");
					toErr._timedOut = true;
					throw toErr;
				}
				if (err && (err._noRetry || err._proxyUnavailable)) {
					throw err;
				}
				if (retriesLeft > 0 && !(ctrl && ctrl.signal && ctrl.signal.aborted)) {
					return delayMs(200).then(function () { return attempt(retriesLeft - 1); });
				}
				throw err;
			});
		}
		return attempt(1);
	}

	function iwaTlsHttpGet(urlStr, opts, redirectsLeft) {
		var left = redirectsLeft === undefined ? 5 : redirectsLeft;
		var allowExt = !!(opts && opts.allowExternalMrpack);
		if (!isAllowedUrl(urlStr, allowExt)) {
			return Promise.reject(new Error("Blocked non-Modrinth host: " + urlStr));
		}
		if (typeof G.__webcraftDirectTlsGet === "function") {
			return Promise.resolve(G.__webcraftDirectTlsGet(urlStr, opts)).then(function (res) {
				if (!res || !res.body) { throw new Error("Direct TLS hook returned empty body"); }
				return {
					status: res.status || 200,
					headers: res.headers || Object.create(null),
					body: toUint8Array(res.body),
					relayLabel: "Direct IWA TLS",
					transport: "iwa-tls"
				};
			});
		}
		if (!hasIwaTcpSocket()) {
			return Promise.reject(new Error("IWA TCPSocket unavailable"));
		}
		var iwaOpts = shallowCloneOpts(opts, "_iwaDirect", true);
		return relayHttpGetOnce(urlStr, iwaOpts).then(function (res) {
			if ((res.status === 301 || res.status === 302 || res.status === 303 || res.status === 307 || res.status === 308)
					&& res.headers.location && left > 0) {
				var nextUrl = new URL(res.headers.location, urlStr).toString();
				return iwaTlsHttpGet(nextUrl, opts, left - 1);
			}
			return res;
		});
	}

	function hasConfiguredRelay() {
		return listRelays().length > 0;
	}

	async function relayFetchOtaBytes(urlStr, opts) {
		var url = new URL(urlStr);
		var limits = {
			timeoutMs: opts && opts.timeoutMs,
			maxBytes: opts && opts.maxBytes,
			onProgress: opts && opts.onProgress
		};
		for (var hop = 0; ; hop++) {
			if (url.protocol !== "https:" || url.port || url.username || url.password || !ALLOWED_OTA_HOSTS.has(url.hostname)) {
				throw new Error("Blocked OTA relay destination");
			}
			var res = await api._crypto.relayHttpGetOnce(url.href, limits);
			if ([301, 302, 303, 307, 308].indexOf(res.status) < 0 || !res.headers.location) {
				return { status: res.status, bytes: toUint8Array(res.body), headers: res.headers };
			}
			if (hop === 3) { throw new Error("Too many OTA redirects"); }
			url = new URL(res.headers.location, url);
		}
	}

	function relayOnlyHttpGet(urlStr, opts, redirectsLeft) {
		var left = redirectsLeft === undefined ? 5 : redirectsLeft;
		var allowExt = !!(opts && opts.allowExternalMrpack);
		if (!isAllowedUrl(urlStr, allowExt)) {
			return Promise.reject(new Error("Blocked non-Modrinth host: " + urlStr));
		}
		// Retry once on stale keep-alive socket reset
		return relayHttpGetOnce(urlStr, opts).catch(function (err) {
			if ((opts && opts._retried) || (err && err._noRetry)) { throw err; }
			var msg = String(err || "");
			if (msg.indexOf("NO_RELAY") >= 0) { throw err; }
			var nextOpts = shallowCloneOpts(opts, "_retried", true);
			return relayHttpGetOnce(urlStr, nextOpts);
		}).then(function (res) {
			if ((res.status === 301 || res.status === 302 || res.status === 303 || res.status === 307 || res.status === 308)
					&& res.headers.location && left > 0) {
				var nextUrl = new URL(res.headers.location, urlStr).toString();
				return relayOnlyHttpGet(nextUrl, opts, left - 1);
			}
			return res;
		});
	}

	function makeNoCorsUnavailableError(urlStr) {
		var hostLabel = "External host";
		try {
			var h = new URL(urlStr).hostname.toLowerCase();
			if (h === "github.com" || h.endsWith(".github.com") || h.endsWith(".githubusercontent.com")) {
				hostLabel = "GitHub";
			} else if (h === "gitlab.com") {
				hostLabel = "GitLab";
			} else if (h.indexOf("forgecdn") >= 0) {
				hostLabel = "CurseForge CDN";
			} else {
				hostLabel = h;
			}
		} catch (e) {}
		var err = new Error(hostLabel + " CORS (add Relay or local server)");
		err._noRetry = true;
		return err;
	}

	function fetchNonCorsHost(urlStr, opts, redirectsLeft) {
		var lastErr = null;
		function tryIwa() {
			if (typeof G.__webcraftDirectTlsGet === "function" || hasIwaTcpSocket()) {
				return iwaTlsHttpGet(urlStr, opts, redirectsLeft).catch(function (iwaErr) {
					if (iwaErr && iwaErr._noRetry) { throw iwaErr; }
					throw (lastErr || iwaErr || makeNoCorsUnavailableError(urlStr));
				});
			}
			return Promise.reject(lastErr || makeNoCorsUnavailableError(urlStr));
		}
		function tryRelay() {
			if (orderedRelays().length > 0) {
				return relayOnlyHttpGet(urlStr, opts, redirectsLeft).catch(function (relayErr) {
					if (relayErr && relayErr._noRetry) { throw relayErr; }
					lastErr = relayErr;
					return tryIwa();
				});
			}
			return tryIwa();
		}
		if (isLocalhostOrigin()) {
			return probeLocalModProxy().then(function (hasProxy) {
				if (hasProxy) {
					return localProxyHttpGet(urlStr, opts).then(function (res) {
						if (res && res.status >= 200 && res.status < 400) {
							return res;
						}
						if (res && res.status >= 400 && res.status < 500 && orderedRelays().length === 0 && !hasIwaTcpSocket()) {
							return res;
						}
						return tryRelay().catch(function () { return res; });
					}, function (proxyErr) {
						if (proxyErr && proxyErr._noRetry) { throw proxyErr; }
						if (!proxyErr || !proxyErr._proxyUnavailable) { lastErr = proxyErr; }
						return tryRelay();
					});
				}
				return tryRelay();
			});
		}
		return tryRelay();
	}

	function hasReachableRelay() {
		var list = orderedRelays();
		if (!list.length) { return false; }
		var net = getNetApi();
		var now = Date.now();
		for (var i = 0; i < list.length; i++) {
			var u = list[i].url;
			if (deadRelays[u] && deadRelays[u] > now) { continue; }
			var st = net && typeof net.s === "function" ? String(net.s(u) || "") : "";
			if (st !== "fail") { return true; }
		}
		return false;
	}

	function shouldFallbackFromDirect(res) {
		if (!res) { return true; }
		var st = res.status | 0;
		return st === 0 || st === 403 || st === 429 || st >= 500;
	}

	function relayHttpGet(urlStr, opts, redirectsLeft) {
		var allowExt = !!(opts && opts.allowExternalMrpack);
		if (!isAllowedUrl(urlStr, allowExt)) {
			return Promise.reject(new Error("Blocked non-Modrinth host: " + urlStr));
		}
		if (overrideTestRelayUrl) {
			return relayOnlyHttpGet(urlStr, opts, redirectsLeft);
		}
		// Known non-CORS external hosts (e.g. GitHub Releases) cannot succeed via browser CORS fetch;
		// route via localhost proxy / WISP relay / Chrome IWA TCPSocket WITHOUT poisoning global directCooldownUntil!
		if (isBrowserRuntime() && isNoCorsHost(urlStr)) {
			return fetchNonCorsHost(urlStr, opts, redirectsLeft);
		}
		var mode = getRouteMode();
		if (mode === "direct") {
			return directHttpGet(urlStr, opts);
		}
		var isModrinth = isModrinthHost(urlStr);
		// Auto mode: ALWAYS prefer Direct HTTPS first; automatically fall back to a working relay only if Direct fails.
		var now = Date.now();
		var hasRelays = hasReachableRelay();
		if (isModrinth && hasRelays && directCooldownUntil > now && relayCooldownUntil <= now) {
			return relayOnlyHttpGet(urlStr, opts, redirectsLeft).catch(function (relayErr) {
				relayCooldownUntil = Date.now() + 45000;
				directCooldownUntil = 0;
				return directHttpGet(urlStr, opts).catch(function () {
					throw relayErr;
				});
			});
		}
		// When relays are available, cap direct API timeout at 12s so blocked networks fail over promptly
		var directOpts = opts;
		if (hasRelays && (!opts || !opts.timeoutMs) && (!opts || !opts.maxBytes || opts.maxBytes <= MAX_API_BYTES)) {
			directOpts = shallowCloneOpts(opts, "timeoutMs", 12000);
		}
		return directHttpGet(urlStr, directOpts).then(function (res) {
			if (shouldFallbackFromDirect(res) && orderedRelays().length > 0 && relayCooldownUntil <= Date.now()) {
				return relayOnlyHttpGet(urlStr, opts, redirectsLeft).then(function (relayRes) {
					if (relayRes && relayRes.status >= 200 && relayRes.status < 400) {
						if (isModrinth) { directCooldownUntil = Date.now() + 60000; }
						return relayRes;
					}
					return res;
				}, function () {
					relayCooldownUntil = Date.now() + 45000;
					return res;
				});
			}
			if (isModrinth) { directCooldownUntil = 0; }
			return res;
		}, function (directErr) {
			if (directErr && directErr._noRetry) {
				throw directErr;
			}
			if (orderedRelays().length > 0 && relayCooldownUntil <= Date.now()) {
				return relayOnlyHttpGet(urlStr, opts, redirectsLeft).then(function (relayRes) {
					if (isModrinth) { directCooldownUntil = Date.now() + 60000; }
					return relayRes;
				}, function (relayErr) {
					relayCooldownUntil = Date.now() + 45000;
					var rMsg = relayErr && relayErr.message ? String(relayErr.message) : String(relayErr || "");
					if (rMsg && rMsg !== "NO_RELAY") {
						var dMsg = directErr && directErr.message ? String(directErr.message) : String(directErr || "network error");
						var combined = new Error(dMsg + " (relay failed: " + rMsg + ")");
						combined._relayError = relayErr;
						throw combined;
					}
					throw directErr;
				});
			}
			throw directErr;
		});
	}

	var searchCache = Object.create(null);
	var searchCacheOrder = [];
	var thumbCache = Object.create(null);
	var thumbOrder = [];
	var thumbInflight = Object.create(null);
	var thumbDecodeCanvas = null;
	var lastRelayInfo = { relayLabel: "", transport: "" };

	function putSearchCache(key, data) {
		var now = Date.now();
		if (!Object.prototype.hasOwnProperty.call(searchCache, key)) {
			searchCacheOrder.push(key);
		}
		searchCache[key] = { at: now, data: data };
		while (searchCacheOrder.length > SEARCH_CACHE_MAX) {
			var oldest = searchCacheOrder.shift();
			if (oldest !== key) { delete searchCache[oldest]; }
		}
	}

	function recordRelay(res) {
		if (res && res.relayLabel) {
			lastRelayInfo.relayLabel = res.relayLabel;
			lastRelayInfo.transport = res.transport || "";
		}
	}

	function getRelayStatus() {
		var mode = overrideTestRelayUrl ? "relay" : getRouteMode();
		var list = orderedRelays();
		if (mode === "direct" || !list.length || directCooldownUntil <= Date.now()) {
			return { ready: true, relayCount: list.length, relayLabel: "Direct", transport: "direct", routeMode: mode };
		}
		var top = list[0];
		return {
			ready: true,
			relayCount: list.length,
			relayLabel: (activeCarrier && !activeCarrier.closed ? activeCarrier.relayLabel : top.label),
			transport: "relay",
			routeMode: mode
		};
	}

	function clearSearchCache() {
		searchCache = Object.create(null);
		searchCacheOrder = [];
	}

	function isExact263Version(v) {
		var s = String(v || "");
		return s === TARGET_MINECRAFT_VERSION || s === TARGET_MINECRAFT_FAMILY;
	}

	function is263FamilyVersion(v) {
		var s = String(v || "");
		return s === TARGET_MINECRAFT_FAMILY || s.indexOf(TARGET_MINECRAFT_FAMILY + ".") === 0 || s.indexOf(TARGET_MINECRAFT_FAMILY + "-") === 0;
	}

	function is26xVersion(v) {
		var s = String(v || "");
		return s.indexOf("26.") === 0;
	}

	function is121xVersion(v) {
		var s = String(v || "");
		return s === "1.21" || s.indexOf("1.21.") === 0 || s.indexOf("1.21-") === 0;
	}

	function is120xVersion(v) {
		var s = String(v || "");
		return s === "1.20" || s.indexOf("1.20.") === 0 || s.indexOf("1.20-") === 0;
	}

	function isCompatMcVersion(v) {
		return is26xVersion(v) || is121xVersion(v) || is120xVersion(v);
	}

	function parseMcVersionKey(raw) {
		var s = String(raw || "").trim();
		if (!s) { return [0, 0, 0, 0, 0, 0]; }
		// Modern year-based versions: 26.3, 26.3.1, 26.3-rc-2, 26.3-pre-1, 26.3-snapshot-1
		var mModern = /^(\d{2,})\.(\d+)(?:\.(\d+))?(?:-(rc|pre|snapshot)[-.]?(\d+))?$/i.exec(s);
		if (mModern) {
			var maj = parseInt(mModern[1], 10) || 0;
			var min = parseInt(mModern[2], 10) || 0;
			var pat = mModern[3] ? (parseInt(mModern[3], 10) || 0) : 0;
			var tag = mModern[4] ? mModern[4].toLowerCase() : "";
			var sub = tag === "" ? 3 : (tag === "rc" ? 2 : (tag === "pre" ? 1 : 0));
			var subN = mModern[5] ? (parseInt(mModern[5], 10) || 0) : 0;
			return [4, maj, min, pat, sub, subN];
		}
		// Classic 1.x versions: 1.21.11, 1.20.1, 1.21.4-rc1
		var mClassic = /^1\.(\d+)(?:\.(\d+))?(?:-(rc|pre|exp)[-.]?(\d+))?$/i.exec(s);
		if (mClassic) {
			var cMin = parseInt(mClassic[1], 10) || 0;
			var cPat = mClassic[2] ? (parseInt(mClassic[2], 10) || 0) : 0;
			var cTag = mClassic[3] ? mClassic[3].toLowerCase() : "";
			var cSub = cTag === "" ? 3 : (cTag === "rc" ? 2 : (cTag === "pre" ? 1 : 0));
			var cSubN = mClassic[4] ? (parseInt(mClassic[4], 10) || 0) : 0;
			return [3, 1, cMin, cPat, cSub, cSubN];
		}
		// Weekly snapshots: 26w14a, 24w46a
		var mSnap = /^(\d{2})w(\d{2})([a-z])$/i.exec(s);
		if (mSnap) {
			return [2, parseInt(mSnap[1], 10) || 0, parseInt(mSnap[2], 10) || 0, mSnap[3].toLowerCase().charCodeAt(0), 0, 0];
		}
		// Legacy alpha/beta: b1.7.3, a1.2.6
		var mLeg = /^([ab])1\.(\d+)(?:\.(\d+))?/i.exec(s);
		if (mLeg) {
			return [1, mLeg[1].toLowerCase() === "b" ? 2 : 1, parseInt(mLeg[2], 10) || 0, mLeg[3] ? (parseInt(mLeg[3], 10) || 0) : 0, 0, 0];
		}
		return [0, 0, 0, 0, 0, 0];
	}

	function compareMcVersions(a, b) {
		var ka = parseMcVersionKey(a);
		var kb = parseMcVersionKey(b);
		for (var i = 0; i < 6; i++) {
			if (ka[i] !== kb[i]) { return ka[i] - kb[i]; }
		}
		return String(a || "").localeCompare(String(b || ""));
	}

	function pickLatestMcVersion(versions) {
		if (!Array.isArray(versions) || !versions.length) { return ""; }
		var best = "";
		for (var i = 0; i < versions.length; i++) {
			var v = String(versions[i] || "").trim();
			if (!v) { continue; }
			if (!best || compareMcVersions(v, best) > 0) {
				best = v;
			}
		}
		return best;
	}

	var KNOWN_LOADER_CATS = {
		"fabric": 1, "quilt": 1, "forge": 1, "neoforge": 1, "datapack": 1,
		"iris": 1, "optifine": 1, "liteloader": 1, "rift": 1, "minecraft": 1,
		"bukkit": 1, "spigot": 1, "paper": 1, "purpur": 1, "sponge": 1,
		"bungeecord": 1, "velocity": 1, "waterfall": 1, "mrpack": 1
	};

	function extractKnownLoaders(categories) {
		var out = [];
		if (!Array.isArray(categories)) { return out; }
		for (var i = 0; i < categories.length; i++) {
			var c = String(categories[i] || "").trim().toLowerCase();
			if (KNOWN_LOADER_CATS[c] && out.indexOf(c) < 0) {
				out.push(c);
			}
		}
		return out;
	}

	function normalizeSearchQuery(raw) {
		var q = String(raw || "").trim();
		if (!q) { return ""; }
		// Allow pasting a Modrinth project URL directly (e.g. https://modrinth.com/mod/sodium)
		var urlMatch = /^(?:https?:\/\/)?(?:www\.)?modrinth\.com\/(?:mod|modpack|plugin|datapack|shader|resourcepack|project)\/([^\/?#]+)/i.exec(q);
		if (urlMatch && urlMatch[1]) {
			try { q = decodeURIComponent(urlMatch[1]); } catch (e) { q = urlMatch[1]; }
		}
		return q.replace(/\s+/g, " ").trim();
	}

	function normalizeLoaderFilter(projectType, rawLoader) {
		var l = String(rawLoader || "").trim().toLowerCase();
		if (!l || l === "default") {
			if (projectType === "mod" || projectType === "modpack") { return "compatible"; }
			return "all";
		}
		if (l === "any" || l === "all" || l === "*") { return "all"; }
		if (l === "fabric-quilt" || l === "compat" || l === "compatible") { return "compatible"; }
		return l;
	}

	function normalizeCategoryFilter(rawCat) {
		var c = String(rawCat || "").trim().toLowerCase();
		if (!c || c === "all" || c === "any" || c === "*") { return ""; }
		if (!/^[a-z0-9_-]{2,32}$/.test(c)) { return ""; }
		return c;
	}

	function buildFacets(projectType, mcVersion, loader, category) {
		var facets = [];
		var normLoader = normalizeLoaderFilter(projectType, loader);
		var normCat = normalizeCategoryFilter(category);
		if (projectType === "mod") {
			facets.push(["project_type:mod"]);
			if (normLoader === "compatible") {
				facets.push(["categories:fabric", "categories:quilt", "categories:datapack"]);
			} else if (normLoader !== "all") {
				facets.push(["categories:" + normLoader]);
			}
		} else if (projectType === "modpack") {
			facets.push(["project_type:modpack"]);
			if (normLoader === "compatible") {
				facets.push(["categories:fabric", "categories:quilt"]);
			} else if (normLoader !== "all") {
				facets.push(["categories:" + normLoader]);
			}
		} else if (projectType === "datapack") {
			facets.push(["project_type:datapack"]);
		} else if (projectType === "resourcepack") {
			facets.push(["project_type:resourcepack"]);
		} else if (projectType === "shader") {
			facets.push(["project_type:shader"]);
			if (normLoader !== "all") {
				facets.push(["categories:iris", "categories:optifine"]);
			}
		} else {
			facets.push(["project_type:mod", "project_type:modpack", "project_type:resourcepack", "project_type:shader", "project_type:datapack"]);
		}
		if (normCat) {
			facets.push(["categories:" + normCat]);
		}
		if (mcVersion && mcVersion !== "any") {
			if (mcVersion === TARGET_MINECRAFT_VERSION || mcVersion === TARGET_MINECRAFT_FAMILY) {
				var targetFacets = [];
				for (var ti = 0; ti < FAST_TARGET_GAME_VERSIONS.length; ti++) { targetFacets.push("versions:" + FAST_TARGET_GAME_VERSIONS[ti]); }
				facets.push(targetFacets);
			} else if (mcVersion === "26.x") {
				facets.push(["versions:" + TARGET_MINECRAFT_FAMILY, "versions:" + TARGET_MINECRAFT_VERSION, "versions:26.3", "versions:26.3.0", "versions:26.3.1", "versions:26.3.2", "versions:26.2", "versions:26.1.2", "versions:26.1.1", "versions:26.1"]);
			} else if (mcVersion === "1.21.x" || mcVersion === "1.21") {
				facets.push(["versions:1.21.11", "versions:1.21.10", "versions:1.21.8", "versions:1.21.7", "versions:1.21.6", "versions:1.21.5", "versions:1.21.4", "versions:1.21.3", "versions:1.21.1", "versions:1.21"]);
			} else if (mcVersion === "1.20.x" || mcVersion === "1.20") {
				facets.push(["versions:1.20.6", "versions:1.20.5", "versions:1.20.4", "versions:1.20.3", "versions:1.20.2", "versions:1.20.1", "versions:1.20"]);
			} else {
				facets.push(["versions:" + mcVersion]);
			}
		}
		return JSON.stringify(facets);
	}

	// Mods that are physically impossible in Webcraft's browser WASM sandbox
	// (native desktop OpenGL/Vulkan/NVIDIA renderers, direct Sodium-only addons,
	// or native C/C++/JNI OS binaries). Mods with Webcraft blanket patches such as
	// Distant Horizons and Bobby are intentionally NOT listed here.
	var IMPOSSIBLE_MODS_BY_SLUG = {
		"sodium": "Sodium replaces Minecraft's native OpenGL renderer using raw memory access and cannot run in Webcraft's browser renderer",
		"sodium-extra": "Sodium Extra requires Sodium's native OpenGL renderer and cannot run in Webcraft",
		"reeses-sodium-options": "Reese's Sodium Options requires Sodium's native renderer and cannot run in Webcraft",
		"sodium-shadowy-path-blocks": "Sodium Shadowy Path Blocks requires Sodium's native renderer and cannot run in Webcraft",
		"sspb": "Sodium Shadowy Path Blocks requires Sodium's native renderer and cannot run in Webcraft",
		"sodium-options-api": "Sodium Options API requires Sodium's native renderer and cannot run in Webcraft",
		"sodiumoptionsapi": "Sodium Options API requires Sodium's native renderer and cannot run in Webcraft",
		"sodium-options-mod-compat": "Sodium Options Mod Compat requires Sodium's native renderer and cannot run in Webcraft",
		"sodiumoptionsmodcompat": "Sodium Options Mod Compat requires Sodium's native renderer and cannot run in Webcraft",
		"sodium-dynamic-lights": "Sodium Dynamic Lights requires Sodium's native renderer (try LambDynamicLights instead)",
		"sodiumdynamiclights": "Sodium Dynamic Lights requires Sodium's native renderer (try LambDynamicLights instead)",
		"sodiumleafculling": "Sodium Leaf Culling requires Sodium's native renderer and cannot run in Webcraft",
		"sodium-leaf-culling": "Sodium Leaf Culling requires Sodium's native renderer and cannot run in Webcraft",
		"se-leafculling": "Sodium Leaf Culling requires Sodium's native renderer and cannot run in Webcraft",
		"seleafculling": "Sodium Leaf Culling requires Sodium's native renderer and cannot run in Webcraft",
		"sodium-extras": "Sodium Extras requires Sodium's native renderer",
		"sodium_extras": "Sodium Extras requires Sodium's native renderer",
		"better-block-entities": "Better Block Entities uses Sodium's native block entity renderer",
		"betterblockentities": "Better Block Entities uses Sodium's native block entity renderer",
		"iris-flw-compat": "Iris Flywheel Compat bridges Flywheel to Iris's native shader pipeline",
		"irisflw": "Iris Flywheel Compat bridges Flywheel to Iris's native shader pipeline",
		"colorwheel": "Colorwheel requires the native Iris and Flywheel shader pipeline",
		"watermedia": "WaterMedia requires native desktop VLC/FFmpeg and GPU rendering",
		"watermedia-binaries": "WaterMedia Binaries bundles native VLC/FFmpeg and OpenGL/Vulkan libraries",
		"watermedia_binaries": "WaterMedia Binaries bundles native VLC/FFmpeg and OpenGL/Vulkan libraries",
		"iris-shader-folder": "Iris Shader Folder extends Iris's desktop shader menu",
		"iris_shader_folder": "Iris Shader Folder extends Iris's desktop shader menu",
		"sodium-core-shader-support": "Sodium Core Shader Support replaces Sodium's native core shaders",
		"sodiumcoreshadersupport": "Sodium Core Shader Support replaces Sodium's native core shaders",
		"fism": "Faster Shadow Mapper requires Iris's native shadow renderer",
		"fastershadowmapper": "Faster Shadow Mapper requires Iris's native shadow renderer",
		"sodium-extra-information": "Sodium Extra Information requires Sodium and Sodium Extra",
		"sodiumextrainformation": "Sodium Extra Information requires Sodium and Sodium Extra",
		"reflex-antilag": "Reflex AntiLag needs native NVIDIA Reflex or AMD Anti-Lag 2 driver hooks",
		"reflex": "Reflex AntiLag needs native NVIDIA Reflex or AMD Anti-Lag 2 driver hooks",
		"sodium-fullbright": "Sodium Fullbright adjusts brightness through Sodium's native renderer",
		"better-sodium-video-settings-button": "Better Sodium Video Settings Button requires Sodium's video settings menu",
		"bsvsb": "Better Sodium Video Settings Button requires Sodium's video settings menu",
		"irissearch": "Iris Search extends the Iris or Oculus desktop shader menu",
		"iris_search": "Iris Search extends the Iris or Oculus desktop shader menu",
		"not-enough-vulkan": "Not Enough Vulkan requires VulkanMod's desktop Vulkan renderer",
		"c2me-ocl": "C2ME OpenCL needs native desktop OpenCL for GPU computation",
		"c2me-opts-accel-opencl": "C2ME OpenCL needs native desktop OpenCL for GPU computation",
		"beryl": "Beryl uses VulkanMod's native Vulkan shader pipeline",
		"ggtu": "GGTU requires Sodium and Iris for temporal shader upscaling",
		"resolutionscaler": "GGTU requires Sodium and Iris for temporal shader upscaling",
		"waygl": "WayGL hooks the native Linux GLFW Wayland backend",
		"rinku": "Rinku embeds a native desktop Chromium renderer",
		"glfw-x11-fix": "GLFW X11 Fix bundles a native Linux libglfw.so binary for X11",
		"glfw_x11_fix": "GLFW X11 Fix bundles a native Linux libglfw.so binary for X11",
		"chloride": "Chloride is a Sodium native-renderer addon and cannot run in Webcraft",
		"iris": "Iris requires Sodium and native desktop OpenGL shaders; use Webcraft's built-in Shader Packs menu instead",
		"oculus": "Oculus requires native desktop OpenGL shaders; use Webcraft's built-in Shader Packs menu instead",
		"indium": "Indium is a Sodium native-renderer bridge and cannot run in Webcraft's browser renderer",
		"vulkanmod": "VulkanMod replaces Minecraft's renderer with native desktop Vulkan and cannot run in a browser",
		"nvidium": "Nvidium requires native NVIDIA desktop OpenGL mesh-shader extensions and cannot run in a browser",
		"voxy": "Voxy requires native OpenGL 4.6 persistent buffers and native RocksDB binaries; use Distant Horizons or Bobby instead",
		"canvas": "Canvas Renderer replaces Minecraft's native OpenGL renderer and cannot run in Webcraft's browser renderer",
		"embeddium": "Embeddium replaces Minecraft's native OpenGL renderer (Sodium fork) and cannot run in Webcraft's browser renderer",
		"rubidium": "Rubidium replaces Minecraft's native OpenGL renderer (Sodium fork) and cannot run in Webcraft's browser renderer",
		"optifabric": "OptiFabric requires native desktop OptiFine and cannot run in Webcraft's browser renderer",
		"ixeris": "Ixeris requires native OS-thread GLFW polling hooks that cannot run inside a browser",
		"mcef": "MCEF embeds native desktop Chromium C++ binaries via JNI and cannot run in a browser",
		"webdisplays": "WebDisplays depends on native Chromium C++ binaries (MCEF) and cannot run in a browser",
		"physicsmod": "Physics Mod requires native desktop C++ physics binaries (JNI) that cannot run in a browser",
		"physics-mod": "Physics Mod requires native desktop C++ physics binaries (JNI) that cannot run in a browser",
		"axiom": "Axiom requires native desktop C++ ImGui binaries (JNI) that cannot run in a browser",
		"nochatreports": "No Chat Reports hooks Mojang's desktop chat-signing service, which Webcraft's browser runtime does not use",
		"no-chat-reports": "No Chat Reports hooks Mojang's desktop chat-signing service, which Webcraft's browser runtime does not use",
		"simple-voice-chat": "Simple Voice Chat needs raw UDP networking and desktop audio libraries that browsers block",
		"voicechat": "Simple Voice Chat needs raw UDP networking and desktop audio libraries that browsers block",
		"plasmo-voice": "Plasmo Voice needs raw UDP networking and desktop audio libraries that browsers block",
		"plasmovoice": "Plasmo Voice needs raw UDP networking and desktop audio libraries that browsers block",
		"essential": "Essential downloads a PC-only app inside Minecraft and needs direct P2P networking that browsers block",
		"essential-mod": "Essential downloads a PC-only app inside Minecraft and needs direct P2P networking that browsers block",
		"essential-container": "Essential downloads a PC-only app inside Minecraft and needs direct P2P networking that browsers block",
		"essential-loader": "Essential downloads a PC-only app inside Minecraft and needs direct P2P networking that browsers block",
		"sable": "Sable runs its physics engine in native desktop Rust binaries (sable_rapier) that browsers block",
		"sable-rapier": "Sable runs its physics engine in native desktop Rust binaries (sable_rapier) that browsers block",
		"auto-sable-physics": "Auto Sable Physics requires Sable's native desktop Rust physics binaries that browsers block",
		"create-aeronautics": "Create Aeronautics requires native desktop physics binaries (Sable) that browsers block",
		"valkyrien-skies": "Valkyrien Skies runs physics in native desktop binaries (Krunch) that browsers cannot load",
		"valkyrienskies": "Valkyrien Skies runs physics in native desktop binaries (Krunch) that browsers cannot load",
		"e4mc": "e4mc needs desktop QUIC/UDP networking that browsers block; use Webcraft's built-in multiplayer hosting instead",
		"e4mc-minecraft": "e4mc needs desktop QUIC/UDP networking that browsers block; use Webcraft's built-in multiplayer hosting instead",
		"craftpresence": "CraftPresence talks to the local Discord desktop app over native OS pipes that browsers block",
		"craft-presence": "CraftPresence talks to the local Discord desktop app over native OS pipes that browsers block",
		"simple-discord-rpc": "Simple Discord RPC talks to the local Discord desktop app over native OS pipes that browsers block",
		"simplerpc": "Simple Discord RPC talks to the local Discord desktop app over native OS pipes that browsers block",
		"discord-rich-presence": "Discord Rich Presence talks to the local Discord desktop app over native OS pipes that browsers block",
		"vulkanmod-extra": "VulkanMod Extra requires VulkanMod's desktop Vulkan renderer, which cannot run in a browser",
		"polydium": "Polydium requires native desktop Vulkan or Sodium renderers and cannot run in Webcraft's browser renderer",
		"gla": "GLA bundles native macOS OpenGL libraries (libgla.dylib) that browsers cannot run",
		"macos-input-fixes": "MacOS Input Fixes bundles native macOS input libraries (.dylib) that browsers cannot run",
		"macos-input-fixes-helper": "MacOS Input Fixes bundles native macOS input libraries (.dylib) that browsers cannot run",
		"windows-priority-boost": "Windows Priority Boost calls native Windows MMCSS APIs that browsers cannot run",
		"windowspriorityboost": "Windows Priority Boost calls native Windows MMCSS APIs that browsers cannot run",
		"cubes-without-borders": "Cubes Without Borders controls native desktop borderless windows, which do not exist in a browser",
		"cwb": "Cubes Without Borders controls native desktop borderless windows, which do not exist in a browser",
		"slipstream": "Slipstream hooks native macOS Metal/OpenGL frame presentation, which cannot run in a browser",
		"irenehotwire": "Hotwire live-hotswaps desktop JVM classes and hooks native mod loading, which browsers cannot run",
		"hotwire": "Hotwire live-hotswaps desktop JVM classes and hooks native mod loading, which browsers cannot run",
		"polyplus": "PolyPlus bundles native desktop EOS, voice (RNNoise), and FFI cosmetic renderer binaries that cannot run in a browser"
	};
	var IMPOSSIBLE_MODS_BY_ID = {
		"AANobbMI": IMPOSSIBLE_MODS_BY_SLUG["sodium"],
		"PtjYWJkn": IMPOSSIBLE_MODS_BY_SLUG["sodium-extra"],
		"Bh37bMuy": IMPOSSIBLE_MODS_BY_SLUG["reeses-sodium-options"],
		"EIa1eiMm": IMPOSSIBLE_MODS_BY_SLUG["sodium-shadowy-path-blocks"],
		"Es5v4eyq": IMPOSSIBLE_MODS_BY_SLUG["sodium-options-api"],
		"Yg1VT27P": IMPOSSIBLE_MODS_BY_SLUG["sodium-options-mod-compat"],
		"PxQSWIcD": IMPOSSIBLE_MODS_BY_SLUG["sodium-dynamic-lights"],
		"M25bkObt": IMPOSSIBLE_MODS_BY_SLUG["sodiumleafculling"],
		"xtym7fz7": IMPOSSIBLE_MODS_BY_SLUG["se-leafculling"],
		"vqqx0QiE": IMPOSSIBLE_MODS_BY_SLUG["sodium-extras"],
		"ONZm0H7Y": IMPOSSIBLE_MODS_BY_SLUG["better-block-entities"],
		"ndHYMY2K": IMPOSSIBLE_MODS_BY_SLUG["iris-flw-compat"],
		"BzHgFoGz": IMPOSSIBLE_MODS_BY_SLUG["colorwheel"],
		"G922NeHS": IMPOSSIBLE_MODS_BY_SLUG["watermedia"],
		"4997XcoK": IMPOSSIBLE_MODS_BY_SLUG["watermedia-binaries"],
		"yv6sGJzN": IMPOSSIBLE_MODS_BY_SLUG["iris-shader-folder"],
		"G8yJPRdl": IMPOSSIBLE_MODS_BY_SLUG["sodium-core-shader-support"],
		"nSRLvOHG": IMPOSSIBLE_MODS_BY_SLUG["fism"],
		"696WgnvT": IMPOSSIBLE_MODS_BY_SLUG["sodium-extra-information"],
		"WTVzusYD": IMPOSSIBLE_MODS_BY_SLUG["reflex-antilag"],
		"iVSjpXol": IMPOSSIBLE_MODS_BY_SLUG["sodium-fullbright"],
		"tu2FohxL": IMPOSSIBLE_MODS_BY_SLUG["better-sodium-video-settings-button"],
		"bkAgg84v": IMPOSSIBLE_MODS_BY_SLUG["irissearch"],
		"iuZL1bXB": IMPOSSIBLE_MODS_BY_SLUG["not-enough-vulkan"],
		"qtPMklut": IMPOSSIBLE_MODS_BY_SLUG["c2me-ocl"],
		"rYeGeBaO": IMPOSSIBLE_MODS_BY_SLUG["beryl"],
		"yUGpMO4t": IMPOSSIBLE_MODS_BY_SLUG["ggtu"],
		"XTzhksrl": IMPOSSIBLE_MODS_BY_SLUG["waygl"],
		"bQhBuv7x": IMPOSSIBLE_MODS_BY_SLUG["rinku"],
		"2Q6jUEQa": IMPOSSIBLE_MODS_BY_SLUG["glfw-x11-fix"],
		"yD9qW65f": IMPOSSIBLE_MODS_BY_SLUG["chloride"],
		"YL57xq9U": IMPOSSIBLE_MODS_BY_SLUG["iris"],
		"GchcoXML": IMPOSSIBLE_MODS_BY_SLUG["oculus"],
		"Orvt0mRa": IMPOSSIBLE_MODS_BY_SLUG["indium"],
		"JYQhtZtO": IMPOSSIBLE_MODS_BY_SLUG["vulkanmod"],
		"SfMw2IZN": IMPOSSIBLE_MODS_BY_SLUG["nvidium"],
		"fxxUqruK": IMPOSSIBLE_MODS_BY_SLUG["voxy"],
		"VOYxIjFI": IMPOSSIBLE_MODS_BY_SLUG["canvas"],
		"sk9rgfiA": IMPOSSIBLE_MODS_BY_SLUG["embeddium"],
		"4ZqxOvjD": IMPOSSIBLE_MODS_BY_SLUG["rubidium"],
		"p8RJPJIC": IMPOSSIBLE_MODS_BY_SLUG["ixeris"],
		"TObQ0HxZ": IMPOSSIBLE_MODS_BY_SLUG["mcef"],
		"bRa1UAVZ": IMPOSSIBLE_MODS_BY_SLUG["webdisplays"],
		"Xy8aRQKS": IMPOSSIBLE_MODS_BY_SLUG["physicsmod"],
		"N6n5dqoA": IMPOSSIBLE_MODS_BY_SLUG["axiom"],
		"qQyHxfxd": IMPOSSIBLE_MODS_BY_SLUG["no-chat-reports"],
		"9eGKb6K1": IMPOSSIBLE_MODS_BY_SLUG["simple-voice-chat"],
		"1bZhdhsH": IMPOSSIBLE_MODS_BY_SLUG["plasmo-voice"],
		"k2ZPuTBm": IMPOSSIBLE_MODS_BY_SLUG["essential"],
		"T9PomCSv": IMPOSSIBLE_MODS_BY_SLUG["sable"],
		"ectCH3sk": IMPOSSIBLE_MODS_BY_SLUG["auto-sable-physics"],
		"oWaK0Q19": IMPOSSIBLE_MODS_BY_SLUG["create-aeronautics"],
		"V5ujR2yw": IMPOSSIBLE_MODS_BY_SLUG["valkyrien-skies"],
		"qANg5Jrr": IMPOSSIBLE_MODS_BY_SLUG["e4mc"],
		"DFqQfIBR": IMPOSSIBLE_MODS_BY_SLUG["craftpresence"],
		"ObXSoyrn": IMPOSSIBLE_MODS_BY_SLUG["simple-discord-rpc"],
		"lR1OCEJP": IMPOSSIBLE_MODS_BY_SLUG["discord-rich-presence"],
		"gglzOxJ8": IMPOSSIBLE_MODS_BY_SLUG["vulkanmod-extra"],
		"hbSfT032": IMPOSSIBLE_MODS_BY_SLUG["polydium"],
		"I8Eiesvj": IMPOSSIBLE_MODS_BY_SLUG["gla"],
		"x9BrsVME": IMPOSSIBLE_MODS_BY_SLUG["macos-input-fixes"],
		"7ZoK90Xo": IMPOSSIBLE_MODS_BY_SLUG["windows-priority-boost"],
		"ETlrkaYF": IMPOSSIBLE_MODS_BY_SLUG["cubes-without-borders"],
		"XDGYMuZ6": IMPOSSIBLE_MODS_BY_SLUG["slipstream"],
		"6CCeZxnF": IMPOSSIBLE_MODS_BY_SLUG["irenehotwire"],
		"Iw9mZi4a": IMPOSSIBLE_MODS_BY_SLUG["polyplus"]
	};

	var NATIVE_SAFE_MOD_SLUGS = {
		"distanthorizons": true, "distant-horizons": true, "bobby": true, "vivecraft": true,
		"sound-physics-remastered": true, "replaymod": true, "flashback": true,
		"create-fly": true, "create": true, "flywheel": true,
		"lithium": true, "ferritecore": true, "c2me": true,
		"entityculling": true, "immediatelyfast": true, "scalablelux": true, "noisium": true,
		"fabric-api": true, "fabric": true, "cloth-config": true, "cloth-config2": true,
		"architectury": true, "yet-another-config-lib-v3": true, "yacl": true, "malilib": true
	};
	var NATIVE_BINARY_RE = /\.(?:dll|so|dylib|jnilib|exe)(?:\.\d+)*$/;
	var NATIVE_OPTIONAL_PATH_RE = /(?:^|\/)(?:org\/sqlite\/native\/|com\/sun\/jna\/|org\/fusesource\/jansi\/|org\/lwjgl\/|io\/netty\/|meta-inf\/native\/libnetty_(?!quiche)|win32-x86|linux-x86|darwin\/libjnidispatch)/;
	var NATIVE_OPTIONAL_BASE_RE = /^(?:lib)?(?:jnidispatch|sqlitejdbc|jansi|jcocoa|zstd-jni|libzstd|lz4-java|snappyjava|brotli|openal|soft_oal|openvr_api|lwjgl|asyncprofiler)/;
	var NATIVE_NAMED_RULES = [
		[/(?:^|\/)(?:natives\/)?(?:lib)?sable[_-]?rapier(?:\.|\/|$)|(?:^|\/)natives\/sable(?:\/|$)/, "Bundles native desktop Rust physics binaries (sable_rapier) that browsers block"],
		[/(?:^|\/)(?:essential-container|gg\/essential\/loader\/stage\d|essential[_-]loader[^/]*\.jar)/, "Downloads the PC-only Essential desktop app, which cannot run in a browser"],
		[/(?:^|\/)(?:libcef|jcef|chrome_elf)\.(?:dll|so|dylib|jnilib)(?:\.\d+)*$/, "Bundles a native desktop Chromium browser engine (CEF) that cannot run in a browser"],
		[/(?:^|\/)(?:lib)?vlc(?:core)?\.(?:dll|so|dylib|jnilib)(?:\.\d+)*$/, "Bundles native desktop VLC media binaries that cannot run in a browser"],
		[/(?:^|\/)(?:ffmpeg\.exe|(?:lib)?av(?:codec|format|util)(?:-\d+)?\.(?:dll|so|dylib|jnilib)(?:\.\d+)*)$/, "Bundles native desktop FFmpeg video binaries that cannot run in a browser"],
		[/(?:^|\/)(?:lib)?krunch[^/]*\.(?:dll|so|dylib|jnilib)(?:\.\d+)*$/, "Bundles native desktop physics binaries (Krunch) that cannot run in a browser"],
		[/(?:^|\/)(?:lib)?(?:opus|rnnoise|speex|concentus)[^/]*\.(?:dll|so|dylib|jnilib)(?:\.\d+)*$/, "Bundles native desktop voice audio libraries that browsers cannot load"],
		[/(?:^|\/)(?:lib)?(?:discord[_-](?:game[_-]sdk|rpc)|junixsocket)[^/]*\.(?:dll|so|dylib|jnilib)(?:\.\d+)*$/, "Needs native desktop Discord IPC libraries that browsers block"],
		[/(?:^|\/)(?:lib)?netty[_-]quiche[^/]*\.(?:dll|so|dylib|jnilib)(?:\.\d+)*$/, "Needs native desktop QUIC/UDP networking binaries that browsers block"],
		[/(?:^|\/)(?:lib)?c?imgui[^/]*\.(?:dll|so|dylib|jnilib)(?:\.\d+)*$/, "Bundles native desktop ImGui binaries that cannot run in a browser"],
		[/(?:^|\/)(?:lib)?rocksdb(?:jni)?[^/]*\.(?:dll|so|dylib|jnilib)(?:\.\d+)*$/, "Bundles native desktop RocksDB binaries that cannot run in a browser"],
		[/(?:^|\/)(?:lib)?glfw3?[^/]*\.(?:dll|so|dylib|jnilib)(?:\.\d+)*$/, "Bundles native desktop windowing binaries (GLFW) that cannot run in a browser"],
		[/(?:^|\/)(?:lib)?(?:opencl|nvcuda|cudart)[^/]*\.(?:dll|so|dylib|jnilib)(?:\.\d+)*$/, "Needs native desktop GPU compute libraries (OpenCL/CUDA) that browsers block"],
		[/(?:^|\/)(?:lib)?(?:physx|bulletjme|bullet|jolt)[^/]*\.(?:dll|so|dylib|jnilib)(?:\.\d+)*$/, "Bundles native desktop physics binaries that cannot run in a browser"]
	];

	function detectUnsupportedNativePayload(entryNames, modId) {
		var normId = String(modId || "").trim().toLowerCase().replace(/_/g, "-");
		if (normId && (NATIVE_SAFE_MOD_SLUGS[normId] || isFabricApiSubmodule(normId))) {
			return "";
		}
		var firstGeneric = "";
		var list = Array.isArray(entryNames) ? entryNames : [];
		for (var i = 0; i < list.length; i++) {
			var raw = list[i];
			if (!raw) { continue; }
			var norm = String(raw).replace(/\\/g, "/").replace(/^\/+/, "");
			var low = norm.toLowerCase();
			for (var r = 0; r < NATIVE_NAMED_RULES.length; r++) {
				if (NATIVE_NAMED_RULES[r][0].test(low)) {
					return NATIVE_NAMED_RULES[r][1];
				}
			}
			if (!firstGeneric && NATIVE_BINARY_RE.test(low)) {
				if (NATIVE_OPTIONAL_PATH_RE.test(low)) { continue; }
				var slash = norm.lastIndexOf("/");
				var base = slash >= 0 ? norm.slice(slash + 1) : norm;
				if (NATIVE_OPTIONAL_BASE_RE.test(base.toLowerCase())) { continue; }
				firstGeneric = base;
			}
		}
		return firstGeneric ? ("Contains native desktop code (" + firstGeneric + ") that browsers cannot run") : "";
	}

	function getImpossibleModReason(slugOrId, projectId) {
		var pid = String(projectId || "").trim();
		if (pid && Object.prototype.hasOwnProperty.call(IMPOSSIBLE_MODS_BY_ID, pid)) {
			return IMPOSSIBLE_MODS_BY_ID[pid];
		}
		var raw = String(slugOrId || "").trim();
		if (!raw) { return ""; }
		if (Object.prototype.hasOwnProperty.call(IMPOSSIBLE_MODS_BY_ID, raw)) {
			return IMPOSSIBLE_MODS_BY_ID[raw];
		}
		var low = raw.toLowerCase();
		if (Object.prototype.hasOwnProperty.call(IMPOSSIBLE_MODS_BY_SLUG, low)) {
			return IMPOSSIBLE_MODS_BY_SLUG[low];
		}
		var dashed = low.replace(/[\s_]+/g, "-");
		if (Object.prototype.hasOwnProperty.call(IMPOSSIBLE_MODS_BY_SLUG, dashed)) {
			return IMPOSSIBLE_MODS_BY_SLUG[dashed];
		}
		return "";
	}

	function getImpossibleQueryReason(query) {
		var raw = String(query || "").trim();
		if (!raw) { return ""; }
		var direct = getImpossibleModReason(raw, raw);
		if (direct) { return direct; }
		var collapsed = raw.toLowerCase().replace(/[\s_]+/g, "-").replace(/[^a-z0-9-]/g, "");
		if (collapsed) {
			var r1 = getImpossibleModReason(collapsed, "");
			if (r1) { return r1; }
			var flat = collapsed.replace(/-/g, "");
			var r2 = getImpossibleModReason(flat, "");
			if (r2) { return r2; }
			var stripped = collapsed.replace(/-(?:mod|shaders?|fabric|forge|neoforge|quilt|renderer|plugin)$/g, "");
			if (stripped && stripped !== collapsed) {
				var r3 = getImpossibleModReason(stripped, "");
				if (r3) { return r3; }
				var r4 = getImpossibleModReason(stripped.replace(/-/g, ""), "");
				if (r4) { return r4; }
			}
		}
		return "";
	}

	function isImpossibleMod(slugOrId, projectId) {
		return !!getImpossibleModReason(slugOrId, projectId);
	}

	function extractModrinthProjectIdFromUrl(urlStr) {
		var m = /^https?:\/\/cdn\.modrinth\.com\/data\/([A-Za-z0-9]{8})\/versions\//i.exec(String(urlStr || "").trim());
		return m ? m[1] : "";
	}

	function detectImpossibleByFilename(filename) {
		var base = String(filename || "").replace(/^.*[/\\]/, "").replace(/\.(?:jar|zip|disabled)$/i, "").trim().toLowerCase();
		if (!base) { return ""; }
		var stem = base.replace(/(?:[-_+](?:fabric|forge|neoforge|quilt|mc|v)?[-_+]?\d[\w.+_-]*)+$/, "").replace(/[-_+](?:fabric|forge|neoforge|quilt)$/, "").replace(/_/g, "-");
		if (stem) {
			var direct = getImpossibleModReason(stem, "");
			if (direct) { return direct; }
		}
		var exact = getImpossibleModReason(base, "");
		if (exact) { return exact; }
		if (/(?:^|[-_])essential[-_]?(?:container|loader)(?:[-_]|$)/.test(base)) {
			return getImpossibleModReason("essential", "");
		}
		if (/(?:^|[-_])sable[-_]?rapier(?:[-_]|$)/.test(base)) {
			return getImpossibleModReason("sable", "");
		}
		return "";
	}

	// Renderer replacements that cannot run themselves, but whose non-impossible dependents
	// (e.g. visual/particle/connected-texture mods declaring Sodium as a dependency) should
	// skip Sodium and still be allowed to install and try running on Webcraft's renderer.
	var SOFT_SKIPPED_RENDERER_SLUGS = {
		"sodium": true,
		"indium": true,
		"embeddium": true,
		"rubidium": true,
		"polydium": true
	};
	var SOFT_SKIPPED_RENDERER_IDS = {
		"AANobbMI": true,
		"Orvt0mRa": true,
		"sk9rgfiA": true,
		"4ZqxOvjD": true,
		"hbSfT032": true
	};

	function isSoftSkippedRendererDep(slugOrId, projectId) {
		var pid = String(projectId || "").trim();
		if (pid && Object.prototype.hasOwnProperty.call(SOFT_SKIPPED_RENDERER_IDS, pid)) {
			return true;
		}
		var raw = String(slugOrId || "").trim();
		if (!raw) { return false; }
		if (Object.prototype.hasOwnProperty.call(SOFT_SKIPPED_RENDERER_IDS, raw)) {
			return true;
		}
		var low = raw.toLowerCase().replace(/_/g, "-");
		return !!SOFT_SKIPPED_RENDERER_SLUGS[low];
	}

	function applyImpossibleFilter(res, includeImpossible, query) {
		if (!res || includeImpossible || !Array.isArray(res.hits)) { return res; }
		var kept = [];
		var hidden = [];
		for (var i = 0; i < res.hits.length; i++) {
			var h = res.hits[i];
			if (h && h.projectType === "mod" && isImpossibleMod(h.slug, h.id)) {
				hidden.push(h);
			} else {
				kept.push(h);
			}
		}
		if (!hidden.length) { return res; }
		var out = Object.assign({}, res);
		out.hits = kept;
		out.hiddenImpossibleCount = hidden.length;
		var firstHidden = hidden[0];
		if (!kept.length && hidden.length) {
			var why = getImpossibleModReason(firstHidden.slug, firstHidden.id);
			if (why) {
				out.fallbackNote = (firstHidden.title || firstHidden.slug) + ": " + why;
			}
		} else if (kept.length > 0 && hidden.length > 0 && query && !out.fallbackNote) {
			var hiddenTitle = firstHidden.title || firstHidden.slug || "unsupported mod";
			out.fallbackNote = hidden.length === 1
				? ("Hid unsupported mod (" + hiddenTitle + ")")
				: ("Hid " + hidden.length + " unsupported mods (including " + hiddenTitle + ")");
		}
		return out;
	}

	function mapSearchHit(h) {
		var allVers = Array.isArray(h.versions) ? h.versions : [];
		var has263 = false;
		for (var vi = 0; vi < allVers.length; vi++) {
			if (is263FamilyVersion(allVers[vi])) { has263 = true; break; }
		}
		var sortedVers = allVers.length ? allVers.slice().sort(compareMcVersions) : [];
		var latestGv = pickLatestMcVersion(allVers);
		var rawCats = Array.isArray(h.categories) ? h.categories : [];
		var loaders = extractKnownLoaders(rawCats);
		if (!loaders.length && Array.isArray(h.loaders)) {
			loaders = extractKnownLoaders(h.loaders);
		}
		var dispCats = Array.isArray(h.display_categories) && h.display_categories.length
			? h.display_categories.slice(0, 8)
			: rawCats.filter(function (c) { return !KNOWN_LOADER_CATS[String(c || "").toLowerCase()]; }).slice(0, 8);
		return {
			id: String(h.project_id || h.id || ""),
			slug: String(h.slug || ""),
			title: String(h.title || h.slug || "Untitled"),
			description: String(h.description || ""),
			author: String(h.author || ""),
			projectType: String(h.project_type || "mod"),
			iconUrl: String(h.icon_url || ""),
			downloads: Number(h.downloads || 0),
			follows: Number(h.follows || h.followers || 0),
			latestVersion: String(h.latest_version || ""),
			latestGameVersion: latestGv,
			supports263: has263,
			clientSide: String(h.client_side || ""),
			serverSide: String(h.server_side || ""),
			loaders: loaders,
			categories: rawCats.slice(0, 12),
			displayCategories: dispCats,
			versions: sortedVers.slice(-6)
		};
	}

	function executeSearchOnce(q, projectType, mcVersion, loader, category, sort, offset, limit, forceRefresh) {
		var normLoader = normalizeLoaderFilter(projectType, loader);
		var normCat = normalizeCategoryFilter(category);
		var params = [];
		if (q) { params.push("query=" + encodeURIComponent(q)); }
		params.push("facets=" + encodeURIComponent(buildFacets(projectType, mcVersion, normLoader, normCat)));
		params.push("index=" + encodeURIComponent(sort));
		params.push("offset=" + offset);
		params.push("limit=" + limit);
		var url = "https://api.modrinth.com/v2/search?" + params.join("&");

		if (!forceRefresh) {
			var cached = searchCache[url];
			if (cached && (Date.now() - cached.at) < SEARCH_CACHE_TTL_MS) {
				return Promise.resolve(cached.data);
			}
		}
		return relayHttpGet(url, { accept: "application/json", gzip: true, maxBytes: MAX_API_BYTES }).then(function (res) {
			recordRelay(res);
			if (res.status !== 200) {
				throw new Error("Modrinth search HTTP " + res.status);
			}
			var parsed = JSON.parse(utf8ToStr(res.body));
			var rawHits = Array.isArray(parsed.hits) ? parsed.hits : [];
			var hits = rawHits.map(mapSearchHit);
			var actualOffset = Number(parsed.offset || offset || 0);
			var totalHits = Number(parsed.total_hits !== undefined ? parsed.total_hits : hits.length);
			var nextOffset = actualOffset + rawHits.length;
			var out = {
				hits: hits,
				offset: actualOffset,
				limit: Number(parsed.limit || limit),
				rawHitCount: rawHits.length,
				nextOffset: nextOffset,
				totalHits: totalHits,
				hasMore: rawHits.length > 0 && nextOffset < totalHits,
				appliedLoader: normLoader,
				appliedCategory: normCat,
				appliedMcVersion: mcVersion || "any",
				fallbackNote: "",
				relayLabel: res.relayLabel,
				transport: res.transport
			};
			putSearchCache(url, out);
			return out;
		});
	}

	function search(opts) {
		var q = normalizeSearchQuery((opts && opts.query) || "");
		var projectType = String((opts && opts.projectType) || "mod");
		var mcVersion = String((opts && opts.mcVersion) || "any");
		var loader = normalizeLoaderFilter(projectType, opts && opts.loader);
		var category = normalizeCategoryFilter(opts && opts.category);
		var sort = String((opts && opts.sort) || (q ? "relevance" : "downloads"));
		var offset = Math.max(0, (opts && opts.offset) | 0);
		var limit = Math.max(1, Math.min(100, ((opts && opts.limit) | 0) || 20));
		var forceRefresh = !!(opts && (opts.forceRefresh || opts.noCache));
		var autoFallback = !(opts && opts.autoFallback === false);
		var includeImpossible = !!(opts && opts.includeImpossible === true);
		var exactQueryImpossible = (!includeImpossible && (projectType === "mod" || projectType === "all") && q)
			? getImpossibleQueryReason(q) : "";

		function runSearchOnce(sq, sType, sMc, sLoader, sCat, sSort, sOff, sLim) {
			function fetchPage(curOff, remainingSkips, lastHiddenNote) {
				return executeSearchOnce(sq, sType, sMc, sLoader, sCat, sSort, curOff, sLim, forceRefresh).then(function (r) {
					var filtered = applyImpossibleFilter(r, includeImpossible, sq);
					var note = filtered.fallbackNote || lastHiddenNote || "";
					if (!includeImpossible && !exactQueryImpossible && filtered.hits.length === 0
						&& filtered.hiddenImpossibleCount > 0 && filtered.hasMore
						&& filtered.rawHitCount > 0 && remainingSkips > 0
						&& filtered.nextOffset > curOff) {
						return fetchPage(filtered.nextOffset, remainingSkips - 1, note);
					}
					if (filtered.hits.length === 0 && !filtered.fallbackNote && note) {
						return shallowCloneOpts(filtered, "fallbackNote", note);
					}
					return filtered;
				});
			}
			return fetchPage(sOff, 3, "");
		}

		return runSearchOnce(q, projectType, mcVersion, loader, category, sort, offset, limit).then(function (res) {
			if (!autoFallback || offset > 0 || !q || (res.hits && res.hits.length > 0)) {
				return res;
			}
			if (exactQueryImpossible) {
				return res.fallbackNote ? res : shallowCloneOpts(res, "fallbackNote", exactQueryImpossible);
			}
			var chain = Promise.resolve(res);
			// Auto-fallback 0: if category filter yielded 0 hits, broaden to all categories
			if (category) {
				chain = chain.then(function (cur) {
					if (cur.hits && cur.hits.length > 0) { return cur; }
					return runSearchOnce(q, projectType, mcVersion, loader, "", sort, 0, limit).then(function (broader) {
						if (broader.hits && broader.hits.length > 0) {
							return shallowCloneOpts(broader, "fallbackNote", "No matches in " + category + " - showing all categories");
						}
						return cur;
					}, function () { return cur; });
				});
			}
			// Auto-fallback 1: if MC version filter yielded 0 hits, broaden to all MC versions
			if (mcVersion !== "any") {
				chain = chain.then(function (cur) {
					if (cur.hits && cur.hits.length > 0) { return cur; }
					return runSearchOnce(q, projectType, "any", loader, "", sort, 0, limit).then(function (broader) {
						if (broader.hits && broader.hits.length > 0) {
							return shallowCloneOpts(broader, "fallbackNote", "No MC " + mcVersion + " matches - showing all versions");
						}
						return cur;
					}, function () { return cur; });
				});
			}
			// Auto-fallback 2: if loader filter yielded 0 hits, broaden to all loaders so users never miss Forge/Quilt mods
			if (loader !== "all" && (projectType === "mod" || projectType === "modpack")) {
				chain = chain.then(function (cur) {
					if (cur.hits && cur.hits.length > 0) { return cur; }
					return runSearchOnce(q, projectType, "any", "all", "", sort, 0, limit).then(function (allRes) {
						if (allRes.hits && allRes.hits.length > 0) {
							return shallowCloneOpts(allRes, "fallbackNote", "No Fabric/Quilt matches - showing all loaders");
						}
						return cur;
					}, function () { return cur; });
				});
			}
			// Auto-fallback 3: exact project ID or slug lookup (e.g. P7dR8mSH or pasted slug)
			if (/^[a-zA-Z0-9_-]{3,64}$/.test(q)) {
				chain = chain.then(function (cur) {
					if (cur.hits && cur.hits.length > 0) { return cur; }
					return getProject(q).then(function (proj) {
						if (!proj || !proj.id) { return cur; }
						if (projectType !== "all" && proj.projectType !== projectType) { return cur; }
						if (!includeImpossible && proj.projectType === "mod") {
							var impWhy = getImpossibleModReason(proj.slug, proj.id);
							if (impWhy) {
								return shallowCloneOpts(cur, "fallbackNote", (proj.title || proj.slug) + ": " + impWhy);
							}
						}
						var singleHit = mapSearchHit({
							project_id: proj.id,
							slug: proj.slug,
							title: proj.title,
							description: proj.description,
							author: "",
							project_type: proj.projectType,
							icon_url: proj.iconUrl,
							downloads: proj.downloads,
							follows: proj.followers,
							latest_version: "",
							client_side: proj.clientSide,
							server_side: proj.serverSide,
							categories: proj.categories.concat(proj.loaders || []),
							display_categories: proj.categories,
							loaders: proj.loaders,
							versions: proj.gameVersions
						});
						return {
							hits: [singleHit],
							offset: 0,
							limit: limit,
							rawHitCount: 1,
							nextOffset: 1,
							totalHits: 1,
							hasMore: false,
							appliedLoader: "all",
							appliedMcVersion: "any",
							fallbackNote: "Matched exact project ID / slug",
							relayLabel: proj.relayLabel || cur.relayLabel,
							transport: proj.transport || cur.transport
						};
					}, function () { return cur; });
				});
			}
			return chain;
		});
	}

	function getProject(idOrSlug) {
		var clean = encodeURIComponent(String(idOrSlug || "").trim());
		var url = "https://api.modrinth.com/v2/project/" + clean;
		return relayHttpGet(url, { accept: "application/json", gzip: true, maxBytes: MAX_API_BYTES }).then(function (res) {
			recordRelay(res);
			if (res.status !== 200) { throw new Error("Modrinth project HTTP " + res.status); }
			var p = JSON.parse(utf8ToStr(res.body));
			return {
				id: String(p.id || ""),
				slug: String(p.slug || ""),
				title: String(p.title || ""),
				description: String(p.description || ""),
				body: String(p.body || ""),
				projectType: String(p.project_type || "mod"),
				iconUrl: String(p.icon_url || ""),
				downloads: Number(p.downloads || 0),
				followers: Number(p.followers || 0),
				clientSide: String(p.client_side || ""),
				serverSide: String(p.server_side || ""),
				license: p.license && p.license.id ? String(p.license.id) : "",
				categories: Array.isArray(p.categories) ? p.categories : [],
				loaders: Array.isArray(p.loaders) ? p.loaders : [],
				gameVersions: Array.isArray(p.game_versions) ? p.game_versions : [],
				sourceUrl: String(p.source_url || ""),
				wikiUrl: String(p.wiki_url || ""),
				relayLabel: res.relayLabel,
				transport: res.transport
			};
		});
	}

	function mapVersionObj(v) {
		if (!v || typeof v !== "object") { return null; }
		var files = Array.isArray(v.files) ? v.files : [];
		var primary = null;
		for (var j = 0; j < files.length; j++) {
			if (files[j] && files[j].primary) { primary = files[j]; break; }
		}
		if (!primary && files.length) { primary = files[0]; }
		if (!primary || !primary.url) { return null; }
		var rawDeps = Array.isArray(v.dependencies) ? v.dependencies : [];
		var deps = [];
		var reqDepCount = 0;
		for (var d = 0; d < rawDeps.length; d++) {
			var dep = rawDeps[d];
			if (!dep || typeof dep !== "object") { continue; }
			var dtype = String(dep.dependency_type || "").toLowerCase();
			var dpId = dep.project_id ? String(dep.project_id) : "";
			var dvId = dep.version_id ? String(dep.version_id) : "";
			if (!dpId && !dvId && dtype !== "required") { continue; }
			if (dtype === "required") { reqDepCount++; }
			deps.push({
				projectId: dpId,
				versionId: dvId,
				fileName: String(dep.file_name || ""),
				dependencyType: dtype
			});
		}
		return {
			id: String(v.id || ""),
			projectId: String(v.project_id || ""),
			name: String(v.name || v.version_number || ""),
			versionNumber: String(v.version_number || ""),
			versionType: String(v.version_type || "release"),
			datePublished: String(v.date_published || ""),
			downloads: Number(v.downloads || 0),
			gameVersions: Array.isArray(v.game_versions) ? v.game_versions : [],
			loaders: Array.isArray(v.loaders) ? v.loaders : [],
			fileUrl: String(primary.url),
			filename: String(primary.filename || "modrinth-download.jar"),
			fileSize: Number(primary.size || 0),
			sha1: primary.hashes && primary.hashes.sha1 ? String(primary.hashes.sha1) : "",
			sha512: primary.hashes && primary.hashes.sha512 ? String(primary.hashes.sha512) : "",
			requiredDepCount: reqDepCount,
			dependencies: deps
		};
	}

	function getVersion(versionId) {
		var clean = encodeURIComponent(String(versionId || "").trim());
		var url = "https://api.modrinth.com/v2/version/" + clean;
		return relayHttpGet(url, { accept: "application/json", gzip: true, maxBytes: MAX_API_BYTES }).then(function (res) {
			recordRelay(res);
			if (res.status !== 200) { throw new Error("Modrinth version HTTP " + res.status); }
			return mapVersionObj(JSON.parse(utf8ToStr(res.body)));
		});
	}

	function getProjectsBatch(ids) {
		if (!ids || !ids.length) { return Promise.resolve([]); }
		var url = "https://api.modrinth.com/v2/projects?ids=" + encodeURIComponent(JSON.stringify(ids));
		return relayHttpGet(url, { accept: "application/json", gzip: true, maxBytes: MAX_API_BYTES }).then(function (res) {
			recordRelay(res);
			if (res.status !== 200) { return []; }
			var arr = JSON.parse(utf8ToStr(res.body));
			return Array.isArray(arr) ? arr : [];
		}, function () { return []; });
	}

	function getVersions(idOrSlug, opts) {
		var clean = encodeURIComponent(String(idOrSlug || "").trim());
		var baseParams = [];
		if (opts && Array.isArray(opts.loaders) && opts.loaders.length) {
			baseParams.push("loaders=" + encodeURIComponent(JSON.stringify(opts.loaders)));
		} else if (opts && opts.loader) {
			var l = String(opts.loader).toLowerCase();
			if (l === "compatible" || l === "fabric-quilt") {
				baseParams.push("loaders=" + encodeURIComponent(JSON.stringify(["fabric", "quilt"])));
			} else if (l !== "all" && l !== "any") {
				baseParams.push("loaders=" + encodeURIComponent(JSON.stringify([opts.loader])));
			}
		}
		var maxResults = (opts && (opts.maxResults | 0) > 0) ? Math.min(250, opts.maxResults | 0) : 100;
		var fetchList = function (gameVersions) {
			var params = baseParams.slice();
			if (Array.isArray(gameVersions) && gameVersions.length) {
				params.push("game_versions=" + encodeURIComponent(JSON.stringify(gameVersions)));
			}
			params.push("include_changelog=false");
			var url = "https://api.modrinth.com/v2/project/" + clean + "/version" + (params.length ? "?" + params.join("&") : "");
			return relayHttpGet(url, { accept: "application/json", gzip: true, maxBytes: MAX_VERSIONS_API_BYTES, timeoutMs: REQUEST_TIMEOUT_MS }).then(function (res) {
				recordRelay(res);
				if (res.status !== 200) { throw new Error("Modrinth versions HTTP " + res.status); }
				var arr = JSON.parse(utf8ToStr(res.body));
				if (!Array.isArray(arr)) { return []; }
				var out = [];
				for (var i = 0; i < arr.length && out.length < maxResults; i++) {
					var mapped = mapVersionObj(arr[i]);
					if (mapped) { out.push(mapped); }
				}
				return out;
			});
		};
		if (opts && Array.isArray(opts.gameVersions) && opts.gameVersions.length) {
			return fetchList(opts.gameVersions);
		}
		var wantsAll = !!(opts && (opts.allVersions || String(opts.mcVersion || "").toLowerCase() === "any"));
		if (wantsAll) {
			return fetchList(null);
		}
		// Fast path: query 26.3 builds first so mega-history modpacks like OneClient (3,300+ versions,
		// >46 MB uncompressed) return in <0.5 MB; fall back to unfiltered (64 MB cap) if none exist.
		return fetchList(FAST_TARGET_GAME_VERSIONS).then(function (list) {
			if (list && list.length > 0) { return list; }
			return fetchList(null);
		});
	}

	// =========================================================================
	// Pure-JS RFC 1951 DEFLATE Inflate, ZIP Reader, Lenient JSON & JiJ Metadata
	// =========================================================================

	var INFLATE_CL_ORDER = [16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15];
	var INFLATE_LEN_BASE = [
		3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31,
		35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258
	];
	var INFLATE_LEN_EXTRA = [
		0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2,
		3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0
	];
	var INFLATE_DIST_BASE = [
		1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193,
		257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577
	];
	var INFLATE_DIST_EXTRA = [
		0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6,
		7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13
	];
	var INFLATE_FAST_BITS = 9;
	var INFLATE_FAST_SIZE = 1 << INFLATE_FAST_BITS;
	var INFLATE_FAST_MASK = INFLATE_FAST_SIZE - 1;

	// inflateRaw is synchronous. Keep the three simultaneously live dynamic trees
	// separate from one another and from the fixed trees.
	function makeInflateTree(size) {
		return { counts: new Int32Array(16), symbols: new Uint16Array(size), fast: new Uint16Array(INFLATE_FAST_SIZE), maxBits: 0 };
	}
	var inflateOffsets = new Int32Array(16);
	var inflateClLens = new Uint8Array(19);
	var inflateLengths = new Uint8Array(320);
	var inflateClTree = makeInflateTree(19);
	var inflateLitTree = makeInflateTree(288);
	var inflateDistTree = makeInflateTree(32);

	function buildInflateHuffman(lens, offset, count, tree) {
		tree = tree || makeInflateTree(count);
		var counts = tree.counts;
		counts.fill(0);
		var maxBits = 0;
		var i;
		for (i = 0; i < count; i++) {
			var l = lens[offset + i];
			if (l > 0) {
				counts[l]++;
				if (l > maxBits) { maxBits = l; }
			}
		}
		var offsets = inflateOffsets;
		var total = 0;
		for (i = 1; i <= 15; i++) {
			offsets[i] = total;
			total += counts[i];
		}
		var symbols = tree.symbols;
		for (i = 0; i < count; i++) {
			var len = lens[offset + i];
			if (len > 0) {
				symbols[offsets[len]++] = i;
			}
		}
		var fast = tree.fast;
		fast.fill(0);
		var code = 0;
		var symIdx = 0;
		for (var bits = 1; bits <= maxBits; bits++) {
			var cnt = counts[bits];
			if (bits <= INFLATE_FAST_BITS) {
				var step = 1 << bits;
				for (var c = 0; c < cnt; c++) {
					var sym = symbols[symIdx++];
					var rev = 0;
					var tmp = code;
					for (var b = 0; b < bits; b++) {
						rev = (rev << 1) | (tmp & 1);
						tmp >>>= 1;
					}
					var packed = ((sym << 4) | bits) & 0xffff;
					for (var idx = rev; idx < INFLATE_FAST_SIZE; idx += step) {
						fast[idx] = packed;
					}
					code++;
				}
			} else {
				symIdx += cnt;
				code += cnt;
			}
			code <<= 1;
		}
		tree.maxBits = maxBits;
		return tree;
	}

	var INFLATE_FIXED_LIT = (function () {
		var lens = new Uint8Array(288);
		var i;
		for (i = 0; i <= 143; i++) { lens[i] = 8; }
		for (i = 144; i <= 255; i++) { lens[i] = 9; }
		for (i = 256; i <= 279; i++) { lens[i] = 7; }
		for (i = 280; i <= 287; i++) { lens[i] = 8; }
		return buildInflateHuffman(lens, 0, 288);
	})();

	var INFLATE_FIXED_DIST = (function () {
		var lens = new Uint8Array(32);
		for (var i = 0; i < 32; i++) { lens[i] = 5; }
		return buildInflateHuffman(lens, 0, 32);
	})();

	function inflateRaw(src, expectedSize, maxBytes) {
		var limit = maxBytes || (16 * 1024 * 1024);
		var srcLen = src.length;
		var bytePos = 0;
		var bitBuf = 0;
		var bitCount = 0;

		var initCap = (expectedSize > 0 && expectedSize <= limit)
			? expectedSize
			: Math.min(limit, Math.max(srcLen * 2, 1024));
		var out = new Uint8Array(initCap);
		var outCap = initCap;
		var outPos = 0;

		function ensureOut(extra) {
			var needed = outPos + extra;
			if (needed > limit) {
				throw new Error("DEFLATE output exceeded max size (" + limit + ")");
			}
			if (needed <= outCap) { return; }
			var nextCap = outCap;
			while (nextCap < needed) {
				nextCap = nextCap < 65536 ? (nextCap * 2) : (nextCap + (nextCap >>> 1));
				if (nextCap > limit) { nextCap = limit; break; }
			}
			var next = new Uint8Array(nextCap);
			next.set(out.subarray(0, outPos));
			out = next;
			outCap = nextCap;
		}

		function readBits(n) {
			if (n === 0) { return 0; }
			while (bitCount < n) {
				if (bytePos >= srcLen) {
					throw new Error("Unexpected end of DEFLATE stream");
				}
				bitBuf |= src[bytePos++] << bitCount;
				bitCount += 8;
			}
			var val = bitBuf & ((1 << n) - 1);
			bitBuf >>>= n;
			bitCount -= n;
			return val;
		}

		function decodeSym(huff) {
			while (bitCount < 15 && bytePos < srcLen) {
				bitBuf |= src[bytePos++] << bitCount;
				bitCount += 8;
			}
			var f = huff.fast[bitBuf & INFLATE_FAST_MASK];
			if (f !== 0) {
				var flen = f & 15;
				if (flen <= bitCount) {
					bitBuf >>>= flen;
					bitCount -= flen;
					return f >>> 4;
				}
			}
			var code = 0;
			var first = 0;
			var index = 0;
			var maxBits = huff.maxBits;
			var counts = huff.counts;
			var symbols = huff.symbols;
			for (var len = 1; len <= maxBits; len++) {
				if (bitCount === 0) {
					if (bytePos >= srcLen) {
						throw new Error("Truncated DEFLATE Huffman code");
					}
					bitBuf = src[bytePos++];
					bitCount = 8;
				}
				code |= (bitBuf & 1);
				bitBuf >>>= 1;
				bitCount--;
				var cnt = counts[len];
				if (code - cnt < first) {
					return symbols[index + (code - first)];
				}
				index += cnt;
				first = (first + cnt) << 1;
				code <<= 1;
			}
			throw new Error("Invalid DEFLATE Huffman code");
		}

		var bfinal = 0;
		while (!bfinal) {
			bfinal = readBits(1);
			var btype = readBits(2);
			if (btype === 0) {
				var drop = bitCount & 7;
				bitBuf >>>= drop;
				bitCount -= drop;
				var unread = bitCount >>> 3;
				bytePos -= unread;
				bitBuf = 0;
				bitCount = 0;
				if (bytePos + 4 > srcLen) { throw new Error("Truncated DEFLATE stored header"); }
				var slen = src[bytePos] | (src[bytePos + 1] << 8);
				var nlen = src[bytePos + 2] | (src[bytePos + 3] << 8);
				bytePos += 4;
				if ((slen ^ 0xffff) !== nlen) { throw new Error("Corrupt DEFLATE stored length"); }
				if (bytePos + slen > srcLen) { throw new Error("Truncated DEFLATE stored payload"); }
				ensureOut(slen);
				out.set(src.subarray(bytePos, bytePos + slen), outPos);
				outPos += slen;
				bytePos += slen;
			} else if (btype === 1 || btype === 2) {
				var litTree, distTree;
				if (btype === 1) {
					litTree = INFLATE_FIXED_LIT;
					distTree = INFLATE_FIXED_DIST;
				} else {
					var hlit = readBits(5) + 257;
					var hdist = readBits(5) + 1;
					var hclen = readBits(4) + 4;
					var clLens = inflateClLens.fill(0);
					for (var ci = 0; ci < hclen; ci++) {
						clLens[INFLATE_CL_ORDER[ci]] = readBits(3);
					}
					var clTree = buildInflateHuffman(clLens, 0, 19, inflateClTree);
					var totalLens = hlit + hdist;
					var lengths = inflateLengths;
					var li = 0;
					while (li < totalLens) {
						var csym = decodeSym(clTree);
						if (csym < 16) {
							lengths[li++] = csym;
						} else if (csym === 16) {
							if (li === 0) { throw new Error("Invalid DEFLATE repeat code"); }
							var rep16 = 3 + readBits(2);
							var prevL = lengths[li - 1];
							for (var r16 = 0; r16 < rep16 && li < totalLens; r16++) { lengths[li++] = prevL; }
						} else if (csym === 17) {
							var rep17 = 3 + readBits(3);
							for (var r17 = 0; r17 < rep17 && li < totalLens; r17++) { lengths[li++] = 0; }
						} else if (csym === 18) {
							var rep18 = 11 + readBits(7);
							for (var r18 = 0; r18 < rep18 && li < totalLens; r18++) { lengths[li++] = 0; }
						} else {
							throw new Error("Invalid DEFLATE code length symbol");
						}
					}
					litTree = buildInflateHuffman(lengths, 0, hlit, inflateLitTree);
					distTree = buildInflateHuffman(lengths, hlit, hdist, inflateDistTree);
				}

				for (;;) {
					var sym = decodeSym(litTree);
					if (sym < 256) {
						if (outPos >= outCap) { ensureOut(1); }
						out[outPos++] = sym;
					} else if (sym === 256) {
						break;
					} else {
						var lIdx = sym - 257;
						if (lIdx < 0 || lIdx >= 29) { throw new Error("Invalid DEFLATE length symbol"); }
						var copyLen = INFLATE_LEN_BASE[lIdx] + readBits(INFLATE_LEN_EXTRA[lIdx]);
						var dSym = decodeSym(distTree);
						if (dSym < 0 || dSym >= 30) { throw new Error("Invalid DEFLATE distance symbol"); }
						var dist = INFLATE_DIST_BASE[dSym] + readBits(INFLATE_DIST_EXTRA[dSym]);
						if (dist <= 0 || dist > outPos) { throw new Error("DEFLATE distance out of range"); }
						ensureOut(copyLen);
						var srcOff = outPos - dist;
						for (var k = 0; k < copyLen; k++) {
							out[outPos++] = out[srcOff + k];
						}
					}
				}
			} else {
				throw new Error("Invalid DEFLATE block type " + btype);
			}
		}
		return outPos === out.length ? out : out.subarray(0, outPos);
	}

	function toUint8Array(data) {
		if (!data) { return null; }
		if (data instanceof Uint8Array && !(typeof Buffer !== "undefined" && Buffer.isBuffer && Buffer.isBuffer(data))) {
			return data;
		}
		if (data instanceof ArrayBuffer) {
			return new Uint8Array(data);
		}
		if (ArrayBuffer.isView(data)) {
			return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
		}
		return null;
	}

	function readU16LE(u8, off) {
		return u8[off] | (u8[off + 1] << 8);
	}

	function readU32LE(u8, off) {
		return (u8[off] | (u8[off + 1] << 8) | (u8[off + 2] << 16) | (u8[off + 3] << 24)) >>> 0;
	}

	function normalizeZipPath(raw) {
		var p = String(raw || "").replace(/\\/g, "/");
		while (p.indexOf("/") === 0) { p = p.slice(1); }
		if (!p || p === ".." || p.indexOf("../") >= 0) { return ""; }
		return p;
	}

	function indexZipEntries(u8) {
		if (!u8 || u8.length < 22) { return null; }
		if (u8[0] !== 0x50 || u8[1] !== 0x4b || (u8[2] !== 0x03 && u8[2] !== 0x05 && u8[2] !== 0x07)) {
			return null;
		}
		var len = u8.length;
		var minPos = Math.max(0, len - 22 - 65535);
		var eocd = -1;
		var fallbackEocd = -1;
		for (var pos = len - 22; pos >= minPos; pos--) {
			if (u8[pos] === 0x50 && u8[pos + 1] === 0x4b && u8[pos + 2] === 0x05 && u8[pos + 3] === 0x06) {
				var cLen = readU16LE(u8, pos + 20);
				if (pos + 22 + cLen === len) { eocd = pos; break; }
				if (fallbackEocd < 0) { fallbackEocd = pos; }
			}
		}
		if (eocd < 0) { eocd = fallbackEocd; }

		var entries = Object.create(null);
		var names = [];
		var MAX_ENTRIES = 131072;

		if (eocd >= 0) {
			var cdSize = readU32LE(u8, eocd + 12);
			var cdOff = readU32LE(u8, eocd + 16);
			if (cdSize !== 0xffffffff && cdOff !== 0xffffffff && cdOff + cdSize <= eocd) {
				var p = cdOff;
				var end = cdOff + cdSize;
				var count = 0;
				while (p + 46 <= end && count < MAX_ENTRIES) {
					if (readU32LE(u8, p) !== 0x02014b50) { break; }
					var flags = readU16LE(u8, p + 8);
					var method = readU16LE(u8, p + 10);
					var compSize = readU32LE(u8, p + 20);
					var uncompSize = readU32LE(u8, p + 24);
					var nameLen = readU16LE(u8, p + 28);
					var extraLen = readU16LE(u8, p + 30);
					var commLen = readU16LE(u8, p + 32);
					var localOff = readU32LE(u8, p + 42);
					var next = p + 46 + nameLen + extraLen + commLen;
					if (next > end) { break; }
					var rawName = utf8ToStr(u8.subarray(p + 46, p + 46 + nameLen));
					p = next;
					count++;
					if ((flags & 1) !== 0 || (method !== 0 && method !== 8)) { continue; }
					if (rawName.length && rawName.charAt(rawName.length - 1) === "/") { continue; }
					if (compSize === 0xffffffff || uncompSize === 0xffffffff || localOff === 0xffffffff) { continue; }
					var clean = normalizeZipPath(rawName);
					if (!clean) { continue; }
					if (!entries[clean]) { names.push(clean); }
					entries[clean] = {
						name: clean,
						method: method,
						compSize: compSize,
						uncompSize: uncompSize,
						localOff: localOff
					};
				}
				return { entries: entries, names: names };
			}
		}

		// Fallback local-header scan for streaming/non-standard archives without EOCD
		var lp = 0;
		var lcount = 0;
		while (lp + 30 <= len && lcount < MAX_ENTRIES) {
			if (readU32LE(u8, lp) !== 0x04034b50) { break; }
			var lFlags = readU16LE(u8, lp + 6);
			var lMethod = readU16LE(u8, lp + 8);
			var lComp = readU32LE(u8, lp + 18);
			var lUncomp = readU32LE(u8, lp + 22);
			var lNameLen = readU16LE(u8, lp + 26);
			var lExtraLen = readU16LE(u8, lp + 28);
			var dataStart = lp + 30 + lNameLen + lExtraLen;
			if ((lFlags & 8) !== 0 || dataStart + lComp > len) { break; }
			var lName = utf8ToStr(u8.subarray(lp + 30, lp + 30 + lNameLen));
			if ((lFlags & 1) === 0 && (lMethod === 0 || lMethod === 8) && lName.charAt(lName.length - 1) !== "/") {
				var lClean = normalizeZipPath(lName);
				if (lClean) {
					if (!entries[lClean]) { names.push(lClean); }
					entries[lClean] = {
						name: lClean,
						method: lMethod,
						compSize: lComp,
						uncompSize: lUncomp,
						localOff: lp
					};
				}
			}
			lp = dataStart + lComp;
			lcount++;
		}
		return names.length ? { entries: entries, names: names } : null;
	}

	function readZipEntryBytes(u8, entry, maxBytes) {
		if (!u8 || !entry) { return null; }
		var cap = maxBytes || (16 * 1024 * 1024);
		var off = entry.localOff;
		if (off < 0 || off + 30 > u8.length || readU32LE(u8, off) !== 0x04034b50) {
			return null;
		}
		var nameLen = readU16LE(u8, off + 26);
		var extraLen = readU16LE(u8, off + 28);
		var dataOff = off + 30 + nameLen + extraLen;
		if (dataOff < 0 || dataOff + entry.compSize > u8.length) {
			return null;
		}
		if (entry.method === 0) {
			if (entry.compSize > cap) { return null; }
			return u8.subarray(dataOff, dataOff + entry.compSize);
		}
		if (entry.method === 8) {
			return inflateRaw(u8.subarray(dataOff, dataOff + entry.compSize), entry.uncompSize, cap);
		}
		return null;
	}

	function parseLenientJson(text) {
		var s = String(text || "");
		if (s.charCodeAt(0) === 0xfeff) { s = s.slice(1); }
		try {
			return JSON.parse(s);
		} catch (e1) {}
		// Single-pass string-aware cleanup: strip line/block comments, trailing commas, raw newlines inside strings
		var out = "";
		var inStr = false;
		var esc = false;
		var n = s.length;
		for (var i = 0; i < n; i++) {
			var ch = s.charAt(i);
			if (inStr) {
				if (esc) {
					out += ch;
					esc = false;
				} else if (ch === "\\") {
					out += ch;
					esc = true;
				} else if (ch === "\"") {
					out += ch;
					inStr = false;
				} else if (ch === "\r") {
					out += "\\r";
				} else if (ch === "\n") {
					out += "\\n";
				} else if (ch === "\t") {
					out += "\\t";
				} else {
					out += ch;
				}
				continue;
			}
			if (ch === "\"") {
				inStr = true;
				out += ch;
				continue;
			}
			if (ch === "/" && i + 1 < n) {
				var nxt = s.charAt(i + 1);
				if (nxt === "/") {
					i += 2;
					while (i < n && s.charAt(i) !== "\n") { i++; }
					out += "\n";
					continue;
				}
				if (nxt === "*") {
					i += 2;
					while (i + 1 < n && !(s.charAt(i) === "*" && s.charAt(i + 1) === "/")) { i++; }
					i++;
					continue;
				}
			}
			out += ch;
		}
		// Strip trailing commas before closing } or ] outside strings
		var finalStr = "";
		inStr = false;
		esc = false;
		for (var j = 0; j < out.length; j++) {
			var c = out.charAt(j);
			if (inStr) {
				finalStr += c;
				if (esc) { esc = false; }
				else if (c === "\\") { esc = true; }
				else if (c === "\"") { inStr = false; }
				continue;
			}
			if (c === "\"") {
				inStr = true;
				finalStr += c;
				continue;
			}
			if (c === ",") {
				var k = j + 1;
				while (k < out.length && (out.charAt(k) === " " || out.charAt(k) === "\t" || out.charAt(k) === "\r" || out.charAt(k) === "\n")) {
					k++;
				}
				if (k < out.length && (out.charAt(k) === "}" || out.charAt(k) === "]")) {
					continue;
				}
			}
			finalStr += c;
		}
		return JSON.parse(finalStr);
	}

	// =========================================================================
	// Mod ID Normalization, Built-ins, Aliases & Curated Modrinth Slug Mapping
	// =========================================================================

	function flatModToken(s) {
		return String(s || "").trim().toLowerCase().replace(/[-_\s]/g, "");
	}

	function cleanModId(s) {
		return String(s || "").trim().toLowerCase();
	}

	var BUILTIN_DEP_SET = (function () {
		var list = [
			"minecraft", "java", "fabricloader", "fabric-loader", "modloader",
			"forge", "neoforge", "fml", "javafml", "lowcodefml",
			"quilt_loader", "quilt-loader", "quilt_base", "quilt-base",
			"mixinextras", "com_llamalad7_mixinextras", "com_github_llamalad7_mixinextras",
			"sponge-mixin", "org_spongepowered_mixin",
			"org_jetbrains_annotations",
			"org_jetbrains_kotlin_kotlin_stdlib",
			"org_jetbrains_kotlin_kotlin_stdlib_jdk7",
			"org_jetbrains_kotlin_kotlin_stdlib_jdk8",
			"org_jetbrains_kotlin_kotlin_reflect",
			"org_jetbrains_kotlinx_kotlinx_coroutines_core_jvm",
			"org_jetbrains_kotlinx_kotlinx_coroutines_jdk8",
			"org_jetbrains_kotlinx_kotlinx_serialization_core_jvm",
			"org_jetbrains_kotlinx_kotlinx_serialization_json_jvm",
			"com_electronwill_night_config_core",
			"com_electronwill_night_config_toml",
			"org_apache_logging_log4j_log4j_core"
		];
		var map = Object.create(null);
		for (var i = 0; i < list.length; i++) {
			map[list[i]] = true;
			map[flatModToken(list[i])] = true;
		}
		return map;
	})();

	function isBuiltinDependency(modId) {
		var id = cleanModId(modId);
		if (!id) { return true; }
		if (BUILTIN_DEP_SET[id] || BUILTIN_DEP_SET[flatModToken(id)]) { return true; }
		if (id.indexOf("java-") === 0 || id.indexOf("openjdk") === 0) { return true; }
		if (id.indexOf("org_jetbrains_kotlin") === 0 || id.indexOf("org_jetbrains_kotlinx") === 0) { return true; }
		return false;
	}

	function isFabricApiSubmodule(modId) {
		var id = cleanModId(modId);
		if (!id) { return false; }
		if (id === "fabric" || id === "fabric-api" || id === "fabric-api-base" || id === "fabric-renderer-indigo") {
			return true;
		}
		if (id === "fabricloader" || id === "fabric-loader" || id.indexOf("fabric-language-") === 0) {
			return false;
		}
		// Third-party lucko permissions API is separate from official Fabric API (fabric-permission-api-v1)
		if (id === "fabric-permissions-api" || id === "fabric-permissions-api-v0") {
			return false;
		}
		return /^fabric-[a-z0-9-]+-v\d+$/.test(id);
	}

	var MOD_ALIAS_GROUPS = [
		["fabric-api", "fabric"],
		["fabric-language-kotlin", "fabric_language_kotlin", "flk"],
		["yet_another_config_lib_v3", "yet_another_config_lib", "yet-another-config-lib", "yacl"],
		["cloth-config", "cloth-config2", "cloth_config", "cloth-basic-math"],
		["malilib"],
		["architectury", "architectury-api", "architectury_api"],
		["cicada", "cicada-lib", "cicada_lib"],
		["searchables"],
		["placeholder-api", "placeholder_api", "placeholderapi"],
		["libipn", "lib-ipn", "lib_ipn"],
		["bookshelf", "bookshelf-lib"],
		["badpackets", "bad-packets", "bad_packets"],
		["creativecore", "creative-core", "creative_core"],
		["midnightlib", "midnight-lib", "midnight_lib"],
		["prickle", "prickle-lib"],
		["supermartijn642configlib", "supermartijn642s-config-lib"],
		["supermartijn642corelib", "supermartijn642s-core-lib"],
		["mezz_config", "mezz-config"],
		["owo", "owo-lib", "owo_lib"],
		["collective"],
		["balm", "balm-fabric"],
		["glitchcore", "glitch-core"],
		["terrablender", "terra-blender"],
		["cardinal-components-api", "cardinal-components", "cardinal-components-base"],
		["trinkets"],
		["fzzy_config", "fzzy-config"],
		["fzzy_core", "fzzy-core"],
		["geckolib", "geckolib3", "geckolib4"],
		["puzzleslib", "puzzles-lib"],
		["forgeconfigapiport", "forge-config-api-port"],
		["modmenu", "mod-menu"],
		["completeconfig", "completeconfig-base"],
		["yungsapi", "yungs-api"],
		["moonlight", "moonlight-lib"],
		["resourcefullib", "resourceful-lib"],
		["resourcefulconfig", "resourceful-config"],
		["iceberg"],
		["prism", "prism-lib"],
		["ukulib"],
		["polymer", "polymer-core", "polymer-bundled", "polymer-resource-pack"],
		["sgui"],
		["silk", "silk-all", "silk-core"],
		["xaerolib"],
		["fabric-permissions-api-v0", "fabric-permissions-api"],
		["commonnetworking", "common-networking"],
		["corgilib"],
		["kuma_api", "kuma-api"],
		["cristellib", "cristel-lib"],
		["lithostitched"],
		["athena"],
		["fusion", "fusion-connected-textures"],
		["biolith"],
		["accessories"],
		["tcdcommons", "tcdcommons-api"],
		["wthit", "waila"],
		["jade"],
		["roughlyenoughitems", "rei", "roughly-enough-items"],
		["jei"],
		["emi"],
		["sodium"],
		["iris"],
		["indium"],
		["lithium"],
		["ferritecore", "ferrite-core"],
		["entity_texture_features", "entitytexturefeatures", "etf"],
		["entity_model_features", "entity-model-features", "emf"],
		["jamlib"],
		["player-animator", "playeranimator"],
		["porting_lib", "porting-lib"],
		["azurelib"],
		["smartbrainlib"],
		["octolib", "octo-lib"],
		["spell_engine", "spell-engine"],
		["spell_power", "spell-power"],
		["tiny_config", "tiny-config"],
		["distanthorizons", "distant-horizons", "lod"]
	];

	var ALIAS_BY_FLAT = (function () {
		var map = Object.create(null);
		for (var i = 0; i < MOD_ALIAS_GROUPS.length; i++) {
			var grp = MOD_ALIAS_GROUPS[i];
			var flats = [];
			for (var j = 0; j < grp.length; j++) {
				var f = flatModToken(grp[j]);
				if (f && flats.indexOf(f) < 0) { flats.push(f); }
			}
			for (var k = 0; k < flats.length; k++) {
				map[flats[k]] = flats;
			}
		}
		return map;
	})();

	var MOD_ID_TO_MODRINTH_SLUGS = (function () {
		var entries = [
			["fabric-api", ["fabric-api"]],
			["fabric", ["fabric-api"]],
			["fabric-language-kotlin", ["fabric-language-kotlin"]],
			["flk", ["fabric-language-kotlin"]],
			["fabric-language-scala", ["fabric-language-scala"]],
			["yet_another_config_lib_v3", ["yacl"]],
			["yet_another_config_lib", ["yacl"]],
			["yet-another-config-lib", ["yacl"]],
			["yacl", ["yacl"]],
			["cloth-config", ["cloth-config"]],
			["cloth-config2", ["cloth-config"]],
			["cloth_config", ["cloth-config"]],
			["cloth-basic-math", ["cloth-config"]],
			["malilib", ["malilib"]],
			["architectury", ["architectury-api", "architectury"]],
			["architectury-api", ["architectury-api"]],
			["cicada", ["cicada", "cicada-lib"]],
			["cicada-lib", ["cicada", "cicada-lib"]],
			["searchables", ["searchables"]],
			["placeholder-api", ["placeholder-api"]],
			["placeholderapi", ["placeholder-api"]],
			["libipn", ["libipn"]],
			["bookshelf", ["bookshelf-lib", "bookshelf"]],
			["bookshelf-lib", ["bookshelf-lib", "bookshelf"]],
			["badpackets", ["badpackets"]],
			["creativecore", ["creativecore"]],
			["midnightlib", ["midnightlib"]],
			["prickle", ["prickle"]],
			["supermartijn642configlib", ["supermartijn642s-config-lib"]],
			["supermartijn642corelib", ["supermartijn642s-core-lib"]],
			["mezz_config", ["mezz-config"]],
			["mezz-config", ["mezz-config"]],
			["owo", ["owo-lib"]],
			["owo-lib", ["owo-lib"]],
			["collective", ["collective"]],
			["balm", ["balm"]],
			["glitchcore", ["glitchcore"]],
			["terrablender", ["terrablender"]],
			["cardinal-components", ["cardinal-components-api"]],
			["cardinal-components-base", ["cardinal-components-api"]],
			["cardinal-components-api", ["cardinal-components-api"]],
			["trinkets", ["trinkets"]],
			["fzzy_config", ["fzzy-config"]],
			["fzzy_core", ["fzzy-core"]],
			["geckolib", ["geckolib"]],
			["geckolib4", ["geckolib"]],
			["puzzleslib", ["puzzles-lib"]],
			["forgeconfigapiport", ["forge-config-api-port"]],
			["modmenu", ["modmenu"]],
			["completeconfig", ["completeconfig"]],
			["yungsapi", ["yungs-api"]],
			["moonlight", ["moonlight"]],
			["resourcefullib", ["resourceful-lib"]],
			["resourcefulconfig", ["resourceful-config"]],
			["iceberg", ["iceberg"]],
			["prism", ["prism-lib", "prism"]],
			["ukulib", ["ukulib"]],
			["polymer", ["polymer"]],
			["polymer-core", ["polymer"]],
			["polymer-bundled", ["polymer"]],
			["sgui", ["sgui"]],
			["silk", ["silk"]],
			["silk-all", ["silk"]],
			["xaerolib", ["xaerolib"]],
			["fabric-permissions-api-v0", ["fabric-permissions-api"]],
			["fabric-permissions-api", ["fabric-permissions-api"]],
			["commonnetworking", ["common-networking"]],
			["corgilib", ["corgilib"]],
			["kuma_api", ["kuma-api"]],
			["cristellib", ["cristel-lib"]],
			["lithostitched", ["lithostitched"]],
			["athena", ["athena"]],
			["fusion", ["fusion-connected-textures"]],
			["biolith", ["biolith"]],
			["accessories", ["accessories"]],
			["tcdcommons", ["tcdcommons"]],
			["wthit", ["wthit"]],
			["waila", ["wthit"]],
			["jade", ["jade"]],
			["roughlyenoughitems", ["rei"]],
			["rei", ["rei"]],
			["jei", ["jei"]],
			["emi", ["emi"]],
			["sodium", ["sodium"]],
			["iris", ["iris"]],
			["indium", ["indium"]],
			["lithium", ["lithium"]],
			["ferritecore", ["ferrite-core"]],
			["entity_texture_features", ["entitytexturefeatures"]],
			["entity_model_features", ["entity-model-features"]],
			["jamlib", ["jamlib"]],
			["player-animator", ["playeranimator"]],
			["porting_lib", ["porting-lib"]],
			["azurelib", ["azurelib"]],
			["smartbrainlib", ["smartbrainlib"]],
			["octolib", ["octo-lib"]],
			["spell_engine", ["spell-engine"]],
			["spell_power", ["spell-power"]],
			["tiny_config", ["tiny-config"]],
			// Mod ids whose 26.3 Modrinth project has a different slug, read from the published jars.
			["accurateblockplacement", ["accurate-block-placement-reborn"]],
			["aci", ["advanced-core-info"]],
			["ali", ["advanced-loot-info"]],
			["animatica", ["animaticarefabricated"]],
			["bcc", ["better-compatibility-checker"]],
			["beautify", ["beautify-refabricated"]],
			["beekeeperhut", ["friends-and-foes-beekeeper-hut-fabric"]],
			["betterf1", ["better-f1-reborn"]],
			["bettergrass", ["bettergrassify"]],
			["bhmenu", ["bisect-mod"]],
			["blur", ["blur-plus"]],
			["boatiview", ["boat-item-view"]],
			["c2me", ["c2me-fabric"]],
			["computercraft", ["cc-tweaked"]],
			["cpm", ["custom-player-models"]],
			["ctov", ["ct-overhaul-village"]],
			["customskinloader-bootstrap", ["customskinloader"]],
			["cwb", ["cubes-without-borders"]],
			["detailabreconst", ["detail-armor-bar-reconstructed"]],
			["dsurround", ["dynamicsurroundingsfabric"]],
			["enchdesc", ["enchantment-descriptions"]],
			["entity_sound_features", ["esf"]],
			["essential-container", ["essential"]],
			["euphoria_patcher", ["euphoria-patches"]],
			["farmersdelight", ["farmers-delight-refabricated"]],
			["female_gender_mod", ["female-gender"]],
			["firstperson", ["first-person-model"]],
			["graveyard", ["the-graveyard-fabric"]],
			["highlighter", ["item-highlighter"]],
			["ias", ["in-game-account-switcher"]],
			["imblocker", ["imblocker-original"]],
			["inventoryhud", ["inventoryhudplus"]],
			["inventorysorter", ["inventory-sorting"]],
			["jecharacters", ["justenoughcharacters"]],
			["jeresources", ["just-enough-resources-jer"]],
			["justenoughprofessions", ["just-enough-professions-jep"]],
			["lambdynlights", ["lambdynamiclights"]],
			["letmedespawn", ["lmd"]],
			["lostcities", ["the-lost-cities"]],
			["macos_input_fixes_helper", ["macos-input-fixes"]],
			["marlowcrystal", ["marlow-crystal-optimizer"]],
			["mca", ["minecraft-comes-alive-reborn"]],
			["mcwbridges", ["macaws-bridges"]],
			["mcwdoors", ["macaws-doors"]],
			["mcwfences", ["macaws-fences-and-walls"]],
			["mcwfurnitures", ["macaws-furniture"]],
			["mcwholidays", ["macaws-holidays"]],
			["mcwlights", ["macaws-lights-and-lamps"]],
			["mcwpaintings", ["macaws-paintings"]],
			["mcwpaths", ["macaws-paths-and-pavings"]],
			["mcwroofs", ["macaws-roofs"]],
			["mcwstairs", ["macaws-stairs"]],
			["mcwtrpdoors", ["macaws-trapdoors"]],
			["mcwwindows", ["macaws-windows"]],
			["mes", ["mes-moogs-end-structures"]],
			["mns", ["mns-moogs-nether-structures"]],
			["modernfix", ["modernfix-mvus"]],
			["moogs_structures", ["moogs-structure-lib"]],
			["mr_ati_structuresvanillaedition", ["ati-structures-vanilla-edition"]],
			["mr_dungeons_andtaverns", ["dungeons-and-taverns"]],
			["mr_dungeons_andtavernsancientcityoverhaul", ["dungeons-and-taverns-ancient-city-overhaul"]],
			["mr_tidal_towns", ["tidal-towns"]],
			["mr_trek", ["trek"]],
			["mr_true_ending", ["true-ending"]],
			["mr_vanilla_refresh", ["vanilla-refresh"]],
			["mss", ["mss-moogs-soaring-structures"]],
			["mvs", ["moogs-voyager-structures"]],
			["nerb", ["notenoughrecipebook"]],
			["nethermap", ["better-nether-map"]],
			["noreportbutton", ["nrb"]],
			["paladins", ["paladins-and-priests"]],
			["particular", ["particular-reforged"]],
			["puffish_attributes", ["attributes"]],
			["puffish_skills", ["skills"]],
			["punchy", ["punchy-fpa"]],
			["quilted_fabric_api", ["qsl"]],
			["remove_sdl_intro", ["remove-terralith-intro-message"]],
			["repurposed_structures", ["repurposed-structures-fabric"]],
			["roughlyenoughprofessions", ["roughly-enough-professions-rep"]],
			["sdrp", ["srdp"]],
			["seasonhud", ["seasonhud-fabric"]],
			["shatterlib", ["shatterbyte-lib"]],
			["shieldfixes", ["complete-shield-fixes"]],
			["shieldstatus", ["shield-statuses"]],
			["shouldersurfing", ["shoulder-surfing-reloaded"]],
			["simplerpc", ["simple-discord-rpc"]],
			["sit", ["bl4cks-sit"]],
			["skinlayers3d", ["3dskinlayers"]],
			["skyblocker", ["skyblocker-liap"]],
			["sounds", ["sound"]],
			["sspb", ["sodium-shadowy-path-blocks"]],
			["t_and_t", ["towns-and-towers"]],
			["totemtweaks", ["cpvp"]],
			["villagernames", ["villager-names-serilum"]],
			["villagertradingplus", ["villagerstradingplus"]],
			["vmp", ["vmp-fabric"]],
			["voicechat", ["simple-voice-chat"]],
			["wands", ["building-wands"]],
			["watching", ["from-the-fog"]],
			["waterdripsound", ["dripsounds"]],
			["weaponmaster_ydm", ["weaponmaster"]],
			["wover", ["worldweaver"]],
			["xaerominimap", ["xaeros-minimap"]],
			["xaeroworldmap", ["xaeros-world-map"]],
			["yuushya", ["yuushya-townscape"]]
		];
		var map = Object.create(null);
		for (var i = 0; i < entries.length; i++) {
			var k = cleanModId(entries[i][0]);
			var slugs = entries[i][1];
			map[k] = slugs;
			map[flatModToken(k)] = slugs;
		}
		return map;
	})();

	// Mod ids join words that Modrinth slugs separate (nanitelibrary -> nanite-library). Only a known
	// suffix or prefix word is split off, so the guess stays one lookup.
	var MOD_ID_SUFFIX_WORDS = ["library", "lib", "api", "core", "config", "utils", "util", "utilities", "tweaks",
		"compat", "addons", "addon", "mods", "mod", "plus", "extras", "expansion", "common", "client", "delight",
		"structures", "overhaul", "reborn", "additions", "framework", "engine", "fixes", "fix", "patches", "menu",
		"hud", "tooltips", "recipes", "biomes", "dungeons", "villagers", "armor", "weapons", "tools", "blocks",
		"items", "worlds", "lights", "chat", "zoom", "stats", "particles", "sounds", "animations"];
	var MOD_ID_PREFIX_WORDS = ["better", "more", "simple", "just", "easy", "immersive", "extra", "enhanced",
		"advanced", "super", "smart", "custom", "ultimate", "dynamic", "auto", "fabric", "cubes", "dungeons"];
	function splitModIdWords(modId) {
		var s = String(modId || "").toLowerCase();
		if (!s || /[^a-z0-9]/.test(s)) { return null; }
		for (var i = 0; i < MOD_ID_SUFFIX_WORDS.length; i++) {
			var w = MOD_ID_SUFFIX_WORDS[i];
			if (s.length > w.length + 2 && s.slice(-w.length) === w) { return s.slice(0, -w.length) + " " + w; }
		}
		for (var j = 0; j < MOD_ID_PREFIX_WORDS.length; j++) {
			var p = MOD_ID_PREFIX_WORDS[j];
			if (s.length > p.length + 2 && s.indexOf(p) === 0) { return p + " " + s.slice(p.length); }
		}
		return null;
	}

	function isCuratedModSlug(modId, slug) {
		var id = cleanModId(modId);
		if (!id || !slug) { return false; }
		if (isFabricApiSubmodule(id)) { return slug === "fabric-api"; }
		var curated = MOD_ID_TO_MODRINTH_SLUGS[id] || MOD_ID_TO_MODRINTH_SLUGS[flatModToken(id)];
		return !!(curated && curated.indexOf(slug) >= 0);
	}

	// The parent's fabric.mod.json range for a dependency known only by its Modrinth project.
	function lookupRawDependRange(rawDepends, meta) {
		if (!rawDepends || !meta) { return undefined; }
		var keys = Object.keys(rawDepends);
		var slugFlat = flatModToken(meta.slug);
		for (var i = 0; i < keys.length; i++) {
			if (flatModToken(keys[i]) === slugFlat || isCuratedModSlug(keys[i], meta.slug)) { return rawDepends[keys[i]]; }
		}
		return undefined;
	}

	function getCandidateModrinthSlugs(modId) {
		var id = cleanModId(modId);
		if (!id) { return []; }
		var out = [];
		function pushUnique(s) {
			var c = cleanModId(s);
			if (c && out.indexOf(c) < 0) { out.push(c); }
		}
		if (isFabricApiSubmodule(id)) {
			pushUnique("fabric-api");
			return out;
		}
		if (id.indexOf("cardinal-components") === 0) {
			pushUnique("cardinal-components-api");
			return out;
		}
		if (id.indexOf("cloth-config") === 0) {
			pushUnique("cloth-config");
			return out;
		}
		if (id.indexOf("polymer-") === 0) {
			pushUnique("polymer");
			return out;
		}
		if (id.indexOf("silk-") === 0) {
			pushUnique("silk");
			return out;
		}
		var curated = MOD_ID_TO_MODRINTH_SLUGS[id] || MOD_ID_TO_MODRINTH_SLUGS[flatModToken(id)];
		if (curated) {
			for (var i = 0; i < curated.length; i++) { pushUnique(curated[i]); }
		}
		pushUnique(id);
		pushUnique(id.replace(/_/g, "-"));
		pushUnique(id.replace(/-/g, "_"));
		var split = splitModIdWords(id);
		if (split) { pushUnique(split.replace(" ", "-")); }
		return out;
	}

	function mapModIdToModrinthSlug(modId) {
		var cands = getCandidateModrinthSlugs(modId);
		return cands.length ? cands[0] : "";
	}

	function stripModFilenameExt(filename) {
		var s = String(filename || "").trim().toLowerCase();
		if (s.endsWith(".mcmod.zip")) { return s.slice(0, -10); }
		var dot = s.lastIndexOf(".");
		if (dot > 0) {
			var ext = s.slice(dot);
			if (ext === ".jar" || ext === ".zip" || ext === ".js" || ext === ".mjs") {
				return s.slice(0, dot);
			}
		}
		return s;
	}

	function extractFilenameModStem(filename) {
		var stem = stripModFilenameExt(filename);
		if (!stem) { return ""; }
		// Cut at version or loader suffix (after leading mod name), preserving _v3 / -v1 in mod IDs
		var cutRe = /[-_+](?:(?:mc)?\d+\.\d+|v\d+\.\d+|fabric(?=[-_+\d]|$)|quilt(?=[-_+\d]|$)|neoforge(?=[-_+\d]|$)|forge(?=[-_+\d]|$)|universal(?=[-_+\d]|$))/i;
		var m = cutRe.exec(stem);
		if (m && m.index > 0) {
			stem = stem.slice(0, m.index);
		}
		return stem.replace(/[-_+]+$/, "");
	}

	function createModIdRegistry() {
		var tokens = Object.create(null);
		var hasFabricApi = false;

		function addRaw(val) {
			var id = cleanModId(val);
			if (!id) { return; }
			var flat = flatModToken(id);
			if (!flat) { return; }
			tokens[id] = true;
			tokens[flat] = true;
			if (id === "fabric-api" || id === "fabric" || flat === "fabricapi") {
				hasFabricApi = true;
			}
			var grp = ALIAS_BY_FLAT[flat];
			if (grp) {
				for (var i = 0; i < grp.length; i++) {
					tokens[grp[i]] = true;
				}
			}
			// If looks like a filename, also register its leading mod stem (e.g. "fabric-api-0.167.0+26.3.jar" -> "fabric-api")
			if (/\.(?:jar|zip|js|mjs)$/i.test(id)) {
				var stem = extractFilenameModStem(id);
				if (stem && stem !== id) {
					addRaw(stem);
				}
			}
		}

		function addList(arr) {
			if (!Array.isArray(arr)) { return; }
			for (var i = 0; i < arr.length; i++) { addRaw(arr[i]); }
		}

		function addMeta(meta) {
			if (!meta || typeof meta !== "object") { return; }
			if (meta.projectId) { addRaw(meta.projectId); }
			if (meta.id) { addRaw(meta.id); }
			if (meta.modId) { addRaw(meta.modId); }
			if (meta.slug) { addRaw(meta.slug); }
			if (meta.file) { addRaw(meta.file); }
			if (meta.filename) { addRaw(meta.filename); }
			addList(meta.provides);
			addList(meta.embeddedIds);
			addList(meta.allProvidedIds);
		}

		function has(idOrSlug) {
			var id = cleanModId(idOrSlug);
			if (!id) { return false; }
			if (tokens[id]) { return true; }
			var flat = flatModToken(id);
			if (flat && tokens[flat]) { return true; }
			if (hasFabricApi && isFabricApiSubmodule(id)) { return true; }
			var grp = ALIAS_BY_FLAT[flat];
			if (grp) {
				for (var i = 0; i < grp.length; i++) {
					if (tokens[grp[i]]) { return true; }
				}
			}
			if (/\.(?:jar|zip|js|mjs)$/i.test(id)) {
				var stem = extractFilenameModStem(id);
				if (stem && stem !== id && has(stem)) { return true; }
			}
			return false;
		}

		return {
			add: addRaw,
			addList: addList,
			addMeta: addMeta,
			has: has,
			hasFabricApi: function () { return hasFabricApi; }
		};
	}

	function parseModDescriptorJson(doc, isQuilt) {
		var out = {
			modId: "",
			name: "",
			version: "",
			loader: isQuilt ? "quilt" : "fabric",
			environment: "*",
			rawDepends: Object.create(null),
			depends: [],
			recommends: [],
			suggests: [],
			breaks: [],
			provides: [],
			jarPaths: []
		};
		if (!doc || typeof doc !== "object") { return out; }

		function pushUniq(arr, val) {
			var s = cleanModId(val);
			if (s && arr.indexOf(s) < 0) { arr.push(s); }
		}

		if (isQuilt) {
			var ql = doc.quilt_loader && typeof doc.quilt_loader === "object" ? doc.quilt_loader : {};
			out.modId = cleanModId(ql.id || "");
			var qm = ql.metadata && typeof ql.metadata === "object" ? ql.metadata : {};
			out.name = String(qm.name || out.modId || "");
			out.version = String(ql.version || "");
			var qMc = doc.minecraft && typeof doc.minecraft === "object" ? doc.minecraft : null;
			var qEnv = qMc && typeof qMc.environment === "string" ? qMc.environment.trim().toLowerCase() : "";
			if (qEnv === "client" || qEnv === "server" || qEnv === "*") { out.environment = qEnv; }
			else if (qEnv === "dedicated_server") { out.environment = "server"; }
			if (Array.isArray(ql.provides)) {
				for (var qp = 0; qp < ql.provides.length; qp++) {
					var pv = ql.provides[qp];
					if (typeof pv === "string") { pushUniq(out.provides, pv); }
					else if (pv && typeof pv === "object" && pv.id) { pushUniq(out.provides, pv.id); }
				}
			}
			if (Array.isArray(ql.depends)) {
				for (var qd = 0; qd < ql.depends.length; qd++) {
					var dv = ql.depends[qd];
					if (typeof dv === "string") {
						var ds = cleanModId(dv);
						if (ds) {
							out.rawDepends[ds] = "*";
							if (!isBuiltinDependency(ds)) { pushUniq(out.depends, ds); }
						}
					} else if (dv && typeof dv === "object" && dv.id) {
						var did = cleanModId(dv.id);
						if (!did) { continue; }
						if (dv.optional) {
							pushUniq(out.suggests, did);
						} else {
							out.rawDepends[did] = dv.versions || "*";
							if (!isBuiltinDependency(did)) { pushUniq(out.depends, did); }
						}
					}
				}
			}
			if (Array.isArray(ql.jars)) {
				for (var qj = 0; qj < ql.jars.length; qj++) {
					var jp = typeof ql.jars[qj] === "string" ? ql.jars[qj] : (ql.jars[qj] && ql.jars[qj].file);
					var normJp = normalizeZipPath(jp);
					if (normJp && out.jarPaths.indexOf(normJp) < 0) { out.jarPaths.push(normJp); }
				}
			}
			return out;
		}

		// Standard fabric.mod.json
		out.modId = cleanModId(doc.id || "");
		out.name = String(doc.name || out.modId || "");
		out.version = String(doc.version || "");
		var fEnv = typeof doc.environment === "string" ? doc.environment.trim().toLowerCase() : "";
		if (fEnv === "client" || fEnv === "server" || fEnv === "*") { out.environment = fEnv; }
		else if (fEnv === "dedicated_server") { out.environment = "server"; }

		if (Array.isArray(doc.provides)) {
			for (var pi = 0; pi < doc.provides.length; pi++) {
				if (typeof doc.provides[pi] === "string") { pushUniq(out.provides, doc.provides[pi]); }
			}
		}
		if (doc.depends && typeof doc.depends === "object" && !Array.isArray(doc.depends)) {
			var depKeys = Object.keys(doc.depends);
			for (var di = 0; di < depKeys.length; di++) {
				var dk = cleanModId(depKeys[di]);
				if (!dk) { continue; }
				out.rawDepends[dk] = doc.depends[depKeys[di]];
				if (!isBuiltinDependency(dk)) { pushUniq(out.depends, dk); }
			}
		}
		if (doc.recommends && typeof doc.recommends === "object" && !Array.isArray(doc.recommends)) {
			Object.keys(doc.recommends).forEach(function (k) { pushUniq(out.recommends, k); });
		}
		if (doc.suggests && typeof doc.suggests === "object" && !Array.isArray(doc.suggests)) {
			Object.keys(doc.suggests).forEach(function (k) { pushUniq(out.suggests, k); });
		}
		if (doc.breaks && typeof doc.breaks === "object" && !Array.isArray(doc.breaks)) {
			Object.keys(doc.breaks).forEach(function (k) { pushUniq(out.breaks, k); });
		}
		if (doc.conflicts && typeof doc.conflicts === "object" && !Array.isArray(doc.conflicts)) {
			Object.keys(doc.conflicts).forEach(function (k) { pushUniq(out.breaks, k); });
		}
		if (Array.isArray(doc.jars)) {
			for (var ji = 0; ji < doc.jars.length; ji++) {
				var jItem = doc.jars[ji];
				var jPath = typeof jItem === "string" ? jItem : (jItem && jItem.file ? jItem.file : "");
				var normJ = normalizeZipPath(jPath);
				if (normJ && out.jarPaths.indexOf(normJ) < 0) { out.jarPaths.push(normJ); }
			}
		}
		return out;
	}

	function inspectJarMetadata(rawBytes, filename) {
		var fname = String(filename || "");
		var empty = {
			ok: false,
			error: "",
			filename: fname,
			modId: "",
			name: "",
			version: "",
			loader: "unknown",
			depends: [],
			externalDepends: [],
			rawDepends: Object.create(null),
			recommends: [],
			suggests: [],
			breaks: [],
			provides: [],
			embeddedIds: [],
			embeddedMods: [],
			jarPaths: [],
			allProvidedIds: [],
			nativeIssue: ""
		};
		var u8 = toUint8Array(rawBytes);
		if (!u8 || u8.length < 22) {
			empty.error = "Empty or non-ZIP JAR buffer";
			return empty;
		}
		var zip;
		try {
			zip = indexZipEntries(u8);
		} catch (e) {
			empty.error = "ZIP index error: " + String(e && e.message ? e.message : e);
			return empty;
		}
		if (!zip) {
			empty.error = "Not a valid ZIP/JAR archive";
			return empty;
		}

		var fmjEntry = zip.entries["fabric.mod.json"] || null;
		var qmjEntry = !fmjEntry ? (zip.entries["quilt.mod.json"] || null) : null;
		var desc = null;
		if (fmjEntry || qmjEntry) {
			try {
				var descBytes = readZipEntryBytes(u8, fmjEntry || qmjEntry, 2 * 1024 * 1024);
				if (descBytes && descBytes.length) {
					var parsed = parseLenientJson(utf8ToStr(descBytes));
					desc = parseModDescriptorJson(parsed, !fmjEntry);
				}
			} catch (eDesc) {
				empty.error = "Descriptor parse error: " + String(eDesc && eDesc.message ? eDesc.message : eDesc);
			}
		}

		var modId = desc ? desc.modId : "";
		var name = desc ? desc.name : "";
		var version = desc ? desc.version : "";
		var loader = desc ? desc.loader : "unknown";
		var environment = desc ? desc.environment : "*";
		var rawDepends = desc ? desc.rawDepends : Object.create(null);
		var topDepends = desc ? desc.depends.slice() : [];
		var recommends = desc ? desc.recommends.slice() : [];
		var suggests = desc ? desc.suggests.slice() : [];
		var breaks = desc ? desc.breaks.slice() : [];
		var provides = desc ? desc.provides.slice() : [];
		var jarPaths = desc ? desc.jarPaths.slice() : [];

		var nativeIssue = detectUnsupportedNativePayload(zip.names, modId);
		// Collect nested JiJ jars from declared jars[] AND META-INF/jars/*.jar recursively (depth <= 3, max 96)
		var embeddedIds = [];
		var embeddedMods = [];
		var nestedRequiredDeps = [];
		var nestedCount = 0;
		var MAX_NESTED_JARS = 96;
		var MAX_JIJ_DEPTH = 3;
		var MAX_JIJ_BYTES = 16 * 1024 * 1024;

		function pushUniqId(arr, val) {
			var c = cleanModId(val);
			if (c && arr.indexOf(c) < 0) { arr.push(c); }
		}

		function collectNestedFromZip(parentU8, parentZip, declaredPaths, depth) {
			if (depth > MAX_JIJ_DEPTH || nestedCount >= MAX_NESTED_JARS) { return; }
			var candidatePaths = [];
			var seenLocal = Object.create(null);
			function addCand(p) {
				var norm = normalizeZipPath(p);
				if (!norm || seenLocal[norm]) { return; }
				seenLocal[norm] = true;
				candidatePaths.push(norm);
			}
			if (Array.isArray(declaredPaths)) {
				for (var di = 0; di < declaredPaths.length; di++) { addCand(declaredPaths[di]); }
			}
			for (var ni = 0; ni < parentZip.names.length; ni++) {
				var nm = parentZip.names[ni];
				var low = nm.toLowerCase();
				if (low.indexOf("meta-inf/jars/") === 0 && low.endsWith(".jar")) {
					addCand(nm);
					if (depth === 1 && jarPaths.indexOf(nm) < 0) { jarPaths.push(nm); }
				}
			}
			for (var ci = 0; ci < candidatePaths.length && nestedCount < MAX_NESTED_JARS; ci++) {
				var cPath = candidatePaths[ci];
				var entry = parentZip.entries[cPath];
				if (!entry) { continue; }
				nestedCount++;
				if (entry.uncompSize > MAX_JIJ_BYTES) { continue; }
				var innerBytes = null;
				try {
					innerBytes = readZipEntryBytes(parentU8, entry, MAX_JIJ_BYTES);
				} catch (eRead) {
					continue;
				}
				if (!innerBytes || innerBytes.length < 22) { continue; }
				var innerZip = null;
				try {
					innerZip = indexZipEntries(innerBytes);
				} catch (eZip) {
					continue;
				}
				if (!innerZip) { continue; }
				if (!nativeIssue) {
					nativeIssue = detectUnsupportedNativePayload(innerZip.names, modId);
				}
				var iFmj = innerZip.entries["fabric.mod.json"] || null;
				var iQmj = !iFmj ? (innerZip.entries["quilt.mod.json"] || null) : null;
				var iDesc = null;
				if (iFmj || iQmj) {
					try {
						var iDescBytes = readZipEntryBytes(innerBytes, iFmj || iQmj, 2 * 1024 * 1024);
						if (iDescBytes && iDescBytes.length) {
							iDesc = parseModDescriptorJson(parseLenientJson(utf8ToStr(iDescBytes)), !iFmj);
						}
					} catch (eInnerDesc) {}
				}
				if (iDesc && iDesc.modId) {
					pushUniqId(embeddedIds, iDesc.modId);
					for (var ip = 0; ip < iDesc.provides.length; ip++) {
						pushUniqId(embeddedIds, iDesc.provides[ip]);
					}
					embeddedMods.push({
						id: iDesc.modId,
						name: iDesc.name || iDesc.modId,
						version: iDesc.version || "",
						path: cPath,
						depth: depth,
						provides: iDesc.provides.slice(),
						depends: iDesc.depends.slice()
					});
					for (var idp = 0; idp < iDesc.depends.length; idp++) {
						pushUniqId(nestedRequiredDeps, iDesc.depends[idp]);
					}
				}
				if (depth < MAX_JIJ_DEPTH) {
					collectNestedFromZip(innerBytes, innerZip, iDesc ? iDesc.jarPaths : null, depth + 1);
				}
			}
		}

		collectNestedFromZip(u8, zip, jarPaths, 1);

		// Build root-provided ID set (modId + provides) separately from full selfReg (+ embeddedIds)
		// so a root mod that depends on AND bundles an impossible mod (e.g., Sodium) is still rejected
		// rather than treating the excluded embedded JAR as satisfying the dependency.
		var rootSelfReg = createModIdRegistry();
		var selfReg = createModIdRegistry();
		var rootProvidedIds = [];
		var allProvidedIds = [];
		if (modId) {
			pushUniqId(rootProvidedIds, modId);
			pushUniqId(allProvidedIds, modId);
			rootSelfReg.add(modId);
			selfReg.add(modId);
		}
		for (var pr = 0; pr < provides.length; pr++) {
			pushUniqId(rootProvidedIds, provides[pr]);
			pushUniqId(allProvidedIds, provides[pr]);
			rootSelfReg.add(provides[pr]);
			selfReg.add(provides[pr]);
		}
		for (var em = 0; em < embeddedIds.length; em++) {
			pushUniqId(allProvidedIds, embeddedIds[em]);
			selfReg.add(embeddedIds[em]);
		}
		if (modId === "fabric-api") {
			pushUniqId(rootProvidedIds, "fabric");
			pushUniqId(allProvidedIds, "fabric");
			rootSelfReg.add("fabric");
			selfReg.add("fabric");
		}

		// externalDepends: required non-builtin deps (top-level + nested JiJ) NOT satisfied by self/provides/JiJ
		// rootExternalDepends: only top-level mod's own required non-builtin deps (excludes nested JiJ compat helpers,
		// but preserves top-level impossible deps even if bundled inside META-INF/jars/).
		var externalDepends = [];
		var rootExternalDepends = [];
		for (var td = 0; td < topDepends.length; td++) {
			var depA = topDepends[td];
			if (isBuiltinDependency(depA) || rootSelfReg.has(depA)) { continue; }
			var embeddedImpossible = selfReg.has(depA) && !!getImpossibleModReason(cleanModId(depA), "");
			if (!selfReg.has(depA) || embeddedImpossible) {
				pushUniqId(externalDepends, depA);
				pushUniqId(rootExternalDepends, depA);
			}
		}
		for (var nd = 0; nd < nestedRequiredDeps.length; nd++) {
			var depB = nestedRequiredDeps[nd];
			if (!isBuiltinDependency(depB) && !selfReg.has(depB)) {
				pushUniqId(externalDepends, depB);
			}
		}

		return {
			ok: !!(desc || embeddedIds.length > 0),
			error: empty.error,
			filename: fname,
			modId: modId,
			name: name,
			version: version,
			loader: loader,
			environment: environment,
			depends: topDepends,
			externalDepends: externalDepends,
			rootExternalDepends: rootExternalDepends,
			rawDepends: rawDepends,
			recommends: recommends,
			suggests: suggests,
			breaks: breaks,
			provides: provides,
			embeddedIds: embeddedIds,
			embeddedMods: embeddedMods,
			jarPaths: jarPaths,
			rootProvidedIds: rootProvidedIds,
			allProvidedIds: allProvidedIds,
			nativeIssue: nativeIssue || ""
		};
	}

	function inspectJarMetadataJson(rawBytes, filename) {
		return JSON.stringify(inspectJarMetadata(rawBytes, filename));
	}

	// =========================================================================
	// Deterministic Cycle-Safe Topological Mod Sort (Kahn + Library Priority)
	// =========================================================================

	var TIER1_LIBRARY_IDS = (function () {
		var list = [
			"glitchcore", "terrablender", "balm", "lithostitched", "shogi", "sodium",
			"entity_texture_features", "cloth-config", "cloth-config2", "architectury",
			"architectury-api", "yet_another_config_lib_v3", "yacl", "malilib", "collective",
			"owo", "owo-lib", "midnightlib", "fzzy_config", "fzzy_core", "cardinal-components",
			"cardinal-components-api", "trinkets", "cicada", "cicada-lib", "searchables",
			"placeholder-api", "libipn", "bookshelf", "badpackets", "creativecore", "prickle",
			"supermartijn642configlib", "supermartijn642corelib", "mezz_config", "puzzleslib",
			"forgeconfigapiport", "geckolib", "yungsapi", "moonlight", "resourcefullib",
			"resourcefulconfig", "iceberg", "prism", "ukulib", "polymer", "sgui", "silk",
			"xaerolib", "commonnetworking", "corgilib", "kuma_api", "cristellib", "athena",
			"biolith", "accessories", "tcdcommons", "fabric-permissions-api-v0"
		];
		var map = Object.create(null);
		for (var i = 0; i < list.length; i++) {
			map[list[i]] = true;
			map[flatModToken(list[i])] = true;
		}
		return map;
	})();

	function extractDepList(depField) {
		var out = [];
		if (Array.isArray(depField)) {
			for (var i = 0; i < depField.length; i++) {
				var s = cleanModId(depField[i]);
				if (s && out.indexOf(s) < 0) { out.push(s); }
			}
		} else if (depField && typeof depField === "object") {
			var keys = Object.keys(depField);
			for (var j = 0; j < keys.length; j++) {
				var k = cleanModId(keys[j]);
				if (k && out.indexOf(k) < 0) { out.push(k); }
			}
		}
		return out;
	}

	function sortModsTopologically(modsArray) {
		var input = Array.isArray(modsArray) ? modsArray : [];
		var n = input.length;
		if (n === 0) {
			return { ordered: [], keys: [], cycles: [], missing: Object.create(null) };
		}

		// Build per-node registries and global provider map
		var nodes = new Array(n);
		var providerMap = Object.create(null); // flat token -> [nodeIdx, ...]
		var fabricApiProviders = [];

		function registerProvider(tok, idx) {
			var f = flatModToken(tok);
			if (!f) { return; }
			if (!providerMap[f]) { providerMap[f] = []; }
			if (providerMap[f].indexOf(idx) < 0) { providerMap[f].push(idx); }
			var grp = ALIAS_BY_FLAT[f];
			if (grp) {
				for (var g = 0; g < grp.length; g++) {
					var af = grp[g];
					if (!providerMap[af]) { providerMap[af] = []; }
					if (providerMap[af].indexOf(idx) < 0) { providerMap[af].push(idx); }
				}
			}
		}

		for (var i = 0; i < n; i++) {
			var raw = input[i] || {};
			var mId = cleanModId(raw.modId || raw.id || "");
			var slug = cleanModId(raw.slug || "");
			var projId = cleanModId(raw.projectId || "");
			var key = String(raw.key || raw.file || raw.filename || mId || slug || projId || ("mod_" + i));
			var selfReg = createModIdRegistry();
			if (mId) { selfReg.add(mId); registerProvider(mId, i); }
			if (slug) { selfReg.add(slug); registerProvider(slug, i); }
			if (projId) { selfReg.add(projId); registerProvider(projId, i); }
			var prov = Array.isArray(raw.provides) ? raw.provides : [];
			for (var pi = 0; pi < prov.length; pi++) {
				selfReg.add(prov[pi]);
				registerProvider(prov[pi], i);
			}
			var emb = Array.isArray(raw.embeddedIds) ? raw.embeddedIds : [];
			for (var ei = 0; ei < emb.length; ei++) {
				selfReg.add(emb[ei]);
				registerProvider(emb[ei], i);
			}
			var allProv = Array.isArray(raw.allProvidedIds) ? raw.allProvidedIds : [];
			for (var ai = 0; ai < allProv.length; ai++) {
				selfReg.add(allProv[ai]);
				registerProvider(allProv[ai], i);
			}
			if (selfReg.hasFabricApi()) {
				fabricApiProviders.push(i);
			}
			var rawDeps = Array.isArray(raw.externalDepends)
				? extractDepList(raw.externalDepends)
				: extractDepList(raw.depends);
			var extraDeps = extractDepList(raw.extraDepends);
			for (var ex = 0; ex < extraDeps.length; ex++) {
				if (rawDeps.indexOf(extraDeps[ex]) < 0) { rawDeps.push(extraDeps[ex]); }
			}
			var baseTier = 2;
			if (mId === "fabric-api" || mId === "fabric" || mId.indexOf("fabric-language-") === 0
					|| slug === "fabric-api" || slug.indexOf("fabric-language-") === 0) {
				baseTier = 0;
			} else if (raw.isLibrary || TIER1_LIBRARY_IDS[mId] || TIER1_LIBRARY_IDS[flatModToken(mId)]
					|| TIER1_LIBRARY_IDS[slug] || TIER1_LIBRARY_IDS[flatModToken(slug)]) {
				baseTier = 1;
			}
			nodes[i] = {
				idx: i,
				key: key,
				modId: mId,
				raw: raw,
				selfReg: selfReg,
				deps: rawDeps,
				baseTier: baseTier,
				priority: typeof raw.priority === "number" ? raw.priority : 0,
				adj: [],      // outgoing edges: idx -> dependentIdx
				preds: [],    // incoming edges: providerIdx -> idx
				inDegree: 0
			};
		}

		var missing = Object.create(null);

		function addEdge(fromIdx, toIdx) {
			if (fromIdx === toIdx) { return; }
			if (nodes[fromIdx].adj.indexOf(toIdx) >= 0) { return; }
			nodes[fromIdx].adj.push(toIdx);
			nodes[toIdx].preds.push(fromIdx);
			nodes[toIdx].inDegree++;
		}

		for (var u = 0; u < n; u++) {
			var nu = nodes[u];
			for (var d = 0; d < nu.deps.length; d++) {
				var depId = nu.deps[d];
				if (isBuiltinDependency(depId)) { continue; }
				if (nu.selfReg.has(depId)) { continue; }
				var df = flatModToken(depId);
				var matches = providerMap[df] ? providerMap[df].slice() : [];
				if (isFabricApiSubmodule(depId) && fabricApiProviders.length) {
					for (var fi = 0; fi < fabricApiProviders.length; fi++) {
						if (matches.indexOf(fabricApiProviders[fi]) < 0) {
							matches.push(fabricApiProviders[fi]);
						}
					}
				}
				// Filter out self
				var validProviders = [];
				for (var mi = 0; mi < matches.length; mi++) {
					if (matches[mi] !== u) { validProviders.push(matches[mi]); }
				}
				if (validProviders.length > 0) {
					for (var vp = 0; vp < validProviders.length; vp++) {
						addEdge(validProviders[vp], u);
					}
				} else {
					if (!missing[nu.key]) { missing[nu.key] = []; }
					if (missing[nu.key].indexOf(depId) < 0) { missing[nu.key].push(depId); }
				}
			}
		}

		// Promote any node that is depended upon by another mod to at least tier 1
		for (var t = 0; t < n; t++) {
			if (nodes[t].baseTier > 1 && nodes[t].adj.length > 0) {
				nodes[t].baseTier = 1;
			}
		}

		function compareNodes(aIdx, bIdx) {
			var a = nodes[aIdx], b = nodes[bIdx];
			if (a.baseTier !== b.baseTier) { return a.baseTier - b.baseTier; }
			if (a.priority !== b.priority) { return a.priority - b.priority; }
			if (a.adj.length !== b.adj.length) { return b.adj.length - a.adj.length; }
			return a.idx - b.idx;
		}

		var emitted = new Array(n);
		for (var ei2 = 0; ei2 < n; ei2++) { emitted[ei2] = false; }
		var ready = [];
		for (var r = 0; r < n; r++) {
			if (nodes[r].inDegree === 0) { ready.push(r); }
		}
		ready.sort(compareNodes);

		var ordered = [];
		var keys = [];
		var cycles = [];

		function findCyclePath(startIdx) {
			var path = [];
			var visited = Object.create(null);
			var cur = startIdx;
			while (cur >= 0 && !emitted[cur]) {
				if (visited[cur] !== undefined) {
					var cyc = path.slice(visited[cur]);
					cyc.push(nodes[cur].key);
					return cyc;
				}
				visited[cur] = path.length;
				path.push(nodes[cur].key);
				var nextPred = -1;
				var preds = nodes[cur].preds;
				for (var pi2 = 0; pi2 < preds.length; pi2++) {
					if (!emitted[preds[pi2]]) { nextPred = preds[pi2]; break; }
				}
				cur = nextPred;
			}
			return path.length ? path : [nodes[startIdx].key];
		}

		while (ordered.length < n) {
			var pick = -1;
			if (ready.length > 0) {
				pick = ready.shift();
			} else {
				// Cycle detected: break deterministically at lowest (baseTier, inDegree, idx)
				for (var rem = 0; rem < n; rem++) {
					if (emitted[rem]) { continue; }
					if (pick < 0) {
						pick = rem;
					} else {
						var ca = nodes[rem], cb = nodes[pick];
						if (ca.baseTier !== cb.baseTier) {
							if (ca.baseTier < cb.baseTier) { pick = rem; }
						} else if (ca.inDegree !== cb.inDegree) {
							if (ca.inDegree < cb.inDegree) { pick = rem; }
						} else if (ca.idx < cb.idx) {
							pick = rem;
						}
					}
				}
				if (pick < 0) { break; }
				cycles.push(findCyclePath(pick));
			}
			if (emitted[pick]) { continue; }
			emitted[pick] = true;
			ordered.push(nodes[pick].raw);
			keys.push(nodes[pick].key);
			var outs = nodes[pick].adj;
			var pushed = false;
			for (var oi = 0; oi < outs.length; oi++) {
				var depIdx = outs[oi];
				if (emitted[depIdx]) { continue; }
				nodes[depIdx].inDegree--;
				if (nodes[depIdx].inDegree <= 0) {
					ready.push(depIdx);
					pushed = true;
				}
			}
			if (pushed) { ready.sort(compareNodes); }
		}

		return {
			ordered: ordered,
			keys: keys,
			cycles: cycles,
			missing: missing
		};
	}

	function sortModsTopologicallyJson(modsJson) {
		var list = [];
		try {
			list = JSON.parse(String(modsJson || "[]"));
		} catch (e) {
			list = [];
		}
		return JSON.stringify(sortModsTopologically(list));
	}

	// =========================================================================
	// Verified In-Memory JAR Download Cache (zero double-downloads!)
	// =========================================================================

	var DL_CACHE_TTL_MS = isLowEndHost ? 60000 : 180000;
	var DL_CACHE_MAX_ENTRIES = isLowEndHost ? 8 : 32;
	var DL_CACHE_MAX_BYTES = (isLowEndHost ? 24 : 96) * 1024 * 1024;
	var downloadCache = Object.create(null);
	var downloadCacheOrder = [];
	var downloadCacheBytes = 0;
	var downloadCacheSweepTimer = 0;

	function scheduleDownloadCacheSweep() {
		if (downloadCacheSweepTimer) {
			clearTimeout(downloadCacheSweepTimer);
			downloadCacheSweepTimer = 0;
		}
		if (!downloadCacheOrder.length || typeof setTimeout !== "function") { return; }
		var oldestEntry = downloadCache[downloadCacheOrder[0]];
		var waitMs = oldestEntry ? Math.max(1000, (oldestEntry.at + DL_CACHE_TTL_MS + 250) - Date.now()) : DL_CACHE_TTL_MS;
		downloadCacheSweepTimer = setTimeout(function () {
			downloadCacheSweepTimer = 0;
			pruneDownloadCache();
			if (downloadCacheOrder.length) { scheduleDownloadCacheSweep(); }
		}, waitMs);
		if (downloadCacheSweepTimer && typeof downloadCacheSweepTimer.unref === "function") {
			downloadCacheSweepTimer.unref();
		}
	}

	function makeDownloadCacheKey(urlStr, sha1Hex, sha512Hex) {
		return String(urlStr || "") + "|" + String(sha1Hex || "").toLowerCase() + "|" + String(sha512Hex || "").toLowerCase();
	}

	function pruneDownloadCache() {
		var now = Date.now();
		var i = 0;
		while (i < downloadCacheOrder.length) {
			var k = downloadCacheOrder[i];
			var entry = downloadCache[k];
			if (!entry || (now - entry.at) > DL_CACHE_TTL_MS) {
				if (entry) { downloadCacheBytes -= entry.size; }
				delete downloadCache[k];
				downloadCacheOrder.splice(i, 1);
			} else {
				i++;
			}
		}
		while (downloadCacheOrder.length > DL_CACHE_MAX_ENTRIES || downloadCacheBytes > DL_CACHE_MAX_BYTES) {
			if (!downloadCacheOrder.length) { break; }
			var oldK = downloadCacheOrder.shift();
			var oldE = downloadCache[oldK];
			if (oldE) { downloadCacheBytes -= oldE.size; }
			delete downloadCache[oldK];
		}
		if (downloadCacheBytes < 0) { downloadCacheBytes = 0; }
	}

	function getCachedDownload(urlStr, sha1Hex, sha512Hex) {
		pruneDownloadCache();
		var key = makeDownloadCacheKey(urlStr, sha1Hex, sha512Hex);
		var entry = downloadCache[key];
		if (entry && entry.bytes) { return entry.bytes; }
		// Fallback match by URL when hash matches or wasn't specified on second lookup
		if (!sha1Hex && !sha512Hex) {
			var prefix = String(urlStr || "") + "|";
			for (var i = downloadCacheOrder.length - 1; i >= 0; i--) {
				var ck = downloadCacheOrder[i];
				if (ck.indexOf(prefix) === 0 && downloadCache[ck] && downloadCache[ck].bytes) {
					return downloadCache[ck].bytes;
				}
			}
		}
		return null;
	}

	function putCachedDownload(urlStr, sha1Hex, sha512Hex, u8) {
		if (!u8 || !u8.length || u8.length > DL_CACHE_MAX_BYTES) { return; }
		var key = makeDownloadCacheKey(urlStr, sha1Hex, sha512Hex);
		if (downloadCache[key]) {
			downloadCacheBytes -= downloadCache[key].size;
			var idx = downloadCacheOrder.indexOf(key);
			if (idx >= 0) { downloadCacheOrder.splice(idx, 1); }
		}
		downloadCache[key] = { bytes: u8, size: u8.length, at: Date.now() };
		downloadCacheOrder.push(key);
		downloadCacheBytes += u8.length;
		pruneDownloadCache();
		scheduleDownloadCacheSweep();
	}

	function clearDownloadCache() {
		if (downloadCacheSweepTimer) {
			clearTimeout(downloadCacheSweepTimer);
			downloadCacheSweepTimer = 0;
		}
		downloadCache = Object.create(null);
		downloadCacheOrder = [];
		downloadCacheBytes = 0;
	}

	// =========================================================================
	// MC 26.3 / Fabric / Quilt Version Selection & Transitive Dep Resolution
	// =========================================================================

	function loaderCompatibilityRank(loaders, preferredLoader) {
		if (!preferredLoader) { return 0; }
		if (!Array.isArray(loaders) || !loaders.length) { return 4; }
		var pref = String(preferredLoader).toLowerCase();
		var hasQuilt = false;
		var hasForge = false;
		var hasNeoForge = false;
		for (var i = 0; i < loaders.length; i++) {
			var l = String(loaders[i] || "").toLowerCase();
			if (l === pref) { return 0; }
			if (pref === "fabric") {
				if (l === "quilt") { hasQuilt = true; }
				else if (l === "forge") { hasForge = true; }
				else if (l === "neoforge") { hasNeoForge = true; }
			}
		}
		if (hasQuilt) { return 1; }
		if (hasForge) { return 2; }
		if (hasNeoForge) { return 3; }
		return -1; // Incompatible loader
	}

	// Fabric Loader's version semantics (SemanticVersion and VersionPredicate), so a dependency file can
	// be chosen to satisfy the parent's fabric.mod.json range. Versions that do not parse are unknown.
	function parseFabricVersion(raw) {
		var s = String(raw == null ? "" : raw).trim();
		if (!s) { return null; }
		var plus = s.indexOf("+");
		if (plus >= 0) { s = s.slice(0, plus); }
		var dash = s.indexOf("-");
		var core = dash >= 0 ? s.slice(0, dash) : s;
		var pre = dash >= 0 ? s.slice(dash + 1) : null;
		// Modrinth version numbers append the loader or game version after a dash (1.1.8-fabric-mc26.3,
		// 26.3-3.6.31): that is a label, not a pre-release.
		if (pre !== null && /(?:^|[^a-z])(?:fabric|quilt|forge|neoforge|mc|minecraft)|\d+\.\d+/i.test(pre)) { pre = null; }
		var comps = core.split(".");
		var nums = [];
		var wild = false;
		for (var i = 0; i < comps.length; i++) {
			var c = comps[i];
			if (c === "x" || c === "X" || c === "*") { nums.push(0); wild = true; break; }
			if (!/^\d+$/.test(c)) { return null; }
			nums.push(parseInt(c, 10));
		}
		if (!nums.length) { return null; }
		return { nums: nums, wildAt: wild ? nums.length - 1 : -1, pre: (pre === null || pre === "") ? null : pre.split(".") };
	}

	function compareFabricVersions(a, b) {
		var n = Math.max(a.nums.length, b.nums.length);
		for (var i = 0; i < n; i++) {
			var x = i < a.nums.length ? a.nums[i] : 0;
			var y = i < b.nums.length ? b.nums[i] : 0;
			if (x !== y) { return x < y ? -1 : 1; }
		}
		if (a.pre === null || b.pre === null) {
			if (a.pre === null && b.pre === null) { return 0; }
			return a.pre === null ? 1 : -1;
		}
		var m = Math.max(a.pre.length, b.pre.length);
		for (var j = 0; j < m; j++) {
			if (j >= a.pre.length) { return -1; }
			if (j >= b.pre.length) { return 1; }
			var p = a.pre[j], q = b.pre[j];
			var pn = /^\d+$/.test(p), qn = /^\d+$/.test(q);
			if (pn && qn) {
				var d = parseInt(p, 10) - parseInt(q, 10);
				if (d !== 0) { return d < 0 ? -1 : 1; }
			} else if (pn !== qn) {
				return pn ? -1 : 1;
			} else if (p !== q) {
				return p < q ? -1 : 1;
			}
		}
		return 0;
	}

	function fabricVersionTermMatches(op, target, ver) {
		if (target.wildAt >= 0) {
			// 1.2.x: the components before the wildcard must be equal.
			for (var w = 0; w < target.wildAt; w++) {
				if ((ver.nums[w] || 0) !== target.nums[w]) { return false; }
			}
			return op === "=" || op === ">=" || op === "~" || op === "^";
		}
		var c = compareFabricVersions(ver, target);
		if (op === ">=") { return c >= 0; }
		if (op === ">") { return c > 0; }
		if (op === "<=") { return c <= 0; }
		if (op === "<") { return c < 0; }
		if (op === "~" || op === "^") {
			if (c < 0) { return false; }
			// ~1.2.3 keeps major and minor, ^1.2.3 keeps the major version.
			var keep = (op === "^" || target.nums.length < 2) ? 1 : 2;
			for (var k = 0; k < keep; k++) {
				if ((ver.nums[k] || 0) !== (target.nums[k] || 0)) { return false; }
			}
			return true;
		}
		return c === 0;
	}

	// true, false, or null when the range or the version cannot be read.
	function fabricVersionMatches(range, versionStr) {
		if (range === undefined || range === null) { return null; }
		if (Array.isArray(range)) {
			if (!range.length) { return null; }
			var unknown = false;
			for (var i = 0; i < range.length; i++) {
				var r = fabricVersionMatches(range[i], versionStr);
				if (r === true) { return true; }
				if (r === null) { unknown = true; }
			}
			return unknown ? null : false;
		}
		var s = String(range).trim();
		if (!s || s === "*") { return true; }
		var ver = parseFabricVersion(versionStr);
		if (!ver) { return null; }
		var terms = s.split(/\s+/);
		for (var t = 0; t < terms.length; t++) {
			var m = /^(>=|<=|>|<|=|~|\^)?(.+)$/.exec(terms[t]);
			if (!m) { return null; }
			var target = parseFabricVersion(m[2]);
			if (!target) { return null; }
			if (!fabricVersionTermMatches(m[1] || "=", target, ver)) { return false; }
		}
		return true;
	}

	// A dependency file built for an older Minecraft line (no 26.x version at all) cannot load against
	// 26.3 classes: with strictMc it is never picked. range is the parent's fabric.mod.json version range;
	// files inside it come first.
	function pickMatchingDepVersion(versions, parentMcVersions, preferredLoader, pickOpts) {
		if (!versions || !versions.length) { return null; }
		var strictMc = !!(pickOpts && pickOpts.strictMc);
		var force263 = !!(pickOpts && pickOpts.force263);
		var fabricOnly = !!(pickOpts && pickOpts.fabricOnly);
		var wantRange = pickOpts ? pickOpts.range : undefined;
		var parentSet = Object.create(null);
		var parentHas263 = force263 || !!(pickOpts && pickOpts.resourcePack);
		if (Array.isArray(parentMcVersions)) {
			for (var i = 0; i < parentMcVersions.length; i++) {
				var pv = String(parentMcVersions[i] || "");
				if (pv) {
					parentSet[pv] = true;
					if (is263FamilyVersion(pv)) { parentHas263 = true; }
				}
			}
		} else {
			parentHas263 = true;
		}
		function hasOverlap(v) {
			if (!v.gameVersions || !v.gameVersions.length) { return false; }
			for (var k = 0; k < v.gameVersions.length; k++) {
				if (parentSet[v.gameVersions[k]]) { return true; }
			}
			return false;
		}
		function hasExact263(v) {
			if (!v.gameVersions) { return false; }
			for (var k = 0; k < v.gameVersions.length; k++) {
				if (isExact263Version(v.gameVersions[k])) { return true; }
			}
			return false;
		}
		function has263Family(v) {
			if (!v.gameVersions) { return false; }
			for (var k = 0; k < v.gameVersions.length; k++) {
				if (is263FamilyVersion(v.gameVersions[k])) { return true; }
			}
			return false;
		}
		function has26x(v) {
			if (!v.gameVersions) { return false; }
			for (var k = 0; k < v.gameVersions.length; k++) {
				if (is26xVersion(v.gameVersions[k])) { return true; }
			}
			return false;
		}
		function has121x(v) {
			if (!v.gameVersions) { return false; }
			for (var k = 0; k < v.gameVersions.length; k++) {
				if (is121xVersion(v.gameVersions[k])) { return true; }
			}
			return false;
		}
		function has120x(v) {
			if (!v.gameVersions) { return false; }
			for (var k = 0; k < v.gameVersions.length; k++) {
				if (is120xVersion(v.gameVersions[k])) { return true; }
			}
			return false;
		}
		function hasCompatMc(v) {
			return has26x(v) || has121x(v) || has120x(v);
		}
		// A file whose version number names another 26.x game version ("5.4.4+26.4" tagged 26.3 on
		// Modrinth) is built against that game's API; one that names 26.3, or no game version, wins.
		function namedGameRank(v) {
			var re = /(?:^|[^0-9.])(26\.\d+(?:\.\d+)*)(?![0-9])/g;
			var s = String(v.versionNumber || "");
			var m, named = false;
			while ((m = re.exec(s))) {
				if (is263FamilyVersion(m[1])) { return 0; }
				named = true;
			}
			return named ? 1 : 0;
		}
		function channelRank(v) {
			var t = String(v.versionType || "release").toLowerCase();
			if (t === "release") { return 0; }
			if (t === "beta") { return 1; }
			if (t === "alpha") { return 2; }
			return 3;
		}

		var best = null;
		var bestScore = 1e9;
		for (var vi = 0; vi < versions.length; vi++) {
			var v = versions[vi];
			if (!v || !v.fileUrl) { continue; }
			var lRank = loaderCompatibilityRank(v.loaders, preferredLoader);
			if (lRank < 0) { continue; }
			if (fabricOnly && lRank !== 0) { continue; }
			var mcRank;
			if (parentHas263) {
				if (hasExact263(v)) { mcRank = 0; }
				else if (has263Family(v)) { mcRank = 1; }
				else if (hasOverlap(v) && !(pickOpts && pickOpts.resourcePack)) { mcRank = 2; }
				else if (has26x(v)) { mcRank = 3; }
				else if (has121x(v)) { mcRank = 4; }
				else if (has120x(v)) { mcRank = 5; }
				else { mcRank = 6; }
			} else {
				if (hasOverlap(v)) { mcRank = 0; }
				else if (hasExact263(v)) { mcRank = 1; }
				else if (has263Family(v)) { mcRank = 2; }
				else if (has26x(v)) { mcRank = 3; }
				else if (has121x(v)) { mcRank = 4; }
				else if (has120x(v)) { mcRank = 5; }
				else { mcRank = 6; }
			}
			// The game always runs 26.3: Fabric API (and QSL) must stay on 26.3; regular mods allow 26.x, 1.21.x, and 1.20.x compat.
			if (force263 && !has263Family(v)) { continue; }
			if (strictMc && !hasCompatMc(v)) { continue; }
			var rangeHit = fabricVersionMatches(wantRange, v.versionNumber);
			// A file whose version cannot be read is not ranked below an older one that can.
			var rangeRank = rangeHit === false ? 1 : 0;
			// Prefer Fabric/Quilt over Forge/NeoForge, then parent's version range, then MC version match,
			// then game-version tag match, then Fabric over Quilt within same MC tier, then release > beta > alpha, then newest index.
			var lGroup = lRank <= 1 ? 0 : lRank;
			var score = (lGroup * 1000000) + (rangeRank * 200000) + (mcRank * 20000) + (namedGameRank(v) * 10000) + (lRank * 5000) + (channelRank(v) * 1000) + vi;
			if (score < bestScore) {
				bestScore = score;
				best = v;
			}
		}
		return best;
	}

	function formatInstallSummary(rootTitle, depNames) {
		var root = String(rootTitle || "Mod");
		var deps = Array.isArray(depNames) ? depNames : [];
		if (!deps.length) {
			return "Installing " + root;
		}
		var maxShow = 3;
		var shown = deps.slice(0, maxShow).join(", ");
		var extra = deps.length > maxShow ? (" +" + (deps.length - maxShow) + " more") : "";
		var noun = deps.length === 1 ? "dependency" : "dependencies";
		return "Installing " + root + " + " + deps.length + " " + noun + ": " + shown + extra;
	}

	function createResolverSession(opts) {
		var preferredLoader = String((opts && opts.loader) || "fabric");
		var defaultMcVersions = (opts && Array.isArray(opts.mcVersions) && opts.mcVersions.length)
			? opts.mcVersions
			: (TARGET_MINECRAFT_FAMILY === "26.3"
				? ["26.3", "26.3.2", "26.3.1", "26.3.0", "26.2", "26.1.2", "26.1.1", "26.1", "1.21.11", "1.21.10", "1.21.8", "1.21.7", "1.21.6", "1.21.5", "1.21.4", "1.21.3", "1.21.1", "1.21", "1.20.6", "1.20.4", "1.20.2", "1.20.1", "1.20"]
				: FAST_TARGET_GAME_VERSIONS.concat(["26.3", "26.3.2", "26.3.1", "26.3.0", "26.2", "26.1.2", "26.1.1", "26.1", "1.21.11", "1.21.10", "1.21.8", "1.21.7", "1.21.6", "1.21.5", "1.21.4", "1.21.3", "1.21.1", "1.21", "1.20.6", "1.20.4", "1.20.2", "1.20.1", "1.20"]));
		var maxDepth = Math.max(1, Math.min(16, (opts && (opts.maxDepth | 0)) || 8));
		var maxDeps = Math.max(1, Math.min(64, (opts && (opts.maxDeps | 0)) || 32));
		var inspectJars = (opts && opts.inspectJars !== undefined) ? !!opts.inspectJars : true;
		var allowImpossible = !!(opts && opts.allowImpossible === true);
		var rootProjectType = String((opts && opts.rootProjectType) || "mod");
		var rejectImpossibleDeps = (rootProjectType === "mod") && !(opts && opts.rejectImpossibleDeps === false) && !allowImpossible;
		var onProgress = (opts && typeof opts.onProgress === "function") ? opts.onProgress : null;

		var installedReg = createModIdRegistry();
		var localDependencies = [];
		var requiredInstalled = [];
		var rawInstalled = (opts && Array.isArray(opts.installed)) ? opts.installed : [];
		for (var ii = 0; ii < rawInstalled.length; ii++) {
			var entry = rawInstalled[ii];
			if (typeof entry === "string") {
				installedReg.add(entry);
			} else if (entry && typeof entry === "object") {
				if (entry.filename && (entry.projectType === "resourcepack" || entry.enabled === false || entry.running === false)) {
					var ids = createModIdRegistry();
					ids.addMeta(entry);
					localDependencies.push({ entry: entry, ids: ids });
				} else {
					installedReg.addMeta(entry);
				}
			}
		}

		var projectMetaCache = Object.create(null);
		var versionsCache = Object.create(null);
		var modIdProjectCache = Object.create(null);

		var depSatisfiedReg = createModIdRegistry();
		var visitedPids = Object.create(null);
		var visitedModIds = Object.create(null);
		var blockedJarDeps = Object.create(null);
		var nodeByPid = Object.create(null);
		var depNodeList = [];

		var skippedDeps = [];
		var bundledDeps = [];
		var optionalDeps = [];
		var incompatibleDeps = [];
		var warnings = [];
		var missingUnresolved = [];

		function pushUniqStr(arr, val) {
			var s = String(val || "").trim();
			if (s && arr.indexOf(s) < 0) { arr.push(s); }
		}

		function emitProg(msg, done, total, loaded, totalBytes) {
			if (!onProgress) { return; }
			try { onProgress(msg, done | 0, total | 0, loaded | 0, totalBytes | 0); } catch (e) {}
		}

		function cacheProjectMeta(p) {
			if (!p || !p.id) { return null; }
			var norm = {
				id: String(p.id),
				slug: String(p.slug || p.id),
				title: String(p.title || p.slug || p.id),
				projectType: String(p.projectType || p.project_type || "mod"),
				clientSide: String(p.clientSide || p.client_side || ""),
				serverSide: String(p.serverSide || p.server_side || ""),
				loaders: Array.isArray(p.loaders) ? p.loaders : []
			};
			projectMetaCache[norm.id] = norm;
			if (norm.slug) { projectMetaCache["slug:" + norm.slug.toLowerCase()] = norm; }
			return norm;
		}

		function fetchProjectMeta(idOrSlug) {
			var key = String(idOrSlug || "").trim();
			if (!key) { return Promise.resolve(null); }
			if (projectMetaCache[key]) { return Promise.resolve(projectMetaCache[key]); }
			if (projectMetaCache["slug:" + key.toLowerCase()]) { return Promise.resolve(projectMetaCache["slug:" + key.toLowerCase()]); }
			return getProject(key).then(function (m) {
				return cacheProjectMeta(m);
			}, function () {
				return null;
			});
		}

		function versionSupportsCompat(v) {
			if (!v || !Array.isArray(v.gameVersions)) { return false; }
			for (var k = 0; k < v.gameVersions.length; k++) {
				if (isCompatMcVersion(v.gameVersions[k])) { return true; }
			}
			return false;
		}

		function fetchCompatibleVersions(pid, loader, fetchOpts) {
			var noFallback = !!(fetchOpts && fetchOpts.noLoaderFallback);
			var allowForgeFallback = (rootProjectType === "mod") && !noFallback;
			var cKey = pid + "|" + (loader || "") + (noFallback ? "|strict" : "");
			if (versionsCache[cKey]) { return Promise.resolve(versionsCache[cKey]); }
			if (!loader) {
				return getVersions(pid, { maxResults: 120 }).then(function (list) {
					versionsCache[cKey] = list;
					return list;
				}, function () { return []; });
			}
			return getVersions(pid, { loader: loader, maxResults: 120 }).then(function (list) {
				if (list && list.length > 0) {
					versionsCache[cKey] = list;
					return list;
				}
				// Quilt -> Forge -> NeoForge fallback when targeting Fabric and no preferred loader build exists
				if (loader === "fabric" && !noFallback) {
					return getVersions(pid, { loader: "quilt", maxResults: 120 }).then(function (qList) {
						if (qList && qList.length > 0) {
							versionsCache[cKey] = qList;
							return qList;
						}
						if (!allowForgeFallback) {
							versionsCache[cKey] = [];
							return [];
						}
						return getVersions(pid, { loader: "forge", maxResults: 120 }).then(function (fList) {
							if (fList && fList.length > 0) {
								versionsCache[cKey] = fList;
								return fList;
							}
							return getVersions(pid, { loader: "neoforge", maxResults: 120 }).then(function (nfList) {
								versionsCache[cKey] = nfList || [];
								return versionsCache[cKey];
							}, function () { return []; });
						}, function () { return []; });
					}, function () { return []; });
				}
				versionsCache[cKey] = [];
				return [];
			}, function () { return []; });
		}

		function isInstalledCheck(pid, slug, filename, modId, type) {
			// An active provider (including a JAR in this drop) wins over a
			// disabled alternative that happens to export the same ID.
			if (type !== "resourcepack" && ((pid && installedReg.has(pid)) || (slug && installedReg.has(slug))
					|| (modId && installedReg.has(modId)) || (filename && installedReg.has(filename)))) {
				return true;
			}
			// Keep resource-pack identity separate from the mod registry's filename aliases.
			for (var n = 0; n < localDependencies.length; n++) {
				var local = localDependencies[n], file = local.entry;
				if (file.projectType === "resourcepack") {
					if (type !== "resourcepack") { continue; }
					if (file.projectId ? file.projectId !== pid : file.filename !== filename) { continue; }
				} else {
					if (type === "resourcepack") { continue; }
					if (!((pid && local.ids.has(pid)) || (slug && local.ids.has(slug))
						|| (modId && local.ids.has(modId)) || (filename && file.filename === filename))) { continue; }
				}
				if (requiredInstalled.indexOf(file) < 0) { requiredInstalled.push(file); }
				return true;
			}
			return false;
		}

		function isLoaderCompatibleProject(meta, loader) {
			if (!loader || !meta || meta.projectType !== "mod") { return true; }
			if (!Array.isArray(meta.loaders) || !meta.loaders.length) { return true; }
			return loaderCompatibilityRank(meta.loaders, loader) >= 0;
		}

		// Ordered Modrinth projects that may publish a mod id: curated ids and slug guesses first (each must
		// exist), then search hits whose slug or title is the id, the id plus lib/api, or starts with it.
		function resolveModIdCandidates(depModId, viaSearch) {
			var id = cleanModId(depModId);
			if (!id) { return Promise.resolve([]); }
			var flat = flatModToken(id);
			var cacheKey = viaSearch ? flat + "|search" : flat;
			if (Object.prototype.hasOwnProperty.call(modIdProjectCache, cacheKey)) {
				return Promise.resolve(modIdProjectCache[cacheKey]);
			}
			var out = [];
			var seen = Object.create(null);
			if (viaSearch && modIdProjectCache[flat]) {
				for (var di = 0; di < modIdProjectCache[flat].length; di++) { seen[modIdProjectCache[flat][di].id] = true; }
			}
			function addMeta(meta) {
				if (!meta || !meta.id || seen[meta.id]) { return; }
				if (meta.projectType !== "mod" || !isLoaderCompatibleProject(meta, preferredLoader)) { return; }
				seen[meta.id] = true;
				out.push(meta);
			}
			var slugCands = getCandidateModrinthSlugs(id);
			function tryDirect(idx) {
				if (idx >= slugCands.length || idx >= 8) { return Promise.resolve(); }
				return fetchProjectMeta(slugCands[idx]).then(function (meta) {
					addMeta(meta);
					return tryDirect(idx + 1);
				}, function () { return tryDirect(idx + 1); });
			}
			function searchOnce(query) {
				return search({
					query: query,
					projectType: "mod",
					mcVersion: "any",
					sort: "relevance",
					offset: 0,
					limit: 8
				}).then(function (res) {
					var hits = (res && Array.isArray(res.hits)) ? res.hits : [];
					var scored = [];
					for (var hi = 0; hi < hits.length; hi++) {
						var h = hits[hi];
						if (!h || h.projectType !== "mod") { continue; }
						var slugFlat = flatModToken(h.slug);
						var titleFlat = flatModToken(h.title);
						var score = 0;
						if (slugFlat === flat || titleFlat === flat) {
							score = 100;
						} else if (slugFlat === flat + "lib" || slugFlat === flat + "api"
								|| flat === slugFlat + "lib" || flat === slugFlat + "api"
								|| titleFlat === flat + "lib" || titleFlat === flat + "api") {
							score = 85;
						} else if (flat.length >= 5 && (slugFlat.indexOf(flat) === 0 || titleFlat.indexOf(flat) === 0)
								&& (h.downloads >= 1000 || h.supports263)) {
							score = 65;
						}
						if (score > 0 && h.supports263) { score += 5; }
						if (score >= 65) { scored.push({ h: h, score: score, idx: hi }); }
					}
					scored.sort(function (x, y) { return (y.score - x.score) || (x.idx - y.idx); });
					var chain = Promise.resolve();
					for (var si = 0; si < scored.length && si < 4; si++) {
						(function (hit) {
							chain = chain.then(function () {
								if (seen[hit.id]) { return; }
								return fetchProjectMeta(hit.id).then(addMeta, function () {});
							});
						})(scored[si].h);
					}
					return chain;
				}, function () {});
			}
			var queries = [id.replace(/[_-]+/g, " ")];
			var spaced = splitModIdWords(id);
			if (spaced && queries.indexOf(spaced) < 0) { queries.push(spaced); }
			var work;
			if (!viaSearch) {
				work = tryDirect(0);
			} else {
				work = Promise.resolve();
				for (var qi = 0; qi < queries.length; qi++) {
					(function (q) { work = work.then(function () { return searchOnce(q); }); })(queries[qi]);
				}
			}
			return work.then(function () {
				modIdProjectCache[cacheKey] = out;
				return out;
			});
		}

		function metaProvidesModId(mm, depModId) {
			if (!mm) { return false; }
			var want = String(depModId || "");
			var wantFlat = flatModToken(want);
			var ids = [mm.modId].concat(mm.provides || [], mm.embeddedIds || [], mm.allProvidedIds || []);
			for (var i = 0; i < ids.length; i++) {
				if (!ids[i]) { continue; }
				if (ids[i] === want || flatModToken(ids[i]) === wantFlat) { return true; }
			}
			return false;
		}

		// Downloads and reads a candidate file without adding it to the plan.
		function inspectVersionFile(meta, ver) {
			if (!ver || !ver.fileUrl) { return Promise.resolve(null); }
			emitProg("Checking " + (meta.title || meta.slug || ver.filename) + "...", 0, 1, 0, ver.fileSize || 0);
			return downloadFileInternal(ver.fileUrl, function (loaded, total) {
				emitProg("Checking " + (meta.title || meta.slug || ver.filename) + "...", 0, 1, loaded, total || ver.fileSize || 0);
			}, ver.sha1 || "", ver.sha512 || "", true).then(function (u8) {
				return inspectJarMetadata(u8, ver.filename);
			}, function () { return null; });
		}

		function applyInspectedMeta(node, meta) {
			node.modMeta = meta;
			if (meta && meta.ok) {
				if (node.projectId) {
					if (meta.modId) { visitedModIds[flatModToken(meta.modId)] = node.projectId; }
					for (var pi = 0; pi < meta.provides.length; pi++) {
						var pf = flatModToken(meta.provides[pi]);
						if (pf && !visitedModIds[pf]) { visitedModIds[pf] = node.projectId; }
					}
				}
				if (node.isDependency && meta.modId && isInstalledCheck("", "", "", meta.modId)) {
					node.skipAlreadyInstalled = true;
					pushUniqStr(skippedDeps, node.title || meta.name || meta.modId);
				} else if (node.isDependency) {
					depSatisfiedReg.addMeta(meta);
				}
			}
		}

		function downloadAndInspectNode(node) {
			if (!node || !node.version || !node.version.fileUrl || node.inspected) {
				return Promise.resolve(node ? node.modMeta : null);
			}
			node.inspected = true;
			emitProg("Inspecting " + node.title + "...", 0, 1, 0, node.version.fileSize || 0);
			return downloadFileInternal(node.version.fileUrl, function (loaded, total) {
				emitProg("Downloading " + node.title + "...", 0, 1, loaded, total || node.version.fileSize || 0);
			}, node.version.sha1 || "", node.version.sha512 || "", true).then(function (u8) {
				node.cachedBytes = true;
				var meta = inspectJarMetadata(u8, node.version.filename);
				applyInspectedMeta(node, meta);
				return meta;
			}, function (err) {
				if (node.isDependency) {
					pushUniqStr(warnings, "Could not inspect " + node.title + ": " + String(err && err.message ? err.message : err));
				}
				return null;
			});
		}

		function isBundledInsideNode(pid, slug, parentNode) {
			if (!parentNode) { return false; }
			if (pid && parentNode.embeddedApiPids && parentNode.embeddedApiPids[pid]) { return true; }
			if (parentNode.modMeta && parentNode.modMeta.ok && parentNode.modMeta.embeddedIds.length) {
				var eReg = createModIdRegistry();
				eReg.addList(parentNode.modMeta.embeddedIds);
				if ((slug && eReg.has(slug)) || (pid && eReg.has(pid))) { return true; }
			}
			return false;
		}

		function isModIdSatisfiedForNode(depModId, node) {
			if (isBuiltinDependency(depModId)) { return true; }
			if (isInstalledCheck("", "", "", depModId)) { return true; }
			if (depSatisfiedReg.has(depModId)) { return true; }
			if (node && node.modMeta && node.modMeta.allProvidedIds && node.modMeta.allProvidedIds.length) {
				var selfReg = createModIdRegistry();
				selfReg.addList(node.modMeta.allProvidedIds);
				if (selfReg.has(depModId)) { return true; }
			}
			return false;
		}

		// A pinned API dependency may only carry a version ID. Reuse its lookup when
		// selecting the actual dependency version after the parent has been inspected.
		var depVersions = Object.create(null);
		function getDependencyVersion(id) {
			if (!depVersions[id]) { depVersions[id] = getVersion(id); }
			return depVersions[id];
		}

		function preflightVersion(ver) {
			if (allowImpossible || !ver || !Array.isArray(ver.dependencies)) { return Promise.resolve(null); }
			var deps = ver.dependencies;
			function check(dep) {
				var pid = dep.projectId;
				if (isSoftSkippedRendererDep("", pid)) { return null; }
				var reason = getImpossibleModReason("", pid);
				if (!reason) { return null; }
				var verb = dep.dependencyType === "embedded" ? "bundles" : "requires";
				return { id: pid, detail: verb + " an incompatible mod (" + pid + "), which cannot run in a browser (" + reason + ")" };
			}
			var pending = [];
			for (var i = 0; i < deps.length; i++) {
				var dep = deps[i];
				if (!dep || (dep.dependencyType !== "required" && dep.dependencyType !== "embedded")) { continue; }
				if (!dep.projectId && dep.versionId) { pending.push(dep); continue; }
				var issue = check(dep);
				if (issue) { return Promise.resolve(issue); }
			}
			// Resolve references in order so a large dependency list cannot flood the relay.
			function next(index) {
				if (index === pending.length) { return Promise.resolve(null); }
				var dep = pending[index];
				return getDependencyVersion(dep.versionId).then(function (resolved) {
					if (!resolved || !resolved.projectId) { throw new Error("Missing project for version " + dep.versionId); }
					dep.projectId = resolved.projectId;
					return check(dep) || next(index + 1);
				});
			}
			return next(0);
		}

		function blockModNode(node, id, message) {
			if (rejectImpossibleDeps) {
				var err = new Error(message);
				err._impossibleMod = true;
				throw err;
			}
			node.blockedByImpossible = true;
			pushUniqStr(incompatibleDeps, id);
			pushUniqStr(warnings, "Skipped unusable dependency " + message);
		}

		// Both explicit root versions and automatically selected ones enter here before
		// downloading bytes. For pack roots, prune the unusable mod and its dependents.
		function processNode(node) {
			if (!node) { return Promise.resolve(); }
			if (node.projectType !== "mod") { return inspectAndResolveNode(node); }
			return preflightVersion(node.version).then(function (issue) {
				if (!issue) { return inspectAndResolveNode(node); }
				return blockModNode(node, issue.id, node.title + " " + issue.detail);
			}, function (err) {
				// Unverifiable version pins must not break a resource or shader pack.
				if (rejectImpossibleDeps) { throw err; }
				node.blockedByImpossible = true;
				pushUniqStr(warnings, "Skipped " + node.title + ": " + err.message);
			});
		}

		function inspectAndResolveNode(node) {
			var depth = node.depth | 0;

			// 1. Inspect JAR first (if mod & enabled) so we know embedded JiJ IDs & fabric.mod.json depends
			var inspectStep = (inspectJars && node.projectType === "mod" && !node.inspected && node.version && node.version.fileUrl)
				? downloadAndInspectNode(node)
				: Promise.resolve(node.modMeta || null);

			return inspectStep.then(function () {
				if (node.skipAlreadyInstalled) { return; }
				if (!allowImpossible && node.projectType === "mod" && node.modMeta) {
					var mm = node.modMeta;
					if (mm.nativeIssue) {
						return blockModNode(node, mm.modId || node.slug, (node.title || mm.name || mm.modId || node.slug) + ": " + mm.nativeIssue);
					}
					if (mm.ok) {
						var inspectedImp = getImpossibleModReason(mm.modId, "");
						if (inspectedImp) { return blockModNode(node, mm.modId, inspectedImp); }
						// Some projects omit embedded entries from API metadata. Check real
						// nested mod IDs here, excluding aliases declared via "provides".
						for (var j = 0; j < mm.embeddedMods.length; j++) {
							var id = mm.embeddedMods[j].id;
							if (isSoftSkippedRendererDep(id, "")) { continue; }
							var reason = getImpossibleModReason(id, "");
							if (reason) {
								var verb = mm.depends.indexOf(id) >= 0 ? " requires " : " bundles ";
								return blockModNode(node, id, node.title + verb + id + ", which cannot run in a browser (" + reason + ")");
							}
						}
					}
				}
				// 2. Resolve Modrinth API dependencies
				return resolveApiDepsForNode(node, depth + 1).then(function () {
					// 3. Resolve missing fabric.mod.json / quilt.mod.json / JiJ dependencies not covered by Modrinth API
					return resolveJarDepsForNode(node, depth + 1);
				});
			});
		}

		function resolveApiDepsForNode(parentNode, nextDepth) {
			var versionObj = parentNode.version;
			if (!versionObj || !Array.isArray(versionObj.dependencies) || !versionObj.dependencies.length) {
				return Promise.resolve();
			}
			var reqs = [];
			var missingMetaIds = [];
			var incompatibleChecks = [];
			for (var i = 0; i < versionObj.dependencies.length; i++) {
				var d = versionObj.dependencies[i];
				if (!d) { continue; }
				var dtype = d.dependencyType || "";
				if (dtype === "required") {
					reqs.push(d);
					if (d.projectId && !projectMetaCache[d.projectId]) {
						missingMetaIds.push(d.projectId);
					}
				} else if (dtype === "embedded") {
					if (d.projectId) {
						parentNode.embeddedApiPids[d.projectId] = true;
						pushUniqStr(bundledDeps, d.projectId);
					}
				} else if (dtype === "optional") {
					if (d.projectId || d.versionId) {
						pushUniqStr(optionalDeps, d.projectId || d.versionId);
					}
				} else if (dtype === "incompatible") {
					if (d.projectId) {
						pushUniqStr(incompatibleDeps, d.projectId);
						incompatibleChecks.push(d.projectId);
					}
				}
			}
			for (var ic = 0; ic < incompatibleChecks.length; ic++) {
				var incId = incompatibleChecks[ic];
				if (installedReg.has(incId)) {
					pushUniqStr(warnings, "Incompatible mod already installed (" + incId + ") for " + parentNode.title);
				}
			}
			if (!reqs.length) { return Promise.resolve(); }

			var preBatch = missingMetaIds.length > 1
				? getProjectsBatch(missingMetaIds).then(function (arr) {
					for (var m = 0; m < arr.length; m++) { cacheProjectMeta(arr[m]); }
				})
				: Promise.resolve();

			return preBatch.then(function () {
				// Resolve each required API dep sequentially/deterministically to avoid duplicate fetches & respect MAX_DEPS
				var chain = Promise.resolve();
				for (var ri = 0; ri < reqs.length; ri++) {
					(function (dep) {
						chain = chain.then(function () {
							return resolveOneApiDep(dep, parentNode, nextDepth);
						});
					})(reqs[ri]);
				}
				return chain;
			});
		}

		function resolveOneApiDep(dep, parentNode, depth) {
			var depProjId = dep.projectId || "";

			// If already in the install plan (cycle or diamond), record graph edge & skip recursion
			if (depProjId && nodeByPid[depProjId]) {
				if (parentNode.apiDepPids.indexOf(depProjId) < 0) {
					parentNode.apiDepPids.push(depProjId);
				}
				return Promise.resolve();
			}
			if (depProjId && visitedPids[depProjId]) {
				if (parentNode.apiDepPids.indexOf(depProjId) < 0) {
					parentNode.apiDepPids.push(depProjId);
				}
				return Promise.resolve();
			}

			var exactVerPromise = dep.versionId
				? getDependencyVersion(dep.versionId).catch(function () { return null; })
				: Promise.resolve(null);

			return exactVerPromise.then(function (exactVer) {
				var pid = (exactVer && exactVer.projectId) || depProjId;
				if (!pid) {
					pushUniqStr(missingUnresolved, dep.versionId || dep.fileName || "unknown dependency");
					pushUniqStr(warnings, "Missing required dependency of " + parentNode.title + " (" + (dep.versionId || dep.fileName || "unknown") + ")");
					return null;
				}

				// Check again now that version_id-only dep revealed its projectId
				if (nodeByPid[pid] || visitedPids[pid]) {
					if (parentNode.apiDepPids.indexOf(pid) < 0) {
						parentNode.apiDepPids.push(pid);
					}
					return null;
				}

				if (depth > maxDepth) {
					pushUniqStr(missingUnresolved, pid);
					pushUniqStr(warnings, "Dependency depth limit (" + maxDepth + ") reached at " + pid);
					return null;
				}
				if (depNodeList.length >= maxDeps) {
					pushUniqStr(missingUnresolved, pid);
					pushUniqStr(warnings, "Dependency count limit (" + maxDeps + ") reached at " + pid);
					return null;
				}

				return fetchProjectMeta(pid).then(function (metaRaw) {
					var meta = metaRaw || { id: pid, slug: pid, title: pid, projectType: "mod", loaders: [] };
					if (!allowImpossible && meta.projectType === "mod") {
						var depImp = getImpossibleModReason(meta.slug, meta.id);
						if (depImp) {
							if (isSoftSkippedRendererDep(meta.slug, meta.id)) {
								pushUniqStr(warnings, "Skipped " + (meta.title || meta.slug || pid) + " (not used in browser renderer); " + parentNode.title + " will try to run without it");
								return null;
							}
							pushUniqStr(incompatibleDeps, meta.title || meta.slug || pid);
							if (parentNode.projectType === "mod" && rejectImpossibleDeps) {
								var impErr = new Error(parentNode.title + " requires " + (meta.title || meta.slug || pid) + ", which cannot run in a browser (" + depImp + ")");
								impErr._impossibleMod = true;
								throw impErr;
							}
							if (parentNode.projectType === "mod" && parentNode.isDependency) {
								parentNode.blockedByImpossible = true;
								pushUniqStr(warnings, "Skipped unusable dependency " + parentNode.title + " (requires " + (meta.title || meta.slug || pid) + ": " + depImp + ")");
							} else {
								pushUniqStr(warnings, "Skipped incompatible dependency " + (meta.title || meta.slug || pid) + ": " + depImp);
							}
							return null;
						}
					}
					var depLoader = meta.projectType === "mod" ? (preferredLoader || "fabric") : "";
					if (!isLoaderCompatibleProject(meta, depLoader)) {
						pushUniqStr(missingUnresolved, meta.title || pid);
						pushUniqStr(warnings, "No compatible loader for required dependency " + (meta.title || pid));
						return null;
					}
					if (isInstalledCheck(meta.id, meta.slug, exactVer ? exactVer.filename : "", "", meta.projectType)) {
						pushUniqStr(skippedDeps, meta.title || meta.slug || pid);
						return null;
					}
					if (isBundledInsideNode(meta.id, meta.slug, parentNode)) {
						pushUniqStr(bundledDeps, meta.title || meta.slug || pid);
						return null;
					}

					// Validate exactVer loader compatibility; if incompatible (e.g. non-Fabric fabric-api or unsupported loader)
					// or pinned to an older MC line when the parent runs on 26.3, check available versions to pick the best build.
					var isFabricApiDep = (meta.slug === "fabric-api" || pid === "P7dR8mSH");
					var isQslDep = (meta.slug === "qsl" || meta.slug === "qfapi" || pid === "qvIfYCYJ");
					var isPinnedCoreApi = isFabricApiDep || isQslDep;
					var parentHas263Pin = parentNode.version && Array.isArray(parentNode.version.gameVersions) && parentNode.version.gameVersions.some(is263FamilyVersion);
					var chosenExact = null;
					if (exactVer) {
						var evLoaderRank = loaderCompatibilityRank(exactVer.loaders, depLoader);
						var evLoaderOk = (meta.projectType !== "mod" || !depLoader)
							|| (isFabricApiDep ? (evLoaderRank === 0) : (evLoaderRank === 0 || (evLoaderRank >= 0 && !parentHas263Pin)));
						var evHas263 = Array.isArray(exactVer.gameVersions) && exactVer.gameVersions.some(is263FamilyVersion);
						// A pin to a file for an older Minecraft line falls back to pickMatchingDepVersion so a 26.3 build
						// wins when available (and 1.21.x/1.20.x still works as fallback). Fabric API (and QSL) stay on 26.3.
						var evMcOk = meta.projectType !== "mod"
							|| (isPinnedCoreApi ? evHas263 : (parentHas263Pin ? evHas263 : versionSupportsCompat(exactVer)));
						if (evLoaderOk && evMcOk) {
							chosenExact = exactVer;
						}
					}

					var verSelectPromise = chosenExact
						? Promise.resolve(chosenExact)
						: fetchCompatibleVersions(pid, depLoader, isFabricApiDep ? { noLoaderFallback: true } : null).then(function (vlist) {
							var parentGvs = (parentNode.version && Array.isArray(parentNode.version.gameVersions) && parentNode.version.gameVersions.length)
								? parentNode.version.gameVersions
								: defaultMcVersions;
							var apiRange = (!isFabricApiDep && parentNode.modMeta && parentNode.modMeta.rawDepends) ? lookupRawDependRange(parentNode.modMeta.rawDepends, meta) : undefined;
							var picked = pickMatchingDepVersion(vlist, parentGvs, depLoader,
								{ resourcePack: meta.projectType === "resourcepack", strictMc: meta.projectType === "mod", force263: isPinnedCoreApi, fabricOnly: isFabricApiDep, range: apiRange });
							if (!picked) {
								pushUniqStr(missingUnresolved, meta.title || pid);
								pushUniqStr(warnings, "No compatible " + (depLoader || "file") + " version for Minecraft " + TARGET_MINECRAFT_FAMILY + " found for dependency " + (meta.title || pid));
								return null;
							}
							if (isInstalledCheck(meta.id, meta.slug, picked.filename, "", meta.projectType)) {
								pushUniqStr(skippedDeps, meta.title || meta.slug || pid);
								return null;
							}
							return picked;
						});

					return verSelectPromise.then(function (ver) {
						if (!ver) { return null; }
						if (nodeByPid[pid] || visitedPids[pid]) {
							if (parentNode.apiDepPids.indexOf(pid) < 0) {
								parentNode.apiDepPids.push(pid);
							}
							return null;
						}
						visitedPids[pid] = true;
						depSatisfiedReg.add(meta.id);
						depSatisfiedReg.add(meta.slug);
						if (ver.filename) { depSatisfiedReg.add(ver.filename); }

						var childNode = {
							key: pid,
							projectId: pid,
							slug: meta.slug || pid,
							title: meta.title || meta.slug || ver.filename,
							projectType: meta.projectType || "mod",
							clientSide: meta.clientSide || "",
							serverSide: meta.serverSide || "",
							version: ver,
							isDependency: true,
							source: "modrinth-api",
							depth: depth,
							apiDepPids: [],
							embeddedApiPids: Object.create(null),
							modMeta: null,
							cachedBytes: false,
							inspected: false
						};
						nodeByPid[pid] = childNode;
						depNodeList.push(childNode);
						if (parentNode.apiDepPids.indexOf(pid) < 0) {
							parentNode.apiDepPids.push(pid);
						}
						return childNode;
					});
				});
			}).then(function (childNode) {
				if (!childNode) { return; }
				return processNode(childNode);
			}, function (err) {
				if (err && err._impossibleMod) { throw err; }
				pushUniqStr(missingUnresolved, depProjId || dep.versionId || parentNode.title);
				pushUniqStr(warnings, "Dependency lookup failed: " + String(err && err.message ? err.message : err));
			});
		}

		function resolveJarDepsForNode(parentNode, nextDepth) {
			if (!parentNode.modMeta || !parentNode.modMeta.ok || !parentNode.modMeta.externalDepends.length) {
				return Promise.resolve();
			}
			var deps = parentNode.modMeta.externalDepends;
			var chain = Promise.resolve();
			for (var i = 0; i < deps.length; i++) {
				(function (depModId) {
					chain = chain.then(function () {
						return resolveOneJarDep(depModId, parentNode, nextDepth);
					});
				})(deps[i]);
			}
			return chain;
		}

		function isSelfProvidedByNode(depModId, node) {
			if (!node || !node.modMeta) { return false; }
			var rootIds = Array.isArray(node.modMeta.rootProvidedIds) ? node.modMeta.rootProvidedIds : null;
			if (rootIds && rootIds.length) {
				var rReg = createModIdRegistry();
				rReg.addList(rootIds);
				if (rReg.has(depModId)) { return true; }
			}
			// Embedded JiJ JARs cannot satisfy a required impossible mod dependency because the engine excludes them.
			if (!allowImpossible && getImpossibleModReason(cleanModId(depModId), "")) {
				return false;
			}
			if (node.modMeta.allProvidedIds && node.modMeta.allProvidedIds.length) {
				var selfReg = createModIdRegistry();
				selfReg.addList(node.modMeta.allProvidedIds);
				if (selfReg.has(depModId)) { return true; }
			}
			return false;
		}

		function resolveOneJarDep(depModId, parentNode, depth) {
			if (isSelfProvidedByNode(depModId, parentNode)) {
				return Promise.resolve();
			}
			// Collapse fabric-* API submodules to canonical "fabric-api" lookup so we don't repeat lookups 5 times
			var lookupKey = isFabricApiSubmodule(depModId) ? "fabric-api" : cleanModId(depModId);
			var lookupFlat = flatModToken(lookupKey);
			var isRootDep = !(parentNode.modMeta && Array.isArray(parentNode.modMeta.rootExternalDepends))
				|| parentNode.modMeta.rootExternalDepends.indexOf(depModId) >= 0;
			if (!allowImpossible) {
				var jarDepImp = getImpossibleModReason(lookupKey, "");
				if (jarDepImp) {
					visitedModIds[lookupFlat] = "missed";
					if (isSoftSkippedRendererDep(lookupKey, "")) {
						pushUniqStr(warnings, "Skipped '" + depModId + "' (not used in browser renderer); " + parentNode.title + " will try to run without it");
						return Promise.resolve();
					}
					pushUniqStr(incompatibleDeps, depModId);
					if (isRootDep && parentNode.projectType === "mod" && parentNode.source !== "local-jar" && rejectImpossibleDeps) {
						var jarImpErr = new Error(parentNode.title + " requires " + depModId + ", which cannot run in a browser (" + jarDepImp + ")");
						jarImpErr._impossibleMod = true;
						return Promise.reject(jarImpErr);
					}
					if (isRootDep && parentNode.projectType === "mod" && parentNode.isDependency) {
						parentNode.blockedByImpossible = true;
						pushUniqStr(warnings, "Skipped unusable dependency " + parentNode.title + " (requires '" + depModId + "': " + jarDepImp + ")");
					} else {
						pushUniqStr(warnings, (isRootDep ? "Cannot install '" : "Skipped incompatible nested dependency '") + depModId + "' (referenced by " + parentNode.title + "): " + jarDepImp);
					}
					return Promise.resolve();
				}
			}
			if (isModIdSatisfiedForNode(depModId, parentNode)) {
				return Promise.resolve();
			}
			function blockRequiredDep(issue) {
				return blockModNode(parentNode, issue.id, parentNode.title + " requires " + depModId + " (" + issue.detail + ")");
			}
			if (isRootDep && blockedJarDeps[lookupFlat]) {
				return blockRequiredDep(blockedJarDeps[lookupFlat]);
			}
			if (visitedModIds[lookupFlat]) {
				var existingPid = visitedModIds[lookupFlat];
				if (existingPid && existingPid !== "missed" && existingPid !== "pending" && parentNode.apiDepPids.indexOf(existingPid) < 0) {
					parentNode.apiDepPids.push(existingPid);
				}
				return Promise.resolve();
			}
			if (depth > maxDepth) {
				pushUniqStr(missingUnresolved, depModId);
				pushUniqStr(warnings, "Dependency depth limit (" + maxDepth + ") reached for '" + depModId + "'");
				return Promise.resolve();
			}
			if (depNodeList.length >= maxDeps) {
				pushUniqStr(missingUnresolved, depModId);
				pushUniqStr(warnings, "Dependency count limit (" + maxDeps + ") reached for '" + depModId + "'");
				return Promise.resolve();
			}

			visitedModIds[lookupFlat] = "pending";
			emitProg("Resolving missing library '" + lookupKey + "'...", 0, 1, 0, 0);
			var wantRange = (parentNode.modMeta && parentNode.modMeta.rawDepends) ? parentNode.modMeta.rawDepends[depModId] : undefined;
			var parentGvs = (parentNode.version && Array.isArray(parentNode.version.gameVersions) && parentNode.version.gameVersions.length)
				? parentNode.version.gameVersions
				: defaultMcVersions;
			var rejected = [];
			var candidateIssue = null;

			function giveUp() {
				visitedModIds[lookupFlat] = "missed";
				// Only block after both direct and search candidates (including fallbacks)
				// are exhausted. Other mods in the same pack may require this ID too.
				if (candidateIssue) {
					blockedJarDeps[lookupFlat] = candidateIssue;
					if (isRootDep) { return blockRequiredDep(candidateIssue); }
				}
				pushUniqStr(missingUnresolved, depModId);
				if (rejected.length) {
					pushUniqStr(warnings, "Missing dependency '" + depModId + "' (required by " + parentNode.title + "): no Modrinth project for Minecraft " + TARGET_MINECRAFT_FAMILY + " provides it (checked " + rejected.join(", ") + ")");
				} else {
					pushUniqStr(warnings, "Missing dependency '" + depModId + "' (required by " + parentNode.title + ") not found on Modrinth");
				}
				return null;
			}

			function skipImpossibleCandidate(meta) {
				var pid = meta.id;
				if (!allowImpossible && meta.projectType === "mod") {
					var candImp = getImpossibleModReason(meta.slug, pid);
					if (candImp) {
						visitedModIds[lookupFlat] = "missed";
						if (isSoftSkippedRendererDep(meta.slug, pid)) {
							pushUniqStr(warnings, "Skipped '" + (meta.title || meta.slug || depModId) + "' (not used in browser renderer); " + parentNode.title + " will try to run without it");
							return true;
						}
						pushUniqStr(incompatibleDeps, meta.title || meta.slug || depModId);
						if (isRootDep && parentNode.projectType === "mod" && parentNode.source !== "local-jar" && rejectImpossibleDeps) {
							var candErr = new Error(parentNode.title + " requires " + (meta.title || meta.slug || depModId) + ", which cannot run in a browser (" + candImp + ")");
							candErr._impossibleMod = true;
							throw candErr;
						}
						if (isRootDep && parentNode.projectType === "mod" && parentNode.isDependency) {
							parentNode.blockedByImpossible = true;
							pushUniqStr(warnings, "Skipped unusable dependency " + parentNode.title + " (requires '" + (meta.title || meta.slug || depModId) + "': " + candImp + ")");
						} else {
							pushUniqStr(warnings, (isRootDep ? "Cannot install '" : "Skipped incompatible nested dependency '") + (meta.title || meta.slug || depModId) + "' (referenced by " + parentNode.title + "): " + candImp);
						}
						return true;
					}
				}
				return false;
			}

			function acceptCandidate(meta, picked, inspectedMeta) {
				var pid = meta.id;
				if (skipImpossibleCandidate(meta)) { return null; }
				visitedModIds[lookupFlat] = pid;
				if (isInstalledCheck(pid, meta.slug, picked.filename, lookupKey)) {
					pushUniqStr(skippedDeps, meta.title || meta.slug || pid);
					return null;
				}
				if (nodeByPid[pid] || visitedPids[pid]) {
					if (parentNode.apiDepPids.indexOf(pid) < 0) {
						parentNode.apiDepPids.push(pid);
					}
					return null;
				}
				visitedPids[pid] = true;
				depSatisfiedReg.add(pid);
				depSatisfiedReg.add(meta.slug);
				depSatisfiedReg.add(lookupKey);
				if (picked.filename) { depSatisfiedReg.add(picked.filename); }

				var childNode = {
					key: pid,
					projectId: pid,
					slug: meta.slug || pid,
					title: meta.title || meta.slug || picked.filename,
					projectType: meta.projectType || "mod",
					clientSide: meta.clientSide || "",
					serverSide: meta.serverSide || "",
					version: picked,
					isDependency: true,
					source: "fabric-mod-json",
					depth: depth,
					apiDepPids: [],
					embeddedApiPids: Object.create(null),
					modMeta: null,
					cachedBytes: false,
					inspected: false
				};
				if (inspectedMeta) {
					childNode.inspected = true;
					childNode.cachedBytes = true;
					applyInspectedMeta(childNode, inspectedMeta);
				}
				nodeByPid[pid] = childNode;
				depNodeList.push(childNode);
				if (parentNode.apiDepPids.indexOf(pid) < 0) {
					parentNode.apiDepPids.push(pid);
				}
				return childNode;
			}

			// Candidates come from curated ids, slug guesses and search. A file is only accepted once its own
			// fabric.mod.json / quilt.mod.json shows it provides the mod id: a search hit whose name merely
			// starts with the id (an add-on) is a different mod and would pull its own wrong dependencies.
			function tryCandidate(cands, ci, onExhausted, fallbackCand) {
				if (ci >= cands.length) {
					if (onExhausted) { return onExhausted(fallbackCand || null); }
					if (fallbackCand) { return acceptCandidate(fallbackCand.meta, fallbackCand.picked, fallbackCand.mm); }
					return giveUp();
				}
				var meta = cands[ci];
				var pid = meta.id;
				if (skipImpossibleCandidate(meta)) { return null; }
				if (isInstalledCheck(pid, meta.slug, "", lookupKey)) {
					visitedModIds[lookupFlat] = pid;
					pushUniqStr(skippedDeps, meta.title || meta.slug || pid);
					return null;
				}
				if (nodeByPid[pid] || visitedPids[pid]) {
					var known = nodeByPid[pid];
					if (!known || !known.modMeta || !known.modMeta.ok || metaProvidesModId(known.modMeta, depModId)) {
						visitedModIds[lookupFlat] = pid;
						if (parentNode.apiDepPids.indexOf(pid) < 0) {
							parentNode.apiDepPids.push(pid);
						}
						return null;
					}
					rejected.push(meta.slug || pid);
					return tryCandidate(cands, ci + 1, onExhausted, fallbackCand);
				}
				var isFabricApiCand = (lookupKey === "fabric-api" || meta.slug === "fabric-api" || pid === "P7dR8mSH");
				var isQslCand = (lookupKey === "quilted-fabric-api" || lookupKey === "quilted_fabric_api" || meta.slug === "qsl" || meta.slug === "qfapi" || pid === "qvIfYCYJ");
				var isPinnedCoreCand = isFabricApiCand || isQslCand;
				return fetchCompatibleVersions(pid, preferredLoader, isFabricApiCand ? { noLoaderFallback: true } : null).then(function (vlist) {
					var picked = pickMatchingDepVersion(vlist, parentGvs, preferredLoader, {
						strictMc: meta.projectType === "mod",
						force263: isPinnedCoreCand,
						fabricOnly: isFabricApiCand,
						range: isFabricApiCand ? undefined : wantRange
					});
					if (!picked) {
						rejected.push((meta.slug || pid) + " (no 26.x/1.21.x/1.20.x file)");
						return tryCandidate(cands, ci + 1, onExhausted, fallbackCand);
					}
					var rangeMismatch = !isFabricApiCand && wantRange !== undefined && fabricVersionMatches(wantRange, picked.versionNumber) === false;
					var trusted = lookupKey === "fabric-api" || isCuratedModSlug(lookupKey, meta.slug);
					if (!inspectJars || trusted || meta.projectType !== "mod") {
						if (rangeMismatch) {
							return tryCandidate(cands, ci + 1, onExhausted, fallbackCand || { meta: meta, picked: picked, mm: null });
						}
						return acceptCandidate(meta, picked, null);
					}
					return preflightVersion(picked).then(function (issue) {
						// A search hit may be an unrelated addon. Never fetch an unusable
						// candidate just to learn which mod ID it provides.
						if (issue) {
							var detail = (meta.slug || pid) + " " + issue.detail;
							candidateIssue = candidateIssue || { id: issue.id, detail: detail };
							rejected.push(detail);
							return tryCandidate(cands, ci + 1, onExhausted, fallbackCand);
						}
						return inspectVersionFile(meta, picked).then(function (mm) {
							if (mm && mm.ok && !metaProvidesModId(mm, depModId)) {
								rejected.push((meta.slug || pid) + " (is " + (mm.modId || "another mod") + ")");
								return tryCandidate(cands, ci + 1, onExhausted, fallbackCand);
							}
							var okMeta = mm && mm.ok ? mm : null;
							if (rangeMismatch) {
								return tryCandidate(cands, ci + 1, onExhausted, fallbackCand || { meta: meta, picked: picked, mm: okMeta });
							}
							return acceptCandidate(meta, picked, okMeta);
						});
					});
				});
			}

			return resolveModIdCandidates(lookupKey, false).then(function (direct) {
				return tryCandidate(direct || [], 0, function (fb) {
					return resolveModIdCandidates(lookupKey, true).then(function (found) {
						return tryCandidate(found || [], 0, null, fb);
					});
				}, null);
			}).then(function (childNode) {
				if (!childNode) { return; }
				return processNode(childNode);
			}, function (err) {
				visitedModIds[lookupFlat] = "missed";
				if (err && err._impossibleMod) { throw err; }
				pushUniqStr(missingUnresolved, depModId);
				pushUniqStr(warnings, "Fallback lookup failed for '" + depModId + "': " + String(err && err.message ? err.message : err));
			});
		}

		function nodeToPlanItem(node) {
			var mm = node.modMeta;
			return {
				projectId: node.projectId,
				slug: node.slug,
				title: node.title,
				projectType: node.projectType,
				clientSide: node.clientSide || "",
				serverSide: node.serverSide || "",
				versionId: node.version ? node.version.id : "",
				versionNumber: node.version ? node.version.versionNumber : "",
				filename: node.version ? node.version.filename : "",
				fileUrl: node.version ? node.version.fileUrl : "",
				fileSize: node.version ? node.version.fileSize : 0,
				sha1: (node.version && node.version.sha1) || "",
				sha512: (node.version && node.version.sha512) || "",
				isDependency: !!node.isDependency,
				source: node.source || (node.isDependency ? "modrinth-api" : "root"),
				modId: (mm && mm.modId) ? mm.modId : "",
				depends: (mm && Array.isArray(mm.depends)) ? mm.depends.slice() : [],
				externalDepends: (mm && Array.isArray(mm.externalDepends)) ? mm.externalDepends.slice() : [],
				provides: (mm && Array.isArray(mm.provides)) ? mm.provides.slice() : [],
				embeddedIds: (mm && Array.isArray(mm.embeddedIds)) ? mm.embeddedIds.slice() : [],
				cachedBytes: !!node.cachedBytes
			};
		}

		function topoSortDependencyNodes(rootNode) {
			// Propagate incompatibility through required transitive mod deps (e.g., resource pack ->
			// wrapper mod -> Iris) so unusable intermediate mods are excluded from the install plan
			// while allowing the non-mod root pack to install cleanly.
			var blockedPids = Object.create(null);
			var hasBlocked = false;
			for (var bi = 0; bi < depNodeList.length; bi++) {
				if (depNodeList[bi].blockedByImpossible) {
					blockedPids[depNodeList[bi].projectId] = true;
					hasBlocked = true;
				}
			}
			if (hasBlocked) {
				var changed = true;
				while (changed) {
					changed = false;
					for (var bj = 0; bj < depNodeList.length; bj++) {
						var bn = depNodeList[bj];
						if (bn.blockedByImpossible || bn.projectType !== "mod" || !bn.isDependency) { continue; }
						var deps = bn.apiDepPids || [];
						for (var bk = 0; bk < deps.length; bk++) {
							if (blockedPids[deps[bk]]) {
								bn.blockedByImpossible = true;
								blockedPids[bn.projectId] = true;
								pushUniqStr(warnings, "Skipped unusable dependency " + bn.title + " (depends on an incompatible browser mod)");
								changed = true;
								break;
							}
						}
					}
				}
			}
			// Sort all active dependency nodes in dependency-first order using BOTH Modrinth API edges and fabric.mod.json metadata
			var activeDeps = depNodeList.filter(function (dn) { return !dn.skipAlreadyInstalled && !dn.blockedByImpossible; });
			var topoInputs = activeDeps.map(function (dn) {
				var mm = dn.modMeta;
				return {
					key: dn.projectId,
					projectId: dn.projectId,
					slug: dn.slug,
					modId: (mm && mm.modId) ? mm.modId : "",
					provides: (mm && mm.provides) ? mm.provides : [],
					embeddedIds: (mm && mm.embeddedIds) ? mm.embeddedIds : [],
					allProvidedIds: (mm && mm.allProvidedIds) ? mm.allProvidedIds : [],
					externalDepends: (mm && mm.externalDepends) ? mm.externalDepends : [],
					extraDepends: (dn.apiDepPids || []).filter(function (pid) { return !blockedPids[pid]; }),
					_node: dn
				};
			});
			var sortedDeps = sortModsTopologically(topoInputs);
			var cycles = sortedDeps.cycles.slice();

			// Also detect any cycle involving the root node (without moving root away from items[items.length - 1])
			if (rootNode) {
				for (var di = 0; di < activeDeps.length; di++) {
					var dn2 = activeDeps[di];
					if (dn2.apiDepPids.indexOf(rootNode.projectId) >= 0) {
						cycles.push([rootNode.projectId, dn2.projectId, rootNode.projectId]);
					}
				}
			}

			var graph = Object.create(null);
			var orderedNodes = [];
			for (var si = 0; si < sortedDeps.ordered.length; si++) {
				var nd = sortedDeps.ordered[si]._node;
				orderedNodes.push(nd);
				graph[nd.projectId] = (nd.apiDepPids || []).filter(function (pid) { return !blockedPids[pid]; });
			}
			if (rootNode) {
				graph[rootNode.projectId] = (rootNode.apiDepPids || []).filter(function (pid) { return !blockedPids[pid]; });
			}
			return { orderedNodes: orderedNodes, cycles: cycles, graph: graph };
		}

		return {
			installedReg: installedReg,
			depSatisfiedReg: depSatisfiedReg,
			visitedPids: visitedPids,
			nodeByPid: nodeByPid,
			depNodeList: depNodeList,
			skippedDeps: skippedDeps,
			bundledDeps: bundledDeps,
			optionalDeps: optionalDeps,
			incompatibleDeps: incompatibleDeps,
			warnings: warnings,
			missingUnresolved: missingUnresolved,
			requiredInstalled: requiredInstalled,
			defaultMcVersions: defaultMcVersions,
			preferredLoader: preferredLoader,
			emitProg: emitProg,
			fetchProjectMeta: fetchProjectMeta,
			fetchCompatibleVersions: fetchCompatibleVersions,
			processNode: processNode,
			resolveJarDepsForNode: resolveJarDepsForNode,
			nodeToPlanItem: nodeToPlanItem,
			topoSortDependencyNodes: topoSortDependencyNodes
		};
	}

	function resolveInstallPlan(opts) {
		var rootProjectId = String((opts && opts.projectId) || "");
		var rootSlug = String((opts && opts.slug) || "");
		var rootTitle = String((opts && opts.title) || rootSlug || "Mod");
		var rootType = String((opts && opts.projectType) || "mod");
		var rootClientSide = String((opts && opts.clientSide) || "");
		var rootServerSide = String((opts && opts.serverSide) || "");
		var rootVersionId = String((opts && opts.versionId) || "");
		var preferredLoader = String((opts && opts.loader) || (rootType === "mod" ? "fabric" : ""));
		// Only mod nodes are inspected, including transitive dependencies of packs.
		var inspectJars = !opts || opts.inspectJars !== false;
		if (rootType === "resourcepack") { preferredLoader = ""; }
		var allowImpossible = !!(opts && opts.allowImpossible === true);

		if (!allowImpossible && rootType === "mod") {
			var rootImp = getImpossibleModReason(rootSlug, rootProjectId);
			if (rootImp) {
				return Promise.reject(new Error(rootImp));
			}
		}

		var session = createResolverSession({
			loader: preferredLoader,
			mcVersions: opts && opts.mcVersions,
			maxDepth: opts && opts.maxDepth,
			maxDeps: opts && opts.maxDeps,
			inspectJars: inspectJars,
			allowImpossible: allowImpossible,
			rootProjectType: rootType,
			installed: opts && opts.installed,
			onProgress: opts && opts.onProgress
		});

		session.emitProg("Resolving dependencies for " + rootTitle + "...", 0, 1, 0, 0);

		function formatLoaderLabel(loaders) {
			var nice = { fabric: "Fabric", quilt: "Quilt", forge: "Forge", neoforge: "NeoForge", datapack: "Datapack", iris: "Iris", optifine: "OptiFine" };
			var out = [];
			if (!Array.isArray(loaders)) { return ""; }
			for (var i = 0; i < loaders.length; i++) {
				var k = String(loaders[i] || "").trim().toLowerCase();
				if (!k) { continue; }
				var label = nice[k] || (k.charAt(0).toUpperCase() + k.slice(1));
				if (out.indexOf(label) < 0) { out.push(label); }
			}
			return out.join("/");
		}

		function validateRootVersion(ver) {
			if (!ver) { throw new Error("No downloadable version found for " + rootTitle); }
			if (!allowImpossible && rootType === "mod") {
				var verImp = getImpossibleModReason(rootSlug, ver.projectId || rootProjectId);
				if (verImp) { throw new Error(verImp); }
			}
			var strictRootMod = (rootType === "mod" && (preferredLoader === "fabric" || preferredLoader === "quilt"));
			if (!strictRootMod) { return ver; }
			var vLoaders = Array.isArray(ver.loaders) ? ver.loaders : [];
			var isRootFabricApi = (rootSlug === "fabric-api" || rootProjectId === "P7dR8mSH" || ver.projectId === "P7dR8mSH");
			var vLoaderRank = loaderCompatibilityRank(vLoaders, preferredLoader);
			if (vLoaders.length && (isRootFabricApi ? (vLoaderRank !== 0) : (vLoaderRank < 0))) {
				throw new Error(rootTitle + (ver.versionNumber ? " (" + ver.versionNumber + ")" : "") + " only supports " + formatLoaderLabel(vLoaders) + (isRootFabricApi ? " (Fabric API requires Fabric)" : " (Webcraft supports Fabric, Quilt, Forge, or NeoForge)"));
			}
			var vGvs = Array.isArray(ver.gameVersions) ? ver.gameVersions : [];
			var vMcOk = isRootFabricApi ? vGvs.some(is263FamilyVersion) : vGvs.some(isCompatMcVersion);
			if (vGvs.length && !vMcOk) {
				var latestVerMc = pickLatestMcVersion(vGvs);
				throw new Error(rootTitle + (ver.versionNumber ? " (" + ver.versionNumber + ")" : "") + " is built for Minecraft " + (latestVerMc || vGvs[0]) + (isRootFabricApi ? " (Fabric API requires " + TARGET_MINECRAFT_FAMILY + ")" : " (Webcraft runs " + TARGET_MINECRAFT_FAMILY + " with 1.21.x/1.20.x compat)"));
			}
			return ver;
		}

		function loadRootVersion() {
			if (rootVersionId) {
				return getVersion(rootVersionId).then(validateRootVersion);
			}
			var targetId = rootProjectId || rootSlug;
			if (!targetId) {
				return Promise.reject(new Error("Missing Modrinth projectId or versionId"));
			}
			var isRootFabricApi = (rootSlug === "fabric-api" || rootProjectId === "P7dR8mSH");
			return session.fetchCompatibleVersions(targetId, preferredLoader, isRootFabricApi ? { noLoaderFallback: true } : null).then(function (list) {
				if (!list.length && preferredLoader && rootType !== "mod") {
					return session.fetchCompatibleVersions(targetId, "");
				}
				return list;
			}).then(function (list) {
				if (!list.length) {
					if (rootType === "mod" && (preferredLoader === "fabric" || preferredLoader === "quilt")) {
						return session.fetchProjectMeta(targetId).then(function (meta) {
							var loaders = meta && Array.isArray(meta.loaders) ? meta.loaders : [];
							var hasCompatLoader = loaders.some(function (l) {
								var lc = String(l || "").toLowerCase();
								return lc === "fabric" || (!isRootFabricApi && (lc === "quilt" || lc === "forge" || lc === "neoforge"));
							});
							if (loaders.length && !hasCompatLoader) {
								throw new Error(rootTitle + " only supports " + formatLoaderLabel(loaders) + (isRootFabricApi ? " (Fabric API requires Fabric)" : " (Webcraft supports Fabric, Quilt, Forge, or NeoForge)"));
							}
							throw new Error("No compatible mod files found for " + rootTitle);
						});
					}
					throw new Error("No downloadable files found for " + rootTitle);
				}
				var strictRootMc = (rootType === "mod" && (preferredLoader === "fabric" || preferredLoader === "quilt"));
				var rootPickOpts = strictRootMc
					? { strictMc: true, force263: isRootFabricApi, fabricOnly: isRootFabricApi }
					: { resourcePack: rootType === "resourcepack" };
				var picked = pickMatchingDepVersion(list, session.defaultMcVersions, preferredLoader, rootPickOpts);
				var pickedHas263 = !!(picked && Array.isArray(picked.gameVersions) && picked.gameVersions.some(is263FamilyVersion));
				if (strictRootMc && preferredLoader === "fabric" && !isRootFabricApi && (!picked || !pickedHas263)) {
					var combined = list.slice();
					function failNoCompat() {
						var allGvs = [];
						for (var gi = 0; gi < combined.length; gi++) {
							var gvs = combined[gi] && Array.isArray(combined[gi].gameVersions) ? combined[gi].gameVersions : [];
							for (var gj = 0; gj < gvs.length; gj++) { allGvs.push(gvs[gj]); }
						}
						var latestMc = pickLatestMcVersion(allGvs);
						if (latestMc) {
							throw new Error(rootTitle + " only has compatible builds up to Minecraft " + latestMc + " (Webcraft runs " + TARGET_MINECRAFT_FAMILY + " with 1.21.x/1.20.x compat)");
						}
						throw new Error("No compatible " + preferredLoader + " version found for " + rootTitle);
					}
					function tryFallbackLoader(fallbackLoaders, idx) {
						if (idx >= fallbackLoaders.length) {
							return picked ? validateRootVersion(picked) : failNoCompat();
						}
						// Only check Forge/NeoForge when no Fabric/Quilt compatible version exists at all.
						var fl = fallbackLoaders[idx];
						if (picked && (fl === "forge" || fl === "neoforge")) {
							return validateRootVersion(picked);
						}
						return getVersions(targetId, { loader: fl, maxResults: 120 }).then(function (fList) {
							if (Array.isArray(fList) && fList.length) {
								combined = combined.concat(fList);
								var fPicked = pickMatchingDepVersion(combined, session.defaultMcVersions, preferredLoader, { strictMc: true });
								if (fPicked) {
									picked = fPicked;
									if (Array.isArray(picked.gameVersions) && picked.gameVersions.some(is263FamilyVersion)) {
										return validateRootVersion(picked);
									}
								}
							}
							return tryFallbackLoader(fallbackLoaders, idx + 1);
						}, function () {
							return tryFallbackLoader(fallbackLoaders, idx + 1);
						});
					}
					return tryFallbackLoader(["quilt", "forge", "neoforge"], 0);
				}
				if (!picked) {
					if (strictRootMc) {
						var allGvs2 = [];
						for (var g2 = 0; g2 < list.length; g2++) {
							var gvs2 = list[g2] && Array.isArray(list[g2].gameVersions) ? list[g2].gameVersions : [];
							for (var g3 = 0; g3 < gvs2.length; g3++) { allGvs2.push(gvs2[g3]); }
						}
						var latestMc2 = pickLatestMcVersion(allGvs2);
						if (latestMc2) {
							throw new Error(rootTitle + " only has Fabric/Quilt builds up to Minecraft " + latestMc2 + " (Webcraft runs " + TARGET_MINECRAFT_FAMILY + " with 1.21.x/1.20.x compat)");
						}
					}
					throw new Error("No compatible " + (preferredLoader || "downloadable") + " version found for " + rootTitle);
				}
				return validateRootVersion(picked);
			});
		}

		return loadRootVersion().then(function (rootVer) {
			if (!rootVer) { throw new Error("No downloadable version found for " + rootTitle); }
			var rPid = rootProjectId || rootVer.projectId || rootSlug;
			if (rPid) { session.visitedPids[rPid] = true; }

			var rootNode = {
				key: rPid,
				projectId: rPid,
				slug: rootSlug || rPid,
				title: rootTitle,
				projectType: rootType,
				clientSide: rootClientSide,
				serverSide: rootServerSide,
				version: rootVer,
				isDependency: false,
				source: "root",
				depth: 0,
				apiDepPids: [],
				embeddedApiPids: Object.create(null),
				modMeta: null,
				cachedBytes: false,
				inspected: false
			};
			if (rPid) { session.nodeByPid[rPid] = rootNode; }

			return session.processNode(rootNode).then(function () {
				var topo = session.topoSortDependencyNodes(rootNode);
				var items = [];
				var depNames = [];
				for (var i = 0; i < topo.orderedNodes.length; i++) {
					var depNode = topo.orderedNodes[i];
					items.push(session.nodeToPlanItem(depNode));
					depNames.push(depNode.title);
				}
				// Always keep root item last for ModrinthClient.java compatibility
				items.push(session.nodeToPlanItem(rootNode));
				var summaryText = formatInstallSummary(rootTitle, depNames);
				session.emitProg(summaryText, items.length, items.length, 0, 0);

				return {
					items: items,
					skippedDeps: session.skippedDeps,
					bundledDeps: session.bundledDeps,
					optionalDeps: session.optionalDeps,
					incompatibleDeps: session.incompatibleDeps,
					warnings: session.warnings,
					missingUnresolved: session.missingUnresolved,
					requiredInstalled: session.requiredInstalled,
					dependencyNames: depNames,
					summaryText: summaryText,
					cycles: topo.cycles,
					graph: topo.graph
				};
			});
		});
	}

	// The Java inspector already has the dependency IDs. Accept its compact metadata
	// without requiring the original archive or mutating the caller's object.
	function localJarMetadata(raw) {
		var input = raw.modMeta;
		if (!input) { return raw.bytes ? inspectJarMetadata(raw.bytes, raw.filename || "") : null; }
		var meta = Object.create(null);
		Object.keys(input).forEach(function (key) { meta[key] = input[key]; });
		meta.ok = input.ok !== false;
		meta.modId = cleanModId(input.modId || input.id);
		meta.provides = extractDepList(input.provides);
		meta.embeddedIds = extractDepList(input.embeddedIds);
		meta.rootProvidedIds = extractDepList([meta.modId].concat(meta.provides, input.rootProvidedIds || []));
		meta.allProvidedIds = extractDepList(meta.rootProvidedIds.concat(meta.embeddedIds, input.allProvidedIds || []));
		meta.rawDepends = input.rawDepends || {};
		meta.externalDepends = extractDepList(input.externalDepends || input.depends || input.rootExternalDepends || meta.rawDepends);
		meta.rootExternalDepends = extractDepList(input.rootExternalDepends || meta.externalDepends);
		return meta;
	}

	function resolveMissingJarDependencies(jarItems, opts) {
		var list = Array.isArray(jarItems) ? jarItems : [];
		var session = createResolverSession({
			loader: (opts && opts.loader) || "fabric",
			mcVersions: opts && opts.mcVersions,
			maxDepth: opts && opts.maxDepth,
			maxDeps: opts && opts.maxDeps,
			inspectJars: (opts && opts.inspectJars !== undefined) ? !!opts.inspectJars : true,
			rejectImpossibleDeps: false,
			installed: opts && opts.installed,
			onProgress: opts && opts.onProgress
		});

		var inspectedMods = [];
		var seedNodes = [];
		for (var i = 0; i < list.length; i++) {
			var raw = list[i] || {};
			var meta = localJarMetadata(raw);
			if (meta) {
				inspectedMods.push(meta);
				// A local file stays installed for the engine to diagnose. Do not
				// fetch libraries solely for a mod known to be unusable here.
				var reason = getImpossibleModReason(meta.modId || raw.slug, raw.projectId) || (meta.nativeIssue || "");
				if (reason) {
					var blockedId = meta.modId || raw.slug || raw.projectId;
					session.incompatibleDeps.push(blockedId);
					session.warnings.push("Skipped dependencies for " + blockedId + ": " + reason);
					continue;
				}
				if (meta.ok) { session.installedReg.addMeta(meta); }
			}
			var pid = String(raw.projectId || (meta && meta.modId) || ("local_" + i));
			session.visitedPids[pid] = true;
			seedNodes.push({
				key: pid,
				projectId: pid,
				slug: String(raw.slug || (meta && meta.modId) || pid),
				title: String(raw.title || (meta && meta.name) || raw.filename || pid),
				projectType: "mod",
				version: { gameVersions: session.defaultMcVersions, dependencies: [] },
				isDependency: false,
				source: "local-jar",
				depth: 0,
				apiDepPids: [],
				embeddedApiPids: Object.create(null),
				modMeta: meta,
				cachedBytes: false,
				inspected: true
			});
		}

		var chain = Promise.resolve();
		for (var s = 0; s < seedNodes.length; s++) {
			(function (sn) {
				chain = chain.then(function () {
					return session.resolveJarDepsForNode(sn, 1);
				});
			})(seedNodes[s]);
		}

		return chain.then(function () {
			var topo = session.topoSortDependencyNodes(null);
			var items = [];
			var depNames = [];
			for (var k = 0; k < topo.orderedNodes.length; k++) {
				items.push(session.nodeToPlanItem(topo.orderedNodes[k]));
				depNames.push(topo.orderedNodes[k].title);
			}
			var rootLabel = seedNodes.length === 1 ? seedNodes[0].title : (list.length + " mods");
			return {
				items: items,
				dependencyNames: depNames,
				summaryText: formatInstallSummary(rootLabel, depNames),
				skippedDeps: session.skippedDeps,
				bundledDeps: session.bundledDeps,
				requiredInstalled: session.requiredInstalled,
				incompatibleDeps: session.incompatibleDeps,
				warnings: session.warnings,
				missingUnresolved: session.missingUnresolved,
				cycles: topo.cycles,
				inspectedMods: inspectedMods
			};
		});
	}

	var thumbCanvasIdleTimer = 0;
	function scheduleThumbCanvasRelease() {
		if (thumbCanvasIdleTimer) { clearTimeout(thumbCanvasIdleTimer); thumbCanvasIdleTimer = 0; }
		if (!thumbDecodeCanvas || typeof setTimeout !== "function") { return; }
		thumbCanvasIdleTimer = setTimeout(function () {
			thumbCanvasIdleTimer = 0;
			if (thumbDecodeCanvas) {
				try { thumbDecodeCanvas.width = 0; thumbDecodeCanvas.height = 0; } catch (e) {}
				thumbDecodeCanvas = null;
			}
		}, 5000);
		if (thumbCanvasIdleTimer && typeof thumbCanvasIdleTimer.unref === "function") {
			thumbCanvasIdleTimer.unref();
		}
	}

	function decodeImageToRgba(bytes, contentType, size) {
		var dim = size || 64;
		if (typeof document === "undefined") {
			return Promise.reject(new Error("No DOM canvas for image decode"));
		}
		var blob = new Blob([bytes], { type: contentType || "image/png" });
		function drawSource(src, sw, sh) {
			if (thumbCanvasIdleTimer) { clearTimeout(thumbCanvasIdleTimer); thumbCanvasIdleTimer = 0; }
			if (!thumbDecodeCanvas) {
				thumbDecodeCanvas = document.createElement("canvas");
			}
			var canvas = thumbDecodeCanvas;
			if (canvas.width !== dim) { canvas.width = dim; }
			if (canvas.height !== dim) { canvas.height = dim; }
			var ctx = canvas.getContext("2d", { willReadFrequently: true });
			ctx.clearRect(0, 0, dim, dim);
			ctx.imageSmoothingEnabled = true;
			var scale = Math.min(dim / Math.max(1, sw), dim / Math.max(1, sh));
			var dw = Math.max(1, Math.round(sw * scale));
			var dh = Math.max(1, Math.round(sh * scale));
			var dx = Math.floor((dim - dw) / 2);
			var dy = Math.floor((dim - dh) / 2);
			ctx.drawImage(src, dx, dy, dw, dh);
			var imgData = ctx.getImageData(0, 0, dim, dim);
			scheduleThumbCanvasRelease();
			return new Int8Array(imgData.data.buffer, imgData.data.byteOffset, imgData.data.byteLength);
		}
		function imageFallback() {
			return new Promise(function (resolve, reject) {
				var blobUrl = URL.createObjectURL(blob);
				var img = new Image();
				img.onload = function () {
					URL.revokeObjectURL(blobUrl);
					try { resolve(drawSource(img, img.naturalWidth || dim, img.naturalHeight || dim)); }
					catch (e) { reject(e); }
				};
				img.onerror = function () {
					URL.revokeObjectURL(blobUrl);
					reject(new Error("Image decode failed"));
				};
				img.src = blobUrl;
			});
		}
		if (typeof createImageBitmap === "function") {
			return createImageBitmap(blob).then(function (bmp) {
				try {
					return drawSource(bmp, bmp.width, bmp.height);
				} finally {
					if (typeof bmp.close === "function") { bmp.close(); }
				}
			}).catch(function () {
				return imageFallback();
			});
		}
		return imageFallback();
	}

	function putThumbCache(key, rgba) {
		if (!Object.prototype.hasOwnProperty.call(thumbCache, key)) {
			thumbOrder.push(key);
			while (thumbOrder.length > THUMB_CACHE_MAX) {
				var evict = thumbOrder.shift();
				delete thumbCache[evict];
			}
		}
		thumbCache[key] = rgba;
	}

	var MAX_THUMB_CONCURRENCY = isLowEndHost ? 2 : 4;
	var thumbActive = 0;
	var thumbQueue = [];
	var thumbGeneration = 0;

	function pumpThumbQueue() {
		while (thumbActive < MAX_THUMB_CONCURRENCY && thumbQueue.length > 0) {
			var job = thumbQueue.shift();
			if (!job) { continue; }
			if (job.gen !== thumbGeneration) {
				delete thumbInflight[job.cacheKey];
				job.reject(new Error("Thumbnail cancelled"));
				continue;
			}
			runThumbJob(job);
		}
	}

	function runThumbJob(job) {
		thumbActive++;
		relayHttpGet(job.urlStr, {
			accept: "image/webp,image/png,image/jpeg,image/*;q=0.8",
			gzip: false,
			maxBytes: MAX_THUMB_BYTES,
			timeoutMs: 20000
		}).then(function (res) {
			recordRelay(res);
			if (res.status !== 200 || !res.body || !res.body.length) {
				throw new Error("Thumbnail HTTP " + res.status);
			}
			return decodeImageToRgba(res.body, res.headers["content-type"] || "image/png", job.dim);
		}).then(function (rgba) {
			putThumbCache(job.cacheKey, rgba);
			delete thumbInflight[job.cacheKey];
			thumbActive--;
			job.resolve(rgba);
			pumpThumbQueue();
		}, function (err) {
			delete thumbInflight[job.cacheKey];
			thumbActive--;
			job.reject(err);
			pumpThumbQueue();
		});
	}

	function cancelPendingThumbnails() {
		thumbGeneration++;
		if (!thumbQueue.length) { return 0; }
		var dropped = thumbQueue.length;
		var pending = thumbQueue;
		thumbQueue = [];
		for (var i = 0; i < pending.length; i++) {
			var j = pending[i];
			delete thumbInflight[j.cacheKey];
			try { j.reject(new Error("Thumbnail cancelled")); } catch (e) {}
		}
		return dropped;
	}

	function fetchThumbnailRgba(urlStr, size) {
		var dim = size || 64;
		if (!urlStr || !isAllowedUrl(urlStr)) {
			return Promise.reject(new Error("Invalid thumbnail URL"));
		}
		var cacheKey = dim + "|" + urlStr;
		if (thumbCache[cacheKey]) {
			return Promise.resolve(thumbCache[cacheKey]);
		}
		if (thumbInflight[cacheKey]) {
			return thumbInflight[cacheKey];
		}
		var gen = thumbGeneration;
		var p = new Promise(function (resolve, reject) {
			thumbQueue.push({
				urlStr: urlStr,
				dim: dim,
				cacheKey: cacheKey,
				gen: gen,
				resolve: resolve,
				reject: reject
			});
			pumpThumbQueue();
		});
		thumbInflight[cacheKey] = p;
		return p;
	}

	var downloadInflight = Object.create(null);
	var hashMirrorCache = Object.create(null);

	function lookupModrinthHashMirror(sha1Hex, sha512Hex) {
		var s1 = String(sha1Hex || "").trim().toLowerCase();
		var s512 = String(sha512Hex || "").trim().toLowerCase();
		var alg = "";
		var hash = "";
		if (/^[0-9a-f]{40}$/.test(s1)) {
			alg = "sha1";
			hash = s1;
		} else if (/^[0-9a-f]{128}$/.test(s512)) {
			alg = "sha512";
			hash = s512;
		} else {
			return Promise.resolve(null);
		}
		var cKey = alg + ":" + hash;
		if (Object.prototype.hasOwnProperty.call(hashMirrorCache, cKey)) {
			return Promise.resolve(hashMirrorCache[cKey] || null);
		}
		var apiUrl = "https://api.modrinth.com/v2/version_file/" + hash + "?algorithm=" + alg;
		return relayHttpGet(apiUrl, {
			accept: "application/json",
			gzip: true,
			maxBytes: 1024 * 1024,
			timeoutMs: 8000
		}).then(function (res) {
			if (!res || res.status !== 200 || !res.body || !res.body.length) {
				hashMirrorCache[cKey] = "";
				return null;
			}
			var doc = null;
			try { doc = JSON.parse(utf8ToStr(res.body)); } catch (e) { doc = null; }
			var files = doc && Array.isArray(doc.files) ? doc.files : [];
			var found = "";
			for (var i = 0; i < files.length; i++) {
				var f = files[i];
				if (!f || !f.url || !isModrinthHost(f.url)) { continue; }
				var fh = f.hashes && typeof f.hashes === "object" ? f.hashes : null;
				if (fh && String(fh[alg] || "").toLowerCase() === hash) {
					found = String(f.url);
					break;
				}
				if (!found && f.primary) { found = String(f.url); }
			}
			hashMirrorCache[cKey] = found;
			return found || null;
		}, function () {
			hashMirrorCache[cKey] = "";
			return null;
		});
	}

	function downloadFileInternal(urlStr, onProgress, wantSha1, wantSha512, shouldCache, allowExternalMrpack, maxBytesOverride) {
		var allowExt = !!allowExternalMrpack;
		if (!urlStr || !isAllowedUrl(urlStr, allowExt)) {
			return Promise.reject(new Error("Invalid or disallowed download URL: " + String(urlStr || "")));
		}
		var cached = getCachedDownload(urlStr, wantSha1, wantSha512);
		if (cached) {
			if (onProgress) {
				try { onProgress(cached.length, cached.length); } catch (e) {}
			}
			return Promise.resolve(cached);
		}
		var capBytes = (maxBytesOverride && maxBytesOverride > 0) ? maxBytesOverride : MAX_DOWNLOAD_BYTES;
		var inflightKey = makeDownloadCacheKey(urlStr, wantSha1, wantSha512) + "|" + (allowExt ? "1" : "0") + "|" + capBytes;
		if (downloadInflight[inflightKey]) {
			var shared = downloadInflight[inflightKey];
			if (typeof onProgress === "function") { shared.listeners.push(onProgress); }
			return shared.promise;
		}
		var listeners = typeof onProgress === "function" ? [onProgress] : [];
		function fetchUrl(targetUrl) {
			return relayHttpGet(targetUrl, {
				accept: "application/java-archive,application/zip,application/octet-stream,*/*",
				gzip: false,
				maxBytes: capBytes,
				timeoutMs: DOWNLOAD_TIMEOUT_MS,
				onProgress: function (loaded, total) {
					for (var li = 0; li < listeners.length; li++) {
						try { listeners[li](loaded, total); } catch (e) {}
					}
				},
				allowExternalMrpack: allowExt
			}).then(function (res) {
				recordRelay(res);
				if (res.status !== 200 || !res.body || !res.body.length) {
					throw new Error("Download HTTP " + res.status);
				}
				return verifyArtifactHash(res.body, wantSha1, wantSha512).then(function () {
					if (shouldCache) {
						putCachedDownload(urlStr, wantSha1, wantSha512, res.body);
					}
					return res.body;
				});
			});
		}
		var p;
		if (isBrowserRuntime() && isNoCorsHost(urlStr) && !overrideTestRelayUrl && (wantSha1 || wantSha512)) {
			// Try Modrinth CDN hash mirror first (CORS-enabled!) before localhost proxy / WISP relay / IWA TCP
			p = lookupModrinthHashMirror(wantSha1, wantSha512).then(function (mirrorUrl) {
				if (mirrorUrl) {
					return fetchUrl(mirrorUrl).catch(function () {
						return fetchUrl(urlStr);
					});
				}
				return fetchUrl(urlStr);
			});
		} else {
			p = fetchUrl(urlStr);
		}
		p = p.then(function (bytes) {
			delete downloadInflight[inflightKey];
			return bytes;
		}, function (err) {
			delete downloadInflight[inflightKey];
			throw err;
		});
		downloadInflight[inflightKey] = { promise: p, listeners: listeners };
		return p;
	}

	function downloadFileWithMirrorsInternal(urls, onProgress, wantSha1, wantSha512, shouldCache, allowExternalMrpack) {
		var list = [];
		if (typeof urls === "string") {
			if (urls.trim()) { list.push(urls.trim()); }
		} else if (Array.isArray(urls)) {
			for (var i = 0; i < urls.length; i++) {
				var u = String(urls[i] || "").trim();
				if (u && list.indexOf(u) < 0) { list.push(u); }
			}
		}
		if (!list.length) {
			return Promise.reject(new Error("No download URLs available"));
		}
		function tryAt(idx, lastErr) {
			if (idx >= list.length) {
				return Promise.reject(lastErr || new Error("All download mirrors failed"));
			}
			return downloadFileInternal(list[idx], onProgress, wantSha1, wantSha512, shouldCache, allowExternalMrpack)
				.catch(function (err) {
					return tryAt(idx + 1, err);
				});
		}
		return tryAt(0, null);
	}

	function downloadFile(urlStr, onProgress, expectedSha1, expectedSha512) {
		var wantSha1 = expectedSha1;
		var wantSha512 = expectedSha512;
		var allowExt = false;
		if (expectedSha1 && typeof expectedSha1 === "object") {
			wantSha1 = expectedSha1.sha1 || "";
			wantSha512 = expectedSha1.sha512 || "";
			allowExt = !!expectedSha1.allowExternalMrpack;
		}
		return downloadFileInternal(urlStr, onProgress, wantSha1 || "", wantSha512 || "", false, allowExt).then(function (u8) {
			return new Int8Array(u8.buffer, u8.byteOffset, u8.byteLength);
		});
	}

	function isLikelyDirectRoute() {
		if (overrideTestRelayUrl) { return false; }
		var mode = getRouteMode();
		if (mode === "direct") { return true; }
		return directCooldownUntil <= Date.now() || orderedRelays().length === 0;
	}

	function downloadFiles(items, onProgress, opts) {
		var list = Array.isArray(items) ? items : [];
		if (!list.length) { return Promise.resolve([]); }
		var allowExt = !!(opts && opts.allowExternalMrpack);
		var requireHash = !!(opts && opts.requireHash);
		var maxConc = (opts && opts.concurrency) ? (opts.concurrency | 0) : (isLikelyDirectRoute() ? 4 : 3);
		if (maxConc < 1) { maxConc = 1; }
		if (maxConc > 4) { maxConc = 4; }
		var workerCount = Math.min(maxConc, list.length);
		var results = new Array(list.length);
		var loadedPerItem = new Array(list.length);
		var totalPerItem = new Array(list.length);
		var completed = 0;
		var lastReportAt = 0;
		for (var initI = 0; initI < list.length; initI++) {
			loadedPerItem[initI] = 0;
			totalPerItem[initI] = Number((list[initI] && list[initI].fileSize) || 0) || 0;
		}
		function emitProgress(force, activeLabel) {
			if (!onProgress) { return; }
			var now = Date.now();
			if (!force && (now - lastReportAt) < 70) { return; }
			lastReportAt = now;
			var aggLoaded = 0, aggTotal = 0;
			for (var k = 0; k < list.length; k++) {
				aggLoaded += loadedPerItem[k];
				aggTotal += totalPerItem[k] > loadedPerItem[k] ? totalPerItem[k] : loadedPerItem[k];
			}
			try { onProgress(completed, list.length, aggLoaded, aggTotal, activeLabel || ""); } catch (e) {}
		}
		var nextIdx = 0;
		function runWorker() {
			var i = nextIdx++;
			if (i >= list.length) { return Promise.resolve(); }
			var item = list[i] || {};
			var label = String(item.title || item.filename || "file");
			var sha1Hex = String(item.sha1 || "").trim();
			var sha512Hex = String(item.sha512 || "").trim();
			if (requireHash && !sha1Hex && !sha512Hex) {
				completed++;
				results[i] = { ok: false, bytes: null, error: "Missing required SHA-1/SHA-512 hash for " + label };
				emitProgress(true, label);
				return runWorker();
			}
			var mirrors = Array.isArray(item.downloads) && item.downloads.length
				? item.downloads
				: (item.fileUrl ? [item.fileUrl] : (item.downloadUrl ? [item.downloadUrl] : []));
			var itemAllowExt = allowExt || !!item.allowExternalMrpack;
			return downloadFileWithMirrorsInternal(mirrors, function (loaded, total) {
				loadedPerItem[i] = loaded;
				if (total > 0) { totalPerItem[i] = total; }
				emitProgress(false, label);
			}, sha1Hex, sha512Hex, false, itemAllowExt).then(function (u8) {
				var int8 = new Int8Array(u8.buffer, u8.byteOffset, u8.byteLength);
				completed++;
				loadedPerItem[i] = int8.length;
				if (totalPerItem[i] < int8.length) { totalPerItem[i] = int8.length; }
				results[i] = { ok: true, bytes: int8, error: "" };
				emitProgress(true, label);
			}, function (err) {
				completed++;
				results[i] = { ok: false, bytes: null, error: String(err && err.message ? err.message : err) };
				emitProgress(true, label);
			}).then(runWorker);
		}
		var pool = [];
		for (var w = 0; w < workerCount; w++) {
			pool.push(runWorker());
		}
		return Promise.all(pool).then(function () { return results; });
	}

	// =========================================================================
	// Full Modrinth .mrpack Modpack Parser, Inspector & Batch Installer
	// =========================================================================

	var MAX_MRPACK_OVERRIDE_FILE_BYTES = 256 * 1024 * 1024;
	var MAX_MRPACK_OVERRIDES_TOTAL_BYTES = 512 * 1024 * 1024;
	var MAX_MRPACK_FILES = 1500;
	var mrpackSummaryCache = Object.create(null);
	var mrpackSummaryOrder = [];
	var MRPACK_SUMMARY_CACHE_MAX = 32;

	function putMrpackSummaryCache(key, summary) {
		if (!key || !summary) { return; }
		if (!Object.prototype.hasOwnProperty.call(mrpackSummaryCache, key)) {
			mrpackSummaryOrder.push(key);
			while (mrpackSummaryOrder.length > MRPACK_SUMMARY_CACHE_MAX) {
				delete mrpackSummaryCache[mrpackSummaryOrder.shift()];
			}
		}
		mrpackSummaryCache[key] = summary;
	}

	function normalizeMrpackRelPath(raw) {
		var s = String(raw || "").replace(/\\/g, "/").trim();
		while (s.indexOf("/") === 0) { s = s.slice(1); }
		if (!s || /^[a-zA-Z]:/.test(s)) { return ""; }
		var parts = s.split("/");
		var clean = [];
		for (var i = 0; i < parts.length; i++) {
			var seg = parts[i];
			if (!seg || seg === ".") { continue; }
			if (seg === "..") { return ""; }
			if (/[\x00-\x1f]/.test(seg)) { return ""; }
			clean.push(seg);
		}
		return clean.join("/");
	}

	function mrpackPathDir(relPath) {
		var slash = relPath.indexOf("/");
		return slash > 0 ? relPath.slice(0, slash).toLowerCase() : "";
	}

	function mrpackPathBasename(relPath) {
		var slash = relPath.lastIndexOf("/");
		return slash >= 0 ? relPath.slice(slash + 1) : relPath;
	}

	function detectMrpackLoader(deps) {
		if (!deps || typeof deps !== "object") { return "unknown"; }
		if (deps["fabric-loader"]) { return "fabric"; }
		if (deps["quilt-loader"]) { return "quilt"; }
		if (deps["neoforge"]) { return "neoforge"; }
		if (deps["forge"]) { return "forge"; }
		return "unknown";
	}

	function makeFailedMrpackResult(fname, msg) {
		return {
			ok: false,
			error: msg,
			filename: fname,
			formatVersion: 0,
			game: "",
			name: "",
			versionId: "",
			summary: "",
			mcVersion: "",
			loader: "unknown",
			dependencies: {},
			files: [],
			clientFiles: [],
			skippedServerOnly: [],
			overrides: [],
			modCount: 0,
			resourcePackCount: 0,
			shaderPackCount: 0,
			dataPackCount: 0,
			overrideCount: 0,
			totalDownloadBytes: 0,
			modNames: []
		};
	}

	function buildMrpackFromDocAndZip(doc, zip, rootPrefix, fname) {
		if (!doc || typeof doc !== "object") {
			return makeFailedMrpackResult(fname, "modrinth.index.json is not a JSON object");
		}
		var fmtVer = Number(doc.formatVersion || 0) | 0;
		if (fmtVer !== 1) {
			return makeFailedMrpackResult(fname, "Unsupported .mrpack formatVersion: " + fmtVer);
		}
		var game = String(doc.game || "minecraft").toLowerCase();
		if (game && game !== "minecraft") {
			return makeFailedMrpackResult(fname, "Unsupported .mrpack game: " + game);
		}
		var deps = (doc.dependencies && typeof doc.dependencies === "object") ? doc.dependencies : {};
		var mcVersion = String(deps.minecraft || "");
		var loader = detectMrpackLoader(deps);
		var rawFiles = Array.isArray(doc.files) ? doc.files : [];
		if (rawFiles.length > MAX_MRPACK_FILES) {
			return makeFailedMrpackResult(fname, "Modpack exceeds maximum supported file count (" + MAX_MRPACK_FILES + ")");
		}

		var files = [];
		var clientFiles = [];
		var skippedServerOnly = [];
		var skippedIncompatible = [];
		var modNames = [];
		var modCount = 0;
		var resourcePackCount = 0;
		var shaderPackCount = 0;
		var dataPackCount = 0;
		var totalDownloadBytes = 0;

		// Deduplicate case-insensitive normalized paths (last entry wins) so malformed manifests never double-download
		var dedupOrder = [];
		var dedupMap = Object.create(null);
		for (var fi = 0; fi < rawFiles.length; fi++) {
			var rf = rawFiles[fi];
			if (!rf || typeof rf !== "object") { continue; }
			var relPath = normalizeMrpackRelPath(rf.path);
			if (!relPath) { continue; }
			var pathKey = relPath.toLowerCase();
			if (!Object.prototype.hasOwnProperty.call(dedupMap, pathKey)) {
				dedupOrder.push(pathKey);
			}
			var dir = mrpackPathDir(relPath);
			var base = mrpackPathBasename(relPath);
			var env = (rf.env && typeof rf.env === "object") ? rf.env : null;
			var envClient = (env && typeof env.client === "string") ? env.client.toLowerCase() : "required";
			// When env.server is omitted in modrinth.index.json (e.g. Fabulously Optimized), leave empty so
			// client-only mods are not falsely stamped as server-required.
			var envServer = (env && typeof env.server === "string") ? env.server.toLowerCase() : "";
			var clientSupported = envClient !== "unsupported";
			var required = envClient !== "optional";
			var hashes = (rf.hashes && typeof rf.hashes === "object") ? rf.hashes : {};
			var sha1Hex = hashes.sha1 ? String(hashes.sha1).trim().toLowerCase() : "";
			var sha512Hex = hashes.sha512 ? String(hashes.sha512).trim().toLowerCase() : "";
			var rawDls = Array.isArray(rf.downloads) ? rf.downloads : [];
			var dls = [];
			for (var di = 0; di < rawDls.length; di++) {
				var du = String(rawDls[di] || "").trim();
				if (du && isAllowedModpackFileUrl(du) && dls.indexOf(du) < 0) {
					dls.push(du);
				}
			}
			var fsz = Number(rf.fileSize || 0) || 0;
			dedupMap[pathKey] = {
				path: relPath,
				dir: dir,
				filename: base,
				envClient: envClient,
				envServer: envServer,
				clientSide: envClient,
				serverSide: envServer,
				clientSupported: clientSupported,
				skipped: !clientSupported,
				required: required,
				downloads: dls,
				fileUrl: dls.length ? dls[0] : "",
				fileSize: fsz,
				sha1: sha1Hex,
				sha512: sha512Hex
			};
		}
		for (var dfi = 0; dfi < dedupOrder.length; dfi++) {
			var item = dedupMap[dedupOrder[dfi]];
			files.push(item);
			if (!item.clientSupported) {
				skippedServerOnly.push(item.filename || item.path);
				continue;
			}
			if (item.dir === "mods") {
				var impReason = "";
				for (var ui = 0; ui < item.downloads.length && !impReason; ui++) {
					var dlPid = extractModrinthProjectIdFromUrl(item.downloads[ui]);
					if (dlPid) { impReason = getImpossibleModReason("", dlPid); }
				}
				if (!impReason) { impReason = detectImpossibleByFilename(item.filename); }
				if (impReason) {
					item.skipped = true;
					item.incompatibleReason = impReason;
					skippedIncompatible.push({ filename: item.filename || item.path, path: item.path, reason: impReason });
					continue;
				}
			}
			clientFiles.push(item);
			if (item.fileSize > 0) { totalDownloadBytes += item.fileSize; }
			if (item.dir === "mods") {
				modCount++;
				modNames.push(item.filename);
			} else if (item.dir === "resourcepacks") {
				resourcePackCount++;
			} else if (item.dir === "shaderpacks") {
				shaderPackCount++;
			} else if (item.dir === "datapacks") {
				dataPackCount++;
			}
		}

		// Collect overrides/ then client-overrides/ (client-overrides takes precedence per Modrinth spec)
		var overrideMap = Object.create(null);
		var overrideOrder = [];
		var prefixes = [
			{ prefix: rootPrefix + "overrides/", source: "overrides" },
			{ prefix: rootPrefix + "client-overrides/", source: "client-overrides" }
		];
		for (var pi = 0; pi < prefixes.length; pi++) {
			var pref = prefixes[pi].prefix;
			var srcKind = prefixes[pi].source;
			for (var zi = 0; zi < zip.names.length; zi++) {
				var zName = zip.names[zi];
				if (zName.indexOf(pref) !== 0) { continue; }
				var targetRel = normalizeMrpackRelPath(zName.slice(pref.length));
				if (!targetRel) { continue; }
				var ze = zip.entries[zName];
				if (!ze) { continue; }
				var oDir = mrpackPathDir(targetRel);
				var oBase = mrpackPathBasename(targetRel);
				if (!overrideMap[targetRel]) {
					overrideOrder.push(targetRel);
				}
				overrideMap[targetRel] = {
					path: targetRel,
					dir: oDir,
					filename: oBase,
					zipEntryName: zName,
					uncompSize: ze.uncompSize || 0,
					source: srcKind
				};
			}
		}
		var overrides = [];
		for (var oi = 0; oi < overrideOrder.length; oi++) {
			var ov = overrideMap[overrideOrder[oi]];
			if (ov.dir === "mods") {
				var ovImp = detectImpossibleByFilename(ov.filename);
				if (ovImp) {
					skippedIncompatible.push({ filename: ov.filename || ov.path, path: ov.path, reason: ovImp });
					continue;
				}
			}
			overrides.push(ov);
			if (ov.dir === "mods") {
				modCount++;
				if (modNames.indexOf(ov.filename) < 0) { modNames.push(ov.filename); }
			} else if (ov.dir === "resourcepacks") {
				resourcePackCount++;
			} else if (ov.dir === "shaderpacks") {
				shaderPackCount++;
			} else if (ov.dir === "datapacks") {
				dataPackCount++;
			}
		}

		return {
			ok: true,
			error: "",
			filename: fname,
			formatVersion: fmtVer,
			game: game || "minecraft",
			name: String(doc.name || fname.replace(/\.mrpack$/i, "")),
			versionId: String(doc.versionId || ""),
			summary: String(doc.summary || ""),
			mcVersion: mcVersion,
			loader: loader,
			dependencies: deps,
			files: files,
			clientFiles: clientFiles,
			skippedServerOnly: skippedServerOnly,
			skippedIncompatible: skippedIncompatible,
			overrides: overrides,
			modCount: modCount,
			resourcePackCount: resourcePackCount,
			shaderPackCount: shaderPackCount,
			dataPackCount: dataPackCount,
			overrideCount: overrides.length,
			totalDownloadBytes: totalDownloadBytes,
			modNames: modNames
		};
	}

	function parseMrpack(rawBytes, filename) {
		var fname = String(filename || "modpack.mrpack");
		var u8 = toUint8Array(rawBytes);
		if (!u8 || u8.length < 22) {
			return makeFailedMrpackResult(fname, "Empty or invalid .mrpack archive");
		}
		var zip;
		try {
			zip = indexZipEntries(u8);
		} catch (e) {
			return makeFailedMrpackResult(fname, "Invalid .mrpack ZIP structure: " + String(e && e.message ? e.message : e));
		}
		if (!zip || !zip.names.length) {
			return makeFailedMrpackResult(fname, "Unreadable or empty .mrpack ZIP archive");
		}
		var rootPrefix = "";
		var idxEntry = zip.entries["modrinth.index.json"] || null;
		if (!idxEntry) {
			for (var ni = 0; ni < zip.names.length; ni++) {
				var nm = zip.names[ni];
				if (nm.endsWith("/modrinth.index.json")) {
					rootPrefix = nm.slice(0, nm.length - "modrinth.index.json".length);
					idxEntry = zip.entries[nm];
					break;
				}
			}
		}
		if (!idxEntry) {
			return makeFailedMrpackResult(fname, "Missing modrinth.index.json inside .mrpack");
		}
		var idxBytes = readZipEntryBytes(u8, idxEntry, 4 * 1024 * 1024);
		if (!idxBytes || !idxBytes.length) {
			return makeFailedMrpackResult(fname, "Could not extract modrinth.index.json");
		}
		var doc;
		try {
			doc = parseLenientJson(utf8ToStr(idxBytes));
		} catch (eJson) {
			return makeFailedMrpackResult(fname, "Invalid modrinth.index.json: " + String(eJson && eJson.message ? eJson.message : eJson));
		}
		return buildMrpackFromDocAndZip(doc, zip, rootPrefix, fname);
	}

	function parseCentralDirectorySlice(cdBuf, maxEntries) {
		var entries = Object.create(null);
		var names = [];
		var pos = 0;
		var cap = maxEntries || 131072;
		var len = cdBuf.length;
		for (var c = 0; c < cap && pos + 46 <= len; c++) {
			if (readU32LE(cdBuf, pos) !== 0x02014b50) { break; }
			var flags = readU16LE(cdBuf, pos + 8);
			var method = readU16LE(cdBuf, pos + 10);
			var compSize = readU32LE(cdBuf, pos + 20);
			var uncompSize = readU32LE(cdBuf, pos + 24);
			var nameLen = readU16LE(cdBuf, pos + 28);
			var extraLen = readU16LE(cdBuf, pos + 30);
			var commentLen = readU16LE(cdBuf, pos + 32);
			var localOff = readU32LE(cdBuf, pos + 42);
			if (pos + 46 + nameLen > len) { break; }
			var rawName = utf8ToStr(cdBuf.subarray(pos + 46, pos + 46 + nameLen));
			pos += 46 + nameLen + extraLen + commentLen;
			if ((flags & 1) !== 0) { continue; }
			if (method !== 0 && method !== 8) { continue; }
			if (!rawName || rawName.charAt(rawName.length - 1) === "/") { continue; }
			var clean = normalizeZipPath(rawName);
			if (!clean) { continue; }
			if (!entries[clean]) { names.push(clean); }
			entries[clean] = {
				name: clean,
				method: method,
				compSize: compSize,
				uncompSize: uncompSize,
				localOff: localOff
			};
		}
		return { entries: entries, names: names };
	}

	function parseContentRangeTotal(hdrVal) {
		var m = /\/(\d+)\s*$/.exec(String(hdrVal || ""));
		return m ? (parseInt(m[1], 10) || 0) : 0;
	}

	function inspectModpackViaRange(fileUrl, filename, fileSizeHint) {
		var fname = String(filename || "modpack.mrpack");
		var hintSize = Number(fileSizeHint || 0) || 0;
		function fetchRange(start, end, maxB) {
			return relayHttpGet(fileUrl, {
				accept: "application/octet-stream,*/*",
				gzip: false,
				range: "bytes=" + start + "-" + end,
				maxBytes: maxB || (4 * 1024 * 1024),
				timeoutMs: 20000,
				allowExternalMrpack: true
			}).then(function (res) {
				if (!res || res.status !== 206 || !res.body || !res.body.length) {
					throw new Error("RANGE_UNSUPPORTED");
				}
				return res;
			});
		}
		var sizePromise = hintSize > 22
			? Promise.resolve(hintSize)
			: fetchRange(0, 0, 1024).then(function (r0) {
				var tot = parseContentRangeTotal(r0.headers && r0.headers["content-range"]);
				if (tot < 22) { throw new Error("RANGE_UNSUPPORTED"); }
				return tot;
			});

		return sizePromise.then(function (totalSize) {
			var tailLen = Math.min(totalSize, 65536);
			var tailStart = totalSize - tailLen;
			return fetchRange(tailStart, totalSize - 1, 128 * 1024).then(function (tailRes) {
				var tail = tailRes.body;
				var eocdPos = -1;
				for (var i = tail.length - 22; i >= 0; i--) {
					if (readU32LE(tail, i) === 0x06054b50) { eocdPos = i; break; }
				}
				if (eocdPos < 0) { throw new Error("RANGE_NO_EOCD"); }
				var cdSize = readU32LE(tail, eocdPos + 12);
				var cdOff = readU32LE(tail, eocdPos + 16);
				if (cdOff === 0xffffffff || cdSize === 0xffffffff || cdSize <= 0 || cdSize > 4 * 1024 * 1024 || cdOff + cdSize > totalSize) {
					throw new Error("RANGE_ZIP64_OR_BIG_CD");
				}
				var cdBufPromise;
				if (cdOff >= tailStart && (cdOff - tailStart + cdSize) <= tail.length) {
					cdBufPromise = Promise.resolve(tail.subarray(cdOff - tailStart, cdOff - tailStart + cdSize));
				} else {
					cdBufPromise = fetchRange(cdOff, cdOff + cdSize - 1, 4 * 1024 * 1024).then(function (cdRes) { return cdRes.body; });
				}
				return cdBufPromise.then(function (cdBuf) {
					var zip = parseCentralDirectorySlice(cdBuf, 20000);
					if (!zip.names.length) { throw new Error("RANGE_EMPTY_CD"); }
					var rootPrefix = "";
					var idxEntry = zip.entries["modrinth.index.json"] || null;
					if (!idxEntry) {
						for (var ni = 0; ni < zip.names.length; ni++) {
							var nm = zip.names[ni];
							if (nm.endsWith("/modrinth.index.json")) {
								rootPrefix = nm.slice(0, nm.length - "modrinth.index.json".length);
								idxEntry = zip.entries[nm];
								break;
							}
						}
					}
					if (!idxEntry || idxEntry.compSize > 4 * 1024 * 1024 || idxEntry.uncompSize > 8 * 1024 * 1024) {
						throw new Error("RANGE_MISSING_INDEX");
					}
					var fetchEnd = Math.min(totalSize - 1, idxEntry.localOff + 30 + idxEntry.name.length + 1024 + idxEntry.compSize);
					return fetchRange(idxEntry.localOff, fetchEnd, 4 * 1024 * 1024 + 2048).then(function (idxRes) {
						var slice = idxRes.body;
						if (slice.length < 30 || readU32LE(slice, 0) !== 0x04034b50) {
							throw new Error("RANGE_BAD_LOCAL_HDR");
						}
						var nLen = readU16LE(slice, 26);
						var eLen = readU16LE(slice, 28);
						var dOff = 30 + nLen + eLen;
						if (dOff + idxEntry.compSize > slice.length) {
							throw new Error("RANGE_SHORT_INDEX");
						}
						var compSlice = slice.subarray(dOff, dOff + idxEntry.compSize);
						var rawIdx = idxEntry.method === 0
							? compSlice
							: inflateRaw(compSlice, idxEntry.uncompSize, 8 * 1024 * 1024);
						if (!rawIdx || !rawIdx.length) { throw new Error("RANGE_INFLATE_FAIL"); }
						var doc = parseLenientJson(utf8ToStr(rawIdx));
						var parsed = buildMrpackFromDocAndZip(doc, zip, rootPrefix, fname);
						if (!parsed.ok) { throw new Error(parsed.error || "Invalid .mrpack manifest"); }
						return summarizeMrpackManifest(parsed);
					});
				});
			});
		});
	}

	function summarizeMrpackManifest(m) {
		if (!m) { return null; }
		return {
			ok: !!m.ok,
			error: m.error || "",
			filename: m.filename || "",
			formatVersion: m.formatVersion | 0,
			name: m.name || "",
			versionId: m.versionId || "",
			summary: m.summary || "",
			mcVersion: m.mcVersion || "",
			loader: m.loader || "unknown",
			modCount: m.modCount | 0,
			resourcePackCount: m.resourcePackCount | 0,
			shaderPackCount: m.shaderPackCount | 0,
			dataPackCount: m.dataPackCount | 0,
			overrideCount: m.overrideCount | 0,
			clientFileCount: Array.isArray(m.clientFiles) ? m.clientFiles.length : 0,
			skippedServerOnlyCount: Array.isArray(m.skippedServerOnly) ? m.skippedServerOnly.length : 0,
			skippedIncompatibleCount: Array.isArray(m.skippedIncompatible) ? m.skippedIncompatible.length : 0,
			totalDownloadBytes: Number(m.totalDownloadBytes || 0),
			modNames: Array.isArray(m.modNames) ? m.modNames.slice(0, 120) : []
		};
	}

	function parseMrpackJson(rawBytes, filename) {
		return JSON.stringify(summarizeMrpackManifest(parseMrpack(rawBytes, filename)));
	}

	function inspectModpackVersion(fileUrl, sha1, sha512, filename, fileSizeHint) {
		if (!fileUrl || !isAllowedUrl(fileUrl, true)) {
			return Promise.reject(new Error("Invalid modpack URL"));
		}
		var cacheKey = makeDownloadCacheKey(fileUrl, sha1 || "", sha512 || "");
		if (mrpackSummaryCache[cacheKey]) {
			return Promise.resolve(mrpackSummaryCache[cacheKey]);
		}
		var cachedFull = getCachedDownload(fileUrl, sha1 || "", sha512 || "");
		if (cachedFull) {
			var parsedCached = parseMrpack(cachedFull, filename || "modpack.mrpack");
			if (parsedCached.ok) {
				var sumCached = summarizeMrpackManifest(parsedCached);
				putMrpackSummaryCache(cacheKey, sumCached);
				return Promise.resolve(sumCached);
			}
		}
		// Fast path: HTTP Range peek reads only ZIP CD + modrinth.index.json (~80 KB instead of 100-445 MB!)
		return inspectModpackViaRange(fileUrl, filename || "modpack.mrpack", fileSizeHint || 0).then(function (sum) {
			putMrpackSummaryCache(cacheKey, sum);
			return sum;
		}, function (rangeErr) {
			var rMsg = String(rangeErr && rangeErr.message ? rangeErr.message : rangeErr);
			if (rMsg.indexOf("RANGE_") !== 0) {
				throw rangeErr;
			}
			return downloadFileInternal(fileUrl, null, sha1 || "", sha512 || "", true, true, MAX_MRPACK_DOWNLOAD_BYTES).then(function (u8) {
				var parsed = parseMrpack(u8, filename || "modpack.mrpack");
				if (!parsed.ok) {
					throw new Error(parsed.error || "Invalid .mrpack archive");
				}
				var sum = summarizeMrpackManifest(parsed);
				putMrpackSummaryCache(cacheKey, sum);
				return sum;
			});
		});
	}

	function summarizeFailureReason(rawErr) {
		var s = String(rawErr || "download failed").replace(/\s+/g, " ").trim();
		if (!s) { return "download failed"; }
		if (/cors\s*\(/i.test(s)) {
			return s.length > 44 ? (s.slice(0, 41) + "...") : s;
		}
		var szMatch = /file too large\s*\(([^)]+)\)/i.exec(s);
		if (szMatch) {
			return "too large (" + szMatch[1] + ")";
		}
		if (/too large|exceeded max size/i.test(s)) {
			return "file too large";
		}
		if (/timed out|stalled|abort/i.test(s)) {
			return "timed out";
		}
		var httpMatch = /http\s+(\d{3})/i.exec(s);
		if (httpMatch) {
			return "HTTP " + httpMatch[1];
		}
		if (/(?:sha-?(?:1|512)|hash)\s+mismatch|missing required sha/i.test(s)) {
			return "hash mismatch";
		}
		if (/blocked.*host|disallowed.*url|non-modrinth host/i.test(s)) {
			return "blocked host";
		}
		if (/failed to fetch|networkerror|load failed/i.test(s)) {
			return "network/CORS error";
		}
		return s.length > 40 ? (s.slice(0, 37) + "...") : s;
	}

	function prepareModpackInstall(rawBytes, filename, opts, onProgress) {
		var u8 = toUint8Array(rawBytes);
		var parsed = parseMrpack(u8, filename);
		if (!parsed.ok) {
			return Promise.reject(new Error(parsed.error || "Invalid .mrpack archive"));
		}
		var zip = indexZipEntries(u8);
		var clientFiles = parsed.clientFiles;
		var packTitle = parsed.name || filename || "Modpack";
		var warnings = [];
		var failedFiles = [];
		var skippedIncompatible = Array.isArray(parsed.skippedIncompatible) ? parsed.skippedIncompatible : [];
		for (var si = 0; si < skippedIncompatible.length; si++) {
			var sk = skippedIncompatible[si];
			if (sk && sk.filename) {
				warnings.push("Skipped incompatible mod (" + sk.filename + "): " + (sk.reason || "Cannot run in a browser"));
			}
		}

		function emitProg(msg, done, total, loaded, totalBytes) {
			if (typeof onProgress !== "function") { return; }
			var lNum = Number(loaded || 0) || 0;
			var tNum = Number(totalBytes || 0) || 0;
			if (lNum > 2000000000 || tNum > 2000000000) {
				lNum = Math.floor(lNum / 1024);
				tNum = Math.floor(tNum / 1024);
			}
			try { onProgress(msg, done | 0, total | 0, lNum | 0, tNum | 0); } catch (e) {}
		}

		var skipNote = skippedIncompatible.length > 0 ? (", " + skippedIncompatible.length + " incompatible skipped") : "";
		emitProg("Downloading " + packTitle + " (" + clientFiles.length + " files" + skipNote + ")...", 0, Math.max(1, clientFiles.length), 0, parsed.totalDownloadBytes || 0);

		var dlPromise = clientFiles.length
			? downloadFiles(clientFiles, function (doneCount, totalCount, loaded, total, activeLabel) {
				emitProg(packTitle + " (" + doneCount + "/" + totalCount + (activeLabel ? (": " + activeLabel) : "") + ")", doneCount, totalCount, loaded, total);
			}, {
				allowExternalMrpack: true,
				requireHash: !(opts && opts.requireHash === false),
				concurrency: (opts && opts.concurrency) || undefined
			})
			: Promise.resolve([]);

		return dlPromise.then(function (dlResults) {
			var entries = [];
			var hashFailures = [];
			for (var i = 0; i < clientFiles.length; i++) {
				var cf = clientFiles[i];
				var res = dlResults[i] || { ok: false, bytes: null, error: "Download missing" };
				if (res.ok && res.bytes && res.bytes.length > 0) {
					entries.push({
						kind: "download",
						path: cf.path,
						dir: cf.dir,
						filename: cf.filename,
						fileUrl: cf.fileUrl,
						sha1: cf.sha1,
						sha512: cf.sha512,
						envClient: cf.envClient,
						envServer: cf.envServer,
						required: cf.required,
						bytes: res.bytes
					});
				} else {
					var errMsg = res.error || "Download failed";
					if (/(?:sha-?(?:1|512)|hash)\s+mismatch|missing required sha/i.test(errMsg)) {
						hashFailures.push(cf.filename + ": " + errMsg);
					}
					if (cf.required) {
						failedFiles.push({ path: cf.path, filename: cf.filename, error: errMsg });
					} else {
						warnings.push("Optional file skipped (" + cf.filename + "): " + errMsg);
					}
				}
			}
			if (hashFailures.length > 0) {
				throw new Error("Modpack integrity check failed (" + hashFailures[0] + ")");
			}
			if (failedFiles.length > 0 && !(opts && opts.allowPartialFailure)) {
				var f0 = failedFiles[0];
				var shortWhy = summarizeFailureReason(f0.error);
				var shortFn = String(f0.filename || f0.path || "file");
				if (shortFn.length > 36) { shortFn = shortFn.slice(0, 33) + "..."; }
				throw new Error("Modpack incomplete (" + failedFiles.length
					+ " required failed: " + shortWhy + " - " + shortFn + ")");
			}

			// Extract overrides & client-overrides from the .mrpack zip
			var overrideBytesTotal = 0;
			if (zip && parsed.overrides.length) {
				emitProg("Extracting " + parsed.overrides.length + " override(s) for " + packTitle + "...", clientFiles.length, Math.max(1, clientFiles.length), parsed.totalDownloadBytes, parsed.totalDownloadBytes);
				for (var oi = 0; oi < parsed.overrides.length; oi++) {
					var ov = parsed.overrides[oi];
					var ze = zip.entries[ov.zipEntryName];
					if (!ze) { continue; }
					if (ze.uncompSize > MAX_MRPACK_OVERRIDE_FILE_BYTES) {
						warnings.push("Skipped oversized override: " + ov.path);
						continue;
					}
					if (overrideBytesTotal + ze.uncompSize > MAX_MRPACK_OVERRIDES_TOTAL_BYTES) {
						warnings.push("Override total size limit reached at: " + ov.path);
						break;
					}
					try {
						var ovData = readZipEntryBytes(u8, ze, MAX_MRPACK_OVERRIDE_FILE_BYTES);
						if (ovData && ovData.length > 0) {
							overrideBytesTotal += ovData.length;
							entries.push({
								kind: "override",
								path: ov.path,
								dir: ov.dir,
								filename: ov.filename,
								fileUrl: "",
								sha1: "",
								sha512: "",
								required: false,
								bytes: new Int8Array(ovData.buffer, ovData.byteOffset, ovData.byteLength)
							});
						}
					} catch (eOv) {
						warnings.push("Could not extract override " + ov.path + ": " + String(eOv && eOv.message ? eOv.message : eOv));
					}
				}
			}

			if (!entries.length && failedFiles.length > 0) {
				var ef0 = failedFiles[0];
				var efWhy = summarizeFailureReason(ef0.error);
				var efName = String(ef0.filename || ef0.path || "file");
				if (efName.length > 36) { efName = efName.slice(0, 33) + "..."; }
				throw new Error("Modpack incomplete (" + failedFiles.length
					+ " required failed: " + efWhy + " - " + efName + ")");
			}

			return {
				ok: true,
				manifest: summarizeMrpackManifest(parsed),
				entries: entries,
				failedFiles: failedFiles,
				skippedServerOnly: parsed.skippedServerOnly,
				skippedIncompatible: skippedIncompatible,
				warnings: warnings
			};
		});
	}

	function downloadAndPrepareModpack(fileUrl, filename, sha1, sha512, opts, onProgress) {
		var label = String((opts && opts.title) || filename || "Modpack");
		if (typeof onProgress === "function") {
			try { onProgress("Downloading " + label + " manifest...", 0, 1, 0, 0); } catch (e) {}
		}
		return downloadFileInternal(fileUrl, function (loaded, total) {
			if (typeof onProgress === "function") {
				try { onProgress("Downloading " + label + " (.mrpack)...", 0, 1, loaded, total); } catch (e) {}
			}
		}, sha1 || "", sha512 || "", true, true, MAX_MRPACK_DOWNLOAD_BYTES).then(function (mrBytes) {
			return prepareModpackInstall(mrBytes, filename || (label + ".mrpack"), opts, onProgress);
		});
	}

	function getProjectNames(ids) {
		var clean = [];
		if (Array.isArray(ids)) {
			for (var i = 0; i < ids.length && clean.length < 12; i++) {
				var id = String(ids[i] || "").trim();
				if (id && clean.indexOf(id) < 0) { clean.push(id); }
			}
		}
		if (!clean.length) { return Promise.resolve([]); }
		return getProjectsBatch(clean).then(function (arr) {
			var names = [];
			for (var i = 0; i < arr.length; i++) {
				var p = arr[i];
				if (p && (p.title || p.slug)) {
					names.push(String(p.title || p.slug));
				}
			}
			return names;
		});
	}

	var api = {
		getTargetMinecraftVersion: function () { return TARGET_MINECRAFT_VERSION; },
		getTargetMinecraftFamily: function () { return TARGET_MINECRAFT_FAMILY; },
		hasConfiguredRelay: hasConfiguredRelay,
		relayFetchOtaBytes: relayFetchOtaBytes,
		getRelayStatus: getRelayStatus,
		getRouteMode: getRouteMode,
		setRouteMode: setRouteMode,
		cycleRouteMode: cycleRouteMode,
		search: search,
		clearSearchCache: clearSearchCache,
		compareMcVersions: compareMcVersions,
		pickLatestMcVersion: pickLatestMcVersion,
		normalizeSearchQuery: normalizeSearchQuery,
		getProject: getProject,
		getProjectNames: getProjectNames,
		getVersion: getVersion,
		getVersions: getVersions,
		pickMatchingDepVersion: pickMatchingDepVersion,
		resolveInstallPlan: resolveInstallPlan,
		resolveMissingJarDependencies: resolveMissingJarDependencies,
		inspectJarMetadata: inspectJarMetadata,
		inspectJarMetadataJson: inspectJarMetadataJson,
		parseMrpack: parseMrpack,
		parseMrpackJson: parseMrpackJson,
		inspectModpackVersion: inspectModpackVersion,
		inspectModpackViaRange: inspectModpackViaRange,
		prepareModpackInstall: prepareModpackInstall,
		downloadAndPrepareModpack: downloadAndPrepareModpack,
		isAllowedModpackFileUrl: isAllowedModpackFileUrl,
		sortModsTopologically: sortModsTopologically,
		sortModsTopologicallyJson: sortModsTopologicallyJson,
		isBuiltinDependency: isBuiltinDependency,
		isFabricApiSubmodule: isFabricApiSubmodule,
		getImpossibleModReason: getImpossibleModReason,
		getImpossibleQueryReason: getImpossibleQueryReason,
		isImpossibleMod: isImpossibleMod,
		detectImpossibleByFilename: detectImpossibleByFilename,
		detectUnsupportedNativePayload: detectUnsupportedNativePayload,
		mapModIdToModrinthSlug: mapModIdToModrinthSlug,
		getCandidateModrinthSlugs: getCandidateModrinthSlugs,
		formatInstallSummary: formatInstallSummary,
		clearDownloadCache: clearDownloadCache,
		cancelPendingThumbnails: cancelPendingThumbnails,
		fetchThumbnailRgba: fetchThumbnailRgba,
		downloadFile: downloadFile,
		downloadFiles: downloadFiles,
		relayHttpGet: relayHttpGet,
		_setTestRelay: function (wsUrl) {
			overrideTestRelayUrl = wsUrl || null;
			carrierOpenPromise = null;
			if (activeCarrier) { activeCarrier.close(); activeCarrier = null; }
		},
		_crypto: {
			sha1: sha1,
			sha256: sha256,
			bytesToHex: bytesToHex,
			verifyArtifactHash: verifyArtifactHash,
			hmacSha256: hmacSha256,
			hkdfExtract: hkdfExtract,
			hkdfExpandLabel: hkdfExpandLabel,
			x25519: x25519,
			makeAes128Gcm: makeAes128Gcm,
			makePureAes128Gcm: makePureAes128Gcm,
			parseX509Cert: parseX509Cert,
			matchTlsHostname: matchTlsHostname,
			ecdsaDerToRaw: ecdsaDerToRaw,
			verifyCertSignature: verifyCertSignature,
			gunzip: gunzip,
			inflateRaw: inflateRaw,
			openTls13Connection: openTls13Connection,
			relayHttpGetOnce: relayHttpGetOnce
		}
	};
	G.MinecraftWebModrinth = api;
	G.EaglerModrinth = api;
})();
