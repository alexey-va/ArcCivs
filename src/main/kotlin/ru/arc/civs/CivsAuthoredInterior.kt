package ru.arc.civs

import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.paper.api.ArcSchematicSnapshot

/** One off-thread graph shared by indoor work and control placement; never retained by a runtime cache. */
internal class CivsAuthoredInterior(val building: CivBuilding, val snapshot: ArcSchematicSnapshot,
    private val excludedSupport: Set<String>, private val retainedGround: Boolean = false) {
    val cells = snapshot.blocks()
    val entrance = CivsBlueprintGeometry.entrance(snapshot).position
    // ArcCore exposes a lazy block list. Inspect each floor once, and parse each block state once per source.
    private val names = hashMapOf<String, String>()
    fun material(state: String) = names.getOrPut(state) { state.substringBefore('[').removePrefix("minecraft:") }
    fun allowsFloorShape(name: String) = BAD_SUFFIXES.none(name::endsWith)
    private val standing = hashMapOf<ArcSchematicPoint, ArcSchematicPoint>().apply {
        val supports = hashMapOf<String, Boolean>()
        for (cell in cells) {
            if (cell.isAir || cell.isBarrier && !retainedGround) continue
            val floor = cell.position
            if (!inside(floor)) continue
            val name = material(cell.blockData)
            val solid = supports.getOrPut(name) {
                name !in excludedSupport && name !in UNSAFE_SUPPORT && allowsFloorShape(name)
            }
            if (!solid && !(retainedGround && floor.y == snapshot.origin.y && name == "barrier")) continue
            val p = floor.copy(y = floor.y + 1)
            if (clear(p) && clear(p.copy(y = p.y + 1))) put(p, p)
        }
    }
    private val seeds = neighbors(entrance).mapNotNull { standing[it] }
    // Only barrel alternatives retrace the same edges. Share their ordered, canonical destinations.
    private val edges = hashMapOf<ArcSchematicPoint, List<ArcSchematicPoint>>()
    private val routeParents = flood(null)
    val reachable: Set<ArcSchematicPoint> get() = routeParents.keys

    fun name(p: ArcSchematicPoint): String = material(snapshot.blockAt(p.x, p.y, p.z).blockData)
    fun world(p: ArcSchematicPoint): CivPosition = CivsWorksiteLayouts.point(building,
        CivPosition(p.x - snapshot.origin.x, p.y - snapshot.origin.y, p.z - snapshot.origin.z))

    /** Real machines need a reachable supported stance and headroom, including in an open forge. */
    fun operatingFloor(p: ArcSchematicPoint): Boolean = p in reachable && p.x > snapshot.minimum.x && p.x < snapshot.maximum.x &&
        p.z > snapshot.minimum.z && p.z < snapshot.maximum.z && world(p).let { building.bounds.contains(it.x, it.y + 1, it.z) }

    fun interior(p: ArcSchematicPoint): Boolean = operatingFloor(p) && sheltered(p)

    fun sheltered(p: ArcSchematicPoint): Boolean =
        (p.y + 2..minOf(p.y + 12, snapshot.maximum.y)).any { y -> name(p.copy(y = y)).let {
            it !in AIR && it !in excludedSupport && it !in OPEN &&
                !it.endsWith("_leaves") && !it.endsWith("_bed")
        } }

    fun neighbors(p: ArcSchematicPoint): List<ArcSchematicPoint> = buildList(12) { eachNeighbor(p) { add(it) } }
    private inline fun eachNeighbor(p: ArcSchematicPoint, visit: (ArcSchematicPoint) -> Unit) {
        for ((dx, dz) in DIRECTIONS) for (dy in HEIGHTS)
            visit(p.copy(x = p.x + dx, y = p.y + dy, z = p.z + dz))
    }

    /** A new barrel may consume a spare floor tile, never sever an authored entrance or work route. */
    fun connectedWithout(block: ArcSchematicPoint): Boolean = flood(block).size == reachable.count { !blocked(it, block) }

    /** Bounded detached proposal. Retained native terrain still needs a loaded-world collision proof. */
    fun routeTo(target: ArcSchematicPoint, avoid: ArcSchematicPoint? = null): List<CivPosition>? {
        val parents = if (avoid == null) routeParents else flood(avoid)
        if (target !in parents || avoid != null && parents.size != reachable.count { !blocked(it, avoid) }) return null
        val route = mutableListOf<ArcSchematicPoint>()
        var point: ArcSchematicPoint? = target
        while (point != null) {
            if (route.size >= 63) return null
            route += point
            point = parents[point]
        }
        return listOf(world(entrance)) + route.asReversed().map(::world)
    }
    fun wallScore(p: ArcSchematicPoint): Int = DIRECTIONS.count { (dx, dz) ->
        val side = p.copy(x = p.x + dx, z = p.z + dz)
        inside(side) && !clear(side) && name(side) !in OPEN
    }

    private fun inside(p: ArcSchematicPoint) = p.x in snapshot.minimum.x..snapshot.maximum.x &&
        p.y in snapshot.minimum.y..snapshot.maximum.y && p.z in snapshot.minimum.z..snapshot.maximum.z
    private fun clear(p: ArcSchematicPoint): Boolean = inside(p) && name(p).let {
        it in AIR || it.endsWith("_door") || it.endsWith("_fence_gate") || it.endsWith("_carpet") ||
            retainedGround && p.y > snapshot.origin.y && it == "barrier"
    }
    private fun blocked(p: ArcSchematicPoint, block: ArcSchematicPoint?) = block != null && p.x == block.x && p.z == block.z &&
        p.y.toLong() in block.y.toLong() - 1..block.y.toLong()
    /** The keys are the visited set. Each first visit also records the shortest route back to a seed. */
    private fun flood(block: ArcSchematicPoint?): Map<ArcSchematicPoint, ArcSchematicPoint?> {
        val parents = hashMapOf<ArcSchematicPoint, ArcSchematicPoint?>()
        val frontier = ArrayDeque<ArcSchematicPoint>()
        fun enqueue(next: ArcSchematicPoint, from: ArcSchematicPoint?) {
            if (!blocked(next, block) && next !in parents) {
                parents[next] = from
                frontier.addLast(next)
            }
        }
        for (seed in seeds) enqueue(seed, null)
        while (frontier.isNotEmpty()) {
            val current = frontier.removeFirst()
            if (block == null) {
                eachNeighbor(current) { standing[it]?.let { next -> enqueue(next, current) } }
            } else {
                val adjacent = edges.getOrPut(current) {
                    buildList(4) { eachNeighbor(current) { standing[it]?.let { next -> add(next) } } }
                }
                for (next in adjacent) enqueue(next, current)
            }
        }
        return parents
    }

    private companion object {
        val DIRECTIONS = listOf(1 to 0, 0 to 1, -1 to 0, 0 to -1)
        val HEIGHTS = intArrayOf(0, 1, -1)
        val OPEN = setOf("structure_void", "barrier", "water", "lava")
        val BAD_SUFFIXES = listOf("shulker_box", "_bed", "_fence", "_fence_gate", "_wall", "_pane", "_leaves",
            "_door", "_trapdoor", "_torch", "_sign", "_sapling", "_carpet", "_rail", "_button", "_pressure_plate")
        val AIR = setOf("air", "cave_air", "void_air")
        val UNSAFE_SUPPORT = AIR + setOf("structure_void", "barrier", "water", "lava", "fire", "soul_fire",
            "campfire", "soul_campfire", "magma_block", "cactus", "torch", "ladder", "chain", "lantern", "soul_lantern",
            "rail", "lever", "tripwire", "tripwire_hook", "redstone_wire", "iron_bars", "snow", "vine")
    }
}
