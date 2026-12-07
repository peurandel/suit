package prd.minecraft.suit.core.world

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.ClipContext
import net.minecraft.world.level.Level
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.Shapes

/**
 * Unloaded-chunk-safe raycast helper (`INV-THR-001`).
 * Wraps `BlockGetter.traverseBlocks` with `level.isOutsideBuildHeight(pos) || level.isLoaded(pos)`
 * and fails closed at unloaded chunk boundaries (`VOID_AIR`/`EMPTY` outside build height require zero chunk loads).
 */
object LoadedChunkRaycast {
    fun clipLoaded(level: Level, ctx: ClipContext): BlockHitResult =
        clipLoaded(level, ctx) { pos -> level.isOutsideBuildHeight(pos) || level.isLoaded(pos) }

    internal fun clipLoaded(
        getter: BlockGetter,
        ctx: ClipContext,
        isLoaded: (BlockPos) -> Boolean
    ): BlockHitResult =
        BlockGetter.traverseBlocks<BlockHitResult, ClipContext>(
            ctx.from,
            ctx.to,
            ctx,
            { context, pos ->
                if (!getter.isOutsideBuildHeight(pos) && !isLoaded(pos)) {
                    val immutablePos = pos.immutable()
                    Shapes.block().clip(context.from, context.to, immutablePos) ?: BlockHitResult(
                        projectCenterOntoSegment(context.from, context.to, immutablePos),
                        Direction.getApproximateNearest(
                            context.from.x - context.to.x,
                            context.from.y - context.to.y,
                            context.from.z - context.to.z
                        ),
                        immutablePos,
                        true
                    )
                } else {
                    val blockState = getter.getBlockState(pos)
                    val fluidState = getter.getFluidState(pos)
                    val from = context.from
                    val to = context.to
                    val blockShape = context.getBlockShape(blockState, getter, pos)
                    val blockHit = getter.clipWithInteractionOverride(from, to, pos, blockShape, blockState)
                    val fluidShape = context.getFluidShape(fluidState, getter, pos)
                    val fluidHit = fluidShape.clip(from, to, pos)
                    val blockDist = if (blockHit == null) Double.MAX_VALUE else from.distanceToSqr(blockHit.location)
                    val fluidDist = if (fluidHit == null) Double.MAX_VALUE else from.distanceToSqr(fluidHit.location)
                    if (blockDist <= fluidDist) blockHit else fluidHit
                }
            },
            { context -> missResult(context) }
        )

    internal fun projectCenterOntoSegment(from: Vec3, to: Vec3, pos: BlockPos): Vec3 {
        val center = Vec3.atCenterOf(pos)
        val delta = to.subtract(from)
        val lenSq = delta.lengthSqr()
        if (lenSq <= 1e-12) return center
        val t = center.subtract(from).dot(delta).div(lenSq).coerceIn(0.0, 1.0)
        return from.add(delta.scale(t))
    }

    private fun missResult(context: ClipContext): BlockHitResult {
        val delta = context.from.subtract(context.to)
        return BlockHitResult.miss(
            context.to,
            Direction.getApproximateNearest(delta.x, delta.y, delta.z),
            BlockPos.containing(context.to)
        )
    }
}
