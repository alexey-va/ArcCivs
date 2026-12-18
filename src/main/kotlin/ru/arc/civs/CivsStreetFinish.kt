package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/** One explicit migration of old, paid level caps. This does not run on the simulation tick.
 * The current route, the original signed earthworks and the live material must all agree.
 * Sorting from the hall out keeps a junction together, independent of order or cursor history. */
internal object CivsStreetFinish {
    private data class Lane(val floor: CivPosition, val owner: CivPerimeterCapture, val bed: CivPerimeterCapture?,
        val treads: List<CivPlatformEdgeWitness>? = null, val refit: String? = null,
        val wings: List<CivPosition>? = null)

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
        val flat = if (window.throughEntries == true) hashMapOf<Long, CivRoadUpkeep?>() else null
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
            // A flat target alone does not authorise a write. Its owner and the paid
            // street are checked independently at a turn. Duplicate jobs are ambiguous.
            if (flat != null && treads == null) flat[key] = if (key in flat) null else job
            val donor = donors[p]
            var refit = refits[capture.capture]
            var wings: List<CivPosition>? = null
            if (!capture.sameLevel || donor != null && donor in refits) {
                if (refit == null || p == exit || job.route != capture.route ||
                    profiles.values.any { it[key]?.let { floor -> floor != p } == true }) continue
                if (donor != capture.capture) {
                    if (window.sharedEntries != true || donor == null || treads != null) continue
                    val road = access.sharedRoadCaptures.values.singleOrNull { it.capture == donor } ?: continue
                    val paid = access.routes[road.source.id] ?: continue
                    wings = sharedEntry(city, p, capture, road, paid, profiles, plans) ?: continue
                    refit = CivsPlatformEdge.digest(listOf(refit, road.source, road.route, paid))
                }
            }
            // Nothing is excavated at the threshold. Only the exact public door on a signed outgoing walk qualifies.
            if (donor == null && (p != exit || job.route.firstOrNull() != hall.entrance ||
                    capture.route.firstOrNull() != hall.entrance)) continue
            if (lanes.putIfAbsent(key, Lane(p, capture.capture, donor, treads, refit, wings)) != null) blocked += key
        }
        // The middle can join only two independent flat targets of that same street.
        for ((key, lane) in lanes) {
            val wings = lane.wings ?: continue
            for (p in wings) {
                val k = civsTerrainKey(p.x, p.z)
                val wing = lanes[k]
                if (k in blocked || wing?.floor != p || wing.owner != lane.bed || wing.bed != lane.bed ||
                    wing.treads != null || wing.refit != null) blocked += key
            }
        }
        if (flat != null) for (house in access.sharedRoadCaptures.values) {
            if (house.source.type != BuildingType.HOUSE || house.capture !in refits) continue
            val turn = CivsStreetPassage.prove(city, house, access, profiles, flat, plans) ?: continue
            val key = civsTerrainKey(turn.centre.x, turn.centre.z)
            if (key in lanes || turn.row.any { civsTerrainKey(it.x, it.z) in blocked }) continue
            // Only admit the missing middle. Existing pages still decide whether
            // either side can be paved. Otherwise both must already be paths.
            lanes[key] = Lane(turn.centre, house.capture, turn.donor, refit = turn.proof,
                wings = listOf(turn.row.first(), turn.row.last()))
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
        val wings = page.mapNotNull { lane -> lane.wings?.let { lane.floor to it } }.toMap()
        civsPlatformReservations(city, if (wings.isEmpty()) floors else floors + wings.values.flatten()) {
            blocked += civsTerrainKey(it.x, it.z)
        }
        for ((p, sides) in wings) if (sides.any { civsTerrainKey(it.x, it.z) in blocked })
            blocked += civsTerrainKey(p.x, p.z)
        return CivPlatformEdgeSource(saved.id, digest, emptyMap(), blocked,
            lanes = floors, totalLanes = ordered.size, entryWings = wings,
            landings = page.mapNotNull { lane -> lane.treads?.let { lane.floor to it } }.toMap())
    }

    /** The house centreline owns this job, but the perpendicular street paid for all
     * three columns. Require the exact level apron and the same through span before
     * and after any paid regrade elsewhere on the street. Never borrow a doorstep. */
    private fun sharedEntry(city: Settlement, p: CivPosition, owner: CivSharedRoadCapture, road: CivSharedRoadCapture,
        paid: List<CivPosition>, profiles: Map<UUID, Map<Long, CivPosition>>, plans: List<CivPlacementPlan>): List<CivPosition>? {
        val house = owner.source
        val id = road.source.id
        if (house.type != BuildingType.HOUSE || !road.sameLevel || house.id == id ||
            city.constructionOrder(id) != null || city.constructionOrder(house.id) != null ||
            city.constructionQueue.orEmpty().any { it == id || it == house.id }) return null
        val override = city.roadRouteOverrides?.get(id.toString())
        if (override != null && (override.originalRoute != road.route || override.route != paid)) return null
        val front = CivsAutonomousGeometry.frontage(house)
        val door = house.entrance
        val depth = CivsTownStreets.APRON
        fun axis(i: Int) = door.copy(x = door.x + front.x * i, z = door.z + front.z * i)
        if (p != axis(depth).copy(y = door.y - 1) || owner.route.lastIndex < depth + 2 ||
            (0..depth + 1).any { owner.route[owner.route.lastIndex - it] != axis(it) }) return null
        val pivot = axis(depth + 1)
        val previous = owner.route[owner.route.lastIndex - depth - 2]
        val left = pivot.copy(x = pivot.x - front.z, z = pivot.z + front.x)
        val right = pivot.copy(x = pivot.x + front.z, z = pivot.z - front.x)
        if (previous != left && previous != right) return null
        fun straight(route: List<CivPosition>): Boolean {
            val i = route.indexOf(pivot)
            if (i <= 0 || i >= route.lastIndex) return false
            return route[i - 1] == left && route[i + 1] == right || route[i - 1] == right && route[i + 1] == left
        }
        if (!straight(road.route) || !straight(paid)) return null
        val row = (-1..1).map { p.copy(x = p.x + it * front.z, z = p.z - it * front.x) }
        for (q in row) {
            val key = civsTerrainKey(q.x, q.z)
            if (profiles[id]?.get(key) != q || profiles[house.id]?.get(key) != q ||
                profiles.any { (other, profile) -> other != id && other != house.id && key in profile }) return null
        }
        if (civsProtectedBuildings(city).any { b -> b.id != house.id && CivsAutonomousGeometry.approach(b).any { a ->
                row.any { it.x == a.x && it.z == a.z }
            } }) return null
        // A stale capture can be absent from the usable network. Its original footprint
        // still vetoes this exception, including during cold recovery of a preview.
        val dx = abs(front.z)
        val dz = abs(front.x)
        fun inside(q: CivPosition) = abs(q.x.toLong() - p.x) <= dx && abs(q.z.toLong() - p.z) <= dz
        fun crosses(path: List<CivPosition>) = path.any {
            abs(it.x.toLong() - p.x) <= dx + 1 && abs(it.z.toLong() - p.z) <= dz + 1
        }
        for (plan in plans) {
            if (plan.building.id == house.id && plan.id == owner.capture.id ||
                plan.building.id == id && plan.id == road.capture.id) continue
            if (row.any { CivsAutonomousGeometry.horizontalContains(plan.building.bounds, it) }) return null
            val land = plan.terrain ?: continue
            if (crosses(land.route) || land.blocks.any { inside(it.position) } || land.requiredGrass.orEmpty().any(::inside) ||
                land.paidGateFloors.orEmpty().any(::inside) || land.waterFloors().any(::inside)) return null
        }
        for ((key, change) in city.roadRouteOverrides.orEmpty()) {
            if (key != id.toString() && (crosses(change.route) || crosses(change.originalRoute))) return null
        }
        return listOf(row.first(), row.last())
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
        for (pair in source.entryWings.values) addAll(pair)
    }.toList()

    fun routeWitnesses(source: CivPlatformEdgeSource, cells: List<CivPlanBlock>): List<CivPlatformEdgeWitness> {
        val treads = cells.flatMap { source.landings[it.position].orEmpty() }.distinct()
        if (source.entryWings.isEmpty()) return treads
        val edited = cells.mapTo(hashSetOf()) { it.position }
        val finished = cells.flatMap { source.entryWings[it.position].orEmpty() }.distinct().filter { it !in edited }
        return treads + finished.map { CivPlatformEdgeWitness(it, CivsStreetStairs.PATH) }
    }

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
            // Both wings must be finished already or part of this same receipt.
            if (source.entryWings[p]?.any { wing ->
                    if (wing !in source.lanes) native.getValue(wing).data != CivsStreetStairs.PATH
                    else skip(hall, wing, source, window.snow == true, native)?.let { it != "finished" } == true
                } == true) {
                survey?.observed("incomplete-entry")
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
            cells.map { listOf(it.position) }, proof + routeWitnesses(source, cells), covers + cells)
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
        edgeRequire(receipt.witnesses.size >= cells.size, "platform-edge-size")
        val route = receipt.witnesses.drop(cells.size)
        val treads = route.takeWhile { it.state != CivsStreetStairs.PATH }
        val extra = treads.size
        val wings = route.drop(extra)
        edgeRequire(wings.isEmpty() || receipt.window.sharedEntries == true && wings.size <= cells.size * 2 && wings.all { wing ->
                val p = wing.position
                wing.state == CivsStreetStairs.PATH && cells.any { it.position.y == p.y &&
                    abs(it.position.x.toLong() - p.x) + abs(it.position.z.toLong() - p.z) == 1L }
            }, "platform-edge-proof")
        edgeRequire(!receipt.cut && cells.size <= receipt.window.last - receipt.window.first + 1 &&
            (extra == 0 || receipt.window.landings == true && extra in 3..cells.size * 3 && extra % 3 == 0) &&
            receipt.profiles.size == cells.size, "platform-edge-size")
        // Validate the footprint before using the witness coordinates to acquire chunks.
        // verifyRims later reconstructs the exact required subset, including page boundaries.
        for (row in treads.chunked(3)) {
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
