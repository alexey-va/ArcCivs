package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.arc.civs.TownGridFixture.grid
import ru.arc.civs.TownGridFixture.shape
import ru.arc.civs.TownGridFixture.sizes
import ru.arc.civs.TownGridFixture.town
import kotlin.math.abs

class CivsPosadTest : FunSpec({
    val hall = town.buildings.single()
    val flat = settlementPlanSurface(town.copy(radius = 128))
    fun plan(b: CivBuilding = hall, surface: CivTerrainSurface = flat) =
        requireNotNull(CivsPosad.plan(b, sizes, surface, grid))
    val posad = plan()

    test("the whole profile shares the streets in every orientation, including the seven producers outside") {
        val designs = mutableSetOf<List<CivPosadLane>>()
        for (rotation in 0..3) {
            val b = CivsSettlementPlans.at(TownGridFixture.hall, CivPosition(-13, 64, 21), rotation * 90)
            val layout = plan(b)
            layout.validate()
            designs += requireNotNull(layout.posad)
            val blocks = CivsTownBlocks(b, layout)
            val frame = blocks.frame(b.entrance, surface = flat)
            val gates = mutableSetOf<CivPosition>()
            val addresses = mutableSetOf<CivPosition>()
            for ((type, count) in CivsAutonomy.completeProfile.groupingBy { it }.eachCount()) {
                if (type !in sizes) continue
                val house = shape(type)
                val producers = type in CivsSettlementLayout.exteriorTypes
                val sites = if (producers) (0 until count).flatMap { blocks.addresses(house, house, it) }
                    else blocks.addresses(house, house, 0)
                sites.size shouldBe count
                for (site in sites) {
                    addresses.add(site.entry) shouldBe true
                    val walk = blocks.walks(site).first()
                    walk.first() shouldBe b.entrance
                    walk.last() shouldBe site.entry
                    walk.distinct().size shouldBe walk.size
                    walk.zipWithNext().all { (p, q) -> abs(p.x - q.x) + abs(p.z - q.z) == 1 } shouldBe true
                    blocks.approaches(house.copy(entrance = site.entry, rotation = site.turns * 90)).first() shouldBe walk
                    val crossed = frame.gates.filter { it.center in walk }
                    crossed.size shouldBe if (producers) 1 else 0
                    gates += crossed.map { it.center }
                }
            }
            gates.size shouldBe 7
            addresses.size shouldBe 32
        }
        designs.size shouldBe 4
    }

    test("the market faces the shared avenue and opens only when the street has been paid") {
        val market = posad.parks.single { it.market == true }
        val blocks = CivsTownBlocks(hall, posad)
        val t = CivsTownGreen.template(market)
        val door = blocks.address(market, t)
        door.door.v shouldBe CivsTownStreets.CROSS
        val walk = blocks.walks(door).first()
        val built = posad.lots.map { lot ->
            val block = shape(lot.type)
            val site = blocks.address(lot, block)
            val b = CivsSettlementPlans.at(block, site.entry.copy(y = 64), site.turns * 90)
            CivSettlementPlot(b, b.bounds)
        }
        blocks.remainingParks(built, emptySet()) shouldBe emptyList()
        val paid = walk.dropLast(2).mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
        (market in blocks.remainingParks(built, paid)) shouldBe true
        blocks.walkToGarden(walk, paid, emptyMap()) shouldBe true
        for ((i, a) in (posad.lots + posad.parks).withIndex()) for (b in (posad.lots + posad.parks).take(i))
            (maxOf(a.minX - b.maxX, b.minX - a.maxX, a.minZ - b.maxZ, b.minZ - a.maxZ) >= 3) shouldBe true
    }

    test("a pond on a previously dry doorstep changes the sketch and a missing survey cannot reserve a plot") {
        plan() shouldBe posad
        val p = posad.lots.first { it.type == BuildingType.HOUSE }
        val lake = flat.copyColumns()
        for (x in p.minX..p.maxX) for (z in p.minZ..p.maxZ)
            lake[civsTerrainKey(x, z)] = CivTerrainSurfaceColumn(61, true, waterTopY = 64, waterBottomY = 61)
        val changed = plan(surface = flat.copy(columns = lake))
        (changed.lots + changed.parks).none { it.minX <= p.maxX && p.minX <= it.maxX &&
            it.minZ <= p.maxZ && p.minZ <= it.maxZ } shouldBe true
        CivsPosad.plan(hall, sizes, flat.copy(columns = emptyMap()), grid) shouldBe null
    }

    test("a protected block on the approach to the west gate gets a dry three-wide detour") {
        val x = grid.x.first() + 8
        val z = CivsTownStreets.CROSS
        val terrain = flat.copy(columns = flat.columns + (civsTerrainKey(x, z) to CivTerrainSurfaceColumn(64, false)))
        val changed = plan(surface = terrain)
        changed.validate()
        val blocks = CivsTownBlocks(hall, changed)
        val work = shape(BuildingType.FORESTER)
        val door = blocks.addresses(work, work, 0).single()
        val route = blocks.walks(door).first()
        route.none { abs(it.x - x) <= 1 && abs(it.z - z) <= 1 } shouldBe true
        route.last() shouldBe door.entry
        val gate = blocks.frame(town.center, surface = terrain).gates.single { it.center in route }
        (CivsGateCrossing.find(route, gate.center, true) != null) shouldBe true
    }

    test("a curved wall excludes an otherwise free frontage before choosing a workshop family") {
        val blocks = CivsTownBlocks(hall, posad)
        val frame = blocks.frame(town.center, surface = flat)
        val size = CivsQuarterPacking.Size(12, 10, 5)
        val type = BuildingType.STONEMASON
        val all = blocks.workshopLots(type, size, emptyList())
        val first = all.first()
        val obstacle = CivBox(CivPosition(first.minX, 65, first.minZ), CivPosition(first.maxX, 65, first.maxZ))
        val kept = blocks.workshopLots(type, size, emptyList(), frame.copy(wallObstacles = frame.wallObstacles + obstacle))
        (first in kept) shouldBe false
        kept.isNotEmpty() shouldBe true
    }

    test("large upgrade envelopes keep their exact rows, a market and all interior approaches") {
        val large = CivsSettlementPlans.at(FoundingReliefFixture.hall, CivPosition(0, 64, 0), 0)
        val shapes = FoundingReliefFixture.sizes
        val base = requireNotNull(CivsQuarterPacking.plan(large, shapes))
        val dense = requireNotNull(CivsPosad.plan(large, shapes, flat, base))
        dense.validate()
        dense.lots.count { it.type == BuildingType.HOUSE } shouldBe 16
        dense.parks.count { it.market == true } shouldBe 1
        val blocks = CivsTownBlocks(large, dense)
        for ((i, lot) in dense.lots.withIndex()) {
            val s = shapes.getValue(lot.type)
            val actual = CivsGridStreets.frontage(dense, lot, s.door)
            val route = blocks.walks(CivsTownBlocks.Address(CivPosition(actual.x, 65, actual.z), lot.turn,
                actual, lot.district)).first()
            route.last() shouldBe CivPosition(dense.links[i].x, 65, dense.links[i].z)
        }
        val market = dense.parks.single { it.market == true }
        val door = blocks.address(market, CivsTownGreen.template(market))
        blocks.walks(door).first().last() shouldBe door.entry
    }

    test("thirty-three successive growth orders retain every paid road and close the perimeter") {
        val board = CivsSettlementPlans.at(planBoardFixtureBuilding(), CivPosition(-3, 0, -3), 0)
            .copy(phase = BuildingPhase.CONSTRUCTING)
        val templates = (sizes.keys + BuildingType.TOWN_HALL + BuildingType.PLAN_BOARD + BuildingType.DECORATION)
            .associateWith { type ->
                val source = when (type) {
                    BuildingType.TOWN_HALL -> TownGridFixture.hall
                    BuildingType.PLAN_BOARD -> board
                    BuildingType.DECORATION -> CivsHallGarden.template
                    else -> shape(type).copy(control = null)
                }
                source to source
            }
        var city = town.copy(radius = 128)
        val floors = flat.copyColumns()
        val field = flat.copy(columns = floors)
        var access = CivAutonomousAccess()
        var market = false
        fun build(plot: CivSettlementPlot, plan: CivSettlementPlan) {
            val b = plot.building
            val route = plan.routes.getValue(b.id.toString())
            route.last() shouldBe b.entrance
            if (b.schematicId == CivsQuarterGarden.template(15, 9, 3).schematicId) {
                val paid = access.builtRoadColumns(city)
                route.dropLast(2).all { civsTerrainKey(it.x, it.z) in paid } shouldBe true
                market = true
            }
            for ((key, p) in CivsAutonomousTerraform.roadProfile(route))
                floors[key] = CivTerrainSurfaceColumn(p.y, true)
            city = city.copy(buildings = city.buildings + b.copy(phase = BuildingPhase.ACTIVE))
            access = access.copy(routes = access.routes + (b.id to route))
        }
        for (next in CivsAutonomy.completeProfile.filterNot { it == hall.type }) {
            val profile = city.buildings.map { it.type }.filterNot { it == BuildingType.DECORATION } + next
            val previous = city.autonomy?.plan
            val plan = CivsSettlementPlans.prepareDevelopmentGrowth(city, templates, field, access,
                profile, null, emptyList(), if (previous == null) posad else null)
            if (previous != null) {
                plan.walls shouldBe previous.walls
                plan.gates shouldBe previous.gates
            }
            check(access.routes.all { (key, line) -> plan.routes[key.toString()] == line })
            city = city.copy(autonomy = requireNotNull(city.autonomy).copy(plan = plan, layoutHalfWidth = plan.halfWidth))
            CivsSettlementPlans.validate(city, plan)
            build(requireNotNull(CivsSettlementPlans.next(city, next)), plan)
            while (true) build(CivsParks.firstGarden(city, plan) ?: break, plan)
        }
        val accepted = requireNotNull(city.autonomy?.plan)
        market shouldBe true
        city.buildings.count { it.type != BuildingType.DECORATION } shouldBe 34
        accepted.deferredPerimeter shouldBe null
        accepted.gates.size shouldBe 7
    }

    test("founding saves the exact contour and market, invalid streets fail closed, legacy layouts do not change") {
        val hut = shape(BuildingType.BUILDER_HUT)
        val garden = CivsHallGarden.template
        val templates = mapOf(hall.type to (hall to hall), hut.type to (hut to hut), garden.type to (garden to garden))
        val first = CivsSettlementPlans.prepareDevelopmentGrowth(town, templates, flat,
            CivAutonomousAccess(), listOf(hall.type, hut.type), null, emptyList(), posad)
        first.grid shouldBe posad
        first.plots.size shouldBe 4
        first.gates.size shouldBe 7
        (first.walls.size > 11) shouldBe true
        val adopted = town.copy(autonomy = CivAutonomy(plan = first, layoutHalfWidth = first.halfWidth))
        val gson = Gson()
        val loaded = gson.fromJson(gson.toJson(adopted), Settlement::class.java)
        CivsSettlementPlans.current(loaded) shouldBe first
        CivsSettlementLayout.frame(loaded).wallObstacles shouldBe first.walls
        civsPlanBoardLayoutKey(loaded) shouldBe civsPlanBoardLayoutKey(adopted)
        for (bad in listOf(emptyList(), listOf(CivPosadLane(1, 0, 3, 5)), requireNotNull(posad.posad).drop(1)))
            shouldThrow<IllegalArgumentException> { posad.copy(posad = bad).validate() }
        val old = gson.fromJson(gson.toJson(grid), CivTownGrid::class.java)
        old.validate()
        old.posad shouldBe null
        old shouldBe grid
    }
})
