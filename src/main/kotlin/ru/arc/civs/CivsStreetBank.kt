package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/** Reconnect the exposed sides of an existing avenue to the hill. The console selects
 * a span along the cross street. Only the current owner can supply its axis and height. */
internal object CivsStreetBank {
    private fun direction(window: CivPlatformEdgeWindow): CivPosition = when (window.face) {
        CivPlatformEdgeFace.WEST -> CivPosition(-1, 0, 0)
        CivPlatformEdgeFace.EAST -> CivPosition(1, 0, 0)
        CivPlatformEdgeFace.NORTH -> CivPosition(0, 0, -1)
        CivPlatformEdgeFace.SOUTH -> CivPosition(0, 0, 1)
        else -> throw CivsRejection("platform-edge-window")
    }

    fun checkAxis(hall: CivBuilding, window: CivPlatformEdgeWindow) {
        val d = direction(window)
        val front = CivsAutonomousGeometry.frontage(hall)
        val start = window.axis(hall.entrance)
        edgeRequire(abs(front.x * d.x + front.z * d.z) == 1 &&
            abs(window.first.toLong() - start) <= 256 && abs(window.last.toLong() - start) <= 256 &&
            (window.last < start - 1 || window.first > start + 1), "platform-edge-window")
    }

    private fun mid(hall: CivBuilding, window: CivPlatformEdgeWindow, axis: Int): CivPosition {
        val front = CivsAutonomousGeometry.frontage(hall)
        val p = hall.entrance
        return if (front.x == 0) CivPosition(axis, 0, p.z + front.z * CivsTownStreets.CROSS)
            else CivPosition(p.x + front.x * CivsTownStreets.CROSS, 0, axis)
    }

    private fun CivPosition.shift(d: CivPosition, by: Int) = copy(x = x + d.x * by, z = z + d.z * by)
    private fun CivPosition.key() = civsTerrainKey(x, z)

    fun source(city: Settlement, hall: CivBuilding, window: CivPlatformEdgeWindow, saved: CivPlacementPlan,
        plans: List<CivPlacementPlan>): CivPlatformEdgeSource {
        edgeRequire(city.inventory?.mode == CivStorageMode.PHYSICAL, "platform-edge-source")
        val d = direction(window)
        val access = CivAutonomousAccess.from(city, plans)
        val centres = (window.first..window.last).map { mid(hall, window, it) }
        val profiles = access.publicRoutes(city)
        // A shared approach may touch one end. At least one retained owner must span the
        // entire flight, and any intersecting profile must agree with all three lanes.
        val proof = mutableListOf<Any>()
        val heights = hashMapOf<Long, CivPosition>()
        val stairs = hashMapOf<Long, String>()
        val owners = hashSetOf<String>()
        val columns = centres.flatMap { p -> (-1..1).map { p.shift(d, it).key() } }.toSet()
        var street: List<CivPlatformEdgeWitness>? = null
        for ((id, route) in profiles.toSortedMap()) {
            val profile = CivsAutonomousTerraform.roadProfile(route)
            if (profile.keys.none { it in columns }) continue
            val owner = access.sharedRoadCaptures[id] ?: CivsStreetCut.rejectSource("missing-capture")
            if (owner.source != city.building(id) || owner.source.phase != BuildingPhase.ACTIVE ||
                owner.source.type.isInfrastructure) CivsStreetCut.rejectSource("ineligible-owner")
            if (!owner.sameLevel) CivsStreetCut.rejectSource("owner-upgraded")
            proof.add(listOf(owner.source, owner.capture, owner.route, route))
            val levels = profile.mapValues { it.value.y }
            for ((key, p) in profile) if (key in columns) {
                edgeRequire(heights.putIfAbsent(key, p)?.let { it == p } != false, "platform-edge-street", p)
                // A short approach may end on the main flight without seeing its lower step.
                // A positive claim to a stair, however, must match the witnessed avenue.
                val tread = CivsSettlementLayout.pathPavement(p, levels, city.style)
                if (tread != CivsStreetStairs.PATH)
                    edgeRequire(stairs.putIfAbsent(key, tread)?.let { it == tread } != false, "platform-edge-street", p)
            }
            val indices = centres.map { mid -> route.indexOfFirst { it.x == mid.x && it.z == mid.z } }
            if (indices.any { it < 0 }) continue
            val stride = indices[1] - indices[0]
            if (abs(stride) != 1 || indices.zipWithNext().any { (a, b) -> b - a != stride }) continue
            owners += id.toString()
            val lanes = indices.flatMap { i ->
                val p = route[i].copy(y = route[i].y - 1)
                (1 downTo -1).map { lane ->
                    val floor = p.shift(d, lane)
                    edgeRequire(profile[floor.key()] == floor, "platform-edge-street", floor)
                    CivPlatformEdgeWitness(floor, CivsSettlementLayout.pathPavement(floor, levels, city.style))
                }
            }
            if (street != null && street != lanes) CivsStreetCut.rejectSource("conflicting-grades")
            street = lanes
        }
        val treads = street ?: CivsStreetCut.rejectSource("partial-span")
        for ((p, state) in treads) edgeRequire(stairs[p.key()]?.let { it == state } != false, "platform-edge-street", p)
        val edge = treads.chunked(3).map { it.first().position }
        val candidates = edge.flatMap { p -> (1 until CivsRoadSlope.REACH).map { p.shift(d, it) } }
        val reserved = access.roadColumns(city).toMutableSet()
        reserved += access.standing(city, UUID(0, 0)).keys
        // A reserved doorway can precede both its SITE and its route. Its sill is outside the envelope.
        for (plot in city.autonomy?.plan?.plots.orEmpty()) reserved += plot.building.entrance.key()
        // Preserve other roads' shoulders, even on queued and superseded alignments.
        // Only a signed owner may yield its immediate shoulder along this same axis.
        val shoulder = centres.associate { it.shift(d, 2).key() to it.key() }
        fun protectBanks(id: String, route: List<CivPosition>) {
            val axis = if (id in owners) route.mapTo(hashSetOf()) { it.key() } else emptySet()
            for (key in CivsRoadTerraces.banks(route).keys) if (shoulder[key] !in axis) reserved += key
        }
        for ((id, route) in access.routes) protectBanks(id.toString(), route)
        for ((id, route) in city.autonomy?.plan?.routes.orEmpty()) {
            reserved += CivsAutonomousTerraform.roadProfile(route).keys
            protectBanks(id, route)
        }
        for (plan in plans) {
            plan.building.control?.let { reserved += it.key() }
            val terrain = plan.terrain ?: continue
            reserved += CivsAutonomousTerraform.roadProfile(terrain.route).keys
            if (terrain.route != access.routes[plan.building.id]) protectBanks(plan.building.id.toString(), terrain.route)
            for (cell in terrain.blocks) reserved += cell.position.key()
        }
        val blocked = candidates.filter { p -> p.key() in reserved || access.reservedFortificationPorts.any {
            CivsAutonomousGeometry.horizontalContains(it, p)
        } }.mapTo(hashSetOf()) { it.key() }
        val road = CivsStreetCut.Street(CivsPlatformEdge.digest(proof), treads)
        val signature = CivsPlatformEdge.digest(listOf(saved.capturedSha256, hall.entrance, window, road, blocked.sorted()))
        return CivPlatformEdgeSource(saved.id, signature, emptyMap(), blocked, edge, road)
    }

    fun samples(window: CivPlatformEdgeWindow, edge: List<CivPosition>): List<CivPosition> {
        val d = direction(window)
        return CivsRoadSlope.samples(edge, d.x, d.z) + edge.flatMap { p -> listOf(p.shift(d, -1), p.shift(d, -2)) }
    }

    fun shape(hall: CivBuilding, window: CivPlatformEdgeWindow, id: UUID, proof: String, edge: List<CivPosition>,
        read: (CivPosition) -> String): CivPlatformEdgeReceipt? {
        val d = direction(window)
        edgeRequire(edge.size == window.last - window.first + 1 && edge.withIndex().all { (i, p) ->
            p.copy(y = 0) == mid(hall, window, window.first + i).shift(d, 1)
        }, "platform-edge-street")
        val shape = CivsRoadSlope.shape(edge, d.x, d.z, read) ?: return null
        val witnesses = shape.witnesses.toMutableList()
        val seen = witnesses.mapTo(hashSetOf()) { it.position }
        for (outside in edge) for (lane in 0..2) {
            val p = outside.shift(d, -lane)
            if (seen.add(p)) witnesses += CivPlatformEdgeWitness(p, read(p))
        }
        return CivPlatformEdgeReceipt(hall.id, window, id, proof, true, shape.profiles, witnesses, shape.cells)
    }
}
