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
    for (case in listOf("clear", "dawn", "obstructed entrance")) test("night travel leaves Auto2's west window through the southern door, $case") {
        residentRuntime { h ->
            val dawn = case == "dawn"
            val obstructed = case == "obstructed entrance"
            for (x in -4..2) for (z in -2..2) h.world.loadChunk(x, z)
            // X/Z use the Auto2 plot offsets from (12288, 8360). Both exterior thresholds use the native dirt-path height.
            val tavern = CivBuilding(UUID.randomUUID(), BuildingType.TAVERN, 2, CivPosition(12, 63, 16), 0,
                "tavern2", CivBox(CivPosition(2, 60, 0), CivPosition(23, 75, 15)), CivPosition(12, 64, 16),
                BuildingPhase.ACTIVE, control = CivPosition(20, 64, 5))
            val hall = h.city.buildings.first { it.type == BuildingType.TOWN_HALL }.copy(
                bounds = CivBox(CivPosition(-50, 60, -12), CivPosition(-27, 75, 5)), entrance = CivPosition(-30, 64, 6),
                anchor = CivPosition(-30, 63, 6), control = CivPosition(-41, 64, -7))
            h.city = h.city.copy(radius = 80, buildings = listOf(tavern, hall),
                workers = h.city.workers.map { it.copy(assignment = tavern.id, homeId = hall.id) })
            val room = (-41..-37).flatMap { x -> (-4..0).map { z -> CivPosition(x, 64, z) } }
            h.sleepingFloorSource = { b -> CompletableFuture.completedFuture(
                CivSleepingFloorMask(if (b.id == hall.id) room else emptyList())) }
            // At the failed early endpoint the west and north faces are closed. The real double door is at z=12.
            for (y in 64..67) {
                for (x in 4..21) for (z in listOf(2, 12))
                    if (z != 12 || x !in 12..13) h.world.getBlockAt(x, y, z).type = Material.ACACIA_PLANKS
                for (z in 2..12) for (x in listOf(4, 21)) h.world.getBlockAt(x, y, z).type = Material.ACACIA_PLANKS
                for (x in -49..-28) for (z in listOf(-11, 4))
                    if (z != 4 || x != -30) h.world.getBlockAt(x, y, z).type = Material.ACACIA_PLANKS
                for (z in -11..4) for (x in listOf(-49, -28)) h.world.getBlockAt(x, y, z).type = Material.ACACIA_PLANKS
            }
            for (p in listOf(tavern.entrance, hall.entrance))
                h.world.getBlockAt(p.x, p.y - 1, p.z).type = Material.DIRT_PATH
            if (obstructed) for (y in 64..65) h.world.getBlockAt(12, y, 16).type = Material.STONE
            val actor = h.actor()
            val actualCorner = Location(h.world, 5.5, 64.0, 3.5)
            actor.npc.teleport(actualCorner)
            h.navigationNow = 2_000
            h.world.time = 13_000
            h.owner.pulse(2_000)
            val reservation = requireNotNull(actor.shelter)
            var crossedTavernDoor = false
            var exitedTavern = false
            var reachedHallEntrance = false
            var enteredHall = false
            val first = actor.route?.target?.point()
            for (tick in 1..2500) {
                val before = actor.npc.location
                h.navigate()
                if (tick % 20 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                if (actor.sleeping) break
                val actual = actor.npc.location
                (hypot(actual.x - before.x, actual.z - before.z) <= .118251) shouldBe true
                citizenPacketBodyClear(h.world, actual.point(), false) shouldBe true
                if (actual.blockZ == 12 && actual.blockX in 12..13) crossedTavernDoor = true
                if (actual.blockX == 12 && actual.blockZ == 16 && actual.y == 63.9375) {
                    exitedTavern = true
                    if (dawn) {
                        h.world.time = 1_000
                        h.owner.pulse(requireNotNull(h.navigationNow) + 1_000)
                        break
                    }
                }
                if (actual.blockX == -30 && actual.blockZ == 6 && actual.y == 63.9375) reachedHallEntrance = true
                if (actual.blockX == -30 && actual.blockZ == 4) enteredHall = true
                actor.route?.authored?.let { it shouldBe reservation }
            }
            withClue("first=$first crossedTavernDoor=$crossedTavernDoor reachedHallEntrance=$reachedHallEntrance enteredHall=$enteredHall actual=${actor.npc.location.point()}") {
                first shouldBe if (obstructed) CitizenPoint(-29.5, 63.9375, 6.5) else CitizenPoint(12.5, 63.9375, 16.5)
                crossedTavernDoor shouldBe true
                exitedTavern shouldBe !obstructed
                reachedHallEntrance shouldBe !dawn
                enteredHall shouldBe !dawn
                actor.sleeping shouldBe !dawn
                if (dawn) {
                    actor.sheltering shouldBe false
                    actor.shelter shouldBe null
                    actor.npc.pose shouldBe PacketNpcPose.STANDING
                } else {
                    actor.npc.pose shouldBe PacketNpcPose.SLEEPING
                    val feet = requireNotNull(actor.sleepOrigin)
                    (CivPosition(feet.blockX, feet.blockY, feet.blockZ) in room) shouldBe true
                }
            }
            h.deliveries shouldBe 0
        }
    }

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
