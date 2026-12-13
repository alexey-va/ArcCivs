package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Material
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.api.ArcSchematicBlock
import ru.arc.paper.api.ArcSchematicContentPolicy
import ru.arc.paper.api.ArcSchematicException
import ru.arc.paper.api.ArcSchematicFailure
import ru.arc.paper.api.ArcSchematicMutationResult
import ru.arc.paper.api.ArcSchematicOperation
import ru.arc.paper.api.ArcSchematicPasteTarget
import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.paper.api.ArcSchematicTransform
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.function.BooleanSupplier
import java.util.function.Consumer

private enum class CaptureReload { NONE, PLAN, CORE_SOURCE }

class CivsConstructionSchedulingTest : FunSpec({
    for (reload in CaptureReload.entries) test("consecutive rows check the file and world and reuse only identical inputs, reload=$reload") {
        MockBukkitTestRuntime.open().use { paper ->
            ConstructionSchedulingFixture(paper).use { h ->
                val city = h.addCity(1, workCredit = 2)
                h.pulse()
                val id = h.order(city).id
                when (reload) {
                    CaptureReload.NONE -> Unit
                    CaptureReload.PLAN -> {
                        val readback = requireNotNull(h.store.loadPlan(id).join()).copy()
                        every { h.store.loadPlan(id) } returns CompletableFuture.completedFuture(readback)
                    }
                    CaptureReload.CORE_SOURCE -> h.installCapture(id)
                }
                h.pastes.getValue(city).single().completion.complete(ArcSchematicMutationResult(1, 0, false))
                h.tick()
                h.order(city).workDone shouldBe 1
                h.order(city).payment?.reservedBatch shouldBe 1
                h.validations shouldBe listOf(city, city)
                h.payments shouldBe listOf(city)
                h.pastes.getValue(city).size shouldBe 2
                verify(exactly = 2) { h.captured.loadVerified(id.toString(), "a".repeat(64),
                    ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES) }
                verify(exactly = if (reload == CaptureReload.NONE) 1 else 2) { h.captured.transform(any(), any()) }
            }
        }
    }

    for (replaceFile in listOf(true, false)) test("a changed ${if (replaceFile) "file" else "plan"} stops the next row before payment") {
        MockBukkitTestRuntime.open().use { paper ->
            ConstructionSchedulingFixture(paper).use { h ->
                val city = h.addCity(1, workCredit = 2)
                h.pulse()
                val id = h.order(city).id
                if (replaceFile) {
                    every { h.captured.loadVerified(id.toString(), "a".repeat(64),
                        ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES) } returns CompletableFuture.failedFuture(
                        ArcSchematicException(ArcSchematicFailure.HASH_MISMATCH, "Changed capture"))
                } else {
                    val plan = requireNotNull(h.store.loadPlan(id).join())
                    val changed = plan.copy(blocks = listOf(plan.blocks.first(), plan.blocks.last().copy(after = "minecraft:dirt")))
                    every { h.store.loadPlan(id) } returns CompletableFuture.completedFuture(changed)
                }
                h.pastes.getValue(city).single().completion.complete(ArcSchematicMutationResult(1, 0, false))
                h.tick()
                h.order(city).phase shouldBe ConstructionPhase.PAUSED
                h.order(city).failure shouldBe if (replaceFile) "placement-failed" else "invalid-plan"
                h.order(city).workDone shouldBe 1
                h.order(city).payment?.reservedBatch shouldBe null
                h.validations shouldBe listOf(city)
                h.payments shouldBe emptyList()
                h.pastes.getValue(city).size shouldBe 1
                verify(exactly = 2) { h.captured.loadVerified(id.toString(), "a".repeat(64),
                    ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES) }
                verify(exactly = if (replaceFile) 1 else 2) { h.captured.transform(any(), any()) }
            }
        }
    }

    test("builder waits yield both native slots only after acknowledgement and resume the same paid row") {
        MockBukkitTestRuntime.open().use { paper ->
            ConstructionSchedulingFixture(paper).use { h ->
                var planScans = 0
                val first = h.addCity(1, capturedBlocks = { cells ->
                    object : AbstractList<CivPlanBlock>() {
                        override val size get() = cells.size
                        override fun get(index: Int) = cells[index]
                        override fun iterator(): Iterator<CivPlanBlock> {
                            planScans++
                            return cells.iterator()
                        }
                    }
                })
                val second = h.addCity(2, terrain = true)
                h.arrived += first
                h.pulse()
                h.runtime.activeCount shouldBe 2
                val initialPlanScans = planScans
                (initialPlanScans > 0) shouldBe true
                val firstPaste = h.pastes.getValue(first).single()
                firstPaste.ready.asBoolean shouldBe true
                firstPaste.write()
                h.arrived -= first
                h.tick()
                firstPaste.ready.asBoolean shouldBe false
                val terrace = h.terrain.getValue(second)
                terrace.first() shouldBe false
                val anchor = requireNotNull(h.order(second).plannedBuilding).anchor
                val earth = anchor.copy(x = anchor.x - 1, y = anchor.y - 1)
                h.runtime.holdsAccessRepairCell(second, earth) shouldBe true
                h.runtime.holdsAccessRepairCell(second, earth.copy(z = earth.z + 1)) shouldBe false
                val waiting = h.addCity(3, paid = false)
                h.arrived += waiting

                h.time += 29_999
                h.pulse()
                firstPaste.cancellations shouldBe 0
                terrace.second.isDone shouldBe false
                h.runtime.isPlacing(waiting) shouldBe false

                h.time++
                h.pulse()
                firstPaste.cancellations shouldBe 1
                firstPaste.ready.asBoolean shouldBe false
                terrace.second.isCancelled shouldBe true
                h.runtime.isPlacing(first) shouldBe true
                h.order(second).phase shouldBe ConstructionPhase.PLACING
                h.order(second).payment?.reservedBatch shouldBe 0
                h.pulse()
                h.runtime.activeCount shouldBe 2
                h.payments shouldBe listOf(waiting)

                firstPaste.completion.complete(ArcSchematicMutationResult(1, 0, true))
                h.tick()
                h.runtime.isPlacing(first) shouldBe false
                h.order(first).phase shouldBe ConstructionPhase.PLACING
                h.order(first).workDone shouldBe 0
                h.order(first).payment?.reservedBatch shouldBe 0
                h.block(first) shouldBe Material.STONE
                repeat(3) { h.time += 5_000; h.pulse() }
                h.pastes.getValue(first).size shouldBe 1

                h.arrived += first
                h.time += 5_000
                h.pulse()
                h.runtime.activeCount shouldBe 2
                val resumed = h.pastes.getValue(first).last()
                resumed.ready.asBoolean shouldBe true
                h.validations.count { it == first } shouldBe 2
                planScans shouldBe initialPlanScans
                resumed.write() // The retained native cell is already correct on the resumed capture.
                resumed.completion.complete(ArcSchematicMutationResult(0, 1, false))
                h.tick()
                h.order(first).workDone shouldBe 1
                h.order(first).blocksPlaced shouldBe 1
                h.order(first).payment?.reservedBatch shouldBe null
                h.payments shouldBe listOf(waiting)
                h.block(first) shouldBe Material.STONE
                h.nativeWrites shouldBe listOf(first)

                h.arrived += second
                h.time += 5_000
                h.pulse()
                val resumedTerrace = h.terrain.getValue(second)
                (resumedTerrace.second !== terrace.second) shouldBe true
                resumedTerrace.first() shouldBe true
                resumedTerrace.second.complete(Unit)
                h.tick()
                h.order(second).workDone shouldBe 1
                h.order(second).payment?.reservedBatch shouldBe null
                h.payments shouldBe listOf(waiting)
            }
        }
    }

    test("pausing two active towns yields their paid rows only after each native operation stops") {
        MockBukkitTestRuntime.open().use { paper ->
            ConstructionSchedulingFixture(paper).use { h ->
                val first = h.addCity(1)
                val second = h.addCity(2, terrain = true)
                h.arrived.addAll(listOf(first, second))
                h.pulse()
                val paste = h.pastes.getValue(first).single()
                paste.write()
                val earth = h.terrain.getValue(second)
                earth.first() shouldBe true
                val pausedFirst = h.setPaused(first, true)
                val pausedSecond = h.setPaused(second, true)
                val third = h.addCity(3, paid = false)
                h.arrived += third
                paste.ready.asBoolean shouldBe false
                earth.first() shouldBe false

                h.pulse()
                paste.cancellations shouldBe 1
                h.runtime.isPlacing(first) shouldBe true
                earth.second.isCancelled shouldBe true
                h.runtime.isPlacing(second) shouldBe false
                h.runtime.isPlacing(third) shouldBe true
                h.city(second) shouldBe pausedSecond
                h.payments shouldBe listOf(third)
                h.pulse()
                paste.cancellations shouldBe 1
                h.runtime.isPlacing(first) shouldBe true

                paste.completion.complete(ArcSchematicMutationResult(1, 0, true))
                h.tick()
                h.runtime.isPlacing(first) shouldBe false
                h.city(first) shouldBe pausedFirst
                val resumed = h.setPaused(first, false)
                h.pulse()
                h.city(first) shouldBe resumed
                h.validations.count { it == first } shouldBe 2
                val retry = h.pastes.getValue(first).last()
                retry.write()
                retry.completion.complete(ArcSchematicMutationResult(0, 1, false))
                h.tick()
                h.order(first).workDone shouldBe 1
                h.order(first).payment?.reservedBatch shouldBe null
                h.nativeWrites shouldBe listOf(first)
                h.setPaused(second, false)
                h.pulse()
                val resumedEarth = h.terrain.getValue(second)
                resumedEarth.first() shouldBe true
                resumedEarth.second.complete(Unit)
                h.tick()
                h.order(second).workDone shouldBe 1
                h.payments shouldBe listOf(third)
            }
        }
    }

    for (paused in listOf(false, true)) test("native success racing a yield commits its paid row once, paused=$paused") {
        MockBukkitTestRuntime.open().use { paper ->
            ConstructionSchedulingFixture(paper).use { h ->
                val city = h.addCity(1)
                h.pulse()
                val paste = h.pastes.getValue(city).single()
                if (paused) h.setPaused(city, true) else {
                    paste.ready.asBoolean shouldBe false
                    h.time += 30_000
                }
                val before = h.city(city)
                h.pulse()
                paste.cancellations shouldBe 1
                paste.completion.complete(ArcSchematicMutationResult(1, 0, false))
                h.tick()
                h.order(city).workDone shouldBe 1
                h.order(city).payment?.reservedBatch shouldBe null
                h.city(city).revision shouldBe before.revision + 1
                h.runtime.activeCount shouldBe 0
                h.payments shouldBe emptyList()
            }
        }
    }

    test("a paused material wait leaves the first turn to another town and is eligible on resume") {
        MockBukkitTestRuntime.open().use { paper ->
            ConstructionSchedulingFixture(paper).use { h ->
                val first = h.addCity(1, paid = false)
                val paused = h.setPaused(first, true)
                val second = h.addCity(2, paid = false)
                h.pulse()
                h.payments shouldBe listOf(second)
                h.validations shouldBe listOf(second)
                h.city(first) shouldBe paused
                h.setPaused(first, false)
                h.pulse()
                h.payments shouldBe listOf(second, first)
                h.validations shouldBe listOf(second, first)
            }
        }
    }

    test("a partially pasted row admits a queued site only after native cancellation and resumes its exact capture") {
        MockBukkitTestRuntime.open().use { paper ->
            ConstructionSchedulingFixture(paper).use { h ->
                val cityId = h.addCity(1)
                val paid = h.order(cityId)
                val next = h.addQueuedSite(cityId)
                h.arrived += cityId
                h.pulse()
                val paste = h.pastes.getValue(cityId).single()
                paste.write()
                h.arrived -= cityId
                h.tick()
                paste.ready.asBoolean shouldBe false
                h.time += 30_000
                h.pulse()
                paste.cancellations shouldBe 1
                h.runtime.pulseQueue()
                h.tick()
                h.activatedSites shouldBe emptyList()
                h.order(cityId) shouldBe paid
                h.runtime.isPlacing(cityId) shouldBe true

                paste.completion.complete(ArcSchematicMutationResult(1, 0, true))
                h.tick()
                h.runtime.pulseQueue()
                h.tick()
                h.activatedSites shouldBe listOf(next.id)
                h.order(cityId).buildingId shouldBe next.id
                h.city(cityId).deferredConstruction shouldBe listOf(paid)
                h.runtime.retain()
                h.completeQueuedSite(cityId)
                h.arrived += cityId
                h.time += 29_999
                h.runtime.pulseQueue()
                h.tick()
                h.city(cityId).construction shouldBe null
                h.time++
                h.runtime.pulseQueue()
                h.tick()
                h.order(cityId) shouldBe paid
                h.activatedSites shouldBe listOf(next.id)
                h.pulse()
                val resumed = h.pastes.getValue(cityId).last()
                (resumed !== paste) shouldBe true
                verify(exactly = 2) { h.captured.transform(any(), any()) }
                resumed.write()
                resumed.completion.complete(ArcSchematicMutationResult(0, 1, false))
                h.tick()
                h.order(cityId).id shouldBe paid.id
                h.order(cityId).workDone shouldBe 1
                h.order(cityId).payment?.reservedBatch shouldBe null
                h.nativeWrites shouldBe listOf(cityId)
                h.payments shouldBe emptyList()
            }
        }
    }

    test("a native protection failure during a builder yield pauses the same paid row") {
        MockBukkitTestRuntime.open().use { paper ->
            ConstructionSchedulingFixture(paper).use { h ->
                val city = h.addCity(1)
                h.pulse()
                val paste = h.pastes.getValue(city).single()
                paste.ready.asBoolean shouldBe false
                h.time += 30_000
                h.pulse()
                paste.cancellations shouldBe 1
                paste.completion.completeExceptionally(ArcSchematicException(ArcSchematicFailure.PROTECTED_AREA, "Lands denied"))
                h.tick()
                h.order(city).phase shouldBe ConstructionPhase.PAUSED
                h.order(city).failure shouldBe "protected-area"
                h.order(city).workDone shouldBe 0
                h.order(city).payment?.reservedBatch shouldBe 0
                h.runtime.activeCount shouldBe 0
                h.payments shouldBe emptyList()
            }
        }
    }
})

private class ConstructionSchedulingFixture(private val paper: MockBukkitTestRuntime) : AutoCloseable {
    private val scheduler = TestTaskScheduler()
    private val tasks = LifecycleTaskScope(scheduler)
    private val native = paper.addSimpleWorld("construction-yield")
    private val adapter = mockk<CivsWorld>(relaxed = true)
    private val libraries = BlueprintLibraries()
    val captured = libraries.captured
    val store = mockk<CivsStore>().also { it.stubCheckpointAcknowledgements() }
    private val citizens = mockk<CivsCitizens>(relaxed = true)
    private val cities = linkedMapOf<UUID, Settlement>()
    val arrived = mutableSetOf<UUID>()
    val payments = mutableListOf<UUID>()
    val validations = mutableListOf<UUID>()
    val nativeWrites = mutableListOf<UUID>()
    val activatedSites = mutableListOf<UUID>()
    val pastes = mutableMapOf<UUID, MutableList<ConstructionNativePaste>>()
    val terrain = mutableMapOf<UUID, Pair<() -> Boolean, CompletableFuture<Unit>>>()
    var time = 10_000L
    val runtime = CivsConstructionRuntime(paper.createSimplePlugin("ConstructionScheduling"), tasks, adapter, libraries.subject,
        store, Executor(Runnable::run), mockk(relaxed = true), mockk(relaxed = true), citizens, mockk(relaxed = true),
        { cities }, emptySet(), emptySet(), { true }, { false }, { true }, { _, action -> action() },
        { id, update -> save(update(cities.getValue(id))) }, { city, building ->
            activatedSites += building.id
            save(admitQueuedTestSite(city, building)).thenApply { Unit }
        },
        { city, order, cost ->
            cost shouldBe mapOf("STONE" to 1L)
            payments += city.id
            save(city.copy(construction = order.copy(phase = ConstructionPhase.PLACING,
                payment = CivConstructionPayment(reservedBatch = order.workDone))))
        }, {}, { time })

    init {
        every { citizens.constructionReady(any(), any()) } answers { firstArg<UUID>() in arrived }
        every { adapter.revalidate(any(), any()) } answers {
            validations += firstArg<CivPlacementPlan>().cityId
            CompletableFuture.completedFuture(Unit)
        }
        every { adapter.applyTerraform(any(), any(), any(), any(), any(), any()) } answers {
            CompletableFuture<Unit>().also { terrain[firstArg<CivPlacementPlan>().cityId] = arg<() -> Boolean>(4) to it }
        }
    }

    fun addCity(number: Int, terrain: Boolean = false, paid: Boolean = true, workCredit: Int? = null,
        capturedBlocks: (List<CivPlanBlock>) -> List<CivPlanBlock> = { it }): UUID {
        val anchor = CivPosition(number * 32, 64, 0)
        val upper = anchor.copy(y = 65)
        val building = CivBuilding(UUID(301, number.toLong()), BuildingType.HOUSE, 1, anchor, 0, "fixture/house",
            CivBox(anchor, upper), anchor, BuildingPhase.CONSTRUCTING)
        val city = settlementPlanCity().let { base ->
            base.copy(id = UUID(302, number.toLong()), worldId = native.uid, buildings = base.buildings + building,
                construction = CivConstruction(UUID(303, number.toLong()), building.id, 1, if (terrain) 3 else 2, 0,
                    if (paid) ConstructionPhase.PLACING else ConstructionPhase.WAITING_MATERIALS, Stock(),
                    plannedBuilding = building, batches = CivConstructionBatches(if (terrain) 3 else 2, 16),
                    materials = mapOf("STONE" to 2L), payment = if (paid) CivConstructionPayment(reservedBatch = 0)
                        else CivConstructionPayment(awaiting = mapOf("STONE" to 1L)),
                    blocksRequired = if (terrain) 3 else 2, blocksPlaced = 0, workCredit = workCredit))
        }
        val order = requireNotNull(city.construction)
        val route = anchor.copy(x = anchor.x - 1)
        val earth = CivPlanBlock(route.copy(y = 63), "minecraft:air", "minecraft:dirt")
        val plan = CivPlacementPlan(order.id, city.id, city.worldId, building, capturedBlocks(listOf(
            CivPlanBlock(anchor, "minecraft:air", "minecraft:stone"), CivPlanBlock(upper, "minecraft:air", "minecraft:stone"))),
            "a".repeat(64), if (terrain) CivTerraformPlan(CivBox(earth.position, earth.position),
                listOf(earth), listOf(route), 63, 1, 0) else null)
        every { store.loadPlan(order.id) } returns CompletableFuture.completedFuture(plan)
        installCapture(order.id)
        val target = ArcSchematicPasteTarget(native.uid, ArcSchematicPoint(anchor.x, anchor.y, anchor.z))
        every { captured.paste(any(), target, any(), any(), any(), any()) } answers {
            val observe = arg<Consumer<ArcSchematicBlock>>(3)
            ConstructionNativePaste(arg(4)) {
                val block = native.getBlockAt(anchor.x, anchor.y, anchor.z)
                if (block.type != Material.STONE) {
                    block.type = Material.STONE
                    nativeWrites += city.id
                    observe.accept(ArcSchematicBlock(
                        ArcSchematicPoint(anchor.x, anchor.y, anchor.z), "minecraft:stone", false, false))
                }
            }.also { pastes.getOrPut(city.id, ::mutableListOf).add(it) }
        }
        native.loadChunk(anchor.x shr 4, anchor.z shr 4)
        cities[city.id] = city
        return city.id
    }

    fun installCapture(id: UUID) {
        val origin = ArcSchematicPoint(0, 0, 0)
        val top = origin.copy(y = 1)
        val cells = mapOf(origin to "minecraft:stone", top to "minecraft:stone")
        val source = BlueprintCellsSnapshot(origin, top, origin, cells)
        val transformed = BlueprintCellsSnapshot(origin, top, origin, cells)
        every { captured.loadVerified(id.toString(), source.fileSha256,
            ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES) } returns CompletableFuture.completedFuture(source)
        every { captured.transform(source, ArcSchematicTransform(0, false)) } returns CompletableFuture.completedFuture(transformed)
    }

    private fun save(city: Settlement) = CompletableFuture.completedFuture(city.also { cities[it.id] = it })
    fun city(id: UUID): Settlement = cities.getValue(id)
    fun setPaused(id: UUID, paused: Boolean): Settlement = CivsAutonomy.setPaused(city(id), paused).also { cities[id] = it }
    fun addQueuedSite(id: UUID): CivBuilding {
        val city = staffedQueueTestCity(city(id))
        val previous = requireNotNull(order(id).plannedBuilding)
        val anchor = previous.anchor.copy(x = previous.anchor.x + 16)
        val site = previous.copy(id = UUID.randomUUID(), anchor = anchor, bounds = CivBox(anchor, anchor.copy(y = 65)),
            entrance = anchor, phase = BuildingPhase.SITE, control = anchor)
        cities[id] = CivsRules.placeSite(city, city.owner, site)
        native.loadChunk(anchor.x shr 4, anchor.z shr 4)
        native.getBlockAt(anchor.x, anchor.y, anchor.z).type = Material.BARREL
        return site
    }
    fun completeQueuedSite(id: UUID) { cities[id] = completeQueuedTestSite(city(id)) }
    fun order(cityId: UUID) = requireNotNull(cities.getValue(cityId).construction)
    fun block(cityId: UUID): Material = requireNotNull(order(cityId).plannedBuilding).anchor.let { native.getBlockAt(it.x, it.y, it.z).type }
    fun pulse() { runtime.pulse(); tick() }
    fun tick() {
        repeat(12) {
            scheduler.tick()
            paper.performTicks(1)
        }
    }
    override fun close() { runtime.close(); libraries.subject.close(); tasks.close() }
}

private class ConstructionNativePaste(val ready: BooleanSupplier, private val writeBlock: () -> Unit) : ArcSchematicOperation {
    override val completion = CompletableFuture<ArcSchematicMutationResult>()
    var cancellations = 0
        private set
    fun write() {
        check(ready.asBoolean)
        writeBlock()
    }
    override fun cancel(): Boolean {
        cancellations++
        return !completion.isDone
    }
}
