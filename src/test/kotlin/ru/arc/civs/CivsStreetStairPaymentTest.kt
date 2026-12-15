package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import org.bukkit.Bukkit
import ru.arc.paper.api.ArcSchematicSnapshot

class CivsStreetStairPaymentTest : FunSpec({
    for ((stone, retry) in listOf(2 to false, 3 to false, 3 to true))
        test("street row waits for both payment and chunk acknowledgement with $stone stone and retry=$retry") {
        lateinit var storage: CivsStorage
        serviceScenario(nativeGeometry = true, storageFactory = { CivsStorage(it) { emptyArray() }.also { storage = it } }) { h ->
            h.world.loadChunk(0, -1)
            val placement = h.incrementalPlacement()
            val old = placement.city
            val order = requireNotNull(old.construction)
            val snapshot = mockk<ArcSchematicSnapshot>(relaxed = true)
            val route = (0..12).map { CivPosition(it, if (it < 7) 63 else 64, 0) }
            val caps = (-1..1).map { CivPlanBlock(CivPosition(7, 63, it), "minecraft:dirt", CivsStreetStairs.BED) }
            val land = CivTerraformPlan(CivBox(caps.first().position, caps.last().position), caps, route, 63, 0, 3)
            val plan = requireNotNull(h.store.loadPlan(order.id).join()).copy(terrain = land)
            val current = order.copy(batches = CivConstructionBatches(4, 16, true, old.style), workRequired = 4,
                workDone = 1, workCredit = 3, blocksRequired = 8, blocksPlaced = 3, preparationWorkplace = route[5],
                materials = order.materials.orEmpty() + CivsStreetStairs.bill)
            val city = CivsRules.validate(old.copy(autonomy = CivAutonomy(), construction = current,
                workers = old.workers.mapIndexed { i, w -> if (i == 0)
                    CivsEquipment.collectSupplies(w, mapOf("COBBLESTONE" to stone.toLong(), "STONE" to 1L)) else w }))
            val row = requireNotNull(civsConstructionBatches(plan, current)[1].stair)
            val payments = mutableListOf<CivInventoryTransaction>()
            val events = mutableListOf<String>()
            val applied = CompletableFuture<Unit>()
            var durable = CompletableFuture<Unit>()
            storage.persistStreetRowNative = { capture, written ->
                capture shouldBe plan
                written shouldBe row
                events += "saving chunks"
                durable
            }
            every { h.store.load() } returns CompletableFuture.completedFuture(listOf(city))
            every { h.store.loadPlan(order.id) } returns CompletableFuture.completedFuture(plan)
            every { h.blueprints.recover(plan) } returns CompletableFuture.completedFuture(snapshot)
            every { h.citizens.constructionReady(city.id, order.id) } returns true
            every { h.store.saveInventoryTransaction(any()) } answers {
                val receipt = firstArg<CivInventoryTransaction>()
                payments += receipt
                events += "paid"
                CompletableFuture.completedFuture(receipt)
            }
            every { h.store.deleteInventoryTransaction(any()) } returns CompletableFuture.completedFuture(true)
            every { h.worldAdapter.streetStep(plan, h.owner, row, any(), any()) } answers {
                val check = arg<(() -> Boolean)?>(3)
                if (check == null) {
                    events += "checked"
                    CompletableFuture.completedFuture(Unit)
                } else {
                    check() shouldBe true
                    events += "applied"
                    for ((pos, _, data) in row.cells)
                        h.world.getBlockAt(pos.x, pos.y, pos.z).setBlockData(Bukkit.createBlockData(data), false)
                    row.cells.forEach(arg<(CivPlanBlock) -> Unit>(4))
                    applied
                }
            }
            h.start()
            if (stone == 2) {
                val waiting = h.saves.last().first
                waiting.construction?.phase shouldBe ConstructionPhase.WAITING_MATERIALS
                waiting.construction?.payment?.awaiting shouldBe CivsStreetStairs.bill
                waiting.workers shouldBe city.workers
                payments.isEmpty() shouldBe true
                events shouldBe listOf("checked")
            } else {
                events shouldBe listOf("checked")
                payments.isEmpty() shouldBe true
                val paid = h.saves.single().first
                paid.construction?.payment?.reservedBatch shouldBe 1
                paid.construction?.materials shouldBe order.materials
                CivsEquipment.plainCount(paid.workers.first(), "COBBLESTONE") shouldBe 0
                h.commit()
                events shouldBe listOf("checked", "applied")
                applied.complete(Unit)
                h.tick()
                events shouldBe listOf("checked", "applied", "saving chunks")
                h.saves.size shouldBe 1
                if (retry) {
                    durable.completeExceptionally(CivsNativePersistenceRetry("region busy"))
                    h.tick()
                    durable = CompletableFuture()
                    h.time += 4_999L
                    h.tick()
                    events.size shouldBe 3
                    h.time += 2L
                    h.tickUntil("retry the paid row") { events.size == 5 }
                    events.takeLast(2) shouldBe listOf("applied", "saving chunks")
                    h.saves.size shouldBe 1
                    h.service.settlements().single().construction?.payment?.reservedBatch shouldBe 1
                }
                durable.complete(Unit)
                h.tick()
                val finished = h.saves.last().first
                finished.construction?.workDone shouldBe 2
                finished.construction?.blocksPlaced shouldBe 6
                h.commit()
                h.tickUntil("first schematic payment") { payments.size == 1 }
                payments.last().after.construction?.materials shouldBe mapOf("OAK_PLANKS" to 1L)
            }
        }
    }
})
