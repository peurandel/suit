package prd.minecraft.suit.exosuit

import kotlin.math.sqrt

data class OreScanSample(
    val blockId: String,
    val x: Int,
    val y: Int,
    val z: Int
)

data class OreScanResult(
    val allowed: Boolean,
    val nextState: SuitFlightState,
    val countsByOre: Map<String, Int> = emptyMap(),
    val nearestOre: OreScanSample? = null,
    val rejectionReason: String? = null
)

data class MiningLaserResult(
    val allowed: Boolean,
    val nextState: SuitFlightState,
    val blockBroken: Boolean = false,
    val rejectionReason: String? = null
)

data class PrecisionHoverResult(
    val allowed: Boolean,
    val nextState: SuitFlightState,
    val hoverDurationTicks: Int = 0,
    val reachBonusBlocks: Double = 0.0,
    val rejectionReason: String? = null
)

data class RepairBeamResult(
    val allowed: Boolean,
    val nextState: SuitFlightState,
    val durabilityRestored: Int = 0,
    val rejectionReason: String? = null
)

/**
 * Pure deterministic non-combat utility module behavior handlers (`REQ-3A2-006`, `ADR-012`):
 * - `UTILITY_MINING_LASER`: zone-guarded block mining with low thermal cutting damage (6 DPS vs entities, IFF/safezone/combat-lock guarded)
 * - `UTILITY_ORE_SCANNER`: read-only spherical ore vein detection
 * - `UTILITY_PRECISION_HOVER`: vertical stabilization & construction reach assist
 * - `UTILITY_REPAIR_BEAM`: IFF-checked friendly/self armor durability repair
 */
object SuitUtilityController {
    const val BEHAVIOR_UTILITY_MINING_LASER: String = "UTILITY_MINING_LASER"
    const val BEHAVIOR_UTILITY_ORE_SCANNER: String = "UTILITY_ORE_SCANNER"
    const val BEHAVIOR_UTILITY_PRECISION_HOVER: String = "UTILITY_PRECISION_HOVER"
    const val BEHAVIOR_UTILITY_REPAIR_BEAM: String = "UTILITY_REPAIR_BEAM"

    /** Low thermal cutting damage vs entities (6 DPS at 250ms cooldown); triggers combat lock & safezone guards. */
    const val MINING_LASER_THERMAL_ENTITY_DAMAGE: Float = 1.5f

    /** Thermal cutting buffer bonus multiplier against active Protoss Plasma Shields (`SHIELD_ENGAGED`). */
    const val MINING_LASER_SHIELD_BONUS_MULTIPLIER: Double = 1.5

    /** Maximum block destroy speed (hardness) breakable by `muzzle_mining_laser` (allows ores/ancient debris, blocks obsidian/reinforced deepslate). */
    const val MINING_LASER_MAX_HARDNESS: Float = 30.0f

    val ALL_UTILITY_BEHAVIORS: Set<String> = setOf(
        BEHAVIOR_UTILITY_MINING_LASER,
        BEHAVIOR_UTILITY_ORE_SCANNER,
        BEHAVIOR_UTILITY_PRECISION_HOVER,
        BEHAVIOR_UTILITY_REPAIR_BEAM
    )

    fun isUtilityBehavior(behaviorKey: String?): Boolean =
        behaviorKey != null && behaviorKey in ALL_UTILITY_BEHAVIORS

    fun executeMiningLaser(
        part: SuitPartDefinition,
        currentState: SuitFlightState,
        bakedSpec: SuitBakedSpec,
        targetDistance: Double,
        canBreakInZone: Boolean,
        blockBreakable: Boolean,
        lastUsedMs: Long?,
        nowMs: Long,
        cooldownNowMs: Long = nowMs
    ): MiningLaserResult {
        if (part.behaviorKey != BEHAVIOR_UTILITY_MINING_LASER || part.weaponOffensive) {
            return MiningLaserResult(false, currentState, rejectionReason = "INVALID_UTILITY_PART")
        }
        if (!canBreakInZone) {
            return MiningLaserResult(false, currentState, rejectionReason = "ZONE_BREAK_DENIED")
        }
        if (!blockBreakable) {
            return MiningLaserResult(false, currentState, rejectionReason = "BLOCK_UNBREAKABLE")
        }
        if (!targetDistance.isFinite() || targetDistance < 0.0 || targetDistance > part.weaponRange) {
            return MiningLaserResult(false, currentState, rejectionReason = "OUT_OF_RANGE")
        }
        val act = SuitWeaponController.evaluateActivation(
            currentState = currentState,
            bakedSpec = bakedSpec,
            fuelCost = part.weaponFuelCost,
            heatGain = part.weaponHeatGain,
            cooldownMs = part.weaponCooldownMs,
            lastUsedMs = lastUsedMs,
            nowMs = nowMs,
            cooldownNowMs = cooldownNowMs
        )
        if (!act.allowed) {
            return MiningLaserResult(false, act.nextState, rejectionReason = act.rejectionReason?.name)
        }
        return MiningLaserResult(true, act.nextState, blockBroken = true)
    }

    fun executeOreScanner(
        part: SuitPartDefinition,
        currentState: SuitFlightState,
        bakedSpec: SuitBakedSpec,
        originX: Int,
        originY: Int,
        originZ: Int,
        candidates: List<OreScanSample>,
        lastUsedMs: Long?,
        nowMs: Long,
        cooldownNowMs: Long = nowMs
    ): OreScanResult {
        if (part.behaviorKey != BEHAVIOR_UTILITY_ORE_SCANNER || part.weaponOffensive) {
            return OreScanResult(false, currentState, rejectionReason = "INVALID_UTILITY_PART")
        }
        val act = SuitWeaponController.evaluateActivation(
            currentState = currentState,
            bakedSpec = bakedSpec,
            fuelCost = part.weaponFuelCost,
            heatGain = part.weaponHeatGain,
            cooldownMs = part.weaponCooldownMs,
            lastUsedMs = lastUsedMs,
            nowMs = nowMs,
            cooldownNowMs = cooldownNowMs
        )
        if (!act.allowed) {
            return OreScanResult(false, act.nextState, rejectionReason = act.rejectionReason?.name)
        }
        val (counts, nearest) = summarizeOreScan(originX, originY, originZ, part.effectRadius, candidates)
        return OreScanResult(true, act.nextState, countsByOre = counts, nearestOre = nearest)
    }

    /**
     * Pure ore scan aggregation helper (shared with `SuitWeaponController` to avoid duplicate `advanceState` calls).
     */
    fun summarizeOreScan(
        originX: Int,
        originY: Int,
        originZ: Int,
        radius: Double,
        candidates: List<OreScanSample>
    ): Pair<Map<String, Int>, OreScanSample?> {
        val radiusSq = radius * radius
        val inRange = candidates.filter { s ->
            val dx = (s.x - originX).toDouble()
            val dy = (s.y - originY).toDouble()
            val dz = (s.z - originZ).toDouble()
            dx * dx + dy * dy + dz * dz <= radiusSq
        }
        val counts = inRange.groupingBy { it.blockId }.eachCount()
        val nearest = inRange.minByOrNull { s ->
            val dx = (s.x - originX).toDouble()
            val dy = (s.y - originY).toDouble()
            val dz = (s.z - originZ).toDouble()
            sqrt(dx * dx + dy * dy + dz * dz)
        }
        return counts to nearest
    }

    fun executePrecisionHover(
        part: SuitPartDefinition,
        currentState: SuitFlightState,
        bakedSpec: SuitBakedSpec,
        flightAllowedInZone: Boolean,
        lastUsedMs: Long?,
        nowMs: Long,
        cooldownNowMs: Long = nowMs
    ): PrecisionHoverResult {
        if (part.behaviorKey != BEHAVIOR_UTILITY_PRECISION_HOVER || part.weaponOffensive) {
            return PrecisionHoverResult(false, currentState, rejectionReason = "INVALID_UTILITY_PART")
        }
        if (!flightAllowedInZone) {
            return PrecisionHoverResult(false, currentState, rejectionReason = "ZONE_FLIGHT_DENIED")
        }
        val act = SuitWeaponController.evaluateActivation(
            currentState = currentState,
            bakedSpec = bakedSpec,
            fuelCost = part.weaponFuelCost,
            heatGain = part.weaponHeatGain,
            cooldownMs = part.weaponCooldownMs,
            lastUsedMs = lastUsedMs,
            nowMs = nowMs,
            cooldownNowMs = cooldownNowMs
        )
        if (!act.allowed) {
            return PrecisionHoverResult(false, act.nextState, rejectionReason = act.rejectionReason?.name)
        }
        return PrecisionHoverResult(
            allowed = true,
            nextState = act.nextState,
            hoverDurationTicks = part.effectDurationTicks,
            reachBonusBlocks = 1.5 * part.effectAmplifier.coerceAtLeast(1)
        )
    }

    fun executeRepairBeam(
        part: SuitPartDefinition,
        currentState: SuitFlightState,
        bakedSpec: SuitBakedSpec,
        targetDistance: Double,
        isFriendlyOrSelf: Boolean,
        currentTargetDamage: Int,
        lastUsedMs: Long?,
        nowMs: Long,
        cooldownNowMs: Long = nowMs
    ): RepairBeamResult {
        if (part.behaviorKey != BEHAVIOR_UTILITY_REPAIR_BEAM || part.weaponOffensive) {
            return RepairBeamResult(false, currentState, rejectionReason = "INVALID_UTILITY_PART")
        }
        if (!isFriendlyOrSelf) {
            return RepairBeamResult(false, currentState, rejectionReason = "TARGET_NOT_FRIENDLY")
        }
        if (!targetDistance.isFinite() || targetDistance < 0.0 || targetDistance > part.weaponRange) {
            return RepairBeamResult(false, currentState, rejectionReason = "OUT_OF_RANGE")
        }
        if (currentTargetDamage <= 0) {
            return RepairBeamResult(false, currentState, rejectionReason = "ALREADY_UNDAMAGED")
        }
        val act = SuitWeaponController.evaluateActivation(
            currentState = currentState,
            bakedSpec = bakedSpec,
            fuelCost = part.weaponFuelCost,
            heatGain = part.weaponHeatGain,
            cooldownMs = part.weaponCooldownMs,
            lastUsedMs = lastUsedMs,
            nowMs = nowMs,
            cooldownNowMs = cooldownNowMs
        )
        if (!act.allowed) {
            return RepairBeamResult(false, act.nextState, rejectionReason = act.rejectionReason?.name)
        }
        val restored = computeRepairAmount(part, currentTargetDamage)
        return RepairBeamResult(true, act.nextState, durabilityRestored = restored)
    }

    /**
     * Pure durability restore helper (shared with `SuitWeaponController` to avoid duplicate `advanceState` calls).
     */
    fun computeRepairAmount(part: SuitPartDefinition, currentTargetDamage: Int): Int {
        if (currentTargetDamage <= 0) return 0
        val repairPower = part.effectAmplifier.coerceAtLeast(1)
        return minOf(currentTargetDamage, repairPower)
    }
}
