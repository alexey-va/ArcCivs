package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.block.data.type.Stairs
import org.bukkit.util.BoundingBox
import ru.arc.paper.testing.MockBukkitTestRuntime

class CivsStairJoinTest : FunSpec({
    for (outer in listOf(false, true)) for (east in listOf(false, true)) for (reverse in listOf(false, true))
        test("a walker steps down across low stair halves outer=$outer east=$east reverse=$reverse") {
            MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
                val world = CivsWorksiteWorldFixture("low-corner", Material.STONE) { data ->
                    if (data !is Stairs) null else listOf(BoundingBox(0.0, 0.0, 0.0, 1.0, .5, 1.0),
                        when {
                            data.shape == Stairs.Shape.OUTER_LEFT -> BoundingBox(0.0, .5, 0.0, .5, 1.0, .5)
                            data.shape == Stairs.Shape.OUTER_RIGHT -> BoundingBox(.5, .5, 0.0, 1.0, 1.0, .5)
                            data.facing == BlockFace.NORTH -> BoundingBox(0.0, .5, 0.0, 1.0, 1.0, .5)
                            data.facing == BlockFace.EAST -> BoundingBox(.5, .5, 0.0, 1.0, 1.0, 1.0)
                            else -> BoundingBox(0.0, .5, 0.0, .5, 1.0, 1.0)
                        })
                }.also(paper.server::addWorld)
                for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
                val dx = if (east) 1 else -1
                val dz = if (outer) -1 else 1
                val facing = if (outer) "north" else if (east) "east" else "west"
                val shape = if (!outer) "straight" else if (east) "outer_right" else "outer_left"
                world.getBlockAt(0, 64, 0).blockData = Bukkit.createBlockData(
                    "minecraft:acacia_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]")
                val end = world.getBlockAt(dx, 64, dz)
                end.blockData = Bukkit.createBlockData(
                    "minecraft:acacia_stairs[facing=$facing,half=bottom,shape=$shape,waterlogged=false]")
                val a = Location(world, .5, 65.0, .5)
                val b = Location(world, .5 + dx, 65.0, .5 + dz)
                var at = if (reverse) b else a
                val target = if (reverse) a else b
                val source = at.point()
                fun point(t: Double) = CitizenPoint(.5 + dx * t, 65.0, .5 + dz * t)
                for (t in listOf(.25, .75)) citizenWalkingSupported(world, point(t)) shouldBe true
                citizenWalkingSupported(world, point(.4)) shouldBe outer
                if (outer) citizenWalkingSupported(world, point(.9)) shouldBe false
                val route = CitizenPacketRoute(world, at, target,
                    { p -> p.x in minOf(0, dx)..maxOf(0, dx) && p.z in minOf(0, dz)..maxOf(0, dz) && p.y in 64..65 },
                    { _, _ -> true }, { 1.0 })
                var captures = 0
                while (route.searching && captures++ < 10_000) route.expand()
                route.searching shouldBe false
                route.failure shouldBe null
                var lowest = at.y
                for (tick in 1..100) {
                    if (route.finished) break
                    route.move(at, if (east) .55 else .8) { true }?.let { next ->
                        citizenPacketBodyClear(world, next.point(), false) shouldBe true
                        lowest = minOf(lowest, next.y)
                        at = next
                    }
                    withClue("tick=$tick at=$at") { route.failure shouldBe null }
                }
                route.finished shouldBe true
                (at.distanceSquared(target) < .000001) shouldBe true
                (lowest < 65.0) shouldBe true
                val direct = CitizenPlannedStep(target.point(), CitizenRouteAction.WALK)
                route.validatedCachedStepCost(source, direct).isFinite() shouldBe false
                (if (outer) end else world.getBlockAt(0, 64, 0)).type = Material.STONE
                route.validatedCachedStepCost(source, direct).isFinite() shouldBe true
            }
        }
})
