# Project Context

> 완료된 Phase별 구현 상세와 과거 테스트 스위트 내역은 [phases.md](../history/phases.md)에 보관합니다. 이 문서는 **현재 활성 상태**만 간결하게 유지합니다.

## 현재 단계 (Phase)
- **현재 위치**: **`M1 ~ M4` + `M5-1`(DR/Docker) · `M5-2`(콜드스타트 마켓메이커) + `2026-12-05` 12모듈 전수 감사 하드닝(`AUD-01 ~ AUD-69`, 69/69) + GUI 전면 개편(`SuitSignInputGui` · 3-View `SuitArmoryGui` · Hypixel식 `BazaarMarketGui` · `exosuit V5`)**:
  - `M1 ~ M3`: 3계층 독립 JAR 아키텍처, Headless Server GameTest, `:suit-storage` · `:suit-research` · `:suit-combat` 백엔드 완결
  - `M4`: `Phase 3A-2` 나노입자/4대 전개·도킹/V4 유틸 4종 실시간 배선, `:suit-vessel-core` · `:suit-mothership` · `:suit-guild-ships` (`ZoneDuelVerifier`), `:suit-news-quest` 계약 퀘스트 원장
  - `M5-1` · `M5-2`: 프로덕션 Docker/WAL·PITR 이중 저장소 DR 키트, DB 기반 일일 예산·`Mutex`·주문 통합 `ColdStartMarketMaker`
  - **2026-12-05 전수 감사 하드닝 (`69/69` — `.agent/audit/2026-12-05-full-codebase-audit.md`)**: Batch 1~5 걸쳐 실서버 보호구역/실드/외골격/Docker·PITR 수정, 3종 Flyway `V2`(+롤백) 마이그레이션(`storage`/`guild_ships`/`mothership`), 전투 탄도·스웹트 실드·락 DAG·기하 검증, 20 TPS 핫패스 최적화(`OPT-01~05` / `AUD-65~69`) 및 `SuitWornStateRegistry` 분리 완료
  - **2026-12-05 GUI 전면 개편 (`feature/gui-overhaul-armory-bazaar`)**: `:suit-core` 공용 `SuitSignInputGui`, `:suit-exosuit` `exosuit V5`(프레임 귀속 선택형 다중 총구 `0..8`·쌍포 허용, 직결 전투 핫바 1~8 + 슬롯 9 도킹 고정, 3-View `SuitArmoryGui`[메인/페이지네이션 SW/설계 청사진 `SBP2:`], `suit_loadout_blueprints` + `/suit bp`), `:suit-economy` Hypixel식 동적 카테고리 탭·검색·`1/64/128/256/SignGui/전량` `BazaarMarketGui`, `tools/suit-studio` 7종 프리뷰어 동기화 완료
- **작업 브랜치**: `feature/gui-overhaul-armory-bazaar` (`develop` `a3c2b93` 분기 · 미커밋 작업 중)
- **다음 구현 대상 (`ADR-020` 잔여 마일스톤)**:
  - **`M5-3` (전역 직전 유일 잔여)**: Minecraft 최신 안정 버전(`27.x` 출시 후 — 현재 공식 최신 안정 버전은 `26.3`, 스냅샷 `26.4-rc-1`) 1회 일괄 포팅 및 27-Mixin Headless GameTest 회귀 검증 → 전역 후 3단계 라이브 런칭(CBT → 시즌 1 → Phase 4 확장팩, [roadmap.md](../plans/roadmap.md))

## 런타임 스택 & 현재 코드베이스 요약
- **플랫폼**: Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar()`, **전역 전 버전 동결 — `ADR-020`**), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Loom `1.19.4`, Gradle `9.8.2`, Java `25`, Kotlin `2.4.21`
- **데이터·UI**: PostgreSQL 16 + Exposed `1.6.1` + Flyway `11.20.3` (모듈별 독립 `flyway_history_<domain>` **12종** · **23개 마이그레이션 + 23개 롤백 SQL** + `LegacyFlywayMigrationBridge`) + HikariCP `6.2.1` + Polymer `0.18.7+26.3` + sgui `2.2.1+26.3` (`:suit-core` JiJ 12개 공유 런타임 JAR 번들 & `verifyCoreJarInJar` 검증)
- **로컬 테스트 & CI 환경**: 격리 PostgreSQL 16 (`SUIT_TEST_DB_*` 전용, 클라우드 자동 구성 `scripts/setup-cloud-env.sh`) + GitHub Actions CI (`.github/workflows/ci.yml`: Java 25 + PostgreSQL 16 + `skipped == 0` 강제 + Headless Server GameTest `runGameTest`)
- **멀티모듈 구성 (12개 독립 Fabric JAR + 테스트 전용 1모듈 — `ADR-017`, `ADR-018`, `ADR-020`, 0 Split Packages, 27 Mixins, 6 fail-closed PROD 모듈)**:
  - **`:suit-core`** (Core JAR, fail-closed): `SuitCoreRuntime`, 7대 API + `ResearchGate`/`SuitResearchApi` + `SuitMetricsRegistry`/`StaleDeliveryAlertSink`, `SuitJdbcSupport`/`SuitEconomyApi`/`StaleDeliveryMonitor.staleCutoffTimestamp`, `SuitSignInputGui`(공용 Sign 입력), `CoreCombatTagMixin` (1 Mixin), `core V1`
  - **`:suit-social`** (Service JAR, fail-closed): `SocialModuleBootstrap`(자체 20틱 dirty reconcile), `social V1~V3`, `SocialService` + 4종 분리, `PartyManager`, `SocialSnapshotCache`, O(1) `SocialIffResolver`
  - **`:suit-zone`** (Service JAR, fail-closed): `ZoneModuleBootstrap`, `zone V1~V2`, `ZoneService` + 4종 분리, `ZoneEnforcementController` + `ZoneBoundaryGuard`/`ZoneEnforcementTicker`, `ZoneSnapshotCache`(`bansByZone` 무할당 인덱스), `ZoneShieldCombatEngine`(`committedDbHp`/단일 CAS), **20종 `Zone*Mixin`**(`ZoneMinecartHopperMixin` 포함)
  - **`:suit-combat`** (Service JAR, fail-closed): `CombatModuleBootstrap`, `combat V1`, `CombatDefinitionRegistry`, `VirtualProjectileEngine`(무할당 슬랩·스웹트 실드), `WeaponStateMachine`, `LagCompensationBuffer`, `CombatResolutionPipeline`, `CombatBallisticIframeMixin` (1 Mixin)
  - **`:suit-economy`** (Service JAR): `EconomyModuleBootstrap`, `economy V1~V2`, `BazaarService` + 4종 분리(`readOnlyJdbc`, `users -> bazaar_settlements` 락 정렬), `ColdStartMarketMaker`(DB 기반 일일 예산·`Mutex`·주문 통합), `BazaarCoordinator`, `/bazaar`, `BazaarMarketGui`(Hypixel식 카테고리 탭·검색·`1/64/128/256/SignGui/전량`)
  - **`:suit-storage`** (Service JAR): `StorageModuleBootstrap`, `storage V1~V2`(0 `40P01` FK 제거 + `FOR NO KEY UPDATE`), `StorageService`, `ItemComponentStorageCodec`
  - **`:suit-vessel-core`** & **`:suit-mothership`** (Service JARs): `VesselCoreBootstrap`(`vessel V1`, `VesselService`), `MothershipModuleBootstrap`(`mothership V1~V2` 구매자별 멱등키, `MothershipSafezone`, `MothershipService`, `MothershipHubService`)
  - **`:suit-research`** (Service JAR, fail-closed): `ResearchModuleBootstrap`(`ResearchGate` 구현), `research V1`, `ResearchService`, `ResearchSnapshotCache`(단일비행 `Mutex` + 단조 버전)
  - **`:suit-news-quest`** (Service JAR): `NewsQuestModuleBootstrap`(`news_quest V1`), `QuestContractService`(`INV-QST-001` 선에스크로·NPC 만료 보호), `QuestVerificationEngine`
  - **`:suit-exosuit`** (Feature JAR): `ExosuitModuleBootstrap`, `exosuit V1~V5`, `SuitWornStateRegistry` + `SuitFlightController`, `SuitPartItem`/`SuitCoreItem` `WeakReference` 파싱 캐시, `SuitNanoparticleEngine`, `SuitDeploymentController`/`SuitDockService`, `SuitUtilityController`, `SuitLoadoutBlueprintService`(`SBP2:`·`/suit bp`), `SuitArmoryGui`(3-View 워크벤치·페이지네이션 SW·설계 청사진), 5종 슈트 Mixin
  - **`:suit-guild-ships`** (Feature JAR, fail-closed): `GuildShipsModuleBootstrap`(`guild_ships V1~V2` + `GuildDisbandGuard`), `GuildShipService`, `GuildShipDuelVerifier`
  - **`:suit-integration-tests`** (Test-Only): `IsolatedPostgresSchema` + 12모듈 `CrossModuleUserLockDeadlockPostgresIntegrationTest` + `ModularJarArchitectureIntegrationTest` + `EngineMicroBenchmarkTest` + Headless Server GameTest(`SuitMixinRegressionGameTest`, **27종 Mixin 전수 감사 + 14/14 통과**)

## 최근 검증 상태 (`2026-12-05` `feature/gui-overhaul-armory-bazaar` 기준)
- **테스트 & 빌드**: OpenJDK `25.0.5.1` + 격리 PostgreSQL 16 (`SUIT_TEST_DB_*`) — **JUnit 67개 스위트 총 282/282 통과(skipped 0건, Kotlin 경고 0건), Headless Server GameTest 14/14 통과(27종 Mixin 전수 감사 + 실월드 회귀), `verifyCoreJarInJar` 12개 JiJ JAR 통과, `verifyModuleJars` 12개 독립 JAR(`938`클래스/`35`패키지/0 split packages, 3계층 DAG 검증) 통과, Suit Studio 단위 테스트 `3/3` 통과**
- **SQL & 실환경 Docker DR/PITR 리허설**: `core V1` + `exosuit V1~V5` PG16 UP/DOWN(잔여 테이블 0)/RE-UP 실드라이런 통과(총 12도메인 **23 마이그레이션 + 23 롤백**) · `ops/docker-compose.prod.yml` 실컨테이너 기동 및 `recovery_target_name` PITR 승격 리허설 통과
- **불변조건**: [invariants.md](../invariants.md) 기준 **53/53 `VERIFIED`** (기존 49 + 신규 `INV-VSL-001`, `INV-MSH-001`, `INV-MM-001`, `INV-NANO-001`) · 감사 기록 [2026-12-05-full-codebase-audit.md](../audit/2026-12-05-full-codebase-audit.md) (69/69)

## 활성 계획·스펙 인덱스
- **활성 계획서**: [platform_foundation_plan.md](../plans/platform_foundation_plan.md) · [roadmap.md](../plans/roadmap.md) · [phase3a_redesign_plan.md](../plans/phase3a_redesign_plan.md)
- **핵심 스펙**: [modular_jar_architecture_spec.md](../specs/modular_jar_architecture_spec.md) · [expansion_systems_spec.md](../specs/expansion_systems_spec.md) · [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) · [phase2_5_data_driven_and_cipher_spec.md](../specs/phase2_5_data_driven_and_cipher_spec.md) · [feature_space_and_suit.md](../specs/feature_space_and_suit.md) · [system_design_v2.md](../specs/system_design_v2.md) · [masterplan_v3.md](../specs/masterplan_v3.md) · [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md)
- **완료 히스토리·아카이브**: [phases.md](../history/phases.md) · [decisions_archive.md](../history/decisions_archive.md) · `.agent/history/plans/`
