package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/** One bounded, straight section of the paid walk, including the identity of its first grader.
 * Later owners may share the same street without having rewritten its original surface. */
data class CivRoadGround(val owner: UUID, val capture: CivPerimeterCapture, val oldFeet: Int,
    val walk: List<CivPosition>) {
    internal fun detached() = copy(walk = java.util.List.copyOf(walk))

    internal fun near(floor: CivPosition) = walk.any { p ->
        abs(p.x.toLong() - floor.x) <= 2 && abs(p.z.toLong() - floor.z) <= 2
    }

    internal fun matches(original: List<CivPosition>, route: List<CivPosition>, run: IntRange): Boolean {
        if (walk.size !in CivsRoadGrounds.MIN_CHANGED..CivsRoadTerraces.MAX_SPAN || run.count() != walk.size ||
            run.first < 2 || run.last + 2 >= route.size || !capture.valid()) return false
        val reversed = walk.last() == route[run.first]
        val dx = original[run.first].x - original[run.first - 1].x
        val dz = original[run.first].z - original[run.first - 1].z
        val sign = walk.first().y.compareTo(oldFeet)
        for (i in run.first - 1..run.last + 2) {
            val p = original[i]
            if (p.y != oldFeet || p.x - original[i - 1].x != dx || p.z - original[i - 1].z != dz) return false
            if (i !in run) continue
            val wanted = walk[if (reversed) run.last - i else i - run.first]
            if (route[i] != wanted || (wanted.y.toLong() - oldFeet) * sign !in 1L..CivsRoadTerraces.MAX_DEPTH.toLong() ||
                route[i - 1].y < wanted.y && route[i + 1].y < wanted.y) return false
        }
        return true
    }
}

internal object CivsRoadGrounds {
    // At least six confirmed rows. Reserve a straight, level landing at both ends.
    const val MIN_CHANGED = CivsAutonomousTerraform.SHORT_TERRAIN_RUN - 1

    private fun emptyOrCover(data: String) = CivsTownHallApproach.air(data) || CivsTownHallApproach.cover(data)

    /** Run only while a retained journal is being projected. Do not retain arbitrary terrain blocks. */
    fun capture(plan: CivPlacementPlan): List<CivRoadGround> {
        val terrain = plan.terrain ?: return emptyList()
        val route = terrain.route
        if (plan.adminPlacement || plan.building.type.isInfrastructure || plan.building.type == BuildingType.TOWN_HALL ||
            !terrain.waterFoundations.isNullOrEmpty() || !terrain.paidWaterFloors.isNullOrEmpty() ||
            !terrain.paidGateFloors.isNullOrEmpty() || route.size !in MIN_CHANGED + 4..CivsAutonomousTerraform.MAXIMUM_ROUTE_LENGTH ||
            route.last() != plan.building.entrance)
            return emptyList()
        val signature = CivPerimeterCapture(plan.id, plan.capturedSha256 ?: return emptyList())
        if (!signature.valid()) return emptyList()
        val profile = CivsAutonomousTerraform.roadProfile(route)
        val edits = hashMapOf<CivPosition, CivPlanBlock>()
        for (block in terrain.blocks) {
            val p = block.position
            val floor = profile[civsTerrainKey(p.x, p.z)] ?: continue
            if (abs(floor.y.toLong() - p.y) <= CivsRoadTerraces.MAX_DEPTH && edits.put(p, block) != null) return emptyList()
        }
        fun delta(x: Int, feet: Int, z: Int): Int {
            val p = CivPosition(x, feet - 1, z)
            val cap = edits[p] ?: return 0
            if (cap.after != "minecraft:coarse_dirt" || profile[civsTerrainKey(x, z)] != p) return 0
            if (emptyOrCover(cap.before)) {
                // Filling stops at the first bearing surface. The actual support is checked again on site.
                var depth = 1
                while (depth <= CivsRoadTerraces.MAX_DEPTH) {
                    val layer = edits[p.copy(y = p.y - depth)] ?: return -depth
                    if (!emptyOrCover(layer.before) || layer.after != "minecraft:dirt") return 0
                    depth++
                }
                return 0
            }
            if (!CivsRoadMaintenance.clearanceGround(cap.before)) return 0
            var lift = 0
            while (lift < CivsRoadTerraces.MAX_DEPTH) {
                val removed = edits[p.copy(y = p.y + lift + 1)] ?: break
                if (removed.after != "minecraft:air" || !CivsRoadMaintenance.clearanceGround(removed.before)) break
                lift++
            }
            return lift
        }
        val offsets = IntArray(route.size)
        for (i in 1 until route.lastIndex) {
            val p = route[i]
            val a = route[i - 1]
            val b = route[i + 1]
            val dx = p.x - a.x
            val dz = p.z - a.z
            if (a.y != p.y || b.y != p.y || dx != b.x - p.x || dz != b.z - p.z) continue
            val centre = delta(p.x, p.y, p.z)
            if (centre == 0) continue
            val sign = centre.compareTo(0)
            val common = minOf(abs(centre), sign * delta(p.x + dz, p.y, p.z - dx), sign * delta(p.x - dz, p.y, p.z + dx))
            if (common > 0) offsets[i] = sign * common
        }
        val result = mutableListOf<CivRoadGround>()
        var i = 1
        while (i < route.lastIndex) {
            if (offsets[i] == 0) { i++; continue }
            val start = i
            val sign = offsets[i].compareTo(0)
            while (i < route.lastIndex && offsets[i].compareTo(0) == sign) i++
            if (i - start <= CivsAutonomousTerraform.SHORT_TERRAIN_RUN) continue
            val first = start + 1
            val last = minOf(i - 2, first + CivsRoadTerraces.MAX_SPAN - 1)
            // Bound each flight from both directions without crossing the measured grass surface.
            var previous = 0
            for (at in first..last) {
                offsets[at] = minOf(abs(offsets[at]), previous + 1)
                previous = offsets[at]
            }
            previous = 0
            for (at in last downTo first) {
                offsets[at] = minOf(offsets[at], previous + 1)
                previous = offsets[at]
            }
            for (at in first + 1 until last) if (offsets[at] > maxOf(offsets[at - 1], offsets[at + 1])) offsets[at]--
            val walk = (first..last).map { at -> route[at].copy(y = route[at].y + sign * offsets[at]) }
            result += CivRoadGround(plan.building.id, signature, route[first].y, java.util.List.copyOf(walk))
        }
        return java.util.List.copyOf(result)
    }

    /** Exact width, excluding any adjacent junction shoulder and the straight entrance aprons. */
    fun corridor(proof: CivRoadGround): Set<Long> {
        val first = proof.walk.first()
        val second = proof.walk[1]
        val dx = second.x - first.x
        val dz = second.z - first.z
        return buildSet {
            for (p in proof.walk) for (side in -1..1) add(civsTerrainKey(p.x + side * dz, p.z - side * dx))
        }
    }

    fun proposals(city: Settlement, capture: CivSharedRoadCapture?, current: List<CivPosition>): List<CivRoadRouteOverride> {
        if (city.inventory?.mode != CivStorageMode.PHYSICAL || capture == null || capture.earthworks.isEmpty()) return emptyList()
        val previous = city.roadRouteOverrides?.get(capture.source.id.toString())
        if (previous != null && previous.restored == null) return emptyList()
        return capture.earthworks.mapNotNull { proof ->
            if (proof in previous?.restored.orEmpty()) return@mapNotNull null
            val first = capture.route.indexOf(proof.walk.first().copy(y = proof.oldFeet))
            if (first < 2 || proof.walk.size + first + 1 >= current.size) return@mapNotNull null
            val next = current.toMutableList()
            proof.walk.forEachIndexed { index, p -> next[first + index] = p }
            val repair = CivRoadRouteOverride(capture.route, next, restored = previous?.restored.orEmpty() + proof)
            repair.takeIf { runCatching { it.validated(city, capture.source) }.isSuccess }
        }
    }

    /** The receipt also owns the two transition rows. An unrelated stretch keeps its usual verifier. */
    fun needsProof(city: Settlement, upkeep: CivRoadUpkeep): Boolean {
        val repair = upkeep.routeOverride ?: city.roadRouteOverrides?.get(upkeep.source.id.toString()) ?: return false
        return repair.restored?.any { it.near(upkeep.floor) } == true
    }

    private fun confirmed(city: Settlement, access: CivAutonomousAccess, key: String, repair: CivRoadRouteOverride,
        proof: CivRoadGround, changes: Map<String, CivRoadRouteOverride>): Boolean {
        val saved = city.roadRouteOverrides.orEmpty()
        val id = UUID.fromString(key)
        val owner = access.sharedRoadCaptures[id] ?: return false
        val donor = access.sharedRoadCaptures[proof.owner] ?: return false
        val authority = changes[proof.owner.toString()] ?: saved[proof.owner.toString()] ?: return false
        return city.building(id) == owner.source && owner.route == repair.originalRoute &&
            access.routes[id] == (saved[key]?.route ?: owner.route) &&
            city.building(proof.owner) == donor.source && proof.capture == donor.capture &&
            proof in donor.earthworks && proof in authority.restored.orEmpty() && donor.route == authority.originalRoute &&
            access.routes[proof.owner] == (saved[proof.owner.toString()]?.route ?: donor.route)
    }

    /** Keep paid grades in place after a demolition. Only their unprovable rows and transitions stop issuing work. */
    fun unavailable(city: Settlement, access: CivAutonomousAccess): Set<Long> = buildSet {
        for ((key, repair) in city.roadRouteOverrides.orEmpty()) for (proof in repair.restored.orEmpty()) {
            if (confirmed(city, access, key, repair, proof, emptyMap())) continue
            for (p in proof.walk) for (dx in -2..2) for (dz in -2..2) add(civsTerrainKey(p.x + dx, p.z + dz))
        }
    }

    /** Re-open the immutable grading evidence before debiting or recovering a paid job.
     * Each collaborator must still hold the identical shared part of the accepted street. */
    fun current(city: Settlement, access: CivAutonomousAccess, upkeep: CivRoadUpkeep): Boolean {
        val saved = city.roadRouteOverrides.orEmpty()
        val changes = upkeep.overrides()
        val verify = changes.ifEmpty { mapOf(upkeep.source.id.toString() to
            (saved[upkeep.source.id.toString()] ?: return false)) }
        // A shared cut is atomic. An omitted or newly intersecting owner invalidates the first receipt.
        if (changes.isNotEmpty()) {
            val proof = upkeep.routeOverride?.restored?.lastOrNull() ?: return false
            val keys = corridor(proof)
            for ((id, route) in access.routes) if (id.toString() !in changes && route.any { p ->
                (-1..1).any { dx -> (-1..1).any { dz -> civsTerrainKey(p.x + dx, p.z + dz) in keys } }
            }) return false
        }
        for ((key, repair) in verify) {
            val proofs = repair.restored ?: return false
            if (proofs.none { it.near(upkeep.floor) }) return false
            for (proof in proofs) if (proof.near(upkeep.floor) && !confirmed(city, access, key, repair, proof, changes))
                return false
        }
        return true
    }
}
