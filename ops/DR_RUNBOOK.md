# Suit Production Operations & Disaster Recovery (DR) Runbook (`M5-1`, `AUD-02`, `AUD-03`, `AUD-38`)

> 대상: Minecraft `26.3` Fabric (15개 독립 JAR, `SUIT_ENV=prod`) + PostgreSQL 16 (`WAL/PITR` 활성)

## 1. 초기 기동

```bash
./gradlew assembleModules verifyModuleJars --no-daemon
# 15개 독립 Suit JAR(build/distributions/modules/)는 COPY_MODS_SRC=/suit-modules로 자동 복사되며,
# 런타임 선행 모드(fabric-api, fabric-language-kotlin)는 MODRINTH_PROJECTS 환경변수로 자동 설치된다 (AUD-02).
export SUIT_DB_PASSWORD="<strong-password>"
export RCON_PASSWORD="<strong-rcon-password>"
docker compose -f ops/docker-compose.prod.yml up -d
```

- `SUIT_ENV=prod`에서는 DB 연결·15개 모듈별 Flyway 마이그레이션(44+44 SQL)·상시 fail-closed 모듈 7종(`:suit-core`, `:suit-social`, `:suit-zone`, `:suit-combat`, `:suit-research`, `:suit-ops`, `:suit-guild-ships`) 및 조건부 1종(`:suit-planets`: `planets.orbital_security_enabled=true`일 때만 fail-closed) 프리로드가 `SERVER_STARTING` 단계에서 완료되기 전까지 플레이어 접속이 차단된다 (`INV-MOD-003`).
- `ONLINE_MODE=TRUE`를 반드시 유지한다 (`INV-IDN-001`).
- `postgres` 컨테이너는 `postgres:16-alpine`(UID/GID `70:70`)으로 실행되며, 기동 entrypoint가 `pg_wal_archive` 볼륨 소유권을 `70:70`(`0700`)으로 정렬한 뒤 `docker-entrypoint.sh`를 실행한다. `archive_command`는 `test ! -f` 없이 원자적 `.tmp` + `mv -f`를 사용하여 크래시 후 재시도 시에도 WAL 아카이빙이 영구 정지되지 않는다.
- cron 또는 새 SSH 세션에서 `backup-dual-store.sh`·`docker compose`를 실행할 경우 `ops/.env`(`chmod 600`)에 `SUIT_DB_PASSWORD`, `RCON_PASSWORD`를 보관하거나 셸에 export해야 한다.

## 2. 이중 저장소(Dual-Store) 시점 동기화 백업 (`AUD-03`, `BK-140`)

월드 파일(인벤토리·청크)과 PostgreSQL(잔고·바자·에스크로·슈트·Cargo·퀘스트) 간 시점 역전을 막기 위해 **반드시 `T0` 시작 WAL을 기록하고 `pg_basebackup`을 먼저 실행한 뒤**, RCON `save-off` → `save-all flush` 응답(`Saved`) 확인 + 컨테이너 `sync`(필요 시 `SAVE_FLUSH_SETTLE_SEC`, 기본 `0`)로 월드를 결정론적으로 동결(`T1 ≥ T0`)하고 즉시 `pg_create_restore_point('suit_sync_<STAMP>')`를 기록한 다음 원자적으로 `world.tar.gz`를 묶고 `pg_switch_wal()` 후 `pg_stat_archiver`에서 복구 지점 WAL 아카이빙 완료를 확인한다. 마지막으로 `T0..T1` 구간의 WAL 세그먼트(및 `*.history`)를 `${TARGET_DIR}/wal/`에 번들링하고 `manifest.txt`를 원자 기록한 뒤 `pg_archivecleanup`으로 `base_start_wal` 이전의 오래된 WAL을 정리한다.

```bash
chmod +x ops/scripts/backup-dual-store.sh
bash ops/scripts/backup-dual-store.sh
# 사용자 지정 경로 예시 (어느 작업 디렉토리에서나 실행 가능, basebackup 스트리밍으로 경로 불일치 없음):
# BACKUP_ROOT=/mnt/dr-backups bash ops/scripts/backup-dual-store.sh
# 기존 로컬 WAL 보존이 필요하면 PRUNE_OLD_WAL=0 지정 (기본값 1: T0 이전 WAL 자동 정리)
```

- 권장 주기: 일 1회 전체 스냅샷 + PostgreSQL `archive_timeout=60` 연속 WAL 아카이빙.
- 생성 산출물 (오프호스트 DR 자급자족 번들): `pg_base/base.tar.gz`, `wal/<T0..T1 WAL 세그먼트>`, `world.tar.gz`, `manifest.txt` (`base_start_wal=...`, `restore_point=suit_sync_<STAMP>`, `restore_point_lsn=...`, `restore_point_wal=...`, `bundled_wals=...`).

## 3. PostgreSQL PITR (특정 시점 복구) 절차

1. **양쪽 컨테이너 중지** (이중 쓰기 방지):
   ```bash
   docker compose -f ops/docker-compose.prod.yml stop minecraft postgres
   ```
2. **가장 가까운 직전 `pg_base` 및 `wal/` 번들 복원**:
   - `pg_data` 볼륨 초기화 후 `pg_base/base.tar.gz` 해제 (`chown -R 70:70` · `chmod 0700` 필수).
   - 오프호스트/클린 볼륨 복구 시 `${TARGET_DIR}/wal/*` 파일들을 `pg_wal_archive` 볼륨(`/var/lib/postgresql/wal_archive/`)에 복사하고 `chown -R 70:70` · `chmod 0700`으로 권한을 정렬한다.
   - `PGDATA/postgresql.auto.conf`에 `manifest.txt`의 `restore_point` 지정:
   ```conf
   restore_command = 'cp /var/lib/postgresql/wal_archive/%f %p'
   recovery_target_name = 'suit_sync_<STAMP>'
   recovery_target_inclusive = true
   recovery_target_action = 'promote'
   ```
   `PGDATA` 루트에 빈 `recovery.signal` 파일을 생성하고 소유권을 `70:70`, 디렉토리 권한을 `0700`으로 확인한다.
3. **동일 시점의 `world.tar.gz` 복원** (`mc_data` 볼륨의 `/data/world` 초기화 후 해제 및 `chown -R 1000:1000 /data/world`).
4. **PostgreSQL 먼저 기동 → PITR 승격 확인 → Minecraft 기동**:
   ```bash
   docker compose -f ops/docker-compose.prod.yml up -d postgres
   docker compose -f ops/docker-compose.prod.yml logs -f postgres   # "database system is ready to accept connections" 확인
   docker compose -f ops/docker-compose.prod.yml up -d minecraft
   ```

## 4. 복구 직후 필수 정합성 점검 (`INV-CNC-005`)

- 크래시/복구 경계에서 `DELIVERING` 상태로 남은 행(`bazaar_settlements`, `suits`, `armory_deliveries`, `storage_deliveries`, `auction_deliveries`, `mothership_starter_deliveries`, `quest_delivery_refunds`)은 **절대 자동 재지급하지 않는다**.
- 기동 후 관리자가 `/ops stale` (`list` / `resolve`, 7개 `StaleDeliveryAuditor` 도메인 통합 — 구 `/bazaar admin stale`·`/suit admin stale`은 PR #30에서 통합 제거) 및 `StaleDeliveryMonitor` 로그/외부 웹훅(`StaleDeliveryAlertSink`)을 확인하여 플레이어 실제 인벤토리 보유 여부를 대조한 뒤 수동 확정(`DELIVERED`) 또는 복구(`AVAILABLE`) 처리한다.
- 마이그레이션 롤백이 필요한 경우 반드시 해당 모듈의 `src/main/resources/db/rollback/<domain>/V*__rollback*.sql` 계획을 먼저 검토하고 역순 실행한다 (`INV-MOD-002`).
