package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID

class CivsCitizenStrollTest : FunSpec({
    test("a blocked stride uses the new street publication even while the plots are unchanged") {
        residentRuntime { h ->
            val hall = h.city.buildings.single()
            val board = hall.strollPlace(91, BuildingType.PLAN_BOARD, 28, 10)
            h.city = h.city.copy(buildings = listOf(hall, board))
            for (cx in 0..2) h.world.loadChunk(cx, 0)
            val street = (6..28).map { CivPosition(it, 64, 10) }
            for (p in street) h.world.getBlockAt(p.x, 63, p.z).type = Material.DIRT_PATH
            val roads = CivsPaths.RetainedRoads.from(h.city, CivAutonomousAccess(routes = mapOf(board.id to street)))
            val territory = CivRouteTerritory(h.city)
            val frame = CivSettlementWorkFrame(h.city, CivResidentReadFrame(), CivSettlementSupplyRead.EMPTY, roads, territory)
            h.owner.settlementFrames = { frame }
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, 12.5, 63.9375, 10.5, 90f, 0f))
            val walk = CitizenWanderWalk(hall, true, territory, actor.plan.token, 1_000L, 2, null,
                street.first(), CivsPaths.RetainedRoads.EMPTY)
            walk.destination = territory.localStrolls.single()
            walk.outingLimit = Int.MAX_VALUE
            walk.legs = 1
            walk.remaining += CitizenPoint(12.5, 64.0, 11.5)
            h.world.getBlockAt(12, 64, 11).type = Material.STONE
            val routes = h.owner.javaClass.getDeclaredField("routes").run {
                isAccessible = true
                get(h.owner) as CivsCitizenRoutes
            }
            routes.nextWanderLeg(actor, h.city, walk, 2_000L) shouldBe true
            (walk.streets === roads) shouldBe true
            (walk.destination === roads.strolls.single()) shouldBe true
            (requireNotNull(actor.route).target.blockX > 12) shouldBe true
            h.pendingNavigationWorkers shouldBe 0
        }
    }

    test("a free resident crosses the quarter, pauses near the board and heads towards a different address") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            val hall = h.city.buildings.single()
            val board = hall.strollPlace(91, BuildingType.PLAN_BOARD, 42, 10)
            val bakery = hall.strollPlace(92, BuildingType.BAKERY, 2, 10)
            h.city = h.city.copy(buildings = listOf(hall, board, bakery))
            for (cx in -1..3) h.world.loadChunk(cx, 0)
            for (x in 2..42) h.world.getBlockAt(x, 63, 10).type = Material.DIRT_PATH
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, 21.5, 63.9375, 10.5, 90f, 0f))
            h.holdNavigation = true
            h.navigationNow = 3_000
            val before = h.world.chunkSnapshotCaptures
            val visited = mutableListOf<String>()
            var stopped = 0
            var restedAt: CitizenPoint? = null
            var departed = false
            for (tick in 0..800) {
                if (tick % 10 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                h.navigate()
                val at = actor.npc.location
                at.blockZ shouldBe 10
                val status = h.owner.status(h.workerId).removePrefix("workers.status.")
                if (status.startsWith("walk-") && status != visited.lastOrNull()) visited += status
                if (status == "looking-around") {
                    if (restedAt == null) restedAt = at.point()
                    at.point() shouldBe restedAt
                    (at.blockX in 39..40) shouldBe true
                    stopped++
                }
                if (status == "walk-bakery" && at.blockX < 34) { departed = true; break }
            }
            withClue("goals=$visited, stop=$stopped, at=${actor.npc.location}") {
                visited shouldBe listOf("walk-board", "walk-bakery")
                (stopped in 35..145) shouldBe true
                departed shouldBe true
            }
            h.world.chunkSnapshotCaptures shouldBe before
            h.pendingNavigationWorkers shouldBe 0
            h.steps shouldBe emptyList()
            h.deliveries shouldBe 0
            h.observedWork() shouldBe 0L
        }
    }

    test("a paid street leads away from the destination before bending back and never permits a new shortcut") {
        residentRuntime(workerId = UUID(0, 82)) { h ->
            val hall = h.city.buildings.single()
            val board = hall.strollPlace(90, BuildingType.PLAN_BOARD, 8, 24)
            val city = h.city.copy(buildings = listOf(hall, board))
            val roads = buildSet {
                for (x in 4..23) add(CivPosition(x, 63, 10))
                for (z in 11..24) add(CivPosition(23, 63, z))
                for (x in 8..22) add(CivPosition(x, 63, 24))
            }
            for (cx in -1..2) for (cz in -1..2) h.world.loadChunk(cx, cz)
            for (p in roads) h.world.getBlockAt(p.x, p.y, p.z).type = Material.DIRT_PATH
            // This real spur points straight at the board but ends before the road turns back.
            for (z in 11..12) h.world.getBlockAt(12, 63, z).type = Material.DIRT_PATH
            val walk = CitizenWanderWalk(hall, false, CivRouteTerritory(city), h.actor().plan.token, 1_000L,
                80, null, CivPosition(12, 64, 10), CivsPaths.RetainedRoads.EMPTY)
            val place = CivsCitizenStroll.places(city.buildings, roads).single()
            walk.destination = place
            val wander = CitizenWander(h.workerId)
            var at = CitizenPoint(12.5, 63.9375, 10.5)
            place.roadSteps(at) shouldBe 40
            val seen = mutableSetOf<CitizenPoint>()
            val before = h.world.chunkSnapshotCaptures
            for (leg in 1..16) {
                val path = citizenWanderPath(h.world, at, walk, city.buildings, wander, 90f, .3) { true }
                withClue("from $at by $path") {
                    path.isNotEmpty() shouldBe true
                    for (step in path) {
                        (place.roadSteps(step) in 0 until place.roadSteps(at)) shouldBe true
                        seen.add(step) shouldBe true
                        at = step
                    }
                }
                if (place.nearby(at)) break
            }
            place.nearby(at) shouldBe true
            (seen.size >= 37) shouldBe true
            h.world.chunkSnapshotCaptures shouldBe before
            h.pendingNavigationWorkers shouldBe 0
        }
    }

    test("the same corner sends different residents to different real places and drops a blocked destination") {
        residentRuntime { h ->
            val hall = h.city.buildings.single()
            val places = CivsCitizenStroll.places(listOf(hall,
                hall.strollPlace(91, BuildingType.PLAN_BOARD, 28, 12),
                hall.strollPlace(92, BuildingType.TAVERN, -14, 12),
                hall.strollPlace(93, BuildingType.HOUSE, 9, -18),
                hall.strollPlace(94, BuildingType.BAKERY, -17, -19).copy(phase = BuildingPhase.CONSTRUCTING)))
            val start = CitizenPoint(7.5, 64.0, 8.5)
            val goals = (1..18).map { CitizenWander(UUID(0, it.toLong())).destination(places, start)?.status }
            goals.groupingBy { it }.eachCount() shouldBe mapOf("walk-board" to 6, "walk-tavern" to 6, "walk-neighbourhood" to 6)
            val walk = CitizenWanderWalk(hall, false, CivRouteTerritory(h.city), h.actor().plan.token, 1_000,
                4, null, hall.entrance, CivsPaths.RetainedRoads.EMPTY)
            walk.destination = places.first()
            walk.outingLimit = Int.MAX_VALUE
            walk.observeTail(start)
            repeat(5) {
                walk.legLimit += 4
                walk.observeTail(start.copy(z = start.z - it % 2))
            }
            walk.canExtend shouldBe false
            walk.endOfStroll shouldBe true
        }
    }
})

private fun CivBuilding.strollPlace(id: Long, type: BuildingType, x: Int, z: Int): CivBuilding {
    val entrance = CivPosition(x, 64, z)
    return copy(id = UUID(9, id), type = type, entrance = entrance, anchor = entrance, control = null,
        bounds = CivBox(CivPosition(x - 1, 63, z + 1), CivPosition(x + 1, 68, z + 4)))
}
