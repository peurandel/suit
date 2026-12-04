# Implementation Plan: 기존 코드 3계층 독립 JAR 아키텍처 선행 재편 (`Phase 3M` — `ADR-017`)

> **범위 원칙**: 신규 Phase 기능(`Stage 3 :combat-ballistics` 탄도 구현, `Storage`, `Research`, `News/Quest`, `Construction`, `Robotics` 등)은 **일절 추가하지 않고**, 현재 구현·검증된 기존 5모듈 코드베이스(`34,964 LOC`, `45개 스위트 185/185`, `36/36 INV-* VERIFIED`)를 확정된 `ADR-017` **Core + Service + Feature 독립 Fabric JAR 아키텍처**로 먼저 재편한다.

- **선행 스펙**: [modular_jar_architecture_spec.md](file:///home/antigravity/peurandel/suit/.agent/specs/modular_jar_architecture_spec.md) (`ADR-017`)
- **대상 브랜치**: `feature/phase3m-modular-jar-refactor` (현재 문서 브랜치 커밋 후 또는 `develop` 기준 분기 — 하단 확인 필요)
- **검증 환경**: OpenJDK `25.0.5.1` + 격리 PostgreSQL 16 (`SUIT_TEST_DB_*` 가동 확인 완료)

---

## 1. 목표 및 기존 코드 매핑

현재 `:suit-game` 단일 모놀리스(83파일, 25,127줄, Mixin 24종, 바자·슈트·구역집행·동적파라미터·모선 브릿지 혼재)를 해체하고, **실제 기존 코드에 해당하는 8개 독립 Fabric Mod JAR + 1개 통합 검증 모듈**로 분리한다.

```mermaid
flowchart TD
    Core["suit-core (Core 7대 API · JiJ 런타임 번들 · CoreCombatTagMixin)"]
    Social["suit-social (소셜 · 길드 RBAC · 외교 · 용병 · O1 IFF)"]
    Zone["suit-zone (3D 보호구역 · 플라즈마 실드 · 구역집행 · 19종 Mixin)"]
    Combat["suit-combat (Stage 3 대기 스캐폴딩)"]
    Economy["suit-economy (바자 · 에스크로 · 정산함 · sgui)"]
    Vessel["suit-vessel-core (함선/안전구역 공통 포트)"]
    Mothership["suit-mothership (MothershipSafezone 브릿지)"]
    Exosuit["suit-exosuit (슈트 캐리어 · 무기고 · 암호키 · 5종 Mixin)"]
    IntTest["suit-integration-tests (테스트 전용 · 배포 JAR 없음)"]

    Social --> Core
    Zone --> Social
    Combat --> Zone
    Economy --> Core
    Vessel --> Zone
    Mothership --> Vessel
    Exosuit --> Combat

    Exosuit -. "Capability: ZoneSuitEnforcementHook" .-> Zone
    Exosuit -. "Event: GuiBeforeOpenEvent" .-> Core
    Economy -. "SPI: BazaarStaleDeliveryAuditor" .-> Core
    Exosuit -. "SPI: Suit/ArmoryStaleDeliveryAuditor" .-> Core
    IntTest --> Core
    IntTest --> Economy
    IntTest --> Exosuit
    IntTest --> Mothership
```

### 기존 5모듈 → 신규 8모듈 + 테스트 하네스 전환표

| 신규 모듈 | 계층 | 기존 원본 위치 | 독립 산출물 & 핵심 소유 자원 |
|---|---|---|---|
| **`:suit-core`** | Core | `:core-design` + `:suit-game` (`Suit.kt`, `config/`, `event/`, `InventoryDelivery`, `StaleDeliveryMonitor`, `BalanceCommand`, `SuitConfigSubcommand`) | `suit-core.jar` (PostgreSQL/Exposed/Flyway/HikariCP/Jackson/Polymer/sgui JiJ 번들), `suit-core.mixins.json` (`CoreCombatTagMixin`), `db/migration/core` (`flyway_history_core`) |
| **`:suit-social`** | Service | `:social` | `suit-social.jar`, `SocialModuleBootstrap`, `db/migration/social` (`flyway_history_social`), 자체 `PartyManager` 틱/접속 리스너 |
| **`:suit-zone`** | Service | `:zone-protection` + `:suit-game` (`world/ZoneEnforcementController`, `ZoneCommand`, **19종 `Zone*Mixin`**) | `suit-zone.jar`, `ZoneModuleBootstrap`, `suit-zone.mixins.json` (19종), `db/migration/zone` (`flyway_history_zone`) |
| **`:suit-combat`** | Service | `:combat-ballistics` | `suit-combat.jar`, `CombatModuleBootstrap` (Stage 3 스캐폴딩 유지) |
| **`:suit-economy`** | Service | `:suit-game` (`bazaar/`, `BazaarCommand`, `BazaarMarketGui`, `BazaarSettlementGui`) | `suit-economy.jar`, `EconomyModuleBootstrap`, `db/migration/economy` (`flyway_history_economy`), **`suit-exosuit` 의존성 0** |
| **`:suit-vessel-core`** | Service | 신규 최소 공통 포트 (`ADR-018` 기존 코드 경계 정합) | `suit-vessel-core.jar`, `VesselCoreBootstrap`, `MothershipFallbackBridge` 포트 |
| **`:suit-mothership`** | Service | `:suit-game` (`world/MothershipSafezone.kt`) | `suit-mothership.jar`, `MothershipModuleBootstrap`, 가상 모선 안전구역 브릿지 등록 |
| **`:suit-exosuit`** | Feature | `:suit-game` (`exosuit/`, `SuitArmoryGui`, `Suit*Command`, **5종 슈트 Mixin**) | `suit-exosuit.jar`, `ExosuitModuleBootstrap`, `suit-exosuit.mixins.json` (5종), `db/migration/exosuit` (`flyway_history_exosuit`), **`suit-economy` 의존성 0** |
| **`:suit-integration-tests`** | Test-Only | `:suit-game` 교차 테스트 + 신규 `INV-MOD-001 ~ 003` | JAR 미배포. 모듈 조합 격리·레거시 DB 업그레이드·교차 동시성·JAR 무결성 검증 |

> [!NOTE]
> `:suit-game` 모놀리스 디렉토리는 모든 파일이 위 8개 모듈로 완전히 이관된 뒤 제거한다. 또한 Java 25/Fabric Loader 청결성을 위해 8개 JAR 간 **Split Package(동일 패키지 중복 소유)를 0건**으로 설계한다(`mixin`, `command`, `gui`, `world` 패키지를 각 모듈 네임스페이스로 분리).

---

## 2. 실코드 정적 분석으로 도출한 8대 결합 해소 설계

기존 `:suit-game` 코드를 전수 분석해 확인된 모듈 간 역의존·순환 결합 8건을 아래 Core API / SPI로 완전히 끊는다.

1. **`Suit.kt` 전역 싱글톤 결합** → `:suit-core`의 `SuitCoreRuntime` + `SuitModuleRegistry`(`suit:module` Fabric Entrypoint 위상 정렬, fail-closed `SERVER_STARTING` 부트스트랩, `SERVER_STOPPING` `managedBlock` 드레인).
2. **`StaleDeliveryMonitor` → `SuitService`/`SuitArmoryService` 직접 참조** → `StaleDeliveryMonitor`와 `StaleResolutionAction`, `StaleDeliveryAuditor` SPI를 `:suit-core`로 이동. `suit-economy`와 `suit-exosuit`가 각각 Auditor를 등록.
3. **`exosuit`/`BalanceCommand`/`PlayerJoinListener` → `bazaar.InventoryDelivery` & `BazaarCoordinator.runOnValidatedPlayer`** → `InventoryDelivery`(순수 36칸 인벤토리 연산)와 `runOnValidatedPlayer`(`ServerSessionGuard`)를 `:suit-core`로 승격.
4. **`BazaarMarketGui`/`BazaarSettlementGui` → `SuitCombatModeController` 직접 호출** → `:suit-core` `SuitGuiApi`가 GUI 오픈 전 동기 `GuiBeforeOpenEvent(player)` 발행; `suit-exosuit`가 전투 모드 자동 해제 리스너 등록.
5. **`ZoneEnforcementController` → `SuitFlightController` / `SuitCombatModeController` 직접 호출 (6개소)** →
   - PvP/일반 전투 태깅을 `:suit-core` `CombatTagTracker`로 추출.
   - `SUIT_COMBAT_MODE=DENY` / `SUIT_FLIGHT=DENY` 안전 전환을 `suit-zone`의 선택적 `ZoneSuitEnforcementHook` Capability로 분리(`suit-exosuit` 로드 시에만 바인딩).
6. **`LivingEntityHurtMixin` 이중 책임 (슈트 방호 경감 + PvP 전투 태그)** →
   - `:suit-core` `CoreCombatTagMixin`(`hurtServer` `RETURN`)이 `CombatTagTracker` 갱신(`suit-exosuit` 미설치 시에도 `suit-zone` PvP 도주 차단 정상 작동!).
   - `:suit-exosuit` `ExosuitDamageMitigationMixin`(`applyItemBlocking` 직전 `@ModifyVariable`)이 `SuitDefenseMitigation`만 담당.
7. **`DynamicParameterRegistry` → `BazaarPricingConfig` / `MothershipSafezoneConfig`** → `DynamicParameterRegistry` 및 관련 순수 설정 DTO(`AtmosphereProfile`, `MothershipSafezoneConfig`, `BazaarPricingConfig`)를 `:suit-core`로 이동; 도메인별 시드는 각 모듈의 `db/migration/<module>`에서 `ON CONFLICT (param_key) DO NOTHING`으로 독립 관리.
8. **`PlayerJoinListener` → `SocialRuntime` / `BazaarReadGuard`** → `:suit-core`가 `JOIN` 시 PROD fail-closed 차단·`UserRepository.upsertOnJoin`을 수행하고 `SuitEventBus`로 `PlayerJoinedEvent`/`PlayerDisconnectedEvent` 발행; `suit-social`과 `suit-economy`가 각자 구독.

---

## 3. 모듈별 독립 Flyway 히스토리 및 레거시 `V1 ~ V8_4` 업그레이드 브릿지

기존 단일 `flyway_schema_history` (`V1 ~ V8_4`)는 `V3`(바자+슈트 혼합), `V4`(설계도+시스템파라미터 혼합), `V8_4`(바자 인덱스+구역 실드 시드 혼합)가 뒤섞여 있어 선택적 JAR 조합이 불가능하다. 이를 아래와 같이 모듈별 독립 히스토리 테이블로 정리한다.

| 모듈 | 마이그레이션 경로 | Flyway 히스토리 테이블 | 소유 테이블 & 시드 (롤백 SQL 동반) |
|---|---|---|---|
| `suit-core` | `db/migration/core` | `flyway_history_core` | `V1`: `users`, `system_parameters`, `parameter_audit_log` + 코어 파라미터 시드 |
| `suit-social` | `db/migration/social` | `flyway_history_social` | `V1 ~ V3`: `guilds`, `guild_roles`, `guild_members`, `guild_diplomacy`, `guild_diplomacy_proposals`, `guild_mercenary_contracts`, `guild_invitations`, `social_friends`, `social_blocks` |
| `suit-zone` | `db/migration/zone` | `flyway_history_zone` | `V1 ~ V2`: `zones`, `zone_flags`, `zone_acls`, `zone_bans`, `zone_leases`, `zone_shield_schedules`(`shield_epoch`), `zone_audit_events` + `zone.shield.coin_per_hp` 시드 |
| `suit-economy` | `db/migration/economy` | `flyway_history_economy` | `V1 ~ V2`: `bazaar_items`, `bazaar_orders`, `bazaar_escrow_ledger`, `bazaar_trades`(`trade_tax`+CHECK), `bazaar_settlements`, `bazaar_idempotency_keys`, 부분 인덱스 + `bazaar.*` 시드 |
| `suit-exosuit` | `db/migration/exosuit` | `flyway_history_exosuit` | `V1 ~ V3`: `suits`, `suit_events`, `suit_blueprints`, `suit_part_definitions`, `suit_cores`, `armory_deliveries`, 양방향 `DEFERRABLE` 복합 FK + `suit.*` 시드 |

- **신규 DB**: 위상 정렬 순서대로 로드된 모듈의 `flyway_history_<module>`만 순차 실행(`baselineOnMigrate(false)`).
- **기존 레거시 DB (`flyway_schema_history` `V8_4` 적용 상태) 1회성 무중단 브릿지 (`LegacyFlywayMigrationBridge`)**:
  - `flyway_schema_history`가 존재하고 대상 모듈의 `flyway_history_<module>`이 아직 없으면, 레거시 버전이 `8.4`에 도달했는지 검증(미완료 시 fail-closed)한 뒤 각 로드 모듈의 `flyway_history_<module>`을 동등 최신 버전(`core=1`, `social=3`, `zone=2`, `economy=2`, `exosuit=3`)으로 1회 idempotent baseline 처리한다. 기존 데이터·인덱스·제약을 단 1행도 손대지 않는다.

---

## 4. 영향받는 불변조건 및 동시성 트리거 확인

- **기존 불변조건 보존 (`36/36 VERIFIED`)**: `INV-IDN-001 ~ 004`, `INV-CONS-001 ~ 006`, `INV-CNC-001 ~ 005`, `INV-INST-001 ~ 005`, `INV-THR-001 ~ 003`, `INV-SPEC-IMMUTABLE`, `INV-CIPHER-KEY`, `INV-CORE-ONCE`, `INV-PART-CONSERVATION`, `INV-COMBAT-HUD-SAFE`, `INV-DEATH-LOOT-ONCE`, `INV-SOC-001 ~ 002`, `INV-ZONE-001 ~ 005` — **전 항목 무회귀 유지**.
- **신규 불변조건 등록 및 검증 (`3개 추가 → 총 39/39`)**:
  - `INV-MOD-001` (선택적 모듈 격리: 미설치 `suggests` 모듈 부재 시 `NoClassDefFoundError` 없는 정상 기동)
  - `INV-MOD-002` (모듈별 독립 Flyway 무결성: 부분집합 기동 · 후행 모듈 추가 · 레거시 `V1~V8_4` 무중단 브릿지 · 모듈별 롤백/재적용)
  - `INV-MOD-003` (전역 스레드·락 DAG · 위상 부트스트랩 PROD fail-closed · 종료 `managedBlock` 드레인 보존)
- **Mandatory Concurrency Trigger 해당 여부**: **예** (`Users.balance`, `BazaarOrders`, `BazaarSettlements`, BUY/SELL Escrow, `Suits`/`ArmoryDeliveries`, `Social`, `Zone` 모듈 경계 및 Flyway 스키마 경로 변경) → 격리 `SUIT_TEST_DB_*` 전체 동시성 통합 테스트 스위트 실행 필수.

---

## 5. 단계별 실행 계획 (5 Waves — 단계별 컴파일·테스트 상시 그린)

### Wave 1: `:suit-core` 7대 API · 모듈별 Flyway · `CoreCombatTagMixin` 구축
- [ ] `:core-design` → `:suit-core` 전환 (`settings.gradle.kts`, `suit-core/build.gradle.kts`, `fabric.mod.json` `id="suit-core"`).
- [ ] `suit-core` 7대 API 구현:
  1. **Module Loader / Dependency Manager**: `SuitModuleBootstrap`, `SuitModuleRegistry`(위상 정렬·순환 의존 거부·Fabric `suit:module` Entrypoint 탐색), `CapabilityRegistry`, `SuitCoreRuntime`(`ioScope`, `isShuttingDown`, `isProdMode`, fail-closed `SERVER_STARTING`, `SERVER_STOPPING` `managedBlock` 드레인).
  2. **Event Bus**: `SuitEventBus` (`ServerSyncEvent` 동기/취소 가능 + `DomainAsyncEvent` `ioScope` 비동기, `PlayerJoinedEvent`, `PlayerDisconnectedEvent`, `GuiBeforeOpenEvent`, `CombatActivityEvent`).
  3. **Entity / Polymer Registry**: `SuitContentRegistry` (네임스페이스 중복 등록 fail-fast, Polymer 아이템/블록 등록 유틸).
  4. **Persistent Data API**: `SuitPersistenceApi` (모듈별 `flyway_history_<module>` 실행기 + `LegacyFlywayMigrationBridge` + `DatabaseHandle`/`DatabaseManager`), `DynamicParameterRegistry`(`db/migration/core/V1` + 롤백 SQL), `StaleDeliveryMonitor`/`StaleDeliveryAuditor`/`StaleResolutionAction`, `SuitDataCodec`.
  5. **Permission / Ownership API**: `ActorIdentity`, `CombatTagTracker`, `CoreCombatTagMixin`(`suit-core.mixins.json`), `SuitPermissionApi`/`SuitOwnershipApi` SPI 포트.
  6. **Economy API**: `SuitEconomyApi`(`UsersTable`, `UserRepository`, `users FOR NO KEY UPDATE` 유틸), `InventoryDelivery`, `BalanceCommand`.
  7. **GUI / Interaction API**: `SuitGuiApi`(`GuiBeforeOpenEvent` 자동 발행 + `ServerSessionGuard` validated session 실행), `SuitTelemetryApi` 기본 토큰/채널 규격.
- [ ] `PlayerJoinListener`, `SuitConfigSubcommand`(`/suitcore config` + `/suit config` 위임 훅) 이관.
- [ ] PostgreSQL/Exposed/Flyway/HikariCP/Jackson/Polymer/sgui JiJ 번들을 `:suit-core`로 이전하고 `verifyCoreJarInJar` 태스크 구성.
- [ ] 단위·DB 테스트(`DatabaseConfigTest`, `DatabasePostgresIntegrationTest`, `InventoryDeliveryTest`, `ServerSessionGuardTest`, `ServerThreadSessionPostgresIntegrationTest`, 신규 Core 7대 API 테스트) 통과 확인.

### Wave 2: `:suit-social` · `:suit-zone` · `:suit-combat` · `:suit-vessel-core` · `:suit-mothership` 독립 JAR 전환
- [ ] `:social` → `:suit-social`: `SocialModuleBootstrap` (`suit:module`), `db/migration/social/V1~V3`(+롤백), `SuitPermissionApi` 구현 등록, `PartyManager` 틱 정리·접속 이벤트 자체 구독.
- [ ] `:zone-protection` + `:suit-game` 구역 집행 계층 → `:suit-zone`:
  - `ZoneEnforcementController`, `ZoneBoundaryGuard`, `ZoneWithdrawOnlyGuard`, `SuitProjectileOriginDuck`, `ZoneCommand`, **19종 `Zone*Mixin`**을 `:suit-zone`으로 이관(`suit-zone.mixins.json`, `prd.minecraft.suit.zone.mixin`).
  - `db/migration/zone/V1~V2`(+롤백, `zone.shield.coin_per_hp` 시드 포함).
  - `SuitFlightController`/`SuitCombatModeController` 직접 참조를 `CombatTagTracker` + 선택적 `ZoneSuitEnforcementHook` Capability로 대체.
- [ ] `:combat-ballistics` → `:suit-combat`: `CombatModuleBootstrap` 스캐폴딩 유지(`Stage 3` 미구현).
- [ ] `:suit-vessel-core` (함선/안전구역 공통 포트) + `:suit-mothership` (`MothershipSafezone` 가상 모선 브릿지 이관) 독립 JAR 생성.
- [ ] `:suit-social:test`, `:suit-zone:test`, `:suit-combat:test`, `:suit-mothership:test` 격리 PostgreSQL 전체 통과 확인.

### Wave 3: `:suit-economy` · `:suit-exosuit` 독립 JAR 분리 & `:suit-game` 모놀리스 해체
- [ ] `:suit-economy` 생성: `bazaar/`, `BazaarCommand`, `BazaarMarketGui`, `BazaarSettlementGui` 이관, `EconomyModuleBootstrap`, `db/migration/economy/V1~V2`(+롤백), `BazaarStaleDeliveryAuditor` 등록, `PlayerDisconnectedEvent` 구독, `SuitGuiApi` 적용(**`suit-exosuit` 의존 0**).
- [ ] `:suit-exosuit` 생성: `exosuit/`, `SuitArmoryGui`, `SuitCommand`(+`Armory`/`Blueprint`/`Cipher` 서브커맨드 + 코어 `/suit config` 위임), **5종 슈트 Mixin**(`ExosuitDamageMitigationMixin`, `ArmorSlotCipherMixin`, `EquippableSwapMixin`, `ServerGamePacketListenerCombatMixin`, `ServerPlayerDeathMixin`) 이관(`suit-exosuit.mixins.json`, `prd.minecraft.suit.exosuit.mixin`), `ExosuitModuleBootstrap`, `db/migration/exosuit/V1~V3`(+롤백), `ZoneSuitEnforcementHook` · `GuiBeforeOpenEvent` · `Suit/ArmoryStaleDeliveryAuditor` 등록(**`suit-economy` 의존 0**).
- [ ] `:suit-game` 제거 및 잔여 테스트를 소유 모듈로 재배치(총 45개 기존 스위트 100% 보존).
- [ ] `:suit-economy:test`, `:suit-exosuit:test` 격리 PostgreSQL 동시성·롤백 전체 통과 확인.

### Wave 4: `:suit-integration-tests` · `INV-MOD-001 ~ 003` 검증 · 배포 태스크(`assembleModules` / `verifyModuleJars`)
- [ ] 루트 Gradle 태스크 `assembleModules` (`build/distributions/modules/`에 8개 독립 JAR 집결) 및 `verifyModuleJars` (각 JAR `fabric.mod.json` `depends`/`entrypoints["suit:module"]`/`mixins`, 8개 JAR 간 Split Package 0건, `suit-core` JiJ 번들 검증) 작성.
- [ ] `:suit-integration-tests` 신규 통합 스위트 작성·실행:
  - `INV-MOD-001`: ① `core+social+zone` 단독 부트스트랩(`exosuit`/`economy` 미존재 시 무오류 및 PvP 전투 태그 정상 동작), ② `core+economy` 단독 부트스트랩(`exosuit` 미존재 시 GUI/정산/Stale 정상 동작), ③ 풀 8모듈 조합 시 선택 Capability(`ZoneSuitEnforcementHook`, `GuiBeforeOpenEvent`, `StaleDeliveryAuditor`) 자동 바인딩 검증.
  - `INV-MOD-002`: ① 부분집합(`core+social+zone`) 스키마 초기화 후 후행 모듈(`economy`, `exosuit`) 추가 기동 검증, ② 레거시 `V1 ~ V8_4` 실데이터 적재 스키마에 `LegacyFlywayMigrationBridge` 적용 시 100% 데이터 무손실 및 `flyway_history_<module>` 생성 검증, ③ 모듈별 롤백/재적용 검증.
  - `INV-MOD-003`: 위상 정렬 부트스트랩·순환 의존 fail-fast·PROD fail-closed·종료 `managedBlock` 드레인·크로스 모듈 전역 락 DAG 동시성 테스트.

### Wave 5: 탐색 도구·문서 동기화 및 최종 DoD 게이트
- [ ] [scripts/code_map.py](file:///home/antigravity/peurandel/suit/scripts/code_map.py)의 모듈 목록을 8개 독립 모듈(+통합 테스트)로 갱신.
- [ ] 활성 계획서(`.agent/plans/phase3m_existing_code_modular_refactor_plan.md` 저장 또는 완료 후 `.agent/history/plans/` 아카이브), [invariants.md](file:///home/antigravity/peurandel/suit/.agent/invariants.md)(`39/39 VERIFIED`), [STRUCTURE.md](file:///home/antigravity/peurandel/suit/STRUCTURE.md), [context.md](file:///home/antigravity/peurandel/suit/.agent/memory/context.md), [roadmap.md](file:///home/antigravity/peurandel/suit/.agent/plans/roadmap.md)(`Phase 3M` 선행 완료 → 다음 `Phase 3P Stage 3 :suit-combat`), [decisions.md](file:///home/antigravity/peurandel/suit/.agent/memory/decisions.md)(`ADR-017` 선행 구현 반영), [phases.md](file:///home/antigravity/peurandel/suit/.agent/history/phases.md), [README.md](file:///home/antigravity/peurandel/suit/README.md) 동기화.
- [ ] **최종 DoD 검증**:
  - `SUIT_TEST_DB_* ./gradlew test build assembleModules verifyModuleJars --no-daemon --rerun-tasks --warning-mode=summary` (**0 failed, 0 skipped, Kotlin 경고 0건**)
  - `git diff --check` 통과

---

## 6. 착수 전 확인 사항 (결정이 필요한 2가지)

1. **Git 브랜치 처리**: 현재 `feature/docs-modular-architecture-and-features` 브랜치에 방금 작성한 문서 변경(12개 파일)이 미커밋 상태로 있습니다. 이 문서 변경을 먼저 커밋한 뒤 같은 브랜치(또는 파생 `feature/phase3m-modular-jar-refactor` 브랜치)에서 코드 재편을 진행할까요?
2. **명령어 하위 호환**: `/suit config`는 기존 유저/테스트 호환을 위해 `suit-core`가 `/suitcore config`를 기본 등록하고 `suit-exosuit` 로드 시 `/suit config`로도 동일 연결하는 방식을 계획했습니다(기존 명령어 UX 100% 보존). 이대로 진행할까요?
