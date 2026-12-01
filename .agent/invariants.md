# Suit Domain Invariants

경제·인벤토리·주문·정산 변경은 아래 불변조건을 의무적으로 보존한다. ID는 안정적인 추적 키이며 의미를 다른 규칙으로 재사용하지 않는다. 변경 작업은 관련 ID를 스펙, 구현 주석 또는 테스트 이름, 추적표에 기록한다.

상태 표기: **VERIFIED** = 전용 테스트가 실행 가능한 형태로 존재, **PARTIAL** = 구현 또는 일부 테스트만 존재, **MISSING** = 요구된 구현/테스트 경계가 없음. 현재 공식 상태는 하단 `## Implementation and test traceability` 추적표(`2026-11-30` Phase 3A-1 재설계 구현·검증 기준: **28/28 VERIFIED**)를 따르며, `.agent/audit/2026-09-06-bazaar-rules-vs-code.md`는 초기 감사 기준선과 해결 이력을 보존한다.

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

## Suit carrier, armory & cipher boundaries (Phase 2.5+)

- **INV-SPEC-IMMUTABLE — Mint-time spec immutability**: 발급 시 캐리어(`CUSTOM_DATA["suit"].baked_spec`) 및 물리 코어·부품(`CUSTOM_DATA["suit_part"]`)에 박제된 스펙과 출하 시 DB 스냅샷(`suits.baked_spec_json` 등)은 이후 설계도(`suit_blueprints`)나 부품 정의(`suit_part_definitions`) 개정·단종에 의해 변이되지 않는다.
- **INV-CIPHER-KEY — Physical cipher key authorization**: 비암호화(`encryption_uuid = null`) 슈트는 자유 기동하며, 암호화된 슈트는 동일 `encryption_uuid`의 물리 `CipherKeyItem`을 소지한 착용자만 기동·무장·아머스탠드 재착용할 수 있다. Rekey 역시 활성 키 소지 시에만 허용된다.
- **INV-CORE-ONCE — Single-use suit core promotion**: 거래 가능한 물리 코어(`suit_cores.core_uuid`)는 `FOR UPDATE` 잠금 및 `suits.core_uuid` 부분 유니크 인덱스 하에 최대 한 기의 슈트로만 승격·조립될 수 있으며, 복제된 코어 아이템으로 두 기 이상의 슈트를 생성·동시 가동할 수 없다.
- **INV-PART-CONSERVATION — Armory physical part & armor conservation**: 무기고 워크벤치에 투입된 물리 코어·기능 부품·4부위 실물 갑옷은 DB 커밋 없이 소멸하거나 무료 복제되지 않는다. GUI 종료·취소·DB 실패 시 미적용 투입 아이템은 100% 반환되며, `MUTABLE_AT_ARMORY` 슈트의 `RECOVERABLE` 부품은 탈착 시 원형 빈티지 아이템으로 회수되고, `SEALED_ON_SHIP` 슈트는 출하 후 변경이 차단된다.
- **INV-COMBAT-HUD-SAFE — Zero-inventory-mutation combat mode**: 전투 모드(`웅크리기+F`) 핫바 오버레이는 실제 플레이어 야생 인벤토리(슬롯 0~8)를 변경하지 않는 가상 패킷 투영으로만 동작하며, 해제·인벤토리 오픈·사망·접속 종료·서버 크래시 시에도 야생 아이템의 증발이나 복사가 발생하지 않는다.
- **INV-DEATH-LOOT-ONCE — Single-shot core permadeath & salvage loot**: 착용 중 확정 사망(`ServerPlayer.die` `HEAD`) 시 코어(`suit_uuid`)만 `ACTIVE -> DESTROYED`로 1회 영구 파괴되며, 장착 중이던 4부위 실물 갑옷과 `RECOVERABLE` 기능 부품은 바닐라 방어구 드롭과 중복되지 않게 정확히 1회만 전리품으로 드롭된다.

## Implementation and test traceability

> 2026-12-01 MC 26.3 클린 베이스 기준 현행화 (Phase 0~3A-1.5 + CRITICAL C-1, C-3~C-9 + HIGH H-1~H-10 보안 하드닝 **28/28 `VERIFIED`**, 격리 PostgreSQL `22개 스위트 100/100 통과, 0 skipped`).

| Invariant | 주요 구현 경계 | DB/동시성 경계 | 현재 테스트 | 상태 |
|---|---|---|---|---|
| INV-IDN-001 | `PlayerJoinListener`, `BalanceCommand`, `BazaarCommand`, `BazaarCoordinator`, `SuitCommand` (`playerOrException.uuid`) | `users.uuid` PK, owner UUID predicate | 정적 확인 + 통합 테스트 | VERIFIED |
| INV-IDN-002 | `BazaarService`: maker UUID만 사용 | persisted order/settlement | `BazaarPostgresConcurrencyIntegrationTest` (offline BUY/SELL maker) | VERIFIED |
| INV-IDN-003 | `bazaar_orders` 영속 상태 | 재시작/재접속 시 활성 주문 유지 | `BazaarPostgresConcurrencyIntegrationTest` (DB 풀 재접속 테스트) | VERIFIED |
| INV-IDN-004 | `BazaarService` matching 경로에 player 조회 없음 | persisted UUID | `BazaarPostgresConcurrencyIntegrationTest` | VERIFIED |
| INV-CONS-001 | `BazaarService` (trade+settlement 단일 트랜잭션), `SuitService.destroySuitOnDeath` (`suit_events`) | 단일 PostgreSQL transaction + CHECK | `BazaarPostgresConcurrencyIntegrationTest`, `SuitPostgresConcurrencyIntegrationTest`, `Phase25PostgresIntegrationTest` | VERIFIED |
| INV-CONS-002 | `placeBuyOrder`, `cancelOrder` | user/order `FOR UPDATE` | `BazaarPostgresConcurrencyIntegrationTest` (부분 체결 후 취소, 동시 BUY) | VERIFIED |
| INV-CONS-003 | `placeSellOrder`, `consumeEscrowLedger`, `releaseEscrowLedger` | `bazaar_escrow_ledger` + order `FOR UPDATE` + CHECK | `BazaarPostgresConcurrencyIntegrationTest` (overfill, match-vs-cancel, partial cancel) | VERIFIED |
| INV-CONS-004 | `V1`/`V2`/`V3`/`V4` PostgreSQL `CHECK`, `BazaarService` (`affordableQty` `Long` 클램핑 `H-6`, `getOrderBookSummary` `BIGINT→Long` `H-7`), `SuitService` | `balance >= 0`, `0 <= filled <= initial`, `suits` fuel/heat/delivery/revision CHECK, `FOR UPDATE` | `DatabasePostgresIntegrationTest`, `BazaarPostgresConcurrencyIntegrationTest`, `SuitPostgresConcurrencyIntegrationTest`, `HighSecurityBazaarPostgresIntegrationTest` | VERIFIED |
| INV-CONS-005 | `insertTrade` (`storage_fee` + `trade_tax` from `pricingProvider`) + maker settlement + taker result | 단일 matching transaction, fee cap CHECK | `BazaarPostgresConcurrencyIntegrationTest`, `SuitPostgresConcurrencyIntegrationTest`, `Phase25PostgresIntegrationTest` (동시 세율·보관료 변경 경쟁) | VERIFIED |
| INV-CONS-006 | `finishItemDelivery` + child remainder settlement, `SuitService.finishSuitDelivery` | `initial_item_amount`, `parent_settlement_id`, token + `FOR UPDATE`, `suit_events` | `BazaarPostgresConcurrencyIntegrationTest`, `SuitPostgresConcurrencyIntegrationTest` | VERIFIED |
| INV-CNC-001 | `lockActiveOrders`, `cancelOrder` | 동일 order `FOR UPDATE` + `status = 'ACTIVE'` | `BazaarPostgresConcurrencyIntegrationTest` (BUY/SELL 60회 match-vs-cancel), `Phase25PostgresIntegrationTest` | VERIFIED |
| INV-CNC-002 | `BazaarService`, `SuitService.purchaseSuit` | `users` `FOR UPDATE` | `BazaarPostgresConcurrencyIntegrationTest` (동시 10품목 BUY), `SuitPostgresConcurrencyIntegrationTest` (15스레드 동시 슈트 구매) | VERIFIED |
| INV-CNC-003 | `reserveItemSettlement`, `finishItemDelivery`, `SuitService.reserveSuitDelivery`, `finishSuitDelivery` | owner+AVAILABLE, token+DELIVERING `FOR UPDATE` | `BazaarPostgresConcurrencyIntegrationTest`, `SuitPostgresConcurrencyIntegrationTest` (25스레드 동시 슈트 예약/복귀) | VERIFIED |
| INV-CNC-004 | cancel/claim/reserve/suit-reserve owner UUID + delivery token | UUID/token SQL predicate | `BazaarPostgresConcurrencyIntegrationTest`, `SuitPostgresConcurrencyIntegrationTest` (타인 예약 차단) | VERIFIED |
| INV-CNC-005 | conditional coin/item/suit claim, `findStaleDeliveries`, `findStaleSuitDeliveries`, `resolveStale*` | status/token `FOR UPDATE`, 자동 재지급 금지 | `BazaarPostgresConcurrencyIntegrationTest`, `SuitPostgresConcurrencyIntegrationTest` (stale DELIVERING 감시 및 수동 복구) | VERIFIED |
| INV-INST-001 | `BazaarCoordinator.instantBuy`, `SuitCommand` (`/suit buy`) + `InventoryDelivery.canFitAll` | DB 호출 전 서버 스레드 36칸 검사 | `InventoryDeliveryTest` | VERIFIED |
| INV-INST-002 | `BazaarCoordinator.instantBuy` + `InventoryDelivery.canFitAll` | 용량 부족 시 DB 변경 전 전체 거부 | `InventoryDeliveryTest` | VERIFIED |
| INV-INST-003 | `InventoryDelivery.calculateCapacity` | 36칸 부분스택·컴포넌트 일치·maxStackSize | `InventoryDeliveryTest` | VERIFIED |
| INV-INST-004 | `BazaarService.instantBuy`(원자적 `DELIVERING` 예약 `H-9`), `BazaarCoordinator` (`deliverOrFallback` 커밋 확정 후 안내·`users` FK 자동 보강 `H-8`, 종료 중 차단 `H-9`), `SuitService.finishSuitDelivery(..., false)` + `/suit claim` | `DELIVERING`/`AVAILABLE` 영속 보존 | `InventoryDeliveryTest`, `BazaarPostgresConcurrencyIntegrationTest`, `SuitPostgresConcurrencyIntegrationTest`, `HighSecurityBazaarPostgresIntegrationTest` | VERIFIED |
| INV-INST-005 | `BazaarCoordinator.instantSell`/`placeSellOrder` (`isActiveItem` 선검증 후 인벤토리 차감 `H-8`) + `InventoryDelivery.removeExact` + `BazaarService.instantSell` | 실제 체결량 대금 즉시 지급, 미체결분 반환/정산 | `InventoryDeliveryTest`, `BazaarPostgresConcurrencyIntegrationTest`, `HighSecurityBazaarPostgresIntegrationTest` | VERIFIED |
| INV-THR-001 | `Suit.ioScope`, `DatabaseHandle.dbQuery`, `ServerSessionGuard.checkNotOnBoundServerThread`, `DynamicParameterRegistry`, `SuitBlueprintRegistry`, `StaleDeliveryMonitor`, `SuitService` | 바인딩된 서버 스레드 차단 + `AtomicReference` 무잠금 스냅샷 + `Dispatchers.IO` | `SuitBootstrapTest`, `DatabasePostgresIntegrationTest`, `SuitPostgresConcurrencyIntegrationTest`, `ServerSessionGuardTest`, `ServerThreadSessionPostgresIntegrationTest`, `Phase25PostgresIntegrationTest` | VERIFIED |
| INV-THR-002 | `ServerSessionGuard`, `PlayerJoinListener`, `BazaarCoordinator`, `SuitCommand`, `SuitDeathListener`, `SuitFlightController`, `MothershipSafezone`, `Bazaar*Gui`, `ServerGamePacketListenerCombatMixin` | server thread / `server.execute` / `ensureRunningOnSameThread` 직후 주입 | `ServerSessionGuardTest`, `ServerThreadSessionPostgresIntegrationTest`, `Phase25CarrierAndCipherTest`, `WorkbenchSessionAndDetachTest` | VERIFIED |
| INV-THR-003 | `ServerSessionGuard` (`isLivePlayerSession`, `isSameActiveSession`, `runOnValidatedSession`, `runWithSessionCheck`), `PlayerJoinListener`, `BazaarCoordinator`, `SuitCommand`, `SuitArmorySubcommand`, `SuitArmoryGui` | 세션 객체 참조 동일성(`===`) + 생존·접속 상태(`isAlive && !isDeadOrDying && !hasDisconnected && !isRemoved`) 재검증(`C-7`) | `ServerSessionGuardTest`, `ServerThreadSessionPostgresIntegrationTest`, `CriticalSecurityHardeningTest` | VERIFIED |
| INV-SPEC-IMMUTABLE | `SuitCarrierCodec`, `SuitBlueprintCodec`, `SuitBlueprintRegistry`, `ExosuitCarrierItem`, `SuitService` | `CUSTOM_DATA["suit"].baked_spec` 발급 박제, `suit_blueprints` 개정·단종 격리 | `Phase25CarrierAndCipherTest`, `Phase25PostgresIntegrationTest` | VERIFIED |
| INV-CIPHER-KEY | `CipherKeyItem`, `CipherKeyAuthorization`, `ExosuitCarrierItem.use`, `ArmorSlotCipherMixin`, `SuitDeathListener`, `SuitCipherSlot`, `SuitCipherOperations`, `SuitCipherSubcommand`, `SuitFlightController`, `SuitWeaponController`, `SuitDefenseMitigation`, `WorkbenchInventory`, `SuitArmoryGui` | 메인 36칸/오프핸드 `encryption_uuid` 일치 검증(우클릭·아머슬롯 착용·기동·무장·방호·무기고 재튜닝·사망 분해 차단 `C-1`), 1회 해독 완료 중복 차단, Rekey 소유권·인벤토리 사전 검사 | `Phase25CarrierAndCipherTest`, `SuitCipherOperationsTest`, `WorkbenchSessionAndDetachTest`, `CriticalSecurityHardeningTest` | VERIFIED |
| INV-CORE-ONCE | `SuitArmoryService`, `SuitCoreItem`, `V5`/`V6` `suit_cores`↔`suits` 상호 `DEFERRABLE` 복합 FK + `uq_suits_core_uuid` + `uq_suit_cores_assembled_suit_uuid`, `ActiveSuitOwnershipTracker`, `SuitFlightController` (`SuitReconcileState`) | 거래 허용 물리 코어 + `suit_cores` `FOR UPDATE` + 양방향 1:1 복합 FK + `DESTROYED` 엄격 CHECK + 첫 틱 `PENDING` 대조/커서 소거/미등록 UUID 가동 차단(`C-3`) | `SuitArmoryPostgresConcurrencyIntegrationTest`, `ArmoryCommitAtomicityPostgresIntegrationTest`, `WorkbenchSessionAndDetachTest`, `CriticalSecurityHardeningTest` | VERIFIED |
| INV-PART-CONSERVATION | `ArmoryStationBlock`, `ArmoryWorkbenchSession`(`WorkbenchEscrow`/`Inventory`/`Assembler`/`DetachAccounting`), `ArmoryCommitCoordinator`, `SuitArmoryGui`, `ArmoryDeliveryModels`(`TunedSuitCarrier` `runtimeState`/트림/리비전 보존 `H-1`), `SuitArmoryService`, `Suit`(`isShuttingDown` `H-9`), `V6` `armory_deliveries` | 명시적 `EDITING→COMMITTING→COMMITTED/ABORTED` 상태 머신, 단일 TX 조립/튜닝(`tuning_count` CAS)/코어구매 + 만석/로그아웃/종료(`SERVER_STOPPING` 선플러시·드레인 `C-5`)/사망(`keepInventory` 분기 드롭·`ROLLBACK_ESCROW` `C-6`, DB 확정 후 안내 `H-8`) 보존 | `SuitArmoryAndWeaponTest`, `SuitArmoryPostgresConcurrencyIntegrationTest`, `WorkbenchSessionAndDetachTest`, `ArmoryCommitAtomicityPostgresIntegrationTest`, `CriticalSecurityHardeningTest`, `CriticalSecurityPostgresIntegrationTest`, `HighSecurityHardeningTest` | VERIFIED |
| INV-COMBAT-HUD-SAFE | `SuitCombatModeController`, `ServerGamePacketListenerCombatMixin`, `LivingEntityHurtMixin`(`hurtServer` 직접 감쇠 `H-3`·전투 태그 `H-2`), `EquippableSwapMixin`/`ArmorSlotCipherMixin`(`mayPickup` 전투·공중 탈착 차단 `H-2`/`H-5`), `SuitFlightController`(3초 착용 워밍업·`/suit impulse` OP 제한 `H-5`), `ImpulseThrusterPhysics`(과열 사전 차단·70% 히스테리시스 `H-4`), `SuitWeaponController`(`indirectMagic` PvP/팀 준수·AoE 벽 차폐/관전자 제외·재접속 쿨타임 유지 `H-10`) | `웅크리기+F` 서버사이드 가상 핫바, `hurtServer` 비재귀 방호 감쇠, 10초 전투·공중 탈착 잠금 및 3초 기동 워밍업, 과열 70% 히스테리시스, 무기 PvP/차폐/쿨타임 영속 | `SuitArmoryAndWeaponTest`, `WorkbenchSessionAndDetachTest`, `CriticalSecurityHardeningTest`, `HighSecurityHardeningTest` | VERIFIED |
| INV-DEATH-LOOT-ONCE | `ServerPlayerDeathMixin`, `SuitDeathListener`(`launchDbConfirmedSalvage`), `SuitService.destroySuitOnDeath` (`ensureUserRow` + `suit_cores.destroyed_at`) | `ServerPlayer.die` `HEAD`에서 `CHEST` 선제거 후 PostgreSQL `ACTIVE→DESTROYED` 확정(`true`) 시에만 4부위 갑옷/`RECOVERABLE` 부품 1회 드롭(`C-4`), `users` FK 자동 보강 및 미인가 암호 슈트 자살 분해 차단(`C-1`) | `SuitArmoryAndWeaponTest`, `SuitArmoryPostgresConcurrencyIntegrationTest`, `SuitPostgresConcurrencyIntegrationTest`, `ArmoryCommitAtomicityPostgresIntegrationTest`, `CriticalSecurityHardeningTest`, `CriticalSecurityPostgresIntegrationTest` | VERIFIED |

`SUIT_TEST_DB_*`가 없으면 PostgreSQL 통합 테스트는 skip되며 그 실행에서는 미검증으로 보고한다.

