package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.Material
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

class CivsCitizenGuardPublicationTest : FunSpec({
    for (ending in listOf("withdrawal", "timeout", "timeout after losing a public post")) test("Auto5 guard waits for fresh roads and returns on $ending") {
        residentRuntime(workerId = UUID(0, 2)) { h ->
            val journal = h.auto5Guard()
            val tower = journal.building
            val post = CivPosition(12313, 66, 12986)
            val authority = mockk<CivsService>()
            every { authority.tracked<Any>() } answers { CompletableFuture<Any>() }
            val records = CivsCityRecords({ mapOf(h.city.id to h.city) }, emptySet(), emptySet(), { false }, { false }, { null }, { 0L }, { 0 })
            val store = mockk<CivsStore>()
            var paid = true
            var reads = 0
            every { store.planGeneration(any()) } answers { if (paid) 1L else 2L }
            every { store.loadRetainedPlanSource(any()) } answers {
                reads++
                CompletableFuture.completedFuture(if (firstArg<UUID>() == tower.id && paid) CivRetainedPlanSource.from(journal) else null)
            }
            LifecycleTaskScope(BukkitTaskScheduler(h.paper.createSimplePlugin("GuardFrame"))).use { tasks ->
                val plans = CivsCityPlans(authority, records, tasks, store, Executor(Runnable::run), mockk(relaxed = true))
                val frames = CivsSettlementFrames()
                h.owner.settlementFrames = {
                    CivSettlementWorkFrame(h.city, CivResidentReadFrame(), CivSettlementSupplyRead.EMPTY,
                        plans.courierRoads(h.city), frames.territory(h.city))
                }
                fun publishRoads() {
                    val result = plans.loadAutonomousAccess(h.city)
                    repeat(10) { if (!result.isDone) h.paper.performTicks(1) }
                    result.isDone shouldBe true
                    result.join()
                }
                fun changeHall(level: Int) {
                    val previous = h.city
                    h.city = previous.copy(buildings = previous.buildings.map {
                        if (it.type == BuildingType.TOWN_HALL) it.copy(level = level) else it
                    })
                    h.owner.cityPublished(previous, h.city)
                }
                fun pulse(now: Long) { h.navigationNow = now; h.owner.pulse(now) }
                publishRoads()
                h.owner.requestAdmissionAt(h.city.id, h.workerId, tower.entrance.location(h.world))
                pulse(1_500)
                val guard = h.actor()
                pulse(2_000)
                pulse(3_000)
                guard.patrolTarget shouldBe post
                for (tick in 1..220) {
                    h.navigate()
                    if (guard.npc.location.x <= 12318.75) break
                }
                guard.npc.location.blockX shouldBe 12318
                pulse(h.navigationNow!!)
                if (ending == "timeout after losing a public post") {
                    val original = h.city
                    val next = post.copy(x = 12316)
                    val road = tower.copy(id = UUID(200, 2), type = BuildingType.ROAD, phase = BuildingPhase.ACTIVE,
                        level = 1, entrance = next, anchor = next.copy(y = 65), control = null, transit = listOf(next),
                        bounds = CivBox(next.copy(y = 65), next.copy(y = 68)))
                    h.city = original.copy(buildings = original.buildings + road)
                    h.owner.cityPublished(original, h.city)
                    pulse(h.navigationNow!! + 1_000)
                    guard.patrolTarget shouldBe next
                    h.routeTarget()?.point() shouldBe next.point()
                    val previous = h.city
                    h.city = original
                    h.owner.cityPublished(previous, h.city)
                }
                val at = guard.npc.location.point()
                val journalReads = reads
                val captures = h.world.chunkSnapshotCaptures
                changeHall(2)
                if (ending == "timeout") h.navigate() // Movement can cancel the old leg before the work pulse.
                val gap = h.navigationNow!! + 1_000
                pulse(gap)
                h.phase() shouldBe CitizenPhase.WORKING
                h.owner.status(h.workerId) shouldBe "workers.status.guarding"
                guard.npc.location.point() shouldBe at
                h.routeTarget() shouldBe null
                changeHall(3)
                pulse(gap + 3_000)
                guard.cycle.failedAttempts shouldBe 0
                reads shouldBe journalReads
                h.world.chunkSnapshotCaptures shouldBe captures
                publishRoads()
                pulse(gap + 4_000)
                guard.patrolTarget shouldBe post
                for (tick in 1..200) {
                    h.navigate()
                    if (guard.npc.location.point() == post.point()) break
                }
                guard.npc.location.point() shouldBe post.point()
                val watch = h.navigationNow!!
                pulse(watch)
                guard.patrolTarget shouldBe null
                changeHall(2)
                pulse(watch + 1_000)
                changeHall(1)
                val due = watch + if (ending == "withdrawal") 3_000 else 6_000
                pulse(due - 1)
                h.phase() shouldBe CitizenPhase.WORKING
                if (ending == "withdrawal") { paid = false; publishRoads() }
                pulse(due)
                h.phase() shouldBe CitizenPhase.TO_WORK
                guard.cycle.failedAttempts shouldBe 0
                h.routeTarget() shouldBe null
                pulse(due + 1_000)
                h.routeTarget()?.point() shouldBe tower.entrance.point()
                for (tick in 1..220) {
                    h.navigate()
                    if (guard.npc.location.x > 12325.0) break
                }
                pulse(h.navigationNow!!)
                h.phase() shouldBe CitizenPhase.WORKING
                guard.npc.location.blockX shouldBe tower.entrance.x
                guard.cycle.failedAttempts shouldBe 0
                guard.nextRecoveryAt shouldBe null
                h.deliveries shouldBe 0
            }
        }
    }
})

// Auto5's gate is outside the watch radius. Only the paid approach climbs these three steps.
private fun ResidentRuntime.auto5Guard(): CivPlacementPlan {
    val street = (12304..12325).map { x -> CivPosition(x, 63 + (12320 - x).coerceIn(0, 3), 12986) }
    val start = street.last()
    val tower = CivBuilding(UUID(100, 3), BuildingType.GUARD_TOWER, 2, start.copy(y = 62), 0, "guardtower2",
        CivBox(CivPosition(12319, 62, 12987), CivPosition(12331, 82, 12998)), start,
        BuildingPhase.ACTIVE, control = CivPosition(12324, 63, 12994))
    val center = CivPosition(12275, 67, 12973)
    val far = CivPosition(12274, 66, 13001)
    val gate = CivBuilding(UUID(100, 4), BuildingType.GATE, 1, far, 0, "gate",
        CivBox(far, far.copy(x = 12278, y = 72, z = 13004)), far, BuildingPhase.ACTIVE, transit = listOf(far))
    val hall = city.buildings.first().copy(anchor = center, entrance = center, control = center.copy(z = 12971),
        bounds = CivBox(center.copy(z = 12967), center.copy(x = 12280, y = 73, z = 12972)))
    city = city.copy(center = center, radius = 128, buildings = listOf(hall, tower, gate),
        workers = listOf(city.workers.single().copy(assignment = tower.id)), inventory = CivInventory(CivStorageMode.PHYSICAL))
    val chunks = CitizenChunks.between(12270, 12960, 12340, 13014)
    for (x in chunks.minX..chunks.maxX) for (z in chunks.minZ..chunks.maxZ) world.loadChunk(x, z)
    for (p in street) for (z in p.z - 1..p.z + 1) {
        world.getBlockAt(p.x, p.y - 1, z).type = Material.COARSE_DIRT
        world.getBlockAt(p.x, p.y, z).type = Material.AIR
    }
    world.time = 6_000
    paper.server.getPlayer("ResidentViewer")!!.teleport(start.location(world).add(-4.0, 0.0, -3.0))
    background = true
    recreateResidents()
    return CivPlacementPlan(tower.id, city.id, city.worldId, tower.copy(phase = BuildingPhase.CONSTRUCTING),
        emptyList(), "a".repeat(64), CivTerraformPlan(CivBox(street.first().copy(y = 62), start.copy(y = 65)),
            emptyList(), street, 62, 0, 0))
}
