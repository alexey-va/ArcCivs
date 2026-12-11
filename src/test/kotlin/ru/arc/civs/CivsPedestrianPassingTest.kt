package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Location
import org.bukkit.Material
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID
import kotlin.math.abs

class CivsPedestrianPassingTest : FunSpec({
    test("a work route stays straight when only the middle column of a passing lane is magma") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = ResidentRuntimeWorld().also(paper.server::addWorld)
            world.loadChunk(0, 0)
            val id = UUID(0, 1)
            fun walk(support: Material): List<Location> {
                world.getBlockAt(2, 63, 1).type = support
                var at = Location(world, .5, 64.0, .5, -90f, 0f)
                val target = at.clone().add(6.0, 0.0, 0.0)
                val route = CitizenPacketRoute(world, at, target, { true }, { _, _ -> true }, { 1.0 })
                route.acceptSearch(CitizenSearchResult(emptyList(), 6, (1..6).map {
                    CitizenPlannedStep(CitizenPoint(it + .5, 64.0, .5), CitizenRouteAction.WALK)
                }))
                val positions = List(45) { tick ->
                    val frame = CitizenPedestrians(tick.toLong())
                    frame.add(id, world.uid, at.point(), 1.0, 1.8, at.yaw)
                    frame.add(UUID(0, 2), world.uid, CitizenPoint(2.5, 64.0, .5), 1.0, 1.8, null)
                    at = route.move(at, route.passingSpeed(frame, id, at, .8)) { true } ?: at
                    at
                }
                route.failure shouldBe null
                at.point() shouldBe target.point()
                return positions
            }
            walk(Material.STONE).any { it.blockX == 2 && it.blockZ == 1 } shouldBe true
            walk(Material.MAGMA_BLOCK).all { it.z == .5 } shouldBe true
        }
    }

    test("only overlapping heights in the same world need room and child bodies use their actual scale") {
        val world = UUID(1, 0)
        val self = UUID(0, 1)
        val at = Location(null, -.5, 64.0, -.5, -90f, 0f)
        fun encounter(y: Double, z: Double = -.5, otherWorld: UUID = world): CitizenPedestrians.Encounter? {
            val frame = CitizenPedestrians(1)
            frame.add(self, world, at.point(), .5, .9, -90f)
            frame.add(UUID(0, 2), otherWorld, CitizenPoint(.5, y, z), 1.0, 1.8, null)
            return frame.encounter(self, at, 1.0, 0.0)
        }
        encounter(64.9) shouldBe null
        encounter(62.2) shouldBe null
        encounter(64.0, otherWorld = UUID(2, 0)) shouldBe null
        encounter(64.0, z = .08) shouldBe null
        val stationary = requireNotNull(encounter(64.5))
        stationary.oncoming shouldBe false
        (abs(stationary.side - .51) < .000001) shouldBe true
    }

    test("a full frame of simultaneous encounters admits four terrain checks and resets on the next tick") {
        val world = UUID(1, 0)
        val positions = List(CivsSettings.MAXIMUM_NPCS) { i ->
            Location(null, (i / 2) * 8.0 + (i % 2) * 2.0, 64.0, .5, if (i % 2 == 0) -90f else 90f, 0f)
        }
        repeat(2) { tick ->
            val frame = CitizenPedestrians(tick.toLong())
            positions.forEachIndexed { i, at -> frame.add(UUID(0, i.toLong()), world, at.point(), 1.0, 1.8, at.yaw) }
            positions.indices.count { i ->
                frame.encounter(UUID(0, i.toLong()), positions[i], if (i % 2 == 0) 1.0 else -1.0, 0.0) != null
            } shouldBe 4
        }
    }

    test("visible walkers pass each other without physical collisions, extra searches or missed arrivals") {
        residentRuntime(workerId = UUID(0, 1)) { h ->
            for (z in -1..1) h.world.loadChunk(-2, z)
            val neighbour = UUID(0, 2)
            h.city = h.city.copy(workers = h.city.workers + CivWorker(neighbour, "Neighbour", null))
            h.owner.pulse(2_000L)
            val runtime = CitizenRuntime(h.paper.createSimplePlugin("StreetWalk"), entityCollisions = false) { listOf(h.city) }
            val actors = listOf(h.actor(), h.actor(neighbour))
            for (actor in actors) {
                runtime.actors[actor.workerId] = actor
                every { actor.npc.viewRange } returns 48.0
            }
            val audience = CivsCitizenAudience(runtime, 48, { true }, { false }) { _, _ -> }
            val work = mockk<CivsCitizenWork>(relaxed = true) {
                every { workingTravel(actors[0]) } returns true
            }
            val routes = mockk<CivsCitizenRoutes>(relaxed = true)
            val logistics = mockk<CivsCitizenLogistics>(relaxed = true)
            val collisions = CivsCitizenCollisions(runtime, { routes }, { error("unexpected leisure change") }, { work },
                { logistics }, { audience }, { error("unexpected life change") }, { 0L }) { _, _, _ -> error("player scan") }
            val motion = CivsCitizenMotion(runtime, { collisions }, { routes }, { work }, { logistics }, { audience },
                mockk(relaxed = true), CivsPaths(), mockk(relaxed = true), mockk(relaxed = true),
                { _, _, _, _, _ -> }, { 1.0 }, { _, _ -> false }, { runtime.navigationTick * 50 })

            fun crossing(narrow: Boolean, visible: Boolean = true) {
                for ((i, actor) in actors.withIndex()) {
                    val sign = if (i == 0) 1 else -1
                    val from = Location(h.world, .5 - 4 * sign, 64.0, .5, -90f * sign, 0f)
                    actor.npc.teleport(from)
                    val target = from.clone().add(8.0 * sign, 0.0, 0.0)
                    val walk = CitizenPacketRoute(h.world, from, target, { true }, { _, _ -> true }, { 1.0 })
                    walk.readyWanderPath((1..8).map { CitizenPoint(from.x + sign * it, 64.0, .5) }) { _, _ -> true }
                    actor.route = CitizenRoute(from.point(), target, CitizenChunks.between(from.blockX, 0, target.blockX, 0),
                        0, 90_000, emptySet(), walk, null, CivPosition(target.blockX, 64, 0))
                }
                var slowerTicks = 0
                repeat(85) {
                    val before = actors.map { it.npc.location }
                    motion.activateNavigating()
                    val (a, b) = actors.map { it.npc.location }
                    if (narrow || !visible) {
                        a.z shouldBe .5
                        b.z shouldBe .5
                    } else (abs(a.x - b.x) >= .6 || abs(a.z - b.z) >= .6) shouldBe true
                    if (abs(before[1].distance(b) - .11825 / 2) < .000001) slowerTicks++
                    (before[0].distance(a) <= .172001 && before[1].distance(b) <= .118251) shouldBe true
                }
                slowerTicks shouldBe if (narrow && visible) 4 else 0
                for (actor in actors) {
                    val route = requireNotNull(actor.route)
                    actor.npc.location.point() shouldBe route.target.point()
                    route.motion.failure shouldBe null
                    route.motion.finished shouldBe true
                    route.motion.nodeCount shouldBe 0
                    route.motion.waitingForCollision shouldBe false
                    (abs(route.motion.forwardProgress - 8.0) < .000001) shouldBe true
                }
            }
            crossing(false)
            val viewer = h.paper.server.onlinePlayers.single()
            viewer.teleport(Location(h.world, .5, 120.0, .5))
            crossing(false, visible = false)
            viewer.teleport(Location(h.world, .5, 64.0, .5))
            for (x in -4..4) for (z in listOf(-1, 1)) h.world.getBlockAt(x, 64, z).type = Material.STONE
            crossing(true)
        }
    }
})
