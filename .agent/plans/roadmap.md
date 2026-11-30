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

## Phase 2.5: 데이터 주도 기반 개편 & 하드코딩 제거 (완료 — 명령어 제외 코어 우선)
> 상세 스펙: [phase2_5_data_driven_and_cipher_spec.md](file:///home/peurandel/suit/.agent/specs/phase2_5_data_driven_and_cipher_spec.md) / 구현 계획: [phase2_5_dehardcoding_plan.md](file:///home/peurandel/suit/.agent/plans/phase2_5_dehardcoding_plan.md)
- [x] Flyway `V4`: 영구 슈트 설계도 저장소(`suit_blueprints` + `SBP1:` 인코딩 코덱) 및 무중단 동적 시스템 변수(`system_parameters`, `parameter_audit_log`) 구축
- [x] 캐리어(아이템/개체) `CUSTOM_DATA["suit"]` 자기완결 모델 전환(발급 시점 불변 스펙 스냅샷·가동 상태·암호화 슬롯 내장) 및 미착용 슈트 메모리 비적재 원칙 적용 (`SuitFlightController` 개편)
- [x] 행성/차원별 대기 상수(`yBase`, `rho0`, `atmosphereHeight`, 미등록 차원 진공 기본값) 분리 및 바자 거래세·보관료·모선 안전구역·물리·모니터 상수의 무중단 동적 변수 전환 (`command/` 패키지 수정 제외)
- [x] 물리 '암호화 키 아이템'(`CipherKeyItem`, `encryption_uuid`) 및 암호화(`encryption_strength`)/복호화(`decryption_power`) 코드 데이터 기반 구축 (`Phase25CarrierAndCipherTest`, `Phase25PostgresIntegrationTest` 포함 48/48 통과)

## Phase 3: 콘텐츠 심화 & AI/길드 확장 (진행 중)
> Phase 3A 재설계 스펙: [phase3_core_armory_and_parts_spec.md](file:///home/peurandel/suit/.agent/specs/phase3_core_armory_and_parts_spec.md) / 구현 계획: [phase3a_redesign_plan.md](file:///home/peurandel/suit/.agent/plans/phase3a_redesign_plan.md) (`ADR-011`)
- [x] 동적 거버넌스·디버그 변수(`/suit config`) 및 설계도 관리(`/suit blueprint`, `/suit admin mint [blueprintId]`) 인게임 명령어 연결 (조회 전체 유저 / 변경 OP 분리)
- [x] 길드 슈트 복호화·Rekey 명령어 우선 검증(`/suit cipher info|decrypt|rekey|unlock`, `/suit admin cipher key` — 1회 해독 완료 시 중복 해독 차단, 인벤토리 사전 검증 후 물리 키 자동 지급)
- [x] **Phase 3A-1 (재설계 구현·검증 완료)**: 완전 데이터 주도 부품·코어 레지스트리(`V5` `suit_part_definitions` + `behavior_key` 분리), 거래 가능 물리 코어·부품 빈티지 박제, 4부위 실물 갑옷 + 코어별 `ArmorConstraint` + 가변 슬롯, Polymer 무기고 설비 블록 + 개인별 트랜잭션 `sgui` 워크벤치(탈부착 회수·봉인·튜닝 수수료·프리셋 보유 부품 자동 배치, `/suit armory` OP 전용), `웅크리기+F` 전투 모드 가상 핫바 우클릭, 확정 사망 코어 영구 파괴 + 4부위 갑옷/부품 1회 드롭 (`16개 스위트 64/64 통과`, `28/28 INV VERIFIED`)
- [ ] **Phase 3A-2 (다음 구현 대상)**: 나노 코어 전용 제3 자원 **나노입자**(부위별 내구도↔나노 다이얼, 해제 시 잔여 내구도 환수, 현장 수복·형태 전환, 바자 나노 카트리지) 및 4대 전개 모드 완성(`NANO_DEPLOY`, `ARMOR_STAND_DOCK` 아머스탠드 거치·암호키 노획, `ARMORY_GANTRY` 무기고 전용 착탈, `REMOTE_PARTS_SUMMON` Mk.42 4아머스탠드 파츠 비행 호출)
- [ ] 길드 슈트 복호화/Rekey 전용 GUI 또는 월드 해독 설비 블록 확장 (`Phase 3B`)
- [ ] 무법자 누더기 리그(Scrap Modular Rig) 4슬롯 비트마스크 (`Phase 3B`)
- [ ] 비정형 경매장(Auction House)
- [ ] 공장 AI 2-Tier (하위 룰 엔진 + 가드레일 → 상위 Hermes LLM)
- [ ] 길드 함선 인스턴스, 차원추진체 결투, 청사진 자동 시공
