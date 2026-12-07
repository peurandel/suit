# Implementation Plan: Phase 3A-2 나노입자 · 4대 전개 모드 · 비전투 유틸 모듈 기초

- **관련 스펙**: `.agent/specs/phase3_core_armory_and_parts_spec.md`
- **관련 ADR**: `ADR-011`, `ADR-012` (`.agent/memory/decisions.md`)
- **선행 단계**:
  - `Phase 3A-1` (물리 무기고·데이터 주도 부품·전투 모드·사망 드롭): **완료** (`b345286`, `64/64` 통과)
  - `Phase 3A-1.5` (무기고 원자성 하드닝 · `exosuit V3`[구 `V6`] · `ADR-011/012` 정합화): **완료** (`81/81` 통과, `ADR-013` — [phase3a_hardening_plan.md](../history/plans/phase3a_hardening_plan.md))
  - `Phase 3P` / `M3 ~ M5-3` & 후속 PR: **완료** (`develop` @ `3400638` — 독립 `flyway_history_exosuit` **`V1~V5`**, PR #26 `activeSlots[0..7]`·`SLB1:` 개인 18칸 청사진, PR #29 영구 `ArmoryStationBlockEntity`, PR #30 `/suitdev suit armory`·`/ops suit`)
- **상태 (`develop` @ `3400638`)**: **순수 엔진·DB(`exosuit V4`)·유틸 4종·`ARMORY_GANTRY` 가드 완료 / 일부 월드·UI 배선 대기** *(Display 비행 연출은 `ADR-020`에 따라 전역 후 CBT 유예)*

---

## 1. 목표 (Goal)
- 나노 코어 전용 제3 자원 **나노입자**(부위별 내구도↔나노 다이얼, 해제 시 잔여 내구도 환수, 바자 카트리지)를 구현한다.
- 4대 전개 모드(`NANO_DEPLOY`, `ARMOR_STAND_DOCK`, `ARMORY_GANTRY`, `REMOTE_PARTS_SUMMON`)를 완성한다.
- `ADR-012`에 따른 **다목적 비전투 유틸리티 슈트 모듈 기초**(채굴·건축·공병 `behavior_key`)를 추가해 슈트 축을 완결한다.

---

## 2. 영향받는 불변조건 및 동시성 트리거 확인
- **관련 `INV-*` ID**: `INV-THR-001 ~ 003`, `INV-SPEC-IMMUTABLE`, `INV-CIPHER-KEY`, `INV-PART-CONSERVATION`, `INV-COMBAT-HUD-SAFE`, `INV-DEATH-LOOT-ONCE`, `INV-NANO-001`
- **Mandatory Concurrency Trigger 해당 여부**: `[x] 예`
  - 아머스탠드 도킹 동시 클릭·노획 및 나노 카트리지/전개 상태 전이 경합 테스트가 필요하다.

---

## 3. 단계별 구현 체크리스트 (`Phase 3A-2`)
- [ ] **Step 1 (나노입자 자원 & 바자 카트리지 — *부분 완료: 순수 엔진·테스트 완료 / 카트리지·UI 미배선*)**: `SuitNanoparticleEngine`(`ArmorDurabilityDial` 10~100, `DURABILITY_PER_NANO=6`) 순수 로직 및 `INV-NANO-001` 테스트 완료. 잔여: `adjustDial`(무기고 `-10/+10` 다이얼)·`fieldRepairPiece`·`rechargeFromCartridge` 월드/UI 배선 및 전용 나노 카트리지 Polymer 아이템(`SuitItems.kt` 미등록).
- [ ] **Step 2 (`NANO_DEPLOY` & `ARMORY_GANTRY` — *부분 완료: `ARMORY_GANTRY` 배선 완료 / `NANO_DEPLOY` 일부 대기*)**: `ARMORY_GANTRY` 착탈 제약은 `SuitDeploymentController.checkEquipOrUnequipForPlayer`가 `ArmorSlotCipherMixin`·`EquippableSwapMixin`·`SuitCombatModeController`에 배선 완료. `NANO_DEPLOY`는 `retractNanoArmor`만 `SuitCombatModeController.kt:355`에 배선(`remainingDurabilityRatios`는 `1.0` 하드코딩)됐으며, `deployNanoArmor` 우클릭 전개 및 실 내구도 비율 전달은 대기.
- [ ] **Step 3 (`ARMOR_STAND_DOCK` 월드 거치 & 노획 — *부분 완료: DB·동시성 완료 / 월드 리스너 대기*)**: `SuitDockService` + `exosuit V4` `suit_docked_stands`(부분 유니크 인덱스) PostgreSQL SSOT 및 동시성 테스트 완료. 잔여: 실제 월드 아머스탠드 스폰·우클릭 회수/파괴 노획 리스너 배선.
- [ ] **Step 4 (`REMOTE_PARTS_SUMMON` Mk.42 원격 호출 — *부분 완료: 상태 머신 완료 / 연출 `ADR-020` 유예*)**: `SuitDeploymentController` 상태 머신 완료. 4마리 Display/아머스탠드 파츠 비행 착장 연출은 `ADR-020`에 따라 전역 후 CBT로 유예.
- [x] **Step 5 (다목적 비전투 유틸 모듈 기초 — `REQ-3A2-006`, `ADR-012`)**: `exosuit V4` 시드 4종(`muzzle_mining_laser`, `tac_ore_scanner`, `tac_precision_hover`, `tac_repair_beam`) 및 `SuitUtilityController` → `SuitWeaponController`·가상 핫바(`activeSlots[0..7]`)·구역 보호 연동 완료.
- [x] **Step 6 (`Phase 3A-2` 도메인 단위·동시성 통합 테스트)**: 나노입자 보존·환수(`INV-NANO-001`), 4대 전개 모드 상태 전이, `SuitDockService` PostgreSQL 동시성 경합(`SuitDockPostgresConcurrencyIntegrationTest`), 비전투 유틸 모듈 경계 테스트 반영 완료 *(월드 아머스탠드·나노 전개/카트리지 배선 완료 시 회귀 테스트 추가 예정)*.

---

## 4. 검증 및 문서 동기화 (Definition of Done)
- [ ] 잔여 월드 배선(Step 1~3 나노 전개/다이얼/카트리지, `SuitDockService` 아머스탠드 리스너) 완료 후 `./gradlew test build` 및 `git diff --check` 재검증 (`0 skipped`)
- [x] 도메인·DB(`exosuit V4`) 및 후속 PR #26/`V5`·PR #29·PR #30 기준선 문서 동기화 (`develop` @ `3400638`)
