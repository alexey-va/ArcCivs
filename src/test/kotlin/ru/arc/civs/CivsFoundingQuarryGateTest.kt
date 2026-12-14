package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CivsFoundingQuarryGateTest : FunSpec({
    val templates = settlementPlanTemplates()
    fun point(x: Int, z: Int, y: Int = 64) = CivPosition(x, y, z)
    fun plot(type: BuildingType, x: Int, z: Int, rotation: Int): CivSettlementPlot {
        val (low, high) = templates.getValue(type)
        val building = CivsSettlementPlans.at(low, point(x, z), rotation, low.id)
        return CivSettlementPlot(building.copy(phase = BuildingPhase.SITE, control = building.bounds.min),
            CivsSettlementPlans.at(high, building.anchor, rotation, low.id).bounds)
    }
    val hall = plot(BuildingType.TOWN_HALL, 0, 0, 0)
    val hut = plot(BuildingType.BUILDER_HUT, 10, 9, 180)
    val forester = plot(BuildingType.FORESTER, -40, 9, 270)
    val plots = listOf(hall, hut, forester)
    val trunk = (0..9).map { point(0, it, 65) }
    val paid = trunk + (1..40).map { point(-it, 9, 65) }
    val old = paid.map { if (it.x in -18..-16) it.copy(y = 66) else it }
    val hutRoute = trunk + (1..10).map { point(it, 9, 65) }
    val access = CivAutonomousAccess(mapOf(hut.building.id to hutRoute, forester.building.id to paid))
    fun box(x: Int, z: Int, endX: Int, endZ: Int) = CivBox(point(x, z), point(endX, endZ))
    val walls = listOf(box(-8, -12, 18, -12), box(18, -11, 18, 22), box(-8, 22, 17, 22),
        box(-8, -11, -8, 6), box(-8, 12, -8, 21))
    val foresterId = forester.building.id.toString()
    // The old gate encoded its east-west axis as east, although the accepted road leaves to the west.
    val prior = CivSettlementPlan(1, 0, 32, plots, mapOf(hut.building.id.toString() to hutRoute, foresterId to old),
        walls, listOf(box(-10, 7, -6, 11)), listOf(1))
    val city = settlementPlanCity().copy(radius = 56, inventory = CivInventory(CivStorageMode.PHYSICAL),
        buildings = plots.map { if (it == hall) it.building else it.building.copy(phase = BuildingPhase.ACTIVE) },
        autonomy = CivAutonomy(layoutHalfWidth = 32, plan = prior),
        roadRouteOverrides = mapOf(foresterId to CivRoadRouteOverride(old, paid)))
    val profile = CivsSettlementGrowth.profile(city)
    val flat = settlementPlanSurface(city)
    val slope = flat.copy(columns = flat.columns + (civsTerrainKey(-5, -12) to CivTerrainSurfaceColumn(69, true)))
    fun grow(town: Settlement = city, surface: CivTerrainSurface = slope, receipts: CivAutonomousAccess = access) =
        CivsSettlementPlans.prepareGrowth(town, templates, surface, receipts, profile)

    test("a new dry gate points out of its actual enclosure") {
        val frame = CivsSettlementLayout.frame(city)
        val fresh = CivsSettlementPerimeter.adapt(city, frame, flat, access.routes, access.routes.values)
        fresh.gates.single().side shouldBe 3
    }

    test("the first quarry reuses the west exit while only the unpaid slope waits") {
        val refusal = shouldThrow<CivsRejection> {
            CivsSettlementPlans.prepare(city, templates, slope, access, profile = profile, halfWidth = 32)
        }
        refusal.values["stage"] shouldBe "infrastructure"
        refusal.values["closed"] shouldBe "false"
        city.roadRouteOverrides!!.getValue(foresterId).validated(city, forester.building)
        val pending = grow()
        val quarry = pending.plots.single { it.building.type == BuildingType.QUARRY }
        val route = pending.routes.getValue(quarry.building.id.toString())
        (quarry.building.entrance.x < -32) shouldBe true
        route.last() shouldBe quarry.building.entrance
        route.filter { it.x in -11..-5 } shouldBe paid.filter { it.x in -11..-5 }
        pending shouldBe prior.copy(revision = 1, plots = plots + quarry,
            routes = prior.routes + (foresterId to paid) + (quarry.building.id.toString() to route),
            deferredPerimeter = CivDeferredPerimeter("infrastructure", quarry.building.id, quarry.building.anchor))
        val gson = Gson()
        val saved = city.copy(autonomy = city.autonomy!!.copy(plan = pending))
        val restarted = gson.fromJson(gson.toJson(saved), Settlement::class.java)
        CivsSettlementPlans.next(restarted, BuildingType.QUARRY) shouldBe quarry
        CivsAutonomy.nextGoal(restarted)?.type shouldBe BuildingType.QUARRY
    }

    test("loss of the paid grade, journal, or native clearance keeps the refusal") {
        shouldThrow<CivsRejection> { grow(town = city.copy(roadRouteOverrides = null)) }
        shouldThrow<CivsRejection> { grow(receipts = access.copy(routes = access.routes - forester.building.id)) }
        for (replacement in listOf(CivTerrainSurfaceColumn(65, true), CivTerrainSurfaceColumn(64, true, topY = 65),
            CivTerrainSurfaceColumn(64, true, loaded = false), CivTerrainSurfaceColumn(64, false, waterTopY = 64))) {
            val changed = slope.copy(columns = slope.columns + (civsTerrainKey(-8, 9) to replacement))
            shouldThrow<CivsRejection> { grow(surface = changed) }
        }
        city.autonomy!!.plan shouldBe prior
    }
})
