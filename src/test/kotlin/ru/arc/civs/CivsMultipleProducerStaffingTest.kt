package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import java.util.concurrent.Executor

class CivsMultipleProducerStaffingTest : FunSpec({
    test("twenty four adults staff each resource building and depot before extra slots while children keep their belongings") {
        val base = staffingCity()
        val home = base.buildings.first { it.type == BuildingType.HOUSE }
        val adults = (0 until 24).map { index -> staffingWorker(index).copy(assignment = null, nextDeliveryAt = 0,
            homeId = home.id.takeIf { index < 2 }) }
        val children = (0 until 4).map { index -> CivWorker(UUID(139, 300 + index.toLong()), "Child $index", null,
            sex = CivSex.MALE, homeId = home.id, parentIds = setOf(adults[0].id, adults[1].id), childMinutes = 0, hunger = 20) }
        val before = CivsRules.validate(base.copy(workers = adults + children))
        var current = before
        repeat(24) { current = CivsRules.autoAssign(current, current.owner, 1_000) }
        val jobs = current.buildings.filter { it.type in staffingEssentialTypes }
        jobs.size shouldBe 9
        jobs.all { job -> current.workers.any { it.assignment == job.id } } shouldBe true
        current.workers.filter(CivsResidents::isChild) shouldBe children
        current.workers.filterNot(CivsResidents::isChild).forEach { worker ->
            val original = adults.single { it.id == worker.id }
            worker.copy(assignment = original.assignment, nextDeliveryAt = original.nextDeliveryAt) shouldBe original
        }
        current.stock shouldBe before.stock
        current.inventory shouldBe before.inventory
        current.construction shouldBe null
    }

    test("a staffed physical village does not request automatic assignment for manual vacancies") {
        val staffed = staffedVillage()

        staffed.workers.count { it.assignment == null } shouldBe 8
        CivsRules.needsAutoAssignment(staffed) shouldBe false
        CivsRules.autoAssign(staffed, staffed.owner, 2_000) shouldBe staffed

        val idle = staffed.workers.first { it.assignment == null }
        val forge = staffed.buildings.single { it.type == BuildingType.BLACKSMITH }
        CivsRules.assign(staffed, staffed.owner, idle.id, forge.id, 2_000)
            .workers.first { it.id == idle.id }.assignment shouldBe forge.id
    }

    test("an automatic vacancy waits for an adult who can be reassigned safely") {
        val worker = staffingWorker(0)
        val city = staffingCity().copy(workers = listOf(worker))

        CivsRules.needsAutoAssignment(city) { false } shouldBe false
        CivsRules.autoAssign(city, city.owner, 1_000) { false } shouldBe city
        CivsRules.needsAutoAssignment(city) { it == worker.id } shouldBe true
        CivsRules.autoAssign(city, city.owner, 1_000) { it == worker.id }.workers.single().assignment shouldBe
            city.buildings.first { it.type == BuildingType.BUILDER_HUT }.id
    }

    test("a personal settlement fills a first assignment without waiting for Auto reassignment") {
        val worker = staffingWorker(0)
        val city = staffingCity().copy(workers = listOf(worker), autonomy = null)
        val hut = city.buildings.first { it.type == BuildingType.BUILDER_HUT }

        CivsRules.needsAutoAssignment(city) { false } shouldBe true
        CivsRules.autoAssign(city, city.owner, 1_000) { false }.workers.single().assignment shouldBe hut.id
    }

    test("open provisions can staff both stocked depots and additional funded scribes without moving assigned residents") {
        val city = staffedVillage()
        val (first, second) = city.buildings.filter { it.type == BuildingType.WAREHOUSE }
        val tower = city.buildings.single { it.type == BuildingType.GUARD_TOWER }
        val hall = city.buildings.single { it.type == BuildingType.TOWN_HALL }
        val forge = city.buildings.single { it.type == BuildingType.BLACKSMITH }
        val snapshot = staffingObservation(city, listOf(
            CivSupplyRequest(tower.id, "WHEAT", 128, 0), CivSupplyRequest(tower.id, "GRAVEL", 128, 0),
            CivSupplyRequest(tower.id, "BOOK", 3, 0), CivSupplyRequest(tower.id, "IRON_SHOVEL", 3, 0),
        ), mapOf(first.id to mapOf("WHEAT" to 128), second.id to mapOf("GRAVEL" to 128),
            hall.id to mapOf("PAPER" to 9, "LEATHER" to 3), forge.id to mapOf("STICK" to 6)))
        val staffing = allocateCivSupplies(snapshot).provisionStaffing
        staffing shouldBe mapOf(first.id to 2, second.id to 2, hall.id to 3)

        val unavailable = city.workers.first { it.assignment == null }
        val staffed = CivsRules.autoAssign(city, city.owner, 2_000, staffing) { it != unavailable.id }
        staffed.workers.first { it.id == unavailable.id } shouldBe unavailable
        staffed.workers.take(19) shouldBe city.workers.take(19)
        staffed.workers.count { it.assignment == null } shouldBe 4
        CivsRules.needsAutoAssignment(staffed, staffing) shouldBe false
        CivsRules.autoAssign(staffed, staffed.owner, 3_000, staffing) shouldBe staffed
        staffed.stock shouldBe city.stock
        staffed.inventory shouldBe city.inventory
    }

    test("provisions already in transit, promised or blocked by full storage do not add staff") {
        val city = staffedVillage()
        val warehouse = city.buildings.first { it.type == BuildingType.WAREHOUSE }
        val courier = city.workers.single { it.assignment == warehouse.id }
        val tower = city.buildings.single { it.type == BuildingType.GUARD_TOWER }
        val hall = city.buildings.single { it.type == BuildingType.TOWN_HALL }
        val scribe = city.workers.single { it.assignment == hall.id }
        val snapshot = staffingObservation(city, listOf(
            CivSupplyRequest(tower.id, "WHEAT", 128, 64), CivSupplyRequest(tower.id, "BOOK", 3, 0),
        ), mapOf(warehouse.id to mapOf("WHEAT" to 128), hall.id to mapOf("PAPER" to 9, "LEATHER" to 3)))
        val cargo = CivCargo(
            CivsLogistics.shipmentId(city.id, courier.id, courier.completedCycles, warehouse.id, tower.id, "WHEAT"),
            warehouse.id, warehouse.id, tower.id, warehouse.entrance, "WHEAT", 64)
        val reserved = mapOf(courier.id to CivCourierPlan(cargo, tower.id, tower.entrance, carrying = false))
        val order = CivProductionOrder(hall.id, "BOOK", "BOOK", scribe.completedCycles, scribe.completedCycles + 3, 1)
        val promised = CivProductionBoard(orders = mapOf(scribe.id to order))
        allocateCivSupplies(snapshot.copy(retained = reserved), previousProduction = promised).provisionStaffing shouldBe emptyMap()
        val stores = snapshot.stores + (tower.id to snapshot.stores.getValue(tower.id).copy(capacity = CivSupplyCapacity(0, emptyMap())))
        allocateCivSupplies(snapshot.copy(stores = stores)).provisionStaffing shouldBe emptyMap()
        allocateCivSupplies(snapshot.copy(provisions = null)).provisionStaffing shouldBe emptyMap()
    }

    test("staff a busy depot for real farm deliveries without creating goods or orders") {
        val city = staffedVillage()
        val depot = city.buildings.first { it.type == BuildingType.WAREHOUSE }
        val farm = city.buildings.first { it.type == BuildingType.FARM }
        val requests = CivsLogistics.requests(city) { emptyMap() }.filter { it.buildingId == farm.id }
        requests.size shouldBe 3
        val stock = mapOf(depot.id to requests.associate { it.material to it.needed })
        val snapshot = staffingObservation(city, requests, stock).copy(provisions = CivProvisionStaffing.capture(city))
        requireNotNull(snapshot.provisions).tower shouldBe null
        val first = allocateCivSupplies(snapshot)
        first.plans.size shouldBe 1
        first.provisionStaffing shouldBe mapOf(depot.id to 3)
        val unavailable = city.workers.first { it.assignment == null }
        val staffed = CivsRules.autoAssign(city, city.owner, 2_000, first.provisionStaffing) { it != unavailable.id }
        staffed.workers.first { it.id == unavailable.id } shouldBe unavailable
        staffed.workers.filter { it.assignment != depot.id && it.assignment != null } shouldBe
            city.workers.filter { it.assignment != depot.id && it.assignment != null }
        staffed.workers.count { it.assignment == depot.id } shouldBe 3
        staffed.inventory shouldBe city.inventory
        staffed.stock shouldBe city.stock
        CivsLogistics.requests(staffed) { emptyMap() } shouldBe CivsLogistics.requests(city) { emptyMap() }
        val next = allocateCivSupplies(staffingObservation(staffed, requests, stock).copy(retained = first.plans,
            provisions = CivProvisionStaffing.capture(staffed)))
        next.plans.values.map { it.cargo }.associate { it.material to it.amount } shouldBe stock.getValue(depot.id)
        next.plans.size shouldBe 3
        next.provisionStaffing shouldBe emptyMap()

        val helper = staffed.workers.first { it.assignment == depot.id && city.workers.single { old -> old.id == it.id }.assignment == null }
        val missingFarmers = staffed.copy(workers = staffed.workers.filter { it.assignment != null && it.assignment != farm.id })
        CivsAutonomy.criticalAssignment(missingFarmers) { it == helper.id } shouldBe (helper.id to farm.id)
        val soleCourier = missingFarmers.copy(workers = missingFarmers.workers.filter { it.assignment != depot.id || it.id == helper.id })
        CivsAutonomy.criticalAssignment(soleCourier) { it == helper.id } shouldBe null
    }

    test("ordinary jobs, manual towns, paused workers and residents with no usable bag keep their existing rules") {
        val city = staffedVillage()
        val depot = city.buildings.first { it.type == BuildingType.WAREHOUSE }
        val farm = city.buildings.first { it.type == BuildingType.FARM }
        val firstFarmer = city.workers.first { it.assignment == farm.id }
        val startup = city.copy(workers = city.workers - firstFarmer)
        CivProvisionStaffing.capture(startup) shouldBe null
        CivsRules.autoAssign(startup, startup.owner, 2_000).workers.count { it.assignment == farm.id } shouldBe farm.level
        CivProvisionStaffing.capture(city.copy(autonomy = null)) shouldBe null
        CivProvisionStaffing.capture(city.copy(autonomy = CivAutonomy(paused = true))) shouldBe null
        CivProvisionStaffing.capture(city.copy(inventory = null)) shouldBe null
        val protected = city.copy(workers = city.workers.mapIndexed { index, worker ->
            if (worker.assignment != null) worker else when (index % 4) {
                0 -> CivWorker(worker.id, worker.name, null, parentIds = setOf(city.workers[0].id, city.workers[1].id), childMinutes = 0)
                1 -> worker.copy(hasCollectedItems = true)
                2 -> worker.copy(pendingStock = Stock(wood = 1))
                else -> worker.copy(items = List(CivsEquipment.SLOTS) { if (it < CivsEquipment.BAG) null else CivResidentItem("DIRT", 64) })
            }
        })
        CivProvisionStaffing.capture(protected) shouldBe null
        CivsRules.needsAutoAssignment(protected, mapOf(depot.id to 3)) shouldBe false
        CivsRules.autoAssign(protected, protected.owner, 2_000, mapOf(depot.id to 3)) shouldBe protected
    }

    test("depot relief requires a free route, stock, receiving room and fully occupied regular couriers") {
        val city = staffedVillage()
        val depot = city.buildings.first { it.type == BuildingType.WAREHOUSE }
        val tavern = city.buildings.single { it.type == BuildingType.TAVERN }
        val request = CivSupplyRequest(tavern.id, "BREAD", 128, 0)
        val stock = mapOf(depot.id to mapOf("BREAD" to 128L))
        val snapshot = staffingObservation(city, listOf(request), stock).copy(provisions = CivProvisionStaffing.capture(city))
        val courier = snapshot.couriers.single { it.warehouseId == depot.id }
        allocateCivSupplies(snapshot).provisionStaffing shouldBe mapOf(depot.id to 2)
        allocateCivSupplies(snapshot.copy(requests = emptyList())).provisionStaffing shouldBe emptyMap()
        allocateCivSupplies(snapshot.copy(requests = listOf(request.copy(inTransit = 64)))).provisionStaffing shouldBe emptyMap()
        allocateCivSupplies(snapshot, blockedWorkers = setOf(courier.workerId)).provisionStaffing shouldBe emptyMap()
        val trip = CivSupplyTrip(depot.id, null, tavern.id, "BREAD")
        allocateCivSupplies(snapshot, blockedTrips = setOf(trip)).provisionStaffing shouldBe emptyMap()
        allocateCivSupplies(snapshot.copy(maximumTransferDistance = 1)).provisionStaffing shouldBe emptyMap()
        val room = snapshot.stores.getValue(tavern.id).copy(capacity = CivSupplyCapacity(1, emptyMap()))
        allocateCivSupplies(snapshot.copy(stores = snapshot.stores + (tavern.id to room))).provisionStaffing shouldBe emptyMap()
        val source = snapshot.stores.getValue(depot.id).copy(stock = mapOf("BREAD" to 64))
        allocateCivSupplies(snapshot.copy(stores = snapshot.stores + (depot.id to source))).provisionStaffing shouldBe emptyMap()
    }

    test("a depot with all couriers carrying uses the reachable construction hut for relief") {
        val base = staffedVillage()
        val depot = base.buildings.first { it.type == BuildingType.WAREHOUSE }.copy(control = CivPosition(-50, 64, -50))
        val far = base.buildings.first { it.type == BuildingType.BUILDER_HUT }.copy(control = CivPosition(50, 64, 50))
        val near = far.copy(id = UUID(0, 673), level = 1, control = CivPosition(-20, 64, -30))
        val helper = base.workers.first { it.assignment == null }
        val target = base.buildings.first { it.type == BuildingType.HOUSE }
        val order = CivConstruction(UUID(0, 711), target.id, 1, 2, 0, ConstructionPhase.WAITING_MATERIALS, Stock(),
            materials = mapOf("COBBLESTONE" to 16L), payment = CivConstructionPayment())
        val city = base.copy(radius = 64, construction = order,
            buildings = base.buildings.map { when (it.id) { depot.id -> depot; far.id -> far; else -> it } } + near,
            workers = base.workers.map { if (it.id == helper.id) it.copy(assignment = near.id) else it })
        val tavern = city.buildings.single { it.type == BuildingType.TAVERN }
        val trips = allocateCivSupplies(staffingObservation(base, listOf(CivSupplyRequest(tavern.id, "BREAD", 64, 0)),
            mapOf(depot.id to mapOf("BREAD" to 64L)))).plans.mapValues { it.value.copy(carrying = true) }
        trips.size shouldBe 1
        val stock = mapOf(depot.id to mapOf("COBBLESTONE" to 16L))
        val requests = CivsLogistics.requests(city) { stock[it].orEmpty() }.filter { it.construction }
        requests.single().buildingId shouldBe far.id
        CivsLogistics.constructionDestination(city, order.buildingId, requireNotNull(depot.control))?.id shouldBe near.id
        val snapshot = staffingObservation(city, requests, stock).copy(provisions = CivProvisionStaffing.capture(city),
            retained = trips, couriers = emptyList(), constructionId = order.id,
            maximumTransferDistance = CivsLogistics.maximumTransferDistance(city))
        val result = allocateCivSupplies(snapshot)
        result.plans shouldBe trips
        result.provisionStaffing shouldBe mapOf(depot.id to 2)
        val blocked = CivSupplyTrip(depot.id, null, near.id, "COBBLESTONE")
        allocateCivSupplies(snapshot, blockedTrips = setOf(blocked)).provisionStaffing shouldBe emptyMap()
    }

    test("a full depot can staff an unpaid direct trip from a quarry without promising its reserve") {
        val base = staffedVillage()
        val depot = base.buildings.first { it.type == BuildingType.WAREHOUSE }
        val hut = base.buildings.first { it.type == BuildingType.BUILDER_HUT }
        val quarry = base.buildings.first { it.type == BuildingType.QUARRY }
        val tavern = base.buildings.single { it.type == BuildingType.TAVERN }
        val house = base.buildings.first { it.type == BuildingType.HOUSE }
        val order = CivConstruction(UUID(0, 713), house.id, 1, 2, 0, ConstructionPhase.WAITING_MATERIALS, Stock(),
            materials = mapOf("COBBLESTONE" to 16L), payment = CivConstructionPayment())
        val city = base.copy(construction = order)
        val busy = allocateCivSupplies(staffingObservation(base, listOf(CivSupplyRequest(tavern.id, "BREAD", 64, 0)),
            mapOf(depot.id to mapOf("BREAD" to 64L)))).plans.mapValues { it.value.copy(carrying = true) }
        busy.size shouldBe 1
        val stock = mapOf(quarry.id to mapOf("COBBLESTONE" to 48L))
        val requests = CivsLogistics.requests(city) { stock[it].orEmpty() }.filter { it.construction }
        requests.single().buildingId shouldBe hut.id
        val raw = staffingObservation(city, requests, stock)
        val full = raw.stores.getValue(depot.id).copy(capacity = CivSupplyCapacity(0, emptyMap()))
        val source = raw.stores.getValue(quarry.id).copy(desiredStock = mapOf("COBBLESTONE" to 32L))
        val input = raw.copy(stores = raw.stores + mapOf(depot.id to full, quarry.id to source),
            provisions = CivProvisionStaffing.capture(city), constructionId = order.id, couriers = emptyList(), retained = busy)
        val first = allocateCivSupplies(input)
        first.plans shouldBe busy
        first.provisionStaffing shouldBe mapOf(depot.id to 2)
        val staffed = CivsRules.autoAssign(base, base.owner, 2_000, first.provisionStaffing)
        val free = staffingObservation(staffed, requests, stock).couriers.filter { it.warehouseId == depot.id && it.workerId !in busy }
        val next = allocateCivSupplies(input.copy(couriers = free, provisions = CivProvisionStaffing.capture(staffed)))
        next.plans.getValue(busy.keys.single()) shouldBe busy.values.single()
        val cargo = next.plans.getValue(free.single().workerId).cargo
        cargo.directInput shouldBe true
        cargo.sourceBuildingId shouldBe quarry.id
        cargo.targetBuildingId shouldBe hut.id
        cargo.amount shouldBe 16L
        next.provisionStaffing shouldBe emptyMap()
        source.stock shouldBe stock.getValue(quarry.id)
        val blocked = CivSupplyTrip(quarry.id, null, hut.id, "COBBLESTONE")
        allocateCivSupplies(input, blockedTrips = setOf(blocked)).provisionStaffing shouldBe emptyMap()
        allocateCivSupplies(input.copy(requests = listOf(requests.single().copy(inTransit = 16)))).provisionStaffing shouldBe emptyMap()
        fun withoutTrip(store: CivSupplyStore) {
            allocateCivSupplies(input.copy(stores = input.stores + (store.id to store))).provisionStaffing shouldBe emptyMap()
        }
        withoutTrip(raw.stores.getValue(depot.id))
        withoutTrip(raw.stores.getValue(hut.id).copy(capacity = CivSupplyCapacity(0, emptyMap())))
        withoutTrip(source.copy(control = CivPosition(200, 64, 200)))
        withoutTrip(source.copy(desiredStock = source.stock))
    }

    test("construction cannot recruit a courier for the same cobblestone committed to a crusher and its normal reserve") {
        val base = staffedVillage()
        val depot = base.buildings.first { it.type == BuildingType.WAREHOUSE }
        val crusher = base.buildings.first { it.type == BuildingType.CRUSHER }
        val worker = base.workers.first { it.assignment == crusher.id }
        val tavern = base.buildings.single { it.type == BuildingType.TAVERN }
        val house = base.buildings.first { it.type == BuildingType.HOUSE }
        val order = CivConstruction(UUID(0, 714), house.id, 1, 2, 0, ConstructionPhase.WAITING_MATERIALS, Stock(),
            materials = mapOf("COBBLESTONE" to 1L, "GRAVEL" to 1L), payment = CivConstructionPayment())
        val city = base.copy(construction = order)
        val busy = allocateCivSupplies(staffingObservation(base, listOf(CivSupplyRequest(tavern.id, "BREAD", 64, 0)),
            mapOf(depot.id to mapOf("BREAD" to 64L)))).plans.mapValues { it.value.copy(carrying = true) }
        busy.size shouldBe 1
        val requests = CivsLogistics.requests(city) { emptyMap() }.filter { it.construction }
        val raw = staffingObservation(city, requests, emptyMap())
        val full = raw.stores.getValue(depot.id).copy(capacity = CivSupplyCapacity(0, emptyMap()))
        val craft = CivCraftWorker(worker.id, crusher.id, worker.completedCycles, crusher.level, emptyMap(), false,
            BuildingType.CRUSHER, setOf("GRAVEL"), "GRAVEL")
        fun plan(count: Long): CivSupplyAllocation {
            val source = raw.stores.getValue(crusher.id).copy(stock = mapOf("COBBLESTONE" to count),
                desiredStock = mapOf("COBBLESTONE" to 2L), outputMaterial = "GRAVEL")
            return allocateCivSupplies(raw.copy(stores = raw.stores + mapOf(depot.id to full, crusher.id to source),
                provisions = CivProvisionStaffing.capture(city), constructionId = order.id, couriers = emptyList(),
                retained = busy, craftWorkers = listOf(craft)))
        }
        val reserved = plan(3)
        reserved.crafts.getValue(worker.id).inputs shouldBe mapOf("COBBLESTONE" to 2L)
        reserved.provisionStaffing shouldBe emptyMap()
        plan(4).provisionStaffing shouldBe emptyMap()
        plan(5).provisionStaffing shouldBe mapOf(depot.id to 2)
    }

    test("only a current ordinary supply result publishes staffing") {
        val city = staffedVillage()
        val depot = city.buildings.first { it.type == BuildingType.WAREHOUSE }
        val tower = city.buildings.single { it.type == BuildingType.GUARD_TOWER }
        val snapshot = staffingObservation(city, listOf(CivSupplyRequest(tower.id, "WHEAT", 128, 0)),
            mapOf(depot.id to mapOf("WHEAT" to 128)))
        MockBukkitTestRuntime.open().use { paper ->
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("ProvisionStaffing")))
            val nativeWork = BudgetedTaskQueue(tasks, maximumSteps = 1, nanoTime = { 0L })
            var tick = 0L
            nativeWork.drainAvailable { tick }
            val worker = ArrayDeque<Runnable>()
            var now = 1_000L
            var receiptOnly = false
            val dispatcher = CivsSupplyDispatcher(tasks, nativeWork, { _, retained ->
                val observation = if (!receiptOnly) snapshot else snapshot.copy(
                    inputKey = CivSupplyObservation(Unit, CivSupplyCaptureResult(city.id, emptyMap()), UUID(0, 7)),
                    productionSurvey = CivProductionSurvey(city, emptyMap(), now, null))
                val step: () -> CivSupplySnapshot? = { observation.copy(retained = retained) }
                step
            }, { _, _ -> true }, Executor { worker.addLast(it) }, { now })
            fun pulse() { tick++; paper.performTicks(1); dispatcher.pulse() }
            try {
                dispatcher.request(city.id)
                pulse()
                dispatcher.request(city.id)
                worker.removeFirst().run()
                pulse()
                dispatcher.provisionStaffing(city.id) shouldBe emptyMap()
                now += CivsSupplyDispatcher.COALESCE_MILLIS
                pulse()
                worker.removeFirst().run()
                pulse()
                dispatcher.provisionStaffing(city.id) shouldBe mapOf(depot.id to 2)
                dispatcher.provisionStaffing(city) shouldBe mapOf(depot.id to 2)

                receiptOnly = true
                dispatcher.request(city.id)
                dispatcher.provisionStaffing(city.id) shouldBe emptyMap()
                now += CivsSupplyDispatcher.COALESCE_MILLIS
                pulse()
                worker.removeFirst().run()
                pulse()
                dispatcher.provisionStaffing(city.id) shouldBe emptyMap()
            } finally {
                dispatcher.close()
                nativeWork.close()
                tasks.close()
            }
        }
    }

    test("ordinary recovery preserves one worker in every raw site and depot and borrows only a safe surplus") {
        val base = staffingCity()
        val jobs = base.buildings.filter { it.type in staffingEssentialTypes }
        val workers = jobs.mapIndexed { index, job -> staffingWorker(index).copy(assignment = job.id) }
        val staffed = CivsRules.validate(base.copy(workers = workers))
        // The unstaffed tavern cannot take the sole worker of a second building of the same type.
        CivsAutonomy.criticalAssignment(staffed) { true } shouldBe null
        val target = jobs.last { it.type == BuildingType.FARM }
        val forest = jobs.first { it.type == BuildingType.FORESTER }
        val spare = staffingWorker(50).copy(assignment = forest.id)
        val before = CivsRules.validate(staffed.copy(workers = workers.filterNot { it.assignment == target.id } + spare))
        CivsAutonomy.criticalAssignment(before) { it == spare.id } shouldBe (spare.id to target.id)
        CivsRules.autoAssign(before, before.owner, 1_000) { false } shouldBe before
        val after = CivsRules.autoAssign(before, before.owner, 1_000) { it == spare.id }
        after.workers.single { it.id == spare.id }.assignment shouldBe target.id
        after.workers.filterNot { it.id == spare.id } shouldBe before.workers.filterNot { it.id == spare.id }
        after.workers.single { it.id == spare.id }.copy(assignment = spare.assignment,
            nextDeliveryAt = spare.nextDeliveryAt) shouldBe spare
        after.stock shouldBe before.stock
        after.inventory shouldBe before.inventory
    }

    test("accepted builder recovery may borrow a forester or miner while each last farmer and depot keeper stays") {
        val base = staffingCity()
        val workers = base.buildings.filter { it.type in staffingEssentialTypes }.mapIndexed { index, job ->
            staffingWorker(index).copy(assignment = job.id)
        }
        val house = base.buildings.first { it.type == BuildingType.HOUSE }.copy(level = 1, phase = BuildingPhase.SITE)
        val city = CivsRules.validate(base.copy(workers = workers, constructionQueue = listOf(house.id),
            buildings = base.buildings.map { if (it.id == house.id) house else it }))
        val hut = city.buildings.first { it.type == BuildingType.BUILDER_HUT }
        for (type in listOf(BuildingType.FORESTER, BuildingType.QUARRY)) {
            val worker = workers.last { city.building(requireNotNull(it.assignment))?.type == type }
            CivsAutonomy.criticalAssignment(city) { it == worker.id } shouldBe (worker.id to hut.id)
        }
        for (worker in workers.filter { city.building(requireNotNull(it.assignment))?.type in
            setOf(BuildingType.FARM, BuildingType.WAREHOUSE) })
            CivsAutonomy.criticalAssignment(city) { it == worker.id } shouldBe null
        city.constructionQueue shouldBe listOf(house.id)
        city.workers shouldBe workers
    }
})

private val staffingEssentialTypes = setOf(BuildingType.FORESTER, BuildingType.QUARRY, BuildingType.FARM, BuildingType.WAREHOUSE)
private fun staffingWorker(index: Int) = CivWorker(UUID(139, 100 + index.toLong()), "Adult $index", null,
    completedCycles = 4, nextDeliveryAt = 1, sex = if (index % 2 == 0) CivSex.MALE else CivSex.FEMALE,
    hunger = 20, skills = mapOf("FARM" to 3L), items = List(CivsEquipment.SLOTS) {
        if (it == CivsEquipment.BAG) CivResidentItem("BREAD", 2) else null
    })

private fun staffedVillage(): Settlement {
    val base = staffingCity()
    val primarySites = base.buildings.filter { it.type.isWorldWork }.distinctBy(CivBuilding::type).mapTo(hashSetOf(), CivBuilding::id)
    val buildings = base.buildings.filter { !it.type.isWorldWork || it.id in primarySites }
    val city = CivsRules.validate(base.copy(buildings = buildings, workers = List(27, ::staffingWorker)))
    return CivsRules.autoAssign(city, city.owner, 1_000)
}

private fun staffingObservation(city: Settlement, requests: List<CivSupplyRequest>, stock: Map<UUID, Map<String, Long>>): CivSupplySnapshot {
    val stores = city.buildings.associate { building ->
        building.id to CivSupplyStore(building.id, building.entrance, requireNotNull(building.control),
            stock[building.id].orEmpty(), emptyMap(), CivsProduction.material(building), CivSupplyCapacity(12, emptyMap()), building.type)
    }
    val stacks = requests.associate { it.material to if (it.material == "IRON_SHOVEL") 1 else 64 }
    val couriers = city.workers.mapNotNull { worker ->
        val depot = worker.assignment?.let(city::building)?.takeIf { it.type == BuildingType.WAREHOUSE } ?: return@mapNotNull null
        CivSupplyCourier(worker.id, depot.id, worker.completedCycles, depot.entrance, stacks.mapValues { 64L })
    }
    val tower = city.buildings.single { it.type == BuildingType.GUARD_TOWER }
    return CivSupplySnapshot(city.id, Unit, stores, requests, couriers, emptyList(), emptyMap(), stacks,
        provisions = CivProvisionStaffing(city, tower.id))
}

private fun staffingCity(): Settlement {
    val types = listOf(BuildingType.TOWN_HALL) + CivsAutonomy.completeProfile.toMutableList().apply { remove(BuildingType.TOWN_HALL) }
    val buildings = types.mapIndexed { index, type ->
        val point = CivPosition(-48 + index % 8 * 12, 64, -24 + index / 8 * 12)
        CivBuilding(UUID(139, index + 1L), type, type.maxLevel, point, 0,
            if (type == BuildingType.PLAN_BOARD) CivsPlanBoardBlueprint.SCHEMATIC_ID else "fixture/$type",
            CivBox(point.copy(x = point.x - 2, y = 63, z = point.z - 3), point.copy(x = point.x + 2, y = 69, z = point.z - 1)),
            point, BuildingPhase.ACTIVE, point.copy(z = point.z - 1))
    }
    return CivsRules.validate(Settlement(UUID(139, 400), UUID(139, 401), "Staffing", UUID(139, 402),
        CivPosition(0, 64, 0), 128, "fixture", Stock(), buildings, emptyList(),
        autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL)))
}
