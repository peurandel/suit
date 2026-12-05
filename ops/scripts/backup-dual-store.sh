#!/usr/bin/env bash
set -euo pipefail

# Coordinated Dual-Store (PostgreSQL 16 Basebackup + PITR Restore Point + Minecraft World) snapshot script (M5-1, AUD-03).
# Ordering guarantees T0 (pg_basebackup end LSN) <= T1 (world save-all flush + pg_create_restore_point),
# so PostgreSQL PITR can always roll forward from T0 to exact world snapshot time T1 without asset loss or duplication.

COMPOSE_FILE="${COMPOSE_FILE:-ops/docker-compose.prod.yml}"
BACKUP_ROOT="${BACKUP_ROOT:-ops/backups}"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
TARGET_DIR="${BACKUP_ROOT}/${STAMP}"
DB_USER="${SUIT_DB_USER:-suit}"
DB_NAME="${SUIT_DB_NAME:-suit_prod}"
RESTORE_POINT="suit_sync_${STAMP}"

mkdir -p "${TARGET_DIR}"

SAVE_DISABLED=0
restore_world_saving() {
  if [ "${SAVE_DISABLED}" -eq 1 ]; then
    docker compose -f "${COMPOSE_FILE}" exec -T minecraft rcon-cli save-on || true
  fi
}
trap restore_world_saving EXIT

echo "[1/5] Capturing PostgreSQL 16 physical basebackup first (T0 <= T1 for forward PITR)..."
BACKUP_ROOT="${BACKUP_ROOT}" docker compose -f "${COMPOSE_FILE}" exec -T postgres \
  pg_basebackup -U "${DB_USER}" -D "/backups/${STAMP}/pg_base" -Ft -z -X fetch --checkpoint=fast

echo "[2/5] Freezing Minecraft world writes and flushing chunks (T1)..."
SAVE_DISABLED=1
docker compose -f "${COMPOSE_FILE}" exec -T minecraft rcon-cli save-off
docker compose -f "${COMPOSE_FILE}" exec -T minecraft rcon-cli "save-all flush"
sleep 2

echo "[3/5] Recording synchronized PostgreSQL PITR restore point (${RESTORE_POINT})..."
PITR_META="$(docker compose -f "${COMPOSE_FILE}" exec -T postgres \
  psql -U "${DB_USER}" -d "${DB_NAME}" -v ON_ERROR_STOP=1 -t -A -F '|' -c \
  "SELECT pg_create_restore_point('${RESTORE_POINT}'), pg_current_wal_lsn(), NOW();")"
RESTORE_LSN="$(printf '%s' "${PITR_META}" | cut -d'|' -f1)"
CURRENT_WAL_LSN="$(printf '%s' "${PITR_META}" | cut -d'|' -f2)"
DB_NOW_UTC="$(printf '%s' "${PITR_META}" | cut -d'|' -f3)"

echo "[4/5] Archiving Minecraft world snapshot atomically..."
docker compose -f "${COMPOSE_FILE}" exec -T minecraft \
  tar -czf - -C /data world > "${TARGET_DIR}/world.tar.gz.tmp"
mv "${TARGET_DIR}/world.tar.gz.tmp" "${TARGET_DIR}/world.tar.gz"

restore_world_saving
SAVE_DISABLED=0

echo "[5/5] Switching WAL segment to flush restore point to archive & writing manifest..."
docker compose -f "${COMPOSE_FILE}" exec -T postgres \
  psql -U "${DB_USER}" -d "${DB_NAME}" -v ON_ERROR_STOP=1 -t -A -c "SELECT pg_switch_wal();" >/dev/null

printf 'timestamp_utc=%s\npg_base=%s/pg_base\nworld_archive=%s/world.tar.gz\nrestore_point=%s\nrestore_point_lsn=%s\ncurrent_wal_lsn=%s\ndb_now=%s\n' \
  "${STAMP}" "${TARGET_DIR}" "${TARGET_DIR}" "${RESTORE_POINT}" "${RESTORE_LSN}" "${CURRENT_WAL_LSN}" "${DB_NOW_UTC}" \
  > "${TARGET_DIR}/manifest.txt.tmp"
mv "${TARGET_DIR}/manifest.txt.tmp" "${TARGET_DIR}/manifest.txt"

echo "Dual-store snapshot complete: ${TARGET_DIR} (restore_point=${RESTORE_POINT}, lsn=${RESTORE_LSN})"
