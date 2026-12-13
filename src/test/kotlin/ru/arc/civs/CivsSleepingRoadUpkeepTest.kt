package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Location
import ru.arc.paper.npc.PacketNpcPose

class CivsSleepingRoadUpkeepTest : FunSpec({
    for (selected in listOf(true, false)) test("a sleeping builder defers road probes until dawn with selected work $selected") {
        residentRuntime { h ->
            h.assignRoadUpkeep()
            h.city = h.city.copy(inventory = CivInventory(CivStorageMode.PHYSICAL), stock = Stock())
            val city = h.city
            var tick = 0
            var probes = 0
            var damaged = selected
            val native = mockk<CivsWorld>()
            every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
                probes++
                if (damaged) roadAdmissionWork(firstArg(), thirdArg()) else null
            }
            val roads = CivsRoadMaintenance(native, currentTick = { tick })
            roads.publish(city, roadAdmissionNetwork(city))
            h.workProvider = roads::plan
            fun pulse() {
                tick += 20
                h.owner.pulse(1_000L + tick * 50L)
            }
            pulse()
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, -.5, 64.0, .5))
            h.world.time = 12_000
            pulse()
            val pose = requireNotNull(actor.sleepPose)
            val plan = actor.plan
            val cycle = actor.cycle
            val before = probes
            (before > 0) shouldBe true
            (plan.worldWork?.upkeep != null) shouldBe selected
            val demand = roads.requirements(city)
            demand.isNotEmpty() shouldBe selected

            for (time in listOf(13_000L, 18_000L, 23_000L)) {
                h.world.time = time
                pulse()
            }
            probes shouldBe before
            (actor.plan === plan) shouldBe true
            (actor.cycle === cycle) shouldBe true
            (actor.sleepPose === pose) shouldBe true
            actor.npc.pose shouldBe PacketNpcPose.SLEEPING
            roads.requirements(city) shouldBe demand
            if (selected) roads.admitDevelopment(city) shouldBe false
            h.observedWork() shouldBe 0L
            h.deliveries shouldBe 0
            h.city shouldBe city

            damaged = !selected
            h.world.time = 23_001
            pulse()
            (probes > before) shouldBe true
            actor.npc.pose shouldBe PacketNpcPose.STANDING
            (actor.plan.worldWork?.upkeep != null) shouldBe damaged
            roads.requirements(city).isNotEmpty() shouldBe damaged
            h.deliveries shouldBe 0
        }
    }

    test("night rest does not hide a changed delivery token or a new assignment") {
        residentRuntime { h ->
            h.assignRoadUpkeep()
            h.owner.pulse(2_000)
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, -.5, 64.0, .5))
            h.world.time = 13_000
            h.owner.pulse(3_000)
            val pose = requireNotNull(actor.sleepPose)
            val worker = h.city.workers.single()
            val changed = worker.copy(nextDeliveryAt = worker.nextDeliveryAt + 1)
            h.work = null
            h.city = h.city.copy(workers = listOf(changed))
            h.owner.pulse(4_000)
            actor.plan.token.nextDeliveryAt shouldBe changed.nextDeliveryAt
            actor.plan.worldWork shouldBe null
            actor.plan.idleReason shouldBe "no-construction"
            (actor.sleepPose === pose) shouldBe true

            h.city = h.city.copy(workers = listOf(changed.copy(assignment = null)))
            h.owner.pulse(5_000)
            actor.plan.token.assignmentId shouldBe null
            actor.plan.type shouldBe null
            actor.plan.idleReason shouldBe "unassigned"
            h.deliveries shouldBe 0
            h.observedWork() shouldBe 0L
        }
    }
})
