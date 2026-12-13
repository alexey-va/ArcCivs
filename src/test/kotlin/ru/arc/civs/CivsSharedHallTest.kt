package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Location
import org.bukkit.Material
import ru.arc.paper.npc.PacketNpcPose
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.math.abs

class CivsSharedHallTest : FunSpec({
    test("an exhausted hall stops scanning every second and retries with the live floor after a change") {
        residentRuntime { h ->
            val hall = h.city.buildings.single().copy(entrance = CivPosition(-1, 64, 1),
                bounds = CivBox(CivPosition(-7, 62, -7), CivPosition(2, 72, 0)))
            h.city = h.city.copy(buildings = listOf(hall), workers = h.city.workers.map { it.copy(homeId = hall.id) })
            val room = (-5..-3).flatMap { x -> (-5..-3).map { z -> CivPosition(x, 64, z) } }
            h.sleepingFloorSource = { CompletableFuture.completedFuture(CivSleepingFloorMask(room)) }
            for (x in -2..1) for (z in -2..1) h.world.loadChunk(x, z)
            for (p in room) h.world.getBlockAt(p.x, p.y, p.z).type = Material.STONE
            h.owner.pulse(2_000)
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, -.5, 64.0, 1.5))
            h.world.time = 13_000
            for (t in 3..37) h.owner.pulse(t * 1_000L)
            actor.shelter shouldBe null
            (actor.shelterSearchIndex in 45..108) shouldBe true
            for (p in room) h.world.getBlockAt(p.x, p.y, p.z).type = Material.AIR
            for (t in 38..62) h.owner.pulse(t * 1_000L)
            actor.shelterHome shouldBe hall.id
        }
    }

    for (assigned in listOf(true, false)) test("three adults fit on successive nights in a shared hall, assigned=$assigned") {
        residentRuntime(workerId = UUID(0, 1), server = CivsWorksiteServerFixture()) { h ->
            h.navigationSettings = h.navigationSettings.copy(entityCollisions = false)
            h.recreateResidents()
            for (x in -2..1) for (z in -2..1) h.world.loadChunk(x, z)
            val hall = h.city.buildings.single().copy(entrance = CivPosition(-1, 64, 1),
                bounds = CivBox(CivPosition(-21, 59, -17), CivPosition(2, 85, 0)))
            val workers = (1L..3L).map { CivWorker(UUID(0, it), "Guest$it", null, homeId = hall.id.takeIf { assigned }) }
            h.city = h.city.copy(buildings = listOf(hall), workers = workers)
            // Synthetic interior in authored entrance order. The central 3x3 can hold two side by side.
            val rows = listOf("#######.", "..#...#.", "..######", ".###.###", ".###.###")
            val room = rows.flatMapIndexed { dz, row -> row.indices.filter { row[it] == '#' }.map { dx ->
                CivPosition(-16 + dx, 64, -11 + dz)
            } }.sortedWith(compareBy({ abs(it.x - hall.entrance.x) + abs(it.z - hall.entrance.z) }, { it.x }, { it.z }))
            room.size shouldBe 27
            h.sleepingFloorSource = { CompletableFuture.completedFuture(CivSleepingFloorMask(room)) }
            repeat(4) { h.owner.pulse(2_000) }
            val residents = workers.map { h.actor(it.id) }
            repeat(4) { night ->
                for ((i, resident) in residents.withIndex()) resident.npc.teleport(Location(h.world, i - .5, 64.0, 1.5))
                // On the last evening a resident is already inside the hall, occupying the middle.
                if (night == 3) residents.first().npc.teleport(Location(h.world, -9.5, 64.0, -6.5))
                h.navigationNow = 3_000L + night * 60_000
                h.world.time = 13_000
                h.owner.pulse(requireNotNull(h.navigationNow))
                for (tick in 1..400) {
                    h.navigate()
                    if (tick % 10 == 0) h.owner.pulse(requireNotNull(h.navigationNow))
                    if (residents.all { it.sleeping }) break
                }
                residents.count { it.sleeping && it.shelterHome == hall.id } shouldBe 3
                val origins = residents.map { requireNotNull(it.sleepOrigin) }
                val occupied = residents.mapIndexed { i, resident ->
                    val pose = requireNotNull(resident.sleepPose)
                    citizenSleepRoom(room.toSet(), 64, origins[i], pose.bounds) shouldBe true
                    listOf(pose.bounds, citizenStandingBounds(origins[i], resident.npc.scale))
                }
                for (i in residents.indices) for (j in 0 until i)
                    occupied[i].any { a -> occupied[j].any { b -> a.overlaps(b) } } shouldBe false
                h.world.time = 1_000
                h.owner.pulse(requireNotNull(h.navigationNow) + 1_000)
                residents.map { it.npc.location.point() } shouldBe origins.map { it.point() }
                residents.all { it.npc.pose == PacketNpcPose.STANDING } shouldBe true
            }
            h.deliveries shouldBe 0
            h.unloads shouldBe 0
        }
    }
})
