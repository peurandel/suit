#!/usr/bin/env bash
set -euo pipefail

# Coordinated Dual-Store (Minecraft World + PostgreSQL 16 Basebackup) snapshot script (M5-1).
# Guarantees world save-on is always restored on exit, even if any step fails.

COMPOSE_FILE="${COMPOSE_FILE:-ops/docker-compose.prod.yml}"
BACKUP_ROOT="${BACKUP_ROOT:-ops/backups}"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
TARGET_DIR="${BACKUP_ROOT}/${STAMP}"
DB_USER="${SUIT_DB_USER:-suit}"

mkdir -p "${TARGET_DIR}"

SAVE_DISABLED=0
restore_world_saving() {
  if [ "${SAVE_DISABLED}" -eq 1 ]; then
    docker compose -f "${COMPOSE_FILE}" exec -T minecraft rcon-cli save-on || true
  fi
}
trap restore_world_saving EXIT

echo "[1/4] Freezing Minecraft world writes and flushing chunks..."
docker compose -f "${COMPOSE_FILE}" exec -T minecraft rcon-cli save-off
SAVE_DISABLED=1
docker compose -f "${COMPOSE_FILE}" exec -T minecraft rcon-cli "save-all flush"
sleep 2

echo "[2/4] Capturing PostgreSQL 16 physical basebackup + WAL marker..."
docker compose -f "${COMPOSE_FILE}" exec -T postgres \
  pg_basebackup -U "${DB_USER}" -D "/backups/${STAMP}/pg_base" -Ft -z -X fetch --checkpoint=fast

echo "[3/4] Archiving Minecraft world snapshot..."
docker compose -f "${COMPOSE_FILE}" exec -T minecraft \
  tar -czf - -C /data world > "${TARGET_DIR}/world.tar.gz"

echo "[4/4] Writing manifest and re-enabling world writes..."
printf 'timestamp_utc=%s\npg_base=%s/pg_base\nworld_archive=%s/world.tar.gz\n' \
  "${STAMP}" "${TARGET_DIR}" "${TARGET_DIR}" > "${TARGET_DIR}/manifest.txt"

restore_world_saving
SAVE_DISABLED=0
echo "Dual-store snapshot complete: ${TARGET_DIR}"
