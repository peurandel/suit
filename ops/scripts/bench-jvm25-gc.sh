#!/usr/bin/env bash
set -euo pipefail

# Quick Java 25 GC flag smoke & effective-flag comparison helper (`ADR-029`).
# Compares Generational ZGC + JEP 519 COH (default) vs Generational Shenandoah (JEP 521) + COH.

JAVA_BIN="${JAVA_BIN:-java}"

run_profile() {
  local label="$1"
  shift
  echo "=== Profile: ${label} ==="
  "${JAVA_BIN}" "$@" -XX:+PrintFlagsFinal -version 2>&1 \
    | grep -E "UseZGC|UseShenandoahGC|ShenandoahGCMode|UseCompactObjectHeaders|UseCompressedClassPointers|UseCompressedOops|GC " \
    || true
  echo
}

run_profile "ZGC + CompactObjectHeaders (default)" \
  -XX:+UseZGC -XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+DisableExplicitGC

run_profile "Generational Shenandoah (JEP 521) + CompactObjectHeaders" \
  -XX:+UseShenandoahGC -XX:ShenandoahGCMode=generational -XX:+UseCompactObjectHeaders -XX:+AlwaysPreTouch -XX:+DisableExplicitGC
