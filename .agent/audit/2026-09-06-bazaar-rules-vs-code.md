# Bazaar Rules-to-Code Audit — 2026-09-06

> [!NOTE]
> **상태 업데이트 (2026-11-27, MC 26.3 클린 베이스 Pre-Phase 3 Hardening 완료 기준)**: 아래 본문은 2026-09-06 시점의 초기 감사 기준선(historical baseline)을 보존한 기록입니다.
> - **해결 완료 (`A-01 ~ A-05` 전 항목 및 23/23 `INV-*` `VERIFIED`)**:
>   - `A-01`: `StaleDeliveryMonitor` + `/bazaar admin stale` & `/suit admin stale`
>   - `A-02`: Flyway `V1~V3` PostgreSQL `CHECK` 제약
>   - `A-03`: `bazaar_escrow_ledger`
>   - `A-04`: `initial_item_amount` & `parent_settlement_id`
>   - `A-05`: `SuitEnvironmentMode.PROD` (`SUIT_ENV=prod` 시 명시적 `SUIT_DB_URL`/`SUIT_DB_USER`/`SUIT_DB_PASSWORD` 필수 검증) + `DatabaseConfig.redactJdbcUrl` 비밀정보 마스킹 로그 (`DatabaseConfigTest` 6/6)
>   - 12개 필수 바자 동시성/보존 시나리오 (`BazaarPostgresConcurrencyIntegrationTest` 9/9, `InventoryDeliveryTest` 4/4, `SuitPostgresConcurrencyIntegrationTest` 5/5) 및 `INV-THR-001 ~ 003` 자동화 검증 (`ServerSessionGuard`, `ServerSessionGuardTest` 4/4, `ServerThreadSessionPostgresIntegrationTest` 2/2)
> - 최신 추적 판정은 [invariants.md](file:///home/peurandel/suit/.agent/invariants.md) 및 [pre_phase3_hardening.md](file:///home/peurandel/suit/.agent/specs/pre_phase3_hardening.md)를 참조하세요.

## 목적과 범위

`AGENTS.md`, `.agent/architecture.md`, `.agent/invariants.md`, `.agent/testing.md`에서 실제 Bazaar Kotlin/Exposed 코드와 테스트로 역추적했다. 이번 문서 우선 단계는 판정과 후속 작업만 기록하며 런타임 코드나 테스트를 변경하지 않는다.

감사 대상은 `BazaarService.kt`, `InventoryDelivery.kt`, `BazaarCommand.kt`, `BazaarHistoryGui.kt`, DB table/manager, `BazaarPostgresIntegrationTest.kt`, `InventoryDeliveryTest.kt`다.

- **PASS**: 구현 경계와 요구 시나리오 테스트가 존재한다.
- **PARTIAL**: 구현은 있으나 DB 강제, 테스트 또는 운영 경계 일부가 없다.
- **GAP**: 필수 구현 또는 필수 테스트가 없다.
- PostgreSQL 테스트는 전용 `SUIT_TEST_DB_*`가 없으면 skip되므로 그 실행에서는 미검증이다.

## 핵심 결론

| 영역 | 판정 | 결론 |
|---|---|---|
| 규칙 SSOT | PASS | `AGENTS.md`만 프로젝트 규칙을 정의하고 `.clinerules`는 도구 규칙만 유지한다. |
| 인증/오프라인 matching | PARTIAL | 서버 UUID와 player 비의존 matching은 확인했으나 BUY maker, 타인 소유권, 재시작 테스트가 없다. |
| 주문/잔고 동시성 | PARTIAL | `FOR UPDATE`를 사용한다. 동시 BUY 테스트는 있으나 overfill, match-vs-cancel, partial-cancel 테스트가 없다. |
| 에스크로/보존 | PARTIAL | BUY는 잔고 차감, SELL은 명령에서 선제 제거 후 주문 잔량으로 암묵 표현된다. 별도 SELL escrow 레코드와 DB CHECK가 없다. |
| 정산 전달 | PARTIAL | status/token 조건과 remainder 보존은 구현됐으나 item claim/restart 테스트와 stale DELIVERING 운영 절차가 없다. |
| 인벤토리 수용량 | PARTIAL | 계산 단위 테스트 5개는 PASS. DB 무변경 및 async capacity race 통합 테스트가 없다. |
| 스레드 경계 | PARTIAL | IO scope와 `server.execute` 패턴은 정적 감사상 준수한다. 자동 검증은 없다. |

## 규칙 → 구현 → SQL → 테스트

### 주문과 잔고

| Invariant | 구현 | Exposed/SQL 경계 | 테스트 | 판정 |
|---|---|---|---|---|
| INV-CONS-004 | `updateFilledOrder`, `updateBalance`, `createBuyOrder` | order/user `FOR UPDATE`; ACTIVE 조건 UPDATE | 단일 fill, 동시 다른 품목 BUY | PARTIAL: DB CHECK와 동시 overfill 없음 |
| INV-CNC-001 | `lockedActiveOrders`, `cancelOrder` | `SELECT ... FOR UPDATE`; ACTIVE 조건 UPDATE | 없음 | GAP: match-vs-cancel 필수 |
| INV-CNC-002 | `lockedUser` 후 차감 | users `FOR UPDATE` | 동시 2개 BUY 중 1개만 성공 | PASS* |
| INV-CONS-002 | BUY 등록 전액 차감, 취소 시 미체결액 settlement | user/order lock, 단일 transaction | 동시 차감만 | PARTIAL: partial-fill cancel 없음 |
| INV-CONS-003 | command 아이템 제거 후 SELL order insert | DB에는 order 잔량만 존재 | 없음 | PARTIAL: 별도 escrow 입고 근거 없음 |

`PASS*` 테스트도 `SUIT_TEST_DB_*` 미설정 시 skip된다.

### 체결과 정산

| Invariant | 구현 | Exposed/SQL 경계 | 테스트 | 판정 |
|---|---|---|---|---|
| INV-IDN-002, INV-IDN-004 | matching은 online player를 조회하지 않음 | owner UUID로 trade/settlement insert | offline SELL maker | PARTIAL: offline BUY maker 없음 |
| INV-IDN-003 | 활성 order 영속, 시작 시 삭제 없음 | PostgreSQL order status | 없음 | GAP: restart 시나리오 없음 |
| INV-CONS-005 | `insertTrade` + maker settlement + taker result | 한 matching transaction | offline SELL maker 금액 | PARTIAL: 양 방향/부분/다중 fill 부족 |
| INV-CNC-003 | `reserveItemSettlement`, `finishItemDelivery` | owner+AVAILABLE, token+DELIVERING lock | 없음 | GAP: 동시 item claim 없음 |
| INV-CNC-004 | cancel/claim UUID; finish 발급 token | UUID 또는 token predicate | 없음 | GAP: 타인 claim/cancel 없음 |
| INV-CNC-005 | coin status lock, item token lock | status 조건 | 동시 coin claim 100회 | PARTIAL: item/restart/retry 없음 |
| INV-CONS-006, INV-INST-004 | delivered 원본 완료, remainder AVAILABLE 생성 | 같은 transaction의 UPDATE+INSERT | 없음 | GAP |

### 즉시 거래와 스레드

| Invariant | 구현 | 경계 | 테스트 | 판정 |
|---|---|---|---|---|
| INV-INST-001, INV-INST-002 | `buyCommand` full capacity gate | DB task 전 server-thread 검사 | 계산 테스트만 | GAP: DB 무변경 통합 검증 없음 |
| INV-INST-003 | `capacityFor`, `calculateCapacity` | main inventory, component equality | 단위 테스트 5개 | PASS |
| INV-INST-005 | 요청량 제거, fill 대금 지급, 나머지 반환 | inventory↔DB 보상 흐름 | 없음 | GAP |
| INV-THR-001 | command/GUI `Suit.ioScope`; service는 호출자 계약 의존 | DB API thread guard 없음 | 없음 | PARTIAL |
| INV-THR-002 | inventory/GUI callback과 `server.execute` | server executor | 없음 | PARTIAL |
| INV-THR-003 | 지급 전 player 객체 동일성 검사 | session identity | 없음 | PARTIAL |


## 필수 테스트 커버리지

| `.agent/testing.md` 시나리오 | 현재 상태 |
|---|---|
| Offline BUY/SELL maker | SELL만 존재: PARTIAL |
| Restart persistence | MISSING |
| Concurrent taker overfill | MISSING |
| Match vs cancel escrow exactly once | MISSING |
| Concurrent balance overspend | 구현됨; 전용 DB 없으면 skip |
| Concurrent/repeated settlement claim | coin만 구현됨; item/ownership MISSING |
| Partial fill then cancel | MISSING |
| Capacity rejection without DB mutation | MISSING |
| Capacity model boundaries | PASS: unit test 5개 |
| Capacity race fallback | MISSING |
| Instant sell filled-only | MISSING |
| Stale DELIVERING no auto-reissue | MISSING |

## 운영 및 데이터 모델 발견 사항

### A-01 — 오래된 DELIVERING 운영 절차와 지속 탐지 부재 (High)

- 서버 시작 시 `Suit.kt`가 `countAmbiguousDeliveries()`로 전체 DELIVERING 건수를 세고 WARN 로그를 남긴다.
- 그러나 `reservedAt` 기반 N분 임계치, 실행 중 주기 경고, 관리자 조회, trade/settlement 조사, 수동 확정/복구 절차가 없다.
- 자동 재지급 금지는 안전하지만 탐지 주체와 해결 절차가 없어 운영상 고착된다.
- 후속: runbook 확정 → stale query/service → 주기 WARN → 권한 있는 조회/수동 명령 → 테스트 순서로 구현한다.

### A-02 — DB 제약보다 애플리케이션 guard 의존 (High)

- `initialAmount`, `filledAmount`, balance, price, settlement amount/status에 PostgreSQL CHECK 제약이 없다.
- `require(newFilled <= initialAmount)`와 잠금은 정상 service 경로를 보호하지만 외부 SQL, 버그, 미래 코드 경로에는 최종 DB 방어선이 없다.
- 후속: CHECK/FK/enum 대안을 검토하고 versioned migration과 rollback 계획으로 적용한다. `SchemaUtils.create`만으로 기존 제약을 변경하지 않는다.

### A-03 — SELL escrow가 암묵적임 (High)

- 아이템은 `BazaarCommand`에서 제거되고 `createSellOrder`는 order만 insert한다.
- 별도 escrow deposit/ledger가 없어 “이 order 수량이 실제 입고되었는가”를 DB 레코드만으로 독립 감사하기 어렵다.
- 후속: escrow ledger/table 또는 immutable reason record 도입 여부를 설계한다.

### A-04 — 완료 settlement의 원래 수량 보존 방식 (Medium)

- 부분 지급 시 `finishItemDelivery`가 원본 `itemAmount`를 delivered 값으로 바꾸고 remainder settlement를 생성한다.
- 총량은 두 행으로 보존되지만 원본 요청량은 trade와 settlement chain을 조합해야 알 수 있다.
- 후속: immutable original amount 또는 parent settlement 참조가 감사 요구에 필요한지 결정한다.

### A-05 — 운영 DB 기본 접속 정보 (Medium)

- `DatabaseManager`는 URL/user 개발 기본값을 제공하고 password만 필수다.
- 테스트의 `SUIT_TEST_DB_*` 안전장치와 직접 충돌하지 않지만 잘못된 배포 환경에서 의도하지 않은 DB를 선택할 수 있다.
- 후속: production profile에서는 URL/user/password 모두 필수화하거나 시작 로그에서 대상 DB를 비밀정보 없이 명시한다.

## 후속 우선순위

1. **P0 테스트**: concurrent overfill, match-vs-cancel, item claim once, ownership, partial-cancel.
2. **P0 운영**: stale DELIVERING runbook 및 탐지/관리자 처리.
3. **P1 보존**: capacity rejection DB no-op, capacity race, instant sell filled-only, restart/offline BUY.
4. **P1 데이터 경계**: DB CHECK와 SELL escrow ledger 설계 및 migration.
5. **P2 감사성**: settlement original amount/parent chain 정책과 자동 thread-boundary 검사 검토.

## 이번 감사의 제한

- 문서 우선 범위에 따라 런타임 코드와 테스트 이름/내용은 변경하지 않았다.
- 실제 PostgreSQL 경쟁 테스트는 전용 DB 자격 증명 상태에 의존한다.
- 정적 코드 검토는 스레드 실행기를 확인하지만 실제 Minecraft 런타임 스케줄링을 증명하지 않는다.

