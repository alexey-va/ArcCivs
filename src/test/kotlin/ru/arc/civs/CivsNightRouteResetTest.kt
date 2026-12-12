package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Location
import org.bukkit.World
import ru.arc.paper.npc.PacketNpcPose
import ru.arc.paper.npc.PacketPlayerNpc
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class CivsNightRouteResetTest : FunSpec({
    test("a sleeping smelter keeps its reserved floor while work becomes ready and unavailable") {
        residentRuntime { h ->
            val smelter = h.assignFarm().copy(type = BuildingType.SMELTERY, schematicId = "smeltery1", production = "STONE")
            val hall = h.city.buildings.first { it.type == BuildingType.TOWN_HALL }
            h.city = h.city.copy(buildings = h.city.buildings.map { if (it.id == smelter.id) smelter else it },
                workers = h.city.workers.map { it.copy(homeId = hall.id) })
            var ready = false
            h.productionReady = { _, _ -> ready }
            h.owner.pulse(2_000)
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, -.5, 64.0, .5))
            h.world.time = 13_000
            h.owner.pulse(3_000)
            val pose = requireNotNull(actor.sleepPose)
            val origin = requireNotNull(actor.sleepOrigin)
            val reservation = requireNotNull(actor.shelter)
            for ((i, available) in listOf(true, false).withIndex()) {
                ready = available
                h.owner.pulse(4_000L + i * 1_000)
                actor.plan.idleReason shouldBe if (ready) null else "waiting-inputs"
                (actor.sleepPose === pose) shouldBe true
                (actor.sleepOrigin === origin) shouldBe true
                actor.shelter shouldBe reservation
                actor.npc.pose shouldBe PacketNpcPose.SLEEPING
                actor.route shouldBe null
            }
            h.world.time = 1_000
            h.owner.pulse(6_000)
            actor.shelter shouldBe null
            actor.npc.pose shouldBe PacketNpcPose.STANDING
        }
    }

    test("physical progress home changes and receipt holds restart the thirty-second window") {
        val progress = CitizenNightHomeProgress()
        val home = nightHome()
        val at = CitizenPoint(.5, 64.0, .5)
        progress.stalled(home, at, 1_000) shouldBe false
        progress.stalled(home, at, 30_999) shouldBe false
        progress.stalled(home, at, 31_000) shouldBe true
        progress.rotated(31_000)
        progress.recoveryDue(home, at, 60_999) shouldBe false
        progress.recoveryDue(home, at, 61_000) shouldBe true
        progress.recoveryDue(home, at.copy(x = .8), 61_000) shouldBe false
        progress.recoveryDue(home.copy(level = 2), at, 61_000) shouldBe false
        progress.attemptedRecovery(61_000)
        progress.recoveryDue(home, at, 61_001) shouldBe false
        progress.stalled(home, at.copy(x = .8), 61_001) shouldBe false
        progress.stalled(home, at.copy(x = .8), 91_000) shouldBe false
        progress.stalled(home.copy(id = UUID.randomUUID()), at, 61_001) shouldBe false
        progress.clear() // Pending native receipts, daylight and completed sleep use this same reset.
        progress.stalled(home, at, 120_000) shouldBe false
        progress.stalled(home, at, 149_999) shouldBe false
        progress.stalled(home, at, 150_000) shouldBe true
    }

    test("admission and native capture do not discard a reserved bed when the whole planner is busy") {
        residentRuntime { h ->
            h.beginDistantNightHome()
            val actor = h.actor()
            val bed = requireNotNull(actor.shelter)
            for (second in 1..42) {
                val now = 2_000L + second * 1_000L
                h.navigationNow = now
                if (second <= 27) actor.route?.motion?.takeIf { it.searching }?.planningFailed("planner-busy")
                h.navigate(0)
                h.owner.pulse(now)
                withClue("second=$second") { actor.shelter shouldBe bed }
            }
            val capture = requireNotNull(actor.route)
            capture.motion.searching shouldBe true
            capture.authored shouldBe bed
            h.releaseNavigation()
            var captured = 0
            for (tick in 1..160) {
                h.navigate(1_000)
                if (!capture.motion.searching) break
                if (capture.motion.capturedBlocks > captured) {
                    captured = capture.motion.capturedBlocks
                    h.owner.pulse(requireNotNull(h.navigationNow))
                    actor.route shouldBe capture
                }
            }
            (captured > 0) shouldBe true
            h.deliveries shouldBe 0
        }
    }

    test("a first stride after a long night search keeps the route and leads to sleep") {
        residentRuntime { h ->
            val home = h.beginDistantNightHome()
            val actor = h.actor()
            val route = requireNotNull(actor.route)
            val before = actor.npc.location
            // The Auto3 crusher received its route after a long capture, then the shelter pulse saw only .118 blocks.
            h.owner.pulse(25_000)
            h.navigationNow = 44_800
            h.releaseNavigation()
            for (tick in 1..160) {
                h.navigate(0)
                if (actor.npc.location.distanceSquared(before) > .000001) break
            }
            actor.npc.location.distance(before).let { it > 0 && it < .25 } shouldBe true
            h.navigationNow = 45_002
            h.owner.pulse(45_002)
            actor.route shouldBe route
            for (tick in 1..800) {
                h.navigate()
                if (tick % 20 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                if (actor.sleeping) break
            }
            actor.npc.pose shouldBe PacketNpcPose.SLEEPING
            val feet = requireNotNull(h.owner.residentFeet(h.workerId))
            home.bounds.contains(feet.blockX, feet.blockY, feet.blockZ) shouldBe true
        }
    }

    test("an exhausted shelter route publishes its terminal failure once while waiting for the night reset") {
        residentRuntime { h ->
            h.beginDistantNightHome()
            val actor = h.actor()
            val route = requireNotNull(actor.route)
            val origin = actor.npc.location.point()
            repeat(3) { attempt ->
                route.motion.searching shouldBe true
                route.replanAttempts shouldBe attempt
                route.motion.planningFailed("path-changed")
                h.navigate(0)
            }
            val terminal = requireNotNull(route.completion)
            terminal.cancelReason shouldBe "path-changed"
            val suppressed = actor.navigationSuppressed
            val nextReport = actor.navigationReportAfter
            repeat(205) { h.navigate() } // Cross the diagnostic cooldown while the shelter is still reserved.
            actor.route shouldBe route
            (route.completion === terminal) shouldBe true
            actor.navigationSuppressed shouldBe suppressed
            actor.navigationReportAfter shouldBe nextReport

            // A recent rescue keeps instant relocation on cooldown, but not the ordinary stance rotation.
            actor.nextRecoveryAt = 60_000L
            h.owner.pulse(31_999)
            actor.route shouldBe route
            h.owner.pulse(32_000)
            actor.route shouldBe null
            actor.npc.location.point() shouldBe origin
            h.owner.pulse(33_000)
            (requireNotNull(actor.route) === route) shouldBe false
        }
    }

    test("a blocked night route is released after thirty seconds then a fresh route physically reaches home") {
        residentRuntime { h ->
            val home = h.beginDistantNightHome()
            val npc = h.owner.collisionActors().single()
            val origin = requireNotNull(h.owner.residentFeet(h.workerId))
            val route = requireNotNull(h.routeIdentity())
            val before = h.city
            var denied = 0
            h.owner.residentStepAllowed = { _, from, to ->
                if (from.distanceSquared(to) > .000001) { denied++; false } else true
            }
            h.releaseNavigation()
            for (tick in 1..200) {
                h.navigate(0)
                if (denied > 0 && h.actor().route?.motion?.searching == false) break
            }
            (denied > 0) shouldBe true
            h.owner.pulse(31_999)
            h.routeIdentity() shouldBe route
            h.owner.pulse(32_000)
            withClue(h.navigationState()) { h.routeIdentity() shouldBe null }
            requireNotNull(h.owner.residentFeet(h.workerId)).point() shouldBe origin.point()
            h.city shouldBe before
            h.deliveries shouldBe 0
            h.unloads shouldBe 0

            h.owner.pulse(33_000)
            val fresh = requireNotNull(h.routeIdentity())
            (fresh === route) shouldBe false
            h.navigationNow = 33_000
            h.owner.residentStepAllowed = { _, _, _ -> true }
            var slept = false
            for (tick in 1..800) {
                val previous = requireNotNull(h.owner.residentFeet(h.workerId))
                h.navigate()
                if (tick % 20 == 0) h.owner.pulse(33_000 + tick * 50L)
                val actual = requireNotNull(h.owner.residentFeet(h.workerId))
                withClue("tick=$tick previous=$previous actual=$actual ${h.navigationState()}") {
                    (previous.distance(actual) <= .118251) shouldBe true
                }
                if (npc.pose == PacketNpcPose.SLEEPING) { slept = true; break }
            }
            withClue(h.navigationState()) { slept shouldBe true }
            val feet = requireNotNull(h.owner.residentFeet(h.workerId))
            home.bounds.contains(feet.blockX, feet.blockY, feet.blockZ) shouldBe true
            h.city shouldBe before
            h.deliveries shouldBe 0
            h.unloads shouldBe 0
            h.steps shouldBe emptyList()
        }
    }

    test("one active home can recover after a normal stance rotation and sixty stationary seconds") {
        residentRuntime { h ->
            val home = h.beginDistantNightHome()
            h.nightShelterRecoveryAllowed = { true }
            val actor = h.actor()
            val origin = actor.npc.location.point()
            val before = h.city
            val stances = linkedSetOf<CivPosition>()
            for (elapsed in 0L..90_000L step 1_000L) {
                val now = 2_000L + elapsed
                h.navigationNow = now
                h.recoveryMillis = now
                h.owner.pulse(now)
                actor.route?.let { route ->
                    stances += route.authored
                    home.bounds.contains(route.authored.x, route.authored.y, route.authored.z) shouldBe true
                    route.chunks.ready(h.world) shouldBe true
                    citizenStandable(h.world, route.authored) shouldBe true
                    if (route.motion.searching) route.motion.planningFailed("capture-budget")
                }
                h.navigate(0)
                if (elapsed < 60_000L) actor.npc.location.point() shouldBe origin
                if (actor.npc.pose == PacketNpcPose.SLEEPING) break
            }
            (stances.size >= 2) shouldBe true
            h.city shouldBe before
            h.deliveries shouldBe 0
            h.unloads shouldBe 0
            h.steps shouldBe emptyList()
            withClue("stances=$stances actual=${actor.npc.location.point()} ${h.navigationState()}") {
                actor.npc.pose shouldBe PacketNpcPose.SLEEPING
            }
            val actual = requireNotNull(h.owner.residentFeet(h.workerId))
            home.bounds.contains(actual.blockX, actual.blockY, actual.blockZ) shouldBe true
        }
    }

    for (failure in listOf("capture-budget", "planner-busy")) {
        test("night recovery leaves the resident in place when the destination support is denied or failure is $failure") {
            residentRuntime { h ->
                val home = h.beginDistantNightHome()
                var denied = 0
                h.nightShelterRecoveryAllowed = { point ->
                    val support = point.y == home.bounds.min.y - 1 &&
                        home.bounds.contains(point.x, home.bounds.min.y, point.z)
                    if (support) denied++
                    !support
                }
                val actor = h.actor()
                val origin = actor.npc.location.point()
                val before = h.city
                for (now in 2_000L..92_000L step 1_000L) {
                    h.navigationNow = now
                    h.recoveryMillis = now
                    h.owner.pulse(now)
                    actor.route?.motion?.takeIf { it.searching }?.planningFailed(failure)
                    h.navigate(0)
                    actor.npc.location.point() shouldBe origin
                }
                (denied > 0) shouldBe (failure == "capture-budget")
                actor.npc.pose shouldBe PacketNpcPose.STANDING
                h.city shouldBe before
                h.deliveries shouldBe 0
                h.unloads shouldBe 0
            }
        }
    }

    test("pending harm life collection and transfer receipts cannot be reset or consume recovery budget") {
        MockBukkitTestRuntime.open().use { paper ->
            val targetWorld = mockk<World>()
            every { targetWorld.time } returns 13_000
            val npc = mockk<PacketPlayerNpc>(relaxed = true)
            every { npc.world } returns targetWorld
            every { npc.location } returns Location(targetWorld, .5, 64.0, .5)
            val life = mockk<CivsCitizenLife>()
            val logistics = mockk<CivsCitizenLogistics>()
            var lifePending = false
            var collectedPending = false
            every { life.residentLifePending(any()) } answers { lifePending }
            every { logistics.collectedPending(any()) } answers { collectedPending }
            val worker = UUID.randomUUID()
            val runtime = CitizenRuntime(paper.createSimplePlugin("NightPendingTest")) { emptyList() }
            runtime.recoveryBudget = 2
            val plan = CitizenPlan(CitizenToken(null, 0, 0, null), CivPosition(0, 64, 0), null, null, 0, "waiting")
            val actor = CitizenActor(UUID.randomUUID(), worker, UUID.randomUUID(), npc, plan)
            actor.sheltering = true
            actor.shelter = CivPosition(29, 64, 0)
            val routes = CivsCitizenRoutes(runtime, { mockk() }, { mockk() }, { mockk() }, { mockk() },
                { mockk() }, { logistics }, { life }, mockk(), mockk(), { 1.0 }, { _, _, _, _ -> false },
                { 0L }, { _, _, _ -> }, { _, _ -> })
            routes.canResetNightShelter(actor) shouldBe true
            for (hold in listOf("harm", "life", "collection", "transfer")) {
                when (hold) {
                    "harm" -> runtime.pendingHarm += worker
                    "life" -> lifePending = true
                    "collection" -> collectedPending = true
                    else -> actor.cycle = CitizenCycle(plan.token, 0).also { cycle ->
                        cycle.start(); cycle.arrive(0); cycle.arrive(0); cycle.work(0); cycle.arrive(0)
                        requireNotNull(cycle.beginDelivery(0))
                    }
                }
                routes.canResetNightShelter(actor) shouldBe false
                routes.resetNightShelter(actor, 120_000) shouldBe false
                runtime.recoveryBudget shouldBe 2
                actor.shelter shouldBe CivPosition(29, 64, 0)
                runtime.pendingHarm.clear()
                lifePending = false
                collectedPending = false
                actor.cycle = plan.cycle()
            }
        }
    }
})

private fun nightHome() = CivBuilding(UUID.randomUUID(), BuildingType.HOUSE, 1, CivPosition(12, 64, 0),
    0, "house1", CivBox(CivPosition(10, 64, -2), CivPosition(14, 68, 2)), CivPosition(12, 64, 0), BuildingPhase.ACTIVE)

private fun ResidentRuntime.beginDistantNightHome(): CivBuilding {
    val home = nightHome().copy(anchor = CivPosition(29, 64, 0), entrance = CivPosition(29, 64, 0),
        bounds = CivBox(CivPosition(27, 64, -2), CivPosition(31, 68, 2)))
    city = CivsRules.validate(city.copy(buildings = city.buildings + home,
        workers = city.workers.map { it.copy(homeId = home.id) }))
    for (x in -1..3) for (z in -1..1) world.loadChunk(x, z)
    world.time = 13_000
    navigationNow = 2_000
    holdNavigation = true
    owner.pulse(2_000)
    return home
}
