package prd.minecraft.suit.zone.world

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerBossEvent
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.BossEvent
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.gui.SuitTelemetryApi
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.persistence.OrbitalEnforcementPort
import prd.minecraft.suit.core.persistence.PlanetarySecurityPolicyPort
import prd.minecraft.suit.core.persistence.SecurityAccessOutcome
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.zone.EntryDecision
import prd.minecraft.suit.zone.TrespassPolicy
import prd.minecraft.suit.zone.VirtualMothershipFallback
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneRuntime
import prd.minecraft.suit.zone.ZoneSuitEnforcementHook
import prd.minecraft.suit.zone.ZoneType
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import prd.minecraft.suit.zone.collapseShieldToBreached
import prd.minecraft.suit.zone.dispatchExpiredLeaseEvictions
import prd.minecraft.suit.zone.persistShieldHpCheckpointsBatch

/**
 * Periodic server-tick enforcement helpers extracted from [ZoneEnforcementController] (`ADR-020` M1):
 * player checkpoints/suit policies, trespass eviction, boundary visualizers, shield BossBars,
 * shield DB checkpoints, dirty snapshot reconciliation, and async lease eviction dispatch.
 */
internal object ZoneEnforcementTicker {
    private const val FLIGHT_DISARM_FALL_GRACE_MS: Long = 5_000L
    private const val SHIELD_BOSSBAR_RANGE_BLOCKS: Double = 64.0
    private val snapshotReconcileInFlight = AtomicBoolean(false)
    private val leaseEvictionInFlight = AtomicBoolean(false)

    fun tickPlayerCheckpointsAndSuitPolicies(server: MinecraftServer) {
        val now = Instant.now()
        val monoNowMs = CombatTagTracker.monotonicMillis()
        val evaluator = ZoneRuntime.policyEvaluator
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val secPort = SuitCoreRuntime.capabilities.getCapability<PlanetarySecurityPolicyPort>()
        val orbitalSecurityOn = secPort?.isOrbitalSecurityActive() == true
        val enforcementPort = if (orbitalSecurityOn) {
            SuitCoreRuntime.capabilities.getCapability<OrbitalEnforcementPort>()
        } else {
            null
        }

        for (player in server.playerList.players) {
            if (!player.isAlive || player.isSpectator) continue
            val uuid = player.uuid
            val dimId = ZoneBoundaryGuard.dimId(player.level())
            var cachedAdmin: Boolean? = null
            fun isAdmin(): Boolean = cachedAdmin ?: ZoneEnforcementController.isZoneAdmin(player).also { cachedAdmin = it }
            val pvpCombatTagged = CombatTagTracker.isPvpCombatTagged(uuid, monoNowMs)

            // Clean up, upgrade, or force-close open zone containers & expired WITHDRAW_ONLY sessions (INV-ZONE-002, AUD-14)
            val openContainer = ZoneEnforcementController.openContainerSessions[uuid]
            if (openContainer != null) {
                if (player.containerMenu === player.inventoryMenu) {
                    ZoneEnforcementController.clearOpenContainerSessions(uuid)
                } else {
                    ZoneEnforcementController.reevaluateOpenContainerSession(player, openContainer, now)
                }
            }
            val withdrawSession = ZoneEnforcementController.withdrawOnlySessions[uuid]
            if (withdrawSession != null) {
                if (player.containerMenu === player.inventoryMenu) {
                    ZoneEnforcementController.clearOpenContainerSessions(uuid)
                } else if (!ZoneWithdrawOnlyGuard.isSessionActive(withdrawSession.graceEndsAt, now)) {
                    ZoneEnforcementController.clearOpenContainerSessions(uuid)
                    player.closeContainer()
                    SuitTelemetryApi.publishActionBar(
                        player,
                        SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                        2_500L,
                        SuitTelemetryApi.styled("반출 유예 기간이 만료되어 보관함이 닫혔습니다.", SuitTelemetryApi.COLOR_DANGER)
                    )
                }
            }

            val rawEntry = evaluator.evaluateEntry(
                playerUuid = uuid,
                dimensionId = dimId,
                x = player.x,
                y = player.y,
                z = player.z,
                isPvpCombatTagged = pvpCombatTagged,
                isAdminBypass = false,
                now = now,
                wasAlreadyInsideZoneId = ZoneEnforcementController.lastPrimaryZoneId[uuid]
            )
            val entry = if (rawEntry is EntryDecision.Allow || !isAdmin()) {
                rawEntry
            } else {
                val deniedZone = when (rawEntry) {
                    is EntryDecision.DenyCombatTag -> rawEntry.zone
                    is EntryDecision.DenyBanned -> rawEntry.zone
                    is EntryDecision.DenyUnauthorized -> rawEntry.zone
                }
                EntryDecision.Allow(deniedZone)
            }
            val primaryZone = when (entry) {
                is EntryDecision.Allow -> {
                    ZoneEnforcementController.lastSafePos[uuid] = ZoneEnforcementController.SafePos(dimId, player.x, player.y, player.z)
                    ZoneEnforcementController.trespassTrackers.remove(uuid)
                    ZoneEnforcementController.markedTrespassers.remove(uuid)

                    val zone = entry.primaryZone
                    val prevZoneId = ZoneEnforcementController.lastPrimaryZoneId[uuid]
                    if (zone?.zoneId != prevZoneId) {
                        if (zone != null) {
                            ZoneEnforcementController.lastPrimaryZoneId[uuid] = zone.zoneId
                            sendZoneTransitionBadge(player, zone, evaluator.effectiveOperationalState(zone, snapshot, now))
                        } else {
                            ZoneEnforcementController.lastPrimaryZoneId.remove(uuid)
                            SuitTelemetryApi.publishActionBar(
                                player,
                                SuitTelemetryApi.HudChannelPriority.STATUS_PASSIVE,
                                2_000L,
                                SuitTelemetryApi.styled("무법지대 진입 — 구역 보호 없음", SuitTelemetryApi.COLOR_MUTED)
                            )
                        }
                    }
                    zone
                }
                is EntryDecision.DenyCombatTag -> {
                    pushBackOrEvict(server, player, entry.zone, "전투 중에는 [${entry.zone.displayName}] 안전구역에 진입할 수 없습니다.")
                    continue
                }
                is EntryDecision.DenyBanned -> {
                    if (handleUnauthorizedPresence(server, player, entry.zone, "출입 금지: ${entry.reason}", monoNowMs, isBanned = true)) {
                        continue
                    }
                    entry.zone
                }
                is EntryDecision.DenyUnauthorized -> {
                    if (handleUnauthorizedPresence(server, player, entry.zone, "[${entry.zone.displayName}] 출입 권한이 없는 구역입니다.", monoNowMs, isBanned = false)) {
                        continue
                    }
                    entry.zone
                }
            }

            if (orbitalSecurityOn && !isAdmin()) {
                val access = secPort.evaluateAreaAccess(
                    playerUuid = uuid,
                    dimensionId = dimId,
                    x = player.x,
                    y = player.y,
                    z = player.z,
                    isMothershipInterior = (primaryZone?.zoneType == ZoneType.MOTHERSHIP),
                    now = now
                )
                if (access.outcome == SecurityAccessOutcome.INTERCEPT_WARNING) {
                    SuitTelemetryApi.publishActionBar(
                        player,
                        SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                        3_000L,
                        SuitTelemetryApi.styled(access.reason, SuitTelemetryApi.COLOR_DANGER)
                    )
                    enforcementPort?.dispatchHighSecInterception(
                        uuid, dimId, player.x, player.y, player.z,
                        access.effectiveSecurityMilli, access.reason
                    )
                }
            }

            // Graceful Disarm Suit Policy enforcement via optional ZoneSuitEnforcementHook capability (ADR-016/017, INV-MOD-001)
            val suitHook = SuitCoreRuntime.capabilities.getCapability<ZoneSuitEnforcementHook>()
            if (suitHook != null && primaryZone != null && (suitHook.isWearingActiveSuit(uuid) || suitHook.isInCombatMode(uuid))) {
                val suitPolicy = evaluator.evaluateSuitPolicyForZone(uuid, primaryZone, snapshot, isAdminBypass = false, now)
                if (!suitPolicy.combatModeAllowed && suitHook.isInCombatMode(uuid) && !isAdmin()) {
                    suitHook.exitCombatMode(player, notify = false)
                    ZoneEnforcementController.warnPlayer(player, "[${suitPolicy.primaryZone?.displayName ?: "안전구역"}] 무장 해제 구역: 전투 모드가 안전하게 종료되었습니다.")
                }
                // M-10: Only dampen active Suit propulsion / elytra gliding (never clamp normal vanilla jumps ~0.42 y-vel)
                if (!suitPolicy.flightAllowed &&
                    !player.onGround() &&
                    !player.abilities.flying &&
                    suitHook.isWearingActiveSuit(uuid) &&
                    (player.isFallFlying || player.deltaMovement.y > 0.45) &&
                    !isAdmin()
                ) {
                    val vel = player.deltaMovement
                    player.setDeltaMovement(vel.x * 0.7, vel.y.coerceAtMost(0.05), vel.z * 0.7)
                    player.needsSync = true
                    player.syncVelocity = true
                    ZoneEnforcementController.flightDisarmFallGraceUntilMs[uuid] = monoNowMs + FLIGHT_DISARM_FALL_GRACE_MS
                    ZoneEnforcementController.warnPlayer(player, "[${suitPolicy.primaryZone?.displayName ?: "안전구역"}] 비행 제한 구역: 추진 감속 및 안전 착륙 유도 중.")
                }
            }
        }
    }


    private fun handleUnauthorizedPresence(
        server: MinecraftServer,
        player: ServerPlayer,
        zone: ZoneRecord,
        message: String,
        nowMs: Long,
        isBanned: Boolean = false
    ): Boolean {
        val uuid = player.uuid
        val safe = ZoneEnforcementController.lastSafePos[uuid]
        val dimId = ZoneBoundaryGuard.dimId(player.level())

        // If player just crossed from a known safe position outside this zone, push back immediately at the border
        if (safe != null && safe.dimId == dimId && !zone.bounds.contains(safe.x, safe.y, safe.z)) {
            if (player.isPassenger) player.stopRiding()
            player.teleportTo(safe.x, safe.y, safe.z)
            ZoneEnforcementController.warnPlayer(player, message)
            return true
        }

        // Already inside the zone (e.g., lease expired, newly banned, or logged in inside): run grace countdown!
        // Audit M-15: NEVER skip eviction for DenyBanned even when trespassPolicy == ALLOW_PASS!
        if (ZoneEnforcementController.shouldSkipEvictionOnTrespassPolicy(zone.trespassPolicy, isBanned)) return false
        val effectivePolicy = if (isBanned && zone.trespassPolicy == TrespassPolicy.ALLOW_PASS) {
            TrespassPolicy.EVICT_TO_POINT
        } else {
            zone.trespassPolicy
        }
        val graceMs = zone.trespassGraceSeconds * 1_000L
        val tracker = ZoneEnforcementController.trespassTrackers.compute(uuid) { _, existing ->
            if (existing != null && existing.zoneId == zone.zoneId) existing
            else ZoneEnforcementController.TrespassTracker(zone.zoneId, nowMs + graceMs)
        }!!

        val remainingMs = tracker.deadlineMs - nowMs
        if (remainingMs > 0L) {
            val sec = ((remainingMs + 999L) / 1_000L).toInt()
            val actionText = if (effectivePolicy == TrespassPolicy.EVICT_TO_POINT) "강제 퇴거" else "무단 침입 지정"
            SuitTelemetryApi.publishActionBar(
                player,
                SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                1_500L,
                Component.literal("[경고] $message (${sec}초 후 $actionText)").withStyle(ChatFormatting.RED)
            )
            return false
        }

        when (effectivePolicy) {
            TrespassPolicy.EVICT_TO_POINT -> {
                val target = zone.evictionPoint
                if (target != null) {
                    val targetLevel = resolveLevel(server, target.dimensionId) ?: player.level()
                    if (player.isPassenger) player.stopRiding()
                    player.teleportTo(targetLevel, target.x, target.y, target.z, emptySet(), player.yRot, player.xRot, false)
                    ZoneEnforcementController.trespassTrackers.remove(uuid)
                    ZoneEnforcementController.warnPlayer(player, "[${zone.displayName}] 무단 체류로 지정 퇴거 좌표로 이동되었습니다.")
                } else {
                    pushBackOrEvict(server, player, zone, message)
                }
                return true
            }
            TrespassPolicy.MARK_TRESPASSER -> {
                if (ZoneEnforcementController.markedTrespassers.put(uuid, zone.zoneId) != zone.zoneId) {
                    player.sendSystemMessage(
                        Component.literal("[보안 구역] [${zone.displayName}] 무단 침입자로 지정되었습니다! 방어측 교전이 허용됩니다.")
                            .withStyle(ChatFormatting.DARK_RED)
                    )
                }
                SuitTelemetryApi.publishActionBar(
                    player,
                    SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                    2_000L,
                    Component.literal("[무단 침입] [${zone.displayName}] 방어측 교전 허용 상태").withStyle(ChatFormatting.DARK_RED)
                )
                return false
            }
            TrespassPolicy.ALLOW_PASS -> return false
        }
    }

    private fun pushBackOrEvict(server: MinecraftServer, player: ServerPlayer, zone: ZoneRecord, reason: String) {
        val safe = ZoneEnforcementController.lastSafePos[player.uuid]
        val dimId = ZoneBoundaryGuard.dimId(player.level())
        if (safe != null && safe.dimId == dimId && !zone.bounds.contains(safe.x, safe.y, safe.z)) {
            if (player.isPassenger) player.stopRiding()
            player.teleportTo(safe.x, safe.y, safe.z)
        } else {
            val evict = zone.evictionPoint
            if (evict != null) {
                val targetLevel = resolveLevel(server, evict.dimensionId) ?: player.level()
                if (player.isPassenger) player.stopRiding()
                player.teleportTo(targetLevel, evict.x, evict.y, evict.z, emptySet(), player.yRot, player.xRot, false)
            } else {
                // Radial knockback away from zone center
                val cx = (zone.bounds.minBlockX + zone.bounds.maxBlockX) * 0.5
                val cz = (zone.bounds.minBlockZ + zone.bounds.maxBlockZ) * 0.5
                val dx = (player.x - cx).let { if (kotlin.math.abs(it) < 0.01) 1.0 else it }
                val dz = (player.z - cz).let { if (kotlin.math.abs(it) < 0.01) 0.0 else it }
                val norm = kotlin.math.sqrt(dx * dx + dz * dz).coerceAtLeast(0.01)
                if (player.isPassenger) player.stopRiding()
                player.setDeltaMovement((dx / norm) * 0.8, 0.2, (dz / norm) * 0.8)
                player.needsSync = true
                player.syncVelocity = true
            }
        }
        ZoneEnforcementController.warnPlayer(player, reason)
    }

    private fun sendZoneTransitionBadge(player: ServerPlayer, zone: ZoneRecord, state: ZoneOperationalState) {
        val (color, badge) = when (state) {
            ZoneOperationalState.SAFE_HARBOR -> ChatFormatting.AQUA to "안전지대"
            ZoneOperationalState.RESTRICTED -> ChatFormatting.YELLOW to "제한구역"
            ZoneOperationalState.SHIELD_ENGAGED -> ChatFormatting.BLUE to "방어막 가동"
            ZoneOperationalState.DUEL_COMBAT -> ChatFormatting.GOLD to "결투 구역"
            ZoneOperationalState.BREACHED -> ChatFormatting.RED to "방어막 붕괴"
        }
        SuitTelemetryApi.publishActionBar(
            player,
            SuitTelemetryApi.HudChannelPriority.STATUS_PASSIVE,
            2_500L,
            Component.literal("[$badge] ${zone.displayName}").withStyle(color)
        )
    }

    fun tickBoundaryVisualizers(server: MinecraftServer) {
        if (ZoneEnforcementController.activeVisualizersUntilMs.isEmpty()) return
        val now = Instant.now()
        val nowMs = CombatTagTracker.monotonicMillis()
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val virtualFallback = ZoneRuntime.snapshotCache.currentVirtualMothership()
        val evaluator = ZoneRuntime.policyEvaluator
        val maxDistSq = 64.0 * 64.0
        val maxPacketsPerViewer = 64
        val maxPacketsPerTick = 240
        var sentGlobal = 0

        val iter = ZoneEnforcementController.activeVisualizersUntilMs.entries.iterator()
        while (iter.hasNext()) {
            if (sentGlobal >= maxPacketsPerTick) break
            val (uuid, untilMs) = iter.next()
            if (nowMs >= untilMs) {
                iter.remove()
                continue
            }
            val player = server.playerList.getPlayer(uuid)
            if (player == null || !player.isAlive) {
                iter.remove()
                continue
            }
            val level = player.level()
            val dimId = ZoneBoundaryGuard.dimId(level)
            val nearby = collectNearbyZones(dimId, player.x, player.z, snapshot, virtualFallback)
            var sentForViewer = 0
            for (zone in nearby.take(4)) {
                if (sentForViewer >= maxPacketsPerViewer || sentGlobal >= maxPacketsPerTick) break
                val bounds = zone.bounds
                // O-09: Pre-cull zones whose AABB is beyond 64 blocks before sampling wireframe points.
                val bx = when {
                    player.x < bounds.minBlockX.toDouble() -> bounds.minBlockX.toDouble() - player.x
                    player.x > bounds.maxBlockX + 1.0 -> player.x - (bounds.maxBlockX + 1.0)
                    else -> 0.0
                }
                val bz = when {
                    player.z < bounds.minBlockZ.toDouble() -> bounds.minBlockZ.toDouble() - player.z
                    player.z > bounds.maxBlockZ + 1.0 -> player.z - (bounds.maxBlockZ + 1.0)
                    else -> 0.0
                }
                if (bx * bx + bz * bz > maxDistSq) continue

                val state = evaluator.effectiveOperationalState(zone, snapshot, now)
                val particle = when (state) {
                    ZoneOperationalState.BREACHED -> ParticleTypes.FLAME
                    ZoneOperationalState.SHIELD_ENGAGED -> ParticleTypes.ELECTRIC_SPARK
                    ZoneOperationalState.RESTRICTED -> ParticleTypes.SOUL_FIRE_FLAME
                    ZoneOperationalState.DUEL_COMBAT -> ParticleTypes.CRIT
                    ZoneOperationalState.SAFE_HARBOR -> ParticleTypes.END_ROD
                }
                val budget = minOf(maxPacketsPerViewer - sentForViewer, maxPacketsPerTick - sentGlobal, 32)
                val pts = bounds.sampleWireframePoints(player.y + 1.0, maxPoints = budget)
                for (pt in pts) {
                    if (sentForViewer >= maxPacketsPerViewer || sentGlobal >= maxPacketsPerTick) break
                    val dx = pt.x - player.x
                    val dz = pt.z - player.z
                    if (dx * dx + dz * dz <= maxDistSq) {
                        level.sendParticles(player, particle, true, false, pt.x, pt.y, pt.z, 1, 0.0, 0.0, 0.0, 0.0)
                        sentForViewer++
                        sentGlobal++
                    }
                }
            }
        }
    }

    /**
     * Renders real-time Protoss Plasma Shield BossBars (`SHIELD_ENGAGED` / `BREACHED`) for players within 64 blocks (`ADR-016`, `O-09`).
     */
    fun tickShieldBossBars(server: MinecraftServer) {
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val shieldRoots = snapshot.shieldRootZones
        if (shieldRoots.isEmpty()) {
            if (ZoneEnforcementController.shieldBossBars.isNotEmpty()) {
                for (bar in ZoneEnforcementController.shieldBossBars.values) {
                    bar.removeAllPlayers()
                }
                ZoneEnforcementController.shieldBossBars.clear()
            }
            return
        }

        val now = Instant.now()
        val evaluator = ZoneRuntime.policyEvaluator
        val engine = ZoneRuntime.shieldCombatEngine
        val activeZoneIds = HashSet<UUID>(shieldRoots.size)

        // O-09: Iterate precomputed shieldRootZones instead of full snapshot.zonesById.values scan.
        for (i in 0 until shieldRoots.size) {
            val zone = shieldRoots[i]
            val schedule = snapshot.shieldSchedulesByZone[zone.zoneId] ?: continue
            val state = evaluator.effectiveOperationalState(zone, snapshot, now)
            if (state != ZoneOperationalState.SHIELD_ENGAGED && state != ZoneOperationalState.BREACHED) continue

            activeZoneIds.add(zone.zoneId)
            val liveHp = engine.currentHp(zone.zoneId)
            val maxHp = engine.maxHp(zone.zoneId).coerceAtLeast(1L)
            val ratio = (liveHp.toFloat() / maxHp.toFloat()).coerceIn(0.0f, 1.0f)
            val pct = (liveHp * 100L / maxHp).coerceIn(0L, 100L)

            val (title, color, overlay, progress) = if (state == ZoneOperationalState.SHIELD_ENGAGED) {
                val label = if (schedule.shieldInvulnerable) {
                    Component.literal("[SHIELD] ${zone.displayName} — OVERCHARGED (INVULNERABLE)").withStyle(ChatFormatting.AQUA)
                } else {
                    Component.literal("[SHIELD] ${zone.displayName} — $liveHp / $maxHp HP ($pct%)").withStyle(ChatFormatting.AQUA)
                }
                Quadruple(label, BossEvent.BossBarColor.BLUE, BossEvent.BossBarOverlay.NOTCHED_10, if (schedule.shieldInvulnerable) 1.0f else ratio)
            } else {
                val lockedUntil = schedule.shieldRebootLockedUntil
                val statusText = if (lockedUntil != null && now.isBefore(lockedUntil)) {
                    val sec = Duration.between(now, lockedUntil).seconds.coerceAtLeast(1L)
                    "과부하 락아웃 ${sec}초"
                } else {
                    "재가동 대기 (/zone shield recharge >= 25%)"
                }
                val label = Component.literal("[BREACHED] ${zone.displayName} — $statusText").withStyle(ChatFormatting.RED)
                Quadruple(label, BossEvent.BossBarColor.RED, BossEvent.BossBarOverlay.PROGRESS, ratio)
            }

            val bar = ZoneEnforcementController.shieldBossBars.computeIfAbsent(zone.zoneId) {
                ServerBossEvent(zone.zoneId, title, color, overlay)
            }
            bar.setName(title)
            bar.setColor(color)
            bar.setOverlay(overlay)
            bar.setProgress(progress)

            val bounds = zone.bounds
            val desired = HashSet<UUID>()
            for (player in server.playerList.players) {
                if (ZoneBoundaryGuard.dimId(player.level()) != zone.dimensionId) continue
                val dx = when {
                    player.x < bounds.minBlockX.toDouble() -> bounds.minBlockX.toDouble() - player.x
                    player.x > bounds.maxBlockX + 1.0 -> player.x - (bounds.maxBlockX + 1.0)
                    else -> 0.0
                }
                val dz = when {
                    player.z < bounds.minBlockZ.toDouble() -> bounds.minBlockZ.toDouble() - player.z
                    player.z > bounds.maxBlockZ + 1.0 -> player.z - (bounds.maxBlockZ + 1.0)
                    else -> 0.0
                }
                if (dx * dx + dz * dz <= SHIELD_BOSSBAR_RANGE_BLOCKS * SHIELD_BOSSBAR_RANGE_BLOCKS) {
                    desired.add(player.uuid)
                    bar.addPlayer(player)
                }
            }
            for (attached in bar.players.toList()) {
                if (attached.uuid !in desired) {
                    bar.removePlayer(attached)
                }
            }
        }

        val iter = ZoneEnforcementController.shieldBossBars.entries.iterator()
        while (iter.hasNext()) {
            val (zoneId, bar) = iter.next()
            if (zoneId !in activeZoneIds) {
                bar.removeAllPlayers()
                iter.remove()
            }
        }
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    fun flushDirtyShieldCheckpoints() {
        if (SuitCoreRuntime.isShuttingDown) return
        val dirty = ZoneRuntime.shieldCombatEngine.drainDirtyCheckpointsWithEpoch()
        val stuckCollapses = ZoneRuntime.shieldCombatEngine.claimStuckZeroHpCollapseTargets(ZoneRuntime.policyEvaluator)
        if (dirty.isEmpty() && stuckCollapses.isEmpty()) return
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            if (dirty.isNotEmpty()) {
                ZoneRuntime.shieldCombatEngine.restoreDirtyCheckpoints(dirty)
            }
            stuckCollapses.forEach { ZoneRuntime.shieldCombatEngine.markCollapseFailed(it.zone.zoneId, it.shieldEpoch) }
            return
        }
        SuitCoreRuntime.ioScope.launch {
            val svc = ZoneRuntime.createService(handle)
            if (dirty.isNotEmpty()) {
                try {
                    // O-09: Persist all dirty shield HP checkpoints in a single batched PostgreSQL transaction.
                    svc.persistShieldHpCheckpointsBatch(dirty)
                    ZoneRuntime.shieldCombatEngine.markCheckpointsPersisted(dirty)
                } catch (ex: CancellationException) {
                    ZoneRuntime.shieldCombatEngine.restoreDirtyCheckpoints(dirty)
                    throw ex
                } catch (ex: Exception) {
                    ZoneRuntime.shieldCombatEngine.restoreDirtyCheckpoints(dirty)
                    SuitCoreRuntime.logger.error("Failed to batch checkpoint {} dirty shield HP rows", dirty.size, ex)
                }
            }
            for (target in stuckCollapses) {
                val zone = target.zone
                val ok = try {
                    svc.collapseShieldToBreached(zone.zoneId, expectedEpoch = target.shieldEpoch).success
                } catch (ex: CancellationException) {
                    ZoneRuntime.shieldCombatEngine.markCollapseFailed(zone.zoneId, target.shieldEpoch)
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error("Failed to retry stuck 0-HP shield collapse for zone {}", zone.zoneKey, ex)
                    false
                }
                if (!ok) {
                    ZoneRuntime.shieldCombatEngine.markCollapseFailed(zone.zoneId, target.shieldEpoch)
                }
            }
        }
    }

    private fun collectNearbyZones(
        dimId: String,
        x: Double,
        z: Double,
        snapshot: prd.minecraft.suit.zone.ZoneSnapshot,
        virtualFallback: VirtualMothershipFallback?
    ): List<ZoneRecord> {
        val result = LinkedHashMap<UUID, ZoneRecord>()
        val centerCx = prd.minecraft.suit.zone.ZoneBounds.chunkCoord(x)
        val centerCz = prd.minecraft.suit.zone.ZoneBounds.chunkCoord(z)
        val dimChunks = snapshot.chunkIndexByDim[dimId]
        if (dimChunks != null) {
            for (cx in (centerCx - 2)..(centerCx + 2)) {
                for (cz in (centerCz - 2)..(centerCz + 2)) {
                    val arr = dimChunks.get(prd.minecraft.suit.zone.ZoneBounds.packChunkKey(cx, cz)) ?: continue
                    for (zRec in arr) {
                        result.putIfAbsent(zRec.zoneId, zRec)
                    }
                }
            }
        }
        if (result.isEmpty() && virtualFallback != null && virtualFallback.enabled && virtualFallback.dimensionId == dimId &&
            !snapshot.hasExplicitMothershipByDim.contains(dimId)
        ) {
            val vz = prd.minecraft.suit.zone.ZoneSnapshot.buildVirtualMothershipZone(virtualFallback)
            result[vz.zoneId] = vz
        }
        return result.values.toList()
    }


    fun reconcileDirtySnapshots() {
        if (SuitCoreRuntime.isShuttingDown) return
        if (!ZoneRuntime.snapshotCache.isDirty()) return
        val handle = DatabaseManager.handleOrNull() ?: return
        if (!snapshotReconcileInFlight.compareAndSet(false, true)) return
        SuitCoreRuntime.ioScope.launch {
            try {
                ZoneRuntime.snapshotCache.reconcileIfDirty(handle)
            } finally {
                snapshotReconcileInFlight.set(false)
            }
        }
    }

    fun triggerAsyncLeaseEvictions() {
        if (SuitCoreRuntime.isShuttingDown) return
        val handle = DatabaseManager.handleOrNull() ?: return
        // O-09: Single-flight guard prevents overlapping lease eviction scans under slow DB load.
        if (!leaseEvictionInFlight.compareAndSet(false, true)) return
        SuitCoreRuntime.ioScope.launch {
            try {
                ZoneRuntime.createService(handle).dispatchExpiredLeaseEvictions(ZoneRuntime.compositeEvictionHandler)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to dispatch expired zone lease evictions", ex)
            } finally {
                leaseEvictionInFlight.set(false)
            }
        }
    }

    private fun resolveLevel(server: MinecraftServer, dimensionId: String): ServerLevel? {
        val id = runCatching { Identifier.parse(dimensionId) }.getOrNull() ?: return null
        return server.getLevel(ResourceKey.create(Registries.DIMENSION, id))
    }

}
