package prd.minecraft.suit.newsquest

/**
 * Pure deterministic objective verifier for contract quests (`M4-3`, `ADR-019`, `ADR-020`):
 * evaluates DELIVERY, MINING, and COORDINATE_REACH without requiring client mods or manual review.
 */
object QuestVerificationEngine {

    data class CoordinateTarget(
        val dimensionId: String,
        val x: Double,
        val y: Double,
        val z: Double,
        val radius: Double
    )

    const val MAX_WORLD_COORD: Double = 30_000_000.0
    const val MAX_VERTICAL_COORD: Double = 1_000_000.0
    const val MAX_TARGET_RADIUS: Double = 1_000_000.0

    /**
     * Parses `dim:x:y:z:radius` where `dim` itself may contain a namespace colon (e.g., `minecraft:overworld:0:128:0:32`).
     */
    fun parseCoordinateTarget(raw: String): CoordinateTarget? {
        val parts = raw.trim().split(':')
        if (parts.size < 5) return null
        val radius = parts[parts.size - 1].toDoubleOrNull() ?: return null
        val z = parts[parts.size - 2].toDoubleOrNull() ?: return null
        val y = parts[parts.size - 3].toDoubleOrNull() ?: return null
        val x = parts[parts.size - 4].toDoubleOrNull() ?: return null
        val dim = parts.subList(0, parts.size - 4).joinToString(":")
        if (dim.isBlank() ||
            !x.isFinite() || !y.isFinite() || !z.isFinite() || !radius.isFinite() ||
            kotlin.math.abs(x) > MAX_WORLD_COORD ||
            kotlin.math.abs(y) > MAX_VERTICAL_COORD ||
            kotlin.math.abs(z) > MAX_WORLD_COORD ||
            radius <= 0.0 || radius > MAX_TARGET_RADIUS ||
            !(radius * radius).isFinite()
        ) {
            return null
        }
        return CoordinateTarget(dim, x, y, z, radius)
    }

    fun isWithinCoordinateTarget(
        rawTarget: String,
        playerDimensionId: String,
        playerX: Double,
        playerY: Double,
        playerZ: Double
    ): Boolean {
        if (!playerX.isFinite() || !playerY.isFinite() || !playerZ.isFinite()) return false
        val target = parseCoordinateTarget(rawTarget) ?: return false
        if (playerDimensionId != target.dimensionId) return false
        val dx = playerX - target.x
        val dy = playerY - target.y
        val dz = playerZ - target.z
        val distSq = dx * dx + dy * dy + dz * dz
        return distSq.isFinite() && distSq <= target.radius * target.radius
    }

    fun verifyDeliveryDelta(expectedItemId: String, deliveredItemId: String, quantity: Long): Long {
        val expected = expectedItemId.trim()
        if (expected.isEmpty()) return 0L
        return if (expected.equals(deliveredItemId.trim(), ignoreCase = true) && quantity > 0L) quantity else 0L
    }

    fun verifyMiningDelta(expectedBlockId: String, minedBlockId: String, count: Long = 1L): Long {
        val expected = expectedBlockId.trim()
        if (expected.isEmpty()) return 0L
        return if (expected.equals(minedBlockId.trim(), ignoreCase = true) && count > 0L) count else 0L
    }
}
