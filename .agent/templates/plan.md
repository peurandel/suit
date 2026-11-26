# Implementation Plan: <작업 이름>

- **관련 스펙**: `.agent/specs/<spec-file>.md`
- **브랜치**: `feature/<topic>` 또는 `fix/<topic>`
- **작성일**: YYYY-MM-DD

## 1. 목표 (Goal)
- 완료 시 달성되는 구체적 결과 1~2문장

## 2. 영향받는 불변조건 및 동시성 트리거 확인
- **관련 `INV-*` ID**: (예: `INV-CNC-001`, `INV-CONS-004`)
- **Mandatory Concurrency Trigger 해당 여부**: [ ] 예 / [ ] 아니오
  - (`Users.balance`, `BazaarOrders`, `BazaarSettlements`, BUY/SELL Escrow 변경 시 필수)

## 3. 단계별 구현 체크리스트
- [ ] Step 1: ...
- [ ] Step 2: ...
- [ ] Step 3: 단위 및 동시성 통합 테스트 작성 (`INV-*` ID 명명 규칙 준수)

## 4. 검증 계획 (Definition of Done)
- [ ] 단위 테스트 실행 (`./gradlew test`)
- [ ] 전체 빌드 확인 (`./gradlew build`)
- [ ] 격리 DB(`SUIT_TEST_DB_*`) 동시성 통합 테스트 실행 (미실행 시 **미검증** 명시 및 후속 태스크 기록)
- [ ] `git diff --check` 통과

## 5. 작업 후 문서 동기화
- [ ] `.agent/memory/context.md` 갱신
- [ ] `.agent/plans/roadmap.md` 갱신
- [ ] `.agent/invariants.md` 추적표 갱신 (해당 시)
- [ ] `.agent/memory/decisions.md` ADR 추가 (해당 시)

