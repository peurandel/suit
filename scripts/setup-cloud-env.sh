#!/usr/bin/env bash
set -euo pipefail

# Idempotent, non-interactive cloud development environment setup for Suit
# (Minecraft 26.3 / Java 25 / Kotlin 2.4.21 / Isolated PostgreSQL 16 test DB)

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

if [ "$(id -u)" -eq 0 ]; then
  SUDO=""
else
  SUDO="sudo"
fi

ARCH="$(dpkg --print-architecture 2>/dev/null || uname -m)"
case "$ARCH" in
  x86_64) ARCH="amd64" ;;
  aarch64) ARCH="arm64" ;;
esac
JAVA25_HOME="/usr/lib/jvm/java-25-openjdk-${ARCH}"
PG_BIN="/usr/lib/postgresql/16/bin"

# 1. Install OpenJDK 25 and PostgreSQL 16 if missing
if [ ! -x "$JAVA25_HOME/bin/java" ] || [ ! -x "$PG_BIN/initdb" ] || ! command -v psql >/dev/null 2>&1; then
  $SUDO apt-get update -qq
  DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y --no-install-recommends \
    openjdk-25-jdk \
    postgresql-16 \
    postgresql-client-16
fi

if [ ! -x "$JAVA25_HOME/bin/java" ]; then
  JAVA25_HOME="$(find /usr/lib/jvm -maxdepth 1 -type d -name 'java-25-openjdk*' | head -n 1)"
fi
if [ -z "$JAVA25_HOME" ] || [ ! -x "$JAVA25_HOME/bin/java" ]; then
  echo "Error: OpenJDK 25 installation not found under /usr/lib/jvm" >&2
  exit 1
fi

# 2. Persist Java 25 and PostgreSQL CLI on PATH for interactive and non-interactive bash shells
touch "$HOME/.bashrc"
sed -i '/case \$- in/,/esac/d' "$HOME/.bashrc" 2>/dev/null || true

JAVA_EXPORT="export JAVA_HOME=\"$JAVA25_HOME\""
PATH_EXPORT='export PATH="$JAVA_HOME/bin:/usr/lib/postgresql/16/bin:$PATH"'
TEST_ENV_SOURCE='[ -f "$HOME/.config/suit/test-db.env" ] && source "$HOME/.config/suit/test-db.env"'

grep -qxF "$JAVA_EXPORT" "$HOME/.bashrc" || echo "$JAVA_EXPORT" >> "$HOME/.bashrc"
grep -qxF "$PATH_EXPORT" "$HOME/.bashrc" || echo "$PATH_EXPORT" >> "$HOME/.bashrc"
grep -qxF "$TEST_ENV_SOURCE" "$HOME/.bashrc" || echo "$TEST_ENV_SOURCE" >> "$HOME/.bashrc"

export JAVA_HOME="$JAVA25_HOME"
export PATH="$JAVA_HOME/bin:$PG_BIN:$PATH"

# 3. Configure Gradle JDK 25 and Google Maven Central mirror (avoids HTTP 429 on shared cloud IPs)
mkdir -p "$HOME/.gradle/init.d"
if [ -f "$HOME/.gradle/gradle.properties" ]; then
  if grep -q '^org\.gradle\.java\.home=' "$HOME/.gradle/gradle.properties"; then
    sed -i "s|^org\.gradle\.java\.home=.*|org.gradle.java.home=$JAVA25_HOME|" "$HOME/.gradle/gradle.properties"
  else
    echo "org.gradle.java.home=$JAVA25_HOME" >> "$HOME/.gradle/gradle.properties"
  fi
else
  echo "org.gradle.java.home=$JAVA25_HOME" > "$HOME/.gradle/gradle.properties"
fi

cat > "$HOME/.gradle/init.d/maven-central-mirror.gradle" <<'EOF'
def mirrorUrl = "https://maven-central.storage-download.googleapis.com/maven2/"

def rewriteRepos = { repos ->
    repos.all { repo ->
        if (repo instanceof MavenArtifactRepository && repo.url != null) {
            def url = repo.url.toString()
            if (url.startsWith("https://repo.maven.apache.org/maven2") ||
                url.startsWith("https://repo1.maven.org/maven2") ||
                url.startsWith("http://repo.maven.apache.org/maven2") ||
                url.startsWith("http://repo1.maven.org/maven2")) {
                repo.setUrl(mirrorUrl)
            }
        }
    }
}

beforeSettings { settings ->
    rewriteRepos(settings.pluginManagement.repositories)
    rewriteRepos(settings.dependencyResolutionManagement.repositories)
}

allprojects {
    rewriteRepos(buildscript.repositories)
    rewriteRepos(repositories)
}
EOF

# 4. Generate ephemeral local test DB credentials (SUIT_TEST_DB_* only; never touches SUIT_DB_*)
mkdir -p "$HOME/.config/suit"
TEST_ENV_FILE="$HOME/.config/suit/test-db.env"
if [ ! -f "$TEST_ENV_FILE" ]; then
  TEST_PASS="$(python3 -c 'import secrets; print(secrets.token_urlsafe(24))')"
  (
    umask 077
    cat > "$TEST_ENV_FILE" <<EOF
export SUIT_TEST_DB_URL="jdbc:postgresql://127.0.0.1:5432/suit_test"
export SUIT_TEST_DB_USER="suit_test"
export SUIT_TEST_DB_PASSWORD="$TEST_PASS"
EOF
  )
fi
# shellcheck source=/dev/null
source "$TEST_ENV_FILE"

# 5. Initialize and start isolated user-space PostgreSQL 16 test instance on 127.0.0.1:5432
PROVISION_TEST_DB_SQL=$(cat <<'SQL'
SELECT format('CREATE ROLE suit_test LOGIN PASSWORD %L', :'test_pass')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'suit_test')\gexec
SELECT format('ALTER ROLE suit_test WITH LOGIN PASSWORD %L', :'test_pass')\gexec
SELECT 'CREATE DATABASE suit_test OWNER suit_test'
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'suit_test')\gexec
SQL
)

if [ "$(id -u)" -ne 0 ]; then
  PG_DATA="$HOME/.local/share/suit-pg16"
  PG_RUN="$HOME/.local/state/suit-pg16"
  mkdir -p "$PG_RUN"

  if [ ! -s "$PG_DATA/PG_VERSION" ]; then
    mkdir -p "$PG_DATA"
    "$PG_BIN/initdb" -D "$PG_DATA" \
      --username=postgres \
      --auth-local=trust \
      --auth-host=scram-sha-256 \
      --encoding=UTF8 \
      --locale=C.UTF-8 >/dev/null
    cat >> "$PG_DATA/postgresql.conf" <<EOF
listen_addresses = '127.0.0.1'
port = 5432
unix_socket_directories = '$PG_RUN'
max_connections = 100
fsync = off
synchronous_commit = off
full_page_writes = off
EOF
  fi

  if ! "$PG_BIN/pg_ctl" -D "$PG_DATA" status >/dev/null 2>&1; then
    "$PG_BIN/pg_ctl" -D "$PG_DATA" -l "$PG_RUN/postgres.log" -o "-k $PG_RUN" start >/dev/null
  fi

  for _ in $(seq 1 30); do
    if "$PG_BIN/pg_isready" -h 127.0.0.1 -p 5432 -q; then
      break
    fi
    sleep 0.5
  done

  if ! "$PG_BIN/pg_isready" -h 127.0.0.1 -p 5432 -q; then
    echo "Error: PostgreSQL 16 failed to start on 127.0.0.1:5432." >&2
    exit 1
  fi

  "$PG_BIN/psql" -h "$PG_RUN" -p 5432 -U postgres -v ON_ERROR_STOP=1 --set=test_pass="$SUIT_TEST_DB_PASSWORD" >/dev/null <<<"$PROVISION_TEST_DB_SQL"
else
  if ! "$PG_BIN/pg_isready" -h 127.0.0.1 -p 5432 -q; then
    if command -v pg_ctlcluster >/dev/null 2>&1; then
      pg_ctlcluster 16 main start || true
    elif command -v service >/dev/null 2>&1; then
      service postgresql start || true
    fi
    for _ in $(seq 1 30); do
      if "$PG_BIN/pg_isready" -h 127.0.0.1 -p 5432 -q; then
        break
      fi
      sleep 0.5
    done
  fi

  if ! "$PG_BIN/pg_isready" -h 127.0.0.1 -p 5432 -q; then
    echo "Error: PostgreSQL 16 failed to start on 127.0.0.1:5432 under UID 0 (root)." >&2
    exit 1
  fi

  if command -v runuser >/dev/null 2>&1; then
    runuser -u postgres -- "$PG_BIN/psql" -p 5432 -v ON_ERROR_STOP=1 --set=test_pass="$SUIT_TEST_DB_PASSWORD" >/dev/null <<<"$PROVISION_TEST_DB_SQL"
  else
    su -s /bin/bash postgres -c 'exec "$1" -p 5432 -v ON_ERROR_STOP=1 --set=test_pass="$2" >/dev/null' _ "$PG_BIN/psql" "$SUIT_TEST_DB_PASSWORD" <<<"$PROVISION_TEST_DB_SQL"
  fi
fi

# 6. Warm Gradle wrapper, Fabric Loom, and project compile dependencies
(
  cd "$REPO_ROOT"
  ./gradlew testClasses --no-daemon
)

# 7. Start Suit Studio daemon idempotently on 127.0.0.1:4173 (GUI Previewer + Resourcepack Editor + Headless Runner)
if [ -f "$REPO_ROOT/tools/suit-studio/server.py" ]; then
  STUDIO_PORT="${SUIT_STUDIO_PORT:-4173}"
  if ! python3 -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:${STUDIO_PORT}/api/status', timeout=1)" >/dev/null 2>&1; then
    mkdir -p "$HOME/.local/state"
    # Set SUIT_STUDIO_ALLOWED_HOSTS (e.g. ".cloudworkstations.dev") when accessing Suit Studio through a cloud preview proxy.
    SUIT_STUDIO_PORT="$STUDIO_PORT" SUIT_STUDIO_ALLOWED_HOSTS="${SUIT_STUDIO_ALLOWED_HOSTS:-}" \
      nohup python3 "$REPO_ROOT/tools/suit-studio/server.py" > "$HOME/.local/state/suit-studio.log" 2>&1 < /dev/null &
  fi
fi
