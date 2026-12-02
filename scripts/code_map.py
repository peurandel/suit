#!/usr/bin/env python3
"""
Zero-dependency, live code-navigation CLI for the Suit repository.

Designed for remote/local AI coding agents to avoid full-file reads on large
Kotlin/Java/SQL files without requiring external daemons or MCP schema overhead.

Subcommands:
  summary [module] [--include-tests] [--large-only]
  outline <file_or_basename> [--public-only] [--max-depth N]
  symbol <name_or_Container.member> [--file SUBSTR] [--body] [--context N] [--kind KIND] [--full] [--limit N]
  usages <symbol> [--module MOD] [--exclude-tests] [--limit N]
  invariants [query]
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Iterable, List, Optional, Sequence, Tuple

LARGE_FILE_THRESHOLD = 400
DEFAULT_BODY_MAX_LINES = 180
EXCLUDED_DIRS = {
    ".git",
    ".gradle",
    ".idea",
    "build",
    "out",
    "run",
    ".kotlin",
    "node_modules",
    "__pycache__",
}
SOURCE_EXTS = {".kt", ".java", ".sql"}

TYPE_KINDS = {"class", "interface", "object", "enum", "annotation", "companion"}


@dataclass
class Symbol:
    file: str
    kind: str  # class, interface, object, enum, companion, fun, table, index, view, alter, function, trigger
    name: str
    qualified_name: str
    signature: str
    start_line: int  # 1-indexed
    end_line: int  # 1-indexed inclusive
    depth: int = 0
    visibility: str = "public"
    parent: Optional[str] = None


def find_repo_root() -> Path:
    env_root = os.environ.get("SUIT_REPO_ROOT")
    if env_root:
        return Path(env_root).resolve()
    here = Path(__file__).resolve().parent
    for cand in [Path.cwd(), here, here.parent]:
        for p in [cand, *cand.parents]:
            if (p / "settings.gradle.kts").exists() or (p / ".git").exists():
                return p
    return Path.cwd().resolve()


def iter_source_files(
    root: Path,
    module: Optional[str] = None,
    include_tests: bool = True,
    exts: Sequence[str] = (".kt", ".java", ".sql"),
) -> List[Path]:
    search_root = (root / module) if module else root
    if not search_root.exists():
        return []
    files: List[Path] = []
    ext_set = set(exts)
    for dirpath, dirnames, filenames in os.walk(search_root):
        dirnames[:] = sorted(d for d in dirnames if d not in EXCLUDED_DIRS and not d.startswith("."))
        rel_dir = Path(dirpath).relative_to(root).as_posix()
        if not include_tests and ("/src/test/" in f"/{rel_dir}/" or rel_dir.endswith("/src/test")):
            continue
        for fname in sorted(filenames):
            p = Path(dirpath) / fname
            if p.suffix in ext_set:
                files.append(p)
    return files


def strip_kotlin_java_comments_and_strings(text: str) -> List[str]:
    """Return per-line code with comments and string/char contents replaced by spaces.

    Preserves line count and character positions so brace/paren/keyword detection
    is immune to strings, triple-quoted strings, and nested /* ... */ comments.
    """
    out: List[str] = []
    n = len(text)
    i = 0
    block_comment_depth = 0
    in_line_comment = False
    in_triple_str = False
    in_str = False
    in_char = False

    while i < n:
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        nxt3 = text[i : i + 3]

        if ch == "\n":
            out.append("\n")
            in_line_comment = False
            i += 1
            continue

        if in_line_comment:
            out.append(" ")
            i += 1
            continue

        if block_comment_depth > 0:
            if ch == "/" and nxt == "*":
                block_comment_depth += 1
                out.append("  ")
                i += 2
            elif ch == "*" and nxt == "/":
                block_comment_depth -= 1
                out.append("  ")
                i += 2
            else:
                out.append(" ")
                i += 1
            continue

        if in_triple_str:
            if nxt3 == '"""':
                # Handle runs of >3 quotes like """" properly: keep advancing until last 3
                if i + 3 < n and text[i + 3] == '"':
                    out.append(" ")
                    i += 1
                else:
                    in_triple_str = False
                    out.append("   ")
                    i += 3
            else:
                out.append(" ")
                i += 1
            continue

        if in_str:
            if ch == "\\" and i + 1 < n:
                out.append("  ")
                i += 2
            elif ch == '"':
                in_str = False
                out.append(" ")
                i += 1
            else:
                out.append(" ")
                i += 1
            continue

        if in_char:
            if ch == "\\" and i + 1 < n:
                out.append("  ")
                i += 2
            elif ch == "'":
                in_char = False
                out.append(" ")
                i += 1
            else:
                out.append(" ")
                i += 1
            continue

        # Normal code state
        if ch == "/" and nxt == "/":
            in_line_comment = True
            out.append("  ")
            i += 2
        elif ch == "/" and nxt == "*":
            block_comment_depth = 1
            out.append("  ")
            i += 2
        elif nxt3 == '"""':
            in_triple_str = True
            out.append("   ")
            i += 3
        elif ch == '"':
            in_str = True
            out.append(" ")
            i += 1
        elif ch == "'":
            in_char = True
            out.append(" ")
            i += 1
        else:
            out.append(ch)
            i += 1

    return "".join(out).splitlines()


_KT_VIS_RE = re.compile(r"\b(private|protected|internal|public)\b")

_KT_DECL_RE = re.compile(
    r"""
    ^\s*
    (?:(?:@[A-Za-z_][\w.:]*(?:\([^)]*\))?)\s+)*
    (?P<mods>(?:(?:public|private|protected|internal|open|final|abstract|sealed|data|value|inline|noinline|crossinline|inner|enum|annotation|expect|actual|external|override|suspend|tailrec|operator|infix|companion|static|synchronized|native|strictfp|default)\s+)*)
    (?:
        (?P<type_kw>class|interface|object)\s+(?P<type_name>[A-Za-z_`][\w`]*)
        |
        (?P<companion_kw>companion\s+object)(?:\s+(?P<comp_name>[A-Za-z_]\w*))?
        |
        (?P<fun_kw>fun)\s+
        (?:<[^>]+>\s+)?
        (?:(?P<recv>[A-Za-z_][\w.<>, ?*]*)\.)?
        (?P<fun_name>[A-Za-z_`][\w`]*)\s*(?:\(|<)
    )
    """,
    re.VERBOSE,
)

_JAVA_METHOD_RE = re.compile(
    r"""
    ^\s*
    (?P<mods>(?:(?:public|private|protected|static|final|abstract|synchronized|native|default)\s+)*)
    (?:<[^>]+>\s+)?
    (?P<ret>[A-Za-z_][\w.<>, ?\[\]]*)\s+
    (?P<name>[A-Za-z_]\w*)\s*\(
    """,
    re.VERBOSE,
)
_JAVA_CONTROL_WORDS = {"if", "for", "while", "switch", "catch", "return", "new", "throw", "else", "do", "try"}


def _extract_visibility(mods: str) -> str:
    m = _KT_VIS_RE.search(mods)
    return m.group(1) if m else "public"


def _clean_sig(raw_lines: Sequence[str], start_idx: int, header_end_idx: int, max_len: int = 115) -> str:
    joined = " ".join(line.strip() for line in raw_lines[start_idx : header_end_idx + 1])
    # Trim body start at top-level '{' or expression-body '=' (outside parentheses/generics)
    paren = 0
    angle = 0
    cut = len(joined)
    for idx, ch in enumerate(joined):
        if ch == "(":
            paren += 1
        elif ch == ")":
            paren = max(0, paren - 1)
        elif ch == "<" and paren == 0:
            angle += 1
        elif ch == ">" and paren == 0 and angle > 0:
            angle -= 1
        elif paren == 0 and angle == 0 and ch == "{":
            cut = idx
            break
        elif paren == 0 and angle == 0 and ch == "=" and "fun " in joined[:idx]:
            cut = idx
            break
    joined = re.sub(r"\s+", " ", joined[:cut]).strip()
    if len(joined) > max_len:
        return joined[: max_len - 1].rstrip() + "…"
    return joined


def _find_matching_brace(code_lines: Sequence[str], start_idx: int, open_brace_col: int) -> int:
    """Given a '{' at (start_idx, open_brace_col), return 0-indexed line of matching '}'."""
    depth = 0
    for idx in range(start_idx, len(code_lines)):
        line = code_lines[idx]
        col_start = open_brace_col if idx == start_idx else 0
        for ch in line[col_start:]:
            if ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    return idx
    return len(code_lines) - 1


def _scan_decl_header_and_end(
    code_lines: Sequence[str], start_idx: int, is_fun: bool
) -> Tuple[int, int]:
    """Return (header_end_idx, decl_end_idx), both 0-indexed."""
    paren = 0
    angle = 0
    saw_paren = False
    n = len(code_lines)

    for idx in range(start_idx, min(n, start_idx + 40)):
        line = code_lines[idx]
        for col, ch in enumerate(line):
            if ch == "(":
                paren += 1
                saw_paren = True
            elif ch == ")":
                paren = max(0, paren - 1)
            elif ch == "<" and paren == 0:
                angle += 1
            elif ch == ">" and paren == 0 and angle > 0:
                angle -= 1
            elif ch == "{" and paren == 0 and angle == 0:
                end_idx = _find_matching_brace(code_lines, idx, col)
                return idx, end_idx
            elif ch == "=" and paren == 0 and angle == 0 and is_fun:
                # Expression-bodied Kotlin function: scan until statement end.
                # If expression opens '{' or '(', follow until balanced; otherwise end at line.
                rest = line[col + 1 :]
                b_depth = 0
                p_depth = 0
                for c2 in rest:
                    if c2 == "{":
                        b_depth += 1
                    elif c2 == "}":
                        b_depth = max(0, b_depth - 1)
                    elif c2 == "(":
                        p_depth += 1
                    elif c2 == ")":
                        p_depth = max(0, p_depth - 1)
                if b_depth == 0 and p_depth == 0 and rest.strip():
                    # Check if expression continues on next indented lines (e.g. `= when` or `= run`)
                    # Look ahead one line if rest is empty or ends with operator
                    end_idx = idx
                    if rest.strip().endswith((".", "+", "-", "*", "/", "&&", "||", "?:", "=", "->")):
                        end_idx = _scan_expr_continuation(code_lines, idx + 1)
                    return idx, end_idx
                # Expression opens block/parens or continues on next line
                end_idx = _scan_expr_body(code_lines, idx, col + 1)
                return idx, end_idx
            elif ch == ";" and paren == 0 and angle == 0:
                return idx, idx

        # Check if header already completed on this line without '{' or '='
        if paren == 0 and angle == 0:
            stripped = line.strip()
            if not stripped:
                continue
            # If next non-empty line starts with '{' or '=' or ':' or 'where', keep scanning
            next_idx = idx + 1
            while next_idx < n and not code_lines[next_idx].strip():
                next_idx += 1
            if next_idx < n:
                nxt_strip = code_lines[next_idx].strip()
                if nxt_strip.startswith(("{", "=", ":", "where ", "->")):
                    continue
                if stripped.endswith((",", ":", "(", "<", "->")):
                    continue
            if not is_fun or saw_paren:
                return idx, idx

    return start_idx, start_idx


def _scan_expr_continuation(code_lines: Sequence[str], start_idx: int) -> int:
    b_depth = 0
    p_depth = 0
    end_idx = max(0, start_idx - 1)
    for idx in range(start_idx, min(len(code_lines), start_idx + 120)):
        line = code_lines[idx]
        if not line.strip() and b_depth == 0 and p_depth == 0:
            return end_idx
        for ch in line:
            if ch == "{":
                b_depth += 1
            elif ch == "}":
                b_depth -= 1
                if b_depth < 0:
                    return max(end_idx, idx - 1)
            elif ch == "(":
                p_depth += 1
            elif ch == ")":
                p_depth = max(0, p_depth - 1)
        end_idx = idx
        if b_depth == 0 and p_depth == 0:
            s = line.strip()
            if not s.endswith((".", "+", "-", "*", "/", "&&", "||", "?:", "=", "(", ",")):
                # Check if next line starts with '.' or '?.'
                if idx + 1 < len(code_lines) and code_lines[idx + 1].lstrip().startswith((".", "?.")):
                    continue
                return end_idx
    return end_idx


def _scan_expr_body(code_lines: Sequence[str], eq_idx: int, start_col: int) -> int:
    b_depth = 0
    p_depth = 0
    opened_any = False
    end_idx = eq_idx
    for idx in range(eq_idx, min(len(code_lines), eq_idx + 250)):
        line = code_lines[idx]
        seg = line[start_col:] if idx == eq_idx else line
        if idx > eq_idx and not seg.strip() and b_depth == 0 and p_depth == 0 and opened_any:
            return end_idx
        for ch in seg:
            if ch == "{":
                b_depth += 1
                opened_any = True
            elif ch == "}":
                b_depth -= 1
                if b_depth < 0:
                    return max(end_idx, idx - 1)
            elif ch == "(":
                p_depth += 1
                opened_any = True
            elif ch == ")":
                p_depth = max(0, p_depth - 1)
        if seg.strip():
            end_idx = idx
        if b_depth == 0 and p_depth == 0 and (opened_any or (idx > eq_idx and seg.strip())):
            s = seg.strip()
            if not s.endswith((".", "+", "-", "*", "/", "&&", "||", "?:", "=", "(", ",", "->")):
                if idx + 1 < len(code_lines) and code_lines[idx + 1].lstrip().startswith((".", "?.")):
                    continue
                return end_idx
    return end_idx


def parse_kotlin_java_file(path: Path, rel_path: str) -> List[Symbol]:
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return []
    raw_lines = text.splitlines()
    code_lines = strip_kotlin_java_comments_and_strings(text)
    is_java = path.suffix == ".java"

    symbols: List[Symbol] = []
    # Track active enclosing symbols by (symbol, end_line_0idx, is_type)
    active_scopes: List[Tuple[Symbol, int, bool]] = []
    brace_depth = 0

    for idx, code_line in enumerate(code_lines):
        # Prune ended scopes before processing this line
        active_scopes = [sc for sc in active_scopes if sc[1] >= idx]
        stripped = code_line.strip()

        # Skip lines inside function bodies unless we are at type scope (or nested class/object)
        inside_fun = any(not is_type for _, _, is_type in active_scopes)

        matched_sym: Optional[Symbol] = None
        if stripped:
            m = _KT_DECL_RE.match(code_line)
            if m:
                mods = m.group("mods") or ""
                vis = _extract_visibility(mods)
                if m.group("companion_kw"):
                    kind = "companion"
                    name = m.group("comp_name") or "Companion"
                    is_fun = False
                elif m.group("type_kw"):
                    tkw = m.group("type_kw")
                    if "enum" in mods.split():
                        kind = "enum"
                    elif "annotation" in mods.split():
                        kind = "annotation"
                    else:
                        kind = tkw
                    name = m.group("type_name").strip("`")
                    is_fun = False
                else:
                    kind = "fun"
                    name = m.group("fun_name").strip("`")
                    is_fun = True

                # Only emit declarations that aren't local functions deep inside a function
                # unless it's a nested type declaration
                if not inside_fun or kind in TYPE_KINDS:
                    # Include leading annotation lines right above declaration? Keep start_line at decl line
                    # for clean navigation, or note exact decl line.
                    hdr_end, end_idx = _scan_decl_header_and_end(code_lines, idx, is_fun=is_fun)
                    parent_types = [s.name for s, _, is_t in active_scopes if is_t]
                    parent = ".".join(parent_types) if parent_types else None
                    qname = f"{parent}.{name}" if parent else name
                    sig = _clean_sig(raw_lines, idx, hdr_end)
                    matched_sym = Symbol(
                        file=rel_path,
                        kind=kind,
                        name=name,
                        qualified_name=qname,
                        signature=sig,
                        start_line=idx + 1,
                        end_line=end_idx + 1,
                        depth=len(parent_types),
                        visibility=vis,
                        parent=parent,
                    )
            elif is_java and not inside_fun and active_scopes:
                jm = _JAVA_METHOD_RE.match(code_line)
                if jm and jm.group("name") not in _JAVA_CONTROL_WORDS:
                    mods = jm.group("mods") or ""
                    vis = _extract_visibility(mods)
                    name = jm.group("name")
                    hdr_end, end_idx = _scan_decl_header_and_end(code_lines, idx, is_fun=True)
                    parent_types = [s.name for s, _, is_t in active_scopes if is_t]
                    parent = ".".join(parent_types) if parent_types else None
                    qname = f"{parent}.{name}" if parent else name
                    sig = _clean_sig(raw_lines, idx, hdr_end)
                    matched_sym = Symbol(
                        file=rel_path,
                        kind="fun",
                        name=name,
                        qualified_name=qname,
                        signature=sig,
                        start_line=idx + 1,
                        end_line=end_idx + 1,
                        depth=len(parent_types),
                        visibility=vis,
                        parent=parent,
                    )

        if matched_sym is not None:
            symbols.append(matched_sym)
            if matched_sym.end_line - 1 > idx:
                active_scopes.append((matched_sym, matched_sym.end_line - 1, matched_sym.kind in TYPE_KINDS))

        brace_depth += code_line.count("{") - code_line.count("}")

    return symbols


_SQL_STMT_RE = re.compile(
    r"""
    ^\s*
    (?:
        CREATE\s+(?:OR\s+REPLACE\s+)?(?P<tbl_kw>TABLE)\s+(?:IF\s+NOT\s+EXISTS\s+)?(?P<tbl_name>[A-Za-z_][\w."]*)
        |
        ALTER\s+(?P<alt_kw>TABLE)\s+(?:IF\s+EXISTS\s+)?(?P<alt_name>[A-Za-z_][\w."]*)
        |
        CREATE\s+(?:UNIQUE\s+)?(?P<idx_kw>INDEX)\s+(?:CONCURRENTLY\s+)?(?:IF\s+NOT\s+EXISTS\s+)?(?P<idx_name>[A-Za-z_][\w."]*)
        |
        CREATE\s+(?:OR\s+REPLACE\s+)?(?:MATERIALIZED\s+)?(?P<view_kw>VIEW)\s+(?:IF\s+NOT\s+EXISTS\s+)?(?P<view_name>[A-Za-z_][\w."]*)
        |
        CREATE\s+(?:OR\s+REPLACE\s+)?(?P<fn_kw>FUNCTION)\s+(?P<fn_name>[A-Za-z_][\w."]*)
        |
        CREATE\s+(?:OR\s+REPLACE\s+)?(?P<trg_kw>TRIGGER)\s+(?P<trg_name>[A-Za-z_][\w."]*)
    )
    """,
    re.VERBOSE | re.IGNORECASE,
)


def parse_sql_file(path: Path, rel_path: str) -> List[Symbol]:
    try:
        raw_lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError:
        return []
    symbols: List[Symbol] = []
    n = len(raw_lines)
    i = 0
    while i < n:
        line = raw_lines[i]
        m = _SQL_STMT_RE.match(line)
        if not m:
            i += 1
            continue
        if m.group("tbl_kw"):
            kind, name = "table", m.group("tbl_name").strip('"')
        elif m.group("alt_kw"):
            kind, name = "alter", m.group("alt_name").strip('"')
        elif m.group("idx_kw"):
            kind, name = "index", m.group("idx_name").strip('"')
        elif m.group("view_kw"):
            kind, name = "view", m.group("view_name").strip('"')
        elif m.group("fn_kw"):
            kind, name = "function", m.group("fn_name").strip('"')
        else:
            kind, name = "trigger", m.group("trg_name").strip('"')

        # Scan to statement-ending ';' outside single quotes / $$ blocks
        end_idx = i
        in_dollar = False
        for j in range(i, n):
            seg = re.sub(r"--.*$", "", raw_lines[j])
            if "$$" in seg:
                if seg.count("$$") % 2 == 1:
                    in_dollar = not in_dollar
            end_idx = j
            if not in_dollar and ";" in seg:
                break

        sig = re.sub(r"\s+", " ", line.strip())
        if len(sig) > 100:
            sig = sig[:99].rstrip() + "…"
        symbols.append(
            Symbol(
                file=rel_path,
                kind=kind,
                name=name,
                qualified_name=name,
                signature=sig,
                start_line=i + 1,
                end_line=end_idx + 1,
                depth=0,
                visibility="public",
            )
        )
        i = end_idx + 1
    return symbols


def parse_file(path: Path, root: Path) -> List[Symbol]:
    rel = path.relative_to(root).as_posix()
    if path.suffix == ".sql":
        return parse_sql_file(path, rel)
    return parse_kotlin_java_file(path, rel)


def resolve_file(root: Path, query: str) -> Tuple[Optional[Path], List[Path]]:
    direct = root / query
    if direct.is_file():
        return direct, [direct]
    cand_abs = Path(query)
    if cand_abs.is_file():
        return cand_abs, [cand_abs]

    all_files = iter_source_files(root, include_tests=True)
    q_lower = query.lower()
    exact_base = [p for p in all_files if p.name.lower() == q_lower]
    if len(exact_base) == 1:
        return exact_base[0], exact_base
    if len(exact_base) > 1:
        return None, exact_base

    suffix_matches = [p for p in all_files if p.relative_to(root).as_posix().lower().endswith(q_lower)]
    if len(suffix_matches) == 1:
        return suffix_matches[0], suffix_matches
    if suffix_matches:
        return None, suffix_matches

    substr_matches = [p for p in all_files if q_lower in p.relative_to(root).as_posix().lower()]
    if len(substr_matches) == 1:
        return substr_matches[0], substr_matches
    return None, substr_matches


def cmd_summary(root: Path, args: argparse.Namespace) -> int:
    files = iter_source_files(root, module=args.module, include_tests=args.include_tests)
    if not files:
        print(f"No source files found (module={args.module or 'all'}).")
        return 1

    by_mod: dict[str, List[Tuple[str, int, List[str]]]] = {}
    total_lines = 0
    large_count = 0

    for p in files:
        rel = p.relative_to(root).as_posix()
        mod = rel.split("/", 1)[0]
        try:
            line_count = sum(1 for _ in p.open("r", encoding="utf-8", errors="replace"))
        except OSError:
            continue
        total_lines += line_count
        is_large = line_count >= LARGE_FILE_THRESHOLD
        if is_large:
            large_count += 1
        if args.large_only and not is_large:
            continue

        syms = parse_file(p, root)
        if p.suffix == ".sql":
            raw_names = [f"{s.kind}:{s.name}" for s in syms if s.kind in {"table", "alter", "view"}]
        else:
            raw_names = [s.name for s in syms if s.depth == 0 and s.kind in TYPE_KINDS]
            if not raw_names:
                raw_names = [f"fun {s.name}" for s in syms if s.depth == 0 and s.kind == "fun"]
        top_names = list(dict.fromkeys(raw_names))[:8]
        by_mod.setdefault(mod, []).append((rel, line_count, top_names))

    scope_label = args.module or "all modules"
    print(f"# Suit Code Map ({scope_label}) — {len(files)} files, {total_lines:,} lines, {large_count} large (>={LARGE_FILE_THRESHOLD}L)")
    for mod, entries in by_mod.items():
        mod_lines = sum(lc for _, lc, _ in entries)
        print(f"\n## {mod} ({len(entries)} files, {mod_lines:,} lines)")
        for rel, lc, names in entries:
            flag = " [LARGE]" if lc >= LARGE_FILE_THRESHOLD else ""
            short_rel = rel[len(mod) + 1 :] if rel.startswith(mod + "/") else rel
            # Compact standard src/main/kotlin/prd/minecraft/suit prefix for readability
            short_rel = re.sub(r"^src/main/kotlin/prd/minecraft/suit/", "main/", short_rel)
            short_rel = re.sub(r"^src/test/kotlin/prd/minecraft/suit/", "test/", short_rel)
            short_rel = re.sub(r"^src/main/resources/db/", "db/", short_rel)
            sym_str = ", ".join(names) if names else "-"
            print(f"  {lc:4d}L{flag:8s} {short_rel}  :: {sym_str}")
    return 0


def cmd_outline(root: Path, args: argparse.Namespace) -> int:
    target, candidates = resolve_file(root, args.file)
    if target is None:
        if candidates:
            print(f"Ambiguous file '{args.file}'. Matches:")
            for c in candidates[:15]:
                print(f"  {c.relative_to(root).as_posix()}")
        else:
            print(f"File not found: {args.file}")
        return 1

    rel = target.relative_to(root).as_posix()
    total_lines = len(target.read_text(encoding="utf-8", errors="replace").splitlines())
    syms = parse_file(target, root)

    print(f"# {rel} ({total_lines} lines, {len(syms)} symbols)")
    for s in syms:
        if args.public_only and s.visibility == "private":
            continue
        if args.max_depth is not None and s.depth > args.max_depth:
            continue
        indent = "  " * s.depth
        span = f"{s.start_line}-{s.end_line}"
        size = s.end_line - s.start_line + 1
        print(f"{indent}[{span:>9s}] ({size:3d}L) {s.signature}")
    return 0


def cmd_symbol(root: Path, args: argparse.Namespace) -> int:
    query = args.name.strip()
    q_lower = query.lower()
    is_dotted = "." in query

    files = iter_source_files(root, include_tests=True)
    if args.file:
        f_lower = args.file.lower()
        files = [p for p in files if f_lower in p.relative_to(root).as_posix().lower()]

    exact: List[Symbol] = []
    partial: List[Symbol] = []
    # Fast raw-text pre-filter: only parse files that actually contain the target token
    needle = q_lower.rsplit(".", 1)[-1] if is_dotted else q_lower
    container_needle = q_lower.rsplit(".", 1)[0] if is_dotted else None

    for p in files:
        try:
            raw_lower = p.read_text(encoding="utf-8", errors="replace").lower()
        except OSError:
            continue
        if needle not in raw_lower:
            continue
        if container_needle and container_needle not in raw_lower:
            continue
        for s in parse_file(p, root):
            if args.kind and s.kind != args.kind:
                continue
            if is_dotted:
                if s.qualified_name.lower() == q_lower or s.qualified_name.lower().endswith("." + q_lower):
                    exact.append(s)
                elif q_lower in s.qualified_name.lower():
                    partial.append(s)
            else:
                if s.name.lower() == q_lower:
                    exact.append(s)
                elif q_lower in s.name.lower() or q_lower in s.qualified_name.lower():
                    partial.append(s)

    hits = exact if exact else partial
    if not hits:
        print(f"No symbol matching '{query}'.")
        return 1

    total = len(hits)
    shown = hits[: args.limit]
    print(f"# Symbol matches for '{query}' ({len(shown)}/{total})")

    for s in shown:
        size = s.end_line - s.start_line + 1
        print(f"{s.file}:{s.start_line}-{s.end_line} ({size}L) [{s.kind}] {s.qualified_name} :: {s.signature}")
        if args.body:
            p = root / s.file
            lines = p.read_text(encoding="utf-8", errors="replace").splitlines()
            start = max(1, s.start_line - args.context)
            end = min(len(lines), s.end_line + args.context)
            truncated = False
            if not args.full and (end - start + 1) > DEFAULT_BODY_MAX_LINES:
                end = start + DEFAULT_BODY_MAX_LINES - 1
                truncated = True
            for ln in range(start, end + 1):
                print(f"  {ln:4d}: {lines[ln - 1]}")
            if truncated:
                print(
                    f"  ... [truncated at {DEFAULT_BODY_MAX_LINES} lines; "
                    f"use --full or view_file({s.start_line}, {s.end_line})]"
                )
    return 0


def _enclosing_symbol(symbols: Sequence[Symbol], line_no: int) -> Tuple[str, bool]:
    """Return (enclosing_qualified_name, is_declaration_line)."""
    best: Optional[Symbol] = None
    for s in symbols:
        if s.start_line == line_no:
            return s.qualified_name, True
        if s.start_line <= line_no <= s.end_line:
            if best is None or (s.end_line - s.start_line) <= (best.end_line - best.start_line):
                best = s
    return (best.qualified_name if best else "<top-level>"), False


def _rg_word_matches(root: Path, symbol: str, module: Optional[str], exclude_tests: bool) -> List[Tuple[Path, int, str]]:
    search_root = (root / module) if module else root
    if not search_root.exists():
        return []
    rg_bin = shutil.which("rg")
    results: List[Tuple[Path, int, str]] = []
    if rg_bin:
        cmd = [
            rg_bin,
            "-n",
            "--no-heading",
            "--color=never",
            "-w",
            "-F",
            symbol,
            "-g",
            "*.kt",
            "-g",
            "*.java",
            "-g",
            "*.sql",
            "-g",
            "!**/build/**",
            "-g",
            "!**/.gradle/**",
        ]
        if exclude_tests:
            cmd += ["-g", "!**/src/test/**"]
        cmd.append(str(search_root))
        proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
        for line in proc.stdout.splitlines():
            parts = line.split(":", 2)
            if len(parts) == 3:
                fpath, lno_s, content = parts
                try:
                    lno = int(lno_s)
                except ValueError:
                    continue
                results.append((Path(fpath), lno, content))
        return results

    # Pure-Python fallback
    pat = re.compile(rf"\b{re.escape(symbol)}\b")
    for p in iter_source_files(root, module=module, include_tests=not exclude_tests):
        try:
            lines = p.read_text(encoding="utf-8", errors="replace").splitlines()
        except OSError:
            continue
        for idx, line in enumerate(lines, 1):
            if pat.search(line):
                results.append((p, idx, line))
    return results


def cmd_usages(root: Path, args: argparse.Namespace) -> int:
    sym = args.symbol.strip()
    raw_hits = _rg_word_matches(root, sym, args.module, args.exclude_tests)
    if not raw_hits:
        print(f"No usages found for '{sym}'.")
        return 1

    # Group by file and resolve enclosing symbols
    by_file: dict[Path, List[Tuple[int, str]]] = {}
    for p, lno, content in raw_hits:
        by_file.setdefault(p, []).append((lno, content))

    grouped_output: List[Tuple[str, str, int, str, str]] = []
    for p in sorted(by_file.keys()):
        rel = p.relative_to(root).as_posix()
        text = p.read_text(encoding="utf-8", errors="replace")
        code_lines = strip_kotlin_java_comments_and_strings(text) if p.suffix != ".sql" else text.splitlines()
        syms = parse_file(p, root)
        pat = re.compile(rf"\b{re.escape(sym)}\b")
        for lno, content in by_file[p]:
            # Skip hits that appear only inside comments or string literals (for Kotlin/Java)
            if p.suffix != ".sql" and lno - 1 < len(code_lines):
                if not pat.search(code_lines[lno - 1]):
                    continue
            if content.lstrip().startswith("import "):
                continue
            enc, is_decl = _enclosing_symbol(syms, lno)
            tag = "decl" if is_decl and enc.split(".")[-1] == sym else "use"
            snippet = content.strip()
            if len(snippet) > 100:
                snippet = snippet[:99].rstrip() + "…"
            grouped_output.append((rel, enc, lno, tag, snippet))

    total = len(grouped_output)
    shown = grouped_output[: args.limit]
    print(f"# Usages of '{sym}' ({len(shown)}/{total}, excluding imports & comments)")
    last_file = None
    last_enc = None
    for rel, enc, lno, tag, snippet in shown:
        if rel != last_file:
            print(f"\n## {rel}")
            last_file = rel
            last_enc = None
        if enc != last_enc:
            print(f"  in {enc}:")
            last_enc = enc
        print(f"    L{lno:<4d} [{tag}] {snippet}")
    if total > len(shown):
        print(f"\n... ({total - len(shown)} more matches omitted; use --limit or --module)")
    return 0


def cmd_invariants(root: Path, args: argparse.Namespace) -> int:
    inv_path = root / ".agent" / "invariants.md"
    if not inv_path.is_file():
        print("Not found: .agent/invariants.md")
        return 1
    lines = inv_path.read_text(encoding="utf-8", errors="replace").splitlines()
    query = (args.query or "").strip().lower()

    if not query:
        print(f"# .agent/invariants.md — ID index ({len(lines)} lines)")
        for idx, line in enumerate(lines, 1):
            if line.startswith("## "):
                print(f"\nL{idx:<3d} {line}")
            elif line.startswith("- **INV-"):
                head = line.split(":", 1)[0]
                print(f"  L{idx:<3d} {head}")
        return 0

    defs: List[Tuple[int, str]] = []
    trace_rows: List[Tuple[int, str]] = []
    in_trace = False
    for idx, line in enumerate(lines, 1):
        if line.startswith("## Implementation and test traceability"):
            in_trace = True
            continue
        if query in line.lower():
            if in_trace and line.startswith("|"):
                trace_rows.append((idx, line))
            elif not in_trace and line.strip():
                defs.append((idx, line))

    if not defs and not trace_rows:
        print(f"No invariant matching '{args.query}'.")
        return 1

    print(f"# Invariants matching '{args.query}' ({len(defs)} defs, {len(trace_rows)} trace rows)")
    if defs:
        print("\n## Definitions")
        for idx, line in defs:
            print(f"  L{idx:<3d} {line}")
    if trace_rows:
        print("\n## Traceability")
        for idx, line in trace_rows:
            print(f"  L{idx:<3d} {line}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="code_map.py",
        description="Zero-dependency live code navigation CLI for Suit (Kotlin/Java/SQL).",
    )
    sub = p.add_subparsers(dest="cmd", required=True)

    p_sum = sub.add_parser("summary", help="Compact module & file overview with top-level types.")
    p_sum.add_argument("module", nargs="?", default=None, help="Optional module directory (e.g. suit-game, zone-protection)")
    p_sum.add_argument("--include-tests", action="store_true", help="Include src/test files")
    p_sum.add_argument("--large-only", action="store_true", help=f"Only list files >= {LARGE_FILE_THRESHOLD} lines")

    p_out = sub.add_parser("outline", help="Show structural symbol outline with line ranges for a file.")
    p_out.add_argument("file", help="Relative path or unique filename (e.g. ZoneService.kt)")
    p_out.add_argument("--public-only", action="store_true", help="Hide private declarations")
    p_out.add_argument("--max-depth", type=int, default=None, help="Maximum nesting depth")

    p_sym = sub.add_parser("symbol", help="Find symbol definitions (supports Class.method) and optionally print body.")
    p_sym.add_argument("name", help="Symbol name or Container.member")
    p_sym.add_argument("--file", default=None, help="Filter by path substring")
    p_sym.add_argument("--body", "-b", action="store_true", help="Print matched symbol source lines")
    p_sym.add_argument("--context", "-C", type=int, default=0, help="Extra lines before/after body")
    p_sym.add_argument("--kind", default=None, help="Filter by kind (class, object, interface, fun, table, alter, ...)")
    p_sym.add_argument("--full", action="store_true", help="Do not truncate long bodies")
    p_sym.add_argument("--limit", type=int, default=20, help="Maximum matches to print")

    p_use = sub.add_parser("usages", help="Find symbol usages grouped by file and enclosing function/class.")
    p_use.add_argument("symbol", help="Exact identifier to search")
    p_use.add_argument("--module", default=None, help="Restrict search to a module directory")
    p_use.add_argument("--exclude-tests", action="store_true", help="Exclude src/test files")
    p_use.add_argument("--limit", type=int, default=60, help="Maximum usage entries to print")

    p_inv = sub.add_parser("invariants", help="Filter .agent/invariants.md by ID or keyword without reading 27KB.")
    p_inv.add_argument("query", nargs="?", default=None, help="ID or keyword (e.g. ZONE, INV-CNC-002, escrow)")

    return p


def main(argv: Optional[Sequence[str]] = None) -> int:
    if hasattr(os, "name") and os.name == "posix":
        import signal

        signal.signal(signal.SIGPIPE, signal.SIG_DFL)
    parser = build_parser()
    args = parser.parse_args(argv)
    root = find_repo_root()
    try:
        if args.cmd == "summary":
            return cmd_summary(root, args)
        if args.cmd == "outline":
            return cmd_outline(root, args)
        if args.cmd == "symbol":
            return cmd_symbol(root, args)
        if args.cmd == "usages":
            return cmd_usages(root, args)
        if args.cmd == "invariants":
            return cmd_invariants(root, args)
    except BrokenPipeError:
        return 0
    return 2


if __name__ == "__main__":
    sys.exit(main())
