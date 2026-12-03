# Suit Full-Codebase Audit & 5-Agent Verification Report

> [!NOTE]
> **상태 업데이트 (2026-12-03, PR #10 `6ac7db7` `develop` 병합 기준 — 57/57 전 항목 해결 완료)**: 아래 본문은 `develop` @ `80fae16` 시점의 5인 검증 게이트 + Victory Audit 기준선(historical baseline)을 원형 그대로 보존한 기록입니다.
> - **전 항목 해결 완료 (`C-01~11`, `H-01~18`, `M-01~17`, `L-01`, `O-01~10` = 57/57)**:
>   - Batch 1 (`f4f05b6`): `C-01` ~ `C-05`
>   - Batch 2 (`aeb1211`): `C-06` ~ `C-11`, `H-07`, `H-18` (`V8_3`)
>   - Batch 3 (`b08dcac`): `H-01..05`, `H-14`, `H-17`, `M-01..02`, `M-04..05`, `M-12..13`, `M-16..17`, `O-03..04` (`V8_2`, `V8_4`)
>   - Batch 4 (`4302597`): `H-06`, `H-08..13`, `H-15..16`, `M-03`, `M-06..11`, `M-14..15`, `L-01` (구역 방어 Mixin 19종/총 24종)
>   - Batch 5 (`99d7bf3`): `O-01..02`, `O-05..10`
> - **최종 검증**: OpenJDK `25.0.5.1` + 격리 PostgreSQL 16 (`SUIT_TEST_DB_*`) **45개 스위트 185/185 통과, 0 skipped, Kotlin 경고 0건, `verifyJarInJar` 16개 중첩 JAR 통과, `36/36 INV-* VERIFIED`**.
> - 상세 이행 추적표와 이력은 [audit_hardening_52_plan.md](../history/plans/audit_hardening_52_plan.md), [phases.md](../history/phases.md), [invariants.md](../invariants.md)를 참조하세요.

- **Repository**: `peurandel/suit`
- **Branch / HEAD**: `develop` @ `80fae160021ffec079978bdcbba689e4ff953706` (working tree clean, `git diff --check` passed — read-only audit, 0 files modified)
- **Audited Scope**: All 5 Gradle modules (`core-design`, `social`, `zone-protection`, `combat-ballistics`, `suit-game` — **96** main Kotlin files / **30,576** lines, **15** SQL migration/rollback files, **16** Mixins, built Jar-in-Jar artifacts, and MC 26.3 bytecode verification)
- **Pipeline Executed**:
  1. **Phase 1 — 4 Parallel Domain Auditors** (Core/Social/Infra · Bazaar Economy · Exosuit/Armory/Combat · Zone Protection/Mixins) → **48** consolidated draft findings
  2. **Phase 2 — 5-Agent Independent Verification Gate**:
     - **Reviewer 1** (`C-01..C-08`, `H-01..H-16`): 18 PASS · 6 PASS_WITH_CAVEAT · 0 REJECT
     - **Reviewer 2** (`M-01..M-15`, `O-01..O-09`): 17 PASS · 6 PASS_WITH_CAVEAT · 1 SEVERITY_ADJUST (`M-09` → `LOW`) · 0 REJECT
     - **Challenger 1** (Falsification & FP Hunt): 0 complete false positives · 1 duplicate merged (`M-05` → `C-01`) · 2 downgrades (`H-06`, `H-16` → `MEDIUM`, API-only reachability) · 5 precision trims (`C-02`, `C-04`, `C-06`, `H-10`, `O-09`)
     - **Challenger 2** (Missed P0 & Hotspot Hunt): **+10** new verified findings (`3 CRITICAL`, `4 HIGH`, `2 MEDIUM`, `1 OPTIMIZATION`)
     - **Forensic Auditor**: Git integrity PASS · 100% file existence · 0 nonexistent `INV-*` IDs · 8 exact line/quote/INV corrections + 13 header tightenings applied
  3. **Phase 3 — Final Independent Victory Audit**: **`VICTORY_PASS`** (`6/6` mandatory checks passed, `0` discrepancies, clean `develop` @ `80fae16`)

---

## Executive Summary

| Severity | Count | Finding IDs |
|---|---:|---|
| **CRITICAL** | **11** | `C-01` ~ `C-11` |
| **HIGH** | **18** | `H-01` ~ `H-18` |
| **MEDIUM** | **17** | `M-01` ~ `M-17` |
| **LOW** | **1** | `L-01` |
| **OPTIMIZATION** | **10** | `O-01` ~ `O-10` |
| **TOTAL** | **57** | **29 CRITICAL/HIGH** + **28 MEDIUM/LOW/OPTIMIZATION** |

> **Arithmetic Reconciliation**: `48` Phase 1 draft findings − `1` merged duplicate (draft `M-05` → `C-01`) + `10` Challenger 2 new verified findings = **`57`** distinct verified findings.
>
> **Reachability Tag**: Items marked `[Stage 1 API]` (`H-01`, `H-04`, `H-05`, `M-01`, `M-04`, `M-05`) or `[API/SQL-only]` (`M-09`) are 100% real defects in completed service/engine code that currently lack a player-facing `/guild` or polygon CLI command in `:suit-game`, so they must be remediated before exposing those commands or entering Stage 3.

### Cross-Cutting Systemic Root Causes (Fix-Once High-Leverage Clusters)
1. **Shutdown Drain Deadlock Cluster** (`C-01`, `C-04`, `H-09`, `M-17`): `Suit.kt` `SERVER_STOPPING` blocks the server thread in `runBlocking(joinAll)` without pumping `server.pollTask()`, stranding chained `server.execute` → `ioScope` completions (`DELIVERING` releases, fallback settlements, salvage drops).
2. **PostgreSQL `users FOR UPDATE` vs FK `FOR KEY SHARE` Deadlock Cluster** (`H-01`, `H-02`, `H-14`, `H-17`, `M-12`): All 4 balance-debit services (`BazaarService`, `ZoneService`, `SuitService`, `SuitArmoryService`) lock `users` with `FOR UPDATE` (conflicting with PostgreSQL FK `FOR KEY SHARE`) instead of `FOR NO KEY UPDATE`, while 5 `SocialService` + 7 `ZoneService` + `dispatchExpiredLeaseEvictions` + `tuneExistingSuitInternal` invert the documented global lock DAG (`users → guilds → zones → child`).
3. **Zone Protection Siege / Anti-Rugpull & Plasma Shield Cluster** (`C-05`, `C-06`, `C-07`, `C-08`, `C-09`, `C-11`, `H-07`, `H-10`, `H-11`, `H-18`): Unvalidated `DUEL`/`DUEL_COMBAT` transitions, unrestricted `deleteZone` during sieges/war, unrestricted `setFlag` & missing `ACTIVE`/`EVICTION_GRACE` exclusive-lease guards, interior PvE/explosion shield drain, entity-count shield damage multiplication, and stale async shield checkpoints clobbering paid battery recharges.
4. **Unwired Social IFF Enforcement** (`C-10`, `O-01`): `SocialIffResolver.resolve()` / `friendlyFireBlocked` currently has **0 production callers** across `:zone-protection` and `:suit-game`.
5. **Production Packaging & Fail-Open Startup** (`C-02`, `C-03`): PostgreSQL/Flyway/Exposed/HikariCP runtime JARs are not bundled via Fabric Jar-in-Jar (`include(...)`), and async `PROD` startup fails **open** on DB-backed guild zones when DB connect or preload fails.

---

## PART I — CRITICAL Findings (11: `C-01` ~ `C-11`)

### C-01 [CRITICAL] `SERVER_STOPPING` drain loop blocks server thread without pumping `server.pollTask()`, stranding chained `DELIVERING` completions and shutdown rollback escrows *(includes merged draft `M-05`)*
- **Files & Lines**: [Suit.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/Suit.kt#L137-L171); cross-ref [BazaarCoordinator.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarCoordinator.kt#L145-L166), [L879-L908](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarCoordinator.kt#L879-L908), [L957-L984](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarCoordinator.kt#L957-L984); [SuitCommand.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/SuitCommand.kt#L439-L460); [ArmoryCommitCoordinator.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt#L87-L107), [L171-L196](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt#L171-L196), [L295-L323](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt#L295-L323)
- **INV-* IDs**: `INV-CONS-006`, `INV-CNC-003`, `INV-CNC-005`, `INV-INST-004`, `INV-PART-CONSERVATION`, `INV-THR-001`, `INV-THR-002`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/Suit.kt:137-171
        ServerLifecycleEvents.SERVER_STOPPING.register {
            isShuttingDown = true
            logger.info("Server stopping: blocking new transactions, flushing open Armory GUIs, and draining in-flight Suit IO jobs")
            StaleDeliveryMonitor.stop()
            // C-5: Flush open Armory GUI escrows BEFORE playerList.saveAll() and BEFORE shutting down DB/ioScope.
            SuitArmoryGui.flushAllOpenGuisOnShutdown()
            // M-1: Iteratively drain active AND chained DB coroutines up to 5 seconds total so
            // in-flight commits, fallback settlements, and rollback escrows persist cleanly.
            runBlocking {
                val deadlineMs = System.currentTimeMillis() + 5_000L
                while (true) {
                    val activeChildren = ioScope.coroutineContext[Job]?.children?.filter { it.isActive }?.toList().orEmpty()
                    if (activeChildren.isEmpty()) break
                    val remainingMs = deadlineMs - System.currentTimeMillis()
                    if (remainingMs <= 0L) {
                        logger.warn("Timed out waiting 5s for {} in-flight Suit IO jobs during shutdown", activeChildren.size)
                        break
                    }
                    val finished = withTimeoutOrNull(remainingMs) {
                        activeChildren.joinAll()
                        true
                    }
                    if (finished == null) {
                        logger.warn("Timed out waiting 5s for {} in-flight Suit IO jobs during shutdown", activeChildren.size)
                        break
                    }
                }
            }
            ServerSessionGuard.clearServerThread()
            ioScope.cancel("Minecraft server stopping")
            ZoneEnforcementController.clearAllState()
            ZoneRuntime.resetForShutdown()
            SocialRuntime.resetForShutdown()
            DatabaseManager.shutdown()
        }
```
- **Mechanism**: An in-flight `ioScope` coroutine reserves `DELIVERING` (Bazaar `instantBuy`/item claims, Suit delivery, Armory commit) and enqueues `ServerSessionGuard.runWithSessionCheck` → `server.execute { ... }`, then finishes. Because `SERVER_STOPPING` runs on the server thread and blocks inside `runBlocking` waiting only for `ioScope.children` without pumping `server.pollTask()`, `activeChildren` hits empty immediately, `ioScope.cancel()` and `DatabaseManager.shutdown()` run **before** any queued `server.execute` callback can spawn the chained `finishItemDelivery(..., 0)` / `finishSuitDelivery(..., false)` / `createFallbackItemSettlement` / `onConfirmedSalvage` task. Additionally, `BazaarCoordinator.inFlightPlayers` is never cleared on `SERVER_STOPPING`.
- **Recommended Fix**: Capture `server` in `SERVER_STOPPING`, interleave `while (server.pollTask()) {}` with short `withTimeoutOrNull(25L) { activeChildren.joinAll() }` slices until both `activeChildren.isEmpty()` and `!server.pollTask()` before cancelling `ioScope` and closing PostgreSQL. As defense-in-depth, short-circuit `if (Suit.isShuttingDown)` on `ioScope` before bouncing to `server.execute` in `BazaarCoordinator`, `ArmoryCommitCoordinator`, and `SuitCommand`, and clear `BazaarCoordinator.inFlightPlayers` during shutdown.

### C-02 [CRITICAL] `SUIT_ENV=prod` DB/Flyway fail-fast is swallowed by `SupervisorJob`, and async startup fails OPEN on DB-backed guild zones, IFF, and user upsert
- **Files & Lines**: [Suit.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/Suit.kt#L47-L51), [L68-L102](../../suit-game/src/main/kotlin/prd/minecraft/suit/Suit.kt#L68-L102); cross-ref [PlayerJoinListener.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/event/PlayerJoinListener.kt#L22-L26)
- **INV-* IDs**: `INV-THR-001`, `INV-SOC-002`, `INV-ZONE-001`, `INV-ZONE-003`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/Suit.kt:47-51, 75-102
    @Volatile
    var ioScope: CoroutineScope = newIoScope()
        private set

    private fun newIoScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
...
        ioScope.launch {
            val opened = DatabaseManager.openHandleFromEnv(failFastOnProd = prodMode)
            if (opened != null) {
                val (handle, config) = opened
...
                val zonesLoaded = runCatching { ZoneRuntime.preloadFromDatabase(handle) }
                    .onFailure { ex -> logger.error("Failed to preload ZoneRuntime snapshot from PostgreSQL", ex) }
                    .isSuccess
                if (!zonesLoaded && prodMode) {
                    logger.error("Aborting DB handle publication in PROD mode because ZoneRuntime preload failed (fail-closed zones)")
                    handle.close()
                    return@launch
                }
                DatabaseManager.publishHandle(handle, config)
            }
        }
```
- **Mechanism**: While missing `SUIT_DB_*` env vars *do* fail-fast synchronously at `Suit.kt:69-71`, (1) PostgreSQL connection and Flyway migration failures inside `ioScope.launch { DatabaseManager.openHandleFromEnv(failFastOnProd = prodMode) }` (`L75-76`) are isolated by `SupervisorJob` — the server finishes booting instead of halting. (2) When `!socialLoaded || !zonesLoaded` in `PROD` (`L87-99`), closing the handle and returning early leaves the live server running with empty `ZoneSnapshot()` and `SocialSnapshot()`, rendering **all DB-backed guild ships, outposts, and vaults fail-OPEN** (only virtual `MothershipSafezone` remains active). (3) Even on healthy boots, players connecting before async preload completes evaluate empty DB zones/default parameters and `PlayerJoinListener.kt:22-26` permanently skips `upsertOnJoin` for that session.
- **Recommended Fix**: Complete DB bootstrap/Flyway/registry/social/zone preload before the server opens player logins (e.g., await the IO bootstrap `Deferred` during `onInitialize()`/`SERVER_STARTING` with timeout, or enforce a fail-closed join/action gate and call `server.halt(false)` / throw synchronously on `PROD` failure).

### C-03 [CRITICAL] Runtime PostgreSQL stack (HikariCP, PostgreSQL JDBC, Flyway, Exposed) is never bundled via Fabric Jar-in-Jar (`include(...)`), causing `NoClassDefFoundError` on real Fabric servers
- **Files & Lines**: [core-design/build.gradle.kts](../../core-design/build.gradle.kts#L19-L30), [suit-game/build.gradle.kts](../../suit-game/build.gradle.kts#L18-L35)
- **INV-* IDs**: `None` (Build & deployment packaging defect)
- **Verbatim Quote**:
```kotlin
// core-design/build.gradle.kts:19-30
dependencies {
    // Shared PostgreSQL + Exposed ORM + Flyway + HikariCP foundation (ADR-007, ADR-014)
    val exposedVersion = providers.gradleProperty("exposed_version").get()
    val flywayVersion = providers.gradleProperty("flyway_version").get()
    api("org.jetbrains.exposed:exposed-core:$exposedVersion")
    api("org.jetbrains.exposed:exposed-jdbc:$exposedVersion")
    api("org.jetbrains.exposed:exposed-java-time:$exposedVersion")
    api("org.postgresql:postgresql:${providers.gradleProperty("postgresql_version").get()}")
    api("org.flywaydb:flyway-core:$flywayVersion")
    api("org.flywaydb:flyway-database-postgresql:$flywayVersion")
    api("com.zaxxer:HikariCP:${providers.gradleProperty("hikari_version").get()}")
}

// suit-game/build.gradle.kts:18-35
dependencies {
    // Platform Foundation modules (ADR-014 unidirectional DAG + Fabric Jar-in-Jar)
    val platformModules = listOf(
        ":core-design",
        ":social",
        ":zone-protection",
        ":combat-ballistics"
    )
    platformModules.forEach { mod ->
        implementation(project(mod))
        include(project(mod))
    }

    implementation("eu.pb4:sgui:${providers.gradleProperty("sgui_version").get()}")
    include("eu.pb4:sgui:${providers.gradleProperty("sgui_version").get()}")
    implementation("eu.pb4:polymer-core:${providers.gradleProperty("polymer_version").get()}")
    include("eu.pb4:polymer-core:${providers.gradleProperty("polymer_version").get()}")
}
```
- **Mechanism**: Verified directly via `jar tf` on `suit-game/build/libs/suit-0.1.0-SNAPSHOT.jar` and all 6 nested JARs in `META-INF/jars/` (`polymer-core`, `sgui`, `suit-core-design`, `suit-social`, `suit-zone-protection`, `suit-combat-ballistics`): Fabric Loom `include(project(":core-design"))` is non-transitive over `api(...)`, so **zero** Exposed, PostgreSQL JDBC, Flyway, or HikariCP artifacts exist in the mod JAR. Dropping `suit-0.1.0-SNAPSHOT.jar` into a real Fabric 26.3 server's `mods/` directory immediately throws `NoClassDefFoundError`.
- **Recommended Fix**: Add explicit Fabric Loom `include(...)` declarations for Exposed, PostgreSQL JDBC, Flyway (+ PostgreSQL plugin + required non-Fabric transitive deps, excluding SLF4J/Kotlin stdlib provided by Fabric/FLK) and add a Gradle task verifying `META-INF/jars/`.

### C-04 [CRITICAL] Permanent item loss and uncertain-commit duplication in `instantSell` / `placeSellOrder` due to non-atomic unfilled return and blind exception refunds
- **Files & Lines**: [BazaarService.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt#L387-L397), [BazaarCoordinator.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarCoordinator.kt#L302-L337), [L371-L396](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarCoordinator.kt#L371-L396), [L549-L608](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarCoordinator.kt#L549-L608), [L1038-L1088](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarCoordinator.kt#L1038-L1088)
- **INV-* IDs**: `INV-CONS-001`, `INV-CONS-006`, `INV-INST-004`, `INV-INST-005`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt:387-397
        if (totalEarned > 0L) {
            updateUserBalance(conn, takerUuid, Math.addExact(currentTakerBalance, totalEarned))
        }

        InstantSellResult(
            filledQuantity = totalFilled,
            totalEarned = totalEarned,
            unfilledQuantity = remainingToSell,
            trades = trades
        )
    }

// suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarCoordinator.kt:1038-1056
        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = player,
            onValidSession = { activePlayer ->
                if (Suit.isShuttingDown) {
                    DeliveryInsertResult(requested = quantity, inserted = 0, remainder = quantity)
                } else {
                    InventoryDelivery.insertUpTo(activePlayer.inventory, template, quantity)
                }
            },
            onInvalidSession = {
                DeliveryInsertResult(requested = quantity, inserted = 0, remainder = quantity)
            }
        ) { stillSameSession, insertResult ->
            if (insertResult.remainder > 0) {
                Suit.ioScope.launch {
                    val saved = try {
                        service.createFallbackItemSettlement(
```
- **Mechanism**: (1) `removeExact` removes `requestedQuantity` items on the server thread with zero persisted DB record; unlike `instantBuy` (`H-9`), `BazaarService.instantSell` commits **without** atomically inserting a `DELIVERING` settlement for `unfilledQuantity` — any crash/OOM between commit and the post-bounce `createFallbackItemSettlement` permanently destroys `unfilledQuantity` with no audit trail (and during `SERVER_STOPPING`, `deliverOrFallback` hits `C-01` and loses 100% of items). (2) In both `instantSell` (`L371-396`) and `placeSellOrder` (`L582-607`), `catch (ex: Exception)` unconditionally refunds `requestedQuantity` via `deliverOrFallback`: if PostgreSQL committed the trade/order and JDBC threw a post-commit socket/timeout `PSQLException`, the seller gets **both** the committed coins/order AND all `requestedQuantity` items back (100% duplication).
- **Recommended Fix**: Atomically insert a `DELIVERING` `INSTANT_SELL_RETURN` settlement inside `BazaarService.instantSell`'s transaction; short-circuit `if (Suit.isShuttingDown)` on `ioScope` in `deliverOrFallback`; introduce client-generated idempotency tokens so indeterminate JDBC errors are probed/reconciled rather than blindly refunded.

### C-05 [CRITICAL] Unvalidated `DUEL` / `DUEL_COMBAT` state transitions enable instant landlord tenant-loot rugpull, 60-second abortion of active war sieges, and permanent 7-day renewable war siege immunity
- **Files & Lines**: [ZoneService.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L1130-L1146), [L1160-L1171](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L1160-L1171), [L1215-L1222](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L1215-L1222); [ZonePolicyEvaluator.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L83-L94), [L233-L249](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L233-L249); [ZoneCommand.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/ZoneCommand.kt#L208-L248), [L726-L759](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/ZoneCommand.kt#L726-L759)
- **INV-* IDs**: `INV-ZONE-004`, `INV-ZONE-005`
- **Verbatim Quote**:
```kotlin
// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt:1130-1146, 1160-1171
            // Prevent defenders from canceling an active SHIELD_ENGAGED, BREACHED, or DUEL_COMBAT state early via MANUAL (INV-ZONE-004)
            if ((currentEffectiveState == ZoneOperationalState.SHIELD_ENGAGED ||
                    currentEffectiveState == ZoneOperationalState.BREACHED ||
                    currentEffectiveState == ZoneOperationalState.DUEL_COMBAT) &&
                targetState != currentEffectiveState &&
                !(isAdmin && reason == ZoneStateReason.ADMIN_OVERRIDE)
            ) {
                val warAlreadyEnded = (currentEffectiveState == ZoneOperationalState.BREACHED || currentEffectiveState == ZoneOperationalState.SHIELD_ENGAGED) &&
                    zone.stateReason == ZoneStateReason.WAR_SHIELD_TIMER &&
                    zone.ownerGuildId != null &&
                    !hasAnyActiveWar(jdbc, zone.ownerGuildId)
                if (!warAlreadyEnded) {
                    return@dbQuery ZoneActionResult.fail(
                        "진행 중인 ${currentEffectiveState.name} 상태는 종료 시각 이전에 수동으로 해제할 수 없습니다 (INV-ZONE-004)."
                    )
                }
            }
...
            val isSiegeTarget = targetState == ZoneOperationalState.BREACHED || targetState == ZoneOperationalState.SHIELD_ENGAGED
            if (isSiegeTarget && zone.zoneType.isSiegeableGuildRoot()) {
                when (reason) {
                    ZoneStateReason.ADMIN_OVERRIDE -> {
                        if (!isAdmin) return@dbQuery ZoneActionResult.fail("관리자만 ADMIN_OVERRIDE를 사용할 수 있습니다.")
                    }
                    ZoneStateReason.DUEL -> {
                        if (!isAdmin && (actorUuid == null || !canManageZone(jdbc, actorUuid, false, zone, leaderUuid))) {
                            return@dbQuery ZoneActionResult.fail("결투 상태 전환 권한이 없습니다.")
                        }
                        effectiveDuration = duration ?: DEFAULT_DUEL_DURATION
                    }
```
- **Mechanism**: `/zone state <key> <state> [reason] [minutes]` (`1..10080` min = 7d, `MAX_STATE_DURATION` at `ZoneService.kt:2146`) forwards user arguments directly into `transitionOperationalState`:
  1. **Landlord Rugpull (`INV-ZONE-005`)**: `/zone state <ship> BREACHED DUEL 1` requires only `canManageZone` (no duel verification, no `shield_hp == 0`, no lease check). Child cabins inherit `BREACHED` (`ZonePolicyEvaluator.kt:88`), hitting `AllowFull` (`L234-235`) *before* `findAnyExclusiveGraceLease` (`L239`), letting landlords loot every tenant chest and revert to `SAFE_HARBOR` 60 seconds later.
  2. **60-Second War Siege Abortion (`INV-ZONE-004`)**: During a 2-hour `WAR_SHIELD_TIMER` siege, running `/zone state <ship> SHIELD_ENGAGED DUEL 1` (or `BREACHED DUEL 1`) satisfies `targetState == currentEffectiveState`, bypassing `L1134` (`targetState != currentEffectiveState`) and overwriting `state_expires_at` to `NOW() + 1 min`.
  3. **Permanent 7-Day Siege Immunity (`INV-ZONE-004`)**: Running `/zone state <ship> DUEL_COMBAT MANUAL 10080` before a Shield Timer window blocks `WAR_SHIELD_TIMER` at `L1133` while `DUEL_COMBAT` keeps containers locked and never emits `"shield_absorbed"` — renewable indefinitely.
- **Recommended Fix**: Restrict non-admin `DUEL` transitions to a verified mutual-duel SPI (never directly setting `BREACHED`/`SHIELD_ENGAGED` or bypassing `EVICTION_GRACE`); block same-state transitions that shorten `state_expires_at`; allow `WAR_SHIELD_TIMER -> SHIELD_ENGAGED` to preempt `DUEL_COMBAT` and forbid starting `DUEL_COMBAT` during active `WAR`.

### C-06 [CRITICAL] Active exclusive leases (`CABIN_LEASE` / `DOCK_LEASE`) do not exclude landlords/guilds from looting or breaking tenant chests, and `ACL DENY` can lock active tenants out of leased cabins
- **Files & Lines**: [ZonePolicyEvaluator.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L148-L160), [L192-L200](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L192-L200), [L238-L265](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L238-L265), [L849-L870](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L849-L870); [ZoneService.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L429-L496)
- **INV-* IDs**: `INV-ZONE-005`, `INV-ZONE-002`
- **Verbatim Quote**:
```kotlin
// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt:238-265, 857-865
        // Exclusive lease EVICTION_GRACE check (mutually protects tenant's assets from landlord AND restricts tenant to WITHDRAW_ONLY)
        val exclusiveGrace = findAnyExclusiveGraceLease(primary, snapshot, now)
        if (exclusiveGrace != null) {
            ...
        }

        // Active exclusive cabin/dock lease: tenant gets full access; check normal permissions otherwise
        val activeTenantLease = findActiveLease(primary, actorUuid, ZonePermission.CONTAINER, snapshot, now)
        if (activeTenantLease != null) {
            return ContainerAccessDecision.AllowFull(primary)
        }
        ...
        if (hasZonePermission(actorUuid, primary, ZonePermission.CONTAINER, GuildPermission.ZONE_CONTAINER, snapshot, now)) {
            return ContainerAccessDecision.AllowFull(primary)
        }
...
        // 1. Explicit ACL DENY on zone or ancestors takes highest precedence
        if (matchesAcl(actorUuid, zone, permission, AclEffect.DENY, snapshot, now)) {
            return false
        }

        // 2. Active non-expired lease (query-time INV-ZONE-002 check)
        if (findActiveLease(zone, actorUuid, permission, snapshot, now) != null) {
            return true
        }
```
- **Mechanism**: (1) While an exclusive `CABIN_LEASE`/`DOCK_LEASE` is `ACTIVE` (before `revokeLease`), `findAnyExclusiveGraceLease` returns `null`, and `hasZonePermission` grants full `CONTAINER`, `BLOCK_BREAK`, and `BLOCK_PLACE` to the landlord and guild officers (`ZONE_CONTAINER`/`ZONE_BUILD`), allowing them to loot/break all tenant chests before ever initiating `EVICTION_GRACE`. (2) While `evaluateContainerAccess` (`L252-255`) checks `findActiveLease` before `hasZonePermission`, `evaluateEntry` (`L495`), `evaluateInteract` (`L304`), `evaluateBlockBreak` (`L158`), and `evaluateBlockPlace` (`L198`) all evaluate `hasZonePermission` where `ACL DENY` (`L858`) overrides `findActiveLease` (`L863`). Because `ZoneService.setAcl` lacks an active-tenant guard, setting `ACL DENY (ENTRY|INTERACT|BUILD)` + `RESTRICTED` locks out/evicts an active paying tenant.
- **Recommended Fix**: Add `findAnyExclusiveActiveLease` denying non-tenant `CONTAINER`/`BUILD`/`HOPPER` on active non-`BREACHED` exclusive cabins/docks; prioritize active/grace exclusive leases over `ACL DENY` and reject `setAcl(..., DENY)` targeting active/grace exclusive tenants.

### C-07 [CRITICAL] Environmental & PvE damage inside `SHIELD_ENGAGED` drains and collapses own Plasma Shield (20-TPS lava drain + instant `/kill` one-shot) and `ALLOW_DAMAGE` blocks `BYPASSES_INVULNERABILITY`
- **Files & Lines**: [ZonePolicyEvaluator.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L406-L419); [ZoneEnforcementController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L858-L928)
- **INV-* IDs**: `INV-ZONE-004`, `INV-ZONE-001`
- **Verbatim Quote**:
```kotlin
// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt:406-419
        } else if (isVictimPlayer && attackerUuid == null) {
            // PvE / mob / environmental attacker damaging a player inside safezone
            if (victimPrimary != null) {
                val state = effectiveOperationalState(victimPrimary, snapshot, now)
                if (state != ZoneOperationalState.BREACHED && !resolveFlag(victimPrimary, ZoneFlag.PVE_DAMAGE, snapshot)) {
                    val reason = if (state == ZoneOperationalState.SHIELD_ENGAGED) {
                        "shield_absorbed"
                    } else {
                        "[${victimPrimary.displayName}] 안전구역 내에서는 PvE 피해가 차단됩니다."
                    }
                    return ZoneDecision(false, reason, victimPrimary)
                }
            }
        }
```
- **Mechanism**: Verified in Fabric API `LivingEntityMixin.beforeDamage` + MC 26.3 `LivingEntity.hurtServer` bytecode: `ALLOW_DAMAGE` fires after `isInvulnerableTo` and **before** `invulnerableTime` is set, without checking `DamageTypeTags.BYPASSES_INVULNERABILITY`. (1) `/kill` and void damage are blocked in all `PVE_DAMAGE=DENY` safezones. (2) Inside `SHIELD_ENGAGED`, ANY environmental/mob damage (`attackerUuid == null`) returns `"shield_absorbed"`, cancels damage (so `invulnerableTime` never triggers), and calls `handleShieldImpact`: standing in lava/fire drains the shield at **20 TPS** with 0 player damage, defender fall damage drains own shield, and `/kill` (`Float.MAX_VALUE`) computes `Long.MAX_VALUE` shield damage, instantly collapsing any shield to `0 HP` / `BREACHED`.
- **Recommended Fix**: Allow `damageSource.`is`(DamageTypeTags.BYPASSES_INVULNERABILITY)` immediately in `ALLOW_DAMAGE`; never return `"shield_absorbed"` for interior environmental/PvE damage (`attackerUuid == null` without an exterior hostile attacker).

### C-08 [CRITICAL] Shield battery recharge races clobber paid DB HP via stale async checkpoints (permanent coin loss) and failed collapse permanently locks shield at 0 HP in `SHIELD_ENGAGED`
- **Files & Lines**: [ZoneService.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L1284-L1301), [L1413-L1420](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L1413-L1420), [L1537-L1541](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L1537-L1541); [ZoneShieldCombatEngine.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneShieldCombatEngine.kt#L64-L93), [L147-L165](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneShieldCombatEngine.kt#L147-L165); [ZoneEnforcementController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L620-L629), [L1420-L1435](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L1420-L1435)
- **INV-* IDs**: `INV-ZONE-004`, `INV-CNC-002`, `INV-CONS-001`
- **Verbatim Quote**:
```kotlin
// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt:1284-1301
    suspend fun persistShieldHpCheckpoint(zoneId: UUID, currentHp: Long) {
        db.dbQuery {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                UPDATE zone_shield_schedules
                SET shield_hp = LEAST(shield_max_hp, GREATEST(0, ?)),
                    updated_at = NOW()
                WHERE zone_id = ?
                  AND shield_invulnerable = FALSE
                """.trimIndent()
            ).use { stmt ->
                stmt.setLong(1, currentHp.coerceAtLeast(0L))
                stmt.setObject(2, zoneId)
                stmt.executeUpdate()
            }
        }
    }

// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneShieldCombatEngine.kt:157
        val collapsed = prevHp > 0L && nextHp == 0L && live.collapsePending.compareAndSet(false, true)
```
- **Mechanism**: (1) An in-flight async `persistShieldHpCheckpoint(zoneId, oldHp)` running concurrently with `rechargeShieldBattery` unconditionally overwrites `shield_hp = oldHp` (no monotonic `shield_hp > ?` or epoch guard), permanently destroying paid recharge coins. (2) `rechargeShieldBattery` calls `applyAuthoritativeHp(d.currentHp)` (`hp.set`), silently erasing combat damage absorbed during the DB TX. (3) If `collapseShieldToBreached` fails (DB timeout/deadlock/`handle == null`), `collapsePending` stays `true` permanently (blocking `syncFromSnapshot` at `L64` and preventing re-trigger because `prevHp == 0L`), freezing the zone at 0 HP in `SHIELD_ENGAGED` absorbing 100% of attacks forever.
- **Recommended Fix**: Guard checkpoints with a monotonic `shield_epoch` (and `AND shield_hp > ?` within the same epoch); apply additive `hp.updateAndGet` delta on recharge; reset `collapsePending` on failure with periodic retry for 0-HP `SHIELD_ENGAGED` zones.

### C-09 [CRITICAL] `ZoneService.deleteZone` permits deleting `SHIELD_ENGAGED` / `BREACHED` / active-`WAR` guild root zones — 1-second siege abortion, free `10,000 HP` shield reset, and 48h Shield Timer dodge *(Challenger 2 Discovery)*
- **Files & Lines**: [ZoneService.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L147-L166), [L350-L376](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L350-L376)
- **INV-* IDs**: `INV-ZONE-004`, `INV-ZONE-005`
- **Verbatim Quote**:
```kotlin
// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt:350-371
    suspend fun deleteZone(actorUuid: UUID, isAdmin: Boolean, zoneId: UUID): ZoneActionResult<Unit> {
        val result: ZoneActionResult<Unit> = db.dbQuery {
            val jdbc = connection.connection as Connection
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")

            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("이 구역을 삭제할 권한이 없습니다.")
            }
            if (hasActiveOrGraceLease(jdbc, zoneId)) {
                return@dbQuery ZoneActionResult.fail("활성 또는 반출 유예 중인 임대가 남아 있는 구역은 삭제할 수 없습니다.")
            }

            jdbc.prepareStatement("DELETE FROM zones WHERE zone_id = ?").use { stmt ->
                stmt.setObject(1, zoneId)
                stmt.executeUpdate()
            }
            recordAudit(jdbc, null, "ZONE_DELETED", actorUuid, null, """{"zoneId":"$zoneId","zoneKey":"${zone.zoneKey}"}""")
            ZoneActionResult.ok("구역 '${zone.zoneKey}'을(를) 삭제했습니다.")
        }
```
- **Mechanism**: Unlike `transitionOperationalState` (`L1130-1146`) and `scheduleShieldWindow` (`L1023-1025`), `deleteZone` never checks `effectiveOperationalState` (`SHIELD_ENGAGED`/`BREACHED`/`DUEL_COMBAT`) or `hasAnyActiveWar`. During an active `WAR_SHIELD_TIMER` siege (even after attackers drain 10,000 HP and enter `BREACHED`), any guild officer with `ZONE_MANAGE` executes `/zone delete <ship>` then `/zone create <ship> GUILD_SHIP <same coords>`: `DELETE FROM zones` cascades `zone_shield_schedules` (erasing `BREACHED`, `shield_hp = 0`, 30s lockout, and pending 48h timer), and `createRootZone` immediately recreates the ship in `SAFE_HARBOR` with a fresh `10,000 HP` shield for **0 coins**.
- **Recommended Fix**: For non-admin `deleteZone`, reject deleting any guild zone whose effective state (or parent's effective state) is `SHIELD_ENGAGED`, `BREACHED`, or `DUEL_COMBAT`, and reject deleting siegeable guild root zones while `hasAnyActiveWar` is true or a pending 48h shield schedule change is maturing.

### C-10 [CRITICAL] `SocialIffResolver.resolve()` / `friendlyFireBlocked` has ZERO runtime callers across `:zone-protection` and `:suit-game`, and `tryAbsorbShieldBlockHit` lets hired mercenaries / `ALLY` guilds drain employer/ally Plasma Shields *(Challenger 2 Discovery)*
- **Files & Lines**: [ZonePolicyEvaluator.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L62-L65), [L324-L422](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L324-L422); [SuitWeaponController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt#L124-L141), [L239-L246](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt#L239-L246); [ZoneEnforcementController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L896-L927), [L931-L966](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L931-L966)
- **INV-* IDs**: `INV-SOC-002`, `INV-ZONE-001`, `INV-ZONE-004`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt:239-245
        // Only exterior strikes drain the dome; also skip accidental self-guild friendly fire on own shield
        if (shooterRootId == hitRoot.zoneId) return
        if (hitRoot.ownerGuildId != null &&
            prd.minecraft.suit.social.SocialRuntime.iffResolver.guildIdOf(shooter.uuid) == hitRoot.ownerGuildId
        ) {
            return
        }
```
- **Mechanism**: (1) Repo-wide search confirms `SocialIffResolver.resolve()` and `friendlyFireBlocked` have **0 production callers** (only unit/integration tests call them). Neither `ZonePolicyEvaluator.evaluateEntityDamage`, `ZoneEnforcementController`, nor `SuitWeaponController.canShooterHarm` enforces IFF friendly fire — so party squadmates (`friendlyFireAllowed = false`), same-guild members, hired mercenaries, and `ALLY` guildmates deal full melee/projectile/explosion/Suit-weapon PvP damage to each other everywhere (wilderness, `BREACHED`, `DUEL_COMBAT`, `SHIELD_ENGAGED` CQB). (2) `SuitWeaponController.tryAbsorbShieldBlockHit:241-245` checks only `guildIdOf(shooter.uuid) == hitRoot.ownerGuildId`, allowing active hired mercenaries and `ALLY` guild members shooting from outside to drain their employer/ally's own Protoss Plasma Shield.
- **Recommended Fix**: Enforce `iffResolver.resolve(attackerUuid, victimUuid, IffContext.COMBAT_DAMAGE, now).friendlyFireBlocked` in `ZonePolicyEvaluator.evaluateEntityDamage` and `SuitWeaponController.canShooterHarm`; in `tryAbsorbShieldBlockHit`, also exclude active mercenaries (`isInGuildOrActiveMercenary`) and `ALLY` guilds.

### C-11 [CRITICAL] Landlord `EVICTION_GRACE` rugpull via unrestricted `ZoneService.setFlag`, missing `EVICTION_GRACE` guards in `evaluateBoundaryCross`, and `graceMinutes = 0` zero-grace bypass *(Challenger 2 Discovery)*
- **Files & Lines**: [ZoneService.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L382-L427), [L685-L696](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L685-L696); [ZonePolicyEvaluator.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L580-L647); [ZoneCommand.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/ZoneCommand.kt#L349), [L943-L944](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/ZoneCommand.kt#L943-L944)
- **INV-* IDs**: `INV-ZONE-005`, `INV-ZONE-002`, `INV-ZONE-001`
- **Verbatim Quote**:
```kotlin
// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt:612-620
            BoundaryActionKind.EXPLOSION_BLOCK -> {
                if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.EXPLOSION_BLOCK_DAMAGE, snapshot)) {
                    val state = effectiveOperationalState(toPrimary, snapshot, now)
                    val reason = if (state == ZoneOperationalState.SHIELD_ENGAGED) "shield_absorbed" else "구역 내 폭발 블록 피해가 차단됩니다."
                    ZoneDecision(false, reason, toPrimary)
                } else {
                    ZoneDecision(true)
                }
            }

// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt:691-693
        if (graceDuration.isNegative || graceDuration > MAX_GRACE_DURATION) {
            return ZoneActionResult.fail("반출 유예 기간은 0초 이상 ${MAX_GRACE_DURATION.toHours()}시간 이하여야 합니다.")
        }
```
- **Mechanism**: (1) In `evaluateBoundaryCross`, ONLY `HOPPER_TRANSFER` checks `findAnyExclusiveGraceLease`; `EXPLOSION_BLOCK`, `PISTON`, `DISPENSER`, `FIRE_SPREAD`, and `FLUID_FLOW` omit exclusive-lease guards, and `ZoneService.setFlag` lets landlords enable `EXPLOSION_BLOCK_DAMAGE ALLOW` / `FIRE_SPREAD ALLOW` / `PISTON_CROSS_BOUNDARY ALLOW` / `PVP_DAMAGE ALLOW` during `EVICTION_GRACE` to blow up tenant chests and loot everything. (2) Same-zone pistons (`crossesDifferentZones == false`) break tenant Shulker Boxes (`PushReaction.DESTROY`) during `EVICTION_GRACE` without even changing flags. (3) `grantLease` (`L691`) and `ZoneCommand.kt:349, 943-944` accept `graceMinutes = 0` on exclusive `CABIN_LEASE`/`DOCK_LEASE`, skipping `EVICTION_GRACE` entirely upon natural expiry.
- **Recommended Fix**: Enforce active/grace exclusive-lease blocks across `EXPLOSION_BLOCK`, `PISTON` (including same-zone), `DISPENSER`, `FIRE_SPREAD`, and `FLUID_FLOW`; reject non-admin `setFlag` enabling destructive/PvP flags on zones with active/grace exclusive leases; mandate `graceDuration >= DEFAULT_EVICTION_GRACE` (24h) for exclusive leases.

---

## PART II — HIGH Findings (18: `H-01` ~ `H-18`)

### H-01 [HIGH] AB-BA PostgreSQL deadlock (`40P01`): 5 `SocialService` methods lock `guilds FOR UPDATE` before writing FKs to `users(uuid)`, conflicting with `ZoneService.rechargeShieldBattery` (`users FOR UPDATE -> guilds`) `[Stage 1 API]`
- **Files & Lines**: [SocialService.kt](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L553-L578), [L655-L677](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L655-L677), [L709-L781](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L709-L781), [L805-L833](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L805-L833), [L857-L914](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L857-L914); [ZoneService.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L1391-L1396), [L2013-L2015](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L2013-L2015)
- **INV-* IDs**: `INV-SOC-001`, `INV-CNC-002`
- **Verbatim Quote**:
```kotlin
// social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt:553-554, 572-574
            val leaderUuid = lockGuildLeader(jdbc, guildId)
                ?: return@dbQuery SocialActionResult.fail("존재하지 않는 길드입니다.")
...
            jdbc.prepareStatement(
                "UPDATE guilds SET leader_uuid = ?, updated_at = NOW() WHERE guild_id = ?"
            ).use { stmt ->

// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt:1392-1396, 2013-2014
            val currentBalance = lockUserBalanceForUpdate(jdbc, actorUuid)
                ?: return@dbQuery ZoneActionResult.fail("플레이어 계정을 찾을 수 없습니다.")

            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
...
    private fun lockUserBalanceForUpdate(jdbc: Connection, userUuid: UUID): Long? =
        jdbc.prepareStatement("SELECT balance FROM users WHERE uuid = ? FOR UPDATE").use { stmt ->
```
- **Mechanism**: TX1 (`ZoneService.rechargeShieldBattery`) locks `users(U) FOR UPDATE` then `guilds(G) FOR UPDATE`. TX2 (`transferLeadership`, `setDiplomacy`, `proposeDiplomacy`, `acceptDiplomacyProposal`, `offerMercenaryContract` — note `offerMercenaryContract` locks `mercenaryUuid` but NOT `created_by = actorUuid`) locks `guilds(G) FOR UPDATE` then writes FK columns referencing `users(U)`, acquiring `FOR KEY SHARE` on `users(U)` which conflicts with `FOR UPDATE` → `40P01` deadlock. *(Shares root cause with `H-02`, `H-17`.)*
- **Recommended Fix**: Lock FK-referenced `users` rows (`FOR NO KEY UPDATE`) before `guilds` in all 5 `SocialService` methods, and switch `ZoneService.lockUserBalanceForUpdate` to `FOR NO KEY UPDATE`.

### H-02 [HIGH] PostgreSQL AB-BA deadlock (`40P01`) and global maker lock contention caused by `BazaarService.lockUserBalance` using `FOR UPDATE` instead of `FOR NO KEY UPDATE`
- **Files & Lines**: [BazaarService.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt#L1024-L1032); [V2__create_bazaar_tables.sql](../../suit-game/src/main/resources/db/migration/V2__create_bazaar_tables.sql#L65-L66), [L87](../../suit-game/src/main/resources/db/migration/V2__create_bazaar_tables.sql#L87)
- **INV-* IDs**: `INV-CNC-001`, `INV-CNC-002`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt:1024-1032
    private fun lockUserBalance(conn: Connection, userUuid: UUID): Long {
        conn.prepareStatement("SELECT balance FROM users WHERE uuid = ? FOR UPDATE").use { stmt ->
            stmt.setObject(1, userUuid)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "User not found: $userUuid" }
                return rs.getLong("balance")
            }
        }
    }
```
- **Mechanism**: Player A (`instantBuy`/`instantSell` matching B's order) locks `users(A) FOR UPDATE`, then `insertTrade(maker_uuid=B)` / `insert*Settlement(owner_uuid=B)` requests `FOR KEY SHARE` on `users(B)`. Concurrently, Player B matching A's order locks `users(B) FOR UPDATE`, then requests `FOR KEY SHARE` on `users(A)` → `40P01` AB-BA deadlock. Also serializes every taker matching a maker behind the maker's own balance operations.
- **Recommended Fix**: Change `BazaarService.lockUserBalance` (`L1025`) to `SELECT balance FROM users WHERE uuid = ? FOR NO KEY UPDATE`.

### H-03 [HIGH] Multi-batch `lockActiveOrders` AB-BA deadlock (`40P01`) on `bazaar_orders` when a better-priced order arrives between 64-order batches
- **Files & Lines**: [BazaarService.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt#L181-L192), [L325-L336](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt#L325-L336), [L1148-L1186](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt#L1148-L1186)
- **INV-* IDs**: `INV-CNC-001`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt:181-191, 1163-1170
        while (remainingToBuy > 0 && !stoppedByBalance) {
            val orders = lockActiveOrders(
                conn = conn,
                itemId = itemId,
                side = OrderSide.SELL,
                maxUnitPrice = maxUnitPrice,
                minUnitPrice = null,
                excludeOwnerUuid = takerUuid,
                limit = ORDER_MATCH_BATCH_SIZE
            )
            if (orders.isEmpty()) break
...
        val sql = """
            SELECT *
            FROM bazaar_orders
            WHERE item_id = ? AND side = ? AND status = 'ACTIVE'$filterClause
            ORDER BY unit_price $priceOrder, created_at ASC, id ASC
            LIMIT ?
            FOR UPDATE
        """.trimIndent()
```
- **Mechanism**: Tx1 locks 64 SELL orders (`ORDER_MATCH_BATCH_SIZE = 64`) at price `20` (`1..64`) and marks them `FILLED` (uncommitted). Tx3 commits SELL order `65` at price `10`. Tx2 locks `65` (`price=10`) first, then waits on `1` (`price=20`, held by Tx1). Tx1 runs batch 2, sees `65` as `ACTIVE`, and waits on `65` (held by Tx2) → `40P01` deadlock (mirror case applies to `instantSell`).
- **Recommended Fix**: Carry a strict monotonic keyset cursor `(lastUnitPrice, lastCreatedAt, lastId)` across batches 2+.

### H-04 [HIGH] Dual-mercenary conflict bypass allows one player to serve two `WAR`/`HOSTILE` guilds simultaneously as an invincible double agent `[Stage 1 API]`
- **Files & Lines**: [SocialService.kt](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L870-L879), [L996-L1005](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L996-L1005), [L1290-L1311](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L1290-L1311); [SocialIffResolver.kt](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialIffResolver.kt#L50-L95)
- **INV-* IDs**: `INV-SOC-001`, `INV-SOC-002`
- **Verbatim Quote**:
```kotlin
// social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt:996-1005
            val mercenaryGuildId = findMemberGuildId(jdbc, mercenaryUuid)
            if (mercenaryGuildId == employerGuildId) {
                return@dbQuery SocialActionResult.fail("이미 같은 길드원은 용병 계약을 수락할 수 없습니다.")
            }
            if (mercenaryGuildId != null) {
                val dip = findDiplomacyStatusLocked(jdbc, CanonicalUuidPair.of(employerGuildId, mercenaryGuildId))
                if (dip == DiplomacyStatus.WAR || dip == DiplomacyStatus.HOSTILE) {
                    return@dbQuery SocialActionResult.fail("적대 또는 전쟁 중인 길드의 용병 계약은 수락할 수 없습니다.")
                }
            }
```
- **Mechanism**: `offerMercenaryContract` and `acceptMercenaryContract` check diplomacy only against own guild membership (`guild_members`), never against other active mercenary employers; `revokeCrossGuildMercenaryContracts` joins only `guild_members`. A guildless player (or neutral guild member) hired by both warring Guild A and Guild B short-circuits `if (!sameGuildOrMerc)` in `SocialIffResolver.kt:50-68`, gaining `SAME_GUILD_OR_MERC` (`friendlyFireBlocked = true`, `guildZoneFriendly = true`) against BOTH warring guilds.
- **Recommended Fix**: Validate against all active employer guilds on offer/accept, revoke dual-employer contracts on `WAR`/`HOSTILE` diplomacy change, and check `WAR` conflicts in `SocialIffResolver` even when `sameGuildOrMerc` matches.

### H-05 [HIGH] `SocialService.disbandGuild` cascades `zones` and active `zone_leases` via `ON DELETE CASCADE`, bypassing active-lease protection and leaving ghost zones in `ZoneSnapshotCache` `[Stage 1 API]`
- **Files & Lines**: [SocialService.kt](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L611-L629); [V8__create_zone_protection_tables.sql](../../zone-protection/src/main/resources/db/migration/V8__create_zone_protection_tables.sql#L12)
- **INV-* IDs**: `INV-SOC-001`, `INV-ZONE-002`, `INV-ZONE-003`, `INV-ZONE-005`
- **Verbatim Quote**:
```kotlin
// social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt:619-627
            jdbc.prepareStatement("DELETE FROM guilds WHERE guild_id = ?").use { stmt ->
                stmt.setObject(1, guildId)
                stmt.executeUpdate()
            }
            SocialActionResult.ok("길드를 해산했습니다.")
        }
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
```
- **Mechanism**: `DELETE FROM guilds` triggers `ON DELETE CASCADE` on `zones` and `zone_leases` (`V8:12`), bypassing active/grace lease guards and `ZoneEvictionHandler`, and never notifies `ZoneSnapshotCache` or `ZoneShieldCombatEngine` — leaving phantom zones in memory indefinitely.
- **Recommended Fix**: Add a `GuildDisbandGuard` / `GuildDisbandListener` SPI port in `:social` implemented by `:zone-protection` to reject disbanding while zones/active leases exist (or cleanly refresh `ZoneSnapshotCache` and clear combat engine state).

### H-06 [HIGH] Encrypted suit permadeath evasion via disconnect/reconnect wiping volatile `authorizedWhileWorn` flag *(draft `H-07`)*
- **Files & Lines**: [SuitFlightController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitFlightController.kt#L169-L172), [L348-L355](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitFlightController.kt#L348-L355), [L390-L402](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitFlightController.kt#L390-L402), [L700-L706](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitFlightController.kt#L700-L706); [SuitDeathListener.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitDeathListener.kt#L62-L70), [L226-L236](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitDeathListener.kt#L226-L236)
- **INV-* IDs**: `INV-DEATH-LOOT-ONCE`, `INV-CIPHER-KEY`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitFlightController.kt:348-355
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            val player = handler.player
            SuitCombatModeController.clearPlayer(player.uuid)
            flushPlayerCarrierState(player, System.currentTimeMillis())
            clearArmorScale(player)
            evictPlayer(player.uuid)
            SuitWeaponController.clearPlayerState(player.uuid)
        }

// suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitDeathListener.kt:226-228
        val heldKeys = if (carrier.cipher.isEncrypted) CipherKeyAuthorization.collectHeldKeyUuids(entity) else emptySet()
        val wasAuthorizedWhileWorn = SuitFlightController.wasAuthorizedWhileWorn(entity.uuid, carrier.identity.suitUuid)
        if (!shouldProcessDeathPermadeath(carrier, heldKeys, wasAuthorizedWhileWorn)) {
```
- **Mechanism**: An authorized pilot drops their `CipherKeyItem` during combat, disconnects (`evictPlayer` wipes volatile `authorizedWhileWorn`), reconnects still wearing the suit in `CHEST` (`ArmorSlotCipherMixin` only intercepts equip/place, not persisted worn chest stacks), and dies → `shouldProcessDeathPermadeath` returns `false`, skipping core destruction and letting vanilla drop the intact carrier (100% permadeath evasion).
- **Recommended Fix**: Persist `authorized_wearer_uuid` inside `CUSTOM_DATA["suit"]` when authorized while worn/equipped (cleared only on explicit unequip).

### H-07 [HIGH] `CORROSIVE_AOE` multiplies Protoss Plasma Shield damage by entity count ($N\times$) through solid walls and outside spherical radius *(draft `H-08`)*
- **Files & Lines**: [SuitWeaponController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt#L176-L210), [L630-L658](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt#L630-L658)
- **INV-* IDs**: `INV-ZONE-004`, `INV-ZONE-001`, `INV-COMBAT-HUD-SAFE`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt:639-649
                for (target in candidates) {
                    if (isProtectedInSafezone(level, dimId, player, target, dmg.toDouble())) {
                        blockedByZone = true
                        continue
                    }
                    val targetCenter = target.boundingBox.center
                    val unobstructed = isWithinUnobstructedAoe(center, targetCenter, radius) { from, to ->
                        level.clip(ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player))
                            .type == HitResult.Type.MISS
                    }
                    if (!unobstructed) continue
```
- **Mechanism**: `isProtectedInSafezone` executes **before** `isWithinUnobstructedAoe` over the $2r \times 2r \times 2r$ AABB cube and triggers `handleShieldImpact` (`SUIT_WEAPON` `2.0x`) once per candidate entity without per-zone deduplication — multiplying shield damage by $N$ entities through solid walls and outside spherical radius.
- **Recommended Fix**: Run `isWithinUnobstructedAoe` before `isProtectedInSafezone` and deduplicate `handleShieldImpact` per root zone per shot.

### H-08 [HIGH] Permanent `/suit claim` player lockout (`activeSuitClaimPlayers` leak) on mid-claim disconnect or death *(draft `H-09`)*
- **Files & Lines**: [SuitCommand.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/SuitCommand.kt#L52), [L176-L182](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/SuitCommand.kt#L176-L182), [L469-L475](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/SuitCommand.kt#L469-L475), [L534-L541](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/SuitCommand.kt#L534-L541), [L631-L635](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/SuitCommand.kt#L631-L635); [ArmoryCommitCoordinator.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt#L114-L122)
- **INV-* IDs**: `INV-THR-003`, `INV-CNC-003`, `INV-PART-CONSERVATION`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/command/SuitCommand.kt:469-475
                if (stillSameSession && !Suit.isShuttingDown) {
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                        onValidatedResult(delivered)
                    }
                } else {
                    onDisconnected()
                }

// suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt:114-122
                if (onComplete != null) {
                    if (validSession) {
                        ServerSessionGuard.runOnValidatedSession(runtime, playerUuid, expectedSession) {
                            onComplete(true, outcome.insertedEntries, outcome.remainingEntries.size)
                        }
                    } else {
                        onComplete(false, outcome.insertedEntries, outcome.remainingEntries.size)
                    }
                }
```
- **Mechanism**: If a player disconnects or dies while `finishSuitDelivery` / `finishArmoryDelivery` runs on `ioScope`, `stillSameSession` / `validSession` is still `true`, so `runOnValidatedPlayer` / `runOnValidatedSession` silently drops the callback and `activeSuitClaimPlayers.remove(playerUuid)` never runs — permanently locking the player out of `/suit claim` until server restart.
- **Recommended Fix**: Use `ServerSessionGuard.runWithSessionCheck` on the second hop so invalid sessions always invoke `onDisconnected()` / `onComplete(false, ...)` and release `activeSuitClaimPlayers`; clear on `SERVER_STOPPING`.

### H-09 [HIGH] Cross-thread unsynchronized `WorkbenchEscrow` data race during shutdown rollback and swallowed `CancellationException` causing false `INV-CNC-005` alerts in `ArmoryCommitCoordinator` *(draft `H-10`, trimmed of `C-01` overlap)*
- **Files & Lines**: [ArmoryCommitCoordinator.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt#L108), [L142-L146](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt#L142-L146), [L191](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt#L191), [L239-L243](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt#L239-L243), [L318](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt#L318), [L537-L557](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt#L537-L557); [WorkbenchEscrow.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/WorkbenchEscrow.kt#L55-L67), [L213-L220](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/WorkbenchEscrow.kt#L213-L220); cross-ref [SuitDeathListener.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitDeathListener.kt#L197-L199), [L281-L285](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitDeathListener.kt#L281-L285)
- **INV-* IDs**: `INV-THR-002`, `INV-PART-CONSERVATION`, `INV-CNC-005`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ArmoryCommitCoordinator.kt:539-541
        if (Suit.isShuttingDown) {
            val drained = workbench.rollbackCommitAndDrainDetailed()
            val payload = ArmoryDeliveryPayload(drained.entries)
```
- **Mechanism**: (1) `handleDefinitiveRollback` (`L539-541`) invokes `workbench.rollbackCommitAndDrainDetailed()` directly on `Dispatchers.IO` while `SuitArmoryGui.flushAllOpenGuisOnShutdown()` runs on the server thread against unsynchronized, non-volatile `WorkbenchEscrow.state` and `MutableMap`s (`INV-THR-002` data race). (2) `ArmoryCommitCoordinator.kt` `L108, 142, 191, 239, 318` catch `Exception` without rethrowing `CancellationException`, causing shutdown cancellation to enter `handleAmbiguous*Error` on a cancelled coroutine, fail its DB probe, and emit false `CRITICAL (INV-CNC-005)` alerts. *(Note: `DELIVERING` stranding on clean shutdown and `SuitDeathListener` post-`L282` salvage drop share root cause with `C-01`.)*
- **Recommended Fix**: Synchronize `WorkbenchEscrow` lifecycle methods (`@Synchronized`); rethrow `CancellationException` before `catch (ex: Exception)` across `ArmoryCommitCoordinator`; add IO-side `Suit.isShuttingDown` guards before `runWithSessionCheck`.

### H-10 [HIGH] `ZoneExplosionMixin` omits `ServerExplosion.hurtEntities()` — explosions destroy non-living entities (`ItemFrame`, `Painting`, `MinecartChest`, `ChestBoat`), knock players out of safezones, and multiply shield damage by `1 + N_entities` *(draft `H-11`)*
- **Files & Lines**: [ZoneExplosionMixin.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/mixin/ZoneExplosionMixin.kt#L15-L34); [ZoneEnforcementController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L242-L248), [L858-L894](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L858-L894)
- **INV-* IDs**: `INV-ZONE-001`, `INV-ZONE-004`, `INV-ZONE-005`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/mixin/ZoneExplosionMixin.kt:15-34
@Mixin(ServerExplosion::class)
abstract class ZoneExplosionMixin {
    @Inject(method = ["interactWithBlocks"], at = [At("HEAD")])
    private fun suitFilterExplodedBlocks(blocks: MutableList<BlockPos>, ci: CallbackInfo) {
        val self = this as Any as ServerExplosion
        val level = self.level()
        val center = self.center()
        val radius = self.radius().toDouble().coerceAtLeast(1.0)
        val shieldedZonesHit = HashSet<java.util.UUID>()
        blocks.removeIf { pos ->
            !ZoneBoundaryGuard.allowExplosionBlock(level, center, pos, radius, shieldedZonesHit)
        }
    }

    @Inject(method = ["createFire"], at = [At("HEAD")])
    private fun suitFilterExplosionFire(blocks: MutableList<BlockPos>, ci: CallbackInfo) {
        val self = this as Any as ServerExplosion
        blocks.removeIf { pos -> !ZoneBoundaryGuard.allowFireAt(self.level(), pos) }
    }
}
```
- **Mechanism**: Verified in MC 26.3 `ServerExplosion.hurtEntities()` bytecode (`358: invokevirtual hurtServer`, `361: pop`, `423: pushFromExplosion`, `517: hitPlayers.put`): (1) Non-living entities (`ItemFrame`, `Painting`, `MinecartChest`, `ChestBoat`) bypass `ALLOW_DAMAGE` (`LivingEntity` only) and are destroyed inside protected zones / `EVICTION_GRACE` cabins. (2) Even when `ALLOW_DAMAGE` cancels living damage, explosion knockback is still applied, blasting players/NPCs out of safezones. (3) Inside `SHIELD_ENGAGED`, one explosion triggers `1` block hit + `N_entities` separate `SIEGE_EXPLOSION` (`2.5x`) shield hits.
- **Recommended Fix**: Filter affected entities inside `ServerExplosion.hurtEntities()` via `evaluateBoundaryCross(..., EXPLOSION_ENTITY)` and deduplicate shield impacts per root zone per `ServerExplosion`.

### H-11 [HIGH] `ZoneBoundaryGuard.allowProjectileImpact` permits non-potion/non-hurting projectiles to grief blocks AND allows exterior dispenser/mob/offline projectiles to bypass `SHIELD_ENGAGED` *(draft `H-12`)*
- **Files & Lines**: [ZoneEnforcementController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L298-L388); [ZoneDispenserMixin.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/mixin/ZoneDispenserMixin.kt#L19-L32); [ZonePolicyEvaluator.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L648-L659)
- **INV-* IDs**: `INV-ZONE-001`, `INV-ZONE-004`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt:305-307, 368-384
        val fromX = owner?.x ?: projectile.x
        val fromY = owner?.y ?: projectile.y
        val fromZ = owner?.z ?: projectile.z
...
                if (!boundary.allowed) {
                    if (boundary.reason == "shield_absorbed" && boundary.zone != null && level is ServerLevel) {
                        ZoneEnforcementController.handleShieldImpact(
                            ...
                        )
                        return false
                    }
                    if (projectile is AbstractThrownPotion || projectile is AbstractHurtingProjectile) {
                        return false
                    }
                }
                true
```
- **Mechanism**: (1) `BlockHitResult` returns `false` only for `AbstractThrownPotion` and `AbstractHurtingProjectile`, allowing arrows/snowballs/eggs/tridents to shatter `DecoratedPot`, ignite `TNT`/campfires, activate redstone, and summon Channeling lightning in protected zones. (2) Exterior dispensers (≥2 blocks outside, past `ZoneDispenserMixin`'s 1-block check), mobs, and offline players have `owner == null`, so `fromX/Y/Z` falls back to impact-time `projectile.x/y/z` (already inside `SHIELD_ENGAGED`), evaluating `sameDome == true` (`ZonePolicyEvaluator.kt:651-655`) and passing straight through the Plasma Shield.
- **Recommended Fix**: Return `false` on any denied `BlockHitResult`; record projectile spawn origin on `Projectile` via Mixin instead of using impact-time coordinates.

### H-12 [HIGH] `ZoneChorusMixin` ignores Y-axis and diagonal/interior volume (roof/floor clipping into sealed zones) and `ZoneTeleportMixin` evaluates player dimension instead of pearl dimension *(draft `H-13`)*
- **Files & Lines**: [ZoneEnforcementController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L390-L437); [ZoneChorusMixin.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/mixin/ZoneChorusMixin.kt#L19-L33); [ZoneTeleportMixin.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/mixin/ZoneTeleportMixin.kt#L17-L25)
- **INV-* IDs**: `INV-ZONE-001`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt:390-392, 421-427
    fun allowEnderPearlTeleport(player: ServerPlayer, targetPos: Vec3): Boolean {
        if (ZoneEnforcementController.isZoneAdmin(player)) return true
        val dimId = player.level().dimension().identifier().toString()
...
        for ((dx, dz) in samples) {
            val check = ZoneRuntime.policyEvaluator.isZoneProtectedAgainstTeleport(
                playerUuid = player.uuid,
                dimensionId = dimId,
                toX = player.x + dx,
                toY = player.y,
                toZ = player.z + dz,
```
- **Mechanism**: (1) MC 26.3 `TeleportRandomlyConsumeEffect.apply` teleports within a `16×16×16` cube and snaps down to solid ground, while `allowChorusTeleport` checks only 9 horizontal samples at `toY = player.y` — standing above a ship's roof or below its hull clips straight inside. (2) Cross-dimension Ender Pearls check `player.level().dimension()` instead of `pearl.level().dimension()`.
- **Recommended Fix**: Validate exact 3D landing coordinates inside `LivingEntity.randomTeleport` / `TeleportRandomlyConsumeEffect`; pass `pearl.level().dimension()` into `allowEnderPearlTeleport`.

### H-13 [HIGH] `DropperBlock`/`CrafterBlock` bypass `ZoneDispenserMixin` & `ZoneHopperMixin` for container injection, and non-menu `Container` blocks + mounted `AbstractChestedHorse` bypass `WITHDRAW_ONLY` *(draft `H-14`)*
- **Files & Lines**: [ZoneDispenserMixin.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/mixin/ZoneDispenserMixin.kt#L17-L33); [ZoneEnforcementController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L706-L756), [L986-L1015](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L986-L1015), [L1102-L1115](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L1102-L1115)
- **INV-* IDs**: `INV-ZONE-001`, `INV-ZONE-002`, `INV-ZONE-005`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/mixin/ZoneDispenserMixin.kt:17-19
@Mixin(DispenserBlock::class)
abstract class ZoneDispenserMixin {
    @Inject(method = ["dispenseFrom"], at = [At("HEAD")], cancellable = true)

// suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt:707-708, 1103-1107
            val isContainerBlock = (blockEntity is Container || blockEntity is MenuProvider) &&
                state.block != Blocks.ENDER_CHEST
...
            val withdrawSession = withdrawOnlySessions[uuid]
            if (withdrawSession != null) {
                if (player.containerMenu === player.inventoryMenu) {
                    withdrawOnlySessions.remove(uuid)
                } else if (!ZoneWithdrawOnlyGuard.isSessionActive(withdrawSession.graceEndsAt, now)) {
```
- **Mechanism**: Verified in MC 26.3 bytecode: (1) `DropperBlock.dispenseFrom` overrides without calling `super` and `CrafterBlock` extends `BaseEntityBlock`; both inject items into border containers via `HopperBlockEntity.addItem`. (2) `DecoratedPotBlockEntity`, `ChiseledBookShelfBlockEntity`, and `JukeboxBlockEntity` implement `Container` without `MenuProvider`, bypassing `ZoneWithdrawOnlyContainerMixin`. (3) Mounting an `AbstractChestedHorse` keeps `containerMenu === inventoryMenu`, causing the 2-tick cleaner (`L1105`) to wipe `withdrawOnlySessions`, after which pressing `E` opens `openHorseInventory` unrestricted.
- **Recommended Fix**: Mix into `DropperBlock`/`CrafterBlock`; block item-insertion clicks on non-`MenuProvider` containers during `AllowWithdrawOnly`; hook `ServerPlayer.openHorseInventory`.

### H-14 [HIGH] `ZoneService.dispatchExpiredLeaseEvictions` inverts global lock DAG (AB-BA deadlock with `deleteZone`/`revokeLease`) and can permanently drop eviction SPI callbacks on refresh error *(draft `H-15`)*
- **Files & Lines**: [ZoneService.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L350-L371), [L828-L866](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L828-L866), [L902-L981](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L902-L981)
- **INV-* IDs**: `INV-ZONE-002`, `INV-ZONE-005`
- **Verbatim Quote**:
```kotlin
// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt:923-931, 962-969, 974-979
                SELECT zl.lease_id, zl.zone_id, z.zone_key, zl.tenant_uuid, zl.lease_type, zl.expires_at, zl.grace_ends_at
                FROM zone_leases zl
                JOIN zones z ON z.zone_id = zl.zone_id
                WHERE zl.revoked_at IS NULL
                  AND zl.eviction_dispatched_at IS NULL
                  AND zl.grace_ends_at <= NOW()
                ORDER BY zl.grace_ends_at ASC
                LIMIT 64
                FOR UPDATE OF zl SKIP LOCKED
...
                recordAudit(
                    jdbc,
                    ev.zoneId,
                    "LEASE_EVICTION_FINALIZED",
                    null,
                    ev.tenantUuid,
                    """{"leaseId":"${ev.leaseId}","leaseType":"${ev.leaseType.name}"}"""
                )
...
        if (claimed.isNotEmpty()) {
            snapshotCache.refreshFromDatabase(db)
            for (ev in claimed) {
                evictionHandler.onLeaseEvictionFinalized(ev)
            }
        }
```
- **Mechanism**: (1) `dispatchExpiredLeaseEvictions` acquires `FOR UPDATE` on `zone_leases` first, then `recordAudit` inserts into `zone_audit_events` (`V8:207` FK `zone_id REFERENCES zones(zone_id)` → `FOR KEY SHARE` on `zones`), inverting `deleteZone`/`revokeLease` (`zones FOR UPDATE -> zone_leases`) and causing `40P01` deadlocks. (2) If `snapshotCache.refreshFromDatabase(db)` (`L975`) throws after `eviction_dispatched_at = NOW()` commits, `evictionHandler.onLeaseEvictionFinalized` (`L977`) never runs and those evictions are permanently dropped.
- **Recommended Fix**: Use `FOR NO KEY UPDATE` on non-delete zone locks or lock parent `zones FOR KEY SHARE` before `zone_leases`; decouple `evictionHandler` dispatch from `refreshFromDatabase` failures.

### H-15 [HIGH] Same-zone `MinecartHopper` container siphoning & horizontal edge vacuum bypass `ZoneHopperMixin` / `HOPPER_TRANSFER` in all protected zones *(Challenger 2 Discovery)*
- **Files & Lines**: [ZoneHopperMixin.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/mixin/ZoneHopperMixin.kt#L37-L49); [ZonePolicyEvaluator.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L630-L647)
- **INV-* IDs**: `INV-ZONE-001`, `INV-ZONE-005`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/mixin/ZoneHopperMixin.kt:37-49
        @JvmStatic
        @Inject(method = ["suckInItems"], at = [At("HEAD")], cancellable = true)
        private fun suitBlockZoneHopperSuck(
            level: Level,
            hopper: Hopper,
            cir: CallbackInfoReturnable<Boolean>
        ) {
            val hopperPos = BlockPos.containing(hopper.levelX, hopper.levelY, hopper.levelZ)
            val sourcePos = hopperPos.above()
            if (!ZoneBoundaryGuard.allowHopperTransfer(level, sourcePos, hopperPos)) {
                cir.setReturnValue(false)
            }
        }
```
- **Mechanism**: (1) Pushing a `MinecartHopper` from wilderness under chests inside any protected zone (`MOTHERSHIP`, `ADMIN_PUBLIC`, `GUILD_SHIP`, `GUILD_OUTPOST`) puts both `sourcePos` and `hopperPos` in the same zone (`crossesDifferentZones == false`), so `allowHopperTransfer` returns `true` and siphons chests at 20 items/sec. (2) A `MinecartHopper` parked `0.1` blocks outside a zone's X/Z border has both integer `BlockPos` outside the zone while its `1×1×1` `getSuckAabb()` reaches `0.4` blocks inside, vacuuming dropped items and border container entities.
- **Recommended Fix**: For `hopper is MinecartHopper`, deny `suckInItems` whenever any corner of its suck AABB intersects a non-`BREACHED` protected zone with `CONTAINER_ACCESS=DENY` or an active/grace exclusive lease (unless authorized via recorded owner UUID).

### H-16 [HIGH] `ZoneLavaMixin` misses `LavaFluid.randomTick` cross-boundary fire ignition, letting exterior lava + planks ignite fire inside `FIRE_SPREAD=DENY` zones *(Challenger 2 Discovery)*
- **Files & Lines**: [ZoneLavaMixin.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/mixin/ZoneLavaMixin.kt#L39-L48)
- **INV-* IDs**: `INV-ZONE-001`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/mixin/ZoneLavaMixin.kt:39-48
    @Inject(method = ["isFlammable"], at = [At("HEAD")], cancellable = true)
    private fun suitBlockLavaZoneIgnition(
        level: LevelReader,
        pos: BlockPos,
        cir: CallbackInfoReturnable<Boolean>
    ) {
        if (level is Level && !ZoneBoundaryGuard.allowFireAt(level, pos)) {
            cir.setReturnValue(false)
        }
    }
```
- **Mechanism**: Verified in MC 26.3 `LavaFluid.randomTick` bytecode: (1) Branch 1 picks an interior air block `targetPos` and checks `isFlammable` on an **exterior** adjacent plank → returns `true` → calls `level.setBlockAndUpdate(targetPos, fire)` **inside** the protected zone. (2) Branch 2 checks `isFlammable` on an exterior flammable block at `minY - 1` → returns `true` → places fire at `outsidePos.above()` (`minY`) **inside** the zone.
- **Recommended Fix**: Intercept `setBlockAndUpdate` inside `LavaFluid.randomTick` (or guard `hasFlammableNeighbours` on `targetPos` plus both `pos` and `pos.above()` in `isFlammable`) via `ZoneBoundaryGuard.allowFireAt`.

### H-17 [HIGH] 7 `ZoneService` write methods violate global lock DAG (`guilds FOR UPDATE -> users FOR KEY SHARE`), `SuitService`/`SuitArmoryService` lock `users FOR UPDATE`, and missing `ensureUserRow(actorUuid)` causes FK `23503` *(Challenger 2 Discovery)*
- **Files & Lines**: [ZoneService.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L79-L166), [L251-L303](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L251-L303), [L456-L486](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L456-L486), [L578-L635](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L578-L635), [L701-L779](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L701-L779), [L1012-L1086](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L1012-L1086), [L1565-L1610](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L1565-L1610); [SuitService.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitService.kt#L550-L558); [SuitArmoryService.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitArmoryService.kt#L861-L869)
- **INV-* IDs**: `INV-CNC-002`, `INV-ZONE-004`, `INV-ZONE-005`
- **Verbatim Quote**:
```kotlin
// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt:456-468
            val preGuildId = findZoneOwnerGuildId(jdbc, zoneId)
            val leaderUuid = if (preGuildId != null) lockGuildLeader(jdbc, preGuildId) else null
            val zone = lockZoneForUpdate(jdbc, zoneId)
                ?: return@dbQuery ZoneActionResult.fail("존재하지 않는 구역입니다.")
            if (!canManageZone(jdbc, actorUuid, isAdmin, zone, leaderUuid)) {
                return@dbQuery ZoneActionResult.fail("구역 ACL을 관리할 권한이 없습니다.")
            }

            val aclId = UUID.randomUUID()
            val savedId = jdbc.prepareStatement(
                """
                INSERT INTO zone_acls (acl_id, zone_id, subject_type, subject_id, subject_sub_id, permissions_mask, effect, created_by, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, NOW())

// suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitService.kt:550-551
    private fun lockUserBalance(conn: Connection, userUuid: UUID): Long {
        conn.prepareStatement("SELECT balance FROM users WHERE uuid = ? FOR UPDATE").use { stmt ->
```
- **Mechanism**: (1) `createRootZone`, `createSubzone`, `setAcl`, `banPlayer`, `grantLease`, `scheduleShieldWindow`, and `configureShieldParams` lock `guilds FOR UPDATE` before inserting FK references to `users(actorUuid)` (`FOR KEY SHARE`), deadlocking (`40P01`) against `ZoneService.rechargeShieldBattery` (`users FOR UPDATE -> guilds FOR UPDATE`). (2) `SuitService.lockUserBalance` (`L551`) and `SuitArmoryService.lockUserBalance` (`L862`) also use `FOR UPDATE` instead of `FOR NO KEY UPDATE`. (3) None of the 7 `ZoneService` methods calls `ensureUserRow(actorUuid)`, hitting FK `23503` if an early-join actor lacks a `users` row.
- **Recommended Fix**: Switch all `users.balance` locks (`BazaarService`, `ZoneService`, `SuitService`, `SuitArmoryService`) to `FOR NO KEY UPDATE`; ensure/lock `actorUuid` (sorted with any second user UUID) before `lockGuildLeader` in all 7 `ZoneService` methods.

### H-18 [HIGH] Interior explosions inside `SHIELD_ENGAGED` drain own Plasma Shield (`sameDome` omitted) AND `LivingEntityHurtMixin` mitigates damage before `ALLOW_DAMAGE`, halving exterior shield damage on armored defenders *(Challenger 2 Discovery)*
- **Files & Lines**: [ZonePolicyEvaluator.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L612-L629); [ZoneEnforcementController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L874-L894); [LivingEntityHurtMixin.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/mixin/LivingEntityHurtMixin.kt#L25-L39)
- **INV-* IDs**: `INV-ZONE-004`, `INV-ZONE-001`
- **Verbatim Quote**:
```kotlin
// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt:621-629
            BoundaryActionKind.EXPLOSION_ENTITY -> {
                if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.EXPLOSION_ENTITY_DAMAGE, snapshot)) {
                    val state = effectiveOperationalState(toPrimary, snapshot, now)
                    val reason = if (state == ZoneOperationalState.SHIELD_ENGAGED) "shield_absorbed" else "구역 내 폭발 엔티티 피해가 차단됩니다."
                    ZoneDecision(false, reason, toPrimary)
                } else {
                    ZoneDecision(true)
                }
            }

// suit-game/src/main/kotlin/prd/minecraft/suit/mixin/LivingEntityHurtMixin.kt:25-39
    @ModifyVariable(
        method = ["hurtServer"],
        at = [At("HEAD")],
        argsOnly = true,
        ordinal = 0
    )
    private fun suitMitigateIncomingDamage(
        amount: Float,
        level: ServerLevel,
        damageSource: DamageSource
    ): Float {
        val self = this as Any
        if (self !is ServerPlayer || amount <= 0.0f) return amount
        return SuitDefenseMitigation.mitigateIncomingDamage(self, damageSource, amount)
    }
```
- **Mechanism**: (1) `EXPLOSION_BLOCK` and `EXPLOSION_ENTITY` never check `sameDome`, and `ZoneEnforcementController.kt:877-878` passes `entity.x/y/z` for both origin and destination — so interior explosions inside `SHIELD_ENGAGED` drain the defenders' own Plasma Shield at `2.5x`. (2) `LivingEntityHurtMixin` runs at `HEAD` of `hurtServer` BEFORE Fabric's `ALLOW_DAMAGE`, so a defender wearing `armor_spaced_hull` (`-60%` explosion / `-45%` ballistic) erroneously reduces the outer dome's absorbed shield damage by up to 60% and wastes full NBT/Gson parsing on cancelled hits.
- **Recommended Fix**: Enforce `!sameDome` in `EXPLOSION_BLOCK`/`EXPLOSION_ENTITY` using `damageSource.sourcePosition`; move `suitMitigateIncomingDamage` injection after Fabric's `ALLOW_DAMAGE` gate.

---

## PART III — MEDIUM Findings (17: `M-01` ~ `M-17`)

### M-01 [MEDIUM] Post-commit `SocialSnapshotCache.refreshFromDatabase` failures leave social permissions and IFF permanently stale `[Stage 1 API]`
- **Files & Lines**: [SocialService.kt](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L533-L536), [L625-L627](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L625-L627), [L680-L682](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L680-L682), [L1106-L1108](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L1106-L1108); [SocialSnapshotCache.kt](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialSnapshotCache.kt#L101-L122)
- **INV-* IDs**: `INV-SOC-002`
- **Verbatim Quote**:
```kotlin
// social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt:533-536
        if (result.success) {
            snapshotCache.refreshFromDatabase(db)
        }
        return result
```
- **Mechanism**: No dirty flag or periodic reconciliation exists; a transient DB error during post-commit refresh leaves kicked members, disbanded guilds, or revoked mercenaries active in `SocialSnapshotCache` indefinitely.
- **Recommended Fix**: Track a dirty flag in `SocialSnapshotCache` with bounded retry / periodic reconciliation.

### M-02 [MEDIUM] `V7_1` rollback SQL drops `status` column without revoking `PENDING` mercenary offers, silently promoting unaccepted offers to active contracts
- **Files & Lines**: [V7_1__rollback_social_consent_and_constraints.sql](../../social/src/main/resources/db/rollback/V7_1__rollback_social_consent_and_constraints.sql#L1-L6); [V7_1__harden_social_consent_and_constraints.sql](../../social/src/main/resources/db/migration/V7_1__harden_social_consent_and_constraints.sql#L28-L35)
- **INV-* IDs**: `INV-SOC-001`
- **Verbatim Quote**:
```sql
-- social/src/main/resources/db/rollback/V7_1__rollback_social_consent_and_constraints.sql:2-6
ALTER TABLE guild_mercenary_contracts
    DROP CONSTRAINT IF EXISTS chk_guild_merc_accepted_at,
    DROP CONSTRAINT IF EXISTS chk_guild_merc_status,
    DROP COLUMN IF EXISTS accepted_at,
    DROP COLUMN IF EXISTS status;
```
- **Mechanism**: Dropping `status` leaves `PENDING` rows with `revoked_at IS NULL`, promoting them into active contracts under V7 queries or re-applied `V7_1` (`DEFAULT 'ACCEPTED'`).
- **Recommended Fix**: Run `UPDATE guild_mercenary_contracts SET revoked_at = NOW() WHERE status = 'PENDING' AND revoked_at IS NULL;` prior to `ALTER TABLE`.

### M-03 [MEDIUM] `/suit config audit` bypasses `DEV_DEBUG` tier restriction and leaks `DEV_DEBUG` parameter values/history to `COUNCIL` (`COMMANDS_GAMEMASTER`) operators
- **Files & Lines**: [SuitConfigSubcommand.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/SuitConfigSubcommand.kt#L77-L87), [L94-L108](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/SuitConfigSubcommand.kt#L94-L108), [L233-L243](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/SuitConfigSubcommand.kt#L233-L243)
- **INV-* IDs**: `INV-IDN-001`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/command/SuitConfigSubcommand.kt:77-79, 242
            .then(
                Commands.literal("audit")
                    .requires(::hasOperatorPermission)
...
                val logs = DynamicParameterRegistry.listAuditLogs(handle, paramKey, limit = 10)
```
- **Mechanism**: `audit` requires only `hasOperatorPermission` (`COMMANDS_GAMEMASTER` or `COMMANDS_ADMIN`) and queries `parameter_audit_log` without filtering out `DEV_DEBUG` parameters.
- **Recommended Fix**: Filter `parameter_audit_log` joined with `system_parameters.access_tier <> 'DEV_DEBUG'` when `!hasFullAdminPermission(source)`.

### M-04 [MEDIUM] `SocialService.acceptMercenaryContract` omits `isBlockedEitherWay` check, allowing blocked players to accept pending mercenary offers `[Stage 1 API]`
- **Files & Lines**: [SocialService.kt](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L867-L869), [L966-L1006](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L966-L1006)
- **INV-* IDs**: `INV-SOC-001`
- **Verbatim Quote**:
```kotlin
// social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt:992-994
            if (contractRow.second != MercenaryContractStatus.PENDING) {
                return@dbQuery SocialActionResult.fail("이미 수락된 용병 계약입니다.")
            }
```
- **Mechanism**: Unlike `acceptFriendRequest` and `PartyManager.acceptInvite`, `acceptMercenaryContract` never checks `isBlockedEitherWay` against `created_by` or `leaderUuid` (line 962 discards `leaderUuid`).
- **Recommended Fix**: Reject acceptance if `isBlockedEitherWay(jdbc, contractRow.first, mercenaryUuid) || isBlockedEitherWay(jdbc, leaderUuid, mercenaryUuid)`.

### M-05 [MEDIUM] `SocialService.addMember` performs unilateral zero-consent guild induction without block checks, enabling enemy mercenary sabotage *(draft `H-06`, downgraded `[Stage 1 API]`)*
- **Files & Lines**: [SocialService.kt](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt#L299-L351)
- **INV-* IDs**: `INV-SOC-001`, `INV-SOC-002`
- **Verbatim Quote**:
```kotlin
// social/src/main/kotlin/prd/minecraft/suit/social/SocialService.kt:342-351
                // Revoke any active/pending mercenary contracts with the joined guild itself or WAR/HOSTILE guilds.
                for (employerId in employerGuildIds) {
                    val conflicting = employerId == guildId || run {
                        val dip = findDiplomacyStatusLocked(jdbc, CanonicalUuidPair.of(guildId, employerId))
                        dip == DiplomacyStatus.WAR || dip == DiplomacyStatus.HOSTILE
                    }
                    if (conflicting) {
                        revokeMercenaryContractsForUserAndGuild(jdbc, targetUserUuid, employerId)
                    }
                }
```
- **Mechanism**: `addMember` requires zero consent from `targetUserUuid` and omits `isBlockedEitherWay`; an enemy guild officer with `RECRUIT` can forcibly induct a rival guild's hired mercenary, auto-revoking their active contract (`L342-351`). Downgraded from `HIGH` to `MEDIUM` because no `/guild` command is wired in `:suit-game` yet (must fix before exposing commands).
- **Recommended Fix**: Replace public `addMember` with two-step `guild_invitations` (`inviteToGuild` + `acceptGuildInvite`) with `isBlockedEitherWay` checks.

### M-06 [MEDIUM] `BazaarSettlementGui` truncates unclaimed `AVAILABLE` / `DELIVERING` settlements behind 225 recent `DELIVERED` rows and falsely displays `미수령 0건`
- **Files & Lines**: [BazaarSettlementGui.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarSettlementGui.kt#L72-L76), [L97-L100](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarSettlementGui.kt#L97-L100), [L127-L138](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarSettlementGui.kt#L127-L138); [BazaarService.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt#L977-L995)
- **INV-* IDs**: `INV-CONS-006`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarSettlementGui.kt:72, 97-98
                val rows = service.listSettlementsForOwner(playerUuid, newestFirst = true, limit = 225)
...
        val availableCount = settlements.count { it.status == SettlementStatus.AVAILABLE }
        title = Component.literal("정산함 (미수령 ${availableCount}건 | ${page + 1}/$totalPages)")
```
- **Mechanism**: Every `instantBuy` (`H-9`) appends a `DELIVERED` settlement row; once >225 delivered rows exist, older `AVAILABLE`/`DELIVERING` settlements disappear from `/bazaar history` and the GUI misleadingly displays `미수령 0건`.
- **Recommended Fix**: Order `AVAILABLE` and `DELIVERING` rows ahead of `DELIVERED` history and display true `COUNT(*)` of `AVAILABLE` settlements.

### M-07 [MEDIUM] Per-instance GUI cooldown bypass and unthrottled `/bazaar` / `/bazaar history` / `/bazaar orders` allow single-player HikariCP pool exhaustion
- **Files & Lines**: [BazaarMarketGui.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarMarketGui.kt#L35-L42), [L54-L60](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarMarketGui.kt#L54-L60), [L251-L254](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarMarketGui.kt#L251-L254), [L314-L319](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarMarketGui.kt#L314-L319); [BazaarSettlementGui.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarSettlementGui.kt#L34-L41), [L53-L59](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarSettlementGui.kt#L53-L59), [L151-L153](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarSettlementGui.kt#L151-L153), [L228-L233](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarSettlementGui.kt#L228-L233); [BazaarCommand.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/BazaarCommand.kt#L39-L43), [L146-L188](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/BazaarCommand.kt#L146-L188), [L202-L208](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/BazaarCommand.kt#L202-L208)
- **INV-* IDs**: `INV-THR-001`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarMarketGui.kt:36, 41, 318
    private var lastRefreshMs: Long = 0L
...
        refreshAsync(bypassCooldown = true)
...
            BazaarMarketGui(player).open()
```
- **Mechanism**: `lastRefreshMs` is per-instance and `init` passes `bypassCooldown = true`; spamming `/bazaar`, `/bazaar history`, `/bazaar orders`, or toggling GUI tabs spawns unlimited concurrent DB queries (including full-table scans on `bazaar_orders`), saturating the 10-connection HikariCP pool (`DatabaseConfig.maxPoolSize = 10`).
- **Recommended Fix**: Enforce a per-player read cooldown / single-flight map across GUIs and `/bazaar orders` (pruned on disconnect) and briefly cache market summaries.

### M-08 [MEDIUM] `LazyStorageFeeCalculator` uses `Double` + `floor(...)`, allowing 100% storage-fee evasion on small fills
- **Files & Lines**: [LazyStorageFeeCalculator.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/LazyStorageFeeCalculator.kt#L33-L41)
- **INV-* IDs**: `INV-CONS-004`, `INV-CONS-005`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/LazyStorageFeeCalculator.kt:33-35
        val elapsedMillis = Duration.between(createdAt, filledAt).toMillis().coerceAtLeast(0L)
        val elapsedHours = elapsedMillis / MILLIS_PER_HOUR
        val rawFee = floor(grossProceeds.toDouble() * feeRatePerHour * elapsedHours).toLong()
```
- **Mechanism**: Unlike `M-8`'s `BigDecimal`/`CEILING` trade tax, `LazyStorageFeeCalculator` uses `Double` + `floor`, letting 1-unit fills pay `0L` whenever `grossProceeds * feeRatePerHour * elapsedHours < 1.0` (once Council enables non-zero `bazaar.storage_fee_rate_per_hour`) and losing integer precision above $2^{53}$.
- **Recommended Fix**: Compute with `BigDecimal` + `RoundingMode.CEILING` when `elapsedMillis > 0 && feeRatePerHour > 0.0`, clamped to `[0L, grossProceeds]`.

### M-09 [MEDIUM] `Polygon2DWithY.parseJson` rejects JVM scientific notation (`1.0E7`, `1.0E-4`), permanently bricking `ZoneSnapshotCache.refreshFromDatabase` and `PROD` startup *(draft `H-16`, downgraded `[API/SQL-only]`)*
- **Files & Lines**: [ZoneGeometry.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneGeometry.kt#L361-L362), [L383-L393](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneGeometry.kt#L383-L393); [ZoneService.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L1890-L1913); [Suit.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/Suit.kt#L92-L99)
- **INV-* IDs**: `INV-ZONE-003`, `INV-ZONE-005`
- **Verbatim Quote**:
```kotlin
// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneGeometry.kt:361-362, 384
        fun toJson(): String =
            vertices.joinToString(prefix = "[", postfix = "]") { "[${it.x},${it.z}]" }
...
            private val PAIR_REGEX = Regex("\\[\\s*(-?\\d+(?:\\.\\d+)?)\\s*,\\s*(-?\\d+(?:\\.\\d+)?)\\s*]")
```
- **Mechanism**: Coordinates with `|coord| >= 1e7` (within Minecraft's `±30M` border) or `0 < |coord| < 1e-3` serialize via `Double.toString()` as `1.0E7` / `1.0E-4`, which `PAIR_REGEX` rejects — silently dropping vertices or throwing `IllegalArgumentException` and breaking every `ZoneSnapshotCache.refreshFromDatabase()` and `PROD` restart. Downgraded from `HIGH` to `MEDIUM` because `ZoneCommand` currently constructs only `Aabb3D` (API/SQL trigger only today).
- **Recommended Fix**: Support exponent notation (`(?:[eE][+-]?\\d+)?`) or strict JSON array parsing and enforce Minecraft world-border coordinate bounds (`±30_000_000`).

### M-10 [MEDIUM] Closing Armory GUI while `COMMITTING` removes it from `openGuis`, bypassing `keepInventory=false` death-site rollback drops
- **Files & Lines**: [SuitArmoryGui.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/SuitArmoryGui.kt#L166-L192), [L699-L702](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/SuitArmoryGui.kt#L699-L702)
- **INV-* IDs**: `INV-PART-CONSERVATION`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/gui/SuitArmoryGui.kt:171, 699-702
        openGuis.remove(viewer.uuid, this)
...
        fun onPlayerConfirmedDeath(player: ServerPlayer) {
            val gui = openGuis.remove(player.uuid) ?: return
            gui.settleEscrowOnClose(isDeathHook = true, isDisconnectHook = false, synchronousDbFlush = false)
        }
```
- **Mechanism**: Closing the GUI (ESC or walking out of station range) right after clicking Commit removes it from `openGuis` while still `COMMITTING`; dying before DB rollback completes bypasses `recordDeathDuringCommit` and stashes uncommitted PvP loot safely in PostgreSQL `ROLLBACK_ESCROW`.
- **Recommended Fix**: Track committing `ArmoryWorkbenchSession`s separately until `COMMITTED`/`ABORTED` finalization and notify them in `onPlayerConfirmedDeath`.

### M-11 [MEDIUM] `SuitPartRegistry` missing `Mutex` serialization for DB write+publish, missing `CancellationException` rethrow, and stale `lastErrorMessage`
- **Files & Lines**: [SuitPartRegistry.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitPartRegistry.kt#L47-L53), [L79-L97](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitPartRegistry.kt#L79-L97), [L103-L143](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitPartRegistry.kt#L103-L143), [L145-L190](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitPartRegistry.kt#L145-L190), [L192-L211](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitPartRegistry.kt#L192-L211)
- **INV-* IDs**: `INV-THR-001`, `INV-SPEC-IMMUTABLE`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitPartRegistry.kt:132-134, 187-188
        } catch (ex: Exception) {
            Suit.logger.error("Failed to load suit_part_definitions from PostgreSQL; falling back to default catalog", ex)
            currentSnapshot.set(defaultSnapshot)
...
        currentSnapshot.set(nextSnap)
        currentLoadSource.set(RegistryLoadSource.DATABASE)
```
- **Mechanism**: Unlike `SuitBlueprintRegistry`, `SuitPartRegistry` has no `Mutex` serializing DB mutations with `AtomicReference` publication (allowing out-of-order stale snapshots); `loadFromDatabaseOrFallback` swallows `CancellationException` and resets to defaults; `upsertPartDefinition`/`retirePartDefinition` never clear `lastErrorMessage`.
- **Recommended Fix**: Add `registryRefreshMutex`, rethrow `CancellationException`, and clear `lastErrorMessage` on successful DB upserts/retires.

### M-12 [MEDIUM] `SuitArmoryService.tuneExistingSuitInternal` violates global lock DAG (`suits` → `users`) and omits `delivery_status = 'DELIVERED'` precondition
- **Files & Lines**: [SuitArmoryService.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitArmoryService.kt#L390-L429), [L437-L471](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitArmoryService.kt#L437-L471)
- **INV-* IDs**: `INV-CNC-002`, `INV-CNC-003`, `INV-CORE-ONCE`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitArmoryService.kt:392-395, 423-424
            SELECT status, sealed, tuning_count
            FROM suits
            WHERE suit_uuid = ?
            FOR UPDATE
...
        if (tuningFeeCoins > 0L) {
            val balance = lockUserBalance(conn, actorUuid)
```
- **Mechanism**: Locks `suits FOR UPDATE` before `users FOR UPDATE` (violating `.agent/architecture.md:48` global lock DAG) and does not verify `delivery_status = 'DELIVERED'` before mutating specs and issuing a `TUNED_OUTPUT` delivery.
- **Recommended Fix**: Lock `users` (`FOR NO KEY UPDATE`) before `suits`, and require `delivery_status = 'DELIVERED'` in both `SELECT` and `UPDATE`.

### M-13 [MEDIUM] `V5` and `V6` rollback SQL scripts fail with FK violation (`23503`) when rolled-back parameters have `parameter_audit_log` history
- **Files & Lines**: [V5__rollback_suit_cores_and_armory.sql](../../suit-game/src/main/resources/db/rollback/V5__rollback_suit_cores_and_armory.sql#L4-L9); [V6__rollback_harden_armory_integrity_and_deliveries.sql](../../suit-game/src/main/resources/db/rollback/V6__rollback_harden_armory_integrity_and_deliveries.sql#L9-L13); [V4__create_blueprints_and_system_parameters.sql](../../suit-game/src/main/resources/db/migration/V4__create_blueprints_and_system_parameters.sql#L33-L41)
- **INV-* IDs**: `None` (`AGENTS.md` §3.6 / `ADR-007` schema rollback safety)
- **Verbatim Quote**:
```sql
-- suit-game/src/main/resources/db/migration/V4__create_blueprints_and_system_parameters.sql:35
    param_key VARCHAR(128) NOT NULL REFERENCES system_parameters(param_key),

-- suit-game/src/main/resources/db/rollback/V5__rollback_suit_cores_and_armory.sql:4-9
DELETE FROM system_parameters
WHERE param_key IN (
    'suit.armory.default_tuning_fee_coins',
    'suit.armory.require_zone',
    'suit.death.part_drop_rate'
);
```
- **Mechanism**: `parameter_audit_log.param_key` uses default `ON DELETE NO ACTION`; modifying any V5/V6 parameter via `/suit config set` makes both rollback scripts fail with PostgreSQL error `23503`.
- **Recommended Fix**: Delete matching `parameter_audit_log` rows before `DELETE FROM system_parameters` in both rollback scripts.

### M-14 [MEDIUM] `ZoneGeometry` concave polygon containment bypass (`fullyContains`) and `Aabb3D.contains` closed upper bound (`<= max + 1.0`) desync with `chunkKeys()` & adjacent subzones
- **Files & Lines**: [ZoneGeometry.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneGeometry.kt#L42-L57), [L137-L154](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneGeometry.kt#L137-L154), [L225-L228](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneGeometry.kt#L225-L228); [ZoneSnapshotCache.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneSnapshotCache.kt#L64-L79)
- **INV-* IDs**: `INV-ZONE-003`, `INV-ZONE-005`
- **Verbatim Quote**:
```kotlin
// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneGeometry.kt:152, 225-228
                is Polygon2DWithY -> child.vertices.all { v -> containsHorizontal(v.x, v.z) }
...
        override fun contains(x: Double, y: Double, z: Double): Boolean =
            x >= minX && x <= (maxX + 1.0) &&
                y >= minY && y <= (maxY + 1.0) &&
                z >= minZ && z <= (maxZ + 1.0)
```
- **Mechanism**: (1) `Polygon2DWithY.fullyContains(Polygon2DWithY)` tests only child vertices (allowing edges to cut across a concave parent's exterior notch), and `CylinderY` checks only 32 perimeter points. (2) Closed upper bound `<= max + 1.0` disagrees with `chunkKeys()` (`floorDiv(max, 16)`) at chunk borders (e.g., `x=16.0` for `maxX=15`) and causes adjacent non-overlapping subzones `[0..10]` and `[11..20]` to overlap on `x=11.0`.
- **Recommended Fix**: Add edge-crossing, midpoint, and point-to-segment distance checks in `fullyContains`; use half-open `[min, max + 1.0)` in `contains()`.

### M-15 [MEDIUM] Unenforced `ZoneFlag.ITEM_PICKUP_DROP`, missing `isWorldModifyingItem`/Wither/FallingBlock/Sponge guards, `ALLOW_PASS` ban eviction skip, and stale shield window display in `/zone`
- **Files & Lines**: [ZoneModels.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneModels.kt#L80); [ZoneEnforcementController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L1059-L1088), [L1203-L1205](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L1203-L1205); [ZoneCommand.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/ZoneCommand.kt#L461-L465), [L827-L841](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/ZoneCommand.kt#L827-L841)
- **INV-* IDs**: `INV-ZONE-001`, `INV-ZONE-004`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt:1203-1204
        // Already inside the zone (e.g., lease expired, newly banned, or logged in inside): run grace countdown!
        if (zone.trespassPolicy == TrespassPolicy.ALLOW_PASS) return
```
- **Mechanism**: (1) `ZoneFlag.ITEM_PICKUP_DROP` has 0 enforcement call sites. (2) `isWorldModifyingItem` omits `PotionItem`/`BottleItem`/`EnderEyeItem`/`LeadItem`/`NameTagItem`; no guards exist for `WitherBoss` block-break, `FallingBlockEntity` drop-in, or `SpongeBlock`. (3) Banned players (`DenyBanned`) inside `ALLOW_PASS` zones skip eviction at `L1204`. (4) `/zone info` and `/zone shield status` display raw `activeStartMinuteUtc`/`activeDurationMinutes` instead of `ZoneShieldEvaluator.effectiveWindowAt(schedule, now)`.
- **Recommended Fix**: Enforce or hide `ITEM_PICKUP_DROP`; expand item/Wither/FallingBlock/Sponge guards; never skip eviction on `DenyBanned`; display `effectiveWindowAt`.

### M-16 [MEDIUM] Dynamic parameter `zone.shield.coin_per_hp` is never seeded in `V4`–`V8` Flyway migrations, breaking `/suit config set zone.shield.coin_per_hp` *(Challenger 2 Discovery)*
- **Files & Lines**: [DynamicParameterRegistry.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/config/DynamicParameterRegistry.kt#L193-L194), [L414](../../suit-game/src/main/kotlin/prd/minecraft/suit/config/DynamicParameterRegistry.kt#L414); [ZoneEnforcementController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L657-L660)
- **INV-* IDs**: `INV-ZONE-004`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/config/DynamicParameterRegistry.kt:193-194, 414
            val existing = lockParameterRow(conn, paramKey)
                ?: throw IllegalArgumentException("Unknown system parameter: $paramKey")
...
            shieldCoinPerHp = longOr("zone.shield.coin_per_hp", 10L)
```
- **Mechanism**: No Flyway migration (`V4`–`V8`) inserts `zone.shield.coin_per_hp` into `system_parameters`, so `updateParameter` rejects it as unknown and operators/COUNCIL cannot view or adjust shield battery cost dynamically (permanently stuck at fallback `10L`).
- **Recommended Fix**: Seed `zone.shield.coin_per_hp` in the next Flyway migration (with `parameter_audit_log`-safe rollback).

### M-17 [MEDIUM] Post-commit `ZoneSnapshotCache.refreshFromDatabase` failures leave zones permanently stale, and `ZoneCommand` (13×), `PlayerJoinListener`, `BalanceCommand`, `SuitArmoryGui` swallow `CancellationException` / omit `Suit.isShuttingDown` *(Challenger 2 Discovery)*
- **Files & Lines**: [ZoneService.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L201-L203), [L372-L374](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L372-L374), [L974-L979](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L974-L979), [L1537-L1541](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneService.kt#L1537-L1541); [ZoneCommand.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/ZoneCommand.kt#L528-L545); [PlayerJoinListener.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/event/PlayerJoinListener.kt#L41-L43); [BalanceCommand.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/BalanceCommand.kt#L44-L49); [SuitArmoryGui.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/SuitArmoryGui.kt#L867-L873)
- **INV-* IDs**: `INV-ZONE-003`, `INV-THR-001`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/command/ZoneCommand.kt:528-545
        Suit.ioScope.launch {
            val res = runCatching {
                ZoneRuntime.createService(handle).createRootZone(
                    actorUuid = actorUuid,
                    isAdmin = isAdmin,
                    rawZoneKey = key,
                    rawDisplayName = key,
                    zoneType = zoneType,
                    dimensionId = dimId,
                    bounds = bounds,
                    ownerGuildId = ownerGuildId
                )
            }.getOrElse { ex ->
                Suit.logger.error("Failed to create zone {}", key, ex)
                prd.minecraft.suit.zone.ZoneActionResult.fail("구역 생성 중 오류가 발생했습니다.")
            }
            sendValidatedMessage(server, player, res.success, res.message)
        }
```
- **Mechanism**: (1) Transient `ZoneSnapshotCache.refreshFromDatabase` failures after DB commit have no dirty-flag retry or periodic reconciliation, leaving deleted zones, bans, revoked leases, or `BREACHED` state stale indefinitely. (2) None of the 13 `ZoneCommand` write handlers checks `Suit.isShuttingDown`, and `runCatching` / `catch (ex: Exception)` across `ZoneCommand` (13×), `PlayerJoinListener`, `BalanceCommand`, and `SuitArmoryGui:867` swallows `CancellationException` on shutdown.
- **Recommended Fix**: Add dirty-flag retry / periodic reconciliation to `ZoneSnapshotCache`; guard `ZoneCommand` write handlers with `if (Suit.isShuttingDown)`; rethrow `CancellationException` across all listed coroutines.

---

## PART IV — LOW Findings (1: `L-01`)

### L-01 [LOW] `BazaarMarketGui` & `BazaarSettlementGui` open a frozen loading GUI when DB is unavailable (`close()` runs before `open()`), and `BazaarCommand` swallows `CancellationException` *(draft `M-09`, downgraded)*
- **Files & Lines**: [BazaarMarketGui.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarMarketGui.kt#L38-L42), [L61-L66](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarMarketGui.kt#L61-L66), [L314-L319](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarMarketGui.kt#L314-L319); [BazaarSettlementGui.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarSettlementGui.kt#L37-L41), [L60-L65](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarSettlementGui.kt#L60-L65), [L228-L233](../../suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarSettlementGui.kt#L228-L233); [BazaarCommand.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/BazaarCommand.kt#L179-L184), [L339-L344](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/BazaarCommand.kt#L339-L344), [L378-L383](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/BazaarCommand.kt#L378-L383), [L420-L425](../../suit-game/src/main/kotlin/prd/minecraft/suit/command/BazaarCommand.kt#L420-L425)
- **INV-* IDs**: `INV-THR-002`, `INV-THR-003`
- **Verbatim Quote**:
```kotlin
// suit-game/src/main/kotlin/prd/minecraft/suit/gui/BazaarMarketGui.kt:61-66, 318
        val service = BazaarCoordinator.serviceOrNull()
        if (service == null) {
            viewer.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            if (isOpen) close()
            return
        }
...
            BazaarMarketGui(player).open()
```
- **Mechanism**: `init` runs `refreshAsync` before `.open()`, so `if (isOpen) close()` is `false` and `.open()` displays a loading screen (dismissible with ESC); 4 `BazaarCommand` coroutines catch `Exception` without rethrowing `CancellationException` (log noise during shutdown).
- **Recommended Fix**: Validate `serviceOrNull() != null && !Suit.isShuttingDown && isLivePlayer` before opening, move `refreshAsync` to `onOpen()`, and rethrow `CancellationException` in `BazaarCommand`.

---

## PART V — OPTIMIZATION Findings (10: `O-01` ~ `O-10`)

### O-01 [OPTIMIZATION] `SocialIffResolver.resolve` allocates 6–10 heap objects per call (proactive ahead of Stage 3 combat IFF; `diplomacyBetween` `CanonicalUuidPair` already live)
- **Files & Lines**: [SocialIffResolver.kt](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialIffResolver.kt#L24-L69), [L147-L153](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialIffResolver.kt#L147-L153); [SocialSnapshotCache.kt](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialSnapshotCache.kt#L59-L88)
- **INV-* IDs**: `INV-SOC-002`
- **Mechanism**: Each `resolve()` call allocates `Instant.now()`, 2× `SingletonSet`/`HashSet`, `CanonicalUuidPair`, `String` lowercase+concat, and `IffResolution`. While `resolve()` has 0 production callers today (see `C-10`), once wired for Stage 3 combat IFF it becomes a 20 TPS hot path (`diplomacyBetween` already allocates `CanonicalUuidPair` live via `ZonePolicyEvaluator.kt:931`).
- **Recommended Fix**: Add zero-allocation non-mercenary fast path, adjacency `diplomacyByGuild` map, and pre-allocated static `IffResolution` constants.

### O-02 [OPTIMIZATION] `SocialSnapshotCache.refreshFromDatabase` lacks refresh coalescing (`5 × K` scans) and double-copies all nested collections
- **Files & Lines**: [SocialSnapshotCache.kt](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialSnapshotCache.kt#L115-L122), [L215-L222](../../social/src/main/kotlin/prd/minecraft/suit/social/SocialSnapshotCache.kt#L215-L222)
- **INV-* IDs**: `INV-SOC-002`
- **Mechanism**: `K` concurrent social mutations trigger `5 × K` sequential full-table scans under `refreshMutex` (no version coalescing) and `.mapValues { it.value.toSet() / .toList() }` copies every freshly built private collection a second time.
- **Recommended Fix**: Add `requestedVersion`/`loadedVersion` single-flight coalescing and wrap inner collections in place with `Collections.unmodifiable*`.

### O-03 [OPTIMIZATION] Redundant B-tree index on `guild_roles(guild_id)` and low-cardinality index on `social_friends(status)`
- **Files & Lines**: [V7__create_social_tables.sql](../../social/src/main/resources/db/migration/V7__create_social_tables.sql#L19), [L54-L59](../../social/src/main/resources/db/migration/V7__create_social_tables.sql#L54-L59); [V7_1__harden_social_consent_and_constraints.sql](../../social/src/main/resources/db/migration/V7_1__harden_social_consent_and_constraints.sql#L8-L9)
- **INV-* IDs**: `None`
- **Mechanism**: `idx_guild_roles_guild` duplicates 3 existing non-partial `(guild_id, ...)` unique indexes (`uq_guild_roles_guild_name`, `uq_guild_roles_guild_role`, `uq_guild_roles_guild_name_lower`); `idx_social_friends_status` indexes a 2-value column on full-table `ACCEPTED` scans.
- **Recommended Fix**: Drop redundant indexes in the next migration (optionally add a partial `WHERE status = 'PENDING'` index if pending-inbox queries are introduced).

### O-04 [OPTIMIZATION] Missing partial active-order indexes & mixed-direction BUY book index cause full-table scans on `bazaar_orders` and unindexed sorts on `bazaar_settlements`
- **Files & Lines**: [V2__create_bazaar_tables.sql](../../suit-game/src/main/resources/db/migration/V2__create_bazaar_tables.sql#L34-L38), [L128-L129](../../suit-game/src/main/resources/db/migration/V2__create_bazaar_tables.sql#L128-L129); [BazaarService.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt#L855-L866), [L977-L986](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt#L977-L986), [L1157-L1170](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt#L1157-L1170)
- **INV-* IDs**: `None`
- **Mechanism**: `getAllOrderBookSummaries()` full-scans all historical `FILLED`/`CANCELLED` orders; `ORDER BY unit_price DESC, created_at ASC, id ASC` cannot use `(unit_price ASC, created_at ASC, id ASC)` without sorting; `listSettlementsForOwner` omits `status`, preventing index-order reads on `(owner_uuid, status, created_at DESC)`.
- **Recommended Fix**: Add partial `WHERE status = 'ACTIVE'` indexes (`active_sell`, `active_buy`, `active_summary INCLUDE`) and `(owner_uuid, created_at DESC, id DESC)` on `bazaar_settlements`.

### O-05 [OPTIMIZATION] Per-order N+1 JDBC round-trips (`5/order` in `instantBuy`, `3/order` in `instantSell`), redundant `SELECT FOR UPDATE` in escrow ledger helpers, and extra exhausted-balance batch query
- **Files & Lines**: [BazaarService.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt#L194-L261), [L338-L385](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt#L338-L385), [L1096-L1136](../../suit-game/src/main/kotlin/prd/minecraft/suit/bazaar/BazaarService.kt#L1096-L1136)
- **INV-* IDs**: `None`
- **Mechanism**: `instantBuy` runs **5** sequential JDBC round-trips per matched SELL order (**320** per 64-order batch); `instantSell` runs **3** per matched BUY order (**192** per 64-order batch); `consumeEscrowLedger`/`releaseEscrowLedger` execute a redundant `SELECT FOR UPDATE` while the parent order is already locked; hitting `availableBalance == 0L` triggers an extra `lockActiveOrders` round-trip.
- **Recommended Fix**: Collapse escrow ledger updates to a single conditional `UPDATE`, batch per-64-order writes via JDBC batch / `UNNEST` CTEs, and `break` immediately when `availableBalance <= 0L`.

### O-06 [OPTIMIZATION] Repeated full NBT `copyTag()` + double Gson parsing of `loadout_json` on combat, defense, flight, and Polymer hot paths
- **Files & Lines**: [SuitPartLoadout.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitPartLoadout.kt#L128-L131); [SuitCombatModeController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitCombatModeController.kt#L309-L326); [SuitWeaponController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt#L350-L352), [L406-L407](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt#L406-L407), [L489-L491](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt#L489-L491), [L618-L619](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitWeaponController.kt#L618-L619); [SuitFlightController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitFlightController.kt#L600-L610); [SuitDefenseMitigation.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitDefenseMitigation.kt#L84-L91); [ExosuitCarrierItem.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ExosuitCarrierItem.kt#L57-L73), [L103](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/ExosuitCarrierItem.kt#L103)
- **INV-* IDs**: `None`
- **Mechanism**: `SuitPartLoadout.fromJson` re-serializes and double-parses each `baked_parts` `JsonObject`; rotary weapon fire triggers 3–4 full NBT `copyTag()` + double Gson parses per shot; Polymer sync parses 3× per packet.
- **Recommended Fix**: Add `SuitPartDefinition.fromFullJsonObject`, expose cached `getCachedWornCarrier`, reuse `existing.carrier` on runtime-state updates, and add `readProjectionItemId`.

### O-07 [OPTIMIZATION] 20 TPS per-player allocations, 38-slot inventory scan (`copyTag()` on `CipherKeyItem` stacks), `@Synchronized` writes in `SuitFlightController`, and 9-packet hotbar resend per shot
- **Files & Lines**: [SuitFlightController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitFlightController.kt#L36-L60), [L391-L405](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitFlightController.kt#L391-L405), [L425-L428](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitFlightController.kt#L425-L428), [L738](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitFlightController.kt#L738); [CipherKeyItem.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/CipherKeyItem.kt#L56-L63), [L76-L85](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/CipherKeyItem.kt#L76-L85); [SuitCombatModeController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitCombatModeController.kt#L318-L326), [L360-L374](../../suit-game/src/main/kotlin/prd/minecraft/suit/exosuit/SuitCombatModeController.kt#L360-L374)
- **INV-* IDs**: `None`
- **Mechanism**: Every tick per encrypted suit allocates `HashSet(4)`, iterates 38 slots (36 main + offhand + carried, running `copyTag()` + `UUID.fromString` on each `CipherKeyItem`), enters `@Synchronized` `tryAcquire`, allocates `dimension().identifier().toString()`, and `handleCombatRightClick` rebuilds/transmits all 9 hotbar packets per shot.
- **Recommended Fix**: Early-exit `hasMatchingKey` cached by `inventory.timesChanged`, unlocked fast-path in `tryAcquire`, compare `ResourceKey<Level>` via `===`, and resend only the clicked hotbar slot.

### O-08 [OPTIMIZATION] 20-TPS main-thread allocation storm in `ZoneEnforcementController`, `ZoneSnapshotCache`, and `ZonePolicyEvaluator`
- **Files & Lines**: [ZoneEnforcementController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L279-L296), [L506-L510](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L506-L510), [L644-L656](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L644-L656), [L1095-L1164](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L1095-L1164); [ZoneSnapshotCache.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneSnapshotCache.kt#L57-L109); [ZonePolicyEvaluator.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L96-L108), [L715-L725](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L715-L725), [L750-L764](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L750-L764), [L799-L843](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L799-L843), [L900-L939](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZonePolicyEvaluator.kt#L900-L939)
- **INV-* IDs**: `INV-ZONE-003`
- **Mechanism**: `isZoneAdmin` allocates a full `CommandSourceStack` (`ServerPlayer.permissions()` exists directly in MC 26.3); wilderness hoppers run 2× `getBlockState()` + list allocations at 20 TPS; virtual mothership allocates `ZoneRecord` + `Comparator` + `HashSet` per lookup; 2-tick checkpoint evaluates the same player coordinates twice.
- **Recommended Fix**: Use `player.permissions()`, chunk-index fast-path before `connectedDoubleChestPartner`, cache virtual mothership `ZoneRecord` & `Comparator`, short-circuit depth-0 `HashSet`, and reuse resolved primary zone across entry + suit policy checks.

### O-09 [OPTIMIZATION] `tickShieldBossBars` full-snapshot scan every 10 ticks, `tickBoundaryVisualizers` pre-cull wireframe sampling & uncapped 480-packet bursts, and sequential DB TXs in `flushDirtyShieldCheckpoints`
- **Files & Lines**: [ZoneEnforcementController.kt](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L1289-L1331), [L1336-L1416](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L1336-L1416), [L1420-L1435](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L1420-L1435), [L1467-L1477](../../suit-game/src/main/kotlin/prd/minecraft/suit/world/ZoneEnforcementController.kt#L1467-L1477)
- **INV-* IDs**: `INV-ZONE-003`
- **Mechanism**: Full `zonesById.values` scan every 10 ticks during peacetime; `sampleWireframePoints(..., maxPoints = 120)` runs across up to 4 zones *before* the 64-block distance cull (`L1325`) with no per-viewer packet cap (up to 480 individual packets / 10 ticks = 960/s/player when 4 zones fall within 64 blocks); `flushDirtyShieldCheckpoints` opens 1 DB TX per dirty zone; `triggerAsyncLeaseEvictions` lacks a single-flight guard.
- **Recommended Fix**: Precompute `activeSiegeRootZones` on `ZoneSnapshot`, clip wireframe segments against the 64-block sphere before sampling with a per-viewer packet cap, batch dirty shield checkpoints in 1 TX, and guard `triggerAsyncLeaseEvictions` with an `AtomicBoolean`.

### O-10 [OPTIMIZATION] `ZoneSnapshotCache.refreshFromDatabase` lacks refresh coalescing (`6 × K` scans) and rebuilds/sorts every chunk list (up to 16,384 chunks/zone) even when `list.size == 1` *(Challenger 2 Discovery)*
- **Files & Lines**: [ZoneSnapshotCache.kt](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneSnapshotCache.kt#L214-L228), [L297-L304](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneSnapshotCache.kt#L297-L304), [L311-L519](../../zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneSnapshotCache.kt#L311-L519)
- **INV-* IDs**: `INV-ZONE-003`
- **Verbatim Quote**:
```kotlin
// zone-protection/src/main/kotlin/prd/minecraft/suit/zone/ZoneSnapshotCache.kt:214-228, 297-304
            for (z in zones) {
                if (z.bounds is ZoneBounds.Dimension) {
                    dimZones.computeIfAbsent(z.dimensionId) { ArrayList() }.add(z)
                } else {
                    val dimChunks = chunkIndex.computeIfAbsent(z.dimensionId) { HashMap() }
                    for (chunkKey in z.bounds.chunkKeys()) {
                        dimChunks.computeIfAbsent(chunkKey) { ArrayList() }.add(z)
                    }
                }
            }
            val sortedDimZones = dimZones.mapValues { (_, list) -> list.sortedWith(comp) }
            val sortedChunkIndex = chunkIndex.mapValues { (_, byChunk) ->
                byChunk.mapValues { (_, list) -> list.sortedWith(comp) }
            }
...
    suspend fun refreshFromDatabase(db: DatabaseHandle): ZoneSnapshot = refreshMutex.withLock {
        val loaded = db.dbQuery {
            val jdbc = connection.connection as Connection
            loadSnapshotFromConnection(jdbc)
        }
        publish(loaded)
        loaded
    }
```
- **Mechanism**: `K` concurrent zone mutations execute `6 × K` full-table scans (`zones`, `zone_flags`, `zone_acls`, `zone_leases`, `zone_bans`, `zone_shield_schedules`) and `K` spatial-index rebuilds under `refreshMutex`, while `list.sortedWith(comp)` allocates a new list for every chunk key (up to 16,384 per admin zone / 512 per guild zone) even when `list.size == 1` (>95% of chunks).
- **Recommended Fix**: Add monotonic `requestedVersion`/`loadedVersion` single-flight coalescing and sort chunk lists in place only when `list.size > 1`.

---

## Verification Gate Reconciliation Log

| Gate Role | Scope & Result | Actions Applied to Final Report |
|---|---|---|
| **Reviewer 1** | 24 CRITICAL/HIGH draft items: `18 PASS`, `6 PASS_WITH_CAVEAT`, `0 REJECT` | Applied precision caveats (`C-02`, `C-04`, `H-01`, `H-06`→`M-05`, `H-10`→`H-09`, `H-16`→`M-09`) and cross-finding cluster links. |
| **Reviewer 2** | 24 MEDIUM/OPT draft items: `17 PASS`, `6 PASS_WITH_CAVEAT`, `1 SEVERITY_ADJUST`, `0 REJECT` | Downgraded `M-09` → `L-01`; tightened numerical precision on `O-01`, `O-05`, `O-07`, `O-09`; merged `M-05` → `C-01`. |
| **Challenger 1** | 48 draft items adversarial falsification: `0` complete FPs, `1` merge, `2` downgrades, `5` trims | Merged `M-05` → `C-01`; downgraded `H-06`→`M-05` & `H-16`→`M-09`; tagged `[Stage 1 API]` / `[API/SQL-only]`; applied 5 precision trims (`C-02`, `C-04`, `C-06`, `H-09`, `O-09`). |
| **Challenger 2** | Blind-spot P0 & hotspot hunt: `+10` new code-proven findings | Integrated as `C-09`, `C-10`, `C-11`, `H-15`, `H-16`, `H-17`, `H-18`, `M-16`, `M-17`, `O-10` after independent verbatim line/code check (trimmed `O-10` `INV-*` to `INV-ZONE-003`). |
| **Forensic Auditor** | 48 draft items path/line/quote/INV + git integrity | Fixed all 8 must-fix discrepancies (`H-06`→`M-05`, `H-12`→`H-11`, `H-13`→`H-12`, `H-14`→`H-13`, `H-15`→`H-14`, `M-01`, `M-03`, `O-08`), tightened all 13 quote headers, expanded bare paths in `O-06`/`O-07`, fixed `INV-*` mappings (`H-14`, `O-01`). |
| **Victory Auditor** | Final clean-context 6-check verification across all 57 items | **`VICTORY_PASS`**: `252/252` links · `48/48` code blocks (`587/587` verbatim lines after fixing `H-10`/`H-01`/`C-06`) · `115/115` `INV-*` IDs · `15/15` technical re-checks (`0` FPs) · `57/57` arithmetic · clean `develop` @ `80fae16`. |
