package ru.arc.civs

import kotlin.math.abs

/**
 * A straight street through a reserved grid gate has a five-wide footing.
 * Only the middle three lanes become pavement. The two outer strips support
 * the future posts and never join roadProfile or the paid walking route.
 */
internal class CivsGateCrossing private constructor(
    private val center: CivPosition, private val alongX: Boolean, val index: Int,
) {
    private fun along(x: Int, z: Int) = if (alongX) x - center.x else z - center.z
    private fun across(x: Int, z: Int) = if (alongX) z - center.z else x - center.x

    fun at(u: Int, v: Int) = if (alongX) center.copy(x = center.x + u, z = center.z + v)
        else center.copy(x = center.x + v, z = center.z + u)

    fun footing(x: Int, z: Int) = abs(along(x, z)) <= 2 && abs(across(x, z)) == 2

    fun covers(x: Int, z: Int) = abs(along(x, z)) <= REACH && abs(across(x, z)) <= 1 || footing(x, z)

    fun bank(x: Int, z: Int) = abs(along(x, z)) <= REACH && abs(across(x, z)) == 2

    /** Exact outer strip from gateConnectionObstacles. Its surface never becomes a lane. */
    fun postReservation(box: CivBox): Boolean {
        val v = across(box.min.x, box.min.z)
        return abs(v) == 2 && box.min == at(-2, v) && box.max == at(2, v)
    }

    fun level(route: List<CivPosition>): Int? {
        val y = route[index].y
        return (y - 1).takeIf { (index - 2..index + 2).all { route[it].y == y } }
    }

    /** The top is an elevation constraint. Only native capture can prove the bed. */
    fun water(surface: CivTerrainSurface): Int? {
        var top: Int? = null
        for (u in -REACH..REACH) {
            val width = if (abs(u) <= 2) 2 else 1
            for (v in -width..width) {
                val p = at(u, v)
                val c = surface.at(p.x, p.z) ?: continue
                if (c.openWater()) top = maxOf(top ?: Int.MIN_VALUE, c.groundY)
            }
        }
        return top
    }

    companion object {
        const val REACH = 6 // Two blocks of passage and the four-block apron on each side.
        const val DEPTH = CivsAutonomousTerraform.MAXIMUM_CHANGE + 4

        fun source(state: String) = state == "minecraft:water[level=0]" || state == "minecraft:water"

        fun seasonal(cell: CivPlanBlock) = (cell.before == "minecraft:ice" || source(cell.before)) &&
            (cell.after == "minecraft:dirt" || cell.after == "minecraft:stone" || cell.after == "minecraft:coarse_dirt")

        fun find(route: List<CivPosition>, center: CivPosition, alongX: Boolean): CivsGateCrossing? {
            val i = route.indexOfFirst { it.x == center.x && it.z == center.z }
            if (i < 2 || i + 2 >= route.size) return null
            val a = route[i - 1]
            val sign = if (alongX) center.x - a.x else center.z - a.z
            if (abs(sign) != 1) return null
            val cut = CivsGateCrossing(center, alongX, i)
            // Even a turn just outside the opening can pave a reserved post
            // with a diagonal shoulder of the three-wide route.
            if (route.any { abs(cut.along(it.x, it.z)) <= 3 && abs(cut.across(it.x, it.z)) in 1..3 }) return null
            for (j in -2..2) {
                val p = route[i + j]
                if (cut.along(p.x, p.z) != sign * j || cut.across(p.x, p.z) != 0) return null
            }
            return cut
        }

        fun from(city: Settlement?, type: BuildingType, route: List<CivPosition>,
            proposed: Map<Long, CivPosition>? = null): CivsGateCrossing? {
            if (type !in CivsSettlementLayout.exteriorTypes || city?.inventory?.mode != CivStorageMode.PHYSICAL) return null
            val plan = city.autonomy?.plan ?: return null
            val sides = plan.gateSides ?: return null
            if (plan.grid == null || sides.size != plan.gates.size) return null
            val rotation = city.buildings.singleOrNull { it.type == BuildingType.TOWN_HALL }?.rotation ?: return null
            for ((i, box) in plan.gates.withIndex()) {
                if (box.max.x - box.min.x != 4 || box.max.z - box.min.z != 4) continue
                val center = box.min.copy(x = box.min.x + 2, z = box.min.z + 2)
                val alongX = (sides[i] + rotation / 90) % 2 != 0
                // A fixed SITE or a detour may bypass street grading. Check
                // the actual ownership mask before accepting a new receipt.
                if (proposed != null) for (u in -2..2) for (v in -2..2 step 4) {
                    val x = center.x + if (alongX) u else v
                    val z = center.z + if (alongX) v else u
                    if (civsTerrainKey(x, z) in proposed)
                        throw CivsRejection("autonomy-no-path", mapOf("stage" to "gate-post"))
                }
                val cut = find(route, center, alongX) ?: continue
                if (city.buildings.any { it.type == BuildingType.GATE &&
                        CivsAutonomousGeometry.horizontalContains(it.bounds, center) }) return null
                return cut
            }
            return null
        }
    }
}

internal fun CivTerrainSurfaceColumn.openWater() =
    loaded && !natural && !dirtPath && topY == groundY && waterTopY == groundY
