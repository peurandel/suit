# Feature Spec: Phase 2 최소 플레이 루프 MVP (Standard Suit Mk.1 & 거래세 루프)

- **상태**: Implemented
- **작성일**: 2026-11-27
- **관련 로드맵 Phase**: Phase 2

> [!NOTE] 구현 기준선 안내 (`develop` @ `3400638`)
> 본 문서는 Phase 2 MVP 역사적 스펙 원문입니다. 현재 코드베이스(`ADR-017`, PR #30)에서는 `ServerLivingEntityEvents.ALLOW_DEATH` → `ServerPlayerDeathMixin`(`ServerPlayer.die` `HEAD`), `Suit.ioScope` → `SuitCoreRuntime.ioScope`, `BazaarCoordinator.runOnValidatedPlayer` → `ServerSessionGuard`, `/suit admin ...` → `/ops suit ...`, `/suit impulse` → `/suitdev suit impulse`, 단일 Flyway `V3` → 독립 14도메인 Flyway(`flyway_history_exosuit` `V1~V5`)로 이관되었습니다.

## 1. 목적 및 범위 (Scope)
- Phase 1의 바자 경제 위에 **'자원 채집 → 바자 거래(2% 거래세) → 표준 슈트 Mk.1 구매·지급 → Impulse 비행 → 착용 사망 시 영구 파괴(Permadeath)'**의 최소 플레이 루프(Vertical Slice)를 구축한다.
- **비범위 (Out of Scope)**: 슈트 5대 파츠 세부 파생형(ERA, 크라이오 등), 특수 무기·가젯, 비정형 경매장, 공장 AI, 길드 함선 인스턴스(모두 Phase 3).

## 2. 기능 요구사항 (Functional Requirements)
- [x] REQ-P2-001: `polymer-core` (`0.18.7+26.3`) 기반 서버사이드 `StandardSuitMk1Item` 등록 및 바닐라 네더라이트 흉갑 투영(`suit_uuid`, `suit_model` `CUSTOM_DATA` 바인딩)
- [x] REQ-P2-002: V3 `suits` 및 `suit_events` 테이블과 `FOR UPDATE` 기반 원자적 슈트 구매(`purchaseSuit`), 3단계 지급 보존(`AVAILABLE -> DELIVERING -> DELIVERED`), `/suit claim`, stale `DELIVERING` 감시·수동 복구(`/suit admin stale list|resolve`)
- [x] REQ-P2-003: 착용 사망 시 드롭 원천 차단(`ServerLivingEntityEvents.ALLOW_DEATH`) + 런타임 상태 즉시 무효화 + 비동기 1회 `ACTIVE -> DESTROYED` 영구 파괴 전이(`destroySuitOnDeath`)
- [x] REQ-P2-004: `suitUuid`별 격리된 `SuitFlightController` 및 `ImpulseThrusterPhysics` (대기 밀도 감쇠 수식, 2스택 Impulse 충전, 지연 방열, ActionBar `sendOverlayMessage` HUD)
- [x] REQ-P2-005: `MothershipSafezone` (`d^2 <= R^2` 모선 안전구역 내 공격 차단) 및 바자 Phase 2 기본 거래세 2% (`BazaarPricingConfig.PHASE2_DEFAULT`, `bazaar_trades.trade_tax` 독립 컬럼 분리)

## 3. 아키텍처·동시성·복구 경계
- **스레드 경계**:
  - `SuitService`의 모든 DB 작업은 `Suit.ioScope`(`Dispatchers.IO`)에서 실행한다 (`INV-THR-001`).
  - 인벤토리 삽입(`InventoryDelivery.insertUpTo`), 흉갑 슬롯 제거(`SuitDeathListener`), 비행 물리(`SuitFlightController`), 안전구역(`MothershipSafezone`)은 모두 서버 스레드(`server.execute` 또는 서버 틱/이벤트)에서만 수행한다 (`INV-THR-002`).
  - 비동기 지급 완료 후에는 `BazaarCoordinator.runOnValidatedPlayer`로 동일 플레이어 세션을 재검증한다 (`INV-THR-003`).
- **DB 트랜잭션 / 잠금 경계**:
  - `SuitService.purchaseSuit`: `SELECT balance FROM users WHERE uuid = ? FOR UPDATE` 후 잔고 차감 및 `suits` + `suit_events` 단일 트랜잭션 생성.
  - `SuitService.reserveSuitDelivery`: `SELECT model_id FROM suits WHERE suit_uuid = ? AND owner_uuid = ? AND status = 'ACTIVE' AND delivery_status = 'AVAILABLE' FOR UPDATE`로 잠금 후 단일 토큰 발급.
  - `SuitService.finishSuitDelivery`: `delivery_token` 검증 후 `delivered == false`이면 `AVAILABLE` 복귀, `delivered == true`이면 `DELIVERED` 확정 + `SuitEventType.DELIVERED` 기록.
  - `SuitService.destroySuitOnDeath`: `SELECT status FROM suits WHERE suit_uuid = ? FOR UPDATE`로 잠금 후 1회만 `DESTROYED` 전이.
- **장애·재시작 복구**:
  - 구매/지급 중 세션 이탈 또는 인벤토리 레이스로 삽입 실패 시 `AVAILABLE`로 복귀되어 `/suit claim`으로 유실 없이 수령 가능하다 (`INV-INST-004`).
  - 삽입 후 DB 확정 전 크래시로 고착된 `DELIVERING` 슈트는 `StaleDeliveryMonitor`가 읽기 전용으로 탐지하며 자동 재지급 없이 `/suit admin stale list|resolve`로 수동 처리한다 (`INV-CNC-005`).

## 4. 영향받는 불변조건 및 추적표 (Traceability)

| Requirement / INV ID | 구현 함수 / 컴포넌트 | Exposed / SQL 경계 | 검증 테스트 |
|---|---|---|---|
| REQ-P2-002 / INV-CNC-002, INV-CONS-004 | `SuitService.purchaseSuit`, `SuitCommand` | `users FOR UPDATE`, `balance >= 0`, `suits` INSERT | `` `INV-CNC-002 and INV-CONS-004 concurrent suit purchases cannot overdraw user balance` `` |
| REQ-P2-002 / INV-CNC-003, INV-CNC-004, INV-INST-004 | `SuitService.reserveSuitDelivery`, `finishSuitDelivery`, `SuitCommand.deliverReservedSuit` | `suits` `owner_uuid` + `delivery_status = 'AVAILABLE'` `FOR UPDATE`, `delivery_token` + `DELIVERING` `FOR UPDATE` | `` `INV-CNC-003 and INV-CNC-004 and INV-CNC-005 concurrent suit delivery reservation issues single token, blocks non-owner, and releases zero-delivery fallback` `` |
| REQ-P2-002 / INV-CNC-005 | `SuitService.findStaleSuitDeliveries`, `resolveStaleSuitDelivery`, `StaleDeliveryMonitor` | `delivery_status = 'DELIVERING'` read-only audit + manual UPDATE | `` `INV-CNC-005 stale suit DELIVERING is detected without auto-reissue and resolved manually` `` |
| REQ-P2-003 / INV-CONS-001 | `SuitService.destroySuitOnDeath`, `SuitDeathListener` | `suits FOR UPDATE`, `ACTIVE -> DESTROYED`, `suit_events` | `` `INV-CONS-001 concurrent permadeath triggers transition ACTIVE to DESTROYED at most once` `` |
| REQ-P2-004 | `ImpulseThrusterPhysics`, `SuitFlightController`, `MothershipSafezone` | 순수 물리/지연 방열/제곱거리 판정 | `ImpulseThrusterPhysicsTest` (4/4) |
| REQ-P2-005 / INV-CONS-005 | `BazaarService.instantBuy`, `instantSell`, `BazaarPricingConfig.PHASE2_DEFAULT` | `bazaar_trades.trade_tax`, `chk_trades_storage_fee_bounds` | `` `INV-CONS-005 Phase 2 vertical slice loop - 2 percent trade tax, fee cap, suit purchase, delivery, and permadeath` `` |

## 5. UX / 명령어
- `/suit buy`: 사전 인벤토리 빈 슬롯 1칸 검사 후 슈트 구매 및 3단계 지급
- `/suit claim`: 미지급(`AVAILABLE`) 대기 슈트 순차 수령
- `/suit impulse`: 흉갑 장착 중 Impulse 추진 도약 (또는 공중 웅크리기 점프)
- `/suit info`: 현재 장착 슈트의 UUID·연료·발열·충전 스택 및 최근 슈트 이력 조회
- `/suit admin mint` (OP): 테스트/관리용 슈트 직접 발급
- `/suit admin stale list` / `/suit admin stale resolve <suitUuid> <confirm|reopen>` (OP): stale `DELIVERING` 슈트 조회 및 수동 복구

## 6. 스키마 변경 및 롤백 계획
- **적용 마이그레이션**: `src/main/resources/db/migration/V3__create_suits_table.sql`
  - 신규 테이블: `suits`, `suit_events`
  - 기존 테이블 확장: `bazaar_trades.trade_tax BIGINT NOT NULL DEFAULT 0` 및 `chk_trades_storage_fee_bounds` 제약 갱신
- **롤백 SQL (비상 롤백 시 수동 실행)**:
  ```sql
  ALTER TABLE bazaar_trades DROP CONSTRAINT IF EXISTS chk_trades_storage_fee_bounds;
  ALTER TABLE bazaar_trades DROP COLUMN IF EXISTS trade_tax;
  ALTER TABLE bazaar_trades ADD CONSTRAINT chk_trades_storage_fee_bounds CHECK (storage_fee >= 0 AND storage_fee <= total_price);
  DROP TABLE IF EXISTS suit_events;
  DROP TABLE IF EXISTS suits;
  ```
