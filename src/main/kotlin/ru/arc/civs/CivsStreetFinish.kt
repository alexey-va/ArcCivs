package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/** One explicit migration of old, paid level caps. This does not run on the simulation tick.
 * The current route, the original signed earthworks and the live material must all agree.
 * Sorting from the hall out keeps a junction together, independent of order or cursor history. */
internal object CivsStreetFinish {
    private data class Lane(val floor: CivPosition, val owner: CivPerimeterCapture, val bed: CivPerimeterCapture?,
        val treads: List<CivPlatformEdgeWitness>? = null, val refit: String? = null)

    fun source(city: Settlement, hall: CivBuilding, window: CivPlatformEdgeWindow, saved: CivPlacementPlan,
        plans: List<CivPlacementPlan>): CivPlatformEdgeSource {
        edgeRequire(city.inventory?.mode == CivStorageMode.PHYSICAL && saved.building.id == hall.id, "platform-edge-source")
        val access = CivAutonomousAccess.from(city, plans)
        val network = CivsRoadMaintenance.prepare(city, access)
        edgeRequire(network.groupStairs, "platform-edge-source")
        val profiles = access.routes.mapValues { CivsAutonomousTerraform.roadProfile(it.value) }
        val donors = hashMapOf<CivPosition, CivPerimeterCapture>()
        val refits = hashMapOf<CivPerimeterCapture, String>()
        val blocked = hashSetOf<Long>()
        for ((id, capture) in access.sharedRoadCaptures) {
            val owner = capture.source
            if (owner.type.isInfrastructure || owner.phase != BuildingPhase.ACTIVE) continue
            val current = profiles[id] ?: continue
            if (!capture.sameLevel) {
                if (window.retainedOwners != true || city.roadRouteOverrides?.containsKey(id.toString()) == true ||
                    access.routes[id] != capture.route) continue
                val old = plans.singleOrNull { it.building.id == id }?.building ?: continue
                if (owner.level != old.level + 1 || !CivsStreetCut.retainedUpgrade(old, owner)) continue
                refits[capture.capture] = CivsPlatformEdge.digest(listOf(old, owner, capture.route))
            }
            for (p in capture.preparedFor(capture.route)) {
                val key = civsTerrainKey(p.x, p.z)
                // A regrade elsewhere on the street does not invalidate this exact unchanged lane.
                if (current[key] == p && donors.putIfAbsent(p, capture.capture) != null) blocked += key
            }
        }
        val exit = hall.entrance.copy(y = hall.entrance.y - 1)
        for (plan in plans) {
            val owner = city.building(plan.building.id)
            if (owner?.phase == BuildingPhase.ACTIVE && plan.id == CivsWarehouseRefit.retainedPlanId(owner)) continue
            plan.terrain?.let { terrain ->
                val pending = if (window.sharedRoutes == true) sharedSite(city, hall, owner, plan, terrain) else null
                for ((key, p) in CivsAutonomousTerraform.roadProfile(terrain.route)) {
                    // Passing along a completed street does not own it. Keep every changed or
                    // reserved column, a different grade, and the site's own doorstep protected.
                    if (pending == null || p != exit && p !in donors || !pending.outside(p)) blocked += key
                }
                for (cell in terrain.blocks) blocked += civsTerrainKey(cell.position.x, cell.position.z)
            }
        }
        val lanes = linkedMapOf<Long, Lane>()
        for (job in CivsRoadCurb.streetJobs(network.jobs)) {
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
            if (profiles[job.source.id]?.get(key) != p || key in blocked ||
                access.reservedFortificationPorts.any { CivsAutonomousGeometry.horizontalContains(it, p) }) continue
            val donor = donors[p]
            val refit = refits[capture.capture]
            // A refit can finish only its own original bed on the unchanged route.
            // Neither the hall threshold exception nor a neighbour can lend it a claim.
            if (!capture.sameLevel || donor != null && donor in refits) {
                if (refit == null || p == exit || donor != capture.capture || job.route != capture.route ||
                    profiles.values.any { it[key]?.let { floor -> floor != p } == true }) continue
            }
            // Nothing is excavated at the threshold. Only the exact public door on a signed outgoing walk qualifies.
            if (donor == null && (p != exit || job.route.firstOrNull() != hall.entrance ||
                    capture.route.firstOrNull() != hall.entrance)) continue
            if (lanes.putIfAbsent(key, Lane(p, capture.capture, donor, treads, refit)) != null) blocked += key
        }
        val front = CivsAutonomousGeometry.frontage(hall)
        val x = exit.x + front.x * CivsTownStreets.CROSS
        val z = exit.z + front.z * CivsTownStreets.CROSS
        val ordered = lanes.filterKeys { it !in blocked }.values.sortedWith(compareBy<Lane>(
            { maxOf(abs(it.floor.x - x), abs(it.floor.z - z)) }, { it.floor.x }, { it.floor.z }))
        val page = ordered.drop(window.first).take(window.last - window.first + 1)
        val digest = CivsPlatformEdge.digest(listOf(saved.capturedSha256, hall.entrance, window, page))
        // Preserve the page indices and the signed source of any pending receipt.
        // A protected lane cannot veto unrelated work, or become writable on replay.
        val floors = page.map { it.floor }
        civsPlatformReservations(city, floors) { blocked += civsTerrainKey(it.x, it.z) }
        return CivPlatformEdgeSource(saved.id, digest, emptyMap(), blocked,
            lanes = floors, totalLanes = ordered.size,
            landings = page.mapNotNull { lane -> lane.treads?.let { lane.floor to it } }.toMap())
    }

    private fun sharedSite(city: Settlement, hall: CivBuilding, owner: CivBuilding?, plan: CivPlacementPlan,
        terrain: CivTerraformPlan): CivConstructionSite? {
        val b = plan.building
        if (owner == null || owner.phase == BuildingPhase.ACTIVE || b.type.isInfrastructure || b.level != 1 ||
            b.type == BuildingType.TOWN_HALL || plan.adminPlacement || plan.cityId != city.id || plan.worldId != city.worldId ||
            plan.capturedSha256?.let { CivPerimeterCapture(plan.id, it).valid() } != true ||
            terrain.route.firstOrNull() != hall.entrance || terrain.route.lastOrNull() != b.entrance) return null
        val order = city.constructionOrder(owner.id)
        if (order != null) {
            if (order.id != plan.id || order.plannedBuilding != b) return null
        } else if (owner.phase != BuildingPhase.SITE || plan.id != owner.id || owner.copy(phase = b.phase) != b) return null
        // Reuse construction's full exclusions, omitting only the transit profile tested above.
        return civsConstructionSite(plan.copy(terrain = terrain.copy(route = emptyList())))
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

    /** Console-only counts from this exact page. Never re-read the world to explain a skipped lane. */
    class Survey {
        var finished = 0
            private set
        val skipped = linkedMapOf<String, Int>()

        fun observed(reason: String) {
            if (reason == "finished") finished++ else skipped[reason] = skipped.getOrDefault(reason, 0) + 1
        }
    }

    private fun skip(hall: CivBuilding, p: CivPosition, source: CivPlatformEdgeSource, snow: Boolean,
        native: Map<CivPosition, CivPlatformEdgeCell>): String? {
        val before = native.getValue(p)
        if (before.data == CivsStreetStairs.PATH) return "finished"
        if (civsTerrainKey(p.x, p.z) in source.protected) return "reserved"
        if (!allowed(hall, p, before.data)) return if (before.data == CivsRoadCurb.STONE) "curb" else "other-floor"
        // One missing wing keeps every landing lane full height. A path against a full
        // uphill block would leave a rise of 17/16 even if the plan showed stairs.
        if (source.landings[p]?.any { native.getValue(it.position).data != it.state } == true) return "incomplete-stairs"
        val base = native.getValue(p.copy(y = p.y - 1))
        if (!before.dry || !base.dry) return "wet"
        if (!before.support || !base.support || !soil(base.type)) return "support"
        for (dy in 1..2) {
            val cover = native.getValue(p.copy(y = p.y + dy))
            if (snow && dy == 1 && cover.data == CivsPlatformEdge.THIN_SNOW && cover.dry) continue
            if (cover.data != AIR) return if (cover.type == "minecraft:snow") "snow" else "obstructed"
        }
        return null
    }

    fun plan(hall: CivBuilding, window: CivPlatformEdgeWindow, source: CivPlatformEdgeSource,
        native: Map<CivPosition, CivPlatformEdgeCell>, survey: Survey? = null): CivPlatformEdgeReceipt? {
        val cells = mutableListOf<CivPlanBlock>()
        val covers = mutableListOf<CivPlanBlock>()
        val proof = mutableListOf<CivPlatformEdgeWitness>()
        for (p in source.lanes) {
            val reason = skip(hall, p, source, window.snow == true, native)
            if (reason != null) {
                survey?.observed(reason)
                continue
            }
            if (window.snow == true) {
                val above = p.copy(y = p.y + 1)
                if (native.getValue(above).data == CivsPlatformEdge.THIN_SNOW)
                    covers += CivPlanBlock(above, CivsPlatformEdge.THIN_SNOW, AIR)
            }
            val base = p.copy(y = p.y - 1)
            cells += CivPlanBlock(p, native.getValue(p).data, CivsStreetStairs.PATH)
            proof += CivPlatformEdgeWitness(base, native.getValue(base).data)
        }
        if (cells.isEmpty()) return null
        return CivPlatformEdgeReceipt(hall.id, window, source.id, source.proof, false,
            cells.map { listOf(it.position) }, proof + treads(source, cells), covers + cells)
    }

    private const val AIR = "minecraft:air"
    private val soils = (CivsTerrainPolicy.TERRAFORM_GROUND - CivsTerrainPolicy.FALLING_GROUND)
        .mapTo(hashSetOf()) { "minecraft:${it.name.lowercase()}" }
    private fun soil(type: String) = type in soils
    private fun allowed(hall: CivBuilding, p: CivPosition, before: String): Boolean =
        before == CivsStreetStairs.BED || before == CivsEntrancePath.GRASS && p == hall.entrance.copy(y = hall.entrance.y - 1)

    // Covers precede paving, so a saved prefix never replaces the support under unhandled snow.
    // Profiles, base witnesses and stair rows continue to describe floors exclusively.
    fun floors(receipt: CivPlatformEdgeReceipt): List<CivPlanBlock> {
        val count = receipt.profiles.size
        val cleared = receipt.cells.size - count
        edgeRequire(count > 0 && (cleared == 0 || receipt.window.snow == true && cleared in 1..count),
            "platform-edge-size")
        return if (cleared == 0) receipt.cells else receipt.cells.subList(cleared, receipt.cells.size)
    }

    fun validate(style: String, hall: CivBuilding, receipt: CivPlatformEdgeReceipt) {
        val cells = floors(receipt)
        val cleared = receipt.cells.size - cells.size
        if (cleared > 0) {
            val snow = receipt.cells.subList(0, cleared)
            val covers = snow.mapTo(hashSetOf()) { it.position }
            val expected = cells.map { it.position.copy(y = it.position.y + 1) }.filter { it in covers }
            edgeRequire(snow == expected.map { CivPlanBlock(it, CivsPlatformEdge.THIN_SNOW, AIR) },
                "platform-edge-proof")
        }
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
