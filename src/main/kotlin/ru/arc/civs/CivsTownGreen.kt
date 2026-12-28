package ru.arc.civs

import kotlin.math.abs

/**
 * Remaining land is calculated once, after packing *maximum* building envelopes.
 * Cut only at an existing lot edge, never at an arbitrary point on a street.
 * Small gaps and the two-cell service margins remain open.
 */
internal object CivsTownGreen {
    const val LIMIT = 16 // bounded independently of lot size
    private const val MIN_AREA = 84
    private const val MAX_AREA = 1200
    private const val LONG_SIDE = 48

    fun reserve(grid: CivTownGrid, board: CivTownLot, hall: CivBuilding): List<CivTownLot> = buildList {
        for (i in 0..8) {
            val used = grid.lots.filterTo(mutableListOf()) { it.district == i }
            if (i == board.district) used += board
            if (i == 4) {
                val front = CivsAutonomousGeometry.frontage(hall)
                fun x(p: CivPosition) = (p.x - hall.entrance.x) * front.z - (p.z - hall.entrance.z) * front.x
                fun z(p: CivPosition) = (p.x - hall.entrance.x) * front.x + (p.z - hall.entrance.z) * front.z
                val lo = hall.bounds.min
                val hi = hall.bounds.max
                used += CivTownLot(hall.type, i, minOf(x(lo), x(hi)), minOf(z(lo), z(hi)), maxOf(x(lo), x(hi)), 0, 0)
                for (side in intArrayOf(-1, 1)) {
                    val center = side * CivsHallGarden.offset(hall, side)
                    used += CivTownLot(BuildingType.DECORATION, i, center - 3, -7, center + 3, 4, 0)
                }
                used += CivTownLot(BuildingType.DECORATION, i, -7, 0, 7, CivsTownStreets.CROSS, 0)
            }
            for (part in 0..1) {
                if (size >= LIMIT) break
                val garden = largest(grid, i, used) ?: break
                add(garden)
                used += garden
            }
        }
        // Keep the most useful and accessible parks first. A large courtyard
        // belongs to the whole block, even if its first houses are still small.
        sortBy { abs(it.minX + it.maxX) + abs(it.minZ + it.maxZ - 2 * CivsTownStreets.CROSS) }
    }

    private fun largest(g: CivTownGrid, index: Int, used: List<CivTownLot>): CivTownLot? {
        val x0 = g.x[index % 3] + 3
        val x1 = g.x[index % 3 + 1] - 3
        val z0 = g.z[index / 3] + 3
        val z1 = g.z[index / 3 + 1] - 3
        val left = listOf(x0) + used.map { it.maxX + 3 }
        val right = listOf(x1) + used.map { it.minX - 3 }
        val top = listOf(z0) + used.map { it.maxZ + 3 }
        val bottom = listOf(z1) + used.map { it.minZ - 3 }
        var best: CivTownLot? = null
        var score = Int.MIN_VALUE
        for (x in left) for (a in right) for (z in top) for (b in bottom) {
            if (x + 4 > a || z + 4 > b ||
                used.any { x <= it.maxX + 2 && it.minX <= a + 2 && z <= it.maxZ + 2 && it.minZ <= b + 2 }) continue
            for (turn in 0..3) {
                if (when (turn) { 0 -> b != z1; 1 -> x != x0; 2 -> z != z0; else -> a != x1 }) continue
                val alongX = turn % 2 == 0
                val span = if (alongX) a - x + 1 else b - z + 1
                val depth = if (alongX) b - z + 1 else a - x + 1
                // Leave a second useful frontage when one very large courtyard exceeds a single native order.
                val width = if (span > LONG_SIDE || span * depth > MAX_AREA && span >= 16) (span - 1) / 2 else span
                val length = minOf(depth, LONG_SIDE, MAX_AREA / width)
                val area = width * length
                if (area < MIN_AREA || !CivsQuarterGarden.valid(width, length, 0)) continue
                val minX = if (turn == 3) a - length + 1 else x
                val minZ = if (turn == 0) b - length + 1 else z
                val distance = abs(if (alongX) x + width / 2 else if (turn == 1) x else a) +
                    abs((if (!alongX) z + width / 2 else if (turn == 0) b else z) - CivsTownStreets.CROSS)
                val rank = area * 1024 - distance * 2 + if (length >= width) 1 else 0
                if (rank > score) {
                    score = rank
                    best = CivTownLot(BuildingType.DECORATION, index, minX, minZ,
                        minX + (if (alongX) width else length) - 1,
                        minZ + (if (alongX) length else width) - 1, turn)
                }
            }
        }
        return best
    }

    fun template(lot: CivTownLot): CivBuilding {
        val width = lot.maxX - lot.minX + 1
        val depth = lot.maxZ - lot.minZ + 1
        val variant = if (lot.market == true) CivsMarketRow.VARIANT else (lot.district + lot.turn) % 3
        return if (lot.turn % 2 == 0) CivsQuarterGarden.template(width, depth, variant)
            else CivsQuarterGarden.template(depth, width, variant)
    }
}
