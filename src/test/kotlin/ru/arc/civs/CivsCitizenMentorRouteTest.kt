package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID
import java.util.concurrent.CompletableFuture

class CivsCitizenMentorRouteTest : FunSpec({
    for (failure in listOf("no-path", "blocked target")) {
        test("a lesson with $failure is retired in an unseen town without credit or immediate resubmission") {
            residentRuntime { h ->
                val child = h.learningChild()
                val route = requireNotNull(child.route)
                if (failure == "no-path") {
                    route.motion.planningFailed("no-path")
                    h.navigate(0)
                    route.completion?.cancelReason shouldBe "no-path"
                } else {
                    route.motion.cancel()
                    child.route = null
                    route.target.block.type = Material.STONE
                }
                h.owner.pulse(4_000)
                child.mentorVisit shouldBe null
                child.route shouldBe null
                h.owner.pulse(5_000)
                child.route shouldBe null
                h.city.workers.single { it.id == child.workerId }.life?.education shouldBe null
                h.deliveries shouldBe 0
            }
        }
    }

    for (change in listOf("age", "teacher")) {
        test("a change of $change releases the child's lesson route even without a viewer") {
            residentRuntime { h ->
                val child = h.learningChild()
                val route = requireNotNull(child.route)
                h.city = h.city.copy(workers = if (change == "teacher") h.city.workers.filterNot { it.id == h.workerId }
                    else h.city.workers.map { if (it.id != child.workerId) it else it.copy(childMinutes = 16) })
                h.owner.pulse(4_000)
                child.mentorVisit shouldBe null
                child.route shouldBe null
                route.motion.searching shouldBe false
                h.deliveries shouldBe 0
            }
        }
    }

    test("expiring an old lesson cannot cancel a different route to the same block") {
        residentRuntime { h ->
            val child = h.learningChild()
            val old = requireNotNull(child.route)
            old.motion.cancel()
            val replacement = CitizenRoute(old.from, old.target, old.chunks, 4_000, 60_000, old.allowedBuildings,
                old.motion.replan(child.npc.location, emptyList()), null, old.authored.copy(), idleAnchor = old.authored.copy())
            child.route = replacement
            h.owner.pulse(34_000)
            child.mentorVisit shouldBe null
            child.route shouldBe replacement
            replacement.motion.searching shouldBe true
        }
    }

    test("a pending lesson keeps its four-second proof until the receipt is drained") {
        residentRuntime { h ->
            val child = h.learningChild()
            val visit = requireNotNull(child.mentorVisit)
            h.owner.status(child.workerId) shouldBe "workers.status.route-searching"
            child.npc.teleport(visit.target.location(h.world))
            val receipt = CompletableFuture<Settlement>()
            val proofs = mutableListOf<CivResidentLessonProof>()
            h.finishResidentLesson = { _, proof -> proofs += proof; receipt }
            for (now in 4_000L..7_000L step 1_000L) h.owner.pulse(now)
            h.owner.status(child.workerId) shouldBe "workers.status.learning"
            proofs.size shouldBe 0
            h.owner.pulse(8_000)
            h.owner.pulse(9_000)
            child.mentorVisit shouldBe visit
            h.owner.validateResidentLesson(h.city.id, proofs.single())
            h.city = CivsResidentLife.finishLesson(h.city, proofs.single())
            receipt.complete(h.city)
            h.owner.pulse(10_000)
            child.mentorVisit shouldBe null
            h.city.workers.single { it.id == child.workerId }.life?.education shouldBe mapOf("LIBRARY" to 1L)
            h.deliveries shouldBe 0
        }
    }
})

private fun ResidentRuntime.learningChild(): CitizenActor {
    navigationNow = 2_000
    holdNavigation = true
    background = true
    paper.server.onlinePlayers.single().teleport(Location(world, 1_000.5, 64.0, .5))
    val childId = UUID.randomUUID()
    val hall = city.buildings.first().copy(level = 3)
    val library = CivBuilding(UUID.randomUUID(), BuildingType.LIBRARY, 1, CivPosition(11, 64, 0), 0,
        "library1", CivBox(CivPosition(9, 63, -2), CivPosition(14, 68, 2)),
        CivPosition(11, 64, -3), BuildingPhase.ACTIVE, control = CivPosition(10, 64, 0))
    world.getBlockAt(10, 64, 0).type = Material.BARREL
    city = CivsRules.validate(city.copy(inventory = CivInventory(CivStorageMode.VIRTUAL),
        buildings = listOf(hall, library), workers = city.workers.map { it.copy(assignment = library.id,
            nextDeliveryAt = 1, homeId = hall.id, skills = mapOf("LIBRARY" to 10L)) } +
            CivWorker(childId, "Child", null, homeId = hall.id, childMinutes = 15,
                parentIds = setOf(workerId, UUID.randomUUID()), life = CivResidentLife(awakeMinutes = 15))))
    owner.pulse(2_000)
    val child = actor(childId)
    actor().npc.teleport(Location(world, 12.5, 64.0, .5))
    child.npc.teleport(Location(world, 5.5, 64.0, .5))
    owner.residentLifeEnabled = true
    navigationNow = 3_000
    owner.pulse(3_000)
    requireNotNull(child.route).idleAnchor shouldBe requireNotNull(child.mentorVisit).target
    return child
}
