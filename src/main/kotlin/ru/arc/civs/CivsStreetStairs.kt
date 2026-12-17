package ru.arc.civs

/** A rise has a continuous earth bed before it receives any stair.
 * The order retains one style marker. Rebuild the rows from its frozen plan
 * on the blueprint executor, including on restart. Older orders have no marker. */
internal object CivsStreetStairs {
    const val BED = "minecraft:coarse_dirt"
    const val PATH = "minecraft:dirt_path"
    val bill = mapOf("COBBLESTONE" to 3L)

    fun dry(data: String) = data != "minecraft:ice" && !data.startsWith("minecraft:water") && !data.startsWith("minecraft:lava")

    fun validPath(building: CivBuilding, cell: CivPlanBlock, route: List<CivPosition>,
        profile: Map<Long, CivPosition>, farm: CivsAutonomousTerraform.FarmPlatform?, edge: Boolean): Boolean {
        if (cell.after != PATH || route.lastOrNull() != building.entrance || !dry(cell.before)) return false
        if (edge) return CivsStreetGrading.valid(building, route, cell)
        val at = cell.position
        val exit = route.first()
        if (exit.x == at.x && exit.z == at.z) return false
        return flatFloor(building, at, profile, farm)
    }

    /** Work from this route's already computed cross sections. A lowered path
     * is a walking surface only, never generic fill or a foundation. Leave an
     * entire high tread full-height until the paid stair stage can replace it. */
    fun flatFloor(building: CivBuilding, p: CivPosition, profile: Map<Long, CivPosition>,
        farm: CivsAutonomousTerraform.FarmPlatform?): Boolean {
        if (building.level != 1 || building.type.isInfrastructure || p == building.control ||
            profile[civsTerrainKey(p.x, p.z)] != p || CivsAutonomousGeometry.horizontalContains(building.bounds, p) ||
            farm?.protects(p) == true) return false
        fun lower(x: Int, z: Int) = (profile[civsTerrainKey(x, z)]?.y ?: p.y) < p.y
        return !lower(p.x + 1, p.z) && !lower(p.x - 1, p.z) && !lower(p.x, p.z + 1) && !lower(p.x, p.z - 1)
    }

    /** A pre-existing autonomous order signed for three-wide street batches. */
    private fun pausedStreet(city: Settlement, order: CivConstruction): Boolean =
        order.phase == ConstructionPhase.PAUSED &&
            order.workDone in 1 until order.workRequired && order.batches?.stairStyle == city.style &&
            order.payment != null && city.autonomy?.paused == false &&
            order.plannedBuilding?.let { it.level == 1 && !it.type.isInfrastructure } == true

    fun retryDeck(city: Settlement, order: CivConstruction): Boolean =
        order.failure == "autonomy-foundation" && pausedStreet(city, order)

    /** Only a candidate for a read-only check. The captured batch must still
     * prove it is a stair, and its entire live cross-section must pass. */
    fun checkPausedVerge(city: Settlement, order: CivConstruction): Boolean =
        order.failure == "protected-terrain" && order.payment?.reservedBatch == null && pausedStreet(city, order)

    data class Row(val batch: Int, val high: Int, val indices: List<Int>, val cells: List<CivPlanBlock>) {
        fun matches(plan: CivPlacementPlan, style: String): Boolean {
            val terrain = plan.terrain ?: return false
            if (indices.size != 3 || cells.size != 3) return false
            val wanted = crossSection(terrain.route, high, style) ?: return false
            return wanted == cells && indices.indices.all { lane ->
                val cap = terrain.blocks.getOrNull(indices[lane])
                cap != null && cap.position == cells[lane].position && cap.after == BED && cap.before != BED
            }
        }
    }

    private fun crossSection(route: List<CivPosition>, i: Int, style: String): List<CivPlanBlock>? {
        if (i !in 2 until route.lastIndex) return null
        val current = route[i]
        val a = route[i - 1]
        val b = route[i + 1]
        val dx = current.x - a.x
        val dz = current.z - a.z
        if (kotlin.math.abs(dx) + kotlin.math.abs(dz) != 1 || dx != b.x - current.x || dz != b.z - current.z) return null
        val low = when {
            a.y == current.y - 1 && b.y >= current.y -> a
            b.y == current.y - 1 && a.y >= current.y -> b
            else -> return null
        }
        val stair = CivsSettlementLayout.pathStair(style, low.x - current.x, low.z - current.z)
        return (-1..1).map { side ->
            CivPlanBlock(CivPosition(current.x + side * dz, current.y - 1, current.z - side * dx), BED, stair)
        }
    }

    /** Do not narrow a flight against paid ground, a plot, a gate, or a turn. */
    fun batches(plan: CivPlacementPlan, style: String, start: Int): List<CivBuildBatch> {
        val land = plan.terrain ?: return emptyList()
        val route = land.route
        if (plan.adminPlacement || plan.building.type.isInfrastructure || plan.building.level != 1 ||
            route.size < 4 || (1..route.lastIndex).none { route[it].y != route[it - 1].y }) return emptyList()
        val caps = hashMapOf<CivPosition, Int>()
        for ((i, cell) in land.blocks.withIndex())
            if (cell.after == BED && cell.before != BED) caps[cell.position] = i
        if (caps.isEmpty()) return emptyList()
        val profile = CivsAutonomousTerraform.roadProfile(route)
        val rows = mutableListOf<CivBuildBatch>()
        val used = hashSetOf<CivPosition>()
        for (i in 2 until route.lastIndex) {
            val cells = crossSection(route, i, style) ?: continue
            if (cells.any { cell ->
                    val p = cell.position
                    val down = CivsSettlementLayout.routeDownhill(p, route)
                    p !in caps || p in used || down == null || profile[civsTerrainKey(p.x, p.z)] != p ||
                        profile[civsTerrainKey(down.x, down.z)] != down ||
                        CivsSettlementLayout.pathStair(style, down.x - p.x, down.z - p.z) != cell.after ||
                        CivsAutonomousGeometry.horizontalContains(plan.building.bounds, p) ||
                        CivsWorksiteLayouts.isField(plan.building, p.x, p.z)
                }) continue
            val row = Row(start + rows.size, i, cells.map { caps.getValue(it.position) }, cells)
            val a = cells.first().position
            val b = cells.last().position
            val min = CivPosition(minOf(a.x, b.x), a.y, minOf(a.z, b.z))
            val max = CivPosition(maxOf(a.x, b.x), a.y, maxOf(a.z, b.z))
            rows += CivBuildBatch(min, max, workplace = route[i - 2], stair = row)
            cells.forEach { used += it.position }
        }
        return rows
    }
}
