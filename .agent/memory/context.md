# Project Context

## 현재 단계 (Phase)
- **현재 위치**: **Phase 1 (경제 원장 & 바자 코어 + `InventoryDelivery` · 명령어 · Stale 모니터 · `sgui` GUI) 완료 → Phase 2 (최소 플레이 루프 MVP) 준비 완료**
- **기준 브랜치**: `feature/phase1-bazaar-core` (`develop`에 `feature/phase0-foundation` 병합 완료)

## 현재 구현된 상태 (Minecraft 26.3 클린 베이스)
- **빌드 및 런타임 환경**:
  - Minecraft `26.3` (비난독화, `serverOnlyMinecraftJar()`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Fabric Loom `1.19.4`
  - Gradle `9.8.2` (Kotlin DSL), Java `25` (`/usr/lib/jvm/java-25-openjdk-amd64`), Kotlin `2.4.21` (`fabric-language-kotlin` `1.14.2+kotlin.2.4.21`)
  - PostgreSQL JDBC `42.7.15`, Exposed ORM `1.6.1`, Flyway `11.20.3`, HikariCP `6.2.1`, JUnit `6.1.3`
  - 로컬 PostgreSQL `16` 서비스 기동 및 격리 DB 구성 완료 (`suit_dev` / `suit_test`)
  - MC 26.3 서버 UI/커스텀 라이브러리 사전 확인 완료 (`https://maven.nucleoid.xyz`: `eu.pb4:polymer-core:0.18.7+26.3`, `eu.pb4:sgui:2.2.1+26.3`)
- **진입점 및 이벤트 (`prd.minecraft.suit`, `prd.minecraft.suit.event`)**:
  - `Suit`: `Suit.ioScope` (`SupervisorJob + Dispatchers.IO`) 비동기 DB 초기화, `PlayerJoinListener.register()`, `SERVER_STOPPING` 풀 종료
  - `PlayerJoinListener`: 인증 UUID(`INV-IDN-001`) 기반 비동기 `upsertOnJoin` 및 `server.execute` 세션 재검증(`INV-THR-002`, `INV-THR-003`)
- **데이터베이스 (`prd.minecraft.suit.database`, `src/main/resources/db/migration/`)**:
  - `DatabaseConfig`: `SUIT_DB_*`와 `SUIT_TEST_DB_*` 엄격 분리 (`ADR-005`)
  - `DatabaseHandle` / `DatabaseManager`: HikariCP (`currentSchema` 세션 레벨 스키마 바인딩) + Flyway + Exposed `Database` + `Dispatchers.IO` 트랜잭션 래퍼
  - `V1__create_users_table.sql`: `users` 테이블 및 `CHECK (balance >= 0)`
  - `V2__create_bazaar_tables.sql`: `bazaar_items`, `bazaar_orders`, `bazaar_escrow_ledger`, `bazaar_trades`, `bazaar_settlements` + DB `CHECK` 제약 (Audit `A-02`), SELL 에스크로 원장 (`A-03`), 정산 분할 추적 `initial_item_amount`/`parent_settlement_id` (`A-04`), 분석 복합 인덱스
- **바자 코어 엔진 (`prd.minecraft.suit.bazaar`)**:
  - `BazaarModels`: 주문/에스크로/체결/정산/Stale 복구 모델 및 `BazaarPricingConfig`
  - `LazyStorageFeeCalculator`: 무잠금 지연 보관료 계산기 (체결 시점 경과 시간 공제, 총 체결 대금 100% 상한으로 잔고 침식 방지)
  - `BazaarService`: PostgreSQL `FOR UPDATE` 행 잠금 기반 지정가 주문(`placeBuyOrder`, `placeSellOrder`), 즉시 거래(`instantBuy`, `instantSell`), 취소(`cancelOrder`), 코인/아이템 정산 수령(`claimCoinSettlement`, `reserveItemSettlement`, `finishItemDelivery`), 잔여분 fallback 정산(`createFallbackItemSettlement`), 오래된 `DELIVERING` 탐지 및 관리자 수동 복구(`findStaleDeliveries`, `resolveStaleDelivery`), 마켓/호가창/활성주문 조회(`listActiveItems`, `getOrderBookSummary`, `listActiveOrdersForOwner`)
  - `InventoryDelivery` & `BazaarItemResolver`: 36칸 메인 인벤토리 수용량 사전 검사(`canFitAll`, `calculateCapacity`), 부분 스택·컴포넌트 일치·안전 삽입(`insertUpTo`), 원자적 회수(`removeExact`)
  - `BazaarCoordinator` & `StaleDeliveryMonitor`: 서버 스레드 ↔ `Suit.ioScope` 오케스트레이션(`INV-THR-001 ~ 003`, `INV-INST-001 ~ 005`), 15분 주기 5분 초과 `DELIVERING` 읽기 전용 감시(`INV-CNC-005`)
- **명령어 및 서버 UI (`prd.minecraft.suit.command`, `prd.minecraft.suit.gui`)**:
  - `BalanceCommand` (`/balance`), `BazaarCommand` (`/bazaar`, `/bazaar buy|sell`, `/bazaar order buy|sell`, `/bazaar orders`, `/bazaar cancel`, `/bazaar history`, `/bazaar claim [id]`, `/bazaar admin register`, `/bazaar admin stale list|resolve`)
  - `sgui` (`eu.pb4:sgui:2.2.1+26.3`, JiJ 포함) 기반 `BazaarMarketGui`(마켓 목록·호가창·빠른 즉시 거래) 및 `BazaarSettlementGui`(정산함·거래 내역·단건/일괄 수령)
- **아직 미구현 (Phase 2+ 예정)**:
  - 슈트(Suit) 시스템(`polymer-core`), 슈트 UUID 영속화 및 영구 파괴(Permadeath), 우주 차원, 경매장, 공장 AI

## 검증 상태 (2026-11-27)
- `./gradlew test build --rerun-tasks` 성공 (`SUIT_TEST_DB_*` 격리 PostgreSQL 16 테스트 DB 실제 실행, 총 **22/22 통과, skip 0건**)
  - `SuitBootstrapTest` (1/1 통과)
  - `DatabaseConfigTest` (2/2 통과 — `ADR-005` 비폴백 검증)
  - `DatabasePostgresIntegrationTest` (3/3 통과 — Flyway V1, `upsertOnJoin`, `INV-CONS-004` 음수 잔고 DB `CHECK`, 동시 접속 경합)
  - `LazyStorageFeeCalculatorTest` (2/2 통과 — 지연 보관료 계산 및 100% 상한)
  - `InventoryDeliveryTest` (4/4 통과 — `INV-INST-001 ~ 005` 36칸 용량 거부, 부분스택/컴포넌트/max-1/max-16, capacity-race 잔여 보존, 원자적 제거)
  - `BazaarQueryIntegrationTest` (1/1 통과 — 활성 품목, 호가창 요약, 본인 활성 주문, 최신순 정산 조회)
  - `BazaarPostgresConcurrencyIntegrationTest` (9/9 통과 — `INV-CONS-004` 동시 초과 체결 방지, `INV-CNC-001` BUY/SELL 60회 match-vs-cancel 경합, `INV-CNC-002` 동시 다품목 BUY 잔고 초과 방지, `INV-CNC-003`/`INV-CONS-006` 25스레드 item claim 단일 토큰·타인 차단·부분 지급 분할 체인, `INV-CNC-005` 25스레드 coin claim 1회 지급, `INV-CONS-002`/`INV-CONS-003` 부분 체결 후 취소, `INV-IDN-002`/`INV-IDN-003` 재접속 영속·오프라인 체결, `INV-CNC-005` stale `DELIVERING` 탐지 및 수동 복구, 지연 보관료 체결 검증)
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
