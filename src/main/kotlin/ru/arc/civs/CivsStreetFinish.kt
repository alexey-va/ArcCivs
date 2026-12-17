package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/** One explicit migration of old, paid level caps. This does not run on the simulation tick.
 * The current route, the original signed earthworks and the live material must all agree.
 * Sorting from the hall out keeps a junction together, independent of order or cursor history. */
internal object CivsStreetFinish {
    private data class Lane(val floor: CivPosition, val owner: CivPerimeterCapture, val bed: CivPerimeterCapture?,
        val treads: List<CivPlatformEdgeWitness>? = null)

    fun source(city: Settlement, hall: CivBuilding, window: CivPlatformEdgeWindow, saved: CivPlacementPlan,
        plans: List<CivPlacementPlan>): CivPlatformEdgeSource {
        edgeRequire(city.inventory?.mode == CivStorageMode.PHYSICAL && saved.building.id == hall.id, "platform-edge-source")
        val access = CivAutonomousAccess.from(city, plans)
        val network = CivsRoadMaintenance.prepare(city, access)
        edgeRequire(network.groupStairs, "platform-edge-source")
        val profiles = access.routes.mapValues { CivsAutonomousTerraform.roadProfile(it.value) }
        val donors = hashMapOf<CivPosition, CivPerimeterCapture>()
        val blocked = hashSetOf<Long>()
        for ((id, capture) in access.sharedRoadCaptures) {
            if (!capture.sameLevel || capture.source.type.isInfrastructure || capture.source.phase != BuildingPhase.ACTIVE) continue
            val current = profiles[id] ?: continue
            for (p in capture.preparedFor(capture.route)) {
                val key = civsTerrainKey(p.x, p.z)
                // A regrade elsewhere on the street does not invalidate this exact unchanged lane.
                if (current[key] == p && donors.putIfAbsent(p, capture.capture) != null) blocked += key
            }
        }
        for (plan in plans) {
            val owner = city.building(plan.building.id)
            if (owner?.phase == BuildingPhase.ACTIVE && plan.id == CivsWarehouseRefit.retainedPlanId(owner)) continue
            plan.terrain?.let { terrain ->
                blocked += CivsAutonomousTerraform.roadProfile(terrain.route).keys
                for (cell in terrain.blocks) blocked += civsTerrainKey(cell.position.x, cell.position.z)
            }
        }
        val exit = hall.entrance.copy(y = hall.entrance.y - 1)
        val lanes = linkedMapOf<Long, Lane>()
        for (job in network.jobs) {
            if (job.after != CivsStreetStairs.PATH || job.route == null || job.stairRow != null || job.routeOverride != null ||
                job.hall != null || job.junction != null || job.wallCleanup != null || job.forkPartner != null ||
                job.requirePreparedCap || job.verge != null || job.source.type.isInfrastructure ||
                job.source.phase != BuildingPhase.ACTIVE) continue
            val treads = if (job.neighbours.any { it.y != job.floor.y }) {
                if (window.landings != true) continue
                footOfFlight(city.style, job, network.stairRows) ?: continue
            } else null
            val p = job.floor
            val key = civsTerrainKey(p.x, p.z)
            val capture = access.sharedRoadCaptures[job.source.id] ?: continue
            if (!capture.sameLevel || profiles[job.source.id]?.get(key) != p || key in blocked ||
                access.reservedFortificationPorts.any { CivsAutonomousGeometry.horizontalContains(it, p) }) continue
            val donor = donors[p]
            // Nothing is excavated at the threshold. Only the exact public door on a signed outgoing walk qualifies.
            if (donor == null && (p != exit || job.route.firstOrNull() != hall.entrance ||
                    capture.route.firstOrNull() != hall.entrance)) continue
            if (lanes.putIfAbsent(key, Lane(p, capture.capture, donor, treads)) != null) blocked += key
        }
        val front = CivsAutonomousGeometry.frontage(hall)
        val x = exit.x + front.x * CivsTownStreets.CROSS
        val z = exit.z + front.z * CivsTownStreets.CROSS
        val ordered = lanes.filterKeys { it !in blocked }.values.sortedWith(compareBy<Lane>(
            { maxOf(abs(it.floor.x - x), abs(it.floor.z - z)) }, { it.floor.x }, { it.floor.z }))
        val page = ordered.drop(window.first).take(window.last - window.first + 1)
        val digest = CivsPlatformEdge.digest(listOf(saved.capturedSha256, hall.entrance, window, page))
        return CivPlatformEdgeSource(saved.id, digest, emptyMap(), blocked,
            lanes = page.map { it.floor }, totalLanes = ordered.size,
            landings = page.mapNotNull { lane -> lane.treads?.let { lane.floor to it } }.toMap())
    }

    /** A higher neighbour is the tread, not the flat lane leading up to it.
     * Only accept a direct approach to a complete straight row on this same signed route.
     * Projected changes of grade and partially claimed rows still belong to ordinary upkeep. */
    private fun footOfFlight(style: String, lane: CivRoadUpkeep, rows: CivsRoadStairRows?): List<CivPlatformEdgeWitness>? {
        val high = lane.neighbours.singleOrNull { it.y != lane.floor.y } ?: return null
        val dx = lane.floor.x - high.x
        val dz = lane.floor.z - high.z
        if (high.y != lane.floor.y + 1 || abs(dx) + abs(dz) != 1) return null
        val step = rows?.at(high) ?: return null
        val row = step.stairRow ?: return null
        if (step.after != CivsSettlementLayout.pathStair(style, dx, dz) || row.turnFlight || row.levelCut ||
            row.fullDescent || row.retiredGrade != null || row.wings.size != 2 || !CivsRoadStairRows.aligned(step, row.wings)) return null
        val signed = row.lanes(step)
        if (signed.none { it.floor == high } || signed.any {
                it.source.id != lane.source.id || it.route != lane.route || it.routeOverride != null
            }) return null
        return signed.map { CivPlatformEdgeWitness(it.floor, it.after) }
    }

    fun samples(source: CivPlatformEdgeSource): List<CivPosition> = buildSet {
        for (p in source.lanes) for (dy in -1..2) add(p.copy(y = p.y + dy))
        for (row in source.landings.values) for (tread in row) add(tread.position)
    }.toList()

    fun treads(source: CivPlatformEdgeSource, cells: List<CivPlanBlock>) =
        cells.flatMap { source.landings[it.position].orEmpty() }.distinct()

    fun plan(hall: CivBuilding, window: CivPlatformEdgeWindow, source: CivPlatformEdgeSource,
        native: Map<CivPosition, CivPlatformEdgeCell>): CivPlatformEdgeReceipt? {
        val cells = mutableListOf<CivPlanBlock>()
        val proof = mutableListOf<CivPlatformEdgeWitness>()
        for (p in source.lanes) {
            val before = native.getValue(p)
            if (!allowed(hall, p, before.data)) continue
            // One missing wing keeps every landing lane full height. A path against a full
            // uphill block would leave a rise of 17/16 even if the plan showed stairs.
            if (source.landings[p]?.any { native.getValue(it.position).data != it.state } == true) continue
            val base = p.copy(y = p.y - 1)
            if (!before.support || !before.dry || !native.getValue(base).support || !native.getValue(base).dry ||
                !soil(native.getValue(base).type) || (1..2).any { native.getValue(p.copy(y = p.y + it)).data != AIR }) continue
            cells += CivPlanBlock(p, before.data, CivsStreetStairs.PATH)
            proof += CivPlatformEdgeWitness(base, native.getValue(base).data)
        }
        if (cells.isEmpty()) return null
        return CivPlatformEdgeReceipt(hall.id, window, source.id, source.proof, false,
            cells.map { listOf(it.position) }, proof + treads(source, cells), cells)
    }

    private const val AIR = "minecraft:air"
    private val soils = (CivsTerrainPolicy.TERRAFORM_GROUND - CivsTerrainPolicy.FALLING_GROUND)
        .mapTo(hashSetOf()) { "minecraft:${it.name.lowercase()}" }
    private fun soil(type: String) = type in soils
    private fun allowed(hall: CivBuilding, p: CivPosition, before: String): Boolean =
        before == CivsStreetStairs.BED || before == CivsEntrancePath.GRASS && p == hall.entrance.copy(y = hall.entrance.y - 1)

    fun validate(style: String, hall: CivBuilding, receipt: CivPlatformEdgeReceipt) {
        val cells = receipt.cells
        val extra = receipt.witnesses.size - cells.size
        edgeRequire(!receipt.cut && cells.size <= receipt.window.last - receipt.window.first + 1 &&
            (extra == 0 || receipt.window.landings == true && extra in 3..cells.size * 3 && extra % 3 == 0) &&
            receipt.profiles.size == cells.size, "platform-edge-size")
        // Validate the footprint before using the witness coordinates to acquire chunks.
        // verifyRims later reconstructs the exact required subset, including page boundaries.
        for (row in receipt.witnesses.drop(cells.size).chunked(3)) {
            val p = row[1].position
            val sx = row[2].position.x - p.x
            val sz = row[2].position.z - p.z
            edgeRequire(abs(sx) + abs(sz) == 1 && row[0].position == p.copy(x = p.x - sx, z = p.z - sz) &&
                row[2].position.y == p.y && cells.any { cell ->
                    val dx = cell.position.x - p.x
                    val dz = cell.position.z - p.z
                    val along = dx * sx + dz * sz
                    val normal = dx * sz - dz * sx
                    cell.position.y == p.y - 1 && along in -1..1 && abs(normal) == 1 &&
                        row.all { it.state == CivsSettlementLayout.pathStair(style, normal * sz, -normal * sx) }
                }, "platform-edge-proof", p)
        }
        for ((i, cell) in cells.withIndex()) {
            val p = cell.position
            val under = receipt.witnesses[i]
            edgeRequire(allowed(hall, p, cell.before) && cell.after == CivsStreetStairs.PATH &&
                receipt.profiles[i].singleOrNull() == p && under.position == p.copy(y = p.y - 1) &&
                soil(under.state.substringBefore('[')) && !CivsAutonomousGeometry.horizontalContains(hall.bounds, p),
                "platform-edge-proof", p)
        }
    }
}
