# Project Context

> 완료된 Phase별 구현 상세와 과거 테스트 스위트 내역은 [phases.md](../history/phases.md)에 보관합니다. 이 문서는 **현재 활성 상태**만 간결하게 유지합니다.

## 현재 단계 (Phase)
- **현재 위치**: `Phase 3P Stage 0` (5모듈 DAG) · `Stage 1` (`:social`, `V7`/`V7_1`) · **`Stage 2` (`:zone-protection`, `V8` — 계층형 3D 구역·프로토스 플라즈마 방어막 `SHIELD_ENGAGED`·자원 소모형 실드 배터리·비대칭 벙커 방어/Lock-in CQB·선체 보존형 약탈·검문소·정밀 `WITHDRAW_ONLY` 임대·11종 경계 방어 Mixin·`/zone` 풀 UX + 1/2차 리뷰 하드닝) 구현 및 전체 검증 완료 (`C-2`/`H-10` 완전 종결)** + `STRUCTURE.md`/`code_map.py`(PR #7) 및 클라우드 환경 셋업(PR #8 `80fae16`) 병합 완료 → **2026-12-03 전수 감사 하드닝 / `Stage 3` (`:combat-ballistics`) 착수 대기**
- **작업 브랜치**: `feature/docs-sync-readme-and-specs` (`develop` `80fae16` 기반 — `README.md`, 핵심 기획서, `36/36 INV-*` 정합화)
- **다음 구현 대상**:
  - **보안·안정성 하드닝(선택 선행)**: [2026-12-03 전수 감사 보고서](../audit/2026-12-03-full-codebase-audit.md) (5인 독립 검증 게이트 + Victory Audit 확정 **57건**: `11 CRITICAL / 18 HIGH / 17 MEDIUM / 1 LOW / 10 OPTIMIZATION`) 중 핵심 P0/데드락 클러스터 우선 수정
  - **기능 최우선 — `Phase 3P Stage 3` (`:combat-ballistics`)** ([platform_foundation_plan.md](../plans/platform_foundation_plan.md) §5, `ADR-014`/`ADR-016`): `V9` TaCZ 기반 통합 서버사이드 탄도 물리(가상 탄도체·거리 감쇠·부위별 히트박스·`armor_ignore`·엄폐물 관통·히트스캔)·실물 탄약/약실(+1)/재장전(`F`)/ADS/반동/5부착물·탄환 전용 i-frame 우회·150ms 핑 보정으로 슈트 포구·보병 총기·포탑·함선 무장 통합. §5.0 연동 계약(탄종→`ZoneShieldDamageKind` 실드 흡수, `SuitWeaponController`/`SuitDefenseMitigation`/`LivingEntityHurtMixin` 이관) 및 예정 `INV-CMB-001 ~ 005` 기준 → 이후 `Phase 3A-2` 및 `core-design`

## 런타임 스택 & 현재 코드베이스 요약
- **플랫폼**: Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar()`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Loom `1.19.4`, Gradle `9.8.2`, Java `25`, Kotlin `2.4.21`
- **데이터·UI**: PostgreSQL 16 + Exposed `1.6.1` + Flyway `11.20.3` (`V1 ~ V8` + `rollback/V4 ~ V8`) + HikariCP `6.2.1` / Polymer `0.18.7+26.3` + sgui `2.2.1+26.3`
- **로컬 테스트 환경**: 격리 PostgreSQL 16 (`SUIT_TEST_DB_*` 전용, 클라우드 자동 구성 `scripts/setup-cloud-env.sh`)
- **멀티모듈 구성 (`ADR-014`/`ADR-016`)**:
  - `:core-design`: `database`(`DatabaseConfig`/`DatabaseManager`/`UsersTable`/`UserRepository`, `V1`), `thread`(`ServerSessionGuard`), `CoreDesignModule`
  - `:social`: `V7`/`V7_1`(+롤백), `SocialModels`(unsigned `CanonicalUuidPair`, `GuildPermission` 8종), `PartyManager`, `SocialSnapshotCache`, `SocialIffResolver`, `SocialService`, `SocialRuntime`
  - `:zone-protection`: `V8`(+롤백), `ZoneModels`(5상태 머신·`ZoneShieldDamageKind`·`ShieldBatteryCostProvider`), `ZoneGeometry`(4종 형상·포함/비겹침·와이어프레임), `ZoneShieldEvaluator`(UTC 자정 래핑·48h 지연·무기군 배율·25% 재가동), `ZoneShieldCombatEngine`(무잠금 20 TPS 실드 HP 엔진), `ZoneSnapshotCache`(O(1) 청크 인덱스·가상 모선 브릿지), `ZonePolicyEvaluator`, `ZoneService`(원자적 실드 배터리 충전·Anti-Rugpull·`FOR UPDATE SKIP LOCKED` 퇴거 SPI), `ZoneRuntime`
  - `:combat-ballistics` (Stage 3 대기)
  - `:suit-game` (`prd.minecraft.suit`): `Suit`, `event`, `world`(`ZoneEnforcementController`·실시간 실드 `ServerBossEvent`·`MothershipSafezone` 브릿지), `mixin`(기존 5종 + 구역 방어 11종), `config`(`zone.shield.coin_per_hp` 포함), `bazaar`, `exosuit`, `gui`, `command`(`ZoneCommand` `/zone shield status|recharge|config`, `/zone acl ... REMOVE` 포함)

## 최근 검증 상태 (`2026-12-02` 테스트 기준선 / `2026-12-03` 전수 감사 기준)
- **테스트 & 빌드**: OpenJDK `25.0.5.1` + 격리 PostgreSQL 16.15 (`SUIT_TEST_DB_*`)에서 `./gradlew test build --no-daemon --rerun-tasks` 통과 — **34개 스위트 총 152/152 통과, skipped 0건, Kotlin 경고 0건, `git diff --check` 통과** (신규 `ZoneProtectionEngineTest` 8/8, `ZonePostgresConcurrencyIntegrationTest` 6/6, `ZoneMixinAndWithdrawGuardTest` 5/5 포함)
- **불변조건**: [invariants.md](../invariants.md) 기준 **36/36 `VERIFIED`** (기존 29/29 + `INV-SOC-001 ~ 002` + `INV-ZONE-001 ~ 005`; 글리치 감사 `C-2`/`H-10` 안전구역 항목 완전 종결)

## 활성 계획·스펙 인덱스
- **활성 계획서**: [platform_foundation_plan.md](../plans/platform_foundation_plan.md) · [roadmap.md](../plans/roadmap.md) · [phase3a_redesign_plan.md](../plans/phase3a_redesign_plan.md) (완료된 Stage 2 계획은 [history/plans](../history/plans/phase3p_stage2_zone_protection_plan.md)로 이관)
- **핵심 스펙**: [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) · [phase2_5_data_driven_and_cipher_spec.md](../specs/phase2_5_data_driven_and_cipher_spec.md) · [feature_space_and_suit.md](../specs/feature_space_and_suit.md) · [system_design_v2.md](../specs/system_design_v2.md) · [masterplan_v3.md](../specs/masterplan_v3.md) · [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md)
- **완료 히스토리·아카이브**: [phases.md](../history/phases.md) · [decisions_archive.md](../history/decisions_archive.md) · `.agent/history/plans/`
