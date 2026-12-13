package ru.arc.civs

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import org.bukkit.Bukkit
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.type.Door
import org.bukkit.block.data.type.Gate
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector
import ru.arc.paper.npc.PacketPlayerNpc
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor

internal fun citizenControlBuilding(city: Settlement, point: CivPosition): CivBuilding? =
    civsProtectedBuildings(city).firstOrNull { it.control == point }

/** A control is furniture, including for the worker whose route enters that building. */
internal fun citizenControlClear(city: Settlement, feet: CivPosition): Boolean =
    civsProtectedBuildings(city).none { it.control?.let { control -> citizenControlBlocksFeet(control, feet) } == true }

internal fun citizenControlStepClear(city: Settlement, from: CitizenPoint, to: CitizenPoint): Boolean =
    civsProtectedBuildings(city).none { it.control?.let { control -> citizenControlBlocksStep(control, from, to) } == true }

/** A route uses the exact controls of its admitted city geometry, including a planned building. */
internal class CitizenRouteControls(city: Settlement) {
    private val controls = civsProtectedBuildings(city).mapNotNull(CivBuilding::control).toList()
    // Include the resident's width on both sides of a chunk boundary. Most candidate
    // steps stay within one chunk and need only its small, immutable set of controls.
    private val byChunk = Long2ObjectOpenHashMap<MutableList<CivPosition>>()

    init {
        for (p in controls) for (x in chunk(p.x - .3)..chunk(p.x + 1.3))
            for (z in chunk(p.z - .3)..chunk(p.z + 1.3)) {
                val key = civsTerrainKey(x, z)
                (byChunk[key] ?: arrayListOf<CivPosition>().also { byChunk.put(key, it) }).add(p)
            }
    }

    private fun chunk(coordinate: Double) = floor(coordinate).toInt() shr 4

    fun clear(feet: CivPosition): Boolean {
        val local = byChunk[civsTerrainKey(feet.x shr 4, feet.z shr 4)] ?: return true
        for (index in local.indices) if (citizenControlBlocksFeet(local[index], feet)) return false
        return true
    }

    fun stepClear(from: CitizenPoint, to: CitizenPoint): Boolean {
        val x = chunk(from.x)
        val z = chunk(from.z)
        val candidates = if (x == chunk(to.x) && z == chunk(to.z)) byChunk[civsTerrainKey(x, z)] ?: return true else controls
        for (index in candidates.indices) if (citizenControlBlocksStep(candidates[index], from, to)) return false
        return true
    }
}

private fun citizenControlBlocksFeet(control: CivPosition, feet: CivPosition): Boolean =
    feet.x == control.x && feet.z == control.z && feet.y.toLong() in control.y.toLong()..(control.y.toLong() + 1)

/** Include the native player's width so a diagonal corner cannot turn a barrel into a shortcut. */
private fun citizenControlBlocksStep(p: CivPosition, from: CitizenPoint, to: CitizenPoint): Boolean {
    if (maxOf(from.x, to.x) < p.x - .3 || minOf(from.x, to.x) > p.x + 1.3 ||
        maxOf(from.y, to.y) < p.y - 1.8 || minOf(from.y, to.y) > p.y + 1.01 ||
        maxOf(from.z, to.z) < p.z - .3 || minOf(from.z, to.z) > p.z + 1.3) return false
    val obstacle = BoundingBox(p.x - .3, p.y - 1.8, p.z - .3, p.x + 1.3, p.y + 1.01, p.z + 1.3)
    if (obstacle.contains(to.x, to.y, to.z)) return true
    if (obstacle.contains(from.x, from.y, from.z)) return false
    val delta = Vector(to.x - from.x, to.y - from.y, to.z - from.z)
    val distance = delta.length()
    return distance > 0 && obstacle.rayTrace(Vector(from.x, from.y, from.z), delta.normalize(), distance) != null
}

internal data class CitizenGateLeg(val gate: UUID, val approach: CivPosition, val feet: CitizenPoint?)
internal data class CitizenEntranceRetry(val token: CitizenToken, val target: CivPosition, val attempted: Set<UUID>)

/** Break a distant shelter trip at the actual doorway of the room being left or entered. */
internal fun citizenShelterEntrance(city: Settlement, home: CivBuilding, from: Location, target: CivPosition,
                                   tried: Set<UUID>): Pair<CivBuilding, CitizenPoint>? {
    val origin = from.point()
    if (origin.distanceSquared(target.point()) < CITIZEN_EARLY_WALK_DISTANCE_SQUARED ||
        home.bounds.contains(from.blockX, from.blockY, from.blockZ)) return null
    val world = from.world ?: return null
    for (building in listOfNotNull(citizenDepartureBuilding(city, from), home)) {
        if (building.id in tried || building.entrance == target || !citizenControlClear(city, building.entrance)) continue
        val feet = CivsControlRouteProof.standing(world, building.entrance, allowDoors = true) ?: continue
        if (!citizenNearEndpoint(origin, feet)) return building to feet
    }
    return null
}

internal fun citizenDepartureBuilding(city: Settlement, at: Location): CivBuilding? =
    citizenDepartureBuilding(city, at, stroll = false)

internal fun citizenDepartureBuilding(city: Settlement, at: Location, stroll: Boolean): CivBuilding? =
    city.buildings.singleOrNull { b ->
        if (b.type.isInfrastructure || b.type == BuildingType.DECORATION ||
            !b.bounds.contains(at.blockX, at.blockY, at.blockZ)) return@singleOrNull false
        citizenMayLeaveBuilding(city, b, stroll)
    }

internal fun citizenMayLeaveBuilding(city: Settlement, building: CivBuilding, stroll: Boolean): Boolean {
    if (building.phase != BuildingPhase.ACTIVE) return stroll && citizenFoundingCamp(city, building)
    val order = city.constructionOrder(building.id) ?: return true
    // A sleeping resident may still be inside an occupied home when the upgrade begins.
    // Do not extend the departure permission to a new plot or a moved entrance.
    val planned = order.plannedBuilding
    return stroll && (building.type == BuildingType.TOWN_HALL || building.type.isResidence) && planned?.id == building.id &&
        planned.type == building.type && planned.bounds == building.bounds && planned.entrance == building.entrance
}

/** Choose a loaded public exit if possible. An unobserved exit asks the chunk owner for its approach. */
internal fun citizenGateLeg(world: World, territory: CivRouteTerritory, from: CitizenPoint, target: CivPosition,
                           reach: Double, range: Int, tried: Set<UUID>): CitizenGateLeg? {
    var waiting: CitizenGateLeg? = null
    for (exit in territory.gateExits(from, target, reach)) {
        if (exit.gate in tried || !citizenRouteWithinReach(from, exit.approach.point(), range) ||
            !citizenRouteWithinReach(exit.approach.point(), target.point(), range)) continue
        if (!citizenChunkReady(world, exit.transit.x shr 4, exit.transit.z shr 4) ||
            !citizenChunkReady(world, exit.approach.x shr 4, exit.approach.z shr 4)) {
            if (waiting == null) waiting = CitizenGateLeg(exit.gate, exit.approach, null)
            continue
        }
        val transit = CivsControlRouteProof.standing(world, exit.transit, allowDoors = true) ?: continue
        val feet = CivsControlRouteProof.standing(world, exit.approach, allowDoors = true, previous = transit) ?: continue
        if (!CitizenChunks.between(kotlin.math.floor(from.x).toInt(), kotlin.math.floor(from.z).toInt(),
                exit.approach.x, exit.approach.z).ready(world)) {
            if (waiting == null) waiting = CitizenGateLeg(exit.gate, exit.approach, null)
            continue
        }
        return CitizenGateLeg(exit.gate, exit.approach, feet)
    }
    return waiting
}

/** One real barrel, at most twenty-four supported adjacent cells; never its top or another building's interior. */
internal fun citizenStorageTarget(city: Settlement, own: CivBuilding, world: World,
    safe: (CivPosition) -> Boolean = { citizenStandable(world, it) }): CivPosition? {
    val control = own.control ?: return null
    if (world.uid != city.worldId || !citizenStorageReady(world, control)) return null
    val sides = listOf(listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1), listOf(1 to 1, -1 to 1, 1 to -1, -1 to -1))
    for (offsets in sides) for (dy in listOf(0, 1, -1)) for ((dx, dz) in offsets) {
        val coordinates = listOf(control.x.toLong() + dx, control.y.toLong() + dy, control.z.toLong() + dz)
        if (coordinates.any { it !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }) continue
        val point = CivPosition(coordinates[0].toInt(), coordinates[1].toInt(), coordinates[2].toInt())
        if (city.contains(point.x, point.z) &&
            civsProtectedBuildings(city).none { it.id != own.id && it.bounds.contains(point.x, point.y, point.z) } &&
            citizenControlClear(city, point) && safe(point)) return point
    }
    return null
}

internal fun citizenCollectionIdle(plan: CitizenPlan, phase: CitizenPhase): Boolean = plan.courier == null &&
    phase !in setOf(CitizenPhase.WORKING, CitizenPhase.READY, CitizenPhase.DELIVERING, CitizenPhase.PICKING_UP) &&
    plan.idleReason in setOf("unassigned", "waiting-orders", "waiting-growth", "no-construction", "building-unavailable")

/** A route ends beside the real container; the final native ray remains authoritative at deposit time. */
internal fun citizenCollectedHomeTarget(city: Settlement, home: CivBuilding, world: World, target: CivPosition,
    preferred: CivPosition? = null, safe: (CivPosition) -> Boolean = { true }): CivPosition? {
    if (!citizenChunkReady(world, target.x shr 4, target.z shr 4)) return null
    val levels = listOf(home.entrance.y, target.y, target.y - 1, target.y + 1, target.y - 2, target.y - 3).distinct()
    val candidates = buildList {
        preferred?.let(::add)
        for (y in levels) for ((dx, dz) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1))
            add(target.copy(x = target.x + dx, y = y, z = target.z + dz))
    }
    for (point in candidates) {
        if (citizenContainerStandingAllowed(city, home, point) && citizenStandable(world, point) &&
            citizenCanReachBlock(world, point.location(world).add(0.0, 1.5, 0.0), target, 3.0) && safe(point)) return point
    }
    return null
}

internal fun citizenContainerStandingAllowed(city: Settlement, building: CivBuilding, point: CivPosition): Boolean =
    city.contains(point.x, point.z) && citizenControlClear(city, point) &&
        city.buildings.none { it.id != building.id && it.bounds.contains(point.x, point.y, point.z) }

/** A fallback hint for a personal pickup when the usual adjacent approaches are unavailable. */
internal fun citizenNearbyFoodTarget(city: Settlement, building: CivBuilding, world: World, holder: CivPosition,
    free: (Location) -> Boolean = { true }): CivPosition? {
    if (!citizenChunkReady(world, holder.x shr 4, holder.z shr 4)) return null
    val reachSquared = CITIZEN_BLOCK_REACH * CITIZEN_BLOCK_REACH
    // Native feet can be fractional within the cell. Check the closest possible feet or eye before reading blocks.
    for (dy in FOOD_APPROACH_LEVELS) for (dx in -3..3) for (dz in -3..3) {
        val feetGapY = maxOf(0.0, abs(dy.toDouble()) - .5)
        val near = dx * dx + feetGapY * feetGapY + dz * dz <= reachSquared
        val eyeGapX = maxOf(0.0, abs(dx) - .5)
        val eyeGapY = maxOf(0.0, -(dy + 2.5), dy + .5)
        val eyeGapZ = maxOf(0.0, abs(dz) - .5)
        if (!near && eyeGapX * eyeGapX + eyeGapY * eyeGapY + eyeGapZ * eyeGapZ > reachSquared) continue
        val point = CivPosition(holder.x + dx, holder.y + dy, holder.z + dz)
        if (!citizenContainerStandingAllowed(city, building, point)) continue
        val feet = citizenStorageFeet(world, point) ?: continue
        if (civsCanReachContainer(feet, holder, nearbyFoodPickup = true) && free(feet)) return point
    }
    return null
}

private val FOOD_APPROACH_LEVELS = intArrayOf(0, -1, 1, -2, 2, -3, 3, -4, -5)

internal fun citizenCollectedItemTarget(city: Settlement, world: World, item: Location): CivPosition? {
    for (dy in listOf(0, 1, -1)) for ((dx, dz) in listOf(0 to 0, 1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
        val point = CivPosition(item.blockX + dx, item.blockY + dy, item.blockZ + dz)
        if (city.contains(point.x, point.z) && citizenControlClear(city, point) && citizenStandable(world, point)) return point
    }
    return null
}

internal fun citizenAtStorage(world: World, from: CitizenPoint, control: CivPosition): Boolean {
    if (!citizenStorageReady(world, control)) return false
    val dx = from.x - (control.x + 0.5)
    val dz = from.z - (control.z + 0.5)
    return abs(from.y - control.y) <= 1.5 && dx * dx + dz * dz <= 1.75 * 1.75 &&
        (kotlin.math.floor(from.x).toInt() != control.x || kotlin.math.floor(from.z).toInt() != control.z)
}

/** Batched actions keep one actual reachable focus (for example the trunk's lowest cut). */
internal fun citizenWorkFocus(work: CivWorldWork): CivPosition? {
    CivsMineSafety.adjacentLavaFrontier(work)?.let { return it }
    // A prepaid tree keeps its reachable root until the final batch, while earlier batches clear its crown.
    work.forestry?.let { progress ->
        val job = progress.job
        if (work.focus == job.root && job.root in job.roots && progress.next > job.next &&
            job.cells.takeLast(job.roots.size).any { job.position(it) == job.root }) return job.root
    }
    return (work.focus ?: work.changes.minByOrNull { it.position.point().distanceSquared(work.standing.point()) }?.position)
        ?.takeIf { focus -> work.changes.any { it.position == focus } || work.cropCare && work.focus == focus &&
            work.changes.all { it.position == focus.copy(y = focus.y - 1) } }
}

/** A short eye-to-block ray is the authority for work and storage access; no chunk is loaded. */
internal fun citizenCanReachBlock(npc: PacketPlayerNpc, target: CivPosition, reach: Double = CITIZEN_BLOCK_REACH): Boolean =
    npc.isValid && citizenCanReachBlock(npc.world, npc.location.clone().add(0.0, npc.eyeHeight, 0.0), target, reach)

internal const val CITIZEN_BLOCK_REACH = 3.0
internal const val CITIZEN_MINE_REACH = 4.5
internal const val CITIZEN_REMOTE_WORK_REACH = 12.0
internal fun citizenWorkReach(type: BuildingType?, work: CivWorldWork? = null): Double =
    if (work?.remoteWork == true && type in CivsWorksites.TYPES) CITIZEN_REMOTE_WORK_REACH
    else if (type == BuildingType.QUARRY) CITIZEN_MINE_REACH else CITIZEN_BLOCK_REACH

/** Planning uses the same ray contract as the observed actor and its durable receipt. */
internal fun citizenCanReachBlock(world: World, eye: Location, target: CivPosition, reach: Double = CITIZEN_BLOCK_REACH): Boolean =
    citizenReachableBlockPoint(world, eye, target, reach) != null

/** A block's centre can be hidden while one of its faces remains visible, notably below a ladder. */
internal fun citizenBlockAimPoints(eye: Location, target: CivPosition): List<Location> {
    if (!eye.x.isFinite() || !eye.y.isFinite() || !eye.z.isFinite()) return emptyList()
    val x0 = target.x + .001; val x1 = target.x + .999
    val y0 = target.y + .001; val y1 = target.y + .999
    val z0 = target.z + .001; val z1 = target.z + .999
    val x = eye.x.coerceIn(x0, x1)
    val y = eye.y.coerceIn(y0, y1)
    val z = eye.z.coerceIn(z0, z1)
    return listOf(Location(eye.world, target.x + .5, target.y + .5, target.z + .5),
        Location(eye.world, x, y0, z), Location(eye.world, x, y1, z),
        Location(eye.world, x0, y, z), Location(eye.world, x1, y, z),
        Location(eye.world, x, y, z0), Location(eye.world, x, y, z1)).distinct()
}

internal fun citizenReachableBlockPoint(world: World, eye: Location, target: CivPosition, reach: Double = CITIZEN_BLOCK_REACH,
    work: CivWorldWork? = null): Location? {
    if (eye.world != world || !eye.x.isFinite() || !eye.y.isFinite() || !eye.z.isFinite() ||
        target.y !in world.minHeight until world.maxHeight) return null
    val points = citizenBlockAimPoints(eye, target).filter { eye.distanceSquared(it) <= reach * reach }
    if (points.isEmpty() || !citizenBlockTraceReady(world, eye, target)) return null
    return points.firstOrNull { citizenTraceBlockPoint(world, eye, target, it, work) }
}

/** A single bounded sample; Worksites keeps its own cursor and shared eight-ray pulse budget. */
internal fun citizenCanReachBlockPoint(world: World, eye: Location, target: CivPosition, aim: Location,
    reach: Double = CITIZEN_BLOCK_REACH, work: CivWorldWork? = null): Boolean {
    if (aim.world != world || !aim.x.isFinite() || !aim.y.isFinite() || !aim.z.isFinite() ||
        aim.x < target.x || aim.x >= target.x + 1.0 || aim.y < target.y || aim.y >= target.y + 1.0 ||
        aim.z < target.z || aim.z >= target.z + 1.0 || eye.world != world ||
        eye.distanceSquared(aim) > reach * reach) return false
    return citizenBlockTraceReady(world, eye, target) && citizenTraceBlockPoint(world, eye, target, aim, work)
}

internal fun citizenBlockTraceReady(world: World, eye: Location, target: CivPosition): Boolean {
    if (eye.world != world || !eye.x.isFinite() || !eye.y.isFinite() || !eye.z.isFinite() ||
        target.y !in world.minHeight until world.maxHeight) return false
    for (x in (minOf(eye.blockX, target.x) shr 4)..(maxOf(eye.blockX, target.x) shr 4))
        for (z in (minOf(eye.blockZ, target.z) shr 4)..(maxOf(eye.blockZ, target.z) shr 4))
            if (!world.isChunkLoaded(x, z)) return false
    return true
}

private fun citizenTraceBlockPoint(world: World, eye: Location, target: CivPosition, aim: Location,
    work: CivWorldWork? = null): Boolean {
    val delta = aim.toVector().subtract(eye.toVector())
    val distance = delta.length()
    if (distance < .001) return true
    delta.multiply(1.0 / distance)
    val job = work?.takeIf {
        distance <= if (it.remoteWork) CITIZEN_REMOTE_WORK_REACH else CITIZEN_BLOCK_REACH
    }?.forestry?.job
    var travelled = 0.0
    // A twelve-block ray crosses fewer than 32 voxels. Natural foliage may obscure the
    // captured tree's animation, including a neighbouring crown; this never authorizes changing those leaves.
    repeat(if (job == null) 1 else 32) {
        val start = eye.clone().add(delta.clone().multiply(travelled))
        val hit = world.rayTraceBlocks(start, delta, distance - travelled, FluidCollisionMode.ALWAYS, true) ?: return true
        val block = hit.hitBlock ?: return false
        if (block.x == target.x && block.y == target.y && block.z == target.z) return true
        if (job == null) return false
        val leaves = block.blockData as? org.bukkit.block.data.type.Leaves
        if (leaves == null || leaves.isPersistent ||
            (leaves as? org.bukkit.block.data.Waterlogged)?.isWaterlogged == true) return false
        val exits = listOf(Triple(eye.x, delta.x, block.x), Triple(eye.y, delta.y, block.y), Triple(eye.z, delta.z, block.z))
            .mapNotNull { (origin, direction, cell) -> when {
                direction > .0000001 -> (cell + 1.0 - origin) / direction
                direction < -.0000001 -> (cell.toDouble() - origin) / direction
                else -> null
            } }.filter { it >= travelled }
        travelled = (exits.minOrNull() ?: return false) + .00001
        if (travelled >= distance) return true
    }
    return false
}

internal fun citizenStorageReady(world: World, control: CivPosition): Boolean =
    world.isChunkLoaded(control.x shr 4, control.z shr 4) &&
        world.getBlockAt(control.x, control.y, control.z).type == org.bukkit.Material.BARREL

internal fun citizenLookDirection(eye: Location, focus: Location): Pair<Float, Float> = eye.clone().let {
    it.direction = focus.toVector().subtract(eye.toVector())
    it.yaw to it.pitch
}

internal fun citizenWorkingTravel(plan: CitizenPlan, phase: CitizenPhase, sheltering: Boolean, purposefulDetour: Boolean = false): Boolean =
    !sheltering && (purposefulDetour || plan.idleReason in listOf(null, "placing") &&
        phase in setOf(CitizenPhase.TO_STORAGE, CitizenPhase.TO_WORK, CitizenPhase.RETURNING))

/** A cart belongs to an observed shipment, never to the resident's profession or idle wandering. */
internal fun citizenCourierCart(plan: CitizenPlan, phase: CitizenPhase, sheltering: Boolean): Boolean =
    plan.courier != null && plan.idleReason == null && !sheltering && phase in setOf(
        CitizenPhase.TO_WORK, CitizenPhase.WORKING, CitizenPhase.PICKUP_READY, CitizenPhase.PICKING_UP,
        CitizenPhase.RETURNING, CitizenPhase.READY, CitizenPhase.DELIVERING)

internal fun citizenDoorPair(world: World, point: CivPosition): Pair<org.bukkit.block.Block, org.bukkit.block.Block>? {
    if (point.y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(point.x shr 4, point.z shr 4)) return null
    val data = world.getBlockAt(point.x, point.y, point.z).blockData as? Door ?: return null
    val y = point.y - if (data.half == Bisected.Half.TOP) 1 else 0
    if (y < world.minHeight || y + 1 >= world.maxHeight) return null
    val lower = world.getBlockAt(point.x, y, point.z)
    val upper = world.getBlockAt(point.x, y + 1, point.z)
    val bottom = lower.blockData as? Door ?: return null
    val top = upper.blockData as? Door ?: return null
    if (lower.type != upper.type || bottom.half != Bisected.Half.BOTTOM || top.half != Bisected.Half.TOP ||
        bottom.facing != top.facing || bottom.hinge != top.hinge) return null
    return lower to upper
}

internal fun citizenDoorAllowed(city: Settlement, allowed: Set<UUID>, point: CivPosition): Boolean =
    city.pendingDeletion == null && citizenRouteCellAllowed(city, allowed, point.x, point.z)

/** A gate can overlap feet one block above its base; it has no upper half like a door. */
internal fun citizenOpenRouteDoors(city: Settlement, allowed: Set<UUID>, at: Location, destination: Location,
    blocked: (UUID, CivPosition) -> Boolean): Boolean =
    citizenOpenRouteDoors(city, allowed, at, destination, blocked) { _, _ -> }

internal fun citizenOpenRouteDoors(city: Settlement, allowed: Set<UUID>, at: Location, destination: Location,
    blocked: (UUID, CivPosition) -> Boolean,
    changed: (UUID, Collection<CivPosition>) -> Unit): Boolean {
    check(Bukkit.isPrimaryThread()) { "Resident passages require the server thread" }
    val world = destination.world ?: return false
    if (world.uid != city.worldId || at.world?.uid != world.uid ||
        !world.isChunkLoaded(destination.blockX shr 4, destination.blockZ shr 4)) return false
    val body = BoundingBox(destination.x - .299, destination.y + .001, destination.z - .299,
        destination.x + .299, destination.y + 1.799, destination.z + .299)
    return (-1..1).all { dy ->
        val point = CivPosition(destination.blockX, destination.blockY + dy, destination.blockZ)
        if (dy == -1) {
            if (point.y !in world.minHeight until world.maxHeight) return@all true
            val block = world.getBlockAt(point.x, point.y, point.z)
            if (block.blockData !is Gate || block.collisionShape.boundingBoxes.none {
                    body.overlaps(it.clone().shift(point.x.toDouble(), point.y.toDouble(), point.z.toDouble()))
                }) return@all true
        }
        citizenOpenRouteDoor(city, allowed, at, point, blocked, changed)
    }
}

/** Open only a nearby path door or gate; foreign footprints and rejected native events stay intact. */
internal fun citizenOpenRouteDoor(city: Settlement, allowed: Set<UUID>, at: Location, point: CivPosition,
    blocked: (UUID, CivPosition) -> Boolean): Boolean =
    citizenOpenRouteDoor(city, allowed, at, point, blocked) { _, _ -> }

internal fun citizenOpenRouteDoor(city: Settlement, allowed: Set<UUID>, at: Location, point: CivPosition,
    blocked: (UUID, CivPosition) -> Boolean,
    changed: (UUID, Collection<CivPosition>) -> Unit): Boolean {
    check(Bukkit.isPrimaryThread()) { "Resident passages require the server thread" }
    val world = at.world ?: return false
    if (world.uid != city.worldId || point.y !in world.minHeight until world.maxHeight ||
        !world.isChunkLoaded(point.x shr 4, point.z shr 4)) return false
    if (citizenRouteOpenable(world.getBlockAt(point.x, point.y, point.z).blockData) == null) return true
    fun passage() = if (!world.isChunkLoaded(point.x shr 4, point.z shr 4)) null else when (world.getBlockAt(point.x, point.y, point.z).blockData) {
        is Door -> citizenDoorPair(world, point)?.toList()
        is Gate -> listOf(world.getBlockAt(point.x, point.y, point.z))
        else -> null
    }
    val blocks = passage() ?: return false
    val materials = blocks.map { it.type }
    val lower = blocks.first()
    if (blocks.any { block ->
            val p = CivPosition(block.x, block.y, block.z)
            !citizenDoorAllowed(city, allowed, p) || blocked(world.uid, p)
        }) return false
    if (blocks.all { citizenRouteOpenable(it.blockData)?.isOpen == true }) return true
    if (at.distanceSquared(Location(world, lower.x + 0.5, lower.y.toDouble(), lower.z + 0.5)) > 2.5 * 2.5) return false
    val event = CivsResidentOpenDoorEvent(city.id, lower)
    Bukkit.getPluginManager().callEvent(event)
    if (event.isCancelled) return false
    // A native event listener may replace a block; never open its replacement or restore captured data.
    val current = passage() ?: return false
    if (current.map { it.type } != materials || current.any { blocked(world.uid, CivPosition(it.x, it.y, it.z)) }) return false
    val touched = mutableListOf<CivPosition>()
    for (block in current) {
        val state = citizenRouteOpenable(block.blockData) ?: return false
        if (!state.isOpen) {
            block.setBlockData(state.also { it.isOpen = true }, false)
            touched += CivPosition(block.x, block.y, block.z)
        }
    }
    if (touched.isNotEmpty()) changed(world.uid, touched)
    return true
}

/** Exact entrance first, then at most 26 neighboring loaded, supported feet positions; never inside a building. */
internal fun citizenRecoveryTarget(city: Settlement, target: CivPosition, safe: (CivPosition) -> Boolean): CivPosition? {
    val offsets = listOf(0 to 0, 1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, -1 to 1, 1 to -1, -1 to -1)
    for (dy in listOf(0, 1, -1)) for ((dx, dz) in offsets) {
        val x = target.x.toLong() + dx
        val y = target.y.toLong() + dy
        val z = target.z.toLong() + dz
        if (x !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() || y !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() ||
            z !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) continue
        val point = CivPosition(x.toInt(), y.toInt(), z.toInt())
        if (city.contains(point.x, point.z) && civsProtectedBuildings(city).none { it.bounds.contains(point.x, point.y, point.z) } && safe(point)) return point
    }
    return null
}
