package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.verify
import org.bukkit.Material
import ru.arc.paper.npc.PacketNpcPose
import java.util.UUID

class CivsCitizenStreetSceneTest : FunSpec({
    test("a child ducks then looks up before waving once without moving or earning work") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            val actor = h.preparePasserby(child = true)
            val before = h.city
            val moves = h.teleports
            h.owner.pulse(2_000)
            actor.streetScene?.action shouldBe CitizenStreetAction.PEEKABOO
            repeat(3) { beat ->
                repeat(20) { h.navigate() }
                h.owner.pulse(3_000L + beat * 1_000)
                h.owner.pulse(3_000L + beat * 1_000)
                actor.npc.pose shouldBe if (beat == 0) PacketNpcPose.CROUCHING else PacketNpcPose.STANDING
                h.gestures.getOrDefault(h.workerId, 0) shouldBe if (beat == 2) 1 else 0
                actor.route shouldBe null
            }
            (actor.npc.pitch < 0f) shouldBe true
            h.teleports shouldBe moves
            h.city shouldBe before
            h.deliveries shouldBe 0
            repeat(20) { h.navigate() }
            h.owner.pulse(6_000)
            h.gestures[h.workerId] shouldBe 1
            actor.streetScene shouldBe null
            actor.lookYaw shouldBe null
        }
    }

    for ((child, phase, line) in listOf(
        Triple(false, BuildingPhase.SITE, null),
        Triple(false, BuildingPhase.ACTIVE, "workers.street-park"),
        Triple(true, BuildingPhase.ACTIVE, "workers.street-park-child"),
    )) {
        test("a passing wave keeps its route and only mentions a finished park (child=$child, park=$phase)") {
            residentRuntime(workerId = UUID(0, 42)) { h ->
                val actor = h.actor()
                val point = CivPosition(4, 64, 0)
                val park = CivBuilding(UUID.randomUUID(), BuildingType.DECORATION, 1, point, 0, CivsParks.SMALL_PARK,
                    CivBox(point, point.copy(x = 6, y = 67, z = 2)), point, phase)
                h.city = h.city.copy(buildings = h.city.buildings + park,
                    workers = h.city.workers.map { if (child) it.copy(childMinutes = 1) else it })
                h.navigationNow = 2_000
                h.owner.pulse(2_000)
                h.navigationNow = 3_000
                h.owner.pulse(3_000)
                for (step in 1..40) {
                    h.navigate()
                    if (citizenObservedTravelStatus("wandering", actor.route) == "wandering") break
                }
                val route = requireNotNull(actor.route)
                route.wanderWalk?.continuous shouldBe true
                val at = actor.npc.location
                val ahead = at.direction.setY(0).normalize().multiply(3)
                h.paper.server.onlinePlayers.single().teleport(at.clone().add(ahead))
                actor.nextStreetTick = null
                repeat(2) { h.owner.pulse(requireNotNull(h.navigationNow)) }
                verify(exactly = 1) { actor.npc.swingOffHand() }
                h.owner.hologramSnapshots().single().speech shouldBe line
                actor.streetScene shouldBe null
                actor.route shouldBe route
                actor.npc.location shouldBe at
                repeat(6) { h.navigate() }
                (actor.npc.location.distanceSquared(at) > .01) shouldBe true
                h.paper.performTicks(CITIZEN_BUBBLE_TICKS.toLong())
                h.owner.hologramSnapshots().single().speech shouldBe null
            }
        }
    }

    test("shelter at night interrupts a hiding child before the next gesture") {
        residentRuntime { h ->
            val actor = h.preparePasserby(child = true)
            h.owner.pulse(2_000)
            h.paper.performTicks(20)
            h.owner.pulse(3_000)
            actor.npc.pose shouldBe PacketNpcPose.CROUCHING
            h.world.time = 12_000
            h.owner.pulse(3_010)
            actor.streetScene shouldBe null
            (actor.npc.pose == PacketNpcPose.CROUCHING) shouldBe false
            h.gestures.getOrDefault(h.workerId, 0) shouldBe 0
        }
    }

    test("a child returns to standing when a spectator leaves during the hiding beat") {
        residentRuntime { h ->
            val actor = h.preparePasserby(child = true)
            h.owner.pulse(2_000)
            h.paper.performTicks(20)
            h.owner.pulse(3_000)
            actor.npc.pose shouldBe PacketNpcPose.CROUCHING
            h.paper.server.onlinePlayers.single().teleport(actor.npc.location.add(10.0, 0.0, 0.0))
            h.owner.pulse(3_001)
            actor.npc.pose shouldBe PacketNpcPose.STANDING
            actor.streetScene shouldBe null
            actor.lookYaw shouldBe null
        }
    }

    test("a roofed adult beckons once to a passerby exposed to rain and stops when the rain clears") {
        residentRuntime { h ->
            val actor = h.preparePasserby()
            val at = actor.npc.location
            h.world.getBlockAt(at.blockX, at.blockY + 3, at.blockZ).type = Material.OAK_PLANKS
            h.world.setStorm(true)
            h.owner.pulse(2_000)
            actor.streetScene?.action shouldBe CitizenStreetAction.RAIN
            actor.idleRemark shouldBe null
            h.paper.performTicks(20)
            h.owner.pulse(3_000)
            h.owner.pulseFieldWork(3_000)
            verify(exactly = 1) { actor.npc.swingOffHand() }
            h.owner.hologramSnapshots().single().speech shouldBe "workers.street-rain"
            h.world.setStorm(false)
            h.owner.pulse(3_010)
            actor.streetScene shouldBe null
            h.owner.hologramSnapshots().single().speech shouldBe null
        }
    }

    test("a wall blocks the sightline and hunger takes precedence") {
        residentRuntime { h ->
            val actor = h.preparePasserby()
            val wall = actor.npc.location.add(0.0, 1.0, 1.0).block
            wall.type = Material.STONE
            h.owner.pulse(2_000)
            actor.streetScene shouldBe null
            wall.type = Material.AIR
            h.paper.performTicks(81)
            h.city = h.city.copy(workers = listOf(h.city.workers.single().copy(hunger = 14)))
            h.owner.pulse(6_050)
            actor.streetScene shouldBe null
        }
    }

    test("the daylight gesture changes with the hour and ends at shelter time") {
        citizenStreetAction(false, false, 2_499) shouldBe CitizenStreetAction.MORNING
        citizenStreetAction(false, false, 2_500) shouldBe CitizenStreetAction.WAVE
        citizenStreetAction(false, false, 10_000) shouldBe CitizenStreetAction.SUNSET
        citizenStreetAction(false, true, 11_999) shouldBe CitizenStreetAction.RAIN
        citizenStreetAction(true, false, 12_000) shouldBe null
        citizenStreetAction(false, true, 23_000) shouldBe null
        citizenStreetAction(false, false, 23_001) shouldBe CitizenStreetAction.MORNING
    }
})

private fun ResidentRuntime.preparePasserby(child: Boolean = false): CitizenActor {
    val actor = actor()
    if (child) city = city.copy(workers = listOf(city.workers.single().copy(childMinutes = 1)))
    paper.server.onlinePlayers.single().teleport(actor.npc.location.add(0.0, 0.0, 3.0))
    navigationNow = 2_000
    actor.nextStreetTick = null
    return actor
}
