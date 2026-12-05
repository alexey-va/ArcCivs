package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class CivsTavernDiningTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    beforeEach { paper = MockBukkitTestRuntime.open() }
    afterEach { paper.close() }

    for (auto in listOf(false, true)) test("an active unstaffed tavern is the common meal venue Auto=$auto") {
        val base = tavernDiningCity(auto)
        val worker = base.workers.last().copy(hunger = 14, items = List(CivsEquipment.SLOTS) {
            if (it == CivsEquipment.BAG) CivResidentItem("BREAD", 4) else null
        })
        val city = base.copy(workers = base.workers.dropLast(1) + worker)
        val tavern = city.buildings.last()
        CivsRules.staffedTavern(city, tavern) shouldBe false
        val meal = requireNotNull(CivsResidentLife.mealPlan(city, worker))
        meal.buildingId shouldBe tavern.id
        val after = CivsResidentLife.finishMeal(city, meal)
        after.stock shouldBe city.stock
        CivsEquipment.plainCount(after.workers.last(), "BREAD") shouldBe 3
        after.workers.last().hunger shouldBe 20
        shouldThrow<CivsRejection> { CivsResidentLife.finishMeal(after, meal) }.reason shouldBe "stale-meal"
        val restarted = Gson().fromJson(Gson().toJson(after), Settlement::class.java).let(CivsRules::validate)
        var resident = restarted.workers.last()
        repeat(5) { resident = CivsResidents.activeMinute(resident, true) }
        CivsResidentLife.mealPlan(restarted.copy(workers = restarted.workers.dropLast(1) + resident), resident) shouldBe null
        resident = CivsResidents.activeMinute(resident, true)
        CivsResidentLife.mealPlan(restarted.copy(workers = restarted.workers.dropLast(1) + resident), resident)!!.buildingId shouldBe tavern.id
    }

    test("an unstaffed tavern requests twenty real bread for five residents through normal courier logistics") {
        val city = tavernDiningCity(false)
        val tavern = city.buildings.last()
        CivsLogistics.desiredStock(city, tavern) shouldBe mapOf("BREAD" to 20L)
        val requests = CivsLogistics.requests(city) { emptyMap() }
        requests.single { it.buildingId == tavern.id } shouldBe CivSupplyRequest(tavern.id, "BREAD", 20L, 0L)
        CivsAutoSupplies.demands(city, null, CivsResidentFoods.BREAD_ONLY, supplyObservation(city)) shouldBe emptyList()
    }

    test("a personal bakery fills only tavern demand reachable through a staffed warehouse") {
        val base = tavernDiningCity(false)
        val warehouse = base.buildings[1]
        val tavern = base.buildings.last()
        val bakery = physicalAutoFixture().buildings.single { it.type == BuildingType.FARM }
            .copy(type = BuildingType.BAKERY, level = 2, schematicId = "test/bakery")
        val baker = base.workers.last().copy(assignment = bakery.id)
        val city = CivsRules.validate(base.copy(buildings = listOf(base.buildings.first().copy(level = 2), warehouse, tavern, bakery),
            workers = base.workers.dropLast(1).map { CivsEquipment.collectSupplies(it, mapOf("BREAD" to 5L)) } + baker))
        val courier = city.workers.first()
        val cargo = CivCargo(CivsLogistics.shipmentId(city.id, courier.id, courier.completedCycles,
            warehouse.id, tavern.id, "BREAD"), warehouse.id, warehouse.id, tavern.id, warehouse.entrance, "BREAD", 7L)
        fun review(state: Settlement = city, bread: Map<UUID, Long> = emptyMap(),
            retained: Map<UUID, CivCourierPlan> = emptyMap(), previous: CivProductionBoard = CivProductionBoard(),
            shared: Map<Set<UUID>, Long> = emptyMap(), otherRequests: List<CivSupplyRequest> = emptyList(),
            fullDepot: Boolean = false): CivSupplyAllocation {
            val stock = bread.mapValues { mapOf("BREAD" to it.value) }.toMutableMap()
            stock[bakery.id] = stock[bakery.id].orEmpty() + ("WHEAT" to 64L)
            val input = supplyObservation(state, stock)
            val evidence = input.inputKey as CivSupplyObservation
            val capture = evidence.capture.copy(complete = true, startedAtMillis = 10_000L,
                plainStock = mapOf("WHEAT" to 64L, "BREAD" to bread.values.sum() -
                    shared.entries.sumOf { (ids, count) -> (ids.size - 1) * count }), sharedBread = shared)
            val snapshot = input.copy(inputKey = evidence.copy(capture = capture),
                stores = if (fullDepot) input.stores + (warehouse.id to input.stores.getValue(warehouse.id)
                    .copy(capacity = CivSupplyCapacity(0, emptyMap()))) else input.stores,
                requests = CivsLogistics.requests(state) { stock[it].orEmpty() } + otherRequests, retained = retained,
                couriers = input.couriers.map { it.copy(bagRoom = mapOf("BREAD" to 64L)) }, stackSizes = mapOf("BREAD" to 64))
            val survey = CivsProductionOrders.survey(state, snapshot, 10_000L)
            return allocateCivSupplies(snapshot.copy(productionSurvey = survey).detached(), now = 10_000L, previousProduction = previous)
        }
        fun cycles(result: CivSupplyAllocation) = requireNotNull(result.production).orders[baker.id]?.let { it.untilCycle - it.fromCycle }
        cycles(review()) shouldBe 4L // Twenty personal loaves cannot supply the empty tavern.
        cycles(review(bread = mapOf(tavern.id to 6L, bakery.id to 4L, warehouse.id to 7L))) shouldBe 3L
        cycles(review(bread = mapOf(warehouse.id to 20L))) shouldBe null
        cycles(review(bread = mapOf(tavern.id to 20L))) shouldBe null
        val waiting = CivCourierPlan(cargo, tavern.id, tavern.entrance, carrying = false)
        cycles(review(bread = mapOf(warehouse.id to 18L), retained = mapOf(courier.id to waiting))) shouldBe 2L
        val carrying = CivsEquipment.collectSupplies(courier, mapOf("BREAD" to 7L)).copy(cargo = cargo.copy(inventoryBacked = true))
        val inTransit = city.copy(workers = listOf(carrying) + city.workers.drop(1))
        val partial = review(inTransit, bread = mapOf(tavern.id to 6L, warehouse.id to 5L))
        cycles(partial) shouldBe 2L
        val next = inTransit.copy(workers = inTransit.workers.map { if (it.id == inTransit.workers[1].id)
            it.copy(assignment = bakery.id) else it })
        review(next, bread = mapOf(tavern.id to 6L, warehouse.id to 5L), previous = requireNotNull(partial.production))
            .production!!.orders.keys shouldBe setOf(baker.id)
        cycles(review(city.copy(workers = listOf(courier.copy(assignment = null)) + city.workers.drop(1)))) shouldBe null
        val home = warehouse.copy(id = UUID(0, 900), type = BuildingType.HOUSE)
        cycles(review(city.copy(buildings = city.buildings + home), bread = mapOf(home.id to 20L))) shouldBe 4L
        val hut = home.copy(type = BuildingType.BUILDER_HUT)
        cycles(review(city.copy(buildings = city.buildings + hut), bread = mapOf(warehouse.id to 18L),
            otherRequests = listOf(CivSupplyRequest(hut.id, "BREAD", 18L, 0L, construction = true)))) shouldBe 4L
        val overlap = setOf(warehouse.id, bakery.id)
        val holder = requireNotNull(warehouse.control)
        val keys = (supplyObservation(city).inputKey as CivSupplyObservation).capture.stores.mapValues { (id, store) ->
            store.key.copy(positions = if (id in overlap) mapOf(holder to "BARREL") else emptyMap())
        }
        var reads = 0
        val native = CivsSupplyCapture(city, keys, { _, _, _ ->
            reads++
            CivSupplyCapturedContainer("BARREL", listOf(CivSupplyCapturedSlot("BREAD", 10, true, 64)))
        }, { key, _ -> key })
        while (!native.step()) Unit
        reads shouldBe 1
        requireNotNull(native.result).sharedBread shouldBe mapOf(overlap to 10L)
        cycles(review(bread = mapOf(warehouse.id to 10L, bakery.id to 10L),
            shared = requireNotNull(native.result).sharedBread)) shouldBe 4L

        val far = warehouse.copy(anchor = CivPosition(-80, 64, 0), entrance = CivPosition(-80, 64, -3),
            control = CivPosition(-80, 64, 0), bounds = CivBox(CivPosition(-82, 62, -2), CivPosition(-78, 68, 2)))
        val remote = city.copy(buildings = city.buildings.map { if (it.id == far.id) far else it })
        cycles(review(remote)) shouldBe null
        cycles(review(remote, fullDepot = true)) shouldBe 4L
        val direct = review(remote, bread = mapOf(bakery.id to 18L), fullDepot = true)
        direct.plans.getValue(courier.id).cargo.directInput shouldBe true
        direct.plans.getValue(courier.id).destinationBuildingId shouldBe tavern.id
        cycles(direct) shouldBe 2L
    }

    test("missing Auto tavern food is issued at the staffed warehouse and delivered by a real cargo plan") {
        val city = tavernDiningCity(true)
        val warehouse = city.buildings[1]
        val tavern = city.buildings.last()
        CivsAutoSupplies.demands(city, null, CivsResidentFoods.BREAD_ONLY, supplyObservation(city)).single() shouldBe
            CivAutoSupplyDemand(warehouse.id, mapOf("BREAD" to 20L))
        val observation = supplyObservation(city, mapOf(warehouse.id to mapOf("BREAD" to 20L)))
        CivsAutoSupplies.demands(city, null, CivsResidentFoods.BREAD_ONLY, observation) shouldBe emptyList()
        val input = observation.copy(requests = CivsLogistics.requests(city) { observation.stores[it]?.stock.orEmpty() },
            couriers = observation.couriers.map { it.copy(bagRoom = mapOf("BREAD" to 64L)) }, stackSizes = mapOf("BREAD" to 64)).detached()
        val plan = allocateCivSupplies(input).plans.values.single()
        plan.cargo.sourceBuildingId shouldBe warehouse.id
        plan.cargo.sourceWorkerId shouldBe null
        plan.destinationBuildingId shouldBe tavern.id
        plan.cargo.material shouldBe "BREAD"
        plan.cargo.amount shouldBe 20L
    }

    test("tavern stock local bread and incoming cargo reduce only the genuine warehouse shortage") {
        val base = tavernDiningCity(true)
        val warehouse = base.buildings[1]
        val tavern = base.buildings.last()
        val courier = base.workers.first()
        val cargo = CivCargo(CivsLogistics.shipmentId(base.id, courier.id, courier.completedCycles,
            warehouse.id, tavern.id, "BREAD"), warehouse.id, warehouse.id, tavern.id,
            warehouse.entrance, "BREAD", 2L, inventoryBacked = true)
        val city = base.copy(workers = listOf(CivsEquipment.collectSupplies(courier, mapOf("BREAD" to 2L)).copy(cargo = cargo)) +
            base.workers.drop(1).map { it.copy(hunger = 0) })
        CivsAutoSupplies.demands(city, null, CivsResidentFoods.BREAD_ONLY, supplyObservation(city,
            mapOf(warehouse.id to mapOf("BREAD" to 10L), tavern.id to mapOf("BREAD" to 3L)))).single() shouldBe
            CivAutoSupplyDemand(warehouse.id, mapOf("BREAD" to 15L)) // Five new bread; normal delivery completes the twenty.
        val fullCargo = cargo.copy(amount = 20L)
        val carrying = base.copy(workers = listOf(CivsEquipment.collectSupplies(courier, mapOf("BREAD" to 20L)).copy(cargo = fullCargo)) +
            base.workers.drop(1).map { it.copy(hunger = 0) })
        CivsAutoSupplies.demands(carrying, null, CivsResidentFoods.BREAD_ONLY, supplyObservation(carrying)) shouldBe emptyList()
    }

    test("no courier retains emergency food support and a large tavern buffer stops at one stack") {
        val base = tavernDiningCity(true)
        val city = base.copy(workers = base.workers.map { it.copy(assignment = null, hunger = 0) })
        CivsAutoSupplies.demands(city, null, CivsResidentFoods.BREAD_ONLY, supplyObservation(city)).single() shouldBe
            CivAutoSupplyDemand(city.buildings.first().id, mapOf("BREAD" to 4L))
        val many = city.copy(workers = (0..19).map { city.workers.first().copy(id = UUID(0, 800L + it)) })
        CivsLogistics.desiredStock(many, many.buildings.last()) shouldBe mapOf("BREAD" to 64L)
    }

    test("a full non-food depot preserves emergency food while existing depot bread suppresses extra grants") {
        val city = tavernDiningCity(true).let { it.copy(workers = it.workers.map { worker -> worker.copy(hunger = 0) }) }
        val warehouse = city.buildings[1]
        val observed = supplyObservation(city)
        val full = observed.copy(stores = observed.stores + (warehouse.id to observed.stores.getValue(warehouse.id)
            .copy(capacity = CivSupplyCapacity(0, emptyMap()))))
        CivsAutoSupplies.demands(city, null, CivsResidentFoods.BREAD_ONLY, full).single() shouldBe
            CivAutoSupplyDemand(city.buildings.first().id, mapOf("BREAD" to 4L))
        val stocked = full.copy(stores = full.stores + (warehouse.id to full.stores.getValue(warehouse.id)
            .copy(stock = mapOf("BREAD" to 20L))))
        CivsAutoSupplies.demands(city, null, CivsResidentFoods.BREAD_ONLY, stocked) shouldBe emptyList()
    }
})

private fun tavernDiningCity(auto: Boolean): Settlement {
    val base = physicalAutoFixture()
    val warehouse = base.buildings.first { it.type == BuildingType.WAREHOUSE }
    val tavern = base.buildings.first { it.type == BuildingType.FORESTER }.copy(type = BuildingType.TAVERN, production = null)
    return CivsRules.validate(base.copy(buildings = listOf(base.buildings.first(), warehouse, tavern),
        autonomy = CivAutonomy().takeIf { auto }, workers = (0..4).map { index ->
            CivWorker(UUID(0, 700L + index), "Diner $index", warehouse.id.takeIf { index == 0 }, nextDeliveryAt = 1)
        }))
}
