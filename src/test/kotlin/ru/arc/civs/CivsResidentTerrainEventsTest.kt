package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockFertilizeEvent
import org.bukkit.event.block.BlockPhysicsEvent
import org.bukkit.event.block.BlockRedstoneEvent
import org.bukkit.event.block.FluidLevelChangeEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack

class CivsResidentTerrainEventsTest : FunSpec({
    test("physics refreshes work without reopening a refused quarter until a player edits terrain") {
        residentRuntime { h ->
            val city = h.city.copy(buildings = emptyList(), autonomy = CivAutonomy())
            val goal = CivAutonomyGoal(BuildingType.QUARRY, 1, null, Stock(), Stock())
            val failures = CivsAutonomousSearchFailures()
            failures.remember(city, goal, "autonomy-no-site", 0) shouldBe true
            val block = h.world.getBlockAt(city.center.x, 64, city.center.z)
            val player = h.paper.server.addPlayer()
            var changed = 0
            h.owner.worksiteTerrainChanged = { _, _ -> changed++ }
            h.owner.siteTerrainEdited = { world, at -> failures.changed(world, at) }
            repeat(40) {
                h.paper.callEvent(BlockPhysicsEvent(block, block.blockData))
                h.paper.callEvent(BlockRedstoneEvent(block, 12, 0))
            }
            h.paper.callEvent(BlockBreakEvent(block, player).also { it.isCancelled = true })
            changed shouldBe 80
            failures.blocked(city, goal, 40_000) shouldBe true
            h.paper.callEvent(BlockBreakEvent(block, player))
            changed shouldBe 81
            failures.blocked(city, goal, 40_001) shouldBe false
        }
    }

    test("only accepted bucket edits wake a site search at the changed cell, not a flowing neighbour") {
        residentRuntime { h ->
            val player = h.paper.server.addPlayer()
            val target = CivPosition(5, 64, 5)
            val water = h.world.getBlockAt(target.x, target.y, target.z).apply { type = Material.WATER }
            val floor = water.getRelative(BlockFace.DOWN)
            val edits = mutableListOf<CivPosition>()
            h.owner.siteTerrainEdited = { world, at -> if (world == h.world.uid) edits += at }
            fun fill() = PlayerBucketFillEvent(player, water, floor, BlockFace.UP, Material.BUCKET,
                ItemStack(Material.WATER_BUCKET), EquipmentSlot.HAND)
            fun empty() = PlayerBucketEmptyEvent(player, water, floor, BlockFace.UP, Material.WATER_BUCKET,
                ItemStack(Material.BUCKET), EquipmentSlot.HAND)
            h.paper.callEvent(fill().also { it.isCancelled = true })
            h.paper.callEvent(empty().also { it.isCancelled = true })
            h.paper.callEvent(FluidLevelChangeEvent(water, Bukkit.createBlockData(Material.AIR)))
            edits shouldBe emptyList()
            h.paper.callEvent(fill())
            h.paper.callEvent(empty())
            edits shouldBe listOf(target, target)
        }
    }

    test("an accepted fertilization reports the changed cells even without a tree") {
        residentRuntime { h ->
            val player = h.paper.server.addPlayer()
            val soil = h.world.getBlockAt(4, 63, 3)
            val crop = soil.getRelative(BlockFace.UP)
            val edits = mutableListOf<CivPosition>()
            h.owner.siteTerrainEdited = { _, at -> edits += at }
            fun event() = BlockFertilizeEvent(soil, player, listOf(crop.state))
            h.paper.callEvent(event().also { it.isCancelled = true })
            edits shouldBe emptyList()
            h.paper.callEvent(event())
            edits shouldBe listOf(CivPosition(crop.x, crop.y, crop.z))
        }
    }

    test("draining fluid invalidates the exact worksite cell while a cancelled fluid tick leaves it unchanged") {
        residentRuntime { h ->
            val point = CivPosition(5, 64, 5)
            val block = h.world.getBlockAt(point.x, point.y, point.z).apply { type = Material.WATER }
            val changed = mutableListOf<Pair<java.util.UUID, CivPosition>>()
            h.owner.worksiteTerrainChanged = { world, at -> changed += world to at }
            val draining = FluidLevelChangeEvent(block, Bukkit.createBlockData(Material.AIR))
            h.paper.callEvent(draining)
            changed shouldBe listOf(h.world.uid to point)
            changed.clear()
            h.paper.callEvent(FluidLevelChangeEvent(block, Bukkit.createBlockData(Material.AIR)).also { it.isCancelled = true })
            changed shouldBe emptyList()
        }
    }
})
