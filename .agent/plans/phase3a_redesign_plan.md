# Implementation Plan: Phase 3A-2 나노입자 · 4대 전개 모드 · 비전투 유틸 모듈 기초

- **관련 스펙**: `.agent/specs/phase3_core_armory_and_parts_spec.md`
- **관련 ADR**: `ADR-011`, `ADR-012` (`.agent/memory/decisions.md`)
- **선행 단계**:
  - `Phase 3A-1` (물리 무기고·데이터 주도 부품·전투 모드·사망 드롭): **완료** (`b345286`, `64/64` 통과)
  - `Phase 3A-1.5` (무기고 원자성 하드닝 · `V6` · `ADR-011/012` 정합화): **완료** (`81/81` 통과, `ADR-013` — [phase3a_hardening_plan.md](../history/plans/phase3a_hardening_plan.md))
  - `Phase 3P Stage 0 ~ 2` (5모듈 DAG · `:social` · `:zone-protection`) + `2026-12-03` 전수 감사 57/57 하드닝: **완료** (PR #4 `152/152` → PR #10 `185/185`, `36/36 INV-* VERIFIED`) / `Stage 3 (:combat-ballistics)` 선행 예정
- **상태**: **`M4-1` 도메인·DB 완결 (Display 연출은 `ADR-020`에 따라 전역 후 CBT 유예)**

---

## 1. 목표 (Goal)
- 나노 코어 전용 제3 자원 **나노입자**(부위별 내구도↔나노 다이얼, 해제 시 잔여 내구도 환수, 바자 카트리지)를 구현한다.
- 4대 전개 모드(`NANO_DEPLOY`, `ARMOR_STAND_DOCK`, `ARMORY_GANTRY`, `REMOTE_PARTS_SUMMON`)를 완성한다.
- `ADR-012`에 따른 **다목적 비전투 유틸리티 슈트 모듈 기초**(채굴·건축·공병 `behavior_key`)를 추가해 슈트 축을 완결한다.

---

## 2. 영향받는 불변조건 및 동시성 트리거 확인
- **관련 `INV-*` ID**: `INV-THR-001 ~ 003`, `INV-SPEC-IMMUTABLE`, `INV-CIPHER-KEY`, `INV-PART-CONSERVATION`, `INV-COMBAT-HUD-SAFE`, `INV-DEATH-LOOT-ONCE`
- **Mandatory Concurrency Trigger 해당 여부**: `[x] 예`
  - 아머스탠드 도킹 동시 클릭·노획 및 나노 카트리지/전개 상태 전이 경합 테스트가 필요하다.

---

## 3. 단계별 구현 체크리스트 (`Phase 3A-2`)
- [ ] **Step 1 (나노입자 자원 & 바자 카트리지)**: 나노 코어 전용 `nano / max_nano` 런타임 상태·HUD·지연 보충·바자 나노 카트리지 충전 아이템 및 무기고 부위별 내구도↔나노 비용 다이얼(`armorcost`) 구현.
- [ ] **Step 2 (`NANO_DEPLOY` & `ARMORY_GANTRY`)**: 단일 나노 코어 우클릭 4부위 순차 전개 및 해제 시 잔여 내구도 나노 환수 로직과, `ARMORY_GANTRY` 구형 코어의 무기고 설비 전용 착탈 제약 구현.
- [ ] **Step 3 (`ARMOR_STAND_DOCK` 월드 거치 & 노획)**: 전투 모드 9번(도킹)으로 4부위 갑옷을 입은 아머스탠드 거치·재착용·청크 영속성, 암호키 연동 접근 제어, 안전구역 밖 타인 파괴 시 암호 잠긴 캐리어 드롭(길드 복호화 연동) 구현.
- [ ] **Step 4 (`REMOTE_PARTS_SUMMON` Mk.42 원격 호출)**: 흉갑 코어 호출 시 4마리 아머스탠드/Display 파츠 비행 착장 연출 및 충돌/중단 안전 복구 구현.
- [ ] **Step 5 (다목적 비전투 유틸 모듈 기초 — `REQ-3A2-006`, `ADR-012`)**: 채굴(광산 레이저·광맥 스캐너), 건축(정밀 호버·도달 보조), 공병(수리 빔) `behavior_key` 실행기와 마이그레이션/카탈로그 시드 추가 및 가상 핫바·안전구역 보호 경계 연동.
- [ ] **Step 6 (`Phase 3A-2` 단위·통합 테스트 및 최종 검증)**: 나노입자 보존·환수, 4대 전개 모드 상태 전이, 아머스탠드 도킹 동시 클릭·노획·암호키 차단, 비전투 유틸 모듈 경계 테스트 작성 및 전체 테스트·빌드·diff 검사 통과.

---

## 4. 검증 및 문서 동기화 (Definition of Done)
- [ ] 단위·격리 DB(`SUIT_TEST_DB_*`) 동시성 통합 테스트, `./gradlew build`, `git diff --check` 통과 (`0 skipped`)
- [ ] 완료 시 `.agent/history/phases.md` 기록 및 `.agent/memory/context.md`, `.agent/plans/roadmap.md`, `.agent/invariants.md` 갱신
