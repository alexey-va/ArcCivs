package ru.arc.civs

import org.bukkit.World
import kotlin.math.abs

/** Loaded-only readback of a short source route; no chunk loads, door opening or terrain writes. */
internal class CivsControlRouteProof(points: List<CivPosition>) {
    // Validate the detached geometry once. Native support is still checked as we walk it.
    private val route = if (points.size in 2..64 && (1 until points.size).all { i ->
            val a = points[i - 1]
            val b = points[i]
            abs(a.x.toLong() - b.x) + abs(a.z.toLong() - b.z) == 1L && abs(a.y.toLong() - b.y) <= 1L
        }) points.toList() else emptyList()
    private var index = 0
    private var previous: CitizenPoint? = null

    /** null yields to the next maintenance pulse. One native step sweep is indivisible. */
    fun advance(world: World): Boolean? {
        if (route.isEmpty()) return false
        val deadline = System.nanoTime() + 2_000_000L
        var checked = 0
        while (index < route.size && checked++ < 8) {
            val point = route[index]
            val next = standing(world, point, true, previous, allowLower = index > 0 && index < route.lastIndex) ?: return false
            previous = next
            index++
            if (System.nanoTime() >= deadline) break
        }
        return if (index == route.size) true else null
    }

    companion object {
        fun standing(world: World, point: CivPosition, allowDoors: Boolean = false,
            previous: CitizenPoint? = null): CitizenPoint? = standing(world, point, allowDoors, previous, false)

        private fun standing(world: World, point: CivPosition, allowDoors: Boolean,
            previous: CitizenPoint?, allowLower: Boolean): CitizenPoint? {
            if (point.y <= world.minHeight || point.y >= world.maxHeight - 1 ||
                !world.isChunkLoaded(point.x shr 4, point.z shr 4)) return null
            fun standOn(supports: IntRange): CitizenPoint? {
                val heights = ArrayList<Double>(2)
                for (y in supports) {
                    val block = world.getBlockAt(point.x, y, point.z)
                    if (block.isLiquid || block.type in CITIZEN_LEISURE_HAZARDS || citizenRouteOpenable(block.blockData) != null)
                        continue
                    for (box in block.collisionShape.boundingBoxes) {
                        if (box.maxY <= 0 || .5 !in box.minX..box.maxX || .5 !in box.minZ..box.maxZ) continue
                        val height = y + box.maxY
                        if ((abs(height - point.y) <= 1.0 ||
                                y == point.y - 2 && citizenStepHeightAllowed(height, point.y.toDouble())) &&
                            height !in heights) heights.add(height)
                    }
                }
                if (heights.size > 1) heights.sortBy { abs(it - point.y) }
                for (height in heights) {
                    val at = CitizenPoint(point.x + .5, height, point.z + .5)
                    if (citizenPacketSupported(world, at) &&
                        citizenPacketBodyClear(world, at, allowDoors) && citizenPacketCampfireClear(world, at) &&
                        previous?.let { citizenPacketStepClear(world, it, at, allowDoors) } != false) return at
                }
                return null
            }
            // A porch can rise one cell later than the authored walk. Only on a missed
            // intermediate step check one support lower, including a recessed dirt path.
            standOn(point.y - 1..point.y)?.let { return it }
            val below = point.y - 2
            return if (allowLower && below >= world.minHeight) standOn(below..below) else null
        }
    }
}
