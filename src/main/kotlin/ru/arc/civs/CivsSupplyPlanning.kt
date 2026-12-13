package ru.arc.civs

import org.bukkit.Material
import java.util.UUID

/** Use the existing hunger penalty threshold. Routine changes above it need no new allocation. */
private fun Settlement.urgentMeals() = autonomy?.paused == false && inventory?.mode == CivStorageMode.PHYSICAL &&
    workers.any { CivsResidents.hunger(it) <= 6 }

/** Only supply inputs participate in optimistic validation, never the city's general revision. */
internal fun civSupplyInputs(city: Settlement): Any = listOf(
    city.worldId, city.center, city.radius, city.buildings, city.construction, city.pendingDeletion, city.research,
    city.inventory?.mode, city.inventory?.containers, city.inventory?.constructionBuffers, city.autonomy?.paused, city.autonomy?.storage,
    city.settings?.garrisonSupplies == true,
    city.settings?.garrisonReplacement,
    city.inventory?.takeIf { it.mode == CivStorageMode.VIRTUAL },
    city.workers.map { listOf(it.id, it.assignment, it.completedCycles, it.inventory, it.items, it.cargo, it.pendingStock, it.childMinutes != null) },
    city.stock.takeIf { city.autonomy != null }, city.urgentMeals(),
)

/** Owner metadata is stripped before dispatch; no native inventory or callback enters the worker. */
internal data class CivSupplyObservation(val inputs: Any, val capture: CivSupplyCaptureResult, val itemReceipt: UUID? = null)

internal fun CivSupplySnapshot.missingWorkTool(request: CivSupplyRequest): Boolean {
    val target = stores[request.buildingId] ?: return false
    return !request.construction && request.needed > request.inTransit && target.type in CivsWorksites.TYPES &&
        target.type?.let(CivsResidents::tool) == request.material && (target.stock[request.material] ?: 0L) == 0L
}

/** Stock estimates include a staffed depot even while its courier is finishing another job. */
internal fun CivSupplySnapshot.canSupply(source: CivSupplyStore, relaysInReachOfTarget: List<CivSupplyStore>): Boolean {
    fun reachable(relay: CivSupplyStore) = CivsLogistics.withinRoute(maximumTransferDistance, source.control, relay.control)
    if (source.type != BuildingType.WAREHOUSE) return source.outputMaterial != null && relaysInReachOfTarget.any(::reachable)
    return relaysInReachOfTarget.any { it.id == source.id } || source.canEvacuate() &&
        relaysInReachOfTarget.any { it.canReceiveEvacuation() && reachable(it) }
}

internal fun CivSupplySnapshot.directInputTarget(warehouse: CivSupplyStore, target: CivSupplyStore, construction: Boolean): Boolean =
    !autonomousStock && warehouse.id != target.id && warehouse.capacity.virtualRoom == null && target.capacity.virtualRoom == null &&
        (!construction || constructionId != null && target.type == BuildingType.BUILDER_HUT)

internal fun CivSupplySnapshot.directInputRoute(source: CivSupplyStore, target: CivSupplyStore, material: String, construction: Boolean): Boolean =
    source.id != target.id && source.outputMaterial != null && source.capacity.virtualRoom == null &&
        (construction || source.suppliesInput(target.type, material)) && CivsLogistics.withinRoute(maximumTransferDistance, source.control, target.control)

internal fun CivSupplySnapshot.demandBeforeEvacuation(jobs: Map<UUID, CivCraftJob> = craftJobs): Map<String, Long> {
    if (stores.values.none(CivSupplyStore::canEvacuate)) return emptyMap()
    val craftRequests = if (jobs.isEmpty()) emptyList() else CivsCarpentry.committedInputs(this, jobs).requests
    return workRequests(craftRequests).values.groupingBy(CivSupplyRequest::material).fold(0L) { sum, request ->
        sum + (request.needed - request.inTransit).coerceAtLeast(0)
    }
}

internal fun CivSupplySnapshot.exportableAmount(source: CivSupplyStore, material: String, surplus: Long,
    relaysInReachOfTarget: List<CivSupplyStore>, demand: Map<String, Long>): Long {
    if (source.type != BuildingType.WAREHOUSE || relaysInReachOfTarget.any { it.id == source.id }) return surplus
    val reserve = maxOf(source.desiredStock[material] ?: 0L, stockTargets[source.id]?.get(material) ?: 0L)
    return minOf(surplus, source.evacuationBatch(material, stackSizes[material], reserve, demand[material] ?: 0L))
}

internal class CivsSupplyPlanning(
    private val city: Settlement,
    private val capture: CivsSupplyCapture,
    private val retained: Map<UUID, CivCourierPlan>,
    private val position: (UUID) -> CivPosition?,
    private val unavailable: (UUID) -> Boolean,
    private val crafts: Map<UUID, CivCraftJob> = emptyMap(),
    private val constructionNeed: Map<String, Long>? = null,
    private val itemReceipt: UUID? = null,
    private val workReserves: Map<UUID, Map<String, Long>> = emptyMap(),
) {
    private var stores: Map<UUID, CivSupplyStore>? = null
    private var requests = emptyList<CivSupplyRequest>()
    private val couriers = mutableListOf<CivSupplyCourier>()
    private val craftWorkers = mutableListOf<CivCraftWorker>()
    private var materials = emptyMap<String, Material>()
    private var workerIndex = 0

    fun step(): CivSupplySnapshot? {
        if (stores == null) {
            if (!capture.step()) return null
            stores = requireNotNull(capture.result).stores.mapNotNull { (id, observed) ->
                val building = city.building(id)?.takeIf { it.control != null } ?: return@mapNotNull null
                val stock = city.inventory?.sourceStock(id, observed.stock) ?: observed.stock
                val buffered = city.inventory?.bufferStock(id).orEmpty()
                val reserved = CivsLogistics.desiredStock(city, building).toMutableMap()
                workReserves[id]?.forEach { (material, count) -> reserved.merge(material, count, Math::max) }
                // Unknown paid bills protect every observed plain item rather than authorizing surplus.
                (CivsLogistics.constructionBufferReserve(city, id, constructionNeed) ?: stock).forEach { (material, count) ->
                    reserved.merge(material, count, Math::max)
                }
                id to CivSupplyStore(id, building.entrance, requireNotNull(building.control), stock,
                    reserved.toMap(),
                    CivsProduction.material(building).takeIf { building.phase == BuildingPhase.ACTIVE && !CivsRules.isBuilder(city, building) },
                    observed.capacity, building.type,
                    redistributionDepot = city.autonomy?.paused == false && city.inventory?.mode == CivStorageMode.PHYSICAL &&
                        building.phase == BuildingPhase.ACTIVE && building.type in setOf(BuildingType.WAREHOUSE, BuildingType.TOWN_HALL) &&
                        observed.unavailable == 0 && observed.containers in 1..64 && observed.key.upgradingOrder == null,
                    bufferedStock = buffered, alternateOutputs = CivsLogistics.alternateProducerOutputs(city, building))
            }.toMap()
            if (city.autonomy?.paused == true) {
                val observation = CivSupplyObservation(civSupplyInputs(city), requireNotNull(capture.result), itemReceipt)
                return CivSupplySnapshot(city.id, observation, requireNotNull(stores), emptyList(), emptyList(),
                    emptyList(), emptyMap(), emptyMap(), observationOnly = true)
            }
            requests = CivsLogistics.requests(city, workReserves) { stores?.get(it)?.stock.orEmpty() }
            // The universe also includes arbitrary plain excess such as gravel and dirt.
            val names = requests.mapTo(linkedSetOf(), CivSupplyRequest::material)
            stores.orEmpty().values.forEach { names += it.stock.keys }
            for (worker in city.workers) for (item in CivsEquipment.slots(worker)) if (item != null) names += item.material
            if (city.buildings.any { it.type in CivsCarpentry.workshops }) names += CivsCarpentry.materials
            materials = buildMap(names.size) {
                for (name in names) {
                    val type = Material.getMaterial(name) ?: continue
                    if (type.isItem && !type.isAir) put(name, type)
                }
            }
            return null
        }
        if (workerIndex < city.workers.size) {
            val worker = city.workers[workerIndex++]
            val building = worker.assignment?.let(city::building)
            if (worker.cargo == null && !CivsResidents.isChild(worker) && building?.type in CivsCarpentry.workshops && building != null &&
                CivsRules.productionAvailable(city, building) && building.control != null) {
                val processor = building.type in CivsCarpentry.processors
                craftWorkers += CivCraftWorker(worker.id, building.id, worker.completedCycles, building.level,
                    CivsEquipment.available(worker, emptyMap()).toMap(), CivsEquipment.hasAxe(worker), building.type,
                    if (building.type == BuildingType.SAWMILL) null else CivsProduction.options(city, building).toSet(),
                    if (!processor) null else building.production ?: CivsProduction.material(building).takeIf { city.autonomy == null })
            }
            if (worker.cargo == null && !unavailable(worker.id) && !CivsResidents.isChild(worker) && building?.type == BuildingType.WAREHOUSE &&
                building.phase == BuildingPhase.ACTIVE && building.control != null) {
                val items = CivsEquipment.slots(worker)
                couriers += CivSupplyCourier(worker.id, building.id, worker.completedCycles,
                    position(worker.id) ?: building.entrance,
                    materials.mapValues { (_, type) -> CivsEquipment.supplyRoom(items, type).toLong() })
            }
            return null
        }
        val existing = retained.mapNotNull { (workerId, plan) ->
            val worker = city.workers.firstOrNull { it.id == workerId } ?: return@mapNotNull null
            if (!plan.carrying && plan.cargo.sourceWorkerId != null) return@mapNotNull null
            if (worker.cargo == null && unavailable(workerId)) return@mapNotNull null
            val warehouse = city.building(plan.cargo.warehouseId)
            if (warehouse == null || worker.assignment != warehouse.id || warehouse.type != BuildingType.WAREHOUSE ||
                warehouse.phase != BuildingPhase.ACTIVE || warehouse.control == null ||
                CivsLogistics.shipmentId(city.id, worker.id, worker.completedCycles, plan.cargo.sourceBuildingId,
                    plan.cargo.targetBuildingId, plan.cargo.material, plan.cargo.sourceWorkerId) != plan.cargo.id)
                return@mapNotNull null
            val source = city.building(plan.cargo.sourceBuildingId) ?: return@mapNotNull null
            val target = CivsLogistics.destination(city, plan.cargo) ?: return@mapNotNull null
            if (target.id != plan.destinationBuildingId || target.entrance != plan.destinationEntrance ||
                target.control == null || source.control == null ||
                plan.cargo.sourceWorkerId == null && source.entrance != plan.cargo.sourceEntrance ||
                plan.cargo.sourceWorkerId?.let { id -> city.workers.none { it.id == id && it.assignment == source.id } } == true)
                return@mapNotNull null
            workerId to plan
        }.toMap().toMutableMap()
        city.workers.forEach { worker -> worker.cargo?.let { cargo ->
            CivsLogistics.destination(city, cargo)?.let { target ->
                existing[worker.id] = CivCourierPlan(cargo, target.id, target.entrance, true)
            }
        } }
        val constructionTargets = city.construction?.let { order ->
            couriers.mapNotNull { courier ->
                val source = stores?.get(courier.warehouseId) ?: return@mapNotNull null
                CivsLogistics.constructionDestination(city, order.buildingId, source.control)?.let { courier.warehouseId to it.id }
            }.toMap()
        }.orEmpty()
        return CivSupplySnapshot(city.id, CivSupplyObservation(civSupplyInputs(city), requireNotNull(capture.result), itemReceipt),
            requireNotNull(stores),
            requests, couriers.toList(), emptyList(), existing.toMap(), materials.mapValues { it.value.maxStackSize },
            constructionTargets, craftWorkers.toList(), crafts.toMap(), constructionId = city.construction?.id,
            stockTargets = CivsCarpentry.stockTargets(city), maximumTransferDistance = CivsLogistics.maximumTransferDistance(city),
            urgentMeals = city.urgentMeals())
    }
}
