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
    private val houseDepth: Int = 9,
    private val garden: Boolean = false,
) {
    enum class Pattern { AVENUE, SQUARE, TERRACE }

    private val front = CivsAutonomousGeometry.frontage(hall)
    private val exit = hall.entrance
    private fun point(side: Int, depth: Int) = CivPosition(exit.x + side * front.z + depth * front.x,
        exit.y, exit.z - side * front.x + depth * front.z)
    private fun side(p: CivPosition) = (p.x - exit.x) * front.z - (p.z - exit.z) * front.x
    private fun depth(p: CivPosition) = (p.x - exit.x) * front.x + (p.z - exit.z) * front.z

    // The approach is centred on the door, even in a hall with an asymmetric upgrade lot.
    fun withGarden() = CivsTownStreets(hall, pattern, flank, courtY, houseDepth, true)
    fun readingGarden(): CivBox {
        val a = point(-SIDE + 2, CROSS + 3)
        val b = point(SIDE - 2, COURT_END + 2)
        return CivBox(a.copy(x = minOf(a.x, b.x), z = minOf(a.z, b.z)),
            b.copy(x = maxOf(a.x, b.x), z = maxOf(a.z, b.z)))
    }
    private val wingAxis = if (garden) CivsHallGarden.offset(hall) else 0
    fun gardenWing(sign: Int): Pair<CivPosition, Int> {
        require(garden && abs(sign) == 1)
        return point(sign * wingAxis, CROSS - APRON) to (hall.rotation / 90)
    }

    fun supports(building: CivBuilding): Boolean = when (building.type) {
        BuildingType.DECORATION -> CivsParks.isPublicGarden(building.schematicId)
        BuildingType.PLAN_BOARD -> building.schematicId == CivsPlanBoardBlueprint.SCHEMATIC_ID
        BuildingType.TOWN_HALL -> false
        BuildingType.GUARD_TOWER -> pattern == Pattern.SQUARE
        else -> !building.type.isInfrastructure && building.type !in CivsSettlementLayout.exteriorTypes
    }

    fun supportsLanes(future: CivBuilding, occurrence: Int) = when (future.type) {
        BuildingType.DECORATION, BuildingType.PLAN_BOARD, BuildingType.BUILDER_HUT, BuildingType.GUARD_TOWER -> false
        BuildingType.WAREHOUSE -> true
        BuildingType.HOUSE -> occurrence > 0 || pattern == Pattern.TERRACE && !CivsAutonomousTerraform.compactTerrace(future)
        else -> CivsAutonomousTerraform.compactTerrace(future)
    }

    class Lane(val bay: Pair<CivPosition, Int>, val axis: Int, val street: Int)

    // Each bay is measured from the front door, including the largest allowed
    // upgrade. Several catalogue houses have the entrance near a corner.
    private class Span(current: CivBuilding, future: CivBuilding) {
        private val left = current.entrance.x - minOf(current.bounds.min.x, future.bounds.min.x)
        private val right = maxOf(current.bounds.max.x, future.bounds.max.x) - current.entrance.x
        val pitch = left + right + 3
        fun near(sign: Int, face: Int) = if (sign == -face) left else right
    }

    private fun edge(b: CivBuilding, sign: Int) = maxOf(sign * side(b.bounds.min), sign * side(b.bounds.max))

    private fun approach(axis: Int, street: Int): CivBox {
        val a = point(axis - 1, street)
        val b = point(axis + 1, 0)
        return CivBox(a.copy(x = minOf(a.x, b.x), z = minOf(a.z, b.z)),
            b.copy(x = maxOf(a.x, b.x), z = maxOf(a.z, b.z)))
    }

    // The warehouse may predate the first house survey. Keep its junction
    // only when the entire approach still exists at the hall's height.
    private fun rearStreet(city: Settlement, axis: Int, standing: Map<Long, CivPosition>): Int? {
        for (store in city.buildings) {
            if (store.type != BuildingType.WAREHOUSE || store.rotation != hall.rotation ||
                side(store.entrance) != axis || store.entrance.y != exit.y) continue
            val end = depth(store.entrance)
            if (end >= -APRON || -end > standing.size) continue
            if ((0 downTo end).all { d ->
                    val p = point(axis, d)
                    standing[civsTerrainKey(p.x, p.z)] == p
                }) return end + APRON
        }
        return null
    }

    /** Two back-to-back rows share a street. One cut beside the hall serves
     * the rear block. The front block continues the avenue beyond the green. */
    fun lanes(city: Settlement, current: CivBuilding, future: CivBuilding,
        standing: Map<Long, CivPosition>): List<Lane> = buildList {
        val span = Span(current, future)
        val rear = city.building(hall.id) ?: hall
        // Leave two blocks between the backs of expanded plots. An unusually
        // deep hall can move the entire street, including its access lane.
        val gap = 2 * houseDepth + 2 * APRON + 3
        val south = CROSS + gap
        val sign = if (pattern == Pattern.TERRACE || edge(rear, 1) <= edge(rear, -1)) flank else -1
        val axis = sign * (if (garden) wingAxis + 6 else edge(rear, sign) + 3)
        val rearEdge = minOf(depth(rear.bounds.min), depth(rear.bounds.max))
        val back = rearStreet(city, axis, standing) ?: minOf(CROSS - gap, rearEdge - 5)
        val ribbon = approach(axis, back)
        // Two parallel paths with overlapping shoulders are one malformed street.
        // Leave an existing corner to ordinary frontage growth rather than laying
        // another centreline through the same narrow passage.
        fun parallel(): Boolean {
            for (shift in -2..2) if (shift != 0) {
                var run = 0
                for (d in -1 downTo back) {
                    val p = point(axis + shift, d)
                    val q = point(axis, d)
                    if (civsTerrainKey(p.x, p.z) in standing && civsTerrainKey(q.x, q.z) !in standing) {
                        if (++run >= 6) return true
                    } else run = 0
                }
            }
            return false
        }
        val open = courtY == exit.y && city.buildings.none { CivsAutonomousGeometry.overlaps(ribbon, it.bounds) } && !parallel()
        // The principal avenue serves the first three homes and industries before infill.
        val houses = city.buildings.count { it.type == BuildingType.HOUSE }
        fun bay(x: Int, street: Int, face: Int) {
            val approach = if (street < 0) axis else if (garden) SIDE * x.compareTo(0) else 0
            // Inside a three-wide junction, continue straight through or skip
            // the bay. A tiny sideways jog would overlap the approach or turn back.
            val column = if (abs(x - approach) < APRON) {
                if (face != street.compareTo(0)) return
                approach
            } else x
            val rotation = (hall.rotation / 90 + if (face > 0) 2 else 0) % 4
            add(Lane(point(column, street + face * APRON) to rotation, approach, street))
        }
        // Put a store on the axis itself, facing the street it serves.
        // Leave the central avenue and the gates open for future expansion.
        if (current.type == BuildingType.WAREHOUSE) {
            if (city.buildings.none { it.type == BuildingType.WAREHOUSE }) {
                if (open) bay(axis, back, -1)
            } else for (dir in listOf(-1, 1)) bay(dir * (3 + span.near(dir, 1)), south, 1)
            return@buildList
        }
        // After the terrace frontage failed, try a single doorway facing the
        // side street, just past the hall. Do not start a parallel row here.
        if (current.type == BuildingType.HOUSE && houses == 0 && supportsLanes(future, 0)) {
            if (open) {
                val corner = rearEdge - 1
                val turn = (hall.rotation / 90 + if (sign > 0) 1 else 3) % 4
                add(Lane(point(axis + sign * APRON, corner) to turn, axis, corner))
            }
            return@buildList
        }
        for (dir in listOf(-1, 1)) for (i in 0..2) {
            val offset = 3 + i * span.pitch
            val northDoor = dir * (offset + span.near(dir, -1))
            val southDoor = dir * (offset + span.near(dir, 1))
            if (open) {
                bay(northDoor, back, -1)
                if (i > 0) bay(southDoor, back, 1)
            }
            if (houses >= 3) {
                val shift = if (garden) dir * SIDE else 0
                bay(northDoor + shift, south, -1)
                bay(southDoor + shift, south, 1)
            }
        }
    }

    /** At most 24 bays. Vary whole rows with relief, never a single doorstep. */
    fun bays(current: CivBuilding, future: CivBuilding): List<Pair<CivPosition, Int>> = buildList {
        fun bay(x: Int, z: Int, turns: Int) {
            add(point(x, z) to (hall.rotation / 90 + turns) % 4)
        }
        if (current.type == BuildingType.PLAN_BOARD) {
            if (garden) bay(0, CROSS + 2, 2)
            return@buildList
        }
        if (current.type == BuildingType.DECORATION) {
            // The authored garden has six blocks on one side of its entrance, three on the other.
            for (sign in listOf(-1, 1)) for (offset in 9..10) bay(sign * offset, 13, 2)
            return@buildList
        }
        if (current.type == BuildingType.GUARD_TOWER) {
            // Complete the paired frontage at the far end of the square.
            for (sign in listOf(-1, 1)) bay(sign * (14 + 2 * PITCH), CROSS - APRON, 0)
            return@buildList
        }
        if (current.type == BuildingType.BUILDER_HUT || !CivsAutonomousTerraform.compactTerrace(future)) {
            for (i in 0..2) {
                val row = 21 + i * PITCH
                if (pattern == Pattern.AVENUE) {
                    for (sign in listOf(-1, 1)) {
                        val near = if (sign > 0) -minOf(current.bounds.min.x, future.bounds.min.x)
                            else maxOf(current.bounds.max.x, future.bounds.max.x)
                        for (shift in -1..1)
                            bay(sign * ((if (garden) SIDE else 0) + 4 + abs(shift)), maxOf(row + shift * 2, COURT_END + 2 + near + shift),
                                if (sign > 0) 1 else 3)
                    }
                } else for (sign in listOf(-1, 1)) {
                    if (pattern == Pattern.TERRACE && sign != flank) continue
                    for (face in listOf(-1, 1)) for (shift in 0..1)
                        bay(sign * (row - shift * 2 - if (face < 0) 5 else 0), CROSS + face * (4 + shift), if (face > 0) 2 else 0)
                }
            }
            if (pattern == Pattern.AVENUE && current.type != BuildingType.BUILDER_HUT)
                for (sign in listOf(-1, 1)) for (x in listOf(13, 19, 24)) bay(sign * x, CROSS - 4, 0)
            return@buildList
        }
        val span = Span(current, future)
        for (sign in listOf(-1, 1)) {
            val beside = maxOf(10, if (garden) wingAxis + 9 else edge(hall, sign) + 6) + span.near(sign, -1)
            val across = if (garden) SIDE + 4 + span.near(sign, 1) else maxOf(18 + span.near(sign, 1), beside + span.pitch)
            for (i in 0..1) {
                bay(sign * (beside + i * span.pitch), CROSS - APRON, 0)
                if (garden || i == 0 || pattern == Pattern.SQUARE)
                    bay(sign * (across + i * span.pitch), CROSS + APRON, 2)
            }
            if (pattern == Pattern.AVENUE) {
                val near = span.near(sign, -1)
                bay(sign * (if (garden) SIDE + 4 else 4), maxOf(21, COURT_END + 2 + near), if (sign > 0) 1 else 3)
            }
        }
    }

    /** A store can also feed a branch across the same square. Walk back along
     * its approved route only until the first common row. No new paving. */
    fun supplyRoute(city: Settlement, access: CivAutonomousAccess, standing: Map<Long, CivPosition>,
        path: List<CivPosition>): List<CivPosition> {
        var best = path
        for (store in city.buildings) {
            if (store.type != BuildingType.WAREHOUSE || !CivsRules.isDepot(store)) continue
            val route = access.routes[store.id] ?: continue
            if (route.lastOrNull() != store.entrance) continue
            // A street and its short approach fit in a single frontage.
            for (n in 0..minOf(16, route.lastIndex)) {
                val p = route[route.lastIndex - n]
                if (standing[civsTerrainKey(p.x, p.z)] != p) break
                val at = path.indexOf(p)
                if (at < 0) continue
                if (at <= path.lastIndex - APRON && path.size - at + n < best.size &&
                    (n == 0 || path[at + 1] != route[route.lastIndex - n + 1])) {
                    best = buildList(path.size - at + n) {
                        for (i in 0 until n) add(route[route.lastIndex - i])
                        addAll(path.subList(at, path.size))
                    }
                }
                break
            }
        }
        return best
    }

    /**
     * A common flight off the doorstep reaches the square. A longer avenue can
     * change levels once more before the last junction and its flat spur.
     * Earlier streets fix the grade and keep the first step off a paid crossing.
     */
    fun route(building: CivBuilding, surface: CivTerrainSurface,
        standing: Map<Long, CivPosition>, paid: Set<Long> = standing.keys,
        plannedFloors: Map<Long, CivPosition> = emptyMap(), lanes: List<Lane> = emptyList()): List<CivPosition>? {
        val target = building.entrance
        val s = side(target)
        val d = depth(target)
        val cross = (building.rotation - hall.rotation) % 180 == 0
        val path = ArrayList<CivPosition>(abs(s) + abs(d) + 12)
        var lastCrossing: Int
        var rear = false
        fun avenue(axis: Int, end: Int) {
            for (i in 0..CROSS) path += point(0, i)
            for (i in 1..abs(axis)) path += point(i * axis.compareTo(0), CROSS)
            for (i in 1..abs(end - CROSS)) path += point(axis, CROSS + i * end.compareTo(CROSS))
        }
        if (garden && !cross && lanes.isEmpty() && d > CROSS && abs(s) > SIDE) {
            val axis = SIDE * s.compareTo(0)
            avenue(axis, d)
            lastCrossing = path.lastIndex
            for (i in SIDE + 1..abs(s)) path += point(i * s.compareTo(0), d)
        } else if (lanes.isEmpty()) {
            val bend = if (cross) CROSS else d
            for (i in 0..bend) path += point(0, i)
            for (i in 1..abs(s)) path += point(i * s.compareTo(0), bend)
            lastCrossing = if (cross) CROSS + abs(s) else d
            if (cross) for (i in 1..abs(d - bend)) path += point(s, bend + i * d.compareTo(bend))
        } else {
            val lane = lanes.firstOrNull { side(it.bay.first) == s && depth(it.bay.first) == d &&
                it.bay.second * 90 == building.rotation } ?: return null
            // The bay may face back along the approach. Its door can be clear
            // while a wide or offset upgrade would straddle the street itself.
            if (CivsAutonomousGeometry.overlaps(approach(lane.axis, lane.street), building.bounds)) return null
            rear = lane.street < 0
            if (garden) avenue(lane.axis, lane.street)
            else {
                for (i in 0..abs(lane.axis)) path += point(i * lane.axis.compareTo(0), 0)
                for (i in 1..abs(lane.street)) path += point(lane.axis, i * lane.street.compareTo(0))
            }
            lastCrossing = path.lastIndex
            for (i in 1..abs(s - lane.axis)) path += point(lane.axis + (s - lane.axis).compareTo(0) * i, lane.street)
            for (i in 1..abs(d - lane.street)) path += point(s, lane.street + (d - lane.street).compareTo(0) * i)
        }
        if (path.lastOrNull()?.copy(y = target.y) != target) return null
        val rise = target.y - courtY
        if ((building.type == BuildingType.PLAN_BOARD || building.type == BuildingType.DECORATION) && abs(rise) > 2) return null
        val length = abs(rise)
        var earliest = if (rear) lastCrossing + 2 else if (garden && d > COURT_END) CROSS + SIDE + 2 else CROSS + 2
        var latest = (if (rear) path.lastIndex - APRON else lastCrossing) - 2 - length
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
        const val SIDE = 10
        const val APRON = 3
        private const val PITCH = 11
        const val MAX_GRADING = 5
        const val COURT_END = 15

        // A short, wider bank beside the hall can settle a deeper cut. Keep that
        // allowance off the long arms, where it could create an entire embankment.
        fun gradeLimit(step: Int) = if (step in 1..4) 7 else MAX_GRADING

        /** The first three rows belong to the door. Any flight ends two rows before the intersection. */
        internal fun leadY(exitY: Int, courtY: Int, i: Int) =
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
        fun plan(city: Settlement, surface: CivTerrainSurface, house: Pair<CivBuilding, CivBuilding>? = null): CivsTownStreets? {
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
            val depth = house?.let { (a, b) -> (a.entrance.z - minOf(a.bounds.min.z, b.bounds.min.z)).coerceIn(9, 32) } ?: 9
            val axes = CivsTownStreets(hall, Pattern.AVENUE, 1, grade, depth)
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
                abs(left - right) <= 6 -> CivsTownStreets(hall, Pattern.SQUARE, 1, grade, depth)
                else -> CivsTownStreets(hall, Pattern.TERRACE, if (left < right) -1 else 1, grade, depth)
            }
        }
    }
}
