#!/usr/bin/env python3
# minecraft-web by chiikabu (https://github.com/chiikabu)
"""Build, encode, and verify the 100% SHA-256 bit-exact OGVP-V7 lossless Ogg-Vorbis codec.

Artifacts owned:
  * scripts/ogvp_v7.c            — Single-file core + WASM32 SIMD128 decoder + 8-thread native CLI encoder
  * scripts/ogvp_v7_decoder.wasm — Pre-built freestanding 0-import WASM32 SIMD128 lazy per-sound decoder
  * scripts/ogvp_v7.py           — Python encoder/verifier API + strict-mode browser JS decoder glue

Metadata wire format (`OGVP7M01`, identical columnar layout to `OGVP6M01` with dynamic `iw_size`):
  [0..7]   "OGVP7M01"
  [8..11]  u32 LE  num_setups
  [12..15] u32 LE  num_entries
  [16..19] u32 LE  prior_size (194,112)
  Setups[num_setups]:
    il (u16), sl (u16), sflags (u8: bit0=stereo_polar_strict, bit1=has_iw, bit2=has_pri),
    ident[il], setup[sl], n_bounds (u8), bounds[n_bounds * 10],
    (if has_iw: iw_raw[V5_IW_RAW_BYTES] = 175,408 B with separated ok[] flags + aligned weights),
    (if has_pri: pri_sh3[prior_size] — 5-bit values 0..31 shifted <<3 on init)
  Entries (structured columns first, high-entropy random crypto columns at EOF):
    audio_len_planes[4 * N] (byte-plane transposed u32 LE),
    dup_of[N*2] (0xFFFF=unique, else canonical idx),
    sid[N],
    has_cont[N] (0=explicit ppp[0..npg-2], 1=raw_sb, 2=Lavf 1-sec deterministic pageout),
    trim_uleb[N], nap_uleb[N],
    npg_u16 (only where has_cont != 2),
    ppp_stream (sum of max(0, npg-1) where has_cont == 0; last page inferred as nap - sum),
    rsb_stream (u32 len + raw_sb where has_cont == 1),
    comm_type[N],
    serial[N*4],
    comm_body_stream (32B if type 1|2, u16 len + raw if type 0)

Browser URL-key mapping (zero SHA-1 table in meta):
  Index i in 0..num_entries-1 corresponds to `sorted(sha_to_path.keys())[i]` and maps to
  deterministic synthetic 40-hex URL key `ogvp_v7_key(i) = "0" * 32 + f"{i:08x}"`,
  matching `/objects\\/[0-9a-f]{2}\\/([0-9a-f]{40})/` without colliding with real SHA-1s.
"""

import argparse
import hashlib
import json
import lzma
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile

from buildlib import artifacts, io_utils

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(SCRIPT_DIR)
BUILD_DIR = os.path.join(REPO, "build", "ogvp_v7")

SOURCE_C = os.path.join(SCRIPT_DIR, "ogvp_v7.c")
PREBUILT_WASM = os.path.join(SCRIPT_DIR, "ogvp_v7_decoder.wasm")

OGVP7_MAGIC = b"OGVP7M01"
OGVP7_KEY_PREFIX = "00000000000000000000000000000000"


def _compiler_key(zig):
    return [artifacts.sources(SOURCE_C, __file__), artifacts.executable(_resolve_zig(zig)), os.name]


def _resolve_zig(zig="zig"):
    if zig and os.path.isfile(zig):
        return zig
    env_zig = os.environ.get("ZIG")
    if env_zig and os.path.isfile(env_zig):
        return env_zig
    found = shutil.which(zig or "zig")
    if found:
        return found
    home = os.path.expanduser("~")
    exe = "zig.exe" if os.name == "nt" else "zig"
    cands = [os.path.join(home, "Tools", "zig", exe)]
    tools_dir = os.path.join(home, "Tools")
    if os.path.isdir(tools_dir):
        for entry in sorted(os.listdir(tools_dir), reverse=True):
            if entry.startswith("zig"):
                cands.append(os.path.join(tools_dir, entry, exe))
    for cand in cands:
        if os.path.isfile(cand):
            return cand
    return zig


def _resolve_wasm_opt():
    env_wo = os.environ.get("WASM_OPT")
    if env_wo and os.path.isfile(env_wo):
        return env_wo
    found = shutil.which("wasm-opt")
    if found:
        return found
    home = os.path.expanduser("~")
    exe = "wasm-opt.exe" if os.name == "nt" else "wasm-opt"
    for cand in (
        os.path.join(home, "emsdk", "upstream", "bin", exe),
        os.path.join(home, "Tools", "binaryen", "bin", exe),
    ):
        if os.path.isfile(cand):
            return cand
    return None


def ogvp_v7_key(idx):
    """Return deterministic 40-char hex URL key for OGVP-V7 entry index `idx`."""
    return OGVP7_KEY_PREFIX + ("%08x" % (int(idx) & 0xFFFFFFFF))


def ogvp_v7_count(meta_bytes):
    """Return number of audio entries in an OGVP7M01 metadata buffer."""
    if len(meta_bytes) < 20 or meta_bytes[:8] != OGVP7_MAGIC:
        raise ValueError("Invalid OGVP7M01 metadata header")
    return struct.unpack_from("<I", meta_bytes, 12)[0]


def extract_ogvp_v7_keys(meta_bytes):
    """Return ordered list of deterministic 40-char hex keys for OGVP7M01 entries."""
    n = ogvp_v7_count(meta_bytes)
    return [ogvp_v7_key(i) for i in range(n)]


def ordered_shas_for_pack(sha_to_path):
    """Return the exact sorted SHA-1 key order used as indices 0..N-1 by encode_ogg_pack."""
    return sorted(sha_to_path.keys())


def build_wasm_decoder(zig="zig", force_rebuild=False, *, compiler_key=None):
    """Compile (or load cached/pre-built) freestanding 0-import WASM32 SIMD128 decoder."""
    zig_bin = _resolve_zig(zig)
    wasm_opt = _resolve_wasm_opt()
    os.makedirs(BUILD_DIR, exist_ok=True)
    entry = artifacts.Entry(BUILD_DIR, "decoder-simd128",
                            [compiler_key or _compiler_key(zig), artifacts.executable(wasm_opt)])
    cached = None if force_rebuild else entry.load()
    if cached and cached["wasm"][:4] == b"\x00asm":
        return cached["wasm"]
    if not force_rebuild and not shutil.which(zig_bin) and not os.path.isfile(zig_bin):
        if os.path.isfile(PREBUILT_WASM):
            with open(PREBUILT_WASM, "rb") as f:
                data = f.read()
            if data[:4] == b"\x00asm":
                return data
    with tempfile.TemporaryDirectory(prefix="ogvp7-wasm-") as tmp:
        raw_out = os.path.join(tmp, "ogvp_v7_raw.wasm")
        out = os.path.join(tmp, "ogvp_v7_decoder.wasm")
        subprocess.run(
            [
                zig_bin, "cc",
                "-target", "wasm32-wasi", "-mexec-model=reactor",
                "-msimd128", "-O3", "-flto",
                "-DOGVP_V5_WASM", "-DV5_DECODER_ONLY",
                SOURCE_C,
                "-Wl,--export=ogvp_prior_size",
                "-Wl,--export=ogvp_iw_size",
                "-Wl,--export=ogvp_out_ptr",
                "-Wl,--export=ogvp_init_setup",
                "-Wl,--export=ogvp_decode_v7",
                "-Wl,--export=ogvp_malloc",
                "-Wl,--export=ogvp_free",
                "-Wl,--max-memory=268435456",
                "-Wl,--strip-all",
                "-o", raw_out,
            ],
            check=True,
            timeout=180,
        )
        if wasm_opt:
            subprocess.run(
                [
                    wasm_opt, "-O3",
                    "--enable-simd", "--enable-bulk-memory",
                    "--enable-nontrapping-float-to-int",
                    "--enable-sign-ext", "--enable-mutable-globals",
                    raw_out, "-o", out,
                ],
                check=True,
                timeout=120,
            )
        else:
            out = raw_out
        with open(out, "rb") as f:
            data = f.read()
    if data[:4] != b"\x00asm":
        raise ValueError("invalid OGVP decoder")
    entry.save({"wasm": data})
    return data


def build_native_encoder(zig="zig", *, compiler_key=None):
    """Compile (or reuse cached) 8-thread native OGVP-V7 CLI encoder."""
    key = compiler_key or _compiler_key(zig)
    tag = io_utils.bytes_sha256(io_utils.json_bytes(key))
    ext = ".exe" if os.name == "nt" else ""
    cached = Path(BUILD_DIR) / ("ogvp_v7_encode_%s%s" % (tag, ext))
    stamp = cached.with_suffix(".json")
    if cached.is_file() and io_utils.read_stamp(stamp) == {"sha256": io_utils.file_sha256(cached)}:
        return str(cached)
    cached.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=BUILD_DIR) as tmp:
        out = Path(tmp) / ("encoder" + ext)
        cmd = [_resolve_zig(zig), "cc", "-O3", "-std=c99", "-DOGVP_V5_ENCODER", SOURCE_C, "-o", str(out)]
        if os.name != "nt":
            cmd.append("-lpthread")
        subprocess.run(cmd, check=True, timeout=180)
        digest = io_utils.file_sha256(out)
        os.replace(out, cached)
        io_utils.write_stamp(stamp, {"sha256": digest})
    return str(cached)


def _encode_verified(encoder, items):
    # The CLI reads each file in multiple passes. Give it the exact bytes hashed
    # for the key, even if another process replaces the staged site mid-build.
    print("[OGVP-V7] encoding and verifying %d files" % len(items), flush=True)
    with tempfile.TemporaryDirectory(prefix="ogvp7-enc-") as tmp:
        manifest, meta, audio = (Path(tmp) / name for name in ("sounds.tsv", "meta", "audio"))
        with manifest.open("w", encoding="utf-8", newline="\n") as mf:
            for sha, blob in items:
                path = Path(tmp) / sha
                path.write_bytes(blob)
                mf.write("%s\t%s\n" % (sha, path))
        result = subprocess.run([encoder, manifest, meta, audio], check=True, timeout=900,
                                stdout=subprocess.PIPE, text=True)
        print(result.stdout, end="", flush=True)
        summary = re.search(r"^\[OGVP-V7\] SHA-256 VERIFIED (\d+)/(\d+) "
                            r"\(100% BIT-EXACT, (\d+) setups, (\d+) deduped saving (\d+) B\)$",
                            result.stdout, re.MULTILINE)
        if not summary or list(map(int, summary.groups()[:2])) != [len(items)] * 2:
            raise ValueError("missing complete OGVP-V7 SHA-256 verification")
        fields = {"meta": meta.read_bytes(), "audio": audio.read_bytes(), "summary": summary[0]}
        sizes = re.search(r"orig=(\d+) B \| audio=(\d+) B .*?raw_meta=(\d+) B", result.stdout)
        if not sizes or list(map(int, sizes.groups())) != [
                sum(len(blob) for _, blob in items), len(fields["audio"]), len(fields["meta"])]:
            raise ValueError("OGVP-V7 byte count mismatch")
        return fields


def encode_ogg_pack(sha_to_path, zig="zig", *, blobs=None, sounds=(), use_cache=True):
    """Reuse only a complete, SHA-256 verified encode of the same ordered corpus."""
    if not sha_to_path:
        return b"", b"", b""
    items = []
    for sha in ordered_shas_for_pack(sha_to_path):
        blob = blobs[sha] if blobs is not None else Path(sha_to_path[sha]).read_bytes()
        if hashlib.sha1(blob).hexdigest() != sha:
            raise ValueError("OGVP-V7 input does not match its hash: " + sha)
        items.append((sha, blob))

    key = _compiler_key(zig)
    wasm = build_wasm_decoder(zig, compiler_key=key)
    encoder = build_native_encoder(zig, compiler_key=key)
    entry = artifacts.Entry(BUILD_DIR if use_cache else None, "ogvp-v7", [
        key, io_utils.file_sha256(encoder), io_utils.bytes_sha256(wasm),
        sorted(sounds), artifacts.contents(items),
    ])

    def validate(fields):
        if ogvp_v7_count(fields["meta"]) != len(items) or not fields["audio"]:
            raise ValueError("incomplete OGVP-V7 pack")

    fields = entry.get(lambda: _encode_verified(encoder, items), validate=validate, report=True)
    print("  " + fields["summary"], flush=True)
    return fields["meta"], fields["audio"], wasm


# Strict-mode zero-dependency browser JS glue for OGVP-V7 (`OGVP7M01` + `ogvp_v7_decoder.wasm`).
# Exposes:
#   ogvpV7Key(idx) -> 40-char hex URL key matching /objects\/[0-9a-f]{2}\/([0-9a-f]{40})/
#   extractOgvpV7Keys(metaBytes) -> Array<string> of length numEntries
#   async createOgvpV7Decoder(wasmBytes, metaBytes, audioBytes) ->
#     { count, memBytes(), decodeByIdx(idx), decode(key40) }
OGVP_V7_JS_DECODER = r"""function ogvpV7Key(idx){return "00000000000000000000000000000000"+("00000000"+((idx>>>0).toString(16))).slice(-8);}
function extractOgvpV7Keys(metaBytes){
	if(!metaBytes||metaBytes.length<20){return[];}
	var m="";for(var i=0;i<8;i++){m+=String.fromCharCode(metaBytes[i]);}
	if(m!=="OGVP7M01"){return[];}
	var dv=new DataView(metaBytes.buffer,metaBytes.byteOffset,metaBytes.byteLength);
	var n=dv.getUint32(12,true),out=new Array(n);
	for(var j=0;j<n;j++){out[j]=ogvpV7Key(j);}
	return out;
}
async function createOgvpV7Decoder(wasmBytes,metaBytes,audioBytes){
	if(!wasmBytes||!metaBytes||!audioBytes||!wasmBytes.length||metaBytes.length<20){return null;}
	var loaded=await WebAssembly.instantiate(wasmBytes,{});
	wasmBytes=null;
	var ex=loaded.instance.exports;
	if(typeof ex._initialize==="function"){ex._initialize();}
	var mLen=metaBytes.length;
	var dv=new DataView(metaBytes.buffer,metaBytes.byteOffset,mLen);
	var magic="";for(var mi=0;mi<8;mi++){magic+=String.fromCharCode(metaBytes[mi]);}
	if(magic!=="OGVP7M01"){throw new Error("Invalid OGVP7M01 header: "+magic);}
	var nSetups=dv.getUint32(8,true),nFiles=dv.getUint32(12,true),pTot=dv.getUint32(16,true);
	var iwSz=ex.ogvp_iw_size();
	if(pTot!==ex.ogvp_prior_size()){throw new Error("OGVP-V7 prior size mismatch");}
	var pos=20,setups=new Array(nSetups);
	for(var sid=0;sid<nSetups;sid++){
		if(pos+5>mLen){throw new Error("OGVP7M01 truncated setup");}
		var il=dv.getUint16(pos,true),sl=dv.getUint16(pos+2,true);pos+=4;
		var sf=metaBytes[pos++];
		var idB=metaBytes.subarray(pos,pos+il);pos+=il;
		var suB=metaBytes.subarray(pos,pos+sl);pos+=sl;
		var nb=metaBytes[pos++];
		var bdB=metaBytes.subarray(pos,pos+nb*10);pos+=nb*10;
		var iwB=null;if(sf&2){iwB=metaBytes.subarray(pos,pos+iwSz);pos+=iwSz;}
		var prB=null;if(sf&4){prB=metaBytes.subarray(pos,pos+pTot);pos+=pTot;}
		if(pos>mLen){throw new Error("OGVP7M01 setup overflow");}
		setups[sid]={sf:sf,id:idB,su:suB,nb:nb,bd:bdB,iw:iwB,pr:prB,ok:false};
	}
	function ensureSetup(sIdx){
		var s=setups[sIdx];if(s.ok){return;}
		var pId=ex.ogvp_malloc(s.id.length)>>>0,pSu=ex.ogvp_malloc(s.su.length)>>>0;
		var pBd=s.nb?(ex.ogvp_malloc(s.bd.length)>>>0):0;
		var pIw=s.iw?(ex.ogvp_malloc(s.iw.length)>>>0):0;
		var pPr=s.pr?(ex.ogvp_malloc(s.pr.length)>>>0):0;
		var mem=new Uint8Array(ex.memory.buffer);
		mem.set(s.id,pId);mem.set(s.su,pSu);
		if(pBd){mem.set(s.bd,pBd);}if(pIw){mem.set(s.iw,pIw);}if(pPr){mem.set(s.pr,pPr);}
		var rc=ex.ogvp_init_setup(sIdx,s.sf,pId,s.id.length,pSu,s.su.length,pBd,s.nb,pIw,pPr);
		ex.ogvp_free(pId);ex.ogvp_free(pSu);if(pBd){ex.ogvp_free(pBd);}if(pIw){ex.ogvp_free(pIw);}if(pPr){ex.ogvp_free(pPr);}
		if(rc!==0){throw new Error("OGVP-V7 init_setup failed: "+rc);}
		s.id=null;s.su=null;s.bd=null;s.iw=null;s.pr=null;s.ok=true;
	}
	function rdUv(){
		var v=0,sh=0;
		for(;;){
			if(pos>=mLen){throw new Error("OGVP7M01 truncated varint");}
			var b=metaBytes[pos++];v|=(b&127)<<sh;
			if((b&128)===0){return v>>>0;}
			sh+=7;
		}
	}
	if(pos+nFiles*8>mLen){throw new Error("OGVP7M01 truncated columns");}
	var alenP0=pos;pos+=nFiles*4;
	var alens=new Uint32Array(nFiles),aOffs=new Uint32Array(nFiles),curA=0;
	for(var i=0;i<nFiles;i++){
		var l=(metaBytes[alenP0+i]|(metaBytes[alenP0+nFiles+i]<<8)|(metaBytes[alenP0+nFiles*2+i]<<16)|(metaBytes[alenP0+nFiles*3+i]<<24))>>>0;
		alens[i]=l;aOffs[i]=curA;curA+=l;
	}
	var dupBase=pos;pos+=nFiles*2;
	var sidBase=pos;pos+=nFiles;
	var hcBase=pos;pos+=nFiles;
	var trims=new Uint16Array(nFiles);for(var it=0;it<nFiles;it++){trims[it]=rdUv();}
	var naps=new Uint32Array(nFiles);for(var ia=0;ia<nFiles;ia++){naps[ia]=rdUv();}
	var npgs=new Uint16Array(nFiles);
	for(var ip=0;ip<nFiles;ip++){if(metaBytes[hcBase+ip]!==2){npgs[ip]=dv.getUint16(pos,true);pos+=2;}}
	var pppOffs=new Uint32Array(nFiles),pppLens=new Uint16Array(nFiles);
	var rsbOffs=new Uint32Array(nFiles),rsbLens=new Uint32Array(nFiles);
	for(var i2=0;i2<nFiles;i2++){if(metaBytes[hcBase+i2]===0&&npgs[i2]>1){pppOffs[i2]=pos;pppLens[i2]=npgs[i2]-1;pos+=npgs[i2]-1;}}
	for(var i3=0;i3<nFiles;i3++){if(metaBytes[hcBase+i3]===1){var rl=dv.getUint32(pos,true);pos+=4;rsbOffs[i3]=pos;rsbLens[i3]=rl;pos+=rl;}}
	var ctypeBase=pos;pos+=nFiles;
	var serBase=pos;pos+=nFiles*4;
	var cbOffs=new Uint32Array(nFiles),cbLens=new Uint32Array(nFiles);
	for(var i4=0;i4<nFiles;i4++){
		var ct=metaBytes[ctypeBase+i4];cbOffs[i4]=pos;
		if(ct===1||ct===2){cbLens[i4]=32;pos+=32;}
		else{var cl=dv.getUint16(pos,true);cbLens[i4]=2+cl;pos+=2+cl;}
	}
	if(pos!==mLen){throw new Error("OGVP7M01 size mismatch: "+pos+" vs "+mLen);}
	var pPt=0,capPt=0,pCb=0,capCb=0,pA=0,capA=0,emptyU8=new Uint8Array(0);
	function decodeByIdx(idx){
		if(idx<0||idx>=nFiles){return null;}
		var sIdx=metaBytes[sidBase+idx],hc=metaBytes[hcBase+idx];
		ensureSetup(sIdx);
		var ser=dv.getUint32(serBase+idx*4,true);
		var dupOf=dv.getUint16(dupBase+idx*2,true);
		var aIdx=(dupOf===65535)?idx:dupOf;
		var aOff=aOffs[aIdx],aLen=alens[aIdx];
		var trim=trims[idx],nap=naps[idx],npg=npgs[idx];
		var ptSlice=hc===1?metaBytes.subarray(rsbOffs[idx],rsbOffs[idx]+rsbLens[idx]):(hc===0?metaBytes.subarray(pppOffs[idx],pppOffs[idx]+pppLens[idx]):emptyU8);
		var ct=metaBytes[ctypeBase+idx];
		var cbSlice=metaBytes.subarray(cbOffs[idx],cbOffs[idx]+cbLens[idx]);
		var aSlice=audioBytes.subarray(aOff,aOff+aLen);
		if(ptSlice.length>capPt){if(pPt){ex.ogvp_free(pPt);}capPt=Math.max(4096,ptSlice.length);pPt=ex.ogvp_malloc(capPt)>>>0;}
		if(cbSlice.length>capCb){if(pCb){ex.ogvp_free(pCb);}capCb=Math.max(1024,cbSlice.length);pCb=ex.ogvp_malloc(capCb)>>>0;}
		if(aSlice.length>capA){if(pA){ex.ogvp_free(pA);}capA=Math.max(65536,aSlice.length);pA=ex.ogvp_malloc(capA)>>>0;}
		var mem=new Uint8Array(ex.memory.buffer);
		if(ptSlice.length){mem.set(ptSlice,pPt);}
		mem.set(cbSlice,pCb);mem.set(aSlice,pA);
		var outLen=ex.ogvp_decode_v7(sIdx,hc,ser,trim,nap,npg,ptSlice.length?pPt:0,ptSlice.length,ct,pCb,cbSlice.length,pA,aSlice.length);
		if(outLen<=0){console.error("[26.3-offline] OGVP-V7 decode error idx="+idx+" rc="+outLen);return null;}
		mem=new Uint8Array(ex.memory.buffer);
		var outPtr=ex.ogvp_out_ptr()>>>0;
		return mem.slice(outPtr,outPtr+outLen);
	}
	return{
		count:nFiles,
		memBytes:function(){return ex.memory.buffer.byteLength;},
		decodeByIdx:decodeByIdx,
		decode:function(key){
			if(typeof key!=="string"||key.length!==40||key.slice(0,32)!=="00000000000000000000000000000000"){return null;}
			var idx=parseInt(key.slice(32),16);
			return(idx>=0&&idx<nFiles)?decodeByIdx(idx):null;
		}
	};
}"""


def verify_pack(meta_bytes, audio_bytes, wasm_bytes, sha_to_path, indices=None):
    """Verify OGVP-V7 pack 100.000% SHA-256 bit-exact in Node V8 WASM32 SIMD128 using shipped JS glue.

    Args:
      meta_bytes: OGVP7M01 metadata bytes
      audio_bytes: concatenated raw OGVP-V7 audio payload
      wasm_bytes: freestanding 0-import WASM32 SIMD128 decoder
      sha_to_path: `{sha1: ogg_path}` (entry indices follow `sorted(sha_to_path.keys())`)
      indices: optional iterable of entry indices to decode in V8 (None -> ALL entries!)
    Returns:
      dict with exact verified count, timing, RAM, and 0-import proof.
    """
    ordered = sorted(sha_to_path.items())
    if indices is None:
        check_indices = list(range(len(ordered)))
    else:
        check_indices = list(indices)

    with tempfile.TemporaryDirectory(prefix="ogvp7-verify-") as tmp:
        mp = os.path.join(tmp, "meta.bin")
        ap = os.path.join(tmp, "audio.bin")
        wp = os.path.join(tmp, "dec.wasm")
        jp = os.path.join(tmp, "plan.json")
        js_path = os.path.join(tmp, "verify.js")
        with open(mp, "wb") as f:
            f.write(meta_bytes)
        with open(ap, "wb") as f:
            f.write(audio_bytes)
        with open(wp, "wb") as f:
            f.write(wasm_bytes)
        plan = [[idx, ordered[idx][0], ordered[idx][1]] for idx in check_indices]
        with open(jp, "w", encoding="utf-8") as f:
            json.dump(plan, f)

        runner = (
            '"use strict";\n'
            'const fs=require("fs"),crypto=require("crypto");\n'
            'const {performance}=require("perf_hooks");\n'
            + OGVP_V7_JS_DECODER + "\n"
            + r"""(async function(){
  const [mp,ap,wp,jp]=process.argv.slice(2);
  const meta=fs.readFileSync(mp),audio=fs.readFileSync(ap),wasm=fs.readFileSync(wp);
  const plan=JSON.parse(fs.readFileSync(jp,"utf8"));
  if(!WebAssembly.validate(wasm)) throw new Error("WebAssembly.validate failed");
  const mod=new WebAssembly.Module(wasm);
  const imps=WebAssembly.Module.imports(mod);
  if(imps.length!==0) throw new Error("Expected 0 WASM imports, got "+imps.length);
  // Negative tests: bad magic & truncated metadata rejected cleanly
  let badOk=0;
  try{ await createOgvpV7Decoder(wasm,Buffer.from("BADMAGIC0000000000000000"),audio); }catch(_){ badOk++; }
  try{ await createOgvpV7Decoder(wasm,meta.subarray(0,24),audio); }catch(_){ badOk++; }
  if(badOk!==2) throw new Error("Malformed metadata guard failed");
  const keys=extractOgvpV7Keys(meta);
  const t0=performance.now();
  const dec=await createOgvpV7Decoder(wasm,meta,audio);
  const initMs=performance.now()-t0;
  if(!dec||dec.count!==keys.length) throw new Error("count mismatch");
  if(dec.decode("not-a-valid-key")!==null||dec.decodeByIdx(-1)!==null||dec.decodeByIdx(dec.count)!==null) throw new Error("OOB guard failed");
  let decMs=0,maxMs=0,origBytes=0,ok=0;
  const times=[];
  for(const [idx,sha,fpath] of plan){
    const orig=fs.readFileSync(fpath);
    const h1=crypto.createHash("sha256").update(orig).digest("hex");
    const ts=performance.now();
    const out=dec.decode(keys[idx]);
    const dt=performance.now()-ts;
    if(!out||out.length!==orig.length) throw new Error("Len mismatch idx="+idx+" sha="+sha+": "+(out?out.length:-1)+" vs "+orig.length);
    const h2=crypto.createHash("sha256").update(out).digest("hex");
    if(h1!==h2) throw new Error("SHA-256 mismatch idx="+idx+" sha="+sha+" ("+fpath+")");
    ok++; origBytes+=orig.length; decMs+=dt; if(dt>maxMs) maxMs=dt; times.push(dt);
  }
  times.sort((a,b)=>a-b);
  const p50=times[Math.floor(times.length*0.5)]||0;
  console.log(JSON.stringify({
    verified:ok, total:plan.length, pack_entries:dec.count, imports:imps.length,
    wasm_bytes:wasm.length, meta_bytes:meta.length, audio_bytes:audio.length,
    orig_bytes:origBytes, init_ms:+initMs.toFixed(2), decode_ms:+decMs.toFixed(1),
    avg_ms:+(decMs/Math.max(1,ok)).toFixed(2), p50_ms:+p50.toFixed(2), max_ms:+maxMs.toFixed(1),
    mb_s:+((origBytes/1e6)/Math.max(0.001,decMs/1000)).toFixed(2),
    wasm_mem_mb:+(dec.memBytes()/1048576).toFixed(2)
  }));
})().catch(e=>{console.error(e);process.exit(1);});
"""
        )
        with open(js_path, "w", encoding="utf-8") as f:
            f.write(runner)
        subprocess.run(["node", "--check", js_path], check=True, timeout=30)
        res = subprocess.run(
            ["node", js_path, mp, ap, wp, jp],
            check=True, capture_output=True, text=True, timeout=900,
        )
        return json.loads(res.stdout.strip().splitlines()[-1])


def _collect_all_ogg_sounds(include_music=False):
    site_objs = os.path.join(REPO, "site", "objects")
    sounds_idx = os.path.join(REPO, "site", "sounds_index.json")
    if not os.path.isfile(sounds_idx):
        return {}
    sounds = json.load(open(sounds_idx, encoding="utf-8"))
    out = {}
    for name, sha in sorted(sounds.items()):
        if not include_music and ("/music/" in name or "/records/" in name):
            continue
        p = os.path.join(site_objs, sha[:2], sha)
        if not os.path.isfile(p) or sha in out:
            continue
        with open(p, "rb") as f:
            hdr = f.read(64)
        if len(hdr) >= 64 and hdr[:4] == b"OggS":
            out[sha] = p
    return out


def _stratified_indices_for_meta(meta_bytes, wasm_limit):
    """Pick all dedup pairs + all rare/pruned setups + all hc modes + uniform stride."""
    n_setups, n, p_tot = struct.unpack_from("<III", meta_bytes, 8)
    iw_sz = (
        1024 * 15 + 512 * 15 + 1024 * 10 + 256 * 10 + 256 * 7 + 256 * 6 + 256 * 7
        + 512 * 81 + 512 * 49 + 32 * 25 + 32 * 25 + 16 * 13 + 64 * 17 + 16 * 13 + 16 * 13
        + 256 * 81 + 256 * 49 + 256 * 81 + 128 * 49 + 64 * 25 + 64 * 25 + 64 * 17
    )
    pos = 20
    pruned_sids = set()
    for sid in range(n_setups):
        il, sl = struct.unpack_from("<HH", meta_bytes, pos)
        pos += 4
        sf = meta_bytes[pos]
        pos += 1 + il + sl
        nb = meta_bytes[pos]
        pos += 1 + nb * 10
        if sf & 2:
            pos += iw_sz
        if sf & 4:
            pos += p_tot
        else:
            pruned_sids.add(sid)
    pos += n * 4  # audio_len_planes
    dup_base = pos
    pos += n * 2
    sid_base = pos
    pos += n
    hc_base = pos
    idx_set = set()
    seen_sids = set()
    c_hc0 = c_hc1 = 0
    for i in range(n):
        dup_of = struct.unpack_from("<H", meta_bytes, dup_base + i * 2)[0]
        if dup_of != 0xFFFF:
            idx_set.add(i)
            idx_set.add(dup_of)
        s_i = meta_bytes[sid_base + i]
        if s_i not in seen_sids or s_i in pruned_sids:
            seen_sids.add(s_i)
            idx_set.add(i)
        hc = meta_bytes[hc_base + i]
        if hc == 0 and c_hc0 < 20:
            idx_set.add(i)
            c_hc0 += 1
        elif hc == 1 and c_hc1 < 20:
            idx_set.add(i)
            c_hc1 += 1
    step = max(1, n // wasm_limit)
    for i in range(0, n, step):
        idx_set.add(i)
    return sorted(idx_set)


def selfcheck(zig="zig", run_all=False, wasm_limit=200):
    """Compile encoder + WASM32 SIMD128 decoder, encode .ogg files, and verify 100% SHA-256 bit-exact in V8."""
    all_sfx = _collect_all_ogg_sounds(include_music=False)
    if not all_sfx:
        print("OGVP_V7_SELFCHECK_SKIP: site/sounds_index.json not staged; checking compiler builds only")
        w = build_wasm_decoder(zig)
        e = build_native_encoder(zig)
        print("OGVP_V7_BUILD_OK: wasm=%d bytes, encoder=%s" % (len(w), os.path.basename(e)))
        return 0

    if run_all:
        sample = all_sfx
    else:
        all_with_music = _collect_all_ogg_sounds(include_music=True)
        sounds_idx = os.path.join(REPO, "site", "sounds_index.json")
        sounds = json.load(open(sounds_idx, encoding="utf-8"))
        sample = {}
        shas = sorted(all_sfx.keys())
        step = max(1, len(shas) // 24)
        for i in range(0, len(shas), step):
            sample[shas[i]] = all_sfx[shas[i]]
            if len(sample) >= 24:
                break
        for name, sha in sorted(sounds.items()):
            if ("ballad_of_the_cats" in name or "note/harp.ogg" in name) and sha in all_with_music:
                sample[sha] = all_with_music[sha]

    meta_bytes, audio_bytes, wasm_bytes = encode_ogg_pack(sample, zig=zig, use_cache=False)
    indices = None
    if run_all and wasm_limit > 0 and len(sample) > wasm_limit:
        indices = _stratified_indices_for_meta(meta_bytes, wasm_limit)

    stats = verify_pack(meta_bytes, audio_bytes, wasm_bytes, sample, indices=indices)
    meta_xz = len(lzma.compress(meta_bytes, preset=9 | lzma.PRESET_EXTREME))
    wasm_xz = len(lzma.compress(wasm_bytes, preset=9 | lzma.PRESET_EXTREME))
    print(
        "OGVP_V7_SELFCHECK_PASS: native=%d/%d + v8_wasm_simd128=%d/%d SHA-256 bit-exact "
        "| audio=%s B | meta=%s B (XZ-9e=%s B) | wasm=%s B (XZ-9e=%s B, imports=%d) "
        "| init=%.2fms p50=%.2fms avg=%.2fms/snd max=%.1fms (%.2f MB/s) wasm_mem=%.2f MB"
        % (
            len(sample), len(sample), stats["verified"], stats["total"],
            f"{len(audio_bytes):,}", f"{len(meta_bytes):,}", f"{meta_xz:,}",
            f"{len(wasm_bytes):,}", f"{wasm_xz:,}", stats["imports"],
            stats["init_ms"], stats["p50_ms"], stats["avg_ms"], stats["max_ms"], stats["mb_s"],
            stats["wasm_mem_mb"],
        )
    )
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build-wasm", action="store_true", help="Reproducibly rebuild scripts/ogvp_v7_decoder.wasm")
    parser.add_argument("--selfcheck", action="store_true", help="Build, encode, and verify bit-exact in Node V8 WASM32 SIMD128")
    parser.add_argument("--all", action="store_true", help="Encode ALL staged .ogg files (4,869 SFX) during --selfcheck")
    parser.add_argument("--wasm-limit", type=int, default=200, help="Uniform stride count (plus all dups & rare setups) in V8 WASM during --all (0 = all 4,869)")
    parser.add_argument("--zig", default=os.environ.get("ZIG", "zig"))
    args = parser.parse_args()
    if args.build_wasm:
        data = build_wasm_decoder(args.zig, force_rebuild=True)
        with open(PREBUILT_WASM, "wb") as f:
            f.write(data)
        wx = len(lzma.compress(data, preset=9 | lzma.PRESET_EXTREME))
        print("OGVP_V7_WASM_BUILT: %s (%s B raw, %s B XZ-9e)" % (PREBUILT_WASM, f"{len(data):,}", f"{wx:,}"))
        if not args.selfcheck:
            return 0
    if args.selfcheck:
        return selfcheck(args.zig, run_all=args.all, wasm_limit=args.wasm_limit)
    parser.error("use --build-wasm or --selfcheck")


if __name__ == "__main__":
    raise SystemExit(main())
