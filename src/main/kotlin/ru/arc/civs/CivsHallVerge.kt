package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/** Rejoin the turf beyond a paid street crossing the Hall's entrance. The street is a read-only
 * height reference. Every new column bears on its own observed ground, never on a road block. */
internal object CivsHallVerge {
    fun street(hall: CivBuilding, window: CivPlatformEdgeWindow, access: CivAutonomousAccess):
        Pair<CivPerimeterCapture, List<CivPosition>> {
        val direction = if (window.first == 0) 1 else -1
        val width = window.last - window.first + 1
        for ((id, capture) in access.sharedRoadCaptures) {
            if (capture.source.type.isInfrastructure) continue
            val route = access.routes[id] ?: continue
            if (route.size <= width || route.first() != hall.entrance ||
                route.take(width + 1) != capture.route.take(width + 1)) continue
            // The crest must reach a level continuation. A turn or an independently regraded
            // shoulder cannot establish where the verge starts.
            if ((0..width).any { i ->
                val p = route[i]
                p != window.point(hall, direction * i, -1, p.y) ||
                    i > 0 && p.y - route[i - 1].y !in -1..0
            } || route[width].y != route[width - 1].y) continue
            val edge = (window.first..window.last).map { side ->
                window.point(hall, side, 0, route[abs(side)].y - 1)
            }
            if (edge.all { CivsAutonomousTerraform.roadProfileContains(route, it) }) return capture.capture to edge
        }
        throw CivsRejection("platform-edge-source")
    }

    /** Preview and cold validation use the same observations. A grade follows an intact shelf,
     * spreads only into air or low cover, and has to reach untouched turf by the last row. */
    fun shape(city: Settlement, hall: CivBuilding, window: CivPlatformEdgeWindow, id: UUID, proof: String,
        edge: List<CivPosition>, read: (CivPosition) -> String): CivPlatformEdgeReceipt? {
        val seen = linkedMapOf<CivPosition, String>()
        fun at(p: CivPosition) = seen.getOrPut(p) {
            edgeRequire(city.contains(p.x, p.z), "outside-city", p)
            read(p).also { edgeRequire(it.length in 1..CivsStore.MAX_BLOCK_STATE_CHARS, "platform-edge-proof") }
        }
        val grade = hall.anchor.y
        val direction = if (window.first == 0) 1 else -1
        edgeRequire(edge.size == window.last - window.first + 1, "platform-edge-proof")
        val changes = linkedMapOf<CivPosition, CivPlanBlock>()
        val profiles = mutableListOf<List<CivPosition>>()
        for ((i, rim) in edge.withIndex()) {
            val side = window.first + i
            edgeRequire(rim == window.point(hall, side, 0, rim.y) && rim.y in grade - 2..grade &&
                (side != 0 || rim.y == grade), "platform-edge-source", rim)
            val next = edge.getOrNull(i + direction)
            edgeRequire(next == null || next.y - rim.y in -1..0, "platform-edge-source", rim)
            val paving = at(rim)
            edgeRequire(paving == "minecraft:dirt_path" || paving == "minecraft:coarse_dirt" ||
                next != null && next.y == rim.y - 1 &&
                paving == CivsSettlementLayout.pathStair(city.style, next.x - rim.x, next.z - rim.z),
                "platform-edge-source", rim)
            val profile = mutableListOf(rim)
            for (depth in 1..window.reach) {
                val old = (grade downTo grade - CivsPlatformEdge.HEIGHT).firstNotNullOfOrNull { y ->
                    val p = window.point(hall, side, depth, y)
                    p.takeUnless { CivsPlatformEdge.fillable(at(p)) }
                } ?: throw CivsRejection("platform-edge-ground")
                val turf = at(old)
                edgeRequire(turf == CivsEntrancePath.GRASS || turf == "minecraft:podzol[snowy=false]",
                    "platform-edge-material", old)
                val previous = profile.last().y
                val y = maxOf(old.y, previous - 1)
                edgeRequire(y <= previous + 1 && y - old.y <= CivsPlatformEdge.MAX_CHANGE &&
                    (depth < window.reach || y == old.y), "platform-edge-no-join", old)
                if (y > old.y) {
                    // A lone turf block over an open cavity is not a foundation.
                    val below = old.copy(y = old.y - 1)
                    edgeRequire(below.y >= grade - CivsPlatformEdge.HEIGHT && CivsPlatformEdge.stableSoil(at(below)),
                        "platform-edge-support", below)
                }
                val floor = old.copy(y = y)
                if (profiles.isNotEmpty())
                    edgeRequire(abs(profiles.last()[depth].y - y) <= 1, "platform-edge-no-join", floor)
                profile += floor
                for (level in old.y + 1..y) {
                    val p = old.copy(y = level)
                    val cell = CivPlanBlock(p, at(p), if (level == y) turf else "minecraft:dirt")
                    edgeRequire(CivsPlatformEdge.validChange(cell, floor, cut = false), "platform-edge-material", p)
                    changes[p] = cell
                    CivsPlatformEdge.neighbors(p).forEach { at(it) }
                }
            }
            for ((index, floor) in profile.withIndex()) for (dy in 1..CivsPlatformEdge.clearance(profile, index)) {
                val above = floor.copy(y = floor.y + dy)
                edgeRequire(CivsPlatformEdge.fillable(at(above)), "platform-edge-clearance", above)
            }
            profiles += profile
        }
        if (changes.isEmpty()) return null
        val witnesses = seen.filterKeys { it !in changes }.map { (p, data) -> CivPlatformEdgeWitness(p, data) }
        return CivPlatformEdgeReceipt(hall.id, window, id, proof, false, profiles, witnesses, changes.values.toList())
    }
}
