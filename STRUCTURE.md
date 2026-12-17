# Suit Project Structure Map

> 새 대화/에이전트 세션이 전체 트리를 헤매지 않고 **3계층 독립 Fabric JAR 15모듈 구조**·진입점·빌드/테스트 명령을 즉시 파악하기 위한 1장 요약 지도입니다.
> 프로젝트 규칙 원본은 [AGENTS.md](AGENTS.md), 현재 활성 상태는 [.agent/memory/context.md](.agent/memory/context.md)를 참조합니다.

---

## 1. 3계층 독립 Fabric JAR 모듈 DAG (`ADR-017 ~ ADR-026`)

```text
                       ┌─► :suit-economy
                       ├─► :suit-storage
                       ├─► :suit-news-quest
:suit-core ────────────┼─► :suit-social ──► :suit-zone ──► :suit-combat ──► :suit-exosuit
  (7대 API+Zanzibar    │                               ├──► :suit-vessel-core ──► :suit-mothership ──► :suit-research
   +OrbitalSecurity    │                               │                                          └──► :suit-planets
   JiJ 10 JARs)        │                               └────────────────────────► :suit-guild-ships
                       ├─► :suit-ops (운영 제어면·서킷브레이커·2트랙 제재·의회 검토·대격변 선언)
                       ├─► :suit-discord (무의존 Java 25 Outbox·OTP 1:1 연동·Zookie 이중 검증·운영 알림)
                       └─► (Phase 4 후속: :suit-industry, :suit-construction, :suit-robotics)

+ 테스트 전용 크로스모듈 하네스: :suit-integration-tests (JAR 미배포, Headless GameTest + scaleTest 포함)
```

- **Zero Split Packages & Fabric 네이티브 독립 JAR**: 프로덕션 **15개 독립 JAR**(Core 1 + Service 11 + Feature 3, PROD fail-closed **7 상시 + 1 조건부 모듈**: 상시 `core`/`social`/`zone`/`combat`/`research`/`ops`/`guild-ships` + 조건부 `planets`[`planets.orbital_security_enabled=true`일 때만 fail-closed])은 고유 `fabric.mod.json`(`entrypoints["suit:module"]`), `META-INF/services/prd.minecraft.suit.core.module.SuitModuleBootstrap`, 전용 패키지, 전용 Mixin JSON(**총 33종 Mixin** `18 Java + 15 legacy Kotlin`: `core` 5 · `zone` 20 · `combat` 2 · `storage` 1 · `exosuit` 5, [MIXIN_MANIFEST.md](MIXIN_MANIFEST.md))을 소유하며, `:suit-economy`/`:suit-storage`/`:suit-news-quest`/`:suit-ops`/`:suit-discord`와 `:suit-exosuit`/`:suit-planets` 간 컴파일·런타임 의존성이 0건입니다(`INV-MOD-001`).
- **모듈별 독립 Flyway 히스토리 (15도메인 · 44 마이그레이션 + 44 롤백)**: 각 DB 소유 모듈은 `db/migration/<domain>/` + `db/rollback/<domain>/` + 전용 `flyway_history_<domain>` 테이블을 독립 운영하며, 기존 레거시 `flyway_schema_history`(`V8.4`) DB는 `LegacyFlywayMigrationBridge`가 무손실 baseline 전환합니다(`INV-MOD-002`).
- **3계층 Command System v2 (PR #30 + ADR-024 + ADR-026 ~ ADR-028)**: `:suit-core` `core.command`(`SuitCommandRegistry`·`SuitCommandAuthz`·15초 2단계 `OpsConfirmRegistry`·`SuitMenuGuis`·`SuitClaimCommand` `/claim`·`SuitGovernanceCommand` `/ops governance`·`SuitVanillaCommand` `/ops vanilla` + `VanillaCommandManager`)이 유저(`/menu`·`/claim`·`/ah`·`/hub showroom`·`/hub supply`·`/settings`·`/help`[바닐라 억제는 `HelpCommandMixin`]·`/gc`·`/pc`·`/planet`·`/security`·`/cataclysm` 등), 단일 운영(`/ops`[`/admin`]), 개발(`/suitdev`, `PROD` 기본 비활성) 3계층으로 15모듈을 통합합니다.

| 모듈 | 계층 | 상태 | 독립 Flyway (`flyway_history_*`) | Mixin | 핵심 파일 & 책임 |
|---|---|---|---|---|---|
| **`:suit-core`** | **Core** | 완료 | `core` `V1~V3` (+rollback) | `suit-core.mixins.json` (`HelpCommandMixin.java`, `MsgCommandMixin.java`, `TeamMsgCommandMixin.java`, `VanillaCommandRegistryMixin.java`, `BrigadierCommandNodeMixin.java` **5종**) | `SuitCoreRuntime`/`SuitCoreMod`, Core API + `OrbitalSecuritySpi` + `AuctionAndOpsSpi` + `StarterSupplySpi` + `SocialWhisperFilterPort` + `SuitAuthzEngine`(Zanzibar) + `ResearchGate` + `OpsCoreSpi`(7대 서킷 브레이커 `GATE_AUCTION_TRADING` 포함)/`EventGovernanceSpi` + `ChatAuditLogService`/`ChatAuditRuntime`(논블로킹 JSONL 감사 로거) + `SuitMetricsRegistry`, `DynamicParameterRegistry` + `MothershipGovernanceRegistry`, `SuitCommandSystem.kt`, `SuitConfigCommand`(민감 키 차단 리디렉션), `SuitGovernanceCommand`(`/ops governance`), `SuitVanillaCommand` + `VanillaCommandManager`(`/ops vanilla` 27언로드/45관리/48보호), `SuitMutableCommandsDuck`/`SuitMutableCommandNodeDuck`, `PlayerSettingsStore`(단조 `joinEpoch` 가드), `SuitClaimCommand`(`/claim`·`UnifiedClaimGui`), `SuitTelemetryApi`/`SuitTabListUpdater`, 순수 JDBC `SuitTransaction`(`ADR-025`)·동일 Primary R/W 벌크헤드(`ADR-026`), `CombatTagTracker`(`ServerLivingEntityEvents`), **JiJ 10 JAR 번들** |
| **`:suit-social`** | **Service** | 완료 | `social` `V1~V4` (+rollback) | 없음 | `SocialModuleBootstrap`(`ExternalRelationResolver("guild")`, `GuildMembershipHistoryPort`, `OpsAuditContributorPort`, `SocialWhisperFilterPort`), `social V1~V4`, `SocialModels`, `PartyManager`, `SocialSnapshotCache`, `SocialChatRouter`(`§` 포맷 코드 제거), O(1) `SocialIffResolver`(`HOSTILE` 이중 소속 방어), `SocialService`(+확장), `SocialCommand`(`/guild`·`/gc`·`/party`·`/pc`·`/friend block|unblock|blocklist`) |
| **`:suit-zone`** | **Service** | 완료 | `zone` `V1~V2` (+rollback) | `suit-zone.mixins.json` (`7 Java + 13 Kotlin = 20종`) | `ZoneModuleBootstrap`(`ExternalRelationResolver("zone")`), `ZoneModels`, `ZoneGeometry`, `ZoneShieldEvaluator`, `ZoneShieldCombatEngine`, `ZoneSnapshotCache`, `ZonePolicyEvaluator`, `ZoneService`(+확장), `ZoneEnforcementController`(`suit:showroom_booth` `PASS` 포함)/`ZoneBoundaryGuard`, `/zone` · `/ops zone` |
| **`:suit-combat`** | **Service** | 완료 | `combat` `V1~V2` (+rollback) | `suit-combat.mixins.json` (`CombatBallisticIframeMixin`, `CombatWeaponInputMixin` **2종**) | `CombatModuleBootstrap`(`CombatWeaponAuctionInspector`), `CombatDefinitionRegistry`, `VirtualProjectileEngine`, `WeaponStateMachine`, `LagCompensationBuffer`, `CombatResolutionPipeline`, `CombatWorldRuntime`, `SfCombatItems`, `CombatFeelAdapter`, `CombatCommand` |
| **`:suit-economy`** | **Service** | 완료 | `economy` `V1~V4` (+rollback) | 없음 | `EconomyModuleBootstrap`, `BazaarService`(+확장 · 14일 `expireDueOrders`), `BazaarTreasurySweepService`, `BazaarCoordinator`, `BazaarItemResolver`, `BazaarReadGuard`(유계 네거티브 캐시), `LazyStorageFeeCalculator`, `ColdStartMarketMaker`(`INV-MM-001`), `AuctionService`/`AuctionEligibilityGuard`/`AuctionItemCodec`/`AuctionCoordinator`/`AuctionHouseGui`/`AuctionListingCreateGui`, `EconomyAnomalyAndAuditProviders`, `/bazaar`(`/bz`) · `/ah`(`/auction`) · `/ops bazaar` |
| **`:suit-storage`** | **Service** | 완료 | `storage` `V1~V3` (+rollback) | `suit-storage.mixins.json` (`ShulkerBoxNestingGuardMixin` **1종**) | `StorageModuleBootstrap`(`UnifiedClaimPort`, `OpsAuditContributorPort`), `StorageModels`, `StorageService`, `StorageDeliveryClaimer`, `ItemComponentStorageCodec`, `NbtStorageBlock`, `StorageCommand`(`/cargo`·`/ops storage`) |
| **`:suit-vessel-core`** | **Service** | 완료 | `vessel` `V1` (+rollback) | 없음 | `VesselCoreBootstrap`, `VesselCoreModule`, `VesselService`(`executeWarpInConnection` 포함 — `INV-VSL-001`), `VesselCommand`(`/ship`) |
| **`:suit-mothership`** | **Service** | 완료 | `mothership` `V1~V6` (+rollback) | 없음 | `MothershipModuleBootstrap`(`CouncilOpsReviewPort`), `MothershipSafezone`, `MothershipService`(1인 1표 의회·3-모드 거버넌스·`finalizeProposal`/`enactPassedProposal` 실시간 거버넌스 재검증·`AUTO_ENACT` vs `AWAITING_OPS_REVIEW` 검토 큐·`MOVE_MOTHERSHIP` 워프·조선소 — `INV-MSH-001 ~ 002`), `MothershipTreasuryService`, `MothershipStarterSupplyGui`(`/hub supply`, `mothership_starter_deliveries` 2단계 원장), `MothershipShowroomService` & `MothershipSuitShowroomRuntime` (`0` Mixin 슈트 전시장 — `INV-SHW-001`), `MothershipHubService`, `MothershipCommand`(`/hub`[`/warp`, `showroom`, `supply`] · `/ops showroom`) |
| **`:suit-research`** | **Service** | 완료 | `research` `V1` (+rollback) | 없음 | `ResearchModuleBootstrap`(`ResearchGate`), `ResearchModels`, `ResearchSnapshotCache`, `ResearchService`, `ResearchCommand`(`/hub research`) |
| **`:suit-news-quest`** | **Service** | 완료 | `news_quest` `V1~V5` (+rollback) | 없음 | `NewsQuestModuleBootstrap`, `QuestContractService`, `QuestCampaignService`, `QuestVerificationEngine`, `QuestDeliveryRefundService`(`quest_delivery_refunds` 3단계 복구 · `V5 quest_delivery_idempotency`), `QuestCommand`(`/quest`[`/q`], `isExactPlainVanillaStack`) |
| **`:suit-ops`** | **Service** | 완료 | `ops` `V1~V2` (+rollback) | 없음 | `OpsModuleBootstrap`(의회 검토·대격변 알림·20t 서킷브레이커 reconcile), `OpsSanctionService`(`SUPERVISED` 직접 `CIVIC` 제재 차단 · Console Rank 3 해제), `OpsCircuitBreakerRegistry`(7대 게이트), `OpsEconomyAnomalyMonitor`(5m 경보 전용), `OpsAuditService`(`/ops audit`), `OpsStaleRecoveryService`, `OpsStaffTools`, `OpsEventSchedulerService`(`SUPERVISED` `COUNCIL` 국고 이벤트 차단 · nullable console actors), `PrometheusMetricsExporter`, `/ops` |
| **`:suit-discord`** | **Service** | 완료 | `discord` `V1` (+rollback) | 없음 | `DiscordModuleBootstrap`(의회 검토·대격변 Staff Outbox·`StaleDeliveryAlertDeduplicator`·`OpsEconomyAnomalySink` 경보 연결), `DiscordRestClient`, `DiscordOutboxWorker`, `DiscordAccountLinkService`, `DiscordRoleSyncService`, `DiscordOpsCommandDispatcher`, `/discord` |
| **`:suit-exosuit`** | **Feature** | 완료 | `exosuit` `V1~V6` (+rollback) | `suit-exosuit.mixins.json` (`3 Java + 2 Kotlin = 5종`) | `ExosuitModuleBootstrap`(`ExosuitCrossModuleBridges`, `ExosuitAuctionInspector`, `StarterSupplyProviderPort`), `SuitService`, `SuitArmoryService`, `ArmoryStationBlockEntity`, `StarterCoreTerminalBlock`(`suit:starter_core_terminal`, `suit_starter_core_grants`/`audit`), `SuitFlightController`+`SuitWornStateRegistry`, `SuitCombatModeController`, `SuitWeaponController`, `SuitUtilityController`, `SuitNanoparticleEngine`, `SuitDockService`, `SuitLoadoutBlueprint`, `SuitArmoryGui` 3화면, `/suit` · `/ops suit starter-*` |
| **`:suit-guild-ships`** | **Feature** | 완료 | `guild_ships` `V1~V2` (+rollback) | 없음 | `GuildShipsModuleBootstrap`, `GuildShipService`, `GuildShipDuelVerifier`, `GuildShipCommand`(`/ship duel`) |
| **`:suit-planets`** | **Feature** | 완료 | `planets` `V1~V2` (+rollback) | 없음 | `PlanetsModuleBootstrap`(동적 `failClosed`: `orbital_security_enabled`), `PlanetSecuritySnapshotCache`(`readOnlyRepeatableReadJdbc`), `PlanetarySecurityEvaluator`, `PlanetRegistryService`, `SecurityStandingService`(4대 속죄 + 조직적 길드 연좌), `CataclysmService`(비스케줄 조건 달성 + 운영자 선언형), `OrbitalEnforcementRuntime`, `PlanetsCouncilDecreeAdapter`, `PlanetsModule`(행성 지상 수리빔 공범 규칙), `PlanetsCommand`(`/planet`·`/security`·`/cataclysm` — `INV-SEC-001 ~ 004`) |
| **`:suit-integration-tests`** | **Test-Only** | 활성 | — (JAR 미배포) | — | 15모듈 크로스모듈 통합·동시성·락 DAG·보안 회귀(`UnifiedClaimIntegrationTest`, Auction/BazaarSweep/TTL 배리어 포함) + `ModularJarArchitectureIntegrationTest`(`44` UP/DOWN/RE-UP) + `OrbitalSecurityAndCouncilPostgresIntegrationTest` + `EngineMicroBenchmarkTest` + opt-in `src/scaleTest` (`SnapshotScaleBenchmarkTest`) + Headless GameTest(`SuitMixinRegressionGameTest`, 정적 **24 `@GameTest`** + 바닐라 기본 1 = **25 GameTest** · **33종 Mixin** 전수 감사 [`auditAll33MixinsAnd15Modules`]) |

---

## 2. 패키지 구조 (`prd.minecraft.suit.*`, 0 Split Packages)

| 패키지 루트 | 소유 모듈 | 역할 |
|---|---|---|
| `prd.minecraft.suit.{core,database,config,thread}` | `:suit-core` | 런타임 부트스트랩, Core API + `OrbitalSecuritySpi` + `AuctionAndOpsSpi` + `StarterSupplySpi` + Zanzibar + `ResearchGate` + SRE 훅, DB/R·W 벌크헤드/Flyway/레거시 브릿지, 동적 파라미터 + `MothershipGovernanceRegistry`, 스레드/세션 가드, `SingleBlockEditorLock`, `ChatAuditLogService`/`ChatAuditRuntime`, `HelpCommandMixin.java`·`MsgCommandMixin.java`·`VanillaCommandRegistryMixin.java` + `ServerLivingEntityEvents`(`CombatTagTracker`), `SuitCommandSystem.kt`·`SuitGovernanceCommand`·`VanillaCommandManager`/`SuitVanillaCommand`/`SuitMutableCommandsDuck`·`SuitTelemetryApi`/`SuitTabListUpdater`, `SuitClaimCommand`, `/balance`, `/claim` |
| `prd.minecraft.suit.social` | `:suit-social` | 소셜 그래프, 길드 RBAC/외교/용병/`guild_membership_history`, 무잠금 O(1) IFF, `SocialChatRouter` (`/gc`·`/pc`), `SuitPermissionApi`, `GuildMembershipHistoryPort`, `OpsAuditContributorPort`, `SocialCommand` |
| `prd.minecraft.suit.zone{,.world,.command,.mixin}` | `:suit-zone` | 계층형 3D 구역, 프로토스 플라즈마 방어막, `ZoneEnforcementController`/`ZoneBoundaryGuard`(안전핀·궤도보안 SPI 연결), `/zone`·`/ops zone`, 20종 경계 방어 Mixin |
| `prd.minecraft.suit.combat{,.mixin}` | `:suit-combat` | EULA SF 가상 탄도·3상태 경사장갑·4방향 ERA·상태 머신·150ms 핑 보정·`CombatWorldRuntime`·`SfCombatItems`·`CombatWeaponAuctionInspector`·`CombatCommand`·2종 Mixin |
| `prd.minecraft.suit.{bazaar,auction,economy}` | `:suit-economy` | 바자 지정가/즉시 체결/국고 배치 스윕, 비대체 경매장(`BIN`+`AUCTION`, `COUNCIL` 가변 수수료·한도), 에스크로, 3단계 정산함, `ColdStartMarketMaker`, `/bazaar`·`/ah`·`/ops bazaar`, `sgui`, 이상치/감사 제공자 |
| `prd.minecraft.suit.storage{,.mixin}` | `:suit-storage` | 2계층 PostgreSQL Cargo / 3단계 인출 / 모선 제재 / 설치형 NBT `Storage` / `UnifiedClaimPort`·`OpsAuditContributorPort` / `ShulkerBoxNestingGuardMixin`(1종) / `StorageCommand` |
| `prd.minecraft.suit.vessel` | `:suit-vessel-core` | 공통 함선 코어·연료/워프/잔류 파동·가상 안전구역 브릿지·`VesselCommand`(`/ship`) |
| `prd.minecraft.suit.mothership` | `:suit-mothership` | 모선 안전구역·의회 입법/집행/검토 큐·`mothership_state`·공공 국고·조선소·공용 허브 마운트·0-Mixin 슈트 전시장·`MothershipCommand`(`/hub`, `/hub showroom`, `/ops showroom`) |
| `prd.minecraft.suit.research` | `:suit-research` | 모선 글로벌 연구 트리, Pacing Cap, 영구 코스메틱, `ResearchGate` 무잠금 스냅샷, `ResearchCommand`(`/hub research`) |
| `prd.minecraft.suit.newsquest` | `:suit-news-quest` | 계약·캠페인 퀘스트 원장(선에스크로·단일 정산·3대 캠페인·온보딩 NPC 3종), 자동 검증 엔진, `QuestCommand`(`/quest`) |
| `prd.minecraft.suit.ops` | `:suit-ops` | 2트랙 제재, 7대 서킷 브레이커(`20t` reconcile), 5분 경제 이상치 Discord 경보(경보 전용), `/ops audit <player>`, Stale 수동 복구, 3계층 이벤트 스케줄러, 의회 검토·대격변 선언, 루프백 Prometheus, `/ops` |
| `prd.minecraft.suit.discord` | `:suit-discord` | Java 25 무의존 REST 클라이언트, PG Outbox(`SKIP LOCKED`), `StaleDeliveryAlertDeduplicator` + `OpsEconomyAnomalySink` 경보, 5분 OTP 1:1 연동, 이중 인증 `/suitops`, 의회·대격변 운영 알림, `/discord` |
| `prd.minecraft.suit.exosuit{,.command,.gui,.mixin}` | `:suit-exosuit` | 슈트 캐리어/코어/부품/영구 무기고 워크벤치, 나노입자/도킹/유틸리티, 전투 핫바, 암호키, 사망 드롭, 경매/전시장 브릿지(`SLB1:` 가져오기), `/suit`, `SuitArmoryGui`, 5종 슈트 Mixin |
| `prd.minecraft.suit.guildships` | `:suit-guild-ships` | 길드 함선 등록·상호 결투 계약·`ZoneDuelVerifier` 실구현체·`GuildShipCommand`(`/ship duel`) |
| `prd.minecraft.suit.planets` | `:suit-planets` | 행성 레지스트리·동적 보안 등급·개인 보안 등급 & 4대 속죄 트랙·조직적 길드 연좌·비스케줄 운영자 선언형 대격변·20 TPS 상한 2단계 응징·`/planet`·`/security`·`/cataclysm` |

---

## 3. 자주 쓰는 명령어

### 코드 탐색 (`scripts/code_map.py`)
```bash
python3 scripts/code_map.py summary                  # 15+1 모듈 요약
python3 scripts/code_map.py outline <파일경로>        # 단일 파일의 class/object/fun 아웃라인
python3 scripts/code_map.py symbol <심볼명>           # 선언 위치 검색 (부분 일치 지원)
python3 scripts/code_map.py usages <심볼명>           # 모듈 전체 참조 위치 검색
python3 scripts/code_map.py invariants [필터]         # .agent/invariants.md 추적표 조회
```

### 빌드 · 테스트 · 15모듈 독립 JAR 검증
```bash
# 빠른 순수 단위 테스트 루프 (DB 미사용, build/test-results/fastUnitTest/ 격리)
./gradlew fastUnitTest --no-daemon

# Mixin 규약(18 Java + 15 legacy Kotlin allowlist, 0 @Redirect, 0 리플렉션) & javap SHA-256 매니페스트 검증
./gradlew verifyMixinConventions --no-daemon
python3 scripts/mixin_manifest.py --check

# 단위 테스트 + 전체 빌드 + 15개 독립 JAR 조립/검증 + Mixin 규약 + Headless GameTest
./gradlew test build assembleModules verifyModuleJars verifyMixinConventions runGameTest --no-daemon

# 격리 테스트 DB 포함 전체 DoD 검증 (개발/운영 SUIT_DB_* 사용 금지)
SUIT_TEST_DB_URL="jdbc:postgresql://localhost:5432/suit_test" \
SUIT_TEST_DB_USER="suit_test" \
SUIT_TEST_DB_PASSWORD="..." \
./gradlew test build assembleModules verifyModuleJars verifyMixinConventions runGameTest --no-daemon --warning-mode=summary

# Opt-in 대규모 스냅샷·바자 벤치마크 (src/scaleTest 격리, SUIT_TEST_DB_* 전용)
./gradlew :suit-integration-tests:scaleBenchmark --no-daemon --info

# 커밋 전 공백·충돌 마커 검사
git diff --check

# Suit Studio (GUI 프리뷰어 · 리소스팩 에디터 · Headless 터미널, setup-cloud-env.sh에서 자동 기동)
# 클라우드 프리뷰 프록시 경유 시 SUIT_STUDIO_ALLOWED_HOSTS=".cloudworkstations.dev" 등을 설정
python3 tools/suit-studio/server.py   # http://127.0.0.1:4173
bash scripts/dev-headless-server.sh {status|gametest|verify|server}
```

---

## 4. `.agent/` 핵심 문서 인덱스

- **항상 먼저 읽기**: `.agent/memory/context.md` · `.agent/plans/roadmap.md` · `.agent/architecture.md`
- **불변조건·검증·Mixin**: `.agent/invariants.md` (75개 `INV-*` 추적표) · `.agent/testing.md` · [MIXIN_MANIFEST.md](MIXIN_MANIFEST.md) (33종 Mixin · `.agent/generated/vanilla_targets_baseline.json` `javap` SHA-256 베이스라인)
- **전수 감사 기준선**: `.agent/audit/2026-12-15-full-codebase-audit.md` (`46+1`건 해결) · `.agent/audit/2026-12-06-full-codebase-audit.md` (`#1~#20` 전건 해결) · `.agent/audit/2026-12-05-full-codebase-audit.md` (12모듈 69/69 해결) · `.agent/audit/2026-12-03-full-codebase-audit.md` (57/57 해결) · `.agent/audit/2026-09-06-bazaar-rules-vs-code.md` (초기 기준선)
- **활성 계획서**: `.agent/plans/auction_showroom_and_ops_plan.md` (`ADR-027` Phase 1 완료, Phase 2 Deferred) · `.agent/plans/zanzibar_ops_events_discord_plan.md` · `.agent/plans/platform_foundation_plan.md` · `.agent/plans/phase3a_redesign_plan.md` · `.agent/plans/gui_redesign_plan.md`
- **아키텍처·확장 기능 스펙 (`ADR-017 ~ ADR-028`)**: `.agent/specs/mothership_governance_and_day1_ux_spec.md` · `.agent/specs/chat_channels_and_audit_log_spec.md` · `.agent/specs/auction_showroom_and_ops_spec.md` · `.agent/specs/orbital_security_and_cataclysm_spec.md` · `.agent/specs/gun_physics_v2_spec.md` · `.agent/specs/design_language_spec.md` · `.agent/specs/command_system_v2_spec.md` · `.agent/specs/factory_logic_spec.md` · `.agent/specs/zanzibar_ops_events_discord_spec.md` · `.agent/specs/modular_jar_architecture_spec.md` · `.agent/specs/expansion_systems_spec.md` · `.agent/memory/decisions.md`
- **Git 규칙**: `.agent/git/workflow.md` (`main`/`develop` 직접 커밋 금지)
- **아카이브 (필요 시만)**: `.agent/history/phases.md` · `.agent/history/decisions_archive.md` · `.agent/history/plans/`
