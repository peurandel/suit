#!/usr/bin/env python3
"""Minimal unit checks for Suit Studio resourcepack hub security & validation."""

import io
import json
import tempfile
import unittest
import zipfile
from pathlib import Path

import server


class SuitStudioPackTest(unittest.TestCase):
    def test_safe_resolve_rejects_escape(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            self.assertEqual(server.safe_resolve(root, "pack.mcmeta"), root / "pack.mcmeta")
            for bad in ("", "/", "/etc/passwd", "../outside.txt", "a/../../outside.txt"):
                with self.assertRaises(ValueError, msg=bad):
                    server.safe_resolve(root, bad)

    def test_zip_import_unwraps_single_folder_and_blocks_zip_slip(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w") as zf:
                zf.writestr("my_pack/pack.mcmeta", '{"pack":{"pack_format":46,"description":"ok"}}')
                zf.writestr("my_pack/assets/suit/textures/item/core.png", b"\x89PNG\r\n\x1a\n")
            imported = server.import_pack_zip(root, buf.getvalue())
            self.assertEqual(sorted(imported), ["assets/suit/textures/item/core.png", "pack.mcmeta"])
            self.assertTrue((root / "pack.mcmeta").is_file())

            # Export round-trip
            exported = server.export_pack_zip(root)
            with zipfile.ZipFile(io.BytesIO(exported), "r") as zf:
                self.assertIn("pack.mcmeta", zf.namelist())

            # Zip-slip rejected
            bad_buf = io.BytesIO()
            with zipfile.ZipFile(bad_buf, "w") as zf:
                zf.writestr("../escape.txt", "nope")
            with self.assertRaises(ValueError):
                server.import_pack_zip(root, bad_buf.getvalue())

    def test_validate_pack_checks_json_and_broken_refs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            (root / "pack.mcmeta").write_text('{"pack":{"pack_format":46,"description":"t"}}', encoding="utf-8")
            model_file = root / "assets/suit/models/item/core.json"
            model_file.parent.mkdir(parents=True)
            model_file.write_text(json.dumps({
                "parent": "minecraft:item/generated",
                "textures": {"layer0": "suit:item/core"},
            }), encoding="utf-8")
            item_file = root / "assets/suit/items/core.json"
            item_file.parent.mkdir(parents=True)
            item_file.write_text(json.dumps({
                "model": {"type": "minecraft:model", "model": "suit:item/missing_model"}
            }), encoding="utf-8")

            res = server.validate_pack(root)
            self.assertFalse(res["ok"])
            self.assertEqual(len(res["errors"]), 2)

            # Fix both references
            tex_file = root / "assets/suit/textures/item/core.png"
            tex_file.parent.mkdir(parents=True)
            tex_file.write_bytes(b"\x89PNG\r\n\x1a\n")
            item_file.write_text(json.dumps({
                "model": {"type": "minecraft:model", "model": "suit:item/core"}
            }), encoding="utf-8")
            res2 = server.validate_pack(root)
            self.assertTrue(res2["ok"], res2["errors"])


if __name__ == "__main__":
    unittest.main()
