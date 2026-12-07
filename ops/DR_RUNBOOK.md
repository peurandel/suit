# Suit Production Operations & Disaster Recovery (DR) Runbook (`M5-1`, `AUD-02`, `AUD-03`, `AUD-38`, `ADR-024`)

> 대상: Minecraft `26.3` Fabric (14개 독립 JAR, `SUIT_ENV=prod`) + PostgreSQL 16 (`WAL/PITR` 활성)

## 1. 초기 기동

```bash
./gradlew assembleModules verifyModuleJars --no-daemon
# 14개 독립 Suit JAR(build/distributions/modules/)는 COPY_MODS_SRC=/suit-modules로 자동 복사되며,
# 기본 선행 모드(fabric-api, fabric-language-kotlin) 및 프로파일은 MODRINTH_PROJECTS(SUIT_EXTERNAL_MODRINTH_MODS)로 설치된다 (AUD-02, ADR-024).
export SUIT_DB_PASSWORD="<strong-password>"
export RCON_PASSWORD="<strong-rcon-password>"
# 선택: MC_MEMORY=8G, VOICE_PORT=24454 (Simple Voice Chat 활성화 시에만 docker-compose.prod.yml의 UDP 24454 주석 해제)
docker compose -f ops/docker-compose.prod.yml up -d
```

- `SUIT_ENV=prod`에서는 DB 연결·14개 모듈별 Flyway 마이그레이션·fail-closed 모듈 7종(`:suit-core`, `:suit-social`, `:suit-zone`, `:suit-combat`, `:suit-research`, `:suit-ops`, `:suit-guild-ships`) 프리로드가 `SERVER_STARTING` 단계에서 완료되기 전까지 플레이어 접속이 차단된다 (`INV-MOD-003`).
- `ONLINE_MODE=TRUE`를 반드시 유지한다 (`INV-IDN-001`).
- `minecraft` 서비스 기본 힙은 `MC_MEMORY=8G`, Java 25 `JVM_XX_OPTS=-XX:+UseCompactObjectHeaders`로 설정되어 있으며, 8~12G(G1GC) 및 16G+(Generational ZGC) 프리셋은 [docker-compose.prod.yml](docker-compose.prod.yml) 주석을 따른다.
- `postgres` 컨테이너는 `postgres:16-alpine`(UID/GID `70:70`)으로 실행되며, 기동 entrypoint가 `pg_wal_archive` 볼륨 소유권을 `70:70`(`0700`)으로 정렬한 뒤 `docker-entrypoint.sh`를 실행한다. `archive_command`는 `test ! -f` 없이 원자적 `.tmp` + `mv -f`를 사용하여 크래시 후 재시도 시에도 WAL 아카이빙이 영구 정지되지 않는다.
- cron 또는 새 SSH 세션에서 `backup-dual-store.sh`·`docker compose`를 실행할 경우 `ops/.env`(`chmod 600`)에 `SUIT_DB_PASSWORD`, `RCON_PASSWORD`를 보관하거나 셸에 export해야 한다.

## 2. 이중 저장소(Dual-Store) 시점 동기화 백업 (`AUD-03`)

월드 파일(인벤토리·청크)과 PostgreSQL(잔고·바자·에스크로·슈트·Cargo·퀘스트) 간 시점 역전을 막기 위해 **반드시 `T0` 시작 WAL을 기록하고 `pg_basebackup`을 먼저 실행한 뒤**, RCON `save-off` → `save-all flush`로 월드를 동결(`T1 ≥ T0`)하고 즉시 `pg_create_restore_point('suit_sync_<STAMP>')`를 기록한 다음 원자적으로 `world.tar.gz`를 묶고(`world/ledger.sqlite*` 제외) `pg_switch_wal()` 후 `pg_stat_archiver`에서 복구 지점 WAL 아카이빙 완료를 확인한다. 마지막으로 `T0..T1` 구간의 WAL 세그먼트(및 `*.history`)를 `${TARGET_DIR}/wal/`에 번들링하고 `manifest.txt`를 원자 기록한 뒤 `pg_archivecleanup`으로 `base_start_wal` 이전의 오래된 WAL을 정리한다.

```bash
chmod +x ops/scripts/backup-dual-store.sh
bash ops/scripts/backup-dual-store.sh
# 사용자 지정 경로 예시 (어느 작업 디렉토리에서나 실행 가능, basebackup 스트리밍으로 경로 불일치 없음):
# BACKUP_ROOT=/mnt/dr-backups bash ops/scripts/backup-dual-store.sh
# 기존 로컬 WAL 보존이 필요하면 PRUNE_OLD_WAL=0 지정 (기본값 1: T0 이전 WAL 자동 정리)
```

- 권장 주기: 일 1회 전체 스냅샷 + PostgreSQL `archive_timeout=60` 연속 WAL 아카이빙.
- 생성 산출물 (오프호스트 DR 자급자족 번들): `pg_base/base.tar.gz`, `wal/<T0..T1 WAL 세그먼트>`, `world.tar.gz` (`world/ledger.sqlite*` 제외), `manifest.txt` (`base_start_wal=...`, `restore_point=suit_sync_<STAMP>`, `restore_point_lsn=...`, `restore_point_wal=...`, `bundled_wals=...`).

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
3. **동일 시점의 `world.tar.gz` 복원** (`mc_data` 볼륨의 `/data/world` 초기화 후 해제 및 `chown -R 1000:1000 /data/world`; 별도 백업한 `ledger.sqlite`가 있으면 정지 상태에서 함께 복원).
4. **PostgreSQL 먼저 기동 → PITR 승격 확인 → Minecraft 기동**:
   ```bash
   docker compose -f ops/docker-compose.prod.yml up -d postgres
   docker compose -f ops/docker-compose.prod.yml logs -f postgres   # "database system is ready to accept connections" 확인
   docker compose -f ops/docker-compose.prod.yml up -d minecraft
   ```

## 4. 복구 직후 필수 정합성 점검 (`INV-CNC-005`)

- 크래시/복구 경계에서 `DELIVERING` 상태로 남은 행(`bazaar_settlements`, `suits`, `armory_deliveries`, `storage_deliveries`)은 **절대 자동 재지급하지 않는다**.
- 기동 후 관리자가 `/ops stale` (및 부분 분할 시 `/ops suit stale split`)과 `StaleDeliveryMonitor` 로그/외부 웹훅(`StaleDeliveryAlertSink`)을 확인하여 플레이어 실제 인벤토리 보유 여부를 대조한 뒤 수동 확정(`DELIVERED`) 또는 복구(`AVAILABLE`) 처리한다.
- 마이그레이션 롤백이 필요한 경우 반드시 해당 모듈의 `src/main/resources/db/rollback/<domain>/V*__rollback*.sql` 계획을 먼저 검토하고 역순 실행한다 (`INV-MOD-002`).

## 5. 외부 모드 프로파일 · Ledger 백업/롤백 보안 · 라이브 스냅샷 주의사항 (`ADR-024`)

### 5.1 `Ledger` SQLite 분리 백업 & 반(反)복제 SOP (`P0`)

- **핫카피 분리**: `ops/scripts/backup-dual-store.sh`는 `tar --exclude='world/ledger.sqlite*'`를 적용한다. 라이브 쓰기 도중 `tar`로 SQLite(`ledger.sqlite`, `-wal`, `-shm`)를 묶으면 파일 손상·아카이브 비대화뿐 아니라 GNU `tar` 종료 코드 `1`("file changed as we read it")로 `set -euo pipefail` 하의 전체 백업이 중단된다. `Ledger` 보존이 필요하면 별도 스케줄에서 온라인 백업 API로 분리 백업한다(`ledger-databases` PG 연동 금지 — `suit_prod` WAL 비대화 방지):
  ```bash
  # 컨테이너 내 sqlite3 CLI가 있을 때:
  docker compose -f ops/docker-compose.prod.yml exec -T minecraft \
    sqlite3 /data/world/ledger.sqlite ".backup '/data/ledger_backup_${STAMP}.sqlite'"
  ```
  > **주의 (`sqlite3` CLI 가용성)**: `itzg/minecraft-server:java25` 이미지에 `sqlite3` 바이너리가 포함되지 않은 경우, 마운트된 호스트 볼륨에서 호스트 `sqlite3` CLI를 사용하거나 Python 표준 라이브러리 폴백으로 안전하게 온라인 백업한다:
  > ```bash
  > python3 -c "import sqlite3, sys; s=sqlite3.connect(sys.argv[1]); d=sqlite3.connect(sys.argv[2]); s.backup(d); d.close(); s.close()" \
  >   /path/to/mc_data/world/ledger.sqlite "/path/to/backups/ledger_backup_${STAMP}.sqlite"
  > ```
- **필수 블랙리스트 (`config/ledger.toml`)**: `ArmoryStationBlock`·`NbtStorageBlock`은 파괴 시 이미 실물 부품/밀봉 셜커형 아이템을 드롭하고, `ArmorStand` 도킹은 PostgreSQL `suit_docked_stands`와 연동되므로 Ledger 롤백 시 **100% 아이템/캐리어 복제**가 발생한다. 따라서 `config/ledger.toml`에 **`suit:armory_station`, `suit:nbt_storage`, `minecraft:armor_stand` 제외**를 반드시 등록한다(스테이징에서 실제 `ledger.toml` 블랙리스트 키 검증 필수).
- **롤백 SOP & Zanzibar 권한 정합 (`core V3` + `FabricPermissionsBridge`)**:
  - `core V3` 시드 기준 `staff_moderator`에는 `ledger.commands.inspect`, `ledger.commands.search`, `ledger.commands.preview`, **`ledger.commands.page`**, `grim.alerts`만 부여한다.
  - `ledger.commands.rollback` / `restore` / `purge` 권한은 `staff_admin` (`SYSTEM_ADMIN`, `core V3`: `suit.ops.*`, `spark.*`, `chunky.*`, `servercore.*`, `ledger.commands.*`, `bluemap.*` — `grim.exempt*`/`chunkyborder.bypass*`/`suit.owner` 제외)에게만 부여한다. 운영자는 롤백 실행 전 **반드시 `preview` 선조회** 및 `!object:suit:armory_station !object:suit:nbt_storage !object:minecraft:armor_stand` 필터를 검증한다.
  - `FabricPermissionsBridge.PRIVILEGED_ROOTS` (`suit.ops`, `suit.owner`, `suit.dev`, `spark`, `ledger`, `chunky`, `chunkyborder`, `servercore`, `bluemap`, `grim`, `styledchat`, `styledplayerlist`, `voicechat.admin`)는 미부여(`UNSET`) 시 `TriState.FALSE`를 반환해 바닐라 `ops.json` OP 폴백 우회를 원천 차단한다(`voicechat.speak|listen|groups` 등 일반 플레이어 노드는 기본 허용 유지).

### 5.2 라이브 스냅샷 DR 주의사항 (`SuitArmoryGui` 1-위치 보존 원칙)

- `ArmoryStationBlockEntity.takeWorkspace()`는 미커밋 워크스페이스 아이템을 **"블록 엔티티 또는 단일 편집자의 `ArmoryWorkbenchSession` 중 정확히 한 곳에만"** 둔다(`INV-PART-CONSERVATION`). 크래시 복구 시 이중 복제를 막기 위해 GUI가 열린 상태에서 블록 엔티티로 미러 저장을 **절대** 수행하지 않는다.
- 따라서 무정지 라이브 `save-off` → `save-all flush`로 생성한 `world.tar.gz`에서는 **스냅샷 순간 `SuitArmoryGui`가 열려 있던 블록의 미커밋 작업물**이 BE 상에 비어 있을 수 있다(커밋된 결과는 PG SSOT, GUI 닫기/접속 종료/서버 정지 시에만 BE로 반납). 무손실 정지 스냅샷이 필요할 때는 `save-off` 직전 유지보수 공지 후 열린 `SuitArmoryGui`를 닫고 `save-all flush`를 실행한다.

### 5.3 외부 모드 3종 프로파일 & Config 가드레일

| 프로파일 | 용도 | `MODRINTH_PROJECTS` / 포함 모드 |
|---|---|---|
| **CBT 15종 린(Lean)** | 라이브 프로덕션 (바닐라 클라 100% 접속) | `fabric-api,fabric-language-kotlin,lithium,ferrite-core,krypton,scalablelux,servercore,spark,chunky,chunkyborder,ledger,anti-xray,grimac,styled-chat,styledplayerlist` *(+ 선택 `simple-voice-chat` — 기본 OFF, 사용 시에만 `docker-compose.prod.yml` UDP `24454` 주석 해제)* |
| **오프라인 사전생성** | 행성 `region` 사전 생성 전용 (**라이브 금지**) | `fabric-api,lithium,ferrite-core,scalablelux,c2me-fabric,zfastnoise,structure-layout-optimizer,chunky,spark` |
| **스테이징 건축** | 맵/에셋 제작 전용 (**라이브 금지**) | `fabric-api,fabric-language-kotlin,worldedit,carpet,spark` *(`WorldEdit` GPL-3.0 단독 표준화 — 상업 라이선스 이슈로 `Axiom` 제외)* |

- **유예·제외**: `TabTPS` **제거**(HUD·BossBar·액션바 충돌 및 `spark`/`/ops status`/Prometheus 중복), `Polydex` **시즌 1 유예**(`:suit-industry` 투입 시 WAILA BossBar/사이드바 OFF), `BlueMap` **시즌 1 유예**(투입 시 모선 정적 뷰 전용·실시간 플레이어 마커 OFF·행성/함선 차원 자동 생성 OFF), `Alternate Current` **유예**(`spark` 실측 레드스톤 랙 확인 시만), `C2ME` **라이브 금지**(청크 NBT 보관 블록 `save-all flush` 비동기 리스크).
- **Config 가드레일**:
  - `ServerCore` (`config/servercore/config.toml`): `dynamic.enabled = true`, **`activation_range.enabled = false`**.
  - `AntiXray` (`config/antixray.toml`): 전역 `enabled = false`, **행성 차원만 `enabled = true` + `engineMode = 1`**(모선/함선 공허 차원 OFF).
  - `GrimAC` (`config/GrimAC/punishments.yml`): CBT 기간 **`alert-only` 고정**(`setback`/`kick`/`ban` 제거).
  - `Chunky Border`: 원형/사각형 하드 경계만 사용하며 **`wrap` 모드 절대 금지**(`ZoneBoundaryGuard`/`lastSafePos`·`LagCompensationBuffer` 16m 가드·`GrimAC` 교란 및 고속 비행 `syncLoad` 방지).
  - `Styled Chat` / `Styled Player List`: 플레이어 `<rainbow>`/`<gradient>` 차단(`PRIVILEGED_ROOTS`: `styledchat`/`styledplayerlist` OP 폴백 차단 + 시맨틱 컬러 토큰 준수) 및 `OpsStaffTools.isVanished` 숨김 연동.
