package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/** One explicit migration of old, paid level caps. This does not run on the simulation tick.
 * The current route, the original signed earthworks and the live material must all agree.
 * Sorting from the hall out keeps a junction together, independent of order or cursor history. */
internal object CivsStreetFinish {
    private data class Lane(val floor: CivPosition, val owner: CivPerimeterCapture, val bed: CivPerimeterCapture?)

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
                job.source.phase != BuildingPhase.ACTIVE || job.neighbours.any { it.y != job.floor.y }) continue
            val p = job.floor
            val key = civsTerrainKey(p.x, p.z)
            val capture = access.sharedRoadCaptures[job.source.id] ?: continue
            if (!capture.sameLevel || profiles[job.source.id]?.get(key) != p || key in blocked ||
                access.reservedFortificationPorts.any { CivsAutonomousGeometry.horizontalContains(it, p) }) continue
            val donor = donors[p]
            // Nothing is excavated at the threshold. Only the exact public door on a signed outgoing walk qualifies.
            if (donor == null && (p != exit || job.route.firstOrNull() != hall.entrance ||
                    capture.route.firstOrNull() != hall.entrance)) continue
            if (lanes.putIfAbsent(key, Lane(p, capture.capture, donor)) != null) blocked += key
        }
        val front = CivsAutonomousGeometry.frontage(hall)
        val x = exit.x + front.x * CivsTownStreets.CROSS
        val z = exit.z + front.z * CivsTownStreets.CROSS
        val ordered = lanes.filterKeys { it !in blocked }.values.sortedWith(compareBy<Lane>(
            { maxOf(abs(it.floor.x - x), abs(it.floor.z - z)) }, { it.floor.x }, { it.floor.z }))
        val page = ordered.drop(window.first).take(window.last - window.first + 1)
        val digest = CivsPlatformEdge.digest(listOf(saved.capturedSha256, hall.entrance, window, page))
        return CivPlatformEdgeSource(saved.id, digest, emptyMap(), blocked,
            lanes = page.map { it.floor }, totalLanes = ordered.size)
    }

    fun samples(lanes: List<CivPosition>): List<CivPosition> =
        lanes.flatMap { p -> (-1..2).map { p.copy(y = p.y + it) } }

    fun plan(hall: CivBuilding, window: CivPlatformEdgeWindow, source: CivPlatformEdgeSource,
        native: Map<CivPosition, CivPlatformEdgeCell>): CivPlatformEdgeReceipt? {
        val cells = mutableListOf<CivPlanBlock>()
        val proof = mutableListOf<CivPlatformEdgeWitness>()
        for (p in source.lanes) {
            val before = native.getValue(p)
            if (!allowed(hall, p, before.data)) continue
            val base = p.copy(y = p.y - 1)
            if (!before.support || !before.dry || !native.getValue(base).support || !native.getValue(base).dry ||
                !soil(native.getValue(base).type) || (1..2).any { native.getValue(p.copy(y = p.y + it)).data != AIR }) continue
            cells += CivPlanBlock(p, before.data, CivsStreetStairs.PATH)
            proof += CivPlatformEdgeWitness(base, native.getValue(base).data)
        }
        if (cells.isEmpty()) return null
        return CivPlatformEdgeReceipt(hall.id, window, source.id, source.proof, false,
            cells.map { listOf(it.position) }, proof, cells)
    }

    private const val AIR = "minecraft:air"
    private val soils = (CivsTerrainPolicy.TERRAFORM_GROUND - CivsTerrainPolicy.FALLING_GROUND)
        .mapTo(hashSetOf()) { "minecraft:${it.name.lowercase()}" }
    private fun soil(type: String) = type in soils
    private fun allowed(hall: CivBuilding, p: CivPosition, before: String): Boolean =
        before == CivsStreetStairs.BED || before == CivsEntrancePath.GRASS && p == hall.entrance.copy(y = hall.entrance.y - 1)

    fun validate(hall: CivBuilding, receipt: CivPlatformEdgeReceipt) {
        val cells = receipt.cells
        edgeRequire(!receipt.cut && cells.size <= receipt.window.last - receipt.window.first + 1 &&
            receipt.witnesses.size == cells.size && receipt.profiles.size == cells.size, "platform-edge-size")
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
