package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import ru.arc.paper.npc.PacketNpcPose
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.math.hypot

class CivsTavernShelterEgressTest : FunSpec({
    test("the innkeeper walks over a carpeted ledge to the reserved sleeping floor") {
        residentRuntime { h ->
            for (x in -1..2) for (z in -2..1) h.world.loadChunk(x, z)
            val tavern = CivBuilding(UUID.randomUUID(), BuildingType.TAVERN, 2, CivPosition(8, 63, 3), 0,
                "tavern2", CivBox(CivPosition(3, 63, -3), CivPosition(14, 69, 2)), CivPosition(8, 64, 3),
                BuildingPhase.ACTIVE, control = CivPosition(14, 64, 0))
            h.city = h.city.copy(buildings = h.city.buildings + tavern,
                workers = h.city.workers.map { it.copy(assignment = tavern.id, homeId = tavern.id) })
            val room = (4..8).flatMap { x -> (-2..2).map { z -> CivPosition(x, 64, z) } }
            h.sleepingFloorSource = { b -> CompletableFuture.completedFuture(
                CivSleepingFloorMask(if (b.id == tavern.id) room else emptyList())) }
            for (p in room) h.world.getBlockAt(p.x, p.y, p.z).type = Material.CYAN_CARPET

            // Auto2's clear way out of the service area rises from whole-block feet to a carpeted top.
            // The test walls isolate that edge; the sleeping room on the other side is modeled.
            for (x in 11..13) for (z in -1..1) {
                if (z == 0 && x in 11..12) continue
                for (y in 64..68) h.world.getBlockAt(x, y, z).type = Material.STONE
            }
            h.world.getBlockAt(11, 64, 0).type = Material.COBBLESTONE
            h.world.getBlockAt(11, 65, 0).type = Material.CYAN_CARPET
            val start = Location(h.world, 12.5, 64.0, .5)
            val crest = CitizenPoint(11.5, 65.0625, .5)
            // Neither two full blocks nor insufficient headroom are a legal step.
            citizenStepHeightAllowed(64.0, 66.0) shouldBe false
            citizenStepHeightAllowed(64.0, 65.125) shouldBe false
            h.world.getBlockAt(11, 66, 0).type = Material.STONE
            citizenPacketStepClear(h.world, start.point(), crest, allowDoors = false) shouldBe false
            h.world.getBlockAt(11, 66, 0).type = Material.AIR
            citizenPacketStepClear(h.world, start.point(), crest, allowDoors = false) shouldBe true
            citizenPacketStepClear(h.world, crest, start.point(), allowDoors = false) shouldBe true

            h.navigationNow = 2_000
            val npc = h.actor().npc
            npc.teleport(start)
            h.world.time = 13_000
            h.owner.pulse(2_000)
            var crossed = false
            for (tick in 1..400) {
                val before = requireNotNull(h.owner.residentFeet(h.workerId))
                h.navigate()
                if (tick % 20 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                val actual = requireNotNull(h.owner.residentFeet(h.workerId))
                citizenPacketBodyClear(h.world, actual.point(), false) shouldBe true
                (hypot(actual.x - before.x, actual.z - before.z) <= .118251) shouldBe true
                if (actual.blockX == 11 && actual.y == crest.y) crossed = true
                if (npc.pose == PacketNpcPose.SLEEPING) break
            }
            withClue(h.navigationState()) {
                crossed shouldBe true
                npc.pose shouldBe PacketNpcPose.SLEEPING
                h.actor().shelterHome shouldBe tavern.id
                val feet = requireNotNull(h.owner.residentFeet(h.workerId))
                citizenArrived(feet, requireNotNull(h.actor().shelterFeet)) shouldBe true
                (CivPosition(feet.blockX, feet.blockY, feet.blockZ) in room) shouldBe true
                feet.y shouldBe 64.0625
            }
            h.deliveries shouldBe 0
        }
    }
})
