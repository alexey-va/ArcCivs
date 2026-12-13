package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.util.BoundingBox
import org.mockbukkit.mockbukkit.world.ChunkMock
import ru.arc.paper.testing.MockBukkitTestRuntime

class CivsSleepGeometryTest : FunSpec({
    test("a lying body checks every intersected chunk once per scan and sees the next edit and unload") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            val reads = mutableListOf<Pair<Int, Int>>()
            val world = object : ResidentRuntimeWorld() {
                override fun getChunkAt(x: Int, z: Int, generate: Boolean): ChunkMock {
                    if (!generate) reads += x to z
                    return super.getChunkAt(x, z, generate)
                }
            }.also(paper.server::addWorld)
            for (x in -1..0) for (z in -1..0) world.loadChunk(x, z)
            val body = BoundingBox(-1.6, 64.07, -1.2, .7, 65.1, .6)
            reads.clear()
            citizenSleepClear(world, body) shouldBe true
            reads shouldBe listOf(-1 to -1, -1 to 0, 0 to -1, 0 to 0)
            val changed = world.getBlockAt(-1, 65, -1)
            changed.type = Material.STONE
            citizenSleepClear(world, body) shouldBe false
            changed.type = Material.AIR
            citizenSleepClear(world, body) shouldBe true
            world.unloadChunk(0, 0)
            citizenSleepClear(world, body) shouldBe false
            world.isChunkLoaded(0, 0) shouldBe false
        }
    }

    test("all four poses retain the exact scaled arm and head margins at negative and fractional feet") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            val world = ResidentRuntimeWorld().also(paper.server::addWorld)
            for (x in -2..1) for (z in -2..1) world.loadChunk(x, z)
            for (scale in listOf(.5, .75, 1.0, 1.5)) for (lift in listOf(0.0, CIVS_SLEEP_PAD_HEIGHT))
                for (feet in listOf(Location(world, -.5, 64.0, .25), Location(world, 15.75, 64.0, -15.5))) {
                    var direction = 0
                    val pose = requireNotNull(citizenSleepPose(world, feet, scale, lift) { body ->
                        val angle = Math.toRadians(90.0 * direction++)
                        val c = kotlin.math.cos(angle)
                        val s = kotlin.math.sin(angle)
                        val corners = listOf(-1.96, .07).flatMap { x -> listOf(-.62, .62).map { z ->
                            (feet.x + (x * c + z * s) * scale) to (feet.z + (-x * s + z * c) * scale)
                        } }
                        val y = feet.y + ((.32 + lift) * scale + .01)
                        body shouldBe BoundingBox(corners.minOf { it.first }, y - .31 * scale, corners.minOf { it.second },
                            corners.maxOf { it.first }, y + .31 * scale, corners.maxOf { it.second })
                        direction == 4
                    })
                    pose.position.yaw shouldBe 270f
                }
        }
    }

    test("a quarter offset still requires adjoining support and a carpet can disqualify the nearer top") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            val world = ResidentRuntimeWorld().also(paper.server::addWorld)
            world.loadChunk(0, 0)
            world.loadChunk(-1, 0)
            val point = CivPosition(0, 64, 1)
            citizenSleepFeet(world, point, -.25)?.y shouldBe 64.0
            world.getBlockAt(-1, 63, 1).type = Material.AIR
            citizenSleepFeet(world, point, -.25) shouldBe null
            citizenSleepFeet(world, point)?.y shouldBe 64.0
            world.getBlockAt(0, 64, 1).type = Material.LIME_CARPET
            citizenSleepFeet(world, point)?.y shouldBe 64.0625
        }
    }
})
