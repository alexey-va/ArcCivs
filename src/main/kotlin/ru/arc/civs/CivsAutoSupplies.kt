package ru.arc.civs

import java.util.UUID

internal data class CivAutoSupplyDemand(val buildingId: UUID, val required: Map<String, Long>)

/** Auto performs the same bounded local top-up as an administrator. Every ordinary town stays player supplied. */
internal class CivsAutoSupplies {
    private val cursors = mutableMapOf<UUID, Int>()

    fun next(city: Settlement, constructionNeed: Map<String, Long>?, foods: CivsResidentFoods,
        observation: CivSupplySnapshot? = null, jobs: Map<UUID, CivCraftJob> = emptyMap(),
        selectedInputs: Map<UUID, Map<String, Long>> = emptyMap()): CivAutoSupplyDemand? {
        val demands = demands(city, constructionNeed, foods, observation, jobs, selectedInputs)
        if (demands.isEmpty()) return null
        val cursor = Math.floorMod(cursors[city.id] ?: 0, demands.size)
        cursors[city.id] = (cursor + 1) % demands.size
        return demands[cursor]
    }

    fun retain(ids: Set<UUID>) { cursors.keys.retainAll(ids) }

    companion object {
        private const val MATERIALS_PER_RECEIPT = 8
        private const val BUFFER_PER_MATERIAL = 64L

        private fun carried(worker: CivWorker, material: String): Long {
            val tool = material.substringAfterLast('_')
            if (tool in setOf("AXE", "PICKAXE", "HOE", "SHOVEL") &&
                CivsEquipment.slots(worker).getOrNull(4)?.material?.substringAfterLast('_') == tool) return 1L
            return CivsEquipment.plainCount(worker, material).toLong()
        }

        /** Metadata only; the service also validates every native capture generation before admission. */
        fun observed(city: Settlement, snapshot: CivSupplySnapshot?): Boolean {
            val observation = snapshot?.inputKey as? CivSupplyObservation ?: return false
            return snapshot.cityId == city.id && !snapshot.autonomousStock && observation.inputs == civSupplyInputs(city) &&
                observation.capture.stores.values.all { it.unavailable == 0 } &&
                city.buildings.filter { it.phase == BuildingPhase.ACTIVE && it.control != null }.all {
                    it.id in snapshot.stores && it.id in observation.capture.stores
                }
        }

        fun demands(city: Settlement, constructionNeed: Map<String, Long>?, foods: CivsResidentFoods,
            observation: CivSupplySnapshot? = null, jobs: Map<UUID, CivCraftJob> = emptyMap(),
            selectedInputs: Map<UUID, Map<String, Long>> = emptyMap()): List<CivAutoSupplyDemand> {
            val inventory = city.inventory ?: return emptyList()
            if (city.autonomy?.paused != false || inventory.mode != CivStorageMode.PHYSICAL || city.pendingDeletion != null ||
                !observed(city, observation))
                return emptyList()
            val snapshot = requireNotNull(observation)
            val sharedDepot = if (inventory.materials.isEmpty()) null else city.materializationDepot().id
            // Materialization owns these items. They reduce free grants without becoming courier stock.
            fun pending(buildingId: UUID, material: String): Long = (inventory.buildingStock(buildingId)[material] ?: 0L) +
                (if (buildingId == sharedDepot) inventory.materials[material] ?: 0L else 0L)
            val active = city.buildings.filter { it.phase == BuildingPhase.ACTIVE }.mapTo(hashSetOf(), CivBuilding::id)
            val maximumDistance = snapshot.maximumTransferDistance.toDouble() * snapshot.maximumTransferDistance
            fun distance(from: CivPosition, to: CivPosition): Double =
                (from.x.toDouble() - to.x).let { it * it } + (from.y.toDouble() - to.y).let { it * it } +
                    (from.z.toDouble() - to.z).let { it * it }
            fun reachable(from: CivPosition, to: CivPosition) = distance(from, to) <= maximumDistance
            val relays = city.workers.filterNot(CivsResidents::isChild).mapNotNull { worker ->
                worker.assignment?.let(snapshot.stores::get)?.takeIf { it.type == BuildingType.WAREHOUSE && it.id in active }
            }.distinctBy(CivSupplyStore::id)
            val bakery = CivsResidentFood.localBakery(city)
            val importsBread = snapshot.stores.values.none { it.type == BuildingType.BAKERY && it.id in active }
            val growsWheat = bakery?.control?.let { oven ->
                val nearby = relays.filter { reachable(it.control, oven) }
                snapshot.stores.values.any { farm -> farm.type == BuildingType.FARM && farm.outputMaterial == "WHEAT" &&
                    farm.id in active && snapshot.canSupply(farm, nearby) &&
                    city.workers.any { it.assignment == farm.id && !CivsResidents.isChild(it) } }
            } == true
            val dining = CivsResidentFood.tavern(city) ?: bakery?.let {
                city.buildings.firstOrNull { it.type == BuildingType.TOWN_HALL && it.id in active && it.control != null }
            }
            val suppliedDining = dining?.control?.let { target -> relays.any { reachable(it.control, target) &&
                ((it.stock["BREAD"] ?: 0L) > 0 || CivSupplyRoom(it.capacity, snapshot.stackSizes).fits("BREAD") > 0) } } == true
            val crafts = jobs.filter { (id, job) -> city.workers.firstOrNull { it.id == id }
                ?.let { CivsCarpentry.valid(city, it, job) } == true }
            val craftReserves = linkedMapOf<UUID, MutableMap<String, Long>>()
            val desired = linkedMapOf<UUID, MutableMap<String, Long>>()
            val garrison = CivsVillageProvisions.tower(city)?.id
            // While a workshop makes an intermediate, importing the finished order would cancel its own demand.
            val commissioned = crafts.values.groupBy { it.targetBuildingId to it.demandMaterial }
            // Imports may cover goods the village cannot make. Its own suppliers get the orders for their products.
            val localProducts = if (garrison == null) emptySet() else buildSet {
                city.buildings.filter { it.id in active && it.control != null }.forEach { building ->
                    if (building.type == BuildingType.FORESTER) addAll(CivsProduction.options(city, building))
                    else CivsProduction.material(building)?.let(::add)
                    addAll(CivsLogistics.alternateProducerOutputs(city, building))
                    if (building.type == BuildingType.QUARRY) add("COBBLESTONE")
                }
                crafts.values.forEach { add(it.material) }
            }
            fun require(buildingId: UUID, materials: Map<String, Long>) {
                if (buildingId == garrison || !CivsResearch.automaticGrantAllowed(city, buildingId)) return
                val target = desired.getOrPut(buildingId, ::linkedMapOf)
                materials.forEach { (material, count) ->
                    if (count > 0 && !(growsWheat && buildingId == bakery?.id && material == "WHEAT"))
                        target.merge(material, count, Math::max)
                }
            }
            city.construction?.takeIf { it.payment != null }?.let { order ->
                val payment = requireNotNull(order.payment)
                val stores = CivsRules.constructionStores(city, order.buildingId)
                val target = stores.firstOrNull { building -> city.workers.any { it.assignment == building.id } } ?: stores.firstOrNull()
                // Stock the remaining bill before the next row, so a one-block row does not cause a round trip.
                // The final demand still caps every material at one stack and subtracts carried/local/incoming goods.
                val needed = order.materials?.let(CivsMaterials::unpaid)
                    ?: if (payment.reservedBatch == null) payment.awaiting ?: constructionNeed.orEmpty() else emptyMap()
                if (target != null && needed.isNotEmpty()) {
                    val builders = CivsRules.constructionWorkers(city, order.buildingId)
                    require(target.id, needed.mapValues { (material, count) ->
                        (count - builders.sumOf { worker -> carried(worker, material) }).coerceAtLeast(0)
                    })
                }
            }
            city.buildings.filter { it.phase == BuildingPhase.ACTIVE && it.control != null && !CivsRules.isBuilder(city, it) }
                .forEach { building ->
                    val workers = city.workers.filter { it.assignment == building.id && it.cargo == null && !CivsResidents.isChild(it) }
                    if (building.type == BuildingType.TAVERN) {
                        if (importsBread) require(building.id, CivsLogistics.desiredStock(city, building))
                    }
                    else if (building.type == BuildingType.UNIVERSITY) require(building.id, CivsResearch.inputs(city, building))
                    else if (workers.isNotEmpty() && building.type in CivsCarpentry.workshops) {
                        val required = linkedMapOf<String, Long>()
                        workers.forEach { worker ->
                            val inputs = crafts[worker.id]?.inputs ?: if (building.type == BuildingType.SAWMILL) emptyMap()
                                else CivsProduction.inputs(city, building)
                            inputs.forEach { (material, count) ->
                                val missing = (count - carried(worker, material)).coerceAtLeast(0)
                                if (missing > 0) required.merge(material, missing, Math::addExact)
                            }
                        }
                        craftReserves[building.id] = required
                        require(building.id, required)
                    } else if (workers.isNotEmpty()) {
                        // Larger oven loads come from real local supplies. Imports still cover one recipe per baker.
                        val needs = (if (building.type == BuildingType.BAKERY) CivsProduction.breadInputs(workers.size.toLong())
                            else CivsLogistics.desiredStock(city, building)).toMutableMap()
                        if (building.type == BuildingType.FORESTER) {
                            val configured = CivsForestry.sapling(requireNotNull(CivsProduction.material(building)))
                            // An exact species uses the worker's existing seed allowance at this mill.
                            val redirected = workers.sumOf { worker -> selectedInputs[worker.id].orEmpty()
                                .filterKeys { it != configured && it.endsWith("_SAPLING") }.values.sum() }
                            needs[configured] = (needs.getValue(configured) - redirected).coerceAtLeast(0)
                        }
                        val inputs = if (bakery != null && building.type == BuildingType.TOWN_HALL) needs - "BREAD" else needs
                        require(building.id, inputs.mapValues { (material, count) ->
                            (count - workers.sumOf { carried(it, material) }).coerceAtLeast(0)
                        })
                    }
                }
            val selected = linkedMapOf<UUID, MutableMap<String, Long>>()
            selectedInputs.forEach { (id, inputs) ->
                val worker = city.workers.firstOrNull { it.id == id && it.cargo == null && !CivsResidents.isChild(it) }
                    ?: return@forEach
                val building = worker.assignment?.let(city::building)?.takeIf { it.phase == BuildingPhase.ACTIVE && it.control != null }
                    ?: return@forEach
                inputs.forEach { (material, count) ->
                    val missing = (count - carried(worker, material)).coerceAtLeast(0)
                    if (missing > 0) selected.getOrPut(building.id, ::linkedMapOf).merge(material, missing, Math::addExact)
                }
            }
            selected.forEach { (id, inputs) -> require(id, inputs) }
            val incoming = linkedMapOf<UUID, MutableMap<String, Long>>()
            city.workers.mapNotNull { it.cargo }.filter { it.stockResource == null && it.inventoryBacked }
                .distinctBy(CivCargo::id).forEach { cargo ->
                    CivsLogistics.destination(city, cargo)?.id?.let { id ->
                        incoming.getOrPut(id, ::linkedMapOf).merge(cargo.material, cargo.amount, Math::addExact)
                    }
                }
            val returning = linkedMapOf<UUID, MutableMap<String, Long>>()
            city.workers.forEach { worker -> worker.assignment?.let { id ->
                CivsLogistics.workerExcess(city, worker, crafts[worker.id]?.inputs.orEmpty(), foods).forEach { (material, count) ->
                    returning.getOrPut(id, ::linkedMapOf).merge(material, count, Math::addExact)
                }
            } }
            val exporters = snapshot.stores.values.filter { it.id in active &&
                (it.type == BuildingType.WAREHOUSE || it.outputMaterial != null) }
            val outstanding = snapshot.demandBeforeEvacuation(crafts)
            fun elsewhere(sources: List<CivSupplyStore>, material: String, relays: List<CivSupplyStore>): Long = sources.sumOf { source ->
                val reserve = craftReserves[source.id]?.get(material) ?: source.desiredStock[material] ?: 0L
                val surplus = ((source.stock[material] ?: 0L) + pending(source.id, material) +
                    (incoming[source.id]?.get(material) ?: 0L) - reserve).coerceAtLeast(0) + (returning[source.id]?.get(material) ?: 0L)
                snapshot.exportableAmount(source, material, surplus, relays, outstanding)
            }
            fun availableAt(target: CivSupplyStore, material: String): Long {
                val nearby = relays.filter { reachable(it.control, target.control) }
                val sources = exporters.filter { it.id != target.id && (it.type == BuildingType.WAREHOUSE || it.produces(material)) &&
                    snapshot.canSupply(it, nearby) }
                return target.stock.getOrDefault(material, 0L) + pending(target.id, material) +
                    (incoming[target.id]?.get(material) ?: 0L) + elsewhere(sources, material, nearby)
            }
            val mealsAvailable = if (importsBread) suppliedDining else {
                val pantry = dining?.id?.let(snapshot.stores::get)
                val oven = bakery?.id?.let(snapshot.stores::get)
                pantry != null && (availableAt(pantry, "BREAD") > 0L || oven != null &&
                    snapshot.canSupply(oven, relays.filter { reachable(it.control, pantry.control) }) &&
                    CivSupplyRoom(oven.capacity, snapshot.stackSizes, outputHeadroom = true).fits("BREAD") > 0 &&
                    CivsProduction.inputs(city, bakery).all { (material, count) ->
                        availableAt(oven, material) + (city.workers.filter { it.assignment == oven.id && it.cargo == null }
                            .maxOfOrNull { carried(it, material) } ?: 0L) >= count
                    })
            }
            city.workers.filter { !mealsAvailable && CivsResidents.hunger(it) <= 14 && foods.carried(city, it) == null }.forEach { worker ->
                val home = worker.homeId?.let(city::building)?.takeIf { it.control != null }
                    ?: city.buildings.firstOrNull { it.type == BuildingType.TOWN_HALL && it.control != null }
                if (home != null) require(home.id, mapOf("BREAD" to CivsResidentFood.BATCH.toLong()))
            }
            val grants = linkedMapOf<UUID, MutableMap<String, Long>>()
            desired.forEach { (buildingId, materials) ->
                val building = city.building(buildingId) ?: return@forEach
                val target = building.control ?: return@forEach
                val targetRelays = relays.filter { reachable(it.control, target) }
                val sources = exporters.filter { it.id != buildingId && snapshot.canSupply(it, targetRelays) }
                val local = snapshot.stores[buildingId]
                materials.toSortedMap().forEach material@{ (material, count) ->
                    val required = (count - (incoming[buildingId]?.get(material) ?: 0L) - elsewhere(sources, material, targetRelays))
                        .coerceIn(0, BUFFER_PER_MATERIAL)
                    val shortage = required - (local?.stock?.get(material) ?: 0L) - pending(buildingId, material)
                    if (shortage <= 0 || material != "BREAD" && material in localProducts) return@material
                    if (commissioned[buildingId to material].orEmpty().any { job ->
                            job.buildingId == buildingId || sources.any { it.id == job.buildingId }
                        }) return@material
                    // Food enters a real depot; the ordinary tavern request owns its physical courier delivery.
                    val depot = if (building.type == BuildingType.TAVERN && material == "BREAD") targetRelays.filter {
                        CivSupplyRoom(it.capacity, snapshot.stackSizes).fits(material) > 0
                    }.minByOrNull { distance(it.control, target) } ?: return@material else null
                    val destination = depot?.id ?: buildingId
                    val receiver = depot ?: local
                    // The slot planner tops up a native count. Construction buffers already belong to this building.
                    val buffered = receiver?.bufferedStock?.get(material) ?: 0L
                    val native = (receiver?.stock?.get(material) ?: 0L) - buffered
                    val total = minOf(native + shortage, BUFFER_PER_MATERIAL - buffered - pending(destination, material))
                    if (total > native) grants.getOrPut(destination, ::linkedMapOf).merge(material, total, Math::max)
                }
            }
            return grants.flatMap { (id, materials) -> materials.entries.map { it.key to it.value }
                .chunked(MATERIALS_PER_RECEIPT).map { CivAutoSupplyDemand(id, it.toMap()) } }
        }
    }
}
