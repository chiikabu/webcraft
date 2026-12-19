"""Unit tests for 1.20.x/1.21.x Intermediary + 1.20.1 Forge SRG mapping pack helpers."""
from __future__ import annotations

import gzip
import sys
import unittest
from pathlib import Path

MOD_ENGINE_DIR = Path(__file__).resolve().parent / "mod_engine"
if str(MOD_ENGINE_DIR) not in sys.path:
    sys.path.insert(0, str(MOD_ENGINE_DIR))

import intermediary_pack


class IntermediaryPackTest(unittest.TestCase):
    def test_versions_ordered_oldest_to_newest_with_120_and_121(self) -> None:
        self.assertIn("1.20.1", intermediary_pack.VERSIONS)
        self.assertIn("1.20.4", intermediary_pack.VERSIONS)
        self.assertIn("1.21.11", intermediary_pack.VERSIONS)
        self.assertLess(
            intermediary_pack.VERSIONS.index("1.20.1"),
            intermediary_pack.VERSIONS.index("1.21.11"),
        )
        self.assertTrue(any(v == "1.20.1" for v, _ in intermediary_pack.SRG_VERSIONS))

    def test_parse_tsrg_srg_extracts_methods_and_fields(self) -> None:
        tsrg = "\n".join([
            "tsrg2 obf srg id",
            "net/minecraft/a net/minecraft/src/C_1_ 1",
            "\ta f_21345_ 21345",
            "\t<init> ()V <init> 10",
            "\tb ()V m_8099_ 8099",
            "\t\tstatic",
            "\t\t0 o p_1_ 1",
            "\tc (I)Z m_9001_ 9001",
        ])
        obf_to_moj_mth = {
            ("net/minecraft/a", "b", "()V"): "registerGoals",
            ("net/minecraft/a", "c", "(I)Z"): "canAttack",
        }
        obf_to_moj_fld = {
            ("net/minecraft/a", "a"): "goalSelector",
        }
        srg_m: dict[int, str] = {}
        srg_f: dict[int, str] = {}
        intermediary_pack._parse_tsrg_srg(tsrg, obf_to_moj_mth, obf_to_moj_fld, srg_m, srg_f)
        self.assertEqual(srg_m, {8099: "registerGoals", 9001: "canAttack"})
        self.assertEqual(srg_f, {21345: "goalSelector"})

    def test_is_current_pack_requires_comp_section(self) -> None:
        old_raw = ("C\n" + "class_1\t~Foo\n" * 1500).encode("utf-8")
        old_gz = gzip.compress(old_raw, mtime=0)
        new_raw = old_raw + b"S\n8099\tregisterGoals\nG\n21345\tgoalSelector\nK\n123\tvalue\n"
        new_gz = gzip.compress(new_raw, mtime=0)
        # Pad raw bytes with varied keys so gzip exceeds the >10KB sanity floor
        varied = ("C\n" + "".join(f"class_{i}\t~pkg_{i % 97}/Cls{i}_{i * 7919}\n" for i in range(2500))).encode("utf-8")
        old_big = gzip.compress(varied + b"S\n8099\tregisterGoals\nG\n21345\tgoalSelector\n", mtime=0)
        new_big = gzip.compress(varied + b"S\n8099\tregisterGoals\nG\n21345\tgoalSelector\nK\n123\tvalue\n", mtime=0)
        self.assertGreater(len(old_big), 10000)
        self.assertFalse(intermediary_pack._is_current_pack(old_big))
        self.assertTrue(intermediary_pack._is_current_pack(new_big))
        self.assertFalse(intermediary_pack._is_current_pack(old_gz))
        self.assertFalse(intermediary_pack._is_current_pack(new_gz))

    def test_rename_263_includes_core_121_class_renames(self) -> None:
        r = intermediary_pack.RENAME_263
        self.assertEqual(r["net/minecraft/util/FastColor"], "net/minecraft/util/ARGB")
        self.assertEqual(r["net/minecraft/util/FastColor$ARGB32"], "net/minecraft/util/ARGB")
        self.assertEqual(r["net/minecraft/client/renderer/LightTexture"], "net/minecraft/util/LightCoordsUtil")
        self.assertEqual(
            r["net/minecraft/world/item/crafting/SimpleCraftingRecipeSerializer"],
            "net/minecraft/world/item/crafting/RecipeSerializer",
        )


if __name__ == "__main__":
    unittest.main()
