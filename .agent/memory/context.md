# Project Context

> 완료된 Phase별 구현 상세와 과거 테스트 스위트 내역은 [phases.md](../history/phases.md)에 보관합니다. 이 문서는 **현재 활성 상태**만 간결하게 유지합니다.

## 현재 단계 (Phase)
- **현재 위치**: **`Phase 3M` (기존 코드 3계층 독립 Fabric JAR 8모듈 전환, `ADR-017`) 완료** — 기존 5모듈(`:core-design`, `:social`, `:zone-protection`, `:combat-ballistics`, `:suit-game`)을 **8개 독립 Fabric Mod JAR**(`:suit-core`, `:suit-social`, `:suit-zone`, `:suit-combat`, `:suit-economy`, `:suit-vessel-core`, `:suit-mothership`, `:suit-exosuit`) + 테스트 전용 `:suit-integration-tests`로 무회귀 재편 완료 (`INV-MOD-001 ~ 003` 추가·검증 완료)
- **기준 브랜치**: `develop` (`ac29f2b`, PR #13 병합 완료 → 후속 리팩터링·CI 브랜치 `refactor/cache-bazaar-armory-ci-hardening`)
- **다음 구현 대상**:
  - **최우선 다음 기능 — `Phase 3P Stage 3` (`:suit-combat`)** ([platform_foundation_plan.md](../plans/platform_foundation_plan.md) §5, `ADR-014`/`ADR-016`/`ADR-017`): `:suit-combat` 독립 Service JAR에서 `combat V1` TaCZ 기반 통합 서버사이드 탄도 물리(가상 탄도체·거리 감쇠·부위별 히트박스·`armor_ignore`·엄폐물 관통·히트스캔)·실물 탄약/약실(+1)/재장전(`F`)/ADS/반동/5부착물·탄환 전용 i-frame 우회·150ms 핑 보정 구현 및 `:suit-exosuit`/`ZoneShieldDamageKind` 통합 (`INV-CMB-001 ~ 005` 예정)
  - **후속 확장 모듈 (`ADR-018 ~ ADR-019`)**: `Phase 3A-2`(나노입자·4대 전개·유틸 모듈) → `Phase 3B`(`:suit-storage`, `:suit-vessel-core`/`:suit-mothership` 본구현, `:suit-research`, `:suit-guild-ships`, `:suit-industry`) → `Phase 4`(`:suit-news-quest`, `:suit-construction`, `:suit-robotics`, `:suit-planets`) ([expansion_systems_spec.md](../specs/expansion_systems_spec.md))

## 런타임 스택 & 현재 코드베이스 요약
- **플랫폼**: Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar()`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Loom `1.19.4`, Gradle `9.8.2`, Java `25`, Kotlin `2.4.21`
- **데이터·UI**: PostgreSQL 16 + Exposed `1.6.1` + Flyway `11.20.3` (모듈별 독립 `flyway_history_<domain>` 5종 + `db/rollback/<domain>/` + `LegacyFlywayMigrationBridge`) + HikariCP `6.2.1` + Polymer `0.18.7+26.3` + sgui `2.2.1+26.3` (`:suit-core` JiJ 12개 공유 런타임 JAR 번들 & `verifyCoreJarInJar` 검증)
- **로컬 테스트 & CI 환경**: 격리 PostgreSQL 16 (`SUIT_TEST_DB_*` 전용, 클라우드 자동 구성 `scripts/setup-cloud-env.sh`) + GitHub Actions CI (`.github/workflows/ci.yml`: Java 25 + PostgreSQL 16 + `skipped == 0` 강제)
- **멀티모듈 구성 (8개 독립 Fabric JAR + 테스트 전용 1모듈 — `ADR-017`, 0 Split Packages)**:
  - **`:suit-core`** (Core JAR): `SuitCoreRuntime`/`SuitCoreMod`, 7대 API(`SuitModuleRegistry`·`CapabilityRegistry`, `SuitEventBus`, `SuitContentRegistry`, `DatabaseManager`/`LegacyFlywayMigrationBridge`/`StaleDeliveryMonitor`, `SuitPermissionApi`/`SuitOwnershipApi`, `SuitEconomyApi`, `SuitGuiApi`/`SuitTelemetryApi`), `DynamicParameterRegistry`, `InventoryDelivery`, `CombatTagTracker`, `CoreCombatTagMixin`, `ServerSessionGuard`, `/balance`, `/suitcore config`, `core V1`
  - **`:suit-social`** (Service JAR): `SocialModuleBootstrap`(`SuitPermissionApi`), `social V1~V3`, 친구·차단·파티·길드 RBAC·2단계 초대·외교·용병(플레이어당 활성 상한 5건), 버전 기반 `SocialSnapshotCache`·상수 바운드 O(1) `SocialIffResolver`
  - **`:suit-zone`** (Service JAR): `ZoneModuleBootstrap`(`SuitOwnershipApi`·`ZoneSuitEnforcementHook` 선택 SPI), `zone V1~V2`, 계층형 3D 보호구역·버전 기반 `ZoneSnapshotCache`·프로토스 실드·배타 임대·`ZoneEnforcementController`·`/zone`·19종 `Zone*Mixin`
  - **`:suit-combat`** (Service JAR — Stage 3 대기): `CombatModuleBootstrap`, `CombatBallisticsModule`
  - **`:suit-economy`** (Service JAR — `suit-exosuit` 무의존): `EconomyModuleBootstrap`(`StaleDeliveryAuditor`), `economy V1~V2`, `BazaarService`·`BazaarCoordinator`(파사드)+`BazaarTradeFlow`/`BazaarOrderFlow`/`BazaarSettlementDelivery`·`BazaarReadGuard`/`LazyStorageFeeCalculator`, `/bazaar`, `BazaarMarketGui`/`BazaarSettlementGui`
  - **`:suit-vessel-core`** & **`:suit-mothership`** (Service JARs — 골격 완료): `VesselCoreBootstrap`, `MothershipModuleBootstrap`/`MothershipSafezone`
  - **`:suit-exosuit`** (Feature JAR — `suit-economy` 무의존): `ExosuitModuleBootstrap`(`ZoneSuitEnforcementHook`·`GuiBeforeOpenEvent`·`StaleDeliveryAuditor` 2종), `exosuit V1~V3`, 슈트 캐리어·물리 코어/부품·무기고 워크벤치(`ArmoryCommitCoordinator` 반환값 검증/재시도·부분 stale `split` 복구)·전투 핫바·암호키·사망 드롭, 5종 슈트 Mixin, `/suit`(+`/suit config` 마운트), `SuitArmoryGui`
  - **`:suit-integration-tests`** (Test-Only): 크로스모듈 통합·동시성·보안 회귀 + `ModularJarArchitectureIntegrationTest`(`INV-MOD-001 ~ 003`)

## 최근 검증 상태 (`2026-12-04` 스냅샷 버전·IFF O(1)·BazaarCoordinator 분리·Armory 복구·CI 하드닝 완료 기준)
- **테스트 & 빌드**: OpenJDK `25.0.5.1` + 격리 PostgreSQL 16 (`SUIT_TEST_DB_*`)에서 `./gradlew test build --no-daemon --warning-mode=summary` 통과 — **47개 스위트 총 207/207 통과, skipped 0건, Kotlin 경고 0건, `verifyCoreJarInJar` 12개 JiJ JAR 통과, `verifyModuleJars` 8개 독립 JAR(657클래스/30패키지/0 split packages) 통과, `git diff --check` 통과**
- **불변조건**: [invariants.md](../invariants.md) 기준 **39/39 `VERIFIED`** (기존 36/36 무회귀 + 신규 `INV-MOD-001 ~ 003` 검증 완료)

## 활성 계획·스펙 인덱스
- **활성 계획서**: [platform_foundation_plan.md](../plans/platform_foundation_plan.md) · [roadmap.md](../plans/roadmap.md) · [phase3a_redesign_plan.md](../plans/phase3a_redesign_plan.md)
- **핵심 스펙**: [modular_jar_architecture_spec.md](../specs/modular_jar_architecture_spec.md) · [expansion_systems_spec.md](../specs/expansion_systems_spec.md) · [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) · [phase2_5_data_driven_and_cipher_spec.md](../specs/phase2_5_data_driven_and_cipher_spec.md) · [feature_space_and_suit.md](../specs/feature_space_and_suit.md) · [system_design_v2.md](../specs/system_design_v2.md) · [masterplan_v3.md](../specs/masterplan_v3.md) · [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md)
- **완료 히스토리·아카이브**: [phases.md](../history/phases.md) · [decisions_archive.md](../history/decisions_archive.md) · `.agent/history/plans/` ([phase3m_existing_code_modular_refactor_plan.md](../history/plans/phase3m_existing_code_modular_refactor_plan.md), [audit_hardening_52_plan.md](../history/plans/audit_hardening_52_plan.md) 포함)
