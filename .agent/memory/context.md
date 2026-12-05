# Project Context

> 완료된 Phase별 구현 상세와 과거 테스트 스위트 내역은 [phases.md](../history/phases.md)에 보관합니다. 이 문서는 **현재 활성 상태**만 간결하게 유지합니다.

## 현재 단계 (Phase)
- **현재 위치**: **`M1` 및 `M2` (테스트 안전망 & 최소 SRE 훅 2종 — `ADR-020`) 100% 완료**:
  - `M1`: `Phase 3M` 8모듈 독립 JAR + PR #15(`BUG-01~10`, `OPT-01~06`) + 대형 서비스 4종 분리 + 공통 JDBC/락 DAG 헬퍼(`SuitJdbcSupport`, `SuitEconomyApi`)
  - `M2`: Headless Minecraft `26.3` Server GameTest(`:suit-integration-tests:runGameTest`, 25종 Mixin 전수 `MixinEnvironment.audit()` + 실월드 틱 회귀 9/9 통과, 발견된 `ZoneHopperMixin` Kotlin `Companion` 기동 크래시 Java Mixin 전환 수정) · 순수 엔진 마이크로 벤치마크(`SocialIffResolver` `1.53 µs/op`·`16.5 B/op`, `ZonePolicyEvaluator` `2.13 µs/op`) · `:suit-core` 최소 SRE 훅 2종(`SuitMetricsRegistry`/`SuitMetricsSink`, `StaleDeliveryAlertSink`)
- **작업 브랜치**: `feature/m2-gametest-and-sre-hooks` (기반: `refactor/m1-service-decomposition` ← `feature/pre-discharge-strategy-adr020` ← `develop` `f93c201`)
- **다음 구현 대상 (`ADR-020` 마일스톤 순)**:
  - **최우선 — `M3` (CBT 필수 백엔드 — 순서 재배치)**: `:suit-storage`(`flyway_history_storage`, `INV-STR-001~003`) · `:suit-research`(`ResearchGate` SPI 조기 확정, `flyway_history_research`, `INV-RES-001`) · `:suit-combat` 순수 탄도·상태 머신·파이프라인·`combat V1`·**EULA 준수 비현실적 SF 무장 데이터** (`INV-CMB-001~005`, ADS·반동·150ms 손맛 튜닝은 전역 후 어댑터 분리)
  - **`M4` → `M5` → 전역 후 3단계 런칭**: `M4`(`Phase 3A-2` 로직·`vessel-core`/`mothership`/`guild-ships` 도메인 & `ZoneDuelVerifier`·`suit-news-quest` 선에스크로/자동 검증 퀘스트 원장) → `M5`(운영 Docker/WAL·PITR 이중 저장소 런북·단순 룰 기반 콜드스타트 마켓메이커·MC `27.x` 1회 일괄 포팅) → 전역 후 CBT(리소스팩·전투 손맛·안티치트·`SHIELD_ENGAGED` 전투 중 충전 밸런싱) → 시즌 1 → Phase 4 확장팩 ([roadmap.md](../plans/roadmap.md))

## 런타임 스택 & 현재 코드베이스 요약
- **플랫폼**: Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar()`, **전역 전 버전 동결 — `ADR-020`**), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Loom `1.19.4`, Gradle `9.8.2`, Java `25`, Kotlin `2.4.21`
- **데이터·UI**: PostgreSQL 16 + Exposed `1.6.1` + Flyway `11.20.3` (모듈별 독립 `flyway_history_<domain>` 5종 + `db/rollback/<domain>/` + `LegacyFlywayMigrationBridge`) + HikariCP `6.2.1` (`readOnlyJdbc`·`reWriteBatchedInserts`·`SUIT_DB_MAX_POOL_SIZE`·`SuitJdbcSupport`·`poolMetrics()`) + Polymer `0.18.7+26.3` + sgui `2.2.1+26.3` (`:suit-core` JiJ 12개 공유 런타임 JAR 번들 & `verifyCoreJarInJar` 검증)
- **로컬 테스트 & CI 환경**: 격리 PostgreSQL 16 (`SUIT_TEST_DB_*` 전용, 클라우드 자동 구성 `scripts/setup-cloud-env.sh`) + GitHub Actions CI (`.github/workflows/ci.yml`: Java 25 + PostgreSQL 16 + `skipped == 0` 강제 + Headless Server GameTest `runGameTest`)
- **멀티모듈 구성 (8개 독립 Fabric JAR + 테스트 전용 1모듈 — `ADR-017`, 0 Split Packages)**:
  - **`:suit-core`** (Core JAR): `SuitCoreRuntime`(`activeIoJobCount`·PROD fail-closed·유계 펌프 종료 드레인), 7대 API(`SuitModuleRegistry`·`CapabilityRegistry`, `SuitEventBus`, `SuitContentRegistry`, `DatabaseManager`/`SuitJdbcSupport`/`LegacyFlywayMigrationBridge`/`StaleDeliveryMonitor`+`StaleDeliveryAlertSink`/`SuitMetricsRegistry`+`SuitMetricsSink`, `SuitPermissionApi`/`SuitOwnershipApi`, `SuitEconomyApi` 전역 락 DAG, `SuitGuiApi`/`SuitTelemetryApi`), `DynamicParameterRegistry`, `InventoryDelivery`, `CombatTagTracker`, `CoreCombatTagMixin`, `ServerSessionGuard`, `/balance`, `/suitcore config`, `core V1`
  - **`:suit-social`** (Service JAR): `SocialModuleBootstrap`(`SuitPermissionApi`), `social V1~V3`, `SocialService` 파사드 + 4종 도메인 분리(`SocialRelationService`·`SocialGuildService`·`SocialDiplomacyService`·`SocialSqlSupport`), `PartyManager`, 버전 기반 `SocialSnapshotCache`(메트릭 계측)·무할당 비트마스크 O(1) `SocialIffResolver`
  - **`:suit-zone`** (Service JAR): `ZoneModuleBootstrap`(`SuitOwnershipApi`·`ZoneSuitEnforcementHook` 선택 SPI), `zone V1~V2`, `ZoneService` 파사드 + 4종 도메인 분리(`ZoneCrudService`·`ZoneLeaseService`·`ZoneShieldService`·`ZoneSqlSupport`), `ZoneEnforcementController` + `ZoneBoundaryGuard`/`ZoneEnforcementTicker` 분리, `ZoneSnapshotCache`(Fastutil·메트릭 계측)·`ZoneShieldCombatEngine`(`ShieldLiveTuple` CAS)·`/zone`·19종 `Zone*Mixin`(`ZoneHopperMixin.java` 포함)
  - **`:suit-combat`** (Service JAR — M3 EULA SF 탄도 대기): `CombatModuleBootstrap`, `CombatBallisticsModule`
  - **`:suit-economy`** (Service JAR — `suit-exosuit` 무의존): `EconomyModuleBootstrap`(`StaleDeliveryAuditor`), `economy V1~V2`, `BazaarService` 파사드 + 4종 도메인 분리(`BazaarOrderMatchingService`·`BazaarSettlementService`·`BazaarQueryService`·`BazaarSqlSupport`)·`BazaarCoordinator` 4분할·`BazaarReadGuard`/`LazyStorageFeeCalculator`, `/bazaar`, `BazaarMarketGui`/`BazaarSettlementGui`
  - **`:suit-vessel-core`** & **`:suit-mothership`** (Service JARs — 골격 완료, M4 본구현 예정): `VesselCoreBootstrap`, `MothershipModuleBootstrap`/`MothershipSafezone`(스냅샷 참조 캐시)
  - **`:suit-exosuit`** (Feature JAR — `suit-economy` 무의존): `ExosuitModuleBootstrap`(정렬된 종료 훅·`ZoneSuitEnforcementHook`·`GuiBeforeOpenEvent`·`StaleDeliveryAuditor` 2종), `exosuit V1~V3`, 슈트 캐리어(`CustomData ===` 경량 캐시)·물리 코어/부품·무기고 워크벤치·전투 핫바·암호키·확정 사망(지수 백오프 DB 재시도)·무기 브로드페이즈 레이캐스트/단조 쿨다운, 5종 슈트 Mixin, `/suit`(+`/suit config` 마운트)
  - **`:suit-integration-tests`** (Test-Only): 크로스모듈 통합·동시성·보안 회귀 + `ModularJarArchitectureIntegrationTest` + `Audit2026HardeningAndOptTest` + `EngineMicroBenchmarkTest` + Headless Server GameTest(`src/gametest`, `SuitMixinRegressionGameTest`)

## 최근 검증 상태 (`2026-12-05` `M2` Headless Server GameTest & 최소 SRE 훅 2종 완료 기준)
- **테스트 & 빌드**: OpenJDK `25.0.5.1` + 격리 PostgreSQL 16 (`SUIT_TEST_DB_*`)에서 `./gradlew test build assembleModules verifyModuleJars --no-daemon --warning-mode=summary` 통과 — **JUnit 51개 스위트 총 221/221 통과(skipped 0건), Headless Server GameTest 9/9 통과(5.88s, 25종 Mixin 전수 감사 포함), Kotlin 경고 0건, `verifyCoreJarInJar` 12개 JiJ JAR 통과, `verifyModuleJars` 8개 독립 JAR(692클래스/30패키지/0 split packages, 3계층 DAG 검증) 통과, `git diff --check` 통과**
- **불변조건**: [invariants.md](../invariants.md) 기준 **39/39 `VERIFIED`** (기존 39/39 무회귀 유지)

## 활성 계획·스펙 인덱스
- **활성 계획서**: [platform_foundation_plan.md](../plans/platform_foundation_plan.md) · [roadmap.md](../plans/roadmap.md) · [phase3a_redesign_plan.md](../plans/phase3a_redesign_plan.md)
- **핵심 스펙**: [modular_jar_architecture_spec.md](../specs/modular_jar_architecture_spec.md) · [expansion_systems_spec.md](../specs/expansion_systems_spec.md) · [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) · [phase2_5_data_driven_and_cipher_spec.md](../specs/phase2_5_data_driven_and_cipher_spec.md) · [feature_space_and_suit.md](../specs/feature_space_and_suit.md) · [system_design_v2.md](../specs/system_design_v2.md) · [masterplan_v3.md](../specs/masterplan_v3.md) · [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md)
- **완료 히스토리·아카이브**: [phases.md](../history/phases.md) · [decisions_archive.md](../history/decisions_archive.md) · `.agent/history/plans/` ([phase3m_existing_code_modular_refactor_plan.md](../history/plans/phase3m_existing_code_modular_refactor_plan.md), [audit_hardening_52_plan.md](../history/plans/audit_hardening_52_plan.md) 포함)
