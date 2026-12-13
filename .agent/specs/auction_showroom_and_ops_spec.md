# Feature Spec: 비대체 경매장 · 슈트/건축 전시장 · 국고 수수료 통합 · 운영/수령함 3종 (`ADR-027`)

- **상태**: Phase 1 (`W1`–`W6`) Implemented & Verified / Phase 2 (`W7`–`W9`, `:suit-construction`) Deferred (`ADR-027`, `feature/auction-showroom-and-ops`)
- **작성일**: `2026-12-13`
- **관련 로드맵 마일스톤**: **Phase 1** (`M5` / 시즌 1 운영·경제 기반) & **Phase 2** (`:suit-construction` 16번째 독립 Feature JAR)
- **제약 준수**: **신규 Mixin `0`건 (`ADR-026` 29종 동결 유지)** · 순수 JDBC `SuitTransaction` (`ADR-025`) · 모듈별 독립 Flyway + 롤백 SQL (`ADR-007`, `ADR-017`) · `INV-MOD-001` 3계층 DAG 엄수
- **선행 문서**: [AGENTS.md](../../AGENTS.md), [STRUCTURE.md](../../STRUCTURE.md), [architecture.md](../architecture.md), [invariants.md](../invariants.md), [expansion_systems_spec.md](expansion_systems_spec.md), [orbital_security_and_cataclysm_spec.md](orbital_security_and_cataclysm_spec.md), [decisions.md](../memory/decisions.md)

---

## 1. 목적 및 단계별 범위 (2-Phase Roadmap)

바자(`:suit-economy`)는 동일 규격 대량 원자재(광물·작물·일반 부품)의 오더북·즉시 체결에 최적화되어 있으며, [`BazaarItemResolver`](../../suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarItemResolver.kt)는 `suit:exosuit_carrier`, `suit:cipher_key`, `suit:suit_core`, `suit:suit_part`, `suit:sf_weapon`, `suit:sf_ammo`, `suit:nbt_storage` 등 비대체·고유 NBT 자산을 의도적으로 거부한다.

본 스펙은 **비대체 자산 전용 경매장**, **GUI 밖 물리/시각 전시장**, **모선 내 경제 수수료의 모선 공공 국고(`mothership_treasury`) 귀속**, 그리고 **하이픽셀형 실전 운영·UX 보강 3종**을 기존 아키텍처 불변조건(`INV-*`) 위에 통합한다. *(참고: 중복 `suit_uuid` 런타임 사용 차단은 이미 [`ActiveSuitOwnershipTracker`](../../suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWornStateRegistry.kt)에서 구현되어 있으므로 신규 스캐너에서 제외한다.)*

### 1.1. 1단계 (`Phase 1`: 운영 3종 + 국고 수수료 통합 + 경매장 + 슈트 럭셔리/트렌드 전시장 + 2단계 SPI)
1. **운영 · UX 보강 3종**
   - **Discord 경제 이상치 경보 (`OpsEconomyAnomalyMonitor`)**: 5분 주기 `readOnlyJdbc` 이상 거래·자산 급증 탐지 → 60분 중복 억제 후 `:suit-discord` 스태프 Outbox 경보 (**경보 전용 — 자동 밴·자동 서킷 브레이커 트립 전면 금지**).
   - **원장 통합 조회 커맨드 (`/ops audit <player> [days]`)**: `bazaar_trades`·`bazaar_settlements`·`auction_listings`·`auction_bids`·`ops_sanctions`·`storage_sanction_audit`·`suit_events`·`guild_membership_history`·`OpsAuditContributorPort`를 단일 타임라인으로 요약.
   - **통합 수령함 (`/claim` + `/menu` 연동, "Jerry"식 단일 창구)**: `bazaar_settlements`·`auction_deliveries`·`storage_deliveries`·`suits(delivery_status)`·`armory_deliveries` 대기 자산을 `UnifiedClaimPort` SPI로 집계하여 한 GUI(`UnifiedClaimGui`)에서 조회 및 각 도메인 안전 수령 파이프라인(`AVAILABLE → DELIVERING → DELIVERED`)으로 위임 회수.
2. **모선 국고 수수료 일원화 (`mothership_treasury`)**
   - 모선 내 경제 시스템의 수수료·세금은 영구 소각 대신 **모선 공공 국고(`mothership_treasury('MAIN')`)**로 귀속(`MothershipTreasuryPort` 미로드 테스트/부분 기동 환경에서는 소각 폴백).
   - **바자**: 핫패스 `instantBuy`/`instantSell` TX의 `'MAIN'` 싱글톤 행 경합을 피하기 위해 `bazaar_treasury_sweeps` 커서 테이블을 두고 주기적·멱등 배치 스윕으로 `bazaar_trades(trade_tax + storage_fee)`를 국고에 적립(재시작 무손실).
   - **경매장 · 전시장**: 등록 수수료·낙찰세(2%)·전시 홍보비를 각 단일 TX 내부 전역 락 DAG 순서로 국고에 즉시 적립.
3. **비대체 경매장 (`Auction House`, `:suit-economy`, `/ah` · `/auction`)**
   - **`BIN` (정가 즉시 구매) + `AUCTION` (입찰 경매 + 마감 60초 내 입찰 시 스나이핑 방지 연장)** 동시 지원.
   - **잡템/NBT 스팸 차단**: Suit/Polymer 비대체 자산 + 인챈트/명명/고유 데이터 보유 바닐라 장비·책·희귀템만 허용하고, 일반 무수정 잡템·바자 활성 품목·암호화 슈트·`suit:cipher_key`·내용물 있는 상자/셜커/번들/`suit:nbt_storage`·소실/귀속 저주·16 KiB 초과 NBT를 거부.
   - **의회(`COUNCIL`) 동적 가버넌스**: `auction.*` 파라미터(`access_tier = 'COUNCIL'`)로 선차감 등록 수수료(최소비 `100` + 기간·가격 비례 1~3%, 유찰/취소 미환불)·낙찰세(`2%`)·개인 동시 활성 `5`칸·24시간 누적 `20`회·기간 `12/24/48/72h`를 의회 투표·행정으로 유동 조절.
   - **정렬·카테고리·검색 완비 `sgui`**: `CATEGORY` (`ALL`, `SUIT`, `WEAPON`, `TOOL_ARMOR`, `BLUEPRINT_SLB`, `BUILDING_BPC`, `MISC`), `MODE` (`ALL`, `BIN`, `AUCTION`), `SORT` (`ENDING_SOON`, `PRICE_ASC`, `PRICE_DESC`, `MOST_BIDS`, `NEWEST`), `SuitInputGui` 키워드 검색 및 스펙 상세 로어 제공.
4. **모선 슈트 럭셔리 전시장 & 트렌드/추천 메타 부스 (`:suit-mothership` + `:suit-exosuit`)**
   - GUI 밖 모선 공간에 **물리 전시 부스 8~12석**을 두고, 초과 유료 전시 매물은 부스 인접 GUI(또는 부스 우클릭 사이클)로 홀로그램/진열 모델을 교체 관람하는 하이브리드 구조.
   - **듀얼 전시 트랙**:
     - **Track A (유료 럭셔리 경매 전시)**: 경매가 기준 충족 + 추가 전시비(`mothership_treasury` 귀속) 납부 시 입성(가격/최신 순 상위 물리 부스 + 전체 목록 전환). 한정 생산 부품·고확률 강화/특수 세팅 완제품 경매 유입에 집중.
     - **Track B (트렌드 · 시스템/의회 추천 메타 전시)**: 실거래/채택 상위 인기 슈트 조합(자동 집계) 및 의회/운영 지정 추천 메타 슈트를 상시 전시. **따라 만들 수 있는 일반 슈트 특성상, 관람 시 해당 슈트의 [`SLB1:`](../../suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitLoadoutBlueprint.kt) 로드아웃 청사진 가져오기 및 부품별 바자 시세 합산 조회**를 즉시 제공해 구매·직접 제작 선택지를 함께 활성화.
   - **시각 전용(Visual-Only) + `0` Mixin**: 클릭(`UseEntityCallback`) 시 `AuctionHouseGui` 상세 매물/입찰/SLB1 뷰어만 열며, 아이템 추출·파괴·픽업 가능성을 구조적으로 0으로 봉쇄.

### 1.2. 2단계 (`Phase 2`: `:suit-construction` 16번째 독립 JAR — BPO/BPC & 모선 외부 홀로그램 탐방장)
1. **건축 청사진 원작자 BPO / 시공 사본 BPC 라이선스 모델 (`INV-CST-002`)**
   - 건축가는 자신의 건축 청사진 **원본 마스터(BPO, `construction_blueprints`)**를 계정에 영구 보유하고, **`재복사 불가(no_reexport = TRUE)` 시공 사본(BPC, `construction_blueprint_editions`, 선택적 한정판 에디션 `#k/N`)**을 발행해 경매장에 출품·거래.
   - 구매자 BPC는 자동 시공·미리보기에는 사용 가능하나 BPO 복제·재발행·추출이 원천 금지되어 원작자 수익 모델을 보호.
2. **모선 외부 건축 "홀로그램" 탐방장 (`Mothership Exterior Building Showcase Pads`)**
   - **엔티티 홀로그램 미사용 (랙·클라이언트 부하 방지)**: 대량의 `BlockDisplay` 엔티티 대신, 모선 외부의 `SAFE_HARBOR` + `ADMIN_PUBLIC` 보호구역 내 지정된 **공용 물리 탐방 패드**에 **실제 블록**을 틱당 버짓(예: 64~128 blocks/tick)으로 배치·교체하고 탐방자는 걸어다니며 구경("홀로그램 전시장" 컨셉).
   - **기반암 수준 무파괴 (`0` 신규 Mixin)**: 기존 [`:suit-zone` 20종 Mixin](../../suit-zone/src/main/resources/suit-zone.mixins.json) 보호구역(`BLOCK_BREAK`, `BLOCK_PLACE`, `EXPLOSION`, `PISTON`, `FLUID`, `HOPPER`, `USE_BLOCK` 전면 차단)을 그대로 사용해 패드 위 모든 블록이 사실상 기반암 상태로 잠기며, **배치 전 정화 팔레트(컨테이너/커맨드블록/포탈/베드/레드스톤 출력/드롭 블록 제거 또는 비기능 치환)**를 거쳐 복사·약탈·틱 랙 가능성을 제거.
   - **듀얼 트랙**: 유료 경매 출품 건축물 패드(순환/부스 선택 로드) + 인기/의회 추천 건축물 상시 전시 패드를 함께 운영.

---

## 2. 모듈 DAG & SPI 경계 (`INV-MOD-001`, `ADR-017`, `ADR-026`)

> `:suit-economy`, `:suit-ops`, `:suit-discord`, `:suit-storage`, `:suit-news-quest`와 `:suit-exosuit`, `:suit-planets`, `:suit-construction` 사이의 컴파일/런타임 상호 비의존성을 유지한다.

```text
                       ┌──► :suit-ops (7th breaker GATE_AUCTION_TRADING, Anomaly Monitor, /ops audit)
                       ├──► :suit-discord (Staff Outbox Alert Receiver)
:suit-core ────────────┼──► :suit-economy (Auction House, Sweep->Treasury, Market GUI)
  (UnifiedClaimPort,   ├──► :suit-mothership (Treasury Routing, Suit Showroom, Showcase SPI Impl)
   AuctionItemInspector,├──► :suit-exosuit (Suit/Core/Part/SLB1 Inspector Impl)
   AuctionShowcasePort,├──► :suit-combat (SfCombatItems Inspector Impl)
   OpsAuditContributor)└──► :suit-construction [Phase 2] (BPO/BPC, Exterior Pad Showcase)
```

| 모듈 | 신규/변경 SPI & 컴포넌트 | 소유 DB 마이그레이션 (모듈별 독립 Flyway + 롤백 SQL) | Mixin 변경 |
|---|---|---|---|
| **`:suit-core`** | `UnifiedClaimPort`, `AuctionItemInspectorPort`, `AuctionShowcasePort`, `OpsAuditContributorPort`, `OpsAlertSink`/`EconomyAnomalyAlert`, `OpsCircuitBreakerGate.GATE_AUCTION_TRADING`, `SuitMenuGuis`(`/claim` 등록), `SuitClaimCommand` | 없음 (`core V2` 유지) | `0` (`HelpCommandMixin` 유지) |
| **`:suit-economy`** | `AuctionService`, `AuctionEligibilityGuard`, `AuctionSqlSupport`, `BazaarTreasurySweepService`, `AuctionHouseGui`, `/ah`, `StaleDeliveryAuditor("auction-delivery")`, `UnifiedClaimPort("bazaar"|"auction")` | **`economy V3`** (`auction_listings`, `auction_bids`, `auction_deliveries`, `bazaar_treasury_sweeps`, `auction.*` `COUNCIL` 파라미터) + rollback | `0` |
| **`:suit-mothership`** | `MothershipShowroomService`, `MothershipSuitShowroomRuntime`, `MothershipCommand`(`/hub showroom`), `AuctionShowcasePort` 구현 | **`mothership V5`** (`mothership_showroom_slots`, `mothership_showroom_curated`, `showroom.*` 파라미터) + rollback | `0` |
| **`:suit-exosuit`** | `ExosuitAuctionInspector`(무기·코어·파츠·SLB1 검사 & 럭셔리 스냅샷), `UnifiedClaimPort("suit"|"armory")` | 없음 (`exosuit V5` 유지) | `0` (`5`종 유지) |
| **`:suit-combat`** | `CombatWeaponAuctionInspector` (`SfCombatItems` 검사 및 스탯 요약) | 없음 (`combat V2` 유지) | `0` (`2`종 유지) |
| **`:suit-storage`** | `UnifiedClaimPort("cargo")` (`StorageService` 기존 `reserveAvailableDelivery`/`finishDelivery` 위임) | 없음 (`storage V3` 유지) | `0` (`1`종 유지) |
| **`:suit-ops`** | `OpsEconomyAnomalyMonitor`(5m readOnly 집계 + 60m dedup), `OpsAuditService`(`/ops audit <player> [days]`), `GATE_AUCTION_TRADING` 등록 | **없음 (`ops V1` 유지 — `ops_circuit_breakers` CHECK 없음)** | `0` |
| **`:suit-discord`** | `OpsAlertSink` → `DiscordOutboxWorker` Staff Outbox 연결 | 없음 (`discord V1` 유지) | `0` |
| **`:suit-construction`** *(Phase 2)* | `ConstructionBlueprintService`(BPO/BPC), `SchematicSanitizer`, `MothershipBuildingShowcaseRuntime`, `AuctionItemInspectorPort`, `/build` | **`construction V1`** (`construction_blueprints`, `construction_blueprint_editions`) + rollback | **`0`** (`:suit-zone` 20종 Mixin 재사용) |

---

## 3. 경매장 · 수수료 · 전시장 상세 규칙

### 3.1. 경매 등록 적격성 심사 (`AuctionEligibilityGuard` — Server Thread & Service Layer 이중 검증)

| 분류 | 허용 (`ALLOW`) | 차단 (`DENY` + 사유 안내) |
|---|---|---|
| **Suit / Polymer** | 미암호화(`cipher == UNENCRYPTED`) 및 비파괴(`!destroyed`) `suit:exosuit_carrier`, `suit:suit_core`, `suit:suit_part`, `suit:sf_weapon`, `suit:sf_ammo` *(소매 잡스택은 최소가·수수료로 억제)*, [`SLB1:`](../../suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/SuitLoadoutBlueprint.kt) 종이 청사진, Phase 2 건축 BPC 에디션 | 암호화 캐리어(`cipher.isEncrypted`), `suit:cipher_key`, `suit:nbt_storage`, 파괴됨 표시 캐리어, `construction_blueprint_editions.no_reexport` 위반 재출품 시 제외된 BPO 마스터 |
| **바닐라 아이템** | 인챈트 부여됨, 커스텀 이름/로어, 내구도 외 고유 컴포넌트(`TRIM`, `POTION_CONTENTS` 특수 등), 제작 불가/희귀 품목(`NETHER_STAR`, `ELYTRA`, `BEACON`, `HEART_OF_THE_SEA`, `HEAVY_CORE`, `TRIDENT`, `TOTEM_OF_UNDYING`, `ENCHANTED_GOLDEN_APPLE`, `NETHERITE_UPGRADE_SMITHING_TEMPLATE` 등 서버 화이트리스트) | **바자 활성 품목 중 무수정 순정 스택**(바자로 유도), **소실(`VANISHING_CURSE`)·귀속(`BINDING_CURSE`) 저주**, 내용물 있는 상자/셜커/번들/장식항아리(`BLOCK_ENTITY_DATA`/`CONTAINER`/`BUNDLE_CONTENTS`), `air`, 직렬화 `item_payload_bytes > 16,384 B` |
| **제재·세션** | `server:global#banned`/`trade_frozen` 미해당 + `GATE_AUCTION_TRADING` 미트립 | `banned`/`trade_frozen` 계정 등록/입찰/즉구/취소 차단 (`INV-AUTHZ-001`) + 인벤토리 사전 원자적 제거 후 크래시 대비 `idempotency_key` 3분기 복구 |

### 3.2. 의회(`COUNCIL`) 동적 파라미터 (`system_parameters`, `category = 'AUCTION'`, `access_tier = 'COUNCIL'`)

| `param_key` | 타입 | 기본값 | 허용 범위 | 설명 |
|---|---|---|---|---|
| `auction.min_listing_fee` | `LONG` | `100` | `0..1000000` | 등록 시 최소 선차감 수수료 (코인) |
| `auction.listing_fee_rate_12h` | `DOUBLE` | `0.010` | `0.0..0.25` | 12시간 등록 기준 비례 수수료율 (1.0%) |
| `auction.listing_fee_rate_24h` | `DOUBLE` | `0.015` | `0.0..0.25` | 24시간 등록 기준 비례 수수료율 (1.5%) |
| `auction.listing_fee_rate_48h` | `DOUBLE` | `0.020` | `0.0..0.25` | 48시간 등록 기준 비례 수수료율 (2.0%) |
| `auction.listing_fee_rate_72h` | `DOUBLE` | `0.030` | `0.0..0.25` | 72시간 등록 기준 비례 수수료율 (3.0%) |
| `auction.sales_tax_rate` | `DOUBLE` | `0.020` | `0.0..0.50` | 낙찰/즉시구매 낙찰세 (`CEILING`, 기본 2%) |
| `auction.max_active_per_player` | `INT` | `5` | `1..30` | 계정당 동시 활성 경매 최대 슬롯 수 |
| `auction.max_daily_listings_per_player` | `INT` | `20` | `1..200` | 최근 24시간 내 계정당 최대 등록 횟수 |
| `auction.min_start_price` | `LONG` | `100` | `1..100000000` | 최소 시작가 / BIN 가격 |
| `auction.min_bid_increment_rate` | `DOUBLE` | `0.05` | `0.01..0.50` | 직전 입찰가 대비 최소 상회율 (5%, 최소 +1) |
| `auction.anti_snipe_window_sec` | `INT` | `60` | `0..600` | 마감 직전 스나이핑 연장 감지 창 (초) |
| `auction.anti_snipe_extend_sec` | `INT` | `60` | `0..600` | 스나이핑 감지 시 연장 시간 (초) |
| `auction.anti_snipe_max_total_extend_sec` | `INT` | `1800` | `0..7200` | 누적 연장 상한 (기본 30분) |
| `auction.treasury_share_rate` | `DOUBLE` | `1.0` | `0.0..1.0` | 국고 귀속 비율 (기본 `1.0` = 모선 내 전액 국고 귀속) |
| `bazaar.treasury_share_rate` | `DOUBLE` | `1.0` | `0.0..1.0` | 바자 세금/보관료 모선 국고 스윕 비율 (기본 `1.0`) |
| `showroom.suit_min_price` | `LONG` | `50000` | `0..100000000` | 슈트 럭셔리 전시장 유료 입성 최소 경매가 |
| `showroom.suit_listing_fee` | `LONG` | `2500` | `0..10000000` | 슈트 럭셔리 전시장 추가 전시비 (국고 귀속) |
| `showroom.physical_suit_booths` | `INT` | `10` | `1..32` | 모선 전시장 내 동시 물리 표시 슈트 부스 수 |
| `showroom.building_min_price` | `LONG` | `10000` | `0..100000000` | Phase 2 건축 홀로그램 전시장 최소 경매가 |
| `showroom.building_listing_fee` | `LONG` | `2000` | `0..10000000` | Phase 2 건축 홀로그램 전시비 (국고 귀속) |

- **등록 수수료 계산 공식**: `fee = max(min_listing_fee, CEILING(basePrice * durationRate))` (`basePrice`는 `AUCTION` 시 `starting_price`, `BIN` 시 `bin_price`). 등록 시점 `users`에서 차감해 `mothership_treasury`로 귀속하며, 유찰/취소 시 환불하지 않아 스팸을 억제한다.
- **기간 선택지**: `12h` · `24h` · `48h` · `72h`의 4개 열거형 버킷으로만 허용한다 (`DB CHECK`).

### 3.3. 경매 상태 머신 & 입찰/즉구/정산 불변 규칙
- **listing `status`**: `ACTIVE → SOLD | EXPIRED | CANCELLED`.
  - **취소(`cancelListing`)**: `seller_uuid == actorUuid AND status = 'ACTIVE' AND bid_count = 0` 일 때만 허용(`1`표라도 입찰이 존재하면 취소 불가).
  - **입찰(`placeBid`)**: 동일 `ACTIVE` 매물에서 판매자 본인 입찰 차단(`bidder_uuid <> seller_uuid`), 직전 최고 입찰자의 연속 자기 상회 차단(`highest_bidder_uuid <> bidder_uuid`), **전액 에스크로 선차감** 후 동일 TX 내 UUID 오름차순 `users` 잠금(`SuitEconomyApi.lockUsersCanonical`)을 통해 직전 최고 입찰자 에스크로 전액을 즉시 환불한다. 구매 아이템 지급과 판매 대금 정산은 `auction_deliveries` 경유 `AVAILABLE → DELIVERING → DELIVERED`로 지급한다.
  - **즉시 구매(`buyNow`)**: `listing_mode = 'BIN'`은 정가 즉시구매 전용, `listing_mode = 'AUCTION'`은 입찰 전용, `listing_mode = 'BOTH'`는 `highest_bid < bin_price` 구간에서 즉시구매 허용(직전 최고 입찰자 에스크로 동일 TX 전액 환불 포함).
  - **만료 스위퍼(`expireDueListings`)**: 5~10초 주기 백그라운드 루프가 `WHERE status = 'ACTIVE' AND expires_at <= NOW()`를 `FOR UPDATE SKIP LOCKED`로 잠가 낙찰(`bid_count > 0` → `SOLD` + 판매자 대금/낙찰세 국고 정산 + 낙찰자 아이템 `AVAILABLE`) 또는 유찰(`bid_count == 0` → `EXPIRED` + 판매자 아이템 `AVAILABLE` 반환)로 1회 전이.

---

## 4. DB 스키마 & 전역 락 DAG (`INV-MOD-002`, `INV-MOD-003`)

### 4.1. `economy V3` (`V3__auction_house_and_treasury_sweep.sql` + `V3__rollback_*.sql`)
- **`auction_listings`**:
  - `listing_id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY`
  - `seller_uuid UUID NOT NULL REFERENCES users(uuid)`
  - `idempotency_key UUID NOT NULL` (`UNIQUE (seller_uuid, idempotency_key)` — 인벤토리 차감 직후 크래시 재시도 복구)
  - `category VARCHAR(24) NOT NULL`, `listing_mode VARCHAR(12) NOT NULL` (`BIN`, `AUCTION`, `BOTH`)
  - `item_id VARCHAR(128) NOT NULL`, `item_count INTEGER NOT NULL`, `item_display_name VARCHAR(160) NOT NULL`
  - `item_payload_bytes BYTEA NOT NULL` (`octet_length <= 16384`), `spec_summary_json JSONB NOT NULL DEFAULT '{}'::jsonb`
  - `suit_loadout_code TEXT NULL` (`SLB1:...` 등 경매·전시 연계), `building_edition_uuid UUID NULL` (Phase 2 BPC 연계)
  - `starting_price BIGINT NOT NULL`, `bin_price BIGINT NULL`, `highest_bid BIGINT NULL`, `highest_bidder_uuid UUID NULL REFERENCES users(uuid)`
  - `bid_count INTEGER NOT NULL DEFAULT 0`, `listing_fee_paid BIGINT NOT NULL DEFAULT 0`, `sales_tax_paid BIGINT NOT NULL DEFAULT 0`
  - `duration_hours SMALLINT NOT NULL` (`CHECK IN (12, 24, 48, 72)`), `extended_seconds INTEGER NOT NULL DEFAULT 0`
  - `status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE'` (`CHECK IN ('ACTIVE', 'SOLD', 'EXPIRED', 'CANCELLED')`)
  - `expires_at TIMESTAMPTZ NOT NULL`, `created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`, `settled_at TIMESTAMPTZ NULL`
  - 인덱스: `(status, category, expires_at)`, `(seller_uuid, status, created_at DESC)`, `(seller_uuid, created_at DESC)`(24h 일일 상한 집계), `(status, highest_bid)`, `(status, bin_price)`
- **`auction_bids`**: `bid_id BIGSERIAL PRIMARY KEY`, `listing_id BIGINT NOT NULL REFERENCES auction_listings(listing_id)`, `bidder_uuid UUID NOT NULL REFERENCES users(uuid)`, `bid_amount BIGINT NOT NULL`, `created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- **`auction_deliveries`**:
  - `delivery_id BIGSERIAL PRIMARY KEY`, `owner_uuid UUID NOT NULL REFERENCES users(uuid)`, `listing_id BIGINT NOT NULL REFERENCES auction_listings(listing_id)`
  - `kind VARCHAR(8) NOT NULL CHECK (kind IN ('COIN', 'ITEM'))`, `reason VARCHAR(32) NOT NULL CHECK (reason IN ('AUCTION_SOLD_PROCEEDS', 'AUCTION_WIN_ITEM', 'AUCTION_EXPIRED_RETURN', 'AUCTION_CANCEL_RETURN'))`
  - `coin_amount BIGINT NOT NULL DEFAULT 0`, `item_id VARCHAR(128) NULL`, `item_count INTEGER NOT NULL DEFAULT 0`, `item_payload_bytes BYTEA NULL`
  - `status VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE' CHECK (status IN ('AVAILABLE', 'DELIVERING', 'DELIVERED'))`
  - `delivery_token UUID NULL`, `reserved_at TIMESTAMPTZ NULL`, `delivered_at TIMESTAMPTZ NULL`, `created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
  - 부분 인덱스: `(status, reserved_at) WHERE status = 'DELIVERING'` (`StaleDeliveryAuditor`)
- **`bazaar_treasury_sweeps`**:
  - `sweep_id VARCHAR(16) PRIMARY KEY CHECK (sweep_id = 'BAZAAR_MAIN')`
  - `last_trade_id BIGINT NOT NULL DEFAULT 0`
  - `total_swept_coins BIGINT NOT NULL DEFAULT 0`
  - `updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`

### 4.2. `mothership V5` (`V5__mothership_showroom.sql` + `V5__rollback_*.sql`)
- **`mothership_showroom_slots`**: `slot_id VARCHAR(32) PRIMARY KEY`, `slot_kind VARCHAR(16) NOT NULL` (`SUIT_AUCTION`, `SUIT_META`, `BUILDING_AUCTION`, `BUILDING_META`), `world_dimension VARCHAR(128) NOT NULL`, `anchor_x INT NOT NULL`, `anchor_y INT NOT NULL`, `anchor_z INT NOT NULL`, `min_x INT NULL`, `min_y INT NULL`, `min_z INT NULL`, `max_x INT NULL`, `max_y INT NULL`, `max_z INT NULL`, `enabled BOOLEAN NOT NULL DEFAULT TRUE`
- **`mothership_showroom_curated`**: `curated_id UUID PRIMARY KEY`, `showcase_kind VARCHAR(16) NOT NULL` (`SUIT`, `BUILDING`), `source_type VARCHAR(24) NOT NULL` (`AUTO_TREND`, `COUNCIL_RECOMMENDED`, `SYSTEM_FEATURED`), `title VARCHAR(128) NOT NULL`, `spec_summary_json JSONB NOT NULL`, `loadout_code TEXT NULL` (`SLB1:...`), `construction_blueprint_uuid UUID NULL`, `priority INT NOT NULL DEFAULT 0`, `active BOOLEAN NOT NULL DEFAULT TRUE`, `updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- **`mothership_treasury_ledger`** `source_tag` 상수 추가: `'BAZAAR_SWEEP'`, `'AUCTION_FEE'`, `'AUCTION_TAX'`, `'SHOWROOM_FEE'`.

### 4.3. `construction V1` *(Phase 2)* (`V1__construction_blueprints_and_editions.sql` + `V1__rollback_*.sql`)
- **`construction_blueprints`** (작가 마스터 BPO): `blueprint_uuid UUID PRIMARY KEY`, `author_uuid UUID NOT NULL REFERENCES users(uuid)`, `title VARCHAR(64) NOT NULL`, `dim_x SMALLINT NOT NULL`, `dim_y SMALLINT NOT NULL`, `dim_z SMALLINT NOT NULL`, `block_count INT NOT NULL`, `palette_json JSONB NOT NULL`, `compressed_blocks_zstd BYTEA NOT NULL`, `material_summary_json JSONB NOT NULL`, `no_reexport_copies BOOLEAN NOT NULL DEFAULT TRUE`, `max_editions INT NULL`, `issued_editions INT NOT NULL DEFAULT 0`, `created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- **`construction_blueprint_editions`** (BPC 거래 사본): `edition_uuid UUID PRIMARY KEY`, `blueprint_uuid UUID NOT NULL REFERENCES construction_blueprints(blueprint_uuid)`, `edition_number INT NOT NULL`, `no_reexport BOOLEAN NOT NULL DEFAULT TRUE`, `owner_uuid UUID NOT NULL REFERENCES users(uuid)`, `status VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE'` (`AVAILABLE`, `ESCROWED`, `CONSUMED`), `UNIQUE (blueprint_uuid, edition_number)`

### 4.4. 단조 전역 락 DAG (`INV-MOD-003`)
```text
1. users (canonical UUID 오름차순 FOR NO KEY UPDATE: seller / bidder / previous_highest_bidder / claimer)
2. mothership_treasury ('MAIN' FOR UPDATE — 국고 입금 동반 시)
3. auction_listings / bazaar_treasury_sweeps (FOR UPDATE)
4. auction_bids / auction_deliveries (INSERT / FOR UPDATE)
```
> 입찰 상회 시 `newBidder`와 `prevHighestBidder` 2명 모두의 `users` 행을 `SuitEconomyApi.lockUsersCanonical(conn, listOf(newBidder, prevBidder).sorted())`로 **반드시 UUID 오름차순 선잠금**하여 동시 교차 입찰 `40P01` 데드락을 원천 차단한다.

---

## 5. 운영 경보 · 감사 · 통합 수령함 설계

1. **Discord 경제 이상치 경보 (`:suit-ops` + `:suit-discord`, 0 마이그레이션)**
   - **기존 인프라**: `StaleDeliveryMonitor` / `DiscordModule` 중복 억제 패턴을 확장한 60분 쿨다운 `OpsEconomyAnomalyMonitor`(5분 주기 `readOnlyJdbc`).
   - **탐지 3규칙**:
     1. *순자산/정산 급증*: 최근 15분 단일 계정의 `bazaar_settlements` + `auction_deliveries` 순증가액 ≥ 임계치(`ops.anomaly.coin_spike_threshold`, 기본 `1_000_000`).
     2. *바자 시세 이탈/세탁 의심*: `bazaar_trades` 직전 24h 가중평균가 대비 `>= 10x` 고가 체결 & 단일 거래액 ≥ `100_000`.
     3. *시스템 Faucet 급증*: `ops_system_faucet_ledger` 최근 1시간 발행액 급증.
   - **원칙**: Discord 스태프 알림 채널로만 전송하며, 자동 제재·자동 서킷 브레이커 트립은 금지(운영자 판단 하에 `/ops breaker trip` 또는 `/ops sanction` 수동 실행).
2. **`/ops audit <player> [days]`**
   - `staff_moderator` 이상 조회 허용(개인정보/토큰 비노출).
   - 최근 `N`일(기본 7일, 최대 30일) 간 잔고, 활성/최근 제재, 바자 거래·정산 요약, 경매 등록·낙찰 요약, Cargo 제재, 슈트 파괴/정산, 길드 가입·탈퇴 이력(`OpsAuditContributorPort` SPI)을 채팅 요약으로 출력.
3. **통합 수령함 (`/claim` + `/menu` 슬롯, `UnifiedClaimPort`)**
   - 각 도메인 모듈이 `UnifiedClaimPort`를 구현 등록:
     - `bazaar` (`bazaar_settlements` AVAILABLE 코인/아이템)
     - `auction` (`auction_deliveries` AVAILABLE 코인/아이템)
     - `storage` (`storage_deliveries` AVAILABLE Cargo 인출 대기)
     - `exosuit` (`suits(delivery_status='AVAILABLE')` + `armory_deliveries`)
   - `/claim` 실행 또는 `/menu`의 `통합 수령함` 클릭 시 도메인별 대기 건수와 코인/아이템 요약을 한 화면(`UnifiedClaimGui`)에 표시하고, 클릭 시 **해당 도메인 고유의 서버 스레드 인벤토리 검사·`AVAILABLE→DELIVERING→DELIVERED` 안전 회수 루틴**으로 직접 연결.

---

## 6. 신규 불변조건 (`INV-*` 후보 — 구현 시 `.agent/invariants.md` 편입)

| ID | 정의 | DB / 동시성 경계 | 필수 검증 테스트 |
|---|---|---|---|
| **INV-AUC-001** | **경매 에스크로·정산 보존**: 코인·비대체 아이템은 영속화된 `auction_listings`/`auction_deliveries` 상태 전이 없이 생성·소멸하지 않는다. | `users canonical FOR NO KEY UPDATE` → `mothership_treasury` → `auction_listings FOR UPDATE` + `bazaar_treasury_sweeps` 커서 + `AVAILABLE→DELIVERING→DELIVERED` | `AuctionPostgresConcurrencyIntegrationTest`, `BazaarTreasurySweepPostgresIntegrationTest` |
| **INV-AUC-002** | **동시 입찰·즉구·취소·만료 직렬화**: 동일 틱 2계정의 `cancel vs buyNow`, `bid vs buyNow`, `buyNow vs expireDueListings`, 상호 교차 입찰이 모두 단일 행 락으로 직렬화되어 이중 환불/이중 낙찰/음수 잔고가 0건이다. | `auction_listings FOR UPDATE` + `bid_count == 0` 취소 제한 + `lockUsersCanonical` 정렬 | `AuctionPostgresConcurrencyIntegrationTest` (`CountDownLatch` 8-way/16-way 배리어) |
| **INV-AUC-003** | **경매 스팸·사기 방지 가드**: 등록 시 선차감 수수료(유찰/취소 미환불), 동시 활성·24시간 누적 횟수 상한, 16 KiB NBT·금지/저주/암호화 아이템 거부가 서버 및 TX 경계에서 강제된다. | TX 내 `COUNT(*)`(`ACTIVE` / 24h) + `AuctionEligibilityGuard` + DB `CHECK` | `AuctionEligibilityUnitTest`, `AuctionPostgresConcurrencyIntegrationTest` |
| **INV-AUC-004** | **수수료 모선 국고 귀속 일원화**: 바자(`trade_tax + storage_fee`)와 경매장(`listing_fee + sales_tax + showroom_fee`) 수수료가 손실·중복 없이 `mothership_treasury('MAIN')`으로 스윕/입금된다. | `bazaar_treasury_sweeps` 단조 `last_trade_id` + `mothership_treasury FOR UPDATE` | `BazaarTreasurySweepPostgresIntegrationTest`, `CrossModuleUserLockDeadlockPostgresIntegrationTest` |
| **INV-SHW-001** | **전시장 시각 전용 및 무드롭**: 슈트 럭셔리/트렌드 전시장 및 `SLB1:` 부스 미리보기는 실물 아이템 인출·드롭·복제·파괴 경로를 일절 제공하지 않는다. | 물리 진열 `0`드롭 프로젝션 + `UseEntityCallback` 읽기 전용 GUI | `ShowroomUnitAndPostgresTest`, `SuitMixinRegressionGameTest` |
| **INV-CLM-001** | **통합 수령함 안전 위임**: `/claim`은 각 도메인의 `AVAILABLE→DELIVERING→DELIVERED` 단일 전이 및 인벤토리 용량 가드를 우회하거나 오래된 `DELIVERING`을 자동 재지급하지 않는다. | `UnifiedClaimPort` 읽기 요약 + 각 도메인 `claim*` 위임 | `UnifiedClaimIntegrationTest` |
| **INV-CST-002** *(Phase 2)* | **건축 BPO/BPC 저작권 및 외부 탐방장 기반암 보호**: 원작자 BPO만 BPC 사본을 발행하며 BPC는 재복사 불가(`no_reexport`), 모선 외부 건축 탐방장은 정화된 블록만 배치하고 `:suit-zone` 20 Mixin 하에 무파괴(`0` 신규 Mixin)로 강제된다. | `construction_blueprints` / `construction_blueprint_editions` + `SAFE_HARBOR` Zone 보호 | `ConstructionBlueprintAndPadTest`, `SuitMixinRegressionGameTest` |
