package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID
import kotlin.math.abs

class CivsCitizenWanderPaceTest : FunSpec({
    test("on the same street each resident settles into a steady pace for the whole outing") {
        fun strides(id: Long, startedAt: Long): List<Double> {
            val strides = mutableListOf<Double>()
            residentRuntime(workerId = UUID(0, id)) { h ->
                h.navigationNow = startedAt
                val actor = h.actor()
                val walk = h.streetWalk(actor)
                repeat(50) { frame ->
                    // Replacing a short path within this outing must not restart its pace.
                    if (frame == 34) h.installStreet(actor, actor.npc.location, walk)
                    val before = actor.npc.location
                    h.navigate()
                    strides += actor.npc.location.z - before.z
                    actor.route?.wanderWalk shouldBe walk
                }
                h.pendingNavigationWorkers shouldBe 0
                h.steps shouldBe emptyList()
            }
            strides.all { it in .094599.. .118251 } shouldBe true
            strides.zipWithNext().all { (a, b) -> abs(b - a) <= .0027 } shouldBe true
            strides.takeLast(20).all { abs(it - strides.last()) < .000001 } shouldBe true
            return strides
        }
        val first = strides(42, 2_000).last()
        val other = strides(43, 2_000).last()
        val next = strides(42, 12_000).last()
        withClue("blocks per tick on the same road: first=$first other=$other next=$next") {
            (abs(first - other) > .01) shouldBe true
            (abs(first - next) in .001.. .009) shouldBe true
        }
    }

    test("the same resident slows on a park outing and during a street check") {
        fun pace(park: Boolean = false, inspecting: Boolean = false): Double {
            var stride = 0.0
            residentRuntime(workerId = UUID(0, 42)) { h ->
                h.navigationNow = 2_000
                val actor = h.actor()
                val walk = h.streetWalk(actor)
                val goal = if (park) walk.home.copy(type = BuildingType.DECORATION, schematicId = CivsParks.SMALL_PARK)
                    else walk.home.copy(type = BuildingType.PLAN_BOARD)
                walk.destination = CivsCitizenStroll.places(listOf(goal)).single()
                walk.checkingStreet = inspecting
                repeat(44) { h.navigate() }
                val before = actor.npc.location
                h.navigate()
                stride = actor.npc.location.distance(before)
                h.pendingNavigationWorkers shouldBe 0
            }
            return stride
        }
        val toBoard = pace()
        (pace(park = true) < toBoard - .008) shouldBe true
        (pace(inspecting = true) < toBoard - .004) shouldBe true
    }

    test("an unseen resident making way keeps the ordinary stride") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.navigationNow = 2_000
            h.background = true
            val actor = h.actor()
            h.streetWalk(actor)
            repeat(30) { h.navigate() }
            val before = actor.npc.location
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 200.5, 64.0, .5))
            actor.wander.makeWay(30)
            h.navigate()
            actor.npc.location.distance(before) shouldBe (.11825 plusOrMinus .000001)
        }
    }

    test("a settled stroll preserves the ordinary step up, step down and work speed") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.navigationNow = 2_000
            val actor = h.actor()
            val walk = h.streetWalk(actor)
            repeat(32) { h.navigate() }
            val from = Location(h.world, 4.5, 64.0, .5)
            h.world.getBlockAt(4, 64, 1).type = Material.STONE
            val steps = listOf(CitizenPoint(4.5, 65.0, 1.5), CitizenPoint(4.5, 64.0, 2.5))
            val reference = h.installStreet(actor, from, walk, steps)
            h.installStreet(actor, from, walk, steps)
            var before = from
            repeat(40) {
                if (reference.finished) return@repeat
                before = requireNotNull(reference.move(before, .55) { true })
                h.navigate()
                actor.npc.location.point() shouldBe before.point()
            }
            before.point() shouldBe steps.last()
            actor.returningToWarehouse = true
            h.installStreet(actor, before, null)
            h.navigate()
            actor.npc.location.distance(before) shouldBe (.172 plusOrMinus .000001)
        }
    }
})

private fun ResidentRuntime.streetWalk(actor: CitizenActor): CitizenWanderWalk {
    val walk = CitizenWanderWalk(city.buildings.single(), false, CivRouteTerritory(city), actor.plan.token,
        requireNotNull(navigationNow), 10, null, CivPosition(4, 64, 0), CivsPaths.RetainedRoads.EMPTY)
    walk.outingLimit = Int.MAX_VALUE
    walk.blockedAhead = true
    installStreet(actor, Location(world, 4.5, 64.0, .5), walk)
    return walk
}

private fun ResidentRuntime.installStreet(actor: CitizenActor, from: Location, walk: CitizenWanderWalk?,
    steps: List<CitizenPoint> = (1..10).map { CitizenPoint(from.x, from.y, from.z + it) }): CitizenPacketRoute {
    actor.npc.teleport(from)
    val end = steps.last().let { Location(world, it.x, it.y, it.z) }
    val motion = CitizenPacketRoute(world, from, end, { true }, { _, _ -> true }, { 1.0 })
    motion.readyWanderPath(steps) { _, _ -> true }
    actor.route = CitizenRoute(from.point(), end, CitizenChunks.between(from.blockX, from.blockZ, end.blockX, end.blockZ),
        requireNotNull(navigationNow), 30_000, emptySet(), motion, null, CivPosition(end.blockX, end.blockY, end.blockZ),
        idleAnchor = walk?.anchor, wanderWalk = walk)
    return motion
}
