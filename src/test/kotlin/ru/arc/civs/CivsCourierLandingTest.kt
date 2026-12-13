package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import ru.arc.paper.testing.MockBukkitTestRuntime
import kotlin.math.hypot

class CivsCourierLandingTest : FunSpec({
    test("Auto3 couriers finish the drop under a low ceiling but still reject an obstructed passage") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = ResidentRuntimeWorld().also(paper.server::addWorld)
            for (z in 583..584) world.loadChunk(808, z)
            // The Auto3 slope under the brown mushroom south of the warehouse.
            for (x in 12935..12937) for (z in 9338..9345) {
                val floor = when {
                    z == 9338 -> 75
                    z <= 9340 -> if (x == 12935) 75 else 76
                    z == 9341 -> if (x == 12937) 75 else 74
                    z == 9342 -> 73
                    z == 9343 -> 72
                    else -> 71
                }
                world.getBlockAt(x, floor, z).type = Material.GRASS_BLOCK
            }
            world.getBlockAt(12935, 76, 9343).type = Material.BROWN_MUSHROOM_BLOCK
            val entrance = world.getBlockAt(12935, 74, 9343)
            for (obstacle in listOf(Material.STONE, Material.WATER, Material.AIR)) {
                entrance.type = Material.AIR
                var at = Location(world, 12937.5, 76.0, 9338.5, -1755f, 0f)
                val to = Location(world, 12935.5, 72.0, 9345.5)
                // Two diagonal steps into the descent preserve the exact sub-block phase of the courier.
                val route = CitizenPacketRoute(world, at, to, { p ->
                    p.z in 9338..9345 && p.x == 12935 + (9340 - p.z).coerceIn(0, 2) && p.y in 72..77
                }, { _, _ -> true }, { 1.0 })
                repeat(2_000) { if (route.searching) route.expand() }
                route.searching shouldBe false
                route.failure shouldBe null
                entrance.type = obstacle
                var settled = 0
                repeat(70) {
                    if (route.finished || route.failure != null) return@repeat
                    val next = route.move(at, .8) { true } ?: return@repeat
                    val stride = hypot(next.x - at.x, next.z - at.z)
                    (stride <= .172001) shouldBe true
                    if (at.blockZ == 9342 && stride < .000001 && at.y > next.y) settled++
                    citizenPacketSegmentClear(world, at.point(), next.point(), false, at.point(), null) shouldBe true
                    at = next
                }
                if (obstacle == Material.AIR) {
                    route.failure shouldBe null
                    route.finished shouldBe true
                    at.point() shouldBe to.point()
                    settled shouldBe 2
                } else {
                    route.failure shouldBe "movement-blocked"
                    (at.point().distanceSquared(CitizenPoint(12935.5, 74.766368, 9342.65957287524)) < .000001) shouldBe true
                    settled shouldBe 0
                }
            }
        }
    }
})
