# Project Context

## 현재 단계 (Phase)
- **현재 위치**: **Phase 0 (개발 기반 완성) 완료 → Phase 1 (경제 원장 & 바자 코어) 착수 준비 완료**
- **기준 브랜치**: `feature/phase0-foundation` (`main` / `develop` Git Flow 초기화 완료)

## 현재 구현된 상태 (Minecraft 26.3 클린 베이스)
- **빌드 및 런타임 환경**:
  - Minecraft `26.3` (비난독화, `serverOnlyMinecraftJar()`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Fabric Loom `1.19.4`
  - Gradle `9.8.2` (Kotlin DSL), Java `25` (`/usr/lib/jvm/java-25-openjdk-amd64`), Kotlin `2.4.21` (`fabric-language-kotlin` `1.14.2+kotlin.2.4.21`)
  - PostgreSQL JDBC `42.7.15`, Exposed ORM `1.6.1`, Flyway `11.20.3` (`flyway-database-postgresql`), HikariCP `6.2.1`, JUnit `6.1.3`
  - 로컬 PostgreSQL `16` 서비스 기동 및 격리 DB 구성 완료 (`suit_dev` / `suit_test`)
  - MC 26.3 호환 서버 UI/커스텀 라이브러리 사전 확인 완료 (`https://maven.nucleoid.xyz`: `eu.pb4:polymer-core:0.18.7+26.3`, `eu.pb4:sgui:2.2.1+26.3`)
- **개발 워크플로**:
  - `AGENTS.md`: 모든 에이전트가 공유하는 유일한 프로젝트 규칙 원본(SSOT)
  - `.agent/invariants.md`: 안정적인 `INV-*` ID와 현재 26.3 코드베이스 기준 구현·SQL·테스트 추적표
  - `.agent/testing.md`: Balance/Order/Settlement/Escrow 변경 시 작은 변경 예외 없는 동시성 테스트 의무
  - `.agent/git/workflow.md`: Git Flow 브랜치 체계 및 에이전트 안전 지침
- **진입점 (`prd.minecraft.suit.Suit`)**:
  - `SupervisorJob + Dispatchers.IO` 기반 `Suit.ioScope`에서 `DatabaseManager.connectFromEnv()` 비동기 호출 (`INV-THR-001`)
  - `PlayerJoinListener.register()` 등록
  - `SERVER_STOPPING` 훅에서 `ioScope` 취소 및 `DatabaseManager.shutdown()` 호출
- **데이터베이스 (`prd.minecraft.suit.database`, `src/main/resources/db/migration/`)**:
  - `DatabaseConfig`: 런타임(`SUIT_DB_*`)과 테스트 전용(`SUIT_TEST_DB_*`) 자격 증명 엄격 분리 (`ADR-005`)
  - `DatabaseHandle` / `DatabaseManager`: HikariCP 커넥션 풀 + Flyway SQL 마이그레이션 + Exposed `Database` 연결 + `Dispatchers.IO` 트랜잭션 래퍼
  - `V1__create_users_table.sql`: `users` 테이블 (`uuid`, `username`, `balance`, `first_joined_at`, `last_seen_at`) 및 DB 레벨 `CHECK (balance >= 0)` 제약 (`INV-CONS-004`)
  - `UsersTable` / `UserRepository`: PostgreSQL 원자적 `INSERT ... ON CONFLICT DO UPDATE ... RETURNING` 기반 `upsertOnJoin` 및 `findByUuid`
- **이벤트 (`prd.minecraft.suit.event`)**:
  - `PlayerJoinListener`: 서버 측 인증 UUID(`INV-IDN-001`)로 `Suit.ioScope`에서 `upsertOnJoin` 수행 후 `server.execute`에서 세션 동일성(`INV-THR-003`)을 재검증하여 환영 메시지 전송
- **아직 미구현 (Phase 1+ 예정)**:
  - 바자 거래소 테이블/마이그레이션(`bazaar_items`, `bazaar_orders`, `bazaar_escrow_ledger`, `bazaar_trades`, `bazaar_settlements`, `bazaar_daily_limits`), `BazaarService`, `InventoryDelivery`, `BazaarCommand`, `sgui` GUI
  - 슈트(Suit) 시스템, 우주 차원, 경매장, 공장 AI

## 검증 상태 (2026-11-26)
- `./gradlew test build` 성공 (`SUIT_TEST_DB_*` 격리 PostgreSQL 16 테스트 DB 실제 실행, skip 0건)
  - `SuitBootstrapTest` (1건 통과)
  - `DatabaseConfigTest` (2건 통과 — `ADR-005` 자격 증명 비폴백 검증)
  - `DatabasePostgresIntegrationTest` (3건 통과 — 무작위 격리 스키마에서 Flyway V1 적용, `upsertOnJoin` 최초/재접속, `INV-CONS-004` 음수 잔고 DB `CHECK` 차단, 10개 동시 코루틴 `upsertOnJoin` 경합 검증)
- `git diff --check` 통과

## 스펙 및 설계 문서 (`.agent/specs/`, `.agent/plans/`)
- `.agent/specs/feature_bazaar_consistency.md`: 바자 정합성·즉시 지급·정산함 스펙
- `.agent/specs/bazaar_storage_fee_and_p0_concurrency.md`: 바자 보관료 지연 정산 및 P0 동시성·DB CHECK·SELL escrow·stale DELIVERING runbook 설계서
- `.agent/specs/feature_space_and_suit.md`: 슈트 및 우주 항해/차원 이동 아키텍처 스펙
- `.agent/specs/suit_and_weapon_design_v1.1.md`: SF 슈트 커스텀 및 특수 무기 체계 설계서 v1.1
- `.agent/specs/system_design_v2.md`: 우주 SF 판타지 서버 통합 시스템 기획서 v2.0
- `.agent/specs/masterplan_v3.md`: 통합 구축 마스터플랜 v3.0
- `.agent/specs/infra_fabric_optimization.md`: Fabric 1.21+ 최적화 및 서버 관리 종합 분석 보고서
- `.agent/plans/roadmap_v1_detail.md`: 우주 SF 서버 개발 상세 로드맵 v1.0
