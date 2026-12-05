# Suit Project Structure Map

> 새 대화/에이전트 세션이 전체 트리를 헤매지 않고 **3계층 독립 Fabric JAR 10모듈 구조**·진입점·빌드/테스트 명령을 즉시 파악하기 위한 1장 요약 지도입니다.
> 프로젝트 규칙 원본은 [AGENTS.md](AGENTS.md), 현재 활성 상태는 [.agent/memory/context.md](.agent/memory/context.md)를 참조합니다.

---

## 1. 3계층 독립 Fabric JAR 모듈 DAG (`ADR-017`, `ADR-018`, `ADR-020` M3 완료)

```text
                       ┌─► :suit-economy
                       ├─► :suit-storage
:suit-core ────────────┼─► :suit-social ──► :suit-zone ──► :suit-combat ──► :suit-exosuit
  (7대 API+ResearchGate│                               └──► :suit-vessel-core ──► :suit-mothership ──► :suit-research
   JiJ 12 JARs)        └─► (예정: :suit-guild-ships, :suit-news-quest, :suit-industry, :suit-construction, :suit-robotics, ...)

+ 테스트 전용 크로스모듈 하네스: :suit-integration-tests (JAR 미배포, Headless GameTest 포함)
```

- **Zero Split Packages & Fabric 네이티브 독립 JAR**: 각 프로덕션 모듈은 고유 `fabric.mod.json`(`entrypoints["suit:module"]`), `META-INF/services/prd.minecraft.suit.core.module.SuitModuleBootstrap`, 전용 패키지, 전용 Mixin JSON을 소유하며, `:suit-economy`/`:suit-storage`와 `:suit-exosuit` 간 컴파일·런타임 의존성이 0건입니다(`INV-MOD-001`).
- **모듈별 독립 Flyway 히스토리**: 각 DB 소유 모듈은 `db/migration/<domain>/` + `db/rollback/<domain>/` + 전용 `flyway_history_<domain>` 테이블을 독립 운영하며, 기존 레거시 `flyway_schema_history`(`V8.4`) DB는 `LegacyFlywayMigrationBridge`가 무손실 baseline 전환합니다(`INV-MOD-002`).

| 모듈 | 계층 | 상태 | 독립 Flyway (`flyway_history_*`) | Mixin | 핵심 파일 & 책임 |
|---|---|---|---|---|---|
| **`:suit-core`** | **Core** | 완료 | `core` `V1` (+rollback) (`users`, `system_parameters`, `parameter_audit_log`) | `suit-core.mixins.json` (`CoreCombatTagMixin` 1종) | `SuitCoreRuntime`/`SuitCoreMod`, 7대 API + `ResearchGate`/`SuitResearchApi` + `SuitMetricsRegistry`/`StaleDeliveryAlertSink`, `SuitJdbcSupport`, `DynamicParameterRegistry`, `InventoryDelivery`, `CombatTagTracker`, `ServerSessionGuard`, `/balance`, `/suitcore config`, **JiJ 12 JAR 번들** |
| **`:suit-social`** | **Service** | 완료 | `social` `V1~V3` (+rollback) | 없음 | `SocialModuleBootstrap`, `SocialModels`, `PartyManager`, `SocialSnapshotCache`, `SocialIffResolver`, `SocialService`(+4종 분리), `SocialRuntime` |
| **`:suit-zone`** | **Service** | 완료 | `zone` `V1~V2` (+rollback) | `suit-zone.mixins.json` (`Zone*Mixin` **19종**) | `ZoneModuleBootstrap`, `ZoneModels`, `ZoneGeometry`, `ZoneShieldEvaluator`, `ZoneShieldCombatEngine`, `ZoneSnapshotCache`, `ZonePolicyEvaluator`, `ZoneService`(+4종 분리), `ZoneEnforcementController`(+`ZoneBoundaryGuard`/`ZoneEnforcementTicker`), `/zone` |
| **`:suit-combat`** | **Service** | **M3 완료** | `combat` `V1` (+rollback) | `suit-combat.mixins.json` (`CombatBallisticIframeMixin` **1종**) | `CombatModuleBootstrap`, `CombatDefinitionRegistry`, `VirtualProjectileEngine`, `WeaponStateMachine`, `LagCompensationBuffer`, `CombatResolutionPipeline`, `CombatFeelAdapter` (EULA SF 무장·탄약·5부착물·i-frame 우회 — `INV-CMB-001 ~ 005`) |
| **`:suit-economy`** | **Service** | 완료 | `economy` `V1~V2` (+rollback) | 없음 | `EconomyModuleBootstrap`, `BazaarService`(+4종 분리), `BazaarCoordinator`, `BazaarItemResolver`, `BazaarReadGuard`, `LazyStorageFeeCalculator`, `/bazaar`, `sgui` |
| **`:suit-storage`** | **Service** | **M3 완료** | `storage` `V1` (+rollback) | 없음 | `StorageModuleBootstrap`(`StaleDeliveryAuditor`), `StorageModels`, `StorageService`(2계층 Cargo 3단계 인출·모선 개인 약탈 불가·제재 감사·길드 `BREACHED` 약탈 락), `ItemComponentStorageCodec`(깊이 1 & 64 KiB 가드 — `INV-STR-001 ~ 003`) |
| **`:suit-vessel-core`** | **Service** | 골격 완료 | 없음 (`M4` 예정) | 없음 | `VesselCoreBootstrap`, `VesselCoreModule` (공통 함선/모선 가상 안전구역 브릿지·함선 포트 기반) |
| **`:suit-mothership`** | **Service** | 골격 완료 | 없음 (`M4` 예정) | 없음 | `MothershipModuleBootstrap`, `MothershipSafezone` (좌표 기반 모선 안전구역·모선 허브 마운트 기반) |
| **`:suit-research`** | **Service** | **M3 완료** | `research` `V1` (+rollback) | 없음 | `ResearchModuleBootstrap`(`ResearchGate` 구현), `ResearchModels`, `ResearchSnapshotCache`, `ResearchService`(Pacing Cap·멱등 영수증·단조 해금·영구 코스메틱 — `INV-RES-001`) |
| **`:suit-exosuit`** | **Feature** | 완료 | `exosuit` `V1~V3` (+rollback) | `suit-exosuit.mixins.json` (**5종**) | `ExosuitModuleBootstrap`, `SuitService`, `SuitArmoryService`, `ArmoryCommitCoordinator`, `SuitFlightController`, `SuitCombatModeController`, `SuitWeaponController`, `SuitDefenseMitigation`, `SuitDeathListener`, `SuitCarrierCodec`, `SuitCipherOperations`, `SuitArmoryGui`, `/suit` |
| **`:suit-integration-tests`** | **Test-Only** | 활성 | — (JAR 미배포) | — | 크로스모듈 통합·동시성·보안 회귀 + `ModularJarArchitectureIntegrationTest` + `EngineMicroBenchmarkTest` + Headless GameTest(`SuitMixinRegressionGameTest`, 26종 Mixin 전수 감사) |

---

## 2. 패키지 구조 (`prd.minecraft.suit.*`, 0 Split Packages)

| 패키지 루트 | 소유 모듈 | 역할 |
|---|---|---|
| `prd.minecraft.suit.{core,database,config,thread}` | `:suit-core` | 런타임 부트스트랩, 7대 Core API + `ResearchGate` + SRE 훅, DB/Flyway/레거시 브릿지, 동적 파라미터, 스레드/세션 가드, `CoreCombatTagMixin`, `/balance`, `/suitcore config` |
| `prd.minecraft.suit.social` | `:suit-social` | 소셜 그래프, 길드 RBAC/외교/용병, 무잠금 O(1) IFF, `SuitPermissionApi` |
| `prd.minecraft.suit.zone{,.world,.command,.mixin}` | `:suit-zone` | 계층형 3D 구역, 프로토스 플라즈마 방어막, `ZoneEnforcementController`, `/zone`, 19종 경계 방어 Mixin |
| `prd.minecraft.suit.combat{,.mixin}` | `:suit-combat` | EULA SF 가상 탄도·상태 머신·150ms 핑 보정·`CombatResolutionPipeline`·탄도체 i-frame 우회 Mixin |
| `prd.minecraft.suit.bazaar{,.command,.gui}` | `:suit-economy` | 바자 지정가/즉시 체결, 에스크로, 3단계 정산함, 지연 보관료, `/bazaar`, `sgui` |
| `prd.minecraft.suit.storage` | `:suit-storage` | 2계층 PostgreSQL Cargo / 3단계 인출 / 모선 제재 / Item-Component 중첩 깊이 1 가드 |
| `prd.minecraft.suit.vessel` | `:suit-vessel-core` | 공통 함선 코어·가상 안전구역 브릿지 기반 |
| `prd.minecraft.suit.mothership` | `:suit-mothership` | 모선 안전구역 및 모선 공용 허브 기반 |
| `prd.minecraft.suit.research` | `:suit-research` | 모선 글로벌 연구 트리, Pacing Cap, 영구 코스메틱, `ResearchGate` 무잠금 스냅샷 |
| `prd.minecraft.suit.exosuit{,.command,.gui,.mixin}` | `:suit-exosuit` | 슈트 캐리어/코어/부품/무기고 워크벤치, 전투 핫바, 암호키, 사망 드롭, `/suit`, `SuitArmoryGui`, 5종 슈트 Mixin |

---

## 3. 자주 쓰는 명령어

### 코드 탐색 (`scripts/code_map.py`)
```bash
python3 scripts/code_map.py summary                  # 10+1 모듈 파일·라인·SQL 요약
python3 scripts/code_map.py outline <파일경로>        # 단일 파일의 class/object/fun 아웃라인
python3 scripts/code_map.py symbol <심볼명>           # 선언 위치 검색 (부분 일치 지원)
python3 scripts/code_map.py usages <심볼명>           # 모듈 전체 참조 위치 검색
python3 scripts/code_map.py invariants [필터]         # .agent/invariants.md 추적표 조회
```

### 빌드 · 테스트 · 10모듈 독립 JAR 검증
```bash
# 단위 테스트 + 전체 빌드 + 10개 독립 JAR 조립/검증 + Headless GameTest
./gradlew test build assembleModules verifyModuleJars --no-daemon

# 격리 테스트 DB 포함 전체 DoD 검증 (개발/운영 SUIT_DB_* 사용 금지)
SUIT_TEST_DB_URL="jdbc:postgresql://localhost:5432/suit_test" \
SUIT_TEST_DB_USER="suit_test" \
SUIT_TEST_DB_PASSWORD="..." \
./gradlew test build assembleModules verifyModuleJars --no-daemon --warning-mode=summary

# 커밋 전 공백·충돌 마커 검사
git diff --check
```

---

## 4. `.agent/` 핵심 문서 인덱스

- **항상 먼저 읽기**: `.agent/memory/context.md` · `.agent/plans/roadmap.md` · `.agent/architecture.md`
- **불변조건·검증**: `.agent/invariants.md` (48개 `INV-*` 추적표) · `.agent/testing.md`
- **활성 계획서**: `.agent/plans/platform_foundation_plan.md` · `.agent/plans/phase3a_redesign_plan.md`
- **아키텍처·확장 기능 스펙 (`ADR-017 ~ ADR-020`)**: `.agent/specs/modular_jar_architecture_spec.md` (3계층 독립 JAR 아키텍처 — 10모듈 운영) · `.agent/specs/expansion_systems_spec.md` (Storage · Mothership/Research · News/Quest · Construction · Robotics) · `.agent/memory/decisions.md` (`ADR-020` 전역 전 M1~M5 전략·MC `26.3` 동결·EULA SF 무장)
- **Git 규칙**: `.agent/git/workflow.md` (`main`/`develop` 직접 커밋 금지)
- **아카이브 (필요 시만)**: `.agent/history/phases.md` · `.agent/history/decisions_archive.md` · `.agent/history/plans/`
