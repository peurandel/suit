# Implementation Plan: Phase 3A 전면 재설계 (`3A-1` 물리 무기고·전투 모드·사망 드롭 → `3A-2` 4대 전개 모드·나노입자·비전투 유틸 모듈)

- **관련 스펙**: `.agent/specs/phase3_core_armory_and_parts_spec.md`
- **관련 ADR**: `ADR-011`, `ADR-012` (`.agent/memory/decisions.md`)
- **브랜치**: `feature/phase3-core-armory-and-parts` (`Phase 3A-1` 커밋 완료) / `feature/docs-master-vision-v3` (문서 동기화)
- **작성일**: 2026-11-29 (`2026-12-01` `ADR-012` 반영)
- **현재 상태**: `Phase 3A-1` 구현·커밋 및 격리 PostgreSQL 검증 완료 (`64/64` 통과) — `Phase 3A-2` 착수 대기

---

## 1. 목표 (Goal)
- 기존 미커밋 Phase 3A v1 초안(무료 버튼 순환 조립·하드코딩 카탈로그·명령어 사격)을 2년 전 `Customizable-IronMan-DataPack` 원형 철학과 서버 경제 순환에 맞게 재설계한다.
- **`Phase 3A-1`**에서 완전 데이터 주도 부품·코어 레지스트리, 실물 코어·부품·4부위 갑옷 투입형 Polymer 무기고 설비 블록, 탈부착·봉인·튜닝 수수료, `웅크리기+F` 전투 모드 가상 핫바 우클릭, 사망 시 코어 영구 파괴 + 갑옷/부품 1회 드롭을 완성한다.
- **`Phase 3A-2`**에서 나노 코어 전용 제3 자원 나노입자(내구도 다이얼·환수·카트리지), 4대 전개 모드(`NANO_DEPLOY`, `ARMOR_STAND_DOCK`, `ARMORY_GANTRY`, `REMOTE_PARTS_SUMMON`), 그리고 `ADR-012`에 따른 **다목적 비전투 유틸리티 슈트 모듈 기초**(채굴·건축·공병)를 완성한다.

---

## 2. 영향받는 불변조건 및 동시성 트리거 확인
- **관련 `INV-*` ID**:
  - 기존: `INV-THR-001 ~ 003`, `INV-CONS-001`, `INV-CONS-004`, `INV-CNC-002 ~ 005`, `INV-SPEC-IMMUTABLE`, `INV-CIPHER-KEY`, `INV-CORE-ONCE`
  - 신규 (Phase 3A 재설계): `INV-PART-CONSERVATION`, `INV-COMBAT-HUD-SAFE`, `INV-DEATH-LOOT-ONCE`
- **Mandatory Concurrency Trigger 해당 여부**: `[x] 예`
  - `users.balance`(코어 구매·무기고 튜닝 수수료 차감), `suit_cores`(`core_uuid` 1회 승격), `suits`(조립/튜닝/봉인/3단계 지급/확정 사망 `ACTIVE -> DESTROYED`) 상태 전이를 변경하므로 격리 PostgreSQL(`SUIT_TEST_DB_*`) 동시성 통합 테스트가 필수다.

---

## 3. 단계별 구현 체크리스트

### Phase 3A-1: 물리 무기고 워크벤치 · 데이터 주도 부품 · 전투 모드 · 사망 드롭 (완료)
- [x] Step 1 (`V5` 스키마 및 롤백 재설계): `V5__create_suit_cores_and_armory.sql`과 `V5__rollback_suit_cores_and_armory.sql`을 `suit_part_definitions`, 거래 가능 물리 `suit_cores`, `suits` 스냅샷 컬럼(`baked_spec_json`, `loadout_json`, `armor_snapshot_json`, `sealed`, `tuning_count`, `deployment_mode`), `suit_events`(`ASSEMBLED`, `TUNED`, `SEALED`), `system_parameters` 시드로 개편한다.
- [x] Step 2 (완전 데이터 주도 부품·코어 레지스트리 & 빈티지 아이템): `SuitPartRegistry`(DB 로드 + `AtomicReference` 무잠금 스냅샷 + 개정/단종 관리)를 구현하고, `SuitPartCatalog` / `SuitWeaponController` 하드코딩 스펙을 제거해 `behavior_key` 실행기만 남긴다. 물리 코어 아이템(`SuitCoreItem`)과 `SuitPartItem` NBT에 발급 시점 스펙을 박제한다.
- [x] Step 3 (4부위 실물 갑옷 제약·가변 슬롯 합성기 & DB 서비스): `ArmorConstraint` 검증기, 코어별 전술/소프트웨어 가변 슬롯 합성기(`SuitAssemblyComposer`), `SuitArmoryService`(물리 코어 조립, `MUTABLE` 튜닝 수수료 차감 + `TUNED` 이벤트, `SEALED` 변경 차단, 스냅샷 완전 저장)를 구현한다. `SuitCommand.buildCarrierStackForReservation`의 재계산 경로를 제거해 DB 박제 스냅샷에서 캐리어를 복원한다.
- [x] Step 4 (Polymer 무기고 설비 블록 & 개인별 트랜잭션 `sgui` 워크벤치): `ArmoryStationBlock`(Polymer 서버사이드 블록)과 개인별 트랜잭션 `SuitArmoryGui`/`ArmoryWorkbenchSession`(코어/슈트 투입, 4부위 갑옷 투입/회수, 기능·전술·소프트웨어 물리 부품 투입/회수, 프리셋 보유 부품 체크리스트+자동 배치, GUI 종료/오류 시 미적용 부품 100% 반환)를 구현한다. `/suit armory` 명령어를 OP 전용으로 전환한다.
- [x] Step 5 (`웅크리기 + F` 전투 모드 가상 핫바 우클릭): `SuitCombatModeController` & `ServerGamePacketListenerCombatMixin`(Swap Hands 패킷 인터셉트, Zero-Inventory-Mutation 가상 핫바 오버레이, 우클릭 포구/전술/해제 발동, 인벤토리 오픈·사망·로그아웃 시 즉시 동기화 복원)을 구현하고 `SuitWeaponController`와 연동한다.
- [x] Step 6 (확정 사망 코어 영구 파괴 + 갑옷/부품 1회 드롭): `SuitDeathListener` / `ServerPlayerDeathMixin`을 개편해 확정 사망 시 코어(`suit_uuid` + `suit_cores`)만 영구 파괴하고 4부위 실물 갑옷 및 `RECOVERABLE` 기능 부품을 이중 드롭 없이 정확히 1회 드롭하도록 구현한다.
- [x] Step 7 (`Phase 3A-1` 단위·동시성 통합 테스트): `INV-CORE-ONCE`, `INV-SPEC-IMMUTABLE`, `INV-PART-CONSERVATION`, `INV-COMBAT-HUD-SAFE`, `INV-DEATH-LOOT-ONCE`, `INV-CNC-002 ~ 005`, `INV-THR-001 ~ 003` 검증 테스트를 작성하고 격리 PostgreSQL(`SUIT_TEST_DB_*`)에서 전 스위트 통과(`64/64`, `0 skipped`)를 확인한다.

### Phase 3A-2: 나노입자 제3 자원, 4대 전개 모드 & 비전투 유틸 모듈 기초
- [ ] Step 8 (나노입자 자원 & 바자 카트리지): 나노 코어 전용 `nano / max_nano` 런타임 상태·HUD·지연 보충·바자 나노 카트리지 충전 아이템 및 무기고 부위별 내구도↔나노 비용 다이얼(`armorcost`)을 구현한다.
- [ ] Step 9 (`NANO_DEPLOY` & `ARMORY_GANTRY`): 단일 나노 코어 우클릭 4부위 순차 전개 및 해제 시 잔여 내구도 나노 환수 로직과, `ARMORY_GANTRY` 구형 코어의 무기고 설비 전용 착탈 제약을 구현한다.
- [ ] Step 10 (`ARMOR_STAND_DOCK` 월드 거치 & 노획): 전투 모드 9번(도킹)으로 4부위 갑옷을 입은 아머스탠드 거치·재착용·청크 영속성, 암호키 연동 접근 제어, 안전구역 밖 타인 파괴 시 암호 잠긴 캐리어 드롭(길드 복호화 연동)을 구현한다.
- [ ] Step 11 (`REMOTE_PARTS_SUMMON` Mk.42 원격 호출): 흉갑 코어 호출 시 4마리 아머스탠드/Display 파츠가 날아와 순차 착장되는 연출·충돌/중단 안전 복구를 구현한다.
- [ ] Step 12 (다목적 비전투 유틸 모듈 기초 — `REQ-3A2-006`, `ADR-012`): 채굴(광산 레이저·광맥 스캐너), 건축(정밀 호버·도달 보조), 공병(수리 빔) `behavior_key` 실행기와 마이그레이션/카탈로그 시드를 추가하고 가상 핫바 및 안전구역 보호 경계와 연동한다.
- [ ] Step 13 (`Phase 3A-2` 단위·통합 테스트 및 최종 검증): 나노입자 보존·환수, 4대 전개 모드 상태 전이, 아머스탠드 도킹 동시 클릭·노획·암호키 차단, 비전투 유틸 모듈 경계 테스트를 추가하고 전체 테스트·빌드·diff 검사를 통과시킨다.

---

## 4. 검증 계획 (Definition of Done)
- [x] `Phase 3A-1` 단위·격리 DB(`SUIT_TEST_DB_*`) 동시성 통합 테스트, 빌드, `git diff --check` 통과 (`16개 스위트 64/64`, `0 skipped`)
- [ ] `Phase 3A-2` 단위·격리 DB(`SUIT_TEST_DB_*`) 동시성 통합 테스트, 빌드, `git diff --check` 통과

---

## 5. 작업 후 문서 동기화
- [x] `Phase 3A-1` 완료 및 `ADR-012` 마스터 비전 문서 동기화 (`context.md`, `roadmap.md`, `invariants.md`, `decisions.md`)
- [ ] `Phase 3A-2` 완료 시 `context.md`, `roadmap.md`, `invariants.md` 및 상위 설계서 최종 검증 동기화
