package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/** A house can turn off an existing street a block from its door. Other houses
 * may use that same street, but only one plan may have laid its three beds. */
internal object CivsStreetPassage {
    data class Turn(val row: List<CivPosition>, val donor: CivPerimeterCapture, val proof: String) {
        val centre get() = row[1]
    }

    fun prove(city: Settlement, house: CivSharedRoadCapture, access: CivAutonomousAccess,
        profiles: Map<UUID, Map<Long, CivPosition>>, flat: Map<Long, CivRoadUpkeep?>,
        plans: List<CivPlacementPlan>): Turn? {
        val home = house.source
        val route = house.route
        if (route != access.routes[home.id] || city.roadRouteOverrides?.containsKey(home.id.toString()) == true) return null
        val front = CivsAutonomousGeometry.frontage(home)
        val door = home.entrance
        fun axis(i: Int) = door.copy(x = door.x + front.x * i, z = door.z + front.z * i)
        // Derive the actual length from the final straight run, never from a
        // bounding box. Keep the two- to four-block distance to the street axis.
        var depth = 0
        while (depth < route.lastIndex && depth <= CivsTownStreets.APRON &&
            route[route.lastIndex - depth - 1] == axis(depth + 1)) depth++
        if (depth !in 2..CivsTownStreets.APRON + 1 || depth >= route.lastIndex) return null
        val pivot = axis(depth)
        fun across(p: CivPosition, i: Int) = p.copy(x = p.x + i * front.z, z = p.z - i * front.x)
        val previous = route[route.lastIndex - depth - 1]
        if (previous != across(pivot, -1) && previous != across(pivot, 1)) return null
        val p = axis(depth - 1).copy(y = door.y - 1)
        val row = (-1..1).map { across(p, it) }
        fun job(q: CivPosition) = flat[civsTerrainKey(q.x, q.z)]?.takeIf { it.floor == q }
        if (job(p)?.source != home || job(p)?.route != route) return null
        val first = job(row.first()) ?: return null
        val last = job(row.last()) ?: return null
        val street = first.source
        if (street == home || last.source != street || first.route != access.routes[street.id] ||
            last.route != first.route) return null
        val donor = access.sharedRoadCaptures[street.id] ?: return null
        if (street != donor.source || !donor.preparedFor(donor.route).containsAll(row)) return null
        if (civsProtectedBuildings(city).any { b -> b.id != home.id && CivsAutonomousGeometry.approach(b).any { a ->
                row.any { it.x == a.x && it.z == a.z }
            } }) return null

        val dx = abs(front.z)
        val dz = abs(front.x)
        fun inside(q: CivPosition) = abs(q.x.toLong() - p.x) <= dx && abs(q.z.toLong() - p.z) <= dz
        fun touches(q: CivPosition) = abs(q.x.toLong() - p.x) <= dx + 1 && abs(q.z.toLong() - p.z) <= dz + 1
        // A three-wide profile draws on five centreline cells. A turn, a
        // different elevation or a second nearby pass cannot be a witness.
        val span = (-2..2).map { across(pivot, it) }
        fun straight(path: List<CivPosition>): Boolean {
            val i = path.indexOf(pivot)
            if (i < 2 || i + 2 >= path.size || path.count(::touches) != 5) return false
            val part = path.subList(i - 2, i + 3)
            return part == span || part == span.asReversed()
        }
        val keys = row.map { civsTerrainKey(it.x, it.z) }
        val users = profiles.filterValues { profile -> keys.any { it in profile } }
        val proofs = mutableListOf<String>()
        for ((id, profile) in users.toSortedMap()) {
            val capture = access.sharedRoadCaptures[id] ?: return null
            val current = capture.source
            val paid = access.routes[id] ?: return null
            val plan = plans.singleOrNull { it.building.id == id } ?: return null
            if (current.type.isInfrastructure || city.constructionOrder(id) != null ||
                id in city.constructionQueue.orEmpty() || keys.indices.any { profile[keys[it]] != row[it] } ||
                plan.id != capture.capture.id || plan.capturedSha256 != capture.capture.sha256) return null
            if (!capture.sameLevel && (current.level != plan.building.level + 1 ||
                    !CivsStreetCut.retainedUpgrade(plan.building, current))) return null
            if (id != home.id && (!straight(capture.route) || !straight(paid))) return null
            val change = city.roadRouteOverrides?.get(id.toString())
            if (change == null && paid != capture.route ||
                change != null && (change.originalRoute != capture.route || change.route != paid)) return null
            proofs += CivsPlatformEdge.digest(listOf(capture.capture, plan.building, current, capture.route, paid))
        }
        // Check the unprojected plans too. A stale anchor must not disappear
        // from the street merely because it was dropped from the usable network.
        for (plan in plans) {
            if (row.any { CivsAutonomousGeometry.horizontalContains(plan.building.bounds, it) } ||
                plan.blocks.any { inside(it.position) }) return null
            val land = plan.terrain ?: continue
            if (plan.building.id !in users && land.route.any(::touches)) return null
            if (plan.building.id != street.id && land.blocks.any { inside(it.position) }) return null
            if (land.requiredGrass.orEmpty().any(::inside) || land.paidGateFloors.orEmpty().any(::inside) ||
                land.waterFloors().any(::inside) || land.stairPaths.orEmpty().any(::inside)) return null
        }
        for ((key, change) in city.roadRouteOverrides.orEmpty()) {
            if ((change.originalRoute.any(::touches) || change.route.any(::touches)) &&
                users.keys.none { it.toString() == key }) return null
        }
        return Turn(row, donor.capture, CivsPlatformEdge.digest(proofs))
    }
}
