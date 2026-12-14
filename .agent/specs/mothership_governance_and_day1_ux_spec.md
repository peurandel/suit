# Feature Spec: 모선 서비스별 거버넌스 모드 · Day-1 코어 루프 · 시스템 UX/디자인 철학 정렬 (`ADR-028`)

- **상태**: Implemented (`feature/adr028-governance-and-day1-ux`, merged with `origin/develop` @ `5100f51` PR #46)
- **제약 준수**: **바닐라 커맨드 메모리 언로드용 Thin-Shell Java Mixin `1`건 추가 (`VanillaCommandRegistryMixin`, PR #46 `MsgCommandMixin` 포함 총 `31`종 / `47` 타깃 · `0 @Redirect` · `0` 리플렉션)** · 최소 Flyway 마이그레이션 `2`건(`core V3`, `economy V4`, 총 `38` 마이그레이션 + `38` 롤백) · 순수 JDBC `SuitTransaction` (`ADR-025`) · `INV-MOD-001` 3계층 DAG 엄수
- **선행 문서**: [AGENTS.md](../../AGENTS.md), [STRUCTURE.md](../../STRUCTURE.md), [architecture.md](../architecture.md), [invariants.md](../invariants.md), [design_language_spec.md](design_language_spec.md), [command_system_v2_spec.md](command_system_v2_spec.md), [decisions.md](../memory/decisions.md)

---

## 1. 목적 및 배경

1. **초기·저인구 운영 현실 반영 (`OPERATOR → SUPERVISED → COUNCIL`)**: 서비스 런칭 초기에는 모선 의회가 성립할 인구가 부족하고, 대규모 성장 후에도 일반 유저 집단은 경제·보안 파라미터에 대한 운영 전문성이 부족할 수 있다. 따라서 모선의 모든 핵심 공공 서비스를 **운영자 직할(`OPERATOR`)**, **의회 발의·운영자 승인(`SUPERVISED`)**, **의회 자치(`COUNCIL`)** 3단계로 서비스별(8개 도메인) 개별 전환할 수 있어야 하며, 긴급 상황에서는 **전역 마스터 스위치(`OPERATOR`)** 한 번으로 즉시 모든 모선 서비스를 운영자 통제로 되돌릴 수 있어야 한다.
2. **Day-1 코어 플레이 루프 보강**: 초기 접속 유저가 첫 화면에서 핵심 동선(`/menu`, `/quest`, `/hub`)을 즉시 안내받고, 모선 보급소(`/hub supply`)에서 기본 슈트 코어·부품·탄약을 구매해 모선 워크벤치·전개 루프에 진입할 수 있으며, 미체결 바자 지정가 주문이 14일 TTL(`A-06`)로 보관료 손실 없이 자동 만료 환불·반환되도록 완결한다.
3. **시스템 UX 및 디자인 철학(`ADR-023`) 정렬**: 모든 모듈의 Player-facing UX를 "코드/DB 누출 0건 · 단일 ActionBar 우선순위 중재(`SuitTelemetryApi`) · 사운드/레이아웃 통일(`SuitUiSounds`, `SuitGuiLayout`) · 클릭 가능한 채팅 UX · 의미 중심 한글 라벨" 원칙으로 정렬한다.
4. **미사용 바닐라 커맨드 메모리 언로드 & 온디맨드 핫로드 (`INV-VCM-001`)**: `/execute`·`/me`·`/function`·`/data`·`/scoreboard` 등 서버에서 상시 사용하지 않는 바닐라 커맨드 서브트리를 부팅 시 Brigadier 메모리에서 언로드하고, 운영자가 필요할 때 `/ops vanilla` 관리 공간(CLI + 잠긴 9×6 GUI)을 통해 무중단으로 즉시 재로드/재언로드할 수 있도록 한다.

---

## 2. 모선 서비스별 거버넌스 전환 (`INV-GOV-001`, `INV-GOV-002`)

### 2.1. 8대 거버넌스 서비스 & 기본값 (`core V3`)
[`MothershipGovernanceRegistry`](../../suit-core/src/main/kotlin/prd/minecraft/suit/config/MothershipGovernanceRegistry.kt)는 `AtomicReference<SystemParameterSnapshot>` 위에서 무잠금 O(1)으로 유효 모드를 판정한다.

| 서비스 키 (`MothershipGovernanceService`) | 파라미터 키 (`system_parameters`) | 관할 범위 | 초기 기본값 |
|---|---|---|---|
| `bazaar` | `mothership.governance.mode.bazaar` | 바자 세율·일일 예산·TTL (`bazaar.*`) | `OPERATOR` |
| `auction` | `mothership.governance.mode.auction` | 경매 수수료·상한 (`auction.*`) | `OPERATOR` |
| `showroom` | `mothership.governance.mode.showroom` | 전시장 수수료·큐레이션 (`showroom.*`) | `OPERATOR` |
| `treasury_events` | `mothership.governance.mode.treasury_events` | 국고 이벤트 제안/집행 | `OPERATOR` |
| `safezone_armory` | `mothership.governance.mode.safezone_armory` | 안전구역·무기고·실드 파라미터 | `OPERATOR` |
| `civic_sanctions` | `mothership.governance.mode.civic_sanctions` | 시민 제재·사법 연계 (`civic`) | `OPERATOR` |
| `navigation_security` | `mothership.governance.mode.navigation_security` | 모선 이동·행성 보안·사면·법률 (`planets.law.*`) | `OPERATOR` |
| `council_appointments` | `mothership.governance.mode.council_appointments` | 의회 직책 임명 (`APPOINT_ROLE`)·일반 안건 | `OPERATOR` |

- **전역 마스터 스위치**: `mothership.governance.master_mode` (`PER_SERVICE` 기본 / `OPERATOR` 비상 잠금). `OPERATOR` 활성화 시 개별 서비스 원본 값(`COUNCIL`/`SUPERVISED`)을 보존한 채 모든 `effectiveMode(...)`가 즉시 `GovernanceMode.OPERATOR`를 반환한다.

### 2.2. 런타임 집행 및 운영자 직접 제어
- [`MothershipService.createTypedProposal`](../../suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipService.kt):
  - `OPERATOR`: 비운영자 발의 차단(운영자 `isOperatorActor=true`만 통과).
  - `SUPERVISED`: 비운영자 발의 허용, 실행 모드를 `CouncilExecutionMode.OPS_MANUAL_REVIEW`로 강제해 가결 시 자동 집행하지 않고 `AWAITING_OPS_REVIEW` 큐에 적재.
  - `COUNCIL`: 비운영자 발의 + `AUTO_ENACT` 자동 집행 허용(단, `planets.law.*` 궤도 보안 법률 개정은 `INV-MSH-002` 불변조건에 따라 항상 `OPS_MANUAL_REVIEW` 유지).
- [`SuitGovernanceCommand`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitGovernanceCommand.kt): `/ops governance status`, `/ops governance master <per_service|operator> <사유>`, `/ops governance set <서비스|all> <operator|supervised|council> <사유>` (2단계 확인 `OpsConfirmRegistry` + 감사 로그).
- `/ops council veto` / `approve` / `reject` 및 `/ops hub move|security|config` 운영자 직할 우회 경로 제공.

---

## 3. Day-1 코어 루프 & 바자 14일 TTL (`core V3`, `economy V4`)

1. **신규 접속 온보딩 & 개인 설정 DB 영속화 (`core V3`)**:
   - [`UserRepository.upsertOnJoin`](../../suit-core/src/main/kotlin/prd/minecraft/suit/database/UserRepository.kt)의 `isFirstJoin` 플래그로 신규/복귀 환영 헤더 분기 및 [`CorePlayerJoinListener`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/event/CorePlayerJoinListener.kt) 클릭형 칩(`[메인 메뉴]` · `[초보자 퀘스트]` · `[모선 허브]`) 제공.
   - `player_ui_settings` 테이블로 `/settings` 반동 킥 토글(`PlayerSettingsStore`) DB 영속화.
2. **모선 초기 보급소 (`StarterSupplyProviderPort`, `/hub supply`)**:
   - `:suit-core` [`StarterSupplyProviderPort`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/persistence/StarterSupplySpi.kt) SPI를 `:suit-exosuit`·`:suit-combat`·`:suit-storage`가 구현하고 `:suit-mothership` [`MothershipStarterSupplyGui`](../../suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipStarterSupplyGui.kt)가 동적 파라미터(`mothership.starter_supply.enabled`) 하에 판매.
   - 구매 금액은 `users` → `mothership_treasury('MAIN')`로 원자적 귀속되며, 인벤토리 만석 또는 세션 종료 시 즉시 전액 자동 환불(`STARTER_REFUND`)되어 `INV-CONS-001`을 보존한다.
3. **바자 14일 주문 TTL (`A-06`, `INV-BAZ-TTL`, `economy V4`)**:
   - `bazaar_orders.expires_at` (`bazaar.order_ttl_days`, 기본 `14`일) + 부분 인덱스 `idx_bazaar_orders_active_expires` + `EXPIRED` 주문 상태 + `EXPIRE_BUY_REFUND` / `EXPIRE_SELL_RETURN` 정산 사유 + 초기 10종 원자재 시드 추가.
   - [`BazaarService.expireDueOrders`](../../suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarOrderMatchingService.kt)가 `FOR UPDATE SKIP LOCKED`로 `users` 행 잠금 없이 배치 만료(`0` 보관료 환불/에스크로 해제)를 수행해 `instantBuy`/`instantSell`/`cancelOrder`와 교착 없이 공존한다.

---

## 4. 시스템 UX 및 디자인 철학 정렬

1. **ActionBar 단일 우선순위 중재 (`SuitTelemetryApi`)**:
   - `HudChannelPriority`: `CRITICAL_ALERT(100) > SHIELD_COMBAT(80) > EXOSUIT_TELEMETRY(50) > STATUS_PASSIVE(10)`.
   - 전체 프로덕션 코드의 직접 `player.sendOverlayMessage(...)` 호출을 [`SuitTelemetryApi.publishActionBar`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/gui/SuitGuiApi.kt)로 일원화(중재기 본체 제외 직접 호출 0건).
2. **TAB 헤더/푸터 2초(40틱) 무잠금 요약 (`SuitTabListUpdater`)**:
   - [`TabSummaryContributorPort`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/gui/SuitGuiApi.kt) (`SocialModule` 길드 태그 `order=10`, `ZoneProtectionModule` 주 보호구역 `order=20`, `PlanetsModule` 보안 등급 `order=30` — 비활성 시 미표시).
3. **일관된 `sgui` & 커맨드 UX (`SuitGuiLayout`, `SuitUiSounds`, Help/TAB)**:
   - 모든 GUI에 `setLockPlayerInventory(true)`, `SuitGuiLayout.renderBottomBar`, `SuitUiSounds` 효과음, 빈 상태 안내 카드 및 바닐라 `Items.GLASS_PANE` 적용.
   - 전 모듈 루트 명령어(`/` bare 실행, `/... help`, Brigadier `.suggests(...)`, 클릭형 `[수락]`/`[거절]`/`[찬성]`/`[반대]`/`[납부]` 버튼) 완비 및 내부 UUID/SQL/enum/백틱/영문 디버그 태그 노출 제거.

---

## 4.5. 바닐라 커맨드 메모리 언로드 & 런타임 핫로드 관리 공간 (`INV-VCM-001`)

1. **비반사 Mixin & Dispatcher 재구축**:
   - [`VanillaCommandRegistryMixin`](../../suit-core/src/main/java/prd/minecraft/suit/core/mixin/VanillaCommandRegistryMixin.java)(@`Commands.<init>(CommandSelection, CommandBuildContext) RETURN`) 및 [`SuitMutableCommandsDuck`](../../suit-core/src/main/java/prd/minecraft/suit/core/command/SuitMutableCommandsDuck.java)로 `.setAccessible(true)` 리플렉션 없이 `Commands.dispatcher` 스왑 및 `CommandBuildContext`·`CommandSelection`을 보관한다.
   - [`VanillaCommandManager.pruneDispatcher`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/command/VanillaCommandManager.kt)는 언로드 대상 리터럴/별칭을 제외한 새 `CommandDispatcher<CommandSourceStack>`를 구성해 기존 서브트리를 GC 가능 상태로 해제한다.
2. **45종 관리 대상 / 27종 기본 언로드 / 18종 기본 유지 / 48종 보호**:
   - **기본 부팅 언로드 (`27`종)**: `advancement`, `bossbar`, `chase`, `compute`, `data`, `datapack`, `debug`, `dialog`, `execute`, `function`, `jfr`, `loot`, `me`, `perf`, `random`, `recipe`, `return`, `schedule`, `scoreboard`, `stopwatch`, `swing`, `tag`, `team`, `teammsg`(`tm`), `tick`, `trigger`, `waypoint`.
   - **기본 유지 관리 대상 (`18`종)**: `attribute`, `clone`, `damage`, `enchant`, `experience`(`xp`), `fetchprofile`, `fillbiome`, `forceload`, `item`, `locate`, `place`, `posteffect`, `ride`, `rotate`, `seed`, `setidletimeout`, `spreadplayers`, `transfer`.
   - **보호 코어 (`PROTECTED_CORE_COMMANDS`, `48`종)**: `stop`, `save-all`, `op`, `deop`, `kick`, `ban`, `whitelist`, `reload`, `help`, `msg`/`tell`/`w`, `say`, `gamemode`, `gamerule`, `give`, `teleport`/`tp` 등은 언로드 영구 차단.
   - **루트 리다이렉트 안전성**: `execute`·`return`(`rebuildRequiredForPointers=true`)은 활성 상태일 때 재빌드 시마다 새 `dispatcher.root`로 재등록해 구 루트 참조 누수를 방지한다.
3. **PostgreSQL 영속화 & `/ops vanilla` 관리 공간**:
   - `core V3`의 `core.vanilla_commands.disabled` (`STRING`, 최대 2,048자, `'none'` 센티넬)에 CSV 영속화하며 `CoreModuleBootstrap.onServerStarted` · `/ops config set` · `/ops config reload` 시 자동 동기화하고 온라인 플레이어에게 `ClientboundCommandsPacket`을 즉시 재전송한다.
   - [`SuitVanillaCommand`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitVanillaCommand.kt): `/ops vanilla [gui|list|enable|disable|reset]` CLI, 잠긴 9×6 GUI (`VanillaCommandManagerGui` — 5대 카테고리 필터·상태 필터·단일 클릭 핫로드/언로드·`OpsConfirmRegistry` 2단계 초기화 확인), 및 [`OpsCommand`](../../suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsCommand.kt) `/ops` 대시보드 22번 슬롯 제공.

---

## 5. 추적성 매트릭스 (`Requirement / INV → 구현 → 테스트`)

| ID | 핵심 요구 / 불변조건 | 주요 구현 경계 | 검증 테스트 |
|---|---|---|---|
| **INV-GOV-001** | 모선 8대 서비스 3단계 모드(`OPERATOR`/`SUPERVISED`/`COUNCIL`) 무잠금 판정 및 전역 `OPERATOR` 마스터 비상 오버라이드 | `MothershipGovernanceRegistry`, `core V3` (`mothership.governance.*`), `SuitGovernanceCommand` | `MothershipGovernanceModeTest` |
| **INV-GOV-002** | `OPERATOR` 비운영자 발의 차단, `SUPERVISED` → `OPS_MANUAL_REVIEW`/`AWAITING_OPS_REVIEW`, `COUNCIL` 자동집행(궤도법률 `OPS_MANUAL_REVIEW` 불변) | `MothershipService.createTypedProposal`, `resolveGovernanceScope`, `MothershipCommand` | `MothershipGovernanceModeTest`, `OrbitalSecurityAndCouncilPostgresIntegrationTest`, `MothershipPostgresConcurrencyIntegrationTest` |
| **INV-BAZ-TTL** | `bazaar_orders.expires_at` 14일 자동 만료 (`FOR UPDATE SKIP LOCKED`, 0 보관료 환불/에스크로 해제, 매칭·취소 경합 시 코인/아이템 100% 보존) | `economy V4`, `BazaarOrderMatchingService.expireDueOrders`, `BazaarSqlSupport.insertOrder`, `EconomyModuleBootstrap` 폴러 | `BazaarOrderTtlConcurrencyPostgresIntegrationTest`, `ModularJarArchitectureIntegrationTest` (38 UP/DOWN/RE-UP) |
| **INV-VCM-001** | 바닐라 커맨드(`27` 기본 언로드 / `45` 관리 / `48` 보호) 부팅 시 Brigadier 메모리 언로드·루트 리다이렉트 재구축·`/ops vanilla` 온디맨드 핫로드·PG 영속화(`core V3`) | `VanillaCommandRegistryMixin`, `SuitMutableCommandsDuck`, `VanillaCommandManager`, `SuitVanillaCommand`, `SuitConfigCommand`, `CoreModuleBootstrap`, `OpsCommand` | `VanillaCommandManagerUnitTest`, `SuitMixinRegressionGameTest` (`auditAll31MixinsAnd15Modules`, `vanillaCommandManagerUnloadsAtBootAndHotReloads`) |
| **Day-1 온보딩 & 보급소** | `UserRepository.isFirstJoin`, `player_ui_settings` DB 영속화, `/hub supply` `StarterSupplyProviderPort` 국고 귀속·실패 자동 전액 환불 | `core V3`, `CorePlayerJoinListener`, `PlayerSettingsStore`, `MothershipStarterSupplyGui` | `StarterSupplyAndOnboardingTest`, `SuitTelemetryAndUxUnitTest` |
| **시스템 UX / ActionBar** | `SuitTelemetryApi` 우선순위 중재(`sendOverlayMessage` 직접 호출 `0`건), `SuitTabListUpdater`, 전 모듈 한국어 로컬라이징·클릭형 버튼·도움말 | `SuitGuiApi`, `SuitTabListUpdater`, 15모듈 Command/GUI/Runtime 클래스 | `SuitTelemetryAndUxUnitTest`, `SuitCommandSystemV2Test`, `rg sendOverlayMessage / GRAY_STAINED_GLASS_PANE` |
