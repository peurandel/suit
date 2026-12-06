#!/usr/bin/env python3
"""Unit and HTTP tests for Suit Studio security, validation, and runner lifecycle."""

import http.client
import io
import json
import os
import struct
import tempfile
import threading
import tracemalloc
import unittest
import zipfile
from http.server import ThreadingHTTPServer
from pathlib import Path
from unittest import mock

import server


class SuitStudioPackTest(unittest.TestCase):
    def test_safe_resolve_rejects_escape(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            self.assertEqual(server.safe_resolve(root, "pack.mcmeta"), root / "pack.mcmeta")
            for bad in ("", ".", "/", "/etc/passwd", "../outside.txt", "a/../../outside.txt"):
                with self.assertRaises(ValueError, msg=bad):
                    server.safe_resolve(root, bad)

    def test_zip_import_unwraps_single_folder_and_blocks_zip_slip(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w") as zf:
                zf.writestr("my_pack/pack.mcmeta", '{"pack":{"pack_format":97,"min_format":[97,0],"max_format":[97,1],"description":"ok"}}')
                zf.writestr("my_pack/assets/suit/textures/item/core.png", b"\x89PNG\r\n\x1a\n")
            imported = server.import_pack_zip(root, buf.getvalue())
            self.assertEqual(sorted(imported), ["assets/suit/textures/item/core.png", "pack.mcmeta"])
            self.assertTrue((root / "pack.mcmeta").is_file())

            exported = server.export_pack_zip(root)
            with zipfile.ZipFile(io.BytesIO(exported), "r") as zf:
                self.assertIn("pack.mcmeta", zf.namelist())

            # Mid-ZIP rejection must not overwrite pre-existing files.
            original_mcmeta = (root / "pack.mcmeta").read_text(encoding="utf-8")
            bad_buf = io.BytesIO()
            with zipfile.ZipFile(bad_buf, "w") as zf:
                zf.writestr("pack.mcmeta", '{"corrupted":true}')
                zf.writestr("../escape.txt", "nope")
            with self.assertRaises(ValueError):
                server.import_pack_zip(root, bad_buf.getvalue())
            self.assertEqual((root / "pack.mcmeta").read_text(encoding="utf-8"), original_mcmeta)

            # File/directory collision inside ZIP must also reject cleanly without partial writes.
            collide_buf = io.BytesIO()
            with zipfile.ZipFile(collide_buf, "w") as zf:
                zf.writestr("pack.mcmeta", '{"corrupted":true}')
                zf.writestr("assets/suit", "file-blocks-dir")
                zf.writestr("assets/suit/nested.json", "{}")
            with self.assertRaises(ValueError):
                server.import_pack_zip(root, collide_buf.getvalue())
            self.assertEqual((root / "pack.mcmeta").read_text(encoding="utf-8"), original_mcmeta)

            # Malicious wrapper prefixes ("../" and "/") must never be stripped into valid imports.
            for bad_entries in (
                [("../pack.mcmeta", "{}"), ("../evil.txt", "boom")],
                [("/pack.mcmeta", "{}"), ("/etc/passwd", "boom")],
            ):
                wrap_buf = io.BytesIO()
                with zipfile.ZipFile(wrap_buf, "w") as zf:
                    for name, content in bad_entries:
                        zf.writestr(name, content)
                with self.assertRaises(ValueError, msg=bad_entries):
                    server.import_pack_zip(root, wrap_buf.getvalue())
            self.assertEqual((root / "pack.mcmeta").read_text(encoding="utf-8"), original_mcmeta)
            self.assertFalse((root / "evil.txt").exists())
            self.assertFalse((root / "etc" / "passwd").exists())

            # Mixed root-level file + subfolder pack.mcmeta must not strip the subfolder wrapper.
            mixed_buf = io.BytesIO()
            with zipfile.ZipFile(mixed_buf, "w") as zf:
                zf.writestr("root_extra.txt", "keep")
                zf.writestr("wrap/pack.mcmeta", '{"pack":{"pack_format":97}}')
            with tempfile.TemporaryDirectory() as mixed_tmp:
                mixed_root = Path(mixed_tmp).resolve()
                mixed_imported = server.import_pack_zip(mixed_root, mixed_buf.getvalue())
                self.assertEqual(sorted(mixed_imported), ["root_extra.txt", "wrap/pack.mcmeta"])

    def test_zip_import_streams_forged_file_size_bomb_with_bounded_memory(self):
        bomb_size = 60 * 1024 * 1024
        raw_buf = io.BytesIO()
        with zipfile.ZipFile(raw_buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            zf.writestr("bomb.bin", b"\x00" * bomb_size)
        forged_zip = raw_buf.getvalue().replace(struct.pack("<I", bomb_size), struct.pack("<I", 10))

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            tracemalloc.start()
            try:
                with self.assertRaises((ValueError, zipfile.BadZipFile)):
                    server.import_pack_zip(root, forged_zip)
                _, peak_bytes = tracemalloc.get_traced_memory()
            finally:
                tracemalloc.stop()
            # Streaming reads 64 KiB chunks instead of zf.read()'s unbounded decompress (was ~137.5 MiB peak).
            self.assertLess(peak_bytes, 8 * 1024 * 1024)
            self.assertFalse((root / "bomb.bin").exists())

        # Also verify the streaming chunk budget rejects entries that exceed MAX_UPLOAD_BYTES without relying on header size.
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            small_buf = io.BytesIO()
            with zipfile.ZipFile(small_buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
                zf.writestr("big.bin", b"A" * 2048)
            with mock.patch.object(server, "MAX_UPLOAD_BYTES", 1024):
                with self.assertRaisesRegex(ValueError, "50 MiB"):
                    server.import_pack_zip(root, small_buf.getvalue())
            self.assertFalse((root / "big.bin").exists())

    def test_validate_pack_checks_json_refs_format_and_path_escape(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            # min_format without max_format must fail.
            (root / "pack.mcmeta").write_text('{"pack":{"min_format":[97,0],"description":"t"}}', encoding="utf-8")
            model_file = root / "assets/suit/models/item/core.json"
            model_file.parent.mkdir(parents=True)
            model_file.write_text(json.dumps({
                "parent": "minecraft:item/generated",
                "textures": {
                    "layer0": "suit:item/core",
                    "bad_abs": "suit:/etc/passwd",
                    "bad_rel": "suit:../../outside",
                },
            }), encoding="utf-8")
            item_file = root / "assets/suit/items/core.json"
            item_file.parent.mkdir(parents=True)
            item_file.write_text(json.dumps({
                "model": {"type": "minecraft:model", "model": "suit:/missing_abs"}
            }), encoding="utf-8")

            res = server.validate_pack(root)
            self.assertFalse(res["ok"])
            self.assertEqual(len(res["errors"]), 5)
            self.assertNotIn("warnings", res)

            # Fix pack.mcmeta (26.3 range), texture, and item model.
            (root / "pack.mcmeta").write_text(
                '{"pack":{"pack_format":97,"min_format":[97,0],"max_format":[97,1],"description":"t"}}',
                encoding="utf-8",
            )
            tex_file = root / "assets/suit/textures/item/core.png"
            tex_file.parent.mkdir(parents=True)
            tex_file.write_bytes(b"\x89PNG\r\n\x1a\n")
            model_file.write_text(json.dumps({
                "parent": "minecraft:item/generated",
                "textures": {"layer0": "suit:item/core"},
            }), encoding="utf-8")
            item_file.write_text(json.dumps({
                "model": {"type": "minecraft:model", "model": "suit:item/core"}
            }), encoding="utf-8")
            res2 = server.validate_pack(root)
            self.assertTrue(res2["ok"], res2["errors"])

    def test_repo_default_pack_mcmeta_is_valid_mc26_3(self):
        data = json.loads((server.RESOURCEPACK_DIR / "pack.mcmeta").read_text(encoding="utf-8"))
        self.assertEqual(data["pack"]["pack_format"], 97)
        self.assertEqual(data["pack"]["min_format"], [97, 0])
        self.assertEqual(data["pack"]["max_format"], [97, 1])
        res = server.validate_pack(server.RESOURCEPACK_DIR)
        self.assertTrue(res["ok"], res["errors"])

    def test_check_postgres_up_handles_missing_pg_isready(self):
        with mock.patch("server.subprocess.run", side_effect=FileNotFoundError):
            with mock.patch("server.socket.create_connection", side_effect=OSError):
                self.assertFalse(server.check_postgres_up())
            cm = mock.MagicMock()
            cm.__enter__.return_value = cm
            with mock.patch("server.socket.create_connection", return_value=cm):
                self.assertTrue(server.check_postgres_up())

    def test_runner_stale_reader_and_broken_stdin(self):
        mgr = server.RunnerManager()

        class FakeProc:
            def __init__(self, pid, lines, rc=0, broken_stdin=False):
                self.pid = pid
                self.stdout = io.StringIO("".join(lines))
                self.stdin = mock.MagicMock()
                if broken_stdin:
                    self.stdin.write.side_effect = BrokenPipeError("broken")
                self._rc = rc

            def poll(self):
                return None

            def wait(self):
                return self._rc

        stale = FakeProc(101, ["old line\n"], rc=1)
        current = FakeProc(202, [], rc=0, broken_stdin=True)
        mgr._proc = current
        mgr._action = "server"
        mgr._exit_code = None

        mgr._reader_loop(stale)
        self.assertIs(mgr._proc, current)
        self.assertIsNone(mgr._exit_code)
        self.assertEqual(mgr.logs(0)["lines"], [])

        with self.assertRaises(RuntimeError):
            mgr.send_input("list")


class SuitStudioHttpTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.pack_root = Path(self._tmp.name).resolve()
        (self.pack_root / "pack.mcmeta").write_text(
            '{"pack":{"pack_format":97,"min_format":[97,0],"max_format":[97,1],"description":"ok"}}',
            encoding="utf-8",
        )
        (self.pack_root / "evil.html").write_text("<script>alert(1)</script>", encoding="utf-8")
        self._patch_root = mock.patch.object(server, "RESOURCEPACK_DIR", self.pack_root)
        self._patch_root.start()
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), server.SuitStudioHandler)
        self.port = self.httpd.server_address[1]
        self._thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self._thread.start()

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        self._patch_root.stop()
        self._tmp.cleanup()

    def _req(self, method: str, path: str, body: bytes | None = None, headers: dict | None = None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=3)
        hdrs = dict(headers or {})
        try:
            conn.request(method, path, body=body, headers=hdrs)
            resp = conn.getresponse()
            return resp.status, dict(resp.getheaders()), resp.read()
        finally:
            conn.close()

    def test_static_only_serves_index_not_source_files(self):
        status, _, body = self._req("GET", "/")
        self.assertEqual(status, 200)
        self.assertIn(b"Suit Studio", body)

        for secret in ("/server.py", "/test_server.py", "/__pycache__/"):
            st, _, _ = self._req("GET", secret)
            self.assertEqual(st, 404, secret)

    def test_pack_file_sets_sandbox_and_nosniff_headers(self):
        status, headers, _ = self._req("GET", "/api/pack/file?path=evil.html")
        self.assertEqual(status, 200)
        lower = {k.lower(): v for k, v in headers.items()}
        self.assertEqual(lower.get("x-content-type-options"), "nosniff")
        self.assertEqual(lower.get("content-security-policy"), "sandbox")

    def test_host_and_csrf_guards_and_proxy_allowlist(self):
        # DNS rebinding Host rejected
        st, _, _ = self._req("GET", "/api/status", headers={"Host": "evil.com:4173"})
        self.assertEqual(st, 403)

        payload = json.dumps({"path": "notes.txt", "text": "hi"}).encode("utf-8")

        # Missing X-Suit-Studio header rejected (blocks CORS simple POST)
        st, _, _ = self._req("POST", "/api/pack/file", body=payload, headers={"Content-Type": "text/plain"})
        self.assertEqual(st, 403)

        # Cross-origin Origin rejected even with header
        st, _, _ = self._req("POST", "/api/pack/file", body=payload, headers={
            "Content-Type": "application/json",
            "X-Suit-Studio": "1",
            "Origin": "https://evil.com",
        })
        self.assertEqual(st, 403)

        # Sec-Fetch-Site: cross-site rejected
        st, _, _ = self._req("POST", "/api/pack/file", body=payload, headers={
            "Content-Type": "application/json",
            "X-Suit-Studio": "1",
            "Sec-Fetch-Site": "cross-site",
        })
        self.assertEqual(st, 403)

        # Cloud proxy Origin rejected when SUIT_STUDIO_ALLOWED_HOSTS is unset
        with mock.patch.dict(os.environ, {"SUIT_STUDIO_ALLOWED_HOSTS": ""}):
            st, _, _ = self._req("POST", "/api/pack/file", body=payload, headers={
                "Content-Type": "application/json",
                "X-Suit-Studio": "1",
                "Origin": "https://4173-dev.cloudworkstations.dev",
            })
            self.assertEqual(st, 403)

        # Cloud proxy via SUIT_STUDIO_ALLOWED_HOSTS allowed even without X-Forwarded-Host (Host rewritten to 127.0.0.1)
        with mock.patch.dict(os.environ, {"SUIT_STUDIO_ALLOWED_HOSTS": ".cloudworkstations.dev"}):
            st, _, _ = self._req("POST", "/api/pack/file", body=payload, headers={
                "Content-Type": "application/json",
                "X-Suit-Studio": "1",
                "Origin": "https://4173-dev.cloudworkstations.dev",
            })
            self.assertEqual(st, 200)
            self.assertEqual((self.pack_root / "notes.txt").read_text(encoding="utf-8"), "hi")

            # Unlisted cross-origin still rejected even when SUIT_STUDIO_ALLOWED_HOSTS is set
            st, _, _ = self._req("POST", "/api/pack/file", body=payload, headers={
                "Content-Type": "application/json",
                "X-Suit-Studio": "1",
                "Origin": "https://evil.com",
            })
            self.assertEqual(st, 403)

            # Proxy with X-Forwarded-Host continues to work
            st, _, _ = self._req("POST", "/api/pack/file", body=payload, headers={
                "Content-Type": "application/json",
                "X-Suit-Studio": "1",
                "X-Forwarded-Host": "4173-dev.cloudworkstations.dev",
                "Origin": "https://4173-dev.cloudworkstations.dev",
            })
            self.assertEqual(st, 200)

    def test_create_only_returns_409_without_overwriting(self):
        original = (self.pack_root / "pack.mcmeta").read_text(encoding="utf-8")
        payload = json.dumps({"path": "pack.mcmeta", "text": "{}", "createOnly": True}).encode("utf-8")
        st, _, _ = self._req("POST", "/api/pack/file", body=payload, headers={
            "Content-Type": "application/json",
            "X-Suit-Studio": "1",
        })
        self.assertEqual(st, 409)
        self.assertEqual((self.pack_root / "pack.mcmeta").read_text(encoding="utf-8"), original)

    def test_status_endpoint_survives_missing_pg_isready(self):
        real_connect = server.socket.create_connection

        def fail_pg(addr, *args, **kwargs):
            if addr[1] == 5432:
                raise OSError("pg down")
            return real_connect(addr, *args, **kwargs)

        with mock.patch("server.subprocess.run", side_effect=FileNotFoundError), \
             mock.patch("server.socket.create_connection", side_effect=fail_pg):
            st, _, body = self._req("GET", "/api/status")
        self.assertEqual(st, 200)
        data = json.loads(body.decode("utf-8"))
        self.assertTrue(data["ok"])
        self.assertFalse(data["postgresUp"])

    def test_item_textures_endpoint_maps_items_and_direct_pngs(self):
        (self.pack_root / "assets/suit/items").mkdir(parents=True)
        (self.pack_root / "assets/suit/models/item").mkdir(parents=True)
        (self.pack_root / "assets/suit/textures/item").mkdir(parents=True)
        (self.pack_root / "assets/suit/items/titanium_core.json").write_text(
            json.dumps({"model": {"type": "minecraft:model", "model": "suit:item/core_model"}}),
            encoding="utf-8",
        )
        (self.pack_root / "assets/suit/models/item/core_model.json").write_text(
            json.dumps({"textures": {"layer0": "suit:item/core_tex"}}),
            encoding="utf-8",
        )
        (self.pack_root / "assets/suit/textures/item/core_tex.png").write_bytes(b"\x89PNG\r\n\x1a\n")
        (self.pack_root / "assets/suit/textures/item/plasma_cell.png").write_bytes(b"\x89PNG\r\n\x1a\n")

        st, _, body = self._req("GET", "/api/pack/item-textures")
        self.assertEqual(st, 200)
        textures = json.loads(body.decode("utf-8"))["textures"]
        self.assertEqual(textures.get("suit:titanium_core"), "assets/suit/textures/item/core_tex.png")
        self.assertEqual(textures.get("suit:plasma_cell"), "assets/suit/textures/item/plasma_cell.png")


if __name__ == "__main__":
    unittest.main()
