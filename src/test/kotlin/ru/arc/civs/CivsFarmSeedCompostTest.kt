package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Barrel
import org.bukkit.block.data.Ageable
import org.bukkit.inventory.ItemStack
import ru.arc.civs.scenarios.SettlementScenario
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

class CivsFarmSeedCompostTest : FunSpec({
    beforeEach { installExpandedFarmCatalog() }
    afterEach { CivsWorksiteLayouts.installCatalog(emptyMap()) }

    for (source in listOf("bag", "barrel", "stale-barrel")) test("farm compost uses actual $source seeds above the sowing reserve") {
        lateinit var control: CivPosition
        val bagSeeds = if (source == "bag") 96 else 80
        SettlementScenario.run("farm-compost-$source", CivPosition(0, 64, 0), setup = { world ->
            val fixture = farmExpansionFixture(world)
            control = requireNotNull(fixture.farm.control)
            val farmer = CivsEquipment.collectSupplies(fixture.worker, mapOf("WHEAT_SEEDS" to bagSeeds - 48L))
            sourceCity = fixture.city.copy(workers = listOf(farmer))
            buildings["farm"] = fixture.farm
            workers["Farmer"] = farmer
            val barrel = (world.getBlockAt(control.x, control.y, control.z).getState(false) as Barrel).inventory
            repeat(23) { barrel.setItem(it, ItemStack(Material.WHEAT_SEEDS, 64)) }
            barrel.setItem(23, ItemStack(Material.WHEAT, 54))
            barrel.setItem(24, ItemStack(Material.BONE_MEAL, 16))
        }) {
            advanceProductionTicks(100)
            val barrel = (world.getBlockAt(control.x, control.y, control.z).getState(false) as Barrel).inventory
            val actions = if (source == "barrel") 4 else 1
            repeat(actions) { index ->
                // Native inputs invalidate the stock capture after each receipt.
                if (index > 0) advanceProductionTicks(100)
                val work = nextWork("Farmer")
                work.status shouldBe "fertilizing"
                work.inputs shouldBe mapOf("WHEAT_SEEDS" to 16L)
                work.outputs shouldBe emptyMap()
                val crop = requireNotNull(work.focus)
                val oldCrop = state(crop)
                val nextAge = (Bukkit.createBlockData(oldCrop) as Ageable).age + 2
                val newCrop = "minecraft:wheat[age=$nextAge]"
                work.changes shouldBe listOf(CivPlanBlock(crop, oldCrop, newCrop))
                work.storageInputs(city.workers.single()) shouldBe if (source == "bag") emptyMap()
                    else mapOf("WHEAT_SEEDS" to 16L)
                if (source == "stale-barrel") {
                    barrel.clear()
                    barrel.setItem(0, ItemStack(Material.WHEAT_SEEDS, 64))
                    barrel.setItem(1, ItemStack(Material.WHEAT_SEEDS, 16))
                    val unchangedCity = city
                    CivsDiagnostics.rejection(shouldThrow<CompletionException> {
                        await(observedCompletion(work))
                    })?.reason shouldBe "materials-missing"
                    city shouldBe unchangedCity
                    state(crop) shouldBe oldCrop
                    barrel.getItem(0)?.amount shouldBe 64
                    barrel.getItem(1)?.amount shouldBe 16
                } else {
                    val completion = observedCompletion(work)
                    completion.isDone shouldBe true
                    await(completion)
                    state(crop) shouldBe newCrop
                    val saved = city.workers.single()
                    CivsEquipment.plainCount(saved, "WHEAT_SEEDS") shouldBe 80
                    CivsEquipment.plainCount(saved, "BONE_MEAL") shouldBe 0
                    val spentFromBarrel = if (source == "barrel") (index + 1) * 16 else 0
                    barrel.storageContents.filterNotNull().filter { it.type == Material.WHEAT_SEEDS }
                        .sumOf { it.amount } shouldBe 1472 - spentFromBarrel
                    barrel.getItem(23)?.amount shouldBe 54
                    barrel.getItem(24)?.amount shouldBe 16
                }
            }
            if (source == "barrel") barrel.storageContents.count { it != null } shouldBe 24
        }
    }

    test("a fully mature field keeps normal wheat demand and spends no seed compost") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
                val f = farmExpansionFixture(paper)
                CivsWorksiteLayouts.field(f.farm).forEach {
                    f.world.getBlockAt(it.x, it.y + 1, it.z).blockData = Bukkit.createBlockData("minecraft:wheat[age=7]")
                }
                val plugin = paper.createSimplePlugin("FarmCompostMature")
                val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
                try {
                    CivsWorld(plugin, tasks) { listOf(f.city) }.use { access ->
                        val runtime = CivsWorksites(plugin, access, { _, _ -> mapOf("WHEAT_SEEDS" to 1472L) },
                            { _, _ -> false }, nanoTime = { 0L })
                        runtime.productionOrder = { _, _ -> null }
                        repeat(8) { runtime.pulse(listOf(f.city)) }
                        runtime.plan(f.city, f.worker) shouldBe null
                        runtime.productionOrder = { _, _ -> CivProductionOrder(f.farm.id, "WHEAT", "WHEAT", 0, 1, 1) }
                        repeat(8) { runtime.pulse(listOf(f.city)) }
                        val harvest = requireNotNull(runtime.plan(f.city, f.worker))
                        harvest.inputs shouldBe emptyMap()
                        harvest.outputs shouldBe mapOf("WHEAT" to 1L, "WHEAT_SEEDS" to 1L)
                        harvest.changes.single().after shouldBe "minecraft:wheat[age=0]"
                    }
                } finally {
                    tasks.close()
                }
            }
        }
    }

    for (immature in listOf(true, false)) test("a farm output pause lets selected ${if (immature) "compost" else "ripe harvest"} work resume") {
        residentRuntime(workerId = UUID(0, 20)) { h ->
            for (x in -2..3) for (z in -2..2) h.world.loadChunk(x, z)
            val farm = h.assignFarm()
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, 19.5, 64.0, .5))
            h.city = h.city.copy(workers = h.city.workers.map { worker ->
                CivsEquipment.collectSupplies(worker, mapOf("WHEAT_SEEDS" to 64L))
            })
            var returns = 0
            h.owner.returnResidentOutputs = { city, worker, source ->
                h.owner.requireStorageArrival(city, worker, source)
                returns++
                CompletableFuture.failedFuture(CivsRejection("storage-full"))
            }
            h.owner.pulse(2_000)
            h.owner.pulse(2_100)
            returns shouldBe 1
            val pause = requireNotNull(actor.outputFullPause)
            val crop = CivPosition(23, 64, 0)
            val selected = CivWorldWork(h.workerId, 0, farm.id, CivPosition(22, 64, 0),
                listOf(CivPlanBlock(crop, if (immature) "minecraft:wheat[age=1]" else "minecraft:wheat[age=7]",
                    if (immature) "minecraft:wheat[age=3]" else "minecraft:wheat[age=0]")),
                inputs = if (immature) mapOf("WHEAT_SEEDS" to 16L) else emptyMap(),
                outputs = if (immature) emptyMap() else mapOf("WHEAT" to 1L), durationMillis = 4_000,
                status = if (immature) "fertilizing" else "working-field", focus = crop)
            h.work = selected
            h.owner.pulse(pause.retryAt - 1_000)
            h.actor().plan.worldWork shouldBe selected
            h.actor().outputReturn shouldBe null
            returns shouldBe 1
        }
    }
})
