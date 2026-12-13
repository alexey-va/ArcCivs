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
    test("a full cell cannot vouch for a free lane on the other side of a step") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = ResidentRuntimeWorld().also(paper.server::addWorld)
            val walker = UUID(0, 1)
            val at = Location(world, 12259.5, 69.0, 9647.5)
            val foot = CitizenPoint(12257.5, 68.0, 9648.5)
            val frame = CitizenPedestrians(1)
            frame.add(walker, world.uid, at.point(), 1.0, 1.8, 90f)
            frame.add(UUID(0, 2), world.uid, foot.copy(z = 9649.108), 1.0, 1.8, null)
            for (i in 0..3) frame.add(UUID(1, i.toLong()), world.uid, foot.copy(x = 12256.5, z = foot.z + i), 1.0, 1.8, null)
            frame.add(UUID(0, 3), world.uid, foot.copy(x = 12259.5, y = 69.0), 1.0, 1.8, null)
            frame.add(UUID(0, 4), world.uid, foot.copy(x = 12258.5, z = 9649.5), 1.0, 1.8, null)
            frame.reserveLandingPass(walker, at, foot, 0.0, 1.0, 1.0, 0.0) shouldBe false
            frame.canCheckLanding shouldBe true
        }
    }

    test("Auto1 strolls round a stationary builder on a step once and keep the original way out if unsafe") {
        MockBukkitTestRuntime.open().use { paper ->
            var reads = 0
            val world = object : ResidentRuntimeWorld() {
                override fun getBlockAt(x: Int, y: Int, z: Int) = super.getBlockAt(x, y, z).also { reads++ }
            }.also(paper.server::addWorld)
            for (z in 602..603) world.loadChunk(766, z)
            // Auto1 south of the hall. Both parallel lanes have a full drop at the corner.
            for (x in 12257..12259) {
                world.getBlockAt(x, 68, 9647).type = if (x == 12257) Material.DIRT else Material.COARSE_DIRT
            }
            for (x in 12257..12258) for (z in 9648..9651) world.getBlockAt(x, 67, z).type = Material.COARSE_DIRT
            val street = (12259 downTo 12257).map { CitizenPoint(it + .5, 69.0, 9647.5) } +
                (9648..9651).map { CitizenPoint(12257.5, 68.0, it + .5) }
            val builder = CitizenPoint(12257.5, 68.0, 9649.108)
            val id = UUID(0, 5)
            fun pass(up: Boolean, obstacle: Material = Material.AIR, turn: Boolean = false) {
                val safe = obstacle == Material.AIR
                world.getBlockAt(12258, 67, 9648).type =
                    if (obstacle == Material.MAGMA_BLOCK) obstacle else Material.COARSE_DIRT
                for (y in 68..69) world.getBlockAt(12258, y, 9649).type =
                    if (obstacle == Material.IRON_DOOR) obstacle else Material.AIR
                val path = if (turn) street.dropLast(1) + CitizenPoint(12258.5, 68.0, 9650.5) else street
                val points = if (up) path.asReversed() else path
                var at = points.first().let { Location(world, it.x, it.y, it.z, if (up && !turn) 180f else 90f, 0f) }
                val end = points.last().let { Location(world, it.x, it.y, it.z) }
                val route = CitizenPacketRoute(world, at, end, { true }, { _, _ -> true }, { 1.0 })
                route.readyWanderPath(points.drop(1).take(5)) { _, _ -> true }
                var attempts = 0
                var held = 0
                repeat(170) { tick ->
                    if (tick == 1) route.appendWanderPath(points.takeLast(1), at.point()) shouldBe true
                    val frame = CitizenPedestrians(tick.toLong())
                    frame.add(id, world.uid, at.point(), 1.0, 1.8, at.yaw)
                    frame.add(UUID(0, 1), world.uid, builder, 1.0, 1.8, null)
                    val before = reads
                    val speed = route.passingSpeed(frame, id, at, .5)
                    if (reads > before) attempts++
                    if (!safe && attempts > 0 && held < 65) {
                        held++
                        return@repeat
                    }
                    val next = route.move(at, speed) { true } ?: at
                    if (turn) (route.finished || next.distanceSquared(at) > .000001) shouldBe true
                    else if (safe) (abs(next.x - builder.x) >= .6 || abs(next.z - builder.z) >= .6) shouldBe true
                    else if (next.z > 9647.7) next.x shouldBe builder.x
                    at = next
                }
                attempts shouldBe if (turn) 0 else 1
                route.failure shouldBe null
                route.finished shouldBe true
                (at.distanceSquared(end) < .000001) shouldBe true
            }
            for (up in listOf(false, true)) {
                pass(up)
                pass(up, Material.MAGMA_BLOCK)
                pass(up, Material.IRON_DOOR)
                pass(up, turn = true)
            }
        }
    }

    test("Auto1 strolls keep their distance on the same street without spending a passing lane") {
        MockBukkitTestRuntime.open().use { paper ->
            var reads = 0
            val world = object : ResidentRuntimeWorld() {
                override fun getBlockAt(x: Int, y: Int, z: Int) = super.getBlockAt(x, y, z).also { reads++ }
            }.also(paper.server::addWorld)
            world.loadChunk(0, 0)
            fun street(from: Location, end: Int): CitizenPacketRoute {
                val to = Location(world, end + .5, 64.0, .5)
                return CitizenPacketRoute(world, from, to, { it.z == 0 }, { _, _ -> true }, { 1.0 }).also {
                    it.readyWanderPath((from.blockX + 1..end).map { x -> CitizenPoint(x + .5, 64.0, .5) }) { _, _ -> true }
                }
            }
            val fast = UUID(0, 3)
            val slow = UUID(0, 4)
            var back = Location(world, .5, 64.0, .5, -90f, 0f)
            var front = back.clone().add(1.0, 0.0, 0.0)
            val follower = street(back, 12)
            val leader = street(front, 14)
            repeat(150) { tick ->
                val frame = CitizenPedestrians(tick.toLong())
                frame.add(fast, world.uid, back.point(), 1.0, 1.8, back.yaw)
                frame.add(slow, world.uid, front.point(), 1.0, 1.8, front.yaw)
                val before = reads
                val pace = follower.passingSpeed(frame, fast, back, .495)
                val lead = leader.passingSpeed(frame, slow, front, .425)
                reads shouldBe before
                lead shouldBe .425
                (pace in .2475.. .495) shouldBe true
                follower.passingSpeed(null, fast, back, .495) shouldBe .495
                val previous = back
                back = follower.move(back, pace) { true } ?: back
                front = leader.move(front, lead) { true } ?: front
                if (!follower.finished) (back.x - previous.x in .053.. .106426) shouldBe true
                (front.x - back.x >= .6) shouldBe true
                back.z shouldBe .5
            }
            back.x shouldBe 12.5
            front.x shouldBe 14.5
            for (route in listOf(follower, leader)) {
                route.failure shouldBe null
                route.waitingForCollision shouldBe false
                route.nodeCount shouldBe 0
            }
        }
    }

    test("a stroll follows on either side of the four-bend budget and never blocks on a stalled heading") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = ResidentRuntimeWorld().also(paper.server::addWorld)
            world.loadChunk(0, 0)
            val self = UUID(0, 1)
            val at = Location(world, .5, 64.0, .5, -90f, 0f)
            val to = at.clone().add(1.0, 0.0, 0.0)
            val walk = CitizenPacketRoute(world, at, to, { true }, { _, _ -> true }, { 1.0 })
            walk.readyWanderPath(listOf(to.point())) { _, _ -> true }
            val frame = CitizenPedestrians(1)
            frame.add(self, world.uid, at.point(), 1.0, 1.8, at.yaw)
            frame.add(UUID(0, 2), world.uid, CitizenPoint(.9, 64.0, .5), 1.0, 1.8, at.yaw)
            val speed = walk.passingSpeed(frame, self, at, .5)
            (speed in .25.. .49) shouldBe true
            repeat(5) { i ->
                val start = at.clone().add(10.0 * (i + 1), 0.0, 0.0)
                val id = UUID(1, i.toLong())
                frame.add(id, world.uid, start.point(), 1.0, 1.8, at.yaw)
                frame.add(UUID(2, i.toLong()), world.uid, start.clone().add(2.0, 0.0, 0.0).point(), 1.0, 1.8, 90f)
                (frame.encounter(id, start, 1.0, 0.0) != null) shouldBe (i < 4)
            }
            walk.passingSpeed(frame, self, at, .5) shouldBe speed
        }
    }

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
