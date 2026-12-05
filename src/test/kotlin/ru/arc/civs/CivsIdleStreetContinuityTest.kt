package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID

class CivsIdleStreetContinuityTest : FunSpec({
    test("idle crushers keep moving across prepared streets and outing boundaries during the ordinary village census") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.world.time = 6_000
            h.background = true
            val template = h.city
            val first = template.workers.single()
            val workers = List(32) { index ->
                first.copy(id = UUID(0, 42L + index), name = "Worker $index", assignment = UUID(100L + index / 8, 11))
            }
            val starts = mutableMapOf<UUID, Location>()
            for ((townIndex, roster) in workers.chunked(8).withIndex()) {
                val x0 = 224 * townIndex
                val center = CivPosition(x0, 64, 0)
                val hall = template.buildings.single().copy(id = UUID(100L + townIndex, 10), anchor = center, entrance = center,
                    bounds = CivBox(CivPosition(x0 - 2, 64, -2), CivPosition(x0 + 2, 68, 2)))
                val post = CivPosition(x0 - 5, 64, -8)
                val crusher = hall.copy(id = UUID(100L + townIndex, 11), type = BuildingType.CRUSHER, schematicId = "crusher1",
                    anchor = post, entrance = post, control = null, bounds = CivBox(CivPosition(x0 - 7, 63, -13), CivPosition(x0 - 3, 67, -9)))
                val town = template.copy(id = if (townIndex == 0) template.id else UUID(200L + townIndex, 1),
                    center = center, autonomy = CivAutonomy(), buildings = listOf(hall, crusher), workers = roster)
                if (townIndex == 0) h.city = town else h.otherCities += town
                for (cx in (x0 shr 4) - 3..(x0 shr 4) + 5) for (cz in -3..3) h.world.loadChunk(cx, cz)
                for ((i, worker) in roster.withIndex()) {
                    val z = 5 + i * 2
                    for (x in -35..80) {
                        val support = if (townIndex % 2 == 1 && Math.floorMod(x, 12) >= 6) 64 else 63
                        h.world.getBlockAt(x0 + x, support, z).type = Material.DIRT_PATH
                    }
                    val start = Location(h.world, x0 + 4.5, 63.9375, z + .5, -90f, 0f)
                    starts[worker.id] = start
                    h.owner.requestAdmissionAt(town.id, worker.id, start)
                }
            }
            repeat(workers.size / 2 + 3) { h.owner.pulse(1_000); h.clearRecordedCalls() }
            val actors = workers.map { h.actor(it.id) }
            for (actor in actors) actor.npc.teleport(starts.getValue(actor.workerId))
            h.navigationNow = 2_000
            h.owner.pulse(2_000)
            val started = mutableSetOf<UUID>()
            val reachedUpper = mutableSetOf<UUID>()
            for (tick in 1..425) {
                val before = actors.map { it.npc.location }
                h.navigate()
                val now = requireNotNull(h.navigationNow)
                if (tick % 5 == 0) h.owner.pulseFieldWork(now) else h.owner.pulseResidentGroup(now)
                if (tick % 20 == 0) h.owner.pulse(now)
                for ((i, actor) in actors.withIndex()) {
                    val at = actor.npc.location
                    val stride = at.x - before[i].x
                    if (at.distanceSquared(before[i]) > .000001) started += actor.workerId
                    if (at.y >= 64.93) reachedUpper += actor.workerId
                    if (actor.workerId in started) withClue("tick=$tick resident=$i x=${at.x} stride=$stride") {
                        (stride in 0.0.. .118251) shouldBe true
                        (at.distanceSquared(before[i]) > .000001) shouldBe true
                        at.z shouldBe starts.getValue(actor.workerId).z
                        actor.plan.idleReason shouldBe "waiting-orders"
                        (actor.route?.wanderWalk != null) shouldBe true
                    }
                }
                if (tick % 20 == 0) h.clearRecordedCalls()
            }
            started.size shouldBe workers.size
            actors.all { it.npc.location.x - starts.getValue(it.workerId).x > 35.0 } shouldBe true
            reachedUpper shouldBe workers.filterIndexed { index, _ -> index / 8 % 2 == 1 }.mapTo(mutableSetOf()) { it.id }
            h.deliveries shouldBe 0
            h.pendingNavigationWorkers shouldBe 0

            h.prepareHallMeals(setOf(h.workerId))
            for (tick in 426..445) {
                h.navigate()
                val now = requireNotNull(h.navigationNow)
                if (tick % 5 == 0) h.owner.pulseFieldWork(now) else h.owner.pulseResidentGroup(now)
                if (tick % 20 == 0) h.owner.pulse(now)
                if (h.actor().mealVisit != null) break
            }
            val hungry = h.actor()
            hungry.route?.wanderWalk shouldBe null
            (hungry.mealVisit != null) shouldBe true

            val lastLight = actors.drop(1).map { it.npc.location.point() }
            h.world.time = 13_000
            repeat(12) {
                h.navigate()
                for ((actor, dusk) in actors.drop(1).zip(lastLight)) {
                    // A resident already descending can settle vertically after nightfall.
                    actor.npc.location.x shouldBe dusk.x
                    actor.npc.location.z shouldBe dusk.z
                }
            }
            actors.drop(1).all { it.route?.wanderWalk == null } shouldBe true
        }
    }
})
