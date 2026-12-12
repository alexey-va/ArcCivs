package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import org.bukkit.Bukkit
import org.bukkit.Location
import java.util.UUID

class CivsResidentPulseDistributionTest : FunSpec({
    test("the service uses every spare tick and keeps the original five-tick handoffs and deadlines") {
        serviceScenario(empty = true) { h ->
            h.start()
            val groups = mutableListOf<Int>()
            val handoffs = mutableListOf<Int>()
            val deadlines = mutableListOf<Int>()
            var tick = 0
            val viewers = listOf(CitizenViewer(h.player.world.uid, h.player.location.point()))
            every { h.citizens.advanceNavigationFrame() } returns viewers
            every { h.citizens.pulseResidentGroup(any(), refEq(viewers)) } answers { groups += tick }
            every { h.citizens.pulseFieldWork(any()) } answers { handoffs += tick }
            every { h.citizens.pulse(any()) } answers { deadlines += tick }
            repeat(40) {
                tick++
                h.paper.performTicks(1)
            }
            groups shouldBe (1..40).filterNot { it in handoffs }
            handoffs.size shouldBe 8
            handoffs.zipWithNext { a, b -> b - a }.toSet() shouldBe setOf(5)
            deadlines.size shouldBe 2
            handoffs.containsAll(deadlines) shouldBe true
        }
    }

    test("every resident receives exactly one ordinary plan and equipment update across the sixteen ticks") {
        residentRuntime { h ->
            val residents = waitingResidents(h, 29)
            val planned = mutableListOf<UUID>()
            val equipped = mutableListOf<Pair<UUID, String>>()
            h.courierProvider = { _, worker -> planned += worker.id; null }
            for (worker in residents) {
                val npc = h.actor(worker.id).npc
                every { npc.sceneLabel = any() } answers { equipped += worker.id to firstArg<String>() }
            }
            fun actions(run: () -> Unit): List<UUID> {
                planned.clear()
                equipped.clear()
                run()
                planned shouldBe equipped.map { it.first }
                return planned.toList()
            }
            fun round(start: Long): List<List<UUID>> {
                val groups = mutableListOf<List<UUID>>()
                for (tick in 1..20) {
                    val at = start + 50 * tick
                    if (tick % 5 == 0) actions { h.owner.pulseFieldWork(at) } shouldBe emptyList()
                    else groups += actions { h.owner.pulseResidentGroup(at) }
                }
                actions { h.owner.pulse(start + 1_000) } shouldBe emptyList()
                return groups
            }
            val first = round(20_000L)
            first.map { it.size }.sorted() shouldBe List(3) { 1 } + List(13) { 2 }
            first.flatten().toSet() shouldBe residents.map { it.id }.toSet()
            round(21_000L).map { it.toSet() } shouldBe first.map { it.toSet() }

            val alreadyUpdated = actions { h.owner.pulseResidentGroup(22_050L) }
            val remainder = actions { h.owner.pulse(23_000L) }
            alreadyUpdated.size shouldBe first.first().size
            remainder.size shouldBe residents.size - alreadyUpdated.size
            (alreadyUpdated + remainder).toSet() shouldBe residents.map { it.id }.toSet()
            actions { h.owner.pulse(24_000L) }.size shouldBe residents.size
        }
    }

    test("small rosters keep their original spaced updates and can walk on their first ordinary turn") {
        for (count in 1..4) residentRuntime { h ->
            val residents = waitingResidents(h, count, BuildingType.BUILDER_HUT)
            for (worker in residents) {
                val actor = h.actor(worker.id)
                actor.route?.motion?.cancel()
                actor.route = null
                actor.wander.finish(9_999L, arrived = true, resumeImmediately = true)
            }
            val turns = mutableListOf<Int>()
            for (tick in (1..20).filter { it % 5 != 0 }) {
                val at = 10_000L + 50 * tick
                val before = residents.count { h.actor(it.id).route != null || !h.actor(it.id).wander.ready(at) }
                h.owner.pulseResidentGroup(at)
                val after = residents.count { h.actor(it.id).route != null || !h.actor(it.id).wander.ready(at) }
                if (before != after) turns += tick
            }
            turns shouldBe listOf(4, 9, 14, 19).take(count)
        }
    }

    test("each of sixteen groups can walk and look for company without exceeding the shared budgets") {
        residentRuntime { h ->
            val residents = waitingResidents(h, 32, BuildingType.BUILDER_HUT)
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 20.5, 64.0, .5))
            val searched = mutableSetOf<UUID>()
            val campSearches = IntArray(16)
            val walks = IntArray(16)
            repeat(16) { round ->
                // An empty fire search cools down for 100 server ticks; start each round with real fresh demand.
                h.paper.performTicks(101)
                val now = 20_000L + 6_000L * round
                for (worker in residents) {
                    val actor = h.actor(worker.id)
                    actor.route?.motion?.cancel()
                    actor.route = null
                    actor.wander.finish(now - 1, arrived = true, resumeImmediately = true)
                }
                val tick = Bukkit.getCurrentTick()
                fun ready() = residents.filter { h.actor(it.id).social.available(tick, 0, false) }.map { it.id }.toSet()
                fun walkers(at: Long) = residents.filter { worker ->
                    val actor = h.actor(worker.id)
                    actor.route != null || !actor.wander.ready(at)
                }.map { it.id }.toSet()
                val before = ready()
                for ((group, tickInRound) in (1..19).filter { it % 5 != 0 }.withIndex()) {
                    val at = now + 50L * tickInRound
                    val waiting = ready()
                    val walking = walkers(at)
                    h.owner.pulseResidentGroup(at)
                    val admitted = waiting - ready()
                    searched += admitted
                    campSearches[group] += admitted.size
                    walks[group] += (walkers(at) - walking).size
                }
                (before - ready()).size shouldBe 2
                walkers(now + 950).size shouldBe 8
                h.owner.pulse(now + 1_000)
                h.clearRecordedCalls()
            }
            searched shouldBe residents.map { it.id }.toSet()
            campSearches.toList() shouldBe List(16) { 2 }
            walks.toList() shouldBe List(16) { 8 }
        }
    }

    test("ground searches reach both waiting couriers in every group within the shared allowance") {
        residentRuntime { h ->
            val residents = waitingResidents(h, 32)
            h.collectionEnabled = true
            val searched = mutableSetOf<UUID>()
            repeat(16) { round ->
                val now = 20_000L + 1_000L * round
                val before = residents.associate { it.id to h.actor(it.id).collectionRetryAt }
                for (tick in 1..20) {
                    val at = now + 50L * tick
                    if (tick % 5 == 0) h.owner.pulseFieldWork(at) else h.owner.pulseResidentGroup(at)
                }
                h.owner.pulse(now + 1_000)
                val attempted = residents.filter { h.actor(it.id).collectionRetryAt != before[it.id] }
                attempted.size shouldBe 2
                searched += attempted.map { it.id }
                h.clearRecordedCalls()
            }
            searched.size shouldBe residents.size
        }
    }

    test("unused searches cannot starve a sparse group while earlier residents alternate empty searches") {
        residentRuntime { h ->
            val residents = waitingResidents(h, 16)
            // These residents occupy groups 0, 1, 2, 3 and 5 in the normal admission order.
            val eligible = listOf(4, 8, 12, 0, 9).map { residents[it].id }
            residents.filterNot { it.id in eligible }.forEach { h.actor(it.id).collectionRetryAt = Long.MAX_VALUE }
            h.collectionEnabled = true
            repeat(2) { rotation ->
                val searches = eligible.associateWith { 0 }.toMutableMap()
                repeat(16) { round ->
                    val now = 20_000L + 1_000L * (rotation * 16 + round)
                    val before = residents.associate { it.id to h.actor(it.id).collectionRetryAt }
                    for (tick in 1..20) {
                        val at = now + 50L * tick
                        if (tick % 5 == 0) h.owner.pulseFieldWork(at) else h.owner.pulseResidentGroup(at)
                    }
                    h.owner.pulse(now + 1_000)
                    val attempted = residents.filter { h.actor(it.id).collectionRetryAt != before[it.id] }
                    (attempted.size <= 2) shouldBe true
                    for (worker in attempted) searches[worker.id] = searches.getValue(worker.id) + 1
                    h.clearRecordedCalls()
                }
                // A sparse roster can reuse the other credit instead of waiting for an empty group.
                (searches.values.sum() >= 16) shouldBe true
                eligible.indices.filter { searches.getValue(eligible[it]) == 0 } shouldBe emptyList()
            }
        }
    }

    test("busy camp searches cannot skip a builder on the next sparse ground search") {
        residentRuntime { h ->
            val residents = waitingResidents(h, 32, BuildingType.BUILDER_HUT)
            h.paper.server.onlinePlayers.single().teleport(Location(h.world, 20.5, 64.0, .5))
            val eligible = listOf(4, 20, 8, 24).map { residents[it].id }
            residents.filterNot { it.id in eligible }.forEach { h.actor(it.id).collectionRetryAt = Long.MAX_VALUE }
            h.collectionEnabled = true
            val searched = mutableSetOf<UUID>()
            val visited = mutableSetOf<UUID>()
            repeat(32) { round ->
                h.paper.performTicks(101)
                val now = 20_000L + 1_000L * round
                for (worker in residents) {
                    val actor = h.actor(worker.id)
                    actor.route?.motion?.cancel()
                    actor.route = null
                    actor.wander.finish(now - 1, arrived = true, resumeImmediately = true)
                }
                val before = residents.associate { it.id to h.actor(it.id).collectionRetryAt }
                val at = Bukkit.getCurrentTick()
                fun ready() = residents.filter { h.actor(it.id).social.available(at, 0, false) }.map { it.id }.toSet()
                val waiting = ready()
                for (tick in 1..19) if (tick % 5 != 0) h.owner.pulseResidentGroup(now + 50L * tick)
                val camp = waiting - ready()
                camp.size shouldBe 2
                visited += camp
                h.owner.pulse(now + 1_000)
                val attempted = residents.filter { h.actor(it.id).collectionRetryAt != before[it.id] }
                (attempted.size <= 2) shouldBe true
                searched += attempted.map { it.id }
                h.clearRecordedCalls()
            }
            visited.size shouldBe residents.size
            eligible.indices.filter { eligible[it] !in searched } shouldBe emptyList()
        }
    }

    test("a late waiting courier gets the real pickup after the first groups find nothing") {
        residentRuntime { h ->
            val residents = waitingResidents(h, 16)
            val lastGroup = residents[3]
            val point = Location(h.world, -6.5, 64.0, .5)
            h.actor(lastGroup.id).npc.teleport(point)
            val item = h.groundAt(point)
            h.collectionEnabled = true
            repeat(8) { round ->
                val now = 20_000L + 1_000L * round
                for (tick in 1..20) {
                    val at = now + 50L * tick
                    if (tick % 5 == 0) h.owner.pulseFieldWork(at) else h.owner.pulseResidentGroup(at)
                }
                h.owner.pulse(now + 1_000)
            }
            h.groundRequests shouldBe listOf(listOf(item.uniqueId))
        }
    }

    test("a group uses the current roster and cancels a retired actor before its turn") {
        residentRuntime { h ->
            val residents = waitingResidents(h)
            val updates = mutableListOf<Pair<UUID, String>>()
            h.courierProvider = { _, worker -> updates += worker.id to worker.name; null }
            h.owner.pulseResidentGroup(10_200L)
            val early = updates.map { it.first }.toSet()
            val later = residents.filter { it.id !in early }
            val retired = later[0]
            val renamed = later[1]
            val oldNpc = h.actor(retired.id).npc
            val previous = h.city
            h.city = previous.copy(workers = previous.workers.asReversed().filter { it.id != retired.id }
                .map { if (it.id == renamed.id) it.copy(name = "Updated") else it })
            h.owner.retireRemovedResidents(previous, h.city)
            oldNpc.isValid shouldBe false
            h.owner.activeCount() shouldBe 7
            h.owner.pulseResidentGroup(10_450L)
            h.owner.pulseResidentGroup(10_700L)
            h.owner.pulse(11_000L)
            updates.map { it.first }.toSet() shouldBe h.city.workers.map { it.id }.toSet()
            updates.size shouldBe 7
            updates.single { it.first == renamed.id }.second shouldBe "Updated"
            val current = h.city
            h.owner.retireRemovedResidents(current, null)
            h.owner.activeCount() shouldBe 0
            updates.clear()
            h.owner.pulseResidentGroup(11_200L)
            updates shouldBe emptyList()
        }
    }
})

private fun waitingResidents(h: ResidentRuntime, count: Int = 8, type: BuildingType = BuildingType.WAREHOUSE): List<CivWorker> {
    h.world.time = 6_000L
    val workplace = h.assignFarm().copy(type = type, schematicId = if (type == BuildingType.BUILDER_HUT) "builder1" else "warehouse1",
        production = null)
    val first = h.city.workers.single()
    val residents = listOf(first) + (2..count).map { first.copy(id = UUID.randomUUID(), name = "Courier $it") }
    h.city = h.city.copy(buildings = h.city.buildings.map { if (it.id == workplace.id) workplace else it }, workers = residents)
    for ((index, worker) in residents.withIndex()) {
        val point = Location(h.world, 14.5 + 3 * (index % 4), 64.0, -4.5 + 3 * (index / 4))
        h.owner.requestAdmissionAt(h.city.id, worker.id, point)
    }
    // Drain admission batches at a fixed time so leisure cannot spend the window under test during setup.
    repeat(count / 2 + 3) {
        h.owner.pulse(1_000L)
        h.clearRecordedCalls()
    }
    h.owner.activeCount() shouldBe residents.size
    return residents
}
