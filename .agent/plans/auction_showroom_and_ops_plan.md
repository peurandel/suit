# 구현 계획서: 비대체 경매장 · 슈트/건축 전시장 · 국고 수수료 통합 · 운영 3종 (`ADR-027`)

> **상태**: Phase 1 (`W1`–`W6`) Implemented & Verified / Phase 2 (`W7`–`W9`, `:suit-construction`) Deferred (`feature/auction-showroom-and-ops`, `2026-12-13`)
> **기반 스펙**: [auction_showroom_and_ops_spec.md](../specs/auction_showroom_and_ops_spec.md) (`ADR-027`), [orbital_security_and_cataclysm_spec.md](../specs/orbital_security_and_cataclysm_spec.md), [architecture.md](../architecture.md), [invariants.md](../invariants.md), [testing.md](../testing.md), [STRUCTURE.md](../../STRUCTURE.md)

---

## 1. 작업 분할 원칙 (`AGENTS.md` SSOT · `ADR-025` · `ADR-026`)

1. **0-Mixin 원칙 (`ADR-026` 29종 동결 유지)**: 전시장·경매장·홀로그램 탐방장 전 기능은 기존 Fabric API(`UseEntityCallback`, `UseBlockCallback`)와 `:suit-zone` 20종 Mixin으로 구현하며 신규 Mixin 추가를 `0`건으로 유지합니다 (`verifyMixinConventions` & `mixin_manifest.py --check` 통과 필수).
2. **순수 JDBC + 모듈별 독립 Flyway + 롤백 (`ADR-025`, `INV-MOD-002`)**: `economy V3`, `mothership V5`, Phase 2 `construction V1` 모두 선제 롤백 SQL을 함께 작성하고 `ModularJarArchitectureIntegrationTest`의 `UP → DOWN → RE-UP` 자동 검증에 편입합니다 (`:suit-ops`는 `0`-마이그레이션).
3. **모듈 DAG 엄수 (`INV-MOD-001`)**: `:suit-economy`가 `:suit-exosuit`·`:suit-combat`·`:suit-mothership`에 의존하지 않도록 모든 경계는 `:suit-core` SPI 포트(`UnifiedClaimPort`, `AuctionItemInspectorPort`, `AuctionShowcasePort`, `OpsAuditContributorPort`)로만 연결합니다.
4. **모선 수수료 국고 일원화 (`INV-AUC-004`)**: 바자 핫패스 락 경합을 피하는 `bazaar_treasury_sweeps` 커서 배치 스윕과 경매/전시장 직접 TX 국고 입금(`MothershipTreasuryPort.depositInConnection`)을 병행하되, `:suit-mothership` 미로드 시 100% 소각 폴백을 보장합니다.

---

## 2. Phase 1 작업 스트림 (`W1 ~ W6` — 1단계 착수 대상)

### `W1` — `:suit-core` SPI · 제7서킷브레이커 · `/claim` 통합 수령함
- **생성/수정 파일**:
  - `suit-core/src/main/kotlin/prd/minecraft/suit/core/persistence/OpsCoreSpi.kt` — `GATE_AUCTION_TRADING = "AUCTION_TRADING"` 추가 (`ALL_GATES` 7종)
  - `suit-core/src/main/kotlin/prd/minecraft/suit/core/persistence/AuctionAndOpsSpi.kt` *(신규)* — `UnifiedClaimPort`, `AuctionItemInspectorPort`, `AuctionShowcasePort`, `OpsAuditContributorPort`, `OpsEconomyAnomalySink`
  - `suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitClaimCommand.kt` *(신규)* — `/claim` 명령어 및 `UnifiedClaimGui` (`SimpleGui`, `setLockPlayerInventory(true)`, `/menu` 엔트리 연동)
  - `suit-core/src/main/kotlin/prd/minecraft/suit/core/CoreModule.kt` / `SuitCommandRegistry` — `/claim` 및 `/menu` 슬롯 등록
- **테스트**: `UnifiedClaimUnitTest.kt` (포트 미등록 부분 기동 폴백, 다중 도메인 집계, 직접 재지급 0건 검증)

### `W2` — `:suit-ops` & `:suit-discord` 운영 3종 (이상치 경보 · `/ops audit` · `GATE_AUCTION_TRADING`)
- **생성/수정 파일**:
  - `suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsEconomyAnomalyMonitor.kt` *(신규)* — 5분 주기 `readOnlyJdbc` 3규칙(순자산 급증 · 바자 10x 고가 이탈 · Faucet 급증) 탐지 + 60분 중복 억제 (`OpsEconomyAnomalySink` 호출, 자동 밴/트립 금지)
  - `suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsAuditService.kt` *(신규)* — `readOnlyJdbc` 기반 잔고·제재·바자·경매·Cargo·슈트·길드 통합 요약 + `OpsAuditContributorPort` 수집
  - `suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsCommand.kt` — `/ops audit <player> [days]` 서브커맨드 추가 (`staff_moderator` 이상, `resolvePlayerUuid`)
  - `suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsModule.kt` — `OpsEconomyAnomalyMonitor` 라이프사이클 연결 (`0` 마이그레이션 유지)
  - `suit-discord/src/main/kotlin/prd/minecraft/suit/discord/DiscordModule.kt` — `OpsEconomyAnomalySink` → `discord_outbox` 스태프 채널 적재 연결
- **테스트**: `OpsPostgresIntegrationTest.kt` 확장 (`GATE_AUCTION_TRADING` 영속/복구, `OpsAuditService` 통합 조회, `OpsEconomyAnomalyMonitor` 60분 쿨다운 중복 억제 및 비차단 확인)

### `W3` — `economy V3` 스키마 · 바자 국고 스윕 · 비대체 경매장 백엔드 (`:suit-economy`)
- **생성/수정 파일**:
  - `suit-economy/src/main/resources/db/migration/economy/V3__auction_house_and_treasury_sweep.sql` *(신규)* — `auction_listings`, `auction_bids`, `auction_deliveries`, `bazaar_treasury_sweeps`, `auction.*` & `bazaar.treasury_share_rate` (`COUNCIL`) 시드
  - `suit-economy/src/main/resources/db/rollback/economy/V3__rollback_auction_house_and_treasury_sweep.sql` *(신규)*
  - `suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarTreasurySweepService.kt` *(신규)* — `bazaar_treasury_sweeps FOR UPDATE` 단조 커서 기반 배치 스윕 (`MothershipTreasuryPort` 연동)
  - `suit-economy/src/main/kotlin/prd/minecraft/suit/auction/AuctionModels.kt` *(신규)* — `AuctionListingMode`, `AuctionCategory`, `AuctionSortOrder`, `AuctionDurationBucket` (`12/24/48/72h`), `AuctionConfigSnapshot` (`SystemParameterSnapshot` 파싱)
  - `suit-economy/src/main/kotlin/prd/minecraft/suit/auction/AuctionEligibilityGuard.kt` *(신규)* — 바자 순정 스택·저주(`VANISHING`/`BINDING`)·컨테이너 내용물·암호화 슈트·`cipher_key`·16 KiB NBT 차단 + `AuctionItemInspectorPort` 호출
  - `suit-economy/src/main/kotlin/prd/minecraft/suit/auction/AuctionSqlSupport.kt` & `AuctionService.kt` *(신규)* — `listItem` (선차감 수수료·동시 5칸/24h 20회 상한·국고 입금·멱등키), `placeBid` (전액 에스크로·`lockUsersCanonical` 직전 최고입찰자 즉시 환불·스나이핑 방지 연장), `buyNow`, `cancelListing` (`bid_count == 0` 한정), `expireDueListings` (`FOR UPDATE SKIP LOCKED`), `reserveDelivery`/`finishDelivery`/`claimAllCoinDeliveries`, `StaleDeliveryAuditor("auction-delivery")`
  - `suit-economy/src/main/kotlin/prd/minecraft/suit/economy/EconomyModule.kt` — `BazaarTreasurySweepService`·`expireDueListings` 폴러, `UnifiedClaimPort("bazaar"|"auction")`, `OpsAuditContributorPort` 등록
- **필수 동시성 테스트**:
  - `AuctionEligibilityUnitTest.kt` (`fastUnitTest` — 저주/컨테이너/암호화/바자 순정템/크기/수수료 공식 검증)
  - `AuctionPostgresConcurrencyIntegrationTest.kt` (PG16: 2계정 동시 틱 `cancel vs buyNow`, `bid vs buyNow`, `buyNow vs expireDueListings`, 교차 입찰 `40P01` 0건 + 직전 최고 입찰자 즉시 환불 보존, 동시 활성 5칸 / 24h 20회 상한 레이스, `AVAILABLE → DELIVERING → DELIVERED` 경합)
  - `BazaarTreasurySweepPostgresIntegrationTest.kt` (PG16: `trade_tax + storage_fee` 다중 스윕 무손실·중복 0건·미로드 폴백 검증)

### `W4` — 경매장 UI/명령어 (`:suit-economy`) & 각 도메인 수령함/인스펙터 연결
- **생성/수정 파일**:
  - `suit-economy/src/main/kotlin/prd/minecraft/suit/auction/AuctionCoordinator.kt` *(신규)* — 서버 스레드 인벤토리 검사/원자적 제거 + IO TX + post-commit 크래시 대비 `idempotency_key` 복구·인벤토리 용량 부족 시 `AVAILABLE` 정산함 보존
  - `suit-economy/src/main/kotlin/prd/minecraft/suit/auction/gui/AuctionHouseGui.kt` & `AuctionListingCreateGui.kt` *(신규)* — 카테고리/모드/정렬(`ENDING_SOON`/`PRICE_ASC`/`PRICE_DESC`/`MOST_BIDS`/`NEWEST`)/`SuitInputGui` 검색, `setLockPlayerInventory(true)`·실시간 `SuitGuiApi.reevaluateContainerAccess(viewer)`·`WITHDRAW_ONLY` 차단
  - `suit-economy/src/main/kotlin/prd/minecraft/suit/auction/command/AuctionCommand.kt` *(신규)* — `/ah` (`/auction`), `/ops auction`, `/menu` 슬롯 등록
  - `suit-exosuit/.../ExosuitAuctionInspector.kt` & `ExosuitModule.kt` — 슈트/코어/파츠/`SLB1:` 검사기 & `UnifiedClaimPort("suit"|"armory")`
  - `suit-combat/.../CombatWeaponAuctionInspector.kt` & `CombatModule.kt` — `SfCombatItems` 검사기
  - `suit-storage/.../StorageModule.kt` — `UnifiedClaimPort("cargo")` 연결
- **테스트**: `AuctionCoordinatorAndGuiTest.kt`, `UnifiedClaimIntegrationTest.kt`

### `W5` — `:suit-mothership` 슈트 럭셔리 전시장 & 트렌드/추천 메타 부스 (`mothership V5`)
- **생성/수정 파일**:
  - `suit-mothership/src/main/resources/db/migration/mothership/V5__mothership_showroom.sql` *(신규)* — `mothership_showroom_slots`, `mothership_showroom_curated`, `showroom.*` (`COUNCIL`) 파라미터 시드
  - `suit-mothership/src/main/resources/db/rollback/mothership/V5__rollback_mothership_showroom.sql` *(신규)*
  - `suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipShowroomService.kt` *(신규)* — 유료 전시 슬롯 할당(`AuctionShowcasePort`), 자동 트렌드(`AUTO_TREND`)·의회/시스템 추천(`COUNCIL_RECOMMENDED` / `SYSTEM_FEATURED`) 관리
  - `suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipSuitShowroomRuntime.kt` *(신규)* — 모선 내 부스 시각 전용 마커(`ArmorStand`/`Display` 무적·비상호작용·0드롭) + `UseEntityCallback`으로 부스 클릭 시 매물 상세/입찰, 초과 매물 로테이션 GUI, `SLB1:` 청사진 가져오기 & 부품 바자 시세 합산 뷰어 연결 (`0` Mixin)
  - `suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipCommand.kt` & `MothershipService.kt` — `/hub showroom` · `/ops showroom slot|curate` + 의회 파라미터 수정 연계
- **테스트**: `ShowroomPostgresIntegrationTest.kt` (전시비 국고 입금 DAG, 유료/트렌드/추천 부스 조회, 시각 전용 부스 무드롭)

### `W6` — Phase 1 통합 검증 · 크로스모듈 데드락 · GameTest · 문서 마감
- **수정 파일**:
  - `suit-integration-tests/src/test/kotlin/prd/minecraft/suit/ModularJarArchitectureIntegrationTest.kt` — `economy V3` · `mothership V5` 롤백 목록/UP→DOWN→RE-UP 추가
  - `suit-integration-tests/src/test/kotlin/prd/minecraft/suit/CrossModuleUserLockDeadlockPostgresIntegrationTest.kt` — 경매장(`auction_listings`/`mothership_treasury`) + 바자 스윕 동시 경합 배리어 시나리오 추가
  - `suit-integration-tests/src/gametest/kotlin/prd/minecraft/suit/gametest/SuitMixinRegressionGameTest.kt` — 전시장 부스 `UseEntityCallback` 무드롭·비파괴 회귀 및 경매장 아이템 라운드트립 GameTest 추가
  - `.agent/` (`invariants.md`, `memory/context.md`, `memory/decisions.md`, `plans/roadmap.md`), `STRUCTURE.md` 동기화

---

## 3. Phase 2 작업 스트림 (`W7 ~ W9` — `:suit-construction` 16번째 독립 Feature JAR)

> **착수 조건**: Phase 1 머지 및 전체 검증 완료 후 별도 브랜치/검증 단위로 착수한다.

### `W7` — 16번째 독립 Fabric JAR `:suit-construction` 부트스트랩 & BPO/BPC 스키마
- **생성/수정 파일**:
  - `settings.gradle.kts`, `build.gradle.kts` (`verifyModuleJars` 16번째 JAR 등록), `suit-construction/build.gradle.kts`, `suit-construction/src/main/resources/fabric.mod.json`, `META-INF/services/prd.minecraft.suit.core.module.SuitModuleBootstrap`
  - `suit-construction/src/main/resources/db/migration/construction/V1__construction_blueprints_and_editions.sql` + `V1__rollback_construction_blueprints_and_editions.sql`
  - `ConstructionBlueprintService.kt` — 작가 마스터 BPO 저장, 재복사 불가(`no_reexport = TRUE`) BPC 에디션 `#k/N` 발행·소유권 검증, `AuctionItemInspectorPort` 구현 등록 (`INV-CST-002`)
  - **필수 동시성 테스트**: `ConstructionBlueprintPostgresConcurrencyTest.kt` (동시 한정판 에디션 발행 번호 `UNIQUE` 직렬화 · BPC 재추출 차단)

### `W8` — 건축 정화기 & 모선 외부 "홀로그램" 탐방장 (`0` 신규 Mixin)
- **생성/수정 파일**:
  - `SchematicSanitizer.kt` — 컨테이너(`Container`/`BlockEntity`)·커맨드블록·포탈·베드·레드스톤 출력/드롭 블록 제거 및 순수 시각 블록 팔레트로 치환
  - `MothershipBuildingShowcaseRuntime.kt` — 모선 외부 `mothership_showroom_slots(BUILDING_AUCTION | BUILDING_META)` 공용 패드 위 **틱 분할(tick-budgeted) 실블록 배치/교체**, 유료 경매 출품 패드 + 인기/의회 추천 건축물 패드 전환, `:suit-zone` `SAFE_HARBOR` + `ADMIN_PUBLIC` 보호구역 기반암 수준 무파괴(`0` 신규 Mixin) 연동 + 부스 안내 표지판/GUI로 경매 입찰·즉시 구매 연결
  - `/build` 커맨드 (`/build capture`, `/build edition mint`, `/build showcase`, `/ops build ...`)
- **테스트**: `SchematicSanitizerUnitTest.kt`, `SuitMixinRegressionGameTest.kt` (모선 외부 탐방장 패드 실블록 무파괴·드롭 `0`건 회귀)

### `W9` — Phase 2 아키텍처·모듈·불변조건 통합 검증
- `ModularJarArchitectureIntegrationTest.kt` 16모듈 UP→DOWN→RE-UP 및 `verifyModuleJars` (`16` JAR, `0` split packages) 검증
- `.agent/invariants.md`, `STRUCTURE.md`, `.agent/memory/context.md`, `.agent/plans/roadmap.md` 갱신

---

## 4. 완료 기준 (Definition of Done — `AGENTS.md` §4)

각 단계 완료 전 아래 게이트를 모두 통과해야 하며, 전용 `SUIT_TEST_DB_*` 부재로 skip된 테스트는 통과로 간주하지 않습니다.

1. `PYTHONDONTWRITEBYTECODE=1 python3 scripts/mixin_manifest.py --check` (`14 Java + 15 legacy Kotlin = 29 Mixins`, 45 target methods 불변)
2. `./gradlew verifyMixinConventions verifyModuleJars --no-daemon` (`0` split packages, `0 @Redirect/@Overwrite`)
3. `./gradlew fastUnitTest test build assembleModules --no-daemon --warning-mode=summary` (`src/main` 경고 `0`)
4. JUnit XML 전수 검증 (`.github/workflows/ci.yml` `RS-001` 스크립트): `skipped == 0`, `failures == 0`, `errors == 0`, `tests >= static_@Test`
5. `:suit-integration-tests:runGameTest` 전건 통과 + `git diff --check` 종료 코드 `0`
