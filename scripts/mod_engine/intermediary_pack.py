"""Build a compact gzipped 1.20.x/1.21.x Intermediary + 1.20.1 Forge SRG -> Mojmap 26.3 mapping pack."""
from __future__ import annotations

import argparse
import gzip
import io
import json
import os
import re
import urllib.request
import zipfile
from pathlib import Path

# Ordered oldest -> newest so newer Mojmap 1.21.11 names always win on shared IDs
# while 1.20.x-only classes/methods/fields remain present in the table.
VERSIONS = ("1.20.1", "1.20.2", "1.20.4", "1.20.6", "1.21.1", "1.21.4", "1.21.8", "1.21.11")
SRG_VERSIONS = (
    (
        "1.20.1",
        "https://maven.minecraftforge.net/de/oceanlabs/mcp/mcp_config/"
        "1.20.1-20230612.114412/mcp_config-1.20.1-20230612.114412.zip",
    ),
)
PACK_FORMAT_MARK = b"\nK\n"
USER_AGENT = "Webcraft/26.3"
PRIMS = {
    "void": "V",
    "boolean": "Z",
    "byte": "B",
    "char": "C",
    "short": "S",
    "int": "I",
    "long": "J",
    "float": "F",
    "double": "D",
}
RENAME_263 = {
    "net/minecraft/resources/ResourceLocation": "net/minecraft/resources/Identifier",
    "net/minecraft/resources/ResourceLocation$Serializer": "net/minecraft/resources/Identifier$Serializer",
    "net/minecraft/client/gui/GuiGraphics": "net/minecraft/client/gui/GuiGraphicsExtractor",
    "net/minecraft/server/packs/AbstractPackResources": "net/minecraft/server/packs/AbstractPackMetadataResources",
    "net/minecraft/server/packs/CompositePackResources": "net/minecraft/server/packs/OverlayedPackResources",
    "net/minecraft/server/packs/metadata/MetadataSectionSerializer": "net/minecraft/server/packs/metadata/MetadataSectionType",
    "net/minecraft/client/renderer/block/model/ItemTransform": "net/minecraft/client/resources/model/cuboid/ItemTransform",
    "net/minecraft/client/renderer/block/model/ItemTransform$Deserializer": "net/minecraft/client/resources/model/cuboid/ItemTransform$Deserializer",
    "net/minecraft/client/renderer/block/model/ItemTransforms": "net/minecraft/client/resources/model/cuboid/ItemTransforms",
    "net/minecraft/client/renderer/block/model/ItemTransforms$Deserializer": "net/minecraft/client/resources/model/cuboid/ItemTransforms$Deserializer",
    "net/minecraft/util/FastColor": "net/minecraft/util/ARGB",
    "net/minecraft/util/FastColor$ARGB32": "net/minecraft/util/ARGB",
    "net/minecraft/client/renderer/LightTexture": "net/minecraft/util/LightCoordsUtil",
    "net/minecraft/world/level/BlockAndTintGetter": "net/minecraft/client/renderer/block/BlockAndTintGetter",
    "net/minecraft/advancements/criterion/EntityPredicate": "net/minecraft/advancements/predicates/entity/EntityPredicate",
    "net/minecraft/advancements/criterion/EntityPredicate$Builder": "net/minecraft/advancements/predicates/entity/EntityPredicate$Builder",
    "net/minecraft/advancements/criterion/MinMaxBounds": "net/minecraft/advancements/predicates/MinMaxBounds",
    "net/minecraft/advancements/criterion/MinMaxBounds$Doubles": "net/minecraft/advancements/predicates/MinMaxBounds$Doubles",
    "net/minecraft/advancements/criterion/MinMaxBounds$Ints": "net/minecraft/advancements/predicates/MinMaxBounds$Ints",
    "net/minecraft/advancements/criterion/NbtPredicate": "net/minecraft/advancements/predicates/NbtPredicate",
    "net/minecraft/advancements/criterion/SimpleCriterionTrigger": "net/minecraft/advancements/triggers/SimpleCriterionTrigger",
    "net/minecraft/advancements/criterion/SimpleCriterionTrigger$SimpleInstance": "net/minecraft/advancements/triggers/SimpleCriterionTrigger$SimpleInstance",
    "net/minecraft/resources/HolderSetCodec": "net/minecraft/core/registries/codec/HolderSetCodec",
    "net/minecraft/core/cauldron/CauldronInteraction$InteractionMap": "net/minecraft/core/cauldron/CauldronInteraction$Dispatcher",
    "net/minecraft/client/renderer/RenderType": "net/minecraft/client/renderer/rendertype/RenderType",
    "net/minecraft/world/item/crafting/SimpleCraftingRecipeSerializer": "net/minecraft/world/item/crafting/RecipeSerializer",
}
BLAZE3D_TO_RENDERPEARL_RE = re.compile(
    r"^com/mojang/blaze3d/(?:"
    r"pipeline/(RenderPipeline(?:\$(?:Builder|Snippet))?|CompiledRenderPipeline(?:\$Pending)?|"
    r"ShaderSource(?:\$CachedIncludeSource)?|BlendEquation|BlendFactor|BlendFunction|BlendOp|"
    r"ColorTargetState(?:\$WriteMask)?|CompareOp|DepthStencilState|IndexType|PolygonMode|"
    r"PrimitiveTopology|ShaderType|UniformType|BindGroupLayout(?:\$(?:Builder|UniformDescription))?)"
    r"|textures/(AddressMode|FilterMode|GpuSampler|GpuTexture(?:\$Usage)?|GpuTextureView|TextureFormat|GpuFormat)"
    r"|buffers/(GpuBuffer(?:\$Usage)?|GpuBufferSlice(?:\$MappedView)?|TransientMemory)"
    r"|vertex/(VertexFormat(?:\$Builder)?|VertexFormatElement)"
    r"|systems/(RenderPass(?:\$(?:Draw|RenderArea|UniformUploader))?|CommandEncoder|GpuFence|GpuQuery|GpuQueryPool|GpuDevice)"
    r")$"
)


def _remap_263_class(name: str) -> str:
    if name in RENAME_263:
        return RENAME_263[name]
    m = BLAZE3D_TO_RENDERPEARL_RE.match(name)
    if not m:
        return name
    p, t, b, v, s = m.groups()
    base = "com/mojang/renderpearl/api/"
    if p:
        return base + "pipeline/" + p
    if t:
        return base + ("GpuFormat" if t in ("TextureFormat", "GpuFormat") else "textures/" + t)
    if b:
        return base + "buffers/" + b
    if v:
        return base + "vertex/" + v
    if s:
        return base + ("device/GpuDevice" if s == "GpuDevice" else "commands/" + s)
    return name


def _fetch_bytes(url: str, timeout: int) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read()


def _parse_tsrg_srg(
    tsrg_text: str,
    obf_to_moj_mth: dict[tuple[str, str, str], str],
    obf_to_moj_fld: dict[tuple[str, str], str],
    srg_meth_map: dict[int, str],
    srg_fld_map: dict[int, str],
) -> None:
    cur_c_obf: str | None = None
    for line in tsrg_text.splitlines():
        if not line or line.startswith("tsrg2 "):
            continue
        if not line.startswith("\t"):
            cur_c_obf = line.split(" ", 1)[0]
        elif not line.startswith("\t\t") and cur_c_obf is not None:
            parts = line[1:].split(" ")
            if len(parts) >= 3 and parts[1].startswith("("):
                obf_m, obf_desc, srg_m = parts[0], parts[1], parts[2]
                if srg_m.startswith("m_") and srg_m.endswith("_") and srg_m[2:-1].isdigit():
                    moj_m = obf_to_moj_mth.get((cur_c_obf, obf_m, obf_desc))
                    if moj_m and not moj_m.startswith("<"):
                        srg_meth_map[int(srg_m[2:-1])] = moj_m
            elif len(parts) >= 2:
                obf_f, srg_f = parts[0], parts[1]
                if srg_f.startswith("f_") and srg_f.endswith("_") and srg_f[2:-1].isdigit():
                    moj_f = obf_to_moj_fld.get((cur_c_obf, obf_f))
                    if moj_f:
                        srg_fld_map[int(srg_f[2:-1])] = moj_f


def build_pack_bytes(
    versions: tuple[str, ...] = VERSIONS,
    srg_versions: tuple[tuple[str, str], ...] = SRG_VERSIONS,
    timeout: int = 25,
) -> bytes:
    manifest = json.loads(
        _fetch_bytes("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json", timeout)
    )
    by_id = {v["id"]: v["url"] for v in manifest["versions"]}
    srg_by_ver = dict(srg_versions)

    cls_map: dict[str, str] = {}
    meth_map: dict[int, str] = {}
    fld_map: dict[int, str] = {}
    comp_map: dict[int, str] = {}
    srg_meth_map: dict[int, str] = {}
    srg_fld_map: dict[int, str] = {}

    for ver in versions:
        if ver not in by_id:
            continue
        vmeta = json.loads(_fetch_bytes(by_id[ver], timeout))
        pg_text = _fetch_bytes(vmeta["downloads"]["client_mappings"]["url"], timeout).decode("utf-8")
        pg_lines = pg_text.splitlines()
        obf_to_moj_cls: dict[str, str] = {}
        moj_to_obf_cls: dict[str, str] = {}
        for line in pg_lines:
            if not line or line.startswith("#") or line.startswith(" "):
                continue
            left, right = line.split(" -> ")
            moj = left.strip().replace(".", "/")
            obf = right.rstrip(":").strip().replace(".", "/")
            obf_to_moj_cls[obf] = moj
            moj_to_obf_cls[moj] = obf

        def type_to_obf_desc(t: str) -> str:
            arr = ""
            while t.endswith("[]"):
                arr += "["
                t = t[:-2]
            if t in PRIMS:
                return arr + PRIMS[t]
            moj = t.replace(".", "/")
            return arr + "L" + moj_to_obf_cls.get(moj, moj) + ";"

        obf_to_moj_fld: dict[tuple[str, str], str] = {}
        obf_to_moj_mth: dict[tuple[str, str, str], str] = {}
        cur_obf = None
        for line in pg_lines:
            if not line or line.startswith("#"):
                continue
            if not line.startswith(" "):
                cur_obf = line.split(" -> ")[1].rstrip(":").strip().replace(".", "/")
            else:
                s = line.strip()
                left, obf_name = s.split(" -> ")
                if "(" in left:
                    if ":" in left.split(" ")[0]:
                        left = left.split(":", 2)[2]
                    ret_t, rest = left.split(" ", 1)
                    mname, args_s = rest.split("(", 1)
                    args_desc = "".join(type_to_obf_desc(a) for a in args_s[:-1].split(",") if a)
                    obf_to_moj_mth[(cur_obf, obf_name, "(" + args_desc + ")" + type_to_obf_desc(ret_t))] = mname
                else:
                    _, fname = left.split(" ", 1)
                    obf_to_moj_fld[(cur_obf, obf_name)] = fname

        inter_url = f"https://maven.fabricmc.net/net/fabricmc/intermediary/{ver}/intermediary-{ver}-v2.jar"
        zbytes = _fetch_bytes(inter_url, timeout)
        tiny = zipfile.ZipFile(io.BytesIO(zbytes)).read("mappings/mappings.tiny").decode("utf-8")
        cur_c_obf = None
        for line in tiny.splitlines():
            if line.startswith("c\t"):
                parts = line.split("\t")
                cur_c_obf = parts[1]
                inter_c = parts[2]
                moj_c = obf_to_moj_cls.get(cur_c_obf)
                if moj_c:
                    key = inter_c[14:] if inter_c.startswith("net/minecraft/") else inter_c
                    cls_map[key] = _remap_263_class(moj_c)
            elif line.startswith("\tm\t"):
                parts = line.split("\t")
                obf_desc, obf_m, inter_m = parts[2], parts[3], parts[4]
                if inter_m.startswith("method_"):
                    moj_m = obf_to_moj_mth.get((cur_c_obf, obf_m, obf_desc))
                    if moj_m:
                        meth_map[int(inter_m[7:])] = moj_m
                elif inter_m.startswith("comp_"):
                    moj_m = obf_to_moj_mth.get((cur_c_obf, obf_m, obf_desc))
                    if moj_m:
                        comp_map[int(inter_m[5:])] = moj_m
            elif line.startswith("\tf\t"):
                parts = line.split("\t")
                obf_f, inter_f = parts[3], parts[4]
                if inter_f.startswith("field_"):
                    moj_f = obf_to_moj_fld.get((cur_c_obf, obf_f))
                    if moj_f:
                        fld_map[int(inter_f[6:])] = moj_f
                elif inter_f.startswith("comp_"):
                    moj_f = obf_to_moj_fld.get((cur_c_obf, obf_f))
                    if moj_f:
                        comp_map.setdefault(int(inter_f[5:]), moj_f)

        srg_url = srg_by_ver.get(ver)
        if srg_url:
            mcp_bytes = _fetch_bytes(srg_url, timeout)
            tsrg_text = zipfile.ZipFile(io.BytesIO(mcp_bytes)).read("config/joined.tsrg").decode("utf-8")
            _parse_tsrg_srg(tsrg_text, obf_to_moj_mth, obf_to_moj_fld, srg_meth_map, srg_fld_map)

    lines = ["C"]
    for k in sorted(cls_map):
        v = cls_map[k]
        if v.startswith("net/minecraft/"):
            v = "~" + v[14:]
        elif v.startswith("com/mojang/"):
            v = "^" + v[11:]
        lines.append(f"{k}\t{v}")
    lines.append("M")
    for k in sorted(meth_map):
        lines.append(f"{k}\t{meth_map[k]}")
    lines.append("F")
    for k in sorted(fld_map):
        lines.append(f"{k}\t{fld_map[k]}")
    lines.append("S")
    for k in sorted(srg_meth_map):
        lines.append(f"{k}\t{srg_meth_map[k]}")
    lines.append("G")
    for k in sorted(srg_fld_map):
        lines.append(f"{k}\t{srg_fld_map[k]}")
    lines.append("K")
    for k in sorted(comp_map):
        lines.append(f"{k}\t{comp_map[k]}")
    raw = ("\n".join(lines) + "\n").encode("utf-8")
    return gzip.compress(raw, compresslevel=9, mtime=0)


def _is_current_pack(data: bytes) -> bool:
    if len(data) <= 10000:
        return False
    try:
        raw = gzip.decompress(data)
    except Exception:
        return False
    return PACK_FORMAT_MARK in raw


def ensure_pack(out_path: Path, cache_path: Path | None = None) -> Path | None:
    if cache_path and cache_path.is_file():
        cached = cache_path.read_bytes()
        if _is_current_pack(cached):
            data = cached
        else:
            data = None
    else:
        data = None
    if data is None:
        data = build_pack_bytes()
        if cache_path:
            cache_path.parent.mkdir(parents=True, exist_ok=True)
            tmp = cache_path.with_suffix(".tmp")
            tmp.write_bytes(data)
            os.replace(tmp, cache_path)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_out = out_path.with_suffix(".tmp")
    tmp_out.write_bytes(data)
    os.replace(tmp_out, out_path)
    return out_path


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--cache", type=Path, default=None)
    args = ap.parse_args()
    p = ensure_pack(args.out, args.cache)
    print(f"wrote {p} ({p.stat().st_size / 1024:.1f} KB gzipped)")


if __name__ == "__main__":
    main()
