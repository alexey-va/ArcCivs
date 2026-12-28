package ru.arc.civs

import kotlin.math.abs

/** Local axes in the hall's coordinate system, and uncommitted lot preferences.
 * The built plots and their signed receipts remain authoritative. */
data class CivTownGrid(val x: List<Int>, val z: List<Int>, val lots: List<CivTownLot>,
    val links: List<CivTownLink> = emptyList(), val houseSource: String? = null,
    val parks: List<CivTownLot> = emptyList(), val posad: List<CivPosadLane>? = null) {

    /** Limits for an untrusted, possibly incomplete journal. All coordinates
     * are local to the hall door. Old towns have no grid at all. */
    internal fun validate() {
        fun axes(values: List<Int>): Boolean {
            if (values.size != 4) return false
            for (i in values.indices) if (values[i] !in -72..72 || i > 0 && values[i] - values[i - 1] < 20) return false
            return true
        }
        require(axes(x) && axes(z) && x[1] < 0 && x[2] > 0 && z[1] < 0 && z[2] == CivsTownStreets.CROSS)
        require(lots.size in 1..CivsRules.MAX_BUILDINGS && parks.size <= CivsTownGreen.LIMIT &&
            links.size <= lots.size + 7 && (houseSource == null || houseSource.length <= 384 && houseSource.startsWith("civs/v2/")))
        if (posad != null) {
            require(posad.size in 2..40 && links.size == lots.size)
            for (s in posad) require(s.x in x.first()..x.last() && s.endX in x.first()..x.last() &&
                s.z in z.first()..z.last() && s.endZ in z.first()..z.last() &&
                (s.x == s.endX) != (s.z == s.endZ))
            require(parks.count { it.market == true } <= 1)
            validateStreets(posad)
        } else for (link in links) require(link.x in -96..96 && link.z in -96..96 &&
            link.viaZ in z && (link.viaX in x || link.viaZ == CivsTownStreets.CROSS && link.viaX == link.x))
        for (i in 0 until lots.size + parks.size) {
            val garden = i >= lots.size
            val lot = if (garden) parks[i - lots.size] else lots[i]
            val id = lot.district
            require(id in 0..8 && lot.turn in 0..3 && lot.minX <= lot.maxX && lot.minZ <= lot.maxZ)
            if (posad == null) require(lot.minX >= x[id % 3] + 3 && lot.maxX <= x[id % 3 + 1] - 3 &&
                lot.minZ >= z[id / 3] + 3 && lot.maxZ <= z[id / 3 + 1] - 3)
            else {
                require(lot.minX >= x.first() + 2 && lot.maxX <= x.last() - 2 &&
                    lot.minZ >= z.first() + 2 && lot.maxZ <= z.last() - 2)
                if (!garden) {
                    val door = links[i]
                    val left = when (lot.turn) {
                        0 -> door.x - lot.minX
                        1 -> door.z - lot.minZ
                        2 -> lot.maxX - door.x
                        else -> lot.maxZ - door.z
                    }
                    val span = if (lot.turn % 2 == 0) lot.maxX - lot.minX else lot.maxZ - lot.minZ
                    require(left in 0..span)
                    val d = CivsGridStreets.frontage(this, lot, left)
                    require(door.x == d.x && door.z == d.z && door.viaX == d.u && door.viaZ == d.v)
                }
            }
            if (lot.market == true) require(posad != null && garden &&
                lot.maxX - lot.minX + 1 == (if (lot.turn % 2 == 0) CivsMarketRow.WIDTH else CivsMarketRow.DEPTH) &&
                lot.maxZ - lot.minZ + 1 == (if (lot.turn % 2 == 0) CivsMarketRow.DEPTH else CivsMarketRow.WIDTH))
            if (garden) require(lot.type == BuildingType.DECORATION &&
                CivsQuarterGarden.valid(lot.maxX - lot.minX + 1, lot.maxZ - lot.minZ + 1, 0))
            else require((posad != null || id != 4) && lot.type in CivsAutonomy.plotTypes)
        }
    }
}
data class CivTownLot(val type: BuildingType, val district: Int, val minX: Int, val minZ: Int,
    val maxX: Int, val maxZ: Int, val turn: Int, val market: Boolean? = null)

internal object CivsQuarterPacking {
    const val HALF = 72
    private val businesses = CivsAutonomy.completeProfile.filterNot {
        it == BuildingType.TOWN_HALL || it == BuildingType.HOUSE || it == BuildingType.PLAN_BOARD ||
            it in CivsSettlementLayout.exteriorTypes
    }
    private const val HOMES = CivsAutonomy.HOUSE_COUNT
    private val civic = CivTownLot(BuildingType.PLAN_BOARD, 7, -5, 11, 5, 13, 2)
    private class Block(val id: Int, val x: Int, val z: Int, val endX: Int, val endZ: Int) {
        val width = endX - x
        val depth = endZ - z
        val lots = ArrayList<CivTownLot>(6)
        var homes = emptyList<CivTownLot>()
        var residential = false

        fun reset() {
            residential = false
            lots.clear()
            if (id == 7) lots += civic
        }

        // Two opposite frontages. A row is always two or three houses,
        // with two empty columns between their full upgrade envelopes.
        fun homes(w: Int, d: Int, lateral: Boolean, maxPerSide: Int = 3): List<CivTownLot> {
            if (id == 4 || id == 7 && !lateral) return emptyList()
            val span = if (lateral) depth else width
            val across = if (lateral) width else depth
            val skip = if (id == 7) 8 else 0
            if (across < 2 * d + 7) return emptyList()
            val n = minOf(maxPerSide, (span - skip - 3) / (w + 2))
            if (n < 2) return emptyList()
            val extra = span - w * n - 2 * (n - 1) - 5 - skip
            return buildList {
                for (j in 0..1) for (i in 0 until n) {
                    val a = 3 + skip + i * (w + 2) + extra * (i + 1) / (n + 1)
                    if (lateral) {
                        val left = if (j == 0) x + 3 else endX - 2 - d
                        add(CivTownLot(BuildingType.HOUSE, id, left, z + a, left + d - 1, z + a + w - 1,
                            if (j == 0) 1 else 3))
                    } else {
                        val top = if (j == 0) z + 3 else endZ - 2 - d
                        add(CivTownLot(BuildingType.HOUSE, id, x + a, top, x + a + w - 1, top + d - 1,
                            if (j == 0) 2 else 0))
                    }
                }
            }
        }

        fun free(a: Int, b: Int, c: Int, d: Int) = a >= x + 3 && c <= endX - 3 && b >= z + 3 && d <= endZ - 3 &&
            lots.none { a <= it.maxX + 2 && it.minX <= c + 2 && b <= it.maxZ + 2 && it.minZ <= d + 2 }
    }

    class Size(val width: Int, val depth: Int, val door: Int)
    private fun best(type: BuildingType, s: Size, blocks: List<Block>, urgent: Boolean,
        openings: MutableMap<CivTownLot, Int>? = null): CivTownLot? {
        var minimum = Int.MAX_VALUE
        var pick: CivTownLot? = null
        for (g in blocks) {
            if (g.id == 4 || g.residential) continue
            for (o in 0..3) {
                val horizontal = o % 2 == 0
                val low = (if (horizontal) g.x else g.z) + 3
                val high = (if (horizontal) g.endX else g.endZ) - 3
                val w = s.width
                val d = s.depth
                val n = g.lots.size
                for (i in 0 until 2 + 2 * n) {
                    val a = when {
                        i == 0 -> low
                        i == 1 -> high - w + 1
                        i < n + 2 -> g.lots[i - 2].let { (if (horizontal) it.maxX else it.maxZ) + 3 }
                        else -> g.lots[i - n - 2].let { (if (horizontal) it.minX else it.minZ) - 2 - w }
                    }
                    if (a < low || a + w - 1 > high) continue
                    val x = if (horizontal) a else if (o == 1) g.x + 3 else g.endX - 2 - d
                    val z = if (!horizontal) a else if (o == 2) g.z + 3 else g.endZ - 2 - d
                    val endX = x + (if (horizontal) w else d) - 1
                    val endZ = z + (if (horizontal) d else w) - 1
                    if (!g.free(x, z, endX, endZ)) continue
                    val doorX = when (o) { 0 -> x + s.door; 1 -> x - 1; 2 -> endX - s.door; else -> endX + 1 }
                    val doorZ = when (o) { 0 -> endZ + 1; 1 -> z + s.door; 2 -> z - 1; else -> endZ - s.door }
                    if (doorX * doorX + doorZ * doorZ > CivsRules.MAX_WORK_ROUTE_DISTANCE * CivsRules.MAX_WORK_ROUTE_DISTANCE)
                        continue
                    val distance = abs(doorX) + abs(doorZ - CivsTownStreets.CROSS)
                    val access = when {
                        o == 0 && g.endZ == CivsTownStreets.CROSS || o == 2 && g.z == CivsTownStreets.CROSS -> 0
                        o == 1 && g.id % 3 != 0 || o == 3 && g.id % 3 != 2 -> 4
                        else -> 8
                    }
                    val cost = if (urgent) 3 * access + distance else
                        (if (n == 0) 20 else 0) + g.width * g.depth / 100 + access + distance / 10
                    if (openings != null) {
                        openings[CivTownLot(type, g.id, x, z, endX, endZ, o)] = cost
                    } else if (cost < minimum) {
                        minimum = cost
                        pick = CivTownLot(type, g.id, x, z, endX, endZ, o)
                    }
                }
            }
        }
        return pick
    }

    /** Optional consumers may only use spare street frontages. Every future
     * upgrade and the reading square still own their full space. */
    fun openFrontages(grid: CivTownGrid, type: BuildingType, size: Size): List<CivTownLot> {
        val blocks = List(9) { i ->
            Block(i, grid.x[i % 3], grid.z[i / 3], grid.x[i % 3 + 1], grid.z[i / 3 + 1]).apply { reset() }
        }
        for (lot in grid.lots) blocks[lot.district].lots += lot
        val options = linkedMapOf<CivTownLot, Int>()
        best(type, size, blocks, true, options)
        return options.keys.sortedBy { option ->
            val lost = grid.parks.sumOf { park ->
                if (park.district == option.district && option.minX <= park.maxX + 2 && park.minX <= option.maxX + 2 &&
                    option.minZ <= park.maxZ + 2 && park.minZ <= option.maxZ + 2)
                    (park.maxX - park.minX + 1) * (park.maxZ - park.minZ + 1) else 0
            }
            lost + options.getValue(option)
        }
    }

    /** Existing plans, player schematics and old settlements keep their planning mode. */
    fun startsTownGrid(city: Settlement): Boolean {
        val hall = city.buildings.singleOrNull() ?: return false
        return city.autonomy != null && city.autonomy.plan == null && city.inventory?.mode == CivStorageMode.PHYSICAL &&
            hall.type == BuildingType.TOWN_HALL && hall.schematicId.startsWith("civs/v2/")
    }

    /** Read only the catalogue's common upgrade envelopes. No block or schematic loads. */
    fun forTown(hall: CivBuilding, style: String, catalog: CivBlueprintCatalog, surface: CivTerrainSurface? = null): CivTownGrid {
        fun CivBlueprintCatalogEntry.shape() = Size(size[0], origin[2], origin[0])
        val house = BuildingType.HOUSE
        val sizes = (businesses + CivsSettlementLayout.exteriorTypes).associateWith {
            catalog.autonomous(style, it)?.shape() ?: throw CivsRejection("blueprint-unavailable")
        }
        val preferred = catalog.autonomous(style, house) ?: throw CivsRejection("blueprint-unavailable")
        val seen = hashSetOf<Pair<Int, Int>>()
        var best: CivTownGrid? = null
        var capacity = -1
        val choices = sequenceOf(preferred) + catalog.autonomousAlternatives(style, house).asSequence()
        for (entry in choices) {
            if (!seen.add(entry.size[0] to entry.origin[2])) continue
            val shapes = sizes + (house to entry.shape())
            val candidate = plan(hall, shapes) ?: continue
            val count = candidate.lots.count { it.type == house }
            if (count > capacity) {
                best = candidate.copy(houseSource = entry.id)
                capacity = count
            }
            if (count == HOMES) {
                if (surface != null) CivsPosad.plan(hall, shapes, surface, candidate)?.let { return it.copy(houseSource = entry.id) }
                break
            }
        }
        return best?.takeIf { capacity == HOMES }
            ?: throw CivsRejection("autonomy-no-site", mapOf("stage" to "town-grid"))
    }

    // Only catalogue extents, never schematics, block reads or per-tick searches.
    fun plan(hall: CivBuilding, sizes: Map<BuildingType, Size>): CivTownGrid? {
        val h = sizes[BuildingType.HOUSE] ?: return null
        if (businesses.any { it !in sizes } || CivsSettlementLayout.exteriorTypes.any { it !in sizes }) return null
        val outward = CivsAutonomousGeometry.frontage(hall)
        fun depth(p: CivPosition) = (p.x - hall.entrance.x) * outward.x + (p.z - hall.entrance.z) * outward.z
        val north = minOf(depth(hall.bounds.min), depth(hall.bounds.max)) - 4
        fun outer(type: BuildingType) = minOf(HALF - 4, (if (type == BuildingType.QUARRY) 87 else 89) - sizes.getValue(type).depth)
        val west = maxOf(-66, 1 - outer(BuildingType.FORESTER))
        val east = 1 + outer(BuildingType.QUARRY)
        val left = -CivsHallGarden.offset(hall, -1) - 5
        val right = CivsHallGarden.offset(hall, 1) + 5
        val top = -HALF + 3
        val bottom = outer(BuildingType.FARM) - 1
        val first = minOf(north, 1 - 2 * minOf(h.width, h.depth), -28)
        val span = 2 * h.width + 7
        val back = 2 * h.depth + 7
        val cross = CivsTownStreets.CROSS
        val vertical = linkedSetOf(left to right)
        val horizontal = linkedSetOf(first, north)
        for (size in listOf(span, back)) {
            if (right - left < size) {
                vertical += right - size to right
                vertical += left to left + size
            }
            if (left - west > size) vertical += west + size to right
            if (east - right > size) vertical += left to east - size
            if (top + size <= north) horizontal += top + size
            if (cross - size <= north) horizontal += cross - size
        }
        var best: Pick? = null
        for ((a, b) in vertical) for (c in horizontal) {
            if (a - west < 21 || east - b < 21 || c - top < 20) continue
            val xs = listOf(west, a, b, east)
            val zs = listOf(top, c, cross, bottom)
            val pick = fit(h, sizes, xs, zs, best?.score ?: Int.MAX_VALUE) ?: continue
            if (best == null || pick.score < best.score) best = pick
        }
        val grid = best?.grid ?: return null
        return grid.copy(links = CivsGridStreets.connect(grid, sizes), parks = CivsTownGreen.reserve(grid, civic, hall))
    }

    private class Pick(val score: Int, val grid: CivTownGrid)

    // At the furthest corners even a straight street may lie outside the
    // town hall's delivery radius. Reserve a nearby warehouse or another block.
    private fun served(g: CivTownGrid, lots: List<CivTownLot>, sizes: Map<BuildingType, Size>): Boolean {
        val reach = CivsRules.MAX_WORK_ROUTE_DISTANCE * CivsRules.MAX_WORK_ROUTE_DISTANCE
        for (lot in lots) {
            if (lot.type != BuildingType.HOUSE) continue
            val x = maxOf(abs(lot.minX), abs(lot.maxX)) + 1
            val z = maxOf(abs(lot.minZ), abs(lot.maxZ)) + 1
            if (x * x + z * z <= reach) continue
            val door = CivsGridStreets.frontage(g, lot, sizes.getValue(lot.type).door)
            if (door.x * door.x + door.z * door.z <= reach) continue
            if (lots.none { other ->
                if (other.type != BuildingType.WAREHOUSE) return@none false
                val depot = CivsGridStreets.frontage(g, other, sizes.getValue(other.type).door)
                val dx = door.x - depot.x
                val dz = door.z - depot.z
                dx * dx + dz * dz <= reach
            }) return false
        }
        return true
    }

    private fun fit(h: Size, sizes: Map<BuildingType, Size>, xs: List<Int>, zs: List<Int>, limit: Int): Pick? {
        val axes = CivTownGrid(xs, zs, emptyList())
        val blocks = List(9) { i ->
            Block(i, xs[i % 3], zs[i / 3], xs[i % 3 + 1], zs[i / 3 + 1]).also {
                it.homes = listOf(it.homes(h.width, h.depth, false), it.homes(h.width, h.depth, true)).maxBy { homes -> homes.size }
            }
        }
        val roomy = blocks.filter { it.homes.isNotEmpty() }
        val area = compareByDescending<BuildingType> { sizes.getValue(it).let { s -> s.width * s.depth } }
        val orders = listOf(businesses.sortedWith(area), businesses.take(2) + businesses.drop(2).sortedWith(area))
        var score = limit
        var result: List<CivTownLot>? = null
        val work = ArrayList<CivTownLot>(32)
        val groups = (0 until (1 shl roomy.size)).filter { Integer.bitCount(it) <= 4 }
            .sortedByDescending { Integer.bitCount(it) }
        for (mask in groups) {
            val capacity = roomy.indices.sumOf { if (mask and (1 shl it) != 0) roomy[it].homes.size else 0 }
            if (capacity > HOMES + 2 || (HOMES - capacity) * 10000 >= score) continue
            for (order in orders) {
                blocks.forEach { it.reset() }
                work.clear()
                var trim = capacity > HOMES
                for (i in roomy.indices) {
                    if (mask and (1 shl i) == 0) continue
                    val b = roomy[i]
                    b.residential = true
                    if (trim && b.homes.size == 6) {
                        work += b.homes(h.width, h.depth, b.homes.first().turn % 2 == 1, 2)
                        trim = false
                    } else work += b.homes
                }
                val extra = HOMES - work.size
                var failed = false
                var cost = 0
                for (i in 0 until order.size + extra) {
                    val type = order.getOrNull(i) ?: BuildingType.HOUSE
                    val urgent = type == BuildingType.BUILDER_HUT || type == BuildingType.WAREHOUSE && work.none { it.type == type }
                    val choice = best(type, sizes.getValue(type), blocks, urgent)
                    if (choice == null) {
                        failed = type != BuildingType.HOUSE
                        break
                    }
                    work += choice
                    blocks[choice.district].lots += choice
                    if (urgent) {
                        val weight = if (type == BuildingType.BUILDER_HUT) 3 else 1
                        cost += weight * (abs(choice.minX + choice.maxX) + abs(choice.minZ + choice.maxZ - 16))
                    }
                }
                if (failed) continue
                val empty = blocks.count { it.id != 4 && !it.residential && (it.lots.isEmpty() || it.id == 7 && it.lots.size == 1) }
                val rank = (businesses.size + HOMES - work.size) * 1000000 + extra * 10000 + empty * 1500 + cost
                if (rank < score && served(axes, work, sizes)) {
                    score = rank
                    result = work.toList()
                }
            }
        }
        val ordered = result?.sortedBy { lot ->
            if (lot.type != BuildingType.HOUSE) 0 else
                abs(lot.minX + lot.maxX) + abs(lot.minZ + lot.maxZ - 16)
        } ?: return null
        return Pick(score, CivTownGrid(xs, zs, ordered))
    }
}
