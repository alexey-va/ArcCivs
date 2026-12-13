package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import ru.arc.paper.testing.MockBukkitTestRuntime

class CivsOffsetDropTest : FunSpec({
    for (dx in listOf(-1, 1)) for (dz in listOf(-1, 1))
        test("a downhill offset start avoids the second high corner dx=$dx dz=$dz") {
            MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
                val world = CivsWorksiteWorldFixture("offset-drop", Material.STONE).also(paper.server::addWorld)
                for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
                for ((x, z) in listOf(-dx to 0, 0 to -dz, -dx to -dz))
                    world.getBlockAt(x, 64, z).type = Material.COARSE_DIRT
                val corner = world.getBlockAt(0, 64, dz)
                val start = Location(world, .5 - dx * .486489465453, 65.0, .5 - dz * .486489465453)
                val target = Location(world, .5 + dx, 64.0, .5 + dz)
                val direct = CitizenPlannedStep(target.point(), CitizenRouteAction.STEP)
                val variants = listOf(
                    Triple(Material.AIR, Material.COARSE_DIRT, false),
                    Triple(Material.AIR, Material.DIRT_PATH, false),
                    Triple(Material.DIRT_PATH, Material.COARSE_DIRT, false),
                    Triple(Material.DIRT_PATH, Material.DIRT_PATH, true),
                    Triple(Material.COARSE_DIRT, Material.COARSE_DIRT, true),
                    Triple(Material.AIR, Material.AIR, true),
                )
                fun walk(from: Location, middle: Material, side: Material, speed: Double, straight: Boolean) {
                    world.getBlockAt(0, 64, 0).type = middle
                    corner.type = side
                    val route = CitizenPacketRoute(world, from, target,
                        { it.x in -1..1 && it.z in -1..1 && it.y in 64..65 }, { _, _ -> true }, { 1.0 })
                    var operations = 0
                    while (route.searching && operations++ < 10_000) route.expand()
                    route.searching shouldBe false
                    var at = from
                    for (tick in 1..100) {
                        if (route.finished) break
                        route.move(at, speed) { true }?.let { next ->
                            (next.y <= at.y + .000001) shouldBe true
                            (next.clone().also { it.y = at.y }.distance(at) <= .215 * speed + .000001) shouldBe true
                            for (i in 0..8) {
                                val p = at.clone().add(next.toVector().subtract(at.toVector()).multiply(i / 8.0))
                                citizenPacketBodyClear(world, p.point(), false) shouldBe true
                            }
                            at = next
                        }
                        withClue("from=$from middle=$middle side=$side speed=$speed tick=$tick at=$at") { route.failure shouldBe null }
                    }
                    route.finished shouldBe true
                    (at.distanceSquared(target) < .000001) shouldBe true
                    route.validatedCachedStepCost(from.point(), direct).isFinite() shouldBe straight
                }
                for ((middle, side, straight) in variants) for (speed in listOf(.8, .55, 1.3))
                    for (shift in listOf(0.0, .001, .008))
                        walk(start.clone().add(0.0, 0.0, dz * shift), middle, side, speed, straight)
                // At a larger angle a fast walker keeps contact through the bend.
                walk(start.clone().add(0.0, 0.0, dz * .2), Material.AIR, Material.COARSE_DIRT, 1.3, true)
            }
        }
})
