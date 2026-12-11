#!/usr/bin/env python3
"""Lightweight code-navigation CLI for the Suit multi-module Kotlin repository.

Subcommands:
  summary                 Summarize modules, file counts, line counts, and top large files.
  outline <file>          Show package and top-level/member declarations in a Kotlin/Java file.
  symbol <query>          Find class/interface/object/enum/fun/typealias declarations matching query.
  usages <symbol>         Find references to a symbol across Kotlin/Java/SQL source files.
  invariants [query]      List or filter INV-* rows from .agent/invariants.md.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

MODULES = [
    "suit-core",
    "suit-social",
    "suit-zone",
    "suit-combat",
    "suit-economy",
    "suit-storage",
    "suit-vessel-core",
    "suit-mothership",
    "suit-research",
    "suit-news-quest",
    "suit-ops",
    "suit-discord",
    "suit-exosuit",
    "suit-guild-ships",
    "suit-planets",
    "suit-integration-tests",
]

DECL_RE = re.compile(
    r"^(?P<indent>[ \t]*)"
    r"(?:(?:public|private|protected|internal|open|final|abstract|sealed|data|value|inline|"
    r"enum|annotation|companion|override|suspend|tailrec|operator|infix|external|actual|expect|"
    r"const|lateinit)\s+)*"
    r"(?P<kind>class|interface|object|fun|typealias)\s+"
    r"(?:<[^>]+>\s+)?"
    r"(?:[\w.<>?]+\.)?"
    r"(?P<name>`[^`]+`|[A-Za-z_][A-Za-z0-9_]*)"
)

JAVA_METHOD_RE = re.compile(
    r"^(?P<indent>[ \t]*)"
    r"(?:(?:public|private|protected|static|final|abstract|synchronized|native|default|strictfp)\s+)+"
    r"(?:<[^>]+>\s+)?"
    r"[\w.<>\[\]?,\s]+?\s+"
    r"(?P<name>[A-Za-z_][A-Za-z0-9_]*)\s*\("
)
JAVA_NON_METHOD_NAMES = {"if", "for", "while", "switch", "catch", "return", "new", "throw", "synchronized"}

PACKAGE_RE = re.compile(r"^\s*package\s+([A-Za-z0-9_.]+)")
INV_ROW_RE = re.compile(r"^\|\s*(INV-[A-Z0-9-]+)\s*\|(.*)$")


def repo_root() -> Path:
    return Path(__file__).resolve().parent.parent


def iter_source_files(root: Path, include_tests: bool = True, include_sql: bool = False) -> list[Path]:
    exts = {".kt", ".java"}
    if include_sql:
        exts.add(".sql")
    files: list[Path] = []
    for module in MODULES:
        mod_dir = root / module / "src"
        if not mod_dir.exists():
            continue
        for path in sorted(mod_dir.rglob("*")):
            if not path.is_file() or path.suffix not in exts:
                continue
            if not include_tests and ("/src/test/" in path.as_posix() or "/src/gametest/" in path.as_posix()):
                continue
            files.append(path)
    return files


def extract_declarations(path: Path) -> tuple[str | None, list[tuple[int, int, str, str]]]:
    pkg: str | None = None
    decls: list[tuple[int, int, str, str]] = []
    in_block_comment = False
    is_java = path.suffix == ".java"
    for lineno, raw in enumerate(path.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
        stripped = raw.strip()
        if in_block_comment:
            if "*/" in stripped:
                in_block_comment = False
            continue
        if stripped.startswith("/*"):
            if "*/" not in stripped[2:]:
                in_block_comment = True
            continue
        if stripped.startswith("//") or stripped.startswith("*"):
            continue
        if pkg is None:
            m_pkg = PACKAGE_RE.match(raw)
            if m_pkg:
                pkg = m_pkg.group(1)
                continue
        m = DECL_RE.match(raw)
        if m:
            indent = len(m.group("indent").expandtabs(4))
            kind = m.group("kind")
            name = m.group("name").strip("`")
            decls.append((lineno, indent, kind, name))
        elif is_java:
            jm = JAVA_METHOD_RE.match(raw)
            if jm and jm.group("name") not in JAVA_NON_METHOD_NAMES:
                indent = len(jm.group("indent").expandtabs(4))
                decls.append((lineno, indent, "method", jm.group("name")))
    return pkg, decls


def cmd_summary(root: Path, args: argparse.Namespace) -> int:
    print("Module                 | Main Files | Test Files | Main Lines | SQL Files")
    print("-----------------------+------------+------------+------------+----------")
    total_main_files = 0
    total_test_files = 0
    total_main_lines = 0
    total_sql_files = 0
    large_files: list[tuple[int, str]] = []

    for module in MODULES:
        mod_src = root / module / "src"
        main_dir = mod_src / "main"
        test_dir = mod_src / "test"
        gametest_dir = mod_src / "gametest"
        main_files = (
            sorted(p for p in main_dir.rglob("*") if p.is_file() and p.suffix in {".kt", ".java"})
            if main_dir.exists()
            else []
        )
        test_files = (
            sorted(p for p in test_dir.rglob("*") if p.is_file() and p.suffix in {".kt", ".java"})
            if test_dir.exists()
            else []
        ) + (
            sorted(p for p in gametest_dir.rglob("*") if p.is_file() and p.suffix in {".kt", ".java"})
            if gametest_dir.exists()
            else []
        )
        sql_files = sorted(main_dir.rglob("*.sql")) if main_dir.exists() else []
        main_lines = 0
        for f in main_files:
            line_count = len(f.read_text(encoding="utf-8", errors="replace").splitlines())
            main_lines += line_count
            large_files.append((line_count, f.relative_to(root).as_posix()))

        total_main_files += len(main_files)
        total_test_files += len(test_files)
        total_main_lines += main_lines
        total_sql_files += len(sql_files)
        print(
            f"{module:<22} | {len(main_files):>10} | {len(test_files):>10} | {main_lines:>10} | {len(sql_files):>9}"
        )

    print("-----------------------+------------+------------+------------+----------")
    print(
        f"{'TOTAL':<22} | {total_main_files:>10} | {total_test_files:>10} | {total_main_lines:>10} | {total_sql_files:>9}"
    )

    large_files.sort(reverse=True)
    top_n = max(1, args.top)
    print(f"\nTop {top_n} largest main Kotlin/Java files:")
    for lines, rel in large_files[:top_n]:
        print(f"  {lines:>5} lines  {rel}")
    return 0


def cmd_outline(root: Path, args: argparse.Namespace) -> int:
    target = Path(args.file)
    if not target.is_absolute():
        target = root / target
    if not target.exists() or not target.is_file():
        print(f"Error: file not found: {args.file}", file=sys.stderr)
        return 1
    pkg, decls = extract_declarations(target)
    rel = target.relative_to(root).as_posix() if target.is_relative_to(root) else str(target)
    print(f"File: {rel}")
    if pkg:
        print(f"Package: {pkg}")
    if not decls:
        print("(no declarations found)")
        return 0
    for lineno, indent, kind, name in decls:
        pad = "  " * (indent // 4)
        print(f"  L{lineno:<4} {pad}{kind} {name}")
    return 0


def cmd_symbol(root: Path, args: argparse.Namespace) -> int:
    query = args.query
    exact = args.exact
    flags = 0 if args.case_sensitive else re.IGNORECASE
    pattern = re.compile(rf"^{re.escape(query)}$" if exact else re.escape(query), flags)

    matches = 0
    for path in iter_source_files(root, include_tests=not args.main_only):
        _, decls = extract_declarations(path)
        rel = path.relative_to(root).as_posix()
        for lineno, _, kind, name in decls:
            if pattern.search(name):
                print(f"{rel}:{lineno}: {kind} {name}")
                matches += 1
                if args.limit and matches >= args.limit:
                    print(f"... (truncated at {args.limit} matches)")
                    return 0
    if matches == 0:
        print(f"No symbol declarations matching '{query}'.")
    return 0


def cmd_usages(root: Path, args: argparse.Namespace) -> int:
    query = args.symbol
    word_re = re.compile(rf"\b{re.escape(query)}\b")
    matches = 0
    for path in iter_source_files(root, include_tests=not args.main_only, include_sql=args.include_sql):
        rel = path.relative_to(root).as_posix()
        for lineno, line in enumerate(path.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
            if word_re.search(line):
                print(f"{rel}:{lineno}: {line.strip()}")
                matches += 1
                if args.limit and matches >= args.limit:
                    print(f"... (truncated at {args.limit} matches)")
                    return 0
    if matches == 0:
        print(f"No usages found for '{query}'.")
    return 0


def cmd_invariants(root: Path, args: argparse.Namespace) -> int:
    inv_file = root / ".agent" / "invariants.md"
    if not inv_file.exists():
        print(f"Error: {inv_file} not found.", file=sys.stderr)
        return 1

    query = (args.query or "").lower()
    rows: list[tuple[str, str, str]] = []
    for line in inv_file.read_text(encoding="utf-8").splitlines():
        m = INV_ROW_RE.match(line)
        if not m:
            continue
        inv_id = m.group(1)
        cols = [c.strip() for c in m.group(2).split("|")]
        if len(cols) < 4:
            continue
        impl, _db, _tests, status = cols[0], cols[1], cols[2], cols[3]
        if query and query not in line.lower():
            continue
        rows.append((inv_id, status, impl))

    if not rows:
        print(f"No invariants matching '{args.query}'.")
        return 0

    verified = sum(1 for _, st, _ in rows if st == "VERIFIED")
    print(f"Invariants matched: {len(rows)} (VERIFIED: {verified}/{len(rows)})\n")
    for inv_id, status, impl in rows:
        short_impl = impl if len(impl) <= 96 else impl[:93] + "..."
        print(f"{inv_id:<22} [{status:<8}] {short_impl}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Suit repository code-map helper")
    sub = parser.add_subparsers(dest="command", required=True)

    p_sum = sub.add_parser("summary", help="Summarize module sizes and largest files")
    p_sum.add_argument("--top", type=int, default=10, help="Number of largest main files to list")
    p_sum.set_defaults(func=cmd_summary)

    p_out = sub.add_parser("outline", help="Show declarations inside a source file")
    p_out.add_argument("file", help="Path to source file (relative to repo root or absolute)")
    p_out.set_defaults(func=cmd_outline)

    p_sym = sub.add_parser("symbol", help="Search symbol declarations across modules")
    p_sym.add_argument("query", help="Symbol name or substring")
    p_sym.add_argument("--exact", action="store_true", help="Require exact symbol name match")
    p_sym.add_argument("--case-sensitive", action="store_true", help="Case-sensitive match")
    p_sym.add_argument("--main-only", action="store_true", help="Exclude src/test and src/gametest files")
    p_sym.add_argument("--limit", type=int, default=60, help="Max results (0 = unlimited)")
    p_sym.set_defaults(func=cmd_symbol)

    p_use = sub.add_parser("usages", help="Search whole-word usages of a symbol")
    p_use.add_argument("symbol", help="Exact symbol identifier to find")
    p_use.add_argument("--main-only", action="store_true", help="Exclude src/test and src/gametest files")
    p_use.add_argument("--include-sql", action="store_true", help="Also search .sql files")
    p_use.add_argument("--limit", type=int, default=80, help="Max results (0 = unlimited)")
    p_use.set_defaults(func=cmd_usages)

    p_inv = sub.add_parser("invariants", help="List or filter INV-* rows from .agent/invariants.md")
    p_inv.add_argument("query", nargs="?", default="", help="Optional filter substring (ID, keyword, status)")
    p_inv.set_defaults(func=cmd_invariants)

    return parser


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    return args.func(repo_root(), args)


if __name__ == "__main__":
    raise SystemExit(main())
