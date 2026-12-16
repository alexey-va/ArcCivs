package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.math.abs

class CivsQuarterGardenTest : FunSpec({
    val prefix = "civs/builtin/quarter_garden/v1/"
    val garden = CivsQuarterGarden

    test("only canonical bounded ids restore a plot, without loading a world or a schematic") {
        for (w in 5..48) for (d in 5..48) for (v in 0..2) {
            val id = "$prefix${w}x$d/$v"
            val allowed = when {
                w in 5..6 -> d >= 17
                d in 5..6 -> w >= 17
                else -> w * d <= 1200
            }
            garden.isGarden(id) shouldBe allowed
            val plot = garden.fromId(id)
            if (allowed) {
                plot shouldBe garden.template(w, d, v)
                plot!!.schematicId shouldBe id
                plot.bounds shouldBe CivBox(CivPosition(-w / 2, 0, -d), CivPosition(w - w / 2 - 1, 6, -1))
                plot.anchor shouldBe CivPosition(0, 0, 0)
                plot.entrance shouldBe CivPosition(0, 1, 0)
            } else plot shouldBe null
        }
        for (suffix in listOf("", "7x7", "07x7/0", "7x07/0", "7x7/00", "7x7/+1", "7x7/3", "7x7/２",
            "x7/0", "7x/1", "7xx7/0", "7X7/0", "7x+7/0", "7x7/0/", "7x7/1\n", "../7x7/0",
            "4x48/0", "5x16/0", "16x6/2", "6x7/0", "7x49/1", "48x26/2", "2147483647x7/1")) {
            garden.fromId(prefix + suffix) shouldBe null
            garden.isGarden(prefix + suffix) shouldBe false
        }
        garden.isGarden(CivsHallGarden.ID) shouldBe false
        shouldThrow<IllegalArgumentException> { garden.template(Int.MAX_VALUE, Int.MAX_VALUE, 0) }
        shouldThrow<IllegalArgumentException> { garden.blocks(48, 26, 0) }
        shouldThrow<IllegalArgumentException> { garden.schematic("${prefix}7x7/3", 4444) }
    }

    fun unreachable(cells: Set<CivPosition>, starts: Collection<CivPosition>): Set<CivPosition> {
        val remaining = cells.toMutableSet()
        val queue = ArrayDeque(starts)
        while (queue.isNotEmpty()) {
            val p = queue.removeFirst()
            if (!remaining.remove(p)) continue
            queue.add(p.copy(x = p.x - 1))
            queue.add(p.copy(x = p.x + 1))
            queue.add(p.copy(z = p.z - 1))
            queue.add(p.copy(z = p.z + 1))
        }
        return remaining
    }

    test("each gate opens onto one continuous lit walk around planted ground, with seats facing it") {
        val palette = CivsHallGarden.blocks().values.mapTo(mutableSetOf()) { it.substringBefore('[') }
        for ((w, d) in listOf(5 to 17, 17 to 5, 6 to 17, 17 to 6, 5 to 48, 48 to 5, 6 to 46, 46 to 6,
            7 to 7, 7 to 48, 48 to 7, 10 to 8, 11 to 7, 14 to 7, 15 to 17, 17 to 7,
            18 to 14, 21 to 13, 21 to 17, 23 to 26, 34 to 35, 25 to 48, 48 to 25)) for (variant in 0..2) {
            val plot = garden.template(w, d, variant)
            withClue(plot.schematicId) {
                val box = plot.bounds
                val blocks = garden.blocks(w, d, variant)
                blocks.size shouldBe w * d * 7
                blocks.all { (p, state) -> box.contains(p.x, p.y, p.z) && state.substringBefore('[') in palette } shouldBe true
                val paths = blocks.filterValues { it == "minecraft:dirt_path" }.keys
                val lamps = blocks.filterValues { it.startsWith("minecraft:lantern[") }.keys
                val seats = blocks.filterValues { it.startsWith("minecraft:spruce_stairs[") }
                for (x in -1..1) for (z in -2..-1) (CivPosition(x, 0, z) in paths) shouldBe true
                (1..d).all { CivPosition(0, 0, -it) in paths } shouldBe true
                unreachable(paths, listOf(CivPosition(0, 0, -1))).isEmpty() shouldBe true
                val planted = blocks.keys.filterTo(mutableSetOf()) { it.y == 0 && it !in paths }
                val edge = planted.filter { it.x == box.min.x || it.x == box.max.x || it.z == -d || it.z == -1 }
                // A wide straight apron alone is connected but encloses no island.
                unreachable(planted, edge).isNotEmpty() shouldBe true
                paths.all { p -> (1..3).all { blocks[p.copy(y = it)] == "minecraft:air" } } shouldBe true
                paths.all { p -> lamps.any { abs(it.x - p.x) + abs(it.z - p.z) <= 10 } } shouldBe true
                lamps.all { blocks[it.copy(y = 1)] == "minecraft:stone_bricks" } shouldBe true
                (seats.isNotEmpty() && seats.size % 3 == 0) shouldBe true
                seats.all { (p, data) ->
                    val floor = p.copy(y = 0)
                    when (data.substringAfter("facing=").substringBefore(',')) {
                        "east" -> floor.copy(x = p.x - 1)
                        "west" -> floor.copy(x = p.x + 1)
                        "north" -> floor.copy(z = p.z + 1)
                        "south" -> floor.copy(z = p.z - 1)
                        else -> error(data)
                    } in paths
                } shouldBe true
                blocks.any { (p, state) -> p.y == 1 && state.startsWith("minecraft:oak_leaves[") } shouldBe true
                blocks.any { (p, state) -> p.y == 6 && state.startsWith("minecraft:oak_leaves[") } shouldBe true
                blocks.any { (p, state) -> p.y == 1 && state.startsWith("minecraft:oak_log[") } shouldBe true
                blocks.values.any { it in setOf("minecraft:poppy", "minecraft:oxeye_daisy", "minecraft:azure_bluet") } shouldBe true
            }
        }
    }

    test("a captured design is repeatable and its three variants produce different walks and plantings") {
        val layouts = (0..2).map { v ->
            val id = garden.template(25, 48, v).schematicId
            val bytes = garden.schematic(id, 4444)
            garden.schematic(id, 4444).contentEquals(bytes) shouldBe true
            garden.blocks(25, 48, v)
        }
        layouts.map { cells -> cells.filterValues { it == "minecraft:dirt_path" }.keys }.distinct().size shouldBe 3
        layouts.map { cells -> cells.filterValues { it.startsWith("minecraft:oak_log[") }.keys }.distinct().size shouldBe 3
    }
})
