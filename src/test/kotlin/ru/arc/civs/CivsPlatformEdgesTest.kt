package ru.arc.civs

import com.google.gson.JsonParser
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Material
import ru.arc.paper.api.ArcSchematicBlock
import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor
import kotlin.math.abs

class CivsPlatformEdgesTest : FunSpec({
    test("a five-block cut steps back into the hillside across the footprint's chunk edge") {
        val slope = PlatformEdgeFixture(raised = false)
        val draft = slope.draft()
        val cells = slope.cells(draft)
        val plan = CivsAutonomousTerraform.materialize(draft, cells)
        val profile = (15..20).map { x -> slope.height(plan, x, 26) }
        profile shouldBe listOf(64, 65, 66, 67, 68, 69)
        for (x in 16..19) {
            val p = CivPosition(x, profile[x - 15], 26)
            plan.blocks.single { it.position == p }.after shouldBe "minecraft:grass_block[snowy=false]"
            val column = plan.blocks.filter { it.position.x == x && it.position.z == p.z }
            column.filter { it.after == "minecraft:air" }.map { it.position.y } shouldBe (69 downTo p.y + 1).toList()
        }
        slope.walkableRoute(plan, cells)
    }

    test("Auto2 steps a snow-covered five or six block bank down to the workshop without disturbing the road") {
        val slope = PlatformEdgeFixture(raised = false)
        val cap = CivPosition(16, 70, 26)
        for (height in 69..70) {
            val surface = slope.surface.copy(columns = slope.surface.columns +
                (civsTerrainKey(16, 26) to CivTerrainSurfaceColumn(height, true)))
            val draft = slope.draft(surface)
            val cells = slope.cells(draft).mapValues { (p, cell) ->
                val y = if (p.x == 16) height else 69
                when {
                    p.z != 26 || p.x !in 16..19 -> cell
                    p.y == y + 1 -> cell.copy(data = "minecraft:snow[layers=1]", solid = false)
                    p.y == y -> cell.copy(data = "minecraft:grass_block[snowy=true]", solid = true, passable = false)
                    else -> cell
                }
            }
            val plan = CivsAutonomousTerraform.materialize(draft, cells)
            val rim = plan.blocks.filter { it.position.x == cap.x && it.position.z == cap.z }
            rim.map { it.position.y } shouldBe (height + 1 downTo 65).toList()
            rim.first().before shouldBe "minecraft:snow[layers=1]"
            rim.dropLast(1).all { it.after == "minecraft:air" } shouldBe true
            rim.last().after shouldBe "minecraft:grass_block[snowy=false]"
            (15..20).map { x -> slope.height(plan, x, 26) } shouldBe listOf(64, 65, 66, 67, 68, 69)
            val edge = requireNotNull(plan.platformEdgeCells)
            plan.blocks.filter { it.position in edge }.all {
                CivsAutonomousTerraform.validPlatformEdgeCell(slope.building, it, false, route = draft.route)
            } shouldBe true
            slope.walkableRoute(plan, cells)
        }
    }

    test("Auto2 finishes the sixth step of a snowy ridge and lets the courtyard meet the stair flight") {
        val fixture = Auto2EdgeFixture()
        val slope = fixture.slope
        val route = fixture.route
        val site = fixture.site
        val terrain = fixture.terrain
        val draft = fixture.survey()
        val cells = slope.cells(draft, terrain, snowy = true)
        val plan = CivsAutonomousTerraform.materialize(draft, cells)
        val edge = requireNotNull(plan.platformEdgeCells)
        val steps = plan.blocks.filter { it.position in edge && it.after == CivsEntrancePath.GRASS }
            .associate { civsTerrainKey(it.position.x, it.position.z) to it.position.y }
        for (x in 12727..12730) {
            val heights = listOf(62) + (13019 downTo 13013).map { z ->
                steps[civsTerrainKey(x, z)] ?: requireNotNull(terrain.at(x, z)).groundY
            }
            heights.zipWithNext().all { (a, b) -> b - a in 0..1 } shouldBe true
            heights.last() shouldBe 68
        }
        for (x in 12738..12741) steps[civsTerrainKey(x, 13019)] shouldBe 63
        val ribbon = CivsAutonomousTerraform.roadProfile(route)
        for (c in draft.columns) ribbon[civsTerrainKey(c.x, c.z)]?.let { c.groundY shouldBe it.y }
        edge.none { civsTerrainKey(it.x, it.z) in ribbon } shouldBe true
        plan.blocks.filter { it.position in edge }.all {
            CivsAutonomousTerraform.validPlatformEdgeCell(site, it, false, route = route)
        } shouldBe true
        val outer = CivPosition(12730, 69, 13014)
        val snow = plan.blocks.single { it.position == outer }
        snow.before shouldBe "minecraft:snow[layers=1]"
        for (p in listOf(outer.copy(z = 13013), outer.copy(y = 70)))
            CivsAutonomousTerraform.validPlatformEdgeCell(site, snow.copy(position = p), false, route = route) shouldBe false
        val occupied = cells + (outer to cells.getValue(outer).copy(safe = false))
        CivsAutonomousTerraform.materialize(draft, occupied).blocks.none {
            it.position.x == outer.x && it.position.z == outer.z
        } shouldBe true
        val paid = setOf(civsTerrainKey(12740, 13019), civsTerrainKey(outer.x, outer.z))
        fixture.survey(paid).columns.none { civsTerrainKey(it.x, it.z) in paid } shouldBe true
    }

    test("Auto2 respects unpaid garden floors on the inner and outer bands of a snowy platform") {
        val scene = Auto2EdgeFixture()
        val garden = CivsSettlementPlans.at(CivsHallGarden.template, CivPosition(12723, 65, 13014), 0)
        val original = scene.route.dropLast(2) + (12735 downTo 12723).map { x ->
            CivPosition(x, (12797 - x).coerceIn(63, 66), 13017)
        } + (13016 downTo 13014).map { z -> garden.entrance.copy(z = z) }
        val plots = listOf(scene.hall, scene.site, garden).map { CivSettlementPlot(it, it.bounds) }
        val gate = CivBox(CivPosition(12748, 65, 13041), CivPosition(12750, 70, 13043))
        fun journal(arm: List<CivPosition>, other: List<CivPosition> = emptyList(),
            surface: CivTerrainSurface = scene.terrain): Map<Long, List<CivPlanBlock>> {
            val routes = mapOf(scene.site.id.toString() to scene.route, garden.id.toString() to arm) +
                if (other.isEmpty()) emptyMap() else mapOf(UUID(417, 3).toString() to other)
            val plan = CivSettlementPlan(1, 1, 32, plots, routes, emptyList(), listOf(gate), listOf(0))
            val city = scene.city.copy(inventory = CivInventory(CivStorageMode.PHYSICAL),
                autonomy = CivAutonomy(plan = plan, layoutHalfWidth = plan.halfWidth))
            CivsSettlementPlans.current(city) shouldBe plan
            val draft = CivsAutonomousTerraform.draft(city, CivTerraformOption(scene.site, 0), surface,
                reservedRoute = scene.route)
            val cells = scene.slope.cells(draft, surface, snowy = true)
            val terrain = CivsAutonomousTerraform.materialize(draft, cells)
            return terrain.blocks.groupBy { civsTerrainKey(it.position.x, it.position.z) }
        }
        val graded = journal(original)
        for (x in 12727..12729) graded.getValue(civsTerrainKey(x, 13017))
            .single { it.after == CivsEntrancePath.GRASS }.position.y shouldBe 65
        val higher = journal(original.map { if (it.x in 12727..12729 && it.z == 13017) it.copy(y = 67) else it })
        for (x in 12727..12729) higher[civsTerrainKey(x, 13017)] shouldBe null
        val turned = original.takeWhile { it.x > 12733 } + (13017 downTo 13014).map { z ->
            CivPosition(12733, 13081 - z, z)
        } + (12732 downTo 12723).map { x -> CivPosition(x, when (x) {
            12732, 12729 -> 68
            12731, 12730 -> 69
            12728 -> 67
            else -> 66
        }, 13014) }
        journal(turned)[civsTerrainKey(12730, 13014)] shouldBe null
        val shared = original.single { it.x == 12728 }
        journal(original, listOf(shared))[civsTerrainKey(shared.x, shared.z)] shouldBe null

        // Shave a single lip above the future path, never undercut it or borrow a shared reservation.
        val key = civsTerrainKey(shared.x, shared.z)
        val lip = scene.terrain.copy(columns = scene.terrain.columns + (key to CivTerrainSurfaceColumn(66, true)))
        for (depth in 1..2) {
            val arm = original.map { p ->
                val rise = kotlin.math.abs(p.x - shared.x)
                if (p.z == shared.z && rise < depth) p.copy(y = 66 - depth + rise) else p
            }
            val edits = journal(arm, surface = lip).getValue(key)
            edits.associate { it.position.y to it.after } shouldBe mapOf(
                67 to "minecraft:air", 66 to "minecraft:air", 65 to CivsEntrancePath.GRASS)
            journal(arm, listOf(arm.single { it.x == shared.x }), lip)[key] shouldBe null
            journal(arm)[key] shouldBe null // Deeper cut than one block.
        }
    }

    test("Auto2 steps through one observed dry pocket below bare or snowy turf without claiming the pocket") {
        val fixture = Auto2EdgeFixture()
        val x = 12725
        val z = 13017
        val terrain = fixture.terrain.copy(columns = fixture.terrain.columns +
            (13016..13017).associate { civsTerrainKey(x, it) to CivTerrainSurfaceColumn(68, true) })
        val draft = CivsAutonomousTerraform.draft(fixture.city, CivTerraformOption(fixture.site, 0), terrain,
            reservedRoute = fixture.route)
        val cells = fixture.slope.cells(draft, terrain, snowy = true)
        val pocket = CivPosition(x, 67, z)
        val dry = cells.getValue(pocket).copy(data = "minecraft:air", solid = false, passable = true)
        val sample = cells + (pocket to dry) + (pocket.copy(z = z - 1) to dry.copy(position = pocket.copy(z = z - 1)))
        fun cuts(extra: Map<CivPosition, CivTerraformCell>) = CivsAutonomousTerraform.materialize(draft, sample + extra)
            .blocks.filter { it.position.x == x && it.position.z in z - 1..z }
        val grades = cuts(emptyMap())
        grades.filter { it.position.z == z }.map { it.position.y } shouldBe listOf(69, 68, 66, 65)
        grades.filter { it.position.z == z - 1 }.map { it.position.y } shouldBe listOf(69, 68, 66)
        grades.any { it.position.y == 67 } shouldBe false
        val bare = fixture.slope.cells(draft, terrain) + mapOf(pocket to dry, pocket.copy(z = z - 1) to
            dry.copy(position = pocket.copy(z = z - 1)))
        val uncovered = CivsAutonomousTerraform.materialize(draft, bare).blocks.filter { it.position.x == x && it.position.z in z - 1..z }
        uncovered.filter { it.position.z == z }.map { it.position.y } shouldBe listOf(68, 66, 65)
        uncovered.filter { it.position.z == z - 1 }.map { it.position.y } shouldBe listOf(68, 66)
        val cap = pocket.copy(y = 68)
        val solid = bare.getValue(cap)
        for (kind in listOf("minecraft:dirt", "minecraft:grass_block[snowy=true]", "minecraft:oak_planks")) {
            val altered = bare + (cap to solid.copy(data = kind))
            CivsAutonomousTerraform.materialize(draft, altered).blocks.filter { it.position.x == x && it.position.z in z - 1..z } shouldBe emptyList()
        }
        for (blocked in listOf(dry.copy(safe = false), dry.copy(data = "minecraft:water"),
            dry.copy(data = "minecraft:barrel"), dry.copy(data = "minecraft:cave_air")))
            cuts(mapOf(pocket to blocked)) shouldBe emptyList()
        val under = pocket.copy(y = 66)
        cuts(mapOf(under to cells.getValue(under).copy(data = "minecraft:barrel"))) shouldBe emptyList()
        // The pre-existing continuous air gap at the base still uses the original ledge rule.
        cuts(mapOf(under to dry.copy(position = under))).filter { it.position.z == z }.map { it.position.y } shouldBe
            listOf(69, 68, 65)
        val above = pocket.copy(y = 68)
        cuts(mapOf(above to cells.getValue(above).copy(data = "minecraft:oak_planks"))) shouldBe emptyList()
    }

    test("a natural cover must be a single layer directly on the signed bank") {
        val slope = PlatformEdgeFixture(raised = false)
        val draft = slope.draft()
        val cells = slope.cells(draft)
        val p = CivPosition(16, 70, 26)
        val cell = cells.getValue(p)
        fun cuts(before: String, allowed: Boolean = true): List<CivPlanBlock> {
            val sample = cells + (p to cell.copy(data = before, safe = allowed))
            return CivsAutonomousTerraform.materialize(draft, sample).blocks.filter {
                it.position.x >= p.x && it.position.z == p.z
            }
        }
        for (kind in listOf("minecraft:snow[layers=1]", "minecraft:short_grass", "minecraft:fern")) {
            val cut = cuts(kind).single { it.position == p }
            cut shouldBe CivPlanBlock(p, kind, "minecraft:air")
            cuts(kind, allowed = false) shouldBe emptyList()
            for (dy in listOf(-4, 2, 20)) {
                CivsAutonomousTerraform.validPlatformEdgeCell(slope.building, cut.copy(position = p.copy(y = p.y + dy)),
                    false, route = draft.route) shouldBe false
            }
        }
        for (kind in listOf("snow[layers=2]", "snow_block", "spruce_leaves", "barrel", "lantern", "water", "tall_grass"))
            cuts("minecraft:$kind") shouldBe emptyList()
    }

    test("a new cover cannot claim the level of a historical straight bank past a shelf") {
        val slope = PlatformEdgeFixture(raised = false)
        val p = CivPosition(19, 74, 20)
        CivsSlopeContour.distance(slope.building.bounds, p.x, p.z) shouldBe 3
        val cut = CivPlanBlock(p, "minecraft:snow[layers=1]", "minecraft:air")
        val fill = CivPlanBlock(p.copy(y = 60), "minecraft:short_grass", "minecraft:grass_block[snowy=false]")
        val route = slope.draft().route
        for (c in listOf(cut, fill))
            CivsAutonomousTerraform.validPlatformEdgeCell(slope.building, c, false, route = route) shouldBe false
    }

    test("a raised hut keeps a one-step escape from a frozen inlet without replacing ice or water") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
                val world = CivsWorksiteWorldFixture("doorstep").also(paper.server::addWorld)
                val slope = PlatformEdgeFixture(raised = false, worldId = world.uid)
                val ledge = CivPosition(12, 63, 18)
                val lane = ledge.copy(x = 11)
                val pad = ledge.copy(z = 19)
                val low = listOf(ledge, lane, pad, ledge.copy(x = 13)).associate {
                    civsTerrainKey(it.x, it.z) to CivTerrainSurfaceColumn(62, true)
                }
                val surface = slope.surface.copy(columns = slope.surface.columns + low)
                val draft = slope.draft(surface).copy(finishStreet = true)
                fun block(p: CivPosition) = world.getBlockAt(p.x, p.y, p.z)
                for (x in -1..1) for (z in -1..2) world.loadChunk(x, z)
                for ((p, cell) in slope.cells(draft, surface)) if (p.y >= 61)
                    block(p).setBlockData(Bukkit.createBlockData(cell.data), false)
                val base = block(ledge.copy(y = 62))
                val water = block(ledge.copy(y = 61))
                base.type = Material.ICE
                water.type = Material.WATER
                block(ledge.copy(x = 13, y = 62)).type = Material.ICE
                val scheduler = TestTaskScheduler()
                val direct = Executor(Runnable::run)
                var live = slope.city
                LifecycleTaskScope(scheduler, true).use { tasks ->
                    CivsWorld(paper.createSimplePlugin("Doorstep"), tasks, { 0L }) { listOf(live) }.use { access ->
                        fun <T> await(f: CompletableFuture<T>): T {
                            repeat(200) { if (!f.isDone) scheduler.tick() }
                            check(f.isDone)
                            return f.join()
                        }
                        fun capture(d: CivTerraformDraft = draft) = await(access.captureTerraform(live, d, direct))
                        fun missing() = capture().blocks.none { it.position == ledge }
                        block(pad).type = Material.STONE
                        missing() shouldBe true
                        block(pad).type = Material.AIR
                        block(lane).type = Material.STONE
                        missing() shouldBe true
                        block(lane).type = Material.AIR
                        base.type = Material.WATER
                        missing() shouldBe true
                        base.type = Material.ICE
                        block(ledge.copy(y = 64)).type = Material.CAVE_AIR
                        missing() shouldBe true
                        block(ledge.copy(y = 64)).type = Material.AIR
                        val reserved = slope.draft(surface, reservedShoulders = setOf(civsTerrainKey(12, 18)))
                        capture(reserved.copy(finishStreet = true)).blocks.none { it.position == ledge } shouldBe true
                        val plan = capture()
                        plan.blocks.filter { it.position.z == 18 && it.position.x in 12..13 } shouldBe
                            listOf(CivPlanBlock(ledge, "minecraft:air", CivsEntrancePath.GRASS))
                        (ledge in plan.platformEdgeCells.orEmpty()) shouldBe true
                        val accepted = await(access.captureAutonomousSite(live.id, live.owner, world.uid,
                            slope.building, platformSchematic(slope.building), plan))
                        val root = Files.createTempDirectory("civs-doorstep-")
                        try {
                            CivsStore(root, direct).use { it.savePlan(accepted).join() }
                            val restored = CivsStore(root, direct).use { requireNotNull(it.loadPlan(accepted.id).join()) }
                            restored shouldBe accepted
                            live = live.copy(buildings = live.buildings + slope.building.copy(phase = BuildingPhase.SITE),
                                construction = CivConstruction(restored.id, restored.building.id, 1, 1, 0,
                                    ConstructionPhase.PLACING, Stock(), plannedBuilding = restored.building))
                            val blocks = requireNotNull(restored.terrain).blocks
                            val index = blocks.indexOfFirst { it.position == ledge }
                            fun apply() = await(access.applyTerraform(restored, live.owner, listOf(blocks[index]), index, { true }, {}))
                            for (p in listOf(pad, lane, pad.copy(y = 64), lane.copy(y = 64))) {
                                val fill = blocks.take(index).single { it.position == p }
                                block(p).setBlockData(Bukkit.createBlockData(fill.after), false)
                            }
                            for ((p, material) in listOf(ledge to Material.BARREL, pad to Material.AIR,
                                lane to Material.BRICKS, ledge.copy(y = 62) to Material.WATER, ledge.copy(y = 64) to Material.STONE)) {
                                val prior = block(p).blockData
                                block(p).type = material
                                shouldThrow<CompletionException> { apply() }
                                block(p).type shouldBe material
                                block(p).type = prior.material
                                block(p).setBlockData(prior, false)
                                block(ledge).type shouldBe Material.AIR
                            }
                            apply()
                            apply()
                            block(ledge).type shouldBe Material.GRASS_BLOCK
                            base.type shouldBe Material.ICE
                            water.type shouldBe Material.WATER
                        } finally {
                            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
                        }
                    }
                }
            }
        }
    }

    test("a raised new plot feathers soil over the exposed base across the same boundary") {
        val slope = PlatformEdgeFixture(raised = true)
        val draft = slope.draft()
        val cells = slope.cells(draft)
        val plan = CivsAutonomousTerraform.materialize(draft, cells)
        (15..18).map { x -> slope.height(plan, x, 26) } shouldBe listOf(67, 66, 65, 64)
        plan.blocks.filter { it.position.x in 16..17 && it.position.z == 26 }.map { it.after } shouldBe
            listOf("minecraft:dirt", "minecraft:grass_block[snowy=false]", "minecraft:grass_block[snowy=false]")
        slope.walkableRoute(plan, cells)
    }

    test("reserved, occupied and obstructed columns leave no detached cuts past the obstacle") {
        val slope = PlatformEdgeFixture(raised = false)
        val reserved = civsTerrainKey(16, 23)
        val protected = CivPosition(16, 69, 24)
        val lowCanopy = civsTerrainKey(16, 27)
        val highCanopy = civsTerrainKey(16, 26)
        val surface = slope.surface.copy(columns = slope.surface.columns + mapOf(
            lowCanopy to CivTerrainSurfaceColumn(69, true, topY = 71),
            highCanopy to CivTerrainSurfaceColumn(69, true, topY = 74),
        ))
        val draft = slope.draft(surface, reservedShoulders = setOf(reserved), obstacles = listOf(CivBox(protected, protected)))
        val ordinary = CivPosition(16, 68, 25)
        val changed = CivPosition(16, 68, 28)
        val lowLeaf = CivPosition(16, 71, 27)
        val highLeaf = CivPosition(16, 74, 26)
        val unsafe = slope.cells(draft).mapValues { (p, cell) -> when (p) {
            ordinary -> cell.copy(safe = false)
            changed -> cell.copy(data = "minecraft:oak_planks")
            lowLeaf -> cell.copy(data = "minecraft:oak_leaves", passable = false)
            else -> cell
        } } + (highLeaf to CivTerraformCell(highLeaf, "minecraft:oak_leaves", true, false, false))
        val plan = CivsAutonomousTerraform.materialize(draft, unsafe)
        plan.blocks.none { it.position.x >= 16 && it.position.z in setOf(23, 24, 25, 27, 28) } shouldBe true
        plan.blocks.none { it.position == highLeaf } shouldBe true
        (15..20).map { x -> slope.height(plan, x, 26) } shouldBe listOf(64, 65, 66, 67, 68, 69)
        slope.walkableRoute(plan, unsafe)
    }

    test("a farm gets its first shoulders again after the autonomous design is queued as a SITE") {
        val slope = PlatformEdgeFixture(raised = false)
        val farm = slope.building.copy(type = BuildingType.FARM)
        val queued = slope.city.copy(buildings = slope.city.buildings + farm.copy(phase = BuildingPhase.SITE),
            constructionQueue = listOf(farm.id))
        for (city in listOf(slope.city, queued)) {
            val draft = slope.draft(city = city, target = farm)
            val cells = slope.cells(draft)
            val plan = CivsAutonomousTerraform.materialize(draft, cells)
            (15..20).map { x -> slope.height(plan, x, 26) } shouldBe listOf(64, 65, 66, 67, 68, 69)
            slope.walkableRoute(plan, cells)
        }
        for (ineligible in listOf(queued.copy(constructionQueue = null), queued.copy(buildings = slope.city.buildings +
            farm.copy(phase = BuildingPhase.ACTIVE)))) {
            val draft = slope.draft(city = ineligible, target = farm)
            draft.columns.none { it.platformShoulderFrom != null } shouldBe true
        }
    }

    test("a farm terrace leaves room for its recognized exterior field and irrigation rim") {
        val slope = PlatformEdgeFixture(raised = false)
        val farm = slope.building.copy(type = BuildingType.FARM, rotation = 90,
            schematicId = "civs/v2/nordic/agriculture-horticulture-farmer/c0ad265fc22f522f22f9/level1")
        val field = checkNotNull(CivsFarmFields.bounds(farm))
        val draft = slope.draft(target = farm)
        val cells = slope.cells(draft)
        val terrain = CivsAutonomousTerraform.materialize(draft, cells)
        field.min.x shouldBe 17
        field.min.z shouldBe 29
        (15..20).map { x -> slope.height(terrain, x, 26) } shouldBe listOf(64, 65, 66, 67, 68, 69)
        (15..20).map { x -> slope.height(terrain, x, 29) } shouldBe listOf(64, 69, 69, 69, 69, 69)
    }

    for (snow in listOf(false, true)) test("native capture verifies the pocket across batches and restarts, snow=$snow") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
                val world = CivsWorksiteWorldFixture("platform-edge").also(paper.server::addWorld)
                val slope = PlatformEdgeFixture(raised = false, worldId = world.uid)
                val draft = slope.draft()
                world.loadChunk(0, -1)
                world.loadChunk(0, 0)
                world.loadChunk(0, 1)
                for (column in draft.columns.filter { it.platformShoulderFrom == null }) {
                    val top = slope.nativeHeight(column.x, column.z)
                    for (y in 64..top) world.getBlockAt(column.x, y, column.z).type =
                        if (y == top) Material.GRASS_BLOCK else Material.DIRT
                }
                check(!world.isChunkLoaded(1, 1))
                val scheduler = TestTaskScheduler()
                var live = slope.city
                LifecycleTaskScope(scheduler, true).use { tasks ->
                    CivsWorld(paper.createSimplePlugin("CivsPlatformEdges"), tasks, { 0L }) { listOf(live) }.use { access ->
                        fun <T> await(future: CompletableFuture<T>): T {
                            repeat(200) { if (!future.isDone) scheduler.tick() }
                            check(future.isDone)
                            return future.join()
                        }
                        fun capture() = await(access.captureTerraform(slope.city, draft, Executor(Runnable::run)))
                        val absent = capture()
                        (15..17).map { x -> slope.height(absent, x, 26) } shouldBe listOf(64, 69, 69)
                        world.loadChunk(1, 1)
                        for (column in draft.columns.filter { it.platformShoulderFrom != null && it.x >= 16 }) {
                            val top = slope.nativeHeight(column.x, column.z)
                            for (y in 64..top) world.getBlockAt(column.x, y, column.z).type =
                                if (y == top) Material.GRASS_BLOCK else Material.DIRT
                        }
                        val container = world.getBlockAt(16, 68, 25).also { it.type = Material.CHEST }
                        val gap = world.getBlockAt(16, 68, 27).also { it.type = Material.AIR }
                        if (snow) {
                            world.getBlockAt(16, 69, 27).setBlockData(Bukkit.createBlockData("minecraft:grass_block[snowy=true]"), false)
                            world.getBlockAt(16, 70, 27).setBlockData(Bukkit.createBlockData("minecraft:snow[layers=1]"), false)
                        }
                        val present = capture()
                        container.type shouldBe Material.CHEST
                        present.blocks.none { it.position.x >= 16 && it.position.z == 25 } shouldBe true
                        (15..20).map { x -> slope.height(present, x, 26) } shouldBe listOf(64, 65, 66, 67, 68, 69)

                        val target = world.getBlockAt(16, 68, 26)
                        val position = CivPosition(target.x, target.y, target.z)
                        val above = world.getBlockAt(target.x, target.y + 1, target.z)
                        val schematic = platformSchematic(slope.building)
                        fun accept() = await(access.captureAutonomousSite(slope.city.id, slope.city.owner, world.uid,
                            slope.building, schematic, present))
                        container.type = Material.WATER
                        val flooded = capture()
                        flooded.blocks.none { it.position == position } shouldBe true
                        runCatching { accept() }.exceptionOrNull()?.let(CivsDiagnostics::rejection)?.reason shouldBe
                            "platform-edge-obstructed"
                        container.type = Material.DIRT
                        target.type = Material.BRICKS
                        runCatching { accept() }.exceptionOrNull()?.let(CivsDiagnostics::rejection)?.reason shouldBe "world-changed"
                        target.type = Material.DIRT
                        val accepted = accept()
                        live = slope.city.copy(buildings = slope.city.buildings + slope.building.copy(phase = BuildingPhase.SITE),
                            construction = CivConstruction(accepted.id, accepted.building.id, 1, 1, 0, ConstructionPhase.PLACING,
                                Stock(), plannedBuilding = accepted.building))
                        // An untouched pocket must still be empty after a cold read and at both cut cursors.
                        val root = Files.createTempDirectory("civs-edge-pocket-")
                        try {
                            val direct = Executor(Runnable::run)
                            CivsStore(root, direct).use { it.savePlan(accepted).join() }
                            val restored = CivsStore(root, direct).use { requireNotNull(it.loadPlan(accepted.id).join()) }
                            restored shouldBe accepted
                            val column = requireNotNull(restored.terrain).blocks.withIndex().filter {
                                it.value.position.x == gap.x && it.value.position.z == gap.z
                            }
                            column.map { it.value.position.y } shouldBe
                                (if (snow) listOf(70, 69, 67, 66, 65) else listOf(69, 67, 66, 65))
                            for ((start, entry) in column) {
                                val soil = world.getBlockAt(gap.x, entry.position.y, gap.z)
                                for (type in listOf(Material.BARREL, Material.STONE, Material.WATER, Material.CAVE_AIR)) {
                                    gap.type = type
                                    val error = shouldThrow<CompletionException> {
                                        await(access.applyTerraform(restored, live.owner, listOf(entry), start, { true }, {}))
                                    }
                                    CivsDiagnostics.rejection(error)?.reason shouldBe "platform-edge-obstructed"
                                    gap.type shouldBe type
                                    soil.blockData.asString shouldBe entry.before
                                }
                                gap.type = Material.AIR
                                await(access.applyTerraform(restored, live.owner, listOf(entry), start, { true }, {}))
                                soil.blockData.asString shouldBe entry.after
                            }
                        } finally {
                            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
                        }
                        val index = requireNotNull(accepted.terrain).blocks.indexOfFirst { it.position == position }
                        val entry = requireNotNull(accepted.terrain).blocks[index]
                        fun apply() = runCatching { await(access.applyTerraform(accepted, live.owner, listOf(entry), index, { true }, {})) }
                            .exceptionOrNull()?.let(CivsDiagnostics::rejection)?.reason
                        // The higher cell in this column is an earlier journal entry.
                        above.type = Material.AIR
                        for (replacement in listOf(Material.BRICKS, Material.DIAMOND_BLOCK, Material.WATER, Material.LAVA)) {
                            target.type = replacement
                            apply() shouldBe "world-changed"
                            target.type shouldBe replacement
                        }
                        target.type = Material.DIRT
                        for (attachment in listOf(Material.WATER, Material.LAVA, Material.LADDER, Material.WALL_TORCH)) {
                            container.type = attachment
                            apply() shouldBe "platform-edge-obstructed"
                            target.type shouldBe Material.DIRT
                            container.type shouldBe attachment
                        }
                        container.setBlockData(Bukkit.createBlockData("minecraft:oak_stairs[waterlogged=true]"), false)
                        apply() shouldBe "platform-edge-obstructed"
                        target.type shouldBe Material.DIRT
                        container.type = Material.DIRT
                        above.type = Material.GRAVEL
                        apply() shouldBe "platform-edge-obstructed"
                        above.type shouldBe Material.GRAVEL
                        target.type shouldBe Material.DIRT
                        above.type = Material.AIR
                        // Ordinary snow on the neighbouring ground does not hang from the cut face.
                        container.type = Material.SNOW
                        apply() shouldBe null
                        target.type shouldBe Material.AIR
                        container.type = Material.WATER
                        apply() shouldBe null
                        target.type shouldBe Material.AIR
                    }
                }
            }
        }
    }
})

class CivsPlatformEdgePlanStoreTest : FunSpec({
    test("a farm terrace is surveyed with its side field and saved against the smaller authored building") {
        val slope = PlatformEdgeFixture(raised = false)
        val farm = slope.building.copy(type = BuildingType.FARM, schematicId = "fixture/side-field")
        val site = JsonParser.parseString("""{
            "type":"FARM","level":1,"schematicId":"fixture/side-field","entrance":[0,1,0],
            "schematicBounds":{"min":[-5,-2,-12],"max":[2,10,-1]},
            "farm":{"soilCells":[[-9,0,-6],[-13,0,-8]],"irrigationCells":[[-12,0,-7]]}
        }""").asJsonObject
        val root = Files.createTempDirectory("civs-farm-terrace-")
        CivsWorksiteLayouts.installCatalog(mapOf(farm.schematicId to site))
        try {
            val parcel = farm.copy(bounds = CivsAutonomousGeometry.futureBounds(slope.city, farm))
            farm.bounds.max.x shouldBe 15
            parcel.bounds.max.x shouldBe 23
            val plan = slope.captureFarm(farm, slope.draft(target = parcel))
            val terrain = requireNotNull(plan.terrain)
            val edges = requireNotNull(terrain.platformEdgeCells)
            val cut = CivPosition(24, 65, 21)
            (cut in edges) shouldBe true
            edges.none { it.x in 18..24 && it.z in 23..27 } shouldBe true
            val direct = Executor(Runnable::run)
            CivsStore(root, direct).use { writer ->
                writer.savePlan(plan).join().terrain shouldBe terrain
                // A corner must follow its own grade. The irrigation buffer stays protected.
                for (p in listOf(cut.copy(y = 64), cut.copy(z = 18, y = 66), cut.copy(z = 25))) {
                    val altered = terrain.copy(platformEdgeCells = edges - cut + p,
                        blocks = terrain.blocks.map { if (it.position == cut) it.copy(position = p) else it })
                    shouldThrow<CompletionException> { writer.savePlan(plan.copy(id = UUID.randomUUID(), terrain = altered)).join() }
                }
                shouldThrow<CompletionException> {
                    writer.savePlan(plan.copy(id = UUID.randomUUID(), building = farm.copy(schematicId = "fixture/unknown"))).join()
                }
            }
            CivsStore(root, direct).use { restarted -> restarted.loadPlan(plan.id).join()?.terrain shouldBe terrain }
        } finally {
            CivsWorksiteLayouts.installCatalog(emptyMap())
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    test("safety markers are detached, survive restart and remain optional for previous plans") {
        val slope = PlatformEdgeFixture(raised = false)
        val draft = slope.draft()
        val terrain = CivsAutonomousTerraform.materialize(draft, slope.cells(draft))
        val tags = requireNotNull(terrain.platformEdgeCells).toMutableSet()
        val expected = tags.toSet()
        val plan = CivPlacementPlan(UUID.randomUUID(), slope.city.id, slope.city.worldId, slope.building,
            listOf(CivPlanBlock(slope.building.bounds.min, "minecraft:air", "minecraft:stone")), "a".repeat(64),
            terrain.copy(platformEdgeCells = tags))
        val old = plan.copy(id = UUID.randomUUID(), terrain = terrain.copy(platformEdgeCells = null))
        val root = Files.createTempDirectory("civs-edge-plan-")
        try {
            CivsStore(root, Executor(Runnable::run)).use { writer ->
                writer.savePlan(old).join()
                val accepted = writer.savePlan(plan).join()
                tags.clear()
                accepted.terrain?.platformEdgeCells shouldBe expected
                writer.loadPlan(plan.id).join()?.terrain?.platformEdgeCells shouldBe expected
                shouldThrow<CompletionException> {
                    writer.savePlan(plan.copy(id = UUID.randomUUID(), terrain = terrain.copy(
                        platformEdgeCells = expected + slope.building.bounds.min))).join()
                }
            }
            CivsStore(root, Executor(Runnable::run)).use { restarted ->
                restarted.loadPlan(plan.id).join()?.terrain?.platformEdgeCells shouldBe expected
                restarted.loadPlan(old.id).join()?.terrain shouldBe old.terrain
            }
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
})

private fun platformSchematic(building: CivBuilding) = buildList {
    val a = building.bounds.min
    val b = building.bounds.max
    for (y in a.y..b.y) for (z in a.z..b.z) for (x in a.x..b.x) {
        val preserve = CivPosition(x, y, z) != a
        add(ArcSchematicBlock(ArcSchematicPoint(x, y, z),
            if (preserve) "minecraft:barrier" else "minecraft:stone", false, preserve))
    }
}

private fun PlatformEdgeFixture.captureFarm(farm: CivBuilding, draft: CivTerraformDraft) =
    failOnUnsupportedMockBukkitOperation {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            val world = CivsWorksiteWorldFixture("farm-terrace").also(paper.server::addWorld)
            val live = city.copy(worldId = world.uid)
            for (x in 0..1) for (z in -1..2) world.loadChunk(x, z)
            for (column in draft.columns) {
                val top = nativeHeight(column.x, column.z)
                for (y in 64..top) world.getBlockAt(column.x, y, column.z).type =
                    if (y == top) Material.GRASS_BLOCK else Material.DIRT
            }
            val scheduler = TestTaskScheduler()
            fun <T> await(future: CompletableFuture<T>): T {
                repeat(200) { if (!future.isDone) scheduler.tick() }
                check(future.isDone)
                return future.join()
            }
            LifecycleTaskScope(scheduler, true).use { tasks ->
                CivsWorld(paper.createSimplePlugin("FarmTerrace"), tasks, { 0L }) { listOf(live) }.use { access ->
                    val survey = await(access.captureTerraform(live, draft, Executor(Runnable::run)))
                    await(access.captureAutonomousSite(live.id, live.owner, live.worldId, farm, platformSchematic(farm), survey))
                        .copy(capturedSha256 = "a".repeat(64))
                }
            }
        }
    }

private class Auto2EdgeFixture {
    val slope = PlatformEdgeFixture(raised = false)
    val hall = slope.city.buildings.single().copy(anchor = CivPosition(12749, 67, 13009),
        bounds = CivBox(CivPosition(12729, 63, 12991), CivPosition(12752, 89, 13008)),
        entrance = CivPosition(12749, 68, 13009))
    val site = slope.building.copy(anchor = CivPosition(12736, 62, 13019),
        bounds = CivBox(CivPosition(12723, 57, 13020), CivPosition(12741, 79, 13038)),
        entrance = CivPosition(12736, 63, 13019))
    val city = slope.city.copy(center = hall.anchor, buildings = listOf(hall, site.copy(phase = BuildingPhase.SITE)),
        constructionQueue = listOf(site.id))
    val route = (13009..13017).map { z -> CivPosition(12749, (13080 - z).coerceIn(66, 68), z) } +
        (12748 downTo 12736).map { x -> CivPosition(x, (x - 12675).coerceIn(63, 66), 13017) } +
        listOf(site.entrance.copy(z = 13018), site.entrance)
    val terrain = CivTerrainSurface(-64, 320, buildMap {
        for (x in 12715..12754) for (z in 13007..13045) {
            val y = when {
                x in 12727..12730 && z in 13013..13018 -> 68
                x in 12738..12739 -> 66
                x in 12740..12741 -> 65
                x == 12742 -> 64
                else -> 67
            }
            put(civsTerrainKey(x, z), CivTerrainSurfaceColumn(y, true))
        }
    })
    fun survey(paid: Set<Long> = emptySet()) = CivsAutonomousTerraform.draft(city, CivTerraformOption(site, 0),
        terrain, reservedRoute = route, protectedRoadColumns = paid)
}

private class PlatformEdgeFixture(val raised: Boolean, worldId: UUID = UUID(389, 1)) {
    private val grade = if (raised) 67 else 64
    private val hall = CivBuilding(UUID(389, 2), BuildingType.TOWN_HALL, 1, CivPosition(10, 64, -2), 0, "test",
        CivBox(CivPosition(8, 64, -5), CivPosition(12, 72, -1)), CivPosition(10, 65, 0), BuildingPhase.ACTIVE)
    val building = CivBuilding(UUID(389, 3), BuildingType.BUILDER_HUT, 1, CivPosition(10, grade, 18), 180, "test",
        CivBox(CivPosition(8, grade - 2, 19), CivPosition(15, grade + 10, 30)), CivPosition(10, grade + 1, 18),
        BuildingPhase.CONSTRUCTING)
    val city = Settlement(UUID(389, 4), UUID(389, 5), "Platform edge", worldId, CivPosition(10, 64, 12), 40,
        "medieval", Stock(), listOf(hall), emptyList(), autonomy = CivAutonomy())
    private val route = (0..18).map { z -> CivPosition(10, if (raised) 65 + (z - 10).coerceIn(0, 3) else 65, z) }
    val surface = CivTerrainSurface(-64, 320, buildMap {
        for (x in -20..50) for (z in -12..45) put(civsTerrainKey(x, z), CivTerrainSurfaceColumn(nativeHeight(x, z), true))
    })

    fun nativeHeight(x: Int, z: Int): Int = if (!raised && x >= 14 && z >= 19) 69 else 64

    fun draft(surface: CivTerrainSurface = this.surface, city: Settlement = this.city, target: CivBuilding = building,
        reservedShoulders: Set<Long> = emptySet(), obstacles: List<CivBox> = emptyList()): CivTerraformDraft =
        CivsAutonomousTerraform.draft(city, CivTerraformOption(target, 0), surface, additionalObstacles = obstacles,
            reservedRoute = route, reservedShoulders = reservedShoulders)

    fun cells(draft: CivTerraformDraft, terrain: CivTerrainSurface = surface,
        snowy: Boolean = false): Map<CivPosition, CivTerraformCell> = buildMap {
        for (column in draft.columns) {
            val ground = requireNotNull(terrain.at(column.x, column.z)).groundY
            for (y in column.supportY..maxOf(column.surfaceY, column.groundY) + 2) {
                val p = CivPosition(column.x, y, column.z)
                val data = when {
                    snowy && y == ground + 1 -> "minecraft:snow[layers=1]"
                    y > ground -> "minecraft:air"
                    y == ground -> "minecraft:grass_block[snowy=$snowy]"
                    y >= ground - 3 -> "minecraft:dirt"
                    else -> "minecraft:stone"
                }
                put(p, CivTerraformCell(p, data, true, y <= ground, y > ground))
            }
        }
    }

    fun height(plan: CivTerraformPlan, x: Int, z: Int): Int {
        val overlay = plan.blocks.filter { it.position.x == x && it.position.z == z }.associate { it.position.y to it.after }
        return (74 downTo 58).first { y -> overlay[y]?.let { it != "minecraft:air" } ?: (y <= nativeHeight(x, z)) }
    }

    fun walkableRoute(plan: CivTerraformPlan, cells: Map<CivPosition, CivTerraformCell>) {
        plan.route shouldBe route
        val overlay = plan.blocks.associate { it.position to it.after }
        for (p in route) {
            val floor = p.copy(y = p.y - 1)
            (overlay[floor]?.let { it != "minecraft:air" } ?: cells.getValue(floor).solid) shouldBe true
            (overlay[p]?.let { it == "minecraft:air" } ?: cells.getValue(p).passable) shouldBe true
            val head = p.copy(y = p.y + 1)
            (overlay[head]?.let { it == "minecraft:air" } ?: cells.getValue(head).passable) shouldBe true
        }
        route.zipWithNext().all { (a, b) -> abs(a.y - b.y) <= 1 } shouldBe true
    }
}
