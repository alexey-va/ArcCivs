package ru.arc.civs

import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.World
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.Openable
import org.bukkit.block.data.type.Door
import org.bukkit.block.data.type.Gate
import org.bukkit.block.data.type.Stairs
import org.bukkit.util.BoundingBox
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal const val CITIZEN_TURN_PER_TICK = 8f
internal fun citizenAngleChange(from: Float, to: Float): Float = (((to - from) % 360f + 540f) % 360f) - 180f
internal fun citizenTurn(from: Float, to: Float, limit: Float): Float =
    from + citizenAngleChange(from, to).coerceIn(-limit, limit)

/** The tick owner applies an authored look once; action callbacks only change its target. */
internal fun citizenFace(npc: ru.arc.paper.npc.PacketPlayerNpc, yaw: Float, pitch: Float, limit: Float = CITIZEN_TURN_PER_TICK) {
    npc.bodyYaw = citizenTurn(npc.bodyYaw, yaw, limit)
    npc.headYaw = citizenTurn(npc.headYaw, yaw, limit)
    npc.pitch += (pitch - npc.pitch).coerceIn(-limit, limit)
}

/** Native top-face profile under the moving body, independent of material, orientation and stair shape. */
internal fun citizenStepProfile(from: CitizenPoint, to: CitizenPoint, floors: List<BoundingBox>): List<CitizenPoint>? {
    data class Span(val start: Double, val end: Double, val height: Double)
    val dx = to.x - from.x
    val dz = to.z - from.z
    val distance = sqrt(dx * dx + dz * dz)
    if (distance < .05 || distance > 2.0 || abs(to.y - from.y) <= .13) return null
    // One wire-position quantum keeps interpolated packets off the riser boundary.
    val half = .299 + 1.0 / 4096.0
    val spans = floors.mapNotNull { box ->
        var start = 0.0
        var end = 1.0
        fun axis(origin: Double, delta: Double, low: Double, high: Double): Boolean {
            if (abs(delta) < .0000001) return origin > low && origin < high
            val first = (low - origin) / delta
            val second = (high - origin) / delta
            start = max(start, min(first, second))
            end = min(end, max(first, second))
            return end - start > .0000001
        }
        if (axis(from.x, dx, box.minX - half, box.maxX + half) &&
            axis(from.z, dz, box.minZ - half, box.maxZ + half)) Span(start, end, box.maxY) else null
    }
    val boundaries = (listOf(0.0, 1.0) + spans.flatMap { listOf(it.start, it.end) }).distinct().sorted()
    if (boundaries.size > 64) return null
    val levels = mutableListOf<Span>()
    for ((start, end) in boundaries.zipWithNext()) {
        if (end - start <= .0000001) continue
        val middle = (start + end) / 2
        val height = spans.filter { middle > it.start && middle < it.end }.maxOfOrNull { it.height } ?: return null
        val last = levels.lastOrNull()
        if (last != null && abs(last.height - height) < .000001) levels[levels.lastIndex] = last.copy(end = end)
        else levels += Span(start, end, height)
    }
    if (levels.size < 3 || abs(levels.first().height - from.y) > .001 || abs(levels.last().height - to.y) > .001) return null
    val ascending = to.y > from.y
    // Ordinary treads rise by 1/2; entering one from a 15/16 path raises the first riser to 9/16.
    if (levels.zipWithNext().any { (a, b) ->
            val rise = (b.height - a.height) * if (ascending) 1 else -1
            rise <= .000001 || rise > .562501
        } || levels.any { (it.end - it.start) * distance < .025 }) return null
    fun point(t: Double, y: Double) = CitizenPoint(from.x + dx * t, y, from.z + dz * t)
    val points = mutableListOf<CitizenPoint>()
    fun add(point: CitizenPoint) {
        if ((points.lastOrNull() ?: from).distanceSquared(point) > .000000000001) points += point
    }
    for ((before, after) in levels.zipWithNext()) {
        val contact = before.end
        if (ascending) {
            val ramp = min(.2 / distance, (before.end - before.start) * .45)
            add(point(contact - ramp, before.height))
            add(point(contact, after.height))
        } else {
            val ramp = min(.2 / distance, (after.end - after.start) * .45)
            add(point(contact, before.height))
            add(point(contact + ramp, after.height))
        }
    }
    add(to)
    return points
}

internal data class CitizenCollisionSnapshot(val liquid: Boolean, val door: Boolean,
    val localBoxes: List<BoundingBox>, val boxes: List<BoundingBox>, val bottomStair: Boolean = false,
    val campfire: Boolean = false)

private val airCollision = CitizenCollisionSnapshot(false, false, emptyList(), emptyList())

private fun fixedState(boxes: List<CitizenTerrainBox>) =
    CitizenSnapshotState(CitizenTerrainShape(false, false, false, false, boxes), dynamic = false)

private val fixedAir = fixedState(emptyList())
private val fixedCube = fixedState(listOf(CitizenTerrainBox(0.0, 0.0, 0.0, 1.0, 1.0, 1.0)))
private val fixedPath = fixedState(listOf(CitizenTerrainBox(0.0, 0.0, 0.0, 1.0, 15.0 / 16.0, 1.0)))

/** Only state- and neighbour-independent village terrain. Solid alone does not imply a cube. */
internal fun citizenFixedTerrain(type: Material): CitizenSnapshotState? = when (type) {
    Material.AIR, Material.CAVE_AIR, Material.VOID_AIR -> fixedAir
    Material.DIRT_PATH -> fixedPath
    Material.STONE, Material.COBBLESTONE, Material.STONE_BRICKS, Material.DEEPSLATE,
    Material.DIRT, Material.COARSE_DIRT, Material.ROOTED_DIRT, Material.GRASS_BLOCK, Material.PODZOL,
    Material.SAND, Material.GRAVEL, Material.OAK_PLANKS, Material.SPRUCE_PLANKS -> fixedCube
    else -> null
}

/** Only these two dry shapes in the fixed terrain table support an entire construction cell. */
internal fun civsFixedTerrainFloor(type: Material): Boolean {
    val state = citizenFixedTerrain(type)
    return state === fixedCube || state === fixedPath
}

/** Ground passages only: opening a trapdoor could remove a resident's floor or ladder access. */
internal fun citizenRouteOpenable(data: BlockData): Openable? = when (data) {
    is Door -> data
    is Gate -> data
    else -> null
}

// Closed fence gates have a 4/16-wide panel extending 1.5 blocks above the base, including in-wall variants.
private val northSouthGate = CitizenTerrainBox(0.0, 0.0, .375, 1.0, 1.5, .625)
private val eastWestGate = CitizenTerrainBox(.375, 0.0, 0.0, .625, 1.5, 1.0)
internal fun citizenClosedGate(passage: Openable?): CitizenTerrainBox? =
    if (passage !is Gate || passage.isOpen) null else if (passage.facing.modX == 0) northSouthGate else eastWestGate

internal fun citizenSidePassage(from: CitizenPoint, to: CitizenPoint, x: Int, z: Int): Boolean =
    (x != floor(from.x).toInt() || z != floor(from.z).toInt()) &&
        (x != floor(to.x).toInt() || z != floor(to.z).toInt())

internal fun citizenCollisionSnapshot(world: World, x: Int, y: Int, z: Int): CitizenCollisionSnapshot =
    citizenCollisionSnapshot(world, x, y, z, Double.NEGATIVE_INFINITY)

private fun citizenCollisionSnapshot(world: World, x: Int, y: Int, z: Int, feet: Double): CitizenCollisionSnapshot {
    val block = world.getBlockAt(x, y, z)
    val type = block.type
    val fixed = citizenFixedTerrain(type)
    if (fixed != null) {
        val box = fixed.shape.boxes.firstOrNull() ?: return airCollision
        // Only body checks supply a lower bound. Keep support and unfiltered snapshots exact.
        if (y + box.maxY <= feet) return airCollision
        return CitizenCollisionSnapshot(false, false, listOf(box.at(0, 0, 0)), listOf(box.at(x, y, z)))
    }
    val data = block.blockData
    val local = block.collisionShape.boundingBoxes.map { it.clone() }
    return CitizenCollisionSnapshot(block.isLiquid, citizenRouteOpenable(data) != null, local,
        local.map { it.clone().shift(x.toDouble(), y.toDouble(), z.toDouble()) },
        data is Stairs && data.half == Bisected.Half.BOTTOM && !data.isWaterlogged,
        type == Material.CAMPFIRE || type == Material.SOUL_CAMPFIRE)
}

/** Visit each chunk at its first column. An external callback may change the world between columns. */
internal inline fun citizenColumnsClear(world: World, minX: Double, maxX: Double, minZ: Double, maxZ: Double,
                                       dynamic: Boolean = false, check: (Int, Int) -> Unit): Boolean {
    val firstX = floor(minX).toInt()
    val firstZ = floor(minZ).toInt()
    for (x in firstX..floor(maxX).toInt()) for (z in firstZ..floor(maxZ).toInt()) {
        val firstInChunk = (x == firstX || x and 15 == 0) && (z == firstZ || z and 15 == 0)
        if ((dynamic || firstInChunk) && !citizenChunkReady(world, x shr 4, z shr 4)) return false
        check(x, z)
    }
    return true
}

/** Collision shapes are local to their block; check both body width and headroom. */
internal fun citizenPacketBodyClear(world: World, point: CitizenPoint, allowDoors: Boolean,
                                    allowLiquids: Boolean = false, allowBelowWorld: Boolean = false,
                                    collision: ((Int, Int, Int) -> CitizenCollisionSnapshot)? = null): Boolean =
    citizenPacketBodyClear(world, point, allowDoors, height = 1.8, allowLiquids = allowLiquids,
        allowBelowWorld = allowBelowWorld, collision = collision)

internal fun citizenPacketBodyClear(world: World, point: CitizenPoint, allowDoors: Boolean, height: Double,
                                    allowLiquids: Boolean = false, allowBelowWorld: Boolean = false,
                                    collision: ((Int, Int, Int) -> CitizenCollisionSnapshot)? = null): Boolean {
    val body = BoundingBox(point.x - .299, point.y + .001, point.z - .299, point.x + .299, point.y + height - .001, point.z + .299)
    val feetRow = floor(body.minY).toInt()
    val minimumY = world.minHeight
    if (feetRow < minimumY && !allowBelowWorld) return false
    val maximumY = world.maxHeight
    return citizenColumnsClear(world, body.minX, body.maxX, body.minZ, body.maxZ, dynamic = collision != null) { x, z ->
        // Fence/gate shapes extend half a block above their own native cell.
        for (y in max(minimumY, feetRow - 1)..floor(body.maxY).toInt()) {
            if (y >= maximumY) return false
            val state = collision?.invoke(x, y, z) ?: citizenCollisionSnapshot(world, x, y, z, point.y)
            if (state.liquid && !allowLiquids &&
                body.overlaps(BoundingBox(x.toDouble(), y.toDouble(), z.toDouble(), x + 1.0, y + 1.0, z + 1.0))) return false
            if (allowDoors && state.door) continue
            for (index in state.boxes.indices) if (body.overlaps(state.boxes[index])) return false
        }
    }
}

internal fun citizenPacketSupported(world: World, point: CitizenPoint, allowClimbable: Boolean = true): Boolean {
    val x = floor(point.x).toInt()
    val z = floor(point.z).toInt()
    val y = floor(point.y + .001).toInt()
    if (!citizenChunkReady(world, x shr 4, z shr 4) || y <= world.minHeight || y >= world.maxHeight) return false
    val by = citizenSupportY(point.y)
    if (allowClimbable && by != y && Tag.CLIMBABLE.isTagged(world.getBlockAt(x, y, z).type)) return true
    val block = world.getBlockAt(x, by, z)
    val type = block.type
    if (allowClimbable && by == y && Tag.CLIMBABLE.isTagged(type)) return true
    citizenFixedTerrain(type)?.let { fixed ->
        return fixed.shape.boxes.any { abs(by + it.maxY - point.y) <= .13 }
    }
    if (block.isLiquid || citizenRouteOpenable(block.blockData) != null) return false
    return block.collisionShape.boundingBoxes.any {
        abs(by + it.maxY - point.y) <= .13 && point.x - x in it.minX..it.maxX && point.z - z in it.minZ..it.maxZ
    }
}

/** Foot contacts carry a packet across inset seams and the low half of a stair beside full ground. */
internal inline fun citizenWalkingSupported(point: CitizenPoint, supported: (CitizenPoint, Boolean) -> Boolean): Boolean {
    return supported(point, true) || citizenWalkingContact(point, supported)
}

internal inline fun citizenWalkingContact(point: CitizenPoint, supported: (CitizenPoint, Boolean) -> Boolean): Boolean {
    val offset = .15
    if (floor(point.x - offset) != floor(point.x + offset) &&
        supported(point.copy(x = point.x - offset), false) && supported(point.copy(x = point.x + offset), false) ||
        floor(point.z - offset) != floor(point.z + offset) &&
        supported(point.copy(z = point.z - offset), false) && supported(point.copy(z = point.z + offset), false)) return true
    // The 0.598-wide feet overlap a full-height contact throughout a half-block tread.
    // Require the lower tread too: an unsupported gap beside a ledge is not a stair.
    if (!supported(point.copy(y = point.y - .5), false)) return false
    val foot = .298
    if (supported(point.copy(x = point.x - foot), false) || supported(point.copy(x = point.x + foot), false) ||
        supported(point.copy(z = point.z - foot), false) || supported(point.copy(z = point.z + foot), false)) return true
    // At a stair corner the sole can reach the diagonal block while both side cells are air.
    // Only one corner can cross both cell boundaries, and the low tread is still required.
    val x = floor(point.x)
    val z = floor(point.z)
    val cornerX = point.x + if (point.x - x < .5) -foot else foot
    val cornerZ = point.z + if (point.z - z < .5) -foot else foot
    return floor(cornerX) != x && floor(cornerZ) != z && supported(point.copy(x = cornerX, z = cornerZ), false)
}

/** At a diagonal stair join the two quarter samples can rest on opposite high treads
 * without meeting over the low halves. Probe each side beyond the .298 foot reach. */
internal inline fun citizenFlatWalkClear(from: CitizenPoint, to: CitizenPoint, movingEnd: Boolean = true,
                                        crossinline supported: (CitizenPoint, Boolean) -> Boolean): Boolean {
    val dx = to.x - from.x
    val dz = to.z - from.z
    if (abs(dx) == 1.0 && abs(dz) == 1.0 && from.y == to.y &&
        from.x == floor(from.x) + .5 && from.z == floor(from.z) + .5) {
        if (!supported(to, true) && (!movingEnd || !citizenWalkingContact(to, supported))) return false
        val first = CitizenPoint(from.x + dx * .25, from.y, from.z + dz * .25)
        val firstDirect = supported(first, true)
        if (!firstDirect && !citizenWalkingContact(first, supported)) return false
        val last = CitizenPoint(from.x + dx * .75, from.y, from.z + dz * .75)
        val lastDirect = supported(last, true)
        if (!lastDirect && !citizenWalkingContact(last, supported)) return false
        if (!firstDirect && !lastDirect &&
            (!citizenWalkingSupported(CitizenPoint(from.x + dx / 3, from.y, from.z + dz / 3), supported) ||
             !citizenWalkingSupported(CitizenPoint(to.x - dx / 3, to.y, to.z - dz / 3), supported))) return false
        // At an outer corner the other block can carry the quarter sample but not the approach to the centre.
        return (firstDirect || citizenWalkingSupported(CitizenPoint(from.x + dx * .125, from.y, from.z + dz * .125), supported)) &&
            (lastDirect || citizenWalkingSupported(CitizenPoint(to.x - dx * .125, to.y, to.z - dz * .125), supported))
    }
    val endpoint = if (movingEnd) null else { point: CitizenPoint -> supported(point, true) }
    return citizenFlatSupportClear(from, to, endpoint) { citizenWalkingSupported(it, supported) }
}

internal fun citizenWalkingSupported(world: World, point: CitizenPoint): Boolean =
    citizenWalkingSupported(point) { sample, allowClimbable -> citizenPacketSupported(world, sample, allowClimbable) }

/** Offset starts can cross both halves of a stair before leaving its column.
 * Adjacent centre-to-centre grid edges still have only the block boundary between their ends. */
internal fun citizenFlatSupportClear(from: CitizenPoint, to: CitizenPoint, endpointSupport: ((CitizenPoint) -> Boolean)? = null,
                                    supported: (CitizenPoint) -> Boolean): Boolean {
    val dx = to.x - from.x
    val dz = to.z - from.z
    if (from.y == to.y && from.x == floor(from.x) + .5 && from.z == floor(from.z) + .5 &&
        to.x == floor(to.x) + .5 && to.z == floor(to.z) + .5 &&
        (dx == 0.0 || abs(dx) == 1.0) && (dz == 0.0 || abs(dz) == 1.0) && (dx != 0.0 || dz != 0.0)) {
        // Adjacent centres cross only t=.5 on either axis, including diagonal corners.
        return (endpointSupport ?: supported)(to) &&
            supported(CitizenPoint(from.x + dx * .25, from.y, from.z + dz * .25)) &&
            supported(CitizenPoint(from.x + dx * .75, from.y, from.z + dz * .75))
    }
    // A movement frame crosses at most one half-block boundary per axis.
    // Keep the same ordered midpoints, including nearly coincident corner hits.
    if (abs(dx) <= .5 && abs(dz) <= .5) {
        fun crossing(start: Double, end: Double): Double {
            if (start == end) return 1.0
            val edge = floor(min(start, end) * 2) + 1
            val t = (edge * .5 - start) / (end - start)
            return if (t > 0.0 && t < 1.0) t else 1.0
        }
        fun interval(first: Double, second: Double): Boolean {
            val t = (first + second) / 2
            return second - first <= .000000001 || supported(CitizenPoint(from.x + dx * t, from.y, from.z + dz * t))
        }
        val x = crossing(from.x, to.x)
        val z = crossing(from.z, to.z)
        val first = min(x, z)
        val second = max(x, z)
        return (endpointSupport ?: supported)(to) && interval(.0, first) && interval(first, second) && interval(second, 1.0)
    }
    val boundaries = sortedSetOf(0.0, 1.0)
    for ((start, end) in listOf(from.x to to.x, from.z to to.z)) {
        if (start == end) continue
        for (edge in floor(min(start, end) * 2).toInt() + 1..floor(max(start, end) * 2).toInt()) {
            val fraction = (edge * .5 - start) / (end - start)
            if (fraction > 0.0 && fraction < 1.0) boundaries += fraction
        }
    }
    return (endpointSupport ?: supported)(to) && boundaries.zipWithNext().all { (first, second) ->
        val fraction = (first + second) / 2
        // The two axes can report the same grid corner a few floating-point units apart.
        second - first <= .000000001 || supported(CitizenPoint(from.x + (to.x - from.x) * fraction, from.y,
            from.z + (to.z - from.z) * fraction))
    }
}

/** Only the synchronous forward and return walk of a single road projection may share these native reads. */
internal class CitizenRoadHeat(val world: World) {
    private val cells = hashMapOf<CivPosition, Boolean>()
    fun lit(x: Int, y: Int, z: Int): Boolean = cells.getOrPut(CivPosition(x, y, z)) {
        citizenCampfireLit(world.getBlockAt(x, y, z))
    }
}

/** Low campfire collision shapes are solid footholds but unsafe for the whole resident body. */
internal fun citizenPacketCampfireClear(world: World, point: CitizenPoint, from: CitizenPoint? = null,
                                       halfWidth: Double = .299, height: Double = 1.8): Boolean =
    citizenPacketCampfireClear(world, point, from, halfWidth, height, null)

private fun citizenPacketCampfireClear(world: World, point: CitizenPoint, from: CitizenPoint?,
                                       halfWidth: Double, height: Double, heat: CitizenRoadHeat?): Boolean {
    fun bodyAt(at: CitizenPoint) = BoundingBox(at.x - halfWidth, at.y - .001, at.z - halfWidth,
        at.x + halfWidth, at.y + height - .001, at.z + halfWidth)
    val body = bodyAt(point)
    val occupied = from?.let(::bodyAt)
    val minimumY = world.minHeight
    val maximumY = world.maxHeight
    return citizenColumnsClear(world, body.minX, body.maxX, body.minZ, body.maxZ) { x, z ->
        for (y in floor(body.minY).toInt()..floor(body.maxY).toInt()) {
            if (y !in minimumY until maximumY) return false
            if ((heat?.lit(x, y, z) ?: citizenCampfireLit(world.getBlockAt(x, y, z))) &&
                // An already exposed resident may leave its occupied fire cell, never enter a new one.
                occupied?.overlaps(BoundingBox(x.toDouble(), y.toDouble(), z.toDouble(), x + 1.0, y + 1.0, z + 1.0)) != true) return false
        }
    }
}

/**
 * A lowered path to a full block, or a full block to the next carpeted level,
 * spans 17/16. A few thousandths account for observed rounded feet Y.
 * Native support, full-body sweeps and permissions remain separate checks.
 */
internal fun citizenStepHeightAllowed(fromY: Double, toY: Double): Boolean {
    val lower = min(fromY, toY)
    val upper = max(fromY, toY)
    if (upper - lower <= 1.01) return true
    if (upper - lower > 17.0 / 16.0 + .005) return false
    val lowerOffset = lower - kotlin.math.round(lower)
    val upperOffset = upper - kotlin.math.round(upper)
    return abs(lowerOffset + 1.0 / 16.0) <= .005 && abs(upperOffset) <= .005 ||
        abs(lowerOffset) <= .005 && abs(upperOffset - 1.0 / 16.0) <= .005
}

internal fun citizenPacketStepClear(world: World, from: CitizenPoint, to: CitizenPoint, allowDoors: Boolean,
                                   collision: ((Int, Int, Int) -> CitizenCollisionSnapshot)? = null): Boolean {
    return citizenPacketStepClear(world, from, to, allowDoors, collision, null)
}

internal fun citizenPacketStepClear(world: World, from: CitizenPoint, to: CitizenPoint, allowDoors: Boolean,
                                   collision: ((Int, Int, Int) -> CitizenCollisionSnapshot)?, heat: CitizenRoadHeat?): Boolean {
    if (!citizenStepHeightAllowed(from.y, to.y)) return false
    if (from.y == to.y) return citizenSegmentClear(world, from, to, allowDoors, from, 1.8, collision, collision == null, heat)
    val captured = collision ?: citizenMovementCollision(world, from, to)
    val high = max(from.y, to.y)
    val aboveFrom = CitizenPoint(from.x, high, from.z)
    val aboveTo = CitizenPoint(to.x, high, to.z)
    fun clear(a: CitizenPoint, b: CitizenPoint) =
        citizenSegmentClear(world, a, b, allowDoors, from, 1.8, captured, native = collision == null, heat = heat)
    return clear(from, aboveFrom) && clear(aboveFrom, aboveTo) && clear(aboveTo, to)
}

/** Interpolation is monotone. Check its rounded endpoint too, so no sample can reach an unvisited column. */
private fun citizenSweepCoversColumns(from: CitizenPoint, to: CitizenPoint): Boolean =
    from.x + (to.x - from.x) == to.x && from.z + (to.z - from.z) == to.z

internal fun citizenLevelSweepCoversSamples(from: CitizenPoint, to: CitizenPoint): Boolean =
    from.y == to.y && citizenSweepCoversColumns(from, to)

/** One synchronous native check; never retained across a door/action callback or movement frame. */
private fun citizenMovementCollision(world: World, from: CitizenPoint, to: CitizenPoint, bodyHeight: Double = 1.8):
    ((Int, Int, Int) -> CitizenCollisionSnapshot)? {
    if (!from.x.isFinite() || !from.y.isFinite() || !from.z.isFinite() ||
        !to.x.isFinite() || !to.y.isFinite() || !to.z.isFinite()) return null
    val minX = floor(min(from.x, to.x) - .299).toInt()
    val feet = min(from.y, to.y)
    val minY = (floor(feet + .001).toInt().toLong() - 1).coerceAtLeast(world.minHeight.toLong()).toInt()
    val minZ = floor(min(from.z, to.z) - .299).toInt()
    val maxX = floor(max(from.x, to.x) + .299).toInt()
    val maxY = floor(max(from.y, to.y) + bodyHeight - .001).toInt()
    val maxZ = floor(max(from.z, to.z) + .299).toInt()
    val width = maxX.toLong() - minX + 1
    val height = maxY.toLong() - minY + 1
    val depth = maxZ.toLong() - minZ + 1
    // Ordinary movement fits at most 4 x 4 x 5 cells. Longer callers keep the native fallback.
    if (width !in 1..80 || height !in 1..80 || depth !in 1..80 || width * height * depth > 80) return null
    val cells = arrayOfNulls<CitizenCollisionSnapshot>((width * height * depth).toInt())
    val rows = height.toInt()
    val columns = depth.toInt()
    return { x, y, z ->
        if (x !in minX..maxX || y !in minY..maxY || z !in minZ..maxZ) {
            // Preserve native reads if interpolation rounding reaches a boundary outside the envelope.
            citizenCollisionSnapshot(world, x, y, z)
        } else {
            val index = ((x - minX) * rows + y - minY) * columns + z - minZ
            cells[index] ?: citizenCollisionSnapshot(world, x, y, z, feet).also { cells[index] = it }
        }
    }
}

internal fun citizenPacketSegmentClear(world: World, from: CitizenPoint, to: CitizenPoint, allowDoors: Boolean,
                                      occupied: CitizenPoint, collision: ((Int, Int, Int) -> CitizenCollisionSnapshot)?): Boolean =
    citizenPacketSegmentClear(world, from, to, allowDoors, occupied, 1.8, collision)

internal fun citizenPacketSegmentClear(world: World, from: CitizenPoint, to: CitizenPoint, allowDoors: Boolean,
                                      occupied: CitizenPoint, height: Double, collision: ((Int, Int, Int) -> CitizenCollisionSnapshot)?): Boolean =
    citizenSegmentClear(world, from, to, allowDoors, occupied, height, collision, native = collision == null)

private fun citizenSegmentClear(world: World, from: CitizenPoint, to: CitizenPoint, allowDoors: Boolean,
                                occupied: CitizenPoint, height: Double, collision: ((Int, Int, Int) -> CitizenCollisionSnapshot)?,
                                native: Boolean, heat: CitizenRoadHeat? = null): Boolean {
    // Both ends of a short rounded corner can be clear while its middle clips a
    // thin door panel. Sweep the same body used below through native block boxes.
    val obstacles = mutableListOf<BoundingBox>()
    val feet = min(from.y, to.y)
    val feetRow = floor(feet + .001).toInt()
    val minimumY = world.minHeight
    if (feetRow < minimumY) return false
    val maximumY = world.maxHeight
    val captured = collision ?: citizenMovementCollision(world, from, to, height)
    // The full sweep includes the row below the feet, so it covers the heat check too.
    // Caller-supplied shapes can change between samples or hide a real campfire.
    val covered = native && captured != null && feetRow > minimumY &&
        from.y + (to.y - from.y) == to.y && citizenSweepCoversColumns(from, to)
    var campfire = false
    val ready = citizenColumnsClear(world, min(from.x, to.x) - .299, max(from.x, to.x) + .299,
        min(from.z, to.z) - .299, max(from.z, to.z) + .299, dynamic = !native) { x, z ->
        for (y in max(minimumY, feetRow - 1)..floor(max(from.y, to.y) + height - .001).toInt()) {
            if (y !in minimumY until maximumY) return false
            val state = captured?.invoke(x, y, z) ?: citizenCollisionSnapshot(world, x, y, z)
            if (state.campfire) campfire = true
            if (state.liquid) obstacles += BoundingBox(x.toDouble(), y.toDouble(), z.toDouble(), x + 1.0, y + 1.0, z + 1.0)
            else if (!allowDoors || !state.door || y == feetRow && citizenSidePassage(from, to, x, z)) for (index in state.boxes.indices) {
                val box = state.boxes[index]
                // The swept body starts .001 above the feet, including on lowered paths.
                if (!covered || box.maxY > feet) obstacles += box
            }
        }
    }
    if (!ready) return false
    val checkHeat = !covered || campfire
    if (!checkHeat && obstacles.isEmpty()) return true
    if (citizenSlideBody(org.bukkit.util.Vector(from.x, from.y + .001, from.z),
            org.bukkit.util.Vector(to.x, to.y + .001, to.z), .299, height - .002, .299, obstacles) != null) return false
    val distance = sqrt(from.distanceSquared(to))
    val samples = kotlin.math.ceil(distance / .15).toInt().coerceIn(1, 16)
    for (index in 1..samples) {
        val t = index.toDouble() / samples
        val point = CitizenPoint(from.x + (to.x - from.x) * t,
            from.y + (to.y - from.y) * t,
            from.z + (to.z - from.z) * t)
        if (!citizenPacketBodyClear(world, point, allowDoors, height = height, collision = captured)) return false
        if (checkHeat && !citizenPacketCampfireClear(world, point, occupied, .299, height, heat)) return false
    }
    return true
}
