package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.data.type.Door
import org.bukkit.block.data.type.Stairs
import org.bukkit.util.BoundingBox
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class CivsWalkContactTest : FunSpec({
    fun walk(world: CivsWorksiteWorldFixture, start: Location, target: Location, direct: Boolean? = null) {
        for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
        val city = Settlement(UUID(0, 1), UUID(0, 2), "Contact", world.uid, CivPosition(0, 64, 0), 16,
            "fixture", Stock(), emptyList(), emptyList())
        val route = CitizenPacketRoute(world, start, target, { it.x in -2..2 && it.z in -2..2 && it.y in 64..65 },
            { _, _ -> true }, { 1.0 })
        var count = 0
        while (route.searching && count++ < 2500) route.expand()
        route.searching shouldBe false
        if (direct != null) (route.destination?.point() == target.point()) shouldBe direct
        var at = start
        repeat(64) {
            if (!route.finished) {
                val moved = route.move(at, .8) { citizenOpenRouteDoors(city, emptySet(), at, it, { _, _ -> false }) }
                route.failure shouldBe null
                if (moved != null) {
                    citizenPacketBodyClear(world, moved.point(), false) shouldBe true
                    citizenPacketStepClear(world, at.point(), moved.point(), false) shouldBe true
                    at = moved
                }
            }
        }
        route.finished shouldBe true
        at.point() shouldBe target.point()
    }

    test("a stride finishing just short of a stair riser keeps its mandatory contact") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            val world = CivsWorksiteWorldFixture("stair-contact", Material.STONE) {
                if (it is Stairs) listOf(BoundingBox(0.0, 0.0, 0.0, 1.0, .5, 1.0),
                    BoundingBox(.5, .5, 0.0, 1.0, 1.0, 1.0)) else null
            }.also(paper.server::addWorld)
            world.getBlockAt(0, 64, 0).blockData = Bukkit.createBlockData(
                "minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]")
            // Two 0.172 strides leave the body 0.00082 short of the end of the upper tread.
            walk(world, Location(world, .545254834, 65.0, .545254834, -24546f, 0f), Location(world, -.5, 64.0, .5))
        }
    }

    for (open in listOf(false, true)) test("diagonal entry respects the adjacent door panel open=$open") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            val world = CivsWorksiteWorldFixture("side-panel", Material.STONE) { data ->
                if (data !is Door) null else listOf(when {
                    !data.isOpen -> BoundingBox(0.0, 0.0, 0.0, 1.0, 1.0, .1875)
                    data.hinge == Door.Hinge.RIGHT -> BoundingBox(0.0, 0.0, 0.0, .1875, 1.0, 1.0)
                    else -> BoundingBox(.8125, 0.0, 0.0, 1.0, 1.0, 1.0)
                })
            }.also(paper.server::addWorld)
            for ((x, hinge) in listOf("right", "left").withIndex()) for ((y, half) in listOf("lower", "upper").withIndex())
                world.getBlockAt(x, 64 + y, 1).blockData = Bukkit.createBlockData(
                    "minecraft:spruce_door[facing=south,half=$half,hinge=$hinge,open=${x == 0 && open},powered=false]")
            walk(world, Location(world, .5, 64.0, .5, -31.2217f, 0f), Location(world, 1.5, 64.0, 1.5), direct = open)
        }
    }

    test("crossing two inset seams needs opposite contacts under the walker") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            val world = CivsWorksiteWorldFixture("inset-seam", Material.STONE) { data ->
                if (data.material == Material.CHEST) listOf(BoundingBox(.0625, 0.0, .0625, .9375, .875, .9375)) else null
            }.also(paper.server::addWorld)
            for ((x, z) in listOf(0 to 0, 0 to -1, -1 to -1)) world.getBlockAt(x, 64, z).type = Material.CHEST
            walk(world, Location(world, .174327892832, 64.875, .174327892832, -3104.6243f, 0f),
                Location(world, -.5, 64.875, -.5), direct = true)
            val seam = CitizenPoint(.05, 64.875, .05)
            citizenWalkingSupported(world, seam) shouldBe true
            world.getBlockAt(-1, 64, -1).type = Material.AIR
            citizenWalkingSupported(world, seam) shouldBe false
        }
    }
})
