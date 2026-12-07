# [아키텍처 보완] 바자 보관료 지연 정산 및 P0 동시성 검증 설계서

> **동기화 메모 (`develop` @ `3400638` / PR #30)**: `:suit-economy` (`economy V1~V2`, `flyway_history_economy`)에 `[구현 완료]`.
> 보관료·거래세 반올림은 `M-08` 수정으로 `BigDecimal` + `RoundingMode.CEILING`을 사용하며, 관리자 stale 복구·품목 등록은 PR #30에서 `:suit-ops` `/ops stale` · `/ops bazaar register`로 통합되었다.

## 1. 개요 (Overview)

본 문서는 상위 기획서(우주 SF 판타지 서버 통합 시스템 기획서)의 경제 규칙과 하위 개발 명세(`.agent/` 내 도메인 불변조건 및 감사 보고서) 간의 논리적 충돌을 해소하고, P0 우선순위 기술 부채를 해결하기 위한 아키텍처 보완 사양을 정의한다.

주의: `.agent/` 폴더의 불변조건 원본을 침범하지 않고, 코드 및 마이그레이션 작업 시 참조할 수 있도록 작성된 기술 설계 문서이다.

## 2. 바자 판매 보관료 지연 정산 (Lazy Storage Fee Evaluation) 아키텍처

### 2.1. 기존 기획의 충돌 문제점

- 상위 기획서에는 "판매 제안(Sell Order)은 물리적 적재 개념을 적용하여 시간에 비례한 보관료 및 운임비를 지속 차감하며, 미납 시 주문 취소 및 아이템 반환"으로 정의되어 있었음.

- 충돌 1 (불변조건 위배): INV-IDN-002(오프라인 여부는 활성 주문의 취소·만료에 영향을 주지 않음) 및 INV-CONS-003(SELL 에스크로는 미체결 수량과 같음)과 직접 충돌.

- 충돌 2 (DB 성능 및 데드락): 백그라운드 스케줄러가 주기적으로 모든 활성 SELL 주문과 유저 잔고를 FOR UPDATE로 잠그고 차감할 경우, 실시간 주문 체결(Matching) 트랜잭션과 심각한 Lock 경합 및 데드락을 유발함.

### 2.2. 해결책: 무잠금 지연 정산 (Lock-Free Lazy Settlement) `[구현 완료]`

주문 유지 중에는 어떠한 주기적 DB UPDATE도 수행하지 않으며, 오직 체결(Fill) 또는 취소(Cancel) 이벤트가 발생하는 트랜잭션 시점에 경과 시간을 계산하여 정산한다.

- 수수료 산출 공식 (체결 시점 정산 대금 공제 — `LazyStorageFeeCalculator`):

  - 주문 생성 시각(created_at)과 체결 시각(filled_at)의 차이 Δt = filled_at - created_at (단위: 시간, 밀리초 기반 정확 연산)를 산출.

  - 기본 체결 대금: GrossProceeds = fillQuantity * unitPrice

  - 시간 비례 보관료: **`BigDecimal` + `RoundingMode.CEILING`** (`M-08` — 초기 초안의 `Double` + `floor(...)`에서 소액 거래 0원 반올림 우회 차단을 위해 변경, 기본 시드 `bazaar.storage_fee_rate_per_hour = 0.0`, 거래세 `bazaar.trade_tax_rate = 0.02`도 동일하게 `BigDecimal` + `RoundingMode.CEILING` 적용)

  - 순 정산 대금 (Net Proceeds): NetProceeds = max(0, GrossProceeds - StorageFee)

  - 핵심 보장: 보관료는 최대 체결 대금(100%)까지만 공제되며, 유저의 기존 보유 잔고(Users.balance)를 음수로 침식하거나 주문을 강제 취소하지 않는다. 따라서 INV-IDN-002와 INV-CONS-004(음수 잔고 방지)를 완벽히 보존한다.

- 주문 취소 시점의 처리 (Cancellation Policy):

  - 미체결 SELL 주문을 취소할 때는 아이템 수량 전부를 그대로 정산함(Settlement Inbox)으로 반환하여 INV-CONS-003(SELL 에스크로 수량 보존)을 엄수한다.

  - 단, 악의적인 호가창 허수 주문(Spoofing) 방지를 위해 주문 등록 시 소액의 확정 등록 수수료(Upfront Listing Fee)를 선차감하거나, 취소 시 아이템 반환 정산함 수령 조건에 보관료를 부과하는 선택지 중 택일한다 (기본 권장: 등록 시 확정 수수료 + 체결 시 시간 비례 공제).

- 참고 — `ColdStartMarketMaker` (`INV-MM-001`) `[일부 미배선]`: 룰 기반 콜드스타트 시장조성기(`ColdStartMarketMaker.kt`, 일일 순매수 예산 가드레일·`Mutex` 단일비행·시스템 `ITEM` 정산 배치 정리)는 구현 및 동시성 테스트가 완료되어 있으나, `EconomyModuleBootstrap`의 자동 주기 스케줄러는 아직 연결되지 않았다.

## 3. 감사 P0/P1 해결을 위한 DB 스키마 제약 및 에스크로 원장 설계

### 3.1. PostgreSQL CHECK 제약 마이그레이션 (Audit A-02 해결) `[구현 완료]`

애플리케이션 코드(require) 우회나 버그로 인한 수치 오염을 막기 위해 Flyway 또는 버전 관리형 SQL 마이그레이션으로 아래 DB 제약을 강제한다 (SchemaUtils.create 단독 의존 탈피 — `economy V1~V2`, `V2`는 판매 멱등키 `bazaar_idempotency_keys` 및 커버링 인덱스 추가).

```sql
-- 1. 유저 잔고 음수 원천 차단 (INV-CONS-004)
ALTER TABLE users
  ADD CONSTRAINT chk_users_balance_non_negative CHECK (balance >= 0);

-- 2. 바자 주문 수량 및 가격 경계 강제 (INV-CONS-004)
ALTER TABLE bazaar_orders
  ADD CONSTRAINT chk_orders_amounts_valid CHECK (
    initial_amount > 0
    AND filled_amount >= 0
    AND filled_amount <= initial_amount
  ),
  ADD CONSTRAINT chk_orders_price_positive CHECK (unit_price > 0);

-- 3. 정산 테이블 수량 및 상태 무결성 강제 (INV-CONS-006)
ALTER TABLE bazaar_settlements
  ADD CONSTRAINT chk_settlements_amount_non_negative CHECK (
    coin_amount >= 0 AND item_amount >= 0
  ),
  ADD CONSTRAINT chk_settlements_status_valid CHECK (
    status IN ('AVAILABLE', 'DELIVERING', 'DELIVERED')
  );
```

### 3.2. 명시적 SELL 에스크로 원장 (Audit A-03 및 A-04 해결) `[구현 완료]`

- SELL Escrow Ledger 테이블 도입 (bazaar_escrow_ledger):

  - BazaarCommand에서 인벤토리 아이템을 제거한 직후 주문을 생성할 때, 단순 bazaar_orders 행만 추가하는 대신 bazaar_escrow_ledger (id, order_id, owner_uuid, item_id, initial_deposited_qty, remaining_qty, status, created_at) 행을 동일 트랜잭션에 기록한다.

  - 이를 통해 "인벤토리에서 실제로 아이템이 입고되었는가"를 DB 레코드만으로 독립 감사할 수 있다.

- 정산 분할 시 원본 수량 추적성 확보 (Audit A-04):

  - 부분 수령(Partial Delivery) 발생 시 기존 행의 수량을 덮어쓰기만 하는 대신, `bazaar_settlements`에 **`initial_item_amount`**(불변 원본 수량; `economy V1` 실제 컬럼명)와 `parent_settlement_id`(분할 시 원본 참조 FK) 컬럼을 추가하여 감사 추적 체인을 단일 테이블 내에서 완결한다.

## 4. 오래된 DELIVERING 고착 건 운영 Runbook 및 복구 절차 (Audit A-01 해결) `[구현 완료]`

### 4.1. 발생 원인

아이템 정산 수령 시 AVAILABLE -> DELIVERING 예약(DB) 후 서버 스레드에서 인벤토리에 아이템을 넣었으나, 직후 서버 크래시로 인해 DELIVERED 확정(Ack)이 DB에 기록되지 못하면 해당 행이 영구적으로 DELIVERING 상태에 고착됨. (복사 버그 방지를 위해 자동 재지급은 엄격히 금지됨: INV-CNC-005).

### 4.2. 탐지 및 수동 해결 파이프라인

- 타임스탬프 기반 Stale 판정:

  - reserved_at < NOW() - INTERVAL '5 minutes' AND status = 'DELIVERING' 조건을 만족하는 행을 Stale Delivery로 정의.

  - 서버 기동 시 1회 경고를 넘어, 주기 백그라운드 점검 태스크(`StaleDeliveryMonitor`)가 Stale 건수를 조회하여 1건 이상 존재 시 서버 로그 및 외부 알림 웹훅/디스코드로 경고 발송.

- 관리자 진단 및 수동 처리 명령어 (`:suit-ops`, PR #30 통합 — 레거시 `/bazaar admin` 제거, 품목 등록은 `/ops bazaar register`로 이전):

  - `/ops stale` 또는 `/ops stale list`: 4대 도메인(`bazaar-settlement` 포함)의 고착된 `DELIVERING` 목록(정산 ID, 유저 UUID, 품목, 수량, 예약 시각, 토큰) 출력.

  - 원장 대조: 관리자는 서버/인벤토리 감사 로그 및 플레이어 현재 인벤토리를 조회하여 크래시 직전 아이템이 실제 지급되었는지 확인.

  - `/ops stale resolve bazaar-settlement <recordId> CONFIRM_DELIVERED <reason>`: 이미 인벤토리에 지급된 것이 확인된 경우, 15초 2단계 확인(`OpsConfirmRegistry`) 후 추가 지급 없이 DB 상태만 `DELIVERED`로 전환.

  - `/ops stale resolve bazaar-settlement <recordId> REOPEN_AVAILABLE <reason>`: 인벤토리 미반영이 확인된 경우, 15초 2단계 확인 후 기존 `delivery_token`을 파기하고 상태를 `AVAILABLE`로 되돌려 유저가 재수령할 수 있도록 복구.

## 5. P0 동시성 통합 테스트 구조 설계 (Mandatory Concurrency Tests)

`.agent/testing.md`의 의무 기준을 충족하기 위해 격리된 PostgreSQL 테스트 컨테이너/스키마(`SUIT_TEST_DB_*`)에서 아래 P0 경쟁 테스트를 구현한다.

| 테스트 명칭 (INV 추적) | 경쟁 시나리오 구성 (Coroutine + CountDownLatch) | 필수 단언 (Assertions) |
| --- | --- | --- |
| INV-CONS-004 concurrent fills cannot overfill an order | 수량 100개인 단일 SELL 주문에 대해, 10개의 동시 Taker 스레드가 각각 수량 30개씩 즉시 매수(총 300개 요청)를 동시에 실행. | • 정확히 100개만 체결(예: 3개 스레드 30개 + 1개 스레드 10개, 나머지 0개/실패) • 주문의 최종 filled_amount == 100 및 status == FILLED • 생성된 총 BazaarTrades 수량 합계 == 100 |
| INV-CNC-001 match vs cancel serializes escrow exactly once | 수량 50개인 활성 BUY(또는 SELL) 주문에 대해, Taker의 50개 체결 요청 스레드와 Maker의 주문 취소(cancelOrder) 스레드를 CountDownLatch로 동시 출발(100회 반복). | • 매 반복마다 (체결된 수량 + 취소 환불된 수량) == 정확히 50 • 체결도 되고 환불도 되는 이중 지급(Double Spend) 0건 • 체결도 안 되고 환불도 누락되는 증발 0건 |
| INV-CNC-003 concurrent item settlement claims deliver once | 단일 AVAILABLE 아이템 정산(수량 64개)에 대해 동일 소유자 세션(및 타인 UUID 세션)에서 20개의 동시 reserveItemSettlement 요청 실행. | • 소유자 요청 중 정확히 1개만 DELIVERING 토큰 발급 성공 (나머지 19개 및 타인 요청은 전부 거부) • 완료 후 최종 지급 아이템 총량 == 64개 |
| INV-CONS-002 partial fill then cancel refunds only remainder | 단가 1,000코인 × 10개(총 에스크로 10,000코인) BUY 주문에서 4개가 900코인에 체결된 후 주문 취소 실행. *(참고: 아래 `PRICE_IMPROVEMENT_REFUND` 메모 참조)* | • 체결 시 차액 환불(4 × 100 = 400코인) 정산 생성 • 취소 시 미체결 원금(6 × 1,000 = 6,000코인)만 환불 정산 생성 • 총 지출(3,600) + 총 환불(6,400) == 초기 에스크로(10,000) 일치 |

> **`PRICE_IMPROVEMENT_REFUND` 구현 메모 (`[일부 미배선]`)**: `PRICE_IMPROVEMENT_REFUND`는 `economy V1` `CHECK` 제약과 `SettlementReason` enum에 정의되어 있으나, 현재 `src/main` 내 실제 발행 호출 지점은 **0건**이다(현재 `instantSell`은 지정가 BUY 주문을 항상 maker의 `unit_price`로 체결하며, 교차 지정가 자동 매칭 미도입).
