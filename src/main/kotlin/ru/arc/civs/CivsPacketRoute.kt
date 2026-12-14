package ru.arc.civs

import org.bukkit.Location
import org.bukkit.Tag
import org.bukkit.World
import org.bukkit.util.BoundingBox
import java.util.ArrayDeque
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val WALK_STRIDE = .215
private const val MAX_WALK_YAW_ERROR = 65f
private const val STREET_JOIN_LOOKAHEAD = 8
private fun horizontalYaw(dx: Double, dz: Double): Float = Math.toDegrees(atan2(-dx, dz)).toFloat()

/** Live validation belongs to the navigation owner. The worker receives only the container coordinates. */
internal class CitizenContainerRouteGoal(val container: CivPosition, val accepts: (CitizenPoint) -> Boolean)

/**
 * Owns one route and its main-thread movement. The same detached A* serves async jobs and
 * deterministic direct callers; every accepted move checks fresh full-body native geometry.
 */
internal class CitizenPacketRoute(
    private val world: World,
    from: Location,
    private var target: Location,
    private val allowed: (CivPosition) -> Boolean,
    private val stepAllowed: (CitizenPoint, CitizenPoint) -> Boolean,
    private val travelCost: (org.bukkit.block.Block) -> Double,
    private val avoiding: List<BoundingBox> = emptyList(),
    private val settings: CivsNavigationSettings = CivsNavigationSettings(),
    private val corridor: CitizenSearchCorridor? = null,
    internal val snapshotPolicy: CitizenSnapshotPolicy? = null,
    private val pickup: CitizenContainerRouteGoal? = null,
) {
    private class Waypoint(val start: CitizenPoint, val point: CitizenPoint, val corner: Boolean = true,
                           val action: CitizenRouteAction = CitizenRouteAction.WALK,
                           val support: CitizenPoint = point,
                           val profileTerrain: Map<CivPosition, CitizenCollisionSnapshot>? = null,
                           val straightCorridor: Boolean = false,
                           val progressFactor: Double = 1.0) {
        private val length = sqrt(start.distanceSquared(point))
        private var highWater = 0.0
        var profileChecked = false
        var corridorChecked = false
        var checkLocalStep = false
        var landingChecked = false

        private fun projection(at: CitizenPoint): Double = if (length < .000001) 0.0 else
            (((at.x - start.x) * (point.x - start.x) + (at.y - start.y) * (point.y - start.y) +
                (at.z - start.z) * (point.z - start.z)) / length).coerceIn(0.0, length)

        fun observe(at: CitizenPoint) { highWater = max(highWater, projection(at)) }
        fun behindHighWater(at: CitizenPoint): Boolean = projection(at) + .000001 < highWater

        fun walked(from: CitizenPoint, to: CitizenPoint): Double {
            // A changed observed position can raise the watermark, but only this accepted
            // walk earns progress. Revisiting a covered part of the segment earns none.
            observe(from)
            val projected = projection(to)
            val earned = (projected - highWater).coerceAtLeast(0.0)
            highWater = max(highWater, projected)
            return min(earned, sqrt(from.distanceSquared(to))) * progressFactor
        }
    }
    internal val worldId get() = world.uid
    private val origin = CitizenPoint(from.x, from.y, from.z)
    private val minimumY = world.minHeight
    private val maximumY = world.maxHeight
    private val path = ArrayDeque<Waypoint>()
    private var admitLocalStep: ((CitizenPoint, CitizenPoint) -> Boolean)? = null
    private var earlySteps: MutableList<CitizenPlannedStep>? = null
    private var allowEarlyMovement = true
    private var visited = 0
    private var asyncCancellation: (() -> Unit)? = null
    private var directSearch: CitizenNavigationSearch? = null
    private var directCapture: CitizenNavigationCapture? = null
    private var directPickupAnswer: Boolean? = null
    private val directTerrain = hashMapOf<CivPosition, CitizenTerrainBlock>()
    private var fallingSpeed = 0.0
    private var nextPassingAttempt = 0L
    private var yieldUntil = 0L
    internal var grapple: CitizenWallGrapple? = null
        private set
    internal val nextTraversal: CitizenRouteAction? get() = path.peekFirst()?.action?.takeIf { it.isSpecialTraversal }
    internal var traversalMillis = 0L
        private set
    private var reuseObserver: ((List<CitizenPlannedStep>, Set<CivPosition>) -> Unit)? = null
    private var reuseFailure: (() -> Unit)? = null
    private var reusableSteps: List<CitizenPlannedStep>? = null
    private var proposedMove: Pair<CitizenPoint, CitizenPoint>? = null
    private var observedPosition = origin
    private val observedGround = linkedSetOf<CivPosition>()
    var preparationPhase = "queued"
        private set
    var capturedBlocks = 0
        private set
    var nativeShapeReads = 0
        private set
    var searchNanos = 0L
        private set
    var searching = true
        private set
    var failure: String? = null
        private set
    var finished = false
        private set
    var continuation = false
        private set
    var continuationReason: String? = null
        private set
    internal var searchStop: String? = null
        private set
    internal var firstUnavailableBlock: CivPosition? = null
        private set
    internal var blockedPositions: List<CivPosition> = emptyList()
        private set
    var waitingForCollision = false
        private set
    /** Contact fallback changes only captured actor bodies; native terrain and domain predicates remain mandatory. */
    internal var bodyContactAllowed = false
    var turning = false
        private set
    var forwardProgress = 0.0
        private set
    val navigating: Boolean get() = searching || failure == null && !finished
    internal fun isLevelWalkAt(y: Double): Boolean = path.peekFirst()?.let {
        it.action == CitizenRouteAction.WALK && it.point.y == y
    } == true
    val destination: Location? get() = path.firstOrNull()?.point?.let { Location(world, it.x, it.y, it.z) }
    val nodeCount: Int get() = visited
    val endpoint: CitizenPoint? get() = if (searching) null else path.lastOrNull()?.point
    val earlyStartPending: Boolean get() = searching && earlySteps != null
    internal var pickupEndpoint: CitizenPoint? = null
    internal val hasContainerGoal: Boolean get() = pickup != null
    internal fun reservedDestination(authored: Location): Location? = when {
        pickup != null -> pickupEndpoint?.let { Location(world, it.x, it.y, it.z) }
        admitLocalStep != null -> destination ?: authored
        else -> authored
    }
    internal val lastStepFrom: CitizenPoint get() = path.peekLast()?.start ?: origin
    val remainingNodes: Int get() = path.size
    /** The request received a hint; ordinary wider-search fallback may still be needed. */
    internal val hasCourierCorridorHint: Boolean get() = corridor != null
    internal var roadRouting: CitizenRoadRouting? = null
        private set

    internal fun reuseIdentity(): CitizenRouteIdentity? = snapshotPolicy?.reuseKey
        ?.takeIf { corridor == null && avoiding.isEmpty() }
        ?.let { CitizenRouteIdentity(worldId, it,
            CitizenSearchNode(floor(origin.x).toInt(), origin.y, floor(origin.z).toInt()),
            pickup?.container?.point() ?: target.point(), settings, pickup?.container) }

    internal fun confirmPickup(point: CitizenPoint): Boolean {
        if (pickup == null) return true
        if (!pickup.accepts(point)) return false
        pickupEndpoint = point
        return true
    }

    internal val reuseOrigin: CitizenPoint get() = origin

    internal fun attachReuseObserver(accepted: (List<CitizenPlannedStep>, Set<CivPosition>) -> Unit,
        failed: () -> Unit) {
        reuseObserver = accepted
        reuseFailure = failed
    }

    /** Called by the movement owner after applying a checked proposal and reading the actual actor pose. */
    internal fun observeAcceptedMove(from: CitizenPoint, actual: CitizenPoint) {
        if (reuseObserver == null) return
        if (from.distanceSquared(actual) <= .000000000001) return
        val proposed = proposedMove
        proposedMove = null
        if (proposed == null || from.distanceSquared(proposed.first) > .000000000001 ||
            actual.distanceSquared(proposed.second) > .000000000001 ||
            from.distanceSquared(observedPosition) > .000000000001) {
            reuseObserver = null
            reusableSteps = null
            observedGround.clear()
            return
        }
        observedGround += CivPosition(floor(from.x).toInt(), citizenSupportY(from.y), floor(from.z).toInt())
        observedGround += CivPosition(floor(actual.x).toInt(), citizenSupportY(actual.y), floor(actual.z).toInt())
        observedPosition = actual
        if (observedGround.size > CivsPaths.MAX_TRIP_CELLS) {
            reuseObserver = null
            reusableSteps = null
            observedGround.clear()
            return
        }
        val acceptedEnd = reusableSteps?.lastOrNull()?.point
        if (finished && failure == null && !continuation && acceptedEnd != null &&
            actual.distanceSquared(acceptedEnd) <= .000001) {
            observeAcceptedArrival(actual)
        }
    }

    /** Existing native arrival guards call this before cancelling the remaining tolerance tail.
     * This publishes geometry for fresh replay validation, never work credit or unwalked road cells. */
    internal fun observeAcceptedArrival(actual: CitizenPoint) {
        val observer = reuseObserver ?: return
        if (failure != null || continuation || observedGround.size < 2 ||
            actual.distanceSquared(observedPosition) > .000000000001) return
        reuseObserver = null
        reusableSteps?.let { observer(it, observedGround.toSet()) }
        reusableSteps = null
        observedGround.clear()
    }

    /** Bounded replay validation uses current caller permissions, support, costs and native body sweeps. */
    internal fun validatedCachedStepCost(from: CitizenPoint, step: CitizenPlannedStep): Double =
        checkedStepCost(from, step, passing = false)

    private fun checkedStepCost(from: CitizenPoint, step: CitizenPlannedStep, passing: Boolean): Double {
        if (!step.action.isGroundStep) return Double.POSITIVE_INFINITY
        val to = step.point
        val point = CivPosition(floor(to.x).toInt(), floor(to.y + .001).toInt(), floor(to.z).toInt())
        if (point.y !in minimumY until maximumY || !citizenChunkReady(world, point.x shr 4, point.z shr 4) ||
            !allowed(point) || !permits(from, to) || !citizenPacketSupported(world, to)) return Double.POSITIVE_INFINITY
        // A different offset in the same source cell must not cut a protected neighbour's corner.
        // Conservative bounds may fall back to A*, but never reuse another caller's permission result.
        for (x in floor(min(from.x, to.x) - .299).toInt()..floor(max(from.x, to.x) + .299).toInt())
            for (z in floor(min(from.z, to.z) - .299).toInt()..floor(max(from.z, to.z) + .299).toInt()) {
                if (passing) {
                    // A bend can cross a hot floor between its ends. Match the damage probe beneath the feet.
                    if (!citizenChunkReady(world, x shr 4, z shr 4)) return Double.POSITIVE_INFINITY
                    for (y in floor(min(from.y, to.y) - .1).toInt()..floor(max(from.y, to.y) + 1.799).toInt())
                        if (y !in minimumY until maximumY || world.getBlockAt(x, y, z).type in CITIZEN_LEISURE_HAZARDS)
                            return Double.POSITIVE_INFINITY
                }
                for (y in floor(min(from.y, to.y) + .001).toInt()..floor(max(from.y, to.y) + .001).toInt())
                    if (!allowed(CivPosition(x, y, z))) return Double.POSITIVE_INFINITY
            }
        val weight = travelCost(world.getBlockAt(point.x, citizenSupportY(to.y), point.z))
        if (!weight.isFinite() || from.y == to.y &&
            !flatSupportClear(from, to) ||
            !citizenPacketStepClear(world, from, to, allowDoors = !passing)) return Double.POSITIVE_INFINITY
        return sqrt(from.distanceSquared(to)) * weight.coerceIn(1.0, CivsPaths.ORDINARY_COST)
    }

    /** A raised foot may use only the exact native stair profile that admitted its current point. */
    internal fun stairProfileSupports(at: CitizenPoint): List<Triple<CivPosition, CitizenCollisionSnapshot, Double>> {
        if (finished || failure != null) return emptyList()
        val entry = path.firstOrNull() ?: return emptyList()
        val profile = entry.profileTerrain?.takeIf { cells -> cells.values.any { it.bottomStair } } ?: return emptyList()
        val dx = entry.point.x - entry.start.x
        val dy = entry.point.y - entry.start.y
        val dz = entry.point.z - entry.start.z
        val length = dx * dx + dy * dy + dz * dz
        val t = if (length < .000000000001) 0.0 else
            ((at.x - entry.start.x) * dx + (at.y - entry.start.y) * dy + (at.z - entry.start.z) * dz) / length
        if (t !in -.000001..1.000001 || at.distanceSquared(CitizenPoint(entry.start.x + dx * t,
                entry.start.y + dy * t, entry.start.z + dz * t)) > .000000000001) return emptyList()
        val columns = linkedMapOf<Pair<Int, Int>, Triple<CivPosition, CitizenCollisionSnapshot, Double>>()
        for ((position, state) in profile) {
            if (position.x !in floor(at.x - .299).toInt()..floor(at.x + .299).toInt() ||
                position.z !in floor(at.z - .299).toInt()..floor(at.z + .299).toInt()) continue
            val top = state.boxes.filter { box ->
                box.maxY <= at.y + .001 && at.y - box.maxY <= .562501 &&
                    box.minX < at.x + .299 && box.maxX > at.x - .299 &&
                    box.minZ < at.z + .299 && box.maxZ > at.z - .299
            }.maxOfOrNull { it.maxY } ?: continue
            val column = position.x to position.z
            if (top > (columns[column]?.third ?: Double.NEGATIVE_INFINITY)) columns[column] = Triple(position, state, top)
        }
        return columns.values.toList()
    }

    fun cancel() {
        grapple = null
        pickupEndpoint = null
        reuseObserver = null
        reusableSteps = null
        proposedMove = null
        observedGround.clear()
        searching = false
        finished = true
        preparationPhase = "cancelled"
        asyncCancellation?.invoke()
        asyncCancellation = null
        releaseSearch()
        path.clear()
    }

    fun replan(from: Location, bodies: List<BoundingBox>, destination: Location? = null): CitizenPacketRoute =
        CitizenPacketRoute(world, from, destination ?: target, allowed, stepAllowed, travelCost, bodies.map(BoundingBox::clone), settings,
            snapshotPolicy = snapshotPolicy, pickup = pickup.takeIf { destination == null || destination.point() == target.point() })
            .also { it.allowEarlyMovement = false }

    private fun permits(from: CitizenPoint, to: CitizenPoint, height: Double = 1.8): Boolean = stepAllowed(from, to) &&
        (bodyContactAllowed || citizenSlideBody(org.bukkit.util.Vector(from.x, from.y, from.z), org.bukkit.util.Vector(to.x, to.y, to.z),
            .299, height - .002, .299, avoiding) == null)

    /** A local bend on an admitted walk. Never block a waypoint or submit a search for a neighbour. */
    internal fun passingSpeed(frame: CitizenPedestrians?, id: UUID, at: Location, speed: Double): Double {
        if (frame == null || searching || finished || failure != null) return speed
        val first = path.peekFirst() ?: return speed
        if (first.action != CitizenRouteAction.WALK || first.point.y != at.y) return speed
        if (frame.tick < yieldUntil) return speed * .5
        val canBend = frame.tick >= nextPassingAttempt
        val strolling = admitLocalStep != null
        if (!canBend && !strolling) return speed
        if (strolling && canBend && frame.canCheckLanding && !first.landingChecked &&
            path.size >= 6 && tryLandingPass(frame, id, at)) return speed
        val from = at.point()
        val length = sqrt(from.distanceSquared(first.point))
        if (length < .0001) return speed
        val dx = (first.point.x - from.x) / length
        val dz = (first.point.z - from.z) / length
        val neighbour = frame.encounter(id, at, dx, dz, strolling, canBend) ?: return speed
        if (neighbour.followClearance > 0.0) {
            // Spend only a share of the free space. A halted or turning leader must never block the route.
            val room = neighbour.distance - neighbour.followClearance
            return (room / (4 * WALK_STRIDE)).coerceIn(speed * .5, speed)
        }
        nextPassingAttempt = frame.tick + 20
        if (!bendWalk(from, dx, dz, neighbour) && neighbour.oncoming && neighbour.yields) {
            // A doorway has no passing lane. One walker eases off briefly, then both keep going.
            yieldUntil = frame.tick + 4
            return speed * .5
        }
        return speed
    }

    /** Shift a right-angle turn to the next lane on the same step. Keep both ends and all four local edges. */
    private fun tryLandingPass(frame: CitizenPedestrians, id: UUID, at: Location): Boolean {
        val entries = path.iterator()
        val approach = entries.next()
        val before = entries.next()
        val landing = entries.next()
        val after = entries.next()
        val down = landing.action == CitizenRouteAction.STEP && landing.point.y < before.point.y
        if (!down && (after.action != CitizenRouteAction.STEP || after.point.y <= landing.point.y)) return false
        val end = entries.next()
        // Only untouched local walk edges and one step. Never replace a traversal or a previous detour.
        if (!before.checkLocalStep || !landing.checkLocalStep || !after.checkLocalStep || !end.checkLocalStep ||
            before.action != CitizenRouteAction.WALK || end.action != CitizenRouteAction.WALK ||
            (if (down) after else landing).action != CitizenRouteAction.WALK) return false
        // Read the same footprint from the upper corner to the lower street in either travel direction.
        val high = if (down) approach.point else end.point
        val top = if (down) before.point else after.point
        val foot = landing.point
        val middle = if (down) after.point else before.point
        val low = if (down) end.point else approach.point
        // Wait for the queued exit. Folding either end back onto its neighbour makes a U-turn.
        val next = entries.next().point
        val highNeighbour = if (down) approach.start else next
        val lowNeighbour = if (down) next else approach.start
        val dx = foot.x - top.x
        val dz = foot.z - top.z
        val sx = high.x - top.x
        val sz = high.z - top.z
        if (high.y != top.y || low.y != foot.y || middle.y != foot.y ||
            abs(dx) + abs(dz) != 1.0 || abs(sx) + abs(sz) != 1.0 || dx * dz != 0.0 || dx * sx + dz * sz != 0.0 ||
            middle.x != foot.x + dx || middle.z != foot.z + dz || low.x != middle.x + dx || low.z != middle.z + dz ||
            (highNeighbour.x - high.x) * dx + (highNeighbour.z - high.z) * dz > .000001 ||
            (lowNeighbour.x - low.x) * sx + (lowNeighbour.z - low.z) * sz > .000001 ||
            !frame.reserveLandingPass(id, at, foot, dx, dz, sx, sz)) return false
        // Consume this approach even on denial. A walker turning in place cannot pay for it twice.
        approach.landingChecked = true
        nextPassingAttempt = frame.tick + 20
        fun across(p: CitizenPoint) = p.copy(x = p.x + sx, z = p.z + sz)
        val points = if (down) listOf(across(foot), across(middle), across(low), low)
            else listOf(across(low), across(middle), across(foot), high)
        var previous = approach.point
        val admit = requireNotNull(admitLocalStep)
        val bend = points.map { to ->
            val action = if (previous.y == to.y) CitizenRouteAction.WALK else CitizenRouteAction.STEP
            if (!admit(previous, to) ||
                !checkedStepCost(previous, CitizenPlannedStep(to, action), passing = true).isFinite()) return true
            Waypoint(previous, to, corner = false, action = action).also {
                it.corridorChecked = true
                it.checkLocalStep = true
                previous = to
            }
        }
        repeat(5) { path.removeFirst() }
        for (step in bend.asReversed()) path.addFirst(step)
        path.addFirst(approach)
        return true
    }

    private fun bendWalk(from: CitizenPoint, dx: Double, dz: Double, neighbour: CitizenPedestrians.Encounter): Boolean {
        val end = if (neighbour.oncoming) neighbour.distance * .75 + .45 else neighbour.distance + .72
        val rejoin = end + .65
        // Only replace the collinear prefix. Keep every corner, level change and authored endpoint.
        var skipped = 0
        var distance = 0.0
        for (entry in path) {
            if (skipped == 5 || entry.action != CitizenRouteAction.WALK || entry.start.y != from.y || entry.point.y != from.y) return false
            val x = entry.point.x - from.x
            val z = entry.point.z - from.z
            if (abs(x * dz - z * dx) > .000001 || x * dx + z * dz <= distance) return false
            distance = x * dx + z * dz
            if (distance >= rejoin) break
            skipped++
        }
        if (skipped == path.size) return false
        fun point(forward: Double, side: Double) =
            CitizenPoint(from.x + dx * forward - dz * side, from.y, from.z + dz * forward + dx * side)
        val enter = if (neighbour.oncoming) min(.6, end * .5) else max(.6, end - 1.99)
        val steps = listOf(point(enter, neighbour.side), point(end, neighbour.side), point(rejoin, 0.0))
        var previous = from
        val bend = steps.map { to ->
            if (!checkedStepCost(previous, CitizenPlannedStep(to, CitizenRouteAction.WALK), passing = true).isFinite() ||
                admitLocalStep?.invoke(previous, to) == false) return false
            val forward = (to.x - previous.x) * dx + (to.z - previous.z) * dz
            val step = Waypoint(previous, to, corner = false, progressFactor = forward / sqrt(previous.distanceSquared(to)))
            step.corridorChecked = true
            previous = to
            step
        }
        repeat(skipped) { path.removeFirst() }
        for (step in bend.asReversed()) path.addFirst(step)
        return true
    }

    /** One already inspected native walking edge. No request, capture or detached search. */
    internal fun readyWanderStep() {
        val end = target.point()
        path.addLast(Waypoint(origin, end, action = if (origin.y == end.y) CitizenRouteAction.WALK else CitizenRouteAction.STEP))
        searching = false
        preparationPhase = "local"
    }

    /** A local flood already chose adjacent feet. Keep each waypoint and check its live clearance before entering it. */
    internal fun readyWanderPath(points: List<CitizenPoint>, admit: (CitizenPoint, CitizenPoint) -> Boolean) {
        admitLocalStep = admit
        addWanderSteps(points, origin, firstAdmitted = true)
        searching = false
        preparationPhase = "local"
    }

    internal fun appendWanderPath(points: List<CitizenPoint>, feet: CitizenPoint): Boolean {
        if (admitLocalStep == null || failure != null) return false
        // The group can finish planning just after the last stride reached its endpoint.
        val from = path.peekLast()?.point ?: feet.takeIf {
            finished && preparationPhase == "local" && it.distanceSquared(target.point()) <= .000001
        } ?: return false
        addWanderSteps(points, from, firstAdmitted = false)
        finished = false
        val end = points.last()
        target = Location(world, end.x, end.y, end.z)
        return true
    }

    private fun addWanderSteps(points: List<CitizenPoint>, from: CitizenPoint, firstAdmitted: Boolean) {
        var previous = from
        for ((i, point) in points.withIndex()) {
            val start = previous
            val action = if (start.y == point.y) CitizenRouteAction.WALK else CitizenRouteAction.STEP
            path += Waypoint(start, point, corner = false, action = action).also { step ->
                step.corridorChecked = true
                step.checkLocalStep = i != 0 || !firstAdmitted
            }
            previous = point
        }
    }

    /** Direct deterministic driver; production requests use the owner/executor and the identical solver. */
    fun expand() {
        if (!searching || asyncCancellation != null) return
        val search = directSearch ?: newSearch().also { directSearch = it }
        val result = try {
            val capture = directCapture
            if (capture != null && !capture.step()) return
            search.advance(capture?.result.orEmpty(), directPickupAnswer)
        } catch (_: CitizenNavigationCaptureLimit) {
            search.finishAtBudget("capture-budget")
        }
        directPickupAnswer = null
        directCapture = null
        recordSearch(result)
        if (result.pickupCandidate != null) {
            directPickupAnswer = confirmPickup(result.pickupCandidate)
        } else if (result.probes.isNotEmpty()) {
            preparationPhase = "capturing"
            directCapture = CitizenNavigationCapture(this, result.probes, directTerrain)
        } else acceptSearch(result)
    }

    internal fun newWorkerSearch(): CitizenNavigationSearch {
        pickupEndpoint = null
        if (earlySteps != null) {
            path.clear()
            earlySteps = null
        }
        return newSearch(snapshotPolicy?.roadCorridor?.takeIf { avoiding.isEmpty() })
    }

    internal fun newSearch(roadLookup: CitizenRoadLookup? = null) = CitizenNavigationSearch(origin, pickup?.container?.point() ?: target.point(),
        minimumY, maximumY, avoiding.map { CitizenTerrainBox(it.minX, it.minY, it.minZ, it.maxX, it.maxY, it.maxZ) },
        settings, corridor, roadLookup, pickup?.container, specialTraversal = snapshotPolicy?.specialTraversal == true,
        traversalAllowed = snapshotPolicy?.traversalAllowed ?: { true },
        earlyMovement = allowEarlyMovement && snapshotPolicy?.earlyMovement == true)

    internal fun attachAsync(cancel: () -> Unit) {
        check(directSearch == null) { "A direct route cannot be submitted after search started" }
        asyncCancellation = cancel
        preparationPhase = "queued"
    }

    internal fun phase(value: String) { if (searching) preparationPhase = value }
    internal fun recordSearch(result: CitizenSearchResult) {
        visited = result.nodes
        searchNanos += result.searchNanos
        roadRouting = result.roadRouting
        val offered = result.earlyWalk ?: return
        val published = earlySteps
        if (!searching || offered.from != (published?.lastOrNull()?.point ?: origin)) return
        val steps = if (published == null) {
            offered.steps.toMutableList().also {
                prepareOriginSteps(it)
                earlySteps = it
            }
        } else {
            published.addAll(offered.steps)
            offered.steps
        }
        var previous = offered.from
        for (step in steps) {
            path.addLast(Waypoint(previous, step.point, action = step.action))
            previous = step.point
        }
    }
    internal fun planningFailed(reason: String) { if (searching) fail(reason) }
    internal fun captureLimits() = minimumY to maximumY
    internal fun captureBlockLimit() = settings.maximumCapturedBlocks
    internal fun captureProbeLimit() = settings.searchNodesPerBatch
    internal fun prefetchConnectedFrontier() = origin.distanceSquared(CitizenPoint(target.x, target.y, target.z)) >
        settings.closeRouteDistance * settings.closeRouteDistance
    internal fun preparationTickLimit(): Long =
        if (origin.distanceSquared(CitizenPoint(target.x, target.y, target.z)) <=
            settings.closeRouteDistance * settings.closeRouteDistance) settings.closePreparationTicks.toLong()
        else settings.preparationTicks.toLong()

    /** One bounded native capture. The resulting graph contains no World/Block or mutable shapes. */
    internal fun captureBlock(point: CivPosition, shapes: CivsNavigationTerrain? = null): CitizenTerrainBlock {
        if (point.y !in minimumY until maximumY || !citizenChunkReady(world, point.x shr 4, point.z shr 4))
            return CitizenTerrainBlock.UNAVAILABLE
        val block = world.getBlockAt(point.x, point.y, point.z)
        val capture = capture@{
            val type = block.type
            val fixed = citizenFixedTerrain(type)
            if (fixed != null && !Tag.CLIMBABLE.isTagged(type)) return@capture fixed.shape
            val passage = citizenRouteOpenable(block.blockData)
            val boxes = if (passage?.isOpen == false) emptyList() else {
                nativeShapeReads++
                block.collisionShape.boundingBoxes.map {
                    CitizenTerrainBox(it.minX, it.minY, it.minZ, it.maxX, it.maxY, it.maxZ)
                }
            }
            CitizenTerrainShape(block.isLiquid, passage != null,
                Tag.CLIMBABLE.isTagged(type), citizenCampfireLit(block), boxes, citizenClosedGate(passage))
        }
        val shape = shapes?.read(world.uid, point, org.bukkit.Bukkit.getCurrentTick().toLong(), capture) ?: capture()
        capturedBlocks++
        // Empty air is not a surface, except the support coordinate below a ladder.
        // Read the current types so cached geometry never caches caller-specific costs.
        val surface = !block.type.isAir || shape.climbable ||
            point.y + 1 < maximumY &&
            Tag.CLIMBABLE.isTagged(world.getBlockAt(point.x, point.y + 1, point.z).type)
        return CitizenTerrainBlock(true, shape.liquid, shape.door, shape.climbable,
            shape.hot, allowed(point), if (surface) travelCost(block) else 1.0, shape.boxes, shape.closedGate)
    }

    internal fun capturePermission(from: CitizenPoint, to: CitizenPoint): Boolean = stepAllowed(from, to)

    internal fun snapshotCapture(probes: List<CitizenSearchProbe>, terrain: CitizenSnapshotTerrain) =
        CitizenSnapshotCapture(probes, terrain, requireNotNull(snapshotPolicy), minimumY, maximumY,
            settings.maximumCapturedBlocks, settings.searchNodesPerBatch, prefetchConnectedFrontier())

    /** One bounded Main batch, never one queued callback for each surrounding voxel. */
    internal fun captureSnapshots(request: CitizenSnapshotRequest, snapshots: CivsNavigationSnapshots): CitizenSnapshotInput {
        val chunks = linkedMapOf<CitizenSnapshotKey, CitizenSnapshotChunk>()
        val unavailable = linkedSetOf<CitizenSnapshotKey>()
        for (key in request.chunks.take(1)) {
            val wanted = request.requestedSections.filter { it.x == key.x && it.z == key.z }.mapTo(linkedSetOf()) { it.y }
            val chunk = snapshots.capture(world, key, org.bukkit.Bukkit.getCurrentTick().toLong(), wanted, snapshotPolicy?.cityId)
            if (chunk == null) unavailable += key else chunks[key] = chunk
        }
        fun requireLoaded(point: CivPosition) {
            if (point.y !in minimumY until maximumY || !citizenChunkReady(world, point.x shr 4, point.z shr 4))
                throw CitizenSnapshotUnavailable()
        }
        val states = request.states.mapValues { (data, point) -> requireLoaded(point); snapshots.state(world, data, point) }
        val dynamics = request.dynamics.mapValues { (point, data) -> requireLoaded(point); snapshots.dynamic(world, data, point) }
        val costs = request.costs.associateWith { point ->
            requireLoaded(point)
            travelCost(world.getBlockAt(point.x, point.y, point.z))
        }
        snapshots.supportCosts(costs.size)
        return CitizenSnapshotInput(chunks, unavailable, states, dynamics, costs)
    }

    /**
     * Immutable compact references only; each worker promotes a section when its own probe first consumes it.
     * Later batches look up each section once in first-probe order, without duplicate hit counts or LRU touches.
     */
    internal fun seedSnapshots(snapshots: CivsNavigationSnapshots, probes: List<CitizenSearchProbe>, initial: Boolean): CitizenSnapshotInput {
        val city = snapshotPolicy?.cityId
        val selected = if (initial) snapshots.seed(world, city, org.bukkit.Bukkit.getCurrentTick().toLong(), ::initialSnapshotSection)
            else snapshots.cached(world, buildSet {
                for (probe in probes) {
                    val y = kotlin.math.floor(probe.node.y).toInt()
                    for (x in ((probe.node.x - 1) shr 4)..((probe.node.x + 1) shr 4))
                        for (z in ((probe.node.z - 1) shr 4)..((probe.node.z + 1) shr 4))
                            for (sy in (maxOf(y - 3, minimumY) shr 4)..(minOf(y + 3, maximumY - 1) shr 4))
                                add(CitizenSnapshotSectionKey(x, sy, z))
                }
            }, org.bukkit.Bukkit.getCurrentTick().toLong(), city)
        return CitizenSnapshotInput(seeded = selected.values.flatMap { it.payloads() })
    }

    private fun initialSnapshotSection(section: CitizenSnapshotSectionKey): Boolean {
        if (corridor != null) return corridor.snapshotSection(section)
        val horizontal = settings.initialHorizontalMargin + 1
        val vertical = settings.initialVerticalMargin + 3
        return section.x in ((kotlin.math.floor(minOf(origin.x, target.x)).toInt() - horizontal) shr 4)..
            ((kotlin.math.floor(maxOf(origin.x, target.x)).toInt() + horizontal) shr 4) &&
            section.z in ((kotlin.math.floor(minOf(origin.z, target.z)).toInt() - horizontal) shr 4)..
            ((kotlin.math.floor(maxOf(origin.z, target.z)).toInt() + horizontal) shr 4) &&
            section.y in ((kotlin.math.floor(minOf(origin.y, target.y)).toInt() - vertical) shr 4)..
            ((kotlin.math.floor(maxOf(origin.y, target.y)).toInt() + vertical) shr 4)
    }

    internal fun recordSnapshotCapture(blocks: Int) { capturedBlocks = blocks }
    internal fun recordSnapshotNativeReads(reads: Int) { nativeShapeReads += reads }

    private fun prepareOriginSteps(steps: MutableList<CitizenPlannedStep>) {
        // A nudge must not introduce a needless centre-and-reverse segment. The shortcut is
        // checked against current native geometry on this owner thread before accepting it.
        if (steps.size > 1 && !steps[0].action.isSpecialTraversal && !steps[1].action.isSpecialTraversal && steps.first().point.let {
                floor(it.x) == floor(origin.x) && floor(it.z) == floor(origin.z) && it.y == origin.y
            }) {
            val next = steps[1].point
            if (next.y == origin.y && permits(origin, next) && flatSupportClear(origin, next) &&
                citizenPacketStepClear(world, origin, next, true)) steps.removeAt(0)
        }
        // Detached paths omit their root. An offset pose can need its own cell centre
        // before crossing an open panel, or before opening rotates a closed panel.
        val centre = CitizenPoint(floor(origin.x) + .5, origin.y, floor(origin.z) + .5)
        val first = steps.firstOrNull()?.takeIf { it.action.isGroundStep }
        if (first != null && origin.distanceSquared(centre) > .000001) {
            val flat = first.point.y == origin.y
            val cell = CivPosition(floor(first.point.x).toInt(), floor(first.point.y).toInt(), floor(first.point.z).toInt())
            val opening = cell.y in minimumY until maximumY && citizenChunkReady(world, cell.x shr 4, cell.z shr 4) &&
                citizenRouteOpenable(world.getBlockAt(cell.x, cell.y, cell.z).blockData)?.isOpen == false
            if ((opening || flat && !flatSupportClear(origin, first.point) || !citizenPacketStepClear(world, origin, first.point, false)) &&
                allowed(CivPosition(floor(centre.x).toInt(), floor(centre.y).toInt(), floor(centre.z).toInt())) &&
                citizenPacketSupported(world, centre) && permits(origin, centre) && permits(centre, first.point) &&
                flatSupportClear(origin, centre) && (!flat || flatSupportClear(centre, first.point)) &&
                citizenPacketStepClear(world, origin, centre, false) &&
                citizenPacketStepClear(world, centre, first.point, opening))
                steps.add(0, CitizenPlannedStep(centre, CitizenRouteAction.WALK))
        }
    }

    /** The worker found a cheaper route behind us. Retain at most eight unchanged steps on the
     * current straight until both branches follow the same directed edge. No shortcut or jump. */
    private fun retainWalkedStreet(walked: List<CitizenPlannedStep>, steps: MutableList<CitizenPlannedStep>): Int? {
        val head = path.peekFirst() ?: return null
        val first = walked.size - path.size
        if (first < 0) return null
        val pending = path.iterator()
        for (index in first until minOf(walked.size, first + STREET_JOIN_LOOKAHEAD)) {
            val edge = pending.next()
            if (!edge.corner || edge.action != CitizenRouteAction.WALK || edge.start.y != edge.point.y ||
                edge.start != (walked.getOrNull(index - 1)?.point ?: origin) ||
                edge.point != walked[index].point || edge.action != walked[index].action ||
                edge.point.x - edge.start.x != head.point.x - head.start.x ||
                edge.point.z - edge.start.z != head.point.z - head.start.z) return null
            for (i in 1 until minOf(steps.size, CivsPaths.MAX_TRIP_CELLS)) {
                if (steps[i - 1].action != CitizenRouteAction.WALK) break
                if (steps[i - 1].point == edge.start && steps[i] == walked[index]) {
                    // The live queue still owns every step up to the join, including the current high-water mark.
                    steps.subList(0, i).clear()
                    steps.addAll(0, walked.subList(0, index))
                    return index + 1
                }
            }
        }
        return null
    }

    internal fun acceptSearch(result: CitizenSearchResult) {
        if (!searching) return
        roadRouting = result.roadRouting
        blockedPositions = result.blockedPositions
        searchStop = result.searchStop
        firstUnavailableBlock = result.firstUnavailableBlock
        result.failure?.let { fail(it); return }
        val steps = result.path?.toMutableList() ?: return
        if (pickup != null && !result.continuation && (steps.isEmpty() || steps.last().point != pickupEndpoint))
            return fail("path-changed")
        prepareOriginSteps(steps)
        val walked = earlySteps?.takeIf { forwardProgress > .000001 }
        earlySteps = null
        var common = 0
        if (walked != null) {
            while (common < walked.size && common < steps.size && walked[common] == steps[common]) common++
            if (common < walked.size && walked.size - common >= path.size)
                common = retainWalkedStreet(walked, steps) ?: return fail("path-changed")
            val discard = walked.size - common
            if (discard > 0) {
                // Only replace untouched trailing graph steps. Keep the actual in-flight waypoint and its stair profile.
                val tail = path.descendingIterator()
                for (index in walked.lastIndex downTo common) {
                    val queued = tail.next()
                    if (!queued.corner || queued.action != walked[index].action || queued.point != walked[index].point ||
                        queued.start != (walked.getOrNull(index - 1)?.point ?: origin)) return fail("path-changed")
                }
                repeat(discard) { path.removeLast() }
            }
        } else {
            path.clear()
        }
        var previous = steps.getOrNull(common - 1)?.point ?: origin
        for (step in steps.subList(common, steps.size)) {
            path.addLast(Waypoint(previous, step.point, action = step.action))
            // These actions use fixed travel speeds irrespective of the surface below the packet body.
            if (step.action == CitizenRouteAction.CRAWL)
                traversalMillis += 50L * ceil(sqrt(previous.distanceSquared(step.point)) / CITIZEN_CRAWL_STRIDE).toLong()
            if (step.action == CitizenRouteAction.GRAPPLE)
                traversalMillis += 50L * (CITIZEN_GRAPPLE_CAST_TICKS +
                    ceil(abs(previous.y - step.point.y) / CITIZEN_GRAPPLE_STRIDE).toLong() + ceil(1.0 / CITIZEN_GRAPPLE_STRIDE).toLong() +
                    2 * ceil((180.0 - MAX_WALK_YAW_ERROR) / CITIZEN_TURN_PER_TICK).toLong() + 4)
            previous = step.point
        }
        reusableSteps = steps.takeIf { reuseObserver != null && !result.continuation &&
            it.size in 1..CivsPaths.MAX_TRIP_CELLS &&
            it.all { step -> step.action.isGroundStep } }?.toList()
        if (traversalMillis != 0L) reuseObserver = null
        searching = false
        continuation = result.continuation
        continuationReason = result.continuationReason
        preparationPhase = if (continuation) "ready-segment" else "ready"
        asyncCancellation = null
        releaseSearch()
    }

    /**
     * Native reads here intentionally bypass the planning cache. A new wall or unloaded chunk
     * stops the route before the actor moves; the domain owner decides retry or safe recovery.
     */
    fun move(from: Location, speed: Double,
             movementAllowed: (Location, Location) -> Boolean = { _, _ -> true },
             openDoor: (Location) -> Boolean): Location? {
        waitingForCollision = false
        turning = false
        if (searching && path.isEmpty() || failure != null || finished) return null
        val observed = CitizenPoint(from.x, from.y, from.z)
        path.firstOrNull()?.observe(observed)
        if (nextTraversal != null) return moveTraversal(from, path.first, movementAllowed)
        straightenCorridor(observed)
        roundCorner(observed)
        // A large handoff turns in place first. Translating backwards while the body
        // catches up makes the native humanoid renderer reverse its own body heading.
        val stride = WALK_STRIDE * speed.coerceIn(.1, 5.0)
        // Route gravity has its own budget; a full-block drop must not consume the
        // horizontal walk. Bound each fall to one route level and the player sweep.
        val fallStride = ((fallingSpeed + .08) * .98).coerceAtMost(1.0)
        fun fallInPlace(allowStart: Boolean = false): Location? {
            val entry = path.firstOrNull() ?: return null
            if (!allowStart && fallingSpeed == 0.0 || !gravityStep(entry, from.y)) return null
            val candidate = fall(from, from.clone().also { it.y = max(entry.point.y, from.y - fallStride) }) ?: return null
            val end = CitizenPoint(candidate.x, candidate.y, candidate.z)
            return candidate.takeIf { it.y < from.y - .000001 && permits(observed, end) &&
                citizenPacketSegmentClear(world, observed, end, false, observed, null) && movementAllowed(from, it) }
        }
        val heading = heading(from, stride)
        // The visible bend can start turning a walker. Its feet still follow the current edge.
        val strideHeading = if (heading != null && admitLocalStep != null) {
            val next = path.first.point
            val dx = next.x - from.x
            val dz = next.z - from.z
            if (dx * dx + dz * dz > .00001) horizontalYaw(dx, dz) else null
        } else null
        val requiredHeading = strideHeading ?: heading
        val pitch = from.pitch + (-from.pitch).coerceIn(-CITIZEN_TURN_PER_TICK, CITIZEN_TURN_PER_TICK)
        if (requiredHeading != null && abs(citizenAngleChange(from.yaw, requiredHeading)) > MAX_WALK_YAW_ERROR) {
            turning = true
            val point = fallInPlace() ?: from.clone()
            fallingSpeed = if (abs(from.y - point.y - fallStride) < .000001) fallStride else 0.0
            return point.also { it.yaw = citizenTurn(from.yaw, requiredHeading, CITIZEN_TURN_PER_TICK); it.pitch = pitch }
        }
        var point = from.clone()
        var remaining = stride
        var moved = false
        var earned = 0.0
        fun finishSegment() {
            if (searching) return
            if (continuation && forwardProgress + earned <= .000001) fail("no-progress")
            else finished = true
        }
        var usedGravity = false
        var settling: Location? = null
        var previousDirection: org.bukkit.util.Vector? = null
        var steppedStair = false
        var checkedProfile: Map<CivPosition, CitizenCollisionSnapshot>? = null
        // A normal step can cross a cell centre. Spend its remainder in this same tick,
        // never save it for a later tick or accelerate after an obstruction clears.
        for (segment in 0 until 8) {
            if (segment > 0) straightenCorridor(CitizenPoint(point.x, point.y, point.z))
            var entry = path.firstOrNull()
            if (entry == null) { finishSegment(); break }
            if (entry.action.isSpecialTraversal) break
            if (entry.checkLocalStep) {
                if (!requireNotNull(admitLocalStep)(entry.start, entry.point)) { fail("target-unavailable"); break }
                entry.checkLocalStep = false
            }
            if (entry.action == CitizenRouteAction.STEP && !entry.profileChecked && entry.profileTerrain == null) {
                entry.profileChecked = true
                prepareStepProfile(entry, point)
                entry = requireNotNull(path.firstOrNull())
            }
            val profile = entry.profileTerrain
            if (profile != null && profile !== checkedProfile) {
                if (profile.any { (position, captured) ->
                        !citizenChunkReady(world, position.x shr 4, position.z shr 4) ||
                            citizenCollisionSnapshot(world, position.x, position.y, position.z) != captured
                    }) { fail("path-changed"); break }
                checkedProfile = profile
            }
            val next = entry.point
            val to = Location(world, next.x, next.y, next.z)
            val support = entry.support
            if (!citizenChunkReady(world, to.blockX shr 4, to.blockZ shr 4) ||
                !allowed(CivPosition(to.blockX, floor(to.y + .001).toInt(), to.blockZ)) ||
                !citizenPacketSupported(world, support) ||
                !travelCost(world.getBlockAt(floor(support.x).toInt(), citizenSupportY(support.y), floor(support.z).toInt())).isFinite()) {
                fail("path-changed"); break
            }
            if (!openDoor(to)) { fail("passage-blocked"); break }
            // Lift before ascending and centre ladder entry. Ordinary downhill travel
            // follows the horizontal route while gravity settles onto native support.
            val descending = gravityStep(entry, point.y)
            val waypoint = to.clone()
            // A native profile already contains the clear ramps and mandatory tread contacts.
            if (profile == null) {
                if (entry.action.alignsToLadder &&
                    (to.x - point.x) * (to.x - point.x) + (to.z - point.z) * (to.z - point.z) > .000001) {
                    waypoint.y = point.y
                } else if (to.y > point.y + .0001) {
                    waypoint.x = point.x
                    waypoint.z = point.z
                } else if (descending || to.y < point.y - .0001 &&
                    (to.x - point.x) * (to.x - point.x) + (to.z - point.z) * (to.z - point.z) > .000001) waypoint.y = point.y
            }
            val delta = waypoint.toVector().subtract(point.toVector())
            val stair = profile?.values?.any { it.bottomStair } == true
            val horizontal = sqrt(delta.x * delta.x + delta.z * delta.z)
            // A native stair spends the same X/Z stride as flat walking; Y is its supported lift.
            val distance = if (stair && horizontal > .000001) horizontal else delta.length()
            if (distance < .0001) {
                if (point.distanceSquared(to) < .000001) { path.removeFirst(); continue }
                if (!descending) break
            }
            val direction = if (distance < .0001) org.bukkit.util.Vector() else delta.clone().multiply(1.0 / distance)
            // Spend any remaining stride only on an edge the body already faces.
            if (strideHeading != null && previousDirection != null && horizontal > .0001 &&
                abs(citizenAngleChange(from.yaw, horizontalYaw(direction.x, direction.z))) > MAX_WALK_YAW_ERROR) break
            val straightStair = (stair || steppedStair) && previousDirection?.let { previous ->
                previous.x * direction.x + previous.z * direction.z > .000001 &&
                    abs(previous.x * direction.z - previous.z * direction.x) < .000001
            } == true
            if (previousDirection?.let { previous ->
                    (abs(previous.y) > .0001 || abs(direction.y) > .0001) &&
                        previous.clone().crossProduct(direction).lengthSquared() > .000001
                } == true && !straightStair) break
            val advance = min(distance, remaining)
            var candidate = if (advance == distance) waypoint else point.clone().add(direction.clone().multiply(advance))
            if (descending) {
                val lowered = fall(from, candidate.clone().also { it.y = max(to.y, from.y - fallStride) })
                if (lowered == null) { fail("movement-blocked"); break }
                candidate = lowered
                usedGravity = true
            }
            if (point.distanceSquared(candidate) < .000000000001) break
            val a = CitizenPoint(point.x, point.y, point.z)
            val b = CitizenPoint(candidate.x, candidate.y, candidate.z)
            // An accepted flat edge can lose its intermediate floor after capture.
            // Waypoint support alone cannot authorize a packet step over that hole.
            if (entry.action == CitizenRouteAction.WALK && entry.start.y == next.y && a.y == next.y && b.y == next.y && profile == null &&
                !flatSupportClear(a, b, movingEnd = true)) { fail("path-changed"); break }
            if (!permits(a, b)) { fail("movement-blocked"); break }
            val clear = if (descending || profile != null) citizenPacketSegmentClear(world, a, b, false, a, null)
                else citizenPacketStepClear(world, a, b, false)
            if (!clear) {
                // A step can hand off its centre before gravity has settled. A low ceiling ahead
                // can fit the landed walker while blocking the airborne chord. Finish the drop first.
                if (descending && a.y > entry.start.y + .0001) {
                    val landed = a.copy(y = entry.start.y)
                    if (citizenWalkingSupported(world, landed) &&
                        citizenPacketSegmentClear(world, landed, b.copy(y = landed.y), false, landed, null)) {
                        if (moved) break
                        settling = fallInPlace(allowStart = true)
                        if (settling != null) break
                    }
                }
                fail("movement-blocked"); break
            }
            val origin = CitizenPoint(from.x, from.y, from.z)
            if (moved && !usedGravity && !stair && !steppedStair && origin.y == next.y && b.y == next.y &&
                !flatSupportClear(origin, b, movingEnd = true)) break
            // Native players lift, then sweep horizontally across a stair riser. Preserve that
            // body/ceiling check at a straight stair join; other corners retain the packet chord.
            if ((stair || steppedStair) && abs(b.y - origin.y) > .562501) break
            if (moved && (!permits(origin, b) || !(if (straightStair)
                    citizenPacketStepClear(world, origin, b, false)
                else citizenPacketSegmentClear(world, origin, b, false, origin, null)))) break
            if (!movementAllowed(from, candidate)) {
                waitingForCollision = true
                break
            }
            earned += entry.walked(a, b)
            point = candidate
            moved = true
            steppedStair = steppedStair || stair
            remaining -= advance
            previousDirection = direction
            // A supported lower node still constrains the route, but its centre is
            // not a stop in mid-air. Keep the last landing and every climb boundary.
            val nextEntry = path.elementAtOrNull(1)
            // The normal walk tolerance is larger than the wire quantum protecting a native riser.
            val reached = if (profile != null) advance == distance else point.distanceSquared(to) < .000001
            if (reached || profile == null && descending &&
                abs(point.x - to.x) < .000001 && abs(point.z - to.z) < .000001 &&
                nextEntry != null && nextEntry.action.isGroundStep &&
                nextEntry.point.y <= to.y + .0001) path.removeFirst()
            if (path.isEmpty()) { finishSegment(); break }
            if (remaining < .000001 || advance < .000001) break
        }
        if (!moved) {
            point = settling ?: fallInPlace() ?: return null
            earned += path.firstOrNull()?.walked(observed, CitizenPoint(point.x, point.y, point.z)) ?: 0.0
            usedGravity = true
        }
        fallingSpeed = if (usedGravity && abs(from.y - point.y - fallStride) < .000001) fallStride else 0.0
        forwardProgress += min(earned, from.distance(point))
        val dx = point.x - from.x
        val dz = point.z - from.z
        // Exact geometric endpoints have no facing. A pure vertical leg must keep
        // its incoming angle instead of inheriting Location's default zero yaw.
        point.yaw = from.yaw
        if (heading != null || dx * dx + dz * dz > .00001) {
            // Leave room for float wraparound at the exact limit, or the next frame can reject its own yaw.
            val wanted = if (strideHeading != null && heading != null) citizenTurn(strideHeading, heading, MAX_WALK_YAW_ERROR - .001f)
                else heading ?: horizontalYaw(dx, dz)
            point.yaw = citizenTurn(from.yaw, wanted, CITIZEN_TURN_PER_TICK)
        }
        point.pitch = pitch
        if (reuseObserver != null) proposedMove = observed to CitizenPoint(point.x, point.y, point.z)
        return point
    }

    private fun flatSupportClear(from: CitizenPoint, to: CitizenPoint, movingEnd: Boolean = false): Boolean {
        return citizenFlatWalkClear(world, from, to, movingEnd)
    }

    internal fun releaseGrapple() {
        if (grapple != null) fail("path-changed")
    }

    internal fun standingExitObstructed() { if (navigating && !searching) fail("path-changed") }

    /** A single exit to the builder's newly validated stance. Resume the original trip on landing. */
    internal fun builderCanopyDescent(from: Location, standing: CivPosition): CitizenPacketRoute? {
        val policy = snapshotPolicy?.takeIf { it.specialTraversal } ?: return null
        if (failure != "no-path" || from.world !== world || from.point() != origin || avoiding.isNotEmpty() || pickup != null)
            return null
        val end = standing.point()
        val hook = CitizenWallGrapple(origin, end, canopyDescent = true)
        if (!hook.wallClear(world, origin, policy.traversalAllowed) || !citizenStandable(world, standing)) return null
        return replan(from, emptyList()).also { exit ->
            exit.acceptSearch(CitizenSearchResult(emptyList(), 1, path = listOf(CitizenPlannedStep(end, CitizenRouteAction.GRAPPLE)),
                continuation = true, continuationReason = "builder-canopy"))
            exit.grapple = hook
        }
    }

    /** Keep each cast, turn and physical leg in its own packet; never cut the corner through the wall. */
    private fun moveTraversal(from: Location, entry: Waypoint, movementAllowed: (Location, Location) -> Boolean): Location? {
        val policy = snapshotPolicy?.takeIf { it.specialTraversal }
        fun changed(): Location? { fail("path-changed"); return null }
        if (policy == null) return changed()
        val at = from.point()
        val end = entry.point
        val crawling = entry.action == CitizenRouteAction.CRAWL
        val height = if (crawling) CITIZEN_CRAWL_HEIGHT else 1.8
        fun safeFeet(point: CitizenPoint): Boolean {
            val x = floor(point.x).toInt()
            val z = floor(point.z).toInt()
            val y = citizenSupportY(point.y)
            return y in minimumY until maximumY && citizenChunkReady(world, x shr 4, z shr 4) &&
                policy.traversalAllowed(CivPosition(x, y, z)) && citizenPacketSupported(world, point, allowClimbable = false) &&
                travelCost(world.getBlockAt(x, y, z)).isFinite()
        }
        fun allowedSweep(a: CitizenPoint, b: CitizenPoint): Boolean {
            val minFeet = floor(min(a.y, b.y) + .001).toInt()
            val maxFeet = floor(max(a.y, b.y) + .001).toInt()
            for (x in floor(min(a.x, b.x) - .299).toInt()..floor(max(a.x, b.x) + .299).toInt())
                for (z in floor(min(a.z, b.z) - .299).toInt()..floor(max(a.z, b.z) + .299).toInt()) {
                    if (!citizenChunkReady(world, x shr 4, z shr 4)) return false
                    for (y in minFeet - 1..floor(max(a.y, b.y) + height - .001).toInt()) {
                        val cell = CivPosition(x, y, z)
                        if (y !in minimumY until maximumY || !policy.traversalAllowed(cell) ||
                            y in minFeet..maxFeet && !allowed(cell) || citizenRouteOpenable(world.getBlockAt(x, y, z).blockData) != null) return false
                    }
                }
            return permits(a, b, height)
        }
        val hook = if (crawling) null else grapple ?: CitizenWallGrapple(entry.start, end).also { grapple = it }
        if (hook != null) {
            if (at.distanceSquared(hook.feet) > .000001 || !hook.wallClear(world, at, policy.traversalAllowed)) return changed()
            if (hook.castTicks == 0 && (!safeFeet(at) || !safeFeet(end) || !allowedSweep(at, at) || !allowedSweep(end, end) ||
                    !citizenPacketBodyClear(world, at, false) || !citizenPacketBodyClear(world, end, false))) return changed()
            if (hook.canopyDescent && hook.castTicks == 0 && (!allowedSweep(at, hook.corner) || !allowedSweep(hook.corner, end) ||
                    !citizenPacketSegmentClear(world, at, hook.corner, false, at, null) ||
                    !citizenPacketSegmentClear(world, hook.corner, end, false, hook.corner, null))) return changed()
        } else if (at.y != end.y || entry.start.y != end.y || abs(floor(entry.start.x) - floor(end.x)) +
            abs(floor(entry.start.z) - floor(end.z)) > 1 || !safeFeet(at)) return changed()
        val goal = if (hook != null && !hook.cornerReached) hook.corner else end
        val dx = goal.x - at.x
        val dz = goal.z - at.z
        val overLip = hook != null && hook.descending && !hook.cornerReached
        val facingX = if (hook == null) dx else (hook.anchor.x - hook.low.x) * (if (overLip) -1 else 1)
        val facingZ = if (hook == null) dz else (hook.anchor.z - hook.low.z) * (if (overLip) -1 else 1)
        val yaw = if (abs(facingX) + abs(facingZ) > .00001)
            Math.toDegrees(atan2(-facingX, facingZ)).toFloat() else from.yaw
        val pose = from.clone().also {
            it.yaw = citizenTurn(from.yaw, yaw, CITIZEN_TURN_PER_TICK)
            val pitch = if (hook == null) 0f else {
                val eyeToHook = hook.anchor.y - at.y - 1.62
                val reach = kotlin.math.hypot(hook.anchor.x - at.x, hook.anchor.z - at.z)
                -Math.toDegrees(atan2(eyeToHook, reach)).toFloat().coerceIn(-62f, 62f)
            }
            it.pitch += (pitch - it.pitch).coerceIn(-CITIZEN_TURN_PER_TICK, CITIZEN_TURN_PER_TICK)
        }
        if (abs(citizenAngleChange(from.yaw, yaw)) > MAX_WALK_YAW_ERROR) { turning = true; return pose }
        if (hook != null && hook.castTicks < CITIZEN_GRAPPLE_CAST_TICKS) { hook.castTicks++; return pose }
        val distance = sqrt(at.distanceSquared(goal))
        val stride = hook?.stride ?: CITIZEN_CRAWL_STRIDE
        if (stride == 0.0 && hook != null) { hook.pullTicks++; return pose }
        val b = if (distance <= stride) goal else CitizenPoint(at.x + dx * stride / distance,
            at.y + (goal.y - at.y) * stride / distance, at.z + dz * stride / distance)
        if (!allowedSweep(at, b) || !citizenPacketSegmentClear(world, at, b, false, at, height, null) ||
            crawling && !citizenFlatSupportClear(at, b, supported = ::safeFeet)) return changed()
        if (b == end && (!safeFeet(b) || (!crawling || path.elementAtOrNull(1)?.action != CitizenRouteAction.CRAWL) &&
                !citizenPacketBodyClear(world, b, false))) return changed()
        val next = Location(world, b.x, b.y, b.z, pose.yaw, pose.pitch)
        if (!movementAllowed(from, next)) { waitingForCollision = true; return null }
        // A grapple follows two perpendicular legs; projecting its mantle on a tall diagonal loses real progress.
        forwardProgress += if (hook == null) entry.walked(at, b) else sqrt(at.distanceSquared(b))
        if (hook != null) {
            hook.pullTicks++
            hook.feet = b
            if (b == hook.corner) hook.cornerReached = true
        }
        if (b == end) {
            path.removeFirst()
            grapple = null
            if (path.isEmpty()) finished = true
        }
        return next
    }

    private fun gravityStep(entry: Waypoint, y: Double): Boolean = entry.profileTerrain == null && entry.point.y < y - .0001 &&
        entry.action.isGroundStep &&
        (floor(entry.start.x) != floor(entry.point.x) || floor(entry.start.z) != floor(entry.point.z))

    /** Refine only this admitted edge; the A* cells, route policy and capture budgets stay unchanged. */
    private fun prepareStepProfile(entry: Waypoint, at: Location) {
        val from = CitizenPoint(at.x, at.y, at.z)
        val to = entry.point
        val horizontal = (to.x - from.x) * (to.x - from.x) + (to.z - from.z) * (to.z - from.z)
        if (horizontal !in .0025..4.0 ||
            abs(to.y - from.y) <= .13 || !citizenStepHeightAllowed(from.y, to.y)) return
        val low = min(from.y, to.y)
        val high = max(from.y, to.y)
        val terrain = linkedMapOf<CivPosition, CitizenCollisionSnapshot>()
        val floors = mutableListOf<BoundingBox>()
        // One adjacent-cell edge: at most 4 x 4 x 4 native cells, never a world scan.
        for (x in floor(min(from.x, to.x) - .3).toInt()..floor(max(from.x, to.x) + .3).toInt())
            for (z in floor(min(from.z, to.z) - .3).toInt()..floor(max(from.z, to.z) + .3).toInt()) {
                if (!citizenChunkReady(world, x shr 4, z shr 4)) return
                for (y in floor(low).toInt() - 1..floor(high).toInt()) {
                    if (y !in minimumY until maximumY) return
                    val state = citizenCollisionSnapshot(world, x, y, z)
                    if (state.liquid || state.door) continue
                    val support = state.boxes.filter { it.maxY in low - .001..high + .001 }
                    if (support.isEmpty()) continue
                    terrain[CivPosition(x, y, z)] = state
                    floors += support
                }
            }
        val points = citizenStepProfile(from, to, floors) ?: return
        var previous = from
        for (point in points) {
            if (!allowed(CivPosition(floor(point.x).toInt(), floor(point.y + .001).toInt(), floor(point.z).toInt())) ||
                !permits(previous, point) || !citizenPacketSegmentClear(world, previous, point, false, previous, null)) return
            previous = point
        }
        previous = from
        val refined = points.map { point ->
            Waypoint(previous, point, corner = false, action = CitizenRouteAction.STEP,
                support = entry.support, profileTerrain = terrain).also { previous = point }
        }
        path.removeFirst()
        for (waypoint in refined.asReversed()) path.addFirst(waypoint)
    }

    /** Clip gravity against the swept feet, then validate the actual packet chord above. */
    private fun fall(from: Location, candidate: Location): Location? {
        val floors = mutableListOf<BoundingBox>()
        var liquidEdge = false
        for (x in floor(min(from.x, candidate.x) - .299).toInt()..floor(max(from.x, candidate.x) + .299).toInt())
            for (z in floor(min(from.z, candidate.z) - .299).toInt()..floor(max(from.z, candidate.z) + .299).toInt()) {
                if (!citizenChunkReady(world, x shr 4, z shr 4)) return null
                for (y in floor(candidate.y).toInt() - 1..floor(from.y).toInt()) {
                    if (y !in minimumY until maximumY) return null
                    val state = citizenCollisionSnapshot(world, x, y, z)
                    if (state.liquid && y + 1.0 == from.y) liquidEdge = true
                    floors += state.boxes.filter {
                        it.maxY <= from.y + .000001 && it.maxY >= candidate.y
                    }
                }
            }
        // Gravity may change only Y: a general body slide can also clip X/Z at a
        // taller neighbouring floor. Keeping its Y but restoring the intended X/Z
        // would move inside that floor. Stay above every support crossed by this
        // packet's horizontal footprint; the caller still validates its full body.
        val horizontalFrom = org.bukkit.util.Vector(from.x, .5, from.z)
        val horizontalTo = org.bukkit.util.Vector(candidate.x, .5, candidate.z)
        val direction = horizontalTo.clone().subtract(horizontalFrom)
        val distance = direction.length()
        // The heel can still overlap irrigation when the centre reaches a lower crop bed.
        // Delay the small drop only over a real landing. Liquid itself never supplies support.
        if (liquidEdge && distance > .0000001 && from.y - candidate.y <= .13 &&
            floors.any { it.maxY == candidate.y && it.contains(candidate.x, candidate.y - .001, candidate.z) })
            candidate.y = from.y
        for (floor in floors) {
            val footprint = BoundingBox(floor.minX - .299 + .0000001, 0.0, floor.minZ - .299 + .0000001,
                floor.maxX + .299 - .0000001, 1.0, floor.maxZ + .299 - .0000001)
            if (footprint.contains(horizontalFrom) || footprint.contains(horizontalTo) ||
                distance > .0000001 && footprint.rayTrace(horizontalFrom, direction, distance) != null)
                candidate.y = max(candidate.y, floor.maxY)
        }
        return candidate
    }

    /**
     * Remove grid zigzags only inside a built, flat corridor. Every sampled body
     * footprint keeps the original cheap surface; an adjacent lawn never licenses a shortcut.
     */
    private fun straightenCorridor(from: CitizenPoint) {
        val first = path.firstOrNull() ?: return
        if (first.corridorChecked || first.behindHighWater(from)) return
        first.corridorChecked = true
        val candidates = path.take(6).takeWhile { it.action == CitizenRouteAction.WALK && it.profileTerrain == null &&
            abs(it.point.y - from.y) <= .0001 && from.distanceSquared(it.point) <= 25.0 }
        if (candidates.size < 2) return
        var previousPoint = from
        val gridLength = candidates.sumOf { step -> sqrt(previousPoint.distanceSquared(step.point)).also { previousPoint = step.point } }
        // Collinear nodes need no shortcut; keep the next corner available to ordinary rounding.
        if (gridLength - sqrt(from.distanceSquared(candidates.last().point)) < .05) return
        fun built(point: CitizenPoint): Boolean {
            for (x in floor(point.x - .299).toInt()..floor(point.x + .299).toInt())
                for (z in floor(point.z - .299).toInt()..floor(point.z + .299).toInt()) {
                    if (!citizenChunkReady(world, x shr 4, z shr 4) ||
                        !allowed(CivPosition(x, floor(point.y + .001).toInt(), z)) ||
                        travelCost(world.getBlockAt(x, citizenSupportY(point.y), z)).let { !it.isFinite() || it > 1.000001 }) return false
                }
            return citizenPacketSupported(world, point)
        }
        if (!built(from)) return
        val target = candidates.last().point
        val length = sqrt(from.distanceSquared(target))
        if (length < .2) return
        // The eventual packets follow this whole chord. A policy boundary touched at
        // a sample join must not disappear when the ray is split into shorter pieces.
        if (!flatSupportClear(from, target) || !permits(from, target) || !citizenPacketStepClear(world, from, target, false)) return
        // One candidate and at most twenty-five short chords per admitted segment.
        val count = kotlin.math.ceil(length / .2).toInt()
        var previous = from
        for (sample in 1..count) {
            val fraction = sample.toDouble() / count
            val point = CitizenPoint(from.x + (target.x - from.x) * fraction, from.y,
                from.z + (target.z - from.z) * fraction)
            if (!built(point) || !permits(previous, point) ||
                !citizenPacketSegmentClear(world, previous, point, false, previous, null)) return
            previous = point
        }
        repeat(candidates.size) { path.removeFirst() }
        path.addFirst(Waypoint(from, target, corner = false, straightCorridor = true).also { it.corridorChecked = true })
    }

    /**
     * Round one flat corner inside its existing cell. The quadratic stays within .15
     * blocks of the authored legs; each short chord retains live support, protection,
     * body clearance and surface cost. Stairs, ladders and tight corners keep their nodes.
     */
    private fun roundCorner(from: CitizenPoint) {
        val first = path.firstOrNull()?.takeIf { it.corner && !it.action.isSpecialTraversal } ?: return
        if (first.behindHighWater(from)) return
        val corner = first.point
        val next = path.elementAtOrNull(1)?.takeUnless { it.action.isSpecialTraversal }?.point ?: return
        if (abs(from.y - corner.y) > .0001 || abs(next.y - corner.y) > .0001) return
        val incoming = org.bukkit.util.Vector(corner.x - from.x, 0.0, corner.z - from.z)
        val outgoing = org.bukkit.util.Vector(next.x - corner.x, 0.0, next.z - corner.z)
        val distance = incoming.length()
        val ahead = outgoing.length()
        if (distance !in .15.. .45 || ahead < .6) return
        incoming.multiply(1.0 / distance)
        outgoing.multiply(1.0 / ahead)
        val angle = incoming.dot(outgoing)
        if (angle > .999 || angle < -.01) return
        val radius = min(.4, ahead * .45)
        val end = CitizenPoint(corner.x + outgoing.x * radius, corner.y, corner.z + outgoing.z * radius)
        val rounded = (1..6).map { index ->
            val t = index / 6.0
            val a = (1 - t) * (1 - t)
            val b = 2 * (1 - t) * t
            val c = t * t
            CitizenPoint(a * from.x + b * corner.x + c * end.x, corner.y,
                a * from.z + b * corner.z + c * end.z)
        }
        val cost = travelCost(world.getBlockAt(floor(corner.x).toInt(), citizenSupportY(corner.y), floor(corner.z).toInt()))
        var previous = from
        for (point in rounded) {
            for (x in floor(point.x - .299).toInt()..floor(point.x + .299).toInt())
                for (z in floor(point.z - .299).toInt()..floor(point.z + .299).toInt())
                    if (!allowed(CivPosition(x, floor(point.y + .001).toInt(), z))) return
            if (!flatSupportClear(previous, point) || !permits(previous, point) ||
                !citizenPacketStepClear(world, previous, point, false) ||
                travelCost(world.getBlockAt(floor(point.x).toInt(), citizenSupportY(point.y), floor(point.z).toInt())) > cost) return
            previous = point
        }
        previous = from
        val waypoints = rounded.map { point -> Waypoint(previous, point, false).also { previous = point } }
        path.removeFirst()
        for (waypoint in waypoints.asReversed()) path.addFirst(waypoint)
    }

    /** Anticipate a corner along the validated polyline; never move along this look-ahead chord. */
    private fun heading(from: Location, stride: Double): Float? {
        path.firstOrNull()?.takeIf { it.straightCorridor }?.point?.let { point ->
            val dx = point.x - from.x
            val dz = point.z - from.z
            if (dx * dx + dz * dz > .00001) return horizontalYaw(dx, dz)
        }
        val start = from.point()
        var previous = start
        // Follow the overall admitted corridor rather than alternately facing every
        // cardinal grid edge. Level changes still terminate the look-ahead below.
        var remaining = (stride * 12).coerceIn(1.5, 3.0)
        var aim = previous
        var walked = 0.0
        var localHeading: Float? = null
        for (waypoint in path) {
            val next = waypoint.point
            val changesLevel = abs(next.y - from.y) > .13
            // Settle or climb in the current column without turning toward its centre.
            // A step into another column must be faced before lifting off the support.
            val column = if (admitLocalStep == null) start else previous
            if (changesLevel && floor(next.x) == floor(column.x) && floor(next.z) == floor(column.z)) break
            val dx = next.x - previous.x
            val dz = next.z - previous.z
            val distance = sqrt(dx * dx + dz * dz)
            if (distance > .0001) {
                val part = min(1.0, remaining / distance)
                aim = CitizenPoint(previous.x + dx * part, from.y, previous.z + dz * part)
                if (admitLocalStep != null) {
                    val length = distance * part
                    // A U-turn has two opposite tangents. Its chord can point backwards before the tip.
                    val bearing = horizontalYaw(dx, dz)
                    walked += length
                    val first = localHeading
                    if (first == null) localHeading = bearing else {
                        val bend = citizenAngleChange(first, bearing)
                        if (abs(bend) > .001f) return first + bend * (length / walked).toFloat()
                    }
                }
                remaining -= distance * part
                if (remaining <= .0001) break
            }
            if (changesLevel) break
            previous = next
        }
        if (localHeading != null) return localHeading
        val dx = aim.x - from.x
        val dz = aim.z - from.z
        return if (dx * dx + dz * dz > .00001) horizontalYaw(dx, dz) else null
    }

    private fun fail(reason: String) {
        grapple = null
        pickupEndpoint = null
        reuseObserver = null
        reusableSteps = null
        proposedMove = null
        observedGround.clear()
        reuseFailure?.invoke()
        reuseFailure = null
        failure = reason
        searching = false
        preparationPhase = "failed"
        asyncCancellation?.invoke()
        asyncCancellation = null
        path.clear()
        releaseSearch()
    }

    private fun releaseSearch() {
        directSearch?.cancel()
        directSearch = null
        directCapture = null
        directTerrain.clear()
    }

}
