package ru.arc.civs

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.plugin.Plugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import java.util.UUID
import java.util.concurrent.CompletableFuture

internal class CivsCargoRequests(
    private val authority: CivsService,
    private val records: CivsCityRecords,
    private val residentSuppliesOwner: () -> CivsResidentSupplies,
    private val plugin: Plugin,
    private val tasks: LifecycleTaskScope,
    private val residentFoods: CivsResidentFoods,
    private val world: CivsWorld,
    private val storage: CivsStorage,
    private val citizens: CivsCitizens,
    private val supply: CivsSupplyDispatcher,
    private val construction: CivsConstructionRuntime,
    private val inventoryJournal: CivsInventoryJournal,
) {
    private val residentSupplies get() = residentSuppliesOwner()
    private val changedCities = linkedSetOf<UUID>()
    private val requestedAt = mutableMapOf<UUID, Long>()
    private var reconciledAt: Long? = null
    private val capacityWrites = mutableSetOf<UUID>()
    private data class CargoWait(val cityId: UUID, val shipmentId: UUID, val destinationId: UUID,
        val storageRevision: Long, val retryAt: Long)
    private val cargoWaits = mutableMapOf<UUID, CargoWait>()
    private val cargoRedirects = mutableSetOf<UUID>()

    fun inputsChanged(cityId: UUID) { changedCities += cityId }
    // Hide stale forecasts immediately, even if an older calculation lands before the next supply pulse.
    fun provisionStaffing(city: Settlement): Map<UUID, Int> =
        if (city.id in changedCities) emptyMap() else supply.provisionStaffing(city)
    fun cityPublished(city: Settlement) {
        if (city.autonomy?.paused == true) {
            supply.suspendPlanning(city.id)
            requestedAt.remove(city.id)
        } else if (CivsAutonomy.legacyStock(city)) inputsChanged(city.id)
        else if (supply.request(city.id)) requestedAt[city.id] = authority.now()
    }
    fun evidenceNeeded(cityId: UUID) {
        if (requestedAt[cityId]?.let { authority.now() - it in 0 until CivsSupplyDispatcher.REFRESH_MILLIS } != true)
            inputsChanged(cityId)
    }
    fun clearObservations() { changedCities.clear(); requestedAt.clear(); reconciledAt = null; cargoWaits.clear(); cargoRedirects.clear() }
    fun forgetObservation(cityId: UUID) {
        changedCities.remove(cityId)
        requestedAt.remove(cityId)
        cargoWaits.entries.removeIf { it.value.cityId == cityId }
    }

    internal fun courierPlan(city: Settlement, worker: CivWorker): CivCourierPlan? {
        worker.cargo?.let { cargo ->
            val target = CivsLogistics.destination(city, cargo) ?: return null
            return CivCourierPlan(cargo, target.id, target.entrance, true)
        }
        if (city.autonomy?.paused == true) return null
        return supply.plan(city.id, worker.id)?.takeIf { plan ->
            worker.assignment == plan.cargo.warehouseId &&
                CivsLogistics.shipmentId(city.id, worker.id, worker.completedCycles, plan.cargo.sourceBuildingId,
                    plan.cargo.targetBuildingId, plan.cargo.material, plan.cargo.sourceWorkerId) == plan.cargo.id
        }
    }

    fun pulseSupply() {
        val now = authority.now()
        val reconcile = reconciledAt?.let { now - it in 0 until CivsSupplyDispatcher.REFRESH_MILLIS } != true
        if (reconcile || changedCities.isNotEmpty()) {
            val changed = changedCities.toSet()
            changedCities.clear()
            val candidates = if (reconcile) records.cities.keys + supply.cityIds() + changed else changed
            if (reconcile) reconciledAt = now
            for (id in candidates) {
                val city = records.cities[id]
                // A paused market can request a stock observation. Its cache and accepted receipts survive idle pulses.
                if (city?.autonomy?.paused == true && city.pendingDeletion == null && id !in records.unhealthy) continue
                if (city != null && supplyRelevant(city)) {
                    val elapsed = requestedAt[id]?.let { now - it }
                    // Idle physical stores still reconcile silent writers on the production review interval.
                    if (id in changed || elapsed == null || elapsed !in 0 until CivsProductionOrders.REVIEW_MILLIS ||
                        elapsed >= CivsSupplyDispatcher.REFRESH_MILLIS && (supply.logisticsPending(id) ||
                            !CivsAutonomy.legacyStock(city) && supply.productionReviewDue(id, now))) {
                        supply.request(id)
                        requestedAt[id] = now
                    }
                } else if (!inventoryJournal.pending(id)) {
                    // Unknown receipts keep their accepted batch reserved until recovery settles the outcome.
                    supply.remove(id)
                    forgetObservation(id)
                }
            }
        }
        if (cargoWaits.isNotEmpty()) {
            for (id in cargoWaits.values.mapTo(hashSetOf(), CargoWait::cityId)) {
                records.cities[id]?.takeIf(::supplyRelevant)?.let(::refreshWaitingCargo)
            }
        }
    }

    private fun supplyRelevant(city: Settlement): Boolean {
        if (city.pendingDeletion != null || city.id in records.unhealthy ||
            city.inventory == null && city.autonomy?.paused != false) return false
        val physical = city.inventory?.mode == CivStorageMode.PHYSICAL
        if (city.autonomy?.paused == false && physical) return authority.settlementActive(city)
        if (CivsAutonomy.legacyStock(city)) return authority.settlementActive(city) && city.workers.any { worker ->
            worker.cargo != null || worker.pendingStock != null || worker.assignment?.let(city::building)?.let {
                it.type == BuildingType.WAREHOUSE || CivsRules.resource(it.type) != null
            } == true
        }
        if (physical && city.workers.isNotEmpty() && (authority.settlementActive(city) ||
                city.workers.any { citizens.residentFeet(it.id) != null })) return true
        return city.workers.any { worker ->
            worker.cargo != null || worker.assignment?.let(city::building)?.let { building ->
                building.type == BuildingType.WAREHOUSE || building.type in CivsCarpentry.workshops || CivsProductionOrders.manages(building)
            } == true
        }
    }

    fun captureSupply(cityId: UUID, retained: Map<UUID, CivCourierPlan>): (() -> CivSupplySnapshot?)? {
        // A known write cannot yield a valid observation. Wait before collecting the resident and road views.
        // An item-only receipt still permits a due production review under its original validation fence.
        val itemReceipt = if (cityId !in records.busy) null else {
            val receipt = storage.supplyReadReceipt(cityId) ?: return null
            if (records.cities[cityId]?.autonomy?.paused == true || !supply.productionReviewDue(cityId, authority.now())) return null
            receipt
        }
        val frame = authority.settlementWorkFrame(cityId) ?: throw CivsRejection("storage-unavailable")
        val city = frame.city.takeIf { it.inventory != null || it.autonomy?.paused == false }
            ?: throw CivsRejection("storage-unavailable")
        if (CivsAutonomy.legacyStock(city)) {
            val capture = storage.startSupplyCapture(city)
            return capture@{
                if (!authority.ready() || cityId in records.unhealthy) throw CivsRejection("storage-unavailable")
                if (cityId in capacityWrites) return@capture null
                if (cityId in records.busy) throw CivsRejection("city-busy")
                if (!capture.step()) return@capture null
                val observed = requireNotNull(capture.result)
                val current = records.cities[cityId] ?: throw CivsRejection("storage-unavailable")
                if (!storage.supplyCaptureCurrent(current, observed)) throw CivsRejection("storage-observation-stale")
                val stores = CivsAutonomousStorage.stores(observed)
                if (current.autonomy?.storage != stores) {
                    capacityWrites += cityId
                    runCatching { authority.mutate(cityId) { live ->
                        if (!storage.supplyCaptureCurrent(live, observed)) throw CivsRejection("storage-observation-stale")
                        val auto = live.autonomy ?: throw CivsRejection("storage-unavailable")
                        CivsRules.validate(live.copy(autonomy = auto.copy(storage = stores), revision = Math.addExact(live.revision, 1)))
                    } }.getOrElse { CompletableFuture.failedFuture(it) }.whenCompleteSync(tasks) { saved, failure ->
                        capacityWrites -= cityId
                        if (failure == null && saved != null) storage.rememberAutonomousCapacity(saved, observed)
                        if (failure == null) CivsDiagnostics.event("autonomous_storage_observed", "city" to cityId,
                            "stores" to stores.size, "empty_slots" to stores.values.sumOf { it.emptySlots },
                            "containers" to stores.values.sumOf { it.containers }, "revision" to saved?.revision)
                        else if (CivsDiagnostics.rejection(failure)?.reason !in setOf("city-busy", "storage-observation-stale"))
                            authority.log("observe autonomous storage $cityId", failure, cityId)
                    }
                    return@capture null
                }
                storage.rememberAutonomousCapacity(current, observed)
                val residents = authority.settlementWorkFrame(cityId)?.residents ?: return@capture null
                CivsAutonomousLogistics.snapshot(current, retained, { residents.courierPosition(cityId, it) },
                    citizens.courierSupplySources(cityId, retained.values.mapNotNullTo(hashSetOf()) { it.cargo.sourceWorkerId }),
                    observed, { residents.courierUnavailable(cityId, it) })
            }
        }
        val capture = CivsSupplyPlanning(city, storage.startSupplyCapture(city), retained,
            { frame.residents.courierPosition(cityId, it) }, { frame.residents.courierUnavailable(cityId, it) }, supply.craftJobs(cityId),
            construction.supplyNeed(city)?.toMap(), itemReceipt = itemReceipt, workReserves = residentSupplies.forestrySaplingReserves(city))
        return {
            if (!authority.ready() || cityId in records.unhealthy) throw CivsRejection("storage-unavailable")
            if (supplyReadReceipt(cityId) != itemReceipt) throw CivsRejection("storage-observation-stale")
            capture.step()?.let { snapshot ->
                if (snapshot.observationOnly) return@let snapshot
                val at = authority.now()
                val survey = if (supply.productionReviewDue(cityId, at)) CivsProductionOrders.survey(city, snapshot, at) else null
                snapshot.copy(requests = snapshot.requests +
                    residentSupplies.upkeepSupplyRequests(city) { id -> snapshot.stores[id]?.stock.orEmpty() },
                    productionSurvey = survey,
                    provisions = if (itemReceipt == null) CivProvisionStaffing.capture(city) else null)
            }
        }
    }

    private fun supplyReadReceipt(cityId: UUID): UUID? = if (cityId !in records.busy) null
        else storage.supplyReadReceipt(cityId) ?: throw CivsRejection("city-busy")

    fun validateProduction(snapshot: CivSupplySnapshot): Boolean {
        val city = records.cities[snapshot.cityId]?.takeIf { authority.ready() && it.id !in records.unhealthy &&
            it.pendingDeletion == null && it.autonomy?.paused != true } ?: return false
        val observation = snapshot.inputKey as? CivSupplyObservation ?: return false
        if (supplyReadReceipt(city.id) != observation.itemReceipt) return false
        if (observation.itemReceipt == null) return true
        val survey = requireNotNull(snapshot.productionSurvey)
        return observation.inputs == civSupplyInputs(city) &&
            (survey.unavailable != null || storage.supplyCaptureCurrent(city, observation.capture,
                survey.knownStores, requireStableContents = true))
    }

    fun validateSupply(snapshot: CivSupplySnapshot, plans: Map<UUID, CivCourierPlan>): Boolean {
        val city = records.cities[snapshot.cityId]?.takeIf { authority.ready() && it.id !in records.busy && it.id !in records.unhealthy } ?: return false
        if (snapshot.autonomousStock) {
            val observation = snapshot.inputKey as? CivAutonomousSupplyObservation ?: return false
            return city.autonomy?.paused == false && observation.inputs == civSupplyInputs(city) &&
                (observation.capture == null || storage.supplyCaptureCurrent(city, observation.capture)) &&
                plans.all { (workerId, plan) -> plan.carrying ||
                    !citizens.courierUnavailable(city.id, workerId) && citizens.courierSourceCurrent(city.id, plan.cargo) }
        }
        val observation = snapshot.inputKey as? CivSupplyObservation ?: return false
        if (observation.inputs != civSupplyInputs(city)) return false
        if (plans.any { (workerId, plan) -> !plan.carrying && citizens.courierUnavailable(city.id, workerId) }) return false
        if (plans.values.any { !it.carrying && it.cargo.sourceWorkerId != null }) return false
        val buildings = if (snapshot.observationOnly || snapshot.craftWorkers.isNotEmpty() || snapshot.provisions != null) snapshot.stores.keys else plans.values.flatMap { plan ->
            if (plan.carrying || plan.cargo.sourceWorkerId != null) listOf(plan.destinationBuildingId)
            else listOf(plan.cargo.sourceBuildingId, plan.destinationBuildingId)
        }.toSet()
        return storage.supplyCaptureCurrent(city, observation.capture, buildings)
    }

    internal fun pickupCargo(cityId: UUID, workerId: UUID, requested: CivCargo): CompletableFuture<Settlement> =
        authority.action("cargo_pickup", null, "city" to cityId, "worker" to workerId, "shipment" to requested.id) {
            authority.afterCityAvailable(cityId) {
                val city = records.cities[cityId] ?: throw CivsRejection("no-city")
                val worker = city.workers.firstOrNull { it.id == workerId } ?: throw CivsRejection("worker-not-found")
                worker.cargo?.let { cargo ->
                    rejectIf(cargo.id != requested.id, "stale-delivery")
                    return@afterCityAvailable CompletableFuture.completedFuture(city)
                }
                val accepted = courierPlan(city, worker)?.takeUnless { it.carrying }?.cargo ?: throw CivsRejection("stale-delivery")
                rejectIf(accepted.id != requested.id || accepted.sourceEntrance != requested.sourceEntrance ||
                    accepted.redistribution != requested.redistribution || accepted.directInput != requested.directInput, "stale-delivery")
                if (accepted.redistribution) {
                    rejectIf(accepted != requested, "stale-delivery")
                    return@afterCityAvailable pickupRedistribution(city, worker, accepted)
                }
                accepted.stockResource?.let { resource ->
                    val source = city.workers.firstOrNull { it.id == accepted.sourceWorkerId } ?: throw CivsRejection("stale-delivery")
                    val amount = minOf(accepted.amount, requested.amount, source.pendingStock?.get(resource) ?: 0L)
                    rejectIf(amount <= 0L, "stale-delivery")
                    val cargo = accepted.copy(amount = amount)
                    citizens.requireCargoPickupArrival(cityId, workerId, cargo)
                    return@afterCityAvailable authority.mutate(cityId) { current ->
                        citizens.requireCargoPickupArrival(cityId, workerId, cargo)
                        CivsLogistics.pickup(current, workerId, cargo, foods = residentFoods)
                    }.thenApply { saved ->
                        supply.release(cityId, workerId)
                        CivsDiagnostics.event("cargo_pickup_committed", "city" to cityId, "worker" to workerId,
                            "shipment" to cargo.id, "stock_resource" to resource, "amount" to amount,
                            "source_worker" to source.id, "source_before" to source.pendingStock?.get(resource),
                            "source_after" to (saved.workers.first { it.id == source.id }.pendingStock?.get(resource) ?: 0L),
                            "carried_after" to saved.workers.first { it.id == workerId }.cargo?.amount, "revision" to saved.revision)
                        saved
                    }
                }
                rejectIf(accepted.sourceWorkerId != null, "stale-delivery")
                rejectIf(accepted.directInput && !CivsLogistics.directInputAllowed(city, accepted), "stale-delivery")
                val builderSource = accepted.sourceBuildingId != accepted.warehouseId &&
                    city.building(accepted.sourceBuildingId)?.type == BuildingType.BUILDER_HUT
                val sourceCount = storage.buildingAvailable(city, accepted.sourceBuildingId,
                    nativeOnly = builderSource && !accepted.directInput)[accepted.material] ?: 0L
                val available = run {
                    val reserve = if (accepted.sourceBuildingId == accepted.warehouseId) 0L else {
                        val constructionReserve = CivsLogistics.constructionBufferReserve(city, accepted.sourceBuildingId,
                            construction.supplyNeed(city)) ?: throw CivsRejection("stale-delivery")
                        val source = city.building(accepted.sourceBuildingId)
                        val forestryReserve = if (source?.type == BuildingType.FORESTER && accepted.material.endsWith("_SAPLING"))
                            residentSupplies.forestrySaplingReserves(city, source.id)[source.id]?.get(accepted.material) ?: 0L else 0L
                        maxOf(source?.let {
                            CivsLogistics.desiredStock(city, it)[accepted.material]
                        } ?: 0L, constructionReserve[accepted.material] ?: 0L, forestryReserve) +
                            (residentSupplies.craftRequired(city, accepted.sourceBuildingId)[accepted.material] ?: 0L)
                    }
                    (sourceCount - reserve).coerceAtLeast(0)
                }
                val needed = if (accepted.sourceBuildingId != accepted.warehouseId && !accepted.directInput) CivsLogistics.MAX_CARGO else {
                    residentSupplies.supplyRequests(city, residentSupplies.localStocks(city)).firstOrNull { request ->
                        request.material == accepted.material &&
                            (request.buildingId == accepted.targetBuildingId ||
                            request.construction && city.construction?.let { order ->
                                CivsRules.constructionStores(city, order.buildingId).any { it.id == accepted.targetBuildingId }
                            } == true)
                    }?.let { (it.needed - it.inTransit).coerceAtLeast(0) } ?: 0L
                }
                val material = Material.valueOf(accepted.material)
                val availableForTrip = minOf(accepted.amount, requested.amount, available, needed,
                    storage.cargoRoom(city, accepted.targetBuildingId, accepted.material))
                val entireStack = city.inventory?.mode == CivStorageMode.PHYSICAL && builderSource
                rejectIf(availableForTrip <= 0L || entireStack && (availableForTrip != accepted.amount ||
                    availableForTrip < material.maxStackSize && availableForTrip != sourceCount), "stale-delivery")
                val offered = accepted.copy(amount = availableForTrip)
                rejectIf(!CivsLogistics.validCargo(city, offered), "stale-delivery")
                val bagRoom = CivsEquipment.supplyRoom(worker, material).toLong()
                rejectIf(bagRoom <= 0L || entireStack && bagRoom < availableForTrip, "resident-inventory-full")
                val cargo = if (bagRoom >= availableForTrip) offered else offered.copy(amount = bagRoom)
                citizens.requireStorageArrival(cityId, workerId, cargo.sourceBuildingId)
                val carriedBefore = CivsEquipment.plainCount(worker, cargo.material)
                authority.inventoryMutation(cityId, { storage.prepareCargoPickup(it, cargo, workerId) }, keepViewersOpen = true) { before, inventory ->
                    CivsLogistics.pickup(before, workerId, cargo, supply.craftJobs(cityId).mapValues { it.value.inputs }, residentFoods).copy(inventory = inventory)
                }.thenApply { saved ->
                    CivsDiagnostics.event("cargo_pickup_committed", "city" to cityId, "worker" to workerId,
                        "shipment" to cargo.id, "material" to cargo.material, "amount" to cargo.amount,
                        "source" to cargo.sourceBuildingId, "source_worker" to cargo.sourceWorkerId,
                        "carried_before" to carriedBefore,
                        "carried_after" to CivsEquipment.plainCount(saved.workers.first { it.id == workerId }, cargo.material),
                        "revision" to saved.revision)
                    supply.release(cityId, workerId)
                    saved
                }
            }
        }.whenComplete { _, failure ->
            val current = if (!records.closed) supply.plan(cityId, workerId)?.cargo else null
            val reason = CivsDiagnostics.rejection(failure)?.reason
            if (!records.closed && failure != null && cityId !in records.unhealthy && current?.id == requested.id &&
                current.sourceEntrance == requested.sourceEntrance &&
                reason in setOf("stale-delivery", "materials-missing", "storage-full", "route-unreachable", "building-not-found",
                    "control-missing", "storage-transaction-too-large", "lands-denied", "storage-unavailable", "resident-inventory-full"))
                supply.release(cityId, workerId, failed = true, blockTrip = reason != "resident-inventory-full")
        }

    private fun pickupRedistribution(expected: Settlement, worker: CivWorker, cargo: CivCargo): CompletableFuture<Settlement> {
        fun reservations(city: Settlement): Collection<CivCourierPlan> = supply.retained(city.id).values
            .filter { it.cargo.id != cargo.id }
        fun admit(accepted: Settlement, fenced: Boolean) {
            val current = records.cities[accepted.id] ?: throw CivsRejection("no-city")
            rejectIf(!authority.ready() || current != accepted || current.id in records.unhealthy ||
                inventoryJournal.pending(current.id) || (current.id in records.busy) != fenced ||
                !storage.hasClaim(current) || current.workers.firstOrNull { it.id == worker.id } != worker ||
                !CivsLogistics.redistributionAllowed(current, cargo), "stale-delivery")
            citizens.requireStorageArrival(current.id, worker.id, cargo.sourceBuildingId)
            val local = residentSupplies.localStocks(current)
            val required = residentSupplies.supplyRequests(current, local)
                .filter { it.material == cargo.material }.groupBy { it.buildingId to it.construction }
                .values.sumOf { same -> same.maxOf { (it.needed - it.inTransit).coerceAtLeast(0) } }
            val otherDebits = reservations(current).filter { !it.carrying && it.cargo.sourceWorkerId == null &&
                it.cargo.sourceBuildingId == cargo.sourceBuildingId && it.cargo.material == cargo.material }.sumOf { it.cargo.amount }
            val retain = maxOf(CivsLogistics.desiredStock(current, requireNotNull(current.building(cargo.sourceBuildingId)))[cargo.material] ?: 0L,
                supply.observation(current.id)?.stockTargets?.get(cargo.sourceBuildingId)?.get(cargo.material) ?: 0L)
            val count = local(cargo.sourceBuildingId)[cargo.material] ?: 0L
            rejectIf(count - required - otherDebits - retain < cargo.amount, "materials-missing")
            rejectIf(CivsEquipment.supplyRoom(worker, Material.valueOf(cargo.material)).toLong() < cargo.amount, "resident-inventory-full")
            if (fenced) storage.requireRedistributionCapacity(current, cargo, reservations(current))
        }
        var freedSlots = 0
        return authority.inventoryMutation(expected.id, { current ->
            admit(current, false)
            storage.prepareRedistributionPickup(current, worker.id, cargo, reservations(current)) {
                citizens.requireStorageArrival(current.id, worker.id, cargo.sourceBuildingId)
            }.also { plan -> freedSlots = plan.changes.count { it.after == null } }
        }, keepViewersOpen = true, freshAdmission = { current -> admit(current, true) }) { current, inventory ->
            CivsLogistics.pickup(current, worker.id, cargo, foods = residentFoods).copy(inventory = inventory)
        }.thenApply { saved ->
            supply.release(expected.id, worker.id)
            CivsDiagnostics.event("cargo_redistribution_pickup_committed", "city" to expected.id, "worker" to worker.id,
                "shipment" to cargo.id, "source" to cargo.sourceBuildingId, "destination" to cargo.targetBuildingId,
                "material" to cargo.material, "amount" to cargo.amount, "freed_slots" to freedSlots,
                "carried_after" to CivsEquipment.plainCount(saved.workers.single { it.id == worker.id }, cargo.material),
                "revision" to saved.revision)
            saved
        }
    }

    internal fun dropoffCargo(cityId: UUID, workerId: UUID, requested: CivCargo, destinationId: UUID): CompletableFuture<Settlement> =
        authority.action("cargo_dropoff", null, "city" to cityId, "worker" to workerId, "shipment" to requested.id) {
            authority.afterCityAvailable(cityId) {
                val city = records.cities[cityId] ?: throw CivsRejection("no-city")
                val cargo = city.workers.firstOrNull { it.id == workerId }?.cargo ?: throw CivsRejection("stale-delivery")
                rejectIf(cargo.id != requested.id || CivsLogistics.destination(city, cargo)?.id != destinationId, "stale-delivery")
                val physical = city.inventory?.mode == CivStorageMode.PHYSICAL && cargo.inventoryBacked && cargo.stockResource == null
                val nearby = physical && citizens.requireCargoDropoffArrival(cityId, workerId, destinationId, cargo)
                if (!physical) citizens.requireStorageArrival(cityId, workerId, destinationId)
                cargo.stockResource?.let { resource ->
                    return@afterCityAvailable authority.mutate(cityId) { current ->
                        citizens.requireStorageArrival(cityId, workerId, destinationId)
                        rejectIf(CivsLogistics.destination(current, cargo)?.id != destinationId, "stale-delivery")
                        residentSupplies.requireAutonomousDepotStorage(current)
                        CivsLogistics.unload(current, workerId, cargo.id, authority.now())
                    }.thenApply { saved ->
                        supply.release(cityId, workerId)
                        construction.materialsChanged(cityId)
                        CivsDiagnostics.event("cargo_dropoff_committed", "city" to cityId, "worker" to workerId,
                            "shipment" to cargo.id, "stock_resource" to resource, "amount" to cargo.amount,
                            "source_worker" to cargo.sourceWorkerId, "destination" to destinationId,
                            "stock_before" to city.stock[resource], "stock_after" to saved.stock[resource], "revision" to saved.revision)
                        saved
                    }
                }
                if (physical && availableCargoRoom(city, destinationId, cargo.material) < cargo.amount)
                    return@afterCityAvailable fullCargoDropoff(city, workerId, cargo, destinationId)
                val carriedBefore = CivsEquipment.plainCount(city.workers.first { it.id == workerId }, cargo.material)
                val at = authority.now()
                val delivery = try {
                    authority.inventoryMutation(cityId, { current ->
                        rejectIf(current.workers.firstOrNull { it.id == workerId }?.cargo != cargo ||
                            CivsLogistics.destination(current, cargo)?.id != destinationId, "stale-delivery")
                        if (physical) {
                            storage.prepareCarriedCargoDropoff(current, workerId, cargo, destinationId, at) {
                                citizens.requireCargoDropoffArrival(cityId, workerId, destinationId, cargo)
                            }
                        } else {
                            citizens.requireStorageArrival(cityId, workerId, destinationId)
                            storage.prepareCargoDropoff(current, cargo, destinationId)
                        }
                    }, keepViewersOpen = true) { before, inventory ->
                        CivsLogistics.unload(before, workerId, cargo.id, at).copy(inventory = inventory)
                    }
                } catch (failure: CivsRejection) {
                    if (physical && failure.reason == "storage-full") {
                        // Only the control filled during the trip. Reach the ordinary aisle for this building's other holders.
                        if (nearby && availableCargoRoom(city, destinationId, cargo.material) >= cargo.amount)
                            throw CivsRejection("route-unreachable")
                        return@afterCityAvailable fullCargoDropoff(city, workerId, cargo, destinationId)
                    }
                    throw failure
                }
                delivery.whenComplete { saved, failure ->
                    if (failure == null) {
                        cargoWaits.remove(workerId)
                        supply.release(cityId, workerId)
                        construction.materialsChanged(cityId)
                        CivsDiagnostics.event("cargo_dropoff_committed", "city" to cityId, "worker" to workerId,
                            "shipment" to cargo.id, "material" to cargo.material, "amount" to cargo.amount,
                            "source_worker" to cargo.sourceWorkerId, "carried_before" to carriedBefore,
                            "carried_after" to CivsEquipment.plainCount(saved.workers.first { it.id == workerId }, cargo.material),
                            "destination" to destinationId, "revision" to saved.revision)
                    }
                }
            }
        }

    private fun availableCargoRoom(city: Settlement, destinationId: UUID, material: String): Long =
        try { storage.redirectCargoRoom(city, destinationId, material) } catch (_: CivsRejection) { 0L }

    private fun waitForCargoRoom(city: Settlement, workerId: UUID, cargo: CivCargo, destinationId: UUID) {
        cargoWaits[workerId] = CargoWait(city.id, cargo.id, destinationId, storage.supplyRevision(city.id),
            Math.addExact(authority.now(), 30_000L))
    }

    private fun redirectFullCargo(city: Settlement, workerId: UUID, cargo: CivCargo, failedDestinationId: UUID): CompletableFuture<Settlement>? {
        if (workerId in cargoRedirects || city.id in records.busy || city.id in records.unhealthy ||
            inventoryJournal.pending(city.id)) return null
        val feet = citizens.courierPosition(city.id, workerId) ?: return null
        val target = CivsLogistics.redirectDestination(city, cargo, failedDestinationId, feet) { id, material ->
            availableCargoRoom(city, id, material)
        } ?: return null
        cargoRedirects += workerId
        val redirect = runCatching { authority.mutate(city.id) { current ->
            val actual = citizens.courierPosition(city.id, workerId) ?: throw CivsRejection("route-unreachable")
            val liveTarget = current.building(target.id) ?: throw CivsRejection("building-not-found")
            rejectIf(inventoryJournal.pending(current.id) ||
                !CivsLogistics.withinRoute(current, actual, requireNotNull(liveTarget.control)) ||
                availableCargoRoom(current, target.id, cargo.material) < cargo.amount, "storage-full")
            CivsLogistics.redirect(current, workerId, cargo, target.id)
        } }.getOrElse { cargoRedirects -= workerId; throw it }
        redirect.whenCompleteSync(tasks) { saved, failure ->
            cargoRedirects -= workerId
            if (failure == null && saved != null) {
                cargoWaits.remove(workerId)
                supply.release(city.id, workerId)
                citizens.retryCargoDelivery(city.id, workerId, cargo.id)
                CivsDiagnostics.event("cargo_redirected", "city" to city.id, "worker" to workerId,
                    "shipment" to cargo.id, "material" to cargo.material, "amount" to cargo.amount,
                    "original_target" to cargo.targetBuildingId, "previous_destination" to failedDestinationId,
                    "destination" to target.id, "revision" to saved.revision)
            }
        }
        return redirect
    }

    private fun fullCargoDropoff(city: Settlement, workerId: UUID, cargo: CivCargo, destinationId: UUID): CompletableFuture<Settlement> {
        waitForCargoRoom(city, workerId, cargo, destinationId)
        val redirect = redirectFullCargo(city, workerId, cargo, destinationId)
        return if (redirect == null) CompletableFuture.failedFuture(
            CivsRejection("storage-full", mapOf("retry_millis" to "30000")))
        else redirect.thenCompose { CompletableFuture.failedFuture(CivsRejection("storage-full")) }
    }

    /** A full city is sampled only on native inventory change or a bounded retry, never on every actor pulse. */
    private fun refreshWaitingCargo(city: Settlement) {
        if (city.id in records.busy || city.id in records.unhealthy || inventoryJournal.pending(city.id)) return
        val revision = storage.supplyRevision(city.id)
        val entry = cargoWaits.entries.firstOrNull { (workerId, wait) -> wait.cityId == city.id &&
            workerId !in cargoRedirects && (wait.storageRevision != revision || authority.now() >= wait.retryAt) } ?: return
        val workerId = entry.key
        val cargo = city.workers.firstOrNull { it.id == workerId }?.cargo?.takeIf { it.id == entry.value.shipmentId }
        if (cargo == null) { cargoWaits.remove(workerId); return }
        val target = CivsLogistics.destination(city, cargo)
        waitForCargoRoom(city, workerId, cargo, target?.id ?: entry.value.destinationId)
        if (target != null && availableCargoRoom(city, target.id, cargo.material) >= cargo.amount) {
            if (citizens.retryCargoDelivery(city.id, workerId, cargo.id)) {
                cargoWaits.remove(workerId)
                supply.request(city.id)
            } else cargoWaits[workerId] = CargoWait(city.id, cargo.id, target.id, revision, authority.now() + 1_000L)
        } else runCatching { redirectFullCargo(city, workerId, cargo, target?.id ?: entry.value.destinationId) }
            .onFailure { failure ->
                if (failure !is CivsRejection) authority.log("redirect waiting cargo ${cargo.id}", failure, city.id)
            }
    }

    internal fun collectionAvailable(cityId: UUID): Boolean {
        val city = records.cities[cityId] ?: return false
        return authority.ready() && city.pendingDeletion == null && cityId !in records.busy && cityId !in records.unhealthy &&
            !inventoryJournal.pending(cityId)
    }

    private fun collectionReserve(city: Settlement, worker: CivWorker): Map<String, Long> =
        CivsLogistics.workerReserve(city, worker, residentSupplies.workInputReserve(city, worker), residentFoods)

    internal fun collectedHome(city: Settlement, worker: CivWorker): CivCollectedHome? {
        if (!collectionAvailable(city.id) || worker.hasCollectedItems != true) return null
        val home = civsCollectionHome(city, worker) ?: return null
        val reserve = collectionReserve(city, worker)
        val surplus = CivsEquipment.homeSurplus(worker, reserve).isNotEmpty()
        return CivCollectedHome(home.id, if (surplus) storage.homeDestination(city, worker, reserve) else null, surplus)
    }

    internal fun pickupGround(cityId: UUID, workerId: UUID, entities: List<UUID>): CompletableFuture<Settlement> =
        authority.action("resident_ground_pickup", null, "city" to cityId, "worker" to workerId, "entities" to entities.size) {
            collectedMutation(cityId, workerId) { city, feet -> storage.prepareGroundPickup(city, workerId, entities, feet) }
        }

    fun collectForestryLeafLoot(cityId: UUID, workerId: UUID, entities: List<UUID>): CompletableFuture<Settlement> =
        authority.action("forestry_leaf_loot", null, "city" to cityId, "worker" to workerId, "entities" to entities.size) {
            rejectIf(!collectionAvailable(cityId), "city-busy")
            val city = records.cities.getValue(cityId)
            collectedReceipt(city, workerId) { storage.prepareForestryLeafLoot(city, workerId, entities) }
        }

    internal fun depositCollected(cityId: UUID, workerId: UUID, destination: CivPosition?): CompletableFuture<Settlement> =
        authority.action("resident_home_deposit", null, "city" to cityId, "worker" to workerId) {
            val city = records.cities[cityId] ?: throw CivsRejection("no-city")
            rejectIf(!collectionAvailable(cityId), "city-busy")
            val worker = city.workers.firstOrNull { it.id == workerId } ?: throw CivsRejection("worker-not-found")
            val reserve = collectionReserve(city, worker)
            if (CivsEquipment.homeSurplus(worker, reserve).isEmpty()) {
                if (worker.hasCollectedItems != true) CompletableFuture.completedFuture(city)
                else authority.mutate(cityId) { current -> CivsRules.validate(current.copy(workers = current.workers.map {
                    if (it.id == workerId) it.copy(hasCollectedItems = false) else it
                }, revision = current.revision + 1)) }
            } else {
                val feet = collectionFeet(city, workerId, allowNight = true)
                collectedReceipt(city, workerId) {
                    storage.prepareHomeDeposit(city, workerId, destination ?: throw CivsRejection("storage-unavailable"), feet, reserve)
                }
            }
        }

    fun collectedMutation(cityId: UUID, workerId: UUID,
        prepare: (Settlement, Location) -> CivCollectedPlan): CompletableFuture<Settlement> {
        authority.checkMain()
        rejectIf(!collectionAvailable(cityId), "city-busy")
        val city = records.cities.getValue(cityId)
        val feet = collectionFeet(city, workerId)
        return collectedReceipt(city, workerId) { prepare(city, feet) }
    }

    private fun collectionFeet(city: Settlement, workerId: UUID, allowNight: Boolean = false): Location {
        val feet = citizens.residentCollectionFeet(workerId, allowNight) ?: throw CivsRejection("worker-too-far")
        rejectIf(feet.world?.uid != city.worldId, "wrong-world")
        return feet
    }

    private fun collectedReceipt(city: Settlement, workerId: UUID,
        prepare: () -> CivCollectedPlan): CompletableFuture<Settlement> {
        val id = UUID.randomUUID()
        storage.reserve(city, id)
        val tx = try {
            val prepared = prepare()
            val transfer = prepared.transfer ?: run { storage.unlock(id); return CompletableFuture.completedFuture(city) }
            val after = city.copy(workers = city.workers.map { if (it.id == workerId) prepared.worker else it },
                revision = city.revision + 1)
            CivInventoryTransaction(id, city.id, city.revision, after, emptyList(), collected = transfer).also { storage.seal(it) }
        } catch (failure: Exception) {
            storage.unlock(id)
            throw failure
        }
        authority.reserveCity(city.id)
        return inventoryJournal.submitNative(city, tx, local = true)
    }

    fun validateNativeCollected(tx: CivInventoryTransaction) {
        val collected = requireNotNull(tx.collected)
        rejectIf(storage.collectedBeforeState(tx) != CivInventoryApplyResult.Applied, "stale-delivery")
        if (collected.forestryLeafLoot != null) return // Exact PDC source, workplace and Lands checks live in the shared native fence.
        if (collected.food?.materialized?.let { it > 0 } == true) return
        collected.food?.servingFor?.let { guest ->
            citizens.validateTavernPickup(tx.cityId, collected.workerId, guest,
                requireNotNull(collected.food).buildingId, requireNotNull(collected.food).material,
                requireNotNull(collected.food).servingTicket ?: throw CivsRejection("stale-meal"))
        }
        val feet = citizens.residentCollectionFeet(collected.workerId, allowNight = collected.homeId != null)
            ?: throw CivsRejection("worker-too-far")
        val world = plugin.server.getWorld(tx.after.worldId) ?: throw CivsRejection("storage-unavailable")
        rejectIf(feet.world?.uid != world.uid, "wrong-world")
        collected.ground.forEach { change ->
            val item = world.getEntity(change.entityId) as? org.bukkit.entity.Item ?: throw CivsRejection("stale-delivery")
            rejectIf(!civsCanCollect(feet, item, collected.workerId), "worker-too-far")
        }
        val food = collected.food
        val nearbyFoodPickup = food != null && CivsResidentFood.allowsNearbyPickup(tx.after, food.servingFor, food.servingTicket)
        collected.containers.forEach {
            rejectIf(!civsCanReachContainer(feet, it.container, nearbyFoodPickup), "worker-too-far")
        }
    }

    private fun rejectIf(condition: Boolean, reason: String) { if (condition) throw CivsRejection(reason) }
}
