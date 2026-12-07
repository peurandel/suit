package prd.minecraft.suit.combat

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Atomic server-thread inventory ammo port for [WeaponStateMachine] (`INV-CMB-004`).
 * Implemented over Minecraft player inventory on server thread or in-memory in deterministic tests.
 */
interface InventoryAmmoPort {
    fun countAvailable(ammoKey: String): Int
    fun consumeUpTo(ammoKey: String, maxRequested: Int): Int

    /**
     * Checks whether [amount] rounds of [ammoKey] can be safely returned without dropping or losing items.
     */
    fun canAccept(ammoKey: String, amount: Int): Boolean = true

    /**
     * Atomically deposits exactly [amount] rounds of [ammoKey] (returns `false` without mutation if full).
     */
    fun depositExact(ammoKey: String, amount: Int): Boolean = true
}

class InMemoryAmmoPort(
    initial: Map<String, Int> = emptyMap(),
    private val maxTotalRounds: Int = Int.MAX_VALUE
) : InventoryAmmoPort {
    private val counts = initial.toMutableMap()

    override fun countAvailable(ammoKey: String): Int = counts[ammoKey] ?: 0

    fun totalRounds(): Int = counts.values.sum()

    override fun consumeUpTo(ammoKey: String, maxRequested: Int): Int {
        if (maxRequested <= 0) return 0
        val avail = counts[ammoKey] ?: 0
        val taken = minOf(avail, maxRequested)
        counts[ammoKey] = avail - taken
        return taken
    }

    override fun canAccept(ammoKey: String, amount: Int): Boolean {
        if (amount <= 0) return true
        return totalRounds().toLong() + amount.toLong() <= maxTotalRounds.toLong()
    }

    override fun depositExact(ammoKey: String, amount: Int): Boolean {
        if (amount <= 0) return true
        if (!canAccept(ammoKey, amount)) return false
        counts[ammoKey] = (counts[ammoKey] ?: 0) + amount
        return true
    }

    fun add(ammoKey: String, amount: Int) {
        counts[ammoKey] = (counts[ammoKey] ?: 0) + amount
    }
}

/**
 * Per-`partId` / `weaponKey` shared cooldown & sub-tick RPM tracker (`ADR-022` `lastMuzzleFireByPartId`, `ADR-023` §5.1).
 * Prevents duplicate Exosuit muzzle slots or identical weapons from bypassing fire-rate intervals via swapping.
 */
class SharedWeaponCooldownTracker {
    private val lastShotAtByKey = ConcurrentHashMap<String, Long>()
    private val accumulatorMsByKey = ConcurrentHashMap<String, Double>()

    fun lastShotAt(key: String): Long = lastShotAtByKey[key] ?: Long.MIN_VALUE

    fun recordShot(key: String, nowMs: Long) {
        lastShotAtByKey[key] = nowMs
    }

    /**
     * Advances fractional sub-tick RPM accumulator and returns normalized `[0.0, 1.0)` intra-tick shot offsets.
     * Clamped to [maxShotsPerTick] (`INV-CMB-007`) to prevent TPS-spike firestorms.
     */
    fun consumeSubTickOffsets(
        key: String,
        deltaMs: Double,
        shotIntervalMs: Double,
        maxShotsPerTick: Int = VirtualProjectileEngine.MAX_SHOTS_PER_TICK
    ): List<Double> {
        if (!deltaMs.isFinite() || deltaMs <= 0.0 || !shotIntervalMs.isFinite() || shotIntervalMs <= 0.0) {
            return emptyList()
        }
        val cap = shotIntervalMs * maxShotsPerTick.coerceAtLeast(1)
        var acc = ((accumulatorMsByKey[key] ?: 0.0) + deltaMs).coerceAtMost(cap)
        if (acc < shotIntervalMs) {
            accumulatorMsByKey[key] = acc
            return emptyList()
        }
        val offsets = ArrayList<Double>(maxShotsPerTick.coerceAtLeast(1))
        var emitted = 0
        while (acc >= shotIntervalMs && emitted < maxShotsPerTick) {
            acc -= shotIntervalMs
            // Elapsed fraction inside this tick where the shot occurred
            val alpha = (1.0 - (acc / deltaMs).coerceIn(0.0, 1.0)).coerceIn(0.0, 0.99)
            offsets.add(alpha)
            emitted += 1
        }
        accumulatorMsByKey[key] = acc
        return offsets
    }

    fun refundSubTickOffsets(key: String, count: Int, shotIntervalMs: Double, maxShotsPerTick: Int = VirtualProjectileEngine.MAX_SHOTS_PER_TICK) {
        if (count <= 0 || !shotIntervalMs.isFinite() || shotIntervalMs <= 0.0) return
        val cap = shotIntervalMs * maxShotsPerTick.coerceAtLeast(1)
        val cur = accumulatorMsByKey[key] ?: 0.0
        accumulatorMsByKey[key] = (cur + count * shotIntervalMs).coerceAtMost(cap)
    }

    fun resetAccumulator(key: String) {
        accumulatorMsByKey.remove(key)
    }

    fun clearPlayer(playerUuid: UUID) {
        val prefix = "$playerUuid:"
        lastShotAtByKey.keys.removeIf { it.startsWith(prefix) }
        accumulatorMsByKey.keys.removeIf { it.startsWith(prefix) }
    }

    fun clear() {
        lastShotAtByKey.clear()
        accumulatorMsByKey.clear()
    }
}

data class ShotFireOutcome(
    val fired: Boolean,
    val reason: String = "",
    val roundsConsumed: Int = 0,
    val effectiveSpreadDeg: Double = 0.0,
    val verticalRecoilDeg: Double = 0.0,
    val horizontalRecoilDeg: Double = 0.0,
    val remainingInMagazine: Int = 0,
    val verticalSprayOffsetDeg: Double = 0.0,
    val recoilPushImpulse: Double = 0.0,
    val chargeRatio: Double = 0.0,
    val chargeDamageMult: Double = 1.0,
    val chargeVelocityMult: Double = 1.0,
    val chargePenMult: Double = 1.0,
    val activeAmmoKey: String = ""
)

data class ReloadTickOutcome(
    val roundsLoaded: Int = 0,
    val roundsReturned: Int = 0,
    val completed: Boolean = false,
    val rejectedReason: String? = null
)

/**
 * Atomic server-thread weapon state machine (`ADR-014` §5.2, `ADR-023` §5, `INV-CMB-004`).
 *
 * Guarantees:
 * - Swap delay (`drawTimeMs`) and anti-swap-cancel reload cooldown (`max(drawEnd, savedReloadCooldownEnd)`).
 * - 3 `FeedType` modes: `MAGAZINE` (2-stage `feedMs -> cooldownMs` + chamber `+1`),
 *   `ROUND_BY_ROUND` (interruptible 1-round-at-a-time atomic load),
 *   `BELT_FED_DIRECT` (zero-reload direct ammo draw for Exosuit linked muzzles/turrets).
 * - Compatible ammo swap refunds existing magazine rounds atomically and rejects on full inventory.
 * - Lazy-cooling weapon `heat`, `charge_up`, `manual_action` bolt cycling, `BURST` intra-burst RPM & interval.
 * - Identical server-side spray offset and bloom regardless of player camera recoil toggle (`INV-CMB-007`).
 */
class WeaponStateMachine(
    val stats: ComposedWeaponStats,
    ammoKey: String = stats.weapon.defaultAmmoKey,
    initialRounds: Int = stats.magazineCapacity,
    private val sharedCooldowns: SharedWeaponCooldownTracker? = null,
    private val cooldownGroupKey: String = stats.weapon.weaponKey
) {
    var ammoKey: String = ammoKey
        private set
    var fireMode: FireMode = stats.weapon.supportedFireModes.first()
        private set
    var roundsInMagazine: Int = if (stats.weapon.feedType == FeedType.BELT_FED_DIRECT) {
        0
    } else {
        initialRounds.coerceIn(0, maxCapacityWithChamber())
    }
        private set
    var adsActive: Boolean = false
        private set
    var readyAtMs: Long = 0L
        private set
    var lastShotAtMs: Long = Long.MIN_VALUE
        private set
    var reloadFeedAtMs: Long? = null
        private set
    var reloadingUntilMs: Long? = null
        private set
    var reloadFed: Boolean = false
        private set
    var isTacticalReload: Boolean = false
        private set
    var pendingSwapAmmoKey: String? = null
        private set
    var savedCooldownEndMs: Long = 0L
        private set
    var boltUntilMs: Long = 0L
        private set
    var burstCooldownUntilMs: Long = 0L
        private set
    var bloomDeg: Double = 0.0
        private set
    var sprayOffsetDeg: Double = 0.0
        private set
    var heat: Double = 0.0
        private set
    var overheated: Boolean = false
        private set
    var lastHeatUpdatedMs: Long = Long.MIN_VALUE
        private set
    var chargeStartedAtMs: Long? = null
        private set

    private var burstFiredInPull: Int = 0
    private var triggerHeldPreviously: Boolean = false

    fun maxCapacityWithChamber(): Int =
        if (stats.weapon.feedType == FeedType.MAGAZINE && stats.weapon.supportsChamberPlusOne) {
            stats.magazineCapacity + 1
        } else {
            stats.magazineCapacity
        }

    fun isReloading(): Boolean = reloadingUntilMs != null || reloadFeedAtMs != null
    fun isCharging(): Boolean = chargeStartedAtMs != null

    /**
     * Restores persisted lightweight NBT state (`CUSTOM_DATA["suit_gun"]`) without mutating DB.
     */
    fun restorePersistedState(
        savedAmmoKey: String,
        savedRounds: Int,
        savedFireMode: FireMode,
        savedHeat: Double,
        savedHeatAtMs: Long,
        savedOverheated: Boolean = false
    ) {
        if (savedAmmoKey in stats.weapon.effectiveCompatibleAmmo()) {
            ammoKey = savedAmmoKey
        }
        roundsInMagazine = if (stats.weapon.feedType == FeedType.BELT_FED_DIRECT) 0
        else savedRounds.coerceIn(0, maxCapacityWithChamber())
        if (savedFireMode in stats.weapon.supportedFireModes) {
            fireMode = savedFireMode
        }
        val cleanHeat = if (savedHeat.isFinite()) savedHeat else 0.0
        heat = if (stats.weapon.maxHeat > 0.0) cleanHeat.coerceIn(0.0, stats.weapon.maxHeat) else 0.0
        overheated = stats.weapon.maxHeat > 0.0 && (savedOverheated || heat >= stats.weapon.maxHeat - 1e-6)
        lastHeatUpdatedMs = savedHeatAtMs
    }

    /**
     * Restores anti-swap-cancel post-feed reload cooldown & bolt cycle timers before [onEquip] (`INV-CMB-004`).
     */
    fun restoreSwapLockouts(savedCooldownEndMs: Long, boltUntilMs: Long) {
        this.savedCooldownEndMs = maxOf(this.savedCooldownEndMs, savedCooldownEndMs)
        this.boltUntilMs = maxOf(this.boltUntilMs, boltUntilMs)
    }

    /**
     * Advances lazy cooling based strictly on timestamp difference (zero per-tick loop overhead).
     */
    fun advanceHeat(nowMs: Long, isHeld: Boolean = true) {
        val maxH = stats.weapon.maxHeat
        if (maxH <= 0.0) {
            heat = 0.0
            overheated = false
            return
        }
        if (lastHeatUpdatedMs != Long.MIN_VALUE && nowMs > lastHeatUpdatedMs) {
            if (isHeld || stats.weapon.coolInInventory) {
                val elapsedSec = (nowMs - lastHeatUpdatedMs) / 1000.0
                heat = (heat - elapsedSec * stats.weapon.coolPerSec).coerceAtLeast(0.0)
                if (overheated && heat <= maxH * OVERHEAT_RESUME_RATIO) {
                    overheated = false
                }
            }
        }
        lastHeatUpdatedMs = nowMs
    }

    /**
     * Called when equipping/swapping to this weapon.
     * - If reload had NOT reached `feedMs`, cancels cleanly with zero ammo consumed (`INV-CMB-004`).
     * - If reload ALREADY reached `feedMs` (ammo loaded), preserves remaining post-feed `cooldown`
     *   so swapping cannot cancel reload recovery (`ADR-023` §5.1).
     */
    fun onEquip(nowMs: Long) {
        val remCooldown = if (reloadFed) (reloadingUntilMs ?: 0L) else 0L
        savedCooldownEndMs = maxOf(savedCooldownEndMs, remCooldown)
        cancelReload()
        chargeStartedAtMs = null
        adsActive = false
        bloomDeg = 0.0
        sprayOffsetDeg = 0.0
        advanceHeat(nowMs, isHeld = false)
        readyAtMs = maxOf(nowMs + stats.drawTimeMs, savedCooldownEndMs)
    }

    fun toggleAds(): Boolean {
        if (isReloading()) {
            adsActive = false
            return false
        }
        adsActive = !adsActive
        return adsActive
    }

    fun cycleFireMode(): FireMode {
        val modes = stats.weapon.supportedFireModes
        val idx = modes.indexOf(fireMode).coerceAtLeast(0)
        fireMode = modes[(idx + 1) % modes.size]
        releaseTrigger()
        return fireMode
    }

    fun releaseTrigger() {
        triggerHeldPreviously = false
        burstFiredInPull = 0
        sharedCooldowns?.resetAccumulator(cooldownGroupKey)
    }

    /**
     * Begins or updates `charge_up` holding and returns current charge progress `0.0..1.0`.
     */
    fun holdCharge(nowMs: Long): Double {
        val cMs = stats.weapon.chargeTimeMs
        if (cMs <= 0L) return 1.0
        val started = chargeStartedAtMs ?: nowMs.also { chargeStartedAtMs = it }
        return ((nowMs - started).coerceAtLeast(0L).toDouble() / cMs.toDouble()).coerceIn(0.0, 1.0)
    }

    fun currentChargeRatio(nowMs: Long): Double {
        val cMs = stats.weapon.chargeTimeMs
        if (cMs <= 0L) return 0.0
        val started = chargeStartedAtMs ?: return 0.0
        return ((nowMs - started).coerceAtLeast(0L).toDouble() / cMs.toDouble()).coerceIn(0.0, 1.0)
    }

    fun cancelCharge() {
        chargeStartedAtMs = null
    }

    /**
     * Starts switching to [targetAmmoKey] (or next owned compatible ammo via [cycleCompatibleAmmo]).
     * - `BELT_FED_DIRECT`: switches immediately with short `beltSwitchMs` (`350ms`) delay.
     * - `MAGAZINE` / `ROUND_BY_ROUND`: verifies inventory can accept current loaded rounds (`INV-CMB-004`)
     *   before scheduling swap reload; actual refund + load occurs atomically at `feedMs`.
     */
    fun startAmmoSwap(nowMs: Long, targetAmmoKey: String, ammoPort: InventoryAmmoPort, beltSwitchMs: Long = DEFAULT_BELT_SWITCH_MS): Boolean {
        if (targetAmmoKey == ammoKey) return false
        if (targetAmmoKey !in stats.weapon.effectiveCompatibleAmmo()) return false
        if (nowMs < readyAtMs || isReloading()) return false
        if (ammoPort.countAvailable(targetAmmoKey) <= 0) return false

        if (stats.weapon.feedType == FeedType.BELT_FED_DIRECT) {
            ammoKey = targetAmmoKey
            readyAtMs = maxOf(readyAtMs, nowMs + beltSwitchMs.coerceAtLeast(0L))
            releaseTrigger()
            return true
        }

        if (roundsInMagazine > 0 && !ammoPort.canAccept(ammoKey, roundsInMagazine)) {
            return false
        }
        adsActive = false
        chargeStartedAtMs = null
        releaseTrigger()
        pendingSwapAmmoKey = targetAmmoKey
        isTacticalReload = false
        reloadFed = false
        if (stats.weapon.feedType == FeedType.ROUND_BY_ROUND) {
            reloadFeedAtMs = nowMs + stats.perRoundFeedMs
            reloadingUntilMs = reloadFeedAtMs
        } else {
            reloadFeedAtMs = nowMs + stats.emptyFeedMs
            reloadingUntilMs = nowMs + stats.emptyReloadMs
        }
        return true
    }

    fun cycleCompatibleAmmo(nowMs: Long, ammoPort: InventoryAmmoPort): String? {
        val list = stats.weapon.effectiveCompatibleAmmo()
        if (list.size <= 1) return null
        val curIdx = list.indexOf(ammoKey).coerceAtLeast(0)
        for (offset in 1 until list.size) {
            val candidate = list[(curIdx + offset) % list.size]
            if (ammoPort.countAvailable(candidate) > 0 && startAmmoSwap(nowMs, candidate, ammoPort)) {
                return candidate
            }
        }
        return null
    }

    fun startReload(nowMs: Long, ammoPort: InventoryAmmoPort): Boolean {
        if (stats.weapon.feedType == FeedType.BELT_FED_DIRECT) return false
        if (nowMs < readyAtMs) return false
        if (isReloading()) return false
        val targetCap = if (roundsInMagazine > 0 && stats.weapon.feedType == FeedType.MAGAZINE) {
            maxCapacityWithChamber()
        } else {
            stats.magazineCapacity
        }
        if (roundsInMagazine >= targetCap) return false
        if (ammoPort.countAvailable(ammoKey) <= 0) return false

        adsActive = false
        chargeStartedAtMs = null
        releaseTrigger()
        pendingSwapAmmoKey = null
        reloadFed = false

        return when (stats.weapon.feedType) {
            FeedType.MAGAZINE -> {
                isTacticalReload = roundsInMagazine > 0
                val feedDur = if (isTacticalReload) stats.tacticalFeedMs else stats.emptyFeedMs
                val totalDur = if (isTacticalReload) stats.tacticalReloadMs else stats.emptyReloadMs
                reloadFeedAtMs = nowMs + feedDur
                reloadingUntilMs = nowMs + totalDur
                true
            }
            FeedType.ROUND_BY_ROUND -> {
                isTacticalReload = roundsInMagazine > 0
                reloadFeedAtMs = nowMs + stats.perRoundFeedMs
                reloadingUntilMs = nowMs + stats.perRoundFeedMs
                true
            }
            FeedType.BELT_FED_DIRECT -> false
        }
    }

    fun cancelReload() {
        reloadFeedAtMs = null
        reloadingUntilMs = null
        reloadFed = false
        isTacticalReload = false
        pendingSwapAmmoKey = null
    }

    fun clearAds() {
        adsActive = false
    }

    /**
     * Backward-compatible overload returning rounds loaded on this tick (`INV-CMB-004`).
     */
    fun tickReload(nowMs: Long, ammoPort: InventoryAmmoPort): Int =
        tickReloadDetailed(nowMs, ammoPort).roundsLoaded

    /**
     * Atomically processes 2-stage `feedMs -> cooldownMs` reload, `ROUND_BY_ROUND` per-shell loading,
     * and compatible ammo swap refunds (`INV-CMB-004`).
     */
    fun tickReloadDetailed(nowMs: Long, ammoPort: InventoryAmmoPort): ReloadTickOutcome {
        val feedAt = reloadFeedAtMs
        val finishAt = reloadingUntilMs
        if (feedAt == null && finishAt == null) return ReloadTickOutcome()

        var loaded = 0
        var returned = 0

        if (!reloadFed && feedAt != null && nowMs >= feedAt) {
            val swapKey = pendingSwapAmmoKey
            if (swapKey != null) {
                if (roundsInMagazine > 0) {
                    if (!ammoPort.canAccept(ammoKey, roundsInMagazine) || !ammoPort.depositExact(ammoKey, roundsInMagazine)) {
                        cancelReload()
                        return ReloadTickOutcome(rejectedReason = "inventory_full_ammo_swap_rejected")
                    }
                    returned = roundsInMagazine
                    roundsInMagazine = 0
                }
                ammoKey = swapKey
                pendingSwapAmmoKey = null
            }

            when (stats.weapon.feedType) {
                FeedType.MAGAZINE -> {
                    val targetCap = if (isTacticalReload && roundsInMagazine > 0) maxCapacityWithChamber() else stats.magazineCapacity
                    val needed = (targetCap - roundsInMagazine).coerceAtLeast(0)
                    loaded = ammoPort.consumeUpTo(ammoKey, needed)
                    roundsInMagazine += loaded
                    reloadFed = true
                    reloadFeedAtMs = null
                }
                FeedType.ROUND_BY_ROUND -> {
                    if (roundsInMagazine < stats.magazineCapacity) {
                        loaded = ammoPort.consumeUpTo(ammoKey, 1)
                        roundsInMagazine += loaded
                    }
                    if (loaded > 0 && roundsInMagazine < stats.magazineCapacity && ammoPort.countAvailable(ammoKey) > 0) {
                        reloadFeedAtMs = nowMs + stats.perRoundFeedMs
                        reloadingUntilMs = reloadFeedAtMs
                        return ReloadTickOutcome(roundsLoaded = loaded, roundsReturned = returned, completed = false)
                    }
                    cancelReload()
                    return ReloadTickOutcome(roundsLoaded = loaded, roundsReturned = returned, completed = true)
                }
                FeedType.BELT_FED_DIRECT -> {
                    cancelReload()
                    return ReloadTickOutcome()
                }
            }
        }

        if (reloadFed && finishAt != null && nowMs >= finishAt) {
            savedCooldownEndMs = 0L
            cancelReload()
            return ReloadTickOutcome(roundsLoaded = loaded, roundsReturned = returned, completed = true)
        }

        return ReloadTickOutcome(roundsLoaded = loaded, roundsReturned = returned, completed = false)
    }

    /**
     * Fires a single shot (backward-compatible V1 signature + V2 stance, charge, and belt-fed ammo port).
     */
    fun tryFire(
        nowMs: Long,
        isMoving: Boolean = false,
        isAirborne: Boolean = false,
        isTriggerHeld: Boolean = false,
        isSneaking: Boolean = false,
        isProne: Boolean = false,
        beltAmmoPort: InventoryAmmoPort? = null,
        requireBeltAmmo: Boolean = true,
        chargeRatioOverride: Double? = null,
        bypassRpmCheck: Boolean = false
    ): ShotFireOutcome {
        advanceHeat(nowMs, isHeld = true)
        if (!isTriggerHeld) {
            triggerHeldPreviously = false
            burstFiredInPull = 0
        }
        if (nowMs < readyAtMs) {
            return ShotFireOutcome(false, "draw_delay_active", remainingInMagazine = roundsInMagazine, activeAmmoKey = ammoKey)
        }
        if (nowMs < boltUntilMs) {
            return ShotFireOutcome(false, "bolt_cycling", remainingInMagazine = roundsInMagazine, activeAmmoKey = ammoKey)
        }
        if (isReloading()) {
            // ROUND_BY_ROUND allows immediate fire interruption when >= 1 shell is loaded (`ADR-023` §5.1)
            if (stats.weapon.feedType == FeedType.ROUND_BY_ROUND && roundsInMagazine > 0 && pendingSwapAmmoKey == null) {
                cancelReload()
            } else {
                return ShotFireOutcome(false, "reloading", remainingInMagazine = roundsInMagazine, activeAmmoKey = ammoKey)
            }
        }
        if (overheated) {
            return ShotFireOutcome(false, "overheated", remainingInMagazine = roundsInMagazine, activeAmmoKey = ammoKey)
        }
        when (fireMode) {
            FireMode.SEMI -> if (isTriggerHeld && triggerHeldPreviously) {
                return ShotFireOutcome(false, "semi_trigger_reset_required", remainingInMagazine = roundsInMagazine, activeAmmoKey = ammoKey)
            }
            FireMode.BURST -> {
                val maxBurst = stats.weapon.burstCount.coerceAtLeast(1)
                if (nowMs < burstCooldownUntilMs) {
                    return ShotFireOutcome(false, "burst_interval_cooldown", remainingInMagazine = roundsInMagazine, activeAmmoKey = ammoKey)
                }
                if (isTriggerHeld && burstFiredInPull >= maxBurst) {
                    if (stats.weapon.burstContinuousHold) {
                        burstFiredInPull = 0
                    } else {
                        return ShotFireOutcome(false, "burst_complete_release_required", remainingInMagazine = roundsInMagazine, activeAmmoKey = ammoKey)
                    }
                }
            }
            FireMode.AUTO -> Unit
        }

        val effectiveLastShot = maxOf(lastShotAtMs, sharedCooldowns?.lastShotAt(cooldownGroupKey) ?: Long.MIN_VALUE)
        val requiredInterval = if (fireMode == FireMode.BURST) stats.burstShotIntervalMs else stats.shotIntervalMs
        if (!bypassRpmCheck && effectiveLastShot != Long.MIN_VALUE && (nowMs - effectiveLastShot) < requiredInterval) {
            return ShotFireOutcome(false, "rpm_cooldown", remainingInMagazine = roundsInMagazine, activeAmmoKey = ammoKey)
        }

        // Atomic ammo deduction by FeedType (`INV-CMB-004`)
        val consumed: Int = when (stats.weapon.feedType) {
            FeedType.BELT_FED_DIRECT -> {
                if (requireBeltAmmo) {
                    val taken = beltAmmoPort?.consumeUpTo(ammoKey, 1) ?: 0
                    if (taken <= 0) {
                        return ShotFireOutcome(false, "belt_ammo_empty", remainingInMagazine = 0, activeAmmoKey = ammoKey)
                    }
                    taken
                } else {
                    0
                }
            }
            FeedType.MAGAZINE, FeedType.ROUND_BY_ROUND -> {
                if (roundsInMagazine <= 0) {
                    return ShotFireOutcome(false, "magazine_empty", remainingInMagazine = 0, activeAmmoKey = ammoKey)
                }
                roundsInMagazine -= 1
                1
            }
        }

        // Decay bloom & server spray offset based on elapsed time since last shot
        if (lastShotAtMs != Long.MIN_VALUE) {
            val elapsedSec = ((nowMs - lastShotAtMs).coerceAtLeast(0L)) / 1000.0
            bloomDeg = (bloomDeg - elapsedSec * 3.5).coerceAtLeast(0.0)
            sprayOffsetDeg = (sprayOffsetDeg - elapsedSec * 2.0).coerceAtLeast(0.0)
        }

        val inacc = stats.weapon.inaccuracy
        val stancePenalty = inacc.standBonusDeg +
            (if (isMoving) inacc.moveBonusDeg else 0.0) +
            (if (isProne) inacc.proneBonusDeg else if (isSneaking) inacc.sneakBonusDeg else 0.0) +
            (if (isAirborne) inacc.airborneBonusDeg else 0.0)
        val heatSpreadBonus = if (stats.weapon.maxHeat > 0.0 && heat >= stats.weapon.maxHeat * HIGH_HEAT_SPREAD_RATIO) {
            ((heat / stats.weapon.maxHeat) - HIGH_HEAT_SPREAD_RATIO) * 3.0
        } else {
            0.0
        }
        val adsFactor = if (adsActive) stats.weapon.adsSpreadMultiplier else 1.0
        val effectiveSpread = (stats.weapon.baseSpreadDeg * stats.spreadMultiplier * adsFactor + bloomDeg + stancePenalty + heatSpreadBonus)
            .coerceAtLeast(0.0)

        val vRecoil = stats.weapon.verticalRecoilDeg * stats.recoilMultiplier * (if (adsActive) 0.75 else 1.0)
        val hRecoil = stats.weapon.horizontalRecoilDeg * stats.recoilMultiplier * (if (adsActive) 0.75 else 1.0)
        // Server spray bias stays IDENTICAL even if player disables camera recoil packet (`INV-CMB-007`)
        val shotSprayOffset = sprayOffsetDeg

        val push = stats.weapon.recoilPush
        val pushImpulse = when {
            isAirborne -> push.airborneImpulse
            isProne -> push.proneImpulse
            isSneaking -> push.sneakImpulse
            else -> push.standImpulse
        } * stats.recoilMultiplier

        val chargeRatio = (chargeRatioOverride ?: currentChargeRatio(nowMs)).coerceIn(0.0, 1.0)
        val cDmg = 1.0 + (stats.weapon.chargeMaxDamageMult - 1.0) * chargeRatio
        val cVel = 1.0 + (stats.weapon.chargeMaxVelocityMult - 1.0) * chargeRatio
        val cPen = 1.0 + (stats.weapon.chargeMaxPenMult - 1.0) * chargeRatio
        chargeStartedAtMs = null

        lastShotAtMs = nowMs
        sharedCooldowns?.recordShot(cooldownGroupKey, nowMs)
        triggerHeldPreviously = true
        burstFiredInPull += 1
        if (fireMode == FireMode.BURST && burstFiredInPull >= stats.weapon.burstCount.coerceAtLeast(1) && stats.weapon.burstIntervalMs > 0L) {
            burstCooldownUntilMs = nowMs + stats.weapon.burstIntervalMs
        }
        if (stats.weapon.boltTimeMs > 0L) {
            boltUntilMs = nowMs + stats.weapon.boltTimeMs
            if (stats.weapon.unscopeOnBolt) {
                adsActive = false
            }
        }
        bloomDeg = (bloomDeg + vRecoil * 0.25).coerceAtMost(4.5)
        sprayOffsetDeg = (sprayOffsetDeg + vRecoil * 0.35).coerceAtMost(6.0)

        if (stats.weapon.maxHeat > 0.0 && stats.weapon.heatPerShot > 0.0) {
            val addedHeat = stats.weapon.heatPerShot * stats.heatMultiplier * (1.0 + 0.5 * chargeRatio)
            heat = (heat + addedHeat).coerceAtMost(stats.weapon.maxHeat)
            if (heat >= stats.weapon.maxHeat - 1e-6) {
                overheated = true
            }
            lastHeatUpdatedMs = nowMs
        }

        val remaining = if (stats.weapon.feedType == FeedType.BELT_FED_DIRECT) {
            beltAmmoPort?.countAvailable(ammoKey) ?: 0
        } else {
            roundsInMagazine
        }
        return ShotFireOutcome(
            fired = true,
            roundsConsumed = consumed,
            effectiveSpreadDeg = effectiveSpread,
            verticalRecoilDeg = vRecoil,
            horizontalRecoilDeg = hRecoil,
            remainingInMagazine = remaining,
            verticalSprayOffsetDeg = shotSprayOffset,
            recoilPushImpulse = pushImpulse,
            chargeRatio = chargeRatio,
            chargeDamageMult = cDmg,
            chargeVelocityMult = cVel,
            chargePenMult = cPen,
            activeAmmoKey = ammoKey
        )
    }

    companion object {
        const val OVERHEAT_RESUME_RATIO: Double = 0.35
        const val HIGH_HEAT_SPREAD_RATIO: Double = 0.70
        const val DEFAULT_BELT_SWITCH_MS: Long = 350L
        const val DEFAULT_WEIGHT_PENALTY_PER_KG: Double = 0.015
        const val MAX_WEIGHT_PENALTY: Double = 0.35

        /**
         * Computes movement speed multiplier for held weapon weight (`-1.5% / kg`, capped `-35%`).
         * Wearing an authorized Exosuit relieves penalty by [suitPenaltyScale] (default `0.0` = full servo relief).
         */
        fun computeWeightSpeedMultiplier(
            totalWeightKg: Double,
            wearingAuthorizedExosuit: Boolean,
            penaltyPerKg: Double = DEFAULT_WEIGHT_PENALTY_PER_KG,
            suitPenaltyScale: Double = 0.0
        ): Double {
            if (!totalWeightKg.isFinite() || totalWeightKg <= 0.0) return 1.0
            val scale = if (wearingAuthorizedExosuit) suitPenaltyScale.coerceIn(0.0, 1.0) else 1.0
            val reduction = (totalWeightKg * penaltyPerKg.coerceAtLeast(0.0) * scale).coerceIn(0.0, MAX_WEIGHT_PENALTY)
            return (1.0 - reduction).coerceIn(1.0 - MAX_WEIGHT_PENALTY, 1.0)
        }
    }
}
