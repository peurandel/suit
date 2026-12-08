# Feature Spec: <기능 이름>

- **상태**: Draft | Review | Approved | Implemented
- **작성일**: YYYY-MM-DD
- **관련 로드맵 Phase**: Phase X

## 1. 목적 및 범위 (Scope)
- 이 기능이 해결하려는 문제와 포함되는 범위를 간결히 적습니다.
- **비범위 (Out of Scope)**: 이번 작업에서 의도적으로 제외하는 항목을 명시합니다.

## 2. 기능 요구사항 (Functional Requirements)
- [ ] REQ-001: ...
- [ ] REQ-002: ...

## 3. 아키텍처·동시성·복구 경계
- **스레드 경계**: 서버 스레드 vs `SuitCoreRuntime.ioScope`
- **DB 트랜잭션 / 잠금 경계**: 대상 테이블, `FOR UPDATE` 순서, 조건부 UPDATE
- **장애·재시작 복구**: 실패 시 롤백 또는 정산 보존 전략

## 4. 영향받는 불변조건 및 추적표 (Traceability)

> 경제·인벤토리·주문·정산과 관련된 경우 `.agent/invariants.md`의 `INV-*` ID를 반드시 기재합니다.

| Requirement / INV ID | 구현 함수 / 컴포넌트 | Exposed / SQL 경계 | 검증 테스트 |
|---|---|---|---|
| REQ-001 / INV-... | `Class.method` | `Table FOR UPDATE` | `` `INV-... scenario` `` |

## 5. UX / 명령어 / GUI (해당 시)
- 명령어 문법, 권한, 에러 메시지, sgui 화면 구성

## 6. 스키마 변경 및 롤백 계획 (해당 시)
- 신규 테이블/컬럼/제약, 기존 데이터 마이그레이션 절차, 롤백 방법

