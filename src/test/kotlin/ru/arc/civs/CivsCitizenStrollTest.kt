package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID

class CivsCitizenStrollTest : FunSpec({
    test("three simultaneous street inspections spread across available stops even with identical first choices") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            val ids = listOf(h.workerId, UUID(0, 45), UUID(0, 48))
            val hall = h.city.buildings.single()
            val hut = hall.strollPlace(91, BuildingType.BUILDER_HUT, -28, 10)
            val forester = hall.strollPlace(92, BuildingType.FORESTER, 56, 10)
            h.city = h.city.copy(autonomy = CivAutonomy(), buildings = listOf(hall, hut, forester),
                workers = h.city.workers + ids.drop(1).map { CivWorker(it, "Neighbour", null) })
            for (cx in -2..3) h.world.loadChunk(cx, 0)
            val west = (0 downTo -28).map { CivPosition(it, 64, 10) }
            val east = (0..56).map { CivPosition(it, 64, 10) }
            for (p in west + east) h.world.getBlockAt(p.x, 63, p.z).type = Material.DIRT_PATH
            val roads = CivsPaths.RetainedRoads.from(h.city, CivAutonomousAccess(
                routes = mapOf(hut.id to west, forester.id to east)))
            roads.strolls.size shouldBe 3
            val frame = CivSettlementWorkFrame(h.city, CivResidentReadFrame(), CivSettlementSupplyRead.EMPTY, roads,
                CivRouteTerritory(h.city))
            h.owner.settlementFrames = { frame }
            h.owner.reportMissingSurface = { _, _ -> error("intact road") }
            h.owner.pulse(1_000)
            val actors = ids.map(h::actor)
            actors.forEachIndexed { index, actor ->
                actor.npc.teleport(Location(h.world, .5 + index, 63.9375, 10.5, 90f, 0f))
            }
            h.holdNavigation = true
            h.navigationNow = 2_000
            val before = h.world.chunkSnapshotCaptures
            val goals = mutableMapOf<UUID, CitizenPoint>()
            for (tick in 0..135) {
                if (tick % 10 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                h.navigate()
                for (actor in actors) actor.route?.wanderWalk?.destination?.let {
                    goals.putIfAbsent(actor.workerId, it.landmark)
                }
                if (goals.size == actors.size) break
            }
            withClue("goals=$goals") {
                goals.size shouldBe 3
                goals.values.toSet() shouldBe roads.strolls.map { it.landmark }.toSet()
            }
            val visitors = mutableMapOf<CitizenPoint, MutableSet<UUID>>()
            for (tick in 0..1_350) {
                val now = requireNotNull(h.navigationNow)
                if (tick % 10 == 0) h.owner.pulse(now)
                h.navigate()
                val taken = mutableSetOf<CitizenPoint>()
                for (actor in actors) {
                    val stop = actor.wander.restingAt(now)
                    if (stop != null) visitors.getOrPut(stop) { mutableSetOf() }.add(actor.workerId)
                    val target = actor.route?.wanderWalk?.destination?.landmark ?: stop ?: continue
                    withClue("tick=$tick, target=$target") { taken.add(target) shouldBe true }
                }
                if (visitors.size == 3 && visitors.values.any { it.size > 1 }) break
            }
            withClue("visitors=$visitors") {
                visitors.size shouldBe 3
                visitors.values.any { it.size > 1 } shouldBe true
            }
            h.world.chunkSnapshotCaptures shouldBe before
            h.pendingNavigationWorkers shouldBe 0
        }
    }

    test("two houses sharing an entrance count as one occupied stop") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            val ids = listOf(h.workerId, UUID(0, 45))
            val hall = h.city.buildings.single()
            val north = hall.strollPlace(91, BuildingType.HOUSE, 26, 10).copy(rotation = 180, schematicId = "house1")
            val south = north.copy(id = UUID(9, 92), rotation = 0,
                bounds = CivBox(CivPosition(25, 63, 6), CivPosition(27, 68, 9)))
            val west = hall.strollPlace(93, BuildingType.HOUSE, -24, 10).copy(rotation = 180, schematicId = "house1")
            h.city = CivsRules.validate(h.city.copy(buildings = listOf(hall, north, south, west),
                workers = h.city.workers + CivWorker(ids.last(), "Neighbour", null)))
            for (cx in -2..2) h.world.loadChunk(cx, 0)
            for (x in -24..26) h.world.getBlockAt(x, 63, 10).type = Material.DIRT_PATH
            val frame = CivSettlementWorkFrame(h.city, CivResidentReadFrame(), CivSettlementSupplyRead.EMPTY,
                CivsPaths.RetainedRoads.EMPTY, CivRouteTerritory(h.city))
            h.owner.settlementFrames = { frame }
            h.owner.pulse(1_000)
            val actors = ids.map(h::actor)
            actors.forEachIndexed { index, actor ->
                actor.npc.teleport(Location(h.world, .5 + index, 63.9375, 10.5, -90f, 0f))
            }
            h.navigationNow = 2_000
            for (tick in 0..135) {
                if (tick % 10 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                h.navigate()
                if (actors.all { it.route?.wanderWalk?.destination != null }) break
            }
            actors.map { it.route?.wanderWalk?.destination?.landmark }.toSet() shouldBe
                setOf(north.entrance.point(), west.entrance.point())
        }
    }

    test("a founding village has different street stops before any leisure building opens") {
        residentRuntime { h ->
            val hall = h.city.buildings.single().copy(phase = BuildingPhase.SITE)
            // First two completed branches of Auto1, relative to the future hall entrance.
            val hut = hall.strollPlace(91, BuildingType.BUILDER_HUT, -21, 12).copy(phase = BuildingPhase.ACTIVE)
            val forester = hall.strollPlace(92, BuildingType.FORESTER, 61, -32).copy(phase = BuildingPhase.ACTIVE)
            val quarry = hall.strollPlace(93, BuildingType.QUARRY, 61, 0).copy(phase = BuildingPhase.CONSTRUCTING)
            val west = (0..12).map { CivPosition(0, 64, it) } + (1..21).map { CivPosition(-it, 64, 12) }
            val east = (0..61).map { CivPosition(it, 64, 0) } + (1..32).map { CivPosition(61, 64, -it) }
            val access = CivAutonomousAccess(routes = mapOf(hut.id to west, forester.id to east, quarry.id to east.take(62)))
            val village = h.city.copy(buildings = listOf(hall, hut, forester, quarry))
            val roads = CivsPaths.RetainedRoads.from(village, access)
            val start = east.first().point()
            val places = roads.strolls
            withClue(places.map { it.landmark }) {
                places.map { it.building.id }.toSet() shouldBe setOf(hut.id, forester.id)
                (places.size >= 3) shouldBe true
                places.all { it.hasStreet && it.roadSteps(start) >= 10 && it.roadSteps(it.landmark) == 0 &&
                    village.buildings.all { b -> it.landmark.distanceSquared(b.entrance.point()) >= 36.0 } } shouldBe true
                // A parallel path three blocks away can be separated by a wall.
                val near = places.last()
                near.nearby(near.landmark.copy(z = near.landmark.z + 3), road = -1) shouldBe false
                val visits = (0..23).mapNotNull { CivsCitizenStroll.choose(places, start, null, it) }
                (visits.map { it.landmark }.distinct().size >= 3) shouldBe true
                visits.forEach { visit ->
                    val next = CivsCitizenStroll.choose(places, visit.landmark, visit.building.id, 0)
                    (next != null && next.building.id != visit.building.id) shouldBe true
                }
            }
            CivsCitizenStroll.places(village.buildings) shouldBe emptyList()
            val board = hut.strollPlace(94, BuildingType.PLAN_BOARD, -9, 21)
            val tavern = hut.strollPlace(95, BuildingType.TAVERN, 34, 15)
            val growing = village.copy(buildings = village.buildings + board)
            val withBoard = CivsPaths.RetainedRoads.from(growing, access).strolls
            for (turn in 0..7) CivsCitizenStroll.choose(withBoard, start, null, turn)?.building?.id shouldBe board.id
            val mature = growing.copy(buildings = growing.buildings + tavern)
            CivsPaths.RetainedRoads.from(mature, access).strolls.map { it.building.id } shouldBe listOf(board.id, tavern.id)
            h.pendingNavigationWorkers shouldBe 0
        }
    }

    test("a free founder inspects alternate branches, takes breaks and leaves both loading doors clear") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            val hall = h.city.buildings.single()
            val hut = hall.strollPlace(91, BuildingType.BUILDER_HUT, -28, 10)
            val forester = hall.strollPlace(92, BuildingType.FORESTER, 56, 10)
            h.city = h.city.copy(autonomy = CivAutonomy(), buildings = listOf(hall, hut, forester))
            for (cx in -2..3) h.world.loadChunk(cx, 0)
            val west = (0 downTo -28).map { CivPosition(it, 64, 10) }
            val east = (0..56).map { CivPosition(it, 64, 10) }
            for (p in west + east) h.world.getBlockAt(p.x, 63, p.z).type = Material.DIRT_PATH
            val roads = CivsPaths.RetainedRoads.from(h.city, CivAutonomousAccess(
                routes = mapOf(hut.id to west, forester.id to east)))
            val frame = CivSettlementWorkFrame(h.city, CivResidentReadFrame(), CivSettlementSupplyRead.EMPTY, roads,
                CivRouteTerritory(h.city))
            h.owner.settlementFrames = { frame }
            h.owner.reportMissingSurface = { _, _ -> error("intact road") }
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, .5, 63.9375, 10.5, 90f, 0f))
            h.navigationNow = 2_000
            val before = h.world.chunkSnapshotCaptures
            val pauses = mutableListOf<Int>()
            var checking = false
            for (tick in 0..2250) {
                if (tick % 10 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                h.navigate()
                val at = actor.npc.location
                at.blockZ shouldBe 10
                val status = h.owner.status(h.workerId).removePrefix("workers.status.")
                if (status == "checking-street") checking = true
                if (status == "looking-around" && at.blockX != pauses.lastOrNull()) {
                    pauses += at.blockX
                    if (pauses.size == 3) break
                }
            }
            withClue("pauses=$pauses, last=${h.owner.status(h.workerId)}, at=${actor.npc.location}") {
                checking shouldBe true
                pauses.size shouldBe 3
                pauses.zipWithNext().all { (x, y) -> x * y < 0 } shouldBe true
                pauses.all { it in -22..50 } shouldBe true
            }
            h.world.chunkSnapshotCaptures shouldBe before
            h.pendingNavigationWorkers shouldBe 0
            h.observedWork() shouldBe 0L
        }
    }

    for (length in listOf(28, 60)) test("the first street $length has a usable stop and the next outing finds a new landmark") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            val hall = h.city.buildings.single()
            val hut = hall.strollPlace(91, BuildingType.BUILDER_HUT, length, 10)
            val park = hall.strollPlace(92, BuildingType.DECORATION, -24, 10).copy(schematicId = CivsParks.SMALL_PARK)
            val east = (0..length).map { CivPosition(it, 64, 10) }
            val west = (0 downTo -24).map { CivPosition(it, 64, 10) }
            for (cx in -2..4) h.world.loadChunk(cx, 0)
            for (p in east + west) h.world.getBlockAt(p.x, 63, p.z).type = Material.DIRT_PATH
            fun publish(openPark: Boolean) {
                h.city = h.city.copy(buildings = if (openPark) listOf(hall, hut, park) else listOf(hall, hut))
                val paid = if (openPark) mapOf(hut.id to east, park.id to west) else mapOf(hut.id to east)
                val roads = CivsPaths.RetainedRoads.from(h.city, CivAutonomousAccess(routes = paid))
                val frame = CivSettlementWorkFrame(h.city, CivResidentReadFrame(), CivSettlementSupplyRead.EMPTY, roads,
                    CivRouteTerritory(h.city))
                h.owner.settlementFrames = { frame }
            }
            publish(false)
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, .5, 63.9375, 10.5, 90f, 0f))
            h.navigationNow = 2_000
            val before = h.world.chunkSnapshotCaptures
            val stops = mutableListOf<Int>()
            var parkOpen = false
            for (tick in 0..1950) {
                if (tick % 10 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                h.navigate()
                val status = h.owner.status(h.workerId).removePrefix("workers.status.")
                val x = actor.npc.location.blockX
                if (status == "looking-around" && x != stops.lastOrNull()) {
                    stops += x
                    if (stops.size == 2) break
                }
                if (length == 28 && stops.isNotEmpty() && !parkOpen && actor.route?.wanderWalk != null) {
                    publish(true)
                    parkOpen = true
                }
            }
            withClue("length=$length, stops=$stops, last=${actor.npc.location}") {
                stops.size shouldBe 2
                (stops.first() > 0) shouldBe true
                if (length == 28) (stops.last() in -27..-21) shouldBe true
                else (kotlin.math.abs(stops.last() - stops.first()) >= 12) shouldBe true
            }
            h.world.chunkSnapshotCaptures shouldBe before
            h.pendingNavigationWorkers shouldBe 0
            h.observedWork() shouldBe 0L
        }
    }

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
