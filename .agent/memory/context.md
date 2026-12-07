# Project Context

> 완료된 Phase별 구현 상세와 과거 테스트 스위트 내역은 [phases.md](../history/phases.md)에 보관합니다. 이 문서는 **현재 활성 상태**만 간결하게 유지합니다.

## 현재 단계 (Phase)
- **현재 위치**: **`M1 ~ M4` + `M5-1`(DR/Docker) · `M5-2`(콜드스타트 마켓메이커) + `2026-12-05` 12모듈 전수 감사 하드닝(`AUD-01 ~ AUD-69`, 69/69 완료)**:
  - `M1 ~ M3`: 3계층 독립 JAR 아키텍처, Headless Server GameTest, `:suit-storage` · `:suit-research` · `:suit-combat` 백엔드 완결
  - `M4`: `Phase 3A-2` 나노입자/4대 전개·도킹/V4 유틸 4종 실시간 배선, `:suit-vessel-core` · `:suit-mothership` · `:suit-guild-ships` (`ZoneDuelVerifier`), `:suit-news-quest` 계약 퀘스트 원장
  - `M5-1` · `M5-2`: 프로덕션 Docker/WAL·PITR 이중 저장소 DR 키트, DB 기반 일일 예산·`Mutex`·주문 통합 `ColdStartMarketMaker`
  - **2026-12-05 전수 감사 하드닝 (`69/69` — [2026-12-05-full-codebase-audit.md](../audit/2026-12-05-full-codebase-audit.md))**: PR #19 머지 완료
  - **2026-12-06 5인 스웜 전수 감사 전건 완료 (`#1~#20` + Minor/Lean — [2026-12-06-full-codebase-audit.md](../audit/2026-12-06-full-codebase-audit.md))**: PR #22/#23 머지 완료
  - **`M5-3` Phase G1~G5 + 코드 감사 13건 전건 해결 완료 (PR #25, `ADR-021`)**: `:suit-core` Zanzibar SSOT(`core V2`) + `:suit-ops`(`ops V1`) + `:suit-mothership V3` 공공 국고 + `:suit-news-quest V3` 3대 캠페인 + `:suit-discord`(`discord V1`) 완료
  - **GUI v2 & 무기고 로드아웃 재설계 완료 (`feature/gui-redesign`, `ADR-022`)**: `:suit-core` 공용 표지판 입력(`SuitInputGui`, `SignGui` 래핑) + `:suit-economy` 하이픽셀형 `BazaarMarketGui` v2(카테고리 탭·표지판 검색·`128/256/직접입력`·2단계 지정가 주문) + `:suit-exosuit` `exosuit V5`(슬롯/하드포인트 `CHECK` 확장·시드 차등 용량·`suit_loadout_blueprints` 개인 18칸)·통합 핫바 `activeSlots[0..7]`(무장 0개 허용·동일 `MUZZLE` `partId` 중복 장착 및 쿨다운 공유·역할별 하드포인트)·세션 공유 3화면(`SuitArmoryGui`·`ArmorySoftwareGui` 27칸·`ArmoryBlueprintGui` 18칸/종이/ID(`UUID`)/`SLB1:`·`/suit blueprint info|import <UUID|SLB1:>`) + 코드 리뷰 6건 하드닝 완료 (`JUnit 75개 스위트 335/335`, `GameTest 14/14`, `14 JARs/38 packages/0 split packages`, `30-migration UP/DOWN/RE-UP`, `58/58 INV`)
- **작업 브랜치**: `feature/gui-redesign` (기반: `develop`)
- **다음 구현 대상**:
  - **`M5-4` (전역 직전 잔여)**: Minecraft 최신 안정 버전(`27.x` 출시 후 — 현재 공식 최신 안정 버전은 `26.3`, 스냅샷 `26.4-rc-1`) 1회 일괄 포팅 및 27-Mixin Headless GameTest 회귀 검증 → 전역 후 3단계 라이브 런칭(CBT → 시즌 1 → Phase 4 확장팩, [roadmap.md](../plans/roadmap.md))

## 런타임 스택 & 현재 코드베이스 요약
- **플랫폼**: Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar()`, **전역 전 버전 동결 — `ADR-020`**), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Loom `1.19.4`, Gradle `9.8.2`, Java `25`, Kotlin `2.4.21`
- **데이터·UI**: PostgreSQL 16 + Exposed `1.6.1` + Flyway `11.20.3` (모듈별 독립 `flyway_history_<domain>` **14종** · **30개 마이그레이션 + 30개 롤백 SQL** + `LegacyFlywayMigrationBridge`) + HikariCP `6.2.1` + Polymer `0.18.7+26.3` + sgui `2.2.1+26.3` + `fabric-permissions-api` `0.7.2` (`:suit-core` JiJ **13개** 공유 런타임 JAR 번들 & `verifyCoreJarInJar` 검증)
- **로컬 테스트 & CI 환경**: 격리 PostgreSQL 16 (`SUIT_TEST_DB_*` 전용, 클라우드 자동 구성 `scripts/setup-cloud-env.sh`) + GitHub Actions CI (`.github/workflows/ci.yml`: Java 25 + PostgreSQL 16 + `skipped == 0` 강제 + Headless Server GameTest `runGameTest`)
- **멀티모듈 구성 (14개 독립 Fabric JAR + 테스트 전용 1모듈 — `ADR-017`, `ADR-018`, `ADR-020`, `ADR-021`, `ADR-022`, 0 Split Packages, 27 Mixins, 7 fail-closed PROD 모듈)**:
  - **`:suit-core`** (Core JAR, fail-closed): `SuitCoreRuntime`, 7대 API(`SuitGuiApi`/`SuitInputGui` 표지판 입력) + `SuitAuthzApi`/`SuitAuthzEngine`(Zanzibar ReBAC · `FabricPermissionsBridge` · `/suitcore perm`) + `ResearchGate`/`SuitResearchApi` + `SuitMetricsRegistry`/`StaleDeliveryAlertSink`, `SuitJdbcSupport`/`SuitEconomyApi`/`StaleDeliveryMonitor.staleCutoffTimestamp`, `CoreCombatTagMixin` (1 Mixin), `core V1~V2`
  - **`:suit-social`** (Service JAR, fail-closed): `SocialModuleBootstrap`(자체 20틱 dirty reconcile + `ExternalRelationResolver("guild")`), `social V1~V3`, `SocialService` + 4종 분리, `PartyManager`, `SocialSnapshotCache`, O(1) `SocialIffResolver`
  - **`:suit-zone`** (Service JAR, fail-closed): `ZoneModuleBootstrap`(`ExternalRelationResolver("zone")`), `zone V1~V2`, `ZoneService` + 4종 분리, `ZoneEnforcementController` + `ZoneBoundaryGuard`/`ZoneEnforcementTicker`, `ZoneSnapshotCache`(`bansByZone` 무할당 인덱스), `ZoneShieldCombatEngine`(`committedDbHp`/단일 CAS), **20종 `Zone*Mixin`**(`ZoneMinecartHopperMixin` 포함)
  - **`:suit-combat`** (Service JAR, fail-closed): `CombatModuleBootstrap`, `combat V1`, `CombatDefinitionRegistry`, `VirtualProjectileEngine`(무할당 슬랩·스웹트 실드), `WeaponStateMachine`, `LagCompensationBuffer`, `CombatResolutionPipeline`, `CombatBallisticIframeMixin` (1 Mixin)
  - **`:suit-economy`** (Service JAR): `EconomyModuleBootstrap`, `economy V1~V2`, `BazaarService` + 4종 분리(`readOnlyJdbc`, `users -> bazaar_settlements` 락 정렬), `ColdStartMarketMaker`(DB 기반 일일 예산·`Mutex`·주문 통합), `BazaarCoordinator`, `/bazaar`, 하이픽셀형 `BazaarMarketGui` v2(`sgui` + `SuitInputGui`)
  - **`:suit-storage`** (Service JAR): `StorageModuleBootstrap`, `storage V1~V3`(`V2` FK 제거 0 `40P01`, `V3` `(actor_uuid, idempotency_key)` PK), `StorageService`(`StorageDepositOutcome`/`findDepositIdempotency`), `ItemComponentStorageCodec`
  - **`:suit-vessel-core`** & **`:suit-mothership`** (Service JARs): `VesselCoreBootstrap`(`vessel V1`, `VesselService`), `MothershipModuleBootstrap`(`mothership V1~V3`, `MothershipSafezone`, `MothershipService`, `MothershipTreasuryService`, `MothershipHubService`)
  - **`:suit-research`** (Service JAR, fail-closed): `ResearchModuleBootstrap`(`ResearchGate` 구현), `research V1`, `ResearchService`, `ResearchSnapshotCache`(단일비행 `Mutex` + 단조 버전)
  - **`:suit-news-quest`** (Service JAR): `NewsQuestModuleBootstrap`(`news_quest V1~V3`), `QuestContractService`(`INV-QST-001`), `QuestCampaignService`(3대 캠페인), `QuestVerificationEngine`
  - **`:suit-ops`** (Service JAR, fail-closed): `OpsModuleBootstrap`(`ops V1`), `OpsSanctionService`(2트랙 제재 + Zanzibar 원자 연동 + 티켓), `OpsCircuitBreakerRegistry`(6대 도메인 게이트), `OpsStaleRecoveryService`, `OpsStaffTools`(Vanish/읽기전용 인스펙터), `OpsEventSchedulerService`(3계층 이벤트 스케줄러), `OpsControlPlanePort`, `PrometheusMetricsExporter`, `/ops`
  - **`:suit-discord`** (Service JAR): `DiscordModuleBootstrap`(`discord V1`), `DiscordRestClient`(Java 25 `HttpClient` 무의존), `DiscordOutboxWorker`(`FOR UPDATE SKIP LOCKED`), `DiscordAccountLinkService`(5분 OTP 1:1), `DiscordRoleSyncService`, `DiscordOpsCommandDispatcher`(`MC UUID + Zookie` 이중 검증), `/discord`
  - **`:suit-exosuit`** (Feature JAR): `ExosuitModuleBootstrap`, `exosuit V1~V5`(`suit_loadout_blueprints` 개인 18칸 + 확장 슬롯/하드포인트), `SuitWornStateRegistry` + `SuitFlightController`, `SuitNanoparticleEngine`, `SuitDeploymentController`/`SuitDockService`, `SuitUtilityController`, 통합 핫바 1~8 `SuitCombatModeController`/`SuitWeaponController`, `SuitLoadoutBlueprint` (`SLB1:`/ID `UUID`/종이/DB), 세션 공유 3화면(`SuitArmoryGui`·`ArmorySoftwareGui`·`ArmoryBlueprintGui`), 5종 슈트 Mixin
  - **`:suit-guild-ships`** (Feature JAR, fail-closed): `GuildShipsModuleBootstrap`(`guild_ships V1~V2` + `GuildDisbandGuard`), `GuildShipService`, `GuildShipDuelVerifier`
  - **`:suit-integration-tests`** (Test-Only): `IsolatedPostgresSchema` + 14모듈 크로스모듈 통합·동시성 + `ModularJarArchitectureIntegrationTest` + `EngineMicroBenchmarkTest` + Headless Server GameTest(`SuitMixinRegressionGameTest`, **27종 Mixin 전수 감사 + 14/14 통과**)

## 최근 검증 상태 (`2026-12-06` `feature/gui-redesign` GUI v2 & 무기고 로드아웃 재설계 `ADR-022` 기준)
- **테스트 & 빌드 (`feature/gui-redesign`, OpenJDK `25` + 격리 PG `16.15` `SUIT_TEST_DB_*` 전용)**:
  - **JUnit**: **15개 모듈 75개 스위트 총 335/335 통과 (0 failed, 0 errors, 0 skipped)**
  - **Headless Server GameTest**: **14/14 통과** — 14모듈 기동 + 27종 Mixin 전수 감사 통과
  - **독립 JAR & JiJ**: `verifyCoreJarInJar` 13개 JiJ JAR 통과 · `verifyModuleJars` 14개 독립 JAR (`0 split packages`) 통과
  - **SQL & 스크립트**: 14모듈 **30 마이그레이션 + 30 롤백(UP → DOWN → RE-UP)** 실드라이런 통과 · `git diff --check` 통과
- **불변조건**: [invariants.md](../invariants.md) 기준 **58/58 `VERIFIED`** · 감사 기록 [2026-12-06-full-codebase-audit.md](../audit/2026-12-06-full-codebase-audit.md) (`#1~#20` RESOLVED) · [2026-12-05-full-codebase-audit.md](../audit/2026-12-05-full-codebase-audit.md) (69/69)

## 활성 계획·스펙 인덱스
- **활성 계획서**: [gui_redesign_plan.md](../plans/gui_redesign_plan.md) (구현 완료) · [zanzibar_ops_events_discord_plan.md](../plans/zanzibar_ops_events_discord_plan.md) · [platform_foundation_plan.md](../plans/platform_foundation_plan.md) · [roadmap.md](../plans/roadmap.md) · [phase3a_redesign_plan.md](../plans/phase3a_redesign_plan.md)
- **핵심 스펙**: [gun_physics_v2_spec.md](../specs/gun_physics_v2_spec.md) · [design_language_spec.md](../specs/design_language_spec.md) · [command_system_v2_spec.md](../specs/command_system_v2_spec.md) · [factory_logic_spec.md](../specs/factory_logic_spec.md) · [zanzibar_ops_events_discord_spec.md](../specs/zanzibar_ops_events_discord_spec.md) · [modular_jar_architecture_spec.md](../specs/modular_jar_architecture_spec.md) · [expansion_systems_spec.md](../specs/expansion_systems_spec.md) · [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) · [phase2_5_data_driven_and_cipher_spec.md](../specs/phase2_5_data_driven_and_cipher_spec.md) · [feature_space_and_suit.md](../specs/feature_space_and_suit.md) · [system_design_v2.md](../specs/system_design_v2.md) · [masterplan_v3.md](../specs/masterplan_v3.md) · [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md)
- **완료 히스토리·아카이브**: [phases.md](../history/phases.md) · [decisions_archive.md](../history/decisions_archive.md) · `.agent/history/plans/`
