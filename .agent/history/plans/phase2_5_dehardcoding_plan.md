# [ARCHIVED] Implementation Plan: Phase 2.5 데이터 주도 기반 개편 (하드코딩 제거·캐리어 `suit` 모델·암호화 키 기반)

> **[완료·보관 — COMPLETED]** 전 항목 구현 및 검증 완료(`48/48` 통과). 요약 이력은 [phases.md](../phases.md)를 참조하세요.

- **관련 스펙**: `.agent/specs/phase2_5_data_driven_and_cipher_spec.md`
- **브랜치**: `feature/phase2-5-data-driven-foundation`
- **작성일**: 2026-11-27

## 1. 목표 (Goal)
- `command/` 패키지는 일체 수정하지 않은 상태에서, 하드코딩된 슈트 스펙·차원 대기 상수·바자 수수료/보관료율·모선 안전구역·모니터 주기를 PostgreSQL + 무잠금 인메모리 스냅샷 기반의 데이터 주도 구조로 전환한다.
- 슈트 실체 데이터(발급 시점 고정 스펙, 상태, `encryption_uuid` 암호화/복호화 진행도)를 아이템/착용 개체의 `CUSTOM_DATA["suit"]`로 이관하고 착용 중인 개체만 연산하도록 개편한다.

## 2. 영향받는 불변조건 및 동시성 트리거 확인
- **관련 `INV-*` ID**: `INV-THR-001 ~ 003`, `INV-CONS-001`, `INV-CONS-004`, `INV-CONS-005`, `INV-CNC-001 ~ 005`
- **Mandatory Concurrency Trigger 해당 여부**: [x] 예
  - `BazaarCoordinator` / `BazaarService`가 동적 `system_parameters` 스냅샷을 읽어 `trade_tax`·`storage_fee`를 계산하므로 체결·세율 변경 경쟁 동시성 테스트를 포함한다.
- **명시적 작업 경계 (`command/` 동결)**:
  - **`src/main/kotlin/prd/minecraft/suit/command/` 하위 파일은 본 Phase 2.5 작업에서 수정하지 않는다.** (기존 `/suit`, `/bazaar` 명령어는 새 코어 기본값/동적 스냅샷을 통해 호환 유지)

## 3. 단계별 구현 체크리스트
- [x] Step 1: Flyway `V4__create_blueprints_and_system_parameters.sql` 및 롤백 SQL 작성 (`suit_blueprints`, `system_parameters`, `parameter_audit_log`, 초기 시드 데이터)
- [x] Step 2: `DynamicParameterRegistry` 구현 (`AtomicReference` 스냅샷 + 범위 검증 + 감사 로그) 및 `BazaarCoordinator`, `MothershipSafezone`, `StaleDeliveryMonitor`, `ImpulseThrusterPhysics`의 하드코딩 상수 제거 (차원별 대기 상수 분리 및 미등록 차원 진공 기본값 포함)
- [x] Step 3: `SuitBlueprintRegistry` + `SBP1:` 인코딩/디코딩 코덱, 캐리어 `CUSTOM_DATA["suit"]` 직렬화 코덱(`SuitCarrierCodec`), 범용 Polymer 슈트 아이템(`ExosuitCarrierItem` + `StandardSuitMk1Item` 호환 래퍼) & `CipherKeyItem` (`encryption_uuid`) 구현
- [x] Step 4: `SuitFlightController`를 착용 슬롯 `suit` 데이터 기반·무상주(미착용 메모리 비적재)·이산 상태 전이 NBT 기록·키 아이템 소지 검증 구조로 리팩토링 (`command/` 파일 무수정 유지)
- [x] Step 5: 단위 및 PostgreSQL 통합 테스트 작성 (`INV-*` 명명 규칙 준수 — 설계도 인코딩/스냅샷 불변성, 동적 세율/안전구역/대기상수 즉시 반영, 암호화 키 일치 검증, 동시 세율·보관료 변경 중 바자 체결 정합성)

## 4. 검증 계획 (Definition of Done)
- [x] 단위 테스트 실행 (`./gradlew test`)
- [x] 전체 빌드 확인 (`./gradlew build`)
- [x] 격리 DB(`SUIT_TEST_DB_*`) 동시성 통합 테스트 실행 (`13개 스위트 48/48 통과`, `skipped=0` 확인)
- [x] `git diff --check` 통과 및 `command/` 무수정 확인

## 5. 작업 후 문서 동기화
- [x] `.agent/memory/context.md` 갱신
- [x] `.agent/plans/roadmap.md` 갱신
- [x] `.agent/invariants.md` 추적표 갱신
- [x] `.agent/memory/decisions.md` ADR 추가 (`ADR-010`: 캐리어 `suit` 데이터 자기완결성, 빈티지 스펙 고정, 동적 변수 엔진, 암호화 키)
