package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CivsSiteEdgePreferenceTest : FunSpec({
    val city = settlementPlanCity().copy(autonomy = CivAutonomy(layoutHalfWidth = 48))
    val hut = BuildingType.BUILDER_HUT
    val current = settlementPlanTemplates().getValue(hut).first.copy(
        bounds = CivBox(CivPosition(-6, 0, -13), CivPosition(6, 7, -1)))
    val templates = settlementPlanTemplates() + (hut to (current to current.copy(level = hut.maxLevel)))
    val profile = listOf(BuildingType.TOWN_HALL, hut)
    fun plan(at: Settlement, field: CivTerrainSurface) =
        CivsSettlementPlans.prepare(at, templates, field, CivAutonomousAccess(), profile = profile)
    fun field(delta: Int) = CivTerrainSurface(-64, 320, buildMap {
        for (x in -96..96) for (z in -96..96) {
            val y = when {
                x in -9..9 && z in -35..-30 -> 64 + delta
                x in -9..9 && z in -29..-17 -> 64
                x in -5..5 && z in -10..4 -> 64
                else -> 64 + Math.floorMod(x + z, 2)
            }
            put(civsTerrainKey(x, z), CivTerrainSurfaceColumn(y, true))
        }
    })
    for (delta in listOf(4, -3)) test("a new hut avoids a long exposed face of $delta blocks when a gentle site fits") {
        val surface = field(delta)
        val accepted = plan(city, surface)
        val plot = accepted.plots.single { it.building.type == hut }
        val building = plot.building
        val box = plot.envelope
        val edges = buildList {
            for (x in box.min.x..box.max.x) {
                add(surface.at(x, box.min.z - 1)!!.groundY)
                add(surface.at(x, box.max.z + 1)!!.groundY)
            }
            for (z in box.min.z..box.max.z) {
                add(surface.at(box.min.x - 1, z)!!.groundY)
                add(surface.at(box.max.x + 1, z)!!.groundY)
            }
        }
        edges.maxOf { kotlin.math.abs(it - building.anchor.y) } shouldBe 1
        val route = accepted.routes.getValue(building.id.toString())
        route.first() shouldBe city.buildings.single().entrance
        route.last() shouldBe building.entrance
        city.buildings.size shouldBe 1
        city.autonomy!!.plan shouldBe null
    }

    test("a previously reserved hut and its road stay at the accepted site even if a different plot would score better") {
        val first = plan(city, field(0))
        val reserved = first.plots.single { it.building.type == hut }
        reserved.building.anchor shouldBe CivPosition(-2, 64, -17)
        val adopted = city.copy(autonomy = city.autonomy!!.copy(plan = first))
        val next = plan(adopted, field(4))
        next.plots.single { it.building.type == hut } shouldBe reserved
        val id = reserved.building.id.toString()
        next.routes.getValue(id) shouldBe first.routes.getValue(id)
        CivsSettlementPlans.current(adopted) shouldBe first
    }
})
