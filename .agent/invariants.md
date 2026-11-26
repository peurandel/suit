# Suit Domain Invariants

경제·인벤토리·주문·정산 변경은 아래 불변조건을 의무적으로 보존한다. ID는 안정적인 추적 키이며 의미를 다른 규칙으로 재사용하지 않는다. 변경 작업은 관련 ID를 스펙, 구현 주석 또는 테스트 이름, 추적표에 기록한다.

상태 표기: **VERIFIED** = 전용 테스트가 실행 가능한 형태로 존재, **PARTIAL** = 구현 또는 일부 테스트만 존재, **MISSING** = 요구된 구현/테스트 경계가 없음. 현재 상세 판정은 `.agent/audit/2026-09-06-bazaar-rules-vs-code.md`를 따른다.

## Identity and availability

- **INV-IDN-001 — Authenticated actor**: 행위자 신원은 인증된 서버 측 플레이어 UUID에서만 유도한다.
- **INV-IDN-002 — Offline maker parity**: maker 오프라인 여부는 활성 주문의 취소·만료·우선순위·체결 가능성에 영향을 주지 않는다.
- **INV-IDN-003 — Restart persistence**: 서버 재시작은 소유자 부재를 이유로 활성 주문을 취소하지 않는다.
- **INV-IDN-004 — Presence isolation**: 접속 상태는 알림과 인벤토리 지급에만 영향을 줄 수 있고 matching에는 영향을 주지 않는다.

## Conservation

- **INV-CONS-001 — Persisted reason**: 코인과 아이템은 영속화된 주문·체결·정산 사유 없이 생성되거나 소멸하지 않는다.
- **INV-CONS-002 — BUY escrow**: BUY 에스크로는 `미체결 수량 × 지정가 - 영속화된 환불액`과 같다.
- **INV-CONS-003 — SELL escrow**: SELL 에스크로는 미체결 수량과 같다.
- **INV-CONS-004 — Numeric bounds**: 항상 `0 <= filledAmount <= initialAmount`이고 잔고는 음수가 아니다.
- **INV-CONS-005 — Fill conservation**: 각 fill의 maker 결과와 taker 결과는 영속화된 trade 수량·금액과 일치한다.
- **INV-CONS-006 — Delivery conservation**: 즉시 지급량과 AVAILABLE/DELIVERING 정산량의 합은 실행 수량과 같고, 완료된 지급 이력은 감사 가능해야 한다.

## Concurrency and ownership

- **INV-CNC-001 — Match/cancel serialization**: matching과 cancellation은 같은 주문 행을 잠근 뒤 상태를 변경한다.
- **INV-CNC-002 — Locked balance debit**: 잔고 차감은 사용자 행을 잠그며 stale read에 의존하지 않는다.
- **INV-CNC-003 — Single item-delivery transition**: 아이템 정산은 소유자 예약 후 한 번만 `AVAILABLE -> DELIVERING -> DELIVERED`로 진행한다. 0개 지급 실패만 동일 토큰을 해제해 AVAILABLE로 되돌릴 수 있다.
- **INV-CNC-004 — Ownership predicate**: 주문과 정산 소유권은 UUID를 포함한 DB 조회/변경 조건에서 검증한다. 후속 아이템 완료는 소유자에게 발급된 단일 delivery token으로 검증한다.
- **INV-CNC-005 — Idempotent claim**: 반복·동시 claim 또는 delivery 재시도는 코인이나 아이템을 중복 지급하지 않는다. 결과가 불명확한 오래된 DELIVERING은 자동 재지급하지 않는다.

## Instant trades

- **INV-INST-001 — Full-capacity precondition**: 즉시 구매는 전체 요청량이 36칸 메인 인벤토리에 들어가지 않으면 DB 변경 전에 거부한다.
- **INV-INST-002 — No capacity-driven partial buy**: 인벤토리 용량 때문에 즉시 구매를 자동 부분 구매로 바꾸지 않는다.
- **INV-INST-003 — Exact capacity model**: 수용량은 컴포넌트가 같은 부분 스택과 빈 메인 슬롯을 포함하고 각 스택 최대 개수를 지킨다.
- **INV-INST-004 — Capacity-race fallback**: matching 후 용량이 바뀌면 삽입분은 즉시 지급하고 미지급분만 AVAILABLE 정산으로 보존하며 드롭하지 않는다.
- **INV-INST-005 — Filled-only instant sell**: 즉시 판매자는 실제 체결량만 최종 소비하고 해당 코인만 즉시 받으며 미체결 회수분은 보존한다.

## Thread boundaries

- **INV-THR-001 — No DB on server thread**: PostgreSQL 작업은 Minecraft 서버 스레드에서 실행하지 않는다.
- **INV-THR-002 — Game state on server thread**: 인벤토리·플레이어·월드·GUI 변경은 IO 스레드에서 실행하지 않는다.
- **INV-THR-003 — Revalidate session**: 비동기 즉시 지급은 의도한 플레이어의 동일 세션 접속을 다시 확인한다.

## Implementation and test traceability

| Invariant | 주요 구현 경계 | DB/동시성 경계 | 현재 테스트 | 상태 |
|---|---|---|---|---|
| INV-IDN-001 | `BazaarCommand`: `playerOrThrow` | owner UUID predicate | 전용 테스트 없음 | PARTIAL |
| INV-IDN-002 | `BazaarService`: maker UUID만 사용 | persisted order/settlement | `BazaarPostgresIntegrationTest`: offline SELL maker만 | PARTIAL |
| INV-IDN-003 | `BazaarOrders` 영속 상태 | 재시작 시 삭제 로직 없음 | 없음 | MISSING |
| INV-IDN-004 | matching 경로에 player 조회 없음 | persisted UUID | offline SELL maker 일부 | PARTIAL |
| INV-CONS-001 | trade + settlement 생성 | 단일 Exposed transaction | 일부 통합 시나리오 | PARTIAL |
| INV-CONS-002 | `createBuyOrder`, `cancelOrder` | user/order row lock | 동시 BUY 차감만 | PARTIAL |
| INV-CONS-003 | command item 제거 + order 잔량 | order row lock; 별도 escrow 행 없음 | 없음 | PARTIAL |
| INV-CONS-004 | `updateFilledOrder`, locked balance updates | app guard; DB CHECK 없음 | 단일 fill/동시 BUY 일부 | PARTIAL |
| INV-CONS-005 | `insertTrade`, maker settlement, taker result | matching transaction | offline SELL maker 일부 | PARTIAL |
| INV-CONS-006 | `finishItemDelivery` + remainder settlement | token + row lock | 없음 | MISSING |
| INV-CNC-001 | `lockedActiveOrders`, `cancelOrder` | 동일 order `FOR UPDATE` | match-vs-cancel 없음 | PARTIAL |
| INV-CNC-002 | `lockedUser` | user `FOR UPDATE` | 동시 다른 품목 BUY | VERIFIED* |
| INV-CNC-003 | `reserveItemSettlement`, `finishItemDelivery` | status/token 조건 + `FOR UPDATE` | 아이템 동시 claim 없음 | PARTIAL |
| INV-CNC-004 | cancel/claim owner predicate | UUID/token 조건 | 타인 claim 없음 | PARTIAL |
| INV-CNC-005 | conditional coin/item claim | row lock/status/token | 동시 coin claim만 | PARTIAL |
| INV-INST-001 | `BazaarCommand.buyCommand` precheck | DB 호출 전 검사 | DB 무변경 시나리오 없음 | PARTIAL |
| INV-INST-002 | `buyCommand` full request gate | DB 호출 전 검사 | 없음 | PARTIAL |
| INV-INST-003 | `InventoryDelivery.capacityFor` | 해당 없음 | `InventoryDeliveryTest` 5개 | VERIFIED |
| INV-INST-004 | `finishItemDelivery` remainder 생성 | 원본 완료 + remainder insert transaction | 없음 | MISSING |
| INV-INST-005 | `sellCommand`, `instantSell`, 반환 reservation | DB transaction + delivery token | 없음 | MISSING |
| INV-THR-001 | `runDatabaseTask`, GUI IO scope | `Suit.ioScope` | 정적 감사만 | PARTIAL |
| INV-THR-002 | `server.execute`, GUI callback | server executor | 정적 감사만 | PARTIAL |
| INV-THR-003 | player manager identity check | 세션 객체 동일성 | 없음 | PARTIAL |

`VERIFIED*`는 테스트 코드가 존재한다는 뜻이다. `SUIT_TEST_DB_*`가 없으면 해당 PostgreSQL 테스트가 skip되므로 그 실행에서는 미검증으로 보고한다.

