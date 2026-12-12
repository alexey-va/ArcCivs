package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

class CivsSnapshotIntegrityTest : FunSpec({
    test("a stored road covers every column once even when the height or order changes") {
        val start = CivPosition(-1, 64, -1)
        val end = CivPosition(0, 65, 0)
        val cells = listOf(start, end, start.copy(z = 0), end.copy(z = -1))
        val road = CivBuilding(UUID(0, 1), BuildingType.ROAD, 1, start, 270, "fixture/road",
            CivBox(start, end), start, BuildingPhase.ACTIVE, transit = cells)
        val city = Settlement(UUID(0, 2), UUID(0, 3), "Test", UUID(0, 4), start, 8, "test", Stock(), listOf(road), emptyList())
        fun valid(candidate: CivBuilding) = CivsSnapshotValidation.validBuilding(city, candidate)
        valid(road.copy(transit = cells.reversed())) shouldBe true
        valid(road.copy(transit = cells.dropLast(1) + start.copy(y = 65))) shouldBe false
        valid(road.copy(transit = cells.dropLast(1) + end.copy(z = 1))) shouldBe false
        valid(road.copy(transit = cells.drop(1))) shouldBe false
        valid(road.copy(transit = null)) shouldBe false
        valid(road.copy(rotation = 360)) shouldBe false
        valid(road.copy(rotation = 45)) shouldBe false
    }

    test("a mine seal accepts only the canonical decimal key of a planned cut") {
        val mine = spatialBuilding("medievaloak", "miner", 1, CivPosition(0, 63, 0))
        val plan = requireNotNull(CivsMinePlan.forBuilding(mine))
        val key = CivsMineProgress.key(plan.plannedCuts.first { it.x >= 0 })
        fun valid(encoded: String) = CivsMineProgress.valid(plan, CivMinePlanState(plan.version, 0,
            sectionSteps = emptyMap(), seals = mapOf(encoded to "minecraft:cobblestone")))
        valid(key) shouldBe true
        for (invalid in listOf("+$key", "0$key", "$key,", "$key,1", key.substringBeforeLast(','),
                "0,,0", "2147483648,0,0", "-2147483649,0,0", "0".repeat(36))) valid(invalid) shouldBe false
    }
})
