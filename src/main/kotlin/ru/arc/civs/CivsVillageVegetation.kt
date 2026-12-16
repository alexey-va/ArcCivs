package ru.arc.civs

import org.bukkit.Chunk
import org.bukkit.ChunkSnapshot
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.World
import org.bukkit.block.data.Directional
import org.bukkit.entity.LivingEntity
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.paper.chunk.PaperChunkSnapshotCapture
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import kotlin.math.abs

/** The settlement interior, including existing outlying buildings; the surrounding forestry ring stays productive. */
internal fun civsVillageVegetationArea(city: Settlement): CivBox? {
    val autonomy = city.autonomy ?: return null
    val built = civsProtectedBuildings(city).maxOfOrNull { b -> maxOf(
        abs(b.bounds.min.x.toLong() - city.center.x), abs(b.bounds.max.x.toLong() - city.center.x),
        abs(b.bounds.min.z.toLong() - city.center.z), abs(b.bounds.max.z.toLong() - city.center.z)) } ?: 0L
    val half = maxOf(autonomy.plan?.halfWidth ?: 0, autonomy.layoutHalfWidth ?: 0, (built + 2).toInt())
        .coerceAtMost(city.radius)
    return CivBox(city.center.copy(x = city.center.x - half, y = -4096, z = city.center.z - half),
        city.center.copy(x = city.center.x + half, y = 4096, z = city.center.z + half))
}

internal fun civsVillageVegetationColumn(city: Settlement, x: Int, z: Int): Boolean =
    civsVillageVegetationArea(city)?.let { x in it.min.x..it.max.x && z in it.min.z..it.max.z } == true

internal data class CivVegetationCell(val position: CivPosition, val before: String, val log: Boolean, val leaf: Boolean) {
    val unsupportedSnowCandidate: Boolean get() = before.startsWith("minecraft:snow[")
}

internal val civsNestSides = listOf(0 to -1, 0 to 1, -1 to 0, 1 to 0)

internal fun civsNestBackedBy(material: Material, data: org.bukkit.block.data.BlockData, dx: Int, dz: Int): Boolean =
    (material == Material.BEE_NEST || material == Material.BEEHIVE) &&
        (data as? Directional)?.facing?.let { it.modX == dx && it.modZ == dz } == true

internal data class CivVegetationPlanCapture(val plans: List<CivPlacementPlan>, val current: () -> Boolean)

private data class CivVegetationRemnant(val logs: List<CivVegetationCell>, val air: Set<CivPosition>)

private data class CivVegetationSelection(val cells: List<CivVegetationCell>,
    val proofParents: Map<CivPosition, CivPosition>, val stumps: Set<CivPosition> = emptySet(),
    val remnants: Map<CivPosition, CivVegetationRemnant> = emptyMap(),
    val mushrooms: List<CivMushroomHarvest> = emptyList())

/** A bare, upright, unowned root on natural soil; attached timber and supports remain intact. */
internal fun civsVillageVegetationStump(cell: CivVegetationCell, typeAt: (CivPosition) -> Material?): Boolean {
    val material = CivsForestry.material(cell.before)
    if (!cell.log || !material.endsWith("_LOG") || material.startsWith("STRIPPED_") || "axis=y" !in cell.before) return false
    val p = cell.position
    if (typeAt(p.copy(y = p.y - 1))?.name !in CivsForestry.soils ||
        typeAt(p.copy(y = p.y + 1))?.isAir != true || typeAt(p.copy(y = p.y + 2))?.isAir != true) return false
    return (-1..1).all { dx -> (-1..1).all { dz ->
        dx == 0 && dz == 0 || typeAt(p.copy(x = p.x + dx, z = p.z + dz))?.isSolid == false
    } }
}

private fun civsVegetationSweepReady(city: Settlement): Boolean =
    city.autonomy != null && city.pendingDeletion == null && city.construction == null &&
        city.constructionQueue.isNullOrEmpty() && city.buildings.any { it.phase == BuildingPhase.ACTIVE }

private fun civsVegetationProtectionMatches(before: Settlement, after: Settlement): Boolean =
    before.owner == after.owner && before.worldId == after.worldId && before.center == after.center && before.radius == after.radius &&
        before.buildings == after.buildings && before.deferredConstruction == after.deferredConstruction &&
        before.autonomy?.plan == after.autonomy?.plan && before.autonomy?.layoutHalfWidth == after.autonomy?.layoutHalfWidth &&
        before.roadRouteOverrides == after.roadRouteOverrides && before.pendingControls == after.pendingControls

/** No drops, resource credits, player data or city revisions. Repeating an interrupted sweep is idempotent. */
internal class CivsVillageVegetation(
    private val plugin: Plugin,
    private val tasks: LifecycleTaskScope,
    private val executor: Executor,
    private val loadPlans: (Settlement) -> CompletableFuture<CivVegetationPlanCapture>,
    private val city: (UUID) -> Settlement?,
    private val canModify: (Settlement, org.bukkit.block.Block) -> Boolean,
    private val locked: (UUID, CivPosition) -> Boolean,
    private val occupied: (UUID, CivPosition) -> Boolean,
    private val changed: (UUID, Collection<CivPosition>) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val nanoTime: () -> Long = System::nanoTime,
    nativeWork: BudgetedTaskQueue? = null,
) : AutoCloseable {
    private data class Frame(val city: Settlement, val area: CivBox, val minimumY: Int, val maximumY: Int,
        val chunks: Map<Long, ChunkSnapshot>, val plans: List<CivPlacementPlan>,
        val logs: Set<Material>, val leaves: Set<Material>, val productiveGroves: Set<Pair<Int, Int>>,
        val reserved: Set<CivPosition>)
    private data class Sweep(val city: Settlement, val selection: CivVegetationSelection, val reserved: Set<CivPosition>,
        val plansCurrent: () -> Boolean,
        val deferred: MutableSet<CivPosition> = hashSetOf(),
        var mushroom: Int = 0, var checked: Int = 0, var harvested: Int = 0,
        var next: Int = 0, var removed: Int = 0, var skipped: Int = 0)
    private val ownsWork = nativeWork == null
    private val work = nativeWork ?: BudgetedTaskQueue(tasks)
    private val epoch = tasks.token()
    private val nextSweep = mutableMapOf<UUID, Long>()
    private var preparing = false
    private var sweep: Sweep? = null
    private var closed = false

    /** A cut in any number of paid batches makes just one sweep due after construction is idle. */
    fun mushroomCut(cityId: UUID) { nextSweep.remove(cityId) }

    fun pulse(cities: Collection<Settlement>) {
        if (closed) return
        sweep?.let { apply(it); return }
        if (preparing) return
        val now = clock()
        var dueCity: Settlement? = null
        var earliest = Long.MAX_VALUE
        for (candidate in cities) {
            val due = nextSweep[candidate.id] ?: 0L
            if (due <= now && due < earliest && civsVegetationSweepReady(candidate) && city(candidate.id) != null) {
                dueCity = candidate
                earliest = due
            }
        }
        val selected = dueCity ?: return
        nextSweep[selected.id] = now + RETRY_MILLIS
        val world = plugin.server.getWorld(selected.worldId) ?: return
        val area = civsVillageVegetationArea(selected) ?: return
        val chunkXs = (area.min.x shr 4)..(area.max.x shr 4)
        val chunkZs = (area.min.z shr 4)..(area.max.z shr 4)
        val chunkCount = (chunkXs.last - chunkXs.first + 1L) * (chunkZs.last - chunkZs.first + 1L)
        if (chunkXs.isEmpty() || chunkZs.isEmpty() || chunkCount > Int.MAX_VALUE) {
            retry(selected.id, IllegalArgumentException("Invalid vegetation snapshot extent"))
            return
        }
        val keys = LongArray(chunkCount.toInt())
        var index = 0
        for (x in chunkXs) for (z in chunkZs) keys[index++] = Chunk.getChunkKey(x, z)
        val chunks = PaperChunkSnapshotCapture(world, keys, includeHeightMap = true, includeLightData = false)
        preparing = true
        work.submit({
            !closed && tasks.isCurrent(epoch) && plugin.server.getWorld(selected.worldId) === world &&
                city(selected.id)?.let { latest -> latest === selected ||
                    civsVegetationSweepReady(latest) && civsVegetationProtectionMatches(selected, latest) } == true
        }, chunks::step).whenComplete { _, failure ->
            if (closed || !tasks.isCurrent(epoch)) return@whenComplete
            if (failure != null) {
                retry(selected.id, failure.takeUnless { it is CancellationException })
                return@whenComplete
            }
            val snapshots = chunks.snapshots()
            if (snapshots.isEmpty()) retry(selected.id)
            else prepare(selected, world, area, snapshots)
        }
    }

    private fun prepare(selected: Settlement, world: World, area: CivBox, chunks: Map<Long, ChunkSnapshot>) {
        val logs = Tag.LOGS.values.toSet()
        val leaves = Tag.LEAVES.values.toSet()
        val loading = runCatching { loadPlans(selected) }.getOrElse { CompletableFuture.failedFuture(it) }
        loading.whenCompleteSync(tasks, epoch) loaded@ { prepared, failure ->
            if (closed) return@loaded
            if (failure != null) { retry(selected.id, failure); return@loaded }
            val capture = requireNotNull(prepared)
            val current = city(selected.id)
            if (current == null || !civsVegetationSweepReady(current) ||
                !civsVegetationProtectionMatches(selected, current) || !capture.current() ||
                plugin.server.getWorld(current.worldId) !== world) {
                retry(selected.id)
                return@loaded
            }
            val retained = capture.plans
            val reserved = hashSetOf<CivPosition>()
            // The initial approach owner must publish its exact preimages before changing a SITE.
            // Its entrance can lie outside the building box, including a temporary leaf support.
            civsProtectedBuildings(current).filter { it.phase != BuildingPhase.ACTIVE }.forEach { building ->
                CivsAutonomousGeometry.approach(building).forEach { feet ->
                    for (dy in -1..2) reserved += feet.copy(y = feet.y + dy)
                }
            }
            current.pendingControls.orEmpty().forEach { pending ->
                reserved += pending.position
                pending.retire?.let { reserved += it.position }
                reserved += pending.approach.orEmpty().map { it.position }
            }
            val streets = (retained.flatMap { it.terrain?.route.orEmpty() } + current.buildings.flatMap {
                CivsAutonomousGeometry.approach(it) + it.transit.orEmpty()
            }).flatMap { p -> (-2..2).flatMap { dx -> (-2..2).map { dz -> p.x + dx to p.z + dz } } }.toHashSet()
            val groves = buildSet {
                for (building in current.buildings.filter { it.type == BuildingType.FORESTER }) {
                    val bounds = CivsWorksiteLayouts.site(building)?.getAsJsonObject("forester")
                        ?.getAsJsonObject("searchBounds") ?: continue
                    val min = CivsWorksiteLayouts.vector(bounds["min"])
                    val max = CivsWorksiteLayouts.vector(bounds["max"])
                    for (x in min.x..max.x) for (z in min.z..max.z) {
                        val p = CivsWorksiteLayouts.point(building, CivPosition(x, 0, z))
                        if ((p.x to p.z) !in streets && current.buildings.none { b ->
                            p.x.toLong() in (b.bounds.min.x.toLong() - 2)..(b.bounds.max.x.toLong() + 2) &&
                                p.z.toLong() in (b.bounds.min.z.toLong() - 2)..(b.bounds.max.z.toLong() + 2)
                        }) add(p.x to p.z)
                    }
                }
            }
            val frame = Frame(current, area, world.minHeight, world.maxHeight, chunks, retained,
                logs, leaves, groves, reserved)
            val pending = try { CompletableFuture.supplyAsync({ capture(frame) }, executor) }
            catch (failure: RejectedExecutionException) {
                retry(current.id, failure)
                return@loaded
            }
            pending.whenCompleteSync(tasks, epoch) captured@ { selection, error ->
                preparing = false
                if (closed || !tasks.isCurrent(epoch)) return@captured
                if (error != null) retry(current.id, error)
                else sweep = Sweep(current, requireNotNull(selection), reserved, capture.current)
            }
        }
    }

    private fun retry(cityId: UUID, failure: Throwable? = null) {
        preparing = false
        nextSweep[cityId] = clock() + RETRY_MILLIS
        if (failure != null) CivsDiagnostics.event("vegetation_sweep_failed", "city" to cityId,
            "failure" to failure.javaClass.simpleName)
    }

    private fun capture(frame: Frame): CivVegetationSelection {
        val logs = frame.logs.mapTo(hashSetOf()) { "minecraft:${it.name.lowercase()}" }
        val leaves = frame.leaves.mapTo(hashSetOf()) { "minecraft:${it.name.lowercase()}" }
        val previousNatural = buildMap {
            for (plan in frame.plans) for (cell in plan.blocks.asSequence() + plan.terrain?.blocks.orEmpty().asSequence()) {
                if (cell.after == "minecraft:air" && cell.before.substringBefore('[') in logs) put(cell.position, cell.before)
            }
        }
        val pending = frame.city.forestryJobs.orEmpty().values.flatMap { job -> job.cells.map(job::position) }.toHashSet()
        val plots = civsProtectedBuildings(frame.city).toList()
        val protectedBounds = plots.map { it.bounds }
        val found = linkedMapOf<CivPosition, CivVegetationCell>()
        val unsupportedSnow = mutableListOf<CivVegetationCell>()
        for (x in frame.area.min.x..frame.area.max.x) for (z in frame.area.min.z..frame.area.max.z) {
            if ((x to z) in frame.productiveGroves) continue
            val chunk = frame.chunks[Chunk.getChunkKey(x shr 4, z shr 4)] ?: continue
            val protectedColumn = protectedBounds.filter { x in it.min.x..it.max.x && z in it.min.z..it.max.z }
            val top = chunk.getHighestBlockYAt(x and 15, z and 15).coerceAtMost(frame.maximumY - 1)
            // Snow layers left by no-physics edits can be above the heightmap.
            for (y in minOf(frame.maximumY - 1, top + 12) downTo maxOf(frame.minimumY + 1, top - CivsForestry.MAX_HEIGHT)) {
                val type = chunk.getBlockType(x and 15, y, z and 15)
                if (type != Material.SNOW && type !in frame.logs && type !in frame.leaves) continue
                val p = CivPosition(x, y, z)
                if (p in pending || p in frame.reserved) continue
                var covered = false
                for (bounds in protectedColumn) if (y in bounds.min.y..bounds.max.y) {
                    covered = true
                    break
                }
                if (covered) continue
                if (type == Material.SNOW && unsupportedSnow.size < MAXIMUM_CELLS &&
                    chunk.getBlockType(x and 15, y - 1, z and 15).isAir) {
                    unsupportedSnow += CivVegetationCell(p, chunk.getBlockData(x and 15, y, z and 15).asString,
                        log = false, leaf = false)
                }
                if (type !in frame.logs && type !in frame.leaves) continue
                val data = chunk.getBlockData(x and 15, y, z and 15)
                val state = data.asString
                val material = state.substringBefore('[')
                val leaf = material in leaves && "persistent=false" in state && "waterlogged=true" !in state
                if (leaf || material in logs) found[p] = CivVegetationCell(p, state, material in logs, leaf)
            }
        }
        fun typeAt(p: CivPosition): Material? =
            if (p.y !in frame.minimumY until frame.maximumY) null
            else frame.chunks[Chunk.getChunkKey(p.x shr 4, p.z shr 4)]?.getBlockType(p.x and 15, p.y, p.z and 15)
        val protectedCrown = hashSetOf<CivPosition>()
        for (cell in found.values) {
            if (!cell.log || cell.position in protectedCrown) continue
            val p = cell.position
            val supportsNest = civsNestSides.any { (dx, dz) ->
                val side = p.copy(x = p.x + dx, z = p.z + dz)
                val type = typeAt(side) ?: return@any false
                if (type != Material.BEE_NEST && type != Material.BEEHIVE) false
                else frame.chunks[Chunk.getChunkKey(side.x shr 4, side.z shr 4)]?.let { c ->
                    civsNestBackedBy(type, c.getBlockData(side.x and 15, side.y, side.z and 15), dx, dz)
                } == true
            }
            if (!supportsNest) continue
            val timber = CivsForestry.material(cell.before)
            val pendingTree = ArrayDeque(listOf(p))
            protectedCrown += p
            while (pendingTree.isNotEmpty()) {
                for (near in vegetationNeighbors(pendingTree.removeFirst())) {
                    val part = found[near] ?: continue
                    if ((part.log && CivsForestry.material(part.before) == timber ||
                            part.leaf && CivsForestry.naturalLeaf(part.before, timber)) && protectedCrown.add(near))
                        pendingTree += near
                }
            }
        }
        protectedCrown.forEach(found::remove)
        val stumps = found.values.filter { civsVillageVegetationStump(it, ::typeAt) }.mapTo(hashSetOf()) { it.position }
        val selection = civsVillageVegetationSelection(found, previousNatural, stumps)
        val extended = withConstructionRemnants(frame, found, selection, ::typeAt)
        val mushrooms = civsMushroomHarvests(frame.city, frame.plans, { p ->
            if (p.y !in frame.minimumY until frame.maximumY || !frame.area.contains(p.x, p.y, p.z)) null
            else frame.chunks[Chunk.getChunkKey(p.x shr 4, p.z shr 4)]?.getBlockData(p.x and 15, p.y, p.z and 15)
        }) { p ->
            p !in pending && p !in frame.reserved && (p.x to p.z) !in frame.productiveGroves &&
                plots.none { it.control == p || it.bounds.contains(p.x, p.y, p.z) ||
                    it.type == BuildingType.FARM && CivsWorksiteLayouts.isField(it, p.x, p.z) }
        }
        val remaining = MAXIMUM_CELLS - mushrooms.sumOf { it.cells.size }
        return extended.copy(cells = (extended.cells + unsupportedSnow).take(remaining), mushrooms = mushrooms)
    }

    /** A completed, still-clear timber cut and its own original crown can witness a severed branch. */
    private fun retainedTimberCuts(frame: Frame, typeAt: (CivPosition) -> Material?): Map<CivPosition, String> = buildMap {
        val completed = frame.city.buildings.filter { it.phase == BuildingPhase.ACTIVE }
            .associate { CivsWarehouseRefit.retainedPlanId(it) to it.id }
        for (plan in frame.plans) {
            if (completed[plan.id] != plan.building.id || plan.cityId != frame.city.id || plan.worldId != frame.city.worldId) continue
            val cleared = hashMapOf<CivPosition, String>()
            // Construction applies terrain first; the authored shape can cover a terrain cut.
            for (cell in plan.terrain?.blocks.orEmpty().asSequence() + plan.blocks.asSequence()) {
                if (cell.after != "minecraft:air") cleared.remove(cell.position)
                else {
                    val material = cell.before.substringBefore('[')
                    if (material.endsWith("_log") || material.endsWith("_leaves")) cleared.putIfAbsent(cell.position, cell.before)
                }
            }
            for ((p, state) in cleared) {
                val timber = CivsForestry.material(state)
                if (!timber.endsWith("_LOG") || timber.startsWith("STRIPPED_") || typeAt(p) != Material.AIR) continue
                if (vegetationNeighbors(p).any { near ->
                    cleared[near]?.let { CivsForestry.naturalLeaf(it, timber) } == true && typeAt(near) == Material.AIR
                }) put(p, state)
            }
        }
    }

    private fun withConstructionRemnants(frame: Frame, found: Map<CivPosition, CivVegetationCell>,
        selection: CivVegetationSelection, typeAt: (CivPosition) -> Material?): CivVegetationSelection {
        val selected = selection.cells.mapTo(hashSetOf()) { it.position }
        val unproved = found.filter { (p, cell) -> cell.log && p !in selected }
        if (unproved.isEmpty()) return selection
        val additions = mutableListOf<CivVegetationCell>()
        val parents = selection.proofParents.toMutableMap()
        val remnants = hashMapOf<CivPosition, CivVegetationRemnant>()
        val checked = hashSetOf<CivPosition>()
        for ((cut, before) in retainedTimberCuts(frame, typeAt)) {
            val timber = CivsForestry.material(before)
            val axis = when (before.substringAfter("[axis=", "").substringBefore(']')) {
                "x" -> CivPosition(1, 0, 0)
                "y" -> CivPosition(0, 1, 0)
                "z" -> CivPosition(0, 0, 1)
                else -> continue
            }
            for (direction in listOf(-1, 1)) {
                val seed = CivPosition(cut.x + direction * axis.x, cut.y + direction * axis.y, cut.z + direction * axis.z)
                if (unproved[seed]?.before != before || !checked.add(seed)) continue
                val connected = linkedMapOf(seed to cut)
                val queue = ArrayDeque(listOf(seed))
                val air = hashSetOf<CivPosition>()
                while (queue.isNotEmpty() && connected.size <= MAXIMUM_REMNANT_LOGS) {
                    val parent = queue.removeFirst()
                    for (near in vegetationNeighbors(parent)) {
                        val candidate = unproved[near]
                        if (candidate == null || CivsForestry.material(candidate.before) != timber) air += near
                        else if (connected.putIfAbsent(near, parent) == null) queue += near
                    }
                }
                checked += connected.keys
                // A support, live crown, paid log or unknown chunk anywhere on the edge vetoes the branch.
                if (connected.size > MAXIMUM_REMNANT_LOGS || air.any { typeAt(it)?.isAir != true }) continue
                val logs = connected.keys.toList().asReversed().map(unproved::getValue)
                val remnant = CivVegetationRemnant(logs, air)
                additions += logs
                parents.putAll(connected)
                logs.forEach { remnants[it.position] = remnant }
            }
        }
        return if (additions.isEmpty()) selection else selection.copy(cells = selection.cells + additions,
            proofParents = parents, remnants = remnants)
    }

    private fun apply(current: Sweep) {
        val settlement = city(current.city.id)
        if (settlement == null || !civsVegetationSweepReady(settlement) ||
            !civsVegetationProtectionMatches(current.city, settlement) || !current.plansCurrent()) {
            sweep = null
            retry(current.city.id)
            return
        }
        val world = plugin.server.getWorld(settlement.worldId) ?: run {
            sweep = null
            retry(settlement.id)
            return
        }
        val deadline = nanoTime() + 1_000_000L
        val area = civsVillageVegetationArea(settlement) ?: run { sweep = null; return }
        val protectedBounds = civsProtectedBuildings(settlement).map { it.bounds }.toList()
        val touched = mutableListOf<CivPosition>()
        val pending = settlement.forestryJobs.orEmpty().values.flatMap { job -> job.cells.map(job::position) }.toHashSet()
        val cells = current.selection.cells
        fun loaded(p: CivPosition) = if (p.y in world.minHeight until world.maxHeight && world.isChunkLoaded(p.x shr 4, p.z shr 4))
            world.getBlockAt(p.x, p.y, p.z) else null
        fun skip(cell: CivVegetationCell) {
            current.skipped++
            // Children precede their proof parent. Keep that native chain through the crown
            // so a later sweep (including after restart) can still identify a blocked trunk.
            current.selection.proofParents[cell.position]?.let { current.deferred += it }
        }
        fun writable(cell: CivVegetationCell): org.bukkit.block.Block? {
            val p = cell.position
            if (p in current.deferred || !settlement.contains(p.x, p.z) || p.x !in area.min.x..area.max.x || p.z !in area.min.z..area.max.z ||
                !world.isChunkLoaded(p.x shr 4, p.z shr 4) || p in pending || locked(world.uid, p) ||
                occupied(world.uid, p) || occupied(world.uid, p.copy(y = p.y + 1)) ||
                p in current.reserved || protectedBounds.any { it.contains(p.x, p.y, p.z) } ||
                world.getNearbyEntities(BoundingBox(p.x.toDouble(), p.y + 1.0, p.z.toDouble(),
                    p.x + 1.0, p.y + 2.8, p.z + 1.0)).any { it is LivingEntity }) return null
            val block = world.getBlockAt(p.x, p.y, p.z)
            return block.takeIf { it.blockData.asString == cell.before && canModify(settlement, it) }
        }
        var count = 0
        val mushrooms = current.selection.mushrooms
        fun unchanged(cell: CivVegetationCell) = loaded(cell.position)?.blockData?.asString == cell.before
        fun eligible(cell: CivVegetationCell) = writable(cell)?.takeIf {
            val p = cell.position
            // A new block on top could depend on this mushroom. Never strand a player attachment.
            world.worldBorder.isInside(Location(world, it.x + .5, it.y.toDouble(), it.z + .5)) &&
                loaded(p.copy(y = p.y + 1))?.type?.let { above -> above.isAir || civsGiantMushroom(above) } == true
        }
        while (current.mushroom < mushrooms.size && count < 64 && nanoTime() < deadline) {
            val group = mushrooms[current.mushroom]
            fun advance() { current.mushroom++; current.checked = 0; current.harvested = 0 }
            // Before the first write require every live permission, paid cut and substrate of this mushroom.
            if (current.checked < group.witnesses.size + group.cells.size) {
                if (count + 2 > 64) break
                val i = current.checked++
                val witness = i < group.witnesses.size
                count += if (witness) 1 else 2
                val valid = if (witness) unchanged(group.witnesses[i]) else eligible(group.cells[i - group.witnesses.size]) != null
                if (!valid) { current.skipped += group.cells.size; advance() }
                continue
            }
            val size = group.batchSize(current.harvested)
            val reads = 2 * size + 2
            if (count + reads > 64) break
            count += reads
            val batch = group.cells.subList(current.harvested, current.harvested + size)
            val blocks = batch.mapNotNull(::eligible)
            if (blocks.size != size || !current.plansCurrent() ||
                group.chunks.any { (x, z) -> !world.isChunkLoaded(x, z) } ||
                !unchanged(group.witnesses.first()) || !unchanged(group.witnesses.last())) {
                current.skipped += group.cells.size - current.harvested
                advance()
                continue
            }
            blocks.forEach { it.setType(Material.AIR, false) }
            touched += batch.map { it.position }
            current.removed += size
            current.harvested += size
            if (current.harvested == group.cells.size) advance()
        }
        while (current.next < cells.size && count++ < 64 && nanoTime() < deadline) {
            val cell = cells[current.next++]
            val p = cell.position
            val block = writable(cell)
            if (block == null) { skip(cell); continue }
            if (cell.unsupportedSnowCandidate && loaded(p.copy(y = p.y - 1))?.type?.isAir != true) {
                skip(cell); continue
            }
            if (cell.log && civsNestSides.any { (dx, dz) ->
                val side = loaded(p.copy(x = p.x + dx, z = p.z + dz))
                side != null && (side.type == Material.BEE_NEST || side.type == Material.BEEHIVE) &&
                    civsNestBackedBy(side.type, side.blockData, dx, dz)
            }) { skip(cell); continue }
            if (p in current.selection.stumps && !civsVillageVegetationStump(cell) { loaded(it)?.type }) { skip(cell); continue }
            val remnant = current.selection.remnants[p]
            if (remnant != null && (remnant.air.any { loaded(it)?.type?.isAir != true } || remnant.logs.any {
                val live = loaded(it.position)
                live == null || !live.type.isAir && live.blockData.asString != it.before
            })) { skip(cell); continue }
            if (!current.plansCurrent()) {
                sweep = null
                retry(settlement.id)
                break
            }
            block.setType(Material.AIR, false)
            touched += p
            current.removed++
        }
        if (touched.isNotEmpty()) changed(world.uid, touched)
        if (sweep === current && current.next == cells.size && current.mushroom == mushrooms.size) {
            CivsDiagnostics.event("vegetation_sweep", "city" to settlement.id, "candidates" to cells.size + mushrooms.sumOf { it.cells.size },
                "removed" to current.removed, "skipped" to current.skipped)
            nextSweep[settlement.id] = clock() + SWEEP_INTERVAL_MILLIS
            sweep = null
        }
    }

    override fun close() {
        closed = true
        if (ownsWork) work.close()
        sweep = null
        nextSweep.clear()
    }

    companion object {
        const val MAXIMUM_CELLS = 32_768
        private const val MAXIMUM_REMNANT_LOGS = 8
        private const val SWEEP_INTERVAL_MILLIS = 6L * 60 * 60 * 1_000
        private const val RETRY_MILLIS = 60_000L
    }
}

private fun vegetationNeighbors(p: CivPosition): Sequence<CivPosition> = sequence {
    for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
        if (dx != 0 || dy != 0 || dz != 0) yield(CivPosition(p.x + dx, p.y + dy, p.z + dz))
    }
}

/** Connected natural crowns prove their trunks; retained natural before-images also identify construction stumps. */
internal fun civsVillageVegetationCandidates(found: Map<CivPosition, CivVegetationCell>,
    previousNatural: Map<CivPosition, String> = emptyMap()): List<CivVegetationCell> =
    civsVillageVegetationSelection(found, previousNatural).cells

private fun civsVillageVegetationSelection(found: Map<CivPosition, CivVegetationCell>,
    previousNatural: Map<CivPosition, String>, stumps: Set<CivPosition> = emptySet()): CivVegetationSelection {
    val logs = found.values.filter { it.log }.associateBy { it.position }
    val proofs = mutableMapOf<CivPosition, CivPosition>()
    val reached = hashSetOf<CivPosition>()
    val todo = ArrayDeque<CivPosition>()
    val trunks = mutableListOf<CivVegetationCell>()
    for ((p, log) in logs) {
        val leaf = vegetationNeighbors(p).firstOrNull { found[it]?.leaf == true }
        if (previousNatural[p] == log.before || p in stumps || leaf != null) {
            if (previousNatural[p] != log.before && p !in stumps) proofs[p] = requireNotNull(leaf)
            reached += p
            todo += p
        }
    }
    while (todo.isNotEmpty()) {
        val p = todo.removeFirst()
        trunks += logs.getValue(p)
        for (near in vegetationNeighbors(p)) {
            if (near in logs && reached.add(near)) {
                proofs[near] = p
                todo += near
            }
        }
    }
    // Remove away from the proof first: every remaining log keeps a path to its crown
    // even when a per-tick limit, a blocker or a restart interrupts the sweep.
    return CivVegetationSelection(trunks.asReversed() + found.values.filter { it.leaf }, proofs, stumps)
}
