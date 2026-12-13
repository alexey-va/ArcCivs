package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import org.mockbukkit.mockbukkit.world.ChunkMock
import ru.arc.paper.testing.MockBukkitTestRuntime

class CivsNavigationProbeTest : FunSpec({
    test("a native flat sweep checks a chunk once and releases its readiness before the next sweep") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            var checks = 0
            val world = object : CivsWorksiteWorldFixture("foot-probes", Material.STONE) {
                override fun getChunkAt(x: Int, z: Int, generate: Boolean): ChunkMock {
                    if (!generate) checks++
                    return super.getChunkAt(x, z, generate)
                }
            }.also(paper.server::addWorld)
            val a = CitizenPoint(-12238.5, 64.0, 12993.5)
            val b = a.copy(x = a.x + 1, z = a.z + 1)
            val cx = -12239 shr 4
            val cz = 12993 shr 4
            world.loadChunk(cx, cz)
            checks = 0
            citizenFlatWalkClear(world, a, b, movingEnd = true) shouldBe true
            checks shouldBe 1
            world.unloadChunk(cx, cz) shouldBe true
            citizenFlatWalkClear(world, a, b, movingEnd = true) shouldBe false
            world.loadChunk(cx, cz)
            citizenFlatWalkClear(world, a, b, movingEnd = true) shouldBe true
            val edge = a.copy(x = (cx * 16).toDouble() + .5)
            // The endpoint is loaded. A preceding sample is in the neighbouring unloaded chunk.
            citizenFlatWalkClear(world, edge.copy(x = edge.x - 1), edge, movingEnd = false) shouldBe false
        }
    }

    test("caller supplied shapes retain per-column readiness even inside one chunk") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            var ready = true
            val world = object : CivsWorksiteWorldFixture("changing-probe", Material.STONE) {
                override fun isChunkLoaded(x: Int, z: Int) = ready && super.isChunkLoaded(x, z)
            }.also(paper.server::addWorld)
            val start = CitizenPoint(12995.5, 64.0, -9332.5)
            world.loadChunk(12995 shr 4, -9333 shr 4)
            val visits = mutableListOf<CivPosition>()
            citizenPacketStepClear(world, start, start.copy(x = start.x + 1), false) { x, y, z ->
                visits += CivPosition(x, y, z)
                if (y == 65) ready = false
                CitizenCollisionSnapshot(false, false, emptyList(), emptyList())
            } shouldBe false
            visits shouldBe (63..65).map { CivPosition(12995, it, -9333) }
        }
    }

    test("fractional support rejects an absent endpoint first and samples both quarters in travel order") {
        val a = CitizenPoint(-12995.5, 63.9375, 9332.5)
        val b = a.copy(x = a.x + 1, z = a.z - 1)
        for (arriving in listOf(false, true)) {
            val samples = mutableListOf<CitizenPoint>()
            citizenFlatWalkClear(a, b, movingEnd = false) { x, y, z, climb ->
                climb shouldBe true
                samples += CitizenPoint(x, y, z)
                arriving
            } shouldBe arriving
            samples shouldBe if (!arriving) listOf(b) else listOf(b,
                CitizenPoint(-12995.25, 63.9375, 9332.25), CitizenPoint(-12994.75, 63.9375, 9331.75))
        }
    }
})
