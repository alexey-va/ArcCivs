package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.util.UUID

class CivsParkLayoutTest : FunSpec({
    // Offset fixture covers both native WorldEdit origins and normalized source coordinates.
    fun p(x: Int, y: Int, z: Int) = ArcSchematicPoint(x - 6, y - 1, z - 11)
    val entrance = p(6, 1, 11)
    val marker = p(7, 2, 10)
    val plot = CivBuilding(UUID(0, 1), BuildingType.DECORATION, 1, CivPosition(0, 63, 0), 0, CivsParks.SMALL_PARK,
        CivBox(CivPosition(-6, 62, -11), CivPosition(3, 68, -1)), CivPosition(0, 64, 0), BuildingPhase.CONSTRUCTING)
    val cells = buildMap {
        for (x in 0..9) for (z in 0..10) {
            put(p(x, 0, z), "minecraft:cobblestone")
            put(p(x, 1, z), "minecraft:gravel")
        }
        put(p(4, 2, 5), "minecraft:acacia_fence[east=false,north=false,south=false,waterlogged=false,west=false]")
        put(p(1, 6, 1), "minecraft:barrier")
        put(marker, "minecraft:structure_void")
    }
    fun snapshot(origin: ArcSchematicPoint = entrance, blocks: Map<ArcSchematicPoint, String> = cells) =
        BlueprintCellsSnapshot(p(0, 0, 0), p(9, 6, 10), origin, blocks)

    test("the Acacia walk keeps its approach and foundation and places two supported lights off the path") {
        val source = snapshot()
        val changes = civsParkLayout(source)
        changes.keys.none { it.z >= p(0, 0, 9).z || it.y == source.minimum.y || it == p(1, 6, 1) } shouldBe true
        val revised = snapshot(blocks = cells + changes)
        CivsBlueprintGeometry.entrance(revised) shouldBe CivsBlueprintGeometry.entrance(source)
        CivsBlueprintGeometry.controlMarker(revised) shouldBe marker
        val graph = CivsAuthoredInterior(plot, revised, setOf("acacia_leaves", "acacia_stairs"))
        val route = listOf(6 to 10, 6 to 9, 6 to 8, 6 to 7, 5 to 7, 5 to 6, 5 to 5, 4 to 5, 4 to 4, 3 to 4, 2 to 4, 1 to 4, 0 to 4)
        route.all { (x, z) -> p(x, 2, z) in graph.reachable } shouldBe true
        changes.filterValues { it == "minecraft:torch" }.keys shouldBe setOf(p(0, 4, 5), p(7, 4, 7))
        for (light in changes.filterValues { it == "minecraft:torch" }.keys) {
            for (dy in 1..2) changes.getValue(light.copy(y = light.y - dy)).startsWith("minecraft:acacia_fence[") shouldBe true
        }
        MockBukkitTestRuntime.open().use {
            val plan = CivPlacementPlan(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), plot,
                revised.blocks().map { CivPlanBlock(CivPosition(it.position.x, it.position.y, it.position.z), "minecraft:air", it.blockData) })
            val bill = CivsMaterials.required(plan)
            bill.values.sum() shouldBe 259L
            CivsDecorationCost.cost(bill) shouldBe Stock(15, 244, 0)
        }
    }

    test("other decorations and changed source geometry keep their original capture") {
        fun prepared(building: CivBuilding, source: BlueprintCellsSnapshot) = CivsBlueprintInteriors.schematic(building, source, 4671)
        (prepared(plot, snapshot()) != null) shouldBe true
        prepared(plot.copy(schematicId = CivsParks.BENCH), snapshot()) shouldBe null
        prepared(plot, snapshot(entrance.copy(x = 1))) shouldBe null
        prepared(plot, snapshot(blocks = cells - marker)) shouldBe null
        prepared(plot, snapshot(blocks = cells + (p(5, 2, 4) to "minecraft:chest[facing=south,type=single,waterlogged=false]"))) shouldBe null
    }
})
