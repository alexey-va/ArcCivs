package ru.arc.civs

import kotlin.math.abs

/** One optional column in the construction capture. Only exact before/after blocks enter the journal. */
internal data class CivStreetEdge(val parent: CivPosition, val surface: String, val root: Boolean)

internal object CivsStreetGrading {
    private const val LENGTH = 32
    private const val MAX_READS = 640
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
        val transverse = abs(along - cross) in 2L..6L && abs(side) in 1L..(LENGTH - cross).toLong()
        val past = along - cross
        val corner = past in 1L..6L && abs(side) <= 6L && maxOf(past, abs(side)) >= 2L
        if (!axial && !transverse && !corner) return false
        if (!CivsTownStreets.matchesLead(route, dx, dz)) return false
        fun matches(index: Int, width: Int, x: Int, z: Int): Boolean {
            if (index >= route.lastIndex) return false
            val r = route[index]
            if (r.x != x || r.z != z || width > CivsTownStreets.gradeLimit(index) + 1) return false
            val level = r.y == route[index - 1].y && r.y == route[index + 1].y
            if (!level && index > cross) return false
            val relative = p.y.toLong() - (r.y - 1)
            val distance = width - 2L
            val old = cell.before.substringBefore('[')
            val empty = old == "minecraft:air" || old == "minecraft:cave_air"
            val cover = CivsAutonomousTerraform.hallCover(cell.before)
            val max = CivsTownStreets.gradeLimit(index)
            return when (cell.after) {
                "minecraft:andesite", CivsStreetStairs.BED -> level && width == 2 && relative == 0L &&
                    (empty || cover || old in soil) && (cell.after != CivsStreetStairs.BED ||
                        abs(side) == 2L && abs(along - cross) <= 1L)
                "minecraft:grass_block[snowy=false]" -> (width > 2 || !level) && abs(relative) <= distance && (empty || cover || old in soil)
                "minecraft:dirt" -> (empty || cover) && relative in -distance - max + 1 until distance
                "minecraft:air" -> old in soil && relative in 1 - distance..distance + max ||
                    cover && relative in 1 - distance..distance + max + 1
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
                start.x + cross * dx + side.toInt() * dz, start.z + cross * dz - side.toInt() * dx)
    }

    /**
     * Widen just the initial straight avenue and the arms of its square, never the
     * secondary turns. Leave the existing stair builder sole owner of stair flights.
     * Beyond each walk, bring the hillside back one level per block.
     */
    fun append(city: Settlement, route: List<CivPosition>, surface: CivTerrainSurface,
        columns: MutableMap<Long, CivTerraformColumn>, banks: Map<Long, CivPosition>, budget: Long,
        blocked: (CivPosition, Boolean) -> Boolean): Long {
        val hall = city.buildings.firstOrNull { it.type == BuildingType.TOWN_HALL } ?: return 0
        val exit = hall.entrance
        val front = CivsAutonomousGeometry.frontage(hall)
        val cross = CivsTownStreets.CROSS
        if (route.firstOrNull() != exit || !CivsTownStreets.matchesLead(route, front.x, front.z)) return 0
        var reads = 0L
        val limit = minOf(budget, MAX_READS.toLong())
        fun extend(parent: CivPosition, px: Int, pz: Int, width: Int, step: Int, pave: Boolean,
            root: Boolean = width == 2): CivPosition? {
            val key = civsTerrainKey(px, pz)
            if (key in columns || !city.contains(px, pz)) return null
            val native = surface.columns[key] ?: return null
            if (!native.loaded || !native.natural || native.dirtPath || native.waterTopY != null ||
                native.topY != native.groundY) return null
            val floor = native.groundY
            val grade = if (width == 2) parent.y else floor.coerceIn(parent.y - 1, parent.y + 1)
            if ((!pave || width > 2) && grade == floor || abs(grade - floor) > CivsTownStreets.gradeLimit(step) ||
                minOf(grade, floor) <= surface.minHeight || maxOf(grade, floor) + 2 >= surface.maxHeight) return null
            val target = CivPosition(px, grade, pz)
            if (blocked(target, width == 2 && pave)) return null
            val size = abs(grade - floor) + 3
            if (reads + size > limit || columns.size >= CivsAutonomousTerraform.MAXIMUM_SURFACE_COLUMNS) return null
            // The grid has a through street in front of the hall. Even if the first
            // building turns away, leave its three lanes open on the opposite side.
            val finish = when {
                !pave || width > 2 -> CivsEntrancePath.GRASS
                city.autonomy?.plan?.grid != null &&
                    abs((px - exit.x) * front.z - (pz - exit.z) * front.x) == 2 &&
                    abs((px - exit.x) * front.x + (pz - exit.z) * front.z - cross) <= 1 -> CivsStreetStairs.BED
                else -> "minecraft:andesite"
            }
            columns[key] = CivTerraformColumn(px, pz, grade, floor, floor, supportY = minOf(floor, grade),
                streetEdge = CivStreetEdge(parent, finish, root))
            reads += size
            return target
        }
        for (i in 1..minOf(LENGTH, route.lastIndex - 1)) {
            if (reads + 3 > limit) break
            val p = route[i]
            val x = p.x - exit.x
            val z = p.z - exit.z
            val depth = x * front.x + z * front.z
            val side = x * front.z - z * front.x
            val axial = depth == i && side == 0
            if (!axial && (depth != cross || abs(side) != i - cross)) break
            val level = route[i - 1].y == p.y && route[i + 1].y == p.y
            if (!level && i > cross) continue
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
                val first = if (bank != null && bank.y == parent.y && owned != null && !owned.preserve &&
                    owned.streetEdge == null && owned.groundY == bank.y && !blocked(bank, level)) {
                    parent = bank
                    3
                } else 2
                for (width in first..(CivsTownStreets.gradeLimit(i) + 1))
                    parent = extend(parent, parent.x + dx, parent.z + dz, width, i, level, width == first) ?: break
            }
            if (i != cross) continue
            val next = route[i + 1]
            val turn = (next.x - p.x) * front.z - (next.z - p.z) * front.x
            if (abs(turn) != 1) continue
            // The outside of a right angle is not on either straight strip. Complete
            // its four paving cells, then give each further ring a signed parent.
            fun at(u: Int, v: Int) = CivPosition(p.x - u * turn * front.z + v * front.x,
                p.y - 1, p.z + u * turn * front.x + v * front.z)
            for (width in 2..6) for (u in 0..width) for (v in 1..width) {
                if (maxOf(u, v) != width) continue
                val sideCell = at(minOf(u, width - 1), minOf(v, width - 1))
                val support = columns[civsTerrainKey(sideCell.x, sideCell.z)] ?: continue
                if (width == 2 && (support.preserve || support.groundY != sideCell.y) ||
                    width > 2 && support.streetEdge == null) continue
                val target = at(u, v)
                extend(sideCell.copy(y = support.groundY), target.x, target.z, width, cross, true)
            }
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
        val cover = at(column.surfaceY + 1)?.takeIf { CivsAutonomousTerraform.hallCover(it.data) }
        val removeCover = cover != null && column.surfaceY >= column.groundY
        if (top - low + 1 + (if (removeCover) 1 else 0) > remaining) return
        for (y in low..top + 2) {
            val cell = at(y) ?: return
            if (!cell.safe) return
            if (y <= column.surfaceY) {
                if (!cell.solid || cell.data.substringBefore('[') !in soil) return
            } else if (cell !== cover && cell.data != "minecraft:air" && cell.data != "minecraft:cave_air") return
        }
        fun write(y: Int) {
            val after = column.shoulderChange(y) ?: return
            change(requireNotNull(at(y)), after)
        }
        if (removeCover) change(requireNotNull(cover), "minecraft:air")
        if (column.groundY < column.surfaceY) for (y in top downTo low) write(y)
        else for (y in low..top) write(y)
        complete += civsTerrainKey(column.x, column.z)
    }
}
