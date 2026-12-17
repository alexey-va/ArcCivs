package ru.arc.civs

import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.UUID
import kotlin.math.abs
import org.bukkit.Bukkit
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.type.Stairs

/** Validate one stored walk without building a list of boxed columns or adjacent pairs. */
internal fun validateRoadWalk(city: Settlement, route: List<CivPosition>, minimum: Int) {
    require(route.size in minimum..CivsAutonomousTerraform.MAXIMUM_ROUTE_LENGTH)
    val columns = LongOpenHashSet(route.size)
    var previous: CivPosition? = null
    for (point in route) {
        require(city.contains(point.x, point.z) && point.y in -4_093..4_094 &&
            columns.add(civsTerrainKey(point.x, point.z)))
        previous?.let { prior ->
            require(abs(prior.x.toLong() - point.x) + abs(prior.z.toLong() - point.z) == 1L &&
                abs(prior.y.toLong() - point.y) <= 1L)
        }
        previous = point
    }
}

/** Bounded local cuts, each checked against the immutable accepted route. */
data class CivRoadRouteOverride(val originalRoute: List<CivPosition>, val route: List<CivPosition>,
    val gateDetours: List<CivGateRouteDetour>? = null, val restored: List<CivRoadGround>? = null) {
    // A plain grade depends only on the two walks, the town boundary and the entrance.
    // The points are immutable. Never trust a caller's mutable list or persist a validation result.
    private class CheckedGrade(val center: CivPosition, val radius: Int, val walks: CivRoadRouteOverride)
    @Transient @Volatile private var checkedGrade: CheckedGrade? = null

    internal fun detached(): CivRoadRouteOverride {
        checkedGrade?.let { if (it.walks == this) return it.walks }
        return copy(originalRoute = java.util.List.copyOf(originalRoute), route = java.util.List.copyOf(route),
            gateDetours = gateDetours?.map { it.detached() },
            restored = restored?.let { java.util.List.copyOf(it.map(CivRoadGround::detached)) })
    }

    internal fun changed(): List<Int> {
        // Gate detours are not road-grade repairs. Their validated tail follows every old vertical cut,
        // so the existing upkeep owner keeps those cuts and their indices unchanged.
        val gradeEnd = gateDetours?.minOfOrNull { route.indexOf(it.after.first()) } ?: route.size
        return originalRoute.indices.filter { it < gradeEnd && originalRoute[it] != route[it] }
    }

    internal fun runs(): List<IntRange> {
        val cuts = changed().fold(mutableListOf<IntRange>()) { result, index ->
            if (result.lastOrNull()?.last == index - 1) result[result.lastIndex] = result.last().first..index
            else result += index..index
            result
        }
        // A new bend may abut a previously paid, straight hump. Keep each proof independently
        // reproducible from the two stored walks; never merge it into a longer arbitrary cut.
        if (restored != null) return cuts
        for (i in cuts.indices.reversed()) {
            val run = cuts[i]
            if (run.count() !in 2..10) continue
            val split = when {
                bendStep(run.first..run.first) && hump(run.first + 1..run.last) -> run.first
                bendStep(run.last..run.last) && hump(run.first until run.last) -> run.last - 1
                else -> continue
            }
            cuts[i] = run.first..split
            cuts.add(i + 1, split + 1..run.last)
        }
        return cuts
    }

    internal fun hump(run: IntRange): Boolean {
        if (run.count() > 9 || run.first <= 0 || run.last >= route.lastIndex) return false
        val level = originalRoute[run.first - 1].y
        val section = originalRoute.subList(run.first - 1, run.last + 2)
        return originalRoute[run.last + 1].y == level && run.all {
            originalRoute[it].y - level in 1..3 && route[it].y == level
        } && (section.all { it.x == section.first().x } || section.all { it.z == section.first().z })
    }

    internal fun terrace(run: IntRange): Boolean = restored?.any { it.matches(originalRoute, route, run) }
        ?: CivsRoadTerraces.valid(originalRoute, route, run)

    /** A cut may only rise again as part of a proved terrace. Compare to the paid walk, not just the blueprint. */
    internal fun permitsGradeChange(before: List<CivPosition>, changes: List<Int>): Boolean {
        if (changes.isEmpty() || before.size != route.size) return false
        val span = changes.last() - changes.first()
        val separated = span + 1 != changes.size
        if (separated && span >= CivsRoadTerraces.MAX_SPAN) return false
        if (!separated && changes.all { route[it].y < before[it].y }) return true
        val runs = runs()
        if (separated && !runs.all(::terrace)) return false
        return changes.all { index ->
            route[index].y < before[index].y || route[index].y == before[index].y + 1 &&
                runs.any { index in it && (separated || terrace(it)) }
        }
    }

    /** Viewed from either end, the low corner needs a full row before the straight flight. */
    internal fun bendStep(run: IntRange): Boolean {
        if (run.count() != 1 || run.first !in 1 until route.lastIndex) return false
        val at = run.first
        val high = originalRoute[at]
        val towardCorner = if (originalRoute[at + 1].y < high.y) 1 else -1
        val before = route[at - towardCorner]
        val corner = originalRoute[at + towardCorner]
        val after = originalRoute.getOrNull(at + 2 * towardCorner) ?: return false
        return high.y == before.y && corner.y == high.y - 1 && after.y == corner.y &&
            route[at].y == corner.y &&
            (before.x == high.x && high.x == corner.x || before.z == high.z && high.z == corner.z) &&
            high.x != after.x && high.z != after.z
    }

    internal fun validated(city: Settlement, source: CivBuilding) {
        // Gates and walls can share an accepted approach; authored ROAD transit keeps its own grade.
        require(source.type != BuildingType.ROAD)
        require(originalRoute.size in 4..CivsAutonomousTerraform.MAXIMUM_ROUTE_LENGTH &&
            route.size in 4..CivsAutonomousTerraform.MAXIMUM_ROUTE_LENGTH)
        require(originalRoute.last() == source.entrance && route.last() == source.entrance)
        if (restored != null) require(gateDetours == null && !source.type.isInfrastructure)
        if (gateDetours != null) {
            // Detours also depend on current gates and shared owners. Always check them against this city.
            validateRoadWalk(city, originalRoute, minimum = 4)
            validateRoadWalk(city, route, minimum = 4)
            require(route.first() == originalRoute.first())
            val base = CivsGateRoutes.base(city, source, this)
            if (base != originalRoute) CivRoadRouteOverride(originalRoute, base).validated(city, source)
            return
        }
        val known = checkedGrade
        if (known != null && known.center == city.center && known.radius == city.radius && known.walks == this) return
        val frozen = detached()
        frozen.validateGrade(city)
        val checked = CheckedGrade(city.center, city.radius, frozen)
        frozen.checkedGrade = checked
        checkedGrade = checked
    }

    private fun validateGrade(city: Settlement) {
        validateRoadWalk(city, originalRoute, minimum = 4)
        validateRoadWalk(city, route, minimum = 4)
        require(route.size == originalRoute.size && route.first() == originalRoute.first() &&
            route.indices.all { route[it].x == originalRoute[it].x && route[it].z == originalRoute[it].z })
        val cuts = runs()
        require(cuts.isNotEmpty())
        if (restored != null) {
            require(restored.size == cuts.size && restored.size <= CivsAutonomousTerraform.MAXIMUM_ROUTE_LENGTH / CivsRoadGrounds.MIN_CHANGED)
            require(cuts.all { run -> restored.singleOrNull { it.matches(originalRoute, route, run) } != null })
            return
        }
        for (run in cuts) {
            require(run.first > 0 && run.last < route.lastIndex)
            val at = run.first
            val turn = run.count() <= 2 && run.all { route[it].y == originalRoute[it].y - 1 } &&
                originalRoute[at - 1].x != originalRoute[at + 1].x && originalRoute[at - 1].z != originalRoute[at + 1].z &&
                originalRoute[at].y == originalRoute[at - 1].y + 1 && route[at].y == route[at - 1].y &&
                route[at + 1].y in route[at].y..route[at].y + 1
            require(turn || hump(run) || bendStep(run) || terrace(run))
        }
    }
}

/** Local accepted owners needed to reproduce a shared shoulder after a restart. */
data class CivRoadJunctionRoute(val source: CivBuilding, val route: List<CivPosition>)

data class CivRoadJunction(val repairOwner: UUID, val repair: CivRoadRouteOverride, val run: Int,
    val owners: List<CivRoadJunctionRoute>) {
    internal fun section(): List<CivPosition> = repair.route.subList(run - 1, run + 2)
    internal fun columns(): Set<Long> = CivsAutonomousTerraform.roadProfile(section()).keys

    internal fun validated(city: Settlement) {
        require(owners.size in 1..4 && owners.map { it.source.id }.distinct().size == owners.size)
        val source = requireNotNull(owners.singleOrNull { it.source.id == repairOwner })
        repair.validated(city, source.source)
        require(repair.bendStep(run..run) && run..run in repair.runs())
        require(source.route.size == repair.route.size)
        require(source.route.indices.filter { source.route[it] != repair.route[it] } == listOf(run))
        require(source.route[run] == repair.originalRoute[run])
        require(city.roadRouteOverrides?.get(repairOwner.toString())?.let { it.route == source.route || it == repair }
            ?: (source.route == repair.originalRoute))
        owners.forEach { owner ->
            val building = owner.source
            require(city.building(building.id) == building && building.phase == BuildingPhase.ACTIVE && !building.type.isInfrastructure)
            validateRoadWalk(city, owner.route, minimum = 4)
            require(owner.route.last() == building.entrance)
            city.roadRouteOverrides?.get(building.id.toString())?.let { current ->
                require(current.route == owner.route || building.id == repairOwner && current == repair)
            }
        }
        val keys = columns()
        require(keys.size <= 24)
        owners.forEach { owner ->
            val route = if (owner.source.id == repairOwner) repair.route else owner.route
            val indices = route.indices.filter { civsTerrainKey(route[it].x, route[it].z) in keys }
            require(indices.zipWithNext().all { (a, b) -> b == a + 1 })
            if (indices.isNotEmpty()) require(route.subList(maxOf(0, indices.first() - 1), minOf(route.size, indices.last() + 2)).all { p ->
                section().any { abs(it.x.toLong() - p.x) <= 2L && abs(it.z.toLong() - p.z) <= 2L }
            })
        }
        require(city.buildings.none { it.type == BuildingType.ROAD && it.transit.orEmpty().any { p -> civsTerrainKey(p.x, p.z) in keys } })
        val before = CivsAutonomousTerraform.roadProfile(source.route)
        val after = CivsAutonomousTerraform.roadProfile(repair.route)
        owners.filter { it.source.id != repairOwner }.forEach { owner ->
            val profile = CivsAutonomousTerraform.roadProfile(owner.route)
            after.filter { (key, p) -> before[key] != p }.forEach { (key, p) ->
                require(profile[key]?.let { it.y == p.y || CivsRoadMaintenance.sharedShoulder(key, p, owner.route, profile) } != false)
            }
        }
    }

    /** The normal network owner supplies both finishes; projection never invents an isolated route. */
    internal fun targets(city: Settlement, after: Boolean): List<CivRoadUpkeep> {
        val routes = owners.associate { it.source.id to if (after && it.source.id == repairOwner) repair.originalRoute else it.route }
        val state = city.copy(roadRouteOverrides = if (after) mapOf(repairOwner.toString() to repair) else null)
        val plans = owners.map { owner -> CivPlacementPlan(owner.source.id, city.id, city.worldId, owner.source,
            emptyList(), terrain = CivTerraformPlan(owner.source.bounds, emptyList(), routes.getValue(owner.source.id),
                owner.source.anchor.y, 0, 0)) }
        return CivsRoadMaintenance.prepare(state, plans, proposeCuts = false, restrictTo = columns()).targets
    }
}

/** A bounded witness copied from an accepted capture, never a replacement for that capture. */
data class CivRoadUpkeep(
    val cityId: UUID,
    val worldId: UUID,
    val owner: UUID,
    val planId: UUID,
    val source: CivBuilding,
    val floor: CivPosition,
    val after: String,
    /** Null denotes an authored ROAD transit cell; approaches retain the route that owns their profile. */
    val route: List<CivPosition>?,
    val neighbours: List<CivPosition>,
    val routeOverride: CivRoadRouteOverride? = null,
    /** Exact retained ROAD finish, or the original coarse dirt recorded on this approach. */
    val authoredAfter: String? = null,
    /** Only owners sharing the complete same-grade cut; committed in the same existing receipt. */
    val linkedRouteOverrides: Map<String, CivRoadRouteOverride>? = null,
    /** Exact pre-receipt values for touched owners; absent entries previously had no override. */
    val previousRouteOverrides: Map<String, CivRoadRouteOverride>? = null,
    /** Optional for historical receipts; new shared bend corrections retain every local paid owner. */
    val junction: CivRoadJunction? = null,
    /** Only new Hall work can quote an outbound shared prefix and the ground between its branches. */
    val hall: CivHallApproach? = null,
    val wallCleanup: CivWallApproachCleanup? = null,
    val forkPartner: CivRoadJunctionRoute? = null,
    val requirePreparedCap: Boolean = false,
    val waitingBatch: CivRoadWaitingBatch? = null,
    /** Limiting paid road floor for an optional natural bank cut. */
    val verge: CivPosition? = null,
    /** Null also describes receipts written before whole-row stair work. */
    val stairRow: CivRoadStairRow? = null,
) {
    internal fun overrides(): Map<String, CivRoadRouteOverride> = routeOverride?.let {
        linkedRouteOverrides.orEmpty() + (source.id.toString() to it)
    }.orEmpty()
    internal val preparedCap get() = authoredAfter == "minecraft:coarse_dirt"
    internal val preparedCentre get() = preparedCap && route?.contains(floor.copy(y = floor.y + 1)) == true
    private val waitingColumn get() = (hall != null || forkPartner != null || preparedCap) &&
        routeOverride == null && junction == null && wallCleanup == null
    internal val waitingRepair get() = if (stairRow?.levelCut == true || stairRow?.curb != null) routeOverride == null else
        waitingColumn && stairRow?.turnFlight != true &&
        stairRow?.wings?.all { it.waitingColumn } != false

    // An ACTIVE upgrade can be queued without a geometry change. A fork needs both streets
    // to stay available through payment, as in CivsRoadFork.current.
    internal fun queueAllows(city: Settlement) = forkPartner == null || city.constructionQueue.isNullOrEmpty()

    internal fun validated(city: Settlement) {
        require(city.id == cityId && city.worldId == worldId && city.owner == owner && city.pendingDeletion == null)
        require(planId == source.id && source.phase == BuildingPhase.ACTIVE && city.building(source.id) == source)
        stairRow?.validate(city, this)
        if (stairRow?.retiredGrade != null) return
        if (requirePreparedCap) require(preparedCentre || preparedCap && route != null && "_stairs[" in after &&
            CivsSettlementLayout.routeDownhill(floor, route) != null)
        if (verge != null) { CivsRoadVerge.validate(city, this); return }
        forkPartner?.let { other ->
            require(!source.type.isInfrastructure && other.source.id != source.id && !other.source.type.isInfrastructure &&
                city.building(other.source.id) == other.source && other.source.phase == BuildingPhase.ACTIVE &&
                routeOverride == null && linkedRouteOverrides == null && previousRouteOverrides == null && junction == null &&
                authoredAfter == null && hall == null && wallCleanup == null && neighbours.isEmpty() && city.contains(floor.x, floor.z))
            require(route != null && route.size in 4..256 && route.last() == source.entrance &&
                other.route.size in 4..256 && other.route.last() == other.source.entrance)
            val landing = CivsRoadFork.landing(this)
            if (landing.crossings.isNotEmpty()) {
                validateRoadWalk(city, route, minimum = 5)
                validateRoadWalk(city, other.route, minimum = 5)
            }
            require(floor in landing.floors && after == landing.finish(city.style))
            return
        }
        wallCleanup?.let { it.validated(city, this); return }
        CivsGateSharedApproaches.repair(city, this)?.let { CivsGateSharedApproaches.validateWork(city, this, it); return }
        hall?.let { proof ->
            require(route == null && routeOverride == null && linkedRouteOverrides == null && previousRouteOverrides == null &&
                authoredAfter == null && junction == null && neighbours.isEmpty() && city.contains(floor.x, floor.z))
            val layout = requireNotNull(CivsTownHallApproach.from(city, source, proof))
            require(layout.surfaces[floor] == after)
            return
        }
        val path = route?.let { CivsEntrancePath.from(source, it) }
        val forecourt = route != null && routeOverride == null && junction == null &&
            source.bounds.contains(floor.x, floor.y, floor.z) && CivsWorksiteLayouts.forecourt(source)[floor] == after
        val preferred = routeOverride == null && junction == null && path?.surface(floor, city.style) == after
        val terraceBank = terraceBank()
        require(city.contains(floor.x, floor.z) && floor.y in -4_094..4_093 &&
            (CivsRoadMaintenance.surface(after) || preferred || forecourt || terraceBank))
        require(neighbours.size <= 4 && neighbours.map { civsTerrainKey(it.x, it.z) }.distinct().size == neighbours.size)
        require(neighbours.all { abs(it.x.toLong() - floor.x) + abs(it.z.toLong() - floor.z) == 1L &&
            abs(it.y.toLong() - floor.y) <= 1L && city.contains(it.x, it.z) })
        val profile = (neighbours + floor).associate { civsTerrainKey(it.x, it.z) to it.y }
        junction?.let {
            it.validated(city)
            require(civsTerrainKey(floor.x, floor.z) in it.columns())
            require(it.owners.any { owner -> owner.source == source })
            val target = requireNotNull(it.targets(city, after = true).singleOrNull { target -> target.floor == floor })
            require(target.source == source && target.neighbours == neighbours && target.route == route)
            require(target.after == after || target.after == "minecraft:dirt_path" && route != null &&
                floor in CivsSettlementLayout.turnFloors(route) && after == CivsSettlementLayout.legacyLanding(floor, profile, city.style))
        }
        if (preparedCap) require(!source.type.isInfrastructure && routeOverride == null && junction == null &&
            route != null && CivsAutonomousTerraform.roadProfileContains(route, floor) &&
            (after == "minecraft:dirt_path" || "_stairs[" in after))
        else if (authoredAfter != null) require(route == null && source.type == BuildingType.ROAD &&
            CivsRoadMaintenance.surface(authoredAfter))
        if (routeOverride == null) require(linkedRouteOverrides == null && previousRouteOverrides == null)
        routeOverride?.let { repair ->
            repair.validated(city, source)
            require(city.roadRouteOverrides?.get(source.id.toString())?.originalRoute?.let { it == repair.originalRoute } != false)
            val ground = repair.restored?.lastOrNull()
            if (ground != null) require(ground.owner == source.id && city.inventory?.mode == CivStorageMode.PHYSICAL)
            val repairs = overrides()
            require(repairs.size <= CivsRules.MAX_BUILDINGS && linkedRouteOverrides?.containsKey(source.id.toString()) != true)
            require(previousRouteOverrides.orEmpty() == city.roadRouteOverrides.orEmpty().filterKeys { it in repairs })
            val previous = city.roadRouteOverrides?.get(source.id.toString())?.route ?: repair.originalRoute
            val changed = repair.route.indices.filter { repair.route[it] != previous[it] }
            if (repair.runs().any { repair.bendStep(it) && it.first in changed })
                require(changed.size == 1 && junction?.repair == repair && junction.repairOwner == source.id && junction.run == changed.single())
            require(changed.isNotEmpty() && (changed.zipWithNext().all { (a, b) -> b == a + 1 } ||
                changed.last() - changed.first() < CivsRoadTerraces.MAX_SPAN && repair.runs().all(repair::terrace)) &&
                route == repair.route && floor == repair.route[changed.first()].let { it.copy(y = it.y - 1) })
            val beforeSection = previous.subList(changed.first() - 1, changed.last() + 2)
            val afterSection = repair.route.subList(changed.first() - 1, changed.last() + 2)
            repairs.forEach { (id, value) ->
                val building = requireNotNull(city.building(UUID.fromString(id)))
                require(building.phase == BuildingPhase.ACTIVE && id == building.id.toString())
                value.validated(city, building)
                val old = city.roadRouteOverrides?.get(id)
                require(old == null || old.originalRoute == value.originalRoute)
                val before = old?.route ?: value.originalRoute
                val changes = value.route.indices.filter { before[it] != value.route[it] }
                if (ground?.priorWalk != null) {
                    // This is a replacement of one exact paid section, never a new right to dig.
                    val prior = requireNotNull(ground.previous())
                    val restored = requireNotNull(old?.restored)
                    require(id == source.id.toString() && repairs.size == 1 && prior in restored &&
                        value.restored == (restored - prior) + ground)
                    val first = before.indexOf(prior.walk.first())
                    require(first >= 2 && first + prior.walk.size <= before.size &&
                        before.subList(first, first + prior.walk.size) == prior.walk &&
                        value.route.subList(first, first + prior.walk.size) == ground.walk &&
                        changes.isNotEmpty() && changes.all { it in first until first + prior.walk.size })
                } else if (ground != null) {
                    require((old == null || old.restored != null) && value.restored == old?.restored.orEmpty() + ground &&
                        changes.size == ground.walk.size && ground.matches(before, value.route, changes.first()..changes.last()))
                } else {
                    require(old?.restored == null && value.restored == null)
                    require(value.permitsGradeChange(before, changes))
                }
                val from = before.subList(changes.first() - 1, changes.last() + 2)
                val to = value.route.subList(changes.first() - 1, changes.last() + 2)
                require(from == beforeSection && to == afterSection || from == beforeSection.asReversed() && to == afterSection.asReversed())
            }
        }
        if (routeOverride == null) city.roadRouteOverrides?.get(source.id.toString())?.let { require(route == it.route) }
        if (route == null) {
            require(source.type == BuildingType.ROAD && source.transit.orEmpty().contains(floor.copy(y = floor.y + 1)))
            require(after == "minecraft:cobblestone" || after.startsWith("minecraft:cobblestone_stairs[") ||
                after == CivsSettlementLayout.pathPavement(floor, profile, city.style, legacyStairAtTurn = true) ||
                authoredAfter?.replace("minecraft:cobblestone_stairs[", "minecraft:${CivsSettlementLayout.wood(city.style)}_stairs[") == after &&
                    CivsRoadMaintenance.authoredStep(floor, after, profile, city.style) ||
                authoredAfter != null && CivsRoadMaintenance.landing(authoredAfter) &&
                    authoredAfter == CivsSettlementLayout.legacyLanding(floor, profile, city.style) &&
                    (after == authoredAfter || after == "minecraft:dirt_path"))
        } else {
            require(!source.type.isInfrastructure)
            validateRoadWalk(city, route, minimum = 1)
            require(route.last() == source.entrance)
            // A new signature licenses only its paired floor and finish. Other receipts retain the original proof below.
            if (forecourt || preferred || terraceBank) return
            require(CivsAutonomousTerraform.roadProfileContains(route, floor) ||
                CivsAutonomousGeometry.approach(source).any { it.x == floor.x && it.z == floor.z } &&
                    CivsAutonomousTerraform.approachFloor(route, floor) == floor)
            // Completed receipts from the original straight-only finish remain recoverable.
            require(after == CivsSettlementLayout.pavement(floor, profile) ||
                after == CivsSettlementLayout.pathPavement(floor, profile, city.style, legacyStairAtTurn = true) ||
                after == CivsSettlementLayout.pathPavement(floor, profile, city.style,
                    atTurn = floor in CivsSettlementLayout.turnFloors(route), downhill = CivsSettlementLayout.routeDownhill(floor, route)) ||
                after == CivsRoadMaintenance.apronCorner(source, route, floor, profile, city.style) ||
                CivsRoadMaintenance.landing(after) && floor in CivsSettlementLayout.turnFloors(route) &&
                    after == CivsSettlementLayout.legacyLanding(floor, profile, city.style))
        }
    }

    internal fun terraceBank(): Boolean = verge == null && routeOverride == null && junction == null && forkPartner == null && route != null &&
        after == CivsEntrancePath.GRASS && CivsRoadTerraces.banks(route)[civsTerrainKey(floor.x, floor.z)] == floor
}

/** One paid native column. The existing inventory journal owns replay, locks and retirement. */
data class CivRoadUpkeepReceipt(val workerBefore: CivWorker, val stockBefore: Stock,
    val work: CivWorldWork, val acceptedAt: Long) {
    fun before(after: Settlement): Settlement = after.copy(stock = stockBefore,
        workers = after.workers.map { if (it.id == workerBefore.id) workerBefore else it }, revision = after.revision - 1,
        roadRouteOverrides = when {
            work.upkeep?.stairRow?.retiredGrade != null -> after.roadRouteOverrides.orEmpty() +
                (work.upkeep.source.id.toString() to work.upkeep.stairRow.retiredGrade)
            work.upkeep?.routeOverride != null ->
                (after.roadRouteOverrides.orEmpty() - work.upkeep.overrides().keys + work.upkeep.previousRouteOverrides.orEmpty())
                    .takeIf { it.isNotEmpty() }
            else -> after.roadRouteOverrides
        })

    fun validated(after: Settlement, changes: List<CivInventorySlotChange> = emptyList()) {
        require(after.autonomy != null && work.workerId == workerBefore.id && acceptedAt >= 0)
        if (CivsAutonomy.legacyStock(after)) require(changes.isEmpty()) else {
            require(after.inventory?.mode == CivStorageMode.PHYSICAL && after.stock == stockBefore)
            val builder = requireNotNull(after.building(work.buildingId))
            val removed = linkedMapOf<String, Long>()
            changes.forEach { change ->
                require(change.container == builder.control || builder.bounds.contains(
                    change.container.x, change.container.y, change.container.z))
                require(after.buildings.none { it.id != builder.id && it.control == change.container })
                val item = requireNotNull(change.before)
                require(change.after == null || change.after.material == item.material && change.after.amount < item.amount)
                removed.merge(item.material, (item.amount - (change.after?.amount ?: 0)).toLong(), Math::addExact)
            }
            require(removed == work.storageInputs(workerBefore))
        }
        require(CivsRoadMaintenance.complete(before(after), work, acceptedAt, nativePaid = true) == after)
    }
}

internal fun CivRoadUpkeep.detached(): CivRoadUpkeep {
    fun repair(value: CivRoadRouteOverride) = value.detached()
    return copy(hall = hall?.detached(), wallCleanup = wallCleanup?.detached(), stairRow = stairRow?.detached(),
        forkPartner = forkPartner?.copy(source = forkPartner.source.copy(transit = forkPartner.source.transit?.toList()), route = forkPartner.route.toList()),
        source = source.copy(transit = source.transit?.toList()), route = route?.toList(), neighbours = neighbours.toList(),
        routeOverride = routeOverride?.let(::repair), linkedRouteOverrides = linkedRouteOverrides?.mapValues { repair(it.value) },
        previousRouteOverrides = previousRouteOverrides?.mapValues { repair(it.value) },
        junction = junction?.let { value -> value.copy(repair = repair(value.repair), owners = value.owners.map { owner ->
            owner.copy(source = owner.source.copy(transit = owner.source.transit?.toList()), route = owner.route.toList())
        }) })
}

/** Snapshot the accepted proof before the store hands its serialization to an I/O worker. */
internal fun CivRoadUpkeepReceipt.detached(): CivRoadUpkeepReceipt = copy(
    workerBefore = workerBefore.copy(skills = workerBefore.skills?.toMap(), inventory = workerBefore.inventory?.toMap(),
        items = workerBefore.items?.toList(), parentIds = workerBefore.parentIds?.toSet(),
        life = workerBefore.life?.let { it.copy(education = it.education?.toMap()) }),
    work = work.copy(changes = work.changes.toList(), inputs = work.inputs.toMap(), outputs = work.outputs.toMap(),
        equipmentAfter = work.equipmentAfter?.toList(), miningSections = work.miningSections?.toMap(),
        miningAccessSections = work.miningAccessSections?.toMap(), miningDeferredSeals = work.miningDeferredSeals?.toSet(),
        upkeep = work.upkeep?.detached()),
)

/** Detached, reconstructible read model of existing retained journals. No new persistent job or registry. */
internal data class CivRoadUpkeepNetwork(val cityId: UUID, val worldId: UUID,
    val buildings: List<CivBuilding>, val targets: List<CivRoadUpkeep>,
    val routeOverrides: Map<String, CivRoadRouteOverride>? = null,
    val deferredDescent: CivRoadDescentDeferral? = null, val groupStairs: Boolean = false,
    @Transient val turnRepairs: Map<CivPosition, CivRoadUpkeep> = emptyMap(),
    @Transient private val replayFormerRows: Boolean = false) {
    // Keep individual witnesses for retained ownership and old receipts, offer jobs only to builders.
    @Transient val stairRows = if (groupStairs) CivsRoadStairRows.compile(targets, turnRepairs,
        if (replayFormerRows) emptyList() else buildings, routeOverrides) else null
    @Transient val jobs = stairRows?.let { rows -> targets.mapNotNull(rows::job) } ?: targets
    val waitingRepairs = CivsRoadLevelCut.waitingRepairs(jobs)
    @Transient val forkTargets = targets.filter { it.forkPartner != null }.associateBy { it.floor }
    var waitingPass: CivRoadWaitingPass? = null
    // A background observation can delay another observation, never a builder's live capture.
    @Transient var observedGrade: Pair<CivRoadUpkeep, Int>? = null
    // Length of the admitted lane prefix, computed with this detached network.
    @Transient var restoredColumns: Int = 0
    // The following prefix also includes proved stair crossings and their upper landings.
    @Transient var gradePrefix: Int = 0
    @Transient var refusedGrades: Int = 0

    // Built with the detached network, so a report never searches the target list.
    @Transient
    val reportedSurfaces = targets.asSequence().filter { target ->
        target.routeOverride == null && target.junction == null && target.wallCleanup == null &&
            target.hall == null && target.forkPartner == null && !target.requirePreparedCap &&
            CivsRoadMaintenance.surface(target.after) && stairRows?.reportable(target) != false
    }.associateBy({ it.floor }, { stairRows?.at(it.floor) ?: it })

    fun matches(city: Settlement): Boolean = cityId == city.id && worldId == city.worldId &&
        buildings == city.buildings && routeOverrides == city.roadRouteOverrides
}

internal data class CivRoadDescentDeferral(val floor: CivPosition, val downhill: CivPosition, val count: Int)

/** Main-thread native scan owner; only preparation of the detached network runs off-thread. */
internal class CivsRoadMaintenance(private val world: CivsWorld,
    private val registerSurface: ((UUID, CivPosition) -> Unit)? = null,
    private val paymentPossible: (Settlement, Long) -> Boolean? = { _, _ -> true },
    private val constructionSite: (UUID, UUID) -> CivConstructionSite? = { _, _ -> null },
    private val planningBuildingStock: (Settlement, UUID) -> Map<String, Long> = { _, _ -> emptyMap() },
    private val clock: () -> Long = System::currentTimeMillis,
    private val currentTick: () -> Int = Bukkit::getCurrentTick) {
    private val networks = mutableMapOf<UUID, CivRoadUpkeepNetwork>()
    private val cursors = mutableMapOf<UUID, Int>()
    // Surface discovery must not skip a column that a builder has not selected.
    private val surfaceCursors = mutableMapOf<UUID, Int>()
    private class MissingSurface(val target: CivRoadUpkeep, val at: Int, var pending: Boolean = true) {
        var scannedOrdinary = false
        var priorityProbeTick: Int? = null
        fun fresh(tick: Int): Boolean = tick.toLong() - at in 0L until MISSING_SURFACE_TICKS
    }
    private val missingSurfaces = mutableMapOf<UUID, MissingSurface>()
    private data class Selection(val work: CivWorldWork, val rejectedStandings: Set<CivPosition> = emptySet(),
        val temporaryUntil: Map<CivPosition, Int> = emptyMap(), val retryAt: Int? = null, val carriedOnly: Boolean = false,
        val deferredProbe: Boolean = false, val waitingMaterialsSince: Long? = null) {
        fun withoutExpiredOccupancy(now: Int): Selection {
            if (temporaryUntil.isEmpty()) return this
            val expired = temporaryUntil.filterValues { now >= it }.keys
            if (expired.isEmpty()) return this
            return copy(rejectedStandings = rejectedStandings - expired,
                temporaryUntil = temporaryUntil - expired, retryAt = null)
        }
    }
    private val selected = mutableMapOf<UUID, Selection>()
    private data class BuilderClaim(val owner: UUID, val network: CivRoadUpkeepNetwork, val workerId: UUID,
        val cycle: Long, val priorAssignment: UUID?, val hutId: UUID, val target: CivRoadUpkeep,
        val preparedFinishAt: Int? = null, val crossingCost: Long? = null)
    private val builderClaims = mutableMapOf<UUID, BuilderClaim>()
    private val preparedFinishes = mutableMapOf<UUID, BuilderClaim>()
    private val staffingProbeAt = mutableMapOf<UUID, Int>()
    private val gradeChecks = mutableMapOf<UUID, ArrayDeque<CivRoadUpkeep>>()
    private val developmentWaiting = mutableSetOf<UUID>()
    private data class PlotWait(val id: UUID, val owner: UUID, val worldId: UUID, val revision: Long, val since: Long)
    private val plotWaits = mutableMapOf<UUID, PlotWait>()
    private val planningBuilders = mutableMapOf<UUID, UUID>()
    private data class GradeNetworkWait(val token: Long, val beforeGeneration: Long?, val buildings: List<CivBuilding>,
        val overrides: Map<String, CivRoadRouteOverride>?)
    private val awaitingGradeNetwork = mutableMapOf<UUID, GradeNetworkWait>()
    private val networkGenerations = mutableMapOf<UUID, Long>()
    private var generation = 0L
    private var budgetTick = Int.MIN_VALUE
    private var remaining = 0
    private val waiting = linkedMapOf<UUID, Int>()

    /** Read existing owner state without probing terrain, validating claims or advancing a cursor. */
    internal fun debug(cityId: UUID?, workerId: UUID?, cities: Collection<Settlement>): Map<String, Any?> {
        check(Bukkit.isPrimaryThread())
        fun point(p: CivPosition) = "${p.x},${p.y},${p.z}"
        fun <T> sample(values: Collection<T>, describe: (T) -> Any?): Map<String, Any?> = mapOf(
            "total" to values.size, "truncated" to (values.size > 8), "entries" to values.take(8).map(describe))
        val cityIds = (cities.mapTo(linkedSetOf()) { it.id } + networks.keys + cursors.keys + surfaceCursors.keys + gradeChecks.keys + developmentWaiting +
            awaitingGradeNetwork.keys + builderClaims.keys + preparedFinishes.keys +
            selected.values.mapNotNull { it.work.upkeep?.cityId }).filter { cityId == null || it == cityId }
        return sample(cityIds) { id ->
            val network = networks[id]
            val city = cities.firstOrNull { it.id == id }
            val hallTargets = network?.targets.orEmpty().withIndex().filter { it.value.hall != null }
            val selections = selected.entries.filter { (worker, selection) ->
                selection.work.upkeep?.cityId == id && (workerId == null || worker == workerId)
            }
            val claim = builderClaims[id]?.takeIf { workerId == null || it.workerId == workerId }
            val finish = preparedFinishes[id]?.takeIf { workerId == null || it.workerId == workerId }
            mapOf("city" to id.toString(), "network_present" to (network != null), "targets" to (network?.targets?.size ?: 0),
                "network_current" to city?.let { current -> network?.let { mapOf(
                    "world" to (it.worldId == current.worldId), "buildings" to (it.buildings == current.buildings),
                    "route_overrides" to (it.routeOverrides == current.roadRouteOverrides)) } },
                "hall_targets" to hallTargets.size,
                "hall_banks" to sample(hallTargets.filter { it.value.after == CivsEntrancePath.GRASS }) { (index, target) ->
                    mapOf("index" to index, "floor" to point(target.floor), "plan" to target.planId.toString()) },
                "generation" to networkGenerations[id], "work_cursor" to cursors[id], "surface_cursor" to surfaceCursors[id],
                "development_waiting" to (id in developmentWaiting), "grade_pending" to (gradeChecks[id]?.size ?: 0),
                "waiting_plot" to plotWaits[id]?.id?.toString(), "plot_wait_since" to plotWaits[id]?.since,
                "planning_builder" to planningBuilders[id]?.toString(),
                "awaiting_grade" to (id in awaitingGradeNetwork),
                "selected" to sample(selections) { (worker, selection) -> mapOf(
                    "worker" to worker.toString(), "floor" to selection.work.upkeep?.floor?.let(::point),
                    "rejected_standings" to selection.rejectedStandings.size, "carried_only" to selection.carriedOnly,
                    "deferred_probe" to selection.deferredProbe,
                    "waiting_materials_since" to selection.waitingMaterialsSince?.takeIf { id in developmentWaiting },
                    "cobblestone_required" to (selection.work.inputs["COBBLESTONE"] ?: 0L),
                    "cobblestone_carried" to city?.workers?.firstOrNull { it.id == worker }?.let {
                        CivsEquipment.usableCount(it, "COBBLESTONE")
                    },
                    "waiting_order" to selection.work.upkeep?.waitingBatch?.orderId?.toString(),
                    "waiting_batch" to selection.work.upkeep?.waitingBatch?.batch) },
                "builder_claim" to claim?.let { mapOf("worker" to it.workerId.toString(), "floor" to point(it.target.floor)) },
                "prepared_finish" to finish?.let { mapOf("worker" to it.workerId.toString(), "floor" to point(it.target.floor)) })
        }
    }

    /** No new survey, inventory lookup or worker admission while diagnosing a wait. */
    internal fun stallDebug(city: Settlement, at: Long): Map<String, Any?> {
        val id = city.id
        val network = networks[id]
        var jobs = 0
        var cost = 0L
        var carried = 0L
        var since: Long? = null
        for (worker in city.workers) {
            val item = selected[worker.id]?.takeIf { it.work.upkeep?.cityId == id } ?: continue
            jobs++
            cost += item.work.inputs["COBBLESTONE"] ?: 0L
            carried += CivsEquipment.usableCount(worker, "COBBLESTONE")
            item.waitingMaterialsSince?.let { since = minOf(since ?: it, it) }
        }
        return mapOf("network_present" to (network != null), "network_current" to network?.matches(city),
            "refused_grades" to network?.refusedGrades,
            "targets" to network?.targets?.size, "grade_pending" to (gradeChecks[id]?.size ?: 0),
            "awaiting_grade" to (id in awaitingGradeNetwork), "development_waiting" to (id in developmentWaiting),
            "selected" to jobs, "cobblestone_required" to cost, "cobblestone_carried" to carried,
            "material_wait_ms" to since?.takeIf { id in developmentWaiting }?.let { (at - it).coerceAtLeast(0) },
            "plot_wait_ms" to plotWaits[id]?.let { (at - it.since).coerceAtLeast(0) })
    }

    /** Fixed citizen iteration cannot let one healthy town consume every native probe forever. */
    private fun budget(workerId: UUID, width: Int = 1): Boolean {
        val tick = currentTick()
        if (budgetTick != tick) { budgetTick = tick; remaining = SCAN_COLUMNS }
        waiting.entries.removeIf { (_, seen) -> tick < seen || tick.toLong() - seen > 40L }
        waiting[workerId] = tick
        if (remaining < width || waiting.keys.first() != workerId) return false
        remaining -= width
        waiting.remove(workerId)
        waiting[workerId] = tick
        return true
    }

    fun publish(city: Settlement, prepared: CivRoadUpkeepNetwork) {
        require(prepared.matches(city))
        val previous = networks.put(city.id, prepared)
        if (previous !== prepared) {
            missingSurfaces.remove(city.id)
            prepared.observedGrade = null
        }
        if (previous == null || !previous.matches(city) || previous.targets != prepared.targets) {
            releaseBuilder(city.id)
            preparedFinishes.remove(city.id)
            cursors.remove(city.id)
            surfaceCursors.remove(city.id)
            city.workers.forEach { selected.remove(it.id) }
            gradeChecks[city.id] = ArrayDeque(gradeTargets(city, prepared))
            networkGenerations[city.id] = ++generation
            // Report the detached schedule once per change. A candidate still needs a native capture and payment.
            if (prepared.turnRepairs.isNotEmpty() || prepared.restoredColumns > 0) {
                CivsDiagnostics.event("road_grade_schedule", "city" to city.id,
                    "turn_columns" to prepared.turnRepairs.size, "restored_columns" to prepared.restoredColumns,
                    "priority_jobs" to prepared.gradePrefix, "jobs" to prepared.jobs.size)
            }
        } else if (previous !== prepared) prepared.waitingPass = previous.waitingPass
        awaitingGradeNetwork[city.id]?.takeIf { it.buildings == prepared.buildings && it.overrides == prepared.routeOverrides }
            ?.let { awaitingGradeNetwork.remove(city.id) }
        prepared.deferredDescent?.takeIf { it != previous?.deferredDescent }?.let { deferred ->
            CivsDiagnostics.event("road_upkeep_targets_deferred", "city" to city.id, "reason" to "ordered-downhill-unavailable",
                "count" to deferred.count, "floor" to deferred.floor, "downhill" to deferred.downhill)
        }
    }

    private fun gradeTargets(city: Settlement, network: CivRoadUpkeepNetwork,
        pending: Collection<CivRoadUpkeep>? = null): MutableList<CivRoadUpkeep> {
        val lowered = retainedGradeFloors(city)
        return network.jobs.filterIndexedTo(arrayListOf()) { index, target ->
            // Rebuilding after a neighbouring payment must not re-open an inspected crossing.
            if (target.stairRow?.curb != null) pending == null || pending.any { it.floor == target.floor }
            else index < network.gradePrefix || target.verge == null &&
                (target.routeOverride != null || target.wallCleanup != null || target.floor in lowered)
        }
    }

    /** Only retired native progress can make an earlier uncapturable peak reachable from a new cut. */
    fun upkeepRetired(city: Settlement, upkeep: CivRoadUpkeep) {
        if (upkeep.waitingBatch != null) networks[city.id]?.waitingPass?.remaining?.removeAll { it.floor == upkeep.floor }
        selected.entries.removeIf { it.value.work.upkeep?.let { target -> target.cityId == city.id && target.floor == upkeep.floor } == true }
        builderClaims[city.id]?.takeIf { it.target.floor == CivsRoadVerge.nominal(upkeep).floor }?.let {
            selected.remove(it.workerId)
            releaseBuilder(city.id)
        }
        if (upkeep.verge != null || upkeep.stairRow?.curb != null) return
        if (upkeep.routeOverride != null) return // The first cut waits for its matching network publication.
        val network = networks[city.id]?.takeIf { it.matches(city) } ?: return
        network.observedGrade = null
        val grade = gradeTargets(city, network, gradeChecks[city.id].orEmpty())
        val completed = grade.indexOfFirst { it.routeOverride == null && it.floor == upkeep.floor }
        if (completed < 0) return
        // Resume at the next column. Revisit the prefix before any new cut in case the
        // previous payment opened a stance. Only this local queue is rotated.
        if (completed < network.restoredColumns)
            java.util.Collections.rotate(grade.subList(0, network.restoredColumns), -completed - 1)
        // Retry grades first, then pending cleanup before its already inspected prefix.
        val cleanup = grade.filter { it.wallCleanup != null }
        val currentCleanup = cleanup.associateBy { it.floor }
        val pendingCleanup = gradeChecks[city.id].orEmpty().filter { target ->
            target.wallCleanup != null && currentCleanup[target.floor] == target
        }
        val orderedCleanup = (pendingCleanup + cleanup).distinctBy { it.floor }
        gradeChecks[city.id] = ArrayDeque(grade.filter { it.wallCleanup == null } + orderedCleanup)
    }

    /** A passing resident can point out a floor. Discovery and payment still belong to ordinary upkeep. */
    fun reportMissingSurface(city: Settlement, floor: CivPosition) {
        if (!eligible(city)) return
        val tick = currentTick()
        if (missingSurfaces[city.id]?.fresh(tick) == true) return
        val network = networks[city.id]?.takeIf { it.matches(city) } ?: return
        val target = network.reportedSurfaces[floor]?.takeIf { it.owner == city.owner } ?: return
        missingSurfaces[city.id] = MissingSurface(target, tick)
    }

    private fun currentMissingSurface(city: Settlement): MissingSurface? = missingSurfaces[city.id]
        ?.takeIf { it.target.owner == city.owner && it.fresh(currentTick()) }

    fun plan(city: Settlement, worker: CivWorker): CivWorldWork? = plan(city, worker, refreshOnly = false)

    private fun canPayCrossing(city: Settlement, worker: CivWorker, cost: Long): Boolean =
        CivsEquipment.usableCount(worker, "COBBLESTONE") >= cost || paymentPossible(city, cost) != false

    private fun plan(city: Settlement, worker: CivWorker, refreshOnly: Boolean): CivWorldWork? {
        // An optional crossing must not retain the builder ahead of affordable one-column repairs.
        fun priceWork(work: CivWorldWork): CivWorldWork? {
            val bill = inputs(city, work)
            if (work.upkeep?.stairRow?.curb != null && work.upkeep.waitingBatch == null &&
                !canPayCrossing(city, worker, bill.getValue("COBBLESTONE"))) return null
            return work.copy(inputs = bill)
        }
        val claim = currentClaim(city)?.takeIf { it.workerId == worker.id }
        val waitingWork = selected[worker.id]?.work?.takeIf { waitingInputsReady(city, worker) }
        if ((!eligible(city) && waitingWork == null) || worker.assignment?.let(city::building)?.let {
                it.type == BuildingType.BUILDER_HUT && it.phase == BuildingPhase.ACTIVE
            } != true || CivsResidents.isChild(worker) || worker.cargo != null ||
            CivsAutonomy.legacyStock(city) && !funded(city)) {
            selected.remove(worker.id)
            if (claim != null && worker.assignment == claim.hutId) releaseBuilder(city.id)
            // Waiting builders read their plan before the same pulse's background inspection gets its turn.
            if (city.construction?.phase != ConstructionPhase.WAITING_MATERIALS) waiting.remove(worker.id)
            return null
        }
        val network = networks[city.id]?.takeIf { it.matches(city) } ?: return null
        selected[worker.id]?.let { saved ->
            val selection = saved.withoutExpiredOccupancy(currentTick())
            if (selection !== saved) selected[worker.id] = selection
            val work = selection.work
            val current = work.upkeep?.queueAllows(city) != false && (work === waitingWork || work.upkeep?.waitingBatch == null && eligible(city) &&
                work.cycle == worker.completedCycles && work.buildingId == worker.assignment && work.inputs == inputs(city, work) &&
                (!selection.carriedOnly || city.constructionQueue.isNullOrEmpty() && CivsEquipment.inputsReady(worker, work.inputs, emptyMap())))
            if (current && selection.retryAt?.let { currentTick() < it } == true) return null
            if (current && !budget(worker.id, if (work.upkeep?.stairRow != null) 3 else 1)) {
                if (!selection.deferredProbe) selected[worker.id] = selection.copy(deferredProbe = true)
                return work.takeIf { it.standing !in selection.rejectedStandings }
            }
            if (current) {
                val pass = network.waitingPass
                val refreshed = (if (work === waitingWork && pass != null)
                    world.captureWaitingRoadRepair(city, worker, requireNotNull(work.upkeep), registerSurface, selection.rejectedStandings,
                        pass.site) { pass.remaining.removeAll { it.floor == work.upkeep.floor } }
                else if (selection.rejectedStandings.isEmpty())
                    world.captureRoadUpkeep(city, worker, requireNotNull(work.upkeep), registerSurface)
                else world.captureRoadUpkeepAvoiding(city, worker, requireNotNull(work.upkeep), registerSurface,
                    selection.rejectedStandings))
                    ?.takeIf { claim?.preparedFinishAt == null || it.isPreparedFinish() }
                    ?.let(::priceWork)
                    ?.takeIf { next ->
                        val batch = next.upkeep?.waitingBatch
                        if (batch == null) !selection.carriedOnly || CivsEquipment.inputsReady(worker, next.inputs, emptyMap())
                        else pass != null && batch.admits(pass.crew(city), worker, next) && pass.site.outside(next)
                    }
                if (refreshed != null) {
                    val sameChanges = refreshed.changes == work.changes
                    val retained = if (sameChanges && work.standing !in selection.rejectedStandings) work else refreshed
                    selected[worker.id] = selection.copy(work = retained,
                        waitingMaterialsSince = if (sameChanges) selection.waitingMaterialsSince else null,
                        rejectedStandings = if (sameChanges) selection.rejectedStandings else emptySet(),
                        temporaryUntil = if (sameChanges) selection.temporaryUntil else emptyMap(), retryAt = null, deferredProbe = false)
                    return retained
                }
                if (selection.temporaryUntil.isNotEmpty()) {
                    // Keep the same native job and bill while a person occupies its last
                    // usable stance; no new capture is due before the earliest exclusion expires.
                    selected[worker.id] = selection.copy(retryAt = selection.temporaryUntil.values.minOrNull(), deferredProbe = false)
                    return null
                }
                gradeChecks[city.id]?.removeAll { it.floor == work.upkeep?.floor }
                if (selection.rejectedStandings.isNotEmpty() || claim != null) {
                    invalidate(worker.id)
                    return null
                }
            }
            selected.remove(worker.id)
        }
        if (refreshOnly || !eligible(city)) return null
        if (claim != null) {
            if (!budget(worker.id, if (claim.target.stairRow != null) 3 else 1)) return null
            val work = world.captureRoadUpkeep(city, worker, claim.target, registerSurface)
                ?.takeIf { claim.preparedFinishAt == null || it.isPreparedFinish() }
                ?.let(::priceWork)
            if (work == null) releaseBuilder(city.id) else selected[worker.id] = Selection(work)
            return work
        }
        // A selected repair or a claimed handoff above finishes normally. Leave the next turn to the plot.
        if (plotDue(city) || !staffingProbeDue(city.id)) return null
        if (network.jobs.isEmpty()) return null
        val report = currentMissingSurface(city)
        repeat(minOf(SCAN_COLUMNS, network.jobs.size)) {
            if (!budget(worker.id, if (network.stairRows != null) 3 else 1)) return null
            val grade = gradeChecks[city.id]?.removeFirstOrNull()
            if (grade == null && (city.id in developmentWaiting || city.constructionQueue.orEmpty().isNotEmpty())) return null
            val target = nextTarget(city.id, network.jobs, grade, report)
            if (network.stairRows != null && target.stairRow == null) remaining += 2
            val work = world.captureRoadUpkeep(city, worker, target, registerSurface)?.let(::priceWork)
            if (grade != null && work != null && grade.stairRow?.curb == null) gradeChecks.getValue(city.id).addLast(grade)
            if (work == null) return@repeat
            selected[worker.id] = Selection(work)
            return work
        }
        return null
    }

    /** Observe surfaces after resident work. Development may admit one observed column for a free builder. */
    fun backfillSurfaces(city: Settlement, canReassign: (UUID) -> Boolean = { true }) {
        val retainedClaim = currentClaim(city)
        if (city.autonomy?.paused != false || city.pendingDeletion != null) return
        val network = networks[city.id]?.takeIf { it.matches(city) && it.jobs.isNotEmpty() } ?: return
        val acceptedSite = if (city.construction?.phase == ConstructionPhase.WAITING_MATERIALS && network.waitingRepairs.isNotEmpty())
            waitingSite(city) else null
        // The ordinary surface pass below can still use any inspection budget the paid repair leaves.
        acceptedSite?.let { site ->
            val pass = network.waitingPass?.takeIf { it.site === site } ?: CivRoadWaitingPass(site, network.waitingRepairs)
                .also { network.waitingPass = it }
            if (pass.remaining.isEmpty()) return@let
            val crew = pass.crew(city) ?: return@let
            val previous = pass.workerId?.let { id -> city.workers.firstOrNull { it.id == id } }
            if (previous != null && waitingInputsReady(city, previous)) return@let
            val id = crew.available(canReassign) ?: return@let
            val spare = city.workers.first { it.id == id }
            repeat(minOf(SCAN_COLUMNS, pass.remaining.size)) {
                if (!budget(spare.id, if (pass.remaining.first().stairRow != null) 3 else 1)) return@let
                val target = pass.remaining.removeFirst()
                if (!site.outside(target.floor)) return@repeat
                var healthy = false
                val work = world.captureWaitingRoadRepair(city, spare, target.copy(waitingBatch = crew.batch),
                    registerSurface, emptySet(), site) { healthy = true }
                if (!healthy) pass.remaining.addLast(target)
                if (work == null || !site.outside(work)) return@repeat
                val priced = work.copy(inputs = inputs(city, work))
                if (crew.batch.admits(crew, spare, priced)) {
                    previous?.takeIf { it.id != spare.id }?.let { selected.remove(it.id) }
                    selected[spare.id] = Selection(priced, carriedOnly = true)
                    pass.workerId = spare.id
                    return@let
                }
            }
        }
        // A builder visiting less often than once per 40 ticks can otherwise lose every queue
        // turn. Complete only a denied check, for its actual owner, even when a plot is due.
        // Preserve the shared probe limit and never choose a new job on the builder's behalf.
        if (selected.isNotEmpty()) for (worker in city.workers) {
            val choice = selected[worker.id] ?: continue
            if (!choice.deferredProbe || choice.work.upkeep?.waitingBatch != null) continue
            plan(city, worker, refreshOnly = true)
            if (selected[worker.id]?.deferredProbe != true) waiting.remove(worker.id)
        }
        if (plotDue(city)) return
        val assigned = city.workers.firstOrNull { worker ->
            !CivsResidents.isChild(worker) && worker.cargo == null && worker.assignment?.let(city::building)?.let {
                it.type == BuildingType.BUILDER_HUT && it.phase == BuildingPhase.ACTIVE
            } == true
        }
        val prospective = if (assigned == null) {
            if (retainedClaim != null || !eligible(city) || city.constructionQueue.orEmpty().isNotEmpty() ||
                CivsAutonomy.legacyStock(city) && !funded(city) ||
                paymentPossible(city, 1) == false || !staffingProbeDue(city.id)) return
            CivsAutonomy.criticalAssignment(city, upkeepBuilderNeeded = true, canReassign = canReassign)?.takeIf { (_, hut) ->
                city.building(hut)?.let { it.type == BuildingType.BUILDER_HUT && it.phase == BuildingPhase.ACTIVE } == true
            } ?: return
        } else null
        val pending = gradeChecks[city.id]?.firstOrNull()
        if (assigned != null && pending != null) {
            val selection = selected[assigned.id]
            val work = selection?.work
            if (work != null && work.cycle == assigned.completedCycles && work.buildingId == assigned.assignment) {
                if (!selection.deferredProbe) waiting.remove(assigned.id)
                return
            }
            val seen = network.observedGrade
            if (seen?.first === pending && !probeDue(seen.second)) return
        }
        val finishBuilder = assigned?.takeIf {
            retainedClaim == null && it.id !in selected && city.id !in developmentWaiting &&
                city.inventory?.mode == CivStorageMode.PHYSICAL && eligible(city) && city.constructionQueue.orEmpty().isEmpty() &&
                CivsEquipment.usableCount(it, "COBBLESTONE") > 0 &&
                preparedFinishes[city.id]?.preparedFinishAt?.let(::freshPreparedFinish) != true
        }
        val opportunity = planningBuilders[city.id]?.takeIf { eligible(city) && city.constructionQueue.isNullOrEmpty() }
        val spare = opportunity?.let { id -> city.workers.firstOrNull { it.id == id && spareBuilder(city, it, canReassign) } }
        if (assigned != null && finishBuilder == null && registerSurface == null && gradeChecks[city.id].isNullOrEmpty()) return
        val worker = spare ?: assigned ?: city.workers.first { it.id == requireNotNull(prospective).first }
            .copy(assignment = requireNotNull(prospective).second)
        val report = if (prospective != null) currentMissingSurface(city) else null
        repeat(minOf(SCAN_COLUMNS, network.jobs.size)) {
            if (!budget(worker.id, if (network.stairRows != null) 3 else 1)) return
            if (prospective != null) staffingProbeAt[city.id] = currentTick()
            val grade = gradeChecks[city.id]?.removeFirstOrNull()
            val target = nextTarget(city.id, network.jobs, grade, report, surfaceCursors)
            if (network.stairRows != null && target.stairRow == null) remaining += 2
            // A proposed cut already had its grade probe. It cannot be a spare job or a prepared
            // finish. Once paid, its actual stairs are ordinary surfaces on the new network.
            if (grade == null && prospective == null && target.routeOverride != null) return@repeat
            val captured = world.captureRoadUpkeep(city, worker, target, registerSurface)
            // The ordinary cursor can revisit the same crossing while scouting for an unstaffed hut.
            val crossingCost = if (captured != null && target.stairRow?.curb != null && (grade != null || prospective != null))
                inputs(city, captured).getValue("COBBLESTONE") else null
            if (crossingCost != null && !canPayCrossing(city, worker, crossingCost)) return@repeat
            if (grade != null && captured != null) {
                // Leave the first live candidate at the front for plan(), without selecting or billing it.
                gradeChecks.getValue(city.id).addFirst(grade)
                if (assigned != null) {
                    network.observedGrade = grade to currentTick()
                    waiting.remove(worker.id) // Do not hold the next town behind an idle observer.
                }
            }
            if (spare != null && grade == null && captured != null && target.routeOverride == null &&
                target.junction == null && target.wallCleanup == null) {
                val work = captured.copy(inputs = inputs(city, captured))
                if (CivsEquipment.inputsReady(spare, work.inputs, emptyMap()) &&
                    city.workers.any { it.id != spare.id && spareBuilder(city, it, canReassign) }) {
                    selected[spare.id] = Selection(work, carriedOnly = true)
                    planningBuilders.remove(city.id)
                    return
                }
            }
            if (prospective != null && captured != null) {
                val original = city.workers.first { it.id == worker.id }
                builderClaims[city.id] = BuilderClaim(city.owner, network, worker.id, worker.completedCycles,
                    original.assignment, prospective.second, target.detached(), crossingCost = crossingCost)
                return
            }
            if (finishBuilder != null && captured?.isPreparedFinish() == true &&
                (target.stairRow == null || CivsEquipment.inputsReady(finishBuilder, inputs(city, captured), emptyMap()))) {
                val hut = requireNotNull(finishBuilder.assignment)
                preparedFinishes[city.id] = BuilderClaim(city.owner, network, finishBuilder.id, finishBuilder.completedCycles,
                    hut, hut, target.detached(), currentTick())
                return
            }
            if (grade != null && captured != null) return
        }
    }

    private fun CivWorldWork.isPreparedFinish(): Boolean {
        val target = upkeep ?: return false
        return target.routeOverride == null && target.junction == null &&
            (target.preparedCap || target.route?.contains(target.floor.copy(y = target.floor.y + 1)) == true) &&
            changes.any { it.position.y == target.floor.y && it.before == "minecraft:coarse_dirt" }
    }

    private fun freshPreparedFinish(at: Int): Boolean {
        val age = currentTick().toLong() - at
        return age in 0 until PREPARED_FINISH_TICKS
    }

    private fun staffingProbeDue(cityId: UUID): Boolean = probeDue(staffingProbeAt[cityId])

    private fun probeDue(previous: Int?): Boolean = previous?.let { before ->
        val tick = currentTick()
        tick < before || tick.toLong() - before >= 100L
    } ?: true

    private fun releaseBuilder(cityId: UUID) {
        builderClaims.remove(cityId)?.let { staffingProbeAt[cityId] = currentTick() }
    }

    // A scout can lose funding before assignment. Once selected, the latest capture sets the bill.
    private fun canFundClaim(city: Settlement, worker: CivWorker, claim: BuilderClaim): Boolean =
        if (claim.crossingCost != null && worker.id !in selected) canPayCrossing(city, worker, claim.crossingCost)
        else paymentPossible(city, price(worker.id)) != false

    private fun currentClaim(city: Settlement): BuilderClaim? {
        val claim = builderClaims[city.id] ?: return null
        val worker = city.workers.firstOrNull { it.id == claim.workerId }
        val network = networks[city.id]
        if (!eligible(city) || city.constructionQueue.orEmpty().isNotEmpty() || city.owner != claim.owner ||
            CivsAutonomy.legacyStock(city) && !funded(city) ||
            network == null || network != claim.network || !network.matches(city) ||
            worker == null || worker.completedCycles != claim.cycle ||
            claim.preparedFinishAt?.let { !freshPreparedFinish(it) || CivsEquipment.usableCount(worker, "COBBLESTONE") < 1 } == true ||
            worker.assignment !in listOf(claim.priorAssignment, claim.hutId) || CivsResidents.isChild(worker) ||
            worker.cargo != null || worker.pendingStock != null || worker.hasCollectedItems == true ||
            worker.assignment?.toString() in city.forestryJobs.orEmpty() || !canFundClaim(city, worker, claim) ||
            runCatching { claim.target.validated(city) }.isFailure) {
            selected.remove(claim.workerId)
            releaseBuilder(city.id)
            return null
        }
        return claim
    }

    /** A native observation requests only an ordinary role save, never supplies or executable work. */
    fun maintenanceAssignment(city: Settlement, canReassign: (UUID) -> Boolean): Pair<UUID, UUID>? {
        val claim = currentClaim(city) ?: return null
        if (city.workers.first { it.id == claim.workerId }.assignment == claim.hutId) return null
        val pair = CivsAutonomy.criticalAssignment(city, upkeepBuilderNeeded = true, canReassign = canReassign)
        if (pair != (claim.workerId to claim.hutId)) { releaseBuilder(city.id); return null }
        return pair
    }

    /** Protect only the observed handoff or selected column from ordinary vacancy recovery. */
    fun holdsAssignment(city: Settlement, workerId: UUID): Boolean {
        if (currentClaim(city)?.workerId == workerId) return true
        val work = selected[workerId]?.work ?: return false
        val worker = city.workers.firstOrNull { it.id == workerId }
        val valid = worker != null && (eligible(city) || waitingInputsReady(city, worker)) && worker.completedCycles == work.cycle && worker.assignment == work.buildingId &&
            worker.cargo == null && !CivsResidents.isChild(worker) && paymentPossible(city, price(workerId)) != false &&
            runCatching { requireNotNull(work.upkeep).validated(city) }.isSuccess
        if (!valid) invalidate(workerId)
        return valid
    }

    private fun nextTarget(cityId: UUID, targets: List<CivRoadUpkeep>, grade: CivRoadUpkeep?, report: MissingSurface?,
        positions: MutableMap<UUID, Int> = cursors): CivRoadUpkeep {
        if (grade != null) {
            if (grade.floor == report?.target?.floor) report.pending = false
            return grade
        }
        var cursor = Math.floorMod(positions[cityId] ?: 0, targets.size)
        if (report != null) {
            // Towns can share the budget one probe at a time. Remember the ordinary probe across calls.
            if (report.pending && report.scannedOrdinary && targets[cursor] !== report.target) {
                report.pending = false
                report.priorityProbeTick = budgetTick
                return report.target
            }
            if (targets[cursor] === report.target && report.priorityProbeTick == budgetTick)
                cursor = (cursor + 1) % targets.size
            report.scannedOrdinary = true
            if (targets[cursor].floor == report.target.floor) report.pending = false
        }
        positions[cityId] = (cursor + 1) % targets.size
        return targets[cursor]
    }

    private fun waitingSite(city: Settlement): CivConstructionSite? = city.construction?.let { order ->
        constructionSite(city.id, order.id)?.takeIf { it.orderId == order.id && it.building == order.plannedBuilding }
    }

    fun waitingInputsReady(city: Settlement, worker: CivWorker): Boolean {
        val work = selected[worker.id]?.work ?: return false
        val batch = work.upkeep?.waitingBatch ?: return false
        val pass = networks[city.id]?.waitingPass ?: return false
        return pass.workerId == worker.id && pass.site === waitingSite(city) && batch.admits(pass.crew(city), worker, work)
    }

    /** An ordinary order may yield once to a prepared surface, besides admitted work and grade checks. */
    fun admitDevelopment(city: Settlement): Boolean = admitDevelopment(city, null)

    fun admitDevelopment(city: Settlement, prioritySite: UUID?, reservedPlot: UUID? = null): Boolean {
        planningBuilders.remove(city.id)
        return admit(city, prioritySite = prioritySite, requestedPlot = reservedPlot)
    }

    private fun beforeSite(city: Settlement) =
        eligible(city) && city.inventory?.mode == CivStorageMode.PHYSICAL && city.constructionQueue.isNullOrEmpty() &&
            city.deferredConstruction.isNullOrEmpty() && city.pendingControls.isNullOrEmpty()

    private fun unbuiltPlot(city: Settlement, id: UUID): Boolean =
        beforeSite(city) && city.building(id) == null &&
            city.autonomy?.plan?.plots?.any { it.building.id == id && it.building.level == 1 &&
                it.building.type in CivsAutonomy.plotTypes } == true

    private fun PlotWait.matches(city: Settlement) =
        owner == city.owner && worldId == city.worldId && revision == city.autonomy?.plan?.revision

    private fun plotDue(city: Settlement): Boolean {
        val wait = plotWaits[city.id] ?: return false
        return clock() - wait.since >= PLOT_WAIT_MILLIS && wait.matches(city) && unbuiltPlot(city, wait.id)
    }

    private fun price(worker: UUID): Long = selected[worker]?.work?.inputs?.get("COBBLESTONE") ?: 1L

    // Distant supplies (or an incomplete observation) can keep the request alive without
    // ever reaching this builder. Yield only development priority, never the job or its bill.
    private fun deliveryOverdue(city: Settlement, worker: CivWorker, choice: Selection, firstAttempt: Boolean): Boolean {
        val cost = choice.work.inputs["COBBLESTONE"] ?: return false
        val missing = cost - CivsEquipment.usableCount(worker, "COBBLESTONE")
        val since = choice.waitingMaterialsSince
        if (missing <= 0 || (planningBuildingStock(city, choice.work.buildingId)["COBBLESTONE"] ?: 0L) >= missing) {
            if (since != null) selected[worker.id] = choice.copy(waitingMaterialsSince = null)
            return false
        }
        if (!firstAttempt && since != null) return clock() - since >= PLOT_WAIT_MILLIS
        selected[worker.id] = choice.copy(waitingMaterialsSince = clock())
        return false
    }

    private fun admit(city: Settlement, requireGradePass: Boolean = true, prioritySite: UUID? = null,
        requestedPlot: UUID? = null, survey: Boolean = false): Boolean {
        val reservedPlot = requestedPlot?.takeIf { requireGradePass && unbuiltPlot(city, it) }
        if (!survey && reservedPlot == null) for (worker in city.workers) {
            val draft = selected[worker.id] ?: continue
            if (draft.carriedOnly && draft.work.upkeep?.waitingBatch == null) selected.remove(worker.id)
        }
        plotWaits[city.id]?.let { if (it.id != reservedPlot || !it.matches(city)) plotWaits.remove(city.id) }
        val firstAttempt = developmentWaiting.add(city.id)
        val finish = if (firstAttempt) preparedFinishes.remove(city.id) else null
        if (!eligible(city)) return true
        if (city.id in awaitingGradeNetwork) return false
        // A selected grade can also require bedding. One leftover stone must not hold up the quarry
        // that would supply the missing support. An incomplete observation never abandons a job.
        if (selected.isNotEmpty()) for (worker in city.workers) {
            if (selected[worker.id]?.work?.upkeep?.queueAllows(city) == false) {
                selected.remove(worker.id)
                continue
            }
            val cost = price(worker.id)
            if (cost > 1 && paymentPossible(city, cost) == false) invalidate(worker.id)
        }
        val claim = currentClaim(city)
        if (claim != null && claim.workerId !in selected) return false
        // A stale network cannot drain its grade queue. The reserved survey loads fresh retained
        // access, but its result must pass this gate again on the newly published layout.
        if (reservedPlot != null && networks[city.id]?.matches(city) != true) {
            plotWaits.remove(city.id)
            return survey
        }
        val builders = city.workers.filter { worker -> !CivsResidents.isChild(worker) && worker.cargo == null &&
            worker.assignment?.let(city::building)?.let { it.type == BuildingType.BUILDER_HUT && it.phase == BuildingPhase.ACTIVE } == true }
        if (builders.isEmpty() || CivsAutonomy.legacyStock(city) && !funded(city)) return true
        if (paymentPossible(city, 1) == false) {
            gradeChecks.remove(city.id)
            selected.entries.removeIf { it.value.work.upkeep?.cityId == city.id }
            return true
        }
        var admitted = false
        val mayWait = prioritySite == null && requestedPlot == reservedPlot && beforeSite(city)
        var canYield = mayWait
        for (worker in builders) {
            val choice = selected[worker.id] ?: continue
            if (worker.assignment != choice.work.buildingId || worker.completedCycles != choice.work.cycle) continue
            admitted = true
            if (mayWait && !deliveryOverdue(city, worker, choice, firstAttempt)) canYield = false
        }
        if (admitted || requireGradePass && !gradeChecks[city.id].isNullOrEmpty()) {
            // A queued SITE may already retry preflight alongside an unsealed repair.
            if (prioritySite != null && prioritySite in city.constructionQueue.orEmpty() &&
                city.building(prioritySite)?.phase == BuildingPhase.SITE && city.constructionOrder(prioritySite) == null) return true
            // A plan extension has no reservation yet. Only a selected, long-unfunded job
            // can yield here; the ordinary grade pass and outstanding receipts stay gated.
            if (reservedPlot == null) return admitted && canYield && networks[city.id]?.matches(city) == true
            plotWaits.getOrPut(city.id) {
                PlotWait(reservedPlot, city.owner, city.worldId, requireNotNull(city.autonomy?.plan).revision, clock())
            }
            return canYield && plotDue(city)
        }
        if (finish == null || city.inventory?.mode != CivStorageMode.PHYSICAL) return true
        builderClaims[city.id] = finish
        return currentClaim(city) == null
    }

    /** During a site search one spare builder may spend carried material on a column observed by the normal scan. */
    fun admitPlanning(city: Settlement, requireGradePass: Boolean = false, available: (UUID) -> Boolean): Boolean =
        admitPlanning(city, requireGradePass, null, available)

    fun admitPlanning(city: Settlement, requireGradePass: Boolean, reservedPlot: UUID?, available: (UUID) -> Boolean): Boolean {
        if (!admit(city, requireGradePass, requestedPlot = reservedPlot, survey = true)) return false
        if (plotDue(city)) return true
        if (city.inventory?.mode == CivStorageMode.PHYSICAL && eligible(city) && city.constructionQueue.isNullOrEmpty()) {
            val builders = city.workers.filter { spareBuilder(city, it, available) }
            if (builders.size >= 2) builders.firstOrNull { CivsEquipment.usableCount(it, "COBBLESTONE") > 0 }?.let {
                planningBuilders[city.id] = it.id
            }
        }
        return true
    }

    private fun spareBuilder(city: Settlement, worker: CivWorker, available: (UUID) -> Boolean) =
        worker.id !in selected && !CivsResidents.isChild(worker) && worker.cargo == null && worker.pendingStock == null &&
            worker.hasCollectedItems != true && worker.assignment?.let(city::building)?.let {
                it.type == BuildingType.BUILDER_HUT && it.phase == BuildingPhase.ACTIVE
            } == true && available(worker.id)

    fun developmentFinished(cityId: UUID) {
        plotWaits.remove(cityId)
        planningBuilders.remove(cityId)
        developmentWaiting.remove(cityId)
    }
    fun awaitGradeNetwork(city: Settlement): Long {
        val token = ++generation
        awaitingGradeNetwork[city.id] = GradeNetworkWait(token, networkGenerations[city.id], city.buildings.toList(),
            city.roadRouteOverrides?.toMap())
        return token
    }
    /** A stale load may finish without publishing; it cannot clear a newer wait or freshly observed work. */
    fun gradeNetworkCompleted(cityId: UUID, token: Long) {
        val wait = awaitingGradeNetwork[cityId]?.takeIf { it.token == token } ?: return
        awaitingGradeNetwork.remove(cityId)
        if (networkGenerations[cityId] == wait.beforeGeneration) {
            gradeChecks.remove(cityId)
            selected.entries.removeIf { it.value.work.upkeep?.cityId == cityId }
            releaseBuilder(cityId)
        }
    }

    /** A failed route keeps its admitted column; only this exact current placement can exclude a stance. */
    fun rejectStanding(city: Settlement, worker: CivWorker, work: CivWorldWork, temporary: Boolean = false): Boolean {
        val selection = selected[worker.id] ?: return false
        val upkeep = work.upkeep ?: return false
        val network = networks[city.id] ?: return false
        if (selection.work != work || work.standing in selection.rejectedStandings ||
            city.workers.none { it == worker } || !(eligible(city) || waitingInputsReady(city, worker)) || worker.id != work.workerId ||
            worker.assignment != work.buildingId || worker.completedCycles != work.cycle || worker.cargo != null ||
            CivsResidents.isChild(worker) || !network.matches(city) ||
            CivsRoadVerge.nominal(upkeep.copy(waitingBatch = null)) !in network.jobs ||
            runCatching { upkeep.validated(city); validateChanges(city, upkeep, work.changes) }.isFailure) return false
        selected[worker.id] = selection.copy(rejectedStandings = selection.rejectedStandings + work.standing,
            temporaryUntil = if (temporary) selection.temporaryUntil + (work.standing to (currentTick() + 100))
                else selection.temporaryUntil - work.standing, retryAt = null)
        return true
    }

    fun invalidate(workerId: UUID) {
        selected.remove(workerId)?.work?.upkeep?.let { failed ->
            gradeChecks[failed.cityId]?.removeAll { it.floor == failed.floor }
            staffingProbeAt[failed.cityId] = currentTick()
        }
        builderClaims.entries.firstOrNull { it.value.workerId == workerId }?.key?.let(::releaseBuilder)
        waiting.remove(workerId)
    }
    fun clear() {
        networks.clear(); cursors.clear(); surfaceCursors.clear(); selected.clear(); waiting.clear()
        missingSurfaces.clear()
        gradeChecks.clear(); developmentWaiting.clear(); plotWaits.clear(); planningBuilders.clear(); awaitingGradeNetwork.clear(); networkGenerations.clear()
        builderClaims.clear(); preparedFinishes.clear(); staffingProbeAt.clear()
    }

    fun selectedSupplyWork(workerId: UUID): CivWorldWork? = selected[workerId]?.takeUnless { it.carriedOnly }?.work

    /** Only an observed damaged column creates a request; healthy roads never reserve or receive supplies. */
    fun requirements(city: Settlement, worker: CivWorker): Map<String, Long>? = selectedSupplyWork(worker.id)?.takeIf { work ->
        eligible(city) && work.upkeep?.queueAllows(city) != false && city.inventory?.mode == CivStorageMode.PHYSICAL && work.cycle == worker.completedCycles &&
            work.buildingId == worker.assignment && work.inputs == inputs(city, work) && worker.cargo == null &&
            !CivsResidents.isChild(worker) && city.building(work.buildingId)?.let {
                it.type == BuildingType.BUILDER_HUT && it.phase == BuildingPhase.ACTIVE
            } == true
    }?.inputs

    fun requirements(city: Settlement): Map<UUID, Map<String, Long>> = if (!eligible(city) ||
        city.inventory?.mode != CivStorageMode.PHYSICAL) emptyMap() else city.workers.mapNotNull { worker ->
        requirements(city, worker)?.let { worker.id to it }
    }.toMap()

    companion object {
        private const val SCAN_COLUMNS = 8
        private const val MISSING_SURFACE_TICKS = 240L
        private const val PLOT_WAIT_MILLIS = 30_000L
        private const val PREPARED_FINISH_TICKS = 600L
        /** Finish the authenticated centre lane and both of its treads before touching
         * either shoulder. The two unchanged lanes can still carry traffic in the meantime. */
        private fun restoredLaneOrder(city: Settlement, targets: List<CivRoadUpkeep>): Map<CivPosition, Int> {
            val overrides = city.roadRouteOverrides ?: return emptyMap()
            val steps by lazy(LazyThreadSafetyMode.NONE) {
                targets.asSequence().filter { it.route != null && stair.matches(it.after) }.mapTo(hashSetOf()) { it.floor }
            }
            val order = hashMapOf<CivPosition, Int>()
            for (building in city.buildings) {
                val repair = overrides[building.id.toString()] ?: continue
                val proofs = repair.restored
                if (proofs == null) {
                    for (run in repair.runs()) if (CivsRoadLevelCut.span(repair, run) != null) {
                        val first = repair.route[run.first]
                        order.putIfAbsent(first.copy(y = first.y - 1), order.size)
                    }
                    continue
                }
                for (proof in proofs) {
                    if (proof.owner != building.id) continue
                    val first = proof.walk.first()
                    val dx = proof.walk[1].x - first.x
                    val dz = proof.walk[1].z - first.z
                    for (side in intArrayOf(0, -1, 1)) {
                        fun lane(p: CivPosition, end: Int = 0) {
                            val floor = CivPosition(p.x + side * dz + end * dx,
                                (if (end == 0) p.y else proof.oldFeet) - 1, p.z - side * dx + end * dz)
                            // A descent starts on the unchanged upper row. A raised flight
                            // already contains its treads, so leave adjacent flat landings alone.
                            if (end == 0 || p.y < proof.oldFeet && floor in steps) order.putIfAbsent(floor, order.size)
                        }
                        lane(first, -1)
                        for (p in proof.walk) lane(p)
                        lane(proof.walk.last(), 1)
                    }
                }
            }
            return order
        }

        private fun retainedGradeFloors(city: Settlement): Set<CivPosition> =
            city.roadRouteOverrides.orEmpty().values.flatMap { repair ->
                val before = CivsAutonomousTerraform.roadProfile(repair.originalRoute)
                val ribbon = hashSetOf<Long>()
                val flightIndices = hashSetOf<Int>()
                // Equal-height treads and landings still change material when a flight moves.
                // Finish that cross-section and its already planned grass banks with the grade.
                for (at in repair.changed()) for (index in (at - 1).coerceAtLeast(0)..(at + 1).coerceAtMost(repair.route.lastIndex)) {
                    flightIndices += index
                    val p = repair.route[index]
                    for (dx in -1..1) for (dz in -1..1) ribbon += civsTerrainKey(p.x + dx, p.z + dz)
                }
                CivsAutonomousTerraform.roadProfile(repair.route).filter { (key, floor) ->
                    key in ribbon || before[key]?.let { floor.y != it.y } == true
                }.values + CivsRoadTerraces.banks(repair.route, flightIndices).values
            }.toHashSet()
        /** The old column charge plus each newly placed support; clearance keeps its existing charge. */
        internal fun inputs(city: Settlement, work: CivWorldWork): Map<String, Long> =
            if (CivsAutonomy.legacyStock(city)) emptyMap()
            else if (work.upkeep?.raisedWalk() != null) mapOf("COBBLESTONE" to work.changes.size.toLong())
            else if (work.upkeep?.loweredWalk() != null)
                mapOf("COBBLESTONE" to work.changes.count { it.after != "minecraft:air" }.toLong())
            else mapOf("COBBLESTONE" to
                (if (work.upkeep?.stairRow == null) 1L else
                    work.changes.mapTo(hashSetOf()) { civsTerrainKey(it.position.x, it.position.z) }.size.toLong()) +
                    // On a descending flight a lower surface is not a second support.
                    if (work.upkeep?.stairRow?.levelCut == true) work.changes.count { it.after == "minecraft:cobblestone" }
                    else work.changes.count { it.position.y < requireNotNull(work.upkeep).floor.y })
        /** Only a complete observation can prove that this column cannot be funded. */
        internal fun paymentPossible(city: Settlement, snapshot: CivSupplySnapshot?, cost: Long = 1): Boolean? {
            if (CivsAutonomy.legacyStock(city)) return true
            // A single builder pays. Other workers can only contribute what logistics can withdraw.
            var remaining = cost
            var bestBag = 0
            for (worker in city.workers) {
                val building = worker.assignment?.let(city::building)
                if (building != null && worker.cargo == null && !CivsResidents.isChild(worker)) {
                    if (CivsRules.builderCanWork(city, building)) {
                        bestBag = maxOf(bestBag, CivsEquipment.usableCount(worker, "COBBLESTONE"))
                    } else {
                        remaining -= CivsLogistics.roadStoneSurplus(city, worker, building,
                            snapshot?.craftJobs?.get(worker.id)?.inputs.orEmpty())
                    }
                }
                val cargo = worker.cargo
                if (cargo != null && cargo.inventoryBacked && cargo.stockResource == null && cargo.material == "COBBLESTONE")
                    remaining -= cargo.amount
                if (remaining <= bestBag) return true
            }
            remaining -= bestBag
            if (snapshot != null) for (store in snapshot.stores.values) {
                remaining -= store.stock["COBBLESTONE"] ?: 0L
                if (remaining <= 0) return true
            }
            return if (CivsAutoSupplies.observed(city, snapshot)) false else null
        }
        internal const val MAX_CLEARANCE = 4
        private val directions = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
        private val stair = Regex("minecraft:(cobblestone|oak|spruce|dark_oak)_stairs\\[facing=(north|south|east|west),half=bottom," +
            "shape=(straight|inner_left|inner_right|outer_left|outer_right),waterlogged=false]")

        internal fun landing(data: String): Boolean = when (data) {
            "minecraft:oak_planks", "minecraft:spruce_planks", "minecraft:dark_oak_planks" -> true
            else -> false
        }

        internal fun surface(data: String): Boolean = data == "minecraft:cobblestone" || data == "minecraft:dirt_path" ||
            landing(data) || stair.matches(data)

        internal fun authoredStep(floor: CivPosition, data: String, profile: Map<Long, Int>, style: String): Boolean {
            if (!stair.matches(data) || !data.startsWith("minecraft:${CivsSettlementLayout.wood(style)}_stairs[")) return false
            val (dx, dz) = when (data.substringAfter("facing=").substringBefore(',')) {
                "east" -> -1 to 0; "west" -> 1 to 0; "south" -> 0 to -1; else -> 0 to 1
            }
            return profile[civsTerrainKey(floor.x + dx, floor.z + dz)] == floor.y - 1 &&
                directions.any { (x, z) -> (x to z) != (dx to dz) &&
                    profile[civsTerrainKey(floor.x + x, floor.z + z)]?.let { it in floor.y..floor.y + 1 } == true }
        }

        internal fun turnOverride(city: Settlement, source: CivBuilding, route: List<CivPosition>): CivRoadRouteOverride? {
            for (at in 1 until route.lastIndex) {
                if (route[at - 1].x == route[at + 1].x || route[at - 1].z == route[at + 1].z ||
                    route[at].y != route[at - 1].y + 1) continue
                val lowered = route.toMutableList()
                lowered[at] = lowered[at].copy(y = lowered[at].y - 1)
                if (lowered[at + 1].y > lowered[at].y + 1)
                    lowered[at + 1] = lowered[at + 1].copy(y = lowered[at + 1].y - 1)
                val repair = CivRoadRouteOverride(city.roadRouteOverrides?.get(source.id.toString())?.originalRoute ?: route.toList(), lowered.toList(),
                    city.roadRouteOverrides?.get(source.id.toString())?.gateDetours)
                if (runCatching { repair.validated(city, source) }.isSuccess) return repair
            }
            // A step immediately beside a low bend splits the two shoulders across different rows.
            // Keep the last approach to a side-fed door under the entrance layout's control.
            for (at in 1 until route.lastIndex - 1) {
                val towardCorner = if (route[at].y == route[at + 1].y + 1) 1 else -1
                val beyond = route.getOrNull(at + 2 * towardCorner) ?: continue
                if (route[at].y != route[at + towardCorner].y + 1 ||
                    route[at].x == beyond.x || route[at].z == beyond.z) continue
                val lowered = route.toMutableList()
                lowered[at] = lowered[at].copy(y = lowered[at].y - 1)
                val repair = CivRoadRouteOverride(city.roadRouteOverrides?.get(source.id.toString())?.originalRoute ?: route.toList(), lowered,
                    city.roadRouteOverrides?.get(source.id.toString())?.gateDetours)
                if (repair.bendStep(at..at) && runCatching { repair.validated(city, source) }.isSuccess) return repair
            }
            return null
        }

        internal fun humpOverride(city: Settlement, source: CivBuilding, route: List<CivPosition>): CivRoadRouteOverride? =
            humpOverrides(city, source, route).firstOrNull()

        private fun humpOverrides(city: Settlement, source: CivBuilding, route: List<CivPosition>): List<CivRoadRouteOverride> {
            if (route.size > CivsAutonomousTerraform.MAXIMUM_ROUTE_LENGTH) return emptyList()
            val original = city.roadRouteOverrides?.get(source.id.toString())?.originalRoute ?: route
            val repairs = mutableListOf<CivRoadRouteOverride>()
            var nextStart = 1
            for (at in 1 until route.lastIndex) {
                if (at < nextStart) continue
                val level = route[at - 1].y
                if (route[at].y != level + 1) continue
                val end = (at..minOf(route.lastIndex, at + 9)).firstOrNull { route[it].y <= level } ?: continue
                if (end == at || route[end].y != level) continue
                val lowered = route.mapIndexed { index, point -> if (index in at until end) point.copy(y = level) else point }
                val repair = CivRoadRouteOverride(original, lowered, city.roadRouteOverrides?.get(source.id.toString())?.gateDetours)
                if (repair.hump(at until end) && runCatching { repair.validated(city, source) }.isSuccess) {
                    repairs += repair
                    nextStart = end // Nested elevations are the same cut, not independent alternatives.
                }
            }
            return repairs
        }

        /** A long signed grass surface is deliberate grading. Count fills and cuts separately
         * so an unrelated dip cannot vote to remove a rise or hide a short entrance repair. */
        private fun flattensMeadow(capture: CivSharedRoadCapture?, before: List<CivPosition>,
            after: List<CivPosition>): Boolean {
            if (capture == null || before.size - 2 <= CivsAutonomousTerraform.SHORT_TERRAIN_RUN) return false
            var start = 1
            while (start < before.lastIndex) {
                val direction = after[start].y.compareTo(before[start].y)
                var end = start + 1
                while (end < before.lastIndex && after[end].y.compareTo(before[end].y) == direction) end++
                if (direction != 0 && end - start > CivsAutonomousTerraform.SHORT_TERRAIN_RUN) {
                    val grass = capture.grassFloors
                    var intact = 0
                    for (at in start until end) {
                        val point = before[at]
                        val floor = point.copy(y = point.y - 1)
                        if (floor !in grass) continue
                        val prev = before[at - 1]
                        val next = before[at + 1]
                        // At a bend neither adjacent tread counts as a verge, in either walk direction.
                        if (directions.any { (dx, dz) ->
                                val x = floor.x + dx
                                val z = floor.z + dz
                                (x != prev.x || z != prev.z) && (x != next.x || z != next.z) &&
                                    floor.copy(x = x, z = z) in grass
                            }) intact++
                    }
                    if (intact * 2 > end - start) return true
                }
                start = end
            }
            return false
        }

        private fun terraceOverrides(city: Settlement, source: CivBuilding, route: List<CivPosition>): List<CivRoadRouteOverride> {
            val previous = city.roadRouteOverrides?.get(source.id.toString())
            return CivsRoadTerraces.candidates(route).mapNotNull { candidate ->
                CivRoadRouteOverride(previous?.originalRoute ?: route, candidate, previous?.gateDetours)
                    .takeIf { runCatching { it.validated(city, source) }.isSuccess }
            }
        }

        /** At most the retained three-wide old road finish, at its exact old height. */
        internal fun ownedPavement(city: Settlement, upkeep: CivRoadUpkeep): Map<CivPosition, Set<String>> {
            val route = upkeep.route
            if (upkeep.routeOverride == null && upkeep.junction == null && route != null && upkeep.after == "minecraft:dirt_path" &&
                CivsEntrancePath.from(upkeep.source, route)?.oldTurn == upkeep.floor)
                return mapOf(upkeep.floor to setOf("minecraft:${CivsSettlementLayout.wood(city.style)}_planks"))
            upkeep.junction?.let { junction ->
                val final = junction.targets(city, after = true).associateBy { civsTerrainKey(it.floor.x, it.floor.z) }
                val original = junction.owners.map { owner -> owner.route to CivsAutonomousTerraform.roadProfile(owner.route) }
                return junction.targets(city, after = false).filter { before ->
                    final[civsTerrainKey(before.floor.x, before.floor.z)]?.let {
                        it.floor.y < before.floor.y || it.floor == before.floor && it.after != before.after
                    } == true
                }.associate { before ->
                    val levels = (before.neighbours + before.floor).associate { civsTerrainKey(it.x, it.z) to it.y }
                    before.floor to setOf(before.after, CivsSettlementLayout.pavement(before.floor, levels),
                        CivsSettlementLayout.pathPavement(before.floor, levels, city.style, legacyStairAtTurn = true)) +
                        original.filter { (_, profile) -> profile[civsTerrainKey(before.floor.x, before.floor.z)] == before.floor }
                            .flatMap { (route, profile) ->
                                val heights = profile.mapValues { it.value.y }
                                listOfNotNull(CivsSettlementLayout.pavement(before.floor, heights),
                                    if (before.floor in CivsSettlementLayout.turnFloors(route))
                                        CivsSettlementLayout.legacyLanding(before.floor, heights, city.style) else null,
                                    CivsSettlementLayout.pathPavement(before.floor, heights, city.style, legacyStairAtTurn = true),
                                    CivsSettlementLayout.pathPavement(before.floor, heights, city.style,
                                        atTurn = before.floor in CivsSettlementLayout.turnFloors(route),
                                        downhill = CivsSettlementLayout.routeDownhill(before.floor, route)))
                            }
                }
            }
            val repair = upkeep.routeOverride ?: city.roadRouteOverrides?.get(upkeep.source.id.toString()) ?: return emptyMap()
            val old = CivsAutonomousTerraform.roadProfile(repair.originalRoute)
            val final = CivsAutonomousTerraform.roadProfile(repair.route)
            val profile = old.mapValues { it.value.y }
            val turns = CivsSettlementLayout.turnFloors(repair.originalRoute)
            val repairs = if (upkeep.routeOverride != null) upkeep.overrides() else city.roadRouteOverrides.orEmpty()
            val shared = repairs.filter { (id, other) ->
                id == upkeep.source.id.toString() || repair.runs().any { run ->
                    val before = repair.originalRoute.subList(run.first - 1, run.last + 2)
                    val after = repair.route.subList(run.first - 1, run.last + 2)
                    val at = other.originalRoute.windowed(before.size).indexOfFirst { it == before || it == before.asReversed() }
                    at >= 0 && other.route.subList(at, at + before.size) ==
                        if (other.originalRoute[at] == before.first()) after else after.asReversed()
                }
            }
            val prior = city.buildings.mapNotNull { building -> shared[building.id.toString()]?.let { value ->
                upkeep.previousRouteOverrides?.get(building.id.toString())?.route ?: value.originalRoute
            } }
            // The accepted centreline owns its height before any overlapping shoulder, as in prepare().
            val priorProfile = linkedMapOf<Long, Int>()
            prior.forEach { route -> route.forEach { p -> priorProfile.putIfAbsent(civsTerrainKey(p.x, p.z), p.y - 1) } }
            prior.forEach { route -> CivsAutonomousTerraform.roadProfile(route).forEach { (key, p) -> priorProfile.putIfAbsent(key, p.y) } }
            val result = old.filter { (key, floor) -> final[key]?.y?.let { it != floor.y } == true }.values.associateWithTo(linkedMapOf()) { floor ->
                setOf(CivsSettlementLayout.pavement(floor, profile),
                    CivsSettlementLayout.pathPavement(floor, profile, city.style, legacyStairAtTurn = true),
                    CivsSettlementLayout.pathPavement(floor, profile, city.style,
                        atTurn = floor in turns,
                        downhill = CivsSettlementLayout.routeDownhill(floor, repair.originalRoute))) +
                    listOfNotNull(if (floor in turns) CivsSettlementLayout.legacyLanding(floor, profile, city.style) else null,
                        priorProfile[civsTerrainKey(floor.x, floor.z)]?.takeIf { it == floor.y }?.let {
                            CivsSettlementLayout.pathPavement(floor, priorProfile, city.style, atTurn = floor in turns)
                        })
            }
            repair.restored?.forEach { it.addPreviousPavement(city.style, result) }
            return result
        }

        /** Natural banks; paid pavement is admitted separately by exact original profile and finish. */
        private val naturalGround = setOf(
            "minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:rooted_dirt",
            "minecraft:podzol", "minecraft:mycelium", "minecraft:moss_block", "minecraft:clay", "minecraft:stone",
            "minecraft:deepslate", "minecraft:granite", "minecraft:diorite", "minecraft:andesite", "minecraft:tuff")

        internal fun clearanceGround(data: String): Boolean = data.substringBefore('[') in naturalGround

        internal fun covers(floor: CivPosition, lower: String, upper: String): List<CivPlanBlock>? =
            covers(floor, listOf(lower, upper))

        /** A bounded open cut; paired plants require both exact halves in this same receipt. */
        internal fun covers(floor: CivPosition, cells: List<String>, pavement: Map<CivPosition, Set<String>> = emptyMap()): List<CivPlanBlock>? {
            require(cells.size in 2..MAX_CLEARANCE)
            fun clear(y: Int, before: String) = CivPlanBlock(floor.copy(y = floor.y + y), before, "minecraft:air")
            val changes = mutableListOf<CivPlanBlock>()
            var index = 0
            while (index < cells.size) {
                val data = cells[index]
                if (air(data)) { index++; continue }
                val upper = when (data) {
                    "minecraft:tall_grass[half=lower]" -> "minecraft:tall_grass[half=upper]"
                    "minecraft:large_fern[half=lower]" -> "minecraft:large_fern[half=upper]"
                    else -> null
                }
                if (upper != null) {
                    if (cells.getOrNull(index + 1) != upper) return null
                    changes += clear(index + 1, data)
                    changes += clear(index + 2, cells[index + 1])
                    index += 2
                } else {
                    if (!clearanceGround(data) && data != "minecraft:short_grass" && data != "minecraft:fern" &&
                        data !in pavement[floor.copy(y = floor.y + index + 1)].orEmpty()) return null
                    changes += clear(index + 1, data)
                    index++
                }
            }
            return changes
        }

        internal fun validateChanges(city: Settlement, upkeep: CivRoadUpkeep, changes: List<CivPlanBlock>) {
            upkeep.stairRow?.let { it.validateChanges(city, upkeep, changes); return }
            require(changes.size in 1..CivsAutonomousTerraform.MAXIMUM_CHANGE + MAX_CLEARANCE &&
                changes.map { it.position }.distinct().size == changes.size)
            require(changes.all { it.before != it.after })
            if (upkeep.verge != null) { CivsRoadVerge.validateChanges(upkeep, changes); return }
            if (upkeep.requirePreparedCap) require(changes.singleOrNull()?.let { it.position == upkeep.floor &&
                it.before == "minecraft:coarse_dirt" && it.after == upkeep.after } == true)
            if (upkeep.forkPartner != null) {
                val cell = changes.single()
                require(cell.position == upkeep.floor && cell.after == upkeep.after &&
                    CivsRoadFork.landing(upkeep).replaceable(upkeep.floor, cell.before))
                return
            }
            if (CivsGateSharedApproaches.repair(city, upkeep) != null && upkeep.wallCleanup == null) {
                val floor = changes.firstOrNull()?.takeIf { it.position == upkeep.floor }
                require(floor == null || floor.after == upkeep.after &&
                    (forecourtSoil(floor.before) || floor.before in setOf("minecraft:coarse_dirt", "minecraft:dirt_path")))
                val cover = changes.drop(if (floor == null) 0 else 1)
                require(cover.size <= 2 && cover.all { it.position.x == upkeep.floor.x && it.position.z == upkeep.floor.z &&
                    it.position.y in upkeep.floor.y + 1..upkeep.floor.y + 2 && it.after == "minecraft:air" &&
                    it.before in setOf("minecraft:snow[layers=1]", "minecraft:short_grass", "minecraft:fern") } &&
                    cover.zipWithNext().all { (a, b) -> a.position.y < b.position.y })
                return
            }
            upkeep.wallCleanup?.let { proof ->
                val change = changes.single()
                require(change.position == upkeep.floor && change.after == CivsEntrancePath.GRASS &&
                    change.before == proof.authored.after)
                return
            }
            upkeep.hall?.let { proof ->
                val layout = requireNotNull(CivsTownHallApproach.from(city, upkeep.source, proof))
                require(layout.surfaces[upkeep.floor] == upkeep.after)
                val p = upkeep.floor
                if (layout.retiredShoulder(p)) {
                    val sole = changes.single()
                    require(sole.position == p && sole.after == upkeep.after && layout.fundedBefore(p,sole.before))
                    return
                }
                val foundation = changes.takeWhile { it.position.y < p.y }
                require(foundation.size < CivsAutonomousTerraform.MAXIMUM_CHANGE && (foundation.isEmpty() ||
                    !layout.yard(p) && layout.loweredFrom(p) == null && city.inventory?.mode == CivStorageMode.PHYSICAL))
                foundation.forEachIndexed { index, c ->
                    require(c.position == p.copy(y = p.y - foundation.size + index) && c.after == "minecraft:dirt" &&
                        (CivsTownHallApproach.air(c.before) || CivsTownHallApproach.cover(c.before) ||
                            layout.paidFinish(c.position, c.before)))
                }
                val column = changes.drop(foundation.size)
                val floor = column.firstOrNull()?.takeIf { it.position == p }
                require(floor == null || floor.after == upkeep.after && layout.fundedBefore(p, floor.before))
                val cover = column.drop(if (floor == null) 0 else 1)
                require(cover.all { it.position.x == p.x && it.position.z == p.z && it.position.y in p.y + 1..p.y + MAX_CLEARANCE &&
                    it.after == "minecraft:air" && (CivsTownHallApproach.cover(it.before) || !layout.yard(p) &&
                        layout.mayClear(p, it.position, it.before)) } &&
                    cover.zipWithNext().all { (a, b) -> a.position.y < b.position.y })
                return
            }
            val path = upkeep.route?.let { CivsEntrancePath.from(upkeep.source, it) }
                ?.takeIf { upkeep.routeOverride == null && upkeep.junction == null && it.surface(upkeep.floor, city.style) == upkeep.after }
            val bank = path?.bank(upkeep.floor) == true || upkeep.terraceBank()
            val forecourt = upkeep.source.bounds.contains(upkeep.floor.x, upkeep.floor.y, upkeep.floor.z) &&
                CivsWorksiteLayouts.forecourt(upkeep.source)[upkeep.floor] == upkeep.after
            val foundation = changes.takeWhile { it.position.y < upkeep.floor.y }
            val bedding = foundation.singleOrNull()?.let { change ->
                change.position == upkeep.floor.copy(y = upkeep.floor.y - 1) && change.after == "minecraft:dirt" &&
                    path?.bedding(upkeep.floor, change.before, city.style) == true
            } == true
            // Repeat the same natural-cover check as capture before reconstructing paid pavement.
            val paid by lazy(LazyThreadSafetyMode.NONE) { ownedPavement(city, upkeep) }
            if (foundation.isNotEmpty()) {
                require(city.inventory?.mode == CivStorageMode.PHYSICAL && upkeep.route != null &&
                    (upkeep.routeOverride == null || upkeep.routeOverride.runs().any(upkeep.routeOverride::terrace)))
                require(foundation.size < CivsAutonomousTerraform.MAXIMUM_CHANGE)
                if (!bedding) foundation.forEachIndexed { index, change ->
                    require(change.position == upkeep.floor.copy(y = upkeep.floor.y - foundation.size + index) &&
                        (air(change.before) || change.before in paid[change.position].orEmpty()) &&
                        change.after == if (bank) "minecraft:dirt" else "minecraft:cobblestone")
                }
            }
            val column = changes.drop(foundation.size)
            val floor = column.firstOrNull()?.takeIf { it.position == upkeep.floor }
            require(foundation.isEmpty() || bedding || floor != null && air(floor.before))
            require(floor == null || floor.after == upkeep.after)
            if (bank || forecourt) {
                require(column == listOfNotNull(floor))
                if (forecourt) require(foundation.isEmpty())
                if (floor != null) require(if (forecourt) forecourtSoil(floor.before) else bankBefore(floor.before))
            }
            if (floor != null && floor.before.endsWith("_planks") && upkeep.after == "minecraft:dirt_path") {
                val route = upkeep.route
                val original = city.roadRouteOverrides?.get(upkeep.source.id.toString())?.originalRoute ?: route
                val oldTurn = route != null && CivsEntrancePath.from(upkeep.source, route)?.oldTurn == upkeep.floor
                val gradedTurn = original != null && upkeep.floor in CivsSettlementLayout.turnFloors(original) &&
                    floor.before == CivsSettlementLayout.legacyLanding(upkeep.floor,
                        CivsAutonomousTerraform.roadProfile(original).mapValues { it.value.y }, city.style)
                require(floor.before == upkeep.authoredAfter || gradedTurn ||
                    oldTurn && floor.before == "minecraft:${CivsSettlementLayout.wood(city.style)}_planks")
            }
            val cover = column.filter { it.position != upkeep.floor }
            val clearance = (1..MAX_CLEARANCE).map { dy ->
                cover.firstOrNull { it.position == upkeep.floor.copy(y = upkeep.floor.y + dy) }?.before ?: "minecraft:air"
            }
            val expected = covers(upkeep.floor, clearance) ?: covers(upkeep.floor, clearance, paid)
            require(expected != null && column == listOfNotNull(floor) + expected)
        }

        private fun air(data: String): Boolean = CivsTownHallApproach.air(data)

        internal fun forecourtSoil(data: String): Boolean = data == "minecraft:dirt" ||
            data.substringBefore('[') == "minecraft:grass_block"

        internal fun bankBefore(data: String): Boolean = air(data) || forecourtSoil(data) || data == "minecraft:dirt_path" ||
            data == "minecraft:short_grass" || data == "minecraft:fern" || data.startsWith("minecraft:wildflowers[") ||
            data.startsWith("minecraft:leaf_litter[") || data == "minecraft:bush"

        fun eligible(city: Settlement): Boolean = city.autonomy?.paused == false &&
            (city.inventory == null || city.inventory.mode == CivStorageMode.PHYSICAL) &&
            city.pendingDeletion == null && city.construction == null

        private fun funded(city: Settlement): Boolean =
            city.stock.stone > (CivsAutonomy.nextGoal(city)?.cost?.stone ?: 0L)

        /** Paid support and floor work share the existing receipt; legacy receipts retain their closed debit. */
        fun complete(city: Settlement, work: CivWorldWork, at: Long, nativePaid: Boolean = false): Settlement {
            val legacy = CivsAutonomy.legacyStock(city)
            require((!legacy || funded(city)) && at in 0..Long.MAX_VALUE - 1_000)
            val upkeep = requireNotNull(work.upkeep)
            upkeep.validated(city)
            val worker = requireNotNull(city.workers.firstOrNull { it.id == work.workerId })
            require(upkeep.waitingBatch?.admits(CivRoadWaitingCrew.from(city), worker, work) ?: eligible(city))
            val builder = requireNotNull(worker.assignment?.let(city::building))
            require(builder.id == work.buildingId && builder.type == BuildingType.BUILDER_HUT && builder.phase == BuildingPhase.ACTIVE &&
                worker.completedCycles == work.cycle && worker.completedCycles < Long.MAX_VALUE &&
                worker.cargo == null && !CivsResidents.isChild(worker))
            validateChanges(city, upkeep, work.changes)
            require((work.focus == upkeep.floor || work.changes.any { it.position == work.focus }) &&
                work.status == "repairing-road" && work.durationMillis == 3_000L)
            require(work.inputs == inputs(city, work) && work.outputs.isEmpty() && work.equipmentAfter == null && work.forestry == null &&
                work.miningStep == null && work.miningPlanVersion == null && !work.miningGenerator && work.miningAccessStep == null)
            require(city.contains(work.standing.x, work.standing.z) && work.standing.y in -4_094..4_094 &&
                (work.standing.x != upkeep.floor.x || work.standing.z != upkeep.floor.z))
            upkeep.stairRow?.let { row ->
                require(row.lanes(upkeep).none { it.floor.x == work.standing.x && it.floor.z == work.standing.z })
                require(work.changes.none { it.position.x == work.standing.x && it.position.z == work.standing.z })
            }
            require(city.revision < Long.MAX_VALUE)
            require(legacy || nativePaid || work.storageInputs(worker).isEmpty())
            val paid = if (legacy) worker else CivsEquipment.consumeInputs(worker, work.inputs)
            val updated = paid.copy(completedCycles = worker.completedCycles + 1, nextDeliveryAt = at + 1_000)
            return CivsRules.validate(city.copy(stock = if (legacy) city.stock.copy(stone = city.stock.stone - 1) else city.stock,
                workers = city.workers.map { if (it.id == worker.id) updated else it }, revision = city.revision + 1,
                roadRouteOverrides = when {
                    upkeep.stairRow?.retiredGrade != null -> CivsRoadDeck.remaining(city, upkeep)
                    upkeep.routeOverride != null -> city.roadRouteOverrides.orEmpty() + upkeep.overrides()
                    else -> city.roadRouteOverrides
                }))
        }

        /** Old straight receipts tolerate native reshaping elsewhere. The new flight needs all three straight treads. */
        internal fun sameSurface(upkeep: CivRoadUpkeep, actual: BlockData, expected: BlockData): Boolean =
            if (upkeep.stairRow != null) actual.asString == expected.asString
            else if (upkeep.hall != null) actual.asString == expected.asString || expected.asString == CivsEntrancePath.GRASS &&
                actual.asString == "minecraft:grass_block[snowy=true]"
            else CivsTerrainPolicy.sameConstructionState(actual, expected) &&
                (upkeep.route == null || expected !is Stairs || actual is Stairs && actual.shape == expected.shape ||
                    expected.shape == Stairs.Shape.STRAIGHT && upkeep.forkPartner == null &&
                        CivsEntrancePath.from(upkeep.source, upkeep.route)?.stair(upkeep.floor) != true)

        /** The extra apron can meet an old side flight at two low edges; retain its ordered facing. */
        internal fun apronCorner(source: CivBuilding, route: List<CivPosition>, floor: CivPosition,
            profile: Map<Long, Int>, style: String): String? {
            if (abs(floor.x.toLong() - source.entrance.x) > 3 || abs(floor.z.toLong() - source.entrance.z) > 3) return null
            val apron = CivsAutonomousGeometry.approach(source).mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
            if (route.any { it.x == floor.x && it.z == floor.z } || civsTerrainKey(floor.x, floor.z) !in apron) return null
            val directions = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
            val low = directions.filter { (dx, dz) -> profile[civsTerrainKey(floor.x + dx, floor.z + dz)] == floor.y - 1 }
            if (low.size != 2 || low[0].first * low[1].first + low[0].second * low[1].second != 0 ||
                low.none { (dx, dz) -> civsTerrainKey(floor.x + dx, floor.z + dz) in apron && route.none {
                    abs(it.x.toLong() - (floor.x + dx)) <= 1 && abs(it.z.toLong() - (floor.z + dz)) <= 1
                } } ||
                directions.filter { it !in low }.any { (dx, dz) ->
                    profile[civsTerrainKey(floor.x + dx, floor.z + dz)]?.let { it in floor.y..floor.y + 1 } != true
                }) return null
            val downhill = CivsSettlementLayout.routeDownhill(floor, route) ?: directions.singleOrNull { (dx, dz) ->
                CivsAutonomousTerraform.roadProfileContains(route,
                    floor.copy(x = floor.x + dx, y = floor.y - 1, z = floor.z + dz))
            }?.let { (dx, dz) -> floor.copy(x = floor.x + dx, y = floor.y - 1, z = floor.z + dz) } ?: return null
            val descent = (downhill.x - floor.x) to (downhill.z - floor.z)
            if (descent !in low) return null
            val other = low.single { it != descent }
            val shape = if (-other.first == -descent.second && -other.second == descent.first) "outer_left" else "outer_right"
            return CivsSettlementLayout.pathPavement(floor, profile, style, downhill = downhill)
                .takeIf { "shape=straight" in it }?.replace("shape=straight", "shape=$shape")
        }

        /** Capture order owns crossings; incompatible grades and authored entrances remain untouched. */
        internal fun sharedShoulder(key: Long, floor: CivPosition, route: List<CivPosition>, profile: Map<Long, CivPosition>): Boolean {
            val previous = profile[key] ?: return true
            return previous.y == floor.y + 1 && route.none { civsTerrainKey(it.x, it.z) == key } &&
                route.filter { abs(it.x.toLong() - floor.x) + abs(it.z.toLong() - floor.z) <= 1L }
                    .all { abs(it.y.toLong() - 1 - floor.y) <= 1L }
        }

        private fun touchesHall(target: CivRoadUpkeep, columns: Map<Long, CivPosition>): Boolean {
            val repair = target.routeOverride ?: return false
            return repair.changed().any { index ->
                val p = repair.route[index]
                (-1..1).any { dx -> (-1..1).any { dz -> civsTerrainKey(p.x + dx, p.z + dz) in columns } }
            }
        }

        fun prepare(city: Settlement, plans: List<CivPlacementPlan>, proposeCuts: Boolean = true,
            restrictTo: Set<Long>? = null): CivRoadUpkeepNetwork =
            prepare(city, CivAutonomousAccess.from(city, plans), proposeCuts, restrictTo)

        internal fun prepare(city: Settlement, access: CivAutonomousAccess, proposeCuts: Boolean = true,
            restrictTo: Set<Long>? = null): CivRoadUpkeepNetwork = project(city, access, proposeCuts, restrictTo, false)

        /** Recreate the pre-405 decision only for a sealed receipt. Never publish this view to builders. */
        internal fun formerRows(city: Settlement, access: CivAutonomousAccess): CivRoadUpkeepNetwork =
            project(city, access.copy(hallWitness = access.hallWitness?.copy(onAxisGrades = false)), true, null, true)

        private fun project(city: Settlement, access: CivAutonomousAccess, proposeCuts: Boolean,
            restrictTo: Set<Long>?, replayFormerRows: Boolean): CivRoadUpkeepNetwork {
            require(restrictTo == null || !proposeCuts && restrictTo.size <= 24)
            val accessContext = CivAutonomousAccessContext(city, access)
            val routeProfiles = access.routes.mapValues { CivsAutonomousTerraform.roadProfile(it.value) }
            val floors = linkedMapOf<Long, CivPosition>()
            val ambiguous = hashSetOf<Long>()
            fun remember(p: CivPosition) {
                val key = civsTerrainKey(p.x, p.z)
                val old = floors.putIfAbsent(key, p)
                if (old != null && old.y != p.y) ambiguous += key
            }
            val roadColumns = hashSetOf<Long>()
            val authoredFinishes = hashMapOf<Long, String>()
            val candidates = linkedMapOf<Long, Pair<CivBuilding, CivPosition>>()
            val accepted = access.infrastructure.associateBy { it.id }
            city.buildings.filter { it.phase == BuildingPhase.ACTIVE && it.type == BuildingType.ROAD }.forEach { source ->
                val road = accepted[source.id] ?: return@forEach
                val after = road.blocks.associate { it.position to it.after }
                source.transit.orEmpty().forEach { feet ->
                    val floor = feet.copy(y = feet.y - 1)
                    val key = civsTerrainKey(floor.x, floor.z)
                    roadColumns += key
                    remember(floor)
                    after[floor]?.takeIf(::surface)?.let {
                        if (candidates.putIfAbsent(key, source to floor) == null && (landing(it) || stair.matches(it)))
                            authoredFinishes[key] = it
                    }
                }
            }
            city.buildings.filter { it.phase == BuildingPhase.ACTIVE && !it.type.isInfrastructure }.forEach { source ->
                access.routes[source.id].orEmpty().forEach { feet ->
                    val floor = feet.copy(y = feet.y - 1)
                    val key = civsTerrainKey(floor.x, floor.z)
                    remember(floor)
                    if (key !in roadColumns) candidates.putIfAbsent(key, source to floor)
                }
            }
            val protected = civsProtectedBuildings(city).filter { it.type != BuildingType.ROAD }
            val reserved = protected.associate { it.id to CivsAutonomousGeometry.futureBounds(city, it) }
            fun excluded(floor: CivPosition) = !city.contains(floor.x, floor.z) || protected.any {
                CivsAutonomousGeometry.horizontalContains(reserved.getValue(it.id), floor) ||
                    CivsWorksiteLayouts.isField(it, floor.x, floor.z)
            }
            var deferredDescent: CivRoadDescentDeferral? = null
            fun approachFinish(floor: CivPosition, profile: Map<Long, Int>, route: List<CivPosition>,
                crossings: Set<Long> = emptySet()): String? {
                val atTurn = floor in CivsSettlementLayout.turnFloors(route)
                val downhill = CivsSettlementLayout.routeDownhill(floor, route)
                val available = downhill?.takeIf { profile[civsTerrainKey(it.x, it.z)] == it.y }
                val finish = CivsSettlementLayout.pathPavement(floor, profile, city.style, atTurn, available)
                // A proved full turn landing stays valid. A straight stair needs its exact ordered descent.
                if (downhill == available || atTurn) return finish
                val key = civsTerrainKey(requireNotNull(downhill).x, downhill.z)
                if (key in crossings && profile[key] == floor.y) return finish
                deferredDescent = deferredDescent?.let { it.copy(count = it.count + 1) }
                    ?: CivRoadDescentDeferral(floor, downhill, 1)
                return null
            }
            // Every accepted centreline wins before any shoulder. Never regrade another paid route.
            val centreColumns = floors.keys.toSet()
            city.buildings.filter { it.phase == BuildingPhase.ACTIVE && !it.type.isInfrastructure }.forEach { source ->
                CivsAutonomousTerraform.roadProfile(access.routes[source.id].orEmpty()).forEach { (key, floor) ->
                    if (key !in floors && !excluded(floor)) {
                        floors[key] = floor
                        candidates[key] = source to floor
                    }
                }
            }
            // Existing centrelines and authored roads stay at their paid heights. A previously
            // accepted bend repair owns its lowered shared shoulder on subsequent scans.
            access.routes.forEach { (id, route) ->
                val override = city.roadRouteOverrides?.get(id.toString()) ?: return@forEach
                if (override.runs().none(override::bendStep)) return@forEach
                val source = city.building(id) ?: return@forEach
                val loweredShoulders = override.runs().filter(override::bendStep).flatMap { run ->
                    val before = override.route.toMutableList().also { it[run.first] = override.originalRoute[run.first] }
                    val prior = CivsAutonomousTerraform.roadProfile(before)
                    routeProfiles.getValue(id).filter { (key, p) -> prior[key]?.y?.let { it > p.y } == true }.keys
                }.toSet()
                routeProfiles[id].orEmpty().forEach column@ { (key, floor) ->
                    val prior = floors[key] ?: return@column
                    if (key !in loweredShoulders || key in centreColumns || key in roadColumns || floor.y >= prior.y || excluded(floor)) return@column
                    if (access.routes.all { (otherId, other) -> otherId == id ||
                            sharedShoulder(key, floor, other, routeProfiles.getValue(otherId)) }) {
                        floors[key] = floor
                        candidates[key] = source to floor
                    }
                }
            }
            // A road shoulder cannot cut the support of a paid fortification approach.
            for (building in city.buildings) {
                if (building.type != BuildingType.WALL && building.type != BuildingType.GATE) continue
                for (standing in access.routes[building.id].orEmpty()) {
                    val key = civsTerrainKey(standing.x, standing.z)
                    val floor = floors[key] ?: continue
                    if (floor.y != standing.y - 1) ambiguous += key
                }
            }
            val hall = accessContext.hall(access)
            val hallColumns = hall?.columns.orEmpty()
            val forks = if (restrictTo == null) CivsRoadFork.targets(city, access, accessContext, routeProfiles,
                hallColumns.keys + roadColumns + ambiguous, ::excluded) else emptyList()
            // An optional terrace must not reserve or regrade a paid crossing.
            val crossingColumns = forks.filter { stair.matches(it.after) }.mapTo(hashSetOf()) { civsTerrainKey(it.floor.x, it.floor.z) }
            val held = hashSetOf<Long>()
            var refusedGrades = 0
            fun junction(source: CivBuilding, repair: CivRoadRouteOverride, at: Int): CivRoadJunction? {
                if (!repair.bendStep(at..at)) return null
                val keys = CivsAutonomousTerraform.roadProfile(repair.route.subList(at - 1, at + 2)).keys
                val owners = access.routes.filter { (id, _) -> routeProfiles.getValue(id).keys.any { it in keys } }
                if (owners.size !in 1..4 || owners.keys.any { city.building(it)?.type?.isInfrastructure != false }) return null
                val before = repair.route.toMutableList().also { it[at] = repair.originalRoute[at] }
                return CivRoadJunction(source.id, repair, at, owners.map { (id, route) ->
                    CivRoadJunctionRoute(requireNotNull(city.building(id)), if (id == source.id) before else route)
                }).takeIf { runCatching { it.validated(city) }.isSuccess }
            }
            val retainedJunctions = if (!proposeCuts) emptyList() else city.roadRouteOverrides.orEmpty().flatMap { (id, repair) ->
                val source = city.building(UUID.fromString(id)) ?: return@flatMap emptyList()
                repair.runs().filter(repair::bendStep).mapNotNull { junction(source, repair, it.first) }
            }
            val unavailable = CivsRoadGrounds.unavailable(city, access)
            val aprons by lazy(LazyThreadSafetyMode.NONE) {
                protected.flatMap(CivsAutonomousGeometry::approach).mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
            }
            val gradeTargets = if (!proposeCuts) emptyList() else city.buildings.filter { it.phase == BuildingPhase.ACTIVE && !it.type.isInfrastructure }
                .flatMap { source ->
                    val current = access.routes[source.id].orEmpty()
                    val capture = access.sharedRoadCaptures[source.id]
                    val ordinary = if (city.roadRouteOverrides?.get(source.id.toString())?.restored != null) emptyList() else {
                        val grades = humpOverrides(city, source, current).ifEmpty { terraceOverrides(city, source, current) }
                        val admissible = if (capture == null || grades.isEmpty()) grades
                            else grades.filterNot { flattensMeadow(capture, current, it.route) }
                        // A blocked terrace near the Hall must not starve a distant bend on the same road.
                        val bend = turnOverride(city, source, current)
                        if (bend == null || admissible.any { grade ->
                                current.indices.any { i -> grade.route[i] != current[i] && bend.route[i] != current[i] }
                            }) admissible else admissible + bend
                    }
                    val repairs = ordinary.ifEmpty { CivsRoadGrounds.proposals(city, capture, current) }
                    repairs.mapNotNull candidate@ { repair ->
                        val changes = current.indices.filter { current[it] != repair.route[it] }
                        if (changes.isEmpty()) return@candidate null
                        if (repair.restored == null && !repair.permitsGradeChange(current, changes)) {
                            refusedGrades++
                            return@candidate null
                        }
                        val from = changes.first() - 1
                        val until = changes.last() + 2
                        val beforeSection = current.subList(from, until)
                        val afterSection = repair.route.subList(from, until)
                        val bendStep = changes.size == 1 && repair.bendStep(changes.single()..changes.single())
                        val witness = if (bendStep) junction(source, repair, changes.single()) ?: return@candidate null else null
                        val oldProfile = routeProfiles[source.id].orEmpty()
                        val corrected = CivsAutonomousTerraform.roadProfile(repair.route)
                        val altered = corrected.filter { (key, point) -> oldProfile[key] != point && !excluded(point) }
                        val ground = repair.restored?.lastOrNull()
                        if (ground != null && (altered.keys != CivsRoadGrounds.corridor(ground, changedOnly = true) || altered.keys.any { it in aprons } ||
                                access.reservedFortificationPorts.any { box -> altered.values.any { CivsAutonomousGeometry.horizontalContains(box, it) } }))
                            return@candidate null
                        if (changes.any { excluded(repair.route[it]) } ||
                            altered.any { (key, _) -> key in unavailable || key in ambiguous || key in roadColumns || key in crossingColumns || routeProfiles.any { (id, profile) ->
                                city.building(id)?.type == BuildingType.ROAD && key in profile
                            } }) return@candidate null
                        val linked = linkedMapOf<String, CivRoadRouteOverride>()
                        val existingCut = if (ground?.priorWalk != null) CivsRoadGrounds.corridor(ground) else emptySet()
                        for ((id, otherRoute) in access.routes) {
                            if (id == source.id) continue
                            val otherProfile = routeProfiles.getValue(id)
                            if (existingCut.any { it in otherProfile }) return@candidate null
                            val conflicts = altered.filter { (key, point) -> otherProfile[key]?.let { it.y != point.y } == true }
                            if (conflicts.isEmpty()) {
                                if (ground != null && altered.keys.any { it in otherProfile }) return@candidate null
                                continue
                            }
                            if (bendStep && conflicts.all { (key, point) -> sharedShoulder(key, point, otherRoute, otherProfile) }) continue
                            if (bendStep) return@candidate null // This repair never changes a foreign centreline.
                            val index = otherRoute.windowed(beforeSection.size).indexOfFirst {
                                it == beforeSection || it == beforeSection.asReversed()
                            }
                            if (index < 0) return@candidate null // Crossing or a different paid grade.
                            if (flattensMeadow(access.sharedRoadCaptures[id], beforeSection, afterSection))
                                return@candidate null
                            val replacement = if (otherRoute[index] == beforeSection.first()) afterSection else afterSection.asReversed()
                            val next = otherRoute.toMutableList().also { replacement.forEachIndexed { i, point -> it[index + i] = point } }
                            val other = requireNotNull(city.building(id))
                            val prior = city.roadRouteOverrides?.get(id.toString())
                            if (prior?.restored != null && ground == null || ground != null &&
                                (id !in access.sharedRoadCaptures || prior != null && prior.restored == null)) return@candidate null
                            val value = CivRoadRouteOverride(prior?.originalRoute ?: otherRoute, next, prior?.gateDetours,
                                ground?.let { prior?.restored.orEmpty() + it })
                            if (runCatching { value.validated(city, other) }.isFailure) return@candidate null
                            if (ground == null && prior != null && !value.permitsGradeChange(otherRoute,
                                    next.indices.filter { next[it] != otherRoute[it] })) {
                                refusedGrades++
                                return@candidate null
                            }
                            linked[id.toString()] = value
                        }
                        val finalAccess = access.copy(routes = access.routes + linked.mapKeys { UUID.fromString(it.key) }.mapValues { it.value.route })
                        val finalProfiles = finalAccess.routes.filterKeys { it != source.id }.map { (id, route) ->
                            id to (if (id.toString() in linked) CivsAutonomousTerraform.roadProfile(route) else routeProfiles.getValue(id))
                        }
                        // A shared shoulder is safe only when every exact retained owner agrees after replacement.
                        if (altered.any { (key, point) -> finalProfiles.any { (id, profile) ->
                                profile[key]?.y?.let { y -> y != point.y } == true &&
                                    !(bendStep && sharedShoulder(key, point, finalAccess.routes.getValue(id), profile))
                            } }) return@candidate null
                        val retained = finalAccess.standing(city, source.id, accessContext)
                        if (altered.any { (key, point) -> retained[key]?.let { it.y - 1 != point.y } == true }) return@candidate null
                        val floor = repair.route[changes.first()].let { it.copy(y = it.y - 1) }
                        val finalColumns = witness?.targets(city, after = true)?.associateBy { civsTerrainKey(it.floor.x, it.floor.z) }
                        val neighbours = finalColumns?.get(civsTerrainKey(floor.x, floor.z))?.neighbours ?: directions.mapNotNull { (dx, dz) -> corrected[civsTerrainKey(floor.x + dx, floor.z + dz)] }
                            .filter { abs(it.y.toLong() - floor.y) <= 1L && !excluded(it) }
                        val profile = (neighbours + floor).associate { civsTerrainKey(it.x, it.z) to it.y }
                        val finish = approachFinish(floor, profile, repair.route) ?: return@candidate null
                        // A rejected shared-grade proposal must not hide ordinary surface repair.
                        // Hold only a structurally admitted section until its first native receipt.
                        val touched = linked.keys + source.id.toString()
                        val proposal = CivRoadUpkeep(city.id, city.worldId, city.owner, source.id, source, floor,
                            finish, repair.route, neighbours, repair, linkedRouteOverrides = linked.takeIf { it.isNotEmpty() },
                            previousRouteOverrides = city.roadRouteOverrides?.filterKeys { it in touched }?.takeIf { it.isNotEmpty() }, junction = witness)
                        if (city.inventory?.mode == CivStorageMode.PHYSICAL && (stair.matches(finish) || proposal.measuredDescent() != null) &&
                            CivsRoadStairRows.opening(proposal) == null) return@candidate null
                        // Final cross-owner and junction proof. A failed optional candidate owns no columns.
                        try {
                            proposal.validated(city)
                        } catch (_: IllegalArgumentException) {
                            refusedGrades++
                            return@candidate null
                        }
                        altered.keys.forEach(held::add)
                        proposal
                    }
                }.distinctBy { it.floor }

            val entrancePaths = mutableMapOf<UUID, CivsEntrancePath>()
            val forecourts = mutableMapOf<UUID, Map<CivPosition, String>>()
            // Where the terrace has a single rise, all three lanes share its cross-section.
            city.buildings.filter { it.phase == BuildingPhase.ACTIVE && !it.type.isInfrastructure }.forEach { source ->
                val route = access.routes[source.id].orEmpty()
                if (route.isEmpty()) return@forEach
                val path = access.entrancePath(city, source, route, accessContext)
                if (path != null) entrancePaths[source.id] = path
                val retained by lazy(LazyThreadSafetyMode.NONE) { access.standing(city, source.id, accessContext) }
                val yard = CivsWorksiteLayouts.forecourt(source).filterKeys { access.forecourtClear(city, source, it, accessContext) }
                if (yard.isNotEmpty()) forecourts[source.id] = yard
                for (floor in yard.keys) {
                    val key = civsTerrainKey(floor.x, floor.z)
                    floors[key] = floor
                    candidates[key] = source to floor
                }
                for (point in path?.floors ?: CivsAutonomousGeometry.approach(source, route)) {
                    val key = civsTerrainKey(point.x, point.z)
                    if (path != null) {
                        val floor = requireNotNull(path.floor(point.x, point.z))
                        floors[key] = floor
                        candidates[key] = source to floor
                        continue
                    }
                    if (key in floors) continue
                    val floor = CivsAutonomousTerraform.approachFloor(route, point) ?: continue
                    if (!excluded(floor) && retained[key]?.let { it.y - 1 == floor.y } != false) {
                        floors[key] = floor
                        candidates[key] = source to floor
                    }
                }
            }

            val forkPlan = if (forks.none { civsTerrainKey(it.floor.x, it.floor.z) in held }) forks
                else CivsRoadFork.targets(city, access, accessContext, routeProfiles,
                    hallColumns.keys + roadColumns + ambiguous + held, ::excluded)
            val forkColumns = forkPlan.mapTo(hashSetOf()) { civsTerrainKey(it.floor.x, it.floor.z) }
            val forkTargets = if (city.constructionQueue.isNullOrEmpty()) forkPlan else emptyList()
            // The higher shoulder of a crossing no longer descends into the old notch.
            for (target in forkPlan) {
                val key = civsTerrainKey(target.floor.x, target.floor.z)
                if (key in crossingColumns) floors[key] = target.floor
            }
            for ((key, floor) in hallColumns) floors[key] = floor
            val hallTargets = hall?.surfaces.orEmpty().mapNotNull { (floor, after) ->
                if (restrictTo != null && civsTerrainKey(floor.x, floor.z) !in restrictTo) return@mapNotNull null
                val layout = requireNotNull(hall)
                CivRoadUpkeep(city.id, city.worldId, city.owner, layout.hall.id, layout.hall, floor, after,
                    null, emptyList(), hall = layout.witness)
            }
            val bankRoads = access.roadColumns(city, accessContext)
            val bankTargets = city.buildings.filter { it.phase == BuildingPhase.ACTIVE && !it.type.isInfrastructure }.flatMap { source ->
                val route = access.routes[source.id].orEmpty()
                val bankEntries = access.standing(city, source.id, accessContext)
                CivsRoadTerraces.banks(route).mapNotNull { (key, floor) ->
                    if (key in floors || key in bankRoads || key in bankEntries || key in held || key in ambiguous || key in forkColumns || excluded(floor) ||
                        restrictTo != null && key !in restrictTo) return@mapNotNull null
                    CivRoadUpkeep(city.id, city.worldId, city.owner, source.id, source, floor, CivsEntrancePath.GRASS,
                        route, emptyList()).also { it.validated(city) }
                }
            }.distinctBy { it.floor }
            val preparedCaps = access.sharedRoadCaptures.mapValues { (id, capture) ->
                capture.preparedFor(access.routes[id].orEmpty())
            }
            val targets = candidates.mapNotNull { (key, candidate) ->
                if (key in hallColumns || key in forkColumns) return@mapNotNull null
                val (source, floor) = candidate
                val yard = forecourts[source.id]
                val route = access.routes[source.id].takeIf { source.type != BuildingType.ROAD }
                val captured = !source.type.isInfrastructure && route != null && floor in preparedCaps[source.id].orEmpty()
                val capturedCentre = captured && key in centreColumns && floor.copy(y = floor.y + 1) in route.orEmpty()
                // An optional regrade can be impossible over a cavity. The paid existing
                // centre keeps its own finish until a builder actually commits that regrade.
                if (restrictTo != null && key !in restrictTo || key in ambiguous || key in held && !captured ||
                    excluded(floor) && yard?.containsKey(floor) != true) return@mapNotNull null
                val entrance = entrancePaths[source.id]
                val neighbours = directions.mapNotNull { (dx, dz) -> floors[civsTerrainKey(floor.x + dx, floor.z + dz)] }
                    .filter { abs(it.y.toLong() - floor.y) <= 1L && civsTerrainKey(it.x, it.z) !in ambiguous &&
                        (!excluded(it) || yard?.containsKey(it) == true) &&
                        entrance?.bank(it) != true && entrance?.bank(floor) != true }
                val profile = (neighbours + floor).associate { civsTerrainKey(it.x, it.z) to it.y }
                // ROAD transit is a profile, not an ordered route. Preserve its captured facing or landing.
                val saved = authoredFinishes[key].takeIf { source.type == BuildingType.ROAD }
                val authored = saved?.replace("minecraft:cobblestone_stairs[", "minecraft:${CivsSettlementLayout.wood(city.style)}_stairs[")
                val finish = when {
                    authored == null -> null
                    authoredStep(floor, authored, profile, city.style) -> authored
                    landing(authored) && authored == CivsSettlementLayout.legacyLanding(floor, profile, city.style) -> "minecraft:dirt_path"
                    else -> return@mapNotNull null
                } ?: yard?.get(floor) ?: entrance?.surface(floor, city.style) ?: if (route == null)
                    CivsSettlementLayout.pathPavement(floor, profile, city.style, legacyStairAtTurn = source.type == BuildingType.ROAD)
                // A perpendicular low edge belongs to the neighbouring path.
                // Preserve the straight row if this lane has a witnessed descent.
                else apronCorner(source, route, floor, profile, city.style)?.takeUnless {
                    city.inventory?.mode == CivStorageMode.PHYSICAL && CivsSettlementLayout.routeDownhill(floor, route) != null
                }
                    ?: approachFinish(floor, profile, route, crossingColumns) ?: return@mapNotNull null
                val junction = retainedJunctions.firstOrNull { key in it.columns() && it.owners.any { owner -> owner.source == source } }
                val prepared = captured && junction == null && (capturedCentre ||
                    key !in centreColumns && routeProfiles[source.id]?.get(key) == floor && yard?.containsKey(floor) != true) &&
                    (finish == "minecraft:dirt_path" || stair.matches(finish))
                if (key in held && (!prepared || !capturedCentre &&
                    (city.inventory?.mode != CivStorageMode.PHYSICAL || !stair.matches(finish) ||
                        route == null || CivsSettlementLayout.routeDownhill(floor, route) == null))) return@mapNotNull null
                CivRoadUpkeep(city.id, city.worldId, city.owner, source.id, source, floor, finish,
                    route?.toList(), neighbours.toList(), authoredAfter = if (prepared) "minecraft:coarse_dirt" else saved,
                    junction = junction, requirePreparedCap = key in held)
                    .also { it.validated(city) }
            }
            // Finish walking entrances before spending builder trips on the distant shoulders of long routes.
            val entryFirst = (hallTargets + targets + bankTargets).sortedBy { target ->
                abs(target.floor.x.toLong() - target.source.entrance.x) + abs(target.floor.z.toLong() - target.source.entrance.z)
            }
            // A paid inside corner used to keep two isolated path jobs. Reserve
            // both rows for one repair without changing any historic witness.
            val bends = if (city.inventory?.mode == CivStorageMode.PHYSICAL && restrictTo == null)
                CivsRoadTurnFlight.repairs(city, targets, access, routeProfiles, replayFormerRows) { key ->
                    key in roadColumns || key in forkColumns || key in held || key in ambiguous || key in hallColumns
                } else null
            val turns = bends?.jobs.orEmpty()
            val retiring = if (proposeCuts && city.roadRouteOverrides != null) hashSetOf<Long>() else null
            val decks = if (retiring == null) emptyList() else
                CivsRoadDeck.repairs(city, access, routeProfiles, retiring, replayFormerRows) { key ->
                    key in roadColumns || key in forkColumns || key in held || key in ambiguous ||
                        key in hallColumns || key in unavailable
                }
            // A plot suspends the ordinary cursor. A signed crossing gets a bounded, paid probe
            // after torn rows and stairs, before a long sequence of plots can strand the sidewalk.
            val curbs = if (proposeCuts && !replayFormerRows) CivsRoadCurb.jobs(city, access, targets)
                .filter { job -> requireNotNull(job.stairRow).lanes(job).none { civsTerrainKey(it.floor.x, it.floor.z) in unavailable } }
                else emptyList()
            val opened = restoredLaneOrder(city, entryFirst)
            val lowered = retainedGradeFloors(city)
            val rows = arrayListOf<CivRoadUpkeep>()
            val (steps, flatForks) = forkTargets.partition { it.after != CivsRoadFork.PATH }
            val upperLandings = CivsRoadFork.upperLandings(steps)
            val upperRows = arrayListOf<CivRoadUpkeep>()
            val landings = arrayListOf<CivRoadUpkeep>()
            val preservedGrades = arrayListOf<CivRoadUpkeep>()
            val apronColumns = hashMapOf<UUID, Set<Long>>()
            val entrances = linkedMapOf<UUID, MutableList<CivRoadUpkeep>>()
            val remaining = arrayListOf<CivRoadUpkeep>()
            for (target in entryFirst) {
                if (curbs.isNotEmpty() && curbs.any { it.floor == target.floor }) continue
                if (!retiring.isNullOrEmpty() && civsTerrainKey(target.floor.x, target.floor.z) in retiring) continue
                if (bends != null && target.floor in bends.protected && target.floor !in turns &&
                    target.after == CivsRoadFork.PATH) continue
                if (bends != null && target.floor in bends.upper && stair.matches(target.after)) {
                    upperRows += target
                    continue
                }
                if (target.floor in lowered && target.floor in opened &&
                    civsTerrainKey(target.floor.x, target.floor.z) !in unavailable) {
                    rows += target
                    continue
                }
                if (turns[target.floor]?.floor == target.floor ||
                    target.floor in upperLandings && target.after == CivsRoadFork.PATH && target.route != null) {
                    landings += target
                    continue
                }
                if (target.floor in lowered) {
                    preservedGrades += target
                    continue
                }
                val ownApron = target.route != null && !target.source.type.isInfrastructure &&
                    civsTerrainKey(target.floor.x, target.floor.z) in apronColumns.getOrPut(target.source.id) {
                        CivsAutonomousGeometry.approach(target.source).mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
                    }
                if (target.hall != null || ownApron || entrancePaths[target.source.id]?.nearApproach(target.floor) == true ||
                    forecourts[target.source.id]?.containsKey(target.floor) == true)
                    entrances.getOrPut(target.source.id) { arrayListOf() } += target
                else remaining += target
            }
            // Already opened lanes lead the grade pass. Keep new cuts, other retained grades,
            // wall cleanup and grouped doorway aprons in their existing relative order.
            // Optional turf follows urgent repairs but never holds up a plot in the grade queue.
            val verges = if (!proposeCuts) emptyList() else CivsRoadVerge.targets(city, access) { key ->
                key in bankRoads || key in floors || key in held || key in ambiguous || key in forkColumns || key in unavailable
            }
            // A new plot suspends the ordinary cursor. Check stairs in the bounded grade pass
            // after any open cuts, with the old upper tread first. Flat forks stay optional.
            val prefix = decks + rows.sortedBy { opened.getValue(it.floor) } + upperRows + landings + steps + curbs
            val ordered = prefix +
                    gradeTargets.filterNot { touchesHall(it, hallColumns) } + preservedGrades +
                    (if (proposeCuts) CivsGateSharedApproaches.targets(city, access) else emptyList()) +
                    (if (proposeCuts) CivsWallApproachCleanup.targets(city, access) else emptyList()) +
                    flatForks + verges + entrances.values.flatten() + remaining
            val admitted = if (unavailable.isEmpty()) ordered else ordered.filterNot { civsTerrainKey(it.floor.x, it.floor.z) in unavailable }
            return CivRoadUpkeepNetwork(city.id, city.worldId, city.buildings.toList(), admitted, city.roadRouteOverrides, deferredDescent,
                groupStairs = city.inventory?.mode == CivStorageMode.PHYSICAL, turnRepairs = turns, replayFormerRows = replayFormerRows)
                .also { network ->
                    val grouping = network.stairRows
                    network.refusedGrades = refusedGrades
                    network.restoredColumns = decks.size + rows.count { grouping == null || grouping.job(it) != null }
                    network.gradePrefix = prefix.count { target -> civsTerrainKey(target.floor.x, target.floor.z) !in unavailable &&
                        (grouping == null || grouping.job(target) != null) }
                }
        }
    }
}
