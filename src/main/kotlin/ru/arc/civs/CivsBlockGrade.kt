package ru.arc.civs

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import kotlin.math.abs

/** Street levels are decided on the detached height field. Every active floor
 * is a hard pin. Future doorways constrain the road before the house exists. */
internal class CivsBlockGrade(private val surface: CivTerrainSurface,
    private val gate: ((List<CivPosition>) -> CivsGateCrossing?)? = null) {
    private val caps = Long2IntOpenHashMap().apply { defaultReturnValue(Int.MAX_VALUE) }

    fun landing(p: CivPosition, ceiling: Int = 4095) {
        val key = civsTerrainKey(p.x, p.z)
        caps.put(key, minOf(ceiling, caps.get(key)))
    }

    // A lower garden may restrict the only straight way to a producer. Once even
    // the highest allowed floor is reachable, no later rise needs the old level.
    // Unknown ground or no such reset in the short window keeps the old court.
    fun canLeaveGarden(start: CivPosition, dx: Int, dz: Int, court: Int): Boolean {
        var highest = court
        val limit = CivsTownStreets.MAX_GRADING
        for (step in 1..(2 + 2 * limit)) {
            val x = start.x + step * dx
            val z = start.z + step * dz
            val col = surface.at(x, z) ?: return false
            if (!col.loaded || !col.natural || col.waterTopY != null || col.dirtPath) return false
            // street() fixes the edges from landing - 1 through landing + 2.
            if ((-2..1).none { caps.containsKey(civsTerrainKey(x + dx * it, z + dz * it)) }) highest++
            if (highest < col.groundY + 1 - limit) return false
            if (highest >= col.groundY + 1 + limit) return true
        }
        return false
    }

    // Landings cover two rows on either side of a junction. Opposite
    // doorways can share that space even when approached from different
    // directions. Prefer an elevation that leaves their street continuous.
    fun fronts(options: List<CivTerraformOption>, standing: Map<Long, CivPosition>, paid: Set<Long>,
        planned: Map<Long, CivPosition>): List<CivTerraformOption> {
        if (options.size < 2) return options
        val first = options.first().building.type
        if (first == BuildingType.DECORATION || first in CivsSettlementLayout.exteriorTypes) return options
        fun compatible(b: CivBuilding): Boolean {
            val front = CivsAutonomousGeometry.frontage(b)
            val u = b.entrance.x + 2 * front.x
            val v = b.entrance.z + 2 * front.z
            for (offset in -8..8) {
                val key = civsTerrainKey(u + offset * front.z, v - offset * front.x)
                val d = abs(offset)
                val landing = caps.containsKey(key)
                val steps = maxOf(0, d - if (landing) 4 else 2)
                val fixed = standing[key]?.y ?: if (key in paid) surface.columns[key]?.groundY?.plus(1)
                    else planned[key]?.y?.plus(1)
                if (fixed != null) {
                    if (abs(b.entrance.y - fixed) > steps) return false
                } else if (landing && d > 0 && b.entrance.y - steps > caps.get(key)) return false
            }
            return true
        }
        val (clear, other) = options.partition { compatible(it.building) }
        return if (clear.isEmpty() || other.isEmpty()) options else clear + other
    }

    fun street(line: List<CivPosition>, target: CivBuilding, court: Int,
        standing: Map<Long, CivPosition>, paid: Set<Long>, planned: Map<Long, CivPosition>): List<CivPosition>? {
        val n = line.size
        val approach = CivsTownStreets.CROSS
        if (n <= approach) return null
        // A grid exterior must actually fit the gate, including both shoulders.
        // Falling back to an ordinary dry street would assign a post to the road.
        val crossing = if (gate != null && target.type in CivsSettlementLayout.exteriorTypes)
            gate(line) ?: return null else null
        val water = crossing?.water(surface)
        val lo = IntArray(n)
        val hi = IntArray(n)
        val ground = IntArray(n)
        val limit = IntArray(n)
        val flats = BooleanArray(n)
        for (i in line.indices) {
            val p = line[i]
            val key = civsTerrainKey(p.x, p.z)
            val column = surface.columns[key] ?: return null
            if (!column.loaded) return null
            ground[i] = column.groundY + 1
            val fixed = standing[key]?.y ?: if (key in paid) ground[i] else planned[key]?.y?.plus(1)
            val required = when {
                i <= approach -> CivsTownStreets.leadY(line.first().y, court, i)
                i >= n - 3 -> target.entrance.y
                else -> null
            }
            if (fixed != null && required != null && fixed != required) return null
            val pin = fixed ?: required
            val tolerance = CivsTownStreets.gradeLimit(i)
            if (key in paid) {
                if (!column.mayRetainFloor(requireNotNull(pin) - 1)) return null
            } else if (key !in standing) {
                if ((column.waterTopY != null || !column.natural) &&
                    !(column.openWater() && crossing?.covers(p.x, p.z) == true)) return null
                if (pin != null && abs(ground[i] - pin) > tolerance) return null
            }
            lo[i] = pin ?: ground[i] - tolerance
            hi[i] = pin ?: ground[i] + tolerance
            if (water != null && crossing.covers(p.x, p.z)) {
                lo[i] = maxOf(lo[i], water + 1)
                if (lo[i] > hi[i]) return null
                if (i > 0 && crossing.covers(line[i - 1].x, line[i - 1].z)) flats[i] = true
            }
            limit[i] = caps.get(key)
            val turn = i in 1 until n - 1 && line[i - 1].x != line[i + 1].x && line[i - 1].z != line[i + 1].z
            if (i >= approach && (limit[i] != Int.MAX_VALUE || turn)) {
                for (j in i - 1..i + 2) if (j in flats.indices) flats[j] = true
            }
        }
        // The last two rows belong to the perpendicular doorway.
        flats[n - 1] = true
        flats[n - 2] = true
        fun rise(i: Int) = if (flats[i]) 0 else 1
        // Propagate fixed grades through every intersection. First honour
        // actual paid floors, then lower unbuilt frontages to avoid podiums.
        for (i in n - 2 downTo 0) lo[i] = maxOf(lo[i], lo[i + 1] - rise(i + 1))
        for (i in 1 until n) lo[i] = maxOf(lo[i], lo[i - 1] - rise(i))
        for (i in n - 1 downTo 0) {
            hi[i] = minOf(hi[i], maxOf(lo[i], limit[i]))
            if (i < n - 1) hi[i] = minOf(hi[i], hi[i + 1] + rise(i + 1))
            if (lo[i] > hi[i]) return null
        }
        val scratch = IntArray(11)
        val result = ArrayList<CivPosition>(n)
        for ((i, p) in line.withIndex()) {
            // Keep the feasible terrain interval separate from the step selected on the last row.
            val low = if (i == 0) lo[i] else maxOf(lo[i], result.last().y - rise(i))
            val high = if (i == 0) hi[i] else minOf(hi[i], result.last().y + rise(i))
            if (low > high) return null
            val y = if (low == high) low else {
                val a = maxOf(0, i - 5)
                val b = minOf(n, i + 6)
                ground.copyInto(scratch, 0, a, b)
                java.util.Arrays.sort(scratch, 0, b - a)
                scratch[(b - a) / 2].coerceIn(low, high)
            }
            result += if (p.y == y) p else p.copy(y = y)
        }
        // On a fresh survey a short rise and fall can be levelled together.
        // Respect every paid pin, approach, frontage and terrain tolerance.
        var start = 1
        while (start < n - 1) {
            val level = result[start - 1].y
            if (result[start].y != level) {
                for (end in start..minOf(start + SHORT_RISE, n - 1)) {
                    if (result[end].y == level) {
                        for (i in start until end) result[i] = result[i].copy(y = level)
                        // An inner landing can expose a shorter return on either side.
                        // Each rewind removes two slopes and can only affect this window.
                        start = maxOf(0, start - SHORT_RISE)
                        break
                    }
                    if (level !in lo[end]..hi[end] || abs(result[end].y - level) > 3) break
                }
            }
            start++
        }
        return result
    }

    private companion object {
        // Room for two opposing flights at the maximum natural grade.
        const val SHORT_RISE = 2 * CivsTownStreets.MAX_GRADING
    }
}
