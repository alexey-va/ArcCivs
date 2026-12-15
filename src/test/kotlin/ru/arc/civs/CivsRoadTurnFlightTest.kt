package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Material
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class CivsRoadTurnFlightTest : FunSpec({
    test("the top stair is serviced before either lower row or any cosmetic path") {
        val (city, plan) = paidRoadTurn(UUID.randomUUID())
        val network = CivsRoadMaintenance.prepare(city, listOf(plan))
        val front = network.jobs.take(network.gradePrefix)
        front.take(2).map { it.floor } shouldBe listOf(CivPosition(-2, 95, 4), CivPosition(-2, 93, 2))
        front[0].stairRow?.turnFlight shouldBe false
        front[1].stairRow?.turnFlight shouldBe true
    }

    test("losing a witness, a wall port or adding a side street cannot turn a paid stair back into a flat path") {
        val (city, plan) = paidRoadTurn(UUID.randomUUID())
        val access = CivAutonomousAccess.from(city, listOf(plan))
        val support = CivPosition(-1, 92, 2)
        val inner = CivPosition(-1, 94, 3)
        fun protected(town: Settlement, rights: CivAutonomousAccess) {
            val network = CivsRoadMaintenance.prepare(town, rights)
            network.jobs.none { it.stairRow?.turnFlight == true } shouldBe true
            for (p in listOf(support, inner)) {
                network.jobs.none { it.floor == p && it.after == CivsRoadFork.PATH } shouldBe true
                (network.reportedSurfaces[p]?.after == CivsRoadFork.PATH) shouldBe false
            }
        }
        protected(city, access.copy(reservedFortificationPorts = listOf(CivBox(support, support.copy(y = 93)))))
        val terrain = requireNotNull(plan.terrain)
        val turn = CivsRoadMaintenance.prepare(city, access).jobs.single { it.stairRow?.turnFlight == true }
        for (p in CivsRoadTurnFlight.checked(turn, city.style).signed) {
            val missing = plan.copy(terrain = terrain.copy(blocks = terrain.blocks.filterNot { it.position == p }))
            protected(city, CivAutonomousAccess.from(city, listOf(missing)))
        }
        val branch = listOf(CivPosition(0, 93, 0)) + (0..16).map { CivPosition(it, 93, 1) }
        val other = plan.building.copy(id = UUID.randomUUID(), anchor = CivPosition(20, 92, 1), rotation = 90,
            bounds = CivBox(CivPosition(17, 92, -3), CivPosition(24, 99, 5)), entrance = branch.last())
        val caps = CivsAutonomousTerraform.roadProfile(branch).values.map {
            CivPlanBlock(it, "minecraft:dirt", CivsStreetStairs.BED)
        }
        val neighbour = plan.copy(id = other.id, building = other, capturedSha256 = "c".repeat(64),
            terrain = terrain.copy(route = branch, blocks = caps))
        val town = city.copy(buildings = city.buildings + other)
        protected(town, CivAutonomousAccess.from(town, listOf(neighbour, plan)))
    }

    test("a paid bend with a low inside corner keeps its upper triple and repairs both rows together") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("turn", ground = Material.AIR, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
                    roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            for (x in -2..1) for (z in -1..1) world.loadChunk(x, z)
            val (city, plan) = paidRoadTurn(world.uid)
            val route = requireNotNull(plan.terrain).route
            val worker = city.workers.single()
            val stair = CivsSettlementLayout.pathStair(city.style, 0, -1)
            var denied: CivPosition? = null
            val native = CivsRoadWorld(paper.createSimplePlugin("RoadCorner"), { listOf(city) },
                { _, b, _ -> CivPosition(b.x, b.y, b.z) != denied }, { false })
            fun at(p: CivPosition) = world.getBlockAt(p.x, p.y, p.z)
            fun reset() {
                for (p in CivsAutonomousTerraform.roadProfile(route).values) {
                    for (y in 90 until p.y) at(p.copy(y = y)).type = Material.DIRT
                    at(p).setBlockData(Bukkit.createBlockData(
                        if (p.z == 4 && p.x in -3..-1) stair else CivsStreetStairs.BED), false)
                }
                at(CivPosition(-1, 93, 2)).type = Material.AIR
            }
            fun pass(path: List<CivPosition>) =
                roadHalfStepWalk(world, path) != null && roadHalfStepWalk(world, path.asReversed()) != null
            fun lanes() = (-3..-1).count { x -> pass((1..5).map { z ->
                CivPosition(x, 93 + (z - 1).coerceIn(0, 3), z)
            }) }
            fun local(network: CivRoadUpkeepNetwork) = network.jobs.filter { it.floor.x in -3..-1 && it.floor.z in 2..3 }
            reset()
            lanes() shouldBe 0
            val network = CivsRoadMaintenance.prepare(city, listOf(plan))
            val turn = local(network).single()
            val repair = requireNotNull(native.captureRoadUpkeep(city, worker, turn))
            repair.changes.size shouldBe 6
            repair.changes.map { it.position }.toSet() shouldBe (2..3).flatMap { z ->
                (-3..-1).map { x -> CivPosition(x, 91 + z, z) }
            }.toSet()
            repair.changes.all { it.after == stair } shouldBe true
            CivsRoadMaintenance.inputs(city, repair) shouldBe mapOf("COBBLESTONE" to 6L)
            native.roadUpkeepPending(city, repair) shouldBe true
            for (c in repair.changes) {
                denied = c.position
                shouldThrowAny { native.validateRoadUpkeep(city, repair) }
            }
            denied = null
            val side = at(CivPosition(-4, 94, 3))
            side.type = Material.WALL_TORCH
            shouldThrowAny { native.validateRoadUpkeep(city, repair) }
            side.type = Material.AIR
            val recess = at(CivPosition(-1, 93, 2))
            recess.type = Material.BARREL
            native.captureRoadUpkeep(city, worker, turn) shouldBe null
            shouldThrowAny { native.validateRoadUpkeep(city, repair) }
            reset()
            for (mask in 0 until 64) {
                for ((i, change) in repair.changes.withIndex()) at(change.position).setBlockData(
                    Bukkit.createBlockData(if (mask and (1 shl i) == 0) change.before else change.after), false)
                native.validateRoadUpkeep(city, repair)
            }
            lanes() shouldBe 3
            pass(route.take(10)) shouldBe true
            val after = CivsRoadMaintenance.prepare(city, listOf(plan))
            local(after).single() shouldBe turn
            native.captureRoadUpkeep(city, worker, turn) shouldBe null
            native.roadUpkeepPending(city, repair) shouldBe false
            after.reportedSurfaces[CivPosition(-1, 92, 2)]?.after shouldBe stair
            (-3..-1).forEach { at(CivPosition(it, 95, 4)).blockData.asString shouldBe stair }
        }
    }
})

private fun paidRoadTurn(world: UUID): Pair<Settlement, CivPlacementPlan> {
    val (base, template) = groundStreet(-1, world)
    val route = listOf(CivPosition(0, 93, 0), CivPosition(0, 93, 1), CivPosition(-1, 93, 1),
        CivPosition(-2, 93, 1), CivPosition(-2, 94, 2), CivPosition(-2, 95, 3), CivPosition(-2, 96, 4),
        CivPosition(-2, 96, 5)) + (3..16).map { CivPosition(-it, 96, 5) }
    val hall = base.buildings.first().copy(anchor = CivPosition(0, 92, -5), entrance = route.first(),
        bounds = CivBox(CivPosition(-5, 92, -9), CivPosition(5, 100, -1)))
    val source = template.building.copy(type = BuildingType.FORESTER, rotation = 270, anchor = CivPosition(-20, 95, 5),
        bounds = CivBox(CivPosition(-24, 95, 1), CivPosition(-17, 102, 9)), entrance = route.last())
    val city = CivsRules.validate(base.copy(style = "medievaloak", center = hall.entrance,
        buildings = listOf(hall, base.buildings[1], source)))
    val caps = CivsAutonomousTerraform.roadProfile(route).values.map {
        CivPlanBlock(it, "minecraft:grass_block[snowy=false]", CivsStreetStairs.BED)
    }
    return city to template.copy(building = source, terrain = requireNotNull(template.terrain).copy(
        route = route, blocks = caps, bounds = CivBox(CivPosition(-26, 88, -2), CivPosition(2, 104, 11)), groundY = 95))
}
