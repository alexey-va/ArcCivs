package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.util.BoundingBox
import ru.arc.paper.testing.MockBukkitTestRuntime

class CivsFarmWaterEdgeTest : FunSpec({
    val grass = CitizenPoint(12290.959468396359, 69.0, 9623.040531603641)
    val bank = CitizenPoint(12291.317889670372, 69.0, 9624.00829096957)

    for (start in listOf(grass, bank)) {
        test("Auto1 farm return clears irrigation from ${if (start == grass) "grass" else "the stranded retry pose"}") {
            farmReturn(start) { route, from, target ->
                var at = from
                repeat(40) {
                    route.move(at, .8) { true }?.let { next ->
                        citizenPacketBodyClear(next.world, next.point(), false) shouldBe true
                        // No part of the feet can sink into the water strip, even between packets.
                        if (next.x > 12291 - .299 && at.z < 9624 + .299) next.y shouldBe 69.0
                        at = next
                    }
                    route.failure shouldBe null
                }
                route.finished shouldBe true
                at.point() shouldBe target.point()
            }
        }
    }

    test("water beside a removed landing cannot support a packet step") {
        for (replacement in listOf(Material.WATER, Material.AIR)) {
            farmReturn(bank) { route, from, _ ->
                // The next waypoint is intact. Only the ground under the first short step changed.
                route.destination?.blockZ shouldBe 9625
                from.world.getBlockAt(12291, 68, 9624).type = replacement
                route.move(from, .8) { true } shouldBe null
                route.failure shouldBe "movement-blocked"
                route.forwardProgress shouldBe 0.0
            }
        }
    }
})

private fun farmReturn(start: CitizenPoint, check: (CitizenPacketRoute, Location, Location) -> Unit) {
    MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
        val world = CivsWorksiteWorldFixture("farm-return", ground = Material.AIR, collisionForData = { data ->
            when (data.material) {
                Material.FARMLAND -> listOf(BoundingBox(0.0, 0.0, 0.0, 1.0, .9375, 1.0))
                Material.WATER, Material.WHEAT -> emptyList()
                else -> null
            }
        }).also(paper.server::addWorld)
        world.loadChunk(12290 shr 4, 9623 shr 4)
        val farmland = Bukkit.createBlockData("minecraft:farmland[moisture=7]")
        for (x in 12290..12293) for (z in 9621..9627) {
            world.getBlockAt(x, 67, z).type = Material.DIRT
            val floor = world.getBlockAt(x, 68, z)
            when {
                x == 12290 -> floor.type = Material.GRASS_BLOCK
                z == 9623 -> floor.type = Material.WATER
                else -> {
                    floor.blockData = farmland.clone()
                    world.getBlockAt(x, 69, z).type = Material.WHEAT
                }
            }
        }
        val from = Location(world, start.x, start.y, start.z, 327.6773f, 0f)
        val target = Location(world, 12291.5, 68.9375, 9626.5)
        val route = CitizenPacketRoute(world, from, target,
            { it.x in 12290..12293 && it.z in 9621..9627 && it.y in 68..69 }, { _, _ -> true }, { 1.0 })
        repeat(1_000) { if (route.searching) route.expand() }
        route.searching shouldBe false
        route.failure shouldBe null
        check(route, from, target)
    }
}
