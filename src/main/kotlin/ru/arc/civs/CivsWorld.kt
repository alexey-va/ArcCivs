package ru.arc.civs

import me.angeschossen.lands.api.LandsIntegration
import me.angeschossen.lands.api.flags.type.Flags
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.SoundCategory
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.TileState
import org.bukkit.inventory.InventoryHolder
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.Waterlogged
import org.bukkit.block.data.type.Chest as ChestData
import org.bukkit.plugin.Plugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.api.ArcSchematicBlock
import ru.arc.paper.api.ArcSceneObservationService
import ru.arc.paper.chunk.PaperChunkKey
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import ru.arc.civs.CivsTerrainPolicy.naturalTerraform
import ru.arc.civs.CivsTerrainPolicy.fullTerraformSupport
import ru.arc.civs.CivsTerrainPolicy.requireTerrainRoute
import ru.arc.civs.CivsTerrainPolicy.TREE_GROUND
import ru.arc.civs.CivsTerrainPolicy.terraformMaterial

/**
 * Settlement-specific placement policy; Core remains the sole schematic mutation owner.
 * Requests may arrive on any thread. Native scan steps run in one lifecycle-owned timer,
 * sharing a time-bounded 2048-cell budget across at most four scans. The existing chunk
 * lifecycle prepares each scan's temporary footprint before its first native read.
 * Explicit storage rack repair is the guarded maintenance mutation in the same native budget.
 * Final revalidation must follow publication of the durable, protected construction footprint.
 */
class CivsWorld(
    private val plugin: Plugin,
    tasks: LifecycleTaskScope,
    private val nanoTime: () -> Long = System::nanoTime,
    private val navigationSettings: CivsNavigationSettings = CivsNavigationSettings(),
    private val nativeWork: ru.arc.core.BudgetedTaskQueue? = null,
    private val cities: () -> Collection<Settlement>,
) : AutoCloseable {
    internal var onTerrainChanged: (UUID, Collection<CivPosition>) -> Unit = { _, _ -> }
    internal var scanChunks: ((UUID, UUID, Set<PaperChunkKey>) -> CivsChunkDemand)? = null
    internal var accessRepairBlocked: (UUID, UUID, CivPosition) -> Boolean = { _, _, _ -> false }
    private val roadWorld = CivsRoadWorld(plugin, cities, ::canModify) { closed }
    private val monitor = Any()
    private val pending = LinkedHashSet<CivsWorldScan<*>>()
    private val scanFootprints = mutableMapOf<CivsWorldScan<*>, Set<PaperChunkKey>>()
    private val scanDemands = mutableMapOf<CivsWorldScan<*>, CivsChunkDemand>()
    private var closed = false
    private var nextScan = 0
    private var scanTask: CompletableFuture<Unit>? = null
    private var scanTick: Int? = null
    private var tickSequence = 0L
    private var accessRepairChangedTick = Long.MIN_VALUE
    private var lands: CivsLandsAccess? = null
    private val timer = tasks.runTimer(1, 1, ::tick)

    fun capture(
        cityId: UUID, owner: UUID, worldId: UUID, building: CivBuilding,
        cells: List<ArcSchematicBlock>, previous: CivBuilding?, terrain: CivTerraformPlan? = null,
        adminPlacement: Boolean = false, constructionStorage: Boolean = false, acceptedStorage: List<CivPlanBlock>? = null,
    ): CompletableFuture<CivPlacementPlan> = admit(terrainPoints(terrain)) {
        requireCivs(cells.size in 1..CivsStore.MAX_PLAN_BLOCKS, "invalid-plan")
        CivsPlacementScan.Capture(this, ::includeScanColumns, cityId, owner, worldId, building, cells.toList(), previous,
            terrain = terrain, adminPlacement = adminPlacement, constructionStorage = constructionStorage,
            acceptedStorage = acceptedStorage)
    }

    /** A new site reserves its marker; an owned queued upgrade only records a proposal until fresh activation. */
    fun captureSite(cityId: UUID, owner: UUID, worldId: UUID, building: CivBuilding,
        cells: List<ArcSchematicBlock>, previous: CivBuilding?,
        terrain: CivTerraformPlan? = null, adminPlacement: Boolean = false): CompletableFuture<CivPlacementPlan> = admit(terrainPoints(terrain)) {
        requireCivs(cells.size in 1..CivsStore.MAX_PLAN_BLOCKS, "invalid-plan")
        CivsPlacementScan.Capture(this, ::includeScanColumns, cityId, owner, worldId, building, cells.toList(), previous,
            allowControlPlacement = true, terrain = terrain, adminPlacement = adminPlacement, upgradeProposal = true)
    }

    internal fun captureWallRefit(building: CivBuilding, cells: List<ArcSchematicBlock>, previous: CivBuilding,
        terrain: CivTerraformPlan, approach: CivWallRefitApproach, proposal: Boolean,
        acceptedStorage: List<CivPlanBlock>? = null): CompletableFuture<CivPlacementPlan> =
        admit(terrainPoints(terrain)) {
            val city = approach.city
            requireCivs(cells.size in 1..CivsStore.MAX_PLAN_BLOCKS, "invalid-plan")
            CivsPlacementScan.Capture(this, ::includeScanColumns, city.id, city.owner, city.worldId, building, cells.toList(), previous,
                allowControlPlacement = proposal, terrain = terrain, upgradeProposal = proposal, wallApproach = approach,
                constructionStorage = !proposal, acceptedStorage = acceptedStorage)
        }

    /** Automatic admission never treats the creator's edit permission as permission to clear buildings. */
    fun captureAutonomousSite(cityId: UUID, owner: UUID, worldId: UUID, building: CivBuilding,
        cells: List<ArcSchematicBlock>, terrain: CivTerraformPlan? = null,
        previous: CivBuilding? = null): CompletableFuture<CivPlacementPlan> = admit(terrainPoints(terrain)) {
        requireCivs(cells.size in 1..CivsStore.MAX_PLAN_BLOCKS, "invalid-plan")
        CivsPlacementScan.Capture(this, ::includeScanColumns, cityId, owner, worldId, building, cells.toList(), previous,
            allowControlPlacement = true, strictAutonomous = true, terrain = terrain, constructionStorage = true)
    }

    /** Only explicitly requested columns survey water; ordinary building searches retain their dry-only scan. */
    internal fun autonomousHeightField(city: Settlement, envelope: CivBuilding,
        previous: CivBuilding? = null, waterColumns: Set<Long> = emptySet(),
        localFootprint: Boolean = false, markWaterTop: Boolean = false): CompletableFuture<CivTerrainSurface> =
        admit(area = if (localFootprint) null else surveyArea(city)) {
        requireCivs(waterColumns.size <= CivsAutonomousTerraform.MAXIMUM_SURFACE_COLUMNS, "autonomy-search-budget")
        AutonomousHeightField(this, city, envelope, previous, waterColumns, localFootprint = localFootprint,
            markWaterTop = markWaterTop)
    }

    /** Repeat only the selected tops with the ordinary bounded probe, without loading new chunks. */
    internal fun autonomousShoreField(city: Settlement, hall: CivBuilding,
        columns: List<CivPosition>): CompletableFuture<CivTerrainSurface> {
        if (columns.size !in 1..CivsSettlementPerimeter.MAXIMUM_SHORE_COLUMNS)
            return CompletableFuture.failedFuture(CivsRejection("autonomy-search-budget"))
        val samples = columns.toList()
        val keys = samples.mapTo(hashSetOf()) { civsTerrainKey(it.x, it.z) }
        return admit(loadedOnly = true) {
            requireCivs(city.building(hall.id) == hall && hall.type == BuildingType.TOWN_HALL &&
                hall.phase == BuildingPhase.ACTIVE && city.pendingDeletion == null, "stale-building")
            requireCivs(keys.size == samples.size && samples.all { city.contains(it.x, it.z) }, "autonomy-search-budget")
            AutonomousHeightField(this, city, hall, hall, keys, requested = samples, markWaterTop = true)
        }
    }

    /** Administrative discovery retains the same explicit bounded survey footprint until its result retires. */
    internal fun prospectiveHeightField(city: Settlement, envelope: CivBuilding,
        columns: List<CivPosition>? = null): CompletableFuture<CivTerrainSurface> {
        if (columns != null && columns.size !in 1..CivsAutonomousTerraform.MAXIMUM_SURFACE_COLUMNS)
            return CompletableFuture.failedFuture(CivsRejection("autonomy-search-budget"))
        val samples = columns?.toList()
        return admit(area = if (samples == null) surveyArea(city) else null, sampledColumns = samples) {
            requireCivs(city.autonomy != null && city.buildings.singleOrNull()?.id == envelope.id &&
                envelope.type == BuildingType.TOWN_HALL && envelope.level == 1, "invalid-building")
            samples?.let { requested ->
                requireCivs(requested.size in 1..CivsAutonomousTerraform.MAXIMUM_SURFACE_COLUMNS &&
                    requested.map { it.x to it.z }.distinct().size == requested.size &&
                    requested.all { city.contains(it.x, it.z) }, "autonomy-search-budget")
            }
            AutonomousHeightField(this, city, envelope, null, emptySet(), prospective = true, requested = samples)
        }
    }

    internal fun captureTerraform(city: Settlement, draft: CivTerraformDraft, executor: Executor,
        previous: CivBuilding? = null): CompletableFuture<CivTerraformPlan> = admit(
        (draft.columns.asSequence().filter { it.platformShoulderFrom == null && it.streetEdge == null }
            .map { CivPosition(it.x, it.floorY, it.z) } +
            draft.route.asSequence()).asIterable()) {
        TerraformCapture(this, city, draft, executor, previous)
    }

    /** Manual sites receive the same journaled earthworks without requiring an existing graded road. */
    internal fun captureManualFoundation(cityId: UUID, owner: UUID, worldId: UUID, building: CivBuilding,
        cells: List<ArcSchematicBlock>, executor: Executor,
        previous: CivBuilding? = null, autonomous: Boolean = false,
        adminPlacement: Boolean = false, hallShoulders: List<CivTerraformColumn> = emptyList()): CompletableFuture<CivTerraformPlan?> {
        val capture = admit {
            requireCivs(cells.size.toLong() == civsBoxVolume(building.bounds), "invalid-plan")
            requireCivs(hallShoulders.isEmpty() || autonomous && !adminPlacement && previous?.phase == BuildingPhase.SITE &&
                building.type == BuildingType.TOWN_HALL && building.level == 1, "invalid-plan")
            ManualFoundationCapture(this, cityId, owner, worldId, building, cells.size, executor, previous,
                autonomous && !adminPlacement, adminPlacement, hallShoulders)
        }
        if (!adminPlacement) return capture
        val result = capture.exceptionally { failure ->
            // Optional earthworks must not relocate or refuse an explicitly selected administrator site.
            if (CivsDiagnostics.rejection(failure)?.reason !in
                setOf("autonomy-terrain", "autonomy-foundation", "autonomy-search-budget")) throw failure
            null
        }
        result.whenComplete { _, _ -> if (result.isCancelled) capture.cancel(false) }
        return result
    }

    internal fun autonomousRoute(city: Settlement, envelope: CivBuilding, from: CivPosition,
        executor: Executor, terrain: CivTerraformPlan? = null,
        previous: CivBuilding? = null): CompletableFuture<Unit> =
        admit(terrainPoints(terrain) + from, CivsChunkArea.of(city)) {
        AutonomousRoute(this, city, envelope, from, executor, terrain, previous, navigationSettings)
    }

    /** Unpaid check and paid replay use the same three native caps. */
    internal fun streetStep(plan: CivPlacementPlan, owner: UUID, row: CivsStreetStairs.Row,
        canAdvance: (() -> Boolean)? = null, onPlaced: (CivPlanBlock) -> Unit = {}): CompletableFuture<Unit> =
        admit(row.cells.map { it.position }) { StreetStep(plan, owner, row, canAdvance, onPlaced) }

    /** The service journals the batch and fences worker arrival before permitting each native write. */
    fun applyTerraform(plan: CivPlacementPlan, owner: UUID, batchBlocks: List<CivPlanBlock>, terrainStart: Int,
        canAdvance: () -> Boolean, onPlaced: (CivPlanBlock) -> Unit): CompletableFuture<Unit> =
        terrainBatch(plan, owner, batchBlocks, terrainStart, canAdvance, onPlaced)

    /** At boot, prove a natural change or a cleared obstacle at the paused cursor. No writes or receipts. */
    internal fun checkPausedEarthwork(plan: CivPlacementPlan, owner: UUID, batchBlocks: List<CivPlanBlock>,
        terrainStart: Int): CompletableFuture<Unit> = terrainBatch(plan, owner, batchBlocks, terrainStart, null) {}

    private fun terrainBatch(plan: CivPlacementPlan, owner: UUID, batchBlocks: List<CivPlanBlock>, terrainStart: Int,
        canAdvance: (() -> Boolean)?, onPlaced: (CivPlanBlock) -> Unit): CompletableFuture<Unit> =
        admit(terrainPoints(plan.terrain) + batchBlocks.map { it.position }) {
            requireCivs(batchBlocks.size in 1..16, "invalid-plan")
            TerraformApply(plan, owner, batchBlocks.toList(), terrainStart, canAdvance, onPlaced)
        }

    internal fun repairStorageRacks(city: Settlement, building: CivBuilding, cells: List<CivPlanBlock>): CompletableFuture<Map<String, Int>> =
        admit(cells.map { it.position }) {
        requireCivs(cells.size in 1..512 && cells.groupBy { it.position }.values.all { alternatives ->
            alternatives.size in 1..2 && alternatives.map { it.before }.distinct().size == alternatives.size &&
                alternatives.map { it.after }.distinct().size == 1
        }, "invalid-plan")
        StorageRackRepair(city.id, city.owner, city.worldId, building, cells.toList())
    }

    /** Read-only mouth capture. The inventory journal, never this scan, owns the eventual native cuts. */
    internal fun captureMineOpening(city: Settlement, building: CivBuilding,
        initialBlock: (CivPosition, String) -> Boolean): CompletableFuture<List<CivPlanBlock>> {
        val targets = CivsMineOpening.positions(building)
        return admit(targets, loadedOnly = true) {
            MineOpeningCapture(city, building, targets, initialBlock)
        }
    }

    /** The shared scan budget captures exact native before-images; only the durable journal may place them. */
    internal fun captureAuthoredVegetation(city: Settlement, building: CivBuilding,
        cells: List<CivPlanBlock>): CompletableFuture<List<CivPlanBlock>> = admit(cells.map { it.position }, loadedOnly = true) {
        requireCivs(cells.size in 1..CivAuthoredVegetationReceipt.MAX_SOURCE_CELLS &&
            cells.map { it.position }.distinct().size == cells.size && cells.all { CivAuthoredVegetationReceipt.tree(it.after) }, "invalid-plan")
        AuthoredVegetationCapture(city, building, cells.toList())
    }

    /** Capture only the explicitly selected window, under the ordinary world-scan budget. */
    internal fun capturePlatformEdge(city: Settlement, building: CivBuilding, window: CivPlatformEdgeWindow,
        source: CivPlatformEdgeSource? = null):
        CompletableFuture<Map<CivPosition, CivPlatformEdgeCell>> = admit(loadedOnly = true) {
        window.check(building)
        val points = when {
            window.roadBank -> CivsStreetBank.samples(window, requireNotNull(source).verge)
            window.curb -> CivsCurbGaps.samples(requireNotNull(source))
            window.finishStreet -> CivsStreetFinish.samples(requireNotNull(source))
            else -> window.samples(building)
        }
        PlatformEdgeCapture(city, building, points)
    }

    internal fun checkAuthoredVegetationCell(city: Settlement, building: CivBuilding, block: Block, after: Material) {
        val point = CivPosition(block.x, block.y, block.z)
        requireCivs(building.bounds.contains(point.x, point.y, point.z) && city.contains(point.x, point.z) &&
            block.world.worldBorder.isInside(block.location), "outside-city")
        requireCivs(scanCities().filter { it.worldId == city.worldId }.none { other ->
            other.id != city.id && other.contains(point.x, point.z) ||
                other.inventory?.containers?.contains(point) == true ||
                civsProtectedBuildings(other).any { protected ->
                    protected.control == point || (other.id != city.id || protected.id != building.id) &&
                        protected.bounds.contains(point.x, point.y, point.z)
                } || other.pendingControls.orEmpty().any { pending -> pending.position == point ||
                    (other.id != city.id || pending.buildingId != building.id) && pending.approach.orEmpty().any { it.position == point }
                }
        }, "building-overlap")
        requireCivs(block.getState(false) !is TileState && !block.isLiquid &&
            (block.blockData as? Waterlogged)?.isWaterlogged != true, "vegetation-obstructed")
        requireCivs(canModify(city.owner, block, after), "lands-denied")
    }

    internal fun checkMineOpeningCell(city: Settlement, building: CivBuilding, block: Block, initial: Boolean, rim: Boolean) {
        val point = CivPosition(block.x, block.y, block.z)
        requireCivs(city.contains(point.x, point.z) && block.world.worldBorder.isInside(block.location), "outside-city")
        requireCivs(scanCities().filter { it.worldId == city.worldId }.none { other ->
            other.id != city.id && other.contains(point.x, point.z) ||
                civsProtectedBuildings(other).any { protected ->
                    (other.id != city.id || protected.id != building.id) &&
                        (protected.bounds.contains(point.x, point.y, point.z) || protected.control == point)
                } || other.pendingControls.orEmpty().any { pending ->
                    (other.id != city.id || pending.buildingId != building.id) &&
                        pending.approach.orEmpty().any { it.position == point }
                }
        }, "building-overlap")
        requireCivs(block.getState(false) !is TileState && !block.isLiquid &&
            (block.blockData as? Waterlogged)?.isWaterlogged != true, "mine-opening-obstructed")
        val accepted = when {
            block.type.isAir -> true
            rim -> initial && when (block.type) {
                Material.COBBLESTONE, Material.DIRT, Material.DIRT_PATH, Material.GRASS_BLOCK -> true
                else -> false
            }
            else -> CivsMineOpening.removable(block.blockData.asString, initial)
        }
        requireCivs(accepted, "mine-opening-obstructed")
        requireCivs(canMine(block) && canModify(city.owner, block, Material.AIR), "lands-denied")
    }

    /** Inverse journal cells restore an older access route; no construction credit, drops or resources. */
    internal fun repairAutonomousAccess(city: Settlement,
        repairs: List<CivAutonomousAccessRepair>): CompletableFuture<Map<String, Int>> = admit(repairs.map { it.cell.position }) {
        requireCivs(repairs.size in 1..512 && repairs.map { it.cell.position }.distinct().size == repairs.size, "invalid-plan")
        val protected = city.building(repairs.first().protectedBuildingId) ?: throw CivsRejection("stale-building")
        AutonomousAccessRepair(city, protected, repairs.toList())
    }

    fun revalidate(plan: CivPlacementPlan, owner: UUID, terrainBatch: Boolean = false): CompletableFuture<Unit> =
        admit(terrainPoints(plan.terrain)) {
            val paidGate = !plan.terrain?.paidGateFloors.isNullOrEmpty()
            requireCivs(plan.blocks.size <= CivsStore.MAX_PLAN_BLOCKS &&
                (plan.blocks.isNotEmpty() || paidGate) && (!terrainBatch || paidGate), "invalid-plan")
            CivsPlacementScan.Revalidation(this, ::includeScanColumns, plan.copy(blocks = plan.blocks.toList()),
                owner, terrainBatch)
        }

    /** Exact owner identity, including material-specific Lands role flags. Server thread only. */
    fun canModify(owner: UUID, block: Block, placing: Material? = null): Boolean {
        check(Bukkit.isPrimaryThread()) { "Civs world access requires the server thread" }
        val provider = plugin.server.pluginManager.getPlugin("Lands") ?: return true
        if (!provider.isEnabled) return false
        return try {
            (lands ?: CivsLandsAccess(plugin).also { lands = it }).canModify(owner, block, placing)
        } catch (_: RuntimeException) {
            false
        } catch (_: LinkageError) {
            false
        }
    }

    /** The caller already owns the current paid batch; guard its exact water cell again at each native write. */
    internal fun permitsWaterFoundationMutation(plan: CivPlacementPlan, cell: CivPlanBlock, block: Block): Boolean {
        check(Bukkit.isPrimaryThread()) { "Civs world access requires the server thread" }
        val point = cell.position
        val foundation = plan.terrain?.waterFoundations.orEmpty().firstOrNull { it.contains(point) }
        val paid = plan.terrain?.paidWaterFloors.orEmpty().any { it.x == point.x && it.z == point.z && point.y <= it.y }
        if (foundation == null && !paid) return true
        val city = cities().firstOrNull { it.id == plan.cityId && it.worldId == plan.worldId && it.pendingDeletion == null } ?: return false
        val after = Material.matchMaterial(cell.after.substringBefore("[")) ?: return false
        if (closed || !civsPaidWaterFoundationBlock(cell.after) ||
            block.world.uid != plan.worldId || point != CivPosition(block.x, block.y, block.z) ||
            !block.world.isChunkLoaded(block.x shr 4, block.z shr 4)) return false
        val current = block.blockData.asString
        if (paid) return cell.before == cell.after && current == cell.after && canModify(city.owner, block, after)
        requireNotNull(foundation)
        if (!civsGeneratedWaterInfrastructure(plan.building) ||
            foundation.bottomY !in block.world.minHeight until block.world.maxHeight) return false
        val state = block.state
        if (current != cell.before && current != cell.after || state is TileState ||
            (state as? InventoryHolder)?.inventory?.any { it != null && !it.type.isAir } == true ||
            !canModify(city.owner, block, after)) return false
        val bed = block.world.getBlockAt(foundation.x, foundation.bottomY, foundation.z)
        return naturalTerraform(bed) && fullTerraformSupport(bed) && canModify(city.owner, bed)
    }

    /** Mine expansion never enters a Lands claim, including an owner's or trusted member's area. */
    internal fun canMine(block: Block): Boolean {
        check(Bukkit.isPrimaryThread()) { "Civs world access requires the server thread" }
        val provider = plugin.server.pluginManager.getPlugin("Lands") ?: return true
        if (!provider.isEnabled) return false
        return try {
            (lands ?: CivsLandsAccess(plugin).also { lands = it }).unclaimed(block)
        } catch (_: RuntimeException) { false } catch (_: LinkageError) { false }
    }

    internal fun roadUpkeepPending(city: Settlement, work: CivWorldWork): Boolean = roadWorld.roadUpkeepPending(city, work)
    internal fun captureRoadUpkeep(city: Settlement, worker: CivWorker, upkeep: CivRoadUpkeep,
        registerSurface: ((UUID, CivPosition) -> Unit)? = null): CivWorldWork? =
        roadWorld.captureRoadUpkeep(city, worker, upkeep, registerSurface)
    internal fun captureRoadUpkeepAvoiding(city: Settlement, worker: CivWorker, upkeep: CivRoadUpkeep,
        registerSurface: ((UUID, CivPosition) -> Unit)?, rejectedStandings: Set<CivPosition>): CivWorldWork? =
        roadWorld.captureRoadUpkeep(city, worker, upkeep, registerSurface, rejectedStandings)
    internal fun captureWaitingRoadRepair(city: Settlement, worker: CivWorker, upkeep: CivRoadUpkeep,
        registerSurface: ((UUID, CivPosition) -> Unit)?, rejected: Set<CivPosition>, site: CivConstructionSite,
        healthy: () -> Unit): CivWorldWork? =
        roadWorld.captureRoadUpkeep(city, worker, upkeep, registerSurface, rejected, site, healthy)
    internal fun validateRoadUpkeep(city: Settlement, work: CivWorldWork) = roadWorld.validateRoadUpkeep(city, work)

    /** Called only for Core's accepted writes; no synthetic barrel impacts or block mutations. */
    internal fun constructionFeedback(worldId: UUID, cell: ArcSchematicBlock) {
        check(Bukkit.isPrimaryThread()) { "Civs construction feedback requires the server thread" }
        if (cell.isAir || cell.isBarrier) return
        val target = plugin.server.getWorld(worldId) ?: return
        val p = cell.position
        if (p.y !in target.minHeight until target.maxHeight || !target.isChunkLoaded(p.x shr 4, p.z shr 4)) return
        val data = target.getBlockAt(p.x, p.y, p.z).blockData
        if (data.asString != cell.blockData || data.material.isAir) return
        val at = Location(target, p.x + 0.5, p.y + 0.5, p.z + 0.5)
        val sound = data.soundGroup
        target.playSound(at, sound.placeSound, SoundCategory.BLOCKS, (sound.volume * 0.4f).coerceAtMost(0.6f), sound.pitch)
        target.spawnParticle(Particle.BLOCK, at, 4, 0.20, 0.18, 0.20, 0.02, data)
    }

    /** One cheap hint per accepted Core write, including air and paired construction cells. */
    internal fun constructionChunkChanged(worldId: UUID, cell: ArcSchematicBlock) {
        check(Bukkit.isPrimaryThread()) { "Civs construction observation requires the server thread" }
        sceneChunkChanged(worldId, cell.position.x shr 4, cell.position.z shr 4)
        terrainChanged(worldId, listOf(CivPosition(cell.position.x, cell.position.y, cell.position.z)))
    }

    /** Native success precedes the optional passive hint; no observer can authorize a write. */
    private fun writeObservedBlock(block: Block, after: BlockData) {
        block.setBlockData(after, false)
        sceneChunkChanged(block.world.uid, block.x shr 4, block.z shr 4)
        terrainChanged(block.world.uid, listOf(CivPosition(block.x, block.y, block.z)))
    }

    internal fun terrainChanged(worldId: UUID, positions: Collection<CivPosition>) = onTerrainChanged(worldId, positions)

    private fun sceneChunkChanged(worldId: UUID, chunkX: Int, chunkZ: Int) {
        plugin.server.servicesManager.load(ArcSceneObservationService::class.java)?.chunkChanged(worldId, chunkX, chunkZ)
    }

    override fun close() {
        val cancelled = synchronized(monitor) {
            if (closed) return
            closed = true
            pending.toList().also { pending.clear() }
        }
        timer?.cancel()
        scanTask?.cancel(false)
        cancelled.forEach { it.future.cancel(false) }
    }

    internal fun scanWorld(worldId: UUID): World? = plugin.server.getWorld(worldId)
    internal fun scanCities(): Collection<Settlement> = cities()
    internal fun retireScan(scan: CivsWorldScan<*>) { synchronized(monitor) { pending.remove(scan) } }

    private fun terrainPoints(terrain: CivTerraformPlan?): List<CivPosition> =
        terrain?.let { listOf(it.bounds.min, it.bounds.max) + it.route }.orEmpty()

    private fun surveyArea(city: Settlement): CivsChunkArea = CivsChunkArea.of(city.copy(radius = city.radius.coerceIn(0, 127)))

    private fun <T> admit(extra: Iterable<CivPosition> = emptyList(), area: CivsChunkArea? = null,
        sampledColumns: List<CivPosition>? = null, loadedOnly: Boolean = false,
        create: () -> CivsWorldScan<T>): CompletableFuture<T> = synchronized(monitor) {
        if (closed || timer == null) return@synchronized CompletableFuture.failedFuture(CivsRejection("world-closed"))
        pending.removeIf { it.future.isDone }
        if (pending.size >= MAX_SCANS) return@synchronized CompletableFuture.failedFuture(CivsRejection("world-busy"))
        try {
            create().also { scan ->
                // Coarse founding reads only the columns its loader already retained.
                scanFootprints[scan] = if (loadedOnly) emptySet() else sampledColumns?.mapTo(linkedSetOf()) {
                    PaperChunkKey(scan.worldId, it.x shr 4, it.z shr 4)
                } ?: run {
                    val building = scan.building
                    var footprint = requireNotNull(CivsChunkArea.around(scan.worldId,
                        listOfNotNull(building.bounds.min, building.bounds.max, building.entrance, building.control)))
                    CivsChunkArea.around(scan.worldId, extra)?.let { footprint = footprint.union(it) }
                    area?.let { footprint = footprint.union(it) }
                    footprint.keys()
                }
                pending += scan
                // Keep native ownership during detached planning and the final context check.
                // Cancellation may arrive off-thread; close only marks demand for the loader's next pulse.
                scan.future.whenComplete { _, _ -> synchronized(monitor) {
                    scanDemands.remove(scan)?.close()
                    scanFootprints.remove(scan)
                    pending.remove(scan)
                } }
            }.future
        } catch (failure: RuntimeException) {
            CompletableFuture.failedFuture(failure)
        }
    }

    /** A validated gate replacement can extend its footprint only before the loader receives the demand. */
    private fun includeScanColumns(scan: CivsWorldScan<*>, columns: List<CivPosition>) {
        synchronized(monitor) {
            requireCivs(scanDemands[scan] == null, "stale-building")
            val extra = requireNotNull(CivsChunkArea.around(scan.worldId, columns)).keys()
            scanFootprints[scan] = scanFootprints.getValue(scan) + extra
        }
    }

    private fun chunksReady(scan: CivsWorldScan<*>): Boolean {
        val request = scanChunks ?: return true
        val demand = synchronized(monitor) {
            if (scan.future.isDone) return false
            val footprint = scanFootprints.getValue(scan)
            if (footprint.isEmpty()) return true
            scanDemands.getOrPut(scan) { request(scan.owner, scan.worldId, footprint) }
        }
        return demand.ready()
    }

    private fun tick() {
        check(Bukkit.isPrimaryThread()) { "Civs world scans require the server thread" }
        if (synchronized(monitor) { closed || pending.isEmpty() }) return
        val queue = nativeWork
        if (queue == null) {
            val turn = ScanTurn()
            while (!turn.step()) continue
            return
        }
        if (scanTask?.isDone == false || scanTick == Bukkit.getCurrentTick()) return
        var turn: ScanTurn? = null
        scanTask = queue.submit({ !closed }) {
            // A different producer can pump the queue before our timer. Never carry chunk
            // readiness or a partially spent allowance over a server tick boundary.
            val tick = Bukkit.getCurrentTick()
            if (scanTick != tick) {
                scanTick = tick
                turn = ScanTurn()
            }
            checkNotNull(turn).step()
        }
        scanTask?.whenComplete { _, failure ->
            if (failure != null && !closed && failure !is java.util.concurrent.CancellationException)
                plugin.logger.log(java.util.logging.Level.SEVERE, "Civs world scan failed", failure)
        }
        queue.drainAvailable { Bukkit.getCurrentTick().toLong() }
    }

    private inner class ScanTurn {
        init { tickSequence++ }
        private val started = nanoTime()
        private val loaded = synchronized(monitor) { pending.toList() }.filter { scan ->
            var ready = false
            scan.guarded { scan.validateContext(); ready = chunksReady(scan) }
            ready && !scan.future.isDone
        }
        private var remaining = CELLS_PER_TICK

        fun step(): Boolean {
            if (remaining < CELLS_PER_TICK && nanoTime() - started >= NANOS_PER_TICK) return true
            repeat(loaded.size) {
                val scan = loaded[nextScan.mod(loaded.size)]
                nextScan = (nextScan + 1).mod(loaded.size)
                if (!scan.future.isDone && scan.ready()) {
                    scan.guarded { scan.step() }
                    return --remaining == 0
                }
            }
            return true
        }
    }

    private inner class PlatformEdgeCapture(private val snapshot: Settlement, building: CivBuilding,
        private val positions: List<CivPosition>) :
        CivsWorldScan<Map<CivPosition, CivPlatformEdgeCell>>(this@CivsWorld, snapshot.id, snapshot.owner, snapshot.worldId, building) {
        private val samples = linkedMapOf<CivPosition, CivPlatformEdgeCell>()

        override fun validateIdentity(city: Settlement?) {
            requireCivs(city == snapshot && city.building(building.id) == building, "stale-city")
        }

        override fun step() {
            if (index == positions.size) return finish(samples)
            val point = positions[index++]
            val block = read(point)
            val type = block.type
            val data = block.blockData
            samples[point] = CivPlatformEdgeCell(data.asString,
                !type.hasGravity() && fullTerraformSupport(block),
                type.isAir || type in CivsTerrainPolicy.AUTONOMOUS_PLANTS && CivsTerrainPolicy.passableTerraform(block),
                !block.isLiquid && (data as? Waterlogged)?.isWaterlogged != true)
        }
    }

    private inner class AuthoredVegetationCapture(private val snapshot: Settlement, building: CivBuilding,
        private val expected: List<CivPlanBlock>) :
        CivsWorldScan<List<CivPlanBlock>>(this@CivsWorld, snapshot.id, snapshot.owner, snapshot.worldId, building) {
        private val cells = mutableListOf<CivPlanBlock>()
        override fun validateIdentity(city: Settlement?) {
            requireCivs(city != null && city == snapshot && city.pendingDeletion == null && city.building(building.id) == building &&
                city.construction?.buildingId != building.id && building.id !in city.constructionQueue.orEmpty(), "stale-building")
        }
        override fun step() {
            if (index == expected.size) return finish(cells.toList())
            val cell = expected[index++]
            val block = read(cell.position)
            if (block.type.isAir) checkAuthoredVegetationCell(snapshot, building, block, parse(cell.after).material)
            cells += cell.copy(before = block.blockData.asString)
        }
    }

    private inner class MineOpeningCapture(private val snapshot: Settlement, building: CivBuilding,
        private val positions: List<CivPosition>,
        private val initialBlock: (CivPosition, String) -> Boolean) :
        CivsWorldScan<List<CivPlanBlock>>(this@CivsWorld, snapshot.id, snapshot.owner, snapshot.worldId, building) {
        private val cells = mutableListOf<CivPlanBlock>()

        override fun validateIdentity(city: Settlement?) {
            requireCivs(city != null && city == snapshot && city.pendingDeletion == null && city.building(building.id) == building &&
                city.construction?.buildingId != building.id && building.id !in city.constructionQueue.orEmpty(), "stale-building")
        }

        override fun step() {
            if (index == positions.size) return finish(cells.toList())
            val point = positions[index++]
            val block = read(point)
            val before = block.blockData.asString
            val rim = CivsMineOpening.wellRim(building, point)
            val initial = CivsMineOpening.proven(block.type, before, rim) { initialBlock(point, it) }
            checkMineOpeningCell(snapshot, building, block, initial, rim)
            if (!rim && !block.type.isAir) cells += CivPlanBlock(point, before, "minecraft:air")
        }
    }

    private inner class StorageRackRepair(cityId: UUID, owner: UUID, worldId: UUID, building: CivBuilding,
        cells: List<CivPlanBlock>) : CivsWorldScan<Map<String, Int>>(this@CivsWorld, cityId, owner, worldId, building) {
        private val alternatives = cells.groupBy { it.position }
        private val positions = alternatives.keys.toList()
        private val counts = linkedMapOf("changed" to 0, "unchanged" to 0, "conflicts" to 0, "occupied" to 0, "denied" to 0)
        init {
            cells.forEach { cell ->
                val before = parse(cell.before)
                val after = parse(cell.after)
                val shelf = before.material in setOf(Material.BOOKSHELF, Material.CHISELED_BOOKSHELF)
                val oldChest = building.type == BuildingType.WAREHOUSE && before is ChestData &&
                    before.material == Material.CHEST && before.type == ChestData.Type.SINGLE && !before.isWaterlogged &&
                    after is ChestData && after.material == Material.CHEST && !after.isWaterlogged
                requireCivs((shelf || oldChest) && after.material in setOf(Material.CHEST, Material.BARREL, Material.AIR), "invalid-plan")
                if (after is ChestData && after.type != ChestData.Type.SINGLE) {
                    val neighbor = partner(cell.position, after)
                    val other = alternatives[neighbor]?.firstOrNull()?.after?.let(::parse) as? ChestData
                    requireCivs(other != null && other.material == after.material && other.facing == after.facing &&
                        other.type != after.type && other.type != ChestData.Type.SINGLE &&
                        partner(neighbor, other) == cell.position, "invalid-plan")
                }
            }
        }
        override fun validateIdentity(city: Settlement?) {
            requireCivs(city?.pendingDeletion == null && city?.building(building.id) == building &&
                building.phase == BuildingPhase.ACTIVE &&
                city.constructionOrder(building.id) == null, "stale-building")
        }
        override fun step() {
            if (index == positions.size) return finish(counts.toMap())
            val position = positions[index++]
            if (position in seen) return
            val after = parse(alternatives.getValue(position).first().after)
            val group = if (after is ChestData && after.type != ChestData.Type.SINGLE)
                listOf(position, partner(position, after)) else listOf(position)
            group.forEach(::checkCell)
            val blocks = group.map(::read)
            val targets = group.map { parse(alternatives.getValue(it).first().after) }
            fun count(key: String, amount: Int = group.size) { counts[key] = counts.getValue(key) + amount }
            if (blocks.indices.all { blocks[it].blockData.asString == targets[it].asString }) { count("unchanged"); return }
            if (blocks.indices.any { i -> blocks[i].blockData.asString != targets[i].asString &&
                alternatives.getValue(group[i]).none { parse(it.before).asString == blocks[i].blockData.asString } }) {
                count("conflicts"); return
            }
            if (blocks.any { block ->
                val state = block.state
                val inventory = if (state is org.bukkit.block.Chest) state.blockInventory else (state as? InventoryHolder)?.inventory
                inventory?.any { it != null && !it.type.isAir } == true ||
                    (state as? InventoryHolder)?.inventory?.viewers?.isNotEmpty() == true ||
                    (state as? TileState)?.persistentDataContainer?.keys?.isNotEmpty() == true
            }) { count("occupied"); return }
            if (blocks.indices.any { i -> !canModify(owner, blocks[i], targets[i].material) ||
                targets[i] is ChestData && (hasForeignChestLink(group[i], group) ||
                    (targets[i] as ChestData).type != ChestData.Type.SINGLE &&
                        !read(group[i].copy(y = group[i].y + 1)).type.isAir) }) { count("denied"); return }
            // Both halves pass their native guards in the same step before either empty block changes.
            blocks.indices.forEach { i ->
                if (blocks[i].blockData.asString == targets[i].asString) count("unchanged", 1)
                else { writeObservedBlock(blocks[i], targets[i]); count("changed", 1) }
            }
        }

        private fun partner(position: CivPosition, data: ChestData): CivPosition {
            val sign = if (data.type == ChestData.Type.LEFT) 1 else -1
            return CivPosition(position.x - data.facing.modZ * sign, position.y, position.z + data.facing.modX * sign)
        }

        private fun hasForeignChestLink(position: CivPosition, group: List<CivPosition>): Boolean {
            for (face in listOf(BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST)) {
                val neighbor = CivPosition(position.x + face.modX, position.y, position.z + face.modZ)
                if (neighbor in group) continue
                val data = read(neighbor).blockData as? ChestData ?: continue
                if (data.type != ChestData.Type.SINGLE && partner(neighbor, data) == position) return true
            }
            return false
        }
    }

    private inner class AutonomousAccessRepair(citySnapshot: Settlement, protected: CivBuilding,
        private val repairs: List<CivAutonomousAccessRepair>) :
        CivsWorldScan<Map<String, Int>>(this@CivsWorld, citySnapshot.id, citySnapshot.owner, citySnapshot.worldId, protected) {
        private val counts = linkedMapOf("changed" to 0, "unchanged" to 0, "conflicts" to 0, "denied" to 0)
        private val involved = repairs.flatMap { listOf(it.protectedBuildingId, it.offendingBuildingId) }.distinct()
            .associateWith { id -> citySnapshot.building(id) ?: throw CivsRejection("stale-building") }

        init {
            requireCivs(citySnapshot.autonomy != null && citySnapshot.pendingDeletion == null &&
                involved.values.all { it.phase == BuildingPhase.ACTIVE }, "stale-building")
            requireCivs(repairs.all { repair ->
                repair.protectedBuildingId != repair.offendingBuildingId &&
                    repair.cell.position.x == repair.standing.x && repair.cell.position.z == repair.standing.z &&
                    repair.cell.position.y.toLong() in repair.standing.y.toLong() - 1..repair.standing.y.toLong() + 1
            }, "invalid-plan")
        }

        override fun validateIdentity(city: Settlement?) {
            requireCivs(city != null && city.autonomy?.paused == false && city.pendingDeletion == null &&
                involved.all { (id, snapshot) -> city.building(id) == snapshot } &&
                involved.keys.none { city.constructionOrder(it) != null }, "stale-building")
        }

        override fun ready(): Boolean = accessRepairChangedTick != tickSequence

        override fun step() {
            if (index == repairs.size) return finish(counts.toMap())
            val repair = repairs[index++]
            val cell = repair.cell
            val before = parse(cell.before)
            val after = parse(cell.after)
            fun count(key: String) { counts[key] = (counts[key] ?: 0) + 1 }
            val support = cell.position.y.toLong() == repair.standing.y.toLong() - 1
            if (accessRepairBlocked(cityId, worldId, cell.position)) { count("deferred"); return }
            if (before.asString != cell.before || after.asString != cell.after ||
                !terraformMaterial(before.material) ||
                (if (support) after.material !in TREE_GROUND else !after.material.isAir) ||
                (after as? Waterlogged)?.isWaterlogged == true) { count("denied"); return }
            val block = try {
                checkTerrainOwnership(cell.position, repair)
                read(cell.position)
            } catch (failure: CivsRejection) {
                count(if (failure.reason == "chunks-unloaded") "deferred" else "denied")
                return
            }
            val current = block.blockData.asString
            if (current == cell.after) { count("unchanged"); return }
            if (current != cell.before) { count("conflicts"); return }
            val state = if (block.type.isAir) null else block.state
            if (state is TileState || state is InventoryHolder || block.isLiquid ||
                (block.blockData as? Waterlogged)?.isWaterlogged == true || !naturalTerraform(block) ||
                !canModify(owner, block, after.material)) { count("denied"); return }
            validateContext()
            // Exact inverse only: no breakNaturally, item transfer, physics or builder receipt.
            writeObservedBlock(block, after)
            accessRepairChangedTick = tickSequence
            count("changed")
            if (index == repairs.size) finish(counts.toMap())
        }
    }

    private inner class StreetStep(private val plan: CivPlacementPlan, owner: UUID,
        private val row: CivsStreetStairs.Row, private val canAdvance: (() -> Boolean)?,
        private val onPlaced: (CivPlanBlock) -> Unit) :
        CivsWorldScan<Unit>(this@CivsWorld, plan.cityId, owner, plan.worldId, plan.building) {
        private var blockedTick = Long.MIN_VALUE

        override fun validateIdentity(city: Settlement?) {
            val order = city?.construction ?: throw CivsRejection("stale-construction")
            val payment = order.payment ?: throw CivsRejection("invalid-construction")
            requireCivs(city.autonomy != null && city.pendingDeletion == null && order.id == plan.id &&
                order.plannedBuilding == building && order.workDone == row.batch && order.batches?.stairStyle == city.style &&
                row.matches(plan, city.style), "stale-construction")
            if (canAdvance == null) requireCivs(payment.reservedBatch == null &&
                (order.phase == ConstructionPhase.READY_TO_PLACE || order.phase == ConstructionPhase.WAITING_MATERIALS ||
                    CivsStreetStairs.checkPausedVerge(city, order)), "stale-construction")
            else requireCivs(payment.reservedBatch == order.workDone && order.phase == ConstructionPhase.PLACING,
                "stale-construction")
        }

        override fun ready(): Boolean = blockedTick != tickSequence

        override fun step() {
            if (canAdvance != null && !canAdvance.invoke()) {
                blockedTick = tickSequence
                return
            }
            validateContext()
            checkPreservedControl()
            val after = parse(row.cells[1].after)
            var supported = 0
            var snowfall: MutableList<Block>? = null
            val beds = row.cells.mapIndexed { lane, cell ->
                val p = cell.position
                checkTerrainOwnership(p)
                val bed = read(p)
                val data = bed.blockData.asString
                if (data != cell.before && !(canAdvance != null && data == cell.after)) rejectAt("world-changed", bed)
                if (!ownerCanModify(bed, after.material)) rejectAt("lands-denied", bed)
                val bearing = read(p.copy(y = p.y - 1))
                if (!bearing.type.hasGravity() && fullTerraformSupport(bearing) &&
                    (civsFixedTerrainFloor(bearing.type) || naturalTerraform(bearing))) supported++
                else {
                    // A legacy signed deck may cross a short dry void. Keep its
                    // exact three top cells and require anchorage at both edges.
                    // Never write a fourth cell or invent a support in the cave.
                    if (!bearing.type.isAir) rejectAt("autonomy-foundation", bed)
                    if (lane != 1) {
                        val middle = row.cells[1].position
                        val bank = read(p.copy(x = p.x + (p.x - middle.x), z = p.z + (p.z - middle.z)))
                        if (!naturalTerraform(bank) || bank.type.hasGravity() ||
                            !fullTerraformSupport(bank)) rejectAt("autonomy-foundation", bed)
                    }
                }
                for (dy in 1..2) {
                    val position = p.copy(y = p.y + dy)
                    val cover = read(position)
                    if (cover.type.isAir) continue
                    // A single weather layer can arrive after the approach was paid.
                    // A saved stair, stacked snow, a carpet and the verge are never cleared.
                    if (dy != 1 || data != cell.before || cover.type != Material.SNOW ||
                        cover.blockData.asString != "minecraft:snow[layers=1]") rejectAt("world-changed", cover)
                    checkTerrainOwnership(position)
                    if (!ownerCanModify(cover)) rejectAt("lands-denied", cover)
                    if (canAdvance != null) (snowfall ?: ArrayList<Block>(3).also { snowfall = it }).add(cover)
                }
                for (face in HORIZONTAL_FACES) {
                    val side = read(p.copy(x = p.x + face.modX, z = p.z + face.modZ))
                    if (!civsRoadSideSafe(side)) rejectAt("protected-terrain", side)
                }
                bed
            }
            if (supported == 0) rejectAt("autonomy-foundation", beds[1])
            if (canAdvance != null) {
                // All three cells must be safe before any change. Never leave a notch for a missing stair.
                val changed = ArrayList<CivPlanBlock>(3)
                snowfall?.let { blocks ->
                    val air = parse("minecraft:air")
                    for (block in blocks) writeObservedBlock(block, air)
                }
                val pending = if (row.cells[1].before == CivsStreetStairs.BED) Material.COARSE_DIRT else Material.DIRT_PATH
                for ((i, bed) in beds.withIndex()) if (bed.type == pending) {
                    writeObservedBlock(bed, after)
                    changed += row.cells[i]
                }
                // A recovered tread is already present. Do not invalidate paths
                // or play the builder animation again for an unchanged block.
                changed.forEach(onPlaced)
            }
            finish(Unit)
        }
    }

    private inner class TerraformApply(private val plan: CivPlacementPlan, owner: UUID,
        private val cells: List<CivPlanBlock>, private val terrainStart: Int, private val canAdvance: (() -> Boolean)?,
        private val onPlaced: (CivPlanBlock) -> Unit) : CivsWorldScan<Unit>(this@CivsWorld, plan.cityId, owner, plan.worldId, plan.building) {
        private val terraform = plan.terrain ?: throw CivsRejection("invalid-plan")
        private val paidGateFloors = terraform.paidGateFloors.orEmpty()
        private var paidGateCursor = 0
        private var membershipIndex = 0
        private var matched = 0
        private var admitted = false
        private var blockedTick = Long.MIN_VALUE
        private var regrownPrefix = false
        private var paidReplay = false
        private var retryCut = false
        private val protectedFloors: Set<CivPosition>
        private var bank: CivsBankClearance? = null
        private var turfProven = false
        private var clearedSnowAt = -1
        private var changed = 0
        private var unchanged = 0

        init {
            requireCivs(terraform.blocks.size in 1..CivsStore.MAX_PLAN_BLOCKS &&
                plan.blocks.size.toLong() + terraform.blocks.size <= CivsStore.MAX_PLAN_BLOCKS &&
                terrainStart >= 0 && terrainStart.toLong() + cells.size <= terraform.blocks.size, "invalid-plan")
            protectedFloors = civsValidatePaidGateFloors(plan)
            requireCivs(cells.none { it.position in protectedFloors }, "invalid-plan")
            requireTerrainRoute(terraform.route, building, allowManualFoundation = true)
        }
        override fun validateIdentity(city: Settlement?) {
            val construction = city?.construction
            requireCivs(city != null && city.pendingDeletion == null && (if (terraform.route.isEmpty())
                construction?.automaticPreparationBatches?.let { construction.workDone in 0 until it } == true
                else city.autonomy != null) &&
                construction?.let { it.id == plan.id && it.buildingId == building.id &&
                    it.plannedBuilding == building && (if (canAdvance != null) it.phase == ConstructionPhase.PLACING
                    else it.earthworkPause &&
                        city.autonomy?.paused == false && !plan.adminPlacement && !building.type.isInfrastructure &&
                        building.type != BuildingType.DECORATION && building.type != BuildingType.PLAN_BOARD)
                } == true, "stale-construction")
            // In a paused probe the exact batch may never have been reserved. Older saves were prepaid.
            paidReplay = construction != null && construction.payment?.let { it.reservedBatch == construction.workDone } != false
        }
        override fun ready(): Boolean = blockedTick != tickSequence
        override fun step() {
            // The durable cursor selects the exact next slice; admission never rescans its completed prefix.
            if (!admitted) {
                val expected = terraform.blocks[terrainStart + membershipIndex++]
                requireCivs(expected == cells[matched++], "invalid-plan")
                admitted = matched == cells.size
                return
            }
            if (index == cells.size) return completeBatch()
            if (bank?.advance() == false) return
            val checkingGate = paidGateCursor < paidGateFloors.size * 3
            // Check builder presence before the proof and again before the write, not on each proof cell.
            if (canAdvance != null && (!checkingGate || paidGateCursor == 0) && !canAdvance()) {
                if (index == 0) paidGateCursor = 0
                blockedTick = tickSequence
                return
            }
            if (checkingGate) {
                checkPaidGateCell(paidGateFloors, paidGateCursor++)
                return
            }
            validateContext()
            checkPreservedControl()
            val cell = cells[index]
            if (retryCut) checkTerrainTarget(cell, terraform) else checkTerraformCell(cell, terraform)
            retryCut = false
            val block = read(cell.position)
            val after = parse(cell.after)
            if (cell.position == building.control && retargetSource != null) {
                if (block.blockData.asString !in setOf(cell.before, cell.after)) rejectAt("world-changed", block)
                if (!naturalTerraform(block)) rejectAt("autonomy-terrain", block)
            }
            checkTerraformBlock(block, after, acceptedPlan = true, route = terraform.route)
            var turfChanged = false
            val applied = if (cell.position in terraform.platformEdgeCells.orEmpty()) {
                val current = block.blockData.asString
                val done = edgeAlreadyApplied(block, current, cell, paid = paidReplay) &&
                    !exposedSnowyTurf(cell, current)
                turfChanged = current != cell.before && current != cell.after
                if (!done) {
                    // This proof is valid only for this native step. Clearing snow yields a tick.
                    turfProven = false
                    if (index == clearedSnowAt && !paidTurfCut(block)) rejectAt("world-changed", block)
                    edgeObstacle(block, after.material, inspectCutTop = true, route = terraform.route)?.let { obstacle ->
                        if (bank == null && (obstacle.material == Material.DIRT_PATH ||
                            obstacle.face == BlockFace.UP && obstacle.material == Material.SNOW) &&
                            paidTurfCut(block)) {
                            bank = CivsBankClearance(plan, cells, protectedFloors)
                            retryCut = true
                            return
                        }
                        if (after.material.isAir && obstacle.face == BlockFace.UP && renewCutClearance(block, cell, after)) return
                        rejectEdge(block, obstacle)
                    }
                    if ((block.type.isAir || !after.material.isAir && CivsAutonomousTerraform.hallCover(current)) &&
                        !platformEdgeSupport(block, cell, terraform, placing = true)) rejectAt("platform-edge-support", block)
                }
                done
            } else sameConstructionState(block.blockData, after)
            if (canAdvance == null) {
                // Earlier writes may have landed just before the pause. Stop at the first unplaced cell:
                // later cuts can depend on its removal. Normal placement rechecks every cell in order.
                if (applied) {
                    regrownPrefix = regrownPrefix || turfChanged
                    if (++index < cells.size) return
                }
                val current = block.blockData.asString
                if (currentCity()?.construction?.failure == "platform-edge-obstructed") {
                    // A vanished neighbour leaves the original source intact. Prove a pending signed edge,
                    // never a completed prefix, a gate, or the next unrelated operation.
                    requireCivs(!applied && cell.position in terraform.platformEdgeCells.orEmpty() &&
                        (current == cell.before || turfChanged && !exactTerrainSource(cell, terraform.route)), "world-changed")
                } else requireCivs(turfChanged || regrownPrefix && (applied || current == cell.before) ||
                    gateSource(cell, current, terraform.route), "world-changed")
                return finish(Unit)
            }
            if (!applied) {
                if (exactTerrainSource(cell, terraform.route)) {
                    val current = block.blockData.asString
                    if (current != cell.before && !gateSource(cell, current, terraform.route)) rejectAt("world-changed", block)
                }
                // No breakNaturally, inventory transfer or physics: earthwork never drops items.
                writeObservedBlock(block, after)
                changed++
                blockedTick = tickSequence
            } else unchanged++
            index++
            onPlaced(cell)
            if (index == cells.size) completeBatch()
        }
        /** Native writes leave physics off. Finish the planned grass state after
         * clearing the signed cell above it, including on the next paid slice. */
        private fun exposedSnowyTurf(cell: CivPlanBlock, current: String): Boolean {
            if (current != "minecraft:grass_block[snowy=true]" || cell.after != CivsEntrancePath.GRASS ||
                !paidReplay || plan.adminPlacement || terraform.route.isEmpty()) return false
            val prior = terraform.blocks.getOrNull(terrainStart + index - 1) ?: return false
            return prior.after == "minecraft:air" && prior.position == cell.position.copy(y = cell.position.y + 1) &&
                prior.position in terraform.platformEdgeCells.orEmpty() && read(prior.position).type == Material.AIR
        }

        /** The last cut and turf may straddle a batch boundary. */
        private fun nextTurf(): CivPlanBlock? {
            val next = terraform.blocks.getOrNull(terrainStart + index + 1) ?: return null
            val p = cells[index].position
            val q = next.position
            if (next.after != CivsEntrancePath.GRASS || q.x != p.x || q.z != p.z || q.y != p.y - 1 ||
                q !in terraform.platformEdgeCells.orEmpty() || q in protectedFloors ||
                parse(next.before).material !in CivsTerrainPolicy.PLATFORM_EDGE_GROUND) return null
            return next
        }

        /** After a restart a cleared snow layer leaves no trace. Reuse the ordinary
         * downward read to guard the following turf even if the path has also gone. */
        override fun checkCutBase(below: Block) {
            if (!paidReplay || turfProven) return
            val next = nextTurf() ?: return
            if (below.y != next.position.y) return
            if (below.type !in CivsTerrainPolicy.PLATFORM_EDGE_GROUND) rejectAt("world-changed", below)
            edgeAlreadyApplied(below, below.blockData.asString, next)
        }

        /** A new exception requires the exact reserved cut and a sound turf bed. */
        private fun paidTurfCut(block: Block): Boolean {
            val cut = cells[index]
            val p = cut.position
            if (block.x != p.x || block.y != p.y || block.z != p.z) return false
            if (turfProven) return true
            if (cut.after != "minecraft:air" || !paidReplay || plan.adminPlacement || terraform.route.isEmpty() ||
                building.type.isInfrastructure || building.type == BuildingType.DECORATION ||
                building.type == BuildingType.PLAN_BOARD ||
                CivsAutonomousGeometry.horizontalContains(building.bounds, p) ||
                cut.before != "minecraft:dirt" && parse(cut.before).material != Material.GRASS_BLOCK ||
                block.type != Material.DIRT && block.type != Material.GRASS_BLOCK &&
                    block.blockData.asString != CivsPlatformEdge.THIN_SNOW) return false
            val order = currentCity()?.construction ?: return false
            if (order.payment?.reservedBatch != order.workDone || exactTerrainSource(cut, terraform.route) ||
                !CivPerimeterCapture(plan.id, plan.capturedSha256 ?: return false).valid()) return false
            val next = nextTurf() ?: return false
            if (civsTerrainKey(p.x, p.z) in roadFloors(terraform.route)) return false
            checkTerrainTarget(next, terraform)
            val below = read(next.position)
            if (below.type !in CivsTerrainPolicy.PLATFORM_EDGE_GROUND || !fullTerraformSupport(below)) return false
            checkTerraformBlock(below, parse(next.after), acceptedPlan = true, route = terraform.route)
            val state = below.blockData.asString
            if (!edgeAlreadyApplied(below, state, next) || state == "minecraft:grass_block[snowy=true]")
                edgeObstacle(below, Material.GRASS_BLOCK, inspectCutTop = true, route = terraform.route)
                    ?.let { rejectEdge(below, it) }
            turfProven = true
            return true
        }

        override fun independentPath(cut: Block, side: CivPosition): Boolean {
            val proof = bank ?: return false
            val key = civsTerrainKey(side.x, side.z)
            if (!proof.freeColumn(key) || key in roadFloors(terraform.route) ||
                !paidTurfCut(cut)) return false
            val above = side.copy(y = side.y + 1)
            val below = side.copy(y = side.y - 1)
            if (read(above).type != Material.AIR) return false
            val support = read(below)
            return support.type in CivsTerrainPolicy.PLATFORM_EDGE_GROUND && fullTerraformSupport(support)
        }

        /** Repeat a signed clearance or displace one thin layer above a paid turf
         * cut. Prove both positions and spend a tick without advancing the order. */
        private fun renewCutClearance(block: Block, cut: CivPlanBlock, air: BlockData): Boolean {
            val p = cut.position.copy(y = cut.position.y + 1)
            if (p == building.control) return false
            val previous = terraform.blocks.getOrNull(terrainStart + index - 1)?.takeIf {
                it.after == "minecraft:air" && it.position == p && p in terraform.platformEdgeCells.orEmpty()
            }
            val top = read(p)
            if (!CivsAutonomousTerraform.hallCover(top.blockData.asString)) return false
            if (previous == null && (bank?.freeTop(p) != true || !terraform.bounds.contains(p.x, p.y, p.z) ||
                block.type != Material.DIRT && block.type != Material.GRASS_BLOCK || index == clearedSnowAt ||
                top.blockData.asString != CivsPlatformEdge.THIN_SNOW || !paidTurfCut(block) ||
                canAdvance == null && currentCity()?.construction?.failure != "platform-edge-obstructed")) return false
            edgeObstacle(block, Material.AIR, inspectCutTop = false, route = terraform.route)?.let { rejectEdge(block, it) }
            edgeObstacle(top, Material.AIR, inspectCutTop = true, route = terraform.route)?.let { rejectEdge(top, it, cover = true) }
            if (previous != null) checkTerrainTarget(previous, terraform)
            checkTerraformBlock(top, air, acceptedPlan = previous != null)
            if (canAdvance == null) finish(Unit)
            else {
                if (previous == null) clearedSnowAt = index
                writeObservedBlock(top, air)
                changed++
                blockedTick = tickSequence
                retryCut = true
            }
            return true
        }

        private fun completeBatch() {
            finish(Unit)
            CivsDiagnostics.event("terraform_native_batch", "city" to cityId, "order" to plan.id,
                "terrain_start" to terrainStart, "changed" to changed, "unchanged" to unchanged)
        }
    }

    companion object {
        private val HORIZONTAL_FACES = listOf(BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST)
        /** At most twelve water cells and one bed probe, each consuming the shared native scan budget. */
        internal const val MAXIMUM_SURFACE_WATER_DEPTH = 12
        const val CELLS_PER_TICK = 2048
        const val NANOS_PER_TICK = 2_000_000L
        const val MAX_SCANS = 4
        internal fun sameConstructionState(actual: BlockData, expected: BlockData): Boolean =
            CivsTerrainPolicy.sameConstructionState(actual, expected)
    }
}

/** Pure final classification after a contiguous native water probe; no mutation authority is implied. */
internal fun civsWaterSurfaceColumn(topY: Int, bottomY: Int, bottom: Material, naturalBottom: Boolean): CivTerrainSurfaceColumn? {
    if (topY.toLong() - bottomY !in 1L..CivsWorld.MAXIMUM_SURFACE_WATER_DEPTH.toLong() ||
        !bottom.isSolid || !terraformMaterial(bottom) || !naturalBottom) return null
    return CivTerrainSurfaceColumn(topY, natural = false, waterTopY = topY, waterBottomY = bottomY)
}

/** Loaded only when the optional Lands provider is present; no reflective integration. */
private class CivsLandsAccess(plugin: Plugin) {
    private val integration = LandsIntegration.of(plugin)
    fun unclaimed(block: Block): Boolean = integration.getWorld(block.world)?.getArea(block.x, block.y, block.z) == null
    fun canModify(owner: UUID, block: Block, placing: Material?): Boolean {
        val world = integration.getWorld(block.world) ?: return true
        if (world.getArea(block.x, block.y, block.z) == null) return true
        val player = integration.getLandPlayer(owner) ?: return false
        val location = block.location
        return (block.type.isAir || world.hasRoleFlag(player, location, Flags.BLOCK_BREAK, block.type, false)) &&
            (placing == null || world.hasRoleFlag(player, location, Flags.BLOCK_PLACE, placing, false))
    }
}

private fun requireCivs(condition: Boolean, reason: String) { if (!condition) throw CivsRejection(reason) }
