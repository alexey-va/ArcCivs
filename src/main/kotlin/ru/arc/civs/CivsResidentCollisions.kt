package ru.arc.civs

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector
import ru.arc.paper.npc.PacketNpcPose
import ru.arc.paper.npc.PacketPlayerNpc
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor

/** Frozen feet for this frame only. A crowded cell drops excess candidates instead of scanning the crowd. */
internal class CitizenPedestrians(val tick: Long) {
    private class Body(val id: UUID, val world: UUID, val at: CitizenPoint, val half: Double, val height: Double,
                       val heading: Float?)
    class Encounter(val distance: Double, val side: Double, val oncoming: Boolean, val yields: Boolean,
                    val followClearance: Double = 0.0)

    private val cells = Long2ObjectOpenHashMap<MutableList<Body>>()
    private var attempts = 4
    private var hasStanding = false
    private var landingAttempted = false
    val canCheckLanding get() = hasStanding && !landingAttempted && attempts > 0

    fun add(id: UUID, world: UUID, at: CitizenPoint, scale: Double, height: Double, heading: Float?) {
        val key = Chunk.getChunkKey(floor(at.x).toInt() shr 2, floor(at.z).toInt() shr 2)
        val bucket = cells[key] ?: ArrayList<Body>(2).also { cells[key] = it }
        if (bucket.size < MAX_BODIES_PER_CELL) {
            bucket += Body(id, world, at, .3 * scale, height, heading)
            if (heading == null) hasStanding = true
        }
    }

    /** One stationary body occupies the lower landing. Do not trade it for a neighbour on the parallel lane. */
    fun reserveLandingPass(id: UUID, at: Location, foot: CitizenPoint, dx: Double, dz: Double, sx: Double, sz: Double): Boolean {
        if (!canCheckLanding) return false
        val self = cells[Chunk.getChunkKey(at.blockX shr 2, at.blockZ shr 2)]?.firstOrNull { it.id == id } ?: return false
        val x = floor(foot.x).toInt() shr 2
        val z = floor(foot.z).toInt() shr 2
        var blocked = false
        for (i in x - 1..x + 1) for (j in z - 1..z + 1) {
            val bucket = cells[Chunk.getChunkKey(i, j)] ?: continue
            // A full cell may have omitted the person blocking the alternative lane.
            if (bucket.size == MAX_BODIES_PER_CELL) return false
            for (other in bucket) {
                if (other === self || other.world != self.world || other.at.y >= foot.y + self.height + 1.0 ||
                    foot.y >= other.at.y + other.height) continue
                val rx = other.at.x - foot.x
                val rz = other.at.z - foot.z
                val forward = rx * dx + rz * dz
                val side = rx * sx + rz * sz
                val clearance = self.half + other.half + .06
                if (forward in -1.0 - clearance..2.0 + clearance && abs(side - 1.0) < clearance) return false
                if (abs(forward - 2.0) < clearance && side in -clearance..1.0 + clearance) return false
                if (other.heading == null && other.at.y == foot.y && forward in 0.0..1.0 && abs(side) < clearance) blocked = true
            }
        }
        if (blocked) {
            // At most one of the four terrain checks can cover a landing in this frame.
            landingAttempted = true
            attempts--
        }
        return blocked
    }

    /** Probe nine four-block cells at most. Only four walkers per frame can check a bend against terrain. */
    fun encounter(id: UUID, at: Location, dx: Double, dz: Double, strolling: Boolean = false,
                  allowBend: Boolean = true): Encounter? {
        val canBend = allowBend && attempts > 0
        if (!canBend && !strolling) return null
        val x = at.blockX shr 2
        val z = at.blockZ shr 2
        val self = cells[Chunk.getChunkKey(x, z)]?.firstOrNull { it.id == id } ?: return null
        var nearest: Encounter? = null
        var leader: Encounter? = null
        for (i in x - 1..x + 1) for (j in z - 1..z + 1) {
            val bucket = cells[Chunk.getChunkKey(i, j)] ?: continue
            for (other in bucket) {
                if (other === self || other.world != self.world ||
                    other.at.y >= at.y + self.height || at.y >= other.at.y + other.height) continue
                val rx = other.at.x - at.x
                val rz = other.at.z - at.z
                val ahead = rx * dx + rz * dz
                if (ahead <= 0.0 || ahead > 2.3 || ahead >= (nearest?.distance ?: Double.MAX_VALUE)) continue
                val lateral = rz * dx - rx * dz
                val clearance = (self.half + other.half) * (abs(dx) + abs(dz)) + .06
                if (abs(lateral) >= clearance) continue
                val angle = other.heading?.let { abs(citizenAngleChange(at.yaw, it)) }
                if (angle != null && angle < 45f) {
                    if (strolling && at.y == other.at.y) {
                        if (ahead <= clearance + .5 && ahead < (leader?.distance ?: Double.MAX_VALUE))
                            leader = Encounter(ahead, 0.0, false, false, clearance)
                        continue
                    }
                    if (ahead > 1.0) continue
                }
                if (!canBend || ahead < .45) continue
                val oncoming = angle != null && angle > 135f
                // Both approaching walkers keep right. Against a stationary body leave the full width.
                val shift = (clearance - abs(lateral)) * (if (oncoming) .5 else 1.0)
                nearest = Encounter(ahead, if (lateral > .001) -shift else shift, oncoming, id > other.id)
            }
        }
        if (nearest != null) attempts--
        return nearest ?: leader
    }

    private companion object { const val MAX_BODIES_PER_CELL = 6 }
}

/**
 * Physical resident bodies belong to this domain, not to the packet renderer.
 * Player-initiated contact may nudge a free resident. Navigation only observes
 * player bodies and never moves either party to force an actor through.
 */
internal class CivsResidentCollisions(
    plugin: Plugin,
    private val actors: () -> Collection<PacketPlayerNpc>,
    private val nudgeResident: (PacketPlayerNpc, Vector) -> Boolean,
    private val bodyPassAllowed: (PacketPlayerNpc) -> Boolean = { false },
) : Listener, AutoCloseable {
    private var closed = false
    private var contactTick = Int.MIN_VALUE
    private val pushedResidents = hashSetOf<UUID>()

    init { plugin.server.pluginManager.registerEvents(this, plugin) }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMove(event: PlayerMoveEvent) {
        if (closed || event is PlayerTeleportEvent || !event.hasChangedPosition()) return
        val player = event.player
        if (!participates(player)) return
        val from = event.from
        val to = event.to ?: return
        if (from.world != to.world || player.world != from.world) return
        val nativeBody = player.boundingBox
        val body = bodyAt(to.toVector(), nativeBody.widthX / 2, nativeBody.height, nativeBody.widthZ / 2)
        // The resident runtime owns its configured cap (at most CivsSettings.MAXIMUM_NPCS); no world/entity scan.
        for (npc in actors()) {
            if (!npc.isValid || npc.world != from.world || npc.pose == PacketNpcPose.SLEEPING ||
                !residentBody(npc, npc.location).overlaps(body) || bodyPassAllowed(npc)) continue
            yieldResident(to.toVector(), npc, to.toVector().subtract(from.toVector()))
        }
    }

    /** Called before navigation consumes a waypoint; false means wait for the player. */
    fun canResidentMove(npc: PacketPlayerNpc, from: Location, to: Location): Boolean {
        if (closed || !npc.isValid || from.world != to.world || npc.world != from.world) return false
        if (npc.pose == PacketNpcPose.SLEEPING) return true
        // Normal navigation advances at most 1.075 blocks. Recovery probes its destination
        // with from == to instead of sweeping a teleport across unrelated chunks.
        if (abs(to.x - from.x) > 2 || abs(to.y - from.y) > 2 || abs(to.z - from.z) > 2) return false
        val first = residentBody(npc, from)
        val last = residentBody(npc, to)
        val sweep = first.clone().union(last)
        val world = requireNotNull(from.world)
        val center = Location(world, sweep.centerX, sweep.centerY, sweep.centerZ)
        val players = world.getNearbyPlayers(center, sweep.widthX / 2, sweep.height / 2, sweep.widthZ / 2)
        if (players.isEmpty()) return true
        val bodies = players.mapNotNull { if (participates(it)) it.boundingBox else null }
        if (bodies.isEmpty()) return true
        // Recovery admission is a read-only occupancy probe, never an impulse source.
        if (from.x == to.x && from.y == to.y && from.z == to.z) return bodies.none(last::overlaps)
        return bodyPassAllowed(npc) || citizenSlideBody(from.toVector(), to.toVector(), first.widthX / 2,
            first.height, first.widthZ / 2, bodies) == null
    }

    private fun contactFrame() {
        val tick = Bukkit.getCurrentTick()
        if (contactTick != tick) {
            contactTick = tick
            pushedResidents.clear()
        }
    }

    private fun yieldResident(playerAt: Vector, npc: PacketPlayerNpc, movement: Vector) {
        contactFrame()
        val away = npc.location.toVector().subtract(playerAt).setY(0.0)
        if (away.lengthSquared() < .000001) away.copy(movement).setY(0.0)
        if (away.lengthSquared() < .000001) away.setX(1.0)
        // Only the resident yields. Repeated move packets cannot stack its 0.05 step,
        // and contact never sends a counter-impulse that fights the player's movement.
        away.normalize().multiply(.05)
        if (!pushedResidents.add(npc.uniqueId)) return
        if (nudgeResident(npc, away.clone())) return
        // A wall behind the resident may leave either side free. If all three are
        // blocked the resident stays put while the player passes unchanged.
        val tangent = Vector(-away.z, 0.0, away.x)
        if (!nudgeResident(npc, tangent)) nudgeResident(npc, tangent.clone().multiply(-1.0))
    }

    override fun close() {
        if (closed) return
        closed = true
        pushedResidents.clear()
        HandlerList.unregisterAll(this)
    }

    private fun participates(player: Player): Boolean = player.isOnline && player.isValid && !player.isDead &&
        player.gameMode != GameMode.SPECTATOR && !player.isInsideVehicle && !player.isSleeping && player.isCollidable

    private fun residentBody(npc: PacketPlayerNpc, at: Location) =
        bodyAt(at.toVector(), .3 * npc.scale, npc.height, .3 * npc.scale)
}

/** A scaled body may move a single small horizontal step only through loaded, supported space. */
internal fun citizenResidentNudgeClear(npc: PacketPlayerNpc, from: Location, to: Location): Boolean {
    if (!npc.isValid || from.world != to.world || from.world != npc.world || from.y != to.y ||
        !from.x.isFinite() || !from.y.isFinite() || !from.z.isFinite() ||
        !to.x.isFinite() || !to.z.isFinite() || from.distanceSquared(to) > .050001 * .050001) return false
    val world = npc.world
    val half = .3 * npc.scale - .001
    val body = bodyAt(from.toVector().add(Vector(0.0, .001, 0.0)), half, npc.height - .002, half)
        .union(bodyAt(to.toVector().add(Vector(0.0, .001, 0.0)), half, npc.height - .002, half))
    for (x in floor(body.minX).toInt()..floor(body.maxX).toInt())
        for (z in floor(body.minZ).toInt()..floor(body.maxZ).toInt()) {
            if (!citizenChunkReady(world, x shr 4, z shr 4)) return false
            // Fences and walls can project above the block row below the resident's feet.
            for (y in (floor(body.minY).toInt() - 1)..floor(body.maxY).toInt()) {
                if (y !in world.minHeight until world.maxHeight) return false
                val block = world.getBlockAt(x, y, z)
                if (block.isLiquid || block.collisionShape.boundingBoxes.any {
                    body.overlaps(it.clone().shift(x.toDouble(), y.toDouble(), z.toDouble()))
                }) return false
            }
        }
    return citizenPacketSupported(world, CitizenPoint(to.x, to.y, to.z)) &&
        citizenPacketCampfireClear(world, CitizenPoint(to.x, to.y, to.z), CitizenPoint(from.x, from.y, from.z), half, npc.height)
}

internal data class CitizenTerrainEscape(val obstruction: CivPosition, val material: String, val step: Location?)

/** A grown crown or newly placed block permits only a short step toward an existing overlap's exit. */
internal fun citizenResidentEscapeStep(npc: PacketPlayerNpc, allowed: (Location) -> Boolean): CitizenTerrainEscape? {
    val from = npc.location
    if (!npc.isValid || npc.pose == PacketNpcPose.SLEEPING ||
        !from.x.isFinite() || !from.y.isFinite() || !from.z.isFinite()) return null
    val world = npc.world
    val half = .3 * npc.scale - .001
    val body = bodyAt(from.toVector().add(Vector(0.0, .001, 0.0)), half, npc.height - .002, half)
    val envelope = body.clone().expand(.05, 0.0, .05)
    val obstacles = mutableListOf<BoundingBox>()
    val liquids = mutableListOf<BoundingBox>()
    var obstruction: Pair<CivPosition, String>? = null
    for (x in floor(envelope.minX).toInt()..floor(envelope.maxX).toInt())
        for (z in floor(envelope.minZ).toInt()..floor(envelope.maxZ).toInt()) {
            if (!citizenChunkReady(world, x shr 4, z shr 4)) return null
            for (y in (floor(envelope.minY).toInt() - 1)..floor(envelope.maxY).toInt()) {
                if (y !in world.minHeight until world.maxHeight) return null
                val block = world.getBlockAt(x, y, z)
                if (block.isLiquid) liquids += BoundingBox(x.toDouble(), y.toDouble(), z.toDouble(), x + 1.0, y + 1.0, z + 1.0)
                for (local in block.collisionShape.boundingBoxes) {
                    val box = local.clone().shift(x.toDouble(), y.toDouble(), z.toDouble())
                    if (!envelope.overlaps(box)) continue
                    obstacles += box
                    if (obstruction == null && body.overlaps(box)) obstruction = CivPosition(x, y, z) to block.type.name
                }
            }
        }
    val hit = obstruction ?: return null
    // Paving over a dirt path can leave the feet 1/16 inside the new surface.
    // A horizontal nudge cannot clear a solid floor. Only lift onto a measured
    // top directly under the feet, never onto the side of an adjacent wall.
    val top = floor(from.y) + 1.0
    if (abs(top - from.y - 1.0 / 16.0) <= .005 && obstacles.any {
            abs(it.maxY - top) <= CONTACT_EPSILON && from.x in it.minX..it.maxX && from.z in it.minZ..it.maxZ
        }) {
        val raised = body.clone().shift(0.0, top - from.y, 0.0)
        val to = from.clone().apply { y = top }
        val feet = to.point()
        if (obstacles.none(raised::overlaps) && liquids.none(body::overlaps) &&
            citizenPacketSupported(world, feet, allowClimbable = false) && citizenSleepClear(world, raised) &&
            citizenPacketCampfireClear(world, feet, null, half, npc.height) && allowed(to))
            return CitizenTerrainEscape(hit.first, hit.second, to)
    }
    fun depth(body: BoundingBox, obstacle: BoundingBox): Double = if (!body.overlaps(obstacle)) 0.0 else
        minOf(body.maxX - obstacle.minX, obstacle.maxX - body.minX, body.maxZ - obstacle.minZ, obstacle.maxZ - body.minZ)
    val before = obstacles.map { depth(body, it) }
    val candidates = listOf(-.05 to 0.0, .05 to 0.0, 0.0 to -.05, 0.0 to .05).mapNotNull { (dx, dz) ->
        val next = body.clone().shift(dx, 0.0, dz)
        val swept = body.clone().union(next)
        val after = obstacles.map { depth(next, it) }
        if (liquids.any(swept::overlaps) || obstacles.indices.any {
                before[it] == 0.0 && swept.overlaps(obstacles[it]) || after[it] > before[it] + CONTACT_EPSILON
            }) return@mapNotNull null
        val progress = before.sum() - after.sum()
        if (progress <= CONTACT_EPSILON) null else from.clone().add(dx, 0.0, dz) to progress
    }.sortedByDescending { it.second }
    val next = candidates.firstOrNull { (at, _) ->
        citizenPacketSupported(world, CitizenPoint(at.x, at.y, at.z)) &&
            citizenPacketCampfireClear(world, CitizenPoint(at.x, at.y, at.z), CitizenPoint(from.x, from.y, from.z), half, npc.height) &&
            allowed(at)
    }?.first
    return CitizenTerrainEscape(hit.first, hit.second, next)
}

internal data class CitizenCollisionMove(val position: Vector, val contact: Vector)

/** Conservative movement envelope: boundary contacts still reach the exact sweep below. */
internal fun citizenResidentSweep(npc: PacketPlayerNpc, from: Location, to: Location): BoundingBox {
    val half = .3 * npc.scale
    return BoundingBox(minOf(from.x, to.x) - half, minOf(from.y, to.y), minOf(from.z, to.z) - half,
        maxOf(from.x, to.x) + half, maxOf(from.y, to.y) + npc.height, maxOf(from.z, to.z) + half)
        .expand(CONTACT_EPSILON)
}

/** Owned packet residents use the same full-body sweep as native-player contact. */
internal fun citizenResidentStepClear(npc: PacketPlayerNpc, from: Location, to: Location,
    bodies: List<BoundingBox>): Boolean {
    if (from.world != to.world || from.world != npc.world) return false
    val half = .3 * npc.scale
    if (from.x == to.x && from.y == to.y && from.z == to.z)
        return bodies.none(bodyAt(to.toVector(), half, npc.height, half)::overlaps)
    return citizenSlideBody(from.toVector(), to.toVector(), half, npc.height, half, bodies) == null
}

/**
 * Swept AABB with up to three plane clips: a whole move cannot tunnel through a body.
 * A pre-existing overlap only blocks movement deeper than its nearest exit plane.
 */
internal fun citizenSlideBody(
    from: Vector, to: Vector, halfX: Double, height: Double, halfZ: Double,
    bodies: List<BoundingBox>,
): CitizenCollisionMove? {
    if (bodies.isEmpty()) return null
    val sweep = BoundingBox(minOf(from.x, to.x) - halfX, minOf(from.y, to.y), minOf(from.z, to.z) - halfZ,
        maxOf(from.x, to.x) + halfX, maxOf(from.y, to.y) + height, maxOf(from.z, to.z) + halfZ)
        .expand(CONTACT_EPSILON)
    val expanded = bodies.mapNotNull {
        if (!sweep.overlaps(it)) null else BoundingBox(it.minX - halfX, it.minY - height, it.minZ - halfZ,
            it.maxX + halfX, it.maxY, it.maxZ + halfZ)
    }
    if (expanded.isEmpty()) return null
    val at = from.clone()
    var remaining = to.clone().subtract(from)
    var contact: Vector? = null
    repeat(3) {
        val distance = remaining.length()
        if (distance <= CONTACT_EPSILON) return contact?.let { CitizenCollisionMove(at, it) }
        var closest = distance
        var normal: Vector? = null
        for (box in expanded) {
            // A ray on a box's boundary can hit an adjacent face without the
            // bodies ever overlapping (walking beside, or above, a resident).
            if (abs(remaining.x) <= CONTACT_EPSILON && (at.x <= box.minX || at.x >= box.maxX) ||
                abs(remaining.y) <= CONTACT_EPSILON && (at.y <= box.minY || at.y >= box.maxY) ||
                abs(remaining.z) <= CONTACT_EPSILON && (at.z <= box.minZ || at.z >= box.maxZ)) continue
            val overlap = overlapExit(box, at, remaining)
            if (overlap != null) {
                if (remaining.dot(overlap) < -CONTACT_EPSILON) { closest = 0.0; normal = overlap }
                continue
            }
            val hit = box.rayTrace(at, remaining, distance) ?: continue
            val face = hit.hitBlockFace?.direction ?: continue
            if (remaining.dot(face) >= -CONTACT_EPSILON) continue
            val along = hit.hitPosition.distance(at)
            if (along <= closest) { closest = along; normal = face }
        }
        val plane = normal ?: run {
            at.add(remaining)
            return contact?.let { CitizenCollisionMove(at, it) }
        }
        val advance = (closest - CONTACT_EPSILON).coerceAtLeast(0.0)
        at.add(remaining.clone().multiply(advance / distance))
        if (contact == null) contact = at.clone()
        remaining.multiply(1 - advance / distance)
        remaining.subtract(plane.clone().multiply(remaining.dot(plane)))
    }
    return contact?.let { CitizenCollisionMove(at, it) }
}

private fun bodyAt(at: Vector, halfX: Double, height: Double, halfZ: Double) =
    BoundingBox(at.x - halfX, at.y, at.z - halfZ, at.x + halfX, at.y + height, at.z + halfZ)

private fun overlapExit(box: BoundingBox, at: Vector, movement: Vector): Vector? {
    if (at.x <= box.minX || at.x >= box.maxX || at.y <= box.minY ||
        at.y >= box.maxY || at.z <= box.minZ || at.z >= box.maxZ) return null
    val distances = doubleArrayOf(at.x - box.minX, box.maxX - at.x,
        at.y - box.minY, box.maxY - at.y, at.z - box.minZ, box.maxZ - at.z)
    val closest = distances.min()
    val faces = arrayOf(Vector(-1, 0, 0), Vector(1, 0, 0), Vector(0, -1, 0),
        Vector(0, 1, 0), Vector(0, 0, -1), Vector(0, 0, 1))
    return faces.indices.filter { distances[it] <= closest + CONTACT_EPSILON }
        .maxBy { movement.dot(faces[it]) }.let(faces::get)
}

private const val CONTACT_EPSILON = 1.0e-7
