package ru.arc.civs

import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.plugin.Plugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.ScheduledTask
import ru.arc.core.whenCompleteSync
import ru.arc.paper.api.ArcSchematicBlock
import ru.arc.paper.api.ArcSchematicException
import ru.arc.paper.api.ArcSchematicFailure
import ru.arc.paper.api.ArcSchematicOperation
import ru.arc.paper.api.ArcSchematicSnapshot
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.logging.Level

internal val CivConstruction.earthworkPause: Boolean
    get() = phase == ConstructionPhase.PAUSED && (failure == "world-changed" || failure == "platform-edge-obstructed")

/** Main-thread construction queue, native-write fences and captured batch lifecycle. */
internal class CivsConstructionRuntime(
    private val plugin: Plugin,
    private val tasks: LifecycleTaskScope,
    private val world: CivsWorld,
    private val blueprints: CivsBlueprints,
    private val store: CivsStore,
    private val executor: Executor,
    private val physics: CivsPhysics,
    private val storage: CivsStorage,
    private val citizens: CivsCitizens,
    private val footTraffic: CivsFootTraffic,
    private val settlements: () -> Map<UUID, Settlement>,
    private val busy: Set<UUID>,
    private val unhealthy: Set<UUID>,
    private val ready: () -> Boolean,
    private val isClosed: () -> Boolean,
    private val settlementActive: (Settlement) -> Boolean,
    private val afterCityAvailable: (UUID, () -> CompletableFuture<Settlement>) -> CompletableFuture<Settlement>,
    private val mutate: (UUID, (Settlement) -> Settlement) -> CompletableFuture<Settlement>,
    private val activateBuilding: (Settlement, CivBuilding) -> CompletableFuture<Unit>,
    private val payBatch: (Settlement, CivConstruction, Map<String, Long>) -> CompletableFuture<Settlement>,
    private val updateHealth: () -> Unit,
    private val clock: () -> Long,
    private val handoffHallControl: (Settlement, CivConstruction) -> CompletableFuture<Settlement> = { _, _ ->
        CompletableFuture.failedFuture(CivsRejection("not-ready"))
    },
    private val acceleratedPlacement: (Settlement) -> Boolean = { false },
    private val returnCompletedStorage: (UUID) -> Unit = {},
    private val admitQueued: (Settlement, UUID?, () -> CompletableFuture<Unit>) -> CompletableFuture<Unit> = { _, _, action -> action() },
    private val stageBatch: ((UUID, CivsBatchProgress) -> CompletableFuture<Settlement>)? = null,
    private val onMushroomCut: (UUID) -> Unit = {},
) : AutoCloseable {
    private val cities get() = settlements()
    fun supportsStreetRows() = storage.platformEdgePersistenceSupported()
    private val closed get() = isClosed()
    private class PreparedPlan(val capture: CivsBlueprints.Capture, order: CivConstruction) {
        val plan = capture.plan
        private val batchConfig = order.batches
        private val usesMaterialPayment = order.payment != null

        init {
            require(plan.blocks.size in 1..CivsStore.MAX_PLAN_BLOCKS) { "Invalid construction plan size" }
        }

        val cacheWeight = plan.cacheWeight()
        val batches = batchConfig?.let { civsConstructionBatches(plan, order) }
        private val cellIndices = buildMap(plan.blocks.size) {
            for (index in plan.blocks.indices) put(plan.blocks[index].position, index)
        }
        val retainedContainers = plan.blocks.asSequence().filter(::civsRetainedContainer).map(CivPlanBlock::position).toHashSet()
        val roadSurfaces = plan.terrain?.preparedRouteSurfaces()?.mapTo(hashSetOf(), CivPlanBlock::position).orEmpty()

        fun matches(current: CivPlacementPlan, order: CivConstruction) =
            plan === current && batchConfig == order.batches && usesMaterialPayment == (order.payment != null)

        fun cell(position: CivPosition): CivPlanBlock? = cellIndices[position]?.let { plan.blocks[it] }

        fun cells(batch: CivBuildBatch?): List<CivPlanBlock> {
            if (batch == null || batch.preparation) return civsBatchBlocks(plan, batch)
            // Authored rows and pairs cover at most 16 positions, and legacy tiles at most 256.
            val indices = mutableListOf<Int>()
            for (y in batch.minimum.y..batch.maximum.y)
                for (z in batch.minimum.z..batch.maximum.z)
                    for (x in batch.minimum.x..batch.maximum.x)
                        cellIndices[CivPosition(x, y, z)]?.let(indices::add)
            indices.sort() // Preserve the accepted plan order for world validation and physics.
            return indices.map { plan.blocks[it] }
        }
    }

    private class PlacementAccess(val prepared: PreparedPlan, val materials: Map<CivPosition, Material>,
                                  val containersChanged: Boolean, val physicsCells: List<CivPlanBlock>,
                                  val batch: CivBuildBatch?, val nextWorkplace: CivPosition?) {
        val plan get() = prepared.plan
        val cutMushroom = physicsCells.any(::civsMushroomCut)
        var repairing = false
        var feedbackFailed = false
        var builderWait: BuilderWait? = null
        var yieldRequested = false
        var nativeFinished = false
        var progressRetry: ScheduledTask? = null
        fun covers(position: CivPosition): Boolean {
            if (!repairing) return position in materials
            val box = plan.building.bounds
            return position.x.toLong() in (box.min.x.toLong() - 1)..(box.max.x.toLong() + 1) &&
                position.y.toLong() in (box.min.y.toLong() - 1)..(box.max.y.toLong() + 1) &&
                position.z.toLong() in (box.min.z.toLong() - 1)..(box.max.z.toLong() + 1)
        }
    }
    private data class BuilderWait(val orderId: UUID, val batch: Int, val since: Long) {
        fun matches(order: CivConstruction?): Boolean =
            order?.id == orderId && order.workDone == batch &&
                (order.payment == null || order.payment.reservedBatch == batch)
    }
    private data class ConstructionFocus(val orderId: UUID, val position: CivPosition, val tick: Int)
    private data class ConstructionSupplyNeed(val orderId: UUID, val batch: Int, val materials: Map<String, Long>)
    private data class RecoveredPlacement(val snapshot: ArcSchematicSnapshot, val access: PlacementAccess,
        val validationPlan: CivPlacementPlan)
    private val placing = mutableSetOf<UUID>()
    private val placementRuns = mutableMapOf<UUID, UUID>()
    private val placementAccess = mutableMapOf<UUID, PlacementAccess>()
    // Keep only recent active orders. The store can replace a loaded plan, even under the same ID.
    private val preparedPlans = CivsPlanCache(PreparedPlan::cacheWeight)
    private val constructionFocus = mutableMapOf<UUID, ConstructionFocus>()
    private val constructionSupplyNeeds = mutableMapOf<UUID, ConstructionSupplyNeed>()
    private val constructionSites = mutableMapOf<UUID, CompletableFuture<CivConstructionSite>>()
    private val operations = mutableMapOf<UUID, ArcSchematicOperation>()
    private val terraformOperations = mutableMapOf<UUID, CompletableFuture<Unit>>()
    private val yieldedBuilderWaits = mutableMapOf<UUID, BuilderWait>()
    private val placementWaits = mutableMapOf<UUID, QueueWait>()
    private data class BlockedEdge(val order: UUID, val batch: Int, val obstacle: String) {
        fun matches(current: CivConstruction?) = current?.id == order && current.workDone == batch &&
            current.phase == ConstructionPhase.PAUSED && current.failure == "platform-edge-obstructed"
    }
    // At most one observation per city. Never retain the exception, block, world or a worker.
    private val blockedEdges = mutableMapOf<UUID, BlockedEdge>()
    // The order ID survives a change of hold. Only retry the exact pause we observed.
    private val legacyPlacementRetries = mutableMapOf<UUID, CivConstruction>()
    private val worldWaits = setOf("chunk-unloaded", "chunks-unloaded", "world-unavailable", "world-busy",
        "chunk-unavailable", "chunk-capacity")
    private val materialTurns = CivsCityTurns()
    private var placementCursor = 0
    private data class QueueWait(val reason: String, val retryAt: Long, val delay: Long = 5_000L,
        val stage: String? = null, val roadsYieldAt: Long? = null, val searchDelay: Long? = null)
    private val queueFailures = mutableMapOf<UUID, MutableMap<UUID, QueueWait>>()
    // A completion releases only the admission created for its own activation.
    private class QueueAdmission
    private val queuedAdmissions = mutableMapOf<UUID, QueueAdmission>()
    private val queueTurns = CivsCityTurns()

    val activeCount: Int get() = placing.size
    fun isPlacing(cityId: UUID): Boolean = cityId in placing
    /** Before the captured batch is ready its exact native footprint is still unknown. */
    fun holdsAccessRepairCell(cityId: UUID, position: CivPosition): Boolean =
        cityId in placing && placementAccess[cityId]?.covers(position) != false
    fun focus(cityId: UUID, orderId: UUID): CivPosition? =
        constructionFocus[cityId]?.takeIf { it.orderId == orderId }?.position

    fun supplyNeed(city: Settlement): Map<String, Long>? = constructionSupplyNeeds[city.id]?.takeIf {
        it.orderId == city.construction?.id && it.batch == city.construction?.workDone
    }?.materials

    fun materialsChanged(cityId: UUID) {
        materialTurns.clear(cityId)
        queueFailures[cityId]?.values?.removeIf { it.reason == "materials-required" }
    }
    fun queueFailure(cityId: UUID, buildingId: UUID?): String? =
        queueFailures[cityId]?.get(buildingId)?.reason
    fun clearQueueFailure(cityId: UUID, buildingId: UUID) { queueFailures[cityId]?.remove(buildingId) }
    fun clearQueueFailures() { queueFailures.clear() }
    fun resetSites() {
        constructionSites.clear()
        preparedPlans.clear()
        constructionSupplyNeeds.clear()
        queuedAdmissions.clear()
        materialTurns.clear()
        queueTurns.clear()
    }

    fun loadLegacyRetries(records: Collection<Settlement>) {
        blockedEdges.clear()
        legacyPlacementRetries.clear()
        for (city in records) {
            val order = city.construction ?: continue
            if (order.phase == ConstructionPhase.PAUSED && (order.failure == "placement-failed" ||
                order.failure in worldWaits || CivsStreetStairs.retryDeck(city, order) ||
                CivsStreetStairs.checkPausedVerge(city, order) || canCheckPausedEarthwork(city, order)))
                legacyPlacementRetries[city.id] = order
        }
    }

    fun retain() {
        blockedEdges.entries.removeIf { (id, edge) -> !edge.matches(cities[id]?.construction) }
        legacyPlacementRetries.entries.removeIf { (cityId, order) -> cities[cityId]?.construction != order }
        constructionFocus.entries.removeIf { (cityId, focus) -> cities[cityId]?.construction?.id != focus.orderId }
        constructionSupplyNeeds.entries.removeIf { (cityId, needs) -> cities[cityId]?.construction?.id != needs.orderId }
        preparedPlans.removeIf { cityId, prepared -> cities[cityId]?.construction?.id != prepared.plan.id }
        constructionSites.keys.retainAll(cities.values.mapNotNull { it.construction?.id }.toSet())
        yieldedBuilderWaits.entries.removeIf { (cityId, wait) -> !wait.matches(cities[cityId]?.construction) }
        val at = now()
        placementWaits.values.removeIf { it.retryAt <= at }
        queueFailures.entries.removeIf { (id, waits) ->
            waits.keys.retainAll(cities[id]?.constructionQueue.orEmpty())
            waits.isEmpty()
        }
    }

    /** The head of the queue may be blocked before a construction order even exists. */
    fun stallDebug(city: Settlement, at: Long): Map<String, Any?> {
        val order = city.construction
        val head = city.constructionQueue?.firstOrNull()
        val wait = head?.let { queueFailures[city.id]?.get(it) }
        val target = order?.plannedBuilding ?: (order?.buildingId ?: head)?.let(city::building)
        return mapOf("target" to target?.type, "phase" to order?.phase,
            "placed" to order?.blocksPlaced, "total" to order?.blocksRequired,
            "edge_obstacle" to blockedEdges[city.id]?.takeIf { it.matches(order) }?.obstacle,
            "failure" to civsDebugCode(order?.failure), "queued" to city.constructionQueue.orEmpty().size,
            "queue_stage" to civsDebugCode(wait?.stage), "queue_reason" to civsDebugCode(wait?.reason),
            "queue_in_flight" to (city.id in queuedAdmissions),
            "queue_retry_in_ms" to wait?.let { (it.retryAt - at).coerceAtLeast(0) },
            "pending" to (city.id in operations || city.id in terraformOperations),
            "placing" to (city.id in placing), "needs_supply" to !supplyNeed(city).isNullOrEmpty())
    }

    fun debug(city: Settlement): Map<String, Any?> {
        val order = city.construction
        return mapOf("city" to city.id, "revision" to city.revision, "busy" to (city.id in busy),
            "unhealthy" to (city.id in unhealthy), "placing" to (city.id in placing),
            "operation_pending" to (city.id in operations || city.id in terraformOperations),
            "yielded_for_builder" to (city.id !in placing && yieldedBuilderWaits[city.id]?.matches(order) == true),
            "terrain_batch" to (placementAccess[city.id]?.batch?.preparation == true),
            "native_run" to placementRuns[city.id],
            "focus" to constructionFocus[city.id]?.position,
            "supply_need" to constructionSupplyNeeds[city.id]?.materials?.entries?.take(8)?.associate { it.toPair() },
            "queue_total" to city.constructionQueue.orEmpty().size, "queue" to city.constructionQueue.orEmpty().take(8),
            "queue_waits" to city.constructionQueue.orEmpty().take(8).mapNotNull { id ->
                queueFailures[city.id]?.get(id)?.let { wait ->
                    mapOf("building" to id, "reason" to wait.reason, "stage" to wait.stage,
                        "retry_at" to wait.retryAt, "roads_yield_at" to wait.roadsYieldAt)
                }
            },
            "deferred" to city.deferredConstruction.orEmpty().take(8).map {
                mapOf("id" to it.id, "building" to it.buildingId, "phase" to it.phase, "done" to it.workDone,
                    "blocks_placed" to it.blocksPlaced, "reserved_batch" to it.payment?.reservedBatch,
                    "reason" to (queueFailure(city.id, it.buildingId) ?: it.failure))
            },
            "order" to order?.let { mapOf("id" to it.id, "building" to it.buildingId, "phase" to it.phase,
                "done" to it.workDone, "required" to it.workRequired, "credit" to it.workCredit,
                "blocks_placed" to it.blocksPlaced, "blocks_required" to it.blocksRequired,
                "preparation_workplace" to it.preparationWorkplace,
                "failure" to it.failure, "reserved_batch" to it.payment?.reservedBatch,
                "awaiting" to it.payment?.awaiting?.entries?.take(8)?.associate { row -> row.toPair() }) })
    }

    fun permitsSchematicMutation(worldId: UUID, x: Int, y: Int, z: Int): Boolean {
        if (!ready()) return false
        val position = CivPosition(x, y, z)
        if (storage.isWorldLocked(worldId, position)) return false
        val access = placementAccess.values.firstOrNull { access ->
            access.plan.worldId == worldId && access.covers(position) &&
                (access.repairing || !access.nativeFinished && access.plan.building.bounds.contains(x, y, z))
        } ?: return false
        val city = cities[access.plan.cityId] ?: return false
        if (city.id !in placing || city.id in unhealthy || city.worldId != worldId) return false
        val targetWorld = plugin.server.getWorld(worldId) ?: return false
        if (y !in targetWorld.minHeight until targetWorld.maxHeight || !targetWorld.isChunkLoaded(x shr 4, z shr 4)) return false
        val block = targetWorld.getBlockAt(x, y, z)
        if (block.type == Material.BEDROCK) return false
        if (!access.repairing && civsInventoryHasItems(block.getState(false))) return false
        if (!access.repairing && !world.permitsWaterFoundationMutation(access.plan,
                access.prepared.cell(position) ?: return false, block)) return false
        // Preflight can precede this write by many ticks; Lands authority must still be current.
        return world.canModify(city.owner, block, if (access.repairing) block.type else access.materials.getValue(position))
    }

    fun stop(cityId: UUID): CompletableFuture<Unit> {
        val operation = operations[cityId]
        yieldedBuilderWaits.remove(cityId)
        preparedPlans.remove(cityId)
        releasePlacement(cityId) // Fence every outstanding prepare/revalidate/paste callback before cancelling native work.
        if (operation == null) return CompletableFuture.completedFuture(Unit)
        operation.cancel()
        return operation.completion.handle { _, _ -> Unit }
    }

    private fun queueWait(cityId: UUID, buildingId: UUID, reason: String, minimumDelay: Long = 5_000L,
        stage: String? = null) {
        val waits = queueFailures.getOrPut(cityId) { mutableMapOf() }
        val previous = waits[buildingId]
        val at = now()
        val busyRetry = reason == "city-busy" || reason == "world-busy"
        // A busy planner did not recheck the terrain. Keep the last survey's backoff across those denials.
        val search = reason in SITE_SEARCH_FAILURES
        val priorDelay = if (search) previous?.searchDelay else previous?.takeIf { it.reason == reason }?.delay
        val delay = ((priorDelay ?: 0L) * 2).coerceIn(minimumDelay, 60_000L)
        val searchDelay = if (search) delay else previous?.searchDelay?.takeIf { busyRetry }
        val yieldAt = previous?.roadsYieldAt?.takeIf { busyRetry } ?: (at + ROAD_WAIT_MILLIS).takeIf {
            stage == "road-maintenance" && cities[cityId]?.building(buildingId)?.phase == BuildingPhase.SITE
        }
        val retryAt = if (yieldAt != null && at < yieldAt) minOf(at + delay, yieldAt) else at + delay
        waits[buildingId] = QueueWait(reason, retryAt, delay, stage, yieldAt, searchDelay)
        if (previous?.reason != reason || previous.stage != stage) CivsDiagnostics.event("construction_queue_waiting",
            "city" to cityId, "building" to buildingId, "reason" to reason, "stage" to stage, "retry_at" to retryAt)
    }

    private fun missingRow(city: Settlement, order: CivConstruction): Boolean =
        order.phase == ConstructionPhase.WAITING_MATERIALS && order.payment?.awaiting?.let {
            CivsRules.constructionStorageInputs(city, order.buildingId, it).isNotEmpty()
        } == true

    private fun blockedOrder(city: Settlement, order: CivConstruction, target: org.bukkit.World): String? {
        if (city.pendingControls.orEmpty().any { it.buildingId == order.buildingId }) return null
        if (order.phase == ConstructionPhase.PAUSED) return order.failure
        if (missingRow(city, order)) return "materials-required"
        if (yieldedBuilderWaits[city.id]?.matches(order) == true && !citizens.constructionReady(city.id, order.id)) return "builder-unavailable"
        placementWaits[order.id]?.let { if (now() < it.retryAt) return it.reason }
        // A recovered in-progress paste must reconcile its captured row before another order can take over.
        if (order.phase == ConstructionPhase.PLACING) return null
        val entrance = order.plannedBuilding?.entrance ?: return null
        if (!target.isChunkLoaded(entrance.x shr 4, entrance.z shr 4)) return "chunk-unloaded"
        if (order.phase == ConstructionPhase.CONSTRUCTING) {
            val builders = CivsRules.constructionWorkers(city, order.buildingId)
            if (builders.isEmpty()) return "builder-required"
            val observed = citizens.residentReadFrame()
            if (builders.all { worker -> observed.rows[worker.id]?.let {
                    it.cityId == city.id && it.intent.constructionId == order.id && it.status == "route-unreachable"
                } == true }) return "route-unreachable"
        }
        return null
    }

    private fun queueCandidate(city: Settlement, at: Long): CivBuilding? {
        if (city.constructionQueue.isNullOrEmpty() || city.autonomy?.paused == true || city.pendingDeletion != null ||
            city.id in unhealthy || city.id in placing || city.id in busy || city.id in queuedAdmissions || !settlementActive(city)) return null
        val world = plugin.server.getWorld(city.worldId) ?: return null
        val active = city.construction
        if (active != null && blockedOrder(city, active, world) == null) return null
        var retry: CivBuilding? = null
        var oldest = Long.MAX_VALUE
        var unfunded: CivBuilding? = null
        for (id in city.constructionQueue) {
            val b = city.building(id) ?: continue
            if (city.pendingControls.orEmpty().any { it.buildingId == id } || !world.isChunkLoaded(b.entrance.x shr 4, b.entrance.z shr 4)) continue
            val wait = queueFailures[city.id]?.get(id)
            if (wait != null && at < wait.retryAt) continue
            val held = city.constructionOrder(id)
            if (held != null && missingRow(city, held)) {
                // A sole unfunded project still owns builder supply requests when other work has finished.
                if (active == null && unfunded == null) unfunded = b
                continue
            }
            if (wait == null) return b
            if (wait.retryAt < oldest) { oldest = wait.retryAt; retry = b }
        }
        return retry ?: unfunded
    }

    fun pulseQueue() {
        if (!ready()) return
        val at = now()
        val city = queueTurns.next(cities, at, 5_000L) { queueCandidate(it, at) != null } ?: return
        val building = queueCandidate(city, at) ?: return
        val admission = QueueAdmission()
        queuedAdmissions[city.id] = admission // Before activateBuilding can begin its asynchronous store/catalogue reads.
        val active = city.construction
        val leaving = active?.let { blockedOrder(city, it, requireNotNull(plugin.server.getWorld(city.worldId))) }
        fun start(): CompletableFuture<Unit> {
            val available = if (active == null) CompletableFuture.completedFuture(city) else mutate(city.id) { current ->
                rejectIf(leaving == null || current.construction != active || building.id !in current.constructionQueue.orEmpty() ||
                    current.id in placing || current.id in unhealthy, "stale-construction")
                CivsConstructionRules.defer(current, active)
            }
            return available.thenCompose { current ->
                if (active != null) queueWait(city.id, active.buildingId, requireNotNull(leaving), minimumDelay = 30_000L)
                rejectIf(queuedAdmissions[city.id] !== admission || !ready() || current != cities[city.id] ||
                    current.pendingDeletion != null || current.autonomy?.paused == true || current.construction != null ||
                    building.id !in current.constructionQueue.orEmpty(), "stale-construction")
                val held = current.constructionOrder(building.id)
                if (held == null) activateBuilding(current, building)
                else mutate(current.id) {
                    rejectIf(it.constructionOrder(building.id) != held, "stale-construction")
                    val resumed = CivsConstructionRules.resume(it, building.id)
                    // One durable transition resumes the capture and revalidates a formerly denied row.
                    if (held.phase == ConstructionPhase.PAUSED)
                        CivsRules.retryConstruction(resumed, resumed.owner, held.id).copy(revision = resumed.revision)
                    else resumed
                }.thenApply { Unit }
            }
        }
        val prioritySite = building.id.takeIf { active == null && building.phase == BuildingPhase.SITE &&
            queueFailures[city.id]?.get(it)?.roadsYieldAt?.let { due -> at >= due } == true }
        val attempt = runCatching { admitQueued(city, prioritySite, ::start) }.getOrElse { CompletableFuture.failedFuture(it) }
        attempt.whenCompleteSync(tasks) { _, failure ->
            if (!queuedAdmissions.remove(city.id, admission)) return@whenCompleteSync
            if (failure != null) {
                val rejection = CivsDiagnostics.rejection(failure)
                queueWait(city.id, building.id, rejection?.reason ?: "placement-failed", stage = rejection?.values?.get("stage"))
                if (rejection == null) log("start queued building ${building.id}", failure, city.id)
            } else {
                queueFailures[city.id]?.remove(building.id)
                CivsDiagnostics.event("construction_dequeued", "city" to city.id, "building" to building.id)
            }
        }
    }

    fun pulse() {
        if (!ready()) return
        yieldUnavailablePlacements()
        if (placing.size < 2) {
            val at = now()
            val city = materialTurns.next(cities, at, 5_000L) { city ->
                city.autonomy?.paused != true && city.construction?.phase == ConstructionPhase.WAITING_MATERIALS &&
                    at >= (placementWaits[city.construction.id]?.retryAt ?: 0L) && city.id !in busy && city.id !in queuedAdmissions && city.id !in unhealthy && city.pendingDeletion == null &&
                    city.id !in placing && city.pendingControls.orEmpty().none { it.buildingId == city.construction.buildingId } &&
                    plugin.server.getWorld(city.worldId)?.let { target ->
                        city.construction.plannedBuilding?.entrance?.let { target.isChunkLoaded(it.x shr 4, it.z shr 4) }
                    } == true
            }
            if (city != null) {
                val order = requireNotNull(city.construction)
                // A saved wait must first be verified against its capture, including legacy free-water requests.
                if (supplyNeed(city) != order.payment?.awaiting || !missingRow(city, order)) startPlacement(city, order)
            }
        }
        val candidates = cities.values.toList()
        val start = placementCursor
        for (offset in candidates.indices) {
            if (placing.size >= 2) break
            val index = (start + offset).mod(candidates.size)
            val city = candidates[index]
            val order = city.construction ?: continue
            if (city.autonomy?.paused == true) continue
            if (city.id in busy || city.id in queuedAdmissions || city.id in unhealthy || city.id in placing || city.pendingDeletion != null) continue
            if (city.pendingControls.orEmpty().any { it.buildingId == order.buildingId }) continue
            if (now() < (placementWaits[order.id]?.retryAt ?: 0L)) continue
            // A reloaded city sleeps until its destination chunks are already available.
            val b = order.plannedBuilding ?: continue
            val w = plugin.server.getWorld(city.worldId) ?: continue
            if (!w.isChunkLoaded(b.entrance.x shr 4, b.entrance.z shr 4)) continue
            if (order.phase == ConstructionPhase.PAUSED && legacyPlacementRetries.remove(city.id) == order) {
                if (order.failure == "protected-terrain" || order.earthworkPause) {
                    // Rebuild the current batch from the capture before releasing an ambiguous pause.
                    if (CivsStreetStairs.checkPausedVerge(city, order) || canCheckPausedEarthwork(city, order))
                        startPlacement(city, order)
                    continue
                }
                mutate(city.id) { CivsRules.retryConstruction(it, it.owner, order.id) }
                    .whenComplete { _, failure -> if (failure != null) log("resume legacy construction ${order.id}", failure, city.id) }
                continue
            }
            if (order.phase !in setOf(ConstructionPhase.READY_TO_PLACE, ConstructionPhase.PLACING)) continue
            if (yieldedBuilderWaits[city.id]?.matches(order) == true && !citizens.constructionReady(city.id, order.id)) {
                placementWaits[order.id] = QueueWait("builder-unavailable", now() + 5_000L)
                continue
            }
            placementCursor = (index + 1).mod(candidates.size)
            startPlacement(city, order)
        }
    }

    /** Observe absence through the same native gate that authorizes work. */
    private fun builderReady(cityId: UUID, order: CivConstruction, access: PlacementAccess): Boolean {
        val arrived = citizens.constructionReady(cityId, order.id)
        if (arrived) access.builderWait = null
        else if (access.builderWait == null) access.builderWait = BuilderWait(order.id, order.workDone, now())
        return arrived
    }

    private fun yieldUnavailablePlacements() {
        val time = now()
        for ((cityId, access) in placementAccess.toList()) {
            if (access.yieldRequested || access.nativeFinished) continue
            val city = cities[cityId] ?: continue
            val order = city.construction ?: continue
            if (order.phase != ConstructionPhase.PLACING) continue
            if (city.autonomy?.paused == true) {
                access.builderWait = null
            } else {
                val wait = access.builderWait ?: continue
                if (time - wait.since < BUILDER_WAIT_MILLIS || !wait.matches(order)) continue
                if (citizens.constructionReady(cityId, order.id)) {
                    access.builderWait = null
                    continue
                }
            }
            val operation = operations[cityId]
            val terrain = terraformOperations[cityId]
            if (operation?.completion?.isDone == true || terrain?.isDone == true) continue
            // The exact operation retains its slot and access until its native completion callback.
            access.yieldRequested = true
            val requested = runCatching { operation?.cancel() ?: terrain?.cancel(false) ?: false }
                .onFailure { log("yield construction ${order.id}", it, cityId) }.getOrDefault(false)
            if (!requested) {
                access.yieldRequested = false
                access.builderWait = null
            }
        }
    }

    private fun releaseYielded(cityId: UUID, order: CivConstruction, access: PlacementAccess) {
        val wait = access.builderWait
        if (wait != null) yieldedBuilderWaits[cityId] = wait
        releasePlacement(cityId)
        CivsDiagnostics.event(if (wait == null) "construction_yielded_on_pause" else "construction_yielded_for_builder",
            "city" to cityId, "order" to order.id, "batch" to order.workDone, "terrain" to (access.batch?.preparation == true))
        tasks.runLater(1) { pulse() }
    }

    /** Read once per order off-thread; retain only geometry needed to keep a builder outside future writes. */
    fun site(cityId: UUID, orderId: UUID): CivConstructionSite? {
        if (!ready()) return null
        val city = cities[cityId] ?: return null
        val order = city.construction?.takeIf { it.id == orderId } ?: return null
        val pending = loadSite(city, order)
        return if (pending.isDone && !pending.isCompletedExceptionally) pending.getNow(null) else null
    }

    /** A cold journal recovery uses the same captured geometry as the resident workplace. */
    fun verifyRoadSite(tx: CivInventoryTransaction): CompletableFuture<Unit> {
        val work = requireNotNull(tx.upkeep).work
        val batch = requireNotNull(work.upkeep?.waitingBatch)
        val order = requireNotNull(tx.after.construction)
        require(order.id == batch.orderId && order.workDone == batch.batch)
        return loadSite(tx.after, order).thenApply { site ->
            require(site.building == order.plannedBuilding && site.outside(work))
            val target = requireNotNull(work.upkeep)
            if (target.stairRow?.levelCut == true) require(CivsRoadLevelCut.checked(tx.after, target).outside(site))
            if (target.stairRow?.curb != null) require(target.stairRow.lanes(target).all { site.outside(it.floor) })
        }
    }

    private fun loadSite(city: Settlement, order: CivConstruction): CompletableFuture<CivConstructionSite> {
        val orderId = order.id
        val cityId = city.id
        return constructionSites[orderId] ?: store.loadPlan(orderId).thenApplyAsync({ plan ->
            requireNotNull(plan) { "Missing captured construction plan $orderId" }
            require(plan.id == orderId && plan.cityId == cityId && plan.worldId == city.worldId && plan.building == order.plannedBuilding)
            civsConstructionSite(plan)
        }, executor).also { load ->
            constructionSites[orderId] = load
            load.whenCompleteSync(tasks) { _, failure ->
                if (closed || constructionSites[orderId] !== load || cities[cityId]?.construction?.id != orderId) return@whenCompleteSync
                if (failure != null) {
                    log("load construction workplace $orderId", failure, cityId)
                    tasks.runLater(100) { if (constructionSites[orderId] === load) constructionSites.remove(orderId) }
                }
            }
        }
    }

    private fun canCheckPausedEarthwork(city: Settlement, order: CivConstruction): Boolean =
        order.earthworkPause && city.autonomy?.paused == false &&
            order.batches != null && order.workDone in 0 until order.workRequired && order.plannedBuilding?.type?.let {
                !it.isInfrastructure && it != BuildingType.DECORATION && it != BuildingType.PLAN_BOARD
            } == true

    private fun startPlacement(city: Settlement, order: CivConstruction) {
        val probe = order.takeIf { it.phase == ConstructionPhase.PAUSED }
        val earthworkProbe = probe?.earthworkPause == true
        val planIds = if (earthworkProbe) listOf(order.id) else emptyList()
        val planGeneration = if (earthworkProbe) store.planGeneration(planIds) else null
        fun currentProbe(current: Settlement?): Boolean {
            if (probe == null || current == null || current.construction != probe || current.pendingDeletion != null) return false
            if (!earthworkProbe) return CivsStreetStairs.checkPausedVerge(current, probe)
            return canCheckPausedEarthwork(current, probe) && current.id !in unhealthy &&
                current.owner == city.owner && current.worldId == city.worldId &&
                current.pendingControls.orEmpty().none { it.buildingId == probe.buildingId } &&
                store.planGeneration(planIds) == planGeneration
        }
        placing += city.id
        val run = UUID.randomUUID().also { placementRuns[city.id] = it }
        val retarget = civsAutonomousHallRetargetOrder(city) == order
        val finalHallBatch = retarget && order.workDone == order.workRequired - 1
        val previous = preparedPlans[city.id]
        store.loadPlan(order.id).thenCompose { plan ->
            requireNotNull(plan) { "Missing captured construction plan ${order.id}" }
            require(plan.id == order.id && plan.cityId == city.id && plan.worldId == city.worldId && plan.building == order.plannedBuilding)
            val matching = previous?.takeIf { it.matches(plan, order) }
            val capture = matching?.capture ?: CivsBlueprints.Capture(plan)
            blueprints.recoverConstruction(capture).thenApplyAsync({ snapshot ->
                val prepared = matching ?: PreparedPlan(capture, order)
                val palette = mutableMapOf<String, Material>()
                val batches = prepared.batches
                val batch = order.batches?.let { config ->
                    requireNotNull(batches)
                    require(batches.size == config.total && order.workDone in batches.indices)
                    batches[order.workDone]
                }
                val cells = prepared.cells(batch)
                if (retarget) {
                    val source = requireNotNull(city.building(order.buildingId))
                    val oldControl = requireNotNull(civsAutonomousHallOriginalControl(source, plan.building))
                    rejectIf(cells.any { it.position == oldControl }, "hall-source-overlap")
                    rejectIf(finalHallBatch && (batch == null || batch.preparation), "invalid-plan")
                }
                val materials = cells.associate { cell ->
                    val name = cell.after.substringBefore('[')
                    cell.position to palette.getOrPut(name) {
                        Material.matchMaterial(name)?.takeIf { it.isBlock } ?: throw CivsRejection("invalid-plan")
                    }
                }
                val containerTypes = setOf("minecraft:chest", "minecraft:trapped_chest", "minecraft:barrel")
                val containersChanged = cells.any { it.before != it.after &&
                    (it.before.substringBefore('[') in containerTypes || it.after.substringBefore('[') in containerTypes) }
                val access = PlacementAccess(prepared, materials.filterKeys { p ->
                    batch == null || p.x in batch.minimum.x..batch.maximum.x && p.y in batch.minimum.y..batch.maximum.y && p.z in batch.minimum.z..batch.maximum.z
                }, containersChanged, cells.filter { it.before != it.after }, batch, batches?.getOrNull(order.workDone + 1)?.workplace)
                RecoveredPlacement(snapshot, access, plan.copy(blocks = cells))
            }, executor)
        }.whenCompleteSync(tasks) { recovered, failure ->
            if (closed || placementRuns[city.id] != run) return@whenCompleteSync
            if (probe != null && !currentProbe(cities[city.id])) return@whenCompleteSync releasePlacement(city.id)
            if (failure != null) return@whenCompleteSync placementFailed(city.id, order.id, failure,
                retryAdmission = true, preparingSchematic = true, probe = probe)
            if (releasePausedPreparation(city.id)) return@whenCompleteSync
            val (snapshot, access, batchPlan) = requireNotNull(recovered)
            val plan = access.plan
            val batch = access.batch
            if (probe != null && !earthworkProbe && batch?.stair == null) {
                releasePlacement(city.id)
                return@whenCompleteSync
            }
            val terrainBatch = batch?.preparation == true
            val validation = if (earthworkProbe) {
                val terrainStart = batch?.takeUnless { it.stair != null }?.terrainStart
                    ?: return@whenCompleteSync releasePlacement(city.id)
                val edges = plan.terrain?.platformEdgeCells.orEmpty()
                val terrain = plan.terrain ?: return@whenCompleteSync releasePlacement(city.id)
                if (plan.adminPlacement) return@whenCompleteSync releasePlacement(city.id)
                if (batchPlan.blocks.none { it.position in edges }) {
                    if (probe.failure == "platform-edge-obstructed") return@whenCompleteSync releasePlacement(city.id)
                    val crossing = CivsGateCrossing.from(city, plan.building.type, terrain.route)
                        ?: return@whenCompleteSync releasePlacement(city.id)
                    if (batchPlan.blocks.none { CivsGateCrossing.seasonal(it) && crossing.covers(it.position.x, it.position.z) })
                        return@whenCompleteSync releasePlacement(city.id)
                }
                world.checkPausedEarthwork(plan, city.owner, batchPlan.blocks, terrainStart).also {
                    terraformOperations[city.id] = it
                }
            } else if (batch?.stair != null) {
                if (order.payment?.reservedBatch == order.workDone) CompletableFuture.completedFuture(Unit)
                else world.streetStep(plan, city.owner, batch.stair)
            } else if (plan.terrain?.paidGateFloors.isNullOrEmpty() && (terrainBatch || batchPlan.blocks.isEmpty()))
                CompletableFuture.completedFuture(Unit)
            else world.revalidate(batchPlan, city.owner, terrainBatch)
            preparedPlans[city.id] = access.prepared
            validation.whenCompleteSync(tasks) { _, validationFailure ->
                if (closed || placementRuns[city.id] != run) return@whenCompleteSync
                if (probe != null && !currentProbe(cities[city.id])) return@whenCompleteSync releasePlacement(city.id)
                if (validationFailure != null)
                    return@whenCompleteSync placementFailed(city.id, order.id, validationFailure, probe = probe)
                if (probe != null) {
                    val resume = runCatching {
                        prepareWhenAvailable(city.id, run) {
                            mutate(city.id) { current ->
                                rejectIf(!currentProbe(current), "stale-construction")
                                CivsRules.retryConstruction(current, current.owner, probe.id)
                            }
                        }
                    }.getOrElse { CompletableFuture.failedFuture(it) }
                    resume.whenCompleteSync(tasks) resumed@{ saved, problem ->
                        if (closed || placementRuns[city.id] != run) return@resumed
                        val rejection = problem?.let(CivsDiagnostics::rejection)
                        // A refused admission never started its write. A timeout or ambiguous result must not replay it.
                        if (problem != null && rejection?.cause is CivsStorageAdmissionRejected && currentProbe(cities[city.id]))
                            return@resumed placementFailed(city.id, order.id, problem, retryAdmission = true, probe = probe)
                        releasePlacement(city.id)
                        if (problem != null) {
                            if (rejection?.reason != "stale-construction")
                                log("resume construction ${order.id}", problem, city.id)
                        } else if (saved?.construction?.let { it.id == probe.id && it.phase != ConstructionPhase.PAUSED } == true)
                            CivsDiagnostics.event(if (earthworkProbe) "construction_earthwork_recovered" else "construction_stair_recovered",
                                "city" to city.id,
                                "order" to probe.id, "batch" to probe.workDone)
                    }
                    return@whenCompleteSync
                }
                // A finished handoff only verifies the existing barrel on retry. Its active receipt owns recovery.
                fun retryAdmission(): Boolean = !finalHallBatch || cities[city.id]?.let { current ->
                    current.construction == order && current.building(order.buildingId)?.control == plan.building.control &&
                        current.pendingControls.orEmpty().none { it.buildingId == order.buildingId }
                } == true
                runCatching {
                    if (batch?.terrainStart != null && order.phase == ConstructionPhase.WAITING_MATERIALS &&
                        order.payment?.awaiting != null) {
                        // Older routed prefixes could wait for an authored material before their empty debit was corrected.
                        prepareWhenAvailable(city.id, run) {
                            mutate(city.id) { current ->
                                rejectIf(current.construction != order || order.payment.reservedBatch != null, "stale-construction")
                                CivsRules.changed(current, current.copy(construction = order.copy(
                                    phase = ConstructionPhase.READY_TO_PLACE, payment = order.payment.copy(awaiting = null))))
                            }
                        }.whenCompleteSync(tasks) { _, clearFailure ->
                            if (closed || placementRuns[city.id] != run) return@whenCompleteSync
                            if (clearFailure != null) placementFailed(city.id, order.id, clearFailure, retryAdmission = true)
                            else {
                                releasePlacement(city.id)
                                tasks.runLater(1) { pulse() }
                            }
                        }
                        return@runCatching
                    }
                    val required = if (order.payment != null && order.payment.reservedBatch == null) when {
                        batch?.stair != null -> CivsStreetStairs.bill
                        batch?.terrainStart != null -> emptyMap()
                        else -> CivsMaterials.required(batchPlan)
                    } else null
                    if (required != null) constructionSupplyNeeds[city.id] = ConstructionSupplyNeed(order.id, order.workDone, required)
                    fun beginBatch(): CompletableFuture<Settlement> = prepareWhenAvailable(city.id, run) { current ->
                        rejectIf(current.construction?.id != order.id || current.construction.workDone != order.workDone,
                            "stale-construction")
                        if (finalHallBatch) {
                            val point = requireNotNull(plan.building.control)
                            rejectIf(current.building(order.buildingId)?.control != point ||
                                current.pendingControls.orEmpty().any { it.buildingId == order.buildingId }, "control-location-changed")
                            val native = plugin.server.getWorld(city.worldId) ?: throw CivsRejection("world-unavailable")
                            rejectIf(!native.isChunkLoaded(point.x shr 4, point.z shr 4), "chunk-unloaded")
                            val control = native.getBlockAt(point.x, point.y, point.z)
                            rejectIf(control.type != Material.BARREL, "control-position-missing")
                            rejectIf(!world.canModify(city.owner, control, Material.BARREL), "lands-denied")
                        }
                        when {
                            required == null -> mutate(city.id) { CivsRules.beginPlacement(it, it.owner, order.id) }
                            batch?.stair != null -> reserveStreetRow(current, order)
                            else -> payBatch(current, requireNotNull(current.construction), required)
                        }
                    }
                    val begin = if (finalHallBatch && required != null)
                        prepareFinalHallBatch(city, order, plan, run, ::beginBatch) else beginBatch()
                    begin
                        .whenCompleteSync(tasks) { paid, beginFailure ->
                            if (closed || placementRuns[city.id] != run) return@whenCompleteSync
                            if (beginFailure != null) {
                                // Accepted pendingControls recover independently while placement waits.
                                if (finalHallBatch && cities[city.id]?.pendingControls.orEmpty().any {
                                        it.buildingId == order.buildingId && it.retire != null }) releasePlacement(city.id)
                                else placementFailed(city.id, order.id, beginFailure, retryAdmission = retryAdmission())
                                return@whenCompleteSync
                            }
                            // An accepted payment still commits. Defer its native work if a pause has since published.
                            if (releasePausedPreparation(city.id)) return@whenCompleteSync
                            if (required != null && paid?.construction?.payment?.reservedBatch != order.workDone) {
                                releasePlacement(city.id)
                                runCatching {
                                    afterCityAvailable(city.id) {
                                        mutate(city.id) { current ->
                                            if (current.autonomy?.paused == true) current
                                            else CivsRules.awaitMaterials(current, current.owner, order.id, order.workDone, required)
                                        }
                                    }
                                        .whenComplete { waiting, waitFailure ->
                                            if (waitFailure != null) log("wait for construction materials ${order.id}", waitFailure, city.id)
                                            else if (waiting.autonomy?.paused != true) CivsDiagnostics.event("construction_waiting_materials", "city" to city.id,
                                                "order" to order.id, "batch" to order.workDone, "materials" to required)
                                        }
                                }.onFailure { placementFailed(city.id, order.id, it) }
                                return@whenCompleteSync
                            }
                            if (terrainBatch) {
                                runCatching { pasteTerraform(city, order, plan, snapshot, access, batchPlan.blocks, run) }
                                    .onFailure { placementFailed(city.id, order.id, it) }
                                return@whenCompleteSync
                            }
                            val crop = try {
                                blueprints.pasteParts(snapshot, plan.building, batch, access.prepared.retainedContainers)
                            } catch (failure: Exception) {
                                placementFailed(city.id, order.id, failure, preparingSchematic = true)
                                return@whenCompleteSync
                            }
                            crop.whenCompleteSync(tasks) { parts, cropFailure ->
                                if (closed || placementRuns[city.id] != run) return@whenCompleteSync
                                if (cropFailure != null) placementFailed(city.id, order.id, cropFailure, preparingSchematic = true)
                                else {
                                    CivsDiagnostics.event("construction_parts_prepared", "city" to city.id, "order" to order.id,
                                        "batch" to order.workDone, "parts" to requireNotNull(parts).size,
                                        "control" to plan.building.control, "captured_sha256" to plan.capturedSha256)
                                    pasteCaptured(city.id, order, plan, parts, snapshot, access)
                                }
                            }
                        }
                }.onFailure { placementFailed(city.id, order.id, it, retryAdmission = retryAdmission()) }
            }
        }
    }

    /** No native operation is in flight at these handoffs. Invalidate this run without changing its durable row. */
    private fun releasePausedPreparation(cityId: UUID): Boolean {
        if (cities[cityId]?.autonomy?.paused != true) return false
        releasePlacement(cityId)
        return true
    }

    /** This debit changes only the workers and their order. A RAM-only inventory
     * receipt could be lost while the chunk already contains one of the stairs. */
    private fun reserveStreetRow(city: Settlement, order: CivConstruction): CompletableFuture<Settlement> {
        val bill = CivsStreetStairs.bill
        if (CivsRules.constructionStorageInputs(city, order.buildingId, bill).isNotEmpty())
            return CompletableFuture.completedFuture(city)
        return mutate(city.id) { CivsRules.payBatch(it, it.owner, order.id, order.workDone, bill) }
            .whenComplete { saved, failure ->
                if (failure == null) CivsDiagnostics.event("construction_batch_paid", "city" to city.id,
                    "order" to order.id, "batch" to order.workDone, "materials" to bill, "revision" to saved.revision)
            }
    }

    private fun prepareWhenAvailable(cityId: UUID, run: UUID,
        action: (Settlement) -> CompletableFuture<Settlement>): CompletableFuture<Settlement> = afterCityAvailable(cityId) {
        rejectIf(placementRuns[cityId] != run, "stale-construction")
        val current = cities[cityId] ?: throw CivsRejection("no-city")
        if (releasePausedPreparation(cityId)) CompletableFuture.completedFuture(current) else action(current)
    }

    private fun prepareFinalHallBatch(city: Settlement, order: CivConstruction, plan: CivPlacementPlan, run: UUID,
        beginBatch: () -> CompletableFuture<Settlement>): CompletableFuture<Settlement> = prepareWhenAvailable(city.id, run) { current ->
        rejectIf(civsAutonomousHallHandoff(current) != order, "stale-construction")
        val result = CompletableFuture<Settlement>()
        handoffHallControl(current, order).thenCompose { moved ->
            rejectIf(moved.construction != order || moved.building(order.buildingId)?.control != plan.building.control ||
                moved.pendingControls.orEmpty().any { it.buildingId == order.buildingId }, "control-location-changed")
            // The unique order remains authoritative through a crash here; publish the retained capture before final debit.
            store.loadSchematic(plan.id).thenCompose { bytes ->
                store.saveSchematic(plan.building.id, requireNotNull(bytes))
            }.thenCompose { store.savePlan(plan.copy(id = plan.building.id)) }
        }.whenCompleteSync(tasks) { _, failure ->
            if (failure != null) result.completeExceptionally(failure)
            else runCatching {
                beginBatch().whenComplete { saved, debitFailure ->
                    if (debitFailure == null) result.complete(saved) else result.completeExceptionally(debitFailure)
                }
            }.onFailure(result::completeExceptionally)
        }
        result
    }

    private fun pasteCaptured(cityId: UUID, order: CivConstruction, plan: CivPlacementPlan, parts: List<ArcSchematicSnapshot>,
        fullSnapshot: ArcSchematicSnapshot, access: PlacementAccess, partIndex: Int = 0) {
        val orderId = order.id
        runCatching {
            rejectIf(!ready() || cityId !in placing || cityId in unhealthy, "not-ready")
            if (releasePausedPreparation(cityId)) return
            if (parts.isEmpty()) {
                placementAccess[cityId] = access
                completePlacementBatch(cityId, order, plan, fullSnapshot, access)
                return
            }
            require(parts.isNotEmpty() && partIndex in parts.indices) { "Empty construction tile" }
            placementAccess[cityId] = access
            val intervalTicks = CivsLabGrowth.placementTicks(cities[cityId], order, plan, access.batch, acceleratedPlacement)
            CivsDiagnostics.event("construction_part_started", "city" to cityId, "order" to orderId,
                "batch" to order.workDone, "part" to partIndex + 1, "parts" to parts.size, "interval_ticks" to intervalTicks)
            val operation = blueprints.paste(parts[partIndex], plan.worldId, plan.building.anchor,
                java.util.function.Consumer { cell -> constructionPlaced(cityId, orderId, access, cell) },
                java.util.function.BooleanSupplier {
                    val current = cities[cityId]
                    // Core fixes its cadence when a part starts. The live guard restores ordinary pacing on expiry or off.
                    val liveTicks = if (intervalTicks == CivsLabGrowth.ORDINARY_PLACEMENT_TICKS) intervalTicks
                        else CivsLabGrowth.placementTicks(current, order, plan, access.batch, acceleratedPlacement)
                    ready() && cityId !in busy && cityId !in unhealthy &&
                        current?.autonomy?.paused != true && placementAccess[cityId] === access && !access.nativeFinished && !access.yieldRequested &&
                        current?.construction?.let { it.id == orderId && it.workDone == order.workDone } == true &&
                        constructionFocus[cityId]?.let {
                            it.orderId != orderId || Bukkit.getCurrentTick() - it.tick >= liveTicks
                        } != false &&
                        builderReady(cityId, order, access)
                }, intervalTicks)
            operations[cityId] = operation
            operation.completion.whenCompleteSync(tasks) { mutation, failure ->
                if (placementAccess[cityId] !== access || !operations.remove(cityId, operation)) return@whenCompleteSync
                CivsDiagnostics.event("construction_part_finished", "city" to cityId, "order" to orderId,
                    "batch" to order.workDone, "part" to partIndex + 1, "changed" to mutation?.changed,
                    "skipped" to mutation?.skipped, "cancelled" to mutation?.cancelled,
                    "reason" to CivsDiagnostics.rejection(failure)?.reason)
                if (failure == null && mutation?.cancelled == true && access.yieldRequested) {
                    releaseYielded(cityId, order, access)
                    return@whenCompleteSync
                }
                access.yieldRequested = false
                access.builderWait = null
                if (failure != null || mutation?.cancelled != false) {
                    placementFailed(cityId, orderId, failure ?: CivsRejection("placement-cancelled"))
                } else if (partIndex + 1 < parts.size) {
                    pasteCaptured(cityId, order, plan, parts, fullSnapshot, access, partIndex + 1)
                } else completePlacementBatch(cityId, order, plan, fullSnapshot, access)
            }
        }.onFailure { placementFailed(cityId, orderId, it) }
    }

    private fun pasteTerraform(city: Settlement, order: CivConstruction, plan: CivPlacementPlan,
        snapshot: ArcSchematicSnapshot, access: PlacementAccess, cells: List<CivPlanBlock>, run: UUID) {
        placementAccess[city.id] = access
        CivsDiagnostics.event("terraform_batch_started", "city" to city.id, "order" to order.id,
            "batch" to order.workDone, "cells" to cells.size, "workplace" to order.preparationWorkplace)
        var lastPlacedTick = Int.MIN_VALUE
        val automaticPreparation = plan.terrain?.route?.isEmpty() == true &&
            order.workDone < (order.automaticPreparationBatches ?: 0)
        val canAdvance = {
            ready() && city.id !in busy && city.id !in unhealthy &&
                placementRuns[city.id] == run && placementAccess[city.id] === access &&
                cities[city.id]?.autonomy?.paused != true && !access.nativeFinished && !access.yieldRequested &&
                cities[city.id]?.construction?.let { it.id == order.id && it.workDone == order.workDone } == true &&
                (lastPlacedTick == Int.MIN_VALUE || Bukkit.getCurrentTick() - lastPlacedTick >= 1) &&
                (automaticPreparation || builderReady(city.id, order, access))
        }
        val row = access.batch?.stair
        val onPlaced = { cell: CivPlanBlock ->
            lastPlacedTick = Bukkit.getCurrentTick()
            if (row == null && cell.position in access.prepared.roadSurfaces)
                footTraffic.registerSurface(city.id, cell.position)
            constructionFocus[city.id] = ConstructionFocus(order.id, cell.position, lastPlacedTick)
            constructionCosmetic(access, order.id, cell.position) {
                citizens.constructionPlaced(city.id, order.id, cell.position,
                    Material.matchMaterial(cell.after.substringBefore('[')) ?: Material.AIR)
            }
        }
        val operation = if (row != null) world.streetStep(plan, city.owner, row, canAdvance, onPlaced)
            else world.applyTerraform(plan, city.owner, cells, requireNotNull(access.batch?.terrainStart), canAdvance, onPlaced)
        terraformOperations[city.id] = operation
        operation.whenCompleteSync(tasks) { _, failure ->
            if (placementRuns[city.id] != run || placementAccess[city.id] !== access ||
                !terraformOperations.remove(city.id, operation)) return@whenCompleteSync
            if (failure is CancellationException && operation.isCancelled && access.yieldRequested) {
                releaseYielded(city.id, order, access)
                return@whenCompleteSync
            }
            if (failure != null) placementFailed(city.id, order.id, failure)
            else {
                CivsDiagnostics.event("terraform_batch_applied", "city" to city.id, "order" to order.id,
                    "batch" to order.workDone, "cells" to cells.size, "workplace" to order.preparationWorkplace)
                if (row == null) completePlacementBatch(city.id, order, plan, snapshot, access)
                else {
                    // Keep the paid row authoritative until its one or two chunks acknowledge
                    // all three treads. A restart can then safely resume either side of the write.
                    access.nativeFinished = true
                    val persisted = runCatching { storage.persistStreetRow(plan, row) }
                        .getOrElse { CompletableFuture.failedFuture(it) }
                    persisted.whenCompleteSync(tasks) saved@{ _, problem ->
                        if (closed || placementRuns[city.id] != run || placementAccess[city.id] !== access) return@saved
                        if (problem != null) placementFailed(city.id, order.id, problem)
                        else {
                            // Trails also needs the accepted centreline on a fully restored row.
                            val centre = row.cells[1].position
                            if (centre in access.prepared.roadSurfaces) footTraffic.registerSurface(city.id, centre)
                            completePlacementBatch(city.id, order, plan, snapshot, access)
                        }
                    }
                }
            }
        }
    }

    private fun completePlacementBatch(cityId: UUID, order: CivConstruction, plan: CivPlacementPlan,
        snapshot: ArcSchematicSnapshot, access: PlacementAccess) {
        access.nativeFinished = true
        val orderId = order.id
        // The prefix and its next reachable work front always advance together. Finish the terrain
        // checkpoint before the schematic can replace any of those same cells.
        val completedCells = access.physicsCells.size
        val progress = CivsBatchProgress(orderId, order.workDone, completedCells, access.nextWorkplace)
        val next = access.prepared.batches?.getOrNull(order.workDone + 1)
        val replayable = next != null && progress.intermediate(order) && !access.containersChanged &&
            access.batch?.stair == null && next.stair == null &&
            (access.batch?.terrainStart == null) == (next.terrainStart == null) &&
            access.materials.values.none(::civsCheckpointTile)
        fun commitFailed(failure: Throwable) {
            if (closed || placementAccess[cityId] !== access) return
            val rejection = CivsDiagnostics.rejection(failure)
            if (cityId !in unhealthy && rejection?.reason == "city-busy" && rejection.cause is CivsStorageAdmissionRejected) {
                // This save never started. Hold the finished native batch and retry only its progress commit.
                CivsDiagnostics.event("construction_progress_waiting_storage", "city" to cityId,
                    "order" to orderId, "batch" to order.workDone)
                access.progressRetry = tasks.runLater(100) {
                    access.progressRetry = null
                    if (!closed && placementAccess[cityId] === access)
                        completePlacementBatch(cityId, order, plan, snapshot, access)
                }
            } else placementFailed(cityId, orderId, failure)
        }
        runCatching {
            afterCityAvailable(cityId) {
                rejectIf(placementAccess[cityId] !== access, "stale-construction")
                if (replayable && stageBatch != null) stageBatch.invoke(cityId, progress)
                else mutate(cityId, progress::complete)
            }.whenCompleteSync(tasks) { saved, failure ->
                if (failure != null) commitFailed(failure)
                else {
                    CivsDiagnostics.event("construction_batch_committed", "city" to cityId, "order" to orderId,
                        "completed" to (order.workDone + 1), "total" to order.workRequired,
                        "terrain" to (access.batch?.preparation == true), "blocks" to completedCells,
                        "stair_row_width" to access.batch?.stair?.cells?.size)
                    if (access.containersChanged) saved?.let { storage.refreshBuilding(it, plan.building) }
                    if (access.cutMushroom) onMushroomCut(cityId)
                    if (saved?.construction == null) {
                        preparedPlans.remove(cityId)
                        repairCommitted(cityId, plan, snapshot)
                    } else {
                        releasePlacement(cityId)
                        // Native neighbour updates can move sand or alter leaf states in later terrain batches.
                        // Earthworks own the full ordered cut/fill prefix; schematic physics remains unchanged.
                        if (access.batch?.preparation != true) physics.enqueue(plan.worldId, access.physicsCells)
                        tasks.runLater(1) { pulse() }
                    }
                }
            }
        }.onFailure(::commitFailed)
    }

    private fun constructionPlaced(cityId: UUID, orderId: UUID, access: PlacementAccess, cell: ArcSchematicBlock) {
        world.constructionChunkChanged(access.plan.worldId, cell)
        if (!ready() || placementAccess[cityId] !== access || access.repairing ||
            cities[cityId]?.construction?.id != orderId) return
        val point = CivPosition(cell.position.x, cell.position.y, cell.position.z)
        val material = access.materials[point] ?: return
        val previous = constructionFocus.put(cityId, ConstructionFocus(orderId, point, Bukkit.getCurrentTick()))
        if (cell.isAir || cell.isBarrier || material.isAir) return
        if (access.plan.building.type == BuildingType.ROAD) footTraffic.registerSurface(cityId, point)
        // A paired native placement is one gesture and one sound; retain the final accepted focus for the next pulse.
        if (previous?.orderId == orderId && previous.tick == Bukkit.getCurrentTick()) return
        constructionCosmetic(access, orderId, point) { citizens.constructionPlaced(cityId, orderId, point, material) }
        constructionCosmetic(access, orderId, point) { world.constructionFeedback(access.plan.worldId, cell) }
    }

    private fun constructionCosmetic(access: PlacementAccess, orderId: UUID, point: CivPosition, action: () -> Unit) {
        runCatching(action).onFailure { failure ->
            if (!access.feedbackFailed) {
                access.feedbackFailed = true
                log("present construction block $orderId at $point", failure, access.plan.cityId)
            }
        }
    }

    private fun repairCommitted(cityId: UUID, plan: CivPlacementPlan, snapshot: ArcSchematicSnapshot) {
        // Shape repair is cosmetic and happens only after the durable build commit.
        val access = placementAccess[cityId] ?: return
        access.repairing = true
        runCatching {
            CompletableFuture.supplyAsync({ CivsBlueprints.worldCells(snapshot, plan.building.anchor,
                decoration = plan.building.type == BuildingType.DECORATION).filterNot {
                it.blockData.substringBefore('[') == "minecraft:structure_void" &&
                    CivPosition(it.position.x, it.position.y, it.position.z) == plan.building.control
            } }, executor)
                .whenCompleteSync(tasks) { cells, failure ->
                    if (placementAccess[cityId] !== access) return@whenCompleteSync
                    if (failure != null) { releasePlacement(cityId); log("prepare shape repair $cityId", failure, cityId); return@whenCompleteSync }
                    if (!ready()) { releasePlacement(cityId); return@whenCompleteSync }
                    runCatching {
                        val repair = blueprints.repair(plan.worldId, requireNotNull(cells))
                        operations[cityId] = repair
                        repair.completion.whenCompleteSync(tasks) { _, repairFailure ->
                            if (placementAccess[cityId] !== access) return@whenCompleteSync
                            releasePlacement(cityId)
                            physics.enqueue(plan.worldId, access.physicsCells)
                            if (repairFailure != null) log("repair shapes $cityId", repairFailure, cityId)
                            else store.deletePlan(plan.id).thenCompose { store.deleteSchematic(plan.id) }
                                .whenComplete { _, cleanupFailure -> if (cleanupFailure != null) log("clean captured plan ${plan.id}", cleanupFailure, cityId) }
                            if (!cities[cityId]?.inventory?.constructionBuffers.isNullOrEmpty()) returnCompletedStorage(cityId)
                            updateHealth()
                        }
                    }.onFailure { releasePlacement(cityId); log("repair shapes $cityId", it, cityId) }
                }
        }.onFailure { releasePlacement(cityId); log("prepare shape repair $cityId", it, cityId) }
    }

    private fun releasePlacement(cityId: UUID) {
        placementRuns.remove(cityId)
        operations.remove(cityId)
        terraformOperations.remove(cityId)?.cancel(false)
        placementAccess.remove(cityId)?.progressRetry?.cancel()
        placing -= cityId
    }

    private fun placementFailed(cityId: UUID, orderId: UUID, failure: Throwable,
        retryAdmission: Boolean = false, preparingSchematic: Boolean = false, probe: CivConstruction? = null) {
        releasePlacement(cityId)
        if (closed || cityId in unhealthy || cities[cityId]?.pendingDeletion != null || cities[cityId]?.construction?.id != orderId) return
        val causes = generateSequence(failure) { it.cause }.take(16).toList()
        val cause = causes.firstOrNull { it !is CompletionException }
        val temporaryReason = when {
            causes.any { it is CivsNativePersistenceRetry } -> "world-busy"
            retryAdmission && causes.any { it is CivsStorageAdmissionRejected } -> "city-busy"
            preparingSchematic && (cause is RejectedExecutionException ||
                (cause as? ArcSchematicException)?.reason == ArcSchematicFailure.BUSY) -> "planner-busy"
            else -> causes.filterIsInstance<CivsRejection>().firstOrNull { it.reason in worldWaits }?.reason
        }
        if (causes.filterIsInstance<ArcSchematicException>().any { it.reason == ArcSchematicFailure.WORLD_UNAVAILABLE } ||
            temporaryReason != null) {
            val reason = temporaryReason ?: "chunk-unloaded"
            if (probe != null) legacyPlacementRetries[cityId] = probe
            val delay = if (reason == "chunk-unavailable" || reason == "chunk-capacity") 30_000L else 5_000L
            placementWaits[orderId] = QueueWait(reason, now() + delay, delay)
            val event = when (reason) {
                "city-busy" -> "construction_waiting_storage"
                "planner-busy" -> "construction_waiting_planner"
                else -> "construction_waiting_world"
            }
            CivsDiagnostics.event(event, "city" to cityId, "order" to orderId,
                "batch" to cities[cityId]?.construction?.workDone, "reason" to reason)
            return
        }
        val refusal = causes.filterIsInstance<CivsRejection>().firstOrNull()
        val edge = if (refusal?.reason == "platform-edge-obstructed")
            civsDebugCode(refusal.values["edge_obstacle"])?.let { code ->
                cities[cityId]?.construction?.let { BlockedEdge(orderId, it.workDone, code) }
            } else null
        // The boot probe is read-only. Keep the original pause and its reason
        // when there is still an obstacle, without another write or a retry loop.
        if (probe != null) {
            if (edge != null && edge.matches(probe)) blockedEdges[cityId] = edge
            val reason = refusal?.reason ?: "placement-failed"
            if (probe.earthworkPause)
                CivsDiagnostics.event("construction_earthwork_blocked", "city" to cityId, "order" to orderId,
                    "batch" to probe.workDone, "reason" to reason, "block" to refusal?.values?.get("block"),
                    "edge_obstacle" to refusal?.values?.get("edge_obstacle"))
            else CivsDiagnostics.event("construction_stair_blocked", "reason" to reason, "block" to refusal?.values?.get("block"))
            return
        }
        log("place construction $orderId", failure, cityId)
        val reason = refusal?.reason
            ?: if (causes.filterIsInstance<ArcSchematicException>().any { it.reason == ArcSchematicFailure.PROTECTED_AREA }) "protected-area" else "placement-failed"
        CivsDiagnostics.record(Level.WARNING, cityId, CivsDiagnostics.line("construction_paused", "city" to cityId, "order" to orderId,
            "batch" to cities[cityId]?.construction?.workDone, "reason" to reason,
            *refusal?.values.orEmpty().map { it.key to it.value }.toTypedArray()), plugin.logger)
        runCatching {
            afterCityAvailable(cityId) { mutate(cityId) { CivsRules.pauseConstruction(it, it.owner, orderId, reason) } }
        }.onSuccess { saved ->
            saved.whenCompleteSync(tasks) { _, problem ->
                if (problem != null) log("pause construction $orderId", problem, cityId)
                else if (!closed && edge != null && edge.matches(cities[cityId]?.construction)) blockedEdges[cityId] = edge
            }
        }.onFailure { log("pause construction $orderId", it, cityId) }
    }

    override fun close() {
        blockedEdges.clear()
        legacyPlacementRetries.clear()
        queuedAdmissions.clear()
        placementAccess.values.forEach { it.progressRetry?.cancel() }
        placementAccess.clear()
        preparedPlans.clear()
        constructionFocus.clear()
        constructionSupplyNeeds.clear()
        constructionSites.clear()
        yieldedBuilderWaits.clear()
        placementRuns.clear()
        placing.clear()
        operations.values.toList().forEach { it.cancel() }
        operations.clear()
        terraformOperations.values.toList().forEach { it.cancel(false) }
        terraformOperations.clear()
    }

    private fun rejectIf(condition: Boolean, reason: String) { if (condition) throw CivsRejection(reason) }
    private fun now() = clock()
    private fun log(context: String, error: Throwable, cityId: UUID) =
        CivsDiagnostics.record(Level.WARNING, cityId, "ArcCivs could not $context", plugin.logger, error)

    private companion object {
        const val BUILDER_WAIT_MILLIS = 30_000L
        const val ROAD_WAIT_MILLIS = 30_000L
        val SITE_SEARCH_FAILURES = setOf("autonomy-no-site", "autonomy-no-path", "autonomy-search-budget")
    }
}
