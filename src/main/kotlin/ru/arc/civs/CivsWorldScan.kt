package ru.arc.civs

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.TileState
import org.bukkit.inventory.InventoryHolder
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.Waterlogged
import org.bukkit.block.data.type.Chest
import org.bukkit.block.data.type.Leaves
import java.util.UUID
import java.util.concurrent.CompletableFuture

import ru.arc.civs.CivsTerrainPolicy.naturalTerraform
import ru.arc.civs.CivsTerrainPolicy.fullTerraformSupport
import ru.arc.civs.CivsTerrainPolicy.routeTerraformSupport
import ru.arc.civs.CivsTerrainPolicy.passableTerraform
import ru.arc.civs.CivsTerrainPolicy.MAXIMUM_TREE_READS
import ru.arc.civs.CivsTerrainPolicy.MAXIMUM_TREE_LEDGER_PROBE
import ru.arc.civs.CivsTerrainPolicy.PROTECTED_TERRAIN
import ru.arc.civs.CivsTerrainPolicy.TERRAFORM_GROUND

private val PLATFORM_EDGE_FACES = listOf(BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN)
private val PLATFORM_EDGE_AQUATIC = setOf(Material.BUBBLE_COLUMN, Material.KELP, Material.KELP_PLANT,
    Material.SEAGRASS, Material.TALL_SEAGRASS)
private val PLATFORM_EDGE_GROUNDED_COVER = setOf(Material.SHORT_GRASS, Material.TALL_GRASS, Material.FERN,
    Material.LARGE_FERN, Material.SNOW, Material.LEAF_LITTER, Material.WILDFLOWERS, Material.PINK_PETALS)

/** Per-request native scan state. The host alone admits, schedules and retires scans. */
internal abstract class CivsWorldScan<T>(
    private val access: CivsWorld,
    val cityId: UUID, val owner: UUID, val worldId: UUID, val building: CivBuilding,
) {
    val future = CompletableFuture<T>()
    protected lateinit var world: World
    protected val seen = HashSet<CivPosition>()
    private val seenTerrain = HashSet<CivPosition>()
    private var farmPlatform: CivsAutonomousTerraform.FarmPlatform? = null
    private var profiledRoute: List<CivPosition>? = null
    private var profiledCity: Settlement? = null
    private var crossing: CivsGateCrossing? = null
    private var roadFloors: Map<Long, CivPosition> = emptyMap()
    private val treeSupports = HashMap<Long, CivPosition>()
    private var treeProbe: CivPosition? = null
    private var treeProbeDepth = 0
    private val palette = HashMap<String, BlockData>()
    private val standingColumns = HashMap<UUID, Pair<List<CivBuilding>, Map<Long, CivPosition>>>()
    private val terrainPlots = HashMap<UUID, TerrainPlots>()

    /** Reuse only layout geometry. Owner, registered containers and pending receipts are read live. */
    private class TerrainPlots(city: Settlement) {
        private val buildings = city.buildings
        private val planned = city.constructionFootprints()
        val plots = civsProtectedBuildings(city).map { it to CivsWorksiteLayouts.fieldBounds(it) }.toList()

        fun matches(city: Settlement) = buildings === city.buildings && city.matchesConstructionFootprints(planned)
    }
    private val authoredControl = building.control.takeIf { CivsBlueprints.hasAuthoredControl(building) }
    protected var retargetSource: CivBuilding? = null
        private set
    protected var index = 0
    private val startedAt = System.nanoTime()

    init {
        requireCivs(civsBoxVolume(building.bounds) in 1..CivsStore.MAX_PLAN_BLOCKS.toLong(), "invalid-building")
        requireCivs(building.entrance.y in -4_095..4_095, "invalid-building")
        authoredControl?.let { requireCivs(building.bounds.contains(it.x, it.y, it.z), "invalid-building") }
    }

    fun validateContext() {
        world = access.scanWorld(worldId) ?: throw CivsRejection("world-unavailable")
        requireCivs(building.bounds.min.y >= world.minHeight && building.bounds.max.y < world.maxHeight &&
            building.entrance.y in world.minHeight until world.maxHeight &&
            (authoredControl?.y?.let { it in world.minHeight until world.maxHeight } != false), "outside-world")
        val border = world.worldBorder
        val min = building.bounds.min
        val max = building.bounds.max
        requireCivs(border.isInside(Location(world, min.x.toDouble(), min.y.toDouble(), min.z.toDouble())) &&
            border.isInside(Location(world, max.x + 1.0 - 1e-6, max.y.toDouble(), max.z + 1.0 - 1e-6)) &&
            border.isInside(Location(world, building.entrance.x + 0.5, building.entrance.y.toDouble(), building.entrance.z + 0.5)) &&
            (authoredControl?.let { border.isInside(Location(world, it.x + 0.5, it.y.toDouble(), it.z + 0.5)) } != false),
            "outside-border")
        val all = access.scanCities()
        val city = all.firstOrNull { it.id == cityId }
        requireCivs(city == null || city.owner == owner && city.worldId == worldId, "not-authorized")
        if (city?.autonomy?.plan !== profiledCity?.autonomy?.plan || city?.buildings !== profiledCity?.buildings) {
            profiledCity = city
            profiledRoute = null
        }
        requireCivs(city != null || building.type == BuildingType.TOWN_HALL && building.level == 1, "not-authorized")
        if (city != null) {
            requireCivs(city.contains(min.x, min.z) && city.contains(max.x, max.z) &&
                city.contains(building.entrance.x, building.entrance.z), "outside-city")
        }
        requireCivs(all.none { it.id != cityId && it.worldId == worldId && civsIntersectsCity(building.bounds, it) }, "city-overlap")
        requireCivs(all.filter { it.worldId == worldId }.none { other ->
            civsProtectedBuildings(other).any {
                (other.id != cityId || it.id != building.id) && (it.bounds.overlaps(building.bounds) ||
                    it.control?.let { p -> building.bounds.contains(p.x, p.y, p.z) || p == building.control } == true ||
                    building.control?.let { p -> it.bounds.contains(p.x, p.y, p.z) } == true)
            } || other.pendingControls.orEmpty().any { receipt ->
                (other.id != cityId || receipt.buildingId != building.id) && receipt.approach.orEmpty().any { cell ->
                    building.bounds.contains(cell.position.x, cell.position.y, cell.position.z) || cell.position == building.control
                }
            }
        }, "building-overlap")
        retargetSource = if (city != null && building.type == BuildingType.TOWN_HALL && building.level == 1 &&
            building.phase == BuildingPhase.CONSTRUCTING && (city.construction == null || city.construction.plannedBuilding == building))
            city.building(building.id)?.takeIf { civsAutonomousHallRetarget(city, it, building) } else null
        validateIdentity(city)
    }

    protected fun currentCity(): Settlement? = access.scanCities().firstOrNull { it.id == cityId }

    protected fun ownerCanModify(block: Block, placing: Material? = null): Boolean =
        access.canModify(owner, block, placing)

    /** A null expected building means a new site within an existing city. */
    protected fun requireUnchangedBuilding(city: Settlement?, expected: CivBuilding?) {
        requireCivs(city != null && city.pendingDeletion == null && city.building(building.id) == expected, "stale-building")
    }

    protected fun requireCivs(condition: Boolean, reason: String) {
        if (!condition) throw CivsRejection(reason)
    }

    abstract fun validateIdentity(city: Settlement?)
    abstract fun step()
    open fun ready(): Boolean = true

    protected fun read(position: CivPosition): Block {
        requireCivs(position.y in world.minHeight until world.maxHeight, "outside-world")
        requireCivs(world.isChunkLoaded(position.x shr 4, position.z shr 4), "chunks-unloaded")
        return world.getBlockAt(position.x, position.y, position.z)
    }

    /** Terrain extends beyond the schematic; check the exact position rather than its broad route box. */
    protected fun checkTerrainOwnership(position: CivPosition, repair: CivAutonomousAccessRepair? = null,
        allowUnpublished: Boolean = false) {
        requireCivs(position.y in world.minHeight until world.maxHeight, "outside-world")
        requireCivs(world.worldBorder.isInside(Location(world, position.x + .5, position.y.toDouble(), position.z + .5)),
            "outside-border")
        val all = access.scanCities()
        val city = all.firstOrNull { it.id == cityId }
        requireCivs(city != null || allowUnpublished && building.type == BuildingType.TOWN_HALL && building.level == 1,
            "not-authorized")
        if (city != null) {
            requireCivs(city.owner == owner && city.worldId == worldId && city.pendingDeletion == null, "not-authorized")
            requireCivs(city.contains(position.x, position.z), "outside-city")
        }
        val futureControl = position == building.control && retargetSource?.control?.let { it != position } == true
        requireCivs(position != building.control || futureControl, "protected-terrain")
        for (other in all) {
            if (other.worldId != worldId) continue
            requireCivs(other.id == cityId || !other.contains(position.x, position.z), "city-overlap")
            requireCivs(other.inventory?.containers?.contains(position) != true, "registered-container")
            val layout = terrainPlots[other.id]?.takeIf { it.matches(other) }
                ?: TerrainPlots(other).also { terrainPlots[other.id] = it }
            for ((occupied, field) in layout.plots) {
                requireCivs(position != occupied.control || futureControl && other.id == cityId && occupied == building,
                    "building-overlap")
                val retained = other.id != cityId || occupied.id != building.id || occupied.phase == BuildingPhase.ACTIVE
                if (retained) {
                    requireCivs(!occupied.bounds.contains(position.x, position.y, position.z), "building-overlap")
                    if (field != null && position.x in field.min.x..field.max.x && position.z in field.min.z..field.max.z)
                        requireCivs(!CivsWorksiteLayouts.isField(occupied, position.x, position.z), "building-overlap")
                }
            }
            val repairedPair = repair?.takeIf { other.id == cityId && position == it.cell.position }
            val approachCity = if (repairedPair == null) other else other.copy(buildings = other.buildings.filter {
                it.id != repairedPair.protectedBuildingId && it.id != repairedPair.offendingBuildingId
            })
            val standing = if (repairedPair == null) retainedStanding(other)
                else CivAutonomousAccess().standing(approachCity, repairedPair.protectedBuildingId)
            requireCivs(civsTerrainKey(position.x, position.z) !in standing, "building-overlap")
            requireCivs(other.pendingControls.orEmpty().none { receipt ->
                receipt.position == position || (other.id != cityId || receipt.buildingId != building.id) &&
                    receipt.approach.orEmpty().any { it.position == position }
            }, "building-overlap")
        }
    }

    /** Only detached building lists are cached; a published geometry change invalidates its city's entry. */
    private fun retainedStanding(city: Settlement): Map<Long, CivPosition> {
        standingColumns[city.id]?.let { if (it.first === city.buildings) return it.second }
        return CivAutonomousAccess().standing(city, building.id).also {
            standingColumns[city.id] = city.buildings to it
        }
    }

    // Each scan owns its detached route. A lowered wall approach replaces the list.
    protected fun roadFloors(route: List<CivPosition>): Map<Long, CivPosition> {
        if (profiledRoute !== route) {
            roadFloors = CivsAutonomousTerraform.roadProfile(route)
            crossing = CivsGateCrossing.from(profiledCity, building.type, route)
            profiledRoute = route
        }
        return roadFloors
    }

    private fun foundationInfill(material: Material, p: CivPosition, route: List<CivPosition>): Boolean {
        val roadFloor = if (route.isNotEmpty() && (material == Material.WATER || material == Material.LAVA ||
                material == Material.ICE)) {
            val lane = roadFloors(route)[civsTerrainKey(p.x, p.z)]
            val gate = crossing
            when {
                lane != null && (material != Material.ICE || gate?.covers(p.x, p.z) == true) -> lane
                gate != null && material != Material.LAVA && gate.footing(p.x, p.z) ->
                    gate.level(route)?.let { p.copy(y = it) }
                else -> null
            }
        } else null
        return CivsTerrainPolicy.foundationInfill(material, building, p, roadFloor)
    }

    /** Natural freeze/thaw of source water at the same signed elevation.
     * Flowing water, other ice, lava and arbitrary changes stay exact. */
    protected fun gateSource(cell: CivPlanBlock, current: String, route: List<CivPosition>): Boolean {
        if (!CivsGateCrossing.seasonal(cell) || current != cell.before &&
            !(current == "minecraft:ice" && CivsGateCrossing.source(cell.before) ||
                cell.before == "minecraft:ice" && CivsGateCrossing.source(current))) return false
        val p = cell.position
        val lanes = roadFloors(route)
        val gate = crossing ?: return false
        if (!gate.covers(p.x, p.z)) return false
        val floor = if (gate.footing(p.x, p.z)) gate.level(route)
            else lanes[civsTerrainKey(p.x, p.z)]?.y
        return floor != null && p.y in (floor - CivsGateCrossing.DEPTH + 1)..floor
    }

    // Post strips are outside the street. Preserve the entire captured gap,
    // including the air above the water, through admission and the first write.
    protected fun exactTerrainSource(cell: CivPlanBlock, route: List<CivPosition>): Boolean {
        if (capturedInfill(cell)) return true
        if (route.isEmpty() || building.type !in CivsSettlementLayout.exteriorTypes ||
            profiledCity?.autonomy?.plan?.grid == null) return false
        roadFloors(route)
        return crossing?.footing(cell.position.x, cell.position.z) == true
    }
    protected fun capturedInfill(cell: CivPlanBlock): Boolean =
        (cell.after == "minecraft:dirt" || cell.after == "minecraft:coarse_dirt" || cell.after == "minecraft:stone") &&
            (cell.before == "minecraft:ice" || cell.before == "minecraft:water" || cell.before.startsWith("minecraft:water[") ||
                cell.before == "minecraft:lava" || cell.before.startsWith("minecraft:lava["))

    protected fun checkTerraformBlock(block: Block, after: BlockData, tree: Boolean = false,
        allowUnpublished: Boolean = false, acceptedPlan: Boolean = false, foundation: CivPlanBlock? = null,
        route: List<CivPosition> = emptyList()) {
        checkTerrainOwnership(CivPosition(block.x, block.y, block.z), allowUnpublished = allowUnpublished)
        val state = if (block.type.isAir) null else block.state
        if ((state as? InventoryHolder)?.inventory?.any { it != null && !it.type.isAir } == true)
            rejectAt("container-not-empty", block)
        if (block.type in PROTECTED_TERRAIN || state is TileState) rejectAt("protected-terrain", block)
        val infill = foundation?.takeIf { capturedInfill(it) }
        if (foundation != null && exactTerrainSource(foundation, route)) {
            val current = block.blockData.asString
            if (current != foundation.before && !gateSource(foundation, current, route)) rejectAt("world-changed", block)
        }
        if (!acceptedPlan && !naturalTerraform(block) &&
            (infill == null || !foundationInfill(block.type, infill.position, route))) rejectAt("autonomy-terrain", block)
        if (!acceptedPlan && tree && Tag.LOGS.isTagged(block.type)) {
            val support = treeSupports[civsTerrainKey(block.x, block.z)] ?: rejectAt("autonomy-terrain", block)
            val ground = read(support)
            if (!naturalTerraform(ground) || ground.type.hasGravity() || !fullTerraformSupport(ground))
                rejectAt("autonomy-terrain", ground)
        }
        // checkTerrainTarget has already proved the exact lane or signed mouth.
        // A control preparation has no route and can never use a lowered path.
        requireCivs(after.material.isAir || after.material in TERRAFORM_GROUND ||
            after.material == Material.DIRT_PATH && route.isNotEmpty(), "invalid-plan")
        if (!ownerCanModify(block, after.material)) rejectAt("lands-denied", block)
    }

    /** Nearby original canopy evidence survives top-down cuts, bottom-up fill and a partial crash. */
    protected fun treeLedgerProof(cells: List<CivPlanBlock>, cursor: Int): Boolean {
        val cell = cells[cursor]
        if (!Tag.LOGS.isTagged(parse(cell.before).material)) return false
        for (i in maxOf(0, cursor - MAXIMUM_TREE_LEDGER_PROBE)..minOf(cells.lastIndex, cursor + MAXIMUM_TREE_LEDGER_PROBE)) {
            val above = cells[i]
            if (above.position.x != cell.position.x || above.position.z != cell.position.z) continue
            val rise = above.position.y.toLong() - cell.position.y
            val after = parse(above.after).material
            if (rise !in 1..MAXIMUM_TREE_READS.toLong() || !after.isAir && after !in TERRAFORM_GROUND) continue
            val leaves = parse(above.before) as? Leaves
            if (leaves != null && !leaves.isPersistent) return true
        }
        return false
    }

    /** One support probe per queue unit; no downward native loop on a write. */
    protected fun treeSupportReady(position: CivPosition): Boolean {
        val key = civsTerrainKey(position.x, position.z)
        treeSupports[key]?.let { if (it.y < position.y) return true else treeSupports.remove(key) }
        if (treeProbe != position) { treeProbe = position; treeProbeDepth = 0 }
        requireCivs(treeProbeDepth < MAXIMUM_TREE_READS, "autonomy-terrain")
        val below = read(position.copy(y = position.y - ++treeProbeDepth))
        if (below.type == Material.BARREL && building.control == CivPosition(below.x, below.y, below.z) &&
            access.scanCities().any { city -> city.id == cityId && city.owner == owner && city.worldId == worldId &&
                city.building(building.id)?.let { it.phase == BuildingPhase.SITE && it.control == building.control } == true }) {
            checkControl(below)
            return false
        }
        if (naturalTerraform(below) && !below.type.hasGravity() && fullTerraformSupport(below)) {
            treeSupports[key] = CivPosition(below.x, below.y, below.z)
            return true
        }
        if (!naturalTerraform(below)) rejectAt("autonomy-terrain", below)
        return false
    }

    protected fun captureTerraformCell(column: CivTerraformColumn, y: Int, available: Boolean = true,
        route: List<CivPosition> = emptyList()): CivTerraformCell {
        val position = CivPosition(column.x, y, column.z)
        val block = read(position)
        val data = block.blockData
        val cover = (column.streetEdge != null && column.groundY <= column.floorY ||
            column.platformShoulderFrom != null && column.groundY < column.floorY) &&
            y == column.floorY + 1 && CivsAutonomousTerraform.hallCover(data.asString) ||
            CivsCurbPlants.clearing(column, y, data.asString)
        val after = if (cover) Material.AIR else column.shoulderChange(y)?.let { parse(it).material }
        val infill = !column.preserve && column.platformShoulderFrom == null && column.streetEdge == null &&
            column.bankCut == null && y <= column.groundY && foundationInfill(data.material, position, route)
        val safe = !column.retainsClearance && available && (infill || naturalTerraform(block)) && ownerCanModify(block, after) &&
            (after == null || edgeObstacle(block, after,
                inspectCutTop = cover && CivsCurbPlants.upper(data.asString), route = route) == null) && try {
            checkTerrainOwnership(position); true
        } catch (_: CivsRejection) { false }
        return CivTerraformCell(position, data.asString, safe,
            !infill && !CivsTerrainPolicy.naturalLeaves(data) && (column.preserve || !block.type.hasGravity()) &&
                (if (column.preserve) routeTerraformSupport(block) else fullTerraformSupport(block)), passableTerraform(block))
    }

    /** Between surveying and cutting an exposed slope, ordinary dirt can grow turf or lose its snow.
     * Only signed edge cells get this equivalence. A path, coarse dirt and all other blocks stay exact. */
    protected fun edgeAlreadyApplied(block: Block, current: String, cell: CivPlanBlock, paid: Boolean = false): Boolean {
        if (current == cell.after) return true
        if (current == cell.before) return false
        fun grass(state: String) = state == "minecraft:grass_block[snowy=false]" ||
            state == "minecraft:grass_block[snowy=true]" || state == "minecraft:grass_block"
        fun soil(state: String) = state == "minecraft:dirt" || grass(state)
        if (soil(current) && soil(cell.after)) return true
        if (soil(current) && soil(cell.before)) return false
        // Only a signed cap or a fill can trade air for light ground cover.
        // The normal support, neighbourhood, protection and ownership checks still apply.
        fun light(state: String) = state == "minecraft:air" || CivsAutonomousTerraform.hallCover(state)
        if (light(current) && light(cell.before) &&
            (soil(cell.after) || cell.after == "minecraft:air" || cell.after in CivsWallApproachCleanup.FINISHES)) return false
        // A paid, already excavated cell can collect a fresh snow layer before replay.
        if (paid && cell.after == "minecraft:air" && CivsAutonomousTerraform.hallCover(current) &&
            parse(cell.before).material in CivsTerrainPolicy.PLATFORM_EDGE_GROUND) return false
        rejectAt("world-changed", block)
    }

    protected class EdgeObstacle(val face: BlockFace, val material: Material?, val cause: String)

    protected fun rejectEdge(block: Block, obstacle: EdgeObstacle, cover: Boolean = false): Nothing =
        rejectAt("platform-edge-obstructed", block, mapOf("edge_obstacle" to
            ((if (cover) "cover-" else "") + obstacle.face.name.lowercase() + "-" + obstacle.cause +
                (obstacle.material?.let { "-" + it.name.lowercase() } ?: ""))))

    /** A paid turf cut may independently prove a neighbouring street. Never
     * accept an exception for capture, a different grade or a detached stair. */
    protected open fun independentPath(cut: Block, side: CivPosition): Boolean = false
    protected open fun checkCutBase(below: Block) = Unit

    /** Reuse the failing read for diagnostics. A missing witness never loads its chunk. */
    protected fun edgeObstacle(block: Block, after: Material, inspectCutTop: Boolean,
        route: List<CivPosition>): EdgeObstacle? {
        for (face in PLATFORM_EDGE_FACES) {
            val at = CivPosition(block.x + face.modX, block.y + face.modY, block.z + face.modZ)
            if (at.y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(at.x shr 4, at.z shr 4))
                return EdgeObstacle(face, null, "unavailable")
            val neighbor = read(at)
            val type = neighbor.type
            if (face == BlockFace.DOWN && after.isAir) checkCutBase(neighbor)
            if (type.isAir) continue
            val data = neighbor.blockData
            if (neighbor.isLiquid || (data as? Waterlogged)?.isWaterlogged == true || type in PLATFORM_EDGE_AQUATIC)
                return EdgeObstacle(face, type, "wet")
            if (!after.isAir || face == BlockFace.DOWN) continue
            if (face == BlockFace.UP) {
                if (inspectCutTop || type !in CivsTerrainPolicy.PLATFORM_EDGE_GROUND &&
                    !CivsAutonomousTerraform.hallCover(data.asString) &&
                    (!CivsCurbPlants.upper(data.asString) || CivsCurbPlants.tip(block.blockData.asString) != data.asString))
                    return EdgeObstacle(face, type, "overhead")
            } else if (!type.isOccluding && data !is Chest && type !in PLATFORM_EDGE_GROUNDED_COVER) {
                // Rooted flowers beside another plant cannot be attached to its side.
                if (CivsCurbPlants.grounded(data.asString) && CivsCurbPlants.grounded(block.blockData.asString)) continue
                // A dry tread on the retained grade does not attach to this cut. Never use it as
                // support or replace it. A block above the cut still vetoes it.
                val road = type == Material.DIRT_PATH || civsRetainedRouteStep(data) && CivsRoadMaintenance.surface(data.asString)
                if (!road) return EdgeObstacle(face, type, "side")
                val onGrade = if (profiledRoute === route) roadFloors[civsTerrainKey(at.x, at.z)] == at
                    else CivsAutonomousTerraform.roadProfileContains(route, at)
                if (!onGrade && !(type == Material.DIRT_PATH && independentPath(block, at)))
                    return EdgeObstacle(face, type, "off-grade")
            }
        }
        return null
    }

    protected fun platformEdgeSupport(block: Block, cell: CivPlanBlock, plan: CivTerraformPlan, placing: Boolean): Boolean {
        if (block.y <= world.minHeight) return false
        val below = read(CivPosition(block.x, block.y - 1, block.z))
        if (below.type in CivsTerrainPolicy.PLATFORM_EDGE_GROUND) return fullTerraformSupport(below)
        if (below.type != Material.ICE || !fullTerraformSupport(below) || cell.before != "minecraft:air" ||
            cell.after != CivsEntrancePath.GRASS || block.type != Material.AIR ||
            (1..2).any { read(cell.position.copy(y = block.y + it)).type != Material.AIR }) return false
        return civsDoorstepFill(building, plan.route, cell.position) { at, target ->
            val fill = plan.blocks.firstOrNull { it.position == at }
            fill?.before == "minecraft:air" && fill.after == target && at !in plan.platformEdgeCells.orEmpty() &&
                (!placing || read(at).blockData.asString == target)
        }
    }

    protected fun checkTerraformCell(cell: CivPlanBlock, terrain: CivTerraformPlan) {
        requireCivs(seenTerrain.add(cell.position), "invalid-plan")
        checkTerrainTarget(cell, terrain)
    }

    protected fun checkTerrainTarget(cell: CivPlanBlock, terrain: CivTerraformPlan) {
        requireCivs(terrain.bounds.contains(cell.position.x, cell.position.y, cell.position.z) &&
            (cell.position != building.control ||
                cell.after == "minecraft:air" && retargetSource != null), "invalid-plan")
        val edge = cell.position in terrain.platformEdgeCells.orEmpty()
        if (edge) {
            if (building.type == BuildingType.FARM && farmPlatform == null) farmPlatform = CivsAutonomousTerraform.farmPlatform(building)
            requireCivs(CivsAutonomousTerraform.validPlatformEdgeCell(building, cell, terrain.route.isEmpty(), farmPlatform,
                terrain.route), "invalid-plan")
            if (terrain.route.isNotEmpty()) checkEdgeGap(cell, requireNotNull(terrain.platformEdgeCells))
        }
        val source = terrain.route.firstOrNull()
        if (source == null && edge) {
            requireCivs(currentCity()?.let { civsFoundingHall(it, building) } == true && terrain.groundY == building.anchor.y,
                "invalid-plan")
        } else if (source == null) {
            val p = cell.position
            val footprint = CivsAutonomousGeometry.horizontalContains(building.bounds, p)
            val entrance = p.x == building.entrance.x && p.z == building.entrance.z
            val ground = if (entrance && !footprint) building.entrance.y - 1 else building.anchor.y
            requireCivs(footprint || entrance, "invalid-plan")
            requireCivs(if (parse(cell.after).material.isAir) p.y > ground
                else cell.after == "minecraft:dirt" && p.y <= ground, "invalid-plan")
        } else requireCivs(cell.before == cell.after || cell.position.x != source.x || cell.position.z != source.z ||
            cell.position.y !in source.y - 1..source.y + 1, "autonomy-no-path")
        val after = parse(cell.after)
        if (after.material == Material.DIRT_PATH) {
            if (building.type == BuildingType.FARM && farmPlatform == null) farmPlatform = CivsAutonomousTerraform.farmPlatform(building)
            val scheduled = cell.position in terrain.stairPaths.orEmpty()
            if (scheduled) {
                val city = currentCity()
                requireCivs(city != null && city.construction?.batches?.stairStyle == city.style &&
                    city.construction?.plannedBuilding == building, "invalid-plan")
            }
            requireCivs(CivsStreetStairs.validPath(building, cell, terrain.route, roadFloors(terrain.route), farmPlatform,
                edge, scheduled), "invalid-plan")
        } else requireCivs(after.material.isAir || after.material in TERRAFORM_GROUND, "invalid-plan")
        requireCivs(parse(cell.before).asString == cell.before && after.asString == cell.after, "invalid-plan")
    }

    /** A one-cell pocket below the turf must stay empty until the last cut or
     * surface edit. The lower cursor may start a fresh batch after a restart. */
    private fun checkEdgeGap(cell: CivPlanBlock, edges: Set<CivPosition>) {
        val p = cell.position
        fun verify(gap: CivPosition) {
            val block = read(gap)
            if (block.type != Material.AIR) rejectAt("platform-edge-obstructed", block,
                mapOf("edge_obstacle" to "changed-gap-${block.type.name.lowercase()}"))
        }
        if (cell.after == "minecraft:air") {
            val gap = p.copy(y = p.y - if (CivsAutonomousTerraform.hallCover(cell.before)) 2 else 1)
            if (gap !in edges && p.copy(y = gap.y - 1) in edges) verify(gap)
        } else if (cell.after != CivsEntrancePath.GRASS) return
        for (dy in 1 until CivsAutonomousTerraform.MAX_ROUTED_BANK_CUT) {
            val gap = p.copy(y = p.y + dy)
            if (gap in edges) continue
            if (p.copy(y = gap.y + 1) in edges) verify(gap)
            return
        }
    }

    /** Standing coordinates are proven against the future earthworks, never a teleported endpoint. */
    protected fun checkTerrainRouteCell(terrain: CivTerraformPlan, overlay: Map<CivPosition, CivPlanBlock>, cursor: Int) {
        val standing = terrain.route[cursor / 3]
        val offset = cursor % 3 - 1
        val position = standing.copy(y = standing.y + offset)
        val block = read(position)
        requireCivs(world.worldBorder.isInside(Location(world, position.x + .5, position.y.toDouble(), position.z + .5)),
            "outside-border")
        requireCivs(currentCity()?.contains(position.x, position.z) == true, "outside-city")
        val change = overlay[position]
        if (cursor < 3) requireCivs(change == null || change.before == change.after, "autonomy-no-path")
        val after = change?.let { parse(it.after) }
        if (offset == -1) {
            val support = if (after == null) routeTerraformSupport(block) else
                after.material in TERRAFORM_GROUND || after.material == Material.DIRT_PATH
            if (!support) rejectAt("autonomy-no-path", block)
        } else {
            val clear = if (after == null) passableTerraform(block) else after.material.isAir
            if (!clear) rejectAt("autonomy-no-path", block)
        }
    }

    protected fun checkPaidGateCell(floors: List<CivPosition>, cursor: Int) {
        val floor = floors[cursor / 3]
        val offset = cursor % 3
        checkPaidGateCell(read(floor.copy(y = floor.y + offset)), offset == 0)
    }

    protected fun checkPaidGateCell(block: Block, floor: Boolean) {
        if (!ownerCanModify(block)) rejectAt("lands-denied", block)
        val safe = if (floor) naturalTerraform(block) && routeTerraformSupport(block) else passableTerraform(block)
        if (!safe) rejectAt("gate-paid-floor", block)
    }

    protected fun rejectAt(reason: String, block: Block, states: Map<String, String> = emptyMap()): Nothing = throw CivsRejection(reason, mapOf(
        "block" to block.type.name,
        "x" to block.x.toString(), "y" to block.y.toString(), "z" to block.z.toString(),
        "world" to block.world.uid.toString(), "world_name" to block.world.name,
    ) + states)

    protected fun checkCell(position: CivPosition) {
        requireCivs(building.bounds.contains(position.x, position.y, position.z) && seen.add(position), "invalid-plan")
    }

    protected fun parse(text: String): BlockData = palette.getOrPut(text) {
        requireCivs(text.length in 1..CivsStore.MAX_BLOCK_STATE_CHARS, "invalid-plan")
        try { Bukkit.createBlockData(text) } catch (_: IllegalArgumentException) { throw CivsRejection("invalid-plan") }
    }

    protected open fun checkControl(block: Block) {
        if (block.type != Material.BARREL) rejectAt("control-position-missing", block)
        if (!ownerCanModify(block, Material.BARREL)) rejectAt("lands-denied", block)
    }

    /** Only the preserved control needs a separate read; approach terrain is not part of construction. */
    protected fun checkPreservedControl() {
        retargetSource?.takeIf { it.control != building.control }?.control?.let { source ->
            val block = read(source)
            if (block.type != Material.BARREL) rejectAt("control-position-missing", block)
            if (!ownerCanModify(block, Material.BARREL)) rejectAt("lands-denied", block)
            return
        }
        val position = building.control ?: return
        val block = read(position)
        if (authoredControl != null) return checkControl(block)
        // Legacy controls can lie outside the old footprint and still must not replace player data.
        if (block.type != Material.BARREL && (block.state is TileState || block.type in PROTECTED_TERRAIN))
            rejectAt("control-obstructed", block)
        if (!ownerCanModify(block, Material.BARREL)) rejectAt("lands-denied", block)
    }

    protected fun finish(value: T) {
        validateContext()
        access.retireScan(this)
        CivsDiagnostics.event("world_scan", "city" to cityId, "building" to building.id,
            "phase" to javaClass.simpleName.lowercase(), "cells" to index,
            "elapsed_ms" to (System.nanoTime() - startedAt) / 1_000_000, "outcome" to "completed")
        future.complete(value)
    }

    fun guarded(action: () -> Unit) {
        if (future.isDone) return
        try { action() } catch (failure: Exception) {
            fail(failure)
        } catch (failure: LinkageError) {
            fail(failure)
        }
    }

    private fun fail(failure: Throwable) {
        access.retireScan(this)
        val rejection = CivsDiagnostics.rejection(failure)
        CivsDiagnostics.event("world_scan", "city" to cityId, "building" to building.id,
            "phase" to javaClass.simpleName.lowercase(), "cells" to index,
            "elapsed_ms" to (System.nanoTime() - startedAt) / 1_000_000,
            "outcome" to if (rejection == null) "failed" else "rejected",
            "reason" to (rejection?.reason ?: CivsDiagnostics.cause(failure)?.javaClass?.simpleName),
            "detail" to rejection?.values)
        future.completeExceptionally(failure)
    }
}
