# Completed Phase History

완료된 Phase의 구현 요약, DB 마이그레이션, 주요 커밋 및 격리 테스트 검증 증거를 시간순으로 보존합니다.
활성 상태와 다음 작업은 [context.md](../memory/context.md)와 [roadmap.md](../plans/roadmap.md)를 참조합니다.

---

## Phase 0: 개발 기반 완성
- **핵심 구현**:
  - Minecraft `26.3` (Unobfuscated, `serverOnlyMinecraftJar()`), Fabric Loader `0.20.1`, Fabric API `0.167.0+26.3`, Fabric Loom `1.19.4`, Gradle `9.8.2` (Kotlin DSL), Java `25`, Kotlin `2.4.21`.
  - `AGENTS.md` SSOT 및 `.agent/` 문서 체계, Git Flow(`main`/`develop`/`feature/*`) 구축.
  - PostgreSQL 16 + HikariCP `6.2.1` + Flyway `11.20.3` + Exposed `1.6.1`, `SUIT_DB_*` / `SUIT_TEST_DB_*` 격리 구성(`ADR-005`, `ADR-007`).
  - `V1__create_users_table.sql`(`CHECK (balance >= 0)`), `UsersTable`, `UserRepository`, `PlayerJoinListener`.
  - 서버 사이드 UI/아이템(`eu.pb4:polymer-core:0.18.7+26.3`, `eu.pb4:sgui:2.2.1+26.3`) JiJ 통합.
  - 환경 이식성·도구 정비(`2026-11-27 ~ 28`): Cloud Shell 영속 PostgreSQL 16 클러스터(`~/.local/share/suit/bin/suit-pg`), `org.gradle.java.home` 머신 로컬 분리(`0ce1deb`), KLS 호환 Java Agent 설정.

---

## Phase 1: 경제 원장 & 바자 코어
- **핵심 구현**:
  - `V2__create_bazaar_tables.sql`: `bazaar_items`, `bazaar_orders`, `bazaar_escrow_ledger`, `bazaar_trades`, `bazaar_settlements` + DB `CHECK` 제약(`A-02`), SELL 에스크로 원장(`A-03`), 정산 분할 추적 `initial_item_amount`/`parent_settlement_id`(`A-04`), 분석 복합 인덱스.
  - `BazaarService` & `BazaarCoordinator`: PostgreSQL `FOR UPDATE` 기반 지정가 주문·즉시 거래·취소·정산함(`AVAILABLE -> DELIVERING -> DELIVERED`), 무잠금 지연 보관료 정산(`LazyStorageFeeCalculator`), stale `DELIVERING` 감시(`StaleDeliveryMonitor`) 및 수동 복구(`/bazaar admin stale`).
  - `InventoryDelivery` & `BazaarItemResolver`: 36칸 메인 인벤토리 수용량 사전 검사, 컴포넌트 일치 삽입, 원자적 회수.
  - 명령어(`/balance`, `/bazaar ...`) 및 `sgui` UI(`BazaarMarketGui`, `BazaarSettlementGui`).
- **감사 기준선**: `.agent/audit/2026-09-06-bazaar-rules-vs-code.md` (`A-01 ~ A-04` 해결).

---

## Phase 2: 최소 플레이 루프 MVP & Pre-Phase 3 하드닝
- **핵심 구현**:
  - `V3__create_suits_table.sql`: `suits`(`ACTIVE`/`DESTROYED`, 3단계 지급 보존 `AVAILABLE -> DELIVERING -> DELIVERED` + `delivery_token` CHECK, 연료·발열 CHECK), `suit_events`, `bazaar_trades.trade_tax` 및 `(storage_fee + trade_tax) <= total_price` CHECK.
  - Polymer 커스텀 슈트 Mk.1(`SuitItems`, `StandardSuitMk1Item`), `/suit buy|claim|impulse|info|admin`, `SuitService`, `ImpulseThrusterPhysics`, `SuitFlightController`, `SuitDeathListener`, `MothershipSafezone`, 바자 기본 거래세 2%.
  - **Pre-Phase 3 하드닝 (`feature/pre-phase3-hardening`, `ADR-009`)**: `SuitEnvironmentMode.PROD` 명시 DB 설정 강제 + `redactJdbcUrl` 마스킹(`A-05` 해결), `ServerSessionGuard`(`INV-THR-001 ~ 003`) 도입.
- **검증**: `41/41` 통과 (`23/23 INV VERIFIED`).

---

## Phase 2.5: 데이터 주도 기반 개편 & 암호화 키 (`ADR-010`)
- **주요 커밋**: `171298a`, `d1cadf9`, `70f1eed`, `f4c2a66`, `8d2abb3` (`develop` 병합 완료)
- **보관 계획서**: [phase2_5_dehardcoding_plan.md](plans/phase2_5_dehardcoding_plan.md)
- **핵심 구현**:
  - `V4__create_blueprints_and_system_parameters.sql` (+ 롤백 SQL): `suit_blueprints`, `system_parameters`(19종 시드), `parameter_audit_log`, `suits.blueprint_revision`.
  - `DynamicParameterRegistry`(`AtomicReference<SystemParameterSnapshot>`), `SuitBlueprintCodec`(`SBP1:` + CRC32), `SuitBlueprintRegistry`.
  - `SuitCarrierCodec` & `ExosuitCarrierItem`(`suit:exosuit_carrier`): `CUSTOM_DATA["suit"]` 자기완결 모델(불변 `baked_spec`, `runtime_state`, `cipher`, `destroyed`), 무복사 참조 캐시(`===`), `ActiveSuitOwnershipTracker`, `ServerPlayerDeathMixin`(`ServerPlayer.die` `HEAD`).
  - `CipherKeyItem`(`suit:cipher_key`, `Items.TRIAL_KEY` 투영), `SuitCipherOperations`, 인게임 명령어(`/suit config`, `/suit blueprint`, `/suit cipher`).
- **검증**: `13개 스위트 48/48 통과, skipped 0건`.

---

## Phase 3A-1: 물리 무기고·데이터 주도 부품·전투 모드·사망 드롭 (`ADR-011`)
- **주요 커밋**: `6251604` (스펙 재설계), `b345286` (구현·검증 완료)
- **핵심 구현**:
  - `V5__create_suit_cores_and_armory.sql` (+ 롤백 SQL): `suit_part_definitions`(22종 시드), 거래 가능 물리 `suit_cores`, `suits` 스냅샷 컬럼(`core_uuid` + `uq_suits_core_uuid`, `deployment_mode`, `sealed`, `tuning_count`, `baked_spec_json`, `loadout_json`, `armor_snapshot_json`), `suit_events`(`ASSEMBLED`/`TUNED`/`SEALED`), `system_parameters` 3종 시드.
  - `SuitPartRegistry`(DB 로드 + `AtomicReference`), `SuitCoreItem`, `SuitPartItem`(발급 시점 NBT 박제), `SuitArmorSnapshot` & `ArmorConstraintValidator`, `SuitAssemblyComposer`, `SuitArmoryService`.
  - `ArmoryStationBlock`(`suit:armory_station`, Smithing Table 투영), `ArmoryWorkbenchSession`, `SuitArmoryGui`(개인별 트랜잭션 `sgui`, 탈부착 회수/소각·봉인·튜닝 수수료·프리셋 보유 부품 자동 배치, `/suit armory` OP 전용).
  - `SuitCombatModeController` & `ServerGamePacketListenerCombatMixin` & `SuitWeaponController`(`웅크리기+F` Zero-Inventory-Mutation 가상 핫바 우클릭).
  - `SuitDeathListener`: 확정 사망 시 코어(`suits`+`suit_cores`) 영구 파괴 + 4부위 갑옷 및 `RECOVERABLE` 부품 1회 드롭.
- **검증 (`2026-11-30`, 격리 PostgreSQL 16 `SUIT_TEST_DB_*`)**: **16개 스위트 총 64/64 통과, skipped 0건, `29/29 INV VERIFIED`**:
  - `SuitBootstrapTest` (1), `DatabaseConfigTest` (6), `DatabasePostgresIntegrationTest` (3), `LazyStorageFeeCalculatorTest` (2), `InventoryDeliveryTest` (4), `BazaarQueryIntegrationTest` (1), `BazaarPostgresConcurrencyIntegrationTest` (9), `ImpulseThrusterPhysicsTest` (4), `Phase25CarrierAndCipherTest` (5), `SuitCipherOperationsTest` (4), `SuitArmoryAndWeaponTest` (7), `SuitArmoryPostgresConcurrencyIntegrationTest` (4), `Phase25PostgresIntegrationTest` (3), `SuitPostgresConcurrencyIntegrationTest` (5), `ServerSessionGuardTest` (4), `ServerThreadSessionPostgresIntegrationTest` (2).

---

## ADR-012 마스터 비전·로드맵 문서 동기화 (`2026-12-01`)
- **주요 커밋**: `4091919` (`feature/docs-master-vision-v3`), `db06aab` (`.agent/history/` 아카이브 도입)
- **핵심 내용**: 대격변 방어전 계승형 소프트 시즌, 계층형 약탈 + 모선 소형 개인 락커, 수평 중심 발전·다목적 슈트 플랫폼, 3계층 함선(모선·길드 함선·소형 개인정) + 선체 영속/모듈 파손형 결투, 노-레드스톤 Polymer 산업 설비 & 공장 AI 경쟁/분업형, 등급별 외부 행성, 제한적 구조물 이설 & 오픈 설계도, 5대 비전투 전문직, 탄력 통화(Faucet/Sink), 길드와 의회 정치 분리, 이원화 언론 생태계를 상위 기획 문서에 반영.

---

## Phase 3A-1.5: 무기고 원자성 하드닝 · 책임 분리 · `V6` DB 무결성 & `ADR-011/012` 기획 정합화 (`ADR-013`, `2026-12-01`)
- **작업 브랜치 / 주요 커밋**: `fix/phase3a-armory-hardening` (`c75412a`, `5111d2d`)
- **보관 계획서**: [phase3a_hardening_plan.md](plans/phase3a_hardening_plan.md)
- **핵심 구현**:
  - `V6__harden_armory_integrity_and_deliveries.sql` (+ 롤백 SQL): `suit_cores.destroyed_at` 및 엄격한 `DESTROYED` CHECK, `suit_cores(core_uuid, assembled_suit_uuid)`↔`suits(core_uuid, suit_uuid)` 상호 `DEFERRABLE INITIALLY DEFERRED` 복합 FK + `uq_suit_cores_assembled_suit_uuid`, `suits.assembly_idempotency_key`/`display_name`, `suit_part_definitions` 가변 슬롯 범위 CHECK(전술 0~6 / SW 0~4) 및 전투 포구 `weapon_offensive = true` 백필, `system_parameters` 대문자 정규화 및 `suit.legacy_direct_buy_enabled`/`mothership.safezone.protect_blocks` 시드, 3단계 지급 보존용 `armory_deliveries`(`parent_delivery_id`, `idempotency_key`) 테이블.
  - DB↔인벤토리 원자성: `SuitArmoryService` 단일 TX(`assembleSuitFromCoreAndReserve`, `tuneExistingSuitWithDelivery`, `purchaseCoreAndReserve`), `WorkbenchEscrow` 명시적 상태 머신(`EDITING`/`COMMITTING`/`COMMITTED`/`ABORTED`, `COMMITTING` 중 `onRemoved()` 반환 차단), `ArmoryCommitCoordinator` + `/suit claim` & `StaleDeliveryMonitor` 통합.
  - 책임 분리 & 데이터 주도 경계: `ArmoryWorkbenchSession` 4분할(`WorkbenchEscrow`·`WorkbenchInventory`·`WorkbenchAssembler`·`WorkbenchDetachAccounting`), `SuitPartDefinition`/`SuitPartLoadout` 분리, `SuitAssemblyContract`(`SuitSlotLimits`/`SuitAssemblyPolicy`/`SuitBehaviorRegistry`), `SuitPartRegistry.loadFromDatabaseOrFallback` 행 단위 장애 격리 + `Suit.kt` 개별 `runCatching`.
  - `ADR-011/012` 기존 코드 정합화 및 후속 리뷰 하드닝: `SuitDefenseMitigation`(실탄/폭발 방호·음파 관통·반동 저감 및 `resolveAuthorizedLoadout` 중복·암호키 권한 검증 통일), `ServerGamePacketListenerCombatMixin` 4개 패킷 핸들러 `PacketUtils.ensureRunningOnSameThread` 직후(`At.Shift.AFTER`) 서버 스레드 주입 및 `MAIN_HAND` 단일화, `WorkbenchInventory`/`SuitArmoryGui` 암호화 슈트 키 미보유 시 재튜닝 차단(`INV-CIPHER-KEY`), `SuitArmoryService.tuneExistingSuitInternal` `expectedTuningCount` 낙관적 락(CAS) 및 페이로드 `tuningCount` 동기화, `MothershipSafezone` 우선 등록 및 전투 모드 해제 시 `onSuitUnequipped` 즉시 스케일 초기화.
- **검증 (`2026-12-01`, 격리 PostgreSQL 16 `SUIT_TEST_DB_*`)**: **18개 스위트 총 81/81 통과, skipped 0건, `29/29 INV VERIFIED`**:
  - 신규 `WorkbenchSessionAndDetachTest` (8/8 — 분리 컴포넌트·암호화 키 재튜닝·방호 권한·Mixin 바이트코드 주입 지점 검증), 신규 `ArmoryCommitAtomicityPostgresIntegrationTest` (9/9 — 6대 장애/경합 시나리오 + `V6` 제약·롤백→재적용 + `/suit core buy` 3단계 지급 + 8스레드 구버전 캐리어 `tuning_count` CAS 경합), 기존 16개 스위트 (64/64).

---

## 글리치 감사 보안 하드닝 `CRITICAL` · `HIGH` · `MEDIUM` · `LOW` 일부 (`2026-12-01 ~ 02`, PR #1)
- **작업 브랜치**: `fix/critical-glitch-hardening` → `develop` 머지 (`736284c`, PR #1)
- **주요 커밋**: `b996d6c` (`CRITICAL` `C-1`, `C-3 ~ C-9`), `cc0af0a` (`HIGH` `H-1 ~ H-10`, 모선 안전구역 항목 제외), `80bdc27` (`MEDIUM` `M-1 ~ M-9`, `LOW` `L-3`/`L-4`)
- **이관 항목**: 모선 안전구역 전면 보호 `C-2` 및 `H-10` 안전구역 부분 → `Phase 3P Stage 2 (zone-protection)`
- **검증 (`2026-12-01`, 격리 PostgreSQL 16 `SUIT_TEST_DB_*`)**: `CRITICAL` 후 20개 스위트 91/91 → `HIGH` 후 22개 스위트 100/100 → `MEDIUM` 후 **24개 스위트 116/116 통과, skipped 0건, Kotlin 경고 0건, `29/29 INV VERIFIED`** (신규 `HighSecurityHardeningTest`, `HighSecurityBazaarPostgresIntegrationTest`, `MediumSecurityHardeningTest` 9/9, `MediumSecurityPostgresIntegrationTest` 7/7 포함)

---

## ADR-015 `Phase 3P` 착수 전 기획 최신화 (`2026-12-02`)
- **작업 브랜치 / 커밋**: `feature/docs-sync-phase3p` (`825ad31`)
- **핵심 내용**:
  - `ADR-015` 채택: 행성 길드 거점(`GUILD_OUTPOST`)에 길드 함선과 동일한 보호 상태 머신 적용(`ADR-012` 결정 2 개정, 미등록 야생·보존 문화재는 기존 정책 유지), 길드 RBAC·외교·용병 계약을 `Phase 3B` → `Phase 3P Stage 1`로 이관, 전투 핫바 `1=주장비, 2..N=전술/유틸, 9=해제` 표기 통일.
  - [platform_foundation_plan.md](../plans/platform_foundation_plan.md)에 `GUILD_OUTPOST` 계층·`INV-ZONE-004` 추가, Stage 0 회귀 기준선을 `116/116`으로 갱신, 잔여 감사 항목 문구 정정.
  - `context.md` 작업 브랜치(PR #1 머지 후 `develop`) 및 상위 기획 스펙(`system_design_v2`, `feature_space_and_suit`, `phase3_core_armory_and_parts_spec`, `suit_and_weapon_design_v1.1`) 동기화.

---

## Phase 3P Stage 0: Gradle 5모듈 단방향 DAG 전환 및 Fabric JiJ 패키징 (`ADR-014`, `2026-12-02`)
- **작업 브랜치 / 주요 커밋**: `feature/phase3p-stage0-multimodule` (`77f900b`, `4f930c9`)
- **핵심 구현**:
  - `settings.gradle.kts` / 루트 `build.gradle.kts`: `core-design` ← `social` ← `zone-protection` ← `combat-ballistics` ← `suit-game` 단방향 DAG 5모듈 구성 및 Fabric Loom `1.19.4`(`serverOnlyMinecraftJar()`, `fabric.loom.disableObfuscation=true`)·Kotlin `2.4.21`·Java 25·JUnit Platform 중앙화.
  - 기존 `src/` 전체(65개 메인 파일, 24개 테스트 스위트, 리소스 및 `V1~V6`)를 도메인 코드 변경 없이 `:suit-game`으로 `git mv` 재배치.
  - 4개 플랫폼 모듈에 개별 `fabric.mod.json` 및 마커/스모크 테스트를 추가하고 `:suit-game`에서 Fabric Jar-in-Jar(`include(project(...))`) 패키징 구성.
- **검증 (`2026-12-02`, OpenJDK `25.0.5.1` + 격리 PostgreSQL 16 `SUIT_TEST_DB_*`)**:
  - `./gradlew clean test build --no-daemon --rerun-tasks` 통과: **29개 스위트 121/121 통과, 0 skipped, Kotlin 경고 0건** (`core-design` 1/1, `social` 1/1, `zone-protection` 1/1, `combat-ballistics` 1/1, `suit-game` 117/117).
  - `jar tf suit-game/build/libs/suit-0.1.0-SNAPSHOT.jar`에서 `META-INF/jars/` 내 4개 플랫폼 모듈 JAR + `sgui` + `polymer-core` 포함 확인.

---

## Phase 3P Stage 1: `:social` 통합 사회적 관계 & O(1) 결정론적 IFF (`ADR-014`/`ADR-015`, `2026-12-02`)
- **작업 브랜치 / 머지**: `feature/phase3p-stage1-social` (`eb0f0a1` → PR #2 `80e33c8`) · `fix/social-review-hardening` (`b1624a3`, `b6c8145` → PR #3 `3174064`)
- **핵심 구현**:
  - 공용 DB/스레드 기반(`DatabaseConfig`, `DatabaseManager`, `UsersTable`, `UserRepository`, `ServerSessionGuard`, `V1__create_users_table.sql`)을 패키지명 유지 상태로 `:core-design`으로 추출(`api` 노출).
  - `V7__create_social_tables.sql` (+ `rollback/V7__rollback_social_tables.sql`): `social_friends`(정규화 `user_a < user_b`), `social_blocks`, `guilds`, `guild_roles`, `guild_members`(PK `user_uuid` + `(guild_id, role_id)` 복합 FK), `guild_diplomacy`(`guild_a < guild_b`), `guild_mercenary_contracts`.
  - `SocialModels`(`GuildPermission` 8종 RBAC 비트마스크), `PartyManager`(4~8인, 재접속 유예, 친선 사격 토글, `AtomicReference<PartySnapshot>`), `SocialSnapshotCache`(`Mutex` 직렬 갱신 + `AtomicReference` 무잠금 O(1) 조회), `SocialIffResolver`(우선순위 `SAME_PARTY` > `SAME_GUILD_OR_MERC` > `ALLIED_GUILD` > `FRIEND` [전투/구역 비우회] > `WAR`/`HOSTILE`/`NEUTRAL`), `SocialService`(`SELECT ... FOR UPDATE` 기반 `INV-SOC-001` 원자성), `SocialRuntime` 및 `Suit.kt` 기동 프리로드/종료 정리 연동.
- **검증 (`2026-12-02`, OpenJDK `25.0.5.1` + 격리 PostgreSQL 16 `SUIT_TEST_DB_*`)**:
  - `./gradlew test build --no-daemon --rerun-tasks` 통과: **31개 스위트 129/129 통과, 0 skipped, Kotlin 경고 0건, `31/31 INV VERIFIED`** (`SocialIffAndPartyTest` 3/3, `SocialPostgresConcurrencyIntegrationTest` 5/5 — 8스레드 동시 창설·가입, 위임 vs 해산 `FOR UPDATE` 경합, 양방향 외교 데드락 회피, `V7` 롤백→재적용 포함).
- **후속 코드 리뷰 하드닝 (`fix/social-review-hardening`, PR #3 `3174064`, `2026-12-02`)**:
  - `CanonicalUuidPair` unsigned 128비트 비교 교정(PostgreSQL `uuid < uuid` `CHECK` 불일치 50% 버그 해소), `SocialService` 전역 락 DAG 정립(`users FOR NO KEY UPDATE` → `guilds FOR UPDATE` → 자식 테이블로 `transferLeadership↔leaveGuild` 및 `disbandGuild↔revokeMercenaryContract` AB-BA 데드락 제거).
  - `V7_1__harden_social_consent_and_constraints.sql` (+ 롤백): `guild_diplomacy_proposals`(상호 `ALLY`/평화·종전 `NEUTRAL`, `HOSTILE`/`WAR` 일방 해제 차단), `guild_mercenary_contracts.status`(`PENDING`/`ACCEPTED` 본인 수락·적대 길드 차단·자기 해지·`WAR`/`HOSTILE` 선포 및 `addMember` 시 충돌 용병 계약 자동 해지·1초 미만 기간 차단), `guild_roles` 단일 기본 역할·대소문자 무시 이름 유니크, RBAC Leader 역할/비트마스크/우선순위·ASCII 태그/`§` 검증.
  - `SocialIffResolver` 파티 내 `guildZoneFriendly` 보존 및 전투/구역 컨텍스트 `WAR`/`HOSTILE` > `FRIEND` 교정, `SocialSnapshotCache` `REPEATABLE READ READ ONLY`, `PartyManager` 차단·만료 초대 정리 및 `PlayerJoinListener`/`Suit.kt` 라이프사이클 연동 + `PROD` fail-closed 프리로드.
  - 재검증 (`OpenJDK 25.0.5.1` + 격리 PostgreSQL `16.15`): **31개 스위트 133/133 통과, 0 skipped, Kotlin 경고 0건, `git diff --check` 통과** (`SocialIffAndPartyTest` 4/4, `SocialPostgresConcurrencyIntegrationTest` 8/8).

---

## Phase 3P Stage 2: `:zone-protection` Suit 특화 동적 보호구역 엔진 (`ADR-014`/`ADR-015`/`ADR-016`, `2026-12-02`)
- **작업 브랜치 / 머지**: `feature/phase3p-stage2-zone-protection` (`df515af`, `c7f829d`, `7b3ea98` → PR #4 `28b399a`)
- **보관 계획서**: [phase3p_stage2_zone_protection_plan.md](plans/phase3p_stage2_zone_protection_plan.md)
- **핵심 구현**:
  - `V8__create_zone_protection_tables.sql` (+ `rollback/V8__rollback_zone_protection_tables.sql`): `zones`(4종 형상 `DIMENSION`/`AABB_3D`/`CYLINDER_Y`/`POLYGON_2D_WITH_Y`, 6종 타입, `SubzoneRole`, 상태 머신, 퇴거/침입 정책), `zone_flags`, `zone_acls`(`UNIQUE NULLS NOT DISTINCT`), `zone_leases`(`expires_at` + `grace_ends_at` + 1회성 `eviction_dispatched_at`), `zone_bans`, `zone_shield_schedules`(48h 지연·`WAR` 중 잠금), `zone_audit_events`.
  - `:zone-protection` 코어: `ZoneModels`, `ZoneGeometry`(3D 포함·형제 비겹침·청크 해시·와이어프레임 샘플링), `ZoneShieldEvaluator`(UTC 자정 래핑·48h 지연), `ZoneSnapshotCache`(`REPEATABLE READ READ ONLY` + `Mutex` + `AtomicReference` O(1) 청크 인덱스 + 가상 모선 브릿지), `ZonePolicyEvaluator`, `ZoneService`(전역 락 DAG 확장·`FOR UPDATE SKIP LOCKED` 퇴거 SPI), `ZoneRuntime`.
  - `:suit-game` 런타임·Mixin·UX: 9종 경계 방어 Mixin(`ZonePistonMixin`, `ZoneExplosionMixin`, `ZoneFluidMixin`, `ZoneFireMixin`, `ZoneHopperMixin`, `ZoneProjectileMixin`, `ZoneTeleportMixin`, `ZoneChorusMixin`, `ZoneWithdrawOnlyContainerMixin`), `ZoneEnforcementController`(전투태그 진입 차단·추방/무단침입 유예 카운트다운→`EVICT_TO_POINT`/`MARK_TRESPASSER`·Graceful Disarm 슈트 안전 전환·ActionBar 배지·`/zone view` 3D 파티클 시각화), `MothershipSafezone`/`ArmoryStationBlock`/`SuitArmoryGui`/`SuitWeaponController`/`SuitFlightController`/`SuitCombatModeController` 통합, `/zone` 명령어 세트(`ZoneCommand`), `Suit.kt` 기동 프리로드(`PROD` fail-closed)·종료 정리.
- **1차 코드 리뷰 하드닝 (`c7f829d`, `2026-12-02`)**:
  - **Critical 3건 해결**: (1) 양손 빈 웅크림 우클릭 컨테이너 우회 수정(`shouldSkipBlockUseWhenSneaking`), (2) `BlockItem` 외 22종 월드 변이 아이템(`BucketItem`·`FlintAndSteelItem`·`EndCrystalItem`·`ArmorStandItem`·`BoatItem`·`MinecartItem`·도구 태그 등) `UseBlockCallback` 및 유체 레이캐스트 `UseItemCallback` 차단, (3) `ZoneService.createRootZone` 차원 advisory lock 루트 3D 비겹침·가상 모선 침범 차단·크기/청크 DoS 상한·비관리자 `priority` 고정(`MOTHERSHIP=50`, `ADMIN_PUBLIC=40`).
  - **High 4건 해결**: (4) `deleteZone` 자식 하위 구역 임대 잔존 검사 + 열린 `WITHDRAW_ONLY` 컨테이너 `graceEndsAt` 만료 시 클릭·2틱 주기 즉시 강제 닫기, (5) `SuitWeaponController` 사격자·대상자 안전구역 검사를 `ZoneRuntime`으로 전면 통합, (6) `ZoneBoundaryGuard.allowPistonMove` 빈 피스톤 헤드 확장 경계 검사 추가, (7) `WAR_SHIELD_TIMER` 적대 `WAR` 길드원 신원 검증·`remainingVulnerabilityDuration` 유한 만료 강제·진행 중 `BREACHED`/`DUEL_COMBAT` 방어측 수동 조기 해제 차단.
  - **Medium 4건 해결**: (8) 개인 `ENDER_CHEST` 약탈 컨테이너 제외, (9) `Polygon2DWithY.fullyContains(Aabb3D)` Liang-Barsky 오목변 내부 관통 검사, (10) 퇴거/밀어내기 텔레포트 전 `stopRiding()` 탑승 하차 및 검문 2틱 단축, (11) `/zone acl` 서브커맨드 및 권한 비트마스크 파서 구현.
- **2차 프로토스 플라즈마 방어막 고도화 & 바이트코드/악용 감사 12건 하드닝 (`7b3ea98`, `2026-12-02`)**:
  - **프로토스 플라즈마 방어막 (`ADR-016` 개정)**: 5상태 머신(`SHIELD_ENGAGED` 추가), `V8` 실드 HP/락아웃/무적 컬럼, 무잠금 20 TPS `ZoneShieldCombatEngine`, SF 무기군별 차등 배율(`SIEGE_EXPLOSION=2.5x`, `SUIT_WEAPON/BALLISTIC_HEAVY=2.0x`, `BALLISTIC_LIGHT=1.0x`, `VANILLA_PROJECTILE=0.35x`, `MELEE_OR_BLOCK=0.2x`), 무료 자동 재생 금지 + 자원 소모형 실드 배터리(`users FOR UPDATE` 원자적 차감·`zone.shield.coin_per_hp`·`ShieldBatteryCostProvider` SPI), 붕괴 시 30초 과부하 락아웃 + `>= 25%` 재가동, 비대칭 벙커 방어 & Lock-in CQB, 모선 대격변 대비(`MOTHERSHIP` `50,000 HP` 무적 기본 + `/zone shield config`), 실시간 `ServerBossEvent` BossBar·플라즈마 파티클/사운드·`/zone shield status|recharge|config`.
  - **2차 바이트코드·악용 감사 12건 전량 해결**:
    - **Critical 5건**: (1) `ZoneProjectileMixin`을 `Projectile.hitTargetOrDeflectSelf`로 이관해 모든 투사체·스플래시 포션·화염구 차단, (2) Anti-Rugpull 3중 봉쇄(임대인 `revokeLease`→24h `EVICTION_GRACE` 전환·유예 중 재해지 차단·활성/유예 세입자 `banPlayer` 차단·비관리자 `GUILD_SUBZONE` `BREACHED`/`SHIELD_ENGAGED` 금지), (3) `isPvpCombatTagged` 분리(PvE/낙하 제외) 및 `wasAlreadyInsideZoneId` 경계 전용 도주 차단, (4) `ZoneLavaMixin`(`LavaFluid.spreadTo`/`isFlammable`)·`ZoneDispenserMixin`·`ZoneFluidMixin.canMaybePassThrough`·`ZoneFireMixin.getIgniteOdds` 추가(총 11종 구역 Mixin), (5) `UseEntityCallback` `ArmorStand`/`ItemFrame` `BUILD` 강제 및 `ContainerEntity`/`AbstractChestedHorse` `CONTAINER`(+`WITHDRAW_ONLY`) 강제.
    - **High 4건**: (6) `grantLease` 역할 일치 검증(`MODULE_BAY`/`VAULT` 임대 금지) 및 `BREACHED` 시 유예 임대보다 `MODULE_BAY` 파괴 우선, (7) `ZonePistonMixin` `pistonDirection` 섀도잉으로 내부 후퇴 스티키 피스톤 오차단 해소, (8) 더블체스트 양쪽 블록 좌표 교차 검사(`UseBlockCallback`·`ZoneBoundaryGuard.allowHopperTransfer`), (9) 정밀 `victimTrespassZoneId` 구역 일치 및 길들인 펫 소유자 해석(`LivingEntityHurtMixin`/`ALLOW_DAMAGE`) + `RESTRICTED` 부모 함선 자식 세입자 통행 허용.
    - **Medium 3건**: (10) `SUIT_FLIGHT=DENY` 일반 점프 방해 제거(`isWearingActiveSuit && (isFallFlying || velY > 0.45)`) 및 `ZoneEnforcementController.clearAllState()` 종료 정리, (11) `scheduleShieldWindow` 만료 `pending_*` 자동 승격 + 길드 루트 8개/부모 하위 64개 상한, (12) `ZoneService.removeAcl` 및 `/zone acl ... REMOVE` 구현.
- **최종 검증 (`2026-12-02`, OpenJDK `25.0.5.1` + 격리 PostgreSQL `16.15` `SUIT_TEST_DB_*`)**:
  - `./gradlew test build --no-daemon --rerun-tasks` & `git diff --check` 통과: **34개 스위트 152/152 통과, 0 skipped, Kotlin 경고 0건, `36/36 INV VERIFIED`** (`ZoneProtectionEngineTest` 8/8, `ZonePostgresConcurrencyIntegrationTest` 6/6 — 프로토스 방어막 교전→붕괴 30초 락아웃→25% 임계치→8스레드 동시 실드 배터리 `users FOR UPDATE` 원자적 코인 차감·재가동, 8스레드 루트/Subzone/임대/퇴거 SPI, Anti-Rugpull 임대인 해지/추방/삭제 차단, 역할별 임대·만료 스케줄 승격·`removeAcl`·길드 8구역 상한·`V8` 롤백→재적용, `ZoneMixinAndWithdrawGuardTest` 5/5 — 11종 구역 Mixin + `hitTargetOrDeflectSelf` 바이트코드 + PvP/PvE 태그 분리). 글리치 감사 `C-2`/`H-10` 안전구역 항목 완전 종결.

---

## Stage 3 착수 전 기획 최신화 (`2026-12-02`)
- **작업 브랜치 / 머지**: `feature/docs-sync-stage3-plan` (`a2318d7` → PR #6 `6203656`, 문서 전용)
- **핵심 내용**:
  - [platform_foundation_plan.md](../plans/platform_foundation_plan.md): Stage 0~2 완료 표기, Stage 2 설계 대비 실제 구현 차이(`CYLINDER_Y`·6종 구역 타입·`SHIELD_ENGAGED` 5상태·실드 배터리·`INV-ZONE-005`·11종 구역 Mixin·`MothershipSafezone` 브릿지) 요약, **§5.0 Stage 3 착수 기준선 및 Stage 1/2 연동 계약**(`V9`, 이관 대상 `SuitWeaponController`/`SuitDefenseMitigation`/`LivingEntityHurtMixin`, 탄종→`ZoneShieldDamageKind` 실드 흡수 매핑, 비대칭 벙커·Lock-in CQB 재현, 엄폐물 관통의 블록 정책 경유) 추가, 파이프라인 4단계에 실드 흡수 단계 추가, 예정 불변조건 **`INV-CMB-005`** 신설.
  - 완료된 `phase3p_stage2_zone_protection_plan.md`를 `.agent/history/plans/`로 이관하고 `decisions.md`·`context.md` 링크 갱신.
  - `roadmap.md` Stage 2 기준선 정정(`144/144`·9종 → `152/152`·11종), `context.md` 작업 브랜치(PR #4 머지 후) 갱신, `architecture.md`에 Phase 3P 모듈 DAG·모듈별 Flyway 버전·전역 락 순서·O(1) 스냅샷 경계 섹션 추가.
  - 백로그 등록: `scripts/code_map.py` 및 `AGENTS.md` §2.5 부재 확인 *(후속 PR #7 `e58fd56`에서 해결 완료)*.
- **검증**: 문서 전용 변경(코드·스키마·`INV-*` 상태 변경 없음, `36/36 VERIFIED` 유지). `git diff --check` 통과. `./gradlew test build`는 OpenJDK 25 + 격리 PostgreSQL 16(`SUIT_TEST_DB_*`)을 준비했으나 Maven Central `HTTP 429`로 Kotlin Gradle 플러그인 의존성 해석에 실패해 당시 실행 불가(직전 기준선 `152/152` 유지, 이후 PR #8 클라우드 미러·PR #10 전체 빌드 검증으로 해소).

---

## 개발 인프라·문서 정합화 & 2026-12-03 전수 감사 기준선 수립 (PR #7 ~ #9)
- **PR #7 (`e58fd56`, `feature/structure-codemap-and-rules`, `2026-12-02`)**: 5모듈 1장 구조 지도 `STRUCTURE.md`, 코드 탐색 CLI `scripts/code_map.py` (`summary`/`outline`/`symbol`/`usages`/`invariants`), `AGENTS.md §2.5` 코드 탐색·오류 대응 원칙 추가(`4e0ef40`).
- **PR #8 (`80fae16`, `feature/cloud-env-setup`, `2026-12-03`)**: `.agents/environment.json` 및 `scripts/setup-cloud-env.sh` 추가(`88ead1c`) — OpenJDK 25, Gradle Maven Central 미러, 격리 사용자 공간 PostgreSQL 16(`SUIT_TEST_DB_*` 전용) 및 Fabric Loom 의존성 사전 워밍업 자동화.
- **PR #9 (`997af1b`, `feature/docs-sync-readme-and-specs`, `2026-12-03`)**: `be4552e` — `README.md` 5모듈 현대화, `.agent/invariants.md` 누락 정의 7건(`INV-SOC-001~002`, `INV-ZONE-001~005`) 보강 및 실제 총수 **36개** 재집계 정렬(이전 `28/30/35` 오기 교정), 상위 스펙(`masterplan_v3` v3.2·`system_design_v2` v2.2·`feature_space_and_suit`·`phase3_core_armory_and_parts_spec`·`suit_and_weapon_design_v1.1`) 동기화, 그리고 5인 독립 검증 게이트 + Victory Audit(`VICTORY_PASS`) 기반 **5모듈 전수 감사 보고서 57건**([2026-12-03-full-codebase-audit.md](../audit/2026-12-03-full-codebase-audit.md)) 기준선 등재.

---

## 2026-12-03 5모듈 전수 감사 하드닝·최적화 완결 (57/57 — Batch 1~5, PR #10)
- **기준 문서 / 보관 계획서**: [2026-12-03-full-codebase-audit.md](../audit/2026-12-03-full-codebase-audit.md) · [audit_hardening_52_plan.md](plans/audit_hardening_52_plan.md)
- **작업 브랜치 / 머지**: `fix/audit-hardening-remaining-52` (`develop` `997af1b` 기반 → **PR #10 `6ac7db7` `develop` 병합 완료**)
- **배치별 요약**:
  - **Batch 1 (`f4f05b6`, `C-01 ~ C-05`)**: `SERVER_STOPPING` `managedBlock` 태스크 펌핑 드레인 및 종료 IO 단락, `PROD` fail-closed 부트스트랩/접속 차단, Fabric JiJ 16개 중첩 JAR 번들링 + `verifyJarInJar`, `V8_1` 바자 매도 멱등키/원자적 `DELIVERING` 반환 정산/예외 3분기 조정, `ZoneDuelVerifier` fail-closed 및 `DUEL`/`WAR` 상태 전이 하드닝.
  - **Batch 2 (`aeb1211`, `C-06 ~ C-11`, `H-07`, `H-18`)**: `V8_3` `zone_shield_schedules.shield_epoch` CAS 체크포인트 + 붕괴 실패 재시도, `ACTIVE`/`EVICTION_GRACE` 배타 임대 최우선 보호(`ACL DENY`/`setFlag`/경계 액션 차단·24h 유예 강제), `DamageTypeTags.BYPASSES_INVULNERABILITY` 즉시 허용 및 내부 PvE 실드 소모 차단, `deleteZone` 공성/전쟁/48h 예약 차단, `SocialIffResolver` 야생/구역/슈트 전 경로 집행, `CORROSIVE_AOE` LoS+샷당 실드 1회 중복 제거, `!sameDome` 폭발 보호 및 `LivingEntityHurtMixin` 주입 위치 교정(`ALLOW_DAMAGE` 이후 `applyItemBlocking` 직전).
  - **Batch 3 (`b08dcac`, `H-01..05`, `H-14`, `H-17`, `M-01..02`, `M-04..05`, `M-12..13`, `M-16..17`, `O-03..04`)**: 전 4개 잔고 차감 서비스 `users FOR NO KEY UPDATE` 통일 및 전역 락 DAG(`users → guilds → zones → child`), `V8_2`(`guild_invitations` 2단계 초대 + 중복 소셜 인덱스 제거)·`V8_4`(`zone.shield.coin_per_hp` 시드 + 바자 부분 활성 주문/정산함 인덱스) 및 `V5`/`V6`/`V7_1`/`V8_2`/`V8_4` 롤백 검증, `:social` `GuildDisbandGuard`/`GuildDisbandListener` SPI + `:zone-protection` 연동, 이중 용병 적대 검증 및 외교 악화 자동 해지, `BazaarService.lockActiveOrders` 단조 keyset 커서, 스냅샷 dirty 플래그 주기적 재동기화 및 종료/`CancellationException` 가드.
  - **Batch 4 (`4302597`, `H-06`, `H-08..13`, `H-15..16`, `M-03`, `M-06..11`, `M-14..15`, `L-01`)**: 구역 방어 Mixin 8종 신설(`ZoneRandomTeleport`/`ZoneDropper`/`ZoneCrafter`/`ZoneHorseInventory`/`ZoneItemPickup`/`ZoneWitherGrief`/`ZoneFallingBlock`/`ZoneSponge`, 총 19종 구역 Mixin / 전체 24종 Mixin), `ZoneGeometry` `±30M` 좌표/반경·지수 JSON·반개구간·오목변 거리 검사, `LazyStorageFeeCalculator` `BigDecimal`/`CEILING`, `SuitCarrierCodec` `authorized_wearer_uuid` 영속화, `WorkbenchEscrow` 동기화·`SuitArmoryGui` `committingSessions` 분리·`SuitCommand`/`ArmoryCommitCoordinator` 2차 홉 세션 검증, `BazaarReadGuard` + `BazaarSettlementGui` `AVAILABLE`/`DELIVERING` 우선 정렬 + 오픈 전 검증, `SuitPartRegistry` `Mutex` 직렬화, `/suit config audit` `DEV_DEBUG` 필터, `ITEM_PICKUP_DROP`/`DenyBanned` 퇴거/`effectiveWindowAt` 집행.
  - **Batch 5 (`99d7bf3`, 최적화 `O-01..02`, `O-05..10`)**: `SocialIffResolver` 비-용병 무할당 패스트패스·`diplomacyByGuild` 인접 맵·정적 결과 상수, `SocialSnapshotCache`/`ZoneSnapshotCache` `requestedVersion`/`loadedVersion` 단일비행 코얼레싱 및 제자리 불변 래핑, `BazaarService` 단일 조건부 에스크로 `UPDATE` + `availableBalance <= 0L` 즉시 break + 64건 단위 JDBC batch/`UNNEST ... WITH ORDINALITY` 체결, `SuitCarrierCodec` 경량 NBT 리더 + `SuitFlightController` `getCachedWornCarrier`/`timesChanged` 키 캐시/`tryAcquire` 무잠금 패스트패스 + `SuitCombatModeController` 단일 슬롯 재전송, `ZoneEnforcementController`/`ZoneSnapshotCache`/`ZoneService` 야생 호퍼 패스트패스·`shieldRootZones` 사전계산·64블록 선클리핑+120패킷 상한·단일 TX 배치 실드 체크포인트·`AtomicBoolean` 퇴거 단일비행.
- **최종 검증 (`2026-12-03`, OpenJDK `25.0.5.1` + 격리 PostgreSQL `16.15` `SUIT_TEST_DB_*`)**:
  - `./gradlew test build --no-daemon --rerun-tasks --warning-mode=summary` 및 `git diff --check` 통과: **45개 스위트 총 185/185 통과, 0 skipped, Kotlin 경고 0건, `verifyJarInJar` 16개 중첩 JAR 통과, `36/36 INV VERIFIED`**.

---

## Phase 3M: 기존 코드 3계층 독립 Fabric JAR 8모듈 전환 (`ADR-017`, `2026-12-04`)
- **배경 및 목표**: 신규 기능(`Phase 3P Stage 3 :suit-combat` 및 `Phase 3B/4` 확장 시스템) 착수 전에 기존 5모듈(`:core-design`, `:social`, `:zone-protection`, `:combat-ballistics`, `:suit-game`)을 `ADR-017` 3계층 독립 Fabric Mod JAR 규격으로 무회귀 재편 ([완료 계획서](plans/phase3m_existing_code_modular_refactor_plan.md)).
- **주요 변경 사항**:
  - **`:suit-core` Core JAR & 7대 API 확립**: `SuitModuleRegistry`(Kahn 위상 정렬·`suit:module` Entrypoint + `ServiceLoader`) & `CapabilityRegistry`, `SuitEventBus`(`ServerSyncEvent`/`DomainAsyncEvent`), `SuitContentRegistry`, `DatabaseManager` + `LegacyFlywayMigrationBridge`(모듈별 `flyway_history_<domain>` + 레거시 `V8.4` 무손실 baseline 전환) + `StaleDeliveryMonitor`(`StaleDeliveryAuditor` SPI), `SuitPermissionApi`/`SuitOwnershipApi`, `SuitEconomyApi`(`users FOR NO KEY UPDATE`), `SuitGuiApi`/`SuitTelemetryApi`, `DynamicParameterRegistry`, `InventoryDelivery`, `CombatTagTracker` + `CoreCombatTagMixin`, `ServerSessionGuard`, `/balance`, `/suitcore config`, 공유 런타임 **JiJ 12 JAR** 번들(`:suit-core:verifyCoreJarInJar`).
  - **6개 Service JAR + 1개 Feature JAR 분리 (0 Split Packages)**:
    - `:suit-social` (`social V1~V3`, `SuitPermissionApi` 구현)
    - `:suit-zone` (`zone V1~V2`, `SuitOwnershipApi` 구현, `ZoneEnforcementController`·`/zone`·**19종 `Zone*Mixin`** 이관, `CombatTagTracker` + 선택 `ZoneSuitEnforcementHook` SPI로 슈트 분리)
    - `:suit-combat` (Stage 3 탄도 전투 서비스 JAR 골격)
    - `:suit-economy` (`economy V1~V2`, 바자 전 기능·`/bazaar`·`sgui` 분리, `GuiBeforeOpenEvent` 발행 및 `StaleDeliveryAuditor` 등록 — `:suit-exosuit` 무의존)
    - `:suit-vessel-core` & `:suit-mothership` (공통 함선 가상 안전구역 브릿지 + `MothershipSafezone` 분리)
    - `:suit-exosuit` (`exosuit V1~V3`, 슈트·무기고·암호키·5종 `Exosuit*Mixin`·`/suit`[+`/suit config` 위임 마운트]·`SuitArmoryGui` 분리, `ZoneSuitEnforcementHook`/`GuiBeforeOpenEvent`/`StaleDeliveryAuditor` 2종 등록 — `:suit-economy` 무의존)
  - **크로스모듈 테스트 하네스 & JAR 검증 게이트**: 비배포 `:suit-integration-tests` 신설 + `ModularJarArchitectureIntegrationTest`(`INV-MOD-001 ~ 003` 부분 조합 기동·독립 Flyway·레거시 `V8.4` 업그레이드 브릿지·16스레드 크로스모듈 잔고 동시성) 추가. 루트 `assembleModules`(`build/distributions/modules/` 8개 JAR 수집) 및 `verifyModuleJars`(8개 JAR `fabric.mod.json`·`ServiceLoader`·Mixin 클래스 존재·금지 의존성·0 split packages 검증) 구축.
  - **레거시 5모듈 은퇴 & 도구/문서 동기화**: `core-design`/`social`/`zone-protection`/`combat-ballistics`/`suit-game` 제거, `scripts/code_map.py`, `AGENTS.md`, `STRUCTURE.md`, `README.md`, `.agent/{architecture,invariants,memory/context,memory/decisions,plans/roadmap}.md` 전수 갱신.
- **최종 검증 (`2026-12-04`, OpenJDK `25.0.5.1` + 격리 PostgreSQL 16 `SUIT_TEST_DB_*`)**:
  - `./gradlew test build assembleModules verifyModuleJars --no-daemon --rerun-tasks --warning-mode=summary` 및 `git diff --check` 통과: **47개 스위트 총 198/198 통과, 0 skipped, Kotlin 경고 0건, `verifyCoreJarInJar` 12개 중첩 JAR 통과, `verifyModuleJars` 8개 독립 JAR(645클래스/30패키지/0 split packages) 통과, `39/39 INV VERIFIED`**.

## 구조 감사 후속 정비 (`ADR-025`, `2026-12-11`, PR #36 `fd8c36a`)
- **배경**: 프로젝트 구조 개편 비평 → `/ponytail` 전수 검증으로 실제 결함만 선별(P0-3 오탐, P0-1 도달 불가, P0-2→P2, P1-5→P3로 하향).
- **변경**:
  - `:suit-integration-tests`: `SuitMixinRegressionGameTest` `expectedMods`에 `suit-planets` 추가(`auditAll29MixinsAnd15Modules`), `ModularJarArchitectureIntegrationTest` `full15*` 명명.
  - `:suit-planets`: `requireOrbitalSecurityEnabled` 가드로 비활성 시 상태 변경 명령 9종 거부, `/cataclysm route` `SuitCommandAuthz.isAdmin` 전용.
  - `:suit-mothership`: `enactPassedProposal` 비지연 실패 시 `rollback()`, `lockTargetOf`로 `AMNESTY_DEAL` payload 대상 `users` 선잠금 (`INV-MSH-002`, `INV-CNC-002`).
  - `:suit-core`: Exposed 제거 → `SuitTransaction`(READ COMMITTED, `SQLException` 3회 재시도), `coreJarInJarLibs` 단일 목록, `UsersTable` 삭제.
  - 문서: `INV-MSH-002`/`INV-SEC-001~004` 정의문, 동시성 트리거 목록 SQL 테이블명 통일 + planets 테이블 추가, 14→15 JAR·31→34 SQL·13→10 JiJ·7→8 fail-closed 동기화, `.agents/teamwork/` 제거.
- **검증**: `./gradlew build` (격리 PG16 `SUIT_TEST_DB_*`) — JUnit `16`모듈 `81`스위트 `367/367` (`0 skipped`), GameTest `16/16`, `verifyCoreJarInJar` 10 JAR, `verifyModuleJars` 15 JAR(`1,438` 클래스, `0` split). 신규 동시성 테스트는 `MothershipService` 수정 전 코드에서 실패(보안 등급 행 누수)함을 확인.

---

## PR #36 코드 리뷰 하드닝 (`ADR-025` 보강, `2026-12-12`, `fix/pr36-review-hardening`)
- **배경**: PR #36 코드 리뷰에서 도출된 High/Medium/Low 결함(모든 `SQLException` 및 `commit()` 이후 재시도 위험, 중첩 TX 풀 고갈 위험, `dbQuery` 외부 `var` 변이, `:suit-mothership`의 `AMNESTY_DEAL` JSON 결합 및 지연 집행 `Savepoint` 미격리, `/cataclysm route` 콘솔/2단계 확인 부재, 비활성 시 궤도 보안 안건 제안 허용, `verifyCoreJarInJar` 불필요 JAR 미차단, 문서 잔여 오기)을 전수 수정.
- **변경**:
  - `:suit-core`: `DatabaseHandle.executeWithRetry` pre-commit `40001` 한정 재시도(경고 로그), `commit()` 시작 이후 재시도 차단, `SuitTransaction.rolledBack` 커밋 생략, `ThreadLocal<Int>` 중첩 TX fail-fast, `rollbackQuietly` suppressed 보존, `verifyCoreJarInJar` `unexpected` JAR 실패 추가. `CouncilDecreeExecutionPort.extractLockUserUuids` 및 `CataclysmOpsPort.selectCataclysmAttackRoute` SPI 확장.
  - `:suit-mothership` / `:suit-planets` / `:suit-ops` / `:suit-social` / `:suit-zone`: `enactPassedProposal` SPI 기반 `users` 무부호 선잠금 + `Savepoint("council_decree")` 지연 격리 + `EnactTxOutcome` 로컬 반환, 메인 코드 `dbQuery` 외부 `var` 변이 0건 제거, `/ops cataclysm route` 2단계 확인·감사 로그, `/cataclysm` 콘솔/RCON 지원(`actorUuidOrNull`) 및 잘못된 UUID 피드백, 비활성 시 비관리자 궤도 보안 의회 안건 제안 차단.
  - 테스트 & 문서: `SuitTransactionContractUnitTest`(4건), `DatabasePostgresIntegrationTest` ADR-025 계약(1건), `OrbitalSecurityAndCouncilPostgresIntegrationTest`(직접 `enactPassedProposal` 배리어 경합 + Savepoint 격리), `PlanetarySecurityPolicyUnitTest`·`MothershipSafezoneTest` 추가 및 `decisions.md`/`architecture.md`/`invariants.md`/`context.md`/`roadmap.md`/`STRUCTURE.md`/`README.md` 정합화.
- **검증**: `./gradlew test build assembleModules verifyModuleJars --no-daemon --warning-mode=summary` (격리 PG16 `SUIT_TEST_DB_*`) — JUnit `16`모듈 `82`스위트 `374/374` (`0 skipped`), GameTest `16/16`, `verifyCoreJarInJar` 10 JAR, `verifyModuleJars` 15 JAR(`1,442` 클래스, `40` 패키지, `0` split), `git diff --check` 통과.
