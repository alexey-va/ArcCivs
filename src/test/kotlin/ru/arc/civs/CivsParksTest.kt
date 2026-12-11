package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

class CivsParksTest : FunSpec({
    test("active catalogue prefers a local park then a small fallback before ordinary scenery") {
        val type = BuildingType.DECORATION
        val garden = catalogFamily("ancientathens", type, "decorations/parks/small_park1", 1, "6da13a10aa01a84c3f62")
        val bench = catalogFamily("acacia", type, "decorations/parks/bench", 1, "d00b2cf955ffcfd21556")
        val small = catalogFamily("acacia", type, "decorations/parks/smallpark", 1, "cfb1a1b9d54cff3b2cc3")
        val houses = catalogFamily("village", BuildingType.HOUSE, "houses/house")
        val details = (1..34).flatMap { catalogFamily("ancientathens", type, "decorations/arch$it", 1) }
        val catalog = parseCatalog(details + houses + small + bench + garden)
        val choices = catalog.smallDecorations("ancientathens")
        choices.size shouldBe 32
        choices.first().label shouldBe "small_park1"
        choices.drop(1).take(2).map { it.id } shouldBe listOf(CivsParks.SMALL_PARK, CivsParks.BENCH)
        catalog.smallDecorations("acacia").map { it.id } shouldBe listOf(CivsParks.SMALL_PARK, CivsParks.BENCH)
        catalog.smallDecorations("village").first().id shouldBe CivsParks.SMALL_PARK
        catalog.choices(type, "village").isEmpty() shouldBe true
        parseCatalog(houses, small).smallDecorations("village").isEmpty() shouldBe true
        CivBlueprintCatalog.EMPTY.smallDecorations("acacia").isEmpty() shouldBe true
    }

    test("visits approach a finished park without entering its protected plot or another floor") {
        val door = CivPosition(0, 64, 0)
        val plot = CivBuilding(UUID(0, 3), BuildingType.DECORATION, 1, door, 0, CivsParks.SMALL_PARK,
            CivBox(CivPosition(-4, 63, 1), CivPosition(5, 69, 11)), door, BuildingPhase.ACTIVE)
        val city = Settlement(UUID(0, 1), UUID(0, 2), "Village", UUID(0, 4), door, 128, "test",
            Stock(), listOf(plot), emptyList())
        val territory = CivRouteTerritory(city)
        territory.nearPark(door.point()) shouldBe true
        territory.nearPark(door.copy(y = 58).point()) shouldBe false
        territory.parkForWalk(door.copy(x = 12).point()) shouldBe door.point()
        territory.parkForWalk(door.copy(x = 17).point()) shouldBe null
        territory.parkForWalk(door.point()) shouldBe null
        territory.allows(door.copy(z = 2), emptySet(), null) shouldBe false
        for (other in listOf(plot.copy(phase = BuildingPhase.CONSTRUCTING), plot.copy(schematicId = "decorations/arch"))) {
            val changed = city.copy(buildings = listOf(other))
            territory.matches(changed) shouldBe false
            CivRouteTerritory(changed).nearPark(door.point()) shouldBe false
        }
    }
})
