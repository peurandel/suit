# Suit Stack Hardening & Before-vs-After Red-Team Audit Record (`2026-12-07`, `ADR-024`)

- **Baseline (`Before`)**: `develop` @ `3400638` (`Merge pull request #30 from peurandel/feature/command-system-v2`)
- **Target Branch (`After`)**: `feature/stack-audit-and-hardening` (`ADR-024` 스택 재검정·보안/스레드/Mixin/핫패스 하드닝 + Wave 4 Red-Team 전수 시정)
- **Methodology**:
  - **Stage 1 (Red-Team Domain Slices)**: 3개 병렬 읽기 전용 감사 슬라이스(`#37` Authz/Commands/DB/Discord, `#38` Combat Physics/Raycast/LagComp/Exosuit Perf, `#39` Zone/Storage/Exosuit/Mixins/sgui)가 `3400638` vs 작업 트리(`+3,654/-750`)를 MC `26.3` (`minecraft-server-deobf-26.3.jar`), `sgui 2.2.1+26.3`, `polymer-core 0.18.7+26.3`, OpenJDK `25.0.5.1` 바이트코드 수준에서 교차 검증
  - **Stage 2 (Chief Architectural Synthesis — `#40`)**: 전 항목 독립 재검증(오탐 `0`건)으로 **2 CRITICAL · 4 HIGH · 9 MEDIUM 결함(총 15건)** + **5건 Ponytail 과잉 설계 정리** 확정 및 테스트 사각지대(거짓 양성 GameTest 3건, Fake Executor 마스크 3건 등) 적발
  - **Stage 3 (Wave 4 Remediation & Clean DoD Gate — `#42`, `#45`, `#46`, `#51`)**: 3개 병렬 수정 워커 + `:suit-integration-tests` GameTest 보강 + 격리 PG 16 클린 DoD 게이트 통과
- **Final Status**: **15/15 Defects RESOLVED · 5/5 Ponytail Trims APPLIED · Clean DoD PASSED (`79 suites · 371/371 JUnit · 0 skipped · 0 deprecation warnings · 20/20 GameTests · 29/29 Mixins · 14 JARs · 32/32 Flyway UP/DOWN/RE-UP`)**

---

## 1. Before (`3400638`) vs After Red-Team Audit Findings & Resolution Matrix (15/15 RESOLVED)

### 1.1 CRITICAL (2/2 RESOLVED)

| ID | 대상 모듈 / 파일 | Before (`3400638`) vs After 결함 요지 | Wave 4 시정 내역 (`#42`, `#45`, `#46`, `#51`) | 검증 테스트 | Status |
|---|---|---|---|---|---|
| `RT-01` | `:suit-core` `LoadedChunkRaycast.kt`, `:suit-combat` `CombatWorldRuntime.kt` | MC `26.3` `Level.isLoaded(pos)`가 `isInValidBounds` (`minY..maxY`: Overworld `319`, Nether/End `255`)를 `hasChunk`보다 먼저 검사해, 고고도(`y >= 320`)·공허(`y < minY`)가 미로드 고체 벽으로 판정됨 → Exosuit 5종 광선 무장·채굴 레이저·`PHASE_BLINK`·고고도 HE 폭발 스플래시(0% 피해) 전면 파손 | `LoadedChunkRaycast.clipLoaded` 및 `isExplosionOccludedAlongSegment`를 `level.isOutsideBuildHeight(pos) \|\| level.isLoaded(pos)`로 수정(열린 하늘/공허는 공기 통과·수평 미로드 청크는 fail-closed); 스치는 모서리 `null` 폴백을 `projectCenterOntoSegment`로 교체 (`#42`, `#46`) | `SuitCoreApiUnitTest` (`y=325` 레이캐스트), `SuitMixinRegressionGameTest` (`highAltitudeRaycastAndExplosionWorkAboveBuildHeight`) | RESOLVED |
| `RT-02` | `:suit-storage` `ShulkerBoxNestingGuardMixin.java`, `ItemComponentStorageCodec.kt` | `isNestedStorageItem`이 비어 있는 프로토타입 기본 `DataComponents.CONTAINER=EMPTY` / `BUNDLE_CONTENTS=EMPTY`까지 차단해 바닐라 상자·호퍼·통·화로·발사기·제작기·선반·번들 등 ~45종 빈 아이템의 셜커 상자 호퍼/드로퍼 투입이 파손됨 | `isNestedStorageItem`이 실제 내용물이 있는 `CONTAINER`(`nonEmptyItems().hasNext()`), 비공백 `BUNDLE_CONTENTS`(`!isEmpty`), `CONTAINER_LOOT`, 비공백 `BLOCK_ENTITY_DATA`(`copyTagWithoutId()` — deprecation 0건), `suit_storage`만 중첩으로 판정하도록 수정 (`#45`, `#51`) | `NbtStorageBlockUnitTest`, `SuitMixinRegressionGameTest` (`shulkerBoxNestingGuardBlocksHopperAndDropper` — 빈 바닐라 5종 허용 + 중첩 차단) | RESOLVED |

### 1.2 HIGH (4/4 RESOLVED)

| ID | 대상 모듈 / 파일 | Before (`3400638`) vs After 결함 요지 | Wave 4 시정 내역 (`#42`, `#45`, `#46`, `#51`) | 검증 테스트 | Status |
|---|---|---|---|---|---|
| `RT-03` | `:suit-storage` `NbtStorageBlock.kt`, `:suit-exosuit` `SuitArmoryGui.kt`, `ArmorySoftwareGui.kt`, `ArmoryBlueprintGui.kt` | `sgui 2.2.1` 바이트코드상 `onAnyClick() == false`는 바닐라 `doClick`만 건너뛰고 `gui.click()` → 슬롯 `GuiCallback`을 무조건 실행함 → `THROW(Q)`/`SWAP(1~9/F)`로 무기고 Commit/출금 발동 및 `DENY` 종료 후 `ArmoryBlueprintGui` 슬롯 `9..26`/`50`/`51` 콜백 실행; 기존 GameTest 3건이 `gui.click(54/82/84)` no-op으로 거짓 양성 통과 | 4개 GUI 모두 `onAnyClick(...) = false`로 고정하고 `override fun click(...)` 선두에서 `!isOpen`·단일 `evaluateBlockContainerAccess`·`isEditable`·`SuitArmoryGui.isAllowedClickAction(ContainerInput)`(`PICKUP`/`QUICK_MOVE` 전용)·하단 `WITHDRAW_ONLY` 입금 차단을 `super.click(...)` 이전에 집행; 모든 콜백에 `isOpen && isEditable` 가드 적용 (`#45`, `#46`, `#51`) | `SuitArmoryAndWeaponTest`, `SuitMixinRegressionGameTest` (실제 클릭·`THROW`/`SWAP`·`DENY` 후 콜백 차단 라이브 검증) | RESOLVED |
| `RT-04` | `:suit-core` `SuitCommandSystem.kt` | `/ops`에서 의회/사법관을 제거하고 `/hub council`로 이관했으나 `L778` 조건에 `hubCouncilBranches.isNotEmpty()`가 누락되어 `:suit-mothership`·`:suit-research` 미로드 시 `/hub` 자체가 미등록되어 `INV-MOD-001` 격리 위반 및 시민 거버넌스 100% 차단(테스트 3건이 가짜 `setHubCouncilRootExecutor { 1 }`로 은폐) | `L790` 조건에 `\|\| hubCouncilBranches.isNotEmpty()` 추가, 루트 실행기 부재 시 `/hub council`을 `sendSmartUsage(councilNode)`로 폴백, 테스트 3건의 가짜 executor 마스크 제거 (`#42`) | `SuitCommandSystemV2Test`, `DatabasePostgresIntegrationTest`, `OpsPostgresIntegrationTest` | RESOLVED |
| `RT-05` | `:suit-core` `SuitCorePermCommand.kt` | `requiresOwnerForMutation`이 `command:suit.*`, `command:grim.*`/`grim.exempt`/`chunkyborder.*`, `server:global#banned` (오너 차단 DoS), `command:*#deny @ staff_owner`, 위임된 비관리자 `suit.ops.perm`의 `server:*`/`mothership:*` 변조를 차단하지 못함 | `requiresOwnerForMutation`을 정규화하여 `server:global#*`, `command:(*\|suit.*\|suit.owner*\|suit.ops.perm*\|suit.ops.config.admin*\|grim.*\|grim.exempt*\|grim.nosetback*\|grim.nomodifypacket*\|chunkyborder.*\|chunkyborder.bypass*)`, 오너/스태프/와일드카드 대상 `deny`를 `staff_owner` 전용으로 잠금; 비관리자 위임 `suit.ops.perm`의 `server:*`/`mothership:*` 변경 차단 (`#42`) | `ZanzibarEvaluatorUnitTest`, `SuitCommandSystemV2Test` | RESOLVED |
| `RT-06` | `:suit-zone` `ZoneEnforcementController.kt` | `UseItemCallback`이 `LoadedChunkRaycast.clipLoaded`의 수평 미로드 경계 합성 `BLOCK` 히트에 대해 `!level.isLoaded(hitPos)`를 검사하지 않아 야생 경계에서 `PASS` 반환 → 바닐라 `BucketItem`/`BoatItem`의 `level.clip`이 동기 청크 로드 및 구역 내부 배치 우회 유발 | `HitResult.Type.BLOCK` 분기 직후 `if (!level.isOutsideBuildHeight(hitPos) && !level.isLoaded(hitPos)) return@register InteractionResult.FAIL` 추가 (`#45`) | `SuitMixinRegressionGameTest` (`highAltitudeRaycastAndExplosionWorkAboveBuildHeight` 수평 미로드 경계 차단 포함) | RESOLVED |

### 1.3 MEDIUM (9/9 RESOLVED)

| ID | 대상 모듈 / 파일 | Before (`3400638`) vs After 결함 요지 | Wave 4 시정 내역 (`#42`, `#45`, `#46`) | 검증 테스트 | Status |
|---|---|---|---|---|---|
| `RT-07` | `:suit-combat` `CombatWorldRuntime.kt` | `recoilNonEmpty` 스냅샷을 플레이어 루프 이전에 평가해 `tickPlayerHeldWeapon`에서 누적된 반동이 +1틱(50ms) 지연 플러시됨 | `tickAndFlushPlayerRecoil` + `pollPendingRecoilForFlush`로 분리해 발사 직후 같은 틱에 반동 플러시 (`#46`) | `CombatBallisticsV2Test` | RESOLVED |
| `RT-08` | `:suit-combat` `CombatWorldRuntime.kt` | `traverseDda`에서 `0 < \|d\| <= 1e-9`가 정수 경계를 가로지를 때 `step=0`이 되어 `endX/Y/Z` 미도달로 2~3블록 오버슈트 및 동일 복셀 중복 `BlockObstacle` 과금 발생 | `step == 0` 축의 `end*`를 현재 복셀로 클램핑하고 `end*` 도달 시 `tMax* = +Inf`로 고정해 오버슈트·중복 복셀 원천 제거 (`#46`) | `CombatBallisticsV2Test` (`traverseDda` `1e-9` 경계) | RESOLVED |
| `RT-09` | `:suit-combat` `CombatWorldRuntime.kt` | `HeldSession.customDataRef ===` 고속 경로가 `CombatRuntime.definitionRegistry.snapshot()`을 재확인하지 않아 `/ops combat reload`로 제거·갱신된 무기가 슬롯 교체 전까지 계속 발사됨 | `HeldSession`에 `registrySnapshotRef`를 캐싱해 양 고속 경로에서 `===` 비교, 리로드 시 즉시 세션 무효화 (`#46`) | `CombatBallisticsV2Test` (`/ops combat reload` 무효화) | RESOLVED |
| `RT-10` | `:suit-combat` `CombatWorldRuntime.kt`, `WeaponStateMachine.kt` | Exosuit 전투 모드 진입 시 `cancelHeldSessionTriggerAndCharge`가 재장전 취소·`adsActive` 초기화·세션 제거를 누락해 전투 모드 중 무료 벽시계 재장전 완료 및 `drawTimeMs` 생략 악용 가능 | `saveSwapLockouts` 선저장 → `cancelReload()` → `clearAds()` → 스택 동기화 → `heldSessions` 제거(복귀 시 `drawTimeMs` 강제) (`#46`) | `CombatBallisticsV2Test`, `SuitMixinRegressionGameTest` (`drawTimeMs=400ms` 1L 차단 / `>=9L` 발사) | RESOLVED |
| `RT-11` | `:suit-core` `DimensionKeyCache.kt` | 강한 키 무제한 `ConcurrentHashMap`이 MC `26.3` `ResourceKey.VALUES`(`weakValues`) 약한 인터닝을 무력화해 임시 차원 영구 누수 유발 | Guava `MapMaker().weakKeys().makeMap()`으로 전환 (`#42`) | `SuitCoreApiUnitTest` | RESOLVED |
| `RT-12` | `:suit-core` `FabricPermissionsBridge.kt`, `SuitAuthzApi.kt`, `SuitCorePermCommand.kt`, `core V3` | `PRIVILEGED_ROOTS`에 CBT 모드(`styledchat`, `styledplayerlist`, `voicechat.admin`) 누락, 광범위 `"suit"` 오차단 위험, `core V3` `staff_moderator`의 `ledger.commands.page` 누락, 명령 튜플 대소문자 불일치 쓰기, `buildCommandCandidates` 점 포함 노드 `.*` 확장 부작용 | `PRIVILEGED_ROOTS`를 `suit.ops`/`suit.owner`/`suit.dev` + `styledchat`/`styledplayerlist`/`voicechat.admin`으로 정밀화, `core V3`에 `ledger.commands.page` (`0312`) 추가(`0304` 중복 제거), `command` 쓰기 소문자 정규화, `"$node.*"` 확장을 점 미포함 루트로 한정 (`#42`) | `ZanzibarEvaluatorUnitTest`, `DatabasePostgresIntegrationTest`, `ModularJarArchitectureIntegrationTest` (`32/32`) | RESOLVED |
| `RT-13` | `:suit-core` `DatabaseManager.kt` | `DatabaseHandle.dbDispatcher = Dispatchers.IO.limitedParallelism(maxPoolSize)`가 대기 코루틴을 HikariCP 앞에서 무제한 큐잉해 `connectionTimeout = 10_000L` 부하 차단 및 `suit_db_pool_waiting_threads` 메트릭을 무력화함 | `dbQuery`/`readOnlyJdbc`를 `withContext(Dispatchers.IO)`로 원복해 HikariCP `connectionTimeout`과 풀 대기 텔레메트리 복원 (`#42`) | `DatabasePostgresIntegrationTest`, `SuitMetricsAndAlertSpiTest` | RESOLVED |
| `RT-14` | `:suit-discord` `DiscordHttpClient.kt`, `DiscordModule.kt`, `DiscordIntegrationTest.kt` | `DiscordRestClient.close()`가 서버 스레드에서 무제한 `HttpClient.close()`(`awaitTermination(1d)` 루프)를 동기 호출할 잠재적 `INV-THR-001` 위험 및 테스트 클라이언트 미해제 | `DiscordRestClient.shutdownNow()` 추가, 서버 종료 훅에서 `shutdownNow()`만 동기 실행하고 `close()`는 데몬 스레드에서 비동기 완료; 테스트 클라이언트 `.use {}` 적용 (`#42`) | `DiscordIntegrationTest` | RESOLVED |
| `RT-15` | `:suit-exosuit` `SuitArmoryGui.kt`, `SuitCommand.kt`; `:suit-zone` `ZoneEnforcementTicker.kt`; `:suit-combat` `CombatWorldRuntime.kt`, `LagCompensationBuffer.kt`; `:suit-core` `SuitCommandSystem.kt`; `:suit-ops` `OpsCommand.kt`; `:suit-mothership` `MothershipCommand.kt`; `:suit-social` `SocialCommand.kt` | 보조 생명주기·UX 회귀 모음: `SuitArmoryGui.open()` 도달/구역 검증 누락, `clearAllState()` 시 `shieldBarStates` 누수 및 리스폰 BossBar 0.5초 깜빡임, `steppingProjectiles` `try/finally` 누락, `LagCompensationBuffer.EntityRing` `@Synchronized` 제거 및 비정렬 동시각 브래킷 이동, `HelpTier.COUNCIL` 주제 0건·위임 유저 `/ops` 도움말 차단·`/help` redirect 미추적, `/ops suit mint`·`/ops sanction` 확인 전 선검증 누락, `/guild invite` 초대자 퇴장 시 대상 알림 유실 | `SuitArmoryGui.open()` 8블록 도달·`evaluateBlockContainerAccess != DENY` 선검사; `ZoneEnforcementTicker.clearState()` 호출 및 `addPlayer` 이전 stale 제거; `steppingProjectiles` `try/finally { batch.clear() }`; `EntityRing` `@Synchronized` + `[prev, S]` 좌브래킷 복원; `HelpTier.COUNCIL` `"council"` 주제·노드 위임 `/ops` 도움말·`/help` redirect 체인 추적; `/ops suit mint`·`/ops sanction` 사전 검증; `/guild invite` 대상 알림 독립 `server.execute` (`#42`, `#45`, `#46`) | `SuitArmoryAndWeaponTest`, `CombatBallisticsV2Test`, `SuitCommandSystemV2Test`, `OpsPostgresIntegrationTest`, `SuitMixinRegressionGameTest` | RESOLVED |

---

## 2. Ponytail Complexity Trims & Rollbacks (5/5 APPLIED)

1. **`NbtStorageCodec.sealToDropItems` `CUSTOM_NAME` 베이크 철회 (`#45`)**: Polymer `modifyClientTooltip` 호출을 줄이지 못하면서 모루 사전 입력·기울임·이름 손실 부작용만 유발하므로 제거하고, 128-슬롯 `WeakReference<CustomData>` 참조 동일성 캐시만 유지.
2. **`ShulkerBoxNestingGuardMixin` bare `@Override canPlaceItem` 제거 (`#45`)**: `RandomizableContainerBlockEntity` 상속 및 `Container.canPlaceItem` 덮어쓰기(타 모드 충돌·향후 MC 업그레이드 위험)를 제거하고 `@Inject(method = "canPlaceItemThroughFace", at = @At("HEAD"), cancellable = true)` 단일 훅으로 간결화.
3. **레거시 NBT 잔여 데드코드 정리 (`#45`, `#46`, `#51`)**: `NbtStorageBlockEntity`·`ArmoryStationBlockEntity`의 미사용 `output.discard(ROOT_KEY)` 및 데드 `ROOT_KEY` 제거(`PersistedArmoryWorkspace.toCompoundTag`/`fromCompoundTag`는 GameTest 호환 검증용 유지), `ItemComponentStorageCodec.kt`의 deprecated `getUnsafe()`를 `copyTagWithoutId()`로 교체해 deprecation 경고 `0`건 달성.
4. **`DatabaseHandle.dbDispatcher` 롤백 (`#42`)**: `limitedParallelism(maxPoolSize)` 래퍼를 철회하고 `Dispatchers.IO` + HikariCP 네이티브 큐/타임아웃(`10s`)/`threadsAwaitingConnection` 메트릭 단일 체계로 단순화.
5. **`sgui` 정책 평가·테스트·V3 시드 중복 제거 (`#42`, `#45`, `#46`, `#51`)**: `override fun click(...)` + 공용 `SuitArmoryGui.isAllowedClickAction(ContainerInput)`으로 클릭당 2~4회 중복 `evaluateBlockContainerAccess`를 1회로 단일화; 중복 `executeAutoFillWithAccess` 테스트·원시 `.class` 바이트 문자열 테스트·가짜 `setHubCouncilRootExecutor` 마스크 3건·`core V3` 중복 튜플 `0304`(`chunky.command.border`) 제거.

---

## 3. Requirement / `INV-*` → Code & SQL Boundary → Test Traceability

| Requirement / `INV-*` | 구현 함수 · SQL · Mixin 경계 | 검증 테스트 |
|---|---|---|
| `INV-AUTHZ-001` · `INV-AUTHZ-002` | `core V3` (`V3__seed_external_mod_zanzibar_permissions.sql` + `V3__rollback.sql`, 11 튜플), `FabricPermissionsBridge.PRIVILEGED_ROOTS` (`TriState.FALSE`), `SuitAuthzEngine.buildCommandCandidates`, `SuitCorePermCommand.requiresOwnerForMutation` + 소문자 쓰기 정규화 | `ZanzibarEvaluatorUnitTest`, `ZanzibarPostgresIntegrationTest`, `SuitCommandSystemV2Test`, `DatabasePostgresIntegrationTest`, `ModularJarArchitectureIntegrationTest` |
| `INV-MOD-001` · `INV-OPS-001` | `SuitCommandSystem` (`/ops` 스태프 전용 vs `/hub council` `hubCouncilBranches.isNotEmpty()` 독립 등록 + `HelpTier.COUNCIL` + `/help` redirect 추적), `OpsCommand` 사전 검증, `SuitCommand` `/ops suit mint` 사전 검증 | `SuitCommandSystemV2Test`, `OpsPostgresIntegrationTest`, `SuitArmoryAndWeaponTest`, `ModularJarArchitectureIntegrationTest` |
| `INV-THR-001` · `INV-THR-002` · `INV-THR-003` | `LoadedChunkRaycast.clipLoaded` (`isOutsideBuildHeight \|\| isLoaded`), `ZoneEnforcementController` `UseItemCallback` 미로드 fail-closed, `DimensionKeyCache` (`weakKeys`), `DatabaseHandle` (`Dispatchers.IO` + HikariCP), `CombatDamageContext` (nullable `ThreadLocal`), `DiscordRestClient.shutdownNow()`, `SocialCommand` 대상 알림 분리 | `SuitCoreApiUnitTest`, `DatabasePostgresIntegrationTest`, `DiscordIntegrationTest`, `CombatBallisticsUnitTest`, `SuitMixinRegressionGameTest` (`highAltitudeRaycastAndExplosionWorkAboveBuildHeight`) |
| `INV-STR-003` | `ItemComponentStorageCodec.isNestedStorageItem` (비공백 `CONTAINER`/`BUNDLE_CONTENTS`/`BLOCK_ENTITY_DATA` `copyTagWithoutId()`), `ShulkerBoxNestingGuardMixin` (`@Inject canPlaceItemThroughFace`), `NbtStorageCodec` 128-슬롯 `WeakReference<CustomData>` 캐시 | `ItemComponentStorageCodecTest`, `NbtStorageBlockUnitTest`, `SuitMixinRegressionGameTest` (`shulkerBoxNestingGuardBlocksHopperAndDropper`) |
| `INV-ZONE-001` · `INV-ZONE-002` · `INV-ZONE-005` · `INV-PART-CONSERVATION` | `SuitGuiApi.evaluateBlockContainerAccess`, 4개 `sgui` `override fun click(...)` + `SuitArmoryGui.isAllowedClickAction` + `SuitArmoryGui.open()` 8블록 도달/구역 선검사, `Zone*Mixin` 4종 `@WrapOperation` + 호퍼 `priority=500`, `ZoneEnforcementTicker` (`syncVelocity=true`, `clearState`, stale 선제거) | `ZoneMixinAndWithdrawGuardTest`, `SuitArmoryAndWeaponTest`, `ArmoryStationPersistenceTest`, `SuitMixinRegressionGameTest` (`WITHDRAW_ONLY`/`THROW`/`SWAP`/post-`DENY` 라이브 클릭 검증) |
| `INV-CMB-003` · `INV-CMB-004` · `INV-CMB-006` · `INV-CMB-007` · `INV-COMBAT-HUD-SAFE` | `CombatWorldRuntime` (`isExplosionOccludedAlongSegment` `isOutsideBuildHeight`, `traverseDda` `step==0` 클램핑, `HeldSession.registrySnapshotRef`, `tickAndFlushPlayerRecoil`, `try/finally { batch.clear() }`, 전투 모드 재장전/ADS 취소 및 세션 제거), `LagCompensationBuffer.EntityRing` (`@Synchronized` + 좌브래킷), `ServerGamePacketListenerCombatMixin` (`ackBlockChangesUpTo`), `SuitWeaponController` (`syncVelocity=true`) | `CombatBallisticsV2Test`, `CombatBallisticsUnitTest`, `CombatPipelineIntegrationTest`, `SuitMixinRegressionGameTest` (전투 모드 은닉 총기 차단 + `drawTimeMs` + 고고도 HE 폭발) |
| `INV-MOD-002` · `INV-DSC-001` · `ADR-024` | 14도메인 32 마이그레이션 + 32 롤백 SQL (`core V3`, `combat V2`, `ops V1`, `discord V1` 포함), `DiscordRestClient.sendAsync` / `shutdownNow()`, `ops/scripts/backup-dual-store.sh` (`--exclude='world/ledger.sqlite*'`), `ops/DR_RUNBOOK.md`, `ops/docker-compose.prod.yml` | `ModularJarArchitectureIntegrationTest`, `DiscordIntegrationTest`, 격리 `suit_dryrun_32` 32/32 UP/DOWN/RE-UP 드라이런, `bash -n`, `git diff --check` |

---

## 4. Final Verified Clean DoD Matrix (`#51`)

- **실행 환경**: OpenJDK `25` + 격리 PostgreSQL `16` (`SUIT_TEST_DB_*` 전용, `SUIT_DB_URL` 미설정 검증)
- **Clean Gradle DoD**:
  - 명령: `./gradlew clean test build assembleModules verifyModuleJars runGameTest --no-daemon --warning-mode=summary`
  - 결과: **BUILD SUCCESSFUL** (`7m 13s`, 129 actionable tasks)
  - **JUnit**: **15개 모듈 79개 스위트 · 371/371 통과 · 0 failed · 0 errors · 0 skipped · 0 deprecation warnings**
    - 모듈별: `:suit-combat` 4/29 · `:suit-core` 9/48 · `:suit-discord` 1/3 · `:suit-economy` 8/31 · `:suit-exosuit` 15/80 · `:suit-guild-ships` 1/3 · `:suit-integration-tests` 19/79 · `:suit-mothership` 2/6 · `:suit-news-quest` 1/7 · `:suit-ops` 1/4 · `:suit-research` 1/4 · `:suit-social` 4/20 · `:suit-storage` 3/15 · `:suit-vessel-core` 2/2 · `:suit-zone` 8/40
  - **Headless Server GameTest**: **20/20 통과** (`9.505s`, `All 20 required tests passed`)
  - **Mixin Audit**: **29/29 Mixins 전수 감사 통과** (`suit-core` 1 · `suit-zone` 20 · `suit-combat` 2 · `suit-storage` 1 · `suit-exosuit` 5; `@Redirect` 0건 · `@WrapOperation` 4건 · 호퍼 `priority = 500`)
  - **Module JARs & JiJ**: `verifyCoreJarInJar` **13개 JiJ JAR** 통과 · `verifyModuleJars` **14개 독립 Fabric JAR** 통과 (**1,289 클래스 · 40 고유 패키지 · 0 split packages**)
- **격리 32-SQL Flyway 드라이런 (`suit_dryrun_32`)**:
  - `UP`: **32/32** (`68 tables, 172 indexes`, 0 errors)
  - `DOWN` (역 DAG + 역버전): **32/32** (`0 tables, 0 sequences, 0 indexes`, 0 errors)
  - `RE-UP`: **32/32** (`68 tables, 172 indexes`, 0 errors)
  - 정리: `DROP DATABASE suit_dryrun_32` 완료 (잔여 `0`)
- **정적 위생 점검**:
  - `bash -n ops/scripts/backup-dual-store.sh` — **OK**
  - `git diff --check` — **OK**

---

## 5. Final Sign-Off Audit (Wave 4.5)

Wave 4 클린 DoD(`#51`) 이후 3개 독립 읽기 전용 감사 에이전트가 `3400638..WORKTREE` 전 영역을 최종 교차 검증하고, 적발된 **3 HIGH 코드 결함 + 3 MINOR 문서 불일치**를 최소(Ponytail) 패치로 즉시 해소했다.

### 5.1 읽기 전용 감사 슬라이스 요약
- **`audit-final-core` (`#59`)**: `:suit-core`·`:suit-ops`·`:suit-mothership`·`:suit-social`·`:suit-discord` 감사 — 7개 항목(`SuitCommandSystem`, `FabricPermissionsBridge`+`core V3`, `LoadedChunkRaycast`, `DimensionKeyCache`, `DatabaseManager`, `DiscordHttpClient`/`DiscordModule`, `Ops`/`Mothership`/`SocialCommand`) **VERIFIED CLEAN**, `SuitCorePermCommand.kt` 잔여 권한 우회 **3 HIGH** 적발.
- **`audit-final-game` (`#58`)**: `:suit-zone`·`:suit-storage`·`:suit-combat`·`:suit-exosuit`·`:suit-integration-tests` 감사 — **0 BLOCKER**, 6개 전 영역(Shulker 중첩 가드, `sgui 2.2.1` 4종 `click()` 게이팅, 구역·BossBar, 전투 런타임/`traverseDda`/`LagCompensationBuffer`, 명령어·무기고 BE, 테스트 진실성) **VERIFIED CLEAN** (비차단 LOW 참고 5건).
- **`audit-final-docs` (`#57`)**: 문서·운영 파일 16종 감사 — **0 BLOCKER**, 수치/링크(`126/126`)/`core V3` 11 튜플/Wave 3 롤백 정합/Docker Compose·`backup-dual-store.sh` **VERIFIED CLEAN**, **3 MINOR** 문서 불일치 적발.

### 5.2 시정 내역 (`#60`)
- **3 HIGH (`SuitCorePermCommand.kt`, `SuitCommandSystemV2Test.kt`)**:
  1. **와일드카드·상위 접두사 및 `command` 관계 잠금**: `requiresOwnerForMutation`이 모든 `server:*` 네임스페이스, `command:*`의 비-`execute`/`deny` 관계(`command:grp.x#m`), 모든 `*` 포함 노드(`*`, `suit.*`, `suit.ops.*`, `suit.ops.config.*`, `spark.*`, `ledger.*`, `grim.*`, `chunkyborder.*` 등), 오너 전용 루트(`suit.owner`, `suit.dev`, `suit.ops.perm`, `suit.ops.config.admin`, `styledchat`, `styledplayerlist`, `voicechat.admin`, `chunkyborder`, `grim` 단 `grim.alerts` 제외)를 `staff_owner` 전용으로 강제.
  2. **비관리자 네임스페이스 격리 & MAC 비-상승 규칙**: `canModifyTuple`이 비관리자 위임 `suit.ops.perm` 보유자의 변경을 `ns == "command"`로 한정(`zone:*`/`guild:*`/`mothership:*` 차단)하고, `staff_admin` 및 위임 보유자 모두 `FabricPermissionsBridge.isPrivilegedPermission(id)` 노드에 대해 `SuitCommandAuthz.canExecuteNode(source, id)` 보유를 필수 요구(`ledger.admin`, 미보유 `spark.profiler` 등 차단). `normalizeObject`도 `user`/`server`/`mothership`/`command` 소문자 정규화로 `normalizeSubject`와 통일하고, 한국어 `denialMessage`를 오너 전용·네임스페이스·미보유 권한 노드로 분기.
  3. **유저셋·오너 대상 DoS 차단 (전 네임스페이스·전 관계)**: `isOwnerTargetSubject`가 `norm.relation != null`(모든 유저셋), `user:*`, `staff_owner` 보유 주체를 차단하며 `requiresOwnerForMutation`에서 `deny` 한정 없이 전 관계(`execute` 회수 `server:global#staff_admin`, `deny` `server:global#event_host`·`command:grp.x#m`, `mothership:main#exiled @ user:<ownerUuid>`)에 일괄 적용.
- **3 MINOR (문서 정합)**:
  1. `.agent/specs/system_design_v2.md` §9 `CBT 15종 린 스택` 표에 필수 기반 2종(`fabric-api`, `fabric-language-kotlin`) 명시(`2` 기반 + `13` 런타임 = `15`종 + 선택 `simple-voice-chat` 1종).
  2. `README.md` · `STRUCTURE.md` · `.agent/memory/context.md`의 명령어 리터럴 교정(`/ops breaker` → `/ops circuit`, 미존재 `/ops event` 제거, `/combat` → `/ops combat`, `/research` → `/hub research`, `/warp`는 `/hub` 루트 별칭으로 명시).
  3. `.agent/invariants.md` 구 테스트 클래스명(`AuditBatch3SocialPostgresTest`, `AuditBatch3ZonePostgresTest`) → `AuditBatch3ZoneSocialPostgresIntegrationTest`로 통일.

### 5.3 Wave 4.5 증분 검증 결과
- **명령**: `source "$HOME/.config/suit/test-db.env" && unset SUIT_DB_URL SUIT_DB_USER SUIT_DB_PASSWORD && ./gradlew test build assembleModules verifyModuleJars --no-daemon --warning-mode=summary`
- **결과**: **BUILD SUCCESSFUL** (`4m 45s`, `113 actionable tasks: 51 executed, 62 up-to-date`)
  - **JUnit**: **15개 모듈 79개 스위트 · 371/371 통과 · 0 failed · 0 errors · 0 skipped · 0 deprecation warnings** (모듈별 수치 §4와 동일)
  - **Headless Server GameTest**: **20/20 통과** (`9.004s`, `All 20 required tests passed`)
  - **Module JARs & JiJ**: `verifyCoreJarInJar` **13개 JiJ JAR** 통과 · `verifyModuleJars` **14개 독립 Fabric JAR** 통과 (**1,289 클래스 · 40 고유 패키지 · 0 split packages**)
  - **정적 위생**: `git diff --check` **OK** (exit 0)
