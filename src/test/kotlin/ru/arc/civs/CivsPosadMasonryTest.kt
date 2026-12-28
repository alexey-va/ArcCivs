package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files
import java.nio.file.Path

class CivsPosadMasonryTest : FunSpec({
    val base = settlementPlanCity().copy(style = "medievaloak")
    val flat = settlementPlanSurface(base)
    val grid = requireNotNull(CivsPosad.plan(TownGridFixture.town.buildings.single(),
        TownGridFixture.sizes, flat, TownGridFixture.grid))

    fun town(level: Int, posad: Boolean, alongX: Boolean = true, bend: Boolean = false): Settlement {
        fun at(a: Int, d: Int) = if (alongX) CivPosition(a, 64, 36 + d) else CivPosition(36 + d, 64, a)
        val walls = buildList {
            add(CivBox(at(-14, -1), at(-3, 1)))
            add(CivBox(at(3, -1), at(14, 1)))
            if (bend) add(CivBox(at(12, -9), at(14, -2)))
        }
        val plan = CivSettlementPlan(CivsSettlementPlans.VERSION, 0, CivsQuarterPacking.HALF, emptyList(), emptyMap(),
            walls, listOf(CivBox(at(-2, -2), at(2, 2))), listOf(if (alongX) 2 else 1), grid = grid.takeIf { posad })
        return base.copy(buildings = listOf(base.buildings.first().copy(level = level)),
            autonomy = base.autonomy!!.copy(plan = plan)).also { CivsSettlementPlans.validate(it, plan) }
    }

    fun pieces(city: Settlement, surface: CivTerrainSurface = flat): List<CivSettlementPiece> {
        val frame = CivsSettlementLayout.frame(city)
        val layout = CivsSettlementLayout.infrastructure(city, frame, surface, emptyList())
        layout.rejected shouldBe emptyMap()
        layout.perimeterClosed shouldBe true
        return layout.pieces
    }

    test("the tower clears the full uphill passage on both axes and its lamps hang from the original eaves") {
        for (alongX in listOf(true, false)) {
            val city = town(3, true, alongX)
            val ramp = flat.copy(columns = flat.columns.mapValues { (key, c) ->
                if ((if (alongX) key.toInt() else (key shr 32).toInt()) >= 36) c.copy(groundY = 65, topY = 65) else c
            })
            val gate = pieces(city, ramp).single { it.type == BuildingType.GATE }
            val timber = pieces(town(1, true, alongX), ramp).single { it.type == BuildingType.GATE }
            CivsInfrastructureRebuild.gate(timber, city.style, 3, alongX, timber.transit, posad = true).blocks shouldBe gate.blocks
            val cells = gate.blocks.associate { it.position to it.after }
            cells.size shouldBe gate.blocks.size
            gate.transit.size shouldBe 19
            CivsInfrastructureRebuild.validTransit(CivsInfrastructure.building(gate)) shouldBe true
            for (p in gate.transit) for (dy in 0..2) cells[p.copy(y = p.y + dy)] shouldBe "minecraft:air"
            val lamps = cells.filterValues { it.startsWith("minecraft:lantern[hanging=true") }.keys
            lamps.size shouldBe 4
            for (lamp in lamps) cells.getValue(lamp.copy(y = lamp.y + 1)).contains("half=bottom") shouldBe true
            val center = CivsSettlementLayout.frame(city).gates.single().center
            cells.getValue(center.copy(y = 65 + CivsPosadMasonry.GATE_TOP)).startsWith("minecraft:oak_fence[") shouldBe true
            for (side in listOf(-1, 1)) {
                cells[center.copy(x = center.x + side, y = 72)] shouldBe "minecraft:air"
                cells[center.copy(z = center.z + side, y = 72)] shouldBe "minecraft:air"
            }
            val pier = cells.keys.first { p -> p.y == 66 && gate.transit.none { it.x == p.x && it.z == p.z } }
            shouldThrow<CivsRejection> {
                CivsInfrastructureRebuild.gate(gate, city.style, 3, alongX, listOf(pier), posad = true)
            }.reason shouldBe "gate-refit-route-conflict"
        }
    }

    test("timber reserves the final height without placing a tower or wall above the world ceiling") {
        val city = town(1, true)
        val frame = CivsSettlementLayout.frame(city)
        for ((type, top) in listOf(BuildingType.GATE to CivsPosadMasonry.GATE_TOP, BuildingType.WALL to CivsPosadMasonry.WALL_TOP)) {
            for (offset in 0..1) {
                val grade = flat.maxHeight - top - offset
                val high = flat.copy(columns = flat.columns.mapValues { (_, c) -> c.copy(groundY = grade, topY = grade) })
                val layout = CivsSettlementLayout.infrastructure(city, frame, high, emptyList())
                layout.pieces.all { it.bounds.max.y < high.maxHeight } shouldBe true
                layout.pieces.any { it.type == type && it.bounds.max.y == high.maxHeight - 1 } shouldBe (offset == 1)
                if (offset == 0) {
                    layout.pieces.none { it.type == type } shouldBe true
                    layout.perimeterClosed shouldBe false
                    ("outside-world" in layout.rejected) shouldBe true
                }
            }
        }
    }

    test("paid upgrades reproduce the planned contour including its corner and preserve a paid threshold") {
        val initial = town(1, true, bend = true)
        var captures = pieces(initial).map { piece ->
            val b = CivsInfrastructure.building(piece)
            val paid = if (b.type == BuildingType.GATE) listOf(CivPosition(0, 64, 36)) else emptyList()
            val keep = civsPaidGateFloorCells(b, paid)
            CivPlacementPlan(b.id, initial.id, initial.worldId, b, piece.blocks.filterNot { it.position in keep }.map {
                CivPlanBlock(it.position, "minecraft:air", it.after)
            }, capturedSha256 = "a".repeat(64), terrain = if (paid.isEmpty()) null else
                CivTerraformPlan(b.bounds, emptyList(), listOf(b.entrance), 64, 0, 0, paidGateFloors = paid))
        }
        for (level in 2..3) {
            val city = town(level, true, bend = true)
            val target = pieces(city).associateBy { it.id }
            val active = city.copy(buildings = city.buildings + captures.map { it.building.copy(phase = BuildingPhase.ACTIVE) })
            captures = captures.map { source ->
                val next = CivsInfrastructureRebuild.proposal(active, source, source.building.transit.orEmpty())
                val expected = target.getValue(next.building.id)
                val keep = civsPaidGateFloorCells(next.building, source.terrain?.paidGateFloors.orEmpty())
                next.building.bounds shouldBe source.building.bounds
                next.building.transit shouldBe source.building.transit
                next.blocks.associate { it.position to it.after } shouldBe
                    expected.blocks.filterNot { it.position in keep }.associate { it.position to it.after }
                CivsInfrastructureRebuild.matchesSource(source, next) shouldBe true
                next.copy(capturedSha256 = "b".repeat(64))
            }
        }
    }

    test("old profiles keep their original receipts and only the final posad stage requires extra materials") {
        MockBukkitTestRuntime.open().use {
            for (posad in listOf(false, true)) {
                var previous = emptyMap<CivPosition, String>()
                val bills = (1..3).map { stage ->
                    val city = town(stage, posad)
                    val work = pieces(city)
                    System.getenv("CIVS_POSAD_MASONRY_OUT")?.let { output ->
                        val file = (if (posad) "posad" else "legacy") + stage + ".json"
                        Files.writeString(Files.createDirectories(Path.of(output)).resolve(file), Gson().toJson(work))
                    }
                    work.take(2).map { piece ->
                        val plan = CivPlacementPlan(piece.id, city.id, city.worldId, CivsInfrastructure.building(piece),
                            piece.blocks.map { CivPlanBlock(it.position, previous[it.position] ?: "minecraft:air", it.after) })
                        CivsMaterials.required(plan).values.sum()
                    }.also { previous = work.flatMap { it.blocks }.associate { it.position to it.after } }
                }
                bills shouldBe listOf(listOf(83L, 72L), listOf(26L, 66L),
                    if (posad) listOf(77L, 115L) else listOf(21L, 84L))
            }
        }
    }
})
