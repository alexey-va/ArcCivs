package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID

class CivsCitizenWanderExitTest : FunSpec({
    for (upgrade in listOf(false, true)) test("a resident leaves the hall on foot during " +
        if (upgrade) "a live upgrade" else "its first construction") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            // Relative to the entrance. Auto1 woke behind the barrel, Auto4 nine cells inside.
            val door = CivPosition(0, 64, 0)
            val control = CivPosition(1, 64, -1)
            val hall = h.city.buildings.single().copy(entrance = door, control = control,
                bounds = CivBox(CivPosition(-12, 61, -21), CivPosition(12, 82, -1)),
                phase = if (upgrade) BuildingPhase.ACTIVE else BuildingPhase.CONSTRUCTING)
            val plan = hall.copy(level = if (upgrade) 2 else 1, phase = BuildingPhase.CONSTRUCTING)
            val order = CivConstruction(UUID(0, 76), hall.id, plan.level, 100, 8, ConstructionPhase.READY_TO_PLACE,
                Stock(), plannedBuilding = plan)
            h.city = h.city.copy(autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL),
                buildings = listOf(hall), construction = order)
            h.world.getBlockAt(1, 64, -1).type = Material.BARREL
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 6.5, 64.0, 2.5))
            val actor = h.actor()
            val start = if (upgrade) Location(h.world, .5, 64.0, -8.5) else Location(h.world, 1.5, 64.0, -1.5)
            actor.npc.teleport(start)
            citizenDepartureBuilding(h.city, start) shouldBe null
            val deferred = h.city.copy(construction = null, deferredConstruction = listOf(order))
            citizenDepartureBuilding(deferred, start, stroll = true) shouldBe hall
            val extra = plan.copy(bounds = plan.bounds.copy(max = plan.bounds.max.copy(x = 14)))
            val expanded = deferred.copy(deferredConstruction = listOf(order.copy(plannedBuilding = extra)))
            citizenDepartureBuilding(expanded, start, stroll = true) shouldBe null
            citizenDepartureBuilding(expanded, start) shouldBe null
            citizenDepartureBuilding(h.city, door.location(h.world), stroll = true) shouldBe null
            h.navigationNow = 2_000
            val routes = h.owner.javaClass.getDeclaredField("routes").run {
                isAccessible = true
                get(h.owner) as CivsCitizenRoutes
            }
            routes.startWander(actor, h.city, hall, false, 2_000L, false)
            val walk = requireNotNull(actor.route?.wanderWalk)
            walk.allowedBuildings shouldBe setOf(hall.id)
            walk.permitsStep(door.point(), door.point().copy(z = -.5), .3) shouldBe false
            for (tick in 1..220) {
                val before = actor.npc.location
                h.navigate()
                val at = actor.npc.location
                (at.distance(before) < .3) shouldBe true
                citizenPacketBodyClear(h.world, at.point(), false) shouldBe true
                if (at.z >= .3) break
            }
            withClue(actor.npc.location) { (actor.npc.location.z >= .3) shouldBe true }
            h.pendingNavigationWorkers shouldBe 0
            h.deliveries shouldBe 0
            h.steps shouldBe emptyList()
        }
    }

    for (directed in listOf(false, true)) test("a deferred extension stops an in-flight " +
        if (directed) "exit to the door" else "local stroll") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            for (x in -1..1) for (z in -2..1) h.world.loadChunk(x, z)
            val door = CivPosition(0, 64, 0)
            val hall = h.city.buildings.single().copy(entrance = door, anchor = door.copy(y = 63), control = CivPosition(1, 64, -1),
                bounds = CivBox(CivPosition(-12, 61, -21), CivPosition(12, 82, -1)))
            val planned = hall.copy(level = 2, phase = BuildingPhase.CONSTRUCTING)
            val order = CivConstruction(UUID(0, 76), hall.id, 2, 100, 8, ConstructionPhase.READY_TO_PLACE,
                Stock(), plannedBuilding = planned, batches = CivConstructionBatches(100, 16),
                materials = mapOf("STONE" to 12L), payment = CivConstructionPayment())
            h.city = h.city.copy(autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL),
                buildings = listOf(hall), construction = order)
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 6.5, 64.0, 2.5))
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, .5, 64.0, -2.5))
            h.navigationNow = 2_000
            val routes = h.owner.javaClass.getDeclaredField("routes").run {
                isAccessible = true
                get(h.owner) as CivsCitizenRoutes
            }
            routes.startWander(actor, h.city, hall, false, 2_000L, false)
            val walk = requireNotNull(actor.route?.wanderWalk)
            if (directed) {
                routes.cancelRoute(actor)
                actor.wander.exitWalk = walk
                routes.startRoute(actor, h.world, door, 2_000, idleAnchor = door) shouldBe true
            }
            val leaving = requireNotNull(actor.route)
            h.city = CivsConstructionRules.defer(h.city, order)
            h.navigate()
            (actor.route === leaving) shouldBe true
            val before = actor.npc.location
            val changed = planned.copy(bounds = planned.bounds.copy(max = planned.bounds.max.copy(z = 0)))
            h.city = h.city.copy(deferredConstruction = listOf(order.copy(plannedBuilding = changed)))
            h.navigate()
            actor.route shouldBe null
            actor.npc.location.point() shouldBe before.point()
            if (directed) {
                actor.wander.exitWalk = walk
                routes.startRoute(actor, h.world, door, 2_100, idleAnchor = door) shouldBe false
            }
        }
    }

    test("a miner outside the post may clear a trailing heel but may not turn back into the plot") {
        residentRuntime { h ->
            val door = CivPosition(14, 64, 10)
            val quarry = h.city.buildings.single().copy(id = UUID(0, 509), type = BuildingType.QUARRY,
                anchor = door, entrance = door, bounds = CivBox(CivPosition(12, 61, 6), CivPosition(16, 71, 9)))
            val city = h.city.copy(buildings = h.city.buildings + quarry)
            val walk = CitizenWanderWalk(quarry, true, CivRouteTerritory(city), h.actor().plan.token, 1_000L, 4,
                null, door, CivsPaths.RetainedRoads.EMPTY)
            val start = CitizenPoint(14.5, 64.0, 10.14)
            val out = door.point()
            walk.permitsStep(start, out, .3) shouldBe true
            walk.permitsStep(start, start.copy(z = 10.12), .3) shouldBe false
            walk.permitsStep(start, start.copy(x = 14.6), .3) shouldBe false
            walk.permitsStep(out, start, .3) shouldBe false
            walk.permitsStep(out, start.copy(z = 9.5), .3) shouldBe false
        }
    }

    // Three packet locations observed at the south door of Auto1. The public path is 1/16
    // below the upper tread of the first descending stair. The northern plot ends at z=9646.
    for (z in listOf(9647.14, 9647.16, 9647.19)) test("Auto1 clears the hall before lifting onto the street at $z") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.background = true
            val center = CivPosition(12258, 69, 9646)
            val hall = h.city.buildings.single().copy(anchor = center, entrance = CivPosition(12257, 69, 9647),
                control = CivPosition(12262, 69, 9636), bounds = CivBox(CivPosition(12240, 66, 9618), CivPosition(12269, 94, 9646)))
            h.city = h.city.copy(center = center, buildings = listOf(hall), radius = 150)
            for (cx in 765..767) for (cz in 601..604) h.world.loadChunk(cx, cz)
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 12260.37, 69.0, 9645.69))
            val steps = Bukkit.createBlockData("minecraft:spruce_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]")
            for (x in 12257..12259) {
                for (row in 9645..9647) h.world.getBlockAt(x, 68, row).type = Material.DIRT_PATH
                h.world.getBlockAt(x, 68, 9648).blockData = steps
                h.world.getBlockAt(x, 67, 9649).blockData = steps
                for (row in 9650..9661) h.world.getBlockAt(x, 66, row).type = Material.DIRT_PATH
            }
            val street = (9647..9660).map { row -> CivPosition(12257, when (row) {
                9647, 9648 -> 69
                9649 -> 68
                else -> 67
            }, row) }
            val roads = CivsPaths.RetainedRoads.from(h.city, CivAutonomousAccess(routes = mapOf(hall.id to street)))
            val frame = CivSettlementWorkFrame(h.city, CivResidentReadFrame(), CivSettlementSupplyRead.EMPTY, roads, CivRouteTerritory(h.city))
            h.owner.settlementFrames = { frame }
            val actor = h.actor()
            val start = Location(h.world, 12257.5, 68.9375, z, 0f, 0f)
            actor.npc.teleport(start)
            h.navigationNow = 2_000
            val routes = h.owner.javaClass.getDeclaredField("routes").run {
                isAccessible = true
                get(h.owner) as CivsCitizenRoutes
            }
            val before = h.world.chunkSnapshotCaptures
            routes.startWander(actor, h.city, hall, false, 2_000L, false)
            val walk = requireNotNull(actor.route?.wanderWalk)
            walk.allowedBuildings shouldBe emptySet()
            walk.permitsStep(start.point(), start.point().copy(z = z - .05), .3) shouldBe false
            for (tick in 1..60) {
                val motion = requireNotNull(actor.route).motion
                val at = actor.npc.location
                h.navigate()
                val next = actor.npc.location
                withClue("tick=$tick from=${at.point()} to=${next.point()}") {
                    motion.failure shouldBe null
                    (next.z >= at.z && next.z - at.z <= .119) shouldBe true
                    if (next.y > start.y) (next.z >= 9647.30) shouldBe true
                    citizenPacketBodyClear(h.world, next.point(), false) shouldBe true
                }
                if (next.z >= 9650.5) break
            }
            (actor.npc.location.z >= 9650.5) shouldBe true
            h.world.chunkSnapshotCaptures shouldBe before
            h.pendingNavigationWorkers shouldBe 0
            h.steps shouldBe emptyList()
        }
    }

    test("the Auto3 crusher clears the tavern threshold after the food errand ends") {
        residentRuntime(workerId = UUID.fromString("75b6e318-70e7-49e4-9a69-c45244a3e6f3")) { h ->
            val start = CitizenPoint(12951.28603643758, 78.0, 9323.5)
            val street = CitizenPoint(12952.5, 77.9375, 9323.5)
            val eastDoor = CivPosition(12951, 78, 9323)
            val hall = h.city.buildings.single().copy(bounds = CivBox(CivPosition(12958, 77, 9307), CivPosition(12988, 102, 9341)))
            val tavern = hall.copy(id = UUID(0, 61), type = BuildingType.TAVERN, anchor = eastDoor, entrance = eastDoor,
                bounds = CivBox(CivPosition(12935, 72, 9312), CivPosition(12950, 90, 9333)), control = CivPosition(12940, 78, 9326))
            h.city = h.city.copy(center = CivPosition(12963, 79, 9341), buildings = listOf(hall, tavern))
            h.world.loadChunk(809, 582)
            for (x in 12950..12952) for (z in 9322..9324)
                h.world.getBlockAt(x, 77, z).type = if (x == 12950) Material.GRAVEL else Material.DIRT_PATH
            val from = Location(h.world, start.x, start.y, start.z, -90f, 0f)
            val walk = CitizenWanderWalk(hall, false, CivRouteTerritory(h.city), CitizenToken(hall.id, 0, 0, null),
                0, 4, citizenDepartureBuilding(h.city, from), eastDoor, CivsPaths.RetainedRoads.EMPTY)
            walk.allowedBuildings shouldBe emptySet()
            val path = citizenWanderPath(h.world, start, walk, h.city.buildings, CitizenWander(h.workerId), from.yaw, .3) { true }
            path.firstOrNull() shouldBe street
            val route = CitizenPacketRoute(h.world, from, Location(h.world, street.x, street.y, street.z),
                walk::permits, { a, b -> walk.permitsStep(a, b, .3) }, { 1.0 })
            route.readyWanderPath(listOf(street)) { a, b -> walk.permitsStep(a, b, .3) && citizenPacketStepClear(h.world, a, b, false) }
            var at = from
            repeat(32) {
                val next = route.move(at, .55) { true } ?: return@repeat
                (next.x >= at.x && next.x - at.x <= .119) shouldBe true
                citizenPacketBodyClear(h.world, next.point(), false) shouldBe true
                at = next
            }
            at.point() shouldBe street
            for (inward in listOf(start.copy(x = start.x - .05), start.copy(x = start.x - .05, z = start.z + .1),
                    start.copy(x = 12950.5), start.copy(z = start.z + .1)))
                walk.permitsStep(start, inward, .3) shouldBe false
            walk.permitsStep(street, start, .3) shouldBe false
            val neighbourCell = CivPosition(12952, 77, 9323)
            val neighbour = tavern.copy(id = UUID(0, 62), bounds = CivBox(neighbourCell, neighbourCell.copy(y = 85)))
            walk.territory = CivRouteTerritory(h.city.copy(buildings = h.city.buildings + neighbour))
            walk.permitsStep(start, street, .3) shouldBe false
        }
    }

    test("a farmer at the edge of a hay bale steps down onto the path before wandering") {
        residentRuntime(workerId = UUID.fromString("1ab10d1f-0176-4dab-aa06-f2c040403f96")) { h ->
            val farm = h.assignFarm()
            h.world.loadChunk(1, 0)
            // Auto4 after a full-barrel return. The toe overlaps hay, 17/16 above the adjacent dirt path.
            val hay = h.world.getBlockAt(20, 64, 1)
            hay.type = Material.HAY_BLOCK
            h.world.getBlockAt(21, 63, 1).type = Material.DIRT_PATH
            val start = CitizenPoint(21.156, 65.0, 1.5)
            val landing = CitizenPoint(21.5, 63.9375, 1.5)
            val walk = CitizenWanderWalk(farm, false, CivRouteTerritory(h.city), CitizenToken(farm.id, 0, 0, null),
                0, 4, farm, CivPosition(21, 65, 1), CivsPaths.RetainedRoads.EMPTY)
            fun choose() = citizenWanderPath(h.world, start, walk, h.city.buildings, CitizenWander(h.workerId), 0f, .3) { true }
            val path = choose()
            path.take(1) shouldBe listOf(landing)
            (path.size > 1) shouldBe true

            val from = Location(h.world, start.x, start.y, start.z)
            val route = CitizenPacketRoute(h.world, from, Location(h.world, landing.x, landing.y, landing.z),
                walk::permits, { a, b -> walk.permitsStep(a, b, .3) }, { 1.0 })
            route.readyWanderStep()
            var actual = from
            var movements = 0
            repeat(40) {
                route.move(actual, .55) { true }?.let { next ->
                    citizenPacketBodyClear(h.world, next.point(), false) shouldBe true
                    if (actual.point() != next.point()) movements++
                    actual = next
                }
            }
            route.finished shouldBe true
            actual.point() shouldBe landing
            (movements > 1) shouldBe true

            h.world.getBlockAt(21, 65, 1).type = Material.STONE
            choose() shouldBe emptyList()
            h.world.getBlockAt(21, 65, 1).type = Material.AIR
            hay.type = Material.AIR
            choose() shouldBe emptyList()
        }
    }

    test("an unassigned resident can move away from the entrance of her own Auto3 house") {
        residentRuntime(workerId = UUID.fromString("eb3bb491-61ac-46de-8992-94dd5e7486e3")) { h ->
            val hall = h.city.buildings.single()
            val entrance = CivPosition(27, 64, 13)
            val home = hall.copy(id = UUID(0, 41), type = BuildingType.HOUSE, anchor = entrance, entrance = entrance,
                bounds = CivBox(CivPosition(11, 62, 6), CivPosition(26, 75, 19)), control = null)
            h.city = h.city.copy(buildings = listOf(hall, home), workers = h.city.workers.map { it.copy(homeId = home.id) })
            for (x in 0..2) for (z in -1..1) h.world.loadChunk(x, z)
            // The east and south edges are obstructed. North and west are both beyond eight blocks from the door.
            for ((x, z) in listOf(21 to 10, 20 to 11)) for (y in 64..66) h.world.getBlockAt(x, y, z).type = Material.STONE
            val actor = h.actor()
            val origin = Location(h.world, 20.5, 64.0, 10.5)
            actor.npc.teleport(origin)
            val before = h.world.chunkSnapshotCaptures
            h.navigationNow = 2_000
            h.owner.pulse(2_000)
            val walked = mutableSetOf<Pair<Int, Int>>()
            for (tick in 1..120) {
                h.navigate()
                if (tick % 10 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                val at = actor.npc.location
                walked += at.blockX to at.blockZ
                if (origin.distance(at) > 2) break
            }
            withClue("walked=$walked") {
                walked.any { (x, z) -> x < 20 || z < 10 } shouldBe true
                (actor.npc.location.distance(origin) > 2) shouldBe true
                h.world.chunkSnapshotCaptures shouldBe before
                h.pendingNavigationWorkers shouldBe 0
            }
        }
    }

    for (scenario in listOf("open door", "reopened door", "new work order")) {
        test("the waiting Auto3 crusher follows the physical house exit with $scenario") {
            residentRuntime(workerId = UUID.fromString("75b6e318-70e7-49e4-9a69-c45244a3e6f3")) { h ->
                // Ground-floor clearances from Auto3, translated by (-12900, -3, -9300).
                // The open east door faces a hedge. The north door leads around it to the street.
                val rooms = listOf(
                    "................", "...#######......", "...#...###......", ".....#.#........",
                    "...#.....#......", "...###.###HHH#..", "...#..~~##..#H==", "..##.~~~~....H==",
                    "..##.~.~~##..H==", "..##.~~~###..H..", "...###~#####.H..", "...#######HHH#..",
                    ".....###........", "................",
                )
                val hall = h.city.buildings.single()
                val door = CivPosition(31, 64, 13)
                val house = hall.copy(id = UUID.fromString("74450ebc-4a79-3a6d-b8e0-c92cd31067be"),
                    type = BuildingType.HOUSE, level = 3, anchor = door, entrance = door,
                    bounds = CivBox(CivPosition(15, 61, 6), CivPosition(30, 78, 19)), control = CivPosition(23, 64, 12))
                val job = CivPosition(40, 64, 26)
                val crusher = hall.copy(id = UUID(0, 62), type = BuildingType.CRUSHER, production = "COBBLESTONE", anchor = job, entrance = job,
                    bounds = CivBox(job, job), control = job)
                h.city = h.city.copy(buildings = listOf(hall, house, crusher), autonomy = CivAutonomy(),
                    inventory = CivInventory(CivStorageMode.PHYSICAL),
                    workers = h.city.workers.map { it.copy(homeId = house.id, assignment = crusher.id) })
                for (cx in -1..3) for (cz in -1..2) h.world.loadChunk(cx, cz)
                for ((dz, row) in rooms.withIndex()) for ((dx, cell) in row.withIndex()) {
                    val x = 15 + dx
                    val z = 6 + dz
                    when (cell) {
                        '#' -> for (y in 64..66) h.world.getBlockAt(x, y, z).type = Material.BIRCH_PLANKS
                        'H' -> h.world.getBlockAt(x, 64, z).type = Material.BIRCH_LEAVES
                        '~' -> h.world.getBlockAt(x, 64, z).type = Material.LIME_CARPET
                        '=' -> h.world.getBlockAt(x, 63, z).type = Material.DIRT_PATH
                    }
                }
                for (x in 31..40) for (z in 12..14) h.world.getBlockAt(x, 63, z).type = Material.DIRT_PATH
                val closed = scenario == "reopened door"
                if (closed) for (y in 64..66) h.world.getBlockAt(21, y, 11).type = Material.BIRCH_PLANKS
                h.owner.productionOrder = { _, _ -> null }
                val actor = h.actor()
                val start = Location(h.world, 22.5, 64.0625, 13.5)
                actor.npc.teleport(start)
                h.navigationNow = 3_000
                h.owner.pulse(3_000)
                actor.plan.idleReason shouldBe "waiting-orders"
                var previous = start
                val visited = mutableSetOf<Pair<Int, Int>>()
                val admissions = mutableSetOf<CitizenPacketRoute>()
                var reopened = false
                var workReady = false
                for (tick in 1..1_600) {
                    h.navigate()
                    if (tick % 20 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                    val at = actor.npc.location
                    withClue("stride from $previous to $at") { (previous.distance(at) < .3) shouldBe true }
                    val egress = actor.route?.takeIf { it.wanderWalk == null && it.idleAnchor == door }
                    if (egress != null) {
                        admissions += egress.motion
                        if (scenario == "new work order" && !workReady) {
                            val output = requireNotNull(CivsProduction.material(crusher))
                            h.owner.productionOrder = { _, _ -> CivProductionOrder(crusher.id, output, output, 0, 1, 1) }
                            workReady = true
                        }
                    } else if (admissions.isNotEmpty() && closed && !reopened) {
                        val doorway = (64..66).map { CivPosition(21, it, 11) }
                        doorway.forEach { h.world.getBlockAt(it.x, it.y, it.z).type = Material.AIR }
                        h.owner.terrainChanged(h.world.uid, doorway)
                        reopened = true
                    }
                    previous = at
                    visited += at.blockX to at.blockZ
                    if (workReady && actor.plan.idleReason != "waiting-orders" && egress == null ||
                        at.blockX >= 33 && at.blockZ in 12..14) break
                }
                withClue("visits=$visited ${h.navigationState()}") {
                    admissions.size shouldBe if (closed) 2 else 1
                    reopened shouldBe closed
                    if (workReady) {
                        (actor.plan.idleReason == "waiting-orders") shouldBe false
                        (21 to 11 in visited) shouldBe false
                        (actor.route?.idleAnchor == door) shouldBe false
                    } else {
                        (21 to 11 in visited) shouldBe true
                        (31 to 13 in visited) shouldBe true
                        visited.any { (x, z) -> x >= 33 && z in 12..14 } shouldBe true
                        actor.plan.idleReason shouldBe "waiting-orders"
                    }
                    visited.none { (x, z) -> x == 28 && z in 12..16 } shouldBe true
                    h.deliveries shouldBe 0
                }
            }
        }
    }

    for (blocked in listOf(false, true)) {
        val scenario = if (blocked) "can walk locally while a private neighbour seals the detour"
            else "walks away from the exit first and resumes on the public road"
        test("an idle resident inside the Auto3 house $scenario") {
            residentRuntime(workerId = UUID(0, 42)) { h ->
                // The measured 24-edge floor route relative to the Auto3 forester's feet.
                // Its west turn around the interior hedge is sqrt(109) blocks from the entrance.
                val floor = buildSet {
                    for (x in 14..20) add(x to 10)
                    for (z in 7..10) add(14 to z)
                    for (x in 14..16) add(x to 7)
                    for (x in 16..23) add(x to 6)
                    add(23 to 7)
                    for (z in 7..10) add(24 to z)
                    for (x in 24..30) add(x to 10)
                }
                val hall = h.city.buildings.single()
                val door = CivPosition(24, 64, 10)
                val house = hall.copy(id = UUID(0, 43), type = BuildingType.HOUSE, anchor = CivPosition(15, 64, 10),
                    bounds = CivBox(CivPosition(8, 62, 3), CivPosition(23, 70, 16)), entrance = door,
                    control = CivPosition(16, 64, 9))
                val job = CivPosition(39, 64, 20)
                val forester = hall.copy(id = UUID(0, 44), type = BuildingType.FORESTER, anchor = job, entrance = job,
                    control = job, bounds = CivBox(job, job))
                val privateCell = CivPosition(14, 64, 8)
                val neighbour = house.copy(id = UUID(0, 45), bounds = CivBox(privateCell, privateCell.copy(y = 68)),
                    entrance = privateCell, anchor = privateCell, control = null)
                h.city = h.city.copy(buildings = listOfNotNull(hall, house, forester, neighbour.takeIf { blocked }),
                    workers = h.city.workers.map { it.copy(assignment = forester.id) })
                for (x in -1..3) for (z in -1..2) h.world.loadChunk(x, z)
                for (x in 7..31) for (z in 2..17) if (x to z !in floor)
                    for (y in 64..66) h.world.getBlockAt(x, y, z).type = Material.STONE
                for (x in 25..30) h.world.getBlockAt(x, 63, 10).type = Material.DIRT_PATH

                val actor = h.actor()
                val origin = Location(h.world, 20.5, 64.0, 10.5)
                actor.npc.teleport(origin)
                h.idleReason = "waiting-orders"
                h.navigationNow = 3_000
                h.owner.pulse(3_000)
                h.navigationNow = 3_500
                h.owner.pulse(3_500)
                actor.plan.idleReason shouldBe "waiting-orders"
                val exit = requireNotNull(actor.route)
                exit.motion.preparationPhase shouldBe "local"
                exit.allowedBuildings shouldBe setOf(house.id)

                val visited = mutableSetOf<Pair<Int, Int>>()
                for (tick in 1..1_000) {
                    if (tick % 10 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                    h.navigate()
                    val at = actor.npc.location
                    visited += at.blockX to at.blockZ
                    if ((25 to 10) in visited) break
                }
                withClue("visited=$visited ${h.navigationState()}") {
                    visited.all { it in floor } shouldBe true
                    if (blocked) {
                        (19 to 10 in visited) shouldBe true
                        (14 to 8 in visited) shouldBe false
                        (25 to 10 in visited) shouldBe false
                    } else {
                        visited.containsAll(listOf(19 to 10, 14 to 7, 25 to 10)) shouldBe true
                    }
                    h.pendingNavigationWorkers shouldBe 0
                    h.deliveries shouldBe 0
                }
            }
        }
    }
})
