package ru.arc.civs

import ru.arc.paper.api.*
import ru.arc.persistence.AtomicFileStore
import java.lang.ref.WeakReference
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

data class CivBlueprint(
    val building: CivBuilding,
    val worldId: UUID,
    val snapshot: ArcSchematicSnapshot,
    val cells: List<ArcSchematicBlock>,
    val surface: List<ArcSchematicBlock>,
    val sourceBytes: ByteArray,
    val materials: Map<String, Long> = emptyMap(),
)

private fun isStructureVoid(state: String) = state == "minecraft:structure_void" || state.startsWith("minecraft:structure_void[")

/** Curated families share one ground pivot, one south-facing front and identical level bounds. */
internal object CivsBlueprintGeometry {
    data class Entry(val position: ArcSchematicPoint, val facing: Int)
    data class Alignment(val anchor: CivPosition, val quarterTurns: Int, val entrance: CivPosition, val control: CivPosition)

    fun controlMarker(snapshot: ArcSchematicSnapshot): ArcSchematicPoint {
        var marker: ArcSchematicPoint? = null
        snapshot.blocks().forEach { cell ->
            if (isStructureVoid(cell.blockData)) {
                if (marker != null) throw CivsRejection("control-marker-ambiguous")
                marker = cell.position
            }
        }
        return marker ?: throw CivsRejection("control-marker-missing")
    }

    fun entrance(snapshot: ArcSchematicSnapshot): Entry {
        val origin = snapshot.origin
        // The approach stays outside every level's paste and supplies a stable ground pivot.
        // Existing terrain there does not determine the schematic's placement.
        if (origin.x !in snapshot.minimum.x..snapshot.maximum.x ||
            origin.y.toLong() < snapshot.minimum.y || origin.y.toLong() + 2 > snapshot.maximum.y ||
            origin.z.toLong() != snapshot.maximum.z.toLong() + 1) throw CivsRejection("entrance-missing")
        return Entry(ArcSchematicPoint(origin.x, origin.y + 1, origin.z), 2)
    }

    fun alignment(snapshot: ArcSchematicSnapshot, placement: CivPosition, facing: Int, exactRotation: Int?,
        fixedEntrance: CivPosition? = null, knownPivot: ArcSchematicPoint? = null): Alignment {
        require(facing in 0..3)
        require(exactRotation == null || exactRotation in listOf(0, 90, 180, 270))
        val entry = entrance(snapshot)
        val marker = knownPivot ?: controlMarker(snapshot)
        val turns = exactRotation?.div(90) ?: Math.floorMod(facing - entry.facing, 4)
        val entryOffset = rotate(ArcSchematicPoint(entry.position.x - snapshot.origin.x,
            entry.position.y - snapshot.origin.y, entry.position.z - snapshot.origin.z), turns)
        val markerOffset = rotate(ArcSchematicPoint(marker.x - snapshot.origin.x,
            marker.y - snapshot.origin.y, marker.z - snapshot.origin.z), turns)
        // The selected support block is the ground pivot; marker height must not lift the whole building.
        val anchor = fixedEntrance?.let { CivPosition(it.x - entryOffset.x, it.y - entryOffset.y, it.z - entryOffset.z) }
            ?: placement
        return Alignment(anchor, turns,
            CivPosition(anchor.x + entryOffset.x, anchor.y + entryOffset.y, anchor.z + entryOffset.z),
            CivPosition(anchor.x + markerOffset.x, anchor.y + markerOffset.y, anchor.z + markerOffset.z))
    }

    fun rotate(point: ArcSchematicPoint, turns: Int): ArcSchematicPoint = when (Math.floorMod(turns, 4)) {
        0 -> point
        1 -> ArcSchematicPoint(-point.z, point.y, point.x)
        2 -> ArcSchematicPoint(-point.x, point.y, -point.z)
        else -> ArcSchematicPoint(point.z, point.y, -point.x)
    }
}

/** Owns library leases only. Decoded snapshots belong to bounded, expiring previews/builds. */
class CivsBlueprints(
    service: ArcSchematicService,
    sourceRoot: Path,
    private val capturedRoot: Path,
    private val executor: Executor,
    private val maximumVolume: Int,
    private val dataVersion: Int = 0,
) : AutoCloseable {
    private val source = service.open("arccivs-library", sourceRoot)
    private val captured = service.open("arccivs-construction", capturedRoot)
    private data class Builtin(val bytes: ByteArray, val sha256: String)
    private val builtins = mutableMapOf<String, CompletableFuture<Builtin>>()
    private var fortificationRequest: CompletableFuture<CivFortificationTemplate?>? = null
    private var closed = false
    @Volatile private var catalog = CivBlueprintCatalog.EMPTY
    private val catalogLoad = CompletableFuture.supplyAsync({
        CivBlueprintCatalog.load(sourceRoot) to CivsTavernFurniture.load(sourceRoot)
    }, executor).thenApply { (loaded, furniture) ->
        synchronized(this) {
            if (closed) throw CivsRejection("not-ready")
            catalog = loaded
            CivsWorksiteLayouts.installCatalog(loaded.worksiteLayouts, furniture)
        }
        Unit
    }

    /** Boot waits for metadata only; decoded voxel snapshots still belong to Core's bounded cache. */
    fun catalogReady(): CompletableFuture<Unit> = catalogLoad
    fun availableStyles(type: BuildingType? = null): List<String> =
        if (type == BuildingType.PLAN_BOARD) listOf("plan-board")
        else if (catalog.present) catalog.styles(type) else if (type == BuildingType.DECORATION) emptyList() else STYLES

    fun choices(type: BuildingType, style: String): List<CivBlueprintChoice> =
        if (catalog.present) catalog.choices(type, style) else emptyList()
    fun parks(): List<CivBlueprintChoice> = catalog.parks
    fun smallDecorations(style: String): List<CivBlueprintChoice> = catalog.smallDecorations(style)
    fun autonomousSource(style: String, type: BuildingType): String? =
        if (type == BuildingType.PLAN_BOARD || !catalog.present) null
        else catalog.autonomous(style, type)?.id ?: throw CivsRejection("blueprint-unavailable")

    internal fun autonomousAlternatives(style: String, type: BuildingType): List<String> =
        if (type == BuildingType.PLAN_BOARD || !catalog.present) emptyList()
        else catalog.autonomousAlternatives(style, type).map { it.id }

    internal fun townGrid(city: Settlement): CivTownGrid = townGrid(city, null)

    internal fun townGrid(city: Settlement, surface: CivTerrainSurface?): CivTownGrid {
        val hall = city.buildings.single()
        if (catalog.entry(hall.schematicId)?.type != BuildingType.TOWN_HALL) throw CivsRejection("blueprint-unavailable")
        return CivsQuarterPacking.forTown(hall, city.style, catalog, surface)
    }

    /** Detached catalogue extents only. Already accepted sources never change. */
    internal fun workshopSource(city: Settlement, plan: CivSettlementPlan, type: BuildingType): String {
        val hall = city.buildings.single { it.type == BuildingType.TOWN_HALL }
        val grid = requireNotNull(plan.grid)
        val blocks = CivsTownBlocks(hall, grid)
        val frame = if (grid.posad == null) null else blocks.frame(city.center, plan)
        val preferred = catalog.autonomous(city.style, type) ?: throw CivsRejection("blueprint-unavailable")
        val sources = sequenceOf(preferred) + catalog.autonomousAlternatives(city.style, type).asSequence()
        return sources.distinctBy { Triple(it.size[0], it.origin[2], it.origin[0]) }.firstOrNull {
            val size = CivsQuarterPacking.Size(it.size[0], it.origin[2], it.origin[0])
            blocks.workshopLots(type, size, plan.plots, frame).isNotEmpty()
        }?.id ?: throw CivsRejection("autonomy-no-site", mapOf("stage" to "workshop-frontage"))
    }

    fun maximumLevel(building: CivBuilding): Int = catalog.entry(building.schematicId)?.maxLevel ?: building.type.maxLevel

    fun prepareEntry(entryId: String, buildingId: UUID, worldId: UUID, placement: CivPosition, facing: Int,
        exactRotation: Int? = null): CompletableFuture<CivBlueprint> = catalogLoad.thenCompose {
        val entry = catalog.entry(entryId) ?: throw CivsRejection("blueprint-unavailable")
        prepareSource(entry.id, entry.type, entry.level, buildingId, worldId, placement, facing, exactRotation, null)
    }

    /** A later catalog must never choose another family's shape for an accepted building. */
    fun prepareUpgrade(building: CivBuilding, targetLevel: Int, worldId: UUID): CompletableFuture<CivBlueprint> = catalogLoad.thenCompose {
        val sourceId = if (building.schematicId.startsWith("civs/v2/")) {
            catalog.upgrade(building.schematicId, targetLevel)?.id ?: throw CivsRejection("blueprint-unavailable")
        } else schematicId(styleOf(building) ?: throw CivsRejection("invalid-style"), building.type, targetLevel)
        prepareSource(sourceId, building.type, targetLevel, building.id, worldId, building.anchor,
            building.rotation / 90, building.rotation, building.entrance).thenApply { blueprint ->
            blueprint.copy(building = blueprint.building.copy(farmFieldVersion = building.farmFieldVersion))
        }
    }

    /** Encoded generated source only; decoded snapshots stay with the expiring caller and Core cache. */
    private fun isBuiltin(id: String) = id in CivsPlanBoardBlueprint.versions || id == CivsHallGarden.ID || CivsQuarterGarden.isGarden(id)

    private fun builtinPath(id: String) = if (id == CivsHallGarden.ID || CivsQuarterGarden.isGarden(id)) id.removePrefix("civs/")
        else "builtin/plan_board/${id.substringAfterLast('/')}"

    @Synchronized private fun builtin(id: String): CompletableFuture<Builtin> {
        if (closed) return CompletableFuture.failedFuture(CivsRejection("not-ready"))
        require(isBuiltin(id))
        builtins[id]?.let { return it }
        val prepared = CompletableFuture.supplyAsync({
            val bytes = if (id == CivsHallGarden.ID) CivsHallGarden.schematic(dataVersion)
                else if (CivsQuarterGarden.isGarden(id)) CivsQuarterGarden.schematic(id, dataVersion)
                else CivsPlanBoardBlueprint.schematic(dataVersion, id)
            val file = AtomicFileStore(capturedRoot, Path.of("${builtinPath(id)}.schem"),
                CivsStore.MAX_SCHEMATIC_BYTES.toLong(), { value: ByteArray -> value }, { it })
            file.write(bytes)
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            Builtin(bytes, hash)
        }, executor)
        builtins[id] = prepared
        prepared.whenComplete { _, failure ->
            if (failure != null || CivsQuarterGarden.isGarden(id)) synchronized(this) { builtins.remove(id, prepared) }
        }
        return prepared
    }

    private fun sourceSnapshot(id: String): CompletableFuture<ArcSchematicSnapshot> =
        if (isBuiltin(id)) builtin(id).thenCompose {
            captured.loadVerified(builtinPath(id), it.sha256, ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES)
        }
        else catalog.entry(id)?.let { source.loadVerified(it.libraryId, it.hash, ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES) }
            ?: if (id.startsWith("civs/v2/") && "/workshop/" in id) CompletableFuture.failedFuture(CivsRejection("blueprint-unavailable"))
            else source.load(id, ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES)

    private fun sourceBytes(id: String, snapshot: ArcSchematicSnapshot): CompletableFuture<ByteArray> =
        if (isBuiltin(id)) builtin(id).thenApply { it.bytes.copyOf() }
        else source.captureSource(catalog.entry(id)?.libraryId ?: id, snapshot.fileSha256)

    /** A marker lookup needs no material bill, transformed block palette or preview surface. */
    fun controlPosition(building: CivBuilding): CompletableFuture<CivPosition> =
        sourceSnapshot(building.schematicId).thenApplyAsync({ original ->
            requireVolume(original)
            val aligned = CivsBlueprintGeometry.alignment(original, building.anchor, building.rotation / 90,
                building.rotation, building.entrance)
            val corners = listOf(original.minimum.x, original.maximum.x).flatMap { x ->
                listOf(original.minimum.z, original.maximum.z).map { z ->
                    CivsBlueprintGeometry.rotate(ArcSchematicPoint(x - original.origin.x, 0, z - original.origin.z), aligned.quarterTurns)
                }
            }
            val bounds = CivBox(CivPosition(aligned.anchor.x + corners.minOf { it.x }, aligned.anchor.y + original.minimum.y - original.origin.y,
                aligned.anchor.z + corners.minOf { it.z }),
                CivPosition(aligned.anchor.x + corners.maxOf { it.x }, aligned.anchor.y + original.maximum.y - original.origin.y,
                    aligned.anchor.z + corners.maxOf { it.z }))
            if (aligned.anchor != building.anchor || aligned.entrance != building.entrance || bounds != building.bounds)
                throw CivsRejection("control-location-changed")
            // The construction marker remains immutable, but locating a repaired active control must not send it back outside.
            if (building.phase == BuildingPhase.ACTIVE && CivsBuildingControls.supported(building.type) &&
                CivsBuildingControls.authored(building, original).any { it.position == building.control }) requireNotNull(building.control)
            else aligned.control
        }, executor)

    /** Retain only a bounded detached workstation list; Core owns the decoded source snapshot. */
    internal fun workstations(building: CivBuilding): CompletableFuture<List<CivWorkstation>> =
        catalogLoad.thenCompose { sourceSnapshot(building.schematicId) }.thenApplyAsync({ snapshot ->
            requireVolume(snapshot)
            CivsWorkstations.authored(building, snapshot)
        }, executor)

    internal fun interiorControls(building: CivBuilding): CompletableFuture<List<CivControlCandidate>> =
        catalogLoad.thenCompose { sourceSnapshot(building.schematicId) }.thenApplyAsync({ snapshot ->
            requireVolume(snapshot)
            CivsBuildingControls.authored(building, snapshot)
        }, executor)

    /** Only plain room-floor coordinates escape the existing bounded source executor. */
    internal fun sleepingFloors(building: CivBuilding): CompletableFuture<CivSleepingFloorMask> =
        catalogLoad.thenCompose { sourceSnapshot(building.schematicId) }.thenApplyAsync({ snapshot ->
            requireVolume(snapshot)
            CivSleepingFloorMask(CivsBuildingControls.sleepingFloors(building, snapshot))
        }, executor)

    /** One explicit repair gets exact current authored states from the building source. */
    internal fun authoredVegetationRepair(building: CivBuilding, region: CivBox): CompletableFuture<CivAuthoredVegetationSource> {
        CivAuthoredVegetationReceipt.validateRegion(building, region)
        return catalogLoad.thenCompose { sourceSnapshot(building.schematicId) }.thenComposeAsync({ original ->
            requireVolume(original)
            source.transform(original, ArcSchematicTransform(building.rotation / 90, false)).thenApplyAsync({ transformed ->
                val bounds = CivBox(
                    CivPosition(building.anchor.x + transformed.minimum.x, building.anchor.y + transformed.minimum.y, building.anchor.z + transformed.minimum.z),
                    CivPosition(building.anchor.x + transformed.maximum.x, building.anchor.y + transformed.maximum.y, building.anchor.z + transformed.maximum.z))
                if (bounds != building.bounds) throw CivsRejection("vegetation-source-geometry")
                val cells = worldCells(transformed, building.anchor).asSequence().filter { cell ->
                    region.contains(cell.position.x, cell.position.y, cell.position.z) && CivAuthoredVegetationReceipt.tree(cell.blockData)
                }.take(CivAuthoredVegetationReceipt.MAX_SOURCE_CELLS + 1).map { cell ->
                    CivPlanBlock(CivPosition(cell.position.x, cell.position.y, cell.position.z), "minecraft:air", cell.blockData)
                }.toList()
                if (cells.isEmpty() || cells.size > CivAuthoredVegetationReceipt.MAX_SOURCE_CELLS)
                    throw CivsRejection("vegetation-repair-size")
                if (cells.any { CivAuthoredVegetationReceipt.waterlogged(it.after) })
                    throw CivsRejection("vegetation-repair-waterlogged")
                CivAuthoredVegetationSource(original.fileSha256, cells)
            }, executor)
        }, executor)
    }

    /** One reviewed optional style. Source reads, native-state transforms and the pure merge stay off Main. */
    @Synchronized
    internal fun fortification(style: String): CompletableFuture<CivFortificationTemplate?> {
        if (closed) return CompletableFuture.failedFuture(CivsRejection("not-ready"))
        if (style != CivsFortifications.STYLE) return CompletableFuture.completedFuture(null)
        fortificationRequest?.let { return it.copy() }
        val request: CompletableFuture<CivFortificationTemplate?> = catalogLoad.thenComposeAsync({
            val towerEntry = catalog.entry(CivsFortifications.TOWER_ID)
            val wallEntry = catalog.entry(CivsFortifications.WALL_ID)
            if (towerEntry == null || wallEntry == null) CompletableFuture.completedFuture<CivFortificationTemplate?>(null)
            else {
                if (towerEntry.hash != CivsFortifications.TOWER_SHA256 || wallEntry.hash != CivsFortifications.WALL_SHA256 ||
                    towerEntry.type != BuildingType.DECORATION || wallEntry.type != BuildingType.DECORATION)
                    throw CivsRejection("blueprint-unavailable", mapOf("fortification" to "catalog-hash"))
                val tower = source.loadVerified(CivsFortifications.TOWER_ID, CivsFortifications.TOWER_SHA256,
                    ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES).thenCompose {
                    source.transform(it, ArcSchematicTransform(0, false))
                }
                val wall = source.loadVerified(CivsFortifications.WALL_ID, CivsFortifications.WALL_SHA256,
                    ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES)
                val west = wall.thenCompose { source.transform(it, ArcSchematicTransform(0, false)) }
                val south = wall.thenCompose { source.transform(it, ArcSchematicTransform(1, false)) }
                CompletableFuture.allOf(tower, west, south).thenApplyAsync<CivFortificationTemplate?>({
                    val template = CivsFortifications.compile(tower.join(), west.join(), south.join(), dataVersion)
                    if (template.cells.size.toLong() > maximumVolume) throw CivsRejection("building-too-large")
                    synchronized(this) { if (closed) throw CivsRejection("not-ready") }
                    template
                }, executor)
            }
        }, executor)
        fortificationRequest = request
        request.whenComplete { _, failure -> if (failure != null) synchronized(this) {
            if (fortificationRequest === request) fortificationRequest = null
        } }
        return request.copy()
    }

    /** The ordinary construction owner later journals these canonical bytes under its own placement UUID. */
    internal fun prepareFortification(template: CivFortificationTemplate?, buildingId: UUID, worldId: UUID,
        anchor: CivPosition, rotation: Int): CompletableFuture<CivBlueprint> {
        if (template == null) return CompletableFuture.failedFuture(CivsRejection("blueprint-unavailable"))
        if (rotation !in listOf(0, 90, 180, 270)) return CompletableFuture.failedFuture(CivsRejection("invalid-plan"))
        return CompletableFuture.supplyAsync({
            synchronized(this) { if (closed) throw CivsRejection("not-ready") }
            val bytes = template.sourceBytes
            if (CivsFortifications.sha256(bytes) != template.sourceSha256) throw CivsRejection("invalid-plan")
            AtomicFileStore(capturedRoot, Path.of("builtin", "fortifications", "${template.sourceSha256}.schem"),
                CivsStore.MAX_SCHEMATIC_BYTES.toLong(), { value: ByteArray -> value }, { it }).write(bytes)
            bytes
        }, executor).thenCompose { bytes ->
            captured.loadVerified("builtin/fortifications/${template.sourceSha256}", template.sourceSha256,
                ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES).thenCompose { original ->
                CivsBlueprintGeometry.entrance(original)
                captured.transform(original, ArcSchematicTransform(rotation / 90, false))
            }.thenApplyAsync({ snapshot ->
                synchronized(this) { if (closed) throw CivsRejection("not-ready") }
                requireVolume(snapshot)
                val cells = worldCells(snapshot, anchor)
                if (snapshot.fileSha256 != template.sourceSha256 || snapshot.origin != ArcSchematicPoint(0, 0, 0) ||
                    snapshot.volume != template.cells.size.toLong() ||
                    cells.any { it.blockData.substringBefore('[') == "minecraft:structure_void" }) throw CivsRejection("invalid-plan")
                fun point(p: ArcSchematicPoint) = CivsBlueprintGeometry.rotate(p, rotation / 90).let {
                    CivPosition(Math.addExact(anchor.x, it.x), Math.addExact(anchor.y, it.y), Math.addExact(anchor.z, it.z))
                }
                val expected = template.cells.filterNot { it.isBarrier }.associate { point(it.position) to it.blockData }
                val actual = cells.filterNot { it.isBarrier }.associate {
                    CivPosition(it.position.x, it.position.y, it.position.z) to it.blockData
                }
                if (expected.keys != actual.keys || rotation == 0 && expected != actual) throw CivsRejection("invalid-plan")
                val bounds = CivBox(CivPosition(anchor.x + snapshot.minimum.x, anchor.y + snapshot.minimum.y, anchor.z + snapshot.minimum.z),
                    CivPosition(anchor.x + snapshot.maximum.x, anchor.y + snapshot.maximum.y, anchor.z + snapshot.maximum.z))
                val corners = listOf(template.building.bounds.min, template.building.bounds.max,
                    template.building.bounds.min.copy(z = template.building.bounds.max.z),
                    template.building.bounds.max.copy(z = template.building.bounds.min.z))
                    .map { point(ArcSchematicPoint(it.x, it.y, it.z)) }
                if (bounds != CivBox(CivPosition(corners.minOf { it.x }, corners.minOf { it.y }, corners.minOf { it.z }),
                        CivPosition(corners.maxOf { it.x }, corners.maxOf { it.y }, corners.maxOf { it.z }))) throw CivsRejection("invalid-plan")
                val building = template.building.copy(id = buildingId, anchor = anchor, rotation = rotation, bounds = bounds,
                    entrance = template.building.entrance.let { point(ArcSchematicPoint(it.x, it.y, it.z)) })
                rejectHazards(cells)
                val surface = exposedCells(cells)
                if (surface.size > 6_000) throw CivsRejection("preview-too-large")
                val materials = CivsMaterials.required(CivPlacementPlan(buildingId, buildingId, worldId, building,
                    cells.map { CivPlanBlock(CivPosition(it.position.x, it.position.y, it.position.z), "minecraft:air", it.blockData) }))
                CivBlueprint(building, worldId, snapshot, cells, surface, bytes.copyOf(), materials)
            }, executor)
        }
    }

    fun prepare(
        style: String, type: BuildingType, level: Int, buildingId: UUID, worldId: UUID,
        placement: CivPosition, facing: Int, exactRotation: Int? = null,
        fixedEntrance: CivPosition? = null,
    ): CompletableFuture<CivBlueprint> = catalogLoad.thenCompose {
        val identifier = if (type == BuildingType.PLAN_BOARD || type.isInfrastructure || !catalog.present)
            schematicId(style, type, level)
        else catalog.default(style, type, level)?.id ?: throw CivsRejection("blueprint-unavailable")
        prepareSource(identifier, type, level, buildingId, worldId, placement, facing, exactRotation, fixedEntrance)
    }

    internal fun prepareHallGarden(buildingId: UUID, worldId: UUID, anchor: CivPosition, rotation: Int) =
        prepareSource(CivsHallGarden.ID, BuildingType.DECORATION, 1, buildingId, worldId, anchor, rotation / 90, rotation, null)

    internal fun prepareQuarterGarden(plot: CivBuilding, worldId: UUID): CompletableFuture<CivBlueprint> {
        require(CivsQuarterGarden.isGarden(plot.schematicId))
        return prepareSource(plot.schematicId, BuildingType.DECORATION, 1, plot.id, worldId,
            plot.anchor, plot.rotation / 90, plot.rotation, null)
    }

    internal fun preparePlanBoardRefit(board: CivBuilding, worldId: UUID): CompletableFuture<CivBlueprint> =
        prepareSource(CivsPlanBoardBlueprint.refitId(board), board.type, board.level, board.id, worldId,
            board.anchor, board.rotation / 90, board.rotation, board.entrance).thenApply {
            if (!CivsPlanBoardBlueprint.refit(board, it.building)) throw CivsRejection("invalid-building")
            it
        }

    private fun prepareSource(id: String, type: BuildingType, level: Int, buildingId: UUID, worldId: UUID,
        placement: CivPosition, facing: Int, exactRotation: Int?, fixedEntrance: CivPosition?): CompletableFuture<CivBlueprint> {
        return sourceSnapshot(id).thenComposeAsync({ original ->
            requireVolume(original)
            val entry = catalog.entry(id)
            if (entry != null && (entry.type != type || entry.level != level)) throw CivsRejection("blueprint-unavailable")
            // The generated garden has a known pivot and no control. Keep its actual
            // air in the captured bytes, even when replacing cave air during a paste.
            val knownPivot = if (id == CivsHallGarden.ID || CivsQuarterGarden.isGarden(id)) original.origin else null
            val (anchor, turns, entrance, worldControl) = CivsBlueprintGeometry.alignment(
                original, placement, facing, exactRotation, fixedEntrance, knownPivot)
            if (entry?.workshop != null) {
                val min = original.minimum
                val origin = original.origin
                val marker = entry.control
                if (listOf(original.sizeX, original.sizeY, original.sizeZ) != entry.size ||
                    listOf(origin.x - min.x, origin.y - min.y, origin.z - min.z) != entry.origin ||
                    original.blockAt(min.x + marker[0], min.y + marker[1], min.z + marker[2]).blockData != "minecraft:structure_void")
                    throw CivsRejection("control-location-changed")
            }
            sourceBytes(id, original).thenComposeAsync({ bytes ->
                val library = if (isBuiltin(id)) captured else source
                library.transform(original, ArcSchematicTransform(turns, false)).thenComposeAsync({ transformed ->
                    val bounds = CivBox(
                        CivPosition(anchor.x + transformed.minimum.x, anchor.y + transformed.minimum.y, anchor.z + transformed.minimum.z),
                        CivPosition(anchor.x + transformed.maximum.x, anchor.y + transformed.maximum.y, anchor.z + transformed.maximum.z),
                    )
                    val building = CivBuilding(buildingId, type, level, anchor, turns * 90, id, bounds, entrance,
                        BuildingPhase.CONSTRUCTING, control = worldControl.takeUnless { type == BuildingType.DECORATION },
                        production = entry?.workshop?.output,
                        farmFieldVersion = if (type == BuildingType.FARM) CivsWorksiteLayouts.newFarmVersion(id) else null)
                    val revised = if (entry != null)
                        CivsBlueprintInteriors.schematic(building, original, dataVersion) else null
                    if (revised == null) CompletableFuture.completedFuture(preview(building, worldId, transformed, bytes))
                    else {
                        // Preview, payment, build and restart replay must all see the same verified derivative.
                        val hash = CivsGateRefit.sha256(revised)
                        val path = "builtin/interiors/$hash"
                        AtomicFileStore(capturedRoot, Path.of("$path.schem"), CivsStore.MAX_SCHEMATIC_BYTES.toLong(),
                            { value: ByteArray -> value }, { it }).write(revised)
                        captured.loadVerified(path, hash, ArcSchematicContentPolicy.REQUIRE_BLOCKS_ONLY)
                            .thenCompose { captured.transform(it, ArcSchematicTransform(turns, false)) }
                            .thenApplyAsync({ preview(building, worldId, it, revised) }, executor)
                    }
                }, executor)
            }, executor)
        }, executor)
    }

    private fun preview(building: CivBuilding, worldId: UUID, snapshot: ArcSchematicSnapshot, bytes: ByteArray): CivBlueprint {
        val cells = worldCells(snapshot, building.anchor, decoration = building.type == BuildingType.DECORATION)
        rejectHazards(cells)
        val surface = exposedCells(cells)
        if (surface.size > 6_000) throw CivsRejection("preview-too-large")
        val estimate = CivsMaterials.required(CivPlacementPlan(building.id, building.id, worldId, building,
            cells.map { CivPlanBlock(CivPosition(it.position.x, it.position.y, it.position.z), "minecraft:air", it.blockData) }))
        return CivBlueprint(building, worldId, snapshot, cells, surface, bytes, estimate)
    }

    /** Generated infrastructure uses the same verified, owned capture as authored buildings. */
    internal fun prepareInfrastructure(piece: CivSettlementPiece, worldId: UUID, bytes: ByteArray, captureId: UUID = piece.id): CompletableFuture<CivBlueprint> {
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        return captured.loadVerified(captureId.toString(), hash, ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES)
            .thenApplyAsync({ snapshot ->
                requireVolume(snapshot)
                val building = CivsInfrastructure.building(piece)
                val cells = worldCells(snapshot, building.anchor)
                val exact = cells.filterNot { it.isBarrier }.associate {
                    CivPosition(it.position.x, it.position.y, it.position.z) to it.blockData
                }
                if (exact != piece.blocks.filterNot { it.after == "minecraft:barrier" }
                        .associate { it.position to it.after }) throw CivsRejection("invalid-plan")
                rejectHazards(cells)
                val estimate = CivsMaterials.required(CivPlacementPlan(piece.id, piece.id, worldId, building,
                    exact.map { (position, after) -> CivPlanBlock(position, "minecraft:air", after) }))
                CivBlueprint(building, worldId, snapshot, cells, exposedCells(cells), bytes.copyOf(), estimate)
            }, executor)
    }

    /** Explicit maintenance accepts only exact legacy racks or the reviewed warehouse chest baseline.
     * Geometry remains private; neither arbitrary blocks nor library bookshelves are repair targets. */
    internal fun buildingStorageRepair(building: CivBuilding): CompletableFuture<List<CivPlanBlock>> {
        require(building.phase == BuildingPhase.ACTIVE)
        val style = STYLES.singleOrNull { building.schematicId == schematicId(it, building.type, building.level) }
            ?: return CompletableFuture.failedFuture(CivsRejection("invalid-building"))
        val legacyId = if (building.type == BuildingType.WAREHOUSE) "civs/legacy-warehouse-racks/$style/warehouse${building.level}"
            else building.schematicId.replace("civs/minecolonies/", "civs/legacy-building-racks/")
        val legacy = source.load(legacyId, ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES)
        val current = source.load(building.schematicId, ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES)
        fun transformed(snapshot: ArcSchematicSnapshot) = source.transform(snapshot, ArcSchematicTransform(building.rotation / 90, false))
        val previousChests = if (building.type == BuildingType.WAREHOUSE)
            source.load("civs/legacy-warehouse-chests/$style/warehouse${building.level}", ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES)
                .thenCompose(::transformed)
        else CompletableFuture.completedFuture(null)
        return legacy.thenCompose(::transformed).thenCombine(current.thenCompose(::transformed), ::Pair)
            .thenCombineAsync(previousChests, { (before, after), previous ->
            requireVolume(before); requireVolume(after)
            if (before.minimum != after.minimum || before.maximum != after.maximum || before.origin != after.origin)
                throw CivsRejection("control-location-changed")
            val replacements = worldCells(after, building.anchor).associateBy { it.position }
            val racks = worldCells(before, building.anchor).mapNotNull { cell ->
                val target = replacements.getValue(cell.position)
                if (cell.blockData == target.blockData) return@mapNotNull null
                require(cell.blockData.substringBefore('[') in setOf("minecraft:bookshelf", "minecraft:chiseled_bookshelf") &&
                    target.blockData.substringBefore('[') in setOf("minecraft:chest", "minecraft:barrel", "minecraft:air")) { "Storage repair contains non-rack changes" }
                CivPlanBlock(CivPosition(cell.position.x, cell.position.y, cell.position.z), cell.blockData, target.blockData)
            }
            val rackPositions = racks.mapTo(hashSetOf()) { it.position }
            val chests = previous?.let { snapshot ->
                requireVolume(snapshot)
                if (snapshot.minimum != after.minimum || snapshot.maximum != after.maximum || snapshot.origin != after.origin)
                    throw CivsRejection("control-location-changed")
                worldCells(snapshot, building.anchor).mapNotNull { cell ->
                    val target = replacements.getValue(cell.position)
                    if (cell.blockData == target.blockData) return@mapNotNull null
                    val position = CivPosition(cell.position.x, cell.position.y, cell.position.z)
                    require(position in rackPositions && cell.blockData.substringBefore('[') == "minecraft:chest" &&
                        target.blockData.substringBefore('[') == "minecraft:chest") { "Chest alignment contains non-chest changes" }
                    CivPlanBlock(position, cell.blockData, target.blockData)
                }
            }.orEmpty()
            (racks + chests).also { require(it.size in 1..512) { "Storage repair must contain at most512 exact legacy alternatives" } }
        }, executor)
    }

    /** A committed construction replays captured bytes, never a newer mutable library file. */
    fun recover(plan: CivPlacementPlan): CompletableFuture<ArcSchematicSnapshot> = recoverConstruction(Capture(plan))

    internal fun recoverConstruction(capture: Capture) = capture.recover(captured, executor)

    /** One immutable store plan. Core may evict its source, and neither snapshot is pinned between rows. */
    internal class Capture(val plan: CivPlacementPlan) {
        private class Verified(source: ArcSchematicSnapshot, transformed: ArcSchematicSnapshot) {
            val source = WeakReference(source)
            val transformed = WeakReference(transformed)
        }
        @Volatile private var verified: Verified? = null

        fun recover(library: ArcSchematicLibrary, executor: Executor): CompletableFuture<ArcSchematicSnapshot> {
            val digest = requireNotNull(plan.capturedSha256) { "Construction capture digest is missing" }
            return library.loadVerified(plan.id.toString(), digest, ArcSchematicContentPolicy.IGNORE_ENTITIES_AND_BIOMES)
                .thenCompose { source ->
                    val reuse = verified?.takeIf { it.source.refersTo(source) }?.transformed?.get()
                    if (reuse != null) return@thenCompose CompletableFuture.completedFuture(reuse)
                    val turns = if (CivsWarehouseRefit.captured(plan)) 0 else plan.building.rotation / 90
                    library.transform(source, ArcSchematicTransform(turns, false)).thenApplyAsync({ snapshot ->
                        verifyCapturedPlan(plan, snapshot)
                        verified = Verified(source, snapshot)
                        snapshot
                    }, executor)
                }
        }
    }

    fun paste(snapshot: ArcSchematicSnapshot, worldId: UUID, anchor: CivPosition,
        onPlaced: java.util.function.Consumer<ArcSchematicBlock>, ready: java.util.function.BooleanSupplier,
        intervalTicks: Int = CivsLabGrowth.ORDINARY_PLACEMENT_TICKS): ArcSchematicOperation =
        captured.paste(snapshot, ArcSchematicPasteTarget(worldId, ArcSchematicPoint(anchor.x, anchor.y, anchor.z)),
            ArcSchematicPasteOptions(false, true, false), onPlaced, ready, intervalTicks)

    internal fun crop(snapshot: ArcSchematicSnapshot, building: CivBuilding, batch: CivBuildBatch): CompletableFuture<ArcSchematicSnapshot> =
        captured.crop(snapshot,
            ArcSchematicPoint(batch.minimum.x - building.anchor.x, batch.minimum.y - building.anchor.y, batch.minimum.z - building.anchor.z),
            ArcSchematicPoint(batch.maximum.x - building.anchor.x, batch.maximum.y - building.anchor.y, batch.maximum.z - building.anchor.z))

    /** Exclude whole preserved native containers without modifying captured bytes or discarding surrounding air. */
    internal fun pasteParts(snapshot: ArcSchematicSnapshot, building: CivBuilding, batch: CivBuildBatch? = null,
        retainedContainers: Set<CivPosition> = emptySet()): CompletableFuture<List<ArcSchematicSnapshot>> =
        CompletableFuture.supplyAsync({ try {
        val minimum = batch?.minimum?.let { CivPosition(it.x - building.anchor.x, it.y - building.anchor.y, it.z - building.anchor.z) }
            ?: CivPosition(snapshot.minimum.x, snapshot.minimum.y, snapshot.minimum.z)
        val maximum = batch?.maximum?.let { CivPosition(it.x - building.anchor.x, it.y - building.anchor.y, it.z - building.anchor.z) }
            ?: CivPosition(snapshot.maximum.x, snapshot.maximum.y, snapshot.maximum.z)
        val bounds = CivBox(minimum, maximum)
        val sourceBounds = CivBox(CivPosition(snapshot.minimum.x, snapshot.minimum.y, snapshot.minimum.z),
            CivPosition(snapshot.maximum.x, snapshot.maximum.y, snapshot.maximum.z))
        if (civsBoxVolume(bounds) == 0L || !civsContainsBox(sourceBounds, bounds)) throw CivsRejection("invalid-plan")
        val marker = building.control?.let { CivPosition(it.x - building.anchor.x, it.y - building.anchor.y, it.z - building.anchor.z) }
        val preserved = marker?.takeIf { sourceBounds.contains(it.x, it.y, it.z) &&
            snapshot.blockAt(it.x, it.y, it.z).blockData.substringBefore('[') == "minecraft:structure_void" }
        if (hasAuthoredControl(building) && preserved == null) throw CivsRejection("invalid-plan")
        val retained = retainedContainers.map { point ->
            CivPosition(point.x - building.anchor.x, point.y - building.anchor.y, point.z - building.anchor.z).also {
                if (!sourceBounds.contains(it.x, it.y, it.z) || !civsRetainContainerState(snapshot.blockAt(it.x, it.y, it.z).blockData))
                    throw CivsRejection("invalid-plan")
            }
        }
        val boxes = (listOfNotNull(preserved) + retained).distinct().fold(listOf(bounds)) { parts, point ->
            parts.flatMap { box -> if (box.contains(point.x, point.y, point.z)) withoutPoint(box, point) else listOf(box) }
        }
        if (boxes == listOf(sourceBounds)) CompletableFuture.completedFuture(listOf(snapshot))
        else boxes.fold(CompletableFuture.completedFuture(emptyList<ArcSchematicSnapshot>())) { prepared, box ->
            val part = captured.crop(snapshot, ArcSchematicPoint(box.min.x, box.min.y, box.min.z), ArcSchematicPoint(box.max.x, box.max.y, box.max.z))
            prepared.thenCombine(part) { parts, next -> parts + next }
        }
    } catch (failure: RuntimeException) { CompletableFuture.failedFuture(failure) } }, executor).thenCompose { it }

    fun repair(worldId: UUID, blocks: List<ArcSchematicBlock>): ArcSchematicOperation = captured.repairConnections(worldId, blocks)

    override fun close() {
        synchronized(this) {
            closed = true; builtins.clear(); fortificationRequest = null
        }
        source.close(); captured.close()
    }

    private fun requireVolume(snapshot: ArcSchematicSnapshot) {
        if (snapshot.volume !in 1..maximumVolume.toLong()) throw CivsRejection("building-too-large")
    }

    companion object {
        val STYLES = listOf("nordic", "medievaloak", "caledonia")
        fun styleOf(building: CivBuilding): String? = if (building.schematicId.startsWith("civs/v2/"))
            building.schematicId.removePrefix("civs/v2/").substringBefore('/')
        else STYLES.firstOrNull { building.type != BuildingType.DECORATION && building.schematicId == schematicId(it, building.type, building.level) }
        fun schematicId(style: String, type: BuildingType, level: Int): String {
            if (type == BuildingType.PLAN_BOARD) {
                require(level == 1)
                return CivsPlanBoardBlueprint.SCHEMATIC_ID
            }
            require(style in STYLES && level in 1..type.maxLevel)
            val name = when (type) {
                BuildingType.TOWN_HALL -> "fundamentals/townhall"
                BuildingType.BUILDER_HUT -> "fundamentals/builder"
                BuildingType.HOUSE -> "fundamentals/residence"
                BuildingType.FORESTER -> "fundamentals/lumberjack"
                BuildingType.QUARRY -> "fundamentals/miner"
                BuildingType.FARM -> "agriculture/horticulture/farmer"
                BuildingType.WAREHOUSE -> "craftsmanship/storage/warehouse"
                BuildingType.SAWMILL -> "craftsmanship/carpentry/sawmill"
                BuildingType.BLACKSMITH -> "craftsmanship/metallurgy/blacksmith"
                BuildingType.STONEMASON -> "craftsmanship/masonry/stonemason"
                BuildingType.LIBRARY -> "education/library"
                BuildingType.TAVERN -> "fundamentals/tavern"
                BuildingType.BAKERY -> "craftsmanship/luxury/baker"
                BuildingType.GUARD_TOWER -> "military/guardtower"
                BuildingType.PLAN_BOARD -> return CivsPlanBoardBlueprint.SCHEMATIC_ID
                BuildingType.UNIVERSITY -> "education/university"
                BuildingType.SMELTERY -> "craftsmanship/metallurgy/smeltery"
                BuildingType.CRUSHER -> "craftsmanship/masonry/crusher"
                BuildingType.DECORATION -> throw CivsRejection("blueprint-unavailable")
                BuildingType.WALL, BuildingType.GATE, BuildingType.ROAD ->
                    return "civs/infrastructure/$style/${type.name.lowercase()}$level"
            }
            return "civs/minecolonies/$style/$name$level"
        }

        fun worldCells(snapshot: ArcSchematicSnapshot, anchor: CivPosition, decoration: Boolean = false): List<ArcSchematicBlock> = snapshot.blocks().map { cell ->
            val position = ArcSchematicPoint(cell.position.x + anchor.x, cell.position.y + anchor.y, cell.position.z + anchor.z)
            // Decoration markers orient the source, then become ordinary air for both preview and native capture.
            if (decoration && cell.blockData.substringBefore('[') == "minecraft:structure_void")
                ArcSchematicBlock(position, "minecraft:air", isAir = true, isBarrier = false)
            else cell.copy(position = position)
        }

        /** Curated origins are outside the box; an authored control is inside, distinct from the legacy origin control. */
        internal fun hasAuthoredControl(building: CivBuilding): Boolean = building.control != null && building.control != building.anchor

        internal fun verifyCapturedPlan(plan: CivPlacementPlan, snapshot: ArcSchematicSnapshot) {
            val building = plan.building
            val anchor = building.anchor
            val authored = hasAuthoredControl(building)
            val decoration = building.type == BuildingType.DECORATION
            val min = snapshot.minimum
            val max = snapshot.maximum
            fun index(x: Int, y: Int, z: Int): Int {
                if (x !in min.x..max.x || y !in min.y..max.y || z !in min.z..max.z) return -1
                return ((y - min.y) * snapshot.sizeX + (x - min.x)) * snapshot.sizeZ + (z - min.z)
            }

            // Core's dense block view decodes a cell on each read. Retain only state references for this check.
            val cells = snapshot.blocks()
            val states = arrayOfNulls<String>(cells.size)
            var marker: CivPosition? = null
            var invalid = false
            var count = 0
            for (cell in cells) {
                val point = cell.position
                val isMarker = isStructureVoid(cell.blockData)
                if (isMarker) {
                    val at = CivPosition(anchor.x + point.x, anchor.y + point.y, anchor.z + point.z)
                    if (authored) {
                        if (marker != null) throw CivsRejection("control-marker-ambiguous")
                        marker = at
                    }
                    if (!decoration && at == building.control) continue
                }
                if (cell.isBarrier) continue
                val slot = index(point.x, point.y, point.z)
                if (slot !in states.indices || states[slot] != null) invalid = true
                else states[slot] = if (decoration && isMarker) "minecraft:air" else cell.blockData
                count++
            }
            if (authored && marker == null) throw CivsRejection("control-marker-missing")
            if (authored && marker != building.control || invalid || count != plan.blocks.size) throw CivsRejection("invalid-plan")

            // The journal can be reordered. Consume each matching position once to reject duplicates.
            for (block in plan.blocks) {
                val at = block.position
                val slot = index(at.x - anchor.x, at.y - anchor.y, at.z - anchor.z)
                val state = states.getOrNull(slot) ?: throw CivsRejection("invalid-plan")
                if (state != block.after) throw CivsRejection("invalid-plan")
                states[slot] = null
            }
            val actualBounds = CivBox(
                CivPosition(anchor.x + min.x, anchor.y + min.y, anchor.z + min.z),
                CivPosition(anchor.x + max.x, anchor.y + max.y, anchor.z + max.z),
            )
            if (actualBounds != building.bounds) throw CivsRejection("invalid-plan")
            if (authored && building.control?.let { actualBounds.contains(it.x, it.y, it.z) } != true)
                throw CivsRejection("invalid-plan")
        }

        /** Six disjoint slabs cover the entire inclusive box except one cell; a single layer needs at most four. */
        private fun withoutPoint(box: CivBox, point: CivPosition): List<CivBox> = buildList {
            if (box.min.x < point.x) add(CivBox(box.min, box.max.copy(x = point.x - 1)))
            if (point.x < box.max.x) add(CivBox(box.min.copy(x = point.x + 1), box.max))
            if (box.min.y < point.y) add(CivBox(box.min.copy(x = point.x), box.max.copy(x = point.x, y = point.y - 1)))
            if (point.y < box.max.y) add(CivBox(box.min.copy(x = point.x, y = point.y + 1), box.max.copy(x = point.x)))
            if (box.min.z < point.z) add(CivBox(CivPosition(point.x, point.y, box.min.z), CivPosition(point.x, point.y, point.z - 1)))
            if (point.z < box.max.z) add(CivBox(CivPosition(point.x, point.y, point.z + 1), CivPosition(point.x, point.y, box.max.z)))
        }

        private fun exposedCells(cells: List<ArcSchematicBlock>): List<ArcSchematicBlock> {
            val solid = cells.filter { !it.isAir && !it.isBarrier && !it.blockData.startsWith("minecraft:structure_void") }
            val coordinates = solid.mapTo(HashSet()) { it.position }
            val offsets = listOf(ArcSchematicPoint(1, 0, 0), ArcSchematicPoint(-1, 0, 0), ArcSchematicPoint(0, 1, 0), ArcSchematicPoint(0, -1, 0), ArcSchematicPoint(0, 0, 1), ArcSchematicPoint(0, 0, -1))
            return solid.filter { cell -> offsets.any { delta ->
                ArcSchematicPoint(cell.position.x + delta.x, cell.position.y + delta.y, cell.position.z + delta.z) !in coordinates
            } }
        }

        private fun rejectHazards(cells: List<ArcSchematicBlock>) {
            val denied = setOf("minecraft:tnt", "minecraft:command_block", "minecraft:repeating_command_block", "minecraft:chain_command_block", "minecraft:end_portal", "minecraft:end_gateway", "minecraft:nether_portal", "minecraft:bedrock", "minecraft:spawner", "minecraft:trial_spawner", "minecraft:vault")
            if (cells.any { it.blockData.substringBefore('[') in denied }) throw CivsRejection("unsafe-schematic")
        }
    }
}
