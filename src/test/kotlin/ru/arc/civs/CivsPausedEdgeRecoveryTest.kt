package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import ru.arc.paper.api.ArcSchematicSnapshot

private class PausedEarthworkSite(h: ServiceScenario, payment: CivConstructionPayment? = CivConstructionPayment(1),
    batch: Int = 1, admin: Boolean = false, reason: String = "world-changed") {
    private val original = h.incrementalPlacement().city
    private val order = requireNotNull(original.construction)
    private val route = (0..15).map { CivPosition(it, 64, 3) }
    private val approach = CivPlanBlock(CivPosition(1, 63, 3), "minecraft:air", "minecraft:dirt")
    private val edge = CivPlanBlock(CivPosition(13, 66, 0), "minecraft:dirt", "minecraft:air")
    val cells = listOf(edge)
    val plan = requireNotNull(h.store.loadPlan(order.id).join()).copy(adminPlacement = admin,
        terrain = CivTerraformPlan(CivBox(CivPosition(0, 63, 0), CivPosition(15, 66, 4)), listOf(approach, edge),
            route, 63, 1, 1, platformEdgeCells = setOf(edge.position)))
    val paused = order.copy(phase = ConstructionPhase.PAUSED, failure = reason, workDone = batch,
        workRequired = 4, workCredit = 2, blocksRequired = 4, blocksPlaced = batch, preparationWorkplace = route[8],
        batches = CivConstructionBatches(4, 16, atomicPairs = true), payment = payment,
        cost = if (payment == null) CivsAutonomy.cost(plan.building.type, plan.building.level, order.materials) else order.cost)
    val city = CivsRules.validate(original.copy(autonomy = CivAutonomy(), construction = paused))

    init {
        val snapshot = mockk<ArcSchematicSnapshot>(relaxed = true)
        every { h.store.load() } returns CompletableFuture.completedFuture(listOf(city))
        every { h.store.loadPlan(order.id) } returns CompletableFuture.completedFuture(plan)
        every { h.blueprints.recover(plan) } returns CompletableFuture.completedFuture(snapshot)
        every { h.citizens.constructionReady(city.id, order.id) } returns true
    }
}

class CivsPausedEdgeRecoveryTest : FunSpec({
    val payments = listOf("reserved" to CivConstructionPayment(1), "unreserved" to CivConstructionPayment(), "legacy prepaid" to null)
    for ((name, payment) in payments) test("boot verifies the frozen edge batch before releasing a $name pause") {
        serviceScenario(nativeGeometry = true) { h ->
            val site = PausedEarthworkSite(h, payment)
            val proof = CompletableFuture<Unit>()
            every { h.worldAdapter.checkPausedEarthwork(site.plan, h.owner, site.cells, 1) } returns proof
            h.start()
            h.saves.isEmpty() shouldBe true
            h.service.settlements().single().construction shouldBe site.paused

            proof.complete(Unit)
            h.tickUntil("save the verified earthwork resume") { h.saves.isNotEmpty() }
            val resumed = h.saves.single().first
            resumed.construction shouldBe site.paused.copy(phase = ConstructionPhase.READY_TO_PLACE, failure = null)
            resumed.workers shouldBe site.city.workers
            h.service.settlements().single().construction shouldBe site.paused
            verify(exactly = 1) { h.worldAdapter.checkPausedEarthwork(site.plan, h.owner, site.cells, 1) }
            verify(exactly = 0) { h.worldAdapter.applyTerraform(any(), any(), any(), any(), any(), any()) }
            verify(exactly = 0) { h.store.saveInventoryTransaction(any()) }
        }
    }

    for (clear in listOf(true, false)) test("boot proves an obstructed edge once before resuming, clear=$clear") {
        serviceScenario(nativeGeometry = true) { h ->
            val site = PausedEarthworkSite(h, reason = "platform-edge-obstructed")
            val proof = CompletableFuture<Unit>()
            var checks = 0
            every { h.worldAdapter.checkPausedEarthwork(site.plan, h.owner, site.cells, 1) } answers { checks++; proof }
            h.start()
            h.tickUntil("inspect a paused edge") { checks == 1 }
            h.saves.isEmpty() shouldBe true
            if (clear) proof.complete(Unit) else proof.completeExceptionally(CivsRejection("platform-edge-obstructed",
                mapOf("edge_obstacle" to "up-overhead-snow", "x" to "private-position", "world" to "private-world")))
            if (clear) {
                h.tickUntil("save verified recovery") { h.saves.isNotEmpty() }
                h.saves.single().first.construction shouldBe site.paused.copy(phase = ConstructionPhase.READY_TO_PLACE, failure = null)
            } else {
                h.time += 10_000L
                repeat(8) { h.tick() }
                h.saves.isEmpty() shouldBe true
                val snapshot = h.service.debugState("stalls", null, null)
                val entry = (snapshot["entries"] as List<*>).single() as Map<*, *>
                (entry["construction"] as Map<*, *>)["edge_obstacle"] shouldBe "up-overhead-snow"
                snapshot.toString().contains("private-") shouldBe false
                val counts = h.service.debugState("counts", null, null)
                counts["total"] shouldBe 1
                counts["sampled"] shouldBe 1
                counts["order_paused"] shouldBe 1
                counts.values.all { it is Int && it >= 0 } shouldBe true
                counts.keys.any { it.contains("snow") || it.contains("private") || it.contains("obstacle") } shouldBe false
                h.service.debugState("counts", null, null) shouldBe counts
            }
            h.service.settlements().single().construction shouldBe site.paused
            verify(exactly = 1) { h.worldAdapter.checkPausedEarthwork(site.plan, h.owner, site.cells, 1) }
            verify(exactly = 0) { h.worldAdapter.applyTerraform(any(), any(), any(), any(), any(), any()) }
            verify(exactly = 0) { h.store.saveInventoryTransaction(any()) }
        }
    }

    test("a paid resumed earthwork reaches native placement without repeating its debit") {
        serviceScenario(nativeGeometry = true) { h ->
            val site = PausedEarthworkSite(h)
            var began = false
            every { h.worldAdapter.checkPausedEarthwork(site.plan, h.owner, site.cells, 1) } returns
                CompletableFuture.completedFuture(Unit)
            every { h.worldAdapter.applyTerraform(site.plan, h.owner, site.cells, 1, any(), any()) } answers {
                began = true
                CompletableFuture<Unit>()
            }
            h.start()
            h.tickUntil("save edge recovery") { h.saves.size == 1 }
            h.commit()
            h.tickUntil("enter the previously reserved batch") { h.saves.size == 2 }
            val placing = h.saves.last().first
            placing.construction shouldBe site.paused.copy(phase = ConstructionPhase.PLACING, failure = null)
            placing.workers shouldBe site.city.workers
            began shouldBe false
            h.commit()
            h.tickUntil("resume native earthwork") { began }
            verify(exactly = 0) { h.store.saveInventoryTransaction(any()) }
        }
    }

    test("an obstruction is published with the saved pause even if retention ran while saving") {
        serviceScenario(nativeGeometry = true) { h ->
            val site = PausedEarthworkSite(h, reason = "platform-edge-obstructed")
            var began = false
            val native = CompletableFuture<Unit>()
            every { h.worldAdapter.checkPausedEarthwork(site.plan, h.owner, site.cells, 1) } returns
                CompletableFuture.completedFuture(Unit)
            every { h.worldAdapter.applyTerraform(site.plan, h.owner, site.cells, 1, any(), any()) } answers {
                began = true
                native
            }
            h.start()
            h.tickUntil("save verified resume") { h.saves.size == 1 }
            h.commit()
            h.tickUntil("save active batch") { h.saves.size == 2 }
            h.commit()
            h.tickUntil("enter native batch") { began }
            native.completeExceptionally(CivsRejection("platform-edge-obstructed",
                mapOf("edge_obstacle" to "up-overhead-gravel")))
            h.tickUntil("save new pause") { h.saves.size == 3 }
            h.paper.performTicks(25)
            h.commit()
            h.tickUntil("publish new pause") { h.service.settlements().single().construction?.phase == ConstructionPhase.PAUSED }
            val entry = (h.service.debugState("stalls", null, null)["entries"] as List<*>).single() as Map<*, *>
            (entry["construction"] as Map<*, *>)["edge_obstacle"] shouldBe "up-overhead-gravel"
        }
    }

    for ((name, payment) in payments) test("only a paid edge can find snow in place of its original soil, $name") {
        serviceScenario(nativeGeometry = true) { h ->
            val site = PausedEarthworkSite(h, payment, reason = "platform-edge-obstructed")
            for (x in -1..2) for (z in -1..1) h.world.loadChunk(x, z)
            CivsWorld(h.plugin, h.tasks, nanoTime = { 0L }) { listOf(site.city) }.use { world ->
                val point = site.cells.single().position
                val block = h.world.getBlockAt(point.x, point.y, point.z)
                h.world.getBlockAt(point.x, point.y - 1, point.z).type = org.bukkit.Material.DIRT
                val paid = payment == null || payment.reservedBatch == site.paused.workDone
                for (state in listOf(org.bukkit.Material.DIRT, org.bukkit.Material.SNOW, org.bukkit.Material.SHORT_GRASS)) {
                    block.type = state
                    val proof = world.checkPausedEarthwork(site.plan, h.owner, site.cells, 1)
                    h.tickUntil("native check") { proof.isDone }
                    proof.isCompletedExceptionally shouldBe (!paid && state != org.bukkit.Material.DIRT)
                    block.type shouldBe state
                }
            }
        }
    }

    for (reason in listOf("world-changed", "lands-denied")) test("an earthwork probe denied by $reason leaves the pause in place") {
        serviceScenario(nativeGeometry = true) { h ->
            val site = PausedEarthworkSite(h)
            every { h.worldAdapter.checkPausedEarthwork(site.plan, h.owner, site.cells, 1) } returns
                CompletableFuture.failedFuture(CivsRejection(reason))
            h.start()
            h.time += 10_000L
            repeat(8) { h.tick() }
            h.saves.isEmpty() shouldBe true
            h.service.settlements().single().construction shouldBe site.paused
            verify(exactly = 1) { h.worldAdapter.checkPausedEarthwork(site.plan, h.owner, site.cells, 1) }
        }
    }

    for (known in listOf(true, false)) test("only a save refused before admission can retry a successful proof, known=$known") {
        serviceScenario(nativeGeometry = true) { h ->
            val site = PausedEarthworkSite(h)
            var checks = 0
            every { h.worldAdapter.checkPausedEarthwork(site.plan, h.owner, site.cells, 1) } answers {
                checks++
                CompletableFuture.completedFuture(Unit)
            }
            h.start()
            h.tickUntil("queue the resume write") { h.saves.size == 1 }
            h.saves.single().second.completeExceptionally(if (known)
                CivsStorageAdmissionRejected(RejectedExecutionException("queue full"))
            else IllegalStateException("unknown save outcome"))
            repeat(3) { h.tick() }
            h.time += 4_999L
            h.tick()
            checks shouldBe 1
            h.time += 2L
            if (known) {
                h.tickUntil("recheck the paused edge before saving") { h.saves.size == 2 }
                checks shouldBe 2
                h.saves.last().first.construction shouldBe site.paused.copy(phase = ConstructionPhase.READY_TO_PLACE, failure = null)
            } else {
                repeat(10) { h.tick() }
                checks shouldBe 1
                h.saves.size shouldBe 1
            }
            verify(exactly = 0) { h.store.saveInventoryTransaction(any()) }
        }
    }

    test("a temporarily unloaded chunk defers the earthwork probe") {
        serviceScenario(nativeGeometry = true) { h ->
            val site = PausedEarthworkSite(h)
            var checks = 0
            every { h.worldAdapter.checkPausedEarthwork(site.plan, h.owner, site.cells, 1) } answers {
                if (++checks == 1) CompletableFuture.failedFuture(CivsRejection("chunk-unloaded"))
                else CompletableFuture.completedFuture(Unit)
            }
            h.start()
            h.tickUntil("check the unloaded edge") { checks == 1 }
            repeat(3) { h.tick() }
            h.time += 4_999L
            h.tick()
            checks shouldBe 1
            h.saves.isEmpty() shouldBe true
            h.time += 2L
            h.tickUntil("retry the edge after its chunk wait") { h.saves.isNotEmpty() }
            checks shouldBe 2
            h.saves.single().first.construction shouldBe site.paused.copy(phase = ConstructionPhase.READY_TO_PLACE, failure = null)
        }
    }

    for (replacedCapture in listOf(false, true)) test("late earthwork proof cannot release a changed reservation or capture, capture=$replacedCapture") {
        serviceScenario(nativeGeometry = true) { h ->
            val site = PausedEarthworkSite(h)
            var started = false
            val proof = CompletableFuture<Unit>()
            every { h.worldAdapter.checkPausedEarthwork(site.plan, h.owner, site.cells, 1) } answers {
                started = true
                proof
            }
            h.start()
            h.tickUntil("probe the current reservation") { started }
            val current = if (replacedCapture) site.paused else site.paused.copy(payment = CivConstructionPayment())
            if (replacedCapture) every { h.store.planGeneration(listOf(site.plan.id)) } returns 1L
            else h.service.mutate(site.city.id) { CivsRules.changed(it, it.copy(construction = current)) }
            proof.complete(Unit)
            h.tick()
            h.saves.size shouldBe if (replacedCapture) 0 else 1
            if (!replacedCapture) h.commit()
            repeat(8) { h.tick() }
            h.saves.size shouldBe if (replacedCapture) 0 else 1
            h.service.settlements().single().construction shouldBe current
        }
    }

    val skippedBatches = listOf(Triple("approach before the marked edge", 0, false),
        Triple("admin capture", 1, true), Triple("schematic after the edge", 2, false))
    for ((name, batch, admin) in skippedBatches) test("boot skips the $name") {
        serviceScenario(nativeGeometry = true) { h ->
            val site = PausedEarthworkSite(h, payment = CivConstructionPayment(batch), batch = batch, admin = admin)
            h.start()
            repeat(5) { h.tick() }
            h.saves.isEmpty() shouldBe true
            h.service.settlements().single().construction shouldBe site.paused
            verify(exactly = 0) { h.worldAdapter.checkPausedEarthwork(any(), any(), any(), any()) }
        }
    }
})
