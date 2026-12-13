package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Chunk
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.data.Lightable
import org.bukkit.util.BoundingBox
import ru.arc.paper.testing.MockBukkitTestRuntime

class CivsRoadHeatTest : FunSpec({
    test("a projected road never hides a lit native fire and the next validation reads it again") {
        MockBukkitTestRuntime.open().use {
            val world = mockk<World>()
            val chunk = mockk<Chunk>()
            val air = mockk<Block>()
            val fire = mockk<Block>()
            val data = mockk<Lightable>()
            var lit = false
            var loaded = true
            val reads = mutableListOf<CivPosition>()
            every { world.minHeight } returns -64
            every { world.maxHeight } returns 320
            every { world.isChunkLoaded(0, 0) } answers { loaded }
            every { world.getChunkAt(0, 0, false) } returns chunk
            every { chunk.loadLevel } returns Chunk.LoadLevel.ENTITY_TICKING
            every { air.type } returns Material.AIR
            every { fire.type } returns Material.SOUL_CAMPFIRE
            every { fire.blockData } returns data
            every { data.isLit } answers { lit }
            every { world.getBlockAt(any<Int>(), any<Int>(), any<Int>()) } answers {
                val point = CivPosition(firstArg(), secondArg(), thirdArg())
                reads += point
                if (point == CivPosition(2, 64, 0)) fire else air
            }
            val route = (0..4).map { CivPosition(it, 64, 0) }
            fun projected(x: Int, y: Int, z: Int): CitizenCollisionSnapshot {
                val local = if (y == 63) listOf(BoundingBox(0.0, 0.0, 0.0, 1.0, 1.0, 1.0)) else emptyList()
                return CitizenCollisionSnapshot(false, false, local, local.map { it.clone().shift(x.toDouble(), y.toDouble(), z.toDouble()) })
            }
            fun validate(): Boolean {
                reads.clear()
                val heat = CitizenRoadHeat(world)
                return roadHalfStepWalk(world, route, ::projected, heat) != null &&
                    roadHalfStepWalk(world, route.asReversed(), ::projected, heat) != null
            }
            validate() shouldBe true
            reads.count { it == CivPosition(2, 64, 0) } shouldBe 1
            reads.size shouldBe reads.distinct().size
            lit = true
            validate() shouldBe false
            reads.count { it == CivPosition(2, 64, 0) } shouldBe 1
            lit = false
            validate() shouldBe true
            loaded = false
            validate() shouldBe false
            reads.isEmpty() shouldBe true
        }
    }
})
