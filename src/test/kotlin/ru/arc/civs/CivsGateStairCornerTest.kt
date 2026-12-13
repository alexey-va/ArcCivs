package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.data.type.Gate
import org.bukkit.util.BoundingBox
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import java.util.concurrent.Executor

class CivsGateStairCornerTest : FunSpec({
    for (bulk in listOf(false, true)) for (down in listOf(false, true))
        test("a stair crossing keeps the side gate closed bulk=$bulk down=$down") {
            MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
                val world = CivsWorksiteWorldFixture("gate-stairs", Material.AIR) { data ->
                    if (data.material != Material.OAK_STAIRS) null else listOf(
                        BoundingBox(0.0, 0.0, 0.0, 1.0, .5, 1.0), BoundingBox(0.0, .5, 0.0, 1.0, 1.0, .5))
                }.also(paper.server::addWorld)
                for (x in -1..1) for (z in -1..1) world.loadChunk(x, z)
                for (x in 0..1) {
                    for (z in 0..1) world.getBlockAt(x, 64 - z, z).blockData = Bukkit.createBlockData(
                        "minecraft:oak_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]")
                    world.getBlockAt(x, 65, 0).blockData = Bukkit.createBlockData(
                        "minecraft:birch_fence_gate[facing=north,in_wall=false,open=${x == 0},powered=false]")
                }
                val side = world.getBlockAt(1, 65, 0)
                val high = Location(world, .5, 65.0, .5, -45f, 0f)
                val low = Location(world, 1.5, 64.0, 1.5, 135f, 0f)
                var at = if (down) high else low
                val target = if (down) low else high
                val allowed = { p: CivPosition -> p.x in 0..1 && p.z in 0..1 && p.y in 64..65 }
                val tasks = LifecycleTaskScope(BukkitTaskScheduler(paper.createSimplePlugin("GateStairCorner")))
                val work = BudgetedTaskQueue(tasks, 1000, nanoTime = { 0L })
                val workers = ArrayDeque<Runnable>()
                val navigation = CivsResidentNavigation(tasks, work, Executor { workers.addLast(it) }, snapshotContextFree = { true })
                try {
                    // The gate beside the open lane is outside the permitted waypoints.
                    val lane = { p: CivPosition -> allowed(p) && (p.x != 1 || p.z != 0) }
                    val route = if (bulk) navigation.request(world, at, target, lane, { _, _ -> true }, { 1.0 },
                        null, CitizenSnapshotPolicy({ p, _ -> lane(p) }, { _, _ -> true }))
                    else navigation.request(world, at, target, lane, { _, _ -> true }, { 1.0 })
                    var pulses = 0
                    while (route.searching && pulses++ < 300) {
                        while (workers.isNotEmpty()) workers.removeFirst().run()
                        paper.performTicks(1)
                        navigation.pulse()
                    }
                    route.searching shouldBe false
                    route.failure shouldBe null
                    val city = Settlement(UUID(0, 1), UUID(0, 2), "Gate", world.uid, CivPosition(0, 65, 0),
                        8, "fixture", Stock(), emptyList(), emptyList())
                    for (tick in 1..80) {
                        if (route.finished) break
                        route.move(at, .8) { destination ->
                            citizenOpenRouteDoors(city, emptySet(), at, destination, { _, p -> !lane(p) })
                        }?.let { next ->
                            citizenPacketBodyClear(world, next.point(), false) shouldBe true
                            at = next
                        }
                        withClue("tick=$tick at=$at") { route.failure shouldBe null }
                    }
                    route.finished shouldBe true
                    (at.distanceSquared(target) < .000001) shouldBe true
                    (side.blockData as Gate).isOpen shouldBe false
                    // A previously valid diagonal must not be replayed after the side gate closes.
                    val replay = CitizenPacketRoute(world, high, low, allowed, { _, _ -> true }, { 1.0 })
                    val diagonal = CitizenPlannedStep(low.point(), CitizenRouteAction.STEP)
                    replay.validatedCachedStepCost(high.point(), diagonal).isFinite() shouldBe false
                    side.blockData = (side.blockData as Gate).also { it.isOpen = true }
                    replay.validatedCachedStepCost(high.point(), diagonal).isFinite() shouldBe true
                } finally {
                    navigation.clear()
                    work.close()
                    tasks.close()
                }
            }
        }
})
