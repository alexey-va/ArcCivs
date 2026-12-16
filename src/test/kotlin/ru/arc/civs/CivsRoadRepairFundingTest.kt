package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor
import org.bukkit.Bukkit
import org.bukkit.Material
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation

class CivsRoadRepairFundingTest : FunSpec({
    test("loose stone in two builder bags is not a joint payment for one road receipt") {
        val (base, _) = groundStreet(0)
        val town = splitStoneTown(base)
        val hut = requireNotNull(town.workers.first().assignment)
        fun possible(stock: Long) = CivsRoadMaintenance.paymentPossible(town,
            supplyObservation(town, mapOf(hut to mapOf("COBBLESTONE" to stock))), 11)
        possible(5) shouldBe true
        CivsRoadMaintenance.paymentPossible(town, supplyObservation(town), 6) shouldBe true
        possible(4) shouldBe false
        possible(0) shouldBe false
        CivsRoadMaintenance.paymentPossible(town, null, 11) shouldBe null
    }

    test("the upper bound still includes a supplier whose personal surplus can reach a builder") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use {
                val (base, _) = groundStreet(0)
                val town = splitStoneTown(base)
                val hall = town.buildings.first { it.type == BuildingType.TOWN_HALL }
                val supplier = town.workers.first().copy(assignment = hall.id)
                val mixed = CivsRules.validate(town.copy(workers = listOf(supplier, town.workers.last())))
                CivsLogistics.workerExcess(mixed, supplier)["COBBLESTONE"] shouldBe 5L
                CivsRoadMaintenance.paymentPossible(mixed, supplyObservation(mixed), 11) shouldBe true
            }
        }
    }

    test("a storekeeper's private bag and a miner's work reserve cannot finance a road") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use {
                val town = splitStoneTown(groundStreet(0).first)
                for (type in listOf(BuildingType.WAREHOUSE, BuildingType.QUARRY)) {
                    val station = town.buildings.first { it.type == BuildingType.TOWN_HALL }.copy(
                        id = UUID(0, 51), type = type, level = 1, anchor = CivPosition(40, 64, -4),
                        control = CivPosition(40, 64, -3), entrance = CivPosition(40, 65, 0),
                        bounds = CivBox(CivPosition(36, 64, -8), CivPosition(44, 72, -1)))
                    val vacant = CivsRules.validate(town.copy(buildings = town.buildings + station))
                    val mixed = CivsRules.assign(vacant, vacant.owner, town.workers.first().id, station.id, 0L)
                    CivsLogistics.workerExcess(mixed, mixed.workers.first()) shouldBe emptyMap()
                    CivsRoadMaintenance.paymentPossible(mixed, supplyObservation(mixed), 11) shouldBe false
                    CivsRoadMaintenance.paymentPossible(mixed, supplyObservation(mixed), 6) shouldBe true
                }
            }
        }
    }

    test("an unaffordable cut releases development and a delivery funds the same repair") {
        exerciseCut(waiting = false)
    }

    test("a spare builder finishes a torn paid crest from surplus alone while the order waits for logs") {
        exerciseCut(allowWaiting = true)
    }

    test("construction keeps its last stone even when this row only requires logs") {
        exerciseCut(amounts = listOf(41, 10))
    }

    test("the city cannot combine builder bags or use the unavailable builder") {
        exerciseCut(amounts = listOf(6, 5), reserve = 0)
        exerciseCut(unavailable = true)
        exerciseCut(amounts = listOf(64))
    }

    test("neither an intact paid crest nor a new proposal can start in a construction pause") {
        exerciseCut(split = false)
        exerciseCut(split = false, fresh = true)
    }

    test("the whole repair avoids the site including a completed lane and the approach") {
        exerciseCut(overlap = 0 to 5)
        exerciseCut(overlap = 1 to 7)
        exerciseCut(overlap = 0 to 9)
    }
})

private fun exerciseCut(waiting: Boolean = true, allowWaiting: Boolean = false,
    amounts: List<Int> = if (waiting) listOf(42, 10) else listOf(5, 6), reserve: Long = 41,
    split: Boolean = true, fresh: Boolean = false, unavailable: Boolean = false, overlap: Pair<Int, Int>? = null) {
    failOnUnsupportedMockBukkitOperation {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("split-stone", ground = Material.DIRT, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
                    roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            for (x in -1..0) for (z in -1..1) world.loadChunk(x, z)
            val (base, saved) = groundStreet(0, world.uid)
            val flat = requireNotNull(saved.terrain).route
            val route = flat.map { if (it.z in 5..8) it.copy(y = 66) else it }
            val repair = CivRoadRouteOverride(route, flat)
            val building = saved.building.copy(id = UUID(0, 10), phase = BuildingPhase.CONSTRUCTING,
                anchor = CivPosition(21, 64, -21), entrance = CivPosition(21, 65, -22),
                bounds = CivBox(CivPosition(19, 63, -21), CivPosition(25, 82, -14)))
            val order = CivConstruction(UUID(0, 11), building.id, 1, 629, 188, ConstructionPhase.WAITING_MATERIALS,
                Stock(), plannedBuilding = building, batches = CivConstructionBatches(629, 16, true),
                materials = mapOf("COBBLESTONE" to reserve, "SPRUCE_LOG" to 1L).filterValues { it > 0 },
                payment = CivConstructionPayment(awaiting = mapOf("SPRUCE_LOG" to 1)), blocksPlaced = 665, blocksRequired = 1573)
            val town = splitStoneTown(base, amounts)
            val city = CivsRules.validate(town.copy(buildings = if (waiting) town.buildings + building else town.buildings,
                construction = order.takeIf { waiting },
                roadRouteOverrides = if (fresh) null else mapOf(saved.building.id.toString() to repair)))
            val orderPlan = saved.copy(id = order.id, building = building, terrain = requireNotNull(saved.terrain).copy(
                bounds = building.bounds, blocks = emptyList(), route = listOf(building.entrance)))
            val initial = civsConstructionSite(orderPlan)
            val site = if (overlap == null) initial else initial.copy(approachColumns = initial.approachColumns +
                civsTerrainKey(overlap.first, overlap.second))
            val profile = CivsAutonomousTerraform.roadProfile(route)
            val caps = profile.values.map { CivPlanBlock(it, "minecraft:dirt", "minecraft:coarse_dirt") }
            val plan = saved.copy(terrain = requireNotNull(saved.terrain).copy(route = route, blocks = caps))
            for (x in -3..3) for (z in -1..18) world.getBlockAt(x, 64, z).type = Material.GRASS_BLOCK
            for (p in profile.values) {
                if (p.y == 65) world.getBlockAt(p.x, 64, p.z).type = Material.DIRT
                val surface = when (p.z) {
                    5 -> CivsSettlementLayout.pathStair(city.style, 0, -1)
                    8 -> CivsSettlementLayout.pathStair(city.style, 0, 1)
                    6, 7 -> "minecraft:coarse_dirt"
                    else -> "minecraft:dirt_path"
                }
                world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(surface), false)
            }
            if (split) {
                world.getBlockAt(0, 65, 5).type = Material.AIR
                world.getBlockAt(0, 64, 5).type = Material.DIRT_PATH
            }
            val plugin = paper.createSimplePlugin("SplitStone")
            LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
                CivsWorld(plugin, tasks, { 0L }) { listOf(city) }.use repair@{ access ->
                    var tick = 0
                    var observation: CivSupplySnapshot? = null
                    val roads = CivsRoadMaintenance(access, constructionSite = { _, _ -> site },
                        paymentPossible = { current, cost -> CivsRoadMaintenance.paymentPossible(current, observation, cost) }) { tick }
                    val network = CivsRoadMaintenance.prepare(city, listOf(plan))
                    roads.publish(city, network)
                    val work = if (!waiting) {
                        val bill = mapOf("COBBLESTONE" to 11L)
                        val first = requireNotNull(roads.plan(city, city.workers.first()))
                        first.upkeep?.stairRow?.levelCut shouldBe true
                        first.inputs shouldBe bill
                        city.workers.none { CivsEquipment.inputsReady(it, bill, emptyMap()) } shouldBe true
                        roads.admitDevelopment(city) shouldBe false // A missing stock observation is not a veto.
                        observation = supplyObservation(city)
                        val released = (1..80).any {
                            tick += 20
                            city.workers.forEach { worker -> roads.plan(city, worker) }
                            roads.backfillSurfaces(city)
                            roads.admitDevelopment(city)
                        }
                        released shouldBe true
                        roads.requirements(city) shouldBe emptyMap()
                        city.workers.map { CivsEquipment.usableCount(it, "COBBLESTONE") } shouldBe listOf(5, 6)
                        world.getBlockAt(-1, 65, 5).type.name.endsWith("_STAIRS") shouldBe true
                        roads.developmentFinished(city.id)
                        val builder = city.workers.last()
                        val hut = requireNotNull(city.building(requireNotNull(builder.assignment)))
                        observation = supplyObservation(city, mapOf(hut.id to mapOf("COBBLESTONE" to 5L)))
                        val work = (1..80).firstNotNullOf { tick += 20; roads.plan(city, builder) }
                        work.upkeep?.floor shouldBe first.upkeep?.floor
                        work.changes shouldBe first.changes
                        work.storageInputs(builder) shouldBe mapOf("COBBLESTONE" to 5L)
                        val debit = CivInventorySlotChange(requireNotNull(hut.control), "BARREL", 0, CivPlainItem("COBBLESTONE", 5), null)
                        val after = CivsRoadMaintenance.complete(city, work, 3_000, nativePaid = true)
                        CivRoadUpkeepReceipt(builder, city.stock, work, 3_000).validated(after, listOf(debit))
                        after.workers.map { CivsEquipment.usableCount(it, "COBBLESTONE") } shouldBe listOf(5, 0)
                        work
                    } else {
                        val work = (1..80).firstNotNullOfOrNull {
                            tick += 20
                            val pick = city.workers.firstNotNullOfOrNull { roads.plan(city, it) }
                            roads.backfillSurfaces(city) { !unavailable || it != city.workers.first().id }
                            pick
                        }
                        if (!allowWaiting) {
                            work shouldBe null
                            return@repair
                        }
                        val builder = city.workers.first()
                        requireNotNull(work)
                        val target = requireNotNull(work.upkeep)
                        target.routeOverride shouldBe null
                        target.stairRow?.levelCut shouldBe true
                        target.waitingBatch shouldBe CivRoadWaitingBatch(order.id, order.workDone)
                        work.inputs shouldBe mapOf("COBBLESTONE" to 11L)
                        work.workerId shouldBe builder.id
                        site.outside(work) shouldBe true
                        roads.waitingInputsReady(city, builder) shouldBe true
                        roads.requirements(city) shouldBe emptyMap()
                        network.stairRows?.at(target.floor) shouldBe target.copy(waitingBatch = null)
                        val after = CivsRoadMaintenance.complete(city, work, 3_000)
                        after.workers.map { CivsEquipment.usableCount(it, "COBBLESTONE") } shouldBe listOf(31, 10)
                        after.construction shouldBe order
                        after.roadRouteOverrides shouldBe city.roadRouteOverrides
                        val receipt = CivRoadUpkeepReceipt(builder, city.stock, work, 3_000)
                        val gson = Gson()
                        val restored = gson.fromJson(gson.toJson(receipt.detached()), CivRoadUpkeepReceipt::class.java)
                        restored.validated(after)
                        val tx = CivInventoryTransaction(UUID(0, 22), city.id, city.revision, after, emptyList(),
                            worldChanges = work.changes, upkeep = restored).validated()
                        val replay = gson.fromJson(gson.toJson(tx), CivInventoryTransaction::class.java).validated()
                        replay shouldBe tx
                        val increased = city.copy(construction = order.copy(materials = mapOf("COBBLESTONE" to 42L, "SPRUCE_LOG" to 1L)))
                        shouldThrow<IllegalArgumentException> { CivsRoadMaintenance.complete(increased, work, 3_000) }
                        val moved = city.copy(construction = order.copy(workDone = order.workDone + 1))
                        shouldThrow<IllegalArgumentException> { CivsRoadMaintenance.complete(moved, work, 3_000) }
                        val stoneDue = city.copy(construction = order.copy(payment = CivConstructionPayment(awaiting = mapOf("COBBLESTONE" to 1))))
                        shouldThrow<IllegalArgumentException> { CivsRoadMaintenance.complete(stoneDue, work, 3_000) }
                        val store = mockk<CivsStore>()
                        val checks = LifecycleTaskScope(TestTaskScheduler())
                        every { store.loadPlan(order.id) } returns CompletableFuture.completedFuture(orderPlan)
                        val runtime = CivsConstructionRuntime(mockk(), checks, mockk(), mockk(), store, Executor(Runnable::run),
                            mockk(), mockk(), mockk(), mockk(), { mapOf(city.id to city) }, emptySet(), emptySet(), { true },
                            { false }, { true }, mockk(), mockk(), mockk(), mockk(), {}, { 0L })
                        try {
                            runtime.verifyRoadSite(replay).join()
                            runtime.resetSites()
                            val t = requireNotNull(orderPlan.terrain)
                            val blocker = CivPlanBlock(CivPosition(0, 64, 5), "minecraft:dirt", "minecraft:coarse_dirt")
                            val revised = orderPlan.copy(terrain = t.copy(blocks = listOf(blocker)))
                            civsConstructionSite(revised).outside(work) shouldBe true
                            every { store.loadPlan(order.id) } returns CompletableFuture.completedFuture(revised)
                            shouldThrow<CompletionException> { runtime.verifyRoadSite(replay).join() }.cause!!.javaClass shouldBe IllegalArgumentException::class.java
                        } finally {
                            checks.close()
                        }
                        restored.work
                    }
                    access.validateRoadUpkeep(city, work)
                    for ((p, _, finish) in work.changes)
                        world.getBlockAt(p.x, p.y, p.z).setBlockData(Bukkit.createBlockData(finish), false)
                    access.validateRoadUpkeep(city, work)
                    access.roadUpkeepPending(city, work) shouldBe false
                    for (x in -1..1) {
                        val lane = (4..9).map { CivPosition(x, 65, it) }
                        (roadHalfStepWalk(world, lane) != null && roadHalfStepWalk(world, lane.reversed()) != null) shouldBe true
                    }
                }
            }
        }
    }
}

private fun splitStoneTown(base: Settlement, amounts: List<Int> = listOf(5, 6)): Settlement {
    val buildings = base.buildings.map {
        if (it.type == BuildingType.BUILDER_HUT || it.type == BuildingType.TOWN_HALL) it.copy(level = 3, control = it.anchor)
        else it
    }
    val workers = amounts.mapIndexed { i, amount ->
        val worker = base.workers.single().copy(id = UUID(414, i + 1L), name = "Builder $i")
        CivsEquipment.replace(worker, List(CivsEquipment.SLOTS) {
            if (it == CivsEquipment.BAG) CivResidentItem("COBBLESTONE", amount) else null
        })
    }
    return CivsRules.validate(base.copy(buildings = buildings, workers = workers))
}
