# Feature Spec: 모선 서비스별 거버넌스 모드 · Day-1 코어 루프 · 시스템 UX/디자인 철학 정렬 (`ADR-028`)

- **상태**: Implemented (`feature/adr028-governance-and-day1-ux`, merged with `origin/develop` @ `5100f51` PR #46 + Q1~Q6/전수 감사 하드닝 완결)
- **제약 준수**: **Java Mixin 총 33종 / 48 타깃 (`18 Java + 15 legacy Kotlin` · `0 @Redirect` · `0 @Overwrite` · `0` 리플렉션 — `VanillaCommandRegistryMixin`, `BrigadierCommandNodeMixin`, `TeamMsgCommandMixin`, `MsgCommandMixin` `@WrapMethod` 포함)** · Flyway `core V3` · `economy V4` · `mothership V6` · `news_quest V4` · `exosuit V6` (**총 `41` 마이그레이션 + `41` 롤백**) · 순수 JDBC `SuitTransaction` (`ADR-025`) · `INV-MOD-001` 3계층 DAG 엄수
- **선행 문서**: [AGENTS.md](../../AGENTS.md), [STRUCTURE.md](../../STRUCTURE.md), [architecture.md](../architecture.md), [invariants.md](../invariants.md), [design_language_spec.md](design_language_spec.md), [command_system_v2_spec.md](command_system_v2_spec.md), [decisions.md](../memory/decisions.md)

---

## 1. 목적 및 배경

1. **초기·저인구 운영 현실 반영 (`OPERATOR → SUPERVISED → COUNCIL`)**: 서비스 런칭 초기에는 모선 의회가 성립할 인구가 부족하고, 대규모 성장 후에도 일반 유저 집단은 경제·보안 파라미터에 대한 운영 전문성이 부족할 수 있다. 따라서 모선의 모든 핵심 공공 서비스를 **운영자 직할(`OPERATOR`)**, **의회 발의·운영자 승인(`SUPERVISED`)**, **의회 자치(`COUNCIL`)** 3단계로 서비스별(8개 도메인) 개별 전환할 수 있어야 하며, `SUPERVISED`에서는 직접 집행형 `CIVIC` 제재와 `COUNCIL` 국고 이벤트도 운영자 승인 없이는 차단된다. 긴급 상황에서는 **전역 마스터 스위치(`OPERATOR`)** 한 번으로 즉시 모든 모선 서비스를 운영자 통제로 되돌릴 수 있다.
2. **Day-1 코어 플레이 루프 보강 (`exosuit V6`, `mothership V6`, `news_quest V4`)**: 초기 접속 유저가 첫 화면에서 핵심 동선(`/menu`, `/quest`, `/hub`)을 즉시 안내받고, 스폰 설치형 Polymer 단말기(`suit:starter_core_terminal`, DB `suit_starter_core_grants`)에서 무료 초기 물리 코어를 1회(또는 운영자 부여분) 수령하며 모선 보급소(`/hub supply`)에서 2단계 무인플레 원장(`mothership_starter_deliveries`)을 통해 기본 부품·탄약을 구매해 워크벤치·전개 루프에 진입한다. 또한 미체결 바자 지정가 주문은 14일 TTL(`A-06`)로 자동 만료 환불되며, 퀘스트 미수령 반환 아이템은 `quest_delivery_refunds`(`news_quest V4`)로 보존된다.
3. **시스템 UX·소셜 차단·디자인 철학(`ADR-023`) 정렬**: 모든 모듈의 Player-facing UX를 "코드/DB 누출 0건 · 단일 ActionBar 우선순위 중재(`SuitTelemetryApi`) · 사운드/레이아웃 통일(`SuitUiSounds`, `SuitGuiLayout`) · 클릭 가능한 채팅 UX · 의미 중심 한글 라벨" 원칙으로 정렬하고, `/friend block|unblock|blocklist` · `SocialWhisperFilterPort` · `/ops config set` 민감 키 리다이렉트·행성 지상 한정 수리빔 공범 규칙을 완비한다.
4. **미사용 바닐라 커맨드 메모리 언로드 & 온디맨드 핫로드 (`INV-VCM-001`)**: `/execute`·`/me`·`/function`·`/data`·`/scoreboard` 등 서버에서 상시 사용하지 않는 바닐라 커맨드 서브트리를 부팅 시 `BrigadierCommandNodeMixin` 기반 in-place 제거로 Brigadier 메모리에서 언로드(`CommandDispatcher` 정체성·리다이렉트 보존)하고, 운영자가 필요할 때 `/ops vanilla` 관리 공간(CLI + 잠긴 9×6 GUI)을 통해 무중단으로 즉시 재로드/재언로드할 수 있도록 한다.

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
- [`MothershipService`](../../suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipService.kt)(`createTypedProposal`, `finalizeProposal`, `enactPassedProposal`):
  - `OPERATOR`: 비운영자 발의 차단(운영자 `isOperatorActor=true`만 통과).
  - `SUPERVISED`: 비운영자 발의 허용, 실행 모드를 `CouncilExecutionMode.OPS_MANUAL_REVIEW`로 강제해 가결 시 자동 집행하지 않고 `AWAITING_OPS_REVIEW` 큐에 적재.
  - `COUNCIL`: 비운영자 발의 + `AUTO_ENACT` 자동 집행 허용(단, `planets.law.*` 궤도 보안 법률 개정은 `INV-MSH-002` 불변조건에 따라 항상 `OPS_MANUAL_REVIEW` 유지). `finalizeProposal`·`enactPassedProposal`는 가결·집행 시점에 현재 거버넌스 모드를 실시간 재검증한다(`C-03`).
- `SUPERVISED` 직접 권한 제한(`Q2` / `H-01`): [`OpsSanctionService`](../../suit-ops/src/main/kotlin/prd/minecraft/suit/ops/OpsSanctionService.kt)의 비운영자 직접 `CIVIC` 제재와 `OpsEventSchedulerService`의 `EventHostTier.COUNCIL` 국고 이벤트는 `GovernanceMode.COUNCIL`에서만 직접 허용하며 `SUPERVISED`에서는 차단한다.
- [`SuitConfigCommand`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitConfigCommand.kt) (`H-02`): `sensitiveRedirectCommand`로 `mothership.governance.*`, `core.vanilla_commands.disabled`, `planets.orbital_security_enabled`의 `/ops config set` 직접 변경을 차단하고 `/ops governance`, `/ops vanilla`, `/ops planets security`로 안내한다.
- [`SuitGovernanceCommand`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitGovernanceCommand.kt): `/ops governance status`, `/ops governance master <per_service|operator> <사유>`, `/ops governance set <서비스|all> <operator|supervised|council> <사유>` (2단계 확인 `OpsConfirmRegistry` + 감사 로그), `/ops council veto|approve|reject`, `/ops hub move|security|config`.

---

## 3. Day-1 코어 루프 & 바자 14일 TTL (`core V3`, `economy V4`, `mothership V6`, `news_quest V4`, `exosuit V6`)

1. **신규 접속 온보딩 & 개인 설정 DB 영속화 (`core V3`)**:
   - [`UserRepository.upsertOnJoin`](../../suit-core/src/main/kotlin/prd/minecraft/suit/database/UserRepository.kt)의 `isFirstJoin` 플래그로 신규/복귀 환영 헤더 분기 및 [`CorePlayerJoinListener`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/event/CorePlayerJoinListener.kt) 클릭형 칩(`[메인 메뉴]` · `[초보자 퀘스트]` · `[모선 허브]`) 제공.
   - `player_ui_settings` 테이블로 `/settings` 반동 킥 토글(`PlayerSettingsStore`) DB 영속화 및 단조 `joinEpoch`(`expectedEpoch`) 기반 로그인/로그아웃 경합 가드 적용(`M-03`).
2. **모선 초기 보급소 (`StarterSupplyProviderPort`, `/hub supply`, `mothership V6`)**:
   - `:suit-core` [`StarterSupplyProviderPort`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/persistence/StarterSupplySpi.kt) SPI를 `:suit-exosuit`·`:suit-combat`·`:suit-storage`가 구현하고 [`MothershipStarterSupplyGui`](../../suit-mothership/src/main/kotlin/prd/minecraft/suit/mothership/MothershipStarterSupplyGui.kt)가 판매(`suit_core_mk1`은 `/hub supply`에서 제외).
   - 구매 금액은 `users` → `mothership_treasury('MAIN')`로 원자 이체하며 `mothership_starter_deliveries`(`mothership V6`, `DELIVERING → DELIVERED / REFUNDED`) 2단계 원장으로 실패·세션 종료 시 `STARTER_REFUND` 전액 환불 및 무중복(`INV-CONS-001`, `C-04`)을 보장한다.
3. **스타터 슈트 코어 교부 터미널 (`suit:starter_core_terminal`, `exosuit V6`, `Q3`/`Q3b`/`C-01`)**:
   - `suit_cores` DB 사전 등록 불변조건(`INV-CORE-ONCE`)을 유지한 채 `suit_starter_core_grants`·`suit_starter_core_grant_audit`(`STARTER_CORE_GRANT`)로 물리 코어 분실 시 재청구 가능한 [`StarterCoreTerminalBlock`](../../suit-exosuit/src/main/kotlin/prd/minecraft/suit/exosuit/StarterCoreTerminalBlock.kt)(`Items.BEACON` 투사) 및 `/ops suit starter-*` CLI를 제공한다.
   - `suit.starter_core.*` 동적 파라미터는 의회 거버넌스, `ResearchGate`, 커스텀 `part_id` 검증기로 보호한다.
4. **의뢰 보상/환불 3단계 원장 & 바자 14일 주문 TTL (`news_quest V4`, `economy V4`)**:
   - `quest_delivery_refunds`(`news_quest V4`) 및 [`QuestDeliveryRefundService`](../../suit-news-quest/src/main/kotlin/prd/minecraft/suit/newsquest/QuestDeliveryRefundService.kt)로 의뢰 지급/환불을 3단계 원장 복구하고 `QuestCommand.isExactPlainVanillaStack`으로 경매·납품 바닐라 아이템 판정을 정합화한다(`H-09`, `H-10`).
   - `economy V4`: `bazaar_orders.expires_at` (`bazaar.order_ttl_days`, 기본 `14`일) + 부분 인덱스 `idx_bazaar_orders_active_expires` + `EXPIRED` + `EXPIRE_BUY_REFUND`/`EXPIRE_SELL_RETURN` + 기초 원자재 10종. [`BazaarService.expireDueOrders`](../../suit-economy/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarOrderMatchingService.kt)가 `FOR UPDATE SKIP LOCKED`로 교착 없이 만료 처리한다(`INV-BAZ-TTL`).

---

## 4. 시스템 UX 및 디자인 철학 정렬

1. **ActionBar 단일 우선순위 중재 (`SuitTelemetryApi`)**:
   - `HudChannelPriority`: `CRITICAL_ALERT(100) > SHIELD_COMBAT(80) > EXOSUIT_TELEMETRY(50) > STATUS_PASSIVE(10)`.
   - 전체 프로덕션 코드의 직접 `player.sendOverlayMessage(...)` 호출을 [`SuitTelemetryApi.publishActionBar`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/gui/SuitGuiApi.kt)로 일원화(중재기 본체 제외 직접 호출 0건).
2. **TAB 헤더/푸터 2초(40틱) 무잠금 요약 (`SuitTabListUpdater`)**:
   - [`TabSummaryContributorPort`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/gui/SuitGuiApi.kt) (`SocialModule` 길드 태그 `order=10`, `ZoneProtectionModule` 주 보호구역 `order=20`, `PlanetsModule` 보안 등급 `order=30` — 비활성 시 미표시).
3. **일관된 `sgui` · 커맨드 UX · 소셜 차단 · 지상 공범 규칙 (`Q1`/`Q6`)**:
   - 모든 GUI에 `setLockPlayerInventory(true)`, `SuitGuiLayout.renderBottomBar`, `SuitUiSounds` 효과음, 빈 상태 안내 카드 및 바닐라 `Items.GLASS_PANE` 적용.
   - 전 모듈 루트 명령어(`/` bare 실행, `/... help`, Brigadier `.suggests(...)`, 클릭형 버튼) 완비, `/friend block|unblock|blocklist`(`SocialWhisperFilterPort` + `MsgCommandMixin` `@WrapMethod`, `Q6`/`M-06`), `SocialChatRouter` `§` 포맷 코드 제거(`M-05`).
   - [`PlanetsModule`](../../suit-planets/src/main/kotlin/prd/minecraft/suit/planets/PlanetsModule.kt): 수리빔 공범 처벌은 행성 지상(`!isMothershipInterior && !isOrbitalSpace && tier in {HIGH_SEC, LOW_SEC}`)에서 무법/적대 대상을 보조할 때만 발동한다(`Q1`/`C-02`).

---

## 4.5. 바닐라 커맨드 메모리 언로드 & 런타임 핫로드 관리 공간 (`INV-VCM-001`)

1. **비반사 Mixin & 제자리 CommandNode 변이 (`33`종 Mixin 체계)**:
   - [`VanillaCommandRegistryMixin`](../../suit-core/src/main/java/prd/minecraft/suit/core/mixin/VanillaCommandRegistryMixin.java)(@`Commands.<init>(CommandSelection, CommandBuildContext) RETURN`) 및 `BrigadierCommandNodeMixin` (`@Mixin(CommandNode.class)` · `SuitMutableCommandNodeDuck` — 비반사 제자리 `RootCommandNode` 변이로 `CommandDispatcher` 동일성·리다이렉트 보존, `H-03~H-06`)로 `.setAccessible(true)` 없이 커맨드 트리를 핫 스왑하고 `TeamMsgCommandMixin`(`H-07`)으로 `/teammsg`/`/tm` `CHAT_MUTE` 제재·`mc_teammsg` 감사를 적용한다.
2. **45종 관리 대상 / 27종 기본 언로드 / 18종 기본 유지 / 48종 보호**:
   - **기본 부팅 언로드 (`27`종)**: `advancement`, `bossbar`, `chase`, `compute`, `data`, `datapack`, `debug`, `dialog`, `execute`, `function`, `jfr`, `loot`, `me`, `perf`, `random`, `recipe`, `return`, `schedule`, `scoreboard`, `stopwatch`, `swing`, `tag`, `team`, `teammsg`(`tm`), `tick`, `trigger`, `waypoint`.
   - **기본 유지 관리 대상 (`18`종)**: `attribute`, `clone`, `damage`, `enchant`, `experience`(`xp`), `fetchprofile`, `fillbiome`, `forceload`, `item`, `locate`, `place`, `posteffect`, `ride`, `rotate`, `seed`, `setidletimeout`, `spreadplayers`, `transfer`.
   - **보호 코어 (`PROTECTED_CORE_COMMANDS`, `48`종)**: `stop`, `save-all`, `op`, `deop`, `kick`, `ban`, `whitelist`, `reload`, `help`, `msg`/`tell`/`w`, `say`, `gamemode`, `gamerule`, `give`, `teleport`/`tp` 등은 언로드 영구 차단.
   - **루트 리다이렉트 안전성**: `execute`·`return`(`rebuildRequiredForPointers=true`)은 활성 상태일 때 재빌드 시마다 새 루트 포인터를 보존·재구성해 구 루트 참조 누수를 차단한다.
3. **PostgreSQL 영속화 & `/ops vanilla` 관리 공간**:
   - `core V3`의 `core.vanilla_commands.disabled` (`STRING`, 최대 2,048자, `'none'` 센티넬)에 CSV 영속화하며 `CoreModuleBootstrap.onServerStarted` · `/ops vanilla` · `/ops config reload` 시 자동 동기화하고 온라인 플레이어에게 `ClientboundCommandsPacket`을 즉시 재전송한다(`/ops config set` 직접 변경은 `SuitConfigCommand.sensitiveRedirectCommand`가 차단).
   - [`SuitVanillaCommand`](../../suit-core/src/main/kotlin/prd/minecraft/suit/core/command/SuitVanillaCommand.kt): `/ops vanilla [gui|list|enable|disable|reset]` CLI, 잠긴 9×6 GUI (`VanillaCommandManagerGui` — 5대 카테고리 필터·상태 필터·단일 클릭 핫로드/언로드·`OpsConfirmRegistry` 2단계 초기화 확인), 및 `OpsCommand` `/ops` 대시보드 22번 슬롯 제공.

---

## 5. 추적성 매트릭스 (`Requirement / INV → 구현 → 테스트`)

| ID | 핵심 요구 / 불변조건 | 주요 구현 경계 | 검증 테스트 |
|---|---|---|---|
| **INV-GOV-001** | 모선 8대 서비스 3단계 모드(`OPERATOR`/`SUPERVISED`/`COUNCIL`) 무잠금 판정 및 전역 `OPERATOR` 마스터 비상 오버라이드 | `MothershipGovernanceRegistry`, `core V3` (`mothership.governance.*`), `SuitGovernanceCommand`, `SuitConfigCommand` | `MothershipGovernanceModeTest`, `SuitCommandSystemV2Test` |
| **INV-GOV-002** | `OPERATOR` 비운영자 발의 차단, `SUPERVISED` 직접 `CIVIC`/국고 이벤트 차단·`AWAITING_OPS_REVIEW`, `COUNCIL` 자동집행(가결/집행 실시간 재검증 · 궤도법률 `OPS_MANUAL_REVIEW`) | `MothershipService` (`createTypedProposal`, `finalizeProposal`, `enactPassedProposal`), `OpsSanctionService`, `OpsEventSchedulerService`, `MothershipCommand` | `MothershipGovernanceModeTest`, `OpsPostgresIntegrationTest`, `OrbitalSecurityAndCouncilPostgresIntegrationTest`, `MothershipPostgresConcurrencyIntegrationTest` |
| **INV-BAZ-TTL** | `bazaar_orders.expires_at` 14일 자동 만료 (`FOR UPDATE SKIP LOCKED`, 0 보관료 환불/에스크로 해제, 매칭·취소 경합 시 코인/아이템 100% 보존) | `economy V4`, `BazaarOrderMatchingService.expireDueOrders`, `BazaarSqlSupport.insertOrder`, `EconomyModuleBootstrap` 폴러 | `BazaarOrderTtlConcurrencyPostgresIntegrationTest`, `ModularJarArchitectureIntegrationTest` (`41` UP/DOWN/RE-UP) |
| **INV-VCM-001** | 바닐라 커맨드(`27` 기본 언로드 / `45` 관리 / `48` 보호) 비반사 제자리 변이·`/teammsg` 감사/제재·`/ops vanilla` 온디맨드 핫로드·PG 영속화(`core V3`) | `VanillaCommandRegistryMixin`, `BrigadierCommandNodeMixin`, `TeamMsgCommandMixin`, `SuitMutableCommandsDuck`, `SuitMutableCommandNodeDuck`, `VanillaCommandManager`, `SuitVanillaCommand`, `CoreModuleBootstrap` | `VanillaCommandManagerUnitTest`, `SuitMixinRegressionGameTest` (`auditAll33MixinsAnd15Modules`, `vanillaCommandManagerUnloadsAtBootAndHotReloads`) |
| **Day-1 · 코어 · 의뢰 · 보안 · 소셜** | `UserRepository.isFirstJoin`, `player_ui_settings` (`expectedEpoch` 가드), `/hub supply` 2단계 원장(`mothership V6`), `suit:starter_core_terminal`(`exosuit V6`), `quest_delivery_refunds`(`news_quest V4`), 지상 수리빔 공범, `/friend block` | `CorePlayerJoinListener`, `PlayerSettingsStore`, `MothershipStarterSupplyGui`, `StarterCoreTerminalBlock`, `QuestDeliveryRefundService`, `QuestCommand.isExactPlainVanillaStack`, `PlanetsModule`, `SocialWhisperFilterPort`, `MsgCommandMixin` | `StarterSupplyAndOnboardingTest`, `ArmoryCommitAtomicityPostgresIntegrationTest`, `AuditBatch3BazaarArmoryPostgresIntegrationTest`, `QuestContractPostgresConcurrencyIntegrationTest`, `DatabasePostgresIntegrationTest`, `PlanetarySecurityPolicyUnitTest`, `SuitMixinRegressionGameTest` (`auctionItemCodecAndEligibilityLiveStackRoundTrip`) |
| **시스템 UX / ActionBar** | `SuitTelemetryApi` 우선순위 중재(`sendOverlayMessage` 직접 호출 `0`건), `SuitTabListUpdater`, 전 모듈 한국어 로컬라이징·클릭형 버튼·도움말 | `SuitGuiApi`, `SuitTabListUpdater`, 15모듈 Command/GUI/Runtime 클래스 | `SuitTelemetryAndUxUnitTest`, `SuitCommandSystemV2Test` |
