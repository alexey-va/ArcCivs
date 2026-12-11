package ru.arc.civs

import java.util.UUID
import kotlin.math.abs
import kotlin.math.min

internal data class CivPlanBoardCell(val x: Long, val z: Long) {
    fun neighbours() = listOf(copy(x = x - 1), copy(x = x + 1), copy(z = z - 1), copy(z = z + 1))
}
internal data class CivPlanBoardRect(val x0: Long, val z0: Long, val x1: Long, val z1: Long)
internal data class CivPlanBoardPatch(val key: String, val x: Double, val y: Double, val z: Double,
    val width: Double, val height: Double, val material: String)
internal data class CivPlanBoardRaster(val key: String, val x: Double, val y: Double, val z: Double,
    val width: Double, val height: Double, val columns: Int, val rows: List<String>, val color: Int = 0x684525)
internal data class CivPlanBoardEntry(val id: UUID, val number: Int, val type: BuildingType,
    val x: Double, val y: Double, val width: Double, val height: Double, val future: Boolean = false, val park: Boolean = false)

private val CivBuilding.boardPark get() = type == BuildingType.DECORATION && CivsParks.isPark(schematicId)

internal data class CivPlanBoardLayout(val patches: List<CivPlanBoardPatch>, val rasters: List<CivPlanBoardRaster>,
    val entries: List<CivPlanBoardEntry>, val northLeft: Boolean, val roadCells: Set<CivPlanBoardCell>,
    val roadRectangles: List<CivPlanBoardRect>, val showNumbers: Boolean = true) {
    private val mapParts get() = patches.size + rasters.size + if (showNumbers) entries.size else 0
    val detailed get() = showNumbers && mapParts + FULL_PARTS <= CivsPlanBoardGeometry.MAX_PARTS
    val displayParts get() = mapParts + if (detailed) FULL_PARTS else COMPACT_PARTS
    companion object {
        const val COMPACT_PARTS = 11
        private const val FULL_PARTS = 25
    }
}

/** Detached geometry only. Adopted future geometry and paid world geometry remain distinct. */
internal object CivsPlanBoardGeometry {
    private const val LEFT = 1.53
    private const val RIGHT = 5.47
    private const val BOTTOM = 2.16
    private const val TOP = 5.62
    const val MAX_PARTS = 256
    // Our allocation/packet guard, not a Minecraft protocol maximum or a gameplay route limit.
    const val MAX_RASTER_TEXT_CHARS = 262_144
    private const val MAX_PLAN_RASTER_TEXT_CHARS = 262_144

    /** Exact row-run union: every output cell existed in the input, including gaps between parallel paths. */
    fun rectangles(cells: Set<CivPlanBoardCell>): List<CivPlanBoardRect> {
        val finished = mutableListOf<CivPlanBoardRect>()
        var active = mutableMapOf<Pair<Long, Long>, CivPlanBoardRect>()
        for ((z, points) in cells.groupBy { it.z }.toSortedMap()) {
            val row = points.map { it.x }.sorted()
            val runs = mutableListOf<Pair<Long, Long>>()
            var start = row.first(); var end = start + 1
            for (x in row.drop(1)) {
                if (x == end) end++ else { runs += start to end; start = x; end = x + 1 }
            }
            runs += start to end
            val next = mutableMapOf<Pair<Long, Long>, CivPlanBoardRect>()
            for (run in runs) {
                val previous = active.remove(run)
                if (previous != null && previous.z1 == z) next[run] = previous.copy(z1 = z + 1)
                else {
                    if (previous != null) finished += previous
                    next[run] = CivPlanBoardRect(run.first, z, run.second, z + 1)
                }
            }
            finished += active.values
            active = next
        }
        return (finished + active.values).sortedWith(compareBy({ it.z0 }, { it.x0 }, { it.z1 }, { it.x1 }))
    }

    /**
     * A street on the wall is a line between entrances, not every paved tile of a road or gate.
     * Flood the retained approaches first, using other paid cells only to bridge separate approaches.
     * Backtracking the tree once keeps shared trunks and drops construction spurs. Components without
     * approaches remain visible, and the original source union stays available to the plan and tests.
     */
    internal fun streets(snapshot: CivPlanBoardSnapshot, cells: Set<CivPlanBoardCell>): Set<CivPlanBoardCell> {
        val preferred = hashSetOf<CivPlanBoardCell>()
        val ends = linkedSetOf<CivPlanBoardCell>()
        fun point(p: CivPosition) = CivPlanBoardCell(p.x.toLong(), p.z.toLong())
        for (building in snapshot.buildings.sortedBy { it.type.ordinal }) {
            if (building.type.isInfrastructure) continue
            val route = snapshot.routes[building.id]?.takeIf { it.isNotEmpty() } ?: continue
            route.mapTo(preferred, ::point)
            ends += point(route.first())
            ends += point(route.last())
        }
        if (ends.size < 2) return cells
        val unseen = cells.toMutableSet()
        val ink = linkedSetOf<CivPlanBoardCell>()
        val main = ArrayDeque<CivPlanBoardCell>()
        val side = ArrayDeque<CivPlanBoardCell>()
        for (root in ends) {
            if (!unseen.remove(root)) continue
            val parent = hashMapOf<CivPlanBoardCell, CivPlanBoardCell>()
            val before = ink.size
            main += root
            while (main.isNotEmpty() || side.isNotEmpty()) {
                val p = if (main.isNotEmpty()) main.removeFirst() else side.removeFirst()
                if (p in ends) {
                    var q = p
                    while (ink.add(q)) q = parent[q] ?: break
                }
                for (q in p.neighbours()) {
                    if (!unseen.remove(q)) continue
                    parent[q] = p
                    if (q in preferred) main += q else side += q
                }
            }
            if (ink.size == before + 1) ink.addAll(parent.keys)
        }
        return ink + unseen
    }

    /** Fold a narrow return alongside the same street into one elbow on the printed map.
     * Only free space within two cells of the existing line is eligible. Keep the door, its
     * approach direction and every intermediate junction. No searches outside the short spur. */
    internal fun streetSymbols(snapshot: CivPlanBoardSnapshot, streets: Set<CivPlanBoardCell>): Set<CivPlanBoardCell> {
        val sites = snapshot.buildings + snapshot.plannedBuildings + snapshot.plan?.plots.orEmpty().map { it.building }
        val doors = sites.filterNot { it.type.isInfrastructure }.mapTo(linkedSetOf()) {
            CivPlanBoardCell(it.entrance.x.toLong(), it.entrance.z.toLong())
        }
        val obstacles = sites.filter { it.type != BuildingType.ROAD }.map { it.bounds } +
            snapshot.plan?.plots.orEmpty().map { it.envelope } + snapshot.plan?.walls.orEmpty() + snapshot.plan?.gates.orEmpty()
        val ink = streets.toMutableSet()
        doorLoop@ for (door in doors) {
            if (door !in ink) continue
            val spur = mutableListOf(door)
            while (spur.size <= 32) {
                val next = spur.last().neighbours().singleOrNull { it in ink && it != spur.getOrNull(spur.size - 2) } ?: break
                spur += next
                if (next in doors) break
            }
            if (spur.size !in 9..32) continue
            val junction = spur.removeLast()
            val dx = spur[1].x - door.x; val dz = spur[1].z - door.z
            fun at(a: Long, b: Long) = CivPlanBoardCell(door.x + a * dx - b * dz, door.z + a * dz + b * dx)
            val a = (junction.x - door.x) * dx + (junction.z - door.z) * dz
            val b = (junction.z - door.z) * dx - (junction.x - door.x) * dz
            if (a < 6 || (1..4).any { spur[spur.size - it] != at(a - it, b) }) continue
            for (offset in listOf(-2L, 2L)) {
                val side = b + offset
                if (abs(side) < 2 || at(a, b + offset / 2) !in ink) continue
                for (turn in 1L..(a - 4)) {
                    // Both tracks already meet, with a continuous parallel trunk all the way back.
                    if ((turn..a).any { at(it, side) !in ink || at(it, side) in spur }) continue
                    val target = at(turn, side)
                    val line = (0L..turn).map { at(it, 0) } + (1L until abs(side)).map { at(turn, if (side > 0) it else -it) }
                    if (line.size >= spur.size || line.any { p ->
                        obstacles.any { p.x in it.min.x..it.max.x && p.z in it.min.z..it.max.z } ||
                            p.neighbours().any { it in ink && it !in spur && it != target } ||
                            spur.none { abs(it.x - p.x) + abs(it.z - p.z) <= 2 } &&
                            abs(p.x - target.x) + abs(p.z - target.z) > 2
                    }) continue
                    ink.removeAll(spur.toSet())
                    ink.addAll(line)
                    continue@doorLoop
                }
            }
        }
        return ink
    }

    fun layout(snapshot: CivPlanBoardSnapshot): CivPlanBoardLayout {
        require(snapshot.buildings.size <= CivsRules.MAX_SITES && snapshot.plannedBuildings.size <= CivsRules.MAX_SITES + 1)
        val groups = linkedMapOf<String, Set<CivPlanBoardCell>>()
        snapshot.routes.toSortedMap(compareBy(UUID::toString)).forEach { (id, route) ->
            val cells = route.mapTo(linkedSetOf()) { CivPlanBoardCell(it.x.toLong(), it.z.toLong()) }
            if (cells.isNotEmpty()) groups["route-$id"] = cells
        }
        snapshot.buildings.filter { it.type == BuildingType.ROAD || it.type == BuildingType.GATE }.forEach { building ->
            val cells = building.transit.orEmpty().mapTo(linkedSetOf()) { CivPlanBoardCell(it.x.toLong(), it.z.toLong()) }
            if (cells.isNotEmpty()) groups["transit-${building.id}"] = cells
        }
        val roadCells = groups.values.flatten().toSet()
        val merged = rectangles(roadCells)
        val streets = streets(snapshot, roadCells)
        val symbols = streetSymbols(snapshot, streets)
        val lines = if (symbols == roadCells) merged else rectangles(symbols)
        fun bounds(building: CivBuilding) = CivPlanBoardRect(building.bounds.min.x.toLong(), building.bounds.min.z.toLong(),
            building.bounds.max.x.toLong() + 1, building.bounds.max.z.toLong() + 1)
        // A legacy piece without recorded transit remains a built footprint, never an invented road connection.
        val built = snapshot.buildings.filter {
            it.type != BuildingType.ROAD && it.type != BuildingType.GATE || it.transit.isNullOrEmpty()
        }
        val planned = snapshot.plannedBuildings
        val acceptedIds = (snapshot.buildings + planned).mapTo(hashSetOf()) { it.id }
        val future = snapshot.plan?.plots.orEmpty().map { it.building }.filter { it.id !in acceptedIds }
        val decorations = future.count { it.type == BuildingType.DECORATION }
        require(future.size - decorations <= CivsRules.MAX_BUILDINGS && decorations <= CivsRules.MAX_AUTONOMOUS_DECORATIONS)
        val completedInfrastructure = snapshot.buildings.filter { it.type.isInfrastructure }.map { it.bounds }
        val futureCells = buildSet {
            snapshot.plan?.routes.orEmpty().values.flatten().forEach { add(CivPlanBoardCell(it.x.toLong(), it.z.toLong())) }
            for (box in snapshot.plan?.let { it.walls + it.gates }.orEmpty())
                for (x in box.min.x..box.max.x) for (z in box.min.z..box.max.z) add(CivPlanBoardCell(x.toLong(), z.toLong()))
        }.filterTo(linkedSetOf()) { cell -> cell !in roadCells && completedInfrastructure.none {
            cell.x in it.min.x.toLong()..it.max.x.toLong() && cell.z in it.min.z.toLong()..it.max.z.toLong()
        } }
        val sketches = mapOf("future-layout" to futureCells).filterValues { it.isNotEmpty() }
        val sketchRects = sketches.mapValues { rectangles(it.value) }
        val extents = (snapshot.buildings + planned + future).map(::bounds) + merged + sketchRects.values.flatten()
        val all = extents.ifEmpty { listOf(CivPlanBoardRect(snapshot.center.x.toLong(), snapshot.center.z.toLong(),
            snapshot.center.x.toLong() + 1, snapshot.center.z.toLong() + 1)) }
        val minX = all.minOf { it.x0 } - 3; val maxX = all.maxOf { it.x1 } + 3
        val minZ = all.minOf { it.z0 } - 3; val maxZ = all.maxOf { it.z1 } + 3
        val northLeft = maxZ - minZ > maxX - minX
        val minU = if (northLeft) minZ else minX; val maxU = if (northLeft) maxZ else maxX
        val minV = if (northLeft) minX else minZ; val maxV = if (northLeft) maxX else maxZ
        val scale = min((RIGHT - LEFT) / (maxU - minU), (TOP - BOTTOM) / (maxV - minV))
        val left = (LEFT + RIGHT - (maxU - minU) * scale) / 2
        val bottom = (BOTTOM + TOP - (maxV - minV) * scale) / 2
        fun uv(cell: CivPlanBoardCell) = if (northLeft) CivPlanBoardCell(cell.z, cell.x) else cell
        fun project(rect: CivPlanBoardRect, key: String, material: String, depth: Double): CivPlanBoardPatch {
            val lo = uv(CivPlanBoardCell(rect.x0, rect.z0)); val hi = uv(CivPlanBoardCell(rect.x1, rect.z1))
            val y = if (northLeft) lo.z - minV else maxV - hi.z
            return CivPlanBoardPatch(key, left + (lo.x - minU) * scale, bottom + y * scale, depth,
                (hi.x - lo.x) * scale, (hi.z - lo.z) * scale, material)
        }
        val ordinary = (snapshot.buildings + planned + future).filterNot { it.type.isInfrastructure }
            .distinctBy { it.id }.sortedWith(compareBy({ it.type.ordinal }, { it.boardPark }, { it.id.toString() }))
        val entries = ordinary.mapIndexed { index, building ->
            val patch = project(bounds(building), "", "", 0.0)
            CivPlanBoardEntry(building.id, index + 1, building.type, patch.x + patch.width / 2,
                patch.y + patch.height / 2, patch.width, patch.height, future.any { it.id == building.id }, building.boardPark)
        }
        val patches = mutableListOf<CivPlanBoardPatch>()
        sketchRects.forEach { (key, rectangles) -> rectangles.forEachIndexed { index, rect ->
            patches += project(rect, "$key-$index", "PURPLE_CONCRETE", 2.008)
        } }
        lines.forEachIndexed { index, rect ->
            val p = project(rect, "road-$index", "BROWN_CONCRETE", 2.012)
            val pad = min(scale * .10, .003)
            patches += if (p.width > p.height) p.copy(y = p.y - pad, height = p.height + 2 * pad)
                else p.copy(x = p.x - pad, width = p.width + 2 * pad, z = 2.014)
        }
        val completed = built.map { building -> project(bounds(building), "built-${building.id}", when {
            building.type.isInfrastructure -> "GRAY_CONCRETE"
            building.boardPark -> "GREEN_CONCRETE"
            else -> "CYAN_CONCRETE"
        }, 2.026) }
        patches += completed
        fun outline(building: CivBuilding, reserved: Boolean) {
            val stage = if (reserved) "PURPLE_CONCRETE" else "YELLOW_CONCRETE"
            val key = if (reserved) "future" else "planned"
            // The top edge still marks the stage when the other three edges identify a park.
            val p = project(bounds(building), "$key-${building.id}", if (building.boardPark) "GREEN_CONCRETE" else stage, 2.040)
            val t = if (reserved) min(.035, min(p.width, p.height) / 4) else min(.032, min(p.width, p.height) / 3)
            patches += p.copy(key = "${p.key}-bottom", height = t)
            patches += p.copy(key = "${p.key}-top", y = p.y + p.height - t, height = t, material = stage)
            patches += p.copy(key = "${p.key}-left", y = p.y + t, width = t, height = p.height - 2 * t)
            patches += p.copy(key = "${p.key}-right", x = p.x + p.width - t, y = p.y + t, width = t, height = p.height - 2 * t)
        }
        planned.forEach { outline(it, reserved = false) }
        future.forEach { outline(it, reserved = true) }
        if (patches.size + entries.size + CivPlanBoardLayout.COMPACT_PARTS <= MAX_PARTS)
            return CivPlanBoardLayout(patches, emptyList(), entries, northLeft, roadCells, merged)

        // Pathological exact geometry uses one transparent bitmap per bounded source route/piece.
        // Four vanilla full blocks and nine spaces both advance 36 pixels. The native one-pixel
        // shadow bridges the glyph's 8-pixel ink to its 9-pixel advance/line pitch. It stays inside
        // the cell, preserving contacts without spilling into an adjacent empty coordinate.
        var rasterCharacters = 0L
        val drawn = if (streets == roadCells) groups else groups.mapValues { it.value.intersect(streets) }.filterValues { it.isNotEmpty() }
        val raster = (drawn + sketches).map { (key, points) ->
            val mapped = points.mapTo(hashSetOf(), ::uv)
            val x0 = mapped.minOf { it.x }; val x1 = mapped.maxOf { it.x } + 1
            val z0 = mapped.minOf { it.z }; val z1 = mapped.maxOf { it.z } + 1
            val width = x1 - x0; val height = z1 - z0
            require(width <= 512 && height <= 512 && width * height <= 65_536) {
                "Settlement plan raster $key exceeds display bounds: ${width}x$height"
            }
            // An empty cell uses nine UTF-16 characters, an occupied one four; include line breaks.
            // At 512 columns, even an all-ink row is only 6,144 UTF-8 bytes in its own NBT string.
            val characters = width * height * 9 - mapped.size * 5L + height - 1
            if (key.startsWith("future-")) require(characters <= MAX_PLAN_RASTER_TEXT_CHARS) {
                "Settlement future raster exceeds $MAX_PLAN_RASTER_TEXT_CHARS characters"
            } else rasterCharacters += characters
            require(rasterCharacters <= MAX_RASTER_TEXT_CHARS) {
                "Settlement plan raster text exceeds $MAX_RASTER_TEXT_CHARS characters at $key: $rasterCharacters"
            }
            // Text rows run top to bottom. Turning north left must turn east up, never mirror it down.
            val rowOrder = if (northLeft) z1 - 1 downTo z0 else z0 until z1
            val rows = rowOrder.map { z -> buildString {
                for (x in x0 until x1) append(if (CivPlanBoardCell(x, z) in mapped) "████" else "         ")
            } }
            val y = if (northLeft) z0 - minV else maxV - z1
            CivPlanBoardRaster(key, left + (x0 - minU) * scale, bottom + y * scale, 2.012,
                (x1 - x0) * scale, (z1 - z0) * scale, (x1 - x0).toInt(), rows,
                if (key.startsWith("future-")) 0x7944A0 else 0x684525)
        }
        val compact = completed +
            planned.map { project(bounds(it), "planned-${it.id}", if (it.boardPark) "LIME_STAINED_GLASS" else "ORANGE_STAINED_GLASS", 2.040) } +
            future.map { project(bounds(it), "future-${it.id}", if (it.boardPark) "GREEN_STAINED_GLASS" else "PURPLE_STAINED_GLASS", 2.040) }
        val numbered = CivPlanBoardLayout(compact, raster, entries, northLeft, roadCells, merged)
        // All map geometry wins over optional number labels at the full-city/queued-upgrade boundary.
        // The renderer explicitly directs readers to the building menu instead of showing an unlinked key.
        return (if (numbered.displayParts <= MAX_PARTS) numbered else numbered.copy(showNumbers = false)).also {
            require(it.displayParts <= MAX_PARTS) { "Settlement plan exceeds its bounded display contract" }
        }
    }
}
