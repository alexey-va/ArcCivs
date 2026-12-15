package ru.arc.civs

import com.google.gson.JsonParser
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CivsStreetFlightClearanceTest : FunSpec({
    fun houseRoute(x: Int, z: Int, downhill: Boolean): Pair<Settlement, List<CivPosition>> {
        fun plot(type: BuildingType, at: CivPosition, turn: Int) =
            CivsSettlementPlans.at(settlementPlanTemplates(listOf(type)).getValue(type).first, at, turn)
        val quarry = plot(BuildingType.QUARRY, CivPosition(49, 64, -16), 0).copy(phase = BuildingPhase.ACTIVE)
        val depot = (if (downhill) plot(BuildingType.WAREHOUSE, CivPosition(30, 67, 13), 180)
            else plot(BuildingType.WAREHOUSE, CivPosition(27, 64, 4), 0)).copy(phase = BuildingPhase.ACTIVE)
        val house = if (downhill) plot(BuildingType.HOUSE, CivPosition(x, 64, z), 0)
            .copy(bounds = CivBox(CivPosition(24, 63, -21), CivPosition(45, 83, 3)))
        else plot(BuildingType.HOUSE, CivPosition(x, 67, z), 180)
        val base = settlementPlanCity()
        val city = base.copy(buildings = base.buildings + quarry + depot,
            inventory = CivInventory(CivStorageMode.PHYSICAL), autonomy = CivAutonomy(layoutHalfWidth = 48))
        val lo = if (downhill) 11 else 2
        val hi = if (downhill) 38 else 34
        val trunk = (0..8).map { CivPosition(0, 65, it) } + (1..49).map {
            CivPosition(it, 65 + minOf(it - lo, hi - it).coerceIn(0, 3), 8)
        } + (7 downTo -16).map { CivPosition(49, 65, it) }
        val branch = if (downhill) trunk.take(39) + (9..13).map { CivPosition(30, 68, it) }
        else (0..14).map { CivPosition(it, 65, 0) } + (1..4).map { CivPosition(14, 65, it) } +
            (15..27).map { CivPosition(it, 65, 4) }
        val access = CivAutonomousAccess(mapOf(quarry.id to trunk, depot.id to branch))
        val prior = access.routes.values.flatMap { CivsAutonomousTerraform.roadProfile(it).entries }
            .associate { it.key to it.value.y }
        val surface = settlementPlanSurface(city).let { survey -> survey.copy(columns = survey.columns.mapValues { (key, _) ->
            CivTerrainSurfaceColumn(prior[key] ?: 67, true)
        }) }
        val route = CivsAutonomousTerraform.draft(city, CivTerraformOption(house, 0), surface, access,
            protectedRoadColumns = access.roadColumns(city), preferredRoads = access.routes.values.flatten()
                .mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }).route
        route.last() shouldBe house.entrance
        return city to route
    }

    fun verify(x: Int, z: Int, downhill: Boolean = false) {
        val (city, route) = houseRoute(x, z, downhill)
        (route.zipWithNext().count { (a, b) -> a.y != b.y } >= 3) shouldBe true
        verifyRows(city, route)
    }

    test("return from the landing cannot climb back along a wing") { verify(33, 12) }
    test("the inside of a low bend cannot steal the previous row") { verify(33, 4, downhill = true) }
    test("a level turn cannot replace a side tread even at the correct height") { verify(37, 11) }
    test("a house beyond the flight remains reachable") { verify(34, 14) }

    for ((x, lift) in listOf(-18 to 4, -18 to 5, -20 to 4))
        test("a hairpin leaves both stair wings at their own height, door $x and rise $lift") {
            val base = settlementPlanCity()
            fun plot(type: BuildingType, point: CivPosition, turn: Int) = CivsSettlementPlans.at(
                settlementPlanTemplates(listOf(type)).getValue(type).first, point, turn)
            val depot = plot(BuildingType.WAREHOUSE, CivPosition(-21, 67, -21), 180).copy(phase = BuildingPhase.ACTIVE)
            val city = base.copy(buildings = base.buildings + depot, inventory = CivInventory(CivStorageMode.PHYSICAL),
                autonomy = CivAutonomy(layoutHalfWidth = 48))
            val old = listOf(CivPosition(0, 65, 0)) + (0 downTo -11).map { CivPosition(it, 65 + (-it - 7).coerceIn(0, 3), 1) } +
                (0 downTo -21).map { CivPosition(-11, 68, it) } + (-12 downTo -21).map { CivPosition(it, 68, -21) }
            val access = CivAutonomousAccess(mapOf(depot.id to old))
            val prior = CivsAutonomousTerraform.roadProfile(old)
            val survey = settlementPlanSurface(city)
            val surface = survey.copy(columns = survey.columns.mapValues { (key, _) ->
                val px = (key shr 32).toInt()
                val z = key.toInt()
                val ground = if (x == -18) 64 - (z / 3).coerceIn(-8, 8)
                    else if (z in -22..-20 && px in -26..-21) 67 else 70
                CivTerrainSurfaceColumn(prior[key]?.y ?: ground, true)
            })
            val house = plot(BuildingType.HOUSE, CivPosition(x, 67 + lift, -25), 0)
            val route = CivsAutonomousTerraform.draft(city, CivTerraformOption(house, 0), surface, access,
                protectedRoadColumns = access.roadColumns(city), preferredRoads = old.mapTo(hashSetOf()) {
                    civsTerrainKey(it.x, it.z)
                }).route
            route.last() shouldBe house.entrance
            verifyRows(city, route)
        }

    for (first in listOf(4, 3)) test("hall frontage keeps the first row of a side street, descent at $first") {
        val base = settlementPlanCity()
        val hall = base.buildings.single()
        val site = JsonParser.parseString("""{"schematicId":"fixture/hall","level":1,"type":"TOWN_HALL",
            "schematicBounds":{"min":[-4,0,-8],"max":[4,12,-1]},"forecourt":["minecraft:dirt_path"]}""").asJsonObject
        CivsWorksiteLayouts.installCatalog(mapOf(hall.schematicId to site))
        try {
            fun plot(type: BuildingType, point: CivPosition, turn: Int) = CivsSettlementPlans.at(
                settlementPlanTemplates(listOf(type)).getValue(type).first, point, turn).copy(phase = BuildingPhase.ACTIVE)
            val front = plot(BuildingType.BUILDER_HUT, CivPosition(0, 64, 12), 180)
            val depot = plot(BuildingType.WAREHOUSE, CivPosition(-12, 62, 1), 270)
            val city = base.copy(buildings = listOf(hall, front, depot), inventory = CivInventory(CivStorageMode.PHYSICAL),
                autonomy = CivAutonomy(layoutHalfWidth = 48))
            val bounds = CivBox(CivPosition(-16, 59, -2), CivPosition(4, 68, 16))
            val founding = CivPlacementPlan(hall.id, city.id, city.worldId, hall, emptyList(), capturedSha256 = "a".repeat(64))
            fun journal(b: CivBuilding, walk: List<CivPosition>) = CivPlacementPlan(b.id, city.id, city.worldId, b, emptyList(),
                capturedSha256 = "b".repeat(64), terrain = CivTerraformPlan(bounds, emptyList(), walk, b.anchor.y, 0, 0))
            val straight = (0..12).map { CivPosition(0, 65, it) }
            val side = listOf(hall.entrance) + (0..12).map { CivPosition(-it, 65 - (it - first + 1).coerceIn(0, 2), 1) }
            val plans = listOf(founding, journal(front, straight), journal(depot, side))
            val public = requireNotNull(CivAutonomousAccess.from(city, plans).hallApproach(city))
            public.travel(side) shouldBe side
            val net = CivsRoadMaintenance.prepare(city, plans, proposeCuts = false)
            val job = net.jobs.single { it.floor == CivPosition(1 - first, 64, 1) }
            val lanes = requireNotNull(job.stairRow).lanes(job)
            lanes.map { it.floor }.toSet() shouldBe (0..2).map { CivPosition(1 - first, 64, it) }.toSet()
            lanes.all { it.after == CivsSettlementLayout.pathStair(city.style, -1, 0) } shouldBe true
        } finally { CivsWorksiteLayouts.installCatalog(emptyMap()) }
    }

    for (depth in 0..1) test("a hollow after a bend preserves the facing on both flights, depth $depth") {
        val city = settlementPlanCity().copy(inventory = CivInventory(CivStorageMode.PHYSICAL),
            autonomy = CivAutonomy(layoutHalfWidth = 48))
        val house = CivsSettlementPlans.at(settlementPlanTemplates(listOf(BuildingType.HOUSE))
            .getValue(BuildingType.HOUSE).first, CivPosition(8, 66, 16), 180)
        val survey = settlementPlanSurface(city)
        val surface = survey.copy(columns = survey.columns.mapValues { (key, _) ->
            val x = (key shr 32).toInt()
            val z = key.toInt()
            val y = 64 + (x - 5).coerceIn(0, 2) - if (z in 2..7) depth else 0
            CivTerrainSurfaceColumn(y, true)
        })
        val obstacles = listOf(CivBox(CivPosition(-8, 60, 2), CivPosition(6, 80, 13)))
        verifyRows(city, CivsAutonomousTerraform.connection(city, house, surface, CivAutonomousAccess(), obstacles))
    }

    for (nearby in listOf(false, true)) test("a doorway and a parallel road keep the outside tread straight, road=$nearby") {
        fun plot(type: BuildingType, x: Int, y: Int, z: Int, turn: Int) =
            CivsSettlementPlans.at(settlementPlanTemplates(listOf(type)).getValue(type).first,
                CivPosition(x, y, z), turn).copy(phase = BuildingPhase.ACTIVE)
        val base = settlementPlanCity()
        val house = plot(BuildingType.HOUSE, 12, 65, -1, 0)
        val quarry = plot(BuildingType.QUARRY, 20, 64, 3, 180)
        val city = base.copy(buildings = base.buildings + listOfNotNull(quarry.takeIf { nearby }, house),
            inventory = CivInventory(CivStorageMode.PHYSICAL), autonomy = CivAutonomy(layoutHalfWidth = 48))
        fun journal(site: CivBuilding, walk: List<CivPosition>) = CivPlacementPlan(site.id, city.id, city.worldId, site,
            emptyList(), terrain = CivTerraformPlan(CivBox(CivPosition(-1, 64, -2), CivPosition(21, 68, 4)),
                emptyList(), walk, site.anchor.y, 0, 0))
        val paid = (0..3).map { CivPosition(0, 65, it) } + (1..20).map { CivPosition(it, 65, 3) }
        val approach = (0..12).map { CivPosition(it, if (it >= 11) 66 else 65, 0) } + house.entrance
        val rows = CivsRoadMaintenance.prepare(city, listOfNotNull(journal(quarry, paid).takeIf { nearby },
            journal(house, approach)), proposeCuts = false)
        val stair = CivsSettlementLayout.pathStair(city.style, -1, 0)
        val job = rows.jobs.single { it.floor == CivPosition(11, 65, 0) }
        val lanes = requireNotNull(job.stairRow).lanes(job)
        lanes.map { it.floor }.toSet() shouldBe (-1..1).map { CivPosition(11, 65, it) }.toSet()
        lanes.all { it.after == stair } shouldBe true
    }
})

private fun verifyRows(city: Settlement, route: List<CivPosition>) {
    val profile = CivsAutonomousTerraform.roadProfile(route)
    val floors = profile.mapValues { it.value.y }
    val turns = CivsSettlementLayout.turnFloors(route)
    val steps = route.zipWithNext().filter { (a, b) -> a.y != b.y }
    steps.isNotEmpty() shouldBe true
    for ((a, b) in steps) for (lane in -1..1) {
        fun side(p: CivPosition) = CivPosition(p.x + lane * (b.z - a.z), p.y - 1, p.z - lane * (b.x - a.x))
        val high = side(if (a.y > b.y) a else b)
        val low = side(if (a.y > b.y) b else a)
        profile[civsTerrainKey(high.x, high.z)] shouldBe high
        profile[civsTerrainKey(low.x, low.z)] shouldBe low
        val down = CivsSettlementLayout.routeDownhill(high, route)
        down shouldBe low
        CivsSettlementLayout.pathPavement(high, floors, city.style, high in turns, down) shouldBe
            CivsSettlementLayout.pathStair(city.style, low.x - high.x, low.z - high.z)
    }
}
