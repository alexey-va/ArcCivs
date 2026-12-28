package ru.arc.civs

import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import kotlin.math.abs

/** Founding only. Follow the town's seven fixed exits clockwise, keeping the lots on the right. */
internal object CivsPosadWall {
    private const val MIN_RUN = 5
    private const val JAMB = 8
    private const val ORDER_LENGTH = 24
    private const val BLOCKED = Int.MAX_VALUE

    fun plan(hall: CivBuilding, grid: CivTownGrid, surface: CivTerrainSurface,
        roads: Set<Long> = emptySet()): List<CivBox>? {
        val frame = CivsTownBlocks(hall, grid).frame(hall.entrance)
        val front = CivsAutonomousGeometry.frontage(hall)
        fun world(x: Int, z: Int) = hall.entrance.copy(x = hall.entrance.x + x * front.z + z * front.x,
            z = hall.entrance.z - x * front.x + z * front.z)
        val reserved = LongOpenHashSet()
        fun reserve(a: CivPosition, b: CivPosition, margin: Int) {
            for (x in minOf(a.x, b.x) - margin..maxOf(a.x, b.x) + margin)
                for (z in minOf(a.z, b.z) - margin..maxOf(a.z, b.z) + margin) reserved.add(civsTerrainKey(x, z))
        }
        reserve(hall.bounds.min, hall.bounds.max, 4)
        reserve(frame.court.min, frame.court.max, 4)
        for (lot in grid.lots + grid.parks) reserve(world(lot.minX, lot.minZ), world(lot.maxX, lot.maxZ), 4)
        fun side(gate: CivSettlementGate) = (gate.side + hall.rotation / 90) % 4
        val gates = frame.gates.sortedWith(compareBy(::side, { when (side(it)) {
            0 -> it.center.x
            1 -> it.center.z
            2 -> -it.center.x
            else -> -it.center.z
        } }))
        for (key in roads) {
            val p = world((key shr 32).toInt(), key.toInt())
            // The gate owns the throat and its jambs. Roads continue outside to farms and workshops.
            if (!frame.core.contains(p.x, p.y, p.z) || gates.any {
                    if (side(it) % 2 == 0) p.x == it.center.x && abs(p.z - it.center.z) <= 3
                    else p.z == it.center.z && abs(p.x - it.center.x) <= 3
                }) continue
            reserve(p, p, 3)
        }
        val walls = mutableListOf<CivBox>()
        for ((i, gate) in gates.withIndex()) {
            val next = gates[(i + 1) % gates.size]
            val arc = Arc(gate.center, next.center, side(gate))
            val line = arc.trace(surface, reserved) ?: return null
            for (j in 1 until line.size) strips(walls, line[j - 1], line[j], j == 1, j == line.lastIndex)
        }
        // Keep at least two thirds of the order budget for streets. The final, surveyed
        // infrastructure pass still checks the exact combined count, approaches and grades.
        return walls.takeIf { it.size + gates.size <= CivsRules.MAX_INFRASTRUCTURE / 3 }
    }

    /** u follows the outgoing tangent, v points into town. A neighbouring side ends at
     * (width, depth), another gate on the same side at (width, 0). */
    private class Arc(val start: CivPosition, end: CivPosition, side: Int) {
        val dx = when (side) { 0 -> 1; 2 -> -1; else -> 0 }
        val dz = when (side) { 1 -> 1; 3 -> -1; else -> 0 }
        val width = (end.x - start.x) * dx + (end.z - start.z) * dz
        val depth = (end.z - start.z) * dx - (end.x - start.x) * dz
        val recess = ((width - 12) / 3).coerceIn(5, 12)
        val cut = minOf(width - JAMB, depth - JAMB, (width + depth) / 3)
        // A broad bevel needs fewer, longer runs than a small recessed bay.
        val bendCost = if (depth == 0) 38 else 78

        fun point(u: Int, v: Int) = start.copy(x = start.x + u * dx - v * dz, z = start.z + u * dz + v * dx)

        // Distance to a bevel, or to a recessed curtain between two gates on the same side.
        fun deviation(u: Int, v: Int): Int {
            if (depth == 0) {
                val side = minOf(u, width - u) - JAMB - 1
                return if (side < 0) v else minOf(side, abs(v - recess))
            }
            val d = width - u + v - cut
            return if (d < 0) -d else minOf(width - u, v, d)
        }

        fun trace(surface: CivTerrainSurface, reserved: LongOpenHashSet): List<CivPosition>? {
            if (width < JAMB || depth < 0 || depth in 1 until JAMB) return null
            val high = if (depth == 0) recess + MIN_RUN else depth
            val stride = high + 1
            val cost = IntArray((width + 1) * stride) { BLOCKED }
            for (u in 0..width) for (v in 0..high) {
                val p = point(u, v)
                // Nothing behind the first plot or road in a column may be cut off outside the wall.
                if (reserved.contains(civsTerrainKey(p.x, p.z))) break
                if (v > 0 && u < JAMB || depth == 0 && u > width - JAMB && v > 0 ||
                    depth > 0 && u < width && v > depth - JAMB) continue
                val at = u * stride + v
                if (u < 3 || width - u + abs(depth - v) < 3) cost[at] = 0
                else {
                    val slope = terrain(surface, p)
                    if (slope != BLOCKED) cost[at] = 1 + 3 * deviation(u, v) + slope
                }
            }
            // Whole straight runs alternate. Each horizontal move strictly increases u, so a
            // single sweep can choose both inward and outward steps without backtracking loops.
            val horizontal = IntArray(cost.size) { BLOCKED }
            val vertical = IntArray(cost.size) { BLOCKED }
            val fromH = IntArray(cost.size)
            val fromV = IntArray(cost.size)
            vertical[0] = 0
            for (u in 0..width) {
                for (v in 0..high) {
                    val at = u * stride + v
                    if (horizontal[at] == BLOCKED) continue
                    for (step in -1..1 step 2) {
                        var price = horizontal[at] + bendCost
                        var to = v + step
                        while (to in 0..high && cost[u * stride + to] != BLOCKED) {
                            val dest = u * stride + to
                            price += cost[dest]
                            if (abs(to - v) >= MIN_RUN && price < vertical[dest]) {
                                vertical[dest] = price
                                fromV[dest] = at
                            }
                            to += step
                        }
                    }
                }
                for (v in 0..high) {
                    val at = u * stride + v
                    if (vertical[at] == BLOCKED) continue
                    var price = vertical[at] + bendCost
                    for (to in u + 1..width) {
                        val dest = to * stride + v
                        if (cost[dest] == BLOCKED) break
                        price += cost[dest]
                        if (to - u >= MIN_RUN && price < horizontal[dest]) {
                            horizontal[dest] = price
                            fromH[dest] = at
                        }
                    }
                }
            }
            var at = width * stride + depth
            var along = depth == 0
            if ((if (along) horizontal else vertical)[at] == BLOCKED) return null
            val result = mutableListOf<CivPosition>()
            while (at != 0) {
                result += point(at / stride, at % stride)
                at = (if (along) fromH else fromV)[at]
                along = !along
            }
            result += start
            return result.asReversed()
        }
    }

    /** Each bend needs the entire three-wide footprint. Check adjacent grades, including
     * the two shoulders, so a steep step cannot hide at a join between orders. */
    private fun terrain(surface: CivTerrainSurface, p: CivPosition): Int {
        var slope = 0
        for (x in p.x - 1..p.x + 1) for (z in p.z - 1..p.z + 1) {
            val cell = surface.at(x, z) ?: return BLOCKED
            if (!cell.loaded || !cell.natural || cell.waterTopY != null || cell.dirtPath ||
                cell.groundY + CivsPosadMasonry.WALL_TOP >= surface.maxHeight) return BLOCKED
            for (h in 0..1) {
                if (h == 0 && x == p.x - 1 || h == 1 && z == p.z - 1) continue
                val neighbour = surface.at(x - 1 + h, z - h) ?: return BLOCKED
                val step = abs(cell.groundY - neighbour.groundY)
                if (step > 1) return BLOCKED
                slope += step
            }
        }
        return slope
    }

    /** The incoming strip owns the full 3x3 bend. wallJoins closes the single missing
     * centreline cell of the next strip. A 3x3 order alone would lose its axis on refit. */
    private fun strips(walls: MutableList<CivBox>, a: CivPosition, b: CivPosition, first: Boolean, last: Boolean) {
        val dx = b.x.compareTo(a.x)
        val dz = b.z.compareTo(a.z)
        val start = if (first) 3 else 2
        val count = abs(b.x - a.x) + abs(b.z - a.z) - start + if (last) -2 else 2
        val parts = (count + ORDER_LENGTH - 1) / ORDER_LENGTH
        for (i in 0 until parts) {
            val low = start + i * count / parts
            val high = start + (i + 1) * count / parts - 1
            walls += CivBox(a.copy(x = a.x + minOf(low * dx, high * dx) - abs(dz),
                z = a.z + minOf(low * dz, high * dz) - abs(dx)),
                a.copy(x = a.x + maxOf(low * dx, high * dx) + abs(dz),
                    z = a.z + maxOf(low * dz, high * dz) + abs(dx)))
        }
    }
}
