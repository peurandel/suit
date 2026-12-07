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
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.world.DimensionKeyCache
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.zone.EntryDecision
import prd.minecraft.suit.zone.TrespassPolicy
import prd.minecraft.suit.zone.VirtualMothershipFallback
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneRuntime
import prd.minecraft.suit.zone.ZoneSuitEnforcementHook
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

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

        for (player in server.playerList.players) {
            if (!player.isAlive || player.isSpectator) continue
            val uuid = player.uuid
            val dimId = DimensionKeyCache.dimensionId(player.level())
            val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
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
                    player.sendOverlayMessage(
                        Component.literal("[Zone] 반출 유예 기간이 만료되어 컨테이너가 닫혔습니다.")
                            .withStyle(ChatFormatting.RED)
                    )
                }
            }

            val entry = evaluator.evaluateEntry(
                playerUuid = uuid,
                dimensionId = dimId,
                x = player.x,
                y = player.y,
                z = player.z,
                isPvpCombatTagged = pvpCombatTagged,
                isAdminBypass = isAdmin,
                now = now,
                wasAlreadyInsideZoneId = ZoneEnforcementController.lastPrimaryZoneId[uuid]
            )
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
                            player.sendOverlayMessage(
                                Component.literal("[Wilderness] 무법지대 진입 — 보호 없음").withStyle(ChatFormatting.GRAY)
                            )
                        }
                    }
                    zone
                }
                is EntryDecision.DenyCombatTag -> {
                    pushBackOrEvict(server, player, entry.zone, "전투 태그 활성 중에는 [${entry.zone.displayName}] 안전구역에 진입할 수 없습니다!")
                    continue
                }
                is EntryDecision.DenyBanned -> {
                    if (handleUnauthorizedPresence(server, player, entry.zone, "출입 금지: ${entry.reason}", monoNowMs, isBanned = true)) {
                        continue
                    }
                    entry.zone
                }
                is EntryDecision.DenyUnauthorized -> {
                    if (handleUnauthorizedPresence(server, player, entry.zone, "[${entry.zone.displayName}] 승선권/출입 권한이 없는 구역입니다.", monoNowMs, isBanned = false)) {
                        continue
                    }
                    entry.zone
                }
            }

            // Graceful Disarm Suit Policy enforcement via optional ZoneSuitEnforcementHook capability (ADR-016/017, INV-MOD-001)
            val suitHook = SuitCoreRuntime.capabilities.getCapability<ZoneSuitEnforcementHook>()
            if (suitHook != null) {
                val suitPolicy = evaluator.evaluateSuitPolicyForZone(uuid, primaryZone, snapshot, isAdmin, now)
                if (!suitPolicy.combatModeAllowed && suitHook.isInCombatMode(uuid)) {
                    suitHook.exitCombatMode(player, notify = false)
                    ZoneEnforcementController.warnPlayer(player, "[${suitPolicy.primaryZone?.displayName ?: "Zone"}] 무장 해제 구역: 전투 모드가 안전하게 종료되었습니다.")
                }
                // M-10: Only dampen active Suit propulsion / elytra gliding (never clamp normal vanilla jumps ~0.42 y-vel)
                if (!suitPolicy.flightAllowed &&
                    !player.onGround() &&
                    !player.abilities.flying &&
                    suitHook.isWearingActiveSuit(uuid) &&
                    (player.isFallFlying || player.deltaMovement.y > 0.45)
                ) {
                    val vel = player.deltaMovement
                    player.setDeltaMovement(vel.x * 0.7, vel.y.coerceAtMost(0.05), vel.z * 0.7)
                    player.needsSync = true
                    player.syncVelocity = true
                    ZoneEnforcementController.flightDisarmFallGraceUntilMs[uuid] = monoNowMs + FLIGHT_DISARM_FALL_GRACE_MS
                    ZoneEnforcementController.warnPlayer(player, "[${suitPolicy.primaryZone?.displayName ?: "Zone"}] 비행 제한 구역: 추진 감속 및 안전 착륙 유도 중.")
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
        val dimId = DimensionKeyCache.dimensionId(player.level())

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
            val actionText = if (effectivePolicy == TrespassPolicy.EVICT_TO_POINT) "강제 퇴거" else "적대(TRESPASSER) 전환"
            player.sendOverlayMessage(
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
                        Component.literal("[Zone] [${zone.displayName}] 무단 침입자(TRESPASSER)로 지정되었습니다! 방어측 교전이 허용됩니다.")
                            .withStyle(ChatFormatting.DARK_RED)
                    )
                }
                player.sendOverlayMessage(
                    Component.literal("[TRESPASSER] [${zone.displayName}] 방어측 교전 허용 상태").withStyle(ChatFormatting.DARK_RED)
                )
                return false
            }
            TrespassPolicy.ALLOW_PASS -> return false
        }
    }

    private fun pushBackOrEvict(server: MinecraftServer, player: ServerPlayer, zone: ZoneRecord, reason: String) {
        val safe = ZoneEnforcementController.lastSafePos[player.uuid]
        val dimId = DimensionKeyCache.dimensionId(player.level())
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
            ZoneOperationalState.SAFE_HARBOR -> ChatFormatting.AQUA to "SAFE HARBOR"
            ZoneOperationalState.RESTRICTED -> ChatFormatting.YELLOW to "RESTRICTED"
            ZoneOperationalState.SHIELD_ENGAGED -> ChatFormatting.BLUE to "SHIELD ENGAGED"
            ZoneOperationalState.DUEL_COMBAT -> ChatFormatting.GOLD to "DUEL COMBAT"
            ZoneOperationalState.BREACHED -> ChatFormatting.RED to "BREACHED"
        }
        player.sendOverlayMessage(
            Component.literal("[$badge] ${zone.displayName} (${zone.zoneKey})").withStyle(color)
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
        val maxPacketsPerViewer = 120

        val iter = ZoneEnforcementController.activeVisualizersUntilMs.entries.iterator()
        while (iter.hasNext()) {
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
            val dimId = DimensionKeyCache.dimensionId(level)
            val nearby = collectNearbyZones(dimId, player.x, player.z, snapshot, virtualFallback)
            var sentForViewer = 0
            for (zone in nearby.take(4)) {
                if (sentForViewer >= maxPacketsPerViewer) break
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
                val budget = (maxPacketsPerViewer - sentForViewer).coerceAtMost(60)
                val pts = bounds.sampleWireframePoints(player.y + 1.0, maxPoints = budget)
                for (pt in pts) {
                    if (sentForViewer >= maxPacketsPerViewer) break
                    val dx = pt.x - player.x
                    val dz = pt.z - player.z
                    if (dx * dx + dz * dz <= maxDistSq) {
                        level.sendParticles(player, particle, true, false, pt.x, pt.y, pt.z, 1, 0.0, 0.0, 0.0, 0.0)
                        sentForViewer++
                    }
                }
            }
        }
    }

    private data class ShieldBarRenderState(
        val state: ZoneOperationalState,
        val displayName: String,
        val invulnerable: Boolean,
        val hpForLabel: Long,
        val maxHpForLabel: Long,
        val lockoutSec: Long,
        val progress: Float
    )

    private val shieldBarStates = ConcurrentHashMap<UUID, ShieldBarRenderState>()

    internal fun clearState() {
        shieldBarStates.clear()
    }

    private fun buildShieldBossBarTitle(
        displayName: String,
        state: ZoneOperationalState,
        invulnerable: Boolean,
        liveHp: Long,
        maxHp: Long,
        lockoutSec: Long
    ): Component = if (state == ZoneOperationalState.SHIELD_ENGAGED) {
        if (invulnerable) {
            Component.literal("[SHIELD] $displayName — OVERCHARGED (INVULNERABLE)").withStyle(ChatFormatting.AQUA)
        } else {
            val pct = (liveHp * 100L / maxHp).coerceIn(0L, 100L)
            Component.literal("[SHIELD] $displayName — $liveHp / $maxHp HP ($pct%)").withStyle(ChatFormatting.AQUA)
        }
    } else {
        val statusText = if (lockoutSec > 0L) {
            "과부하 락아웃 ${lockoutSec}초"
        } else {
            "재가동 대기 (/zone shield recharge >= 25%)"
        }
        Component.literal("[BREACHED] $displayName — $statusText").withStyle(ChatFormatting.RED)
    }

    private fun isWithinShieldBarRange(x: Double, z: Double, bounds: prd.minecraft.suit.zone.ZoneBounds): Boolean {
        val dx = when {
            x < bounds.minBlockX.toDouble() -> bounds.minBlockX.toDouble() - x
            x > bounds.maxBlockX + 1.0 -> x - (bounds.maxBlockX + 1.0)
            else -> 0.0
        }
        val dz = when {
            z < bounds.minBlockZ.toDouble() -> bounds.minBlockZ.toDouble() - z
            z > bounds.maxBlockZ + 1.0 -> z - (bounds.maxBlockZ + 1.0)
            else -> 0.0
        }
        return dx * dx + dz * dz <= SHIELD_BOSSBAR_RANGE_BLOCKS * SHIELD_BOSSBAR_RANGE_BLOCKS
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
            shieldBarStates.clear()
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
            val invulnerable = state == ZoneOperationalState.SHIELD_ENGAGED && schedule.shieldInvulnerable
            val progress = if (invulnerable) 1.0f else ratio
            val hpForLabel = if (state == ZoneOperationalState.SHIELD_ENGAGED && !invulnerable) liveHp else -1L
            val maxHpForLabel = if (state == ZoneOperationalState.SHIELD_ENGAGED && !invulnerable) maxHp else -1L
            val lockoutSec = if (state == ZoneOperationalState.BREACHED) {
                val lockedUntil = schedule.shieldRebootLockedUntil
                if (lockedUntil != null && now.isBefore(lockedUntil)) {
                    Duration.between(now, lockedUntil).seconds.coerceAtLeast(1L)
                } else {
                    0L
                }
            } else {
                -1L
            }

            val nextState = ShieldBarRenderState(
                state = state,
                displayName = zone.displayName,
                invulnerable = invulnerable,
                hpForLabel = hpForLabel,
                maxHpForLabel = maxHpForLabel,
                lockoutSec = lockoutSec,
                progress = progress
            )
            val color = if (state == ZoneOperationalState.SHIELD_ENGAGED) {
                BossEvent.BossBarColor.BLUE
            } else {
                BossEvent.BossBarColor.RED
            }
            val overlay = if (state == ZoneOperationalState.SHIELD_ENGAGED) {
                BossEvent.BossBarOverlay.NOTCHED_10
            } else {
                BossEvent.BossBarOverlay.PROGRESS
            }

            val existingBar = ZoneEnforcementController.shieldBossBars[zone.zoneId]
            val bar = if (existingBar == null) {
                val title = buildShieldBossBarTitle(zone.displayName, state, invulnerable, liveHp, maxHp, lockoutSec)
                ServerBossEvent(zone.zoneId, title, color, overlay).also { created ->
                    if (progress != 1.0f) {
                        created.setProgress(progress)
                    }
                    ZoneEnforcementController.shieldBossBars[zone.zoneId] = created
                    shieldBarStates[zone.zoneId] = nextState
                }
            } else {
                val prev = shieldBarStates[zone.zoneId]
                val titleChanged = prev == null ||
                    prev.state != nextState.state ||
                    prev.displayName != nextState.displayName ||
                    prev.invulnerable != nextState.invulnerable ||
                    prev.hpForLabel != nextState.hpForLabel ||
                    prev.maxHpForLabel != nextState.maxHpForLabel ||
                    prev.lockoutSec != nextState.lockoutSec
                if (titleChanged) {
                    existingBar.setName(buildShieldBossBarTitle(zone.displayName, state, invulnerable, liveHp, maxHp, lockoutSec))
                }
                if (prev == null || prev.state != nextState.state) {
                    existingBar.setColor(color)
                    existingBar.setOverlay(overlay)
                }
                if (prev == null || prev.progress != nextState.progress) {
                    existingBar.setProgress(progress)
                }
                if (prev != nextState) {
                    shieldBarStates[zone.zoneId] = nextState
                }
                existingBar
            }

            val bounds = zone.bounds
            // Prune stale/disconnected/respawned-old-instance players BEFORE addPlayer so Entity.equals(id) does not retain oldPlayer.
            var toRemove: MutableList<ServerPlayer>? = null
            for (attached in bar.players) {
                val live = server.playerList.getPlayer(attached.uuid)
                val keep = live === attached &&
                    DimensionKeyCache.dimensionId(attached.level()) == zone.dimensionId &&
                    isWithinShieldBarRange(attached.x, attached.z, bounds)
                if (!keep) {
                    val list = toRemove ?: ArrayList<ServerPlayer>(2)
                    toRemove = list
                    list.add(attached)
                }
            }
            val removals = toRemove
            if (removals != null) {
                for (detached in removals) {
                    bar.removePlayer(detached)
                }
            }
            for (player in server.playerList.players) {
                if (DimensionKeyCache.dimensionId(player.level()) != zone.dimensionId) continue
                if (isWithinShieldBarRange(player.x, player.z, bounds)) {
                    bar.addPlayer(player)
                }
            }
        }

        val iter = ZoneEnforcementController.shieldBossBars.entries.iterator()
        while (iter.hasNext()) {
            val (zoneId, bar) = iter.next()
            if (zoneId !in activeZoneIds) {
                bar.removeAllPlayers()
                iter.remove()
                shieldBarStates.remove(zoneId)
            }
        }
    }

    fun flushDirtyShieldCheckpoints() {
        if (SuitCoreRuntime.isShuttingDown) return
        val dirty = ZoneRuntime.shieldCombatEngine.drainDirtyCheckpointsWithEpoch()
        val stuckCollapses = ZoneRuntime.shieldCombatEngine.claimStuckZeroHpCollapseZones(ZoneRuntime.policyEvaluator)
        if (dirty.isEmpty() && stuckCollapses.isEmpty()) return
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            if (dirty.isNotEmpty()) {
                ZoneRuntime.shieldCombatEngine.restoreDirtyCheckpoints(dirty)
            }
            stuckCollapses.forEach { ZoneRuntime.shieldCombatEngine.markCollapseFailed(it.zoneId) }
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
            for (zone in stuckCollapses) {
                val ok = try {
                    svc.collapseShieldToBreached(zone.zoneId).success
                } catch (ex: CancellationException) {
                    ZoneRuntime.shieldCombatEngine.markCollapseFailed(zone.zoneId)
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error("Failed to retry stuck 0-HP shield collapse for zone {}", zone.zoneKey, ex)
                    false
                }
                if (!ok) {
                    ZoneRuntime.shieldCombatEngine.markCollapseFailed(zone.zoneId)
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
