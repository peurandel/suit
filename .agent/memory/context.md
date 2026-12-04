# Project Context

> 완료된 Phase별 구현 상세와 과거 테스트 스위트 내역은 [phases.md](../history/phases.md)에 보관합니다. 이 문서는 **현재 활성 상태**만 간결하게 유지합니다.

## 현재 단계 (Phase)
- **현재 위치**: `Phase 3P Stage 0~2` 완료 + **2026-12-03 5모듈 전수 감사 57/57 전 항목 하드닝·최적화 완료** (`C-01~11`, `H-01~18`, `M-01~17`, `L-01`, `O-01~10` — PR #10 `6ac7db7`로 `develop` 병합 완료)
- **기준 브랜치**: `develop` (`6ac7db7`, PR #10 병합 완료 — Batch 1 `f4f05b6` → Batch 2 `aeb1211` → Batch 3 `b08dcac` → Batch 4 `4302597` → Batch 5 `99d7bf3`)
- **다음 구현 대상**:
  - **기능 최우선 — `Phase 3P Stage 3` (`:combat-ballistics`)** ([platform_foundation_plan.md](../plans/platform_foundation_plan.md) §5, `ADR-014`/`ADR-016`): `V9` TaCZ 기반 통합 서버사이드 탄도 물리(가상 탄도체·거리 감쇠·부위별 히트박스·`armor_ignore`·엄폐물 관통·히트스캔)·실물 탄약/약실(+1)/재장전(`F`)/ADS/반동/5부착물·탄환 전용 i-frame 우회·150ms 핑 보정으로 슈트 포구·보병 총기·포탑·함선 무장 통합. §5.0 연동 계약(탄종→`ZoneShieldDamageKind` 실드 흡수, `SuitWeaponController`/`SuitDefenseMitigation`/`LivingEntityHurtMixin` 이관) 및 예정 `INV-CMB-001 ~ 005` 기준
  - **후속 아키텍처 전환 — `Phase 3M` (3계층 독립 JAR 16모듈 재편, `ADR-017 ~ ADR-019`)**: `Stage 3` 완료 직후 `suit-core`(7대 API·모듈별 독립 Flyway `flyway_history_<module>`) + Service 10 + Feature 5 독립 Fabric JAR로 전환하고, 그 위에 `suit-storage` · `suit-vessel-core`/`suit-mothership`/`suit-research` · `suit-news-quest` · `suit-construction` · `suit-robotics`(Cymaera 스파이더 로봇·하우스 파티 프로토콜)를 순차 구축 ([modular_jar_architecture_spec.md](../specs/modular_jar_architecture_spec.md), [expansion_systems_spec.md](../specs/expansion_systems_spec.md))

## 런타임 스택 & 현재 코드베이스 요약
- **플랫폼**: Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar()`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Loom `1.19.4`, Gradle `9.8.2`, Java `25`, Kotlin `2.4.21`
- **데이터·UI**: PostgreSQL 16 + Exposed `1.6.1` + Flyway `11.20.3` (`V1 ~ V8`, `V7_1`, `V8_1 ~ V8_4` + `rollback/V4 ~ V8_4`) + HikariCP `6.2.1` (Fabric JiJ 16개 중첩 JAR 번들 및 `verifyJarInJar` 자동 검증) / Polymer `0.18.7+26.3` + sgui `2.2.1+26.3`
- **로컬 테스트 환경**: 격리 PostgreSQL 16 (`SUIT_TEST_DB_*` 전용, 클라우드 자동 구성 `scripts/setup-cloud-env.sh`)
- **멀티모듈 구성 (현재 구현 5모듈 DAG `ADR-014`/`ADR-016` — `Phase 3M`에서 16모듈 독립 JAR 전환 예정 `ADR-017`)**:
  - `:core-design`: `database`(`DatabaseConfig`/`DatabaseManager`/`UsersTable`/`UserRepository`, `V1`), `thread`(`ServerSessionGuard`), `CoreDesignModule`
  - `:social`: `V7`/`V7_1`/`V8_2`(+롤백), `SocialModels`(unsigned `CanonicalUuidPair`, `GuildPermission` 8종, `guild_invitations` 2단계 초대), `PartyManager`, `SocialSnapshotCache`(단일비행 코얼레싱·`diplomacyByGuild` 인접 맵·dirty 재동기화), `SocialIffResolver`(무할당 패스트패스·`WAR` 우선), `SocialService`(전역 락 DAG·이중 용병 적대 차단·`GuildDisbandGuard` SPI), `SocialRuntime`
  - `:zone-protection`: `V8`/`V8_3`(+롤백), `ZoneModels`(5상태 머신·`ZoneShieldDamageKind`·`shield_epoch`·`ShieldBatteryCostProvider`·`ZoneDuelVerifier`), `ZoneGeometry`(4종 형상·`±30M` 좌표/반경 경계·반개구간·오목 다각형 변 거리), `ZoneShieldEvaluator`(UTC 자정 래핑·48h 지연·무기군 배율·25% 재가동), `ZoneShieldCombatEngine`(무잠금 20 TPS 실드 HP 엔진·실패 복구·단일 TX 배치 체크포인트), `ZoneSnapshotCache`(O(1) 청크 인덱스·단일비행 코얼레싱·`shieldRootZones`·가상 모선 캐시), `ZonePolicyEvaluator`(`ACTIVE`/`EVICTION_GRACE` 배타 임대 최우선·IFF 집행·`ITEM_PICKUP_DROP`/`ENVIRONMENT_BLOCK`/`HOPPER_MINECART`), `ZoneService`(전역 락 DAG·`shield_epoch` CAS 충전·공성 중 `deleteZone` 차단·`FOR UPDATE SKIP LOCKED` 퇴거 SPI·`DUEL`/`DUEL_COMBAT` 검증 및 `WAR` 선점), `ZoneRuntime`
  - `:combat-ballistics` (Stage 3 대기)
  - `:suit-game` (`prd.minecraft.suit`): `Suit`(`SERVER_STARTING` fail-closed 부트스트랩·`SERVER_STOPPING` `managedBlock` 드레인), `event`(`PlayerJoinListener` PROD fail-closed 접속 차단), `world`(`ZoneEnforcementController`·`BYPASSES_INVULNERABILITY`·실시간 실드 `ServerBossEvent`·패킷 상한 시각화·`MothershipSafezone` 브릿지), `mixin`(기존 5종 + 구역 방어 19종 = **24종**), `config`(`V8_4` `zone.shield.coin_per_hp` 시드·`DEV_DEBUG` 감사 필터), `bazaar`(`V8_1` 멱등키·`V8_4` 부분 인덱스·`BazaarReadGuard`·`UNNEST`/JDBC batch 체결·`BigDecimal`/`CEILING` 보관료), `exosuit`(캐리어 `authorized_wearer_uuid` 영속화·경량 NBT 리더·`timesChanged` 암호키 캐시·`WorkbenchEscrow` 동기화·`SuitPartRegistry` 직렬화), `gui`(`BazaarMarketGui`/`BazaarSettlementGui` 오픈 전 검증·`SuitArmoryGui` `committingSessions` 분리), `command`(`ZoneCommand` `effectiveWindowAt` 포함)

## 최근 검증 상태 (`2026-12-03` 전수 감사 57/57 전 항목 완료 기준)
- **테스트 & 빌드**: OpenJDK `25.0.5.1` + 격리 PostgreSQL 16 (`SUIT_TEST_DB_*`)에서 `./gradlew test build --no-daemon --rerun-tasks --warning-mode=summary` 통과 — **45개 스위트 총 185/185 통과, skipped 0건, Kotlin 경고 0건, `verifyJarInJar` 16개 중첩 JAR 통과, `git diff --check` 통과** (Batch 1~5 신규 단위·동시성·롤백 테스트 9개 스위트 추가)
- **불변조건**: [invariants.md](../invariants.md) 기준 **36/36 `VERIFIED`** (`C-01~11`, `H-01~18`, `M-01~17`, `L-01`, `O-01~10` 회귀·동시성·롤백·최적화 검증 반영 완료)
- **최근 기획 정렬 (`2026-12-03`, 문서 전용)**: `/grill-me` 3라운드 합의로 `ADR-017 ~ ADR-019` 및 신규 스펙 2종(3계층 독립 JAR 16모듈 · Storage · Mothership/Research · News/Quest · Construction · Robotics) 수립 완료

## 활성 계획·스펙 인덱스
- **활성 계획서**: [platform_foundation_plan.md](../plans/platform_foundation_plan.md) · [roadmap.md](../plans/roadmap.md) · [phase3a_redesign_plan.md](../plans/phase3a_redesign_plan.md)
- **핵심 스펙**: [modular_jar_architecture_spec.md](../specs/modular_jar_architecture_spec.md) · [expansion_systems_spec.md](../specs/expansion_systems_spec.md) · [phase3_core_armory_and_parts_spec.md](../specs/phase3_core_armory_and_parts_spec.md) · [phase2_5_data_driven_and_cipher_spec.md](../specs/phase2_5_data_driven_and_cipher_spec.md) · [feature_space_and_suit.md](../specs/feature_space_and_suit.md) · [system_design_v2.md](../specs/system_design_v2.md) · [masterplan_v3.md](../specs/masterplan_v3.md) · [suit_and_weapon_design_v1.1.md](../specs/suit_and_weapon_design_v1.1.md)
- **완료 히스토리·아카이브**: [phases.md](../history/phases.md) · [decisions_archive.md](../history/decisions_archive.md) · `.agent/history/plans/` ([audit_hardening_52_plan.md](../history/plans/audit_hardening_52_plan.md) 포함)
