package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Material
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.api.ArcSchematicMutationResult
import ru.arc.paper.api.ArcSchematicOperation
import ru.arc.paper.api.ArcSchematicSnapshot
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor
import java.util.function.BooleanSupplier

class CivsConstructionCrashResumeTest : FunSpec({
    test("only the exact paid row can advance in memory and shutdown drains an accepted row") {
        serviceScenario { h ->
            val seed = h.incrementalPlacement(ConstructionPhase.PLACING, paid = true).city
            val paid = requireNotNull(seed.construction).copy(workRequired = 66,
                batches = CivConstructionBatches(66, 16, true), blocksPlaced = 0, blocksRequired = 132, workCredit = 66)
            fun row(index: Int, count: Int = 2) = CivsBatchProgress(paid.id, index, count, null)
            (0..65).filterNot { row(it).intermediate(paid.copy(workDone = it)) } shouldBe listOf(63, 65)
            row(0).intermediate(paid.copy(payment = null)) shouldBe false
            val root = Files.createTempDirectory("civs-build-drain-")
            try {
                val queue = ArrayDeque<Runnable>()
                val store = CivsStore(root, Executor(queue::addLast))
                fun drain() { while (queue.isNotEmpty()) queue.removeFirst().run() }
                val saved = store.save(seed.copy(construction = paid)).also { drain() }.join()
                fun reject(from: Settlement, step: CivsBatchProgress) {
                    val failed = store.stageBatch(from, step).also { drain() }
                    val cause = shouldThrow<CompletionException> { failed.join() }.cause
                    (cause as CivsRejection).reason shouldBe "stale-construction"
                }
                reject(saved.copy(name = "Changed"), row(0))
                reject(saved, row(1))
                reject(saved, row(0, 17))
                val staged = store.stageBatch(saved, row(0))
                val closed = store.closeAsync()
                closed.isDone shouldBe false
                drain()
                closed.join()
                val accepted = staged.join()
                accepted.construction?.workDone shouldBe 1
                accepted.construction?.blocksPlaced shouldBe 2
                store.checkpointStats().fullCityWrites[CivsCheckpointReason.DRAIN] shouldBe 1L
                CivsStore(root, direct).use { it.load().join().single() shouldBe accepted }
            } finally { root.toFile().deleteRecursively() }
        }
    }

    test("tiles keep a disk boundary even when they are outside the storage network") {
        for (tile in listOf(Material.LECTERN, Material.JUKEBOX, Material.DECORATED_POT, Material.OAK_SIGN,
            Material.CHISELED_BOOKSHELF, Material.CAMPFIRE, Material.SOUL_CAMPFIRE, Material.RED_SHULKER_BOX,
            Material.OAK_SHELF, Material.WAXED_COPPER_CHEST, Material.BARREL)) civsCheckpointTile(tile) shouldBe true
        civsCheckpointTile(Material.STONE) shouldBe false
        civsCheckpointTile(Material.OAK_PLANKS) shouldBe false
    }

    for (paid in listOf(false, true)) for (retained in listOf(0, 3, 4)) {
        test("construction resumes from a paid=$paid checkpoint with $retained of four native blocks saved") {
            val root = Files.createTempDirectory("civs-build-crash-")
            try {
                CivsStore(root.resolve("live"), direct, checkpointClock = { 0L }).use { store ->
                    serviceScenario(actualStore = store) { h -> replayRows(h, store, root, paid, retained) }
                }
            } finally { root.toFile().deleteRecursively() }
        }
    }
})

private val direct = Executor(Runnable::run)

private fun replayRows(h: ServiceScenario, store: CivsStore, root: Path, paid: Boolean, retained: Int) {
    // A fixed nonzero checkpoint offset keeps the periodic timer out of both runs.
    val seed = h.incrementalPlacement().city.copy(id = UUID(0, 1000))
    val order = requireNotNull(seed.construction)
    val building = requireNotNull(order.plannedBuilding)
    val capture = byteArrayOf(1, 2, 3)
    val cells = List(10) { i -> CivPlanBlock(CivPosition(15 + i % 2, 64 + i / 2, 0), "minecraft:air", "minecraft:stone") }
    val plan = CivPlacementPlan(order.id, seed.id, seed.worldId, building, cells, CivsGateRefit.sha256(capture))
    val worker = CivsEquipment.collectSupplies(seed.workers.first(), mapOf("STONE" to 13L))
    val ready = seed.copy(workers = listOf(worker) + seed.workers.drop(1), construction = order.copy(
        workRequired = 5, workCredit = 5, batches = CivConstructionBatches(5, 16, true),
        blocksRequired = 10, blocksPlaced = 0, materials = CivsMaterials.required(plan)))
    store.saveSchematic(order.id, capture).join()
    store.savePlan(plan).join()
    store.save(ready).join()

    // Hold the Core completion so the real service can be interrupted between debit and paste.
    var service = h.service
    var pending: CompletableFuture<ArcSchematicMutationResult>? = null
    var row = emptyList<CivPlanBlock>()
    val snapshot = mockk<ArcSchematicSnapshot>(relaxed = true)
    val operation = mockk<ArcSchematicOperation>(relaxed = true)
    every { h.citizens.constructionReady(seed.id, order.id) } returns true
    every { h.blueprints.recover(plan) } returns CompletableFuture.completedFuture(snapshot)
    every { h.blueprints.pasteParts(snapshot, building, any()) } answers {
        civsBatchBlocks(plan, arg(2)) shouldBe row
        CompletableFuture.completedFuture(listOf(snapshot))
    }
    every { h.blueprints.paste(snapshot, h.world.uid, building.anchor, any(), any()) } answers {
        check(pending == null && arg<BooleanSupplier>(4).asBoolean)
        pending = CompletableFuture()
        operation
    }
    every { operation.completion } answers { requireNotNull(pending) }
    val repair = mockk<ArcSchematicOperation>()
    every { repair.completion } returns CompletableFuture.completedFuture(ArcSchematicMutationResult(0, 0, false))
    every { h.blueprints.repair(any(), any()) } returns repair

    fun block(cell: CivPlanBlock) = cell.position.let { h.world.getBlockAt(it.x, it.y, it.z) }
    fun placing(i: Int): Settlement {
        h.tickUntil("paid row $i") { pending != null }
        row shouldBe cells.subList(i * 2, i * 2 + 2)
        val city = service.settlements().single()
        val current = requireNotNull(city.construction)
        current.phase shouldBe ConstructionPhase.PLACING
        current.workDone shouldBe i
        current.blocksPlaced shouldBe i * 2
        current.workCredit shouldBe 5 - i
        current.payment shouldBe CivConstructionPayment(reservedBatch = i)
        current.materials.orEmpty().getOrDefault("STONE", 0L) shouldBe 8L - 2 * i
        CivsEquipment.plainCount(city.workers.first(), "STONE") shouldBe 13 - 2 * (i + 1)
        return city
    }
    fun finishRow() {
        val changed = row.map(::block).filter { it.type != Material.STONE }
        changed.forEach { it.type = Material.STONE }
        val future = requireNotNull(pending)
        pending = null
        future.complete(ArcSchematicMutationResult(changed.size, row.size - changed.size, false))
    }

    CivsWorld(h.plugin, h.tasks, { 0L }) { service.settlements() }.use { world ->
        every { h.worldAdapter.revalidate(any(), h.owner) } answers {
            val batch = firstArg<CivPlacementPlan>()
            row = batch.blocks
            world.revalidate(batch, h.owner)
        }
        h.start()
        val first = placing(0)
        if (paid) store.flush().join()
        val writes = store.checkpointStats().fullCityWrites
        finishRow()
        placing(1)
        finishRow()
        h.tickUntil("two rows in RAM") { service.settlements().single().construction?.workDone == 2 }
        store.checkpointStats().fullCityWrites shouldBe writes

        // Copy before shutdown drains RAM. Chunk autosave can be behind the two pasted rows.
        val copy = root.resolve("crash")
        root.resolve("live").toFile().copyRecursively(copy.toFile()) shouldBe true
        service.close()
        cells.forEachIndexed { i, cell -> block(cell).type = if (i < retained) Material.STONE else Material.AIR }
        CivsStore(copy, direct, checkpointClock = { 0L }).use { reopened ->
            reopened.load().join().single() shouldBe if (paid) first else ready
            reopened.loadPlan(order.id).join() shouldBe plan
            reopened.loadSchematic(order.id).join()!!.contentEquals(capture) shouldBe true
            LifecycleTaskScope(BukkitTaskScheduler(h.plugin)).use { tasks ->
                service = CivsService(h.plugin, tasks, CivsSettings(copy, setOf("vanilla"), 96, 500, 50_000, 4, 120, 48, 96),
                    reopened, h.blueprints, direct, h.worldAdapter, h.renderer, h.citizens,
                    backendTransfer = h.transfer, clock = { h.time }, boundaryRenderer = h.boundary,
                    storageAdapter = CivsStorage(h.plugin) { emptyArray() }, supplyExecutor = direct)
                service.use {
                    h.await(service.start())
                    repeat(5) { placing(it); finishRow() }
                    h.tickUntil("finished building") { service.settlements().single().construction == null }
                    val done = service.settlements().single()
                    done.building(building.id)?.phase shouldBe BuildingPhase.ACTIVE
                    CivsEquipment.plainCount(done.workers.first(), "STONE") shouldBe 3
                    cells.all { block(it).type == Material.STONE } shouldBe true
                    CivsStore(copy, direct).use { it.load().join().single() shouldBe done }
                }
            }
        }
    }
}
