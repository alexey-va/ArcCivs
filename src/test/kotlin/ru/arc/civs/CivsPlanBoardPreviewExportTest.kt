package ru.arc.civs

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.joml.Vector3f
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.scene.ScenePart
import ru.arc.paper.api.ArcSchematicPoint
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/** Exports the actual renderer's text, transforms, materials and canonical physical body. */
class CivsPlanBoardPreviewExportTest : FunSpec({
    test("compiled map frames fit one public scene and export the real geometry and text") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("CivsPlanBoardPreviewExport")
            val player = paper.addPlayer("BoardReader")
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val renderer = CivsPlanBoardRenderer(plugin, tasks, null, Executor { it.run() }) {
                error("A render export must not read storage")
            }
            val text = CivsText.fromYaml(civsLocaleSource())
            try {
                // Old service fixtures and idle cities must not construct PacketEvents/native providers.
                renderer.pulse(emptyList())
                System.getenv("CIVS_PLAN_BOARD_PREVIEW_OUT")?.let { output ->
                    val out = Path.of(output); Files.createDirectories(out)
                    fun materials(cells: Map<CivPosition, String>) = cells.values
                        .filter { it !in setOf("minecraft:air", "minecraft:barrier", "minecraft:structure_void") }
                        .groupingBy { it.substringBefore('[') }.eachCount()
                    val inventory = CivsPlanBoardBlueprint.versions.associateWith { id -> mapOf(
                        "bounds" to CivsPlanBoardBlueprint.bounds(id),
                        "completeBody" to materials(CivsPlanBoardBlueprint.body(id)),
                        "authoredWrites" to materials(CivsPlanBoardBlueprint.blocks(id)),
                        "control" to CivsPlanBoardBlueprint.body(id).entries.single { it.value == "minecraft:structure_void" }.key) }
                    Files.writeString(out.resolve("board-materials.json"), GsonBuilder().setPrettyPrinting().create().toJson(inventory))
                }
                val auto = planBoardAutoFixture().copy(worldId = player.world.uid)
                val hall = auto.buildings.first { it.type == BuildingType.TOWN_HALL }
                val planned = hall.copy(level = hall.level + 1, phase = BuildingPhase.CONSTRUCTING,
                    bounds = hall.bounds.copy(max = hall.bounds.max.copy(x = hall.bounds.max.x + 2, z = hall.bounds.max.z + 2)))
                // Retained geometry with labelled, synthetic resident and work states.
                val example = auto.copy(name = "Ясная Поляна", plannedBuildings = listOf(planned))
                val firstBoard = planBoardFixtureBuilding().copy(bounds = CivBox(
                    hall.entrance.copy(x = hall.bounds.min.x - 15), hall.entrance.copy(x = hall.bounds.min.x - 5, z = hall.entrance.z + 2)))
                val cases = listOf("auto071" to auto, "request" to example, "request-en" to example,
                    "park" to planBoardParkFixture().copy(worldId = player.world.uid),
                    "empty" to auto.copy(name = "Новоселье", buildings = listOf(hall, firstBoard), routes = emptyMap()),
                    "auto-upgrade" to auto.copy(plannedBuildings = listOf(planned)),
                    "dense28" to planBoardDenseFixture().copy(worldId = player.world.uid),
                    "tight-vector" to planBoardTightFixture().copy(worldId = player.world.uid),
                    "winding-raster" to planBoardRasterFixture().copy(worldId = player.world.uid),
                    "portrait-raster" to planBoardPortraitRasterFixture().copy(worldId = player.world.uid),
                    "maximum-native-route" to planBoardLargestRouteFixture().copy(worldId = player.world.uid),
                    "long-name" to auto.copy(name = "Очень длинное название большого поселения у реки",
                        buildings = auto.buildings.map { if (it.type == BuildingType.GUARD_TOWER)
                            it.copy(type = BuildingType.UNIVERSITY) else it })).toMutableList()
                val scenarioPath = System.getenv("CIVS_PLAN_BOARD_SCENARIO")
                val publicPlan = System.getenv("CIVS_PLAN_BOARD_PUBLIC_PLAN")
                publicPlan?.let { input ->
                    // Optional detached planner export. Show its reserved sites and a separate build-out example.
                    val document = JsonParser.parseString(Files.readString(Path.of(input))).asJsonObject
                    val plan = GsonBuilder().create().fromJson(document["plan"], CivSettlementPlan::class.java)
                    val built = plan.plots.map { it.building.copy(phase = BuildingPhase.ACTIVE) }
                    val townHall = built.single { it.type == BuildingType.TOWN_HALL }
                    val town = auto.copy(name = "Зелёный Бор", center = townHall.anchor, buildings = listOf(townHall),
                        plannedBuildings = emptyList(), routes = emptyMap(), plan = plan)
                    cases += "central-plan" to town
                    cases += "central-built" to town.copy(buildings = built, plan = null,
                        routes = plan.routes.mapKeys { UUID.fromString(it.key) },
                        plannedBuildings = listOf(townHall.copy(level = 2, phase = BuildingPhase.CONSTRUCTING)))
                }
                scenarioPath?.let { input ->
                    val (_, snapshot) = readPlanBoardScenario(input)
                    val ready = snapshot.copy(worldId = player.world.uid)
                    cases += "auto2-legacy" to ready
                    cases += "auto2-new" to ready
                }
                val states = buildList {
                    for ((name, data) in cases) {
                        val rotations = if (name == "auto-upgrade") listOf(0, 90, 180, 270)
                            else if (name.startsWith("auto2-")) listOf(0, 270) else listOf(0)
                        for (rotation in rotations) {
                            val legacy = name == "auto2-legacy"
                            val faceOffset = if (legacy) 3.0 else 0.0
                            val lift = 0.0
                            val board = planBoardFixtureBuilding().copy(rotation = rotation,
                                schematicId = if (legacy) CivsPlanBoardBlueprint.REFIT_V1 else CivsPlanBoardBlueprint.SCHEMATIC_ID)
                            val layout = CivsPlanBoardGeometry.layout(data)
                            val jobs = when {
                                name.startsWith("auto2-") || name == "empty" -> emptySet()
                                name == "long-name" -> setOf(BuildingType.UNIVERSITY, BuildingType.FORESTER, BuildingType.WAREHOUSE)
                                else -> setOf(BuildingType.FARM, BuildingType.BUILDER_HUT, BuildingType.FORESTER,
                                    BuildingType.QUARRY, BuildingType.WAREHOUSE, BuildingType.TAVERN)
                            }
                            val residents = data.buildings.filter { it.type in jobs }.flatMap { b ->
                                List(CivsRules.slots(b)) { CivWorker(UUID.randomUUID(), "Fixture", b.id) }
                            }
                            val request = name.startsWith("request") || name == "central-built"
                            val order = if (name != "auto-upgrade" && !request) null else data.plannedBuildings.single().let { target ->
                                CivConstruction(UUID.randomUUID(), target.id, target.level, 20, 13,
                                    if (request) ConstructionPhase.WAITING_MATERIALS else ConstructionPhase.CONSTRUCTING,
                                    Stock(), plannedBuilding = target, blocksRequired = 1000, blocksPlaced = 643,
                                    payment = if (request) CivConstructionPayment(awaiting = mapOf("SPRUCE_PLANKS" to 8L)) else null)
                            }
                            val city = Settlement(data.cityId, UUID.randomUUID(), data.name, data.worldId, data.center,
                                data.radius, "fixture", Stock(), data.buildings + data.plannedBuildings.filter { it.phase == BuildingPhase.SITE },
                                residents, construction = order)
                            val catalog = if (name == "request-en") CivsText.fromYaml(civsLocaleSource(), "en") else text
                            val news = civsPlanBoardNews(city)
                            val frame = renderer.frame(player.world, board, data, layout, catalog, news, updating = name == "long-name")
                            frame.parts.size shouldBe layout.displayParts
                            (frame.parts.size <= 256) shouldBe true
                            frame.parts.map { it.key }.distinct().size shouldBe frame.parts.size
                            val body = CivsPlanBoardBlueprint.body(board.schematicId)
                            val pieces = body.filterValues { it != "minecraft:air" }.map { (point, state) ->
                                // Physical blocks use schematic integer cells, independently of display transforms.
                                val cell = CivsBlueprintGeometry.rotate(ArcSchematicPoint(point.x - CivsPlanBoardBlueprint.origin.x,
                                    point.y, point.z - CivsPlanBoardBlueprint.origin.z), rotation / 90)
                                mapOf<String, Any>("key" to "body-${point.x}-${point.y}-${point.z}",
                                    "x" to board.anchor.x + cell.x + .5, "y" to board.anchor.y + cell.y + .5, "z" to board.anchor.z + cell.z + .5,
                                    "width" to 1.0, "height" to 1.0, "depth" to 1.0, "rotationY" to -rotation,
                                    "material" to if (state == "minecraft:structure_void") Material.BARREL.createBlockData().asString else state)
                            }.toMutableList()
                            val labels = mutableListOf<Map<String, Any>>()
                            for (part in frame.parts) {
                                val pose = part.pose
                                val at = pose.location(); val transform = pose.transformation()
                                if (part is ScenePart.Block) {
                                    val center = Vector3f(transform.scale).mul(.5f).rotate(transform.leftRotation).add(transform.translation)
                                    pieces += mapOf("key" to part.key, "x" to at.x + center.x, "y" to at.y + center.y, "z" to at.z + center.z,
                                        "width" to transform.scale.x, "height" to transform.scale.y, "depth" to transform.scale.z,
                                        "rotationY" to -rotation, "material" to part.block().asString)
                                } else if (part is ScenePart.Text) {
                                    labels += mapOf("key" to part.key, "text" to PlainTextComponentSerializer.plainText().serialize(part.text),
                                        "component" to GsonComponentSerializer.gson().serialize(part.text),
                                        "color" to (part.text.color()?.asHexString() ?: "#FFFFFF"),
                                        "x" to at.x, "y" to at.y, "z" to at.z,
                                        "sx" to transform.scale.x, "sy" to transform.scale.y, "sz" to transform.scale.z,
                                        "rotationY" to -rotation, "shadow" to part.textStyle.shadowed,
                                        "lineWidth" to part.textStyle.lineWidth, "alignment" to part.textStyle.alignment.name)
                                }
                            }
                            val captions = labels.associate { it.getValue("key") to it.getValue("text") }
                            if (layout.showNumbers) layout.entries.forEach { entry ->
                                val digit = labels.single { it["key"] == "number-${entry.id}" }
                                ((digit.getValue("sy") as Float) * 9 * .025 <= entry.height) shouldBe true
                            }
                            if (name == "park") {
                                val index = captions.getValue("building-key").toString().lines()
                                index.contains("12. Украшение") shouldBe true
                                index.contains("13–14. Сквер") shouldBe true
                            }
                            if (name == "long-name") {
                                val title = labels.single { it["key"] == "title" }
                                title["text"].toString().contains(data.name) shouldBe true
                                title["text"].toString().contains('\n') shouldBe false
                                captions["residents-jobs"].toString().contains("Исследователь") shouldBe true
                            }
                            if (name.startsWith("request")) {
                                captions["residents-title"] shouldBe if (name == "request-en") "Residents · 7" else "Жители · 7"
                                val details = captions.getValue("works-details").toString()
                                details.contains("64%") shouldBe true
                                details.contains(if (name == "request-en") "Spruce Planks × 8" else "Еловые доски × 8") shouldBe true
                            }
                            if (name == "empty") captions["works-details"].toString().contains("Сейчас строек нет") shouldBe true
                            captions.values.any { "Fixture" in it.toString() } shouldBe false
                            add(mapOf("id" to "$name-r$rotation", "label" to data.name, "pieces" to pieces, "labels" to labels,
                                "displayParts" to frame.parts.size, "raster" to layout.rasters.isNotEmpty(),
                                "plan" to data.plan, "boardTemplate" to board.schematicId,
                                "roadCells" to layout.roadCells.size, "exactRoadRectangles" to layout.roadRectangles.size,
                                "cameras" to mapOf(
                                    "player" to listOf(3.5, 2.62, 11.5, 3.5, 3.7, 1.5, 65.0),
                                    "reading" to listOf(3.5, 2.62, 8.25, 3.5, 3.72, 1.5, 58.0),
                                    "overview" to listOf(15.0, 10.0, 18.0, 3.5, 3.5, 1.5, 48.0),
                                    "front" to listOf(3.5, 4.0, 24.0, 3.5, 4.0, 1.5, 30.0),
                                    "side" to listOf(17.0, 3.0, 1.5, 3.5, 2.8, 1.5, 32.0),
                                    "top" to listOf(3.5, 17.0, 1.5, 3.5, 0.0, 1.5, 30.0)
                                ).mapValues { (key, c) -> mapOf(
                                    "eye" to CivsPlanBoardRenderer.localToWorld(board, c[0] + faceOffset, c[1], c[2]),
                                    "target" to CivsPlanBoardRenderer.localToWorld(board, c[3] + faceOffset, c[4] + if (key == "top") 0.0 else lift, c[5]),
                                    "up" to if (key != "top") listOf(0, 1, 0) else when (rotation) {
                                        90 -> listOf(1, 0, 0); 180 -> listOf(0, 0, 1); 270 -> listOf(-1, 0, 0); else -> listOf(0, 0, -1)
                                    }, "fov" to c[6]) },
                                "eye" to CivsPlanBoardRenderer.localToWorld(board, 3.5 + faceOffset, 2.62, 11.5),
                                "target" to CivsPlanBoardRenderer.localToWorld(board, 3.5 + faceOffset, 3.7 + lift, 1.5)))
                        }
                    }
                }
                System.getenv("CIVS_PLAN_BOARD_PREVIEW_OUT")?.let { output ->
                    val out = Path.of(output); Files.createDirectories(out)
                    val sourcePaths = listOf("CivsPlanBoardBlueprint.kt", "CivsPlanBoardGeometry.kt", "CivsPlanBoardRenderer.kt",
                        "CivsPlanBoardSnapshot.kt", "CivsParks.kt", "CivsInfrastructure.kt", "CivsSettlementPlan.kt", "CivsSettlementPerimeter.kt",
                        "CivsSettlementLayout.kt", "CivsAutonomousTerraform.kt", "CivsAutonomousPlacement.kt", "CivsBlueprints.kt").map { "src/main/kotlin/ru/arc/civs/$it" } +
                        listOf("src/main/resources/locales.yml", "src/test/resources/plan-board-auto071.json") + listOfNotNull(scenarioPath, publicPlan)
                    val hashes = sourcePaths.associateWith { source -> MessageDigest.getInstance("SHA-256")
                        .digest(Files.readAllBytes(Path.of(source))).joinToString("") { "%02x".format(it) } }
                    Files.writeString(out.resolve("scene.json"), GsonBuilder().setPrettyPrinting().create().toJson(mapOf(
                        "evidence" to "Compiled PacketDisplayScene frames; physical body uses independent integer schematic cells. Retained city geometry with synthetic staffing, construction and park examples. Optional detached central plan with simulated build-out, private Auto2 source scenario and labelled synthetic stress. Adopted plan uses the captured terrain and exact catalogue; native construction before-images are refreshed for each order. No native client.",
                        "sourceSha256" to hashes, "states" to states)))
                    Files.write(out.resolve("plan-board.schem"), CivsPlanBoardBlueprint.schematic(4671))
                }
            } finally {
                renderer.closeAsync().isDone shouldBe true
                tasks.close()
            }
        }
    }
})
