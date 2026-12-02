#!/usr/bin/env python3
"""Unit tests for scripts/code_map.py (stdlib unittest, zero external deps)."""

from __future__ import annotations

import io
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
import sys

SCRIPTS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPTS_DIR))

import code_map  # noqa: E402


class CodeMapParserTests(unittest.TestCase):
    def test_strip_comments_strings_and_nested_blocks(self) -> None:
        src = (
            'class A {\n'
            '    /* outer /* nested } */ still comment */\n'
            '    val s = "not a } or fun fake()"\n'
            '    val raw = """\n'
            '        fun fakeInsideRaw() { }\n'
            '    """\n'
            '    // fun fakeLineComment() {\n'
            '    fun real(x: Int = 1): Int {\n'
            '        return x\n'
            '    }\n'
            '}\n'
        )
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            f = root / "Sample.kt"
            f.write_text(src, encoding="utf-8")
            syms = code_map.parse_file(f, root)

        names = [(s.kind, s.qualified_name, s.start_line, s.end_line) for s in syms]
        self.assertEqual(
            names,
            [
                ("class", "A", 1, 11),
                ("fun", "A.real", 8, 10),
            ],
        )

    def test_default_param_equals_preserved_in_signature(self) -> None:
        src = (
            "class Svc {\n"
            "    suspend fun run(\n"
            "        a: Int = 10,\n"
            "        b: String? = null\n"
            "    ): Boolean {\n"
            "        return a > 0\n"
            "    }\n"
            "    fun shortExpr(x: Int = 1): Int = x + 1\n"
            "}\n"
        )
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            f = root / "Svc.kt"
            f.write_text(src, encoding="utf-8")
            syms = code_map.parse_file(f, root)

        by_name = {s.name: s for s in syms}
        self.assertIn("b: String? = null", by_name["run"].signature)
        self.assertIn("): Boolean", by_name["run"].signature)
        self.assertEqual((by_name["run"].start_line, by_name["run"].end_line), (2, 7))
        self.assertEqual((by_name["shortExpr"].start_line, by_name["shortExpr"].end_line), (8, 8))
        self.assertTrue(by_name["shortExpr"].signature.endswith("): Int"))

    def test_sql_migration_parsing(self) -> None:
        src = (
            "CREATE TABLE IF NOT EXISTS demo_items (\n"
            "    id UUID PRIMARY KEY\n"
            ");\n"
            "ALTER TABLE demo_items ADD COLUMN note TEXT;\n"
            "CREATE INDEX idx_demo_note ON demo_items (note);\n"
            "CREATE OR REPLACE FUNCTION touch_demo() RETURNS TRIGGER AS $$\n"
            "BEGIN\n"
            "    RETURN NEW;\n"
            "END;\n"
            "$$ LANGUAGE plpgsql;\n"
        )
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            f = root / "V99__demo.sql"
            f.write_text(src, encoding="utf-8")
            syms = code_map.parse_file(f, root)

        got = [(s.kind, s.name, s.start_line, s.end_line) for s in syms]
        self.assertEqual(
            got,
            [
                ("table", "demo_items", 1, 3),
                ("alter", "demo_items", 4, 4),
                ("index", "idx_demo_note", 5, 5),
                ("function", "touch_demo", 6, 10),
            ],
        )

    def test_usages_groups_by_enclosing_function_and_skips_comments(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            (root / "settings.gradle.kts").write_text("", encoding="utf-8")
            mod = root / "mod-a" / "src" / "main" / "kotlin"
            mod.mkdir(parents=True)
            (mod / "Alpha.kt").write_text(
                "import foo.targetCall\n"
                "class Alpha {\n"
                "    // targetCall in comment\n"
                "    fun caller() {\n"
                '        val msg = "targetCall in string"\n'
                "        targetCall(42)\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )

            buf = io.StringIO()
            old_env = code_map.os.environ.get("SUIT_REPO_ROOT")
            code_map.os.environ["SUIT_REPO_ROOT"] = str(root)
            try:
                with redirect_stdout(buf):
                    rc = code_map.main(["usages", "targetCall"])
            finally:
                if old_env is None:
                    code_map.os.environ.pop("SUIT_REPO_ROOT", None)
                else:
                    code_map.os.environ["SUIT_REPO_ROOT"] = old_env

            out = buf.getvalue()
            self.assertEqual(rc, 0)
            self.assertIn("in Alpha.caller:", out)
            self.assertIn("L6", out)
            self.assertNotIn("in comment", out)
            self.assertNotIn("in string", out)
            self.assertNotIn("import foo.targetCall", out)

    def test_real_repo_smoke(self) -> None:
        root = code_map.find_repo_root()
        buf = io.StringIO()
        with redirect_stdout(buf):
            rc = code_map.main(["symbol", "ZoneService.rechargeShieldBattery"])
        self.assertEqual(rc, 0)
        self.assertIn("ZoneService.kt:", buf.getvalue())

        buf_inv = io.StringIO()
        with redirect_stdout(buf_inv):
            rc_inv = code_map.main(["invariants", "INV-ZONE-004"])
        self.assertEqual(rc_inv, 0)
        self.assertIn("INV-ZONE-004", buf_inv.getvalue())


if __name__ == "__main__":
    unittest.main()
