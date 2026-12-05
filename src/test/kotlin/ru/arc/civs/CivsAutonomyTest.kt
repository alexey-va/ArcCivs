package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

class CivsAutonomyTest : FunSpec({
    test("critical staffing waits for excess quarry goods without blocking another eligible resident") {
        ru.arc.paper.testing.MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use {
            val initial = quarryStaffingCity(autonomous = true)
            val warehouse = autonomyBuilding(BuildingType.WAREHOUSE, phase = BuildingPhase.ACTIVE, occurrence = 4)
            val extra = CivsEquipment.collectSupplies(initial.workers[1], mapOf("COAL" to 4L))
            val city = CivsRules.validate(initial.copy(buildings = initial.buildings + warehouse,
                workers = initial.workers.map { if (it.id == extra.id) extra else it }))
            CivsAutonomy.criticalAssignment(city) { it == extra.id } shouldBe null
            CivsRules.autoAssign(city, city.owner, 10_000) { it == extra.id } shouldBe city
            val smith = autonomyBuilding(BuildingType.BLACKSMITH, phase = BuildingPhase.ACTIVE, occurrence = 5)
            val other = CivWorker(UUID.randomUUID(), "Smith", smith.id, nextDeliveryAt = 1)
            val available = CivsRules.validate(city.copy(buildings = city.buildings + smith,
                workers = city.workers + other))
            CivsAutonomy.criticalAssignment(available) { it == extra.id || it == other.id } shouldBe
                (other.id to warehouse.id)
            available.workers.first { it.id == extra.id } shouldBe extra
        }
    }

    test("a legacy town upgrades an existing supported building before requesting missing expansion parcels") {
        val types = CivsAutonomy.profile + List(2) { BuildingType.HOUSE }
        val city = autonomyCity().copy(buildings = types.mapIndexed { index, type ->
            val x = index % 4 * 16 - 24
            val z = index / 4 * 16 - 24
            autonomyBuilding(type, type.maxLevel, BuildingPhase.ACTIVE, index).copy(
                anchor = CivPosition(x, 64, z), entrance = CivPosition(x, 65, z),
                bounds = CivBox(CivPosition(x - 3, 62, z - 7), CivPosition(x + 3, 70, z - 1)),
                control = CivPosition(x + 1, 65, z - 1))
        }, research = CivResearchState(CivResearchId.entries.toSet()))
        CivsRules.validate(city) shouldBe city
        city.buildings.size shouldBe 16
        city.buildings.count { it.type == BuildingType.WAREHOUSE } shouldBe 1
        for (type in listOf(BuildingType.FORESTER, BuildingType.WAREHOUSE)) {
            val old = city.buildings.first { it.type == type }.copy(level = 2)
            val before = city.copy(buildings = city.buildings.map { if (it.id == old.id) old else it })
            val goal = requireNotNull(CivsAutonomy.nextGoal(before))
            Triple(goal.type, goal.targetLevel, goal.buildingId) shouldBe Triple(type, 3, old.id)
            val unsupported = requireNotNull(CivsAutonomy.nextGoal(before) { if (it.id == old.id) 2 else it.type.maxLevel })
            (unsupported.type to unsupported.buildingId) shouldBe (BuildingType.WAREHOUSE to null)
            before.stock shouldBe city.stock
            before.constructionQueue shouldBe city.constructionQueue
        }
    }

    test("additional housing waits for engineering hall three and existing legal maximum upgrades") {
        val types = CivsAutonomy.baseProfile + List(2) { BuildingType.HOUSE } +
            listOf(BuildingType.UNIVERSITY, BuildingType.SMELTERY, BuildingType.CRUSHER, BuildingType.BLACKSMITH)
        val city = autonomyCity().copy(buildings = types.mapIndexed { index, type ->
            autonomyBuilding(type, minOf(2, type.maxLevel), BuildingPhase.ACTIVE, index)
        }, research = CivResearchState(setOf(CivResearchId.MATERIALS, CivResearchId.METALLURGY)))
        CivsAutonomy.nextGoal(city) shouldBe null
        val engineered = city.copy(research = CivResearchState(CivResearchId.entries.toSet()))
        CivsAutonomy.nextGoal(engineered)?.type shouldBe BuildingType.TOWN_HALL
        CivsAutonomy.nextGoal(engineered)?.targetLevel shouldBe 3
        val hallThree = engineered.copy(buildings = engineered.buildings.map {
            if (it.type == BuildingType.TOWN_HALL) it.copy(level = 3) else it
        })
        CivsAutonomy.nextGoal(hallThree)?.type shouldBe BuildingType.UNIVERSITY
        val maximum = engineered.copy(buildings = engineered.buildings.map { it.copy(level = it.type.maxLevel) })
        var growing = maximum
        val expansion = mutableListOf<BuildingType>()
        repeat(5) { index ->
            val goal = requireNotNull(CivsAutonomy.nextGoal(growing))
            goal.buildingId shouldBe null
            expansion += goal.type
            growing = growing.copy(buildings = growing.buildings + autonomyBuilding(goal.type, 3, BuildingPhase.ACTIVE, 100 + index))
        }
        expansion shouldBe listOf(BuildingType.WAREHOUSE, BuildingType.FORESTER, BuildingType.QUARRY, BuildingType.FARM, BuildingType.FARM)
        CivsAutonomy.nextGoal(growing)?.let { it.type to it.targetLevel } shouldBe (BuildingType.HOUSE to 1)
        val complete = growing.copy(buildings = growing.buildings + (0 until 13).map {
            autonomyBuilding(BuildingType.HOUSE, 3, BuildingPhase.ACTIVE, 200 + it)
        })
        CivsAutonomy.nextGoal(complete) shouldBe null
    }

    test("the final development tail obeys retained catalog maxima and metallurgy for the smith") {
        val types = CivsAutonomy.completeProfile
        val city = autonomyCity().copy(buildings = types.mapIndexed { index, type ->
            autonomyBuilding(type, type.maxLevel, BuildingPhase.ACTIVE, index).let {
                if (type == BuildingType.BLACKSMITH) it.copy(level = 1) else it
            }
        }, research = CivResearchState(CivResearchId.entries.toSet()))
        CivsAutonomy.nextGoal(city)?.let { it.type to it.targetLevel } shouldBe (BuildingType.BLACKSMITH to 2)
        CivsAutonomy.nextGoal(city) { if (it.type == BuildingType.BLACKSMITH) 1 else it.type.maxLevel } shouldBe null
        CivsAutonomy.nextGoal(city.copy(research = CivResearchState(setOf(CivResearchId.ENGINEERING, CivResearchId.MATERIALS)))).shouldBe(null)
    }

    test("decorations use bounded separate slots after the complete functional town") {
        for (automatic in listOf(false, true)) {
            var city = autonomyCity().copy(autonomy = if (automatic) CivAutonomy() else null,
                buildings = CivsAutonomy.completeProfile.mapIndexed { index, type ->
                    val point = CivPosition((index % 4) * 12, 64, (index / 4) * 12)
                    autonomyBuilding(type, phase = BuildingPhase.ACTIVE, occurrence = index).copy(anchor = point,
                        bounds = CivBox(point.copy(x = point.x - 2, y = 62, z = point.z - 2),
                            point.copy(x = point.x + 2, y = 68, z = point.z + 2)),
                        entrance = point.copy(z = point.z - 3), control = point)
                })
            CivsRules.buildingCount(city) shouldBe CivsRules.MAX_BUILDINGS
            fun decor(index: Int): CivBuilding {
                val point = CivPosition(-72 + index * 8, 64, 48)
                return CivBuilding(UUID.randomUUID(), BuildingType.DECORATION, 1, point, 0, "test/decor/$index",
                    CivBox(point.copy(y = 63), point.copy(x = point.x + 2, y = 66, z = 50)),
                    point.copy(z = 51), BuildingPhase.SITE, null)
            }
            repeat(CivsRules.decorationLimit(city)) { city = CivsRules.placeSite(city, city.owner, decor(it)) }
            CivsRules.validate(city) shouldBe city
            CivsRules.buildingCount(city) shouldBe 34
            city.buildings.count { it.type == BuildingType.DECORATION } shouldBe if (automatic) 6 else 8
            city.buildings.filter { it.type == BuildingType.DECORATION }.forEach {
                CivsRules.slots(city, it) shouldBe 0
                CivsProduction.options(it.type).isEmpty() shouldBe true
            }
            autonomyReject("building-limit") { CivsRules.placeSite(city, city.owner, decor(8)) }
            autonomyReject("invalid-state") { CivsRules.validate(city.copy(buildings = city.buildings + decor(9))) }
        }
    }
    test("a retained short catalog family does not block later automatic goals with an unavailable upgrade") {
        val city = autonomyCity().copy(buildings = (CivsAutonomy.baseProfile + listOf(BuildingType.HOUSE, BuildingType.HOUSE))
            .mapIndexed { index, type -> autonomyBuilding(type, phase = BuildingPhase.ACTIVE, occurrence = index) })
        CivsAutonomy.nextGoal(city)?.targetLevel shouldBe 2
        val goal = requireNotNull(CivsAutonomy.nextGoal(city) { 1 })
        goal.type shouldBe BuildingType.UNIVERSITY
        goal.targetLevel shouldBe 1
    }
    test("the infrastructure cap leaves ordinary village upgrades eligible") {
        val base = autonomyCity().copy(buildings = (CivsAutonomy.baseProfile + listOf(BuildingType.HOUSE, BuildingType.HOUSE))
            .map { autonomyBuilding(it).copy(phase = BuildingPhase.ACTIVE) }, stock = CivsAutonomy.cost(BuildingType.TOWN_HALL, 2))
        val upgrade = requireNotNull(CivsAutonomy.nextGoal(base))
        upgrade.type shouldBe BuildingType.TOWN_HALL
        upgrade.targetLevel shouldBe 2
        CivsAutonomy.infrastructureDue(base, upgrade) shouldBe false
        CivsAutonomy.infrastructureDue(base, upgrade.copy(missing = Stock(1))) shouldBe true
        val capped = base.copy(buildings = base.buildings + List(CivsRules.MAX_INFRASTRUCTURE) {
            autonomyBuilding(BuildingType.ROAD).copy(phase = BuildingPhase.ACTIVE)
        })
        CivsAutonomy.infrastructureDue(capped, null) shouldBe false
        CivsAutonomy.nextGoal(capped) shouldBe upgrade
    }

    test("full grain and stone producers grow paying customers before adding warehouse space") {
        val buildings = listOf(BuildingType.TOWN_HALL, BuildingType.BUILDER_HUT, BuildingType.FORESTER,
            BuildingType.QUARRY, BuildingType.FARM, BuildingType.HOUSE, BuildingType.WAREHOUSE).map { type ->
            autonomyBuilding(type, if (type == BuildingType.TOWN_HALL) 2 else 1, BuildingPhase.ACTIVE)
        }
        val city = CivsRules.validate(autonomyCity().copy(stock = Stock(), inventory = CivInventory(CivStorageMode.PHYSICAL), buildings = buildings))
        fun observe(type: BuildingType, stock: Map<String, Long>, outputRoom: Int): CivSupplySnapshot {
            val producer = buildings.single { it.type == type }
            val store = CivSupplyStore(producer.id, producer.entrance, requireNotNull(producer.control),
                stock, emptyMap(), CivsProduction.material(producer), CivSupplyCapacity(outputRoom + 2, emptyMap(),
                    outputEmptySlots = outputRoom), type)
            return CivSupplySnapshot(city.id, Unit, mapOf(store.id to store), emptyList(), emptyList(), emptyList(),
                emptyMap(), emptyMap())
        }
        val farm = observe(BuildingType.FARM, mapOf("WHEAT_SEEDS" to 1472L, "WHEAT" to 54L), 0)
        val mine = observe(BuildingType.QUARRY, mapOf("COBBLESTONE" to 1408L), 0)
        CivsAutonomy.missingConsumer(city, observe(BuildingType.FARM, mapOf("WHEAT_SEEDS" to 1472L), 0)) shouldBe null
        CivsAutonomy.missingConsumer(city, observe(BuildingType.FARM, mapOf("WHEAT" to 54L), 1)) shouldBe null
        CivsAutonomy.missingConsumer(city.copy(autonomy = CivAutonomy(paused = true)), farm) shouldBe null
        CivsAutonomy.missingConsumer(city.copy(constructionQueue = listOf(buildings.last().id)), farm) shouldBe null
        val reserved = farm.copy(stores = farm.stores.mapValues { (_, store) -> store.copy(
            stock = mapOf("WHEAT" to 10L), desiredStock = mapOf("WHEAT" to 4L), bufferedStock = mapOf("WHEAT" to 4L)) })
        CivsAutonomy.missingConsumer(city, reserved) shouldBe null
        CivsAutonomy.missingConsumer(city, farm) shouldBe BuildingType.BAKERY
        CivsAutonomy.missingConsumer(city, observe(BuildingType.FORESTER, mapOf("BIRCH_LOG" to 64L), 0)) shouldBe BuildingType.SAWMILL
        CivsAutonomy.missingConsumer(city, observe(BuildingType.QUARRY, mapOf("STONE" to 64L), 0)) shouldBe BuildingType.STONEMASON
        val requested = CivsRules.changed(city, city.copy(autonomy = city.autonomy!!.copy(requestedWorkshop = BuildingType.BAKERY)))
        val directory = java.nio.file.Files.createTempDirectory("civs-workshop")
        try {
            val store = CivsStore(directory, Runnable::run)
            store.save(city).join()
            CivsStore(directory, Runnable::run).load().join().single().autonomy?.requestedWorkshop shouldBe null
            store.save(requested).join()
            CivsStore(directory, Runnable::run).load().join().single() shouldBe requested
        } finally {
            directory.toFile().deleteRecursively()
        }
        CivsAutonomy.nextGoal(requested)?.type shouldBe BuildingType.BAKERY
        CivsSettlementGrowth.profile(civsPlanBoardCapture(requested)).last() shouldBe BuildingType.BAKERY
        CivsAutonomy.capacityGoal(requested) { 3 } shouldBe null
        CivsAutonomy.infrastructureDue(requested, CivsAutonomy.nextGoal(requested)) shouldBe false
        CivsAutonomy.missingConsumer(requested, mine) shouldBe null
        val bakery = autonomyBuilding(BuildingType.BAKERY, phase = BuildingPhase.ACTIVE)
        val served = city.copy(buildings = buildings + bakery)
        CivsAutonomy.missingConsumer(served, farm) shouldBe null
        CivsAutonomy.missingConsumer(served, mine) shouldBe BuildingType.CRUSHER
        val stone = served.copy(autonomy = city.autonomy.copy(requestedWorkshop = BuildingType.CRUSHER))
        CivsAutonomy.nextGoal(stone)?.type shouldBe BuildingType.UNIVERSITY
        CivsAutonomy.nextGoal(stone.copy(research = CivResearchState(setOf(CivResearchId.MATERIALS))))?.type shouldBe BuildingType.CRUSHER
    }

    test("physical capacity pressure can select the next supported existing warehouse upgrade") {
        val warehouse = autonomyBuilding(BuildingType.WAREHOUSE, level = 2, phase = BuildingPhase.ACTIVE)
        val hall = autonomyBuilding(BuildingType.TOWN_HALL, level = 3, phase = BuildingPhase.ACTIVE)
        val city = autonomyCity().copy(inventory = CivInventory(CivStorageMode.PHYSICAL),
            buildings = listOf(hall, warehouse))
        val before = city.copy()
        CivsAutonomy.capacityGoal(city) { 3 } shouldBe
            CivAutonomyGoal(BuildingType.WAREHOUSE, 3, warehouse.id, Stock(), Stock())
        CivsAutonomy.capacityGoal(city) { 2 } shouldBe null
        CivsAutonomy.capacityGoal(city.copy(buildings = listOf(hall.copy(level = 2), warehouse))) { 3 } shouldBe null
        city shouldBe before
    }

    test("warehouse capacity recovery preserves accepted sites FIFO and ordinary upgrade limits") {
        val warehouse = autonomyBuilding(BuildingType.WAREHOUSE, level = 2, phase = BuildingPhase.ACTIVE)
        val hall = autonomyBuilding(BuildingType.TOWN_HALL, level = 3, phase = BuildingPhase.ACTIVE)
        val gate = autonomyBuilding(BuildingType.GATE)
        val city = autonomyCity().copy(inventory = CivInventory(CivStorageMode.PHYSICAL),
            buildings = listOf(hall, warehouse))
        for (blocked in listOf(city.copy(inventory = null), city.copy(autonomy = null),
            city.copy(autonomy = CivAutonomy(paused = true)), city.copy(pendingDeletion = CivDeletion(null)),
            city.copy(buildings = city.buildings + gate), city.copy(constructionQueue = listOf(gate.id)),
            city.copy(construction = autonomyOrder(warehouse.copy(level = 3), 1)),
            city.copy(buildings = listOf(hall, warehouse.copy(level = 3))))) {
            CivsAutonomy.capacityGoal(blocked) { 3 } shouldBe null
        }
        val queued = city.copy(buildings = city.buildings +
            autonomyBuilding(BuildingType.BUILDER_HUT, phase = BuildingPhase.ACTIVE) + gate,
            constructionQueue = listOf(gate.id))
        CivsAutonomy.nextGoal(queued)?.buildingId shouldBe gate.id
        queued.constructionQueue shouldBe listOf(gate.id)
    }

    test("the first finished house unlocks hall two before amenities and preserves accepted orders") {
        val beforeBoard = CivsAutonomy.baseProfile.takeWhile { it != BuildingType.PLAN_BOARD }
            .map { autonomyBuilding(it, phase = BuildingPhase.ACTIVE) }
        val hall = beforeBoard.single { it.type == BuildingType.TOWN_HALL }
        val house = beforeBoard.single { it.type == BuildingType.HOUSE }
        val city = autonomyCity().copy(buildings = beforeBoard, stock = Stock(), inventory = CivInventory(CivStorageMode.PHYSICAL))
        CivsAutonomy.nextGoal(city) shouldBe CivAutonomyGoal(BuildingType.TOWN_HALL, 2, hall.id, Stock(), Stock())
        CivsAutonomy.nextGoal(city.copy(buildings = beforeBoard.filterNot { it.type == BuildingType.FARM }))?.type shouldBe BuildingType.FARM
        val houseSite = city.copy(buildings = beforeBoard.map { if (it.id == house.id) it.copy(phase = BuildingPhase.SITE) else it })
        CivsAutonomy.nextGoal(houseSite)?.buildingId shouldBe house.id
        CivsAutonomy.nextGoal(city) { if (it.id == hall.id) 1 else it.type.maxLevel }?.type shouldBe BuildingType.PLAN_BOARD
        val legacy = city.copy(inventory = null, stock = Stock(4, 20))
        CivsAutonomy.nextGoal(legacy) shouldBe CivAutonomyGoal(BuildingType.PLAN_BOARD, 1, null, Stock(12, 8), Stock(8))
        val board = autonomyBuilding(BuildingType.PLAN_BOARD)
        val queued = city.copy(buildings = city.buildings + board, constructionQueue = listOf(board.id))
        CivsAutonomy.nextGoal(queued)?.buildingId shouldBe board.id
        val hallTwo = city.copy(buildings = city.buildings.map { if (it.id == hall.id) it.copy(level = 2) else it })
        CivsAutonomy.nextGoal(hallTwo)?.type shouldBe BuildingType.PLAN_BOARD
        val complete = hallTwo.copy(buildings = hallTwo.buildings + board.copy(phase = BuildingPhase.ACTIVE))
        CivsAutonomy.nextGoal(complete)?.type shouldBe BuildingType.TAVERN
    }

    test("a full family home can grow before the next parcel when a child can use the added bed") {
        val core = CivsAutonomy.baseProfile.map { type ->
            autonomyBuilding(type, if (type == BuildingType.TOWN_HALL) 2 else 1, BuildingPhase.ACTIVE)
        }
        val first = core.single { it.type == BuildingType.HOUSE }
        val second = autonomyBuilding(BuildingType.HOUSE, phase = BuildingPhase.ACTIVE, occurrence = 1)
        val city = autonomyImmigrants(autonomyCity()).let { founding ->
            val homes = listOf(first, second)
            val families = homes.mapIndexed { index, home ->
                CivFamily(founding.workers[index * 2].id, founding.workers[index * 2 + 1].id, home.id, 0)
            }
            val parents = founding.workers.mapIndexed { index, worker ->
                if (index < 4) worker.copy(homeId = homes[index / 2].id) else worker
            }
            val children = families.mapIndexed { index, family ->
                CivWorker(UUID(3, index.toLong()), "Child $index", null, homeId = family.homeId, childMinutes = 0,
                    parentIds = setOf(family.firstParentId, family.secondParentId))
            }
            CivsRules.validate(founding.copy(buildings = core + second, workers = parents + children, families = families,
                stock = Stock(), inventory = CivInventory(CivStorageMode.PHYSICAL)))
        }
        val upgrade = CivAutonomyGoal(BuildingType.HOUSE, 2, first.id, Stock(), Stock())
        CivsAutonomy.nextGoal(city) shouldBe upgrade
        CivsAutonomy.infrastructureDue(city, upgrade) shouldBe false
        CivsAutonomy.infrastructureDue(city, upgrade.copy(missing = Stock(1))) shouldBe true
        CivsAutonomy.nextGoal(city) { if (it.id == first.id) 1 else it.type.maxLevel } shouldBe upgrade.copy(buildingId = second.id)
        val third = CivAutonomyGoal(BuildingType.HOUSE, 1, null, Stock(), Stock())
        CivsAutonomy.nextGoal(city) { if (it.type == BuildingType.HOUSE) 1 else it.type.maxLevel } shouldBe third
        CivsAutonomy.nextGoal(city.copy(families = null)) shouldBe third
        val nurseryFull = city.copy(workers = city.workers + List(2) { index ->
            CivWorker(UUID(4, index.toLong()), "Nursery $index", null, childMinutes = 0)
        })
        CivsAutonomy.nextGoal(nurseryFull) shouldBe third
        val townFull = city.copy(workers = city.workers + List(5) { index ->
            CivWorker(UUID(5, index.toLong()), "Resident $index", null)
        })
        CivsAutonomy.nextGoal(townFull) shouldBe third
    }

    test("a full established village without a board still advances upgrades and infrastructure") {
        val types = CivsAutonomy.baseProfile.filterNot { it == BuildingType.PLAN_BOARD } + List(CivsRules.MAX_BUILDINGS - 16) { BuildingType.HOUSE } +
            listOf(BuildingType.HOUSE, BuildingType.HOUSE, BuildingType.UNIVERSITY, BuildingType.SMELTERY,
                BuildingType.CRUSHER, BuildingType.BLACKSMITH, BuildingType.BAKERY)
        types.size shouldBe CivsRules.MAX_BUILDINGS
        val city = autonomyCity().copy(buildings = types.mapIndexed { index, type ->
            autonomyBuilding(type, phase = BuildingPhase.ACTIVE, occurrence = index)
        })
        val goal = requireNotNull(CivsAutonomy.nextGoal(city))
        goal.type shouldBe BuildingType.TOWN_HALL
        goal.targetLevel shouldBe 2
        CivsAutonomy.infrastructureDue(city, null) shouldBe true
    }

    test("the next-plan view projects only the accepted current construction without spending or mutating") {
        val beforeHouse = CivsAutonomy.baseProfile.takeWhile { it != BuildingType.HOUSE }
            .map { autonomyBuilding(it, phase = BuildingPhase.ACTIVE) }
        val hall = beforeHouse.single { it.type == BuildingType.TOWN_HALL }
        val upgradeCost = CivsAutonomy.cost(BuildingType.TOWN_HALL, 2)
        val house = autonomyBuilding(BuildingType.HOUSE, phase = BuildingPhase.CONSTRUCTING)
        val city = autonomyCity().copy(buildings = beforeHouse + house, stock = upgradeCost,
            construction = autonomyOrder(house, 65), autonomy = CivAutonomy(paused = true))
        val unchanged = autonomyRoundtrip(city)
        CivsAutonomy.nextGoal(city) shouldBe null
        CivsAutonomy.nextGoalAfterCurrent(city) shouldBe
            CivAutonomyGoal(BuildingType.TOWN_HALL, 2, hall.id, upgradeCost, Stock())
        city shouldBe unchanged
        CivsAutonomy.nextGoalAfterCurrent(city.copy(autonomy = null)) shouldBe null
        CivsAutonomy.nextGoalAfterCurrent(city.copy(pendingDeletion = CivDeletion(null))) shouldBe null
    }

    test("legacy cities remain personal and autonomous snapshots reject physical inventory and membership") {
        val city = autonomyCity()
        val personal = CivsRules.found(city.id, city.owner, city.name, city.worldId, city.center,
            city.radius, city.style, city.buildings.single(), 1_000)
        autonomyRoundtrip(personal).autonomy shouldBe null
        autonomyRoundtrip(city) shouldBe city
        city.stock shouldBe Stock(96, 96, 24)
        for (invalid in listOf(city.copy(inventory = CivInventory.starting(Stock())),
            city.copy(members = setOf(UUID.randomUUID())), city.copy(autonomy = CivAutonomy(recruitmentMinutes = 3)))) {
            autonomyReject("invalid-state") { CivsRules.validate(invalid) }
        }
        CivsMembership.participants(city) shouldBe emptySet()
        CivsMembership.participants(personal) shouldBe setOf(personal.owner)
    }

    test("one deterministic goal bootstraps the hut before the hall and reports exact shortages") {
        var city = autonomyCity()
        CivsAutonomy.nextGoal(city) shouldBe CivAutonomyGoal(BuildingType.BUILDER_HUT, 1, null, Stock(16, 8), Stock())
        val hut = autonomyBuilding(BuildingType.BUILDER_HUT)
        city = CivsRules.placeSite(city, city.owner, hut)
        CivsAutonomy.nextGoal(city)!!.buildingId shouldBe hut.id
        val active = city.copy(buildings = city.buildings.map { if (it.id == hut.id) it.copy(phase = BuildingPhase.ACTIVE) else it },
            stock = Stock(19, 10, 0))
        CivsAutonomy.nextGoal(active) shouldBe CivAutonomyGoal(BuildingType.FORESTER, 1, null, Stock(20, 12), Stock(1, 2))
        val quarry = autonomyBuilding(BuildingType.QUARRY)
        val queued = CivsRules.placeSite(active, active.owner, quarry)
        CivsAutonomy.nextGoal(queued)!!.buildingId shouldBe quarry.id
        CivsAutonomy.nextGoal(CivsAutonomy.setPaused(queued, true)) shouldBe null
        CivsAutonomy.cost(BuildingType.TOWN_HALL, 1) shouldBe Stock(32, 24, 4)
        CivsAutonomy.cost(BuildingType.BUILDER_HUT, 2) shouldBe Stock(64, 32)
    }

    test("captured construction charges complete stock once across retries restart and credited batches") {
        var city = autonomyImmigrants(autonomyCity())
        val hut = autonomyBuilding(BuildingType.BUILDER_HUT)
        city = CivsRules.placeSite(city, city.owner, hut)
        city = CivsRules.autoAssign(city, city.owner, 300_000)
        val plan = hut.copy(phase = BuildingPhase.CONSTRUCTING)
        val order = autonomyOrder(plan, 65)
        val before = city.stock
        city = CivsRules.reserveBuild(city, city.owner, plan, order)
        city.stock shouldBe before - Stock(16, 8)
        CivsRules.reserveBuild(city, city.owner, plan, order) shouldBe city
        city = autonomyRoundtrip(city)
        val worker = city.workers.first { it.assignment == hut.id }
        city = autonomyTrip(city, worker, worker.nextDeliveryAt)
        city.construction!!.workCredit shouldBe 64
        city.workers.first { it.id == worker.id }.nextDeliveryAt shouldBe worker.nextDeliveryAt + 2_000
        city.construction!!.payment shouldBe null
        CivsRules.reserveBuild(city, city.owner, plan, order) shouldBe city
        autonomyReject("stale-delivery") { autonomyTrip(city, worker, worker.nextDeliveryAt + 2_000) }
        city = autonomyRoundtrip(city)
        city = CivsRules.completeBatch(CivsRules.beginPlacement(city, city.owner, order.id), city.owner, order.id)
        city.construction!!.workDone shouldBe 1
        city.construction!!.workCredit shouldBe 63
        CivsRules.reserveBuild(city, city.owner, plan, order) shouldBe city
        val paused = CivsAutonomy.setPaused(city, true)
        autonomyReject("autonomy-paused") { autonomyTrip(paused, paused.workers.first(), 400_000) }
        city.stock shouldBe before - Stock(16, 8)
        city.workers.all { it.items == null && it.inventory == null && it.cargo == null } shouldBe true
        val unpaidPlayer = city.copy(autonomy = null, construction = city.construction!!.copy(workCredit = null))
        autonomyReject("invalid-state") { CivsRules.validate(unpaidPlayer) }
    }

    test("initial immigration is a durable five-admission budget and subsequent replacements consume food") {
        var city = autonomyImmigrants(autonomyCity())
        city.immigration!!.remaining shouldBe 0
        city = CivsRules.hurtResident(city, city.owner, city.workers.last().id, 100.0)
        CivsRules.immigrationDue(city, Long.MAX_VALUE) shouldBe false
        val before = city.stock
        city = CivsAutonomy.activeMinute(city)
        city.workers.size shouldBe 4
        city.autonomy!!.recruitmentMinutes shouldBe 1
        city = CivsAutonomy.activeMinute(autonomyRoundtrip(city))
        city.workers.size shouldBe 5
        city.stock shouldBe before.copy(food = before.food - 12)
        CivsAutonomy.activeMinute(city) shouldBe city
        val fresh = CivsAutonomy.setPaused(autonomyCity(), true)
        CivsRules.immigrationDue(fresh, Long.MAX_VALUE) shouldBe false
        autonomyReject("autonomy-paused") { CivsRules.immigrate(fresh, fresh.owner, UUID.randomUUID(), "Resident", Long.MAX_VALUE) }
    }

    test("active minutes and abstract food never feed remotely while observed meals consume carried bread") {
        val base = autonomyImmigrants(autonomyCity())
        val hungry = base.copy(stock = Stock(food = 2), workers = base.workers.map { it.copy(hunger = 14) })
        val minute = CivsAutonomy.activeMinute(hungry)
        minute.stock shouldBe hungry.stock
        minute.workers shouldBe hungry.workers
        minute.workers.forEach { CivsResidentLife.mealPlan(minute, it) shouldBe null }
        var fed = minute.copy(workers = minute.workers.mapIndexed { index, worker ->
            if (index < 2) worker.copy(items = List(CivsEquipment.SLOTS) { slot ->
                if (slot == 6) CivResidentItem("BREAD", 1) else null
            }) else worker
        })
        for (worker in fed.workers.take(2))
            fed = CivsResidentLife.finishMeal(fed, requireNotNull(CivsResidentLife.mealPlan(fed, worker)))
        fed.stock shouldBe hungry.stock
        fed.workers.map(CivsResidents::hunger) shouldBe listOf(20, 20, 14, 14, 14)
        fed.workers.all { CivsEquipment.slots(it).all { item -> item == null } && it.inventory == null } shouldBe true
        CivsAutonomy.activeMinute(fed) shouldBe fed
        val paused = CivsAutonomy.setPaused(hungry, true)
        CivsAutonomy.activeMinute(paused) shouldBe paused
        val noFood = base.copy(stock = Stock(), workers = base.workers.dropLast(1), autonomy = CivAutonomy(recruitmentMinutes = 1))
        val waiting = CivsAutonomy.activeMinute(noFood)
        waiting.workers shouldBe noFood.workers
        waiting.autonomy!!.recruitmentMinutes shouldBe 2
        CivsAutonomy.activeMinute(autonomyRoundtrip(waiting)) shouldBe waiting
    }

    test("essential jobs precede the guard and second producer slots") {
        val buildings = CivsAutonomy.baseProfile.map { autonomyBuilding(it, minOf(2, it.maxLevel), BuildingPhase.ACTIVE) }
        val hall = buildings.first { it.type == BuildingType.TOWN_HALL }
        val house = buildings.first { it.type == BuildingType.HOUSE }
        val workers = (0..7).map { index -> CivWorker(UUID(50, index.toLong()), "Resident $index", null,
            homeId = if (index < 5) hall.id else house.id, hunger = 20) }
        val city = CivsRules.validate(autonomyCity().copy(buildings = buildings, workers = workers,
            immigration = CivImmigration(0, 1_000)))
        val assigned = CivsRules.autoAssign(city, city.owner, 300_000)
        assigned.workers.map { worker -> assigned.building(worker.assignment!!)!!.type } shouldBe listOf(
            BuildingType.BUILDER_HUT, BuildingType.FORESTER, BuildingType.QUARRY, BuildingType.FARM,
            BuildingType.WAREHOUSE, BuildingType.TAVERN, BuildingType.GUARD_TOWER, BuildingType.FORESTER)
        CivsRules.slots(city, hall) shouldBe 0
        CivsRules.slots(city, buildings.first { it.type == BuildingType.WAREHOUSE }) shouldBe 2
        CivsRules.isBuilder(city, hall) shouldBe false
        CivsRules.autoAssign(assigned, city.owner, 400_000) shouldBe assigned
    }

    test("the last idle forester resumes paid farm construction without resetting its receipt or granting stock") {
        val city = autonomyLostBuilder()
        val worker = city.workers.single()
        val hut = city.buildings.first { it.type == BuildingType.BUILDER_HUT }
        city.stock shouldBe Stock(68, 48, 3)
        CivsAutonomy.activeMinute(city).workers shouldBe city.workers // Twelve food is still required.
        CivsRules.needsAutoAssignment(city) shouldBe true
        val assigned = CivsRules.autoAssign(autonomyRoundtrip(city), city.owner, worker.nextDeliveryAt)
        assigned.workers.single() shouldBe worker.copy(assignment = hut.id,
            nextDeliveryAt = worker.nextDeliveryAt + CivsRules.BUILDER_SESSION_INTERVAL)
        assigned.stock shouldBe city.stock
        assigned.construction shouldBe city.construction
        assigned.immigration shouldBe city.immigration
        assigned.autonomy shouldBe city.autonomy
        CivsRules.autoAssign(assigned, city.owner, 400_000) shouldBe assigned
        autonomyReject("stale-delivery") { autonomyTrip(assigned, worker, worker.nextDeliveryAt) }
    }

    test("the last builder staffs the completed farm and replacements still cost twelve earned food") {
        val unfinished = autonomyLostBuilder()
        val farm = unfinished.buildings.first { it.type == BuildingType.FARM }
        val hut = unfinished.buildings.first { it.type == BuildingType.BUILDER_HUT }
        val before = CivsRules.validate(unfinished.copy(construction = null,
            buildings = unfinished.buildings.map { if (it.id == farm.id) it.copy(phase = BuildingPhase.ACTIVE) else it },
            workers = listOf(unfinished.workers.single().copy(assignment = hut.id))))
        var city = CivsRules.autoAssign(before, before.owner, 300_000)
        city.workers.single().assignment shouldBe farm.id
        city.stock shouldBe before.stock
        city.workers.single().health shouldBe before.workers.single().health
        CivsRules.autoAssign(city, city.owner, 300_001) shouldBe city

        val warehouse = autonomyBuilding(BuildingType.WAREHOUSE, phase = BuildingPhase.CONSTRUCTING)
        val queued = CivsRules.reserveBuild(city, city.owner, warehouse, autonomyOrder(warehouse, 65))
        CivsRules.autoAssign(queued, queued.owner, 300_002) shouldBe queued // Do not pull the only farmer back before recruitment.
        repeat(3) {
            val worker = city.workers.single()
            city = autonomyTrip(city, worker, worker.nextDeliveryAt)
        }
        city.stock.food shouldBe CivsRules.RECRUIT_FOOD
        val recruited = CivsAutonomy.activeMinute(autonomyRoundtrip(city), nextId = { UUID(20, 1) })
        recruited.workers.size shouldBe 2
        recruited.workers.first().id shouldBe before.workers.single().id
        recruited.stock shouldBe city.stock.copy(food = 0)
        val staffed = CivsRules.autoAssign(recruited, recruited.owner, 600_000)
        staffed.workers.map { it.assignment } shouldBe listOf(farm.id, hut.id)
    }

    test("a staffed pending order leaves an idle forester available for the empty low food farm") {
        val unfinished = autonomyLostBuilder()
        val farm = unfinished.buildings.first { it.type == BuildingType.FARM }
        val hut = unfinished.buildings.first { it.type == BuildingType.BUILDER_HUT }
        val forester = unfinished.workers.single()
        val builder = forester.copy(id = UUID(21, 1), name = "Builder", assignment = hut.id, health = 20.0)
        val completedFarm = CivsRules.validate(unfinished.copy(construction = null, workers = listOf(builder, forester),
            buildings = unfinished.buildings.map { if (it.id == farm.id) it.copy(phase = BuildingPhase.ACTIVE) else it }))
        val warehouse = autonomyBuilding(BuildingType.WAREHOUSE, phase = BuildingPhase.CONSTRUCTING)
        val pending = CivsRules.reserveBuild(completedFarm, completedFarm.owner, warehouse, autonomyOrder(warehouse, 65))
        for (city in listOf(pending, CivsRules.pauseConstruction(pending, pending.owner, pending.construction!!.id, "world-changed"))) {
            CivsRules.needsAutoAssignment(city) shouldBe true
            val staffed = CivsRules.autoAssign(autonomyRoundtrip(city), city.owner, 400_000)
            staffed.workers.first() shouldBe builder
            staffed.workers.last().assignment shouldBe farm.id
            staffed.stock shouldBe city.stock
            staffed.construction shouldBe city.construction
            CivsRules.autoAssign(staffed, city.owner, 400_001) shouldBe staffed
        }
    }

    test("critical reassignment preserves personal jobs and waits for durable or runtime work to finish") {
        val city = autonomyLostBuilder()
        val worker = city.workers.single()
        val root = city.center.copy(y = city.center.y + 1)
        val centre = (15 shl 5) or 15
        val tree = CivForestryJob(UUID(30, 1), root, "OAK_SAPLING", listOf(root),
            listOf("minecraft:oak_log[axis=y]", "minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]"),
            listOf((1 shl 16) or (1 shl 10) or centre, centre), next = 1)
        // Personal captured batches carry native materials rather than the Auto fixed stock price.
        val personal = city.copy(autonomy = null, construction = city.construction!!.copy(cost = Stock()))
        for (blocked in listOf(personal,
            city.copy(autonomy = city.autonomy!!.copy(paused = true)),
            city.copy(pendingDeletion = CivDeletion(null)),
            city.copy(forestryJobs = mapOf(worker.assignment.toString() to tree)))) {
            CivsRules.needsAutoAssignment(blocked) shouldBe false
            if (blocked.pendingDeletion == null) CivsRules.autoAssign(autonomyRoundtrip(blocked), blocked.owner, 300_000) shouldBe blocked
        }
        CivsRules.needsAutoAssignment(city) { false } shouldBe false
        CivsRules.autoAssign(city, city.owner, 300_000) { false } shouldBe city
        CivsRules.needsAutoAssignment(city) { it == worker.id } shouldBe true
        val child = worker.copy(assignment = null, nextDeliveryAt = 0, childMinutes = 0,
            parentIds = setOf(UUID(40, 1), UUID(40, 2)))
        CivsRules.needsAutoAssignment(city.copy(workers = listOf(child))) shouldBe false
        val carrying = worker.copy(cargo = CivCargo(UUID(40, 3), UUID(40, 4), UUID(40, 4), UUID(40, 5),
            root, "BREAD", 1))
        CivsAutonomy.criticalAssignment(city.copy(workers = listOf(carrying))) { true } shouldBe null
    }

    test("five unique essential workers lend only the idle builder to an active tavern") {
        val city = autonomyTavernTown()
        val builder = city.workers.first()
        val tavern = city.buildings.first { it.type == BuildingType.TAVERN }
        CivsAutonomy.criticalAssignment(city) { true } shouldBe (builder.id to tavern.id)
        val staffed = CivsRules.autoAssign(autonomyRoundtrip(city), city.owner, 300_000)
        staffed.workers.first().assignment shouldBe tavern.id
        staffed.workers.drop(1) shouldBe city.workers.drop(1)
        staffed.stock shouldBe city.stock
        staffed.workers.size shouldBe 5
        val another = autonomyBuilding(BuildingType.TAVERN, phase = BuildingPhase.ACTIVE, occurrence = 1)
        CivsAutonomy.criticalAssignment(staffed.copy(buildings = staffed.buildings + another)) { true } shouldBe null
    }

    test("accepted queue head recovers the temporary tavernkeeper before a construction order exists") {
        val base = autonomyTavernTown()
        val hut = base.buildings.first { it.type == BuildingType.BUILDER_HUT }
        val tavern = base.buildings.first { it.type == BuildingType.TAVERN }
        val house = autonomyBuilding(BuildingType.HOUSE)
        val city = base.copy(buildings = base.buildings + house, constructionQueue = listOf(house.id),
            workers = base.workers.map { if (it.assignment == hut.id) it.copy(assignment = tavern.id) else it })
        CivsAutonomy.criticalAssignment(city) { true } shouldBe (city.workers.first().id to hut.id)
        val assigned = CivsRules.autoAssign(autonomyRoundtrip(city), city.owner, 300_000)
        assigned.workers.first().assignment shouldBe hut.id
        assigned.construction shouldBe null
        assigned.constructionQueue shouldBe city.constructionQueue
        assigned.stock shouldBe city.stock
        CivsAutonomy.criticalAssignment(assigned) { true } shouldBe null
    }

    test("accepted builder recovery prefers the safe tavernkeeper after either unique raw producer order") {
        val base = autonomyTavernTown()
        val hut = base.buildings.first { it.type == BuildingType.BUILDER_HUT }
        val tavern = base.buildings.first { it.type == BuildingType.TAVERN }
        val house = autonomyBuilding(BuildingType.HOUSE)
        val keeper = base.workers.first().copy(assignment = tavern.id)
        for (rawOrder in listOf(listOf(BuildingType.FORESTER, BuildingType.QUARRY),
            listOf(BuildingType.QUARRY, BuildingType.FORESTER))) {
            val city = base.copy(buildings = base.buildings + house, constructionQueue = listOf(house.id),
                workers = (listOf(keeper) + base.workers.drop(1)).sortedBy {
                    rawOrder.indexOf(it.assignment?.let(base::building)?.type).takeIf { index -> index >= 0 } ?: 2
                })
            CivsAutonomy.criticalAssignment(city) { true } shouldBe (keeper.id to hut.id)
            val assigned = CivsRules.autoAssign(autonomyRoundtrip(city), city.owner, 300_000)
            assigned.workers.first { it.id == keeper.id }.assignment shouldBe hut.id
            assigned.workers.filter { it.id != keeper.id } shouldBe city.workers.filter { it.id != keeper.id }
            assigned.stock shouldBe city.stock
            assigned.constructionQueue shouldBe city.constructionQueue
            val free = city.workers.first { it.assignment?.let(city::building)?.type == BuildingType.FARM }
            CivsAutonomy.criticalAssignment(city.copy(workers = city.workers.map {
                if (it.id == free.id) it.copy(assignment = null) else it
            })) { true } shouldBe (free.id to hut.id)
        }
    }

    test("accepted builder recovery waits for the blocked keeper without borrowing either last raw producer") {
        val base = autonomyTavernTown()
        val hut = base.buildings.first { it.type == BuildingType.BUILDER_HUT }
        val tavern = base.buildings.first { it.type == BuildingType.TAVERN }
        val house = autonomyBuilding(BuildingType.HOUSE)
        val keeper = base.workers.first().copy(assignment = tavern.id)
        for (rawOrder in listOf(listOf(BuildingType.FORESTER, BuildingType.QUARRY),
            listOf(BuildingType.QUARRY, BuildingType.FORESTER))) {
            val city = base.copy(buildings = base.buildings + house, constructionQueue = listOf(house.id),
                workers = (listOf(keeper) + base.workers.drop(1)).sortedBy {
                    rawOrder.indexOf(it.assignment?.let(base::building)?.type).takeIf { index -> index >= 0 } ?: 2
                })
            // Runtime guest approach and pending meal receipts reject this keeper until they drain.
            CivsAutonomy.criticalAssignment(city) { it != keeper.id } shouldBe null
            CivsRules.autoAssign(autonomyRoundtrip(city), city.owner, 300_000) { it != keeper.id } shouldBe city
            val emergency = city.copy(workers = city.workers.filterNot { it.id == keeper.id })
            CivsAutonomy.criticalAssignment(emergency) { true } shouldBe (emergency.workers.first().id to hut.id)
        }
    }

    test("temporary tavern staffing retains cargo receipts busy builders and each last essential worker") {
        val city = autonomyTavernTown()
        val builder = city.workers.first()
        val house = autonomyBuilding(BuildingType.HOUSE)
        val cargo = CivCargo(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            city.center, "BREAD", 1)
        for (blocked in listOf(
            city.copy(workers = city.workers.map { if (it.id == builder.id) it.copy(cargo = cargo) else it }),
            city.copy(workers = city.workers.map { if (it.id == builder.id) it.copy(pendingStock = Stock(1)) else it }),
            city.copy(workers = city.workers.map { if (it.id == builder.id) it.copy(hasCollectedItems = true) else it }),
            city.copy(buildings = city.buildings + house, constructionQueue = listOf(house.id)),
            city.copy(buildings = city.buildings + house, construction = autonomyOrder(house, 65)),
        )) CivsAutonomy.criticalAssignment(blocked) { true } shouldBe null
        CivsAutonomy.criticalAssignment(city) { it != builder.id } shouldBe null
        for (worker in city.workers.drop(1))
            CivsAutonomy.criticalAssignment(city.copy(workers = listOf(worker))) { true } shouldBe null
    }

    test("accepted production and forestry receipts sustain twelve buildings including the board and three houses without outside inputs") {
        var city = autonomyImmigrants(autonomyCity())
        var now = 300_000L
        val completed = mutableListOf<Pair<BuildingType, Int>>()
        val supplyAges = mutableMapOf<CivSupplyTask, Long>()
        var minutes = 0
        while (completed.size < 23 && CivsAutonomy.nextGoal(city) != null && minutes++ < 1_000) {
            val goal = requireNotNull(CivsAutonomy.nextGoal(city))
            if (goal.ready) {
                val building = goal.buildingId?.let(city::building)?.copy(level = goal.targetLevel,
                    schematicId = "autonomy/${goal.type.name.lowercase()}/${goal.targetLevel}", phase = BuildingPhase.CONSTRUCTING)
                    ?: autonomyBuilding(goal.type, occurrence = city.buildings.count { it.type == goal.type }).also { city = CivsRules.placeSite(city, city.owner, it) }
                        .copy(phase = BuildingPhase.CONSTRUCTING)
                city = CivsRules.enqueue(city, city.owner, building.id)
                city = CivsRules.autoAssign(city, city.owner, now)
                val order = autonomyOrder(building, 65)
                city = CivsRules.reserveBuild(city, city.owner, building, order)
                while (city.construction != null) {
                    if (city.construction!!.phase == ConstructionPhase.CONSTRUCTING) {
                        val builder = city.workers.first { it.assignment?.let(city::building)?.let { job -> CivsRules.isBuilder(city, job) } == true }
                        now = maxOf(now, builder.nextDeliveryAt)
                        city = autonomyTrip(city, builder, now)
                    }
                    city = CivsRules.completeBatch(CivsRules.beginPlacement(city, city.owner, order.id), city.owner, order.id)
                }
                completed += goal.type to goal.targetLevel
                city = autonomyRoundtrip(city)
            }
            now += 60_000
            city = CivsRules.autoAssign(city, city.owner, now)
            for (id in city.workers.map { it.id }) {
                val worker = city.workers.first { it.id == id }
                val job = worker.assignment?.let(city::building) ?: continue
                val resource = CivsRules.resource(job.type) ?: continue
                if (now >= worker.nextDeliveryAt && CivsRules.productionAvailable(city, job) &&
                    CivsAutonomousLogistics.room(city, resource) >= CivsRules.deliveryAmount(job)) city =
                    if (job.type == BuildingType.FORESTER) autonomyForestryReceipt(city, worker, now) else autonomyTrip(city, worker, now)
            }
            val sources = city.workers.filter { it.pendingStock != null }.mapNotNull { worker ->
                worker.assignment?.let(city::building)?.let { worker.id to it.entrance }
            }.toMap()
            val supply = CivsAutonomousLogistics.snapshot(city, emptyMap(), { null }, sources) { false }
            val deliveries = allocateCivSupplies(supply.detached(), supplyAges, now = now)
            deliveries.seen.forEach { supplyAges.putIfAbsent(it, now) }
            deliveries.served.forEach(supplyAges::remove)
            for ((worker, plan) in deliveries.plans) {
                city = CivsLogistics.pickup(city, worker, plan.cargo)
                city = CivsLogistics.unload(city, worker, plan.cargo.id, now)
            }
            city = CivsPopulation.advance(city, city.workers.filter { it.assignment != null }.mapTo(hashSetOf()) { it.id }, CivsNames::name)
            city = CivsAutonomy.activeMinute(city)
        }
        (minutes < 1_000) shouldBe true
        completed.filter { it.second == 1 }.take(CivsAutonomy.baseProfile.size).map { it.first } shouldBe CivsAutonomy.baseProfile
        completed.size shouldBe 23
        CivsAutonomy.nextGoal(city)!!.type shouldBe BuildingType.UNIVERSITY
        CivsAutonomy.nextGoal(city)!!.targetLevel shouldBe 1
        city.buildings.size shouldBe 12
        city.buildings.all { it.level == minOf(2, it.type.maxLevel) && it.phase == BuildingPhase.ACTIVE } shouldBe true
        city.workers.size shouldBe minOf(CivsRules.populationLimit(city), CivsRules.beds(city))
        city.inventory shouldBe null
        city.workers.all { it.items == null && it.inventory == null && it.cargo == null } shouldBe true
        Resource.entries.all { city.stock[it] >= 0 } shouldBe true
    }
})

private fun autonomyCity(): Settlement = CivsAutonomy.found(UUID.randomUUID(), UUID.randomUUID(), "Autonomous village",
    UUID.randomUUID(), CivPosition(0, 64, 0), 128, "medievaloak", autonomyBuilding(BuildingType.TOWN_HALL), 1_000)
    .copy(stock = CivsRules.STARTING_STOCK, inventory = null)

private fun autonomyBuilding(type: BuildingType, level: Int = 1, phase: BuildingPhase = BuildingPhase.SITE,
    occurrence: Int = 0): CivBuilding {
    val x = if (type == BuildingType.PLAN_BOARD) -16 else type.ordinal * 8; val z = occurrence * 12
    return CivBuilding(UUID(1 + occurrence.toLong(), type.ordinal.toLong()), type, level, CivPosition(x, 64, z), 0,
        "autonomy/${type.name.lowercase()}/$level", CivBox(CivPosition(x - 2, 62, z - 2), CivPosition(x + 2, 68, z + 2)),
        CivPosition(x, 64, z - 3), phase, CivPosition(x, 64, z))
}

private fun autonomyImmigrants(before: Settlement): Settlement {
    var city = before
    repeat(5) { index -> city = CivsRules.immigrate(city, city.owner, UUID(2, index.toLong()),
        "Resident $index", 31_000L + index * 60_000) }
    return city
}

private fun autonomyTavernTown(): Settlement {
    val types = listOf(BuildingType.BUILDER_HUT, BuildingType.FORESTER, BuildingType.QUARRY, BuildingType.FARM,
        BuildingType.WAREHOUSE, BuildingType.TAVERN)
    val buildings = types.map { autonomyBuilding(it, phase = BuildingPhase.ACTIVE) }
    val base = autonomyImmigrants(autonomyCity())
    return CivsRules.validate(base.copy(buildings = base.buildings + buildings,
        workers = base.workers.mapIndexed { index, worker -> worker.copy(assignment = buildings[index].id, nextDeliveryAt = 1) }))
}

private fun autonomyLostBuilder(): Settlement {
    val hut = autonomyBuilding(BuildingType.BUILDER_HUT, phase = BuildingPhase.ACTIVE)
    val forest = autonomyBuilding(BuildingType.FORESTER, phase = BuildingPhase.ACTIVE)
    val quarry = autonomyBuilding(BuildingType.QUARRY, phase = BuildingPhase.ACTIVE)
    val farm = autonomyBuilding(BuildingType.FARM, phase = BuildingPhase.CONSTRUCTING)
    val base = autonomyImmigrants(autonomyCity())
    val city = CivsRules.validate(base.copy(buildings = base.buildings + listOf(hut, forest, quarry),
        workers = listOf(base.workers.single { it.id == UUID(2, 0) }.copy(assignment = forest.id,
            nextDeliveryAt = 300_000, health = 1.0)), stock = Stock(92, 56, 3),
        autonomy = CivAutonomy(recruitmentMinutes = CivsAutonomy.RECRUITMENT_MINUTES)))
    val reserved = CivsRules.reserveBuild(city, city.owner, farm, autonomyOrder(farm, 287))
    return CivsRules.validate(reserved.copy(construction = reserved.construction!!.copy(workDone = 26, blocksPlaced = 26)))
}

private fun autonomyOrder(building: CivBuilding, rows: Int) = CivConstruction(UUID.randomUUID(), building.id, building.level,
    rows, 0, ConstructionPhase.CONSTRUCTING, CivsAutonomy.cost(building.type, building.level), plannedBuilding = building,
    batches = CivConstructionBatches(rows, 16, true), materials = mapOf("STONE_BRICKS" to 999L, "BOOK" to 20L),
    blocksRequired = rows, blocksPlaced = 0)

private fun autonomyTrip(city: Settlement, worker: CivWorker, now: Long): Settlement = CivsRules.deliver(city, city.owner,
    worker.id, requireNotNull(worker.assignment), worker.completedCycles, worker.nextDeliveryAt, now)

/** Accepted domain observation only; native growth and route arrival are separate platform checks. */
private fun autonomyForestryReceipt(city: Settlement, worker: CivWorker, now: Long): Settlement {
    val building = requireNotNull(worker.assignment?.let(city::building))
    val root = city.center.copy(y = city.center.y + 1)
    val centre = (15 shl 5) or 15
    val job = CivForestryJob(UUID.randomUUID(), root, "OAK_SAPLING", listOf(root),
        listOf("minecraft:oak_log[axis=y]", "minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]"),
        listOf((1 shl 16) or (5 shl 10) or centre) + (4 downTo 0).map { (it shl 10) or centre },
        seedDeferred = city.stock.wood == 0L)
    val work = CivWorldWork(worker.id, worker.completedCycles, building.id, root.copy(x = root.x - 1),
        job.cells.map { code -> CivPlanBlock(job.position(code), job.state(code),
            if (job.position(code) == root) "minecraft:oak_sapling[stage=0]" else "minecraft:air") },
        inputs = if (job.seedDeferred) emptyMap() else mapOf("OAK_SAPLING" to 1L), status = "felling-tree", focus = root,
        forestry = CivForestryProgress(job, job.cells.size, harvestedLogs = 5))
    return CivsRules.finishWorldWork(city, work, now)
}

private fun autonomyRoundtrip(city: Settlement): Settlement = CivsRules.validate(Gson().fromJson(Gson().toJson(city), Settlement::class.java))

private fun autonomyReject(reason: String, action: () -> Unit) {
    shouldThrow<CivsRejection>(action).reason shouldBe reason
}
