package ru.arc.civs

import kotlin.math.abs

/**
 * A short first pass for new plots. All three sketches meet at the same court. The
 * only persisted result is an ordinary plot with its validated walking route.
 * Coordinates are relative to the exit, with positive depth in front of the hall.
 */
internal class CivsTownStreets private constructor(
    private val hall: CivBuilding,
    val pattern: Pattern,
    private val flank: Int,
    val courtY: Int = hall.entrance.y,
) {
    enum class Pattern { AVENUE, SQUARE, TERRACE }

    private val front = CivsAutonomousGeometry.frontage(hall)
    private val exit = hall.entrance
    private fun point(side: Int, depth: Int) = CivPosition(exit.x + side * front.z + depth * front.x,
        exit.y, exit.z - side * front.x + depth * front.z)
    private fun side(p: CivPosition) = (p.x - exit.x) * front.z - (p.z - exit.z) * front.x
    private fun depth(p: CivPosition) = (p.x - exit.x) * front.x + (p.z - exit.z) * front.z

    fun supports(building: CivBuilding): Boolean = when (building.type) {
        BuildingType.DECORATION -> building.schematicId == CivsParks.SMALL_PARK
        BuildingType.PLAN_BOARD -> building.schematicId == CivsPlanBoardBlueprint.SCHEMATIC_ID
        BuildingType.TOWN_HALL, BuildingType.GUARD_TOWER -> false
        else -> !building.type.isInfrastructure && building.type !in CivsSettlementLayout.exteriorTypes
    }

    /** At most 24 bays. A small shift can avoid a ledge without rotating a house away from its street. */
    fun bays(current: CivBuilding, future: CivBuilding): List<Pair<CivPosition, Int>> = buildList {
        fun bay(x: Int, z: Int, turns: Int) {
            add(point(x, z) to (hall.rotation / 90 + turns) % 4)
        }
        // The layout guard supplies the dedicated front-facing board slots.
        if (current.type == BuildingType.PLAN_BOARD) return@buildList
        if (current.type == BuildingType.DECORATION) {
            // The authored garden has six blocks on one side of its entrance, three on the other.
            for (sign in listOf(-1, 1)) for (offset in 9..10) bay(sign * offset, 13, 2)
            return@buildList
        }
        for (i in 0..2) {
            val row = 21 + i * 11
            if (pattern == Pattern.AVENUE) {
                for (sign in listOf(-1, 1)) {
                    // Some doors sit almost at a corner. Align the near edge of the
                    // largest upgrade with the end of the square.
                    val near = if (sign > 0) -minOf(current.bounds.min.x, future.bounds.min.x)
                        else maxOf(current.bounds.max.x, future.bounds.max.x)
                    for (shift in -1..1)
                        bay(sign * (4 + abs(shift)), maxOf(row + shift * 2, COURT_END + 2 + near + shift),
                            if (sign > 0) 1 else 3)
                }
            } else {
                for (sign in listOf(-1, 1)) {
                    if (pattern == Pattern.TERRACE && sign != flank) continue
                    for (face in listOf(-1, 1)) for (shift in 0..1)
                        bay(sign * (row - shift * 2 - if (face < 0) 5 else 0), CROSS + face * (4 + shift), if (face > 0) 2 else 0)
                }
            }
        }
        // A short arm behind the square saves opening another block at the end of a long street.
        if (pattern == Pattern.AVENUE && current.type != BuildingType.BUILDER_HUT)
            for (sign in listOf(-1, 1)) for (x in listOf(13, 19, 24)) bay(sign * x, CROSS - 4, 0)
    }

    /**
     * A common flight off the doorstep reaches the square. A longer avenue can
     * change levels once more before the last junction and its flat spur.
     * Earlier streets fix the grade and keep the first step off a paid crossing.
     */
    fun route(building: CivBuilding, surface: CivTerrainSurface,
        standing: Map<Long, CivPosition>, paid: Set<Long> = standing.keys,
        plannedFloors: Map<Long, CivPosition> = emptyMap()): List<CivPosition>? {
        val target = building.entrance
        val s = side(target)
        val d = depth(target)
        val cross = (building.rotation - hall.rotation) % 180 == 0
        val path = ArrayList<CivPosition>(abs(s) + abs(d) + 12)
        val bend = if (cross) CROSS else d
        for (i in 0..bend) path += point(0, i)
        for (i in 1..abs(s)) path += point(i * s.compareTo(0), bend)
        if (cross) for (i in 1..abs(d - bend)) path += point(s, bend + i * d.compareTo(bend))
        if (path.lastOrNull()?.copy(y = target.y) != target) return null
        val rise = target.y - courtY
        if ((building.type == BuildingType.PLAN_BOARD || building.type == BuildingType.DECORATION) && abs(rise) > 2) return null
        val length = abs(rise)
        var earliest = CROSS + 2
        var latest = (if (cross) CROSS + abs(s) else d) - 2 - length
        if (length > 0) {
            for (i in CROSS..path.lastIndex) {
                val p = path[i]
                val key = civsTerrainKey(p.x, p.z)
                val fixedY = standing[key]?.y ?: if (key in paid) {
                    (surface.columns[key]?.groundY ?: return null) + 1
                } else plannedFloors[key]?.let { it.y + 1 } ?: continue
                val climbed = (fixedY - courtY) * rise.compareTo(0)
                when {
                    climbed !in 0..length -> return null
                    climbed == 0 -> earliest = maxOf(earliest, i)
                    climbed == length -> latest = minOf(latest, i - length)
                    else -> { earliest = maxOf(earliest, i - climbed); latest = minOf(latest, i - climbed) }
                }
            }
            if (earliest > latest) return null
        }
        val start = (earliest + latest) / 2
        for ((i, p) in path.withIndex()) {
            val y = if (i < CROSS) leadY(exit.y, courtY, i) else courtY + (i - start).coerceIn(0, length) * rise.compareTo(0)
            val key = civsTerrainKey(p.x, p.z)
            val fixed = standing[key]
            val ground = surface.columns[key] ?: return null
            if (!ground.loaded) return null
            if (fixed == null && key !in paid && plannedFloors[key]?.y?.let { it != y - 1 } == true) return null
            if (fixed != null) {
                if (fixed.y != y || key in paid && !ground.mayRetainFloor(y - 1)) return null
            } else {
                // A new spur crosses the paid ribbon one cell past its centreline.
                // Only an exact dry shoulder can be carried through to the ordinary draft.
                if (ground.waterTopY != null || abs(ground.groundY - (y - 1)) > gradeLimit(i)) return null
                if (key in paid) {
                    if (ground.groundY != y - 1 || ground.topY != y - 1 || !ground.natural && !ground.dirtPath) return null
                } else if (!ground.natural) return null
            }
            if (p.y != y) path[i] = p.copy(y = y)
        }
        return path
    }

    companion object {
        const val CROSS = 8
        const val MAX_GRADING = 5
        const val COURT_END = 15

        // A short, wider bank beside the hall can settle a deeper cut. Keep that
        // allowance off the long arms, where it could create an entire embankment.
        fun gradeLimit(step: Int) = if (step in 1..4) 7 else MAX_GRADING

        /** The first three rows belong to the door. Any flight ends two rows before the intersection. */
        private fun leadY(exitY: Int, courtY: Int, i: Int) =
            exitY + (i - 3).coerceIn(0, abs(courtY - exitY)) * courtY.compareTo(exitY)

        fun matchesLead(route: List<CivPosition>, dx: Int, dz: Int): Boolean {
            if (route.size <= CROSS || abs(dx) + abs(dz) != 1) return false
            val start = route.first()
            val endY = route[CROSS].y
            if (abs(start.y.toLong() - endY) > 3) return false
            for (i in 1..CROSS) {
                val p = route[i]
                if (p.x != start.x + dx * i || p.z != start.z + dz * i || p.y != leadY(start.y, endY, i)) return false
            }
            return true
        }

        /** Size the unclaimed first quarter to the hut. Keep the original alternatives
         * available when terrain or the perimeter refuses this preferred width. */
        fun foundingWidths(city: Settlement, hut: Pair<CivBuilding, CivBuilding>?, widths: List<Int>): List<Int> {
            if (hut == null || widths.first() >= 48 || city.inventory?.mode != CivStorageMode.PHYSICAL ||
                city.autonomy?.plan != null || city.buildings.size != 1) return widths
            val hall = city.buildings.single()
            val front = CivsAutonomousGeometry.frontage(hall)
            val offset = (hall.entrance.x - city.center.x) * front.x + (hall.entrance.z - city.center.z) * front.z
            val span = maxOf(hut.first.bounds.max.x, hut.second.bounds.max.x) -
                minOf(hut.first.bounds.min.x, hut.second.bounds.min.x) + 1
            val needed = offset + COURT_END + span + 4
            val fit = widths.firstOrNull { it >= needed } ?: return widths
            return if (fit == widths.first()) widths else listOf(fit) + (widths - fit)
        }

        /** Up to eighteen lookups in the captured height field. No world or chunk calls. */
        fun plan(city: Settlement, surface: CivTerrainSurface): CivsTownStreets? {
            if (city.autonomy == null || city.inventory?.mode != CivStorageMode.PHYSICAL) return null
            val hall = city.buildings.firstOrNull { it.type == BuildingType.TOWN_HALL } ?: return null
            val front = CivsAutonomousGeometry.frontage(hall)
            val exit = hall.entrance
            val lead = city.autonomy.plan?.routes?.values?.firstOrNull {
                it.firstOrNull() == exit && matchesLead(it, front.x, front.z)
            }
            // Only a sustained drop or rise beyond the doorstep earns a common stair.
            // Reuse the accepted grade once the surface has changed underneath it.
            var change = 0
            if (lead == null) for (i in 6..10 step 2) {
                val c = surface.at(exit.x + front.x * i, exit.z + front.z * i)
                if (c == null || !c.loaded || !c.natural || c.waterTopY != null) {
                    change = 0
                    break
                }
                val delta = c.groundY - (exit.y - 1)
                if (abs(delta) < 4 || i > 6 && change.compareTo(0) != delta.compareTo(0)) {
                    change = 0
                    break
                }
                change += delta
            }
            val grade = lead?.get(CROSS)?.y ?: (exit.y + change.compareTo(0) * (abs(change) / 3 - 2).coerceIn(0, 3))
            val axes = CivsTownStreets(hall, Pattern.AVENUE, 1, grade)
            fun relief(side: Int): Int {
                var cost = 0
                var previous = hall.entrance.y - 1
                for (i in 1..5) {
                    val p = axes.point(side * i * 5, if (side == 0) CROSS + i * 5 else CROSS)
                    val c = surface.at(p.x, p.z)
                    if (c == null || !c.loaded || c.waterTopY != null || !c.natural && !c.dirtPath) cost += 20
                    else {
                        cost += abs(c.groundY - previous) * 2 + abs(c.groundY - (p.y - 1))
                        previous = c.groundY
                    }
                }
                return cost
            }
            val forward = relief(0)
            val left = relief(-1)
            val right = relief(1)
            return when {
                forward <= minOf(left, right) + 3 -> axes
                abs(left - right) <= 6 -> CivsTownStreets(hall, Pattern.SQUARE, 1, grade)
                else -> CivsTownStreets(hall, Pattern.TERRACE, if (left < right) -1 else 1, grade)
            }
        }
    }
}
