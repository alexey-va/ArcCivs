package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import java.util.UUID

class CivsCitizenGuardPatrolTest : FunSpec({
    test("Auto2 guard on its only gate post waits past the recovery deadline without moving") {
        residentRuntime(workerId = UUID(0, 251366284)) { h ->
            h.admitGateGuard(gatePost)
            repeat(20) { h.navigate() }
            h.owner.pulse(2_500)
            h.navigate(59_000)
            h.owner.pulse(61_500)
            repeat(4) { h.navigate() }
            h.actor().npc.location.point() shouldBe gatePost.point()
            h.teleports shouldBe 0
            h.routeTarget() shouldBe null
            h.actor().patrolTarget shouldBe null
            h.actor().nextRecoveryAt shouldBe null
            h.owner.status(h.workerId) shouldBe "workers.status.guarding"
            h.phase() shouldBe CitizenPhase.IDLE
            h.deliveries shouldBe 0
        }
    }

    test("Auto2 guard walks back to its post after a long watch without inheriting the last trip's deadline") {
        residentRuntime(workerId = UUID(0, 251366284)) { h ->
            val start = gatePost.copy(x = 12309, z = 8371)
            h.admitGateGuard(start)
            val actor = h.actor()
            fun walkToPost() {
                actor.patrolTarget shouldBe gatePost
                repeat(60) {
                    val previous = actor.npc.location
                    h.navigate()
                    (actor.npc.location.distance(previous) <= .172001) shouldBe true
                }
                h.owner.pulse(h.navigationNow!!)
                actor.npc.location.point() shouldBe gatePost.point()
                actor.nextRecoveryAt shouldBe null
                h.routeTarget() shouldBe null
                h.owner.status(h.workerId) shouldBe "workers.status.guarding"
                actor.patrolAfter shouldBe h.navigationNow!! + 3_000
            }
            walkToPost()
            h.navigate(70_000)
            h.owner.pulse(h.navigationNow!!)
            h.routeTarget() shouldBe null
            actor.npc.teleport(start.location(h.world))
            h.navigate(5_000)
            h.owner.pulse(h.navigationNow!!)
            walkToPost()
            h.deliveries shouldBe 0
        }
    }

    test("Auto2 guard stops before a new construction site on the way to an unchanged gate post") {
        residentRuntime(workerId = UUID(0, 251366284)) { h ->
            val start = gatePost.copy(x = 12309, z = 8371)
            h.admitGateGuard(start)
            val actor = h.actor()
            h.phase() shouldBe CitizenPhase.IDLE
            actor.patrolTarget shouldBe gatePost
            val previous = h.city
            val path = CivPosition(12310, 92, 8371)
            val site = previous.buildings.first { it.type == BuildingType.GUARD_TOWER }.copy(
                id = UUID(100, 999), type = BuildingType.WAREHOUSE, phase = BuildingPhase.CONSTRUCTING,
                anchor = path, entrance = path, control = null, bounds = CivBox(path.copy(z = 8370), path.copy(y = 95, z = 8373)))
            val closed = previous.copy(buildings = previous.buildings + site)
            h.city = closed
            h.owner.cityPublished(previous, closed)
            val territory = CivRouteTerritory(closed)
            fun pulse() {
                h.navigationNow = h.navigationNow!! + 1_000
                h.owner.pulse(h.navigationNow!!)
            }
            h.navigate()
            actor.npc.location.point() shouldBe start.point()
            h.routeTarget() shouldBe null
            pulse()
            repeat(59) {
                h.navigate()
                val at = actor.npc.location
                territory.allows(at.blockX, at.blockY, at.blockZ, emptySet(), null) shouldBe true
            }
            h.teleports shouldBe 0
            h.city = previous
            h.owner.cityPublished(closed, previous)
            h.navigate()
            pulse()
            repeat(60) {
                val from = actor.npc.location
                h.navigate()
                (actor.npc.location.distance(from) <= .172001) shouldBe true
            }
            actor.npc.location.point() shouldBe gatePost.point()
            actor.nextRecoveryAt shouldBe null
        }
    }

    test("Auto2 guard starts for a new gate post when the watch interval expires") {
        residentRuntime(workerId = UUID(0, 251366284)) { h ->
            h.admitGateGuard(gatePost)
            val next = gatePost.copy(x = 12316)
            h.city = h.city.copy(buildings = h.city.buildings.map {
                if (it.type == BuildingType.GATE) it.copy(transit = listOf(next)) else it
            })
            h.navigate(4_999)
            h.owner.pulse(6_499)
            h.routeTarget() shouldBe null
            h.navigate(1)
            h.owner.pulse(6_500)
            h.actor().patrolTarget shouldBe next
            h.routeTarget()?.point() shouldBe next.point()
            h.actor().nextRecoveryAt shouldBe null
        }
    }

    for (paid in listOf(false, true)) test("Auto4 guard uses its retained tower approach only when paid=$paid") {
        val guardId = UUID.fromString("5cd4db03-2451-4fa7-9920-55e737dced8e")
        residentRuntime(workerId = guardId) { h ->
            val entrance = CivPosition(12582, 64, 10325)
            val approach = buildList {
                for (x in 12562..12564) add(CivPosition(x, 68, 10350))
                for (x in 12565..12577) add(CivPosition(x, 69, 10350))
                for (z in 10349 downTo 10348) add(CivPosition(12577, 69, z))
                for (z in 10347 downTo 10344) add(CivPosition(12577, 68, z))
                for (z in 10343 downTo 10341) add(CivPosition(12577, 67, z))
                for (z in 10340 downTo 10329) add(CivPosition(12577, 66, z))
                for (x in 12578..12580) add(CivPosition(x, 66, 10329))
                add(CivPosition(12580, 66, 10328))
                add(CivPosition(12580, 65, 10327))
                for (x in 12580..12582) add(CivPosition(x, 64, 10326))
                add(entrance)
            }
            val tower = CivBuilding(UUID.fromString("2bb6b23a-9ebf-34b8-953c-7c2828afade0"), BuildingType.GUARD_TOWER, 2,
                CivPosition(12582, 63, 10325), 180, "guardtower2", CivBox(CivPosition(12577, 62, 10313),
                    CivPosition(12587, 81, 10324)), entrance, BuildingPhase.ACTIVE, control = CivPosition(12581, 64, 10317))
            val gate = CivBuilding(UUID.fromString("2bcbf540-d238-31c5-adb5-57977f2af411"), BuildingType.GATE, 1,
                CivPosition(12563, 68, 10362), 0, "retained-gate", CivBox(CivPosition(12560, 68, 10362), CivPosition(12564, 73, 10366)),
                CivPosition(12563, 69, 10361), BuildingPhase.ACTIVE,
                transit = listOf(CivPosition(12560, 69, 10362), CivPosition(12562, 69, 10364), CivPosition(12564, 69, 10366)))
            val hall = h.city.buildings.first().copy(level = 2, anchor = CivPosition(12562, 67, 10350), entrance = approach.first(),
                bounds = CivBox(CivPosition(12550, 63, 10329), CivPosition(12575, 85, 10349)), control = CivPosition(12566, 68, 10340))
            h.city = h.city.copy(center = CivPosition(12563, 68, 10349), radius = 128, buildings = listOf(hall, tower, gate),
                workers = listOf(h.city.workers.single().copy(assignment = tower.id)), inventory = CivInventory(CivStorageMode.PHYSICAL))
            val journal = CivPlacementPlan(tower.id, h.city.id, h.city.worldId, tower.copy(phase = BuildingPhase.CONSTRUCTING),
                emptyList(), "a".repeat(64), CivTerraformPlan(CivBox(CivPosition(12562, 63, 10325), CivPosition(12582, 68, 10350)),
                    emptyList(), approach, 63, 0, 0))
            val access = CivAutonomousAccess.from(h.city, if (paid) listOf(journal) else emptyList())
            access.routes[tower.id] shouldBe if (paid) approach else null
            val roads = CivsPaths.RetainedRoads.from(h.city, access)
            val chunks = CitizenChunks.between(12545, 10310, 12599, 10367)
            for (x in chunks.minX..chunks.maxX) for (z in chunks.minZ..chunks.maxZ) h.world.loadChunk(x, z)
            for (feet in approach) h.world.getBlockAt(feet.x, feet.y - 1, feet.z).type = Material.DIRT_PATH
            h.world.time = 6000
            val start = entrance.location(h.world).add(0.0, -.0625, 0.0)
            h.paper.server.getPlayer("ResidentViewer")!!.teleport(start.clone().add(2.0, 0.0, 0.0))
            h.background = true
            h.recreateResidents()
            val frame = CivSettlementWorkFrame(h.city, CivResidentReadFrame(), CivSettlementSupplyRead.EMPTY, roads, CivRouteTerritory(h.city))
            h.owner.settlementFrames = { frame }
            h.owner.requestAdmissionAt(h.city.id, guardId, entrance.location(h.world))
            h.navigationNow = 1_500
            h.owner.pulse(1_500)
            withClue(h.owner.debug(h.city.id, guardId)) { h.owner.activeCount() shouldBe 1 }
            val actor = h.owner.collisionActors().single()
            actor.teleport(start)
            h.navigationNow = 2_000
            h.owner.pulse(2_000)
            h.phase() shouldBe CitizenPhase.WORKING
            for (now in listOf(3_000L, 9_000L, 15_000L)) {
                if (h.routeTarget() != null) break
                h.navigationNow = now
                h.owner.pulse(now)
            }
            if (paid) {
                val target = requireNotNull(h.routeTarget())
                val position = CivPosition(target.blockX, target.blockY, target.blockZ)
                (position in listOf(CivPosition(12578, 66, 10329), CivPosition(12577, 66, 10335))) shouldBe true
                for (tick in 1..250) {
                    val previous = actor.location
                    h.navigate()
                    (actor.location.distance(previous) <= .172001) shouldBe true
                    if (actor.location.distanceSquared(start) >= 4.0) break
                }
                (actor.location.distanceSquared(start) >= 4.0) shouldBe true
                (requireNotNull(h.routeProgress(guardId)) >= 1.5) shouldBe true
                h.owner.status(guardId) shouldBe "workers.status.patrolling"
                h.deliveries shouldBe 0
            } else {
                h.routeTarget() shouldBe null
                h.owner.status(guardId) shouldBe "workers.status.guarding"
            }
        }
    }
})

private val gatePost = CivPosition(12312, 92, 8370)

private fun ResidentRuntime.admitGateGuard(start: CivPosition) {
    val entrance = CivPosition(12317, 88, 8339)
    // Only the first of the three sampled transit cells is within 32 blocks of the tower.
    val transit = buildList {
        for (z in 8370..8374) for (x in 12312..12316) {
            if (z in 8371..8373 || x == 12312 || x == 12316) add(CivPosition(x, 92, z))
        }
    }
    val gate = CivBuilding(UUID(100, 2), BuildingType.GATE, 1, gatePost.copy(y = 91), 0, "gate",
        CivBox(gatePost.copy(y = 91), CivPosition(12316, 96, 8374)), CivPosition(12311, 91, 8370),
        BuildingPhase.ACTIVE, transit = transit)
    val tower = CivBuilding(UUID(100, 3), BuildingType.GUARD_TOWER, 2, entrance.copy(y = 87), 0, "guardtower2",
        CivBox(CivPosition(12311, 82, 8325), CivPosition(12323, 111, 8338)), entrance, BuildingPhase.ACTIVE,
        control = CivPosition(12318, 88, 8338))
    val center = CivPosition(12259, 93, 8365)
    val hall = city.buildings.first().copy(level = 2, anchor = center, entrance = center,
        bounds = CivBox(center.copy(z = 8352), center.copy(x = 12265, y = 98, z = 8364)), control = center.copy(z = 8363))
    city = city.copy(center = center, radius = 128, buildings = listOf(hall, tower, gate),
        workers = listOf(city.workers.single().copy(assignment = tower.id)), inventory = CivInventory(CivStorageMode.PHYSICAL))
    val chunks = CitizenChunks.between(12250, 8321, 12331, 8380)
    for (x in chunks.minX..chunks.maxX) for (z in chunks.minZ..chunks.maxZ) world.loadChunk(x, z)
    for (feet in listOf(entrance, center)) world.getBlockAt(feet.x, feet.y - 1, feet.z).type = Material.STONE
    for (x in 12308..12319) for (z in 8370..8374) {
        if (z in 8371..8373 || x in 12312..12316)
            world.getBlockAt(x, 91, z).type = if (x in 12312..12316 && z != 8372) Material.COBBLESTONE else Material.COARSE_DIRT
        if (z !in 8371..8373 && x in 12313..12315) for (y in 92..94) world.getBlockAt(x, y, z).type = Material.STONE_BRICKS
    }
    world.time = 6000
    paper.server.getPlayer("ResidentViewer")!!.teleport(gatePost.location(world).add(-4.0, 0.0, 0.0))
    background = true
    recreateResidents()
    owner.requestAdmissionAt(city.id, workerId, start.location(world))
    navigationNow = 1_500
    owner.pulse(1_500)
    owner.activeCount() shouldBe 1
}
