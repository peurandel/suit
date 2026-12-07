# Feature Spec: Pre-Phase 3 Hardening (운영 DB 가드 & 스레드·세션 불변조건 자동 검증)

- **상태**: Implemented
- **작성일**: 2026-11-27
- **관련 로드맵 Phase**: Pre-Phase 3 Hardening (`feature/pre-phase3-hardening`)

> [!NOTE] 구현 기준선 안내 (`develop` @ `3400638`)
> 본 문서는 Pre-Phase 3 하드닝 역사적 스펙 원문입니다. 현재 코드베이스(`ADR-017`, 14모듈 DAG)에서는 `Suit.kt`(`Suit.ioScope`) → `SuitCoreRuntime`(`SuitCoreRuntime.ioScope`), `PlayerJoinListener` → `CorePlayerJoinListener`, 단일 Flyway `V1~V3` → 독립 14도메인 Flyway(31 마이그레이션 + 31 롤백)로 이관되었으며, 전체 불변조건 추적은 `.agent/invariants.md`를 참조합니다.

## 1. 목적 및 범위 (Scope)
- 초기 감사(`2026-09-06-bazaar-rules-vs-code.md`)에 남아 있던 **`A-05` (운영 DB 기본 URL/User 폴백 방지 및 비밀정보 마스킹 로그)** 를 해결한다.
- `.agent/invariants.md`에서 정적 확인(`PARTIAL`) 상태였던 **`INV-THR-002`(서버 스레드 전용 상태 변경)** 와 **`INV-THR-003`(비동기 지급 시 동일 플레이어 세션 재검증)**, 그리고 **`INV-THR-001`(서버 스레드 DB I/O 차단)** 에 대해 런타임 가드(`ServerSessionGuard`)와 자동화 단위/PostgreSQL 통합 테스트를 구축해 23/23 `INV-*`를 모두 `VERIFIED`로 전환한다.
- **비범위 (Out of Scope)**: Phase 3 신규 게임플레이(슈트 5파츠 풀세트, 공장 AI, 길드 함선), DB 스키마 버전 변경(V3 유지).

## 2. 기능 요구사항 (Functional Requirements)
- [x] REQ-HARD-001 (`Audit A-05`): `SuitEnvironmentMode` (`DEV` / `PROD`, `SUIT_ENV` 또는 `SUIT_PROFILE` 참조)를 도입하여 `PROD` 모드에서 `SUIT_DB_URL`, `SUIT_DB_USER`, `SUIT_DB_PASSWORD` 미설정 시 개발용 기본값 폴백 없이 즉시 실패하고, 미지원 프로필 문자열도 즉시 거부하며, 시작 로그에 `redactJdbcUrl`로 마스킹된 URL·모드·사용자만 출력한다.
- [x] REQ-HARD-002 (`INV-THR-001 ~ 003`): `ServerSessionGuard`를 통해 바인딩된 서버 스레드에서의 동기 DB 쿼리 호출을 즉시 차단하고(`DatabaseHandle.dbQuery`), 서버 스레드 진입 및 동일 세션 참조 동일성(`===`) 검증 경로를 단일 가드 API로 통합하며 단위·PostgreSQL 통합 테스트로 검증한다.

## 3. 아키텍처·동시성·복구 경계
- **스레드 경계**:
  - `Suit.kt`가 `SERVER_STARTED`에서 서버 스레드를 `ServerSessionGuard.bindServerThread`로 바인딩하고 `SERVER_STOPPING`에서 `clearServerThread()`로 해제한다.
  - `DatabaseHandle.dbQuery`는 `Dispatchers.IO` 진입 전 `ServerSessionGuard.checkNotOnBoundServerThread`를 호출해 서버 스레드 직접 DB 실행을 차단한다 (`INV-THR-001`).
  - `BazaarCoordinator`, `PlayerJoinListener`, `SuitCommand`의 비동기 후속 처리는 `ServerSessionGuard.runOnValidatedSession` / `runWithSessionCheck`를 통해 서버 스레드 실행 및 활성 세션 객체 동일성(`===`)을 강제한다 (`INV-THR-002`, `INV-THR-003`).
- **DB 트랜잭션 / 잠금 경계**:
  - 기존 `BazaarService` 및 `SuitService`의 `FOR UPDATE` 행 잠금과 `CHECK` 제약을 그대로 유지한다.
- **장애·재시작 복구**:
  - 비동기 지급 직전 플레이어가 재접속해 동일 UUID의 새 세션 객체로 교체되면 `ServerSessionGuard.runWithSessionCheck`가 기존 세션 인벤토리 삽입을 차단(`0`개)하고 PostgreSQL 정산(`BazaarService.finishItemDelivery`) 및 슈트(`SuitService.finishSuitDelivery`)를 유실 없이 `AVAILABLE`로 보존한다.

## 4. 영향받는 불변조건 및 추적표 (Traceability)

| Requirement / INV ID | 구현 함수 / 컴포넌트 | Exposed / SQL / 가드 경계 | 검증 테스트 |
|---|---|---|---|
| REQ-HARD-001 (`A-05`) | `SuitEnvironmentMode.fromEnv`, `DatabaseConfig.fromEnv`, `DatabaseConfig.redactJdbcUrl`, `DatabaseManager.connect`, `DatabaseManager.connectFromEnv` | `PROD` 모드 URL/User/Password 필수 검증, 미지원 프로필 예외, URL 비밀정보 마스킹 | `DatabaseConfigTest` (`A-05 dev mode allows URL and user defaults...`, `A-05 prod mode rejects missing URL or user...`, `A-05 unknown SUIT_ENV profile fails fast...`, `A-05 redactJdbcUrl masks URI credentials...`) |
| REQ-HARD-002 / INV-THR-001 | `Suit`, `DatabaseHandle.dbQuery`, `ServerSessionGuard.checkNotOnBoundServerThread` | 바인딩된 서버 스레드에서 `dbQuery` 진입 즉시 차단 + `Dispatchers.IO` 실행 | `ServerSessionGuardTest` (`INV-THR-001 checkNotOnBoundServerThread rejects...`), `ServerThreadSessionPostgresIntegrationTest` (`INV-THR-001 and INV-THR-002 and INV-THR-003 async suit delivery...`) |
| REQ-HARD-002 / INV-THR-002 | `ServerSessionGuard.requireServerThread`, `runOnValidatedSession`, `runWithSessionCheck`, `BazaarCoordinator`, `PlayerJoinListener`, `SuitCommand` | 서버 스레드 실행 강제 (`isOnServerThread()`) | `ServerSessionGuardTest` (`INV-THR-002 requireServerThread rejects...`), `ServerThreadSessionPostgresIntegrationTest` |
| REQ-HARD-002 / INV-THR-003 | `ServerSessionGuard.isSameActiveSession`, `runOnValidatedSession`, `runWithSessionCheck`, `BazaarCoordinator`, `PlayerJoinListener`, `SuitCommand` | `activeSession(uuid) === expectedSession` 참조 동일성 검증 및 불일치 시 `AVAILABLE` 보존 | `ServerSessionGuardTest` (`INV-THR-003 runOnValidatedSession suppresses...`), `ServerThreadSessionPostgresIntegrationTest` (`INV-THR-002 and INV-THR-003 async bazaar item delivery...`, `INV-THR-001 and INV-THR-002 and INV-THR-003 async suit delivery...`) |

## 5. 스키마 변경 및 롤백 계획
- DB 스키마 변경 없음 (Flyway V1~V3 유지).

