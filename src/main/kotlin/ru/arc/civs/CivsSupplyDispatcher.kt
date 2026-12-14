package ru.arc.civs

import org.bukkit.Bukkit
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.LifecycleTaskScope
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/** Actual unreserved room. Empty native slots are shared by all materials; virtual room is units. */
internal data class CivSupplyCapacity(val emptySlots: Int, val partialRoom: Map<String, Long>, val virtualRoom: Long? = null,
    /** Fresh producer output only; actual capacity still belongs to inputs and durable carried cargo. */
    val outputEmptySlots: Int? = null)
internal data class CivSupplyStore(val id: UUID, val entrance: CivPosition, val control: CivPosition,
    val stock: Map<String, Long>, val desiredStock: Map<String, Long>, val outputMaterial: String?, val capacity: CivSupplyCapacity,
    val type: BuildingType? = null,
    /** Complete permitted native Auto depot capture, excluding an in-progress upgrade. */
    val redistributionDepot: Boolean = false, val bufferedStock: Map<String, Long> = emptyMap(),
    val alternateOutputs: Set<String> = emptySet()) {
    fun produces(material: String): Boolean = outputMaterial == material || material in alternateOutputs
    fun suppliesInput(target: BuildingType?, material: String): Boolean =
        produces(material) || CivsLogistics.minedIronInput(type, target, material)

    fun canEvacuate(): Boolean = redistributionDepot && type == BuildingType.WAREHOUSE &&
        capacity.virtualRoom == null && capacity.emptySlots == 0

    fun canReceiveEvacuation(emptySlots: Int = capacity.emptySlots): Boolean = redistributionDepot &&
        (type == BuildingType.WAREHOUSE || type == BuildingType.TOWN_HALL) && capacity.virtualRoom == null && emptySlots >= 2

    fun evacuationBatch(material: String, stack: Int?, reserved: Long, demand: Long,
        remaining: Long = stock.getOrDefault(material, 0L)): Long {
        if (stack == null || stack !in 1..64) return 0L
        val buffered = bufferedStock.getOrDefault(material, 0L)
        val free = (remaining - buffered - reserved - demand).coerceAtLeast(0)
        val amount = minOf(free, stack.toLong())
        // Moving a partial stack only frees a slot if it takes every native item of this material.
        return if (amount == stack.toLong() || amount == stock.getOrDefault(material, 0L) - buffered) amount else 0L
    }
}
internal data class CivSupplyCourier(val workerId: UUID, val warehouseId: UUID, val cycle: Long,
    val position: CivPosition, val bagRoom: Map<String, Long>)
internal data class CivSupplyWorkerSource(val workerId: UUID, val buildingId: UUID,
    val meeting: CivPosition, val excess: Map<String, Long>)
internal data class CivProvisionStaffing(val city: Settlement, val tower: UUID?) {
    companion object {
        fun capture(city: Settlement): CivProvisionStaffing? {
            val tower = CivsVillageProvisions.tower(city)?.id
            return if (tower != null || CivsRules.canSupplementCouriers(city)) CivProvisionStaffing(city, tower) else null
        }
    }
}

/**
 * Owner-captured observations, not a second inventory authority. inputKey belongs only to owner
 * validation and is removed before worker submission. retained includes durable carried cargo;
 * requests.inTransit already counts that cargo. All capacity values precede dispatch reservations.
 */
internal data class CivSupplySnapshot(val cityId: UUID, val inputKey: Any,
    val stores: Map<UUID, CivSupplyStore>, val requests: List<CivSupplyRequest>,
    val couriers: List<CivSupplyCourier>, val workerSources: List<CivSupplyWorkerSource>,
    val retained: Map<UUID, CivCourierPlan>, val stackSizes: Map<String, Int>,
    val constructionTargets: Map<UUID, UUID> = emptyMap(),
    val craftWorkers: List<CivCraftWorker> = emptyList(), val craftJobs: Map<UUID, CivCraftJob> = emptyMap(),
    val craftEpoch: UUID = UUID.randomUUID(), val constructionId: UUID? = null,
    val stockTargets: Map<UUID, Map<String, Long>> = emptyMap(), val autonomousStock: Boolean = false,
    val maximumTransferDistance: Int = CivsRules.MAX_WORK_ROUTE_DISTANCE,
    val productionSurvey: CivProductionSurvey? = null, val provisions: CivProvisionStaffing? = null,
    val observationOnly: Boolean = false, val urgentMeals: Boolean = false) {
    internal fun detached() = copy(inputKey = Unit,
        stores = stores.mapValues { (_, value) -> value.copy(stock = value.stock.toMap(), desiredStock = value.desiredStock.toMap(),
            bufferedStock = value.bufferedStock.toMap(), alternateOutputs = value.alternateOutputs.toSet(),
            capacity = value.capacity.copy(partialRoom = value.capacity.partialRoom.toMap())) },
        requests = requests.toList(), couriers = couriers.map { it.copy(bagRoom = it.bagRoom.toMap()) },
        workerSources = workerSources.map { it.copy(excess = it.excess.toMap()) }, retained = retained.toMap(),
        stackSizes = stackSizes.toMap(), constructionTargets = constructionTargets.toMap(),
        craftWorkers = craftWorkers.map { it.copy(carried = it.carried.toMap(), outputs = it.outputs?.toSet()) },
        craftJobs = craftJobs.mapValues { it.value.copy(inputs = it.value.inputs.toMap()) },
        stockTargets = stockTargets.mapValues { it.value.toMap() })
}

/**
 * Owner-thread scheduling, acceptance and temporary reservations. A null capture defers admission
 * during a known save. An admitted cursor returns null between bounded steps and a snapshot on completion.
 * Validation runs on the owner after pure computation, against relevant inputs rather than the
 * city's unrelated revision. Physical pickup/dropoff remain the existing durable receipts.
 */
internal class CivsSupplyDispatcher(
    private val tasks: LifecycleTaskScope,
    nativeWork: BudgetedTaskQueue?,
    private val capture: (UUID, Map<UUID, CivCourierPlan>) -> (() -> CivSupplySnapshot?)?,
    private val validate: (CivSupplySnapshot, Map<UUID, CivCourierPlan>) -> Boolean,
    executor: Executor? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val validateProduction: (CivSupplySnapshot) -> Boolean = { true },
    private val onSupplyAccepted: (CivSupplySnapshot) -> Unit = {},
) : AutoCloseable {
    private class Job(val generation: Long, var step: (() -> CivSupplySnapshot?)?) {
        val cancelled = AtomicBoolean()
        var native: CompletableFuture<Unit>? = null
        var snapshot: CivSupplySnapshot? = null
        var result: CompletableFuture<CivSupplyAllocation>? = null
        fun cancel() {
            cancelled.set(true); native?.cancel(false); result?.cancel(false)
            step = null; snapshot = null
        }
    }
    private data class CaptureSummary(val generation: Long, val at: Long, val stores: Int,
        val requests: Int, val couriers: Int, val workerSources: Int)
    private class QuarryReview(val stock: CivsQuarryStock, val generation: Long, val observation: CivSupplyObservation,
        val inventory: CivInventory)
    private class City {
        var generation = 0L
        var requested = true
        var after = Long.MIN_VALUE
        var failure: String? = null
        var job: Job? = null
        var plans = emptyMap<UUID, CivCourierPlan>()
        var crafts = emptyMap<UUID, CivCraftJob>()
        var production = CivProductionBoard()
        var provisionStaffing = emptyMap<UUID, Int>()
        var observation: CivSupplySnapshot? = null
        var quarryReview: QuarryReview? = null
        var captured: CaptureSummary? = null
        var acceptedGeneration: Long? = null
        var mealsOnly = false
        val ages = hashMapOf<CivSupplyTask, Long>()
        val lastAssigned = hashMapOf<UUID, Long>()
        val blockedWorkers = hashMapOf<UUID, Long>()
        val blockedTrips = hashMapOf<CivSupplyTrip, Long>()
    }
    private val owner = Thread.currentThread()
    private val epoch = tasks.token()
    private val ownsWork = nativeWork == null
    internal val nativeWork = nativeWork ?: BudgetedTaskQueue(tasks, 64, 1_000_000L, System::nanoTime, MAXIMUM_JOBS)
    private val cities = linkedMapOf<UUID, City>()
    private val pending = linkedMapOf<UUID, City>()
    private val ownedExecutor = if (executor == null) BoundedAsyncExecutor("ArcCivs-supply", 1, MAXIMUM_JOBS) else null
    private val executor = executor ?: requireNotNull(ownedExecutor)
    private var closed = false
    private var terminal = CompletableFuture.completedFuture(Unit)

    /** Explicit relevant-input/periodic updates coalesce. Reading a cached plan never starts work. */
    fun request(cityId: UUID): Boolean {
        checkOwner()
        if (closed || !tasks.isCurrent(epoch)) return false
        val city = cities.getOrPut(cityId, ::City)
        city.provisionStaffing = emptyMap()
        city.requested = true
        pending[cityId] = city
        return true
    }

    fun plan(cityId: UUID, workerId: UUID): CivCourierPlan? { checkOwner(); return cities[cityId]?.plans?.get(workerId) }
    fun retained(cityId: UUID): Map<UUID, CivCourierPlan> { checkOwner(); return cities[cityId]?.plans?.toMap().orEmpty() }
    fun provisionStaffing(cityId: UUID): Map<UUID, Int> { checkOwner(); return cities[cityId]?.provisionStaffing.orEmpty() }
    fun provisionStaffing(city: Settlement): Map<UUID, Int> {
        val staffing = provisionStaffing(city.id)
        if (staffing.isEmpty() || CivsVillageProvisions.enabled(city)) return staffing
        return if (CivsRules.canSupplementCouriers(city)) staffing.filterKeys { city.building(it)?.type == BuildingType.WAREHOUSE }
        else emptyMap()
    }
    fun productionReviewDue(cityId: UUID, now: Long): Boolean {
        checkOwner()
        val board = cities[cityId]?.production ?: return true
        val interval = if (board.failure == null) CivsProductionOrders.REVIEW_MILLIS else REFRESH_MILLIS
        return board.reviewedAt == null || now - board.reviewedAt >= interval
    }

    fun productionOrder(cityId: UUID, worker: CivWorker): CivProductionOrder? {
        checkOwner()
        return cities[cityId]?.production?.orders?.get(worker.id)?.takeIf { it.matches(worker) }
    }

    /** Explain the last accepted decision, never a live inventory or an entitlement to produce. */
    fun quarryStock(city: Settlement, miners: List<CivWorker>,
        unchanged: (Settlement, CivSupplyCaptureResult) -> Boolean): CivsQuarryStock? {
        checkOwner()
        val state = cities[city.id] ?: return null
        val board = state.production
        val review = state.quarryReview ?: return null
        if (review.stock !== board.quarryStock || review.generation != state.generation ||
            state.acceptedGeneration != state.generation || city.inventory != review.inventory) return null
        val captured = board.capturedAt ?: return null
        val now = clock()
        if (state.failure != null || board.failure != null || board.partial ||
            board.reviewedAt == null || board.reviewedAt !in captured..now ||
            now - captured !in 0 until CivsProductionOrders.REVIEW_MILLIS) return null
        val building = miners.firstOrNull()?.assignment?.let(city::building) ?: return null
        val capture = review.observation.capture
        val latest = (state.observation?.inputKey as? CivSupplyObservation)?.capture ?: return null
        if (building.type != BuildingType.QUARRY || building.phase != BuildingPhase.ACTIVE ||
            miners != city.workers.filter { it.assignment == building.id } || building.id !in capture.stores ||
            miners.any { it.id in board.orders || it.id in state.plans || it.id in state.crafts } ||
            capture.startedAtMillis != captured || !latest.complete || latest.plainStock != capture.plainStock ||
            review.observation.inputs != civSupplyInputs(city) || !unchanged(city, capture)) return null
        return review.stock
    }

    fun forestryDebug(cityId: UUID?): Map<String, Any?> {
        checkOwner()
        val now = clock()
        val selected = cities.entries.filter { (id, city) -> (cityId == null || id == cityId) && city.production.reviewedAt != null }
        return mapOf("source" to "production-orders", "freshNativeRead" to false, "total" to selected.size,
            "truncated" to (selected.size > 8), "entries" to selected.take(8).map { (id, city) ->
                val board = city.production
                val timber = board.timber
                mapOf("city" to id, "reason" to (board.failure ?: if (board.partial) "capture-partial" else if (timber?.paused == true) "timber-family-surplus" else "below-surplus"),
                    "evaluatedAtMillis" to board.reviewedAt, "decisionAgeMillis" to board.reviewedAt?.let { now - it },
                    "snapshotAgeMillis" to board.capturedAt?.let { now - it }, "paused" to timber?.paused,
                    "familyStock" to timber?.familyStock?.takeIf { board.failure == null && !board.partial },
                    "observedFamilyStock" to timber?.familyStock?.takeIf { board.failure == null },
                    "neededSpecies" to timber?.neededUnits?.keys?.sorted(),
                    "uncertainSpecies" to timber?.uncertainSpecies?.sorted())
            })
    }

    fun craftJob(cityId: UUID, workerId: UUID): CivCraftJob? { checkOwner(); return cities[cityId]?.crafts?.get(workerId) }
    fun craftJobs(cityId: UUID): Map<UUID, CivCraftJob> { checkOwner(); return cities[cityId]?.crafts?.toMap().orEmpty() }
    fun observation(cityId: UUID): CivSupplySnapshot? { checkOwner(); return cities[cityId]?.observation }
    fun logisticsPending(cityId: UUID): Boolean {
        checkOwner()
        val city = cities[cityId] ?: return false
        return city.plans.isNotEmpty() || city.crafts.isNotEmpty() ||
            city.observation?.let { it.requests.isNotEmpty() && it.couriers.isNotEmpty() } == true
    }
    fun craftObservation(cityId: UUID): CivSupplySnapshot? = observation(cityId)?.takeIf { it.craftWorkers.isNotEmpty() }
    fun releaseCraft(cityId: UUID, workerId: UUID, jobId: UUID) {
        checkOwner()
        val city = cities[cityId] ?: return
        if (city.crafts[workerId]?.id != jobId) return
        city.crafts = city.crafts - workerId
        city.generation++; city.job?.cancel(); city.job = null
        city.after = Long.MIN_VALUE
        request(cityId)
    }
    fun failure(cityId: UUID): String? { checkOwner(); return cities[cityId]?.failure }
    fun cityIds(): Set<UUID> { checkOwner(); return cities.keys.toSet() }

    /** Owner observations only: no capture, acceptance, future joins or reservation changes. */
    internal fun debug(cityId: UUID?, workerId: UUID? = null, focusBuildingId: UUID? = null): Map<String, Any?> {
        checkOwner()
        val now = clock()
        val focus = focusBuildingId.takeIf { workerId != null }
        val tool = "IRON_PICKAXE"
        val upkeepMaterial = "COBBLESTONE"
        val materials = listOf(tool, upkeepMaterial)
        fun point(p: CivPosition) = "${p.x},${p.y},${p.z}"
        fun <T> sample(values: Collection<T>, describe: (T) -> Any?): Map<String, Any?> = mapOf(
            "total" to values.size, "truncated" to (values.size > 8), "entries" to values.take(8).map(describe))
        val selected = cities.entries.filter { cityId == null || it.key == cityId }
        fun selectedPlans(city: City) = city.plans.entries.filter {
            workerId == null || it.key == workerId || it.value.cargo.sourceWorkerId == workerId || focus != null &&
                (it.value.cargo.sourceBuildingId == focus || it.value.cargo.targetBuildingId == focus ||
                    it.value.destinationBuildingId == focus) }
        fun requests(values: List<CivSupplyRequest>) = values.filter { focus == null || it.buildingId == focus }
            .sortedBy { it.material != upkeepMaterial }
        return sample(selected) { (id, city) ->
            val plans = selectedPlans(city)
            val job = city.job
            val snapshot = job?.snapshot
            mapOf("city" to id.toString(), "generation" to city.generation,
                "requested" to city.requested, "failure" to city.failure,
                "retryAfterMillis" to if (city.after > now) city.after - now else 0L,
                "acceptedGeneration" to city.acceptedGeneration,
                "productionOrders" to sample(city.production.orders.entries.filter { workerId == null || it.key == workerId }) { (id, order) ->
                    mapOf("worker" to id, "building" to order.buildingId, "material" to order.material,
                        "fromCycle" to order.fromCycle, "untilCycle" to order.untilCycle, "unitsPerCycle" to order.unitsPerCycle,
                        "anyTimber" to order.anyTimber)
                },
                "focusBuilding" to focus?.toString(),
                "capture" to city.captured?.let { mapOf("generation" to it.generation,
                    "ageMillis" to (now - it.at).coerceAtLeast(0), "generationStale" to (it.generation != city.generation),
                    "stores" to it.stores, "requests" to it.requests, "couriers" to it.couriers,
                    "workerSources" to it.workerSources) },
                "job" to job?.let { mapOf("generation" to it.generation,
                    "phase" to when { it.step != null -> "capturing"; it.result != null -> "allocating"; else -> "captured" },
                    "cancelled" to it.cancelled.get(), "nativeDone" to it.native?.isDone,
                    "allocationDone" to it.result?.isDone, "snapshotPresent" to (it.snapshot != null)) },
                "assignments" to sample(plans) { (worker, plan) ->
                    val cargo = plan.cargo
                    mapOf("worker" to worker.toString(), "shipment" to cargo.id.toString(),
                        "carrying" to plan.carrying, "inventoryBacked" to cargo.inventoryBacked, "stockResource" to cargo.stockResource,
                        "redistribution" to cargo.redistribution,
                        "directInput" to cargo.directInput,
                        "material" to cargo.material, "amount" to cargo.amount,
                        "warehouse" to cargo.warehouseId.toString(), "sourceBuilding" to cargo.sourceBuildingId.toString(),
                        "sourceWorker" to cargo.sourceWorkerId?.toString(), "sourceEntrance" to point(cargo.sourceEntrance),
                        "targetBuilding" to cargo.targetBuildingId.toString(), "destinationBuilding" to plan.destinationBuildingId.toString(),
                        "destinationEntrance" to point(plan.destinationEntrance),
                        "assignedAgeMillis" to city.lastAssigned[worker]?.let { (now - it).coerceAtLeast(0) }) },
                "reservations" to mapOf("waitingPickup" to plans.count { !it.value.carrying },
                    "carrying" to plans.count { it.value.carrying }, "units" to plans.sumOf { it.value.cargo.amount }),
                "crafts" to sample(city.crafts.values.filter { workerId == null || it.workerId == workerId || focus != null &&
                    (it.buildingId == focus || it.targetBuildingId == focus) }) { craft ->
                    val carried = city.observation?.craftWorkers?.firstOrNull { it.workerId == craft.workerId }?.carried.orEmpty()
                    val missing = craft.inputs.mapValues { (material, count) -> (count - (carried[material] ?: 0L)).coerceAtLeast(0) }
                        .filterValues { it > 0 }
                    mapOf("worker" to craft.workerId.toString(), "jobId" to craft.id.toString(), "cycle" to craft.cycle,
                        "building" to craft.buildingId.toString(), "recipe" to craft.recipeId, "recipeVersion" to craft.version,
                        "inputs" to craft.inputs, "output" to mapOf(craft.material to craft.amount),
                        "demand" to craft.demandMaterial, "target" to craft.targetBuildingId.toString(),
                        "construction" to craft.constructionId?.toString(), "epoch" to city.observation?.craftEpoch?.toString(),
                        "missingCarriedAtCapture" to missing,
                        "statusAtCapture" to if (missing.isEmpty()) "crafting" else "waiting-materials") },
                "acceptedStores" to city.observation?.let { accepted ->
                    val capture = (accepted.inputKey as? CivSupplyObservation)?.capture
                    val stores = accepted.stores.values.filter { it.id == focus || materials.any { material ->
                        (it.stock[material] ?: 0L) > 0 } ||
                        it.type == BuildingType.WAREHOUSE }.sortedWith(compareBy<CivSupplyStore> {
                        when { it.id == focus -> 0; (it.stock[upkeepMaterial] ?: 0L) > 0 -> 1
                            (it.stock[tool] ?: 0L) > 0 -> 2; else -> 3 }
                    }.thenBy { it.id.toString() })
                    sample(stores) { store -> mapOf("building" to store.id.toString(), "type" to store.type?.name,
                        "control" to point(store.control), "plainStock" to
                            if (accepted.autonomousStock) null else materials.associateWith { store.stock[it] ?: 0L },
                        "desiredStock" to materials.associateWith { store.desiredStock[it] ?: 0L },
                        "capacity" to mapOf("emptySlots" to store.capacity.emptySlots,
                            "partialRoom" to materials.associateWith { store.capacity.partialRoom[it] ?: 0L },
                            "outputEmptySlots" to store.capacity.outputEmptySlots, "virtualRoom" to store.capacity.virtualRoom),
                        "upgradingOrder" to capture?.stores?.get(store.id)?.key?.upgradingOrder?.toString())
                    } + mapOf("source" to "accepted-observation-cache", "freshNativeRead" to false,
                        "autonomousStock" to accepted.autonomousStock,
                        "generation" to city.acceptedGeneration, "generationStale" to (city.acceptedGeneration != city.generation),
                        "captureStartedAtMillis" to capture?.startedAtMillis,
                        "ageMillis" to capture?.startedAtMillis?.let { (now - it).coerceAtLeast(0) })
                },
                "acceptedRequests" to city.observation?.let { accepted -> sample(requests(accepted.requests)) { request -> mapOf(
                    "building" to request.buildingId.toString(), "material" to request.material,
                    "needed" to request.needed, "inTransit" to request.inTransit, "construction" to request.construction) } },
                "capturedRequests" to snapshot?.let { sample(requests(it.requests)) { request -> mapOf(
                    "building" to request.buildingId.toString(), "material" to request.material,
                    "needed" to request.needed, "inTransit" to request.inTransit, "construction" to request.construction) } },
                "capturedWorkerSources" to snapshot?.let { sample(it.workerSources.filter {
                    workerId == null || it.workerId == workerId || it.buildingId == focus }) { source -> mapOf("worker" to source.workerId.toString(),
                    "building" to source.buildingId.toString(), "meeting" to point(source.meeting),
                    "excess" to sample(source.excess.entries) { mapOf("material" to it.key, "amount" to it.value) }) } },
                "waitingTasks" to city.ages.size,
                "blockedWorkers" to sample(city.blockedWorkers.entries.filter { workerId == null || it.key == workerId }) {
                    mapOf("worker" to it.key.toString(), "remainingMillis" to (it.value - now).coerceAtLeast(0)) },
                "blockedTrips" to sample(city.blockedTrips.entries.filter { workerId == null || it.key.worker == workerId ||
                    focus != null && (it.key.source == focus || it.key.target == focus) }) {
                    mapOf("source" to it.key.source.toString(), "sourceWorker" to it.key.worker?.toString(),
                        "target" to it.key.target.toString(), "material" to it.key.material,
                        "remainingMillis" to (it.value - now).coerceAtLeast(0)) })
        } + mapOf("source" to "owner-cache", "closed" to closed,
            "pendingJobs" to selected.count { it.value.job != null },
            "assignmentCount" to selected.sumOf { selectedPlans(it.value).size })
    }

    /** Release only before pickup or after a definitive receipt outcome; unknown commits stay reserved. */
    fun release(cityId: UUID, workerId: UUID, failed: Boolean = false, blockTrip: Boolean = true) {
        checkOwner()
        val city = cities[cityId] ?: return
        val old = city.plans[workerId]
        if (failed && old != null && !old.carrying) {
            val retryAt = clock() + REFRESH_MILLIS
            city.blockedWorkers[workerId] = retryAt
            if (blockTrip) city.blockedTrips[CivSupplyTrip.of(old)] = retryAt
            CivsDiagnostics.event("supply_dispatch_released", "city" to cityId, "worker" to workerId,
                "shipment" to old.cargo.id, "reason" to "route-or-transfer-failed")
        }
        city.plans = city.plans - workerId
        city.generation++
        city.job?.cancel(); city.job = null
        city.after = Long.MIN_VALUE
        request(cityId)
    }

    fun remove(cityId: UUID) { checkOwner(); pending.remove(cityId); cities.remove(cityId)?.job?.cancel() }

    fun suspendPlanning(cityId: UUID) {
        checkOwner()
        val city = cities[cityId] ?: return
        pending.remove(cityId)
        city.generation++
        city.job?.cancel()
        city.job = null
        city.requested = false
        city.after = Long.MIN_VALUE
        city.provisionStaffing = emptyMap()
        city.production = city.production.copy(reviewedAt = null)
    }

    /** Retire every city generation during reload without replacing the shared work resources. */
    fun clear() {
        checkOwner()
        cities.values.forEach { it.job?.cancel() }
        cities.clear()
        pending.clear()
    }

    /** No incomplete future is awaited, and every native cursor shares the injected Core allowance. */
    fun pulse() {
        checkOwner()
        if (closed) return
        if (!tasks.isCurrent(epoch)) { close(); return }
        val now = clock()
        pollPending(now)
        var running = pending.values.count { it.job != null }
        for (id in pending.keys.toList()) {
            if (running >= MAXIMUM_JOBS) break
            val city = pending[id] ?: continue
            if (!city.requested || city.job != null || now < city.after) continue
            start(id, city, now)
            if (city.job != null) running++
            // Cached city state does not occupy admission; dirty cities rotate even beyond 48.
            if (pending.remove(id, city)) pending[id] = city
        }
        nativeWork.drainAvailable { Bukkit.getCurrentTick().toLong() }
        pollPending(now)
    }

    private fun pollPending(now: Long) {
        for ((id, city) in pending.toMap()) {
            poll(id, city, now)
            if (!city.requested && city.job == null) pending.remove(id, city)
        }
    }

    private fun start(id: UUID, city: City, now: Long) {
        city.requested = false
        city.blockedWorkers.entries.removeIf { it.value <= now }
        city.blockedTrips.entries.removeIf { it.value <= now }
        try {
            val step = capture(id, city.plans.toMap())
            if (step == null) {
                city.requested = true
                city.after = now + COALESCE_MILLIS
                return
            }
            val job = Job(city.generation, step)
            city.job = job
            job.native = nativeWork.submit({ current(id, city, job) }) {
                val snapshot = requireNotNull(job.step).invoke()
                if (snapshot == null) false else {
                    require(snapshot.cityId == id) { "Supply capture returned another city" }
                    city.captured = CaptureSummary(job.generation, clock(), snapshot.stores.size,
                        snapshot.requests.size, snapshot.couriers.size, snapshot.workerSources.size)
                    job.snapshot = snapshot; job.step = null; true
                }
            }
        } catch (failure: RuntimeException) { fail(id, city, failure, now) }
    }

    private fun poll(id: UUID, city: City, now: Long) {
        val job = city.job ?: return
        if (!current(id, city, job)) { job.cancel(); city.job = null; return }
        try {
            if (job.native?.isDone == true) {
                requireNotNull(job.native).join() // Already complete; never waits on the owner.
                job.native = null
                val snapshot = requireNotNull(job.snapshot)
                if (snapshot.observationOnly) {
                    if (validate(snapshot, emptyMap())) {
                        city.observation = snapshot
                        city.quarryReview = null
                        city.acceptedGeneration = job.generation
                        failure(id, city, null)
                    } else failure(id, city, "stale-input")
                    job.cancel()
                    city.job = null
                    return
                }
                val productionOnly = (snapshot.inputKey as? CivSupplyObservation)?.itemReceipt != null
                val data = snapshot.detached()
                val ages = city.ages.toMap()
                val lastAssigned = city.lastAssigned.toMap()
                val previousMealsOnly = city.mealsOnly
                val workers = city.blockedWorkers.keys.toSet()
                val trips = city.blockedTrips.keys.toSet()
                val cancelled = job.cancelled
                val previousProduction = city.production
                job.result = CompletableFuture.supplyAsync({
                    if (productionOnly) {
                        val survey = requireNotNull(data.productionSurvey)
                        return@supplyAsync CivSupplyAllocation(emptyMap(), emptySet(), emptySet(), production =
                            CivsProductionOrders.allocate(survey, data, emptyMap(), previousProduction, now))
                    }
                    // A selected ordinary lot and a catalogue craft cannot spend the same worker cycle.
                    val missingTools = data.requests.filter(data::missingWorkTool).mapTo(hashSetOf()) { it.material }
                    val craftWorkers = data.craftWorkers.mapNotNull { candidate ->
                        val batch = previousProduction.orders[candidate.workerId]
                        val craft = data.craftJobs[candidate.workerId]
                        if (craft?.cycle == candidate.cycle && craft.buildingId == candidate.buildingId ||
                            batch == null || batch.buildingId != candidate.buildingId ||
                            candidate.cycle !in batch.fromCycle until batch.untilCycle ||
                            batch.configured != data.stores[candidate.buildingId]?.outputMaterial) return@mapNotNull candidate
                        if (candidate.type != BuildingType.BLACKSMITH || missingTools.isEmpty()) return@mapNotNull null
                        // Loose stock can pay for a missing work tool. Finish the current kit once its inputs are carried.
                        val incoming = data.retained.values.filter { it.carrying && it.destinationBuildingId == candidate.buildingId }
                        val funded = CivsProduction.inputs(candidate.type, batch.material).all { (material, count) ->
                            (candidate.carried[material] ?: 0L) + incoming.filter { it.cargo.material == material }
                                .sumOf { it.cargo.amount } >= count
                        }
                        if (funded) null else candidate.copy(outputs = candidate.outputs?.intersect(missingTools) ?: missingTools)
                    }
                    val available = if (craftWorkers == data.craftWorkers) data else data.copy(craftWorkers = craftWorkers)
                    allocateCivSupplies(available, ages, lastAssigned, workers, trips, now, cancelled, previousProduction,
                        previousMealsOnly)
                }, executor)
            }
            val future = job.result
            if (future?.isDone != true) return
            val result = future.join()
            val snapshot = requireNotNull(job.snapshot)
            val productionOnly = (snapshot.inputKey as? CivSupplyObservation)?.itemReceipt != null
            val production = result.production?.takeIf { validateProduction(snapshot) }
            production?.let { board ->
                val captured = board.capturedAt
                city.production = if (board.failure == null && snapshot.productionSurvey?.city?.inventory?.mode == CivStorageMode.PHYSICAL &&
                    (captured == null || now - captured !in 0..CivsForestrySurplus.MAXIMUM_AGE_MILLIS))
                    city.production.copy(reviewedAt = now, capturedAt = captured, failure = "capture-age-invalid")
                else board
            }
            if (result.production != null && production == null) city.requested = true
            if (productionOnly) {
                city.provisionStaffing = emptyMap()
                failure(id, city, if (production == null) "stale-input" else null)
            } else if (validate(snapshot, result.plans)) {
                if (!current(id, city, job)) return
                if (city.plans != result.plans) {
                    val retained = result.plans.count { (worker, plan) -> city.plans[worker] == plan }
                    CivsDiagnostics.event("supply_dispatch_accepted", "city" to id, "assignments" to result.plans.size,
                        "retained" to retained, "new" to result.plans.size - retained,
                        "sources" to snapshot.stores.size + snapshot.workerSources.size, "requests" to snapshot.requests.size)
                }
                for ((worker, plan) in result.plans) if (city.plans[worker]?.cargo?.id != plan.cargo.id)
                    city.lastAssigned[worker] = now
                city.plans = result.plans.toMap()
                city.crafts = result.crafts.toMap()
                if (city.crafts.keys.any(city.production.orders::containsKey))
                    city.production = city.production.copy(orders = city.production.orders - city.crafts.keys)
                city.provisionStaffing = if (!city.requested && (result.production == null || production != null))
                    result.provisionStaffing else emptyMap()
                // Logistics passes can be much more frequent than production reviews.
                if (result.production != null) {
                    val observation = snapshot.inputKey as? CivSupplyObservation
                    val inventory = snapshot.productionSurvey?.city?.inventory
                    city.quarryReview = if (production?.quarryStock != null && observation != null && inventory != null)
                        QuarryReview(production.quarryStock, job.generation, observation, inventory) else null
                }
                city.observation = if (snapshot.productionSurvey == null && snapshot.provisions == null) snapshot
                    else snapshot.copy(productionSurvey = null, provisions = null)
                city.acceptedGeneration = job.generation
                if (result.served.isNotEmpty()) city.mealsOnly = result.mealsOnly
                city.ages.keys.retainAll(result.seen)
                for (key in result.seen) city.ages.putIfAbsent(key, now)
                result.served.forEach(city.ages::remove)
                city.lastAssigned.keys.retainAll(snapshot.couriers.mapTo(hashSetOf()) { it.workerId } + snapshot.retained.keys)
                failure(id, city, null)
            } else {
                city.provisionStaffing = emptyMap()
                failure(id, city, "stale-input")
                city.requested = true
            }
            job.cancel(); city.job = null; city.after = now + COALESCE_MILLIS
            if (!productionOnly && city.acceptedGeneration == job.generation && city.failure == null)
                onSupplyAccepted(snapshot)
        } catch (failure: RuntimeException) { fail(id, city, failure, now) }
    }

    private fun current(id: UUID, city: City, job: Job) = !closed && tasks.isCurrent(epoch) &&
        cities[id] === city && city.job === job && city.generation == job.generation && !job.cancelled.get()

    private fun fail(id: UUID, city: City, failure: RuntimeException, now: Long) {
        var cause: Throwable = failure
        while (cause is CompletionException && cause.cause != null) cause = requireNotNull(cause.cause)
        failure(id, city, when (cause) {
            is CancellationException -> "cancelled"
            is RejectedExecutionException -> "planner-busy"
            is CivSupplyBudget -> "allocation-budget"
            is CivsRejection -> cause.reason
            else -> "planner-error"
        })
        city.provisionStaffing = emptyMap()
        city.job?.cancel(); city.job = null; city.requested = true
        city.after = now + if (cause is CivsRejection && cause.reason == "city-busy") COALESCE_MILLIS else REFRESH_MILLIS
    }

    private fun failure(id: UUID, city: City, reason: String?) {
        if (city.failure == reason) return
        CivsDiagnostics.event(if (reason == null) "supply_dispatch_recovered" else "supply_dispatch_failure",
            "city" to id, "reason" to (reason ?: city.failure))
        city.failure = reason
    }

    override fun close() {
        checkOwner()
        if (closed) return
        closed = true
        clear()
        if (ownsWork) nativeWork.close()
        terminal = ownedExecutor?.closeAsync() ?: CompletableFuture.completedFuture(Unit)
    }
    fun drained(): CompletableFuture<Unit> = terminal.copy()
    private fun checkOwner() = check(Thread.currentThread() === owner) { "Supply dispatcher requires its owning thread" }

    companion object {
        const val MAXIMUM_JOBS = 48
        const val COALESCE_MILLIS = 250L
        const val REFRESH_MILLIS = 5_000L
    }
}

internal data class CivSupplyTask(val source: UUID?, val worker: UUID?, val target: UUID, val material: String, val construction: Boolean)
internal fun CivSupplySnapshot.workRequests(crafts: List<CivSupplyRequest>) = (requests + crafts).associateBy { request ->
    CivSupplyTask(null, null, request.buildingId, request.material, request.construction)
}
internal data class CivSupplyTrip(val source: UUID, val worker: UUID?, val target: UUID, val material: String) {
    companion object { fun of(plan: CivCourierPlan) = CivSupplyTrip(plan.cargo.sourceBuildingId, plan.cargo.sourceWorkerId,
        plan.destinationBuildingId, plan.cargo.material) }
}
internal data class CivSupplyAllocation(val plans: Map<UUID, CivCourierPlan>, val seen: Set<CivSupplyTask>, val served: Set<CivSupplyTask>,
    val crafts: Map<UUID, CivCraftJob> = emptyMap(), val production: CivProductionBoard? = null,
    val provisionStaffing: Map<UUID, Int> = emptyMap(), val mealsOnly: Boolean = false)
private class CivSupplyBudget : RuntimeException()

/** Shared slot arithmetic: reserving a partial new stack leaves room only for that material. */
internal class CivSupplyRoom(capacity: CivSupplyCapacity, private val stacks: Map<String, Int>, outputHeadroom: Boolean = false) {
    private var empty = (if (outputHeadroom) capacity.outputEmptySlots ?:
        (capacity.emptySlots - PRODUCTION_OUTPUT_HEADROOM) else capacity.emptySlots).coerceAtLeast(0)
    private val partial = capacity.partialRoom.mapValuesTo(hashMapOf()) { it.value.coerceAtLeast(0) }
    private var virtual = capacity.virtualRoom?.coerceAtLeast(0)
    /** Only a complete plain material removal proves which captured slots become empty.
     * Partial debits deliberately receive no optimistic slot credit. */
    fun removeAll(material: String, stock: Long) {
        if (stock <= 0) return
        if (virtual != null) { virtual = Math.addExact(requireNotNull(virtual), stock); return }
        val room = partial.remove(material) ?: 0L
        empty = Math.addExact(empty, ((stock + room) / stack(material)).toInt())
    }
    val freeEmptySlots: Int get() = empty
    fun fits(material: String): Long = virtual ?: ((partial[material] ?: 0) + empty.toLong() * stack(material))
    fun take(material: String, amount: Long) {
        if (virtual != null) { virtual = (requireNotNull(virtual) - amount).coerceAtLeast(0); return }
        val room = partial[material] ?: 0
        val used = minOf(amount, room)
        partial[material] = room - used
        val remaining = amount - used
        if (remaining <= 0) return
        val stack = stack(material)
        val slots = ((remaining - 1) / stack + 1).coerceAtMost(empty.toLong()).toInt()
        empty -= slots
        partial[material] = (slots.toLong() * stack - remaining).coerceAtLeast(0)
    }
    fun reserveEmptySlot() { empty = (empty - 1).coerceAtLeast(0) }
    fun block() { empty = 0; partial.clear(); if (virtual != null) virtual = 0 }
    private fun stack(material: String) = (stacks[material] ?: 1).coerceAtLeast(1)
}

/**
 * Pure deterministic city-wide greedy allocation. An empty pantry and missing tools precede construction;
 * age rotates each priority, and least recently assigned couriers choose first.
 * ponytail: one pass per at-most-48 courier, not an unproven global route optimiser.
 */
internal fun allocateCivSupplies(snapshot: CivSupplySnapshot, ages: Map<CivSupplyTask, Long> = emptyMap(),
    lastAssigned: Map<UUID, Long> = emptyMap(), blockedWorkers: Set<UUID> = emptySet(),
    blockedTrips: Set<CivSupplyTrip> = emptySet(), now: Long = 0, cancelled: AtomicBoolean = AtomicBoolean(),
    previousProduction: CivProductionBoard? = null, previousMealsOnly: Boolean = false): CivSupplyAllocation {
    require(snapshot.inputKey === Unit) { "Owner validation metadata must not enter the allocator" }
    require(snapshot.maximumTransferDistance in 1..CivsLogistics.MAX_TRANSFER_DISTANCE)
    if (snapshot.couriers.size > 48 || snapshot.workerSources.size > 48) throw CivSupplyBudget()
    val crafts = CivsCarpentry.allocate(snapshot, cancelled)
    // Pickup protects both the usual local reserve and the ingredients of committed batches.
    val stores = if (crafts.required.isEmpty()) snapshot.stores else snapshot.stores.mapValues { (id, store) ->
        val inputs = crafts.required[id]
        if (inputs.isNullOrEmpty()) return@mapValues store
        val reserve = store.desiredStock.toMutableMap()
        inputs.forEach { (material, count) -> reserve.merge(material, count, Math::addExact) }
        store.copy(desiredStock = reserve)
    }
    val requests = snapshot.workRequests(crafts.requests)
    val seen = requests.filterValues { it.needed > it.inTransit }.keys.toMutableSet()
    // Without trips, waiting sources or a survey, only craft orders and unmet demand remain.
    if (snapshot.couriers.isEmpty() && snapshot.retained.isEmpty() && ages.isEmpty() &&
        snapshot.productionSurvey == null && snapshot.provisions == null)
        return CivSupplyAllocation(emptyMap(), seen.toSet(), emptySet(), crafts.jobs)
    val stock = stores.mapValues { it.value.stock.toMutableMap() }
    fun surplus(source: CivSupplyStore, material: String) =
        ((stock[source.id]?.get(material) ?: 0L) - (source.desiredStock[material] ?: 0L)).coerceAtLeast(0)
    // Closed-stock Auto is legacy; ordinary goods become sources only after a native workplace deposit.
    val sources = snapshot.workerSources.filter { snapshot.autonomousStock }.associateBy { it.workerId }
    val excess = sources.mapValues { it.value.excess.toMutableMap() }
    crafts.jobs.values.forEach { job -> job.inputs.forEach { (material, count) ->
        val newlyReserved = (count - (snapshot.craftJobs[job.workerId]?.inputs?.get(material) ?: 0)).coerceAtLeast(0)
        excess[job.workerId]?.let { it[material] = ((it[material] ?: 0) - newlyReserved).coerceAtLeast(0) }
    } }
    val rooms = stores.mapValues { CivSupplyRoom(it.value.capacity, snapshot.stackSizes) }
    crafts.jobs.values.forEach { rooms[it.buildingId]?.take(it.material, it.amount) }
    // Inputs can occupy the output's future slot: the carpenter must physically pick them
    // all up before working. They still compete with each other for actual native slots.
    val actualRooms = stores.mapValues { CivSupplyRoom(it.value.capacity, snapshot.stackSizes) }
    val outputRooms = stores.mapValues { CivSupplyRoom(it.value.capacity, snapshot.stackSizes,
        outputHeadroom = it.value.outputMaterial != null) }
    fun craftInput(building: UUID, material: String) = (crafts.required[building]?.get(material) ?: 0L) > 0
    fun roomFor(building: UUID, material: String, required: Boolean = false): Long = minOf(actualRooms[building]?.fits(material) ?: 0L,
        if (craftInput(building, material)) Long.MAX_VALUE else rooms[building]?.fits(material) ?: 0L,
        if (required || (stores[building]?.desiredStock?.get(material) ?: 0L) > 0L) Long.MAX_VALUE
        else outputRooms[building]?.fits(material) ?: 0L)
    val couriers = snapshot.couriers.associateBy { it.workerId }
    val busySources = hashSetOf<UUID>()
    val evacuated = snapshot.retained.values.filter { it.carrying && it.cargo.redistribution }
        .mapTo(hashSetOf()) { it.cargo.sourceBuildingId }
    val missingWorkTools = requests.values.filter(snapshot::missingWorkTool).mapTo(hashSetOf()) { it.buildingId to it.material }
    val pantryLow = snapshot.urgentMeals && requests.values.any { request ->
        val target = stores[request.buildingId]
        !request.construction && request.material == "BREAD" && request.needed > request.inTransit &&
            target != null && target.servesBread() &&
            target.stock.getOrDefault("BREAD", 0L) + request.inTransit < CivsResidentFood.BATCH
    }
    val mealRequests = if (!pantryLow) emptySet() else requests.filter { (key, request) ->
        val target = stores[key.target]
        !key.construction && request.needed > request.inTransit && target != null && when (key.material) {
            "BREAD" -> target.servesBread()
            "WHEAT" -> target.type == BuildingType.BAKERY && target.stock.getOrDefault("WHEAT", 0L) +
                request.inTransit < CivsProduction.WHEAT_PER_LOAF
            else -> false
        }
    }.keys
    val demand = requests.mapValuesTo(linkedMapOf()) { (_, value) -> (value.needed - value.inTransit).coerceAtLeast(0) }
    val served = hashSetOf<CivSupplyTask>()
    val assigned = linkedMapOf<UUID, CivCourierPlan>()
    val rejectedRetained = hashSetOf<UUID>()
    fun constructionBufferAmount(source: CivSupplyStore, warehouse: CivSupplyStore, material: String): Long {
        if (snapshot.autonomousStock || snapshot.constructionId == null || source.type != BuildingType.BUILDER_HUT ||
            source.capacity.virtualRoom != null || source.capacity.emptySlots != 0 ||
            assigned.values.any { it.cargo.sourceBuildingId == source.id } ||
            demand.none { (key, count) -> key.construction && count > 0 &&
                (snapshot.constructionTargets[warehouse.id] ?: key.target) == source.id &&
                roomFor(source.id, key.material, required = true) == 0L }) return 0
        val stack = snapshot.stackSizes[material]?.takeIf { it in 1..64 } ?: return 0
        val available = ((stock[source.id]?.get(material) ?: 0L) - (source.bufferedStock[material] ?: 0L)).coerceAtLeast(0)
        val free = (available - (source.desiredStock[material] ?: 0L)).coerceAtLeast(0)
        val count = minOf(free, stack.toLong())
        // Removing a whole stack, or all of a short material, proves at least one native slot will open.
        return count.takeIf { it >= stack || it == available } ?: 0L
    }
    var checks = 0
    fun withinBudget(): Boolean {
        if (cancelled.get()) throw CancellationException("Supply calculation retired")
        return ++checks <= 100_000
    }
    fun checkBudget() { if (!withinBudget()) throw CivSupplyBudget() }
    fun deliveryTask(plan: CivCourierPlan): CivSupplyTask? = requests.keys.firstOrNull {
        (!plan.cargo.directInput || !it.construction || snapshot.constructionId != null &&
            stores[plan.destinationBuildingId]?.type == BuildingType.BUILDER_HUT) &&
            it.material == plan.cargo.material && (it.target == plan.destinationBuildingId ||
            it.construction && plan.destinationBuildingId in snapshot.constructionTargets.values)
    }
    fun redistributionBatch(source: CivSupplyStore, material: String): Long {
        val reserved = maxOf(source.desiredStock[material] ?: 0L, snapshot.stockTargets[source.id]?.get(material) ?: 0L)
        val pending = demand.entries.sumOf { if (it.key.material == material) it.value else 0L }
        return source.evacuationBatch(material, snapshot.stackSizes[material], reserved, pending, stock[source.id]?.get(material) ?: 0L)
    }
    fun redistributionReady(plan: CivCourierPlan): Boolean {
        val cargo = plan.cargo
        val source = stores[cargo.sourceBuildingId] ?: return false
        val target = stores[plan.destinationBuildingId] ?: return false
        return !snapshot.autonomousStock && source.canEvacuate() && source.id !in evacuated &&
            target.canReceiveEvacuation(actualRooms[target.id]?.freeEmptySlots ?: 0) &&
            redistributionBatch(source, cargo.material) == cargo.amount
    }
    fun remaining(plan: CivCourierPlan): Long {
        val cargo = plan.cargo
        return if (cargo.sourceWorkerId != null) excess[cargo.sourceWorkerId]?.get(cargo.material) ?: 0
        else {
            val count = stock[cargo.sourceBuildingId]?.get(cargo.material) ?: 0
            val reserve = if (cargo.sourceBuildingId == cargo.warehouseId) 0 else
                stores[cargo.sourceBuildingId]?.desiredStock?.get(cargo.material) ?: 0
            (count - reserve).coerceAtLeast(0)
        }
    }
    fun reserveRoom(target: UUID, material: String, amount: Long, carried: Boolean = false, redistribution: Boolean = false) {
        val futureRoom = rooms[target].takeUnless { craftInput(target, material) }
        for (room in listOfNotNull(actualRooms[target], futureRoom, outputRooms[target])) {
            if (carried && room.fits(material) < amount) room.block()
            else room.take(material, amount)
            if (redistribution) room.reserveEmptySlot()
        }
    }
    fun reserve(worker: UUID, plan: CivCourierPlan, key: CivSupplyTask?, carried: Boolean = false) {
        assigned[worker] = plan
        val cargo = plan.cargo
        reserveRoom(plan.destinationBuildingId, cargo.material, cargo.amount, carried, cargo.redistribution)
        if (carried) return
        val quantities = if (cargo.sourceWorkerId != null) excess[cargo.sourceWorkerId] else stock[cargo.sourceBuildingId]
        quantities?.set(cargo.material, (quantities[cargo.material] ?: 0) - cargo.amount)
        cargo.sourceWorkerId?.let(busySources::add)
        if (cargo.redistribution) evacuated += cargo.sourceBuildingId
        if (key != null && key in demand) demand[key] = (demand.getValue(key) - cargo.amount).coerceAtLeast(0)
    }
    // Durable carried cargo wins capacity even when another player has filled its destination.
    val retained = snapshot.retained.entries.sortedWith(compareByDescending<Map.Entry<UUID, CivCourierPlan>> { it.value.carrying }
        .thenBy { it.key.toString() })
    for ((worker, plan) in retained) {
        checkBudget()
        if (plan.carrying) { reserve(worker, plan, null, true); continue }
        // A rejected old reservation must first disappear at the owner. Do not silently reuse
        // its stable shipment ID with a smaller amount in this result. Observed worker movement is harmless.
        rejectedRetained += worker
        val courier = couriers[worker] ?: continue
        val cargo = plan.cargo
        val key = if (cargo.redistribution) CivSupplyTask(cargo.sourceBuildingId, null, plan.destinationBuildingId, cargo.material, false)
            else if (cargo.sourceBuildingId == cargo.warehouseId || cargo.directInput) deliveryTask(plan) else null
        val source = stores[cargo.sourceBuildingId]
        if (source?.type == BuildingType.BUILDER_HUT && cargo.sourceBuildingId != cargo.warehouseId &&
            constructionBufferAmount(source, stores[cargo.warehouseId] ?: continue, cargo.material) != cargo.amount) continue
        if (courier.warehouseId != cargo.warehouseId || cargo.amount !in 1..CivsLogistics.MAX_CARGO ||
            cargo.id != CivsLogistics.shipmentId(snapshot.cityId, worker, courier.cycle, cargo.sourceBuildingId,
                cargo.targetBuildingId, cargo.material, cargo.sourceWorkerId) ||
            remaining(plan) < cargo.amount || (courier.bagRoom[cargo.material] ?: 0) < cargo.amount ||
            roomFor(plan.destinationBuildingId, cargo.material, key?.construction == true) < cargo.amount ||
            cargo.sourceWorkerId?.let { sources[it]?.buildingId != cargo.sourceBuildingId } == true ||
            cargo.sourceWorkerId in busySources || !cargo.redistribution && key != null && (demand[key] ?: 0) < cargo.amount ||
            (cargo.sourceBuildingId == cargo.warehouseId || cargo.directInput) && key == null ||
            cargo.directInput && (snapshot.autonomousStock || source == null || source.outputMaterial == null ||
                key?.construction != true && !source.suppliesInput(stores[plan.destinationBuildingId]?.type, cargo.material) ||
                source.capacity.virtualRoom != null || stores[cargo.warehouseId]?.capacity?.virtualRoom != null ||
                stores[plan.destinationBuildingId]?.capacity?.virtualRoom != null) ||
            cargo.redistribution && !redistributionReady(plan)) continue
        reserve(worker, plan, key)
        rejectedRetained.remove(worker)
    }
    data class Candidate(val plan: CivCourierPlan, val key: CivSupplyTask, val distance: Double,
        val upkeepCollection: Boolean = false)
    val ordered = snapshot.couriers.sortedWith(compareBy<CivSupplyCourier> { lastAssigned[it.workerId] ?: Long.MIN_VALUE }
        .thenBy { it.cycle }.thenBy { it.workerId.toString() })
    fun distance(a: CivPosition, b: CivPosition): Double = sqrt((a.x.toDouble() - b.x).let { it * it } +
        (a.y.toDouble() - b.y).let { it * it } + (a.z.toDouble() - b.z).let { it * it })
    fun collectionNeed(warehouse: CivSupplyStore, material: String, construction: Boolean = true): Long {
        if (!construction && snapshot.constructionId != null) return 0
        val required = demand.entries.sumOf { (key, count) ->
            val target = stores[if (construction) snapshot.constructionTargets[warehouse.id] ?: key.target else key.target]
            if (key.construction == construction && key.material == material && target != null &&
                (construction || target.type == BuildingType.BUILDER_HUT) &&
                distance(warehouse.control, target.control) <= snapshot.maximumTransferDistance &&
                roomFor(target.id, material, required = construction) > 0) count else 0L
        }
        val incoming = assigned.values.filter { it.destinationBuildingId == warehouse.id && it.cargo.material == material }
            .sumOf { it.cargo.amount }
        return (required - (stock[warehouse.id]?.get(material) ?: 0L) - incoming).coerceAtLeast(0)
    }
    // Carried trips temporarily remove every free courier; their queued sources must keep waiting age.
    for (key in ages.keys) {
        checkBudget()
        val source = key.source?.let(stores::get) ?: continue
        val warehouse = stores[key.target] ?: continue
        val producer = key.worker?.let(sources::get)
        val available = if (key.worker == null) {
            if (source.outputMaterial == null && constructionBufferAmount(source, warehouse, key.material) <= 0) continue
            ((stock[source.id]?.get(key.material) ?: 0L) - (source.desiredStock[key.material] ?: 0L)).coerceAtLeast(0)
        } else if (producer?.buildingId == source.id) excess[key.worker]?.get(key.material) ?: 0L else 0L
        if (available > 0 && source.id != warehouse.id &&
            distance(producer?.meeting ?: source.control, warehouse.control) <= snapshot.maximumTransferDistance &&
            (!key.construction || collectionNeed(warehouse, key.material) > 0)) seen += key
    }
    // At most one emergency trip at a time. Never preempt a retained assignment or carried shipment.
    var servingMeals = mealRequests.isNotEmpty() && assigned.values.any { plan ->
        CivSupplyTask(null, null, plan.destinationBuildingId, plan.cargo.material, false) in mealRequests
    }
    var workDue = previousMealsOnly && mealRequests.isNotEmpty()
    for (courier in ordered) {
        checkBudget()
        if (courier.workerId in assigned || courier.workerId in blockedWorkers || courier.workerId in rejectedRetained) continue
        val warehouse = stores[courier.warehouseId] ?: continue
        val candidates = mutableListOf<Candidate>()
        fun offer(source: CivSupplyStore, target: CivSupplyStore, material: String, quantity: Long,
                  key: CivSupplyTask, producer: CivSupplyWorkerSource? = null, redistribution: Boolean = false,
                  directInput: Boolean = false, upkeepCollection: Boolean = false) {
            checkBudget()
            val from = producer?.meeting ?: source.control
            if (source.id == target.id || distance(from, target.control) > snapshot.maximumTransferDistance) return
            if (producer != null && (producer.workerId in busySources || producer.workerId == courier.workerId)) return
            seen += key
            val amount = minOf(CivsLogistics.MAX_CARGO, quantity, courier.bagRoom[material] ?: 0,
                roomFor(target.id, material, key.construction))
            if (amount <= 0 || redistribution && amount != quantity) return
            val cargo = CivCargo(CivsLogistics.shipmentId(snapshot.cityId, courier.workerId, courier.cycle,
                source.id, target.id, material, producer?.workerId), warehouse.id, source.id, target.id,
                producer?.meeting ?: source.entrance, material, amount, sourceWorkerId = producer?.workerId,
                stockResource = if (snapshot.autonomousStock) Resource.valueOf(material) else null,
                redistribution = redistribution, directInput = directInput)
            val plan = CivCourierPlan(cargo, target.id, target.entrance, false)
            if (CivSupplyTrip.of(plan) in blockedTrips || redistribution && !redistributionReady(plan)) return
            candidates += Candidate(plan, key, distance(courier.position, from) + distance(from, target.control), upkeepCollection)
        }
        for ((key, needed) in demand) {
            if (needed <= 0L) continue
            val targetId = if (key.construction) snapshot.constructionTargets[warehouse.id] ?: key.target else key.target
            val target = stores[targetId] ?: continue
            offer(warehouse, target, key.material, minOf(needed, stock[warehouse.id]?.get(key.material) ?: 0), key)
            // A starving village can take a paid ingredient or meal straight to its requested destination.
            if (snapshot.directInputTarget(warehouse, target, key.construction) &&
                (key in mealRequests || roomFor(warehouse.id, key.material) == 0L))
                for (source in stores.values) {
                    checkBudget()
                    if (source.id != warehouse.id && snapshot.directInputRoute(source, target, key.material, key.construction)) {
                        offer(source, target, key.material, minOf(needed, surplus(source, key.material)), key, directInput = true)
                    }
                }
        }
        for (source in stores.values) {
            if (source.outputMaterial == null) {
                if (source.type != BuildingType.BUILDER_HUT) continue
                for (material in stock[source.id].orEmpty().keys) {
                    val count = constructionBufferAmount(source, warehouse, material)
                    if (count > 0 && (courier.bagRoom[material] ?: 0L) >= count && roomFor(warehouse.id, material) >= count)
                        offer(source, warehouse, material, count, CivSupplyTask(source.id, null, warehouse.id, material, false))
                }
                continue
            }
            // A workshop retains its inputs; every other plain excess can leave,
            // including incidental dirt/stone rather than only its advertised output.
            for ((material, available) in stock[source.id].orEmpty()) {
                val count = (available - (source.desiredStock[material] ?: 0)).coerceAtLeast(0)
                if (count > 0) {
                    val key = CivSupplyTask(source.id, null, warehouse.id, material, false)
                    val needed = collectionNeed(warehouse, material)
                    if (needed > 0) offer(source, warehouse, material, minOf(count, needed), key.copy(construction = true))
                    offer(source, warehouse, material, count, key,
                        upkeepCollection = collectionNeed(warehouse, material, construction = false) > 0)
                }
            }
        }
        for (producer in sources.values) {
            val source = stores[producer.buildingId] ?: continue
            for ((material, count) in excess[producer.workerId].orEmpty()) if (count > 0)
                offer(source, warehouse, material, count, CivSupplyTask(source.id, producer.workerId, warehouse.id, material, false), producer)
        }
        // A native depot evacuation is the last ordinary option. One whole removable stack
        // opens its full source; the destination retains an empty slot after its single-stack credit.
        if (!snapshot.autonomousStock) for (source in stores.values) {
            if (!source.canEvacuate() || source.id in evacuated) continue
            for (target in stores.values) {
                if (source.id == target.id || source.id != warehouse.id && target.id != warehouse.id ||
                    !target.canReceiveEvacuation(actualRooms[target.id]?.freeEmptySlots ?: 0)) continue
                for ((material, _) in stock[source.id].orEmpty().toSortedMap()) {
                    val count = redistributionBatch(source, material)
                    if (count <= 0) continue
                    offer(source, target, material, count, CivSupplyTask(source.id, null, target.id, material, false),
                        redistribution = true)
                }
            }
        }
        fun capacityRecovery(candidate: Candidate): Boolean {
            if (candidate.key.worker != null) return false
            val source = candidate.key.source?.let(stores::get) ?: return false
            return source.outputMaterial != null && source.capacity.virtualRoom == null &&
                (source.capacity.outputEmptySlots ?: (source.capacity.emptySlots - PRODUCTION_OUTPUT_HEADROOM)) <= 0
        }
        fun missingWorkTool(candidate: Candidate): Boolean {
            val cargo = candidate.plan.cargo
            if (candidate.key.construction || cargo.redistribution || cargo.sourceWorkerId != null) return false
            return if (cargo.sourceBuildingId == cargo.warehouseId)
                (candidate.plan.destinationBuildingId to cargo.material) in missingWorkTools
            else candidate.plan.destinationBuildingId == cargo.warehouseId && missingWorkTools.any { it.second == cargo.material }
        }
        fun constructionBufferRecovery(candidate: Candidate): Boolean = candidate.key.source?.let(stores::get)?.type ==
            BuildingType.BUILDER_HUT && candidate.plan.cargo.sourceBuildingId != candidate.plan.cargo.warehouseId
        fun ordinaryPriority(candidate: Candidate): Int = when {
            missingWorkTool(candidate) -> -1
            candidate.plan.cargo.redistribution -> 3
            candidate.key.construction || constructionBufferRecovery(candidate) -> 0
            capacityRecovery(candidate) || candidate.key.source == null || candidate.upkeepCollection -> 1
            else -> 2
        }
        // After an all-meal round give pending work one turn, even with one courier. Retained reviews
        // do not spend a turn, and incidental stock collection never forces a detour for an urgent meal.
        val yieldToWork = workDue && candidates.any { it.key !in mealRequests && ordinaryPriority(it) < 2 }
        val selected = candidates.minWithOrNull(compareBy<Candidate> {
            if (it.key !in mealRequests || servingMeals) ordinaryPriority(it)
            else if (yieldToWork) 2 else if (it.key.material == "BREAD") -3 else -2
        }.thenBy { if (it.key.construction && it.key.source != null) 1 else 0 }
            .thenBy { ages[it.key] ?: now }.thenBy { if (capacityRecovery(it)) 0 else 1 }
            .thenByDescending { if (it.key in mealRequests) it.plan.cargo.amount else 0L }
            .thenBy { it.distance }.thenBy { it.plan.cargo.id.toString() }) ?: continue
        reserve(courier.workerId, selected.plan, selected.key)
        if (selected.key in mealRequests) servingMeals = true else workDue = false
        served += selected.key
    }
    val production = snapshot.productionSurvey?.let { survey ->
        previousProduction?.let { previous ->
            CivsProductionOrders.allocate(survey, snapshot, crafts.jobs, previous, now, assigned.values) { store, material ->
                roomFor(store.id, material)
            }
        }
    }
    val staffing = snapshot.provisions?.let { (city, tower) ->
        val occupied = city.workers.groupingBy(CivWorker::assignment).eachCount()
        val depotSlots = city.buildings.filter { building ->
            building.type == BuildingType.WAREHOUSE && (occupied[building.id] ?: 0) in 1 until CivsRules.slots(city, building)
        }.associate { it.id to CivsRules.slots(city, it) }
        val depotWork = assigned.values.groupingBy { it.cargo.warehouseId }.eachCount().toMutableMap()
        val target = tower?.let(stores::get)
        val open = demand.filterKeys { it.target == tower && !it.construction }.toMutableMap()
        if (target != null) for ((key, needed) in open) {
            val material = key.material
            val availableRoom = roomFor(tower, material)
            if (needed <= 0 || availableRoom <= 0) continue
            val depot = depotSlots.keys.mapNotNull(stores::get).filter { source ->
                (depotWork[source.id] ?: 0) < depotSlots.getValue(source.id) && (stock[source.id]?.get(material) ?: 0L) > 0 &&
                    CivsLogistics.withinRoute(snapshot.maximumTransferDistance, source.control, target.control) &&
                    CivSupplyTrip(source.id, null, tower, material) !in blockedTrips
            }.minByOrNull { depotWork[it.id] ?: 0 } ?: continue
            val local = stock.getValue(depot.id)
            val amount = minOf(needed, local.getValue(material), availableRoom, CivsLogistics.MAX_CARGO)
            open[key] = needed - amount
            local[material] = local.getValue(material) - amount
            actualRooms.getValue(tower).take(material, amount)
            depotWork.merge(depot.id, 1, Int::plus)
        }
        val extra = depotWork.filter { (id, count) -> count > (occupied[id] ?: 0) }.toMutableMap()
        val orders = (production ?: previousProduction)?.orders.orEmpty()
        if (tower != null) for (building in city.buildings) {
            if (building.type != BuildingType.TOWN_HALL && building.type != BuildingType.BLACKSMITH) continue
            if (!CivsRules.productionAvailable(city, building)) continue
            val material = CivsProduction.material(building) ?: continue
            val key = CivSupplyTask(null, null, tower, material, false)
            val requested = minOf(open[key] ?: 0L, roomFor(tower, material))
            if (requested <= 0) continue
            val ready = stock.entries.sumOf { (id, goods) -> if (id == tower) 0L else goods[material] ?: 0L }
            val promised = crafts.jobs.values.filter { it.material == material }.sumOf(CivCraftJob::amount) +
                city.workers.sumOf { worker -> orders[worker.id]?.takeIf { it.matches(worker) && it.material == material }
                    ?.let { (it.untilCycle - worker.completedCycles) * it.unitsPerCycle } ?: 0L }
            val count = (requested - ready - promised).coerceAtLeast(0L)
            val inputs = CivsProduction.inputs(city, building)
            val local = stock[building.id].orEmpty()
            val reserved = crafts.required[building.id].orEmpty()
            val funded = inputs.minOfOrNull { (item, cost) -> ((local[item] ?: 0L) - (reserved[item] ?: 0L)).coerceAtLeast(0L) / cost } ?: 0L
            val seats = minOf(count, funded, roomFor(building.id, material), CivsRules.slots(city, building).toLong()).toInt()
            if (seats > (occupied[building.id] ?: 0)) {
                extra[building.id] = seats
                open[key] = (open[key] ?: 0L) - seats
            }
        }
        // Forecast only real, still-uncovered deliveries from busy depots. No extra plan, item or
        // production order is issued here. The next capture must dispatch the newly assigned adult.
        if (!CivsRules.canSupplementCouriers(city)) return@let extra
        val busyDepots = depotSlots.filterKeys { id -> city.workers.none { it.assignment == id && it.id !in assigned } }
        // A depot whose couriers are all carrying has no free courier in the capture. Resolve
        // its construction hut once on the planner thread, using the same reach as a real trip.
        val order = city.construction
        val reliefHuts = if (order == null || demand.none { (key, units) -> key.construction && units > 0L })
            emptyMap() else busyDepots.keys.associateWith { id ->
            snapshot.constructionTargets[id] ?: stores[id]?.let { depot ->
                CivsLogistics.constructionDestination(city, order.buildingId, depot.control)?.id
            }
        }
        relief@ for ((key, needed) in demand) {
            if (needed <= 0L || key.target == tower) continue
            var remaining = needed
            for ((id, slots) in busyDepots) {
                if (!withinBudget()) break@relief
                val busy = depotWork[id] ?: 0
                if (busy >= slots) continue
                val depot = stores[id] ?: continue
                val destination = stores[if (key.construction) reliefHuts[id] ?: continue else key.target] ?: continue
                val material = key.material
                if (depot.id == destination.id || depot.capacity.virtualRoom != null || destination.capacity.virtualRoom != null ||
                    !CivsLogistics.withinRoute(snapshot.maximumTransferDistance, depot.control, destination.control)) continue
                val room = roomFor(destination.id, material, key.construction)
                if (room <= 0L) continue
                var source = depot
                var available = if (CivSupplyTrip(id, null, destination.id, material) in blockedTrips) 0L
                    else stock.getValue(id)[material] ?: 0L
                if (available <= 0L) {
                    // A full depot can still send one helper straight from a producer to the working hut.
                    if (!key.construction || !snapshot.directInputTarget(depot, destination, true) ||
                        roomFor(id, material) > 0L) continue
                    for (candidate in stores.values) {
                        if (!withinBudget()) break@relief
                        val free = surplus(candidate, material)
                        if (free <= 0L || candidate.id == id || !snapshot.directInputRoute(candidate, destination, material, true) ||
                            CivSupplyTrip(candidate.id, null, destination.id, material) in blockedTrips) continue
                        source = candidate
                        available = minOf(free, CivsLogistics.MAX_CARGO)
                        break
                    }
                    if (available <= 0L) continue
                }
                val amount = minOf(remaining, room, available, CivsLogistics.MAX_CARGO * (slots - busy))
                val trips = ((amount - 1) / CivsLogistics.MAX_CARGO + 1).toInt()
                extra[id] = busy + trips
                depotWork[id] = busy + trips
                val local = stock.getValue(source.id)
                local[material] = local.getValue(material) - amount
                reserveRoom(destination.id, material, amount)
                remaining -= amount
                if (remaining == 0L) break
            }
        }
        extra
    }.orEmpty()
    return CivSupplyAllocation(assigned.toMap(), seen.toSet(), served.toSet(), crafts.jobs, production, staffing,
        mealsOnly = served.isNotEmpty() && served.all { it in mealRequests })
}
