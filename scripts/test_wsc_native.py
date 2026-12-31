"""WSC05 scan parity, compiler cache and portable fallback coverage."""
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import wsc04
import wsc05
import wsc_native


def sized(data):
    return wsc04._encode_uleb(len(data)) + data


class ToolTests(unittest.TestCase):
    def test_modes_and_missing_compiler(self):
        with patch.object(wsc_native, "rustc", return_value=None) as compiler:
            with patch.dict(os.environ, WEBCRAFT_WSC_NATIVE="0"):
                self.assertIsNone(wsc_native.scan(b"\0"))
                compiler.assert_not_called()
            with patch.dict(os.environ, WEBCRAFT_WSC_NATIVE="auto"):
                self.assertIsNone(wsc_native.scan(b"\0"))
            with patch.dict(os.environ, WEBCRAFT_WSC_NATIVE="1"):
                with self.assertRaisesRegex(RuntimeError, "rustc not found"):
                    wsc_native.scan(b"\0")

    def test_auto_fallback_on_build_or_helper_failure(self):
        with patch.dict(os.environ, WEBCRAFT_WSC_NATIVE="auto"):
            with patch.object(wsc_native, "rustc", return_value="rustc"), \
                 patch.object(wsc_native, "_build", side_effect=OSError):
                self.assertIsNone(wsc_native.scan(b"\0"))
            with patch.object(wsc_native, "executable", return_value="scan"), \
                 patch.object(subprocess, "run", side_effect=subprocess.TimeoutExpired("scan", 60)):
                self.assertIsNone(wsc_native.scan(b"\0"))
            for bad in (b"", b"\0"*9, struct.pack("<IIII", 1, 7, 0, 0),
                        struct.pack("<IIII", 1, 7, 100, 0), struct.pack("<IIIIII", 2, 7, 1, 7, 1, 0)):
                with patch.object(wsc_native, "executable", return_value="scan"), \
                     patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 0, bad)):
                    self.assertIsNone(wsc_native.scan(b"\0"*10))

    def test_cache_tracks_source_compiler_and_binary(self):
        def compile_tool(cmd, **kwargs):
            Path(cmd[-1]).write_bytes(b"compiled " + kwargs["input"])

        with tempfile.TemporaryDirectory() as tmp, \
             patch.object(wsc_native, "_SRC", Path(tmp)), \
             patch.object(wsc_native, "_CACHE", Path(tmp)), \
             patch.object(wsc_native, "_version", return_value=b"v1") as version, \
             patch.object(subprocess, "run", side_effect=compile_tool) as compiler:
            src = Path(tmp) / "scan.rs"
            src.write_bytes(b"one")
            first = wsc_native._build("scan", "rustc")
            self.assertEqual(first, wsc_native._build("scan", "rustc"))
            self.assertEqual(compiler.call_count, 1)
            first.write_bytes(b"damaged")
            self.assertEqual(wsc_native._build("scan", "rustc").read_bytes(), b"compiled one")
            src.write_bytes(b"two")
            second = wsc_native._build("scan", "rustc")
            self.assertNotEqual(first, second)
            version.return_value = b"v2"
            self.assertNotEqual(second, wsc_native._build("scan", "rustc"))
            self.assertEqual(compiler.call_count, 4)


    def test_fixed_width_body_size_uleb_is_preserved(self):
        padded = b"\x02\x82\x80\x80\x00\x00\x0b\x82\x80\x80\x00\x00\x0b"
        module = b"\0asm\x01\0\0\0\x0a" + sized(padded)
        flat = wsc05.pack_wsc05(module, bpe_k=0)
        self.assertIsNotNone(flat)
        self.assertEqual(wsc05.unpack_wsc05(flat), module)
        self.assertEqual((struct.unpack_from("<I", flat, 8)[0] >> 8) & 7, 4)

        mixed = b"\x02\x02\x00\x0b\x82\x80\x80\x00\x00\x0b"
        self.assertIsNone(wsc05.pack_wsc05(b"\0asm\x01\0\0\0\x0a" + sized(mixed), bpe_k=0))


class NativeScanTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if wsc_native.executable("scan") is None:
            raise unittest.SkipTest("Native scan disabled or Rust host compiler unavailable")

    def test_scan_immediates_and_ties(self):
        # Include apparent call bytes inside locals, block signatures, SIMD, GC,
        # memory arguments, exception tables and branch labels.
        code = b"\x02" + sized(bytes.fromhex(
            "01 01 63 10   10 8101 14 07   02 64 10 0b   1f 40 02 00 10 12 03 14 0b "
            "fd 0c 10121415101214151012141510121415  fd 54 40 10 12 15  28 40 14 10 "
            "fb 18 01 10 12 14   0e 01 10 15   fc 0a 14 15   11 10 15   0b"
        )) + sized(bytes.fromhex("00 12 01 15 03 fb 06 07 fb 11 03 12 10 01 10 8101 0b"))
        with patch.dict(os.environ, WEBCRAFT_WSC_NATIVE="1"):
            types, calls = wsc_native.scan(code)
        self.assertEqual(list(types.items()), [(7, 2), (3, 2)])
        self.assertEqual(list(calls.items()), [(129, 2), (1, 2)])

    def test_native_rejects_truncated_or_unknown_opcodes(self):
        with patch.dict(os.environ, WEBCRAFT_WSC_NATIVE="1"):
            for bad in ("01 02 00 10", "01 02 00 ff", "01 03 00 fd 0c", "00 00", "ff ff ff ff 10"):
                with self.assertRaisesRegex(RuntimeError, "scan failed"):
                    wsc_native.scan(bytes.fromhex(bad))

    def test_large_module_same_encoded_bytes(self):
        # Exercise both top-128 swap tables, including ties, at the production size threshold.
        refs = b"".join((b"\x10" + wsc04._encode_uleb(i) + b"\x14" + wsc04._encode_uleb(i))
                        for i in reversed(range(132)))
        padding = (b"\xfd\x0c" + bytes(16) + b"\x1a") * 106_000
        code = b"\x01" + sized(b"\0" + refs + padding + b"\x0b")
        module = b"\0asm\x01\0\0\0\x0a" + sized(code)
        with patch.dict(os.environ, WEBCRAFT_WSC_NATIVE="0"):
            reference = wsc05.pack_wsc05(module, bpe_k=0)
        with patch.dict(os.environ, WEBCRAFT_WSC_NATIVE="1"), \
             patch.object(wsc_native, "scan", wraps=wsc_native.scan) as scan:
            packed = wsc05.pack_wsc05(module, bpe_k=0)
            scan.assert_called_once()
        self.assertEqual(packed, reference)
        self.assertEqual(wsc05.unpack_wsc05(packed), module)


if __name__ == "__main__":
    unittest.main()
