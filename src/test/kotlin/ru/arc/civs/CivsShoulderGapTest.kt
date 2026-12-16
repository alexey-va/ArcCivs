package ru.arc.civs

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CivsShoulderGapTest : FunSpec({
    val route = (9647 downTo 9639).map { z -> CivPosition(12316, 69 + (9645 - z).coerceIn(0, 3), z) }
    val rim = CivPosition(12320, 66, 9641)
    val house = settlementPlanTemplates().getValue(BuildingType.HOUSE).first.copy(anchor = rim,
        bounds = CivBox(rim, CivPosition(12327, 74, 9648)), entrance = route.last())
    val shoulder = CivTerraformColumn(12320, 9640, 67, 71, 71, supportY = 67, platformShoulderFrom = rim)
    val draft = CivTerraformDraft(house, listOf(shoulder), route, rim.y)
    val grass = "minecraft:grass_block[snowy=false]"
    val air = "minecraft:air"
    fun at(y: Int) = CivPosition(shoulder.x, y, shoulder.z)
    fun sample(p: CivPosition, data: String): CivTerraformCell {
        val empty = data == air || data == "minecraft:cave_air" || data == "minecraft:void_air"
        return CivTerraformCell(p, data, true, !empty && data != "minecraft:water", empty)
    }
    fun slope(gap: Int) = (67..73).associate { y ->
        at(y) to sample(at(y), when {
            y == 67 -> grass
            y <= 67 + gap || y > 71 -> air
            y == 71 -> grass
            y == 70 -> "minecraft:dirt"
            else -> "minecraft:stone"
        })
    }

    test("Auto1 cuts only the soil cap above a dry slot on a surveyed grass shoulder") {
        // The sparse sighting at x12320 z9640 is only actionable once the entire column has been captured.
        for (gap in 0..3) withClue("air above grade: $gap") {
            val cells = slope(gap)
            val plan = CivsAutonomousTerraform.materialize(draft, cells)
            val cap = (71 downTo 68 + gap).map(::at)
            plan.blocks shouldBe cap.map { CivPlanBlock(it, cells.getValue(it).data, air) }
            plan.platformEdgeCells shouldBe cap.toSet()
            plan.blocks.all { CivsAutonomousTerraform.validPlatformEdgeCell(house, it, false, route = route) } shouldBe true
        }
    }

    test("a missing or denied witness, a cave, a tree or an occupied cut stops the whole shoulder chain") {
        val child = shoulder.copy(z = 9639, groundY = 68, supportY = 68, platformShoulderFrom = at(67))
        val chain = draft.copy(columns = listOf(shoulder, child))
        val outer = slope(0).values.associate { c ->
            val p = c.position.copy(z = child.z)
            p to c.copy(position = p)
        }
        val cells = slope(1) + outer
        val preserved = draft.copy(columns = listOf(shoulder.copy(preserve = true)))
        CivsAutonomousTerraform.materialize(preserved, cells).blocks shouldBe emptyList()
        fun untouched(candidate: Map<CivPosition, CivTerraformCell>) {
            CivsAutonomousTerraform.materialize(chain, candidate).blocks shouldBe emptyList()
        }
        for (p in (67..73).map(::at)) {
            untouched(cells - p)
            untouched(cells + (p to cells.getValue(p).copy(safe = false)))
        }
        untouched(cells + (at(69) to cells.getValue(at(69)).copy(solid = false)))
        for ((y, type) in listOf(67 to "bricks", 67 to "gravel", 67 to "air", 68 to "cave_air",
            68 to "void_air", 68 to "water", 69 to "oak_log", 69 to "barrel", 70 to "air",
            71 to "air", 72 to "oak_leaves", 73 to "spruce_log"))
            untouched(cells + (at(y) to sample(at(y), "minecraft:$type")))
        untouched(slope(4) + outer)
        CivsAutonomousTerraform.materialize(draft.copy(route = emptyList()), cells).blocks shouldBe emptyList()
    }

    test("all nine new stair beds are supported bottom up before their three complete rows are planned") {
        val treads = CivsAutonomousTerraform.roadProfile(route).values.filter { it.z in 9642..9644 }
        val columns = treads.map { p -> CivTerraformColumn(p.x, p.z, p.y, p.y, p.y, supportY = p.y - 4) }
        // Recreate two and three missing layers at z9643 and z9644 with an explicit solid bottom.
        fun depth(p: CivPosition) = p.z - 9641
        val cells = buildMap {
            for (p in treads) for (dy in -4..2) {
                val q = p.copy(y = p.y + dy)
                put(q, sample(q, when {
                    dy == 0 -> grass
                    dy < -depth(p) -> "minecraft:stone"
                    else -> air
                }))
            }
        }
        val terrain = CivsAutonomousTerraform.materialize(draft.copy(columns = columns), cells)
        for (p in treads) {
            val journal = terrain.blocks.filter { it.position.x == p.x && it.position.z == p.z }
            journal.map { it.position.y } shouldBe (p.y - depth(p)..p.y).toList()
            journal.last().after shouldBe CivsStreetStairs.BED
            journal.dropLast(1).all { it.before == air && it.after in setOf("minecraft:dirt", "minecraft:stone") } shouldBe true
        }
        val city = settlementPlanCity()
        val plan = CivPlacementPlan(house.id, city.id, city.worldId, house, emptyList(), terrain = terrain)
        val rows = CivsStreetStairs.batches(plan, "medieval", civsTerraformBatches(plan).size)
        rows.size shouldBe 3
        rows.flatMap { requireNotNull(it.stair).cells }.map { it.position }.toSet() shouldBe treads.toSet()
    }
})
