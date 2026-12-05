package prd.minecraft.suit.combat

/**
 * Atomic server-thread inventory ammo port for [WeaponStateMachine] (`INV-CMB-004`).
 * Implemented over Minecraft player inventory on server thread or in-memory in deterministic tests.
 */
interface InventoryAmmoPort {
    fun countAvailable(ammoKey: String): Int
    fun consumeUpTo(ammoKey: String, maxRequested: Int): Int
}

class InMemoryAmmoPort(initial: Map<String, Int> = emptyMap()) : InventoryAmmoPort {
    private val counts = initial.toMutableMap()

    override fun countAvailable(ammoKey: String): Int = counts[ammoKey] ?: 0

    override fun consumeUpTo(ammoKey: String, maxRequested: Int): Int {
        if (maxRequested <= 0) return 0
        val avail = counts[ammoKey] ?: 0
        val taken = minOf(avail, maxRequested)
        counts[ammoKey] = avail - taken
        return taken
    }

    fun add(ammoKey: String, amount: Int) {
        counts[ammoKey] = (counts[ammoKey] ?: 0) + amount
    }
}

data class ShotFireOutcome(
    val fired: Boolean,
    val reason: String = "",
    val roundsConsumed: Int = 0,
    val effectiveSpreadDeg: Double = 0.0,
    val verticalRecoilDeg: Double = 0.0,
    val horizontalRecoilDeg: Double = 0.0,
    val remainingInMagazine: Int = 0
)

/**
 * Atomic server-thread weapon state machine (`ADR-014` §5.2, `INV-CMB-004`).
 *
 * Guarantees:
 * - Swap delay (`drawTimeMs`) prevents multi-weapon swap glitches.
 * - Tactical vs empty reload timing + chamber `+1` capacity.
 * - Ammo is ONLY deducted from [InventoryAmmoPort] at the exact atomic reload completion tick,
 *   so weapon swaps or reload cancellations NEVER duplicate or lose rounds (`INV-CMB-004`).
 */
class WeaponStateMachine(
    val stats: ComposedWeaponStats,
    val ammoKey: String = stats.weapon.defaultAmmoKey,
    initialRounds: Int = stats.magazineCapacity
) {
    var fireMode: FireMode = stats.weapon.supportedFireModes.first()
        private set
    var roundsInMagazine: Int = initialRounds.coerceIn(0, maxCapacityWithChamber())
        private set
    var adsActive: Boolean = false
        private set
    var readyAtMs: Long = 0L
        private set
    var lastShotAtMs: Long = Long.MIN_VALUE
        private set
    var reloadingUntilMs: Long? = null
        private set
    var isTacticalReload: Boolean = false
        private set
    var bloomDeg: Double = 0.0
        private set

    fun maxCapacityWithChamber(): Int =
        if (stats.weapon.supportsChamberPlusOne) stats.magazineCapacity + 1 else stats.magazineCapacity

    fun isReloading(): Boolean = reloadingUntilMs != null

    /**
     * Called when equipping/swapping to this weapon. Cancels any in-progress reload (zero ammo lost!)
     * and enforces `drawTimeMs` swap delay (`INV-CMB-004`).
     */
    fun onEquip(nowMs: Long) {
        cancelReload()
        adsActive = false
        bloomDeg = 0.0
        readyAtMs = nowMs + stats.drawTimeMs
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
        return fireMode
    }

    private var burstFiredInPull: Int = 0
    private var triggerHeldPreviously: Boolean = false

    fun releaseTrigger() {
        triggerHeldPreviously = false
        burstFiredInPull = 0
    }

    fun startReload(nowMs: Long, ammoPort: InventoryAmmoPort): Boolean {
        if (nowMs < readyAtMs) return false
        if (isReloading()) return false
        val targetCap = if (roundsInMagazine > 0) maxCapacityWithChamber() else stats.magazineCapacity
        if (roundsInMagazine >= targetCap) return false
        if (ammoPort.countAvailable(ammoKey) <= 0) return false

        adsActive = false
        releaseTrigger()
        isTacticalReload = roundsInMagazine > 0
        val duration = if (isTacticalReload) stats.tacticalReloadMs else stats.emptyReloadMs
        reloadingUntilMs = nowMs + duration
        return true
    }

    fun cancelReload() {
        reloadingUntilMs = null
        isTacticalReload = false
    }

    /**
     * Atomically completes reload once `nowMs >= reloadingUntilMs` (`INV-CMB-004`).
     * Consumes exact needed rounds from [ammoPort] only at completion — never earlier.
     */
    fun tickReload(nowMs: Long, ammoPort: InventoryAmmoPort): Int {
        val finishAt = reloadingUntilMs ?: return 0
        if (nowMs < finishAt) return 0

        val targetCap = if (isTacticalReload && roundsInMagazine > 0) maxCapacityWithChamber() else stats.magazineCapacity
        val needed = (targetCap - roundsInMagazine).coerceAtLeast(0)
        val loaded = ammoPort.consumeUpTo(ammoKey, needed)
        roundsInMagazine += loaded
        reloadingUntilMs = null
        isTacticalReload = false
        return loaded
    }

    fun tryFire(
        nowMs: Long,
        isMoving: Boolean = false,
        isAirborne: Boolean = false,
        isTriggerHeld: Boolean = false
    ): ShotFireOutcome {
        if (!isTriggerHeld) {
            triggerHeldPreviously = false
            burstFiredInPull = 0
        }
        if (nowMs < readyAtMs) {
            return ShotFireOutcome(false, "draw_delay_active", remainingInMagazine = roundsInMagazine)
        }
        if (isReloading()) {
            return ShotFireOutcome(false, "reloading", remainingInMagazine = roundsInMagazine)
        }
        when (fireMode) {
            FireMode.SEMI -> if (isTriggerHeld && triggerHeldPreviously) {
                return ShotFireOutcome(false, "semi_trigger_reset_required", remainingInMagazine = roundsInMagazine)
            }
            FireMode.BURST -> {
                val maxBurst = stats.weapon.burstCount.coerceAtLeast(1)
                if (isTriggerHeld && burstFiredInPull >= maxBurst) {
                    return ShotFireOutcome(false, "burst_complete_release_required", remainingInMagazine = roundsInMagazine)
                }
            }
            FireMode.AUTO -> Unit
        }
        if (lastShotAtMs != Long.MIN_VALUE && (nowMs - lastShotAtMs) < stats.shotIntervalMs) {
            return ShotFireOutcome(false, "rpm_cooldown", remainingInMagazine = roundsInMagazine)
        }
        if (roundsInMagazine <= 0) {
            return ShotFireOutcome(false, "magazine_empty", remainingInMagazine = 0)
        }

        // Decay bloom based on elapsed time since last shot
        if (lastShotAtMs != Long.MIN_VALUE) {
            val elapsedSec = ((nowMs - lastShotAtMs).coerceAtLeast(0L)) / 1000.0
            bloomDeg = (bloomDeg - elapsedSec * 3.5).coerceAtLeast(0.0)
        }

        val movePenalty = (if (isMoving) 0.7 else 0.0) + (if (isAirborne) 1.8 else 0.0)
        val adsFactor = if (adsActive) stats.weapon.adsSpreadMultiplier else 1.0
        val effectiveSpread = (stats.weapon.baseSpreadDeg * stats.spreadMultiplier * adsFactor + bloomDeg + movePenalty)
            .coerceAtLeast(0.0)

        val vRecoil = stats.weapon.verticalRecoilDeg * stats.recoilMultiplier * (if (adsActive) 0.75 else 1.0)
        val hRecoil = stats.weapon.horizontalRecoilDeg * stats.recoilMultiplier * (if (adsActive) 0.75 else 1.0)

        roundsInMagazine -= 1
        lastShotAtMs = nowMs
        triggerHeldPreviously = true
        burstFiredInPull += 1
        bloomDeg = (bloomDeg + vRecoil * 0.25).coerceAtMost(4.5)

        return ShotFireOutcome(
            fired = true,
            roundsConsumed = 1,
            effectiveSpreadDeg = effectiveSpread,
            verticalRecoilDeg = vRecoil,
            horizontalRecoilDeg = hRecoil,
            remainingInMagazine = roundsInMagazine
        )
    }
}
