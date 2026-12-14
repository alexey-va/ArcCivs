package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.persistence.AtomicFileStore
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

class CivsCityPlansCacheTest : FunSpec({
    test("a full journal survey never returns a mixed set while cached and cold plans are deleted") {
        val queue = AccessProjectionExecutor()
        accessCacheFixture(storeExecutor = queue) { h ->
            val first = h.plans.first().id
            val warm = h.store.loadPlan(first)
            queue.runNext()
            warm.join() shouldBe h.plans.first()
            val survey = h.owner.loadAutonomousPlans(h.city)
            val deleted = h.plans.take(2).map { h.store.deletePlan(it.id) }
            while (queue.size > 0) queue.runNext()
            deleted.all { it.join() } shouldBe true
            val error = shouldThrow<CompletionException> { h.await(survey) }
            (error.cause as CivsRejection).reason shouldBe "stale-development"
            h.owner.forestryRoute(h.city.id) shouldBe emptySet()
            val fresh = h.owner.loadAutonomousPlans(h.city)
            while (queue.size > 0) queue.runNext()
            h.await(fresh) shouldBe h.plans.drop(2)
        }
    }

    test("an invalidated full survey does not outlive its owner or delay close behind unread plans") {
        for (operation in listOf("clear", "remove", "close")) {
            val queue = AccessProjectionExecutor()
            accessCacheFixture(storeExecutor = queue) { h ->
                val survey = h.owner.loadAutonomousPlans(h.city)
                when (operation) {
                    "clear" -> h.owner.clear()
                    "remove" -> h.owner.remove(h.city.id)
                    else -> {
                        h.lastTracked.completeExceptionally(CivsRejection("not-ready"))
                        survey.isCompletedExceptionally shouldBe true
                    }
                }
                while (queue.size > 0) queue.runNext()
                shouldThrow<CompletionException> { h.await(survey) }
                h.owner.forestryRoute(h.city.id) shouldBe emptySet()
            }
        }
    }

    test("a nineteen building survey reads only the three evicted plans and retains the paid network") {
        accessCacheFixture { h ->
            val homes = (1..14).map { index ->
                val x = -6 * index
                val building = h.city.buildings[1].copy(id = UUID(7, index.toLong()), type = BuildingType.HOUSE,
                    schematicId = "fixture/house1", anchor = CivPosition(x, 64, 2), entrance = CivPosition(x, 64, 0),
                    bounds = CivBox(CivPosition(x - 2, 64, 1), CivPosition(x + 2, 68, 4)))
                val blocks = (64..68).flatMap { y -> (1..4).flatMap { z -> (-2..2).map { dx ->
                    CivPlanBlock(CivPosition(x + dx, y, z), "minecraft:air", "minecraft:stone")
                } } }
                h.write(CivPlacementPlan(building.id, h.city.id, h.city.worldId, building.copy(phase = BuildingPhase.CONSTRUCTING),
                    blocks, terrain = CivTerraformPlan(CivBox(CivPosition(x - 2, 63, -2), CivPosition(2, 66, 4)),
                        emptyList(), (0 downTo x).map { CivPosition(it, 64, 0) }, 63, 0, 0)))
                building
            }
            h.city = h.city.copy(buildings = h.city.buildings + homes)
            val published = mutableListOf<CivRoadUpkeepNetwork>()
            every { h.maintenance.publish(any(), any()) } answers { published += secondArg<CivRoadUpkeepNetwork>() }
            h.countReads {
                fun survey() = h.await(h.owner.loadAutonomousPlans(h.city))
                val expected = survey()
                expected.map { it.id } shouldBe h.city.buildings.map { it.id }
                h.reads shouldBe 19
                val stats = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                stats.isThreadAllocatedMemoryEnabled = true
                val thread = Thread.currentThread().threadId()
                val start = stats.getThreadAllocatedBytes(thread)
                repeat(4) { survey() shouldBe expected }
                val allocated = stats.getThreadAllocatedBytes(thread) - start
                println("surveys=4 buildings=19 decodes=${h.reads - 19} allocated=$allocated networks=${published.distinctBy(System::identityHashCode).size}")
                h.reads shouldBe 19 + 4 * 3
                published.size shouldBe 5
                published.all { it === published.first() } shouldBe true
                val replacement = h.flattenedForesterPlan()
                h.store.savePlan(replacement).join()
                survey()[1] shouldBe replacement
                (published.last() === published.first()) shouldBe false
                h.store.deletePlan(replacement.id).join() shouldBe true
                survey().none { it.id == replacement.id } shouldBe true
            }
        }
    }

    test("five retained journals are decoded once for repeated access and nonstructural city changes") {
        accessCacheFixture { h -> h.countReads {
            val first = h.load()
            first.routes.size shouldBe 5
            h.reads shouldBe 5
            h.city = h.city.copy(stock = Stock(wood = 12), revision = 42,
                workers = listOf(CivWorker(UUID(0, 91), "Worker", h.city.buildings[1].id, completedCycles = 8)),
                buildings = h.city.buildings.map { if (it.type == BuildingType.QUARRY) it.copy(production = "STONE") else it })
            repeat(3) { h.load().routes shouldBe first.routes }
            h.reads shouldBe 5
            verify { h.maintenance.publish(h.city, any()) }
            val raw = h.await(h.owner.loadAutonomousPlans(h.city))
            raw.size shouldBe 5
            raw.map { it.blocks.single().after }.toSet() shouldBe setOf("minecraft:stone")
            h.reads shouldBe 5
        } }
    }

    test("retained access observes authority spatial adopted-plan override and capture identity changes") {
        for (change in listOf("owner", "world", "center", "radius", "building", "adopted-plan", "override", "warehouse-capture")) {
        accessCacheFixture { h -> h.countReads {
            h.load()
            val forester = h.city.buildings[1]
            h.city = when (change) {
                "owner" -> h.city.copy(owner = UUID(0, 92))
                "world" -> h.city.copy(worldId = UUID(0, 93))
                "center" -> h.city.copy(center = h.city.center.copy(z = 1))
                "radius" -> h.city.copy(radius = 95)
                "building" -> h.city.copy(buildings = h.city.buildings.map {
                    if (it.id == forester.id) it.copy(control = it.entrance.copy(z = 1)) else it })
                "adopted-plan" -> h.city.copy(autonomy = h.city.autonomy!!.copy(plan = CivSettlementPlan(1, 1, 48,
                    emptyList(), emptyMap(), emptyList(), listOf(CivBox(CivPosition(45, 64, 0), CivPosition(45, 66, 2))),
                    listOf(0))))
                "warehouse-capture" -> h.city.copy(buildings = h.city.buildings.map {
                    if (it.type == BuildingType.WAREHOUSE) it.copy(warehouseCaptureId = UUID(0, 94)) else it })
                else -> h.city.copy(roadRouteOverrides = mapOf(forester.id.toString() to CivRoadRouteOverride(
                    h.plans[1].terrain!!.route, h.plans[1].terrain!!.route.mapIndexed { index, p ->
                        if (index == 2) p.copy(y = 64) else p })))
            }
            if (change == "warehouse-capture") shouldThrow<CompletionException> { h.load() }
            else {
                val access = h.load()
                // The same validated source projections can derive a different current view without decoding again.
                h.reads shouldBe 5
                if (change == "override") access.routes.getValue(forester.id)[2].y shouldBe 64
                if (change == "adopted-plan") requireNotNull(CivsSettlementPlans.current(h.city))
            }
        } }
        }
    }

    test("capture save delete and reload attempts invalidate access even after failed acknowledgements") {
        for (attempt in listOf("save", "delete", "reload")) {
        accessCacheFixture { h -> h.countReads {
            h.load()
            val replacement = h.flattenedForesterPlan()
            when (attempt) {
                "save" -> {
                    every { anyConstructed<AtomicFileStore<Any>>().write(any()) } answers {
                        callOriginal()
                        throw IOException("lost acknowledgement after committed write")
                    }
                    shouldThrow<CompletionException> { h.store.savePlan(replacement).join() }
                }
                "delete" -> {
                    every { anyConstructed<AtomicFileStore<Any>>().deleteIfExists() } answers {
                        callOriginal()
                        throw IOException("lost acknowledgement after committed delete")
                    }
                    shouldThrow<CompletionException> { h.store.deletePlan(replacement.id).join() }
                }
                else -> {
                    h.write(replacement)
                    Files.createDirectories(h.root.resolve("cities"))
                    Files.writeString(h.root.resolve("cities/${h.city.id}.json"), "{")
                    shouldThrow<CompletionException> { h.store.load().join() }
                }
            }
            val access = h.load()
            if (attempt == "delete") access.routes.containsKey(replacement.building.id) shouldBe false
            else access.routes.getValue(replacement.building.id)[2].y shouldBe 64
        } }
        }
        val io = AccessProjectionExecutor()
        accessCacheFixture(storeExecutor = io) { h ->
            val initial = h.owner.loadAutonomousAccess(h.city)
            repeat(5) { io.runNext() }
            h.await(initial)
            val saving = h.store.savePlan(h.flattenedForesterPlan())
            val duringSave = h.owner.loadAutonomousAccess(h.city)
            repeat(5) { io.runLast() }
            h.await(duringSave).routes.getValue(h.city.buildings[1].id)[2].y shouldBe 65
            io.runNext()
            saving.join()
            val afterSave = h.owner.loadAutonomousAccess(h.city)
            repeat(5) { io.runNext() }
            h.await(afterSave).routes.getValue(h.city.buildings[1].id)[2].y shouldBe 64
        }
    }

    test("another city's capture changes preserve warm access and an owner move invalidates its old references") {
        accessCacheFixture { h ->
            val otherBuildings = h.city.buildings.map { it.copy(id = UUID(1, it.id.leastSignificantBits)) }
            val otherCity = h.city.copy(id = UUID(1, 81), owner = UUID(1, 82), buildings = otherBuildings)
            val otherPlans = h.plans.mapIndexed { index, plan -> plan.copy(id = otherBuildings[index].id,
                cityId = otherCity.id, building = otherBuildings[index].copy(phase = BuildingPhase.CONSTRUCTING)) }
            h.additionalCities[otherCity.id] = otherCity
            otherPlans.forEach(h::write)
            h.countReads {
                val first = h.load()
                h.load(otherCity)
                h.reads shouldBe 10
                val replacement = otherPlans[1].copy(terrain = otherPlans[1].terrain!!.copy(
                    route = otherPlans[1].terrain!!.route.map { it.copy(y = 64) }))
                h.store.savePlan(replacement).join()
                var before = h.reads
                val unchanged = h.load()
                println("retained-plan-unrelated-save reread_journals=${h.reads - before}")
                h.reads shouldBe before
                (unchanged === first) shouldBe true
                h.load(otherCity).routes.getValue(replacement.building.id)[2].y shouldBe 64

                h.store.deletePlan(replacement.id).join()
                before = h.reads
                (h.load() === first) shouldBe true
                h.reads shouldBe before
                h.load(otherCity).routes.containsKey(replacement.building.id) shouldBe false

                // Plan identity is the dependency: replacing its owner must invalidate the old city's view too.
                h.store.savePlan(h.flattenedForesterPlan().copy(cityId = otherCity.id)).join()
                h.load().routes.containsKey(h.city.buildings[1].id) shouldBe false
            }
        }
    }

    test("late retained-plan completions cannot republish after lifecycle or input changes") {
        for (change in listOf("clear", "remove", "capture", "adopted-plan")) {
        val queued = AccessProjectionExecutor()
        accessCacheFixture(queued) { h -> h.countReads {
            val pending = h.owner.loadAutonomousAccess(h.city)
            h.reads shouldBe 5
            when (change) {
                "clear" -> h.owner.clear()
                "remove" -> h.owner.remove(h.city.id)
                "capture" -> h.store.savePlan(h.flattenedForesterPlan()).join()
                else -> h.city = h.city.copy(autonomy = h.city.autonomy!!.copy(plan = CivSettlementPlan(1, 1, 48,
                    emptyList(), emptyMap(), emptyList(), listOf(CivBox(CivPosition(45, 64, 0), CivPosition(45, 66, 2))),
                    listOf(0))))
            }
            queued.runNext()
            val obsolete = h.await(pending)
            if (change in listOf("clear", "remove", "adopted-plan")) h.owner.forestryRoute(h.city.id) shouldBe emptySet()
            val before = h.reads
            val next = h.owner.loadAutonomousAccess(h.city)
            queued.size shouldBe 1
            queued.runNext()
            val access = h.await(next)
            (access === obsolete) shouldBe false
            h.reads shouldBe before
            if (change == "capture") access.routes.getValue(h.city.buildings[1].id)[2].y shouldBe 64
        } }
        }
    }

    test("recipe changes and queued upgrades refresh exact road proofs without rereading journals") {
        accessCacheFixture { h -> h.countReads {
            val published = mutableListOf<CivRoadUpkeepNetwork>()
            every { h.maintenance.publish(any(), any()) } answers { published += secondArg<CivRoadUpkeepNetwork>() }
            h.load()
            val base = h.city
            h.owner.refreshUpkeep(base, base.copy(revision = 42, stock = Stock(wood = 14))) shouldBe null
            val changed = base.copy(buildings = base.buildings.map {
                if (it.type == BuildingType.QUARRY) it.copy(production = "STONE") else it
            })
            civsSameBuildingLayout(base.buildings, changed.buildings) shouldBe true
            published.single().matches(changed) shouldBe false
            for (next in listOf(changed, changed.copy(constructionQueue = listOf(changed.buildings[1].id)), changed)) {
                val old = h.city
                h.city = next
                h.await(requireNotNull(h.owner.refreshUpkeep(old, next)))
                published.last().matches(next) shouldBe true
            }
            published.size shouldBe 4
            h.reads shouldBe 5
        } }
    }

    test("an upgrade queued during a recipe refresh publishes only the latest road proofs") {
        val queued = AccessProjectionExecutor()
        accessCacheFixture(queued) { h -> h.countReads {
            val published = mutableListOf<Settlement>()
            every { h.maintenance.publish(any(), any()) } answers {
                secondArg<CivRoadUpkeepNetwork>().matches(firstArg()) shouldBe true
                published += firstArg<Settlement>()
            }
            val base = h.city.copy(constructionQueue = listOf(h.city.buildings[1].id))
            h.city = base
            val initial = h.owner.loadAutonomousAccess(base)
            queued.runNext()
            h.await(initial)
            val changed = base.copy(buildings = base.buildings.map {
                if (it.type == BuildingType.QUARRY) it.copy(production = "STONE") else it
            })
            h.city = changed
            val first = requireNotNull(h.owner.refreshUpkeep(base, changed))
            h.city = changed.copy(constructionQueue = listOf(base.buildings[1].id, base.buildings[2].id))
            h.owner.refreshUpkeep(changed, h.city)
            queued.size shouldBe 1
            queued.runNext()
            h.tick()
            published shouldBe listOf(base)
            queued.size shouldBe 1
            queued.runNext()
            h.await(first)
            published shouldBe listOf(base, h.city)
            queued.size shouldBe 0
            // A structural invalidation owns the next load. An old completion must
            // neither resurrect the removed projection nor release the new request.
            val before = h.city
            h.city = before.copy(constructionQueue = null)
            val stale = requireNotNull(h.owner.refreshUpkeep(before, h.city))
            h.owner.clear()
            val empty = h.city
            h.city = base
            val fresh = requireNotNull(h.owner.refreshUpkeep(empty, base))
            queued.runNext()
            h.await(stale)
            h.owner.refreshUpkeep(empty, base) shouldBe null
            queued.size shouldBe 1
            queued.runNext()
            h.await(fresh)
            published shouldBe listOf(base, before, base)
            h.reads shouldBe 5
        } }
    }

    test("prepared hits republish the same network while construction queue and controls rebuild without reads") {
        val queued = AccessProjectionExecutor()
        accessCacheFixture(queued) { h -> h.countReads {
            val published = mutableListOf<CivRoadUpkeepNetwork>()
            every { h.maintenance.publish(any(), any()) } answers { published += secondArg<CivRoadUpkeepNetwork>() }
            val first = h.owner.loadAutonomousAccess(h.city)
            queued.runNext()
            h.await(first)
            val initial = published.single()
            repeat(4) { h.load() }
            queued.size shouldBe 0
            published.size shouldBe 5
            published.all { it === initial } shouldBe true
            h.reads shouldBe 5

            val base = h.city
            for (change in listOf("queue", "construction", "controls", "research", "style", "name")) {
                h.city = when (change) {
                    "queue" -> base.copy(constructionQueue = listOf(base.buildings[1].id))
                    "construction" -> base.copy(construction = CivConstruction(UUID(0, 901), base.buildings[1].id,
                        2, 10, 0, ConstructionPhase.CONSTRUCTING, Stock(),
                        plannedBuilding = base.buildings[1].copy(level = 2)))
                    "controls" -> base.copy(pendingControls = listOf(CivControlPlacement(base.buildings[1].id,
                        base.buildings[1].anchor, "minecraft:air")))
                    "research" -> base.copy(research = CivResearchState(setOf(CivResearchId.MATERIALS)))
                    "style" -> base.copy(style = "oak")
                    else -> base.copy(name = "Renamed")
                }
                val changing = h.owner.loadAutonomousAccess(h.city)
                queued.size shouldBe 1
                queued.runNext()
                h.await(changing)
                h.reads shouldBe 5
                (published.last() === initial) shouldBe false
            }
        } }
    }

    test("even already completed reads project only on the owning worker executor") {
        fun worker(name: String) = Executor { task -> Thread(task, name).apply { start(); join() } }
        accessCacheFixture(executor = worker("access-planning"), storeExecutor = worker("access-storage")) { h ->
            val threads = CopyOnWriteArrayList<String>()
            mockkObject(CivRetainedPlanSource.Companion)
            try {
                every { CivRetainedPlanSource.from(any()) } answers {
                    threads += Thread.currentThread().name
                    callOriginal()
                }
                h.load()
                threads.toList() shouldBe List(5) { "access-storage" }
                threads.clear()
                h.await(h.owner.loadAutonomousPlans(h.city))
                threads.toList() shouldBe List(5) { "access-planning" }
            } finally { unmockkObject(CivRetainedPlanSource.Companion) }
        }
    }

    test("a captured vegetation sweep loses plan authority after replacement deletion and reload") {
        accessCacheFixture { h -> h.countReads {
            val forester = h.plans[1]
            val first = h.await(h.owner.loadVegetationPlans(h.city))
            h.reads shouldBe 5
            first.plans shouldBe h.plans
            first.current() shouldBe true

            val replacement = h.flattenedForesterPlan()
            h.store.savePlan(replacement).join()
            first.current() shouldBe false
            val afterSave = h.await(h.owner.loadVegetationPlans(h.city))
            afterSave.plans.single { it.id == forester.id } shouldBe replacement

            h.store.deletePlan(forester.id).join() shouldBe true
            afterSave.current() shouldBe false
            val afterDelete = h.await(h.owner.loadVegetationPlans(h.city))
            afterDelete.plans shouldBe h.plans - forester

            h.write(forester)
            h.store.load().join()
            afterDelete.current() shouldBe false
            h.await(h.owner.loadVegetationPlans(h.city)).plans shouldBe first.plans
        } }
    }

    test("five cities retain compact sources outside the four full-plan slots with bounded warm allocation") {
        accessCacheFixture { h ->
            val cities = (0 until 5).map { index ->
                val buildings = h.city.buildings.map { it.copy(id = UUID(index + 1L, it.id.leastSignificantBits),
                    bounds = it.bounds.copy(max = it.bounds.max.copy(y = 114))) }
                val city = h.city.copy(id = UUID(51, index.toLong()), owner = UUID(52, index.toLong()), buildings = buildings,
                    workers = List(if (index < 3) 19 else 18) { worker ->
                        CivWorker(UUID(index + 61L, worker.toLong()), "Worker$worker", buildings[1].id)
                    })
                h.additionalCities[city.id] = city
                buildings.forEachIndexed { buildingIndex, building ->
                    val before = h.plans[buildingIndex]
                    val blocks = (64..113).flatMap { y -> (1..4).flatMap { z ->
                        (-2..2).map { x -> CivPlanBlock(CivPosition(building.anchor.x + x, y, z),
                            "minecraft:air", "minecraft:stone") }
                    } }
                    blocks.size shouldBe 1_000
                    h.write(before.copy(id = building.id, cityId = city.id, building = building.copy(phase = BuildingPhase.CONSTRUCTING), blocks = blocks))
                }
                city
            }
            h.city = cities.first()
            h.additionalCities.remove(h.city.id)
            cities.sumOf { it.workers.size } shouldBe 93
            h.countReads {
                val expected = cities.map { city -> h.load(city) }
                h.reads shouldBe 25
                val retained = h.retainedSources()
                retained.size shouldBe 25
                retained.all { it.infrastructureBlocks.isEmpty() } shouldBe true
                retained.all { it.pavement.isEmpty() && it.changedColumns.isEmpty() } shouldBe true
                repeat(5) { cities.forEachIndexed { index, city -> h.load(city) shouldBe expected[index] } }
                h.reads shouldBe 25

                val meter = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                require(meter.isThreadAllocatedMemorySupported)
                meter.isThreadAllocatedMemoryEnabled = true
                fun measured(action: () -> Unit): Long {
                    val before = meter.getThreadAllocatedBytes(Thread.currentThread().threadId())
                    action()
                    return meter.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before
                }
                val warm = measured { repeat(4) { cities.forEach { h.load(it) } } }
                h.reads shouldBe 25
                val full = measured { repeat(4) { cities.forEach { h.await(h.owner.loadAutonomousPlans(it)) } } }
                h.reads shouldBe 125
                (warm * 10 < full) shouldBe true
                println("retained-plan-allocation cities=5 workers=93 plans=25 blocks_per_plan=1000 requests=20 warm_bytes=$warm full_reload_bytes=$full warm_decodes=0 full_decodes=100")
                cities.forEach { h.owner.remove(it.id) }
                h.retainedSources() shouldBe emptyList()
            }
        }
    }
})

private fun accessCacheFixture(executor: Executor = Executor(Runnable::run),
    storeExecutor: Executor = Executor(Runnable::run), block: (AccessCacheFixture) -> Unit) {
    MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
        AccessCacheFixture(paper, executor, storeExecutor).use(block)
    }
}

private class AccessCacheFixture(private val paper: MockBukkitTestRuntime, executor: Executor, storeExecutor: Executor) : AutoCloseable {
    val root = Files.createTempDirectory("arc-civs-access-cache-")
    private val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("AccessProjectionCache")))
    val store = CivsStore(root, storeExecutor)
    var reads = 0
    var city: Settlement
    val plans: List<CivPlacementPlan>
    val additionalCities = linkedMapOf<UUID, Settlement>()
    lateinit var lastTracked: CompletableFuture<Any>
    val maintenance = mockk<CivsRoadMaintenance>(relaxed = true)
    val owner: CivsCityPlans

    init {
        val types = listOf(BuildingType.TOWN_HALL, BuildingType.FORESTER, BuildingType.QUARRY, BuildingType.FARM, BuildingType.WAREHOUSE)
        val buildings = types.mapIndexed { index, type ->
            val x = index * 10
            CivBuilding(UUID(0, index + 1L), type, 1, CivPosition(x, 64, 2), 0, "fixture/${type.name.lowercase()}1",
                CivBox(CivPosition(x - 2, 64, 1), CivPosition(x + 2, 68, 4)), CivPosition(x, 64, 0), BuildingPhase.ACTIVE)
        }
        city = Settlement(UUID(0, 81), UUID(0, 82), "Cache", UUID(0, 83), CivPosition(0, 64, 0),
            96, "fixture", Stock(), buildings, emptyList(), autonomy = CivAutonomy())
        plans = buildings.mapIndexed { index, building ->
            val route = (0..index * 10).map { x -> CivPosition(x, if (index == 1 && x == 2) 65 else 64, 0) }
            CivPlacementPlan(building.id, city.id, city.worldId, building.copy(phase = BuildingPhase.CONSTRUCTING),
                listOf(CivPlanBlock(building.anchor, "minecraft:air", "minecraft:stone")), terrain = CivTerraformPlan(
                    CivBox(CivPosition(-2, 63, -2), CivPosition(42, 66, 4)), emptyList(), route, 63, 0, 0))
        }
        plans.forEach(::write)
        val authority = mockk<CivsService>()
        every { authority.tracked<Any>() } answers { CompletableFuture<Any>().also { lastTracked = it } }
        val records = CivsCityRecords({ additionalCities + (city.id to city) }, emptySet(), emptySet(), { false }, { false }, { null }, { 0L }, { 0 })
        owner = CivsCityPlans(authority, records, tasks, store, executor, maintenance)
    }

    fun flattenedForesterPlan() = plans[1].copy(terrain = plans[1].terrain!!.copy(
        route = plans[1].terrain!!.route.map { it.copy(y = 64) }))

    fun write(plan: CivPlacementPlan) {
        val file = root.resolve("plans/${plan.id}.json")
        Files.createDirectories(file.parent)
        Files.writeString(file, Gson().toJson(mapOf("schemaVersion" to CivsStore.SCHEMA_VERSION, "plan" to plan)))
    }

    fun countReads(block: () -> Unit) = mockkConstructor(AtomicFileStore::class) {
        every { anyConstructed<AtomicFileStore<Any>>().loadOrNull() } answers { reads++; callOriginal() }
        block()
    }

    fun load(city: Settlement = this.city) = await(owner.loadAutonomousAccess(city))
    fun tick() = paper.performTicks(2)
    fun retainedSources(): List<CivRetainedPlanSource> {
        val values = owner.javaClass.getDeclaredField("retainedSources").also { it.isAccessible = true }.get(owner) as Map<*, *>
        return values.values.flatMap { entry ->
            @Suppress("UNCHECKED_CAST")
            (entry!!.javaClass.getDeclaredField("sources").also { it.isAccessible = true }.get(entry) as List<CivRetainedPlanSource>)
        }
    }
    fun <T> await(future: CompletableFuture<T>): T {
        repeat(10) { if (future.isDone) return future.join(); paper.performTicks(1) }
        error("Retained access did not complete on its owner")
    }

    override fun close() { tasks.close(); store.close(); root.toFile().deleteRecursively() }
}

private class AccessProjectionExecutor : Executor {
    private val pending = ArrayDeque<Runnable>()
    val size get() = pending.size
    override fun execute(command: Runnable) { pending.addLast(command) }
    fun runNext() = pending.removeFirst().run()
    fun runLast() = pending.removeLast().run()
}
