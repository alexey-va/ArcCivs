package ru.arc.civs

import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Tag
import org.bukkit.block.Block
import ru.arc.paper.npc.PacketPlayerNpc
import java.util.UUID
import kotlin.math.abs

/** One owning-thread navigation frame advances all admitted resident routes. */
internal class CivsCitizenMotion(
    private val runtime: CitizenRuntime,
    private val collisionsOwner: () -> CivsCitizenCollisions,
    private val routesOwner: () -> CivsCitizenRoutes,
    private val workOwner: () -> CivsCitizenWork,
    private val logisticsOwner: () -> CivsCitizenLogistics,
    private val audienceOwner: () -> CivsCitizenAudience,
    private val navigation: CivsResidentNavigation,
    private val paths: CivsPaths,
    private val threats: CivsResidentThreats,
    private val admission: CivsCitizenAdmissions,
    private val footstep: ((UUID, UUID, PacketPlayerNpc, Location, Location) -> Unit)?,
    private val surfaceSpeed: (org.bukkit.block.Block) -> Double,
    private val doorBlocked: (UUID, CivPosition) -> Boolean,
    private val navigationClock: () -> Long,
) {
    private val collisions get() = collisionsOwner()
    private val routes get() = routesOwner()
    private val workRuntime get() = workOwner()
    private val logistics get() = logisticsOwner()
    private val audience get() = audienceOwner()

    /** One shared timer advances bounded searches and resident movement; no server entity is ticked. */
    fun activateNavigating(): List<CitizenViewer>? {
        checkCitizenMainThread()
        runtime.wanderHandoffs = 2 // Current tick. Existing walks get their next steps before a new outing.
        if (runtime.closed.get() || runtime.actors.isEmpty()) return null
        runtime.navigationTick++
        val now = navigationClock()
        runtime.navigationCadenceMillis = if (runtime.navigationAt == 0L) 0 else (now - runtime.navigationAt).coerceAtLeast(0)
        runtime.navigationAt = now
        paths.pulse()
        navigation.pulse()
        threats.tick()
        val viewers = audience.viewers()
        val chunks = CitizenRouteChunkReadiness()
        runtime.navigationChunks = chunks
        try {
            advanceActors(viewers, now, chunks)
        } finally {
            runtime.navigationChunks = null
        }
        return viewers
    }

    private fun advanceActors(viewers: List<CitizenViewer>, now: Long, chunks: CitizenRouteChunkReadiness) {
        var separationBudget = 4 // Shared by overlap exits, separation and fresh dynamic-body detours.
        val pedestrians = if (runtime.entityCollisions || viewers.isEmpty() || runtime.actors.size < 2) null else
            CitizenPedestrians(runtime.navigationTick).also { frame ->
                for (actor in runtime.actors.values) {
                    val npc = actor.npc
                    if (!npc.isValid || actor.sleeping || npc.isSeated || actor.traversal != null) continue
                    val at = npc.location
                    val feet = at.point()
                    if (citizenHasViewer(actor.worldId, feet, viewers, npc.viewRange.toInt()))
                        frame.add(actor.workerId, actor.worldId, feet, npc.scale, npc.height,
                            at.yaw.takeIf { actor.route?.motion?.navigating == true })
                }
            }
        val wanderExtensions = ArrayList<() -> Unit>(runtime.wanderHandoffs)
        // Admission can rotate the live map. Keep a single ordered snapshot for this pass.
        val actors = runtime.actors.values.toMutableList()
        if (actors.any { it.residentYield != null || it.route?.bodyBlockedSince != null }) actors.sortBy {
            when { it.residentYield != null -> 0; it.route?.bodyBlockedSince != null -> 1; else -> 2 }
        }
        for (actor in actors) {
            val npc = actor.npc
            val motionAtStart = actor.route?.motion
            if (actor.traversal != null && npc.isValid) {
                if (routes.transferPending(actor)) {
                    runtime.traversal.clear(actor)
                    continue
                }
                if (actor.traversal == CitizenRouteAction.GRAPPLE && motionAtStart?.grapple != null &&
                    (routes.navigationHeld(actor) || !audience.activeAt(actor, viewers) ||
                        actor.route?.demandChunks?.let { chunks.ready(npc.world, it) } == false)) motionAtStart.releaseGrapple()
                if (motionAtStart?.nextTraversal != actor.traversal) {
                    runtime.traversal.clear(actor)
                    if (!leaveTraversal(actor)) {
                        if (actor.traversal == CitizenRouteAction.GRAPPLE) {
                            leaveUnsupportedLip(actor)
                            continue
                        }
                        if (motionAtStart?.navigating == true && !motionAtStart.searching) {
                            if (!citizenPacketBodyClear(npc.world, npc.location.point(), false)) motionAtStart.standingExitObstructed()
                            else continue
                        }
                    }
                }
            }
            if (!routes.canResetNightShelter(actor)) actor.nightHomeProgress.clear()
            if (npc.isSeated) { actor.footsteps.reset(); continue }
            if (separationBudget > 0 && (actor.traversal == null || actor.traversal == CitizenRouteAction.CRAWL &&
                    motionAtStart?.nextTraversal != CitizenRouteAction.CRAWL) && npc.isValid && !actor.sleeping && actor.supplyPickup == null &&
                !logistics.collectedPending(actor) &&
                !actor.cycle.phase.transferring &&
                audience.activeAt(actor, viewers)) {
                separationBudget--
                citizenRotateAfterAdmission(runtime.actors, actor.workerId)
                if (collisions.escapeTerrain(actor, now)) continue
                if (actor.traversal == null && runtime.entityCollisions && !routes.navigationHeld(actor)) {
                    if (collisions.advanceResidentYield(actor)) continue
                    val separated = collisions.separateResident(actor)
                    if (separated == true) {
                        actor.route?.progressTick = runtime.navigationTick
                        continue
                    }
                    val blocked = actor.route?.takeIf { it.wanderWalk == null }
                    if (separated == false && blocked != null && collisions.recoverFoodOverlap(actor, blocked, now)) continue
                    if (blocked?.bodyBlockedSince != null) {
                        if (collisions.retryOccupiedDeliveryArrival(actor, blocked, now)) continue
                        if (collisions.endpointResident(actor, blocked) == null) {
                            if (routes.handleBodyContact(actor, blocked, now)) continue
                        } else if (collisions.retryOccupiedEndpoint(actor, blocked, now)) continue
                        else if (collisions.stepPendingEndpointArrival(actor, blocked, now)) {
                            blocked.progressTick = runtime.navigationTick
                            continue
                        }
                    }
                }
            }
            if (runtime.entityCollisions && actor.residentYield != null) {
                // A skipped separation-budget frame is still owned by the bounded yield.
                actor.route?.progressTick = runtime.navigationTick
                continue
            }
            val route = actor.route
            if (route?.crawlExitOnly == true && actor.traversal == null) {
                routes.cancelRoute(actor)
                continue
            }
            if (npc.isValid) {
                val previous = actor.observedYaw
                if (!actor.sleeping && !actor.observedSleeping && previous != null &&
                    abs(citizenAngleChange(previous, npc.bodyYaw)) > 17f)
                    routes.navigationDiagnostic(actor, "abrupt-turn", route?.target ?: npc.location, now)
                // A new leg or observed travel ends the previous in-place turn.
                val turningAt = if (route?.motion?.turning == true && !actor.sleeping && !actor.observedSleeping)
                    npc.location.point() else null
                if (turningAt == null || actor.turnOrigin?.distanceSquared(turningAt)?.let { it > .000001 } != false ||
                    runtime.navigationTick - actor.turnSinceTick > 40) {
                    actor.turnOrigin = turningAt
                    actor.turnSinceTick = runtime.navigationTick
                    actor.turnAmount = 0f
                } else if (route != null && previous != null) {
                    actor.turnAmount += abs(citizenAngleChange(previous, npc.bodyYaw))
                    if (actor.turnAmount >= 270f) routes.navigationDiagnostic(actor, "turn-loop", route.target, now)
                }
                actor.observedYaw = npc.bodyYaw
                actor.observedSleeping = actor.sleeping
            }
            if (route == null && !actor.sleeping && actor.workerId !in runtime.pendingHarm && npc.isValid) {
                actor.lookYaw?.let { yaw ->
                    if (actor.foresterWait?.lookYaw == yaw && actor.attacker == null && !citizenHasViewer(actor, viewers))
                        actor.releaseForesterWait()
                    else citizenFace(npc, yaw, actor.lookPitch, if (actor.attacker != null) 16f else CITIZEN_TURN_PER_TICK)
                }
            }
            if (route == null || routes.navigationHeld(actor) || !npc.isValid ||
                !canAdvance(actor, route, viewers) ||
                route.demandChunks?.let { chunks.ready(npc.world, it) } == false) {
                route?.awaitingReadiness = true
                route?.timing?.holdWalking(now)
                actor.footsteps.reset()
                continue
            }
            if (route.awaitingReadiness) {
                route.awaitingReadiness = false
                route.timing.resumeWalking(now)
                route.progressTick = runtime.navigationTick
            }
            val city = runtime.cityById(actor.cityId) ?: continue
            val walk = route.wanderWalk
            if (walk != null) {
                val walking = actor.wander.needed(actor, viewers, runtime.navigationTick)
                // Finish a step in the air before parking. No new leg is admitted while landing.
                if (!walking && (route.motion.finished || route.motion.failure != null ||
                        citizenWalkingSupported(npc.world, npc.location.point()))) {
                    routes.cancelRoute(actor)
                    continue
                }
                if (advanceWander(actor, city, route, walk, now, viewers, pedestrians,
                        canContinue = walking && runtime.wanderHandoffs > 0, parking = !walking)) runtime.wanderHandoffs--
                else if (walking && wanderExtensions.size < runtime.wanderHandoffs && actor.route === route && walk.continuous && walk.canExtend &&
                    route.motion.failure == null && !route.motion.finished && route.motion.remainingNodes <= 5 && walk.remaining.isEmpty()) {
                    wanderExtensions += {
                        if (actor.route === route) {
                            citizenRotateAfterAdmission(runtime.actors, actor.workerId)
                            routes.extendWander(actor, city, route, walk, now, shortHandoff = true)
                        }
                    }
                }
                continue
            }
            val waitMillis = routes.observeArrivalWaitMillis(actor, route)
            val watch = actor.patrolWatch?.takeIf { route.idleAnchor != null && route.idleAnchor == actor.patrolTarget }
            if (watch?.current(city) == false || route.trip?.validFor(city) == false ||
                route.traversalTerritory != null && (route.idleAnchor != null || route.motion.nextTraversal != null) &&
                    route.traversalTerritory?.matches(city) == false) {
                // Replan from the observed position after a building change; this is not a stuck-route recovery.
                if (route.idleAnchor != null && route.idleAnchor == actor.patrolTarget) actor.patrolTarget = null
                routes.cancelForContinuation(actor, city, route)
                continue
            }
            // Off screen, give the final branch a short head start over a provisional turn.
            // A spectator can arrive mid-search. Slow trips must keep walking before recovery.
            val waitingForSteps = route.motion.searching && (route.motion.remainingNodes == 0 ||
                route.motion.forwardProgress == 0.0 && waitMillis in 0L until 2_000L && !citizenHasViewer(actor, viewers))
            route.observeStepWait(now, waitingForSteps)
            if (waitingForSteps) {
                if (routes.recoverNavigation(actor, route.target, now, timedOnly = true)) continue
                if (now >= route.preparationReportAfter) {
                    route.preparationReportAfter = now + 10_000
                    CivsDiagnostics.event("citizen_route_preparing", "city" to actor.cityId,
                        "worker" to actor.workerId, "cycle" to actor.plan.token.completedCycles,
                        "phase" to actor.cycle.phase, "state" to route.motion.preparationPhase,
                        "elapsed_ms" to route.timing.preparationElapsed(now),
                        "first_step_ms" to route.firstStepMillis, "max_step_wait_ms" to route.longestStepWaitMillis(now),
                        "path_nodes" to route.motion.nodeCount, "captured_blocks" to route.motion.capturedBlocks, "native_shape_reads" to route.motion.nativeShapeReads,
                        "actual" to npc.location.point().coordinates(), "target" to route.target.point().coordinates())
                }
                continue
            }
            // A player's small push can permit one forward frame without clearing the obstruction.
            // Count only ready navigation frames; capture/search cannot expire this protection.
            if (route.nativeCollisionTicks > 0) route.nativeCollisionTicks--
            route.previousMotion?.let { previous ->
                if (route.motion.failure != null && previous.failure == null && route.replanReason in setOf("player-blocked", "resident-blocked")) {
                    // A person can seal a narrow corridor. Keep the original route ready
                    // to resume when they leave; a failed detour never licenses teleporting.
                    route.motion.cancel()
                    route.motion = previous
                    if (route.bodyDetourStarted) route.bodyDetourFailed = true
                } else previous.cancel()
                route.previousMotion = null
                route.motionReady(runtime.navigationTick, now)
                actor.navigationEpisodeProgress = 0.0
                route.path = null
            }
            val motion = route.motion
            motion.bodyContactAllowed = !runtime.entityCollisions || collisions.passingBodies(actor)
            // Stop on the first valid arrival tick, including at any usable side of a barrel.
            // Waiting for the coarse work pulse used to keep walking around the barrel after arrival.
            val travelTarget = actor.combatDestination ?: actor.foodSource?.let(city::building)?.control ?:
                actor.mineVisit?.takeIf { it.owns(route.authored) }?.goal ?:
                if (actor.returningToWarehouse) actor.plan.storage else when (actor.cycle.phase) {
                CitizenPhase.TO_STORAGE, CitizenPhase.TO_WORK, CitizenPhase.RETURNING -> actor.plan.travelTarget(actor.cycle.phase)
                else -> null
            }
            val physicalFood = actor.foodPickupSource?.takeIf {
                actor.combatDestination == null && actor.foodSource == it.buildingId
            }
            if (!motion.searching && travelTarget != null && !actor.sheltering && actor.mealVisit == null && actor.tavernService == null && actor.collectionSeek == null && actor.collectionHome == null &&
                (actor.returningToWarehouse || actor.plan.idleReason in listOf(null, "placing")) &&
                (physicalFood?.let { routes.arrivalBodyClear(actor) && actor.canReachSelectedFood(city, it) }
                    ?: routes.arrivedAt(actor, city, npc.world, travelTarget))) {
                if (motion.hasContainerGoal && actor.plan.courier?.carrying == true) route.reachedCargoControl = travelTarget
                motion.observeAcceptedArrival(npc.location.point())
                motion.cancel()
                route.trip?.let { paths.complete(city, it) }
                route.completion = CitizenNavigationCompletion(null)
                actor.arrivalWait = null
                continue
            }
            if (!motion.searching && !route.planningReported) {
                route.planningReported = true
                // Shared A* admission can wait many frames. Only frames with a ready
                // route are movement opportunities; its first turn is not a stall.
                route.motionReady(runtime.navigationTick, now)
                actor.navigationEpisodeProgress = 0.0
                val elapsed = (now - route.startedAt).coerceAtLeast(0)
                if (elapsed >= 1_000 || route.storageReason != null || city.inventory?.mode == CivStorageMode.PHYSICAL &&
                    actor.plan.type == BuildingType.WAREHOUSE && actor.plan.courier?.carrying == true &&
                    actor.cycle.phase == CitizenPhase.RETURNING) {
                    val failure = motion.failure
                    val event = if (failure == null) "citizen_route_ready" else "citizen_route_failed"
                    val state = when {
                        failure != null -> "failed"
                        motion.continuation -> "segment-ready"
                        else -> "path-ready"
                    }
                    CivsDiagnostics.event(event, "city" to actor.cityId,
                        "worker" to actor.workerId, "route_started_at" to route.startedAt,
                        "reason" to route.storageReason, "source" to route.storageBuilding,
                        "phase" to actor.cycle.phase, "state" to state,
                        "first_step_ms" to route.firstStepMillis, "max_step_wait_ms" to route.longestStepWaitMillis(now),
                        "elapsed_ms" to elapsed, "path_nodes" to motion.nodeCount, "failure" to failure,
                        "intermediate" to route.intermediate, "corridor_hint" to motion.hasCourierCorridorHint)
                }
            }
            if (route.path == null) motion.endpoint?.let { route.path = CitizenPathSnapshot(motion.nodeCount, it, false) }
            // The first terminal no-path can keep its current intent and start from the rim.
            if (route.completion == null && motion.failure == "no-path") {
                if (collisions.recoverDryPit(actor, city, now)) continue
                val order = city.construction
                if (order != null && actor.plan.type == BuildingType.BUILDER_HUT && actor.plan.token.constructionId == order.id &&
                    route.idleAnchor == null && (route.authored == actor.plan.storage || route.authored == actor.plan.workplace) &&
                    actor.traversal == null && actor.workerId !in runtime.pendingHarm && route.bodyBlockedSince == null &&
                    route.nativeCollisionTicks == 0 && actor.collisionResident == null) {
                    val standing = workRuntime.constructionWorkplace(city, order.id)
                    val exit = standing?.let { motion.builderCanopyDescent(npc.location, it) }
                    if (exit != null) {
                        route.motion = exit
                        route.path = null
                        route.motionReady(runtime.navigationTick, now)
                        continue
                    }
                }
            }
            if ((motion.failure != null || route.completion != null || route.timedOut(now)) &&
                routes.recoverNavigation(actor, route.target, now, timedOnly = true)) continue
            if (motion.failure != null) {
                // The owner can retain an exhausted route until its next retry window.
                // Keep timed recovery above, but publish the same terminal failure only once.
                if (route.replanAttempts >= 2 && route.completion?.cancelReason == motion.failure) continue
                if (routes.replanNavigation(actor, route, requireNotNull(motion.failure), now)) continue
                routes.navigationDiagnostic(actor, requireNotNull(motion.failure), route.target, now, terminal = true)
                route.completion = CitizenNavigationCompletion(motion.failure)
                continue
            }
            if (motion.finished) {
                if (route.intermediate || motion.continuation) {
                    routes.cancelForContinuation(actor, city, route)
                    routes.startRoute(actor, npc.world, route.authored, now, route.idleAnchor, triedEntrances = route.triedEntrances)
                    continue
                }
                if (waitForArrivalBody(actor, route)) continue
                route.trip?.let { paths.complete(city, it) }
                route.completion = CitizenNavigationCompletion(null)
                continue
            }
            val before = npc.location
            val traversal = motion.nextTraversal
            if (traversal != null) {
                if (traversal == CitizenRouteAction.CRAWL && actor.traversal == null && citizenPacketBodyClear(npc.world, before.point(), false))
                    actor.crawlEntrance = CivPosition(before.blockX, before.blockY, before.blockZ)
                actor.traversal = traversal
                if (traversal == CitizenRouteAction.CRAWL) runtime.traversal.crawl(actor, true)
                actor.courierInboundPrefix = null
            }
            val working = actor.attacker == null && actor.collectionSeek == null && actor.collectionHome == null &&
                workRuntime.workingTravel(actor)
            val speed = if (traversal != null) 1.0 else if (actor.attacker != null) 1.1 else if (working)
                .8 * surfaceSpeed(citizenMotionSurface(before, motion)) else .55
            actor.collisionResident = null
            val walkingSpeed = motion.passingSpeed(pedestrians, actor.workerId, before, speed)
            val next = motion.move(before, walkingSpeed, { from, to -> collisions.routeMoveAllowed(actor, from, to) }) { destination ->
                citizenOpenRouteDoors(city, route.allowedBuildings, before, destination, doorBlocked,
                    { worldId, points -> points.forEach { navigation.changed(worldId, it) } }).also { opened ->
                    if (!opened) route.blockedWaypoint = destination.point()
                }
            }
            if (next != null) {
                val actual = applyMove(npc, motion, before, next)
                if (route.firstStepMillis == null && (actual.x != before.x || actual.y != before.y || actual.z != before.z))
                    route.firstStepMillis = (now - route.startedAt).coerceAtLeast(0)
                val forward = (motion.forwardProgress - route.observedProgress).coerceAtLeast(0.0)
                if (forward > .000001) {
                    watch?.waitUntil = 0L
                    actor.arrivalWait = null
                    if (!motion.bodyContactAllowed && route.bodyContactTick != runtime.navigationTick)
                        collisions.observeWalkAfterContact(actor, before.point(), actual)
                    route.bodyBlockedSince = null
                    route.bodyDetourStarted = false
                    route.bodyDetourFailed = false
                }
                route.observedProgress = motion.forwardProgress
                route.progressSinceObservation += forward
                route.progressSinceReplan += forward
                actor.yieldProgress = minOf(2.0, actor.yieldProgress + forward)
                if (route.progressSinceObservation >= .25) {
                    route.progressSinceObservation = 0.0
                    route.progressTick = runtime.navigationTick
                }
                if (route.progressSinceReplan >= 2.0) {
                    route.replanAttempts = 0
                    route.progressSinceReplan = 0.0
                }
                if (routes.mineRouteWork(actor, route) != null) actor.mineRouteEpisode.walked(forward, now)?.let {
                    routes.mineRouteRecovered(actor, it, "walked", now)
                }
                actor.navigationEpisode?.let {
                    actor.navigationEpisodeProgress += forward
                    if (actor.navigationEpisodeProgress >= .5) {
                        CivsDiagnostics.event("citizen_route_progress", "city" to actor.cityId, "worker" to actor.workerId,
                            "action" to "resumed", "reason" to actor.navigationEpisode, "phase" to actor.cycle.phase,
                            "target" to route.target.point().coordinates(), "actual" to next.point().coordinates(),
                            "tick" to Bukkit.getCurrentTick(), "navigation_tick" to runtime.navigationTick,
                            "forward_distance" to actor.navigationEpisodeProgress,
                            "episode_ticks" to runtime.navigationTick - actor.navigationEpisodeTick,
                            "suppressed" to actor.navigationSuppressed)
                        actor.navigationEpisode = null
                        actor.navigationEpisodeProgress = 0.0
                        actor.navigationSuppressed = 0
                    }
                }
                // Retained trips still need real ground observations even with no footstep listener.
                if (working && traversal == null && (footstep != null || route.trip != null)) {
                    fun grounded(at: Location) =
                        !Tag.CLIMBABLE.isTagged(npc.world.getBlockAt(at.blockX, at.blockY, at.blockZ).type) &&
                            citizenPacketSupported(npc.world, at.point())
                    val beforeGrounded = grounded(before)
                    val nextGrounded = grounded(next)
                    footstep?.let { listener ->
                        actor.footsteps.prime(before, beforeGrounded)
                        actor.footsteps.observe(next, nextGrounded)?.let { (from, to) ->
                            runCatching { listener(actor.cityId, actor.workerId, npc, from, to) }
                                .onFailure { runtime.logFailure(actor, "footstep", it) }
                        }
                    }
                    if (beforeGrounded) route.trip?.observe(before.point())
                    if (nextGrounded) route.trip?.observe(next.point())
                } else actor.footsteps.reset()
                actor.courierInboundPrefix?.let { prefix ->
                    route.trip?.let { prefix.observe(before.point(), next.point(), it) }
                }
            }
            if (traversal != null) {
                val hook = motion.grapple
                if (hook != null && hook.castTicks in 1 until CITIZEN_GRAPPLE_CAST_TICKS)
                    route.progressTick = runtime.navigationTick
                if (hook != null && hook.castTicks > 0)
                    runtime.traversal.grapple(actor, hook.low, hook.anchor, hook.castTicks.toDouble() / CITIZEN_GRAPPLE_CAST_TICKS,
                        hook.stroke, viewers)
                else if (traversal == CitizenRouteAction.GRAPPLE) runtime.traversal.clear(actor)
                if (motion.nextTraversal != traversal) leaveTraversal(actor)
                if (route.crawlExitOnly && actor.traversal == null) {
                    routes.cancelRoute(actor)
                    continue
                }
            }
            if (motion.failure != null) {
                if (!routes.replanNavigation(actor, route, requireNotNull(motion.failure), now)) {
                    routes.navigationDiagnostic(actor, requireNotNull(motion.failure), route.target, now, terminal = true)
                    route.completion = CitizenNavigationCompletion(motion.failure)
                }
            }
            else if (motion.finished) {
                if (route.intermediate || motion.continuation) {
                    routes.cancelForContinuation(actor, city, route)
                    routes.startRoute(actor, npc.world, route.authored, now, route.idleAnchor, triedEntrances = route.triedEntrances)
                    continue
                }
                if (waitForArrivalBody(actor, route)) continue
                route.trip?.let { paths.complete(city, it) }
                route.completion = CitizenNavigationCompletion(null)
            }
            else if (!motion.searching && runtime.navigationTick - route.progressTick >= 40) {
                val residentBlocked = runtime.entityCollisions && motion.waitingForCollision && actor.collisionResident != null
                // Dynamic-body work uses the same four admitted actors; do not reset a job or move its neighbour.
                if (runtime.entityCollisions && route.bodyBlockedSince != null) continue
                // Two optional walks must not wait forever for each other in a narrow passage.
                // Give up only this leisure leg; work routes keep their existing bounded detour/wait.
                if (runtime.entityCollisions && motion.waitingForCollision && route.idleAnchor != null && actor.social.visit == null) {
                    routes.cancelRoute(actor)
                    actor.wander.finish(now, false)
                    continue
                }
                val playerBlocked = runtime.entityCollisions && (motion.waitingForCollision || route.nativeCollisionTicks > 0)
                val reason = if (residentBlocked) "resident-blocked" else if (playerBlocked) "player-blocked"
                    else if (motion.turning) "turn-loop" else "no-progress"
                if (!routes.replanNavigation(actor, route, reason, now)) {
                    val terminal = !playerBlocked || residentBlocked
                    routes.navigationDiagnostic(actor, reason, route.target, now, terminal = terminal)
                    if (terminal) route.completion = CitizenNavigationCompletion(reason)
                }
            }
        }
        // A resident at the end of its path gets a handoff before a moving resident looks ahead.
        repeat(minOf(runtime.wanderHandoffs, wanderExtensions.size)) {
            runtime.wanderHandoffs--
            wanderExtensions[it]()
        }
        val exempt = ObjectOpenHashSet<UUID>(runtime.actors.size)
        for (actor in runtime.actors.values) {
            if (actor.npc.isSeated || actor.sleeping || actor.traversal != null && routes.transferPending(actor) ||
                actor.route?.motion?.navigating == true &&
                (actor.traversal == null || actor.route?.motion?.nextTraversal == actor.traversal)) exempt.add(actor.workerId)
        }
        threats.gravity(exempt)
    }

    /** Dropping a route doesn't create headroom or a foothold. Gravity owns an unhooked body until it lands. */
    private fun leaveTraversal(actor: CitizenActor): Boolean {
        val at = actor.npc.location.point()
        val world = actor.npc.world
        if (!citizenPacketSupported(world, at, allowClimbable = false)) return false
        if (!citizenPacketBodyClear(world, at, false)) {
            if (actor.traversal == CitizenRouteAction.GRAPPLE && citizenPacketBodyClear(world, at, false, height = CITIZEN_CRAWL_HEIGHT)) {
                actor.traversal = CitizenRouteAction.CRAWL
                runtime.traversal.crawl(actor, true)
            }
            return false
        }
        if (actor.traversal == CitizenRouteAction.CRAWL) {
            if (!collisions.canStandAfterCrawl(actor)) return false
            runtime.traversal.crawl(actor, false)
        }
        actor.traversal = null
        actor.crawlEntrance = null
        return true
    }

    /** A foot can still overlap the cap even though its centre ray misses. Back off the lip before resuming the fall. */
    private fun leaveUnsupportedLip(actor: CitizenActor) {
        val npc = actor.npc
        val at = npc.location
        val fx = at.x - at.blockX
        val fz = at.z - at.blockZ
        if (fx in .298.. .702 && fz in .298.. .702 || routes.navigationHeld(actor) ||
            citizenPacketSupported(npc.world, at.point(), allowClimbable = false)) return
        val city = runtime.cityById(actor.cityId) ?: return
        fun backOff(dx: Double, dz: Double): Boolean {
            val foot = CitizenPoint(at.x + dx * .298, at.y, at.z + dz * .298)
            if (!citizenPacketSupported(npc.world, foot, allowClimbable = false)) return false
            val to = at.clone().subtract(dx * CITIZEN_GRAPPLE_STRIDE, 0.0, dz * CITIZEN_GRAPPLE_STRIDE)
            if (to.blockX != at.blockX || to.blockZ != at.blockZ || !citizenControlStepClear(city, at.point(), to.point()) ||
                !citizenPacketSegmentClear(npc.world, at.point(), to.point(), false, at.point(), null) ||
                !collisions.residentMoveAllowed(actor, at, to)) return false
            npc.teleport(to)
            return true
        }
        if (fx > .702 && backOff(1.0, 0.0) || fx < .298 && backOff(-1.0, 0.0) || fz > .702 && backOff(0.0, 1.0)) return
        if (fz < .298) backOff(0.0, -1.0)
    }

    private fun canAdvance(actor: CitizenActor, route: CitizenRoute, viewers: List<CitizenViewer>): Boolean =
        audience.activeAt(actor, viewers) ||
            audience.canContinueWatchedWalk(actor, route, viewers)

    private fun advanceWander(actor: CitizenActor, city: Settlement, route: CitizenRoute, walk: CitizenWanderWalk,
                              now: Long, viewers: List<CitizenViewer>, pedestrians: CitizenPedestrians?, canContinue: Boolean,
                              parking: Boolean = false): Boolean {
        val npc = actor.npc
        val motion = route.motion
        if (actor.plan.token != walk.token || npc.world.uid != city.worldId || city.pendingDeletion != null ||
            npc.world.time in 12_000L..23_000L && actor.plan.type != BuildingType.GUARD_TOWER ||
            !routes.refreshWanderLayout(walk, city)) {
            routes.cancelRoute(actor)
            return false
        }
        actor.footsteps.reset()
        if (!route.planningReported) {
            route.planningReported = true
            route.motionReady(runtime.navigationTick, now)
        }
        // A denied step clears its collision flag only inside move(). Retry the same edge while landing
        // instead of waiting for a handoff we no longer admit. Bound a persistent obstruction.
        if (parking && runtime.navigationTick - route.progressTick >= 40L) {
            routes.finishWander(actor, city, walk, now, "timed-out")
            return false
        }
        // A slow server can exceed the batch deadline while a free walker is still advancing every frame.
        val failure = motion.failure ?: when {
            parking -> null
            runtime.entityCollisions && motion.waitingForCollision -> "body-blocked"
            !motion.finished && route.timedOut(now) && (!walk.continuous || route.progressTick < runtime.navigationTick - 1) -> "timed-out"
            else -> null
        }
        val waited = motion.finished || failure != null
        // A live sweep can reject the same locally valid edge every tick. Two new approaches
        // without a stride are enough. Release the handoff budget and use the normal rest delay.
        if (failure != null && !walk.canRetryStep) {
            routes.finishWander(actor, city, walk, now, failure)
            return false
        }
        if (!waited) {
            val before = npc.location
            actor.collisionResident = null
            // A queued step can be several blocks ahead. Report a gap only on reaching
            // its edge, never from a speculative route or a walk being parked off screen.
            val gap = walk.missingSurface
            if (!parking && gap != null && !walk.reportedSurface &&
                abs(before.blockX - gap.x) + abs(before.blockZ - gap.z) == 1 && citizenSupportY(before.y) == gap.y) {
                walk.reportedSurface = true
                routes.reportMissingSurface?.invoke(city, gap)
            }
            // Only a watched free stroll can ease off. Keep the ordinary stride on steps and while making way.
            val strolling = walk.continuous && !parking && !actor.wander.clearingPassage(runtime.navigationTick) &&
                motion.isLevelWalkAt(before.y)
            val speed = motion.passingSpeed(pedestrians, actor.workerId, before, if (strolling) walk.pace else .55)
            val next = motion.move(before, speed, { from, to -> collisions.routeMoveAllowed(actor, from, to) }) { true }
            val from = before.point()
            val actual = next?.let { applyMove(npc, motion, before, it) } ?: from
            val moved = actual.distanceSquared(from)
            if (moved > .000001) {
                walk.failedHandoffs = 0
                if (strolling && walk.legs > 0) walk.settlePace(actor.workerId)
                actor.arrivalWait = null
                if (route.bodyContactTick != runtime.navigationTick) collisions.observeWalkAfterContact(actor, from, actual)
                actor.yieldProgress = minOf(2.0, actor.yieldProgress + kotlin.math.sqrt(moved))
                route.progressTick = runtime.navigationTick
                walk.reachedAt?.let { walk.maxHandoffMillis = maxOf(walk.maxHandoffMillis, now - it) }
                walk.reachedAt = null
                if (motion.failure == null) walk.legs = maxOf(walk.legs, walk.legLimit - walk.remaining.size - motion.remainingNodes)
            }
            if (!motion.finished || motion.failure != null) return false
            if (actual.distanceSquared(route.target.point()) > .000001) {
                routes.finishWander(actor, city, walk, now, "movement-not-applied")
                return false
            }
            walk.legs = walk.legLimit - walk.remaining.size
            walk.reachedAt = now
            // Spend only the shared handoff admission here. The next leg moves on
            // the next tick, without an extra stationary tick or a second stride.
        }
        if (walk.legs >= walk.legLimit && (!walk.continuous || walk.endOfStroll)) {
            routes.finishWander(actor, city, walk, now, null)
            return false
        }
        if (!canContinue) {
            val stillTicks = runtime.navigationTick - route.progressTick
            if (walk.continuous && stillTicks == 8L) CivsDiagnostics.event("citizen_wander_handoff",
                "city" to city.id, "worker" to actor.workerId, "state" to "budget-deferred",
                "next" to if (failure == null && walk.remaining.isNotEmpty()) "prepared" else "search",
                "queued_steps" to walk.remaining.size, "remaining_nodes" to motion.remainingNodes, "failure" to failure,
                "collision_wait" to motion.waitingForCollision, "blocking_resident" to actor.collisionResident,
                "still_ticks" to stillTicks, "reached_ms" to walk.reachedAt?.let { now - it },
                "actual" to npc.location.point().coordinates())
            return false
        }
        citizenRotateAfterAdmission(runtime.actors, actor.workerId)
        if (failure != null) {
            walk.failedHandoffs++
            walk.remaining.clear()
        }
        if (!routes.nextWanderLeg(actor, city, walk, now)) {
            routes.finishWander(actor, city, walk, now, failure ?: "target-unavailable")
        } else if (waited) {
            // The new edge can touch different chunks from the completed route.
            val nextRoute = requireNotNull(actor.route)
            if (canAdvance(actor, nextRoute, viewers)) advanceWander(actor, city, nextRoute, walk, now, viewers, pedestrians, canContinue = false)
        }
        return true
    }

    /** Clear the first cell briskly, then settle once per outing, even across route handoffs. */
    private fun CitizenWanderWalk.settlePace(workerId: UUID) {
        if (cruisingPace == 0.0) {
            val id = workerId.hashCode()
            val usual = Math.floorMod(id * 7, 15)
            val outing = Math.floorMod(id + startedAt.hashCode(), 9)
            val ease = when {
                destination?.status == "walk-park" -> .04
                checkingStreet -> .025
                else -> 0.0
            }
            cruisingPace = .55 - (usual + outing) * .005 - ease
        }
        pace = maxOf(cruisingPace, pace - .012)
    }

    private fun applyMove(npc: PacketPlayerNpc, motion: CitizenPacketRoute, before: Location, next: Location): CitizenPoint {
        npc.teleport(next)
        val actual = npc.location.point()
        motion.observeAcceptedMove(before.point(), actual)
        npc.bodyYaw = next.yaw
        npc.headYaw = next.yaw
        npc.pitch = next.pitch
        return actual
    }

    /** The last waypoint inside another body retains its route until an ordinary clear-body exit. */
    private fun waitForArrivalBody(actor: CitizenActor, route: CitizenRoute): Boolean {
        if (actor.traversal != null) return true
        if (!runtime.entityCollisions) return false
        if (routes.arrivalBodyClear(actor)) return false
        route.completion = null
        route.nativeCollisionTicks = 40
        collisions.markArrivalContact(actor)
        return true
    }
}

/** At most four captured floor columns and one native match; a nearby stair never grants a multiplier. */
internal fun citizenMotionSurface(at: Location, motion: CitizenPacketRoute): Block {
    val world = requireNotNull(at.world)
    val y = citizenSupportY(at.y)
    val centre = world.getBlockAt(at.blockX, y, at.blockZ)
    if (!centre.type.isAir) return centre
    val (position, captured, _) = motion.stairProfileSupports(at.point()).maxByOrNull { it.third } ?: return centre
    if (!citizenChunkReady(world, position.x shr 4, position.z shr 4) ||
        citizenCollisionSnapshot(world, position.x, position.y, position.z) != captured) return centre
    return world.getBlockAt(position.x, position.y, position.z)
}
