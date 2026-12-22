"""Offline profile archive contracts. No JVM, browser, or generated game sources required."""

import base64
import io
from pathlib import Path
import re
import unittest
import zlib

from scripts.java_es5_audit import extract_jsbody_blocks


WEB = Path(__file__).resolve().parents[1] / "target_teavm_263/src/main/java/net/minecraft/client/web"

# WebEpkPack.pack("Test-profile.epk", ...) on JDK 25. Includes a multibyte
# filename, binary data with high bits set, a JS mod and a zero-length file.
JAVA_EPK = base64.b64decode(
    "RUFHUEtHJCQGdmVyMi4wEFRlc3QtcHJvZmlsZS5lcGsAEHdlYmNyYWZ0LXByb2ZpbGUAAAGinEgG/gAAAARaeJzz"
    "cHV04UzLzEnVLaksSGVgYBAoT01KLkpMK9EvKMoHSdi5efq48ibn56VlpusfXqlXUlECVMZlvunEZQbG+ob/VmAF"
    "olAFufkpxfoZqTkFqUV6WcVAhXyxWc7dqXmJSTmpKRqaEMWcqbkFJZVQk1iBmMHKztXPRQUA7S0sFDo6OllFRTo+"
)


def source(name):
    return (WEB / (name + ".java")).read_text(encoding="utf-8")


def parse_profile_epk(archive):
    """Read the wide-comment, zlib-compressed v2 format independently of WebEpkPack.unpack."""
    stream = io.BytesIO(archive)

    def read(size):
        data = stream.read(size)
        if size < 0 or len(data) != size:
            raise ValueError("invalid length")
        return data

    def expect(expected):
        if read(len(expected)) != expected:
            raise ValueError(f"expected {expected!r}")

    def number(size):
        return int.from_bytes(read(size), "big")

    def name():
        return read(number(1)).decode("utf-8")

    expect(b"EAGPKG$$")
    expect(b"\x06ver2.0")
    filename = name()
    if read(number(2)) != b"webcraft-profile" or not number(8):
        raise ValueError("invalid comment or timestamp")
    count = number(4)
    expect(b"Z")
    inflater = zlib.decompressobj()
    payload = inflater.decompress(stream.read())
    if not inflater.eof or inflater.unused_data != b":::YEE:>":
        raise ValueError("invalid footer")
    stream = io.BytesIO(payload)
    expect(b"HEAD")
    if name() != "file-type" or read(number(4)) != b"webcraft/profile":
        raise ValueError("wrong file type")
    expect(b">")
    files = {}
    for _ in range(count - 1):
        expect(b"FILE")
        path = name()
        size = number(4)
        crc = number(4)
        data = read(size - 5)
        if path in files or zlib.crc32(data) != crc:
            raise ValueError("duplicate or corrupt file")
        files[path] = data
        expect(b":>")
    expect(b"END$")
    if count != len(files) + 1 or stream.read():
        raise ValueError("wrong record count")
    return filename, files


class ProfileEpkAndVersionTests(unittest.TestCase):
    def assert_ordered(self, text, *fragments):
        for fragment in fragments:
            self.assertIn(fragment, text, f"Missing or out of order: {fragment}")
            text = text.split(fragment, 1)[1]

    def test_first_frame_version(self):
        updater = source("WebUpdater").split("native String currentVersion();")[0]
        script = extract_jsbody_blocks(updater)[-1]["script"]
        self.assert_ordered(script, "window.__webcraftVersion", "window.WebcraftUpdater.currentVersion",
                            "document.querySelector('meta[name=\"webcraft-version\"]')",
                            "meta.content", ".trim()", "window.__webcraftVersion = v", "return v;")
        self.assertIn("return '';", script)
        self.assertNotRegex(script, r"\b(?:let|const)\b|=>|Object\.assign")
        credits = source("CreditsScreen")
        self.assert_ordered(credits, "static String formatVersionLabel(", "rawVersion == null", "rawVersion.trim()",
                            "trimmed.isEmpty()", 'toLowerCase(Locale.ROOT).startsWith("webcraft")',
                            "return trimmed;", 'return "webcraft-" + trimmed;')
        self.assert_ordered(credits, "static void line(", "graphics.text(font, PREFIX, 2, height - 20, color);",
                            "lineFrames++;", "formatVersionLabel(WebUpdater.currentVersion())",
                            "if (!version.isEmpty())", "graphics.text(font, version, 2, height - 30, color);")

    def test_java_archive_in_python_reader(self):
        filename, files = parse_profile_epk(JAVA_EPK)
        self.assertEqual(filename, "Test-profile.epk")
        self.assertEqual(files, {"config/é.txt": b"\x00\x01\x7f\x80\xff",
                                 "config/mods/helper.js": b"enabled()", "empty.txt": b""})
        with self.assertRaisesRegex(ValueError, "footer"):
            parse_profile_epk(JAVA_EPK[:-1])
        offset = JAVA_EPK.index(b"Z") + 1
        raw = zlib.decompress(JAVA_EPK[offset:-8])
        corrupt = raw.replace(b"enabled()", b"changed()")
        with self.assertRaisesRegex(ValueError, "corrupt"):
            parse_profile_epk(JAVA_EPK[:offset] + zlib.compress(corrupt) + JAVA_EPK[-8:])

    def test_writer_layout_and_separate_world_limits(self):
        epk = source("WebEpkPack")
        self.assertIn('V2 = "EAGPKG$$"', epk)
        self.assertIn('FOOTER = ":::YEE:>"', epk)
        self.assertIn('PROFILE_TYPE = "webcraft/profile"', epk)
        # Pin the live writer's field sequence as well as the captured binary above.
        self.assert_ordered(epk, "static byte[] pack(", "header.writeBytes(V2)", 'writeName(header, "ver2.0")',
                            "writeName(header, filename)", '"webcraft-profile".getBytes', "writeShort(comment.length)",
                            "write(comment)", "writeLong(System.currentTimeMillis())", "writeInt(files.size() + 1)",
                            "writeByte('Z')", "new DeflaterOutputStream", 'writeBytes("HEAD")', 'writeName(out, "file-type")',
                            'PROFILE_TYPE.getBytes', "writeInt(type.length)", "write(type)", "writeByte('>')",
                            "WebZipPack.worldPath(", "crc.update(data, 0, data.length)", 'writeBytes("FILE")',
                            "writeName(out, path)", "writeInt(data.length + 5)", "writeInt((int) crc.getValue())",
                            "write(data)", 'writeBytes(":>")', 'writeBytes("END$")', "header.writeBytes(FOOTER)")
        self.assert_ordered(epk, "void writeName(", "getBytes(StandardCharsets.UTF_8)", "encoded.length > 255",
                            "writeByte(encoded.length)", "write(encoded)")
        self.assertIn("unpack(archive, WebZipPack.MAX_TOTAL_BYTES, WebZipPack.MAX_ENTRY_BYTES)", epk)
        pack = source("WebProfilePack")
        self.assertIn("WebEpkPack.unpack(bytes, MAX_ARCHIVE, MAX_ENTRY)", pack)
        for limit, mib in (("MAX_ARCHIVE", 512), ("MAX_ENTRY", 128), ("MAX_MODS", 480),
                           ("MAX_CONFIG", 8), ("MAX_CONFIGS", 64), ("MAX_SKIN", 4)):
            self.assertIn(f"{limit} = {mib} * MIB", pack)

    def test_private_paths_and_storage_allowlist(self):
        pack = source("WebProfilePack")
        required = {"auth-vault", "auth_vault", "webcraft_vault", "ms_token", "microsoft_token", "launcher_accounts",
                    "relay_auth", "oauth", "refresh_token", "access_token", "credentials", ".token", "session_token"}
        denylist = pack.split("String[] SENSITIVE = {")[1].split("};")[0]
        self.assertFalse(required - set(re.findall(r'"([^"]+)"', denylist)))
        self.assert_ordered(pack, "boolean isSensitivePath(", "toLowerCase(Locale.ROOT)", "part : SENSITIVE",
                            ".contains(part)", "return true;")
        self.assert_ordered(pack, "boolean safePath(", "isSensitivePath(path)", "WebZipPack.worldPath(path)",
                            "String normalizeConfigRelativePath(", "!safePath(relative)", "boolean isModFile(",
                            "!safePath(name)")
        for directory in ("mods", "shaderpacks", "world-mods", "weblod"):
            self.assertIn(f'"/{directory}/"', pack)
        self.assertIn("if (directory.equals(MODS)) continue;", pack)
        self.assertIn("if (!accepts(path, data.length)) return;", pack)
        self.assertIn("profile.add(entry.getKey(), entry.getValue())", pack)
        self.assertIn("profile.add(path, data)", pack)
        self.assertNotRegex(pack, r"WebAccountVault|WebRelayAuth|setMicrosoftMode|localStorage\.(?:key|clear)\(")
        keys = set(re.findall(r'"(minecraft(?:_web:|\.)[^"]*)"', pack))
        self.assertEqual(keys, {"minecraft.shaderpack.selected", "minecraft_web:modrinth.installed",
                                "minecraft_web:modrinth.meta"})

    def test_profile_transfer_and_mod_state(self):
        pack = source("WebProfilePack")
        for key in ("schemaVersion", "type", "webcraftVersion", "exportedAt", "username", "skinIndex", "slim",
                    "hasCustomSkin", "selectedShaderPack", "modrinthInstalled", "modrinthMeta"):
            self.assertIn(f'"{key}"', pack)
        self.assertIn("Singleplayer > Import World.", pack)
        self.assertIn("Not a valid Webcraft profile .epk file.", pack)
        self.assertIn("Strictness.STRICT", pack)
        self.assertIn("WebProfile.restoreCustomSkin(", pack)
        self.assertIn("WebProfile.clearCustomSkin()", pack)
        self.assert_ordered(pack, 'OptionsStorage.write(new File("/options.txt")', "mc.options.load()",
                            'OptionsStorage.writeBytes(new File("/servers.dat")')
        self.assert_ordered(pack, 'startsWith("disabled=")', "parseDisabledMods(profile.file(STATE))",
                            "WebMods.beginBatch()", "WebMods.accept(", "disabled.contains(name)",
                            "WebMods.setEnabled(name, false)", "finally", "WebMods.endBatch()")
        self.assert_ordered(pack, "static ImportResult importArchive(", "parseArchive(bytes)", "WebSaves.writeFile(",
                            "installMods(profile)", "WebSaves.flush()", "modsImported > 0 && WebMods.engineNeedsReloadNow()")
        self.assert_ordered(pack, "pickFile(MAX_ARCHIVE", "Minecraft.getInstance().execute(", "importArchive(name,",
                            "callback.accept(result)")
        for part in ("application/octet-stream", "a.download = name", "minecraft-profile-epk-file",
                     "input.accept = '.epk'", "file.size > maxBytes", "reader.readAsArrayBuffer(file)"):
            self.assertIn(part, pack)

    def test_profile_screen(self):
        screen = source("ProfileScreen")
        self.assert_ordered(screen, "int y = this.height - 26;", '"Export .epk"', '"Import .epk"',
                            "WebProfilePack.chooseProfileFile(", "CommonComponents.GUI_DONE")
        self.assert_ordered(screen, "void exportProfile()", "this.saveOfflineEdits()", "WebProfilePack.exportCurrentProfile()")
        self.assert_ordered(screen, "void saveOfflineEdits()", "!this.microsoftTab && this.nameEdit != null",
                            "WebProfile.save(")
        self.assert_ordered(screen, "void onImport(", "result.ok() ? GREEN : RED", "this.skinIndex = WebProfile.skinIndex()",
                            "this.slim = WebProfile.slim()", "this.custom = WebProfile.hasCustomSkin()",
                            "this.nameEdit.setValue(WebProfile.username())", "this.rebuild()", "result.needsReload()",
                            "new ConfirmScreen(", "WebMods.reloadNow()", "setScreen(this)",
                            '"Reload to apply imported mods?"', '"Reload Now"', '"Later"')


if __name__ == "__main__":
    unittest.main()
