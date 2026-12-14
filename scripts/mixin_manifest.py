#!/usr/bin/env python3
"""Zero-dependency Mixin manifest & vanilla bytecode fingerprint generator (M-03, M-07, M-09).

Parses all `suit-*.mixins.json` configs and their `.java` / `.kt` Mixin sources across the
15 production modules, runs batched `javap -c -p -s` against Fabric Loom's cached
`minecraft-SERVER-only.jar`, and generates:
  - `.agent/generated/vanilla_targets_baseline.json` (hashes/descriptors/invoke counts ONLY — ZERO bytes of Mojang source or bytecode instructions!)
  - `MIXIN_MANIFEST.md` (summary stats, full Mixin inventory table, and M-09 deprecation checklist)

Usage:
  python3 scripts/mixin_manifest.py                                    # regenerate files
  python3 scripts/mixin_manifest.py --check                            # fail (exit 1) on drift
  python3 scripts/mixin_manifest.py --check --skip-javap               # offline check reusing committed baseline
  python3 scripts/mixin_manifest.py --mc-jar /path/to/mc-server.jar    # explicit jar override
  python3 scripts/mixin_manifest.py --dump-local build/vanilla-targets-dump  # local untracked javap diff dump
"""

from __future__ import annotations

import argparse
import collections
import difflib
import hashlib
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
from dataclasses import dataclass

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
MANIFEST_PATH = REPO_ROOT / "MIXIN_MANIFEST.md"
BASELINE_PATH = REPO_ROOT / ".agent" / "generated" / "vanilla_targets_baseline.json"
GRADLE_PROPERTIES_PATH = REPO_ROOT / "gradle.properties"

INJECTOR_KINDS = (
    "Inject",
    "Redirect",
    "Overwrite",
    "ModifyVariable",
    "ModifyArg",
    "ModifyArgs",
    "ModifyConstant",
    "WrapOperation",
    "WrapMethod",
    "WrapWithCondition",
    "ModifyExpressionValue",
    "ModifyReturnValue",
    "ModifyReceiver",
    "Accessor",
    "Invoker",
)

# Curated Fabric API 0.167.0+26.3 coverage metadata & invariant notes (M-09).
# Key: Mixin simple class name -> (status, notes_inv)
MIXIN_METADATA: dict[str, tuple[str, str]] = {
    "BrigadierCommandNodeMixin": ("No event", "`INV-VCM-001`, H-05: non-reflective in-place `CommandNode` child removal preserving `CommandDispatcher` identity"),
    "HelpCommandMixin": ("No event", "M-04: suppresses vanilla `/help`; replaces `removeRootLiteral` reflection"),
    "MsgCommandMixin": ("No event", "M-06: `@WrapMethod` filters blocked recipients via `SocialWhisperFilterPort`, enforces `CHAT_MUTE`, and records `mc_whisper` JSONL audit entries"),
    "TeamMsgCommandMixin": ("No event", "H-07: enforces `CHAT_MUTE` and records `mc_teammsg` JSONL audit entries on hot-reloaded `/teammsg`/`/tm`"),
    "VanillaCommandRegistryMixin": ("No event", "`INV-VCM-001`, H-05: exposes `CommandDispatcher`, `CommandBuildContext`, and `CommandSelection` for in-place `RootCommandNode` pruning & hot-reload"),
    "CoreCombatTagMixin": ("Replaceable (M-09)", "Legacy; replaced by `AFTER_DAMAGE` + `AFTER_DEATH`"),
    "CombatBallisticIframeMixin": ("No event", "`INV-CMB-002`: saves/restores `damageCooldownTime` & `lastHurt` around ballistic hits"),
    "CombatWeaponInputMixin": ("Partial (keep Mixin)", "`INV-CMB-001`: priority=1100 packet input (`F`/`Q`/`Ctrl+Q`/`handlePunch` + `ackBlockChangesUpTo`)"),
    "ShulkerBoxNestingGuardMixin": ("No event", "`INV-STR-003` / 29-C2: blocks hopper insertion of non-nestable storage items"),
    "ArmorSlotCipherMixin": ("No event", "`INV-CIPHER-KEY`, C-1, H-2, H-5: blocks unauthorized equip & combat/mid-air unequip"),
    "EquippableSwapMixin": ("Partial (keep Mixin)", "`INV-CIPHER-KEY`, H-2, H-5, BK-031: guards right-click swap & clears `authorized_wearer_uuid`"),
    "ExosuitDamageMitigationMixin": ("No event", "ADR-011, H-3, H-18: in-place ballistic/explosion mitigation before `applyItemBlocking`"),
    "ServerGamePacketListenerCombatMixin": ("Partial (keep Mixin)", "`INV-COMBAT-HUD-SAFE`: `Shift+F` Combat Mode toggle, drop lock, virtual HUD container cancel"),
    "ServerPlayerDeathMixin": ("Partial (keep Mixin)", "C-6, `INV-DEATH-LOOT-ONCE`: armory escrow & permadeath salvage before `dropAllDeathLoot`"),
    "ZoneChorusMixin": ("No event", "`INV-ZONE-001`: blocks chorus random teleport across protected boundary"),
    "ZoneCrafterMixin": ("No event", "`INV-ZONE-001`: blocks auto-crafter dispensing into protected zone"),
    "ZoneDispenserMixin": ("No event", "`INV-ZONE-001`: blocks dispenser eject/bucket placement across zone border"),
    "ZoneDropperMixin": ("No event", "`INV-ZONE-001`: blocks dropper injection into protected container/zone"),
    "ZoneExplosionMixin": ("No event", "`INV-ZONE-001`, M-02: entity filter (`@ModifyExpressionValue`), block/fire filtering + shield dome dedup"),
    "ZoneFallingBlockMixin": ("No event", "`INV-ZONE-001`, M-02: blocks falling-block landing (`@WrapOperation`)"),
    "ZoneFireMixin": ("No event", "`INV-ZONE-001`: blocks fire tick, burnout & ignite odds inside protected zone"),
    "ZoneFluidMixin": ("Partial (keep Mixin)", "`INV-ZONE-001`: cross-zone water/fluid flow & slope pathfinding (`fromPos` check)"),
    "ZoneHorseInventoryMixin": ("No event", "`INV-ZONE-001`: blocks horse container access & protected hotbar drop"),
    "ZoneHopperMixin": ("No event", "`INV-ZONE-001`: static `ejectItems`/`suckInItems` cross-boundary hopper guard"),
    "ZoneItemPickupMixin": ("No event", "`INV-ZONE-001`: blocks item pickup in restricted zone"),
    "ZoneLavaMixin": ("Partial (keep Mixin)", "`INV-ZONE-001`, C-2, H-16, M-02: vertical lava cast + `randomTick` ignition (`@WrapWithCondition`)"),
    "ZoneMinecartHopperMixin": ("No event", "`INV-ZONE-001`, AUD-11: blocks hopper minecart floor suction across border"),
    "ZonePistonMixin": ("No event", "`INV-ZONE-001`: blocks cross-boundary piston push/pull resolution"),
    "ZoneProjectileMixin": ("No event", "`INV-ZONE-001`: `SuitProjectileOriginDuck` origin capture & trident refund on blocked hit"),
    "ZoneRandomTeleportMixin": ("No event", "`INV-ZONE-001`: blocks exact random teleport landing inside denied zone"),
    "ZoneSpongeMixin": ("No event", "`INV-ZONE-001`: blocks sponge water absorption across zone border"),
    "ZoneTeleportMixin": ("No event", "`INV-ZONE-001`: blocks ender pearl impact teleport across zone border"),
    "ZoneWithdrawOnlyContainerMixin": ("No event", "`INV-ZONE-001`: enforces `WITHDRAW_ONLY` grace lease container click filter"),
    "ZoneWitherGriefMixin": ("No event", "`INV-ZONE-001`, M-15, M-02: blocks Wither `destroyBlock` (`@WrapOperation`)"),
}

# Exact M-09 partial-coverage deprecation checklist (verified against Fabric API 0.167.0+26.3 bytecode).
M09_PARTIAL_CHECKLIST: list[tuple[str, str, str, str]] = [
    (
        "ServerPlayerDeathMixin",
        "suit-exosuit",
        "`ServerLivingEntityEvents.ALLOW_DEATH`, `AFTER_DEATH`",
        "`AFTER_DEATH` fires at `ServerPlayer.die` `@At(\"TAIL\")` **after** `dropAllDeathLoot` and `sgui$onDeath` — too late for `SuitArmoryGui` escrow settlement (`C-6`, `INV-DEATH-LOOT-ONCE`). `ALLOW_DEATH` is cancellable by later-phase listeners.",
    ),
    (
        "ZoneFluidMixin",
        "suit-zone",
        "`FluidFlowEvents.ALLOW` (`fabric-block-api-v1`)",
        "Callback `(FluidState, LevelAccessor, BlockPos)` passes only `toPos`, dropping `fromPos` and `Direction`; `ZonePolicyEvaluator` requires `crossesDifferentZones` (`fromPrimary` vs `toPrimary`) so intra-zone flow stays allowed. Also lacks `canMaybePassThrough` slope pathfinding hook.",
    ),
    (
        "ZoneLavaMixin",
        "suit-zone",
        "`FluidFlowEvents.ALLOW` (`fabric-block-api-v1`)",
        "Same missing `fromPos`/`Direction` gap on `LavaFluid.spreadTo`, plus zero event coverage for `LavaFluid.randomTick` fire placement or `LavaFluid.isFlammable`.",
    ),
    (
        "CombatWeaponInputMixin",
        "suit-combat",
        "`UseItemCallback`, `UseBlockCallback`, `AttackEntityCallback`",
        "Zero event for `SWAP_ITEM_WITH_OFFHAND` (`F` reload), `DROP_ITEM`/`DROP_ALL_ITEMS` (`Q`/`Ctrl+Q`), or `ServerboundPunchPacket` (`handlePunch` left-click air ADS); also requires priority `1100` packet cancel + `ackBlockChangesUpTo(sequence)`.",
    ),
    (
        "ServerGamePacketListenerCombatMixin",
        "suit-exosuit",
        "`UseItemCallback`, `UseBlockCallback`, `AttackBlockCallback`",
        "Zero event for `SWAP_ITEM_WITH_OFFHAND` (`Shift+F` Combat Mode toggle), `DROP_ITEM`/`DROP_ALL_ITEMS`, `ServerboundContainerClickPacket` (blind virtual HUD click guard), or same-tick `UseItemOn`→`UseItem` dedup.",
    ),
    (
        "EquippableSwapMixin",
        "suit-exosuit",
        "`UseItemCallback`, `ServerEntityEvents.EQUIPMENT_CHANGE`",
        "`UseItemCallback` covers right-click-air only (misses dispenser/other `Equippable.swapWithEquipmentSlot` callers); `EQUIPMENT_CHANGE` is post-facto and non-cancellable (cannot block combat/mid-air hot-swap or clear `authorized_wearer_uuid` before `copyAndClear()`).",
    ),
]


@dataclass(frozen=True)
class InjectorEntry:
    kind: str
    method_refs: tuple[str, ...]
    at_values: tuple[str, ...]
    at_targets: tuple[str, ...]


@dataclass(frozen=True)
class MixinEntry:
    module: str
    config_name: str
    package: str
    name: str
    lang: str  # "Java" | "Kotlin"
    rel_path: str
    target_classes: tuple[str, ...]
    priority: int
    injectors: tuple[InjectorEntry, ...]
    shadow_count: int
    unique_count: int


@dataclass(frozen=True)
class TargetMethodFingerprint:
    target_class: str
    method_name: str
    descriptor: str
    sha256: str
    invoke_count: int


def read_gradle_properties() -> dict[str, str]:
    props: dict[str, str] = {}
    for line in GRADLE_PROPERTIES_PATH.read_text(encoding="utf-8").splitlines():
        s = line.strip()
        if not s or s.startswith("#") or "=" not in s:
            continue
        k, v = s.split("=", 1)
        props[k.strip()] = v.strip()
    return props


def strip_comments(src: str, is_kotlin: bool, strip_strings: bool = False) -> str:
    """Single-pass comment (and optionally string/char) stripper preserving line breaks."""
    out: list[str] = []
    n = len(src)
    i = 0
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if c == "/" and nxt == "/":
            out.append("  ")
            i += 2
            while i < n and src[i] != "\n":
                out.append(" ")
                i += 1
        elif c == "/" and nxt == "*":
            out.append("  ")
            i += 2
            depth = 1
            while i < n and depth > 0:
                if is_kotlin and i + 1 < n and src[i] == "/" and src[i + 1] == "*":
                    out.append("  ")
                    depth += 1
                    i += 2
                elif i + 1 < n and src[i] == "*" and src[i + 1] == "/":
                    out.append("  ")
                    depth -= 1
                    i += 2
                else:
                    out.append("\n" if src[i] == "\n" else " ")
                    i += 1
        elif c == '"' and i + 2 < n and src[i : i + 3] == '"""':
            out.append("   " if strip_strings else '"""')
            i += 3
            while i < n:
                if i + 2 < n and src[i : i + 3] == '"""':
                    out.append("   " if strip_strings else '"""')
                    i += 3
                    while i < n and src[i] == '"':
                        out.append(" " if strip_strings else '"')
                        i += 1
                    break
                ch = src[i]
                out.append(("\n" if ch == "\n" else " ") if strip_strings else ch)
                i += 1
        elif c == '"':
            out.append(" " if strip_strings else '"')
            i += 1
            while i < n:
                ch = src[i]
                if ch == "\\" and i + 1 < n:
                    ch2 = src[i + 1]
                    if strip_strings:
                        out.append(" ")
                        out.append("\n" if ch2 == "\n" else " ")
                    else:
                        out.append(ch)
                        out.append(ch2)
                    i += 2
                elif ch == '"':
                    out.append(" " if strip_strings else '"')
                    i += 1
                    break
                else:
                    out.append(("\n" if ch == "\n" else " ") if strip_strings else ch)
                    i += 1
        elif c == "'":
            out.append(" " if strip_strings else "'")
            i += 1
            while i < n:
                ch = src[i]
                if ch == "\\" and i + 1 < n:
                    out.append("  " if strip_strings else src[i : i + 2])
                    i += 2
                elif ch == "'":
                    out.append(" " if strip_strings else "'")
                    i += 1
                    break
                else:
                    out.append(("\n" if ch == "\n" else " ") if strip_strings else ch)
                    i += 1
        else:
            out.append(c)
            i += 1
    return "".join(out)


def extract_balanced_parens(text: str, open_idx: int) -> tuple[str, int]:
    """Return `(inner_text, close_idx)` for balanced `(...)` starting at `open_idx`, string-aware."""
    assert text[open_idx] == "("
    depth = 0
    i = open_idx
    n = len(text)
    while i < n:
        c = text[i]
        if c == '"' and i + 2 < n and text[i : i + 3] == '"""':
            i += 3
            while i < n:
                if i + 2 < n and text[i : i + 3] == '"""':
                    i += 3
                    while i < n and src_at(text, i) == '"':
                        i += 1
                    break
                i += 1
            continue
        if c == '"':
            i += 1
            while i < n:
                if text[i] == "\\" and i + 1 < n:
                    i += 2
                elif text[i] == '"':
                    i += 1
                    break
                else:
                    i += 1
            continue
        if c == "'":
            i += 1
            while i < n:
                if text[i] == "\\" and i + 1 < n:
                    i += 2
                elif text[i] == "'":
                    i += 1
                    break
                else:
                    i += 1
            continue
        if c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
            if depth == 0:
                return text[open_idx + 1 : i], i
        i += 1
    raise ValueError(f"Unbalanced '(' at offset {open_idx}")


def src_at(text: str, idx: int) -> str:
    return text[idx] if idx < len(text) else ""


def split_top_level(text: str, sep: str = ",") -> list[str]:
    """Split `text` on `sep` at bracket/paren/brace depth 0, respecting strings."""
    parts: list[str] = []
    start = 0
    depth = 0
    i = 0
    n = len(text)
    while i < n:
        c = text[i]
        if c == '"':
            i += 1
            while i < n:
                if text[i] == "\\" and i + 1 < n:
                    i += 2
                elif text[i] == '"':
                    i += 1
                    break
                else:
                    i += 1
            continue
        if c == "'":
            i += 1
            while i < n:
                if text[i] == "\\" and i + 1 < n:
                    i += 2
                elif text[i] == "'":
                    i += 1
                    break
                else:
                    i += 1
            continue
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        elif c == sep and depth == 0:
            parts.append(text[start:i].strip())
            start = i + 1
        i += 1
    tail = text[start:].strip()
    if tail:
        parts.append(tail)
    return parts


STRING_LITERAL_RE = re.compile(r'"((?:\\.|[^"\\])*)"')


def decode_string_expr(expr: str) -> str | None:
    """Decode a single or `+`-concatenated string literal expression."""
    lits = STRING_LITERAL_RE.findall(expr)
    if not lits:
        return None
    joined = "".join(bytes(s, "utf-8").decode("unicode_escape") for s in lits)
    return joined


def extract_string_list(expr: str) -> list[str]:
    expr = expr.strip()
    if (expr.startswith("{") and expr.endswith("}")) or (expr.startswith("[") and expr.endswith("]")):
        inner = expr[1:-1].strip()
        if not inner:
            return []
        result = []
        for item in split_top_level(inner):
            val = decode_string_expr(item)
            if val is not None:
                result.append(val)
        return result
    val = decode_string_expr(expr)
    return [val] if val is not None else []


def parse_annotation_args(body: str) -> tuple[list[str], dict[str, str]]:
    positional: list[str] = []
    named: dict[str, str] = {}
    for item in split_top_level(body):
        m = re.match(r"^([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.+)$", item, re.S)
        if m:
            named[m.group(1)] = m.group(2).strip()
        else:
            positional.append(item)
    return positional, named


def parse_imports(clean_src: str) -> dict[str, str]:
    imports: dict[str, str] = {}
    for m in re.finditer(
        r"^\s*import\s+(?:static\s+)?([A-Za-z0-9_.$]+)(?:\s+as\s+([A-Za-z0-9_]+))?\s*;?",
        clean_src,
        re.M,
    ):
        fqn = m.group(1)
        alias = m.group(2) or fqn.rsplit(".", 1)[-1]
        imports[alias] = fqn
    return imports


def resolve_class_name(raw: str, imports: dict[str, str], package: str) -> str:
    raw = raw.strip()
    raw = re.sub(r"(?:::class|\.class)$", "", raw).strip()
    if "." in raw:
        head, rest = raw.split(".", 1)
        if head in imports:
            return f"{imports[head]}${rest.replace('.', '$')}"
        return raw
    if raw in imports:
        return imports[raw]
    return f"{package}.{raw}" if package else raw


AT_ANN_RE = re.compile(r"@(?:[A-Za-z0-9_.]+\.)?At\s*\(")


def parse_at_annotations(at_expr: str) -> tuple[tuple[str, ...], tuple[str, ...]]:
    values: list[str] = []
    targets: list[str] = []
    pos = 0
    while True:
        m = AT_ANN_RE.search(at_expr, pos)
        if not m:
            break
        open_idx = m.end() - 1
        inner, close_idx = extract_balanced_parens(at_expr, open_idx)
        positional, named = parse_annotation_args(inner)
        val_raw = named.get("value") or (positional[0] if positional else "")
        val = decode_string_expr(val_raw) or val_raw.strip()
        if val:
            values.append(val)
        tgt_raw = named.get("target")
        if tgt_raw:
            tgt = decode_string_expr(tgt_raw)
            if tgt:
                targets.append(tgt)
        pos = close_idx + 1
    return tuple(values), tuple(targets)


def find_annotations(clean_src: str, no_str_src: str, names: tuple[str, ...]) -> list[tuple[str, str]]:
    """Find `@(fqn.)?Name(...)` outside comments/strings, returning `(simple_name, inner_args)`."""
    pattern = re.compile(r"@(?:[A-Za-z0-9_.]+\.)?(" + "|".join(names) + r")\s*\(")
    found: list[tuple[str, str]] = []
    pos = 0
    while True:
        m = pattern.search(no_str_src, pos)
        if not m:
            break
        open_idx = m.end() - 1
        inner, close_idx = extract_balanced_parens(clean_src, open_idx)
        found.append((m.group(1), inner))
        pos = close_idx + 1
    return found


def parse_mixin_source(module: str, config_name: str, package: str, name: str, path: pathlib.Path) -> MixinEntry:
    is_kotlin = path.suffix == ".kt"
    raw = path.read_text(encoding="utf-8")
    clean_src = strip_comments(raw, is_kotlin=is_kotlin, strip_strings=False)
    no_str_src = strip_comments(raw, is_kotlin=is_kotlin, strip_strings=True)
    imports = parse_imports(no_str_src)

    mixin_anns = find_annotations(clean_src, no_str_src, ("Mixin",))
    if not mixin_anns:
        raise ValueError(f"{path}: missing @Mixin annotation")
    _, mixin_body = mixin_anns[0]
    positional, named = parse_annotation_args(mixin_body)

    targets: list[str] = []
    val_expr = named.get("value") or (positional[0] if positional else "")
    if val_expr:
        ve = val_expr.strip()
        if (ve.startswith("{") and ve.endswith("}")) or (ve.startswith("[") and ve.endswith("]")):
            items = split_top_level(ve[1:-1])
        else:
            items = [ve]
        for item in items:
            item = item.strip()
            if item.endswith(".class") or item.endswith("::class"):
                targets.append(resolve_class_name(item, imports, package))
    if "targets" in named:
        for t in extract_string_list(named["targets"]):
            targets.append(t.replace("/", "."))

    priority = 1000
    if "priority" in named:
        pm = re.search(r"-?\d+", named["priority"])
        if pm:
            priority = int(pm.group(0))

    injectors: list[InjectorEntry] = []
    for kind, body in find_annotations(clean_src, no_str_src, INJECTOR_KINDS):
        pos_args, kw_args = parse_annotation_args(body)
        if "method" in kw_args:
            method_refs = extract_string_list(kw_args["method"])
        elif kind in ("Accessor", "Invoker") and ("value" in kw_args or pos_args):
            method_refs = extract_string_list(kw_args.get("value", pos_args[0]))
        else:
            method_refs = []
        at_vals, at_tgts = parse_at_annotations(kw_args.get("at", ""))
        injectors.append(
            InjectorEntry(
                kind=kind,
                method_refs=tuple(method_refs),
                at_values=at_vals,
                at_targets=at_tgts,
            )
        )

    shadow_count = len(re.findall(r"@(?:[A-Za-z0-9_.]+\.)?Shadow\b", no_str_src))
    unique_count = len(re.findall(r"@(?:[A-Za-z0-9_.]+\.)?Unique\b", no_str_src))

    return MixinEntry(
        module=module,
        config_name=config_name,
        package=package,
        name=name,
        lang="Kotlin" if is_kotlin else "Java",
        rel_path=path.relative_to(REPO_ROOT).as_posix(),
        target_classes=tuple(targets),
        priority=priority,
        injectors=tuple(injectors),
        shadow_count=shadow_count,
        unique_count=unique_count,
    )


def discover_mixins() -> list[MixinEntry]:
    entries: list[MixinEntry] = []
    config_paths = sorted(REPO_ROOT.glob("suit-*/src/main/resources/suit-*.mixins.json"))
    for cfg_path in config_paths:
        module = cfg_path.relative_to(REPO_ROOT).parts[0]
        cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
        pkg = cfg["package"]
        pkg_rel = pathlib.Path(*pkg.split("."))
        names = [
            *cfg.get("mixins", []),
            *cfg.get("server", []),
            *cfg.get("client", []),
        ]
        for name in sorted(names):
            cls_rel = pathlib.Path(*name.split("."))
            java_path = REPO_ROOT / module / "src/main/java" / pkg_rel / f"{cls_rel}.java"
            kt_path = REPO_ROOT / module / "src/main/kotlin" / pkg_rel / f"{cls_rel}.kt"
            if java_path.is_file() and kt_path.is_file():
                raise RuntimeError(f"Duplicate Mixin source for {module}:{name}: both .java and .kt exist")
            src_path = java_path if java_path.is_file() else kt_path
            if not src_path.is_file():
                raise RuntimeError(f"Missing Mixin source for {module}:{name} declared in {cfg_path.name}")
            entries.append(parse_mixin_source(module, cfg_path.name, pkg, name, src_path))
    return sorted(entries, key=lambda e: (e.module, e.name))


def resolve_mc_jar(mc_version: str, override: str | None) -> pathlib.Path | None:
    if override:
        p = pathlib.Path(override).expanduser().resolve()
        return p if p.is_file() else None
    candidates: list[pathlib.Path] = []
    gradle_home = os.environ.get("GRADLE_USER_HOME")
    if gradle_home:
        candidates.append(pathlib.Path(gradle_home) / "caches/fabric-loom" / mc_version / "minecraft-SERVER-only.jar")
    candidates.append(pathlib.Path.home() / ".gradle/caches/fabric-loom" / mc_version / "minecraft-SERVER-only.jar")
    candidates.append(REPO_ROOT / ".gradle/loom-cache" / mc_version / "minecraft-SERVER-only.jar")
    for c in candidates:
        if c.is_file():
            return c
    return None


CLASS_HEADER_RE = re.compile(
    r"^(?:public |protected |private |abstract |final |static |sealed |non-sealed )*"
    r"(?:class|interface|enum|record)\s+([^\s<{]+)"
)
INVOKE_OP_RE = re.compile(r"^\s+\d+:\s+invoke(?:virtual|special|static|interface|dynamic)\b")


def extract_javap_method_name(member_header: str, class_fqn: str) -> str:
    h = member_header.strip()
    if h == "static {};":
        return "<clinit>"
    before_paren = h.split("(", 1)[0].strip()
    token = before_paren.split()[-1]
    if token == class_fqn or token == class_fqn.replace("$", ".") or token == class_fqn.rsplit(".", 1)[-1]:
        return "<init>"
    return token


def resolve_extra_classpath_jars() -> list[pathlib.Path]:
    bases: list[pathlib.Path] = []
    gradle_home = os.environ.get("GRADLE_USER_HOME")
    if gradle_home:
        bases.append(pathlib.Path(gradle_home) / "caches/modules-2/files-2.1/com.mojang/brigadier")
    bases.append(pathlib.Path.home() / ".gradle/caches/modules-2/files-2.1/com.mojang/brigadier")
    bases.append(REPO_ROOT / ".gradle/caches/modules-2/files-2.1/com.mojang/brigadier")
    for base in bases:
        if not base.is_dir():
            continue
        jars = sorted(
            p for p in base.rglob("brigadier-*.jar")
            if not p.name.endswith("-sources.jar") and not p.name.endswith("-javadoc.jar")
        )
        if jars:
            return [jars[-1]]
    return []


def run_javap_batch(
    mc_jar: pathlib.Path,
    target_classes: list[str],
    dump_dir: pathlib.Path | None = None,
) -> dict[str, dict[tuple[str, str], TargetMethodFingerprint]]:
    """Run a single batched `javap -c -p -s` call for all unique target classes."""
    javap = shutil.which("javap")
    if not javap:
        java_home = os.environ.get("JAVA_HOME")
        if java_home:
            cand = pathlib.Path(java_home) / "bin" / "javap"
            if cand.is_file():
                javap = str(cand)
    if not javap:
        raise RuntimeError("`javap` binary not found on PATH or JAVA_HOME/bin")

    cp_entries = [str(mc_jar), *[str(j) for j in resolve_extra_classpath_jars()]]
    cmd = [javap, "-c", "-p", "-s", "-cp", os.pathsep.join(cp_entries), *sorted(target_classes)]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        raise RuntimeError(f"javap exited with {proc.returncode}:\n{proc.stderr.strip()}")

    result: dict[str, dict[tuple[str, str], TargetMethodFingerprint]] = {}
    class_raw_lines: dict[str, list[str]] = {}
    pending_compiled_from: str | None = None
    cur_class: str | None = None
    cur_method_name: str | None = None
    cur_desc: str | None = None
    in_code = False
    code_lines: list[str] = []

    def flush_method() -> None:
        nonlocal cur_method_name, cur_desc, in_code, code_lines
        if cur_class is not None and cur_method_name is not None and cur_desc is not None:
            payload = "\n".join(code_lines).encode("utf-8") if code_lines else b"<no-code>"
            digest = hashlib.sha256(payload).hexdigest()
            invokes = sum(1 for ln in code_lines if INVOKE_OP_RE.match(ln))
            result.setdefault(cur_class, {})[(cur_method_name, cur_desc)] = TargetMethodFingerprint(
                target_class=cur_class,
                method_name=cur_method_name,
                descriptor=cur_desc,
                sha256=digest,
                invoke_count=invokes,
            )
        cur_method_name = None
        cur_desc = None
        in_code = False
        code_lines = []

    for raw_line in proc.stdout.splitlines():
        line = raw_line.rstrip()
        if line.startswith("Compiled from "):
            flush_method()
            pending_compiled_from = line
            continue

        cm = CLASS_HEADER_RE.match(line)
        if cm and line.endswith("{"):
            flush_method()
            cur_class = cm.group(1)
            result.setdefault(cur_class, {})
            buf: list[str] = []
            if pending_compiled_from is not None:
                buf.append(pending_compiled_from)
                pending_compiled_from = None
            buf.append(line)
            class_raw_lines[cur_class] = buf
            continue

        if cur_class is not None:
            class_raw_lines[cur_class].append(line)

        if line == "}":
            flush_method()
            cur_class = None
            continue

        if cur_class is None:
            continue

        if line.startswith("  ") and not line.startswith("   ") and line.endswith(";"):
            flush_method()
            if ("(" in line and ")" in line) or line.strip() == "static {};":
                cur_method_name = extract_javap_method_name(line, cur_class)
            continue

        if cur_method_name is not None:
            if line.startswith("    descriptor: "):
                cur_desc = line[len("    descriptor: ") :].strip()
                continue
            if line == "    Code:":
                in_code = True
                code_lines = []
                continue
            if in_code:
                if line == "":
                    flush_method()
                else:
                    code_lines.append(line)

    flush_method()

    if dump_dir is not None:
        dump_dir.mkdir(parents=True, exist_ok=True)
        for cls_name, lines in sorted(class_raw_lines.items()):
            out_file = dump_dir / f"{cls_name}.javap.txt"
            out_file.write_text("\n".join(lines) + "\n", encoding="utf-8")

    return result


def split_method_ref(ref: str) -> tuple[str, str | None]:
    ref = ref.strip()
    if "(" in ref:
        idx = ref.index("(")
        return ref[:idx], ref[idx:]
    return ref, None


def resolve_fingerprints(
    mixins: list[MixinEntry],
    javap_index: dict[str, dict[tuple[str, str], TargetMethodFingerprint]],
    skip_javap: bool = False,
) -> tuple[list[TargetMethodFingerprint], dict[tuple[str, str], list[TargetMethodFingerprint]]]:
    """Match every Mixin injector `(targetClass, methodRef)` against `javap_index`."""
    unique_fps: dict[tuple[str, str, str], TargetMethodFingerprint] = {}
    ref_map: dict[tuple[str, str], list[TargetMethodFingerprint]] = {}
    missing: list[str] = []

    for mx in mixins:
        for cls_name in mx.target_classes:
            cls_methods = javap_index.get(cls_name)
            if cls_methods is None:
                if skip_javap and not mx.injectors:
                    continue
                missing.append(f"{mx.module}:{mx.name} -> target class '{cls_name}' not found in MC jar")
                continue
            for inj in mx.injectors:
                for ref in inj.method_refs:
                    m_name, explicit_desc = split_method_ref(ref)
                    if explicit_desc is not None:
                        fp = cls_methods.get((m_name, explicit_desc))
                        matched = [fp] if fp is not None else []
                    else:
                        matched = [
                            fp
                            for (mn, _), fp in sorted(cls_methods.items())
                            if mn == m_name
                        ]
                    if not matched:
                        missing.append(f"{mx.module}:{mx.name} -> method '{cls_name}.{ref}' not found in MC jar")
                        continue
                    ref_map[(cls_name, ref)] = matched
                    for fp in matched:
                        unique_fps[(fp.target_class, fp.method_name, fp.descriptor)] = fp

    if missing:
        raise RuntimeError("Failed to resolve Mixin target(s):\n  - " + "\n  - ".join(sorted(set(missing))))

    sorted_fps = [unique_fps[k] for k in sorted(unique_fps)]
    return sorted_fps, ref_map


def load_baseline_index(path: pathlib.Path) -> tuple[dict, dict[str, dict[tuple[str, str], TargetMethodFingerprint]]]:
    if not path.is_file():
        raise RuntimeError(f"Baseline file missing: {path} (cannot use --skip-javap without existing baseline)")
    data = json.loads(path.read_text(encoding="utf-8"))
    index: dict[str, dict[tuple[str, str], TargetMethodFingerprint]] = {}
    for row in data.get("targets", []):
        fp = TargetMethodFingerprint(
            target_class=row["targetClass"],
            method_name=row["methodName"],
            descriptor=row["descriptor"],
            sha256=row["sha256"],
            invoke_count=int(row["invokeCount"]),
        )
        index.setdefault(fp.target_class, {})[(fp.method_name, fp.descriptor)] = fp
    return data, index


def render_baseline_json(
    mc_version: str,
    fabric_api_version: str,
    fingerprints: list[TargetMethodFingerprint],
) -> str:
    payload = {
        "schemaVersion": 1,
        "minecraftVersion": mc_version,
        "fabricApiVersion": fabric_api_version,
        "note": "Bytecode SHA-256 fingerprints generated via `javap -c -p -s` against Loom-cached minecraft-SERVER-only.jar. Contains ZERO bytes of Mojang source or raw bytecode instructions.",
        "targets": [
            {
                "targetClass": fp.target_class,
                "methodName": fp.method_name,
                "descriptor": fp.descriptor,
                "sha256": fp.sha256,
                "invokeCount": fp.invoke_count,
            }
            for fp in fingerprints
        ],
    }
    return json.dumps(payload, indent=2) + "\n"


def format_injector_summary(mx: MixinEntry) -> str:
    counts = collections.Counter(inj.kind for inj in mx.injectors)
    parts = [f"`@{k}`×{counts[k]}" for k in INJECTOR_KINDS if counts[k] > 0]
    if mx.shadow_count:
        parts.append(f"`@Shadow`×{mx.shadow_count}")
    if mx.unique_count:
        parts.append(f"`@Unique`×{mx.unique_count}")
    if mx.priority != 1000:
        parts.append(f"prio={mx.priority}")
    return ", ".join(parts) if parts else "—"


def render_manifest_md(
    mc_version: str,
    fabric_api_version: str,
    mixins: list[MixinEntry],
    fingerprints: list[TargetMethodFingerprint],
    ref_map: dict[tuple[str, str], list[TargetMethodFingerprint]],
) -> str:
    java_count = sum(1 for m in mixins if m.lang == "Java")
    kt_count = sum(1 for m in mixins if m.lang == "Kotlin")
    modules_count = len({m.module for m in mixins})
    unique_classes = len({c for m in mixins for c in m.target_classes})

    inj_counts = collections.Counter(inj.kind for m in mixins for inj in m.injectors)
    total_injectors = sum(inj_counts.values())
    total_shadows = sum(m.shadow_count for m in mixins)
    total_uniques = sum(m.unique_count for m in mixins)

    inj_breakdown = ", ".join(f"`@{k}`: **{inj_counts[k]}**" for k in INJECTOR_KINDS if inj_counts[k] > 0)

    status_counts = collections.Counter(
        MIXIN_METADATA.get(m.name, ("No event", "—"))[0] for m in mixins
    )
    active_names = {m.name for m in mixins}
    core_combat_retired = "CoreCombatTagMixin" not in active_names

    lines: list[str] = [
        "# Suit Mixin Manifest & Vanilla Target Baseline (`M-03` / `M-07` / `M-09`)",
        "",
        "> **Auto-generated** by [`scripts/mixin_manifest.py`](scripts/mixin_manifest.py). Do not edit manually.",
        "> Regenerate: `python3 scripts/mixin_manifest.py` · CI check: `python3 scripts/mixin_manifest.py --check`",
        "> Local MC `27.x` diff dump (untracked): `python3 scripts/mixin_manifest.py --dump-local build/vanilla-targets-dump`",
        "> Bytecode fingerprint baseline: [`.agent/generated/vanilla_targets_baseline.json`](.agent/generated/vanilla_targets_baseline.json) (**0 bytes** of Mojang source or raw bytecode committed).",
        "",
        "## 1. Summary",
        "",
        "| Metric | Value |",
        "|---|---|",
        f"| Minecraft / Fabric API | `{mc_version}` (Unobfuscated server-only) / `{fabric_api_version}` |",
        f"| Modules with Mixins | **{modules_count}** (`suit-combat`, `suit-core`, `suit-exosuit`, `suit-storage`, `suit-zone`) |",
        f"| Registered Mixins | **{len(mixins)}** (**{java_count} Java** + **{kt_count} legacy Kotlin** Option B allowlist) |",
        f"| Unique Vanilla Target Classes / Methods | **{unique_classes}** classes / **{len(fingerprints)}** fingerprinted methods |",
        f"| Total Injectors | **{total_injectors}** ({inj_breakdown}) |",
        f"| Supporting Annotations | `@Shadow`: **{total_shadows}**, `@Unique`: **{total_uniques}** |",
        f"| Fabric API `{fabric_api_version}` Coverage | Partial (keep Mixin): **{status_counts['Partial (keep Mixin)']}**, No event: **{status_counts['No event']}**"
        + (
            ", Replaceable: **0** (`CoreCombatTagMixin` retired)"
            if core_combat_retired
            else f", Replaceable: **{status_counts['Replaceable (M-09)']}**"
        )
        + " |",
        "",
        f"## 2. Full Mixin Inventory ({len(mixins)} Mixins)",
        "",
        "| Module | Mixin | Lang | Target Class | Injectors | Descriptor(s) | Bytecode SHA-256 (12 hex) | Fabric API 0.167.0 Status | Notes/INV |",
        "|---|---|---|---|---|---|---|---|---|",
    ]

    for mx in mixins:
        target_str = "<br>".join(f"`{c}`" for c in mx.target_classes)
        seen_fps: list[TargetMethodFingerprint] = []
        seen_keys: set[tuple[str, str, str]] = set()
        for cls_name in mx.target_classes:
            for inj in mx.injectors:
                for ref in inj.method_refs:
                    for fp in ref_map.get((cls_name, ref), []):
                        key = (fp.target_class, fp.method_name, fp.descriptor)
                        if key not in seen_keys:
                            seen_keys.add(key)
                            seen_fps.append(fp)
        desc_str = "<br>".join(f"`{fp.method_name}{fp.descriptor}`" for fp in seen_fps) or "—"
        hash_str = "<br>".join(f"`{fp.sha256[:12]}` ({fp.invoke_count} inv)" for fp in seen_fps) or "—"
        status, notes = MIXIN_METADATA.get(mx.name, ("No event", "—"))
        lines.append(
            f"| `{mx.module}` | [`{mx.name}`]({mx.rel_path}) | {mx.lang} | {target_str} | "
            f"{format_injector_summary(mx)} | {desc_str} | {hash_str} | {status} | {notes} |"
        )

    lines.extend([
        "",
        f"## 3. Fabric API `{fabric_api_version}` Deprecation Checklist (`M-09`)",
        "",
        "### 3.1 Retired Mixins",
        "",
        (
            "- **`CoreCombatTagMixin`** (`suit-core`, **RETIRED**): Replaced with official Fabric API "
            "`ServerLivingEntityEvents.AFTER_DAMAGE` + `ServerLivingEntityEvents.AFTER_DEATH` wired in `SuitCoreRuntime` "
            "to `CombatTagTracker.onLivingDamaged` and `CombatTagTracker.onLivingKilled` (skipping dead-victim re-tagging on killing blows)."
            if core_combat_retired
            else "- **`CoreCombatTagMixin`** (`suit-core`, **PENDING RETIREMENT**): Replaceable via `ServerLivingEntityEvents.AFTER_DAMAGE` + `AFTER_DEATH`."
        ),
        "",
        f"### 3.2 Partially Covered — Keep Mixin ({len(M09_PARTIAL_CHECKLIST)} Mixins)",
        "",
        f"Re-evaluate this table during the `M5-4` Minecraft `27.x` upgrade whenever Fabric API adds richer event arguments or timing phases.",
        "",
        "| Mixin | Module | Relevant Fabric API Event(s) | Verified Gap Blocking Replacement |",
        "|---|---|---|---|",
    ])

    for mx_name, mod_name, events, gap in M09_PARTIAL_CHECKLIST:
        lines.append(f"| `{mx_name}` | `{mod_name}` | {events} | {gap} |")

    no_event_count = status_counts["No event"]
    lines.extend([
        "",
        f"### 3.3 No Official Event ({no_event_count} Active Mixins)",
        "",
        f"The remaining **{no_event_count}** active Mixins listed as `No event` in Section 2 have no equivalent official event in Fabric API `{fabric_api_version}` (command suppression, ballistic i-frames, in-place damage modification, armor-slot gating, shulker hopper nesting, and 18 zone protection hooks).",
        "",
    ])

    return "\n".join(lines)


def diff_text(label: str, existing: str, expected: str, max_lines: int = 80) -> str:
    diff = list(
        difflib.unified_diff(
            existing.splitlines(keepends=True),
            expected.splitlines(keepends=True),
            fromfile=f"{label} (on disk)",
            tofile=f"{label} (expected)",
        )
    )
    if len(diff) > max_lines:
        return "".join(diff[:max_lines]) + f"\n... ({len(diff) - max_lines} more diff lines omitted)\n"
    return "".join(diff)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Generate or verify Suit Mixin manifest and vanilla target bytecode baseline.")
    parser.add_argument("--check", action="store_true", help="Verify committed manifest and baseline match current sources (exit 1 on drift).")
    parser.add_argument("--mc-jar", default=None, help="Explicit path to Loom-cached minecraft-SERVER-only.jar.")
    parser.add_argument("--dump-local", default=None, help="Optional untracked output directory to write raw `javap -c -p -s` class dumps for MC upgrade diffing.")
    parser.add_argument("--skip-javap", action="store_true", help="Reuse existing baseline JSON without running javap (explicit offline fallback only).")
    args = parser.parse_args(argv)

    if args.skip_javap and args.dump_local:
        print("ERROR: --dump-local cannot be combined with --skip-javap.", file=sys.stderr)
        return 1

    props = read_gradle_properties()
    mc_version = props["minecraft_version"]
    fabric_api_version = props["fabric_api_version"]

    mixins = discover_mixins()
    target_classes = sorted({c for m in mixins for c in m.target_classes})

    if args.skip_javap:
        _, javap_index = load_baseline_index(BASELINE_PATH)
    else:
        mc_jar = resolve_mc_jar(mc_version, args.mc_jar)
        if mc_jar is None:
            print(
                f"ERROR: Could not locate Loom-cached minecraft-SERVER-only.jar for MC {mc_version}. "
                "Run Gradle once, pass --mc-jar <path>, or explicitly pass --skip-javap.",
                file=sys.stderr,
            )
            return 1
        dump_dir = pathlib.Path(args.dump_local) if args.dump_local else None
        if dump_dir is not None and not dump_dir.is_absolute():
            dump_dir = REPO_ROOT / dump_dir
        javap_index = run_javap_batch(mc_jar, target_classes, dump_dir=dump_dir)

    fingerprints, ref_map = resolve_fingerprints(mixins, javap_index, skip_javap=args.skip_javap)
    expected_baseline = render_baseline_json(mc_version, fabric_api_version, fingerprints)
    expected_manifest = render_manifest_md(mc_version, fabric_api_version, mixins, fingerprints, ref_map)

    if args.check:
        drifted = False
        if not args.skip_javap:
            if not BASELINE_PATH.is_file():
                print(f"DRIFT: missing {BASELINE_PATH.relative_to(REPO_ROOT)}", file=sys.stderr)
                drifted = True
            else:
                cur_base = BASELINE_PATH.read_text(encoding="utf-8")
                if cur_base != expected_baseline:
                    print(diff_text(BASELINE_PATH.relative_to(REPO_ROOT).as_posix(), cur_base, expected_baseline), file=sys.stderr)
                    drifted = True
        if not MANIFEST_PATH.is_file():
            print(f"DRIFT: missing {MANIFEST_PATH.relative_to(REPO_ROOT)}", file=sys.stderr)
            drifted = True
        else:
            cur_md = MANIFEST_PATH.read_text(encoding="utf-8")
            if cur_md != expected_manifest:
                print(diff_text(MANIFEST_PATH.relative_to(REPO_ROOT).as_posix(), cur_md, expected_manifest), file=sys.stderr)
                drifted = True
        if drifted:
            print("ERROR: Mixin manifest / vanilla target baseline drifted. Run: python3 scripts/mixin_manifest.py", file=sys.stderr)
            return 1
        java_n = sum(1 for m in mixins if m.lang == "Java")
        kt_n = len(mixins) - java_n
        mode = "skip-javap" if args.skip_javap else "javap-verified"
        print(
            f"mixin_manifest.py --check PASSED ({mode}): "
            f"{java_n} Java + {kt_n} legacy Kotlin = {len(mixins)} Mixins, {len(fingerprints)} target methods."
        )
        return 0

    if not args.skip_javap:
        BASELINE_PATH.parent.mkdir(parents=True, exist_ok=True)
        BASELINE_PATH.write_text(expected_baseline, encoding="utf-8")
    MANIFEST_PATH.write_text(expected_manifest, encoding="utf-8")

    java_n = sum(1 for m in mixins if m.lang == "Java")
    kt_n = len(mixins) - java_n
    print(
        f"Generated {MANIFEST_PATH.relative_to(REPO_ROOT)} and {BASELINE_PATH.relative_to(REPO_ROOT)}: "
        f"{java_n} Java + {kt_n} legacy Kotlin = {len(mixins)} Mixins, {len(fingerprints)} target methods."
    )
    if args.dump_local:
        print(f"Wrote untracked local javap class dumps to {args.dump_local}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
