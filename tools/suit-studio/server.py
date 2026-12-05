#!/usr/bin/env python3
"""Suit Studio local server: GUI Previewer + Resourcepack Hub + Headless Runner."""

import base64
import io
import json
import mimetypes
import os
import signal
import subprocess
import threading
import zipfile
from collections import deque
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

STUDIO_DIR = Path(__file__).resolve().parent
REPO_ROOT = STUDIO_DIR.parent.parent
RESOURCEPACK_DIR = (REPO_ROOT / "resourcepack").resolve()
ALLOWED_ACTIONS = {"status", "gametest", "verify", "server"}
MAX_UPLOAD_BYTES = 50 * 1024 * 1024
JSON_EXTS = {".json", ".mcmeta"}
IMAGE_EXTS = {".png", ".jpg", ".jpeg", ".webp"}
AUDIO_EXTS = {".ogg", ".wav", ".mp3"}
TEXT_EXTS = {".txt", ".md", ".fsh", ".vsh", ".glsl", ".properties", ".cfg"}

RESOURCEPACK_DIR.mkdir(parents=True, exist_ok=True)


class RunnerManager:
    def __init__(self):
        self._lock = threading.Lock()
        self._proc = None
        self._action = None
        self._exit_code = None
        self._lines = deque(maxlen=800)
        self._seq = 0

    def _append_line(self, text: str):
        with self._lock:
            self._seq += 1
            self._lines.append((self._seq, text.rstrip("\r\n")))

    def _reader_loop(self, proc: subprocess.Popen):
        try:
            if proc.stdout is not None:
                for line in proc.stdout:
                    self._append_line(line)
        finally:
            code = proc.wait()
            with self._lock:
                self._exit_code = code
                self._seq += 1
                self._lines.append((self._seq, f"[Suit Studio] Process exited with code {code}"))
                if self._proc is proc:
                    self._proc = None

    def start(self, action: str) -> dict:
        if action not in ALLOWED_ACTIONS:
            raise ValueError(f"Unsupported action: {action}")
        with self._lock:
            if self._proc is not None and self._proc.poll() is None:
                raise RuntimeError(f"Already running '{self._action}' (PID {self._proc.pid})")
            self._lines.clear()
            self._exit_code = None
            self._action = action
            self._seq += 1
            self._lines.append((self._seq, f"$ bash scripts/dev-headless-server.sh {action}"))
            proc = subprocess.Popen(
                ["bash", "scripts/dev-headless-server.sh", action],
                cwd=str(REPO_ROOT),
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                bufsize=1,
                start_new_session=True,
            )
            self._proc = proc
            threading.Thread(target=self._reader_loop, args=(proc,), daemon=True).start()
            return {"ok": True, "action": action, "pid": proc.pid}

    def send_input(self, command: str) -> dict:
        cmd = command.rstrip("\r\n")
        if not cmd:
            raise ValueError("Empty command")
        with self._lock:
            proc = self._proc
            if proc is None or proc.poll() is not None or proc.stdin is None:
                raise RuntimeError("No running process accepting input")
            proc.stdin.write(cmd + "\n")
            proc.stdin.flush()
            self._seq += 1
            self._lines.append((self._seq, f"> {cmd}"))
            return {"ok": True, "sent": cmd}

    def stop(self) -> dict:
        with self._lock:
            proc = self._proc
            if proc is None or proc.poll() is not None:
                return {"ok": True, "stopped": False, "message": "No active process"}
            try:
                os.killpg(os.getpgid(proc.pid), signal.SIGTERM)
            except ProcessLookupError:
                pass
            self._seq += 1
            self._lines.append((self._seq, "[Suit Studio] Sent SIGTERM to process group"))
            return {"ok": True, "stopped": True, "pid": proc.pid}

    def logs(self, since: int = 0) -> dict:
        with self._lock:
            running = self._proc is not None and self._proc.poll() is None
            pid = self._proc.pid if running else None
            new_lines = [txt for seq, txt in self._lines if seq > since]
            return {
                "running": running,
                "action": self._action,
                "pid": pid,
                "exitCode": self._exit_code,
                "nextSeq": self._seq,
                "lines": new_lines,
            }


RUNNER = RunnerManager()


def safe_resolve(base: Path, rel_path: str) -> Path:
    raw = rel_path.strip().replace("\\", "/")
    if not raw or raw.startswith("/") or ".." in raw.split("/"):
        raise ValueError(f"Invalid relative path: {rel_path}")
    target = (base / raw).resolve()
    if base not in target.parents:
        raise ValueError(f"Path escapes root: {rel_path}")
    return target


def classify_file(path: Path) -> str:
    ext = path.suffix.lower()
    if ext in JSON_EXTS:
        return "json"
    if ext in IMAGE_EXTS:
        return "image"
    if ext in AUDIO_EXTS:
        return "audio"
    if ext in TEXT_EXTS:
        return "text"
    return "binary"


def list_pack_files(root: Path) -> list[dict]:
    files = []
    if not root.exists():
        return files
    for p in sorted(root.rglob("*")):
        if p.is_file():
            files.append({
                "path": p.relative_to(root).as_posix(),
                "size": p.stat().st_size,
                "kind": classify_file(p),
            })
    return files


def _split_resource_loc(ref: str, default_ns: str) -> tuple[str, str]:
    if ":" in ref:
        ns, sub = ref.split(":", 1)
        return ns, sub
    return default_ns, ref


def _iter_model_refs(node):
    if isinstance(node, dict):
        model_val = node.get("model")
        if isinstance(model_val, str):
            yield model_val
        for v in node.values():
            yield from _iter_model_refs(v)
    elif isinstance(node, list):
        for item in node:
            yield from _iter_model_refs(item)


def validate_pack(root: Path) -> dict:
    errors = []
    warnings = []
    checked = 0

    mcmeta = root / "pack.mcmeta"
    if not mcmeta.is_file():
        errors.append("pack.mcmeta 파일이 루트에 없습니다.")

    for p in sorted(root.rglob("*")):
        if not p.is_file():
            continue
        rel = p.relative_to(root).as_posix()
        ext = p.suffix.lower()
        if ext not in JSON_EXTS:
            continue
        checked += 1
        try:
            data = json.loads(p.read_text(encoding="utf-8"))
        except Exception as exc:
            errors.append(f"{rel}: JSON 구문 오류 ({exc})")
            continue

        parts = Path(rel).parts
        if rel == "pack.mcmeta":
            pack = data.get("pack") if isinstance(data, dict) else None
            if not isinstance(pack, dict) or not any(k in pack for k in ("pack_format", "min_format")):
                errors.append("pack.mcmeta: 'pack.pack_format' 또는 'pack.min_format' 필드가 필요합니다.")
        elif len(parts) >= 4 and parts[0] == "assets" and parts[2] == "models" and isinstance(data, dict):
            ns = parts[1]
            textures = data.get("textures")
            if isinstance(textures, dict):
                for key, val in textures.items():
                    if not isinstance(val, str) or val.startswith("#"):
                        continue
                    t_ns, t_path = _split_resource_loc(val, "minecraft")
                    if t_ns == "minecraft":
                        continue
                    expected = root / "assets" / t_ns / "textures" / f"{t_path}.png"
                    if not expected.is_file():
                        errors.append(f"{rel}: textures.{key} -> '{val}' 대상 PNG 없음 ({expected.relative_to(root).as_posix()})")
        elif len(parts) >= 4 and parts[0] == "assets" and parts[2] == "items":
            ns = parts[1]
            for m_ref in _iter_model_refs(data):
                m_ns, m_path = _split_resource_loc(m_ref, "minecraft")
                if m_ns == "minecraft":
                    continue
                expected = root / "assets" / m_ns / "models" / f"{m_path}.json"
                if not expected.is_file():
                    errors.append(f"{rel}: model '{m_ref}' 대상 JSON 없음 ({expected.relative_to(root).as_posix()})")

    return {"ok": len(errors) == 0, "checkedFiles": checked, "errors": errors, "warnings": warnings}


def import_pack_zip(root: Path, zip_bytes: bytes) -> list[str]:
    if len(zip_bytes) > MAX_UPLOAD_BYTES:
        raise ValueError("ZIP file exceeds 50 MiB limit")
    imported = []
    with zipfile.ZipFile(io.BytesIO(zip_bytes), "r") as zf:
        infos = [i for i in zf.infolist() if not i.is_dir() and not i.filename.startswith("__MACOSX/")]
        total_uncompressed = sum(i.file_size for i in infos)
        if total_uncompressed > MAX_UPLOAD_BYTES:
            raise ValueError("Uncompressed ZIP content exceeds 50 MiB limit")

        # Strip single top-level wrapper folder when pack.mcmeta lives inside `<folder>/pack.mcmeta`.
        prefix = ""
        names = [i.filename.replace("\\", "/") for i in infos]
        if "pack.mcmeta" not in names:
            top_dirs = {n.split("/", 1)[0] for n in names if "/" in n}
            if len(top_dirs) == 1:
                candidate = next(iter(top_dirs)) + "/"
                if (candidate + "pack.mcmeta") in names:
                    prefix = candidate

        for info in infos:
            mode = (info.external_attr >> 16) & 0o170000
            if mode == 0o120000:
                raise ValueError(f"Symlinks are not allowed in ZIP: {info.filename}")
            rel = info.filename.replace("\\", "/")
            if prefix and rel.startswith(prefix):
                rel = rel[len(prefix):]
            if not rel:
                continue
            target = safe_resolve(root, rel)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(zf.read(info))
            imported.append(target.relative_to(root).as_posix())
    return imported


def export_pack_zip(root: Path) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for p in sorted(root.rglob("*")):
            if p.is_file():
                zf.write(p, arcname=p.relative_to(root).as_posix())
    return buf.getvalue()


class SuitStudioHandler(SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=str(STUDIO_DIR), **kwargs)

    def log_message(self, format, *args):
        pass

    def _send_json(self, code: int, payload: dict):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _read_body(self) -> bytes:
        length = int(self.headers.get("Content-Length", "0"))
        if length > MAX_UPLOAD_BYTES:
            raise ValueError("Request body exceeds 50 MiB limit")
        return self.rfile.read(length) if length > 0 else b""

    def do_GET(self):
        parsed = urlparse(self.path)
        qs = parse_qs(parsed.query)

        if parsed.path == "/api/status":
            pg_ok = subprocess.run(
                ["pg_isready", "-h", "localhost", "-p", "5432"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            ).returncode == 0
            files = list_pack_files(RESOURCEPACK_DIR)
            self._send_json(200, {
                "ok": True,
                "repo": str(REPO_ROOT),
                "postgresUp": pg_ok,
                "fileCount": len(files),
                "pngCount": sum(1 for f in files if f["kind"] == "image"),
            })
            return

        if parsed.path == "/api/pack/files":
            self._send_json(200, {"files": list_pack_files(RESOURCEPACK_DIR)})
            return

        if parsed.path == "/api/pack/validate":
            self._send_json(200, validate_pack(RESOURCEPACK_DIR))
            return

        if parsed.path == "/api/pack/export.zip":
            data = export_pack_zip(RESOURCEPACK_DIR)
            self.send_response(200)
            self.send_header("Content-Type", "application/zip")
            self.send_header("Content-Disposition", 'attachment; filename="suit-resourcepack.zip"')
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(data)
            return

        if parsed.path == "/api/pack/file":
            rel = (qs.get("path") or [""])[0]
            try:
                target = safe_resolve(RESOURCEPACK_DIR, rel)
                if not target.is_file():
                    self._send_json(404, {"error": "File not found"})
                    return
                data = target.read_bytes()
                ctype = mimetypes.guess_type(target.name)[0] or "application/octet-stream"
                if target.suffix.lower() in JSON_EXTS:
                    ctype = "application/json; charset=utf-8"
                elif target.suffix.lower() in TEXT_EXTS:
                    ctype = "text/plain; charset=utf-8"
                self.send_response(200)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(data)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(data)
            except ValueError as exc:
                self._send_json(400, {"error": str(exc)})
            return

        if parsed.path == "/api/runner/logs":
            try:
                since = int((qs.get("since") or ["0"])[0])
            except ValueError:
                since = 0
            self._send_json(200, RUNNER.logs(since))
            return

        if parsed.path == "/":
            self.path = "/index.html"
        return super().do_GET()

    def do_POST(self):
        parsed = urlparse(self.path)
        try:
            raw = self._read_body()
        except ValueError as exc:
            self._send_json(413, {"error": str(exc)})
            return

        if parsed.path == "/api/runner/start":
            try:
                body = json.loads(raw.decode("utf-8") or "{}")
                self._send_json(200, RUNNER.start(str(body.get("action", "")).strip()))
            except RuntimeError as exc:
                self._send_json(409, {"error": str(exc)})
            except Exception as exc:
                self._send_json(400, {"error": str(exc)})
            return

        if parsed.path == "/api/runner/stop":
            self._send_json(200, RUNNER.stop())
            return

        if parsed.path == "/api/runner/input":
            try:
                body = json.loads(raw.decode("utf-8") or "{}")
                self._send_json(200, RUNNER.send_input(str(body.get("command", ""))))
            except RuntimeError as exc:
                self._send_json(409, {"error": str(exc)})
            except Exception as exc:
                self._send_json(400, {"error": str(exc)})
            return

        if parsed.path == "/api/pack/file":
            try:
                body = json.loads(raw.decode("utf-8"))
                rel = str(body.get("path", "")).strip()
                target = safe_resolve(RESOURCEPACK_DIR, rel)
                if "text" in body:
                    text = str(body["text"])
                    if target.suffix.lower() in JSON_EXTS:
                        json.loads(text)
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_text(text, encoding="utf-8")
                elif "dataBase64" in body:
                    payload = base64.b64decode(body["dataBase64"])
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(payload)
                else:
                    raise ValueError("Provide 'text' or 'dataBase64'")
                self._send_json(200, {"ok": True, "path": target.relative_to(RESOURCEPACK_DIR).as_posix()})
            except Exception as exc:
                self._send_json(400, {"error": str(exc)})
            return

        if parsed.path == "/api/pack/import-zip":
            try:
                imported = import_pack_zip(RESOURCEPACK_DIR, raw)
                self._send_json(200, {"ok": True, "count": len(imported), "files": imported})
            except Exception as exc:
                self._send_json(400, {"error": str(exc)})
            return

        self._send_json(404, {"error": "Unknown endpoint"})

    def do_DELETE(self):
        parsed = urlparse(self.path)
        if parsed.path == "/api/pack/file":
            rel = (parse_qs(parsed.query).get("path") or [""])[0]
            try:
                target = safe_resolve(RESOURCEPACK_DIR, rel)
                if not target.is_file():
                    self._send_json(404, {"error": "File not found"})
                    return
                target.unlink()
                self._send_json(200, {"ok": True, "deleted": rel})
            except ValueError as exc:
                self._send_json(400, {"error": str(exc)})
            return
        self._send_json(404, {"error": "Unknown endpoint"})


def main():
    port = int(os.environ.get("SUIT_STUDIO_PORT", "4173"))
    server = ThreadingHTTPServer(("127.0.0.1", port), SuitStudioHandler)
    print(f"Suit Studio listening on http://127.0.0.1:{port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
