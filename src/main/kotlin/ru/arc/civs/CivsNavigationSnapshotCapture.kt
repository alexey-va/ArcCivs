package ru.arc.civs

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet
import org.bukkit.Material
import org.bukkit.block.data.BlockData
import java.util.AbstractMap.SimpleImmutableEntry
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor

private const val PROBE_ROWS = 7
private const val PROBE_MASK = (1 shl PROBE_ROWS) - 1
// Allow overlapping neighbourhoods four step heights in either direction. Distant heights stay sparse.
private const val COLUMN_PADDING = 4
private const val COLUMN_ROWS = PROBE_ROWS + 2 * COLUMN_PADDING
private val unavailableSnapshotBlock = CitizenTerrainBlock.UNAVAILABLE.copy(cost = 1.0)
/** This cell belongs to one search job; global section/palette values never retain candidate nodes. */
internal class CitizenSnapshotCell(point: CivPosition, block: CitizenTerrainBlock) :
    SimpleImmutableEntry<CivPosition, CitizenTerrainBlock>(point, block) {
    private var standingNode: CitizenSearchNode? = null
    var costed: CitizenSnapshotCell? = null
        private set

    // Both entries stay immutable. Future captures can pick a new cost without changing a published one.
    fun resolveCost(cost: Double): Boolean {
        if (cost.toBits() == (costed ?: this).value.cost.toBits()) return false
        costed = if (cost.toBits() == value.cost.toBits()) null else CitizenSnapshotCell(key, value.copy(cost = cost))
        return true
    }

    // Keep the first exact standing height only; a different height still gets its own node.
    fun standingNode(y: Double): CitizenSearchNode {
        val old = standingNode
        if (old != null && old.y.toBits() == y.toBits()) return old
        return CitizenSearchNode(key.x, y, key.z).also { if (old == null) standingNode = it }
    }
}

/** A raw route column can grow, a published range cannot. Overlapping probes share the same frozen rows. */
internal class CitizenSnapshotBand(val firstY: Int, private val cells: Array<CitizenSnapshotCell?>) {
    private var published: CitizenSnapshotBand? = null

    operator fun get(y: Int) = cells[y - firstY]
    fun invalidate() { published = null }
    fun priced(): CitizenSnapshotBand = published ?: freeze()

    private fun freeze() = CitizenSnapshotBand(firstY, Array(cells.size) { i ->
        val cell = cells[i]
        cell?.costed ?: cell
    }).also { published = it }
}

internal class CitizenSnapshotColumn(firstY: Int) {
    private val cells = arrayOfNulls<CitizenSnapshotCell>(COLUMN_ROWS)
    val ordinary = CitizenSnapshotBand(maxOf(Int.MIN_VALUE + COLUMN_PADDING, firstY) - COLUMN_PADDING, cells)
    private var extra: Int2ObjectOpenHashMap<CitizenSnapshotCell>? = null
    private var present = 0

    fun completeProbe(y: Int): Boolean {
        val offset = y - ordinary.firstY
        return y >= ordinary.firstY && offset in 0..COLUMN_ROWS - PROBE_ROWS &&
            (present ushr offset) and PROBE_MASK == PROBE_MASK
    }

    operator fun get(y: Int): CitizenSnapshotCell? {
        val i = y - ordinary.firstY
        return if (y >= ordinary.firstY && i in cells.indices) cells[i] else extra?.get(y)
    }

    fun resolveCost(y: Int, value: Double): Boolean {
        val cell = get(y) ?: return false
        if (cell.resolveCost(value)) ordinary.invalidate()
        return true
    }

    fun add(cell: CitizenSnapshotCell) {
        val y = cell.key.y
        check(get(y) == null) { "Captured navigation cells are immutable" }
        val i = y - ordinary.firstY
        if (y >= ordinary.firstY && i in cells.indices) {
            cells[i] = cell
            present = present or (1 shl i)
            ordinary.invalidate()
        } else (extra ?: Int2ObjectOpenHashMap<CitizenSnapshotCell>(2).also { extra = it }).put(y, cell)
    }

    fun covers(y: Int, rows: Int): Boolean =
        y >= ordinary.firstY && y - ordinary.firstY in 0..cells.size - rows

    fun values() = cells.asSequence().filterNotNull() + (extra?.values?.asSequence() ?: emptySequence())
}

/** Replaces this route's cell map; exact X/Z and Y keys do not truncate world coordinates. */
internal class CitizenSnapshotCells : AbstractMap<CivPosition, CitizenTerrainBlock>() {
    private val columns = Long2ObjectOpenHashMap<CitizenSnapshotColumn>()
    override var size: Int = 0
        private set

    fun column(x: Int, z: Int) = columns[civsTerrainKey(x, z)]
    fun cell(x: Int, y: Int, z: Int): CitizenSnapshotCell? = column(x, z)?.get(y)

    override fun get(key: CivPosition): CitizenTerrainBlock? = cell(key.x, key.y, key.z)?.value

    fun add(point: CivPosition, block: CitizenTerrainBlock): CitizenSnapshotCell {
        val key = civsTerrainKey(point.x, point.z)
        val column = columns[key] ?: CitizenSnapshotColumn(point.y).also { columns.put(key, it) }
        val cell = CitizenSnapshotCell(point, block)
        column.add(cell)
        size++
        return cell
    }

    override val entries: Set<Map.Entry<CivPosition, CitizenTerrainBlock>> = object : AbstractSet<Map.Entry<CivPosition, CitizenTerrainBlock>>() {
        override val size: Int get() = this@CitizenSnapshotCells.size
        override fun iterator(): Iterator<Map.Entry<CivPosition, CitizenTerrainBlock>> =
            columns.values.asSequence().flatMap { it.values() }.iterator()
    }
}

/** One route's worker-owned immutable inputs and derived cells; never exposed as mutable Main state. */
internal class CitizenSnapshotTerrain(private val sharedStates: Map<BlockData, CitizenSnapshotState> = emptyMap()) {
    val chunks = hashMapOf<CitizenSnapshotKey, CitizenSnapshotChunk>()
    val unavailable = hashSetOf<CitizenSnapshotKey>()
    val states = hashMapOf<BlockData, CitizenSnapshotState>()
    // Resolved states accumulate for this route. Refreshed sections supply a new immutable palette.
    private val resolvedPalettes = Collections.newSetFromMap(IdentityHashMap<Map<BlockData, CivPosition>, Boolean>())
    val dynamics = hashMapOf<CivPosition, List<CitizenTerrainBox>>()
    val costs = hashMapOf<CivPosition, Double>()
    val blocks = CitizenSnapshotCells()
    val sections = hashMapOf<CitizenSnapshotSectionKey, Long>()
    private val seeded = hashMapOf<CitizenSnapshotSectionKey, CitizenSnapshotSection>()
    private var publishedPayloads = emptyList<CitizenSnapshotSection>()
    private var payloadsChanged = true
    private var hasEarlyCosts = false

    fun recordCost(point: CivPosition, cost: Double) {
        costs[point] = cost
        if (blocks.column(point.x, point.z)?.resolveCost(point.y, cost) != true) hasEarlyCosts = true
    }

    fun recordBlock(point: CivPosition, block: CitizenTerrainBlock): CitizenSnapshotCell {
        val cell = blocks.add(point, block)
        // Normally a support cost is requested only after the corresponding cell was captured.
        if (hasEarlyCosts) costs[point]?.let(cell::resolveCost)
        return cell
    }

    fun merge(key: CitizenSnapshotKey, chunk: CitizenSnapshotChunk) {
        chunks[key]?.merge(chunk) ?: run { chunks[key] = chunk }
        payloadsChanged = true
    }
    fun unavailable(keys: Set<CitizenSnapshotKey>) {
        if (keys.isEmpty()) return
        // A later partial-section request can observe a downgrade without a native unload event.
        // Previously consumed geometry cannot be mixed with that unavailable reply.
        if (keys.any { it in chunks }) throw CitizenSnapshotUnavailable()
        unavailable += keys
        seeded.keys.removeIf { CitizenSnapshotKey(it.x, it.z) in keys }
        payloadsChanged = true
    }
    fun seed(values: List<CitizenSnapshotSection>) {
        for (value in values) if (value.key !in sections) seeded[value.key] = value
        if (values.isNotEmpty()) payloadsChanged = true
    }
    fun activate(key: CitizenSnapshotKey, section: CitizenSnapshotSectionKey, minimumY: Int, maximumY: Int) {
        if (key in unavailable) return
        val value = seeded.remove(section) ?: return
        merge(key, CitizenSnapshotChunk.detached(key, minimumY, maximumY, listOf(value)))
    }
    fun payloads(changed: Boolean = false): List<CitizenSnapshotSection> {
        if (payloadsChanged || changed) {
            publishedPayloads = chunks.values.flatMap { it.payloads() } + seeded.values
            payloadsChanged = false
        }
        return publishedPayloads
    }

    fun collectMissingStates(palette: Map<BlockData, CivPosition>, missing: MutableMap<BlockData, CivPosition>?,
        climbable: Set<Material>?):
        MutableMap<BlockData, CivPosition>? {
        if (palette in resolvedPalettes) return missing
        var requested = missing
        var complete = true
        for (data in palette.keys) {
            if (data in states) continue
            val known = sharedStates[data] ?: climbable?.let { tags ->
                val type = data.material
                citizenFixedTerrain(type)?.takeUnless { type in tags }
            }
            if (known != null) {
                states[data] = known
                continue
            }
            complete = false
            if (requested?.size == 256) break
            if (requested == null) requested = linkedMapOf()
            requested.putIfAbsent(data, palette.getValue(data))
        }
        if (complete) resolvedPalettes.add(palette)
        return requested
    }
}

internal data class CitizenSnapshotInput(
    val chunks: Map<CitizenSnapshotKey, CitizenSnapshotChunk> = emptyMap(),
    val unavailable: Set<CitizenSnapshotKey> = emptySet(),
    val states: Map<BlockData, CitizenSnapshotState> = emptyMap(),
    val dynamics: Map<CivPosition, List<CitizenTerrainBox>> = emptyMap(),
    val costs: Map<CivPosition, Double> = emptyMap(),
    val seeded: List<CitizenSnapshotSection> = emptyList(),
)

internal data class CitizenSnapshotRequest(
    val chunks: Set<CitizenSnapshotKey> = emptySet(),
    val states: Map<BlockData, CivPosition> = emptyMap(),
    val dynamics: Map<CivPosition, BlockData> = emptyMap(),
    val costs: Set<CivPosition> = emptySet(),
    val captures: List<CitizenSearchCapture>? = null,
    val capturedBlocks: Int = 0,
    val sections: Map<CitizenSnapshotSectionKey, Long> = emptyMap(),
    val requestedSections: Set<CitizenSnapshotSectionKey> = emptySet(),
    val decoded: Map<CitizenSnapshotSectionKey, CitizenSnapshotSection> = emptyMap(),
    val payloads: List<CitizenSnapshotSection> = emptyList(),
)

/** The existing dense neighbourhood needs no temporary key; ordinary maps keep their exact lookup. */
internal operator fun Map<CivPosition, CitizenTerrainBlock>.get(x: Int, y: Int, z: Int): CitizenTerrainBlock? =
    if (this is CitizenSnapshotBlocks) get(x, y, z) else get(CivPosition(x, y, z))

/** Candidate flags stay exact; only ordinary standing candidates can share this job's cell slot. */
internal fun Map<CivPosition, CitizenTerrainBlock>.searchCandidateNode(x: Int, y: Double, z: Int,
    climbing: Boolean): CitizenSearchNode =
    if (!climbing && this is CitizenSnapshotBlocks) standingNode(x, y, z) else CitizenSearchNode(x, y, z, climbing)

/** Fixed x/z/y order. Each published view pins only its own nine complete vertical ranges. */
private class CitizenSnapshotBlocks(
    terrain: CitizenSnapshotCells, columns: Array<CitizenSnapshotColumn?>,
    firstX: Int, firstY: Int, firstZ: Int, override val size: Int,
) : AbstractMap<CivPosition, CitizenTerrainBlock>() {
    private val rows = size / 9
    private val bands: Array<CitizenSnapshotBand>?
    private val dense: Array<CitizenSnapshotCell>?
    private val origin: CivPosition?
    private var published = false

    init {
        var compact = size != 0
        if (compact) for (i in columns.indices) {
            val column = columns[i] ?: checkNotNull(terrain.column(firstX + i / 3, firstZ + i % 3))
            columns[i] = column
            if (!column.covers(firstY, rows)) compact = false
        }
        // Tall shafts and far-apart heights keep a single exact array instead of nine separate copies.
        if (compact) {
            bands = Array(9) { checkNotNull(columns[it]).ordinary }
            dense = null
            origin = checkNotNull(bands[0][firstY]).key
        } else {
            bands = null
            dense = Array(size) { i -> checkNotNull(checkNotNull(columns[i / rows])[firstY + i % rows]) }
            origin = dense.firstOrNull()?.key
        }
    }

    override fun get(key: CivPosition): CitizenTerrainBlock? = get(key.x, key.y, key.z)

    fun get(worldX: Int, worldY: Int, worldZ: Int): CitizenTerrainBlock? = cell(worldX, worldY, worldZ)?.value

    fun standingNode(worldX: Int, worldY: Double, worldZ: Int): CitizenSearchNode =
        cell(worldX, floor(worldY + .001).toInt(), worldZ)?.standingNode(worldY) ?: CitizenSearchNode(worldX, worldY, worldZ)

    fun key(worldX: Int, worldY: Int, worldZ: Int): CivPosition =
        cell(worldX, worldY, worldZ)?.key ?: CivPosition(worldX, worldY, worldZ)

    private fun cell(worldX: Int, worldY: Int, worldZ: Int): CitizenSnapshotCell? {
        val first = origin ?: return null
        val x = worldX.toLong() - first.x
        val y = worldY.toLong() - first.y
        val z = worldZ.toLong() - first.z
        if (x !in 0L..2L || y < 0 || y >= rows || z !in 0L..2L) return null
        val column = x.toInt() * 3 + z.toInt()
        return if (bands != null) bands[column][worldY] else checkNotNull(dense)[column * rows + y.toInt()]
    }

    override fun containsKey(key: CivPosition): Boolean = get(key) != null

    override val entries: Set<Map.Entry<CivPosition, CitizenTerrainBlock>> get() = object : AbstractSet<Map.Entry<CivPosition, CitizenTerrainBlock>>() {
        override val size: Int get() = this@CitizenSnapshotBlocks.size
        override fun iterator(): Iterator<Map.Entry<CivPosition, CitizenTerrainBlock>> = object : Iterator<Map.Entry<CivPosition, CitizenTerrainBlock>> {
            private var index = 0
            override fun hasNext(): Boolean = index < size
            override fun next(): Map.Entry<CivPosition, CitizenTerrainBlock> {
                if (!hasNext()) throw NoSuchElementException()
                val i = index++
                return dense?.get(i) ?: checkNotNull(checkNotNull(bands)[i / rows][checkNotNull(origin).y + i % rows])
            }
        }
    }

    // Only the first handoff may select prices. A replay must keep its original view.
    fun publish() {
        if (published) return
        if (bands != null) for (i in bands.indices) bands[i] = bands[i].priced()
        if (dense != null) for (i in dense.indices) dense[i] = dense[i].costed ?: dense[i]
        published = true
    }
}

/** Whole chunks are processed on the worker. Main resolves palette exceptions and caller-native costs. */
internal class CitizenSnapshotCapture @JvmOverloads constructor(
    probes: List<CitizenSearchProbe>,
    private val terrain: CitizenSnapshotTerrain,
    private val policy: CitizenSnapshotPolicy,
    private val minimumY: Int,
    private val maximumY: Int,
    private val maximumBlocks: Int,
    private val maximumProbes: Int,
    private val connectedPrefetch: Boolean,
    private val cancelled: AtomicBoolean = AtomicBoolean(),
) {
    private val probes = probes.toMutableList()
    private val requestedCount = probes.size
    // Connected lookahead also determines when early steps can be offered and how tied nodes spend the search budget.
    private val seen = if (probes.size < maximumProbes && probes.none { it.incoming || it.node.initial })
        probes.mapTo(ObjectOpenHashSet<CitizenSearchNode>()) { it.node } else null
    private val completed = mutableListOf<CitizenSearchCapture>()
    private val requiredCosts = hashSetOf<CivPosition>()
    private val newSections = linkedMapOf<CitizenSnapshotSectionKey, Long>()
    private var probeStates = arrayOfNulls<CitizenSnapshotState>(9 * PROBE_ROWS)
    private var probePositions = arrayOfNulls<CivPosition>(9 * PROBE_ROWS)
    // A 3×3 footprint touches at most 2×2 chunks. Refill in x/z order before each probe.
    private val probeChunks = arrayOfNulls<CitizenSnapshotChunk>(4)
    // A normal range spans at most two section heights per chunk. Only immutable keys are reused.
    private val probeSections = arrayOfNulls<CitizenSnapshotSectionKey>(8)
    private val probeColumns = arrayOfNulls<CitizenSnapshotColumn>(9)
    private var grappleRows: IntRange? = null
    private val materialAt: (CivPosition) -> Material? = ::material
    private var next = 0

    fun cancel() { cancelled.set(true) }

    fun following(probes: List<CitizenSearchProbe>) = CitizenSnapshotCapture(probes, terrain, policy, minimumY,
        maximumY, maximumBlocks, maximumProbes, connectedPrefetch, cancelled)

    /** Called only after this cursor's worker has terminated; no native state is read. */
    internal fun debugCursor() = CitizenNavigationDebugCursor(requestedCount, next, probes.toList())

    @JvmOverloads
    fun advance(input: CitizenSnapshotInput,
                captured: ((CitizenSearchProbe) -> CitizenSearchCapture?)? = null): CitizenSnapshotRequest {
        try {
            checkCancelled()
            for ((key, chunk) in input.chunks) {
                chunk.prepare()
                // A direct test fixture can supply an undecoded handoff; production inputs name their sections.
                if (chunk.retainsNativeSnapshot && chunk.payloads().isEmpty()) probes.getOrNull(next)?.let { probe ->
                    val y = floor(probe.node.y).toInt()
                    val rows = grappleRows ?: (y - 3..y + 3)
                    if (rows.first < maximumY && rows.last >= minimumY) chunk.states(rows.first, rows.last)
                }
                extracted.putAll(chunk.drainExtracted())
                terrain.merge(key, chunk)
            }
            return advancePrepared(input, captured)
        } catch (missing: CitizenSnapshotSectionMissing) {
            return request(chunks = setOf(CitizenSnapshotKey(missing.section.x, missing.section.z)),
                requestedSections = setOf(missing.section))
        } finally {
            // Futures and route inputs can outlive a worker slice, but never retain its whole native column copy.
            input.chunks.values.forEach(CitizenSnapshotChunk::releaseSource)
            terrain.chunks.values.forEach(CitizenSnapshotChunk::releaseSource)
        }
    }

    private val extracted = linkedMapOf<CitizenSnapshotSectionKey, CitizenSnapshotSection>()

    private fun advancePrepared(input: CitizenSnapshotInput,
        captured: ((CitizenSearchProbe) -> CitizenSearchCapture?)?): CitizenSnapshotRequest {
        terrain.seed(input.seeded)
        terrain.unavailable(input.unavailable)
        terrain.states.putAll(input.states)
        terrain.dynamics.putAll(input.dynamics)
        for ((point, cost) in input.costs) terrain.recordCost(point, cost)
        while (next < probes.size) {
            checkCancelled()
            val probe = probes[next]
            val previous = captured?.invoke(probe)
            val previousBlocks = previous?.blocks
            if (previous != null && previousBlocks is CitizenSnapshotBlocks) {
                // Keep this queue slot and its current bounds: skipping it would change connected prefetch.
                completed += previous.copy(probe = probe)
                prefetch(probe, previous.edges, previous.blocks)
                next++
                continue
            }
            val y = floor(probe.node.y).toInt()
            val firstX = probe.node.x - 1
            val lastX = probe.node.x + 1
            val firstZ = probe.node.z - 1
            val lastZ = probe.node.z + 1
            val firstY = grappleRows?.first ?: (y - 3)
            val lastY = grappleRows?.last ?: (y + 3)
            val count = if (firstX > lastX || firstZ > lastZ || firstY > lastY) 0 else 9 * (lastY - firstY + 1)
            val firstChunkX = firstX shr 4
            val firstChunkZ = firstZ shr 4
            val chunkDepth = (lastZ shr 4) - firstChunkZ + 1
            var chunkCount = 0
            var missing: MutableSet<CitizenSnapshotSectionKey>? = null
            var firstUse: MutableList<CitizenSnapshotSectionKey>? = null
            if (count != 0 && minimumY < maximumY && firstY < maximumY && lastY >= minimumY) {
                for (cx in firstChunkX..(lastX shr 4)) for (cz in firstChunkZ..(lastZ shr 4)) {
                    val key = probeChunks[chunkCount]?.key?.takeIf { it.x == cx && it.z == cz }
                        ?: CitizenSnapshotKey(cx, cz)
                    if (key in terrain.unavailable) {
                        probeChunks[chunkCount++] = null
                        continue
                    }
                    for (sy in (maxOf(firstY, minimumY) shr 4)..(minOf(lastY, maximumY - 1) shr 4)) {
                        val slot = chunkCount * 2 + (sy and 1)
                        val section = probeSections[slot]?.takeIf { it.x == cx && it.y == sy && it.z == cz }
                            ?: CitizenSnapshotSectionKey(cx, sy, cz).also { probeSections[slot] = it }
                        if (section in terrain.sections) continue
                        terrain.activate(key, section, minimumY, maximumY)
                        if (terrain.chunks[key]?.available(sy) != true) {
                            (missing ?: linkedSetOf<CitizenSnapshotSectionKey>().also { missing = it }).add(section)
                        } else (firstUse ?: arrayListOf<CitizenSnapshotSectionKey>().also { firstUse = it }).add(section)
                    }
                    probeChunks[chunkCount++] = terrain.chunks[key]
                }
            }
            missing?.let { return request(
                chunks = it.mapTo(linkedSetOf()) { section -> CitizenSnapshotKey(section.x, section.z) }, requestedSections = it) }
            // Match the existing handoff: publish no new section stamps until this probe has every required section.
            firstUse?.forEach { section ->
                val revision = terrain.chunks.getValue(CitizenSnapshotKey(section.x, section.z)).stamp(section.y)
                terrain.sections[section] = revision
                newSections[section] = revision
            }
            var missingStates: MutableMap<BlockData, CivPosition>? = null
            for (index in 0 until chunkCount) {
                probeChunks[index]?.states(firstY, lastY)?.let {
                    missingStates = terrain.collectMissingStates(it, missingStates, policy.climbable)
                }
            }
            missingStates?.let { return request(states = it) }
            if (count > probeStates.size) {
                probeStates = arrayOfNulls(count)
                probePositions = arrayOfNulls(count)
            }
            var dynamic: MutableMap<CivPosition, BlockData>? = null
            // Keep only missing positions in x/z/y order so partial replies and the exact cell budget stay unchanged.
            var pending = 0
            var columnIndex = 0
            for (x in firstX..lastX) for (z in firstZ..lastZ) {
                val column = terrain.blocks.column(x, z)
                probeColumns[columnIndex++] = column
                if (count == 9 * PROBE_ROWS && column?.completeProbe(firstY) == true) continue
                val chunk = if (chunkCount == 0) null
                    else probeChunks[((x shr 4) - firstChunkX) * chunkDepth + ((z shr 4) - firstChunkZ)]
                for (by in firstY..lastY) {
                    if (column?.get(by) != null) continue
                    val index = pending++
                    val point = CivPosition(x, by, z)
                    probePositions[index] = point
                    val cell = if (by in minimumY until maximumY) chunk?.passability(point) else null
                    val state = cell?.state(terrain.states)
                    probeStates[index] = state
                    if (cell != null && state?.dynamic == true && point !in terrain.dynamics) {
                        if (dynamic == null) dynamic = linkedMapOf()
                        dynamic[point] = cell.data
                    }
                }
            }
            dynamic?.let { return request(dynamics = it) }
            for (index in 0 until pending) {
                val point = checkNotNull(probePositions[index])
                if (terrain.blocks.size >= maximumBlocks) {
                    if (next < requestedCount) throw CitizenNavigationCaptureLimit()
                    next = probes.size
                    return finish()
                }
                val state = probeStates[index]
                val block = if (state == null) unavailableSnapshotBlock else {
                    state.block(policy.allowed(point, materialAt),
                        if (state.dynamic) terrain.dynamics.getValue(point) else state.shape.boxes)
                }
                terrain.recordBlock(point, block)
            }
            val blocks = CitizenSnapshotBlocks(terrain.blocks, probeColumns, firstX, firstY, firstZ, count)
            var deferredGrapple = false
            if (probe.specialTraversal) {
                val rows = citizenGrappleRows(probe, blocks) { point ->
                    policy.traversalAllowed(point) && policy.supportCost?.let { cost ->
                        blockData(point)?.let { cost(point, it).isFinite() }
                    } != false
                }
                if (rows != null && rows != grappleRows) {
                    if (next < requestedCount || rows.last - rows.first < 10) { grappleRows = rows; continue }
                    deferredGrapple = true
                }
            }
            grappleRows = null
            val edges = citizenSearchCandidates(probe, blocks, minimumY, maximumY, policy.stepAllowed)
            for (index in edges.indices) {
                val node = edges[index].node
                // A buried arrival fails the body check before its price is used. Retain the
                // departure column for the previous support of a special traversal.
                if (node.x == probe.node.x && node.z == probe.node.z || !node.buriedIn(blocks))
                    requiredCosts += blocks.key(node.x, citizenSupportY(node.y), node.z)
            }
            completed += CitizenSearchCapture(probe, blocks, edges, deferredGrapple)
            prefetch(probe, edges, blocks)
            next++
        }
        return finish()
    }

    private fun prefetch(probe: CitizenSearchProbe, edges: List<CitizenSearchEdge>, blocks: Map<CivPosition, CitizenTerrainBlock>) {
        if (seen != null && !probe.refiningGrapple && (next < requestedCount || connectedPrefetch)) for (edge in edges) {
            if (probes.size >= maximumProbes || seen.size >= maximumProbes) break
            if (!edge.permitted) continue
            val point = edge.node.point()
            if (probe.corridor?.contains(point) != false && probe.bounds?.contains(point) != false &&
                seen.add(edge.node) && !edge.node.buriedIn(blocks))
                probes += CitizenSearchProbe(edge.node, point, corridor = probe.corridor, bounds = probe.bounds,
                    specialTraversal = probe.specialTraversal)
        }
    }

    private fun finish(): CitizenSnapshotRequest {
        var missing: MutableSet<CivPosition>? = null
        val supportCost = policy.supportCost
        for (point in requiredCosts) {
            if (point in terrain.costs) continue
            val cost = supportCost?.let { resolve -> blockData(point, copyCached = true)?.let { resolve(point, it) } }
            if (cost != null) terrain.recordCost(point, cost) else {
                if (missing == null) missing = linkedSetOf()
                if (missing.size < 512) missing.add(point)
            }
        }
        if (missing != null) return request(costs = missing)
        for (capture in completed) (capture.blocks as CitizenSnapshotBlocks).publish()
        return request(captures = completed)
    }

    private fun material(point: CivPosition): Material? = blockData(point)?.material

    // A route pins consumed sections. Adjacent policy and cost reads often stay in the same one.
    private var lastDataChunk: CitizenSnapshotChunk? = null
    private var lastDataSectionY = 0

    private fun blockData(point: CivPosition, copyCached: Boolean = false): BlockData? {
        if (point.y !in minimumY until maximumY) return null
        val cx = point.x shr 4
        val sy = point.y shr 4
        val cz = point.z shr 4
        val last = lastDataChunk
        if (last != null && last.key.x == cx && last.key.z == cz && lastDataSectionY == sy)
            return last.data(point, copyCached)
        val chunk = terrain.chunks[CitizenSnapshotKey(cx, cz)] ?: return null
        val section = CitizenSnapshotSectionKey(cx, sy, cz)
        if (section !in terrain.sections) {
            terrain.activate(chunk.key, section, minimumY, maximumY)
            val revision = chunk.stamp(section.y)
            terrain.sections[section] = revision
            newSections[section] = revision
        }
        lastDataChunk = chunk
        lastDataSectionY = sy
        return chunk.data(point, copyCached)
    }

    private fun request(chunks: Set<CitizenSnapshotKey> = emptySet(), states: Map<BlockData, CivPosition> = emptyMap(),
        dynamics: Map<CivPosition, BlockData> = emptyMap(), costs: Set<CivPosition> = emptySet(),
        captures: List<CitizenSearchCapture>? = null, requestedSections: Set<CitizenSnapshotSectionKey> = emptySet()): CitizenSnapshotRequest {
        val sections = newSections.toMap()
        newSections.clear()
        terrain.chunks.values.forEach { extracted.putAll(it.drainExtracted()) }
        val decoded = extracted.toMap()
        extracted.clear()
        return CitizenSnapshotRequest(chunks, states, dynamics, costs, captures, terrain.blocks.size, sections,
            requestedSections, decoded, terrain.payloads(decoded.isNotEmpty()))
    }

    private fun checkCancelled() { if (cancelled.get()) throw CancellationException("Navigation snapshot retired") }
}

/** Serial FIFO turns for one detached search. Main owns native reads, section publication and actor decisions. */
internal class CitizenSnapshotSearchBatch(var cursor: CitizenSnapshotCapture, private val search: CitizenNavigationSearch,
    private val combine: Boolean) {
    val completion = CompletableFuture<CitizenSnapshotRequest>()
    @Volatile var completedYields = 0L
        private set
    private var latest: CitizenSearchResult? = null
    private var searchNanos = 0L
    private var yieldToWorker = false
    private var usedSections: MutableMap<CitizenSnapshotSectionKey, Long>? = null
    val sections: Map<CitizenSnapshotSectionKey, Long> get() = usedSections.orEmpty()
    var searchReady = false
        private set
    var capturedBlocks: Int? = null
        private set
    val progress: CitizenSearchResult? get() = latest?.copy(searchNanos = searchNanos)

    fun submit(executor: Executor, first: CitizenSnapshotInput) {
        fun enqueue(input: CitizenSnapshotInput, previous: CitizenSnapshotRequest?) {
            val caller = Thread.currentThread()
            var returned = false
            try {
                executor.execute {
                    try {
                        // Some injected executors run a task inside execute(). Give that caller a bounded turn.
                        val queued = Thread.currentThread() !== caller || returned
                        if (previous != null) cursor = cursor.following(requireNotNull(latest).probes)
                        val request = advance(input)
                        if (yieldToWorker && queued) {
                            completedYields++
                            enqueue(CitizenSnapshotInput(), request)
                        } else completion.complete(request)
                    } catch (failure: Throwable) { completion.completeExceptionally(failure) }
                }
            } catch (failure: RejectedExecutionException) {
                // With a full queue the completed search can still return through its ordinary owner handoff.
                if (previous != null) completion.complete(previous)
                else {
                    input.chunks.values.forEach(CitizenSnapshotChunk::releaseSource)
                    completion.completeExceptionally(failure)
                }
            } finally { returned = true }
        }
        enqueue(first, null)
    }

    private fun advance(first: CitizenSnapshotInput): CitizenSnapshotRequest {
        yieldToWorker = false
        searchReady = false
        val started = System.nanoTime()
        var input = first
        var rounds = 0
        while (true) {
            val request = cursor.advance(input, search::captured)
            if (request.sections.isNotEmpty()) {
                val used = usedSections ?: hashMapOf<CitizenSnapshotSectionKey, Long>().also { usedSections = it }
                used.putAll(request.sections)
            }
            capturedBlocks = request.capturedBlocks
            val captures = request.captures
            if (!combine || captures == null) return request
            val result = search.advance(captures)
            latest = result
            searchNanos += result.searchNanos
            // A single capture/advance pair is indivisible. Between pairs, bound worker occupancy
            // and give other queued residents their turn, even on a completely warm graph.
            val needsOwner = result.probes.isEmpty() || result.earlyWalk != null || result.pickupCandidate != null ||
                request.decoded.isNotEmpty()
            if (needsOwner || ++rounds >= 16 || System.nanoTime() - started >= 4_000_000L) {
                yieldToWorker = !needsOwner
                searchReady = true
                return request
            }
            cursor = cursor.following(result.probes)
            input = CitizenSnapshotInput()
        }
    }
}
