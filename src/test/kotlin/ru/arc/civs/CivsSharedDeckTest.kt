package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Material
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class CivsSharedDeckTest : FunSpec({
    test("an earlier reservation cannot move a previously active flight when its house opens later") {
        val (town, plans) = adjacentStreets(UUID.randomUUID())
        val first = plans[0].building
        val later = plans[1].building
        val waiting = CivsRules.validate(town.copy(roadRouteOverrides = null, constructionQueue = listOf(later.id),
            buildings = town.buildings.take(2) + later.copy(phase = BuildingPhase.SITE) + first))
        val active = CivsRules.validate(waiting.copy(constructionQueue = null,
            buildings = waiting.buildings.map { if (it.id == later.id) later else it }))
        fun axes(state: Settlement, captures: List<CivPlacementPlan>) =
            CivsRoadMaintenance.prepare(state, captures, proposeCuts = false).jobs
                .filter { it.stairRow != null && it.floor.z in 16..18 }.sortedBy { it.floor.z }.map { it.floor.x }
        axes(waiting, plans.take(1)) shouldBe listOf(0, 0, 0)
        axes(active, plans) shouldBe listOf(0, 0, 0)
        axes(active, plans.reversed()) shouldBe listOf(0, 0, 0)
    }

    test("a nearer entrance cannot shift a paid stair onto the adjacent lane") {
        val (city, plans) = adjacentStreets(UUID.randomUUID())
        val level = city.copy(roadRouteOverrides = null)
        for (order in listOf(plans, plans.asReversed())) {
            val jobs = CivsRoadMaintenance.prepare(level, order, proposeCuts = false).jobs
            for (z in 16..18) {
                val row = jobs.single { it.floor.z == z && it.stairRow != null }
                requireNotNull(row.stairRow).lanes(row).map { it.floor.x }.sorted() shouldBe listOf(-1, 0, 1)
            }
        }
    }

    test("an old partial descent closes across a level shared street without erasing the other paid grades") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("parallel", ground = Material.AIR, collisionForData = { data ->
                if (CivsRoadMaintenance.surface(data.asString) || data.material == Material.GRASS_BLOCK)
                    roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) } else null
            }).also(paper.server::addWorld)
            for (x in -1..0) for (z in 0..2) world.loadChunk(x, z)
            val (city, plans) = adjacentStreets(world.uid)
            val key = plans.first().building.id.toString()
            val before = requireNotNull(city.roadRouteOverrides).getValue(key)
            val route = before.originalRoute
            fun at(x: Int, z: Int, y: Int = 70) = world.getBlockAt(x, y, z)
            for (z in 14..33) for (x in -3..2) {
                val y = route[z].y - 1
                for (j in 65 until y) at(x, z, j).type = Material.DIRT
                val finish = when {
                    x !in -2..1 -> CivsEntrancePath.GRASS
                    z in 16..18 -> CivsSettlementLayout.pathStair(city.style, 0, -1)
                    z == 19 && x >= 0 -> CivsSettlementLayout.pathStair(city.style, 0, 1)
                    z == 19 || z == 29 && x < 0 -> CivsRoadFork.PATH
                    else -> CivsStreetStairs.BED
                }
                at(x, z, y).setBlockData(Bukkit.createBlockData(finish), false)
            }
            for (z in 20..28) for (x in 0..1) {
                at(x, z).type = Material.AIR
                at(x, z, 69).type = Material.DIRT_PATH
            }
            val native = CivsRoadWorld(paper.createSimplePlugin("SharedDeck"), { listOf(city) },
                { _, _, _ -> true }, { false })
            fun strip(p: CivPosition) = p.z in 19..29 && p.x in -1..1
            fun jobs(access: CivAutonomousAccess) =
                CivsRoadMaintenance.prepare(city, access).jobs.filter { strip(it.floor) }
            val access = CivAutonomousAccess.from(city, plans)
            val worker = city.workers.single()
            val job = jobs(access).single()
            job.stairRow?.retiredGrade shouldBe before
            val branch = plans.last().building.id
            val shared = access.routes.getValue(branch)
            jobs(access.copy(routes = access.routes + (branch to shared.map {
                if (it.z == 24) it.copy(y = it.y - 1) else it
            }))) shouldBe emptyList()
            jobs(access.copy(sharedRoadCaptures = access.sharedRoadCaptures - branch)) shouldBe emptyList()
            val capture = requireNotNull(native.captureRoadUpkeep(city, worker, job))
            val work = capture.copy(inputs = CivsRoadMaintenance.inputs(city, capture))
            work.changes.count { it.before == "minecraft:air" } shouldBe 18
            work.changes.count { "_stairs[" in it.before } shouldBe 2
            work.inputs shouldBe mapOf("COBBLESTONE" to 29L)
            val after = CivsRoadMaintenance.complete(city, work, 3_000)
            val remaining = requireNotNull(after.roadRouteOverrides).getValue(key)
            remaining.restored?.map { it.walk.first().z } shouldBe listOf(37, 6)
            remaining.route shouldBe before.route.mapIndexed { i, p -> if (i in 20..28) route[i] else p }
            val tx = CivInventoryTransaction(UUID(405, 1), city.id, city.revision, after, emptyList(),
                worldChanges = work.changes, upkeep = CivRoadUpkeepReceipt(worker, city.stock, work, 3_000)).validated()
            val gson = Gson()
            val replay = gson.fromJson(gson.toJson(tx), CivInventoryTransaction::class.java).validated()
            replay.upkeep?.before(replay.after) shouldBe city
            CivsEquipment.usableCount(replay.after.workers.single(), "COBBLESTONE") shouldBe 35
            at(1, 26).type = Material.BARREL
            shouldThrowAny { native.validateRoadUpkeep(city, work) }
            at(1, 26).type = Material.AIR
            for ((i, edit) in work.changes.withIndex()) {
                if (i % 7 == 0) native.validateRoadUpkeep(city, work)
                at(edit.position.x, edit.position.z, edit.position.y).setBlockData(Bukkit.createBlockData(edit.after), false)
            }
            native.validateRoadUpkeep(city, work)
            for (x in -1..1) {
                val lane = route.slice(15..31).map { it.copy(x = x) }
                (roadHalfStepWalk(world, lane) != null && roadHalfStepWalk(world, lane.asReversed()) != null) shouldBe true
            }
            // Only the two still-rough paving blocks on the far landing
            // remain eligible. No paid block can be dug out or billed again.
            val later = CivsRoadMaintenance.prepare(after, plans).jobs.filter { strip(it.floor) }.mapNotNull {
                native.captureRoadUpkeep(after, after.workers.single(), it)
            }.flatMap { it.changes }
            later.map { it.position }.toSet() shouldBe setOf(CivPosition(0, 70, 29), CivPosition(1, 70, 29))
            later.all { it.before == CivsStreetStairs.BED && it.after == CivsRoadFork.PATH } shouldBe true
            later.none { edit -> work.changes.any { it.position == edit.position } } shouldBe true
        }
    }
})

/** Reconstructed from a three-wide climb with a later parallel branch.
 * The second owner reused the overlapping pavement without signing it again. */
private fun adjacentStreets(world: UUID): Pair<Settlement, List<CivPlacementPlan>> {
    val (town, plain) = groundStreet(-1, world)
    val route = (0..46).map { z ->
        CivPosition(0, when { z <= 15 -> 68; z <= 18 -> z + 53; z <= 33 -> 71; else -> 70 }, z)
    }
    val hall = town.buildings.first().copy(anchor = CivPosition(0, 67, -4), entrance = route.first(),
        bounds = CivBox(CivPosition(-4, 67, -8), CivPosition(4, 74, -1)))
    val house = plain.building.copy(anchor = CivPosition(0, 69, 50), entrance = route.last(),
        bounds = CivBox(CivPosition(-4, 69, 47), CivPosition(4, 77, 54)))
    val branch = route.take(15) + (14..33).map { route[it].copy(x = -1) } + (2..8).map { route[33].copy(x = -it) }
    val other = house.copy(id = UUID(405, 2), anchor = CivPosition(-12, 70, 33), entrance = branch.last(),
        rotation = 270, bounds = CivBox(CivPosition(-16, 70, 29), CivPosition(-9, 78, 37)))
    fun plan(b: CivBuilding, walk: List<CivPosition>): CivPlacementPlan {
        val blocks = CivsAutonomousTerraform.roadProfile(walk).values.mapNotNull { p ->
            if (b == other && p.z in 19..29 && p.x in -1..1) return@mapNotNull null
            val fill = b == house && (p.z in 5..10 || p.z in 19..29 || p.z in 36..43)
            CivPlanBlock(p, if (fill) "minecraft:air" else "minecraft:dirt", CivsStreetStairs.BED)
        }
        return plain.copy(id = b.id, building = b, capturedSha256 = (if (b == house) "a" else "b").repeat(64),
            blocks = listOf(CivPlanBlock(b.anchor, "minecraft:air", "minecraft:oak_planks")),
            terrain = requireNotNull(plain.terrain).copy(bounds = CivBox(CivPosition(-22, 60, -1), CivPosition(2, 80, 47)),
                route = walk, blocks = blocks))
    }
    val main = plan(house, route)
    val proofs = CivsRoadGrounds.capture(main).reversed()
    val edited = route.toMutableList()
    proofs.forEach { grade -> grade.walk.forEach { edited[it.z] = it } }
    val old = CivRoadRouteOverride(route, edited, restored = proofs)
    val city = CivsRules.validate(town.copy(style = "medievaloak", center = hall.entrance,
        buildings = listOf(hall, town.buildings[1], house, other), roadRouteOverrides = mapOf(house.id.toString() to old)))
    return city to listOf(main, plan(other, branch))
}
