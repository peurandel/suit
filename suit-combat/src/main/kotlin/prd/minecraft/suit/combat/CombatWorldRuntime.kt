package prd.minecraft.suit.combat

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.component.DataComponents
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ClientboundPlayerRotationPacket
import net.minecraft.resources.Identifier
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.tags.BlockTags
import net.minecraft.tags.FluidTags
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.OwnableEntity
import net.minecraft.world.entity.Pose
import net.minecraft.world.entity.ai.attributes.AttributeModifier
import net.minecraft.world.entity.ai.attributes.Attributes
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.CustomData
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.world.DimensionKeyCache
import prd.minecraft.suit.social.IffContext
import prd.minecraft.suit.social.SocialRuntime
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZoneRuntime
import prd.minecraft.suit.zone.world.ZoneEnforcementController
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Soft SPI registered by `:suit-exosuit` during bootstrap so `:suit-combat` can query Exosuit armor,
 * ERA cassettes, recoil reduction, and blunt heat injection without any circular dependency (`INV-MOD-001`).
 */
interface ExosuitArmorProvider {
    fun resolveArmorProfile(player: ServerPlayer): SuitArmorProfile
    fun isWearingAuthorizedExosuit(player: ServerPlayer): Boolean
    fun isInCombatMode(player: ServerPlayer): Boolean = false
    fun recoilReductionFor(player: ServerPlayer): Double = 0.0
    fun consumeEraCassette(player: ServerPlayer, direction: EraDirection): Boolean = false
    fun addBluntHeat(player: ServerPlayer, heatDelta: Double) {}
}

/**
 * 20 TPS live Minecraft world wiring for `:suit-combat` V2 (`ADR-023`, `INV-CMB-001 ~ 007`).
 *
 * Strictly executes on the Minecraft server thread (`INV-THR-002`):
 * - Records online `ServerPlayer` hitboxes into [CombatRuntime.lagCompensationBuffer].
 * - Drives held [SfWeaponItem] state machines, `250ms` hold-to-fire timeout, sub-tick RPM accumulator,
 *   2-stage reload / compatible ammo swap, lazy heat cooling, weight speed modifier, and throttled camera recoil.
 * - Steps all virtual projectiles (globally capped at [MAX_ACTIVE_PROJECTILES] = 1500) through
 *   [CombatResolutionPipeline], applying damage inside [CombatDamageContext.withBallisticDamage] with
 *   `IGNITE` / `CORROSIVE` DoT, glass piercing, optional explosive block breaking, and particle traces.
 * - Exposes [fireExosuitBallisticMuzzle] so `:suit-exosuit` ballistic muzzles (`RAYCAST_RAIL`, `RAYCAST_ROTARY`)
 *   share the exact same physics, IFF passthrough, 3-state armor penetration, and lag-comp pipeline.
 */
object CombatWorldRuntime {
    const val MAX_ACTIVE_PROJECTILES: Int = 1_500
    const val MAX_TRACER_PARTICLES_PER_TICK: Int = 160
    const val HOLD_FIRE_TIMEOUT_MS: Long = 250L
    const val MAX_EXPLOSION_BLOCK_HARDNESS: Float = 3.5f
    private const val TICK_DURATION_MS: Double = 50.0
    internal const val MAX_DDA_STEPS: Int = 420
    private const val HITSCAN_VISUAL_MAX_RANGE: Double = 128.0
    private val WEAPON_WEIGHT_MODIFIER_ID: Identifier = Identifier.parse("suit:combat_weapon_weight")

    internal data class HeldSession(
        var slotIndex: Int,
        var stackRef: ItemStack,
        var customDataRef: CustomData? = null,
        var registrySnapshotRef: CombatDefinitionRegistry.Snapshot? = null,
        var instanceId: String,
        var weaponKey: String,
        var attachmentSignature: String,
        var machine: WeaponStateMachine,
        var lastRightClickMs: Long = Long.MIN_VALUE,
        var triggerDown: Boolean = false,
        var chargeFiredInPull: Boolean = false,
        var lastAdsToggleTick: Int = Int.MIN_VALUE,
        var lastRightClickTick: Int = Int.MIN_VALUE,
        var lastTickMs: Long = Long.MIN_VALUE
    )

    private data class PersistedSwapLockout(
        var savedCooldownEndMs: Long = 0L,
        var boltUntilMs: Long = 0L
    )

    private data class ActiveDot(
        val shooterUuid: UUID,
        val targetUuid: UUID,
        val dimensionId: String,
        val originDimId: String,
        val originX: Double,
        val originY: Double,
        val originZ: Double,
        val damagePerTick: Double,
        var remainingTicks: Int
    )

    private val registered = AtomicBoolean(false)
    private val heldSessions = ConcurrentHashMap<UUID, HeldSession>()
    private val swapLockoutsByPlayer = ConcurrentHashMap<UUID, ConcurrentHashMap<String, PersistedSwapLockout>>()
    private var activeProjectiles = ArrayList<VirtualProjectileEngine.VirtualProjectile>(128)
    private var steppingProjectiles = ArrayList<VirtualProjectileEngine.VirtualProjectile>(128)
    private var pendingNextTickProjectiles = ArrayList<VirtualProjectileEngine.VirtualProjectile>(128)
    private val activeDots = ArrayList<ActiveDot>(32)
    private var tracerBudgetTick: Int = Int.MIN_VALUE
    private var tracerParticlesUsedThisTick: Int = 0
    private var levelCacheTick: Int = Int.MIN_VALUE
    private var levelCacheServer: MinecraftServer? = null
    private val tickLevelMap = HashMap<String, ServerLevel>(8)

    private val pipeline: CombatResolutionPipeline by lazy {
        CombatResolutionPipeline(
            iffResolver = SocialRuntime.iffResolver,
            zoneSnapshotCache = ZoneRuntime.snapshotCache,
            zoneEvaluator = ZoneRuntime.policyEvaluator,
            shieldEngine = ZoneRuntime.shieldCombatEngine,
            lagBuffer = CombatRuntime.lagCompensationBuffer,
            feelAdapter = NoOpCombatFeelAdapter
        )
    }

    fun register() {
        if (!registered.compareAndSet(false, true)) return
        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            clearPlayer(handler.player)
        }
        ServerTickEvents.END_SERVER_TICK.register { server ->
            tickServer(server)
        }
    }

    fun clearPlayer(player: ServerPlayer) {
        heldSessions.remove(player.uuid)
        swapLockoutsByPlayer.remove(player.uuid)
        CombatRuntime.recoilAggregator.clear(player.uuid)
        CombatRuntime.sharedCooldowns.clearPlayer(player.uuid)
        CombatRuntime.lagCompensationBuffer.removeEntity(player.uuid)
        clearWeightModifier(player)
    }

    fun clearAll() {
        heldSessions.clear()
        swapLockoutsByPlayer.clear()
        activeProjectiles.clear()
        steppingProjectiles.clear()
        pendingNextTickProjectiles.clear()
        activeDots.clear()
        tracerBudgetTick = Int.MIN_VALUE
        tracerParticlesUsedThisTick = 0
        levelCacheTick = Int.MIN_VALUE
        levelCacheServer = null
        tickLevelMap.clear()
        CombatRuntime.recoilAggregator.clearAll()
        CombatRuntime.sharedCooldowns.clear()
        CombatRuntime.lagCompensationBuffer.clear()
    }

    // ---- Packet Input Handlers (called from CombatWeaponInputMixin on server thread) ----

    @JvmStatic
    fun isHoldingSfWeapon(player: ServerPlayer): Boolean {
        if (player.isSpectator || !player.isAlive || player.isDeadOrDying) return false
        if (CombatRuntime.exosuitArmorProvider?.isInCombatMode(player) == true) return false
        return SfWeaponItem.isWeaponStack(player.mainHandItem)
    }

    @JvmStatic
    fun onRightClickHold(player: ServerPlayer): Boolean {
        val stack = player.mainHandItem
        if (!SfWeaponItem.isWeaponStack(stack)) return false
        val tick = player.level().server.tickCount
        val nowMs = CombatTagTracker.monotonicMillis()
        val session = ensureSession(player, stack, nowMs) ?: return false
        // Deduplicate same-tick UseItemOn + UseItem pair
        if (session.lastRightClickTick == tick) return true
        session.lastRightClickTick = tick
        session.lastRightClickMs = nowMs
        val wasDown = session.triggerDown
        session.triggerDown = true
        val sm = session.machine
        if (sm.stats.weapon.chargeTimeMs > 0L) {
            if (!wasDown) session.chargeFiredInPull = false
            if (!session.chargeFiredInPull && canBeginOrContinueCharge(sm, nowMs)) {
                val ratio = sm.holdCharge(nowMs)
                sendGunHud(player, sm, "차징 ${(ratio * 100).toInt()}%")
            }
            return true
        }
        // Immediate shot on fresh press (responsiveness); sustained AUTO/BURST runs in tickServer
        if (!wasDown) {
            if (attemptPlayerShot(player, stack, sm, nowMs, isTriggerHeld = false, subTickAlpha = 0.0)) {
                CombatRuntime.sharedCooldowns.resetAccumulator("${player.uuid}:${sm.stats.weapon.weaponKey}")
                session.lastTickMs = nowMs
            }
        }
        return true
    }

    @JvmStatic
    fun onLeftClickAds(player: ServerPlayer): Boolean {
        val stack = player.mainHandItem
        if (!SfWeaponItem.isWeaponStack(stack)) return false
        val tick = player.level().server.tickCount
        val nowMs = CombatTagTracker.monotonicMillis()
        val session = ensureSession(player, stack, nowMs) ?: return false
        // Debounce START_DESTROY_BLOCK + handlePunch/handleAttack arriving in the same tick
        if (session.lastAdsToggleTick == tick) return true
        session.lastAdsToggleTick = tick
        val ads = session.machine.toggleAds()
        sendGunHud(player, session.machine, if (ads) "ADS ON" else "ADS OFF")
        return true
    }

    @JvmStatic
    fun onReloadKey(player: ServerPlayer): Boolean {
        val stack = player.mainHandItem
        if (!SfWeaponItem.isWeaponStack(stack)) return false
        val nowMs = CombatTagTracker.monotonicMillis()
        val session = ensureSession(player, stack, nowMs) ?: return false
        val sm = session.machine
        val ammoPort = PlayerInventoryAmmoPort(player.inventory)
        val started = sm.startReload(nowMs, ammoPort)
        syncStackState(player.uuid, stack, sm)
        if (started) {
            sendGunHud(player, sm, "재장전 중...")
        } else if (sm.isReloading()) {
            sendGunHud(player, sm, "이미 재장전 중")
        } else {
            sendGunHud(player, sm, "장전 불가")
        }
        return true
    }

    @JvmStatic
    fun onCycleFireModeKey(player: ServerPlayer): Boolean {
        val stack = player.mainHandItem
        if (!SfWeaponItem.isWeaponStack(stack)) return false
        val nowMs = CombatTagTracker.monotonicMillis()
        val session = ensureSession(player, stack, nowMs) ?: return false
        val mode = session.machine.cycleFireMode()
        syncStackState(player.uuid, stack, session.machine)
        sendGunHud(player, session.machine, "발사모드: ${mode.name}")
        return true
    }

    @JvmStatic
    fun onCycleAmmoKey(player: ServerPlayer): Boolean {
        val stack = player.mainHandItem
        if (!SfWeaponItem.isWeaponStack(stack)) return false
        val nowMs = CombatTagTracker.monotonicMillis()
        val session = ensureSession(player, stack, nowMs) ?: return false
        val ammoPort = PlayerInventoryAmmoPort(player.inventory)
        val nextKey = session.machine.cycleCompatibleAmmo(nowMs, ammoPort)
        syncStackState(player.uuid, stack, session.machine)
        if (nextKey != null) {
            val name = CombatRuntime.definitionRegistry.ammo(nextKey)?.displayName ?: nextKey
            sendGunHud(player, session.machine, "탄종 교체: $name")
        } else {
            sendGunHud(player, session.machine, "교체할 호환 탄약 없음/인벤 가득 참")
        }
        return true
    }

    // ---- Exosuit Ballistic Muzzle Integration (ADR-023 §5.2) ----

    /**
     * Unified firing entry point for `:suit-exosuit` ballistic muzzles (`RAYCAST_RAIL`, `RAYCAST_ROTARY`).
     * Preserves `INV-SPEC-IMMUTABLE` baked part damage by scaling against the ammo's base damage,
     * applies `velocityInheritance`, spawns through [VirtualProjectileEngine], and immediately resolves
     * tick-0 so short-range / hitscan shots feel instantaneous while long-range slugs remain in flight.
     */
    fun fireExosuitBallisticMuzzle(
        shooter: ServerPlayer,
        level: ServerLevel,
        partId: String,
        weaponKey: String,
        defaultAmmoKey: String,
        bakedDamage: Double,
        maxRange: Double,
        origin: Vec3,
        aimDir: Vec3,
        nowMs: Long = CombatTagTracker.monotonicMillis(),
        requireBeltAmmo: Boolean = false
    ): Boolean {
        val snap = CombatRuntime.definitionRegistry.snapshot()
        val weaponDef = snap.weaponsByKey[weaponKey] ?: return false
        val ammoPort = PlayerInventoryAmmoPort(shooter.inventory)
        // Prefer any compatible ammo carried in inventory; fall back to defaultAmmoKey
        val chosenAmmoKey = weaponDef.effectiveCompatibleAmmo()
            .firstOrNull { ammoPort.countAvailable(it) > 0 }
            ?: defaultAmmoKey
        val ammoDef = snap.ammoByKey[chosenAmmoKey] ?: snap.ammoByKey[defaultAmmoKey] ?: return false
        if (requireBeltAmmo) {
            if (ammoPort.consumeUpTo(ammoDef.ammoKey, 1) <= 0) {
                return false
            }
        } else if (ammoPort.countAvailable(ammoDef.ammoKey) > 0) {
            // Optional linked ammo consumption when carried (enables AP/HE/INC variants on Exosuit rotary/rail)
            ammoPort.consumeUpTo(ammoDef.ammoKey, 1)
        }

        val stats = ComposedWeaponStats.compose(weaponDef, WeaponAttachments.EMPTY)
        val dmgMult = if (ammoDef.baseDamage > 1e-6 && bakedDamage > 0.0) {
            bakedDamage / ammoDef.baseDamage
        } else {
            1.0
        }
        val effectiveStats = stats.copy(
            damageMultiplier = stats.damageMultiplier * dmgMult,
            weapon = stats.weapon.copy(
                falloff = stats.weapon.falloff.copy(
                    farDistanceMeters = max(stats.weapon.falloff.nearDistanceMeters + 1.0, maxRange.coerceAtLeast(8.0))
                )
            )
        )
        val dimId = DimensionKeyCache.dimensionId(level)
        val maxTicks = if (ammoDef.hitscan) {
            1
        } else {
            ceil(maxRange / ammoDef.muzzleVelocityBlocksPerTick.coerceAtLeast(0.5)).toInt().coerceIn(2, 100)
        }
        val volley = VirtualProjectileEngine.spawnPelletVolley(
            shooterUuid = shooter.uuid,
            dimensionId = dimId,
            stats = effectiveStats,
            ammo = ammoDef,
            origin = Vec3d(origin.x, origin.y, origin.z),
            aimDir = Vec3d(aimDir.x, aimDir.y, aimDir.z),
            shooterVelocityBpt = Vec3d(shooter.deltaMovement.x, shooter.deltaMovement.y, shooter.deltaMovement.z),
            spreadDeg = weaponDef.baseSpreadDeg * 0.5,
            maxTicks = maxTicks
        )
        val nowInstant = Instant.now()
        val latencyMs = shooter.connection.latency().toLong().coerceAtLeast(0L)
        for (proj in volley) {
            stepAndEnqueueProjectile(level, shooter, proj, nowMs, nowInstant, latencyMs)
        }
        return true
    }

    // ---- 20 TPS Server Tick ----

    private fun tickServer(server: MinecraftServer) {
        val nowMs = CombatTagTracker.monotonicMillis()
        val nowInstant = Instant.now()

        // 1. Record online ServerPlayer hitboxes ONLY (never mobs — memory cap INV-CMB-003)
        for (player in server.playerList.players) {
            if (!player.isAlive || player.isSpectator) {
                if (heldSessions.containsKey(player.uuid) ||
                    player.getAttribute(Attributes.MOVEMENT_SPEED)?.hasModifier(WEAPON_WEIGHT_MODIFIER_ID) == true
                ) {
                    clearPlayer(player)
                }
                continue
            }
            val dimId = DimensionKeyCache.dimensionId(player.level())
            val bb = player.boundingBox
            CombatRuntime.lagCompensationBuffer.recordSample(
                entityId = player.uuid,
                timestampMs = nowMs,
                box = AabbBox(bb.minX, bb.minY, bb.minZ, bb.maxX, bb.maxY, bb.maxZ),
                dimensionId = dimId
            )
            tickAndFlushPlayerRecoil(
                playerUuid = player.uuid,
                nowMs = nowMs,
                tickWeapon = { tickPlayerHeldWeapon(player, nowMs) },
                onFlush = { pitchUpDeg, yawDeg ->
                    // MC pitch: negative xRot tilts camera upward; no auto-return packet sent (`ADR-023` §6.3)
                    player.connection.send(
                        ClientboundPlayerRotationPacket(yawDeg.toFloat(), true, (-pitchUpDeg).toFloat(), true)
                    )
                }
            )
        }

        // 2. Step projectiles from previous ticks ONLY using double-buffered lists (zero toList() copy)
        if (activeProjectiles.isNotEmpty()) {
            val batch = activeProjectiles
            activeProjectiles = steppingProjectiles
            steppingProjectiles = batch
            activeProjectiles.clear()
            try {
                for (i in 0 until batch.size) {
                    val proj = batch[i]
                    val level = findLevel(server, proj.dimensionId) ?: continue
                    val shooter = server.playerList.getPlayer(proj.shooterUuid)
                    val latencyMs = shooter?.connection?.latency()?.toLong()?.coerceAtLeast(0L) ?: 0L
                    stepAndEnqueueProjectile(level, shooter, proj, nowMs, nowInstant, latencyMs)
                }
            } finally {
                batch.clear()
            }
        }
        if (pendingNextTickProjectiles.isNotEmpty()) {
            if (pendingNextTickProjectiles.size <= MAX_ACTIVE_PROJECTILES && activeProjectiles.isEmpty()) {
                val swap = activeProjectiles
                activeProjectiles = pendingNextTickProjectiles
                pendingNextTickProjectiles = swap
            } else {
                val remaining = (MAX_ACTIVE_PROJECTILES - activeProjectiles.size).coerceAtLeast(0)
                val take = min(remaining, pendingNextTickProjectiles.size)
                for (i in 0 until take) {
                    activeProjectiles.add(pendingNextTickProjectiles[i])
                }
                pendingNextTickProjectiles.clear()
            }
        }

        // 3. Tick active CORROSIVE DoTs
        if (activeDots.isNotEmpty()) {
            val iter = activeDots.iterator()
            while (iter.hasNext()) {
                val dot = iter.next()
                dot.remainingTicks -= 1
                val level = findLevel(server, dot.dimensionId)
                val target = level?.getEntity(dot.targetUuid) as? LivingEntity
                if (level == null || target == null || !target.isAlive || dot.remainingTicks < 0) {
                    iter.remove()
                    continue
                }
                if (dot.remainingTicks % 10 == 0) {
                    val shooter = server.playerList.getPlayer(dot.shooterUuid)
                    val dmg = (dot.damagePerTick * 10.0).toFloat()
                    if (dmg > 0f && canApplyIndirectDot(dot, shooter, target, nowInstant)) {
                        val src = if (shooter != null) level.damageSources().indirectMagic(shooter, shooter)
                        else level.damageSources().magic()
                        CombatDamageContext.withBallisticDamage(target) {
                            target.hurtServer(level, src, dmg)
                        }
                    }
                }
                if (dot.remainingTicks <= 0) iter.remove()
            }
        }
    }

    internal fun cancelHeldSessionTriggerAndCharge(
        playerUuid: UUID,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ): Boolean {
        val existing = heldSessions.remove(playerUuid) ?: return false
        val sm = existing.machine
        existing.triggerDown = false
        existing.chargeFiredInPull = false
        sm.cancelCharge()
        sm.releaseTrigger()
        // Save post-feed reload/bolt lockouts BEFORE cancelReload() clears reloadFed/reloadingUntilMs.
        saveSwapLockouts(playerUuid, existing.weaponKey, sm, nowMs)
        sm.cancelReload()
        sm.clearAds()
        sm.advanceHeat(nowMs, isHeld = true)
        syncStackState(playerUuid, existing.stackRef, sm)
        existing.lastTickMs = nowMs
        return true
    }

    internal fun hasHeldSessionForTest(playerUuid: UUID): Boolean =
        heldSessions.containsKey(playerUuid)

    internal fun heldSessionTriggerDownForTest(playerUuid: UUID): Boolean? =
        heldSessions[playerUuid]?.triggerDown

    internal fun heldSessionChargingForTest(playerUuid: UUID): Boolean? =
        heldSessions[playerUuid]?.machine?.isCharging()

    internal fun cutoffHeldSessionIfInCombatMode(
        playerUuid: UUID,
        inCombatMode: Boolean,
        nowMs: Long = CombatTagTracker.monotonicMillis()
    ): Boolean {
        if (!inCombatMode) return false
        cancelHeldSessionTriggerAndCharge(playerUuid, nowMs)
        return true
    }

    private fun tickPlayerHeldWeapon(player: ServerPlayer, nowMs: Long) {
        val stack = player.mainHandItem
        if (!SfWeaponItem.isWeaponStack(stack)) {
            heldSessions.remove(player.uuid)?.let { old ->
                saveSwapLockouts(player.uuid, old.weaponKey, old.machine, nowMs)
                clearWeightModifier(player)
            }
            return
        }
        // Prevent hidden real-hotbar SF gun from firing, releasing charge, or ticking reload during Exosuit Combat Mode
        if (cutoffHeldSessionIfInCombatMode(
                playerUuid = player.uuid,
                inCombatMode = CombatRuntime.exosuitArmorProvider?.isInCombatMode(player) == true,
                nowMs = nowMs
            )
        ) {
            clearWeightModifier(player)
            return
        }
        val session = ensureSession(player, stack, nowMs) ?: run {
            clearWeightModifier(player)
            return
        }
        val sm = session.machine
        val rawDelta = if (session.lastTickMs == Long.MIN_VALUE) TICK_DURATION_MS.toLong() else (nowMs - session.lastTickMs)
        val deltaMs = if (rawDelta <= 0L) 0.0 else rawDelta.coerceAtMost(200L).toDouble()
        session.lastTickMs = nowMs

        // Weapon weight movement slowdown (relieved when wearing authorized Exosuit)
        val wearingSuit = CombatRuntime.exosuitArmorProvider?.isWearingAuthorizedExosuit(player) == true
        val speedMult = WeaponStateMachine.computeWeightSpeedMultiplier(sm.stats.totalWeightKg, wearingSuit)
        applyWeightModifier(player, speedMult)

        // Advance reload state machine atomically
        val ammoPort = PlayerInventoryAmmoPort(player.inventory)
        val reloadRes = sm.tickReloadDetailed(nowMs, ammoPort)
        if (reloadRes.roundsLoaded > 0 || reloadRes.roundsReturned > 0 || reloadRes.completed || reloadRes.rejectedReason != null) {
            syncStackState(player.uuid, stack, sm)
            if (reloadRes.rejectedReason != null) {
                sendGunHud(player, sm, "탄종 교체 취소(인벤 가득 참)")
            } else if (reloadRes.completed) {
                sendGunHud(player, sm, "장전 완료")
            }
        }

        // Advance hold-to-fire (250ms packet gap timeout)
        if (session.triggerDown) {
            val sinceClick = nowMs - session.lastRightClickMs
            if (sinceClick > HOLD_FIRE_TIMEOUT_MS) {
                session.triggerDown = false
                if (sm.stats.weapon.chargeTimeMs > 0L && sm.isCharging() && !session.chargeFiredInPull) {
                    val ratio = sm.currentChargeRatio(nowMs)
                    if (ratio >= 0.15) {
                        attemptPlayerShot(player, stack, sm, nowMs, isTriggerHeld = false, subTickAlpha = 0.0, chargeOverride = ratio)
                    } else {
                        sm.cancelCharge()
                    }
                } else {
                    sm.cancelCharge()
                }
                session.chargeFiredInPull = false
                sm.releaseTrigger()
            } else if (sm.stats.weapon.chargeTimeMs > 0L) {
                if (!session.chargeFiredInPull && canBeginOrContinueCharge(sm, nowMs)) {
                    val ratio = sm.holdCharge(nowMs)
                    if (ratio >= 1.0) {
                        val fired = attemptPlayerShot(player, stack, sm, nowMs, isTriggerHeld = true, subTickAlpha = 0.0, chargeOverride = 1.0)
                        if (fired && sm.fireMode == FireMode.SEMI) {
                            session.chargeFiredInPull = true
                        }
                    }
                } else if (sm.isCharging()) {
                    sm.cancelCharge()
                }
            } else if ((sm.fireMode == FireMode.AUTO || sm.fireMode == FireMode.BURST) && deltaMs > 0.0) {
                val intervalMs = (if (sm.fireMode == FireMode.BURST) sm.stats.burstShotIntervalMs else sm.stats.shotIntervalMs)
                    .coerceAtLeast(1L).toDouble()
                val key = "${player.uuid}:${sm.stats.weapon.weaponKey}"
                val offsets = CombatRuntime.sharedCooldowns.consumeSubTickOffsets(key, deltaMs, intervalMs)
                for (i in offsets.indices) {
                    val alpha = offsets[i]
                    if (!attemptPlayerShot(player, stack, sm, nowMs, isTriggerHeld = true, subTickAlpha = alpha, bypassRpmCheck = true)) {
                        val remaining = offsets.size - i
                        CombatRuntime.sharedCooldowns.refundSubTickOffsets(key, remaining, intervalMs)
                        break
                    }
                }
            }
        }
    }

    private fun canBeginOrContinueCharge(sm: WeaponStateMachine, nowMs: Long): Boolean {
        if (sm.isReloading() || sm.overheated || nowMs < sm.readyAtMs || nowMs < sm.boltUntilMs) return false
        if (sm.stats.weapon.feedType != FeedType.BELT_FED_DIRECT && sm.roundsInMagazine <= 0) return false
        return true
    }

    private fun attemptPlayerShot(
        player: ServerPlayer,
        stack: ItemStack,
        sm: WeaponStateMachine,
        nowMs: Long,
        isTriggerHeld: Boolean,
        subTickAlpha: Double,
        chargeOverride: Double? = null,
        bypassRpmCheck: Boolean = false
    ): Boolean {
        val level = player.level()
        val dimId = DimensionKeyCache.dimensionId(level)
        if (isShooterBlockedBySafezone(player, dimId)) {
            player.sendOverlayMessage(Component.literal("[Combat] 안전구역 내에서는 발사할 수 없습니다.").withStyle(ChatFormatting.YELLOW))
            return false
        }
        val ammoPort = PlayerInventoryAmmoPort(player.inventory)
        val horizSpeedSq = player.deltaMovement.x * player.deltaMovement.x + player.deltaMovement.z * player.deltaMovement.z
        val shot = sm.tryFire(
            nowMs = nowMs,
            isMoving = horizSpeedSq > 0.0025,
            isAirborne = !player.onGround(),
            isTriggerHeld = isTriggerHeld,
            isSneaking = player.isShiftKeyDown,
            isProne = player.pose == Pose.SWIMMING,
            beltAmmoPort = ammoPort,
            requireBeltAmmo = true,
            chargeRatioOverride = chargeOverride,
            bypassRpmCheck = bypassRpmCheck
        )
        if (!shot.fired) {
            if (shot.reason == "magazine_empty" || shot.reason == "belt_ammo_empty") {
                sendGunHud(player, sm, "탄약 부족 (F: 장전)")
            } else if (shot.reason == "overheated") {
                sendGunHud(player, sm, "과열!")
            }
            return false
        }

        syncStackState(player.uuid, stack, sm)
        CombatTagTracker.recordCombatActivity(player.uuid, nowMs)

        val ammoDef = CombatRuntime.definitionRegistry.ammo(shot.activeAmmoKey) ?: return false
        val eye = player.eyePosition
        val look = player.lookAngle
        val volley = VirtualProjectileEngine.spawnPelletVolley(
            shooterUuid = player.uuid,
            dimensionId = dimId,
            stats = sm.stats,
            ammo = ammoDef,
            origin = Vec3d(eye.x, eye.y, eye.z),
            aimDir = Vec3d(look.x, look.y, look.z),
            shooterVelocityBpt = Vec3d(player.deltaMovement.x, player.deltaMovement.y, player.deltaMovement.z),
            spreadDeg = shot.effectiveSpreadDeg,
            verticalSprayOffsetDeg = shot.verticalSprayOffsetDeg,
            chargeDamageMult = shot.chargeDamageMult,
            chargeVelocityMult = shot.chargeVelocityMult,
            chargePenMult = shot.chargePenMult,
            subTickAlpha = subTickAlpha
        )

        // Apply physical recoil pushback (mitigated by Exosuit frame recoilReduction)
        val suitReduction = CombatRuntime.exosuitArmorProvider?.recoilReductionFor(player)?.coerceIn(0.0, 0.9) ?: 0.0
        val push = shot.recoilPushImpulse * (1.0 - suitReduction)
        if (push > 0.005) {
            player.deltaMovement = player.deltaMovement.add(look.scale(-push))
            player.needsSync = true
            player.syncVelocity = true
        }

        // Accumulate throttled camera recoil (skipped only visually if player disabled camera kick;
        // server spray offset `shot.verticalSprayOffsetDeg` was ALREADY applied above — INV-CMB-007!)
        if (CombatRuntime.playerPreferencePort.isCameraRecoilKickEnabled(player.uuid)) {
            val hJitter = (kotlin.random.Random.nextDouble() * 2.0 - 1.0) * shot.horizontalRecoilDeg
            CombatRuntime.recoilAggregator.accumulate(player.uuid, shot.verticalRecoilDeg, hJitter)
        }

        val nowInstant = Instant.now()
        val latencyMs = player.connection.latency().toLong().coerceAtLeast(0L)
        for (proj in volley) {
            stepAndEnqueueProjectile(level, player, proj, nowMs, nowInstant, latencyMs)
        }
        sendGunHud(player, sm, null)
        return true
    }

    internal inline fun tickAndFlushPlayerRecoil(
        playerUuid: UUID,
        nowMs: Long,
        tickWeapon: () -> Unit,
        onFlush: (pitchUpDeg: Double, yawDeg: Double) -> Unit
    ): Boolean {
        tickWeapon()
        if (CombatRuntime.recoilAggregator.isEmpty()) return false
        val delta = pollPendingRecoilForFlush(playerUuid, nowMs) ?: return false
        onFlush(delta.first, delta.second)
        return true
    }

    internal fun pollPendingRecoilForFlush(playerUuid: UUID, nowMs: Long): Pair<Double, Double>? {
        val agg = CombatRuntime.recoilAggregator
        if (!agg.hasEntry(playerUuid)) return null
        if (!CombatRuntime.playerPreferencePort.isCameraRecoilKickEnabled(playerUuid)) {
            agg.clear(playerUuid)
            return null
        }
        return agg.pollFlush(playerUuid, nowMs)
    }

    private fun stepAndEnqueueProjectile(
        level: ServerLevel,
        shooter: ServerPlayer?,
        proj: VirtualProjectileEngine.VirtualProjectile,
        nowMs: Long,
        nowInstant: Instant,
        shooterLatencyMs: Long
    ) {
        val params = DynamicParameterRegistry.snapshot()
        val atmosphere = params.atmosphereForDimension(proj.dimensionId)
        val hitscanRange = if (proj.ammo.hitscan) {
            max(proj.falloff.farDistanceMeters, 64.0).coerceAtMost(HITSCAN_VISUAL_MAX_RANGE)
        } else {
            HITSCAN_VISUAL_MAX_RANGE
        }
        val dir = proj.velocity.normalized()
        val stepScale = if (proj.ticksLived == 0 && proj.initialSubTickAlpha > 0.0 && !proj.ammo.hitscan) {
            1.0 + proj.initialSubTickAlpha.coerceIn(0.0, 0.95)
        } else {
            1.0
        }
        val predictedEnd = if (proj.ammo.hitscan) {
            proj.position + dir * hitscanRange
        } else {
            proj.position + proj.velocity * stepScale + Vec3d(0.0, -proj.ammo.gravityDropPerTickSq, 0.0)
        }

        val blocks = sampleBlocksAlongSegment(level, proj.position, predictedEnd)
        val targets = sampleTargetsAlongSegment(level, shooter, proj.shooterUuid, proj.position, predictedEnd, proj.ammo.explosionRadius, shooterLatencyMs, nowInstant)
        val isAdminBypass = shooter != null && ZoneEnforcementController.isZoneAdmin(shooter)

        val result = pipeline.resolveStep(
            projectile = proj,
            targets = targets,
            blocks = blocks,
            nowMs = nowMs,
            shooterLatencyMs = shooterLatencyMs,
            now = nowInstant,
            isAdminBypass = isAdminBypass,
            atmosphere = atmosphere,
            iffPassthrough = true,
            hitscanMaxRangeMeters = hitscanRange,
            onEraConsumed = { targetId, eraDir ->
                val victim = level.getEntity(targetId) as? ServerPlayer
                if (victim != null) {
                    CombatRuntime.exosuitArmorProvider?.consumeEraCassette(victim, eraDir)
                }
            },
            isOccluded = { from, to -> isExplosionOccludedAlongSegment(level, from, to) }
        )

        spawnTracerParticles(level, result.trace.startPos, result.trace.endPos, proj.ammo.hitscan)

        for (broken in result.brokenBlocks) {
            val pos = BlockPos(broken.x, broken.y, broken.z)
            if (level.isLoaded(pos)) {
                level.destroyBlock(pos, false, shooter)
            }
        }

        for (outcome in result.outcomes) {
            when (outcome) {
                is CombatResolutionPipeline.HitOutcome.DamageApplied -> {
                    val victim = level.getEntity(outcome.targetId) as? LivingEntity ?: continue
                    if (!victim.isAlive) continue
                    // indirectMagic bypasses vanilla armor (already computed with armorIgnore in pipeline)
                    // while preserving kill credit, pvp=false, and death attribution (`H-10`).
                    val src = if (shooter != null) level.damageSources().indirectMagic(shooter, shooter)
                    else level.damageSources().magic()
                    val hurt = CombatDamageContext.withBallisticDamage(victim) {
                        victim.hurtServer(level, src, outcome.finalDamage.toFloat())
                    }
                    if (hurt) {
                        if (victim is ServerPlayer) {
                            CombatTagTracker.recordCombatActivity(victim.uuid, nowMs)
                            CombatTagTracker.recordPvpCombatActivity(victim.uuid, nowMs)
                            CombatTagTracker.recordPvpCombatActivity(proj.shooterUuid, nowMs)
                        }
                        when (outcome.dotKind) {
                            DotKind.IGNITE -> if (outcome.dotDurationMs > 0) {
                                victim.igniteForSeconds((outcome.dotDurationMs / 1000.0f).coerceAtLeast(1.0f))
                            }
                            DotKind.CORROSIVE -> if (outcome.dotDurationMs > 0 && outcome.dotDamagePerSec > 0.0) {
                                val ticks = (outcome.dotDurationMs / 50).coerceAtLeast(10)
                                activeDots.add(
                                    ActiveDot(
                                        shooterUuid = proj.shooterUuid,
                                        targetUuid = victim.uuid,
                                        dimensionId = proj.dimensionId,
                                        originDimId = proj.dimensionId,
                                        originX = proj.origin.x,
                                        originY = proj.origin.y,
                                        originZ = proj.origin.z,
                                        damagePerTick = outcome.dotDamagePerSec / 20.0,
                                        remainingTicks = ticks
                                    )
                                )
                            }
                            DotKind.NONE -> Unit
                        }
                    }
                }
                is CombatResolutionPipeline.HitOutcome.BluntImpact -> {
                    val victim = level.getEntity(outcome.targetId) as? LivingEntity ?: continue
                    if (!victim.isAlive) continue
                    val hurt = if (outcome.bluntDamage > 0.01) {
                        val src = if (shooter != null) level.damageSources().indirectMagic(shooter, shooter)
                        else level.damageSources().magic()
                        CombatDamageContext.withBallisticDamage(victim) {
                            victim.hurtServer(level, src, outcome.bluntDamage.toFloat())
                        }
                    } else {
                        true
                    }
                    if (victim is ServerPlayer && hurt) {
                        CombatTagTracker.recordCombatActivity(victim.uuid, nowMs)
                        CombatTagTracker.recordPvpCombatActivity(victim.uuid, nowMs)
                        CombatTagTracker.recordPvpCombatActivity(proj.shooterUuid, nowMs)
                        if (victim.isAlive && outcome.suitHeatAdded > 0.0) {
                            CombatRuntime.exosuitArmorProvider?.addBluntHeat(victim, outcome.suitHeatAdded)
                        }
                    }
                    level.sendParticles(ParticleTypes.SMOKE, outcome.hitPos.x, outcome.hitPos.y, outcome.hitPos.z, 3, 0.05, 0.05, 0.05, 0.01)
                }
                is CombatResolutionPipeline.HitOutcome.Ricocheted -> {
                    level.sendParticles(ParticleTypes.CRIT, outcome.hitPos.x, outcome.hitPos.y, outcome.hitPos.z, 4, 0.05, 0.05, 0.05, 0.08)
                }
                is CombatResolutionPipeline.HitOutcome.EraIntercepted -> {
                    level.sendParticles(ParticleTypes.EXPLOSION, outcome.hitPos.x, outcome.hitPos.y, outcome.hitPos.z, 1, 0.0, 0.0, 0.0, 0.0)
                }
                is CombatResolutionPipeline.HitOutcome.AbsorbedByShield -> {
                    level.sendParticles(ParticleTypes.ELECTRIC_SPARK, result.trace.endPos.x, result.trace.endPos.y, result.trace.endPos.z, 6, 0.15, 0.15, 0.15, 0.05)
                }
                else -> Unit
            }
        }

        val expCenter = result.explosionCenter
        if (expCenter != null && proj.ammo.explosionRadius > 0.0) {
            level.sendParticles(ParticleTypes.EXPLOSION, expCenter.x, expCenter.y, expCenter.z, 2, 0.25, 0.25, 0.25, 0.0)
            val allowBlockBreak = params.rawValueOrNull("combat.explosive_block_break")?.equals("true", ignoreCase = true) == true
            if (allowBlockBreak) {
                breakExplosionBlocks(level, shooter, proj.shooterUuid, proj.dimensionId, expCenter, proj.ammo.explosionRadius, isAdminBypass, nowInstant)
            }
        }

        // Enqueue continuation & ricochet projectiles for NEXT tick within global cap (`INV-CMB-007`)
        val next = result.trace.nextProjectile
        if (next.active && (activeProjectiles.size + pendingNextTickProjectiles.size) < MAX_ACTIVE_PROJECTILES) {
            pendingNextTickProjectiles.add(next)
        }
        for (spawn in result.spawnedProjectiles) {
            if (spawn.active && (activeProjectiles.size + pendingNextTickProjectiles.size) < MAX_ACTIVE_PROJECTILES) {
                pendingNextTickProjectiles.add(spawn)
            }
        }
    }

    // ---- World Samplers (3D DDA + AABB Query) ----

    internal inline fun traverseDda(
        start: Vec3d,
        end: Vec3d,
        visitor: (x: Int, y: Int, z: Int) -> Boolean
    ) {
        val dx = end.x - start.x
        val dy = end.y - start.y
        val dz = end.z - start.z
        var x = floor(start.x).toInt()
        var y = floor(start.y).toInt()
        var z = floor(start.z).toInt()

        val stepX = if (dx > 1e-9) 1 else if (dx < -1e-9) -1 else 0
        val stepY = if (dy > 1e-9) 1 else if (dy < -1e-9) -1 else 0
        val stepZ = if (dz > 1e-9) 1 else if (dz < -1e-9) -1 else 0
        val endX = if (stepX == 0) x else floor(end.x).toInt()
        val endY = if (stepY == 0) y else floor(end.y).toInt()
        val endZ = if (stepZ == 0) z else floor(end.z).toInt()
        val tDeltaX = if (stepX != 0) abs(1.0 / dx) else Double.POSITIVE_INFINITY
        val tDeltaY = if (stepY != 0) abs(1.0 / dy) else Double.POSITIVE_INFINITY
        val tDeltaZ = if (stepZ != 0) abs(1.0 / dz) else Double.POSITIVE_INFINITY
        var tMaxX = if (x == endX) Double.POSITIVE_INFINITY else if (stepX > 0) ((x + 1.0 - start.x) / dx) else ((start.x - x) / -dx)
        var tMaxY = if (y == endY) Double.POSITIVE_INFINITY else if (stepY > 0) ((y + 1.0 - start.y) / dy) else ((start.y - y) / -dy)
        var tMaxZ = if (z == endZ) Double.POSITIVE_INFINITY else if (stepZ > 0) ((z + 1.0 - start.z) / dz) else ((start.z - z) / -dz)

        val maxSteps = (abs(endX - x) + abs(endY - y) + abs(endZ - z) + 2).coerceIn(1, MAX_DDA_STEPS)
        for (i in 0 until maxSteps) {
            if (!visitor(x, y, z)) break
            if (x == endX && y == endY && z == endZ) break
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    x += stepX
                    tMaxX = if (x == endX) Double.POSITIVE_INFINITY else tMaxX + tDeltaX
                } else {
                    z += stepZ
                    tMaxZ = if (z == endZ) Double.POSITIVE_INFINITY else tMaxZ + tDeltaZ
                }
            } else {
                if (tMaxY < tMaxZ) {
                    y += stepY
                    tMaxY = if (y == endY) Double.POSITIVE_INFINITY else tMaxY + tDeltaY
                } else {
                    z += stepZ
                    tMaxZ = if (z == endZ) Double.POSITIVE_INFINITY else tMaxZ + tDeltaZ
                }
            }
        }
    }

    private fun sampleBlocksAlongSegment(
        level: ServerLevel,
        start: Vec3d,
        end: Vec3d
    ): List<VirtualProjectileEngine.BlockObstacle> {
        val out = ArrayList<VirtualProjectileEngine.BlockObstacle>(16)
        val cursor = BlockPos.MutableBlockPos()
        traverseDda(start, end) { x, y, z ->
            cursor.set(x, y, z)
            if (level.isLoaded(cursor)) {
                val state = level.getBlockState(cursor)
                if (!state.isAir) {
                    val mat = classifyBlockMaterial(state, level, cursor)
                    if (mat != MaterialClass.AIR) {
                        val mutable = mat == MaterialClass.GLASS_OR_FOLIAGE && !state.`is`(BlockTags.LEAVES)
                        out.add(VirtualProjectileEngine.BlockObstacle(x, y, z, mat, mutableOnPierce = mutable))
                    }
                }
            }
            true
        }
        return out
    }

    private fun isExplosionOccludedAlongSegment(
        level: ServerLevel,
        from: Vec3d,
        to: Vec3d
    ): Boolean {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val dz = to.z - from.z
        if ((dx * dx + dy * dy + dz * dz) < 1e-12) return false
        val cursor = BlockPos.MutableBlockPos()
        var occluded = false
        traverseDda(from, to) { x, y, z ->
            cursor.set(x, y, z)
            if (!level.isOutsideBuildHeight(cursor) && !level.isLoaded(cursor)) {
                occluded = true
                return@traverseDda false
            }
            val state = level.getBlockState(cursor)
            if (!state.isAir) {
                val mat = classifyBlockMaterial(state, level, cursor)
                if (mat == MaterialClass.ARMORED_SOLID || mat == MaterialClass.SOFT_METAL) {
                    val bx = x.toDouble()
                    val by = y.toDouble()
                    val bz = z.toDouble()
                    val t = AabbBox.intersectAabbRaw(from.x, from.y, from.z, dx, dy, dz, bx, by, bz, bx + 1.0, by + 1.0, bz + 1.0)
                    if (t > 1e-4 && t < 1.0 - 1e-4) {
                        occluded = true
                        return@traverseDda false
                    }
                }
            }
            true
        }
        return occluded
    }

    private fun classifyBlockMaterial(state: BlockState, level: ServerLevel, pos: BlockPos): MaterialClass {
        if (state.fluidState.`is`(FluidTags.WATER)) return MaterialClass.WATER
        if (state.getCollisionShape(level, pos).isEmpty) return MaterialClass.AIR
        if (state.`is`(BlockTags.IMPERMEABLE) || state.`is`(Blocks.GLASS_PANE) || state.block.descriptionId.contains("glass")) {
            return MaterialClass.GLASS_OR_FOLIAGE
        }
        if (state.`is`(BlockTags.LEAVES)) {
            return MaterialClass.GLASS_OR_FOLIAGE
        }
        if (state.`is`(BlockTags.PLANKS) || state.`is`(BlockTags.LOGS) || state.`is`(BlockTags.FENCES) || state.`is`(BlockTags.WOODEN_DOORS)) {
            return MaterialClass.WOOD_OR_FENCE
        }
        val hardness = state.getDestroySpeed(level, pos)
        return when {
            hardness < 0.0f || hardness >= 5.0f -> MaterialClass.ARMORED_SOLID
            hardness >= 2.0f -> MaterialClass.SOFT_METAL
            else -> MaterialClass.WOOD_OR_FENCE
        }
    }

    private fun sampleTargetsAlongSegment(
        level: ServerLevel,
        shooter: ServerPlayer?,
        shooterUuid: UUID,
        start: Vec3d,
        end: Vec3d,
        explosionRadius: Double,
        shooterLatencyMs: Long,
        now: Instant
    ): List<VirtualProjectileEngine.TargetEntity> {
        val lagPad = if (shooterLatencyMs > 0L) ((shooterLatencyMs / 50.0) * 1.5).coerceAtMost(6.0) else 0.0
        val pad = explosionRadius.coerceAtLeast(0.0) + 1.5 + lagPad
        val box = AABB(
            min(start.x, end.x) - pad, min(start.y, end.y) - pad, min(start.z, end.z) - pad,
            max(start.x, end.x) + pad, max(start.y, end.y) + pad, max(start.z, end.z) + pad
        )
        val entities = level.getEntitiesOfClass(LivingEntity::class.java, box) { entity ->
            if (entity.uuid == shooterUuid || !entity.isAlive || entity.isSpectator || entity.isInvulnerable) return@getEntitiesOfClass false
            if (entity is ArmorStand || !entity.isPickable) return@getEntitiesOfClass false
            if (entity is ServerPlayer && entity.isCreative) return@getEntitiesOfClass false
            if (entity is OwnableEntity) {
                val owner = entity.owner
                if (owner != null && owner.uuid == shooterUuid) return@getEntitiesOfClass false
                if (owner is ServerPlayer && SocialRuntime.iffResolver.resolve(shooterUuid, owner.uuid, IffContext.COMBAT_DAMAGE, now).friendlyFireBlocked) {
                    return@getEntitiesOfClass false
                }
            }
            if (shooter != null && entity is ServerPlayer && !shooter.canHarmPlayer(entity)) {
                return@getEntitiesOfClass false
            }
            true
        }
        if (entities.isEmpty()) return emptyList()
        val provider = CombatRuntime.exosuitArmorProvider
        return entities.map { entity ->
            val bb = entity.boundingBox
            val vArmor = entity.armorValue.toDouble().coerceAtLeast(0.0)
            val vTough = entity.getAttributeValue(Attributes.ARMOR_TOUGHNESS).coerceAtLeast(0.0)
            val armor = if (entity is ServerPlayer && provider != null) {
                provider.resolveArmorProfile(entity).copy(
                    vanillaArmorPoints = vArmor,
                    vanillaArmorToughness = vTough
                )
            } else {
                SuitArmorProfile(vanillaArmorPoints = vArmor, vanillaArmorToughness = vTough)
            }
            VirtualProjectileEngine.TargetEntity(
                entityId = entity.uuid,
                isPlayer = entity is ServerPlayer,
                isNonHostile = ZoneEnforcementController.isNonHostileProtectedEntity(entity),
                box = AabbBox(bb.minX, bb.minY, bb.minZ, bb.maxX, bb.maxY, bb.maxZ),
                armorProfile = armor,
                eyeY = entity.eyeY,
                entityScale = entity.scale.toDouble().coerceAtLeast(0.1),
                yawDeg = entity.yRot.toDouble(),
                isHorizontalFlight = entity.pose == Pose.FALL_FLYING || entity.pose == Pose.SWIMMING,
                isTurret = false
            )
        }
    }

    private fun breakExplosionBlocks(
        level: ServerLevel,
        shooter: ServerPlayer?,
        shooterUuid: UUID,
        dimId: String,
        center: Vec3d,
        radius: Double,
        isAdminBypass: Boolean,
        now: Instant
    ) {
        val r = ceil(radius.coerceAtMost(5.0)).toInt()
        val rSq = radius * radius
        val cx = floor(center.x).toInt()
        val cy = floor(center.y).toInt()
        val cz = floor(center.z).toInt()
        val pos = BlockPos.MutableBlockPos()
        for (bx in (cx - r)..(cx + r)) {
            for (by in (cy - r)..(cy + r)) {
                for (bz in (cz - r)..(cz + r)) {
                    val dSq = (bx + 0.5 - center.x).let { it * it } +
                        (by + 0.5 - center.y).let { it * it } +
                        (bz + 0.5 - center.z).let { it * it }
                    if (dSq > rSq) continue
                    pos.set(bx, by, bz)
                    if (!level.isLoaded(pos)) continue
                    val state = level.getBlockState(pos)
                    if (state.isAir || level.getBlockEntity(pos) != null) continue
                    val hardness = state.getDestroySpeed(level, pos)
                    if (hardness < 0.0f || hardness > MAX_EXPLOSION_BLOCK_HARDNESS) continue
                    val allowed = ZoneRuntime.policyEvaluator.evaluateBlockBreak(
                        actorUuid = shooterUuid,
                        dimensionId = dimId,
                        bx = bx, by = by, bz = bz,
                        isBreachableBlock = false,
                        isAdminBypass = isAdminBypass,
                        now = now,
                        actorX = center.x, actorY = center.y, actorZ = center.z
                    ).allowed
                    if (allowed) {
                        level.destroyBlock(pos.immutable(), false, shooter)
                    }
                }
            }
        }
    }

    // ---- Session & Attribute Helpers ----

    private fun saveSwapLockouts(playerUuid: UUID, weaponKey: String, sm: WeaponStateMachine, nowMs: Long) {
        val remCooldown = maxOf(
            sm.savedCooldownEndMs,
            if (sm.reloadFed) (sm.reloadingUntilMs ?: 0L) else 0L
        )
        val boltEnd = sm.boltUntilMs
        if (remCooldown <= nowMs && boltEnd <= nowMs) return
        val map = swapLockoutsByPlayer.computeIfAbsent(playerUuid) { ConcurrentHashMap() }
        val entry = map.computeIfAbsent(weaponKey) { PersistedSwapLockout() }
        entry.savedCooldownEndMs = maxOf(entry.savedCooldownEndMs, remCooldown)
        entry.boltUntilMs = maxOf(entry.boltUntilMs, boltEnd)
    }

    private fun ensureSession(player: ServerPlayer, stack: ItemStack, nowMs: Long): HeldSession? =
        ensureHeldSession(player.uuid, player.inventory.selectedSlot, stack, nowMs)

    internal fun ensureHeldSession(
        playerUuid: UUID,
        slot: Int,
        stack: ItemStack,
        nowMs: Long
    ): HeldSession? {
        val currentCustomData = stack.get(DataComponents.CUSTOM_DATA)
        val snap = CombatRuntime.definitionRegistry.snapshot()
        val existing = heldSessions[playerUuid]
        if (existing != null &&
            existing.stackRef === stack &&
            existing.customDataRef === currentCustomData &&
            existing.slotIndex == slot &&
            existing.registrySnapshotRef === snap
        ) {
            return existing
        }
        val persisted = SfWeaponItem.readState(stack) ?: run {
            heldSessions.remove(playerUuid)?.let { old ->
                saveSwapLockouts(playerUuid, old.weaponKey, old.machine, nowMs)
            }
            return null
        }
        val weapon = snap.weaponsByKey[persisted.weaponKey] ?: run {
            heldSessions.remove(playerUuid)?.let { old ->
                saveSwapLockouts(playerUuid, old.weaponKey, old.machine, nowMs)
            }
            return null
        }
        val attSig = if (persisted.attachmentKeys.isEmpty()) {
            ""
        } else {
            persisted.attachmentKeys.entries.sortedBy { it.key.ordinal }.joinToString(",") { "${it.key}=${it.value}" }
        }
        if (existing != null &&
            existing.stackRef === stack &&
            existing.slotIndex == slot &&
            existing.registrySnapshotRef === snap &&
            existing.weaponKey == persisted.weaponKey &&
            existing.attachmentSignature == attSig &&
            existing.instanceId == persisted.instanceId
        ) {
            existing.customDataRef = currentCustomData
            return existing
        }
        if (existing != null) {
            saveSwapLockouts(playerUuid, existing.weaponKey, existing.machine, nowMs)
        }
        val stats = SfWeaponItem.composeStats(weapon, persisted.attachmentKeys, snap)
        val sm = WeaponStateMachine(
            stats = stats,
            ammoKey = persisted.ammoKey,
            initialRounds = persisted.rounds,
            sharedCooldowns = CombatRuntime.sharedCooldowns,
            cooldownGroupKey = "$playerUuid:${weapon.weaponKey}"
        )
        sm.restorePersistedState(
            savedAmmoKey = persisted.ammoKey,
            savedRounds = persisted.rounds,
            savedFireMode = persisted.fireMode,
            savedHeat = persisted.heat,
            savedHeatAtMs = persisted.lastHeatUpdatedMs,
            savedOverheated = persisted.overheated
        )
        swapLockoutsByPlayer[playerUuid]?.get(weapon.weaponKey)?.let { lock ->
            sm.restoreSwapLockouts(lock.savedCooldownEndMs, lock.boltUntilMs)
        }
        sm.onEquip(nowMs)
        val created = HeldSession(
            slotIndex = slot,
            stackRef = stack,
            customDataRef = currentCustomData,
            registrySnapshotRef = snap,
            instanceId = persisted.instanceId,
            weaponKey = weapon.weaponKey,
            attachmentSignature = attSig,
            machine = sm,
            lastTickMs = nowMs
        )
        heldSessions[playerUuid] = created
        return created
    }

    internal fun syncHeldSessionStackState(playerUuid: UUID, stack: ItemStack, sm: WeaponStateMachine) {
        syncStackState(playerUuid, stack, sm)
    }

    private fun syncStackState(playerUuid: UUID, stack: ItemStack, sm: WeaponStateMachine) {
        val current = SfWeaponItem.readState(stack) ?: return
        SfWeaponItem.writeState(
            stack,
            current.copy(
                ammoKey = sm.ammoKey,
                rounds = sm.roundsInMagazine,
                fireMode = sm.fireMode,
                heat = sm.heat,
                lastHeatUpdatedMs = sm.lastHeatUpdatedMs,
                overheated = sm.overheated
            )
        )
        heldSessions[playerUuid]?.let { session ->
            if (session.stackRef === stack) {
                session.customDataRef = stack.get(DataComponents.CUSTOM_DATA)
            }
        }
    }

    private fun applyWeightModifier(player: ServerPlayer, speedMultiplier: Double) {
        val attr = player.getAttribute(Attributes.MOVEMENT_SPEED) ?: return
        val delta = speedMultiplier - 1.0
        if (abs(delta) < 0.001) {
            if (attr.hasModifier(WEAPON_WEIGHT_MODIFIER_ID)) attr.removeModifier(WEAPON_WEIGHT_MODIFIER_ID)
            return
        }
        val existing = attr.getModifier(WEAPON_WEIGHT_MODIFIER_ID)
        if (existing != null && abs(existing.amount - delta) < 0.001) return
        if (existing != null) attr.removeModifier(WEAPON_WEIGHT_MODIFIER_ID)
        attr.addTransientModifier(
            AttributeModifier(WEAPON_WEIGHT_MODIFIER_ID, delta, AttributeModifier.Operation.ADD_MULTIPLIED_BASE)
        )
    }

    private fun clearWeightModifier(player: ServerPlayer) {
        val attr = player.getAttribute(Attributes.MOVEMENT_SPEED) ?: return
        if (attr.hasModifier(WEAPON_WEIGHT_MODIFIER_ID)) attr.removeModifier(WEAPON_WEIGHT_MODIFIER_ID)
    }

    private fun isShooterBlockedBySafezone(shooter: ServerPlayer, dimId: String): Boolean {
        if (ZoneEnforcementController.isZoneAdmin(shooter)) return false
        val evaluator = ZoneRuntime.policyEvaluator
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val primary = evaluator.primaryZoneAt(dimId, shooter.x, shooter.y, shooter.z) ?: return false
        val state = evaluator.effectiveOperationalState(primary, snapshot, Instant.now())
        if (state == ZoneOperationalState.BREACHED ||
            state == ZoneOperationalState.DUEL_COMBAT ||
            state == ZoneOperationalState.SHIELD_ENGAGED
        ) {
            return false
        }
        return !evaluator.resolveFlag(primary, prd.minecraft.suit.zone.ZoneFlag.PVP_DAMAGE, snapshot)
    }

    private fun canApplyIndirectDot(dot: ActiveDot, shooter: ServerPlayer?, target: LivingEntity, now: Instant): Boolean {
        if (target is ServerPlayer && dot.shooterUuid != target.uuid) {
            if (SocialRuntime.iffResolver.resolve(dot.shooterUuid, target.uuid, IffContext.COMBAT_DAMAGE, now).friendlyFireBlocked) {
                return false
            }
        }
        val attackerDim = shooter?.let { DimensionKeyCache.dimensionId(it.level()) } ?: dot.originDimId
        val attackerX = shooter?.x ?: dot.originX
        val attackerY = shooter?.y ?: dot.originY
        val attackerZ = shooter?.z ?: dot.originZ
        val decision = ZoneRuntime.policyEvaluator.evaluateEntityDamage(
            attackerUuid = dot.shooterUuid,
            victimUuid = (target as? ServerPlayer)?.uuid,
            attackerDim = attackerDim,
            attackerX = attackerX,
            attackerY = attackerY,
            attackerZ = attackerZ,
            victimDim = dot.dimensionId,
            victimX = target.x,
            victimY = target.y,
            victimZ = target.z,
            isVictimPlayer = target is ServerPlayer,
            isVictimNonHostile = ZoneEnforcementController.isNonHostileProtectedEntity(target),
            victimTrespassZoneId = (target as? ServerPlayer)?.let { ZoneEnforcementController.trespassZoneIdOf(it.uuid) },
            isAdminBypass = shooter != null && ZoneEnforcementController.isZoneAdmin(shooter)
        )
        return decision.allowed
    }

    private fun spawnTracerParticles(level: ServerLevel, start: Vec3d, end: Vec3d, hitscan: Boolean) {
        val dist = start.distanceTo(end)
        if (dist < 0.25) return
        val tick = level.server.tickCount
        if (tracerBudgetTick != tick) {
            tracerBudgetTick = tick
            tracerParticlesUsedThisTick = 0
        }
        val remaining = MAX_TRACER_PARTICLES_PER_TICK - tracerParticlesUsedThisTick
        if (remaining <= 0) return
        val activeLoad = maxOf(activeProjectiles.size, steppingProjectiles.size)
        val strideScale = when {
            activeLoad > 512 -> 4.0
            activeLoad > 256 -> 3.0
            activeLoad > 64 -> 2.0
            else -> 1.0
        }
        val step = (if (hitscan) 2.5 else 3.0) * strideScale
        val count = (dist / step).toInt().coerceIn(1, 16).coerceAtMost(remaining)
        tracerParticlesUsedThisTick += count
        val particle = if (hitscan) ParticleTypes.ELECTRIC_SPARK else ParticleTypes.CRIT
        for (i in 1..count) {
            val t = i.toDouble() / count.toDouble()
            val p = start.lerp(end, t)
            level.sendParticles(particle, p.x, p.y, p.z, 1, 0.0, 0.0, 0.0, 0.0)
        }
    }

    private fun sendGunHud(player: ServerPlayer, sm: WeaponStateMachine, status: String?) {
        val cap = sm.stats.magazineCapacity
        val suffix = if (status != null) " | $status" else ""
        val heatPart = if (sm.stats.weapon.maxHeat > 0.0) " | 열 ${sm.heat.toInt()}/${sm.stats.weapon.maxHeat.toInt()}" else ""
        player.sendOverlayMessage(
            Component.literal("[${sm.stats.weapon.displayName}] ${sm.roundsInMagazine}/$cap [${sm.fireMode.name}]$heatPart$suffix")
                .withStyle(ChatFormatting.AQUA)
        )
    }

    private fun findLevel(server: MinecraftServer, dimensionId: String): ServerLevel? {
        val tick = server.tickCount
        if (levelCacheServer !== server || levelCacheTick != tick) {
            tickLevelMap.clear()
            for (level in server.allLevels) {
                tickLevelMap[DimensionKeyCache.dimensionId(level)] = level
            }
            levelCacheServer = server
            levelCacheTick = tick
        }
        return tickLevelMap[dimensionId]
    }
}
