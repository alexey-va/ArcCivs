package ru.arc.civs

/** Exact retirement of two surplus rows on an old raised, side-fed apron. Never an arbitrary path cut. */
internal object CivsRetiredApron {
    const val PATH = "minecraft:dirt_path"
    private const val AIR = "minecraft:air"
    private const val GRASS = "minecraft:grass_block[snowy=false]"
    private const val DIRT = "minecraft:dirt"

    /** The signed terrain must have built every raised tile over air. A natural footpath cannot qualify. */
    fun retained(building: CivBuilding, terrain: CivTerraformPlan, changed: Set<Long>): List<CivPlanBlock> {
        val full = CivsAutonomousGeometry.approach(building)
        val connected = CivsAutonomousGeometry.approach(building, terrain.route)
        edgeRequire(full.size == 12 && connected.size == 6 && full.drop(6).mapTo(hashSetOf()) {
            civsTerrainKey(it.x, it.z)
        } == changed, "platform-edge-source")
        val cap = terrain.blocks.filter {
            it.position.y == building.anchor.y && civsTerrainKey(it.position.x, it.position.z) in changed
        }
        edgeRequire(cap.size == 6 && cap.map { it.position }.distinct().size == 6 &&
            cap.all { it.before == AIR && it.after == GRASS }, "platform-edge-source")
        return cap
    }

    /** Rebuild the same strictly bounded shape for native preview and for a cold, deserialized receipt. */
    fun shape(city: Settlement, building: CivBuilding, window: CivPlatformEdgeWindow, sourceId: java.util.UUID,
        proof: String, read: (CivPosition) -> String): CivPlatformEdgeReceipt {
        val y = building.anchor.y
        val cells = mutableListOf<CivPlanBlock>()
        val witnesses = linkedSetOf<CivPosition>()
        val profiles = (-1..1).map { side ->
            val curb = window.point(building, side, 0)
            edgeRequire(read(curb) == PATH, "platform-edge-source", curb)
            val floors = mutableListOf(curb)
            for (depth in 1..2) {
                val path = window.point(building, side, depth)
                val floor = path.copy(y = y - 1)
                val below = floor.copy(y = y - 2)
                edgeRequire(city.contains(path.x, path.z) && read(below) == DIRT, "platform-edge-support", below)
                cells += CivPlanBlock(path, PATH, AIR)
                cells += CivPlanBlock(floor, DIRT, GRASS)
                floors += floor
                witnesses += below
                witnesses += CivsPlatformEdge.neighbors(path)
                witnesses += CivsPlatformEdge.neighbors(floor)
            }
            val verge = window.point(building, side, 3, y - 2)
            edgeRequire(read(verge) == GRASS, "platform-edge-no-join", verge)
            floors += verge
            for ((i, floor) in floors.withIndex()) for (dy in 0..CivsPlatformEdge.clearance(floors, i))
                witnesses += floor.copy(y = floor.y + dy)
            floors
        }
        val untouched = witnesses - cells.mapTo(hashSetOf()) { it.position }
        val captured = untouched.map { p ->
            val data = read(p)
            // Exclude liquid, hanging objects, attached blocks and anything built beside the retired path.
            val safe = data == AIR || data == DIRT || data == GRASS || data == PATH ||
                data == "minecraft:coarse_dirt" || data == "minecraft:short_grass" || data.startsWith("minecraft:wildflowers[")
            edgeRequire(safe && (p.y <= y || data == AIR), "platform-edge-side", p)
            CivPlatformEdgeWitness(p, data)
        }
        return CivPlatformEdgeReceipt(building.id, window, sourceId, proof, true, profiles, captured, cells)
    }
}
