package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.math.abs

internal object FoundingReliefFixture {
    // Offset medieval hall, with the builder's west corner opposite the west garden landing.
    val sizes = mapOf(
        BuildingType.BUILDER_HUT to CivsQuarterPacking.Size(19, 19, 5),
        BuildingType.HOUSE to CivsQuarterPacking.Size(20, 12, 6),
        BuildingType.FORESTER to CivsQuarterPacking.Size(16, 17, 9),
        BuildingType.QUARRY to CivsQuarterPacking.Size(20, 20, 6),
        BuildingType.FARM to CivsQuarterPacking.Size(17, 21, 7),
        BuildingType.WAREHOUSE to CivsQuarterPacking.Size(27, 26, 6),
        BuildingType.TAVERN to CivsQuarterPacking.Size(22, 16, 10),
        BuildingType.GUARD_TOWER to CivsQuarterPacking.Size(13, 14, 6),
        BuildingType.UNIVERSITY to CivsQuarterPacking.Size(38, 35, 25),
        BuildingType.SMELTERY to CivsQuarterPacking.Size(17, 20, 7),
        BuildingType.CRUSHER to CivsQuarterPacking.Size(16, 19, 11),
        BuildingType.BLACKSMITH to CivsQuarterPacking.Size(26, 26, 14),
    )
    val hall = settlementPlanCity().buildings.single().copy(anchor = CivPosition(0, 0, 0),
        entrance = CivPosition(0, 1, 0), control = CivPosition(1, 1, -1),
        bounds = CivBox(CivPosition(-20, -4, -18), CivPosition(3, 22, -1)))
}

class CivsFoundingReliefTest : FunSpec({
    val hall = FoundingReliefFixture.hall
    val sizes = FoundingReliefFixture.sizes
    val hut = hall.copy(type = BuildingType.BUILDER_HUT, schematicId = "fixture/hut",
        bounds = CivBox(CivPosition(-5, -5, -19), CivPosition(13, 17, -1)))
    val garden = CivsHallGarden.template
    val grid = requireNotNull(CivsQuarterPacking.plan(hall, sizes))
    val city = settlementPlanCity().copy(buildings = listOf(CivsSettlementPlans.at(hall, CivPosition(0, 67, 0), 0)),
        inventory = CivInventory(CivStorageMode.PHYSICAL), center = CivPosition(1, 68, -1))
    val templates = mapOf(hall.type to (hall to hall), hut.type to (hut to hut), garden.type to (garden to garden))
    fun plan(surface: CivTerrainSurface) = CivsSettlementPlans.prepareDevelopmentGrowth(city, templates, surface,
        CivAutonomousAccess(), listOf(hall.type, hut.type), null, emptyList(), grid)
    val ground = CivTerrainSurface(-64, 320, buildMap {
        for (x in -95..97) for (z in -97..95) {
            val hill = 67 - maxOf(0, abs(x + 8) - 5, abs(z - 9) - 1)
            put(civsTerrainKey(x, z), CivTerrainSurfaceColumn(maxOf(62, hill, 67 - abs(x) - abs(z)), true))
        }
    })
    fun west(plan: CivSettlementPlan): Int {
        val gardenSite = plan.plots.single { it.isGarden() && it.building.anchor.x < 0 }
        val route = plan.routes.getValue(gardenSite.building.id.toString())
        return CivsAutonomousTerraform.roadProfile(route).getValue(civsTerrainKey(-26, 9)).y
    }
    test("a high middle of the square does not force both low wings onto a five block bank") {
        val plan = plan(ground)
        val b = plan.plots.single { it.building.type == BuildingType.BUILDER_HUT }
        b.envelope.min.x shouldBe -26
        b.envelope.min.z shouldBe 11
        b.building.anchor.y shouldBe 62
        west(plan) shouldBe 64
        plan.plots.count { it.isGarden() } shouldBe 2
    }
    test("the original approach remains available when the lower landing cannot clear the high centre") {
        val ridge = ground.copy(columns = ground.columns + (civsTerrainKey(0, 8) to CivTerrainSurfaceColumn(72, true)))
        val plan = plan(ridge)
        plan.plots.count { it.building.type == BuildingType.BUILDER_HUT } shouldBe 1
        west(plan) shouldBe 67
    }

    // These are mandatory exits, not optional garden walks. The first two street
    // rows past either garden are flat even if the hall itself can be lowered.
    for (x in listOf(-27, 11)) test("a high exit at x=$x must still serve both first producers after the hut") {
        var surface = ground.copy(columns = ground.columns + (civsTerrainKey(x, 8) to CivTerrainSurfaceColumn(70, true)))
        val types = listOf(BuildingType.BUILDER_HUT, BuildingType.FORESTER, BuildingType.QUARRY)
        val catalog = settlementPlanTemplates(types) + templates
        var live = city
        var access = CivAutonomousAccess()
        for (type in types) {
            val profile = live.buildings.map { it.type } + type
            val plan = CivsSettlementPlans.prepareDevelopmentGrowth(live, catalog, surface, access,
                profile, null, emptyList(), grid)
            val adopted = live.copy(autonomy = requireNotNull(live.autonomy).copy(plan = plan, layoutHalfWidth = plan.halfWidth))
            CivsSettlementPlans.validate(adopted, plan)
            val plot = requireNotNull(CivsSettlementPlans.next(adopted, type))
            val building = plot.building
            val route = plan.routes.getValue(building.id.toString())
            route.last() shouldBe building.entrance
            for ((id, previous) in access.routes) plan.routes[id.toString()] shouldBe previous
            live = adopted.copy(buildings = adopted.buildings + building.copy(phase = BuildingPhase.ACTIVE))
            access = access.copy(routes = access.routes + (building.id to route))
            val floors = CivsAutonomousTerraform.roadProfile(route)
            surface = surface.copy(columns = surface.columns + floors.mapValues { CivTerrainSurfaceColumn(it.value.y, true) })
        }
    }

    test("a rise beyond the garden still has to fit after the second flat junction") {
        val high = ground.copy(columns = ground.columns + (1..12).associate { step ->
            civsTerrainKey(-26 - step, 8) to CivTerrainSurfaceColumn(68, true)
        })
        val grade = CivsBlockGrade(high)
        val start = CivPosition(-26, 68, 8)
        grade.landing(start, 68)
        grade.landing(start.copy(x = -31))
        grade.canLeaveGarden(start, -1, 0, 65) shouldBe false
    }

    test("an already signed hall exit keeps the original court") {
        val exit = city.buildings.single().entrance
        val access = CivAutonomousAccess(paidHallLeadOut = listOf(exit, exit.copy(z = 1), exit.copy(z = 2)))
        val planned = CivsSettlementPlans.prepareDevelopmentGrowth(city, templates, ground, access,
            listOf(hall.type, hut.type), null, emptyList(), grid)
        west(planned) shouldBe 67
    }

    // The low rear corner lies off the approach. At normal court height only the
    // hut's nine samples and the two verges can justify lifting its terrace.
    val corner = civsTerrainKey(-26, 29)
    val flat = CivTerrainSurfaceColumn(67, true)
    val shelf = ground.copy(columns = ground.columns.keys.associateWith {
        if (it == corner) CivTerrainSurfaceColumn(62, true) else flat
    })
    test("one low back corner may lift the first hut by two without moving the court") {
        val planned = plan(shelf)
        west(planned) shouldBe 67
        val b = planned.plots.single { it.building.type == BuildingType.BUILDER_HUT }.building
        b.anchor.y shouldBe 64
        planned.routes.getValue(b.id.toString()).last() shouldBe b.entrance
    }

    test("a protected approach or an adopted plan keeps the original hut level") {
        val retained = CivAutonomousAccess(pavedWalks = setOf(civsTerrainKey(-13, 6)))
        fun prepare(source: Settlement, access: CivAutonomousAccess) = CivsSettlementPlans.prepareDevelopmentGrowth(
            source, templates, shelf, access, listOf(hall.type, hut.type), null, emptyList(), grid)
        val signed = prepare(city, retained)
        signed.plots.single { it.building.type == hut.type }.building.anchor.y shouldBe 62
        val adopted = city.copy(autonomy = requireNotNull(city.autonomy).copy(plan = signed, layoutHalfWidth = signed.halfWidth))
        val next = prepare(adopted, CivAutonomousAccess())
        next.plots shouldBe signed.plots
        next.routes shouldBe signed.routes
    }

    test("the hut needs nine natural samples and both dry verges before lifting") {
        val blocks = CivsTownBlocks(city.buildings.single(), grid)
        fun raised(columns: Map<Long, CivTerrainSurfaceColumn>): Boolean {
            var changed = false
            blocks.grade(shelf.copy(columns = columns), 68) { changed = true }
            return changed
        }
        val inputs = buildMap {
            for (x in listOf(-26, -17, -8)) for (z in listOf(11, 20, 29))
                put(civsTerrainKey(x, z), shelf.columns.getValue(civsTerrainKey(x, z)))
            for (z in listOf(6, 10)) put(civsTerrainKey(-13, z), shelf.columns.getValue(civsTerrainKey(-13, z)))
        }
        raised(inputs) shouldBe true
        for ((key, sample) in inputs) {
            raised(inputs - key) shouldBe false
            raised(inputs + (key to sample.copy(loaded = false))) shouldBe false
            raised(inputs + (key to sample.copy(natural = false, dirtPath = true))) shouldBe false
            raised(inputs + (key to sample.copy(waterTopY = sample.groundY + 1))) shouldBe false
        }
        // One verge two blocks above the lowest point is still insufficient.
        raised(inputs + (civsTerrainKey(-13, 6) to CivTerrainSurfaceColumn(64, true))) shouldBe false
    }
})
