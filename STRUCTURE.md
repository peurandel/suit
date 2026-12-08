# Suit Project Structure Map

> 새 대화/에이전트 세션이 전체 트리를 헤매지 않고 **3계층 독립 Fabric JAR 14모듈 구조**·진입점·빌드/테스트 명령을 즉시 파악하기 위한 1장 요약 지도입니다.
> 프로젝트 규칙 원본은 [AGENTS.md](AGENTS.md), 현재 활성 상태는 [.agent/memory/context.md](.agent/memory/context.md)를 참조합니다.

---

## 1. 3계층 독립 Fabric JAR 모듈 DAG (`ADR-017 ~ ADR-024`, `feature/mixin-cache-hardening` · 기반 PR #33 `ebb44d8`)

```text
                       ┌─► :suit-economy
                       ├─► :suit-storage
                       ├─► :suit-news-quest
:suit-core ────────────┼─► :suit-social ──► :suit-zone ──► :suit-combat ──► :suit-exosuit
  (7대 API+Zanzibar    │                               ├──► :suit-vessel-core ──► :suit-mothership ──► :suit-research
   JiJ 13 JARs)        │                               └────────────────────────► :suit-guild-ships
                       ├─► :suit-ops (운영 제어면·서킷브레이커·2트랙 제재·3계층 이벤트 스케줄러)
                       ├─► :suit-discord (무의존 Java 25 Outbox·OTP 1:1 연동·Zookie 이중 검증)
                       └─► (Phase 4 예정: :suit-industry, :suit-construction, :suit-robotics, :suit-planets)

+ 테스트 전용 크로스모듈 하네스: :suit-integration-tests (JAR 미배포, Headless GameTest + opt-in scaleTest 포함)
```

- **Zero Split Packages & Fabric 네이티브 독립 JAR**: 프로덕션 **14개 독립 JAR**(Core 1 + Service 11 + Feature 2, PROD fail-closed **7모듈**: `core`/`social`/`zone`/`combat`/`research`/`ops`/`guild-ships`)은 고유 `fabric.mod.json`(`entrypoints["suit:module"]`), `META-INF/services/prd.minecraft.suit.core.module.SuitModuleBootstrap`, 전용 패키지, 전용 Mixin JSON(**총 29종 Mixin**: **14 Java + 15 legacy Kotlin** Option-B allowlist — `core` 1 · `zone` 20 · `combat` 2 · `storage` 1 · `exosuit` 5; `0 @Redirect`, `0 @Overwrite`, `0` private-field reflection, 상세: [MIXIN_MANIFEST.md](MIXIN_MANIFEST.md))을 소유하며, `:suit-economy`/`:suit-storage`/`:suit-news-quest`/`:suit-ops`/`:suit-discord`와 `:suit-exosuit` 간 컴파일·런타임 의존성이 0건입니다(`INV-MOD-001`).
- **모듈별 독립 Flyway 히스토리 (14도메인 · 31 마이그레이션 + 31 롤백)**: 각 DB 소유 모듈은 `db/migration/<domain>/` + `db/rollback/<domain>/` + 전용 `flyway_history_<domain>` 테이블을 독립 운영하며, 기존 레거시 `flyway_schema_history`(`V8.4`) DB는 `LegacyFlywayMigrationBridge`가 무손실 baseline 전환합니다(`INV-MOD-002`).
- **3계층 Command System v2 (PR #30)**: `:suit-core` `SuitCommandSystem.kt`(`SuitCommandRegistry`·`SuitCommandAuthz`·15초 2단계 `OpsConfirmRegistry`)이 유저(`/menu`·`/settings`·`/help` 등), 단일 운영(`/ops`[`/admin`]), 개발(`/suitdev`, `PROD` 기본 비활성) 3계층으로 14모듈을 통합하며, 신규 8모듈 `*Command.kt`(`SocialCommand`·`StorageCommand`·`VesselCommand`·`GuildShipCommand`·`MothershipCommand`·`ResearchCommand`·`QuestCommand`·`CombatCommand`)를 연결했습니다. 레거시 `/suitcore`·`/bazaar admin`·`/suit admin`은 제거되었습니다.

| 모듈 | 계층 | 상태 | 독립 Flyway (`flyway_history_*`) | Mixin | 핵심 파일 & 책임 |
|---|---|---|---|---|---|
| **`:suit-core`** | **Core** | 완료 | `core` `V1~V2` (+rollback) | `suit-core.mixins.json` (`HelpCommandMixin` **1종**, Java) | `SuitCoreRuntime`/`SuitCoreMod`, 7대 API + `SuitAuthzApi`/`SuitAuthzEngine`(Zanzibar · `FabricPermissionsBridge`) + `ResearchGate`/`SuitResearchApi` + `OpsCoreSpi`/`EventGovernanceSpi` + `SuitMetricsRegistry`, `DatabaseHandle`(동일 Primary R/W 벌크헤드·`observeQuery`), `SuitJdbcSupport`, `SuitEconomyApi`, `DynamicParameterRegistry`, `InventoryDelivery`, `CombatTagTracker`(`ServerLivingEntityEvents.AFTER_DAMAGE`/`AFTER_DEATH`), `ServerSessionGuard`, `SuitGuiApi`(`SingleBlockEditorLock`·`SuitSguiBlockContainer`·`ZoneContainerAccessPort`), `SuitInputGui`(`SignGui` 공용 입력), `SuitCommandSystem.kt`(`/menu`·`/settings`·`/help`·`/balance`, `/ops config`·`/ops perm`, `/suitdev`), **JiJ 13 JAR 번들** |
| **`:suit-social`** | **Service** | 완료 | `social` `V1~V3` (+rollback) | 없음 | `SocialModuleBootstrap`(자체 dirty snapshot 복구 · `ExternalRelationResolver("guild")`), `SocialModels`, `PartyManager`, `SocialSnapshotCache`, `SocialIffResolver`, `SocialService`(+4종 분리), `SocialRuntime`, `SocialCommand`(`/guild`·`/party`·`/friend`) |
| **`:suit-zone`** | **Service** | 완료 | `zone` `V1~V2` (+rollback) | `suit-zone.mixins.json` (`Zone*Mixin` **20종**) | `ZoneModuleBootstrap`(`ExternalRelationResolver("zone")`), `ZoneModels`, `ZoneGeometry`, `ZoneShieldEvaluator`, `ZoneShieldCombatEngine`, `ZoneSnapshotCache`, `ZonePolicyEvaluator`, `ZoneService`(+4종 분리), `ZoneEnforcementController`(+`ZoneBoundaryGuard`/`ZoneEnforcementTicker`), `/zone` · `/ops zone` |
| **`:suit-combat`** | **Service** | 완료 | `combat` `V1~V2` (+rollback) | `suit-combat.mixins.json` (`CombatBallisticIframeMixin`, `CombatWeaponInputMixin` **2종**) | `CombatModuleBootstrap`, `CombatDefinitionRegistry`, `VirtualProjectileEngine`(3상태 경사장갑·4방향 ERA·HE/APHE·서브틱 RPM), `WeaponStateMachine`, `LagCompensationBuffer`, `CombatResolutionPipeline`, `CombatWorldRuntime`(20 TPS 실월드·슈트 포구 통합), `SfCombatItems`(`suit:sf_weapon`·`suit:sf_ammo`), `CombatFeelAdapter`, `CombatCommand`(`/ops combat`·`/suitdev combat` — `INV-CMB-001 ~ 007`) |
| **`:suit-economy`** | **Service** | 완료 | `economy` `V1~V2` (+rollback) | 없음 | `EconomyModuleBootstrap`, `BazaarService`(+4종 분리), `BazaarCoordinator`, `BazaarItemResolver`, `BazaarReadGuard`, `LazyStorageFeeCalculator`, `ColdStartMarketMaker`(`INV-MM-001`), `/bazaar`(`/bz`) · `/ops bazaar`, `BazaarMarketGui`(Hypixel형 v2 + `SuitInputGui`) |
| **`:suit-storage`** | **Service** | 완료 | `storage` `V1~V3` (+rollback) | `suit-storage.mixins.json` (`ShulkerBoxNestingGuardMixin` **1종**) | `StorageModuleBootstrap`(`StaleDeliveryAuditor`), `StorageModels`, `StorageService`(2계층 DB Cargo 3단계 인출·행위자별 멱등키 `StorageDepositOutcome`·모선 개인 약탈 불가·제재 감사·길드 `BREACHED` 약탈 락), `ItemComponentStorageCodec`(깊이 1 & 64 KiB 가드), `NbtStorageBlock`(`suit:nbt_storage` 설치형 27칸 셜커식 NBT `Storage`·호퍼 차단·`SingleBlockEditorLock`, PR #29), `StorageCommand`(`/cargo`·`/ops storage` — `INV-STR-001 ~ 003`) |
| **`:suit-vessel-core`** | **Service** | 완료 | `vessel` `V1` (+rollback) | 없음 | `VesselCoreBootstrap`, `VesselCoreModule`, `VesselService`(연료·워프·잔류 파동·오버플로 포화 — `INV-VSL-001`), `VesselCommand`(`/ship`) |
| **`:suit-mothership`** | **Service** | 완료 | `mothership` `V1~V3` (+rollback) | 없음 | `MothershipModuleBootstrap`, `MothershipSafezone`, `MothershipService`(1인 1표 의회·전역 락 DAG 조선소·구매자별 멱등키 — `INV-MSH-001`), `MothershipTreasuryService`(공공 국고·의회 임명), `MothershipHubService`, `MothershipCommand`(`/hub`[`/warp`]) |
| **`:suit-research`** | **Service** | 완료 | `research` `V1` (+rollback) | 없음 | `ResearchModuleBootstrap`(`ResearchGate` 구현), `ResearchModels`, `ResearchSnapshotCache`(단일비행 `Mutex`), `ResearchService`(Pacing Cap·멱등 영수증·단조 해금·영구 코스메틱 — `INV-RES-001`), `ResearchCommand`(`/hub research`) |
| **`:suit-news-quest`** | **Service** | 완료 | `news_quest` `V1~V3` (+rollback) | 없음 | `NewsQuestModuleBootstrap`, `QuestContractService`(100% 선에스크로·단일 정산·환불 보존·온보딩 NPC 3종 — `INV-QST-001`), `QuestCampaignService`(3대 캠페인 퀘스트), `QuestVerificationEngine`, `QuestCommand`(`/quest`[`/q`]) |
| **`:suit-ops`** | **Service** | 완료 | `ops` `V1` (+rollback) | 없음 | `OpsModuleBootstrap`, `OpsSanctionService`(2트랙 제재+Zanzibar+티켓), `OpsCircuitBreakerRegistry`(6대 게이트), `OpsStaleRecoveryService`, `OpsStaffTools`, `OpsEventSchedulerService`(3계층 스케줄러·자동 폴러), `PrometheusMetricsExporter`, `/ops`(`/admin`) |
| **`:suit-discord`** | **Service** | 완료 | `discord` `V1` (+rollback) | 없음 | `DiscordModuleBootstrap`, `DiscordRestClient`(Java 25 무의존), `DiscordOutboxWorker`(`SKIP LOCKED`), `DiscordAccountLinkService`(5분 OTP 1:1), `DiscordRoleSyncService`, `DiscordOpsCommandDispatcher`(`MC UUID + DB-fresh Zookie`), `/discord` |
| **`:suit-exosuit`** | **Feature** | 완료 | `exosuit` `V1~V5` (+rollback) | `suit-exosuit.mixins.json` (**5종**) | `ExosuitModuleBootstrap`, `SuitService`, `SuitArmoryService`, `ArmoryStationBlockEntity`(영구 1-place 워크벤치·`SingleBlockEditorLock`, PR #29), `ArmoryCommitCoordinator`, `SuitFlightController`+`SuitWornStateRegistry`, `SuitCombatModeController`, `SuitWeaponController`, `SuitUtilityController`, `SuitNanoparticleEngine`(`INV-NANO-001`), `SuitDockService`, `SuitDefenseMitigation`, `SuitDeathListener`, `SuitCarrierCodec`, `SuitCipherOperations`, `SuitLoadoutBlueprint`(`SLB1:`·물리 종이·DB 18슬롯), `SuitArmoryGui`+`ArmorySoftwareGui`+`ArmoryBlueprintGui`(v2 3화면), `/suit` · `/ops suit` · `/suitdev suit` |
| **`:suit-guild-ships`** | **Feature** | 완료 | `guild_ships` `V1~V2` (+rollback) | 없음 | `GuildShipsModuleBootstrap`(`failClosed`, `GuildDisbandGuard`, `ZoneRuntime.duelVerifier`), `GuildShipService`, `GuildShipDuelVerifier`, `GuildShipCommand`(`/ship duel`) |
| **`:suit-integration-tests`** | **Test-Only** | 활성 | — (JAR 미배포) | — | 14모듈 크로스모듈 통합·동시성·락 DAG·보안 회귀 + `ModularJarArchitectureIntegrationTest` + `EngineMicroBenchmarkTest` + opt-in `src/scaleTest` (`SnapshotScaleBenchmarkTest`) + Headless GameTest(`SuitMixinRegressionGameTest`, 정적 **19 `@GameTest`** + 바닐라 기본 1 · **29종 Mixin** 전수 감사) |

---

## 2. 패키지 구조 (`prd.minecraft.suit.*`, 0 Split Packages)

| 패키지 루트 | 소유 모듈 | 역할 |
|---|---|---|
| `prd.minecraft.suit.{core,database,config,thread}` | `:suit-core` | 런타임 부트스트랩, 7대 Core API + Zanzibar + `ResearchGate` + SRE 훅, DB/R·W 벌크헤드/Flyway/레거시 브릿지, 동적 파라미터, 스레드/세션 가드, `SingleBlockEditorLock`, `HelpCommandMixin` + `ServerLivingEntityEvents`(`CombatTagTracker`), `SuitCommandSystem.kt`(3계층 `/menu`·`/ops`·`/suitdev`), `/balance` |
| `prd.minecraft.suit.social` | `:suit-social` | 소셜 그래프, 길드 RBAC/외교/용병, 무잠금 O(1) IFF, `SuitPermissionApi`, `SocialCommand`(`/guild`·`/party`·`/friend`) |
| `prd.minecraft.suit.zone{,.world,.command,.mixin}` | `:suit-zone` | 계층형 3D 구역, 프로토스 플라즈마 방어막, `ZoneEnforcementController`, `/zone`·`/ops zone`, 20종 경계 방어 Mixin |
| `prd.minecraft.suit.combat{,.mixin}` | `:suit-combat` | EULA SF 가상 탄도·3상태 경사장갑·4방향 ERA·상태 머신·150ms 핑 보정·`CombatWorldRuntime`·`SfCombatItems`·`CombatCommand`·2종 Mixin(`CombatBallisticIframeMixin`, `CombatWeaponInputMixin`) |
| `prd.minecraft.suit.bazaar{,.command,.gui}` | `:suit-economy` | 바자 지정가/즉시 체결, 에스크로, 3단계 정산함, 지연 보관료, `ColdStartMarketMaker`, `/bazaar`·`/ops bazaar`, `sgui` |
| `prd.minecraft.suit.storage{,.mixin}` | `:suit-storage` | 2계층 PostgreSQL Cargo / 3단계 인출 / 모선 제재 / 설치형 NBT `Storage`(`suit:nbt_storage`, `NbtStorageBlock`) / `ShulkerBoxNestingGuardMixin`(1종) / `StorageCommand`(`/cargo`·`/ops storage`) |
| `prd.minecraft.suit.vessel` | `:suit-vessel-core` | 공통 함선 코어·연료/워프/잔류 파동·가상 안전구역 브릿지·`VesselCommand`(`/ship`) |
| `prd.minecraft.suit.mothership` | `:suit-mothership` | 모선 안전구역·의회·공공 국고·조선소·공용 허브 마운트·`MothershipCommand`(`/hub`) |
| `prd.minecraft.suit.research` | `:suit-research` | 모선 글로벌 연구 트리, Pacing Cap, 영구 코스메틱, `ResearchGate` 무잠금 스냅샷, `ResearchCommand`(`/hub research`) |
| `prd.minecraft.suit.newsquest` | `:suit-news-quest` | 계약·캠페인 퀘스트 원장(선에스크로·단일 정산·3대 캠페인·온보딩 NPC 3종), 자동 검증 엔진, `QuestCommand`(`/quest`) |
| `prd.minecraft.suit.ops` | `:suit-ops` | 2트랙 제재, 6대 서킷 브레이커, Stale 수동 복구, Vanish/인스펙터, 3계층 이벤트 스케줄러, 루프백 Prometheus, `/ops` |
| `prd.minecraft.suit.discord` | `:suit-discord` | Java 25 무의존 REST 클라이언트, PG Outbox(`SKIP LOCKED`), 5분 OTP 1:1 연동, 이중 인증 `/suitops`, `/discord` |
| `prd.minecraft.suit.exosuit{,.command,.gui,.mixin}` | `:suit-exosuit` | 슈트 캐리어/코어/부품/영구 무기고 워크벤치(`ArmoryStationBlockEntity`), 나노입자/도킹/유틸리티, 전투 핫바, 암호키, 사망 드롭, `/suit`·`/ops suit`·`/suitdev suit`, `SuitArmoryGui`, 5종 슈트 Mixin |
| `prd.minecraft.suit.guildships` | `:suit-guild-ships` | 길드 함선 등록·상호 결투 계약·`ZoneDuelVerifier` 실구현체·`GuildShipCommand`(`/ship duel`) |

---

## 3. 자주 쓰는 명령어

### 코드 탐색 (`scripts/code_map.py`)
```bash
python3 scripts/code_map.py summary                  # 14+1 모듈 요약
python3 scripts/code_map.py outline <파일경로>        # 단일 파일의 class/object/fun 아웃라인
python3 scripts/code_map.py symbol <심볼명>           # 선언 위치 검색 (부분 일치 지원)
python3 scripts/code_map.py usages <심볼명>           # 모듈 전체 참조 위치 검색
python3 scripts/code_map.py invariants [필터]         # .agent/invariants.md 추적표 조회
```

### 빌드 · 테스트 · 14모듈 독립 JAR 검증
```bash
# 빠른 순수 단위 테스트 루프 (DB 미사용, build/test-results/fastUnitTest/ 격리)
./gradlew fastUnitTest --no-daemon

# Mixin 규약(14 Java + 15 legacy Kotlin allowlist, 0 @Redirect, 0 리플렉션) & javap SHA-256 매니페스트 검증
./gradlew verifyMixinConventions --no-daemon
python3 scripts/mixin_manifest.py --check

# 단위 테스트 + 전체 빌드 + 14개 독립 JAR 조립/검증 + Mixin 규약 + Headless GameTest
./gradlew test build assembleModules verifyModuleJars verifyMixinConventions runGameTest --no-daemon

# 격리 테스트 DB 포함 전체 DoD 검증 (개발/운영 SUIT_DB_* 사용 금지)
SUIT_TEST_DB_URL="jdbc:postgresql://localhost:5432/suit_test" \
SUIT_TEST_DB_USER="suit_test" \
SUIT_TEST_DB_PASSWORD="..." \
./gradlew test build assembleModules verifyModuleJars verifyMixinConventions runGameTest --no-daemon --warning-mode=summary

# Opt-in 대규모 스냅샷·바자 벤치마크 (src/scaleTest 격리, SUIT_TEST_DB_* 전용)
./gradlew :suit-integration-tests:scaleBenchmark --no-daemon --info

# 커밋 전 공백·충돌 마커 검사
git diff --check

# Suit Studio (GUI 프리뷰어 · 리소스팩 에디터 · Headless 터미널, setup-cloud-env.sh에서 자동 기동)
# 클라우드 프리뷰 프록시 경유 시 SUIT_STUDIO_ALLOWED_HOSTS=".cloudworkstations.dev" 등을 설정
python3 tools/suit-studio/server.py   # http://127.0.0.1:4173
bash scripts/dev-headless-server.sh {status|gametest|verify|server}
```

---

## 4. `.agent/` 핵심 문서 인덱스

- **항상 먼저 읽기**: `.agent/memory/context.md` · `.agent/plans/roadmap.md` · `.agent/architecture.md`
- **불변조건·검증·Mixin**: `.agent/invariants.md` (60개 `INV-*` 추적표) · `.agent/testing.md` · [MIXIN_MANIFEST.md](MIXIN_MANIFEST.md) (29종 Mixin · `.agent/generated/vanilla_targets_baseline.json` `javap` SHA-256 베이스라인)
- **전수 감사 기준선**: `.agent/audit/2026-12-06-full-codebase-audit.md` (`#1~#20` 전건 해결) · `.agent/audit/2026-12-05-full-codebase-audit.md` (12모듈 69/69 해결) · `.agent/audit/2026-12-03-full-codebase-audit.md` (57/57 해결) · `.agent/audit/2026-09-06-bazaar-rules-vs-code.md` (초기 기준선)
- **활성 계획서**: `.agent/plans/zanzibar_ops_events_discord_plan.md` · `.agent/plans/platform_foundation_plan.md` · `.agent/plans/phase3a_redesign_plan.md` · `.agent/plans/gui_redesign_plan.md`
- **아키텍처·확장 기능 스펙 (`ADR-017 ~ ADR-024`)**: `.agent/specs/gun_physics_v2_spec.md` · `.agent/specs/design_language_spec.md` · `.agent/specs/command_system_v2_spec.md` · `.agent/specs/factory_logic_spec.md` · `.agent/specs/zanzibar_ops_events_discord_spec.md` · `.agent/specs/modular_jar_architecture_spec.md` · `.agent/specs/expansion_systems_spec.md` · `.agent/memory/decisions.md`
- **Git 규칙**: `.agent/git/workflow.md` (`main`/`develop` 직접 커밋 금지)
- **아카이브 (필요 시만)**: `.agent/history/phases.md` · `.agent/history/decisions_archive.md` · `.agent/history/plans/`
