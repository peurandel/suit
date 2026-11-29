# Project Context

## 현재 단계 (Phase)
- **현재 위치**: **Phase 2.5 마무리 완료 (동적 설정·설계도·암호 해독/Rekey 인게임 명령어 연결 및 검증 완료) → Phase 3 (해독 설비/UI, 코어+무기고 부품 조립 발급, 5파츠·무기·경매장, AI/길드 확장) 준비 완료**
- **기준 브랜치**: `feature/phase2-5-data-driven-foundation` (Phase 2.5 코어 + 동적 설정/설계도/암호 명령어 및 단위·통합 검증 완료)

## 현재 구현된 상태 (Minecraft 26.3 클린 베이스)
- **빌드 및 런타임 환경**:
  - Minecraft `26.3` (비난독화, `serverOnlyMinecraftJar()`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Fabric Loom `1.19.4`
  - Gradle `9.8.2` (Kotlin DSL), Java `25` (`/usr/lib/jvm/java-25-openjdk-amd64`), Kotlin `2.4.21` (`fabric-language-kotlin` `1.14.2+kotlin.2.4.21`)
  - PostgreSQL JDBC `42.7.15`, Exposed ORM `1.6.1`, Flyway `11.20.3`, HikariCP `6.2.1`, JUnit `6.1.3`
  - MC 26.3 서버 사이드 UI/커스텀 아이템: `eu.pb4:polymer-core:0.18.7+26.3`, `eu.pb4:sgui:2.2.1+26.3` (`build.gradle.kts` JiJ 포함)
  - Cloud Shell 영속 사용자 공간 PostgreSQL `16` 클러스터 (`/home/peurandel/.local/share/suit/pg16-dev`, `~/.local/share/suit/env.sh`, `~/.local/share/suit/bin/suit-pg`) 및 격리 테스트 DB (`SUIT_TEST_DB_*`) 구성·검증 완료 (`2026-11-27`, `31/31` 통과, `0` skipped)
  - `org.gradle.java.home`을 저장소 `gradle.properties`에서 머신 로컬 `~/.gradle/gradle.properties`로 분리하여 다중 OS/환경 빌드 이식성 확보 (`2026-11-28`)
  - IDE(`fwcd.kotlin` / `kotlin-language-server` `1.3.13`)의 Kotlin `2.1.0` 메타데이터 버전 제한 및 상위 워크스페이스(`.codeoss`/`History`) 스캔으로 인한 오탐 해결을 위해 로컬 Java Agent(`~/.local/share/suit/kls/kls-compat-agent.jar`)와 `.vscode/settings.json` `kotlin.java.opts` 구성 (`2026-11-28`)
- **패키지 구조 확장**: `prd.minecraft.suit.config` (`DynamicParameterRegistry`, `SystemParameterSnapshot`, `AtmosphereProfile`) 추가
- **진입점, 스레드 경계 및 이벤트 (`prd.minecraft.suit`, `prd.minecraft.suit.thread`, `prd.minecraft.suit.event`)**:
  - `Suit`: `SuitItems.register()` (`EXOSUIT_CARRIER`, `CIPHER_KEY` Polymer 등록), `Suit.ioScope` (`SupervisorJob + Dispatchers.IO`) 비동기 DB 초기화 후 `DynamicParameterRegistry.loadFromDatabase` & `SuitBlueprintRegistry.loadFromDatabase` 로드, `ServerSessionGuard.bindServerThread`/`clearServerThread`, `PlayerJoinListener`/`SuitDeathListener`/`SuitFlightController`/`MothershipSafezone` 등록, `BalanceCommand`/`BazaarCommand`/`SuitCommand` 등록, `StaleDeliveryMonitor` 기동/종료
  - `ServerSessionGuard`: 바인딩된 서버 스레드에서 `DatabaseHandle.dbQuery` 호출 즉시 차단(`INV-THR-001`), 서버 스레드 전용 실행(`INV-THR-002`) 및 동일 세션 참조 동일성(`===`) 재검증(`INV-THR-003`)
  - `PlayerJoinListener`: 인증 UUID(`INV-IDN-001`) 기반 비동기 `upsertOnJoin` 및 `BazaarCoordinator.runOnValidatedPlayer` 세션 재검증(`INV-THR-002`, `INV-THR-003`)
- **데이터베이스 (`prd.minecraft.suit.database`, `src/main/resources/db/migration/`, `src/main/resources/db/rollback/`)**:
  - `DatabaseConfig` & `SuitEnvironmentMode`: `SUIT_DB_*`와 `SUIT_TEST_DB_*` 엄격 분리 (`ADR-005`), `SUIT_ENV=prod` 시 URL/User/Password 명시 강제 및 미지원 프로필 즉시 실패, `redactJdbcUrl` 비밀정보 마스킹 (`Audit A-05`, `ADR-009`)
  - `DatabaseHandle` / `DatabaseManager`: HikariCP (`currentSchema` 세션 레벨 스키마 바인딩) + Flyway + Exposed `Database` + `Dispatchers.IO` 트랜잭션 래퍼
  - `V1__create_users_table.sql`: `users` 테이블 및 `CHECK (balance >= 0)`
  - `V2__create_bazaar_tables.sql`: `bazaar_items`, `bazaar_orders`, `bazaar_escrow_ledger`, `bazaar_trades`, `bazaar_settlements` + DB `CHECK` 제약 (Audit `A-02`), SELL 에스크로 원장 (`A-03`), 정산 분할 추적 `initial_item_amount`/`parent_settlement_id` (`A-04`), 분석 복합 인덱스
  - `V3__create_suits_table.sql`: `suits` (`ACTIVE`/`DESTROYED`, 3단계 지급 보존 `AVAILABLE -> DELIVERING -> DELIVERED` + `delivery_token` 상태 일관성 `CHECK`, 연료·발열 `CHECK`), `suit_events`, `bazaar_trades.trade_tax` 컬럼 및 `(storage_fee + trade_tax) <= total_price` 상한 제약
  - `V4__create_blueprints_and_system_parameters.sql` (+ `V4__rollback_blueprints_and_system_parameters.sql`): `suit_blueprints`, `system_parameters` (19종 시드), `parameter_audit_log`, `suits.blueprint_revision` 컬럼 및 양수 제약
- **동적 설정 & 바자 코어 엔진 (`prd.minecraft.suit.config`, `prd.minecraft.suit.bazaar`)**:
  - `DynamicParameterRegistry`: `AtomicReference<SystemParameterSnapshot>` 무잠금 O(1) 스냅샷, `updateParameter`/`upsertParameter` 타입·범위 검증 + `FOR UPDATE` + `parameter_audit_log` 기록 (`ADR-010`)
  - `BazaarModels` & `LazyStorageFeeCalculator`: 기본값(`tradeTaxRate = 0.02`, `storageFeeRatePerHour = 0.0`) + 무잠금 지연 보관료 계산 및 총 체결 대금 100% 상한
  - `BazaarService` & `BazaarCoordinator`: `pricingProvider`를 통해 트랜잭션 시작 시 `DynamicParameterRegistry.snapshot().bazaarPricing`을 읽어 실시간 세율/보관료율 반영, PostgreSQL `FOR UPDATE` 행 잠금 기반 지정가 주문·즉시 거래·취소·정산함 수령·fallback 정산·stale `DELIVERING` 탐지 및 수동 복구
  - `InventoryDelivery` & `BazaarItemResolver`: 36칸 메인 인벤토리 수용량 사전 검사, 부분 스택·컴포넌트 일치·안전 삽입, 원자적 회수
  - `StaleDeliveryMonitor`: `DynamicParameterRegistry.snapshot()` 기반 동적 임계치/주기 읽기 및 15분 기본 주기 바자·슈트 stale `DELIVERING` 읽기 전용 감시(`INV-CNC-005`)
- **외골격 슈트, 설계도, 암호화 키 & 안전구역 (`prd.minecraft.suit.exosuit`, `prd.minecraft.suit.world`)**:
  - `SuitBlueprintCodec` & `SuitBlueprintRegistry`: 4바이트 CRC32 체크섬 포함 `SBP1:<Base64Url>` 코덱 및 영구 설계도 저장소(`registerOrUpdateBlueprint`, `importEncodedBlueprint`, `exportEncodedBlueprint`, `retireBlueprint`)
  - `SuitCarrierCodec`: `CUSTOM_DATA["suit"]` 자기완결 코덱(`identity`, `baked_spec`, `runtime_state`, `cipher`, `destroyed`) — 구 형식 폴백 제거, 손상/누락 `cipher`는 `UNENCRYPTED`로 자가 복구, `refuelStack`/`refuelInRootTag` 및 `markDestroyed`/`markDestroyedInRootTag` 캐리어 직접 전이
  - `ExosuitCarrierItem` & `StandardSuitMk1Item`: 단일 Polymer 슈트 캐리어(`suit:exosuit_carrier`, `projection_item_id`, `DYED_COLOR`, `TRIM`, `CUSTOM_NAME` 동적 투영), `StandardSuitMk1Item`은 동결된 `command/` 호환 파사드 `object`로 유지
  - `CipherKeyItem`, `CipherKeyAuthorization` & `SuitCipherOperations`: `Items.TRIAL_KEY` 투영 비소모 키 아이템(`suit:cipher_key`, `encryption_uuid`), 메인 36칸/오프핸드 키 소지 검증(`INV-CIPHER-KEY`), `SuitCipherSlot.applyDecryption`(1회 해독 완료 시 추가 해독 차단)·`rekey` 및 인벤토리 빈 칸 사전 검증 기반 캐리어 해독/재설정 연산
  - `SuitService`: `suits.blueprint_revision` 영속화, `mintSuitFromBlueprint`/`purchaseSuitFromBlueprint`, `recordRefuelAuditEvent`(감사 이벤트 전용), `FOR UPDATE` 원자적 구매·예약·확정·수동 복구·Permadeath 1회 전이
  - `SuitDeathListener` & `ServerPlayerDeathMixin`: `ServerPlayer.die` `HEAD` 확정 사망 시점(취소 가능한 `ALLOW_DEATH` 및 토템 보호 통과 이후, 드롭 생성 이전)에만 캐리어 `destroyed = true` 마킹 후 흉갑 슬롯 소거 및 비동기 `DESTROYED` 기록
  - `ImpulseThrusterPhysics` & `SuitFlightController`: 차원별 `AtmosphereProfile` 분리(미등록 차원 진공 `rho0 = 0.0` 기본값), 온라인 착용자 전용 `CustomData` 참조 동일성(`===`) 무복사 캐시, `ActiveSuitOwnershipTracker` 동일 `suit_uuid` 중복 가동 차단(UUID 재발급 금지), 로그아웃·종료 시 `runtime_state` 플러시, 착용 시 비동기 DB `DESTROYED` 대조로 크래시 롤백 좀비 슈트 회수, 암호화 키 검증
  - `MothershipSafezone`: `DynamicParameterRegistry.snapshot().safezone` (`enabled` 토글 포함) 및 `d^2 <= R^2` 제곱거리 기반 안전구역 보호
- **명령어 및 서버 UI (`prd.minecraft.suit.command`, `prd.minecraft.suit.gui`)**:
  - `BalanceCommand` (`/balance`), `BazaarCommand` (`/bazaar ...`), `SuitCommand` (`/suit buy|claim|impulse|info|config|blueprint|cipher|admin mint [blueprintId]|admin cipher key|admin stale list|resolve`)
  - `SuitConfigSubcommand`: 일반 유저 조회(`list`, `get`) / OP 변경(`set`, `audit`, `reload`) 분리 및 `Suit.ioScope` 비동기 DB 갱신
  - `SuitBlueprintSubcommand`: 일반 유저 조회(`list`, `info`) / OP 관리(`import`, `export`, `retire`, `reload`)
  - `SuitCipherSubcommand`: 일반 유저 상태 조회(`info`) / OP 명령어 검증(`decrypt`, `rekey`, `unlock`, `admin cipher key`) — 해독 1회 완료 시 중복 해독 차단 및 Rekey/해독 완료 시 인벤토리 1칸 사전 검증 후 물리 키 자동 지급
  - `sgui` 기반 `BazaarMarketGui` 및 `BazaarSettlementGui`
- **아직 미구현 (Phase 3 예정)**:
  - 길드 슈트 복호화/Rekey 전용 GUI·월드 설비 블록, 코어 구매 + 무기고 부품 조립 기반 슈트 발급 루프, 슈트 5대 파츠 풀세트 및 특수 무기·가젯, 비정형 경매장(Auction House), 공장 AI 2-Tier, 길드 함선 인스턴스·차원추진체 결투·청사진 자동 시공

## 검증 상태 (2026-11-29)
- 격리 PostgreSQL 16 (`SUIT_TEST_DB_*`) 환경에서 `suit-pg gradle test build --offline --no-daemon --rerun-tasks` 성공 (**14개 스위트 총 53/53 통과, skipped 0건, failures 0건, errors 0건**) 및 `suit-0.1.0-SNAPSHOT.jar` 생성 확인 (`suit.mixins.json` + `ServerPlayerDeathMixin.class` 포함)
  - `SuitBootstrapTest` (1/1 통과)
  - `DatabaseConfigTest` (6/6 통과 — `ADR-005` 비폴백, `A-05` `DEV`/`PROD` 가드·미지원 프로필 거부·URL 마스킹)
  - `DatabasePostgresIntegrationTest` (3/3 통과 — Flyway V1~V4, `upsertOnJoin`, `INV-CONS-004` 음수 잔고 DB `CHECK`, 동시 접속 경합)
  - `LazyStorageFeeCalculatorTest` (2/2 통과 — 지연 보관료 계산 및 100% 상한)
  - `InventoryDeliveryTest` (4/4 통과 — `INV-INST-001 ~ 005`)
  - `BazaarQueryIntegrationTest` (1/1 통과 — 활성 품목, 호가창 요약, 본인 활성 주문, 최신순 정산 조회)
  - `BazaarPostgresConcurrencyIntegrationTest` (9/9 통과 — Phase 1 P0 동시성/복구/보관료 전 시나리오)
  - `ImpulseThrusterPhysicsTest` (4/4 통과 — 고도 대기 밀도/추력/페널티 수식, 2스택 충전·지연 냉각, 과열/연료 부족 거부, `MothershipSafezone` 경계)
  - `Phase25CarrierAndCipherTest` (5/5 통과 — `INV-SPEC-IMMUTABLE` `SBP1:`/CRC32/캐리어 `suit` 코덱·손상 암호 자가 복구·중복 `suit_uuid` 단일 가동·재접속/재시작 상태 복원, `INV-CIPHER-KEY` 키 검증·복호화·Rekey, `INV-THR-002` 미등록 차원 진공 기본값·안전구역 토글)
  - `SuitCipherOperationsTest` (4/4 통과 — `INV-CIPHER-KEY` 1회 해독 완료 후 중복 해독 차단, 인벤토리 만석 시 NBT 변경 전 거부, Rekey 소유권·진행도 초기화·Unlock, `/suit` 전체 서브커맨드 트리 등록)
  - `Phase25PostgresIntegrationTest` (3/3 통과 — `INV-THR-001` & `INV-SPEC-IMMUTABLE` `V4` 설계도 등록·개정·단종 격리 및 서버 스레드 DB 차단, `system_parameters` 범위 검증·감사 로그·무잠금 스냅샷, `INV-CONS-001`/`INV-CONS-005`/`INV-CNC-001` 동시 바자 세율·보관료율 변경 중 체결 정합성)
  - `SuitPostgresConcurrencyIntegrationTest` (5/5 통과 — 동시 슈트 구매/지급 예약/stale 탐지·복구/Permadeath/2% 거래세 루프)
  - `ServerSessionGuardTest` (4/4 통과 — `INV-THR-001 ~ 003`)
  - `ServerThreadSessionPostgresIntegrationTest` (2/2 통과 — `INV-THR-001 ~ 003` 바자/슈트 비동기 지급 중 재접속 `AVAILABLE` 보존)
- `git diff --check` 통과
- **불변조건 추적 상태**: `.agent/invariants.md` 기준 **25/25 `VERIFIED`** (`A-01 ~ A-05` 전 항목 해결)

## 스펙 및 설계 문서 (`.agent/specs/`, `.agent/plans/`)
- `.agent/specs/phase2_5_data_driven_and_cipher_spec.md`: Phase 2.5 데이터 주도 기반(캐리어 `suit` 모델, 빈티지 스펙 고정, `suit_blueprints`, `system_parameters`, 물리 암호화 키 아이템) 및 Phase 3 복호화·Rekey 스펙
- `.agent/plans/phase2_5_dehardcoding_plan.md`: Phase 2.5 구현 체크리스트 (`command/` 패키지 동결 조건 포함)
- `.agent/specs/pre_phase3_hardening.md`: Pre-Phase 3 Hardening (`A-05` 운영 DB 설정 가드, `ServerSessionGuard` 스레드·세션 검증 및 23/23 `INV-*` 완료) 스펙 및 추적표
- `.agent/specs/phase2_suit_mvp.md`: Phase 2 최소 플레이 루프 MVP (표준 슈트 Mk.1, V3 지급/영구파괴, Impulse 비행, 모선 안전구역, 2% 거래세) 스펙 및 추적표
- `.agent/specs/feature_bazaar_consistency.md`: 바자 정합성·즉시 지급·정산함 스펙
- `.agent/specs/bazaar_storage_fee_and_p0_concurrency.md`: 바자 보관료 지연 정산 및 P0 동시성·DB CHECK·SELL escrow·stale DELIVERING runbook 설계서
- `.agent/specs/feature_space_and_suit.md`: 슈트 및 우주 항해/차원 이동 아키텍처 스펙
- `.agent/specs/suit_and_weapon_design_v1.1.md`: SF 슈트 커스텀 및 특수 무기 체계 설계서 v1.1
- `.agent/specs/system_design_v2.md`: 우주 SF 판타지 서버 통합 시스템 기획서 v2.0
- `.agent/specs/masterplan_v3.md`: 통합 구축 마스터플랜 v3.0
- `.agent/specs/infra_fabric_optimization.md`: Fabric 1.21+ 최적화 및 서버 관리 종합 분석 보고서
- `.agent/plans/roadmap_v1_detail.md`: 우주 SF 서버 개발 상세 로드맵 v1.0
