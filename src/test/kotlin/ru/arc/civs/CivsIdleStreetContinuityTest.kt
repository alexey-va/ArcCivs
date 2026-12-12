package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID
import java.util.concurrent.CompletableFuture

class CivsIdleStreetContinuityTest : FunSpec({
    test("a safely woken Auto3 crusher can take its first ordinary leisure admission at dawn") {
        residentRuntime(workerId = UUID.fromString("75b6e318-70e7-49e4-9a69-c45244a3e6f3")) { h ->
            val hall = h.city.buildings.single()
            val post = CivPosition(12, 64, 3)
            val crusher = hall.copy(id = UUID(0, 64), type = BuildingType.CRUSHER, anchor = post, entrance = post,
                control = post, bounds = CivBox(post, CivPosition(15, 69, 6)))
            h.city = h.city.copy(autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL),
                buildings = listOf(hall, crusher), workers = h.city.workers.map {
                    it.copy(homeId = hall.id, assignment = crusher.id, completedCycles = 2_189)
                })
            h.owner.productionOrder = { _, _ -> null }
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, 1.5, 64.0, .5))
            h.world.time = 13_000
            h.owner.pulse(2_000)
            actor.sleeping shouldBe true
            actor.route shouldBe null
            h.world.time = 23_001
            h.navigationNow = 500_000
            h.owner.pulse(500_000)
            actor.sleeping shouldBe false
            actor.plan.idleReason shouldBe "waiting-orders"
            (actor.route?.wanderWalk != null) shouldBe true
            val before = actor.npc.location
            h.navigate()
            val after = actor.npc.location
            (after.point() != before.point() || after.yaw != before.yaw) shouldBe true
            h.deliveries shouldBe 0
        }
    }

    test("a crowded dawn uses free short searches after moving residents have had their turn") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.background = true
            val hall = h.city.buildings.single().copy(bounds = CivBox(CivPosition(-4, 64, -4), CivPosition(30, 66, 22)))
            val post = CivPosition(31, 64, 0)
            val crusher = hall.copy(id = UUID(0, 64), type = BuildingType.CRUSHER, anchor = post, entrance = post,
                control = post, bounds = CivBox(post, CivPosition(36, 68, 6)))
            val workers = List(48) { i -> h.city.workers.single().copy(id = UUID(0, 42L + i),
                homeId = hall.id, assignment = crusher.id, completedCycles = 2_189) }
            h.city = h.city.copy(autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL),
                buildings = listOf(hall, crusher), workers = workers)
            h.owner.productionOrder = { _, _ -> null }
            for (cx in -2..4) for (cz in -2..3) h.world.loadChunk(cx, cz)
            h.world.time = 13_000
            for ((i, worker) in workers.withIndex()) {
                val bed = Location(h.world, 1.5 + (i % 8) * 4, 64.0, 1.5 + (i / 8) * 4)
                if (i == 0) h.actor().npc.teleport(bed) else h.owner.requestAdmissionAt(h.city.id, worker.id, bed)
            }
            for (round in 1..40) {
                h.owner.pulse(2_000L + round * 1_000L)
                if (h.owner.activeCount() == workers.size && workers.all { h.actor(it.id).sleeping }) break
                h.clearRecordedCalls()
            }
            val actors = workers.map { h.actor(it.id) }
            actors.all { it.sleeping } shouldBe true
            h.navigationNow = 500_000L
            h.world.time = 23_001
            val wake = mutableMapOf<UUID, Int>()
            val started = mutableMapOf<UUID, Int>()
            val moving = mutableSetOf<UUID>()
            for (tick in 1..260) {
                val watching = actors.filter { it.workerId in started && it.workerId !in moving }
                    .associateWith { it.npc.location }
                h.navigate()
                val now = requireNotNull(h.navigationNow)
                if (tick % 5 == 0) h.owner.pulseFieldWork(now) else h.owner.pulseResidentGroup(now)
                if (tick % 20 == 0) h.owner.pulse(now)
                for (actor in actors) {
                    if (!actor.sleeping) wake.putIfAbsent(actor.workerId, tick)
                    if (actor.route?.wanderWalk != null) started.putIfAbsent(actor.workerId, tick)
                }
                for ((actor, before) in watching) {
                    val feet = actor.npc.location
                    if (before.x != feet.x || before.z != feet.z || before.yaw != feet.yaw) moving += actor.workerId
                }
                h.clearRecordedCalls()
                if (moving.size == actors.size) break
            }
            moving.size shouldBe workers.size
            started.size shouldBe workers.size
            val waits = started.map { (id, tick) -> tick - wake.getValue(id) }.sorted()
            // Three ordinary 20-tick passes suffice even for the last resident in this cohort.
            withClue("ordinary ticks from standing to first path $waits") { (waits.last() <= 60) shouldBe true }
        }
    }

    for (claimNextStep in listOf(false, true)) {
        test(if (claimNextStep) "a newly reserved plot prevents a previously admitted stride on the Auto3 sidewalk"
            else "finishing the distant Auto3 bakery keeps the crusher moving on its current sidewalk") {
            residentRuntime(workerId = UUID.fromString("75b6e318-70e7-49e4-9a69-c45244a3e6f3")) { h ->
                h.background = true
                h.world.time = 8_127
                val center = CivPosition(12963, 79, 9341)
                val hall = h.city.buildings.single().copy(anchor = center, control = center, entrance = center,
                    bounds = CivBox(CivPosition(12958, 77, 9307), CivPosition(12988, 102, 9341)))
                val crusher = hall.copy(id = UUID.fromString("88518469-a0e7-30fd-9652-c618ec735841"),
                    type = BuildingType.CRUSHER, level = 3, anchor = CivPosition(12921, 62, 9346),
                    control = CivPosition(12916, 63, 9339), entrance = CivPosition(12921, 63, 9346),
                    bounds = CivBox(CivPosition(12912, 60, 9329), CivPosition(12927, 75, 9345)))
                val bakery = hall.copy(id = UUID.fromString("582a0937-1c0f-3cf1-8caa-d6c18c47cd88"),
                    type = BuildingType.BAKERY, anchor = CivPosition(12913, 71, 9298), control = CivPosition(12911, 72, 9294),
                    entrance = CivPosition(12913, 72, 9298), bounds = CivBox(CivPosition(12907, 70, 9284), CivPosition(12919, 81, 9297)))
                val finishing = CivConstruction(UUID.fromString("aae370f7-6cd0-4131-aca3-91645ebaa4ae"), bakery.id,
                    1, 499, 498, ConstructionPhase.PLACING, Stock(), plannedBuilding = bakery)
                h.city = h.city.copy(center = center, autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL),
                    buildings = listOf(hall, crusher, bakery.copy(phase = BuildingPhase.SITE)), construction = finishing,
                    workers = h.city.workers.map { it.copy(assignment = crusher.id, completedCycles = 2189, nextDeliveryAt = 1) })
                h.owner.productionOrder = { _, _ -> null }
                for (cx in 806..812) for (cz in 580..585) h.world.loadChunk(cx, cz)
                for (x in 12928..12929) for (z in 9335..9348) h.world.getBlockAt(x, 67, z).type = Material.DIRT_PATH
                val actor = h.actor()
                val start = Location(h.world, 12929.5, 67.9375, 9343.36181640625, -180f, 0f)
                h.paper.server.onlinePlayers.single().teleport(start.clone().add(8.0, 0.0, 0.0))
                actor.npc.teleport(start)
                h.owner.pulse(2_000)
                h.navigationNow = 5_000
                h.owner.pulse(5_000)
                actor.plan.idleReason shouldBe "waiting-orders"
                val route = requireNotNull(actor.route)
                val walk = requireNotNull(route.wanderWalk)
                val next = requireNotNull(route.motion.destination)
                val claim = CivPosition(next.blockX, 67, next.blockZ)
                val newSite = bakery.copy(id = UUID(0, 76), anchor = claim, control = null, entrance = claim,
                    bounds = CivBox(claim, claim.copy(y = 72)))
                h.city = h.city.copy(buildings = listOf(hall, crusher, bakery),
                    construction = if (claimNextStep) finishing.copy(buildingId = newSite.id, plannedBuilding = newSite) else null)
                repeat(28) {
                    val before = actor.npc.location
                    h.navigate()
                    val feet = actor.npc.location
                    actor.route?.wanderWalk shouldBe walk
                    if (claimNextStep) {
                        citizenStandingBounds(feet, actor.npc.scale).overlaps(org.bukkit.util.BoundingBox(
                            claim.x.toDouble(), 67.0, claim.z.toDouble(), claim.x + 1.0, 73.0, claim.z + 1.0)) shouldBe false
                    } else (feet.distance(before) in .000001.. .118251) shouldBe true
                }
                (actor.npc.location.distance(start) > .3) shouldBe true
                h.deliveries shouldBe 0
            }
        }
    }

    test("the Auto3 crusher keeps walking around its warehouse junction when the next group planning credit is busy") {
        val worker = UUID.fromString("75b6e318-70e7-49e4-9a69-c45244a3e6f3")
        residentRuntime(workerId = worker) { h ->
            h.background = true
            h.world.time = 6_000
            val core = CivPosition(12963, 79, 9341)
            val hall = h.city.buildings.single().copy(anchor = core, control = core, entrance = core,
                bounds = CivBox(CivPosition(12958, 77, 9307), CivPosition(12988, 102, 9341)))
            val crusher = hall.copy(id = UUID.fromString("88518469-a0e7-30fd-9652-c618ec735841"),
                type = BuildingType.CRUSHER, level = 3, anchor = CivPosition(12921, 62, 9346), control = CivPosition(12916, 63, 9339), entrance = CivPosition(12921, 63, 9346),
                bounds = CivBox(CivPosition(12912, 60, 9329), CivPosition(12927, 75, 9345)))
            val warehouse = hall.copy(id = UUID.fromString("3829a5af-6d27-3edc-b3d4-07c6e3e35862"),
                type = BuildingType.WAREHOUSE, anchor = CivPosition(12921, 67, 9354), control = CivPosition(12921, 68, 9366), entrance = CivPosition(12921, 68, 9354),
                bounds = CivBox(CivPosition(12911, 66, 9355), CivPosition(12931, 80, 9376)))
            val neighbour = UUID(0, 57)
            val roster = listOf(h.city.workers.single().copy(assignment = crusher.id, completedCycles = 2189),
                CivWorker(neighbour, "Neighbour", null))
            h.city = h.city.copy(center = core, buildings = listOf(hall, crusher, warehouse),
                workers = roster, autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL))
            h.owner.productionOrder = { _, _ -> null }
            for (cx in 806..812) for (cz in 581..586) h.world.loadChunk(cx, cz)
            val start = Location(h.world, 12910.5, 67.9375, 9359.5, 180f, 0f)
            h.paper.server.onlinePlayers.single().teleport(start.clone().add(8.0, 0.0, 0.0))
            // Saved public pavement beside the Auto3 crusher and warehouse on 2026-12-05.
            // Digits give path block heights above Y64. The crop ends at the recorded columns.
            val lanes = listOf(
                "....................33.",
                "...................333.",
                "...................333.",
                "............0......333.",
                ".............11.3333335",
                "..............333333355",
                "..........2..333335555.",
                "..........22.333555555.",
                ".333333333..333..555555",
                ".33333333333333..555555",
                ".33..........3.........",
                ".33.........333........",
                ".33....................",
                ".33....................",
                ".33....................",
                ".33....................",
                ".33....................",
                ".33....................",
                ".33....................",
            )
            for ((z, row) in lanes.withIndex()) for ((x, grade) in row.withIndex()) if (grade.isDigit())
                h.world.getBlockAt(12908 + x, 64 + grade.digitToInt(), 9345 + z).type = Material.DIRT_PATH
            h.owner.requestAdmissionAt(h.city.id, neighbour, Location(h.world, 12913.5, 67.9375, 9353.5))
            h.actor().npc.teleport(start)
            h.owner.pulse(2_000)
            val actor = h.actor()
            h.actor(neighbour).npc.teleport(Location(h.world, 12913.5, 67.9375, 9353.5))
            h.navigationNow = 5_000
            h.owner.pulse(5_000)
            actor.plan.idleReason shouldBe "waiting-orders"
            val walk = requireNotNull(actor.route?.wanderWalk)
            val visited = mutableSetOf<Pair<Int, Int>>()
            var moving = false
            // The navigation owner keeps its ordinary ticks while the group planner serves other residents.
            repeat(180) { tick ->
                val before = actor.npc.location
                // A late owner frame still advances a resident that was making progress.
                h.navigate(if (tick == 90) requireNotNull(actor.route).timeoutMillis + 1 else 50)
                val after = actor.npc.location
                val stride = before.distance(after)
                if (stride > .000001) moving = true
                visited += after.blockX to after.blockZ
                withClue("tick=$tick at=${after.point()} legs=${walk.legs} endpoint=${walk.legLimit}") {
                    actor.route?.wanderWalk shouldBe walk
                    if (moving) (stride in .000001.. .118251) shouldBe true
                    (kotlin.math.abs(citizenAngleChange(before.yaw, after.yaw)) <= CITIZEN_TURN_PER_TICK) shouldBe true
                    warehouse.bounds.contains(after.blockX, after.blockY, after.blockZ) shouldBe false
                    (after.distance(h.actor(neighbour).npc.location) >= .60) shouldBe true
                }
            }
            withClue("visited=$visited") {
                moving shouldBe true
                (visited.any { (x, z) -> x >= 12914 && z == 9354 }) shouldBe true
            }

            // Now enclose its actual feet. An unavailable exit may stop the resident.
            repeat(16) {
                val at = actor.npc.location
                if (at.x - at.blockX !in .33.. .67 || at.z - at.blockZ !in .33.. .67) h.navigate()
            }
            val trapped = actor.npc.location
            for (dx in -1..1) for (dz in -1..1) if (dx != 0 || dz != 0)
                for (dy in 1..3) h.world.getBlockAt(trapped.blockX + dx, trapped.blockY + dy, trapped.blockZ + dz).type = Material.STONE
            repeat(30) { h.navigate() }
            actor.route shouldBe null
            actor.npc.location.blockX shouldBe trapped.blockX
            actor.npc.location.blockZ shouldBe trapped.blockZ
            h.deliveries shouldBe 0
            h.pendingNavigationWorkers shouldBe 0
        }
    }

    test("a new cargo offer ends an open walk and leaves the producer available for pickup") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            for (x in -2..2) for (z in -2..2) h.world.loadChunk(x, z)
            val crusher = h.city.buildings.single().copy(id = UUID(0, 64), type = BuildingType.CRUSHER, schematicId = "crusher1",
                anchor = CivPosition(13, 64, 1), control = CivPosition(13, 64, 1),
                bounds = CivBox(CivPosition(12, 63, 1), CivPosition(14, 67, 4)), entrance = CivPosition(13, 64, 0))
            val warehouse = crusher.copy(id = UUID(0, 65), type = BuildingType.WAREHOUSE, schematicId = "warehouse1",
                anchor = CivPosition(-13, 64, 1), control = CivPosition(-13, 64, 1), entrance = CivPosition(-13, 64, 0),
                bounds = CivBox(CivPosition(-14, 63, 1), CivPosition(-12, 67, 4)))
            for (building in listOf(crusher, warehouse)) {
                val control = requireNotNull(building.control)
                h.world.getBlockAt(control.x, control.y, control.z).type = Material.BARREL
            }
            val courier = UUID(0, 66)
            h.city = CivsRules.validate(h.city.copy(autonomy = CivAutonomy(), buildings = h.city.buildings + crusher + warehouse,
                workers = h.city.workers.map { it.copy(assignment = crusher.id, nextDeliveryAt = 1) } +
                    CivWorker(courier, "Courier", warehouse.id, nextDeliveryAt = 1)))
            CivsAutonomousLogistics.staffed(h.city) shouldBe true
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, 4.5, 64.0, .5))
            h.owner.pulse(2_000)
            h.navigationNow = 5_000
            h.owner.pulse(5_000)
            val walk = requireNotNull(actor.route?.wanderWalk)
            h.navigate()
            walk.outingLimit shouldBe Int.MAX_VALUE
            val cargo = Stock(stone = 12)
            h.city = h.city.copy(workers = h.city.workers.map { if (it.id == h.workerId) it.copy(pendingStock = cargo) else it })
            h.owner.pulse(requireNotNull(h.navigationNow))
            walk.outingLimit shouldBe walk.legLimit
            for (tick in 1..240) {
                if (actor.route == null) break
                h.navigate()
            }
            actor.route shouldBe null
            h.owner.pulse(requireNotNull(h.navigationNow) + 1)
            actor.route shouldBe null
            h.city.workers.single { it.id == h.workerId }.pendingStock shouldBe cargo
            h.pickups shouldBe 0
            val sources = h.owner.courierSupplySources(h.city.id)
            val snapshot = CivsAutonomousLogistics.snapshot(h.city, emptyMap(), { h.owner.courierPosition(h.city.id, it) }, sources) { false }
            val plan = allocateCivSupplies(snapshot.detached()).plans.getValue(courier)
            plan.cargo.sourceWorkerId shouldBe h.workerId
            plan.cargo.amount shouldBe cargo.stone
            h.courierProvider = { city, worker -> when {
                worker.id != courier || city.stock == cargo -> null
                worker.cargo == null -> plan
                else -> plan.copy(carrying = true)
            } }
            h.pickupProvider = { city, id, offered ->
                h.owner.requireCargoPickupArrival(city, id, offered)
                h.city = CivsLogistics.pickup(h.city, id, offered)
                CompletableFuture.completedFuture(h.city)
            }
            h.dropoffProvider = { city, id, offered, target ->
                h.owner.requireStorageArrival(city, id, target)
                h.city = CivsLogistics.unload(h.city, id, offered.id, requireNotNull(h.navigationNow))
                CompletableFuture.completedFuture(h.city)
            }
            val meeting = actor.npc.location.clone().add(1.0, 0.0, 0.0)
            h.owner.requestAdmissionAt(h.city.id, courier, meeting)
            h.owner.pulse(requireNotNull(h.navigationNow) + 2)
            withClue(h.owner.debug(h.city.id, courier)) { h.owner.collisionActors().any { it.uniqueId == courier } shouldBe true }
            h.actor(courier).npc.teleport(meeting)
            for (tick in 1..900) {
                h.navigate()
                val now = requireNotNull(h.navigationNow)
                if (tick % 20 == 0) h.owner.pulse(now)
                if (tick % 5 == 0) h.owner.pulseFieldWork(now)
                if (h.unloads > 0) break
            }
            h.pickups shouldBe 1
            h.unloads shouldBe 1
            h.city.stock shouldBe cargo
            h.city.workers.single { it.id == h.workerId }.pendingStock shouldBe null
            h.city.workers.single { it.id == courier }.cargo shouldBe null
        }
    }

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
                if (townIndex != 0) h.paper.addPlayer("Observer$townIndex").teleport(Location(h.world, x0 + .5, 64.0, .5))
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
