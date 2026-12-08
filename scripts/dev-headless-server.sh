#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
TEST_ENV_FILE="$HOME/.config/suit/test-db.env"

if [ -f "$TEST_ENV_FILE" ]; then
  # shellcheck disable=SC1090
  source "$TEST_ENV_FILE"
fi

cmd="${1:-help}"
cd "$REPO_ROOT"

case "$cmd" in
  status)
    echo "=== Suit Headless Environment Status ==="
    echo "Repo: $REPO_ROOT"
    if command -v java >/dev/null 2>&1; then
      echo "Java: $(java -version 2>&1 | head -n 1)"
    else
      echo "Java: NOT FOUND"
    fi
    if command -v pg_isready >/dev/null 2>&1 && pg_isready -h 127.0.0.1 -p 5432 >/dev/null 2>&1; then
      echo "PostgreSQL: UP (127.0.0.1:5432)"
    else
      echo "PostgreSQL: DOWN"
    fi
    if [ -n "${SUIT_TEST_DB_URL:-}" ]; then
      echo "SUIT_TEST_DB_URL: $SUIT_TEST_DB_URL"
    else
      echo "SUIT_TEST_DB_URL: NOT SET (run scripts/setup-cloud-env.sh)"
    fi
    PNG_COUNT="$(find "$REPO_ROOT/resourcepack" -type f -name '*.png' 2>/dev/null | wc -l)"
    echo "Resourcepack PNGs: $PNG_COUNT"
    ;;
  gametest)
    echo ">>> Running Headless Minecraft 26.3 Server GameTest (:suit-integration-tests:runGameTest)..."
    exec ./gradlew :suit-integration-tests:runGameTest --no-daemon --warning-mode=summary
    ;;
  verify)
    echo ">>> Running full build, tests, module JAR verification, and GameTest..."
    exec ./gradlew test build assembleModules verifyModuleJars --no-daemon --warning-mode=summary
    ;;
  server)
    echo ">>> Preparing Headless Fabric Server (all 14 Suit modules, local VM only)..."
    RUN_DIR="$REPO_ROOT/suit-integration-tests/run"
    mkdir -p "$RUN_DIR"
    printf "eula=true\n" > "$RUN_DIR/eula.txt"
    if [ ! -f "$RUN_DIR/server.properties" ]; then
      printf "server-ip=127.0.0.1\nonline-mode=false\nlevel-name=world\nmotd=Suit Headless Dev Server\n" > "$RUN_DIR/server.properties"
    fi
    if [ -z "${SUIT_DB_PASSWORD:-}" ] && [ -n "${SUIT_TEST_DB_PASSWORD:-}" ]; then
      export SUIT_DB_URL="${SUIT_TEST_DB_URL:-}"
      export SUIT_DB_USER="${SUIT_TEST_DB_USER:-}"
      export SUIT_DB_PASSWORD="${SUIT_TEST_DB_PASSWORD:-}"
    fi
    exec ./gradlew :suit-integration-tests:runServer --no-daemon --console=plain
    ;;
  help|*)
    cat <<'EOF'
Usage: scripts/dev-headless-server.sh <command>

Commands:
  status    Check Java, PostgreSQL, SUIT_TEST_DB_URL, and resourcepack assets
  gametest  Run Headless Minecraft 26.3 Server GameTest (:suit-integration-tests:runGameTest)
  verify    Run full Gradle test, build, assembleModules, and verifyModuleJars
  server    Start headless Fabric server inside the VM (:suit-integration-tests:runServer)
EOF
    ;;
esac
