package ru.arc.civs

import com.google.gson.Gson
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class CivsSettlementParkTest : FunSpec({
    // Acacia smallpark is 10 x 7 x 11 with its anchor at (6, 1, 11), just outside the entrance.
    val park = CivBuilding(UUID(982, 1), BuildingType.DECORATION, 1, CivPosition(0, 0, 0), 0,
        CivsParks.SMALL_PARK, CivBox(CivPosition(-6, -1, -11), CivPosition(3, 5, -1)),
        CivPosition(0, 1, 0), BuildingPhase.CONSTRUCTING)
    val templates = settlementPlanTemplates()
    val withPark = templates + (BuildingType.DECORATION to (park to park))

    test("a new town reserves a public garden opposite the hall and still fits all thirty four plots") {
        val city = settlementPlanCity().copy(radius = 128)
        val ground = settlementPlanSurface(city.copy(radius = 127))
        val plan = CivsSettlementPlans.prepare(city, withPark, ground, CivAutonomousAccess())
        val garden = plan.plots.single { it.building.type == BuildingType.DECORATION }
        val id = garden.building.id.toString()
        garden.building.schematicId shouldBe CivsParks.SMALL_PARK
        garden.fortification shouldBe null
        garden.envelope shouldBe garden.building.bounds
        (plan.plots - garden).groupingBy { it.building.type }.eachCount() shouldBe
            CivsAutonomy.completeProfile.groupingBy { it }.eachCount()
        plan.plots[1] shouldBe garden
        CivsSettlementLayout.centralPark(city, garden.building) shouldBe true
        plan.plots.drop(1).all { plan.routes[it.building.id.toString()]?.last() == it.building.entrance } shouldBe true
        val entrance = garden.building.entrance
        val route = plan.routes.getValue(id)
        route.last() shouldBe entrance
        route.first() shouldBe city.buildings.single().entrance
        (CivPosition(0, 65, 8) in route) shouldBe true
        (route.size <= 25) shouldBe true
        val adopted = city.copy(autonomy = city.autonomy!!.copy(plan = plan, layoutHalfWidth = plan.halfWidth))
        val restored = Gson().fromJson(Gson().toJson(adopted), Settlement::class.java)
        CivsSettlementPlans.next(restored, BuildingType.DECORATION) shouldBe garden
        val frame = CivsSettlementLayout.frame(restored)
        val inside = CivsSettlementGrowth.interior(frame)
        val box = garden.envelope
        (box.min.x..box.max.x).all { x -> (box.min.z..box.max.z).all { z -> civsTerrainKey(x, z) in inside } } shouldBe true
        plan.routes.values.all { CivsSettlementLayout.acceptsRoute(frame, it) } shouldBe true
        restored.buildings shouldBe city.buildings
        restored.stock shouldBe city.stock
        System.getenv("CIVS_LAYOUT_PREVIEW_OUT")?.let { directory ->
            val output = Files.createDirectories(Path.of(directory))
            Files.writeString(output.resolve("reserved-park.json"), Gson().toJson(mapOf("plan" to plan)))
        }
    }

    test("a free gate-side yard cannot substitute for a blocked central square, in any orientation") {
        val city = settlementPlanCity()
        val hall = city.buildings.single()
        for (rotation in listOf(0, 90, 180, 270)) {
            val town = city.copy(buildings = listOf(hall.copy(rotation = rotation)))
            fun site(at: CivPosition): CivBuilding {
                val point = CivsSettlementPlans.at(park.copy(entrance = at), hall.anchor, rotation).entrance
                return CivsSettlementPlans.at(park, point, (rotation + 180) % 360)
            }
            CivsSettlementLayout.centralPark(town, site(CivPosition(5, 0, 13))) shouldBe true
            CivsSettlementLayout.centralPark(town, site(CivPosition(-4, 0, 56))) shouldBe false
            CivsSettlementLayout.centralPark(town, site(CivPosition(5, 0, -11))) shouldBe false
        }
        val occupied = hall.copy(id = UUID(982, 2), type = BuildingType.WAREHOUSE,
            bounds = CivBox(CivPosition(-30, 64, 1), CivPosition(30, 72, 36)))
        val blocked = city.copy(buildings = city.buildings + occupied)
        CivsSettlementLayout.candidates(blocked, park, park) shouldBe emptyList()
        CivsSettlementLayout.infill(blocked, park, park) shouldBe emptyList()
    }

    test("the first quarter reserves its garden before housing and keeps all sixteen homes through expansion") {
        var city = settlementPlanCity().copy(autonomy = CivAutonomy(layoutHalfWidth = 32),
            inventory = CivInventory(CivStorageMode.PHYSICAL))
        val ground = settlementPlanSurface(city)
        var access = CivAutonomousAccess()
        var keptAcrossExpansion = false
        val order = CivsAutonomy.baseProfile.filterNot { it == BuildingType.TOWN_HALL } +
            List(CivsAutonomy.HOUSE_COUNT - 1) { BuildingType.HOUSE }
        for (type in order) {
            val prior = CivsSettlementPlans.current(city)
            val reserved = prior?.plots?.singleOrNull { it.building.schematicId == CivsParks.SMALL_PARK }
            val profile = city.buildings.map { it.type } + type
            val offered = if (reserved == null) withPark else templates
            val plan = CivsSettlementPlans.prepareDevelopmentGrowth(city, offered, ground, access, profile, null, emptyList())
            val garden = plan.plots.single { it.building.type == BuildingType.DECORATION }
            if (reserved != null) {
                garden shouldBe reserved
                val id = garden.building.id.toString()
                plan.routes[id] shouldBe requireNotNull(prior).routes[id]
                if (plan.halfWidth > prior.halfWidth) keptAcrossExpansion = true
            }
            val ordinary = plan.plots.filterNot { it.building.type == BuildingType.DECORATION }
            ordinary.size shouldBe profile.size
            for (building in city.buildings) {
                ordinary.single { it.building.id == building.id }.building shouldBe building.copy(phase = BuildingPhase.SITE)
                val id = building.id.toString()
                plan.routes[id] shouldBe access.routes[building.id]
            }
            city = city.copy(buildings = ordinary.map { it.building.copy(phase = BuildingPhase.ACTIVE) },
                autonomy = city.autonomy!!.copy(plan = plan, layoutHalfWidth = plan.halfWidth))
            access = CivAutonomousAccess(plan.routes.mapKeys { UUID.fromString(it.key) }.filterKeys { city.building(it) != null })
        }
        keptAcrossExpansion shouldBe true
        city.buildings.count { it.type == BuildingType.HOUSE } shouldBe CivsAutonomy.HOUSE_COUNT
    }
})
