package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.verifyOrder
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.inventory.EquipmentSlot
import java.util.UUID
import java.util.concurrent.CompletableFuture

class CivsResidentPackedFoodTest : FunSpec({
    test("the Auto3 resident eats carried bread on a stair lip and resumes walking when watched") {
        residentRuntime(workerId = UUID.fromString("138a51d0-5a6b-4eb9-b1bb-ce3fedbbba97")) { h ->
            h.background = true
            h.owner.residentLifeEnabled = true
            val viewer = h.paper.server.onlinePlayers.single()
            val nearby = viewer.location
            viewer.teleport(Location(h.world, 200.5, 64.0, .5))
            // Auto3 at (12965.64, 78, 9342.5), translated to the fixture. The hall plot ends just north of the steps.
            val hall = h.city.buildings.single().copy(phase = BuildingPhase.SITE, control = CivPosition(0, 66, -1),
                bounds = CivBox(CivPosition(-5, 64, -35), CivPosition(25, 89, -1)), entrance = CivPosition(-1, 66, 0))
            val resident = h.city.workers.single().copy(homeId = hall.id, hunger = 0,
                items = List(CivsEquipment.SLOTS) { if (it == CivsEquipment.BAG) CivResidentItem("BREAD", 3) else null },
                life = CivResidentLife(awakeMinutes = 358, lastMealMinute = 246, meals = 41))
            h.city = h.city.copy(buildings = listOf(hall), workers = listOf(resident), autonomy = CivAutonomy(),
                inventory = CivInventory(CivStorageMode.PHYSICAL))
            val stair = Bukkit.createBlockData("minecraft:oak_stairs[facing=west,half=bottom,shape=straight,waterlogged=false]")
            for (z in 0..1) {
                h.world.getBlockAt(0, 65, z).type = Material.DIRT_PATH
                h.world.getBlockAt(1, 65, z).blockData = stair
                h.world.getBlockAt(2, 64, z).blockData = stair
                h.world.getBlockAt(3, 63, z).type = Material.DIRT_PATH
            }
            val npc = h.actor().npc
            val at = Location(h.world, 2.64, 65.0, .5, 90f, 0f)
            npc.teleport(at)
            citizenPacketSupported(h.world, at.point()) shouldBe false
            citizenWalkingSupported(h.world, at.point()) shouldBe true
            var receipts = 0
            h.finishResidentMeal = { id, plan ->
                h.owner.validateResidentMeal(id, plan)
                h.city = CivsResidentLife.finishMeal(h.city, plan)
                receipts++
                CompletableFuture.completedFuture(h.city)
            }
            h.owner.pulse(2_000)
            h.usingMainHand shouldBe true
            // Losing the upper tread interrupts the first attempt even with a slab still below the feet.
            val step = h.world.getBlockAt(2, 64, 0)
            step.blockData = Bukkit.createBlockData("minecraft:oak_slab[type=bottom,waterlogged=false]")
            h.owner.pulse(3_000)
            h.usingMainHand shouldBe false
            h.city.workers.single() shouldBe resident
            step.blockData = stair
            for (now in 4_000L..8_000L step 1_000) h.owner.pulse(now)
            receipts shouldBe 0
            h.owner.pulse(8_800)
            h.owner.pulse(9_000)
            receipts shouldBe 1
            val fed = h.city.workers.single()
            fed.hunger shouldBe 18
            fed.life?.meals shouldBe 44L
            fed.life?.lastMealMinute shouldBe 358L
            CivsEquipment.plainCount(fed, "BREAD") shouldBe 0
            npc.location.point() shouldBe at.point()
            h.supplyRequests shouldBe 0

            viewer.teleport(nearby)
            h.navigationNow = 9_000
            for (tick in 1..120) {
                val before = npc.location
                h.navigate()
                if (tick % 20 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                val after = npc.location
                (kotlin.math.hypot(after.x - before.x, after.z - before.z) <= .119) shouldBe true
                citizenPacketBodyClear(h.world, after.point(), false) shouldBe true
                if (after.blockX != at.blockX || after.blockZ != at.blockZ) break
            }
            (npc.location.blockX != at.blockX || npc.location.blockZ != at.blockZ) shouldBe true
            h.world.chunkSnapshotCaptures shouldBe 0
            receipts shouldBe 1
        }
    }

    test("a resident carrying food eats at the supported current position without requesting a route") {
        residentRuntime { h ->
            h.city = h.city.copy(workers = h.city.workers.map { it.copy(hunger = 14, inventory = mapOf("BREAD" to 4L)) })
            h.owner.residentLifeEnabled = true
            var meals = 0
            h.finishResidentMeal = { id, plan ->
                h.owner.validateResidentMeal(id, plan)
                h.city = CivsResidentLife.finishMeal(h.city, plan)
                meals++
                CompletableFuture.completedFuture(h.city)
            }
            h.owner.pulse(2_000)
            h.routeTarget() shouldBe null
            h.usingMainHand shouldBe true
            for (now in 3_000L..6_000L step 1_000) {
                h.owner.pulse(now)
                h.routeTarget() shouldBe null
            }
            meals shouldBe 1
            h.city.workers.single().hunger shouldBe 20
            h.owner.pulse(7_000)
            h.usingMainHand shouldBe false
            h.displayedHand shouldBe org.bukkit.Material.AIR
        }
    }

    test("night interrupts eating without consuming bread and restores the original hand") {
        residentRuntime { h ->
            h.city = h.city.copy(workers = h.city.workers.map { it.copy(hunger = 14, inventory = mapOf("BREAD" to 4L, "IRON_AXE" to 1L)) })
            h.owner.residentLifeEnabled = true
            h.owner.pulse(2_000)
            h.displayedHand shouldBe org.bukkit.Material.BREAD
            h.usingMainHand shouldBe true
            val npc = h.owner.collisionActors().single()
            verifyOrder {
                npc.setEquipment(EquipmentSlot.HAND, match { it.type == org.bukkit.Material.BREAD })
                npc.isUsingMainHand = true
            }
            h.world.time = 13_000
            h.owner.pulse(3_000)
            h.displayedHand shouldBe org.bukkit.Material.IRON_AXE
            h.usingMainHand shouldBe false
            verifyOrder {
                npc.isUsingMainHand = false
                npc.setEquipment(EquipmentSlot.HAND, match { it.type == org.bukkit.Material.IRON_AXE })
            }
            h.city.workers.single().hunger shouldBe 14
            CivsEquipment.usableCount(h.city.workers.single(), "BREAD") shouldBe 4
        }
    }

    test("runtime retirement ends item use and restores the original hand before retiring its actors") {
        residentRuntime { h ->
            h.city = h.city.copy(workers = h.city.workers.map { it.copy(hunger = 14,
                inventory = mapOf("BREAD" to 4L, "IRON_AXE" to 1L)) })
            h.owner.residentLifeEnabled = true
            h.owner.pulse(2_000)
            val npc = h.owner.collisionActors().single()
            h.usingMainHand shouldBe true
            h.owner.closeAsync().join()
            h.usingMainHand shouldBe false
            verifyOrder {
                npc.isUsingMainHand = false
                npc.setEquipment(EquipmentSlot.HAND, match { it.type == org.bukkit.Material.IRON_AXE })
            }
            h.owner.activeCount() shouldBe 0
            h.city.workers.single().hunger shouldBe 14
            CivsEquipment.usableCount(h.city.workers.single(), "BREAD") shouldBe 4
        }
    }

    test("changing a resident plan ends the old meal and restores a cached real hand") {
        residentRuntime { h ->
            h.city = h.city.copy(workers = h.city.workers.map { it.copy(hunger = 14,
                inventory = mapOf("BREAD" to 4L, "IRON_AXE" to 1L)) })
            h.owner.residentLifeEnabled = true
            h.owner.pulse(2_000)
            h.usingMainHand shouldBe true
            val hall = h.city.buildings.single()
            val warehouse = hall.copy(id = java.util.UUID.randomUUID(), type = BuildingType.WAREHOUSE,
                anchor = CivPosition(10, 64, 0), entrance = CivPosition(10, 64, 0),
                bounds = CivBox(CivPosition(8, 64, -2), CivPosition(12, 68, 2)), control = CivPosition(10, 64, 0))
            h.world.getBlockAt(10, 64, 0).type = org.bukkit.Material.BARREL
            h.city = h.city.copy(buildings = h.city.buildings + warehouse, workers = h.city.workers.map {
                it.copy(hunger = 20, assignment = warehouse.id, nextDeliveryAt = 1)
            }, revision = h.city.revision + 1)
            h.owner.pulse(3_000)
            h.usingMainHand shouldBe false
            h.displayedHand shouldBe org.bukkit.Material.IRON_AXE
            h.mealState()["target"] shouldBe null
            CivsEquipment.usableCount(h.city.workers.single(), "BREAD") shouldBe 4
        }
    }

    test("a changed unsupported meal position ends item use without spending the carried food") {
        residentRuntime { h ->
            h.city = h.city.copy(workers = h.city.workers.map { it.copy(hunger = 14,
                inventory = mapOf("BREAD" to 4L, "IRON_AXE" to 1L)) })
            h.owner.residentLifeEnabled = true
            h.owner.pulse(2_000)
            h.usingMainHand shouldBe true
            val at = h.owner.collisionActors().single().location
            h.world.getBlockAt(at.blockX, at.blockY, at.blockZ).type = org.bukkit.Material.STONE
            h.city = h.city.copy(workers = h.city.workers.map { it.copy(hunger = 0) }, revision = h.city.revision + 1)
            h.owner.pulse(3_000)
            h.usingMainHand shouldBe false
            h.displayedHand shouldBe org.bukkit.Material.IRON_AXE
            CivsEquipment.usableCount(h.city.workers.single(), "BREAD") shouldBe 4
        }
    }
})
