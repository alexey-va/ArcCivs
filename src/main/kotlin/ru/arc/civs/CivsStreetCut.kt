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

    fun sameFamilyUpgrade(old: CivBuilding, current: CivBuilding): Boolean =
        old.level in 1 until current.level && old.schematicId.endsWith("/level" + old.level) &&
            current.schematicId.endsWith("/level" + current.level) &&
            old.schematicId.substringBeforeLast('/') == current.schematicId.substringBeforeLast('/')

    fun street(city: Settlement, building: CivBuilding, window: CivPlatformEdgeWindow, access: CivAutonomousAccess,
        plans: List<CivPlacementPlan>): Street {
        // roadProfile covers the centre and one block on either side, also at turns.
        // Match that footprint without building the whole town's paving for a local cut.
        val a = window.point(building, window.first, lanes.first)
        val b = window.point(building, window.last, lanes.last)
        val xs = (minOf(a.x, b.x) - 1)..(maxOf(a.x, b.x) + 1)
        val zs = (minOf(a.z, b.z) - 1)..(maxOf(a.z, b.z) + 1)
        fun touches(route: List<CivPosition>) = route.any { it.x in xs && it.z in zs }
        val retired = CivsWallApproachCleanup.retired(city, access.routes)
        val owners = access.publicRoutes(city, retired).filterValues(::touches)
        // A missing projection is not permission. A stale capture can be omitted from
        // access altogether and its active owner's payment can still cross this bank.
        for (plan in plans) {
            val id = plan.building.id
            if (id !in owners && id !in retired && city.building(id)?.phase == BuildingPhase.ACTIVE &&
                plan.terrain?.route?.let(::touches) == true) rejectSource("missing-capture")
        }
        for ((key, grade) in city.roadRouteOverrides.orEmpty()) {
            if (!touches(grade.originalRoute) && !touches(grade.route)) continue
            if (owners.keys.none { it.toString() == key } && retired.none { it.toString() == key })
                rejectSource("projected-route")
        }
        // Each overlapping owner must independently prove this entire cross-section,
        // including the grade and direction of every stair. Never join partial claims.
        val streets = owners.toSortedMap().map { (id, route) ->
            witnessedStreet(city, building, window, access, id, route, plans)
        }
        val first = streets.firstOrNull() ?: rejectSource("missing-route")
        if (streets.size == 1) return first
        if (streets.any { it.tread != first.tread }) rejectSource("conflicting-grades")
        return Street(CivsPlatformEdge.digest(streets.map { it.proof }), first.tread)
    }

    // A refit may move its control without moving the street. Bind the original building as
    // well as the current one. Every owner must still reproduce the entire street section.
    private fun foundingOwner(city: Settlement, owner: CivSharedRoadCapture, plans: List<CivPlacementPlan>): CivBuilding {
        val current = owner.source
        val plan = plans.singleOrNull { it.building.id == current.id } ?: rejectSource("missing-capture")
        val old = plan.building
        if (plan.adminPlacement || plan.cityId != city.id || plan.worldId != city.worldId ||
            plan.id != owner.capture.id || plan.capturedSha256 != owner.capture.sha256 ||
            plan.terrain?.route != owner.route) rejectSource("missing-capture")
        if (!retainedUpgrade(old, current)) rejectSource("owner-upgraded")
        return old
    }

    fun retainedUpgrade(old: CivBuilding, current: CivBuilding): Boolean =
        sameFamilyUpgrade(old, current) && current.phase == BuildingPhase.ACTIVE &&
            current.control != null && old.control != null &&
            old.phase in setOf(BuildingPhase.ACTIVE, BuildingPhase.CONSTRUCTING) &&
            old.copy(level = current.level, schematicId = current.schematicId, phase = current.phase,
                production = current.production, control = current.control) == current

    private fun witnessedStreet(city: Settlement, building: CivBuilding, window: CivPlatformEdgeWindow,
        access: CivAutonomousAccess, id: java.util.UUID, route: List<CivPosition>,
        plans: List<CivPlacementPlan>): Street {
        val owner = access.sharedRoadCaptures[id] ?: rejectSource("missing-capture")
        if (id == building.id || owner.source != city.building(id) || owner.source.type.isInfrastructure)
            rejectSource("ineligible-owner")
        val paid = access.routes[id] ?: rejectSource("missing-route")
        // Access can fall back to the retained route while two saves disagree.
        // An existing payment must corroborate both ends of that transition.
        city.roadRouteOverrides?.get(id.toString())?.let {
            if (it.originalRoute != owner.route || it.route != paid) rejectSource("projected-route")
        }
        val founding = if (owner.sameLevel) null else foundingOwner(city, owner, plans)
        val visible = section(city, building, window, route)
        // The hall may replace a prefix or a paid repair may move a distant stair.
        // Compare both end neighbours, the centreline and every oriented tread.
        if (paid != route || founding != null && owner.route != route) {
            if (visible.line == null) rejectSource("partial-span")
            fun requireMatch(other: List<CivPosition>) {
                if (other != route && section(city, building, window, other) != visible) rejectSource("projected-route")
            }
            requireMatch(paid)
            if (owner.route != paid) requireMatch(owner.route)
        }
        // Keep the original byte sequence for existing same-level receipts.
        val proof = mutableListOf<Any>(building, owner.source, owner.capture, owner.route, route)
        if (founding != null) proof.add(founding)
        if (paid != route) proof.add(paid)
        return Street(CivsPlatformEdge.digest(proof), visible.tread)
    }

    private data class Section(val line: List<CivPosition>?, val tread: List<CivPlatformEdgeWitness>)

    private fun section(city: Settlement, building: CivBuilding, window: CivPlatformEdgeWindow,
        route: List<CivPosition>): Section {
        val indices = (window.first..window.last).map { axis ->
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
        val start = minOf(indices.first(), indices.last()) - 1
        val end = maxOf(indices.first(), indices.last()) + 1
        val line = if (start >= 0 && end <= route.lastIndex) route.subList(start, end + 1) else null
        return Section(line, lanes.flatMap { row(it) })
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
