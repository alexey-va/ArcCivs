package ru.arc.civs

import kotlin.math.abs

/** Two sloping strips between a signed yard and the intact grass lip beside a paid three-wide road.
 * Only one straight, current street can supply the datum. The lip and the road are read-only. */
internal object CivsStreetCut {
    const val FAR_LANE = 6
    private val lanes = 4..FAR_LANE

    data class Street(val proof: String, val tread: List<CivPlatformEdgeWitness>)

    // The operator can distinguish a rejected source from a changed block without a world dump.
    // Keep the domain reason stable for existing maintenance and replay callers.
    internal fun rejectSource(check: String): Nothing =
        throw CivsRejection("platform-edge-street", mapOf("streetCheck" to check))

    fun street(city: Settlement, building: CivBuilding, window: CivPlatformEdgeWindow, access: CivAutonomousAccess): Street {
        val span = window.first..window.last
        val strip = span.flatMap { axis -> lanes.map { window.point(building, axis, it) } }
            .mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
        val owners = access.publicRoutes(city).filterValues { route ->
            CivsAutonomousTerraform.roadProfile(route).keys.any { it in strip }
        }
        // Each overlapping owner must independently prove this entire cross-section,
        // including the grade and direction of every stair. Never join partial claims.
        val streets = owners.toSortedMap().map { (id, route) ->
            witnessedStreet(city, building, window, access, id, route)
        }
        val first = streets.firstOrNull() ?: rejectSource("missing-route")
        if (streets.size == 1) return first
        if (streets.any { it.tread != first.tread }) rejectSource("conflicting-grades")
        return Street(CivsPlatformEdge.digest(streets.map { it.proof }), first.tread)
    }

    private fun witnessedStreet(city: Settlement, building: CivBuilding, window: CivPlatformEdgeWindow,
        access: CivAutonomousAccess, id: java.util.UUID, route: List<CivPosition>): Street {
        val span = window.first..window.last
        val owner = access.sharedRoadCaptures[id] ?: rejectSource("missing-capture")
        if (id == building.id || owner.source != city.building(id) || owner.source.type.isInfrastructure)
            rejectSource("ineligible-owner")
        if (!owner.sameLevel) rejectSource("owner-upgraded")
        if (route != access.routes[id]) rejectSource("projected-route")
        val indices = span.map { axis ->
            val p = window.point(building, axis, 5)
            route.indexOfFirst { it.x == p.x && it.z == p.z }
        }
        val stride = indices[1] - indices[0]
        if (abs(stride) != 1 || indices.any { it !in route.indices } ||
            indices.zipWithNext().any { (a, b) -> b - a != stride }) rejectSource("partial-span")
        val grades = CivsAutonomousTerraform.roadProfile(route).mapValues { it.value.y }
        fun row(distance: Int) = indices.mapIndexed { i, index ->
            val p = window.point(building, window.first + i, distance, route[index].y - 1)
            edgeRequire(grades[civsTerrainKey(p.x, p.z)] == p.y && p.y - building.anchor.y in 3..7,
                "platform-edge-street", p)
            CivPlatformEdgeWitness(p, CivsSettlementLayout.pathPavement(p, grades, city.style))
        }
        return Street(CivsPlatformEdge.digest(listOf(building, owner.source, owner.capture, owner.route, route)), lanes.flatMap { row(it) })
    }

    fun turf(state: String) = state == CivsEntrancePath.GRASS || state == "minecraft:grass_block[snowy=true]"

    fun verify(street: Street?, state: (CivPosition) -> String) {
        for ((p, paving) in (street ?: throw CivsRejection("platform-edge-street")).tread) {
            val actual = state(p)
            edgeRequire(actual == paving || paving == "minecraft:dirt_path" && actual == "minecraft:coarse_dirt",
                "platform-edge-street", p)
        }
    }

    // A two-block bank is not a stair. Check its untouched lip even when ordinary
    // path clearance ends on the lower tread, both during preview and replay.
    fun verifyLip(lip: CivPosition, state: (CivPosition) -> String) {
        val cover = state(lip.copy(y = lip.y + 1))
        edgeRequire((cover == CivsPlatformEdge.THIN_SNOW || CivsPlatformEdge.fillable(cover)) &&
            state(lip.copy(y = lip.y + 2)) == "minecraft:air", "platform-edge-clearance", lip)
    }

    /** Rounding down moves the shorter of the three rises next to the yard. */
    fun level(grade: Int, crest: Int, distance: Int) = grade + (crest - grade) * distance / 3

    fun validate(window: CivPlatformEdgeWindow, building: CivBuilding, profiles: List<List<CivPosition>>,
        witnesses: List<CivPlatformEdgeWitness>, used: MutableSet<CivPosition>) {
        val grade = building.anchor.y
        for ((index, profile) in profiles.withIndex()) {
            val crest = profile.last().y
            edgeRequire(profile.size == 4 && crest - grade in 4..6 &&
                profile.indices.all { profile[it].y == level(grade, crest, it) } &&
                (index == 0 || abs(profiles[index - 1].last().y - crest) <= 1), "platform-edge-profile")
            val treads = lanes.map { distance ->
                val road = window.point(building, window.first + index, distance)
                witnesses.singleOrNull { it.position.x == road.x && it.position.z == road.z }
                    ?.position ?: throw CivsRejection("platform-edge-street")
            }
            verifyLip(profile.last()) { p ->
                used += p
                witnesses.singleOrNull { it.position == p }?.state ?: throw CivsRejection("platform-edge-proof")
            }
            edgeRequire(treads.all { it.y == treads.first().y } && abs(treads.first().y.toLong() - crest) <= 2 &&
                witnesses.any { it.position == profile.last() && turf(it.state) }, "platform-edge-street")
            used += treads
        }
    }
}
