package ru.arc.civs

import org.bukkit.Location
import org.bukkit.World
import org.bukkit.util.BoundingBox
import kotlin.math.abs
import kotlin.math.floor

internal fun citizenStandable(world: World, point: CivPosition): Boolean =
    citizenStandingY(world, point).isFinite()

/** Reuse the native top already checked for a low covering. Keep the hot boolean probe unboxed. */
private fun citizenStandingY(world: World, point: CivPosition): Double {
    if (!citizenChunkReady(world, point.x shr 4, point.z shr 4) ||
        point.y <= world.minHeight || point.y + 1 >= world.maxHeight ||
        !citizenPacketCampfireClear(world, point.point())) return Double.NaN
    val feet = world.getBlockAt(point.x, point.y, point.z)
    val head = world.getBlockAt(point.x, point.y + 1, point.z)
    val floor = world.getBlockAt(point.x, point.y - 1, point.z)
    val support = floor.boundingBox
    val base = point.y.toDouble()
    if (feet.type == org.bukkit.Material.LADDER || head.type == org.bukkit.Material.LADDER)
        return if (citizenPacketBodyClear(world, point.point(), false) && citizenPacketSupported(world, point.point()))
            base else Double.NaN
    val top = when {
        feet.isPassable -> base
        feet.type.name.endsWith("_CARPET") -> feet.boundingBox.maxY
        else -> return Double.NaN
    }
    if (top < base || top > base + .125 || feet.isLiquid || !head.isPassable || head.isLiquid ||
        floor.isLiquid || support.maxY < base - .125 ||
        support.minX > point.x + .2 || support.maxX < point.x + .8 ||
        support.minZ > point.z + .2 || support.maxZ < point.z + .8) return Double.NaN
    return top
}

internal fun citizenSpawnFeet(world: World, point: CivPosition): CitizenPoint? {
    val y = citizenStandingY(world, point)
    if (!y.isFinite()) return null
    val feet = CitizenPoint(point.x + .5, y, point.z + .5)
    if (y > point.y && (!citizenPacketSupported(world, feet) || !citizenPacketBodyClear(world, feet, false))) return null
    return feet
}

/** Storage retains its admitted cell while the native collision top owns the actual feet. */
internal fun citizenStorageStanding(world: World, point: CivPosition, feet: Location): Boolean {
    if (feet.world?.uid != world.uid || !citizenChunkReady(world, point.x shr 4, point.z shr 4) ||
        point.y <= world.minHeight || point.y + 1 >= world.maxHeight ||
        feet.y < point.y || feet.y >= point.y + 1.0) return false
    val at = feet.point()
    if (feet.y == point.y.toDouble()) {
        if (!citizenStandable(world, point)) return false
    } else {
        val x = floor(feet.x).toInt()
        val z = floor(feet.z).toInt()
        val y = citizenSupportY(feet.y)
        if (!citizenChunkReady(world, x shr 4, z shr 4)) return false
        val support = world.getBlockAt(x, y, z)
        if (support.isLiquid || citizenRouteOpenable(support.blockData) != null ||
            support.collisionShape.boundingBoxes.none { abs(y + it.maxY - feet.y) <= .001 &&
                feet.x - x in it.minX..it.maxX && feet.z - z in it.minZ..it.maxZ }) return false
        // Preserve the integer standing contract's .6-wide support footprint, including cell seams.
        for (dx in listOf(-.3, .3)) for (dz in listOf(-.3, .3))
            if (!citizenPacketSupported(world, CitizenPoint(feet.x + dx, feet.y, feet.z + dz), false)) return false
    }
    return citizenPacketSupported(world, at) && citizenPacketCampfireClear(world, at) &&
        citizenPacketBodyClear(world, at, false)
}

/** At most the admitted cell and its substrate; no material whitelist or extra route search. */
internal fun citizenStorageFeet(world: World, point: CivPosition): Location? {
    if (!citizenChunkReady(world, point.x shr 4, point.z shr 4) ||
        point.y <= world.minHeight || point.y + 1 >= world.maxHeight) return null
    val base = point.location(world)
    val floor = world.getBlockAt(point.x, point.y - 1, point.z)
    if (citizenStorageStanding(world, point, base) &&
        (abs(floor.boundingBox.maxY - base.y) <= .001 || !citizenPacketSupported(world, base.point(), false))) return base
    return listOf(point.y - 1, point.y).flatMap { y ->
        world.getBlockAt(point.x, y, point.z).collisionShape.boundingBoxes.map { y + it.maxY }
    }.filter { it > point.y + .001 && it < point.y + 1.0 }.distinct().sorted().asSequence()
        .map { base.clone().apply { y = it } }.firstOrNull { citizenStorageStanding(world, point, it) }
}

internal data class CitizenSleepPose(val position: Location, val bounds: org.bukkit.util.BoundingBox)

/** A sleeping floor keeps its authored plane; native collision geometry owns the exact feet. */
internal fun citizenSleepFeet(world: World, point: CivPosition, offsetX: Double = 0.0, offsetZ: Double = 0.0): Location? {
    if (!citizenChunkReady(world, point.x shr 4, point.z shr 4) ||
        point.y <= world.minHeight || point.y + 1 >= world.maxHeight) return null
    val heights = ArrayList<Double>(2)
    for (y in point.y - 1..point.y) for (box in world.getBlockAt(point.x, y, point.z).collisionShape.boundingBoxes) {
        val top = y + box.maxY
        if (abs(top - point.y) < 1.0 && top !in heights) heights.add(top)
    }
    heights.sortBy { abs(it - point.y) }
    for (top in heights) {
        val feet = Location(world, point.x + .5 + offsetX, top, point.z + .5 + offsetZ)
        if (citizenSleepStanding(world, point, feet)) return feet
    }
    return null
}

private val sleepFootOffsets = doubleArrayOf(-.3, .3)

internal fun citizenSleepStanding(world: World, floor: CivPosition, feet: Location): Boolean {
    if (feet.world?.uid != world.uid || feet.blockX != floor.x || feet.blockZ != floor.z ||
        !citizenChunkReady(world, floor.x shr 4, floor.z shr 4) || abs(feet.y - floor.y) >= 1.0 ||
        feet.y <= world.minHeight || feet.y + 1.8 >= world.maxHeight) return false
    val y = citizenSupportY(feet.y)
    val support = world.getBlockAt(floor.x, y, floor.z)
    if (support.isLiquid || support.type in CITIZEN_LEISURE_HAZARDS || citizenRouteOpenable(support.blockData) != null ||
        support.collisionShape.boundingBoxes.none { abs(y + it.maxY - feet.y) <= .001 &&
            feet.x - floor.x in it.minX..it.maxX && feet.z - floor.z in it.minZ..it.maxZ }) return false
    val fullFloor = civsFixedTerrainFloor(support.type)
    for (dx in sleepFootOffsets) for (dz in sleepFootOffsets) {
        val x = feet.x + dx
        val z = feet.z + dz
        // The centre already proved this full top. An offset may still cross onto another block.
        if (fullFloor && floor(x).toInt() == floor.x && floor(z).toInt() == floor.z) continue
        if (!citizenPacketSupported(world, CitizenPoint(x, feet.y, z), false)) return false
    }
    val centre = feet.point()
    return citizenPacketSupported(world, centre, false) && citizenPacketCampfireClear(world, centre) &&
        citizenPacketBodyClear(world, centre, false)
}

/** The whole lying envelope, including animated arm/armour margins, belongs to one strict room plane. */
internal fun citizenSleepRoom(floors: Set<CivPosition>, floorY: Int, feet: Location, body: BoundingBox): Boolean =
    abs(feet.y - floorY) < 1.0 &&
        (floor(body.minX).toInt()..floor(body.maxX - 1e-7).toInt()).all { x ->
            (floor(body.minZ).toInt()..floor(body.maxZ - 1e-7).toInt()).all { z -> CivPosition(x, floorY, z) in floors }
        }

internal fun citizenStandingBounds(feet: Location, scale: Double): BoundingBox = BoundingBox(
    feet.x - .3 * scale, feet.y, feet.z - .3 * scale,
    feet.x + .3 * scale, feet.y + 1.8 * scale, feet.z + .3 * scale)

private class SleepFacing(val yaw: Float, val minX: Double, val minZ: Double, val maxX: Double, val maxZ: Double)

// Rotate only the local mesh once. Every probe still scales and places it at the exact live feet.
private val sleepFacings = Array(4) { turn ->
    val yaw = turn * 90f
    val radians = Math.toRadians(yaw.toDouble())
    val cos = kotlin.math.cos(radians)
    val sin = kotlin.math.sin(radians)
    // The armoured hand reaches .591 blocks sideways during the sleeping idle animation.
    val corners = listOf(-1.96, .07).flatMap { x -> listOf(-.62, .62).map { z ->
        (x * cos + z * sin) to (-x * sin + z * cos)
    } }
    SleepFacing(yaw, corners.minOf { it.first }, corners.minOf { it.second },
        corners.maxOf { it.first }, corners.maxOf { it.second })
}

/** Native 1.21.11 sleeping mesh: head toward -X at yaw zero, .9375 model scale.
 * Include outer skin/armour layers and lift the pose above the actual floor. No fake bed metadata. */
internal fun citizenSleepPose(world: World, feet: Location, scale: Double, floorLift: Double = 0.0,
                             available: (BoundingBox) -> Boolean = { true }): CitizenSleepPose? {
    val stance = feet.point()
    if (!citizenPacketSupported(world, stance, allowClimbable = false) ||
        !citizenPacketBodyClear(world, stance, false)) return null
    val origin = feet.clone().add(0.0, (.32 + floorLift) * scale + .01, 0.0)
    for (facing in sleepFacings) {
        val box = BoundingBox(origin.x + facing.minX * scale, origin.y - .31 * scale, origin.z + facing.minZ * scale,
            origin.x + facing.maxX * scale, origin.y + .31 * scale, origin.z + facing.maxZ * scale)
        if (available(box) && citizenSleepClear(world, box))
            return CitizenSleepPose(origin.apply { yaw = facing.yaw; pitch = 0f }, box)
    }
    return null
}

internal fun citizenSleepClear(world: World, body: BoundingBox): Boolean =
    citizenColumnsClear(world, body.minX, body.maxX, body.minZ, body.maxZ) { x, z ->
        for (y in floor(body.minY).toInt()..floor(body.maxY).toInt()) {
            if (y !in world.minHeight until world.maxHeight) return false
            val block = world.getBlockAt(x, y, z)
            val type = block.type
            if (type.isAir) continue
            if (block.isLiquid || type in CITIZEN_LEISURE_HAZARDS ||
                block.collisionShape.boundingBoxes.any { it.clone().shift(x.toDouble(), y.toDouble(), z.toDouble()).overlaps(body) }) return false
        }
    }

internal fun citizenShelterTarget(city: Settlement, worker: CivWorker, safe: (CivPosition) -> Boolean): CivPosition? =
    citizenShelterCandidates(city, worker).take(80).firstOrNull(safe)

/** Cheap bounded coordinates; the actor admits at most 80 native probes per shelter search pulse. */
internal fun citizenShelterCandidates(city: Settlement, worker: CivWorker): List<CivPosition> {
    val home = citizenHomeBuilding(city, worker) ?: return emptyList()
    val origin = home.control ?: home.entrance
    return buildSet {
        // Keep the established nearby cardinal preference before admitting additional
        // floor positions; the latter make room for several non-overlapping bodies.
        for (dy in listOf(0, 1, -1, 2, -2)) for (r in 1..4)
            for ((dx, dz) in listOf(r to 0, 0 to r, -r to 0, 0 to -r)) {
                val point = CivPosition(origin.x + dx, origin.y + dy, origin.z + dz)
                if (home.bounds.contains(point.x, point.y, point.z)) add(point)
            }
        for (dy in listOf(0, 1, -1, 2, -2)) for (r in 1..4) for (dx in -r..r) for (dz in -r..r) {
            if (maxOf(abs(dx), abs(dz)) != r) continue
            val point = CivPosition(origin.x + dx, origin.y + dy, origin.z + dz)
            if (home.bounds.contains(point.x, point.y, point.z)) add(point)
        }
    }.toList()
}
