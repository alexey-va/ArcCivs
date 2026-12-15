package ru.arc.civs

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Display
import org.bukkit.entity.TextDisplay
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.paper.display.PaperPacketDisplays
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.scene.PacketDisplayScene
import ru.arc.paper.scene.SceneAudience
import ru.arc.paper.scene.SceneDisplayStyle
import ru.arc.paper.scene.SceneFrame
import ru.arc.paper.scene.ScenePart
import ru.arc.paper.scene.ScenePose
import ru.arc.paper.scene.SceneTextStyle
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.logging.Level
import kotlin.math.min

/** Public, ephemeral plan visuals. Registered building records own placement and persistence. */
class CivsPlanBoardRenderer(
    private val plugin: Plugin,
    private val tasks: LifecycleTaskScope,
    private val nativeWork: BudgetedTaskQueue?,
    private val executor: Executor,
    private val snapshot: (UUID) -> CompletableFuture<CivPlanBoardSnapshot>,
) : AutoCloseable {
    private class City(var key: String, var boards: List<CivBuilding>, val worldId: UUID, var news: CivPlanBoardNews) {
        var pending = false
        var ready: Ready? = null
        var retryAfter = 0L
        var failureSignature: String? = null
        var failedAttempts = 0L
    }
    private data class Ready(val snapshot: CivPlanBoardSnapshot, val layout: CivPlanBoardLayout, val kiosk: CivsTownKiosk?)
    private data class MapKey(val layout: String, val anchor: CivPosition, val rotation: Int, val schematic: String)
    private class Drawn(world: World, val scene: PacketDisplayScene<String>) {
        val world = WeakReference(world)
        var key: MapKey? = null
        var mapParts = emptyList<ScenePart<String>>()
        var site: CivsTownKiosk.Site? = null
        var waitingForLawn: CivPosition? = null
        var news: CivPlanBoardNews? = null
        var updating = false
    }
    private val cities = mutableMapOf<UUID, City>()
    private val scenes = mutableMapOf<UUID, Drawn>()
    private val pending = mutableSetOf<CompletableFuture<*>>()
    private val materials = mutableMapOf<String, BlockData>()
    private var displays: PaperPacketDisplays? = null
    private var text: CivsText? = null
    private var closed = false
    private var terminal: CompletableFuture<Void>? = null
    private val audience = SceneAudience.Public()
    private val style = SceneDisplayStyle(billboard = Display.Billboard.FIXED,
        brightness = Display.Brightness(15, 15), viewRange = .75f)
    private val textStyle = SceneTextStyle(background = Color.fromARGB(0), shadowed = false,
        seeThrough = false, alignment = TextDisplay.TextAlignment.CENTER, lineWidth = 4096)

    /** Main-thread settlement pulse; no file IO, terrain capture, or chunk loading. */
    fun pulse(settlements: Collection<Settlement>) {
        check(Bukkit.isPrimaryThread())
        if (closed) return
        val wanted = settlements.filter { city -> city.pendingDeletion == null &&
            city.buildings.any { it.type == BuildingType.PLAN_BOARD && it.phase == BuildingPhase.ACTIVE } }
        val ids = wanted.mapTo(hashSetOf()) { it.id }
        cities.keys.filter { it !in ids }.forEach { cities.remove(it) }
        val boardIds = wanted.flatMap { it.buildings }.filter { it.type == BuildingType.PLAN_BOARD && it.phase == BuildingPhase.ACTIVE }
            .mapTo(hashSetOf()) { it.id }
        scenes.keys.filter { it !in boardIds }.forEach { scenes.remove(it)?.scene?.close() }
        for (city in wanted) {
            val boards = city.buildings.filter { it.type == BuildingType.PLAN_BOARD && it.phase == BuildingPhase.ACTIVE }
            val previous = cities[city.id]
            if (previous != null && previous.worldId != city.worldId) {
                cities.remove(city.id)
                previous.boards.forEach { scenes.remove(it.id)?.scene?.close() }
            }
            val observed = boards.filter { observed(city.worldId, it) }
            // A pending callback still needs the current layout key before it can publish.
            if (observed.isEmpty() && cities[city.id]?.pending != true) continue
            val key = civsPlanBoardLayoutKey(city)
            val news = civsPlanBoardNews(city)
            val state = cities.getOrPut(city.id) { City(key, boards, city.worldId, news) }
            state.news = news
            state.boards = boards
            if (state.key != key) {
                state.key = key; state.retryAfter = 0
            }
            if (observed.isEmpty()) continue
            state.ready?.let { ready ->
                observed.forEach { draw(it, ready, news, ready.snapshot.layoutKey != key) }
            }
            if (state.ready?.snapshot?.layoutKey != key && !state.pending && System.currentTimeMillis() >= state.retryAfter)
                request(city.id, state)
        }
    }

    private fun observed(worldId: UUID, board: CivBuilding): Boolean {
        val world = plugin.server.getWorld(worldId) ?: return false
        if (!world.isChunkLoaded(board.anchor.x shr 4, board.anchor.z shr 4)) return false
        return plugin.server.onlinePlayers.any { player ->
            if (player.world.uid != worldId) false else player.location.let { location ->
                val dx = location.x - board.anchor.x; val dy = location.y - board.anchor.y; val dz = location.z - board.anchor.z
                dx * dx + dy * dy + dz * dz <= 48.0 * 48.0
            }
        }
    }

    private fun request(cityId: UUID, state: City) {
        state.pending = true
        val key = state.key
        val future = try {
            snapshot(cityId).thenApplyAsync({ data ->
                require(data.cityId == cityId && data.layoutKey == key) { "Settlement plan changed while loading" }
                val layout = CivsPlanBoardGeometry.layout(data)
                Ready(data, layout, CivsTownKiosk.prepare(data, layout))
            }, executor)
        } catch (failure: Exception) {
            state.pending = false
            failed(cityId, state, failure)
            return
        }
        pending += future
        future.whenCompleteSync(tasks) { ready, failure ->
            pending -= future
            if (closed || cities[cityId] !== state) return@whenCompleteSync
            state.pending = false
            if (state.key != key) return@whenCompleteSync
            if (failure != null) {
                failed(cityId, state, failure)
            } else {
                val data = requireNotNull(ready)
                if (state.failureSignature != null) CivsDiagnostics.event("plan_board_refresh_recovered",
                    "city" to cityId, "layout_key" to key, "failed_attempts" to state.failedAttempts)
                state.failureSignature = null; state.failedAttempts = 0
                state.ready = data
                state.boards.filter { observed(state.worldId, it) }.forEach { draw(it, data, state.news) }
            }
        }
    }

    private fun failed(cityId: UUID, state: City, failure: Throwable) {
        val reason = CivsDiagnostics.rejection(failure)?.reason
        if (reason in setOf("plan-board-busy", "plan-board-stale", "not-ready", "no-city")) {
            // Expected bounded admission/lifecycle deferrals retry on the next ordinary pulse.
            state.retryAfter = System.currentTimeMillis() + 1_000
            return
        }
        state.retryAfter = System.currentTimeMillis() + 30_000
        state.failedAttempts++
        val signature = "${state.key}:${CivsDiagnostics.cause(failure)?.javaClass?.name}:$reason"
        if (state.failureSignature == signature) return
        state.failureSignature = signature
        CivsDiagnostics.record(Level.WARNING, cityId, CivsDiagnostics.line("plan_board_refresh_failed",
            "city" to cityId, "layout_key" to state.key, "reason" to reason,
            "failed_attempts" to state.failedAttempts, "retry_ms" to 30_000), plugin.logger, failure)
    }

    private fun draw(board: CivBuilding, ready: Ready, news: CivPlanBoardNews, updating: Boolean = false) {
        val (snapshot, layout, kiosk) = ready
        val world = plugin.server.getWorld(snapshot.worldId) ?: return
        val current = scenes[board.id]
        if (current != null && current.world.get() !== world) scenes.remove(board.id)?.scene?.close()
        val drawn = scenes.getOrPut(board.id) {
            val owner = displays ?: (nativeWork?.let { PaperPacketDisplays(plugin, "civs-plan-board", it) }
                ?: PaperPacketDisplays(plugin, "civs-plan-board")).also { displays = it }
            Drawn(world, PacketDisplayScene(owner))
        }
        val key = MapKey(snapshot.layoutKey, board.anchor, board.rotation, board.schematicId)
        val sameMap = drawn.key == key
        // The old board and the lawn can be in separate chunks. Wait for the missing
        // chunk without loading it or probing turf on every bulletin pulse.
        val retry = sameMap && !updating && drawn.waitingForLawn?.let { world.isChunkLoaded(it.x shr 4, it.z shr 4) } == true
        if (sameMap && !retry && drawn.updating == updating && drawn.news == news && drawn.scene.isValid()) return
        val catalog = text ?: CivsText.load(plugin).also { text = it }
        val refresh = !sameMap || retry
        var waiting: CivPosition? = null
        val site = if (!refresh) drawn.site else if (updating) null else kiosk?.place(world) { waiting = it }
        val frame = frame(world, board, snapshot, layout, catalog, news, updating, drawn.mapParts.takeIf { sameMap }, site)
        // A failed apply resets all handles. Even a return to the last bulletin must then republish.
        drawn.news = null
        drawn.scene.apply(frame)
        if (refresh) {
            drawn.site = site
            drawn.waitingForLawn = if (site == null) waiting else null
        }
        if (!sameMap) {
            drawn.key = key
            drawn.mapParts = frame.parts.take(layout.patches.size + layout.rasters.size)
        }
        drawn.news = news
        drawn.updating = updating
    }

    internal fun frame(world: World, board: CivBuilding, snapshot: CivPlanBoardSnapshot,
        layout: CivPlanBoardLayout, catalog: CivsText, news: CivPlanBoardNews, updating: Boolean = false): SceneFrame<String> =
        frame(world, board, snapshot, layout, catalog, news, updating, null, null)

    internal fun frame(world: World, board: CivBuilding, snapshot: CivPlanBoardSnapshot,
        layout: CivPlanBoardLayout, catalog: CivsText, news: CivPlanBoardNews, updating: Boolean,
        mapParts: List<ScenePart<String>>?, kiosk: CivsTownKiosk.Site?): SceneFrame<String> {
        val parts = ArrayList<ScenePart<String>>(layout.displayParts + if (kiosk == null) 0 else CivsTownKiosk.PARTS)
        val large = CivsPlanBoardBlueprint.large(board)
        val legacy = board.schematicId == CivsPlanBoardBlueprint.LEGACY_SCHEMATIC_ID
        val sx = if (large) 1.0 else 5.0 / 9.0
        val sy = if (large) 1.0 else .75
        fun pose(x: Double, y: Double, z: Double, width: Double, height: Double, depth: Double,
            surface: Boolean = true, glyph: Boolean = false): ScenePose {
            val px = (if (surface && !large) 1 + (x + 1) * sx else x) +
                if (surface) CivsPlanBoardBlueprint.faceOffset(board.schematicId) else 0
            val py = if (surface && !large) 1 + (y - 2) * sy + if (legacy) 0 else 1 else y
            val p = localToWorld(board, px, py, z)
            val gx = if (!surface) 1.0 else if (glyph) min(sx, sy) else sx
            val gy = if (!surface) 1.0 else if (glyph) min(sx, sy) else sy
            return ScenePose(Location(world, p[0], p[1], p[2]), Transformation(Vector3f(),
                Quaternionf().rotateY(-Math.toRadians(board.rotation.toDouble()).toFloat()),
                Vector3f((width * gx).toFloat(), (height * gy).toFloat(), depth.toFloat()), Quaternionf()))
        }
        // A scene needs every key in each frame. Keep the immutable map prefix ahead of the bulletin.
        if (mapParts != null) parts.addAll(mapParts) else {
            for (patch in layout.patches) parts += ScenePart.Block(patch.key,
                pose(patch.x, patch.y, patch.z, patch.width, patch.height, .006), style,
                materials.getOrPut(patch.material) { Material.valueOf(patch.material).createBlockData() })
            for (raster in layout.rasters) {
                // Rows are separate components: no oversized single UTF-8 string, even for a sparse path.
                val content = Component.text().color(TextColor.color(raster.color)).font(Key.key("minecraft:default"))
                raster.rows.forEachIndexed { index, row ->
                    if (index != 0) content.append(Component.newline())
                    content.append(Component.text(row))
                }
                parts += ScenePart.Text(raster.key, pose(raster.x + raster.width / 2, raster.y, raster.z,
                    raster.width / (raster.columns * 36.0 * .025), raster.height / (raster.rows.size * 9.0 * .025), 1.0),
                    style, content.build(), textStyle.copy(lineWidth = raster.columns * 36 + 8,
                        shadowed = true, alignment = TextDisplay.TextAlignment.LEFT))
            }
        }
        fun label(key: String, content: Component, x: Double, y: Double, z: Double, scale: Double, color: Int,
            width: Double, heightLimit: Double = 2.1, left: Boolean = false, surface: Boolean = true,
            project: ((Double, Double, Double) -> ScenePose)? = null) {
            val plain = PlainTextComponentSerializer.plainText().serialize(content)
            val lines = plain.count { it == '\n' } + 1
            val pixels = plain.lineSequence().maxOfOrNull {
                DialogTextLayout.naturalWidth(Component.text(it)) ?: it.codePointCount(0, it.length) * 9
            } ?: 1
            val fitted = min(min(scale, width / (pixels.coerceAtLeast(1) * .025)), heightLimit / (lines * 9 * .025))
            val height = lines * 9 * .025 * fitted
            fun tint(value: Component): Component = value.color(TextColor.color(color)).children(value.children().map(::tint))
            val textX = if (left) x + pixels * .025 * fitted / 2 else x
            val at = project?.invoke(textX, y - height / 2, fitted) ?:
                pose(textX, y - height / 2, z, fitted, fitted, 1.0, surface, glyph = true)
            parts += ScenePart.Text(key, at, style,
                tint(content).font(Key.key("minecraft:default")).decoration(TextDecoration.ITALIC, false),
                textStyle.copy(alignment = if (left) TextDisplay.TextAlignment.LEFT else TextDisplay.TextAlignment.CENTER))
        }
        fun tr(key: String, vararg args: Pair<String, Any?>) = catalog.render(null, "plan-board.$key", *args)
        fun count(key: String, n: Int) = tr(key, "count" to n)
        fun rows(lines: List<Component>) = civsJoinText(Component.newline(), lines)
        fun tile(key: String, x: Double, y: Double, z: Double, w: Double, h: Double, material: String) {
            parts += ScenePart.Block(key, pose(x, y, z, w, h, .012), style,
                materials.getOrPut(material) { Material.valueOf(material).createBlockData() })
        }
        val full = layout.detailed
        fun sheet(key: String, x: Double, bottom: Double, top: Double, material: String, trim: String) {
            tile("$key-panel", x, bottom, 2.012, 2.34, top - bottom, material)
            if (full) {
                tile("$key-trim", x, top - .065, 2.026, 2.34, .065, trim)
                tile("$key-pin", x + 1.115, top - .105, 2.040, .11, .11, "GOLD_BLOCK")
            }
        }
        label("title", tr(if (updating) "updating-title" else "title", "name" to snapshot.name),
            3.5, 6.25, 3.018, 1.32, 0xFFF4D3, 9.0)
        label("north", tr(if (layout.northLeft) "north-left" else "north-up"), 1.84, 5.73, 2.055, .74, 0x44352B, .51)
        sheet("residents", -.90, 4.06, 5.86, "CYAN_TERRACOTTA", "CYAN_CONCRETE")
        sheet("works", -.90, 2.12, 3.94, "BONE_BLOCK", "RED_TERRACOTTA")
        sheet("legend", 5.56, 2.12, 5.86, "GRAY_CONCRETE", "CYAN_CONCRETE")
        val residents = count("residents", news.population)
        val employed = if (news.population == 0) catalog.render(null, "autonomy.workers-empty") else count("employed", news.employed)
        val jobLines = buildList {
            news.jobs.forEach { (role, n) -> add(tr("jobs", "role" to catalog.render(null, "profession.$role"), "count" to n)) }
            val others = news.employed - news.jobs.sumOf { it.second }
            if (others > 0) add(count("others", others))
            if (isEmpty()) {
                if (news.children > 0) add(count("children", news.children))
                add(count("beds", news.beds))
            }
        }
        val work = news.work
        val headline = tr(if (work == null) "settled" else "works")
        fun project(type: BuildingType, level: Int) = tr("project",
            "building" to catalog.render(null, "building.${type.name.lowercase()}"), "level" to level)
        val target = work?.let { project(it.type, it.level) }
            ?: count("completed", snapshot.buildings.count { !it.type.isInfrastructure && it.type != BuildingType.DECORATION })
        val details = buildList {
            if (work == null) {
                snapshot.buildings.firstOrNull { it.type == BuildingType.TOWN_HALL }?.let { add(project(it.type, it.level)) }
                val sites = snapshot.plannedBuildings.count { it.phase == BuildingPhase.SITE }
                if (sites > 0) add(count("sites", sites))
                add(if (news.queue > 0) count("queue", news.queue) else tr("idle"))
            } else {
                work.percent?.let { p -> add(Component.text("■".repeat(p / 10) + "□".repeat(10 - p / 10) + "  $p%")) }
                if (work.request != null) {
                    add(tr("request"))
                    add(tr("supply", "item" to catalog.material(null, work.request.first), "count" to work.request.second))
                } else {
                    add(when (work.phase) {
                        ConstructionPhase.PAUSED -> catalog.render(null, "construction-phase.paused")
                        ConstructionPhase.WAITING_MATERIALS -> catalog.render(null, "construction-phase.waiting_materials")
                        else -> count("builders", news.builders)
                    })
                    add(count("queue", news.queue))
                }
            }
        }
        val index = if (layout.showNumbers) layout.entries.groupBy { it.type to it.park }.map { (kind, group) ->
            val (type, park) = kind
            val number = if (group.size == 1) "${group.first().number}" else "${group.first().number}–${group.last().number}"
            val key = when {
                park -> "plan-board.key.park"
                type in CivsAutonomy.profile -> "plan-board.key.${type.name.lowercase()}"
                else -> "building.${type.name.lowercase()}"
            }
            Component.text("$number. ").append(catalog.render(null, key))
        } else listOf(tr("compact-key"))
        // A fixed-light map backing keeps dark roads and the compass visible after dusk.
        parts += ScenePart.Block("map-paper", pose(1.50, 2.12, 2.002, 4.0, 3.74, .003), style,
            materials.getOrPut("SMOOTH_SANDSTONE") { Material.SMOOTH_SANDSTONE.createBlockData() })
        if (full) {
            label("residents-title", residents, .27, 5.52, 2.055, 1.04, 0xB0F8EC, 2.10)
            label("residents-summary", employed, .27, 5.20, 2.055, .79, 0xFFF2C9, 2.10)
            label("residents-jobs", rows(jobLines), .27, 4.62, 2.055, .94, 0xFFFFFF, 2.10)
            label("works-title", headline, .27, 3.60, 2.055, 1.04, 0x7B2C17, 2.10)
            label("works-target", target, .27, 3.29, 2.055, .83, 0x392215, 2.10)
            label("works-details", rows(details), .27, 2.70, 2.055, .89, 0x402919, 2.10)
            label("legend-title", tr("index"), 6.73, 5.52, 2.055, 1.04, 0xB0F8EC, 2.10)
            label("building-key", rows(index), 5.73, 4.18, 2.055, .91, 0xFFF4DF, 2.01, 2.04, left = true)
            label("legend-built", tr("built"), 5.73, 2.91, 2.055, .76, 0x8DDFE6, 2.05, left = true)
            label("legend-planned", tr("planned"), 5.73, 2.65, 2.055, .76, 0xFFD071, 2.05, left = true)
            label("legend-future", tr("future"), 5.73, 2.39, 2.055, .76, 0xD7B4FF, 2.05, left = true)
        } else {
            // Reserve the map's original eleven-part minimum even when routes fill the scene.
            label("residents-jobs", rows(listOf(residents, employed) + jobLines), .27, 4.96, 2.055, .96, 0xFFFFFF, 2.10)
            label("works-details", rows(listOf(headline, target) + details), .27, 3.03, 2.055, .96, 0x402919, 2.10)
            val key = index + listOf(Component.empty(), tr("built"), tr("planned"), tr("future"))
            label("building-key", rows(key), 6.73, 4.00, 2.055, .91, 0xFFF4DF, 2.10, 3.40)
        }
        if (layout.showNumbers) layout.entries.forEach { entry ->
            val color = when {
                entry.future -> if (layout.rasters.isEmpty()) 0x613681 else 0xFFFFFF
                snapshot.buildings.any { it.id == entry.id } -> 0xFFFFFF
                else -> 0x745117
            }
            // A digit has seven ink rows in a nine-pixel line. Fit both axes even for a single digit.
            label("number-${entry.id}", Component.text(entry.number), entry.x, entry.y - min(.018, entry.height * .07),
                2.055, .80, color, min(entry.width * .85, .44), entry.height * .90)
        }
        val sideControl = board.schematicId in setOf(CivsPlanBoardBlueprint.LEGACY_SCHEMATIC_ID, CivsPlanBoardBlueprint.REFIT_V1)
        val controlX = if (sideControl) 6.5 else 3.5
        val controlY = if (large || !legacy) 1.61 else 2.32
        val controlZ = if (legacy) 2.065 else 3.025
        parts += ScenePart.Block("control-label-panel", pose(controlX - .46, controlY - .12, controlZ - .008,
            .92, .24, .006, surface = false), style, materials.getValue("GRAY_CONCRETE"))
        label("control-label", catalog.render(null, "plan-board.control"), controlX, controlY, controlZ,
            .37, 0xFFF4DF, .84, surface = false)
        check(parts.size == layout.displayParts)
        if (kiosk != null) {
            val centre = kiosk.centre
            val normal = CivsAutonomousGeometry.frontage(board.copy(rotation = kiosk.rotation))
            fun at(x: Double, y: Double, z: Double, w: Double, h: Double, d: Double) = ScenePose(
                Location(world, centre.x + .5 + x * normal.z + z * normal.x, centre.y + y,
                    centre.z + .5 - x * normal.x + z * normal.z),
                Transformation(Vector3f(), Quaternionf().rotateY(-Math.toRadians(kiosk.rotation.toDouble()).toFloat()),
                    Vector3f(w.toFloat(), h.toFloat(), d.toFloat()), Quaternionf()))
            fun post(id: String, material: Material, x: Double, y: Double, z: Double, w: Double, h: Double, d: Double) {
                parts += ScenePart.Block("court-$id", at(x, y, z, w, h, d), style,
                    materials.getOrPut(material.name) { material.createBlockData() })
            }
            post("left", Material.STRIPPED_SPRUCE_LOG, -2.29, .0, -.16, .23, 2.84, .32)
            post("right", Material.STRIPPED_SPRUCE_LOG, 2.06, .0, -.16, .23, 2.84, .32)
            post("wood", Material.DARK_OAK_PLANKS, -2.06, .43, -.10, 4.12, 2.41, .20)
            post("roof", Material.SPRUCE_PLANKS, -2.44, 2.84, -.36, 4.88, .16, .72)
            post("paper", Material.SMOOTH_SANDSTONE, -1.99, .56, .104, 2.03, 1.82, .012)
            post("jobs", Material.CYAN_TERRACOTTA, .12, 1.62, .104, 1.87, .76, .012)
            post("work", Material.BONE_BLOCK, .12, .56, .104, 1.87, .99, .012)
            val pixel = 1.93 / (CivsTownKiosk.WIDTH * 9 * .025)
            parts += ScenePart.Text("court-map", at(-.975, .63, .14, pixel, pixel, 1.0), style, kiosk.map,
                textStyle.copy(lineWidth = CivsTownKiosk.WIDTH * 9 + 8, alignment = TextDisplay.TextAlignment.LEFT))
            fun glyph(x: Double, y: Double, size: Double) = at(x, y, .15, size, size, 1.0)
            label("court-title", tr("title", "name" to snapshot.name), .0, 2.61, .0, 1.20, 0xFFF4D3, 3.84, .33, project = ::glyph)
            label("court-people", rows(listOf(residents, employed)), 1.055, 2.0, .0, 1.0, 0xE2FFF8, 1.71, .61, project = ::glyph)
            label("court-project", headline, 1.055, 1.31, .0, .94, 0x7B2C17, 1.71, .28, project = ::glyph)
            label("court-progress", rows(listOf(target, details.first())), 1.055, .92, .0, .88, 0x392215, 1.71, .58, project = ::glyph)
            check(parts.size == layout.displayParts + CivsTownKiosk.PARTS && parts.size <= CivsPlanBoardGeometry.MAX_PARTS)
        }
        return SceneFrame(parts, audience)
    }

    override fun close() { closeAsync() }

    fun closeAsync(): CompletableFuture<Void> {
        terminal?.let { return it }
        closed = true
        cities.clear()
        scenes.values.forEach { it.scene.close() }; scenes.clear()
        val close = displays?.closeAsync() ?: CompletableFuture.completedFuture(null)
        return CompletableFuture.allOf(close, *pending.map { it.handle { _, _ -> null } }.toTypedArray())
            .also { terminal = it }
    }

    companion object {
        internal fun localToWorld(board: CivBuilding, x: Double, y: Double, z: Double): List<Double> {
            // Schematics rotate integer block cells; a block still extends +1 on each world axis.
            // Rotate continuous display geometry around cell centres, not the block-grid corner.
            val dx = x - CivsPlanBoardBlueprint.origin.x - .5; val dz = z - CivsPlanBoardBlueprint.origin.z - .5
            val (rx, rz) = when (Math.floorMod(board.rotation / 90, 4)) {
                0 -> dx to dz
                1 -> -dz to dx
                2 -> -dx to -dz
                else -> dz to -dx
            }
            return listOf(board.anchor.x + rx + .5, board.anchor.y + y, board.anchor.z + rz + .5)
        }
    }
}
