package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CompletableFuture
import org.bukkit.Bukkit
import ru.arc.paper.api.ArcSchematicSnapshot

private class StairSite(h: ServiceScenario, stone: Int, temporaryPath: Boolean = false) {
    init { h.world.loadChunk(0, -1) }
    private val old = h.incrementalPlacement().city
    val order = requireNotNull(old.construction)
    private val route = (0..12).map { CivPosition(it, if (it < 7) 63 else 64, 0) } +
        (1..3).map { CivPosition(12, 64, it) } + (13..15).map { CivPosition(it, 64, 3) }
    private val caps = (-1..1).map { CivPlanBlock(CivPosition(7, 63, it), "minecraft:dirt", CivsStreetStairs.BED) }
    private val land = CivTerraformPlan(CivBox(caps.first().position, caps.last().position), caps, route, 63, 0, 3)
    private val raw = requireNotNull(h.store.loadPlan(order.id).join()).copy(terrain = land)
    val plan = if (!temporaryPath) raw else CivsStreetStairs.preparePaths(raw, CivsStreetStairs.batches(raw, old.style, 1))
    val current = order.copy(batches = CivConstructionBatches(4, 16, true, old.style), workRequired = 4,
        workDone = 1, workCredit = 3, blocksRequired = 8, blocksPlaced = 3, preparationWorkplace = route[5],
        materials = order.materials.orEmpty() + CivsStreetStairs.bill)
    val city = CivsRules.validate(old.copy(autonomy = CivAutonomy(), construction = current,
        workers = old.workers.mapIndexed { i, w -> if (i == 0)
            CivsEquipment.collectSupplies(w, mapOf("COBBLESTONE" to stone.toLong(), "STONE" to 1L)) else w }))
    val row = requireNotNull(civsConstructionBatches(plan, current)[1].stair)
    init {
        val snapshot = mockk<ArcSchematicSnapshot>(relaxed = true)
        every { h.store.load() } returns CompletableFuture.completedFuture(listOf(city))
        every { h.store.loadPlan(order.id) } returns CompletableFuture.completedFuture(plan)
        every { h.blueprints.recover(plan) } returns CompletableFuture.completedFuture(snapshot)
        every { h.citizens.constructionReady(city.id, order.id) } returns true
    }
}

class CivsStreetStairPaymentTest : FunSpec({
    for (clear in listOf(false, true)) test("unpaid paused stair is rechecked once at boot, safe verge=$clear") {
        serviceScenario(nativeGeometry = true) { h ->
            val fixture = StairSite(h, 3)
            val paused = fixture.current.copy(phase = ConstructionPhase.PAUSED, failure = "protected-terrain")
            val city = CivsRules.validate(fixture.city.copy(construction = paused))
            every { h.store.load() } returns CompletableFuture.completedFuture(listOf(city))
            var checks = 0
            every { h.worldAdapter.streetStep(fixture.plan, h.owner, fixture.row, any(), any()) } answers {
                arg<(() -> Boolean)?>(3) shouldBe null
                checks++
                if (clear) CompletableFuture.completedFuture(Unit)
                else CompletableFuture.failedFuture(CivsRejection("protected-terrain"))
            }
            h.start()
            h.tickUntil("check paused stair") { checks > 0 }
            repeat(3) { h.tick() }
            checks shouldBe 1
            if (clear) {
                val released = h.saves.single().first
                released.construction shouldBe paused.copy(phase = ConstructionPhase.READY_TO_PLACE, failure = null)
                released.workers shouldBe city.workers
            } else {
                h.saves.isEmpty() shouldBe true
                h.service.settlements().single().construction shouldBe paused
            }
        }
    }

    test("an unloaded verge waits five seconds and a late failed recheck cannot release a changed pause") {
        serviceScenario(nativeGeometry = true) { h ->
            val fixture = StairSite(h, 3)
            val paused = fixture.current.copy(phase = ConstructionPhase.PAUSED, failure = "protected-terrain")
            val city = CivsRules.validate(fixture.city.copy(construction = paused))
            every { h.store.load() } returns CompletableFuture.completedFuture(listOf(city))
            var checks = 0
            every { h.worldAdapter.streetStep(fixture.plan, h.owner, fixture.row, any(), any()) } answers {
                arg<(() -> Boolean)?>(3) shouldBe null
                checks++
                CompletableFuture.failedFuture(CivsRejection("chunk-unloaded"))
            }
            h.start()
            h.tickUntil("first stair check") { checks == 1 }
            h.time += 4_999L
            h.tick()
            h.saves.isEmpty() shouldBe true
            checks shouldBe 1
            h.time += 2L
            h.tickUntil("delayed check after chunk wait") { checks == 2 }
            repeat(6) { h.tick() } // The temporary failure has rearmed its timer.
            val changed = paused.copy(failure = "lands-denied")
            h.replaceCityInMemory(city.copy(construction = changed))
            h.time += 5_001L
            repeat(3) { h.tick() }
            checks shouldBe 2
            h.saves.isEmpty() shouldBe true
            h.service.settlements().single().construction shouldBe changed
        }
    }

    for (reason in listOf("chunk-capacity", "chunk-unavailable")) test("leased chunk waits before retrying verge after $reason") {
        serviceScenario(nativeGeometry = true) { h ->
            val fixture = StairSite(h, 3)
            val paused = fixture.current.copy(phase = ConstructionPhase.PAUSED, failure = "protected-terrain")
            val city = CivsRules.validate(fixture.city.copy(construction = paused))
            every { h.store.load() } returns CompletableFuture.completedFuture(listOf(city))
            var checks = 0
            every { h.worldAdapter.streetStep(fixture.plan, h.owner, fixture.row, any(), any()) } answers {
                arg<(() -> Boolean)?>(3) shouldBe null
                if (++checks == 1) CompletableFuture.failedFuture(CivsRejection(reason))
                else CompletableFuture.completedFuture(Unit)
            }
            h.start()
            h.tickUntil("first stair check") { checks == 1 }
            repeat(6) { h.tick() }
            h.time += 29_999L
            repeat(3) { h.tick() }
            checks shouldBe 1
            h.saves.isEmpty() shouldBe true
            h.time += 2L
            h.tickUntil("resume after chunk lease") { h.saves.isNotEmpty() }
            checks shouldBe 2
            val released = h.saves.single().first
            released.construction shouldBe paused.copy(phase = ConstructionPhase.READY_TO_PLACE, failure = null)
            released.workers shouldBe city.workers
        }
    }

    for (success in listOf(false, true)) test("late verge check success=$success cannot change a different pause") {
        serviceScenario(nativeGeometry = true) { h ->
            val fixture = StairSite(h, 3)
            val paused = fixture.current.copy(phase = ConstructionPhase.PAUSED, failure = "protected-terrain")
            val city = CivsRules.validate(fixture.city.copy(construction = paused))
            every { h.store.load() } returns CompletableFuture.completedFuture(listOf(city))
            val check = CompletableFuture<Unit>()
            var started = false
            every { h.worldAdapter.streetStep(fixture.plan, h.owner, fixture.row, any(), any()) } answers {
                started = true
                check
            }
            h.start()
            h.tickUntil("verge validation") { started }
            val changed = paused.copy(failure = "lands-denied")
            h.replaceCityInMemory(city.copy(construction = changed))
            if (success) check.complete(Unit) else check.completeExceptionally(CivsRejection("world-changed"))
            repeat(3) { h.tick() }
            h.saves.isEmpty() shouldBe true
            h.service.settlements().single().construction shouldBe changed
        }
    }

    test("a protected building batch is not eligible just because the order contains a staircase") {
        serviceScenario(nativeGeometry = true) { h ->
            val fixture = StairSite(h, 3)
            val paused = fixture.current.copy(phase = ConstructionPhase.PAUSED, failure = "protected-terrain",
                workDone = 2, workCredit = 2, blocksPlaced = 6, materials = fixture.order.materials)
            val city = CivsRules.validate(fixture.city.copy(construction = paused))
            every { h.store.load() } returns CompletableFuture.completedFuture(listOf(city))
            h.start()
            repeat(3) { h.tick() }
            h.saves.isEmpty() shouldBe true
            h.service.settlements().single().construction shouldBe paused
            io.mockk.verify(exactly = 0) { h.worldAdapter.streetStep(any(), any(), any(), any(), any()) }
        }
    }

    for (temporaryPath in listOf(false, true)) for ((stone, retry) in listOf(2 to false, 3 to false, 3 to true))
        test("street row waits for both payment and chunk acknowledgement with $stone stone, retry=$retry, path=$temporaryPath") {
        lateinit var storage: CivsStorage
        serviceScenario(nativeGeometry = true, storageFactory = { CivsStorage(it) { emptyArray() }.also { storage = it } }) { h ->
            val fixture = StairSite(h, stone, temporaryPath)
            fixture.row.cells.all { it.before == if (temporaryPath) CivsStreetStairs.PATH else CivsStreetStairs.BED } shouldBe true
            val city = fixture.city
            val order = fixture.order
            val row = fixture.row
            val plan = fixture.plan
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
