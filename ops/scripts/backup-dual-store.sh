#!/usr/bin/env bash
set -euo pipefail

# Coordinated Dual-Store (PostgreSQL 16 Basebackup + T0..T1 WAL Bundle + PITR Restore Point + Minecraft World) snapshot script (M5-1, AUD-03, Audit 2026-12-06 #1).
# Ordering guarantees T0 (pg_basebackup start/end LSN) <= T1 (world save-all flush + pg_create_restore_point),
# streams basebackup directly to host TARGET_DIR (eliminating BACKUP_ROOT bind-mount split-brain),
# waits for restore-point WAL archival and bundles T0..T1 WALs into ${TARGET_DIR}/wal/ for self-contained off-host DR,
# and prunes archived WAL segments strictly older than T0 via pg_archivecleanup.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OPS_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
COMPOSE_FILE="${COMPOSE_FILE:-${OPS_DIR}/docker-compose.prod.yml}"
BACKUP_ROOT="${BACKUP_ROOT:-${OPS_DIR}/backups}"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
TARGET_DIR="${BACKUP_ROOT}/${STAMP}"
DB_USER="${SUIT_DB_USER:-suit}"
DB_NAME="${SUIT_DB_NAME:-suit_prod}"
RESTORE_POINT="suit_sync_${STAMP}"
WAL_ARCHIVE_DIR="/var/lib/postgresql/wal_archive"
WAL_ARCHIVE_TIMEOUT_SEC="${WAL_ARCHIVE_TIMEOUT_SEC:-60}"
PRUNE_OLD_WAL="${PRUNE_OLD_WAL:-1}"
SAVE_FLUSH_SETTLE_SEC="${SAVE_FLUSH_SETTLE_SEC:-0}"
ALLOW_TAR_FILE_CHANGED="${ALLOW_TAR_FILE_CHANGED:-1}"

# NOTE (`ADR-029`, `D-1`):
# Zero-drift dual-store snapshots (MC world + PostgreSQL) require running during a maintenance window
# (0 online players) or after tripping `BAZAAR_TRADING` and `STORAGE_WITHDRAW` circuit breakers from
# the dedicated server console or an admin player (`RconConsoleSource` intentionally cannot invoke
# SuitCommandAuthz-protected `/ops circuit trip`). Also note MC 26.3 `save-off` does NOT stop
# `PlayerList.remove()` (`playerdata/*.dat`) or `ChunkMap.scheduleUnload` (`.mca`) writes during `tar`.

mkdir -p "${TARGET_DIR}/pg_base" "${TARGET_DIR}/wal"

SAVE_DISABLED=0
restore_world_saving() {
  if [ "${SAVE_DISABLED}" -eq 1 ]; then
    docker compose -f "${COMPOSE_FILE}" exec -T minecraft rcon-cli save-on || true
  fi
}
cleanup_on_exit() {
  restore_world_saving
  rm -f "${TARGET_DIR}/pg_base/base.tar.gz.tmp" "${TARGET_DIR}/world.tar.gz.tmp" "${TARGET_DIR}/manifest.txt.tmp"
  rm -rf "${TARGET_DIR}/wal.tmp"
}
trap cleanup_on_exit EXIT

ONLINE_INFO="$(docker compose -f "${COMPOSE_FILE}" exec -T minecraft rcon-cli list || true)"
if printf '%s' "${ONLINE_INFO}" | grep -Eq 'There are [1-9][0-9]* of a max'; then
  echo "WARNING: Players are online during dual-store backup (${ONLINE_INFO}). For zero-drift INV-CONS-001 guarantees, run inside a maintenance window or trip BAZAAR_TRADING/STORAGE_WITHDRAW breakers from server console first." >&2
fi

echo "[1/6] Recording T0 WAL boundary & streaming PostgreSQL 16 physical basebackup (T0 <= T1 for forward PITR)..."
T0_META="$(docker compose -f "${COMPOSE_FILE}" exec -T postgres \
  psql -U "${DB_USER}" -d "${DB_NAME}" -v ON_ERROR_STOP=1 -t -A -F '|' -c \
  "SELECT pg_current_wal_lsn(), pg_walfile_name(pg_current_wal_lsn());")"
BASE_START_LSN="$(printf '%s' "${T0_META}" | cut -d'|' -f1)"
BASE_START_WAL="$(printf '%s' "${T0_META}" | cut -d'|' -f2)"

docker compose -f "${COMPOSE_FILE}" exec -T postgres \
  pg_basebackup -U "${DB_USER}" -D - -Ft -X fetch --checkpoint=fast \
  | gzip > "${TARGET_DIR}/pg_base/base.tar.gz.tmp"
mv "${TARGET_DIR}/pg_base/base.tar.gz.tmp" "${TARGET_DIR}/pg_base/base.tar.gz"

echo "[2/6] Freezing Minecraft world writes and flushing chunks (T1)..."
SAVE_DISABLED=1
docker compose -f "${COMPOSE_FILE}" exec -T minecraft rcon-cli save-off
SAVE_OUT="$(docker compose -f "${COMPOSE_FILE}" exec -T minecraft rcon-cli "save-all flush")"
printf '%s\n' "${SAVE_OUT}"
if ! printf '%s' "${SAVE_OUT}" | grep -qi "saved"; then
  echo "ERROR: Expected 'save-all flush' confirmation ('Saved'), got: ${SAVE_OUT}" >&2
  exit 1
fi
docker compose -f "${COMPOSE_FILE}" exec -T minecraft sync
if [ "${SAVE_FLUSH_SETTLE_SEC}" -gt 0 ] 2>/dev/null; then
  sleep "${SAVE_FLUSH_SETTLE_SEC}"
fi

echo "[3/6] Recording synchronized PostgreSQL PITR restore point (${RESTORE_POINT})..."
PITR_META="$(docker compose -f "${COMPOSE_FILE}" exec -T postgres \
  psql -U "${DB_USER}" -d "${DB_NAME}" -v ON_ERROR_STOP=1 -t -A -F '|' -c \
  "SELECT r.lsn, pg_walfile_name(r.lsn), pg_current_wal_lsn(), NOW() FROM (SELECT pg_create_restore_point('${RESTORE_POINT}') AS lsn) AS r;")"
RESTORE_LSN="$(printf '%s' "${PITR_META}" | cut -d'|' -f1)"
RESTORE_WAL="$(printf '%s' "${PITR_META}" | cut -d'|' -f2)"
CURRENT_WAL_LSN="$(printf '%s' "${PITR_META}" | cut -d'|' -f3)"
DB_NOW_UTC="$(printf '%s' "${PITR_META}" | cut -d'|' -f4)"

echo "[4/6] Archiving Minecraft world snapshot atomically..."
TAR_RC=0
docker compose -f "${COMPOSE_FILE}" exec -T minecraft \
  tar --warning=no-file-changed -czf - -C /data world > "${TARGET_DIR}/world.tar.gz.tmp" || TAR_RC=$?
if [ "${TAR_RC}" -eq 1 ] && [ "${ALLOW_TAR_FILE_CHANGED}" = "1" ]; then
  if [ -s "${TARGET_DIR}/world.tar.gz.tmp" ] \
    && gzip -t "${TARGET_DIR}/world.tar.gz.tmp" \
    && tar -tzf "${TARGET_DIR}/world.tar.gz.tmp" world/level.dat >/dev/null 2>&1; then
    echo "WARNING: tar exited 1 (files changed during live read — e.g. MC 26.3 chunk unload or player disconnect), archive integrity check passed (gzip + world/level.dat). Continuing so WAL archival/cleanup proceeds; prefer maintenance window or filesystem snapshot for clean cold restore." >&2
  else
    echo "ERROR: tar exited 1 and archive integrity check failed (empty, corrupt gzip, or missing world/level.dat). Aborting before WAL pruning." >&2
    exit 1
  fi
elif [ "${TAR_RC}" -ne 0 ]; then
  echo "ERROR: World archive tar failed with exit code ${TAR_RC}." >&2
  exit "${TAR_RC}"
fi
mv "${TARGET_DIR}/world.tar.gz.tmp" "${TARGET_DIR}/world.tar.gz"

restore_world_saving
SAVE_DISABLED=0

echo "[5/6] Switching WAL segment & polling pg_stat_archiver until '${RESTORE_WAL}' is archived (timeout=${WAL_ARCHIVE_TIMEOUT_SEC}s)..."
docker compose -f "${COMPOSE_FILE}" exec -T postgres \
  psql -U "${DB_USER}" -d "${DB_NAME}" -v ON_ERROR_STOP=1 -t -A -c "SELECT pg_switch_wal();" >/dev/null

ARCHIVED_OK=0
DEADLINE=$((SECONDS + WAL_ARCHIVE_TIMEOUT_SEC))
LAST_ARCHIVED_WAL=""
while [ "${SECONDS}" -le "${DEADLINE}" ]; do
  LAST_ARCHIVED_WAL="$(docker compose -f "${COMPOSE_FILE}" exec -T postgres \
    psql -U "${DB_USER}" -d "${DB_NAME}" -v ON_ERROR_STOP=1 -t -A -c \
    "SELECT COALESCE(last_archived_wal, '') FROM pg_stat_archiver;")"
  if [ -n "${LAST_ARCHIVED_WAL}" ] && ! LC_ALL=C awk -v a="${LAST_ARCHIVED_WAL}" -v b="${RESTORE_WAL}" 'BEGIN { exit !(a < b) }'; then
    if docker compose -f "${COMPOSE_FILE}" exec -T postgres test -f "${WAL_ARCHIVE_DIR}/${RESTORE_WAL}"; then
      ARCHIVED_OK=1
      break
    fi
  fi
  sleep 1
done

if [ "${ARCHIVED_OK}" -ne 1 ]; then
  echo "ERROR: Timed out after ${WAL_ARCHIVE_TIMEOUT_SEC}s waiting for WAL '${RESTORE_WAL}' to archive (last_archived_wal='${LAST_ARCHIVED_WAL}')." >&2
  exit 1
fi

echo "[6/6] Bundling T0..T1 WAL segments (${BASE_START_WAL}..${RESTORE_WAL}), writing manifest, and pruning superseded WALs..."
WAL_LIST="$(docker compose -f "${COMPOSE_FILE}" exec -T postgres sh -eu -c '
  wal_dir="$1"; start_wal="$2"; end_wal="$3"
  cd "$wal_dir"
  for f in *; do
    [ -f "$f" ] || continue
    printf "%s\n" "$f"
  done | LC_ALL=C awk -v s="$start_wal" -v e="$end_wal" '\''
    /^[0-9A-Fa-f]+\.history$/ { print; next }
    length($0) == 24 && /^[0-9A-Fa-f]+$/ && $0 >= s && $0 <= e { print }
  '\'' | LC_ALL=C sort
' _ "${WAL_ARCHIVE_DIR}" "${BASE_START_WAL}" "${RESTORE_WAL}")"

if [ -z "${WAL_LIST}" ] || ! printf '%s\n' "${WAL_LIST}" | grep -qxF "${RESTORE_WAL}"; then
  echo "ERROR: Expected restore point WAL '${RESTORE_WAL}' missing from archived WAL bundle (${BASE_START_WAL}..${RESTORE_WAL})." >&2
  exit 1
fi

WAL_FILES=()
while IFS= read -r wf; do
  [ -n "${wf}" ] && WAL_FILES+=("${wf}")
done <<< "${WAL_LIST}"

WAL_TMP_DIR="${TARGET_DIR}/wal.tmp"
rm -rf "${WAL_TMP_DIR}"
mkdir -p "${WAL_TMP_DIR}"
docker compose -f "${COMPOSE_FILE}" exec -T postgres \
  tar -cf - -C "${WAL_ARCHIVE_DIR}" "${WAL_FILES[@]}" \
  | tar -xf - -C "${WAL_TMP_DIR}"
rm -rf "${TARGET_DIR}/wal"
mv "${WAL_TMP_DIR}" "${TARGET_DIR}/wal"

WAL_FILES_CSV="$(IFS=,; printf '%s' "${WAL_FILES[*]}")"
printf 'timestamp_utc=%s\npg_base=%s/pg_base/base.tar.gz\nwal_dir=%s/wal\nworld_archive=%s/world.tar.gz\nbase_start_lsn=%s\nbase_start_wal=%s\nrestore_point=%s\nrestore_point_lsn=%s\nrestore_point_wal=%s\ncurrent_wal_lsn=%s\ndb_now=%s\nbundled_wals=%s\n' \
  "${STAMP}" "${TARGET_DIR}" "${TARGET_DIR}" "${TARGET_DIR}" "${BASE_START_LSN}" "${BASE_START_WAL}" \
  "${RESTORE_POINT}" "${RESTORE_LSN}" "${RESTORE_WAL}" "${CURRENT_WAL_LSN}" "${DB_NOW_UTC}" "${WAL_FILES_CSV}" \
  > "${TARGET_DIR}/manifest.txt.tmp"
mv "${TARGET_DIR}/manifest.txt.tmp" "${TARGET_DIR}/manifest.txt"

if [ "${PRUNE_OLD_WAL}" = "1" ]; then
  docker compose -f "${COMPOSE_FILE}" exec -T postgres \
    pg_archivecleanup "${WAL_ARCHIVE_DIR}" "${BASE_START_WAL}"
fi

echo "Dual-store snapshot complete: ${TARGET_DIR} (restore_point=${RESTORE_POINT}, lsn=${RESTORE_LSN}, wals=${#WAL_FILES[@]})"
