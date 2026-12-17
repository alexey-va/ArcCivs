package ru.arc.civs

import it.unimi.dsi.fastutil.HashCommon
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap
import java.util.PriorityQueue
import kotlin.math.abs

/** Detached height field: no Bukkit object crosses into the planning executor. */
internal data class CivTerrainSurface(
    val minHeight: Int,
    val maxHeight: Int,
    val columns: Map<Long, CivTerrainSurfaceColumn>,
) {
    fun at(x: Int, z: Int): CivTerrainSurfaceColumn? = columns[civsTerrainKey(x, z)]
}

/** Water top alone is an observation. Only an exact surveyed bottom allows a foundation. */
internal data class CivTerrainSurfaceColumn(val groundY: Int, val natural: Boolean, val loaded: Boolean = true,
    val topY: Int = groundY, val waterTopY: Int? = null, val waterBottomY: Int? = null,
    val dirtPath: Boolean = false, val cleanGrass: Boolean = false)

/** A surveyed solid surface in the two walking cells rules out this signed floor before native capture. */
internal fun CivTerrainSurfaceColumn.mayRetainFloor(floorY: Int): Boolean =
    topY >= floorY && !((natural || dirtPath) && groundY in floorY + 1..floorY + 2)

private fun CivTerrainSurfaceColumn.hasRoadGrade(grade: Int): Boolean = groundY == grade && topY == grade

/** Signed walking points fix the grade. A protected shoulder without a point keeps its surveyed surface. */
private fun CivTerrainSurfaceColumn.acceptsRouteGrade(grade: Int, signed: CivPosition?, paid: Boolean): Boolean =
    if (signed == null) !paid || hasRoadGrade(grade)
    else signed.y - 1 == grade && (!paid || mayRetainFloor(grade))

/** Only new landing cuts may be dropped after a denied native write. */
internal enum class CivRoadBankCut { LEVEL, LANDING }

/** Native capture covers [supportY, maxOf(surfaceY, groundY) + 2]. */
internal data class CivTerraformColumn(val x: Int, val z: Int, val groundY: Int, val floorY: Int,
    val surfaceY: Int, val preserve: Boolean = false,
    val supportY: Int = floorY - CivsAutonomousTerraform.MAXIMUM_CHANGE,
    val platformShoulderFrom: CivPosition? = null, val bankCut: CivRoadBankCut? = null,
    val streetEdge: CivStreetEdge? = null, val verifyUnpavedVerge: Boolean = false, val gatePost: Boolean = false) {
    val retainsClearance: Boolean get() = preserve && platformShoulderFrom == null

    fun checkRetainedClearance(cell: CivTerraformCell) {
        val offset = cell.position.y.toLong() - groundY
        // A broad survey treats coarse dirt as natural too. The native floor
        // is already captured here, so require plain soil before resuming.
        if (offset == 0L && verifyUnpavedVerge && cell.data != "minecraft:dirt" &&
            cell.data.substringBefore('[') != "minecraft:grass_block") throw CivsRejection("building-overlap")
        if (offset == 0L && !cell.solid || offset in 1L..2L && !cell.passable)
            throw CivsRejection("autonomy-no-path", mapOf("stage" to "retained-clearance",
                "x" to x.toString(), "y" to groundY.toString(), "z" to z.toString()))
    }

    fun shoulderChange(y: Int): String? = when {
        platformShoulderFrom == null && streetEdge == null -> null
        y == groundY -> streetEdge?.surface ?: CivsEntrancePath.GRASS
        groundY > floorY && y in floorY + 1 until groundY -> "minecraft:dirt"
        groundY < floorY && y in groundY + 1..floorY -> "minecraft:air"
        else -> null
    }
}

internal data class CivTerraformDraft(val building: CivBuilding, val columns: List<CivTerraformColumn>,
    val route: List<CivPosition>, val groundY: Int, val access: CivAutonomousAccess = CivAutonomousAccess(),
    val waterFoundations: List<CivWaterFoundation> = emptyList(), val prepareControl: Boolean = false,
    val requiredGrass: List<CivPosition> = emptyList(), val paidGateFloors: List<CivPosition> = emptyList(),
    val recheckRetainedFloor: CivPosition? = null, val finishStreet: Boolean = false)

/** Exact native state; [supportSafe] permits retaining a solid block, never changing it. */
internal data class CivTerraformCell(val position: CivPosition, val data: String, val safe: Boolean,
    val solid: Boolean, val passable: Boolean, val supportSafe: Boolean = safe)

internal fun civsTerrainKey(x: Int, z: Int): Long = (x.toLong() shl 32) xor (z.toLong() and 0xffff_ffffL)

internal data class CivTerraformOption(val building: CivBuilding, val effort: Long, val streetFrontage: Boolean = false,
    val spatialPriority: Int = 0, val gradeCost: Long = 0)
internal data class CivRouteSearchStats(val expanded: Int, val enqueued: Int, val peakQueue: Int,
    val discovered: Int, val elapsedMillis: Long, val outcome: String, val from: CivPosition, val to: CivPosition)
/** Detached street preference only: it grants neither a floor grade nor native ownership. */
internal data class CivRouteStreet(val center: CivPosition, val alongX: Boolean)
/** A shorter unpaid approach, witnessed by one completed building's exact retained street. */
internal data class CivPaidApproachReuse(val original: List<CivPosition>, val route: List<CivPosition>)

internal fun civsGeneratedWaterInfrastructure(building: CivBuilding): Boolean {
    if (building.type !in setOf(BuildingType.WALL, BuildingType.GATE) || building.level != 1 || building.control != null) return false
    if (building.schematicId == "civs/infrastructure/v1/${building.type.name.lowercase()}/${building.id}") return true
    val stage = CivsInfrastructureRebuild.stage(building)
    return building.type == BuildingType.WALL && stage > 0 &&
        building.schematicId == CivsInfrastructureRebuild.schematicId(BuildingType.WALL, stage, building.id)
}

/** The generated palette has only stable full blocks; partial, falling and container blocks cannot become fill. */
internal fun civsPaidWaterFoundationBlock(state: String): Boolean = state.substringBefore("[") in setOf(
    "minecraft:stone", "minecraft:cobblestone", "minecraft:stone_bricks",
    "minecraft:oak_log", "minecraft:spruce_log", "minecraft:dark_oak_log",
)

internal fun civsWaterFoundationColumns(building: CivBuilding, foundations: List<CivWaterFoundation>,
    earthworks: List<CivPlanBlock> = emptyList()): Map<Long, CivWaterFoundation> {
    if (foundations.isEmpty()) return emptyMap()
    CivsRules.check(civsGeneratedWaterInfrastructure(building) && foundations.size <= 256, "invalid-plan")
    val columns = foundations.associateBy { civsTerrainKey(it.x, it.z) }
    CivsRules.check(columns.size == foundations.size && foundations.all { f ->
        f.waterTopY.toLong() - f.bottomY in 1L..12L && f.floorY >= f.waterTopY &&
            f.floorY.toLong() - f.bottomY in 1L..12L &&
            building.bounds.contains(f.x, f.bottomY + 1, f.z) && building.bounds.contains(f.x, f.floorY, f.z)
    } && earthworks.none { civsTerrainKey(it.position.x, it.position.z) in columns }, "invalid-plan")
    return columns
}

/** Full saved plans must contain every paid fill cell; a runtime batch validates only its own immutable cells. */
internal fun civsValidateWaterFoundations(plan: CivPlacementPlan, complete: Boolean = true) {
    val columns = civsWaterFoundationColumns(plan.building, plan.terrain?.waterFoundations.orEmpty(), plan.terrain?.blocks.orEmpty())
    val paid = plan.terrain?.paidWaterFloors.orEmpty()
    if (paid.isNotEmpty()) {
        val wall = plan.building
        val terrain = requireNotNull(plan.terrain)
        CivsRules.check(columns.isEmpty() && !plan.adminPlacement && wall.type == BuildingType.WALL &&
            wall.level == 1 && wall.control == null && CivsInfrastructureRebuild.version(wall) == 5 &&
            CivsInfrastructureRebuild.stage(wall) > 0 && CivsGateRefit.retainedPlanId(wall) != wall.id &&
            paid.size <= 256, "invalid-plan")
        val floors = paid.associateBy { civsTerrainKey(it.x, it.z) }
        CivsRules.check(floors.size == paid.size && paid.all { p ->
            wall.bounds.contains(p.x, p.y, p.z) && terrain.bounds.contains(p.x, p.y, p.z)
        } && terrain.blocks.none { civsTerrainKey(it.position.x, it.position.z) in floors }, "invalid-plan")
        val seen = hashSetOf<CivPosition>()
        for (cell in plan.blocks) {
            val p = cell.position
            val floor = floors[civsTerrainKey(p.x, p.z)] ?: continue
            if (p.y > floor.y) continue
            CivsRules.check(cell.before == cell.after && civsPaidWaterFoundationBlock(cell.after), "invalid-plan")
            if (p == floor) seen += p
        }
        CivsRules.check(!complete || seen.size == floors.size, "invalid-plan")
    }
    if (columns.isEmpty()) return
    val cells = plan.blocks.associateBy { it.position }
    for (f in columns.values) for (y in f.bottomY + 1..f.floorY) {
        val cell = cells[CivPosition(f.x, y, f.z)]
        CivsRules.check(cell != null || !complete, "invalid-plan")
        if (cell != null) CivsRules.check(civsPaidWaterFoundationBlock(cell.after) &&
            (if (y <= f.waterTopY) cell.before.substringBefore("[") == "minecraft:water"
                else cell.before in setOf("minecraft:air", "minecraft:cave_air", "minecraft:void_air")), "invalid-plan")
    }
}

/** The paid floor, feet and head are inside the open v5 passage and never belong to its write journal. */
internal fun civsPaidGateFloorCells(building: CivBuilding, floors: List<CivPosition>): Set<CivPosition> {
    if (floors.isEmpty()) return emptySet()
    CivsRules.check(floors.size <= 256 && building.type == BuildingType.GATE && building.level == 1 &&
        building.control == null && CivsInfrastructureRebuild.version(building) == 5 &&
        CivsInfrastructureRebuild.validTransit(building), "invalid-plan")
    val transitFloors = building.transit.orEmpty().mapTo(hashSetOf()) { it.copy(y = it.y - 1) }
    CivsRules.check(floors.all { it in transitFloors } &&
        floors.zipWithNext().all { (a, b) -> a.x < b.x || a.x == b.x && a.z < b.z }, "invalid-plan")
    return floors.flatMapTo(linkedSetOf()) { floor -> (0..2).map { floor.copy(y = floor.y + it) } }
}

internal fun civsValidatePaidGateFloors(plan: CivPlacementPlan): Set<CivPosition> {
    val cells = civsPaidGateFloorCells(plan.building, plan.terrain?.paidGateFloors.orEmpty())
    CivsRules.check(cells.isEmpty() || !plan.adminPlacement && !plan.terrain?.route.isNullOrEmpty() &&
        plan.blocks.none { it.position in cells }, "invalid-plan")
    return cells
}

/** Finite cut/fill terraces and a graded, three-block-wide connection to an existing entrance. */
internal object CivsAutonomousTerraform {
    const val MAXIMUM_CHANGE = 24
    const val MAXIMUM_SURFACE_COLUMNS = 65_536
    const val MAXIMUM_CAPTURE_CELLS = 131_072
    const val MAXIMUM_CHANGED_CELLS = 32_768
    const val MAXIMUM_ROUTE_NODES = 131_072
    const val MAXIMUM_ROUTE_LENGTH = 256
    private const val COMPACT_TERRACE_COLUMNS = 100L
    private const val COMPACT_FILL_DEPTH = 4
    private const val LARGE_FILL_DEPTH = 3
    private const val MAX_PLATFORM_SHOULDER_COLUMNS = 512
    private const val MAX_PLATFORM_SHOULDER_CHANGE = 4
    // A six-block bank needs five cuts, plus room for the contour's shallow shelf.
    internal const val MAX_ROUTED_BANK_CUT = 5
    private const val ROUTED_BANK_REACH = MAX_ROUTED_BANK_CUT + 1
    internal const val MAX_PLATFORM_EDGE_CELLS = MAX_PLATFORM_SHOULDER_COLUMNS * (MAX_PLATFORM_SHOULDER_CHANGE + 1)
    private val platformGround = CivsTerrainPolicy.PLATFORM_EDGE_GROUND.mapTo(hashSetOf()) { "minecraft:${it.name.lowercase()}" }

    /** Grading includes the side field, but the committed blueprint contains only the farm building.
     * Reconstruct that extra rim only from a matching catalogue frame. Never trust a journal's terrain box. */
    internal class FarmPlatform(building: CivBuilding) {
        private val field = CivsWorksiteLayouts.fieldBounds(building)
        private val expansion = CivsFarmFields.bounds(building)
        val parcel = field?.let { beds ->
            val site = CivsWorksiteLayouts.site(building) ?: return@let null
            if (building.level != 1 || site["schematicId"]?.asString != building.schematicId ||
                site["level"]?.asInt != building.level || site["type"]?.asString != BuildingType.FARM.name) return@let null
            val frame = site.getAsJsonObject("schematicBounds") ?: return@let null
            val body = CivsWorksiteLayouts.worldBounds(building, CivsWorksiteLayouts.vector(frame["min"]),
                CivsWorksiteLayouts.vector(frame["max"]))
            if (body == building.bounds) CivsAutonomousGeometry.union(body, beds) else null
        }

        fun protects(p: CivPosition): Boolean = near(field, p) || near(expansion, p)
        private fun near(box: CivBox?, p: CivPosition) = box != null &&
            p.x.toLong() in box.min.x - 1L..box.max.x + 1L && p.z.toLong() in box.min.z - 1L..box.max.z + 1L
    }

    internal fun farmPlatform(building: CivBuilding) =
        if (building.type == BuildingType.FARM) FarmPlatform(building) else null

    private fun legacyEdgeDistance(bounds: CivBox, p: CivPosition): Long {
        val dx = maxOf(bounds.min.x.toLong() - p.x, p.x.toLong() - bounds.max.x, 0)
        val dz = maxOf(bounds.min.z.toLong() - p.z, p.z.toLong() - bounds.max.z, 0)
        return if (dx != 0L && dz != 0L || dx + dz > MAX_PLATFORM_SHOULDER_CHANGE) 0L else dx + dz
    }

    internal fun validPlatformEdgeCell(building: CivBuilding, cell: CivPlanBlock, roadless: Boolean,
        farm: FarmPlatform? = farmPlatform(building), route: List<CivPosition> = emptyList()): Boolean {
        val p = cell.position
        if (p.x == building.entrance.x && p.z == building.entrance.z || cell.before == cell.after ||
            farm?.protects(p) == true) return false
        if (!roadless && route.isNotEmpty() && CivsStreetGrading.valid(building, route, cell)) return true
        val direct = legacyEdgeDistance(building.bounds, p)
        if (roadless) {
            if (building.type != BuildingType.TOWN_HALL || building.level != 1 || building.phase != BuildingPhase.CONSTRUCTING)
                return false
            val front = CivsAutonomousGeometry.frontage(building)
            val x = p.x.toLong() - building.entrance.x
            val z = p.z.toLong() - building.entrance.z
            if (x * front.x + z * front.z in 0L..3L && abs(x * front.z - z * front.x) <= 1) return false
        }
        val cover = (roadless || route.isNotEmpty()) && hallCover(cell.before)
        if (roadless || direct == 0L || cover) {
            val bounds = farm?.parcel ?: building.bounds
            val cut = p.y > building.anchor.y
            val reach = if (cut && !roadless && route.isNotEmpty()) ROUTED_BANK_REACH else CivsSlopeContour.REACH
            val distance = CivsSlopeContour.distance(bounds, p.x, p.z, reach)
            if (distance !in 1 until reach) return false
            val maxCut = when {
                roadless -> MAX_PLATFORM_SHOULDER_CHANGE
                distance == MAX_ROUTED_BANK_CUT -> 1
                else -> MAX_ROUTED_BANK_CUT
            }
            val old = cell.before.substringBefore('[')
            fun atGrade(step: Long): Boolean {
                val depth = abs(p.y.toLong() - building.anchor.y) - step
                return if (cut) {
                    if (depth == 0L) old in platformGround && cell.after == "minecraft:grass_block[snowy=false]"
                    else cell.after == "minecraft:air" && (depth in 1L..maxCut.toLong() && old in platformGround ||
                        cover && depth in 2L..maxCut + 1L)
                } else (air(cell.before) || cover) &&
                    (if (depth == 0L) cell.after == "minecraft:grass_block[snowy=false]"
                     else depth in 1L until MAX_PLATFORM_SHOULDER_CHANGE.toLong() && cell.after == "minecraft:dirt")
            }
            if (atGrade(distance.toLong())) return true
            // Routed cover was never part of a legacy straight slope.
            if (cover && !roadless) return false
            // A saved straight slope may predate the extra shelf. Its corners were never writable.
            val previous = legacyEdgeDistance(bounds, p)
            return previous > 0L && previous != distance.toLong() && atGrade(previous)
        }
        val old = cell.before.substringBefore('[')
        return when (cell.after) {
            "minecraft:air" -> old in platformGround
            "minecraft:dirt" -> air(cell.before)
            "minecraft:grass_block[snowy=false]" -> air(cell.before) || old in platformGround
            else -> false
        }
    }

    internal fun hallCover(state: String) = state == "minecraft:short_grass" || state == "minecraft:fern" ||
        state == "minecraft:snow[layers=1]"

    private fun signedHallRim(cell: CivPlanBlock, cut: Boolean) =
        if (cut) air(cell.after) && cell.before.substringBefore('[') in platformGround
        else cell.after == "minecraft:dirt" && (air(cell.before) || hallCover(cell.before))

    /** A roadless shoulder must still belong to a two-layer foundation change after capture
     * refreshes the rim's before images, and after reloading the saved plan. No world reads. */
    internal fun linkedHallEdges(building: CivBuilding, edges: Set<CivPosition>,
        blocks: Map<CivPosition, CivPlanBlock>): Boolean {
        val bounds = building.bounds
        val grade = building.anchor.y
        val directions = hashMapOf<Long, Boolean>()
        for (p in edges) {
            val cut = p.y > grade
            val previous = directions.putIfAbsent(civsTerrainKey(p.x, p.z), cut)
            if (previous != null && previous != cut || directions.size > MAX_PLATFORM_SHOULDER_COLUMNS) return false
        }
        // The inverse of eachPlatformBand. East and west own ties. Each step strictly reduces
        // horizontal distance, so checking each immediate parent also proves the whole chain.
        for ((key, cut) in directions) {
            val x = (key shr 32).toInt()
            val z = key.toInt()
            val dx = x - x.coerceIn(bounds.min.x, bounds.max.x)
            val dz = z - z.coerceIn(bounds.min.z, bounds.max.z)
            if (dx == 0 && dz == 0) return false
            val eastWest = abs(dx) >= abs(dz)
            val px = if (eastWest) x - dx.coerceIn(-1, 1) else x
            val pz = if (eastWest) z else z - dz.coerceIn(-1, 1)
            if (px !in bounds.min.x..bounds.max.x || pz !in bounds.min.z..bounds.max.z) {
                if (directions[civsTerrainKey(px, pz)] != cut) return false
            } else for (dy in (if (cut) 1..2 else -1..0)) {
                val cell = blocks[CivPosition(px, grade + dy, pz)] ?: return false
                if (!signedHallRim(cell, cut)) return false
            }
        }
        return true
    }

    /** Visit each band once, with its supporting neighbour already visited. The east/west
     * strips own the diagonal ties, so a corner attaches to the preceding north/south strip. */
    private inline fun eachPlatformBand(bounds: CivBox, reach: Int = CivsSlopeContour.REACH,
        visit: (Int, Int, Int, Int, Int) -> Unit) {
        for (r in 1..reach) {
            for (x in bounds.min.x - r + 1..bounds.max.x + r - 1) {
                val north = bounds.min.z - r
                val south = bounds.max.z + r
                visit(x, north, x, north + 1, CivsSlopeContour.distance(bounds, x, north, reach))
                visit(x, south, x, south - 1, CivsSlopeContour.distance(bounds, x, south, reach))
            }
            for (z in bounds.min.z - r..bounds.max.z + r) {
                val west = bounds.min.x - r
                val east = bounds.max.x + r
                visit(west, z, west + 1, z, CivsSlopeContour.distance(bounds, west, z, reach))
                visit(east, z, east - 1, z, CivsSlopeContour.distance(bounds, east, z, reach))
            }
        }
    }

    /** A founding hall has no incoming route. Only survey the disturbed rim, then prove each
     * candidate in the same native queue as the foundation. The outer height is a probe limit. */
    fun hallShoulders(city: Settlement, building: CivBuilding, surface: CivTerrainSurface,
        access: CivAutonomousAccess): List<CivTerraformColumn> {
        val plan = city.autonomy?.plan
        // A deferred order's terrain is neither a retained street nor part of the hall survey.
        // Do not load its full journal or infer an unclaimed corridor from an incomplete view.
        if (!city.deferredConstruction.isNullOrEmpty() || city.buildings.any { other ->
                other.id != building.id && !other.type.isInfrastructure && other.type in CivsAutonomy.plotTypes &&
                    other.id !in access.routes && other.id.toString() !in plan?.routes.orEmpty()
            }) return emptyList()
        val claimed = buildSet {
            fun reserve(p: CivPosition) { add(civsTerrainKey(p.x, p.z)) }
            addAll(access.roadColumns(city))
            addAll(access.standing(city, building.id).keys)
            for (other in city.buildings) CivsAutonomousGeometry.approach(other).forEach(::reserve)
            for (plot in plan?.plots.orEmpty()) CivsAutonomousGeometry.approach(plot.building).forEach(::reserve)
            city.inventory?.containers.orEmpty().forEach(::reserve)
            for (job in city.forestryJobs.orEmpty().values) {
                reserve(job.root)
                job.roots.forEach(::reserve)
                for (cell in job.cells) reserve(job.position(cell))
            }
            for (route in plan?.routes.orEmpty().values) addAll(roadProfile(route).keys)
            for (route in access.routes.values + plan?.routes.orEmpty().values) addAll(CivsRoadTerraces.banks(route).keys)
        }
        val obstacles = buildList {
            for (other in civsProtectedBuildings(city)) if (other.id != building.id) {
                add(CivsAutonomousGeometry.futureBounds(city, other))
                if (other.type == BuildingType.FARM) {
                    for (field in listOfNotNull(CivsWorksiteLayouts.fieldBounds(other), CivsFarmFields.bounds(other)))
                        add(CivBox(field.min.copy(x = field.min.x - 1, z = field.min.z - 1),
                            field.max.copy(x = field.max.x + 1, z = field.max.z + 1)))
                }
            }
            for (plot in plan?.plots.orEmpty()) if (plot.building.id != building.id) add(plot.envelope)
            addAll(plan?.walls.orEmpty())
            addAll(plan?.gates.orEmpty())
            addAll(access.reservedFortificationPorts)
        }
        val bounds = building.bounds
        val grade = building.anchor.y
        val selected = hashMapOf<Long, CivPosition>()
        return buildList {
            eachPlatformBand(bounds) { x, z, px, pz, distance ->
                if (size >= MAX_PLATFORM_SHOULDER_COLUMNS) return@buildList
                if (distance > MAX_PLATFORM_SHOULDER_CHANGE || !city.contains(x, z) ||
                    civsTerrainKey(x, z) in claimed) return@eachPlatformBand
                val parent = selected[civsTerrainKey(px, pz)] ?: CivPosition(px, grade, pz)
                val origin = if (parent.y == grade) {
                    if (!CivsAutonomousGeometry.horizontalContains(bounds, parent)) return@eachPlatformBand
                    val rim = surface.at(px, pz) ?: return@eachPlatformBand
                    if (!rim.loaded || !rim.natural || abs(rim.groundY - grade) < 2) return@eachPlatformBand
                    rim.groundY
                } else parent.y
                val slope = (origin - grade).coerceIn(-1, 1)
                val p = CivPosition(x, grade + slope * distance, z)
                if (obstacles.any { CivsAutonomousGeometry.horizontalContains(it, p) }) return@eachPlatformBand
                val limit = p.y + slope * MAX_PLATFORM_SHOULDER_CHANGE
                add(CivTerraformColumn(x, z, p.y, limit, limit, supportY = minOf(p.y, limit), platformShoulderFrom = parent))
                selected[civsTerrainKey(x, z)] = p
            }
        }
    }
    private const val PARALLEL_ROAD_COST = 40
    // Crossing a proposed wall should cost more than a detour of one typical town radius.
    private const val PERIMETER_CROSSING_COST = 640
    internal const val SHORT_TERRAIN_RUN = 5
    private const val ROAD_TURN_COST = 6
    private const val ROAD_LEVEL_CHANGE_COST = 40
    private const val ROAD_FLIGHT_START_COST = 48

    /** Remove a loop only before a straight portal crossing. The original solver owns the entire
     * suffix; a paid, currently supported prefix introduces no new street or corridor permission. */
    fun paidApproach(city: Settlement, target: CivBuilding, route: List<CivPosition>, frame: CivSettlementFrame,
        surface: CivTerrainSurface, retained: CivAutonomousAccess, otherPlots: List<CivBox>,
        siblingRoutes: Collection<List<CivPosition>>): CivPaidApproachReuse? {
        if (retained.routes.isEmpty() || route.size !in 3..MAXIMUM_ROUTE_LENGTH || route.last() != target.entrance ||
            city.buildings.none { CivsRules.isDepot(it) && it.entrance == route.first() }) return null
        val edge = route.indexOfFirst { p -> frame.gates.any { CivsAutonomousGeometry.horizontalContains(it.passage, p) } }
        if (edge < 2) return null
        val gate = frame.gates.first { CivsAutonomousGeometry.horizontalContains(it.passage, route[edge]) }
        val alongX = Math.floorMod(gate.side + frame.rotation / 90, 2) == 1
        val depth = if (alongX) gate.passage.max.x - gate.passage.min.x + 1 else gate.passage.max.z - gate.passage.min.z + 1
        if (depth !in 3..9 || edge + depth > route.size) return null
        val passage = route.subList(edge, edge + depth)
        fun axial(p: CivPosition) = if (alongX) p.z == gate.center.z else p.x == gate.center.x
        if (!passage.all { axial(it) && CivsAutonomousGeometry.horizontalContains(gate.passage, it) } ||
            abs(passage.last().x - passage.first().x) + abs(passage.last().z - passage.first().z) != depth - 1) return null
        // One to four steps outside the real opening: exactly the virtual approach that can create a loop.
        val joins = (maxOf(1, edge - 4) until edge).filter { i -> (i until edge).all { axial(route[it]) } &&
            route[i].y == route[i + 1].y }.associateBy { route[it] }
        if (joins.isEmpty()) return null
        val obstacles = frame.wallObstacles + frame.gates.map { it.passage } + otherPlots +
            city.buildings.flatMap { civsRouteObstacles(city, it) } + retained.reservedFortificationPorts.map {
                CivBox(it.min.copy(x = it.min.x - 1, z = it.min.z - 1), it.max.copy(x = it.max.x + 1, z = it.max.z + 1))
            }
        val standing = retained.standing(city, target.id)
        val siblingGrades = siblingRoutes.flatten().groupBy { civsTerrainKey(it.x, it.z) }
        var best: List<CivPosition>? = null
        for ((id, paid) in retained.publicRoutes(city)) {
            val owner = city.building(id) ?: continue
            if (owner.phase != BuildingPhase.ACTIVE || paid.size !in 2..MAXIMUM_ROUTE_LENGTH ||
                paid.first() != route.first() || paid.last() != owner.entrance) continue
            for (i in 1 until paid.size) {
                val p = paid[i]
                val j = joins[p] ?: continue
                if (j <= i || paid[i - 1].y != p.y || route.size - (j - i) >= (best?.size ?: route.size)) continue
                val prefix = paid.take(i + 1)
                if (prefix.any { q ->
                    val key = civsTerrainKey(q.x, q.z)
                    val c = surface.at(q.x, q.z)
                    standing[key] != q || c == null || !c.loaded || !c.natural && !c.dirtPath || c.waterTopY != null ||
                        c.groundY != q.y - 1 || c.topY != c.groundY ||
                        obstacles.any { CivsAutonomousGeometry.horizontalContains(it, q) } ||
                        siblingGrades[key].orEmpty().any { it.y != q.y }
                }) continue
                val combined = prefix + route.drop(j + 1)
                if (combined.map { civsTerrainKey(it.x, it.z) }.distinct().size == combined.size &&
                    combined.zipWithNext().all { (a,b) -> abs(a.x-b.x) + abs(a.z-b.z) == 1 && abs(a.y-b.y) <= 1 })
                    best = combined
            }
        }
        return best?.let { CivPaidApproachReuse(route.toList(), it) }
    }

    /** Compact recovery may keep its four-block raise across at most a hundred columns. */
    fun compactTerrace(building: CivBuilding): Boolean = building.bounds.let { box ->
        (box.max.x.toLong() - box.min.x + 1) * (box.max.z.toLong() - box.min.z + 1) <= COMPACT_TERRACE_COLUMNS
    }

    private fun autonomousPlot(city: Settlement, building: CivBuilding): Boolean =
        city.autonomy != null && building.type in CivsAutonomy.plotTypes && building.type != BuildingType.TOWN_HALL

    private fun unpaidTerrace(city: Settlement, building: CivBuilding): Boolean =
        autonomousPlot(city, building) && city.building(building.id) == null

    /** Queue confirmation publishes a SITE; activation captures its first earthworks afresh. */
    private fun firstPlatform(city: Settlement, building: CivBuilding): Boolean =
        building.level == 1 && autonomousPlot(city, building) && when (city.building(building.id)?.phase) {
            null -> true
            BuildingPhase.SITE -> city.construction == null && city.constructionOrder(building.id) == null &&
                building.id in city.constructionQueue.orEmpty()
            else -> false
        }

    /** A player can also resume a saved SITE directly when the queue is empty. */
    private fun legacySite(city: Settlement, building: CivBuilding): Boolean {
        if (city.autonomy?.plan != null || building.level != 1 || !autonomousPlot(city, building) ||
            city.construction != null || city.constructionOrder(building.id) != null ||
            city.constructionQueue.orEmpty().let { it.isNotEmpty() && building.id !in it }) return false
        val site = city.building(building.id) ?: return false
        return site.phase == BuildingPhase.SITE && (site.bounds == building.bounds ||
            CivsAutonomousGeometry.futureBounds(city, site) == building.bounds) &&
            civsSameBuildingGeometry(site.copy(bounds = building.bounds, phase = building.phase), building)
    }

    /** A median terrace minimises earthworks; nearby levels can avoid filling or ease the connection. */
    fun options(city: Settlement, candidates: List<CivsAutonomousCandidate>, surface: CivTerrainSurface,
        fixed: Boolean = false, standing: Map<Long, CivPosition> = emptyMap(), tryNearbyCut: Boolean = false,
        rejected: (String, CivPosition) -> Unit = { _, _ -> }): List<CivTerraformOption> =
        gradedOptions(city, candidates, surface, standing, null, fixed, tryNearbyCut, rejected = rejected)

    /** A small authored noticeboard or garden can share the crossing grade.
     * Ordinary building pads keep the original limit on both fill depth and volume. */
    fun gradedOptions(city: Settlement, candidates: List<CivsAutonomousCandidate>, surface: CivTerrainSurface,
        standing: Map<Long, CivPosition>, streetFeet: Int?, fixed: Boolean = false, tryNearbyCut: Boolean = false,
        legacyForecast: Boolean = false, rejected: (String, CivPosition) -> Unit): List<CivTerraformOption> = candidates.flatMap { candidate ->
        val b = candidate.building
        // A spare courtyard is optional. Do not pave across a ravine or
        // carve a high cliff just to fit a park. A signed SITE keeps its grade.
        val garden = !fixed && b.type == BuildingType.DECORATION && CivsQuarterGarden.isGarden(b.schematicId) &&
            city.building(b.id) == null
        val limitFill = unpaidTerrace(city, b)
        val preferLowerFill = limitFill && !compactTerrace(b)
        val fillDepth = if (preferLowerFill) LARGE_FILL_DEPTH else COMPACT_FILL_DEPTH
        val ownSite = city.building(b.id)?.takeIf { civsAutonomousHallSite(city, it) }
        val heights = ArrayList<Int>()
        for (x in b.bounds.min.x..b.bounds.max.x) for (z in b.bounds.min.z..b.bounds.max.z) {
            val c = surface.at(x, z)
            if (c == null || !c.loaded) {
                rejected("chunks-unloaded", CivPosition(x, c?.groundY ?: b.anchor.y, z))
                return@flatMap emptyList()
            }
            val ownMarker = (fixed && b.control?.let { it.x == x && it.z == z } == true) ||
                ownSite?.control?.let { it.x == x && it.z == z } == true
            if (!c.natural && !ownMarker) {
                rejected("autonomy-terrain", CivPosition(x, c.groundY, z))
                return@flatMap emptyList()
            }
            heights += if (ownMarker) b.anchor.y else c.groundY
        }
        if (heights.isEmpty()) return@flatMap emptyList()
        heights.sort()
        val median = heights[heights.size / 2]
        val lowest = heights.first()
        fun fillAt(y: Int): Long = heights.sumOf { (y.toLong() - it).coerceAtLeast(0) }
        val fillLimitedGrade = if (limitFill && !fixed) {
            val capped = minOf(median, lowest + fillDepth)
            // At or below the median, a maximum two-block rise fits one layer across the plot.
            (if (preferLowerFill && fillAt(capped) > heights.size) capped - 1 else capped).takeIf { it != median }
        } else null
        val nearbyCut = (median - 1).takeIf { preferLowerFill && tryNearbyCut }
        val apron = if (!fixed && (standing.isNotEmpty() || limitFill && candidates.size > 1))
            CivsAutonomousGeometry.approach(b) else emptyList()
        val retainedFeet = if (standing.isEmpty()) null else apron
            .mapNotNull { standing[civsTerrainKey(it.x, it.z)]?.y }.distinct().singleOrNull()
        val streetGrade = streetFeet?.minus(b.entrance.y - b.anchor.y)?.takeIf {
            abs(heights.first() - it) <= CivsTownStreets.MAX_GRADING && abs(heights.last() - it) <= CivsTownStreets.MAX_GRADING
        }
        // A shelf behind a house is not an ascent on the street in front of it.
        // Prefer a small cut when the apron meets a level cross street. Never
        // raise the whole lot to manufacture a level frontage.
        val levelFront = streetGrade != null && b.type == BuildingType.HOUSE && compactTerrace(b) &&
            median - streetGrade in 1..3 && lowest >= streetGrade && run {
                val front = CivsAutonomousGeometry.frontage(b)
                (-2..2).all { offset ->
                    val x = b.entrance.x + 3 * front.x + offset * front.z
                    val z = b.entrance.z + 3 * front.z - offset * front.x
                    val key = civsTerrainKey(x, z)
                    val c = surface.columns[key]
                    c != null && c.loaded && c.waterTopY == null && (standing[key]?.y ?: (c.groundY + 1)) == streetFeet
                }
            }
        val levels = if (fixed) listOf(b.anchor.y) else (listOf(median, median - 4, median + 4) +
            (if (streetFeet != null && city.autonomy?.plan?.grid != null) listOf(lowest, median - 1, median - 2, median - 3, median - 5, median + 1, median + 2, median + 3) else emptyList()) +
            listOfNotNull(fillLimitedGrade, nearbyCut, retainedFeet?.let { it - (b.entrance.y - b.anchor.y) }, streetGrade)).distinct()
        levels.mapNotNull { y ->
            val building = CivsAutonomousGeometry.atHeight(b, y)
            val maxFill = if (garden) LARGE_FILL_DEPTH else MAXIMUM_CHANGE
            val maxCut = if (garden) CivsTownStreets.MAX_GRADING else MAXIMUM_CHANGE
            if (y - lowest > maxFill || heights.last() - y > maxCut) {
                rejected("autonomy-slope", building.anchor)
                return@mapNotNull null
            }
            if (building.bounds.min.y <= surface.minHeight || building.bounds.max.y >= surface.maxHeight - 2) {
                rejected("outside-world", building.anchor)
                return@mapNotNull null
            }
            if (!building.type.isInfrastructure && !CivsRules.workRouteWithinReach(city, building.entrance)) {
                rejected("work-route-too-long", building.entrance)
                return@mapNotNull null
            }
            val fill = if (preferLowerFill) fillAt(y) else 0L
            val alignedCourt = streetFeet != null && building.entrance.y == streetFeet &&
                (CivsParks.isPublicGarden(building.schematicId) || building.schematicId == CivsPlanBoardBlueprint.SCHEMATIC_ID)
            if (limitFill && (if (alignedCourt) y.toLong() - lowest > COMPACT_FILL_DEPTH
                    else y.toLong() - lowest > fillDepth || fill > heights.size)) {
                rejected("autonomy-slope", building.anchor)
                return@mapNotNull null
            }
            val nearest = sources(city, building).minOfOrNull { source ->
                abs(source.x - building.entrance.x) + abs(source.z - building.entrance.z) +
                    abs(source.y - building.entrance.y) * 3
            } ?: return@mapNotNull null
            val earthwork = heights.sumOf { abs(it - y).toLong() } + fill
            // The flat entrance apron is mandatory too. This is a ranking estimate only:
            // a paid shoulder or a graded step may still prove usable during the real draft.
            val apronCost = if (!limitFill || candidates.size == 1) 0L else apron.sumOf { p ->
                val key = civsTerrainKey(p.x, p.z)
                val column = surface.columns[key]
                when {
                    key in standing || CivsAutonomousGeometry.horizontalContains(b.bounds, p) -> 0L
                    column == null || !column.loaded || !column.natural -> MAXIMUM_CHANGE + 1L
                    else -> abs(column.groundY.toLong() - (building.entrance.y - 1))
                }
            }
            val viewCost = if (!legacyForecast && limitFill && !fixed && candidates.size > 1 && b.type == BuildingType.PLAN_BOARD &&
                b.schematicId == CivsPlanBoardBlueprint.SCHEMATIC_ID) {
                val hall = city.buildings.firstOrNull { it.type == BuildingType.TOWN_HALL }?.entrance
                val drop = if (hall == null) 0 else abs(hall.y - building.entrance.y)
                boardViewCost(building, surface) + (drop - 1).coerceAtLeast(0) * 48L
            } else 0L
            val court = streetFeet != null && (b.type == BuildingType.PLAN_BOARD || CivsParks.isPublicGarden(b.schematicId))
            val steps = if (court || levelFront) abs(building.entrance.y - requireNotNull(streetFeet)) else 0
            CivTerraformOption(building, earthwork + nearest * 4L + candidate.locationCost + apronCost + viewCost,
                candidate.streetFrontage, candidate.spatialPriority + steps, gradeCost = if (preferLowerFill) earthwork else 0)
        }
    }.sortedWith(terraceOrder)

    /** The map sits two blocks behind the entrance. Fitting it on screen takes about six blocks.
     * Prefer room beyond the three-deep apron without claiming or flattening those cells. */
    private fun boardViewCost(board: CivBuilding, surface: CivTerrainSurface): Long {
        val entry = board.entrance
        val front = CivsAutonomousGeometry.frontage(board)
        val grade = entry.y - 1L
        var cost = 0L
        for (side in -2..2) {
            var previous = grade
            for (depth in 4..6) {
                val column = surface.at(entry.x + front.x * depth + front.z * side,
                    entry.z + front.z * depth - front.x * side)
                // A survey without a water probe can only say the ground is unknown.
                // A previously paved path is classified separately and is still walkable.
                if (column == null || !column.loaded || column.waterTopY != null || !column.natural && !column.dirtPath) {
                    cost += 4
                    previous = grade
                    continue
                }
                val y = column.groundY.toLong()
                cost += 2 * (maxOf(abs(y - previous), abs(y - grade)) - 1).coerceIn(0L, 3L)
                previous = y
            }
        }
        return cost
    }

    private val terraceOrder = compareBy<CivTerraformOption> { it.spatialPriority }
        .thenBy { it.gradeCost }.thenByDescending { it.streetFrontage }
        .thenBy { it.effort }.thenBy { it.building.entrance.x }
        .thenBy { it.building.entrance.z }.thenBy { it.building.anchor.y }

    /** Compare only the admitted shortlist. The single-footprint eligibility check must stay cheap. */
    fun preferGentleEdges(city: Settlement, options: List<CivTerraformOption>, surface: CivTerrainSurface): List<CivTerraformOption> {
        if (options.size < 2 || !unpaidTerrace(city, options.first().building)) return options
        val ranked = options.toMutableList()
        for ((index, option) in options.withIndex()) {
            val compact = compactTerrace(option.building)
            if (!compact && option.gradeCost == 0L) continue
            val cost = exposedFaceCost(option.building, surface)
            if (cost != 0L) ranked[index] = option.copy(effort = option.effort + cost,
                gradeCost = if (compact) option.gradeCost else option.gradeCost + cost)
        }
        ranked.sortWith(terraceOrder)
        return ranked
    }

    /** Penalise new walls above one step, using soil heights so a canopy or existing cliff adds no cost. */
    private fun exposedFaceCost(building: CivBuilding, surface: CivTerrainSurface): Long {
        val box = building.bounds
        val grade = building.anchor.y
        fun edge(x: Int, z: Int, dx: Int, dz: Int): Long {
            val inside = surface.at(x, z) ?: return 0
            if (inside.groundY == grade) return 0
            val outside = surface.at(x + dx, z + dz) ?: return 0
            if (!outside.loaded || !outside.natural || outside.waterTopY != null) return 0
            val prior = abs(outside.groundY.toLong() - inside.groundY)
            val rise = abs(outside.groundY.toLong() - grade)
            val extra = (rise - maxOf(1L, prior)).coerceAtLeast(0)
            return extra * extra
        }
        var cost = 0L
        for (x in box.min.x..box.max.x) cost += edge(x, box.min.z, 0, -1) + edge(x, box.max.z, 0, 1)
        for (z in box.min.z..box.max.z) cost += edge(box.min.x, z, -1, 0) + edge(box.max.x, z, 1, 0)
        return cost
    }

    // The full three-wide paid road outlives the forecast. Its centre cannot
    // run flush with a reserved garden, even on a gate connector or a bend.
    private fun streetObstacles(city: Settlement, owner: CivBuilding): List<CivBox> {
        if (owner.schematicId != CivsHallGarden.ID && !CivsQuarterGarden.isGarden(owner.schematicId)) return civsRouteObstacles(city, owner)
        val box = owner.bounds
        return listOf(CivBox(box.min.copy(x = box.min.x - 1, z = box.min.z - 1),
            box.max.copy(x = box.max.x + 1, z = box.max.z + 1)))
    }

    fun draft(city: Settlement, option: CivTerraformOption, surface: CivTerrainSurface,
        access: CivAutonomousAccess = CivAutonomousAccess(), additionalObstacles: List<CivBox> = emptyList(),
        infrastructureFloors: Map<Long, Int> = emptyMap(), reservedRoute: List<CivPosition>? = null,
        preferredRoads: Set<Long> = emptySet(), waterFoundations: List<CivWaterFoundation> = emptyList(),
        reservedShoulders: Set<Long> = emptySet(),
        protectedRoadColumns: Set<Long>? = null,
        paidGateFloors: List<CivPosition> = emptyList(),
        proposedPerimeter: LongOpenHashSet? = null,
        plannedFloors: Map<Long, CivPosition> = emptyMap(),
        inspectRoute: (CivRouteSearchStats) -> Unit = {}): CivTerraformDraft {
        val building = option.building
        if (!building.type.isInfrastructure && access.reservedFortificationPorts.any {
                CivsAutonomousGeometry.overlaps(building.bounds, it) }) throw CivsRejection("building-overlap")
        val waterColumns = civsWaterFoundationColumns(building, waterFoundations)
        waterColumns.values.forEach { f ->
            val native = surface.at(f.x, f.z) ?: throw CivsRejection("autonomy-terrain")
            if (!native.loaded) throw CivsRejection("chunks-unloaded")
            if (native.natural || native.waterTopY != f.waterTopY || native.waterBottomY != f.bottomY ||
                infrastructureFloors[civsTerrainKey(f.x, f.z)] != f.floorY) throw CivsRejection("autonomy-terrain")
        }
        val standing = access.standing(city, building.id)
        val newPlot = firstPlatform(city, building)
        val pinned = city.inventory?.mode == CivStorageMode.PHYSICAL && legacySite(city, building)
        val reservedPlot = newPlot && city.inventory?.mode == CivStorageMode.PHYSICAL &&
            city.autonomy?.plan?.routes?.containsKey(building.id.toString()) == true
        val protectedRoads = when {
            paidGateFloors.isNotEmpty() -> protectedRoadColumns.orEmpty() + access.roadColumns(city)
            // A forecast passes the real city's paid set, possibly empty. Its
            // projected ACTIVE warehouses have no paid shoulders of their own.
            (newPlot || pinned) && city.inventory?.mode == CivStorageMode.PHYSICAL && protectedRoadColumns == null &&
                (access.routes.isNotEmpty() || reservedPlot) -> access.builtRoadColumns(city)
            access.pavedWalks.isNotEmpty() -> protectedRoadColumns.orEmpty() + access.pavedWalks
            else -> protectedRoadColumns.orEmpty()
        }
        val gateFloors = if (paidGateFloors.isEmpty()) emptyMap() else {
            val proven = provePaidGateFloors(building, surface, access, protectedRoads)
            if (paidGateFloors != proven) throw CivsRejection("gate-paid-floor")
            proven.associateBy { civsTerrainKey(it.x, it.z) }
        }
        // Older towns could confirm a site beside a narrow path before adopting
        // a plan. The nominal third lane may still be bare, level ground. Leave
        // that column preserved in add(), never extend this to a new proposal.
        fun untouchedWing(key: Long): Boolean {
            if (!pinned || key in standing || key in access.pavedWalks) return false
            val column = surface.columns[key] ?: return false
            return column.loaded && column.natural && !column.dirtPath &&
                column.waterTopY == null && column.hasRoadGrade(building.anchor.y) &&
                access.infrastructure.none { piece -> piece.transit.any { civsTerrainKey(it.x, it.z) == key } }
        }
        if (protectedRoads.isNotEmpty() && (building.bounds.min.x..building.bounds.max.x).any { x ->
                (building.bounds.min.z..building.bounds.max.z).any { z ->
                    val key = civsTerrainKey(x, z)
                    key in protectedRoads && key !in gateFloors && !untouchedWing(key)
                }
            }) throw CivsRejection("building-overlap")
        val preservedDirtPaths = buildMap<Long, Int> {
            access.routes.values.flatten().forEach { feet -> for (dx in -1..1) for (dz in -1..1) {
                val x = feet.x + dx; val z = feet.z + dz
                val native = surface.at(x, z)
                if (native?.loaded == true && native.dirtPath && abs(native.groundY.toLong() - (feet.y.toLong() - 1)) <= 1 &&
                    (building.type == BuildingType.GATE || native.topY == native.groundY &&
                        !CivsAutonomousGeometry.horizontalContains(building.bounds, CivPosition(x, native.groundY, z))))
                    put(civsTerrainKey(x, z), native.groundY)
            } }
        }
        if (!building.type.isInfrastructure && standing.values.any { CivsAutonomousGeometry.horizontalContains(building.bounds, it) })
            throw CivsRejection("building-overlap")
        val obstacles = civsProtectedBuildings(city).filter { it.id != building.id }
            .flatMap { streetObstacles(city, it) }.distinct().toList()
        // Port reservations own a future five-wide wall. Ordinary three-wide approaches keep one shoulder away too.
        val portObstacles = if (building.type.isInfrastructure) emptyList() else access.reservedFortificationPorts.map {
            CivBox(it.min.copy(x = it.min.x - 1, z = it.min.z - 1), it.max.copy(x = it.max.x + 1, z = it.max.z + 1))
        }
        val routeObstacles = obstacles + additionalObstacles + portObstacles
        val routeFailures = sortedMapOf<String, Int>()
        // Paid centrelines are immutable even outside perimeter planning.
        // Future SITE routes can still be graded, so keep them out of this check.
        val checkedRoads by lazy {
            LongOpenHashSet(protectedRoads).apply {
                fun include(feet: CivPosition) {
                    val key = civsTerrainKey(feet.x, feet.z)
                    if (key in standing) add(key)
                }
                for (owner in city.buildings) if (owner.phase == BuildingPhase.ACTIVE && owner.id != building.id) {
                    access.routes[owner.id]?.forEach(::include)
                    owner.transit?.forEach(::include)
                }
            }
        }
        val axes = roadReservations(city, building)
        val reserved: (Long) -> Boolean = if (reservedShoulders.isEmpty()) axes
            else { key -> key in reservedShoulders || axes(key) }
        if (unpaidTerrace(city, building) && city.inventory?.mode == CivStorageMode.PHYSICAL && reservedRoute == null) {
            // A route around the back of the block cannot repair a doorstep that
            // rises more than one block per step above its retained frontage.
            val front = CivsAutonomousGeometry.frontage(building)
            val entry = building.entrance
            for (i in 1..2) {
                val fixed = standing[civsTerrainKey(entry.x + front.x * i, entry.z + front.z * i)] ?: continue
                if (abs(fixed.y.toLong() - entry.y) > i) throw CivsRejection("autonomy-no-path")
            }
        }
        val preparedRoute by lazy {
            RoutePreparation(surface, standing, preferredRoads, building, checkedRoads, proposedPerimeter, reserved, plannedFloors)
        }
        // A short facing link may lack room to grade into the flat apron; the ordinary guarded search can approach from the side.
        val candidate = reservedRoute?.also { points ->
            if (points.isEmpty() || points.size > MAXIMUM_ROUTE_LENGTH || points.last() != building.entrance ||
                points.first() !in sources(city, building) || points.any { p ->
                    routeObstacles.any { CivsAutonomousGeometry.horizontalContains(it, p) }
                } || points.zipWithNext().any { (a, b) -> abs(a.x - b.x) + abs(a.z - b.z) != 1 || abs(a.y - b.y) > 1 })
                throw CivsRejection("autonomy-no-path")
        } ?: (if (option.streetFrontage) frontageRoute(city, building, surface, access, routeObstacles, standing, preferredRoads, inspectRoute, preparedRoute)
        else null) ?: sources(city, building).asSequence().mapNotNull {
            route(city, building, surface, routeObstacles, standing, it, preferredRoads, inspectRoute,
                prepared = preparedRoute, preferSharedTrunk = unpaidTerrace(city, building)) { reason ->
                routeFailures.merge(reason, 1, Int::plus)
            }
        }.firstOrNull() ?: throw CivsRejection("autonomy-no-path",
            mapOf("stage" to "route-search") + routeFailures.mapValues { it.value.toString() })
        // A reservation has an existing route witness. New journals can pay for the straight entry from the outset.
        val route = if (reservedRoute != null) candidate else
            freshEntranceRoute(city, building, candidate, surface, access, routeObstacles, standing, checkedRoads)
        if (route.any { civsTerrainKey(it.x, it.z) in waterColumns }) throw CivsRejection("autonomy-no-path")
        val columns = linkedMapOf<Long, CivTerraformColumn>()
        val wallRoadProfiles by lazy {
            city.buildings.asSequence().filter { it.phase == BuildingPhase.ACTIVE && !it.type.isInfrastructure }
                .mapNotNull { access.routes[it.id] }.map { roadProfile(it).mapValues { (_, floor) -> floor.y } }.toList()
        }
        val centerline = route.associateBy { civsTerrainKey(it.x, it.z) }
        val profile = roadProfile(route)
        val crossing = CivsGateCrossing.from(city, building.type, route, profile)
        val crossingFloor = crossing?.level(route)
        val wetGate = crossingFloor != null && crossing.water(surface) != null
        fun gateWater(x: Int, z: Int, native: CivTerrainSurfaceColumn, ground: Int) =
            wetGate && crossing.covers(x, z) && native.openWater() && native.groundY <= ground
        val crossingRoadbed = CivsRoadFork.retainedRoadbed(city, building, access, route)
        fun add(x: Int, z: Int, ground: Int, floor: Int, preserve: Boolean = false, visibleFillLimit: Int? = null) {
            if (!city.contains(x, z) || obstacles.any { CivsAutonomousGeometry.horizontalContains(it, CivPosition(x, ground, z)) })
                throw CivsRejection("building-overlap")
            val native = surface.at(x, z) ?: throw CivsRejection("autonomy-no-path")
            if (!native.loaded) throw CivsRejection("chunks-unloaded")
            val key = civsTerrainKey(x, z)
            gateFloors[key]?.let {
                if (ground != it.y || floor != it.y) throw CivsRejection("gate-paid-floor")
            }
            val protected = standing[key]
            if (protected != null && ground != protected.y - 1) throw CivsRejection("autonomy-no-path",
                mapOf("stage" to "retained-grade", "x" to "$x", "z" to "$z",
                    "floor" to "$ground", "retained" to "${protected.y - 1}"))
            val pathFloor = preservedDirtPaths[key]?.takeIf {
                if (building.type == BuildingType.GATE) abs(it.toLong() - ground) <= 1 else it == ground
            }
            val publicRoad = key in protectedRoads
            if (publicRoad && protected == null && !native.hasRoadGrade(ground)) throw CivsRejection("autonomy-no-path",
                mapOf("stage" to "retained-road-grade", "x" to "$x", "z" to "$z"))
            val retained = preserve || protected != null || pathFloor != null || publicRoad
            val targetGround = if (protected == null && pathFloor != null) pathFloor else ground
            val targetFloor = if (pathFloor != null) targetGround else floor
            val control = building.control?.let { it.x == x && it.z == z } == true && city.building(building.id) != null
            // A wall can consume its paid road's exact shoulder, through ordinary mutable native capture.
            val ownWallShoulder = building.type == BuildingType.WALL && !retained && native.dirtPath &&
                native.topY == ground && native.groundY == ground && floor == ground &&
                CivsAutonomousGeometry.horizontalContains(building.bounds, CivPosition(x, ground, z)) &&
                wallRoadProfiles.any { it[key] == ground &&
                    CivsSettlementLayout.pathPavement(CivPosition(x, ground, z), it, city.style) == "minecraft:dirt_path" }
            if (!retained && !native.natural && !control && !ownWallShoulder && !gateWater(x, z, native, ground))
                throw CivsRejection("autonomy-terrain")
            if (!retained && abs(native.groundY - ground) > MAXIMUM_CHANGE) throw CivsRejection("autonomy-slope")
            if (targetFloor <= surface.minHeight || targetGround + 2 >= surface.maxHeight) throw CivsRejection("outside-world")
            if (!retained && visibleFillLimit != null && targetGround.toLong() - native.groundY > visibleFillLimit)
                throw CivsRejection("autonomy-slope", mapOf("stage" to "approach-fill", "x" to "$x", "z" to "$z",
                    "floor" to "$targetGround", "surface" to "${native.groundY}"))
            val existing = columns[key]
            // Existing entrances and roads keep their whole column, including support below the surface.
            if (existing?.preserve == true) return
            // The grade can be a few layers above a thawed channel. Only
            // this reserved crossing gets extra depth within the capture cap.
            val depth = if (!retained && crossing?.covers(x, z) == true) CivsGateCrossing.DEPTH else MAXIMUM_CHANGE
            columns[key] = CivTerraformColumn(x, z, targetGround, targetFloor, native.topY, retained,
                supportY = targetFloor - depth, gatePost = wetGate && crossing.footing(x, z),
                verifyUnpavedVerge = pinned && publicRoad && x in building.bounds.min.x..building.bounds.max.x &&
                    z in building.bounds.min.z..building.bounds.max.z)
        }
        // Centreline first establishes the exact grade; shoulders follow the nearest route cell.
        // Both are interleaved by progress, so a worker never needs a future terrace to start work.
        route.forEachIndexed { index, point ->
            val ground = point.y - 1
            add(point.x, point.z, ground, ground, index == 0)
            for (dx in -1..1) for (dz in -1..1) {
                if (dx == 0 && dz == 0) continue
                val x = point.x + dx; val z = point.z + dz
                val key = civsTerrainKey(x, z)
                if (key in centerline || key in columns || key in standing || key in reservedShoulders || key in protectedRoads ||
                    key in crossingRoadbed || CivsAutonomousGeometry.horizontalContains(building.bounds, CivPosition(x, ground, z)) ||
                    routeObstacles.any { CivsAutonomousGeometry.horizontalContains(it, CivPosition(x, ground, z)) }) continue
                // Unavailable shoulder terrain does not invalidate a safe centre corridor. It is
                // left untouched; native body/step validation remains authoritative.
                val native = surface.at(x, z)
                val shoulderGround = profile.getValue(key).y
                if (native == null || !native.loaded || abs(native.groundY - shoulderGround) > MAXIMUM_CHANGE ||
                    !native.natural && !gateWater(x, z, native, shoulderGround)) continue
                add(x, z, shoulderGround, shoulderGround)
            }
        }
        // Dry ground on the two outer strips belongs to the future gate.
        // Settle exposed water and low ice here without widening the street.
        if (wetGate) {
            val grade = crossingFloor
            // A blocked shoulder cannot be silently omitted. All fifteen
            // transit floors must be present before the gate can inherit them.
            for (u in -2..2) for (v in -1..1) {
                val p = crossing.at(u, v)
                val key = civsTerrainKey(p.x, p.z)
                val floor = columns[key]
                if (profile[key]?.y != grade || floor?.groundY != grade)
                    throw CivsRejection("autonomy-no-path", mapOf("stage" to "gate-width"))
            }
            for (u in -2..2) for (v in intArrayOf(-2, 2)) {
                val p = crossing.at(u, v)
                val key = civsTerrainKey(p.x, p.z)
                val c = surface.columns[key] ?: throw CivsRejection("autonomy-no-path")
                if (!c.loaded) throw CivsRejection("chunks-unloaded")
                if (c.groundY >= grade && !c.openWater()) continue
                if (key in standing || key in protectedRoads || key in reservedShoulders ||
                    key in crossingRoadbed || key in columns || key in profile ||
                    portObstacles.any { CivsAutonomousGeometry.horizontalContains(it, p) } ||
                    additionalObstacles.any { CivsAutonomousGeometry.horizontalContains(it, p) && !crossing.postReservation(it) })
                    throw CivsRejection("building-overlap")
                add(p.x, p.z, grade, grade)
            }
        }
        // A stair cheek is outside the three walking lanes. Where it would wall in the
        // new courtyard, let the signed plot slope meet the road instead.
        fun crowdsPlot(p: CivPosition): Boolean {
            if (!newPlot || p.y <= building.anchor.y + 1) return false
            val box = building.bounds
            val steps = abs(p.x - p.x.coerceIn(box.min.x, box.max.x)) + abs(p.z - p.z.coerceIn(box.min.z, box.max.z))
            return steps in 1..2 && steps < p.y - building.anchor.y
        }
        val banks = CivsRoadTerraces.banks(route)
        val naturalJoins = hashSetOf<Long>()
        for ((key, bank) in banks) {
            if (crossing?.bank(bank.x, bank.z) == true) continue
            if (key in columns || key in standing || key in reservedShoulders || key in protectedRoads || key in crossingRoadbed ||
                !city.contains(bank.x, bank.z) || CivsAutonomousGeometry.horizontalContains(building.bounds, bank) ||
                routeObstacles.any { CivsAutonomousGeometry.horizontalContains(it, bank) }) continue
            val native = surface.at(bank.x, bank.z) ?: continue
            if (crowdsPlot(bank)) {
                // A corner can already meet both grades. Keep its natural step.
                if (native.groundY == bank.y - 1 && !crowdsPlot(bank.copy(y = native.groundY))) naturalJoins += key
                continue
            }
            // Leave a higher natural hillside in place. The cheek only closes a shallow exposed side.
            if (!native.loaded || !native.natural || native.waterTopY != null ||
                bank.y - native.groundY !in 0..CivsRoadTerraces.MAX_BANK_FILL) continue
            add(bank.x, bank.z, bank.y, bank.y)
        }
        // A short crown may meet a one-step descent before returning to grade. Only a
        // new plot may taper these extra banks, never into another street or reservation.
        val existingRoads by lazy { access.roadColumns(city) }
        val cuts = linkedMapOf<Long, CivTerraformColumn>()
        fun freeBank(x: Int, z: Int): Boolean {
            if (civsTerrainKey(x, z) in existingRoads) return false
            for (dx in -1..1) for (dz in -1..1) {
                val key = civsTerrainKey(x + dx, z + dz)
                val c = surface.columns[key] ?: return false
                if (!c.loaded || !c.natural || c.dirtPath || c.waterTopY != null || c.topY != c.groundY ||
                    key in preferredRoads || reserved(key) || key in standing ||
                    proposedPerimeter?.contains(key) == true) return false
            }
            return true
        }
        var start = 0
        while (start < route.size) {
            val point = route[start]
            val ground = point.y - 1
            if (surface.at(point.x, point.z)!!.groundY <= ground) { start++; continue }
            var end = start + 1
            while (end < route.size && route[end].y == point.y &&
                surface.at(route[end].x, route[end].z)!!.groundY > ground) end++
            val before = route.getOrNull(start - 1)
            val after = route.getOrNull(end)
            val flat = before?.y == point.y && after?.y == point.y
            if (end - start <= SHORT_TERRAIN_RUN && before != null && after != null &&
                (flat || newPlot && (before.y == point.y && after.y == ground || before.y == ground && after.y == point.y)) &&
                surface.at(before.x, before.z)!!.groundY <= ground &&
                surface.at(after.x, after.z)!!.groundY <= ground &&
                (start until end).all { surface.at(route[it].x, route[it].z)!!.groundY <= ground + 3 }) {
                for (index in start until end) for (dx in -3..3) for (dz in -3..3) {
                    val x = route[index].x + dx; val z = route[index].z + dz
                    val key = civsTerrainKey(x, z)
                    val shoulder = ground + (maxOf(abs(dx), abs(dz)) - 2).coerceAtLeast(0)
                    if (key in profile || key in standing || key in reservedShoulders || key in protectedRoads || !city.contains(x, z) ||
                        CivsAutonomousGeometry.horizontalContains(building.bounds, CivPosition(x, shoulder, z)) ||
                        routeObstacles.any { CivsAutonomousGeometry.horizontalContains(it, CivPosition(x, shoulder, z)) }) continue
                    val native = surface.at(x, z)
                    if (native == null || !native.loaded || !native.natural || native.groundY !in shoulder + 1..ground + 3 ||
                        columns[key]?.groundY?.let { it <= shoulder } == true) continue
                    if (crossing?.bank(x, z) == true) continue
                    if (!newPlot) add(x, z, shoulder, shoulder)
                    else if (key !in columns && shoulder > surface.minHeight && native.groundY + 2 < surface.maxHeight &&
                        cuts[key]?.groundY?.let { it <= shoulder } != true && freeBank(x, z))
                        cuts[key] = CivTerraformColumn(x, z, shoulder, shoulder, native.groundY, supportY = shoulder,
                            bankCut = if (flat) CivRoadBankCut.LEVEL else CivRoadBankCut.LANDING)
                }
            }
            start = end
        }
        val apronFillLimit = LARGE_FILL_DEPTH.takeIf { unpaidTerrace(city, building) && !compactTerrace(building) }
        // An old side-fed reservation must remain walkable until construction finishes and upkeep adopts its new surface.
        val entrancePath = access.entrancePath(city, building, route)?.takeUnless { it.sideFed }
        val approach = entrancePath?.floors ?: CivsAutonomousGeometry.approach(building, route)
        approach.forEach { point ->
            // The route already validates and preserves any shared lane. Its other columns are
            // outside the mandatory footprint and must not be raised to the new doorstep.
            if (civsTerrainKey(point.x, point.z) in protectedRoads) return@forEach
            val grade = entrancePath?.floor(point.x, point.z)?.y ?: approachFloor(route, point)?.y ?: building.entrance.y - 1
            add(point.x, point.z, grade, grade,
                point.x == route.first().x && point.z == route.first().z, visibleFillLimit = apronFillLimit)
        }
        val floor = minOf(building.anchor.y, building.bounds.min.y - 1)
        for (x in building.bounds.min.x..building.bounds.max.x) for (z in building.bounds.min.z..building.bounds.max.z)
            if (building.type.isInfrastructure) {
                if (civsTerrainKey(x, z) in waterColumns) continue // Paid blueprint cells own this complete foundation.
                val ground = infrastructureFloors[civsTerrainKey(x, z)] ?: throw CivsRejection("invalid-plan")
                add(x, z, ground, ground)
            } else add(x, z, building.anchor.y, floor)
        val count = columns.values.sumOf {
            (maxOf(it.surfaceY, it.groundY) + 2 - maxOf(surface.minHeight, it.floorY - MAXIMUM_CHANGE) + 1).toLong()
        }
        if (count > MAXIMUM_CAPTURE_CELLS) throw CivsRejection("autonomy-search-budget")
        if (newPlot) {
            var capture = columns.values.sumOf { maxOf(it.surfaceY, it.groundY).toLong() - it.supportY + 3 }
            // A reservation pays for its verges just once, during first construction.
            // Never widen an old street in a maintenance pass or while scoring alternatives.
            val adopted = reservedPlot && city.autonomy.plan.routes[building.id.toString()] == route
            if (adopted) {
                val farm = farmPlatform(building)
                val crossings by lazy { CivsStreetGrading.gardenCrossings(city, building) }
                val continuation by lazy { CivsStreetGrading.gardenContinuation(city, route) }
                capture += CivsStreetGrading.append(city, route, surface, columns, banks, MAXIMUM_CAPTURE_CELLS - capture,
                    { key -> key in preferredRoads || axes(key) }) { p, walk ->
                    val key = civsTerrainKey(p.x, p.z)
                    key in profile || key in standing || key in protectedRoads || key in existingRoads || key in crossingRoadbed ||
                        (key in preferredRoads || reserved(key)) && !(walk && p in crossings ||
                            !walk && key !in reservedShoulders && key !in preferredRoads &&
                            surface.columns.getValue(key).groundY > p.y && p in continuation) ||
                        proposedPerimeter?.contains(key) == true || farm?.protects(p) == true || crowdsPlot(p) ||
                        routeObstacles.any { CivsAutonomousGeometry.horizontalContains(it, p) }
                }
            }
            // Group whole columns by the same nearest row as civsTerraformBatches.
            // Mandatory earthworks win both their columns and the capture budget.
            if (cuts.isNotEmpty()) {
                val rows = cuts.values.groupBy { c -> route.indices.minBy { i ->
                    abs(route[i].x - c.x) + abs(route[i].z - c.z)
                } }
                for (i in route.indices) for (c in rows[i].orEmpty()) {
                    val key = civsTerrainKey(c.x, c.z)
                    if (key in columns || columns.size >= MAXIMUM_SURFACE_COLUMNS) continue
                    val reads = c.surfaceY - c.supportY + 3
                    if (capture + reads > MAXIMUM_CAPTURE_CELLS) continue
                    columns[key] = c
                    capture += reads
                }
            }
            val limit = minOf(MAX_PLATFORM_SHOULDER_COLUMNS, MAXIMUM_SURFACE_COLUMNS - columns.size,
                ((MAXIMUM_CAPTURE_CELLS - capture) / (MAX_ROUTED_BANK_CUT + 3)).toInt())
            if (limit > 0) {
                val gardenFloors by lazy { CivsStreetGrading.unsharedGardenFloors(city) }
                appendPlatformShoulders(city, building, surface, columns, routeObstacles, limit) { key, grade, native ->
                    key in standing || key in protectedRoads || key in preferredRoads || key in existingRoads ||
                        key in profile || key in crossingRoadbed || key in plannedFloors ||
                        proposedPerimeter?.contains(key) == true || key in reservedShoulders || key in naturalJoins ||
                        reserved(key) && !(adopted && grade < native && gardenFloors[key]?.let { floor ->
                            // One last block of natural turf can form a wall until the next road is built.
                            // Trim only that lip above the future bed. Never lower the reserved floor.
                            floor == grade || native == grade + 1 && grade - floor in 1..2
                        } == true)
                }
            }
        }
        return CivTerraformDraft(building, columns.values.toList(), route, building.anchor.y, access, waterFoundations.toList(),
            paidGateFloors = gateFloors.values.toList(),
            finishStreet = reservedPlot && city.autonomy.plan.routes[building.id.toString()] == route)
    }

    /** Extend an artificial cut or fill into proven natural terrain. */
    private fun appendPlatformShoulders(city: Settlement, building: CivBuilding, surface: CivTerrainSurface,
        columns: MutableMap<Long, CivTerraformColumn>, obstacles: List<CivBox>, limit: Int, protected: (Long, Int, Int) -> Boolean) {
        val bounds = building.bounds
        val farm = farmPlatform(building)
        var added = 0
        eachPlatformBand(bounds, ROUTED_BANK_REACH) { x, z, px, pz, distance ->
            if (added >= limit) return
            val key = civsTerrainKey(x, z)
            if (distance >= ROUTED_BANK_REACH || key in columns || !city.contains(x, z)) return@eachPlatformBand
            val parent = columns[civsTerrainKey(px, pz)] ?: return@eachPlatformBand
            val first = parent.platformShoulderFrom == null
            if (parent.preserve || first && (px !in bounds.min.x..bounds.max.x ||
                    pz !in bounds.min.z..bounds.max.z)) return@eachPlatformBand
            val native = surface.at(x, z) ?: return@eachPlatformBand
            if (!native.loaded || !native.natural || native.waterTopY != null || native.dirtPath) return@eachPlatformBand
            val original = if (first) surface.at(px, pz)?.groundY ?: return@eachPlatformBand else parent.floorY
            val direction = (parent.groundY - native.groundY).coerceIn(-1, 1)
            val ground = building.anchor.y - direction * distance
            // Only shave the last block of a six-high cut. Fills and steeper native
            // cliffs never acquire a wider footprint from this extra contour.
            if (distance == MAX_ROUTED_BANK_CUT && (direction >= 0 || native.groundY != ground + 1)) return@eachPlatformBand
            val limitHere = if (direction < 0) MAX_ROUTED_BANK_CUT else MAX_PLATFORM_SHOULDER_CHANGE
            if ((parent.groundY - original) * direction < (if (first) 2 else 1) ||
                (ground - native.groundY) * direction !in 1..limitHere || protected(key, ground, native.groundY)) return@eachPlatformBand
            val support = minOf(ground, native.groundY)
            val point = CivPosition(x, ground, z)
            if (support <= surface.minHeight || maxOf(ground, native.groundY) + 2 >= surface.maxHeight ||
                obstacles.any { CivsAutonomousGeometry.horizontalContains(it, point) } ||
                farm?.protects(point) == true) return@eachPlatformBand
            // Native capture proves two clear cells above the higher floor. Keep any canopy beyond that band.
            columns[key] = CivTerraformColumn(x, z, ground, native.groundY, native.groundY, supportY = support,
                platformShoulderFrom = CivPosition(px, parent.groundY, pz))
            added++
        }
    }

    internal fun connection(city: Settlement, building: CivBuilding, surface: CivTerrainSurface,
        access: CivAutonomousAccess, additionalObstacles: List<CivBox>,
        inspectRoute: (CivRouteSearchStats) -> Unit = {}, frontage: CivPosition? = null,
        streets: List<CivRouteStreet> = emptyList(), protectedRoadColumns: Set<Long> = emptySet()): List<CivPosition> {
        require(streets.size <= 8)
        val portObstacles = if (building.type.isInfrastructure) emptyList() else access.reservedFortificationPorts.map {
            CivBox(it.min.copy(x = it.min.x - 1, z = it.min.z - 1), it.max.copy(x = it.max.x + 1, z = it.max.z + 1))
        }
        val obstacles = city.buildings.filter { it.id != building.id }
            .flatMap { streetObstacles(city, it) } + additionalObstacles + portObstacles
        val standing = access.standing(city, building.id)
        // Only actual previously calculated routes participate in the existing shared-road
        // discount. The preferred axes themselves never enter standing or surface authority.
        val preferred = if (streets.isEmpty()) emptySet() else access.publicRoutes(city).values.flatten()
            .mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
        // Gate alignment reroutes the *unpaid* proposal. Keep every paid shoulder
        // and sidewalk at its captured grade, including the final approach to the door.
        val checked = protectedRoadColumns as? LongOpenHashSet ?: LongOpenHashSet(protectedRoadColumns)
        val prepared = RoutePreparation(surface, standing, preferred, building, checked, reserved = roadReservations(city, building))
        val arrival = frontage?.let { join ->
            val entry = building.entrance
            val length = abs(join.x - entry.x) + abs(join.z - entry.z)
            require(join.y == entry.y && length in 1..6 && (join.x == entry.x || join.z == entry.z))
            val dx = (entry.x - join.x).coerceIn(-1, 1); val dz = (entry.z - join.z).coerceIn(-1, 1)
            (1..length).map { join.copy(x = join.x + dx * it, z = join.z + dz * it) }
        }.orEmpty()
        val candidate = sources(city, building).asSequence().mapNotNull {
            route(city, building, surface, obstacles, standing, it, preferredRoads = preferred, inspect = inspectRoute,
                destination = frontage ?: building.entrance, arrival = arrival, streets = streets, prepared = prepared,
                // Reconnected unpaid plots already appear as buildings in the projected city.
                preferSharedTrunk = streets.isNotEmpty() || unpaidTerrace(city, building))
        }.firstOrNull() ?: throw CivsRejection("autonomy-no-path")
        return freshEntranceRoute(city, building, candidate, surface, access, obstacles, standing, checked)
    }

    internal fun freshEntranceRoute(city: Settlement, building: CivBuilding, candidate: List<CivPosition>,
        surface: CivTerrainSurface, access: CivAutonomousAccess, obstacles: List<CivBox>,
        standing: Map<Long, CivPosition>, protectedRoads: Set<Long> = emptySet()): List<CivPosition> {
        val path = access.entrancePath(city, building, candidate)?.takeIf { it.sideFed } ?: return candidate
        val projected = path.travel(candidate)
        for (feet in projected.takeLast(6)) {
            val key = civsTerrainKey(feet.x, feet.z)
            val p = surface.columns[key] ?: return candidate
            val grade = feet.y - 1
            if (!city.contains(feet.x, feet.z) || !p.loaded || p.waterTopY != null ||
                !p.natural && !(p.dirtPath && p.groundY == grade && p.topY == grade) ||
                abs(p.groundY.toLong() - grade) > MAXIMUM_CHANGE || grade <= surface.minHeight || feet.y + 1 >= surface.maxHeight ||
                obstacles.any { CivsAutonomousGeometry.horizontalContains(it, feet) } ||
                !p.acceptsRouteGrade(grade, standing[key], key in protectedRoads)) return candidate
        }
        return projected
    }

    /** Exact before-images, ordered approach-first, with cuts top-down and fill from real support up. */
    fun materialize(draft: CivTerraformDraft, cells: Map<CivPosition, CivTerraformCell>): CivTerraformPlan {
        val result = linkedMapOf<CivPosition, CivPlanBlock>()
        // Earthworks prepare the complete walking ribbon. Grass between its lanes must
        // not depend on residents trampling it or a later upkeep trip to become a road.
        val profile = roadProfile(draft.route)
        val routeColumns = profile.keys
        val farm = if (draft.finishStreet) farmPlatform(draft.building) else null
        val bankFloors = CivsRoadTerraces.banks(draft.route).values.toSet()
        fun at(x: Int, y: Int, z: Int) = cells[CivPosition(x, y, z)] ?: throw CivsRejection("invalid-plan")
        fun rejectTerrain(cell: CivTerraformCell, stage: String): Nothing = throw CivsRejection("autonomy-terrain",
            mapOf("x" to cell.position.x.toString(), "y" to cell.position.y.toString(),
                "z" to cell.position.z.toString(), "block" to cell.data, "stage" to stage))
        for (p in draft.requiredGrass) {
            val cell = at(p.x, p.y, p.z)
            if (cell.data.substringBefore('[') != "minecraft:grass_block") rejectTerrain(cell, "wall-approach-grass")
        }
        fun change(cell: CivTerraformCell, after: String) {
            if ((cell.position == draft.building.control && !draft.prepareControl) || cell.data == after) return
            if (cell.position == draft.building.control && after != "minecraft:air") throw CivsRejection("invalid-plan")
            if (!cell.safe) rejectTerrain(cell, "change")
            result[cell.position] = CivPlanBlock(cell.position, cell.data, after)
            if (result.size > MAXIMUM_CHANGED_CELLS) throw CivsRejection("autonomy-search-budget")
        }
        val completedShoulders = hashSetOf<Long>()
        val platformEdgeCells = linkedSetOf<CivPosition>()
        fun changeShoulder(cell: CivTerraformCell, after: String) {
            change(cell, after)
            if (cell.position in result) platformEdgeCells += cell.position
        }
        val shoulderWriteLimit = minOf(MAXIMUM_CHANGED_CELLS.toLong(),
            CivsStore.MAX_PLAN_BLOCKS.toLong() - civsBoxVolume(draft.building.bounds))
        draft.columns.forEach { column ->
            val x = column.x; val z = column.z; val ground = column.groundY
            if (column.streetEdge != null) {
                CivsStreetGrading.materialize(column, cells, completedShoulders,
                    minOf(shoulderWriteLimit - result.size, (MAX_PLATFORM_EDGE_CELLS - platformEdgeCells.size).toLong()),
                    ::changeShoulder)
                return@forEach
            }
            if (column.bankCut != null) {
                // The survey can see through trees. Prove the whole soil cap and two
                // empty cells before adding any of its top-down edits to the journal.
                if (result.size.toLong() + column.surfaceY - ground + 1 > shoulderWriteLimit) return@forEach
                for (y in ground..column.surfaceY + 2) {
                    val cell = cells[CivPosition(x, y, z)] ?: return@forEach
                    if (!cell.safe && column.bankCut == CivRoadBankCut.LEVEL && !air(cell.data)) rejectTerrain(cell, "change")
                    if (!cell.safe || if (y > column.surfaceY) !air(cell.data) else
                        !cell.solid || cell.data != "minecraft:dirt" && !cell.data.startsWith("minecraft:grass_block["))
                        return@forEach
                }
            }
            val shoulderFrom = column.platformShoulderFrom
            if (shoulderFrom != null) {
                if (column.preserve) return@forEach
                val foundingHall = draft.route.isEmpty() && draft.building.type == BuildingType.TOWN_HALL
                val difference = ground - column.floorY
                val cut = difference < 0
                if (!CivsAutonomousGeometry.horizontalContains(draft.building.bounds, shoulderFrom)) {
                    if (civsTerrainKey(shoulderFrom.x, shoulderFrom.z) !in completedShoulders) return@forEach
                } else if (foundingHall) {
                    // A natural cliff beside an unchanged hall rim is not ours to terraform.
                    for (dy in (if (cut) 1..2 else -1..0)) {
                        val rim = result[shoulderFrom.copy(y = shoulderFrom.y + dy)] ?: return@forEach
                        if (!signedHallRim(rim, cut)) return@forEach
                    }
                }
                val amount = abs(difference)
                val maxChange = if (cut && draft.route.isNotEmpty()) MAX_ROUTED_BANK_CUT else MAX_PLATFORM_SHOULDER_CHANGE
                if (amount !in 1..maxChange) return@forEach
                val bottom = minOf(ground, column.floorY)
                val top = maxOf(ground, column.floorY)
                val base = cells[CivPosition(x, bottom, z)] ?: return@forEach
                val baseType = base.data.substringBefore('[')
                if (!base.safe || !base.solid) return@forEach
                if (baseType !in platformGround) {
                    // Nothing is written to ice or water. The step only spans the inside
                    // corner of the separately signed approach and yard fills.
                    if (base.data != "minecraft:ice" || difference != 1 ||
                        (ground..ground + 2).any { cells[CivPosition(x, it, z)]?.data != "minecraft:air" } ||
                        !civsDoorstepFill(draft.building, draft.route, CivPosition(x, ground, z)) { at, target ->
                            val fill = result[at]
                            fill?.before == "minecraft:air" && fill.after == target && at !in platformEdgeCells
                        }) return@forEach
                }
                val clearance = (bottom + 1..top + 2).map { y -> cells[CivPosition(x, y, z)] ?: return@forEach }
                val cover = clearance[if (cut) amount else 0].takeIf { hallCover(it.data) }
                // A thin ledge may hang just above the proven grade. Leave its dry gap alone.
                // The cut must still end in a continuous cap of natural ground.
                var gap = 0
                if (cut && draft.route.isNotEmpty()) {
                    while (gap < amount && clearance[gap].data == "minecraft:air") gap++
                    if (gap == amount) return@forEach
                }
                // A one-cell hole directly under natural turf is already clear. Both sides
                // remain signed cuts, so the gap can be checked again after loading the order.
                val pocket = if (cut && draft.route.isNotEmpty() && gap == 0 && amount >= 3 &&
                    clearance[amount - 3].data == "minecraft:dirt" &&
                    (cover == null && clearance[amount - 1].data == CivsEntrancePath.GRASS ||
                        cover?.data == "minecraft:snow[layers=1]" && clearance[amount - 1].data == "minecraft:grass_block[snowy=true]"))
                    clearance[amount - 2].takeIf { it.data == "minecraft:air" && it.passable && !it.solid } else null
                if (clearance.any {
                        !it.safe || it !== pocket && it != cover && (if (cut && it.position.y in bottom + gap + 1..top)
                            !it.solid || it.data.substringBefore('[') !in platformGround else !air(it.data))
                    }) return@forEach
                val writes = amount - gap - (if (pocket != null) 1 else 0) + (if (!cut) 0 else if (cover == null) 1 else 2)
                if (result.size.toLong() + writes > shoulderWriteLimit || platformEdgeCells.size + writes > MAX_PLATFORM_EDGE_CELLS)
                    return@forEach
                if (cut) {
                    if (cover != null) changeShoulder(cover, "minecraft:air")
                    for (i in amount - 1 downTo gap) if (clearance[i] !== pocket) changeShoulder(clearance[i], "minecraft:air")
                    changeShoulder(base, requireNotNull(column.shoulderChange(ground)))
                } else for (i in 0 until amount) {
                    val cell = clearance[i]
                    changeShoulder(cell, requireNotNull(column.shoulderChange(cell.position.y)))
                }
                completedShoulders += civsTerrainKey(x, z)
                return@forEach
            }
            if (column.preserve) {
                for (y in ground..ground + 2) column.checkRetainedClearance(at(x, y, z))
                return@forEach
            }
            val roof = (column.floorY downTo column.supportY).firstOrNull { y ->
                cells[CivPosition(x, y, z)]?.let { it.solid && it.data.substringBefore('[') !in FALLING_GROUND } == true
            } ?: throw CivsRejection("autonomy-foundation")
            // A natural overhang can be only one block thick. Use the existing
            // capture to include short dry gaps in the normal bottom-up fill.
            // Do not chase a cave, touch a container or request another scan.
            val support = if (roof == ground && civsTerrainKey(x, z) in routeColumns)
                roadBearing(column, cells) ?: roof else roof
            if (column.gatePost) {
                // A low survey cannot distinguish open ice from e.g. a rail on
                // buried grass. Never extend the route onto dry post strips.
                var water = false
                for (y in support + 1..maxOf(column.surfaceY, ground) + 2) {
                    val cell = at(x, y, z)
                    when {
                        cell.data == "minecraft:ice" || cell.data.substringBefore('[') == "minecraft:water" -> {
                            if (y > ground) rejectTerrain(cell, "gate-water")
                            water = true
                        }
                        !air(cell.data) && !hallCover(cell.data) && cell.data.substringBefore('[') !in FALLING_GROUND ->
                            rejectTerrain(cell, "gate-post")
                    }
                }
                if (!water) return@forEach
            }
            val base = at(x, support, z)
            if (!base.safe && !(draft.route.isEmpty() && base.supportSafe) &&
                base.data != "minecraft:bedrock" && base.position != draft.building.control)
                rejectTerrain(base, "support")
            // Clearing first also makes ascent headroom usable before the next route column is reached.
            for (y in maxOf(column.surfaceY, ground) + 2 downTo ground + 1) {
                val cell = at(x, y, z)
                if (!air(cell.data)) change(cell, "minecraft:air")
            }
            for (y in support + 1..ground) {
                val cell = at(x, y, z)
                if (cell.position == draft.building.control) continue
                if (draft.route.isEmpty() && cell.solid && cell.supportSafe) continue
                if (!cell.safe) rejectTerrain(cell, "fill")
                if (!cell.solid) change(cell, when {
                    draft.route.isEmpty() -> "minecraft:dirt"
                    y == ground -> if (civsTerrainKey(x, z) in routeColumns ||
                        CivsAutonomousGeometry.horizontalContains(draft.building.bounds, cell.position)) "minecraft:coarse_dirt"
                        else if (cell.data == "minecraft:ice" || cell.data.substringBefore('[') == "minecraft:water") "minecraft:dirt"
                        else "minecraft:grass_block[snowy=false]"
                    y >= ground - 2 -> "minecraft:dirt"
                    else -> "minecraft:stone"
                })
            }
            if (civsTerrainKey(x, z) in routeColumns) {
                val cap = at(x, ground, z)
                val finish = draft.finishStreet && CivsStreetStairs.flatFloor(draft.building, cap.position, profile, farm) &&
                    CivsStreetStairs.dry(cap.data)
                change(cap, if (finish) CivsStreetStairs.PATH else CivsStreetStairs.BED)
            }
            else if (CivPosition(x, ground, z) in bankFloors) change(at(x, ground, z), "minecraft:grass_block[snowy=false]")
            else if (draft.route.isNotEmpty() && column.surfaceY > ground &&
                !CivsAutonomousGeometry.horizontalContains(draft.building.bounds, CivPosition(x, ground, z)))
                change(at(x, ground, z), "minecraft:grass_block[snowy=false]")
        }
        val waterColumns = civsWaterFoundationColumns(draft.building, draft.waterFoundations, result.values.toList())
        val gateCells = civsPaidGateFloorCells(draft.building, draft.paidGateFloors)
        CivsRules.check(gateCells.none { it in result }, "invalid-plan")
        val points = result.keys + draft.route + gateCells + waterColumns.values.flatMap { f ->
            listOf(CivPosition(f.x, f.bottomY + 1, f.z), CivPosition(f.x, f.floorY, f.z))
        }
        if (points.isEmpty()) return CivTerraformPlan(draft.building.bounds, emptyList(), emptyList(), draft.groundY, 0, 0)
        val bounds = CivBox(CivPosition(points.minOf { it.x }, points.minOf { it.y }, points.minOf { it.z }),
            CivPosition(points.maxOf { it.x }, points.maxOf { it.y }, points.maxOf { it.z }))
        val blocks = result.values.toList()
        return CivTerraformPlan(bounds, blocks, draft.route.toList(), draft.groundY,
            blocks.count { air(it.after) }, blocks.count { !air(it.after) },
            draft.waterFoundations.takeIf { it.isNotEmpty() }?.toList(),
            draft.requiredGrass.takeIf { it.isNotEmpty() }?.toList(),
            draft.paidGateFloors.takeIf { it.isNotEmpty() }?.toList(),
            platformEdgeCells = platformEdgeCells.takeIf { it.isNotEmpty() })
    }

    /** The cap is already solid. Only fill an observed gap of one to six air blocks over a stable base. */
    private fun roadBearing(column: CivTerraformColumn, cells: Map<CivPosition, CivTerraformCell>): Int? {
        val top = column.groundY
        for (y in top - 1 downTo maxOf(top - 7, column.supportY)) {
            val cell = cells[CivPosition(column.x, y, column.z)] ?: return null
            if (!cell.safe) return null
            if (cell.solid) return y.takeIf { y < top - 1 && cell.data.substringBefore('[') in platformGround }
            if (cell.data != "minecraft:air") return null
        }
        return null
    }

    /** Three-wide road surface. Equal-distance shoulders use the lower grade, never a raised curb. */
    fun roadProfile(route: List<CivPosition>): Map<Long, CivPosition> {
        // Keep first-seen order. A straight route adds three columns after the first nine.
        val owners = Long2ObjectLinkedOpenHashMap<CivPosition>(3 * route.size.coerceAtMost(MAXIMUM_ROUTE_LENGTH) + 6)
        for (point in route) for (dx in -1..1) for (dz in -1..1) {
            val x = point.x + dx; val z = point.z + dz
            val key = civsTerrainKey(x, z)
            val previous = owners[key]
            val distance = abs(dx) + abs(dz)
            val previousDistance = previous?.let { abs(it.x - x) + abs(it.z - z) }
            if (previous == null || distance < requireNotNull(previousDistance) ||
                distance == previousDistance && point.y < previous.y) owners[key] = point
        }
        val columns = owners.long2ObjectEntrySet().fastIterator()
        while (columns.hasNext()) {
            val column = columns.next()
            val key = column.longKey
            column.setValue(CivPosition((key shr 32).toInt(), column.value.y - 1, key.toInt()))
        }
        return owners
    }

    /** One apron reservation: the existing shoulder wins, otherwise use the nearest retained grade. */
    internal fun approachFloor(route: List<CivPosition>, point: CivPosition): CivPosition? {
        var nearest: CivPosition? = null
        var distance = Long.MAX_VALUE
        var shoulder = false
        for (candidate in route) {
            val dx = abs(candidate.x.toLong() - point.x)
            val dz = abs(candidate.z.toLong() - point.z)
            val local = dx <= 1 && dz <= 1
            if (shoulder && !local) continue
            val next = dx + dz
            if (local && !shoulder || next < distance || next == distance && candidate.y < requireNotNull(nearest).y) {
                nearest = candidate
                distance = next
            }
            if (local) shoulder = true
        }
        return nearest?.let { point.copy(y = it.y - 1) }
    }

    /** Only the existing paid grade of each open transit column can cross the gate footprint. */
    internal fun provePaidGateFloors(building: CivBuilding, surface: CivTerrainSurface,
        access: CivAutonomousAccess, protectedRoads: Set<Long>): List<CivPosition> {
        val overlap = (building.bounds.min.x..building.bounds.max.x).flatMap { x ->
            (building.bounds.min.z..building.bounds.max.z).map { z -> civsTerrainKey(x, z) }
        }.filterTo(linkedSetOf()) { it in protectedRoads }
        if (overlap.isEmpty()) return emptyList()
        if (building.type != BuildingType.GATE || building.level != 1 || building.control != null ||
            CivsInfrastructureRebuild.version(building) != 5 || !CivsInfrastructureRebuild.validTransit(building))
            throw CivsRejection("gate-paid-floor")
        val open = building.transit.orEmpty().associateBy { civsTerrainKey(it.x, it.z) }
        if (!open.keys.containsAll(overlap)) throw CivsRejection("gate-paid-post")
        val grades = hashMapOf<Long, Int>()
        fun witness(key: Long, y: Int) {
            if (key in overlap && grades.putIfAbsent(key, y)?.let { it != y } == true)
                throw CivsRejection("gate-paid-floor")
        }
        access.routes.values.forEach { route -> roadProfile(route).forEach { (key, floor) -> witness(key, floor.y) } }
        access.infrastructure.filter { it.type == BuildingType.ROAD || it.type == BuildingType.GATE }.forEach { piece ->
            piece.transit.forEach { feet -> witness(civsTerrainKey(feet.x, feet.z), feet.y - 1) }
        }
        return overlap.map { key ->
            val feet = open.getValue(key)
            val floor = feet.copy(y = feet.y - 1)
            val native = surface.columns[key]?.takeIf { it.loaded } ?: throw CivsRejection("chunks-unloaded")
            if (grades[key] != floor.y || native.groundY != floor.y || native.topY != floor.y || native.waterTopY != null)
                throw CivsRejection("gate-paid-floor")
            floor
        }
    }

    /** Matches one floor without materializing the three-wide road profile. */
    internal fun roadProfileContains(route: List<CivPosition>, floor: CivPosition): Boolean {
        var nearestDistance = 3
        var nearestY = 0
        for (point in route) {
            val dx = floor.x - point.x; val dz = floor.z - point.z
            if (dx !in -1..1 || dz !in -1..1) continue
            val distance = abs(dx) + abs(dz)
            if (distance < nearestDistance || distance == nearestDistance && point.y < nearestY) {
                nearestDistance = distance
                nearestY = point.y
            }
        }
        return nearestDistance < 3 && nearestY - 1 == floor.y
    }

    /** Exact shared prefix plus a short facing connector, through the existing grade solver. */
    private fun frontageRoute(city: Settlement, building: CivBuilding, surface: CivTerrainSurface,
        access: CivAutonomousAccess, obstacles: List<CivBox>, standing: Map<Long, CivPosition>,
        preferred: Set<Long>, inspect: (CivRouteSearchStats) -> Unit, prepared: RoutePreparation): List<CivPosition>? {
        val (dx, dz) = when (building.rotation) { 90 -> -1 to 0; 180 -> 0 to -1; 270 -> 1 to 0; else -> 0 to 1 }
        val entry = building.entrance
        val starts = sources(city, building).toSet()
        val joins = access.publicRoutes(city).values.filter { it.firstOrNull() in starts }.flatMap { saved ->
            (1 until saved.lastIndex).mapNotNull { index ->
                val p = saved[index]
                val distance = (p.x - entry.x) * dx + (p.z - entry.z) * dz
                val straightStreet = if (dx == 0) saved[index - 1].z == p.z && saved[index + 1].z == p.z
                    else saved[index - 1].x == p.x && saved[index + 1].x == p.x
                if (distance in 2..6 && p.x == entry.x + dx * distance && p.z == entry.z + dz * distance && straightStreet)
                    saved.take(index + 1) else null
            }
        }.sortedBy { it.size }
        fun connected(prefix: List<CivPosition>): List<CivPosition>? {
            if (prefix.any { p ->
                    val key = civsTerrainKey(p.x, p.z)
                    val native = surface.columns[key]
                    native?.loaded != true || !native.acceptsRouteGrade(p.y - 1, standing[key], key in prepared.checkedRoads) ||
                        obstacles.any { CivsAutonomousGeometry.horizontalContains(it, p) }
                }) return null
            val join = prefix.last()
            val connector = route(city, building, surface, obstacles, standing, join, preferred, inspect, prepared = prepared) ?: return null
            if (connector.size > 9 || connector.any { p ->
                    if (dx == 0) p.x != entry.x || p.z !in minOf(entry.z, join.z)..maxOf(entry.z, join.z)
                    else p.z != entry.z || p.x !in minOf(entry.x, join.x)..maxOf(entry.x, join.x)
                }) return null
            val combined = prefix + connector.drop(1)
            if (combined.size <= MAXIMUM_ROUTE_LENGTH && combined.map { civsTerrainKey(it.x, it.z) }.distinct().size == combined.size)
                return combined
            return null
        }
        for (prefix in joins) connected(prefix)?.let { return it }
        // Older towns may retain paid ROAD transit without a building's approach
        // journal. Prove a route to that street before the same short facing link.
        if (joins.isNotEmpty()) return null
        val road = access.infrastructure.filter { it.type == BuildingType.ROAD }.flatMap { it.transit }
            .associateBy { civsTerrainKey(it.x, it.z) }
        val roadPreference by lazy { preferred + road.keys }
        val roadPreparation by lazy { RoutePreparation(surface, standing, roadPreference, building, prepared.checkedRoads,
            prepared.proposedPerimeter, prepared.reserved, prepared.plannedFloors) }
        for (distance in 2..6) {
            val join = road[civsTerrainKey(entry.x + dx * distance, entry.z + dz * distance)] ?: continue
            if (civsTerrainKey(join.x - dz, join.z - dx) !in road ||
                civsTerrainKey(join.x + dz, join.z + dx) !in road) continue
            for (start in starts) {
                val prefix = route(city, building, surface, obstacles, standing, start, roadPreference,
                    inspect, destination = join, prepared = roadPreparation) ?: continue
                connected(prefix)?.let { return it }
            }
        }
        return null
    }

    private fun sources(city: Settlement, building: CivBuilding): List<CivPosition> =
        city.buildings.filter { CivsRules.isDepot(it) || it.type == BuildingType.TOWN_HALL }
            .map { it.entrance }.distinct().sortedBy {
                abs(it.x - building.entrance.x) + abs(it.z - building.entrance.z)
            }

    internal data class Node(val x: Int, val y: Int, val z: Int, val direction: Int = -1, val climbed: Boolean = false,
        val descended: Boolean = false) {
        override fun hashCode(): Int {
            // A linear 31-based hash aliases distinct grades at y + 1, z - 31.
            // Mix each full coordinate before combining the next; equality keeps every field.
            var hash = HashCommon.mix(x)
            hash = HashCommon.mix(hash xor y)
            hash = HashCommon.mix(hash xor z)
            hash = HashCommon.mix(hash xor direction)
            hash = HashCommon.mix(hash xor climbed.hashCode())
            return HashCommon.mix(hash xor descended.hashCode())
        }
    }
    private data class Open(val node: Node, val cost: Int, val score: Int, val ordinal: Int, val parent: Open? = null)
    private data class HorizontalOpen(val key: Long, val distance: Int)

    /** Only veto optional grading. An adopted road may not have a building or a journal yet. */
    private fun roadReservations(city: Settlement, building: CivBuilding): (Long) -> Boolean {
        val fixed = city.building(building.id)?.phase == BuildingPhase.ACTIVE || city.constructionOrder(building.id) != null
        val axes by lazy {
            val own = building.id.toString()
            LongOpenHashSet().apply {
                for ((id, route) in CivsSettlementPlans.current(city)?.routes.orEmpty()) if (id != own)
                    for (p in route) add(civsTerrainKey(p.x, p.z))
            }
        }
        return { fixed || axes.contains(it) }
    }

    /** One immutable input family; every source depot shares its maps and each destination's reverse field. */
    private class RoutePreparation(surface: CivTerrainSurface, standing: Map<Long, CivPosition>, preferredRoads: Set<Long>,
        building: CivBuilding, val checkedRoads: LongOpenHashSet = LongOpenHashSet(), val proposedPerimeter: LongOpenHashSet? = null,
        val reserved: (Long) -> Boolean = { false }, val plannedFloors: Map<Long, CivPosition> = emptyMap()) {
        val columns = surface.copyColumns()
        val retained = Long2ObjectOpenHashMap<CivPosition>(standing)
        val preferred = LongOpenHashSet(preferredRoads)
        // A side field's reservation rectangle can cover the declared door without occupying its apron.
        // This exception is static for the building, including searches to intermediate road joins.
        val entranceApron = LongOpenHashSet().apply {
            val site = CivsWorksiteLayouts.site(building) ?: return@apply
            val bounds = site.getAsJsonObject("schematicBounds") ?: return@apply
            val entrance = site["entrance"] ?: return@apply
            if (CivsWorksiteLayouts.point(building, CivsWorksiteLayouts.vector(entrance)) != building.entrance) return@apply
            val a = CivsWorksiteLayouts.point(building, CivsWorksiteLayouts.vector(bounds["min"]))
            val b = CivsWorksiteLayouts.point(building, CivsWorksiteLayouts.vector(bounds["max"]))
            CivsAutonomousGeometry.approach(building).forEach { p ->
                if (CivsAutonomousGeometry.horizontalContains(building.bounds, p) &&
                    (p.x !in minOf(a.x, b.x)..maxOf(a.x, b.x) || p.z !in minOf(a.z, b.z)..maxOf(a.z, b.z)) &&
                    !CivsWorksiteLayouts.isField(building, p.x, p.z)) add(civsTerrainKey(p.x, p.z))
            }
        }
        val horizontalAllowed = Long2IntOpenHashMap()
        val distances = hashMapOf<CivPosition, Long2IntOpenHashMap>()
    }

    /** Fit only long level runs of a new walk to the surveyed strip. The search already
     * chose the street, doors and crossings. A short hollow is still cheaper to bridge. */
    private fun followGround(points: List<CivPosition>, prepared: RoutePreparation,
        streets: List<CivRouteStreet>, fullWidth: Boolean, allowed: (Int, Int, Int) -> Boolean): List<CivPosition> {
        val minimum = SHORT_TERRAIN_RUN + 1
        if (points.size < minimum + 4) return points
        var changed: MutableList<CivPosition>? = null
        var joined: BooleanArray? = null
        // At most three shallow lifts/cuts, inside the previous flight's level landing.
        repeat(CivsRoadTerraces.MAX_DEPTH) {
            fun step(i: Int, bridge: Int = 0): Int {
                val route = changed ?: points
                val p = route[i]
                val prev = route[i - 1]
                if (bridge == 0 && (prev.y != p.y || route[i + 1].y != p.y || joined?.get(i) == true)) return 0
                val key = civsTerrainKey(p.x, p.z)
                val ground = prepared.columns.get(key)?.groundY ?: return 0
                val dy = if (bridge == 0) ground.compareTo(p.y - 1) else bridge
                if (dy == 0 || !allowed(p.x, p.y - 1 + dy, p.z) ||
                    streets.any { abs(it.center.x - p.x) + abs(it.center.z - p.z) <= 7 }) return 0
                // Raising a straight run can create a new flight beside a long facade.
                // The sloping shoulders need the same clearance as the original search.
                if (fullWidth) {
                    val dx = p.z - prev.z
                    val dz = prev.x - p.x
                    if (!allowed(p.x + dx, p.y - 1 + dy, p.z + dz) ||
                        !allowed(p.x - dx, p.y - 1 + dy, p.z - dz)) return 0
                }
                // A centre and at least one of its verges must agree. Protect the whole ribbon,
                // including a paid shoulder or junction beside this otherwise free column.
                var supported = false
                for (dx in -2..2) for (dz in -2..2) {
                    val k = civsTerrainKey(p.x + dx, p.z + dz)
                    // Two three-wide ribbons can share a verge with their axes two blocks apart.
                    if (prepared.retained.containsKey(k) || bridge != 0 && prepared.reserved(k)) return 0
                    if (abs(dx) == 2 || abs(dz) == 2) continue
                    val c = prepared.columns.get(k) ?: return 0
                    // A hollow below the original street between two hills (or the
                    // reverse) can split again on the next lift. Keep that relief.
                    if (bridge != 0 && (c.topY != c.groundY || prepared.preferred.contains(k) ||
                        (c.groundY - (points[i].y - 1)) * dy < 0 ||
                        abs(c.groundY - (p.y - 1 + dy)) > CivsRoadTerraces.MAX_DEPTH)) return 0
                    if (!c.loaded || !c.natural || c.dirtPath || c.waterTopY != null ||
                        abs(c.groundY - (p.y - 1 + dy)) > MAXIMUM_CHANGE ||
                        prepared.checkedRoads.contains(k) || prepared.proposedPerimeter?.contains(k) == true) return 0
                    if (abs(dx) + abs(dz) == 1 && dx * (p.x - prev.x) + dz * (p.z - prev.z) == 0 &&
                        c.groundY.compareTo(p.y - 1) == dy) supported = true
                }
                return if (supported || bridge != 0) dy else 0
            }
            fun straight(i: Int) = points[i - 1].x == points[i + 1].x || points[i - 1].z == points[i + 1].z
            fun landing(i: Int, out: Int, dy: Int): Boolean {
                val route = changed ?: points
                if (fullWidth) {
                    val end = route[i + out]
                    val dx = end.z - route[i].z
                    val dz = route[i].x - end.x
                    if (!allowed(end.x + dx, end.y - 1, end.z + dz) ||
                        !allowed(end.x - dx, end.y - 1, end.z - dz)) return false
                }
                return straight(i) && straight(i + out) && (dy > 0 || route[i + 2 * out].y >= route[i].y)
            }
            var previousEnd = -1
            var previousStep = 0
            var i = 2
            while (i <= points.lastIndex - 2) {
                val dy = step(i)
                if (dy == 0) { i++; continue }
                var first = i++
                while (i <= points.lastIndex - 2 && step(i) == dy) i++
                var end = i - 1
                while (end - first + 1 >= minimum && !landing(end, 1, dy)) end--
                if (end - first + 1 < minimum) continue
                // Two independently sustained grades can cross a short, dry interruption.
                // Keep both outer landings. Never join across a turn, junction or paid strip.
                val route = changed ?: points
                val gap = previousEnd + 1
                if (previousStep == dy && first - gap in 1..SHORT_TERRAIN_RUN && straight(first) &&
                    route[previousEnd].y == route[first].y + dy && (gap until first).all {
                        route[it].y == route[first].y && straight(it) && step(it, dy) == dy
                    }) {
                    // A join and its landings are not evidence of a deeper meadow next pass.
                    val mask = joined ?: BooleanArray(points.size).also { joined = it }
                    for (at in previousEnd..first) mask[at] = true
                    first = gap
                } else while (end - first + 1 >= minimum && !landing(first, -1, dy)) first++
                if (end - first + 1 < minimum) continue
                val result = changed ?: points.toMutableList().also { changed = it }
                for (at in first..end) result[at] = result[at].copy(y = result[at].y + dy)
                previousEnd = end
                previousStep = dy
            }
            if (previousEnd < 0) return changed ?: points
        }
        return changed ?: points
    }

    private fun route(city: Settlement, building: CivBuilding, surface: CivTerrainSurface, obstacles: List<CivBox>,
        standing: Map<Long, CivPosition>, from: CivPosition, preferredRoads: Set<Long> = emptySet(),
        inspect: (CivRouteSearchStats) -> Unit = {},
        destination: CivPosition = building.entrance,
        arrival: List<CivPosition> = emptyList(),
        streets: List<CivRouteStreet> = emptyList(),
        prepared: RoutePreparation = RoutePreparation(surface, standing, preferredRoads, building),
        preferSharedTrunk: Boolean = false, rejected: (String) -> Unit = {}): List<CivPosition>? {
        val started = System.nanoTime()
        val start = Node(from.x, from.y - 1, from.z)
        var to = destination
        var target = Node(to.x, to.y - 1, to.z)
        var finishApproach = arrival
        // Packed x/z keys have heavily colliding Long.hashCode values on a two-dimensional grid.
        // Keep primitive, mixed-hash lookups local to this detached search.
        val columns = prepared.columns
        val retained = prepared.retained
        val preferred = prepared.preferred
        val fullWidth = city.inventory?.mode == CivStorageMode.PHYSICAL && firstPlatform(city, building)
        val goalApproach = LongOpenHashSet()
        if (to == building.entrance || arrival.isNotEmpty()) CivsAutonomousGeometry.approach(building).forEach {
            goalApproach.add(civsTerrainKey(it.x, it.z))
        }
        goalApproach.add(civsTerrainKey(to.x, to.z))
        arrival.forEach { goalApproach.add(civsTerrainKey(it.x, it.z)) }
        val discounted = preferredRoads.mapNotNull { key -> retained.get(key) }
        val discountedBounds = discounted.takeIf { it.isNotEmpty() }?.let { points ->
            CivBox(CivPosition(points.minOf { it.x }, 0, points.minOf { it.z }),
                CivPosition(points.maxOf { it.x }, 0, points.maxOf { it.z }))
        }
        fun outsideSteps(from: Int, to: Int, low: Int, high: Int): Int {
            val outside = abs(from - to) - abs(from.coerceIn(low, high) - to.coerceIn(low, high))
            // The first destination inside the interval already receives the shared-road discount.
            val entering = from < low && to >= low || from > high && to <= high
            return outside - if (entering) 1 else 0
        }
        fun baseDistance(n: Node): Int {
            fun goalDistance(goal: CivPosition): Int {
                val horizontal = abs(n.x - goal.x) + abs(n.z - goal.z)
                val vertical = abs(n.y - (goal.y - 1))
                // Every vertical change also consumes a horizontal step; both terms bound real cost.
                val bounds = discountedBounds ?: return maxOf(horizontal, vertical) * 10 + vertical * ROAD_LEVEL_CHANGE_COST
                val unshared = outsideSteps(n.x, goal.x, bounds.min.x, bounds.max.x) +
                    outsideSteps(n.z, goal.z, bounds.min.z, bounds.max.z)
                return maxOf(horizontal, vertical) * 6 + vertical * ROAD_LEVEL_CHANGE_COST + unshared * 4
            }
            return minOf(goalDistance(to), finishApproach.minOfOrNull(::goalDistance) ?: Int.MAX_VALUE)
        }
        fun allowed(x: Int, y: Int, z: Int): Boolean {
            if (y <= surface.minHeight || y + 2 >= surface.maxHeight) return false
            val key = civsTerrainKey(x, z)
            val native = columns.get(key) ?: return false
            var horizontal = prepared.horizontalAllowed.get(key)
            if (horizontal == 0) {
                // Static XZ predicates are shared across grades and depots; cache only captured columns.
                val p = CivPosition(x, 0, z)
                horizontal = if (city.contains(x, z) &&
                    !(CivsAutonomousGeometry.horizontalContains(building.bounds, p) && !prepared.entranceApron.contains(key) &&
                        !civsPublicTransit(building, x, z, allowPlanned = true)) &&
                    obstacles.none { CivsAutonomousGeometry.horizontalContains(it, p) }) 1 else -1
                prepared.horizontalAllowed.put(key, horizontal)
            }
            if (horizontal < 0 || goalApproach.contains(key) && y != target.y ||
                prepared.entranceApron.contains(key) && y != building.entrance.y - 1) return false
            val signed = retained.get(key)
            if (!native.loaded || !native.acceptsRouteGrade(y, signed, prepared.checkedRoads.contains(key))) return false
            return signed != null || native.natural && abs(native.groundY - y) <= MAXIMUM_CHANGE
        }
        // Check both transverse rows. An unclaimed wing at the bottom is just as
        // important as the stair above it. Keep already paid crossings passable.
        fun fitsFlight(n: Node, x: Int, y: Int, z: Int, dx: Int, dz: Int): Boolean {
            if (retained.containsKey(civsTerrainKey(n.x, n.z)) && retained.containsKey(civsTerrainKey(x, z))) return true
            fun wing(sx: Int, sy: Int, sz: Int) = allowed(sx, sy, sz) &&
                prepared.plannedFloors[civsTerrainKey(sx, sz)]?.y?.let { it != sy } != true
            return wing(n.x + dz, n.y, n.z - dx) && wing(n.x - dz, n.y, n.z + dx) &&
                wing(x + dz, y, z - dx) && wing(x - dz, y, z + dx)
        }
        // A frontage is a visual preference, not permission to invent an approach. Reject an
        // unsafe short stub before searching and use the ordinary real entrance in the same search.
        if (finishApproach.isNotEmpty() && (!allowed(target.x, target.y, target.z) ||
                finishApproach.any { !allowed(it.x, it.y - 1, it.z) })) {
            to = building.entrance; target = Node(to.x, to.y - 1, to.z); finishApproach = emptyList()
            goalApproach.clear()
            CivsAutonomousGeometry.approach(building).forEach { goalApproach.add(civsTerrainKey(it.x, it.z)) }
        }
        val turnStreets = streets.filter { street ->
            listOf(from, building.entrance).none { abs(it.x - street.center.x) <= 3 && abs(it.z - street.center.z) <= 3 }
        }.toTypedArray()
        fun onSharedRoad(key: Long): Boolean = preferred.contains(key) && retained.containsKey(key)

        // The gate axis guides new ground. Charging the same penalty on a real parallel street
        // cancels its reuse discount, so the search paves a second lane across every doorstep.
        fun offStreetCost(key: Long, x: Int, z: Int): Int = when {
            prepared.proposedPerimeter?.contains(key) == true -> PERIMETER_CROSSING_COST
            streets.isEmpty() || onSharedRoad(key) || streets.any { if (it.alongX) z == it.center.z else x == it.center.x } -> 0
            else -> 4
        }

        // A new road parallel to a nearby shared run can usually branch later. Keep this
        // a cost preference so an obstacle or unsuitable grade can still require the other lane.
        fun parallelRoadCost(from: Node, to: Node, dx: Int, dz: Int): Int {
            // The straight portal approach and its one-cell apron must coexist with the last house spur.
            if (streets.any { (center, alongX) ->
                    if (alongX) to.z == center.z && abs(to.x - center.x) <= 7
                    else to.x == center.x && abs(to.z - center.z) <= 7
                }) return 0
            for (offset in PARALLEL_OFFSETS) {
                val x = dz * offset
                val z = -dx * offset
                val first = civsTerrainKey(from.x + x, from.z + z)
                val next = civsTerrainKey(to.x + x, to.z + z)
                if (!preferred.contains(first) || !preferred.contains(next)) continue
                val firstFeet = retained.get(first)?.y ?: continue
                val nextFeet = retained.get(next)?.y ?: continue
                if (abs(firstFeet - nextFeet) <= 1 && abs(firstFeet - (from.y + 1)) <= 1 &&
                    abs(nextFeet - (to.y + 1)) <= 1) return PARALLEL_ROAD_COST
            }
            return 0
        }

        // Relax only height/history constraints: static footprints and retained road costs still bound every valid route.
        // The reverse edge charges its forward destination. This leaves the actual grading and safety checks unchanged.
        val horizontalDistances by lazy { prepared.distances.getOrPut(to) {
            if (columns.size > MAXIMUM_SURFACE_COLUMNS) return@getOrPut Long2IntOpenHashMap()
            prepared.horizontalAllowed.ensureCapacity(columns.size)
            val floors = Long2IntOpenHashMap(columns.size)
            val entries = columns.long2ObjectEntrySet().fastIterator()
            while (entries.hasNext()) {
                val entry = entries.next()
                val key = entry.longKey
                val native = entry.value
                val x = (key shr 32).toInt(); val z = key.toInt()
                val y = retained.get(key)?.y?.minus(1) ?: when {
                    goalApproach.contains(key) -> target.y
                    prepared.entranceApron.contains(key) -> building.entrance.y - 1
                    else -> native.groundY.coerceIn(surface.minHeight + 1, surface.maxHeight - 3)
                }
                if (allowed(x, y, z)) floors.put(key, y)
            }
            val distances = Long2IntOpenHashMap(floors.size)
            val pending = PriorityQueue<HorizontalOpen> { a, b ->
                val distance = a.distance.compareTo(b.distance)
                if (distance != 0) distance else a.key.compareTo(b.key)
            }
            // The forward search can finish on any validated stub cell, including the real
            // entrance. Seed the same goal set instead of overestimating an earlier arrival.
            for (goal in listOf(to) + finishApproach) {
                val key = civsTerrainKey(goal.x, goal.z)
                if (floors.containsKey(key) && !distances.containsKey(key)) {
                    distances.put(key, 0)
                    pending += HorizontalOpen(key, 0)
                }
            }
            while (pending.isNotEmpty()) {
                val (key, distance) = pending.remove()
                if (!distances.containsKey(key) || distances.get(key) != distance) continue
                val x = (key shr 32).toInt(); val z = key.toInt()
                val entering = (if (preferred.contains(key) && retained.containsKey(key)) 6
                    else 10 + abs(requireNotNull(columns.get(key)).groundY - floors.get(key)) * 2) + offStreetCost(key, x, z)
                for ((dx, dz) in DIRECTIONS) {
                    val previous = civsTerrainKey(x + dx, z + dz)
                    val cost = distance + entering
                    if (floors.containsKey(previous) && cost < distances.getOrDefault(previous, Int.MAX_VALUE)) {
                        distances.put(previous, cost)
                        pending += HorizontalOpen(previous, cost)
                    }
                }
            }
            // A sealed-off goal can reach only a few of the captured floors.
            distances.trim()
            distances
        } }
        fun distance(n: Node): Int {
            val key = civsTerrainKey(n.x, n.z)
            val distances = horizontalDistances
            return maxOf(baseDistance(n),
                if (distances.containsKey(key)) distances.get(key) + abs(n.y - target.y) * ROAD_LEVEL_CHANGE_COST else 0)
        }
        val open = PriorityQueue<Open> { a, b ->
            val score = a.score.compareTo(b.score)
            if (score != 0) score else a.ordinal.compareTo(b.ordinal)
        }
        // Route costs are nonnegative; a settled entry also records that the state cannot reopen.
        val settled = -1
        val costs = Object2IntOpenHashMap<Node>()
        costs.defaultReturnValue(Int.MAX_VALUE)
        costs.put(start, 0)
        var ordinal = 0
        open += Open(start, 0, baseDistance(start), ordinal++)
        var expanded = 0
        var peakQueue = 1
        fun finish(points: List<CivPosition>?, outcome: String): List<CivPosition>? {
            if (points == null) rejected(outcome)
            inspect(CivRouteSearchStats(expanded, ordinal, peakQueue, costs.size,
                (System.nanoTime() - started) / 1_000_000, outcome, from, to))
            return points
        }
        if (start == target && finishApproach.isEmpty()) return finish(listOf(from), "found")
        if (!allowed(target.x, target.y, target.z)) return finish(null, "route-target-blocked")
        if (columns.size <= MAXIMUM_SURFACE_COLUMNS) {
            val distances = horizontalDistances
            // The source itself is exempt from allowed(); retain any legal first step into the target component.
            if (!distances.containsKey(civsTerrainKey(start.x, start.z)) && DIRECTIONS.none { (dx, dz) ->
                val x = start.x + dx; val z = start.z + dz
                distances.containsKey(civsTerrainKey(x, z)) && (-1..1).any { allowed(x, start.y + it, z) }
            }) return finish(null, "route-disconnected")
        }
        val strip = CivsStreetStrip()
        while (open.isNotEmpty() && expanded < MAXIMUM_ROUTE_NODES) {
            val current = open.remove()
            if (costs.getInt(current.node) != current.cost) continue
            costs.put(current.node, settled)
            // Stale queue entries are bookkeeping, not expanded spatial states.
            expanded++
            val n = current.node
            val approachAt = if (finishApproach.isEmpty()) -1 else
                finishApproach.indexOfFirst { it.x == n.x && it.y - 1 == n.y && it.z == n.z }
            if (n.x == target.x && n.y == target.y && n.z == target.z || approachAt >= 0) {
                val tail = if (approachAt >= 0) finishApproach.drop(approachAt + 1) else finishApproach
                // A climb must retain its forward landing before turning onto the flat stub.
                val landing = !n.climbed || tail.firstOrNull()?.let { next ->
                    DIRECTIONS.getOrNull(n.direction) == (next.x - n.x to next.z - n.z) } != false
                if (landing) {
                    val reversed = mutableListOf(n)
                    var cursor = current
                    while (cursor.node != start) {
                        cursor = cursor.parent ?: return finish(null, "route-history")
                        reversed += cursor.node
                    }
                    val points = reversed.asReversed().map { CivPosition(it.x, it.y + 1, it.z) } + tail
                    if (points.size <= MAXIMUM_ROUTE_LENGTH && points.map { civsTerrainKey(it.x, it.z) }.distinct().size == points.size) {
                        val fitted = if (building.type.isInfrastructure) points else
                            followGround(points, prepared, streets, fullWidth, ::allowed)
                        if (!fullWidth || fitted === points && tail.isEmpty() || strip.fits(fitted))
                            return finish(fitted, "found")
                        if (tail.isEmpty() || fitted !== points && strip.fits(points)) return finish(points, "found")
                    }
                    if (finishApproach.isEmpty()) return finish(null, "route-length-or-repeat")
                }
            }
            var ancestorsReady = false
            val offSharedTrunk = preferSharedTrunk && discountedBounds != null && !onSharedRoad(civsTerrainKey(n.x, n.z))
            for ((direction, offset) in DIRECTIONS.withIndex()) for (dy in 0..2) {
                val (dx, dz) = offset
                val rise = when (dy) { 1 -> -1; 2 -> 1; else -> 0 }
                // A full turning landing joins the incoming high tread and outgoing high/low tread.
                // Arrival history is part of Node, so another viable approach to this column is retained.
                if (n.direction >= 0 && n.direction != direction &&
                    (n.climbed || rise < 0 || fullWidth && (n.descended || rise > 0))) continue
                if (n.climbed && rise < 0) continue // A one-column crest would need a full-block jump from one side.
                val x = n.x + dx; val y = n.y + rise; val z = n.z + dz
                if (!allowed(x, y, z) || x == start.x && z == start.z) continue
                val candidate = Node(x, y, z, direction, rise > 0, rise < 0)
                val previousCost = costs.getInt(candidate)
                if (previousCost == settled) continue
                val native = requireNotNull(columns.get(civsTerrainKey(candidate.x, candidate.z)))
                // A brief hummock or hollow should be cut/filled instead of adding two gratuitous climbs.
                val column = civsTerrainKey(candidate.x, candidate.z)
                val shared = onSharedRoad(column)
                // Adjacent strips of paving must meet within one step. Avoid a cliff alongside
                // a retained route before it strands the whole infrastructure forecast.
                val steepJoin = preferSharedTrunk && !shared && discountedBounds != null && DIRECTIONS.any { (xStep, zStep) ->
                    val neighbour = civsTerrainKey(x + xStep, z + zStep)
                    preferred.contains(neighbour) && retained.get(neighbour)?.let { abs(it.y - (y + 1)) > 1 } == true
                }
                val parallel = when {
                    steepJoin -> ROAD_LEVEL_CHANGE_COST * 2
                    offSharedTrunk && !shared -> parallelRoadCost(n, candidate, dx, dz)
                    else -> 0
                }
                val offStreet = offStreetCost(column, candidate.x, candidate.z)
                val turning = n.direction >= 0 && n.direction != direction
                // Between terraces let the contour and stair landings determine the bends.
                val bend = if (preferSharedTrunk && start.y == target.y && turning && !shared) ROAD_TURN_COST else 0
                val forecourtTurn = if (!turning) 0 else
                    (turnStreets.maxOfOrNull { (12 - abs(n.x - it.center.x) - abs(n.z - it.center.z)).coerceAtLeast(0) } ?: 0) * 12
                // Positive preferences keep the existing distance field a lower bound. Native
                // obstacles and grades still decide whether a shared axial street can exist.
                val flightStart = if (rise > 0 && !n.climbed || rise < 0 && !n.descended) ROAD_FLIGHT_START_COST else 0
                val cost = current.cost + (if (shared) 6 else 10) + abs(rise) * ROAD_LEVEL_CHANGE_COST + flightStart +
                    (if (shared) 0 else abs(native.groundY - candidate.y) * 2) + offStreet + forecourtTurn + parallel + bend
                if (cost >= previousCost) continue
                if (fullWidth && rise != 0 && !fitsFlight(n, x, y, z, dx, dz)) continue
                // A column has exactly one finished ground height. A cheap 3-D route can otherwise
                // climb by zigzagging through the same two columns at successively higher levels.
                // Closed ancestors cannot be reparented; refresh once per expansion, reusing only the allocation.
                if (!ancestorsReady) {
                    strip.clear()
                    var ancestor: Open? = current
                    while (ancestor != null) {
                        val at = ancestor.node
                        strip.centre(at.x, at.y, at.z)
                        if (fullWidth && (at.climbed || at.descended)) {
                            val prior = requireNotNull(ancestor.parent).node
                            strip.row(at.x, at.y, at.z, at.x - prior.x, at.z - prior.z)
                            if (!prior.climbed && !prior.descended)
                                strip.row(prior.x, prior.y, prior.z, at.x - prior.x, at.z - prior.z)
                        }
                        ancestor = ancestor.parent
                    }
                    ancestorsReady = true
                }
                if (!strip.acceptsCentre(x, y, z, column)) continue
                if (fullWidth && rise != 0 && (!strip.acceptsRow(x, y, z, dx, dz) ||
                    !n.climbed && !n.descended && !strip.acceptsRow(n.x, n.y, n.z, dx, dz))) continue
                costs.put(candidate, cost)
                open += Open(candidate, cost, cost + distance(candidate), ordinal++, current)
                peakQueue = maxOf(peakQueue, open.size)
            }
        }
        return finish(null, if (open.isNotEmpty()) "route-budget" else "route-exhausted")
    }

    private fun air(data: String) = data.substringBefore('[') in setOf("minecraft:air", "minecraft:cave_air", "minecraft:void_air")
    private val DIRECTIONS = arrayOf(0 to 1, 1 to 0, 0 to -1, -1 to 0)
    // Three-wide streets are still neighbours across a one-block grass median.
    private val PARALLEL_OFFSETS = intArrayOf(-1, 1, -2, 2, -3, 3, -4, 4)
    private val FALLING_GROUND = setOf("minecraft:sand", "minecraft:red_sand", "minecraft:gravel")
}

/** Only exact journaled centreline surfaces qualify; similarly coloured foundation fill does not. */
internal fun CivTerraformPlan.preparedRouteSurfaces(): List<CivPlanBlock> {
    val surfaces = route.mapTo(hashSetOf()) { it.copy(y = it.y - 1) }
    return blocks.filter { it.position in surfaces && it.after in CivsWallApproachCleanup.FINISHES }
}
