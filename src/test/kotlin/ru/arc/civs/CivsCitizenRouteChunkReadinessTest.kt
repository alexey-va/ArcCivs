package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.World
import java.util.UUID

class CivsCitizenRouteChunkReadinessTest : FunSpec({
    test("active routes share a remote chunk check for one navigation frame") {
        var remoteLoaded = true
        var remoteChecks = 0
        residentRuntime(worldFactory = { object : ResidentRuntimeWorld() {
            override fun isChunkLoaded(x: Int, z: Int): Boolean {
                if (x != 1 || z != -1) return super.isChunkLoaded(x, z)
                remoteChecks++
                return remoteLoaded
            }
        } }) { h ->
            val neighbourId = UUID.randomUUID()
            h.city = h.city.copy(workers = h.city.workers + CivWorker(neighbourId, "Neighbour", null))
            h.navigationNow = 2_000L
            h.owner.pulse(2_000L)
            val actors = listOf(h.actor(), h.actor(neighbourId))
            for ((index, actor) in actors.withIndex()) {
                val from = Location(h.world, 4.5, 64.0, 4.5 + 2 * index, -90f, 0f)
                val to = from.clone().add(2.0, 0.0, 0.0)
                val motion = CitizenPacketRoute(h.world, from, to, { true }, { _, _ -> true }, { 1.0 })
                motion.readyWanderStep()
                actor.npc.teleport(from)
                actor.route?.motion?.cancel()
                actor.route = CitizenRoute(from.point(), to, CitizenChunks.between(from.blockX, from.blockZ, to.blockX, to.blockZ),
                    2_000L, 90_000L, emptySet(), motion, null, CivPosition(to.blockX, to.blockY, to.blockZ))
            }
            val before = actors.map { it.npc.location.x }
            remoteChecks = 0
            h.owner.activateNavigating()
            remoteChecks shouldBe 1
            val moving = actors.map { it.npc.location.x }
            moving.zip(before).all { (after, start) -> after > start } shouldBe true

            remoteLoaded = false
            h.owner.activateNavigating()
            remoteChecks shouldBe 2
            actors.map { it.npc.location.x } shouldBe moving

            remoteLoaded = true
            h.owner.activateNavigating()
            remoteChecks shouldBe 3
            actors.map { it.npc.location.x }.zip(moving).all { (after, start) -> after > start } shouldBe true
        }
    }

    test("an overlapping margin shares its loaded check while the interior still requires entity ticking") {
        val world = mockk<World>()
        val otherWorld = mockk<World>()
        val active = mockk<Chunk> { every { loadLevel } returns Chunk.LoadLevel.ENTITY_TICKING }
        val shared = mockk<Chunk> { every { loadLevel } returns Chunk.LoadLevel.TICKING }
        every { world.isChunkLoaded(any<Int>(), any<Int>()) } returns true
        every { world.getChunkAt(any<Int>(), any<Int>(), false) } returns active
        every { world.getChunkAt(1, -1, false) } returns shared
        every { otherWorld.isChunkLoaded(-2, -2) } returns false
        val west = CitizenChunks.between(-16, -16, 15, -16)
        val east = CitizenChunks.between(0, -16, 31, -16)
        val frame = CitizenRouteChunkReadiness()

        frame.ready(world, west) shouldBe true
        verify(exactly = 0) { world.getChunkAt(1, -1, false) }
        frame.ready(world, east) shouldBe false
        frame.ready(world, east) shouldBe false
        verify(exactly = 1) { world.isChunkLoaded(1, -1) }
        verify(exactly = 1) { world.getChunkAt(1, -1, false) }
        verify(exactly = 1) { world.getChunkAt(0, -1, false) }
        frame.ready(otherWorld, west) shouldBe false

        every { shared.loadLevel } returns Chunk.LoadLevel.ENTITY_TICKING
        frame.invalidate(world)
        frame.ready(world, east) shouldBe true
        frame.ready(otherWorld, west) shouldBe false
        verify(exactly = 1) { otherWorld.isChunkLoaded(-2, -2) }
        frame.finishFrame()
        // Reverse the lookup order. The first world's reusable arrays must be empty,
        // even if the previous frame invalidated and reacquired one of the worlds.
        every { shared.loadLevel } returns Chunk.LoadLevel.TICKING
        frame.ready(otherWorld, west) shouldBe false
        frame.ready(world, west) shouldBe true
        frame.ready(world, east) shouldBe false
        verify(exactly = 2) { otherWorld.isChunkLoaded(-2, -2) }
        frame.finishFrame()
        frame.ready(world, west) shouldBe true
        frame.ready(world, east) shouldBe false
        verify(exactly = 0) { otherWorld.getChunkAt(any<Int>(), any<Int>(), any<Boolean>()) }
        verify(exactly = 0) { world.getChunkAt(any<Int>(), any<Int>(), true) }
    }
})
