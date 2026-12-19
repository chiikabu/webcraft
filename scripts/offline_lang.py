#!/usr/bin/env python3
# minecraft-web by chiikabu (https://github.com/chiikabu)
"""Compact key-deduplicated offline language packer (LNGD01) and ES5 runtime decoder."""

from __future__ import annotations

import json
import lzma
import struct
import zlib

MAGIC = b"LNGD01"
CONTAINER_STORED = b"MCSC001\x00"
CONTAINER_DEFLATE = b"MCDC001\x00"
CONTAINER_XZ = b"MCXC001\x00"

# Curated popular non-English-majority languages for offline builds (18 + base en_us = 19 total).
# Excludes joke/conlang/archaic packs, English localized variants, and languages of majority-English-speaking countries.
OFFLINE_POPULAR_LANGUAGES = frozenset({
    "ar_sa",
    "es_es",
    "es_mx",
    "fr_fr",
    "hi_in",
    "id_id",
    "it_it",
    "ja_jp",
    "ko_kr",
    "pl_pl",
    "pt_br",
    "ru_ru",
    "th_th",
    "tr_tr",
    "uk_ua",
    "vi_vn",
    "zh_cn",
    "zh_tw",
})


def _uleb_encode(n: int) -> bytes:
    if n < 0:
        raise ValueError("negative varint: %d" % n)
    out = bytearray()
    while n >= 0x80:
        out.append((n & 0x7F) | 0x80)
        n >>= 7
    out.append(n)
    return bytes(out)


def _uleb_decode(buf: bytes | bytearray | memoryview, pos: int) -> tuple[int, int]:
    val = 0
    shift = 0
    length = len(buf)
    while True:
        if pos >= length:
            raise ValueError("truncated varint")
        b = buf[pos]
        pos += 1
        val |= (b & 0x7F) << shift
        if not (b & 0x80):
            return val, pos
        shift += 7
        if shift > 35:
            raise ValueError("varint overflow")


def _parse_lang_json(raw: bytes, label: str) -> dict[str, str]:
    obj = json.loads(raw.decode("utf-8"))
    if not isinstance(obj, dict):
        raise ValueError("language %s must be a JSON object" % label)
    out: dict[str, str] = {}
    for k, v in obj.items():
        if not isinstance(k, str) or not isinstance(v, str):
            raise ValueError("language %s contains non-string entry for key %r" % (label, k))
        out[k] = v
    return out


def pack_langs_d01(lang_blobs: dict[str, bytes], en_us_bytes: bytes | None = None) -> bytes:
    """Pack multiple language JSONs into a self-contained LNGD01 binary.

    Stores the deduplicated key table (en_us keys + extra keys) and en_us values once.
    Each language record stores only delta-encoded missing indices, delta-encoded
    same-as-en_us indices, and raw UTF-8 strings for overridden keys.
    """
    parsed: dict[str, dict[str, str]] = {}
    for code in sorted(lang_blobs):
        parsed[code] = _parse_lang_json(lang_blobs[code], code)

    en_obj = _parse_lang_json(en_us_bytes, "en_us") if en_us_bytes else {}
    en_keys = sorted(en_obj.keys())
    en_key_set = set(en_keys)
    extra_keys = sorted({k for obj in parsed.values() for k in obj if k not in en_key_set})
    all_keys = en_keys + extra_keys
    n_en = len(en_keys)
    n_extra = len(extra_keys)
    n_langs = len(parsed)

    body = bytearray()
    for k in all_keys:
        kb = k.encode("utf-8")
        body += _uleb_encode(len(kb))
        body += kb

    en_vals = [en_obj[k] for k in en_keys]
    for v in en_vals:
        vb = v.encode("utf-8")
        body += _uleb_encode(len(vb))
        body += vb

    header_len = 6 + 16
    dir_entries: list[tuple[str, int, int]] = []
    for code in sorted(parsed):
        obj = parsed[code]
        miss: list[int] = []
        same: list[int] = []
        vals = bytearray()
        for i, k in enumerate(all_keys):
            v = obj.get(k)
            if v is None:
                miss.append(i)
            elif i < n_en and v == en_vals[i]:
                same.append(i)
            else:
                vb = v.encode("utf-8")
                vals += _uleb_encode(len(vb))
                vals += vb
        rec_off = header_len + len(body)
        body += _uleb_encode(len(miss))
        prev = 0
        for idx in miss:
            body += _uleb_encode(idx - prev)
            prev = idx + 1
        body += _uleb_encode(len(same))
        prev = 0
        for idx in same:
            body += _uleb_encode(idx - prev)
            prev = idx + 1
        body += vals
        rec_len = (header_len + len(body)) - rec_off
        dir_entries.append((code, rec_off, rec_len))

    dir_off = header_len + len(body)
    for code, rec_off, rec_len in dir_entries:
        cb = code.encode("utf-8")
        body += _uleb_encode(len(cb))
        body += cb
        body += struct.pack("<II", rec_off, rec_len)

    header = MAGIC + struct.pack("<IIII", n_en, n_extra, n_langs, dir_off)
    return header + bytes(body)


def _read_d01_header(buf: bytes | bytearray | memoryview):
    if len(buf) < 22 or bytes(buf[:6]) != MAGIC:
        raise ValueError("invalid LNGD01 header")
    n_en, n_extra, n_langs, dir_off = struct.unpack_from("<IIII", buf, 6)
    if dir_off > len(buf):
        raise ValueError("invalid LNGD01 directory offset")
    pos = 22
    n_keys = n_en + n_extra
    keys: list[str] = []
    for _ in range(n_keys):
        ln, pos = _uleb_decode(buf, pos)
        keys.append(bytes(buf[pos:pos + ln]).decode("utf-8"))
        pos += ln
    en_vals: list[str] = []
    for _ in range(n_en):
        ln, pos = _uleb_decode(buf, pos)
        en_vals.append(bytes(buf[pos:pos + ln]).decode("utf-8"))
        pos += ln
    dpos = dir_off
    directory: dict[str, tuple[int, int]] = {}
    for _ in range(n_langs):
        cln, dpos = _uleb_decode(buf, dpos)
        code = bytes(buf[dpos:dpos + cln]).decode("utf-8")
        dpos += cln
        if dpos + 8 > len(buf):
            raise ValueError("truncated LNGD01 directory entry")
        rec_off, rec_len = struct.unpack_from("<II", buf, dpos)
        dpos += 8
        if rec_off + rec_len > len(buf):
            raise ValueError("LNGD01 record out of bounds for %s" % code)
        directory[code] = (rec_off, rec_len)
    return keys, en_vals, directory


def _decode_d01_record(buf: bytes | bytearray | memoryview, keys: list[str], en_vals: list[str],
                       rec_off: int, rec_len: int) -> dict[str, str]:
    n_keys = len(keys)
    n_en = len(en_vals)
    pos = rec_off
    end = rec_off + rec_len
    flags = bytearray(n_keys)  # 0 = override, 1 = missing, 2 = same as en_us

    n_miss, pos = _uleb_decode(buf, pos)
    prev = 0
    for _ in range(n_miss):
        delta, pos = _uleb_decode(buf, pos)
        idx = prev + delta
        if idx >= n_keys:
            raise ValueError("LNGD01 missing index out of range")
        flags[idx] = 1
        prev = idx + 1

    n_same, pos = _uleb_decode(buf, pos)
    prev = 0
    for _ in range(n_same):
        delta, pos = _uleb_decode(buf, pos)
        idx = prev + delta
        if idx >= n_en:
            raise ValueError("LNGD01 same-as-en index out of range")
        flags[idx] = 2
        prev = idx + 1

    out: dict[str, str] = {}
    for i in range(n_keys):
        fl = flags[i]
        if fl == 1:
            continue
        if fl == 2:
            out[keys[i]] = en_vals[i]
        else:
            ln, pos = _uleb_decode(buf, pos)
            if pos + ln > end:
                raise ValueError("truncated LNGD01 value")
            out[keys[i]] = bytes(buf[pos:pos + ln]).decode("utf-8")
            pos += ln
    if pos != end:
        raise ValueError("trailing bytes in LNGD01 record (%d != %d)" % (pos, end))
    return out


def unpack_langs_d01(buf: bytes) -> dict[str, dict[str, str]]:
    """Decode every language stored in an LNGD01 binary."""
    keys, en_vals, directory = _read_d01_header(buf)
    return {
        code: _decode_d01_record(buf, keys, en_vals, off, ln)
        for code, (off, ln) in sorted(directory.items())
    }


def decode_lang_d01(buf: bytes, code: str) -> dict[str, str] | None:
    """Decode a single language from an LNGD01 binary."""
    keys, en_vals, directory = _read_d01_header(buf)
    span = directory.get(code)
    if span is None:
        return None
    return _decode_d01_record(buf, keys, en_vals, span[0], span[1])


def pack_langs_container(lang_blobs: dict[str, bytes], en_us_bytes: bytes | None = None,
                         *, compression: str = "deflate-raw", preset: int = 6,
                         extreme: bool = False, deflate_level: int = 9) -> bytes:
    """Pack lang_blobs into an LNGD01 container (MCDC001 deflate-raw, MCXC001 xz, or MCSC001 stored)."""
    raw = pack_langs_d01(lang_blobs, en_us_bytes)
    if compression == "xz":
        dict_size = min(32 * 1024 * 1024, 1 << max(16, (max(1, len(raw)) - 1).bit_length()))
        xz_preset = preset | (lzma.PRESET_EXTREME if extreme else 0)
        packed = lzma.compress(
            raw,
            format=lzma.FORMAT_XZ,
            check=lzma.CHECK_CRC32,
            filters=[{"id": lzma.FILTER_LZMA2, "preset": xz_preset, "dict_size": dict_size}],
        )
        header = CONTAINER_XZ
    elif compression == "deflate-raw":
        comp = zlib.compressobj(deflate_level, zlib.DEFLATED, -15)
        packed = comp.compress(raw) + comp.flush()
        header = CONTAINER_DEFLATE
    elif compression == "stored":
        packed = raw
        header = CONTAINER_STORED
    else:
        raise ValueError("unsupported lang container compression: %r" % (compression,))
    return header + struct.pack("<II", len(raw), len(packed)) + packed


def unpack_langs_container(buf: bytes) -> bytes:
    """Unwrap an MCDC001 / MCXC001 / MCSC001 LNGD01 container back to raw LNGD01 bytes."""
    if len(buf) < 16:
        raise ValueError("truncated lang container")
    magic = buf[:8]
    raw_len, packed_len = struct.unpack_from("<II", buf, 8)
    payload = buf[16:]
    if len(payload) != packed_len:
        raise ValueError("lang container length mismatch (%d != %d)" % (len(payload), packed_len))
    if magic == CONTAINER_STORED:
        out = payload
    elif magic == CONTAINER_DEFLATE:
        out = zlib.decompress(payload, -15)
    elif magic == CONTAINER_XZ:
        out = lzma.decompress(payload, format=lzma.FORMAT_XZ)
    else:
        raise ValueError("unknown lang container magic: %r" % (magic,))
    if len(out) != raw_len:
        raise ValueError("lang container raw length mismatch (%d != %d)" % (len(out), raw_len))
    return out


# Strict ES5 runtime decoder: synchronous RFC 1951 raw-inflate + LNGD01 single-language decoder.
# Never uses const/let/=>/template literals/.innerHTML/</script/<!--/]]>.
LANG_D01_JS_DECODER = r"""
function inflateRawSync(src, expectedLen) {
	var pos = 0, bitBuf = 0, bitCnt = 0, srcLen = src.length;
	var out = new Uint8Array(expectedLen > 0 ? expectedLen : 65536);
	var outPos = 0;
	var LBASE = [3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258];
	var LEXTRA = [0,0,0,0,0,0,0,0,1,1,1,1,2,2,2,2,3,3,3,3,4,4,4,4,5,5,5,5,0];
	var DBASE = [1,2,3,4,5,7,9,13,17,25,33,49,65,97,129,193,257,385,513,769,1025,1537,2049,3073,4097,6145,8193,12289,16385,24577];
	var DEXTRA = [0,0,0,0,1,1,2,2,3,3,4,4,5,5,6,6,7,7,8,8,9,9,10,10,11,11,12,12,13,13];
	var CLORD = [16,17,18,0,8,7,9,6,10,5,11,4,12,3,13,2,14,1,15];
	function grow(need) {
		if (outPos + need <= out.length) { return; }
		var nLen = out.length * 2;
		while (nLen < outPos + need) { nLen *= 2; }
		var next = new Uint8Array(nLen);
		next.set(out.subarray(0, outPos));
		out = next;
	}
	function bits(n) {
		while (bitCnt < n) {
			if (pos >= srcLen) { throw new Error("inflate: unexpected EOF"); }
			bitBuf |= src[pos++] << bitCnt;
			bitCnt += 8;
		}
		var v = bitBuf & ((1 << n) - 1);
		bitBuf >>>= n;
		bitCnt -= n;
		return v;
	}
	function buildTree(lens, num) {
		var maxBits = 0, i;
		var counts = new Int32Array(16);
		for (i = 0; i < num; i++) {
			var l = lens[i];
			if (l > 0) { counts[l]++; if (l > maxBits) { maxBits = l; } }
		}
		if (maxBits === 0) { return { tbl: new Int32Array(1), maxBits: 0 }; }
		var nextCode = new Int32Array(16), code = 0;
		for (i = 1; i <= maxBits; i++) {
			code = (code + counts[i - 1]) << 1;
			nextCode[i] = code;
		}
		var size = 1 << maxBits;
		var tbl = new Int32Array(size);
		for (i = 0; i < size; i++) { tbl[i] = -1; }
		for (i = 0; i < num; i++) {
			var bl = lens[i];
			if (bl === 0) { continue; }
			var c = nextCode[bl]++;
			var rev = 0, b;
			for (b = 0; b < bl; b++) { rev = (rev << 1) | (c & 1); c >>>= 1; }
			var entry = (i << 5) | bl;
			var step = 1 << bl;
			for (var idx = rev; idx < size; idx += step) { tbl[idx] = entry; }
		}
		return { tbl: tbl, maxBits: maxBits };
	}
	function readSym(tree) {
		var mb = tree.maxBits;
		while (bitCnt < mb && pos < srcLen) {
			bitBuf |= src[pos++] << bitCnt;
			bitCnt += 8;
		}
		var entry = tree.tbl[bitBuf & ((1 << mb) - 1)];
		if (entry < 0) { throw new Error("inflate: bad huffman code"); }
		var bl = entry & 31;
		if (bl > bitCnt) { throw new Error("inflate: unexpected EOF"); }
		bitBuf >>>= bl;
		bitCnt -= bl;
		return entry >>> 5;
	}
	var fixedLit = null, fixedDist = null;
	function initFixed() {
		if (fixedLit) { return; }
		var ll = new Uint8Array(288), i;
		for (i = 0; i <= 143; i++) { ll[i] = 8; }
		for (i = 144; i <= 255; i++) { ll[i] = 9; }
		for (i = 256; i <= 279; i++) { ll[i] = 7; }
		for (i = 280; i <= 287; i++) { ll[i] = 8; }
		fixedLit = buildTree(ll, 288);
		var dl = new Uint8Array(32);
		for (i = 0; i < 32; i++) { dl[i] = 5; }
		fixedDist = buildTree(dl, 32);
	}
	var bfinal = 0;
	while (!bfinal) {
		bfinal = bits(1);
		var btype = bits(2);
		if (btype === 0) {
			bitBuf = 0; bitCnt = 0;
			if (pos + 4 > srcLen) { throw new Error("inflate: truncated stored block"); }
			var slen = src[pos] | (src[pos + 1] << 8);
			var nlen = src[pos + 2] | (src[pos + 3] << 8);
			pos += 4;
			if (((slen ^ nlen) & 65535) !== 65535) { throw new Error("inflate: bad stored len"); }
			if (pos + slen > srcLen) { throw new Error("inflate: truncated stored data"); }
			grow(slen);
			out.set(src.subarray(pos, pos + slen), outPos);
			pos += slen;
			outPos += slen;
		} else {
			var litTree, distTree;
			if (btype === 1) {
				initFixed();
				litTree = fixedLit;
				distTree = fixedDist;
			} else if (btype === 2) {
				var hlit = bits(5) + 257;
				var hdist = bits(5) + 1;
				var hclen = bits(4) + 4;
				var clens = new Uint8Array(19);
				var ci;
				for (ci = 0; ci < hclen; ci++) { clens[CLORD[ci]] = bits(3); }
				var clTree = buildTree(clens, 19);
				var total = hlit + hdist;
				var lens = new Uint8Array(total);
				var li = 0;
				while (li < total) {
					var s = readSym(clTree);
					if (s < 16) {
						lens[li++] = s;
					} else if (s === 16) {
						var rep = bits(2) + 3;
						var prevL = li > 0 ? lens[li - 1] : 0;
						while (rep-- > 0 && li < total) { lens[li++] = prevL; }
					} else if (s === 17) {
						var rep0 = bits(3) + 3;
						while (rep0-- > 0 && li < total) { lens[li++] = 0; }
					} else {
						var rep1 = bits(7) + 11;
						while (rep1-- > 0 && li < total) { lens[li++] = 0; }
					}
				}
				litTree = buildTree(lens, hlit);
				distTree = buildTree(lens.subarray(hlit, total), hdist);
			} else {
				throw new Error("inflate: invalid block type");
			}
			while (true) {
				var sym = readSym(litTree);
				if (sym < 256) {
					grow(1);
					out[outPos++] = sym;
				} else if (sym === 256) {
					break;
				} else {
					var lIdx = sym - 257;
					var length = LBASE[lIdx] + (LEXTRA[lIdx] ? bits(LEXTRA[lIdx]) : 0);
					var dSym = readSym(distTree);
					var dist = DBASE[dSym] + (DEXTRA[dSym] ? bits(DEXTRA[dSym]) : 0);
					if (dist > outPos) { throw new Error("inflate: bad distance"); }
					grow(length);
					for (var m = 0; m < length; m++) {
						out[outPos] = out[outPos - dist];
						outPos++;
					}
				}
			}
		}
	}
	return outPos === out.length ? out : out.subarray(0, outPos);
}

function createLangD01Reader(raw) {
	var td = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true });
	var te = new TextEncoder();
	if (!raw || raw.length < 22 || td.decode(raw.subarray(0, 6)) !== "LNGD01") {
		throw new Error("Invalid LNGD01 header");
	}
	var dv = new DataView(raw.buffer, raw.byteOffset, raw.byteLength);
	var nEn = dv.getUint32(6, true);
	var nExtra = dv.getUint32(10, true);
	var nLangs = dv.getUint32(14, true);
	var dirOff = dv.getUint32(18, true);
	var nKeys = nEn + nExtra;
	var pos = 22, rLen = raw.length;
	function uleb() {
		var val = 0, shift = 0;
		while (true) {
			if (pos >= rLen) { throw new Error("LNGD01 truncated varint"); }
			var b = raw[pos++];
			val |= (b & 127) << shift;
			if (!(b & 128)) { return val >>> 0; }
			shift += 7;
		}
	}
	var keys = new Array(nKeys), i, ln;
	for (i = 0; i < nKeys; i++) {
		ln = uleb();
		keys[i] = td.decode(raw.subarray(pos, pos + ln));
		pos += ln;
	}
	var enVals = new Array(nEn);
	for (i = 0; i < nEn; i++) {
		ln = uleb();
		enVals[i] = td.decode(raw.subarray(pos, pos + ln));
		pos += ln;
	}
	pos = dirOff;
	var dir = Object.create(null);
	for (i = 0; i < nLangs; i++) {
		var cln = uleb();
		var code = td.decode(raw.subarray(pos, pos + cln));
		pos += cln;
		var recOff = dv.getUint32(pos, true);
		var recLen = dv.getUint32(pos + 4, true);
		pos += 8;
		dir[code] = [recOff, recLen];
	}
	return {
		has: function (code) { return !!dir[code]; },
		decodeJsonBytes: function (code) {
			var span = dir[code];
			if (!span) { return null; }
			pos = span[0];
			var end = span[0] + span[1];
			var flags = new Uint8Array(nKeys);
			var nMiss = uleb(), prev = 0, j, idx;
			for (j = 0; j < nMiss; j++) {
				idx = prev + uleb();
				flags[idx] = 1;
				prev = idx + 1;
			}
			var nSame = uleb();
			prev = 0;
			for (j = 0; j < nSame; j++) {
				idx = prev + uleb();
				flags[idx] = 2;
				prev = idx + 1;
			}
			var obj = Object.create(null);
			for (j = 0; j < nKeys; j++) {
				var fl = flags[j];
				if (fl === 1) { continue; }
				if (fl === 2) {
					obj[keys[j]] = enVals[j];
				} else {
					var vln = uleb();
					obj[keys[j]] = td.decode(raw.subarray(pos, pos + vln));
					pos += vln;
				}
			}
			if (pos !== end) { throw new Error("LNGD01 record length mismatch for " + code); }
			return te.encode(JSON.stringify(obj));
		}
	};
}

function decodeUutf4Sync(text, mode, mod) {
	if (typeof text !== "string" || text.length < 5 || !mod) {
		throw new Error("Invalid uutf4/xutf3 sync decode input");
	}
	var inst = new WebAssembly.Instance(mod, {});
	var ex = inst.exports;
	if (typeof ex._initialize === "function") { ex._initialize(); }
	var te = new TextEncoder();
	var inOff = ex.u4_inbuf() >>> 0;
	var mem = new Uint8Array(ex.memory.buffer);
	var hdrRes = te.encodeInto(text.slice(0, 5), mem.subarray(inOff, inOff + 32));
	if (hdrRes.read !== 5 || hdrRes.written !== 5) {
		throw new Error("Invalid uutf4/xutf3 header bytes");
	}
	var outLen = ex.u4_init(mode | 0, inOff);
	if (outLen < 0) { throw new Error("Invalid uutf4/xutf3 header, code " + outLen); }
	if (outLen === 0) { return new Uint8Array(0); }
	var outPtr = ex.malloc(outLen) >>> 0;
	if (!outPtr) { throw new Error("Cannot allocate uutf4/xutf3 output buffer"); }
	mem = new Uint8Array(ex.memory.buffer);
	var inSlice = mem.subarray(inOff, inOff + 65536);
	var pos = 5, total = text.length;
	while (pos < total) {
		var end = pos + 21844;
		if (end > total) {
			end = total;
		} else {
			var c = text.charCodeAt(end - 1);
			if (c >= 0xD800 && c <= 0xDBFF) { end--; }
		}
		if (inSlice.buffer !== ex.memory.buffer) {
			mem = new Uint8Array(ex.memory.buffer);
			inSlice = mem.subarray(inOff, inOff + 65536);
		}
		var res = te.encodeInto(text.slice(pos, end), inSlice);
		pos += res.read;
		var w = ex.u4_feed(inOff, res.written, outPtr);
		if (w < 0) { throw new Error("Invalid uutf4/xutf3 payload, code " + w); }
	}
	var fin = ex.u4_finish();
	if (fin !== 0) { throw new Error("Truncated uutf4/xutf3 payload, code " + fin); }
	var out = new Uint8Array(ex.memory.buffer, outPtr, outLen).slice();
	if (typeof ex.free === "function") { try { ex.free(outPtr); } catch (e) {} }
	return out;
}

function decodeLangContainerSync(input, loaderMod) {
	var td = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true });
	var magic = input.length >= 16 ? td.decode(input.subarray(0, 8)) : "";
	var dv = new DataView(input.buffer, input.byteOffset, input.byteLength);
	var rawSize = dv.getUint32(8, true);
	var packedSize = dv.getUint32(12, true);
	if (packedSize !== input.length - 16) {
		throw new Error("Invalid lang container length");
	}
	if (magic === "MCSC001\0") {
		return input.subarray(16, 16 + rawSize);
	}
	if (magic === "MCDC001\0") {
		var inflated = inflateRawSync(input.subarray(16), rawSize);
		if (inflated.length !== rawSize) {
			throw new Error("Lang inflate length mismatch");
		}
		return inflated;
	}
	if (magic === "MCXC001\0") {
		if (!loaderMod) { throw new Error("XZ decoder module not ready for p-lang"); }
		var inst = new WebAssembly.Instance(loaderMod, {});
		var ex = inst.exports;
		if (typeof ex._initialize === "function") { ex._initialize(); }
		var ptr = ex.malloc(rawSize + packedSize) >>> 0;
		if (!ptr) { throw new Error("Cannot allocate lang XZ buffer"); }
		new Uint8Array(ex.memory.buffer).set(input.subarray(16), ptr);
		var status = ex.decode(ptr, packedSize, ptr + packedSize, rawSize);
		if (status !== 1) { throw new Error("Lang XZ decode failed, code " + status); }
		var out = new Uint8Array(ex.memory.buffer, ptr + packedSize, rawSize).slice();
		if (typeof ex.free === "function") { try { ex.free(ptr); } catch (e) {} }
		return out;
	}
	throw new Error("Unsupported lang container magic: " + magic);
}
"""
