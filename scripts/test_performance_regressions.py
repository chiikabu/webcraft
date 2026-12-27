"""Focused regression tests for resource-bounded performance helpers."""

import sys
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import serve_minecraft_web as server


class CompressionScheduling(unittest.TestCase):
    def test_large_inputs_cap_default_compressor_workers(self):
        """Large snapshots use two workers to avoid concurrent memory spikes."""
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "classes.pack").write_bytes(b"x" * 1_000_000)
            observed = []
            real_executor = server.concurrent.futures.ThreadPoolExecutor

            def executor(*args, **kwargs):
                observed.append(kwargs.get("max_workers"))
                return real_executor(*args, **kwargs)

            with patch.object(server, "compression_plan", return_value=(object(), [])), \
                    patch.object(server, "compress_cached", return_value=b"packed"), \
                    patch.object(server.concurrent.futures, "ThreadPoolExecutor", side_effect=executor):
                server.precompress(root)

            self.assertEqual(observed, [2])
            self.assertEqual((root / "classes.pack.gz").read_bytes(), b"packed")
            self.assertEqual((root / "classes.pack.br").read_bytes(), b"packed")
            self.assertEqual((root / "classes.pack.zst").read_bytes(), b"packed")


if __name__ == "__main__":
    unittest.main()
