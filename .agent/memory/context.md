# Project Context

> 완료된 Phase별 구현 상세와 과거 테스트 스위트 내역은 [phases.md](../history/phases.md)에 보관합니다. 이 문서는 **현재 활성 상태**만 간결하게 유지합니다.

## 현재 단계 (Phase)
- **현재 위치**: **`Phase 3M` (기존 코드 3계층 독립 Fabric JAR 8모듈 전환, `ADR-017`) 완료** — 기존 5모듈(`:core-design`, `:social`, `:zone-protection`, `:combat-ballistics`, `:suit-game`)을 **8개 독립 Fabric Mod JAR**(`:suit-core`, `:suit-social`, `:suit-zone`, `:suit-combat`, `:suit-economy`, `:suit-vessel-core`, `:suit-mothership`, `:suit-exosuit`) + 테스트 전용 `:suit-integration-tests`로 무회귀 재편 완료 (`INV-MOD-001 ~ 003` 추가·검증 완료)
- **기준 브랜치**: `develop` → 현재 작업 브랜치 `fix/audit-hardening-and-perf-opt` (`BUG-01 ~ BUG-10` 결함 수정 및 `OPT-01 ~ OPT-06` CPU/Heap/DB 최적화 완료)
- **다음 구현 대상**:
  - **최우선 다음 기능 — `Phase 3P Stage 3` (`:suit-combat`)** ([platform_foundation_plan.md](../plans/platform_foundation_plan.md) §5, `ADR-014`/`ADR-016`/`ADR-017`): `:suit-combat` 독립 Service JAR에서 `combat V1` TaCZ 기반 통합 서버사이드 탄도 물리(가상 탄도체·거리 감쇠·부위별 히트박스·`armor_ignore`·엄폐물 관통·히트스캔)·실물 탄약/약실(+1)/재장전(`F`)/ADS/반동/5부착물·탄환 전용 i-frame 우회·150ms 핑 보정 구현 및 `:suit-exosuit`/`ZoneShieldDamageKind` 통합 (`INV-CMB-001 ~ 005` 예정)
  - **후속 확장 모듈 (`ADR-018 ~ ADR-019`)**: `Phase 3A-2`(나노입자·4대 전개·유틸 모듈) → `Phase 3B`(`:suit-storage`, `:suit-vessel-core`/`:suit-mothership` 본구현, `:suit-research`, `:suit-guild-ships`, `:suit-industry`) → `Phase 4`(`:suit-news-quest`, `:suit-construction`, `:suit-robotics`, `:suit-planets`) ([expansion_systems_spec.md](../specs/expansion_systems_spec.md))

## 런타임 스택 & 현재 코드베이스 요약
- **플랫폼**: Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar()`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Loom `1.19.4`, Gradle `9.8.2`, Java `25`, Kotlin `2.4.21`
- **데이터·UI**: PostgreSQL 16 + Exposed `1.6.1` + Flyway `11.20.3` (모듈별 독립 `flyway_history_<domain>` 5종 + `db/rollback/<domain>/` + `LegacyFlywayMigrationBridge`) + HikariCP `6.2.1` (`readOnlyJdbc` autocommit 조회·`reWriteBatchedInserts`·`SUIT_DB_MAX_POOL_SIZE`) + Polymer `0.18.7+26.3` + sgui `2.2.1+26.3` (`:suit-core` JiJ 12개 공유 런타임 JAR 번들 & `verifyCoreJarInJar` 검증)
- **로컬 테스트 & CI 환경**: 격리 PostgreSQL 16 (`SUIT_TEST_DB_*` 전용, 클라우드 자동 구성 `scripts/setup-cloud-env.sh`) + GitHub Actions CI (`.github/workflows/ci.yml`: Java 25 + PostgreSQL 16 + `skipped == 0` 강제)
- **멀티모듈 구성 (8개 독립 Fabric JAR + 테스트 전용 1모듈 — `ADR-017`, 0 Split Packages)**:
  - **`:suit-core`** (Core JAR): `SuitCoreRuntime`(`CoreModuleBootstrap` PROD fail-closed·유계 펌프 종료 드레인·`nanoTime`·타임아웃 취소·`SERVER_STARTING` 스레드 바인딩), 7대 API(`SuitModuleRegistry`·`CapabilityRegistry`, `SuitEventBus` `Error` 재전파/`ignoreCancelled`, `SuitContentRegistry`, `DatabaseManager`/`LegacyFlywayMigrationBridge`/`StaleDeliveryMonitor` 10s 하한·동기화, `SuitPermissionApi`/`SuitOwnershipApi`, `SuitEconomyApi`, `SuitGuiApi`/`SuitTelemetryApi`), `DynamicParameterRegistry`(단일 원자 상태·전역 락 DAG·`readOnlyJdbc`), `InventoryDelivery`(비트마스크), `CombatTagTracker`(단조 시계), `CoreCombatTagMixin`, `ServerSessionGuard`(런타임 캐시), `/balance`, `/suitcore config`, `core V1`
  - **`:suit-social`** (Service JAR): `SocialModuleBootstrap`(`SuitPermissionApi`), `social V1~V3`, 친구·차단·파티(`PartyState` 캐시)·길드 RBAC·2단계 초대·외교·용병(플레이어당 활성 상한 5건), 버전 기반 `SocialSnapshotCache`(in-place 맵 최적화)·무할당 비트마스크 O(1) `SocialIffResolver`(`isFriendlyToGuild` 통합)
  - **`:suit-zone`** (Service JAR): `ZoneModuleBootstrap`(`SuitOwnershipApi`·`ZoneSuitEnforcementHook` 선택 SPI), `zone V1~V2`, 계층형 3D 보호구역(정밀 다각형 겹침·순환 부모 가드·Fastutil `Long2ObjectMap` 청크 인덱스)·버전 기반 `ZoneSnapshotCache`·원자적 `ShieldLiveTuple` CAS 프로토스 실드(`applyRechargeDelta` 에포크 멱등·`restoreDirty`)·배타 임대·`ZoneEnforcementController`(단조 시계)·`/zone`·19종 `Zone*Mixin`
  - **`:suit-combat`** (Service JAR — Stage 3 대기): `CombatModuleBootstrap`, `CombatBallisticsModule`
  - **`:suit-economy`** (Service JAR — `suit-exosuit` 무의존): `EconomyModuleBootstrap`(`StaleDeliveryAuditor`), `economy V1~V2`, `BazaarService`(세금 `Long` 포화·배치 정산 예약/확정·단일 JOIN 마켓 요약·`readOnlyJdbc`)·`BazaarCoordinator`(구조적 suspend 세션 브릿지/`finally` 락 해제·24건 배치 수령)·`BazaarReadGuard`(단조 시계·버킷 분리·전역 단일비행·버전 가드·활성 아이템 캐시)/`LazyStorageFeeCalculator`, `/bazaar`, `BazaarMarketGui`/`BazaarSettlementGui`
  - **`:suit-vessel-core`** & **`:suit-mothership`** (Service JARs — 골격 완료): `VesselCoreBootstrap`, `MothershipModuleBootstrap`/`MothershipSafezone`(스냅샷 참조 캐시)
  - **`:suit-exosuit`** (Feature JAR — `suit-economy` 무의존): `ExosuitModuleBootstrap`(정렬된 종료 훅·`ZoneSuitEnforcementHook`·`GuiBeforeOpenEvent`·`StaleDeliveryAuditor` 2종), `exosuit V1~V3`, 슈트 캐리어(`CustomData ===` 경량 캐시)·물리 코어/부품·무기고 워크벤치(`SuitArmoryGui` 단일 슬롯 회수 overflow 보존·`SuitArmoryService` `delivery_token=NULL` 일관화)·전투 핫바(단일 슬롯/캐시 투영)·암호키·확정 사망(지수 백오프 재시도·청크 언로드/종료 DB 보존)·무기 브로드페이즈 레이캐스트/단조 쿨다운, 5종 슈트 Mixin, `/suit`(+`/suit config` 마운트)
  - **`:suit-integration-tests`** (Test-Only): 크로스모듈 통합·동시성·보안 회귀 + `ModularJarArchitectureIntegrationTest`(`INV-MOD-001 ~ 003`) + `Audit2026HardeningAndOptTest`

## 최근 검증 상태 (`2026-12-04` BUG-01~10 결함 하드닝 & OPT-01~06 성능 최적화 완료 기준)
- **테스트 & 빌드**: OpenJDK `25.0.5.1` + 격리 PostgreSQL 16 (`SUIT_TEST_DB_*`)에서 `./gradlew test build assembleModules verifyModuleJars --no-daemon --warning-mode=summary` 통과 — **49개 스위트 총 218/218 통과, skipped 0건, Kotlin 경고 0건, `verifyCoreJarInJar` 12개 JiJ JAR 통과, `verifyModuleJars` 8개 독립 JAR(668클래스/30패키지/0 split packages, 전 모듈 3계층 DAG 검증) 통과, `git diff --check` 통과**
- **불변조건**: [invariants.md](../invariants.md) 기준 **39/39 `VERIFIED`** (기존 39/39 무회귀 + `AuditHardeningExosuitTest`·`Audit2026HardeningAndOptTest` 동시성/회귀 검증 추가)

## 활성 계획·스펙 인덱스
- **활성 계획서**: [platform_foundation_plan.md](../plans/platform_foundation_plan.md) · [roadmap.md](../plans/roadmap.md) · [phase3a_redesign_plan.md](../plans/phase3a_redesign_plan.md)
- **핵심 스펙**: [modular_jar_architecture_spec.md](../specs/modular_jar_architecture_spec.md) · [expansion_systems_spec.md](../specs/expansion_systems_spec.md) · [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) · [phase2_5_data_driven_and_cipher_spec.md](../specs/phase2_5_data_driven_and_cipher_spec.md) · [feature_space_and_suit.md](../specs/feature_space_and_suit.md) · [system_design_v2.md](../specs/system_design_v2.md) · [masterplan_v3.md](../specs/masterplan_v3.md) · [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md)
- **완료 히스토리·아카이브**: [phases.md](../history/phases.md) · [decisions_archive.md](../history/decisions_archive.md) · `.agent/history/plans/` ([phase3m_existing_code_modular_refactor_plan.md](../history/plans/phase3m_existing_code_modular_refactor_plan.md), [audit_hardening_52_plan.md](../history/plans/audit_hardening_52_plan.md) 포함)
