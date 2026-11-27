# Suit Mod Roadmap & Tasks

> 기준: Minecraft `26.3` (Unobfuscated) + Java `25` + Kotlin `2.4.21` + PostgreSQL 16 + Flyway 클린 베이스 (`.agent/plans/roadmap_v1_detail.md` 및 `ADR-006`/`ADR-007` 동기화)

## Phase 0: 개발 기반 완성 (완료)
- [x] Gradle `9.8.2` + Fabric Loom `1.19.4` + Minecraft `26.3` + Java `25` + Kotlin `2.4.21` 환경 구축
- [x] `AGENTS.md` 규칙 SSOT 및 `.agent/` 문서 구조 구축
- [x] Git Flow 저장소 초기화 (`main`, `develop`, `feature/phase0-foundation`) 및 문서 현행화
- [x] 로컬 PostgreSQL 16 기동 및 개발(`suit_dev`) / 격리 테스트(`suit_test`, `SUIT_TEST_DB_*`) DB 분리 구성
- [x] Flyway(`11.20.3`) 버전 관리형 SQL 마이그레이션 및 HikariCP(`6.2.1`) 기반 `DatabaseManager` 구축
- [x] `V1__create_users_table.sql` (`CHECK (balance >= 0)`), `UsersTable`, `UserRepository`, `PlayerJoinListener` 구현
- [x] 격리 테스트 DB에서 Flyway·`upsertOnJoin`·음수 잔고 `CHECK`·동시 접속 경합 통합 테스트 실행 및 통과
- [x] MC 26.3 서버 사이드 라이브러리 호환성 확인 (`polymer-core:0.18.7+26.3`, `sgui:2.2.1+26.3`)

## Phase 1: 경제 원장 & 바자 코어 (완료)
- [x] Flyway V2 마이그레이션: `bazaar_items`, `bazaar_orders`, `bazaar_escrow_ledger`, `bazaar_trades`, `bazaar_settlements` + DB `CHECK` 제약 및 복합 인덱스 적용
- [x] 바자 체결 엔진(`BazaarService`): PostgreSQL `FOR UPDATE` 행 잠금 기반 즉시 거래, 지정가 주문, 취소, 에스크로 원장, 정산함(`AVAILABLE -> DELIVERING -> DELIVERED`), 무잠금 지연 보관료 정산(Lazy Settlement), stale `DELIVERING` 탐지/수동 복구 API 구현
- [x] 4대 P0 동시성 통합 테스트 및 필수 시나리오(`SUIT_TEST_DB_*`) 구현·실제 실행 통과 (9개 통합 테스트, 0 skipped)
- [x] `InventoryDelivery`: 36칸 메인 인벤토리 수용량 사전 검사 및 안전한 삽입 구현 + 단위 테스트 (`InventoryDeliveryTest` 4/4 통과)
- [x] 명령어(`/balance`, `/bazaar ...`) 및 오래된 `DELIVERING` 주기 탐지(`StaleDeliveryMonitor`)·관리자 명령어(`/bazaar admin stale list|resolve`) 구현
- [x] `sgui` (`2.2.1+26.3`) 기반 바자 거래(`BazaarMarketGui`) 및 정산함(`BazaarSettlementGui`) GUI 연동

## Phase 2: 최소 플레이 루프 MVP (완료)
- [x] `polymer-core` (`0.18.7+26.3`) 기반 커스텀 아이템/표준 슈트 Mk.1 1종 수직 슬라이스 (`SuitItems`, `StandardSuitMk1Item`, `/suit buy|claim|info|admin`)
- [x] 슈트 UUID 영속화(`V3__create_suits_table.sql`, 3단계 `AVAILABLE -> DELIVERING -> DELIVERED` 지급 보존, stale 감시/수동 복구) 및 착용 사망 시 영구 파괴(`SuitDeathListener`, `SuitService.destroySuitOnDeath`) 파이프라인
- [x] 기본 추진체/Impulse 비행(`ImpulseThrusterPhysics`, `suitUuid`별 `SuitFlightController`) 및 모선 안전구역(`MothershipSafezone`)·기본 거래세 2%(`bazaar_trades.trade_tax`, `BazaarPricingConfig.PHASE2_DEFAULT`) 루프 검증 (`SuitPostgresConcurrencyIntegrationTest` 5/5, `ImpulseThrusterPhysicsTest` 4/4 포함 총 31/31 통과)
- [x] Pre-Phase 3 하드닝(`feature/pre-phase3-hardening`): 감사 `A-05` 운영 DB 가드(`SuitEnvironmentMode.PROD` + `redactJdbcUrl`) 및 `ServerSessionGuard` 기반 `INV-THR-001 ~ 003` 자동 검증 보강 (`23/23` 불변조건 `VERIFIED`, `41/41` 테스트 통과)

## Phase 3: 콘텐츠 심화 & AI/길드 확장 (예정)
- [ ] 슈트 5대 파츠 풀세트 및 특수 무기·가젯, 비정형 경매장(Auction House)
- [ ] 공장 AI 2-Tier (하위 룰 엔진 + 가드레일 → 상위 Hermes LLM)
- [ ] 길드 함선 인스턴스, 차원추진체 결투, 청사진 자동 시공
