# Project Context

> 완료된 Phase별 구현 상세와 과거 테스트 스위트 내역은 [phases.md](../history/phases.md)에 보관합니다. 이 문서는 **현재 활성 상태**만 간결하게 유지합니다.

## 현재 단계 (Phase)
- **현재 위치**: `Phase 3A-1.5` + 글리치 감사 `CRITICAL` (`C-1`, `C-3~C-9`) · `HIGH` (`H-1~H-10`) · **`MEDIUM` (`M-1 ~ M-9`) · `LOW` (`L-3`/`L-4`) 보안 하드닝 구현 및 전체 검증 완료(PR #1 `develop` 머지)** + `ADR-014` 플랫폼 기반 계획(`Phase 3P`) 수립 + **`ADR-015` 착수 전 기획 최신화**(행성 길드 거점 보호·길드 RBAC/외교 `Phase 3P` 이관·전투 핫바 표기 통일)
- **작업 브랜치**: `develop` (PR #1 `fix/critical-glitch-hardening` 머지 완료, `736284c`) / 기획 최신화 `feature/docs-sync-phase3p`
- **다음 구현 대상**:
  - **최우선 — `Phase 3P (Platform Foundation)`** ([platform_foundation_plan.md](../plans/platform_foundation_plan.md), `ADR-014`/`ADR-015`): ① Gradle 멀티모듈 전환 + `social` (친구·파티·길드 RBAC·외교·용병·IFF) → ② `zone-protection` (계층형 3D 보호구역·함선/행성 길드 거점 상태·임대/승선권·`C-2`/`H-10` 종결) → ③ `combat-ballistics` (바닐라+Polymer TaCZ 탄도·장전·ADS·반동·i-frame·핑 보정) → 이후 `Phase 3A-2` 및 `core-design`

## 런타임 스택 & 현재 코드베이스 요약
- **플랫폼**: Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar()`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Loom `1.19.4`, Gradle `9.8.2`, Java `25`, Kotlin `2.4.21`
- **데이터·UI**: PostgreSQL 16 + Exposed `1.6.1` + Flyway `11.20.3` (`V1 ~ V6` + `rollback/V4 ~ V6`) + HikariCP `6.2.1` / Polymer `0.18.7+26.3` + sgui `2.2.1+26.3`
- **로컬 테스트 환경**: 격리 PostgreSQL 16 (`SUIT_TEST_DB_*` 전용)
- **활성 패키지 구성 (`prd.minecraft.suit`)**:
  - `Suit`, `thread`(`ServerSessionGuard`), `event`(`PlayerJoinListener`), `world`(`MothershipSafezone`), `mixin`(`ServerPlayerDeathMixin`, `ServerGamePacketListenerCombatMixin`, `ArmorSlotCipherMixin`, `EquippableSwapMixin`, `LivingEntityHurtMixin`)
  - `database`(`DatabaseConfig`/`DatabaseManager`/`UserRepository`) · `config`(`DynamicParameterRegistry`)
  - `bazaar`(`BazaarService`, `BazaarCoordinator`, `BazaarItemResolver`, `InventoryDelivery`, `LazyStorageFeeCalculator`, `StaleDeliveryMonitor`)
  - `exosuit`(캐리어 `ExosuitCarrierItem`/`SuitCarrierCodec`, 설계도 `SuitBlueprintRegistry`, 암호화 `CipherKeyItem`/`SuitCipherOperations`, 데이터 계약·모델 `SuitAssemblyContract`/`SuitPartDefinition`/`SuitPartLoadout`/`SuitPartCatalog`/`SuitPartRegistry`, 무기고 워크벤치 `ArmoryStationBlock`/`ArmoryWorkbenchSession`/`WorkbenchEscrow`/`WorkbenchInventory`/`WorkbenchAssembler`/`WorkbenchDetachAccounting`/`ArmoryCommitCoordinator`/`ArmoryDeliveryModels`/`SuitArmoryService`, 전투·방호·비행·사망 `SuitDefenseMitigation`/`SuitCombatModeController`/`SuitWeaponController`/`SuitFlightController`/`SuitDeathListener`, `SuitService`)
  - `gui`(`BazaarMarketGui`, `BazaarSettlementGui`, `SuitArmoryGui`) · `command`(`BalanceCommand`, `BazaarCommand`, `SuitCommand` 및 서브커맨드 4종)

## 최근 검증 상태 (`2026-12-01`, CRITICAL + HIGH + MEDIUM 보안 하드닝 기준)
- **테스트 & 빌드**: Temurin JDK `25.0.5.1` + 격리 PostgreSQL 16 (`SUIT_TEST_DB_*`)에서 `./gradlew test build --offline --no-daemon --rerun-tasks` 통과 — **24개 스위트 총 116/116 통과, skipped 0건, Kotlin 경고 0건, `git diff --check` 통과** (신규 `MediumSecurityHardeningTest` 9/9, `MediumSecurityPostgresIntegrationTest` 7/7 포함)
- **불변조건**: [invariants.md](../invariants.md) 기준 **28/28 `VERIFIED`** (`A-01 ~ A-05` + `REQ-HARD-01 ~ 08` + `REQ-ALIGN-01 ~ 02` + CRITICAL `C-1`, `C-3 ~ C-9` + HIGH `H-1 ~ H-10` + MEDIUM `M-1 ~ M-9` + `L-3`/`L-4` 검증 완료; 모선 안전구역 `C-2`/`H-10 일부`는 `Phase 3P Stage 2` 이관)

## 활성 계획·스펙 인덱스
- **활성 계획서**: [platform_foundation_plan.md](../plans/platform_foundation_plan.md) · [roadmap.md](../plans/roadmap.md) · [phase3a_redesign_plan.md](../plans/phase3a_redesign_plan.md)
- **핵심 스펙**: [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) · [phase2_5_data_driven_and_cipher_spec.md](../specs/phase2_5_data_driven_and_cipher_spec.md) · [feature_space_and_suit.md](../specs/feature_space_and_suit.md) · [system_design_v2.md](../specs/system_design_v2.md) · [masterplan_v3.md](../specs/masterplan_v3.md) · [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md)
- **완료 히스토리·아카이브**: [phases.md](../history/phases.md) · [decisions_archive.md](../history/decisions_archive.md) · `.agent/history/plans/`
