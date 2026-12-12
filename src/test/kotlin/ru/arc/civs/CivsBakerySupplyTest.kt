package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Material
import org.bukkit.block.Barrel
import org.bukkit.inventory.ItemStack
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import java.util.concurrent.Executor

class CivsBakerySupplyTest : FunSpec({
    lateinit var paper: MockBukkitTestRuntime
    beforeEach { paper = MockBukkitTestRuntime.open() }
    afterEach { paper.close() }

    test("starving residents can get bread from the oven or wheat from the field on the first urgent trip") {
        val city = bakeryVillage()
        val bakery = city.shop(BuildingType.BAKERY)
        val farm = city.shop(BuildingType.FARM)
        val tavern = city.shop(BuildingType.TAVERN)
        val depot = city.shop(BuildingType.WAREHOUSE)
        val hut = city.shop(BuildingType.BUILDER_HUT)
        val stock = mapOf(depot.id to mapOf("COBBLESTONE" to 64L), farm.id to mapOf("WHEAT" to 45L))
        fun plan(town: Settlement, goods: Map<UUID, Map<String, Long>>) = bakerySnapshot(town, goods).let { input ->
            input.copy(requests = input.requests + CivSupplyRequest(hut.id, "COBBLESTONE", 64, 0, true))
        }
        val withBread = plan(city, stock + (bakery.id to mapOf("BREAD" to 4L)))
        val first = allocateCivSupplies(withBread).plans
        val delivery = first.values.single().cargo
        delivery.sourceBuildingId shouldBe bakery.id
        delivery.targetBuildingId shouldBe tavern.id
        delivery.amount shouldBe 4L
        CivsLogistics.directInputAllowed(city, delivery) shouldBe true
        val empty = plan(city, stock)
        val restock = allocateCivSupplies(empty).plans.values.single().cargo
        restock.sourceBuildingId shouldBe farm.id
        restock.targetBuildingId shouldBe bakery.id
        restock.amount shouldBe 12L
        CivsLogistics.directInputAllowed(city, restock) shouldBe true
        val fed = city.copy(workers = city.workers.map { it.copy(hunger = 20) })
        val building = allocateCivSupplies(plan(fed, stock)).plans
        building.values.single().cargo.material shouldBe "COBBLESTONE"
        allocateCivSupplies(withBread.copy(retained = building)).plans shouldBe building
        allocateCivSupplies(withBread.copy(retained = first)).plans shouldBe first
    }

    test("one courier alternates recurring meals with pending construction across retained reviews") {
        val city = bakeryVillage()
        val depot = city.shop(BuildingType.WAREHOUSE)
        val hut = city.shop(BuildingType.BUILDER_HUT)
        val bakery = city.shop(BuildingType.BAKERY)
        val farm = city.shop(BuildingType.FARM)
        val stock = mapOf(depot.id to mapOf("COBBLESTONE" to 64L), farm.id to mapOf("WHEAT" to 12L))
        val bread = bakerySnapshot(city, stock + (bakery.id to mapOf("BREAD" to 1L)))
        val grain = bakerySnapshot(city, stock)
        val courier = bread.couriers.single()
        val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("MealTurns")))
        val work = BudgetedTaskQueue(tasks, maximumSteps = 1, nanoTime = { 0L })
        var tick = 0L
        var cycle = courier.cycle
        var input = bread
        work.drainAvailable { tick }
        val dispatcher = CivsSupplyDispatcher(tasks, work, { _, retained ->
            { input.copy(retained = retained, couriers = listOf(courier.copy(cycle = cycle)),
                requests = input.requests + CivSupplyRequest(hut.id, "COBBLESTONE", 64, 0, true)) }
        }, { _, _ -> true }, Executor(Runnable::run), { tick * 1_000L })
        fun pulse(): CivCargo {
            tick++
            paper.performTicks(1)
            dispatcher.request(city.id)
            dispatcher.pulse()
            return requireNotNull(dispatcher.plan(city.id, courier.workerId)).cargo
        }
        try {
            for (meal in listOf(bread, bread, grain, grain, bread)) {
                input = meal
                val delivery = pulse()
                delivery.material shouldBe if (meal === bread) "BREAD" else "WHEAT"
                pulse() shouldBe delivery
                dispatcher.release(city.id, courier.workerId)
                cycle++
                val construction = pulse()
                construction.material shouldBe "COBBLESTONE"
                pulse() shouldBe construction
                dispatcher.release(city.id, courier.workerId)
                cycle++
            }
        } finally { dispatcher.close(); work.close(); tasks.close() }
    }

    test("a larger courier load never increases a free import or blocks the last three wheat") {
        val city = bakeryVillage()
        val bakery = city.shop(BuildingType.BAKERY)
        val farm = city.shop(BuildingType.FARM)
        val local = supplyObservation(city)
        CivsLogistics.desiredStock(city, bakery) shouldBe mapOf("WHEAT" to 12L)
        CivsAutoSupplies.demands(city, null, CivsResidentFoods.BREAD_ONLY, local)
            .none { it.buildingId == bakery.id && "WHEAT" in it.required } shouldBe true
        val noFarmer = city.copy(workers = city.workers.filterNot { it.assignment == farm.id })
        CivsAutoSupplies.demands(noFarmer, null, CivsResidentFoods.BREAD_ONLY, supplyObservation(noFarmer))
            .single { it.buildingId == bakery.id }.required["WHEAT"] shouldBe 3L
        val three = bakerySnapshot(city, mapOf(farm.id to mapOf("WHEAT" to 3L)))
        allocateCivSupplies(three).plans.values.single().cargo.amount shouldBe 3L
        val requests = three.requests.map { if (it.material == "WHEAT") it.copy(inTransit = it.needed) else it }
        allocateCivSupplies(three.copy(requests = requests)).plans.values.none { it.destinationBuildingId == bakery.id } shouldBe true
    }

    test("public shortage caps promised loaves and a full pantry stops new batches") {
        val city = bakeryVillage()
        val bakery = city.shop(BuildingType.BAKERY)
        val tavern = city.shop(BuildingType.TAVERN)
        fun planned(stored: Long): Long {
            val goods = mapOf(tavern.id to mapOf("BREAD" to stored), bakery.id to mapOf("WHEAT" to 12L))
            val board = CivsProductionOrders.allocate(CivProductionSurvey(city, mapOf("WHEAT" to 12L, "BREAD" to stored),
                1L, null), bakerySnapshot(city, goods), emptyMap(), CivProductionBoard(), 1L)
            return board.orders.values.filter { it.buildingId == bakery.id }.sumOf { (it.untilCycle - it.fromCycle) * it.unitsPerCycle }
        }
        planned(0) shouldBe 16L
        planned(15) shouldBe 1L
        planned(16) shouldBe 0L
    }

    test("an inaccessible wheat surplus cannot stop local fields but enough reachable grain does") {
        val city = bakeryVillage()
        val farm = city.shop(BuildingType.FARM)
        val hut = city.shop(BuildingType.BUILDER_HUT)
        val warehouse = city.shop(BuildingType.WAREHOUSE)
        fun harvest(town: Settlement, stored: Long): Long {
            val goods = mapOf(hut.id to mapOf("WHEAT" to 128L), warehouse.id to mapOf("WHEAT" to stored))
            val board = CivsProductionOrders.allocate(CivProductionSurvey(town, mapOf("WHEAT" to 128L + stored),
                1L, null), bakerySnapshot(town, goods), emptyMap(), CivProductionBoard(), 1L)
            return board.orders.values.filter { it.buildingId == farm.id }.sumOf { it.untilCycle - it.fromCycle }
        }
        harvest(city, 0) shouldBe 4L
        harvest(city, 47) shouldBe 1L
        harvest(city, 48) shouldBe 0L
        val returning = city.copy(workers = city.workers.map { if (it.assignment == farm.id)
            CivsEquipment.collectSupplies(it, mapOf("WHEAT" to 1L)) else it })
        harvest(returning, 47) shouldBe 0L
        harvest(city.copy(workers = city.workers.map { it.copy(hunger = 20) }), 0) shouldBe 0L
    }

    test("one pickup respects the order, available whole recipes, bag room and the public reserve cap") {
        val city = bakeryVillage()
        val worker = city.workers.single { it.assignment == city.shop(BuildingType.BAKERY).id }
        val baker = CivsEquipment.collectSupplies(worker, mapOf("WHEAT" to 1L))
        fun pickup(ordered: Long, stock: Long, room: Long): Long =
            CivsEquipment.storageInputs(baker, CivsProduction.bakingInputs(city, baker, ordered, stock, room)).getValue("WHEAT")
        pickup(4, 2, 64) shouldBe 2L
        pickup(4, 6, 64) shouldBe 5L
        pickup(4, 64, 6) shouldBe 5L
        pickup(1, 64, 64) shouldBe 2L
        pickup(4, 64, 64) shouldBe 11L
        for (residents in listOf(9, 12, 39)) {
            val town = city.copy(workers = List(residents) { CivWorker(UUID.randomUUID(), "Resident$it", null) })
            CivsProduction.bakeryCapacity(town) shouldBe minOf(16L, residents.toLong())
            CivsProduction.bakeryCapacity(town.copy(autonomy = null)) shouldBe 1L
        }
    }

    test("native recovery replays the fixed order once and leaves unpaid or unrequested wheat in the bag") {
        val world = paper.addSimpleWorld("paid-bread")
        val base = bakeryVillage().copy(worldId = world.uid)
        val bakery = base.shop(BuildingType.BAKERY)
        val point = requireNotNull(bakery.control)
        world.loadChunk(point.x shr 4, point.z shr 4)
        val barrel = (world.getBlockAt(point.x, point.y, point.z).also { it.type = Material.BARREL }.state as Barrel).inventory
        CivsStorage(paper.createSimplePlugin("PaidBread")) { emptyArray() }.use { storage ->
            for ((wheat, requested, loaves) in listOf(Triple(12, 1, 1), Triple(2, 4, 0), Triple(3, 4, 1),
                Triple(8, 4, 2), Triple(12, 4, 4), Triple(17, 4, 4), Triple(17, 2, 2))) {
                barrel.clear()
                val city = base.copy(workers = base.workers.map { worker -> if (worker.assignment == bakery.id)
                    CivsEquipment.collectSupplies(worker, mapOf("WHEAT" to wheat.toLong())) else worker })
                val baker = city.workers.single { it.assignment == bakery.id }
                val order = CivProductionOrder(bakery.id, "BREAD", "BREAD", baker.completedCycles,
                    baker.completedCycles + 1, requested.toLong())
                val batch = CivsProduction.bakingBatch(city, bakery, baker, order)
                CivsProduction.bakingBatch(city, bakery, baker, null) shouldBe 1L
                CivsProduction.bakingBatch(city, bakery, baker, order.copy(fromCycle = baker.completedCycles + 1)) shouldBe 1L
                fun finish(town: Settlement, count: Long = batch) = CivsRules.deliver(town, town.owner, baker.id, bakery.id,
                    baker.completedCycles, baker.nextDeliveryAt, 60_000L, outputHandled = true, bakeryLoaves = count)
                val id = UUID.randomUUID()
                storage.reserve(city, id)
                try {
                    fun prepare() = storage.prepareProduction(city, bakery, baker, bakeryLoaves = batch)
                    if (loaves == 0) {
                        shouldThrow<CivsRejection> { finish(city) }.reason shouldBe "materials-missing"
                        shouldThrow<CivsRejection> { prepare() }.reason shouldBe "materials-missing"
                        barrel.isEmpty shouldBe true
                        continue
                    }
                    val plan = prepare()
                    val after = finish(city).copy(inventory = plan.inventoryAfter)
                    val completed = after.workers.single { it.id == baker.id }
                    CivsEquipment.usableCount(completed, "WHEAT") shouldBe wheat - 3 * loaves
                    completed.completedCycles shouldBe baker.completedCycles + 1
                    val receipt = CivInventoryTransaction(id, city.id, city.revision, after, plan.changes)
                    storage.seal(receipt)
                    barrel.isEmpty shouldBe true
                    val restored = Gson().fromJson(Gson().toJson(receipt), CivInventoryTransaction::class.java).validated()
                    restored.after shouldBe after
                    repeat(2) { storage.apply(restored) shouldBe CivInventoryApplyResult.Applied }
                    barrel.storageContents.filterNotNull() shouldBe listOf(ItemStack(Material.BREAD, loaves))
                    shouldThrow<CivsRejection> { finish(after) }.reason shouldBe "stale-delivery"
                    val ordinary = city.copy(autonomy = null)
                    val single = CivsProduction.bakingBatch(ordinary, bakery, baker, order)
                    CivsEquipment.usableCount(finish(ordinary, single).workers.single { it.id == baker.id }, "WHEAT") shouldBe wheat - 3
                } finally { storage.unlock(id) }
            }
        }
    }
})

private fun Settlement.shop(type: BuildingType) = buildings.single { it.type == type }

private fun bakeryVillage(): Settlement {
    val base = physicalAutoFixture()
    val bakery = base.shop(BuildingType.FORESTER).copy(type = BuildingType.BAKERY)
    val tavern = base.shop(BuildingType.QUARRY).copy(type = BuildingType.TAVERN)
    val workplaces = listOf(bakery, tavern, base.shop(BuildingType.FARM), base.shop(BuildingType.WAREHOUSE))
    return CivsRules.validate(base.copy(buildings = listOf(base.shop(BuildingType.TOWN_HALL), base.shop(BuildingType.BUILDER_HUT)) +
        workplaces, workers = workplaces.map { CivWorker(UUID.randomUUID(), it.type.name, it.id, nextDeliveryAt = 1, hunger = 0) }))
}

private fun bakerySnapshot(city: Settlement, goods: Map<UUID, Map<String, Long>>): CivSupplySnapshot {
    val capture = mockk<CivsSupplyCapture>()
    every { capture.step() } returns true
    every { capture.result } returns (supplyObservation(city, goods).inputKey as CivSupplyObservation).capture
    val planner = CivsSupplyPlanning(city, capture, emptyMap(), { null }, { false })
    val input = (1..city.workers.size + 2).firstNotNullOf { planner.step() }.detached()
    return input.copy(couriers = input.couriers.map { it.copy(bagRoom = it.bagRoom + ("COBBLESTONE" to 64L)) })
}
