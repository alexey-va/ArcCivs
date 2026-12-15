package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

class CivsTownBlockGrowthTest : FunSpec({
    val town = settlementPlanCity().copy(inventory = CivInventory(CivStorageMode.PHYSICAL))
    val flat = settlementPlanSurface(town)
    val templates = settlementPlanTemplates()
    val home = templates.getValue(BuildingType.HOUSE).first
    val store = templates.getValue(BuildingType.WAREHOUSE).first

    test("a projected depot can supply a street before its shoulders are graded but a built one cannot be regraded") {
        val warehouse = CivsSettlementPlans.at(store, CivPosition(14, 64, 20), 0).copy(phase = BuildingPhase.ACTIVE)
        val route = (0..20).map { CivPosition(0, if (it in 5..17) 66 else 65, it) } +
            (1..14).map { CivPosition(it, 65, 20) }
        val projected = town.copy(buildings = town.buildings + warehouse)
        val access = CivAutonomousAccess(mapOf(warehouse.id to route))
        val house = CivsSettlementPlans.at(home, CivPosition(7, 64, 14), 0)
        val direct = route.take(15) + CivPosition(1, 66, 14) + (2..7).map { CivPosition(it, 65, 14) }
        val option = CivTerraformOption(house, 0)
        val floors = CivsAutonomousTerraform.roadProfile(route)
        val draft = CivsAutonomousTerraform.draft(projected, option, flat, access, reservedRoute = direct,
            protectedRoadColumns = access.builtRoadColumns(town), plannedFloors = floors)
        draft.route shouldBe direct
        shouldThrow<CivsRejection> {
            CivsAutonomousTerraform.draft(projected, option, flat, access, reservedRoute = direct, plannedFloors = floors)
        }.values["stage"] shouldBe "retained-road-grade"
    }

    test("only a confirmed legacy site may keep untouched level soil under a nominal shoulder") {
        val hut = CivsSettlementPlans.at(templates.getValue(BuildingType.BUILDER_HUT).first,
            CivPosition(3, 64, 32), 0).copy(phase = BuildingPhase.ACTIVE)
        val route = (0..3).map { CivPosition(it, 65, 0) } + (1..32).map { CivPosition(3, 65, it) }
        val access = CivAutonomousAccess(mapOf(hut.id to route))
        val site = CivsSettlementPlans.at(home, CivPosition(7, 64, 18), 0).copy(phase = BuildingPhase.SITE)
        val before = town.copy(buildings = town.buildings + hut)
        val queued = before.copy(buildings = before.buildings + site, constructionQueue = listOf(site.id))
        val bank = (11..17).associate { civsTerrainKey(4, it) to CivTerrainSurfaceColumn(64, true, cleanGrass = true) }
        val meadow = flat.copy(columns = flat.columns + bank)
        val option = CivTerraformOption(site.copy(phase = BuildingPhase.CONSTRUCTING), 0)
        fun draft(city: Settlement, surface: CivTerrainSurface = meadow, paid: CivAutonomousAccess = access) =
            CivsAutonomousTerraform.draft(city, option, surface, paid, protectedRoadColumns = paid.builtRoadColumns(city))
        val resumed = draft(queued)
        resumed.route.last() shouldBe site.entrance
        resumed.columns.none { !it.preserve && civsTerrainKey(it.x, it.z) in bank } shouldBe true
        val direct = draft(queued.copy(constructionQueue = emptyList()), flat)
        direct.route shouldBe resumed.route
        direct.columns.count { it.verifyUnpavedVerge } shouldBe bank.size
        val moved = queued.copy(buildings = before.buildings + site.copy(rotation = 90))
        shouldThrow<CivsRejection> { draft(moved) }.reason shouldBe "building-overlap"
        shouldThrow<CivsRejection> { draft(before) }.reason shouldBe "building-overlap"
        val occupied = bank.keys.first()
        shouldThrow<CivsRejection> { draft(queued, paid = access.copy(pavedWalks = setOf(occupied))) }
            .reason shouldBe "building-overlap"
        for (c in listOf(CivTerrainSurfaceColumn(64, false, dirtPath = true),
            CivTerrainSurfaceColumn(63, true, cleanGrass = true), CivTerrainSurfaceColumn(64, false))) {
            shouldThrow<CivsRejection> { draft(queued, meadow.copy(columns = meadow.columns + (occupied to c))) }
                .reason shouldBe "building-overlap"
        }
        val onDirt = draft(queued, flat)
        val cells = buildMap {
            for (column in onDirt.columns) for (y in column.supportY..maxOf(column.surfaceY, column.groundY) + 2) {
                val p = CivPosition(column.x, y, column.z)
                put(p, CivTerraformCell(p, if (y <= 64) "minecraft:dirt" else "minecraft:air", true, y <= 64, y > 64))
            }
        }
        val piece = CivPosition(4, 64, 13)
        fun capture(floor: String) = CivsAutonomousTerraform.materialize(onDirt,
            cells + (piece to cells.getValue(piece).copy(data = floor)))
        for (floor in listOf("minecraft:dirt", "minecraft:grass_block[snowy=false]"))
            capture(floor).blocks.none { civsTerrainKey(it.position.x, it.position.z) in bank } shouldBe true
        for (floor in listOf("minecraft:coarse_dirt", "minecraft:andesite", "minecraft:dirt_path", "minecraft:barrel"))
            shouldThrow<CivsRejection> { capture(floor) }.reason shouldBe "building-overlap"
    }

    test("an offset entrance cannot take a shortcut down the side lane through its own plot") {
        val hall = town.buildings.single().copy(bounds = CivBox(CivPosition(-11, 64, -24), CivPosition(11, 76, -1)))
        val city = town.copy(buildings = listOf(hall))
        val house = home.copy(bounds = CivBox(CivPosition(-5, 0, -7), CivPosition(3, 7, -1)))
        val streets = requireNotNull(CivsTownStreets.plan(city, flat))
        val bays = streets.lanes(city, house, house, emptyMap())
        val site = CivsSettlementPlans.at(house, CivPosition(17, 64, -26), 180)
        site.bounds.min.x shouldBe 14
        streets.route(site, flat, emptyMap(), lanes = bays) shouldBe null
    }

    test("a deeper house template first seen after the warehouse keeps the existing rear junction") {
        val hall = town.buildings.single().copy(bounds = CivBox(CivPosition(-9, 64, -22), CivPosition(11, 76, -1)))
        val city = town.copy(buildings = listOf(hall))
        val warehouse = store.copy(bounds = CivBox(CivPosition(-9, 0, -22), CivPosition(11, 15, -1)))
        val first = requireNotNull(CivsTownStreets.plan(city, flat))
        val lane = first.lanes(city, warehouse, warehouse, emptyMap()).single()
        lane.street shouldBe -27
        val built = CivsSettlementPlans.at(warehouse, lane.bay.first.copy(y = 64), 0).copy(phase = BuildingPhase.ACTIVE)
        val road = requireNotNull(first.route(built, flat, emptyMap(), lanes = listOf(lane)))
        val grown = city.copy(buildings = listOf(hall, built))
        val house = home.copy(bounds = CivBox(CivPosition(-10, 0, -16), CivPosition(7, 10, -1)))
        val next = requireNotNull(CivsTownStreets.plan(grown, flat, house to house))
        val standing = road.associateBy { civsTerrainKey(it.x, it.z) }
        val lanes = next.lanes(grown, house, house, standing)
        lanes.map { it.street }.distinct() shouldBe listOf(-27)
        val branch = lanes.first { it.bay.first.x > 0 && it.bay.first.z < -27 }
        val site = CivsSettlementPlans.at(house, branch.bay.first.copy(y = 64), 0)
        val walk = requireNotNull(next.route(site, flat, standing, lanes = lanes))
        walk.take(road.size - 3) shouldBe road.dropLast(3)
        next.lanes(grown, house, house, standing - civsTerrainKey(-12, -16)).isEmpty() shouldBe true
    }

    test("three compact towns grow one plot at a time to sixteen houses without moving the first block") {
        val board = CivsSettlementPlans.at(planBoardFixtureBuilding(), CivPosition(-3, 0, -3), 0)
            .copy(phase = BuildingPhase.CONSTRUCTING)
        val garden = CivBuilding(UUID(982, 1), BuildingType.DECORATION, 1, CivPosition(0, 0, 0), 0,
            CivsParks.SMALL_PARK, CivBox(CivPosition(-6, -1, -11), CivPosition(3, 5, -1)),
            CivPosition(0, 1, 0), BuildingPhase.CONSTRUCTING)
        val maps = templates + (BuildingType.PLAN_BOARD to (board to board)) +
            (BuildingType.DECORATION to (garden to garden))
        val first = listOf(BuildingType.TOWN_HALL, BuildingType.BUILDER_HUT, BuildingType.WAREHOUSE,
            BuildingType.PLAN_BOARD, BuildingType.HOUSE, BuildingType.TAVERN) + List(5) { BuildingType.HOUSE }
        val added = listOf(BuildingType.FORESTER, BuildingType.QUARRY, BuildingType.FARM, BuildingType.GUARD_TOWER,
            BuildingType.UNIVERSITY, BuildingType.SMELTERY, BuildingType.CRUSHER, BuildingType.BLACKSMITH,
            BuildingType.WAREHOUSE, BuildingType.FORESTER, BuildingType.QUARRY, BuildingType.FARM, BuildingType.FARM) +
            List(10) { BuildingType.HOUSE }
        (first + added).groupingBy { it }.eachCount() shouldBe CivsAutonomy.completeProfile.groupingBy { it }.eachCount()
        for (relief in 0..2) {
            var city = town.copy(autonomy = CivAutonomy(layoutHalfWidth = 56))
            val terrain = flat.copyColumns()
            if (relief > 0) terrain.replaceAll { key, c ->
                val x = (key shr 32).toInt()
                val z = key.toInt()
                val rise = if (relief == 1) (z - 13).coerceIn(0, 4) else maxOf(z - 13, -x - 3).coerceIn(0, 5)
                CivTerrainSurfaceColumn(c.groundY + rise, true)
            }
            val surface = flat.copy(columns = terrain)
            var access = CivAutonomousAccess()
            var plan = CivsSettlementPlans.prepare(city, maps, surface, access, profile = first)
            plan.plots.size shouldBe 12
            // Only the newly paid ribbon changes the next survey. An accepted
            // entry, upgrade envelope or shared street may never move.
            for (step in added.indices) {
                for ((id, route) in plan.routes) if (UUID.fromString(id) !in access.routes) {
                    for ((key, p) in CivsAutonomousTerraform.roadProfile(route))
                        terrain[key] = CivTerrainSurfaceColumn(p.y, true)
                }
                city = city.copy(buildings = plan.plots.map { it.building.copy(phase = BuildingPhase.ACTIVE) },
                    autonomy = city.autonomy!!.copy(plan = plan, layoutHalfWidth = plan.halfWidth))
                access = CivAutonomousAccess(plan.routes.mapKeys { UUID.fromString(it.key) })
                val next = CivsSettlementPlans.prepare(city, maps, surface, access, profile = first + added.take(step + 1))
                next.plots.size shouldBe plan.plots.size + 1
                val indexed = next.plots.associateBy { it.building.id }
                for (prior in plan.plots) {
                    val kept = indexed.getValue(prior.building.id)
                    check(kept.envelope == prior.envelope && kept.building.bounds == prior.building.bounds &&
                        kept.building.entrance == prior.building.entrance && kept.building.rotation == prior.building.rotation)
                }
                check(plan.routes.all { (id, route) -> next.routes[id] == route })
                plan = next
            }
            val inside = plan.plots.filterNot { it.building.type in CivsSettlementLayout.exteriorTypes }
            inside.count { it.building.type == BuildingType.HOUSE } shouldBe 16
            val spine = mutableSetOf<Pair<Int, Int>>()
            for ((building) in inside) {
                if (building.type == BuildingType.TOWN_HALL) continue
                val route = plan.routes.getValue(building.id.toString())
                val facing = CivsAutonomousGeometry.frontage(building)
                val entry = building.entrance
                route.last() shouldBe entry
                route[route.lastIndex - 1] shouldBe entry.copy(x = entry.x + facing.x, z = entry.z + facing.z)
                val bends = (1 until route.lastIndex).count { i ->
                    route[i - 1].x != route[i + 1].x && route[i - 1].z != route[i + 1].z
                }
                (bends <= 2) shouldBe true
                route.mapTo(spine) { it.x to it.z }
            }
            // Count only turns that are not serving a branch or crossing.
            val elbows = spine.count { (x, z) ->
                (((x - 1 to z) in spine) xor ((x + 1 to z) in spine)) &&
                    (((x to z - 1) in spine) xor ((x to z + 1) in spine))
            }
            (elbows <= 6) shouldBe true
            (spine.size <= 340) shouldBe true
            (inside.maxOf { it.envelope.max.x } - inside.minOf { it.envelope.min.x } < 85) shouldBe true
            (inside.maxOf { it.envelope.max.z } - inside.minOf { it.envelope.min.z } < 85) shouldBe true
        }
    }
})
