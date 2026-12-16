package ru.arc.civs

/** The outside of the first elbow used to close a later street with three sidewalk blocks. */
internal object CivsRoadCurb {
    const val STONE = "minecraft:andesite"

    private fun section(route: List<CivPosition>, opposite: Boolean = false): List<CivPosition>? {
        val cross = CivsTownStreets.CROSS
        if (route.size <= cross + 2) return null
        val start = route.first()
        val dx = route[1].x - start.x
        val dz = route[1].z - start.z
        if (!CivsTownStreets.matchesLead(route, dx, dz)) return null
        val root = route[cross]
        val turn = route[cross + 1]
        val sx = turn.x - root.x
        val sz = turn.z - root.z
        if (sx * dx + sz * dz != 0 || kotlin.math.abs(sx) + kotlin.math.abs(sz) != 1 ||
            turn.y != root.y || !opposite && route[cross + 2] != root.copy(x = root.x + 2 * sx, z = root.z + 2 * sz)) return null
        val offset = if (opposite) -2 else 2
        return (-1..1).map { lane -> CivPosition(root.x + sx * offset + lane * dx, root.y - 1, root.z + sz * offset + lane * dz) }
    }

    /** Do not mistake a signed sidewalk (or its unproved replacement) for ordinary rock. */
    fun crossing(target: CivRoadUpkeep) = target.route?.let { section(it)?.contains(target.floor) } == true

    fun jobs(city: Settlement, access: CivAutonomousAccess, targets: List<CivRoadUpkeep>): List<CivRoadUpkeep> {
        if (access.pavedWalks.isEmpty() || city.inventory?.mode != CivStorageMode.PHYSICAL) return emptyList()
        val hall = city.buildings.singleOrNull { it.type == BuildingType.TOWN_HALL && it.phase == BuildingPhase.ACTIVE }
            ?: return emptyList()
        val front = CivsAutonomousGeometry.frontage(hall)
        // The global XZ set alone cannot sign a row. Its donor owns all three
        // validated platform cells at the height of the same flat junction.
        val donors = access.sharedRoadCaptures.values.mapNotNull { capture ->
            if (capture.pavedWalks.isEmpty() || capture.route.first() != hall.entrance ||
                !CivsTownStreets.matchesLead(capture.route, front.x, front.z)) return@mapNotNull null
            val row = section(capture.route, opposite = true) ?: return@mapNotNull null
            if (row.any { civsTerrainKey(it.x, it.z) !in capture.pavedWalks } ||
                access.routes[capture.source.id]?.let { section(it, opposite = true) } != row) return@mapNotNull null
            row to capture.capture
        }
        if (donors.isEmpty()) return emptyList()
        val signed = donors.flatMapTo(hashSetOf()) { it.first }
        val cells = targets.asSequence().filter { it.floor in signed }.associateBy { it.floor }
        return donors.groupBy({ it.first }, { it.second }).mapNotNull { (row, candidates) ->
            val proof = candidates.singleOrNull() ?: return@mapNotNull null
            val lanes = row.map { cells[it] ?: return@mapNotNull null }
            val centre = lanes[1]
            val route = centre.route ?: return@mapNotNull null
            if (route.first() != hall.entrance || access.sharedRoadCaptures[centre.source.id] == null ||
                section(route) != row || !plain(lanes, centre)) return@mapNotNull null
            centre.copy(stairRow = CivRoadStairRow(listOf(lanes[0], lanes[2]), curb = proof))
        }
    }

    private fun plain(lanes: List<CivRoadUpkeep>, centre: CivRoadUpkeep) = lanes.all {
        it.source == centre.source && it.route == centre.route && it.after == CivsRoadFork.PATH &&
            it.stairRow == null && it.routeOverride == null && it.wallCleanup == null && it.forkPartner == null &&
            it.junction == null && it.hall == null && !it.requirePreparedCap && it.verge == null
    }

    fun validate(centre: CivRoadUpkeep) {
        val row = requireNotNull(centre.stairRow)
        require(requireNotNull(row.curb).valid() && row.wings.size == 2 && !row.turnFlight && !row.levelCut &&
            !row.formerHallBank && !row.fullDescent && row.retiredGrade == null && row.deckPeer == null)
        val lanes = row.lanes(centre)
        require(plain(lanes, centre) && lanes.map { it.floor } == section(requireNotNull(centre.route)))
    }
}
