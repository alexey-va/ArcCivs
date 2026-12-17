package ru.arc.civs

import kotlin.math.abs

/** One side of a verified straight street. The caller owns the signed route, its other
 * two lanes, all land reservations and native checks. No grade or material comes from arguments. */
internal object CivsRoadSlope {
    const val REACH = 5 // Four editable columns and a retained join.
    private const val AIR = "minecraft:air"
    private const val DIRT = "minecraft:dirt"
    private const val TURF = "minecraft:grass_block[snowy=false]"
    private const val SHORT = "minecraft:short_grass"
    private const val LOWER = "minecraft:tall_grass[half=lower]"
    private const val UPPER = "minecraft:tall_grass[half=upper]"
    private val bearing = setOf(DIRT, "minecraft:stone", "minecraft:granite", "minecraft:andesite", "minecraft:diorite")
    private const val BUSH = "minecraft:bush"
    private val cover = setOf(AIR, SHORT, LOWER, UPPER, BUSH)
    // The caller must additionally match each observed tread to its signed style and direction.
    private val stair = Regex("""minecraft:(oak|spruce|dark_oak)_stairs\[facing=(north|south|east|west),half=bottom,shape=straight,waterlogged=false]""")

    data class Shape(val profiles: List<List<CivPosition>>, val cells: List<CivPlanBlock>,
        val witnesses: List<CivPlatformEdgeWitness>)

    private fun check(edge: List<CivPosition>, dx: Int, dz: Int) {
        edgeRequire(edge.size in 6..26 && dx in -1..1 && dz in -1..1 && abs(dx) + abs(dz) == 1, "platform-edge-window")
        val sx = edge[1].x.toLong() - edge[0].x
        val sz = edge[1].z.toLong() - edge[0].z
        edgeRequire(abs(sx) + abs(sz) == 1L && sx * dx + sz * dz == 0L && edge.all {
            it.x in -30_000_000..30_000_000 && it.z in -30_000_000..30_000_000 && it.y in -4094..4087
        } && edge.zipWithNext().all { (a, b) ->
            b.x.toLong() - a.x == sx && b.z.toLong() - a.z == sz && abs(b.y - a.y) <= 1
        }, "platform-edge-window")
    }

    /** edge includes one untouched end row on either side. Its Y is the pavement block, not feet. */
    fun samples(edge: List<CivPosition>, dx: Int, dz: Int): List<CivPosition> {
        check(edge, dx, dz)
        return buildList {
            for (p in edge) for (d in 0..REACH) for (y in p.y - 2..p.y + 9)
                add(CivPosition(p.x + dx * d, y, p.z + dz * d))
        }
    }

    /** Preview and cold replay take precisely the same ordered reads. For a saved proposal,
     * supply changes[p]?.before ?: witnesses[p]?.state ?: reject; compare the entire result. */
    fun shape(edge: List<CivPosition>, dx: Int, dz: Int, read: (CivPosition) -> String): Shape? {
        check(edge, dx, dz)
        val seen = linkedMapOf<CivPosition, String>()
        val changes = linkedMapOf<CivPosition, CivPlanBlock>()
        fun at(p: CivPosition) = seen.getOrPut(p) {
            read(p).also { edgeRequire(it.length in 1..CivsStore.MAX_BLOCK_STATE_CHARS, "platform-edge-proof", p) }
        }
        fun done(p: CivPosition) = changes[p]?.after ?: at(p)
        fun add(p: CivPosition, after: String) {
            edgeRequire(changes.putIfAbsent(p, CivPlanBlock(p, at(p), after)) == null &&
                changes.size <= CivsPlatformEdge.WRITES, "platform-edge-size", p)
        }
        fun high(p: CivPosition, n: Int) = p.copy(y = p.y + n)
        fun side(p: CivPosition, n: Int) = p.copy(x = p.x + dx * n, z = p.z + dz * n)
        fun canopy(p: CivPosition, clear: Boolean) {
            val a = high(p, 1)
            val b = high(p, 2)
            when (done(a)) {
                AIR -> Unit
                SHORT -> if (clear) add(a, AIR)
                BUSH -> edgeRequire(!clear, "platform-edge-tree", a)
                LOWER -> {
                    edgeRequire(done(b) == UPPER && done(high(p, 3)) == AIR, "platform-edge-tree", b)
                    if (clear) { add(b, AIR); add(a, AIR) }
                    return
                }
                else -> throw CivsRejection("platform-edge-tree", mapOf("x" to "${a.x}", "y" to "${a.y}", "z" to "${a.z}"))
            }
            edgeRequire(done(b) == AIR, "platform-edge-tree", b)
        }
        // A ray must end on existing grass no more than one step from its last slope.
        // Never skip an air pocket or continue digging behind an already joined surface.
        fun join(mid: CivPosition, end: Boolean = false): CivPosition {
            // A paid stone curb is read-only. It can terminate a strip at the exact
            // street height, never authorize cutting, raising or replacing it.
            if (end && at(mid) == "minecraft:andesite") {
                edgeRequire(at(high(mid, -1)) in bearing, "platform-edge-support", mid)
                canopy(mid, false)
                return mid
            }
            val p = (1 downTo -1).map { high(mid, it) }.firstOrNull { done(it) == TURF }
            edgeRequire(p != null, "platform-edge-no-join", mid)
            return requireNotNull(p).also {
                edgeRequire(done(high(it, -1)) in bearing, "platform-edge-support", it)
                canopy(it, false)
            }
        }
        val profiles = edge.mapIndexed { i, tread ->
            val profile = mutableListOf(tread)
            for (d in 1..REACH) {
                val normal = high(side(tread, d), d)
                val guard = i == 0 || i == edge.lastIndex
                if (guard || d == REACH || at(normal) != DIRT) {
                    profile += join(high(normal, -1), guard)
                    break
                }
                // A lone spine may stand between the road and a lower finished yard.
                // Keep the crest at pavement height only if the far side is exactly
                // one lower and open. A higher bank has no outside bearing there.
                val far = side(tread, 2)
                val low = d == 1 && at(far) == AIR && at(high(far, -1)) == TURF
                val floor = if (low) high(normal, -1) else normal
                edgeRequire(at(floor) == DIRT && at(high(floor, -1)) in bearing, "platform-edge-support", floor)
                var top = floor
                while (at(top) == DIRT && top.y < tread.y + REACH) top = high(top, 1)
                edgeRequire(at(top) == TURF, "platform-edge-material", top)
                canopy(top, true)
                for (y in top.y downTo floor.y + 1) add(top.copy(y = y), AIR)
                add(floor, TURF)
                profile += floor
                if (low) {
                    profile += join(far)
                    break
                }
            }
            for ((j, p) in profile.withIndex()) for (k in 1..CivsPlatformEdge.clearance(profile, j)) {
                val above = high(p, k)
                edgeRequire(if (j == 0) done(above) == AIR else done(above) in cover, "platform-edge-clearance", above)
            }
            profile.toList()
        }
        if (changes.isEmpty()) return null
        // Check the final terrain in both directions. The old flanks and the taper must
        // match even where a neighbouring ray already met the hill at a shorter distance.
        for ((i, profile) in profiles.withIndex()) for (d in 1 until profile.lastIndex) {
            val floor = profile[d]
            for (j in listOf(i - 1, i + 1)) {
                val adjacent = side(edge[j], d).copy(y = floor.y)
                val peer = profiles[j].getOrNull(d)
                if (peer == null) join(adjacent)
                else edgeRequire(abs(peer.y - floor.y) <= 1, "platform-edge-no-join", adjacent)
            }
        }
        for (c in changes.values) for (near in CivsPlatformEdge.neighbors(c.position)) {
            val old = at(near)
            val road = near in edge && c.after == TURF && (old == "minecraft:dirt_path" ||
                old == "minecraft:coarse_dirt" || stair.matches(old))
            edgeRequire(road || old in cover || old == TURF || old in bearing, "platform-edge-side", near)
        }
        val witnesses = seen.filterKeys { it !in changes }.map { (p, state) -> CivPlatformEdgeWitness(p, state) }
        edgeRequire(witnesses.size in 1..CivsPlatformEdge.WITNESSES, "platform-edge-size")
        return Shape(profiles, changes.values.toList(), witnesses)
    }
}
