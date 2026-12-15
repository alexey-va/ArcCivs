package ru.arc.civs

import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

internal class CivsCityPlans(
    private val authority: CivsService,
    private val records: CivsCityRecords,
    private val tasks: LifecycleTaskScope,
    private val store: CivsStore,
    private val executor: Executor,
    private val roadMaintenance: CivsRoadMaintenance,
) {
    /** Access and upkeep depend on geometry and pending construction, never on worker/stock revisions. */
    private data class RetainedInputs(val cityId: UUID, val owner: UUID, val name: String, val worldId: UUID,
        val center: CivPosition, val radius: Int, val style: String, val buildings: List<CivBuilding>,
        val constructionId: UUID?, val constructionBuilding: UUID?, val plannedBuilding: CivBuilding?, val deferredPlans: List<CivBuilding>,
        val queue: List<UUID>?, val controls: List<CivControlPlacement>?, val deletion: CivDeletion?,
        val autonomous: Boolean, val layoutHalfWidth: Int?, val adopted: CivSettlementPlan?,
        val discoveries: Set<CivResearchId>, val overrides: Map<String, CivRoadRouteOverride>?) {
        companion object {
            fun from(city: Settlement) = RetainedInputs(city.id, city.owner, city.name, city.worldId,
                city.center, city.radius, city.style, city.buildings, city.construction?.id,
                city.construction?.buildingId, city.construction?.plannedBuilding, city.deferredConstruction?.mapNotNull(CivConstruction::plannedBuilding).orEmpty(),
                city.constructionQueue,
                city.pendingControls, city.pendingDeletion, city.autonomy != null, city.autonomy?.layoutHalfWidth,
                city.autonomy?.plan, city.research?.completed.orEmpty(), city.roadRouteOverrides)
        }
    }

    /** Detached projections of the existing saved terrain routes. */
    private data class RetainedRoutes(val inputs: RetainedInputs, val columns: Set<Pair<Int, Int>>,
        val courierRoads: CivsPaths.RetainedRoads,
        val generation: Long, val epoch: Long, val access: CivAutonomousAccess, val upkeep: CivRoadUpkeepNetwork) {
        fun matches(city: Settlement): Boolean = inputs.worldId == city.worldId && civsSameBuildingLayout(inputs.buildings, city.buildings) &&
            inputs.overrides == city.roadRouteOverrides
        fun matchesAccess(city: Settlement, generation: Long, epoch: Long): Boolean =
            this.generation == generation && this.epoch == epoch && inputs == RetainedInputs.from(city)
    }
    private data class RetainedSources(val ids: List<UUID>, val generation: Long, val epoch: Long,
        val sources: List<CivRetainedPlanSource>)
    private val retainedRoutes = mutableMapOf<UUID, RetainedRoutes>()
    private val retainedSources = mutableMapOf<UUID, RetainedSources>()
    private val upkeepRefreshes = mutableMapOf<UUID, Long>()
    private val routeChunkPositions = mutableMapOf<UUID, List<CivPosition>>()
    private var retainedEpoch = 0L

    internal data class InitialMineBuildingIdentity(val building: UUID, val type: BuildingType, val level: Int, val schematic: String,
        val anchor: CivPosition, val rotation: Int, val bounds: CivBox, val entrance: CivPosition)
    internal data class InitialMineKey(val city: UUID, val owner: UUID, val world: UUID, val plan: UUID,
        val current: InitialMineBuildingIdentity, val sources: List<InitialMineBuildingIdentity>)
    internal data class InitialMineProof(val key: InitialMineKey, val cuts: Map<CivPosition, String>)
    private val initialMines = mutableMapOf<UUID, List<InitialMineProof>>()

    private fun initialMineIdentity(building: CivBuilding) = InitialMineBuildingIdentity(building.id, building.type,
        building.level, building.schematicId, building.anchor, building.rotation, building.bounds, building.entrance)

    private fun initialMineKey(city: Settlement, building: CivBuilding): InitialMineKey {
        val current = initialMineIdentity(building)
        // The retained construction capture may predate an upgrade. Only accepted ACTIVE predecessors are source owners;
        // their procedural cursor is not construction authority and ordinary mining does not change this cache key.
        val saved = city.minePlans?.get(building.id.toString())
        val historical = saved?.takeIf { CivsMineProgress.validLevels(building, it) }?.levels.orEmpty()
            .filter { it.building.phase == BuildingPhase.ACTIVE }.sortedBy { it.building.level }
            .map { initialMineIdentity(it.building) }
        return InitialMineKey(city.id, city.owner, city.worldId, CivsWarehouseRefit.retainedPlanId(building),
            current, listOf(current) + historical)
    }

    private fun initialMineBuildings(city: Settlement) = city.buildings.filter {
        it.phase == BuildingPhase.ACTIVE && it.type == BuildingType.QUARRY &&
            (city.inventory != null || CivsAutonomousWorksites.supports(city, it))
    }

    private fun initialMineKeys(city: Settlement) = initialMineBuildings(city).map { initialMineKey(city, it) }

    fun initialMinesUnchanged(before: Settlement?, after: Settlement): Boolean =
        before != null && initialMineKeys(before) == initialMineKeys(after)

    /** Only the current shallow mouth; control/production changes never rewrite the retained capture. */
    fun initialMineBlock(city: Settlement, building: CivBuilding, point: CivPosition, before: String): Boolean {
        if (building.phase != BuildingPhase.ACTIVE || building.type != BuildingType.QUARRY) return false
        val key = initialMineKey(city, building)
        return initialMines[city.id]?.any { it.key == key && it.cuts[point] == before } == true
    }

    /** Detached projection only. Store IO and schematic-local geometry never run from a work pulse. */
    fun prepareInitialMines(city: Settlement): CompletableFuture<List<InitialMineProof>> {
        val buildings = initialMineBuildings(city)
        require(buildings.size <= CivsRules.MAX_SITES)
        val plans = buildings.map { building ->
            store.loadPlan(CivsWarehouseRefit.retainedPlanId(building)).thenApplyAsync({ plan ->
                val key = initialMineKey(city, building)
                if (plan == null || plan.id != key.plan || plan.cityId != city.id || plan.worldId != city.worldId ||
                    plan.building.phase !in setOf(BuildingPhase.CONSTRUCTING, BuildingPhase.ACTIVE) ||
                    initialMineIdentity(plan.building) !in key.sources) return@thenApplyAsync null
                val mine = CivsMinePlan.forBuilding(building) ?: return@thenApplyAsync null
                if (mine.version != 7) return@thenApplyAsync null
                val targets = CivsMineOpening.positions(building).toSet()
                // Construction applies terrain first; the authored schematic has the final word at an overlap.
                val cuts = buildMap {
                    for (cell in plan.terrain?.blocks.orEmpty()) if (cell.position in targets) put(cell.position, cell.after)
                    for (cell in plan.blocks) if (cell.position in targets) put(cell.position, cell.after)
                }
                InitialMineProof(key, cuts)
            }, executor)
        }
        return CompletableFuture.allOf(*plans.toTypedArray()).thenApply { plans.mapNotNull { it.join() } }
    }

    fun publishInitialMines(city: UUID, proofs: List<InitialMineProof>) {
        if (proofs.isEmpty()) initialMines.remove(city) else initialMines[city] = proofs
    }

    fun forestryPath(worldId: UUID, x: Int, z: Int): Boolean =
        retainedRoutes.values.any { it.inputs.worldId == worldId && (x to z) in it.columns }
    fun forestryRoute(cityId: UUID): Set<Pair<Int, Int>> = retainedRoutes[cityId]?.columns.orEmpty()
    fun courierRoads(city: Settlement): CivsPaths.RetainedRoads =
        retainedRoutes[city.id]?.takeIf { it.matches(city) }?.courierRoads ?: CivsPaths.RetainedRoads.UNPUBLISHED
    fun chunkPositions(cityId: UUID): List<CivPosition> = routeChunkPositions[cityId].orEmpty()
    fun clear() { retainedEpoch++; retainedRoutes.clear(); retainedSources.clear(); routeChunkPositions.clear(); initialMines.clear() }
    fun remove(cityId: UUID) {
        retainedEpoch++; retainedRoutes.remove(cityId); retainedSources.remove(cityId)
        routeChunkPositions.remove(cityId); initialMines.remove(cityId)
    }

    private fun retainedIds(city: Settlement): List<UUID> {
        require(city.buildings.size <= CivsRules.MAX_SITES)
        return city.buildings.filter { it.phase == BuildingPhase.ACTIVE }.map(CivsWarehouseRefit::retainedPlanId)
    }

    private fun prepareRetained(city: Settlement, loading: CompletableFuture<RetainedSources>): CompletableFuture<RetainedRoutes> {
        val inputs = RetainedInputs.from(city)
        val prior = retainedRoutes[city.id]
        val priorSources = retainedSources[city.id]
        val result = authority.tracked<RetainedRoutes>()
        loading.thenApplyAsync({ sources ->
            // A full journal read for a building audit need not reconstruct the paid street network.
            // The comparison includes every retained capture, its change generation and lifecycle epoch.
            if (prior != null && prior.inputs == inputs && sources == priorSources) return@thenApplyAsync sources to prior
            city.buildings.filter { it.phase == BuildingPhase.ACTIVE && it.warehouseCaptureId != null }.forEach { building ->
                val source = sources.sources.singleOrNull { it.id == building.warehouseCaptureId }
                require(source != null && CivsWarehouseRefit.supported(source.building) &&
                    source.building.warehouseCaptureId == source.id &&
                    source.building.copy(control = building.control, production = building.production) == building) {
                    "Warehouse retained capture does not match its building"
                }
            }
            val access = CivAutonomousAccess.fromSources(city, sources.sources)
            val upkeep = CivsRoadMaintenance.prepare(city, access)
            val routes = RetainedRoutes(inputs,
                access.routes.values.asSequence().flatten().mapTo(hashSetOf()) { it.x to it.z },
                CivsPaths.RetainedRoads.from(city, access), sources.generation, sources.epoch, access, upkeep)
            sources to routes
        }, executor).whenCompleteSync(tasks) { captured, failure ->
            if (result.isDone) return@whenCompleteSync
            if (records.closed) result.completeExceptionally(CivsRejection("not-ready"))
            else if (failure != null) result.completeExceptionally(failure)
            else {
                val (sources, routes) = requireNotNull(captured)
                if (records.cities[city.id]?.let {
                    routes.matchesAccess(it, store.planGeneration(sources.ids), retainedEpoch)
                } == true) {
                    if (retainedRoutes[city.id] !== routes) {
                        retainedSources[city.id] = sources
                        retainedRoutes[city.id] = routes
                        val columns = routes.columns
                        routeChunkPositions[city.id] = if (columns.isEmpty()) emptyList() else listOf(
                            CivPosition(columns.minOf { it.first }, city.center.y, columns.minOf { it.second }),
                            CivPosition(columns.maxOf { it.first }, city.center.y, columns.maxOf { it.second }))
                    }
                    roadMaintenance.publish(city, routes.upkeep)
                }
                result.complete(routes)
            }
        }
        return result
    }

    /** Callers needing exact construction before-images still receive the complete validated journals. */
    fun loadAutonomousPlans(city: Settlement): CompletableFuture<List<CivPlacementPlan>> {
        val ids = retainedIds(city)
        val generation = store.planGeneration(ids)
        val epoch = retainedEpoch
        val plans = store.loadPlans(ids)
        val loading = plans.thenApplyAsync({ saved ->
            RetainedSources(ids, generation, epoch, saved.map(CivRetainedPlanSource::from))
        }, executor)
        return prepareRetained(city, loading).thenApply {
            if (epoch != retainedEpoch || generation != store.planGeneration(ids)) throw CivsRejection("stale-development")
            plans.join() // Successful preparation already consumed this completed read.
        }
    }

    fun loadAutonomousAccess(city: Settlement): CompletableFuture<CivAutonomousAccess> =
        loadRetainedRoutes(city).thenApply { it.access }

    /** Called on a geometry-preserving publication. Recipes still change the exact source
     * carried by a repair, and a queued upgrade temporarily withdraws shared crossings. */
    fun refreshUpkeep(previous: Settlement, city: Settlement): CompletableFuture<CivAutonomousAccess>? {
        if (city.autonomy == null || city.pendingDeletion != null ||
            previous.buildings == city.buildings &&
            previous.constructionQueue.isNullOrEmpty() == city.constructionQueue.isNullOrEmpty()) return null
        val epoch = retainedEpoch
        if (upkeepRefreshes.put(city.id, epoch) == epoch) return null
        val result = authority.tracked<CivAutonomousAccess>()
        fun finish(routes: RetainedRoutes?, failure: Throwable?) {
            upkeepRefreshes.remove(city.id, epoch)
            if (failure != null) result.completeExceptionally(failure)
            else result.complete(requireNotNull(routes).access)
        }
        fun refresh(snapshot: Settlement) {
            val loading = try { loadRetainedRoutes(snapshot) } catch (failure: Exception) {
                finish(null, failure)
                return
            }
            loading.whenCompleteSync(tasks) { routes, failure ->
                val latest = records.cities[city.id]
                // A second queue edit can invalidate a pending projection even if the queue
                // stays nonempty. Coalesce edits into one fresh snapshot, never a tick retry.
                if (!result.isDone && failure == null && !records.closed && retainedEpoch == epoch && latest?.autonomy != null &&
                    latest.pendingDeletion == null && latest !== snapshot && routes?.inputs != RetainedInputs.from(latest)) {
                    refresh(latest)
                } else finish(routes, failure)
            }
        }
        refresh(city)
        return result
    }

    private fun loadRetainedRoutes(city: Settlement): CompletableFuture<RetainedRoutes> {
        if (records.closed) return CompletableFuture.failedFuture(CivsRejection("not-ready"))
        val retained = retainedSources[city.id]
        val retainedGeneration = store.planGeneration(retained?.ids.orEmpty())
        val cached = retainedRoutes[city.id]?.takeIf { routes -> routes.matchesAccess(city, retainedGeneration, retainedEpoch) &&
            records.cities[city.id]?.let { routes.matchesAccess(it, retainedGeneration, retainedEpoch) } == true
        }
        if (cached != null) {
            // A repeated grade-refresh receipt still owns its wait; publish the same network without rebuilding it.
            roadMaintenance.publish(city, cached.upkeep)
            return CompletableFuture.completedFuture(cached)
        }
        val ids = retainedIds(city)
        val generation = store.planGeneration(ids)
        val epoch = retainedEpoch
        val sources = retained?.takeIf { it.ids == ids && it.generation == generation && it.epoch == epoch }
        if (sources != null) return prepareRetained(city, CompletableFuture.completedFuture(sources))
        // Project each read immediately. allOf must not keep every full building's block graph alive.
        val loading = ids.map(store::loadRetainedPlanSource)
        return prepareRetained(city, CompletableFuture.allOf(*loading.toTypedArray()).thenApply {
            RetainedSources(ids, generation, epoch, loading.mapNotNull { it.join() })
        })
    }

    fun loadVegetationPlans(city: Settlement): CompletableFuture<CivVegetationPlanCapture> {
        val ids = retainedIds(city)
        val generation = store.planGeneration(ids)
        val epoch = retainedEpoch
        return loadAutonomousPlans(city).thenApply { plans ->
            CivVegetationPlanCapture(plans) {
                !records.closed && epoch == retainedEpoch && generation == store.planGeneration(ids)
            }
        }
    }

    /** Reuse the sealed projection for a fresh receipt; a restarted server reopens the retained plan journals. */
    fun verifyHallCaptures(tx: CivInventoryTransaction, replay: Boolean = false): CompletableFuture<Unit> {
        val upkeep = requireNotNull(tx.upkeep?.work?.upkeep)
        val before = requireNotNull(tx.upkeep).before(tx.after)
        fun verifyColumn(routes: RetainedRoutes, upkeep: CivRoadUpkeep) {
            val access = routes.access
            val ground = CivsRoadGrounds.needsProof(before, upkeep)
            if (ground) require(CivsRoadGrounds.current(before, access, upkeep))
            val shared = CivsGateSharedApproaches.repair(before, upkeep)
            if (upkeep.forkPartner != null) {
                require(routes.epoch == retainedEpoch && routes.generation == store.planGeneration(retainedIds(before)))
                require(CivsRoadFork.current(before, access, routes.upkeep, upkeep))
            } else if (upkeep.preparedCap) {
                val route = requireNotNull(upkeep.route)
                val capture = requireNotNull(access.sharedRoadCaptures[upkeep.source.id])
                require(access.routes[upkeep.source.id] == route && upkeep.floor in capture.preparedFor(route))
            } else if (shared != null) {
                require(CivsGateSharedApproaches.current(before, shared, access))
                upkeep.wallCleanup?.let { cleanup ->
                    require(cleanup.authored in requireNotNull(access.sharedRoadCaptures[upkeep.source.id]).pavement)
                }
            } else if (upkeep.hall != null) {
                val proof = requireNotNull(upkeep.hall)
                require(access.hallApproach(before, proof)?.surfaces?.get(upkeep.floor) == upkeep.after)
            } else require(ground || tx.upkeep?.work?.upkeep?.stairRow != null)
        }
        fun verify(routes: RetainedRoutes) {
            val row = upkeep.stairRow ?: return verifyColumn(routes, upkeep)
            // A new plan may have claimed one shoulder or changed a crossing since selection.
            require(routes.epoch == retainedEpoch && routes.generation == store.planGeneration(retainedIds(before)))
            require(routes.upkeep.matches(before))
            if (row.retiredGrade != null) {
                // Only a freshly projected, unshared, fully retained strip can retire an old grade.
                require(routes.upkeep.jobs.any { it.stairRow?.retiredGrade != null && it == upkeep })
                return
            }
            if (!row.fullDescent && upkeep.measuredDescent() != null) {
                // A sealed first row from before full descents can no longer be offered
                // by the scheduler. Recheck its exact wings and original owners just
                // like an already paid single column, including every shared approach.
                upkeep.validated(before)
                verifyColumn(routes, upkeep.copy(stairRow = null))
                return
            }
            require(routes.upkeep.stairRows?.at(upkeep.floor) == upkeep.copy(waitingBatch = null))
            if (row.turnFlight) {
                val turn = CivsRoadTurnFlight.checked(upkeep, before.style)
                val route = requireNotNull(upkeep.route)
                val capture = requireNotNull(routes.access.sharedRoadCaptures[upkeep.source.id])
                require(routes.access.routes[upkeep.source.id] == route && capture.preparedFor(route).containsAll(turn.signed))
                return
            }
            if (upkeep.routeOverride != null) verifyColumn(routes, upkeep.copy(stairRow = null))
            else for (lane in row.lanes(upkeep)) verifyColumn(routes, lane.copy(waitingBatch = upkeep.waitingBatch))
        }
        val generation = store.planGeneration(retainedSources[before.id]?.ids.orEmpty())
        val cached = retainedRoutes[before.id]?.takeIf { it.matchesAccess(before, generation, retainedEpoch) }
        if (!replay || upkeep.stairRow == null || upkeep.stairRow.retiredGrade != null) {
            if (cached != null) return try { verify(cached); CompletableFuture.completedFuture(Unit) }
                catch (failure: IllegalArgumentException) { CompletableFuture.failedFuture(failure) }
            return loadRetainedRoutes(before).thenApply(::verify)
        }
        val routes = cached?.let { CompletableFuture.completedFuture(it) } ?: loadRetainedRoutes(before)
        return routes.thenCompose { current ->
            if (current.upkeep.stairRows?.at(upkeep.floor) == upkeep.copy(waitingBatch = null)) {
                verify(current)
                return@thenCompose CompletableFuture.completedFuture(Unit)
            }
            // A restart can straddle the change of hall axis or street priority.
            // Reopen the previous projection off-thread, then verify the exact
            // centre, wings, generation and every original witness as usual.
            val result = authority.tracked<Unit>()
            CompletableFuture.supplyAsync({ CivsRoadMaintenance.formerRows(before, current.access) }, executor)
                .whenCompleteSync(tasks) { former, failure ->
                    if (result.isDone) return@whenCompleteSync
                    if (records.closed) result.completeExceptionally(CivsRejection("not-ready"))
                    else if (failure != null) result.completeExceptionally(failure)
                    else runCatching { verify(current.copy(upkeep = requireNotNull(former))) }
                        .fold(result::complete, result::completeExceptionally)
                }
            result
        }
    }

    /** Queued upgrade captures are exact future geometry, never retained built access roads. */
    fun loadPlanBoardPlans(city: Settlement): CompletableFuture<List<CivPlacementPlan>> {
        require(city.constructionQueue.orEmpty().size <= CivsRules.MAX_SITES)
        val upgrades = city.constructionQueue.orEmpty().mapNotNull(city::building)
            .filter { it.phase == BuildingPhase.ACTIVE && city.constructionOrder(it.id) == null }.map { store.loadPlan(queuedDesignId(it)) }
        val active = loadAutonomousPlans(city)
        return active.thenCombineAsync(CompletableFuture.allOf(*upgrades.toTypedArray()), { retained, _ ->
            retained + upgrades.mapNotNull { it.join() }
        }, executor)
    }

}
