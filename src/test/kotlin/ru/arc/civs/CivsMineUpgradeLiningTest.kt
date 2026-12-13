package ru.arc.civs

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

class CivsMineUpgradeLiningTest : FunSpec({
    for (style in listOf("nordic", "medievaloak", "caledonia")) for (rotation in listOf(0, 90, 180, 270)) {
        test("paid upgraded $style ladder at $rotation encloses a dry pocket and resumes normal rock cuts after restart") {
            failOnUnsupportedMockBukkitOperation {
                MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
                    val world = CivsWorksiteWorldFixture("mine-lining").also(paper.server::addWorld)
                    val plugin = paper.createSimplePlugin("MineLining")
                    val sample = spatialBuilding(style, "miner", 1, CivPosition(0, 63, 0), rotation)
                    val plan = requireNotNull(CivsMinePlan.forBuilding(sample))
                    val old = spatialBuilding(style, "miner", 1, CivPosition(0, 60 - plan.bottom.y, 0), rotation)
                    val mine = old.copy(level = 2, schematicId = old.schematicId.dropLast(1) + "2")
                    val cap = plan.ladderAt(plan.transferFeetY - 1)
                    val floor = plan.floors.first().feetY
                    cap.y - floor shouldBe 3
                    val previous = CivMinePlanState(7, 160, sectionSteps = mapOf("spine" to 6L), excavation = cap)
                    val saved = requireNotNull(CivsMineProgress.upgraded(old, mine, previous, null))
                    val worker = spatialWorker(mine, "IRON_PICKAXE")
                    var city = CivsRules.validate(spatialCity(world.uid, listOf(mine), worker).copy(autonomy = CivAutonomy(),
                        inventory = CivInventory(CivStorageMode.PHYSICAL), minePlans = mapOf(mine.id.toString() to saved)))
                    for (x in -2..2) for (z in -2..2) world.loadChunk(x, z)
                    fun point(p: CivPosition) = CivsWorksiteLayouts.point(mine, p)
                    fun block(p: CivPosition) = point(p).let { world.getBlockAt(it.x, it.y, it.z) }
                    val rung = plan.expectedAfter(1, mine.rotation)
                    val edge = cap.copy(x = cap.x + (plan.bottom.z - plan.backing.z), z = cap.z - (plan.bottom.x - plan.backing.x))
                    for (x in cap.x - 3..cap.x + 3) for (z in cap.z - 3..cap.z + 3) {
                        val cell = CivPosition(x, cap.y, z)
                        for (y in cap.y..plan.bottom.y + 3) block(cell.copy(y = y)).type =
                            if (y in cap.y + 1..cap.y + 2 && kotlin.math.abs(x - cap.x) <= 1 &&
                                kotlin.math.abs(z - cap.z) <= 1) Material.AIR else Material.COBBLESTONE
                        for (y in floor + 1 until cap.y) block(cell.copy(y = y)).type = Material.AIR
                    }
                    for (y in cap.y..plan.bottom.y + 3) {
                        block(cap.copy(y = y)).blockData = Bukkit.createBlockData(rung)
                        block(plan.backing.copy(y = y)).type = Material.STONE
                    }
                    for (y in floor + 1 until cap.y) block(edge.copy(y = y)).type = Material.STONE
                    LifecycleTaskScope(BukkitTaskScheduler(plugin)).use { tasks ->
                        CivsWorld(plugin, tasks, nanoTime = { 0L }) { listOf(city) }.use { access ->
                            val material = requireNotNull(CivsProduction.material(mine))
                            var ordered = false
                            var standing = point(cap)
                            fun restart() = CivsWorksites(plugin, access, { _, _ -> emptyMap() }, { _, _ -> false },
                                nanoTime = { 0L }).also { sites ->
                                sites.residentFeet = { org.bukkit.Location(world, standing.x + .5, standing.y + .42, standing.z + .5) }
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
                            runtime.pulse(listOf(city))
                            runtime.plan(city, worker) shouldBe null
                            ordered = true
                            val equipped = city
                            val emptyBag = spatialWorker(mine, "IRON_PICKAXE", supplies = false).copy(id = worker.id)
                            city = city.copy(workers = listOf(emptyBag))
                            runtime = restart()
                            repeat(32) { runtime.pulse(listOf(city)) }
                            runtime.plan(city, emptyBag)?.changes.orEmpty() shouldBe emptyList()
                            city = equipped
                            runtime = restart()
                            CivsStorage(plugin) { emptyArray() }.use { storage ->
                                storage.validateMineNative = { transaction ->
                                    val receipt = requireNotNull(transaction.mine)
                                    runtime.validateMineReceiptNative(receipt.before(transaction.after), receipt.work)
                                    null
                                }
                                fun commit(work: CivWorldWork) {
                                    val current = city.workers.single()
                                    standing = work.standing
                                    runtime.validate(city, work)
                                    val id = UUID.randomUUID()
                                    storage.reserve(city, id)
                                    val prepared = storage.prepareWork(city, mine.id, work.storageInputs(current),
                                        emptyMap(), work.changes, work)
                                    val after = CivsRules.finishWorldWork(city, work, 100_000 + work.cycle * 5_000)
                                        .copy(inventory = prepared.inventoryAfter)
                                    val transaction = CivInventoryTransaction(id, city.id, city.revision, after,
                                        prepared.changes, worldChanges = prepared.worldChanges, mine = prepared.mine).validated()
                                    runtime = restart()
                                    storage.seal(transaction, keepViewersOpen = true)
                                    storage.reconcile(transaction) shouldBe CivInventoryApplyResult.Applied
                                    storage.reconcile(transaction) shouldBe CivInventoryApplyResult.Applied
                                    storage.unlock(id)
                                    work.inputs.forEach { (item, amount) ->
                                        CivsEquipment.plainCount(after.workers.single(), item) shouldBe
                                            CivsEquipment.plainCount(current, item) - amount
                                    }
                                    city = after
                                }
                                fun rejectDamage(work: CivWorldWork, p: CivPosition, type: Material) {
                                    val damaged = block(p)
                                    val before = damaged.blockData
                                    damaged.type = type
                                    shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, work) }
                                    damaged.blockData = before
                                }
                                fun rejectOccupied(work: CivWorldWork) {
                                    val current = city.workers.single()
                                    runtime.rejectStanding(city, current, work, temporary = true) shouldBe true
                                    repeat(99) {
                                        paper.performTicks(1)
                                        runtime.pulse(listOf(city))
                                        runtime.plan(city, current) shouldBe null
                                    }
                                    val resumed = next()
                                    resumed.remoteWork shouldBe false
                                    resumed.standing shouldBe work.standing
                                    resumed.changes shouldBe work.changes
                                    runtime.validateMineReceiptNative(city, resumed)
                                }
                                for (y in cap.y - 1 downTo floor + 1) {
                                    val shaft = cap.copy(y = y)
                                    val placed = mutableListOf<CivPosition>()
                                    repeat(3) { i ->
                                        val seal = next()
                                        val cell = seal.changes.single()
                                        seal.status shouldBe "securing-mine"
                                        seal.focus shouldBe cell.position
                                        seal.remoteWork shouldBe false
                                        seal.standing shouldBe point(shaft.copy(y = y + 1))
                                        seal.inputs shouldBe mapOf("COBBLESTONE" to 1L)
                                        seal.outputs shouldBe emptyMap()
                                        seal.durationMillis shouldBe 2_000L
                                        cell.before shouldBe "minecraft:air"
                                        cell.after shouldBe "minecraft:cobblestone"
                                        val local = CivsMinePlan.localPoint(mine, cell.position)
                                        local.y shouldBe y
                                        kotlin.math.abs(local.x - shaft.x) + kotlin.math.abs(local.z - shaft.z) shouldBe 1
                                        placed += local
                                        if (i == 0) {
                                            rejectOccupied(seal)
                                            fun reject(p: CivPosition, type: Material) = rejectDamage(seal, p, type)
                                            val behind = local.copy(x = 2 * local.x - shaft.x, z = 2 * local.z - shaft.z)
                                            for (bad in listOf(Material.WATER, Material.LAVA, Material.STONE_BRICKS)) {
                                                reject(shaft.copy(x = shaft.x - 1, z = shaft.z + 1), bad)
                                                reject(behind, bad)
                                                reject(shaft.copy(y = y - 1), bad)
                                                reject(shaft.copy(x = shaft.x + 1, y = y - 1, z = shaft.z - 1), bad)
                                            }
                                            reject(cap, Material.AIR)
                                            reject(edge, Material.AIR)
                                            reject(cap.copy(x = cap.x + 1, z = cap.z + 1), Material.AIR)
                                            reject(plan.backing.copy(y = cap.y), Material.CHEST)
                                            reject(cap.copy(y = cap.y + 1), Material.AIR)
                                            reject(edge.copy(y = y), Material.CHEST)
                                            reject(edge.copy(y = y), Material.GRAVEL)
                                            val boundary = cap.copy(x = 2 * edge.x - cap.x, y = y, z = 2 * edge.z - cap.z)
                                            val opposite = boundary.copy(x = 2 * cap.x - boundary.x, z = 2 * cap.z - boundary.z)
                                            reject(opposite, Material.WATER)
                                            reject(opposite, Material.STONE_BRICKS)
                                            reject(edge.copy(y = y), Material.STONE_BRICKS)
                                            reject(shaft, Material.WATER)
                                            reject(shaft.copy(y = y + 1), Material.AIR)
                                            reject(edge.copy(y = y), Material.LAVA)
                                            reject(edge.copy(y = y), Material.BEDROCK)
                                            shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, seal.copy(remoteWork = true)) }
                                            shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, seal.copy(focus = mine.entrance)) }
                                            shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, seal.copy(inputs = emptyMap())) }
                                            shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, seal.copy(status = "digging-mine")) }
                                            shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, seal.copy(durationMillis = 1L)) }
                                            shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(city, seal.copy(miningOrdinal = 0)) }
                                            val state = city.minePlans!!.getValue(mine.id.toString())
                                            val witness = state.levels!!.single()
                                            for (bad in listOf(state.copy(levels = null), state.copy(levels = listOf(witness.copy(
                                                nextStep = 4, sectionSteps = emptyMap()))), state.copy(excavation = null))) {
                                                val changed = city.copy(minePlans = mapOf(mine.id.toString() to bad))
                                                shouldThrow<CivsRejection> { runtime.validateMineReceiptNative(changed, seal) }
                                            }
                                        }
                                        commit(seal)
                                        block(local).type shouldBe Material.COBBLESTONE
                                    }
                                    val ladder = next()
                                    ladder.changes shouldBe listOf(CivPlanBlock(point(shaft), "minecraft:air", rung))
                                    ladder.inputs shouldBe mapOf("LADDER" to 1L)
                                    ladder.standing shouldBe point(shaft.copy(y = y + 1))
                                    rejectOccupied(ladder)
                                    for (p in placed + shaft.copy(y = y + 1)) {
                                        for (bad in listOf(Material.WATER, Material.LAVA, Material.STONE_BRICKS, Material.AIR))
                                            rejectDamage(ladder, p, bad)
                                    }
                                    commit(ladder)
                                }
                                for (y in floor downTo floor - 3) {
                                    val shaft = cap.copy(y = y)
                                    val cut = next()
                                    cut.changes shouldBe listOf(CivPlanBlock(point(shaft), "minecraft:stone", "minecraft:air"))
                                    if (y == floor) {
                                        // The first landing must not treat a paid wall as permission to reopen its shallow pocket.
                                        val current = requireNotNull(city.minePlans).getValue(mine.id.toString())
                                        val upgraded = requireNotNull(CivsMinePlan.forBuilding(mine))
                                        val landing = upgraded.sections.getValue("1/shaft/landing").first { index ->
                                            val step = upgraded.steps[index]
                                            step.after == null && current.seals?.get(CivsMineProgress.key(step.point)) == "minecraft:cobblestone"
                                        }
                                        val wall = point(upgraded.steps[landing].point)
                                        val opening = cut.copy(focus = wall, miningOrdinal = landing,
                                            changes = listOf(CivPlanBlock(wall, "minecraft:cobblestone", "minecraft:air")))
                                        shouldThrow<CivsRejection> { restart().validateMineReceiptNative(city, opening) }.reason shouldBe "mine-thin-cover"
                                    }
                                    commit(cut)
                                    val ladder = next()
                                    ladder.changes shouldBe listOf(CivPlanBlock(point(shaft), "minecraft:air", rung))
                                    commit(ladder)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
})
