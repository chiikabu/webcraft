"""Offline archive fixtures and a JDK 25 integration test against the bootstrapped 26.4.1 client."""

import base64
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
from struct import pack, unpack_from
import subprocess
import tempfile
import unittest
import zipfile
import zlib


if __package__:
    from .buildlib import paths, tools
else:
    from buildlib import paths, tools

ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "target_teavm_263/src/main/java/net/minecraft/client/web"
PACKAGE = "net.minecraft.client.web"
JAR = paths.CLIENT
CLASSES = "target_teavm_263/build/classes/java/main"
V1, V2 = b"EAGPKG!!", b"EAGPKG$$"
R4, R5 = b"Rar!\x1a\x07\x00", b"Rar!\x1a\x07\x01\x00"

# RAR 6.24 "a -ma4/-ma5 -m3 -ts- world.rar Old" with Old/level.dat = level(1343)
# and Old/region/r.-1.1.mca = region(). The level is stored, the region compressed.
# Keep actual RAR output here so Linux CI needs no proprietary compressor.
COMPRESSED = [
    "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",
]


def utf(value):
    return pack(">H", len(value)) + value


def short_name(name):
    return bytes([len(name)]) + name


def epk2(files, method=b"0", kind=b"epk/world188", *, bad_crc=False, compact=False, count=None):
    header = V2 + short_name(b"ver2.0") + short_name(b"world.epk")
    header += (short_name if compact else utf)(b"test") + pack(">QI", 0, len(files) + 1 if count is None else count)
    stream = b"HEAD" + short_name(b"file-type") + pack(">I", len(kind)) + kind + b">"
    for name, data in files.items():
        stream += b"FILE" + short_name(name) + pack(">II", len(data) + 5, zlib.crc32(data) ^ bad_crc) + data + b":>"
    stream += b"END$"
    return header + method + {b"G": gzip.compress, b"Z": zlib.compress, b"0": bytes}[method](stream) + (
        b"" if compact else b":::YEE:>")


def epk1(data, corrupt=False):
    record = utf(b"<file>") + utf(b"level.dat") + hashlib.sha1(data + (b"!" if corrupt else b"")).digest()
    return V1 + utf(b"v1 fixture") + zlib.compress(record + pack(">I", len(data)) + data + utf(b"</file>") + utf(b" end"))


def vint(n):
    return bytes([n]) if n < 128 else bytes([128 | (n & 127)]) + vint(n >> 7)


def rar4(data, name=b"level.dat", flags=0, main=0, method=0x30, size=None):
    def header(tag, flags, extra):
        body = pack("<BHH", tag, flags, 7 + len(extra)) + extra
        return pack("<H", zlib.crc32(body) & 65535) + body
    file = pack("<IIBIIBBHI", len(data), len(data) if size is None else size, 2,
                zlib.crc32(data), 0, 29, method, len(name), 32) + name
    return R4 + header(0x73, main, bytes(6)) + header(0x74, 0x8000 | flags, file) + data + header(0x7b, 0, b"")


def rar5(data, name=b"level.dat", flags=0, info=0, encrypted=False, size=None):
    def header(body):
        body = vint(len(body)) + body
        return pack("<I", zlib.crc32(body)) + body
    if encrypted:
        return R5 + header(b"\4\0\0")
    file = vint(2) + vint(2 | flags) + vint(len(data)) + vint(4) + vint(len(data) if size is None else size)
    file += vint(32) + pack("<I", zlib.crc32(data)) + vint(info) + vint(0) + vint(len(name)) + name
    return R5 + header(b"\1\0\0") + header(file) + data + header(b"\5\0\0")


def zipped(files):
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, data in files.items():
            archive.writestr(name.decode(), data)
    return out.getvalue()


# Write the source NBT independently of the reader. The JDK test decodes the converted
# files with NbtIo and the actual level, dimension and chunk codecs.
def tag(kind, name, data):
    return bytes([kind]) + utf(name.encode()) + data


def compound(name, data):
    return tag(10, name, data + b"\0")


def number(name, n):
    return tag(3, name, pack(">i", n))


def string(name, value):
    return tag(8, name, utf(value.encode()))


def compounds(name, *values):
    return tag(9, name, pack(">BI", 10, len(values)) + b"".join(value + b"\0" for value in values))


def level(version=None, flat=None):
    fields = tag(8, "LevelName", utf(b"Ancient")) + tag(4, "RandomSeed", pack(">q", -5000000000))
    if version is not None:
        fields += number("DataVersion", version)
    if flat is not None:
        fields += string("generatorName", "flat") + string("generatorOptions", flat)
    fields += number("SpawnX", -9) + number("SpawnY", 72) + number("SpawnZ", 515)
    fields += tag(4, "Time", pack(">q", 64000)) + tag(4, "DayTime", pack(">q", 12000))
    fields += number("GameType", 1) + tag(1, "Difficulty", b"\3") + tag(1, "hardcore", b"\1")
    fields += tag(1, "raining", b"\1") + tag(1, "allowCommands", b"\1")
    fields += compound("GameRules", tag(8, "keepInventory", utf(b"true")))
    player = tag(9, "Pos", pack(">BIddd", 6, 3, -8.5, 72, 515.5)) + tag(9, "Rotation", pack(">BIff", 5, 2, 90, 30))
    player += tag(5, "Health", pack(">f", 17)) + number("FoodLevel", 15) + number("Dimension", -1)
    item = tag(2, "id", pack(">h", 264)) + tag(1, "Count", b"\3") + tag(1, "Slot", b"\4")
    armor = tag(2, "id", pack(">h", 310)) + tag(1, "Count", b"\1") + tag(1, "Slot", b"\x67") + tag(2, "Damage", pack(">h", 42))
    player += tag(9, "Inventory", pack(">BI", 10, 2) + item + b"\0" + armor + b"\0")
    return gzip.compress(compound("", compound("Data", fields + compound("Player", player))))


def chunk(broken=False, detailed=False):
    def array(name, data):
        return tag(7, name, pack(">I", len(data)) + data)
    ids, meta, add = bytearray(4096), bytearray(2048), bytearray(2048)
    ids[:8] = bytes([1, 2, 5, 17, 35, 53, 251, 0])
    meta[:4] = bytes([1, 0x52, 0x4e, 11])
    add[3] = 0x10
    ids[8:40] = bytes(range(32))  # > 16 distinct states, including indices across a long boundary
    ids[4095] = 49
    if detailed:
        # Same metadata, different distances. The first log is at the top of section 4.
        ids[3840:3844] = bytes([17, 18, 18, 18])
        ids[3855] = 18  # no wrapping from x=0 to x=15
        ids[64:76] = bytes([63, 137, 52, 219, 138, 117, 116, 84, 176, 26, 144, 54])
        meta[37] = 1
    section = tag(1, "Y", b"\4") + array("Blocks", ids[:5] if broken else ids)
    section += array("Data", meta) + array("Add", add) + array("SkyLight", bytes(2048)) + b"\0"
    biomes = bytearray([4] * 128 + [2] * 128)
    if detailed:
        biomes[15] = 7  # A single river column must survive next to the forest.
    fields = number("xPos", -1) + number("zPos", 32) + array("Biomes", biomes)
    if detailed:
        upper = bytearray(4096)
        upper[:7] = bytes([18] * 7)
        upper[16] = 161
        section += tag(1, "Y", b"\5") + array("Blocks", upper) + b"\0"
        fields += legacy_contents()
    fields += tag(9, "Sections", pack(">BI", 10, 2 if detailed else 1) + section)
    return compound("", compound("Level", fields))


def legacy_contents():
    def stack(item, slot=0, extra=b""):
        return string("id", "minecraft:" + item) + tag(1, "Count", b"\1") + tag(1, "Slot", bytes([slot])) + extra

    def tile(x, name, extra=b""):
        return string("id", name) + number("x", x - 16) + number("y", 64) + number("z", 516) + extra

    def mob(name, extra=b""):
        return (string("id", name) + tag(9, "Pos", pack(">BIddd", 6, 3, -8.5, 65, 516.5))
                + tag(9, "Rotation", pack(">BIff", 5, 2, 90, 0)) + extra)

    sword_tags = compound("display", string("Name", '{"text":"Excalibur","bold":true}'))
    sword_tags += compounds("ench", tag(2, "id", pack(">h", 16)) + number("lvl", 4))
    sword_tags += compounds("Enchantments", string("id", "minecraft:unbreaking") + number("lvl", 2))
    sword_tags += tag(1, "Unbreakable", b"\1") + number("Damage", 23)
    sword = stack("diamond_sword", 7, compound("tag", sword_tags))
    stored = compounds("StoredEnchantments", number("id", 70) + number("lvl", 1))
    book = stack("enchanted_book", 8, compound("tag", stored))
    box = stack("red_shulker_box", 5, compound("tag", compound("BlockEntityTag", compounds("Items", sword, book))))
    sign = string("Text1", '{"text":"Hello","extra":[{"text":" world"}]}') + string("Text2", "plain text")
    sign += string("Text3", '"quoted"') + string("Text4", '{"text":"green","color":"green"}')
    tiles = compounds("TileEntities",
                      tile(0, "Sign", sign), tile(1, "Control", string("Command", "say hello")),
                      tile(2, "MobSpawner", string("EntityId", "CaveSpider") +
                           compounds("SpawnPotentials", string("Type", "Pig") + number("Weight", 3))),
                      tile(3, "ShulkerBox", compounds("Items", box)), tile(4, "Beacon", number("Primary", 1)),
                      tile(5, "BrewingStand", compounds("Items", stack("blaze_powder", 4))),
                      tile(6, "EnchantTable", string("CustomName", "Library")),
                      tile(7, "RecordPlayer", number("Record", 2257)),
                      tile(8, "Banner", number("Base", 1) + compounds("Patterns", string("Pattern", "cr") + number("Color", 4))),
                      tile(9, "Bed", number("color", 11)),
                      tile(10, "Skull", number("SkullType", 3) + compound("Owner", string("Name", "Alex"))),
                      tile(11, "Chest", compounds("Items", box)))
    owner = string("OwnerUUID", "11223344-5566-7788-99aa-bbccddeeff00")
    wolf = owner + tag(4, "UUIDMost", pack(">q", 20)) + tag(4, "UUIDLeast", pack(">q", 50))
    wolf += string("CustomName", "Rex") + tag(1, "Sitting", b"\1")
    trade = compound("buy", stack("emerald")) + compound("sell", book) + number("maxUses", 12)
    villager = number("Profession", 1) + number("CareerLevel", 3) + compound("Offers", compounds("Recipes", trade))
    hanging = number("TileX", -9) + number("TileY", 65) + number("TileZ", 516) + tag(1, "Facing", b"\2")
    return tiles + compounds("Entities", mob("Wolf", wolf), mob("Villager", villager),
                             mob("ArmorStand", compounds("HandItems", sword, b"") + tag(1, "ShowArms", b"\1")),
                             mob("Boat", string("Type", "spruce")), mob("MinecartChest", compounds("Items", box)),
                             mob("ItemFrame", hanging + compound("Item", book)),
                             mob("Painting", hanging + string("Motive", "SkullAndRoses")),
                             mob("minecraft:cow"), mob("Ozelot", owner + number("CatType", 2)), mob("PigZombie"))


def region():
    data = zlib.compress(chunk())
    result = bytearray(12288)
    result[124:128] = pack(">I", 0x201)
    result[8192:8197 + len(data)] = pack(">IB", len(data) + 1, 2) + data
    return bytes(result)


def fixtures(folder):
    modern = level(5141)
    files = {b"level.dat": modern}
    entries = {"expected": modern, "expectedChunk": chunk(), "v1": epk1(modern), "v1bad": epk1(modern, True),
               "v1gz": V1 + gzip.compress(b"<FILE>" + utf(b"level.dat") + pack(">I", len(modern)) + modern + b"</FILE><END>"),
               "compact": epk2(files, compact=True), "crc": epk2(files, bad_crc=True),
               "compactEOF": epk2(files, compact=True, count=1).replace(b"188>FILE", b"188FILE")[:-4],
               "epksize": epk2(files).replace(pack(">I", len(modern) + 5), pack(">I", 33554438), 1),
               "delimiter": epk2(files).replace(b":>END$", b">>END$"),
               "nbtbomb": epk2({b"level.dat": gzip.compress(compound("", tag(7, "Data", pack(">i", 2147483647))))}),
               "count": epk2(files, count=16385), "stored4": rar4(modern), "stored5": rar5(modern),
               "encrypted4": rar4(modern, main=128), "encrypted5": rar5(modern, encrypted=True),
               "split4": rar4(modern, flags=1), "split5": rar5(modern, flags=8),
               "solid4": rar4(modern, main=8), "solid5": rar5(modern, info=64),
               "ppmd": rar4(b"\x80", method=0x33), "size4": rar4(b"", size=33554433),
               "size5": rar5(b"", size=33554433), "zip": zipped(files), "zipbad": zipped(files)[:-5],
               "zipbomb": zipped({b"data": bytes(33554433)}), "zippath": zipped({b"../level.dat": modern}),
               "modernOld": epk2({b"level.dat": level(3000)}), "previous": epk2({b"level.dat": level(5023)}),
               "badlevel": epk2({b"level.dat": b"\x1f\x8b"}),
               "badchunk": epk2({b"level.dat": level(), b"level0/bad.dat": gzip.compress(chunk(True))}),
               "badregion": zipped({b"level.dat": level(1343), b"region/r.-1.1.mca": region()[:-1]}),
               "mca": zipped({b"Old/level.dat": level(1343), b"Old/region/r.-1.1.mca": region()}),
               "loose": epk2({b"Old/level.dat": level(), b"Old/region/1r/7/c.-1.w.dat": gzip.compress(chunk()),
                              b"Old/DIM-1/region/a/b": zlib.compress(chunk()), b"Old/DIM1/region/c": gzip.compress(chunk())}, b"G"),
               "eagler": epk2({b"Old/level.dat": level(), b"Old/level0/ABC.dat": zlib.compress(chunk()),
                               b"Old/level-1/DEF.dat": gzip.compress(chunk()), b"Old/level1/GHI.dat": gzip.compress(chunk())},
                              b"Z", b"epk/world152"),
               "epkmca": epk2({b"Old/level.dat": level(1343), b"Old/region/r.-1.1.mca": region()}, kind=b"epk/world112")}
    for method in "GZ0":
        entries[method] = epk2(files, method.encode())
        # At the wide layout's predicted compression offset the compact archive contains file data.
        compact = epk2({b"padding": method.encode() * 1600, **files}, compact=True)
        wide_method = 25 + 2 + unpack_from(">H", compact, 25)[0] + 12
        assert compact[wide_method:wide_method + 1] == method.encode()
        entries["compact" + method] = compact
        entries["footer" + method] = compact + b":::YEE:>"
    for name, options in (("named", "3;minecraft:bedrock,2*minecraft:dirt,minecraft:grass_block;1;"),
                          ("numeric", "2;7,2x3,2;1;"), ("custom", "2;7,4x1:1,12;2;"),
                          ("customNamed", "3;minecraft:bedrock,4*minecraft:stone:1,minecraft:sand;2;"),
                          ("badflat", "3;bad:block,999999999999999*minecraft:air;2;")):
        entries[name] = epk2({b"Old/level.dat": level(1343, options),
                              b"Old/region/c.-1.w.dat": gzip.compress(chunk(detailed=True)),
                              b"Old/region/.DS_Store": b"metadata", b"Old/region/Thumbs.db": b"data",
                              b"Old/region/r.-1.1.mca.bak": b"backup"})
    # zipfile normalizes backslashes on Windows. Patch equal-length paths after writing.
    distinct = zipped({b"World/level.dat": modern, b"Other/level.dat": modern})
    entries["duplicates"] = distinct.replace(b"Other/level.dat", b"World\\level.dat")
    oversized = zipped(files)
    central = oversized.index(b"PK\1\2")
    entries["hugeCentral"] = oversized[:central+24] + pack("<I", 0xffffffff) + oversized[central+28:]
    cumulative = bytearray(zipped({str(i).encode(): b"one" for i in range(5)}))
    for match in re.finditer(b"PK\1\2", cumulative):
        cumulative[match.start()+24:match.start()+28] = pack("<I", 32 * 1024 * 1024)
    entries["hugeTotal"] = bytes(cumulative)
    local = zipped({b"data": bytes(range(256)) * 1000})
    entries["hugeLocal"] = local[:22] + pack("<I", 33554433) + local[26:]
    entries["duplicateLocal"] = distinct.replace(b"Other/level.dat", b"World\\level.dat", 1)
    forged = bytearray(entries["zipbomb"])
    for offset in (22, forged.index(b"PK\1\2") + 24):
        forged[offset:offset + 4] = pack("<I", 1)
    entries["forgedSizes"] = bytes(forged)
    for i, data in enumerate(COMPRESSED, 4):
        entries[f"compressed{i}"] = base64.b64decode(data)
        damaged = bytearray(entries[f"stored{i}"])
        damaged[damaged.index(modern)] ^= 1
        entries[f"badcrc{i}"] = damaged
    for i, path in enumerate((b"../evil", b"a\\..\\b", b"/abs", b"D:\\evil", b"a\0b")):
        entries[f"e{i}"] = epk2({path: modern})
        entries[f"r{i}"] = rar4(modern, path) if i % 2 else rar5(modern, path)
    for name, data in entries.items():
        (folder / name).write_bytes(data)


class SourceTests(unittest.TestCase):
    def test_single_picker_and_worker_contract(self):
        source = (WEB / "WebWorlds.java").read_text(encoding="utf8")
        self.assertEqual(source.count('importWorldTitleOverride = Component.literal("Import World")'), 1)
        self.assertIn("input.accept = '.zip,.epk,.rar,application/zip,application/x-rar-compressed,application/vnd.rar'", source)
        self.assertIn("WebSavesIpc.importRequest(filename, archive)", source)
        for extension in ("zip", "epk", "rar"):
            self.assertIn(f'endsWith(".{extension}")', source)
        self.assertLess(source.index("WebEpkPack.matches"), source.index("WebZipPack.unzip"))
        self.assertLess(source.index("WebRarPack.matches"), source.index("WebZipPack.unzip"))

    def test_numeric_mapping(self):
        source = (WEB / "WebEpkPack.java").read_text(encoding="utf8")
        table = source.split("String[] BLOCK = {")[1].split("};")[0]
        names = re.findall(r'"([a-z_]+)"', table)
        self.assertEqual(len(names), 256)
        self.assertEqual([names[i] for i in (2, 49, 58, 112, 169, 251, 255)],
                         ["grass_block", "obsidian", "crafting_table", "nether_bricks", "sea_lantern",
                          "white_concrete", "structure_block"])

    def test_archive_layouts(self):
        for method in (b"G", b"Z", b"0"):
            data = epk2({b"test": b"abc"}, method)
            self.assertTrue(data.endswith(b":::YEE:>"))
            stream = data[44:-8]
            self.assertEqual(data[43:44], method)
            raw = {b"G": gzip.decompress, b"Z": zlib.decompress, b"0": bytes}[method](stream)
            self.assertEqual(raw[-26:], b"FILE\4test" + pack(">II", 8, zlib.crc32(b"abc")) + b"abc:>END$")
        self.assertEqual(unpack_from(">I", region(), 124)[0], 513)
        self.assertEqual(zlib.decompress(region()[8197:]), chunk())


ARCHIVE_CHECK = r"""
package net.minecraft.client.web;
import java.util.*;
import java.io.*;
import java.nio.file.*;

class ArchiveCheck {
    static byte[] load(String name) throws IOException { return Files.readAllBytes(Path.of(name)); }
    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    static Map<String,byte[]> decode(byte[] bytes) throws IOException {
        return WebEpkPack.matches(bytes) ? WebEpkPack.unpack(bytes) : WebRarPack.unpack(bytes);
    }
    static void reject(byte[] bytes, String label, String part) throws Exception {
        try { decode(bytes); throw new AssertionError("Accepted " + label); }
        catch (IOException e) {
            if (part != null) check(String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT).contains(part), label + ": " + e);
        }
    }
    public static void main(String... args) throws Exception {
        for (String name : List.of("G","Z","0","compact","compactEOF","compactG","compactZ","compact0",
                                   "footerG","footerZ","footer0","v1","v1gz","stored4","stored5")) {
            byte[] bytes = load(name);
            check(Arrays.equals(decode(bytes).get("level.dat"),load("expected")),name);
            reject(Arrays.copyOf(bytes,bytes.length-1),name,null);
        }
        for (String n : List.of("compressed4","compressed5")) {
            var files = decode(load(n));
            byte[] region = files.get("Old/region/r.-1.1.mca");
            check(files.containsKey("Old/level.dat") && region.length==12288,n);
            try(var stream = new java.util.zip.InflaterInputStream(new ByteArrayInputStream(region,8197,region.length-8197))) {
                check(Arrays.equals(stream.readAllBytes(),load("expectedChunk")),n);
            }
        }
        for (int i=0; i<5; i++) {
            reject(load("e"+i),"epk path","path");
            reject(load("r"+i),"rar path","path");
        }
        for (String name : List.of("encrypted","solid","split","badcrc","size")) {
            for (int i=4; i<=5; i++) reject(load(name+i),name+i,
                name.equals("badcrc") ? "crc32" : name.equals("size") ? "32 mib" : name);
        }
        reject(load("crc"),"epk crc","crc32");
        reject(load("v1bad"),"v1 hash","checksum");
        reject(load("count"),"epk count","count");
        reject(load("epksize"),"epk oversized","32 mib");
        reject(load("delimiter"),"epk record","terminator");
        reject(load("ppmd"),"rar ppmd","ppmd");
        for (String name : List.of("zipbad","zipbomb","zippath","duplicates","hugeCentral","hugeTotal",
                                   "hugeLocal","duplicateLocal","forgedSizes"))
            check(WebZipPack.unzip(load(name),true)==null,name);
        var budget = new WebZipPack.Budget();
        for(int i=0;i<4;i++) budget.reserve(32*1024*1024);
        try { budget.reserve(1); throw new AssertionError("total"); } catch(IOException good) {}
        budget = new WebZipPack.Budget();
        for(int i=0;i<16384;i++) budget.reserve(0);
        try { budget.reserve(0); throw new AssertionError("count"); } catch(IOException good) {}
    }
}
"""

# JDK ZipInputStream.close does not perform the extra read TeaVM makes in closeEntry.
# Instrument only the standalone archive test. The full test compiles the unmodified reader.
ZIP_PROBE = r"""
class ZipProbe extends java.util.zip.ZipInputStream {
    static int opened;
    final InputStream compressed;
    ZipProbe(InputStream source) { super(source); compressed = source; opened++; }
    static boolean cutOff;
    static boolean drained;
    boolean closing;
    @Override public void closeEntry() throws IOException {
        if (closing) drained = true;
        super.closeEntry();
    }
    @Override public void close() throws IOException {
        cutOff = compressed.read() == -1;
        closing = true;
        closeEntry();
        super.close();
    }
    public static void main(String... args) throws Exception {
        for (String name : List.of("hugeCentral", "hugeTotal", "duplicates")) {
            ArchiveCheck.check(WebZipPack.unzip(ArchiveCheck.load(name),true)==null && opened==0, name);
        }
        ArchiveCheck.check(WebZipPack.unzip(ArchiveCheck.load("hugeLocal"),true)==null && opened==1 && cutOff && !drained,
                           "compressed input still readable during close");
        ArchiveCheck.check(WebZipPack.unzip(ArchiveCheck.load("duplicateLocal"),true)==null && opened==2 && cutOff && !drained,
                           "duplicate local member drained on close");
    }
}
"""

# Substituted only after compiling the actual importer against all real dependencies.
# This lets the JVM exercise the same write path as the worker without touching /saves.
MEMORY_SAVES = r"""
package net.minecraft.client.web;
import java.util.*;
class WebSaves {
    static final Map<String,byte[]> saved = new HashMap<>();
    static boolean isSplit() { return false; }
    static byte[] readFile(String name) { return saved.get(name); }
    static void writeFile(String name, byte[] data) { saved.put(name,data); }
    static void flush() {}
}
class WorldModProfile {
    static void deleteConfigOnly(String name) {}
    static void invalidateWorld(String name) {}
}
"""

WORLD_CHECK = r"""
package net.minecraft.client.web;
import java.util.*;
import java.io.*;
import java.util.zip.InflaterInputStream;
import com.mojang.serialization.*;
import net.minecraft.SharedConstants;
import net.minecraft.core.*;
import net.minecraft.core.component.*;
import net.minecraft.core.registries.*;
import net.minecraft.resources.*;
import net.minecraft.nbt.*;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.ItemStackWithSlot;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.npc.villager.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.storage.*;
import static net.minecraft.client.web.ArchiveCheck.*;

class WorldCheck {
    static CompoundTag nbt(byte[] data) throws IOException {
        return NbtIo.readCompressed(new ByteArrayInputStream(data),NbtAccounter.create(1<<22));
    }
    static CompoundTag saved(String name) throws IOException {
        var file = nbt(WebSaves.saved.get("/saves/Old/data/minecraft/" + name + ".dat"));
        check(file.getIntOr("DataVersion",0)==SharedConstants.WORLD_VERSION,name);
        return file.getCompoundOrEmpty("data");
    }
    static CompoundTag readChunk(String folder) throws IOException {
        byte[] region = WebSaves.saved.get("/saves/Old/dimensions/minecraft/"+folder+"/r.-1.1.mca");
        check(region!=null && region.length%4096==0,folder+" region");
        var table = new DataInputStream(new ByteArrayInputStream(region,31*4,4));
        int loc = table.readInt(), pos = (loc>>>8)*4096;
        check(pos>=8192 && pos+(loc&255)*4096<=region.length,"location");
        var in = new DataInputStream(new ByteArrayInputStream(region,pos,region.length-pos));
        int size = in.readInt();
        check(in.readByte()==2 && size+4<=(loc&255)*4096,"zlib");
        return NbtIo.read(new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(in.readNBytes(size-1)))));
    }
    static void verifyEntities(HolderLookup.Provider provider, DynamicOps<Tag> ops) throws Exception {
        var chunk = readChunk("overworld/entities");
        check(chunk.getIntOr("DataVersion",0)==SharedConstants.WORLD_VERSION,"entity version");
        check(ChunkPos.CODEC.parse(ops,chunk.get("Position")).getOrThrow().equals(new ChunkPos(-1,32)),"entity position");
        Map<String, CompoundTag> entities = new HashMap<>();
        for (Tag t : chunk.getListOrEmpty("Entities")) {
            var e = (CompoundTag)t;
            var input = TagValueInput.create(ProblemReporter.DISCARDING,provider,e);
            var type = EntityType.by(input).orElseThrow();
            check(net.minecraft.world.phys.Vec3.CODEC.parse(ops,e.get("Pos")).getOrThrow().x==-8.5,"entity coordinates");
            entities.put(EntityType.getKey(type).getPath(),e);
        }
        check(entities.keySet().equals(Set.of("wolf","cat","villager","armor_stand","cow","zombified_piglin",
            "spruce_boat","chest_minecart","item_frame","painting")),entities.keySet().toString());
        var wolf = entities.get("wolf");
        check(UUIDUtil.CODEC.parse(ops,wolf.get("UUID")).getOrThrow().equals(new UUID(20,50)),"wolf UUID");
        var owner = EntityReference.codec().parse(ops,wolf.get("Owner")).getOrThrow();
        check(owner.getUUID().equals(UUID.fromString("11223344-5566-7788-99aa-bbccddeeff00")),"owner");
        check(wolf.getBooleanOr("Sitting",false) && wolf.getStringOr("CustomName","").equals("Rex"),"wolf");
        var villager = entities.get("villager");
        var data = VillagerData.CODEC.parse(ops,villager.get("VillagerData")).getOrThrow();
        check(data.level()==3 && data.profession().is(VillagerProfession.LIBRARIAN),"profession");
        var offers = MerchantOffers.CODEC.parse(ops,villager.get("Offers")).getOrThrow();
        check(offers.get(0).getResult().is(Items.ENCHANTED_BOOK),"trades");
        var stand = entities.get("armor_stand");
        var equipment = EntityEquipment.CODEC.parse(ops,stand.get("equipment")).getOrThrow();
        check(stand.getBooleanOr("ShowArms",false) && equipment.get(EquipmentSlot.MAINHAND).is(Items.DIAMOND_SWORD),"stand");
        var frame = entities.get("item_frame");
        check(BlockPos.CODEC.parse(ops,frame.get("block_pos")).getOrThrow().equals(new BlockPos(-9,65,516)),"frame");
        check(ItemStack.CODEC.parse(ops,frame.get("Item")).getOrThrow().is(Items.ENCHANTED_BOOK),"frame book");
        check(Direction.LEGACY_ID_CODEC.parse(ops,frame.get("Facing")).getOrThrow()==Direction.NORTH,"frame direction");
        var painting = entities.get("painting");
        check(Direction.LEGACY_ID_CODEC_2D.parse(ops,painting.get("facing")).getOrThrow()==Direction.NORTH,"painting direction");
        var variant = Identifier.CODEC.parse(ops,painting.get("variant")).getOrThrow();
        check(variant.getPath().equals("skull_and_roses") &&
            provider.lookupOrThrow(Registries.PAINTING_VARIANT).get(ResourceKey.create(Registries.PAINTING_VARIANT,variant)).isPresent(),"painting");
        var cart = entities.get("chest_minecart").getListOrEmpty("Items");
        check(ItemStackWithSlot.CODEC.parse(ops,cart.get(0)).getOrThrow().slot()==5,"minecart items");
    }
    static void verifyContents(HolderLookup.Provider provider, DynamicOps<Tag> ops, PalettedContainerFactory factory) throws Exception {
        var chunk = readChunk("overworld/region");
        check(chunk.getStringOr("status", "").equals("minecraft:full"),"converted chunk status");
        var parsed = SerializableChunkData.parse(LevelHeightAccessor.create(-64,384),factory,chunk);
        var lower = parsed.sectionData().stream().filter(s->s.y()==4).findFirst().orElseThrow().chunkSection();
        var upper = parsed.sectionData().stream().filter(s->s.y()==5).findFirst().orElseThrow().chunkSection();
        check(lower.getBiome(14,0,0).is(Biomes.FOREST),"adjacent column");
        check(lower.getBiome(15,0,0).is(Biomes.RIVER) && lower.getBiome(15,15,0).is(Biomes.RIVER),"vertical column");
        for(int i=1;i<=3;i++) check(lower.getBlockState(i,15,0).getValue(BlockStateProperties.DISTANCE)==i,"same-section leaves");
        for(int i=0;i<=6;i++) check(upper.getBlockState(i,0,0).getValue(BlockStateProperties.DISTANCE)==i+1,"cross-section leaves "+i);
        check(lower.getBlockState(15,15,0).getValue(BlockStateProperties.DISTANCE)==7,"isolated leaves");
        check(upper.getBlockState(0,0,1).getValue(BlockStateProperties.DISTANCE)==2,"acacia leaves");
        check(lower.getBlockState(9,0,4).is(BuiltInRegistries.BLOCK.getOptional(Identifier.parse("minecraft:blue_bed")).orElseThrow()),"bed color");
        check(lower.getBlockState(8,0,4).is(BuiltInRegistries.BLOCK.getOptional(Identifier.parse("minecraft:red_banner")).orElseThrow()),"banner base");
        check(lower.getBlockState(10,0,4).is(Blocks.PLAYER_HEAD),"skull");
        Map<String, CompoundTag> tiles = new HashMap<>();
        for (var tile : parsed.blockEntities()) {
            int x = tile.getIntOr("x",0);
            var block = lower.getBlockState(x&15,0,4);
            var loaded = BlockEntity.loadStatic(new BlockPos(x,64,516),block,tile,provider);
            check(loaded!=null && loaded.getType().isValid(block),"tile "+tile);
            if (loaded instanceof CommandBlockEntity cmd) check(cmd.getCommandBlock().getCommand().equals("say hello"),"command");
            tiles.put(tile.getStringOr("id","").substring(10),tile);
        }
        check(tiles.keySet().equals(Set.of("sign","command_block","mob_spawner","shulker_box","beacon","brewing_stand",
              "enchanting_table","jukebox","banner","skull","chest")),tiles.keySet().toString());
        var sign = SignText.CODEC.parse(ops,tiles.get("sign").get("front_text")).getOrThrow();
        check(sign.getMessages(false).stream().map(c->c.getString()).toList()
              .equals(List.of("Hello world","plain text","quoted","green")),"sign messages");
        var spawner = tiles.get("mob_spawner");
        var spawn = SpawnData.CODEC.parse(ops,spawner.get("SpawnData")).getOrThrow();
        check(spawn.entityToSpawn().getStringOr("id","").equals("minecraft:cave_spider"),"spawner mob");
        SpawnData.LIST_CODEC.parse(ops,spawner.get("SpawnPotentials")).getOrThrow();
        check(tiles.get("beacon").getStringOr("primary_effect","").equals("minecraft:speed"),"beacon");
        check(ItemStack.CODEC.parse(ops,tiles.get("jukebox").get("RecordItem")).getOrThrow().is(Items.MUSIC_DISC_CAT),"disc");
        BannerPatternLayers.CODEC.parse(ops,tiles.get("banner").get("patterns")).getOrThrow();
        net.minecraft.world.item.component.ResolvableProfile.CODEC.parse(ops,tiles.get("skull").get("profile")).getOrThrow();
        var boxTag = (CompoundTag)tiles.get("shulker_box").getListOrEmpty("Items").get(0);
        DataComponentPatch.CODEC.parse(ops,boxTag.get("components")).getOrThrow();
        var box = ItemStackWithSlot.CODEC.parse(ops,boxTag).getOrThrow();
        check(box.slot()==5 && box.stack().is(BuiltInRegistries.ITEM.getOptional(Identifier.parse("minecraft:red_shulker_box")).orElseThrow()),"shulker");
        var items = box.stack().get(DataComponents.CONTAINER).itemCopies().toList();
        var sword = items.get(7);
        check(sword.is(Items.DIAMOND_SWORD) && sword.getCustomName().getString().equals("Excalibur"),"sword");
        check(sword.getDamageValue()==23 && sword.has(DataComponents.UNBREAKABLE),"sword components");
        var enchants = provider.lookupOrThrow(Registries.ENCHANTMENT);
        check(sword.get(DataComponents.ENCHANTMENTS).getLevel(enchants.getOrThrow(Enchantments.SHARPNESS))==4,"sharpness");
        check(sword.get(DataComponents.ENCHANTMENTS).getLevel(enchants.getOrThrow(Enchantments.UNBREAKING))==2,"unbreaking");
        check(items.get(8).get(DataComponents.STORED_ENCHANTMENTS).getLevel(enchants.getOrThrow(Enchantments.MENDING))==1,"book");
    }
    static void verifyStates() {
        for (int id=0;id<256;id++) for (int m=0;m<16;m++) {
            var state = WebEpkPack.state(id,m,0);
            var name = Identifier.parse(state.getStringOr("id",""));
            var block = BuiltInRegistries.BLOCK.getOptional(name).orElseThrow(() -> new AssertionError(name));
            var props = state.getCompoundOrEmpty("properties");
            for(String key: props.keySet()) {
                var property = block.getStateDefinition().getProperty(key);
                check(property!=null && property.getValue(props.getStringOr(key,"")).isPresent(),state.toString());
            }
        }
    }
    public static void main(String... args) throws Exception {
        SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        verifyStates();
        var provider = net.minecraft.data.registries.VanillaRegistries.createWorldLookup();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(provider).forEach(p -> p.apply());
        var ops = RegistryOps.create(NbtOps.INSTANCE,provider);
        var biomes = new MappedRegistry<Biome>(Registries.BIOME,Lifecycle.stable());
        provider.lookupOrThrow(Registries.BIOME).listElements().forEach(h -> biomes.register(h.key(),h.value(),RegistrationInfo.BUILT_IN));
        biomes.freeze();
        var factory = PalettedContainerFactory.create(new RegistryAccess.ImmutableRegistryAccess(List.of(biomes)));
        for(String name : List.of("named","numeric","custom","customNamed","badflat")) {
            WebSaves.saved.clear();
            String error = WebWorlds.importArchive("Old.epk",load(name));
            check(error==null,name+" "+error);
            var gen = WorldGenSettings.CODEC.parse(ops,saved("world_gen_settings")).getOrThrow();
            var flat = (FlatLevelSource)gen.dimensions().overworld();
            var layers = flat.settings().getLayersInfo();
            boolean custom = name.startsWith("custom");
            check(layers.size()==4 && layers.get(0).getHeight()==64 && layers.get(0).getBlockState().isAir(),"old min Y");
            check(layers.get(1).getBlockState().is(Blocks.BEDROCK),"bedrock");
            check(layers.get(2).getHeight()==(custom?4:2) && layers.get(2).getBlockState().is(custom?Blocks.GRANITE:Blocks.DIRT),"layer");
            check(layers.get(3).getBlockState().is(custom?Blocks.SAND:Blocks.GRASS_BLOCK),"surface");
            check(flat.getSpawnHeight(LevelHeightAccessor.create(-64,384))==(custom?6:4),"terrain height");
            check(flat.settings().getBiome().is(custom?Biomes.DESERT:Biomes.PLAINS),"flat biome");
            if (name.equals("named")) {
                verifyContents(provider,ops,factory);
                verifyEntities(provider,ops);
            }
        }
        for(String name: List.of("Test.zip","Test.EpK","Test.RAR"))
            check(WebWorlds.folderName(name,"").equals("Test"),name);
        check(WebWorlds.folderName("ignore.rar","dir/Actual/").equals("Actual"),"nested root");
        for(String n: List.of("G","Z","0","v1","zip","stored4","stored5")) {
            WebSaves.saved.clear();
            String error = WebWorlds.importArchive(n.equals("zip") ? "Modern.rar" : "Modern.epk",load(n));
            check(error==null,n+" "+error);
            byte[] level = WebSaves.saved.get("/saves/Modern/level.dat");
            check(Arrays.equals(level,load("expected")),n);
            check(WebEpkPack.readLevel(level).getIntOr("DataVersion",0)==SharedConstants.WORLD_VERSION,n);
        }
        for(String n: List.of("badlevel","nbtbomb","modernOld","previous","badregion","badchunk","encrypted4","encrypted5","crc","count","zipbad")) {
            WebSaves.saved.clear();
            String error = WebWorlds.importArchive("bad.zip",load(n));
            check(error!=null && !error.isBlank() && WebSaves.saved.isEmpty(),n);
        }
        for(String n: List.of("mca","loose","eagler","epkmca","compressed4","compressed5")) {
            WebSaves.saved.clear();
            String error = WebWorlds.importArchive("mislabeled.zip",load(n));
            check(error==null,n+" "+error);
            var level = WebEpkPack.readLevel(WebSaves.saved.get("/saves/Old/level.dat"));
            check(level.getIntOr("DataVersion",0)==SharedConstants.WORLD_VERSION && SharedConstants.WORLD_VERSION==5141,n);
            check(level.getCompoundOrEmpty("Version").getStringOr("Name", "").equals("26.4.1"),n);
            var dyn = new Dynamic<Tag>(ops,level);
            var settings = LevelSettings.parse(dyn,WorldDataConfiguration.DEFAULT);
            var world = PrimaryLevelData.parse(dyn,settings,PrimaryLevelData.SpecialWorldProperty.NONE,Lifecycle.stable());
            check(world.getLevelName().equals("Ancient") && world.isHardcore() && world.getGameType()==GameType.CREATIVE,n);
            check(world.getRespawnData().pos().equals(new BlockPos(-9,72,515)),"spawn");
            check(LevelVersion.parse(dyn).levelDataVersion()==19133,"Anvil");
            var gen = WorldGenSettings.CODEC.parse(ops,saved("world_gen_settings")).getOrThrow();
            check(gen.options().seed()==-5000000000L,"seed");
            net.minecraft.world.level.saveddata.WeatherData.CODEC.parse(ops,saved("weather")).getOrThrow();
            net.minecraft.world.level.gamerules.GameRuleMap.CODEC.parse(ops,saved("game_rules")).getOrThrow();
            net.minecraft.world.clock.PackedClockStates.CODEC.parse(ops,saved("world_clocks")).getOrThrow();
            check(saved("weather").getBooleanOr("raining",false),"weather");
            check(saved("game_rules").getBooleanOr("minecraft:keep_inventory",false),"keep inventory");
            check(saved("world_clocks").getCompoundOrEmpty("minecraft:overworld").getLongOr("total_ticks",0)==12000,"clock");
            var uuid = UUIDUtil.CODEC.parse(ops,level.get("singleplayer_uuid")).getOrThrow();
            var player = nbt(WebSaves.saved.get("/saves/Old/players/data/"+uuid+".dat"));
            check(player.getStringOr("Dimension","").equals("minecraft:the_nether"),"dimension");
            check(player.getIntOr("foodLevel",0)==15 && player.getFloatOr("Health",0)==17,"health");
            var stack = net.minecraft.world.ItemStackWithSlot.CODEC.parse(ops,player.getListOrEmpty("Inventory").get(0)).getOrThrow();
            check(stack.slot()==4 && stack.stack().getCount()==3 && stack.stack().is(net.minecraft.world.item.Items.DIAMOND),"inventory");
            var equipment = player.getCompoundOrEmpty("equipment");
            net.minecraft.world.entity.EntityEquipment.CODEC.parse(ops,equipment).getOrThrow();
            var head = net.minecraft.world.item.ItemStack.CODEC.parse(ops,equipment.get("head")).getOrThrow();
            check(head.is(net.minecraft.world.item.Items.DIAMOND_HELMET) && head.getDamageValue()==42,"armor");
            check(player.getListOrEmpty("Pos").getDoubleOr(0,0)==-8.5 && player.getListOrEmpty("Rotation").getFloatOr(0,0)==90,"player");
            for(String dimension: List.of("overworld","the_nether","the_end")) {
                boolean main = dimension.equals("overworld");
                if (!main && !n.equals("eagler") && !n.equals("loose")) continue;
                var chunk = readChunk(dimension+"/region");
                check(chunk.getIntOr("DataVersion",0)==SharedConstants.WORLD_VERSION && chunk.getIntOr("yPos",1)==(main?-4:0),"chunk version");
                var parsed = SerializableChunkData.parse(LevelHeightAccessor.create(main?-64:0,main?384:256),factory,chunk);
                check(parsed.chunkPos().equals(new ChunkPos(-1,32)) && !parsed.lightCorrect() && parsed.chunkStatus()==ChunkStatus.FULL,"status");
                var section = parsed.sectionData().stream().filter(s->s.y()==4).findFirst().orElseThrow().chunkSection();
                var want = List.of(Blocks.GRANITE,Blocks.GRASS_BLOCK,Blocks.BIRCH_PLANKS,Blocks.SPRUCE_LOG,
                    BuiltInRegistries.BLOCK.getOptional(Identifier.parse("minecraft:red_wool")).orElseThrow(),
                    Blocks.OAK_STAIRS,BuiltInRegistries.BLOCK.getOptional(Identifier.parse("minecraft:blue_concrete")).orElseThrow(),Blocks.STONE);
                for(int i=0;i<8;i++) check(section.getBlockState(i,0,0).is(want.get(i)),"block "+i);
                check(section.getBlockState(15,15,15).is(Blocks.OBSIDIAN),"packed final index");
                check(section.getBlockState(3,0,0).toString().contains("axis=x"),"log axis");
                check(section.getBlockState(5,0,0).toString().contains("half=top"),"stairs");
                check(section.getBiome(0,0,0).is(main?Biomes.FOREST:dimension.equals("the_end")?Biomes.THE_END:Biomes.NETHER_WASTES),"biome");
                if(main) {
                    check(section.getBiome(3,3,7).is(Biomes.FOREST) && section.getBiome(3,3,8).is(Biomes.DESERT),"biome boundary");
                    check(section.getBiome(15,15,15).is(Biomes.DESERT),"biome packing");
                }
            }
        }
    }
}
"""


def java_bin(min_version):
    for directory in (os.getenv("JAVA25_HOME"), Path.home() / "Tools/jdk-25", os.getenv("JAVA_HOME"),
                      "/usr/lib/jvm/java-25-openjdk-amd64", None):
        exe = shutil.which("javac", path=str(Path(directory) / "bin") if directory else None)
        if exe:
            version = subprocess.check_output([exe, "-version"], text=True, stderr=subprocess.STDOUT)
            if int(re.search(r"javac (\d+)", version)[1]) >= min_version:
                return Path(exe).parent
    raise unittest.SkipTest(f"JDK {min_version}+ unavailable")


def client_classpath():
    roots = [ROOT]
    if "WEBCRAFT_BUILD_ROOT" in os.environ:
        roots.insert(0, Path(os.environ["WEBCRAFT_BUILD_ROOT"]))
    for base in roots:
        if not ((base / JAR).is_file() and (base / CLASSES).is_dir()):
            continue
        libraries = [base / CLASSES, base / JAR]
        if (base / "build/mclib-full").is_dir():
            libraries.append(base / "build/mclib-full/*")
        else:
            manifest = json.loads((ROOT / "patches/manifest.json").read_text(encoding="utf-8"))
            game_libs = Path(tools.default_minecraft_dir()) / "libraries"
            libraries.extend(game_libs / rel for rel in manifest["libraries"])
        libraries.extend(p for p in (base / paths.MAVEN).rglob("teavm-jso*.jar")
                         if not p.name.endswith(("-sources.jar", "-javadoc.jar")))
        gradle = Path(os.getenv("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
        for dep in ("org.jspecify/jspecify", "com.google.guava/failureaccess"):
            jars = sorted(p for p in (gradle / dep).rglob("*.jar") if not p.name.endswith(("-sources.jar", "-javadoc.jar")))
            if jars:
                libraries.append(jars[-1])
        return os.pathsep.join(map(str, libraries))
    raise unittest.SkipTest("Bootstrapped Webcraft client unavailable")


class JavaTests(unittest.TestCase):
    def run_check(self, full):
        jdk = java_bin(25 if full else 17)
        dependencies = client_classpath() if full else ""
        with tempfile.TemporaryDirectory() as directory:
            folder = Path(directory)
            fixtures(folder)
            cp = os.pathsep.join([directory, dependencies])
            suffix = ".exe" if os.name == "nt" else ""

            def run(tool, *args):
                cmd = [str(jdk / (tool + suffix)), *map(str, args)]
                proc = subprocess.run(cmd, cwd=folder, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                      text=True, errors="replace", timeout=120)
                if proc.returncode:
                    self.fail(f"{tool} exited {proc.returncode}\n{proc.stdout[-4000:]}")

            def compile_java(*sources):
                run("javac", "-encoding", "UTF-8", "-cp", cp, "-d", directory, *sources)

            def write(name, text):
                (folder / name).write_text(text, encoding="utf8")
                return name

            archive = write("ArchiveCheck.java", ARCHIVE_CHECK + ("" if full else ZIP_PROBE))
            if full:
                compile_java(*(WEB / (name + ".java") for name in
                               ["WebWorlds", "WebZipPack", "WebEpkPack", "WebRarPack"]), archive)
                compile_java(write("Memory.java", MEMORY_SAVES), write("WorldCheck.java", WORLD_CHECK))
            else:
                # No Mojang types on CI. Compile the archive-only portion with a JDK checksum adapter.
                epk = (WEB / "WebEpkPack.java").read_text(encoding="utf8").split("private static final int VERSION")[0]
                epk = re.sub(r"import (?!java\.|net\.minecraft\.client\.web\.mods\.ModJarInspector;)[\w.]+;", "", epk)
                adapter = """package net.minecraft.client.web.mods;
                public class ModJarInspector {
                    public static String sha1Hex(byte[] data) {
                        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-1").digest(data)); }
                        catch (Exception e) { throw new AssertionError(e); }
                    }
                }"""
                zip_source = (WEB / "WebZipPack.java").read_text(encoding="utf8")
                zip_source = zip_source.replace("new java.util.zip.ZipInputStream(", "new ZipProbe(")
                compile_java(WEB / "WebRarPack.java", write("WebZipPack.java", zip_source), write("WebEpkPack.java", epk + "}"),
                             write("Nullable.java", "package org.jspecify.annotations; public @interface Nullable {}"),
                             write("ModJarInspector.java", adapter), archive)
                run("java", "-Xmx256m", "-cp", cp, PACKAGE + ".ZipProbe")
            run("java", "-Xmx256m", "-cp", cp, PACKAGE + ".ArchiveCheck")
            if full:
                run("java", "-Xmx1g", "-cp", cp, PACKAGE + ".WorldCheck")

    def test_archive_readers(self):
        self.run_check(False)

    def test_26_4_1_world_import(self):
        self.run_check(True)


if __name__ == "__main__":
    unittest.main()
