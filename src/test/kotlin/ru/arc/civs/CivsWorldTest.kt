package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.bukkit.Axis
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.block.Barrel
import org.bukkit.block.BlockFace
import org.bukkit.block.Chest
import org.bukkit.block.data.Directional
import org.bukkit.block.data.Orientable
import org.bukkit.inventory.ItemStack
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.api.ArcSchematicBlock
import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.paper.api.ArcSceneObservationService
import org.bukkit.plugin.ServicePriority
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

class CivsOwnControlTreeSupportTest : FunSpec({
    test("a registered site marker preserves its filled barrel through route capture and paid tree clearing") {
        worldScenario(collisionWorld = true) { s ->
            val proposal = ownControlTree(s)
            val city = s.cities.single()
            val site = city.buildings.single()
            val marker = requireNotNull(site.control)
            val beforeItems = controlTreeItems(s, marker)
            val beforeData = s.world.getBlockAt(marker.x, marker.y, marker.z).blockData.asString
            val terrain = requireNotNull(proposal.terrain)
            val route = s.subject.autonomousRoute(city, proposal.building, terrain.route.first(),
                java.util.concurrent.Executor(Runnable::run), terrain, site)
            repeat(100) { if (!route.isDone) s.scheduler.tick() }
            completed(route) shouldBe Unit

            val capture = s.subject.capture(city.id, city.owner, city.worldId, proposal.building,
                controlTreeCells(proposal.building), site, terrain)
            s.scheduler.tick()
            val captured = completed(capture)
            val capturedTerrain = requireNotNull(captured.terrain)
            captured.blocks.none { it.position == marker } shouldBe true
            capturedTerrain.blocks shouldBe terrain.blocks
            capturedTerrain.blocks.none { it.position == marker } shouldBe true
            s.cities[0] = city.copy(buildings = listOf(captured.building), construction = CivConstruction(
                captured.id, captured.building.id, 1, 1, 0, ConstructionPhase.PLACING, Stock(),
                plannedBuilding = captured.building))
            val placed = mutableListOf<CivPlanBlock>()
            val clearing = s.subject.applyTerraform(captured, city.owner, terrain.blocks, 0, { true }, placed::add)
            repeat(10) { if (!clearing.isDone) s.scheduler.tick() }
            completed(clearing) shouldBe Unit
            placed shouldBe terrain.blocks
            val revalidation = s.subject.revalidate(captured, city.owner)
            s.scheduler.tick()
            completed(revalidation) shouldBe Unit
            terrain.blocks.all { p -> s.world.getBlockAt(p.position.x, p.position.y, p.position.z).type.isAir } shouldBe true
            s.world.getBlockAt(marker.x, marker.y, marker.z).blockData.asString shouldBe beforeData
            controlTreeItems(s, marker) shouldBe beforeItems
            s.world.entities.filterIsInstance<org.bukkit.entity.Item>() shouldBe emptyList()
        }
    }

    test("unregistered forged and sibling markers cannot become tree support") {
        for (registration in listOf("unregistered", "forged", "sibling")) worldScenario(collisionWorld = true) { s ->
            val proposal = ownControlTree(s)
            val originalCity = s.cities.single()
            val originalSite = originalCity.buildings.single()
            val marker = requireNotNull(originalSite.control)
            var terrain = requireNotNull(proposal.terrain)
            val probed = if (registration == "sibling") marker.copy(x = 2) else marker
            val city = when (registration) {
                "unregistered" -> originalCity.copy(buildings = emptyList())
                "forged" -> originalCity.copy(buildings = listOf(originalSite.copy(control = marker.copy(x = 1))))
                else -> {
                    for (y in 66..70) {
                        val source = s.world.getBlockAt(0, y, 0)
                        s.world.getBlockAt(2, y, 0).also { it.type = source.type; it.blockData = source.blockData }
                    }
                    (s.world.getBlockAt(2, 67, 0).state as Barrel).inventory.setItem(0, ItemStack(Material.DIAMOND, 3))
                    terrain = terrain.copy(bounds = terrain.bounds.copy(max = terrain.bounds.max.copy(x = 2)),
                        blocks = terrain.blocks.map { it.copy(position = it.position.copy(x = 2)) })
                    val sibling = worldBuilding(worldBox(8, 9)).copy(phase = BuildingPhase.ACTIVE,
                        control = probed, entrance = CivPosition(8, 65, 0))
                    originalCity.copy(buildings = originalCity.buildings + sibling)
                }
            }
            s.cities[0] = city
            val beforeItems = controlTreeItems(s, probed)
            val previous = city.building(proposal.building.id)
            val route = s.subject.autonomousRoute(city, proposal.building, terrain.route.first(),
                java.util.concurrent.Executor(Runnable::run), terrain, previous)
            val capture = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, proposal.building,
                controlTreeCells(proposal.building), terrain, previous)
            s.scheduler.tick()
            for (rejected in listOf(route, capture)) {
                val failure = rejection(rejected)
                failure.reason shouldBe "autonomy-terrain"
                failure.values["block"] shouldBe "BARREL"
                failure.values["x"] shouldBe probed.x.toString()
                failure.values["y"] shouldBe probed.y.toString()
            }
            controlTreeItems(s, probed) shouldBe beforeItems
        }
    }

    test("an owned marker still requires its native Lands permission during the support probe") {
        worldScenario(collisionWorld = true) { s ->
            val proposal = ownControlTree(s)
            val city = s.cities.single()
            val site = city.buildings.single()
            val marker = requireNotNull(site.control)
            val beforeItems = controlTreeItems(s, marker)
            val lands = s.paper.createSimplePlugin("Lands")
            lands.server.pluginManager.disablePlugin(lands)
            val terrain = requireNotNull(proposal.terrain)
            val route = s.subject.autonomousRoute(city, proposal.building, terrain.route.first(),
                java.util.concurrent.Executor(Runnable::run), terrain, site)
            val capture = s.subject.capture(city.id, city.owner, city.worldId, proposal.building,
                controlTreeCells(proposal.building), site, terrain)
            s.scheduler.tick()
            for (rejected in listOf(route, capture)) {
                val failure = rejection(rejected)
                failure.reason shouldBe "lands-denied"
                failure.values["block"] shouldBe "BARREL"
                failure.values["y"] shouldBe marker.y.toString()
            }
            controlTreeItems(s, marker) shouldBe beforeItems
        }
    }

    test("skipping an owned marker yields before the next unit proves the actual ground beneath it") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                var nanos = 0L
                WorldScenario(paper, collisionWorld = true) { nanos.also { nanos += CivsWorld.NANOS_PER_TICK } }.use { s ->
                    val proposal = ownControlTree(s)
                    val city = s.cities.single()
                    val site = city.buildings.single()
                    val marker = requireNotNull(site.control)
                    val beforeItems = controlTreeItems(s, marker)
                    val terrain = requireNotNull(proposal.terrain)
                    val route = s.subject.autonomousRoute(city, proposal.building, terrain.route.first(),
                        java.util.concurrent.Executor(Runnable::run), terrain, site)
                    s.scheduler.tick()
                    route.isDone shouldBe false
                    val ground = s.world.getBlockAt(marker.x, marker.y - 1, marker.z).also { it.type = Material.CHEST }
                    (ground.state as Chest).blockInventory.setItem(0, ItemStack(Material.DIAMOND, 2))
                    s.scheduler.tick()
                    val failure = rejection(route)
                    failure.reason shouldBe "autonomy-terrain"
                    failure.values["block"] shouldBe "CHEST"
                    failure.values["y"] shouldBe (marker.y - 1).toString()
                    (ground.state as Chest).blockInventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 2)
                    controlTreeItems(s, marker) shouldBe beforeItems
                }
            }
        }
    }

    test("the owned marker consumes one of the bounded twenty four support probes") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                var nanos = 0L
                WorldScenario(paper, collisionWorld = true) { nanos.also { nanos += CivsWorld.NANOS_PER_TICK } }.use { s ->
                    val proposal = ownControlTree(s)
                    val city = s.cities.single()
                    val site = city.buildings.single()
                    val marker = requireNotNull(site.control)
                    val beforeItems = controlTreeItems(s, marker)
                    for (y in marker.y - CivsTerrainPolicy.MAXIMUM_TREE_READS + 1 until marker.y)
                        s.world.getBlockAt(marker.x, y, marker.z).type = Material.AIR
                    val terrain = requireNotNull(proposal.terrain)
                    val route = s.subject.autonomousRoute(city, proposal.building, terrain.route.first(),
                        java.util.concurrent.Executor(Runnable::run), terrain, site)
                    repeat(CivsTerrainPolicy.MAXIMUM_TREE_READS) {
                        s.scheduler.tick()
                        route.isDone shouldBe false
                    }
                    s.scheduler.tick()
                    failureReason(route) shouldBe "autonomy-terrain"
                    controlTreeItems(s, marker) shouldBe beforeItems
                }
            }
        }
    }
})

class CivsAutonomousHeightFieldSnapshotTest : FunSpec({
    test("giant mushrooms retain their true ground and full clearance without becoming road supports") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), radius = 1, autonomy = CivAutonomy())
            s.cities += city
            for (y in 64..69) s.world.getBlockAt(0, y, 0).type = Material.MUSHROOM_STEM
            s.world.getBlockAt(0, 70, 0).type = Material.RED_MUSHROOM_BLOCK
            s.world.getBlockAt(1, 69, 0).type = Material.BROWN_MUSHROOM_BLOCK
            s.world.getBlockAt(1, 63, 0).type = Material.GRASS_BLOCK
            s.world.getBlockAt(0, 70, 1).type = Material.RED_MUSHROOM_BLOCK
            s.world.getBlockAt(0, 65, 1).type = Material.BARREL
            s.world.getBlockAt(1, 90, 1).type = Material.BROWN_MUSHROOM_BLOCK
            s.world.getBlockAt(1, 65, -1).type = Material.WATER
            s.world.getBlockAt(1, 64, -1).type = Material.MUSHROOM_STEM
            val capture = s.subject.autonomousHeightField(city, building, waterColumns = setOf(civsTerrainKey(1, -1)))
            s.scheduler.tick()
            val surface = completed(capture)
            surface.at(0, 0) shouldBe CivTerrainSurfaceColumn(63, true, topY = 70)
            surface.at(1, 0) shouldBe CivTerrainSurfaceColumn(63, true, topY = 69)
            surface.at(0, 1) shouldBe CivTerrainSurfaceColumn(65, false, topY = 70)
            surface.at(1, 1)!!.natural shouldBe false
            surface.at(1, -1)!!.waterBottomY shouldBe null
            val draft = worldTerrainDraft(building, surface.at(0, 0)!!.topY)
            val journal = s.subject.captureTerraform(city, draft.copy(columns = listOf(draft.columns.first(),
                draft.columns.last().copy(groundY = 65, floorY = 65))), java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick(2)
            val changes = completed(journal).blocks
            changes.map { it.position.y } shouldBe (70 downTo 66).toList() + listOf(64, 65)
            changes.take(5).all { it.after == "minecraft:air" } shouldBe true
            changes[5].after shouldBe "minecraft:dirt"
            changes.last().after shouldBe "minecraft:coarse_dirt"
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.MUSHROOM_STEM
            s.world.getBlockAt(0, 65, 1).type shouldBe Material.BARREL
        }
    }

    test("height field owns its water-column snapshot and a later request still reads current terrain") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), radius = 1, autonomy = CivAutonomy())
            s.cities += city
            s.world.getBlockAt(0, 64, 0).type = Material.WATER
            s.world.getBlockAt(1, 64, 0).type = Material.WATER
            val callerColumns = mutableSetOf(civsTerrainKey(0, 0))
            val captured = s.subject.autonomousHeightField(city, building, waterColumns = callerColumns)
            callerColumns.clear()
            callerColumns += civsTerrainKey(1, 0)
            s.scheduler.tick()
            val surface = completed(captured)
            surface.at(0, 0)!!.waterBottomY shouldBe 63
            surface.at(1, 0)!!.waterBottomY shouldBe null
            surface.at(2, 0) shouldBe null
            surface.at(0, -2) shouldBe null
            surface.copyColumns() shouldBe surface.columns

            s.world.getBlockAt(0, 64, 0).type = Material.AIR
            val refreshed = s.subject.autonomousHeightField(city, building, waterColumns = callerColumns)
            s.scheduler.tick()
            completed(refreshed).at(0, 0)!!.groundY shouldBe 63
            completed(refreshed).at(0, 0)!!.natural shouldBe true
            completed(refreshed).at(1, 0)!!.waterBottomY shouldBe 63
        }
    }
})

class CivsWorldTest : FunSpec({
    test("reopened paid gate proofs guard queued recapture and both kinds of paid batch") {
        worldScenario(collisionWorld = true) { s ->
            val box = CivBox(CivPosition(0, 64, 0), CivPosition(4, 69, 4))
            val entry = CivPosition(2, 65, -1)
            val id = UUID.randomUUID()
            val transit = CivsInfrastructureRebuild.openColumns(box, true).map { (x, z) -> CivPosition(x, 65, z) }
            val gate = CivBuilding(id, BuildingType.GATE, 1, box.min, 0,
                CivsInfrastructureRebuild.schematicId(BuildingType.GATE, 1, id), box, entry,
                BuildingPhase.CONSTRUCTING, transit = transit)
            val floor = CivPosition(2, 64, 2)
            val second = CivPosition(3, 64, 2)
            val head = floor.copy(y = 66)
            val floors = listOf(floor, second)
            val skipped = civsPaidGateFloorCells(gate, floors)
            val pier = CivPosition(0, 65, 2)
            val blueprint = worldSchematicCells(gate).map { cell ->
                val p = CivPosition(cell.position.x, cell.position.y, cell.position.z)
                when (p) {
                    in skipped -> cell.copy(blockData = "minecraft:barrier", isAir = false, isBarrier = true)
                    pier -> cell.copy(blockData = "minecraft:cobblestone", isAir = false)
                    else -> cell
                }
            }
            fun block(p: CivPosition) = s.world.getBlockAt(p.x, p.y, p.z)
            floors.forEach { block(it).type = Material.COBBLESTONE }
            block(entry.copy(y = 64)).type = Material.STONE
            val paving = CivPlanBlock(CivPosition(5, 64, -1), "minecraft:dirt", "minecraft:coarse_dirt")
            block(paving.position).type = Material.DIRT
            val terrain = CivTerraformPlan(CivBox(CivPosition(0, 64, -1), CivPosition(5, 66, 4)),
                listOf(paving), listOf(entry), 64, 0, 1, paidGateFloors = floors)
            val city = worldCity(s.world.uid, gate).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city

            val initial = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, gate, blueprint, terrain)
            s.scheduler.tick()
            val queued = completed(initial).copy(id = gate.id, capturedSha256 = "a".repeat(64))
            queued.terrain?.paidGateFloors shouldBe floors
            queued.blocks.none { it.position in skipped } shouldBe true
            val old = queued.copy(id = UUID.randomUUID(), terrain = terrain.copy(paidGateFloors = null))
            val root = Files.createTempDirectory("civs-paid-gate-")
            try {
                CivsStore(root, java.util.concurrent.Executor(Runnable::run)).use {
                    it.savePlan(queued).join() shouldBe queued
                    it.savePlan(old).join() shouldBe old
                }
                Files.readString(root.resolve("plans/${old.id}.json")).contains("paidGateFloors") shouldBe false
                CivsStore(root, java.util.concurrent.Executor(Runnable::run)).use { store ->
                    val restored = requireNotNull(store.loadPlan(queued.id).join())
                    restored shouldBe queued
                    store.loadPlan(old.id).join()?.terrain?.paidGateFloors shouldBe null
                    for (forged in listOf(
                        restored.copy(terrain = terrain.copy(paidGateFloors = floors.reversed())),
                        restored.copy(blocks = restored.blocks + CivPlanBlock(floor, "minecraft:cobblestone", "minecraft:dirt")),
                        restored.copy(terrain = terrain.copy(paidGateFloors = listOf(pier.copy(y = 64)))),
                        restored.copy(terrain = terrain.copy(blocks = listOf(
                            paving.copy(position = floor, before = "minecraft:cobblestone")))),
                    )) {
                        failureReason(store.savePlan(forged.copy(id = UUID.randomUUID()))) shouldBe "invalid-plan"
                    }

                    val site = gate.copy(phase = BuildingPhase.SITE)
                    s.cities[0] = city.copy(buildings = listOf(site), constructionQueue = listOf(site.id))
                    fun recapture() = s.subject.capture(city.id, city.owner, city.worldId, gate, blueprint, site, restored.terrain)
                    block(head).type = Material.GLASS
                    val blocked = recapture()
                    s.scheduler.tick()
                    failureReason(blocked) shouldBe "gate-paid-floor"
                    block(head).type = Material.AIR
                    val recaptured = recapture()
                    s.scheduler.tick()
                    val plan = completed(recaptured)
                    plan.terrain?.paidGateFloors shouldBe floors
                    s.cities[0] = city.copy(buildings = listOf(gate), construction = CivConstruction(plan.id, gate.id,
                        1, 2, 0, ConstructionPhase.PLACING, Stock(), plannedBuilding = gate,
                        payment = CivConstructionPayment(reservedBatch = 0)))

                    val preparation = plan.copy(blocks = listOf(paving))
                    val preflight = s.subject.revalidate(preparation, city.owner, terrainBatch = true)
                    s.scheduler.tick()
                    completed(preflight) shouldBe Unit
                    block(floor).type = Material.AIR
                    val refused = s.subject.revalidate(preparation, city.owner, terrainBatch = true)
                    val placed = mutableListOf<CivPlanBlock>()
                    val staleApply = s.subject.applyTerraform(plan, city.owner, listOf(paving), 0, { true }, placed::add)
                    s.scheduler.tick()
                    failureReason(refused) shouldBe "gate-paid-floor"
                    failureReason(staleApply) shouldBe "gate-paid-floor"
                    placed shouldBe emptyList()
                    block(paving.position).type shouldBe Material.DIRT
                    block(floor).type = Material.COBBLESTONE
                    val validApply = s.subject.applyTerraform(plan, city.owner, listOf(paving), 0, { true }, placed::add)
                    s.scheduler.tick()
                    completed(validApply) shouldBe Unit
                    placed shouldBe listOf(paving)
                    block(paving.position).type shouldBe Material.COARSE_DIRT

                    s.cities[0] = s.cities[0].let { snapshot ->
                        snapshot.copy(construction = snapshot.construction!!.copy(workDone = 1,
                            payment = CivConstructionPayment(reservedBatch = 1)))
                    }
                    val authored = plan.copy(blocks = listOf(plan.blocks.single { it.position == pier }))
                    block(head).type = Material.GLASS
                    val obstructed = s.subject.revalidate(authored, city.owner)
                    s.scheduler.tick()
                    failureReason(obstructed) shouldBe "gate-paid-floor"
                    block(head).type = Material.AIR
                    val valid = s.subject.revalidate(authored, city.owner)
                    s.scheduler.tick()
                    completed(valid) shouldBe Unit
                    floors.forEach { block(it).type shouldBe Material.COBBLESTONE }
                    block(pier).type shouldBe Material.AIR
                    val lands = s.paper.createSimplePlugin("Lands")
                    lands.server.pluginManager.disablePlugin(lands)
                    val denied = s.subject.revalidate(authored, city.owner)
                    s.scheduler.tick()
                    rejection(denied).let { failure ->
                        failure.reason shouldBe "lands-denied"
                        failure.values["x"] shouldBe floor.x.toString()
                        failure.values["y"] shouldBe floor.y.toString()
                        failure.values["z"] shouldBe floor.z.toString()
                    }
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }
    }

    test("active wall refit captures the existing paid lower road as its approach") {
        worldScenario(collisionWorld = true) { s ->
            val wallCell = CivPosition(2, 64, 0)
            val entrance = CivPosition(1, 65, 0)
            val previous = worldBuilding(CivBox(wallCell, wallCell)).copy(type = BuildingType.WALL,
                entrance = entrance, phase = BuildingPhase.ACTIVE).let {
                it.copy(schematicId = "civs/infrastructure/v1/wall/${it.id}")
            }
            val target = previous.copy(phase = BuildingPhase.CONSTRUCTING,
                schematicId = CivsInfrastructureRebuild.schematicId(BuildingType.WALL, 1, UUID.randomUUID()))
            val paidRoute = (-2..3).map { CivPosition(it, 64, 1) }
            val roadOwner = worldBuilding(worldBox(8, 8)).copy(type = BuildingType.QUARRY,
                phase = BuildingPhase.ACTIVE, entrance = paidRoute.last())
            val city = worldCity(s.world.uid, previous).copy(autonomy = CivAutonomy(), buildings = listOf(previous, roadOwner))
            s.cities += city
            val original = listOf(CivPosition(-1, 64, 0), CivPosition(0, 65, 0), entrance)
            val lower = CivPosition(0, 64, 0)
            val terrain = CivTerraformPlan(CivBox(CivPosition(-2, 63, 0), CivPosition(3, 66, 1)),
                emptyList(), original, 64, 0, 0)
            val source = CivPlacementPlan(previous.id, city.id, city.worldId, previous,
                listOf(CivPlanBlock(wallCell, "minecraft:air", "minecraft:cobblestone")), "a".repeat(64), terrain)
            val paid = CivPlacementPlan(roadOwner.id, city.id, city.worldId, roadOwner,
                emptyList(), "b".repeat(64), terrain.copy(route = paidRoute))
            val floor = s.world.getBlockAt(0, 63, 0).also { it.type = Material.DIRT_PATH }
            s.world.getBlockAt(1, 64, 0).type = Material.COARSE_DIRT
            s.world.getBlockAt(2, 64, 0).type = Material.COBBLESTONE
            val cells = listOf(worldCell(2, 64, "minecraft:spruce_planks"))

            CivsAutonomousPlacement.wallRefitApproach(city, source, listOf(source, paid.copy(capturedSha256 = null))) shouldBe null
            val transit = lower.copy(y = 63)
            val road = roadOwner.copy(type = BuildingType.ROAD, bounds = CivBox(transit, transit),
                anchor = transit, entrance = lower, transit = listOf(lower))
            val roadCity = city.copy(buildings = listOf(previous, road))
            val authored = paid.copy(building = road, blocks = listOf(CivPlanBlock(transit, "minecraft:air", "minecraft:dirt_path")))
            CivsAutonomousPlacement.wallRefitApproach(roadCity, source, listOf(source, authored))?.paidFloors shouldBe setOf(transit)
            val historical = s.subject.captureSite(city.id, city.owner, city.worldId, target, cells, previous, terrain)
            s.scheduler.tick(4)
            rejection(historical).let { failure ->
                failure.reason shouldBe "autonomy-no-path"
                failure.values["block"] shouldBe "AIR"
            }

            val approach = requireNotNull(CivsAutonomousPlacement.wallRefitApproach(city, source, listOf(source, paid)))
            approach.paidFloors shouldBe setOf(lower.copy(y = 63))
            val proposal = s.subject.captureWallRefit(target, cells, previous, terrain, approach, proposal = true)
            s.scheduler.tick(4)
            val queued = completed(proposal)
            val adjusted = requireNotNull(queued.terrain)
            adjusted shouldBe terrain.copy(route = listOf(original.first(), lower, entrance))
            CivsInfrastructureRebuild.matchesSource(source, queued) shouldBe true

            fun activate() = s.subject.captureWallRefit(target, cells, previous, adjusted, approach, proposal = false)
                .also { s.scheduler.tick(4) }
            completed(activate()).terrain shouldBe adjusted

            // A ceiling can leave both standing points clear while obstructing the upward sweep.
            s.world.getBlockAt(0, 66, 0).type = Material.STONE
            rejection(activate()).let { failure ->
                failure.reason shouldBe "autonomy-no-path"
                failure.values["stage"] shouldBe "wall-refit-approach"
            }
            s.world.getBlockAt(0, 66, 0).type = Material.AIR
            floor.type = Material.DIRT
            failureReason(activate()) shouldBe "autonomy-no-path"
            floor.type shouldBe Material.DIRT
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
            s.world.getBlockAt(2, 64, 0).type shouldBe Material.COBBLESTONE
        }
    }

    for (source in listOf(CivsPlanBoardBlueprint.LEGACY_SCHEMATIC_ID, CivsPlanBoardBlueprint.SMALL_SCHEMATIC_ID))
        for (rotation in listOf(0, 90, 180, 270))
    test("$source refit at $rotation preserves the filled control and captures the actual rotated before images") {
        worldScenario { s ->
            val anchor = CivPosition(0, 64, 0)
            fun point(p: CivPosition): CivPosition {
                val q = CivsBlueprintGeometry.rotate(ArcSchematicPoint(p.x - 3, p.y, p.z - 3), rotation / 90)
                return CivPosition(anchor.x + q.x, anchor.y + q.y, anchor.z + q.z)
            }
            fun box(b: CivBox): CivBox {
                val corners = listOf(b.min, b.max, b.min.copy(z = b.max.z), b.max.copy(z = b.min.z)).map(::point)
                return CivBox(CivPosition(corners.minOf { it.x }, corners.minOf { it.y }, corners.minOf { it.z }),
                    CivPosition(corners.maxOf { it.x }, corners.maxOf { it.y }, corners.maxOf { it.z }))
            }
            val faces = listOf(BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST)
            fun data(value: String) = Bukkit.createBlockData(value).also { state ->
                if (state is Directional && state.facing in faces)
                    state.facing = faces[(faces.indexOf(state.facing) + rotation / 90) % 4]
                if (state is Orientable && rotation % 180 != 0) state.axis = when (state.axis) {
                    Axis.X -> Axis.Z
                    Axis.Z -> Axis.X
                    Axis.Y -> Axis.Y
                }
            }
            (data("minecraft:dark_oak_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]") as Directional).facing shouldBe when (rotation) {
                0 -> BlockFace.NORTH
                90 -> BlockFace.EAST
                180 -> BlockFace.SOUTH
                else -> BlockFace.WEST
            }
            (data("minecraft:stripped_spruce_log[axis=x]") as Orientable).axis shouldBe
                if (rotation == 90 || rotation == 270) Axis.Z else Axis.X
            val oldBody = CivsPlanBoardBlueprint.blocks(source)
            oldBody.forEach { (p, value) ->
                val at = point(p)
                val rotated = data(
                    if (value == "minecraft:structure_void") "minecraft:barrel" else value)
                val block = s.world.getBlockAt(at.x, at.y, at.z)
                // MockBukkit's block-data setter does not create the container state.
                block.type = rotated.material
                block.blockData = rotated
            }
            val control = point(oldBody.entries.single { it.value == "minecraft:structure_void" }.key)
            val barrel = s.world.getBlockAt(control.x, control.y, control.z)
            (barrel.state as Barrel).inventory.setItem(0, ItemStack(Material.DIAMOND, 3))
            val old = CivBuilding(UUID.randomUUID(), BuildingType.PLAN_BOARD, 1, anchor, rotation, source,
                box(if (source == CivsPlanBoardBlueprint.LEGACY_SCHEMATIC_ID) CivsPlanBoardBlueprint.legacyBounds
                    else CivsPlanBoardBlueprint.smallBounds), anchor.copy(y = 65), BuildingPhase.ACTIVE, control = control)
            val city = worldCity(s.world.uid, old).copy(autonomy = CivAutonomy())
            s.cities += city
            val target = old.copy(schematicId = CivsPlanBoardBlueprint.refitId(old),
                bounds = box(CivsPlanBoardBlueprint.bounds(CivsPlanBoardBlueprint.refitId(old))), phase = BuildingPhase.CONSTRUCTING)
            val delta = CivsPlanBoardBlueprint.blocks(target.schematicId)
            val cells = buildList {
                val bounds = CivsPlanBoardBlueprint.bounds(target.schematicId)
                for (y in bounds.min.y..bounds.max.y) for (z in bounds.min.z..bounds.max.z) for (x in bounds.min.x..bounds.max.x) {
                    val local = CivPosition(x, y, z)
                    val value = delta[local] ?: "minecraft:barrier"
                    val at = point(local)
                    add(ArcSchematicBlock(ArcSchematicPoint(at.x, at.y, at.z), data(value).asString,
                        value == "minecraft:air", value == "minecraft:barrier"))
                }
            }
            val capture = s.subject.captureSite(city.id, city.owner, city.worldId, target, cells, old)
            repeat(10) { if (!capture.isDone) s.scheduler.tick() }
            val plan = completed(capture)
            plan.blocks.any { it.position == control } shouldBe false
            val revalidation = s.subject.revalidate(plan, city.owner)
            repeat(10) { if (!revalidation.isDone) s.scheduler.tick() }
            completed(revalidation) shouldBe Unit
            (barrel.state as Barrel).inventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
            // Natural changes to old air cells use the ordinary journal, without an extra old-shape lock.
            val changed = delta.entries.first { (p, state) -> oldBody[p] in listOf(null, "minecraft:air") &&
                state != "minecraft:barrier" && state != "minecraft:structure_void" }.key.let(::point)
            s.world.getBlockAt(changed.x, changed.y, changed.z).type = Material.SHORT_GRASS
            val fresh = s.subject.captureSite(city.id, city.owner, city.worldId, target, cells, old)
            repeat(10) { if (!fresh.isDone) s.scheduler.tick() }
            val captured = completed(fresh)
            captured.blocks.first { it.position == changed }.before shouldBe "minecraft:short_grass"
            captured.blocks.forEach { cell ->
                s.world.getBlockAt(cell.position.x, cell.position.y, cell.position.z).blockData = Bukkit.createBlockData(cell.after)
            }
            delta.filterValues { it != "minecraft:barrier" && it != "minecraft:structure_void" }.forEach { (p, state) ->
                val at = point(p)
                s.world.getBlockAt(at.x, at.y, at.z).blockData.asString shouldBe data(state).asString
            }
            barrel.type shouldBe Material.BARREL
            (barrel.state as Barrel).inventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
        }
    }

    test("the retained route step exception accepts only dry bottom stair block states") {
        worldScenario { _ ->
            for (material in listOf("cobblestone", "oak")) for (facing in listOf("north", "east", "south", "west"))
                for (half in listOf("bottom", "top")) for (wet in listOf(false, true)) {
                    val data = Bukkit.createBlockData("minecraft:${material}_stairs[facing=$facing,half=$half,shape=straight,waterlogged=$wet]")
                    civsRetainedRouteStep(data) shouldBe (half == "bottom" && !wet)
                }
            civsRetainedRouteStep(Bukkit.createBlockData(Material.COBBLESTONE)) shouldBe false
            civsRetainedRouteStep(Bukkit.createBlockData(Material.WATER)) shouldBe false
        }
    }

    for (wet in listOf(false, true))
    test("preserved route capture ${if (wet) "rejects waterlogged" else "retains dry"} paved stairs without rewriting them") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            val data = "minecraft:cobblestone_stairs[facing=east,half=bottom,shape=straight,waterlogged=$wet]"
            s.world.getBlockAt(-1, 63, 0).blockData = Bukkit.createBlockData(data)
            val draft = CivTerraformDraft(building, listOf(CivTerraformColumn(-1, 0, 63, 63, 63, preserve = true)),
                listOf(building.entrance), 64)
            val captured = s.subject.captureTerraform(city, draft, java.util.concurrent.Executor(Runnable::run))
            repeat(5) { if (!captured.isDone) s.scheduler.tick() }
            if (wet) failureReason(captured) shouldBe "autonomy-no-path" else completed(captured).blocks shouldBe emptyList()
            s.world.getBlockAt(-1, 63, 0).blockData.asString shouldBe data
        }
    }

    for (type in listOf(BuildingType.ROAD, BuildingType.GATE))
    test("a planned $type containing its depot source permits a validated route through its own footprint") {
        worldScenario(collisionWorld = true) { s ->
            val source = CivPosition(0, 64, 0)
            val depot = worldBuilding(worldBox(-5, -3)).copy(type = BuildingType.WAREHOUSE,
                phase = BuildingPhase.ACTIVE, entrance = source)
            val columns = (-1..3).flatMap { x -> (-1..1).map { z -> CivPosition(x, 64, z) } }
            val road = worldBuilding(CivBox(CivPosition(-1, 63, -1), CivPosition(3, 66, 1))).copy(type = type,
                anchor = CivPosition(-1, 63, -1), entrance = CivPosition(4, 64, 0), transit = columns)
            val city = worldCity(s.world.uid, depot).copy(autonomy = CivAutonomy())
            s.cities += city
            val surface = CivTerrainSurface(-64, 320, (-10..10).flatMap { x -> (-5..5).map { z ->
                civsTerrainKey(x, z) to CivTerrainSurfaceColumn(63, true)
            } }.toMap())
            val draft = CivsAutonomousTerraform.draft(city, CivTerraformOption(road, 0), surface,
                infrastructureFloors = columns.associate { civsTerrainKey(it.x, it.z) to 63 })
            draft.route.first() shouldBe source
            draft.route.last() shouldBe road.entrance
            val path = s.subject.autonomousRoute(city, road, source, java.util.concurrent.Executor { it.run() })
            repeat(100) { if (!path.isDone) s.scheduler.tick() }
            completed(path) shouldBe Unit
        }
    }

    test("autonomous route validation reports a partial no-path as unreachable rather than a search budget") {
        worldScenario(collisionWorld = true) { s ->
            val from = CivPosition(0, 64, 0)
            val building = worldBuilding(worldBox(8, 9)).copy(entrance = CivPosition(4, 64, 0))
            val depot = worldBuilding(worldBox(-5, -3)).copy(phase = BuildingPhase.ACTIVE)
            val city = worldCity(s.world.uid, depot)
            s.cities += city
            for (x in 3..5) for (z in -1..1) if (x != 4 || z != 0)
                for (y in 64..67) s.world.getBlockAt(x, y, z).type = Material.STONE
            val probe = CitizenPacketRoute(s.world, from.location(s.world), building.entrance.location(s.world),
                { true }, { _, _ -> true }, { 1.0 })
            // Direct expand() advances one native capture operation, not one complete search slice.
            repeat(2_000) { if (probe.searching) probe.expand() }
            probe.searching shouldBe false
            probe.continuationReason shouldBe "no-path"
            probe.endpoint shouldBe CitizenPoint(2.5, 64.0, .5)
            val validation = s.subject.autonomousRoute(city, building, from, java.util.concurrent.Executor(Runnable::run))
            repeat(100) { if (!validation.isDone) s.scheduler.tick() }
            failureReason(validation) shouldBe "autonomy-no-path"
            s.world.getBlockAt(3, 64, 0).type shouldBe Material.STONE
        }
    }

    test("autonomous revalidation accepts changed stair states without mutating terrain") {
        worldScenario { s ->
            val position = CivPosition(0, 64, 0)
            val before = "minecraft:oak_stairs[facing=north,half=top,shape=straight,waterlogged=false]"
            val after = "minecraft:stone_bricks"
            s.world.getBlockAt(0, 64, 0).blockData = Bukkit.createBlockData(before)
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(autonomy = CivAutonomy())
            s.cities += city
            val plan = CivPlacementPlan(UUID.randomUUID(), city.id, s.world.uid, building,
                listOf(CivPlanBlock(position, before, after)))
            for (state in listOf(before.replace("straight", "outer_left"), before.replace("straight", "inner_right"), after)) {
                s.world.getBlockAt(0, 64, 0).blockData = Bukkit.createBlockData(state)
                val result = s.subject.revalidate(plan, city.owner)
                s.scheduler.tick()
                completed(result) shouldBe Unit
            }
            for (state in listOf(before.replace("north", "south"), before.replace("top", "bottom"),
                before.replace("false", "true"), before.replace("oak_stairs", "stone_brick_stairs"), "minecraft:air")) {
                s.world.getBlockAt(0, 64, 0).blockData = Bukkit.createBlockData(state)
                val result = s.subject.revalidate(plan, city.owner)
                s.scheduler.tick()
                completed(result) shouldBe Unit
                s.world.getBlockAt(0, 64, 0).blockData.asString shouldBe state
            }
        }
    }

    test("autonomous revalidation accepts changed fence states without mutating terrain") {
        worldScenario { s ->
            val position = CivPosition(0, 64, 0)
            val before = "minecraft:spruce_fence[east=true,north=false,south=false,waterlogged=false,west=true]"
            val observed = "minecraft:spruce_fence[east=true,north=true,south=false,waterlogged=false,west=false]"
            val after = "minecraft:spruce_trapdoor[facing=east,half=bottom,open=true,powered=false,waterlogged=false]"
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(autonomy = CivAutonomy())
            s.cities += city
            val plan = CivPlacementPlan(UUID.randomUUID(), city.id, s.world.uid, building,
                listOf(CivPlanBlock(position, before, after)))
            val block = s.world.getBlockAt(0, 64, 0)
            for (state in listOf(before, observed,
                "minecraft:spruce_fence[east=false,north=true,south=true,waterlogged=false,west=false]", after)) {
                block.blockData = Bukkit.createBlockData(state)
                val result = s.subject.revalidate(plan, city.owner)
                s.scheduler.tick()
                completed(result) shouldBe Unit
                block.blockData.asString shouldBe state
            }
            for (state in listOf(observed.replace("spruce_fence", "oak_fence"), observed.replace("waterlogged=false", "waterlogged=true"),
                "minecraft:air", after.replace("facing=east", "facing=west"), after.replace("open=true", "open=false"),
                after.replace("powered=false", "powered=true"), after.replace("half=bottom", "half=top"),
                after.replace("waterlogged=false", "waterlogged=true"))) {
                block.blockData = Bukkit.createBlockData(state)
                val result = s.subject.revalidate(plan, city.owner)
                s.scheduler.tick()
                completed(result) shouldBe Unit
                block.blockData.asString shouldBe state
            }
        }
    }

    for (passage in listOf("door", "fence_gate"))
    test("autonomous revalidation accepts changed $passage states without mutating terrain") {
        worldScenario { s ->
            val position = CivPosition(0, 64, 0)
            val before = if (passage == "door") "minecraft:oak_door[facing=north,half=lower,hinge=left,open=false,powered=false]"
                else "minecraft:oak_fence_gate[facing=north,in_wall=false,open=false,powered=false]"
            val after = if (passage == "door") "minecraft:spruce_door[facing=north,half=lower,hinge=right,open=false,powered=false]"
                else "minecraft:spruce_fence_gate[facing=north,in_wall=false,open=false,powered=false]"
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(autonomy = CivAutonomy())
            s.cities += city
            val plan = CivPlacementPlan(UUID.randomUUID(), city.id, s.world.uid, building,
                listOf(CivPlanBlock(position, before, after)))
            val block = s.world.getBlockAt(0, 64, 0)
            for (state in listOf(before, before.replace("open=false", "open=true"),
                after, after.replace("open=false", "open=true"))) {
                block.blockData = Bukkit.createBlockData(state)
                val result = s.subject.revalidate(plan, city.owner)
                s.scheduler.tick()
                completed(result) shouldBe Unit
                block.blockData.asString shouldBe state
            }
            val drifted = listOf(before, after).flatMap { state -> listOf(
                state.replace("facing=north", "facing=south"),
                if (passage == "door") state.replace("half=lower", "half=upper") else state.replace("in_wall=false", "in_wall=true"),
                state.replace("powered=false", "powered=true"),
            ) } + (if (passage == "door") listOf(before.replace("hinge=left", "hinge=right"), after.replace("hinge=right", "hinge=left"))
                else emptyList()) + listOf(before.replace("oak_", "birch_"), "minecraft:air")
            for (state in drifted) {
                block.blockData = Bukkit.createBlockData(state)
                val result = s.subject.revalidate(plan, city.owner)
                s.scheduler.tick()
                completed(result) shouldBe Unit
                block.blockData.asString shouldBe state
            }
        }
    }

    test("natural grass over captured dirt does not invalidate an autonomous upgrade") {
        worldScenario { s ->
            val position = CivPosition(0, 64, 0)
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(autonomy = CivAutonomy())
            s.cities += city
            val plan = CivPlacementPlan(UUID.randomUUID(), city.id, s.world.uid, building,
                listOf(CivPlanBlock(position, "minecraft:dirt", "minecraft:stone")))
            val block = s.world.getBlockAt(0, 64, 0)
            block.blockData = Bukkit.createBlockData("minecraft:grass_block[snowy=false]")
            val result = s.subject.revalidate(plan, city.owner)
            s.scheduler.tick()
            completed(result) shouldBe Unit
            block.type shouldBe Material.GRASS_BLOCK
            for (material in listOf(Material.COARSE_DIRT, Material.MYCELIUM, Material.PODZOL)) {
                CivsWorld.sameConstructionState(material.createBlockData(), Material.DIRT.createBlockData()) shouldBe false
            }
            CivsWorld.sameConstructionState(Material.DIRT.createBlockData(), Material.GRASS_BLOCK.createBlockData()) shouldBe false
        }
    }

    test("other multiple-facing blocks retain exact construction state") {
        worldScenario {
            val expected = Bukkit.createBlockData("minecraft:vine[east=false,north=true,south=false,up=false,west=false]")
            val actual = Bukkit.createBlockData("minecraft:vine[east=true,north=true,south=false,up=false,west=false]")
            CivsWorld.sameConstructionState(actual, expected) shouldBe false
        }
    }

    test("site capture reserves an empty authored marker without placing a barrel and construction still requires it") {
        worldScenario { s ->
            val marker = CivPosition(1, 64, 0)
            val building = worldBuilding(worldBox(0, 1)).copy(control = marker)
            val cells = listOf(worldCell(0, 64, "minecraft:stone"), worldCell(1, 64, "minecraft:structure_void"))
            val cityId = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val capture = s.subject.captureSite(cityId, owner, s.world.uid, building, cells, null)
            s.scheduler.tick()
            val plan = completed(capture)
            plan.blocks.map { it.position } shouldBe listOf(CivPosition(0, 64, 0))
            CivsMaterials.required(plan) shouldBe mapOf("STONE" to 1L)
            s.world.getBlockAt(1, 64, 0).type shouldBe Material.AIR
            val missing = s.subject.revalidate(plan, owner)
            s.scheduler.tick()
            failureReason(missing) shouldBe "control-position-missing"
            s.world.getBlockAt(1, 64, 0).type = Material.BARREL
            val accepted = s.subject.revalidate(plan, owner)
            s.scheduler.tick()
            completed(accepted) shouldBe Unit
        }
    }

    for (material in listOf(Material.CHEST, Material.BEDROCK)) test("automatic site control cannot replace $material") {
        worldScenario { s ->
            val marker = CivPosition(1, 64, 0)
            s.world.getBlockAt(1, 64, 0).type = material
            val building = worldBuilding(worldBox(0, 1)).copy(control = marker)
            val capture = s.subject.captureSite(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building,
                listOf(worldCell(0, 64, "minecraft:stone"), worldCell(1, 64, "minecraft:structure_void")), null)
            s.scheduler.tick()
            failureReason(capture) shouldBe "control-obstructed"
            s.world.getBlockAt(1, 64, 0).type shouldBe material
        }
    }

    test("geometry uses inclusive boxes and long arithmetic while city separation ignores height") {
        civsBoxVolume(worldBox(0, 0)) shouldBe 1
        civsBoxVolume(CivBox(CivPosition(-2, 3, -4), CivPosition(2, 4, 0))) shouldBe 50
        civsBoxVolume(CivBox(CivPosition(Int.MIN_VALUE, 0, 0), CivPosition(Int.MAX_VALUE, 0, 0))) shouldBe 0
        civsBoxVolume(CivBox(CivPosition(1, 0, 0), CivPosition(0, 0, 0))) shouldBe 0
        val city = worldCity(UUID.randomUUID(), worldBuilding(worldBox(0, 0)))
        civsIntersectsCity(worldBox(100, 100), city) shouldBe true
        civsIntersectsCity(worldBox(101, 101), city) shouldBe false
        civsIntersectsCity(CivBox(CivPosition(0, 1_000, 0), CivPosition(0, 1_001, 0)), city) shouldBe true
        civsContainsBox(worldBox(0, 2), worldBox(0, 1)) shouldBe true
        civsContainsBox(worldBox(1, 2), worldBox(0, 1)) shouldBe false
    }

    test("jungle logs cocoa and ground are captured for clearing or building with exact before states") {
        worldScenario { s ->
            val before = listOf("minecraft:jungle_log[axis=y]", "minecraft:cocoa[age=2,facing=west]",
                "minecraft:grass_block[snowy=false]", "minecraft:dirt", "minecraft:short_grass")
            before.forEachIndexed { x, data -> s.world.getBlockAt(x, 64, 0).blockData = Bukkit.createBlockData(data) }
            val originals = before.indices.map { s.world.getBlockAt(it, 64, 0).blockData.asString }
            val after = listOf("minecraft:air", "minecraft:air", "minecraft:stone", "minecraft:oak_planks", "minecraft:air")
            val building = worldBuilding(worldBox(0, 4))
            val owner = UUID.randomUUID()
            val captured = s.subject.capture(UUID.randomUUID(), owner, s.world.uid, building,
                after.mapIndexed { x, data -> worldCell(x, 64, data) }, null)
            s.scheduler.tick()
            val plan = completed(captured)
            plan.blocks.map { it.before } shouldBe originals
            plan.blocks.map { it.after } shouldBe after
            before.indices.map { s.world.getBlockAt(it, 64, 0).blockData.asString } shouldBe originals

            val unchanged = s.subject.revalidate(plan, owner)
            s.scheduler.tick()
            completed(unchanged) shouldBe Unit
            s.world.getBlockAt(0, 64, 0).type = Material.AIR
            val partiallyPlaced = s.subject.revalidate(plan, owner)
            s.scheduler.tick()
            completed(partiallyPlaced) shouldBe Unit
            s.world.getBlockAt(1, 64, 0).blockData = Bukkit.createBlockData("minecraft:cocoa[age=1,facing=west]")
            val drifted = s.subject.revalidate(plan, owner)
            s.scheduler.tick()
            completed(drifted) shouldBe Unit
            s.world.getBlockAt(1, 64, 0).blockData.asString shouldBe "minecraft:cocoa[age=1,facing=west]"
        }
    }

    test("water and waterlogged natural mangrove roots can be replaced by a foundation or air") {
        worldScenario { s ->
            s.world.getBlockAt(0, 64, 0).blockData = Bukkit.createBlockData("minecraft:water[level=3]")
            s.world.getBlockAt(1, 64, 0).blockData = Bukkit.createBlockData("minecraft:mangrove_roots[waterlogged=true]")
            val originals = (0..1).map { s.world.getBlockAt(it, 64, 0).blockData.asString }
            val building = worldBuilding(worldBox(0, 1))
            val captured = s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building,
                listOf(worldCell(0, 64, "minecraft:stone"), worldCell(1, 64, "minecraft:air")), null)
            s.scheduler.tick()
            val plan = completed(captured)
            plan.blocks.map { it.before } shouldBe originals
            plan.blocks.map { it.after } shouldBe listOf("minecraft:stone", "minecraft:air")
            (0..1).map { s.world.getBlockAt(it, 64, 0).blockData.asString } shouldBe originals
        }
    }

    test("four scans share one 2048-cell budget and a fifth request fails without reading the world") {
        worldScenario { s ->
            val size = CivsWorld.CELLS_PER_TICK / 4
            for (x in 0..(size shr 4)) s.world.loadChunk(x, 0)
            val building = worldBuilding(worldBox(0, size - 1))
            val requests = List(4) {
                s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building, worldCells(building), null)
            }
            failureReason(s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building, worldCells(building), null)) shouldBe "world-busy"
            s.scheduler.tick()
            requests.all { !it.isDone } shouldBe true
            s.scheduler.tick()
            requests.forEach { completed(it).blocks.size shouldBe size }
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
        }
    }

    test("world capture shares the native allowance and rechecks ownership on a resumed tick") {
        MockBukkitTestRuntime.open().use { paper ->
            WorldScenario(paper, sharedSteps = 1).use { s ->
                val work = checkNotNull(s.work)
                val building = worldBuilding(worldBox(0, 0))
                val city = worldCity(s.world.uid, building).copy(buildings = emptyList())
                s.cities += city
                val other = work.submit({ true }) { true }
                val capture = s.subject.capture(city.id, city.owner, city.worldId, building, worldCells(building), null)
                s.scheduler.tick()
                other.isDone shouldBe true
                capture.isDone shouldBe false
                paper.server.scheduler.performOneTick()
                s.scheduler.tick()
                capture.isDone shouldBe false
                s.cities[0] = city.copy(owner = UUID.randomUUID())
                paper.server.scheduler.performOneTick()
                s.scheduler.tick()
                failureReason(capture) shouldBe "not-authorized"
            }
        }
    }

    test("the time budget yields after an expensive cell without starving other scans") {
        MockBukkitTestRuntime.open().use { paper ->
            var nanos = 0L
            WorldScenario(paper) { nanos.also { nanos += CivsWorld.NANOS_PER_TICK } }.use { s ->
                val building = worldBuilding(worldBox(0, 0))
                val requests = List(4) {
                    s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building, worldCells(building), null)
                }
                repeat(4) { s.scheduler.tick() }
                requests.all { !it.isDone } shouldBe true
                repeat(4) { s.scheduler.tick() }
                requests.forEach { completed(it).blocks.size shouldBe 1 }
            }
        }
    }

    test("capture accepts asynchronous submission but scans only when its main-thread scheduler advances") {
        worldScenario { s ->
            val id = s.world.uid
            val building = worldBuilding(worldBox(0, 0))
            val request = CompletableFuture.supplyAsync {
                s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), id, building, worldCells(building), null)
            }.join()
            request.isDone shouldBe false
            s.scheduler.tick()
            completed(request).blocks.single().before shouldBe "minecraft:air"
        }
    }

    test("barriers remain absent from the before-image while the foundation is still empty") {
        worldScenario { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 63, 0), CivPosition(0, 66, 0)))
                .copy(entrance = CivPosition(0, 64, 0))
            val cells = listOf(
                worldCell(0, 63, "minecraft:stone"), worldCell(0, 64, "minecraft:air"),
                worldCell(0, 65, "minecraft:air"), worldCell(0, 66, "minecraft:barrier"),
            )
            val future = s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building, cells, null)
            s.scheduler.tick()
            val plan = completed(future)
            plan.blocks.size shouldBe 3
            plan.blocks.all { it.before == "minecraft:air" } shouldBe true
            plan.blocks.first().after shouldBe "minecraft:stone"
            s.world.getBlockAt(0, 63, 0).type shouldBe Material.AIR
        }
    }

    test("a skipped barrier leaves a chest and its inventory outside the replacement plan") {
        worldScenario { s ->
            val block = s.world.getBlockAt(0, 64, 0)
            block.type = Material.CHEST
            val chest = block.state as Chest
            chest.blockInventory.setItem(0, ItemStack(Material.DIAMOND, 3))
            (block.state as Chest).blockInventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
            val original = block.blockData.asString
            val building = worldBuilding(worldBox(0, 1))
            val future = s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building,
                listOf(worldCell(0, 64, "minecraft:barrier"), worldCell(1, 64, "minecraft:air")), null)
            s.scheduler.tick()
            completed(future).blocks.map { it.position } shouldBe listOf(CivPosition(1, 64, 0))
            block.blockData.asString shouldBe original
            (block.state as Chest).blockInventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
        }
    }

    test("the exact authored marker preserves a filled barrel during capture and revalidation") {
        worldScenario { s ->
            val control = CivPosition(0, 64, 0)
            val building = worldBuilding(worldBox(0, 1)).copy(anchor = CivPosition(-1, 63, 0), control = control)
            val block = s.world.getBlockAt(control.x, control.y, control.z).also { it.type = Material.BARREL }
            (block.state as Barrel).inventory.setItem(0, ItemStack(Material.DIAMOND, 3))
            val original = block.blockData.asString
            val owner = UUID.randomUUID()
            val captured = s.subject.capture(UUID.randomUUID(), owner, s.world.uid, building,
                listOf(worldCell(0, 64, "minecraft:structure_void"), worldCell(1, 64, "minecraft:air")), null)
            s.scheduler.tick()
            val plan = completed(captured)
            plan.blocks.map { it.position } shouldBe listOf(CivPosition(1, 64, 0))
            block.blockData.asString shouldBe original
            (block.state as Barrel).inventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)

            // Deposits after capture are permitted: the control's native inventory is never part of the paste.
            (block.state as Barrel).inventory.setItem(1, ItemStack(Material.OAK_LOG, 8))
            val revalidated = s.subject.revalidate(plan, owner)
            s.scheduler.tick()
            completed(revalidated) shouldBe Unit
            block.blockData.asString shouldBe original
            (block.state as Barrel).inventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
            (block.state as Barrel).inventory.getItem(1) shouldBe ItemStack(Material.OAK_LOG, 8)
        }
    }

    test("a missing authored barrel or any attempted plan write at its control is rejected with no mutation") {
        worldScenario { s ->
            val control = CivPosition(0, 64, 0)
            val building = worldBuilding(worldBox(0, 1)).copy(anchor = CivPosition(-1, 63, 0), control = control)
            val cells = listOf(worldCell(0, 64, "minecraft:structure_void"), worldCell(1, 64, "minecraft:air"))
            val owner = UUID.randomUUID()
            val missing = s.subject.capture(UUID.randomUUID(), owner, s.world.uid, building, cells, null)
            s.scheduler.tick()
            val rejected = rejection(missing)
            rejected.reason shouldBe "control-position-missing"
            rejected.values shouldBe mapOf("block" to "AIR", "x" to "0", "y" to "64", "z" to "0",
                "world" to s.world.uid.toString(), "world_name" to s.world.name)
            val block = s.world.getBlockAt(0, 64, 0).also { it.type = Material.BARREL }
            val capture = s.subject.capture(UUID.randomUUID(), owner, s.world.uid, building, cells, null)
            s.scheduler.tick()
            val plan = completed(capture)
            val malformed = plan.copy(blocks = plan.blocks + CivPlanBlock(control, block.blockData.asString, "minecraft:structure_void"))
            failureReason(s.subject.revalidate(malformed, owner)) shouldBe "invalid-plan"
            block.type = Material.STONE
            val changed = s.subject.revalidate(plan, owner)
            s.scheduler.tick()
            failureReason(changed) shouldBe "control-position-missing"
            block.type shouldBe Material.STONE
        }
    }

    test("preserved marker cells still require Lands permission and never empty their barrel") {
        worldScenario { s ->
            val control = CivPosition(0, 64, 0)
            val block = s.world.getBlockAt(0, 64, 0).also { it.type = Material.BARREL }
            (block.state as Barrel).inventory.setItem(0, ItemStack(Material.DIAMOND, 3))
            val lands = s.paper.createSimplePlugin("Lands")
            lands.server.pluginManager.disablePlugin(lands)
            val building = worldBuilding(worldBox(0, 1)).copy(anchor = CivPosition(-1, 63, 0), control = control)
            val captured = s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building,
                listOf(worldCell(0, 64, "minecraft:structure_void"), worldCell(1, 64, "minecraft:air")), null)
            s.scheduler.tick()
            val failure = rejection(captured)
            failure.reason shouldBe "lands-denied"
            failure.values["x"] shouldBe "0"
            failure.values["block"] shouldBe "BARREL"
            (block.state as Barrel).inventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
        }
    }

    test("a batch away from the control still checks its chunk without loading it") {
        worldScenario { s ->
            val control = CivPosition(32, 64, 0)
            val building = worldBuilding(worldBox(0, 32)).copy(anchor = CivPosition(-1, 63, 0), control = control)
            val plan = CivPlacementPlan(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building,
                listOf(CivPlanBlock(CivPosition(0, 64, 0), "minecraft:air", "minecraft:air")))
            s.world.isChunkLoaded(2, 0) shouldBe false
            val revalidated = s.subject.revalidate(plan, UUID.randomUUID())
            s.scheduler.tick()
            failureReason(revalidated) shouldBe "chunks-unloaded"
            s.world.isChunkLoaded(2, 0) shouldBe false
        }
    }

    test("the separate control permission check shares the scan budget after a full cell slice") {
        worldScenario { s ->
            for (x in 0..(CivsWorld.CELLS_PER_TICK shr 4)) s.world.loadChunk(x, 0)
            val control = CivPosition(0, 64, 0)
            s.world.getBlockAt(0, 64, 0).type = Material.BARREL
            val building = worldBuilding(worldBox(0, CivsWorld.CELLS_PER_TICK)).copy(anchor = CivPosition(-1, 63, 0), control = control)
            val plan = CivPlacementPlan(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building,
                (1..CivsWorld.CELLS_PER_TICK).map { CivPlanBlock(CivPosition(it, 64, 0), "minecraft:air", "minecraft:air") })
            val revalidated = s.subject.revalidate(plan, UUID.randomUUID())
            s.scheduler.tick()
            revalidated.isDone shouldBe false
            val lands = s.paper.createSimplePlugin("Lands")
            lands.server.pluginManager.disablePlugin(lands)
            s.scheduler.tick()
            val failure = rejection(revalidated)
            failure.reason shouldBe "lands-denied"
            failure.values["block"] shouldBe "BARREL"
            failure.values["x"] shouldBe "0"
        }
    }

    test("legacy origin controls retain their original structure-void cells and revalidation semantics") {
        worldScenario { s ->
            val origin = CivPosition(-1, 63, 0)
            val building = worldBuilding(worldBox(0, 1)).copy(anchor = origin, control = origin)
            val owner = UUID.randomUUID()
            val captured = s.subject.capture(UUID.randomUUID(), owner, s.world.uid, building,
                listOf(worldCell(0, 64, "minecraft:structure_void"), worldCell(1, 64, "minecraft:air")), null)
            s.scheduler.tick()
            val plan = completed(captured)
            plan.blocks.size shouldBe 2
            plan.blocks.first().after shouldBe "minecraft:structure_void"
            val revalidated = s.subject.revalidate(plan, owner)
            s.scheduler.tick()
            completed(revalidated) shouldBe Unit
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
            s.world.getBlockAt(origin.x, origin.y, origin.z).type shouldBe Material.STONE
        }
    }

    for (material in listOf(Material.CHEST, Material.BEDROCK)) test("actual replacement still rejects ${material.name} with exact coordinates") {
        worldScenario { s ->
            val block = s.world.getBlockAt(0, 64, 0)
            block.type = material
            val original = block.blockData.asString
            val building = worldBuilding(worldBox(0, 0))
            val future = s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building, worldCells(building), null)
            s.scheduler.tick()
            val failure = rejection(future)
            failure.reason shouldBe "protected-terrain"
            failure.values shouldBe mapOf("block" to material.name, "x" to "0", "y" to "64", "z" to "0",
                "world" to s.world.uid.toString(), "world_name" to s.world.name)
            block.blockData.asString shouldBe original
        }
    }

    for (material in listOf(Material.OAK_PLANKS, Material.STONE_BRICKS, Material.GLASS, Material.STRIPPED_JUNGLE_LOG,
        Material.LAVA, Material.WHITE_CONCRETE)) test("a new site can clear $material and use it for the automatic control") {
        worldScenario { s ->
            val marker = CivPosition(1, 64, 0)
            val building = worldBuilding(worldBox(0, 1)).copy(control = marker)
            (0..1).forEach { s.world.getBlockAt(it, 64, 0).type = material }
            val before = s.world.getBlockAt(0, 64, 0).blockData.asString
            val site = s.subject.captureSite(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building,
                listOf(worldCell(0, 64, "minecraft:air"), worldCell(1, 64, "minecraft:structure_void")), null)
            s.scheduler.tick()
            completed(site).blocks.single().before shouldBe before
            (0..1).map { s.world.getBlockAt(it, 64, 0).type } shouldBe listOf(material, material)
        }
    }

    test("bedrock stays protected inside an existing footprint and during revalidation") {
        worldScenario { s ->
            val site = worldBuilding(worldBox(0, 0)).copy(phase = BuildingPhase.SITE)
            val city = worldCity(s.world.uid, site)
            s.cities += city
            s.world.getBlockAt(0, 64, 0).type = Material.BEDROCK
            val building = site.copy(phase = BuildingPhase.CONSTRUCTING)
            val capture = s.subject.capture(city.id, city.owner, city.worldId, building, worldCells(building), site)
            s.scheduler.tick()
            failureReason(capture) shouldBe "protected-terrain"
            val plan = CivPlacementPlan(UUID.randomUUID(), city.id, city.worldId, building,
                listOf(CivPlanBlock(CivPosition(0, 64, 0), "minecraft:bedrock", "minecraft:air")))
            s.cities.clear()
            val validation = s.subject.revalidate(plan, city.owner)
            s.scheduler.tick()
            failureReason(validation) shouldBe "protected-terrain"
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.BEDROCK
        }
    }

    test("skipped barriers and replaceable river terrain retain fail-closed Lands checks") {
        worldScenario { s ->
            val lands = s.paper.createSimplePlugin("Lands")
            lands.server.pluginManager.disablePlugin(lands)
            val building = worldBuilding(worldBox(0, 1))
            s.world.getBlockAt(0, 64, 0).type = Material.CHEST
            val barrier = s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building,
                listOf(worldCell(0, 64, "minecraft:barrier"), worldCell(1, 64, "minecraft:air")), null)
            s.scheduler.tick()
            val deniedBarrier = rejection(barrier)
            deniedBarrier.reason shouldBe "lands-denied"
            deniedBarrier.values["block"] shouldBe "CHEST"
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.CHEST

            s.world.getBlockAt(0, 64, 0).type = Material.WATER
            val terrain = s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building,
                listOf(worldCell(0, 64, "minecraft:stone"), worldCell(1, 64, "minecraft:air")), null)
            s.scheduler.tick()
            failureReason(terrain) shouldBe "lands-denied"
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.WATER
        }
    }

    test("unloaded chunks are rejected and remain unloaded") {
        worldScenario { s ->
            val building = worldBuilding(worldBox(32, 32))
            s.world.isChunkLoaded(2, 0) shouldBe false
            val future = s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building, worldCells(building), null)
            s.scheduler.tick()
            failureReason(future) shouldBe "chunks-unloaded"
            s.world.isChunkLoaded(2, 0) shouldBe false
        }
    }

    test("world height and border checks reject before sampling an invalid footprint") {
        worldScenario { s ->
            val high = worldBuilding(CivBox(CivPosition(0, s.world.maxHeight, 0), CivPosition(0, s.world.maxHeight, 0)))
            val height = s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, high,
                listOf(worldCell(0, s.world.maxHeight, "minecraft:air")), null)
            s.scheduler.tick()
            failureReason(height) shouldBe "outside-world"
            s.world.worldBorder.size = 1.0
            s.world.worldBorder.setCenter(20.0, 20.0)
            val building = worldBuilding(worldBox(0, 0))
            val border = s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building, worldCells(building), null)
            s.scheduler.tick()
            failureReason(border) shouldBe "outside-border"
        }
    }

    test("warehouse rack maintenance changes only exact authored empty shelves and is idempotent") {
        worldScenario { s ->
            val building = worldBuilding(worldBox(0, 3)).copy(type = BuildingType.WAREHOUSE, phase = BuildingPhase.ACTIVE)
            val city = worldCity(s.world.uid, building); s.cities += city
            s.world.getBlockAt(0, 64, 0).type = Material.BOOKSHELF
            s.world.getBlockAt(1, 64, 0).type = Material.GOLD_BLOCK
            s.world.getBlockAt(2, 64, 0).type = Material.CHEST
            val chest = s.world.getBlockAt(2, 64, 0).state as org.bukkit.block.Chest
            chest.blockInventory.setItem(0, ItemStack(Material.DIAMOND, 3))
            val cells = (0..2).map { x -> CivPlanBlock(CivPosition(x, 64, 0), "minecraft:bookshelf",
                "minecraft:chest[facing=north,type=single,waterlogged=false]") }
            val repaired = s.subject.repairStorageRacks(city, building, cells)
            s.scheduler.tick()
            completed(repaired) shouldBe mapOf("changed" to 1, "unchanged" to 1, "conflicts" to 1, "occupied" to 0, "denied" to 0)
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.CHEST
            s.world.getBlockAt(1, 64, 0).type shouldBe Material.GOLD_BLOCK
            chest.blockInventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
            val again = s.subject.repairStorageRacks(city, building, cells)
            s.scheduler.tick()
            completed(again).getValue("changed") shouldBe 0
        }
    }

    test("ordinary workshop rack repair admits barrels and retains an occupied resulting container") {
        worldScenario { s ->
            val building = worldBuilding(worldBox(0, 1)).copy(type = BuildingType.SAWMILL, phase = BuildingPhase.ACTIVE)
            val city = worldCity(s.world.uid, building); s.cities += city
            s.world.getBlockAt(0, 64, 0).type = Material.BOOKSHELF
            val occupied = s.world.getBlockAt(1, 64, 0).also { it.type = Material.BARREL }
            val barrel = occupied.state as org.bukkit.block.Barrel
            barrel.inventory.setItem(0, ItemStack(Material.OAK_LOG, 17))
            val cells = listOf(
                CivPlanBlock(CivPosition(0, 64, 0), "minecraft:bookshelf", "minecraft:barrel[facing=north,open=false]"),
                CivPlanBlock(CivPosition(1, 64, 0), "minecraft:bookshelf", occupied.blockData.asString))
            val repaired = s.subject.repairStorageRacks(city, building, cells)
            s.scheduler.tick()
            completed(repaired).getValue("changed") shouldBe 1
            completed(repaired).getValue("unchanged") shouldBe 1
            s.world.getBlockAt(0, 64, 0).blockData.asString shouldBe cells.first().after
            val repeated = s.subject.repairStorageRacks(city, building, cells)
            s.scheduler.tick()
            completed(repeated).getValue("unchanged") shouldBe 2
            barrel.inventory.getItem(0) shouldBe ItemStack(Material.OAK_LOG, 17)
        }
    }

    test("access repair restores only exact inverse cells and all repair scans share one changed block per tick") {
        worldScenario { s ->
            val city = worldAccessCity(s)
            val feet = CivPosition(0, 64, 0)
            val support = CivPosition(1, 63, 0)
            s.world.getBlockAt(feet.x, feet.y, feet.z).type = Material.DIRT
            val repairs = listOf(
                worldAccessRepair(city, feet, CivPlanBlock(feet, "minecraft:dirt", "minecraft:air")),
                worldAccessRepair(city, support.copy(y = 64), CivPlanBlock(support, "minecraft:air", "minecraft:stone")))
            val repaired = s.subject.repairAutonomousAccess(city, repairs)
            s.scheduler.tick()
            repaired.isDone shouldBe false
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
            s.world.getBlockAt(1, 63, 0).type shouldBe Material.AIR
            s.scheduler.tick()
            completed(repaired) shouldBe mapOf("changed" to 2, "unchanged" to 0, "conflicts" to 0, "denied" to 0)
            s.world.getBlockAt(1, 63, 0).type shouldBe Material.STONE
            val replay = s.subject.repairAutonomousAccess(city, repairs)
            s.scheduler.tick()
            completed(replay) shouldBe mapOf("changed" to 0, "unchanged" to 2, "conflicts" to 0, "denied" to 0)
            s.cities.single() shouldBe city

            val concurrent = (0..1).map { x ->
                val point = CivPosition(x, 64, 0)
                s.world.getBlockAt(x, 64, 0).type = Material.DIRT
                s.subject.repairAutonomousAccess(city, listOf(worldAccessRepair(city, point,
                    CivPlanBlock(point, "minecraft:dirt", "minecraft:air"))))
            }
            s.scheduler.tick()
            (0..1).count { s.world.getBlockAt(it, 64, 0).type == Material.AIR } shouldBe 1
            s.scheduler.tick()
            concurrent.forEach { completed(it).getValue("changed") shouldBe 1 }
        }
    }

    for (obstacle in listOf("player-edit", "liquid", "container", "lands", "registered", "falling-support", "solid-head"))
    test("access repair preserves $obstacle and never turns it into a journal reward") {
        worldScenario { s ->
            var city = worldAccessCity(s)
            val standing = CivPosition(0, 64, 0)
            val point = standing.copy(y = when (obstacle) { "falling-support" -> 63; "solid-head" -> 65; else -> 64 })
            val block = s.world.getBlockAt(point.x, point.y, point.z)
            block.type = when (obstacle) {
                "player-edit" -> Material.COARSE_DIRT
                "liquid" -> Material.WATER
                "container" -> Material.CHEST
                "falling-support" -> Material.AIR
                else -> Material.DIRT
            }
            if (obstacle == "container") (block.state as Chest).blockInventory.setItem(0, ItemStack(Material.DIAMOND, 2))
            if (obstacle == "lands") {
                val lands = s.paper.createSimplePlugin("Lands")
                s.paper.server.pluginManager.disablePlugin(lands)
            }
            if (obstacle == "registered") {
                city = city.copy(inventory = CivInventory(CivStorageMode.VIRTUAL, containers = listOf(point)))
                s.cities.clear(); s.cities += city
            }
            val before = if (obstacle == "player-edit") "minecraft:dirt" else block.blockData.asString
            val after = when (obstacle) { "falling-support" -> "minecraft:sand"; "solid-head" -> "minecraft:stone"; else -> "minecraft:air" }
            val original = block.blockData.asString
            val repaired = s.subject.repairAutonomousAccess(city, listOf(worldAccessRepair(city, standing,
                CivPlanBlock(point, before, after))))
            s.scheduler.tick()
            completed(repaired) shouldBe mapOf("changed" to 0, "unchanged" to 0,
                "conflicts" to if (obstacle == "player-edit") 1 else 0, "denied" to if (obstacle == "player-edit") 0 else 1)
            block.blockData.asString shouldBe original
            s.cities.single() shouldBe city
            if (obstacle == "container") (block.state as Chest).blockInventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 2)
        }
    }

    test("an occupied historical cell remains untouched while the adjacent inverse completes") {
        worldScenario { s ->
            val city = worldAccessCity(s)
            val held = CivPosition(0, 64, 0)
            val clear = held.copy(x = 1)
            val repairs = listOf(held, clear).map { p ->
                s.world.getBlockAt(p.x, p.y, p.z).type = Material.DIRT
                worldAccessRepair(city, p, CivPlanBlock(p, "minecraft:dirt", "minecraft:air"))
            }
            s.subject.accessRepairBlocked = { id, world, p -> id == city.id && world == city.worldId && p == held }
            val result = s.subject.repairAutonomousAccess(city, repairs)
            s.scheduler.tick()
            completed(result).filterValues { it > 0 } shouldBe mapOf("changed" to 1, "deferred" to 1)
            s.world.getBlockAt(held.x, held.y, held.z).type shouldBe Material.DIRT
            s.world.getBlockAt(clear.x, clear.y, clear.z).type shouldBe Material.AIR
        }
    }

    for (drift in listOf("mode", "deletion", "protected-building", "offending-building", "construction"))
    test("access repair stops its unfinished suffix after $drift changes") {
        worldScenario { s ->
            val city = worldAccessCity(s)
            val repairs = (0..1).map { x ->
                val point = CivPosition(x, 64, 0)
                s.world.getBlockAt(x, 64, 0).type = Material.DIRT
                worldAccessRepair(city, point, CivPlanBlock(point, "minecraft:dirt", "minecraft:air"))
            }
            val repaired = s.subject.repairAutonomousAccess(city, repairs)
            s.scheduler.tick()
            repaired.isDone shouldBe false
            val changed = when (drift) {
                "mode" -> city.copy(autonomy = null)
                "deletion" -> city.copy(pendingDeletion = CivDeletion(null))
                "construction" -> city.copy(construction = CivConstruction(UUID.randomUUID(), city.buildings[1].id,
                    2, 1, 0, ConstructionPhase.CONSTRUCTING, Stock()))
                else -> city.copy(buildings = city.buildings.mapIndexed { index, building ->
                    if (index == if (drift == "protected-building") 0 else 1) building.copy(level = 2) else building
                })
            }
            s.cities.clear(); s.cities += changed
            s.scheduler.tick()
            failureReason(repaired) shouldBe "stale-building"
            s.world.getBlockAt(1, 64, 0).type shouldBe Material.DIRT
        }
    }

    test("access repair rejects duplicate or oversized native requests before mutating terrain") {
        worldScenario { s ->
            val city = worldAccessCity(s)
            val point = CivPosition(0, 64, 0)
            val repair = worldAccessRepair(city, point, CivPlanBlock(point, "minecraft:dirt", "minecraft:air"))
            failureReason(s.subject.repairAutonomousAccess(city, listOf(repair, repair))) shouldBe "invalid-plan"
            val oversized = List(513) { x -> repair.copy(standing = point.copy(x = x),
                cell = repair.cell.copy(position = point.copy(x = x))) }
            failureReason(s.subject.repairAutonomousAccess(city, oversized)) shouldBe "invalid-plan"
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
        }
    }

    test("warehouse repair preserves books inside an authored chiseled bookshelf") {
        worldScenario { s ->
            val building = worldBuilding(worldBox(0, 0)).copy(type = BuildingType.WAREHOUSE, phase = BuildingPhase.ACTIVE)
            val city = worldCity(s.world.uid, building); s.cities += city
            val block = s.world.getBlockAt(0, 64, 0); block.type = Material.CHISELED_BOOKSHELF
            val shelf = block.state as org.bukkit.block.ChiseledBookshelf
            shelf.inventory.setItem(0, ItemStack(Material.BOOK))
            shelf.update(true, false)
            val repair = s.subject.repairStorageRacks(city, building, listOf(CivPlanBlock(CivPosition(0, 64, 0),
                block.blockData.asString, "minecraft:chest[facing=north,type=single,waterlogged=false]")))
            s.scheduler.tick()
            completed(repair).getValue("occupied") shouldBe 1
            block.type shouldBe Material.CHISELED_BOOKSHELF
            (block.state as org.bukkit.block.ChiseledBookshelf).inventory.getItem(0) shouldBe ItemStack(Material.BOOK)
        }
    }

    test("site capture and construction allow blocked unsupported and wet approaches without changing them") {
        worldScenario { s ->
            val building = worldBuilding(worldBox(0, 0))
            val owner = UUID.randomUUID()
            for ((support, feet, head) in listOf(
                Triple(Material.STONE, Material.STONE, Material.OAK_FENCE),
                Triple(Material.SHORT_GRASS, Material.AIR, Material.AIR),
                Triple(Material.AIR, Material.AIR, Material.AIR),
                Triple(Material.STONE, Material.WATER, Material.WATER),
            )) {
                val before = listOf(support, feet, head)
                before.forEachIndexed { i, material -> s.world.getBlockAt(-1, 63 + i, 0).type = material }
                val site = s.subject.captureSite(UUID.randomUUID(), owner, s.world.uid, building, worldCells(building), null)
                s.scheduler.tick()
                val plan = completed(site)
                val construction = s.subject.capture(plan.cityId, owner, s.world.uid, building, worldCells(building), null)
                s.scheduler.tick()
                completed(construction).blocks shouldBe plan.blocks
                val revalidation = s.subject.revalidate(plan, owner)
                s.scheduler.tick()
                completed(revalidation) shouldBe Unit
                (63..65).map { s.world.getBlockAt(-1, it, 0).type } shouldBe before
            }
        }
    }

    test("an unloaded approach outside the footprint is neither scanned nor loaded") {
        worldScenario { s ->
            val building = worldBuilding(worldBox(0, 0)).copy(entrance = CivPosition(32, 64, 0))
            s.world.isChunkLoaded(2, 0) shouldBe false
            val captured = s.subject.captureSite(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building,
                worldCells(building), null)
            s.scheduler.tick()
            completed(captured).blocks.size shouldBe 1
            s.world.isChunkLoaded(2, 0) shouldBe false
        }
    }

    test("upgrade exempts only the exact previous footprint and permits a shifted source anchor") {
        worldScenario { s ->
            val old = worldBuilding(worldBox(0, 0)).copy(phase = BuildingPhase.ACTIVE)
            val city = worldCity(s.world.uid, old)
            s.cities += city
            s.world.getBlockAt(0, 64, 0).type = Material.CHEST
            val upgrade = old.copy(level = 2, anchor = CivPosition(1, 64, 0), bounds = worldBox(0, 1), phase = BuildingPhase.CONSTRUCTING)
            val accepted = s.subject.capture(city.id, city.owner, city.worldId, upgrade, worldCells(upgrade), old)
            s.scheduler.tick()
            completed(accepted).blocks.first().before.startsWith("minecraft:chest") shouldBe true
            s.world.getBlockAt(1, 64, 0).type = Material.CHEST
            val rejected = s.subject.capture(city.id, city.owner, city.worldId, upgrade, worldCells(upgrade), old)
            s.scheduler.tick()
            failureReason(rejected) shouldBe "protected-terrain"
        }
    }

    test("future cells accept manual clearing and rebuilding while bedrock and filled containers stay safe") {
        worldScenario { s ->
            val building = worldBuilding(worldBox(0, 1))
            val id = UUID.randomUUID()
            val plan = CivPlacementPlan(id, UUID.randomUUID(), s.world.uid, building, listOf(
                CivPlanBlock(CivPosition(0, 64, 0), "minecraft:oak_log[axis=y]", "minecraft:oak_planks"),
                CivPlanBlock(CivPosition(1, 64, 0), "minecraft:air", "minecraft:stone"),
            ))
            val city = worldCity(s.world.uid, building).copy(id = plan.cityId,
                construction = CivConstruction(id, building.id, 1, 0, 0, ConstructionPhase.PLACING, Stock(), plannedBuilding = building))
            s.cities += city
            // The player cleared the log and rebuilt another still-pending cell after capture.
            s.world.getBlockAt(0, 64, 0).type = Material.AIR
            s.world.getBlockAt(1, 64, 0).type = Material.GOLD_BLOCK
            val accepted = s.subject.revalidate(plan, city.owner)
            s.scheduler.tick()
            completed(accepted) shouldBe Unit
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
            s.world.getBlockAt(1, 64, 0).type shouldBe Material.GOLD_BLOCK

            s.world.getBlockAt(0, 64, 0).type = Material.BEDROCK
            val bedrock = s.subject.revalidate(plan, city.owner)
            s.scheduler.tick()
            failureReason(bedrock) shouldBe "protected-terrain"
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.BEDROCK
            val chest = s.world.getBlockAt(0, 64, 0).also { it.type = Material.CHEST }.state as org.bukkit.block.Container
            chest.inventory.setItem(0, ItemStack(Material.DIAMOND, 3))
            val filledContainer = s.subject.revalidate(plan, city.owner)
            s.scheduler.tick()
            failureReason(filledContainer) shouldBe "container-not-empty"
            chest.inventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
        }
    }

    test("an upgrade cannot abandon generated blocks outside its replacement footprint") {
        worldScenario { s ->
            val old = worldBuilding(worldBox(0, 2)).copy(phase = BuildingPhase.ACTIVE)
            val city = worldCity(s.world.uid, old)
            s.cities += city
            val smaller = old.copy(level = 2, bounds = worldBox(0, 1), phase = BuildingPhase.CONSTRUCTING)
            val capture = s.subject.capture(city.id, city.owner, city.worldId, smaller, worldCells(smaller), old)
            s.scheduler.tick()
            failureReason(capture) shouldBe "upgrade-footprint-changed"
        }
    }

    for (material in listOf(Material.CHEST, Material.BEDROCK)) test("a $material support cannot become an unusable locked control") {
        worldScenario { s ->
            val control = CivPosition(-1, 63, 0)
            s.world.getBlockAt(control.x, control.y, control.z).type = material
            val building = worldBuilding(worldBox(0, 0)).copy(anchor = control, control = control)
            val capture = s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building, worldCells(building), null)
            s.scheduler.tick()
            failureReason(capture) shouldBe "control-obstructed"
            s.world.getBlockAt(control.x, control.y, control.z).type shouldBe material
        }
    }

    for (registered in listOf(false, true)) test("starting a site preserves a registered=$registered player container") {
        worldScenario { s ->
            val site = worldBuilding(worldBox(0, 0)).copy(phase = BuildingPhase.SITE)
            val point = CivPosition(0, 64, 0)
            val city = worldCity(s.world.uid, site).copy(inventory = CivInventory(CivStorageMode.PHYSICAL,
                containers = if (registered) listOf(point) else emptyList()))
            s.cities += city
            val block = s.world.getBlockAt(0, 64, 0).also { it.type = Material.CHEST }
            if (!registered) (block.state as Chest).blockInventory.setItem(0, ItemStack(Material.DIAMOND, 3))
            val target = site.copy(phase = BuildingPhase.CONSTRUCTING)
            val capture = s.subject.capture(city.id, city.owner, city.worldId, target, worldCells(target), site)
            s.scheduler.tick()
            val refusal = rejection(capture)
            refusal.reason shouldBe if (registered) "registered-container" else "container-not-empty"
            if (!registered) {
                refusal.values["before"] shouldBe block.blockData.asString
                refusal.values["after"] shouldBe "minecraft:air"
            }
            block.type shouldBe Material.CHEST
            if (!registered) (block.state as Chest).blockInventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
        }
    }

    test("another building cannot cover a control located outside the original footprint") {
        worldScenario { s ->
            val hall = worldBuilding(worldBox(10, 10)).copy(phase = BuildingPhase.ACTIVE, control = CivPosition(0, 64, 0))
            val city = worldCity(s.world.uid, hall)
            s.cities += city
            val candidate = worldBuilding(worldBox(0, 0)).copy(type = BuildingType.HOUSE)
            val capture = s.subject.capture(city.id, city.owner, city.worldId, candidate, worldCells(candidate), null)
            s.scheduler.tick()
            failureReason(capture) shouldBe "building-overlap"
        }
    }

    test("planned upgrade overlap and owner mismatch are rejected before block capture") {
        worldScenario { s ->
            val hall = worldBuilding(worldBox(10, 10)).copy(phase = BuildingPhase.ACTIVE)
            val planned = hall.copy(level = 2, bounds = worldBox(0, 10), phase = BuildingPhase.CONSTRUCTING)
            val city = worldCity(s.world.uid, hall).copy(construction = CivConstruction(UUID.randomUUID(), hall.id,
                2, 1, 0, ConstructionPhase.CONSTRUCTING, Stock(), plannedBuilding = planned))
            s.cities += city
            val candidate = worldBuilding(worldBox(0, 0)).copy(type = BuildingType.HOUSE)
            val denied = s.subject.capture(city.id, UUID.randomUUID(), city.worldId, candidate, worldCells(candidate), null)
            val overlap = s.subject.capture(city.id, city.owner, city.worldId, candidate, worldCells(candidate), null)
            s.scheduler.tick()
            failureReason(denied) shouldBe "not-authorized"
            failureReason(overlap) shouldBe "building-overlap"
        }
    }

    test("a new footprint cannot cover another building's pending entrance preparation") {
        worldScenario { s ->
            val hall = worldBuilding(worldBox(10, 10)).copy(phase = BuildingPhase.SITE,
                entrance = CivPosition(0, 65, 0), control = CivPosition(10, 64, 0))
            val point = CivPosition(0, 64, 0)
            val city = worldCity(s.world.uid, hall).copy(pendingControls = listOf(CivControlPlacement(
                hall.id, requireNotNull(hall.control), "minecraft:air", listOf(CivPlanBlock(point, "minecraft:air", "minecraft:dirt")))))
            s.cities += city
            val building = worldBuilding(worldBox(0, 0)).copy(type = BuildingType.HOUSE)
            val capture = s.subject.captureSite(city.id, city.owner, city.worldId, building, worldCells(building), null)
            s.scheduler.tick()
            failureReason(capture) shouldBe "building-overlap"
            s.world.getBlockAt(point.x, point.y, point.z).type shouldBe Material.AIR
        }
    }

    test("a signed cut leaves a completed path or dry tread on its own route intact at admission and replay") {
        worldScenario(collisionWorld = true) { s ->
            val route = (3 downTo -1).map { x -> CivPosition(x, if (x >= 2) 66 else 67, 2) }
            val crusher = worldBuilding(worldBox(0, 0)).copy(type = BuildingType.CRUSHER, entrance = route.last())
            val cut = CivPlanBlock(CivPosition(1, 66, 0), "minecraft:dirt", "minecraft:air")
            val original = worldTerraformPlan(s, listOf(cut), crusher)
            val terrain = original.terrain!!.copy(route = route, platformEdgeCells = setOf(cut.position))
            val city = worldTerraformCity(s, original)
            val proposal = city.copy(buildings = emptyList(), construction = null)
            for (p in route) s.world.getBlockAt(p.x, p.y - 1, p.z).type = Material.DIRT
            val soil = s.world.getBlockAt(1, 66, 0).also { it.type = Material.DIRT }
            val side = s.world.getBlockAt(1, 66, 1)
            s.world.getBlockAt(1, 65, 1).type = Material.DIRT
            fun capture() = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, crusher,
                listOf(worldCell(0, 64, "minecraft:stone")), terrain).also { s.scheduler.tick() }
            val stair = "minecraft:oak_stairs[facing=west,half=bottom,shape=straight,waterlogged=false]"
            s.cities[0] = proposal
            for (state in listOf(stair.replace("false", "true"), stair.replace("bottom", "top"),
                stair.replace("oak", "brick"), "minecraft:wall_torch", "minecraft:ladder")) {
                side.setBlockData(Bukkit.createBlockData(state), false)
                failureReason(capture()) shouldBe "platform-edge-obstructed"
                soil.type shouldBe Material.DIRT
            }
            for (state in listOf(stair, "minecraft:dirt_path")) {
                s.cities[0] = proposal
                soil.type = Material.DIRT
                side.setBlockData(Bukkit.createBlockData(state), false)
                completed(capture()).terrain!!.blocks shouldBe listOf(cut)
                side.type = Material.AIR
                val accepted = completed(capture())
                side.setBlockData(Bukkit.createBlockData(state), false)
                val order = city.construction!!.copy(id = accepted.id)
                s.cities[0] = city.copy(construction = order.copy(phase = ConstructionPhase.PAUSED,
                    failure = "platform-edge-obstructed"))
                val proof = s.subject.checkPausedEarthwork(accepted, city.owner, listOf(cut), 0)
                s.scheduler.tick()
                completed(proof) shouldBe Unit
                soil.type shouldBe Material.DIRT
                side.blockData.asString shouldBe state
                s.cities[0] = city.copy(construction = order)
                fun apply(plan: CivPlacementPlan) = s.subject.applyTerraform(plan, city.owner, listOf(cut), 0,
                    { true }, {}).also { s.scheduler.tick() }
                val wrongGrade = route.map { if (it.x == 1) it.copy(y = 66) else it }
                failureReason(apply(accepted.copy(terrain = terrain.copy(route = wrongGrade)))) shouldBe "platform-edge-obstructed"
                val above = s.world.getBlockAt(1, 67, 0)
                above.setBlockData(Bukkit.createBlockData(state), false)
                failureReason(apply(accepted)) shouldBe "platform-edge-obstructed"
                above.blockData.asString shouldBe state
                above.type = Material.AIR
                soil.type shouldBe Material.DIRT
                side.blockData.asString shouldBe state
                completed(apply(accepted)) shouldBe Unit
                soil.type shouldBe Material.AIR
                side.blockData.asString shouldBe state
            }
        }
    }

    test("terrain capture keeps exact originals and schematic before states use the terrain overlay") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            val cell = CivPlanBlock(CivPosition(0, 64, 0), "minecraft:dirt", "minecraft:air")
            val proposed = worldTerraformPlan(s, listOf(cell), building)
            val city = worldTerraformCity(s, proposed).copy(buildings = emptyList(), construction = null)
            s.cities.clear(); s.cities += city
            s.world.getBlockAt(0, 64, 0).type = Material.DIRT
            val capture = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                listOf(worldCell(0, 64, "minecraft:stone")), proposed.terrain)
            s.scheduler.tick()
            val plan = completed(capture)
            plan.terrain!!.blocks shouldBe listOf(cell)
            plan.blocks.single().before shouldBe "minecraft:air"
            plan.blocks.single().after shouldBe "minecraft:stone"
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.DIRT

            s.world.getBlockAt(0, 64, 0).type = Material.COARSE_DIRT
            val refreshed = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                listOf(worldCell(0, 64, "minecraft:stone")), proposed.terrain)
            s.scheduler.tick()
            completed(refreshed).terrain!!.blocks.single() shouldBe cell.copy(before = "minecraft:coarse_dirt")
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.COARSE_DIRT
        }
    }

    for ((data, y, allowed) in listOf(
        Triple("minecraft:gravel", 63, true),
        Triple("minecraft:sand", 63, true),
        Triple("minecraft:red_sand", 63, true),
        Triple("minecraft:gravel", 65, true),
        Triple("minecraft:sand", 65, true),
        Triple("minecraft:red_sand", 65, true),
        Triple("minecraft:bedrock", 63, false),
        Triple("minecraft:chest", 63, false),
        Triple("minecraft:oak_planks", 63, true),
        Triple("minecraft:cobblestone", 63, true),
        Triple("minecraft:water", 63, false),
        Triple("minecraft:lava", 63, false),
        Triple("minecraft:mangrove_roots[waterlogged=true]", 63, false),
    )) test("prepared autonomous capture ${if (allowed) "accepts" else "rejects"} $data at y=$y outside its terrain overlay") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 63, 0), CivPosition(0, 65, 0)))
            val prepared = CivPlanBlock(CivPosition(0, 64, 0), "minecraft:dirt", "minecraft:air")
            val proposed = worldTerraformPlan(s, listOf(prepared), building)
            val city = worldTerraformCity(s, proposed).copy(buildings = emptyList(), construction = null)
            s.cities.clear(); s.cities += city
            s.world.getBlockAt(0, 64, 0).type = Material.DIRT
            val blockData = Bukkit.createBlockData(data)
            val target = s.world.getBlockAt(0, y, 0).also {
                it.type = blockData.material
                it.blockData = blockData
            }
            if (blockData.material == Material.CHEST) (target.state is org.bukkit.block.TileState) shouldBe true
            val original = target.blockData.asString
            val capture = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                listOf(worldCell(0, 63, "minecraft:stone"), worldCell(0, 64, "minecraft:air"),
                    worldCell(0, 65, "minecraft:air")), proposed.terrain)
            s.scheduler.tick()
            if (allowed) {
                val plan = completed(capture)
                plan.terrain!!.blocks shouldBe listOf(prepared)
                plan.blocks.single { it.position == CivPosition(0, y, 0) }.before shouldBe original
                plan.blocks.single { it.position == prepared.position }.before shouldBe "minecraft:air"
            } else {
                val failure = rejection(capture)
                failure.reason shouldBe "autonomy-terrain"
                failure.values shouldBe mapOf("block" to target.type.name, "x" to "0", "y" to y.toString(), "z" to "0")
            }
            target.blockData.asString shouldBe original
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.DIRT
        }
    }

    test("a stone directly over tall grass skips only that curb column before placement admission") {
        worldScenario(collisionWorld = true) { s ->
            val route = (-11..-1).map { CivPosition(it, 64, 0) }
            val shop = worldBuilding(worldBox(0, 0)).copy(type = BuildingType.BUILDER_HUT, entrance = route.last())
            val city = worldCity(s.world.uid, shop).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            val flower = CivPosition(-9, 63, 2)
            val grass = CivPosition(-8, 63, 2)
            val columns = listOf(flower, grass).map { p ->
                s.world.getBlockAt(p.x, p.y, p.z).type = Material.GRASS_BLOCK
                CivTerraformColumn(p.x, p.z, 63, 63, 63, supportY = 63,
                    streetEdge = CivStreetEdge(p.copy(z = 1), CivsRoadCurb.STONE, true))
            }
            s.world.getBlockAt(-9, 64, 2).type = Material.OXEYE_DAISY
            for ((y, half) in listOf(64 to "lower", 65 to "upper"))
                s.world.getBlockAt(-8, y, 2).blockData = Bukkit.createBlockData("minecraft:tall_grass[half=$half]")
            s.world.getBlockAt(-8, 66, 2).type = Material.STONE
            val draft = CivTerraformDraft(shop, columns, route, 63)
            val capture = s.subject.captureTerraform(city, draft, java.util.concurrent.Executor(Runnable::run))
            repeat(10) { if (!capture.isDone) s.scheduler.tick() }
            val terrain = completed(capture)
            terrain.blocks.map { it.position } shouldBe listOf(flower.copy(y = 64), flower)
            val accepted = s.subject.capture(city.id, city.owner, city.worldId, shop,
                listOf(worldCell(0, 64, "minecraft:oak_planks")), null, terrain)
            repeat(10) { if (!accepted.isDone) s.scheduler.tick() }
            completed(accepted).terrain?.blocks shouldBe terrain.blocks
            for (y in 64..65) s.world.getBlockAt(-8, y, 2).type shouldBe Material.TALL_GRASS
            s.world.getBlockAt(-8, 66, 2).type shouldBe Material.STONE
        }
    }

    test("a signed crossing fill tolerates regrown cover, but still needs support and an untouched floor") {
        worldScenario(collisionWorld = true) { s ->
            s.world.loadChunk(-1, 0)
            val road = (-11..-1).map { x -> CivPosition(x, 66, 0) }
            val shop = worldBuilding(worldBox(0, 0)).copy(type = BuildingType.BUILDER_HUT, entrance = road.last())
            val at = CivPosition(-3, 65, 2)
            val fill = CivPlanBlock(at, "minecraft:air", CivsStreetStairs.BED)
            val original = worldTerraformPlan(s, listOf(fill), shop)
            val plan = original.copy(terrain = original.terrain!!.copy(
                bounds = CivBox(CivPosition(-11, 64, 0), CivPosition(0, 66, 2)), route = road, platformEdgeCells = setOf(at)))
            CivsStreetGrading.valid(shop, road, fill) shouldBe true
            val city = worldTerraformCity(s, plan)
            val block = s.world.getBlockAt(at.x, at.y, at.z)
            val support = s.world.getBlockAt(at.x, at.y - 1, at.z)
            fun apply() = s.subject.applyTerraform(plan, city.owner, listOf(fill), 0, { true }, {})
                .also { s.scheduler.tick() }

            block.type = Material.SHORT_GRASS
            support.type = Material.AIR
            failureReason(apply()) shouldBe "platform-edge-support"
            support.type = Material.DIRT
            block.type = Material.BRICKS
            failureReason(apply()) shouldBe "world-changed"
            block.type shouldBe Material.BRICKS
            for (material in listOf(Material.SHORT_GRASS, Material.SNOW)) {
                block.type = material
                completed(apply()) shouldBe Unit
                block.type shouldBe Material.COARSE_DIRT
            }
        }
    }

    test("turf growing over a signed earth cut does not pause the work or skip its neighbours") {
        worldScenario(collisionWorld = true) { s ->
            val at = CivPosition(1, 65, 0)
            val cut = CivPlanBlock(at, "minecraft:dirt", "minecraft:air")
            val original = worldTerraformPlan(s, listOf(cut))
            val plan = original.copy(terrain = original.terrain!!.copy(platformEdgeCells = setOf(at)))
            val city = worldTerraformCity(s, plan)
            val block = s.world.getBlockAt(at.x, at.y, at.z)
            val above = s.world.getBlockAt(at.x, at.y + 1, at.z)
            val changed = mutableListOf<CivPlanBlock>()
            fun apply() = s.subject.applyTerraform(plan, city.owner, listOf(cut), 0, { true }, changed::add)
                .also { s.scheduler.tick() }

            block.type = Material.GRASS_BLOCK
            above.type = Material.GRAVEL
            failureReason(apply()) shouldBe "platform-edge-obstructed"
            block.type shouldBe Material.GRASS_BLOCK
            above.type = Material.AIR
            for (material in listOf(Material.BRICKS, Material.COARSE_DIRT, Material.DIRT_PATH, Material.WATER)) {
                block.type = material
                failureReason(apply()) shouldBe "world-changed"
                block.type shouldBe material
            }
            changed.isEmpty() shouldBe true
            block.type = Material.GRASS_BLOCK
            completed(apply()) shouldBe Unit
            block.type shouldBe Material.AIR
            changed shouldBe listOf(cut)
        }
    }

    test("paused earthwork proves the first unfinished cut after a paid prefix without writing it") {
        worldScenario(collisionWorld = true) { s ->
            val at = CivPosition(1, 65, 0)
            val cut = CivPlanBlock(at, "minecraft:dirt", "minecraft:air")
            val prefix = CivPlanBlock(CivPosition(0, 64, 0), "minecraft:air", "minecraft:dirt")
            val cells = listOf(prefix, cut)
            val original = worldTerraformPlan(s, cells)
            val plan = original.copy(terrain = original.terrain!!.copy(platformEdgeCells = setOf(at)))
            val city = worldTerraformCity(s, plan)
            val paused = city.copy(construction = city.construction!!.copy(phase = ConstructionPhase.PAUSED,
                failure = "world-changed"))
            s.cities[0] = paused
            val block = s.world.getBlockAt(at.x, at.y, at.z)
            val above = s.world.getBlockAt(at.x, at.y + 1, at.z)
            val paid = s.world.getBlockAt(0, 64, 0)
            paid.type = Material.DIRT
            block.type = Material.GRASS_BLOCK
            fun check(candidate: CivPlacementPlan = plan, cursor: Int = 0) =
                s.subject.checkPausedEarthwork(candidate, city.owner, cells, cursor).also { s.scheduler.tick() }

            completed(check()) shouldBe Unit
            block.type shouldBe Material.GRASS_BLOCK
            paid.type shouldBe Material.DIRT
            s.cities.single() shouldBe paused
            failureReason(check(cursor = 1)) shouldBe "invalid-plan"
            failureReason(check(plan.copy(adminPlacement = true))) shouldBe "stale-construction"
            s.cities[0] = city
            failureReason(check()) shouldBe "stale-construction"
            s.cities[0] = paused
            above.type = Material.GRAVEL
            failureReason(check()) shouldBe "platform-edge-obstructed"
            above.type = Material.AIR
            for (material in listOf(Material.BRICKS, Material.DIRT, Material.AIR)) {
                block.type = material
                failureReason(check()) shouldBe "world-changed"
                block.type shouldBe material
            }
            block.type = Material.GRASS_BLOCK
            paid.type = Material.AIR
            failureReason(check()) shouldBe "world-changed"
            paid.type shouldBe Material.AIR
            block.type shouldBe Material.GRASS_BLOCK
        }
    }

    test("a paused crusher checks its unblocked signed cut without clearing unsigned cover or the next cell") {
        worldScenario(collisionWorld = true) { s ->
            val cap = CivPlanBlock(CivPosition(1, 67, 0), "minecraft:short_grass", "minecraft:air")
            val cut = CivPlanBlock(CivPosition(1, 66, 0), "minecraft:dirt", "minecraft:air")
            val cells = listOf(cap, cut)
            val crusher = worldBuilding(worldBox(0, 0)).copy(type = BuildingType.CRUSHER)
            val original = worldTerraformPlan(s, cells, crusher)
            val plan = original.copy(terrain = original.terrain!!.copy(platformEdgeCells = setOf(cap.position, cut.position)))
            val city = worldTerraformCity(s, plan)
            val paused = city.copy(construction = city.construction!!.copy(phase = ConstructionPhase.PAUSED,
                failure = "platform-edge-obstructed"))
            s.cities[0] = paused
            val soil = s.world.getBlockAt(1, 66, 0)
            val cover = s.world.getBlockAt(1, 67, 0)
            val side = s.world.getBlockAt(1, 66, 1)
            fun proof(source: CivPlacementPlan = plan) =
                s.subject.checkPausedEarthwork(source, city.owner, listOf(cut), 1).also { s.scheduler.tick() }

            soil.type = Material.DIRT
            completed(proof()) shouldBe Unit
            for (material in listOf(Material.SNOW, Material.SHORT_GRASS, Material.FERN)) {
                cover.type = material
                completed(proof()) shouldBe Unit
                cover.type shouldBe material
                val unsigned = plan.copy(terrain = original.terrain.copy(platformEdgeCells = setOf(cut.position)))
                failureReason(proof(unsigned)) shouldBe "platform-edge-obstructed"
                cover.type shouldBe material
            }
            cover.type = Material.GRAVEL
            failureReason(proof()) shouldBe "platform-edge-obstructed"
            cover.type shouldBe Material.GRAVEL
            cover.type = Material.AIR
            for (material in listOf(Material.WATER, Material.WALL_TORCH)) {
                side.type = material
                failureReason(proof()) shouldBe "platform-edge-obstructed"
                side.type shouldBe material
            }
            side.type = Material.AIR
            soil.type shouldBe Material.DIRT
            soil.type = Material.BRICKS
            failureReason(proof()) shouldBe "world-changed"
            soil.type shouldBe Material.BRICKS
            soil.type = Material.AIR
            failureReason(proof()) shouldBe "world-changed"
            soil.type = Material.DIRT
            failureReason(proof(original)) shouldBe "world-changed"
            s.cities.single() shouldBe paused
        }
    }

    test("paid final bank cuts next to another street recover a snowfall without touching the street or counting it twice") {
        bankScenario { s ->
            val cut = CivPlanBlock(CivPosition(1, 66, 0), "minecraft:dirt", "minecraft:air")
            val turf = CivPlanBlock(CivPosition(1, 65, 0), "minecraft:dirt", CivsEntrancePath.GRASS)
            val work = listOf(cut, turf)
            val original = worldTerraformPlan(s, work, worldBuilding(worldBox(0, 0)).copy(type = BuildingType.CRUSHER))
            val ground = requireNotNull(original.terrain)
            val terrain = ground.copy(platformEdgeCells = work.mapTo(hashSetOf()) { it.position },
                bounds = ground.bounds.copy(max = ground.bounds.max.copy(y = 67)))
            val plan = original.copy(capturedSha256 = "e".repeat(64), terrain = terrain)
            val city = worldTerraformCity(s, plan)
            val order = requireNotNull(city.construction).copy(payment = CivConstructionPayment(reservedBatch = 0))
            val active = city.copy(construction = order)
            val paused = city.copy(construction = order.copy(phase = ConstructionPhase.PAUSED, failure = "platform-edge-obstructed"))
            fun at(y: Int, z: Int = 0) = s.world.getBlockAt(1, y, z)
            val road = at(66, 1)
            val base = at(65, 1)
            val soil = at(66)
            val cap = at(65)
            val top = at(67)
            val events = mutableListOf<CivPlanBlock>()
            fun probe(source: CivPlacementPlan = plan) =
                s.subject.checkPausedEarthwork(source, city.owner, work, 0).also { s.scheduler.tick() }
            fun run() = s.subject.applyTerraform(plan, city.owner, work, 0, { true }, events::add)
            fun reset() {
                s.cities[0] = paused
                soil.type = Material.DIRT
                cap.type = Material.DIRT
                top.type = Material.SNOW
                base.type = Material.DIRT
                road.type = Material.DIRT_PATH
                events.clear()
            }

            reset()
            completed(probe()) shouldBe Unit
            s.cities.single() shouldBe paused
            top.type shouldBe Material.SNOW
            soil.type shouldBe Material.DIRT
            s.cities[0] = active
            val live = run()
            s.scheduler.tick()
            top.type shouldBe Material.AIR
            soil.type shouldBe Material.DIRT
            events shouldBe emptyList()
            s.scheduler.tick()
            soil.type shouldBe Material.AIR
            events shouldBe listOf(cut)
            s.scheduler.tick()
            completed(live) shouldBe Unit
            events shouldBe work
            cap.type shouldBe Material.GRASS_BLOCK
            road.type shouldBe Material.DIRT_PATH
            base.type shouldBe Material.DIRT

            // The same reserved slice resumes after an interrupted write and a second snowfall.
            events.clear()
            s.cities[0] = paused
            cap.setBlockData(Bukkit.createBlockData("minecraft:grass_block[snowy=true]"), false)
            soil.type = Material.SNOW
            completed(probe()) shouldBe Unit
            soil.type shouldBe Material.SNOW
            s.cities[0] = active
            val replay = run()
            repeat(2) { s.scheduler.tick() }
            completed(replay) shouldBe Unit
            events shouldBe work
            soil.type shouldBe Material.AIR
            road.type shouldBe Material.DIRT_PATH
            cap.blockData.asString shouldBe CivsEntrancePath.GRASS

            // A snowfall after the cut and before a later turf slice is still visible.
            soil.type = Material.SNOW
            cap.setBlockData(Bukkit.createBlockData("minecraft:grass_block[snowy=true]"), false)
            val fresh = s.subject.applyTerraform(plan, city.owner, listOf(turf), 1, { true }, {})
            s.scheduler.tick()
            completed(fresh) shouldBe Unit
            cap.blockData.asString shouldBe "minecraft:grass_block[snowy=true]"
            soil.type shouldBe Material.SNOW

            // All four sides and the support must pass even after one neighbour matched.
            for ((target, bad) in listOf(top to Material.FERN, top to Material.GRAVEL, base to Material.AIR,
                base to Material.WATER, cap to Material.AIR, cap to Material.BRICKS, road to Material.OAK_STAIRS,
                at(66, -1) to Material.WALL_TORCH, at(67, 1) to Material.STONE,
                at(68) to Material.DIRT, at(65, -1) to Material.WATER, s.world.getBlockAt(0, 66, 0) to Material.WATER)) {
                reset()
                target.type = bad
                probe().isCompletedExceptionally shouldBe true
                target.type shouldBe bad
                soil.type shouldBe Material.DIRT
                target.type = Material.AIR
            }
            reset()
            top.setBlockData(Bukkit.createBlockData("minecraft:snow[layers=2]"), false)
            probe().isCompletedExceptionally shouldBe true
            top.blockData.asString shouldBe "minecraft:snow[layers=2]"
            reset()
            soil.type = Material.SNOW
            probe().isCompletedExceptionally shouldBe true
            top.type shouldBe Material.SNOW
            soil.type shouldBe Material.SNOW
            reset()
            val over = CivPlanBlock(CivPosition(1, 67, 0), "minecraft:air", "minecraft:torch")
            val under = CivPlanBlock(CivPosition(1, 64, 1), "minecraft:air", "minecraft:dirt")
            for (bad in listOf(plan.copy(terrain = terrain.copy(platformEdgeCells = setOf(cut.position))),
                plan.copy(terrain = terrain.copy(bounds = ground.bounds)), plan.copy(capturedSha256 = null),
                plan.copy(blocks = plan.blocks + over), plan.copy(blocks = plan.blocks + under),
                plan.copy(terrain = terrain.copy(blocks = work + under)),
                plan.copy(terrain = terrain.copy(blocks = work + over)))) {
                probe(bad).isCompletedExceptionally shouldBe true
                top.type shouldBe Material.SNOW
            }
            s.cities[0] = paused.copy(construction = paused.construction!!.copy(payment = CivConstructionPayment()))
            probe().isCompletedExceptionally shouldBe true
            s.cities[0] = active
            val interrupted = run()
            s.scheduler.tick()
            top.type shouldBe Material.AIR
            base.type = Material.WATER
            s.scheduler.tick()
            failureReason(interrupted) shouldBe "platform-edge-obstructed"
            soil.type shouldBe Material.DIRT
            events shouldBe emptyList()
            road.type shouldBe Material.DIRT_PATH
            reset()
            s.cities[0] = active
            road.type = Material.AIR
            val brokenTurf = run()
            s.scheduler.tick()
            top.type shouldBe Material.AIR
            cap.type = Material.AIR
            s.scheduler.tick()
            failureReason(brokenTurf) shouldBe "world-changed"
            soil.type shouldBe Material.DIRT
            events shouldBe emptyList()

            // A new scan has no in-memory clearance marker. The signed lower cell
            // still has to be intact after a restart, even if the road disappeared.
            cap.type = Material.BRICKS
            val afterStop = run()
            s.scheduler.tick()
            failureReason(afterStop) shouldBe "world-changed"
            soil.type shouldBe Material.DIRT
            events shouldBe emptyList()

            reset()
            s.cities[0] = active
            val justCut = s.subject.applyTerraform(plan, city.owner, listOf(cut), 0, { true }, events::add)
            repeat(2) { s.scheduler.tick() }
            completed(justCut) shouldBe Unit
            events shouldBe listOf(cut)
            cap.type shouldBe Material.DIRT
            val justTurf = s.subject.applyTerraform(plan, city.owner, listOf(turf), 1, { true }, events::add)
            s.scheduler.tick()
            completed(justTurf) shouldBe Unit
            events shouldBe work
            cap.type shouldBe Material.GRASS_BLOCK
        }
    }

    test("a partly landed ten-cell crusher batch restores four turf edges after snow and a fresh scan") {
        bankScenario { s ->
            val base = worldBuilding(worldBox(0, 0)).copy(type = BuildingType.CRUSHER,
                bounds = worldBox(0, 0).copy(max = CivPosition(0, 64, 4)))
            val cells = (0..4).flatMap { z ->
                listOf(CivPlanBlock(CivPosition(1, 66, z), if (z <= 1) "minecraft:dirt" else CivsEntrancePath.GRASS, "minecraft:air"),
                    CivPlanBlock(CivPosition(1, 65, z), if (z == 1) "minecraft:stone" else "minecraft:dirt", CivsEntrancePath.GRASS))
            }
            val original = worldTerraformPlan(s, cells, base)
            val ground = requireNotNull(original.terrain)
            val terrain = ground.copy(platformEdgeCells = cells.mapTo(hashSetOf()) { it.position },
                bounds = ground.bounds.copy(max = ground.bounds.max.copy(y = 67)))
            // A large, unrelated schematic makes the negative footprint span several scan steps.
            val plan = original.copy(capturedSha256 = "f".repeat(64), terrain = terrain, blocks = (0..512).map {
                CivPlanBlock(CivPosition(8 + it % 8, 64 + it / 64, it / 8 % 8), "minecraft:air", "minecraft:oak_planks")
            })
            val city = worldTerraformCity(s, plan)
            val order = requireNotNull(city.construction).copy(workDone = 424, workRequired = 1019,
                payment = CivConstructionPayment(reservedBatch = 424))
            s.cities[0] = city.copy(construction = order.copy(phase = ConstructionPhase.PAUSED, failure = "platform-edge-obstructed"))
            fun at(x: Int, y: Int, z: Int) = s.world.getBlockAt(x, y, z)
            for (z in 0..4) {
                at(1, 65, z).type = if (z <= 1) Material.GRASS_BLOCK else Material.DIRT
                at(1, 66, z).type = when (z) { 0 -> Material.AIR; 1 -> Material.SNOW; else -> Material.GRASS_BLOCK }
                if (z >= 2) at(1, 67, z).type = Material.SNOW
                at(2, 65, z).type = if (z == 1) Material.STONE else Material.DIRT
                at(2, 66, z).type = Material.DIRT_PATH
            }
            val late = plan.copy(blocks = plan.blocks + CivPlanBlock(CivPosition(2, 62, 1), "minecraft:air", "minecraft:stone"))
            val conflict = s.subject.checkPausedEarthwork(late, city.owner, cells, 0)
            repeat(3) { s.scheduler.tick() }
            failureReason(conflict) shouldBe "platform-edge-obstructed"
            at(1, 66, 1).type shouldBe Material.SNOW
            val probe = s.subject.checkPausedEarthwork(plan, city.owner, cells, 0)
            repeat(3) { s.scheduler.tick() }
            completed(probe) shouldBe Unit
            at(1, 66, 1).type shouldBe Material.SNOW
            s.cities[0] = city.copy(construction = order)
            val progress = mutableListOf<CivPlanBlock>()
            fun run() = s.subject.applyTerraform(plan, city.owner, cells, 0, { true }, progress::add)
            val live = run()
            repeat(18) { s.scheduler.tick() }
            completed(live) shouldBe Unit
            progress shouldBe cells
            progress.clear()
            val replay = run()
            repeat(12) { s.scheduler.tick() }
            completed(replay) shouldBe Unit
            progress shouldBe cells
            for (z in 0..4) {
                at(1, 65, z).type shouldBe Material.GRASS_BLOCK
                at(1, 66, z).type shouldBe Material.AIR
                at(1, 67, z).type shouldBe Material.AIR
                at(2, 65, z).type shouldBe if (z == 1) Material.STONE else Material.DIRT
                at(2, 66, z).type shouldBe Material.DIRT_PATH
            }
            s.cities.single().construction shouldBe order
        }
    }

    test("a cap returning after its paid cut is cleared before the next block without a second progress event") {
        worldScenario(collisionWorld = true) { s ->
            val top = CivPlanBlock(CivPosition(1, 67, 0), "minecraft:short_grass", "minecraft:air")
            val cut = CivPlanBlock(CivPosition(1, 66, 0), "minecraft:dirt", "minecraft:air")
            val steps = listOf(top, cut)
            val original = worldTerraformPlan(s, steps)
            val marked = setOf(top.position, cut.position)
            val plan = original.copy(terrain = original.terrain!!.copy(platformEdgeCells = marked))
            val city = worldTerraformCity(s, plan)
            val block = s.world.getBlockAt(1, 66, 0)
            val cover = s.world.getBlockAt(1, 67, 0)
            val placed = mutableListOf<CivPlanBlock>()
            block.type = Material.DIRT
            cover.type = Material.SHORT_GRASS
            val run = s.subject.applyTerraform(plan, city.owner, steps, 0, { true }, placed::add)
            s.scheduler.tick()
            placed shouldBe listOf(top)
            cover.type shouldBe Material.AIR
            cover.type = Material.FERN
            s.scheduler.tick()
            cover.type shouldBe Material.AIR
            block.type shouldBe Material.DIRT
            placed shouldBe listOf(top)
            s.scheduler.tick()
            completed(run) shouldBe Unit
            block.type shouldBe Material.AIR
            placed shouldBe steps

            // A restart can select the next paid slice without visiting its predecessor.
            placed.clear()
            block.type = Material.DIRT
            cover.type = Material.SHORT_GRASS
            val resumed = s.subject.applyTerraform(plan, city.owner, listOf(cut), 1, { true }, placed::add)
            s.scheduler.tick()
            cover.type shouldBe Material.AIR
            placed shouldBe emptyList()
            s.scheduler.tick()
            completed(resumed) shouldBe Unit
            placed shouldBe listOf(cut)

            for (material in listOf(Material.GRAVEL, Material.DANDELION, Material.OAK_PLANKS, Material.SHORT_GRASS)) {
                val signed = if (material == Material.SHORT_GRASS) setOf(cut.position) else marked
                val guarded = plan.copy(terrain = original.terrain!!.copy(platformEdgeCells = signed))
                block.type = Material.DIRT
                cover.type = material
                val denied = s.subject.applyTerraform(guarded, city.owner, listOf(cut), 1, { true }, placed::add)
                s.scheduler.tick()
                failureReason(denied) shouldBe "platform-edge-obstructed"
                block.type shouldBe Material.DIRT
                cover.type shouldBe material
                placed shouldBe listOf(cut)
            }
        }
    }

    test("single natural cover can change while a paid slope waits but its support remains mandatory") {
        worldScenario(collisionWorld = true) { s ->
            val fill = CivPlanBlock(CivPosition(1, 62, 0), "minecraft:short_grass", "minecraft:dirt")
            val original = worldTerraformPlan(s, listOf(fill))
            val plan = original.copy(terrain = original.terrain!!.copy(platformEdgeCells = setOf(fill.position)))
            val city = worldTerraformCity(s, plan)
            val ground = s.world.getBlockAt(1, 61, 0)
            val target = s.world.getBlockAt(1, 62, 0)
            val placed = mutableListOf<CivPlanBlock>()
            fun apply() = s.subject.applyTerraform(plan, city.owner, listOf(fill), 0, { true }, placed::add)
                .also { s.scheduler.tick() }

            target.type = Material.AIR
            ground.type = Material.AIR
            failureReason(apply()) shouldBe "platform-edge-support"
            ground.type = Material.DIRT
            target.type = Material.DANDELION
            failureReason(apply()) shouldBe "world-changed"
            target.type shouldBe Material.DANDELION
            target.type = Material.AIR
            completed(apply()) shouldBe Unit
            target.type shouldBe Material.DIRT
            placed shouldBe listOf(fill)
            target.type = Material.GRASS_BLOCK
            completed(apply()) shouldBe Unit
            target.type shouldBe Material.GRASS_BLOCK
            placed shouldBe listOf(fill, fill) // progress is acknowledged even on a replay
        }
    }

    test("a regrown paid fill can precede a still untouched cap but cannot hide a replaced cap") {
        worldScenario(collisionWorld = true) { s ->
            val fill = CivPlanBlock(CivPosition(1, 64, 0), "minecraft:air", "minecraft:dirt")
            val cap = CivPlanBlock(CivPosition(1, 65, 0), "minecraft:air", "minecraft:grass_block[snowy=false]")
            val cells = listOf(fill, cap)
            val original = worldTerraformPlan(s, cells)
            val plan = original.copy(terrain = original.terrain!!.copy(platformEdgeCells = setOf(fill.position, cap.position)))
            val city = worldTerraformCity(s, plan)
            s.cities[0] = city.copy(construction = city.construction!!.copy(phase = ConstructionPhase.PAUSED,
                failure = "world-changed"))
            val base = s.world.getBlockAt(1, 64, 0)
            val top = s.world.getBlockAt(1, 65, 0)
            base.type = Material.GRASS_BLOCK
            fun check() = s.subject.checkPausedEarthwork(plan, city.owner, cells, 0).also { s.scheduler.tick() }

            completed(check()) shouldBe Unit
            base.type shouldBe Material.GRASS_BLOCK
            top.type shouldBe Material.AIR
            base.type = Material.DIRT
            top.type = Material.DIRT // shade can turn an already laid grass cap back to ordinary dirt
            completed(check()) shouldBe Unit
            top.type shouldBe Material.DIRT
            base.type = Material.GRASS_BLOCK
            top.type = Material.BRICKS
            failureReason(check()) shouldBe "world-changed"
            top.type shouldBe Material.BRICKS
        }
    }

    test("a terrain batch changes one block per tick and replay counts already applied cells without repeating them") {
        worldScenario { s ->
            val cells = listOf(
                CivPlanBlock(CivPosition(0, 64, 0), "minecraft:air", "minecraft:dirt"),
                CivPlanBlock(CivPosition(1, 64, 0), "minecraft:air", "minecraft:stone"),
            )
            val plan = worldTerraformPlan(s, cells, worldBuilding(worldBox(0, 1)))
            val city = worldTerraformCity(s, plan)
            val placed = mutableListOf<CivPlanBlock>()
            val apply = s.subject.applyTerraform(plan, city.owner, cells, 0, { true }, placed::add)
            s.scheduler.tick()
            placed shouldBe cells.take(1)
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.DIRT
            s.world.getBlockAt(1, 64, 0).type shouldBe Material.AIR
            apply.isDone shouldBe false
            s.scheduler.tick()
            completed(apply) shouldBe Unit
            placed shouldBe cells

            val replayed = mutableListOf<CivPlanBlock>()
            val replay = s.subject.applyTerraform(plan, city.owner, cells, 0, { true }, replayed::add)
            s.scheduler.tick()
            completed(replay) shouldBe Unit
            replayed shouldBe cells
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.DIRT
            s.world.getBlockAt(1, 64, 0).type shouldBe Material.STONE
        }
    }

    test("one successful native terrain write emits one optional chunk hint and unchanged replay emits none") {
        worldScenario { s ->
            val changed = mutableListOf<CivPosition>()
            s.subject.onTerrainChanged = { worldId, positions -> worldId shouldBe s.world.uid; changed += positions }
            val observations = mockk<ArcSceneObservationService>(relaxed = true)
            s.paper.server.servicesManager.register(ArcSceneObservationService::class.java, observations,
                s.paper.createSimplePlugin("ArcCore"), ServicePriority.Normal)
            val cell = CivPlanBlock(CivPosition(0, 64, 0), "minecraft:air", "minecraft:dirt")
            val plan = worldTerraformPlan(s, listOf(cell))
            val city = worldTerraformCity(s, plan)
            val applied = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, {})
            s.scheduler.tick()
            completed(applied) shouldBe Unit
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.DIRT
            verify(exactly = 1) { observations.chunkChanged(s.world.uid, 0, 0) }
            val replay = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, {})
            s.scheduler.tick()
            completed(replay) shouldBe Unit
            verify(exactly = 1) { observations.chunkChanged(s.world.uid, 0, 0) }
            s.subject.constructionChunkChanged(s.world.uid,
                ArcSchematicBlock(ArcSchematicPoint(-1, 64, 32), "minecraft:air", true, false))
            verify(exactly = 1) { observations.chunkChanged(s.world.uid, -1, 2) }
            changed shouldBe listOf(cell.position, CivPosition(-1, 64, 32))
        }
    }

    test("terrain restart accepts a completed prefix and applies its pending cell over natural drift") {
        worldScenario { s ->
            val cells = listOf(
                CivPlanBlock(CivPosition(0, 64, 0), "minecraft:air", "minecraft:dirt"),
                CivPlanBlock(CivPosition(1, 64, 0), "minecraft:air", "minecraft:stone"),
            )
            val plan = worldTerraformPlan(s, cells, worldBuilding(worldBox(0, 1)))
            val city = worldTerraformCity(s, plan)
            s.world.getBlockAt(0, 64, 0).type = Material.DIRT
            s.world.getBlockAt(1, 64, 0).type = Material.COARSE_DIRT
            val placed = mutableListOf<CivPlanBlock>()
            val apply = s.subject.applyTerraform(plan, city.owner, cells, 0, { true }, placed::add)
            s.scheduler.tick(2)
            completed(apply) shouldBe Unit
            placed shouldBe cells
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.DIRT
            s.world.getBlockAt(1, 64, 0).type shouldBe Material.STONE
        }
    }

    test("terrain work waits for worker authorization and cancellation fences the unfinished suffix") {
        worldScenario { s ->
            val cells = (0..1).map { CivPlanBlock(CivPosition(it, 64, 0), "minecraft:air", "minecraft:dirt") }
            val plan = worldTerraformPlan(s, cells, worldBuilding(worldBox(0, 1)))
            val city = worldTerraformCity(s, plan)
            var ready = false
            val placed = mutableListOf<CivPlanBlock>()
            val apply = s.subject.applyTerraform(plan, city.owner, cells, 0, { ready }, placed::add)
            s.scheduler.tick(2)
            placed shouldBe emptyList()
            apply.isDone shouldBe false
            ready = true
            s.scheduler.tick()
            placed shouldBe cells.take(1)
            apply.cancel(false) shouldBe true
            s.scheduler.tick(2)
            placed shouldBe cells.take(1)
            s.world.getBlockAt(1, 64, 0).type shouldBe Material.AIR
        }
    }

    for (material in listOf(Material.CHEST, Material.WATER, Material.BEDROCK, Material.OAK_PLANKS)) {
        val protected = material == Material.CHEST || material == Material.BEDROCK
        test(if (protected) "terrain writes preserve protected $material even when its before image matches"
            else "accepted terrain writes clear captured $material") {
            worldScenario { s ->
                val block = s.world.getBlockAt(0, 64, 0).also { it.type = material }
                val cell = CivPlanBlock(CivPosition(0, 64, 0), block.blockData.asString, "minecraft:air")
                val plan = worldTerraformPlan(s, listOf(cell))
                val city = worldTerraformCity(s, plan)
                val apply = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, {})
                s.scheduler.tick()
                if (protected) {
                    failureReason(apply) shouldBe "protected-terrain"
                    block.type shouldBe material
                } else {
                    completed(apply) shouldBe Unit
                    block.type shouldBe Material.AIR
                }
            }
        }
    }

    test("terrain writes preserve a filled container and recheck Lands immediately before changing a block") {
        worldScenario { s ->
            val block = s.world.getBlockAt(0, 64, 0).also { it.type = Material.CHEST }
            (block.state as Chest).blockInventory.setItem(0, ItemStack(Material.DIAMOND, 2))
            val cell = CivPlanBlock(CivPosition(0, 64, 0), block.blockData.asString, "minecraft:air")
            val plan = worldTerraformPlan(s, listOf(cell))
            val city = worldTerraformCity(s, plan)
            val filled = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, {})
            s.scheduler.tick()
            failureReason(filled) shouldBe "container-not-empty"
            (block.state as Chest).blockInventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 2)

            block.type = Material.AIR
            val dry = cell.copy(before = "minecraft:air", after = "minecraft:dirt")
            val protectedPlan = plan.copy(terrain = plan.terrain!!.copy(blocks = listOf(dry), cutCount = 0, fillCount = 1))
            val lands = s.paper.createSimplePlugin("Lands")
            val denied = s.subject.applyTerraform(protectedPlan, city.owner, listOf(dry), 0, {
                s.paper.server.pluginManager.disablePlugin(lands); true
            }, {})
            s.scheduler.tick()
            failureReason(denied) shouldBe "lands-denied"
            block.type shouldBe Material.AIR
        }
    }

    test("a terrain batch cannot escape the city or cover a foreign control outside its footprint") {
        worldScenario { s ->
            val outside = CivPlanBlock(CivPosition(3, 64, 0), "minecraft:air", "minecraft:dirt")
            val plan = worldTerraformPlan(s, listOf(outside))
            val city = worldTerraformCity(s, plan).copy(radius = 1)
            s.cities.clear(); s.cities += city
            val escaped = s.subject.applyTerraform(plan, city.owner, listOf(outside), 0, { true }, {})
            s.scheduler.tick()
            failureReason(escaped) shouldBe "outside-city"
            s.world.getBlockAt(3, 64, 0).type shouldBe Material.AIR

            val control = CivPosition(2, 64, 0)
            val neighbour = worldBuilding(worldBox(10, 10)).copy(type = BuildingType.HOUSE,
                phase = BuildingPhase.ACTIVE, control = control)
            s.cities.clear(); s.cities += city.copy(radius = 100, buildings = city.buildings + neighbour)
            val guarded = outside.copy(position = control)
            val controlPlan = plan.copy(terrain = plan.terrain!!.copy(blocks = listOf(guarded)))
            val covered = s.subject.applyTerraform(controlPlan, city.owner, listOf(guarded), 0, { true }, {})
            s.scheduler.tick()
            failureReason(covered) shouldBe "building-overlap"
            s.world.getBlockAt(control.x, control.y, control.z).type shouldBe Material.AIR
        }
    }

    test("native autonomous capture and apply cannot rewrite another existing entrance column") {
        worldScenario { s ->
            val point = CivPosition(2, 64, 0)
            val cell = CivPlanBlock(point, "minecraft:air", "minecraft:dirt")
            val plan = worldTerraformPlan(s, listOf(cell))
            val city = worldTerraformCity(s, plan)
            val older = worldBuilding(worldBox(10, 10)).copy(type = BuildingType.HOUSE,
                phase = BuildingPhase.ACTIVE, entrance = point)
            s.cities.clear(); s.cities += city.copy(buildings = city.buildings + older)
            val apply = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, {})
            s.scheduler.tick()
            failureReason(apply) shouldBe "building-overlap"
            val capture = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, plan.building,
                listOf(worldCell(0, 64, "minecraft:stone")), plan.terrain, city.buildings.single())
            s.scheduler.tick()
            failureReason(capture) shouldBe "building-overlap"
            s.world.getBlockAt(point.x, point.y, point.z).type shouldBe Material.AIR
        }
    }

    test("native terrain capture marks a nonpreserved retained road column unsafe") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            val older = worldBuilding(worldBox(10, 10)).copy(type = BuildingType.HOUSE,
                phase = BuildingPhase.ACTIVE, entrance = CivPosition(5, 64, 0))
            val city = worldCity(s.world.uid, older).copy(autonomy = CivAutonomy())
            s.cities += city
            s.world.getBlockAt(0, 65, 0).type = Material.DIRT
            val access = CivAutonomousAccess(mapOf(older.id to (0..5).map { CivPosition(it, 64, 0) }))
            val draft = CivTerraformDraft(building, listOf(
                CivTerraformColumn(-1, 0, 63, 63, 63, preserve = true),
                CivTerraformColumn(0, 0, 64, 63, 65)), listOf(building.entrance), 64, access)
            val captured = s.subject.captureTerraform(city, draft, java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            failureReason(captured) shouldBe "autonomy-terrain"
            s.world.getBlockAt(0, 65, 0).type shouldBe Material.DIRT
        }
    }

    test("route standing cells use future fill and the source support remains unchanged") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(2, 2)).copy(entrance = CivPosition(1, 65, 0))
            s.world.getBlockAt(0, 63, 0).type = Material.STONE
            val cell = CivPlanBlock(CivPosition(1, 64, 0), "minecraft:air", "minecraft:dirt")
            val route = listOf(CivPosition(0, 64, 0), building.entrance)
            val proposed = worldTerraformPlan(s, listOf(cell), building).let {
                it.copy(terrain = it.terrain!!.copy(route = route))
            }
            val city = worldTerraformCity(s, proposed).copy(buildings = emptyList(), construction = null)
            s.cities.clear(); s.cities += city
            val capture = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                listOf(worldCell(2, 64, "minecraft:stone")), proposed.terrain)
            s.scheduler.tick()
            completed(capture).terrain!!.route shouldBe route
            s.world.getBlockAt(1, 64, 0).type shouldBe Material.AIR

            // Safe natural ground may change between planning stages. The proposed fill still
            // proves the route; analysis must neither cancel the site nor rewrite this block.
            s.world.getBlockAt(1, 64, 0).type = Material.COARSE_DIRT
            val refreshedRoute = s.subject.autonomousRoute(city, building, route.first(),
                java.util.concurrent.Executor(Runnable::run), proposed.terrain)
            repeat(100) { if (!refreshedRoute.isDone) s.scheduler.tick() }
            completed(refreshedRoute) shouldBe Unit
            s.world.getBlockAt(1, 64, 0).type shouldBe Material.COARSE_DIRT

            val changedSource = CivPlanBlock(CivPosition(0, 63, 0), "minecraft:stone", "minecraft:dirt")
            val unsafe = proposed.terrain!!.copy(bounds = CivBox(CivPosition(0, 63, 0), CivPosition(1, 65, 0)),
                blocks = listOf(changedSource, cell), fillCount = 2)
            val rejected = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                listOf(worldCell(2, 64, "minecraft:stone")), unsafe)
            s.scheduler.tick()
            failureReason(rejected) shouldBe "autonomy-no-path"
            s.world.getBlockAt(0, 63, 0).type shouldBe Material.STONE
        }
    }

    test("terrain capture refuses a route jump and a mismatched ledger batch before any mutation") {
        worldScenario { s ->
            val cell = CivPlanBlock(CivPosition(0, 64, 0), "minecraft:air", "minecraft:dirt")
            val plan = worldTerraformPlan(s, listOf(cell))
            val city = worldTerraformCity(s, plan)
            val jumped = plan.terrain!!.copy(route = listOf(CivPosition(-3, 64, 0), plan.building.entrance))
            val capture = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, plan.building,
                worldCells(plan.building), jumped, city.buildings.single())
            failureReason(capture) shouldBe "autonomy-no-path"
            val foreign = cell.copy(position = CivPosition(1, 64, 0))
            val applied = s.subject.applyTerraform(plan, city.owner, listOf(foreign), 0, { true }, {})
            s.scheduler.tick()
            failureReason(applied) shouldBe "invalid-plan"
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
            s.world.getBlockAt(1, 64, 0).type shouldBe Material.AIR
        }
    }

    test("height field spans the shared tick budget and leaves unavailable chunks unloaded") {
        worldScenario { s ->
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), radius = 32, autonomy = CivAutonomy())
            s.cities += city
            s.world.isChunkLoaded(2, 0) shouldBe false
            val field = s.subject.autonomousHeightField(city, building)
            s.scheduler.tick()
            field.isDone shouldBe false
            s.scheduler.tick(3)
            completed(field).columns.size shouldBe 65 * 65
            completed(field).columns.keys.toList() shouldBe (-32..32).flatMap { dz ->
                (-32..32).map { dx -> civsTerrainKey(city.center.x + dx, city.center.z + dz) }
            }
            completed(field).at(32, 0)!!.loaded shouldBe false
            s.world.isChunkLoaded(2, 0) shouldBe false
        }
    }

    test("a wired future-land survey waits for its complete temporary footprint before sampling unloaded columns") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), radius = 32, autonomy = CivAutonomy())
            s.cities += city
            var ready = false
            val demands = mutableListOf<CivsChunkDemand>()
            s.subject.scanChunks = { owner, world, keys ->
                owner shouldBe city.owner
                world shouldBe city.worldId
                CivsChunkDemand(owner, world, keys, 0) { ready }.also(demands::add)
            }
            val field = s.subject.autonomousHeightField(city, building)
            s.scheduler.tick(5)
            field.isDone shouldBe false
            demands.size shouldBe 1
            demands.single().keys shouldBe CivsChunkArea.of(city).keys()
            demands.single().closed shouldBe false
            // Only the existing loading owner makes terrain available. The scan neither loads
            // chunks itself nor turns the unavailable future land into a cached no-site result.
            demands.single().keys.forEach { s.world.loadChunk(it.x, it.z) }
            ready = true
            repeat(100) { if (!field.isDone) s.scheduler.tick() }
            val result = completed(field)
            result.columns.size shouldBe 65 * 65
            result.columns.values.all { it.loaded } shouldBe true
            result.at(32, 0)!!.natural shouldBe true
            demands.single().closed shouldBe true
        }
    }

    test("scan demand remains held through detached planning and the owning final context check") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 100, 0), CivPosition(1, 105, 0)))
                .copy(anchor = CivPosition(0, 104, 0), entrance = CivPosition(-1, 105, 0))
            val demands = mutableListOf<CivsChunkDemand>()
            s.subject.scanChunks = { owner, world, keys ->
                CivsChunkDemand(owner, world, keys, 0) { true }.also(demands::add)
            }
            val work = mutableListOf<Runnable>()
            val captured = s.subject.captureManualFoundation(UUID.randomUUID(), UUID.randomUUID(), s.world.uid,
                building, worldSchematicCells(building), java.util.concurrent.Executor(work::add))
            s.scheduler.tick()
            work.size shouldBe 1
            captured.isDone shouldBe false
            demands.single().closed shouldBe false
            CompletableFuture.runAsync { work.single().run() }.join()
            captured.isDone shouldBe false
            demands.single().closed shouldBe false
            s.scheduler.tick()
            requireNotNull(completed(captured)).fillCount shouldBe 3 * (104 - 63)
            demands.single().closed shouldBe true
            s.world.getBlockAt(0, 100, 0).type shouldBe Material.AIR
        }
    }

    for (stop in listOf("cancel", "close"))
    test("$stop releases a scan demand while late detached completion cannot resume native work") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 100, 0), CivPosition(1, 105, 0)))
                .copy(anchor = CivPosition(0, 104, 0), entrance = CivPosition(-1, 105, 0))
            val demands = mutableListOf<CivsChunkDemand>()
            s.subject.scanChunks = { owner, world, keys ->
                CivsChunkDemand(owner, world, keys, 0) { true }.also(demands::add)
            }
            val work = mutableListOf<Runnable>()
            val captured = s.subject.captureManualFoundation(UUID.randomUUID(), UUID.randomUUID(), s.world.uid,
                building, worldSchematicCells(building), java.util.concurrent.Executor(work::add))
            s.scheduler.tick()
            work.size shouldBe 1
            if (stop == "cancel") CompletableFuture.runAsync { captured.cancel(false) }.join()
            else s.subject.close()
            captured.isCancelled shouldBe true
            demands.single().closed shouldBe true
            CompletableFuture.runAsync { work.single().run() }.join()
            s.scheduler.tick(3)
            captured.isCancelled shouldBe true
            demands.size shouldBe 1
            s.world.getBlockAt(0, 100, 0).type shouldBe Material.AIR
        }
    }

    test("height field resolves soil below bounded canopy and bare logs without changing either") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), radius = 1, autonomy = CivAutonomy())
            s.cities += city
            s.world.getBlockAt(0, 64, 0).type = Material.OAK_LOG
            s.world.getBlockAt(0, 65, 0).type = Material.OAK_LOG
            s.world.getBlockAt(0, 66, 0).blockData = Bukkit.createBlockData("minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]")
            s.world.getBlockAt(1, 64, 0).type = Material.OAK_LOG
            val field = s.subject.autonomousHeightField(city, building)
            s.scheduler.tick()
            val surface = completed(field)
            surface.at(0, 0)!!.groundY shouldBe 63
            surface.at(0, 0)!!.topY shouldBe 66
            surface.at(0, 0)!!.natural shouldBe true
            surface.at(1, 0)!!.natural shouldBe true
            surface.at(1, 0)!!.groundY shouldBe 63
            s.world.getBlockAt(0, 66, 0).type shouldBe Material.OAK_LEAVES
        }
    }

    test("admin manual founding accepts crafted terrain and keeps that policy when its autonomous site starts construction") {
        worldScenario(collisionWorld = true) { s ->
            val marker = CivPosition(0, 65, 0)
            val building = worldBuilding(CivBox(CivPosition(0, 64, 0), CivPosition(0, 70, 0)))
                .copy(control = marker)
            val cells = worldSchematicCells(building).map { if (it.position.y == marker.y)
                worldCell(0, marker.y, "minecraft:structure_void") else it }
            s.world.getBlockAt(0, 65, 0).type = Material.OAK_PLANKS
            s.world.getBlockAt(0, 67, 0).type = Material.STONE_BRICKS
            val cityId = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val foundation = s.subject.captureManualFoundation(cityId, owner, s.world.uid, building, cells,
                java.util.concurrent.Executor(Runnable::run), autonomous = true, adminPlacement = true)
            s.scheduler.tick()
            completed(foundation)!!.blocks.first { it.position == CivPosition(0, 67, 0) } shouldBe
                CivPlanBlock(CivPosition(0, 67, 0), "minecraft:stone_bricks", "minecraft:air")
            val first = s.subject.captureSite(cityId, owner, s.world.uid, building, cells, null, adminPlacement = true)
            s.scheduler.tick()
            val confirmed = completed(first)
            confirmed.adminPlacement shouldBe true
            confirmed.building.anchor shouldBe building.anchor
            confirmed.blocks.first { it.position.y == 67 }.before shouldBe "minecraft:stone_bricks"
            s.world.getBlockAt(0, 67, 0).type shouldBe Material.STONE_BRICKS
            s.world.getBlockAt(0, 65, 0).type = Material.BARREL
            val site = building.copy(phase = BuildingPhase.SITE)
            val city = worldCity(s.world.uid, site).copy(id = cityId, owner = owner, autonomy = CivAutonomy())
            s.cities += city
            val fresh = s.subject.capture(cityId, owner, s.world.uid, building, cells, site, adminPlacement = confirmed.adminPlacement)
            s.scheduler.tick()
            val plan = completed(fresh)
            plan.adminPlacement shouldBe true
            plan.blocks.first { it.position.y == 67 }.before shouldBe "minecraft:stone_bricks"
            s.cities[0] = city.copy(buildings = listOf(building))
            val unchanged = s.subject.revalidate(plan, owner)
            s.scheduler.tick()
            completed(unchanged) shouldBe Unit
            s.cities[0] = city
            val automatic = s.subject.capture(cityId, owner, s.world.uid, building, cells, site)
            s.scheduler.tick()
            completed(automatic).blocks.first { it.position.y == 67 }.before shouldBe "minecraft:stone_bricks"
        }
    }

    test("admin manual founding preserves a filled foreign control barrel while an accepted city keeps its contents") {
        worldScenario(collisionWorld = true) { s ->
            val marker = CivPosition(0, 64, 0)
            val building = worldBuilding(CivBox(marker, marker.copy(y = 65))).copy(control = marker)
            s.world.getBlockAt(0, 64, 0).type = Material.BARREL
            val inventory = (s.world.getBlockAt(0, 64, 0).state as Barrel).inventory
            inventory.setItem(0, ItemStack(Material.DIAMOND, 3))
            val cells = listOf(worldCell(0, 64, "minecraft:structure_void"), worldCell(0, 65, "minecraft:air"))
            val cityId = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val foreign = s.subject.captureSite(cityId, owner, s.world.uid, building, cells, null, adminPlacement = true)
            s.scheduler.tick()
            failureReason(foreign) shouldBe "container-not-empty"
            val site = building.copy(phase = BuildingPhase.SITE)
            s.cities += worldCity(s.world.uid, site).copy(id = cityId, owner = owner, autonomy = CivAutonomy())
            val accepted = s.subject.capture(cityId, owner, s.world.uid, building, cells, site, adminPlacement = true)
            s.scheduler.tick()
            completed(accepted).adminPlacement shouldBe true
            inventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
        }
    }

    test("admin manual founding accepts an unsupported water column without mutating its terrain") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 100, 0), CivPosition(0, 105, 0)))
                .copy(anchor = CivPosition(0, 104, 0), entrance = CivPosition(-1, 105, 0))
            s.world.getBlockAt(0, 70, 0).type = Material.WATER
            val cityId = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val cells = worldSchematicCells(building)
            val foundation = s.subject.captureManualFoundation(cityId, owner, s.world.uid, building, cells,
                java.util.concurrent.Executor(Runnable::run), autonomous = true, adminPlacement = true)
            s.scheduler.tick()
            completed(foundation) shouldBe null
            val capture = s.subject.captureSite(cityId, owner, s.world.uid, building, cells, null, adminPlacement = true)
            s.scheduler.tick()
            completed(capture).building.anchor shouldBe building.anchor
            s.world.getBlockAt(0, 70, 0).type shouldBe Material.WATER
            s.world.getBlockAt(0, 100, 0).type shouldBe Material.AIR
        }
    }

    test("admin manual founding still journals and actually fills a simple unsupported footprint with dirt") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 66, 0), CivPosition(0, 70, 0)))
                .copy(anchor = CivPosition(0, 68, 0), entrance = CivPosition(-1, 69, 0))
            val cityId = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val cells = worldSchematicCells(building)
            val foundation = s.subject.captureManualFoundation(cityId, owner, s.world.uid, building, cells,
                java.util.concurrent.Executor(Runnable::run), autonomous = true, adminPlacement = true)
            s.scheduler.tick()
            val terrain = requireNotNull(completed(foundation))
            terrain.fillCount shouldBe 10
            terrain.blocks.all { it.before == "minecraft:air" && it.after == "minecraft:dirt" } shouldBe true
            val capture = s.subject.captureSite(cityId, owner, s.world.uid, building, cells, null, terrain, adminPlacement = true)
            s.scheduler.tick()
            val plan = completed(capture)
            val city = worldTerraformCity(s, plan)
            s.cities[0] = city.copy(construction = city.construction!!.copy(automaticPreparationBatches = 1))
            val apply = s.subject.applyTerraform(plan, city.owner, terrain.blocks, 0, { true }, {})
            repeat(20) { if (!apply.isDone) s.scheduler.tick() }
            completed(apply) shouldBe Unit
            for (x in -1..0) for (y in 64..68) s.world.getBlockAt(x, y, 0).type shouldBe Material.DIRT
            s.world.getBlockAt(0, 63, 0).type shouldBe Material.STONE
        }
    }

    for (obstacle in listOf(Material.BEDROCK, Material.CHEST))
    test("admin manual founding retains native protection for $obstacle") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            s.world.getBlockAt(0, 64, 0).type = obstacle
            if (obstacle == Material.CHEST)
                (s.world.getBlockAt(0, 64, 0).state as Chest).inventory.setItem(0, ItemStack(Material.DIAMOND, 3))
            val capture = s.subject.captureSite(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building,
                worldCells(building), null, adminPlacement = true)
            s.scheduler.tick()
            failureReason(capture) shouldBe "protected-terrain"
            s.world.getBlockAt(0, 64, 0).type shouldBe obstacle
            if (obstacle == Material.CHEST)
                (s.world.getBlockAt(0, 64, 0).state as Chest).inventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
        }
    }

    test("an administrator's manual site keeps its optional earthworks policy after the village is registered") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0)).copy(entrance = CivPosition(-1, 65, 0))
            val site = building.copy(phase = BuildingPhase.SITE)
            val city = worldCity(s.world.uid, site).copy(autonomy = CivAutonomy())
            s.cities += city
            s.world.getBlockAt(0, 61, 0).type = Material.STONE
            for (y in 62..63) s.world.getBlockAt(0, y, 0).type = Material.WATER
            val cells = worldSchematicCells(building)
            val executor = java.util.concurrent.Executor(Runnable::run)
            val manual = s.subject.captureManualFoundation(city.id, city.owner, city.worldId, building, cells,
                executor, previous = site, adminPlacement = true)
            s.scheduler.tick()
            completed(manual) shouldBe null
            val fresh = s.subject.capture(city.id, city.owner, city.worldId, building, cells, site, adminPlacement = true)
            s.scheduler.tick()
            completed(fresh).adminPlacement shouldBe true
            val automatic = s.subject.captureManualFoundation(city.id, city.owner, city.worldId, building, cells,
                executor, previous = site)
            s.scheduler.tick()
            requireNotNull(completed(automatic)).blocks.any { it.position == CivPosition(0, 62, 0) } shouldBe true
        }
    }

    test("a village hall journals submerged basement gaps down to rock and can resume the same fill") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 63, 0), CivPosition(1, 69, 0)))
                .copy(anchor = CivPosition(0, 67, 0), entrance = CivPosition(-1, 68, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            val cells = worldSchematicCells(building)
            // Water at the basement floor, lava one block above it, intact turf on top.
            for (x in -1..1) for (y in 64..67) s.world.getBlockAt(x, y, 0).type = Material.DIRT
            s.world.getBlockAt(0, 61, 0).type = Material.STONE
            s.world.getBlockAt(0, 62, 0).type = Material.WATER
            s.world.getBlockAt(0, 63, 0).type = Material.LAVA
            s.world.getBlockAt(1, 61, 0).type = Material.STONE
            s.world.getBlockAt(1, 62, 0).type = Material.AIR
            s.world.getBlockAt(1, 63, 0).type = Material.WATER
            s.world.getBlockAt(2, 63, 0).type = Material.WATER
            val foundation = s.subject.captureManualFoundation(city.id, city.owner, city.worldId, building, cells,
                java.util.concurrent.Executor(Runnable::run), autonomous = true)
            s.scheduler.tick()
            val terrain = requireNotNull(completed(foundation))
            terrain.blocks.map { it.position } shouldBe listOf(CivPosition(0, 62, 0), CivPosition(0, 63, 0),
                CivPosition(1, 62, 0), CivPosition(1, 63, 0))
            terrain.blocks.all { it.after == "minecraft:dirt" } shouldBe true
            val proposal = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building, cells, terrain)
            s.scheduler.tick()
            val plan = completed(proposal)
            plan.terrain shouldBe terrain
            plan.blocks.first { it.position == CivPosition(0, 63, 0) }.before shouldBe "minecraft:dirt"
            s.world.getBlockAt(0, 63, 0).type shouldBe Material.LAVA
            s.cities.clear()
            val published = worldTerraformCity(s, plan)
            s.cities[0] = published.copy(construction = published.construction!!.copy(automaticPreparationBatches = 1))
            val base = s.world.getBlockAt(0, 62, 0)
            base.type = Material.OAK_PLANKS
            val stale = s.subject.applyTerraform(plan, published.owner, terrain.blocks, 0, { true }, {})
            repeat(10) { if (!stale.isDone) s.scheduler.tick() }
            failureReason(stale) shouldBe "world-changed"
            base.type shouldBe Material.OAK_PLANKS
            // The first cell reached the world before the progress checkpoint.
            s.world.getBlockAt(0, 62, 0).type = Material.DIRT
            val apply = s.subject.applyTerraform(plan, published.owner, terrain.blocks, 0, { true }, {})
            repeat(10) { if (!apply.isDone) s.scheduler.tick() }
            completed(apply) shouldBe Unit
            for (x in 0..1) for (y in 62..63) s.world.getBlockAt(x, y, 0).type shouldBe Material.DIRT
            s.world.getBlockAt(0, 61, 0).type shouldBe Material.STONE
            s.world.getBlockAt(2, 63, 0).type shouldBe Material.WATER
        }
    }

    test("a routed builder hut replaces an ice roof and the water below without lowering the street") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0)).copy(type = BuildingType.BUILDER_HUT)
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            s.world.getBlockAt(0, 60, 0).type = Material.STONE
            for (y in 61..62) s.world.getBlockAt(0, y, 0).type = Material.WATER
            s.world.getBlockAt(0, 63, 0).type = Material.ICE
            val draft = worldTerrainDraft(building, 63)
            val capture = s.subject.captureTerraform(city, draft, java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            val terrain = completed(capture)
            terrain.blocks.map { it.position } shouldBe (61..64).map { CivPosition(0, it, 0) }
            val placement = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                worldSchematicCells(building), terrain)
            s.scheduler.tick()
            completed(placement).terrain shouldBe terrain
            val route = s.subject.autonomousRoute(city, building, draft.route.first(),
                java.util.concurrent.Executor(Runnable::run), terrain)
            repeat(100) { if (!route.isDone) s.scheduler.tick() }
            completed(route) shouldBe Unit
            s.world.getBlockAt(0, 63, 0).type shouldBe Material.ICE
            s.world.getBlockAt(0, 61, 0).type shouldBe Material.WATER

            for (replacement in listOf(Material.LAVA, Material.OAK_PLANKS, Material.AIR)) {
                s.world.getBlockAt(0, 61, 0).type = replacement
                val stale = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                    worldSchematicCells(building), terrain)
                s.scheduler.tick()
                failureReason(stale) shouldBe "world-changed"
            }
        }
    }

    test("founding on a submerged doorstep fills the entrance down to bearing") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0)).copy(entrance = CivPosition(-1, 66, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            s.world.getBlockAt(-1, 62, 0).type = Material.STONE
            for (y in 63..65) s.world.getBlockAt(-1, y, 0).type = Material.WATER
            val cells = worldSchematicCells(building)
            val proposal = s.subject.captureManualFoundation(city.id, city.owner, city.worldId, building, cells,
                java.util.concurrent.Executor(Runnable::run), autonomous = true)
            s.scheduler.tick()
            val terrain = requireNotNull(completed(proposal))
            terrain.blocks.filter { it.position.x == -1 }.map { it.position.y } shouldBe (63..65).toList()
            val site = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building, cells, terrain)
            s.scheduler.tick()
            completed(site).terrain shouldBe terrain
        }
    }

    test("an ordinary street retains its ice floor even over water deeper than the normal capture") {
        worldScenario(collisionWorld = true) { s ->
            val (base, saved) = groundStreet(0, s.world.uid)
            val city = base.copy(buildings = base.buildings.filter { it.id != saved.building.id })
            s.cities += city
            val building = saved.building.copy(phase = BuildingPhase.CONSTRUCTING)
            val draft = CivTerraformDraft(building, listOf(CivTerraformColumn(0, 8, 64, 64, 64)),
                requireNotNull(saved.terrain).route, 64)
            for (y in 40..63) s.world.getBlockAt(0, y, 8).type = Material.WATER
            s.world.getBlockAt(0, 64, 8).type = Material.ICE
            val capture = s.subject.captureTerraform(city, draft, java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            completed(capture).blocks.map { it.position } shouldBe listOf(CivPosition(0, 64, 8))
        }
    }

    test("a finished earthwork slice remembers a regrown edge before its unchanged last cell") {
        worldScenario(collisionWorld = true) { s ->
            val cells = (0..1).map { z ->
                CivPlanBlock(CivPosition(1, 65, z), "minecraft:air", "minecraft:grass_block[snowy=false]")
            }
            val hall = worldBuilding(CivBox(CivPosition(0, 64, 0), CivPosition(0, 64, 1)))
            val original = worldTerraformPlan(s, cells, hall)
            val plan = original.copy(terrain = original.terrain!!.copy(platformEdgeCells = cells.map { it.position }.toSet()))
            val city = worldTerraformCity(s, plan)
            s.cities[0] = city.copy(construction = city.construction!!.copy(phase = ConstructionPhase.PAUSED,
                failure = "world-changed"))
            fun retry() = s.subject.checkPausedEarthwork(plan, city.owner, cells, 0).also { s.scheduler.tick() }
            val left = s.world.getBlockAt(1, 65, 0)
            s.world.getBlockAt(1, 65, 1).type = Material.GRASS_BLOCK
            left.type = Material.GRASS_BLOCK
            failureReason(retry()) shouldBe "world-changed"
            left.type = Material.DIRT
            completed(retry()) shouldBe Unit
            left.type shouldBe Material.DIRT
        }
    }

    test("a gate footing cannot replace a block placed in the air gap over the captured water") {
        worldScenario(collisionWorld = true) { s ->
            val source = Bukkit.createBlockData(Material.WATER).asString
            val cells = listOf(CivPlanBlock(CivPosition(6, 62, 2), source, "minecraft:dirt"),
                CivPlanBlock(CivPosition(6, 63, 2), "minecraft:air", "minecraft:dirt"))
            val (city, plan) = wetGateOrder(s, cells)
            val lower = s.world.getBlockAt(6, 62, 2)
            val upper = s.world.getBlockAt(6, 63, 2)
            for (type in listOf(Material.RAIL, Material.LAVA, Material.OAK_PLANKS, Material.PACKED_ICE, Material.WATER)) {
                lower.type = Material.WATER
                upper.type = Material.AIR
                val apply = s.subject.applyTerraform(plan, city.owner, cells, 0, { true }) {
                    if (it == cells.first()) upper.type = type
                }
                repeat(6) { if (!apply.isDone) s.scheduler.tick() }
                failureReason(apply) shouldBe "world-changed"
                lower.type shouldBe Material.DIRT
                upper.type shouldBe type
            }
            lower.type = Material.WATER
            upper.type = Material.OAK_PLANKS
            s.cities[0] = city.copy(construction = null, buildings = city.buildings.filter { it.id != plan.building.id })
            val capture = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, plan.building,
                worldSchematicCells(plan.building), requireNotNull(plan.terrain))
            s.scheduler.tick()
            failureReason(capture) shouldBe "world-changed"
            upper.type shouldBe Material.OAK_PLANKS
        }
    }

    test("a paid gate fill can resume over frozen source water without rewriting the completed prefix") {
        worldScenario(collisionWorld = true) { s ->
            val base = CivPosition(6, 60, 0)
            val water = Bukkit.createBlockData(Material.WATER).asString
            val cells = listOf(CivPlanBlock(base.copy(y = 59), water, "minecraft:stone"),
                CivPlanBlock(base, water, "minecraft:stone"))
            val (active, plan) = wetGateOrder(s, cells)
            val paused = active.copy(construction = active.construction!!.copy(phase = ConstructionPhase.PAUSED,
                failure = "world-changed"))
            fun check() = s.subject.checkPausedEarthwork(plan, active.owner, cells, 0).also { s.scheduler.tick() }
            val placed = mutableListOf<CivPlanBlock>()
            fun apply() = s.subject.applyTerraform(plan, active.owner, cells, 0, { true }, placed::add)
                .also { repeat(6) { s.scheduler.tick() } }
            val block = s.world.getBlockAt(6, 60, 0)
            val paid = s.world.getBlockAt(6, 59, 0)
            paid.type = Material.STONE
            s.cities[0] = paused
            for (type in listOf(Material.LAVA, Material.AIR, Material.BLUE_ICE, Material.PACKED_ICE, Material.OAK_PLANKS)) {
                block.type = type
                failureReason(check()) shouldBe "world-changed"
                block.type shouldBe type
            }
            block.type = Material.ICE
            s.cities[0] = paused.copy(autonomy = CivAutonomy())
            failureReason(check()) shouldBe "world-changed"
            s.cities[0] = paused
            completed(check()) shouldBe Unit
            block.type shouldBe Material.ICE
            block.type = Material.WATER
            completed(check()) shouldBe Unit
            block.type = Material.ICE
            s.cities[0] = active
            completed(apply()) shouldBe Unit
            // The cursor acknowledges both cells, including the already applied prefix.
            placed shouldBe cells
            placed.clear()
            completed(apply()) shouldBe Unit
            placed shouldBe cells
            paid.type shouldBe Material.STONE
            block.type shouldBe Material.STONE
        }
    }

    test("a street cut above a flooded cavity backfills only the signed three-wide approach") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(4, 4)).copy(type = BuildingType.BUILDER_HUT, entrance = CivPosition(3, 65, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            val executor = java.util.concurrent.Executor(Runnable::run)
            val route = listOf(CivPosition(0, 64, 0), CivPosition(1, 65, 0), CivPosition(2, 65, 0), building.entrance)
            for (z in -1..2) {
                s.world.getBlockAt(2, 62, z).type = Material.STONE
                for (y in 63..64) s.world.getBlockAt(2, y, z).type = if (z == -1) Material.LAVA else Material.WATER
                for (y in 65..66) s.world.getBlockAt(2, y, z).type = Material.DIRT
            }
            val draft = CivTerraformDraft(building, listOf(
                CivTerraformColumn(0, 0, 63, 63, 63, preserve = true),
                CivTerraformColumn(1, 0, 64, 64, 63), CivTerraformColumn(3, 0, 64, 64, 63)
            ) + (-1..1).map { z -> CivTerraformColumn(2, z, 64, 64, 66) }, route, 64)
            val capture = s.subject.captureTerraform(city, draft, executor)
            s.scheduler.tick()
            val terrain = completed(capture)
            for (z in -1..1) terrain.blocks.filter { it.position.x == 2 && it.position.z == z &&
                it.after != "minecraft:air" }.map { it.position.y } shouldBe listOf(63, 64)
            val site = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                worldSchematicCells(building), terrain)
            s.scheduler.tick()
            completed(site).terrain shouldBe terrain
            val approach = s.subject.autonomousRoute(city, building, route.first(), executor, terrain)
            repeat(100) { if (!approach.isDone) s.scheduler.tick() }
            completed(approach) shouldBe Unit
            val outside = s.subject.captureTerraform(city,
                draft.copy(columns = draft.columns + CivTerraformColumn(2, 2, 64, 64, 66)), executor)
            s.scheduler.tick()
            failureReason(outside) shouldBe "autonomy-terrain"
            s.world.getBlockAt(2, 63, 2).type shouldBe Material.WATER

            // A stale or over-wide plan must not inherit the permission granted to its neighbours.
            val stray = CivPlanBlock(CivPosition(2, 63, 2), s.world.getBlockAt(2, 63, 2).blockData.asString, "minecraft:dirt")
            val wider = terrain.copy(bounds = terrain.bounds.copy(max = terrain.bounds.max.copy(z = 2)),
                blocks = terrain.blocks + stray, fillCount = terrain.fillCount + 1)
            val displaced = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                worldSchematicCells(building), wider)
            s.scheduler.tick()
            failureReason(displaced) shouldBe "autonomy-terrain"
            s.world.getBlockAt(2, 64, 0).type = Material.STONE
            val stale = s.subject.autonomousRoute(city, building, route.first(), executor, terrain)
            repeat(100) { if (!stale.isDone) s.scheduler.tick() }
            failureReason(stale) shouldBe "world-changed"
        }
    }

    test("autonomous infill does not drain above the entrance, cut surface water or bury a chest") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 64, 0), CivPosition(0, 68, 0)))
                .copy(anchor = CivPosition(0, 65, 0), entrance = CivPosition(-1, 66, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            for ((p, type) in listOf(CivPosition(-1, 66, 0) to Material.WATER, CivPosition(0, 66, 0) to Material.WATER,
                CivPosition(0, 64, 0) to Material.CHEST)) {
                val block = s.world.getBlockAt(p.x, p.y, p.z)
                block.type = type
                if (type == Material.CHEST) (block.state as Chest).blockInventory.setItem(0, ItemStack(Material.DIAMOND))
                val proposal = s.subject.captureManualFoundation(city.id, city.owner, city.worldId, building,
                    worldSchematicCells(building), java.util.concurrent.Executor(Runnable::run), autonomous = true)
                s.scheduler.tick()
                failureReason(proposal) shouldBe "autonomy-terrain"
                block.type shouldBe type
                if (type == Material.CHEST) (block.state as Chest).blockInventory.getItem(0) shouldBe ItemStack(Material.DIAMOND)
                else block.type = Material.AIR
            }
        }
    }

    test("manual foundations fill every footprint and entrance column beyond twenty four blocks with dirt") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 100, 0), CivPosition(1, 105, 0)))
                .copy(anchor = CivPosition(0, 104, 0), entrance = CivPosition(-1, 105, 0))
            val work = mutableListOf<Runnable>()
            val captured = s.subject.captureManualFoundation(UUID.randomUUID(), UUID.randomUUID(), s.world.uid,
                building, worldSchematicCells(building), java.util.concurrent.Executor(work::add))
            s.scheduler.tick()
            captured.isDone shouldBe false
            work.size shouldBe 1
            CompletableFuture.runAsync { work.single().run() }.join()
            captured.isDone shouldBe false
            s.scheduler.tick()
            val terrain = requireNotNull(completed(captured))
            terrain.route shouldBe emptyList()
            terrain.cutCount shouldBe 0
            terrain.fillCount shouldBe 3 * (104 - 63)
            terrain.blocks.all { it.after == "minecraft:dirt" } shouldBe true
            for (x in -1..1) terrain.blocks.filter { it.position.x == x }.map { it.position.y } shouldBe (64..104).toList()
            s.world.getBlockAt(0, 100, 0).type shouldBe Material.AIR
        }
    }

    test("a founding entrance keeps its missing deep fill when the bootstrap floor is recaptured") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 66, 0), CivPosition(0, 70, 0)))
                .copy(anchor = CivPosition(0, 68, 0), entrance = CivPosition(-1, 69, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            for (x in -1..0) s.world.getBlockAt(x, 64, 0).type = Material.STONE
            val cells = worldSchematicCells(building)
            val executor = java.util.concurrent.Executor(Runnable::run)
            val initial = s.subject.captureManualFoundation(city.id, city.owner, city.worldId, building, cells,
                executor, autonomous = true)
            s.scheduler.tick()
            val originalTerrain = requireNotNull(completed(initial))
            val entry = building.entrance
            originalTerrain.blocks.filter { it.position.x == entry.x }.map { it.position.y } shouldBe (65..68).toList()
            val founding = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building, cells, originalTerrain)
            s.scheduler.tick()
            completed(founding).terrain shouldBe originalTerrain

            val site = building.copy(phase = BuildingPhase.SITE)
            s.cities[0] = city.copy(buildings = listOf(site))
            // The founding control receipt installs only the top floor before a builder starts.
            val bootstrap = originalTerrain.blocks.single { it.position == entry.copy(y = entry.y - 1) }
            s.world.getBlockAt(bootstrap.position.x, bootstrap.position.y, bootstrap.position.z).blockData =
                Bukkit.createBlockData(bootstrap.after)
            for (y in 65..67) s.world.getBlockAt(entry.x, y, entry.z).type shouldBe Material.AIR

            val refresh = s.subject.captureManualFoundation(city.id, city.owner, city.worldId, building, cells,
                executor, previous = site)
            s.scheduler.tick()
            val refreshedTerrain = requireNotNull(completed(refresh))
            val missingFill = refreshedTerrain.blocks.filter { it.position.x == entry.x }
            missingFill shouldBe (65..67).map { y ->
                CivPlanBlock(CivPosition(entry.x, y, entry.z), "minecraft:air", "minecraft:dirt")
            }
            val capture = s.subject.capture(city.id, city.owner, city.worldId, building, cells, site, refreshedTerrain)
            s.scheduler.tick()
            completed(capture).terrain?.blocks?.filter { it.position.x == entry.x } shouldBe missingFill
            s.world.getBlockAt(entry.x, entry.y - 1, entry.z).type shouldBe Material.DIRT
            for (y in 65..67) s.world.getBlockAt(entry.x, y, entry.z).type shouldBe Material.AIR
        }
    }

    test("manual foundation cuts uneven natural terrain before the founding site is published") {
        worldScenario(collisionWorld = true) { s ->
            val marker = CivPosition(0, 69, 0)
            val building = worldBuilding(CivBox(CivPosition(0, 64, 0), CivPosition(1, 72, 0)))
                .copy(anchor = CivPosition(0, 68, 0), entrance = CivPosition(-1, 69, 0), control = marker)
            for (y in 64..73) s.world.getBlockAt(1, y, 0).type = Material.STONE
            s.world.getBlockAt(marker.x, marker.y, marker.z).type = Material.STONE
            val cells = worldSchematicCells(building).map { if (it.position.x == marker.x && it.position.y == marker.y)
                worldCell(marker.x, marker.y, "minecraft:structure_void") else it }
            val cityId = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val preparation = s.subject.captureManualFoundation(cityId, owner, s.world.uid, building, cells,
                java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            val terrain = requireNotNull(completed(preparation))
            terrain.blocks.none { it.position == marker } shouldBe true
            terrain.blocks.filter { it.position.x == 1 && it.after == "minecraft:air" }.map { it.position.y } shouldBe (73 downTo 69).toList()
            val capture = s.subject.captureSite(cityId, owner, s.world.uid, building, cells, null, terrain)
            s.scheduler.tick()
            val plan = completed(capture)
            plan.terrain shouldBe terrain
            plan.blocks.first { it.position == CivPosition(1, 70, 0) }.before shouldBe "minecraft:air"
            s.world.getBlockAt(1, 73, 0).type shouldBe Material.STONE
            s.world.getBlockAt(marker.x, marker.y, marker.z).type shouldBe Material.STONE
        }
    }

    test("manual foundation returns no terrain when the footprint and entrance already have safe support") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            s.world.getBlockAt(0, 64, 0).type = Material.STONE
            val preparation = s.subject.captureManualFoundation(UUID.randomUUID(), UUID.randomUUID(), s.world.uid,
                building, worldSchematicCells(building), java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            completed(preparation) shouldBe null
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.STONE
        }
    }

    for (plant in listOf(Material.LEAF_LITTER, Material.WILDFLOWERS, Material.PINK_PETALS, Material.BUSH,
        Material.FIREFLY_BUSH, Material.SHORT_DRY_GRASS, Material.TALL_DRY_GRASS, Material.CLOSED_EYEBLOSSOM,
        Material.OPEN_EYEBLOSSOM, Material.CACTUS_FLOWER, Material.PALE_MOSS_CARPET, Material.PALE_HANGING_MOSS))
    test("strict autonomous admission treats native $plant ground cover as clearable vegetation") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0)).copy(anchor = CivPosition(0, 63, 0))
            s.world.getBlockAt(0, 63, 0).type = Material.DIRT
            val block = s.world.getBlockAt(0, 64, 0).also { it.type = plant }
            val before = block.blockData.asString
            val capture = s.subject.captureAutonomousSite(UUID.randomUUID(), UUID.randomUUID(), s.world.uid,
                building, worldSchematicCells(building))
            s.scheduler.tick()
            completed(capture).blocks.single().before shouldBe before
            block.type shouldBe plant
        }
    }

    for (ground in listOf(63, 64))
    test("native leaf litter ${if (ground == 63) "clears" else "fills"} through terrain overlay - MockBukkit lacks LeafLitter properties")
        .config(enabled = false) {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 64, 0), CivPosition(0, 66, 0)))
                .copy(anchor = CivPosition(0, ground, 0), entrance = CivPosition(-1, ground + 1, 0))
            val position = CivPosition(0, 64, 0)
            // MockBukkit 4.116.3 cannot parse LeafLitter's facing/segment_amount, including terrain-ledger replay.
            // Keep this native scenario explicit; enabled material-admission and exact detached-planner cases cover their layers.
            val litterData = Bukkit.createBlockData("minecraft:leaf_litter[facing=south,segment_amount=3]")
            val litter = litterData.asString
            s.world.getBlockAt(0, 63, 0).type = Material.DIRT
            s.world.getBlockAt(0, 64, 0).blockData = litterData
            val cityId = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val cells = worldSchematicCells(building)
            // Without a terrain overlay, strict schematic admission must recognise the same plant.
            val direct = s.subject.captureAutonomousSite(cityId, owner, s.world.uid, building, cells)
            s.scheduler.tick()
            completed(direct).blocks.first { it.position == position }.before shouldBe litter
            val preparation = s.subject.captureManualFoundation(cityId, owner, s.world.uid,
                building, cells, java.util.concurrent.Executor(Runnable::run), autonomous = true)
            s.scheduler.tick()
            val terrain = requireNotNull(completed(preparation))
            val after = if (ground == 63) "minecraft:air" else "minecraft:dirt"
            terrain.blocks.filter { it.position.x == 0 } shouldBe listOf(CivPlanBlock(position, litter, after))
            // Capturing the final plan also revalidates the exact original earthwork cell.
            val capture = s.subject.captureAutonomousSite(cityId, owner, s.world.uid, building, cells, terrain)
            s.scheduler.tick()
            completed(capture).blocks.first { it.position == position }.before shouldBe after
            s.world.getBlockAt(0, 63, 0).type shouldBe Material.DIRT
            s.world.getBlockAt(0, 64, 0).blockData.asString shouldBe litter
        }
    }

    for (platform in listOf(Material.OAK_PLANKS, Material.STONE_BRICKS))
    test("ordinary manual foundation reuses an unchanged $platform platform without creating terrain") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0)).copy(anchor = CivPosition(0, 63, 0))
            s.world.getBlockAt(0, 63, 0).type = platform
            val cityId = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val preparation = s.subject.captureManualFoundation(cityId, owner, s.world.uid,
                building, worldSchematicCells(building), java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            completed(preparation) shouldBe null
            val capture = s.subject.captureSite(cityId, owner, s.world.uid, building, worldSchematicCells(building), null)
            s.scheduler.tick()
            completed(capture).terrain shouldBe null
            s.world.getBlockAt(0, 63, 0).type shouldBe platform
        }
    }

    test("ordinary mixed platform preserves crafted supports while only natural gaps receive dirt") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 1))
            s.world.getBlockAt(0, 63, 0).type = Material.OAK_PLANKS
            s.world.getBlockAt(0, 64, 0).type = Material.STONE_BRICKS
            s.world.getBlockAt(1, 63, 0).type = Material.AIR
            val cityId = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val cells = (0..1).map { worldCell(it, 64, "minecraft:oak_planks") }
            val preparation = s.subject.captureManualFoundation(cityId, owner, s.world.uid, building, cells,
                java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            val terrain = requireNotNull(completed(preparation))
            terrain.blocks shouldBe listOf(
                CivPlanBlock(CivPosition(1, 63, 0), "minecraft:air", "minecraft:dirt"),
                CivPlanBlock(CivPosition(1, 64, 0), "minecraft:air", "minecraft:dirt"))
            val capture = s.subject.captureSite(cityId, owner, s.world.uid, building, cells, null, terrain)
            s.scheduler.tick()
            val plan = completed(capture)
            plan.blocks.first().before shouldBe "minecraft:stone_bricks"
            plan.blocks.last().before shouldBe "minecraft:dirt"
            s.world.getBlockAt(0, 63, 0).type shouldBe Material.OAK_PLANKS
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.STONE_BRICKS
            s.world.getBlockAt(1, 63, 0).type shouldBe Material.AIR
        }
    }

    for (published in listOf(false, true)) for (platform in listOf(Material.OAK_PLANKS, Material.STONE_BRICKS, Material.COAL_ORE))
    test("${if (published) "published" else "unpublished"} autonomous foundation retains an unchanged $platform base") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0)).copy(anchor = CivPosition(0, 63, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            if (published) s.cities += city
            s.world.getBlockAt(0, 63, 0).type = platform
            val cells = worldSchematicCells(building)
            val preparation = s.subject.captureManualFoundation(city.id, city.owner, s.world.uid,
                building, cells, java.util.concurrent.Executor(Runnable::run), autonomous = !published)
            s.scheduler.tick()
            completed(preparation) shouldBe null
            val capture = s.subject.captureAutonomousSite(city.id, city.owner, s.world.uid, building, cells)
            s.scheduler.tick()
            completed(capture).terrain shouldBe null
            s.world.getBlockAt(0, 63, 0).type shouldBe platform
        }
    }

    test("autonomous foundation retains ore and crafted support while recording a permitted body replacement") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 66, 0), CivPosition(0, 70, 0)))
                .copy(anchor = CivPosition(0, 68, 0), entrance = CivPosition(-1, 69, 0))
            s.world.getBlockAt(0, 65, 0).type = Material.COAL_ORE
            s.world.getBlockAt(0, 67, 0).type = Material.STONE_BRICKS
            val cityId = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val cells = worldSchematicCells(building)
            val preparation = s.subject.captureManualFoundation(cityId, owner, s.world.uid,
                building, cells, java.util.concurrent.Executor(Runnable::run), autonomous = true)
            s.scheduler.tick()
            val terrain = requireNotNull(completed(preparation))
            terrain.blocks.filter { it.position.x == 0 } shouldBe listOf(
                CivPlanBlock(CivPosition(0, 66, 0), "minecraft:air", "minecraft:dirt"),
                CivPlanBlock(CivPosition(0, 68, 0), "minecraft:air", "minecraft:dirt"))
            val capture = s.subject.captureAutonomousSite(cityId, owner, s.world.uid, building, cells, terrain)
            s.scheduler.tick()
            completed(capture).blocks.first { it.position == CivPosition(0, 67, 0) }.before shouldBe "minecraft:stone_bricks"
            s.world.getBlockAt(0, 65, 0).type shouldBe Material.COAL_ORE
            s.world.getBlockAt(0, 67, 0).type shouldBe Material.STONE_BRICKS
            s.world.getBlockAt(0, 66, 0).type shouldBe Material.AIR
        }
    }

    test("ordinary manual foundation retains its existing crafted marker placement permission") {
        worldScenario(collisionWorld = true) { s ->
            val marker = CivPosition(0, 65, 0)
            val building = worldBuilding(CivBox(CivPosition(0, 64, 0), marker)).copy(control = marker)
            s.world.getBlockAt(0, 64, 0).type = Material.STONE
            s.world.getBlockAt(0, 65, 0).type = Material.OAK_PLANKS
            val cells = listOf(worldCell(0, 64, "minecraft:air"), worldCell(0, 65, "minecraft:structure_void"))
            val cityId = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val preparation = s.subject.captureManualFoundation(cityId, owner, s.world.uid, building, cells,
                java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            completed(preparation) shouldBe null
            val capture = s.subject.captureSite(cityId, owner, s.world.uid, building, cells, null)
            s.scheduler.tick()
            completed(capture).blocks.single().before shouldBe "minecraft:stone"
            s.world.getBlockAt(0, 65, 0).type shouldBe Material.OAK_PLANKS
        }
    }

    test("ordinary foundation still refuses to cut a technical block above its intended ground") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 64, 0), CivPosition(0, 70, 0)))
            s.world.getBlockAt(0, 67, 0).type = Material.BARRIER
            val preparation = s.subject.captureManualFoundation(UUID.randomUUID(), UUID.randomUUID(), s.world.uid,
                building, worldSchematicCells(building), java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            failureReason(preparation) shouldBe "autonomy-terrain"
            s.world.getBlockAt(0, 67, 0).type shouldBe Material.BARRIER
        }
    }

    test("an autonomous first marker may occupy natural rock when its manual foundation needs no changes") {
        worldScenario(collisionWorld = true) { s ->
            val marker = CivPosition(0, 65, 0)
            val building = worldBuilding(CivBox(CivPosition(0, 64, 0), marker)).copy(control = marker)
            s.world.getBlockAt(0, 64, 0).type = Material.STONE
            s.world.getBlockAt(0, 65, 0).type = Material.STONE
            val cells = listOf(worldCell(0, 64, "minecraft:air"), worldCell(0, 65, "minecraft:structure_void"))
            val cityId = UUID.randomUUID()
            val owner = UUID.randomUUID()
            val preparation = s.subject.captureManualFoundation(cityId, owner, s.world.uid,
                building, cells, java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            completed(preparation) shouldBe null
            val capture = s.subject.captureAutonomousSite(cityId, owner, s.world.uid, building, cells)
            s.scheduler.tick()
            completed(capture).blocks.single().before shouldBe "minecraft:stone"
            s.world.getBlockAt(0, 65, 0).type shouldBe Material.STONE
        }
    }

    for (obstacle in listOf(Material.WATER, Material.CHEST))
    test("manual foundation protects its reserved marker from $obstacle even when no other terrain changes") {
        worldScenario(collisionWorld = true) { s ->
            val marker = CivPosition(0, 65, 0)
            val building = worldBuilding(CivBox(CivPosition(0, 64, 0), marker)).copy(control = marker)
            s.world.getBlockAt(0, 64, 0).type = Material.STONE
            s.world.getBlockAt(0, 65, 0).type = obstacle
            val preparation = s.subject.captureManualFoundation(UUID.randomUUID(), UUID.randomUUID(), s.world.uid,
                building, worldSchematicCells(building), java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            failureReason(preparation) shouldBe "autonomy-terrain"
            s.world.getBlockAt(0, 65, 0).type shouldBe obstacle
        }
    }

    for (obstacle in listOf(Material.WATER, Material.CHEST))
    test("manual foundation refuses $obstacle in its first deep column before scanning the rest or dispatching planning") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 100, 0), CivPosition(12, 105, 12)))
                .copy(anchor = CivPosition(0, 104, 0), entrance = CivPosition(-1, 105, 0))
            s.world.getBlockAt(0, 70, 0).type = obstacle
            val work = mutableListOf<Runnable>()
            val preparation = s.subject.captureManualFoundation(UUID.randomUUID(), UUID.randomUUID(), s.world.uid,
                building, worldSchematicCells(building), java.util.concurrent.Executor(work::add))
            s.scheduler.tick()
            val failure = rejection(preparation)
            failure.reason shouldBe "autonomy-terrain"
            failure.values shouldBe mapOf("block" to obstacle.name, "x" to "0", "y" to "70", "z" to "0",
                "world" to s.world.uid.toString(), "world_name" to s.world.name)
            work shouldBe emptyList()
            s.world.getBlockAt(0, 70, 0).type shouldBe obstacle
            s.world.getBlockAt(0, 100, 0).type shouldBe Material.AIR
        }
    }

    test("a denied manual base keeps its Lands reason and emits one failed scan event") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0)).copy(anchor = CivPosition(0, 63, 0))
            s.world.getBlockAt(0, 63, 0).type = Material.COAL_ORE
            val lands = s.paper.createSimplePlugin("Lands")
            lands.server.pluginManager.disablePlugin(lands)
            val events = mutableListOf<Pair<String, Map<String, Any?>>>()
            mockkObject(CivsDiagnostics)
            every { CivsDiagnostics.event(any(), *anyVararg()) } answers {
                events += firstArg<String>() to secondArg<Array<Pair<String, Any?>>>().toMap()
                Unit
            }
            try {
                val work = mutableListOf<Runnable>()
                val preparation = s.subject.captureManualFoundation(UUID.randomUUID(), UUID.randomUUID(), s.world.uid,
                    building, worldSchematicCells(building), java.util.concurrent.Executor(work::add), autonomous = true)
                s.scheduler.tick(3)
                val failure = rejection(preparation)
                failure.reason shouldBe "lands-denied"
                failure.values["block"] shouldBe "COAL_ORE"
                failure.values["y"] shouldBe "63"
                work shouldBe emptyList()
                val event = events.filter { it.first == "world_scan" }.single().second
                event["phase"] shouldBe "manualfoundationcapture"
                event["cells"] shouldBe 3
                event["outcome"] shouldBe "rejected"
                event["reason"] shouldBe "lands-denied"
                event["detail"] shouldBe failure.values
                ((event["elapsed_ms"] as Long) >= 0) shouldBe true
                s.world.getBlockAt(0, 63, 0).type shouldBe Material.COAL_ORE
            } finally { unmockkObject(CivsDiagnostics) }
        }
    }

    test("manual foundation refreshes retained entrance protection after a building list changes between slices") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                var nanos = 0L
                WorldScenario(paper, collisionWorld = true) { nanos.also { nanos += CivsWorld.NANOS_PER_TICK } }.use { s ->
                    val building = worldBuilding(worldBox(0, 1))
                    val existing = worldBuilding(worldBox(5, 5)).copy(phase = BuildingPhase.ACTIVE,
                        entrance = CivPosition(8, 65, 0))
                    val city = worldCity(s.world.uid, existing)
                    s.cities += city
                    val preparation = s.subject.captureManualFoundation(city.id, city.owner, s.world.uid,
                        building, worldSchematicCells(building), java.util.concurrent.Executor(Runnable::run))
                    s.scheduler.tick(4)
                    preparation.isDone shouldBe false
                    s.cities[0] = city.copy(buildings = listOf(existing.copy(entrance = CivPosition(1, 65, 0))))
                    s.scheduler.tick(3)
                    val failure = rejection(preparation)
                    failure.reason shouldBe "building-overlap"
                    failure.values["x"] shouldBe "1"
                    failure.values["y"] shouldBe "64"
                    s.world.getBlockAt(1, 64, 0).type shouldBe Material.AIR
                }
            }
        }
    }

    test("a large manual foundation yields to the shared native scan budget") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 100, 0), CivPosition(12, 105, 12)))
                .copy(anchor = CivPosition(0, 104, 0), entrance = CivPosition(-1, 105, 0))
            val preparation = s.subject.captureManualFoundation(UUID.randomUUID(), UUID.randomUUID(), s.world.uid,
                building, worldSchematicCells(building), java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            preparation.isDone shouldBe false
            repeat(10) { if (!preparation.isDone) s.scheduler.tick() }
            requireNotNull(completed(preparation)).fillCount shouldBe 170 * (104 - 63)
            s.world.getBlockAt(0, 100, 0).type shouldBe Material.AIR
        }
    }

    test("manual terrain apply requires the exact persisted automatic preparation prefix") {
        worldScenario(collisionWorld = true) { s ->
            val cell = CivPlanBlock(CivPosition(0, 64, 0), "minecraft:air", "minecraft:dirt")
            val plan = worldTerraformPlan(s, listOf(cell)).let { it.copy(terrain = it.terrain!!.copy(route = emptyList())) }
            val city = worldTerraformCity(s, plan).let { it.copy(autonomy = null,
                construction = it.construction!!.copy(automaticPreparationBatches = 1)) }
            s.cities.clear(); s.cities += city
            val unreserved = city.copy(construction = city.construction!!.copy(automaticPreparationBatches = null))
            s.cities.clear(); s.cities += unreserved
            val rejected = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, {})
            s.scheduler.tick()
            failureReason(rejected) shouldBe "stale-construction"
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
            s.cities.clear(); s.cities += city
            val placed = mutableListOf<CivPlanBlock>()
            val accepted = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, placed::add)
            s.scheduler.tick()
            completed(accepted) shouldBe Unit
            placed shouldBe listOf(cell)
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.DIRT
        }
    }

    test("terrain materialization preserves a dirt path and native completion waits for the owning tick") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            s.world.getBlockAt(-1, 63, 0).type = Material.DIRT_PATH
            s.world.getBlockAt(0, 65, 0).type = Material.DIRT
            val draft = CivTerraformDraft(building, listOf(
                CivTerraformColumn(-1, 0, 63, 63, 63, preserve = true),
                CivTerraformColumn(0, 0, 64, 63, 65),
            ), listOf(building.entrance), 64)
            val work = mutableListOf<Runnable>()
            val captured = s.subject.captureTerraform(city, draft, java.util.concurrent.Executor(work::add))
            s.scheduler.tick()
            captured.isDone shouldBe false
            work.size shouldBe 1
            CompletableFuture.runAsync { work.single().run() }.join()
            captured.isDone shouldBe false
            s.scheduler.tick()
            completed(captured).blocks shouldBe listOf(
                CivPlanBlock(CivPosition(0, 65, 0), "minecraft:dirt", "minecraft:air"),
                CivPlanBlock(CivPosition(0, 64, 0), "minecraft:air", "minecraft:coarse_dirt"),
            )
            s.world.getBlockAt(0, 65, 0).type shouldBe Material.DIRT
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
            s.world.getBlockAt(-1, 63, 0).type shouldBe Material.DIRT_PATH
        }
    }

    test("tree restart uses the original canopy proof and clears a changed pending log") {
        worldScenario(collisionWorld = true) { s ->
            val leaves = Bukkit.createBlockData("minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]").asString
            val log = Bukkit.createBlockData("minecraft:oak_log[axis=y]").asString
            val cells = listOf(
                CivPlanBlock(CivPosition(0, 66, 0), leaves, "minecraft:air"),
                CivPlanBlock(CivPosition(0, 65, 0), log, "minecraft:air"),
                CivPlanBlock(CivPosition(0, 64, 0), log, "minecraft:air"),
            )
            val plan = worldTerraformPlan(s, cells)
            val city = worldTerraformCity(s, plan)
            s.world.getBlockAt(0, 65, 0).type = Material.OAK_LOG
            s.world.getBlockAt(0, 64, 0).type = Material.OAK_LOG
            val placed = mutableListOf<CivPlanBlock>()
            // The completed leaf prefix is absent from both the native world and the resumed batch.
            val resumed = s.subject.applyTerraform(plan, city.owner, cells.subList(1, 3), 1, { true }, placed::add)
            s.scheduler.tick()
            placed shouldBe cells.subList(1, 2)
            s.world.getBlockAt(0, 65, 0).type shouldBe Material.AIR
            s.world.getBlockAt(0, 64, 0).type = Material.BIRCH_LOG
            s.scheduler.tick()
            completed(resumed) shouldBe Unit
            placed shouldBe cells.subList(1, 3)
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
        }
    }

    test("a raised terrace replaces a short tree bottom up using its later original canopy proof") {
        worldScenario(collisionWorld = true) { s ->
            val log = Bukkit.createBlockData("minecraft:oak_log[axis=y]").asString
            val leaves = Bukkit.createBlockData("minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]").asString
            val cells = listOf(
                CivPlanBlock(CivPosition(0, 64, 0), log, "minecraft:dirt"),
                CivPlanBlock(CivPosition(0, 65, 0), log, "minecraft:dirt"),
                CivPlanBlock(CivPosition(0, 66, 0), leaves, "minecraft:coarse_dirt"),
            )
            val plan = worldTerraformPlan(s, cells)
            val city = worldTerraformCity(s, plan)
            s.world.getBlockAt(0, 64, 0).type = Material.OAK_LOG
            s.world.getBlockAt(0, 65, 0).type = Material.OAK_LOG
            s.world.getBlockAt(0, 66, 0).blockData = Bukkit.createBlockData(leaves)
            val placed = mutableListOf<CivPlanBlock>()
            val apply = s.subject.applyTerraform(plan, city.owner, cells, 0, { true }, placed::add)
            s.scheduler.tick(3)
            completed(apply) shouldBe Unit
            placed shouldBe cells
            (64..66).map { s.world.getBlockAt(0, it, 0).type } shouldBe listOf(Material.DIRT, Material.DIRT, Material.COARSE_DIRT)
        }
    }

    test("an uncommitted dirt fill preserves grass growth but replaces other ground drift") {
        worldScenario(collisionWorld = true) { s ->
            val point = CivPosition(0, 64, 0)
            val cell = CivPlanBlock(point, "minecraft:air", "minecraft:dirt")
            val plan = worldTerraformPlan(s, listOf(cell))
            val city = worldTerraformCity(s, plan)
            val block = s.world.getBlockAt(point.x, point.y, point.z)
            // The first attempt placed dirt but did not commit its durable batch cursor.
            block.blockData = Bukkit.createBlockData("minecraft:grass_block[snowy=true]")
            repeat(2) {
                val placed = mutableListOf<CivPlanBlock>()
                val replay = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, placed::add)
                s.scheduler.tick()
                completed(replay) shouldBe Unit
                placed shouldBe listOf(cell)
                block.blockData.asString shouldBe "minecraft:grass_block[snowy=true]"
            }
            for (material in listOf(Material.MYCELIUM, Material.PODZOL, Material.COARSE_DIRT)) {
                block.type = material
                val replay = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, {})
                s.scheduler.tick()
                completed(replay) shouldBe Unit
                block.type shouldBe Material.DIRT
            }
        }
    }

    test("retained dirt earthwork replaces other natural ground substitutions") {
        worldScenario(collisionWorld = true) { s ->
            val point = CivPosition(0, 64, 0)
            val cell = CivPlanBlock(point, "minecraft:dirt", "minecraft:coarse_dirt")
            val plan = worldTerraformPlan(s, listOf(cell))
            val city = worldTerraformCity(s, plan)
            val block = s.world.getBlockAt(point.x, point.y, point.z)
            for (state in listOf("minecraft:grass_block[snowy=false]", "minecraft:grass_block[snowy=true]")) {
                block.blockData = Bukkit.createBlockData(state)
                val apply = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, {})
                s.scheduler.tick()
                completed(apply) shouldBe Unit
                block.type shouldBe Material.COARSE_DIRT
            }
            for (material in listOf(Material.MYCELIUM, Material.PODZOL, Material.ROOTED_DIRT)) {
                block.type = material
                val apply = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, {})
                s.scheduler.tick()
                completed(apply) shouldBe Unit
                block.type shouldBe Material.COARSE_DIRT
            }
        }
    }

    test("accepted leaf cuts clear changed material persistent and wet leaves while capture records originals") {
        worldScenario(collisionWorld = true) { s ->
            val point = CivPosition(0, 65, 0)
            val original = Bukkit.createBlockData("minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]").asString
            val changed = Bukkit.createBlockData("minecraft:oak_leaves[distance=7,persistent=false,waterlogged=false]")
            val cell = CivPlanBlock(point, original, "minecraft:air")
            val plan = worldTerraformPlan(s, listOf(cell))
            val city = worldTerraformCity(s, plan)
            val block = s.world.getBlockAt(point.x, point.y, point.z)
            block.blockData = changed
            val apply = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, {})
            s.scheduler.tick()
            completed(apply) shouldBe Unit
            block.type shouldBe Material.AIR

            for (data in listOf(
                "minecraft:birch_leaves[distance=7,persistent=false,waterlogged=false]",
                "minecraft:oak_leaves[distance=7,persistent=true,waterlogged=false]",
                "minecraft:oak_leaves[distance=7,persistent=false,waterlogged=true]",
            )) {
                block.blockData = Bukkit.createBlockData(data)
                val applyChanged = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, {})
                s.scheduler.tick()
                completed(applyChanged) shouldBe Unit
                block.type shouldBe Material.AIR
            }

            s.cities.clear(); s.cities += city.copy(buildings = emptyList(), construction = null)
            block.blockData = changed
            val capture = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, plan.building,
                listOf(worldCell(0, 64, "minecraft:stone")), plan.terrain)
            s.scheduler.tick()
            completed(capture).terrain!!.blocks.single().before shouldBe changed.asString
        }
    }

    test("accepted terrain cuts clear bare logs and persistent leaves without creating items") {
        for (data in listOf("minecraft:oak_log[axis=y]",
            "minecraft:oak_leaves[distance=1,persistent=true,waterlogged=false]")) worldScenario { s ->
            val block = s.world.getBlockAt(0, 64, 0)
            block.blockData = Bukkit.createBlockData(data)
            val cell = CivPlanBlock(CivPosition(0, 64, 0), block.blockData.asString, "minecraft:air")
            val plan = worldTerraformPlan(s, listOf(cell))
            val city = worldTerraformCity(s, plan)
            val apply = s.subject.applyTerraform(plan, city.owner, listOf(cell), 0, { true }, {})
            s.scheduler.tick()
            completed(apply) shouldBe Unit
            block.type shouldBe Material.AIR
            s.world.entities.filterIsInstance<org.bukkit.entity.Item>() shouldBe emptyList()
        }
    }

    test("close cancels pending work and no future request can restart it") {
        worldScenario { s ->
            val building = worldBuilding(worldBox(0, 0))
            val future = s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building, worldCells(building), null)
            s.subject.close()
            future.isCancelled shouldBe true
            s.scheduler.tick(2)
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
            failureReason(s.subject.capture(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building, worldCells(building), null)) shouldBe "world-closed"
        }
    }
})

class CivsWarehouseRetainedContainersTest : FunSpec({
    test("an unchanged W1 to W2 destination chest retains native items metadata and its frozen state") {
        worldScenario { s ->
            val p = CivPosition(-1912, 65, -2779)
            s.world.loadChunk(p.x shr 4, p.z shr 4)
            val old = worldBuilding(CivBox(p, p.copy(x = p.x + 1))).copy(type = BuildingType.WAREHOUSE,
                anchor = p, entrance = p.copy(z = p.z + 1), phase = BuildingPhase.ACTIVE)
            val city = worldCity(s.world.uid, old).copy(center = p)
            s.cities += city
            val next = old.copy(level = 2, phase = BuildingPhase.CONSTRUCTING)
            val state = "minecraft:chest[facing=east,type=single,waterlogged=false]"
            val block = s.world.getBlockAt(p.x, p.y, p.z).also { it.type = Material.CHEST }
            val key = org.bukkit.NamespacedKey("arccivs", "retained_test")
            val chest = block.state as Chest
            chest.blockData = Bukkit.createBlockData(state)
            chest.persistentDataContainer.set(key, org.bukkit.persistence.PersistentDataType.STRING, "native-holder")
            chest.update(true, false) shouldBe true
            val item = ItemStack(Material.DIAMOND, 7).also { stack ->
                stack.itemMeta = stack.itemMeta.also { meta ->
                    meta.displayName(net.kyori.adventure.text.Component.text("Warehouse reserve"))
                    meta.persistentDataContainer.set(key, org.bukkit.persistence.PersistentDataType.STRING, "exact-item")
                }
            }
            (block.state as Chest).blockInventory.setItem(0, item)
            val cells = listOf(ArcSchematicBlock(ArcSchematicPoint(p.x, p.y, p.z), state, false, false),
                ArcSchematicBlock(ArcSchematicPoint(p.x + 1, p.y, p.z), "minecraft:stone", false, false))
            val capture = s.subject.capture(city.id, city.owner, city.worldId, next, cells, old)
            s.scheduler.tick()
            val plan = completed(capture)
            plan.blocks.first() shouldBe CivPlanBlock(p, state, state)
            CivsMaterials.required(plan) shouldBe mapOf("STONE" to 1L)
            val recovered = com.google.gson.Gson().fromJson(com.google.gson.Gson().toJson(plan), CivPlacementPlan::class.java)
            val validation = s.subject.revalidate(recovered, city.owner)
            s.scheduler.tick()
            completed(validation) shouldBe Unit
            (block.state as Chest).blockInventory.getItem(0) shouldBe item
            (block.state as Chest).persistentDataContainer.get(key, org.bukkit.persistence.PersistentDataType.STRING) shouldBe "native-holder"
            block.blockData = Bukkit.createBlockData(state.replace("facing=east", "facing=north"))
            val changed = s.subject.revalidate(recovered, city.owner)
            s.scheduler.tick()
            failureReason(changed) shouldBe "world-changed"
            (block.state as Chest).blockInventory.getItem(0) shouldBe item
        }
    }

    for (after in listOf("minecraft:air", "minecraft:barrel[facing=north,open=false]",
        "minecraft:chest[facing=east,type=single,waterlogged=false]"))
    test("a filled mutated W1 container still blocks capture before redistribution to $after") {
        worldScenario { s ->
            val p = CivPosition(-1912, 65, -2781)
            s.world.loadChunk(p.x shr 4, p.z shr 4)
            val old = worldBuilding(CivBox(p, p)).copy(type = BuildingType.WAREHOUSE,
                anchor = p, entrance = p.copy(z = p.z + 1), phase = BuildingPhase.ACTIVE)
            val city = worldCity(s.world.uid, old).copy(center = p)
            s.cities += city
            val block = s.world.getBlockAt(p.x, p.y, p.z).also {
                it.type = Material.CHEST
            }
            (block.state as Chest).also {
                it.blockData = Bukkit.createBlockData("minecraft:chest[facing=south,type=single,waterlogged=false]")
                it.update(true, false) shouldBe true
            }
            (block.state as Chest).blockInventory.setItem(0, ItemStack(Material.DIAMOND, 3))
            val capture = s.subject.capture(city.id, city.owner, city.worldId,
                old.copy(level = 2, phase = BuildingPhase.CONSTRUCTING),
                listOf(ArcSchematicBlock(ArcSchematicPoint(p.x, p.y, p.z), after, after == "minecraft:air", false)), old)
            s.scheduler.tick()
            failureReason(capture) shouldBe "container-not-empty"
            (block.state as Chest).blockInventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
        }
    }
})

class CivsUpgradeStorageQueuedProposalTest : FunSpec({
    for ((type, after) in listOf(BuildingType.HOUSE to "minecraft:oak_stairs[facing=south,half=top,shape=straight,waterlogged=false]",
        BuildingType.WAREHOUSE to "minecraft:air"))
    test("an occupied interior control can queue a $type upgrade before registration and exact evacuation") {
        worldScenario { s ->
            val source = CivPosition(1, 64, 0)
            val marker = CivPosition(2, 64, 0)
            val old = worldBuilding(worldBox(0, 2)).copy(type = type, level = if (type == BuildingType.HOUSE) 2 else 1,
                phase = BuildingPhase.ACTIVE, control = source)
            val city = worldCity(s.world.uid, old).copy(autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL))
            s.cities += city
            val next = old.copy(level = old.level + 1, phase = BuildingPhase.CONSTRUCTING, control = marker)
            val cells = listOf(worldCell(0, 64, "minecraft:barrier"), worldCell(1, 64, after),
                worldCell(2, 64, "minecraft:structure_void"))
            val sourceBlock = s.world.getBlockAt(source.x, source.y, source.z).also { it.type = Material.BARREL }
            val targetBlock = s.world.getBlockAt(marker.x, marker.y, marker.z).also { it.type = Material.AIR }
            val item = ItemStack(Material.DIAMOND, 7)
            (sourceBlock.state as Barrel).inventory.setItem(4, item)
            val changing = CivPlanBlock(source, sourceBlock.blockData.asString, after)
            val proposal = s.subject.captureSite(city.id, city.owner, city.worldId, next, cells, old)
            s.scheduler.tick()
            completed(proposal).blocks shouldBe listOf(changing)
            fun capture(current: CivBuilding) = s.subject.capture(city.id, city.owner, city.worldId, next, cells, current,
                constructionStorage = true, acceptedStorage = listOf(changing)).also { s.scheduler.tick() }
            failureReason(capture(old)) shouldBe "container-not-empty"
            targetBlock.type shouldBe Material.AIR
            (sourceBlock.state as Barrel).inventory.getItem(4) shouldBe item

            val moved = old.copy(control = marker)
            targetBlock.type = Material.BARREL
            s.cities[0] = city.copy(buildings = listOf(moved), inventory = city.inventory!!.copy(containers = listOf(source)))
            val readyForEvacuation = completed(capture(moved))
            readyForEvacuation.blocks shouldBe listOf(changing)
            val write = s.subject.revalidate(readyForEvacuation, city.owner)
            s.scheduler.tick()
            failureReason(write) shouldBe "container-not-empty"
            (sourceBlock.state as Barrel).inventory.getItem(4) shouldBe item
        }
    }

    test("a different container at the recorded old control cannot be admitted as a moving barrel") {
        worldScenario { s ->
            val source = CivPosition(1, 64, 0)
            val old = worldBuilding(worldBox(0, 2)).copy(type = BuildingType.WAREHOUSE, phase = BuildingPhase.ACTIVE, control = source)
            val city = worldCity(s.world.uid, old).copy(autonomy = CivAutonomy(), inventory = CivInventory(CivStorageMode.PHYSICAL))
            s.cities += city
            val block = s.world.getBlockAt(source.x, source.y, source.z).also { it.type = Material.CHEST }
            val item = ItemStack(Material.EMERALD, 5)
            (block.state as Chest).blockInventory.setItem(3, item)
            val next = old.copy(level = 2, phase = BuildingPhase.CONSTRUCTING, control = CivPosition(2, 64, 0))
            val proposal = s.subject.captureSite(city.id, city.owner, city.worldId, next,
                listOf(worldCell(0, 64, "minecraft:barrier"), worldCell(1, 64, "minecraft:air"), worldCell(2, 64, "minecraft:structure_void")), old)
            s.scheduler.tick()
            failureReason(proposal) shouldBe "container-not-empty"
            (block.state as Chest).blockInventory.getItem(3) shouldBe item
        }
    }

    for (after in listOf("minecraft:air", "minecraft:barrel[facing=north,open=false]",
        "minecraft:chest[facing=east,type=single,waterlogged=false]"))
    test("an owned queued upgrade proposes $after without touching a filled changing source") {
        worldScenario { s ->
            val p = CivPosition(0, 64, 0)
            val old = worldBuilding(CivBox(p, p)).copy(type = BuildingType.WAREHOUSE, phase = BuildingPhase.ACTIVE)
            val city = worldCity(s.world.uid, old).copy(autonomy = CivAutonomy())
            s.cities += city
            val block = s.world.getBlockAt(p.x, p.y, p.z).also { it.type = Material.CHEST }
            (block.state as Chest).also {
                it.blockData = Bukkit.createBlockData("minecraft:chest[facing=south,type=single,waterlogged=false]")
                it.update(true, false) shouldBe true
            }
            val contents = (block.state as Chest).blockInventory
            val item = ItemStack(Material.DIAMOND, 3)
            contents.setItem(0, item)
            val next = old.copy(level = 2, phase = BuildingPhase.CONSTRUCTING)
            val cells = listOf(ArcSchematicBlock(ArcSchematicPoint(p.x, p.y, p.z), after, after == "minecraft:air", false))
            val queued = s.subject.captureSite(city.id, city.owner, city.worldId, next, cells, old)
            s.scheduler.tick()
            val proposal = completed(queued)
            proposal.blocks.single().after shouldBe after
            contents.getItem(0) shouldBe item
            val real = s.subject.capture(city.id, city.owner, city.worldId, next, cells, old)
            s.scheduler.tick()
            failureReason(real) shouldBe "container-not-empty"
            val validation = s.subject.revalidate(proposal, city.owner)
            s.scheduler.tick()
            failureReason(validation) shouldBe "container-not-empty"
            contents.getItem(0) shouldBe item
            contents.clear() // The separate durable inventory receipt must complete before actual capture.
            val evacuated = s.subject.capture(city.id, city.owner, city.worldId, next, cells, old)
            s.scheduler.tick()
            completed(evacuated).blocks.single().after shouldBe after
            contents.isEmpty shouldBe true
        }
    }

    test("a queued proposal preserves an owned registered holder and rejects an unregistered waiting-site holder") {
        for (registered in listOf(false, true)) worldScenario { s ->
            val p = CivPosition(0, 64, 0)
            val old = worldBuilding(CivBox(p, p)).copy(type = BuildingType.WAREHOUSE,
                phase = if (registered) BuildingPhase.ACTIVE else BuildingPhase.SITE)
            val city = worldCity(s.world.uid, old).copy(inventory = if (registered)
                CivInventory(CivStorageMode.PHYSICAL, containers = listOf(p)) else null)
            s.cities += city
            val block = s.world.getBlockAt(p.x, p.y, p.z).also { it.type = Material.CHEST }
            val contents = (block.state as Chest).blockInventory
            contents.setItem(0, ItemStack(Material.DIAMOND, 3))
            val next = old.copy(level = if (registered) 2 else 1, phase = BuildingPhase.CONSTRUCTING)
            val proposed = s.subject.captureSite(city.id, city.owner, city.worldId, next,
                listOf(ArcSchematicBlock(ArcSchematicPoint(p.x, p.y, p.z), "minecraft:air", true, false)), old)
            s.scheduler.tick()
            if (registered) {
                val plan = completed(proposed)
                plan.blocks shouldBe listOf(CivPlanBlock(p, block.blockData.asString, "minecraft:air"))
                val validation = s.subject.revalidate(plan, city.owner)
                s.scheduler.tick()
                failureReason(validation) shouldBe "container-not-empty"
                s.cities.single().inventory!!.containers shouldBe listOf(p)
            } else failureReason(proposed) shouldBe "container-not-empty"
            block.type shouldBe Material.CHEST
            contents.getItem(0) shouldBe ItemStack(Material.DIAMOND, 3)
        }
    }
})

class CivsTerraformRetainedClearanceTest : FunSpec({
    test("a repeated retained floor checks fresh support and both clearance cells before the rest of the site") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                var nanos = 0L
                WorldScenario(paper, collisionWorld = true) { nanos.also { nanos += CivsWorld.NANOS_PER_TICK } }.use { s ->
                    val building = worldBuilding(worldBox(0, 0))
                    val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
                    s.cities += city
                    val floor = CivPosition(4, 63, 0)
                    val previous = CivTerraformColumn(floor.x, floor.z, floor.y, floor.y, 90, preserve = true)
                    val base = worldTerrainDraft(building, 63)
                    val draft = base.copy(columns = base.columns + previous, recheckRetainedFloor = floor)
                    fun capture(input: CivTerraformDraft) =
                        s.subject.captureTerraform(city, input, java.util.concurrent.Executor(Runnable::run))
                    fun finish(input: CivTerraformDraft): CivTerraformPlan {
                        val result = capture(input)
                        repeat(300) { if (!result.isDone) s.scheduler.tick() }
                        return completed(result)
                    }
                    for (dy in 0..2) {
                        val block = s.world.getBlockAt(floor.x, floor.y + dy, floor.z)
                        val original = block.type
                        block.type = if (dy == 0) Material.AIR else Material.STONE
                        val refused = capture(draft)
                        s.scheduler.tick((3 - dy).toLong())
                        val error = rejection(refused)
                        error.reason shouldBe "autonomy-no-path"
                        error.values shouldBe mapOf("stage" to "retained-clearance", "x" to "4", "y" to "63", "z" to "0")
                        if (dy == 1) {
                            val alternate = draft.copy(columns = base.columns + previous.copy(preserve = false, surfaceY = 64))
                            finish(alternate).blocks.any { it.position == floor.copy(y = 64) && it.after == "minecraft:air" } shouldBe true
                            block.type shouldBe Material.STONE
                        }
                        block.type = original
                    }
                    val restored = finish(draft)
                    restored shouldBe finish(draft.copy(recheckRetainedFloor = null))
                    restored.blocks.none { it.position.x == floor.x && it.position.z == floor.z } shouldBe true

                    val grass = floor.copy(y = floor.y - 1)
                    s.world.getBlockAt(grass.x, grass.y, grass.z).type = Material.GRASS_BLOCK
                    finish(draft.copy(requiredGrass = listOf(grass))).requiredGrass shouldBe listOf(grass)
                }
            }
        }
    }
})

class CivsOrdinaryOreTerrainTest : FunSpec({
    test("terrain blacklist admits ores crafted blocks and obsidian without adding them to the fill palette") {
        worldScenario(collisionWorld = true) { s ->
            val ores = listOf(Material.COAL_ORE, Material.DEEPSLATE_COAL_ORE,
                Material.COPPER_ORE, Material.DEEPSLATE_COPPER_ORE,
                Material.IRON_ORE, Material.DEEPSLATE_IRON_ORE,
                Material.GOLD_ORE, Material.DEEPSLATE_GOLD_ORE,
                Material.REDSTONE_ORE, Material.DEEPSLATE_REDSTONE_ORE,
                Material.EMERALD_ORE, Material.DEEPSLATE_EMERALD_ORE,
                Material.LAPIS_ORE, Material.DEEPSLATE_LAPIS_ORE,
                Material.DIAMOND_ORE, Material.DEEPSLATE_DIAMOND_ORE,
                Material.NETHER_GOLD_ORE, Material.NETHER_QUARTZ_ORE, Material.ANCIENT_DEBRIS,
                Material.STONE_BRICKS, Material.BRICKS, Material.OBSIDIAN, Material.OAK_PLANKS)
            for (ore in ores) {
                val block = s.world.getBlockAt(0, 63, 0).also { it.type = ore }
                CivsTerrainPolicy.naturalTerraform(block) shouldBe true
                CivsTerrainPolicy.fullTerraformSupport(block) shouldBe true
                CivsTerrainPolicy.checkAutonomousTerrain(block, 63)
                (ore in CivsTerrainPolicy.TERRAFORM_GROUND) shouldBe false
            }
        }
    }

    test("native capture and routed materialization retain ordinary crafted and timber support unchanged") {
        for (material in listOf(Material.STONE_BRICKS, Material.OAK_LOG)) worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            s.world.getBlockAt(0, 63, 0).type = material
            val draft = worldTerrainDraft(building, 63)
            val capture = s.subject.captureTerraform(city, draft, java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            val terrain = completed(capture)
            terrain.route shouldBe listOf(building.entrance)
            terrain.blocks shouldBe listOf(CivPlanBlock(CivPosition(0, 64, 0), "minecraft:air", "minecraft:coarse_dirt"))
            terrain.cutCount shouldBe 0
            terrain.fillCount shouldBe 1
            s.world.getBlockAt(0, 63, 0).type shouldBe material
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
        }
    }

    for (data in listOf("minecraft:copper_ore", "minecraft:stone_bricks", "minecraft:obsidian",
        "minecraft:oak_log[axis=y]", "minecraft:oak_leaves[distance=1,persistent=true,waterlogged=false]"))
    test("a $data cut uses exact native before images and the existing replayable no-drop receipt") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 64, 0), CivPosition(0, 65, 0)))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            s.world.getBlockAt(0, 63, 0).type = Material.DEEPSLATE_DIAMOND_ORE
            val cut = s.world.getBlockAt(0, 65, 0).also { it.blockData = Bukkit.createBlockData(data) }
            val before = cut.blockData.asString
            val capture = s.subject.captureTerraform(city, worldTerrainDraft(building, 65),
                java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            val terrain = completed(capture)
            val changes = listOf(
                CivPlanBlock(CivPosition(0, 65, 0), before, "minecraft:air"),
                CivPlanBlock(CivPosition(0, 64, 0), "minecraft:air", "minecraft:coarse_dirt"))
            terrain.blocks shouldBe changes
            terrain.cutCount shouldBe 1
            terrain.fillCount shouldBe 1
            val site = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                listOf(worldCell(0, 64, "minecraft:stone"), worldCell(0, 65, "minecraft:air")), terrain)
            s.scheduler.tick()
            val plan = completed(site)
            plan.terrain!!.blocks shouldBe changes
            plan.blocks.first().before shouldBe "minecraft:coarse_dirt"
            cut.blockData.asString shouldBe before
            s.cities.clear()
            val published = worldTerraformCity(s, plan)
            val placed = mutableListOf<CivPlanBlock>()
            val apply = s.subject.applyTerraform(plan, published.owner, changes, 0, { true }, placed::add)
            s.scheduler.tick(changes.size + 1L)
            completed(apply) shouldBe Unit
            placed shouldBe changes
            s.world.getBlockAt(0, 63, 0).type shouldBe Material.DEEPSLATE_DIAMOND_ORE
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.COARSE_DIRT
            s.world.getBlockAt(0, 65, 0).type shouldBe Material.AIR
            val replayed = mutableListOf<CivPlanBlock>()
            val replay = s.subject.applyTerraform(plan, published.owner, changes, 0, { true }, replayed::add)
            s.scheduler.tick()
            completed(replay) shouldBe Unit
            replayed shouldBe changes
            s.cities.single() shouldBe published
            s.world.entities.filterIsInstance<org.bukkit.entity.Item>() shouldBe emptyList()
        }
    }

    test("a falling powder column over a captured void cannot become a foundation support") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            for (y in 63 - CivsAutonomousTerraform.MAXIMUM_CHANGE..63) s.world.getBlockAt(0, y, 0).type = Material.AIR
            s.world.getBlockAt(0, 63, 0).type = Material.WHITE_CONCRETE_POWDER
            val capture = s.subject.captureTerraform(city, worldTerrainDraft(building, 63),
                java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            failureReason(capture) shouldBe "autonomy-foundation"
            s.world.getBlockAt(0, 63, 0).type shouldBe Material.WHITE_CONCRETE_POWDER
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
        }
    }

    test("ordinary powder over a real solid base can become paid journaled soil without drops") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(worldBox(0, 0))
            val city = worldCity(s.world.uid, building).copy(buildings = emptyList(), autonomy = CivAutonomy())
            s.cities += city
            s.world.getBlockAt(0, 64, 0).type = Material.WHITE_CONCRETE_POWDER
            val capture = s.subject.captureTerraform(city, worldTerrainDraft(building, 64),
                java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            val terrain = completed(capture)
            terrain.blocks shouldBe listOf(CivPlanBlock(CivPosition(0, 64, 0), "minecraft:white_concrete_powder", "minecraft:coarse_dirt"))
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.WHITE_CONCRETE_POWDER
            val captured = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                listOf(worldCell(0, 64, "minecraft:stone")), terrain)
            s.scheduler.tick()
            val plan = completed(captured)
            s.cities.clear()
            val published = worldTerraformCity(s, plan)
            val apply = s.subject.applyTerraform(plan, published.owner, terrain.blocks, 0, { true }, {})
            s.scheduler.tick(2)
            completed(apply) shouldBe Unit
            s.world.getBlockAt(0, 63, 0).type shouldBe Material.STONE
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.COARSE_DIRT
            s.world.entities.filterIsInstance<org.bukkit.entity.Item>() shouldBe emptyList()
        }
    }

    test("native schematic capture accepts an ordinary ore floor outside the terraform overlay") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 63, 0), CivPosition(0, 64, 0)))
            s.world.getBlockAt(0, 63, 0).type = Material.NETHER_QUARTZ_ORE
            val capture = s.subject.captureAutonomousSite(UUID.randomUUID(), UUID.randomUUID(), s.world.uid,
                building, listOf(worldCell(0, 63, "minecraft:stone"), worldCell(0, 64, "minecraft:air")))
            s.scheduler.tick()
            completed(capture).blocks.first() shouldBe CivPlanBlock(CivPosition(0, 63, 0),
                "minecraft:nether_quartz_ore", "minecraft:stone")
            s.world.getBlockAt(0, 63, 0).type shouldBe Material.NETHER_QUARTZ_ORE
        }
    }

    test("ordinary ore permission still requires Lands permission before a captured cut") {
        worldScenario(collisionWorld = true) { s ->
            val building = worldBuilding(CivBox(CivPosition(0, 64, 0), CivPosition(0, 65, 0)))
            val cut = CivPlanBlock(CivPosition(0, 65, 0), "minecraft:copper_ore", "minecraft:air")
            val proposed = worldTerraformPlan(s, listOf(cut), building)
            val city = worldTerraformCity(s, proposed).copy(buildings = emptyList(), construction = null)
            s.cities.clear(); s.cities += city
            s.world.getBlockAt(0, 65, 0).type = Material.COPPER_ORE
            val lands = s.paper.createSimplePlugin("Lands")
            lands.server.pluginManager.disablePlugin(lands)
            val capture = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                worldSchematicCells(building), proposed.terrain)
            s.scheduler.tick()
            failureReason(capture) shouldBe "lands-denied"
            s.world.getBlockAt(0, 65, 0).type shouldBe Material.COPPER_ORE
        }
    }

    test("terrain blacklist keeps filled containers bedrock barrier and lava protected") {
        for ((material, reason) in listOf(Material.CHEST to "container-not-empty", Material.BEDROCK to "protected-terrain",
            Material.LAVA to "autonomy-terrain", Material.BARRIER to "protected-terrain")) {
            worldScenario(collisionWorld = true) { s ->
                val building = worldBuilding(CivBox(CivPosition(0, 64, 0), CivPosition(0, 65, 0)))
                val block = s.world.getBlockAt(0, 65, 0).also { it.type = material }
                if (material == Material.CHEST) (block.state as Chest).blockInventory.setItem(0, ItemStack(Material.DIAMOND, 2))
                val cut = CivPlanBlock(CivPosition(0, 65, 0), block.blockData.asString, "minecraft:air")
                val proposed = worldTerraformPlan(s, listOf(cut), building)
                val city = worldTerraformCity(s, proposed).copy(buildings = emptyList(), construction = null)
                s.cities.clear(); s.cities += city
                val capture = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, building,
                    worldSchematicCells(building), proposed.terrain)
                s.scheduler.tick()
                failureReason(capture) shouldBe reason
                block.type shouldBe material
                if (material == Material.CHEST) (block.state as Chest).blockInventory.getItem(0) shouldBe ItemStack(Material.DIAMOND, 2)
            }
        }
    }

    test("ore materialization cannot modify a foreign building control") {
        worldScenario(collisionWorld = true) { s ->
            val point = CivPosition(0, 65, 0)
            val building = worldBuilding(CivBox(CivPosition(0, 64, 0), point))
            val occupied = worldBuilding(worldBox(10, 10)).copy(id = UUID.randomUUID(), type = BuildingType.HOUSE,
                phase = BuildingPhase.ACTIVE, control = point)
            val city = worldCity(s.world.uid, occupied).copy(autonomy = CivAutonomy())
            s.cities += city
            s.world.getBlockAt(point.x, point.y, point.z).type = Material.COPPER_ORE
            val capture = s.subject.captureTerraform(city, worldTerrainDraft(building, 65),
                java.util.concurrent.Executor(Runnable::run))
            s.scheduler.tick()
            failureReason(capture) shouldBe "building-overlap"
            s.world.getBlockAt(point.x, point.y, point.z).type shouldBe Material.COPPER_ORE
        }
    }

    test("a forged ore fill remains invalid even when its natural before image is admitted") {
        worldScenario(collisionWorld = true) { s ->
            val fill = CivPlanBlock(CivPosition(0, 64, 0), "minecraft:air", "minecraft:diamond_ore")
            val proposed = worldTerraformPlan(s, listOf(fill))
            val city = worldTerraformCity(s, proposed).copy(buildings = emptyList(), construction = null)
            s.cities.clear(); s.cities += city
            val capture = s.subject.captureAutonomousSite(city.id, city.owner, city.worldId, proposed.building,
                worldCells(proposed.building), proposed.terrain)
            s.scheduler.tick()
            failureReason(capture) shouldBe "invalid-plan"
            s.world.getBlockAt(0, 64, 0).type shouldBe Material.AIR
        }
    }
})

private fun worldTerrainDraft(building: CivBuilding, surfaceY: Int) = CivTerraformDraft(building, listOf(
    CivTerraformColumn(-1, 0, 63, 63, 63, preserve = true),
    CivTerraformColumn(0, 0, 64, 63, surfaceY)), listOf(building.entrance), 64)

private class WorldScenario(val paper: MockBukkitTestRuntime, collisionWorld: Boolean = false, sharedSteps: Int? = null,
    nanoTime: () -> Long = { 0L }) : AutoCloseable {
    val world = if (collisionWorld) CivsWorksiteWorldFixture("civs-world").also(paper.server::addWorld)
        else paper.addSimpleWorld("civs-world")
    val cities = mutableListOf<Settlement>()
    val scheduler = TestTaskScheduler()
    private val tasks = LifecycleTaskScope(scheduler, true)
    val work = sharedSteps?.let { ru.arc.core.BudgetedTaskQueue(tasks, it, 4_000_000L, nanoTime) }
    val subject = CivsWorld(paper.createSimplePlugin("CivsWorldTest"), tasks, nanoTime, nativeWork = work) { cities }
    init {
        for (x in -2..1) for (z in -1..1) world.loadChunk(x, z)
        world.getBlockAt(-1, 63, 0).type = Material.STONE
    }
    override fun close() { subject.close(); work?.close(); tasks.close() }
}

private fun worldScenario(collisionWorld: Boolean = false, action: (WorldScenario) -> Unit) = failOnUnsupportedMockBukkitOperation {
    MockBukkitTestRuntime.open().use { paper -> WorldScenario(paper, collisionWorld).use(action) }
}

/** Pinned MockBukkit needs the existing worksite parser for explicit snow layer counts. */
private fun bankScenario(action: (WorldScenario) -> Unit) = failOnUnsupportedMockBukkitOperation {
    MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { WorldScenario(it, collisionWorld = true).use(action) }
}

/** Same root/barrel/soil heights as the captured native FORESTER column; all cuts have original natural canopy proof. */
private fun ownControlTree(s: WorldScenario): CivPlacementPlan {
    val marker = CivPosition(0, 67, 0)
    val building = worldBuilding(CivBox(CivPosition(0, 66, 0), CivPosition(1, 70, 0))).copy(
        type = BuildingType.FORESTER, anchor = CivPosition(0, 66, 0), entrance = CivPosition(-1, 67, 0),
        control = marker, phase = BuildingPhase.CONSTRUCTING)
    val log = Bukkit.createBlockData("minecraft:birch_log[axis=y]").asString
    val leaves = Bukkit.createBlockData("minecraft:birch_leaves[distance=1,persistent=false,waterlogged=false]").asString
    val cuts = (68..69).map { CivPlanBlock(CivPosition(0, it, 0), log, "minecraft:air") } +
        CivPlanBlock(CivPosition(0, 70, 0), leaves, "minecraft:air")
    val proposal = worldTerraformPlan(s, cuts, building)
    s.cities += worldCity(s.world.uid, building.copy(phase = BuildingPhase.SITE)).copy(
        id = proposal.cityId, autonomy = CivAutonomy())
    for (x in -1..0) s.world.getBlockAt(x, 66, 0).type = Material.DIRT
    val barrel = s.world.getBlockAt(marker.x, marker.y, marker.z).also { it.type = Material.BARREL }
    (barrel.state as Barrel).inventory.setItem(0, ItemStack(Material.DIAMOND, 3))
    (barrel.state as Barrel).inventory.setItem(1, ItemStack(Material.OAK_LOG, 8))
    cuts.forEach { cell -> s.world.getBlockAt(cell.position.x, cell.position.y, cell.position.z).also {
        it.type = Material.matchMaterial(cell.before.substringBefore('['))!!
        it.blockData = Bukkit.createBlockData(cell.before)
    } }
    return proposal
}

private fun controlTreeCells(building: CivBuilding): List<ArcSchematicBlock> = worldSchematicCells(building).map { cell ->
    if (CivPosition(cell.position.x, cell.position.y, cell.position.z) == building.control)
        ArcSchematicBlock(cell.position, "minecraft:structure_void", false, false) else cell
}

private fun controlTreeItems(s: WorldScenario, point: CivPosition): List<ItemStack?> =
    (s.world.getBlockAt(point.x, point.y, point.z).state as Barrel).inventory.contents.map { it?.clone() }

private fun wetGateOrder(s: WorldScenario, cells: List<CivPlanBlock>): Pair<Settlement, CivPlacementPlan> {
    val route = (0..12).map { CivPosition(it, 65, 0) }
    val quarry = worldBuilding(worldBox(13, 14)).copy(type = BuildingType.QUARRY, entrance = route.last())
    val original = worldTerraformPlan(s, cells, quarry)
    val plan = original.copy(terrain = original.terrain!!.copy(route = route))
    val city = worldTerraformCity(s, plan)
    val gate = CivBox(CivPosition(4, 65, -2), CivPosition(8, 65, 2))
    val grid = CivTownGrid(listOf(-64, -20, 20, 64), listOf(-64, -22, 8, 59), emptyList())
    val intent = CivSettlementPlan(1, 1, 72, emptyList(), emptyMap(), emptyList(), listOf(gate),
        listOf(1), grid = grid)
    val hall = worldBuilding(worldBox(-4, -2)).copy(phase = BuildingPhase.ACTIVE, entrance = route.first())
    val active = city.copy(buildings = listOf(hall) + city.buildings, inventory = CivInventory(CivStorageMode.PHYSICAL),
        autonomy = CivAutonomy(plan = intent))
    s.cities[0] = active
    return active to plan
}

private fun worldBox(minX: Int, maxX: Int) = CivBox(CivPosition(minX, 64, 0), CivPosition(maxX, 64, 0))
private fun worldBuilding(box: CivBox) = CivBuilding(UUID.randomUUID(), BuildingType.TOWN_HALL, 1,
    CivPosition(box.min.x, 64, 0), 0, "test", box, CivPosition(-1, 64, 0), BuildingPhase.CONSTRUCTING)
private fun worldCity(worldId: UUID, building: CivBuilding) = Settlement(UUID.randomUUID(), UUID.randomUUID(), "Test",
    worldId, CivPosition(0, 64, 0), 100, "test", Stock(), listOf(building), emptyList())
private fun worldCell(x: Int, y: Int, data: String) = ArcSchematicBlock(ArcSchematicPoint(x, y, 0), data,
    data == "minecraft:air", data == "minecraft:barrier")
private fun worldCells(building: CivBuilding) = (building.bounds.min.x..building.bounds.max.x).map { worldCell(it, 64, "minecraft:air") }
private fun worldSchematicCells(building: CivBuilding) = buildList {
    for (y in building.bounds.min.y..building.bounds.max.y) for (z in building.bounds.min.z..building.bounds.max.z)
        for (x in building.bounds.min.x..building.bounds.max.x) add(ArcSchematicBlock(ArcSchematicPoint(x, y, z), "minecraft:air", true, false))
}
private fun worldTerraformPlan(s: WorldScenario, cells: List<CivPlanBlock>,
    building: CivBuilding = worldBuilding(worldBox(0, 0))): CivPlacementPlan {
    val positions = cells.map { it.position } + building.entrance
    val bounds = CivBox(CivPosition(positions.minOf { it.x }, positions.minOf { it.y }, positions.minOf { it.z }),
        CivPosition(positions.maxOf { it.x }, positions.maxOf { it.y }, positions.maxOf { it.z }))
    val terrain = CivTerraformPlan(bounds, cells, listOf(building.entrance), building.anchor.y,
        cells.count { it.after == "minecraft:air" }, cells.count { it.after != "minecraft:air" })
    return CivPlacementPlan(UUID.randomUUID(), UUID.randomUUID(), s.world.uid, building,
        listOf(CivPlanBlock(building.bounds.min, "minecraft:air", "minecraft:stone")), terrain = terrain)
}
private fun worldTerraformCity(s: WorldScenario, plan: CivPlacementPlan): Settlement {
    val city = worldCity(s.world.uid, plan.building.copy(phase = BuildingPhase.SITE)).copy(id = plan.cityId,
        autonomy = CivAutonomy(), construction = CivConstruction(plan.id, plan.building.id, 1, 1, 0,
            ConstructionPhase.PLACING, Stock(), plannedBuilding = plan.building))
    s.cities += city
    return city
}
private fun worldAccessCity(s: WorldScenario): Settlement {
    val older = worldBuilding(worldBox(-10, -8)).copy(type = BuildingType.HOUSE, phase = BuildingPhase.ACTIVE,
        entrance = CivPosition(0, 64, 0))
    val newer = worldBuilding(worldBox(8, 10)).copy(type = BuildingType.FORESTER, phase = BuildingPhase.ACTIVE,
        entrance = CivPosition(0, 66, 0))
    return worldCity(s.world.uid, older).copy(autonomy = CivAutonomy(), buildings = listOf(older, newer),
        stock = Stock(9, 7, 5)).also(s.cities::add)
}
private fun worldAccessRepair(city: Settlement, standing: CivPosition, cell: CivPlanBlock) =
    CivAutonomousAccessRepair(city.buildings[0].id, city.buildings[1].id, standing, cell)
private fun <T> completed(future: CompletableFuture<T>): T { future.isDone shouldBe true; return future.join() }
private fun rejection(future: CompletableFuture<*>): CivsRejection {
    future.isDone shouldBe true
    return try { future.join(); error("Expected a CivsRejection") } catch (failure: CompletionException) { failure.cause as CivsRejection }
}
private fun failureReason(future: CompletableFuture<*>): String = rejection(future).reason
