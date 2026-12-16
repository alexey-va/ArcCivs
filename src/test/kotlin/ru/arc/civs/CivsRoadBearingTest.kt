package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CivsRoadBearingTest : FunSpec({
    test("a new road cap can only gain support across observed ordinary air over solid natural ground") {
        val route = (9647 downTo 9639).map { z -> CivPosition(12316, 69 + (9645 - z).coerceIn(0, 3), z) }
        val building = settlementPlanTemplates().getValue(BuildingType.HOUSE).first.copy(entrance = route.last())
        val column = CivTerraformColumn(12316, 9644, 69, 69, 69, supportY = 65)
        val draft = CivTerraformDraft(building, listOf(column), route, 66)
        fun at(y: Int) = CivPosition(column.x, y, column.z)
        val cells = (65..71).associate { y ->
            val data = when (y) { 65 -> "minecraft:stone"; 69 -> "minecraft:dirt"; else -> "minecraft:air" }
            at(y) to CivTerraformCell(at(y), data, true, data != "minecraft:air", data == "minecraft:air")
        }
        fun fill(sample: Map<CivPosition, CivTerraformCell>, plan: CivTerraformDraft = draft) =
            CivsAutonomousTerraform.materialize(plan, sample).blocks.filter { it.position.y < 69 }.map { it.position.y }
        fill(cells) shouldBe listOf(66, 67, 68)
        fill(cells, draft.copy(columns = listOf(column.copy(preserve = true)))) shouldBe emptyList()
        for (y in 65..68) {
            fill(cells - at(y)) shouldBe emptyList()
            fill(cells + (at(y) to cells.getValue(at(y)).copy(safe = false))) shouldBe emptyList()
        }
        for (kind in listOf("minecraft:cave_air", "minecraft:void_air"))
            fill(cells + (at(67) to cells.getValue(at(67)).copy(data = kind))) shouldBe emptyList()
        for (kind in listOf("minecraft:oak_log", "minecraft:bricks", "minecraft:gravel"))
            fill(cells + (at(65) to cells.getValue(at(65)).copy(data = kind))) shouldBe emptyList()
    }
})
