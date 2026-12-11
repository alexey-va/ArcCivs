package ru.arc.civs

import com.google.gson.Gson
import com.google.gson.JsonParser
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class CivsInfrastructureRebuildTest : FunSpec({
    test("both faces of a sloped arch have supported lamps above the original passage in either direction") {
        for (alongX in listOf(true, false)) for (width in listOf(5, 7)) {
            val (_, capture) = legacyInfrastructureGate(width, alongX)
            val gate = capture.building
            val source = CivSettlementPiece(gate.id, gate.type, gate.bounds, gate.entrance,
                capture.blocks.map { CivSettlementBlock(it.position, it.after) }, requireNotNull(gate.transit))
            val open = CivsInfrastructureRebuild.openColumns(gate.bounds, alongX)
            val footpath = source.transit.filter { (it.x to it.z) in open }
            for (stage in 1..3) {
                val arch = CivsInfrastructureRebuild.gate(source, "medievaloak", stage, alongX, footpath)
                val cells = arch.blocks.associate { it.position to it.after }
                arch.transit.toSet() shouldBe footpath.toSet()
                for (p in footpath) for (dy in 0..2) cells[p.copy(y = p.y + dy)] shouldBe "minecraft:air"
                val lamps = cells.filterValues { it == "minecraft:lantern[hanging=true,waterlogged=false]" }.keys
                lamps.size shouldBe if (stage == 3) 4 else 0
                for (lamp in lamps) {
                    lamp.y shouldBe 69
                    ((if (alongX) lamp.z else lamp.x) in setOf(20, 24)) shouldBe true
                    cells.getValue(lamp.copy(y = lamp.y + 1)).contains("half=bottom") shouldBe true
                }
                cells.count { (_, state) -> state.startsWith("minecraft:oak_stairs[") && "half=top" in state } shouldBe 4
            }
        }
    }

    test("the low wall keeps its stone footings and timber buttresses through the last upgrade") {
        for (alongX in listOf(true, false)) for (side in listOf(-1, 1)) {
            fun column(stage: Int, axis: Int) = CivsInfrastructureRebuild.wallColumn("medievaloak", stage,
                if (alongX) axis else side, 64, if (alongX) side else axis, alongX, 0, 4).map { it.after }
            val previous = column(2, -4)
            val post = column(3, -4)
            post.take(3) shouldBe previous.take(3)
            post[2] shouldBe "minecraft:oak_log[axis=y]"
            val face = column(3, -3)
            face[3].startsWith("minecraft:stone_brick_stairs[") shouldBe true
            face[3].contains("half=top") shouldBe true
            face[4] shouldBe "minecraft:stone_bricks"
            column(3, -2)[4] shouldBe "minecraft:air"
        }
    }

    test("medievaloak five and seven wide sloped gates preserve paid floors and every proven route") {
        MockBukkitTestRuntime.open().use {
            val exports = mutableListOf<Any>()
            for (width in listOf(5, 7)) for (alongX in listOf(true, false)) {
                val (city, source) = legacyInfrastructureGate(width, alongX)
                val witnesses = source.building.transit!!.filter { if (alongX) it.x == 22 else it.z == 22 }
                val target = CivsInfrastructureRebuild.proposal(city, source, witnesses)
                val after = target.blocks.associate { it.position to it.after }
                target.building.bounds shouldBe source.building.bounds
                target.building.entrance shouldBe source.building.entrance
                target.building.transit!!.containsAll(witnesses) shouldBe true
                CivsGateRefit.validTransit(target.building) shouldBe true
                target.blocks.none { it.after.contains("_fence_gate[") } shouldBe true
                target.building.transit!!.forEach { p ->
                    for (dy in 0..2) after[p.copy(y = p.y + dy)] shouldBe "minecraft:air"
                }
                source.building.transit!!.map { it.copy(y = it.y - 1) }.forEach { p ->
                    after[p] shouldBe source.blocks.single { it.position == p }.after
                }
                CivsMaterials.required(target)["COBBLESTONE"] shouldBe null
                CivsInfrastructureRebuild.matchesSource(source, target) shouldBe true
                val edited = target.blocks.toMutableList()
                edited[0] = edited[0].copy(before = "minecraft:diamond_block")
                CivsInfrastructureRebuild.matchesSource(source, target.copy(blocks = edited)) shouldBe false
                exports += mapOf("name" to "gate-$width-${if (alongX) "x" else "z"}", "bounds" to source.building.bounds,
                    "before" to source.blocks, "after" to target.blocks, "transit" to target.building.transit,
                    "materialsBefore" to CivsMaterials.required(source), "materialsRebuild" to CivsMaterials.required(target))
            }
            System.getenv("CIVS_INFRASTRUCTURE_PREVIEW_OUT")?.let { destination ->
                val path = Path.of(destination)
                Files.createDirectories(path.parent)
                Files.writeString(path, Gson().toJson(exports))
            }
        }
    }

    test("later gate stages retain paid proof and never write the floor or its clear passage") {
        val (base, old) = legacyInfrastructureGate(5, true)
        val first = CivsInfrastructureRebuild.proposal(base, old, emptyList())
        val feet = first.building.transit!!.single { it.x == 22 && it.z == 22 }
        val floor = feet.copy(y = feet.y - 1)
        val protected = civsPaidGateFloorCells(first.building, listOf(floor))
        var source = first.copy(blocks = first.blocks.filterNot { it.position in protected }, capturedSha256 = "a".repeat(64),
            terrain = CivTerraformPlan(first.building.bounds, emptyList(), listOf(first.building.entrance), floor.y,
                0, 0, paidGateFloors = listOf(floor)))
        for (stage in 2..3) {
            val active = source.building.copy(phase = BuildingPhase.ACTIVE)
            val city = base.copy(buildings = base.buildings.map { if (it.id == active.id) active else it.copy(level = stage) })
            shouldThrow<CivsRejection> {
                CivsInfrastructureRebuild.proposal(city, source, listOf(feet), survivor = active)
            }.reason shouldBe "gate-refit-route-conflict"
            val refit = CivsInfrastructureRebuild.proposal(city, source, listOf(feet))
            CivsInfrastructureRebuild.stage(refit.building) shouldBe stage
            refit.terrain?.paidGateFloors shouldBe listOf(floor)
            refit.blocks.none { it.position in protected } shouldBe true
            CivsInfrastructureRebuild.matchesSource(source, refit) shouldBe true
            source = refit.copy(capturedSha256 = "b".repeat(64))
        }
    }

    test("side forecourts retain paid access but a route through a solid wing is refused") {
        val (city, source) = legacyInfrastructureGate(7, true)
        val edge = source.building.transit!!.filter { it.x == source.building.bounds.min.x && it.z == 20 }
        val target = CivsInfrastructureRebuild.proposal(city, source, edge)
        target.building.transit!!.containsAll(edge) shouldBe true
        shouldThrow<CivsRejection> { CivsInfrastructureRebuild.proposal(city, source,
            source.building.transit!!.filter { it.x == source.building.bounds.min.x })
        }.reason shouldBe "gate-refit-route-conflict"
    }

    test("a wall beside a quarry keeps its existing solid porch edge and leaves the paid approach open") {
        val base = settlementPlanCity()
        val hall = base.buildings.single().copy(level = 3)
        val quarry = CivsSettlementPlans.at(settlementPlanTemplates().getValue(BuildingType.QUARRY).first,
            CivPosition(11, 64, 21), 90, UUID(224, 40)).copy(phase = BuildingPhase.ACTIVE)
        val bounds = CivBox(CivPosition(10, 64, 20), CivPosition(10, 70, 26))
        val id = UUID(224, 41)
        val wall = CivBuilding(id, BuildingType.WALL, 1, bounds.min, 0,
            CivsInfrastructureRebuild.schematicId(BuildingType.WALL, 2, id), bounds, CivPosition(11, 65, 24),
            BuildingPhase.ACTIVE)
        val city = base.copy(style = "medievaloak", buildings = listOf(hall, quarry, wall))
        val paid = (25 downTo 21).map { CivPosition(11, 65, it) }
        val access = CivAutonomousAccess(routes = mapOf(quarry.id to paid))
        val cells = (20..26).flatMap { z -> CivsInfrastructureRebuild.wallColumn(city.style, 2, 10, 64, z,
            false, 10, 6).map { CivPlanBlock(it.position, "minecraft:air", it.after) } }
        val source = CivPlacementPlan(id, city.id, city.worldId, wall.copy(phase = BuildingPhase.CONSTRUCTING),
            cells, capturedSha256 = "a".repeat(64))
        val edge = CivPosition(10, 65, 21)
        CivsAutonomousGeometry.approach(quarry).contains(edge) shouldBe true
        fun witnesses(routes: CivAutonomousAccess) = CivsInfrastructureRebuild.profileWitnesses(city, routes,
            includePorches = false).filter { CivsAutonomousGeometry.horizontalContains(bounds, it) }
        val proposal = CivsInfrastructureRebuild.proposal(city, source, witnesses(access))
        CivsInfrastructureRebuild.stage(proposal.building) shouldBe 3
        proposal.blocks.none { it.position in paid } shouldBe true
        proposal.blocks.single { it.position == edge }.let { it.after shouldBe it.before }
        val crossed = access.copy(routes = mapOf(quarry.id to listOf(edge, quarry.entrance)))
        shouldThrow<CivsRejection> { CivsInfrastructureRebuild.proposal(city, source, witnesses(crossed)) }
            .reason shouldBe "gate-refit-route-conflict"
        val openPorch = source.copy(blocks = cells.map { if (it.position == edge) it.copy(after = "minecraft:air") else it })
        shouldThrow<CivsRejection> { CivsInfrastructureRebuild.proposal(city, openPorch, witnesses(access)) }
            .reason shouldBe "gate-refit-route-conflict"
    }

    test("same level refits use the ordinary durable queue and stop repeating after completion") {
        MockBukkitTestRuntime.open().use {
            val (base, source) = legacyInfrastructureGate(7, false)
            val city = base.copy(stock = Stock(wood = 1000, stone = 1000, food = 1000))
            val proposal = CivsInfrastructureRebuild.proposal(city, source, emptyList())
            val queued = CivsRules.enqueue(city, city.owner, source.building.id)
            val queuedPlan = proposal.copy(id = queuedDesignId(source.building.copy(phase = BuildingPhase.ACTIVE)))
            requireQueuedDesign(queuedPlan, queued, requireNotNull(queued.building(source.building.id)))
            val materials = CivsMaterials.required(proposal)
            val order = CivConstruction(UUID(224, 20), proposal.building.id, 1, 1, 0, ConstructionPhase.CONSTRUCTING,
                CivsAutonomy.cost(BuildingType.GATE, 1, materials), plannedBuilding = proposal.building,
                batches = CivConstructionBatches(1, 16, atomicPairs = true), materials = materials)
            val reserved = CivsRules.reserveBuild(queued, queued.owner, proposal.building, order)
            val reloaded = CivsRules.validate(Gson().fromJson(Gson().toJson(reserved), Settlement::class.java))
            reloaded.building(source.building.id) shouldBe city.building(source.building.id)
            val completed = CivsRules.completeBatch(reloaded.copy(construction = reloaded.construction!!.copy(
                phase = ConstructionPhase.PLACING)), city.owner, order.id)
            val rebuilt = requireNotNull(completed.building(source.building.id))
            rebuilt.level shouldBe 1
            CivsInfrastructureRebuild.stage(rebuilt) shouldBe 1
            CivsInfrastructureRebuild.needsRefit(completed, rebuilt) shouldBe false
            CivsGateRefit.retainedPlanId(rebuilt) shouldBe proposal.id
            completed.workers shouldBe city.workers
        }
    }

    test("wall stages progress from low timber to masonry using only their reserved columns") {
        val profiles = (1..3).associateWith { stage -> (20..31).flatMap { x -> (20..22).flatMap { z ->
            CivsInfrastructureRebuild.wallColumn("medievaloak", stage, x, 64, z, true, 21, 9)
        } } }
        profiles.getValue(1).any { it.after == "minecraft:oak_planks" } shouldBe true
        profiles.getValue(1).filter { it.position.y > 67 }.all { it.after == "minecraft:air" } shouldBe true
        profiles.getValue(2).count { it.after == "minecraft:stone_bricks" }.let { it > 0 } shouldBe true
        profiles.getValue(3).count { it.after == "minecraft:stone_bricks" }.let {
            it > profiles.getValue(2).count { cell -> cell.after == "minecraft:stone_bricks" }
        } shouldBe true
        profiles.values.map { cells -> cells.map { it.position }.toSet() }.distinct().size shouldBe 1
        for (x in 20..31) for (y in 72..73)
            profiles.getValue(3).single { it.position == CivPosition(x, y, 21) }.after shouldBe "minecraft:air"
        System.getenv("CIVS_INFRASTRUCTURE_PREVIEW_OUT")?.let { destination ->
            val path = Path.of(destination).resolveSibling("walls.json")
            Files.createDirectories(path.parent)
            Files.writeString(path, Gson().toJson(profiles.map { (stage, cells) ->
                mapOf("name" to "wall-stage-$stage", "bounds" to CivBox(CivPosition(20, 64, 20), CivPosition(31, 73, 22)),
                    "after" to cells)
            }))
        }
    }

    test("current lab captures rebuild their exact medievaloak gates without moving roads")
        .config(enabled = System.getenv("CIVS_INFRASTRUCTURE_LIVE_INPUT") != null) {
            MockBukkitTestRuntime.open().use {
                val directory = Path.of(requireNotNull(System.getenv("CIVS_INFRASTRUCTURE_LIVE_INPUT")))
                val gson = Gson()
                val city = gson.fromJson(Files.readString(directory.resolve("latest.json")), Settlement::class.java)
                val sources = Files.list(directory).use { files -> files.filter { it.fileName.toString() != "latest.json" &&
                    it.fileName.toString().endsWith(".json") }.map { file ->
                    gson.fromJson(JsonParser.parseString(Files.readString(file)).asJsonObject["plan"], CivPlacementPlan::class.java)
                }.toList() }
                val access = CivAutonomousAccess.from(city, sources)
                val rows = sources.map { source ->
                    val box = source.building.bounds
                    val witnesses = (access.routes.values.flatten() + city.buildings.flatMap(CivsAutonomousGeometry::approach) +
                        city.buildings.filter { it.type == BuildingType.ROAD }.flatMap { it.transit.orEmpty() })
                        .filter { it.x in box.min.x..box.max.x && it.z in box.min.z..box.max.z }.distinct()
                    val target = CivsInfrastructureRebuild.proposal(city, source, witnesses)
                    CivsGateRefit.validTransit(target.building) shouldBe true
                    target.building.transit!!.containsAll(witnesses) shouldBe true
                    target.blocks.none { cell -> cell.after.contains("_fence_gate[") } shouldBe true
                    source.building.transit!!.map { p -> p.copy(y = p.y - 1) }.toSet().let { floor ->
                        target.blocks.filter { cell -> cell.position in floor }.all { cell -> cell.before == cell.after } shouldBe true
                    }
                    mapOf("name" to "live-${source.building.id}", "bounds" to box, "before" to source.blocks,
                        "after" to target.blocks, "transit" to target.building.transit, "witnesses" to witnesses,
                        "materialsRebuild" to CivsMaterials.required(target), "sourceSha256" to source.capturedSha256)
                }
                rows.size shouldBe 2
                System.getenv("CIVS_INFRASTRUCTURE_PREVIEW_OUT")?.let { destination ->
                    val path = Path.of(destination).resolveSibling("live.json")
                    Files.createDirectories(path.parent)
                    Files.writeString(path, gson.toJson(rows))
                }
            }
        }
})

private fun legacyInfrastructureGate(width: Int, alongX: Boolean): Pair<Settlement, CivPlacementPlan> {
    fun at(a: Int, y: Int, d: Int) = if (alongX) CivPosition(20 + a, y, 20 + d) else CivPosition(20 + d, y, 20 + a)
    val box = CivBox(at(0, 64, 0), at(width - 1, 70, 4))
    val id = UUID(224, width.toLong() * 10 + if (alongX) 1 else 2)
    val transit = (0 until width).flatMap { a -> (0..4).map { d -> at(a, if (a == width - 1) 66 else 65, d) } }
    val gate = CivBuilding(id, BuildingType.GATE, 1, box.min, 0, "civs/infrastructure/v1/gate/$id", box,
        at(width / 2, 65, -1), BuildingPhase.ACTIVE, transit = transit)
    val city = settlementPlanCity().copy(style = "medievaloak", buildings = settlementPlanCity().buildings + gate)
    val blocks = buildList {
        for (feet in transit) {
            add(CivPlanBlock(feet.copy(y = feet.y - 1), "minecraft:air", "minecraft:cobblestone"))
            for (dy in 0..3) add(CivPlanBlock(feet.copy(y = feet.y + dy), "minecraft:air",
                if (dy == 0 && (if (alongX) feet.z == 22 else feet.x == 22))
                    "minecraft:oak_fence_gate[facing=${if (alongX) "north" else "east"},in_wall=false,open=true,powered=false]"
                else "minecraft:air"))
        }
        for (a in 0 until width) add(CivPlanBlock(at(a, 70, 2), "minecraft:air", "minecraft:stone_bricks"))
    }
    val bytes = CivsInfrastructure.schematic(CivSettlementPiece(id, gate.type, box, gate.entrance,
        blocks.map { CivSettlementBlock(it.position, it.after) }, transit), 4671)
    return CivsRules.validate(city) to CivPlacementPlan(id, city.id, city.worldId, gate.copy(phase = BuildingPhase.CONSTRUCTING),
        blocks, capturedSha256 = CivsGateRefit.sha256(bytes))
}
