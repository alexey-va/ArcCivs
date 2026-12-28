package ru.arc.civs

import java.util.ArrayDeque
import kotlin.math.abs

/** Local centreline between two bends. The town journal stores no sampled world or pathfinding state. */
data class CivPosadLane(val x: Int, val z: Int, val endX: Int, val endZ: Int) {
    internal fun intersects(a: Int, b: Int, u: Int = a, v: Int = b) =
        minOf(x, endX) <= maxOf(a, u) && maxOf(x, endX) >= minOf(a, u) &&
            minOf(z, endZ) <= maxOf(b, v) && maxOf(z, endZ) >= minOf(b, v)

    internal fun cells(visit: (Int, Int) -> Unit) {
        val dx = endX.compareTo(x)
        val dz = endZ.compareTo(z)
        for (i in 0..abs(x - endX) + abs(z - endZ)) visit(x + i * dx, z + i * dz)
    }
}

/** A street can be shared by any number of orders. Only the terrain-graded, paid route is authoritative. */
internal class CivsPosadStreets(lanes: List<CivPosadLane>) {
    private val cross = CivsTownStreets.CROSS
    private val root = civsTerrainKey(0, cross)
    val cells = buildSet {
        lanes.forEach { lane -> lane.cells { x, z -> add(civsTerrainKey(x, z)) } }
    }
    private val neighbours = longArrayOf(1L shl 32, -(1L shl 32), 1L, -1L)
    // Packed signed z cannot be incremented across zero by adding to a long.
    private fun next(p: Long, step: Long): Long = if (abs(step) == 1L)
        civsTerrainKey((p shr 32).toInt(), p.toInt() + step.toInt()) else p + step

    fun junctions(visit: (Int, Int) -> Unit) {
        for (p in cells) if (neighbours.count { next(p, it) in cells } >= 3)
            visit((p shr 32).toInt(), p.toInt())
    }

    private fun tree(reverse: Boolean): Map<Long, Long> {
        val steps = if (reverse) neighbours.reversedArray() else neighbours
        val parent = HashMap<Long, Long>(cells.size * 2)
        val queue = ArrayDeque<Long>()
        parent[root] = root
        queue.add(root)
        while (queue.isNotEmpty()) {
            val p = queue.removeFirst()
            for (step in steps) {
                val n = next(p, step)
                if (n in cells && parent.putIfAbsent(n, p) == null) queue.add(n)
            }
        }
        return parent
    }
    private val first by lazy(LazyThreadSafetyMode.NONE) { tree(false) }
    private val second by lazy(LazyThreadSafetyMode.NONE) { tree(true) }

    fun walks(d: CivsGridStreets.Door, point: (Int, Int) -> CivPosition): Sequence<List<CivPosition>> = sequence {
        // Industries outside the wall may have a projecting work field in front of their entrance.
        var x = d.u
        var z = d.v
        if (d.x == x && d.z == z) {
            for (i in 0..32) {
                if (civsTerrainKey(x, z) in cells) break
                if (d.alongX) x -= x.compareTo(0) else z -= z.compareTo(cross)
            }
        }
        val goal = civsTerrainKey(x, z)
        if (goal !in cells || d.x != x && d.z != z) return@sequence
        var previous: List<CivPosition>? = null
        for (alternative in 0..1) {
            val parent = if (alternative == 0) first else second
            if (goal !in parent) return@sequence
            val result = ArrayList<CivPosition>()
            var at = goal
            while (at != root) {
                result.add(point((at shr 32).toInt(), at.toInt()))
                at = parent.getValue(at)
            }
            for (i in cross downTo 0) result.add(point(0, i))
            result.reverse()
            val dx = d.x.compareTo(x)
            val dz = d.z.compareTo(z)
            for (i in 1..abs(d.x - x) + abs(d.z - z)) result += point(x + i * dx, z + i * dz)
            if (result.size <= CivsAutonomousTerraform.MAXIMUM_ROUTE_LENGTH && result != previous) yield(result)
            previous = result
        }
    }
}

/** Validate the journal by intersecting at most 40 segments, without expanding road cells on every read. */
internal fun CivTownGrid.validateStreets(lanes: List<CivPosadLane>) {
    fun street(u: Int, v: Int) = lanes.any { it.intersects(u, v) }
    val cross = CivsTownStreets.CROSS
    require(street(0, cross) && street(x.first(), cross) && street(x.last(), cross) &&
        street(x.first(), z[1]) && street(x.last(), z[1]) && street(CivsGridStreets.northGate(this), z.first()) &&
        street(x[1], z.last()) && street(x[2], z.last()))
    require(connectedStreets(lanes))
    for (link in links) require(street(link.viaX, link.viaZ))
    for (park in parks) {
        val width = if (park.turn % 2 == 0) park.maxX - park.minX + 1 else park.maxZ - park.minZ + 1
        val door = CivsGridStreets.frontage(this, park, width / 2)
        require(street(door.u, door.v))
    }
}

internal fun connectedStreets(lanes: List<CivPosadLane>): Boolean {
    val connected = BooleanArray(lanes.size)
    val queue = IntArray(lanes.size)
    connected[0] = true
    var head = 0
    var tail = 1
    while (head < tail) {
        val lane = lanes[queue[head++]]
        for (i in lanes.indices) if (!connected[i] && lanes[i].intersects(lane.x, lane.z, lane.endX, lane.endZ)) {
            connected[i] = true
            queue[tail++] = i
        }
    }
    return tail == lanes.size
}
