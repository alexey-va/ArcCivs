package ru.arc.civs

import java.util.UUID

/** A short landing or stair between the shoulders of two paid streets. */
internal object CivsRoadFork {
    const val PATH = "minecraft:dirt_path"
    data class Landing(val floors: Set<CivPosition>, val main: List<CivPosition>, val branch: List<CivPosition>,
        val crossings: List<List<CivPosition>> = emptyList()) {
        fun finish(style: String): String {
            val row = crossings.firstOrNull() ?: return PATH
            return CivsSettlementLayout.pathStair(style, row[0].x - row[1].x, row[0].z - row[1].z)
        }

        val singleRise get() = crossings.firstOrNull()?.size == 3

        /** The lower street may enter the centre tread head on. A side turn onto any tread
         * would create a transverse drop outside the three verified walks. */
        fun clearCentreline(route: List<CivPosition>): Boolean {
            if (crossings.isEmpty()) return true
            for (p in floors) for (i in route.indices) {
                val feet = route[i]
                if (feet.x != p.x || feet.z != p.z) continue
                if (!singleRise || feet != floors.first() || route.getOrNull(i - 1) != crossings.first().first() ||
                    route.getOrNull(i + 1) != crossings.first().last()) return false
            }
            return true
        }

        fun lowerTread(p: CivPosition) = crossings.isNotEmpty() && p.y == branch.first().y

        fun replaceable(p: CivPosition, before: String): Boolean = when {
            crossings.isEmpty() -> replaceable(before)
            lowerTread(p) && before == "minecraft:air" -> true
            lowerTread(p) && !singleRise -> false
            else -> before == PATH || before == "minecraft:coarse_dirt"
        }
    }

    fun replaceable(before: String) = before == CivsEntrancePath.GRASS || before == "minecraft:dirt" || before == "minecraft:air"

    private fun indices(route: List<CivPosition>): Map<CivPosition, Int> = buildMap(route.size) {
        for (index in route.indices) put(route[index], index)
    }

    fun landing(main: List<CivPosition>, branch: List<CivPosition>, branchAt: Map<CivPosition, Int> = indices(branch),
        mainAt: Map<CivPosition, Int> = indices(main)): Landing? {
        for (i in 2 until main.lastIndex) {
            val root = main[i]
            val j = branchAt[root] ?: continue
            if (j !in 2 until branch.lastIndex || main[i - 1] != branch[j - 1] || main[i - 2] != branch[j - 2]) continue
            val dx = main[i + 1].x - root.x
            val dz = main[i + 1].z - root.z
            val sx = branch[j + 1].x - root.x
            val sz = branch[j + 1].z - root.z
            if (dx * sx + dz * sz != 0 || root.x - main[i - 1].x != dx || root.z - main[i - 1].z != dz) continue
            fun point(lane: Int, depth: Int) = root.copy(x = root.x + lane * dx + depth * sx, z = root.z + lane * dz + depth * sz)
            val width = (1..5).takeWhile { main.getOrNull(i + it) == point(it, 0) }.size
            if (width !in 4..5 || main.getOrNull(i + width + 1) != point(width, 1)) continue
            var sideIndex = j
            var lane = 0
            val sideLanes = mutableListOf(0)
            var splitGrade = false
            for (depth in 1..9) {
                val trunk = main.getOrNull(i + width + depth) ?: break
                val side = branch.getOrNull(sideIndex + 1) ?: break
                if (trunk.copy(y = root.y) != point(width, depth) || side.copy(y = root.y) != point(lane, depth)) break
                if (trunk.y != root.y || side.y != root.y) {
                    splitGrade = trunk.y != side.y
                    break
                }
                sideIndex++
                if (lane == 0 && branch.getOrNull(sideIndex + 1) == point(1, depth)) {
                    lane++
                    sideIndex++
                }
                sideLanes += lane
            }
            // Keep the row immediately below the first tread clear. The two entrances retain their own grades.
            if (!splitGrade || sideLanes.size < 5) continue
            val end = sideLanes.lastIndex - 1
            val floors = buildSet {
                for (depth in 2..end) for (s in sideLanes[depth] + 2..width - 2)
                    add(point(s, depth).copy(y = root.y - 1))
            }
            return Landing(floors, main.subList(i, i + width + end + 1), branch.subList(j, sideIndex + 1))
        }
        if (main.size < 5 || branch.size < 5 || main[0] != branch[0]) return null
        singleRise(main, branch, mainAt)?.let { return it }
        // Continue a level lower side street straight across its elbow. Only the two inner
        // shoulders move, in a single three-wide flight. Neither paid centreline changes.
        if (main[1] != branch[1]) return null
        for (j in 2 until branch.lastIndex - 1) {
            val low = branch[j]
            val dx = low.x - branch[j + 1].x
            val dz = low.z - branch[j + 1].z
            val sx = low.x - branch[j - 1].x
            val sz = low.z - branch[j - 1].z
            if (dx * sx + dz * sz != 0) continue
            fun at(along: Int, side: Int) = CivPosition(low.x + along * dx + side * sx,
                low.y + along.coerceIn(0, 2), low.z + along * dz + side * sz)
            val i = mainAt[at(3, 0)] ?: continue
            if (i !in 2 until main.lastIndex - 1 || (1..2).any { d ->
                    branch[j - d] != at(0, -d) || branch[j + d] != at(-d, 0)
                }) continue
            val sign = if (main[i + 1] == at(3, 1)) 1 else -1
            if ((-2..2).any { main[i + it] != at(3, sign * it) }) continue
            val rows = listOf(0, -1, 1).map { side -> (0..3).map { along -> at(along, side) } }
            val floors = rows.flatMapTo(linkedSetOf()) { row -> row.slice(1..2).map { it.copy(y = it.y - 1) } }
            return Landing(floors, main.subList(i - 2, i + 3), branch.subList(j - 2, j + 3), rows)
        }
        return null
    }

    private fun singleRise(main: List<CivPosition>, branch: List<CivPosition>, mainAt: Map<CivPosition, Int>): Landing? {
        // At a one-step T junction the lower centre can interrupt the high road's shoulder.
        // Cap that notch first. All three stairs sit on the uninterrupted lower roadbed.
        for (j in 2 until branch.lastIndex - 2) {
            val low = branch[j]
            val dx = branch[j + 1].x - low.x
            val dz = branch[j + 1].z - low.z
            val sx = low.x - branch[j - 1].x
            val sz = low.z - branch[j - 1].z
            if (dx * sx + dz * sz != 0 || branch[j + 1].y != low.y) continue
            fun point(along: Int, side: Int) = CivPosition(low.x + along * dx + side * sx,
                if (along == 0) low.y else low.y + 1, low.z + along * dz + side * sz)
            val i = mainAt[point(2, 0)] ?: continue
            if (i !in 1 until main.lastIndex || branch[j - 1] != point(0, -1) || branch[j - 2] != point(0, -2) ||
                branch[j + 2] != main[i] || branch[j + 3] != point(3, 0)) continue
            val sign = if (main[i + 1] == point(2, 1)) 1 else -1
            if (main[i + 1] != point(2, sign) || main[i - 1] != point(2, -sign)) continue
            val rows = listOf(0, -1, 1).map { side -> (0..2).map { along -> point(along, side) } }
            val floors = rows.mapTo(linkedSetOf()) { it[1].copy(y = low.y) }
            return Landing(floors, main.subList(i - 1, i + 2), branch.subList(j - 2, j + 1), rows)
        }
        return null
    }

    /** Do not build a high curb on both sides of a protected, lower crossing before the stairs are paid. */
    fun retainedRoadbed(city: Settlement, building: CivBuilding, access: CivAutonomousAccess,
        route: List<CivPosition>): Set<Long> {
        if (building.type.isInfrastructure || access.routes.isEmpty() || route.size < 5) return emptySet()
        val mainAt = indices(route)
        return buildSet {
            for (owner in city.buildings) {
                if (owner.id == building.id || owner.type.isInfrastructure || owner.phase != BuildingPhase.ACTIVE) continue
                val lower = access.routes[owner.id] ?: continue
                if (lower.firstOrNull() != route.first()) continue
                val crossing = singleRise(route, lower, mainAt) ?: continue
                for (p in crossing.floors) add(civsTerrainKey(p.x, p.z))
            }
        }
    }

    fun landing(target: CivRoadUpkeep) = requireNotNull(landing(requireNotNull(target.route), requireNotNull(target.forkPartner).route))

    /** A misplaced stair on the upper street can block the whole flight. Only the centre
     * of a signed one-step crossing runs through such a landing. Resolve it off-thread. */
    fun upperLandings(steps: List<CivRoadUpkeep>): Set<CivPosition> {
        if (steps.isEmpty()) return emptySet()
        val visited = hashSetOf<CivPosition>()
        return buildSet {
            for (step in steps) {
                if (step.floor in visited) continue
                val landing = landing(step)
                visited.addAll(landing.floors)
                if (!landing.singleRise) continue
                val end = landing.crossings.first().last()
                add(end.copy(y = end.y - 1))
            }
        }
    }

    fun current(city: Settlement, access: CivAutonomousAccess, network: CivRoadUpkeepNetwork, target: CivRoadUpkeep): Boolean {
        val partner = target.forkPartner ?: return false
        // The regenerated target proves every shared owner, including a third approach added
        // since the first tread was laid. Waiting for a bill is not part of its geometry.
        val planned = network.forkTargets[target.floor] ?: return false
        if (!network.matches(city) || planned != (if (target.waitingBatch == null) target else target.copy(waitingBatch = null))) return false
        return city.construction?.id == target.waitingBatch?.orderId && city.constructionQueue.isNullOrEmpty() &&
            city.building(partner.source.id) == partner.source && target.source.id in access.sharedRoadCaptures &&
            partner.source.id in access.sharedRoadCaptures && access.routes[target.source.id] == target.route &&
            access.routes[partner.source.id] == partner.route
    }

    /** Run only while rebuilding the detached paid network. Native selection uses the ordinary per-tick builder budget. */
    fun targets(city: Settlement, access: CivAutonomousAccess, context: CivAutonomousAccessContext, profiles: Map<UUID, Map<Long, CivPosition>>,
        occupied: Set<Long>, excluded: (CivPosition) -> Boolean): List<CivRoadUpkeep> {
        val roads = access.sharedRoadCaptures.values.filter { !it.source.type.isInfrastructure && it.source.id in access.routes }
        if (roads.size < 2 || !CivsWallApproachCleanup.claimsComplete(city, access.routes.keys, context::adoptedRoute)) return emptyList()
        val reserved = occupied.toMutableSet()
        for (building in city.buildings) {
            building.transit.orEmpty().forEach { reserved += civsTerrainKey(it.x, it.z) }
            if (!building.type.isInfrastructure) CivsAutonomousGeometry.approach(building).forEach { reserved += civsTerrainKey(it.x, it.z) }
            if (building.id !in profiles) context.adoptedRoute(building.id)?.let { reserved += CivsAutonomousTerraform.roadProfile(it).keys }
        }
        val indices = roads.associate { it.source.id to indices(access.routes.getValue(it.source.id)) }
        val result = linkedMapOf<Long, CivRoadUpkeep>()
        for (main in roads) for (side in roads) {
            if (main === side) continue
            val route = access.routes.getValue(main.source.id)
            val branch = access.routes.getValue(side.source.id)
            val landing = landing(route, branch, indices.getValue(side.source.id), indices.getValue(main.source.id)) ?: continue
            if (landing.crossings.isEmpty() && main.source.entrance.y == side.source.entrance.y) continue
            if (!landing.clearCentreline(route) || !landing.clearCentreline(branch)) continue
            // A later building can reuse one of the paid streets. Its receipt must prove the
            // same directed approaches, landings and all three walks, not just the same Y.
            // Compare only owners touching this crossing, once each, on the planning executor.
            val shared = mutableSetOf(main.source.id, side.source.id)
            fun agrees(id: UUID): Boolean {
                if (id in shared) return true
                if (landing.crossings.isEmpty()) return false
                val index = indices[id] ?: return false
                val other = access.routes.getValue(id)
                if (!landing.clearCentreline(other)) return false
                if (landing(other, branch, indices.getValue(side.source.id), index) != landing &&
                    landing(route, other, index, indices.getValue(main.source.id)) != landing) return false
                shared += id
                return true
            }
            if (landing.floors.any { p ->
                    val key = civsTerrainKey(p.x, p.z)
                    val priorY = if (landing.lowerTread(p)) p.y - 1 else p.y
                    key in reserved || excluded(p) || key in result || profiles.any { (id, profile) ->
                        val prior = profile[key]
                        prior != null && (prior.y != priorY && !(landing.singleRise && prior.y == p.y) || !agrees(id))
                    } || access.reservedFortificationPorts.any { CivsAutonomousGeometry.horizontalContains(it, p) }
                }) continue
            val partner = CivRoadJunctionRoute(side.source, branch)
            val finish = landing.finish(city.style)
            for (p in landing.floors) result.putIfAbsent(civsTerrainKey(p.x, p.z),
                CivRoadUpkeep(city.id, city.worldId, city.owner, main.source.id, main.source, p, finish, route, emptyList(), forkPartner = partner))
        }
        return result.values.toList()
    }
}
