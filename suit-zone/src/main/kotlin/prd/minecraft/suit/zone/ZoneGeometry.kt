package prd.minecraft.suit.zone

import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class Point2D(val x: Double, val z: Double) {
    init {
        require(x.isFinite() && z.isFinite()) { "Polygon vertex coordinates must be finite" }
        require(
            kotlin.math.abs(x) <= ZoneBounds.MAX_WORLD_COORD &&
                kotlin.math.abs(z) <= ZoneBounds.MAX_WORLD_COORD
        ) { "Polygon vertex coordinates must stay within ±${ZoneBounds.MAX_WORLD_COORD.toLong()}" }
    }
}

data class Point3D(val x: Double, val y: Double, val z: Double)

/**
 * Spatial geometry abstraction for `:zone-protection` (`ADR-014` §4.1, `ADR-016`).
 * Supports exact point membership, 3D containment (parent >= child subzone), sibling overlap checks,
 * chunk hash footprint enumeration (`INV-ZONE-003`), and wireframe particle sampling for `/zone view`.
 */
sealed class ZoneBounds {
    abstract val shapeType: ZoneShapeType
    abstract val minBlockX: Int
    abstract val minBlockY: Int
    abstract val minBlockZ: Int
    abstract val maxBlockX: Int
    abstract val maxBlockY: Int
    abstract val maxBlockZ: Int

    abstract fun contains(x: Double, y: Double, z: Double): Boolean

    fun containsBlock(bx: Int, by: Int, bz: Int): Boolean =
        contains(bx + 0.5, by + 0.5, bz + 0.5)

    /**
     * Zero-allocation inline enumeration of packed `(chunkX, chunkZ)` keys overlapped by this zone (`OPT-02`).
     */
    inline fun forEachChunkKey(action: (Long) -> Unit) {
        if (this is Dimension) return
        val minCx = Math.floorDiv(minBlockX, 16)
        val maxCx = Math.floorDiv(maxBlockX, 16)
        val minCz = Math.floorDiv(minBlockZ, 16)
        val maxCz = Math.floorDiv(maxBlockZ, 16)
        for (cx in minCx..maxCx) {
            for (cz in minCz..maxCz) {
                if (intersectsChunk(cx, cz)) {
                    action(packChunkKey(cx, cz))
                }
            }
        }
    }

    /**
     * Enumerates packed `(chunkX, chunkZ)` keys overlapped by this zone.
     * Returns empty for [Dimension] since dimension-wide zones are indexed per-dimension directly.
     */
    fun chunkKeys(): Sequence<Long> {
        if (this is Dimension) return emptySequence()
        val minCx = Math.floorDiv(minBlockX, 16)
        val maxCx = Math.floorDiv(maxBlockX, 16)
        val minCz = Math.floorDiv(minBlockZ, 16)
        val maxCz = Math.floorDiv(maxBlockZ, 16)
        return sequence {
            for (cx in minCx..maxCx) {
                for (cz in minCz..maxCz) {
                    if (intersectsChunk(cx, cz)) {
                        yield(packChunkKey(cx, cz))
                    }
                }
            }
        }
    }

    open fun intersectsChunk(chunkX: Int, chunkZ: Int): Boolean {
        val cMinX = chunkX * 16
        val cMaxX = cMinX + 15
        val cMinZ = chunkZ * 16
        val cMaxZ = cMinZ + 15
        return !(cMaxX < minBlockX || cMinX > maxBlockX || cMaxZ < minBlockZ || cMinZ > maxBlockZ)
    }

    fun spanX(): Long = if (this is Dimension) 0L else (maxBlockX.toLong() - minBlockX.toLong() + 1L).coerceAtLeast(0L)
    fun spanY(): Long = if (this is Dimension) 0L else (maxBlockY.toLong() - minBlockY.toLong() + 1L).coerceAtLeast(0L)
    fun spanZ(): Long = if (this is Dimension) 0L else (maxBlockZ.toLong() - minBlockZ.toLong() + 1L).coerceAtLeast(0L)

    /**
     * Fast upper-bound chunk count (axis-aligned bounding chunk grid) used for DoS/size caps before indexing.
     */
    fun boundingChunkCount(): Long {
        if (this is Dimension) return 0L
        val cxCount = (Math.floorDiv(maxBlockX, 16).toLong() - Math.floorDiv(minBlockX, 16).toLong() + 1L).coerceAtLeast(0L)
        val czCount = (Math.floorDiv(maxBlockZ, 16).toLong() - Math.floorDiv(minBlockZ, 16).toLong() + 1L).coerceAtLeast(0L)
        if (cxCount == 0L || czCount == 0L) return 0L
        return if (cxCount > Long.MAX_VALUE / czCount) Long.MAX_VALUE else cxCount * czCount
    }

    /**
     * Exact/conservative check that `this` completely encloses [child] (`INV-ZONE-005`).
     */
    fun fullyContains(child: ZoneBounds): Boolean {
        if (this is Dimension) return true
        if (child is Dimension) return false
        if (child.minBlockY < minBlockY || child.maxBlockY > maxBlockY) return false

        return when (child) {
            is Aabb3D -> when (this) {
                is Aabb3D -> child.minX >= minX && child.maxX <= maxX && child.minZ >= minZ && child.maxZ <= maxZ
                is CylinderY -> {
                    // All 4 outer corners of block-inclusive AABB must lie inside cylinder
                    val corners = listOf(
                        child.minX.toDouble() to child.minZ.toDouble(),
                        (child.maxX + 1.0) to child.minZ.toDouble(),
                        child.minX.toDouble() to (child.maxZ + 1.0),
                        (child.maxX + 1.0) to (child.maxZ + 1.0)
                    )
                    corners.all { (cx, cz) -> containsHorizontal(cx, cz) }
                }
                is Polygon2DWithY -> {
                    // All 4 corners + center must be inside AND no polygon edge may cut strictly through the AABB interior
                    val minXd = child.minX.toDouble()
                    val minZd = child.minZ.toDouble()
                    val maxXd = child.maxX + 1.0
                    val maxZd = child.maxZ + 1.0
                    val samplePoints = listOf(
                        Point2D(minXd, minZd),
                        Point2D(maxXd, minZd),
                        Point2D(minXd, maxZd),
                        Point2D(maxXd, maxZd),
                        Point2D((minXd + maxXd) * 0.5, (minZd + maxZd) * 0.5)
                    )
                    samplePoints.all { containsHorizontal(it.x, it.z) } && !polygonEdgesIntersectRectInterior(
                        vertices,
                        minXd,
                        minZd,
                        maxXd,
                        maxZd
                    )
                }
                is Dimension -> true
            }
            is CylinderY -> when (this) {
                is Aabb3D -> {
                    (child.centerX - child.radius) >= minX &&
                        (child.centerX + child.radius) <= (maxX + 1.0) &&
                        (child.centerZ - child.radius) >= minZ &&
                        (child.centerZ + child.radius) <= (maxZ + 1.0)
                }
                is CylinderY -> {
                    val dist = hypot2(child.centerX - centerX, child.centerZ - centerZ)
                    dist + child.radius <= radius + 1e-6
                }
                is Polygon2DWithY -> {
                    // M-14: Exact circle-in-polygon check — center must be inside AND distance from center
                    // to every parent polygon edge must be >= child.radius (catches concave notches between sample angles).
                    if (!containsHorizontal(child.centerX, child.centerZ)) {
                        false
                    } else {
                        val minDistSq = (child.radius - 1e-6).coerceAtLeast(0.0).let { it * it }
                        vertices.indices.all { i ->
                            val a = vertices[i]
                            val b = vertices[(i + 1) % vertices.size]
                            pointToSegmentDistSq(child.centerX, child.centerZ, a.x, a.z, b.x, b.z) >= minDistSq
                        }
                    }
                }
                is Dimension -> true
            }
            is Polygon2DWithY -> when (this) {
                is Aabb3D -> child.vertices.all { v -> v.x >= minX && v.x <= (maxX + 1.0) && v.z >= minZ && v.z <= (maxZ + 1.0) }
                is CylinderY -> child.vertices.all { v -> containsHorizontal(v.x, v.z) }
                is Polygon2DWithY -> {
                    // M-14 + AUD-50: Concave polygon containment requires:
                    // 1) All child vertices inside/on parent
                    // 2) All child edge midpoints inside/on parent (catches chords bridging a concave notch)
                    // 3) No child edge properly crosses any parent edge
                    // 4) No parent vertex or parent edge midpoint lies strictly inside child (catches concave notch / collinear chord)
                    val allVerticesInside = child.vertices.all { v -> containsHorizontal(v.x, v.z) }
                    val allMidpointsInside = allVerticesInside && child.vertices.indices.all { i ->
                        val a = child.vertices[i]
                        val b = child.vertices[(i + 1) % child.vertices.size]
                        containsHorizontal((a.x + b.x) * 0.5, (a.z + b.z) * 0.5)
                    }
                    allMidpointsInside &&
                        !polygonsEdgesProperlyCross(vertices, child.vertices) &&
                        vertices.none { pv -> child.containsHorizontalStrictlyInside(pv.x, pv.z) } &&
                        vertices.indices.none { i ->
                            val a = vertices[i]
                            val b = vertices[(i + 1) % vertices.size]
                            child.containsHorizontalStrictlyInside((a.x + b.x) * 0.5, (a.z + b.z) * 0.5)
                        }
                }
                is Dimension -> true
            }
            is Dimension -> false
        }
    }

    /**
     * Checks whether two bounded zones overlap in 3D space (used to forbid overlapping sibling subzones, `INV-ZONE-005`).
     */
    fun overlaps(other: ZoneBounds): Boolean {
        if (this is Dimension || other is Dimension) return true
        if (maxBlockY < other.minBlockY || other.maxBlockY < minBlockY) return false
        if (maxBlockX < other.minBlockX || other.maxBlockX < minBlockX) return false
        if (maxBlockZ < other.minBlockZ || other.maxBlockZ < minBlockZ) return false

        if (this is Aabb3D && other is Aabb3D) return true
        if (this is CylinderY && other is CylinderY) {
            val dist = hypot2(centerX - other.centerX, centerZ - other.centerZ)
            return dist <= (radius + other.radius)
        }
        if (this is Aabb3D && other is CylinderY) return rectOverlapsCircle(this, other)
        if (this is CylinderY && other is Aabb3D) return rectOverlapsCircle(other, this)
        if (this is Polygon2DWithY && other is Aabb3D) return polygonOverlapsRect(this, other)
        if (this is Aabb3D && other is Polygon2DWithY) return polygonOverlapsRect(other, this)
        if (this is Polygon2DWithY && other is CylinderY) return polygonOverlapsCircle(this, other)
        if (this is CylinderY && other is Polygon2DWithY) return polygonOverlapsCircle(other, this)

        if (this is Polygon2DWithY && other is Polygon2DWithY) {
            if (vertices.any { other.containsHorizontal(it.x, it.z) }) return true
            if (other.vertices.any { containsHorizontal(it.x, it.z) }) return true
            return polygonsEdgesIntersect(vertices, other.vertices)
        }
        return true
    }

    /**
     * Generates outline wireframe sample coordinates for `/zone view` particle visualization (`ADR-016`).
     */
    abstract fun sampleWireframePoints(viewerY: Double, maxPoints: Int = 240): List<Point3D>

    data object Dimension : ZoneBounds() {
        override val shapeType: ZoneShapeType = ZoneShapeType.DIMENSION
        override val minBlockX: Int = Int.MIN_VALUE
        override val minBlockY: Int = -2048
        override val minBlockZ: Int = Int.MIN_VALUE
        override val maxBlockX: Int = Int.MAX_VALUE
        override val maxBlockY: Int = 2048
        override val maxBlockZ: Int = Int.MAX_VALUE

        override fun contains(x: Double, y: Double, z: Double): Boolean = true
        override fun sampleWireframePoints(viewerY: Double, maxPoints: Int): List<Point3D> = emptyList()
    }

    data class Aabb3D(
        val minX: Int,
        val minY: Int,
        val minZ: Int,
        val maxX: Int,
        val maxY: Int,
        val maxZ: Int
    ) : ZoneBounds() {
        init {
            require(minX <= maxX && minY <= maxY && minZ <= maxZ) {
                "Aabb3D requires min <= max on all axes: ($minX,$minY,$minZ)..($maxX,$maxY,$maxZ)"
            }
        }

        override val shapeType: ZoneShapeType = ZoneShapeType.AABB_3D
        override val minBlockX: Int = minX
        override val minBlockY: Int = minY
        override val minBlockZ: Int = minZ
        override val maxBlockX: Int = maxX
        override val maxBlockY: Int = maxY
        override val maxBlockZ: Int = maxZ

        // M-14: Half-open [min, max + 1.0) matches Minecraft block space & chunkKeys() floorDiv(max, 16)
        // and prevents adjacent subzones [0..10] and [11..20] from overlapping at x = 11.0.
        override fun contains(x: Double, y: Double, z: Double): Boolean =
            x >= minX && x < (maxX + 1.0) &&
                y >= minY && y < (maxY + 1.0) &&
                z >= minZ && z < (maxZ + 1.0)

        override fun sampleWireframePoints(viewerY: Double, maxPoints: Int): List<Point3D> {
            val x0 = minX.toDouble()
            val x1 = maxX + 1.0
            val y0 = minY.toDouble()
            val y1 = maxY + 1.0
            val z0 = minZ.toDouble()
            val z1 = maxZ + 1.0
            val ringY = viewerY.coerceIn(y0, y1)
            val points = ArrayList<Point3D>(maxPoints)
            val edges = listOf(
                Point3D(x0, y0, z0) to Point3D(x1, y0, z0),
                Point3D(x1, y0, z0) to Point3D(x1, y0, z1),
                Point3D(x1, y0, z1) to Point3D(x0, y0, z1),
                Point3D(x0, y0, z1) to Point3D(x0, y0, z0),
                Point3D(x0, y1, z0) to Point3D(x1, y1, z0),
                Point3D(x1, y1, z0) to Point3D(x1, y1, z1),
                Point3D(x1, y1, z1) to Point3D(x0, y1, z1),
                Point3D(x0, y1, z1) to Point3D(x0, y1, z0),
                Point3D(x0, ringY, z0) to Point3D(x1, ringY, z0),
                Point3D(x1, ringY, z0) to Point3D(x1, ringY, z1),
                Point3D(x1, ringY, z1) to Point3D(x0, ringY, z1),
                Point3D(x0, ringY, z1) to Point3D(x0, ringY, z0),
                Point3D(x0, y0, z0) to Point3D(x0, y1, z0),
                Point3D(x1, y0, z0) to Point3D(x1, y1, z0),
                Point3D(x1, y0, z1) to Point3D(x1, y1, z1),
                Point3D(x0, y0, z1) to Point3D(x0, y1, z1)
            )
            val perEdge = max(2, maxPoints / edges.size)
            for ((a, b) in edges) {
                sampleSegment(a, b, perEdge, points, maxPoints)
            }
            return points
        }
    }

    data class CylinderY(
        val centerX: Double,
        val centerZ: Double,
        val radius: Double,
        val minY: Int = -2048,
        val maxY: Int = 2048
    ) : ZoneBounds() {
        val radiusSquared: Double = radius * radius

        init {
            require(centerX.isFinite() && centerZ.isFinite()) { "Cylinder center must be finite" }
            require(
                kotlin.math.abs(centerX) <= MAX_WORLD_COORD && kotlin.math.abs(centerZ) <= MAX_WORLD_COORD
            ) { "Cylinder center must stay within ±${MAX_WORLD_COORD.toLong()}" }
            require(radius > 0.0 && radius.isFinite() && radius <= MAX_WORLD_COORD && radiusSquared.isFinite()) {
                "Cylinder radius must be positive finite and <= ${MAX_WORLD_COORD.toLong()}"
            }
            require(minY <= maxY) { "Cylinder requires minY <= maxY" }
        }

        override val shapeType: ZoneShapeType = ZoneShapeType.CYLINDER_Y
        override val minBlockX: Int = floor(centerX - radius).toInt()
        override val minBlockY: Int = minY
        override val minBlockZ: Int = floor(centerZ - radius).toInt()
        override val maxBlockX: Int = ceil(centerX + radius).toInt()
        override val maxBlockY: Int = maxY
        override val maxBlockZ: Int = ceil(centerZ + radius).toInt()

        fun containsHorizontal(x: Double, z: Double): Boolean {
            val dx = x - centerX
            val dz = z - centerZ
            return (dx * dx + dz * dz) <= radiusSquared
        }

        override fun contains(x: Double, y: Double, z: Double): Boolean =
            y >= minY && y < (maxY + 1.0) && containsHorizontal(x, z)

        override fun intersectsChunk(chunkX: Int, chunkZ: Int): Boolean {
            val cMinX = chunkX * 16.0
            val cMaxX = cMinX + 16.0
            val cMinZ = chunkZ * 16.0
            val cMaxZ = cMinZ + 16.0
            val closestX = centerX.coerceIn(cMinX, cMaxX)
            val closestZ = centerZ.coerceIn(cMinZ, cMaxZ)
            return containsHorizontal(closestX, closestZ)
        }

        override fun sampleWireframePoints(viewerY: Double, maxPoints: Int): List<Point3D> {
            val y = viewerY.coerceIn(minY.toDouble(), maxY + 1.0)
            val count = max(16, min(maxPoints / 2, (2.0 * Math.PI * radius / 1.5).toInt().coerceAtLeast(16)))
            val points = ArrayList<Point3D>(count * 2)
            for (i in 0 until count) {
                val angle = (2.0 * Math.PI * i) / count
                val px = centerX + radius * cos(angle)
                val pz = centerZ + radius * sin(angle)
                points.add(Point3D(px, y, pz))
                points.add(Point3D(px, (y + 2.0).coerceAtMost(maxY + 1.0), pz))
            }
            return points
        }
    }

    data class Polygon2DWithY(
        val vertices: List<Point2D>,
        val minY: Int,
        val maxY: Int
    ) : ZoneBounds() {
        init {
            require(vertices.size >= 3) { "Polygon2DWithY requires at least 3 vertices" }
            require(minY <= maxY) { "Polygon2DWithY requires minY <= maxY" }
            for (v in vertices) {
                require(v.x.isFinite() && v.z.isFinite()) { "Polygon2DWithY vertices must be finite" }
                require(kotlin.math.abs(v.x) <= MAX_WORLD_COORD && kotlin.math.abs(v.z) <= MAX_WORLD_COORD) {
                    "Polygon2DWithY vertices must stay within ±${MAX_WORLD_COORD.toLong()}"
                }
            }
            var signedArea2 = 0.0
            val n = vertices.size
            for (i in 0 until n) {
                val a = vertices[i]
                val b = vertices[(i + 1) % n]
                signedArea2 += a.x * b.z - b.x * a.z
            }
            require(kotlin.math.abs(signedArea2) > 1e-6) {
                "Polygon2DWithY must have non-zero area (vertices cannot be collinear or degenerate)"
            }
            for (i in 0 until n) {
                val a1 = vertices[i]
                val a2 = vertices[(i + 1) % n]
                for (j in i + 2 until n) {
                    if (i == 0 && j == n - 1) continue
                    val b1 = vertices[j]
                    val b2 = vertices[(j + 1) % n]
                    require(!segmentsIntersect(a1, a2, b1, b2)) {
                        "Polygon2DWithY must be a simple polygon without self-intersecting edges"
                    }
                }
            }
        }

        override val shapeType: ZoneShapeType = ZoneShapeType.POLYGON_2D_WITH_Y
        override val minBlockX: Int = floor(vertices.minOf { it.x }).toInt()
        override val minBlockY: Int = minY
        override val minBlockZ: Int = floor(vertices.minOf { it.z }).toInt()
        override val maxBlockX: Int = ceil(vertices.maxOf { it.x }).toInt()
        override val maxBlockY: Int = maxY
        override val maxBlockZ: Int = ceil(vertices.maxOf { it.z }).toInt()

        fun containsHorizontal(x: Double, z: Double): Boolean {
            var inside = false
            val n = vertices.size
            var j = n - 1
            for (i in 0 until n) {
                val vi = vertices[i]
                val vj = vertices[j]
                if (pointOnSegment(x, z, vj.x, vj.z, vi.x, vi.z)) {
                    return true
                }
                val intersects = ((vi.z > z) != (vj.z > z)) &&
                    (x < (vj.x - vi.x) * (z - vi.z) / (vj.z - vi.z) + vi.x)
                if (intersects) inside = !inside
                j = i
            }
            return inside
        }

        internal fun containsHorizontalStrictlyInside(x: Double, z: Double): Boolean {
            var inside = false
            val n = vertices.size
            var j = n - 1
            for (i in 0 until n) {
                val vi = vertices[i]
                val vj = vertices[j]
                if (pointOnSegment(x, z, vj.x, vj.z, vi.x, vi.z)) {
                    return false
                }
                val intersects = ((vi.z > z) != (vj.z > z)) &&
                    (x < (vj.x - vi.x) * (z - vi.z) / (vj.z - vi.z) + vi.x)
                if (intersects) inside = !inside
                j = i
            }
            return inside
        }

        override fun contains(x: Double, y: Double, z: Double): Boolean =
            y >= minY && y < (maxY + 1.0) && containsHorizontal(x, z)

        fun toJson(): String =
            vertices.joinToString(prefix = "[", postfix = "]") { "[${it.x},${it.z}]" }

        override fun sampleWireframePoints(viewerY: Double, maxPoints: Int): List<Point3D> {
            val y = viewerY.coerceIn(minY.toDouble(), maxY + 1.0)
            val points = ArrayList<Point3D>(maxPoints)
            val perEdge = max(2, maxPoints / (vertices.size * 2))
            for (i in vertices.indices) {
                val a = vertices[i]
                val b = vertices[(i + 1) % vertices.size]
                sampleSegment(Point3D(a.x, y, a.z), Point3D(b.x, y, b.z), perEdge, points, maxPoints)
                sampleSegment(
                    Point3D(a.x, (y + 2.0).coerceAtMost(maxY + 1.0), a.z),
                    Point3D(b.x, (y + 2.0).coerceAtMost(maxY + 1.0), b.z),
                    perEdge,
                    points,
                    maxPoints
                )
            }
            return points
        }

        companion object {
            // M-09: Support JVM Double scientific notation (e.g., 1.0E7, 1.0E-4) and validate full array structure.
            private const val NUM_PATTERN = "-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?"
            private val PAIR_REGEX = Regex("\\[\\s*($NUM_PATTERN)\\s*,\\s*($NUM_PATTERN)\\s*]")
            private val FULL_ARRAY_REGEX = Regex(
                "^\\s*\\[\\s*(?:\\[\\s*$NUM_PATTERN\\s*,\\s*$NUM_PATTERN\\s*]\\s*(?:,\\s*\\[\\s*$NUM_PATTERN\\s*,\\s*$NUM_PATTERN\\s*]\\s*){2,})]\\s*$"
            )

            fun parseJson(json: String, minY: Int, maxY: Int): Polygon2DWithY {
                require(FULL_ARRAY_REGEX.matches(json)) {
                    "Invalid polygon_points_json: expected JSON array of at least 3 finite [x,z] numeric pairs"
                }
                val pts = PAIR_REGEX.findAll(json).map { m ->
                    Point2D(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())
                }.toList()
                require(pts.size >= 3) { "Invalid polygon_points_json: expected at least 3 [x,z] pairs" }
                return Polygon2DWithY(pts, minY, maxY)
            }
        }
    }

    companion object {
        const val MAX_WORLD_COORD: Double = 30_000_000.0

        fun packChunkKey(chunkX: Int, chunkZ: Int): Long =
            (chunkX.toLong() shl 32) or (chunkZ.toLong() and 0xFFFF_FFFFL)

        fun chunkCoord(blockOrWorldCoord: Double): Int =
            Math.floorDiv(floor(blockOrWorldCoord).toInt(), 16)

        private fun hypot2(dx: Double, dz: Double): Double = sqrt(dx * dx + dz * dz)

        private fun rectOverlapsCircle(rect: Aabb3D, circle: CylinderY): Boolean {
            val closestX = circle.centerX.coerceIn(rect.minX.toDouble(), rect.maxX + 1.0)
            val closestZ = circle.centerZ.coerceIn(rect.minZ.toDouble(), rect.maxZ + 1.0)
            return circle.containsHorizontal(closestX, closestZ)
        }

        private fun polygonOverlapsRect(poly: Polygon2DWithY, rect: Aabb3D): Boolean {
            val minXd = rect.minX.toDouble()
            val minZd = rect.minZ.toDouble()
            val maxXd = rect.maxX + 1.0
            val maxZd = rect.maxZ + 1.0
            for (v in poly.vertices) {
                if (v.x >= minXd && v.x <= maxXd && v.z >= minZd && v.z <= maxZd) return true
            }
            if (poly.containsHorizontal(minXd, minZd) ||
                poly.containsHorizontal(maxXd, minZd) ||
                poly.containsHorizontal(minXd, maxZd) ||
                poly.containsHorizontal(maxXd, maxZd)
            ) {
                return true
            }
            return polygonEdgesIntersectRectInterior(poly.vertices, minXd, minZd, maxXd, maxZd)
        }

        private fun polygonOverlapsCircle(poly: Polygon2DWithY, circle: CylinderY): Boolean {
            if (poly.containsHorizontal(circle.centerX, circle.centerZ)) return true
            val verts = poly.vertices
            val rSq = circle.radiusSquared + 1e-9
            for (i in verts.indices) {
                val a = verts[i]
                val b = verts[(i + 1) % verts.size]
                if (pointToSegmentDistSq(circle.centerX, circle.centerZ, a.x, a.z, b.x, b.z) <= rSq) {
                    return true
                }
            }
            return false
        }

        private fun pointOnSegment(px: Double, pz: Double, ax: Double, az: Double, bx: Double, bz: Double): Boolean {
            val cross = (pz - az) * (bx - ax) - (px - ax) * (bz - az)
            if (kotlin.math.abs(cross) > 1e-7) return false
            val dot = (px - ax) * (bx - ax) + (pz - az) * (bz - az)
            if (dot < -1e-7) return false
            val lenSq = (bx - ax) * (bx - ax) + (bz - az) * (bz - az)
            return dot <= lenSq + 1e-7
        }

        private fun pointToSegmentDistSq(px: Double, pz: Double, ax: Double, az: Double, bx: Double, bz: Double): Double {
            val abx = bx - ax
            val abz = bz - az
            val lenSq = abx * abx + abz * abz
            if (lenSq <= 1e-12) {
                val dx = px - ax
                val dz = pz - az
                return dx * dx + dz * dz
            }
            val t = (((px - ax) * abx + (pz - az) * abz) / lenSq).coerceIn(0.0, 1.0)
            val cx = ax + abx * t
            val cz = az + abz * t
            val dx = px - cx
            val dz = pz - cz
            return dx * dx + dz * dz
        }

        private fun segmentsProperlyCross(a1: Point2D, a2: Point2D, b1: Point2D, b2: Point2D): Boolean {
            fun orient(p: Point2D, q: Point2D, r: Point2D): Double =
                (q.x - p.x) * (r.z - p.z) - (q.z - p.z) * (r.x - p.x)

            val eps = 1e-7
            val o1 = orient(a1, a2, b1)
            val o2 = orient(a1, a2, b2)
            val o3 = orient(b1, b2, a1)
            val o4 = orient(b1, b2, a2)
            return ((o1 > eps && o2 < -eps) || (o1 < -eps && o2 > eps)) &&
                ((o3 > eps && o4 < -eps) || (o3 < -eps && o4 > eps))
        }

        private fun polygonsEdgesProperlyCross(a: List<Point2D>, b: List<Point2D>): Boolean {
            for (i in a.indices) {
                val a1 = a[i]
                val a2 = a[(i + 1) % a.size]
                for (j in b.indices) {
                    val b1 = b[j]
                    val b2 = b[(j + 1) % b.size]
                    if (segmentsProperlyCross(a1, a2, b1, b2)) return true
                }
            }
            return false
        }

        private fun segmentsIntersect(a1: Point2D, a2: Point2D, b1: Point2D, b2: Point2D): Boolean {
            fun orient(p: Point2D, q: Point2D, r: Point2D): Double =
                (q.x - p.x) * (r.z - p.z) - (q.z - p.z) * (r.x - p.x)

            val o1 = orient(a1, a2, b1)
            val o2 = orient(a1, a2, b2)
            val o3 = orient(b1, b2, a1)
            val o4 = orient(b1, b2, a2)
            if ((o1 > 0 && o2 < 0 || o1 < 0 && o2 > 0) && (o3 > 0 && o4 < 0 || o3 < 0 && o4 > 0)) {
                return true
            }
            return pointOnSegment(b1.x, b1.z, a1.x, a1.z, a2.x, a2.z) ||
                pointOnSegment(b2.x, b2.z, a1.x, a1.z, a2.x, a2.z) ||
                pointOnSegment(a1.x, a1.z, b1.x, b1.z, b2.x, b2.z) ||
                pointOnSegment(a2.x, a2.z, b1.x, b1.z, b2.x, b2.z)
        }

        private fun polygonsEdgesIntersect(a: List<Point2D>, b: List<Point2D>): Boolean {
            for (i in a.indices) {
                val a1 = a[i]
                val a2 = a[(i + 1) % a.size]
                for (j in b.indices) {
                    val b1 = b[j]
                    val b2 = b[(j + 1) % b.size]
                    if (segmentsIntersect(a1, a2, b1, b2)) return true
                }
            }
            return false
        }

        private fun polygonEdgesIntersectRectInterior(
            poly: List<Point2D>,
            minX: Double,
            minZ: Double,
            maxX: Double,
            maxZ: Double
        ): Boolean {
            val eps = 1e-6
            for (i in poly.indices) {
                val a = poly[i]
                val b = poly[(i + 1) % poly.size]
                if (a.x > minX + eps && a.x < maxX - eps && a.z > minZ + eps && a.z < maxZ - eps) {
                    return true
                }
                if (segmentEntersRectInterior(a.x, a.z, b.x, b.z, minX, minZ, maxX, maxZ, eps)) {
                    return true
                }
            }
            return false
        }

        /**
         * Liang-Barsky segment-to-AABB clipping: returns true if any point along the segment (a -> b)
         * passes strictly inside `(minX, maxX) x (minZ, maxZ)`. Coincident boundary edges return false.
         */
        private fun segmentEntersRectInterior(
            x0: Double,
            z0: Double,
            x1: Double,
            z1: Double,
            minX: Double,
            minZ: Double,
            maxX: Double,
            maxZ: Double,
            eps: Double
        ): Boolean {
            val dx = x1 - x0
            val dz = z1 - z0
            var t0 = 0.0
            var t1 = 1.0

            fun clip(p: Double, q: Double): Boolean {
                if (kotlin.math.abs(p) <= 1e-12) {
                    return q >= 0.0
                }
                val r = q / p
                if (p < 0.0) {
                    if (r > t1) return false
                    if (r > t0) t0 = r
                } else {
                    if (r < t0) return false
                    if (r < t1) t1 = r
                }
                return true
            }

            if (!clip(-dx, x0 - minX)) return false
            if (!clip(dx, maxX - x0)) return false
            if (!clip(-dz, z0 - minZ)) return false
            if (!clip(dz, maxZ - z0)) return false
            if (t1 < t0) return false

            val tm = (t0 + t1) * 0.5
            val mx = x0 + dx * tm
            val mz = z0 + dz * tm
            return mx > minX + eps && mx < maxX - eps && mz > minZ + eps && mz < maxZ - eps
        }

        private fun sampleSegment(a: Point3D, b: Point3D, steps: Int, out: MutableList<Point3D>, limit: Int) {
            if (out.size >= limit) return
            val n = max(1, steps)
            for (i in 0..n) {
                if (out.size >= limit) return
                val t = i.toDouble() / n.toDouble()
                out.add(
                    Point3D(
                        a.x + (b.x - a.x) * t,
                        a.y + (b.y - a.y) * t,
                        a.z + (b.z - a.z) * t
                    )
                )
            }
        }
    }
}
