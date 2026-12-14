package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import ru.arc.core.BoundedAsyncExecutor
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class CivsSupplyDispatcherTest : FunSpec({
    test("a detached dispatch keeps the admitted construction buffer when the owner edits its map") {
        val source = supplyFixture()
        val buffered = linkedMapOf("COBBLESTONE" to 12L, "DIRT" to 4L)
        val store = source.stores.getValue(SUPPLY_WAREHOUSE).copy(bufferedStock = buffered)
        val captured = source.copy(stores = source.stores + (store.id to store)).detached()
        buffered.clear()
        captured.stores.getValue(store.id).bufferedStock shouldBe mapOf("COBBLESTONE" to 12L, "DIRT" to 4L)
    }

    test("construction inputs may use a hall producer's output headroom") {
        val original = supplyFixture()
        val warehouse = original.stores.getValue(SUPPLY_WAREHOUSE).copy(stock = mapOf("COBBLESTONE" to 2L))
        val hall = original.stores.getValue(SUPPLY_TARGET).copy(type = BuildingType.TOWN_HALL,
            outputMaterial = "BOOK", capacity = CivSupplyCapacity(2, emptyMap()))
        val input = original.copy(stores = mapOf(warehouse.id to warehouse, hall.id to hall),
            requests = listOf(CivSupplyRequest(hall.id, "COBBLESTONE", 2, 0, true)),
            couriers = original.couriers.take(1).map { it.copy(bagRoom = mapOf("COBBLESTONE" to 64L)) },
            stackSizes = mapOf("COBBLESTONE" to 64))
        allocateCivSupplies(input).plans.values.single().cargo.amount shouldBe 2L
    }

    test("production headroom admits a needed tool but no new output backfill shipment") {
        val original = supplyFixture()
        val warehouse = original.stores.getValue(SUPPLY_WAREHOUSE).copy(stock = mapOf("OAK_LOG" to 64L, "IRON_AXE" to 1L))
        val forest = original.stores.getValue(SUPPLY_TARGET).copy(type = BuildingType.FORESTER,
            desiredStock = mapOf("IRON_AXE" to 1L), outputMaterial = "OAK_LOG", capacity = CivSupplyCapacity(2, emptyMap()))
        val input = original.copy(stores = mapOf(warehouse.id to warehouse, forest.id to forest),
            requests = listOf(CivSupplyRequest(forest.id, "OAK_LOG", 64, 0), CivSupplyRequest(forest.id, "IRON_AXE", 1, 0)),
            couriers = original.couriers.map { it.copy(bagRoom = mapOf("OAK_LOG" to 64L, "IRON_AXE" to 1L)) },
            stackSizes = mapOf("OAK_LOG" to 64, "IRON_AXE" to 1))
        val plans = allocateCivSupplies(input).plans.values
        plans.size shouldBe 1
        plans.single().cargo.material shouldBe "IRON_AXE"
        plans.single().cargo.amount shouldBe 1L
        plans.single().destinationBuildingId shouldBe forest.id
    }

    test("a saturated producer exports existing output before an ordinary supply trip to recover tool room") {
        val original = constructionCollectionFixture()
        val fullForest = original.stores.getValue(SUPPLY_QUARRY).copy(type = BuildingType.FORESTER,
            stock = mapOf("OAK_LOG" to 27L), desiredStock = mapOf("IRON_AXE" to 1L), outputMaterial = "OAK_LOG")
        val input = original.copy(stores = original.stores + (fullForest.id to fullForest),
            requests = listOf(CivSupplyRequest(SUPPLY_TAVERN, "BREAD", 4, 0), CivSupplyRequest(fullForest.id, "IRON_AXE", 1, 0)),
            couriers = original.couriers.map { it.copy(bagRoom = mapOf("OAK_LOG" to 64L, "IRON_AXE" to 1L, "BREAD" to 64L)) },
            stackSizes = original.stackSizes + mapOf("OAK_LOG" to 64, "IRON_AXE" to 1))
        val selected = allocateCivSupplies(input).plans.values.single()
        selected.cargo.material shouldBe "OAK_LOG"
        selected.cargo.sourceBuildingId shouldBe fullForest.id
        selected.destinationBuildingId shouldBe SUPPLY_WAREHOUSE
        selected.cargo.amount shouldBe 27L

        val olderMeal = CivSupplyTask(null, null, SUPPLY_TAVERN, "BREAD", false)
        val newerRecovery = CivSupplyTask(fullForest.id, null, SUPPLY_WAREHOUSE, "OAK_LOG", false)
        allocateCivSupplies(input, ages = mapOf(olderMeal to 0L, newerRecovery to 10L), now = 20L)
            .plans.values.single().cargo.material shouldBe "BREAD"

        val noDestinationRoom = input.copy(stores = input.stores + (SUPPLY_WAREHOUSE to
            input.stores.getValue(SUPPLY_WAREHOUSE).copy(capacity = CivSupplyCapacity(0, emptyMap()))))
        allocateCivSupplies(noDestinationRoom).plans.values.any { it.cargo.sourceBuildingId == fullForest.id } shouldBe false
        fullForest.stock shouldBe mapOf("OAK_LOG" to 27L)
    }

    test("construction shortage collects its missing quarry goods before ordinary tavern supply") {
        val input = constructionCollectionFixture()
        val collection = allocateCivSupplies(input).plans.values.single()
        collection.cargo.material shouldBe "COBBLESTONE"
        collection.cargo.amount shouldBe 2L
        collection.cargo.sourceBuildingId shouldBe SUPPLY_QUARRY
        collection.destinationBuildingId shouldBe SUPPLY_WAREHOUSE

        val warehouse = input.stores.getValue(SUPPLY_WAREHOUSE)
        val unloaded = input.copy(stores = input.stores + (SUPPLY_WAREHOUSE to warehouse.copy(
            stock = warehouse.stock + ("COBBLESTONE" to collection.cargo.amount))),
            couriers = input.couriers.map { it.copy(cycle = it.cycle + 1) })
        val delivery = allocateCivSupplies(unloaded).plans.values.single()
        delivery.cargo.material shouldBe "COBBLESTONE"
        delivery.cargo.amount shouldBe 2L
        delivery.cargo.sourceBuildingId shouldBe SUPPLY_WAREHOUSE
        delivery.destinationBuildingId shouldBe SUPPLY_TARGET
    }

    test("priority collection is bounded by construction stock and incoming goods") {
        val fixture = constructionCollectionFixture()
        // Isolate construction demand from the independent recovery of a saturated producer.
        val original = fixture.copy(stores = fixture.stores + (SUPPLY_QUARRY to
            fixture.stores.getValue(SUPPLY_QUARRY).copy(capacity = CivSupplyCapacity(3, emptyMap()))))
        val input = original.copy(couriers = original.couriers + original.couriers.single().copy(workerId = SUPPLY_SECOND))
        val plans = allocateCivSupplies(input).plans
        plans.values.filter { it.cargo.material == "COBBLESTONE" }.sumOf { it.cargo.amount } shouldBe 2L
        plans.values.single { it.cargo.material == "BREAD" }.cargo.amount shouldBe 4L

        val picked = plans.getValue(SUPPLY_COURIER).let { it.copy(carrying = true,
            cargo = it.cargo.copy(inventoryBacked = true)) }
        val carrying = input.copy(couriers = input.couriers.filterNot { it.workerId == SUPPLY_COURIER },
            retained = mapOf(SUPPLY_COURIER to picked))
        allocateCivSupplies(carrying).plans.getValue(SUPPLY_SECOND).cargo.material shouldBe "BREAD"

        val supplied = input.copy(requests = input.requests.map { if (it.construction) it.copy(inTransit = 2) else it })
        allocateCivSupplies(supplied).plans.getValue(SUPPLY_COURIER).cargo.material shouldBe "BREAD"
    }

    test("without couriers the smith still gets a tool order and its missing inputs stay visible") {
        val input = readyToolPriorityFixture().copy(couriers = emptyList())
        val result = allocateCivSupplies(input)
        result.plans shouldBe emptyMap()
        result.served shouldBe emptySet()
        result.crafts.values.single().material shouldBe "IRON_PICKAXE"
        (CivSupplyTask(null, null, SUPPLY_QUARRY, "IRON_PICKAXE", false) in result.seen) shouldBe true
        (CivSupplyTask(null, null, SUPPLY_BLACKSMITH, "IRON_INGOT", false) in result.seen) shouldBe true
    }

    test("busy couriers retain collection age while vanished source excess is pruned") {
        val original = constructionCollectionFixture()
        val nearby = original.stores.getValue(SUPPLY_TAVERN).copy(stock = mapOf("BOOK" to 8L), outputMaterial = "BOOK")
        val input = original.copy(requests = emptyList(), stores = original.stores + (SUPPLY_TAVERN to nearby),
            couriers = original.couriers.map { it.copy(bagRoom = it.bagRoom + ("BOOK" to 64L)) },
            stackSizes = original.stackSizes + ("BOOK" to 64))
        val distantTask = CivSupplyTask(SUPPLY_QUARRY, null, SUPPLY_WAREHOUSE, "COBBLESTONE", false)
        val nearbyTask = CivSupplyTask(SUPPLY_TAVERN, null, SUPPLY_WAREHOUSE, "BOOK", false)
        val ages = mapOf(distantTask to 0L, nearbyTask to 100L)
        val carrying = allocateCivSupplies(input).plans.values.single().let { it.copy(carrying = true,
            cargo = it.cargo.copy(inventoryBacked = true)) }
        val busy = input.copy(couriers = emptyList(), retained = mapOf(SUPPLY_COURIER to carrying))
        val seen = allocateCivSupplies(busy, ages, now = 200).seen
        (distantTask in seen) shouldBe true
        val retainedAges = ages.filterKeys { it in seen }
        allocateCivSupplies(input, retainedAges, now = 300).plans.values.single().cargo.sourceBuildingId shouldBe SUPPLY_QUARRY

        val exhausted = busy.copy(stores = busy.stores + (SUPPLY_QUARRY to busy.stores.getValue(SUPPLY_QUARRY)
            .copy(stock = mapOf("COBBLESTONE" to 32L))))
        (distantTask in allocateCivSupplies(exhausted, ages, now = 400).seen) shouldBe false
    }

    test("workshop incidental excess leaves while ingredients and destination room remain reserved") {
        val original = supplyFixture()
        val workshop = original.stores.getValue(SUPPLY_TARGET).copy(
            stock = mapOf("DIRT" to 96L, "OAK_LOG" to 8L),
            desiredStock = mapOf("OAK_LOG" to 8L), outputMaterial = "OAK_PLANKS")
        val input = original.copy(requests = emptyList(), stores = original.stores + (SUPPLY_TARGET to workshop),
            couriers = original.couriers.map { it.copy(bagRoom = mapOf("DIRT" to 64L, "OAK_LOG" to 64L)) },
            stackSizes = original.stackSizes + mapOf("DIRT" to 64, "OAK_LOG" to 64))
        val plans = allocateCivSupplies(input).plans
        plans.size shouldBe 2
        plans.values.map { it.cargo.material }.toSet() shouldBe setOf("DIRT")
        plans.values.sumOf { it.cargo.amount } shouldBe 96L
        allocateCivSupplies(input.copy(retained = plans)).plans shouldBe plans

        val warehouse = input.stores.getValue(SUPPLY_WAREHOUSE)
        val full = input.copy(stores = input.stores + (SUPPLY_WAREHOUSE to warehouse.copy(
            capacity = CivSupplyCapacity(0, emptyMap()))))
        allocateCivSupplies(full).plans shouldBe emptyMap()
        val partial = full.copy(stores = full.stores + (SUPPLY_WAREHOUSE to warehouse.copy(
            capacity = CivSupplyCapacity(0, mapOf("DIRT" to 5L)))))
        allocateCivSupplies(partial).plans.values.sumOf { it.cargo.amount } shouldBe 5L

        val personalStore = input.copy(stores = input.stores + (SUPPLY_TARGET to workshop.copy(outputMaterial = null)))
        allocateCivSupplies(personalStore).plans shouldBe emptyMap()
    }

    test("different materials cannot independently reserve the same empty destination slot") {
        val input = supplyFixture().let { it.copy(
            requests = listOf(CivSupplyRequest(SUPPLY_TARGET, "IRON_INGOT", 64, 0), CivSupplyRequest(SUPPLY_TARGET, "STICK", 64, 0)),
            stores = it.stores + (SUPPLY_TARGET to it.stores.getValue(SUPPLY_TARGET).copy(capacity = CivSupplyCapacity(1, emptyMap())))) }
        val result = allocateCivSupplies(input)
        result.plans.size shouldBe 1
        result.plans.values.sumOf { it.cargo.amount } shouldBe 64L

        val withPartial = input.copy(requests = listOf(CivSupplyRequest(SUPPLY_TARGET, "IRON_INGOT", 16, 0),
            CivSupplyRequest(SUPPLY_TARGET, "STICK", 64, 0)), stores = input.stores +
            (SUPPLY_TARGET to input.stores.getValue(SUPPLY_TARGET).copy(capacity = CivSupplyCapacity(1, mapOf("IRON_INGOT" to 16)))))
        allocateCivSupplies(withPartial).plans.values.associate { it.cargo.material to it.cargo.amount } shouldBe
            mapOf("IRON_INGOT" to 16L, "STICK" to 64L)
    }

    test("two partial shipments share their material stack but never exceed source stock or demand") {
        val input = supplyFixture().let { it.copy(
            stores = it.stores + (SUPPLY_TARGET to it.stores.getValue(SUPPLY_TARGET).copy(capacity = CivSupplyCapacity(1, emptyMap()))),
            couriers = it.couriers.map { courier -> courier.copy(bagRoom = mapOf("IRON_INGOT" to 32L)) }) }
        val plans = allocateCivSupplies(input).plans
        plans.size shouldBe 2
        plans.values.map { it.cargo.amount } shouldBe listOf(32L, 32L)
        val scarce = input.copy(stores = input.stores + (SUPPLY_WAREHOUSE to input.stores.getValue(SUPPLY_WAREHOUSE)
            .copy(stock = mapOf("IRON_INGOT" to 40L))))
        allocateCivSupplies(scarce).plans.values.sumOf { it.cargo.amount } shouldBe 40L
        val smallDemand = input.copy(requests = listOf(CivSupplyRequest(SUPPLY_TARGET, "IRON_INGOT", 35, 0)))
        allocateCivSupplies(smallDemand).plans.values.sumOf { it.cargo.amount } shouldBe 35L
    }

    test("virtual destination room is one shared unit allowance across materials") {
        val input = supplyFixture().let { it.copy(
            requests = listOf(CivSupplyRequest(SUPPLY_TARGET, "IRON_INGOT", 32, 0), CivSupplyRequest(SUPPLY_TARGET, "STICK", 32, 0)),
            stores = it.stores + (SUPPLY_TARGET to it.stores.getValue(SUPPLY_TARGET)
                .copy(capacity = CivSupplyCapacity(0, emptyMap(), 40)))) }
        val plans = allocateCivSupplies(input).plans.values
        plans.size shouldBe 2
        plans.sumOf { it.cargo.amount } shouldBe 40L
    }

    test("retained trips survive recomputation and an invalid combined reservation is not silently shrunk") {
        val input = supplyFixture().copy(requests = listOf(CivSupplyRequest(SUPPLY_TARGET, "IRON_INGOT", 128, 0)))
        val original = allocateCivSupplies(input).plans
        original.size shouldBe 2
        val retained = input.copy(retained = original)
        allocateCivSupplies(retained).plans shouldBe original
        val changed = retained.copy(stores = retained.stores + (SUPPLY_WAREHOUSE to retained.stores.getValue(SUPPLY_WAREHOUSE)
            .copy(stock = mapOf("IRON_INGOT" to 70L))))
        val reduced = allocateCivSupplies(changed).plans
        reduced.size shouldBe 1
        reduced.values.single() shouldBe original.getValue(SUPPLY_COURIER)
        reduced.values.single().cargo.amount shouldBe 64L
    }

    test("carried cargo consumes destination capacity and in-transit demand exactly once even if now full") {
        val input = supplyFixture()
        val picked = allocateCivSupplies(input).plans.getValue(SUPPLY_COURIER).let {
            it.copy(carrying = true, cargo = it.cargo.copy(inventoryBacked = true)) }
        val carrying = input.copy(retained = mapOf(SUPPLY_COURIER to picked),
            couriers = input.couriers.filterNot { it.workerId == SUPPLY_COURIER },
            requests = listOf(CivSupplyRequest(SUPPLY_TARGET, "IRON_INGOT", 128, 64)))
        val result = allocateCivSupplies(carrying)
        result.plans.size shouldBe 2
        result.plans.getValue(SUPPLY_COURIER) shouldBe picked
        result.plans.values.filterNot { it.carrying }.sumOf { it.cargo.amount } shouldBe 64L
        val full = carrying.copy(stores = carrying.stores + (SUPPLY_TARGET to carrying.stores.getValue(SUPPLY_TARGET)
            .copy(capacity = CivSupplyCapacity(0, emptyMap()))))
        allocateCivSupplies(full).plans shouldBe mapOf(SUPPLY_COURIER to picked)
    }

    test("ordinary worker bags cannot be offered even when two couriers are free") {
        val input = supplyFixture().copy(requests = emptyList(),
            workerSources = listOf(CivSupplyWorkerSource(UUID(0, 300), SUPPLY_TARGET, CivPosition(80, 64, 0),
                mapOf("IRON_INGOT" to 32L, "STICK" to 32L))))
        allocateCivSupplies(input).plans shouldBe emptyMap()
    }

    test("building stock uses its entrance and remains offered independently of its producer actor") {
        val base = supplyFixture()
        val building = base.stores.getValue(SUPPLY_TARGET).copy(outputMaterial = "IRON_INGOT",
            stock = mapOf("IRON_INGOT" to 32L, "STICK" to 32L))
        val producer = CivSupplyWorkerSource(UUID(0, 300), SUPPLY_TARGET, CivPosition(80, 64, 0), mapOf("IRON_INGOT" to 64L))
        val input = base.copy(stores = base.stores + (building.id to building), requests = emptyList(), workerSources = listOf(producer))
        val plans = allocateCivSupplies(input).plans
        plans.size shouldBe 2
        plans.values.forEach {
            it.cargo.sourceWorkerId shouldBe null
            it.cargo.sourceBuildingId shouldBe building.id
            it.cargo.sourceEntrance shouldBe building.entrance
            it.cargo.amount shouldBe 32L
        }
        allocateCivSupplies(input.copy(retained = plans, workerSources = emptyList())).plans shouldBe plans
        allocateCivSupplies(input.copy(retained = plans, workerSources = listOf(producer.copy(meeting = CivPosition(-80, 64, 0))))).plans shouldBe plans
    }

    test("construction keeps priority while age and courier waiting order prevent ordinary first-match bias") {
        val input = supplyFixture()
        val far = UUID(0, 30)
        val stores = input.stores + (far to input.stores.getValue(SUPPLY_TARGET).copy(id = far,
            entrance = CivPosition(20, 64, 0), control = CivPosition(20, 64, 0)))
        val requests = listOf(CivSupplyRequest(SUPPLY_TARGET, "IRON_INGOT", 64, 0), CivSupplyRequest(far, "IRON_INGOT", 64, 0))
        val scarce = input.copy(stores = stores + (SUPPLY_WAREHOUSE to stores.getValue(SUPPLY_WAREHOUSE)
            .copy(stock = mapOf("IRON_INGOT" to 64))), requests = requests)
        val aged = mapOf(CivSupplyTask(null, null, far, "IRON_INGOT", false) to 0L)
        val fair = allocateCivSupplies(scarce, aged, mapOf(SUPPLY_COURIER to 100L), now = 200)
        fair.plans.keys shouldBe setOf(SUPPLY_SECOND)
        fair.plans.values.single().destinationBuildingId shouldBe far
        val construction = scarce.copy(requests = listOf(requests[0].copy(construction = true), requests[1]),
            constructionTargets = mapOf(SUPPLY_WAREHOUSE to SUPPLY_TARGET))
        allocateCivSupplies(construction, aged, now = 200).plans.values.single().destinationBuildingId shouldBe SUPPLY_TARGET
    }

    test("explicit updates coalesce promptly and cached lookups do not repeat capture") {
        MockBukkitTestRuntime.open().use { paper ->
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("SupplyCoalescing")))
            val work = BudgetedTaskQueue(tasks, maximumSteps = 1, nanoTime = { 0L })
            var tick = 0L
            var now = 0L
            work.drainAvailable { tick }
            var captures = 0
            var valid = true
            val dispatcher = CivsSupplyDispatcher(tasks, work, { _, retained ->
                captures++
                { supplyFixture().copy(retained = retained) }
            }, { _, _ -> valid }, Executor(Runnable::run), { now })
            fun pulse() { tick++; paper.performTicks(1); dispatcher.pulse() }
            try {
                dispatcher.request(SUPPLY_CITY)
                pulse()
                captures shouldBe 1
                val first = dispatcher.plan(SUPPLY_CITY, SUPPLY_COURIER)
                (first != null) shouldBe true
                repeat(20) { dispatcher.plan(SUPPLY_CITY, SUPPLY_COURIER); pulse() }
                captures shouldBe 1
                repeat(20) { dispatcher.request(SUPPLY_CITY) }
                now = 249; pulse(); captures shouldBe 1
                now = 250; pulse(); captures shouldBe 2
                dispatcher.plan(SUPPLY_CITY, SUPPLY_COURIER) shouldBe first
                valid = false
                dispatcher.request(SUPPLY_CITY)
                now = 500; pulse()
                dispatcher.failure(SUPPLY_CITY) shouldBe "stale-input"
                dispatcher.plan(SUPPLY_CITY, SUPPLY_COURIER) shouldBe first
                valid = true
                now = 750; pulse()
                dispatcher.failure(SUPPLY_CITY) shouldBe null
                captures shouldBe 4
            } finally { dispatcher.close(); work.close(); tasks.close() }
        }
    }

    test("production lots survive unrelated supply changes and new demand wakes on the next city review") {
        MockBukkitTestRuntime.open().use { paper ->
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("ProductionDispatch")))
            val work = BudgetedTaskQueue(tasks, maximumSteps = 1, nanoTime = { 0L })
            val original = forestryCity(autonomous = false)
            val farm = original.buildings.last().copy(type = BuildingType.FARM, production = "WHEAT")
            var city = original.copy(buildings = listOf(original.buildings.first(), farm).map { it.copy(control = it.anchor) })
            val worker = city.workers.single()
            var now = 10_000L
            var tick = 0L
            var reviews = 0
            var logisticsCurrent = true
            work.drainAvailable { tick }
            lateinit var dispatcher: CivsSupplyDispatcher
            dispatcher = CivsSupplyDispatcher(tasks, work, { id, _ ->
                val snapshot = supplyObservation(city)
                val survey = if (dispatcher.productionReviewDue(id, now)) {
                    reviews++
                    CivsProductionOrders.survey(city, snapshot, now)
                } else null
                val step: () -> CivSupplySnapshot? = { snapshot.copy(productionSurvey = survey) }
                step
            }, { _, _ -> logisticsCurrent }, Executor(Runnable::run), { now })
            fun pulse() { tick++; paper.performTicks(1); dispatcher.request(city.id); dispatcher.pulse() }
            try {
                pulse()
                val order = requireNotNull(dispatcher.productionOrder(city.id, worker))
                order.untilCycle shouldBe 4L
                var working = worker.copy(completedCycles = 1L, hunger = 18)
                city = city.copy(workers = listOf(working), inventory = CivInventory(CivStorageMode.VIRTUAL, mapOf("WHEAT" to 100L)))
                repeat(20) {
                    now += 1_000L
                    pulse()
                    dispatcher.productionOrder(city.id, working) shouldBe order
                }
                reviews shouldBe 1
                logisticsCurrent = false
                now = 40_000L
                pulse()
                dispatcher.productionOrder(city.id, working) shouldBe order
                reviews shouldBe 2
                working = working.copy(completedCycles = order.untilCycle)
                city = city.copy(workers = listOf(working))
                dispatcher.productionOrder(city.id, working) shouldBe null
                now = 70_000L
                pulse()
                dispatcher.productionOrder(city.id, working) shouldBe null
                city = city.copy(inventory = CivInventory(CivStorageMode.VIRTUAL))
                now = 100_000L
                pulse()
                requireNotNull(dispatcher.productionOrder(city.id, working)).fromCycle shouldBe working.completedCycles
                reviews shouldBe 4
                dispatcher.remove(city.id)
                dispatcher.productionOrder(city.id, working) shouldBe null
            } finally { dispatcher.close(); work.close(); tasks.close() }
        }
    }

    test("an ordinary shovel lot funds its carried kit and yields the next cycle to missing work tools") {
        MockBukkitTestRuntime.open().use { paper ->
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("RequiredWorkTool")))
            val work = BudgetedTaskQueue(tasks, maximumSteps = 1, nanoTime = { 0L })
            val base = forestryCity(autonomous = false)
            val forest = base.buildings.last().copy(control = base.buildings.last().anchor)
            fun building(id: Long, type: BuildingType) = forest.copy(id = UUID(0, id), type = type, production = null)
            val smith = building(40, BuildingType.BLACKSMITH)
            val kiln = building(41, BuildingType.SMELTERY)
            val depot = building(42, BuildingType.WAREHOUSE)
            val tower = building(43, BuildingType.GUARD_TOWER)
            fun worker(id: Long, at: CivBuilding) = base.workers.single().copy(id = UUID(0, id), assignment = at.id)
            var smithWorker = worker(51, smith)
            var kilnWorker = worker(52, kiln)
            val courier = worker(53, depot)
            val others = List(3) { worker(60L + it, forest) } + listOf(courier, worker(54, tower))
            val city = base.copy(inventory = CivInventory(CivStorageMode.PHYSICAL), autonomy = CivAutonomy(),
                research = CivResearchState(setOf(CivResearchId.METALLURGY)), settings = CivSettlementSettings(garrisonSupplies = true),
                buildings = listOf(base.buildings.first().copy(control = base.buildings.first().anchor), forest, smith, kiln, depot, tower))
            var depotStock = mapOf("CHARCOAL" to 32L, "STICK" to 6L)
            var smithCarries = emptyMap<String, Long>()
            var carried = emptyMap<UUID, CivCourierPlan>()
            var needed = 0L
            var shovels = 3L
            var seed = true
            var now = 10_000L
            lateinit var dispatcher: CivsSupplyDispatcher
            dispatcher = CivsSupplyDispatcher(tasks, work, { _, _ ->
                val current = city.copy(workers = others + listOf(smithWorker, kilnWorker))
                val raw = supplyObservation(current, mapOf(depot.id to depotStock))
                val observed = raw.inputKey as CivSupplyObservation
                val snapshot = raw.copy(inputKey = observed.copy(capture = observed.capture.copy(complete = true,
                    startedAtMillis = now, plainStock = depotStock), itemReceipt = UUID(0, 90).takeIf { seed }),
                    requests = listOf(CivSupplyRequest(tower.id, "IRON_SHOVEL", shovels, 0), CivSupplyRequest(forest.id, "IRON_AXE", needed, 0)),
                    retained = carried, craftJobs = dispatcher.craftJobs(city.id),
                    craftWorkers = listOf(CivCraftWorker(smithWorker.id, smith.id, smithWorker.completedCycles, 2, smithCarries, false, smith.type),
                        CivCraftWorker(kilnWorker.id, kiln.id, kilnWorker.completedCycles, 2, emptyMap(), false, kiln.type,
                            CivsProduction.options(current, kiln).toSet())),
                    stackSizes = CivsCarpentry.materials.associateWith { 64 })
                val survey = if (dispatcher.productionReviewDue(city.id, now)) CivsProductionOrders.survey(current, snapshot, now) else null
                val step: () -> CivSupplySnapshot? = { snapshot.copy(productionSurvey = survey) }
                step
            }, { _, _ -> true }, Executor(Runnable::run), { now })
            fun pulse() { paper.performTicks(1); now += 1_000; dispatcher.request(city.id); dispatcher.pulse() }
            try {
                pulse()
                val ordinary = requireNotNull(dispatcher.productionOrder(city.id, smithWorker))
                ordinary.material shouldBe "IRON_SHOVEL"
                ordinary.untilCycle shouldBe 3L
                seed = false
                needed = 3
                pulse()
                val iron = requireNotNull(dispatcher.craftJob(city.id, kilnWorker.id))
                iron.demandMaterial shouldBe "IRON_AXE"
                iron.inputs shouldBe mapOf("RAW_IRON" to 8L, "CHARCOAL" to 1L)
                depotStock = depotStock + ("IRON_INGOT" to 8L)
                kilnWorker = kilnWorker.copy(completedCycles = 1)
                smithCarries = mapOf("IRON_INGOT" to 1L)
                val sticks = CivCargo(UUID(0, 91), depot.id, depot.id, smith.id, depot.entrance, "STICK", 2, inventoryBacked = true)
                carried = mapOf(courier.id to CivCourierPlan(sticks, smith.id, smith.entrance, true))
                pulse()
                dispatcher.productionOrder(city.id, smithWorker) shouldBe ordinary
                dispatcher.craftJob(city.id, smithWorker.id) shouldBe null
                carried = emptyMap()
                smithCarries = CivsProduction.inputs(smith)
                pulse()
                dispatcher.productionOrder(city.id, smithWorker) shouldBe ordinary
                dispatcher.craftJob(city.id, smithWorker.id) shouldBe null
                smithWorker = smithWorker.copy(completedCycles = 1)
                smithCarries = emptyMap()
                shovels--
                pulse()
                requireNotNull(dispatcher.craftJob(city.id, smithWorker.id)).let { axe ->
                    axe.material shouldBe "IRON_AXE"
                    axe.inputs shouldBe mapOf("IRON_INGOT" to 3L, "STICK" to 2L)
                    axe.targetBuildingId shouldBe forest.id
                }
                dispatcher.productionOrder(city.id, smithWorker) shouldBe null
                smithWorker = smithWorker.copy(completedCycles = 2)
                depotStock = depotStock + mapOf("IRON_INGOT" to 5L, "STICK" to 4L)
                needed = 2
                pulse()
                dispatcher.craftJob(city.id, smithWorker.id)?.material shouldBe "IRON_AXE"
                smithWorker = smithWorker.copy(completedCycles = 3)
                depotStock = depotStock + mapOf("IRON_INGOT" to 2L, "STICK" to 2L)
                needed = 0
                pulse()
                dispatcher.craftJob(city.id, smithWorker.id)?.material shouldBe "IRON_SHOVEL"
            } finally { dispatcher.close(); work.close(); tasks.close() }
        }
    }

    test("focused supply diagnostics expose accepted tool and upkeep stock requests before truncation without recapture") {
        MockBukkitTestRuntime.open().use { paper ->
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("SupplyDiagnostics")))
            val work = BudgetedTaskQueue(tasks, maximumSteps = 1, nanoTime = { 0L })
            var tick = 0L
            var now = 1_000L
            var captures = 0
            work.drainAvailable { tick }
            val miner = UUID(0, 900)
            val upgrade = UUID(0, 901)
            val base = supplyFixture()
            val warehouse = base.stores.getValue(SUPPLY_WAREHOUSE).copy(type = BuildingType.WAREHOUSE,
                stock = mapOf("IRON_PICKAXE" to 1L))
            val quarry = base.stores.getValue(SUPPLY_TARGET).copy(type = BuildingType.QUARRY,
                stock = mapOf("COBBLESTONE" to 32L), desiredStock = mapOf("IRON_PICKAXE" to 1L),
                outputMaterial = "COBBLESTONE", capacity = CivSupplyCapacity(1, mapOf("COBBLESTONE" to 12L), outputEmptySlots = 0))
            val sources = (0..7).map { n -> warehouse.copy(id = UUID(0, 200L + n), type = BuildingType.SMELTERY,
                control = CivPosition(20 + n, 64, 0), outputMaterial = "IRON_INGOT") }
            fun observed(value: CivSupplySnapshot, startedAt: Long): CivSupplySnapshot {
                val captured = value.stores.mapValues { (id, store) -> CivSupplyCapturedStore(store.stock, store.capacity,
                    CivSupplyStorageKey(SUPPLY_CITY, UUID(0, 2), UUID(0, 3), CivStorageMode.PHYSICAL, id,
                        requireNotNull(store.type), BuildingPhase.ACTIVE, 1, CivBox(store.control, store.control.copy(y = 68)),
                        store.control, mapOf(store.control to "BARREL"), emptyMap(), 1,
                        upgrade.takeIf { id == warehouse.id }), containers = 1) }
                return value.copy(inputKey = CivSupplyObservation(Unit, CivSupplyCaptureResult(SUPPLY_CITY, captured,
                    startedAtMillis = startedAt, complete = true)))
            }
            val requests = (listOf(warehouse) + sources).map { CivSupplyRequest(it.id, "DIRT", 1, 0) } +
                CivSupplyRequest(quarry.id, "IRON_PICKAXE", 1, 0) +
                CivSupplyRequest(quarry.id, "COBBLESTONE", 16, 4)
            var input = observed(base.copy(stores = (listOf(warehouse) + sources + quarry).associateBy { it.id },
                requests = requests, couriers = base.couriers.take(1).map { it.copy(bagRoom = mapOf("IRON_PICKAXE" to 1L)) },
                stackSizes = base.stackSizes + mapOf("IRON_PICKAXE" to 1, "DIRT" to 64)), 100)
            val dispatcher = CivsSupplyDispatcher(tasks, work, { _, _ ->
                captures++
                val captured = input
                val step: () -> CivSupplySnapshot? = { captured }
                step
            }, { _, _ -> true }, Executor(Runnable::run), { now })
            fun entry(focused: Boolean = true): Map<*, *> {
                val result = if (focused) dispatcher.debug(SUPPLY_CITY, miner, quarry.id) else dispatcher.debug(SUPPLY_CITY)
                return (result["entries"] as List<*>).single() as Map<*, *>
            }
            fun pulse() { tick++; paper.performTicks(1); dispatcher.pulse() }
            try {
                dispatcher.request(SUPPLY_CITY)
                entry()["acceptedStores"] shouldBe null
                captures shouldBe 0
                pulse()
                val first = entry()
                val stores = first["acceptedStores"] as Map<*, *>
                stores["source"] shouldBe "accepted-observation-cache"
                stores["freshNativeRead"] shouldBe false
                stores["total"] shouldBe 10
                stores["truncated"] shouldBe true
                stores["ageMillis"] shouldBe 900L
                stores["generationStale"] shouldBe false
                val rows = stores["entries"] as List<*>
                rows.size shouldBe 8
                val focus = rows.first() as Map<*, *>
                focus["building"] shouldBe quarry.id.toString()
                focus["plainStock"] shouldBe mapOf("IRON_PICKAXE" to 0L, "COBBLESTONE" to 32L)
                focus["desiredStock"] shouldBe mapOf("IRON_PICKAXE" to 1L, "COBBLESTONE" to 0L)
                focus["capacity"] shouldBe mapOf("emptySlots" to 1,
                    "partialRoom" to mapOf("IRON_PICKAXE" to 0L, "COBBLESTONE" to 12L),
                    "outputEmptySlots" to 0, "virtualRoom" to null)
                val relay = rows.map { it as Map<*, *> }.single { it["building"] == warehouse.id.toString() }
                relay["plainStock"] shouldBe mapOf("IRON_PICKAXE" to 1L, "COBBLESTONE" to 0L)
                relay["upgradingOrder"] shouldBe upgrade.toString()
                val focusedRequests = first["acceptedRequests"] as Map<*, *>
                focusedRequests["total"] shouldBe 2
                ((focusedRequests["entries"] as List<*>).first() as Map<*, *>) shouldBe mapOf(
                    "building" to quarry.id.toString(), "material" to "COBBLESTONE", "needed" to 16L,
                    "inTransit" to 4L, "construction" to false)
                (first["assignments"] as Map<*, *>)["total"] shouldBe 1 // Physical-container cargo has no source worker ID.
                val unfiltered = entry(false)
                val unfilteredRequests = unfiltered["acceptedRequests"] as Map<*, *>
                unfilteredRequests["total"] shouldBe 11
                unfilteredRequests["truncated"] shouldBe true
                ((unfilteredRequests["entries"] as List<*>).first() as Map<*, *>)["material"] shouldBe "COBBLESTONE"
                val unfilteredStores = unfiltered["acceptedStores"] as Map<*, *>
                ((unfilteredStores["entries"] as List<*>).first() as Map<*, *>)["building"] shouldBe quarry.id.toString()
                val smith = sources.first().copy(type = BuildingType.BLACKSMITH, stock = emptyMap())
                input = observed(input.copy(stores = input.stores.mapValues { (_, store) ->
                    if (store.id == smith.id) smith else store.copy(stock = store.stock - "IRON_PICKAXE" +
                        if (store.id == warehouse.id) mapOf("IRON_INGOT" to 3L, "STICK" to 2L) else emptyMap())
                }, craftWorkers = listOf(CivCraftWorker(UUID(0, 902), smith.id, 0, 1, emptyMap(), false, BuildingType.BLACKSMITH))), 1_100)
                dispatcher.request(SUPPLY_CITY)
                now = 1_300
                pulse()
                val crafts = entry()["crafts"] as Map<*, *>
                crafts["total"] shouldBe 1
                ((crafts["entries"] as List<*>).single() as Map<*, *>)["target"] shouldBe quarry.id.toString()
                (entry(false)["crafts"] as Map<*, *>)["total"] shouldBe 1
                (entry()["acceptedStores"] as Map<*, *>)["ageMillis"] shouldBe 200L
                repeat(3) { entry() }
                captures shouldBe 2
                entry()["requested"] shouldBe false
                val job = dispatcher.craftJobs(SUPPLY_CITY).values.single()
                dispatcher.releaseCraft(SUPPLY_CITY, job.workerId, job.id)
                (entry()["acceptedStores"] as Map<*, *>)["generationStale"] shouldBe true
                captures shouldBe 2
            } finally { dispatcher.close(); work.close(); tasks.close() }
        }
    }

    test("the forty-ninth city is admitted when an earlier job completes rather than held by cached plans") {
        MockBukkitTestRuntime.open().use { paper ->
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("SupplyAdmission")))
            val work = BudgetedTaskQueue(tasks, maximumSteps = 1, nanoTime = { 0L })
            var tick = 0L
            work.drainAvailable { tick }
            val admitted = linkedSetOf<UUID>()
            val dispatcher = CivsSupplyDispatcher(tasks, work, { id, _ ->
                admitted += id
                { supplyFixture().copy(cityId = id) }
            }, { _, _ -> true }, Executor(Runnable::run), { 0L })
            val ids = (1..49).map { UUID(1, it.toLong()) }
            try {
                ids.forEach { dispatcher.request(it) }
                dispatcher.pulse()
                admitted.size shouldBe 48
                tick++; paper.performTicks(1); dispatcher.pulse()
                admitted.size shouldBe 49
                while (ids.any { dispatcher.plan(it, SUPPLY_COURIER) == null } && tick < 100) {
                    tick++; paper.performTicks(1); dispatcher.pulse()
                }
                ids.all { dispatcher.plan(it, SUPPLY_COURIER) != null } shouldBe true
            } finally { dispatcher.close(); work.close(); tasks.close() }
        }
    }

    test("known saves leave all 48 admission slots available and retry once for coalesced requests") {
        MockBukkitTestRuntime.open().use { paper ->
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("SupplyDeferredAdmission")))
            val work = BudgetedTaskQueue(tasks, maximumSteps = 64, nanoTime = { 0L })
            val ids = (1..49).map { UUID(3, it.toLong()) }
            val attempts = mutableMapOf<UUID, Int>()
            var now = 0L
            val dispatcher = CivsSupplyDispatcher(tasks, work, { id, _ ->
                attempts[id] = (attempts[id] ?: 0) + 1
                if (now == 0L && id != ids.last()) null else ({ supplyFixture().copy(cityId = id) })
            }, { _, _ -> true }, Executor(Runnable::run), { now })
            try {
                ids.forEach { dispatcher.request(it) }
                dispatcher.pulse()
                dispatcher.plan(ids.last(), SUPPLY_COURIER)?.cargo?.amount shouldBe 64L
                ids.all { attempts[it] == 1 && dispatcher.failure(it) == null } shouldBe true
                now = CivsSupplyDispatcher.COALESCE_MILLIS - 1
                repeat(5) { dispatcher.request(ids.first()) }
                paper.performTicks(1)
                dispatcher.pulse()
                attempts.values.toSet() shouldBe setOf(1)
                now++
                paper.performTicks(1)
                dispatcher.pulse()
                ids.dropLast(1).all { attempts[it] == 2 } shouldBe true
                ids.all { dispatcher.plan(it, SUPPLY_COURIER) != null } shouldBe true
            } finally { dispatcher.close(); work.close(); tasks.close() }
        }
    }

    test("busy capture steps release all admission slots and retry only after the short cooldown") {
        MockBukkitTestRuntime.open().use { paper ->
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("SupplyBusyAdmission")))
            val work = BudgetedTaskQueue(tasks, maximumSteps = 64, nanoTime = { 0L })
            var tick = 0L
            var now = 0L
            var busy = true
            val ids = (1..49).map { UUID(2, it.toLong()) }
            val busyIds = ids.take(48).toSet()
            val attempts = mutableMapOf<UUID, Int>()
            work.drainAvailable { tick }
            val dispatcher = CivsSupplyDispatcher(tasks, work, { id, _ ->
                attempts[id] = (attempts[id] ?: 0) + 1
                val step: () -> CivSupplySnapshot? = {
                    if (busy && id in busyIds) throw CivsRejection("city-busy")
                    supplyFixture().copy(cityId = id)
                }
                step
            }, { _, _ -> true }, Executor(Runnable::run), { now })
            fun pulse() { tick++; paper.performTicks(1); dispatcher.pulse() }
            try {
                ids.forEach { dispatcher.request(it) }
                pulse()
                attempts.size shouldBe 48
                busyIds.all { dispatcher.failure(it) == "city-busy" } shouldBe true
                pulse()
                dispatcher.plan(ids.last(), SUPPLY_COURIER)?.cargo?.amount shouldBe 64L
                attempts[ids.last()] shouldBe 1
                now = 249; pulse()
                busyIds.all { attempts[it] == 1 && dispatcher.failure(it) == "city-busy" } shouldBe true
                busy = false
                now = 250; pulse()
                busyIds.all { attempts[it] == 2 && dispatcher.failure(it) == null } shouldBe true
                ids.all { dispatcher.plan(it, SUPPLY_COURIER) != null } shouldBe true
            } finally { dispatcher.close(); work.close(); tasks.close() }
        }
    }

    test("real worker receives detached data and a removed city's completed result cannot apply") {
        MockBukkitTestRuntime.open().use { paper ->
            val owner = Thread.currentThread()
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("SupplyThreads")))
            val work = BudgetedTaskQueue(tasks, nanoTime = { 0L })
            var tick = 0L
            work.drainAvailable { tick }
            val worker = BoundedAsyncExecutor("SupplyTest", 1, 48, false)
            val pending = ArrayDeque<Runnable>()
            val executor = Executor { pending += it }
            val key = Any()
            var validations = 0
            val capturedStock = mutableMapOf("IRON_INGOT" to 64L)
            val input = supplyFixture().let { it.copy(inputKey = key,
                stores = it.stores + (SUPPLY_WAREHOUSE to it.stores.getValue(SUPPLY_WAREHOUSE).copy(stock = capturedStock))) }
            val dispatcher = CivsSupplyDispatcher(tasks, work, { _, _ ->
                check(Thread.currentThread() === owner)
                val step: () -> CivSupplySnapshot? = { check(Thread.currentThread() === owner); input }
                step
            }, { snapshot, _ ->
                check(Thread.currentThread() === owner)
                (snapshot.inputKey === key) shouldBe true
                validations++; true
            }, executor, { 0L })
            fun runWorker() = worker.submit {
                check(Thread.currentThread() !== owner)
                pending.removeFirst().run()
            }.get(5, TimeUnit.SECONDS)
            try {
                dispatcher.request(SUPPLY_CITY); dispatcher.pulse()
                capturedStock["IRON_INGOT"] = 0
                runWorker()
                dispatcher.remove(SUPPLY_CITY)
                dispatcher.pulse()
                validations shouldBe 0
                dispatcher.plan(SUPPLY_CITY, SUPPLY_COURIER) shouldBe null
                capturedStock["IRON_INGOT"] = 64
                dispatcher.request(SUPPLY_CITY)
                tick++; paper.performTicks(1); dispatcher.pulse()
                capturedStock["IRON_INGOT"] = 0
                runWorker(); dispatcher.pulse()
                validations shouldBe 1
                dispatcher.plan(SUPPLY_CITY, SUPPLY_COURIER)?.cargo?.amount shouldBe 64L
            } finally {
                dispatcher.close(); work.close(); tasks.close()
                worker.closeAsync().get(5, TimeUnit.SECONDS)
            }
        }
    }

    test("reload clears accepted plans and fences old computation before the same city is requested again") {
        MockBukkitTestRuntime.open().use { paper ->
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("SupplyReload")))
            val work = BudgetedTaskQueue(tasks, nanoTime = { 0L })
            var tick = 0L
            var now = 0L
            var stock = 64L
            var validations = 0
            val pending = ArrayDeque<Runnable>()
            work.drainAvailable { tick }
            val dispatcher = CivsSupplyDispatcher(tasks, work, { _, _ ->
                val input = supplyFixture().let { it.copy(couriers = it.couriers.take(1),
                    stores = it.stores + (SUPPLY_WAREHOUSE to it.stores.getValue(SUPPLY_WAREHOUSE)
                        .copy(stock = mapOf("IRON_INGOT" to stock)))) }
                val step: () -> CivSupplySnapshot? = { input }
                step
            }, { _, _ -> validations++; true }, Executor { pending += it }, { now })
            fun pulse() { tick++; paper.performTicks(1); dispatcher.pulse() }
            try {
                dispatcher.request(SUPPLY_CITY); pulse()
                pending.removeFirst().run(); pulse()
                dispatcher.plan(SUPPLY_CITY, SUPPLY_COURIER)?.cargo?.amount shouldBe 64L
                validations shouldBe 1
                now = 250
                dispatcher.request(SUPPLY_CITY); pulse()
                pending.size shouldBe 1
                dispatcher.clear()
                dispatcher.cityIds() shouldBe emptySet()
                dispatcher.retained(SUPPLY_CITY) shouldBe emptyMap()
                stock = 7
                dispatcher.request(SUPPLY_CITY); pulse()
                dispatcher.cityIds() shouldBe setOf(SUPPLY_CITY)
                pending.size shouldBe 2
                pending.removeFirst().run(); pulse()
                validations shouldBe 1
                dispatcher.plan(SUPPLY_CITY, SUPPLY_COURIER) shouldBe null
                pending.removeFirst().run(); pulse()
                validations shouldBe 2
                dispatcher.plan(SUPPLY_CITY, SUPPLY_COURIER)?.cargo?.amount shouldBe 7L
            } finally { dispatcher.close(); work.close(); tasks.close() }
        }
    }

    test("executor overload backs off without an owner-thread fallback and retries when the deadline expires") {
        MockBukkitTestRuntime.open().use { paper ->
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("SupplyBackoff")))
            val work = BudgetedTaskQueue(tasks, maximumSteps = 1, nanoTime = { 0L })
            var tick = 0L
            var now = 0L
            var captures = 0
            var reject = true
            work.drainAvailable { tick }
            val executor = Executor { command ->
                if (reject) throw RejectedExecutionException("test saturation")
                command.run()
            }
            val dispatcher = CivsSupplyDispatcher(tasks, work, { _, _ ->
                captures++
                val step: () -> CivSupplySnapshot? = { supplyFixture() }
                step
            }, { _, _ -> true }, executor, { now })
            fun pulse() { tick++; paper.performTicks(1); dispatcher.pulse() }
            try {
                dispatcher.request(SUPPLY_CITY); pulse()
                captures shouldBe 1
                dispatcher.failure(SUPPLY_CITY) shouldBe "planner-busy"
                dispatcher.plan(SUPPLY_CITY, SUPPLY_COURIER) shouldBe null
                reject = false
                now = 4_999
                dispatcher.request(SUPPLY_CITY); pulse()
                captures shouldBe 1
                dispatcher.plan(SUPPLY_CITY, SUPPLY_COURIER) shouldBe null
                now = 5_000; pulse()
                captures shouldBe 2
                dispatcher.failure(SUPPLY_CITY) shouldBe null
                dispatcher.plan(SUPPLY_CITY, SUPPLY_COURIER)?.cargo?.amount shouldBe 64L
            } finally { dispatcher.close(); work.close(); tasks.close() }
        }
    }
})

class CivsUpkeepSupplyPriorityTest : FunSpec({
    val collectionTask = CivSupplyTask(SUPPLY_QUARRY, null, SUPPLY_WAREHOUSE, "COBBLESTONE", false)
    val logsTask = CivSupplyTask(SUPPLY_TAVERN, null, SUPPLY_WAREHOUSE, "OAK_LOG", false)
    val ages = mapOf(logsTask to 0L, collectionTask to 100L)

    test("unmet upkeep collects ordinary quarry surplus before older unrelated goods then delivers sixteen") {
        val input = upkeepCollectionFixture().copy(constructionTargets = mapOf(SUPPLY_WAREHOUSE to SUPPLY_TAVERN))
        val allocated = allocateCivSupplies(input, ages, now = 200)
        val collection = allocated.plans.values.single()
        collection.cargo.material shouldBe "COBBLESTONE"
        collection.cargo.amount shouldBe 64L
        collection.cargo.sourceBuildingId shouldBe SUPPLY_QUARRY
        collection.destinationBuildingId shouldBe SUPPLY_WAREHOUSE
        collection.cargo.directInput shouldBe false
        allocated.served shouldBe setOf(collectionTask)
        val unloaded = input.copy(stores = input.stores + mapOf(
            SUPPLY_QUARRY to input.stores.getValue(SUPPLY_QUARRY).copy(stock = mapOf("COBBLESTONE" to 67L)),
            SUPPLY_WAREHOUSE to input.stores.getValue(SUPPLY_WAREHOUSE).copy(stock = mapOf("COBBLESTONE" to 64L))),
            couriers = input.couriers.map { it.copy(cycle = it.cycle + 1) })
        val delivery = allocateCivSupplies(unloaded, ages, now = 300).plans.values.single()
        delivery.cargo.sourceBuildingId shouldBe SUPPLY_WAREHOUSE
        delivery.destinationBuildingId shouldBe SUPPLY_TARGET
        delivery.cargo.amount shouldBe 16L
        delivery.cargo.directInput shouldBe false
        input.stores.getValue(SUPPLY_QUARRY).stock shouldBe mapOf("COBBLESTONE" to 131L)
    }

    test("warehouse stock hut-bound transit and assigned warehouse incoming remove collection promotion") {
        val input = upkeepCollectionFixture()
        val two = input.copy(couriers = input.couriers + input.couriers.single().copy(workerId = SUPPLY_SECOND))
        val plans = allocateCivSupplies(two, ages, now = 200).plans
        plans.getValue(SUPPLY_COURIER).cargo.material shouldBe "COBBLESTONE"
        plans.getValue(SUPPLY_SECOND).cargo.material shouldBe "OAK_LOG"
        val supplied = input.copy(requests = input.requests.map { it.copy(inTransit = 16) })
        allocateCivSupplies(supplied, ages, now = 200).plans.values.single().cargo.material shouldBe "OAK_LOG"
        val stocked = two.copy(stores = two.stores + (SUPPLY_WAREHOUSE to
            two.stores.getValue(SUPPLY_WAREHOUSE).copy(stock = mapOf("COBBLESTONE" to 16L))))
        val stockedPlans = allocateCivSupplies(stocked, ages, now = 200).plans
        stockedPlans.getValue(SUPPLY_COURIER).cargo.sourceBuildingId shouldBe SUPPLY_WAREHOUSE
        stockedPlans.getValue(SUPPLY_COURIER).cargo.amount shouldBe 16L
        stockedPlans.getValue(SUPPLY_SECOND).cargo.material shouldBe "OAK_LOG"
        val picked = plans.getValue(SUPPLY_COURIER).let { it.copy(carrying = true,
            cargo = it.cargo.copy(inventoryBacked = true)) }
        val carrying = input.copy(couriers = two.couriers.filterNot { it.workerId == SUPPLY_COURIER },
            retained = mapOf(SUPPLY_COURIER to picked), stores = input.stores + (SUPPLY_QUARRY to
                input.stores.getValue(SUPPLY_QUARRY).copy(stock = mapOf("COBBLESTONE" to 67L))))
        val carryingPlans = allocateCivSupplies(carrying, ages, now = 200).plans
        carryingPlans.getValue(SUPPLY_COURIER) shouldBe picked
        carryingPlans.getValue(SUPPLY_SECOND).cargo.material shouldBe "OAK_LOG"
    }

    for (condition in listOf("source reserve", "full hut", "distant hut", "active construction", "ordinary input"))
    test("upkeep collection is not promoted for $condition") {
        val original = upkeepCollectionFixture()
        val hut = original.stores.getValue(SUPPLY_TARGET)
        val input = when (condition) {
            "source reserve" -> original.copy(stores = original.stores + (SUPPLY_QUARRY to
                original.stores.getValue(SUPPLY_QUARRY).copy(stock = mapOf("COBBLESTONE" to 32L))))
            "full hut" -> original.copy(stores = original.stores + (hut.id to hut.copy(capacity = CivSupplyCapacity(0, emptyMap()))))
            "distant hut" -> original.copy(stores = original.stores + (hut.id to hut.copy(control =
                original.stores.getValue(SUPPLY_WAREHOUSE).control.copy(x = 0))))
            "active construction" -> original.copy(constructionId = UUID(0, 701))
            else -> original.copy(stores = original.stores + (hut.id to hut.copy(type = BuildingType.FORESTER)))
        }
        allocateCivSupplies(input, ages, now = 200).plans.values.single().cargo.material shouldBe "OAK_LOG"
    }

    test("upkeep priority preserves the producer reserve and native warehouse and hut capacity") {
        val input = upkeepCollectionFixture()
        val quarry = input.stores.getValue(SUPPLY_QUARRY)
        val warehouse = input.stores.getValue(SUPPLY_WAREHOUSE)
        val hut = input.stores.getValue(SUPPLY_TARGET)
        val short = input.copy(stores = input.stores + (quarry.id to quarry.copy(stock = mapOf("COBBLESTONE" to 35L))))
        allocateCivSupplies(short, ages, now = 200).plans.values.single().cargo.amount shouldBe 3L
        val partialWarehouse = input.copy(stores = input.stores + (warehouse.id to warehouse.copy(
            capacity = CivSupplyCapacity(0, mapOf("COBBLESTONE" to 7L)))))
        allocateCivSupplies(partialWarehouse, ages, now = 200).plans.values.single().cargo.amount shouldBe 7L
        val partialHut = input.copy(stores = input.stores + mapOf(warehouse.id to warehouse.copy(stock = mapOf("COBBLESTONE" to 64L)),
            hut.id to hut.copy(capacity = CivSupplyCapacity(0, mapOf("COBBLESTONE" to 4L)))))
        allocateCivSupplies(partialHut, ages, now = 200).plans.values.single().let {
            it.cargo.sourceBuildingId shouldBe warehouse.id
            it.destinationBuildingId shouldBe hut.id
            it.cargo.amount shouldBe 4L
        }
    }

    test("upkeep collection shares ordinary delivery priority and keeps its existing waiting age") {
        val original = upkeepCollectionFixture()
        val input = original.copy(stores = original.stores + (SUPPLY_WAREHOUSE to original.stores.getValue(SUPPLY_WAREHOUSE)
            .copy(stock = mapOf("BREAD" to 4L))), requests = original.requests + CivSupplyRequest(SUPPLY_TAVERN, "BREAD", 4, 0),
            couriers = original.couriers.map { it.copy(bagRoom = it.bagRoom + ("BREAD" to 64L)) },
            stackSizes = original.stackSizes + ("BREAD" to 64))
        val olderMeal = CivSupplyTask(null, null, SUPPLY_TAVERN, "BREAD", false)
        allocateCivSupplies(input, ages + (olderMeal to 0L), now = 200).plans.values.single().cargo.material shouldBe "BREAD"
    }

    test("a carried log shipment stays exact while the next free courier collects upkeep cobblestone") {
        val input = upkeepCollectionFixture()
        val courier = input.couriers.single()
        val source = input.stores.getValue(SUPPLY_TAVERN)
        val warehouse = input.stores.getValue(SUPPLY_WAREHOUSE)
        val cargo = CivCargo(CivsLogistics.shipmentId(input.cityId, courier.workerId, courier.cycle, source.id, warehouse.id, "OAK_LOG"),
            warehouse.id, source.id, warehouse.id, source.entrance, "OAK_LOG", 64, inventoryBacked = true)
        val carried = CivCourierPlan(cargo, warehouse.id, warehouse.entrance, true)
        val carrying = input.copy(couriers = listOf(courier.copy(workerId = SUPPLY_SECOND)),
            retained = mapOf(courier.workerId to carried), stores = input.stores + (source.id to source.copy(stock = mapOf("OAK_LOG" to 64L))))
        val result = allocateCivSupplies(carrying, ages, now = 200).plans
        result.getValue(courier.workerId) shouldBe carried
        result.getValue(SUPPLY_SECOND).cargo.material shouldBe "COBBLESTONE"
        result.getValue(SUPPLY_SECOND).cargo.amount shouldBe 64L
    }
})

class CivsReadyWorkToolPriorityTest : FunSpec({
    test("an older demanded ready tool gets the next free courier after unchanged carried cargo") {
        val input = readyToolPriorityFixture()
        val courier = input.couriers.single()
        val warehouse = input.stores.getValue(courier.warehouseId)
        val builder = input.stores.getValue(SUPPLY_TARGET)
        val toolCollection = CivSupplyTask(SUPPLY_BLACKSMITH, null, warehouse.id, "IRON_PICKAXE", false)
        val construction = CivSupplyTask(null, null, builder.id, "COBBLESTONE", true)
        val ages = mapOf(toolCollection to 0L, construction to 100L)
        val cargo = CivCargo(CivsLogistics.shipmentId(input.cityId, courier.workerId, courier.cycle,
            warehouse.id, builder.id, "COBBLESTONE"), warehouse.id, warehouse.id, builder.id,
            warehouse.entrance, "COBBLESTONE", 2, inventoryBacked = true)
        val carried = CivCourierPlan(cargo, builder.id, builder.entrance, true)
        val carrying = input.copy(couriers = emptyList(), retained = mapOf(courier.workerId to carried),
            stores = input.stores + (warehouse.id to warehouse.copy(stock = warehouse.stock - "COBBLESTONE")),
            requests = input.requests.map { if (it.construction) it.copy(inTransit = 2) else it })
        val busy = allocateCivSupplies(carrying, ages, now = 200)
        busy.plans shouldBe mapOf(courier.workerId to carried)
        (toolCollection in busy.seen) shouldBe true

        // The old receipt has unloaded; another fresh construction request must not reset the tool's age.
        val free = input.copy(couriers = listOf(courier.copy(cycle = courier.cycle + 1)))
        val next = allocateCivSupplies(free, ages.filterKeys { it in busy.seen }, now = 300)
        next.crafts.values.single().let { job ->
            job.material shouldBe "IRON_PICKAXE"
            job.inputs shouldBe mapOf("IRON_INGOT" to 3L, "STICK" to 2L)
        }
        val selected = next.plans.getValue(courier.workerId)
        selected.cargo.material shouldBe "IRON_PICKAXE"
        selected.cargo.amount shouldBe 1L
        selected.cargo.sourceBuildingId shouldBe SUPPLY_BLACKSMITH
        selected.destinationBuildingId shouldBe warehouse.id
        next.served shouldBe setOf(toolCollection)
        input.stores.getValue(SUPPLY_BLACKSMITH).stock shouldBe mapOf("IRON_PICKAXE" to 1L)
        input.retained shouldBe emptyMap()
    }

    for ((type, tool) in listOf(BuildingType.QUARRY to "IRON_PICKAXE", BuildingType.FORESTER to "IRON_AXE",
        BuildingType.FARM to "IRON_HOE")) for (collection in listOf(true, false))
    test("an absent $type tool precedes even older construction on ${if (collection) "collection" else "delivery"}") {
        val original = readyToolPriorityFixture()
        val quarry = original.stores.getValue(SUPPLY_QUARRY).copy(type = type, desiredStock = mapOf(tool to 2L))
        val smith = original.stores.getValue(SUPPLY_BLACKSMITH).copy(stock = if (collection) mapOf(tool to 1L) else emptyMap())
        val warehouse = original.stores.getValue(SUPPLY_WAREHOUSE).let {
            it.copy(stock = it.stock + if (collection) emptyMap() else mapOf(tool to 1L)) }
        val input = original.copy(stores = original.stores + mapOf(quarry.id to quarry, smith.id to smith, warehouse.id to warehouse),
            requests = original.requests.filterNot { it.material == "IRON_PICKAXE" } + CivSupplyRequest(quarry.id, tool, 2, 0),
            craftWorkers = emptyList(), stackSizes = original.stackSizes + (tool to 1),
            couriers = original.couriers.map { it.copy(bagRoom = it.bagRoom + (tool to 1L)) })
        val source = if (collection) SUPPLY_BLACKSMITH else null
        val target = if (collection) SUPPLY_WAREHOUSE else SUPPLY_QUARRY
        val ages = mapOf(CivSupplyTask(null, null, SUPPLY_TARGET, "COBBLESTONE", true) to 0L,
            CivSupplyTask(source, null, target, tool, false) to 100L)
        allocateCivSupplies(input, ages, now = 200).plans.values.single().let {
            it.cargo.material shouldBe tool
            it.cargo.amount shouldBe 1L
            it.cargo.sourceBuildingId shouldBe if (collection) SUPPLY_BLACKSMITH else SUPPLY_WAREHOUSE
            it.destinationBuildingId shouldBe target
        }
    }

    for (collection in listOf(true, false))
    test("a nonempty worksite tool buffer retains construction priority on ${if (collection) "collection" else "delivery"}") {
        val original = readyToolPriorityFixture()
        val quarry = original.stores.getValue(SUPPLY_QUARRY).copy(stock = mapOf("IRON_PICKAXE" to 1L))
        val smith = original.stores.getValue(SUPPLY_BLACKSMITH).let { if (collection) it else it.copy(stock = emptyMap()) }
        val warehouse = original.stores.getValue(SUPPLY_WAREHOUSE).let {
            if (collection) it else it.copy(stock = it.stock + ("IRON_PICKAXE" to 1L)) }
        val input = original.copy(stores = original.stores + mapOf(quarry.id to quarry, smith.id to smith, warehouse.id to warehouse),
            requests = original.requests.map { if (it.material == "IRON_PICKAXE") it.copy(needed = 1) else it },
            craftWorkers = emptyList())
        val ages = mapOf(CivSupplyTask(if (collection) SUPPLY_BLACKSMITH else null, null,
            if (collection) SUPPLY_WAREHOUSE else SUPPLY_QUARRY, "IRON_PICKAXE", false) to 0L,
            CivSupplyTask(null, null, SUPPLY_TARGET, "COBBLESTONE", true) to 100L)
        allocateCivSupplies(input, ages, now = 200).plans.values.single().cargo.material shouldBe "COBBLESTONE"
    }

    for (material in listOf("OAK_LOG", "BREAD", "IRON_PICKAXE"))
    test("older ordinary $material output without an unmet tool request keeps construction priority") {
        val original = readyToolPriorityFixture()
        val source = original.stores.getValue(SUPPLY_BLACKSMITH).copy(stock = mapOf(material to 1L),
            outputMaterial = material)
        val input = original.copy(stores = original.stores + (source.id to source), craftWorkers = emptyList(),
            requests = original.requests.filterNot { it.material == "IRON_PICKAXE" },
            stackSizes = original.stackSizes + (material to if (material == "IRON_PICKAXE") 1 else 64),
            couriers = original.couriers.map { it.copy(bagRoom = it.bagRoom + (material to 64L)) })
        val ages = mapOf(CivSupplyTask(source.id, null, SUPPLY_WAREHOUSE, material, false) to 0L,
            CivSupplyTask(null, null, SUPPLY_TARGET, "COBBLESTONE", true) to 100L)
        allocateCivSupplies(input, ages, now = 200).plans.values.single().cargo.material shouldBe "COBBLESTONE"
    }

    test("a tool reserved by its source or already supplied in transit is not promoted for export") {
        val original = readyToolPriorityFixture()
        val source = original.stores.getValue(SUPPLY_BLACKSMITH)
        val reserved = original.copy(stores = original.stores + (source.id to source.copy(desiredStock = mapOf("IRON_PICKAXE" to 1L))))
        val inTransit = original.copy(requests = original.requests.map {
            if (it.material == "IRON_PICKAXE") it.copy(inTransit = it.needed) else it })
        val ages = mapOf(CivSupplyTask(source.id, null, SUPPLY_WAREHOUSE, "IRON_PICKAXE", false) to 0L,
            CivSupplyTask(null, null, SUPPLY_TARGET, "COBBLESTONE", true) to 100L)
        for (input in listOf(reserved, inTransit))
            allocateCivSupplies(input, ages, now = 200).plans.values.single().cargo.material shouldBe "COBBLESTONE"
    }
})

class CivsBuilderBufferRecoveryTest : FunSpec({
    test("a full construction buffer exports one whole surplus stack before admitting its missing gate") {
        val input = builderBufferRecoveryFixture()
        val hut = input.stores.getValue(SUPPLY_TARGET)
        val warehouse = input.stores.getValue(SUPPLY_WAREHOUSE)
        val plan = allocateCivSupplies(input).plans.values.single()
        plan.cargo.sourceBuildingId shouldBe hut.id
        plan.cargo.material shouldBe "DIRT"
        plan.cargo.amount shouldBe 64L
        plan.destinationBuildingId shouldBe warehouse.id
        plan.cargo.redistribution shouldBe false
        plan.cargo.sourceWorkerId shouldBe null
        hut.stock shouldBe mapOf("DIRT" to 64L, "COBBLESTONE" to 128L)
        hut.desiredStock shouldBe mapOf("COBBLESTONE" to 128L)

        // Capture after the ordinary pickup/unload: the same items now leave one hut slot free.
        val reopened = input.copy(stores = input.stores + mapOf(hut.id to hut.copy(stock = hut.stock - "DIRT",
            capacity = CivSupplyCapacity(1, emptyMap())), warehouse.id to warehouse.copy(stock = warehouse.stock + ("DIRT" to 64L))),
            couriers = input.couriers.map { it.copy(cycle = it.cycle + 1) })
        for (material in listOf("DIRT", "COBBLESTONE", "DARK_OAK_FENCE_GATE", "BREAD"))
            reopened.stores.values.sumOf { it.stock[material] ?: 0L } shouldBe input.stores.values.sumOf { it.stock[material] ?: 0L }
        allocateCivSupplies(reopened).plans.values.single().let {
            it.cargo.sourceBuildingId shouldBe warehouse.id
            it.cargo.material shouldBe "DARK_OAK_FENCE_GATE"
            it.cargo.amount shouldBe 6L
            it.destinationBuildingId shouldBe hut.id
        }
    }

    for (condition in listOf("not-full", "inputs-fit", "no-construction", "already-in-transit", "not-hut", "virtual", "no-order"))
    test("service storage is not drained when $condition") {
        val original = builderBufferRecoveryFixture()
        val hut = original.stores.getValue(SUPPLY_TARGET)
        val input = when (condition) {
            "not-full" -> original.copy(stores = original.stores + (hut.id to hut.copy(capacity = CivSupplyCapacity(1, emptyMap()))))
            "inputs-fit" -> original.copy(stores = original.stores + (hut.id to hut.copy(capacity = CivSupplyCapacity(0,
                mapOf("DARK_OAK_FENCE_GATE" to 6L, "STONE_BRICKS" to 6L)))))
            "no-construction" -> original.copy(requests = original.requests.filterNot { it.construction })
            "already-in-transit" -> original.copy(requests = original.requests.map { if (it.construction) it.copy(inTransit = it.needed) else it })
            "not-hut" -> original.copy(stores = original.stores + (hut.id to hut.copy(type = BuildingType.TOWN_HALL)))
            "virtual" -> original.copy(stores = original.stores + (hut.id to hut.copy(capacity = CivSupplyCapacity(0, emptyMap(), 0))))
            else -> original.copy(constructionId = null)
        }
        allocateCivSupplies(input).plans.values.none { it.cargo.sourceBuildingId == hut.id } shouldBe true
    }

    for (condition in listOf("all-reserved", "partial-surplus", "short-bag", "full-depot", "partial-depot"))
    test("buffer recovery waits intact when $condition cannot free a complete source slot") {
        val original = builderBufferRecoveryFixture()
        val hut = original.stores.getValue(SUPPLY_TARGET)
        val warehouse = original.stores.getValue(SUPPLY_WAREHOUSE)
        val input = when (condition) {
            "all-reserved" -> original.copy(stores = original.stores + (hut.id to hut.copy(desiredStock = hut.stock)))
            "partial-surplus" -> original.copy(stores = original.stores + (hut.id to hut.copy(
                desiredStock = hut.desiredStock + ("DIRT" to 1L))))
            "short-bag" -> original.copy(couriers = original.couriers.map { it.copy(bagRoom = it.bagRoom + ("DIRT" to 63L)) })
            "full-depot" -> original.copy(stores = original.stores + (warehouse.id to warehouse.copy(capacity = CivSupplyCapacity(0, emptyMap()))))
            else -> original.copy(stores = original.stores + (warehouse.id to warehouse.copy(capacity = CivSupplyCapacity(0, mapOf("DIRT" to 63L)))))
        }
        allocateCivSupplies(input).plans.values.none { it.cargo.sourceBuildingId == hut.id } shouldBe true
        input.stores.getValue(hut.id).stock shouldBe hut.stock
    }

    test("all of a short plain material may leave while other construction reserves remain") {
        val original = builderBufferRecoveryFixture()
        val hut = original.stores.getValue(SUPPLY_TARGET).copy(stock = mapOf("DIRT" to 31L, "COBBLESTONE" to 128L))
        val input = original.copy(stores = original.stores + (hut.id to hut))
        allocateCivSupplies(input).plans.values.single().let {
            it.cargo.sourceBuildingId shouldBe hut.id
            it.cargo.material shouldBe "DIRT"
            it.cargo.amount shouldBe 31L
        }
    }

    test("one full hut admits only one recovery while another courier can continue normal work") {
        val original = builderBufferRecoveryFixture()
        val hut = original.stores.getValue(SUPPLY_TARGET).copy(stock = mapOf("DIRT" to 128L, "COBBLESTONE" to 128L))
        val input = original.copy(stores = original.stores + (hut.id to hut), couriers = original.couriers +
            original.couriers.single().copy(workerId = SUPPLY_SECOND))
        val plans = allocateCivSupplies(input).plans.values
        plans.filter { it.cargo.sourceBuildingId == hut.id }.single().cargo.amount shouldBe 64L
        plans.single { it.cargo.sourceBuildingId != hut.id }.cargo.material shouldBe "BREAD"
    }
})

class CivsBuilderBufferReservePlanningTest : FunSpec({
    for (bill in listOf("remaining", "awaiting", "unknown"))
    test("captured hut reserve uses $bill bill without adding ordinary construction requests") {
        MockBukkitTestRuntime.open().use {
            val base = settlementPlanCity()
            val hut = base.buildings.first().copy(id = SUPPLY_TARGET, type = BuildingType.BUILDER_HUT, level = 1,
                anchor = CivPosition(10, 64, 0), control = CivPosition(10, 64, 0), entrance = CivPosition(10, 65, -2),
                bounds = CivBox(CivPosition(8, 64, -2), CivPosition(12, 68, 2)))
            val warehouse = hut.copy(id = SUPPLY_WAREHOUSE, type = BuildingType.WAREHOUSE,
                anchor = CivPosition(20, 64, 0), control = CivPosition(20, 64, 0), entrance = CivPosition(20, 65, -2),
                bounds = CivBox(CivPosition(18, 64, -2), CivPosition(22, 68, 2)))
            val target = hut.copy(id = UUID(0, 710), type = BuildingType.HOUSE, phase = BuildingPhase.CONSTRUCTING,
                anchor = CivPosition(30, 64, 0), control = CivPosition(30, 64, 0), entrance = CivPosition(30, 65, -2),
                bounds = CivBox(CivPosition(28, 64, -2), CivPosition(32, 68, 2)))
            val remaining = mapOf("DIRT" to 64L, "COBBLESTONE" to 64L, "DARK_OAK_FENCE_GATE" to 6L, "WATER_BUCKET" to 1L)
            val awaiting = if (bill == "awaiting") mapOf("DIRT" to 32L) else null
            val order = CivConstruction(UUID(0, 711), target.id, 1, 2, 0, ConstructionPhase.WAITING_MATERIALS, Stock(),
                plannedBuilding = target, batches = CivConstructionBatches(2, 16),
                materials = remaining.takeIf { bill == "remaining" }, payment = CivConstructionPayment(awaiting = awaiting))
            val builder = CivWorker(UUID(0, 712), "Builder", hut.id, items = List(CivsEquipment.SLOTS) {
                if (it == CivsEquipment.BAG) CivResidentItem("DIRT", 16) else null })
            // Sparse/unknown historical bill cases intentionally exercise this pure capture guard before snapshot validation.
            val city = base.copy(buildings = base.buildings + listOf(hut, warehouse, target), workers = listOf(builder),
                inventory = CivInventory(CivStorageMode.PHYSICAL), construction = order)
            val stock = mapOf("DIRT" to 64L, "COBBLESTONE" to 64L)
            fun captured(building: CivBuilding, items: Map<String, Long>) = CivSupplyCapturedStore(items,
                CivSupplyCapacity(if (building.id == hut.id) 0 else 191, emptyMap()),
                CivSupplyStorageKey(city.id, city.worldId, city.owner, CivStorageMode.PHYSICAL, building.id,
                    building.type, building.phase, building.level, building.bounds, building.control,
                    mapOf(requireNotNull(building.control) to "BARREL"), emptyMap(), 0))
            val capture = mockk<CivsSupplyCapture>()
            every { capture.step() } returns true
            every { capture.result } returns CivSupplyCaptureResult(city.id,
                mapOf(hut.id to captured(hut, stock), warehouse.id to captured(warehouse, emptyMap())))
            val planning = CivsSupplyPlanning(city, capture, emptyMap(), { null }, { false })
            var result: CivSupplySnapshot? = null
            repeat(4) { if (result == null) result = planning.step() }
            val snapshot = requireNotNull(result)
            snapshot.stores.getValue(hut.id).desiredStock shouldBe when (bill) {
                "remaining" -> mapOf("DIRT" to 48L, "COBBLESTONE" to 64L, "DARK_OAK_FENCE_GATE" to 6L)
                "awaiting" -> mapOf("DIRT" to 16L)
                else -> stock
            }
            snapshot.requests.none { it.buildingId == hut.id && !it.construction } shouldBe true
        }
    }
})

private val SUPPLY_CITY = UUID(0, 1)
private val SUPPLY_WAREHOUSE = UUID(0, 10)
private val SUPPLY_TARGET = UUID(0, 20)
private val SUPPLY_QUARRY = UUID(0, 30)
private val SUPPLY_TAVERN = UUID(0, 40)
private val SUPPLY_BLACKSMITH = UUID(0, 50)
private val SUPPLY_COURIER = UUID(0, 100)
private val SUPPLY_SECOND = UUID(0, 101)

private fun builderBufferRecoveryFixture(): CivSupplySnapshot {
    val original = constructionCollectionFixture()
    val warehouse = original.stores.getValue(SUPPLY_WAREHOUSE).copy(
        stock = mapOf("DARK_OAK_FENCE_GATE" to 6L, "BREAD" to 4L), capacity = CivSupplyCapacity(191, emptyMap()))
    val hut = original.stores.getValue(SUPPLY_TARGET).copy(stock = mapOf("DIRT" to 64L, "COBBLESTONE" to 128L),
        // Captured shared current-order reserve; the other full slots may hold custom items, never plain surplus.
        desiredStock = mapOf("COBBLESTONE" to 128L), capacity = CivSupplyCapacity(0, emptyMap()))
    return original.copy(stores = mapOf(warehouse.id to warehouse, hut.id to hut,
        SUPPLY_TAVERN to original.stores.getValue(SUPPLY_TAVERN)),
        requests = listOf(CivSupplyRequest(hut.id, "DARK_OAK_FENCE_GATE", 6, 0, true),
            CivSupplyRequest(hut.id, "STONE_BRICKS", 6, 0, true), CivSupplyRequest(SUPPLY_TAVERN, "BREAD", 4, 0)),
        couriers = original.couriers.map { it.copy(bagRoom = mapOf("DIRT" to 64L, "COBBLESTONE" to 64L,
            "DARK_OAK_FENCE_GATE" to 64L, "STONE_BRICKS" to 64L, "BREAD" to 64L)) },
        stackSizes = mapOf("DIRT" to 64, "COBBLESTONE" to 64, "DARK_OAK_FENCE_GATE" to 64, "STONE_BRICKS" to 64, "BREAD" to 64),
        constructionId = UUID(0, 700))
}

private fun readyToolPriorityFixture(): CivSupplySnapshot {
    val original = constructionCollectionFixture()
    val warehouse = original.stores.getValue(SUPPLY_WAREHOUSE).copy(stock = mapOf("COBBLESTONE" to 2L, "BREAD" to 4L),
        capacity = CivSupplyCapacity(190, emptyMap()))
    val quarry = original.stores.getValue(SUPPLY_QUARRY).copy(stock = emptyMap(), desiredStock = mapOf("IRON_PICKAXE" to 2L),
        capacity = CivSupplyCapacity(4, emptyMap(), outputEmptySlots = 1))
    val smith = CivSupplyStore(SUPPLY_BLACKSMITH, CivPosition(-1860, 64, -2735), CivPosition(-1860, 65, -2735),
        mapOf("IRON_PICKAXE" to 1L), emptyMap(), "IRON_SHOVEL", CivSupplyCapacity(24, emptyMap(), outputEmptySlots = 20),
        BuildingType.BLACKSMITH)
    return original.copy(stores = original.stores + mapOf(warehouse.id to warehouse, quarry.id to quarry, smith.id to smith),
        requests = original.requests + CivSupplyRequest(quarry.id, "IRON_PICKAXE", 2, 0),
        couriers = original.couriers.map { it.copy(bagRoom = it.bagRoom + ("IRON_PICKAXE" to 1L)) },
        stackSizes = original.stackSizes + ("IRON_PICKAXE" to 1),
        craftWorkers = listOf(CivCraftWorker(UUID(0, 200), smith.id, 0, 1,
            mapOf("IRON_INGOT" to 1L, "STICK" to 2L), false, BuildingType.BLACKSMITH)))
}

private fun constructionCollectionFixture(): CivSupplySnapshot {
    val warehouse = CivSupplyStore(SUPPLY_WAREHOUSE, CivPosition(-1896, 64, -2774), CivPosition(-1905, 65, -2775),
        mapOf("BREAD" to 4L), emptyMap(), null, CivSupplyCapacity(314, emptyMap()), BuildingType.WAREHOUSE)
    val builder = CivSupplyStore(SUPPLY_TARGET, CivPosition(-1896, 64, -2754), CivPosition(-1900, 65, -2753),
        emptyMap(), emptyMap(), null, CivSupplyCapacity(27, emptyMap()), BuildingType.BUILDER_HUT)
    val quarry = CivSupplyStore(SUPPLY_QUARRY, CivPosition(-1844, 71, -2696), CivPosition(-1844, 71, -2689),
        mapOf("COBBLESTONE" to 1472L), mapOf("COBBLESTONE" to 32L), "COBBLESTONE",
        CivSupplyCapacity(0, emptyMap()), BuildingType.QUARRY)
    val tavern = CivSupplyStore(SUPPLY_TAVERN, CivPosition(-1850, 63, -2763), CivPosition(-1848, 63, -2773),
        emptyMap(), mapOf("BREAD" to 4L), null, CivSupplyCapacity(27, emptyMap()), BuildingType.TAVERN)
    return CivSupplySnapshot(SUPPLY_CITY, Unit, listOf(warehouse, builder, quarry, tavern).associateBy { it.id },
        listOf(CivSupplyRequest(builder.id, "COBBLESTONE", 2, 0, construction = true),
            CivSupplyRequest(tavern.id, "BREAD", 4, 0)),
        listOf(CivSupplyCourier(SUPPLY_COURIER, warehouse.id, 0, warehouse.control,
            mapOf("COBBLESTONE" to 64L, "BREAD" to 64L))),
        emptyList(), emptyMap(), mapOf("COBBLESTONE" to 64, "BREAD" to 64),
        constructionTargets = mapOf(warehouse.id to builder.id), maximumTransferDistance = 256)
}

private fun upkeepCollectionFixture(): CivSupplySnapshot {
    val original = constructionCollectionFixture()
    val warehouse = original.stores.getValue(SUPPLY_WAREHOUSE).copy(stock = emptyMap(), capacity = CivSupplyCapacity(16, emptyMap()))
    val quarry = original.stores.getValue(SUPPLY_QUARRY).copy(stock = mapOf("COBBLESTONE" to 131L),
        capacity = CivSupplyCapacity(16, emptyMap(), outputEmptySlots = 14))
    val logs = original.stores.getValue(SUPPLY_TAVERN).copy(type = BuildingType.FORESTER, stock = mapOf("OAK_LOG" to 128L),
        desiredStock = emptyMap(), outputMaterial = "OAK_LOG", capacity = CivSupplyCapacity(16, emptyMap(), outputEmptySlots = 14))
    return original.copy(stores = original.stores + mapOf(warehouse.id to warehouse, quarry.id to quarry, logs.id to logs),
        requests = listOf(CivSupplyRequest(SUPPLY_TARGET, "COBBLESTONE", 16, 0)),
        couriers = original.couriers.map { it.copy(bagRoom = mapOf("COBBLESTONE" to 64L, "OAK_LOG" to 64L)) },
        stackSizes = mapOf("COBBLESTONE" to 64, "OAK_LOG" to 64))
}

private fun supplyFixture(): CivSupplySnapshot {
    val warehouse = CivSupplyStore(SUPPLY_WAREHOUSE, CivPosition(0, 64, 0), CivPosition(0, 64, 0),
        mapOf("IRON_INGOT" to 128L, "STICK" to 128L), emptyMap(), null, CivSupplyCapacity(4, emptyMap()))
    val target = CivSupplyStore(SUPPLY_TARGET, CivPosition(5, 64, 0), CivPosition(5, 64, 0),
        emptyMap(), emptyMap(), null, CivSupplyCapacity(4, emptyMap()))
    return CivSupplySnapshot(SUPPLY_CITY, Unit, mapOf(warehouse.id to warehouse, target.id to target),
        listOf(CivSupplyRequest(target.id, "IRON_INGOT", 64, 0)), listOf(SUPPLY_COURIER, SUPPLY_SECOND).map {
            CivSupplyCourier(it, warehouse.id, 0, warehouse.control, mapOf("IRON_INGOT" to 64L, "STICK" to 64L)) },
        emptyList(), emptyMap(), mapOf("IRON_INGOT" to 64, "STICK" to 64))
}
