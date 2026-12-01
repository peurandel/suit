# Project Context

> 완료된 Phase별 구현 상세와 과거 테스트 스위트 내역은 [phases.md](../history/phases.md)에 보관합니다. 이 문서는 **현재 활성 상태**만 간결하게 유지합니다.

## 현재 단계 (Phase)
- **현재 위치**: `Phase 3A-1.5` 무기고 원자성 하드닝 · 책임 분리 · `V6` DB 무결성 & `ADR-011/012` 기존 코드 정합화 구현·검증 완료 (`ADR-013`) — **`Phase 3A-2` 착수 준비 완료**
- **작업 브랜치**: `fix/phase3a-armory-hardening` (`feature/docs-master-vision-v3` `db06aab`에서 분기)
- **다음 구현 대상**:
  - **`Phase 3A-2` (슈트 축 완결)**: 나노입자 제3 자원(부위별 내구도↔나노 다이얼·환수·바자 카트리지), 4대 전개 모드(`NANO_DEPLOY`, `ARMOR_STAND_DOCK`, `ARMORY_GANTRY`, `REMOTE_PARTS_SUMMON`), 다목적 비전투 유틸 모듈 기초(채굴·건축·공병 `behavior_key`) ([phase3a_redesign_plan.md](../plans/phase3a_redesign_plan.md))

## 런타임 스택 & 현재 코드베이스 요약
- **플랫폼**: Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar()`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Loom `1.19.4`, Gradle `9.8.2`, Java `25`, Kotlin `2.4.21`
- **데이터·UI**: PostgreSQL 16 + Exposed `1.6.1` + Flyway `11.20.3` (`V1 ~ V6` + `rollback/V4 ~ V6`) + HikariCP `6.2.1` / Polymer `0.18.7+26.3` + sgui `2.2.1+26.3`
- **로컬 테스트 환경**: Cloud Shell 영속 PostgreSQL 16 (`~/.local/share/suit/bin/suit-pg`, `SUIT_TEST_DB_*` 격리)
- **활성 패키지 구성 (`prd.minecraft.suit`)**:
  - `Suit`, `thread`(`ServerSessionGuard`), `event`(`PlayerJoinListener`), `world`(`MothershipSafezone`), `mixin`(`ServerPlayerDeathMixin`, `ServerGamePacketListenerCombatMixin`)
  - `database`(`DatabaseConfig`/`DatabaseManager`/`UserRepository`) · `config`(`DynamicParameterRegistry`)
  - `bazaar`(`BazaarService`, `BazaarCoordinator`, `InventoryDelivery`, `LazyStorageFeeCalculator`, `StaleDeliveryMonitor`)
  - `exosuit`(캐리어 `ExosuitCarrierItem`/`SuitCarrierCodec`, 설계도 `SuitBlueprintRegistry`, 암호화 `CipherKeyItem`/`SuitCipherOperations`, 데이터 계약·모델 `SuitAssemblyContract`/`SuitPartDefinition`/`SuitPartLoadout`/`SuitPartCatalog`/`SuitPartRegistry`, 무기고 워크벤치 `ArmoryStationBlock`/`ArmoryWorkbenchSession`/`WorkbenchEscrow`/`WorkbenchInventory`/`WorkbenchAssembler`/`WorkbenchDetachAccounting`/`ArmoryCommitCoordinator`/`ArmoryDeliveryModels`/`SuitArmoryService`, 전투·방호·비행·사망 `SuitDefenseMitigation`/`SuitCombatModeController`/`SuitWeaponController`/`SuitFlightController`/`SuitDeathListener`, `SuitService`)
  - `gui`(`BazaarMarketGui`, `BazaarSettlementGui`, `SuitArmoryGui`) · `command`(`BalanceCommand`, `BazaarCommand`, `SuitCommand` 및 서브커맨드 4종)

## 최근 검증 상태 (`2026-12-01`, Phase 3A-1.5 기준)
- **테스트 & 빌드**: 격리 PostgreSQL 16 (`SUIT_TEST_DB_*`)에서 `suit-pg gradle test build --offline --no-daemon --rerun-tasks` 통과 — **18개 스위트 총 81/81 통과, skipped 0건, `git diff --check` 통과** (스위트별 상세: [phases.md](../history/phases.md))
- **불변조건**: [invariants.md](../invariants.md) 기준 **28/28 `VERIFIED`** (`A-01 ~ A-05` + `REQ-HARD-01 ~ 08` + `REQ-ALIGN-01 ~ 02` + 코드 리뷰 P0~P3 수정 검증 완료)

## 활성 계획·스펙 인덱스
- **활성 계획서**: [roadmap.md](../plans/roadmap.md) · [phase3a_redesign_plan.md](../plans/phase3a_redesign_plan.md)
- **핵심 스펙**: [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) · [phase2_5_data_driven_and_cipher_spec.md](../specs/phase2_5_data_driven_and_cipher_spec.md) · [feature_space_and_suit.md](../specs/feature_space_and_suit.md) · [system_design_v2.md](../specs/system_design_v2.md) · [masterplan_v3.md](../specs/masterplan_v3.md) · [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md)
- **완료 히스토리·아카이브**: [phases.md](../history/phases.md) · [decisions_archive.md](../history/decisions_archive.md) · `.agent/history/plans/`
