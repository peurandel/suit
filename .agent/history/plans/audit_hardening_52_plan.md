# [ARCHIVED] 2026-12-03 전수 감사 잔여 52건 하드닝·최적화 마스터 플랜

> **[완료·보관 — COMPLETED (`2026-12-03`, PR #10 `6ac7db7`)]** 57/57 전 항목 완료 및 격리 PostgreSQL 16 검증 완료(`45개 스위트 185/185 통과, skipped 0건`, `36/36 INV VERIFIED`, `verifyJarInJar` 16 JAR 통과). 상세 요약은 [phases.md](../phases.md)를 참조하세요.
> 기준 감사 보고서: [2026-12-03-full-codebase-audit.md](../../audit/2026-12-03-full-codebase-audit.md) (57건 중 `C-01 ~ C-05` 5건은 Batch 1 커밋 `f4f05b6`에서 선행 완료) | 정렬 기준: `/grill-me` 설계 인터뷰 합의 (`2026-12-03`)

---

## 1. `/grill-me` 확정 설계 원칙

1. **4개 응집 배치 순차 실행** *(초기 배치안 기준; 실제 실행에서는 스키마 마이그레이션 `V8_2`/`V8_4` 일괄 검증을 위해 `O-03`/`O-04` 2건을 Batch 3에 선반영하여 Batch 3 = 17건, Batch 5 = 8건으로 완결)*:
   - **Batch 2 (CRITICAL 잔여 6건 + 직결 HIGH 2건 = 8건)**: `C-06`, `C-07`, `C-08`, `C-09`, `C-10`, `C-11`, `H-07`, `H-18`
   - **Batch 3 (DB 데드락·동시성·사회/바자 코어 = 초기 15건 + `O-03`/`O-04` 스키마 인덱스 2건 = 실이행 17건)**: `H-01`, `H-02`, `H-03`, `H-04`, `H-05`, `H-14`, `H-17`, `M-01`, `M-02`, `M-04`, `M-05`, `M-12`, `M-13`, `M-16`, `M-17`, `O-03`, `O-04`
   - **Batch 4 (Mixin 경계·슈트·GUI·도형 버그 = 19건)**: `H-06`, `H-08`, `H-09`, `H-10`, `H-11`, `H-12`, `H-13`, `H-15`, `H-16`, `M-03`, `M-06`, `M-07`, `M-08`, `M-09`, `M-10`, `M-11`, `M-14`, `M-15`, `L-01`
   - **Batch 5 (전수 성능 최적화 = 초기 10건 중 `O-03`/`O-04` Batch 3 선반영 → 실이행 8건)**: `O-01`, `O-02`, `O-05` ~ `O-10`
2. **IFF & 용병 정책 (`C-10`, `H-04`)**:
   - `SocialIffResolver`의 `friendlyFireBlocked` (`SAME_PARTY`[FF off], `SAME_GUILD_OR_MERC`, `ALLY`)를 야생·구역·슈트 무장 전 경로에서 일관되게 집행 (`ADR-015`).
   - 용병은 중립/동맹 길드 다중 고용은 허용하되 `WAR`/`HOSTILE` 관계인 두 길드 동시 고용은 금지하며, 외교가 `WAR`/`HOSTILE`로 악화될 때 충돌하는 이중 용병 계약을 자동 해지.
3. **배타적 임대(Lease) & 길드 해산 정책 (`C-06`, `C-11`, `H-05`)**:
   - `ACTIVE` 및 `EVICTION_GRACE` 배타적 임대(`CABIN_LEASE`/`DOCK_LEASE`) 기간 중 비-`BREACHED` 상태에서는 임대인·길드원도 `CONTAINER`/`BUILD`/`HOPPER`/폭발/피스톤/파괴 플래그 변경(`setFlag`)/`ACL DENY`를 전면 차단하고 `graceDuration >= 24h`를 강제.
   - `SocialService.disbandGuild`는 `GuildDisbandGuard` SPI를 통해 **활성/유예 임대 또는 진행 중인 공성(`SHIELD_ENGAGED`/`BREACHED`/`DUEL_COMBAT`)·활성 `WAR` 루트 구역이 남아 있으면 해산 거부**하고, 임대가 없는 평시 빈 구역만 남아 있을 때는 해산 시 자동 정리 + `ZoneSnapshotCache`/`ZoneShieldCombatEngine`을 즉시 동기화.
4. **모듈별 마이너 Flyway 마이그레이션 (`V8_2` ~ `V8_4`, `:combat-ballistics` `V9` 보존)**:
   - `:social` `V8_2__social_guild_invitations_and_index_cleanup.sql` (+ 롤백): `guild_invitations` 테이블 (`M-05`) + `idx_guild_roles_guild`/`idx_social_friends_status` 중복 인덱스 제거 (`O-03`)
   - `:zone-protection` `V8_3__zone_shield_epoch.sql` (+ 롤백): `zone_shield_schedules.shield_epoch BIGINT NOT NULL DEFAULT 0` (`C-08`)
   - `:suit-game` `V8_4__bazaar_indexes_and_shield_param_seed.sql` (+ `parameter_audit_log`-safe 롤백): `zone.shield.coin_per_hp` 시드 (`M-16`) + 바자 부분 활성 주문/정산함 인덱스 (`O-04`)
5. **전수 완결 (`M-15`, `M-08`)**:
   - `ZoneFlag.ITEM_PICKUP_DROP` 실제 집행 + `WitherBoss`/`FallingBlockEntity`/`SpongeBlock` 보호 + `isWorldModifyingItem` 확장 + `DenyBanned` 강제 퇴거 + `/zone` `effectiveWindowAt` 표시 + `LazyStorageFeeCalculator` `BigDecimal`/`CEILING` 올림 모두 포함.

---

## 2. 배치별 요구사항–구현–테스트 추적표

### Batch 2 — CRITICAL 잔여 6건 + 직결 HIGH 2건 (구역 보호·실드·IFF 클러스터)

| Finding | 영향 `INV-*` | 구현 함수 / SQL 경계 | 필수 검증 테스트 |
|---|---|---|---|
| **C-06** | `INV-ZONE-005`, `INV-ZONE-002` | `ZonePolicyEvaluator` (`findAnyExclusiveActiveLease` 추가, `ACL DENY`보다 활성/유예 배타 임대 우선), `ZoneService.setAcl` (활성/유예 배타 세입자 대상 `DENY` 거부) | `ZoneProtectionEngineTest`, `ZonePostgresConcurrencyIntegrationTest` |
| **C-07** | `INV-ZONE-004`, `INV-ZONE-001` | `ZoneEnforcementController` (`ALLOW_DAMAGE` 최상단 `DamageTypeTags.BYPASSES_INVULNERABILITY` 즉시 허용), `ZonePolicyEvaluator.evaluateEntityDamage` (내부 환경/PvE에 `"shield_absorbed"` 반환 금지) | `ZoneProtectionEngineTest`, `ZoneMixinAndWithdrawGuardTest` |
| **C-08** | `INV-ZONE-004`, `INV-CNC-002`, `INV-CONS-001` | `V8_3` `zone_shield_schedules.shield_epoch`, `ZoneService.rechargeShieldBattery` (`shield_epoch = shield_epoch + 1`, additive delta), `persistShieldHpCheckpoint` (`WHERE shield_epoch = ? AND shield_hp > ?`), `ZoneShieldCombatEngine` (`collapsePending` 실패 복구·0 HP 재시도) | `ZonePostgresConcurrencyIntegrationTest` (충전 vs 오래된 체크포인트 동시성 + 붕괴 실패 재시도) |
| **C-09** | `INV-ZONE-004`, `INV-ZONE-005` | `ZoneService.deleteZone` (비관리자: 자신/부모 `SHIELD_ENGAGED`/`BREACHED`/`DUEL_COMBAT`, 활성 `WAR`, 대기 중인 48h 실드 변경 존재 시 삭제 거부) | `ZonePostgresConcurrencyIntegrationTest` |
| **C-10** | `INV-SOC-002`, `INV-ZONE-001`, `INV-ZONE-004` | `ZonePolicyEvaluator.evaluateEntityDamage` + `SuitWeaponController.canShooterHarm` (`iffResolver.resolve(..., COMBAT_DAMAGE).friendlyFireBlocked` 집행), `SuitWeaponController.tryAbsorbShieldBlockHit` (`isInGuildOrActiveMercenary` + `ALLY` 제외) | `ZoneProtectionEngineTest`, `SocialIffAndPartyTest` |
| **C-11** | `INV-ZONE-005`, `INV-ZONE-002`, `INV-ZONE-001` | `ZonePolicyEvaluator.evaluateBoundaryCross` (전 경계 액션 + 동일구역 피스톤에 활성/유예 배타 임대 차단), `ZoneService.setFlag` (배타 임대 구역에 파괴/PvP 플래그 `ALLOW` 거부), `ZoneService.grantLease`/`ZoneCommand` (`CABIN`/`DOCK` `graceDuration >= 24h` 강제) | `ZoneProtectionEngineTest`, `ZonePostgresConcurrencyIntegrationTest` |
| **H-07** | `INV-ZONE-004`, `INV-ZONE-001`, `INV-COMBAT-HUD-SAFE` | `SuitWeaponController` (`CORROSIVE_AOE`: `isWithinUnobstructedAoe` 선실행 + 샷당 루트 구역별 `handleShieldImpact` 1회 중복 제거) | `SuitArmoryAndWeaponTest` / `ZoneMixinAndWithdrawGuardTest` |
| **H-18** | `INV-ZONE-004`, `INV-ZONE-001` | `ZonePolicyEvaluator` (`EXPLOSION_BLOCK`/`EXPLOSION_ENTITY` `!sameDome` 강제), `ZoneEnforcementController` (`damageSource.sourcePosition` 전달), `LivingEntityHurtMixin` (`ALLOW_DAMAGE` 이후 주입 이동) | `ZoneProtectionEngineTest`, `ZoneMixinAndWithdrawGuardTest` |

### Batch 3 — DB 데드락·동시성·사회/바자 코어 (15건 + 스키마 인덱스 `O-03`/`O-04` 2건 = 17건)

| Finding | 영향 `INV-*` | 구현 함수 / SQL 경계 | 필수 검증 테스트 |
|---|---|---|---|
| **H-01, H-02, H-17, M-12** | `INV-SOC-001`, `INV-CNC-001`, `INV-CNC-002`, `INV-CORE-ONCE` | 전 서비스 `users` 잠금 `FOR NO KEY UPDATE` 통일 (`BazaarService`, `ZoneService`, `SuitService`, `SuitArmoryService`), `SocialService` 5개 + `ZoneService` 7개 + `SuitArmoryService.tuneExistingSuitInternal` 전역 락 DAG (`users -> guilds -> zones -> child`) 및 `ensureUserRow` + `delivery_status='DELIVERED'` 강제 | `SocialPostgresConcurrencyIntegrationTest`, `ZonePostgresConcurrencyIntegrationTest`, `BazaarPostgresConcurrencyIntegrationTest`, `SuitArmoryPostgresConcurrencyIntegrationTest` (실제 교차 AB-BA 경쟁 테스트) |
| **H-03** | `INV-CNC-001` | `BazaarService.lockActiveOrders` 단조 keyset 커서 `(lastUnitPrice, lastCreatedAt, lastId)` 2번째 배치부터 적용 | `BazaarPostgresConcurrencyIntegrationTest` (>64 주문 다중 배치 + 끼어들기 동시성) |
| **H-04, M-02, M-04, M-05** | `INV-SOC-001`, `INV-SOC-002` | `SocialService` 이중 용병 적대 검증 + 외교 악화 시 이중 고용 자동 해지 + `SocialIffResolver` `WAR` 우선 점검 + `acceptMercenaryContract` `isBlockedEitherWay` + `V8_2` `guild_invitations` 2단계 초대/수락 + `V7_1` 롤백 SQL `PENDING` 해지 보강 | `SocialIffAndPartyTest`, `SocialPostgresConcurrencyIntegrationTest` (`V8_2`·`V7_1` 롤백 포함) |
| **H-05** | `INV-SOC-001`, `INV-ZONE-002`, `INV-ZONE-003`, `INV-ZONE-005` | `:social` `GuildDisbandGuard` / `GuildDisbandListener` SPI + `:zone-protection` 구현 (활성/유예 임대 또는 공성/전쟁 루트 구역 잔존 시 거부, 평시 빈 구역 자동 정리 + 스냅샷/실드 엔진 동기화) | `ZonePostgresConcurrencyIntegrationTest` |
| **H-14** | `INV-ZONE-002`, `INV-ZONE-005` | `ZoneService.dispatchExpiredLeaseEvictions` `zones FOR KEY SHARE` 선잠금/전역 DAG 준수 + `refreshFromDatabase` 실패와 `evictionHandler` 발행 분리 | `ZonePostgresConcurrencyIntegrationTest` (동시 `deleteZone`/`revokeLease` vs `dispatchExpiredLeaseEvictions`) |
| **M-01, M-17** | `INV-SOC-002`, `INV-ZONE-003`, `INV-THR-001` | `SocialSnapshotCache` / `ZoneSnapshotCache` dirty 플래그 + 주기적 재동기화, `ZoneCommand`(13×)/`PlayerJoinListener`/`BalanceCommand`/`SuitArmoryGui` `Suit.isShuttingDown` 가드 및 `CancellationException` 재전파 | `SocialPostgresConcurrencyIntegrationTest`, `ZonePostgresConcurrencyIntegrationTest` |
| **M-13, M-16** | `INV-ZONE-004` | `V5`/`V6` 롤백 SQL `parameter_audit_log` 선삭제 보강 + `V8_4` `zone.shield.coin_per_hp` 시드 및 롤백 검증 | `Phase25PostgresIntegrationTest` / `AuditBatch3PostgresConcurrencyTest` |
| **O-03, O-04** | — | `V8_2` 중복 소셜 인덱스 제거 + `V8_4` 바자 부분 활성 주문/정산함 인덱스 추가 (Batch 3 스키마 배치에 포함) | Flyway 마이그레이션·롤백·쿼리 실행 검증 |

### Batch 4 — Mixin 경계·슈트·GUI·도형 버그 (19건)

| Finding | 영향 `INV-*` | 구현 함수 / Mixin 경계 | 필수 검증 테스트 |
|---|---|---|---|
| **H-06** | `INV-DEATH-LOOT-ONCE`, `INV-CIPHER-KEY` | `SuitCarrierCodec`/`SuitFlightController`/`SuitDeathListener`: `CUSTOM_DATA["suit"].authorized_wearer_uuid` 영속화(명시적 탈착 시에만 초기화) | `Phase25CarrierAndCipherTest`, `CriticalSecurityHardeningTest` |
| **H-08, H-09, M-10** | `INV-THR-002`, `INV-THR-003`, `INV-PART-CONSERVATION`, `INV-CNC-005` | `SuitCommand`/`ArmoryCommitCoordinator` 2차 홉 `runWithSessionCheck` + `activeSuitClaimPlayers` 해제·종료 정리, `WorkbenchEscrow` `@Synchronized`, `CancellationException` 재전파, `SuitArmoryGui` `committingSessions` 분리 추적 | `WorkbenchSessionAndDetachTest`, `ArmoryCommitAtomicityPostgresIntegrationTest` |
| **H-10, H-11, H-12, H-13, H-15, H-16** | `INV-ZONE-001`, `INV-ZONE-002`, `INV-ZONE-004`, `INV-ZONE-005` | `ZoneExplosionMixin` (`hurtEntities` 필터 + 폭발당 실드 1회), `ZoneBoundaryGuard.allowProjectileImpact` + `Projectile` 스폰 원점 Mixin, `ZoneChorusMixin`/`ZoneTeleportMixin` 3D 착지좌표 & pearl 차원, `DropperBlock`/`CrafterBlock` + 비-메뉴 컨테이너 + `openHorseInventory`, `MinecartHopper` 동일구역/수평 AABB 차단, `ZoneLavaMixin` `LavaFluid.randomTick` 교차 발화 차단 | `ZoneMixinAndWithdrawGuardTest` |
| **M-03, M-06, M-07, M-08, M-11, L-01** | `INV-IDN-001`, `INV-CONS-004..006`, `INV-THR-001..003`, `INV-SPEC-IMMUTABLE` | `/suit config audit` `DEV_DEBUG` 필터, `BazaarSettlementGui` `AVAILABLE`/`DELIVERING` 우선 정렬 + 실제 `COUNT(*)`, GUI/명령어 전역 플레이어 쿨다운/단일비행 + 요약 단기 캐시, `LazyStorageFeeCalculator` `BigDecimal`/`CEILING`, `SuitPartRegistry` `Mutex` + `CancellationException` + `lastErrorMessage` 초기화, `Bazaar*Gui` 오픈 전 검증 + `onOpen()` 로딩 | `MediumSecurityHardeningTest`, `MediumSecurityPostgresIntegrationTest`, `BazaarPostgresConcurrencyIntegrationTest` |
| **M-09, M-14, M-15** | `INV-ZONE-001`, `INV-ZONE-003`, `INV-ZONE-004`, `INV-ZONE-005` | `Polygon2DWithY.parseJson` 지수 표기 + `±30M` 경계, `ZoneGeometry` 오목 다각형 변 교차/중점/원 거리 검사 + 반개구간 `[min, max+1.0)`, `ITEM_PICKUP_DROP` 집행 + `WitherBoss`/`FallingBlockEntity`/`SpongeBlock` + `isWorldModifyingItem` 확장 + `DenyBanned` 퇴거 + `/zone` `effectiveWindowAt` | `ZoneProtectionEngineTest`, `ZoneMixinAndWithdrawGuardTest` |

### Batch 5 — 런타임 핫패스 성능 최적화 8건 (`O-01..02`, `O-05..10`)

| Finding | 영향 `INV-*` | 구현 경계 | 검증 기준 |
|---|---|---|---|
| **O-01** | `INV-SOC-002` | `SocialIffResolver` 비-용병 무할당 패스트패스, `diplomacyByGuild` 인접 맵, 정적 `IffResolution` 상수 | `SocialIffAndPartyTest`, `AuditBatch5SocialOptTest` |
| **O-02, O-10** | `INV-SOC-002`, `INV-ZONE-003` | `SocialSnapshotCache`/`ZoneSnapshotCache` `requestedVersion`/`loadedVersion` 단일비행 코얼레싱, `Collections.unmodifiable*` 제자리 래핑, 청크 리스트 `size > 1`일 때만 제자리 정렬 | `AuditBatch5SocialOptTest`, `AuditBatch5ZoneOptPostgresTest` |
| **O-05** | `INV-CONS-001..005` | `BazaarService` 에스크로 단일 조건부 `UPDATE`, `availableBalance <= 0L` 즉시 break, 매칭 루프 JDBC batch/`UNNEST` 최적화 | `BazaarPostgresConcurrencyIntegrationTest`, `AuditBatch5BazaarSuitOptPostgresTest` |
| **O-06, O-07** | `INV-COMBAT-HUD-SAFE`, `INV-CIPHER-KEY` | `SuitPartDefinition.fromFullJsonObject`, 캐시된 `getCachedWornCarrier`, `readProjectionItemId`, `inventory.timesChanged` 키 캐시, `tryAcquire` 무잠금 패스트패스, `ResourceKey` `===` 비교, 클릭 슬롯만 재전송 | `Phase25CarrierAndCipherTest`, `SuitArmoryAndWeaponTest`, `AuditBatch5BazaarSuitOptPostgresTest` |
| **O-08, O-09** | `INV-ZONE-003` | `player.permissions()` 직접 조회, 야생 호퍼 청크 패스트패스, 가상 모선/Comparator 캐시, depth-0 `HashSet` 생략, 2틱 체크포인트 1회 조회 재사용, `shieldRootZones` 사전계산, 64블록 선클리핑+패킷 상한, 실드 체크포인트 단일 TX 배치, `triggerAsyncLeaseEvictions` `AtomicBoolean` 단일비행 | `ZoneProtectionEngineTest`, `AuditBatch5ZoneOptPostgresTest` |

---

## 3. 완료 기준 (배치별 DoD) & 최종 이행 결과 (**57/57 완료**)
- 각 배치 완료 시 `SUIT_TEST_DB_*` 격리 PostgreSQL 16에서 `./gradlew test build --no-daemon --rerun-tasks` (skipped 0건, Kotlin 경고 0건) 및 `git diff --check` 통과.
- 모든 스키마 변경은 롤백 SQL 포함 및 실제 PostgreSQL 롤백→재적용 테스트 통과.
- 각 배치 종료 시 `.agent/memory/context.md`, `.agent/plans/roadmap.md`, `.agent/invariants.md` 동기화.

### 최종 배치별 완료 이력 (`fix/audit-hardening-remaining-52` → PR #10 `6ac7db7` `develop` 병합 완료)

| 배치 | 범위 (건수) | 커밋 | 검증 결과 (PostgreSQL 16 `SUIT_TEST_DB_*`) |
|---|---|---|---|
| **Batch 1** | `C-01` ~ `C-05` (5건) | `f4f05b6` | 36 스위트 `160/160` 통과, 0 skipped, 0 경고 |
| **Batch 2** | `C-06` ~ `C-11`, `H-07`, `H-18` (8건) | `aeb1211` | `V8_3`(+롤백) + 실드/임대/IFF/AoE 테스트 통과, 0 skipped, 0 경고 |
| **Batch 3** | `H-01..05`, `H-14`, `H-17`, `M-01..02`, `M-04..05`, `M-12..13`, `M-16..17`, `O-03..04` (17건) | `b08dcac` | 39 스위트 `168/168` 통과 (`V8_2`/`V8_4` 롤백·전역 락 DAG·길드 해산 SPI), 0 skipped, 0 경고 |
| **Batch 4** | `H-06`, `H-08..13`, `H-15..16`, `M-03`, `M-06..11`, `M-14..15`, `L-01` (19건) | `4302597` | 42 스위트 `179/179` 통과 (8종 신규 Mixin·도형/정책·슈트/무기고/바자 하드닝), 0 skipped, 0 경고 |
| **Batch 5** | `O-01..02`, `O-05..10` (8건) + 문서 동기화 | `99d7bf3` | **45 스위트 `185/185` 통과**, 0 skipped, Kotlin 경고 0건, `verifyJarInJar` 16 JAR 통과, `git diff --check` 통과 |

> **누적 합계**: `5 + 8 + 17 + 19 + 8 = 57/57` 전수 감사 항목 100% 해결 완료 (PR #10 `6ac7db7` `develop` 병합 완료).
