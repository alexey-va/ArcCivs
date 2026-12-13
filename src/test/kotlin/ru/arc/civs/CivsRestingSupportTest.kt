package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.util.BoundingBox
import org.mockbukkit.mockbukkit.world.ChunkMock
import ru.arc.paper.npc.PacketPlayerNpc
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class CivsRestingSupportTest : FunSpec({
    test("each standing tick checks the feet chunk once and keeps the floor live") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            var levels = 0
            val terrain = object : CivsWorksiteWorldFixture("resting") {
                override fun getChunkAt(x: Int, z: Int, generate: Boolean): ChunkMock {
                    levels++
                    return super.getChunkAt(x, z, generate)
                }
            }.also(paper.server::addWorld)
            terrain.loadChunk(0, 0)
            val npc = mockk<PacketPlayerNpc> {
                every { isValid } returns true
                every { world } returns terrain
                every { location } answers { Location(terrain, .5, 64.0, .5) }
                every { eyeHeight } returns 1.62
            }
            val target = CivsThreatTarget(UUID(0, 1), UUID(0, 2), npc)
            val plugin = paper.createSimplePlugin("StandingResident")
            CivsResidentThreats(plugin, mobProtected = { true }) { _, _ -> error("unexpected injury") }.use { threats ->
                threats.pulse(listOf(target), 1_000)
                levels = 0
                repeat(5) { threats.gravity(emptySet()) }
                levels shouldBe 5
                threats.gravity(setOf(target.workerId))
                levels shouldBe 5
            }
        }
    }

    test("only the checked column is ready and the adjacent step can disappear between frames") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            var neighborReady = false
            val world = object : CivsWorksiteWorldFixture("edge", Material.STONE, { data ->
                if (data.material == Material.STONE_SLAB) listOf(BoundingBox(0.0, 0.0, 0.0, 1.0, .5, 1.0)) else null
            }) {
                override fun isChunkLoaded(x: Int, z: Int): Boolean = (x != 1 || neighborReady) && super.isChunkLoaded(x, z)
            }.also(paper.server::addWorld)
            world.loadChunk(0, 0)
            world.loadChunk(1, 0)
            val at = Location(world, 15.92, 64.0, .5)
            world.getBlockAt(15, 63, 0).type = Material.STONE_SLAB
            fun supported(): Boolean {
                citizenChunkReady(world, 0, 0) shouldBe true
                return citizenGravitySupported(at, at.block)
            }
            supported() shouldBe false
            neighborReady = true
            supported() shouldBe true
            world.getBlockAt(16, 63, 0).type = Material.AIR
            supported() shouldBe false
            world.getBlockAt(15, 64, 0).type = Material.LADDER
            supported() shouldBe true
        }
    }
})
