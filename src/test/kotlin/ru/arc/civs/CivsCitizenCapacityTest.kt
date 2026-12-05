package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Barrel
import org.bukkit.inventory.ItemStack
import java.util.UUID

class CivsCitizenCapacityTest : FunSpec({
    test("a funded background worker gets an idle slot without displacing viewers or pending work") {
        residentRuntime { h ->
            h.maxActive = 1
            h.background = true
            h.world.time = 3_000
            h.recreateResidents()
            h.owner.pulse(2_000)
            fun active() = h.owner.collisionActors().single().uniqueId
            active() shouldBe h.workerId

            val at = CivPosition(12, 64, 0)
            val forge = h.city.buildings.first().copy(id = UUID.randomUUID(), type = BuildingType.BLACKSMITH,
                schematicId = "blacksmith1", anchor = at, entrance = at, control = at,
                bounds = CivBox(CivPosition(10, 64, -2), CivPosition(14, 68, 2)))
            val smith = CivWorker(UUID.randomUUID(), "Smith", forge.id)
            val kit = mapOf("IRON_INGOT" to 3L, "STICK" to 2L)
            val job = CivCraftJob(UUID.randomUUID(), smith.id, forge.id, smith.completedCycles,
                "blacksmith/iron_axe", 1, "IRON_AXE", 1, kit, "IRON_AXE", h.city.buildings.first().id)
            h.city = h.city.copy(inventory = CivInventory(CivStorageMode.PHYSICAL),
                buildings = h.city.buildings + forge, workers = h.city.workers + smith)
            h.craftJob = job
            h.workReady = false
            val barrel = h.world.getBlockAt(at.x, at.y, at.z).also { it.type = Material.BARREL }.state as Barrel
            val stock = barrel.inventory
            stock.addItem(ItemStack(Material.IRON_INGOT, 3), ItemStack(Material.STICK))
            h.productionReady = { _, _ -> kit.all { (material, count) ->
                stock.containsAtLeast(ItemStack(Material.valueOf(material)), count.toInt())
            } }
            val viewer = h.paper.server.getPlayer("ResidentViewer")!!
            viewer.teleport(Location(h.world, 200.5, 64.0, .5))
            h.owner.pulse(3_000)
            active() shouldBe h.workerId

            h.owner.status(smith.id) shouldBe "workers.status.capacity"
            stock.addItem(ItemStack(Material.STICK))
            viewer.teleport(Location(h.world, -88.5, 64.0, .5))
            h.owner.pulse(4_000)
            active() shouldBe h.workerId

            viewer.teleport(Location(h.world, 200.5, 64.0, .5))
            h.owner.pulse(5_000)
            active() shouldBe smith.id
            h.actor(smith.id).plan.token.craftJobId shouldBe job.id
            h.actor(smith.id).npc.teleport(Location(h.world, at.x + 1.5, 64.0, .5))
            h.owner.pulse(6_000)
            h.supplyRequests shouldBe 1
            val pickup = requireNotNull(h.actor(smith.id).supplyPickup)
            val spawns = h.spawns
            h.city = h.city.copy(workers = h.city.workers + CivWorker(UUID.randomUUID(), "Second", forge.id))
            repeat(3) { h.owner.pulse(7_000L + it * 1_000) }
            active() shouldBe smith.id
            h.actor(smith.id).supplyPickup shouldBe pickup
            h.spawns shouldBe spawns
        }
    }
})
