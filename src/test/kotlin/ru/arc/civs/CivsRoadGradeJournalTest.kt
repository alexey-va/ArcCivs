package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Material
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

class CivsRoadGradeJournalTest : FunSpec({
    for (lift in listOf(false, true))
    test("a grade is restartable until both native chunks and the new city agree, lift=$lift") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("road-journal", ground = Material.AIR, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
                    roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            val (city, saved) = groundStreet(if (lift) 1 else -1, world.uid)
            val terrain = requireNotNull(saved.terrain)
            val plan = saved.copy(terrain = terrain.copy(blocks = terrain.blocks.filter { it.position.z <= 10 }))
            val target = CivsRoadMaintenance.prepare(city, listOf(plan)).jobs.single { it.routeOverride != null }
            val worker = city.workers.single()
            val plugin = paper.createSimplePlugin("RoadJournal")
            var live = city
            val native = CivsRoadWorld(plugin, { listOf(live) }, { _, _, _ -> true }, { false })
            for (x in -1..0) for (z in 0..1) world.loadChunk(x, z)
            for (x in -2..2) for (z in 1..18) {
                for (y in 60..63) world.getBlockAt(x, y, z).type = Material.DIRT
                world.getBlockAt(x, 64, z).type = if (x in -1..1) Material.COARSE_DIRT else Material.GRASS_BLOCK
            }
            val raw = requireNotNull(native.captureRoadUpkeep(city, worker, target))
            val work = raw.copy(inputs = CivsRoadMaintenance.inputs(city, raw))
            val after = CivsRoadMaintenance.complete(city, work, 3_000)
            val tx = CivInventoryTransaction(UUID.randomUUID(), city.id, city.revision, after, emptyList(),
                worldChanges = work.changes, upkeep = CivRoadUpkeepReceipt(worker, city.stock, work, 3_000)).validated()
            val root = Files.createTempDirectory("civs-road-journal")
            val direct = Executor(Runnable::run)
            fun disk(stage: String, expected: Settlement, pending: Boolean) {
                // Copy while live. Closing the writer normally would hide a missing checkpoint.
                val copy = root.resolve(stage)
                root.resolve("live").toFile().copyRecursively(copy.toFile()) shouldBe true
                CivsStore(copy, direct).use { reader ->
                    reader.load().join().single() shouldBe expected
                    reader.loadInventoryTransactions().join() shouldBe if (pending) listOf(tx) else emptyList()
                }
            }
            fun actual(cell: CivPlanBlock) = with(cell.position) { world.getBlockAt(x, y, z).blockData.asString }
            try {
                CivsStore(root.resolve("live"), direct).use { store ->
                    store.load().join()
                    store.save(city).join()
                    LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
                        CivsStorage(plugin) { emptyArray() }.use { storage ->
                            val beforeDisk = CompletableFuture<Unit>()
                            val afterDisk = CompletableFuture<Unit>()
                            val barriers = mutableListOf<Boolean>()
                            storage.replaceCities(listOf(city))
                            storage.validateUpkeepNative = { native.validateRoadUpkeep(city, work); null }
                            storage.persistRoadGradeNative = { intent, before ->
                                intent shouldBe tx
                                barriers += before
                                if (before) beforeDisk else afterDisk
                            }
                            val journal = CivsInventoryJournal(plugin, tasks, store, storage, { mapOf(live.id to live) },
                                hashSetOf(), hashSetOf(), { false },
                                { state -> live = state; storage.updateCity(state); CompletableFuture.completedFuture(Unit) },
                                { _, _ -> error("Duplicate city debit") }, {}, {}, { _, _, _ -> null }, {},
                                { _, _ -> live }, {}, { 0L }, verifyHallCaptures = {
                                    CivsRoadGrounds.current(city, CivAutonomousAccess.from(city, listOf(plan)), target) shouldBe true
                                    CompletableFuture.completedFuture(Unit)
                                })
                            storage.reserve(city, tx.id)
                            storage.seal(tx)
                            val result = journal.submit(tx)
                            paper.performTicks(20)
                            barriers shouldBe listOf(true)
                            work.changes.all { actual(it) == it.before } shouldBe true
                            disk("before", city, false)
                            beforeDisk.complete(Unit)
                            paper.performTicks(20)
                            barriers shouldBe listOf(true, false)
                            work.changes.all { actual(it) == it.after } shouldBe true
                            result.isDone shouldBe false
                            journal.pendingCount shouldBe 1
                            live shouldBe city
                            disk("partial-save", city, true)
                            afterDisk.complete(Unit)
                            paper.performTicks(30)
                            result.isDone shouldBe true
                            result.join() shouldBe after
                            live shouldBe after
                            journal.pendingCount shouldBe 0
                            disk("retired", after, false)
                            val paid = if (lift) 12 else 18
                            CivsEquipment.usableCount(live.workers.single(), "COBBLESTONE") shouldBe 64 - paid
                        }
                    }
                }
            } finally { root.toFile().deleteRecursively() }
        }
    }
})
