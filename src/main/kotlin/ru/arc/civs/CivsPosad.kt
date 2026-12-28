package ru.arc.civs

import ru.arc.civs.CivsQuarterPacking.Size
import kotlin.math.abs
import kotlin.random.Random

/**
 * One detached founding survey. The four outer coordinates delimit the working area and its
 * seven exits. Inside, lots can face any street, including a bend or a short branch. No
 * district boundary is a building constraint. Keep every accepted axis and parcel on reload.
 */
internal class CivsPosad private constructor(private val hall: CivBuilding, private val frame: CivTownGrid,
    private val surface: CivTerrainSurface?) {
    private val front = CivsAutonomousGeometry.frontage(hall)
    private val exit = hall.entrance
    private val west = frame.x.first()
    private val east = frame.x.last()
    private val north = frame.z.first()
    private val south = frame.z.last()
    private val cross = CivsTownStreets.CROSS
    private val left = frame.x[1]
    private val right = frame.x[2]
    private val rear = frame.z[1]
    private val middle = CivsGridStreets.northGate(frame)
    private val random = Random(exit.x * 73471 xor exit.z * 91283 xor hall.rotation)
    private val terrain = IntArray(SIDE * SIDE)
    private val blocked = IntArray(SIDE * SIDE)
    private val impassable = BooleanArray(SIDE * SIDE)
    private val permanent = mutableListOf<CivTownLot>()
    private fun index(x: Int, z: Int) = (z + 80) * SIDE + x + 80

    init {
        // Summed areas make candidate footprint checks independent of schematic volume.
        for (z in north..south) for (x in west..east) {
            val p = surface?.at(exit.x + x * front.z + z * front.x, exit.z - x * front.x + z * front.z)
            val i = index(x, z)
            val bad = surface != null && (p == null || !p.loaded || !p.natural || p.waterTopY != null || p.dirtPath)
            // The surveyed gate foundation can carry water only within its straight apron.
            val apron = (z == cross || z == rear) && (x <= west + 2 || x >= east - 2) ||
                x == middle && z <= north + 2 || (x == left || x == right) && z >= south - 2
            impassable[i] = bad && !(apron && p != null && p.loaded && p.openWater())
            terrain[i] = p?.groundY ?: exit.y - 1
            blocked[i] = blocked[i - 1] + blocked[i - SIDE] - blocked[i - 1 - SIDE] + if (bad) 1 else 0
        }
        fun localX(p: CivPosition) = (p.x - exit.x) * front.z - (p.z - exit.z) * front.x
        fun localZ(p: CivPosition) = (p.x - exit.x) * front.x + (p.z - exit.z) * front.z
        val a = hall.bounds.min
        val b = hall.bounds.max
        fun keep(x: Int, z: Int, u: Int, v: Int) {
            permanent += CivTownLot(BuildingType.DECORATION, 4, x, z, u, v, 0)
        }
        keep(minOf(localX(a), localX(b)), minOf(localZ(a), localZ(b)), maxOf(localX(a), localX(b)), 0)
        for (sign in listOf(-1, 1)) {
            val x = sign * CivsHallGarden.offset(hall, sign)
            keep(x - 3, -7, x + 3, 4)
        }
        keep(-8, 0, 8, maxOf(17, CivsTownStreets.COURT_END))
    }

    private fun supportsCourt(a: Int, b: Int, c: Int, d: Int): Boolean {
        val floor = terrain[index(0, cross)]
        val volume = (c - a + 1) * (d - b + 1)
        var fill = 0
        for (z in b..d) for (x in a..c) {
            fill += maxOf(0, floor - terrain[index(x, z)])
            if (fill > volume) return false
        }
        return true
    }

    private fun count(sum: IntArray, x: Int, z: Int, u: Int, v: Int) =
        sum[index(u, v)] - sum[index(x - 1, v)] - sum[index(u, z - 1)] + sum[index(x - 1, z - 1)]

    // Keep an approach to a side gate even when a pond cuts the only through street.
    // Avoid the hall, its gardens and the board. A branch crossing the bend must remain attached.
    private fun bypass(roads: List<CivPosadLane>): List<CivPosadLane>? {
        val result = mutableListOf<CivPosadLane>()
        for (s in roads) {
            var start = east + 1
            var end = west - 1
            s.cells { x, z ->
                if (impassable[index(x, z)]) {
                    start = minOf(start, x)
                    end = maxOf(end, x)
                }
            }
            if (start > end) {
                result += s
                continue
            }
            if (s.x != west || s.endX != east || s.z != s.endZ) return null
            val a = start - 3
            val b = end + 3
            val row = s.z
            if (a <= west || b >= east || row == cross && a <= right && b >= left) return null
            val offset = (3..16).firstNotNullOfOrNull { d ->
                listOf(row - d, row + d).firstOrNull { z ->
                    z in north + 2..south - 2 &&
                        count(blocked, a - 1, z - 1, b + 1, z + 1) == 0 &&
                        count(blocked, a - 1, minOf(z, row) - 1, a + 1, maxOf(z, row) + 1) == 0 &&
                        count(blocked, b - 1, minOf(z, row) - 1, b + 1, maxOf(z, row) + 1) == 0 &&
                        permanent.none { it.minX <= b + 2 && it.maxX >= a - 2 &&
                            it.minZ <= maxOf(row, z) + 2 && it.maxZ >= minOf(row, z) - 2 }
                }
            } ?: return null
            result += CivPosadLane(west, row, a, row)
            result += CivPosadLane(a, row, a, offset)
            result += CivPosadLane(a, offset, b, offset)
            result += CivPosadLane(b, offset, b, row)
            result += CivPosadLane(b, row, east, row)
        }
        if (result.size != roads.size && !connectedStreets(result)) return null
        return result
    }

    private fun roads(): List<CivPosadLane> = buildList {
        fun lane(x: Int, z: Int, u: Int, v: Int) {
            if (x != u || z != v) add(CivPosadLane(x, z, u, v))
        }
        fun branch(x: Int, z: Int, end: Int) {
            val sign = end.compareTo(x)
            var last = x
            while (last != end && !impassable[index(last + sign, z)]) last += sign
            if (abs(last - x) >= 5) lane(x, z, last, z)
        }
        // Keep the square, hall garden and the straight approaches at the gates intact.
        lane(west, cross, east, cross)
        lane(west, rear, east, rear)
        lane(middle, rear, middle, north)
        for ((side, gate) in listOf(-1 to left, 1 to right)) {
            val edge = if (side < 0) west else east
            val offset = CivsHallGarden.offset(hall, side) + 6
            val upper = side * random.nextInt(offset, maxOf(offset + 1, abs(edge) - 17))
            lane(upper, cross, upper, rear)
            val bend = random.nextInt(cross + 20, south - 12)
            val lower = side * random.nextInt(13, maxOf(14, abs(edge) - 19))
            val axis = if (abs(lower - gate) < 6) gate else lower
            lane(axis, cross, axis, bend)
            lane(axis, bend, gate, bend)
            lane(gate, bend, gate, south)
            // Back lanes serve the deeper hillside plots. They need not meet across the town.
            val spur = if (side < 0) minOf(axis, gate) else maxOf(axis, gate)
            branch(spur, bend, edge - side * random.nextInt(6, 14))
            if (abs(upper - edge) >= 25 && rear + 13 < cross - 10) {
                val row = random.nextInt(rear + 13, cross - 10)
                branch(upper, row, edge - side * random.nextInt(5, 15))
            }
        }
    }

    private inner class Sketch(val lanes: List<CivPosadLane>) {
        private val streets = IntArray(SIDE * SIDE)
        private val used = permanent.toMutableList()
        val lots = mutableListOf<CivTownLot>()
        val parks = mutableListOf<CivTownLot>()
        var penalty = 0
        private val frontages = mutableListOf<Face>()

        init {
            for (lane in lanes) {
                val horizontal = lane.z == lane.endZ
                lane.cells { x, z ->
                    val i = index(x, z)
                    if (streets[i] == 0) {
                        streets[i] = 1
                        if (count(blocked, maxOf(west, x - 1), maxOf(north, z - 1),
                                minOf(east, x + 1), minOf(south, z + 1)) != 0) penalty += 1000
                        if (if (horizontal) x < east else z < south)
                            penalty += abs(terrain[i] - terrain[i + if (horizontal) 1 else SIDE]).coerceAtMost(12)
                    }
                    val turn = if (horizontal) 0 else 1
                    frontages += Face(x, z, turn)
                    frontages += Face(x, z, turn + 2)
                }
            }
            for (z in north..south) for (x in west..east) {
                val i = index(x, z)
                streets[i] += streets[i - 1] + streets[i - SIDE] - streets[i - 1 - SIDE]
            }
        }

        fun openings(type: BuildingType, s: Size, all: MutableList<CivTownLot>? = null, market: Boolean = false, avenue: Boolean = false): CivTownLot? {
            var best = Int.MAX_VALUE
            var pick: CivTownLot? = null
            for ((x, z, turn) in frontages) {
                if (avenue && (z != cross || turn % 2 != 0)) continue
                // Leave two steps to the door and a block of elevation margin.
                if (x * x + z * z > (REACH - 3) * (REACH - 3)) continue
                val a = when (turn) { 0 -> x - s.door; 1 -> x + 3; 2 -> x + s.door - s.width + 1; else -> x - 2 - s.depth }
                val b = when (turn) { 0 -> z - 2 - s.depth; 1 -> z - s.door; 2 -> z + 3; else -> z + s.door - s.width + 1 }
                val c = a + (if (turn % 2 == 0) s.width else s.depth) - 1
                val d = b + (if (turn % 2 == 0) s.depth else s.width) - 1
                if (a < west + 2 || b < north + 2 || c > east - 2 || d > south - 2 ||
                    count(streets, a - 2, b - 2, c + 2, d + 2) != 0 || count(blocked, a, b, c, d) != 0) continue
                var gap = 16
                for (other in used) {
                    val distance = maxOf(other.minX - c, a - other.maxX, other.minZ - d, b - other.maxZ)
                    gap = minOf(gap, distance)
                    if (gap < 3) break
                }
                if (gap < 3) continue
                val district = (if (z < rear) 0 else if (z <= cross) 3 else 6) + (if (x < left) 0 else if (x <= right) 1 else 2)
                if (all != null) {
                    all.add(CivTownLot(type, district, a, b, c, d, turn))
                    continue
                }
                val y = terrain[index(x, z)]
                val slope = maxOf(abs(y - terrain[index(a, b)]), abs(y - terrain[index(c, b)]),
                    abs(y - terrain[index(a, d)]), abs(y - terrain[index(c, d)]))
                if (slope > CivsAutonomousTerraform.MAXIMUM_CHANGE) continue
                // The paid court and its two flanking gardens keep their level. A low
                // pad beneath this landing would require more than one full layer of fill.
                if (z == cross && abs(x) <= (if (x < 0) -left else right) &&
                    type != BuildingType.DECORATION && !supportsCourt(a, b, c, d)) continue
                val distance = abs(x) + abs(z - cross)
                val location = when (type) {
                    BuildingType.GUARD_TOWER -> minOf(x - west, east - x, z - north, south - z) * 4
                    BuildingType.TAVERN, BuildingType.BUILDER_HUT, BuildingType.DECORATION -> distance * 3
                    BuildingType.BLACKSMITH, BuildingType.CRUSHER, BuildingType.SMELTERY -> abs(distance - 62)
                    else -> distance
                }
                val value = location + 12 * slope * slope + 5 * gap + random.nextInt(14)
                if (value < best) {
                    best = value
                    pick = CivTownLot(type, district, a, b, c, d, turn, market = if (market) true else null)
                }
            }
            if (pick != null) {
                used += pick
                if (type == BuildingType.DECORATION) parks += pick else lots += pick
                penalty += best
            }
            return pick
        }

        fun retain(base: CivTownGrid, sizes: Map<BuildingType, Size>): Boolean {
            val displaced = mutableListOf<BuildingType>()
            for (p in base.lots) {
                if (count(blocked, p.minX, p.minZ, p.maxX, p.maxZ) != 0) displaced += p.type
                else {
                    used += p
                    lots += p
                }
            }
            if (!displaced.all { openings(it, sizes.getValue(it)) != null }) return false
            // A remote home may be requested before the second warehouse is built.
            // Send the first depot to the flank outside the hall's delivery radius.
            val remote = lots.filter { it.type == BuildingType.HOUSE }.map {
                CivsGridStreets.frontage(frame, it, sizes.getValue(it.type).door)
            }.filter { it.x * it.x + it.z * it.z > REACH * REACH }
            if (remote.isNotEmpty()) {
                val depots = lots.indices.filter { lots[it].type == BuildingType.WAREHOUSE }
                val supply = depots.maxByOrNull { i ->
                    val door = CivsGridStreets.frontage(frame, lots[i], sizes.getValue(BuildingType.WAREHOUSE).door)
                    remote.count {
                        val dx = it.x - door.x
                        val dz = it.z - door.z
                        dx * dx + dz * dz <= REACH * REACH
                    }
                }
                if (supply != null) java.util.Collections.swap(lots, depots.first(), supply)
            }
            return true
        }

        fun market() {
            val size = Size(CivsMarketRow.WIDTH, CivsMarketRow.DEPTH, CivsMarketRow.WIDTH / 2)
            openings(BuildingType.DECORATION, size, market = true, avenue = true)
                ?: openings(BuildingType.DECORATION, size, market = true)
        }

        fun workshops(type: BuildingType, size: Size): List<CivTownLot> {
            used += frame.lots
            return buildList { openings(type, size, this) }.distinct()
        }
    }

    // Large schools and depots can leave just enough space for two exact rows of homes.
    // Keep that packing, but stop the outer streets at the last actual door on each side.
    private fun compact(base: CivTownGrid, sizes: Map<BuildingType, Size>): Sketch? {
        val axes = frame.x.map { CivPosadLane(it, north, it, south) } +
            frame.z.map { CivPosadLane(west, it, east, it) }
        val packed = Sketch(axes)
        if (!packed.retain(base, sizes)) return null
        val full = packedGrid(packed)
        val doors = packed.lots.map { CivsGridStreets.frontage(full, it, sizes.getValue(it.type).door) }
        val streets = buildList {
            add(CivPosadLane(west, cross, east, cross))
            add(CivPosadLane(west, rear, east, rear))
            for (x in frame.x) {
                val served = doors.filter { it.u == x }.map { it.v }
                val start = if (x == middle) north else minOf(rear, served.minOrNull() ?: rear)
                val end = if (x == left || x == right) south else maxOf(cross, served.maxOrNull() ?: cross)
                add(CivPosadLane(x, start, x, end))
            }
            for (z in listOf(north, south)) for (x in doors.filter { it.v == z }.map { it.u }) {
                val start = if (z == north) middle else if (abs(left - x) <= abs(right - x)) left else right
                if (x != start) add(CivPosadLane(start, z, x, z))
            }
        }
        // Never narrow the reserved approaches when adding gardens.
        if (streets.size > 40) return null
        for (lane in streets) {
            var closed = false
            lane.cells { x, z -> if (impassable[index(x, z)]) closed = true }
            if (closed) return null
        }
        return Sketch(streets).apply {
            check(retain(full, sizes))
            market()
        }
    }

    private fun packedGrid(plan: Sketch) = frame.copy(lots = plan.lots.toList(),
        parks = plan.parks.toList(), posad = plan.lanes)

    private fun settle(types: List<BuildingType>, sizes: Map<BuildingType, Size>, base: CivTownGrid): CivTownGrid? {
        var winner: Sketch? = null
        // Bounded alternatives vary the street tree, not the contents of the catalogue.
        trials@ for (trial in 0 until 32) {
            if (trial >= 12 && winner != null) break
            val plan = Sketch(bypass(roads()) ?: continue)
            // A market beside the main street can open as soon as its shared road has been paid.
            if (trial < 10) plan.market()
            if (plan.parks.isEmpty()) plan.penalty += 500
            for (type in types) if (plan.openings(type, sizes.getValue(type)) == null) continue@trials
            if (winner == null || plan.penalty < winner.penalty) winner = plan
        }
        val best = winner ?: compact(base, sizes) ?: return null
        if (best.parks.isEmpty()) best.market()
        for (side in listOf(14, 11, 10, 9)) best.openings(BuildingType.DECORATION, Size(side, 10, side / 2))
        val town = packedGrid(best)
        return town.copy(links = town.lots.map {
            val d = CivsGridStreets.frontage(town, it, sizes.getValue(it.type).door)
            CivTownLink(d.x, d.z, d.u, d.v)
        })
    }

    private data class Face(val x: Int, val z: Int, val turn: Int)

    companion object {
        private const val SIDE = 161
        private const val REACH = CivsRules.MAX_WORK_ROUTE_DISTANCE

        fun workshops(hall: CivBuilding, grid: CivTownGrid, type: BuildingType, size: Size) =
            CivsPosad(hall, grid, null).Sketch(requireNotNull(grid.posad)).workshops(type, size)

        fun plan(hall: CivBuilding, sizes: Map<BuildingType, Size>, surface: CivTerrainSurface,
            base: CivTownGrid): CivTownGrid? {
            val types = CivsAutonomy.completeProfile.filterNot { it == BuildingType.TOWN_HALL ||
                it == BuildingType.PLAN_BOARD || it in CivsSettlementLayout.exteriorTypes }
            if (types.any { it !in sizes } || CivsSettlementLayout.exteriorTypes.any { it !in sizes }) return null
            // The exterior jobs, hall and five-block gate aprons keep the catalogue's proven reach.
            if (base.z.last() < 42) return null
            val axes = CivTownGrid(base.x, base.z, emptyList())
            val order = types.sortedByDescending {
                when (it) {
                    BuildingType.BUILDER_HUT -> 10000
                    BuildingType.TAVERN -> 9000
                    else -> sizes.getValue(it).let { s -> s.width * s.depth }
                }
            }
            return CivsPosad(hall, axes, surface).settle(order, sizes, base)
        }
    }
}
