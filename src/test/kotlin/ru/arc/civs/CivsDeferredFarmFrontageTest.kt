package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CivsDeferredFarmFrontageTest : FunSpec({
    test("the first farm follows the paid road through a single deferred gate to the only dry outer field") {
        val templates = settlementPlanTemplates(CivsAutonomy.profile + BuildingType.DECORATION)
        fun plot(type: BuildingType, x: Int, z: Int, rotation: Int): CivSettlementPlot {
            val (first, last) = templates.getValue(type)
            val anchor = CivPosition(x, 64, z)
            val site = CivsSettlementPlans.at(first, anchor, rotation).copy(phase = BuildingPhase.SITE)
            return CivSettlementPlot(if (type == BuildingType.DECORATION) site.copy(schematicId = CivsParks.SMALL_PARK) else site,
                CivsSettlementPlans.at(last, anchor, rotation).bounds)
        }
        val hall = plot(BuildingType.TOWN_HALL, 0, 0, 0)
        val hut = plot(BuildingType.BUILDER_HUT, -16, 8, 180)
        val forest = plot(BuildingType.FORESTER, 52, -12, 90)
        val quarry = plot(BuildingType.QUARRY, 52, 16, 90)
        val park = plot(BuildingType.DECORATION, 0, 16, 180)
        val built = listOf(hall, hut, forest, quarry)
        val base = settlementPlanCity().copy(radius = 64, inventory = CivInventory(CivStorageMode.PHYSICAL),
            buildings = built.map { it.building.copy(phase = BuildingPhase.ACTIVE) }, autonomy = CivAutonomy(layoutHalfWidth = 40))

        fun road(plot: CivSettlementPlot) = buildList {
            val end = plot.building.entrance
            for (z in 0..8) add(CivPosition(0, 65, z))
            for (x in 1..kotlin.math.abs(end.x)) add(CivPosition(x * end.x.compareTo(0), 65, 8))
            for (z in 1..kotlin.math.abs(end.z - 8)) add(CivPosition(end.x, 65, 8 + z * end.z.compareTo(8)))
        }
        val paid = CivAutonomousAccess(listOf(hut, forest, quarry).associate { it.building.id to road(it) })
        val roads = paid.routes.mapKeys { it.key.toString() } + (park.building.id.toString() to road(park))
        val frame = CivsSettlementLayout.frame(base)
        val gate = frame.gates.single { it.side == 1 }
        val walls = frame.wallObstacles + frame.gates.filterNot { it == gate }.map { it.passage }
        val prior = CivSettlementPlan(CivsSettlementPlans.VERSION, 2, 40, built + park, roads,
            walls, listOf(gate.passage), listOf(gate.side),
            CivDeferredPerimeter("infrastructure", quarry.building.id, quarry.building.anchor))
        val city = base.copy(autonomy = requireNotNull(base.autonomy).copy(plan = prior))
        CivsSettlementPlans.current(city) shouldBe prior
        val profile = CivsSettlementGrowth.profile(city)
        profile.last() shouldBe BuildingType.FARM

        // Water leaves a narrow approach along the east road and one dry 9 by 9 final envelope.
        val surface = CivTerrainSurface(-64, 320, buildMap {
            for (x in -64..64) for (z in -64..64) {
                val dry = x in -1..1 && z in 0..17 || x in -17..53 && z in 7..9 ||
                    x in 51..53 && z in -13..17 || x in 44..48 && z in 7..53 ||
                    x in 49..57 && z in 48..56
                put(civsTerrainKey(x, z), CivTerrainSurfaceColumn(64, dry, waterTopY = if (dry) null else 64))
            }
        })
        val grown = CivsSettlementPlans.prepareGrowth(city, templates, surface, paid, profile)
        val farm = grown.plots.single { it.building.type == BuildingType.FARM }
        farm.building.entrance shouldBe CivPosition(48, 65, 52)
        farm.envelope shouldBe CivBox(CivPosition(49, 64, 48), CivPosition(57, 76, 56))
        grown.plots - farm shouldBe prior.plots
        grown.routes - farm.building.id.toString() shouldBe prior.routes
        grown.halfWidth shouldBe prior.halfWidth
        grown.walls shouldBe prior.walls
        grown.gates shouldBe prior.gates
        grown.gateSides shouldBe prior.gateSides
        val route = grown.routes.getValue(farm.building.id.toString())
        route.first() shouldBe hall.building.entrance
        route.last() shouldBe farm.building.entrance
        route.any { CivsAutonomousGeometry.horizontalContains(gate.passage, it) } shouldBe true
        route.none { p -> walls.any { CivsAutonomousGeometry.horizontalContains(it, p) } } shouldBe true
        CivsSettlementPlans.validate(city, grown)

        // The far corner belongs only to a future upgrade. Losing it must still invalidate the site.
        val wet = surface.copy(columns = surface.columns + (civsTerrainKey(57, 56) to
            CivTerrainSurfaceColumn(64, false, waterTopY = 64)))
        shouldThrow<CivsRejection> {
            CivsSettlementPlans.prepareGrowth(city, templates, wet, paid, profile)
        }.reason shouldBe "autonomy-no-site"
    }
})
