package ru.arc.civs

import kotlin.math.abs

/** One optional column in the construction capture. Only exact before/after blocks enter the journal. */
internal data class CivStreetEdge(val parent: CivPosition, val surface: String, val root: Boolean)

internal object CivsStreetGrading {
    private const val LENGTH = 32
    // Outside the civic centre only taper high natural banks, never widen a walk or add a curb.
    private const val BANK_END = 64
    private const val MAX_READS = 640
    private const val BANK_WIDTH = CivsTownStreets.MAX_GRADING + 1
    private val soil = CivsTerrainPolicy.PLATFORM_EDGE_GROUND.mapTo(hashSetOf()) { "minecraft:${it.name.lowercase()}" }

    /** The optional garden waits for its own order. Its crossing of the footway
     * must be level now. Only the exact future floor at each crossing can
     * be shared, never an existing path, another reservation or a grass bank. */
    fun gardenCrossings(city: Settlement, building: CivBuilding): List<CivPosition> {
        val plan = city.autonomy?.plan ?: return emptyList()
        return plan.plots.mapNotNull { plot ->
            val garden = plot.building
            if (plot.isGarden() && garden.id != building.id && city.building(garden.id) == null)
                crossing(city, plan, building, garden) else null
        }
    }

    private fun crossing(city: Settlement, plan: CivSettlementPlan, building: CivBuilding, garden: CivBuilding): CivPosition? {
        val branch = plan.routes[garden.id.toString()] ?: return null
        val hall = city.buildings.singleOrNull { it.type == BuildingType.TOWN_HALL } ?: return null
        val front = CivsAutonomousGeometry.frontage(hall)
        if (branch.firstOrNull() != hall.entrance || !CivsTownStreets.matchesLead(branch, front.x, front.z)) return null
        val cross = CivsTownStreets.CROSS
        val p = branch.getOrNull(cross + 2) ?: return null
        val at = branch[cross]
        if (p.y != at.y || abs((p.x - at.x) * front.z - (p.z - at.z) * front.x) != 2) return null
        for ((id, route) in plan.routes) if (id != garden.id.toString() && id != building.id.toString() &&
            route.any { it.x == p.x && it.z == p.z }) return null
        return p.copy(y = p.y - 1)
    }

    /** A straight cross street can end in a level, two-step turn to the doorway. */
    private fun apronTurn(route: List<CivPosition>, dx: Int, dz: Int): Int? {
        val i = route.lastIndex - 2
        val cross = CivsTownStreets.CROSS
        if (i !in cross + 1..LENGTH) return null
        val p = route[i]
        val x = p.x - route.first().x
        val z = p.z - route.first().z
        if (x * dx + z * dz != cross || abs(x * dz - z * dx) != i - cross) return null
        val turn = (x * dz - z * dx).compareTo(0)
        val prev = route[i - 1]
        val next = route[i + 1]
        if (p.y >= route[cross].y || prev.y != p.y || prev.x != p.x - turn * dz || prev.z != p.z + turn * dx) return null
        val out = (next.x - p.x) * dx + (next.z - p.z) * dz
        val door = route.last()
        if (abs(out) != 1 || next.y != p.y || next.x != p.x + out * dx || next.z != p.z + out * dz ||
            door.y != p.y || door.x != next.x + out * dx || door.z != next.z + out * dz) return null
        return i
    }

    /** A plot bank may meet a future garden walk or trim a single lip above it.
     * A second claim, even at the same height, leaves the column for its own order. */
    fun unsharedGardenFloors(city: Settlement): Map<Long, Int> {
        val plan = city.autonomy?.plan ?: return emptyMap()
        val gardens = plan.plots.filter { it.isGarden() && city.building(it.building.id) == null }
            .mapTo(hashSetOf()) { it.building.id.toString() }
        if (gardens.isEmpty()) return emptyMap()
        val floors = hashMapOf<Long, Int>()
        val seen = hashSetOf<Long>()
        for ((id, route) in plan.routes) for (p in route) {
            val key = civsTerrainKey(p.x, p.z)
            if (!seen.add(key)) floors.remove(key)
            else if (id in gardens) floors[key] = p.y - 1
        }
        return floors
    }

    /** A later garden may continue past this bend. Only trim high soil to its exact
     * reserved floor when both walks agree all the way to the turn. Never pave it. */
    fun gardenContinuation(city: Settlement, route: List<CivPosition>): List<CivPosition> {
        val plan = city.autonomy?.plan ?: return emptyList()
        if (route.size <= CivsTownStreets.CROSS) return emptyList()
        val i = apronTurn(route, route[1].x - route[0].x, route[1].z - route[0].z) ?: return emptyList()
        val bend = route[i]
        val prev = route[i - 1]
        val cuts = mutableListOf<CivPosition>()
        for (plot in plan.plots) {
            if (!plot.isGarden() || city.building(plot.building.id) != null) continue
            val id = plot.building.id.toString()
            val arm = plan.routes[id] ?: continue
            if (arm.lastIndex < i + 2 || route.subList(0, i + 1) != arm.subList(0, i + 1)) continue
            for (u in 1..minOf(BANK_WIDTH, arm.lastIndex - i)) {
                val p = arm[i + u]
                if (p.x != bend.x + u * (bend.x - prev.x) || p.z != bend.z + u * (bend.z - prev.z) ||
                    p.y != bend.y + (u - 2).coerceAtLeast(0)) break
                if (u > 1 && plan.routes.none { (other, path) -> other != id && path.any { it.x == p.x && it.z == p.z } })
                    cuts += p.copy(y = p.y - 1)
            }
        }
        return cuts
    }

    /** Reconstruct the short axis from the persisted walk. An unrelated building,
     * a random turn and an unsigned soil cell can never authorize a sidewalk. */
    fun valid(building: CivBuilding, route: List<CivPosition>, cell: CivPlanBlock): Boolean {
        val cross = CivsTownStreets.CROSS
        val p = cell.position
        if (route.size <= cross || building.level != 1 || building.type.isInfrastructure ||
            route.last() != building.entrance || CivsAutonomousGeometry.horizontalContains(building.bounds, p)) return false
        val start = route.first()
        val dx = route[1].x - start.x
        val dz = route[1].z - start.z
        if (abs(dx) + abs(dz) != 1) return false
        val side = (p.x.toLong() - start.x) * dz - (p.z.toLong() - start.z) * dx
        val along = (p.x.toLong() - start.x) * dx + (p.z.toLong() - start.z) * dz
        val axial = abs(side) in 2L..8L && along in 1L..LENGTH.toLong()
        val transverse = abs(along - cross) in 2L..6L && abs(side) in 1L..(BANK_END - cross).toLong()
        val past = along - cross
        val corner = past in 1L..6L && abs(side) <= 6L && maxOf(past, abs(side)) >= 2L
        val apron = abs(past) <= BANK_WIDTH && abs(side) - (route.lastIndex - 2 - cross) in 1L..BANK_WIDTH.toLong()
        if (!axial && !transverse && !corner && !apron) return false
        if (!CivsTownStreets.matchesLead(route, dx, dz)) return false
        fun dryCut(floor: Int, width: Int, rise: Int = 0): Boolean {
            val depth = p.y.toLong() - (floor + width - 2 + rise)
            val ground = cell.before.substringBefore('[') in soil
            val maxCut = CivsTownStreets.MAX_GRADING + 2L - width - rise
            return when (cell.after) {
                CivsEntrancePath.GRASS -> ground && depth == 0L
                "minecraft:air" -> ground && depth in 1L..maxCut ||
                    CivsAutonomousTerraform.hallCover(cell.before) && depth in 2L..maxCut + 1L
                else -> false
            }
        }
        if (apron) apronTurn(route, dx, dz)?.let { i ->
            val bend = route[i]
            val prev = route[i - 1]
            val next = route[i + 1]
            val u = (p.x.toLong() - bend.x) * (bend.x - prev.x) + (p.z.toLong() - bend.z) * (bend.z - prev.z)
            val v = (p.x.toLong() - bend.x) * (bend.x - next.x) + (p.z.toLong() - bend.z) * (bend.z - next.z)
            val width = maxOf(u, v)
            if (u > 0 && v >= 0 && width in 2L..BANK_WIDTH.toLong() && dryCut(bend.y - 1, width.toInt())) return true
        }
        fun matches(index: Int, width: Int, x: Int, z: Int, arm: Boolean = false): Boolean {
            if (index >= route.lastIndex) return false
            val r = route[index]
            if (r.x != x || r.z != z || width > CivsTownStreets.gradeLimit(index) + 1) return false
            if (index > LENGTH) return arm && straight(route, index) && dryCut(r.y - 1, width, rise = 1)
            val level = r.y == route[index - 1].y && r.y == route[index + 1].y
            if (!level && index > cross) return arm && dryCut(r.y - 1, width)
            val relative = p.y.toLong() - (r.y - 1)
            val distance = width - 2L
            val old = cell.before.substringBefore('[')
            val empty = old == "minecraft:air" || old == "minecraft:cave_air"
            val cover = CivsAutonomousTerraform.hallCover(cell.before)
            val max = CivsTownStreets.gradeLimit(index)
            return when (cell.after) {
                "minecraft:andesite", CivsStreetStairs.BED, CivsStreetStairs.PATH -> level && width == 2 && relative == 0L &&
                    (empty || cover || old in soil) && (cell.after == "minecraft:andesite" ||
                        abs(side) == 2L && abs(along - cross) <= 1L)
                "minecraft:grass_block[snowy=false]" -> (width > 2 || !level) && abs(relative) <= distance && (empty || cover || old in soil)
                "minecraft:dirt" -> (empty || cover) && relative in -distance - max + 1 until distance
                "minecraft:air" -> old in soil && relative in 1 - distance..distance + max ||
                    cover && relative in 1 - distance..distance + max + 1 ||
                    level && width == 2 && (relative == 1L &&
                        (CivsCurbPlants.single(cell.before) || CivsCurbPlants.tip(cell.before) != null) ||
                        relative == 2L && CivsCurbPlants.upper(cell.before))
                else -> false
            }
        }
        if (corner && cross < route.lastIndex) {
            val bend = route[cross]
            val next = route[cross + 1]
            val turn = (next.x - bend.x) * dz - (next.z - bend.z) * dx
            if (abs(turn) == 1 && side * turn <= 0L &&
                matches(cross, maxOf(past, abs(side)).toInt(), bend.x, bend.z)) return true
        }
        return axial && matches(along.toInt(), abs(side).toInt(), start.x + along.toInt() * dx, start.z + along.toInt() * dz) ||
            transverse && matches(cross + abs(side).toInt(), abs(along - cross).toInt(),
                start.x + cross * dx + side.toInt() * dz, start.z + cross * dz - side.toInt() * dx, arm = true)
    }

    fun entry(grid: CivTownGrid, parks: List<CivsGridStreets.Door>, x: Int, z: Int) =
        abs(z - CivsTownStreets.CROSS) == 2 && (grid.posad?.any {
            it.x == it.endX && abs(x - it.x) <= 1 && z in minOf(it.z, it.endZ)..maxOf(it.z, it.endZ)
        } ?: grid.x.any { abs(x - it) <= 1 }) ||
            grid.links.any { abs(x - it.x) <= 1 && abs(z - it.z) <= 1 } ||
            parks.any { abs(x - it.x) <= 1 && abs(z - it.z) <= 1 }

    private fun straight(route: List<CivPosition>, i: Int): Boolean {
        val a = route[i - 1]
        val b = route[i]
        val c = route[i + 1]
        return b.x - a.x == c.x - b.x && b.z - a.z == c.z - b.z
    }

    /**
     * Widen the initial straight avenue and the arms of its square. Beyond the
     * last stair only trim high soil. The stair builder owns the walking lanes.
     * Beyond each walk, bring the hillside back one level per block.
     */
    fun append(city: Settlement, route: List<CivPosition>, surface: CivTerrainSurface,
        columns: MutableMap<Long, CivTerraformColumn>, banks: Map<Long, CivPosition>, budget: Long,
        reservedAxis: (Long) -> Boolean = { false }, blocked: (CivPosition, Boolean) -> Boolean): Long {
        val hall = city.buildings.firstOrNull { it.type == BuildingType.TOWN_HALL } ?: return 0
        val exit = hall.entrance
        val front = CivsAutonomousGeometry.frontage(hall)
        val cross = CivsTownStreets.CROSS
        if (route.firstOrNull() != exit || !CivsTownStreets.matchesLead(route, front.x, front.z)) return 0
        val grid = city.autonomy?.plan?.grid
        val parks = grid?.parks?.map { lot ->
            CivsGridStreets.frontage(grid, lot, -CivsTownGreen.template(lot).bounds.min.x)
        }.orEmpty()
        fun reservedApproach(px: Int, pz: Int): Boolean {
            for (dx in -1..1) for (dz in -1..1)
                if (reservedAxis(civsTerrainKey(px + dx, pz + dz))) return true
            return false
        }
        // A later order owns all three lanes, including each wing beside a reserved centre.
        // The grid already knows its streets and doors before those orders have a route.
        fun entry(px: Int, pz: Int): Boolean {
            if (grid != null) {
                val x = (px - exit.x) * front.z - (pz - exit.z) * front.x
                val z = (px - exit.x) * front.x + (pz - exit.z) * front.z
                if (entry(grid, parks, x, z)) return true
            }
            return reservedApproach(px, pz)
        }
        var reads = 0L
        val limit = minOf(budget, MAX_READS.toLong())
        fun extend(parent: CivPosition, px: Int, pz: Int, width: Int, step: Int, pave: Boolean,
            root: Boolean = width == 2, cutOnly: Boolean = false): CivPosition? {
            val key = civsTerrainKey(px, pz)
            if (key in columns || !city.contains(px, pz)) return null
            val native = surface.columns[key] ?: return null
            if (!native.loaded || !native.natural || native.dirtPath || native.waterTopY != null ||
                native.topY != native.groundY) return null
            val floor = native.groundY
            val rise = if (step > LENGTH) 1 else 0
            val grade = if (width == 2) parent.y + rise else floor.coerceIn(parent.y - 1, parent.y + 1)
            // The outside step cannot take another five blocks off an ever-rising hill.
            if (cutOnly && floor - grade !in 1..(CivsTownStreets.MAX_GRADING + 2 - width - rise)) return null
            if ((!pave || width > 2) && grade == floor || abs(grade - floor) > CivsTownStreets.gradeLimit(step) ||
                minOf(grade, floor) <= surface.minHeight || maxOf(grade, floor) + 2 >= surface.maxHeight) return null
            val target = CivPosition(px, grade, pz)
            if (blocked(target, width == 2 && pave) || step > LENGTH && reservedApproach(px, pz)) return null
            val size = abs(grade - floor) + 3
            if (reads + size > limit || columns.size >= CivsAutonomousTerraform.MAXIMUM_SURFACE_COLUMNS) return null
            // The grid has a through street in front of the hall. Even if the first
            // building turns away, leave its three lanes open on the opposite side.
            val finish = when {
                !pave || width > 2 -> CivsEntrancePath.GRASS
                grid != null &&
                    abs((px - exit.x) * front.z - (pz - exit.z) * front.x) == 2 &&
                    abs((px - exit.x) * front.x + (pz - exit.z) * front.z - cross) <= 1 -> CivsStreetStairs.PATH
                entry(px, pz) -> return null
                else -> "minecraft:andesite"
            }
            columns[key] = CivTerraformColumn(px, pz, grade, floor, floor, supportY = minOf(floor, grade),
                streetEdge = CivStreetEdge(parent, finish, root))
            reads += size
            return target
        }
        // A right angle leaves a quadrant outside both strips. Grow concentric
        // rings from the three-wide ribbon. Each cell needs its inner neighbour.
        fun corner(i: Int, ux: Int, uz: Int, vx: Int, vz: Int, pave: Boolean) {
            val p = route[i]
            fun at(u: Int, v: Int) = CivPosition(p.x + u * ux + v * vx, p.y - 1, p.z + u * uz + v * vz)
            val firstU = if (pave) 0 else 1
            val firstV = if (pave) 1 else 0
            for (width in 2..BANK_WIDTH) for (u in firstU..width) for (v in firstV..width) {
                if (maxOf(u, v) != width) continue
                val side = at(minOf(u, width - 1), minOf(v, width - 1))
                val support = columns[civsTerrainKey(side.x, side.z)] ?: continue
                if (support.preserve || width == 2 && support.groundY != side.y ||
                    width > 2 && support.streetEdge == null ||
                    !pave && support.groundY != side.y + (width - 3).coerceAtLeast(0)) continue
                val target = at(u, v)
                extend(side.copy(y = support.groundY), target.x, target.z, width, i, pave, cutOnly = !pave)
            }
        }
        // Existing sidewalks and the main junction get the first claim on the 640 reads.
        // Use the remainder only to cut high soil beside a transverse flight and its last turn.
        for (cutOnly in listOf(false, true)) for (i in 1..minOf(if (cutOnly) BANK_END else LENGTH, route.lastIndex - 1)) {
            if (reads + 3 > limit) break
            val p = route[i]
            val x = p.x - exit.x
            val z = p.z - exit.z
            val depth = x * front.x + z * front.z
            val side = x * front.z - z * front.x
            val axial = depth == i && side == 0
            if (!axial && (depth != cross || abs(side) != i - cross)) break
            val far = i > LENGTH
            val level = !far && route[i - 1].y == p.y && route[i + 1].y == p.y
            if ((!level && i > cross) != cutOnly || cutOnly && axial || far && !straight(route, i)) continue
            for (sign in listOf(-1, 1)) {
                val dx = sign * if (axial) front.z else front.x
                val dz = sign * if (axial) -front.x else front.z
                var parent = p.copy(x = p.x + dx, y = p.y - 1, z = p.z + dz)
                val inner = columns[civsTerrainKey(parent.x, parent.z)]
                // The hall already owns its first three rows. They are normally absent
                // from the builder's mutable columns. Require the exact dry apron in situ.
                if (inner == null || inner.preserve) {
                    if (!axial || depth !in 1..3) continue
                    val apron = surface.at(parent.x, parent.z) ?: continue
                    if (!apron.loaded || apron.groundY != parent.y || apron.topY != parent.y ||
                        apron.waterTopY != null || !apron.natural && !apron.dirtPath) continue
                } else if (inner.groundY != parent.y) continue
                // A later flight may already have supplied our level bank as
                // mandatory earthwork. Taper from it without writing it twice.
                val key = civsTerrainKey(parent.x + dx, parent.z + dz)
                val bank = banks[key]
                val owned = columns[key]
                val first = if (!far && bank != null && bank.y == parent.y && owned != null && !owned.preserve &&
                    owned.streetEdge == null && owned.groundY == bank.y && !blocked(bank, level)) {
                    parent = bank
                    3
                } else 2
                for (width in first..(CivsTownStreets.gradeLimit(i) + 1))
                    parent = extend(parent, parent.x + dx, parent.z + dz, width, i, level, width == first, cutOnly) ?: break
            }
            if (i != cross) continue
            val next = route[i + 1]
            val turn = (next.x - p.x) * front.z - (next.z - p.z) * front.x
            if (abs(turn) != 1) continue
            corner(i, -turn * front.z, turn * front.x, front.x, front.z, true)
        }
        if (reads + 3 <= limit) apronTurn(route, front.x, front.z)?.let { i ->
            val p = route[i]
            val prev = route[i - 1]
            val next = route[i + 1]
            corner(i, p.x - prev.x, p.z - prev.z, p.x - next.x, p.z - next.z, false)
        }
        return reads
    }

    /** Prove the entire dry column before emitting any edits. If an edge is denied,
     * descendants cannot bridge the gap. A veto never invalidates the mandatory road. */
    fun materialize(column: CivTerraformColumn, cells: Map<CivPosition, CivTerraformCell>, complete: MutableSet<Long>,
        remaining: Long, change: (CivTerraformCell, String) -> Unit) {
        val edge = requireNotNull(column.streetEdge)
        if (!edge.root && civsTerrainKey(edge.parent.x, edge.parent.z) !in complete) return
        val low = column.supportY
        val top = maxOf(column.groundY, column.surfaceY)
        fun at(y: Int) = cells[CivPosition(column.x, y, column.z)]
        val cover = at(column.surfaceY + 1)?.takeIf { CivsAutonomousTerraform.hallCover(it.data) ||
            CivsCurbPlants.clearing(column, it.position.y, it.data) }
        val tip = cover?.let { CivsCurbPlants.tip(it.data) }?.let { expected ->
            at(column.surfaceY + 2)?.takeIf { it.data == expected } ?: return
        }
        val removeCover = cover != null && column.surfaceY >= column.groundY
        val removals = if (tip != null) 2 else if (removeCover) 1 else 0
        if (top - low + 1 + removals > remaining) return
        for (y in low..top + 2) {
            val cell = at(y) ?: return
            if (!cell.safe) return
            if (y <= column.surfaceY) {
                if (!cell.solid || cell.data.substringBefore('[') !in soil) return
            } else if (cell !== cover && cell !== tip && cell.data != "minecraft:air" && cell.data != "minecraft:cave_air") return
        }
        fun write(y: Int) {
            val after = column.shoulderChange(y) ?: return
            change(requireNotNull(at(y)), after)
        }
        if (tip != null) change(tip, "minecraft:air")
        if (removeCover) change(requireNotNull(cover), "minecraft:air")
        if (column.groundY < column.surfaceY) for (y in top downTo low) write(y)
        else for (y in low..top) write(y)
        complete += civsTerrainKey(column.x, column.z)
    }
}
