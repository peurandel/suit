# Project Context

> 완료된 Phase별 구현 상세와 과거 테스트 스위트 내역은 [phases.md](../history/phases.md)에 보관합니다. 이 문서는 **현재 활성 상태**만 간결하게 유지합니다.

## 현재 단계 (Phase)
- **현재 위치**: **`M1` · `M2` · `M3` (CBT 필수 백엔드 — `ADR-020`) 100% 완료**:
  - `M1`: `Phase 3M` 독립 JAR + PR #15(`BUG-01~10`, `OPT-01~06`) + 대형 서비스 4종 분리 + 공통 JDBC/락 DAG 헬퍼(`SuitJdbcSupport`, `SuitEconomyApi`)
  - `M2`: Headless Minecraft `26.3` Server GameTest(`:suit-integration-tests:runGameTest`) · 순수 엔진 마이크로 벤치마크 · `:suit-core` 최소 SRE 훅 2종(`SuitMetricsRegistry`/`SuitMetricsSink`, `StaleDeliveryAlertSink`)
  - `M3`:
    - **M3-1 `:suit-storage`** (`flyway_history_storage`, `INV-STR-001 ~ 003`): 2계층 저장소(DB 가상 Cargo 3단계 `AVAILABLE -> DELIVERING -> DELIVERED` 인출·모선 개인 Cargo 약탈 영구 불가·작위/제재 `WITHDRAW_ONLY`/동결/몰수 감사 로그·길드 `BREACHED` 16-way 동시 약탈 락 + Item-Component 중첩 깊이 1 & 64 KiB 가드)
    - **M3-2 `:suit-research`** (`flyway_history_research`, `:suit-core` `ResearchGate` SPI, `INV-RES-001`): 미로드 시 `UNLOCKED` 폴백(`INV-MOD-001`), Pacing Cap(`max_donation_ratio` + `min_unlock_at`), 멱등 영수증(`receipt_id`), 단조 해금(`LOCKED -> ACTIVE -> UNLOCKED`), 시즌 불변 영구 코스메틱(`account_cosmetic_entitlements`)
    - **M3-3 `:suit-combat`** (`flyway_history_combat` `combat V1`, `INV-CMB-001 ~ 005`): EULA 준수 비현실적 SF 무장/탄약/5부착물 시드, `VirtualProjectileEngine`(스웹트 레이캐스트·히트스캔·거리 감쇠·비례 `HitZone`·`armor_ignore`+STF 탄속 방호·관통), `WeaponStateMachine`(원자적 장전·약실 `+1`·`drawTimeMs`), `LagCompensationBuffer`(4틱 링 버퍼·`0..150ms` 클램핑·현재 월드 차폐), `CombatBallisticIframeMixin`(MC `26.3` `damageCooldownTime` 기반 탄도체 전용 i-frame 우회), `CombatResolutionPipeline`(IFF·양방향 구역·`SHIELD_ENGAGED` 1회 흡수·비대칭 벙커·Lock-in CQB·얇은 `CombatFeelAdapter` 경계)
- **작업 브랜치**: `feature/m3-cbt-core-backends` (기반: `feature/m2-gametest-and-sre-hooks` ← `refactor/m1-service-decomposition` ← `feature/pre-discharge-strategy-adr020` ← `develop` `f93c201`)
- **다음 구현 대상 (`ADR-020` 마일스톤 순)**:
  - **최우선 — `M4` (확장 토대 및 온보딩 기반)**: `Phase 3A-2` 로직(나노입자 제3 자원·4대 전개 모드·채굴/공병 유틸) · `:suit-vessel-core`/`:suit-mothership`/`:suit-guild-ships` 도메인·DB·`ZoneDuelVerifier` 실구현체 · `:suit-news-quest` 계약 퀘스트 원장(`quest_contracts`, `quest_claims`, `INV-QST-001`)
  - **`M5` → 전역 후 3단계 런칭**: `M5`(운영 Docker/WAL·PITR 이중 저장소 런북·단순 룰 기반 콜드스타트 마켓메이커·MC `27.x` 1회 일괄 포팅) → 전역 후 CBT → 시즌 1 → Phase 4 확장팩 ([roadmap.md](../plans/roadmap.md))

## 런타임 스택 & 현재 코드베이스 요약
- **플랫폼**: Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar()`, **전역 전 버전 동결 — `ADR-020`**), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Loom `1.19.4`, Gradle `9.8.2`, Java `25`, Kotlin `2.4.21`
- **데이터·UI**: PostgreSQL 16 + Exposed `1.6.1` + Flyway `11.20.3` (모듈별 독립 `flyway_history_<domain>` 8종 + `db/rollback/<domain>/` + `LegacyFlywayMigrationBridge`) + HikariCP `6.2.1` + Polymer `0.18.7+26.3` + sgui `2.2.1+26.3` (`:suit-core` JiJ 12개 공유 런타임 JAR 번들 & `verifyCoreJarInJar` 검증)
- **로컬 테스트 & CI 환경**: 격리 PostgreSQL 16 (`SUIT_TEST_DB_*` 전용, 클라우드 자동 구성 `scripts/setup-cloud-env.sh`) + GitHub Actions CI (`.github/workflows/ci.yml`: Java 25 + PostgreSQL 16 + `skipped == 0` 강제 + Headless Server GameTest `runGameTest`)
- **멀티모듈 구성 (10개 독립 Fabric JAR + 테스트 전용 1모듈 — `ADR-017`, `ADR-018`, `ADR-020`, 0 Split Packages)**:
  - **`:suit-core`** (Core JAR): `SuitCoreRuntime`, 7대 API + `ResearchGate`/`SuitResearchApi`(미로드 시 `UNLOCKED` 폴백) + `SuitMetricsRegistry`/`StaleDeliveryAlertSink`, `SuitJdbcSupport`, `SuitEconomyApi`, `CoreCombatTagMixin`, `/balance`, `/suitcore config`, `core V1`
  - **`:suit-social`** (Service JAR): `SocialModuleBootstrap`, `social V1~V3`, `SocialService` 파사드 + 4종 도메인 분리, `PartyManager`, `SocialSnapshotCache`, O(1) `SocialIffResolver`
  - **`:suit-zone`** (Service JAR): `ZoneModuleBootstrap`, `zone V1~V2`, `ZoneService` 파사드 + 4종 도메인 분리, `ZoneEnforcementController` + `ZoneBoundaryGuard`/`ZoneEnforcementTicker`, `ZoneSnapshotCache`, `ZoneShieldCombatEngine`, `/zone`, 19종 `Zone*Mixin`
  - **`:suit-combat`** (Service JAR): `CombatModuleBootstrap`, `combat V1`, `CombatDefinitionRegistry`, `VirtualProjectileEngine`, `WeaponStateMachine`, `LagCompensationBuffer`, `CombatResolutionPipeline`, `CombatBallisticIframeMixin` (1종 Mixin)
  - **`:suit-economy`** (Service JAR — `suit-exosuit` 무의존): `EconomyModuleBootstrap`, `economy V1~V2`, `BazaarService` 파사드 + 4종 도메인 분리, `BazaarCoordinator`, `/bazaar`, `sgui`
  - **`:suit-storage`** (Service JAR — `suit-social`/`suit-zone` 무의존): `StorageModuleBootstrap`(`StaleDeliveryAuditor`), `storage V1`, `StorageService`, `ItemComponentStorageCodec`
  - **`:suit-vessel-core`** & **`:suit-mothership`** (Service JARs — `M4-2` 완료): `VesselCoreBootstrap`(`vessel V1`, `VesselService`), `MothershipModuleBootstrap`(`mothership V1`, `MothershipSafezone`, `MothershipService` 의회/조선소, `MothershipHubService` `CapabilityRegistry` 마운트)
  - **`:suit-research`** (Service JAR): `ResearchModuleBootstrap`(`ResearchGate` 구현), `research V1`, `ResearchService`, `ResearchSnapshotCache`
  - **`:suit-news-quest`** (Service JAR — `M4-3` 완료): `NewsQuestModuleBootstrap`(`news_quest V1`), `QuestContractService`(`INV-QST-001` 선에스크로·단일 정산·환불 보존·온보딩 NPC 3종), `QuestVerificationEngine`
  - **`:suit-exosuit`** (Feature JAR — `suit-economy` 무의존): `ExosuitModuleBootstrap`, `exosuit V1~V4`, 슈트 캐리어·물리 무기고·전투 핫바·암호키·확정 사망·나노입자(`SuitNanoparticleEngine`)·4대 전개/도킹(`SuitDeploymentController`/`SuitDockService`)·비전투 유틸(`SuitUtilityController`), 5종 슈트 Mixin, `/suit`
  - **`:suit-guild-ships`** (Feature JAR — `M4-2` 완료): `GuildShipsModuleBootstrap`(`guild_ships V1`), `GuildShipService`, `GuildShipDuelVerifier`(`ZoneRuntime.duelVerifier` 실구현체)
  - **`:suit-integration-tests`** (Test-Only): 크로스모듈 통합·동시성·보안 회귀 + `ModularJarArchitectureIntegrationTest` + `EngineMicroBenchmarkTest` + Headless Server GameTest(`SuitMixinRegressionGameTest`, 26종 Mixin 전수 감사)

## 최근 검증 상태 (`2026-12-05` `M4` 완료 + `M5-1` DR/Docker · `M5-2` 콜드스타트 마켓메이커 + 저장소 위생 통합 기준)
- **테스트 & 빌드**: OpenJDK `25.0.5.1` + 격리 PostgreSQL 16 (`SUIT_TEST_DB_*`)에서 `./gradlew test build assembleModules verifyModuleJars --no-daemon --warning-mode=summary` 통과 — **JUnit 64개 스위트 총 257/257 통과(skipped 0건, `CrossModuleUserLockDeadlockPostgresIntegrationTest` · `ColdStartMarketMakerPostgresIntegrationTest` 포함), Headless Server GameTest 11/11 통과(26종 Mixin 전수 감사), `verifyCoreJarInJar` 12개 JiJ JAR 통과, `verifyModuleJars` 12개 독립 JAR(892클래스/35패키지/0 split packages, 3계층 DAG 검증) 통과, `bash -n ops/scripts/backup-dual-store.sh` 및 `git diff --check` 통과**
- **불변조건**: [invariants.md](../invariants.md) 기준 **49/49 `VERIFIED`** (기존 48 + 신규 `INV-QST-001`)

## 활성 계획·스펙 인덱스
- **활성 계획서**: [platform_foundation_plan.md](../plans/platform_foundation_plan.md) · [roadmap.md](../plans/roadmap.md) · [phase3a_redesign_plan.md](../plans/phase3a_redesign_plan.md)
- **핵심 스펙**: [modular_jar_architecture_spec.md](../specs/modular_jar_architecture_spec.md) · [expansion_systems_spec.md](../specs/expansion_systems_spec.md) · [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) · [phase2_5_data_driven_and_cipher_spec.md](../specs/phase2_5_data_driven_and_cipher_spec.md) · [feature_space_and_suit.md](../specs/feature_space_and_suit.md) · [system_design_v2.md](../specs/system_design_v2.md) · [masterplan_v3.md](../specs/masterplan_v3.md) · [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md)
- **완료 히스토리·아카이브**: [phases.md](../history/phases.md) · [decisions_archive.md](../history/decisions_archive.md) · `.agent/history/plans/`
