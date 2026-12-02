# Project Context

> 완료된 Phase별 구현 상세와 과거 테스트 스위트 내역은 [phases.md](../history/phases.md)에 보관합니다. 이 문서는 **현재 활성 상태**만 간결하게 유지합니다.

## 현재 단계 (Phase)
- **현재 위치**: `Phase 3P Stage 0` (Gradle 5모듈 DAG + JiJ) · **`Stage 1` (`:social` — `V7`/`V7_1` 친구·차단·파티·길드 RBAC·상호 외교/용병 동의·O(1) IFF + 코드 리뷰 하드닝) 구현 및 전체 검증 완료** → **`Stage 2` (`:zone-protection`) 착수 대기**
- **작업 브랜치**: `fix/social-review-hardening` (`develop` `80e33c8` 기반)
- **다음 구현 대상**:
  - **최우선 — `Phase 3P Stage 2` (`:zone-protection`)** ([platform_foundation_plan.md](../plans/platform_foundation_plan.md), `ADR-014`/`ADR-015`): `V8` 계층형 3D 보호구역·청크 O(1) 공간 인덱스·함선/행성 길드 거점(`GUILD_OUTPOST`) 상태 머신·만료형 임대/승선권(`zone_leases`)·경계 교차 방어 Mixin으로 `C-2`/`H-10` 안전구역 완전 종결 → ③ `combat-ballistics` (`V9`) → 이후 `Phase 3A-2` 및 `core-design`

## 런타임 스택 & 현재 코드베이스 요약
- **플랫폼**: Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar()`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Loom `1.19.4`, Gradle `9.8.2`, Java `25`, Kotlin `2.4.21`
- **데이터·UI**: PostgreSQL 16 + Exposed `1.6.1` + Flyway `11.20.3` (`V1 ~ V7_1` + `rollback/V4 ~ V7_1`) + HikariCP `6.2.1` / Polymer `0.18.7+26.3` + sgui `2.2.1+26.3`
- **로컬 테스트 환경**: 격리 PostgreSQL 16 (`SUIT_TEST_DB_*` 전용)
- **멀티모듈 구성 (`ADR-014`)**:
  - `:core-design`: `database`(`DatabaseConfig`/`DatabaseManager`/`UsersTable`/`UserRepository`, `V1`), `thread`(`ServerSessionGuard`), `CoreDesignModule`
  - `:social`: `V7`/`V7_1`(+롤백), `SocialModels`(unsigned `CanonicalUuidPair`, `GuildPermission` 8종 비트마스크), `PartyManager`(차단 연동·초대 만료 정리), `SocialSnapshotCache`(`REPEATABLE READ READ ONLY`), `SocialIffResolver`, `SocialService`(전역 락 DAG·상호 외교/용병 동의·RBAC 하드닝), `SocialRuntime`
  - `:zone-protection` (Stage 2 대기) · `:combat-ballistics` (Stage 3 대기)
  - `:suit-game` (`prd.minecraft.suit`): `Suit`(파티 주기 정리·PROD fail-closed 프리로드), `event`(`PlayerJoinListener` 접속/종료 파티 연동), `world`, `mixin`, `config`, `bazaar`, `exosuit`, `gui`, `command`

## 최근 검증 상태 (`2026-12-02`, Phase 3P Stage 1 + 리뷰 하드닝 기준)
- **테스트 & 빌드**: OpenJDK `25.0.5.1` + 격리 PostgreSQL 16.15 (`SUIT_TEST_DB_*`)에서 `./gradlew test build --no-daemon --rerun-tasks` 통과 — **31개 스위트 총 132/132 통과, skipped 0건, Kotlin 경고 0건, `git diff --check` 통과** (`:social` `SocialIffAndPartyTest` 4/4, `SocialPostgresConcurrencyIntegrationTest` 7/7 포함)
- **불변조건**: [invariants.md](../invariants.md) 기준 **30/30 `VERIFIED`** (기존 28/28 + `INV-SOC-001`, `INV-SOC-002`; 모선 안전구역 `C-2`/`H-10 일부`는 `Phase 3P Stage 2` 이관)

## 활성 계획·스펙 인덱스
- **활성 계획서**: [platform_foundation_plan.md](../plans/platform_foundation_plan.md) · [roadmap.md](../plans/roadmap.md) · [phase3a_redesign_plan.md](../plans/phase3a_redesign_plan.md)
- **핵심 스펙**: [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) · [phase2_5_data_driven_and_cipher_spec.md](../specs/phase2_5_data_driven_and_cipher_spec.md) · [feature_space_and_suit.md](../specs/feature_space_and_suit.md) · [system_design_v2.md](../specs/system_design_v2.md) · [masterplan_v3.md](../specs/masterplan_v3.md) · [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md)
- **완료 히스토리·아카이브**: [phases.md](../history/phases.md) · [decisions_archive.md](../history/decisions_archive.md) · `.agent/history/plans/`
