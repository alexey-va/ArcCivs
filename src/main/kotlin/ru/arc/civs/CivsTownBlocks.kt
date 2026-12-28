package ru.arc.civs

import kotlin.math.abs

/** Axes are frozen at founding. Changing a terrace can change a street's
 * elevation, never its alignment or the shape of the next neighbourhood. */
internal class CivsTownBlocks(private val hall: CivBuilding, private val grid: CivTownGrid) {
    private val exit = hall.entrance
    private val front = CivsAutonomousGeometry.frontage(hall)
    private val xs = grid.x
    private val zs = grid.z
    private val cross = CivsTownStreets.CROSS
    private fun point(x: Int, z: Int) = exit.copy(x = exit.x + x * front.z + z * front.x,
        z = exit.z - x * front.x + z * front.z)
    private fun box(a: Int, b: Int, c: Int, d: Int): CivBox {
        val p = point(a, b)
        val q = point(c, d)
        return CivBox(p.copy(x = minOf(p.x, q.x), z = minOf(p.z, q.z)),
            q.copy(x = maxOf(p.x, q.x), z = maxOf(p.z, q.z)))
    }

    private val network by lazy(LazyThreadSafetyMode.NONE) { grid.posad?.let(::CivsPosadStreets) }

    fun frame(origin: CivPosition, adopted: CivSettlementPlan? = null, surface: CivTerrainSurface? = null): CivSettlementFrame {
        val west = xs.first() - 4
        val east = xs.last() + 4
        val north = zs.first() - 4
        val south = zs.last() + 4
        val walls = ArrayList<CivBox>()
        val gates = ArrayList<CivSettlementGate>()
        fun side(number: Int, fixed: Int, cuts: List<Int>) {
            val horizontal = number % 2 == 0
            fun range(start: Int, end: Int, margin: Int): CivBox =
                if (horizontal) box(start, fixed - margin, end, fixed + margin)
                else box(fixed - margin, start, fixed + margin, end)
            var cursor = if (horizontal) west - 1 else north + 2
            for (p in cuts) {
                walls += range(cursor, p - 3, 1)
                val center = if (horizontal) point(p, fixed) else point(fixed, p)
                gates += CivSettlementGate(number, center, range(p - 2, p + 2, 2))
                cursor = p + 3
            }
            walls += range(cursor, if (horizontal) east + 1 else south - 2, 1)
        }
        side(1, east, listOf(zs[1], cross))
        side(2, south, listOf(xs[1], xs[2]))
        side(3, west, listOf(zs[1], cross))
        side(0, north, listOf(CivsGridStreets.northGate(grid)))
        val streets = grid.posad?.map { CivSettlementStreet(point(it.x, it.z), point(it.endX, it.endZ)) } ?: buildList {
            add(CivSettlementStreet(point(west, cross), point(east, cross)))
            add(CivSettlementStreet(point(xs[1], cross), point(xs[1], south)))
            for (v in zs) if (v != cross) add(CivSettlementStreet(point(xs.first(), v), point(xs.last(), v)))
            for (u in xs) add(CivSettlementStreet(point(u, zs.first()), point(u, if (u == xs[1]) cross else zs.last())))
        }
        val passages = if (adopted == null) gates else adopted.gates.mapIndexed { i, passage ->
            CivSettlementGate(requireNotNull(adopted.gateSides)[i], CivPosition((passage.min.x + passage.max.x) / 2,
                exit.y, (passage.min.z + passage.max.z) / 2), passage)
        }
        val contour = adopted?.walls ?: if (grid.posad != null && surface != null)
            CivsPosadWall.plan(hall, grid, surface, requireNotNull(network).cells) else null
        return CivSettlementFrame(origin, hall.rotation, CivsQuarterPacking.HALF, box(west, north, east, south),
            box(-7, 1, 7, cross + 2), passages, contour ?: walls, streets, posad = grid.posad != null)
    }

    private val gateAxes by lazy(LazyThreadSafetyMode.NONE) {
        frame(exit).gates.map { it.center to ((it.side + hall.rotation / 90) % 2 != 0) }
    }

    // Both future garden landings share the court before the first order. Do not send a
    // five-high embankment across dry low ground solely because the hall sits on a knoll.
    fun foundingCourt(surface: CivTerrainSurface, court: Int, grade: CivsBlockGrade, changed: () -> Unit): Int {
        var high = Int.MIN_VALUE
        for (sign in listOf(-1, 1)) for (lane in -1..1) {
            val p = point(sign * CivsHallGarden.offset(hall, sign), cross + lane)
            val col = surface.at(p.x, p.z) ?: return court
            if (!col.loaded || !col.natural || col.waterTopY != null || col.dirtPath) return court
            high = maxOf(high, col.groundY + 1)
        }
        if (court - high < 4) return court
        val lower = maxOf(exit.y - 3, court - 3, high + 2)
        if (lower >= court) return court
        // The first forester and quarry must extend these exact landings after the hut.
        for (sign in listOf(-1, 1)) {
            val p = point(sign * CivsHallGarden.offset(hall, sign), cross)
            if (!grade.canLeaveGarden(p, sign * front.z, -sign * front.x, lower)) return court
        }
        courtLandings(grade, lower)
        changed()
        return lower
    }

    private fun courtLandings(grade: CivsBlockGrade, court: Int) {
        grade.landing(point(0, cross), court)
        for (sign in listOf(-1, 1)) grade.landing(point(sign * CivsHallGarden.offset(hall, sign), cross), court)
    }

    fun grade(surface: CivTerrainSurface, court: Int): CivsBlockGrade = grade(surface, court, null)

    fun grade(surface: CivTerrainSurface, court: Int, founding: (() -> Unit)?): CivsBlockGrade {
        val result = CivsBlockGrade(surface) { route ->
            gateAxes.firstNotNullOfOrNull { (center, alongX) -> CivsGateCrossing.find(route, center, alongX) }
        }
        if (grid.posad == null) for (x in xs) for (z in zs) result.landing(point(x, z))
        else network?.junctions { x, z -> result.landing(point(x, z)) }
        courtLandings(result, court)
        val heights = IntArray(9)
        for (p in grid.lots) {
            val link = grid.links.firstOrNull { it.x in p.minX - 1..p.maxX + 1 && it.z in p.minZ - 1..p.maxZ + 1 } ?: continue
            val x = link.x
            val z = link.z
            var lowest = Int.MAX_VALUE
            var count = 0
            for (a in intArrayOf(p.minX, (p.minX + p.maxX) / 2, p.maxX)) {
                for (b in intArrayOf(p.minZ, (p.minZ + p.maxZ) / 2, p.maxZ)) {
                    val q = point(a, b)
                    val col = surface.columns[civsTerrainKey(q.x, q.z)] ?: continue
                    if (col.loaded) {
                        lowest = minOf(lowest, col.groundY + 1)
                        if (col.natural && col.waterTopY == null) heights[count++] = col.groundY + 1
                    }
                }
            }
            val u = if (grid.posad != null) link.viaX else if (p.turn % 2 == 0) x else xs[p.district % 3 + if (p.turn == 3) 1 else 0]
            val v = if (grid.posad != null) link.viaZ else if (p.turn % 2 != 0) z else zs[p.district / 3 + if (p.turn == 0) 1 else 0]
            val entry = point(u, v)
            // A low rear corner of an unsurveyed home must not sink both doorways into a hillside.
            // Keep the original cap unless both verges rise. At most four samples may need two blocks of fill.
            var ceiling = lowest
            val hut = p.type == BuildingType.BUILDER_HUT && founding != null
            if ((p.type == BuildingType.HOUSE || hut) && count == heights.size) {
                val dx = if (p.turn % 2 == 0) front.x else front.z
                val dz = if (p.turn % 2 == 0) front.z else -front.x
                fun verge(sign: Int): Int {
                    val col = surface.at(entry.x + sign * 2 * dx, entry.z + sign * 2 * dz)
                    return if (col != null && col.loaded && col.natural && col.waterTopY == null) col.groundY + 1 else lowest
                }
                val bank = minOf(verge(-1), verge(1))
                if (bank > lowest) {
                    java.util.Arrays.sort(heights)
                    if (!hut || minOf(bank, heights[4]) >= lowest + 3) {
                        ceiling = minOf(bank, heights[4], lowest + 2)
                        if (hut) founding.invoke()
                    }
                }
            }
            result.landing(entry, ceiling)
        }
        return result
    }

    private fun matches(lot: CivTownLot, b: CivBuilding): Boolean {
        val a = box(lot.minX, lot.minZ, lot.maxX, lot.maxZ)
        return b.bounds.min.x == a.min.x && b.bounds.max.x == a.max.x &&
            b.bounds.min.z == a.min.z && b.bounds.max.z == a.max.z
    }

    fun isQuarterGarden(b: CivBuilding) = grid.parks.any { lot -> matches(lot, b) &&
        b.rotation == (hall.rotation + lot.turn * 90) % 360 && b.schematicId == CivsTownGreen.template(lot).schematicId }

    // Only already occupied districts earn a park. A rejected plot never takes
    // a house slot and does not hold up the next ordinary order.
    fun remainingParks(plots: List<CivSettlementPlot>, paid: Set<Long>): List<CivTownLot> = grid.parks.filter { park ->
        val door = CivsGridStreets.frontage(grid, park, -CivsTownGreen.template(park).bounds.min.x)
        val junction = point(door.u, door.v)
        if (civsTerrainKey(junction.x, junction.z) !in paid) return@filter false
        available(park, plots) && (park.district == 4 || grid.lots.any { lot ->
            lot.district == park.district && plots.any { it.building.type == lot.type && matches(lot, it.building) }
        })
    }

    private fun available(lot: CivTownLot, plots: List<CivSettlementPlot>): Boolean {
        val area = box(lot.minX, lot.minZ, lot.maxX, lot.maxZ)
        return plots.none { CivsAutonomousGeometry.overlaps(area, it.envelope, 2) }
    }

    fun workshopLots(type: BuildingType, size: CivsQuarterPacking.Size, plots: List<CivSettlementPlot>,
        frame: CivSettlementFrame? = null) =
        (if (grid.posad != null) CivsPosad.workshops(hall, grid, type, size)
            else CivsQuarterPacking.openFrontages(grid, type, size)).filter { lot ->
            if (!available(lot, plots)) return@filter false
            if (frame == null) return@filter true
            val area = box(lot.minX, lot.minZ, lot.maxX, lot.maxZ)
            civsTerrainKey(area.min.x, area.min.z) in frame.interior &&
                frame.wallObstacles.none { CivsAutonomousGeometry.overlaps(area, it, 2) } &&
                frame.gates.none { CivsAutonomousGeometry.overlaps(area, it.passage, 2) }
        }

    fun address(lot: CivTownLot, building: CivBuilding): Address {
        val door = CivsGridStreets.frontage(grid, lot, -building.bounds.min.x)
        return Address(point(door.x, door.z), (hall.rotation / 90 + lot.turn) % 4, door, lot.district)
    }

    class Address(val entry: CivPosition, val turns: Int, val door: CivsGridStreets.Door, val district: Int)
    fun addresses(current: CivBuilding, future: CivBuilding, occurrence: Int,
        plots: List<CivSettlementPlot> = emptyList()): List<Address> = buildList {
        val type = current.type
        fun site(d: CivsGridStreets.Door, turn: Int, district: Int = -1) {
            add(Address(point(d.x, d.z), (hall.rotation / 90 + turn) % 4, d, district))
        }
        when (type) {
            BuildingType.DECORATION -> {
                val sign = occurrence * 2 - 1
                val x = sign * CivsHallGarden.offset(hall, sign)
                site(CivsGridStreets.Door(x, cross - 3, x, cross, true), 0)
            }
            BuildingType.PLAN_BOARD -> site(CivsGridStreets.Door(0, cross + 2, 0, cross, true), 2)
            BuildingType.FORESTER, BuildingType.QUARRY, BuildingType.FARM -> {
                val turn = when (type) {
                    BuildingType.FORESTER -> 3
                    BuildingType.QUARRY -> 1
                    else -> if (occurrence > 1) 0 else 2
                }
                val door = CivsGridStreets.outside(grid, type, occurrence)
                // A few authored vegetable beds extend past the front wall.
                // Keep the entire field clear of the gate and its two shoulders.
                val projection = if (type != BuildingType.FARM) 0 else
                    maxOf(CivsWorksiteLayouts.fieldBounds(current)?.max?.z ?: -1,
                        CivsWorksiteLayouts.fieldBounds(future)?.max?.z ?: -1, -1) + 1
                val z = door.z + if (turn == 2) projection else -projection
                site(if (projection == 0) door else CivsGridStreets.Door(door.x, z, door.u, z, false), turn)
            }
            else -> {
                val left = current.entrance.x - minOf(current.bounds.min.x, future.bounds.min.x)
                val width = maxOf(current.bounds.max.x, future.bounds.max.x) - current.entrance.x + left + 1
                val depth = current.entrance.z - minOf(current.bounds.min.z, future.bounds.min.z)
                val lots = if (type in CivsAutonomy.consumers && grid.lots.none { it.type == type })
                    workshopLots(type, CivsQuarterPacking.Size(width, depth, left), plots) else grid.lots
                for (p in lots) {
                    if (p.type != type) continue
                    val horizontal = p.turn % 2 == 0
                    if (p.maxX - p.minX + 1 != (if (horizontal) width else depth) ||
                        p.maxZ - p.minZ + 1 != (if (horizontal) depth else width)) continue
                    site(CivsGridStreets.frontage(grid, p, left), p.turn, p.district)
                }
            }
        }
    }

    // A garden may use the streets that already serve houses, without
    // fixing their elevation before the homes have been surveyed.
    fun walkToGarden(line: List<CivPosition>, paid: Set<Long>, planned: Map<Long, CivPosition>): Boolean {
        for (i in 0 until line.size - 2) {
            val p = line[i]
            val key = civsTerrainKey(p.x, p.z)
            if (key !in paid && key !in planned) return false
        }
        return true
    }

    /** Project a fixed SITE back onto its approved street, even after a cold restart. */
    fun approaches(target: CivBuilding): Sequence<List<CivPosition>> {
        val dx = target.entrance.x - exit.x
        val dz = target.entrance.z - exit.z
        val x = dx * front.z - dz * front.x
        val z = dx * front.x + dz * front.z
        val turn = Math.floorMod(target.rotation - hall.rotation, 360) / 90
        val exterior = target.type in CivsSettlementLayout.exteriorTypes
        val distance = when {
            exterior -> 0
            target.schematicId == CivsHallGarden.ID -> 3
            else -> 2
        }
        val u = x + when (turn) { 1 -> -distance; 3 -> distance; else -> 0 }
        val v = z + when (turn) { 0 -> distance; 2 -> -distance; else -> 0 }
        val alongX = if (exterior) target.type != BuildingType.FARM else turn % 2 == 0
        if (grid.posad == null && (if (alongX) v !in zs else u !in xs)) return emptySequence()
        return walks(Address(target.entrance, target.rotation / 90, CivsGridStreets.Door(x, z, u, v, alongX), -1))
    }

    // A journalled street graph takes precedence over the original rectangle routes.
    fun walks(address: Address): Sequence<List<CivPosition>> {
        val d = address.door
        network?.let { return it.walks(d, ::point) }
        val u = d.u
        val v = d.v
        val preferred = grid.links.firstOrNull { it.x == d.x && it.z == d.z }
        return d.choices(grid).sortedBy { it != preferred }.asSequence().map { link ->
            val a = link.viaX
            val b = link.viaZ
            val route = ArrayList<CivPosition>(d.length(a, b))
            var lastX = 0
            var lastZ = 0
            route += exit
            fun to(ex: Int, ez: Int) {
                require(ex == lastX || ez == lastZ)
                while (lastX != ex || lastZ != ez) {
                    lastX += ex.compareTo(lastX)
                    lastZ += ez.compareTo(lastZ)
                    route += point(lastX, lastZ)
                }
            }
            to(0, cross)
            to(a, cross)
            to(a, b)
            to(u, b)
            to(u, v)
            to(d.x, d.z)
            route
        }
    }
}
