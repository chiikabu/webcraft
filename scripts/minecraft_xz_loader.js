// minecraft-web by chiikabu (https://github.com/chiikabu)
"use strict";

/* LEGACY_DECODERS_START */

globalThis.__minecraftHTML85Decode = function (text) {
  var digits = globalThis.__minecraftHTML85Decode._t;
  if (!digits) {
    var alphabet = '0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz!#$%&()*+-;.=>?@^_`{|}~';
    digits = new Int16Array(128);
    digits.fill(-1);
    for (var i = 0; i < alphabet.length; i++) { digits[alphabet.charCodeAt(i)] = i; }
    globalThis.__minecraftHTML85Decode._t = digits;
  }
  if (/[\t\n\f\r ]/.test(text)) { text = text.replace(/[\t\n\f\r ]/g, ''); }
  if (text.length % 5 === 1) { throw new Error('Invalid base85 payload length'); }
  var bytes = new Uint8Array(Math.floor(text.length * 4 / 5)), cursor = 0;
  for (var offset = 0; offset < text.length; offset += 5) {
    var value = 0;
    for (var j = 0; j < 5; j++) {
      var code = offset + j < text.length ? text.charCodeAt(offset + j) : -1;
      var digit = code < 0 ? 84 : (code < 128 ? digits[code] : -1);
      if (!(digit >= 0)) { throw new Error('Invalid base85 payload character'); }
      value = value * 85 + digit;
    }
    if (value > 0xFFFFFFFF) { throw new Error('Base85 payload overflow'); }
    for (var k = 0; k < 4 && cursor < bytes.length; k++) { bytes[cursor++] = value >>> (24 - k * 8); }
  }
  return bytes;
};

globalThis.__minecraftBase122Decode = function (text) {
  var len = text.length;
  if (!len) { return new Uint8Array(0); }
  var tbl = globalThis.__minecraftBase122Decode._t;
  if (!tbl) {
    tbl = new Uint8Array(128);
    tbl[0] = 1; tbl[10] = 1; tbl[13] = 1; tbl[34] = 1; tbl[38] = 1; tbl[60] = 1; tbl[92] = 1;
    globalThis.__minecraftBase122Decode._t = tbl;
  }
  var illegal = [0, 10, 13, 34, 38, 60, 92];
  var cap = ((len * 15) >>> 4) + 16;
  var out = new Uint8Array(cap), w = 0, bits = 0, nbits = 0;
  for (var p = 0; p < len; p++) {
    if (w + 2 > out.length) {
      var next = new Uint8Array(Math.min(Math.floor(len * 7 / 4) + 4, out.length * 2));
      next.set(out.subarray(0, w));
      out = next;
    }
    var c = text.charCodeAt(p);
    if (c < 128) {
      if (tbl[c]) { throw new Error('Invalid base122 payload character'); }
      bits = (bits << 7) | c;
      nbits += 7;
      if (nbits >= 8) {
        nbits -= 8;
        out[w++] = (bits >>> nbits) & 255;
        bits &= (1 << nbits) - 1;
      }
    } else if (c >= 0x0100 && c <= 0x04FF) {
      var v = c - 0x0100, tag = v >>> 7, lo = v & 127;
      if (tag < 7) {
        bits = (bits << 14) | (illegal[tag] << 7) | lo;
        nbits += 14;
        nbits -= 8; out[w++] = (bits >>> nbits) & 255;
        if (nbits >= 8) { nbits -= 8; out[w++] = (bits >>> nbits) & 255; }
        bits &= (1 << nbits) - 1;
      } else {
        if (p !== len - 1) { throw new Error('Invalid base122 shortened marker position'); }
        bits = (bits << 7) | lo;
        nbits += 7;
        if (nbits >= 8) {
          nbits -= 8;
          out[w++] = (bits >>> nbits) & 255;
          bits &= (1 << nbits) - 1;
        }
      }
    } else {
      throw new Error('Invalid base122 payload character');
    }
  }
  if (nbits === 7) { throw new Error('Invalid base122 payload length'); }
  if (nbits > 0 && bits !== 0) { throw new Error('Invalid base122 padding bits'); }
  return out.subarray(0, w);
};

globalThis.__minecraftXmlUtf8Decode = function (text) {
  var len = text.length;
  if (!len) { return new Uint8Array(0); }
  var tbl = globalThis.__minecraftXmlUtf8Decode._t;
  if (!tbl) {
    tbl = new Int16Array(128);
    tbl.fill(-1);
    var idx = 0;
    tbl[9] = idx++;
    for (var ch = 32; ch < 127; ch++) {
      if (ch === 38 || ch === 60 || ch === 62) { continue; }
      tbl[ch] = idx++;
    }
    globalThis.__minecraftXmlUtf8Decode._t = tbl;
  }
  var cap = Math.floor(len * 1.15) + 32;
  var out = new Uint8Array(cap), w = 0, bits = 0, nbits = 0;
  for (var p = 0; p < len; p++) {
    if (w + 3 > out.length) {
      var next = new Uint8Array(Math.min(Math.floor(len * 5 / 2) + 8, out.length * 2));
      next.set(out.subarray(0, w));
      out = next;
    }
    var c = text.charCodeAt(p);
    if (c < 128) {
      var v = tbl[c];
      if (v < 0) { throw new Error('Invalid xml-utf8 payload character'); }
      bits = (bits << 7) | v;
      nbits += 7;
      if (nbits >= 8) {
        nbits -= 8;
        out[w++] = (bits >>> nbits) & 255;
        bits &= (1 << nbits) - 1;
      }
    } else if (c >= 0x00A0 && c <= 0x07DF) {
      var d2 = c - 0x00A0;
      bits = (bits << 13) | ((93 + (d2 >>> 6)) << 6) | (d2 & 63);
      nbits += 13;
      nbits -= 8; out[w++] = (bits >>> nbits) & 255;
      if (nbits >= 8) { nbits -= 8; out[w++] = (bits >>> nbits) & 255; }
      bits &= (1 << nbits) - 1;
    } else if (c >= 0x0800 && c <= 0xC7FF) {
      var d3 = c - 0x0800;
      bits = (bits << 20) | ((122 + (d3 >>> 13)) << 13) | (d3 & 8191);
      nbits += 20;
      nbits -= 8; out[w++] = (bits >>> nbits) & 255;
      nbits -= 8; out[w++] = (bits >>> nbits) & 255;
      if (nbits >= 8) { nbits -= 8; out[w++] = (bits >>> nbits) & 255; }
      bits &= (1 << nbits) - 1;
    } else if (c >= 0xC800 && c <= 0xC8FF) {
      bits = (bits << 8) | (c - 0xC800);
      nbits += 8;
      nbits -= 8; out[w++] = (bits >>> nbits) & 255;
      bits &= (1 << nbits) - 1;
    } else if (c >= 0xC900 && c <= 0xCC7F) {
      var dt = c - 0xC900, k = (dt >>> 7) + 1, vt = dt & 127;
      if (vt >= (1 << k) || p !== len - 1) { throw new Error('Invalid xml-utf8 tail character'); }
      bits = (bits << k) | vt;
      nbits += k;
      if (nbits >= 8) {
        nbits -= 8;
        out[w++] = (bits >>> nbits) & 255;
        bits &= (1 << nbits) - 1;
      }
    } else {
      throw new Error('Invalid xml-utf8 payload character');
    }
  }
  if (nbits !== 0) { throw new Error('Invalid xml-utf8 payload length'); }
  return out.subarray(0, w);
};

globalThis.__minecraftWin1252Decode = function (text) {
  var len = text.length;
  if (!len) { return new Uint8Array(0); }
  var tbl = globalThis.__minecraftWin1252Decode._t;
  if (!tbl) {
    // 256-entry WHATWG windows-1252 byte -> Unicode code point table.
    var cp = new Uint16Array(256);
    for (var i = 0; i < 256; i++) { cp[i] = i; }
    var c1 = [
      0x20AC, 0x0081, 0x201A, 0x0192, 0x201E, 0x2026, 0x2020, 0x2021,
      0x02C6, 0x2030, 0x0160, 0x2039, 0x0152, 0x008D, 0x017D, 0x008F,
      0x0090, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2013, 0x2014,
      0x02DC, 0x2122, 0x0161, 0x203A, 0x0153, 0x009D, 0x017E, 0x0178
    ];
    for (var k = 0; k < 32; k++) { cp[0x80 + k] = c1[k]; }
    var low = new Int16Array(256);
    low.fill(-1);
    var hi = Object.create(null);
    for (var b = 0; b < 256; b++) {
      var u = cp[b];
      if (u < 256) { low[u] = b; } else { hi[u] = b; }
    }
    tbl = { cp: cp, low: low, hi: hi };
    globalThis.__minecraftWin1252Decode._t = tbl;
  }
  var lowTbl = tbl.low, hiTbl = tbl.hi;
  var out = new Uint8Array(len), w = 0;
  for (var p = 0; p < len; p++) {
    var c = text.charCodeAt(p);
    if (c === 0xFFFD) {
      throw new Error('Win1252 payload corrupted (U+FFFD found): document was decoded as UTF-8 instead of windows-1252. Open via file:// or rebuild with --encoding b122.');
    }
    var byteVal = c < 256 ? lowTbl[c] : hiTbl[c];
    if (byteVal === undefined || byteVal < 0) {
      throw new Error('Invalid win1252 payload character: U+' + c.toString(16));
    }
    if (byteVal === 0 || byteVal === 13) {
      throw new Error('Invalid raw NUL or CR in win1252 payload');
    }
    if (byteVal === 92) {
      if (++p >= len) { throw new Error('Truncated win1252 escape sequence'); }
      var ec = text.charCodeAt(p);
      if (ec === 48) { out[w++] = 0; }
      else if (ec === 114) { out[w++] = 13; }
      else if (ec === 92) { out[w++] = 92; }
      else if (ec === 76) { out[w++] = 60; }
      else { throw new Error('Invalid win1252 escape sequence'); }
    } else {
      out[w++] = byteVal;
    }
  }
  return out.subarray(0, w);
};

globalThis.__minecraftRangeUtf8Decode = function (text, mode) {
  var len = text.length;
  if (len < 5) { throw new Error('Truncated range-utf8 payload header'); }
  var cache = globalThis.__minecraftRangeUtf8Decode._c;
  if (!cache) {
    var t0 = new Int16Array(128); t0.fill(-1);
    var k0 = 0;
    for (var c0 = 1; c0 < 128; c0++) {
      if (c0 === 13 || c0 === 60 || c0 === 62) { continue; }
      t0[c0] = k0++;
    }
    var t1 = new Int16Array(128); t1.fill(-1);
    var k1 = 0;
    t1[9] = k1++; t1[10] = k1++;
    for (var c1 = 32; c1 <= 126; c1++) {
      if (c1 === 38 || c1 === 60 || c1 === 62) { continue; }
      t1[c1] = k1++;
    }
    cache = [
      { n1: 124, n3: 61416, f1: 119356, f2: 852, f3: 6, b1: 14800144, b2: 16408720, tbl: t0 },
      { n1: 94, n3: 61400, f1: 145828, f2: 1268, f3: 11, b1: 13707832, b2: 16101816, tbl: t1 }
    ];
    globalThis.__minecraftRangeUtf8Decode._c = cache;
  }
  var sp = cache[mode ? 1 : 0];
  var tbl = sp.tbl, n1 = sp.n1, n3 = sp.n3, f1 = sp.f1, f2 = sp.f2, f3 = sp.f3, b1 = sp.b1, b2 = sp.b2;
  var outLen = 0;
  for (var i = 0; i < 5; i++) {
    var hc = text.charCodeAt(i);
    var hd = hc < 128 ? tbl[hc] : -1;
    if (hd < 0) { throw new Error('Invalid range-utf8 payload header character'); }
    outLen = outLen * n1 + hd;
  }
  if (outLen > 4294967295) { throw new Error('Range-utf8 payload length overflow'); }
  if (outLen === 0) {
    if (len !== 5) { throw new Error('Trailing range-utf8 bytes'); }
    return new Uint8Array(0);
  }
  var out = new Uint8Array(outLen), w = 0;
  var TOP = 1099511627776, BOT = 4294967296, CARRY_LIM = 1095216660480;
  var INV_M = 1 / 16777216, INV_BOT = 1 / 4294967296;
  var low = 0, range = TOP, cacheByte = 0, cacheSize = 1, started = 0;
  for (var p = 5; p < len; p++) {
    var c = text.charCodeAt(p), start, freq;
    if (c < 128) {
      var idx = tbl[c];
      if (idx < 0) { throw new Error('Invalid range-utf8 payload character'); }
      start = idx * f1; freq = f1;
    } else if (c >= 0x00A0 && c <= 0x07FF) {
      start = b1 + (c - 0x00A0) * f2; freq = f2;
    } else if ((c >= 0x0800 && c <= 0xD7FF) || (c >= 0xE000 && c <= 0xFFFD)) {
      var idx3 = c < 0xD800 ? (c - 0x0800) : (c - 0x1000);
      if (idx3 >= n3) { throw new Error('Invalid range-utf8 3-byte character'); }
      start = b2 + idx3 * f3; freq = f3;
    } else {
      throw new Error('Invalid range-utf8 payload character');
    }
    var step = Math.floor(range * INV_M);
    var delta = start * step;
    low += delta;
    range = (start + freq === 16777216) ? (range - delta) : (freq * step);
    while (range < BOT) {
      if (low < CARRY_LIM || low >= TOP) {
        var carry = low >= TOP ? 1 : 0;
        if (carry) { low -= TOP; }
        var fill = (255 + carry) & 255;
        if (started) {
          if (w < outLen) { out[w++] = (cacheByte + carry) & 255; }
          while (--cacheSize > 0) { if (w < outLen) { out[w++] = fill; } }
        } else {
          started = 1;
          while (--cacheSize > 0) { if (w < outLen) { out[w++] = fill; } }
        }
        cacheByte = Math.floor(low * INV_BOT);
        cacheSize = 1;
      } else {
        cacheSize++;
      }
      low = (low - Math.floor(low * INV_BOT) * BOT) * 256;
      range *= 256;
    }
  }
  for (var k = 0; k < 5; k++) {
    if (low < CARRY_LIM || low >= TOP) {
      var carry2 = low >= TOP ? 1 : 0;
      if (carry2) { low -= TOP; }
      var fill2 = (255 + carry2) & 255;
      if (started) {
        if (w < outLen) { out[w++] = (cacheByte + carry2) & 255; }
        while (--cacheSize > 0) { if (w < outLen) { out[w++] = fill2; } }
      } else {
        started = 1;
        while (--cacheSize > 0) { if (w < outLen) { out[w++] = fill2; } }
      }
      cacheByte = Math.floor(low * INV_BOT);
      cacheSize = 1;
    } else {
      cacheSize++;
    }
    low = (low - Math.floor(low * INV_BOT) * BOT) * 256;
  }
  if (w !== outLen) { throw new Error('Truncated range-utf8 payload'); }
  return out;
};

globalThis.__minecraftUutfDecode = function (text) {
  return globalThis.__minecraftRangeUtf8Decode(text, 0);
};

globalThis.__minecraftXutf2Decode = function (text) {
  return globalThis.__minecraftRangeUtf8Decode(text, 1);
};

/* LEGACY_DECODERS_END */

globalThis.__minecraftDecodeBase64 = function (src) {
  if (src instanceof Uint8Array) { return src; }
  var s = String(src || '');
  if (!s.length) { return new Uint8Array(0); }
  if (/\s/.test(s)) { s = s.replace(/\s+/g, ''); }
  if (!s.length) { return new Uint8Array(0); }
  if (typeof Uint8Array.fromBase64 === 'function') {
    return Uint8Array.fromBase64(s);
  }
  var pad = s.charCodeAt(s.length - 1) === 61 ? (s.charCodeAt(s.length - 2) === 61 ? 2 : 1) : 0;
  var outLen = ((s.length / 4) * 3) - pad;
  var out = new Uint8Array(outLen > 0 ? outLen : 0), n = 0, CH = 4 * 65536;
  for (var i = 0; i < s.length; i += CH) {
    var part = atob(s.slice(i, i + CH));
    for (var j = 0; j < part.length; j++) { out[n++] = part.charCodeAt(j); }
  }
  return n === out.length ? out : out.subarray(0, n);
};

globalThis.__minecraftStreamB64ContainerDecode = async function (b64Text) {
  if (typeof b64Text !== 'string' || b64Text.length < 24) { return null; }
  var s = b64Text;
  b64Text = null;
  if (s.indexOf('\n') !== -1 || s.indexOf('\r') !== -1 || s.indexOf(' ') !== -1 || s.indexOf('\t') !== -1 || s.indexOf('\f') !== -1) {
    s = s.replace(/\s+/g, '');
  }
  var sLen = s.length;
  if (sLen < 24 || (sLen & 3) !== 0) { return null; }
  var hasNativeB64 = typeof Uint8Array.fromBase64 === 'function';
  function decChunk(str) {
    if (hasNativeB64) { return Uint8Array.fromBase64(str); }
    var bin = atob(str), len = bin.length, u = new Uint8Array(len);
    for (var i = 0; i < len; i++) { u[i] = bin.charCodeAt(i); }
    return u;
  }
  var hdr18 = decChunk(s.slice(0, 24));
  if (hdr18.length < 16) { return null; }
  var magic = '';
  for (var mi = 0; mi < 8; mi++) { magic += String.fromCharCode(hdr18[mi]); }
  if (magic !== 'MCDC001\0' && magic !== 'MCGC001\0' && magic !== 'MCSC001\0') {
    return null;
  }
  var pad = s.charCodeAt(sLen - 1) === 61 ? (s.charCodeAt(sLen - 2) === 61 ? 2 : 1) : 0;
  var totalBinLen = (sLen / 4) * 3 - pad;
  var dv = new DataView(hdr18.buffer, hdr18.byteOffset, hdr18.byteLength);
  var rawSize = dv.getUint32(8, true), packedSize = dv.getUint32(12, true);
  if (rawSize < 12 || packedSize !== totalBinLen - 16 || rawSize + packedSize > 1073741824) {
    throw new Error('Invalid or oversized compressed container');
  }
  var CH = 4 * 49152; // 196,608 chars -> 144 KiB binary per slice (4-char aligned)
  var raw = new Uint8Array(rawSize);
  if (magic === 'MCSC001\0') {
    if (rawSize !== packedSize) { throw new Error('Stored container length mismatch'); }
    var wpos = 0;
    var tail0 = hdr18.length - 16;
    if (tail0 > 0) {
      raw.set(hdr18.subarray(16, 16 + Math.min(tail0, rawSize)), 0);
      wpos += Math.min(tail0, rawSize);
    }
    for (var off0 = 24; off0 < sLen; off0 += CH) {
      var piece = decChunk(s.slice(off0, Math.min(off0 + CH, sLen)));
      raw.set(piece, wpos);
      wpos += piece.length;
    }
    s = null;
    if (wpos !== rawSize) { throw new Error('Stored container truncated'); }
    return raw;
  }
  if (typeof DecompressionStream === 'undefined') { throw new Error('DecompressionStream unavailable'); }
  var fmt = magic === 'MCDC001\0' ? 'deflate-raw' : 'gzip';
  var off = 24, sentHead = false;
  var headTail = hdr18.length > 16 ? hdr18.subarray(16) : null;
  var stream = new ReadableStream({
    pull: function (controller) {
      if (!sentHead) {
        sentHead = true;
        if (headTail && headTail.length) {
          var ht = headTail;
          headTail = null;
          controller.enqueue(ht);
          if (off >= sLen) { s = null; controller.close(); }
          return;
        }
      }
      if (!s || off >= sLen) {
        s = null;
        controller.close();
        return;
      }
      var end = off + CH;
      if (end > sLen) { end = sLen; }
      var sliceStr = s.slice(off, end);
      off = end;
      if (off >= sLen) { s = null; }
      controller.enqueue(decChunk(sliceStr));
      if (off >= sLen) { controller.close(); }
    }
  });
  var reader = stream.pipeThrough(new DecompressionStream(fmt)).getReader();
  var written = 0;
  try {
    while (true) {
      var chunk = await reader.read();
      if (chunk.done) { break; }
      if (chunk.value.length > rawSize - written) { throw new Error('Decompressed output exceeds declared length'); }
      raw.set(chunk.value, written);
      written += chunk.value.length;
    }
    if (written !== rawSize) { throw new Error('Decompressed output shorter than declared length'); }
  } catch (error) {
    await reader.cancel(error).catch(function () {});
    throw error;
  }
  return raw;
};

globalThis.__minecraftUutf4WasmDecode = async function (text, mode, loaderInput) {
  if (typeof text !== 'string' || text.length < 5) {
    throw new Error('Invalid uutf4/xutf3 payload header');
  }
  var mod = await loaderInput;
  if (!(mod instanceof WebAssembly.Module)) {
    var bytes = globalThis.__minecraftDecodeBase64(mod);
    mod = await WebAssembly.compile(bytes);
  }
  var inst = await WebAssembly.instantiate(mod, {});
  var ex = (inst.instance || inst).exports;
  if (typeof ex._initialize === 'function') { ex._initialize(); }
  var te = new TextEncoder();
  var inOff = ex.u4_inbuf() >>> 0;
  var mem = new Uint8Array(ex.memory.buffer);
  var hdrRes = te.encodeInto(text.slice(0, 5), mem.subarray(inOff, inOff + 32));
  if (hdrRes.read !== 5 || hdrRes.written !== 5) {
    throw new Error('Invalid uutf4/xutf3 header bytes');
  }
  var outLen = ex.u4_init(mode | 0, inOff);
  if (outLen < 0) { throw new Error('Invalid uutf4/xutf3 header, code ' + outLen); }
  if (outLen === 0) {
    if (text.length !== 5) { throw new Error('Trailing uutf4/xutf3 bytes'); }
    return new Uint8Array(0);
  }
  var outPtr = ex.malloc(outLen) >>> 0;
  if (!outPtr) { throw new Error('Cannot allocate uutf4/xutf3 output buffer'); }
  mem = new Uint8Array(ex.memory.buffer);
  var inSlice = mem.subarray(inOff, inOff + 65536);
  var pos = 5, total = text.length;
  while (pos < total) {
    // 21844 UTF-16 code units encode to at most 65532 UTF-8 bytes (<= 65536), cutting JS->WASM calls ~27%.
    var end = pos + 21844;
    if (end > total) {
      end = total;
    } else {
      var c = text.charCodeAt(end - 1);
      if (c >= 0xD800 && c <= 0xDBFF) { end--; }
    }
    var res = te.encodeInto(text.slice(pos, end), inSlice);
    pos += res.read;
    var w = ex.u4_feed(inOff, res.written, outPtr);
    if (w < 0) { throw new Error('Invalid uutf4/xutf3 payload, code ' + w); }
  }
  text = null;
  var fin = ex.u4_finish();
  if (fin !== 0) { throw new Error('Truncated uutf4/xutf3 payload, code ' + fin); }
  var decodedOut = new Uint8Array(ex.memory.buffer, outPtr, outLen).slice();
  if (typeof ex.free === 'function') {
    try { ex.free(outPtr); } catch (e) {}
  }
  ex = null; inst = null; mod = null; mem = null; inSlice = null;
  return decodedOut;
};

globalThis.__minecraftPayloadDecode = function (el, explicitEnc) {
  var text, enc;
  if (typeof el === 'string') {
    text = el;
    enc = explicitEnc || 'h85';
  } else {
    if (!el) { throw new Error('Missing payload element'); }
    text = el.textContent || '';
    enc = explicitEnc || (el.getAttribute && el.getAttribute('data-enc')) || 'h85';
  }
  if (enc === 'b64' || enc === 'base64') { return globalThis.__minecraftDecodeBase64(text); }
  if (enc === 'uutf' && globalThis.__minecraftUutfDecode) { return globalThis.__minecraftUutfDecode(text); }
  if (enc === 'xutf2' && globalThis.__minecraftXutf2Decode) { return globalThis.__minecraftXutf2Decode(text); }
  if (enc === 'b122' && globalThis.__minecraftBase122Decode) { return globalThis.__minecraftBase122Decode(text); }
  if (enc === 'xutf' && globalThis.__minecraftXmlUtf8Decode) { return globalThis.__minecraftXmlUtf8Decode(text); }
  if (enc === 'win1252' && globalThis.__minecraftWin1252Decode) { return globalThis.__minecraftWin1252Decode(text); }
  if (enc === 'h85' && globalThis.__minecraftHTML85Decode) { return globalThis.__minecraftHTML85Decode(text); }
  throw new Error('Unknown payload encoding: ' + enc);
};

globalThis.__minecraftPayloadDecodeAsync = async function (el, explicitEnc, loaderInput) {
  var text, enc;
  if (typeof el === 'string') {
    text = el;
    enc = explicitEnc || 'uutf4';
  } else {
    if (!el) { throw new Error('Missing payload element'); }
    text = el.textContent || '';
    enc = explicitEnc || (el.getAttribute && el.getAttribute('data-enc')) || 'uutf4';
  }
  el = null;
  if (enc === 'b64' || enc === 'base64') { return globalThis.__minecraftDecodeBase64(text); }
  if (enc === 'uutf4' || enc === 'xutf3') {
    var t = text; text = null;
    return globalThis.__minecraftUutf4WasmDecode(t, enc === 'xutf3' ? 1 : 0, loaderInput);
  }
  return globalThis.__minecraftPayloadDecode(text, enc);
};

globalThis.__minecraftArchiveUnpack = function (raw) {
  raw = raw instanceof Uint8Array ? raw : new Uint8Array(raw);
  var td = new TextDecoder('utf-8', {fatal: true});
  if (raw.length < 12 || td.decode(raw.subarray(0, 8)) !== 'MCXZ001\0') {
    throw new Error('Invalid XZ archive magic');
  }
  var view = new DataView(raw.buffer, raw.byteOffset, raw.byteLength);
  var count = view.getUint32(8, true), cursor = 12, spans = [], decoded = Object.create(null);
  if (count > (raw.length - 12) / 12) { throw new Error('Invalid XZ archive count'); }
  for (var i = 0; i < count; i++) {
    if (cursor + 12 > raw.length) { throw new Error('Truncated XZ archive record'); }
    var nameLen = view.getUint16(cursor, true), reserved = view.getUint16(cursor + 2, true);
    var offset = view.getUint32(cursor + 4, true), length = view.getUint32(cursor + 8, true);
    cursor += 12;
    if (reserved || offset + length > raw.length || cursor + nameLen > raw.length) {
      throw new Error('Invalid XZ archive record');
    }
    var name = td.decode(raw.subarray(cursor, cursor + nameLen));
    cursor += nameLen;
    if (Object.prototype.hasOwnProperty.call(decoded, name)) { throw new Error('Duplicate XZ archive name'); }
    decoded[name] = raw.subarray(offset, offset + length);
    spans.push([offset, length]);
  }
  for (var s = 0; s < spans.length; s++) {
    if (spans[s][0] !== cursor) { throw new Error('Overlapping or noncontiguous XZ payload'); }
    cursor += spans[s][1];
  }
  if (cursor !== raw.length) { throw new Error('Trailing XZ archive bytes'); }
  return decoded;
};

globalThis.__minecraftXZRawDecode = async function (input, wasmInput) {
  input = input instanceof Uint8Array ? input : new Uint8Array(input);
  var td = new TextDecoder('utf-8', {fatal: true});
  var magic = input.length >= 16 ? td.decode(input.subarray(0, 8)) : '';
  if (magic !== 'MCXC001\0' && magic !== 'MCGC001\0' && magic !== 'MCDC001\0' && magic !== 'MCSC001\0') {
    throw new Error('Invalid compressed container header');
  }
  var header = new DataView(input.buffer, input.byteOffset, input.byteLength);
  var rawSize = header.getUint32(8, true), packedSize = header.getUint32(12, true);
  header = null;
  if (rawSize < 12 || packedSize !== input.length - 16 || rawSize + packedSize > 1073741824) {
    throw new Error('Invalid or oversized compressed container');
  }
  var raw;
  if (magic === 'MCSC001\0') {
    if (rawSize !== packedSize) { throw new Error('Stored container length mismatch'); }
    var storedView = input.subarray(16, 16 + rawSize);
    raw = (input.buffer.byteLength - rawSize > 65536) ? storedView.slice() : storedView;
    input = null;
  } else if (magic === 'MCGC001\0' || magic === 'MCDC001\0') {
    if (typeof DecompressionStream === 'undefined') { throw new Error('DecompressionStream unavailable'); }
    var dsFmt = magic === 'MCDC001\0' ? 'deflate-raw' : 'gzip';
    raw = new Uint8Array(rawSize);
    var srcOff = 16, srcEnd = 16 + packedSize, SL = 262144;
    var stream = new ReadableStream({pull: function (controller) {
      if (!input || srcOff >= srcEnd) { input = null; controller.close(); return; }
      var next = srcOff + SL;
      if (next > srcEnd) { next = srcEnd; }
      controller.enqueue(input.subarray(srcOff, next));
      srcOff = next;
      if (srcOff >= srcEnd) { input = null; controller.close(); }
    }});
    var reader = stream.pipeThrough(new DecompressionStream(dsFmt)).getReader();
    var written = 0;
    try {
      while (true) {
        var chunk = await reader.read();
        if (chunk.done) { break; }
        if (chunk.value.length > rawSize - written) { throw new Error('Decompressed output exceeds declared length'); }
        raw.set(chunk.value, written);
        written += chunk.value.length;
      }
      if (written !== rawSize) { throw new Error('Decompressed output shorter than declared length'); }
    } catch (error) {
      input = null;
      await reader.cancel(error).catch(function () {});
      throw error;
    }
    input = null;
  } else {
    var loaded = await WebAssembly.instantiate(wasmInput, {}), exports = (loaded.instance || loaded).exports;
    if (typeof exports._initialize === 'function') { exports._initialize(); }
    var pointer = exports.malloc(rawSize + packedSize) >>> 0;
    if (!pointer) { throw new Error('Cannot allocate XZ decoder buffer'); }
    new Uint8Array(exports.memory.buffer).set(input.subarray(16), pointer);
    input = null;
    var status = exports.decode(pointer, packedSize, pointer + packedSize, rawSize);
    if (status !== 1) { throw new Error('XZ payload is corrupt or unsupported, code ' + status); }
    // Copy out of WASM linear memory so retained slices never pin the 64+ MiB XZ decoder heap/dictionary.
    raw = new Uint8Array(exports.memory.buffer, pointer + packedSize, rawSize).slice();
    if (typeof exports.free === 'function') {
      try { exports.free(pointer); } catch (e) {}
    }
    loaded = null;
    exports = null;
  }
  return raw;
};

/* LEGACY_WSC01_START */
globalThis.__minecraftUnpackWsc01 = function (packed) {
  packed = packed instanceof Uint8Array ? packed : new Uint8Array(packed);
  if (packed.length < 28 || packed[0] !== 87 || packed[1] !== 83 || packed[2] !== 67 || packed[3] !== 48 || (packed[4] !== 49 && packed[4] !== 50) || packed[5] !== 0 || packed[6] !== 0 || packed[7] !== 0) {
    throw new Error('Invalid WSC01 header');
  }
  var isV2 = packed[4] === 50;
  var dv = new DataView(packed.buffer, packed.byteOffset, packed.byteLength);
  var preLen = dv.getUint32(8, true), postLen = dv.getUint32(12, true);
  var nfuncs = dv.getUint32(16, true), locLen = dv.getUint32(20, true), opsLen = dv.getUint32(24, true);
  var origOpsLen = opsLen, i32Len = 0, i64Len = 0, f32Len = 0, f64Len = 0, ggetLen = 0, gsetLen = 0, rfnLen = 0;
  var off = 28;
  if (isV2) {
    if (packed.length < 60) { throw new Error('Truncated WSC02 header'); }
    origOpsLen = dv.getUint32(28, true);
    i32Len = dv.getUint32(32, true); i64Len = dv.getUint32(36, true);
    f32Len = dv.getUint32(40, true); f64Len = dv.getUint32(44, true);
    ggetLen = dv.getUint32(48, true); gsetLen = dv.getUint32(52, true); rfnLen = dv.getUint32(56, true);
    off = 60;
  }
  if (off + preLen + postLen + locLen + opsLen + i32Len + i64Len + f32Len + f64Len + ggetLen + gsetLen + rfnLen !== packed.length) {
    throw new Error(isV2 ? 'Truncated WSC02 payload' : 'Truncated WSC01 payload');
  }
  var pre = packed.subarray(off, off + preLen); off += preLen;
  var post = packed.subarray(off, off + postLen); off += postLen;
  var locBuf = packed.subarray(off, off + locLen); off += locLen;
  var opsBuf = packed.subarray(off, off + opsLen); off += opsLen;
  var i32Buf = isV2 ? packed.subarray(off, off + i32Len) : null; off += i32Len;
  var i64Buf = isV2 ? packed.subarray(off, off + i64Len) : null; off += i64Len;
  var f32Buf = isV2 ? packed.subarray(off, off + f32Len) : null; off += f32Len;
  var f64Buf = isV2 ? packed.subarray(off, off + f64Len) : null; off += f64Len;
  var ggetBuf = isV2 ? packed.subarray(off, off + ggetLen) : null; off += ggetLen;
  var gsetBuf = isV2 ? packed.subarray(off, off + gsetLen) : null; off += gsetLen;
  var rfnBuf = isV2 ? packed.subarray(off, off + rfnLen) : null;
  var uVal = 0;
  function readUleb(b, i) {
    var v = 0, s = 0, c;
    do { c = b[i++]; v |= (c & 127) << s; s += 7; } while (c & 128);
    uVal = v >>> 0;
    return i;
  }
  function skipLeb(b, i) { while (b[i++] & 128) {} return i; }
  function skipRef(b, i) { var c = b[i]; return (c === 0x63 || c === 0x64) ? skipLeb(b, i + 1) : (i + 1); }
  function skipBT(b, i) {
    var c = b[i];
    if (c === 0x40) { return i + 1; }
    if (c === 0x63 || c === 0x64) { return skipLeb(b, i + 1); }
    if ((c >= 0x68 && c <= 0x73) || (c >= 0x7B && c <= 0x7F)) { return i + 1; }
    return skipLeb(b, i);
  }
  function skipFbImms(b, i, sub) {
    if (sub <= 1 || sub === 6 || sub === 7 || (sub >= 11 && sub <= 14) || sub === 16 || (sub >= 20 && sub <= 23)) {
      return skipLeb(b, i);
    }
    if ((sub >= 2 && sub <= 5) || (sub >= 8 && sub <= 10) || (sub >= 17 && sub <= 19)) {
      return skipLeb(b, skipLeb(b, i));
    }
    if (sub === 24 || sub === 25) {
      return skipLeb(b, skipLeb(b, skipLeb(b, i + 1)));
    }
    if (sub === 15 || (sub >= 26 && sub <= 31)) { return i; }
    throw new Error('WSC unknown 0xFB sub ' + sub);
  }
  function ulebLen(v) { var n = 1; while (v >= 128) { v >>>= 7; n++; } return n; }
  function putUleb(out, pos, v) { while (v >= 128) { out[pos++] = (v & 127) | 128; v >>>= 7; } out[pos++] = v; return pos; }

  var lStarts = new Int32Array(nfuncs), lEnds = new Int32Array(nfuncs);
  var lp = 0;
  for (var fi = 0; fi < nfuncs; fi++) {
    lStarts[fi] = lp;
    lp = readUleb(locBuf, lp);
    var nd = uVal;
    for (var di = 0; di < nd; di++) {
      lp = skipLeb(locBuf, lp);
      lp = skipRef(locBuf, lp);
    }
    lEnds[fi] = lp;
  }
  if (lp !== locLen) { throw new Error('WSC locals mismatch'); }

  var oStarts = new Int32Array(nfuncs), oEnds = new Int32Array(nfuncs);
  var srcOps = opsBuf;
  var p = 0;
  if (isV2) {
    // Opcode-kind LUT: 0=bare, 1=1-uleb, 2=compact-FB, 3=i32, 4=i64, 5=gget, 6=gset, 7=rfn, 8=f32, 9=f64,
    // 10=end(0x0B), 11=block/loop/if/try(depth++), 12=delegate(0x09), 13=br_table, 14=2-uleb, 15=select_t,
    // 16=memarg, 17=0xFB, 18=0xFC, 19=0xFD, 20=try_table(0x1F), 255=invalid
    var okind = new Uint8Array(256);
    okind.fill(255);
    var ki;
    for (ki = 0x45; ki <= 0xC4; ki++) { okind[ki] = 0; }
    okind[0x00] = okind[0x01] = okind[0x05] = okind[0x0A] = okind[0x0F] = okind[0x1A] = okind[0x1B] = okind[0x19] = okind[0xD1] = okind[0xD3] = okind[0xD4] = 0;
    okind[0x07] = okind[0x08] = okind[0x0C] = okind[0x0D] = okind[0x10] = okind[0x12] = okind[0x14] = okind[0x15] = okind[0x18] = okind[0x20] = okind[0x21] = okind[0x22] = okind[0x25] = okind[0x26] = okind[0x3F] = okind[0x40] = okind[0xD0] = okind[0xD5] = okind[0xD6] = 1;
    for (ki = 0xC5; ki <= 0xCF; ki++) { okind[ki] = 2; }
    for (ki = 0xD7; ki <= 0xEA; ki++) { okind[ki] = 2; }
    okind[0x41] = 3; okind[0x42] = 4; okind[0x23] = 5; okind[0x24] = 6; okind[0xD2] = 7;
    okind[0x43] = 8; okind[0x44] = 9; okind[0x0B] = 10;
    okind[0x02] = okind[0x03] = okind[0x04] = okind[0x06] = 11; okind[0x1F] = 20;
    okind[0x09] = 12; okind[0x0E] = 13; okind[0x11] = okind[0x13] = 14; okind[0x1C] = 15;
    for (ki = 0x28; ki <= 0x3E; ki++) { okind[ki] = 16; }
    okind[0xFB] = 17; okind[0xFC] = 18; okind[0xFD] = 19;

    var rawOps = new Uint8Array(origOpsLen);
    var rp = 0, pi32 = 0, pi64 = 0, pf32 = 0, pf64 = 0, pgget = 0, pgset = 0, prfn = 0;
    for (var fj2 = 0; fj2 < nfuncs; fj2++) {
      oStarts[fj2] = rp;
      var depth2 = 1;
      var runStart = p;
      while (p < opsLen) {
        var at = p;
        var op2 = opsBuf[p++];
        var kd = okind[op2];
        if (kd === 0) {
          // bare opcode
        } else if (kd === 1) {
          while (opsBuf[p++] & 128) {}
        } else if (kd === 2) {
          var sub2 = op2 <= 0xCF ? (op2 - 0xC5) : (op2 - 0xD7 + 11);
          while (runStart < at) { rawOps[rp++] = opsBuf[runStart++]; }
          rawOps[rp++] = 0xFB;
          rawOps[rp++] = sub2;
          runStart = p;
          p = skipFbImms(opsBuf, p, sub2);
        } else if (kd <= 7) {
          while (runStart < p) { rawOps[rp++] = opsBuf[runStart++]; }
          var sb, sp0;
          if (kd === 3) { sb = i32Buf; sp0 = pi32; do { rawOps[rp++] = sb[sp0]; } while (sb[sp0++] & 128); pi32 = sp0; }
          else if (kd === 4) { sb = i64Buf; sp0 = pi64; do { rawOps[rp++] = sb[sp0]; } while (sb[sp0++] & 128); pi64 = sp0; }
          else if (kd === 5) { sb = ggetBuf; sp0 = pgget; do { rawOps[rp++] = sb[sp0]; } while (sb[sp0++] & 128); pgget = sp0; }
          else if (kd === 6) { sb = gsetBuf; sp0 = pgset; do { rawOps[rp++] = sb[sp0]; } while (sb[sp0++] & 128); pgset = sp0; }
          else { sb = rfnBuf; sp0 = prfn; do { rawOps[rp++] = sb[sp0]; } while (sb[sp0++] & 128); prfn = sp0; }
        } else if (kd === 8) {
          while (runStart < p) { rawOps[rp++] = opsBuf[runStart++]; }
          rawOps[rp++] = f32Buf[pf32++]; rawOps[rp++] = f32Buf[pf32++];
          rawOps[rp++] = f32Buf[pf32++]; rawOps[rp++] = f32Buf[pf32++];
        } else if (kd === 9) {
          while (runStart < p) { rawOps[rp++] = opsBuf[runStart++]; }
          rawOps[rp++] = f64Buf[pf64++]; rawOps[rp++] = f64Buf[pf64++];
          rawOps[rp++] = f64Buf[pf64++]; rawOps[rp++] = f64Buf[pf64++];
          rawOps[rp++] = f64Buf[pf64++]; rawOps[rp++] = f64Buf[pf64++];
          rawOps[rp++] = f64Buf[pf64++]; rawOps[rp++] = f64Buf[pf64++];
        } else if (kd === 10) {
          if (--depth2 === 0) {
            while (runStart < p) { rawOps[rp++] = opsBuf[runStart++]; }
            break;
          }
        } else if (kd === 11) {
          depth2++;
          p = skipBT(opsBuf, p);
        } else if (kd === 20) {
          depth2++;
          p = skipBT(opsBuf, p);
          p = readUleb(opsBuf, p);
          var nc2 = uVal;
          for (var ci2 = 0; ci2 < nc2; ci2++) {
            var ck2 = opsBuf[p++];
            if (ck2 === 0 || ck2 === 1) { p = skipLeb(opsBuf, p); }
            p = skipLeb(opsBuf, p);
          }
        } else if (kd === 12) {
          p = skipLeb(opsBuf, p);
          if (--depth2 === 0) {
            while (runStart < p) { rawOps[rp++] = opsBuf[runStart++]; }
            break;
          }
        } else if (kd === 13) {
          p = readUleb(opsBuf, p);
          var nt2 = uVal + 1;
          for (var ti2 = 0; ti2 < nt2; ti2++) { p = skipLeb(opsBuf, p); }
        } else if (kd === 14) {
          p = skipLeb(opsBuf, skipLeb(opsBuf, p));
        } else if (kd === 15) {
          p = readUleb(opsBuf, p);
          var nst2 = uVal;
          for (var si2 = 0; si2 < nst2; si2++) { p = skipRef(opsBuf, p); }
        } else if (kd === 16) {
          p = readUleb(opsBuf, p);
          if (uVal & 0x40) { p = skipLeb(opsBuf, p); }
          p = skipLeb(opsBuf, p);
        } else if (kd === 17) {
          p = readUleb(opsBuf, p);
          p = skipFbImms(opsBuf, p, uVal);
        } else if (kd === 18) {
          p = readUleb(opsBuf, p);
          var fsub2 = uVal;
          if (fsub2 === 8 || fsub2 === 10 || fsub2 === 12 || fsub2 === 14) { p = skipLeb(opsBuf, skipLeb(opsBuf, p)); }
          else if (fsub2 === 9 || fsub2 === 11 || fsub2 === 13 || (fsub2 >= 15 && fsub2 <= 17)) { p = skipLeb(opsBuf, p); }
          else if (fsub2 > 7) { throw new Error('WSC02 unknown 0xFC sub ' + fsub2); }
        } else if (kd === 19) {
          p = readUleb(opsBuf, p);
          var ssub2 = uVal;
          if (ssub2 <= 11 || ssub2 === 92 || ssub2 === 93) {
            p = readUleb(opsBuf, p);
            if (uVal & 0x40) { p = skipLeb(opsBuf, p); }
            p = skipLeb(opsBuf, p);
          } else if (ssub2 === 12 || ssub2 === 13) {
            p += 16;
          } else if (ssub2 >= 21 && ssub2 <= 34) {
            p += 1;
          } else if (ssub2 >= 84 && ssub2 <= 91) {
            p = readUleb(opsBuf, p);
            if (uVal & 0x40) { p = skipLeb(opsBuf, p); }
            p = skipLeb(opsBuf, p) + 1;
          }
        } else {
          throw new Error('WSC02 unknown opcode ' + op2);
        }
      }
      if (depth2 !== 0) { throw new Error('WSC02 unclosed function ' + fj2); }
      oEnds[fj2] = rp;
    }
    if (p !== opsLen || rp !== origOpsLen || pi32 !== i32Len || pi64 !== i64Len || pf32 !== f32Len || pf64 !== f64Len || pgget !== ggetLen || pgset !== gsetLen || prfn !== rfnLen) {
      throw new Error('WSC02 stream mismatch');
    }
    srcOps = rawOps;
  } else {
    for (var fj = 0; fj < nfuncs; fj++) {
      oStarts[fj] = p;
      var depth = 1;
      while (p < opsLen) {
        var op = opsBuf[p++];
        if (op === 0x0B) {
          if (--depth === 0) { break; }
        } else if ((op >= 0x45 && op <= 0xC4) || op === 0x00 || op === 0x01 || op === 0x05 || op === 0x0A || op === 0x0F || op === 0x1A || op === 0x1B || op === 0x19 || op === 0xD1 || op === 0xD3 || op === 0xD4) {
          // 0 immediates
        } else if (op === 0x20 || op === 0x21 || op === 0x22 || op === 0x10 || op === 0x23 || op === 0x24 || op === 0x41 || op === 0x0C || op === 0x0D || op === 0xD0 || op === 0xD2 || op === 0x42 || op === 0x07 || op === 0x08 || op === 0x12 || op === 0x14 || op === 0x15 || op === 0x18 || op === 0x25 || op === 0x26 || op === 0x3F || op === 0x40 || op === 0xD5 || op === 0xD6) {
          p = skipLeb(opsBuf, p);
        } else if (op === 0xFB) {
          p = readUleb(opsBuf, p);
          p = skipFbImms(opsBuf, p, uVal);
        } else if (op === 0x02 || op === 0x03 || op === 0x04 || op === 0x06 || op === 0x1F) {
          depth++;
          p = skipBT(opsBuf, p);
          if (op === 0x1F) {
            p = readUleb(opsBuf, p);
            var nc = uVal;
            for (var ci = 0; ci < nc; ci++) {
              var ck = opsBuf[p++];
              if (ck === 0 || ck === 1) { p = skipLeb(opsBuf, p); }
              p = skipLeb(opsBuf, p);
            }
          }
        } else if (op === 0x09) {
          p = skipLeb(opsBuf, p);
          if (--depth === 0) { break; }
        } else if (op === 0x0E) {
          p = readUleb(opsBuf, p);
          var nt = uVal + 1;
          for (var ti = 0; ti < nt; ti++) { p = skipLeb(opsBuf, p); }
        } else if (op === 0x11 || op === 0x13) {
          p = skipLeb(opsBuf, skipLeb(opsBuf, p));
        } else if (op === 0x1C) {
          p = readUleb(opsBuf, p);
          var nst = uVal;
          for (var si = 0; si < nst; si++) { p = skipRef(opsBuf, p); }
        } else if (op >= 0x28 && op <= 0x3E) {
          p = readUleb(opsBuf, p);
          if (uVal & 0x40) { p = skipLeb(opsBuf, p); }
          p = skipLeb(opsBuf, p);
        } else if (op === 0x43) {
          p += 4;
        } else if (op === 0x44) {
          p += 8;
        } else if (op === 0xFC) {
          p = readUleb(opsBuf, p);
          var fsub = uVal;
          if (fsub === 8 || fsub === 10 || fsub === 12 || fsub === 14) { p = skipLeb(opsBuf, skipLeb(opsBuf, p)); }
          else if (fsub === 9 || fsub === 11 || fsub === 13 || (fsub >= 15 && fsub <= 17)) { p = skipLeb(opsBuf, p); }
          else if (fsub > 7) { throw new Error('WSC01 unknown 0xFC sub ' + fsub); }
        } else if (op === 0xFD) {
          p = readUleb(opsBuf, p);
          var ssub = uVal;
          if (ssub <= 11 || ssub === 92 || ssub === 93) {
            p = readUleb(opsBuf, p);
            if (uVal & 0x40) { p = skipLeb(opsBuf, p); }
            p = skipLeb(opsBuf, p);
          } else if (ssub === 12 || ssub === 13) {
            p += 16;
          } else if (ssub >= 21 && ssub <= 34) {
            p += 1;
          } else if (ssub >= 84 && ssub <= 91) {
            p = readUleb(opsBuf, p);
            if (uVal & 0x40) { p = skipLeb(opsBuf, p); }
            p = skipLeb(opsBuf, p) + 1;
          }
        } else {
          throw new Error('WSC01 unknown opcode ' + op);
        }
      }
      if (depth !== 0) { throw new Error('WSC01 unclosed function ' + fj); }
      oEnds[fj] = p;
    }
    if (p !== opsLen) { throw new Error('WSC01 ops mismatch'); }
  }

  var codeLen = ulebLen(nfuncs);
  for (var fk = 0; fk < nfuncs; fk++) {
    var bsz = (lEnds[fk] - lStarts[fk]) + (oEnds[fk] - oStarts[fk]);
    codeLen += ulebLen(bsz) + bsz;
  }
  var total = preLen + ulebLen(codeLen) + codeLen + postLen;
  var out = new Uint8Array(total);
  var wp = 0;
  out.set(pre, wp); wp += preLen;
  wp = putUleb(out, wp, codeLen);
  wp = putUleb(out, wp, nfuncs);
  for (var fm = 0; fm < nfuncs; fm++) {
    var ls = lStarts[fm], le = lEnds[fm], os = oStarts[fm], oe = oEnds[fm];
    wp = putUleb(out, wp, (le - ls) + (oe - os));
    out.set(locBuf.subarray(ls, le), wp); wp += (le - ls);
    out.set(srcOps.subarray(os, oe), wp); wp += (oe - os);
  }
  out.set(post, wp);
  return out;
};
/* LEGACY_WSC01_END */

globalThis.__minecraftMakePpmd7Decoder = function (wasmInst) {
  var ex = (wasmInst && wasmInst.instance ? wasmInst.instance : wasmInst).exports;
  if (!ex || typeof ex.ppmd7_decode !== 'function') {
    throw new Error('Loader WASM missing ppmd7_decode export');
  }
  if (typeof ex._initialize === 'function') {
    var initSet = globalThis.__minecraftPpmd7InitSet;
    if (!initSet) { initSet = new WeakSet(); globalThis.__minecraftPpmd7InitSet = initSet; }
    if (!initSet.has(ex)) { ex._initialize(); initSet.add(ex); }
  }
  var ioPtr = 0, ioCap = 0;
  var fn = function (src, outLen, order, memMb) {
    var inBytes = src instanceof Uint8Array ? src : new Uint8Array(src);
    var outN = Number(outLen);
    var ord = order == null ? 16 : (order | 0);
    var mmb = memMb == null ? 64 : (memMb | 0);
    if (!Number.isInteger(outN) || outN < 0 || outN > 0x7FFFFFFF) {
      throw new Error('Invalid PPMd7 outLen: ' + outLen);
    }
    if (ord < 2 || ord > 64) { throw new Error('Invalid PPMd7 order: ' + ord); }
    if (mmb < 1 || mmb > 128) { throw new Error('Invalid PPMd7 memMb: ' + mmb); }
    if (outN === 0) {
      if (inBytes.length !== 0) { throw new Error('PPMd7 trailing bytes on empty output'); }
      return new Uint8Array(0);
    }
    var need = inBytes.length + outN;
    if (need > 0x7FFFFFFF) { throw new Error('PPMd7 buffer too large'); }
    if (need > ioCap) {
      if (ioPtr && typeof ex.free === 'function') {
        ex.free(ioPtr);
        ioPtr = 0;
        ioCap = 0;
      }
      ioPtr = ex.malloc(need) >>> 0;
      if (!ioPtr) { throw new Error('Cannot allocate PPMd7 IO buffer'); }
      ioCap = need;
    }
    var inPtr = ioPtr, outPtr = ioPtr + inBytes.length;
    new Uint8Array(ex.memory.buffer, inPtr, inBytes.length).set(inBytes);
    var got = ex.ppmd7_decode(inPtr, inBytes.length, outPtr, outN, ord, (mmb << 20) >>> 0);
    if (got !== (outN | 0)) {
      throw new Error('PPMd7 decode failed, code ' + got);
    }
    return new Uint8Array(ex.memory.buffer, outPtr, outN).slice();
  };
  fn.dispose = function () {
    if (ioPtr && ex && typeof ex.free === 'function') {
      try { ex.free(ioPtr); } catch (e) {}
    }
    ioPtr = 0;
    ioCap = 0;
    ex = null;
  };
  return fn;
};

globalThis.__minecraftPpmd7Decode = async function (src, outLen, order, memMb, loaderInput) {
  var mod = await loaderInput;
  if (!(mod instanceof WebAssembly.Module)) {
    mod = await WebAssembly.compile(globalThis.__minecraftDecodeBase64(mod));
  }
  var inst = await WebAssembly.instantiate(mod, {});
  var dec = globalThis.__minecraftMakePpmd7Decoder(inst);
  try {
    return dec(src, outLen, order, memMb);
  } finally {
    if (dec.dispose) { dec.dispose(); }
    inst = null; mod = null;
  }
};

globalThis.__minecraftPpmd7DecodeBatch = async function (jobs, loaderInput) {
  if (!jobs || !jobs.length) { return []; }
  var mod = await loaderInput;
  if (!(mod instanceof WebAssembly.Module)) {
    mod = await WebAssembly.compile(globalThis.__minecraftDecodeBase64(mod));
  }
  var inst = await WebAssembly.instantiate(mod, {});
  var dec = globalThis.__minecraftMakePpmd7Decoder(inst);
  var out = new Array(jobs.length);
  // Decode largest IO buffers first so malloc(need) runs once instead of growing/fragmenting WASM linear memory.
  var order = new Array(jobs.length);
  for (var oi = 0; oi < jobs.length; oi++) { order[oi] = oi; }
  if (jobs.length > 1) {
    order.sort(function (a, b) {
      var ja = jobs[a], jb = jobs[b];
      var na = (ja.src ? ja.src.byteLength : 0) + (Number(ja.outLen) || 0);
      var nb = (jb.src ? jb.src.byteLength : 0) + (Number(jb.outLen) || 0);
      return nb - na;
    });
  }
  try {
    for (var i = 0; i < order.length; i++) {
      var idx = order[i];
      var j = jobs[idx];
      out[idx] = dec(j.src, j.outLen, j.order, j.memMb);
    }
  } finally {
    if (dec.dispose) { dec.dispose(); }
    inst = null; mod = null;
  }
  return out;
};

globalThis.__minecraftXZDecode = async function (input, wasmInput) {
  var raw = await globalThis.__minecraftXZRawDecode(input, wasmInput);
  var ents = globalThis.__minecraftArchiveUnpack(raw);
  if (ents && ents.wsc05 && !ents.wasm && globalThis.__minecraftUnpackWsc05) {
    var wsc5Copy = (raw.buffer.byteLength - ents.wsc05.byteLength <= 65536) ? ents.wsc05 : ents.wsc05.slice();
    ents = Object.create(null);
    raw = null;
    var pInst5 = await WebAssembly.instantiate(wasmInput, {});
    ents.wasm = globalThis.__minecraftUnpackWsc05(wsc5Copy, globalThis.__minecraftMakePpmd7Decoder(pInst5));
  } else if (ents && ents.wsc04 && !ents.wasm && globalThis.__minecraftUnpackWsc04) {
    var wsc4Copy = (raw.buffer.byteLength - ents.wsc04.byteLength <= 65536) ? ents.wsc04 : ents.wsc04.slice();
    ents = Object.create(null);
    raw = null;
    var pInst = await WebAssembly.instantiate(wasmInput, {});
    ents.wasm = globalThis.__minecraftUnpackWsc04(wsc4Copy, globalThis.__minecraftMakePpmd7Decoder(pInst));
  } else if (ents && ents.wsc03 && !ents.wasm && globalThis.__minecraftUnpackWsc03) {
    ents.wasm = globalThis.__minecraftUnpackWsc03(ents.wsc03);
  } else if (ents && ents.wsc01 && !ents.wasm) {
    ents.wasm = globalThis.__minecraftUnpackWsc01(ents.wsc01);
  }
  return ents;
};

globalThis.__minecraftArchivePack = function (entries) {
  var te = new TextEncoder();
  var names = Object.keys(entries);
  var hdrSize = 12, encodedNames = [], dataSize = 0;
  for (var i = 0; i < names.length; i++) {
    var nb = te.encode(names[i]);
    encodedNames.push(nb);
    hdrSize += 12 + nb.length;
    dataSize += entries[names[i]].byteLength;
  }
  var out = new Uint8Array(hdrSize + dataSize);
  out.set([77, 67, 88, 90, 48, 48, 49, 0], 0);
  var dv = new DataView(out.buffer);
  dv.setUint32(8, names.length, true);
  var hCur = 12, dCur = hdrSize;
  for (var j = 0; j < names.length; j++) {
    var nBytes = encodedNames[j], payload = entries[names[j]];
    dv.setUint16(hCur, nBytes.length, true);
    dv.setUint16(hCur + 2, 0, true);
    dv.setUint32(hCur + 4, dCur, true);
    dv.setUint32(hCur + 8, payload.byteLength, true);
    hCur += 12;
    out.set(nBytes, hCur); hCur += nBytes.length;
    out.set(payload, dCur); dCur += payload.byteLength;
  }
  return out;
};

globalThis.__minecraftPpmd7PackDecode = async function (input, loaderInput) {
  var buf = input instanceof Uint8Array ? input : new Uint8Array(input);
  var td = new TextDecoder('utf-8', { fatal: true });
  if (buf.length < 12 || td.decode(buf.subarray(0, 8)) !== 'PP7P01\0\0') {
    throw new Error('Invalid PP7P01 header');
  }
  var dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
  var count = dv.getUint32(8, true), pos = 12;
  var names = new Array(count), jobs = new Array(count);
  var seen = Object.create(null);
  for (var i = 0; i < count; i++) {
    if (pos + 12 > buf.length) { throw new Error('Truncated PP7P01 record header'); }
    var nlen = dv.getUint16(pos, true);
    var order = buf[pos + 2], memMb = buf[pos + 3];
    var rawLen = dv.getUint32(pos + 4, true), pLen = dv.getUint32(pos + 8, true);
    pos += 12;
    if (pos + nlen + pLen > buf.length) { throw new Error('Truncated PP7P01 record payload'); }
    var name = td.decode(buf.subarray(pos, pos + nlen));
    pos += nlen;
    if (seen[name]) { throw new Error('Duplicate PP7P01 entry name: ' + name); }
    seen[name] = 1;
    names[i] = name;
    jobs[i] = { src: buf.subarray(pos, pos + pLen), outLen: rawLen, order: order, memMb: memMb };
    pos += pLen;
  }
  if (pos !== buf.length) { throw new Error('Trailing PP7P01 bytes'); }
  var decodedList = await globalThis.__minecraftPpmd7DecodeBatch(jobs, loaderInput);
  var out = Object.create(null);
  for (var k = 0; k < count; k++) { out[names[k]] = decodedList[k]; }
  return out;
};

globalThis.__minecraftMergePpmdEntries = function (rest, ppmdEnts) {
  if (!rest || !ppmdEnts) { return rest; }
  var ks = Object.keys(ppmdEnts);
  for (var i = 0; i < ks.length; i++) {
    var k = ks[i];
    if (k === 'js_all' && ppmdEnts[k] && ppmdEnts[k].byteLength) {
      var jsMap = globalThis.__minecraftArchiveUnpack(ppmdEnts[k]);
      var jks = Object.keys(jsMap);
      for (var ji = 0; ji < jks.length; ji++) { rest[jks[ji]] = jsMap[jks[ji]]; }
    } else {
      rest[k] = ppmdEnts[k];
    }
  }
  if (rest.json_nl !== undefined && rest.assets_other !== undefined) {
    var jnl = rest.json_nl, oth = rest.assets_other;
    var merged = new Uint8Array(8 + jnl.byteLength + oth.byteLength);
    var dv = new DataView(merged.buffer);
    dv.setUint32(0, jnl.byteLength, true);
    dv.setUint32(4, oth.byteLength, true);
    merged.set(jnl, 8);
    merged.set(oth, 8 + jnl.byteLength);
    rest.assets_nonpng = merged;
    delete rest.json_nl;
    delete rest.assets_other;
  }
  return rest;
};

globalThis.__minecraftDecodePayloadInWorker = async function (el, explicitEnc, loaderInput, unpackContainerEntry) {
  var text, enc;
  if (typeof el === 'string') {
    text = el;
    enc = explicitEnc || 'b64';
  } else {
    if (!el) { throw new Error('Missing payload element'); }
    text = el.textContent || '';
    enc = explicitEnc || (el.getAttribute && el.getAttribute('data-enc')) || 'uutf4';
    try { el.textContent = ''; } catch (e0) {}
    if (el.parentNode) { el.parentNode.removeChild(el); }
  }
  var needsWasm = (enc === 'uutf4' || enc === 'xutf3' || !!unpackContainerEntry);
  var loaderMod = null;
  if (needsWasm && loaderInput) {
    loaderMod = await loaderInput;
    if (loaderMod && !(loaderMod instanceof WebAssembly.Module)) {
      var lb = globalThis.__minecraftDecodeBase64(loaderMod);
      if (lb && lb.byteLength >= 8 && lb[0] === 0 && lb[1] === 97 && lb[2] === 115 && lb[3] === 109) {
        loaderMod = (typeof WebAssembly === 'object' && typeof WebAssembly.compile === 'function')
          ? await WebAssembly.compile(lb).catch(function () { return lb; })
          : lb;
      } else {
        loaderMod = null;
      }
    }
  }
  async function runMain() {
    var bin;
    if (unpackContainerEntry && (enc === 'b64' || enc === 'base64') && globalThis.__minecraftStreamB64ContainerDecode) {
      var rawFast = await globalThis.__minecraftStreamB64ContainerDecode(text);
      if (rawFast) {
        text = null;
        var entsF = globalThis.__minecraftArchiveUnpack(rawFast);
        return entsF[unpackContainerEntry] || null;
      }
    }
    var tMain = text; text = null;
    var binP = globalThis.__minecraftPayloadDecodeAsync(tMain, enc, loaderMod);
    tMain = null;
    bin = await binP;
    if (!unpackContainerEntry) { return bin; }
    var rawP = globalThis.__minecraftXZRawDecode(bin, loaderMod);
    bin = null;
    var raw = await rawP;
    var ents = globalThis.__minecraftArchiveUnpack(raw);
    return ents[unpackContainerEntry] ? ents[unpackContainerEntry].slice() : null;
  }
  if (typeof Worker !== 'function' || typeof Blob !== 'function' || typeof URL === 'undefined' || typeof URL.createObjectURL !== 'function') {
    return runMain();
  }
  var parts = ['"use strict";'];
  var fns = [
    '__minecraftHTML85Decode', '__minecraftBase122Decode', '__minecraftXmlUtf8Decode',
    '__minecraftWin1252Decode', '__minecraftRangeUtf8Decode', '__minecraftUutfDecode',
    '__minecraftXutf2Decode', '__minecraftDecodeBase64', '__minecraftStreamB64ContainerDecode',
    '__minecraftUutf4WasmDecode', '__minecraftPayloadDecode', '__minecraftPayloadDecodeAsync',
    '__minecraftArchiveUnpack', '__minecraftXZRawDecode'
  ];
  for (var i = 0; i < fns.length; i++) {
    if (typeof globalThis[fns[i]] === 'function') {
      parts.push('globalThis.' + fns[i] + '=' + globalThis[fns[i]].toString() + ';');
    }
  }
  parts.push(
    'self.onmessage=async function(e){try{' +
    'var d=e.data;self.postMessage({started:true});' +
    'var out=null,handled=false;' +
    'if(d.entry&&(d.enc==="b64"||d.enc==="base64")&&globalThis.__minecraftStreamB64ContainerDecode){' +
    'var rf=await globalThis.__minecraftStreamB64ContainerDecode(d.text);' +
    'if(rf){d.text=null;handled=true;var ef=globalThis.__minecraftArchiveUnpack(rf);out=ef[d.entry]||null;}}' +
    'if(!handled){' +
    'var tW=d.text;d.text=null;' +
    'var binP=globalThis.__minecraftPayloadDecodeAsync(tW,d.enc,d.loader);tW=null;' +
    'var bin=await binP;' +
    'if(!d.entry){out=bin;}' +
    'else{var rawP=globalThis.__minecraftXZRawDecode(bin,d.loader);bin=null;var raw=await rawP;' +
    'var ents=globalThis.__minecraftArchiveUnpack(raw);var ent=ents[d.entry];' +
    'if(ent){var isM=(raw.buffer.byteLength-ent.byteLength<=65536);out=isM?ent:ent.slice();}}}' +
    'if(!out){self.postMessage({ok:true,buf:null});return;}' +
    'try{self.postMessage({ok:true,buf:out.buffer,byteOffset:out.byteOffset,byteLength:out.byteLength},[out.buffer]);}' +
    'catch(te){var cp=out.slice();self.postMessage({ok:true,buf:cp.buffer,byteOffset:0,byteLength:cp.byteLength},[cp.buffer]);}' +
    '}catch(err){self.postMessage({ok:false,error:String(err&&err.message||err)});}};'
  );
  var wUrl = null, w = null;
  try {
    wUrl = URL.createObjectURL(new Blob(parts, { type: 'text/javascript' }));
    w = new Worker(wUrl);
    return await new Promise(function (resolve, reject) {
      var settled = false, started = false;
      function cleanup() {
        try { if (w) { w.terminate(); } } catch (e) {}
        try { if (wUrl) { URL.revokeObjectURL(wUrl); } } catch (e) {}
      }
      w.onmessage = function (ev) {
        if (settled) { return; }
        var d = ev.data;
        if (d && d.started) { started = true; text = null; return; }
        settled = true; text = null; cleanup();
        if (d && d.ok) {
          resolve(d.buf ? new Uint8Array(d.buf, d.byteOffset || 0, d.byteLength) : null);
        } else {
          reject(new Error((d && d.error) || 'Payload worker failed'));
        }
      };
      w.onerror = function (ev) {
        if (settled) { return; }
        settled = true; cleanup();
        if (ev && ev.preventDefault) { ev.preventDefault(); }
        if (!started && text !== null) { runMain().then(resolve, reject); }
        else { reject(new Error('Payload worker crashed')); }
      };
      w.postMessage({ text: text, enc: enc, loader: loaderMod, entry: unpackContainerEntry || '' });
    });
  } catch (err) {
    try { if (w) { w.terminate(); } } catch (e) {}
    try { if (wUrl) { URL.revokeObjectURL(wUrl); } } catch (e) {}
    if (text !== null) { return runMain(); }
    throw err;
  }
};

// Start the native stream alongside the main archive. Keep bytes until the
// synchronous server/per-world source accessor or the mod loader needs text.
globalThis.__minecraftJvmScripts = async function (el) {
  var input = el.textContent;
  if (el.parentNode) { el.textContent = ''; el.parentNode.removeChild(el); }
  var raw = typeof input === 'string' ? await globalThis.__minecraftStreamB64ContainerDecode(input) : null;
  if (!raw) {
    raw = await globalThis.__minecraftXZRawDecode(typeof input === 'string'
      ? globalThis.__minecraftDecodeBase64(input) : input);
  }
  var scripts = globalThis.__minecraftArchiveUnpack(raw);
  if (!scripts.js_translator || !scripts.js_translator.length || !scripts.js_bridge || !scripts.js_bridge.length) {
    throw new Error('Incomplete JVM script archive');
  }
  return scripts;
};

globalThis.__minecraftParallelUnpack = function (wasmEl, restEl, loaderInput, onStage, ppmdEl) {
  function extract(el) {
    if (!el) { throw new Error('Missing offline payload element'); }
    var text = typeof el.text === 'string' ? el.text : (el.textContent || '');
    var enc = el.enc || (el.getAttribute && el.getAttribute('data-enc')) || 'h85';
    try { if (typeof el.text !== 'string') { el.textContent = ''; } } catch (e0) {}
    if (el.parentNode) { el.parentNode.removeChild(el); }
    return { text: text, enc: enc };
  }
  var wasmSpec = extract(wasmEl);
  var restSpec = extract(restEl);
  var ppmdSpec = ppmdEl ? extract(ppmdEl) : null;
  var loaderBytes = loaderInput ? globalThis.__minecraftDecodeBase64(loaderInput) : new Uint8Array(0);
  var hasLoaderWasm = loaderBytes.byteLength >= 8 && loaderBytes[0] === 0 && loaderBytes[1] === 97 && loaderBytes[2] === 115 && loaderBytes[3] === 109;
  var loaderReady = hasLoaderWasm
    ? ((typeof WebAssembly === 'object' && typeof WebAssembly.compile === 'function')
      ? WebAssembly.compile(loaderBytes).catch(function () { return loaderBytes; })
      : Promise.resolve(loaderBytes))
    : Promise.resolve(null);
  if (hasLoaderWasm) { globalThis.__minecraftLoaderModulePromise = loaderReady; }

  async function mainThreadOne(spec, kind) {
    var loaderMod = await loaderReady;
    var raw = null;
    if (kind !== 'ppmd' && (spec.enc === 'b64' || spec.enc === 'base64') && globalThis.__minecraftStreamB64ContainerDecode) {
      raw = await globalThis.__minecraftStreamB64ContainerDecode(spec.text);
      if (raw) { spec.text = null; }
    }
    var fromOwnedStream = !!raw;
    if (!raw) {
      var mText = spec.text; spec.text = null;
      var packedP = globalThis.__minecraftPayloadDecodeAsync(mText, spec.enc, loaderMod);
      mText = null;
      var packed = await packedP;
      if (kind === 'ppmd') {
        var pEntsP = globalThis.__minecraftPpmd7PackDecode(packed, loaderMod);
        packed = null;
        var pEnts = await pEntsP;
        return globalThis.__minecraftArchivePack(pEnts);
      }
      var rawP = globalThis.__minecraftXZRawDecode(packed, loaderMod);
      packed = null;
      raw = await rawP;
      fromOwnedStream = raw.byteOffset === 0 && raw.byteLength === raw.buffer.byteLength;
    }
    if (kind === 'wasm') {
      var entries = globalThis.__minecraftArchiveUnpack(raw);
      if (entries.wsc05 && globalThis.__minecraftUnpackWsc05) {
        var w5c = (raw.buffer.byteLength - entries.wsc05.byteLength <= 65536) ? entries.wsc05 : entries.wsc05.slice();
        entries = null; raw = null;
        var pInst5 = await WebAssembly.instantiate(loaderMod, {});
        var pDec5 = globalThis.__minecraftMakePpmd7Decoder(pInst5);
        try { return globalThis.__minecraftUnpackWsc05(w5c, pDec5); }
        finally { if (pDec5.dispose) { pDec5.dispose(); } w5c = null; pInst5 = null; }
      }
      if (entries.wsc04 && globalThis.__minecraftUnpackWsc04) {
        var w4c = (raw.buffer.byteLength - entries.wsc04.byteLength <= 65536) ? entries.wsc04 : entries.wsc04.slice();
        entries = null; raw = null;
        var pInst = await WebAssembly.instantiate(loaderMod, {});
        var pDec4 = globalThis.__minecraftMakePpmd7Decoder(pInst);
        try { return globalThis.__minecraftUnpackWsc04(w4c, pDec4); }
        finally { if (pDec4.dispose) { pDec4.dispose(); } w4c = null; pInst = null; }
      }
      if (entries.wsc03 && globalThis.__minecraftUnpackWsc03) { return globalThis.__minecraftUnpackWsc03(entries.wsc03); }
      if (entries.wsc01) { return globalThis.__minecraftUnpackWsc01(entries.wsc01); }
      if (!entries.wasm) { throw new Error('p-wasm archive missing wasm entry'); }
      return (raw.buffer.byteLength - entries.wasm.byteLength <= 65536) ? entries.wasm : entries.wasm.slice();
    }
    return fromOwnedStream ? raw : raw.slice();
  }

  function makeWorkerUrl() {
    if (typeof Worker !== 'function' || typeof Blob !== 'function' || typeof URL === 'undefined' || typeof URL.createObjectURL !== 'function') {
      return null;
    }
    var parts = ['"use strict";'];
    var fns = [
      '__minecraftHTML85Decode', '__minecraftBase122Decode', '__minecraftXmlUtf8Decode',
      '__minecraftWin1252Decode', '__minecraftRangeUtf8Decode', '__minecraftUutfDecode',
      '__minecraftXutf2Decode', '__minecraftDecodeBase64', '__minecraftStreamB64ContainerDecode',
      '__minecraftUutf4WasmDecode',
      '__minecraftMakePpmd7Decoder', '__minecraftPpmd7Decode', '__minecraftPpmd7DecodeBatch',
      '__minecraftPpmd7PackDecode', '__minecraftPayloadDecode', '__minecraftPayloadDecodeAsync',
      '__minecraftArchiveUnpack', '__minecraftArchivePack',
      '__minecraftUnpackWsc01', '__minecraftUnpackWsc03', '__minecraftUnpackWsc04', '__minecraftUnpackWsc05', '__minecraftXZRawDecode'
    ];
    for (var i = 0; i < fns.length; i++) {
      if (typeof globalThis[fns[i]] === 'function') {
        parts.push('globalThis.' + fns[i] + ' = ' + globalThis[fns[i]].toString() + ';');
      }
    }
    parts.push(
      'self.onmessage = async function (e) {',
      '  try {',
      '    var d = e.data;',
      '    self.postMessage({ started: true });',
      '    var copy, owned = false;',
      '    if (d.kind !== "ppmd" && (d.enc === "b64" || d.enc === "base64") && globalThis.__minecraftStreamB64ContainerDecode) {',
      '      var fastRaw = await globalThis.__minecraftStreamB64ContainerDecode(d.text);',
      '      if (fastRaw) {',
      '        d.text = null;',
      '        owned = true;',
      '        if (d.kind === "wasm") {',
      '          var fEnts = globalThis.__minecraftArchiveUnpack(fastRaw);',
      '          if (fEnts.wasm) { copy = fEnts.wasm; }',
      '          else if (fEnts.wsc05 && globalThis.__minecraftUnpackWsc05) { var fw5 = (fastRaw.buffer.byteLength - fEnts.wsc05.byteLength <= 65536) ? fEnts.wsc05 : fEnts.wsc05.slice(); fEnts = null; fastRaw = null; var fd5 = globalThis.__minecraftMakePpmd7Decoder(await WebAssembly.instantiate(d.loader, {})); try { copy = globalThis.__minecraftUnpackWsc05(fw5, fd5); } finally { if (fd5.dispose) { fd5.dispose(); } fw5 = null; } }',
      '          else if (fEnts.wsc04 && globalThis.__minecraftUnpackWsc04) { var fw4 = (fastRaw.buffer.byteLength - fEnts.wsc04.byteLength <= 65536) ? fEnts.wsc04 : fEnts.wsc04.slice(); fEnts = null; fastRaw = null; var fd4 = globalThis.__minecraftMakePpmd7Decoder(await WebAssembly.instantiate(d.loader, {})); try { copy = globalThis.__minecraftUnpackWsc04(fw4, fd4); } finally { if (fd4.dispose) { fd4.dispose(); } fw4 = null; } }',
      '          else if (fEnts.wsc03 && globalThis.__minecraftUnpackWsc03) { copy = globalThis.__minecraftUnpackWsc03(fEnts.wsc03); }',
      '          else if (fEnts.wsc01) { copy = globalThis.__minecraftUnpackWsc01(fEnts.wsc01); }',
      '          else { throw new Error("p-wasm archive missing wasm entry"); }',
      '        } else {',
      '          copy = fastRaw;',
      '        }',
      '      }',
      '    }',
      '    if (!copy) {',
      '      var wText = d.text; d.text = null;',
      '      var packedP = globalThis.__minecraftPayloadDecodeAsync(wText, d.enc, d.loader);',
      '      wText = null;',
      '      var packed = await packedP;',
      '      if (d.kind === "ppmd") {',
      '        var pEntsP = globalThis.__minecraftPpmd7PackDecode(packed, d.loader);',
      '        packed = null;',
      '        var pEnts = await pEntsP;',
      '        copy = globalThis.__minecraftArchivePack(pEnts);',
      '        pEnts = null;',
      '        owned = true;',
      '      } else {',
      '        var rawP = globalThis.__minecraftXZRawDecode(packed, d.loader);',
      '        packed = null;',
      '        var raw = await rawP;',
      '        var isOwn = (raw.byteOffset === 0 && raw.byteLength === raw.buffer.byteLength);',
      '        if (d.kind === "wasm") {',
      '          var entries = globalThis.__minecraftArchiveUnpack(raw);',
      '          if (entries.wsc05 && globalThis.__minecraftUnpackWsc05) {',
      '            var w5 = (raw.buffer.byteLength - entries.wsc05.byteLength <= 65536) ? entries.wsc05 : entries.wsc05.slice(); entries = null; raw = null;',
      '            var pInst5 = await WebAssembly.instantiate(d.loader, {});',
      '            var pDec5 = globalThis.__minecraftMakePpmd7Decoder(pInst5);',
      '            try { copy = globalThis.__minecraftUnpackWsc05(w5, pDec5); } finally { if (pDec5.dispose) { pDec5.dispose(); } w5 = null; pInst5 = null; }',
      '            owned = true;',
      '          } else if (entries.wsc04 && globalThis.__minecraftUnpackWsc04) {',
      '            var w4 = (raw.buffer.byteLength - entries.wsc04.byteLength <= 65536) ? entries.wsc04 : entries.wsc04.slice(); entries = null; raw = null;',
      '            var pInst = await WebAssembly.instantiate(d.loader, {});',
      '            var pDec4 = globalThis.__minecraftMakePpmd7Decoder(pInst);',
      '            try { copy = globalThis.__minecraftUnpackWsc04(w4, pDec4); } finally { if (pDec4.dispose) { pDec4.dispose(); } w4 = null; pInst = null; }',
      '            owned = true;',
      '          } else if (entries.wsc03 && globalThis.__minecraftUnpackWsc03) { copy = globalThis.__minecraftUnpackWsc03(entries.wsc03); owned = true; }',
      '          else if (entries.wsc01) { copy = globalThis.__minecraftUnpackWsc01(entries.wsc01); owned = true; }',
      '          else if (entries.wasm) { copy = (raw.buffer.byteLength - entries.wasm.byteLength <= 65536) ? entries.wasm : entries.wasm.slice(); owned = true; }',
      '          else { throw new Error("p-wasm archive missing wasm entry"); }',
      '        } else {',
      '          copy = isOwn ? raw : raw.slice();',
      '          owned = true;',
      '        }',
      '      }',
      '    }',
      '    if (owned && copy.byteOffset === 0 && copy.byteLength === copy.buffer.byteLength) {',
      '      self.postMessage({ ok: true, buf: copy.buffer }, [copy.buffer]);',
      '    } else if (owned) {',
      '      self.postMessage({ ok: true, buf: copy.buffer, byteOffset: copy.byteOffset, byteLength: copy.byteLength }, [copy.buffer]);',
      '    } else {',
      '      var c2 = copy.slice();',
      '      self.postMessage({ ok: true, buf: c2.buffer }, [c2.buffer]);',
      '    }',
      '  } catch (err) {',
      '    self.postMessage({ ok: false, error: (err && err.message) ? err.message : String(err) });',
      '  }',
      '};'
    );
    try {
      return URL.createObjectURL(new Blob([parts.join('\n')], { type: 'text/javascript' }));
    } catch (e) {
      return null;
    }
  }

  var workerUrl = makeWorkerUrl();
  function runWorker(spec, kind) {
    return loaderReady.then(function (loaderMod) {
      return new Promise(function (resolve, reject) {
        if (!workerUrl) {
          mainThreadOne(spec, kind).then(resolve, reject);
          return;
        }
        var w;
        try {
          w = new Worker(workerUrl);
        } catch (e) {
          mainThreadOne(spec, kind).then(resolve, reject);
          return;
        }
        var settled = false;
        var started = false;
        w.onmessage = function (e) {
          if (settled) { return; }
          var d = e.data;
          if (d && d.started) {
            started = true;
            spec.text = null;
            return;
          }
          settled = true;
          spec.text = null;
          try { w.terminate(); } catch (err) {}
          if (d && d.ok && d.buf) {
            resolve(d.byteLength != null ? new Uint8Array(d.buf, d.byteOffset || 0, d.byteLength) : new Uint8Array(d.buf));
          } else {
            reject(new Error((d && d.error) || ('Offline unpack worker failed (' + kind + ')')));
          }
        };
        w.onerror = function (e) {
          if (settled) { return; }
          settled = true;
          if (e && e.preventDefault) { e.preventDefault(); }
          try { w.terminate(); } catch (err) {}
          if (!started && spec.text !== null) {
            mainThreadOne(spec, kind).then(resolve, reject);
          } else {
            reject(new Error('Offline unpack worker crashed (' + kind + ')'));
          }
        };
        try {
          w.postMessage({ text: spec.text, enc: spec.enc, loader: loaderMod, kind: kind });
        } catch (e) {
          try {
            w.postMessage({ text: spec.text, enc: spec.enc, loader: loaderBytes, kind: kind });
          } catch (e2) {
            settled = true;
            try { w.terminate(); } catch (err) {}
            mainThreadOne(spec, kind).then(resolve, reject);
          }
        }
      });
    });
  }

  var wasmPromise, restPromise;
  function finishRest(rawRest, rawPpmd) {
    var rest = globalThis.__minecraftArchiveUnpack(rawRest);
    if (rawPpmd) {
      globalThis.__minecraftMergePpmdEntries(rest, globalThis.__minecraftArchiveUnpack(rawPpmd));
    }
    if (onStage) { onStage('rest', rest, rawRest, rawPpmd); }
    return { rest: rest, rawRest: rawRest, rawPpmd: rawPpmd };
  }
  if (workerUrl) {
    var navObj = typeof navigator !== 'undefined' ? navigator : null;
    var lowEndDevice = !!(navObj && (/\bCrOS\b/.test(navObj.userAgent || '') || (navObj.deviceMemory > 0 && navObj.deviceMemory <= 4) || (navObj.hardwareConcurrency > 0 && navObj.hardwareConcurrency <= 4)));
    wasmPromise = runWorker(wasmSpec, 'wasm').then(function (wasmBytes) {
      if (onStage) { onStage('wasm', wasmBytes); }
      return wasmBytes;
    });
    if (lowEndDevice) {
      // On <=4 GB / <=4 core / CrOS devices, run wasm first (so its decompressor worker exits and
      // WebAssembly.compile starts) before unpacking rest (and optional ppmd) sequentially to avoid
      // concurrent ~64+ MiB decompressor WASM heaps spiking cold-boot RAM.
      restPromise = wasmPromise.then(function () {
        return runWorker(restSpec, 'rest');
      }).then(function (rawRest) {
        if (!ppmdSpec) { return finishRest(rawRest, null); }
        return runWorker(ppmdSpec, 'ppmd').then(function (rawPpmd) {
          return finishRest(rawRest, rawPpmd);
        });
      });
    } else {
      var restOnlyP = runWorker(restSpec, 'rest');
      var ppmdOnlyP = ppmdSpec ? runWorker(ppmdSpec, 'ppmd') : Promise.resolve(null);
      restPromise = Promise.all([restOnlyP, ppmdOnlyP]).then(function (pair) {
        return finishRest(pair[0], pair[1]);
      });
    }
  } else {
    wasmPromise = mainThreadOne(wasmSpec, 'wasm').then(function (wasmBytes) {
      if (onStage) { onStage('wasm', wasmBytes); }
      return wasmBytes;
    });
    restPromise = wasmPromise.then(function () {
      return new Promise(function (r) { setTimeout(r, 0); });
    }).then(function () {
      return mainThreadOne(restSpec, 'rest');
    }).then(function (rawRest) {
      if (!ppmdSpec) { return finishRest(rawRest, null); }
      return mainThreadOne(ppmdSpec, 'ppmd').then(function (rawPpmd) {
        return finishRest(rawRest, rawPpmd);
      });
    });
  }

  var combined = Promise.all([wasmPromise, restPromise]).then(function (pair) {
    if (workerUrl) { try { URL.revokeObjectURL(workerUrl); } catch (e) {} }
    return { wasm: pair[0], rest: pair[1].rest, rawRest: pair[1].rawRest, rawPpmd: pair[1].rawPpmd };
  }, function (err) {
    if (workerUrl) { try { URL.revokeObjectURL(workerUrl); } catch (e) {} }
    throw err;
  });
  combined.wasmPromise = wasmPromise;
  combined.restPromise = restPromise;
  return combined;
};

/* SITE_ONLY_START */
globalThis.__minecraftSiteWsc04Unpack = async function (wscBytes, loaderInput, opts) {
  var packed = wscBytes instanceof Uint8Array ? wscBytes : new Uint8Array(wscBytes);
  var preserveInput = !!(opts && opts.preserveInput);
  var loaderBytes = loaderInput instanceof WebAssembly.Module ? null : globalThis.__minecraftDecodeBase64(loaderInput);
  var loaderMod = loaderInput instanceof WebAssembly.Module
    ? loaderInput
    : await WebAssembly.compile(loaderBytes);
  async function mainThreadFallback() {
    var rawP = globalThis.__minecraftXZRawDecode(packed, loaderMod);
    if (!preserveInput) { packed = null; }
    var raw = await rawP;
    var entries = globalThis.__minecraftArchiveUnpack(raw);
    if (entries.wsc05 && globalThis.__minecraftUnpackWsc05) {
      var sW5 = (raw.buffer.byteLength - entries.wsc05.byteLength <= 65536) ? entries.wsc05 : entries.wsc05.slice();
      entries = null; raw = null;
      var inst5 = await WebAssembly.instantiate(loaderMod, {});
      var dec5 = globalThis.__minecraftMakePpmd7Decoder(inst5);
      try { return globalThis.__minecraftUnpackWsc05(sW5, dec5); }
      finally { if (dec5.dispose) { dec5.dispose(); } sW5 = null; inst5 = null; }
    }
    if (entries.wsc04 && globalThis.__minecraftUnpackWsc04) {
      var sW4 = (raw.buffer.byteLength - entries.wsc04.byteLength <= 65536) ? entries.wsc04 : entries.wsc04.slice();
      entries = null; raw = null;
      var inst = await WebAssembly.instantiate(loaderMod, {});
      var dec4 = globalThis.__minecraftMakePpmd7Decoder(inst);
      try { return globalThis.__minecraftUnpackWsc04(sW4, dec4); }
      finally { if (dec4.dispose) { dec4.dispose(); } sW4 = null; inst = null; }
    }
    if (entries.wsc03 && globalThis.__minecraftUnpackWsc03) { return globalThis.__minecraftUnpackWsc03(entries.wsc03); }
    if (entries.wasm) { return (raw.buffer.byteLength - entries.wasm.byteLength <= 65536) ? entries.wasm : entries.wasm.slice(); }
    throw new Error('Site WSC container missing wsc05/wsc04/wasm entry');
  }
  if (typeof Worker !== 'function' || typeof Blob !== 'function' || typeof URL === 'undefined' || typeof URL.createObjectURL !== 'function') {
    return mainThreadFallback();
  }
  var parts = ['"use strict";'];
  var fns = [
    '__minecraftDecodeBase64', '__minecraftMakePpmd7Decoder', '__minecraftArchiveUnpack',
    '__minecraftXZRawDecode', '__minecraftUnpackWsc03', '__minecraftUnpackWsc04', '__minecraftUnpackWsc05'
  ];
  for (var i = 0; i < fns.length; i++) {
    if (typeof globalThis[fns[i]] === 'function') {
      parts.push('globalThis.' + fns[i] + '=' + globalThis[fns[i]].toString() + ';');
    }
  }
  parts.push(
    'var _loader=null;' +
    'self.onmessage=async function(e){try{' +
    'var d=e.data;' +
    'if(d&&d.init){_loader=d.loader;self.postMessage({ready:true});return;}' +
    'var p=new Uint8Array(d.buf);d.buf=null;' +
    'var loader=d.loader||_loader;' +
    'var rawP=globalThis.__minecraftXZRawDecode(p,loader);p=null;' +
    'var raw=await rawP;' +
    'var ents=globalThis.__minecraftArchiveUnpack(raw);' +
    'var out;' +
    'if(ents.wsc05&&globalThis.__minecraftUnpackWsc05){' +
    'var sw5=(raw.buffer.byteLength-ents.wsc05.byteLength<=65536)?ents.wsc05:ents.wsc05.slice();ents=null;raw=null;' +
    'var inst5=await WebAssembly.instantiate(loader,{});' +
    'var dec5=globalThis.__minecraftMakePpmd7Decoder(inst5);' +
    'try{out=globalThis.__minecraftUnpackWsc05(sw5,dec5);}finally{if(dec5.dispose){dec5.dispose();}sw5=null;inst5=null;}' +
    '}else if(ents.wsc04&&globalThis.__minecraftUnpackWsc04){' +
    'var sw4=(raw.buffer.byteLength-ents.wsc04.byteLength<=65536)?ents.wsc04:ents.wsc04.slice();ents=null;raw=null;' +
    'var inst=await WebAssembly.instantiate(loader,{});' +
    'var dec4=globalThis.__minecraftMakePpmd7Decoder(inst);' +
    'try{out=globalThis.__minecraftUnpackWsc04(sw4,dec4);}finally{if(dec4.dispose){dec4.dispose();}sw4=null;inst=null;}' +
    '}else if(ents.wsc03&&globalThis.__minecraftUnpackWsc03){out=globalThis.__minecraftUnpackWsc03(ents.wsc03);ents=null;raw=null;}' +
    'else if(ents.wasm){out=(raw.buffer.byteLength-ents.wasm.byteLength<=65536)?ents.wasm:ents.wasm.slice();ents=null;raw=null;}' +
    'else{throw new Error("Site WSC container missing entry");}' +
    '_loader=null;' +
    'if(out.byteOffset===0&&out.byteLength===out.buffer.byteLength){self.postMessage({ok:true,buf:out.buffer},[out.buffer]);}' +
    'else{self.postMessage({ok:true,buf:out.buffer,byteOffset:out.byteOffset,byteLength:out.byteLength},[out.buffer]);}' +
    '}catch(err){_loader=null;self.postMessage({ok:false,error:String(err&&(err.stack||err.message)||err)});}};'
  );
  var wUrl = null, w = null;
  var transferred = false;
  try {
    wUrl = URL.createObjectURL(new Blob(parts, { type: 'text/javascript' }));
    w = new Worker(wUrl);
    return await new Promise(function (resolve, reject) {
      var settled = false;
      function cleanup() {
        try { if (w) { w.terminate(); } } catch (e) {}
        try { if (wUrl) { URL.revokeObjectURL(wUrl); } } catch (e) {}
      }
      w.onmessage = function (e) {
        if (settled) { return; }
        var d = e.data;
        if (d && d.ready) {
          var isSab = typeof SharedArrayBuffer !== 'undefined' && packed && packed.buffer instanceof SharedArrayBuffer;
          var canTransfer = !preserveInput && !isSab && packed && packed.byteOffset === 0 && packed.byteLength === packed.buffer.byteLength;
          var sendBuf;
          if (canTransfer) {
            sendBuf = packed.buffer;
            transferred = true;
          } else {
            sendBuf = packed.slice().buffer;
          }
          try {
            w.postMessage({ buf: sendBuf }, [sendBuf]);
            if (canTransfer) { packed = null; }
          } catch (postErr2) {
            settled = true; cleanup();
            if (!canTransfer || (packed && packed.byteLength > 0)) {
              mainThreadFallback().then(resolve, reject);
            } else {
              reject(postErr2);
            }
          }
          return;
        }
        settled = true; cleanup();
        if (d && d.ok && d.buf) {
          resolve(d.byteLength != null ? new Uint8Array(d.buf, d.byteOffset || 0, d.byteLength) : new Uint8Array(d.buf));
        } else {
          reject(new Error((d && d.error) || 'Site WSC04 worker failed'));
        }
      };
      w.onerror = function (e) {
        if (settled) { return; }
        settled = true; cleanup();
        if (e && e.preventDefault) { e.preventDefault(); }
        if (!transferred && packed && packed.byteLength > 0) {
          mainThreadFallback().then(resolve, reject);
        } else {
          reject(new Error('Site WSC04 worker crashed'));
        }
      };
      try {
        w.postMessage({ init: true, loader: loaderMod });
      } catch (postErr) {
        settled = true; cleanup();
        mainThreadFallback().then(resolve, reject);
      }
    });
  } catch (err) {
    try { if (w) { w.terminate(); } } catch (e) {}
    try { if (wUrl) { URL.revokeObjectURL(wUrl); } } catch (e) {}
    if (!transferred && packed && packed.byteLength > 0) { return mainThreadFallback(); }
    throw err;
  }
};
/* SITE_ONLY_END */
