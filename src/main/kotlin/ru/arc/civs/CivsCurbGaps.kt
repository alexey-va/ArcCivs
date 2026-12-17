package ru.arc.civs

import kotlin.math.abs

/** One bounded, explicitly requested pass over old sidewalk omissions. There is
 * no tick job. A bare grass block alone never proves that a curb was intended. */
internal object CivsCurbGaps {
    const val LIMIT = 32
    private const val AIR = "minecraft:air"
    private const val STONE = CivsRoadCurb.STONE
    private const val PATH = CivsStreetStairs.PATH
    private data class Gap(val floor: CivPosition, val owner: CivPerimeterCapture,
        val neighbors: List<CivPlatformEdgeWitness>, val board: CivPerimeterCapture?)

    fun source(city: Settlement, hall: CivBuilding, window: CivPlatformEdgeWindow, saved: CivPlacementPlan,
        plans: List<CivPlacementPlan>): CivPlatformEdgeSource {
        val plan = city.autonomy?.plan
        val grid = plan?.grid ?: throw CivsRejection("platform-edge-source")
        edgeRequire(city.inventory?.mode == CivStorageMode.PHYSICAL, "platform-edge-source")
        val door = hall.entrance
        val front = CivsAutonomousGeometry.frontage(hall)
        val parks = grid.parks.map { CivsGridStreets.frontage(grid, it, -CivsTownGreen.template(it).bounds.min.x) }
        val access = CivAutonomousAccess.from(city, plans)
        val active = access.routes.values.flatMapTo(hashSetOf()) { CivsAutonomousTerraform.roadProfile(it).values }
        val busy = active.mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
        for (route in plan.routes.values) busy.addAll(CivsAutonomousTerraform.roadProfile(route).keys)
        // Old receipts and their paid replacements remain reserved even if
        // access cannot load the current owner into the traversable network.
        for (change in city.roadRouteOverrides.orEmpty().values) {
            busy.addAll(CivsAutonomousTerraform.roadProfile(change.originalRoute).keys)
            busy.addAll(CivsAutonomousTerraform.roadProfile(change.route).keys)
        }
        fun hold(p: CivPosition) { busy += civsTerrainKey(p.x, p.z) }
        for (record in plans) record.terrain?.let { terrain ->
            busy.addAll(CivsAutonomousTerraform.roadProfile(terrain.route).keys)
            for (cell in terrain.blocks) hold(cell.position)
            terrain.requiredGrass.orEmpty().forEach(::hold)
            terrain.paidGateFloors.orEmpty().forEach(::hold)
            terrain.waterFloors().forEach(::hold)
        }
        // Three old stones in front of the noticeboard can now be an open path.
        // Count them only as witnesses, never as candidates for closing the entry.
        val board = access.sharedRoadCaptures.values.singleOrNull { it.source.type == BuildingType.PLAN_BOARD }
        val mouth = board?.takeIf { it.sameLevel && it.route == access.routes[it.source.id] &&
            it.route.firstOrNull() == door }?.let { CivsRoadCurb.boardMouth(it.source, it.route) }.orEmpty()
        val gaps = mutableListOf<Gap>()
        val cross = CivsTownStreets.CROSS
        for (owner in access.sharedRoadCaptures.values) {
            if (owner.pavedWalks.size < 2 || owner.route.firstOrNull() != door ||
                !CivsTownStreets.matchesLead(owner.route, front.x, front.z)) continue
            val record = plans.singleOrNull { it.id == owner.capture.id } ?: continue
            val terrain = record.terrain ?: continue
            if (record.building.phase !in setOf(BuildingPhase.ACTIVE, BuildingPhase.CONSTRUCTING) ||
                !owner.sameLevel && !CivsStreetCut.retainedUpgrade(record.building, owner.source)) continue
            val route = access.routes[owner.source.id] ?: continue
            val override = city.roadRouteOverrides?.get(owner.source.id.toString())
            if (override != null && (owner.route != override.originalRoute || route != override.route)) continue
            val stones = terrain.blocks.filter { it.after == STONE && it.position in terrain.platformEdgeCells.orEmpty() &&
                civsTerrainKey(it.position.x, it.position.z) in owner.pavedWalks }.mapTo(hashSetOf()) { it.position }
            val candidates = stones.flatMapTo(hashSetOf()) { CivsPlatformEdge.neighbors(it) }
            for (p in candidates) {
                val key = civsTerrainKey(p.x, p.z)
                if (key in busy || !city.contains(p.x, p.z) ||
                    access.reservedFortificationPorts.any { CivsAutonomousGeometry.horizontalContains(it, p) }) continue
                val x = (p.x - door.x) * front.z - (p.z - door.z) * front.x
                val z = (p.x - door.x) * front.x + (p.z - door.z) * front.z
                if (CivsStreetGrading.entry(grid, parks, x, z)) continue
                val example = CivPlanBlock(p, CivsEntrancePath.GRASS, STONE)
                if (!CivsStreetGrading.valid(record.building, owner.route, example) ||
                    !CivsStreetGrading.valid(record.building, route, example)) continue
                fun at(a: Int, b: Int) = p.copy(x = p.x + a * front.z + b * front.x,
                    z = p.z - a * front.x + b * front.z)
                val side = x.compareTo(0)
                val sign = (z - cross).compareTo(0)
                val axial = abs(x) == 2 && z in 1..cross - 2
                val across = abs(z - cross) == 2 && abs(x) >= 2
                if (!axial && !across) continue
                val ends = when {
                    axial && across -> listOf(at(side, 0), at(0, -1))
                    axial -> listOf(at(0, -1), at(0, 1))
                    else -> listOf(at(-1, 0), at(1, 0))
                }
                if (!stones.containsAll(ends)) continue
                val boardEntry = ends.any { it in mouth }
                val evidence = ends.map { CivPlatformEdgeWitness(it, if (it in mouth) PATH else STONE) }
                val lanes = buildList {
                    if (axial) for (d in 1..3) add(at(-side * d, 0))
                    if (across) for (d in 1..3) add(at(0, -sign * d))
                    if (boardEntry) addAll(mouth)
                }
                if (!active.containsAll(lanes)) continue
                gaps += Gap(p, owner.capture, (evidence + lanes.map { CivPlatformEdgeWitness(it, PATH) }).distinct(),
                    if (boardEntry) requireNotNull(board).capture else null)
            }
        }
        val unique = gaps.groupBy { civsTerrainKey(it.floor.x, it.floor.z) }.values.mapNotNull { it.singleOrNull() }
            .sortedWith(compareBy({ it.floor.x }, { it.floor.z }))
        val page = unique.drop(window.first).take(window.last - window.first + 1)
        val floors = page.map { it.floor }
        val blocked = hashSetOf<Long>()
        civsPlatformReservations(city, floors) { blocked += civsTerrainKey(it.x, it.z) }
        val proof = CivsPlatformEdge.digest(listOf(saved.capturedSha256, door, window, page))
        return CivPlatformEdgeSource(saved.id, proof, emptyMap(), blocked, lanes = floors, totalLanes = unique.size,
            curbNeighbors = page.associate { it.floor to it.neighbors })
    }

    fun samples(source: CivPlatformEdgeSource): List<CivPosition> = buildSet {
        for ((p, neighbors) in source.curbNeighbors) {
            for (dy in -1..3) add(p.copy(y = p.y + dy))
            neighbors.forEach { add(it.position) }
        }
    }.toList()

    fun plan(hall: CivBuilding, window: CivPlatformEdgeWindow, source: CivPlatformEdgeSource,
        native: Map<CivPosition, CivPlatformEdgeCell>, survey: CivsStreetFinish.Survey?): CivPlatformEdgeReceipt? {
        val profiles = mutableListOf<List<CivPosition>>()
        val cells = mutableListOf<CivPlanBlock>()
        val proof = linkedSetOf<CivPlatformEdgeWitness>()
        for ((p, neighbors) in source.curbNeighbors) {
            fun at(dy: Int) = p.copy(y = p.y + dy)
            fun state(dy: Int) = native.getValue(at(dy)).data
            val lower = state(1)
            val upper = CivsCurbPlants.tip(lower)
            val skipped = when {
                civsTerrainKey(p.x, p.z) in source.protected -> "reserved"
                state(0) == STONE && lower == AIR && state(2) == AIR -> "finished"
                state(0) != CivsEntrancePath.GRASS -> "other-floor"
                !native.getValue(at(-1)).support || !CivsPlatformEdge.stableSoil(state(-1)) -> "support"
                neighbors.any { native[it.position]?.data != it.state } -> "changed-rim"
                (upper == null && !CivsCurbPlants.single(lower)) || state(2) != (upper ?: AIR) ||
                    upper != null && state(3) != AIR -> "obstructed"
                else -> null
            }
            if (skipped != null) {
                survey?.observed(skipped)
                continue
            }
            if (upper != null) cells += CivPlanBlock(at(2), upper, AIR)
            cells += CivPlanBlock(at(1), lower, AIR)
            cells += CivPlanBlock(p, state(0), STONE)
            profiles += listOf(p)
            proof += CivPlatformEdgeWitness(at(-1), state(-1))
            proof += CivPlatformEdgeWitness(at(if (upper == null) 2 else 3), AIR)
            proof.addAll(neighbors)
        }
        if (cells.isEmpty()) return null
        return CivPlatformEdgeReceipt(hall.id, window, source.id, source.proof, false, profiles, proof.toList(), cells)
    }

    /** Bound every changed column and witness before requesting any chunk. */
    fun validate(receipt: CivPlatformEdgeReceipt) {
        val edits = receipt.cells
        val witnesses = receipt.witnesses.associate { it.position to it.state }
        edgeRequire(!receipt.cut, "platform-edge-proof")
        var cursor = 0
        for (row in receipt.profiles) {
            val p = row.singleOrNull() ?: throw CivsRejection("platform-edge-proof")
            val top = edits.getOrNull(cursor)?.before?.let(CivsCurbPlants::upper) == true
            val height = if (top) 2 else 1
            val plant = edits.getOrNull(cursor + height - 1)?.before ?: throw CivsRejection("platform-edge-proof")
            if (top) {
                val tip = CivsCurbPlants.tip(plant) ?: throw CivsRejection("platform-edge-proof")
                edgeRequire(edits[cursor++] == CivPlanBlock(p.copy(y = p.y + 2), tip, AIR), "platform-edge-proof")
            } else edgeRequire(CivsCurbPlants.single(plant), "platform-edge-proof")
            edgeRequire(edits[cursor] == CivPlanBlock(p.copy(y = p.y + 1), plant, AIR) &&
                edits.getOrNull(cursor + 1) == CivPlanBlock(p, CivsEntrancePath.GRASS, STONE) &&
                witnesses[p.copy(y = p.y + height + 1)] == AIR &&
                witnesses[p.copy(y = p.y - 1)]?.let(CivsPlatformEdge::stableSoil) == true, "platform-edge-proof")
            cursor += 2
        }
        edgeRequire(cursor == edits.size && witnesses.all { (p, state) ->
            receipt.profiles.any {
                val q = it.single()
                if (p.x == q.x && p.z == q.z) p.y.toLong() - q.y in -1L..3L else
                    p.y == q.y && (state == STONE || state == PATH) &&
                        abs(p.x.toLong() - q.x) + abs(p.z.toLong() - q.z) in 1L..3L
            }
        }, "platform-edge-proof")
    }

    fun verify(source: CivPlatformEdgeSource, receipt: CivPlatformEdgeReceipt) {
        val ordered = receipt.profiles.map { it.single() }
        val observed = receipt.witnesses.associate { it.position to it.state }
        edgeRequire(source.lanes.filter { it in ordered } == ordered, "platform-edge-source")
        val expected = linkedSetOf<CivPlatformEdgeWitness>()
        for (p in ordered) {
            val below = p.copy(y = p.y - 1)
            val top = p.copy(y = p.y + 2)
            expected += CivPlatformEdgeWitness(below, observed.getValue(below))
            expected += CivPlatformEdgeWitness(if (observed[top] == AIR) top else top.copy(y = top.y + 1), AIR)
            expected += source.curbNeighbors.getValue(p)
        }
        edgeRequire(expected.toList() == receipt.witnesses, "platform-edge-source")
    }
}
