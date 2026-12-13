package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID

class CivsCitizenWanderHandoffTest : FunSpec({
    test("a rejected local stride reports preparation only while another approach is available") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.wanderCorridor(4)
            val actor = h.actor()
            val walk = h.readyLocalWalk(actor, 4.5, .5, legLimit = 3, continuous = true)
            requireNotNull(actor.route).motion.standingExitObstructed()
            h.owner.status(h.workerId) shouldBe "workers.status.route-preparing"
            h.owner.hologramSnapshots().single().status shouldBe "workers.status.route-preparing"
            walk.failedHandoffs = 2
            h.owner.status(h.workerId) shouldBe "workers.status.route-unreachable"
            h.owner.hologramSnapshots().single().status shouldBe "workers.status.route-unreachable"
            h.requireNoWanderCredit()
        }
    }

    test("an impossible visual step cannot buy a fresh handoff every tick without moving") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.wanderCorridor(4)
            val actor = h.actor()
            val walk = h.readyLocalWalk(actor, 4.5, .5, legLimit = 3, continuous = true)
            val at = actor.npc.location.point()
            // The complete edge is clear at admission, but a body blocks every short packet stride.
            h.owner.residentStepAllowed = { _, from, to -> from.distanceSquared(to) !in .000001.. .25 }
            h.navigate()
            requireNotNull(actor.route).motion.waitingForCollision shouldBe true
            repeat(3) { attempt ->
                h.navigate()
                if (attempt < 2) actor.route?.wanderWalk shouldBe walk
                actor.npc.location.point() shouldBe at
            }
            actor.route shouldBe null
            actor.wander.ready(requireNotNull(h.navigationNow) + 2_000L) shouldBe false
            actor.wander.ready(requireNotNull(h.navigationNow) + 4_001L) shouldBe true
            h.requireNoWanderCredit()
        }
    }

    for (reopens in listOf(false, true)) test(if (reopens) "a walker passes the crowd when it clears after one retreat"
        else "a blocked street cannot bounce a walker between two cells while queued steps point beyond the crowd") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.wanderCorridor(4)
            val hall = h.city.buildings.single()
            val board = hall.copy(id = UUID(0, 93), type = BuildingType.PLAN_BOARD, entrance = CivPosition(4, 64, 24),
                control = null, bounds = CivBox(CivPosition(3, 63, 25), CivPosition(5, 68, 27)))
            h.city = h.city.copy(buildings = listOf(hall, board))
            val street = (0..24).map { CivPosition(4, 64, it) }
            val roads = CivsPaths.RetainedRoads.from(h.city, CivAutonomousAccess(routes = mapOf(board.id to street)))
            val frame = CivSettlementWorkFrame(h.city, CivResidentReadFrame(), CivSettlementSupplyRead.EMPTY, roads,
                CivRouteTerritory(h.city))
            h.owner.settlementFrames = { frame }
            val actor = h.actor()
            val walk = h.readyLocalWalk(actor, 4.5, .5, legLimit = 3, continuous = true)
            walk.destination = roads.strolls.single()
            val visited = mutableListOf(0)
            val before = h.world.chunkSnapshotCaptures
            // The verified street is clear in the terrain. Only the live admission sees the body at Z=2.
            h.owner.residentStepAllowed = { _, _, to -> to.blockZ in 0..1 || reopens && visited.size >= 3 }
            for (tick in 1..230) {
                if (actor.route?.wanderWalk !== walk || visited.last() >= 3) break
                h.navigate()
                val z = actor.npc.location.blockZ
                if (visited.last() != z) visited += z
            }
            withClue("cells=$visited legs=${walk.legs} target=${actor.route?.target}") {
                if (reopens) {
                    visited shouldBe listOf(0, 1, 0, 1, 2, 3)
                    actor.route?.wanderWalk shouldBe walk
                } else {
                    visited shouldBe listOf(0, 1, 0, 1)
                    actor.route shouldBe null
                    actor.wander.ready(requireNotNull(h.navigationNow) + 2_000L) shouldBe false
                }
            }
            h.world.chunkSnapshotCaptures shouldBe before
            h.requireNoWanderCredit()
        }
    }

    test("a failed idle handoff releases the resident without sending an empty cycle to storage") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.background = true
            val actor = h.actor()
            val viewer = h.paper.server.onlinePlayers.single()
            viewer.teleport(Location(h.world, 200.5, 64.0, .5))
            actor.plan.idleReason shouldBe "unassigned"
            actor.cycle.pause("route-unreachable", 1_000, false)
            h.owner.pulse(1_001)
            actor.cycle.phase shouldBe CitizenPhase.PAUSED
            h.owner.pulse(20_000)
            h.actor() shouldBe actor
            actor.cycle.phase shouldBe CitizenPhase.IDLE
            actor.cycle.reason shouldBe null
            actor.route shouldBe null
            h.owner.status(h.workerId) shouldBe "workers.status.unassigned"
            h.requireNoWanderCredit()
        }
    }

    test("a parked resident clears an occupied destination on real contact, then parks again") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.background = true
            h.startSocialPair()
            val arriving = h.actor()
            val parked = h.actor(UUID(0, 29))
            val from = Location(h.world, 4.5, 64.0, .5)
            val post = Location(h.world, 4.5, 64.0, 1.5)
            arriving.npc.teleport(from)
            parked.npc.teleport(post)
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 200.5, 64.0, .5))
            val motion = CitizenPacketRoute(h.world, from, post, { true }, { _, _ -> true }, { 1.0 })
            motion.readyWanderPath(listOf(post.point())) { _, _ -> true }
            arriving.route = CitizenRoute(from.point(), post, CitizenChunks.between(4, 0, 4, 1),
                2_000, 30_000, emptySet(), motion, null, CivPosition(4, 64, 1))
            for (tick in 1..16) {
                h.navigate()
                if (arriving.collisionResident != null) break
            }
            arriving.collisionResident shouldBe parked.workerId
            parked.route shouldBe null
            var arrived = false
            for (tick in 1..110) {
                h.navigate()
                if (arriving.npc.location.distanceSquared(post) < .000001) arrived = true
                if (tick % 10 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
            }
            (parked.npc.location.distanceSquared(post) > 1.0) shouldBe true
            arrived shouldBe true
            parked.route shouldBe null
            h.requireNoWanderCredit()
        }
    }

    test("losing the viewer during a blocked downhill step still lets the resident land") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.background = true
            h.world.getBlockAt(4, 64, 0).type = Material.STONE
            val actor = h.actor()
            val walk = h.readyLocalWalk(actor, 4.5, .5, legLimit = 1, continuous = true, y = 65.0, endY = 64.0)
            walk.blockedAhead = true
            val motion = requireNotNull(actor.route).motion
            for (tick in 1..16) {
                h.navigate()
                if (actor.npc.location.y in 64.14..64.99) break
            }
            val at = actor.npc.location
            (at.y in 64.14..64.99) shouldBe true
            h.owner.residentStepAllowed = { _, _, _ -> false }
            h.navigate()
            motion.waitingForCollision shouldBe true
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 200.5, 64.0, .5))
            h.owner.residentStepAllowed = { _, _, _ -> true }
            repeat(16) { h.navigate() }
            actor.npc.location.y shouldBe 64.0
            actor.route shouldBe null
            h.requireNoWanderCredit()
        }
    }

    test("an unseen background resident parks a local walk and resumes leisure when watched again") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.background = true
            h.wanderCorridor(4)
            val actor = h.actor()
            val viewer = h.paper.server.onlinePlayers.single()
            val nearby = viewer.location
            h.readyLocalWalk(actor, 4.5, .5, legLimit = 5, continuous = true)
            h.navigate()
            val parked = actor.npc.location
            (parked.z > .5) shouldBe true
            viewer.teleport(Location(h.world, 200.5, 64.0, .5))
            repeat(8) {
                h.navigate(1_000)
                h.owner.pulse(requireNotNull(h.navigationNow))
                actor.route shouldBe null
                actor.npc.location.distanceSquared(parked) shouldBe 0.0
            }
            h.actor() shouldBe actor
            h.requireNoWanderCredit()
            viewer.teleport(nearby)
            repeat(5) {
                h.navigate(1_000)
                h.owner.pulse(requireNotNull(h.navigationNow))
            }
            (actor.route?.wanderWalk != null) shouldBe true
            h.requireNoWanderCredit()
        }
    }

    test("the Auto3 resident keeps moving or turning when neighbouring local routes also need fresh searches") {
        val crusher = UUID.fromString("75b6e318-70e7-49e4-9a69-c45244a3e6f3")
        residentRuntime(workerId = crusher) { h ->
            h.background = true
            // Native packets recorded 32 other moving bodies during the eight-tick search deferral.
            val neighbours = (1..39).map { UUID(0, 100L + it) }
            h.city = h.city.copy(workers = h.city.workers + neighbours.map { CivWorker(it, "Neighbour", null) })
            for (round in 1..40) {
                h.owner.pulse(2_000)
                h.owner.collisionActors().forEachIndexed { i, npc ->
                    npc.teleport(Location(h.world, 4.5 + (i % 6) * 2, 64.0, 3.5 + (i / 6) * 2))
                }
                if (h.owner.activeCount() == 40) break
            }
            val center = CivPosition(12963, 79, 9341)
            val hall = h.city.buildings.single().copy(anchor = center, entrance = center, control = center,
                bounds = CivBox(CivPosition(12958, 77, 9307), CivPosition(12988, 102, 9341)))
            val house = hall.copy(id = UUID.fromString("74450ebc-4a79-3a6d-b8e0-c92cd31067be"),
                type = BuildingType.HOUSE, level = 3, entrance = CivPosition(12931, 67, 9313),
                control = CivPosition(12923, 67, 9312), bounds = CivBox(CivPosition(12915, 65, 9306), CivPosition(12930, 88, 9319)))
            h.city = h.city.copy(center = center, buildings = listOf(hall, house))
            for (cx in 806..812) for (cz in 581..586) h.world.loadChunk(cx, cz)
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 12930.5, 68.0, 9325.5))
            // The one-block wide birch floor at Y70 between the observed upper-storey endpoints.
            for (z in 9307..9310) h.world.getBlockAt(12924, 70, z).type = Material.BIRCH_PLANKS
            for (x in 12922..12924) h.world.getBlockAt(x, 70, 9310).type = Material.BIRCH_PLANKS
            for ((i, worker) in neighbours.withIndex()) {
                val x = 12932 + i % 13 * 2
                val z = 9320 + i / 13 * 17
                for (p in z - 7..z + 8) h.world.getBlockAt(x, 63, p).type = Material.DIRT_PATH
                h.readyLocalWalk(h.actor(worker), x + .5, z + .5, legLimit = 1, continuous = true, y = 63.9375)
            }
            val actor = h.actor(crusher)
            val walk = h.readyLocalWalk(actor, 12924.5, 9308.5, legLimit = 1, continuous = true, y = 71.0, departure = house)
            var still = 0
            var longest = 0
            repeat(150) {
                h.clearRecordedCalls()
                val before = actor.npc.location
                h.navigate()
                val after = actor.npc.location
                actor.route?.wanderWalk shouldBe walk
                still = if (before.point() == after.point() && before.yaw == after.yaw) still + 1 else 0
                longest = maxOf(longest, still)
            }
            withClue("longest wait before a real stride or body turn") { longest shouldBe 0 }
            (walk.legs > 5) shouldBe true
        }
    }

    test("the group-planned Auto3 turn moves while other walkers use both fresh search slots") {
        val crusherId = UUID.fromString("75b6e318-70e7-49e4-9a69-c45244a3e6f3")
        residentRuntime(workerId = crusherId) { h ->
            h.background = true
            h.world.time = 11_709
            val center = CivPosition(12963, 79, 9341)
            val hall = h.city.buildings.single().copy(anchor = center, entrance = center, control = center,
                bounds = CivBox(CivPosition(12958, 77, 9307), CivPosition(12988, 102, 9341)))
            val crusher = hall.copy(id = UUID(0, 7), type = BuildingType.CRUSHER, level = 3,
                anchor = CivPosition(12921, 62, 9346), entrance = CivPosition(12921, 63, 9346),
                bounds = CivBox(CivPosition(12912, 60, 9329), CivPosition(12927, 75, 9345)))
            val warehouse = hall.copy(id = UUID(0, 8), type = BuildingType.WAREHOUSE,
                bounds = CivBox(CivPosition(12911, 66, 9355), CivPosition(12931, 80, 9376)))
            val neighbours = listOf(UUID(0, 9), UUID(0, 10))
            h.city = h.city.copy(center = center, buildings = listOf(hall, crusher, warehouse),
                autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL),
                workers = listOf(h.city.workers.single().copy(assignment = crusher.id, completedCycles = 2189)) +
                    neighbours.map { CivWorker(it, "Neighbour", null) })
            h.owner.productionOrder = { _, _ -> null }
            for (cx in 806..812) for (cz in 581..586) h.world.loadChunk(cx, cz)
            for (x in 12909..12910) for (z in 9354..9361) h.world.getBlockAt(x, 67, z).type = Material.DIRT_PATH
            for (z in 9355..9361) h.world.getBlockAt(12911, 67, z).type = Material.GRASS_BLOCK
            val actor = h.actor()
            val from = Location(h.world, 12910.446044921875, 67.9375, 9357.5, -90f, 0f)
            h.paper.server.onlinePlayers.single().teleport(from.clone().add(8.0, 0.0, 0.0))
            actor.npc.teleport(from)
            h.owner.pulse(2_000)
            h.navigationNow = 5_000
            h.owner.pulse(5_000)
            actor.plan.idleReason shouldBe "waiting-orders"
            val original = requireNotNull(actor.route)
            val walk = requireNotNull(original.wanderWalk)
            val end = from.clone().also { it.x = 12910.5 }
            val motion = original.motion.replan(from, emptyList(), end)
            motion.readyWanderPath(listOf(end.point())) { a, b -> walk.permitsStep(a, b, .3) && citizenPacketStepClear(h.world, a, b, false) }
            actor.npc.teleport(requireNotNull(motion.move(from, .55) { true }))
            motion.finished shouldBe true
            walk.remaining.clear()
            walk.legs = 1
            walk.legLimit = 1
            actor.route = CitizenRoute(from.point(), end, original.chunks, 5_000, 3_000, walk.allowedBuildings,
                motion, null, walk.anchor, idleAnchor = walk.anchor, wanderWalk = walk)
            h.owner.pulse(6_000)
            (walk.legLimit > 1) shouldBe true // Its ordinary group has already selected the next stretch.
            h.owner.collisionActors().last().uniqueId shouldBe crusherId
            val competing = neighbours.mapIndexed { i, id ->
                val other = h.actor(id)
                val nextWalk = h.readyLocalWalk(other, 12932.5 + i * 4, 9350.5, legLimit = 1, continuous = true)
                val next = requireNotNull(other.route).motion
                while (!next.finished) other.npc.teleport(requireNotNull(next.move(other.npc.location, .55) { true }))
                nextWalk.legs = 1
                next
            }
            h.navigate()
            neighbours.indices.all { h.actor(neighbours[it]).route?.motion !== competing[it] } shouldBe true
            actor.npc.location.point() shouldBe end.point()
            kotlin.math.abs(citizenAngleChange(from.yaw, actor.npc.bodyYaw)) shouldBe CITIZEN_TURN_PER_TICK
            repeat(17) { h.navigate() }
            (actor.npc.location.distance(end) > .1) shouldBe true
            (actor.npc.location.blockX < warehouse.bounds.min.x) shouldBe true
            h.deliveries shouldBe 0
        }
    }

    test("a resident at the Auto3 turn faces its next clear step before moving neighbours extend their routes") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.background = true
            // The navigation budget is shared across settlements. 68 distinct walkers
            // were recorded in the four minutes around this Auto3 turn on Lab.
            h.city = h.city.copy(workers = h.city.workers + (1..52).map { CivWorker(UUID(0, 100L + it), "Neighbour", null) })
            for (pulse in 1..52) {
                h.owner.pulse(2_000L)
                h.owner.collisionActors().forEachIndexed { i, npc ->
                    npc.teleport(Location(h.world, 6.5 + (i % 6) * 2, 64.0, 3.5 + (i / 6) * 2))
                }
                if (h.owner.activeCount() == 53) break
            }
            val ordered = h.owner.collisionActors().map { h.actor(it.uniqueId) }
            ordered.size shouldBe 53
            val center = CivPosition(12963, 79, 9341)
            val hall = h.city.buildings.single().copy(anchor = center, entrance = center, control = center,
                bounds = CivBox(CivPosition(12958, 77, 9307), CivPosition(12988, 102, 9341)))
            h.city = h.city.copy(center = center, buildings = listOf(hall))
            for (cx in 807..811) for (cz in 582..586) h.world.loadChunk(cx, cz)
            for (x in 12930..12932) h.world.getBlockAt(x, 67, 9320).type = Material.DIRT_PATH
            for (z in 9320..9322) h.world.getBlockAt(12932, 67, z).type = Material.DIRT_PATH
            for (y in 67..69) h.world.getBlockAt(12933, y, 9320).type = Material.STONE
            val neighbours = ordered.dropLast(1).mapIndexed { i, actor ->
                h.readyLocalWalk(actor, 12932.5 + (i % 6) * 3, 9341.5 + (i / 6) * 4, legLimit = 1, continuous = true)
            }
            val actor = ordered.last()
            val from = Location(h.world, 12932.446044921875, 67.9375, 9320.5, -90f, 0f)
            h.paper.server.onlinePlayers.single().teleport(from.clone().add(8.0, 0.0, 0.0))
            val end = from.clone().also { it.x = 12932.5 }
            actor.npc.teleport(from)
            val walk = CitizenWanderWalk(hall, false, CivRouteTerritory(h.city), actor.plan.token, 2_000, 1,
                null, CivPosition(from.blockX, from.blockY, from.blockZ), CivsPaths.RetainedRoads.EMPTY)
            walk.outingLimit = Int.MAX_VALUE
            val motion = CitizenPacketRoute(h.world, from, end, { true }, { _, _ -> true }, { 1.0 })
            motion.readyWanderPath(listOf(end.point())) { _, _ -> true }
            actor.route = CitizenRoute(from.point(), end, CitizenChunks.between(from.blockX, from.blockZ, end.blockX, end.blockZ),
                2_000, 3_000, emptySet(), motion, null, walk.anchor, idleAnchor = walk.anchor, wanderWalk = walk)
            h.navigate()
            actor.npc.location.point() shouldBe end.point()
            actor.npc.bodyYaw shouldBe from.yaw
            fun admissions() = neighbours.count { it.legLimit > 1 } + if (actor.route?.motion === motion) 0 else 1
            admissions() shouldBe 2
            var firstTurn = 0
            for (tick in 1..16) {
                h.navigate()
                if (actor.npc.bodyYaw != from.yaw) {
                    firstTurn = tick
                    actor.npc.location.point() shouldBe end.point()
                    kotlin.math.abs(citizenAngleChange(from.yaw, actor.npc.bodyYaw)) shouldBe CITIZEN_TURN_PER_TICK
                    break
                }
            }
            firstTurn shouldBe 1
            admissions() shouldBe 4
            h.requireNoWanderCredit()
        }
    }

    test("a clear straight local walk has no empty handoff frame or double stride and stops at its leg limit") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.wanderCorridor(4)
            val actor = h.actor()
            val walk = h.readyLocalWalk(actor, 4.5, .5, legLimit = 3)
            val original = h.city
            var ticks = 0
            while (actor.route != null && ticks < 40) {
                val before = actor.npc.location
                h.navigate()
                ticks++
                withClue("tick=$ticks legs=${walk.legs} before=$before actual=${actor.npc.location}") {
                    (before.distance(actor.npc.location) in .000001.. .118251) shouldBe true
                    actor.npc.location.x shouldBe 4.5
                    actor.npc.location.y shouldBe 64.0
                }
            }
            ticks shouldBe 26 // The prepared second and third cells share one ordinary stride at their join.
            walk.legs shouldBe 3
            walk.maxHandoffMillis shouldBe 50L
            actor.route shouldBe null
            actor.npc.location.point() shouldBe CitizenPoint(4.5, 64.0, 3.5)
            h.navigate()
            actor.npc.location.point() shouldBe CitizenPoint(4.5, 64.0, 3.5)
            h.city shouldBe original
            h.requireNoWanderCredit()
        }
    }

    test("a newly sealed endpoint rejects another local leg without moving twice or granting work") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.wanderCorridor(4)
            val actor = h.actor()
            val walk = h.readyLocalWalk(actor, 4.5, .5, legLimit = 3)
            repeat(8) { h.navigate() }
            val before = actor.npc.location
            // The remaining current edge is clear, but every next destination is now enclosed.
            for (y in 64..65) for (z in listOf(0, 2)) h.world.getBlockAt(4, y, z).type = Material.STONE
            h.navigate()
            (before.distance(actor.npc.location) in .000001.. .118251) shouldBe true
            actor.npc.location.point() shouldBe CitizenPoint(4.5, 64.0, 1.5)
            walk.legs shouldBe 1
            actor.route shouldBe null
            h.navigate()
            actor.npc.location.point() shouldBe CitizenPoint(4.5, 64.0, 1.5)
            h.requireNoWanderCredit()
        }
    }

    test("a wall built in a queued street stops the resident on the last clear cell") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            h.wanderCorridor(4)
            val actor = h.actor()
            h.readyLocalWalk(actor, 4.5, .5, legLimit = 4)
            repeat(10) { h.navigate() }
            val route = requireNotNull(actor.route)
            route.motion.remainingNodes shouldBe 3
            for (y in 64..65) h.world.getBlockAt(4, y, 3).type = Material.STONE
            repeat(30) { h.navigate() }
            actor.route shouldBe null
            actor.npc.location.point() shouldBe CitizenPoint(4.5, 64.0, 2.5)
            h.requireNoWanderCredit()
        }
    }

    test("an observed street walk continues while other chunks load and waits for its own next chunk") {
        var unavailable: Pair<Int, Int>? = null
        residentRuntime(workerId = UUID(0, 42), worldFactory = {
            object : ResidentRuntimeWorld() {
                override fun isChunkLoaded(x: Int, z: Int) = unavailable != (x to z) && super.isChunkLoaded(x, z)
            }
        }) { h ->
            val actor = h.actor()
            val viewer = h.paper.server.onlinePlayers.single()
            val nearby = viewer.location
            val walk = h.readyLocalWalk(actor, 15.85, 15.5, legLimit = 2, continuous = true)
            fun advance(): Double {
                val z = actor.npc.location.z
                h.navigate()
                return actor.npc.location.z - z
            }
            h.backgroundHydrating = true
            withClue("initial hydration outlasts the movement watchdog") {
                repeat(45) { advance() shouldBe 0.0 }
                h.owner.status(h.workerId) shouldBe "workers.status.route-preparing"
                h.owner.hologramSnapshots().single().status shouldBe "workers.status.route-preparing"
            }
            h.backgroundHydrating = false
            h.background = true
            advance() shouldBe (.11825 plusOrMinus 1e-6)
            h.owner.status(h.workerId) shouldBe "workers.status.wandering"
            h.background = false
            h.backgroundHydrating = true
            h.city = h.city.copy(workers = h.city.workers + CivWorker(UUID(0, 99), "Neighbour", null))
            h.owner.pulse(requireNotNull(h.navigationNow))
            h.owner.activeCount() shouldBe 1
            unavailable = 4 to 2
            withClue("distant chunk loading") { advance() shouldBe (.11825 plusOrMinus 1e-6) }
            viewer.teleport(Location(h.world, 200.5, 64.0, .5))
            withClue("viewer left") { advance() shouldBe 0.0 }
            viewer.teleport(nearby)
            for (chunk in listOf(0 to 0, 0 to 1, 1 to 0, 1 to 1)) {
                unavailable = chunk
                withClue("missing chunk $chunk under the swept body") { advance() shouldBe 0.0 }
            }
            unavailable = null
            withClue("local chunks ready again") { advance() shouldBe (.11825 plusOrMinus 1e-6) }
            actor.route?.wanderWalk shouldBe walk
            h.requireNoWanderCredit()
        }
    }

    test("a same-frame handoff waits for a side chunk under its next diagonal street edge") {
        var missingSide = false
        residentRuntime(workerId = UUID(0, 42), worldFactory = {
            object : ResidentRuntimeWorld() {
                override fun isChunkLoaded(x: Int, z: Int) = !(missingSide && x == 1 && z == 0) && super.isChunkLoaded(x, z)
            }
        }) { h ->
            val actor = h.actor()
            val walk = h.readyLocalWalk(actor, 15.5, 14.5, legLimit = 2, continuous = true)
            val old = requireNotNull(actor.route)
            val diagonal = CitizenPoint(16.5, 64.0, 16.5)
            walk.remaining.clear()
            walk.remaining += diagonal
            while (!old.motion.finished) actor.npc.teleport(requireNotNull(old.motion.move(actor.npc.location, .55) { true }))
            walk.legs = 1
            val end = actor.npc.location
            old.motion.destination shouldBe null
            h.backgroundHydrating = true
            missingSide = true
            h.navigate()
            actor.route?.motion?.destination?.point() shouldBe diagonal
            actor.npc.location.distance(end) shouldBe 0.0
            missingSide = false
            h.navigate()
            actor.npc.location.distance(end) shouldBe (.11825 plusOrMinus 1e-6)
        }
    }

    fun verifySharedHandoffAfter(handoffDelay: Long) {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            val neighbours = listOf(UUID(0, 43), UUID(0, 44))
            h.city = h.city.copy(workers = h.city.workers + neighbours.map { CivWorker(it, "Neighbour", null) })
            h.owner.pulse(2_000)
            h.wanderCorridor(4)
            h.wanderCorridor(-5)
            val actors = listOf(h.actor()) + neighbours.map(h::actor)
            val origins = listOf(4.5 to .5, 4.5 to 4.5, -4.5 to .5)
            val walks = actors.zip(origins).map { (actor, origin) ->
                h.readyLocalWalk(actor, origin.first, origin.second, legLimit = 3)
            }
            val originalRoutes = actors.map { requireNotNull(it.route) }
            repeat(8) { h.navigate() }
            val beforeArrival = actors.map { it.npc.location }
            h.navigate()
            walks.map { it.legs } shouldBe listOf(1, 1, 1)
            actors.indices.count { actors[it].route !== originalRoutes[it] } shouldBe 2
            actors.zip(beforeArrival).forEach { (actor, before) ->
                (before.distance(actor.npc.location) in .000001.. .118251) shouldBe true
            }
            val waiting = actors.indices.single { actors[it].route === originalRoutes[it] }
            val atEndpoint = actors[waiting].npc.location.point()
            h.navigate(handoffDelay)
            actors.indices.count { actors[it].route !== originalRoutes[it] } shouldBe 3
            actors[waiting].route?.wanderWalk shouldBe walks[waiting]
            (actors[waiting].npc.location.point().distanceSquared(atEndpoint) in .000001.. .014) shouldBe true
            walks[waiting].maxHandoffMillis shouldBe handoffDelay

            // The newly started leg still has to make progress before its own movement deadline.
            val inTransit = actors[waiting].npc.location.point()
            h.navigate(requireNotNull(actors[waiting].route).timeoutMillis + 1)
            actors[waiting].route shouldBe null
            actors[waiting].npc.location.point() shouldBe inTransit
            walks[waiting].legs shouldBe 1
            h.requireNoWanderCredit()
        }
    }

    test("simultaneous local arrivals retain the shared two handoff budget and admit the waiting resident next tick") {
        verifySharedHandoffAfter(50L)
    }

    test("a completed local leg may wait beyond its movement timeout for the next shared handoff") {
        verifySharedHandoffAfter(3_100L)
    }
})

private fun ResidentRuntime.wanderCorridor(x: Int) {
    for (wall in listOf(x - 1, x + 1)) for (y in 64..65) for (z in -1..8)
        world.getBlockAt(wall, y, z).type = Material.STONE
}

private fun ResidentRuntime.readyLocalWalk(actor: CitizenActor, x: Double, z: Double, legLimit: Int,
                                          continuous: Boolean = false, y: Double = 64.0, departure: CivBuilding? = null,
                                          endY: Double = y): CitizenWanderWalk {
    actor.route?.motion?.cancel()
    val from = Location(world, x, y, z, 0f, 0f)
    actor.npc.teleport(from)
    val target = from.clone().add(0.0, endY - y, 1.0)
    val home = city.buildings.first { it.type == BuildingType.TOWN_HALL }
    navigationNow = 2_000
    val walk = CitizenWanderWalk(home, true, CivRouteTerritory(city), actor.plan.token, 2_000, legLimit,
        departure, CivPosition(from.blockX, from.blockY, from.blockZ), CivsPaths.RetainedRoads.EMPTY)
    for (leg in 2..legLimit) walk.remaining += CitizenPoint(x, from.y, z + leg)
    val motion = CitizenPacketRoute(world, from, target, { true }, { _, _ -> true }, { 1.0 })
    if (continuous) {
        walk.outingLimit = Int.MAX_VALUE
        motion.readyWanderPath(listOf(target.point())) { _, _ -> true }
    } else motion.readyWanderStep()
    actor.route = CitizenRoute(from.point(), target,
        CitizenChunks.between(from.blockX, from.blockZ, target.blockX, target.blockZ),
        2_000, 3_000, emptySet(), motion, null, CivPosition(target.blockX, target.blockY, target.blockZ),
        idleAnchor = home.entrance, wanderWalk = walk)
    return walk
}

private fun ResidentRuntime.requireNoWanderCredit() {
    deliveries shouldBe 0
    pickups shouldBe 0
    unloads shouldBe 0
    observedWork() shouldBe 0L
    city.workers.all { it.completedCycles == 0L } shouldBe true
    steps shouldBe emptyList()
    pendingNavigationWorkers shouldBe 0
}
