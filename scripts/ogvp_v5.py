#!/usr/bin/env python3
# minecraft-web by chiikabu (https://github.com/chiikabu)
"""Build, encode, and verify the 100% SHA-256 bit-exact OGVP-V5 lossless Ogg-Vorbis codec.

Artifacts owned:
  * scripts/ogvp_v5.c            — Single-file core + WASM32 SIMD128 decoder + 8-thread native CLI encoder
  * scripts/ogvp_v5_decoder.wasm — Pre-built freestanding 0-import WASM32 SIMD128 lazy per-sound decoder
  * scripts/ogvp_v5.py           — Python encoder/verifier API + strict-mode browser JS decoder glue

Metadata wire format (`OGVP5M01`, columnar, omits redundant sha1 & orig_len -> ~-95 KB XZ vs OGVP4M02):
  [0..7]   "OGVP5M01"
  [8..11]  u32 LE  num_setups
  [12..15] u32 LE  num_entries
  [16..19] u32 LE  prior_size (194,112)
  Setups[num_setups]:
    il (u16), sl (u16), sflags (u8: bit0=stereo_polar_strict, bit1=has_iw),
    ident[il], setup[sl], n_bounds (u8), bounds[n_bounds * 10],
    (if has_iw: iw_raw[V5_IW_RAW_BYTES]), pri[prior_size]
  Entries (columnar):
    serial[N*4], audio_len[N*4], dup_of[N*2] (0xFFFF=unique, else canonical idx),
    sid[N], has_cont[N], trim[N*2], nap[N*4], npg[N*2],
    ppp_stream (sum of npg where !has_cont),
    rsb_stream (u32 len + raw_sb where has_cont),
    comm_type[N], comm_body_stream (32B if type 1|2, u16 len + raw if type 0)

Browser URL-key mapping (zero SHA-1 table in meta):
  Index i in 0..num_entries-1 corresponds to `sorted(sha_to_path.keys())[i]` and maps to
  deterministic synthetic 40-hex URL key `ogvp_v5_key(i) = "0" * 32 + f"{i:08x}"`,
  matching `/objects\\/[0-9a-f]{2}\\/([0-9a-f]{40})/` without colliding with real SHA-1s.
"""

import argparse
import hashlib
import json
import lzma
import os
import shutil
import struct
import subprocess
import sys
import tempfile

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(SCRIPT_DIR)
BUILD_DIR = os.path.join(REPO, "build", "ogvp_v5")

SOURCE_C = os.path.join(SCRIPT_DIR, "ogvp_v5.c")
PREBUILT_WASM = os.path.join(SCRIPT_DIR, "ogvp_v5_decoder.wasm")

OGVP5_MAGIC = b"OGVP5M01"
OGVP5_KEY_PREFIX = "00000000000000000000000000000000"


def _src_hash(*paths):
    h = hashlib.sha256()
    for p in paths:
        with open(p, "rb") as f:
            h.update(f.read())
    return h.hexdigest()[:16]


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


def ogvp_v5_key(idx):
    """Return deterministic 40-char hex URL key for OGVP-V5 entry index `idx`."""
    return OGVP5_KEY_PREFIX + ("%08x" % (int(idx) & 0xFFFFFFFF))


def ogvp_v5_count(meta_bytes):
    """Return number of audio entries in an OGVP5M01 metadata buffer."""
    if len(meta_bytes) < 20 or meta_bytes[:8] != OGVP5_MAGIC:
        raise ValueError("Invalid OGVP5M01 metadata header")
    return struct.unpack_from("<I", meta_bytes, 12)[0]


def ordered_shas_for_pack(sha_to_path):
    """Return the exact sorted SHA-1 key order used as indices 0..N-1 by encode_ogg_pack."""
    return sorted(sha_to_path.keys())


def build_wasm_decoder(zig="zig", force_rebuild=False):
    """Compile (or load cached/pre-built) freestanding 0-import WASM32 SIMD128 decoder."""
    zig_bin = _resolve_zig(zig)
    os.makedirs(BUILD_DIR, exist_ok=True)
    tag = _src_hash(SOURCE_C)
    cached = os.path.join(BUILD_DIR, "ogvp_v5_decoder_simd128_oz_%s.wasm" % tag)
    if not force_rebuild and os.path.isfile(cached):
        with open(cached, "rb") as f:
            data = f.read()
        if data[:4] == b"\x00asm":
            return data
    if not force_rebuild and not shutil.which(zig_bin) and not os.path.isfile(zig_bin):
        if os.path.isfile(PREBUILT_WASM):
            with open(PREBUILT_WASM, "rb") as f:
                data = f.read()
            if data[:4] == b"\x00asm":
                return data
    with tempfile.TemporaryDirectory(prefix="ogvp5-wasm-") as tmp:
        out = os.path.join(tmp, "ogvp_v5_decoder.wasm")
        subprocess.run(
            [
                zig_bin, "cc",
                "-target", "wasm32-wasi", "-mexec-model=reactor",
                "-msimd128", "-Oz", "-flto",
                "-DOGVP_V5_WASM", "-DV5_DECODER_ONLY",
                SOURCE_C,
                "-Wl,--export=ogvp_prior_size",
                "-Wl,--export=ogvp_iw_size",
                "-Wl,--export=ogvp_out_ptr",
                "-Wl,--export=ogvp_init_setup",
                "-Wl,--export=ogvp_decode_v5",
                "-Wl,--export=ogvp_malloc",
                "-Wl,--export=ogvp_free",
                "-Wl,--max-memory=268435456",
                "-Wl,--strip-all",
                "-o", out,
            ],
            check=True,
            timeout=120,
        )
        with open(out, "rb") as f:
            data = f.read()
    with open(cached, "wb") as f:
        f.write(data)
    return data


def build_native_encoder(zig="zig"):
    """Compile (or reuse cached) 8-thread native OGVP-V5 CLI encoder."""
    zig_bin = _resolve_zig(zig)
    os.makedirs(BUILD_DIR, exist_ok=True)
    tag = _src_hash(SOURCE_C)
    ext = ".exe" if os.name == "nt" else ""
    cached = os.path.join(BUILD_DIR, "ogvp_v5_encode_%s%s" % (tag, ext))
    if os.path.isfile(cached):
        return cached
    tmp_out = cached + ".tmp" + ext
    cmd = [
        zig_bin, "cc",
        "-O3", "-std=c99", "-DOGVP_V5_ENCODER",
        SOURCE_C, "-o", tmp_out,
    ]
    if os.name != "nt":
        cmd.append("-lpthread")
    subprocess.run(cmd, check=True, timeout=120)
    os.replace(tmp_out, cached)
    return cached


def encode_ogg_pack(sha_to_path, zig="zig"):
    """Encode `{sha1: ogg_file_path}` into `(meta_bytes, audio_bytes, wasm_bytes)`.

    Entry indices `0 .. N-1` match `sorted(sha_to_path.keys())` deterministically.
    Every single file (including deduped audio streams) is 100.000% SHA-256 bit-exact
    verified by the native encoder before returning.
    """
    if not sha_to_path:
        return b"", b"", b""
    wasm_bytes = build_wasm_decoder(zig)
    encoder_exe = build_native_encoder(zig)
    with tempfile.TemporaryDirectory(prefix="ogvp5-enc-") as tmp:
        manifest_path = os.path.join(tmp, "manifest.tsv")
        meta_path = os.path.join(tmp, "ogvp_v5_meta.bin")
        audio_path = os.path.join(tmp, "ogvp_v5_audio.bin")
        with open(manifest_path, "w", encoding="utf-8", newline="\n") as mf:
            for sha, fpath in sorted(sha_to_path.items()):
                mf.write("%s\t%s\n" % (sha, fpath))
        subprocess.run([encoder_exe, manifest_path, meta_path, audio_path], check=True, timeout=600)
        with open(meta_path, "rb") as f:
            meta_bytes = f.read()
        with open(audio_path, "rb") as f:
            audio_bytes = f.read()
    if meta_bytes[:8] != OGVP5_MAGIC:
        raise ValueError("Invalid OGVP5M01 metadata header")
    return meta_bytes, audio_bytes, wasm_bytes


# Strict-mode zero-dependency browser JS glue for OGVP-V5 (`OGVP5M01` + `ogvp_v5_decoder.wasm`).
# Exposes:
#   ogvpV5Key(idx) -> 40-char hex URL key matching /objects\/[0-9a-f]{2}\/([0-9a-f]{40})/
#   extractOgvpV5Keys(metaBytes) -> Array<string> of length numEntries
#   async createOgvpV5Decoder(wasmBytes, metaBytes, audioBytes) ->
#     { count, decodeByIdx(idx), decode(key40) }
OGVP_V5_JS_DECODER = r"""function ogvpV5Key(idx){return "00000000000000000000000000000000"+("00000000"+((idx>>>0).toString(16))).slice(-8);}
function extractOgvpV5Keys(metaBytes){
	if(!metaBytes||metaBytes.length<20){return[];}
	var m="";for(var i=0;i<8;i++){m+=String.fromCharCode(metaBytes[i]);}
	if(m!=="OGVP5M01"){return[];}
	var dv=new DataView(metaBytes.buffer,metaBytes.byteOffset,metaBytes.byteLength);
	var n=dv.getUint32(12,true),out=new Array(n);
	for(var j=0;j<n;j++){out[j]=ogvpV5Key(j);}
	return out;
}
async function createOgvpV5Decoder(wasmBytes,metaBytes,audioBytes){
	if(!wasmBytes||!metaBytes||!audioBytes||!wasmBytes.length||!metaBytes.length){return null;}
	var loaded=await WebAssembly.instantiate(wasmBytes,{});
	wasmBytes=null;
	var ex=loaded.instance.exports;
	if(typeof ex._initialize==="function"){ex._initialize();}
	var dv=new DataView(metaBytes.buffer,metaBytes.byteOffset,metaBytes.byteLength);
	var magic="";for(var mi=0;mi<8;mi++){magic+=String.fromCharCode(metaBytes[mi]);}
	if(magic!=="OGVP5M01"){throw new Error("Invalid OGVP5M01 header: "+magic);}
	var nSetups=dv.getUint32(8,true),nFiles=dv.getUint32(12,true),pTot=dv.getUint32(16,true);
	var iwSz=ex.ogvp_iw_size();
	if(pTot!==ex.ogvp_prior_size()){throw new Error("OGVP-V5 prior size mismatch");}
	var pos=20,setups=new Array(nSetups);
	for(var sid=0;sid<nSetups;sid++){
		var il=dv.getUint16(pos,true),sl=dv.getUint16(pos+2,true);pos+=4;
		var sf=metaBytes[pos++];
		var idB=metaBytes.subarray(pos,pos+il);pos+=il;
		var suB=metaBytes.subarray(pos,pos+sl);pos+=sl;
		var nb=metaBytes[pos++];
		var bdB=metaBytes.subarray(pos,pos+nb*10);pos+=nb*10;
		var iwB=null;if(sf&2){iwB=metaBytes.subarray(pos,pos+iwSz);pos+=iwSz;}
		var prB=metaBytes.subarray(pos,pos+pTot);pos+=pTot;
		setups[sid]={sf:sf,id:idB,su:suB,nb:nb,bd:bdB,iw:iwB,pr:prB,ok:false};
	}
	function ensureSetup(sIdx){
		var s=setups[sIdx];if(s.ok){return;}
		var pId=ex.ogvp_malloc(s.id.length)>>>0,pSu=ex.ogvp_malloc(s.su.length)>>>0;
		var pBd=s.nb?(ex.ogvp_malloc(s.bd.length)>>>0):0;
		var pIw=s.iw?(ex.ogvp_malloc(s.iw.length)>>>0):0;
		var pPr=ex.ogvp_malloc(s.pr.length)>>>0;
		var mem=new Uint8Array(ex.memory.buffer);
		mem.set(s.id,pId);mem.set(s.su,pSu);
		if(pBd){mem.set(s.bd,pBd);}if(pIw){mem.set(s.iw,pIw);}mem.set(s.pr,pPr);
		var rc=ex.ogvp_init_setup(sIdx,s.sf,pId,s.id.length,pSu,s.su.length,pBd,s.nb,pIw,pPr);
		ex.ogvp_free(pId);ex.ogvp_free(pSu);if(pBd){ex.ogvp_free(pBd);}if(pIw){ex.ogvp_free(pIw);}ex.ogvp_free(pPr);
		if(rc!==0){throw new Error("OGVP-V5 init_setup failed: "+rc);}
		s.id=null;s.su=null;s.bd=null;s.iw=null;s.pr=null;s.ok=true;
	}
	var serBase=pos;pos+=nFiles*4;
	var alenBase=pos;pos+=nFiles*4;
	var dupBase=pos;pos+=nFiles*2;
	var sidBase=pos;pos+=nFiles;
	var hcBase=pos;pos+=nFiles;
	var trimBase=pos;pos+=nFiles*2;
	var napBase=pos;pos+=nFiles*4;
	var npgBase=pos;pos+=nFiles*2;
	var aOffs=new Uint32Array(nFiles),curA=0;
	for(var i=0;i<nFiles;i++){aOffs[i]=curA;curA+=dv.getUint32(alenBase+i*4,true);}
	var pppOffs=new Uint32Array(nFiles),rsbOffs=new Uint32Array(nFiles),rsbLens=new Uint32Array(nFiles);
	for(var i2=0;i2<nFiles;i2++){if(!metaBytes[hcBase+i2]){pppOffs[i2]=pos;pos+=dv.getUint16(npgBase+i2*2,true);}}
	for(var i3=0;i3<nFiles;i3++){if(metaBytes[hcBase+i3]){var rl=dv.getUint32(pos,true);pos+=4;rsbOffs[i3]=pos;rsbLens[i3]=rl;pos+=rl;}}
	var ctypeBase=pos;pos+=nFiles;
	var cbOffs=new Uint32Array(nFiles),cbLens=new Uint32Array(nFiles);
	for(var i4=0;i4<nFiles;i4++){
		var ct=metaBytes[ctypeBase+i4];cbOffs[i4]=pos;
		if(ct===1||ct===2){cbLens[i4]=32;pos+=32;}
		else{var cl=dv.getUint16(pos,true);cbLens[i4]=2+cl;pos+=2+cl;}
	}
	var pPt=0,capPt=0,pCb=0,capCb=0,pA=0,capA=0;
	function decodeByIdx(idx){
		if(idx<0||idx>=nFiles){return null;}
		var sIdx=metaBytes[sidBase+idx],hc=metaBytes[hcBase+idx];
		ensureSetup(sIdx);
		var ser=dv.getUint32(serBase+idx*4,true);
		var dupOf=dv.getUint16(dupBase+idx*2,true);
		var aIdx=(dupOf===65535)?idx:dupOf;
		var aOff=aOffs[aIdx],aLen=dv.getUint32(alenBase+aIdx*4,true);
		var trim=dv.getUint16(trimBase+idx*2,true);
		var nap=dv.getUint32(napBase+idx*4,true),npg=dv.getUint16(npgBase+idx*2,true);
		var ptSlice=hc?metaBytes.subarray(rsbOffs[idx],rsbOffs[idx]+rsbLens[idx]):metaBytes.subarray(pppOffs[idx],pppOffs[idx]+npg);
		var ct=metaBytes[ctypeBase+idx];
		var cbSlice=metaBytes.subarray(cbOffs[idx],cbOffs[idx]+cbLens[idx]);
		var aSlice=audioBytes.subarray(aOff,aOff+aLen);
		if(ptSlice.length>capPt){if(pPt){ex.ogvp_free(pPt);}capPt=Math.max(4096,ptSlice.length);pPt=ex.ogvp_malloc(capPt)>>>0;}
		if(cbSlice.length>capCb){if(pCb){ex.ogvp_free(pCb);}capCb=Math.max(1024,cbSlice.length);pCb=ex.ogvp_malloc(capCb)>>>0;}
		if(aSlice.length>capA){if(pA){ex.ogvp_free(pA);}capA=Math.max(65536,aSlice.length);pA=ex.ogvp_malloc(capA)>>>0;}
		var mem=new Uint8Array(ex.memory.buffer);
		mem.set(ptSlice,pPt);mem.set(cbSlice,pCb);mem.set(aSlice,pA);
		var outLen=ex.ogvp_decode_v5(sIdx,hc,ser,trim,nap,npg,pPt,ptSlice.length,ct,pCb,cbSlice.length,pA,aSlice.length);
		if(outLen<=0){console.error("[26.3-offline] OGVP-V5 decode error idx="+idx+" rc="+outLen);return null;}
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
    """Verify OGVP-V5 pack 100.000% SHA-256 bit-exact in Node V8 WASM32 SIMD128 using shipped JS glue.

    Args:
      meta_bytes: OGVP5M01 metadata bytes
      audio_bytes: concatenated raw OGVP-V5 audio payload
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

    with tempfile.TemporaryDirectory(prefix="ogvp5-verify-") as tmp:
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
            + OGVP_V5_JS_DECODER + "\n"
            + r"""(async function(){
  const [mp,ap,wp,jp]=process.argv.slice(2);
  const meta=fs.readFileSync(mp),audio=fs.readFileSync(ap),wasm=fs.readFileSync(wp);
  const plan=JSON.parse(fs.readFileSync(jp,"utf8"));
  const mod=new WebAssembly.Module(wasm);
  const imps=WebAssembly.Module.imports(mod);
  if(imps.length!==0) throw new Error("Expected 0 WASM imports, got "+imps.length);
  const keys=extractOgvpV5Keys(meta);
  const t0=performance.now();
  const dec=await createOgvpV5Decoder(wasm,meta,audio);
  const initMs=performance.now()-t0;
  if(!dec||dec.count!==keys.length) throw new Error("count mismatch");
  let decMs=0,maxMs=0,origBytes=0,ok=0;
  for(const [idx,sha,fpath] of plan){
    const orig=fs.readFileSync(fpath);
    const h1=crypto.createHash("sha256").update(orig).digest("hex");
    const ts=performance.now();
    const out=dec.decode(keys[idx]);
    const dt=performance.now()-ts;
    if(!out||out.length!==orig.length) throw new Error("Len mismatch idx="+idx+" sha="+sha+": "+(out?out.length:-1)+" vs "+orig.length);
    const h2=crypto.createHash("sha256").update(out).digest("hex");
    if(h1!==h2) throw new Error("SHA-256 mismatch idx="+idx+" sha="+sha+" ("+fpath+")");
    ok++; origBytes+=orig.length; decMs+=dt; if(dt>maxMs) maxMs=dt;
  }
  console.log(JSON.stringify({
    verified:ok, total:plan.length, pack_entries:dec.count, imports:imps.length,
    wasm_bytes:wasm.length, meta_bytes:meta.length, audio_bytes:audio.length,
    orig_bytes:origBytes, init_ms:+initMs.toFixed(2), decode_ms:+decMs.toFixed(1),
    avg_ms:+(decMs/Math.max(1,ok)).toFixed(2), max_ms:+maxMs.toFixed(1),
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
            check=True, capture_output=True, text=True, timeout=600,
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


def selfcheck(zig="zig", run_all=False, wasm_limit=200):
    """Compile encoder + WASM32 SIMD128 decoder, encode .ogg files, and verify 100% SHA-256 bit-exact in V8."""
    all_sfx = _collect_all_ogg_sounds(include_music=False)
    if not all_sfx:
        print("OGVP_V5_SELFCHECK_SKIP: site/sounds_index.json not staged; checking compiler builds only")
        w = build_wasm_decoder(zig)
        e = build_native_encoder(zig)
        print("OGVP_V5_BUILD_OK: wasm=%d bytes, encoder=%s" % (len(w), os.path.basename(e)))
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

    meta_bytes, audio_bytes, wasm_bytes = encode_ogg_pack(sample, zig=zig)
    # In --all mode, check all deduped entries + stratified slice up to wasm_limit (or ALL if wasm_limit==0)
    indices = None
    if run_all and wasm_limit > 0 and len(sample) > wasm_limit:
        n = ogvp_v5_count(meta_bytes)
        # Parse dup_of column from OGVP5M01 so EVERY deduped entry is verified in V8 WASM32!
        n_setups, _, p_tot = struct.unpack_from("<III", meta_bytes, 8)
        iw_sz = 1024 * 12 + 512 * 12 + 1024 * 7 + 256 * 7 + 256 * 5 + 256 * 4 + 256 * 6
        pos = 20
        for _ in range(n_setups):
            il, sl = struct.unpack_from("<HH", meta_bytes, pos); pos += 4
            sf = meta_bytes[pos]; pos += 1 + il + sl
            nb = meta_bytes[pos]; pos += 1 + nb * 10
            if sf & 2:
                pos += iw_sz
            pos += p_tot
        dup_base = pos + n * 8
        idx_set = set()
        for i in range(n):
            dup_of = struct.unpack_from("<H", meta_bytes, dup_base + i * 2)[0]
            if dup_of != 0xFFFF:
                idx_set.add(i)
                idx_set.add(dup_of)
        step = max(1, n // wasm_limit)
        for i in range(0, n, step):
            idx_set.add(i)
        indices = sorted(idx_set)

    stats = verify_pack(meta_bytes, audio_bytes, wasm_bytes, sample, indices=indices)
    meta_xz = len(lzma.compress(meta_bytes, preset=9 | lzma.PRESET_EXTREME))
    wasm_xz = len(lzma.compress(wasm_bytes, preset=9 | lzma.PRESET_EXTREME))
    print(
        "OGVP_V5_SELFCHECK_PASS: native=%d/%d + v8_wasm_simd128=%d/%d SHA-256 bit-exact "
        "| audio=%s B | meta=%s B (XZ-9e=%s B) | wasm=%s B (XZ-9e=%s B, imports=%d) "
        "| init=%.2fms avg=%.2fms/snd max=%.1fms (%.2f MB/s) wasm_mem=%.2f MB"
        % (
            len(sample), len(sample), stats["verified"], stats["total"],
            f"{len(audio_bytes):,}", f"{len(meta_bytes):,}", f"{meta_xz:,}",
            f"{len(wasm_bytes):,}", f"{wasm_xz:,}", stats["imports"],
            stats["init_ms"], stats["avg_ms"], stats["max_ms"], stats["mb_s"],
            stats["wasm_mem_mb"],
        )
    )
    return 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--selfcheck", action="store_true", help="Build, encode, and verify bit-exact in Node V8 WASM32 SIMD128")
    parser.add_argument("--all", action="store_true", help="Encode ALL staged .ogg files (4,869 SFX) during --selfcheck")
    parser.add_argument("--wasm-limit", type=int, default=200, help="Number of entries to also decode in V8 WASM during --all (0 = all 4,869)")
    parser.add_argument("--zig", default=os.environ.get("ZIG", "zig"))
    args = parser.parse_args()
    raise SystemExit(selfcheck(args.zig, run_all=args.all, wasm_limit=args.wasm_limit) if args.selfcheck else parser.error("use --selfcheck"))
