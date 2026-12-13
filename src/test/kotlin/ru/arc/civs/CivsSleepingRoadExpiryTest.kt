package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Bukkit
import org.bukkit.Material
import java.util.UUID

class CivsSleepingRoadExpiryTest : FunSpec({
    for (started in listOf(false, true)) test("a frozen night rechecks only a selected repair, work started $started") {
        residentRuntime { h ->
            val floor = requireNotNull(h.assignRoadUpkeep().upkeep).floor
            h.city = h.city.copy(inventory = CivInventory(CivStorageMode.PHYSICAL), stock = Stock(),
                workers = h.city.workers.map { CivsEquipment.collectSupplies(it, mapOf("COBBLESTONE" to 3L)) })
            val initial = h.city
            h.world.getBlockAt(floor.x, floor.y, floor.z).type = Material.DIRT
            val checked = CivsRoadWorld(h.paper.createSimplePlugin("NightExpiry"), { listOf(h.city) }, { _, _, _ -> true }, { false })
            val native = mockk<CivsWorld>()
            var tick = 0
            every { native.captureRoadUpkeep(any(), any(), any(), any()) } answers {
                checked.captureRoadUpkeep(firstArg(), secondArg(), thirdArg(), arg(3))
            }
            val roads = CivsRoadMaintenance(native, registerSurface = { _, _ -> }, currentTick = { tick })
            roads.publish(h.city, roadAdmissionNetwork(h.city))
            h.workProvider = roads::plan
            h.navigationNow = 1_000L
            fun second(walk: Boolean = false) {
                if (walk) repeat(20) { h.navigate() }
                tick += 20
                h.navigationNow = 1_000L + tick * 50L
                h.owner.pulse(requireNotNull(h.navigationNow))
            }
            h.world.time = 8_000
            h.owner.pulse(1_000)
            if (started) {
                for (i in 1..25) if (h.observedWork() == 0L) second(walk = true) else break
                (h.observedWork() in 1L..2_999L) shouldBe true
            }
            val accrued = h.observedWork()
            h.world.time = 18_000
            val actor = h.actor()
            for (i in 1..24) if (!actor.sleeping) second(walk = started) else break
            val pose = requireNotNull(actor.sleepPose)
            val plan = actor.plan
            val cycle = actor.cycle
            val work = requireNotNull(plan.worldWork)
            val before = h.workPlans
            roads.requirements(h.city)[h.workerId] shouldBe mapOf("COBBLESTONE" to 1L)
            roads.admitDevelopment(h.city) shouldBe false
            repeat(29) { second() }
            h.workPlans shouldBe before
            second()
            h.workPlans shouldBe before + 1
            (actor.plan === plan) shouldBe true
            (actor.cycle === cycle) shouldBe true
            h.observedWork() shouldBe accrued
            roads.admitDevelopment(h.city) shouldBe false

            for (p in work.changes) h.world.getBlockAt(p.position.x, p.position.y, p.position.z).blockData = Bukkit.createBlockData(p.after)
            h.owner.terrainChanged(h.world.uid, work.changes.map { it.position })
            checked.roadUpkeepPending(h.city, work) shouldBe false
            repeat(30) {
                second()
                roads.backfillSurfaces(h.city) { id -> h.owner.canReassign(h.city.id, id) }
            }
            h.workPlans shouldBe before + 2
            roads.requirements(h.city).isEmpty() shouldBe true
            roads.admitDevelopment(h.city) shouldBe true
            actor.plan.worldWork shouldBe null
            repeat(31) { second() }
            h.workPlans shouldBe before + 2
            (actor.sleepPose === pose) shouldBe true
            h.deliveries shouldBe 0
            h.city shouldBe initial
        }
    }

    test("a new daytime construction order takes precedence over the sleeping builder's road plan") {
        residentRuntime { h ->
            val work = h.assignRoadUpkeep()
            h.city = h.city.copy(inventory = CivInventory(CivStorageMode.PHYSICAL), stock = Stock())
            h.world.time = 18_000
            h.owner.pulse(2_000)
            val actor = h.actor()
            actor.sleeping shouldBe true
            actor.plan.worldWork shouldBe work
            val target = requireNotNull(h.city.building(work.buildingId)).copy(id = UUID.randomUUID(),
                type = BuildingType.HOUSE, phase = BuildingPhase.CONSTRUCTING, schematicId = "house1",
                entrance = CivPosition(30, 64, 0), control = CivPosition(30, 64, 0), anchor = CivPosition(30, 64, 0),
                bounds = CivBox(CivPosition(28, 64, -2), CivPosition(32, 68, 2)))
            val order = CivConstruction(UUID.randomUUID(), target.id, 1, 2, 0, ConstructionPhase.WAITING_MATERIALS,
                Stock(), plannedBuilding = target, batches = CivConstructionBatches(2, 16), materials = mapOf("STONE" to 1L),
                payment = CivConstructionPayment(awaiting = mapOf("STONE" to 1L)), workCredit = 0)
            h.city = CivsRules.validate(h.city.copy(buildings = h.city.buildings + target, construction = order))
            h.world.time = 23_001
            h.owner.pulse(3_000)
            actor.sleeping shouldBe false
            actor.plan.token.constructionId shouldBe order.id
            actor.plan.idleReason shouldBe "waiting-materials"
            actor.plan.worldWork shouldBe null
            h.deliveries shouldBe 0
            h.city.construction shouldBe order
        }
    }
})
