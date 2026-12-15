package ru.arc.civs

import com.google.gson.Gson
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.verify
import ru.arc.paper.api.ArcSchematicContentPolicy
import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.paper.api.ArcSchematicTransform
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

class CivsHallGardenTest : FunSpec({
    val town = settlementPlanCity().copy(autonomy = CivAutonomy(layoutHalfWidth = 56),
        inventory = CivInventory(CivStorageMode.PHYSICAL))
    val flat = settlementPlanSurface(town)
    val garden = CivsHallGarden.template
    val board = CivsSettlementPlans.at(planBoardFixtureBuilding(), CivPosition(-3, 0, -3), 0)
        .copy(phase = BuildingPhase.CONSTRUCTING)
    val templates = settlementPlanTemplates() + (BuildingType.PLAN_BOARD to (board to board)) +
        (BuildingType.DECORATION to (garden to garden))
    val first = listOf(BuildingType.TOWN_HALL, BuildingType.BUILDER_HUT)
    val early = first + listOf(BuildingType.WAREHOUSE, BuildingType.PLAN_BOARD,
        BuildingType.HOUSE, BuildingType.TAVERN) + List(5) { BuildingType.HOUSE }

    test("mirror the gardens about the actual door on all four sides including a longer flank") {
        val hall = town.buildings.single().copy(anchor = CivPosition(0, 0, 0), entrance = CivPosition(0, 1, 0))
        for (right in listOf(4, 9)) for (turn in 0..3) {
            val shape = hall.copy(bounds = CivBox(CivPosition(-4, 0, -8), CivPosition(right, 12, -1)))
            val b = CivsSettlementPlans.at(shape, town.center, turn * 90)
            val city = town.copy(buildings = listOf(b))
            val front = CivsAutonomousGeometry.frontage(b)
            fun at(x: Int, z: Int) = b.entrance.copy(x = b.entrance.x + x * front.z + z * front.x,
                z = b.entrance.z - x * front.x + z * front.z)
            val plan = CivsSettlementPlans.prepare(city, templates, flat, CivAutonomousAccess(), profile = early)
            val parks = plan.plots.filter { it.isGarden() }
            parks.size shouldBe 2
            parks.map { it.building.id }.distinct().size shouldBe 2
            for ((plot, sign) in parks.zip(listOf(-1, 1))) {
                val g = plot.building
                g.schematicId shouldBe CivsHallGarden.ID
                g.rotation shouldBe b.rotation
                g.entrance shouldBe at(sign * (right + 6), 5)
                CivsSettlementLayout.centralPark(city, g) shouldBe true
                val walk = plan.routes.getValue(g.id.toString())
                walk shouldBe (0..8).map { at(0, it) } + (1..right + 6).map { at(sign * it, 8) } +
                    (7 downTo 5).map { at(sign * (right + 6), it) }
            }
            val notice = plan.plots.single { it.building.type == BuildingType.PLAN_BOARD }.building
            notice.entrance shouldBe at(0, 10)
            notice.rotation shouldBe (b.rotation + 180) % 360
            plan.routes.getValue(notice.id.toString()) shouldBe (0..10).map { at(0, it) }
            plan.plots.filter { it.building.id != b.id }.forEach { plot ->
                for (x in -1..1) for (d in 0..10) {
                    CivsAutonomousGeometry.horizontalContains(plot.envelope, at(x, d)) shouldBe false
                }
            }
        }
    }

    test("a blocked half never leaves a single reserve or prevents the hut") {
        val plan = CivsSettlementPlans.prepare(town, templates, flat, CivAutonomousAccess(), profile = first)
        plan.plots.count { it.isGarden() } shouldBe 2
        for (plot in plan.plots.filter { it.isGarden() }) {
            val blocked = flat.copy(columns = flat.columns.mapValues { (key, p) ->
                val x = (key shr 32).toInt()
                val z = key.toInt()
                if (x in plot.envelope.min.x..plot.envelope.max.x && z in plot.envelope.min.z..plot.envelope.max.z)
                    CivTerrainSurfaceColumn(p.groundY, false) else p
            })
            val retry = CivsSettlementPlans.prepare(town, templates, blocked, CivAutonomousAccess(), profile = first)
            retry shouldBe CivsSettlementPlans.prepare(town, templates - BuildingType.DECORATION,
                blocked, CivAutonomousAccess(), profile = first)
            retry.plots.map { it.building.type } shouldBe first
        }
    }

    test("after reload only the missing wing follows the board, never an unrelated garden") {
        val plan = CivsSettlementPlans.prepare(town, templates, flat, CivAutonomousAccess(),
            profile = early + listOf(BuildingType.FORESTER, BuildingType.QUARRY, BuildingType.FARM))
        val gson = Gson()
        fun reload(city: Settlement) = gson.fromJson(gson.toJson(city), Settlement::class.java)
        val ordinary = plan.plots.filterNot { it.isGarden() }.map { it.building.copy(phase = BuildingPhase.ACTIVE) }
        val wings = plan.plots.filter { it.isGarden() }
        var active = reload(town.copy(autonomy = town.autonomy!!.copy(plan = plan), buildings = ordinary))
        CivsParks.firstGarden(active.copy(buildings = ordinary.filterNot { it.type == BuildingType.PLAN_BOARD }), plan) shouldBe null
        for (wing in wings) {
            val retained = requireNotNull(CivsSettlementPlans.current(active))
            CivsParks.firstGarden(active, retained) shouldBe wing
            val site = active.copy(buildings = active.buildings + wing.building)
            CivsParks.firstGarden(site, retained) shouldBe null
            active = reload(active.copy(buildings = active.buildings + wing.building.copy(phase = BuildingPhase.ACTIVE)))
        }
        CivsParks.firstGarden(active, plan) shouldBe null
        CivsSettlementPlans.next(active, BuildingType.DECORATION) shouldBe null
    }

    test("the walk is three wide and both benches face it across a clear loop") {
        val blocks = CivsHallGarden.blocks()
        blocks.size shouldBe 7 * 7 * 12
        blocks.values.count { it == "minecraft:structure_void" } shouldBe 0
        for ((p, block) in blocks) {
            val mirror = blocks.getValue(p.copy(x = -p.x))
            if (block.contains("stairs")) mirror shouldBe block.replace(if (p.x > 0) "east" else "west",
                if (p.x > 0) "west" else "east") else mirror shouldBe block
        }
        for (z in -7..-1) for (x in -1..1) blocks[CivPosition(x, 0, z)] shouldBe "minecraft:dirt_path"
        for ((floor, data) in blocks) if (data == "minecraft:dirt_path") for (y in 1..2)
            blocks[floor.copy(y = y)] shouldBe "minecraft:air"
    }

    test("the generated source and the actual transformed build agree in each rotation without a control block") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use {
                val root = Files.createTempDirectory("civs-hall-garden")
                val work = ArrayDeque<Runnable>()
                val libraries = BlueprintLibraries(root, Executor { work.addLast(it) }, 4444)
                val bytes = CivsHallGarden.schematic(4444)
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                val cells = CivsHallGarden.blocks().mapKeys { (p, _) -> ArcSchematicPoint(p.x, p.y, p.z) }
                fun snapshot(turns: Int): BlueprintCellsSnapshot {
                    val rotated = cells.mapKeys { (p, _) -> CivsBlueprintGeometry.rotate(p, turns) }
                    val lo = ArcSchematicPoint(rotated.keys.minOf { it.x }, 0, rotated.keys.minOf { it.z })
                    val hi = ArcSchematicPoint(rotated.keys.maxOf { it.x }, 6, rotated.keys.maxOf { it.z })
                    return BlueprintCellsSnapshot(lo, hi, ArcSchematicPoint(0, 0, 0), rotated, hash, "minecraft:air")
                }
                val original = snapshot(0)
                every { libraries.captured.loadVerified("builtin/hall_garden/v1", hash,
                    ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES) } returns CompletableFuture.completedFuture(original)
                every { libraries.captured.transform(original, any()) } answers {
                    CompletableFuture.completedFuture(snapshot(secondArg<ArcSchematicTransform>().quarterTurns))
                }
                try {
                    libraries.subject.use { subject ->
                        for (rotation in listOf(0, 90, 180, 270)) {
                            val id = UUID.randomUUID()
                            val anchor = CivPosition(-34, 65, 103)
                            val result = subject.prepareHallGarden(id, town.worldId, anchor, rotation)
                            result.isDone shouldBe false
                            var remaining = 100
                            while (work.isNotEmpty()) { check(remaining-- > 0); work.removeFirst().run() }
                            val blueprint = result.join()
                            blueprint.building shouldBe CivsSettlementPlans.at(garden, anchor, rotation, id)
                            blueprint.cells.none { it.blockData == "minecraft:structure_void" } shouldBe true
                            val marker = CivsBlueprintGeometry.rotate(ArcSchematicPoint(0, 1, -1), rotation / 90)
                            val position = ArcSchematicPoint(anchor.x + marker.x, anchor.y + marker.y, anchor.z + marker.z)
                            val cell = blueprint.cells.single { it.position == position }
                            cell.blockData shouldBe "minecraft:air"
                            (cell.isAir && !cell.isBarrier) shouldBe true
                            CivsBlueprints.worldCells(blueprint.snapshot, anchor, decoration = true) shouldBe blueprint.cells
                            blueprint.snapshot.blockAt(marker.x, marker.y, marker.z).blockData shouldBe "minecraft:air"
                            blueprint.sourceBytes.contentEquals(bytes) shouldBe true
                            blueprint.materials.isNotEmpty() shouldBe true
                        }
                        Files.readAllBytes(root.resolve("builtin/hall_garden/v1.schem")).contentEquals(bytes) shouldBe true
                        verify(exactly = 4) { libraries.captured.loadVerified("builtin/hall_garden/v1", hash,
                            ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES) }
                    }
                } finally { root.toFile().deleteRecursively() }
            }
        }
    }
})
