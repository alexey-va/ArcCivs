package ru.arc.civs

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import org.bukkit.Bukkit
import org.bukkit.HeightMap
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.inventory.ItemStack
import java.util.UUID
import ru.arc.civs.requireWorksite as requireCivs

private const val FOREST_TURN_ADMISSIONS = 32

/** Owns the retained zone, pending tree/plant observations and captured native forestry batches. */
internal class CivsForestryWorksite(
    context: CivsWorksiteContext, approaches: CivsWorksiteApproaches,
) : CivsProfessionWorksite(context, approaches) {
    override val type = BuildingType.FORESTER
    override val toolSuffix = "_AXE"

    override fun active(city: Settlement, building: CivBuilding): Boolean = city.inventory != null || city.autonomy?.paused == false
    override fun hasBudget(city: Settlement, worker: CivWorker, building: CivBuilding, current: CivWorldWork?): Boolean =
        if (current != null) context.spotChecksRemaining > 0 && context.spotRaysRemaining > 0
        else context.discoveryBudget.forestUnits > 0 && (context.discoveryBudget.columns > 0 || hasPending(worker.id) ||
            approaches.rejectedWorkSpots[worker.id]?.pending != null || city.forestryJobs?.containsKey(building.id.toString()) == true)
    override fun inspectCurrent(city: Settlement, worker: CivWorker, building: CivBuilding, world: World,
        work: CivWorldWork): CivWorksiteDiscovery? {
        when (approachAccessible(city, building, world, work)) {
            null -> return CivWorksiteDiscovery.Pending
            false -> if (!approaches.rejectStanding(city, worker, work)) approaches.retireAction(worker.id)
            true -> Unit
        }
        return null
    }
    override fun recoverRejected(city: Settlement, worker: CivWorker, building: CivBuilding, world: World,
        pending: CivWorkCached): CivWorldWork? = approaches.retryForestApproach(city, worker, building, world, pending)
    override fun propose(city: Settlement, worker: CivWorker, building: CivBuilding, world: World,
        current: CivWorldWork?, order: CivProductionOrder?): CivWorksiteDiscovery {
        if (current != null && !CivsForestry.care(current)) return CivWorksiteDiscovery.Retained
        return result(toolWork(city, worker, building, world, current)
            ?: plan(city, worker, building, world, harvestOnly = current != null, order = order), current)
    }
    override fun continuePaidWork(city: Settlement, worker: CivWorker, building: CivBuilding, world: World): CivWorldWork? =
        city.forestryJobs?.get(building.id.toString())?.takeIf { searchEligible(city, worker, building) }
            ?.let { forestBatch(city, worker, building, world, it) }
    override fun searchEligible(city: Settlement, worker: CivWorker, building: CivBuilding): Boolean =
        CivsAutonomy.legacyStock(city) || CivsEquipment.slots(worker)[4]?.material?.endsWith(toolSuffix) == true
    override fun validatePlan(city: Settlement, worker: CivWorker, building: CivBuilding, world: World, work: CivWorldWork) {
        if (work.forestry != null || work.changes.isNotEmpty()) {
            try { CivsForestry.validateWork(city, work) { point ->
                context.read(city, building, world, point, allowOwn = false)?.blockData?.asString
            } } catch (_: IllegalArgumentException) { throw CivsRejection("stale-worksite") }
            if (work.forestry == null || city.forestryJobs?.get(building.id.toString()) == null) {
                val roots = work.forestry?.job?.roots ?: if (CivsForestry.care(work))
                    careRoots(city, building, world, requireNotNull(work.focus), requireNotNull(CivsForestry.workTimber(work)))
                        ?: throw CivsRejection("stale-worksite") else CivsForestry.plantingRoots(work)
                val paths = context.protectedForestryPaths(city)
                val clear = if (work.forestry != null || CivsForestry.care(work)) CivsForestry.rootsClear(city, roots, paths)
                    else CivsForestry.plantingClear(city, roots, paths)
                requireCivs(clear, "stale-worksite")
            }
        }
        if (work.remoteWork || CivsForestry.care(work))
            requireCivs(approaches.workAccessible(city, building, world, work) == true, "stale-worksite")
    }
    override fun validateNativeProof(city: Settlement, worker: CivWorker, building: CivBuilding, world: World, work: CivWorldWork) {
        val timber = work.forestry?.job?.timber ?: return
        for (cell in work.changes) {
            if (CivsForestry.material(cell.before) != timber) continue
            val p = cell.position
            // Inspect the backing relationship only. The neighboring tile is never a work target.
            requireCivs(civsNestSides.none { (dx, dz) ->
                val x = p.x + dx
                val z = p.z + dz
                if (!world.isChunkLoaded(x shr 4, z shr 4)) return@none false
                val side = world.getBlockAt(x, p.y, z)
                val material = side.type
                (material == Material.BEE_NEST || material == Material.BEEHIVE) &&
                    civsNestBackedBy(material, side.blockData, dx, dz)
            }, "stale-worksite")
        }
    }
    override fun invalidate(workerId: UUID, building: CivBuilding?, completedWork: CivWorldWork?, hadCached: Boolean) { invalidate(workerId) }
    override fun completed(workerId: UUID, building: CivBuilding, work: CivWorldWork) { completed(workerId, work) }
    override fun changed(workerId: UUID, building: CivBuilding, point: CivPosition) { changed(workerId, point) }
    override fun protectionChanged(workerId: UUID, building: CivBuilding?, affected: (CivPosition, Int) -> Boolean) { protectionChanged(workerId, affected) }
    override fun forget(workerId: UUID, building: CivBuilding?, buildingStillUsed: Boolean) { forget(workerId) }
    override fun retain(workerIds: Set<UUID>, buildingIds: Set<UUID>) {
        retain(workerIds)
        discoveryTurns.keys.retainAll(buildingIds)
    }
    override fun containsChunk(workerId: UUID, building: CivBuilding, chunk: Pair<Int, Int>): Boolean = containsChunk(workerId, chunk)

    private val budget = context.discoveryBudget
    private var spotSearchPending = false
    private class ForestScan(val building: CivBuilding, val scan: CivsForestry.Scan, val roots: List<CivPosition>) {
        val geometry by lazy(LazyThreadSafetyMode.NONE) { scan.job(roots) }
    }
    private val forestScans = hashMapOf<UUID, ForestScan>()
    private data class ForestPlant(val building: CivBuilding, val roots: List<CivPosition>, val timber: String, var next: Int = 0,
        val hints: List<CivPosition> = emptyList(), var hintNext: Int = 0) {
        fun reset() { next = 0; hintNext = 0 }
    }
    private val forestPlants = hashMapOf<UUID, ForestPlant>()
    private data class ForestRetry(val atTick: Long, val planting: Boolean)
    private data class ForestSearch(val building: CivBuilding, var timber: String, var saplings: Long, val columns: List<CivPosition>,
        var next: Int = 0, var y: Int? = null, var surface: Int? = null, var refresh: Int = 0,
        var column: CivPosition? = null, var scanningDirty: Boolean = false,
        val care: MutableSet<CivPosition> = linkedSetOf(), val planting: MutableSet<CivPosition> = linkedSetOf(),
        val mature: MutableSet<CivPosition> = linkedSetOf(), val unsuitable: MutableSet<CivPosition> = linkedSetOf(),
        val treeColumns: MutableSet<CivPosition> = linkedSetOf(),
        val unfunded: MutableMap<CivPosition, Pair<String, Long>> = linkedMapOf(), val unplantable: MutableSet<CivPosition> = linkedSetOf(),
        val dirty: MutableSet<CivPosition> = linkedSetOf(), val retryRoots: MutableMap<CivPosition, ForestRetry> = linkedMapOf(),
        var retryAt: Long? = null, var plantNext: Boolean = false,
        var plantingRefusals: Long = 0, val plantingReasons: MutableMap<String, Long> = linkedMapOf(),
        var lastPlantingCandidate: CivPosition? = null, var lastPlantingPoint: CivPosition? = null,
        var lastPlantingReasons: List<String> = emptyList(), var lastPlantingNeighbour: String? = null,
        var availableSaplings: Map<String, Long> = emptyMap()) {
        val byColumn = Long2ObjectOpenHashMap<CivPosition>(columns.size).also { index ->
            for (column in columns) index.put(civsTerrainKey(column.x, column.z), column)
        }
        val chunks = columns.mapTo(hashSetOf()) { (it.x shr 4) to (it.z shr 4) }
        fun remember(points: MutableSet<CivPosition>, point: CivPosition) {
            points += point
            if (points.size > columns.size) points.remove(points.first())
        }
        fun retry(point: CivPosition, planting: Boolean = false) {
            retryRoots[point] = ForestRetry(Bukkit.getCurrentTick().toLong() + 100, planting)
            if (retryRoots.size > columns.size) retryRoots.remove(retryRoots.keys.first())
        }
        fun refused(candidate: CivPosition, reasons: List<String>, point: CivPosition = candidate, neighbour: String? = null) {
            plantingRefusals++
            reasons.forEach { plantingReasons[it] = (plantingReasons[it] ?: 0) + 1 }
            lastPlantingCandidate = candidate; lastPlantingPoint = point
            lastPlantingReasons = reasons; lastPlantingNeighbour = neighbour
        }
    }
    private val forestSearches = hashMapOf<UUID, ForestSearch>()
    private data class DiscoveryTurn(val workerId: UUID, val cycle: Long, var emptyAdmissions: Int = 0)
    private val discoveryTurns = hashMapOf<UUID, DiscoveryTurn>()

    fun workerIds(): Set<UUID> = forestSearches.keys + forestScans.keys + forestPlants.keys
    fun building(workerId: UUID): CivBuilding? = forestSearches[workerId]?.building ?:
        forestScans[workerId]?.building ?: forestPlants[workerId]?.building
    fun containsChunk(workerId: UUID, chunk: Pair<Int, Int>): Boolean = chunk in forestSearches[workerId]?.chunks.orEmpty()
    fun hasPending(workerId: UUID): Boolean = forestScans[workerId] != null || forestPlants[workerId] != null
    fun scanRoot(workerId: UUID): CivPosition? = forestScans[workerId]?.scan?.root

    fun invalidate(workerId: UUID) { forestScans.remove(workerId); forestPlants.remove(workerId) }
    fun completed(workerId: UUID, work: CivWorldWork) {
        forestSearches[workerId]?.let { search ->
            search.plantNext = work.status != "planting-tree"
            work.forestry?.job?.roots?.forEach { search.mature.remove(it) }
        }
    }
    fun forget(workerId: UUID) {
        forestSearches.remove(workerId)
        invalidate(workerId)
        discoveryTurns.values.removeIf { it.workerId == workerId }
    }

    fun retain(workerIds: Set<UUID>) {
        forestScans.keys.retainAll(workerIds); forestPlants.keys.retainAll(workerIds); forestSearches.keys.retainAll(workerIds)
        discoveryTurns.values.removeIf { it.workerId !in workerIds }
    }
    fun approachReopened(workerId: UUID, focus: CivPosition) {
        forestSearches[workerId]?.let { search ->
            search.byColumn[civsTerrainKey(focus.x, focus.z)]?.let { search.dirty += it }
            search.retryAt = null
        }
    }
    fun changed(workerId: UUID, point: CivPosition) {
        forestSearches[workerId]?.let { search ->
            search.byColumn[civsTerrainKey(point.x, point.z)]?.let { column ->
                search.dirty += column
                search.treeColumns.remove(column)
            }
            fun nearby(root: CivPosition) = kotlin.math.abs(root.x - point.x) <= CivsForestry.MAX_RADIUS &&
                kotlin.math.abs(root.z - point.z) <= CivsForestry.MAX_RADIUS &&
                point.y in root.y - 1..root.y + CivsForestry.MAX_HEIGHT
            fun removeNearby(points: MutableSet<CivPosition>) {
                if (points.isEmpty()) return
                val iterator = points.iterator()
                while (iterator.hasNext()) if (nearby(iterator.next())) iterator.remove()
            }
            removeNearby(search.unsuitable)
            removeNearby(search.retryRoots.keys)
            removeNearby(search.unplantable)
            removeNearby(search.unfunded.keys)
            forestScans[workerId]?.takeIf { nearby(it.scan.root) }?.let { forestScans.remove(workerId) }
            forestPlants[workerId]?.takeIf { it.roots.any(::nearby) }?.reset()
        }
    }
    fun protectionChanged(workerId: UUID, affected: (CivPosition, Int) -> Boolean) {
        forestSearches[workerId]?.let { search ->
            search.columns.filterTo(search.dirty) { affected(it, 0) }
            search.retryRoots.keys.removeIf { affected(it, CivsForestry.MAX_RADIUS) }
            listOf(search.unsuitable, search.unplantable, search.unfunded.keys).forEach { points ->
                points.removeIf { affected(it, CivsForestry.MAX_RADIUS) }
            }
            forestScans[workerId]?.takeIf { affected(it.scan.root, CivsForestry.MAX_RADIUS) }?.let { forestScans.remove(workerId) }
            forestPlants[workerId]?.takeIf { it.roots.any { root -> affected(root, CivsForestry.MAX_RADIUS) } }?.reset()
        }
    }

    /** Owner observations only: no native reads, budget debit or expiry. */
    fun debug(id: UUID): Map<String, Any?> {
        fun point(p: CivPosition?) = p?.let { "${it.x},${it.y},${it.z}" }
        return mapOf(
                "forestSearch" to forestSearches[id]?.let { mapOf("building" to it.building.id.toString(),
                    "column" to it.next, "columns" to it.columns.size, "refreshColumn" to it.refresh,
                    "dirtyColumns" to it.dirty.size, "mature" to it.mature.size,
                    "observedTreeColumns" to it.treeColumns.size,
                    "unsuitable" to it.unsuitable.size, "unplantable" to it.unplantable.size, "retryRoots" to it.retryRoots.size, "y" to it.y, "surface" to it.surface, "saplings" to it.saplings,
                    "care" to it.care.size, "planting" to it.planting.size, "retryAtTick" to it.retryAt) },
                "plantingRejections" to forestSearches[id]?.let { mapOf("scope" to "retained-zone-search",
                    "total" to it.plantingRefusals, "reasons" to it.plantingReasons.toMap(),
                    "last" to it.lastPlantingCandidate?.let { candidate -> mapOf("candidate" to point(candidate),
                        "point" to point(it.lastPlantingPoint), "reasons" to it.lastPlantingReasons,
                        "neighbourTimber" to it.lastPlantingNeighbour) }) },
                "forestScan" to forestScans[id]?.let { mapOf("building" to it.building.id.toString(),
                    "root" to point(it.scan.root), "roots" to it.roots.size, "phase" to it.scan.phase,
                    "examined" to it.scan.examined, "pending" to it.scan.pending, "cells" to it.scan.size,
                    "groundedRoots" to it.scan.groundedRoots, "retainedCrownReason" to it.scan.retainedCrownReason,
                    "failureReason" to it.scan.failureReason, "failurePoint" to point(it.scan.failurePoint)) },
                "forestPlant" to forestPlants[id]?.let { mapOf("building" to it.building.id.toString(),
                    "roots" to it.roots.map(::point), "timber" to it.timber, "checkedColumns" to it.next,
                    "checkedHints" to it.hintNext, "hintColumns" to it.hints.size) })
    }

    fun plan(city: Settlement, worker: CivWorker, building: CivBuilding, world: World,
        harvestOnly: Boolean, order: CivProductionOrder?): CivWorldWork? {
        spotSearchPending = false
        val paid = city.forestryJobs?.get(building.id.toString())
        if (!searchEligible(city, worker, building)) {
            if (paid == null && discoveryTurns[building.id]?.workerId == worker.id) retireDiscovery(building, worker.id)
            return null
        }
        if (paid != null) return forestBatch(city, worker, building, world, paid)
        if (!takeDiscoveryTurn(city, worker, building)) return blocked(worker, "waiting")
        val paths = context.protectedForestryPaths(city)
        val timber = CivsForestry.plantingTimber(building, order)
        val sapling = CivsForestry.sapling(timber)
        val availableSaplings = if (!CivsAutonomy.legacyStock(city))
            CivsEquipment.available(worker, context.stock(city, building.id)).filterKeys { it.endsWith("_SAPLING") } else emptyMap()
        val supplies = if (!CivsAutonomy.legacyStock(city)) availableSaplings[sapling] ?: 0L else forestSupply(city, worker, building, sapling)
        val deferred = approaches.deferredRoots(worker, building)
        val feet = context.residentFeet(worker.id)?.takeIf { it.world == world }
        val search = forestSearches[worker.id]?.takeIf { it.building == building }
            ?: run {
                val layout = CivsWorksiteLayouts.site(building)?.getAsJsonObject("forester") ?: return null
                val box = layout.getAsJsonObject("searchBounds")
                val min = CivsWorksiteLayouts.vector(box["min"])
                val max = CivsWorksiteLayouts.vector(box["max"])
                val columns = (min.z..max.z).flatMap { z -> (min.x..max.x).map { x ->
                    CivsWorksiteLayouts.point(building, CivPosition(x, 0, z))
                } }
                ForestSearch(building, timber, supplies, if (feet == null) columns else columns.sortedBy {
                    val dx = it.x + .5 - feet.x; val dz = it.z + .5 - feet.z
                    dx * dx + dz * dz
                })
            }.also { forestSearches[worker.id] = it }
        if (feet != null) approaches.refreshForestApproaches(worker.id, feet, deferred)
        val speciesChanged = search.timber != timber
        if (speciesChanged) {
            search.timber = timber
            search.care.clear()
            search.planting += search.unplantable
            search.unplantable.clear()
            search.retryRoots.entries.removeIf { it.value.planting }
            forestPlants.remove(worker.id)?.let { search.planting += it.roots.first() }
        }
        if (speciesChanged || search.saplings != supplies || search.availableSaplings != availableSaplings) {
            search.saplings = supplies
            search.availableSaplings = availableSaplings
            search.unfunded.clear()
            search.retryAt = null
        }
        forestScans[worker.id]?.takeIf { it.building == building }?.let { scan ->
            if (order?.allows(scan.scan.timber) != false)
                return finishForestScan(city, worker, building, world, scan)
            forestScans.remove(worker.id) // No first receipt exists yet; another needed species may still be admitted.
        }
        forestPlants[worker.id]?.takeIf { it.building == building &&
            supplies >= it.roots.size }?.let { plant ->
            val result = finishForestPlant(city, worker, building, world, plant, paths)
            if (result != null || forestPlants[worker.id] != null || spotSearchPending || !forestBudget()) return result
        }
        // Permission/operation-lock release has no native geometry event. Revisit one
        // unavailable root after a short pause; retain the rest of the zone and its cursor.
        search.retryRoots.entries.firstOrNull { it.value.atTick <= Bukkit.getCurrentTick().toLong() }?.let { (point, retry) ->
            search.retryRoots.remove(point)
            if (retry.planting) search.planting += point else search.mature += point
        }
        fun matureCandidate(point: CivPosition): CivWorldWork? {
            if (point in deferred || point in search.unsuitable || point in search.unfunded || point in search.retryRoots ||
                CivsForestry.rootClaimed(city, building.id, point)) return null
            if (!forestBudget()) return null
            val base = forestRead(city, building, world, point)
            val below = forestRead(city, building, world, point.copy(y = point.y - 1))
            if (!forestBudget()) return null
            if (base == null || below == null) { search.retry(point); return null }
            if (!CivsForestry.supportedTimber(base.type.name) || below.type.name !in CivsForestry.soils) {
                search.mature.remove(point); return null
            }
            val treeTimber = base.type.name
            if (order?.allows(treeTimber) == false) return null
            val roots = if (CivsForestry.large(treeTimber)) forestPlot(city, building, world, point, Material.valueOf(treeTimber), budgeted = true)
                ?: if (treeTimber == "DARK_OAK_LOG") emptyList() else listOf(point) else listOf(point)
            if (!forestBudget()) return null
            if (roots.isEmpty() || !CivsForestry.rootsClear(city, roots, paths)) {
                search.remember(search.unsuitable, point); return null
            }
            val scan = ForestScan(building, CivsForestry.Scan(point, treeTimber, roots) { p ->
                civsAnyProtectedBuilding(city) { protectedTreeCell(it, p) }
            }, roots)
            // A new native scan supersedes the batch and rays captured for an earlier tree at this root.
            approaches.workSpots.remove(worker.id)
            forestScans[worker.id] = scan
            return finishForestScan(city, worker, building, world, scan)
        }
        fun plant(early: Boolean = false): CivWorldWork? {
            val candidates = search.planting.asSequence().filterNot { it in deferred || it in search.unplantable || it in search.retryRoots }
            // After full coverage use stable ranks to scatter planting sites across the field.
            val points = if (early) candidates.take(1).toList() else candidates.sortedBy { plantingRank(building.id, it) }.toList()
            for (point in points) {
                if (!forestBudget()) return blocked(worker, "searching-work")
                val roots = if (CivsForestry.large(timber)) forestPlot(city, building, world, point, Material.AIR, budgeted = true)
                    else listOf(point)
                if (!forestBudget()) return blocked(worker, "searching-work")
                if (roots == null || !CivsForestry.plantingClear(city, roots, paths)) {
                    search.refused(point, if (roots == null) listOf("planting-plot") else plantingCrownReasons(city, roots, timber, paths))
                    search.planting.remove(point); continue
                }
                if (forestSupply(city, worker, building, sapling) < roots.size)
                    return blocked(worker, "waiting-saplings", sapling, roots.size.toLong())
                search.planting.remove(point)
                val area = CivsForestry.plantingBounds(roots)
                val hints = search.treeColumns.filter { it.x in area.min.x..area.max.x && it.z in area.min.z..area.max.z }
                val pending = ForestPlant(building, roots, timber, hints = hints)
                forestPlants[worker.id] = pending
                val result = finishForestPlant(city, worker, building, world, pending, paths)
                if (result != null || forestPlants[worker.id] != null || spotSearchPending || !forestBudget()) return result
            }
            return null
        }
        // The initial sweep gives existing trees priority. Once covered, alternate an
        // available planting action with harvest/care so natural growth cannot starve it.
        val kit = if (CivsForestry.large(timber)) 4L else 1L
        val plantingTurn = search.next == search.columns.size && search.plantNext && search.planting.isNotEmpty() &&
            supplies >= kit && !harvestOnly
        if (!plantingTurn) for (point in search.mature.toList()) {
            val result = matureCandidate(point)
            if (result != null || forestScans[worker.id] != null || spotSearchPending || !forestBudget()) return result
        }
        // A row awaiting exact timber can use one already observed plot before the rest of the zone is surveyed.
        val row = city.construction
        if (!harvestOnly && search.next < search.columns.size && search.planting.isNotEmpty() && supplies >= kit &&
            order?.material == timber && !order.anyTimber && row?.phase == ConstructionPhase.WAITING_MATERIALS &&
            row.payment?.reservedBatch == null && (row.payment?.awaiting?.get(timber) ?: 0L) > 0L) {
            val result = plant(early = true)
            if (result != null || forestPlants[worker.id] != null || spotSearchPending || !forestBudget()) return result
        }
        // Keep one resumable column and a rolling refresh cursor. Completed coverage,
        // known roots and safe-site candidates survive receipts, inventory and cycles.
        while (budget.columns > 0) {
            if (!forestBudget()) return blocked(worker, "searching-work")
            budget.columns--
            val column = search.column ?: (search.dirty.firstOrNull() ?: search.columns[
                if (search.next < search.columns.size) search.next else search.refresh]).also {
                search.column = it; search.scanningDirty = it in search.dirty
                search.care.removeIf { p -> p.x == it.x && p.z == it.z }
                search.planting.removeIf { p -> p.x == it.x && p.z == it.z }
                search.mature.removeIf { p -> p.x == it.x && p.z == it.z }
                search.treeColumns.remove(it)
            }
            fun nextColumn() {
                if (search.scanningDirty) search.dirty.remove(column)
                else if (search.next < search.columns.size) search.next++
                else search.refresh = (search.refresh + 1) % search.columns.size
                search.column = null; search.y = null; search.surface = null
            }
            if (!world.isChunkLoaded(column.x shr 4, column.z shr 4) || CivsForestry.blockedColumn(city, column.x, column.z, paths)) {
                nextColumn(); continue
            }
            val surface = search.surface ?: world.getHighestBlockYAt(column.x, column.z, HeightMap.WORLD_SURFACE)
                .also { search.surface = it }
            for (y in (search.y ?: building.anchor.y - 4)..minOf(surface, building.anchor.y + 5)) {
                if (!forestBudget()) return blocked(worker, "searching-work")
                val base = forestRead(city, building, world, column.copy(y = y))
                search.y = y + 1
                val type = base?.type?.name ?: continue
                if (type.endsWith("_SAPLING") || type.endsWith("_LOG") || type.endsWith("_WOOD"))
                    search.treeColumns += column
                if (type == sapling && base.blockData.asString == CivsForestry.saplingState(sapling)) search.care += position(base)
                if (!CivsForestry.supportedTimber(type)) continue
                val below = forestRead(city, building, world, column.copy(y = y - 1))
                if (!forestBudget()) { search.y = y; return blocked(worker, "searching-work") }
                if (below?.type?.name !in CivsForestry.soils) continue
                val point = position(base)
                search.mature += point
                if (!plantingTurn) {
                    val result = matureCandidate(point)
                    if (result != null || forestScans[worker.id] != null || spotSearchPending || !forestBudget()) return result
                }
            }
            if (!forestBudget()) return blocked(worker, "searching-work")
            var ground = forestRead(city, building, world, column.copy(y = surface))
            var planting = forestRead(city, building, world, column.copy(y = surface + 1))
            // WORLD_SURFACE sees grass; the planting receipt owns its exact replacement, including both tall halves.
            if (ground?.blockData?.asString == "minecraft:tall_grass[half=upper]") {
                planting = forestRead(city, building, world, column.copy(y = surface - 1))
                    ?.takeIf { it.blockData.asString == "minecraft:tall_grass[half=lower]" }
                ground = forestRead(city, building, world, column.copy(y = surface - 2))
            } else if (ground?.type == Material.SHORT_GRASS) {
                planting = ground
                ground = forestRead(city, building, world, column.copy(y = surface - 1))
            }
            if (!forestBudget()) return blocked(worker, "searching-work")
            nextColumn()
            if (plantingSoil(city, ground) && ground?.type != Material.COARSE_DIRT &&
                planting?.blockData?.asString?.let(CivsForestry::plantingRootState) == true)
                search.planting += position(planting)
            // Do not spend a second full sweep before using the retained candidates.
            if (search.next == search.columns.size && !harvestOnly) break
        }
        if (search.next < search.columns.size) return blocked(worker, "searching-work")
        if (harvestOnly) return null
        if (plantingTurn) {
            val result = plant()
            if (result != null || forestPlants[worker.id] != null || spotSearchPending || !forestBudget()) return result
            search.plantNext = false
        }
        for (point in search.care.toList()) {
            if (!forestBudget()) return blocked(worker, "searching-work")
            if (point in deferred) continue
            val roots = careRoots(city, building, world, point, timber, budgeted = true)
            if (!forestBudget()) return blocked(worker, "searching-work")
            if (roots == null || roots.any { CivsForestry.rootClaimed(city, building.id, it) } ||
                !CivsForestry.rootsClear(city, roots, paths)) { search.care.remove(point); continue }
            val saplingBlock = forestRead(city, building, world, point)
            if (!forestBudget()) return blocked(worker, "searching-work")
            if (saplingBlock?.blockData?.asString != CivsForestry.saplingState(sapling)) { search.care.remove(point); continue }
            val standing = beside(city, worker, building, world, point)
            if (standing == null) {
                if (spotSearchPending) return null
                search.care.remove(point); continue
            }
            search.care.remove(point)
            return work(worker, building, standing, listOf(change(saplingBlock, CivsForestry.saplingState(sapling, 1))),
                status = "watering", duration = 4_000, focus = point)
        }
        val planted = plant()
        if (planted != null || forestPlants[worker.id] != null || spotSearchPending || !forestBudget()) return planted
        if (deferred.isNotEmpty()) {
            search.retryAt = Bukkit.getCurrentTick().toLong() + 100
            return blocked(worker, "worksite-no-access", point = deferred.first(), reason = "approaches-exhausted")
        }
        search.unfunded.values.firstOrNull()?.let { (material, amount) ->
            return blocked(worker, "waiting-saplings", material, amount)
        }
        if (search.retryRoots.isNotEmpty()) return blocked(worker, "searching-work", point = search.retryRoots.keys.first(),
            reason = "tree-observation-pending")
        if (context.currentNeed(city, worker)?.status == "searching-work") return blocked(worker, "waiting-growth")
        return null
    }

    private fun takeDiscoveryTurn(city: Settlement, worker: CivWorker, building: CivBuilding): Boolean {
        fun continuing(candidate: CivWorker) = context.plan(city, candidate)?.let(::citizenWorkFocus) != null ||
            approaches.rejectedWorkSpots[candidate.id]?.pending?.let { context.cachedMatches(city, candidate, building, it) } == true

        val ordered = context.ordersApply(city, building)
        fun eligible(candidate: CivWorker) = candidate.assignment == building.id && searchEligible(city, candidate, building) &&
            (!ordered || candidate.id == worker.id || continuing(candidate) || context.order(city, candidate, building) != null)

        val turn = discoveryTurns.getOrPut(building.id) { DiscoveryTurn(worker.id, worker.completedCycles) }
        val owner = city.workers.firstOrNull { it.id == turn.workerId && eligible(it) }
        if (owner == null) {
            retireDiscovery(building, turn.workerId)
            discoveryTurns[building.id] = DiscoveryTurn(worker.id, worker.completedCycles, emptyAdmissions = 1)
            return true
        }
        val active = hasPending(owner.id) || continuing(owner) ||
            approaches.workSpots[owner.id]?.target?.let { it in forestSearches[owner.id]?.care.orEmpty() } == true
        if (active || turn.cycle == owner.completedCycles && turn.emptyAdmissions < FOREST_TURN_ADMISSIONS) {
            if (owner.id != worker.id) return false
            if (!active) turn.emptyAdmissions++
            return true
        }
        // Keep each worker's bounded zone observations for their next turn. A real candidate owns its exact cursor.
        val roster = city.workers.filter(::eligible)
        val next = roster[(roster.indexOf(owner) + 1) % roster.size]
        val admitted = next.id == worker.id
        discoveryTurns[building.id] = DiscoveryTurn(next.id, next.completedCycles, if (admitted) 1 else 0)
        return admitted
    }

    private fun retireDiscovery(building: CivBuilding, workerId: UUID) {
        discoveryTurns.remove(building.id)
        invalidate(workerId)
        approaches.workSpots.remove(workerId)
        approaches.rejectedWorkSpots.remove(workerId)
        // An independent equipment pickup is still useful while the mill's other worker searches.
        val work = context.cached[workerId]?.work
        if (work?.buildingId == building.id && citizenWorkFocus(work) != null) approaches.retireAction(workerId)
    }

    private fun plantingRank(building: UUID, point: CivPosition): Long {
        var value = building.mostSignificantBits xor building.leastSignificantBits xor (point.x.toLong() shl 32) xor point.z.toLong()
        value = (value xor (value ushr 33)) * -49064778989728563L
        value = (value xor (value ushr 33)) * -4265267296055464877L
        return value xor (value ushr 33)
    }

    private fun forestBudget(): Boolean = budget.forestAvailable()

    private fun forestRead(city: Settlement, building: CivBuilding, world: World, point: CivPosition): Block? {
        if (!forestBudget()) return null
        budget.forestUnits--
        return read(city, building, world, point)
    }

    fun careRoots(city: Settlement, building: CivBuilding, world: World, focus: CivPosition,
        timber: String, budgeted: Boolean = false): List<CivPosition>? {
        val sapling = CivsForestry.sapling(timber)
        fun at(point: CivPosition) = if (budgeted) forestRead(city, building, world, point)
            else read(city, building, world, point)
        if (at(focus)?.blockData?.asString != CivsForestry.saplingState(sapling)) return null
        return if (CivsForestry.large(timber)) forestPlot(city, building, world, focus, Material.valueOf(sapling), budgeted)
        else listOf(focus).takeIf { at(focus.copy(y = focus.y - 1))?.type?.name in CivsForestry.soils }
    }

    private fun forestSupply(city: Settlement, worker: CivWorker, building: CivBuilding, material: String): Long =
        if (CivsAutonomy.legacyStock(city)) if (city.stock.wood > 0 || building.id.toString() !in city.forestrySeeded.orEmpty()) 4L else 0L
        else CivsEquipment.available(worker, context.stock(city, building.id))[material] ?: 0

    private fun plantingSoil(city: Settlement, block: Block?): Boolean = block?.type?.name in CivsForestry.soils ||
        city.inventory != null && block?.blockData?.asString in CivsForestry.soilPreparationStates

    private fun finishForestScan(city: Settlement, worker: CivWorker, building: CivBuilding, world: World,
        pending: ForestScan): CivWorldWork? {
        while (!pending.scan.complete && !pending.scan.failed && forestBudget()) {
            budget.forestUnits -= pending.scan.advance(1) { point ->
                read(city, building, world, point)?.blockData?.asString
            }
        }
        if (!pending.scan.complete && !pending.scan.failed) return blocked(worker, "searching-work")
        // Only connected, separately grounded trunks prove a surviving neighbour.
        // Shared foliage can also touch a placed log and is not a thinning witness.
        // Harvest and planting are independent jobs. Missing a replacement kit must not strand a mature tree.
        val thinning = pending.scan.retainedCrownReason == "shared-trunks" || !CivsAutonomy.legacyStock(city) &&
            forestSupply(city, worker, building, pending.scan.timber.removeSuffix("_LOG") + "_SAPLING") < pending.roots.size
        val job = pending.geometry?.copy(thinning = thinning,
            seedDeferred = !thinning && CivsAutonomy.legacyStock(city) && city.stock.wood == 0L)
        if (job == null || !CivsForestry.claimClear(city, building.id, job)) {
            forestScans.remove(worker.id)
            forestSearches[worker.id]?.let { search ->
                // Only observed structural failures survive until geometry changes.
                // Missing reads and a competing tree receipt can become available with no block event.
                if (pending.scan.failureReason in setOf("tree-root-changed", "tree-no-natural-crown", "tree-trunk-bounds",
                        "tree-trunk-too-large", "tree-state-limit")) search.remember(search.unsuitable, pending.scan.root)
                else search.retry(pending.scan.root)
            }
            return blocked(worker, "searching-work", point = pending.scan.failurePoint ?: pending.scan.root,
                reason = if (job == null) pending.scan.failureReason ?: "tree-scan-incomplete" else "tree-already-claimed")
        }
        val work = forestBatch(city, worker, building, world, job)
        val status = context.currentNeed(city, worker)?.status
        if (work != null || !spotSearchPending && status in
            setOf("worksite-no-access", "worksite-obstacle", "worksite-protected", "waiting-saplings")) {
            forestScans.remove(worker.id)
            if (work == null && status == "waiting-saplings") forestSearches[worker.id]?.let { search ->
                search.unfunded[job.root] = job.sapling to job.roots.size.toLong()
                if (search.unfunded.size > search.columns.size) search.unfunded.remove(search.unfunded.keys.first())
            }
            else if (work == null && status == "worksite-no-access") {
                approaches.deferForestRoot(worker, building, job.root)
            }
        }
        return work
    }

    private fun finishForestPlant(city: Settlement, worker: CivWorker, building: CivBuilding, world: World,
        pending: ForestPlant, paths: Set<Pair<Int, Int>>): CivWorldWork? {
        fun unavailable(temporary: Boolean = false, reasons: List<String> = listOf("unavailable-block"),
            point: CivPosition = pending.roots.first(), neighbour: String? = null): CivWorldWork? {
            forestSearches[worker.id]?.let { search ->
                search.refused(pending.roots.first(), reasons, point, neighbour)
                // One refused plot used its planting turn; let already observed trees run next.
                search.plantNext = false
                if (temporary) search.retry(pending.roots.first(), planting = true)
                else search.remember(search.unplantable, pending.roots.first())
            }
            forestPlants.remove(worker.id)
            return null
        }
        val crown = CivsForestry.plantingBounds(pending.roots)
        val bounds = crown
        val width = bounds.max.x - bounds.min.x + 1
        val count = width * (bounds.max.z - bounds.min.z + 1)
        if (!CivsForestry.plantingClear(city, pending.roots, paths)) {
            return unavailable(reasons = plantingCrownReasons(city, pending.roots, pending.timber, paths))
        }
        var temporary = false
        var reasons = listOf<String>()
        var refusedPoint = pending.roots.first()
        var neighbour: String? = null
        fun inspect(point: CivPosition): Boolean {
            val inCrown = point.x in crown.min.x..crown.max.x && point.z in crown.min.z..crown.max.z
            if (!world.isChunkLoaded(point.x shr 4, point.z shr 4)) {
                temporary = inCrown
                reasons = listOf("unloaded-chunk"); refusedPoint = point; neighbour = null
                return !inCrown
            }
            budget.forestUnits -= 3
            val top = world.getHighestBlockYAt(point.x, point.z, HeightMap.MOTION_BLOCKING_NO_LEAVES)
            // Neighbouring village cells are observations, never mutation authority.
            // Keep native locks/Lands checks and do not mistake a building's timber for a tree.
            val villageColumn = pending.roots.none { it.x == point.x && it.z == point.z } &&
                civsAnyProtectedBuilding(city) { point.x in it.bounds.min.x..it.bounds.max.x &&
                    point.z in it.bounds.min.z..it.bounds.max.z }
            val block = read(city, building, world, point.copy(y = top), observeBuilding = villageColumn)
            val above = read(city, building, world, point.copy(y = top + 1), observeBuilding = villageColumn)
            val timber = when {
                above?.type?.name?.endsWith("_SAPLING") == true -> above.type.name.removeSuffix("_SAPLING") + "_LOG"
                villageColumn -> null
                block?.type?.name?.endsWith("_LOG") == true -> block.type.name.removePrefix("STRIPPED_")
                block?.type?.name?.endsWith("_WOOD") == true -> block.type.name.removePrefix("STRIPPED_").removeSuffix("_WOOD") + "_LOG"
                else -> null
            }
            val crowded = timber != null && inCrown
            forestSearches[worker.id]?.let { search -> search.byColumn[civsTerrainKey(point.x, point.z)]?.let { column ->
                if (timber == null) search.treeColumns.remove(column) else search.treeColumns += column
            } }
            if (inCrown && (block == null || above == null)) {
                temporary = true
                reasons = listOf("unavailable-block"); refusedPoint = point
                return false
            }
            reasons = buildList {
                if (crowded) add("native-neighbour")
                if (inCrown && block?.type in setOf(Material.DIRT_PATH, Material.COARSE_DIRT)) add("native-road-surface")
            }
            refusedPoint = point.copy(y = if (above?.type?.name?.endsWith("_SAPLING") == true) top + 1 else top)
            neighbour = timber
            return reasons.isEmpty()
        }
        // Discovery hints can only reject a plot after the same budgeted native observation.
        // Every accepted plot still passes the complete spacing/road scan below.
        while (pending.hintNext < pending.hints.size && budget.forestUnits >= 3 && forestBudget()) {
            if (!inspect(pending.hints[pending.hintNext])) return unavailable(temporary, reasons, refusedPoint, neighbour)
            pending.hintNext++
        }
        if (pending.hintNext < pending.hints.size) return blocked(worker, "searching-work")
        // Three observations per column find both mature trunks beneath leaves
        // and passable saplings above ground. An overhanging leaf is not a tree root.
        while (pending.next < count && budget.forestUnits >= 3 && forestBudget()) {
            val point = CivPosition(bounds.min.x + pending.next % width, bounds.min.y, bounds.min.z + pending.next / width)
            if (!inspect(point)) return unavailable(temporary, reasons, refusedPoint, neighbour)
            pending.next++
        }
        if (pending.next < count) return blocked(worker, "searching-work")
        val sapling = pending.timber.removeSuffix("_LOG") + "_SAPLING"
        if (forestSupply(city, worker, building, sapling) < pending.roots.size) {
            if (CivsAutonomy.legacyStock(city)) forestPlants.remove(worker.id)
            return blocked(worker, "waiting-saplings", sapling, pending.roots.size.toLong())
        }
        val cleared = mutableListOf<CivPlanBlock>()
        val preparedSoil = mutableListOf<CivPlanBlock>()
        val blocks = pending.roots.map { point ->
            val block = read(city, building, world, point) ?: return unavailable(temporary = true)
            val soil = read(city, building, world, point.copy(y = point.y - 1))
                ?: return unavailable(temporary = true)
            if (!CivsForestry.plantingRootState(block.blockData.asString) || !plantingSoil(city, soil))
                return unavailable(reasons = listOf("planting-root-changed"), point = point)
            if (soil.blockData.asString in CivsForestry.soilPreparationStates) preparedSoil += change(soil, "minecraft:dirt")
            val tall = block.blockData.asString == "minecraft:tall_grass[half=lower]"
            for (height in 1..4) {
                val headroom = read(city, building, world, point.copy(y = point.y + height))
                    ?: return unavailable(temporary = true)
                if (tall && height == 1) {
                    if (headroom.blockData.asString != "minecraft:tall_grass[half=upper]")
                        return unavailable(reasons = listOf("tall-grass-changed"), point = position(headroom))
                    cleared += change(headroom, "minecraft:air")
                    continue
                }
                if (!headroom.type.isAir && headroom.type !in WEEDS && !headroom.type.name.endsWith("_LEAVES"))
                    return unavailable(reasons = listOf("planting-headroom"), point = position(headroom))
            }
            block
        }
        if (preparedSoil.isNotEmpty() && forestSupply(city, worker, building, "DIRT") < preparedSoil.size)
            return blocked(worker, "waiting-materials", "DIRT", preparedSoil.size.toLong())
        val standing = beside(city, worker, building, world, pending.roots.first()) ?: run {
            if (!spotSearchPending) forestPlants.remove(worker.id)
            return null
        }
        forestPlants.remove(worker.id)
        return work(worker, building, standing, preparedSoil + blocks.map { change(it, CivsForestry.saplingState(sapling)) } + cleared,
            mapOf(sapling to pending.roots.size.toLong()) + if (preparedSoil.isEmpty()) emptyMap()
                else mapOf("DIRT" to preparedSoil.size.toLong()), status = "planting-tree", focus = pending.roots.first())
            .let { if (CivsAutonomy.legacyStock(city)) it.copy(equipmentAfter = null) else it }
    }

    /** Diagnostics only: crownClear remains the admission authority; overlapping reasons are counted separately. */
    private fun plantingCrownReasons(city: Settlement, roots: List<CivPosition>, timber: String,
        paths: Set<Pair<Int, Int>>): List<String> {
        val crown = CivsForestry.plantingBounds(roots)
        fun contains(x: Int, z: Int) = x in crown.min.x..crown.max.x && z in crown.min.z..crown.max.z
        val protected = civsProtectedBuildings(city)
        return buildList {
            if (!city.contains(crown.min.x, crown.min.z) || !city.contains(crown.max.x, crown.max.z)) add("crown-boundary")
            if (paths.any { contains(it.first, it.second) }) add("crown-road")
            if (protected.any { building -> roots.any { p -> p.x in building.bounds.min.x..building.bounds.max.x &&
                    p.z in building.bounds.min.z..building.bounds.max.z } }) add("crown-building")
            if (protected.any { building -> roots.any { CivsWorksiteLayouts.isField(building, it.x, it.z) } }) add("crown-field")
        }
    }

    private fun forestBatch(city: Settlement, worker: CivWorker, building: CivBuilding, world: World,
        job: CivForestryJob): CivWorldWork? {
        val existing = city.forestryJobs?.get(building.id.toString())
        if (existing == null && !job.thinning && !CivsAutonomy.legacyStock(city) && forestSupply(city, worker, building, job.sapling) < job.roots.size)
            return blocked(worker, "waiting-saplings", job.sapling, job.roots.size.toLong())
        val standing = beside(city, worker, building, world, job.root,
            capture = { captureForestBatch(city, worker, building, world, job, CivWorkApproach(job.root)) }) ?: return null
        return standing.capturedWork?.copy(standing = standing.standing, remoteWork = standing.remoteWork)
            ?: captureForestBatch(city, worker, building, world, job, standing)
    }

    private fun captureForestBatch(city: Settlement, worker: CivWorker, building: CivBuilding, world: World,
        job: CivForestryJob, standing: CivWorkApproach): CivWorldWork? {
        val existing = city.forestryJobs?.get(building.id.toString())
        if (!forestBudget()) return blocked(worker, "searching-work")
        // ponytail: one existing <=128-cell captured batch owns the rest of this
        // pulse; a second worker must not multiply its atomic native validation.
        budget.forestUnits = 0
        val next = CivsForestry.batchEnd(job)
        val changes = mutableListOf<CivPlanBlock>()
        val outputs = linkedMapOf<String, Long>()
        val matcher = CivsForestry.Matcher(job)
        var logs = 0
        for (code in job.cells.subList(job.next, next)) {
            val point = job.position(code)
            val block = read(city, building, world, point) ?: return blocked(worker, "worksite-protected", point = point)
            if (!block.type.isAir && !matcher.matches(code, block.blockData.asString) { support ->
                    read(city, building, world, support)?.blockData?.asString
                })
                return blocked(worker, "worksite-obstacle", point = point, reason = "tree-cell-changed", blockMaterial = block.type.name)
            if (!block.type.isAir) {
                if (block.type.name == job.timber) logs++
                if (!CivsAutonomy.legacyStock(city)) drops(block, tool(worker)).forEach { (material, amount) -> outputs.merge(material, amount, Math::addExact) }
            }
            val after = if (!job.thinning && point in job.roots) CivsForestry.saplingState(job.sapling) else "minecraft:air"
            if (!block.type.isAir || point in job.roots) changes += change(block, after)
        }
        val progress = CivForestryProgress(job, next, outputs, logs)
        val output = if (!CivsAutonomy.legacyStock(city)) outputs else emptyMap()
        return work(worker, building, standing, changes,
            if (existing == null && !job.seedDeferred && !job.thinning) mapOf(job.sapling to job.roots.size.toLong()) else emptyMap(), output,
            status = "felling-tree", duration = maxOf(if (job.next == 0) 6_000L else 1_000L, logs * 1_000L), focus = job.root)
            .copy(forestry = progress).let { if (CivsAutonomy.legacyStock(city)) it.copy(equipmentAfter = null) else it }
    }

    /** Spruce, jungle and dark oak use four real, supported saplings for native giant variants. */
    private fun forestPlot(city: Settlement, building: CivBuilding, world: World, root: CivPosition, material: Material,
        budgeted: Boolean = false): List<CivPosition>? {
        fun at(point: CivPosition) = if (budgeted) forestRead(city, building, world, point)
            else read(city, building, world, point)
        for (dx in listOf(0, -1)) for (dz in listOf(0, -1)) {
            val cells = (0..1).flatMap { x -> (0..1).map { z -> root.copy(x = root.x + dx + x, z = root.z + dz + z) } }
            if (cells.all { point -> at(point)?.let { if (material == Material.AIR)
                    CivsForestry.plantingRootState(it.blockData.asString) else it.type == material } == true &&
                    at(point.copy(y = point.y - 1)).let { soil -> if (material == Material.AIR) plantingSoil(city, soil)
                        else soil?.type?.name in CivsForestry.soils } }) return cells
        }
        return null
    }

    private fun read(city: Settlement, building: CivBuilding, world: World, point: CivPosition,
        observeBuilding: Boolean = false): Block? = context.read(city, building, world, point, allowOwn = false, observeBuilding = observeBuilding)

    private fun beside(city: Settlement, worker: CivWorker, building: CivBuilding, world: World, point: CivPosition,
        capture: (() -> CivWorldWork?)? = null): CivWorkApproach? = approaches.beside(city, worker, building, world, point, allowOwn = false, capture = capture)
        .also { spotSearchPending = context.spotSearchPending }

    private fun work(worker: CivWorker, building: CivBuilding, approach: CivWorkApproach, changes: List<CivPlanBlock>,
        inputs: Map<String, Long> = emptyMap(), outputs: Map<String, Long> = emptyMap(), status: String,
        duration: Long = 3_000, focus: CivPosition? = null): CivWorldWork =
        context.work(worker, building, approach, changes, inputs, outputs, status, duration, focus = focus)

    private fun blocked(worker: CivWorker, status: String, material: String? = null, amount: Long = 1,
        point: CivPosition? = null, reason: String? = null, blockMaterial: String? = null): CivWorldWork? =
        context.blocked(worker, status, material, amount, point, reason, blockMaterial)

    private fun protectedTreeCell(other: CivBuilding, point: CivPosition): Boolean =
        other.bounds.contains(point.x, point.y, point.z) ||
            CivsWorksiteLayouts.isSoilOrCrop(other, point)
    private fun drops(block: Block, tool: ItemStack): Map<String, Long> = block.getDrops(tool).filter { !it.type.isAir }
        .groupingBy { it.type.name }.fold(0L) { count, item -> count + item.amount }
    private fun tool(worker: CivWorker): ItemStack = CivsEquipment.slots(worker)[4]?.stack() ?: ItemStack(Material.AIR)
    private fun change(block: Block, after: String) = CivPlanBlock(position(block), block.blockData.asString, after)
    private fun position(block: Block) = CivPosition(block.x, block.y, block.z)
    private val WEEDS = setOf(Material.SHORT_GRASS, Material.TALL_GRASS, Material.FERN, Material.LARGE_FERN)
}
