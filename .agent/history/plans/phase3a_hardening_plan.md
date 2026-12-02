# [ARCHIVED] Implementation Plan: Phase 3A-1.5 무기고 제작 시스템 원자성 하드닝 · 책임 분리 · 데이터 주도 경계 & V6 DB 무결성 보강

> **[완료·보관 — COMPLETED (`2026-12-01`)]** 전 항목 구현 및 격리 PostgreSQL 16 검증 완료(`18개 스위트 77/77 통과, skipped 0건`, `28/28 INV VERIFIED`, `ADR-013`). 상세 요약은 [phases.md](../phases.md)를 참조하세요.

- **관련 스펙**: `.agent/specs/phase3_core_armory_and_parts_spec.md`, `.agent/architecture.md`, `.agent/invariants.md`
- **브랜치**: `fix/phase3a-armory-hardening`
- **완료일**: `2026-12-01`
- **상태**: **완료 (Archived)**

---

## 1. 목표 (Goal)
- `SuitArmoryGui` / `ArmoryWorkbenchSession` / `SuitArmoryService` 사이의 **DB 트랜잭션 ↔ Minecraft 인벤토리·GUI 세션 원자성 결함**(조립·예약 2TX 분리, GUI 종료×DB 커밋 경합, 재튜닝 후 접속 종료 유실/복제, 만석 시 바닥 드롭)을 구조적으로 제거한다.
- `ArmoryWorkbenchSession`(28 KB), `SuitArmoryGui`(27 KB), `SuitPartCatalog`(27 KB)의 책임을 분리하고, 데이터 주도(DB) vs 코드 주도 경계를 단일 상수(`SuitAssemblyContract`)로 명시한다.
- Flyway `V6` 마이그레이션(+ 명시적 롤백 SQL)으로 `suit_cores` `DESTROYED` 상태 제약, `suit_cores`↔`suits` 양방향 1:1 복합 FK 무결성, `armory_deliveries` 3단계 지급 보존 테이블을 도입하고, 6대 핵심 장애/경합 시나리오를 격리 PostgreSQL 통합 테스트로 검증한다.

---

## 2. 영향받는 불변조건 및 동시성 트리거 확인
- **관련 `INV-*` ID**: `INV-THR-001 ~ 003`, `INV-CONS-001`, `INV-CONS-004`, `INV-CONS-006`, `INV-CNC-002 ~ 005`, `INV-INST-004`, `INV-SPEC-IMMUTABLE`, `INV-CORE-ONCE`, `INV-PART-CONSERVATION`, `INV-COMBAT-HUD-SAFE`, `INV-DEATH-LOOT-ONCE`
- **Mandatory Concurrency Trigger 해당 여부**: `[x] 예`
  - `users.balance`(튜닝 수수료), `suit_cores`(1회 승격·양방향 FK), `suits`(단일 TX 조립·예약·사망 파괴), `armory_deliveries`(3단계 지급 전이)를 변경하므로 격리 PostgreSQL(`SUIT_TEST_DB_*`) 실제 경쟁·장애 주입 테스트가 필수다.

---

## 3. 수정 및 생성 파일

### 신규 생성
- `src/main/resources/db/migration/V6__harden_armory_integrity_and_deliveries.sql` — `suit_cores.destroyed_at` 및 엄격한 `DESTROYED` CHECK, `suit_cores`↔`suits` 상호 `DEFERRABLE INITIALLY DEFERRED` 복합 FK + `uq_suit_cores_assembled_suit_uuid`, `suits.assembly_idempotency_key`, `suit_part_definitions` 슬롯 범위 CHECK(전술 0~6 / SW 0~4), `armory_deliveries` 3단계 지급 테이블(`parent_delivery_id`, `idempotency_key` 포함)
- `src/main/resources/db/rollback/V6__rollback_harden_armory_integrity_and_deliveries.sql` — `V6` 명시적 롤백 SQL (`ADR-007`)
- `src/main/kotlin/prd/minecraft/suit/exosuit/WorkbenchEscrow.kt` — 명시적 상태 머신(`EDITING`, `COMMITTING`, `COMMITTED`, `ABORTED`), 에스크로 보관, `COMMITTING` 중 `onGuiRemoved()` 반환 차단, 멱등 드레인
- `src/main/kotlin/prd/minecraft/suit/exosuit/WorkbenchInventory.kt` — 투입/회수 검증, 자동 라우팅, 기존 슈트 가상 슬롯 해체, 인벤토리 검색·프리셋 자동 배치
- `src/main/kotlin/prd/minecraft/suit/exosuit/WorkbenchDetachAccounting.kt` — GUI/세션 비의존 순수 함수형 탈착 회수/소각 회계
- `src/main/kotlin/prd/minecraft/suit/exosuit/WorkbenchAssembler.kt` — 조립/재튜닝 검증, `commitId`(멱등키) 생성 및 `WorkbenchCommitPlan` 빌드
- `src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt` — `ServerSessionRuntime<S>` 기반 비동기 DB 커밋·세션 재검증·인벤토리 지급/잔여분 `armory_deliveries` 보존·롤백 오케스트레이션
- `src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryDeliveryModels.kt` — `ArmoryDeliveryPackageType`, `ArmoryDeliveryPayload`, `ArmoryDeliveryRecord`, `ArmoryDeliveryReservation`, `AssembledSuitReservation`
- `src/main/kotlin/prd/minecraft/suit/exosuit/SuitAssemblyContract.kt` — `SuitSlotLimits`(전술 최대 6 / SW 최대 4), `SuitAssemblyPolicy`, `SuitBehaviorRegistry`
- `src/main/kotlin/prd/minecraft/suit/exosuit/SuitPartDefinition.kt`, `SuitPartLoadout.kt` — `SuitPartCatalog.kt`에서 모델·JSON 코덱 분리
- `src/test/kotlin/prd/minecraft/suit/exosuit/WorkbenchSessionAndDetachTest.kt` — 순수 단위 테스트
- `src/test/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitAtomicityPostgresIntegrationTest.kt` — 6대 장애/경합 + `V6` DB 무결성 격리 PostgreSQL 통합 테스트

### 기존 수정
- `ArmoryWorkbenchSession.kt` (4개 컴포넌트 조합 슬림 파사드), `SuitArmoryGui.kt` (`ArmoryCommitCoordinator` 위임·`COMMITTING` 종료 반환 차단·`SuitSlotLimits` 통일)
- `SuitArmoryService.kt` (`assembleSuitFromCoreAndReserve`, `tuneExistingSuitWithDelivery`, `armory_deliveries` 예약/완료/부분분할/stale 조회·복구, 멱등키 상태 조회), `SuitService.kt` (`destroySuitOnDeath` 시 `suit_cores.destroyed_at` 기록), `SuitModels.kt` (`SuitCoreRecord.destroyedAt`)
- `SuitPartCatalog.kt`, `SuitPartRegistry.kt` (`loadFromDatabaseOrFallback`, 행 단위 장애 격리, `RegistryLoadSource`), `SuitAssemblyComposer.kt` (`SuitAssemblyPolicy`), `SuitCombatModeController.kt` & `SuitArmorySubcommand.kt` (`SuitSlotLimits` 통일)
- `SuitCommand.kt` (`/suit claim`·`/suit admin stale`에 `armory_deliveries` 통합), `StaleDeliveryMonitor.kt` (armory stale 감시), `Suit.kt` (3개 레지스트리 개별 `runCatching` 격리)

---

## 4. 단계별 구현 체크리스트
- [x] **Step 1 (`V6` 스키마·롤백 & `SuitService`)**: `V6` 마이그레이션/롤백 작성, `SuitCoreRecord.destroyedAt` 및 `SuitService.destroySuitOnDeath` `destroyed_at` 기록 반영.
- [x] **Step 2 (데이터 주도 경계 & 모델 분리)**: `SuitAssemblyContract`, `SuitPartDefinition`, `SuitPartLoadout` 분리, GUI/전투 HUD/명령어/DB 슬롯 상한 통일, `SuitPartRegistry.loadFromDatabaseOrFallback` 및 `Suit.kt` 부팅 장애 격리.
- [x] **Step 3 (워크벤치 책임 분리)**: `WorkbenchDetachAccounting`, `WorkbenchEscrow`, `WorkbenchInventory`, `WorkbenchAssembler` 분리 및 `ArmoryWorkbenchSession` 파사드화.
- [x] **Step 4 (단일 TX 커밋 & `ArmoryCommitCoordinator`)**: `assembleSuitFromCoreAndReserve`, `tuneExistingSuitWithDelivery`, `purchaseCoreAndReserve`, `armory_deliveries` CRUD/부분 분할/stale 복구, `ArmoryCommitCoordinator` 구현 및 `SuitArmoryGui`·`SuitCommand`·`StaleDeliveryMonitor` 연동 + `ADR-011/012` 방호력·반동·이중발동·중복UUID·안전구역 정합화.
- [x] **Step 5 (단위·통합·동시성 테스트)**: 아래 추적표의 전 항목 작성 및 격리 PostgreSQL(`SUIT_TEST_DB_*`) 전 스위트 실행(`18개 스위트 77/77 통과, 0 skipped`).
- [x] **Step 6 (문서 동기화)**: `.agent/memory/context.md`, `.agent/plans/roadmap.md`, `.agent/memory/decisions.md`(`ADR-013`), `.agent/invariants.md`, `.agent/history/phases.md` 갱신.

---

## 5. 요구사항 / INV ID → 구현 경계 → 테스트 추적표

| 요구사항 / INV ID | 구현 함수 / SQL 경계 | 검증 테스트 |
|---|---|---|
| **REQ-HARD-01** / `INV-CORE-ONCE`, `INV-PART-CONSERVATION`, `INV-CNC-003` | `assembleSuitFromCoreAndReserve`, `ArmoryCommitCoordinator`, `WorkbenchEscrow` | ① DB 조립 성공 후 지급 예약/전달 장애 주입 시 에스크로 미반환 & 슈트 `AVAILABLE` 보존 |
| **REQ-HARD-02** / `INV-THR-002 ~ 003`, `INV-PART-CONSERVATION`, `INV-CNC-003` | `tuneExistingSuitWithDelivery`, `armory_deliveries`, `ServerSessionGuard.runWithSessionCheck` | ② DB 튜닝 성공 후 플레이어 접속 종료 시 인벤토리 미변경·복제 0·`armory_deliveries` `AVAILABLE` 후 재접속 `/suit claim` 1회 수령 |
| **REQ-HARD-03** / `INV-PART-CONSERVATION`, `INV-THR-002` | `WorkbenchEscrow.onGuiRemoved`, `ArmoryCommitCoordinator` | ③ Latch 동기화로 GUI 종료와 DB 커밋 동시 발생 (성공 시 에스크로 0회 반환 / 롤백 시 확정 후 1회 반환) |
| **REQ-HARD-04** / `INV-INST-004`, `INV-PART-CONSERVATION`, `INV-CONS-006` | `ArmoryCommitCoordinator`, `finishArmoryDelivery`(`parent_delivery_id`), `InventoryDelivery` | ④ 36칸 인벤토리 만석·부분 여유 상태에서 부품·갑옷·슈트 회수 시 잔여분 `armory_deliveries` 보존 |
| **REQ-HARD-05** / `INV-CORE-ONCE`, `INV-CNC-003` | `suit_cores` `FOR UPDATE`, `uq_suits_core_uuid`, `V6` 양방향 복합 FK | ⑤ 동일 `core_uuid` 중복 코어 아이템으로 동시 조립 시 정확히 1개 세션만 커밋 |
| **REQ-HARD-06** / `INV-THR-001` | `SuitPartRegistry.loadFromDatabaseOrFallback`, `Suit.kt` | ⑥ DB 레지스트리 로딩 실패·손상 행 존재 시 기본 카탈로그 폴백(`DEFAULT_FALLBACK`)으로 정상 동작 |
| **REQ-HARD-07** / `INV-CORE-ONCE`, `INV-DEATH-LOOT-ONCE`, `INV-CONS-004` | `V6` `chk_suit_cores_lifecycle_consistency`, 상호 `DEFERRABLE` 복합 FK, 슬롯 CHECK | `DESTROYED` 불법 조합·양방향 UUID 불일치·슬롯 상한 초과 SQL 거부 검증 |
| **REQ-HARD-08** / `INV-COMBAT-HUD-SAFE`, `INV-SPEC-IMMUTABLE` | `WorkbenchDetachAccounting`, `SuitAssemblyContract`, `SuitCombatModeController` | GUI 없이 `WorkbenchDetachAccounting` 단독 테스트 + DB 전술 4~6칸 설정 End-to-End 무수정 일치 |

---

## 6. 검증 계획 (Definition of Done)
- [x] 격리 PostgreSQL(`SUIT_TEST_DB_*`) 전체 테스트·빌드 통과 (`18개 스위트 77/77, 0 skipped`)
- [x] `V6` 마이그레이션 → 롤백 SQL → 재마이그레이션 검증
- [x] `git diff --check` 통과
