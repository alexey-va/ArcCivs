package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.verify
import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID

class CivsCitizenWorkHandoffTest : FunSpec({
    for (type in listOf(BuildingType.QUARRY, BuildingType.FORESTER))
    for (discoveryGap in listOf(false, true))
    test("a prepared neighboring action starts on the fast handoff only after its exact receipt type=$type gap=$discoveryGap") {
        residentRuntime { h ->
            val site = h.assignHandoffWorksite(type)
            val material = if (type == BuildingType.QUARRY) Material.STONE else Material.OAK_LOG
            val status = if (type == BuildingType.QUARRY) "digging-mine" else "felling-tree"
            fun action(cycle: Long, standing: CivPosition, target: CivPosition): CivWorldWork {
                h.world.getBlockAt(target.x, target.y, target.z).type = material
                val before = h.world.getBlockAt(target.x, target.y, target.z).blockData.asString
                return CivWorldWork(h.workerId, cycle, site.id, standing,
                    listOf(CivPlanBlock(target, before, "minecraft:air")), durationMillis = 1_000,
                    status = status, focus = target)
            }
            val first = action(0, CivPosition(21, 64, 0), CivPosition(23, 64, 0))
            h.work = first
            val npc = h.owner.collisionActors().single()
            npc.teleport(Location(h.world, 21.5, 64.0, .5))
            h.onDelivery = { h.owner.requireWorldWorkArrival(h.city.id, h.workerId, first) }
            h.owner.pulse(2_000)
            h.phase() shouldBe CitizenPhase.WORKING
            h.owner.pulse(3_000)
            h.phase() shouldBe CitizenPhase.DELIVERING
            h.deliveries shouldBe 1
            h.observedWork() shouldBe 1_000L

            // Publication can precede the old journal's durable completion. The next prepared
            // target must not replace that accepted receipt or receive any of its work time.
            val second = action(1, CivPosition(22, 64, 1), CivPosition(23, 64, 1))
            h.world.getBlockAt(23, 64, 0).type = Material.AIR
            h.city = h.city.copy(revision = h.city.revision + 1,
                workers = h.city.workers.map { it.copy(completedCycles = it.completedCycles + 1) })
            h.work = second.takeUnless { discoveryGap }
            h.idleReason = "searching-work"
            h.holdNavigation = true
            val plansBeforeReceipt = h.workPlans
            val feet = npc.location
            val captures = h.world.chunkSnapshotCaptures
            for (now in listOf(3_100L, 3_200L)) {
                h.owner.pulseFieldWork(now)
                h.phase() shouldBe CitizenPhase.DELIVERING
                h.actor().plan.worldWork shouldBe first
                h.workPlans shouldBe plansBeforeReceipt
                h.deliveries shouldBe 1
                h.observedWork() shouldBe 1_000L
                npc.location shouldBe feet
            }
            h.pendingDelivery.isDone shouldBe false
            h.pendingDelivery.complete(h.city) shouldBe true

            // No normal resident pulse occurs after 3000. Existing arrival/reach proof accepts
            // this neighboring target from the current supported feet without a new route.
            h.owner.pulseFieldWork(3_250)
            val startedAt = if (discoveryGap) {
                h.actor().plan.worldWork shouldBe null
                h.actor().plan.idleReason shouldBe "searching-work"
                h.phase() shouldBe CitizenPhase.IDLE
                h.observedWork() shouldBe 0L
                h.deliveries shouldBe 1
                h.work = second
                h.owner.pulseFieldWork(3_500)
                3_500L
            } else 3_250L
            h.actor().plan.worldWork shouldBe second
            h.phase() shouldBe CitizenPhase.WORKING
            h.observedWork() shouldBe 0L
            h.routeIdentity() shouldBe null
            h.pendingNavigationWorkers shouldBe 0
            h.world.chunkSnapshotCaptures shouldBe captures
            npc.location shouldBe feet
            h.deliveries shouldBe 1
            h.owner.pulseFieldWork(startedAt + 250)
            h.observedWork() shouldBe 250L
            h.deliveries shouldBe 1
            h.city.workers.single().completedCycles shouldBe 1L
        }
    }

    test("nine admitted foresters rotate through eight fast arrival slots without spawning or new route captures") {
        residentRuntime { h ->
            val site = h.assignHandoffWorksite(BuildingType.FORESTER)
            val ids = listOf(h.workerId) + (100L..107L).map { UUID(0, it) }
            h.city = h.city.copy(workers = ids.map { CivWorker(it, "Forester", site.id, nextDeliveryAt = 1) })
            h.idleReason = "searching-work"
            var prepared = emptyMap<UUID, CivWorldWork>()
            h.workProvider = { _, worker -> prepared[worker.id] }
            repeat(6) { h.owner.pulse(2_000L + it * 1_000) }
            val npcs = h.owner.collisionActors().associateBy { it.uniqueId }
            npcs.keys shouldBe ids.toSet()
            ids.forEach { h.phase(it) shouldBe CitizenPhase.IDLE }
            val offered = ids.mapIndexed { index, id ->
                val standing = CivPosition(21 + index % 3 * 3, 64, 2 + index / 3 * 3)
                val target = standing.copy(x = standing.x + 2)
                h.world.getBlockAt(target.x, target.y, target.z).type = Material.OAK_LOG
                // The ordinary pulse admits each job while these existing actors are still out of reach.
                npcs.getValue(id).teleport(Location(h.world, 8.5 + index % 3 * 2, 64.0, 2.5 + index / 3 * 2))
                id to CivWorldWork(id, 0, site.id, standing,
                    listOf(CivPlanBlock(target, h.world.getBlockAt(target.x, target.y, target.z).blockData.asString,
                        "minecraft:air")), durationMillis = 1_000, status = "felling-tree", focus = target)
            }.toMap()
            val spawns = h.spawns
            h.holdNavigation = true
            prepared = offered
            h.owner.pulse(8_000)
            ids.forEach { id ->
                h.actor(id).plan.worldWork shouldBe offered.getValue(id)
                h.phase(id) shouldBe CitizenPhase.TO_WORK
                npcs.getValue(id).teleport(offered.getValue(id).standing.location(h.world))
            }
            val captures = h.world.chunkSnapshotCaptures
            val pendingRoutes = h.pendingNavigationWorkers
            h.owner.pulseFieldWork(8_250)
            ids.count { h.phase(it) == CitizenPhase.WORKING } shouldBe 8
            ids.count { h.phase(it) == CitizenPhase.TO_WORK } shouldBe 1
            h.owner.pulseFieldWork(8_500)
            ids.forEach {
                h.phase(it) shouldBe CitizenPhase.WORKING
                h.actor(it).plan.worldWork shouldBe offered.getValue(it)
                h.routeIdentity(it) shouldBe null
            }
            h.spawns shouldBe spawns
            h.deliveries shouldBe 0
            h.pendingNavigationWorkers shouldBe pendingRoutes
            h.world.chunkSnapshotCaptures shouldBe captures
        }
    }

    test("a watched forester looks toward the post and back while waiting and yields to a real job") {
        residentRuntime(workerId = UUID(0, 7)) { h ->
            val site = h.assignHandoffWorksite(BuildingType.FORESTER)
            h.idleReason = "searching-work"
            h.owner.pulse(2_000)
            val npc = h.owner.collisionActors().single()
            val standing = CivPosition(21, 64, 0)
            val origin = standing.location(h.world)
            npc.teleport(origin)
            npc.headYaw = 0f
            h.clearRecordedCalls()
            val captures = h.world.chunkSnapshotCaptures
            val teleports = h.teleports
            val workers = h.city.workers

            fun idlePulse(now: Long) {
                h.navigationNow = now
                h.owner.pulse(now)
                repeat(12) { h.navigate(0) }
                npc.location.point() shouldBe origin.point()
                h.actor().route shouldBe null
                h.owner.status(h.workerId) shouldBe "workers.status.searching-work"
                h.observedWork() shouldBe 0L
                h.deliveries shouldBe 0
                h.city.workers shouldBe workers
            }

            for (now in 3_000L..8_000L step 1_000) {
                idlePulse(now)
                npc.headYaw shouldBe 0f
            }
            val looks = mutableListOf<Float>()
            var resumedAt = 0L
            for (now in 9_000L..60_000L step 1_000) {
                idlePulse(now)
                looks += npc.headYaw
                if (looks.last() > 20f && looks.dropLast(1).zipWithNext().any { (away, back) -> away > 20f && back == 0f }) {
                    resumedAt = now + 250L
                    break
                }
            }
            (resumedAt > 0) shouldBe true
            looks.zipWithNext().any { (first, second) -> first > 20f && second == first } shouldBe true
            h.pendingNavigationWorkers shouldBe 0
            h.world.chunkSnapshotCaptures shouldBe captures
            h.teleports shouldBe teleports
            verify(exactly = 0) { npc.swingMainHand() }

            val target = CivPosition(23, 64, 0)
            val block = h.world.getBlockAt(target.x, target.y, target.z).also { it.type = Material.OAK_LOG }
            val work = CivWorldWork(h.workerId, 0, site.id, standing,
                listOf(CivPlanBlock(target, block.blockData.asString, "minecraft:air")), durationMillis = 1_000,
                status = "felling-tree", focus = target)
            h.work = work
            h.onDelivery = { h.owner.requireWorldWorkArrival(h.city.id, h.workerId, work) }
            h.navigationNow = resumedAt
            h.owner.pulse(resumedAt)
            citizenAngleChange(requireNotNull(h.actor().lookYaw), -90f) shouldBe 0f
            h.actor().plan.worldWork shouldBe work
            h.phase() shouldBe CitizenPhase.WORKING
            h.observedWork() shouldBe 0L
            h.owner.pulse(resumedAt + 1_000)
            h.phase() shouldBe CitizenPhase.DELIVERING
            h.deliveries shouldBe 1
            h.observedWork() shouldBe 1_000L
        }
    }

    test("losing the viewer cancels only the optional turn before the next work pulse") {
        residentRuntime(workerId = UUID(0, 7)) { h ->
            h.assignHandoffWorksite(BuildingType.FORESTER)
            h.idleReason = "searching-work"
            h.background = true
            h.owner.pulse(2_000)
            val actor = h.actor()
            val npc = actor.npc
            npc.teleport(Location(h.world, 21.5, 64.0, .5))
            npc.headYaw = 0f
            for (now in 3_000L..22_000L step 1_000) {
                h.navigationNow = now
                h.owner.pulse(now)
                if (actor.foresterWait?.lookYaw != null) break
                h.navigate(0)
            }
            requireNotNull(actor.foresterWait?.lookYaw)
            h.navigate(0)
            val last = npc.headYaw
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 1_000.5, 64.0, .5))
            repeat(6) { h.navigate(0) }
            npc.headYaw shouldBe last
            actor.lookYaw shouldBe null
            actor.foresterWait shouldBe null
            actor.lookYaw = last - 45f
            h.navigate(0)
            (npc.headYaw != last) shouldBe true
        }
    }

    test("a forester waiting in a background settlement keeps still when nobody can see them") {
        residentRuntime(workerId = UUID(0, 7)) { h ->
            h.assignHandoffWorksite(BuildingType.FORESTER)
            h.idleReason = "searching-work"
            h.background = true
            h.owner.pulse(2_000)
            val npc = h.owner.collisionActors().single()
            val origin = Location(h.world, 21.5, 64.0, .5)
            npc.teleport(origin)
            npc.headYaw = 0f
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 1_000.5, 64.0, .5))
            val captures = h.world.chunkSnapshotCaptures
            for (now in 3_000L..60_000L step 1_000) {
                h.navigationNow = now
                h.owner.pulse(now)
                h.navigate(0)
                npc.headYaw shouldBe 0f
                npc.location.point() shouldBe origin.point()
                h.actor().route shouldBe null
                h.actor().lookYaw shouldBe null
            }
            h.world.chunkSnapshotCaptures shouldBe captures
            h.pendingNavigationWorkers shouldBe 0
            h.deliveries shouldBe 0
        }
    }
})

private fun ResidentRuntime.assignHandoffWorksite(type: BuildingType): CivBuilding {
    val site = assignFarm().copy(type = type, schematicId = if (type == BuildingType.QUARRY) "miner1" else "forester1",
        production = if (type == BuildingType.QUARRY) "COBBLESTONE" else "OAK_LOG")
    city = CivsRules.validate(city.copy(buildings = city.buildings.map { if (it.id == site.id) site else it }))
    return site
}
