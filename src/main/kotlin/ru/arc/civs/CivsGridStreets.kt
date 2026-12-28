package ru.arc.civs

import java.util.BitSet
import kotlin.math.abs

/** Local coordinates. Only the two intermediate intersections have to be
 * remembered. The first and last steps are perpendicular to the street. */
data class CivTownLink(val x: Int, val z: Int, val viaX: Int, val viaZ: Int)

internal object CivsGridStreets {
    private const val CROSS = CivsTownStreets.CROSS
    private const val STRIDE = 192
    private const val LIMIT = CivsAutonomousTerraform.MAXIMUM_ROUTE_LENGTH

    /** (u,v) is the projection onto the road. Exterior sites continue an
     * existing line through a gate, without inventing a street beyond it. */
    class Door(val x: Int, val z: Int, val u: Int, val v: Int, val alongX: Boolean) {
        fun length(a: Int, b: Int) = 1 + CROSS + abs(a) + abs(CROSS - b) + abs(a - u) +
            abs(b - v) + abs(x - u) + abs(z - v)

        fun choices(grid: CivTownGrid) = buildList {
            fun put(a: Int, b: Int) {
                if (length(a, b) <= LIMIT) add(CivTownLink(x, z, a, b))
            }
            if (v == CROSS) put(u, CROSS)
            else if (alongX) for (a in grid.x) put(a, v)
            else {
                put(u, CROSS)
                for (a in grid.x) if (a != u) for (b in grid.z) {
                    if ((b - CROSS) * (v - CROSS) > 0) put(a, b)
                }
            }
        }.sortedBy { length(it.viaX, it.viaZ) }
    }

    fun frontage(g: CivTownGrid, p: CivTownLot, left: Int): Door {
        val x = when (p.turn) { 0 -> p.minX + left; 1 -> p.minX - 1; 2 -> p.maxX - left; else -> p.maxX + 1 }
        val z = when (p.turn) { 0 -> p.maxZ + 1; 1 -> p.minZ + left; 2 -> p.minZ - 1; else -> p.maxZ - left }
        val horizontal = p.turn % 2 == 0
        if (g.posad != null) return Door(x, z,
            x + when (p.turn) { 1 -> -2; 3 -> 2; else -> 0 },
            z + when (p.turn) { 0 -> 2; 2 -> -2; else -> 0 }, horizontal)
        return Door(x, z, if (horizontal) x else g.x[p.district % 3 + if (p.turn == 3) 1 else 0],
            if (!horizontal) z else g.z[p.district / 3 + if (p.turn == 0) 1 else 0], horizontal)
    }

    fun northGate(g: CivTownGrid): Int {
        val north = g.z.first() - 7
        val x = g.x[1]
        return if (x * x + north * north <= CivsRules.MAX_WORK_ROUTE_DISTANCE * CivsRules.MAX_WORK_ROUTE_DISTANCE ||
            abs(x) <= abs(g.x[2])) x else g.x[2]
    }

    fun outside(g: CivTownGrid, type: BuildingType, index: Int): Door {
        if (type == BuildingType.FARM) {
            val x = if (index > 1) northGate(g) else g.x[index + 1]
            val z = if (index > 1) g.z.first() - 7 else g.z.last() + 7
            return Door(x, z, x, z, false)
        }
        val x = if (type == BuildingType.FORESTER) g.x.first() - 7 else g.x.last() + 9
        val z = if (index == 0) CROSS else g.z[1]
        return Door(x, z, x, z, true)
    }

    private class Choice(val link: CivTownLink, val price: Int, val edges: BitSet)

    // One bit for the unit edge between two consecutive cells. Counting
    // endpoints instead would accept a one-block gap at a junction.
    private fun edges(g: CivTownGrid, door: Door, link: CivTownLink): BitSet {
        val result = BitSet(8 * STRIDE)
        fun segment(line: Int, a: Int, b: Int, axes: List<Int>) {
            if (a == b) return
            val offset = line * STRIDE - axes.first()
            val lo = maxOf(axes.first(), minOf(a, b))
            val hi = minOf(axes.last(), maxOf(a, b))
            if (lo < hi) result.set(offset + lo, offset + hi)
        }
        val a = link.viaX
        val b = link.viaZ
        segment(2, 0, a, g.x)
        segment(4 + g.x.indexOf(a), CROSS, b, g.z)
        segment(g.z.indexOf(b), a, door.u, g.x)
        segment(4 + g.x.indexOf(door.u), b, door.v, g.z)
        return result
    }

    /** At founding only. Start with short approaches, then close missing
     * sides using later plots which share those streets. No roads or cost
     * without a normal, surveyed construction order. */
    fun connect(g: CivTownGrid, sizes: Map<BuildingType, CivsQuarterPacking.Size>): List<CivTownLink> {
        val routes = ArrayList<List<Choice>>()
        fun add(d: Door, direct: Boolean) {
            val options = d.choices(g)
            if (options.isEmpty()) return
            val shortest = options.first().let { d.length(it.viaX, it.viaZ) }
            routes += (if (direct) options.take(1) else options).map { link ->
                val length = d.length(link.viaX, link.viaZ)
                val penalty = 3 * maxOf(0, length - 165) + maxOf(0, length - shortest - 64)
                Choice(link, length + penalty, edges(g, d, link))
            }
        }
        var depot = false
        for (lot in g.lots) {
            add(frontage(g, lot, sizes.getValue(lot.type).door), lot.type == BuildingType.BUILDER_HUT ||
                lot.type == BuildingType.WAREHOUSE && !depot)
            if (lot.type == BuildingType.WAREHOUSE) depot = true
        }
        for (type in CivsSettlementLayout.exteriorTypes) {
            repeat(if (type == BuildingType.FARM) 3 else 2) { add(outside(g, type, it), it == 0) }
        }
        var winner = emptyList<Choice>()
        var bestCost = Int.MAX_VALUE
        val union = BitSet()
        val trial = BitSet()
        val full = 4 * (g.x.last() - g.x.first() + g.z.last() - g.z.first())
        // Every change strictly increases coverage. The 24 sides are split
        // only at the door projections, never at arbitrary terrain samples.
        for (weight in intArrayOf(38, 90, 220, 12, 1250)) {
            val picks = routes.map { it.first() }.toMutableList()
            for (step in 0 until 24 + routes.size) {
                union.clear()
                for (p in picks) union.or(p.edges)
                val built = union.cardinality()
                if (built == full) break
                var best = 0
                var replace = -1
                var upgrade: Choice? = null
                for (i in routes.indices) {
                    if (routes[i].size == 1) continue
                    union.clear()
                    for (j in picks.indices) if (j != i) union.or(picks[j].edges)
                    for (candidate in routes[i]) {
                        if (candidate == picks[i]) continue
                        trial.clear()
                        trial.or(union)
                        trial.or(candidate.edges)
                        val gain = trial.cardinality() - built
                        val score = gain * 65536 / (weight + maxOf(0, candidate.price - picks[i].price))
                        if (score > best) {
                            best = score
                            replace = i
                            upgrade = candidate
                        }
                    }
                }
                if (upgrade == null) break
                picks[replace] = upgrade
            }
            // Drop a detour once both sides of its block are already served.
            for (i in routes.indices) {
                if (picks[i] === routes[i].first()) continue
                union.clear()
                for (j in picks.indices) if (j != i) union.or(picks[j].edges)
                trial.clear()
                trial.or(picks[i].edges)
                trial.andNot(union)
                for (alternative in routes[i]) {
                    if (alternative == picks[i]) break
                    if (trial.isEmpty || trial.stream().allMatch { alternative.edges[it] }) {
                        picks[i] = alternative
                        break
                    }
                }
            }
            union.clear()
            for (p in picks) union.or(p.edges)
            val cost = (full - union.cardinality()) * 65536 + picks.sumOf { it.price }
            if (cost < bestCost) {
                bestCost = cost
                winner = picks
            }
            if (full == union.cardinality()) break
        }
        return winner.map { it.link }
    }
}
