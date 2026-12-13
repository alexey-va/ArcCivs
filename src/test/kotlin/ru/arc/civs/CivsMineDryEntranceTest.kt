package ru.arc.civs

import com.google.gson.JsonParser
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Material
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.util.UUID

class CivsMineDryEntranceTest : FunSpec({
    test("an ordered miner builds the approach in a dry vestibule and seals both walls from the paid rung after restart") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
                val world = CivsWorksiteWorldFixture("mine-dry-entrance").also(paper.server::addWorld)
                val plugin = paper.createSimplePlugin("MineDryEntrance")
                val base = spatialBuilding("nordic", "miner", 1, CivPosition(0, 66, 0), 90)
                val mine = base.copy(schematicId = "fixture/nordic/dry-entrance1",
                    bounds = CivBox(CivPosition(1, 63, -6), CivPosition(23, 90, 14)), control = CivPosition(16, 67, 7))
                val site = requireNotNull(CivsWorksiteLayouts.site(base)).deepCopy()
                val shaft = JsonParser.parseString("""{
                    "ladderBottom":[8,-3,-12],"shaftCenter":[8,-4,-9],"ladderFacing":"south",
                    "shaftFootprint":[[9,-13],[8,-13],[7,-13],[9,-12],[8,-12],[7,-12],[9,-11],[8,-11],[7,-11]]
                }""").asJsonObject
                shaft.entrySet().forEach { (key, value) -> site.getAsJsonObject("mine").add(key, value) }
                CivsWorksiteLayouts.installCatalog(mapOf(mine.schematicId to site))
                try {
                    val worker = spatialWorker(mine, "IRON_PICKAXE")
                    val state = CivMinePlanState(7, 2, sectionSteps = emptyMap(), excavation = CivPosition(8, -4, -12))
                    var city = CivsRules.validate(spatialCity(world.uid, listOf(mine), worker).copy(autonomy = CivAutonomy(),
                        inventory = CivInventory(CivStorageMode.PHYSICAL), minePlans = mapOf(mine.id.toString() to state)))
                    for (x in -2..2) for (z in -2..2) world.loadChunk(x, z)
                    fun block(x: Int, y: Int, z: Int) = world.getBlockAt(x, y, z)
                    // Dry crack under one block of stone and the authored cap, beside an open central well.
                    for (x in 8..13) for (z in 6..10) block(x, 63, z).type = Material.COBBLESTONE
                    for (x in 8..10) for (z in 7..9) for (y in 61..66) block(x, y, z).type = Material.AIR
                    for (y in 60..61) {
                        for (x in 10..11) for (z in 6..7) block(x, y, z).type = Material.AIR
                        for (x in 11..13) block(x, y, 8).type = Material.AIR
                        block(12, y, 7).type = Material.AIR
                    }
                    val rung = "minecraft:ladder[facing=west,waterlogged=false]"
                    for (y in 62..67) {
                        block(12, y, 8).blockData = Bukkit.createBlockData(rung)
                        if (y >= 64) block(13, y, 8).type = Material.COBBLESTONE
                    }
                    LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
                        CivsWorld(plugin, tasks, nanoTime = { 0L }) { listOf(city) }.use { access ->
                            var ordered = false
                            val material = requireNotNull(CivsProduction.material(mine))
                            fun restart() = CivsWorksites(plugin, access, { _, _ -> emptyMap() }, { _, _ -> false },
                                nanoTime = { 0L }).also { sites ->
                                sites.productionOrder = { _, w -> if (ordered) CivProductionOrder(mine.id, material,
                                    material, w.completedCycles, w.completedCycles + 1, 1L) else null }
                            }
                            var runtime = restart()
                            fun next(): CivWorldWork {
                                repeat(128) {
                                    paper.performTicks(1)
                                    runtime.pulse(listOf(city))
                                    runtime.plan(city, city.workers.single())?.let { return it }
                                }
                                error("No selected mine work ${runtime.debug(setOf(worker.id))}")
                            }
                            CivsMineFallback.eligible(city, mine, worker) shouldBe true
                            runtime.pulse(listOf(city))
                            runtime.plan(city, worker) shouldBe null
                            ordered = true
                            runtime = restart()
                            val wall = block(11, 61, 6)
                            val foot = block(11, 60, 6)
                            val lower = block(12, 60, 8)
                            CivsStorage(plugin) { emptyArray() }.use { storage ->
                                storage.validateMineNative = { transaction ->
                                    val receipt = requireNotNull(transaction.mine)
                                    runtime.validateMineReceiptNative(receipt.before(transaction.after), receipt.work)
                                    null
                                }
                                fun commit(work: CivWorldWork) {
                                    val current = city.workers.single()
                                    runtime.validate(city, work)
                                    val id = UUID.randomUUID()
                                    storage.reserve(city, id)
                                    val prepared = storage.prepareWork(city, mine.id, work.storageInputs(current),
                                        emptyMap(), work.changes, work)
                                    val after = CivsRules.finishWorldWork(city, work, 100_000 + work.cycle * 5_000)
                                        .copy(inventory = prepared.inventoryAfter)
                                    val transaction = CivInventoryTransaction(id, city.id, city.revision, after,
                                        prepared.changes, worldChanges = prepared.worldChanges, mine = prepared.mine).validated()
                                    val outerWall = work.status == "securing-mine" && work.changes.single().position.y == 61
                                    if (outerWall) runtime = restart()
                                    storage.seal(transaction, keepViewersOpen = true)
                                    val change = work.changes.single()
                                    if (change.after == rung || outerWall) {
                                        val backing = block(13, if (outerWall) 60 else change.position.y, 8)
                                        val original = backing.blockData
                                        val target = block(change.position.x, change.position.y, change.position.z)
                                        for (drift in listOf(Material.AIR, Material.WATER)) {
                                            backing.type = drift
                                            runtime = restart()
                                            shouldThrow<CivsRejection> { storage.reconcile(transaction) }
                                            target.blockData.asString shouldBe change.before
                                        }
                                        backing.blockData = original
                                    }
                                    storage.reconcile(transaction) shouldBe CivInventoryApplyResult.Applied
                                    storage.reconcile(transaction) shouldBe CivInventoryApplyResult.Applied
                                    storage.unlock(id)
                                    if (work.status == "securing-mine") {
                                        work.inputs shouldBe mapOf("COBBLESTONE" to 1L)
                                        work.outputs shouldBe emptyMap()
                                        work.durationMillis shouldBe 2_000L
                                        CivsEquipment.plainCount(after.workers.single(), "COBBLESTONE") shouldBe
                                            CivsEquipment.plainCount(current, "COBBLESTONE") - 1
                                        if (outerWall) {
                                            val key = mine.id.toString()
                                            after.minePlans?.get(key)?.nextStep shouldBe city.minePlans?.get(key)?.nextStep
                                            after.minePlans?.get(key)?.sectionSteps shouldBe city.minePlans?.get(key)?.sectionSteps
                                        }
                                    }
                                    city = after
                                    runtime.invalidate(worker.id, work)
                                }
                                wall.type = Material.WATER
                                repeat(32) { runtime.pulse(listOf(city)) }
                                runtime.plan(city, worker)?.changes.orEmpty() shouldBe emptyList()
                                wall.type = Material.AIR
                                runtime = restart()
                                val backing = next()
                                backing.changes shouldBe listOf(CivPlanBlock(CivPosition(13, 61, 8), "minecraft:air", "minecraft:cobblestone"))
                                wall.type = Material.WATER
                                shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, backing) }
                                wall.type = Material.AIR
                                commit(backing)
                                runtime = restart()
                                // Restore the ladder, cut the headroom and lay the floor before a lower approach is possible.
                                repeat(12) {
                                    if (lower.type != Material.LADDER) {
                                        val work = next()
                                        work.changes.size shouldBe 1
                                        commit(work)
                                    }
                                }
                                lower.blockData.asString shouldBe rung
                                foot.type shouldBe Material.COBBLESTONE
                                runtime = restart()
                                val seal = next()
                                seal.changes shouldBe listOf(CivPlanBlock(CivPosition(11, 61, 6), "minecraft:air", "minecraft:cobblestone"))
                                val saved = city.minePlans!!.getValue(mine.id.toString())
                                for (invalid in listOf(saved.copy(excavation = null), saved.copy(seals = null),
                                        saved.copy(sectionSteps = mapOf("spine" to 5L)))) {
                                    val other = city.copy(minePlans = mapOf(mine.id.toString() to invalid))
                                    shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(other, seal) }
                                }
                                val body = block(12, 61, 9)
                                body.type = Material.WATER
                                shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, seal) }
                                body.type = Material.STONE
                                lower.blockData = Bukkit.createBlockData(rung.replace("west", "east"))
                                shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, seal) }
                                lower.blockData = Bukkit.createBlockData(rung)
                                foot.type = Material.AIR
                                shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, seal) }
                                foot.type = Material.COBBLESTONE
                                wall.type = Material.WATER
                                shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, seal) }
                                wall.type = Material.AIR
                                shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, seal.copy(status = "digging-mine")) }
                                commit(seal)
                                runtime = restart()
                                commit(next())
                                block(10, 61, 6).type shouldBe Material.COBBLESTONE
                                wall.type shouldBe Material.COBBLESTONE
                                val cut = next()
                                cut.changes shouldBe listOf(CivPlanBlock(CivPosition(12, 61, 9), "minecraft:stone", "minecraft:air"))
                                commit(cut)
                                block(12, 61, 9).type shouldBe Material.AIR
                            }
                        }
                    }
                } finally { CivsWorksiteLayouts.installCatalog(emptyMap()) }
            }
        }
    }
})
