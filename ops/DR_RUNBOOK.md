# Suit Production Operations & Disaster Recovery (DR) Runbook (`M5-1`)

> 대상: Minecraft `26.3` Fabric (12개 독립 JAR, `SUIT_ENV=prod`) + PostgreSQL 16 (`WAL/PITR` 활성)

## 1. 초기 기동

```bash
./gradlew assembleModules verifyModuleJars --no-daemon
export SUIT_DB_PASSWORD="<strong-password>"
export RCON_PASSWORD="<strong-rcon-password>"
docker compose -f ops/docker-compose.prod.yml up -d
```

- `SUIT_ENV=prod`에서는 DB 연결·모듈별 Flyway 마이그레이션·fail-closed 모듈(`:suit-social`, `:suit-zone`) 프리로드가 `SERVER_STARTING` 단계에서 완료되기 전까지 플레이어 접속이 차단된다 (`INV-MOD-003`).
- `ONLINE_MODE=TRUE`를 반드시 유지한다 (`INV-IDN-001`).

## 2. 이중 저장소(Dual-Store) 시점 동기화 백업

월드 파일(인벤토리·청크)과 PostgreSQL(잔고·바자·에스크로·슈트·Cargo·퀘스트) 간 시점 불일치를 막기 위해 RCON `save-off` → `save-all flush` 직후 `pg_basebackup`과 `world.tar.gz`를 동일 타임스탬프로 묶어 보관한다.

```bash
chmod +x ops/scripts/backup-dual-store.sh
bash ops/scripts/backup-dual-store.sh
```

- 권장 주기: 일 1회 전체 스냅샷 + PostgreSQL `archive_timeout=60` 연속 WAL 아카이빙.

## 3. PostgreSQL PITR (특정 시점 복구) 절차

1. **양쪽 컨테이너 중지** (이중 쓰기 방지):
   ```bash
   docker compose -f ops/docker-compose.prod.yml stop minecraft postgres
   ```
2. **가장 가까운 직전 `pg_base` 복원** (`pg_data` 볼륨 초기화 후 `base.tar.gz` 해제) 및 `postgresql.auto.conf`에 복구 지점 지정:
   ```conf
   restore_command = 'cp /var/lib/postgresql/wal_archive/%f %p'
   recovery_target_time = '2026-12-05 10:00:00+00'
   recovery_target_action = 'promote'
   ```
   `PGDATA` 루트에 빈 `recovery.signal` 파일을 생성한다.
3. **동일 시점 직전 `world.tar.gz` 복원** (`mc_world` 볼륨).
4. **PostgreSQL 먼저 기동 → PITR 승격 확인 → Minecraft 기동**:
   ```bash
   docker compose -f ops/docker-compose.prod.yml up -d postgres
   docker compose -f ops/docker-compose.prod.yml logs -f postgres   # "database system is ready to accept connections" 확인
   docker compose -f ops/docker-compose.prod.yml up -d minecraft
   ```

## 4. 복구 직후 필수 정합성 점검 (`INV-CNC-005`)

- 크래시/복구 경계에서 `DELIVERING` 상태로 남은 행(`bazaar_settlements`, `suits`, `armory_deliveries`, `storage_deliveries`)은 **절대 자동 재지급하지 않는다**.
- 기동 후 관리자가 `/bazaar admin stale` 및 `StaleDeliveryMonitor` 로그/웹훅을 확인하여 플레이어 실제 인벤토리 보유 여부를 대조한 뒤 수동 확정(`DELIVERED`) 또는 복구(`AVAILABLE`) 처리한다.
- 마이그레이션 롤백이 필요한 경우 반드시 해당 모듈의 `src/main/resources/db/rollback/<domain>/V*__rollback_*.sql` 계획을 먼저 검토하고 실행한다 (`INV-MOD-002`).
