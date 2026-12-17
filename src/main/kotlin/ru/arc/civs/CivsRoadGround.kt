package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/** One bounded, straight section of the paid walk, including the identity of its first grader.
 * Later owners may share the same street without having rewritten its original surface. */
data class CivRoadGround(val owner: UUID, val capture: CivPerimeterCapture, val oldFeet: Int,
    val walk: List<CivPosition>, val priorWalk: List<CivPosition>? = null) {
    internal fun detached() = copy(walk = java.util.List.copyOf(walk), priorWalk = priorWalk?.let { java.util.List.copyOf(it) })

    /** Keep the first terrace. Each higher contour needs a full run of its own.
     * Work from the measured walk, not from already edited blocks in the live world. */
    internal fun eased(): CivRoadGround {
        if (priorWalk != null || walk.none { it.y.toLong() - oldFeet > 1L }) return this
        var result: MutableList<CivPosition>? = null
        for (height in 2..CivsRoadTerraces.MAX_DEPTH) {
            var start = 0
            while (start < walk.size) {
                if (walk[start].y.toLong() - oldFeet < height) { start++; continue }
                var end = start + 1
                while (end < walk.size && walk[end].y.toLong() - oldFeet >= height) end++
                if (end - start <= CivsAutonomousTerraform.SHORT_TERRAIN_RUN) {
                    if (result == null) result = walk.toMutableList()
                    for (at in start until end) if (result[at].y.toLong() - oldFeet >= height)
                        result[at] = walk[at].copy(y = oldFeet + height - 1)
                }
                start = end
            }
        }
        return if (result == null) this else copy(walk = java.util.List.copyOf(result))
    }

    internal fun previous() = priorWalk?.let { copy(walk = it, priorWalk = null) }

    /** Only the three columns of an actually lowered row own a previous raised surface. */
    internal fun previousFloor(floor: CivPosition): Int? {
        val previous = priorWalk ?: return null
        val first = walk.first()
        val dx = walk[1].x - first.x
        val dz = walk[1].z - first.z
        val index = dx * (floor.x - first.x) + dz * (floor.z - first.z)
        val point = walk.getOrNull(index) ?: return null
        if (abs(floor.x.toLong() - point.x) + abs(floor.z.toLong() - point.z) > 1 || point == previous[index]) return null
        return previous[index].y - 1
    }

    /** Reproduce the old stairs (including facing) and only the buried, paid bedding. */
    internal fun addPreviousPavement(style: String, result: MutableMap<CivPosition, Set<String>>) {
        val previous = priorWalk ?: return
        val profile = CivsAutonomousTerraform.roadProfile(previous)
        val heights = profile.mapValues { it.value.y }
        val first = walk.first()
        val dx = walk[1].x - first.x
        val dz = walk[1].z - first.z
        for ((i, point) in walk.withIndex()) {
            if (previous[i] == point) continue
            for (lane in -1..1) {
                val old = CivPosition(point.x + lane * dz, previous[i].y - 1, point.z - lane * dx)
                result[old] = setOf(CivsSettlementLayout.pathPavement(old, heights, style,
                    downhill = CivsSettlementLayout.routeDownhill(old, previous)))
                for (y in point.y until old.y) result[old.copy(y = y)] = setOf("minecraft:cobblestone")
            }
        }
    }

    internal fun derivedFrom(measured: CivRoadGround): Boolean {
        if (owner != measured.owner || capture != measured.capture || oldFeet != measured.oldFeet) return false
        if (this == measured) return true // Outstanding work from the previous grader remains resumable.
        return (priorWalk == null || priorWalk == measured.walk) && measured.eased().walk == walk
    }

    internal fun near(floor: CivPosition) = walk.any { p ->
        abs(p.x.toLong() - floor.x) <= 2 && abs(p.z.toLong() - floor.z) <= 2
    }

    internal fun matches(original: List<CivPosition>, route: List<CivPosition>, run: IntRange): Boolean {
        if (walk.size !in CivsRoadGrounds.MIN_CHANGED..CivsRoadTerraces.MAX_SPAN || run.count() != walk.size ||
            run.first < 2 || run.last + 2 >= route.size || !capture.valid()) return false
        if (priorWalk != null) {
            if (priorWalk.size != walk.size || priorWalk == walk) return false
            for ((i, p) in priorWalk.withIndex()) {
                val left = priorWalk.getOrNull(i - 1)?.y ?: oldFeet
                val right = priorWalk.getOrNull(i + 1)?.y ?: oldFeet
                if (p.y.toLong() - oldFeet !in 1L..CivsRoadTerraces.MAX_DEPTH.toLong() ||
                    abs(p.y.toLong() - left) > 1 || abs(p.y.toLong() - right) > 1 ||
                    p.y > maxOf(left, right) || p.x != walk[i].x || p.z != walk[i].z) return false
            }
            if (previous()!!.eased().walk != walk) return false
        }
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
            if (cap.after !in CivsWallApproachCleanup.FINISHES || profile[civsTerrainKey(x, z)] != p) return 0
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
    fun corridor(proof: CivRoadGround, changedOnly: Boolean = false): Set<Long> {
        val first = proof.walk.first()
        val second = proof.walk[1]
        val dx = second.x - first.x
        val dz = second.z - first.z
        return buildSet {
            for ((i, p) in proof.walk.withIndex()) {
                if (changedOnly && proof.priorWalk?.get(i) == p) continue
                for (side in -1..1) add(civsTerrainKey(p.x + side * dz, p.z - side * dx))
            }
        }
    }

    internal fun levelLandings(route: List<CivPosition>, first: Int, length: Int, feet: Int): Boolean {
        val last = first + length - 1
        for (gap in 2..3) if (route.getOrNull(first - gap)?.y != feet || route.getOrNull(last + gap)?.y != feet)
            return false
        return true
    }

    fun proposals(city: Settlement, capture: CivSharedRoadCapture?, current: List<CivPosition>): List<CivRoadRouteOverride> {
        if (city.inventory?.mode != CivStorageMode.PHYSICAL || capture == null || capture.earthworks.isEmpty()) return emptyList()
        val previous = city.roadRouteOverrides?.get(capture.source.id.toString())
        if (previous != null && previous.restored == null) return emptyList()
        val paid = previous?.restored.orEmpty()
        return capture.earthworks.mapNotNull { measured ->
            val goal = measured.eased()
            if (paid.any { it.walk == goal.walk && it.derivedFrom(measured) }) return@mapNotNull null
            val proof = if (measured in paid) goal.copy(priorWalk = measured.walk) else goal
            val first = capture.route.indexOf(proof.walk.first().copy(y = proof.oldFeet))
            if (first < 2 || proof.walk.size + first + 1 >= current.size) return@mapNotNull null
            // A signed hollow under a level deck is not a request to undo the landing
            // of an adjacent flight. Check both ends, including the block behind each
            // future transition. Old paid sections still use their original proof.
            if (proof.priorWalk == null && proof.walk.first().y < proof.oldFeet &&
                !levelLandings(current, first, proof.walk.size, proof.oldFeet)) return@mapNotNull null
            val next = current.toMutableList()
            proof.walk.forEachIndexed { index, p -> next[first + index] = p }
            if (current == next) return@mapNotNull null
            val repair = CivRoadRouteOverride(capture.route, next, restored = (paid - measured) + proof)
            repair.takeIf { runCatching { it.validated(city, capture.source) }.isSuccess }
        }
    }

    /** The receipt also owns the two transition rows. An unrelated stretch keeps its usual verifier. */
    fun needsProof(city: Settlement, upkeep: CivRoadUpkeep): Boolean {
        if (upkeep.verge != null) return true
        val repair = upkeep.routeOverride ?: city.roadRouteOverrides?.get(upkeep.source.id.toString()) ?: return false
        return repair.restored?.any { it.near(upkeep.floor) } == true
    }

    internal fun confirmed(city: Settlement, access: CivAutonomousAccess, key: String, repair: CivRoadRouteOverride,
        proof: CivRoadGround, changes: Map<String, CivRoadRouteOverride>): Boolean {
        val saved = city.roadRouteOverrides.orEmpty()
        val id = UUID.fromString(key)
        val owner = access.sharedRoadCaptures[id] ?: return false
        val donor = access.sharedRoadCaptures[proof.owner] ?: return false
        val authority = changes[proof.owner.toString()] ?: saved[proof.owner.toString()] ?: return false
        return city.building(id) == owner.source && owner.route == repair.originalRoute &&
            access.routes[id] == (saved[key]?.route ?: owner.route) &&
            city.building(proof.owner) == donor.source && proof.capture == donor.capture &&
            donor.earthworks.any(proof::derivedFrom) && proof in authority.restored.orEmpty() && donor.route == authority.originalRoute &&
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
        if (upkeep.verge != null) {
            val key = upkeep.source.id.toString()
            val repair = saved[key] ?: return false
            val proof = CivsRoadVerge.proof(repair, upkeep) ?: return false
            return repair.route == upkeep.route && confirmed(city, access, key, repair, proof, emptyMap()) &&
                CivsRoadVerge.available(city, access)(upkeep.floor)
        }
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
