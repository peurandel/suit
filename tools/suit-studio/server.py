#!/usr/bin/env python3
"""Suit Studio local server: GUI Previewer + Resourcepack Hub + Headless Runner."""

import base64
import io
import json
import mimetypes
import os
import signal
import socket
import subprocess
import threading
import zipfile
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

STUDIO_DIR = Path(__file__).resolve().parent
REPO_ROOT = STUDIO_DIR.parent.parent
RESOURCEPACK_DIR = (REPO_ROOT / "resourcepack").resolve()
ALLOWED_ACTIONS = {"status", "gametest", "verify", "server"}
LOOPBACK_HOSTS = {"127.0.0.1", "localhost", "::1"}
MAX_UPLOAD_BYTES = 50 * 1024 * 1024
JSON_EXTS = {".json", ".mcmeta"}
IMAGE_EXTS = {".png", ".jpg", ".jpeg", ".webp"}
AUDIO_EXTS = {".ogg", ".wav", ".mp3"}
TEXT_EXTS = {".txt", ".md", ".fsh", ".vsh", ".glsl", ".properties", ".cfg"}

RESOURCEPACK_DIR.mkdir(parents=True, exist_ok=True)


def extract_hostname(raw: str) -> str:
    value = raw.strip()
    if not value or any(c in value for c in ("/", "\\", "@", " ", "\t")):
        return ""
    try:
        return (urlparse(f"http://{value}").hostname or "").lower()
    except ValueError:
        return ""


def is_allowed_host(host: str, allowed_env: str | None = None) -> bool:
    if not host:
        return False
    if host in LOOPBACK_HOSTS:
        return True
    extra = os.environ.get("SUIT_STUDIO_ALLOWED_HOSTS", "") if allowed_env is None else allowed_env
    for raw_entry in extra.split(","):
        entry = raw_entry.strip().lower()
        if not entry:
            continue
        if entry.startswith("."):
            if host.endswith(entry) and len(host) > len(entry):
                return True
        elif host == entry:
            return True
    return False


def check_postgres_up(host: str = "127.0.0.1", port: int = 5432) -> bool:
    try:
        return subprocess.run(
            ["pg_isready", "-h", host, "-p", str(port)],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=2,
        ).returncode == 0
    except FileNotFoundError:
        try:
            with socket.create_connection((host, port), timeout=1):
                return True
        except OSError:
            return False
    except (subprocess.TimeoutExpired, OSError):
        return False


class RunnerManager:
    def __init__(self):
        self._lock = threading.Lock()
        self._stdin_lock = threading.Lock()
        self._proc = None
        self._action = None
        self._exit_code = None
        self._lines = deque(maxlen=800)
        self._seq = 0

    def _append_line(self, proc: subprocess.Popen, text: str):
        with self._lock:
            if self._proc is proc:
                self._seq += 1
                self._lines.append((self._seq, text.rstrip("\r\n")))

    def _reader_loop(self, proc: subprocess.Popen):
        try:
            if proc.stdout is not None:
                for line in proc.stdout:
                    self._append_line(proc, line)
        finally:
            if proc.stdout is not None:
                try:
                    proc.stdout.close()
                except OSError:
                    pass
            code = proc.wait()
            if proc.stdin is not None:
                with self._stdin_lock:
                    try:
                        proc.stdin.close()
                    except OSError:
                        pass
            with self._lock:
                if self._proc is proc:
                    self._exit_code = code
                    self._seq += 1
                    self._lines.append((self._seq, f"[Suit Studio] Process exited with code {code}"))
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
            stdin = proc.stdin
        # Write outside self._lock so a full child pipe cannot freeze /logs or /stop.
        with self._stdin_lock:
            try:
                stdin.write(cmd + "\n")
                stdin.flush()
            except (BrokenPipeError, ValueError, OSError) as exc:
                raise RuntimeError(f"Process stdin unavailable: {exc}") from exc
        self._append_line(proc, f"> {cmd}")
        return {"ok": True, "sent": cmd}

    def stop(self) -> dict:
        with self._lock:
            proc = self._proc
            if proc is None or proc.poll() is not None:
                return {"ok": True, "stopped": False, "message": "No active process"}
            try:
                os.killpg(proc.pid, signal.SIGTERM)
            except (ProcessLookupError, PermissionError):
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


def _resolve_pack_asset(root: Path, namespace: str, category: str, sub_path: str, ext: str) -> Path:
    if not namespace or any(c in namespace for c in ("/", "\\", "..")):
        raise ValueError(f"Invalid resource namespace: {namespace}")
    if not sub_path or sub_path.startswith("/") or "\\" in sub_path:
        raise ValueError(f"Invalid resource path: {sub_path}")
    return safe_resolve(root, f"assets/{namespace}/{category}/{sub_path}{ext}")


def build_item_texture_map(root: Path) -> dict[str, str]:
    """Map resourcepack `<ns>:<item_path>` definitions (items JSON -> model JSON -> texture PNG) and direct PNG fallbacks."""
    mapping: dict[str, str] = {}
    assets_dir = root / "assets"
    if not assets_dir.is_dir():
        return mapping

    for ns_dir in sorted(p for p in assets_dir.iterdir() if p.is_dir()):
        ns = ns_dir.name
        items_dir = ns_dir / "items"
        if items_dir.is_dir():
            for item_file in sorted(items_dir.rglob("*.json")):
                if not item_file.is_file():
                    continue
                try:
                    item_data = json.loads(item_file.read_text(encoding="utf-8"))
                except Exception:
                    continue
                item_id = f"{ns}:{item_file.relative_to(items_dir).with_suffix('').as_posix()}"
                for m_ref in _iter_model_refs(item_data):
                    m_ns, m_path = _split_resource_loc(m_ref, "minecraft")
                    if m_ns == "minecraft":
                        continue
                    try:
                        model_file = _resolve_pack_asset(root, m_ns, "models", m_path, ".json")
                        model_data = json.loads(model_file.read_text(encoding="utf-8"))
                    except Exception:
                        continue
                    textures = model_data.get("textures") if isinstance(model_data, dict) else None
                    if not isinstance(textures, dict):
                        continue
                    for val in textures.values():
                        if not isinstance(val, str) or val.startswith("#"):
                            continue
                        t_ns, t_path = _split_resource_loc(val, "minecraft")
                        if t_ns == "minecraft":
                            continue
                        try:
                            tex_file = _resolve_pack_asset(root, t_ns, "textures", t_path, ".png")
                        except ValueError:
                            continue
                        if tex_file.is_file():
                            mapping.setdefault(item_id, tex_file.relative_to(root).as_posix())
                            break
                    if item_id in mapping:
                        break

        tex_item_dir = ns_dir / "textures" / "item"
        if tex_item_dir.is_dir():
            for png in sorted(tex_item_dir.rglob("*.png")):
                if png.is_file():
                    fallback_id = f"{ns}:{png.relative_to(tex_item_dir).with_suffix('').as_posix()}"
                    mapping.setdefault(fallback_id, png.relative_to(root).as_posix())
    return mapping


def validate_pack(root: Path) -> dict:
    errors = []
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
            has_legacy = isinstance(pack, dict) and "pack_format" in pack
            has_min = isinstance(pack, dict) and "min_format" in pack
            has_max = isinstance(pack, dict) and "max_format" in pack
            if not isinstance(pack, dict) or (not has_legacy and not (has_min and has_max)):
                errors.append("pack.mcmeta: 'pack.pack_format' 또는 'pack.min_format'+'pack.max_format' 필드가 필요합니다.")
            elif has_min and not has_max:
                errors.append("pack.mcmeta: 'pack.min_format' 사용 시 'pack.max_format'도 필요합니다.")
        elif len(parts) >= 4 and parts[0] == "assets" and parts[2] == "models" and isinstance(data, dict):
            textures = data.get("textures")
            if isinstance(textures, dict):
                for key, val in textures.items():
                    if not isinstance(val, str) or val.startswith("#"):
                        continue
                    t_ns, t_path = _split_resource_loc(val, "minecraft")
                    if t_ns == "minecraft":
                        continue
                    try:
                        expected = _resolve_pack_asset(root, t_ns, "textures", t_path, ".png")
                    except ValueError:
                        errors.append(f"{rel}: textures.{key} -> '{val}' 잘못된 리소스 경로")
                        continue
                    if not expected.is_file():
                        errors.append(f"{rel}: textures.{key} -> '{val}' 대상 PNG 없음 ({expected.relative_to(root).as_posix()})")
        elif len(parts) >= 4 and parts[0] == "assets" and parts[2] == "items":
            for m_ref in _iter_model_refs(data):
                m_ns, m_path = _split_resource_loc(m_ref, "minecraft")
                if m_ns == "minecraft":
                    continue
                try:
                    expected = _resolve_pack_asset(root, m_ns, "models", m_path, ".json")
                except ValueError:
                    errors.append(f"{rel}: model '{m_ref}' 잘못된 리소스 경로")
                    continue
                if not expected.is_file():
                    errors.append(f"{rel}: model '{m_ref}' 대상 JSON 없음 ({expected.relative_to(root).as_posix()})")

    return {"ok": len(errors) == 0, "checkedFiles": checked, "errors": errors}


def import_pack_zip(root: Path, zip_bytes: bytes) -> list[str]:
    if len(zip_bytes) > MAX_UPLOAD_BYTES:
        raise ValueError("ZIP file exceeds 50 MiB limit")
    with zipfile.ZipFile(io.BytesIO(zip_bytes), "r") as zf:
        infos = [i for i in zf.infolist() if not i.is_dir() and not i.filename.startswith("__MACOSX/")]
        total_uncompressed = sum(i.file_size for i in infos)
        if total_uncompressed > MAX_UPLOAD_BYTES:
            raise ValueError("Uncompressed ZIP content exceeds 50 MiB limit")

        # Strip single top-level wrapper folder when every entry shares `<folder>/` and `<folder>/pack.mcmeta` exists.
        prefix = ""
        names = [i.filename.replace("\\", "/") for i in infos]
        if names and "pack.mcmeta" not in names and all("/" in n for n in names):
            top_dirs = {n.split("/", 1)[0] for n in names}
            if len(top_dirs) == 1:
                top_dir = next(iter(top_dirs))
                if top_dir not in ("", ".", "..") and (top_dir + "/pack.mcmeta") in names:
                    prefix = top_dir + "/"

        # Validate and stage every entry before touching disk so rejected ZIPs leave root intact.
        staged: dict[Path, bytes] = {}
        planned_dirs: set[Path] = set()
        actual_total = 0
        for info in infos:
            mode = (info.external_attr >> 16) & 0o170000
            if mode == 0o120000:
                raise ValueError(f"Symlinks are not allowed in ZIP: {info.filename}")
            if info.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                raise ValueError(f"Unsupported ZIP compression method ({info.compress_type}): {info.filename}")
            rel = info.filename.replace("\\", "/")
            if prefix and rel.startswith(prefix):
                rel = rel[len(prefix):]
            if not rel or rel.endswith("/"):
                continue
            target = safe_resolve(root, rel)
            if target.is_dir() or target in planned_dirs:
                raise ValueError(f"ZIP entry collides with directory: {rel}")
            parent = target.parent
            while parent != root:
                if parent.is_file() or parent in staged:
                    raise ValueError(f"ZIP entry parent collides with file: {rel}")
                planned_dirs.add(parent)
                parent = parent.parent
            remaining = MAX_UPLOAD_BYTES - actual_total
            chunks = []
            entry_size = 0
            with zf.open(info, "r") as fp:
                while True:
                    to_read = min(65536, remaining - entry_size + 1)
                    chunk = fp.read(to_read)
                    if not chunk:
                        break
                    entry_size += len(chunk)
                    if entry_size > remaining:
                        raise ValueError("Uncompressed ZIP content exceeds 50 MiB limit")
                    chunks.append(chunk)
            actual_total += entry_size
            staged[target] = b"".join(chunks)

    imported = []
    for target, data in staged.items():
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        imported.append(target.relative_to(root).as_posix())
    return imported


def export_pack_zip(root: Path) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for p in sorted(root.rglob("*")):
            if p.is_file():
                zf.write(p, arcname=p.relative_to(root).as_posix())
    return buf.getvalue()


class SuitStudioHandler(BaseHTTPRequestHandler):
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

    def _check_host(self) -> str | None:
        host = extract_hostname(self.headers.get("Host", ""))
        if not is_allowed_host(host):
            self._send_json(403, {
                "error": f"Disallowed Host '{host}'. Set SUIT_STUDIO_ALLOWED_HOSTS if accessing via proxy."
            })
            return None
        return host

    def _check_mutation_csrf(self, req_host: str) -> bool:
        if self.headers.get("X-Suit-Studio") != "1":
            self._send_json(403, {"error": "Missing required X-Suit-Studio header"})
            return False
        if self.headers.get("Sec-Fetch-Site", "").strip().lower() == "cross-site":
            self._send_json(403, {"error": "Cross-site request blocked"})
            return False
        origin = self.headers.get("Origin", "").strip()
        if origin:
            try:
                origin_host = (urlparse(origin).hostname or "").lower()
            except ValueError:
                origin_host = ""
            if not origin_host or (origin_host != req_host and not is_allowed_host(origin_host)):
                self._send_json(403, {
                    "error": f"Origin '{origin}' is not allowed. Set SUIT_STUDIO_ALLOWED_HOSTS if accessing via proxy."
                })
                return False
        return True

    def _read_body(self) -> bytes:
        raw_len = self.headers.get("Content-Length", "0").strip()
        try:
            length = int(raw_len)
        except ValueError as exc:
            raise ValueError("Invalid Content-Length header") from exc
        if length < 0:
            raise ValueError("Invalid Content-Length header")
        if length > MAX_UPLOAD_BYTES:
            raise OverflowError("Request body exceeds 50 MiB limit")
        return self.rfile.read(length) if length > 0 else b""

    def do_GET(self):
        if self._check_host() is None:
            return
        parsed = urlparse(self.path)
        qs = parse_qs(parsed.query)

        if parsed.path == "/api/status":
            files = list_pack_files(RESOURCEPACK_DIR)
            self._send_json(200, {
                "ok": True,
                "repo": str(REPO_ROOT),
                "postgresUp": check_postgres_up(),
                "fileCount": len(files),
                "pngCount": sum(1 for f in files if f["kind"] == "image"),
            })
            return

        if parsed.path == "/api/pack/files":
            self._send_json(200, {"files": list_pack_files(RESOURCEPACK_DIR)})
            return

        if parsed.path == "/api/pack/item-textures":
            self._send_json(200, {"textures": build_item_texture_map(RESOURCEPACK_DIR)})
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
                self.send_header("X-Content-Type-Options", "nosniff")
                self.send_header("Content-Security-Policy", "sandbox")
                self.end_headers()
                self.wfile.write(data)
            except (ValueError, OSError) as exc:
                self._send_json(400, {"error": str(exc)})
            return

        if parsed.path == "/api/runner/logs":
            try:
                since = int((qs.get("since") or ["0"])[0])
            except ValueError:
                since = 0
            self._send_json(200, RUNNER.logs(since))
            return

        if parsed.path in ("/", "/index.html"):
            data = (STUDIO_DIR / "index.html").read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(data)
            return

        self._send_json(404, {"error": "Not found"})

    def do_POST(self):
        req_host = self._check_host()
        if req_host is None or not self._check_mutation_csrf(req_host):
            return
        parsed = urlparse(self.path)
        try:
            raw = self._read_body()
        except OverflowError as exc:
            self._send_json(413, {"error": str(exc)})
            return
        except ValueError as exc:
            self._send_json(400, {"error": str(exc)})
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
                if body.get("createOnly") and target.exists():
                    self._send_json(409, {"error": f"File already exists: {rel}"})
                    return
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
        req_host = self._check_host()
        if req_host is None or not self._check_mutation_csrf(req_host):
            return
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

    def _handle_sigterm(_signum, _frame):
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, _handle_sigterm)
    print(f"Suit Studio listening on http://127.0.0.1:{port}", flush=True)
    try:
        server.serve_forever()
    except (KeyboardInterrupt, SystemExit):
        pass
    finally:
        RUNNER.stop()
        server.server_close()


if __name__ == "__main__":
    main()
