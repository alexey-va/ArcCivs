package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID

class CivsCitizenStreetJunctionTest : FunSpec({
    test("a street round reports one real gap at the resident's feet and never steps into it") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            val hall = h.city.buildings.single()
            val board = hall.copy(id = UUID(0, 91), type = BuildingType.PLAN_BOARD, entrance = CivPosition(42, 64, 10),
                control = null, bounds = CivBox(CivPosition(41, 63, 11), CivPosition(43, 68, 13)))
            val park = board.copy(id = UUID(0, 92), type = BuildingType.DECORATION, schematicId = CivsParks.SMALL_PARK,
                entrance = CivPosition(2, 64, 10),
                bounds = CivBox(CivPosition(1, 63, 11), CivPosition(3, 68, 13)))
            h.city = h.city.copy(autonomy = CivAutonomy(), buildings = listOf(hall, board, park))
            for (cx in -1..3) h.world.loadChunk(cx, 0)
            val street = (2..42).map { CivPosition(it, 64, 10) }
            for (p in street) h.world.getBlockAt(p.x, 63, p.z).type = Material.DIRT_PATH
            val gap = CivPosition(22, 63, 10)
            for (y in 60..63) h.world.getBlockAt(gap.x, y, gap.z).type = Material.AIR
            val roads = CivsPaths.RetainedRoads.from(h.city, CivAutonomousAccess(routes = mapOf(board.id to street)))
            val frame = CivSettlementWorkFrame(h.city, CivResidentReadFrame(), CivSettlementSupplyRead.EMPTY, roads,
                CivRouteTerritory(h.city))
            h.owner.settlementFrames = { frame }
            val notices = mutableListOf<CivPosition>()
            h.owner.reportMissingSurface = { city, at -> city.id shouldBe h.city.id; notices += at }
            val actor = h.actor()
            actor.npc.teleport(Location(h.world, 21.5, 63.9375, 10.5, -90f, 0f))
            val before = h.world.chunkSnapshotCaptures
            h.navigationNow = 2_000
            val routes = h.owner.javaClass.getDeclaredField("routes").run {
                isAccessible = true
                get(h.owner) as CivsCitizenRoutes
            }
            routes.startWander(actor, h.city, hall, false, 2_000, shortHandoff = false, touring = true)
            val walk = requireNotNull(actor.route?.wanderWalk)
            walk.activity shouldBe "checking-street"
            notices shouldBe emptyList()
            actor.idleRemark = CitizenRemark("workers.street-park", Bukkit.getCurrentTick())
            h.owner.hologramSnapshots().single().speech shouldBe "workers.street-park"
            repeat(25) {
                h.navigate()
                (actor.npc.location.blockX < gap.x) shouldBe true
            }
            notices shouldBe listOf(gap)
            h.world.getBlockAt(gap.x, gap.y, gap.z).type shouldBe Material.AIR
            h.world.chunkSnapshotCaptures shouldBe before
            h.pendingNavigationWorkers shouldBe 0
            h.deliveries shouldBe 0
            h.steps shouldBe emptyList()
        }
    }

    test("a genuine dead end gets one turn back before changing destination") {
        residentRuntime { h ->
            val hall = h.city.buildings.single()
            val target = hall.copy(type = BuildingType.TAVERN, entrance = CivPosition(42, 64, 10))
            val walk = CitizenWanderWalk(hall, false, CivRouteTerritory(h.city), h.actor().plan.token, 1_000L,
                1, null, hall.entrance, CivsPaths.RetainedRoads.EMPTY)
            walk.outingLimit = Int.MAX_VALUE
            walk.destination = CivsCitizenStroll.places(listOf(target)).single()
            val tip = CitizenPoint(21.5, 63.9375, 10.5)
            walk.observeTail(tip)
            walk.legLimit++
            walk.observeTail(tip.copy(x = 20.5))
            walk.canExtend shouldBe true
            walk.legLimit++
            walk.observeTail(tip)
            walk.canExtend shouldBe false
        }
    }

    test("Auto1 crosses the unpaved public landing both ways without shuttling between two paving stones") {
        residentRuntime(workerId = UUID(0, 42)) { h ->
            val center = CivPosition(12258, 69, 9646)
            val hall = h.city.buildings.single().copy(anchor = center, entrance = CivPosition(12257, 69, 9647),
                control = CivPosition(12262, 69, 9636), bounds = CivBox(CivPosition(12240, 66, 9618), CivPosition(12269, 94, 9646)))
            val west = hall.copy(id = UUID(0, 65), type = BuildingType.HOUSE, entrance = CivPosition(12231, 65, 9647),
                control = null, bounds = CivBox(CivPosition(12227, 64, 9639), CivPosition(12236, 72, 9646)))
            val south = west.copy(id = UUID(0, 66), entrance = CivPosition(12258, 67, 9663),
                bounds = CivBox(CivPosition(12255, 66, 9664), CivPosition(12262, 76, 9671)))
            val city = h.city.copy(center = center, buildings = listOf(hall, west, south), radius = 160)
            val territory = CivRouteTerritory(city)
            for (cx in 764..766) for (cz in 602..604) h.world.loadChunk(cx, cz)
            val steps = Bukkit.createBlockData("minecraft:spruce_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]")
            for (x in 12231..12253) for (z in 9647..9648) h.world.getBlockAt(x, 65, z).type = Material.DIRT_PATH
            for (z in 9647..9648) h.world.getBlockAt(12254, 66, z).blockData = steps
            for (x in 12253..12255) for (z in 9649..9654) h.world.getBlockAt(x, 66, z).type = Material.GRASS_BLOCK
            for (x in 12256..12260) for (z in 9650..9663) h.world.getBlockAt(x, 66, z).type = Material.DIRT_PATH
            val junction = buildList {
                for (z in 9663 downTo 9650) add(CivPosition(12258, 67, z))
                for (x in 12257 downTo 12254) add(CivPosition(x, 67, 9650))
                for (z in 9649 downTo 9647) add(CivPosition(12254, 67, z))
                for (x in 12253 downTo 12231) add(CivPosition(x, 66, 9647))
            }
            val roads = CivsPaths.RetainedRoads.from(city, CivAutonomousAccess(routes = mapOf(west.id to junction)))
            val before = h.world.chunkSnapshotCaptures
            fun cross(from: CitizenPoint, to: CivBuilding, arrive: (CitizenPoint) -> Boolean) {
                val place = roads.strolls.single { it.building.id == to.id }
                for (short in listOf(false, true)) for (seed in 1L..16L) {
                    val walk = CitizenWanderWalk(hall, false, territory, h.actor().plan.token, 1_000L, 24, null, center, roads)
                    walk.destination = place
                    val wander = CitizenWander(UUID(0, seed))
                    val visited = mutableSetOf(from)
                    var at = from
                    var yaw = if (to == west) 90f else 0f
                    for (leg in 1..12) {
                        val path = citizenWanderPath(h.world, at, walk, city.buildings, wander, yaw, .3,
                            shortHandoff = short) { true }
                        for (step in path) {
                            withClue("seed=$seed short=$short to=${to.id} visited=$visited next=$step") {
                                visited.add(step) shouldBe true
                            }
                            yaw = Math.toDegrees(kotlin.math.atan2(at.x - step.x, step.z - at.z)).toFloat()
                            at = step
                        }
                        if (arrive(at)) break
                    }
                    arrive(at) shouldBe true
                }
            }
            cross(CitizenPoint(12256.5, 66.9375, 9650.5), west) { it.x < 12253 }
            cross(CitizenPoint(12254.5, 67.0, 9647.5), south) { it.z >= 9650.5 && it.x >= 12257.5 }
            h.world.chunkSnapshotCaptures shouldBe before
            h.pendingNavigationWorkers shouldBe 0
            h.steps shouldBe emptyList()
        }
    }
})
