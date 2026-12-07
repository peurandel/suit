package prd.minecraft.suit.core.world

import com.google.common.collect.MapMaker
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import java.util.concurrent.ConcurrentMap

/**
 * Lock-free weak-key dimension ID string cache eliminating repeated `ResourceKey.identifier().toString()`
 * allocations across 20 TPS world/combat/exosuit hotpaths without retaining unloaded runtime dimensions.
 */
object DimensionKeyCache {
    private val cache: ConcurrentMap<ResourceKey<Level>, String> =
        MapMaker().weakKeys().makeMap()

    fun dimensionId(level: Level): String = dimensionId(level.dimension())

    fun dimensionId(key: ResourceKey<Level>): String =
        cache[key] ?: cache.computeIfAbsent(key) { it.identifier().toString() }
}
