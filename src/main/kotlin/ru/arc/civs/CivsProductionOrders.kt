package ru.arc.civs

import java.util.UUID

/** A finite permission to start work. Items, paid trees and transfers remain with their normal receipt owners. */
internal data class CivProductionOrder(val buildingId: UUID, val configured: String, val material: String,
    val fromCycle: Long, val untilCycle: Long, val unitsPerCycle: Long, val anyTimber: Boolean = false) {
    fun matches(worker: CivWorker): Boolean = worker.assignment == buildingId && worker.cargo == null &&
        worker.completedCycles in fromCycle until untilCycle
    fun matches(building: CivBuilding): Boolean = building.id == buildingId && CivsProduction.material(building) == configured
    fun allows(material: String): Boolean = this.material == material || anyTimber && CivsCarpentry.timberFamily(material)
}

/** Only immutable settlement values and the unique native count cross to the supply worker. */
internal data class CivProductionSurvey(val city: Settlement, val plainStock: Map<String, Long>?,
    val capturedAt: Long?, val unavailable: String?, val knownStores: Set<UUID>? = null,
    val sharedBread: Map<Set<UUID>, Long> = emptyMap())
internal data class CivProductionBoard(val orders: Map<UUID, CivProductionOrder> = emptyMap(),
    val timber: CivsForestrySurplus.Decision? = null, val capturedAt: Long? = null, val reviewedAt: Long? = null,
    val failure: String? = null, val partial: Boolean = false, val quarryStock: CivsQuarryStock? = null)

internal object CivsProductionOrders {
    const val REVIEW_MILLIS = 30_000L
    const val MAX_CYCLES = 4L

    fun manages(building: CivBuilding): Boolean = when (building.type) {
        BuildingType.FORESTER, BuildingType.QUARRY, BuildingType.FARM, BuildingType.TOWN_HALL,
        BuildingType.BLACKSMITH, BuildingType.STONEMASON, BuildingType.LIBRARY, BuildingType.BAKERY,
        BuildingType.SMELTERY, BuildingType.CRUSHER -> true
        else -> false
    }

    fun applies(city: Settlement, building: CivBuilding): Boolean = city.inventory != null && manages(building) &&
        !CivsRules.isBuilder(city, building)

    fun survey(city: Settlement, snapshot: CivSupplySnapshot, now: Long): CivProductionSurvey {
        val capture = (snapshot.inputKey as? CivSupplyObservation)?.capture
        val at = capture?.startedAtMillis
        val physical = city.inventory?.mode == CivStorageMode.PHYSICAL
        val failure = when {
            city.inventory == null || city.pendingDeletion != null || city.autonomy?.paused == true -> "city-unavailable"
            capture == null || snapshot.cityId != city.id || capture.cityId != city.id -> "observation-missing"
            !physical -> null // The durable virtual stores are complete without native chunk coverage.
            at == null || now - at !in 0..CivsForestrySurplus.MAXIMUM_AGE_MILLIS -> "capture-age-invalid"
            capture.plainStock == null -> "unique-stock-missing"
            else -> null
        }
        val partial = failure == null && physical && capture != null && (!capture.complete ||
            capture.stores.values.any { it.unavailable != 0 } ||
            city.buildings.any { it.phase == BuildingPhase.ACTIVE && it.control != null && it.id !in snapshot.stores })
        val known = if (partial) requireNotNull(capture).stores.filterValues { it.unavailable == 0 && it.containers > 0 }.keys else null
        return CivProductionSurvey(city, capture?.plainStock?.takeIf { physical }, at,
            if (known?.isEmpty() == true) "capture-incomplete" else failure, known, capture?.sharedBread.orEmpty())
    }

    fun allocate(survey: CivProductionSurvey, snapshot: CivSupplySnapshot, plannedCrafts: Map<UUID, CivCraftJob>,
        previous: CivProductionBoard, now: Long, cargo: Collection<CivCourierPlan> = snapshot.retained.values,
        roomFor: (CivSupplyStore, String) -> Long = { store, material -> CivSupplyRoom(store.capacity, snapshot.stackSizes).fits(material) }): CivProductionBoard {
        val city = survey.city
        if (survey.unavailable != null) return previous.copy(failure = survey.unavailable, reviewedAt = now,
            capturedAt = survey.capturedAt, quarryStock = null)
        val holdings = survey.plainStock.orEmpty().toMutableMap()
        fun add(stock: MutableMap<String, Long>, material: String, count: Long) {
            if (count > 0L) stock.merge(material, count, Math::addExact)
        }
        val inventory = requireNotNull(city.inventory)
        // These reserves are distinct from native holders until materialized; virtual stores are themselves durable.
        inventory.materials.forEach { (material, count) -> add(holdings, material, count) }
        inventory.buildingMaterials.orEmpty().values.forEach { store ->
            store.forEach { (material, count) -> add(holdings, material, count) }
        }
        inventory.constructionBuffers.orEmpty().values.forEach { buffer ->
            inventory.bufferStock(buffer.owner.original.id).forEach { (material, count) -> add(holdings, material, count) }
        }
        city.workers.forEach { worker ->
            CivsEquipment.slots(worker).filterNotNull().forEach { item ->
                if (item.data == null) add(holdings, item.material, item.amount.toLong())
            }
            // Pre-bag picked-up cargo owns its goods separately. New carried cargo is already in the bag.
            worker.cargo?.takeIf { !it.inventoryBacked && it.stockResource == null }?.let { add(holdings, it.material, it.amount) }
        }
        val required = linkedMapOf<String, Long>()
        val known = survey.knownStores
        fun observed(id: UUID) = known == null || id in known
        val order = city.construction
        val bill = (order?.materials ?: order?.payment?.awaiting)?.takeIf {
            known == null || order != null && CivsRules.constructionStores(city, order.buildingId).any { observed(it.id) }
        }
        bill?.let(CivsMaterials::unpaid)?.forEach { (material, count) -> add(required, material, count) }
        // Supply may reject a new logistics result after this approximate stock review. Its still-valid
        // accepted workshop batch also reserves that worker and its actual inputs until the next review.
        val jobs = snapshot.craftJobs.filter { (id, job) ->
            city.workers.firstOrNull { it.id == id }?.let { CivsCarpentry.valid(city, it, job) } == true
        } + plannedCrafts
        val residentBread = if (inventory.mode == CivStorageMode.PHYSICAL &&
            snapshot.stores.values.any { it.type == BuildingType.BAKERY } &&
            snapshot.stores.values.any { it.servesBread() && observed(it.id) })
            ResidentBread(survey, snapshot, cargo, roomFor) else null
        val selectedInputs = jobs.values.groupBy(CivCraftJob::buildingId)
        val requests = snapshot.requests.filterNot(CivSupplyRequest::construction).groupBy(CivSupplyRequest::buildingId)
        for (store in snapshot.stores.values) {
            if (!observed(store.id)) continue
            // Builder huts may each protect the same bill or protect all local stock until it is known.
            val local = if (store.type == BuildingType.BUILDER_HUT) mutableMapOf() else store.desiredStock.toMutableMap()
            requests[store.id].orEmpty().forEach { request ->
                if (request.needed > 0) local.merge(request.material,
                    Math.addExact(request.needed, store.stock[request.material] ?: 0L), Math::max)
            }
            val accepted = linkedMapOf<String, Long>()
            selectedInputs[store.id].orEmpty().forEach { job ->
                job.inputs.forEach { (material, count) -> add(accepted, material, count) }
            }
            accepted.forEach { (material, count) -> local.merge(material, count, Math::max) }
            local.forEach { (material, count) ->
                if (residentBread == null || !store.servesBread() || material != "BREAD")
                    add(required, material, count)
            }
        }
        // The existing planner's warehouse buffers are stock targets; upstream production can supply them.
        snapshot.stockTargets.filterKeys(::observed).values.forEach { targets ->
            targets.forEach { (material, count) -> add(required, material, count) }
        }
        // The receipt proves this exact deficit independently of old stock or an unrelated missing holder.
        val replacement = city.settings?.garrisonReplacement.orEmpty().takeIf { CivsVillageProvisions.enabled(city) }.orEmpty()
        val buildings = city.buildings.associateBy(CivBuilding::id)
        val workers = city.workers.filter { worker ->
            val building = buildings[worker.assignment]
            worker.cargo == null && !CivsResidents.isChild(worker) && building != null &&
                applies(city, building) && CivsRules.productionAvailable(city, building) &&
                CivsProduction.material(building) in CivsProduction.options(city, building)
        }.associateBy(CivWorker::id)
        val allocated = linkedMapOf<UUID, CivProductionOrder>()
        val promised = mutableMapOf<String, Long>()
        // A previously accepted tree can span many worker cycles and must finish even after restart.
        city.forestryJobs.orEmpty().values.forEach { tree ->
            val logs = tree.states.map { CivsForestry.material(it) == tree.timber }
            val remainingLogs = tree.cells.subList(tree.next, tree.cells.size).count { logs[it ushr 16] }
            add(promised, tree.timber, remainingLogs.toLong())
        }
        val craftOutputs = mutableMapOf<String, Long>()
        jobs.values.forEach { job ->
            add(promised, job.material, job.amount)
            add(craftOutputs, job.material, job.amount)
            if (job.material == "BREAD") residentBread?.cover(job.buildingId, job.amount)
        }
        // A forester wants saplings to replant. That prerequisite cannot itself authorize another tree.
        val timber = CivsForestrySurplus.decide(holdings, required.filterKeys { !it.endsWith("_SAPLING") },
            previous.timber?.paused == true, complete = known == null, craftOutputs = craftOutputs)
        // With a missing holder, one small local reserve suffices alongside genuine orders from seen consumers.
        val familyTarget = if (known == null) CivsForestrySurplus.STOP_AT else MAX_CYCLES
        var familyNeed = if (timber.paused) 0L else familyTarget - timber.familyStock
        familyNeed -= promised.filterKeys(CivsCarpentry::timberFamily).values.sum()
        fun reserve(worker: CivWorker, batch: CivProductionOrder) {
            val units = Math.multiplyExact(batch.untilCycle - worker.completedCycles, batch.unitsPerCycle)
            allocated[worker.id] = batch
            // A family lot may return another local species. Only exact commitments cover an exact bill.
            if (!batch.anyTimber) add(promised, batch.material, units)
            if (batch.material == "BREAD") residentBread?.cover(batch.buildingId, units)
            if (CivsCarpentry.timberFamily(batch.material)) familyNeed -= units
        }
        // A row awaiting payment for a raw log or cobblestone can use only supplies its builders can collect.
        val equippedRows = mutableSetOf<Pair<UUID, String>>()
        var cobbleForRow = 0L
        if (bill != null && order?.phase == ConstructionPhase.WAITING_MATERIALS && order.payment?.reservedBatch == null) {
            val row = order.payment?.awaiting.orEmpty().filterKeys {
                CivsForestry.supportedTimber(it) || it == "COBBLESTONE" && inventory.mode == CivStorageMode.PHYSICAL
            }
            val builderStores = CivsRules.constructionStores(city, order.buildingId).mapTo(hashSetOf()) { it.id }
            for ((material, count) in CivsRules.constructionStorageInputs(city, order.buildingId, row)) {
                // An unpaid row can use a builder's holdings, public surplus, or its real shipment.
                // Other residents keep their own reserves, including timber set aside for mine supports.
                val miners = if (material == "COBBLESTONE") workers.values.filter {
                    buildings[it.assignment]?.type == BuildingType.QUARRY
                }.groupBy(CivWorker::assignment) else emptyMap()
                val stock = snapshot.stores.values.sumOf { store ->
                    // Miners return newly dug stone to their worksite after keeping their own supports.
                    val returning = miners[store.id].orEmpty().sumOf { miner ->
                        (CivsEquipment.usableCount(miner, material) - CivsLogistics.QUARRY_SUPPLIES.getValue(material)).coerceAtLeast(0L)
                    }
                    val held = (store.stock[material] ?: 0L) + returning
                    when {
                        !observed(store.id) -> 0L
                        store.id in builderStores || store.type == BuildingType.WAREHOUSE -> held
                        store.outputMaterial != null -> (held - (store.desiredStock[material] ?: 0L)).coerceAtLeast(0L)
                        else -> 0L
                    }
                }
                val loose = snapshot.workerSources.sumOf { it.excess[material] ?: 0L }
                val incoming = cargo.filter { it.carrying && it.cargo.material == material &&
                    (it.destinationBuildingId in builderStores || snapshot.stores[it.destinationBuildingId]?.type == BuildingType.WAREHOUSE)
                }.distinctBy { it.cargo.id }.sumOf { it.cargo.amount }
                val missing = count - stock - loose - incoming
                if (material == "COBBLESTONE") {
                    cobbleForRow = missing
                    continue
                }
                if (missing <= (promised[material] ?: 0L)) continue
                val candidates = workers.values.filter { worker ->
                    val building = buildings.getValue(requireNotNull(worker.assignment))
                    building.type == BuildingType.FORESTER && observed(building.id) && worker.id !in allocated &&
                        worker.id !in jobs && worker.completedCycles < Long.MAX_VALUE && building.id.toString() !in city.forestryJobs.orEmpty()
                }
                val priority = compareBy<CivWorker> { worker ->
                    val previousOrder = previous.orders[worker.id]?.takeIf {
                        it.matches(worker) && it.matches(buildings.getValue(requireNotNull(worker.assignment)))
                    }
                    when {
                        previousOrder?.material == material && !previousOrder.anyTimber -> 0
                        previousOrder == null || previousOrder.anyTimber -> 1
                        else -> 2
                    }
                }.thenBy(CivWorker::completedCycles)
                val site = candidates.minWithOrNull(priority)?.assignment ?: continue
                val building = buildings.getValue(site)
                // Keep the selected worksite and its saplings. Its equipped colleague can take the row.
                val worker = candidates.asSequence().filter { it.assignment == site }
                    .minWith(compareByDescending<CivWorker>(CivsEquipment::hasAxe).then(priority))
                reserve(worker, CivProductionOrder(building.id, requireNotNull(CivsProduction.material(building)), material,
                    worker.completedCycles, worker.completedCycles + 1, CivsRules.deliveryAmount(building)))
                if (CivsEquipment.hasAxe(worker)) equippedRows += site to material
            }
        }
        previous.orders.forEach { (id, batch) ->
            val worker = workers[id]?.takeUnless { id in allocated } ?: return@forEach
            val building = buildings.getValue(requireNotNull(worker.assignment))
            if (id !in jobs && batch.matches(worker) && batch.matches(building)) {
                if (!batch.anyTimber && (building.id to batch.material) in equippedRows && !CivsEquipment.hasAxe(worker)) return@forEach
                // A new family shortage also admits local timber while the original species remains outstanding.
                val local = building.type == BuildingType.FORESTER && !batch.anyTimber && batch.material !in replacement &&
                    familyNeed > 0 && observed(building.id)
                reserve(worker, if (local) batch.copy(anyTimber = true) else batch)
            }
        }
        val rawReserve = if (known == null) 64L else MAX_CYCLES
        val rock = CivsProduction.options(BuildingType.QUARRY)
        val rockTarget = maxOf(rawReserve, rock.sumOf { required[it] ?: 0L })
        val rockHeld = rock.sumOf { holdings[it] ?: 0L }
        // For inspection, only actual holdings count. Promised lots cannot stand in for stone already in town.
        val quarryStock = if (city.autonomy != null && inventory.mode == CivStorageMode.PHYSICAL && known == null &&
            rockHeld >= rockTarget && cobbleForRow <= 0L &&
            (holdings["COBBLESTONE"] ?: 0L) >= (required["COBBLESTONE"] ?: 0L) &&
            (replacement["COBBLESTONE"] ?: 0L) <= 0L) CivsQuarryStock(rockHeld, rockTarget) else null
        // A stable assignment keeps its unspent cycles; new lots share the remaining city deficit.
        for (worker in workers.values.sortedBy { it.completedCycles }) {
            if (worker.id in allocated || worker.id in jobs) continue
            val building = buildings.getValue(requireNotNull(worker.assignment))
            if (!observed(building.id)) continue
            val configured = requireNotNull(CivsProduction.material(building))
            val forest = building.type == BuildingType.FORESTER
            val amount = if (forest) CivsRules.deliveryAmount(building) else if (building.type.isWorldWork) 1L
                else CivsProduction.amount(building)
            val material: String
            val need: Long
            val anyTimber: Boolean
            if (forest) {
                if (building.id.toString() in city.forestryJobs.orEmpty()) continue
                val spent = replacement.keys.firstOrNull { CivsCarpentry.timberFamily(it) &&
                    replacement.getValue(it) > (promised[it] ?: 0L) }
                anyTimber = familyNeed > 0 && spent == null
                if (anyTimber) {
                    material = configured
                    need = familyNeed
                } else {
                    val species = CivsProduction.options(BuildingType.FORESTER).filter {
                        (timber.neededUnits[it] ?: 0L) > (promised[it] ?: 0L) ||
                            CivsCarpentry.timberSpecies(it) in timber.uncertainSpecies && (promised[it] ?: 0L) == 0L
                    }
                    material = spent ?: configured.takeIf { it in species } ?: species.firstOrNull() ?: continue
                    need = (timber.neededUnits[material] ?: 1L) - (promised[material] ?: 0L)
                }
            } else if (building.type == BuildingType.QUARRY) {
                // Native excavation has incidental drops. Its generator ordinarily yields cobblestone regardless of
                // the displayed selection. A backlog for exact stone can still use the smelter's real paid recipe.
                material = "COBBLESTONE"
                anyTimber = false
                val family = rockTarget - rockHeld - rock.sumOf { promised[it] ?: 0L }
                val usableCobble = maxOf(cobbleForRow, (required[material] ?: 0L) - (holdings[material] ?: 0L)) -
                    (promised[material] ?: 0L)
                need = maxOf(family, usableCobble)
            } else {
                material = configured
                anyTimber = false
                val reserve = if (building.type.isWorldWork) rawReserve else amount
                val cityNeed = maxOf(required[material] ?: 0L, reserve) - (holdings[material] ?: 0L) - (promised[material] ?: 0L)
                need = when (material) {
                    "BREAD" -> maxOf(cityNeed, residentBread?.missing(building.id) ?: 0L)
                    "WHEAT" -> maxOf(cityNeed, (residentBread?.harvestNeeded(building.id) ?: 0L) - (promised[material] ?: 0L))
                    else -> cityNeed
                }
            }
            val missing = maxOf(need, (replacement[material] ?: 0L) - (promised[material] ?: 0L))
            if (missing <= 0) continue
            val units = if (building.type == BuildingType.BAKERY) minOf(missing, CivsProduction.bakeryCapacity(city)) else amount
            val cycles = minOf(if (forest) 1L else MAX_CYCLES,
                if (building.type == BuildingType.BAKERY) missing / units else (missing - 1) / units + 1,
                Long.MAX_VALUE - worker.completedCycles)
            if (cycles == 0L) continue
            reserve(worker, CivProductionOrder(building.id, configured, material, worker.completedCycles,
                worker.completedCycles + cycles, units, anyTimber))
        }
        return CivProductionBoard(allocated, timber, survey.capturedAt, now, partial = known != null, quarryStock = quarryStock)
    }
}

internal fun CivSupplyStore.servesBread(): Boolean =
    (type == BuildingType.TAVERN || type == BuildingType.TOWN_HALL) && "BREAD" in desiredStock

/** Residents can eat stored loaves and surplus delivered via a staffed depot. */
private class ResidentBread(survey: CivProductionSurvey, snapshot: CivSupplySnapshot, cargoPlans: Collection<CivCourierPlan>,
    roomFor: (CivSupplyStore, String) -> Long) {
    private val needed: MutableMap<UUID, Long>
    private val routes: Map<UUID, List<UUID>>
    private var wheatSources: Set<UUID> = emptySet()
    private var missingWheat = 0L

    init {
        val city = survey.city
        val stores = snapshot.stores.filterKeys { survey.knownStores?.contains(it) != false }
        val requests = snapshot.requests.filter { !it.construction && it.material == "BREAD" && it.needed > 0L }
            .mapTo(hashSetOf(), CivSupplyRequest::buildingId)
        val taverns = stores.values.filter { it.servesBread() && it.id in requests }
        needed = taverns.associate { it.id to it.desiredStock.getValue("BREAD") }.toMutableMap()
        val staffed = city.workers.filterNot(CivsResidents::isChild).mapNotNullTo(hashSetOf(), CivWorker::assignment)
        val depots = stores.values.filter { it.type == BuildingType.WAREHOUSE && it.id in staffed &&
            city.building(it.id)?.phase == BuildingPhase.ACTIVE }
        val full = depots.filter { roomFor(it, "BREAD") == 0L }
        val relays = taverns.associate { target -> target.id to depots.filter {
            CivsLogistics.withinRoute(snapshot.maximumTransferDistance, it.control, target.control)
        } }
        val staging = relays.mapValues { (_, options) -> options.filter { it !in full || it.stock.getOrDefault("BREAD", 0L) > 0 } }
        val direct = if (snapshot.urgentMeals) depots else full
        routes = stores.mapValues { (_, source) -> taverns.filter { target ->
            val via = if (source.type == BuildingType.WAREHOUSE) relays else staging
            snapshot.canSupply(source, via.getValue(target.id)) || snapshot.directInputRoute(source, target, "BREAD", false) &&
                direct.any { it.id != source.id && snapshot.directInputTarget(it, target, false) }
        }.map(CivSupplyStore::id) }

        // Debit a physical loaf at most once, even when two buildings index its holder.
        val pools = survey.sharedBread.toMutableMap()
        val inventory = requireNotNull(city.inventory)
        val depot = if ("BREAD" in inventory.materials) city.materializationDepot().id else null
        for (store in stores.values) {
            val shared = survey.sharedBread.entries.sumOf { (owners, count) -> if (store.id in owners) count else 0L }
            val amount = (store.stock.getOrDefault("BREAD", 0L) - shared).coerceAtLeast(0L) +
                inventory.buildingStock(store.id).getOrDefault("BREAD", 0L) +
                (if (store.id == depot) inventory.materials.getValue("BREAD") else 0L)
            if (amount > 0) pools[setOf(store.id)] = amount
        }
        fun takeLocal(id: UUID, amount: Long): Long {
            var left = amount
            for (pool in pools.entries) {
                if (left == 0L) break
                if (id !in pool.key) continue
                val used = minOf(left, pool.value)
                pool.setValue(pool.value - used)
                left -= used
            }
            return amount - left
        }
        val incoming = mutableMapOf<UUID, Long>()
        // Unpicked plans still own source stock. A durable shipment has already left the source.
        for (plan in cargoPlans) {
            if (!plan.carrying && plan.cargo.material == "BREAD")
                incoming.merge(plan.destinationBuildingId, takeLocal(plan.cargo.sourceBuildingId, plan.cargo.amount), Math::addExact)
        }
        city.workers.mapNotNull(CivWorker::cargo).filter { it.material == "BREAD" }.forEach { cargo ->
            CivsLogistics.destination(city, cargo)?.let { incoming.merge(it.id, cargo.amount, Math::addExact) }
        }
        incoming.forEach { (id, count) -> pools.merge(setOf(id), count, Math::addExact) }
        for (store in stores.values) {
            val used = takeLocal(store.id, store.desiredStock.getOrDefault("BREAD", 0L))
            needed.computeIfPresent(store.id) { _, count -> count - used }
        }
        for ((owners, amount) in pools) if (amount > 0) {
            cover(owners.flatMap { routes[it].orEmpty() }.distinct(), amount)
        }

        // A hungry Auto village may need more than the ordinary 64 raw items. Count grain that can actually
        // reach its staffed oven, including harvested bags and paid trips, before admitting fresh field work.
        val oven = if (snapshot.urgentMeals) CivsResidentFood.localBakery(city)?.id?.let(stores::get) else null
        if (oven != null && missing(oven.id) > 0) {
            val nearby = depots.filter { CivsLogistics.withinRoute(snapshot.maximumTransferDistance, it.control, oven.control) }
            val stagingGrain = nearby.filter { roomFor(it, "WHEAT") > 0L }
            val sources = stores.values.filter { source ->
                source.id == oven.id || snapshot.canSupply(source, if (source.type == BuildingType.WAREHOUSE) nearby else stagingGrain) ||
                    snapshot.directInputRoute(source, oven, "WHEAT", false)
            }
            wheatSources = sources.mapTo(hashSetOf(), CivSupplyStore::id)
            val grain = sources.sumOf { store ->
                val reserve = if (store.id == oven.id) 0L else store.desiredStock.getOrDefault("WHEAT", 0L)
                (store.stock.getOrDefault("WHEAT", 0L) - reserve).coerceAtLeast(0L)
            }
            val moving = city.workers.sumOf { worker ->
                val cargo = worker.cargo
                when {
                    cargo != null -> if (cargo.material == "WHEAT" &&
                        CivsLogistics.destination(city, cargo)?.id in wheatSources) cargo.amount else 0L
                    worker.assignment in wheatSources && (worker.assignment == oven.id ||
                        stores[worker.assignment]?.outputMaterial == "WHEAT") -> CivsEquipment.usableCount(worker, "WHEAT").toLong()
                    else -> 0L
                }
            }
            missingWheat = minOf(missing(oven.id), CivsResidentFood.tavernStock(city)) * CivsProduction.WHEAT_PER_LOAF - grain - moving
        }
    }

    fun missing(source: UUID): Long = routes[source].orEmpty().sumOf { needed.getValue(it) }
    fun harvestNeeded(source: UUID): Long = if (source in wheatSources) missingWheat else 0L
    fun cover(source: UUID, amount: Long) = cover(routes[source].orEmpty(), amount)

    private fun cover(destinations: List<UUID>, amount: Long) {
        var left = amount
        for (id in destinations) {
            val used = minOf(left, needed.getValue(id))
            needed[id] = needed.getValue(id) - used
            left -= used
            if (left == 0L) break
        }
    }
}
