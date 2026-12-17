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

    /** Three floor blocks immediately in front of the current noticeboard, never the barrel behind them. */
    private fun boardMouth(board: CivBuilding, route: List<CivPosition>): List<CivPosition>? {
        val cross = CivsTownStreets.CROSS
        if (board.type != BuildingType.PLAN_BOARD || board.schematicId != CivsPlanBoardBlueprint.SCHEMATIC_ID ||
            board.level != 1 || route.size != cross + 3 || route.last() != board.entrance) return null
        val start = route.first()
        val dx = route[1].x - start.x
        val dz = route[1].z - start.z
        val root = route[cross]
        val front = CivsAutonomousGeometry.frontage(board)
        if (front.x != -dx || front.z != -dz || !CivsTownStreets.matchesLead(route, dx, dz) ||
            route[cross + 1] != root.copy(x = root.x + dx, z = root.z + dz) ||
            route.last() != root.copy(x = root.x + 2 * dx, z = root.z + 2 * dz)) return null
        return (-1..1).map { side -> CivPosition(board.entrance.x + side * dz, root.y - 1, board.entrance.z - side * dx) }
    }

    private fun entry(target: CivRoadUpkeep) = target.route?.let { section(it) ?: boardMouth(target.source, it) }

    /** Do not mistake a signed sidewalk (or its unproved replacement) for ordinary rock. */
    fun crossing(target: CivRoadUpkeep) = entry(target)?.contains(target.floor) == true

    /** STREET pages predate the straight board crossing. Keep their signed bed lanes
     * independent of the builder's grouped payment. Older elbows already used grouped jobs. */
    fun streetJobs(jobs: List<CivRoadUpkeep>) = sequence {
        for (job in jobs) {
            val row = job.stairRow
            if (row?.curb != null && boardMouth(job.source, job.route.orEmpty()) != null) yieldAll(row.lanes(job))
            else yield(job)
        }
    }

    fun jobs(city: Settlement, access: CivAutonomousAccess, targets: List<CivRoadUpkeep>): List<CivRoadUpkeep> {
        if (access.pavedWalks.isEmpty() || city.inventory?.mode != CivStorageMode.PHYSICAL) return emptyList()
        val hall = city.buildings.singleOrNull { it.type == BuildingType.TOWN_HALL && it.phase == BuildingPhase.ACTIVE }
            ?: return emptyList()
        val front = CivsAutonomousGeometry.frontage(hall)
        // The global XZ set alone cannot sign a row. Its donor owns all three
        // validated platform cells at the height of the same flat junction.
        val board = city.buildings.singleOrNull { it.type == BuildingType.PLAN_BOARD && it.phase == BuildingPhase.ACTIVE }
        val mouth = board?.let { sign ->
            val proof = access.sharedRoadCaptures[sign.id] ?: return@let null
            if (!proof.sameLevel || proof.route != access.routes[sign.id] || proof.route.firstOrNull() != hall.entrance ||
                !CivsTownStreets.matchesLead(proof.route, front.x, front.z)) return@let null
            boardMouth(sign, proof.route)
        }
        val donors = buildList {
            for (capture in access.sharedRoadCaptures.values) {
                if (capture.pavedWalks.isEmpty() || capture.route.first() != hall.entrance ||
                    !CivsTownStreets.matchesLead(capture.route, front.x, front.z)) continue
                val row = section(capture.route, opposite = true) ?: continue
                val current = access.routes[capture.source.id] ?: continue
                if (section(current, opposite = true) != row) continue
                fun signed(points: List<CivPosition>) = points.all { civsTerrainKey(it.x, it.z) in capture.pavedWalks }
                if (signed(row)) add(row to capture.capture)
                if (mouth != null && capture.sameLevel && row[1].y == mouth[1].y && signed(mouth)) add(mouth to capture.capture)
            }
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
                entry(centre) != row || !plain(lanes, centre)) return@mapNotNull null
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
        require(plain(lanes, centre) && lanes.map { it.floor } == entry(centre))
    }
}
