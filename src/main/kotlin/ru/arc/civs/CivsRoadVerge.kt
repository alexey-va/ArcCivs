package ru.arc.civs

import kotlin.math.abs

/** Outside the paid three lanes, lower only a continuous turf cap. Never fill a depression. */
internal object CivsRoadVerge {
    private const val WIDTH = 3
    private const val EXTENSION = 8
    private const val DIRT = "minecraft:dirt"
    private const val SHORT_GRASS = "minecraft:short_grass"
    private const val PODZOL = "minecraft:podzol[snowy=false]"

    private fun skin(data: String) = data == CivsEntrancePath.GRASS || data == PODZOL
    private fun distance(a: CivPosition, b: CivPosition) = abs(a.x - b.x) + abs(a.z - b.z)

    /** Include the level approaches and their bends, stopping before a different flight. */
    private fun section(repair: CivRoadRouteOverride, proof: CivRoadGround): List<CivPosition> {
        val route = repair.route
        if (proof.walk.size !in 6..CivsRoadTerraces.MAX_SPAN || proof.walk.any { it.y != proof.oldFeet + 1 })
            return emptyList()
        var first = route.indexOf(proof.walk.first())
        var last = first + proof.walk.lastIndex
        if (first < 0 || last >= route.size || route.subList(first, last + 1) != proof.walk) return emptyList()
        for (i in 1..EXTENSION) if (route.getOrNull(first - 1)?.y == proof.oldFeet) first-- else break
        for (i in 1..EXTENSION) if (route.getOrNull(last + 1)?.y == proof.oldFeet) last++ else break
        return route.subList(first, last + 1)
    }

    /** The hint is the nearest limiting road floor. The actual cap may be one higher on stone. */
    fun nominal(work: CivRoadUpkeep): CivRoadUpkeep {
        val seed = work.verge ?: return work
        return work.copy(floor = work.floor.copy(y = seed.y + distance(seed, work.floor)), after = CivsEntrancePath.GRASS)
    }

    fun proof(repair: CivRoadRouteOverride, work: CivRoadUpkeep): CivRoadGround? {
        val seed = work.verge ?: return null
        return repair.restored.orEmpty().firstOrNull { ground ->
            ground.owner == work.source.id && section(repair, ground).any {
                abs(it.x - seed.x) <= 1 && abs(it.z - seed.z) <= 1
            }
        }
    }

    fun validate(city: Settlement, work: CivRoadUpkeep) {
        val repair = requireNotNull(city.roadRouteOverrides?.get(work.source.id.toString()))
        val seed = requireNotNull(work.verge)
        val floor = work.floor
        require(city.inventory?.mode == CivStorageMode.PHYSICAL && city.construction == null && city.constructionQueue.isNullOrEmpty() &&
            !work.source.type.isInfrastructure && work.route == repair.route && work.routeOverride == null &&
            work.linkedRouteOverrides == null && work.previousRouteOverrides == null && work.authoredAfter == null &&
            work.junction == null && work.hall == null && work.wallCleanup == null && work.forkPartner == null &&
            work.waitingBatch == null && work.neighbours.isEmpty() && skin(work.after))
        require(city.contains(floor.x, floor.z) && floor.y in -4_094..4_093 && city.contains(seed.x, seed.z) &&
            distance(seed, floor) in 1..WIDTH && floor.y - nominal(work).floor.y in 0..1 &&
            CivsAutonomousTerraform.roadProfileContains(repair.route, seed) && proof(repair, work) != null)
    }

    /** Compute the exclusions once per detached network. Re-open them for the selected receipt only. */
    fun available(city: Settlement, access: CivAutonomousAccess): (CivPosition) -> Boolean {
        val plan = city.autonomy?.plan
        val built = civsProtectedBuildings(city).toList()
        val boxes = built.map { CivsAutonomousGeometry.futureBounds(city, it) } + plan?.plots.orEmpty().map { it.envelope } +
            plan?.walls.orEmpty() + plan?.gates.orEmpty() + access.reservedFortificationPorts
        val plots = built + plan?.plots.orEmpty().map { it.building }
        val entries = buildSet {
            fun occupy(p: CivPosition) { add(civsTerrainKey(p.x, p.z)) }
            for (building in plots) {
                building.transit.orEmpty().forEach(::occupy)
                CivsAutonomousGeometry.approach(building).forEach(::occupy)
            }
            access.infrastructure.forEach { it.transit.forEach(::occupy) }
            addAll(access.hallApproach(city)?.columns.orEmpty().keys)
        }
        val streets = access.routes.values + plan?.routes.orEmpty().values
        return { p ->
            city.contains(p.x, p.z) && civsTerrainKey(p.x, p.z) !in entries &&
                boxes.none { CivsAutonomousGeometry.horizontalContains(it, p) } &&
                plots.none { CivsWorksiteLayouts.isField(it, p.x, p.z) } &&
                streets.none { route -> route.any { abs(it.x - p.x) <= 1 && abs(it.z - p.z) <= 1 } }
        }
    }

    /** Detached network construction only. One probe per X/Z, even where the approaches meet. */
    fun targets(city: Settlement, access: CivAutonomousAccess, occupied: (Long) -> Boolean): List<CivRoadUpkeep> {
        if (city.inventory?.mode != CivStorageMode.PHYSICAL || city.roadRouteOverrides == null ||
            city.construction != null || !city.constructionQueue.isNullOrEmpty()) return emptyList()
        val chosen = linkedMapOf<Long, CivRoadUpkeep>()
        for ((key, repair) in city.roadRouteOverrides) for (ground in repair.restored.orEmpty()) {
            if (ground.owner.toString() != key) continue
            val window = section(repair, ground)
            if (window.isEmpty() || !CivsRoadGrounds.confirmed(city, access, key, repair, ground, emptyMap())) continue
            val source = requireNotNull(city.building(ground.owner))
            for (seed in CivsAutonomousTerraform.roadProfile(window).values) {
                if (!CivsAutonomousTerraform.roadProfileContains(repair.route, seed)) continue
                for (dx in -WIDTH..WIDTH) for (dz in -WIDTH..WIDTH) {
                    val d = abs(dx) + abs(dz)
                    if (d !in 1..WIDTH) continue
                    val floor = CivPosition(seed.x + dx, seed.y + d, seed.z + dz)
                    val at = civsTerrainKey(floor.x, floor.z)
                    if (occupied(at) || chosen[at]?.floor?.y?.let { it <= floor.y } == true) continue
                    chosen[at] = CivRoadUpkeep(city.id, city.worldId, city.owner, source.id, source, floor,
                        CivsEntrancePath.GRASS, repair.route, emptyList(), verge = seed)
                }
            }
        }
        if (chosen.isEmpty()) return emptyList()
        val allowed = available(city, access)
        return chosen.values.filter { allowed(it.floor) }.sortedBy { distance(it.floor, requireNotNull(it.verge)) }
    }

    /** The before-images must describe solid dirt ending at the exact original grass or podzol. */
    fun validateChanges(work: CivRoadUpkeep, changes: List<CivPlanBlock>) {
        val floor = work.floor
        val cap = changes.lastIndex - if (changes.lastOrNull()?.before == SHORT_GRASS) 1 else 0
        require(cap in 1..CivsRoadTerraces.MAX_DEPTH)
        changes.forEachIndexed { index, change ->
            val before = when (index) { cap -> work.after; cap + 1 -> SHORT_GRASS; else -> DIRT }
            require(change.position == floor.copy(y = floor.y + index) && change.before == before &&
                change.after == (if (index == 0) work.after else "minecraft:air"))
        }
    }

    fun cut(work: CivRoadUpkeep, read: (CivPosition) -> String): Pair<CivRoadUpkeep, List<CivPlanBlock>>? {
        val base = nominal(work).floor
        val floor = when (read(base)) {
            DIRT -> base
            "minecraft:stone" -> base.copy(y = base.y + 1).takeIf { read(it) == DIRT } ?: return null
            else -> return null
        }
        val changes = mutableListOf<CivPlanBlock>()
        for (dy in 1..CivsRoadTerraces.MAX_DEPTH) {
            val p = floor.copy(y = floor.y + dy)
            val before = read(p)
            changes += CivPlanBlock(p, before, "minecraft:air")
            if (before == DIRT) continue
            if (!skin(before)) return null
            val top = p.copy(y = p.y + 1)
            when (read(top)) {
                "minecraft:air" -> Unit
                SHORT_GRASS -> {
                    if (read(top.copy(y = top.y + 1)) != "minecraft:air") return null
                    changes += CivPlanBlock(top, SHORT_GRASS, "minecraft:air")
                }
                else -> return null
            }
            return work.copy(floor = floor, after = before) to (listOf(CivPlanBlock(floor, DIRT, before)) + changes)
        }
        return null
    }
}
