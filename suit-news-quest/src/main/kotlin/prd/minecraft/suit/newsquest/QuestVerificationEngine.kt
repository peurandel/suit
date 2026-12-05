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
        if (dim.isBlank() || !x.isFinite() || !y.isFinite() || !z.isFinite() || !radius.isFinite() || radius <= 0.0) {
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
        val target = parseCoordinateTarget(rawTarget) ?: return false
        if (playerDimensionId != target.dimensionId) return false
        val dx = playerX - target.x
        val dy = playerY - target.y
        val dz = playerZ - target.z
        return (dx * dx + dy * dy + dz * dz) <= target.radius * target.radius
    }

    fun verifyDeliveryDelta(expectedItemId: String, deliveredItemId: String, quantity: Long): Long =
        if (expectedItemId.equals(deliveredItemId.trim(), ignoreCase = true) && quantity > 0L) quantity else 0L

    fun verifyMiningDelta(expectedBlockId: String, minedBlockId: String, count: Long = 1L): Long =
        if (expectedBlockId.equals(minedBlockId.trim(), ignoreCase = true) && count > 0L) count else 0L
}
