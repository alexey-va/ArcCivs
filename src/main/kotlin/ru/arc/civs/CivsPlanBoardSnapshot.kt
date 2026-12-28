package ru.arc.civs

import ru.arc.core.LifecycleTaskScope
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/** Detached city records and validated retained routes; no native world or storage authority. */
data class CivPlanBoardSnapshot(
    val cityId: UUID,
    val name: String,
    val layoutKey: String,
    val worldId: UUID,
    val center: CivPosition,
    val radius: Int,
    val buildings: List<CivBuilding>,
    val plannedBuildings: List<CivBuilding>,
    val routes: Map<UUID, List<CivPosition>>,
    val plan: CivSettlementPlan? = null,
)

/** Only public aggregates cross into the scene. None of these invalidate a retained route or plan. */
internal data class CivPlanBoardNews(
    val population: Int, val children: Int, val beds: Int, val employed: Int,
    val jobs: List<Pair<String, Int>>, val builders: Int, val queue: Int, val work: CivPlanBoardWork?,
)

internal data class CivPlanBoardWork(
    val type: BuildingType, val level: Int, val percent: Int?, val phase: ConstructionPhase,
    val request: Pair<String, Long>?,
)

internal fun civsPlanBoardNews(city: Settlement): CivPlanBoardNews {
    val jobs = city.workers.filterNot(CivsResidents::isChild).mapNotNull { worker ->
        worker.assignment?.let(city::building)?.let { CivsRules.profession(city, it) }
    }.groupingBy { it }.eachCount()
    val work = city.construction?.let { order ->
        val target = order.plannedBuilding ?: city.building(order.buildingId) ?: return@let null
        val blocks = order.blocksRequired?.takeIf { it > 0 && order.blocksPlaced != null }
        val total = blocks ?: order.workRequired
        val done = if (blocks != null) requireNotNull(order.blocksPlaced) else order.workDone
        val percent = if (total > 0) (done * 100L / total).toInt().coerceIn(0, 100) else null
        // The accepted batch item is a request, not the deficit of a private inventory.
        val request = if (order.phase == ConstructionPhase.WAITING_MATERIALS)
            CivsMaterials.unpaid(order.payment?.awaiting.orEmpty()).entries.minByOrNull { it.key }?.toPair() else null
        val phase = when (order.phase) {
            ConstructionPhase.WAITING_MATERIALS, ConstructionPhase.PAUSED -> order.phase
            else -> ConstructionPhase.CONSTRUCTING
        }
        CivPlanBoardWork(target.type, order.targetLevel, percent, phase, request)
    }
    val ranked = jobs.toList().sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
    return CivPlanBoardNews(city.workers.size, city.workers.count(CivsResidents::isChild), CivsRules.beds(city),
        jobs.values.sum(), if (ranked.size > 3) ranked.take(2) else ranked,
        jobs["builder"] ?: 0, city.constructionQueue.orEmpty().size, work)
}

/** Geometry identity excludes production selection, stock, residents and construction work cursors. */
internal fun civsPlanBoardLayoutKey(city: Settlement): String {
    require(city.buildings.size <= CivsRules.MAX_SITES)
    val digest = MessageDigest.getInstance("SHA-256")
    val word = ByteBuffer.allocate(Int.SIZE_BYTES)
    fun number(value: Int) { digest.update(word.putInt(0, value).array()) }
    fun field(value: Any?) {
        val bytes = value?.toString()?.toByteArray(Charsets.UTF_8)
        number(bytes?.size ?: -1)
        if (bytes != null) digest.update(bytes)
    }
    fun building(value: CivBuilding) {
        field(value.id); field(value.type); field(value.level); field(value.anchor); field(value.rotation)
        field(value.schematicId); field(value.bounds); field(value.entrance); field(value.phase)
        field(value.control)
        if (value.farmFieldVersion != null) { field("farm-field"); field(value.farmFieldVersion) }
        field(value.transit.orEmpty().size)
        value.transit.orEmpty().forEach(::field)
    }
    field(city.id); field(city.name); field(city.worldId); field(city.center); field(city.radius)
    field(city.style); field(city.autonomy != null); field(city.autonomy?.layoutHalfWidth)
    city.autonomy?.requestedWorkshop?.let { field("requested-workshop"); field(it) }
    city.research?.completed.orEmpty().sortedBy { it.ordinal }.forEach(::field)
    field(city.buildings.size)
    city.buildings.forEach(::building)
    field(city.construction?.plannedBuilding != null)
    city.construction?.plannedBuilding?.let(::building)
    if (!city.deferredConstruction.isNullOrEmpty()) {
        field("deferred-construction")
        field(city.deferredConstruction.size)
        city.deferredConstruction.forEach { it.plannedBuilding?.let(::building) }
    }
    field(city.constructionQueue.orEmpty().size)
    city.constructionQueue.orEmpty().forEach(::field)
    CivsSettlementPlans.current(city)?.let { plan ->
        field(plan.version); field(plan.revision); field(plan.halfWidth)
        plan.grid?.let { grid ->
            field("grid"); grid.x.forEach(::number); grid.z.forEach(::number); field(grid.houseSource)
            fun lots(list: List<CivTownLot>) {
                number(list.size)
                for (p in list) {
                    number(p.type.ordinal); number(p.district); number(p.turn)
                    number(p.minX); number(p.minZ); number(p.maxX); number(p.maxZ)
                }
            }
            lots(grid.lots)
            number(grid.links.size)
            for (p in grid.links) { number(p.x); number(p.z); number(p.viaX); number(p.viaZ) }
            lots(grid.parks)
            grid.posad?.let { lanes ->
                field("posad"); number(lanes.size)
                for (s in lanes) { number(s.x); number(s.z); number(s.endX); number(s.endZ) }
                number(grid.parks.indexOfFirst { it.market == true })
            }
        }
        plan.plots.forEach { building(it.building); field(it.envelope) }
        plan.routes.toSortedMap().forEach { (id, route) -> field(id); route.forEach(::field) }
        plan.walls.forEach(::field); plan.gates.forEach(::field); plan.gateSides.orEmpty().forEach(::field)
        plan.deferredPerimeter?.let { field("deferred-perimeter"); field(it.stage); field(it.plotId); field(it.plotAnchor); field(it.crossing) }
        plan.perimeterEntrances?.let { entrances ->
            field("perimeter-entrances")
            entrances.toSortedMap().forEach { (id, entrance) -> field(id); field(entrance) }
        }
        plan.completedPerimeters?.forEach { ring ->
            field("completed-perimeter"); field(ring.planRevision); field(ring.halfWidth)
            ring.walls.forEach(::field); ring.gates.forEach(::field); ring.gateSides.forEach(::field)
            ring.captures.toSortedMap().forEach { (id, capture) -> field(id); field(capture) }
        }
    }
    field(city.roadRouteOverrides.orEmpty().size)
    city.roadRouteOverrides.orEmpty().toSortedMap().forEach { (id, route) ->
        field(id); field(route.originalRoute.size); route.originalRoute.forEach(::field)
        field(route.route.size); route.route.forEach(::field)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun CivBuilding.boardCopy(): CivBuilding = copy(transit = transit?.toList())

private fun CivConstruction.boardCopy(): CivConstruction = copy(plannedBuilding = plannedBuilding?.boardCopy())

internal fun queuedUpgradeId(buildingId: UUID, targetLevel: Int): UUID =
    UUID.nameUUIDFromBytes("arccivs-upgrade/$buildingId/$targetLevel".toByteArray(Charsets.UTF_8))

internal fun queuedDesignId(building: CivBuilding): UUID = if (building.phase == BuildingPhase.SITE) building.id
    else if (CivsInfrastructureRebuild.needsRefit(building)) CivsInfrastructureRebuild.queuedId(building)
    else queuedUpgradeId(building.id, if (CivsPlanBoardBlueprint.needsRefit(building)) building.level else building.level + 1)

/** The existing queue's captured-design identity, shared by activation and the detached board view. */
internal fun requireQueuedDesign(plan: CivPlacementPlan, city: Settlement, building: CivBuilding) {
    require(plan.id == queuedDesignId(building) && plan.cityId == city.id && plan.worldId == city.worldId)
    require(if (building.phase == BuildingPhase.SITE)
        plan.building.copy(phase = BuildingPhase.SITE, production = building.production) == building
    else building.phase == BuildingPhase.ACTIVE && plan.building.id == building.id &&
        (plan.building.type == building.type || CivsInfrastructureRebuild.refit(city, building, plan.building)) &&
        plan.building.phase == BuildingPhase.CONSTRUCTING && (plan.building.level == building.level + 1 ||
            CivsPlanBoardBlueprint.refit(building, plan.building) || CivsInfrastructureRebuild.refit(building, plan.building)) &&
        plan.building.entrance == building.entrance && plan.building.rotation == building.rotation &&
        civsContainsBox(plan.building.bounds, building.bounds)) { "Queued design no longer matches building ${building.id}" }
}

/** Called on Main before any asynchronous plan read, including caller-owned list detachment. */
internal fun civsPlanBoardCapture(city: Settlement): Settlement = city.copy(
    buildings = city.buildings.map { it.boardCopy() },
    construction = city.construction?.boardCopy(),
    deferredConstruction = city.deferredConstruction?.map { it.boardCopy() },
    constructionQueue = city.constructionQueue?.toList(),
    research = city.research?.copy(completed = city.research.completed.toSet(), project = null),
    roadRouteOverrides = city.roadRouteOverrides?.mapValues { (_, value) ->
        value.detached()
    },
    autonomy = city.autonomy?.let { it.copy(plan = CivsSettlementPlans.detached(CivsSettlementPlans.current(city))) },
    workers = emptyList(),
)

internal fun civsPlanBoardSnapshot(city: Settlement, saved: List<CivPlacementPlan>): CivPlanBoardSnapshot {
    val planned = linkedMapOf<UUID, CivBuilding>()
    city.buildings.filter { it.phase != BuildingPhase.ACTIVE }.forEach { planned[it.id] = it.boardCopy() }
    val plans = saved.associateBy(CivPlacementPlan::id)
    city.constructionQueue.orEmpty().mapNotNull(city::building).filter {
        it.phase == BuildingPhase.ACTIVE && city.constructionOrder(it.id) == null
    }.forEach { building ->
        val plan = plans[queuedDesignId(building)] ?: throw CivsRejection("plan-board-queued-plan-unavailable")
        if (runCatching { requireQueuedDesign(plan, city, building) }.isFailure)
            throw CivsRejection("plan-board-queued-plan-mismatch")
        planned[building.id] = plan.building.boardCopy()
    }
    city.constructionOrders().forEach { order -> order.plannedBuilding?.let { planned[it.id] = it.boardCopy() } }
    val access = CivAutonomousAccess.from(city, saved.filter {
        it.id == CivsWarehouseRefit.retainedPlanId(it.building)
    })
    val retired = CivsWallApproachCleanup.retired(city, access.routes)
    val publicRoutes = access.publicRoutes(city)
    val retiredKeys = retired.mapTo(hashSetOf(), UUID::toString)
    val publicPlan = CivsSettlementPlans.detached(CivsSettlementPlans.current(city))?.let { plan ->
        plan.copy(routes = (plan.routes - retiredKeys).mapValues { (id, route) -> publicRoutes[UUID.fromString(id)] ?: route })
    }
    return CivPlanBoardSnapshot(city.id, city.name, civsPlanBoardLayoutKey(city), city.worldId, city.center, city.radius,
        city.buildings.filter { it.phase == BuildingPhase.ACTIVE }.map { it.boardCopy() }, planned.values.toList(),
        publicRoutes.mapValues { (_, route) -> route.toList() },
        publicPlan)
}

/** Main captures and publishes; the existing plan loader and executor own all file/pure layout work. */
internal class CivsPlanBoardSnapshots(
    private val tasks: LifecycleTaskScope,
    private val executor: Executor,
    private val currentCity: (UUID) -> Settlement?,
    private val loadPlans: (Settlement) -> CompletableFuture<List<CivPlacementPlan>>,
) : AutoCloseable {
    private class Request(val cityId: UUID, val key: String) {
        val result = CompletableFuture<CivPlanBoardSnapshot>()
        var completion: CompletableFuture<*> = CompletableFuture.completedFuture(Unit)
    }
    private val monitor = Any()
    private val cache = mutableMapOf<UUID, CivPlanBoardSnapshot>()
    private val pending = mutableMapOf<UUID, Request>()
    private val accepted = mutableSetOf<Request>()
    private var closed = false

    /** Must be called on Main, as must currentCity. Failed or stale requests are safe to retry. */
    fun snapshot(cityId: UUID): CompletableFuture<CivPlanBoardSnapshot> {
        val city = currentCity(cityId)?.takeIf { it.pendingDeletion == null }
            ?: return CompletableFuture.failedFuture(CivsRejection("no-city"))
        val captured = civsPlanBoardCapture(city)
        val key = civsPlanBoardLayoutKey(captured)
        val request = synchronized(monitor) {
            if (closed) return CompletableFuture.failedFuture(CivsRejection("not-ready"))
            cache[cityId]?.takeIf { it.layoutKey == key }?.let { return CompletableFuture.completedFuture(it) }
            pending[cityId]?.takeIf { it.key == key }?.let { return it.result }
            if (accepted.size >= MAX_PENDING) return CompletableFuture.failedFuture(CivsRejection("plan-board-busy"))
            pending.remove(cityId)?.result?.completeExceptionally(CivsRejection("plan-board-stale"))
            Request(cityId, key).also { pending[cityId] = it; accepted += it }
        }
        val token = runCatching { tasks.token() }.getOrElse { failure ->
            finish(request, null, failure)
            return request.result
        }
        request.completion = runCatching { loadPlans(captured) }.getOrElse { CompletableFuture.failedFuture(it) }
            .thenApplyAsync({ saved -> civsPlanBoardSnapshot(captured, saved) }, executor)
            .thenCompose { snapshot ->
                tasks.callSync(token) {
                    synchronized(monitor) {
                        val latest = currentCity(cityId)
                        if (closed || pending[cityId] !== request || latest == null || latest.pendingDeletion != null ||
                            civsPlanBoardLayoutKey(latest) != key) throw CivsRejection("plan-board-stale")
                        cache[cityId] = snapshot
                    }
                    snapshot
                }
            }
        request.completion.whenComplete { value, failure ->
            finish(request, value as? CivPlanBoardSnapshot, failure)
        }
        return request.result
    }

    /** Main reload/deletion fences even a replacement city with identical geometry and UUID. */
    fun retain(cityIds: Set<UUID>) = synchronized(monitor) {
        cache.keys.retainAll(cityIds)
        pending.values.filter { it.cityId !in cityIds }.forEach {
            pending.remove(it.cityId, it)
            it.result.completeExceptionally(CivsRejection("plan-board-stale"))
        }
    }

    private fun finish(request: Request, snapshot: CivPlanBoardSnapshot?, failure: Throwable?) {
        synchronized(monitor) { pending.remove(request.cityId, request); accepted -= request }
        if (failure == null) request.result.complete(requireNotNull(snapshot))
        else request.result.completeExceptionally(failure)
    }

    override fun close() {
        synchronized(monitor) {
            if (closed) return
            closed = true
            cache.clear()
            pending.values.forEach { it.result.completeExceptionally(CivsRejection("not-ready")) }
            pending.clear()
        }
    }

    /** Includes plan reads and scheduled publication, even after caller futures were failed on close. */
    fun drained(): CompletableFuture<Void> = synchronized(monitor) {
        CompletableFuture.allOf(*accepted.map { it.completion.handle { _, _ -> Unit } }.toTypedArray())
    }

    companion object { private const val MAX_PENDING = 2 }
}
