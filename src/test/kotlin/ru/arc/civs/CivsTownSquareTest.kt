package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import kotlin.math.abs

class CivsTownSquareTest : FunSpec({
    val city = settlementPlanCity().copy(autonomy = CivAutonomy(layoutHalfWidth = 32),
        inventory = CivInventory(CivStorageMode.PHYSICAL))
    val hall = city.buildings.single()
    val board = CivsSettlementPlans.at(planBoardFixtureBuilding(), CivPosition(-3, 0, -3), 0)
        .copy(phase = BuildingPhase.CONSTRUCTING)
    val surface = settlementPlanSurface(city)

    test("on leaving the hall the player sees the front of the board beside a five-wide avenue in every rotation") {
        val local = hall.copy(anchor = CivPosition(0, 0, 0), entrance = CivPosition(0, 1, 0),
            bounds = CivBox(CivPosition(-4, 0, -8), CivPosition(4, 12, -1)))
        for (rotation in listOf(0, 90, 180, 270)) {
            val rotated = CivsSettlementPlans.at(local, hall.anchor, rotation)
            val town = city.copy(buildings = listOf(rotated))
            val candidates = CivsSettlementLayout.candidates(town, board, board)
            val site = CivsAutonomousTerraform.options(town, candidates, surface).first().building
            val front = CivsAutonomousGeometry.frontage(rotated)
            val depth = site.entrance.x * front.x + site.entrance.z * front.z
            val side = site.entrance.x * front.z - site.entrance.z * front.x
            (depth in 10..14) shouldBe true
            (abs(side) in 8..11) shouldBe true
            site.rotation shouldBe (rotation + 180) % 360
            val normal = CivsAutonomousGeometry.frontage(site)
            (normal.x * (rotated.entrance.x - site.entrance.x) +
                normal.z * (rotated.entrance.z - site.entrance.z) > 0) shouldBe true
            val corridor = (0..13).flatMap { d -> (-2..2).map { x ->
                CivPosition(d * front.x + x * front.z, 65, d * front.z - x * front.x)
            } }
            corridor.none { CivsAutonomousGeometry.horizontalContains(site.bounds, it) } shouldBe true
            val draft = CivsAutonomousTerraform.draft(town,
                CivsAutonomousTerraform.options(town, candidates, surface).first(), surface, CivAutonomousAccess())
            draft.route.first() shouldBe rotated.entrance
            draft.route.last() shouldBe site.entrance
        }
    }

    test("a board keeps a walkable reading distance beyond its short apron in all four orientations") {
        for (rotation in listOf(0, 90, 180, 270)) {
            val front = CivsAutonomousGeometry.frontage(board.copy(rotation = rotation))
            val sites = listOf(-9, 9).map { side ->
                val anchor = CivPosition(6 * front.x + side * front.z, 64, 6 * front.z - side * front.x)
                CivsAutonomousCandidate(CivsSettlementPlans.at(board, anchor, rotation))
            }
            fun choose(ground: CivTerrainSurface) = CivsAutonomousTerraform.options(city, sites, ground).first().building
            val first = choose(surface)
            val other = sites.single { it.building != first }.building
            fun bank(column: CivTerrainSurfaceColumn): CivTerrainSurface {
                val ridge = buildMap {
                    // The last flat step is three cells from the entrance. The next row is
                    // six blocks from the map, just where the full width fits in view.
                    for (depth in 4..6) for (side in -2..2) {
                        val x = first.entrance.x + depth * front.x + side * front.z
                        val z = first.entrance.z + depth * front.z - side * front.x
                        put(civsTerrainKey(x, z), column)
                    }
                }
                return surface.copy(columns = surface.columns + ridge)
            }
            choose(bank(CivTerrainSurfaceColumn(65, true))) shouldBe first
            val hill = bank(CivTerrainSurfaceColumn(67, true))
            choose(hill) shouldBe other
            choose(bank(CivTerrainSurfaceColumn(61, true))) shouldBe other
            choose(bank(CivTerrainSurfaceColumn(64, false, waterTopY = 64))) shouldBe other
            // A plain survey may see water or a protected block without classifying the bottom.
            choose(bank(CivTerrainSurfaceColumn(64, false))) shouldBe other
            choose(bank(CivTerrainSurfaceColumn(64, false, dirtPath = true))) shouldBe first
            choose(bank(CivTerrainSurfaceColumn(64, true, loaded = false))) shouldBe other
            CivsAutonomousTerraform.options(city, sites, hill, fixed = true).first().building shouldBe first
            CivsAutonomousTerraform.options(city, listOf(CivsAutonomousCandidate(first)), hill).first().building shouldBe first
        }
    }

    test("a paid street takes precedence over either side of the court and a blocked court still offers an ordinary site") {
        val paid = (0..17).map { CivPosition(it, 65, 14) }
        val access = CivAutonomousAccess(mapOf(UUID(84, 9) to paid))
        val sites = CivsSettlementLayout.candidates(city, board, board, access)
        val chosen = CivsAutonomousTerraform.options(city, sites, surface).first().building
        (chosen.entrance.x < 0 && chosen.entrance.z in 10..14) shouldBe true
        val paidStrip = CivsAutonomousTerraform.roadProfile(paid).values
        sites.none { candidate -> paidStrip.any { CivsAutonomousGeometry.horizontalContains(candidate.building.bounds, it) } } shouldBe true
        val both = (-17..17).map { CivPosition(it, 65, 14) }
        val fallback = CivsSettlementLayout.candidates(city, board, board,
            CivAutonomousAccess(mapOf(UUID(84, 9) to both)))
        fallback.isNotEmpty() shouldBe true
        fallback.none { candidate -> both.any { CivsAutonomousGeometry.horizontalContains(candidate.building.bounds, it) } } shouldBe true
    }

    test("a reserved park follows the first board while industrial growth still has goals") {
        val park = CivBuilding(UUID(982, 1), BuildingType.DECORATION, 1, CivPosition(0, 0, 0), 0,
            CivsParks.SMALL_PARK, CivBox(CivPosition(-6, -1, -11), CivPosition(3, 5, -1)),
            CivPosition(0, 1, 0), BuildingPhase.CONSTRUCTING)
        val templates = settlementPlanTemplates() + (BuildingType.PLAN_BOARD to (board to board)) +
            (BuildingType.DECORATION to (park to park))
        var town = city
        var access = CivAutonomousAccess()
        for (type in CivsAutonomy.baseProfile.takeWhile { it != BuildingType.TAVERN } - BuildingType.TOWN_HALL) {
            val plan = CivsSettlementPlans.prepareDevelopmentGrowth(town, templates, surface, access,
                town.buildings.map { it.type } + type, null, emptyList())
            val garden = plan.plots.single { it.isGarden() }
            val added = plan.plots.single { it.building.type == type }.building.copy(phase = BuildingPhase.ACTIVE)
            town = town.copy(autonomy = town.autonomy!!.copy(plan = plan, layoutHalfWidth = plan.halfWidth))
            CivsParks.firstGarden(town, plan) shouldBe null
            town = town.copy(buildings = town.buildings + added)
            access = CivAutonomousAccess(plan.routes.mapKeys { UUID.fromString(it.key) }.filterKeys { town.building(it) != null })
            if (type != BuildingType.PLAN_BOARD) continue
            CivsSettlementPlans.current(town) shouldBe plan
            CivsAutonomy.nextGoal(town)?.type shouldBe BuildingType.TOWN_HALL
            CivsParks.firstGarden(town, plan) shouldBe garden
            CivsParks.firstGarden(town.copy(inventory = null), plan) shouldBe null
            CivsParks.firstGarden(town.copy(buildings = town.buildings + garden.building), plan) shouldBe null
            CivsParks.firstGarden(town.copy(buildings = town.buildings.filterNot { it.type == BuildingType.FARM }), plan) shouldBe null
            CivsParks.firstGarden(town.copy(autonomy = town.autonomy!!.copy(paused = true)), plan) shouldBe null
            checkEarlyGarden(town, garden)
            System.getenv("CIVS_LAYOUT_PREVIEW_OUT")?.let { dir ->
                val target = java.nio.file.Files.createDirectories(java.nio.file.Path.of(dir))
                java.nio.file.Files.writeString(target.resolve("noticeboard-square.json"), com.google.gson.Gson().toJson(plan))
            }
            (added.entrance.z in 10..14) shouldBe true
            added.rotation shouldBe 180
            (abs(added.entrance.x) in 8..11) shouldBe true
            (-2..2).none { it in added.bounds.min.x..added.bounds.max.x } shouldBe true
            CivsAutonomousGeometry.overlaps(added.bounds, garden.envelope, 2) shouldBe false
            for (p in plan.routes.values.flatten()) {
                CivsAutonomousGeometry.horizontalContains(added.bounds, p) shouldBe false
            }
        }
    }
})

/** Drive the real city turn, including handoff to road upkeep and refusal of a busy survey. */
private fun checkEarlyGarden(sample: Settlement, garden: CivSettlementPlot) = serviceScenario { h ->
    var city = sample.copy(worldId = h.world.uid)
    val id = garden.building.id
    val placement = mockk<CivsAutonomousPlacement>()
    val entrance = garden.building.entrance
    val design = CivAutonomousDesign(CivBlueprint(garden.building.copy(phase = BuildingPhase.CONSTRUCTING),
        city.worldId, mockk(), emptyList(), emptyList(), byteArrayOf(1), mapOf("OAK_PLANKS" to 1L)))
    every { placement.reserved(any(), garden) } returns
        CompletableFuture.failedFuture<CivAutonomousDesign>(CivsRejection("world-busy")) andThen
        CompletableFuture.completedFuture(design)
    val admissions = mutableListOf<UUID?>()
    val committed = mutableListOf<UUID?>()
    val development = CivsAutonomousDevelopment(h.plugin, h.tasks, h.worldAdapter, h.blueprints, placement,
        Executor(Runnable::run), { mapOf(city.id to city) }, emptySet(), emptySet(), { false }, { true }, { false },
        { CompletableFuture.completedFuture(emptyList()) }, { true }, { _, action -> action() },
        { _, _ -> error("unexpected mutation") }, { _, _ -> error("unexpected replan") },
        { current, value, slot ->
            committed += slot
            value.blueprint.building.entrance shouldBe entrance
            city = CivsRules.enqueue(CivsRules.placeSite(current, current.owner, value.blueprint.building), current.owner, id)
            CompletableFuture.completedFuture(Unit)
        }, {}, { h.time }, planningAdmission = { _, slot -> admissions += slot; slot == id })
    fun pulse(elapsed: Long) {
        h.time += elapsed
        development.pulseAccessRepair()
        h.tick()
        development.pulse()
        h.tick()
    }
    pulse(0)
    development.progress(city.id)?.reason shouldBe "world-busy"
    pulse(6_000)
    admissions shouldBe listOf(id, null)
    committed shouldBe emptyList()
    pulse(300_001)
    city.constructionQueue shouldBe listOf(id)
    committed shouldBe listOf(id)
    pulse(300_001)
    verify(exactly = 2) { placement.reserved(any(), garden) }
    development.cancel()
}
