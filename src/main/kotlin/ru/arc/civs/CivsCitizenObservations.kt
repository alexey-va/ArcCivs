package ru.arc.civs

import org.bukkit.Bukkit
import org.bukkit.Location
import ru.arc.paper.api.ArcSceneBounds
import ru.arc.paper.api.ArcSceneEntityInfo
import java.util.UUID
import kotlin.math.floor

/** One admitted actor's observations, with no native objects or mutable work state. */
internal data class CivResidentRead(
    val cityId: UUID,
    val worldId: UUID,
    val workerId: UUID,
    val actorId: UUID,
    val actual: CitizenPoint?,
    val phase: CitizenPhase,
    val status: String?,
    val assignmentId: UUID?,
    val intent: CitizenToken,
    val workType: BuildingType?,
    val workplace: CivPosition?,
    val workFocus: CivPosition?,
    val routeTarget: CivPosition?,
    val idleReason: String?,
    val sleeping: Boolean,
    val sheltering: Boolean,
    val carrying: Boolean?,
    val courierUnavailable: Boolean,
)

/** Owner-pulse observations for planning. A missing row has no native position and can still receive work. */
internal data class CivResidentReadFrame(
    val sequence: Long = 0,
    val observedAtMillis: Long? = null,
    val rows: Map<UUID, CivResidentRead> = emptyMap(),
) {
    fun courierPosition(cityId: UUID, workerId: UUID): CivPosition? =
        rows[workerId]?.takeIf { it.cityId == cityId }?.actual?.let(::citizenCourierPosition)

    fun courierUnavailable(cityId: UUID, workerId: UUID): Boolean =
        rows[workerId]?.takeIf { it.cityId == cityId }?.courierUnavailable == true
}

internal fun citizenCourierPosition(feet: CitizenPoint): CivPosition =
    CivPosition(floor(feet.x).toInt(), floor(feet.y + .125).toInt(), floor(feet.z).toInt())

internal fun citizenCourierUnavailable(actor: CitizenActor, valid: Boolean, injuryPending: Boolean): Boolean =
    !valid || actor.sleeping || actor.sheltering || actor.attacker != null || injuryPending ||
        actor.foodSource != null || actor.supplyPickup != null

/** Read-only resident status, scene observation and bounded diagnostics. */
internal class CivsCitizenObservations(
    private val runtime: CitizenRuntime,
    private val workOwner: () -> CivsCitizenWork,
    private val logisticsOwner: () -> CivsCitizenLogistics,
    private val audienceOwner: () -> CivsCitizenAudience,
    private val lifeOwner: () -> CivsCitizenLife,
    private val navigation: CivsResidentNavigation,
    private val admission: CivsCitizenAdmissions,
    private val maxActive: Int,
    private val viewerRange: Int,
    private val navigationClock: () -> Long,
    private val workStatusInputs: (Settlement, CivWorker) -> List<String>,
) {
    private val workRuntime get() = workOwner()
    private val logistics get() = logisticsOwner()
    private val audience get() = audienceOwner()
    private val life get() = lifeOwner()
    @Volatile private var latestReadFrame = CivResidentReadFrame()

    /** This runs on the resident pulse, independently of the per-tick movement owner. */
    fun publishReadFrame(workers: Map<UUID, Pair<Settlement, CivWorker>>, now: Long, supplyActivityChanged: (UUID) -> Unit) {
        checkCitizenMainThread()
        val previous = latestReadFrame
        val rows = buildMap(runtime.actors.size) {
            for (actor in runtime.actors.values) {
                val (city, worker) = workers[actor.workerId] ?: continue
                if (actor.cityId != city.id || actor.worldId != city.worldId) continue
                val valid = actor.npc.isValid && actor.npc.world.uid == city.worldId
                val plan = actor.plan
                val row = CivResidentRead(
                    cityId = city.id, worldId = city.worldId, workerId = worker.id, actorId = actor.instanceId,
                    actual = if (valid) (actor.idleNap?.ground ?: actor.npc.location).point() else null,
                    phase = actor.cycle.phase, status = runtime.statuses[worker.id],
                    assignmentId = worker.assignment, intent = plan.token, workType = plan.type,
                    workplace = plan.workplace, workFocus = plan.worldWork?.let(::citizenWorkFocus) ?: plan.workstation?.focus,
                    routeTarget = actor.route?.authored, idleReason = plan.idleReason,
                    sleeping = actor.sleeping, sheltering = actor.sheltering, carrying = plan.courier?.carrying,
                    courierUnavailable = citizenCourierUnavailable(actor, valid, worker.id in runtime.pendingHarm),
                )
                val prior = previous.rows[worker.id]
                if (prior == null || prior.courierUnavailable != row.courierUnavailable &&
                    worker.assignment?.let(city::building)?.type == BuildingType.WAREHOUSE) supplyActivityChanged(city.id)
                put(worker.id, prior?.takeIf { it == row } ?: row)
            }
        }
        latestReadFrame = CivResidentReadFrame(previous.sequence + 1, now,
            if (rows == previous.rows) previous.rows else java.util.Map.copyOf(rows))
    }

    fun readFrame(): CivResidentReadFrame = latestReadFrame

    fun clearReadFrame() { latestReadFrame = CivResidentReadFrame() }

    /** Stable locale keys; no Bukkit objects or user-controlled text enter the key. */
    fun status(workerId: UUID): String {
        checkCitizenMainThread()
        if (workerId in runtime.pendingHarm) return "workers.status.injury-pending"
        if (!runtime.closed.get()) {
            val city = runtime.cityProvider().firstOrNull { it.workers.any { worker -> worker.id == workerId } }
            val worker = city?.workers?.firstOrNull { it.id == workerId }
            if (city != null && worker != null) {
                observedStatus(city, worker)?.let { return it }
                citizenPlan(city, worker)?.idleReason?.takeUnless { it == "placing" }?.let { return "workers.status.$it" }
            }
        }
        return "workers.status.${if (runtime.closed.get()) "closed" else runtime.statuses[workerId] ?: "sleeping"}"
    }

    fun observedStatus(city: Settlement, worker: CivWorker): String? {
        checkCitizenMainThread()
        if (runtime.closed.get()) return null
        if (worker.id in runtime.pendingHarm) return "workers.status.injury-pending"
        val actor = runtime.actors[worker.id]?.takeIf { it.cityId == city.id && it.npc.isValid } ?: return null
        return "workers.status.${activityStatus(actor, city, worker)}"
    }

    fun statusInputs(workerId: UUID): List<String> {
        checkCitizenMainThread()
        if (status(workerId) != "workers.status.waiting-inputs") return emptyList()
        val city = runtime.cityProvider().firstOrNull { it.workers.any { worker -> worker.id == workerId } } ?: return emptyList()
        val worker = city.workers.first { it.id == workerId }
        return workStatusInputs(city, worker).distinct()
    }

    /** Observed actor state only: nameplates and scene information must never run the planner. */
    private fun activityStatus(actor: CitizenActor, city: Settlement, worker: CivWorker): String =
        citizenObservedTravelStatus(activityIntent(actor, city, worker), actor.route, actor.residentYield != null)

    private fun activityIntent(actor: CitizenActor, city: Settlement, worker: CivWorker): String {
        if (actor.workerId in runtime.pendingHarm) return "injury-pending"
        actor.combatStatus?.let { return it }
        if (actor.alarmSheltering) return "alarm-shelter"
        if (actor.sheltering) return when {
            actor.sleeping -> "sleeping"
            actor.shelter == null -> "sheltering"
            else -> "to-shelter"
        }
        if (logistics.collectedPending(actor)) return "loading-cargo"
        if (actor.tavernService != null) return "serving-guests"
        actor.mealVisit?.let { return if (it.seatedFrom != null && it.servedAt == null) "waiting"
            else if (it.arrivedAt == null) "moving-to-tavern" else "eating" }
        actor.foodSource?.let { source ->
            if (actor.supplyPickup != null) return "collecting-supplies"
            if (actor.supplyRetryAt > runtime.residentObservedAt) return "waiting-supplies"
            return citizenSupplyDestinationStatus(city.building(source)?.type)
        }
        if (actor.collectionHome != null) return "moving-to-storage"
        if (actor.collectionSeek != null) return "collecting-items"
        if (actor.supplyPickup != null) return "loading-cargo"
        actor.mineVisit?.let { visit ->
            return runtime.statuses[actor.workerId]?.takeIf { it in setOf("mine-descending", "mine-returning", "route-unreachable", "searching-work") }
                ?: if (visit.returning) "mine-returning" else if (visit.target == null) "searching-work" else "mine-descending"
        }
        if (actor.returningToWarehouse) return "moving-to-storage"
        if (actor.outputReturn != null) return when {
            actor.supplyPickup != null -> "loading-cargo"
            actor.supplyFailure == (actor.outputReturn to "storage-full") && actor.supplyRetryAt > runtime.residentObservedAt -> "storage-full"
            else -> "returning-output"
        }
        actor.social.visit?.let {
            return if (it.partnerId != null) {
                if (it.conversationAt == null) "meeting" else "talking"
            } else if (it.arrivedAt == null) "to-campfire" else "campfire"
        }
        if (actor.idleNap != null && actor.npc.isSeated) return "resting"
        if (workRuntime.navigationFailed(actor)) return "route-unreachable"
        actor.mentorVisit?.let { return if (it.arrivedAt == null) "to-lesson" else "learning" }
        val fullOutput = actor.outputFullPause?.let { it.buildingId == worker.assignment } == true
        val fullStore = actor.supplyFailure?.second == "storage-full" && actor.supplyRetryAt > runtime.residentObservedAt
        // A storage pause can outlive the plan that initiated the walk, even after a successful meal.
        actor.route?.wanderWalk?.let {
            return if (fullOutput || fullStore) it.activity else citizenOutingStatus(actor.plan, worker, it.activity)
        }
        if (actor.route == null && actor.cycle.phase == CitizenPhase.IDLE && actor.wander.lookingAround(runtime.residentObservedAt))
            return "looking-around"
        if (fullOutput && actor.cycle.phase !in setOf(CitizenPhase.PICKING_UP, CitizenPhase.DELIVERING)) return "storage-full"
        if (fullStore) return "storage-full"
        if (workRuntime.waitingForMineAccess(actor, city, worker, register = false)) return "mine-waiting"
        val plan = actor.plan
        if (runtime.statuses[actor.workerId] == "workstation-unavailable") return "workstation-unavailable"
        if (actor.cycle.phase == CitizenPhase.PAUSED) return actor.cycle.status()
        workRuntime.workActivityStatus(actor, plan)?.let { return it }
        plan.idleReason?.takeUnless { it == "placing" }?.let { return it }
        if (plan.token.assignmentId != worker.assignment || plan.token.completedCycles != worker.completedCycles) return "waiting"
        if (actor.patrolTarget?.let { it == actor.route?.idleAnchor } == true) return "patrolling"
        citizenWorkStatus(plan, actor.cycle.phase, life.servingTavernGuests(actor, city))?.let { return it }
        return runtime.statuses[actor.workerId]?.takeUnless { it == "mine-waiting" } ?: actor.cycle.status()
    }

    fun activeCount(): Int {
        checkCitizenMainThread()
        return runtime.actors.size
    }

    /** Observe owned state without planning, reloading chunks or changing a resident's phase. */
    internal fun debug(cityId: UUID?, workerId: UUID?): Map<String, Any?> {
        checkCitizenMainThread()
        val selected = runtime.actors.values.filter { (cityId == null || it.cityId == cityId) && (workerId == null || it.workerId == workerId) }
        val now = navigationClock()
        return linkedMapOf("closed" to runtime.closed.get(), "maximum_active" to maxActive, "viewer_range" to viewerRange,
            "navigation_tick" to runtime.navigationTick,
            "cadence_ms" to runtime.navigationCadenceMillis, "planner_global" to navigation.debug(cityId),
            "admission" to admission.debug(cityId, workerId),
            "total" to selected.size, "truncated" to (selected.size > 8), "entries" to selected.take(8).map { actor ->
                val valid = actor.npc.isValid
                val position = if (valid) actor.npc.location else null
                val route = actor.route
                val city = runtime.cityProvider().firstOrNull { it.id == actor.cityId }
                val meal = actor.mealVisit
                val guest = city?.workers?.firstOrNull { it.id == actor.workerId }
                val details = linkedMapOf("city" to actor.cityId, "worker" to actor.workerId, "valid" to valid,
                    "status" to runtime.statuses[actor.workerId],
                    "observed_status" to if (valid && city != null && guest != null) activityStatus(actor, city, guest) else null,
                    "phase" to actor.cycle.phase,
                    "pause_reason" to actor.cycle.reason, "failed_attempts" to actor.cycle.failedAttempts,
                    "mine_route_episode" to actor.mineRouteEpisode.snapshot(now)?.let { mapOf(
                        "building" to it.key.buildingId, "plan_version" to it.key.planVersion, "cycle" to it.key.cycle,
                        "mining_step" to it.key.miningStep, "failures" to it.failures, "elapsed_ms" to it.elapsedMillis,
                        "walked_distance" to it.walkedDistance, "suppressed" to it.suppressed) },
                    "injury_pending" to (actor.workerId in runtime.pendingHarm),
                    "terrain_obstructed_at" to actor.terrainObstructedAt,
                    "actual" to position?.point(), "body_yaw" to if (valid) actor.npc.bodyYaw else null,
                    "head_yaw" to if (valid) actor.npc.headYaw else null,
                    "plan" to mapOf("assignment" to actor.plan.token.assignmentId, "cycle" to actor.plan.token.completedCycles,
                        "craft_job" to actor.plan.token.craftJobId,
                        "type" to actor.plan.type, "idle_reason" to actor.plan.idleReason, "storage" to actor.plan.storage,
                        "workplace" to actor.plan.workplace, "focus" to (actor.plan.worldWork?.let(::citizenWorkFocus) ?: actor.plan.workstation?.focus),
                        "workstation" to actor.plan.workstation?.let { mapOf("standing" to it.standing, "focus" to it.focus, "material" to it.material) },
                        "standing" to actor.plan.worldWork?.standing, "mining_step" to actor.plan.worldWork?.miningStep),
                    "route" to route?.let {
                        val walk = it.wanderWalk
                        if (workerId == null && walk != null) return@let mapOf(
                            "mode" to "local", "state" to it.motion.preparationPhase, "target" to it.target.point(),
                            "started_at" to it.startedAt, "navigating" to it.motion.navigating,
                            "failure" to it.motion.failure, "legs" to walk.legs,
                            "stroll_place" to walk.destination?.building?.id, "pace" to walk.pace)
                        mapOf("from" to it.from, "target" to it.target.point(), "authored" to it.authored,
                        "stroll_place" to walk?.destination?.building?.id, "pace" to walk?.pace,
                        "awaiting_readiness" to it.awaitingReadiness,
                        "started_at" to it.startedAt, "first_step_ms" to it.firstStepMillis, "intermediate" to it.intermediate,
                        "state" to it.motion.preparationPhase, "searching" to it.motion.searching, "navigating" to it.motion.navigating,
                        "continuation" to it.motion.continuation,
                        "failure" to it.motion.failure, "completion" to it.completion?.cancelReason,
                        "path_progress" to it.motion.forwardProgress, "episode_progress" to actor.navigationEpisodeProgress,
                        "remaining_nodes" to it.motion.remainingNodes, "nodes" to it.motion.nodeCount,
                        "captured_blocks" to it.motion.capturedBlocks, "native_shape_reads" to it.motion.nativeShapeReads,
                        "corridor_hint" to it.motion.hasCourierCorridorHint, "road_routing" to it.motion.roadRouting,
                        "replans" to it.replanAttempts,
                        "collision_wait" to it.motion.waitingForCollision, "blocking_resident" to actor.collisionResident,
                        "yielding_to" to actor.residentYield?.passing, "destination" to it.motion.destination?.point(),
                        "preparation_ms" to it.timing.preparationElapsed(now), "travel_ms" to it.timing.elapsed(now),
                        "timeout_ms" to it.timeoutMillis, "storage_reason" to it.storageReason) },
                    "shelter" to mapOf("seeking" to actor.sheltering, "sleeping" to actor.sleeping,
                        "target" to actor.shelter, "feet" to actor.shelter?.let { actor.shelterFeet?.point() },
                        "last_reason" to actor.shelterLastReason.takeIf { actor.sheltering },
                        "search_cursor" to actor.shelterSearchIndex, "sleep_origin" to actor.sleepOrigin?.point()),
                    "courier" to mapOf("pickup_started_at" to actor.courierPickupStartedAt,
                        "source_observed" to actor.courierSourceObserved, "retarget_after" to actor.courierTargetAfter,
                        "returning_to_warehouse" to actor.returningToWarehouse, "shipment" to actor.plan.courier?.cargo?.id,
                        "source_worker" to actor.plan.courier?.cargo?.sourceWorkerId, "carrying" to actor.plan.courier?.carrying),
                    "combat" to mapOf("attacker" to actor.attacker?.uniqueId, "until" to actor.combatUntil,
                        "status" to actor.combatStatus, "target" to actor.combatDestination),
                    "food" to mapOf("source" to actor.foodSource, "container" to actor.foodPickupSource?.container,
                        "standing" to actor.foodPickupSource?.standing, "material" to actor.foodPickupSource?.material,
                        "hunger" to guest?.let(CivsResidents::hunger), "pickup_pending" to (actor.supplyPickup != null),
                        "retry_at" to actor.supplyRetryAt,
                        "supply_failure" to actor.supplyFailure?.let { mapOf("building" to it.first, "reason" to it.second) }),
                    "output_full" to actor.outputFullPause?.let { mapOf("building" to it.buildingId, "retry_at" to it.retryAt) },
                    "meal" to (mapOf("building" to actor.mealVisit?.plan?.buildingId, "source" to actor.mealVisit?.plan?.source,
                        "target" to actor.mealVisit?.target, "started_at" to actor.mealVisit?.startedAt,
                        "arrived_at" to actor.mealVisit?.arrivedAt, "observed_at" to actor.mealVisit?.observedAt,
                        "seat" to actor.mealVisit?.seat?.block, "seated_at" to actor.mealVisit?.seatedAt,
                        "furniture_id" to actor.mealVisit?.seat?.furnitureId, "table" to actor.mealVisit?.seat?.table,
                        "keeper" to actor.mealVisit?.keeperId, "served_at" to actor.mealVisit?.servedAt,
                        "ticket" to actor.mealVisit?.ticket,
                        "service_guest" to actor.tavernService?.guestId,
                        "service_ticket" to actor.tavernService?.ticket,
                        "service_loaded" to actor.tavernService?.loaded,
                        "service_target" to actor.tavernService?.target,
                        "service_retry_at" to meal?.serviceRetryAt,
                        "service_failure" to actor.tavernServiceFailure?.let { mapOf("reason" to it.reason,
                            "at" to it.at, "guest" to it.guest, "target" to it.target) },
                        "pending" to (life.residentLifePending(actor) && actor.mealOutcome?.first == "pending"), "retry_at" to actor.lifeRetryAt,
                        "last_outcome" to actor.mealOutcome?.first, "last_outcome_at" to actor.mealOutcome?.second) +
                        if (workerId == null) emptyMap() else mapOf(
                        "seat_failure" to meal?.seat?.let { life.mealSeatUnavailable(actor) },
                        "service_keepers_truncated" to (runtime.actors.values.count {
                            it.cityId == actor.cityId && it.plan.type == BuildingType.TAVERN } > 4),
                        "service_keepers" to if (meal?.foodSource == null || city == null || guest == null) emptyList<Any>()
                            else runtime.actors.values.filter { it.cityId == actor.cityId && it.plan.type == BuildingType.TAVERN }
                                .take(4).map { keeper -> mapOf("worker" to keeper.workerId,
                                    "unavailable" to life.tavernKeeperUnavailable(keeper, city, guest, meal.building,
                                        continuingService = keeper.tavernService?.guestId == guest.id),
                                    "life_failure" to life.lifeActorUnavailable(keeper),
                                    "service_guest" to keeper.tavernService?.guestId,
                                    "last_failure" to keeper.tavernServiceFailure?.let { mapOf("reason" to it.reason,
                                        "at" to it.at, "guest" to it.guest, "target" to it.target) },
                                    "positions" to life.tavernServingPoints(requireNotNull(meal.seat)).map { point ->
                                        mapOf("point" to point, "unavailable" to life.tavernServingPointUnavailable(keeper, meal, point))
                                    }) })),
                    "social" to mapOf("visit" to (actor.social.visit != null), "arrived_at" to actor.social.visit?.arrivedAt,
                        "partner" to actor.social.visit?.partnerId, "seat" to actor.social.visit?.seat,
                        "conversation_at" to actor.social.visit?.conversationAt))
                if (workerId == null) withoutNullFields(details) else details
            })
    }

    private fun <K> withoutNullFields(fields: Map<K, *>): Map<K, Any> = buildMap {
        for ((key, value) in fields) {
            if (value != null) put(key, if (value is Map<*, *>) withoutNullFields(value) else value)
        }
    }

    /** Sleeping and absent residents do not accrue hunger; awake idle residents still do. */
    internal fun awakeResidentIds(cityId: UUID): Set<UUID> {
        checkCitizenMainThread()
        val present = audience.viewers()
        return runtime.actors.values.filter { actor -> actor.cityId == cityId && actor.npc.isValid &&
            actor.workerId !in runtime.pendingHarm && !actor.sleeping && !actor.sheltering &&
            (actor.npc.world.time !in 12_000L..23_000L || actor.plan.type == BuildingType.GUARD_TOWER) &&
            citizenChunkReady(actor.npc.world, actor.npc.location.blockX shr 4, actor.npc.location.blockZ shr 4) &&
            audience.activeAt(cityId, actor.worldId, actor.npc.location.point(), present)
        }.mapTo(hashSetOf()) { it.workerId }
    }

    /** Observed work admission retained for diagnostics, independent of the hunger clock. */
    internal fun workingResidentIds(cityId: UUID): Set<UUID> {
        checkCitizenMainThread()
        return runtime.actors.values.filter { actor ->
            actor.cityId == cityId && actor.npc.isValid && actor.workerId !in runtime.pendingHarm && !actor.sheltering &&
                actor.plan.idleReason in listOf(null, "placing") &&
                actor.cycle.phase !in setOf(CitizenPhase.IDLE, CitizenPhase.PAUSED, CitizenPhase.CLOSED)
        }.mapTo(hashSetOf()) { it.workerId }
    }

    /** Reassignment may retire leisure, never an accepted work, transfer or injury episode. */
    internal fun canReassign(cityId: UUID, workerId: UUID, waitingOrder: UUID? = null): Boolean {
        checkCitizenMainThread()
        if (runtime.closed.get() || workerId in runtime.pendingHarm) return false
        val actor = runtime.actors[workerId] ?: return waitingOrder == null
        if (actor.sleeping || actor.sheltering || actor.alarmSheltering || actor.idleNap != null ||
            actor.attacker != null || actor.residentYield != null || actor.social.visit != null) return false
        val idleTavernkeeper = actor.plan.type == BuildingType.TAVERN && actor.cycle.phase == CitizenPhase.WORKING &&
            actor.npc.isValid && !actor.npc.isSeated && actor.route == null && actor.workDetour == null
        val waitingBuilder = waitingOrder != null && actor.plan.token.constructionId == waitingOrder &&
            actor.plan.type == BuildingType.BUILDER_HUT && actor.plan.idleReason == "waiting-materials" &&
            actor.workDetour == null && actor.tavernService == null && actor.outputReturn == null
        return actor.cityId == cityId && (actor.cycle.phase == CitizenPhase.IDLE || idleTavernkeeper ||
            waitingBuilder && actor.cycle.phase == CitizenPhase.PAUSED) &&
            !life.residentLifePending(actor) && actor.mealVisit == null && actor.mentorVisit == null &&
            actor.plan.worldWork == null && actor.plan.courier == null && actor.plan.autonomousWork == null &&
            (actor.plan.token.constructionId == null || waitingBuilder) && actor.plan.token.craftJobId == null &&
            actor.supplyPickup == null && actor.foodSource == null &&
            actor.courierPickupStartedAt == null && !actor.returningToWarehouse &&
            !logistics.collectedPending(actor) && actor.collectionSeek == null && actor.collectionHome == null &&
            actor.collectionCycle == null && actor.terrainObstructedAt == null
    }

    fun workplaceSnapshots(viewers: List<CitizenViewer>? = null): List<CivsWorkplaceSnapshot> {
        checkCitizenMainThread()
        if (viewers?.isEmpty() == true) return emptyList()
        return runtime.cityProvider().flatMap { city ->
            if (viewers != null && viewers.none { it.worldId == city.worldId }) return@flatMap emptyList()
            city.buildings.mapNotNull { building ->
                val control = building.control ?: return@mapNotNull null
                if (viewers != null && !citizenHasViewer(city.worldId, control.point(), viewers, CIVS_PUBLIC_DISPLAY_RANGE)) return@mapNotNull null
                CivsWorkplaceSnapshot(building.id, city.worldId, control, CivsRules.effectiveWorkType(city, building), building.rotation)
            }
        }
    }

    fun hologramSnapshots(viewers: List<CitizenViewer>? = null): List<CivsNpcHologramSnapshot> {
        checkCitizenMainThread()
        if (viewers?.isEmpty() == true) return emptyList()
        return runtime.actors.values.mapNotNull { actor ->
            if (viewers != null && viewers.none { it.worldId == actor.worldId }) return@mapNotNull null
            if (!actor.npc.isValid) return@mapNotNull null
            val at = actor.npc.location
            val sleep = sleepPresentation(actor)
            if (viewers != null && !civsResidentDisplayVisible(actor.worldId, at.point(), actor.npc.height, sleep,
                    viewerRange.toDouble(), viewers)) return@mapNotNull null
            val city = runtime.cityById(actor.cityId) ?: return@mapNotNull null
            val resident = city.workers.firstOrNull { it.id == actor.workerId } ?: return@mapNotNull null
            hologramSnapshot(actor, city, resident, at, sleep)
        }
    }

    /** Explicit public opt-in: bounded live carriers, requested IDs only; no planning or world reads. */
    fun sceneEntityInformation(text: CivsText, bounds: ArcSceneBounds, entityIds: Set<String>, limit: Int): List<ArcSceneEntityInfo> {
        checkCitizenMainThread()
        require(limit in 1..64 && entityIds.size <= 64)
        if (runtime.closed.get() || entityIds.isEmpty()) return emptyList()
        val result = ArrayList<ArcSceneEntityInfo>(minOf(limit, runtime.actors.size))
        for (actor in runtime.actors.values) {
            val npc = actor.npc
            if (!npc.isValid || !npc.isVisibleByDefault || "packet-npc:${npc.uniqueId}" !in entityIds) continue
            val city = runtime.cityById(actor.cityId) ?: continue
            if (city.pendingDeletion != null || city.worldId != bounds.worldId) continue
            val resident = city.workers.firstOrNull { it.id == actor.workerId } ?: continue
            val at = npc.location
            if (!bounds.contains(npc.world.uid, at.x, at.y, at.z)) continue
            civsSceneEntityInfo(text, bounds, entityIds, hologramSnapshot(actor, city, resident, at), city)?.let(result::add)
            if (result.size == limit) break
        }
        return result
    }

    private fun sleepPresentation(actor: CitizenActor): CivSleepPresentation? {
        val entity = actor.npc
        if (!actor.sleeping || entity.pose != ru.arc.paper.npc.PacketNpcPose.SLEEPING) return null
        val ground = actor.sleepOrigin ?: return null
        val body = actor.sleepPose?.bounds ?: return null
        return CivSleepPresentation(ground.x, ground.y, ground.z, entity.bodyYaw, entity.scale,
            (body.minX + body.maxX) / 2, body.maxY, (body.minZ + body.maxZ) / 2)
    }

    private fun hologramSnapshot(actor: CitizenActor, city: Settlement, resident: CivWorker, at: Location,
                                sleep: CivSleepPresentation? = sleepPresentation(actor)): CivsNpcHologramSnapshot {
        val entity = actor.npc
        val type = if (resident.cargo != null) BuildingType.WAREHOUSE else
            resident.assignment?.let(city::building)?.let { CivsRules.effectiveWorkType(city, it) }
        val intent = activityIntent(actor, city, resident)
        val status = citizenObservedTravelStatus(intent, actor.route, actor.residentYield != null)
        val tick = Bukkit.getCurrentTick()
        return CivsNpcHologramSnapshot(resident.id, at.world!!.uid, at.x, at.y, at.z, resident.name,
            "workers.status.$status", CivsResidents.health(resident), CivsResidents.maxHealth(resident),
            actor = entity, profession = if (CivsResidents.isChild(resident)) "child" else type?.let(CivsRules::profession) ?: "unassigned",
            courierCart = citizenCourierCart(actor.plan, actor.cycle.phase, actor.sheltering),
            cargo = resident.cargo?.let { mapOf(it.material to it.amount.toInt()) }.orEmpty(),
            yaw = entity.bodyYaw, nativeHeight = entity.height, hunger = CivsResidents.hunger(resident),
            child = CivsResidents.isChild(resident),
            sleep = sleep,
            statusInputs = if (status == "waiting-inputs") workStatusInputs(city, resident).distinct() else emptyList(),
            speech = when {
                status == "talking" -> actor.social.visit?.conversation?.bubble(resident.id, tick)
                actor.sleeping || actor.sheltering -> null
                else -> actor.transferRemark?.visible(tick) ?: actor.idleRemark?.visible(tick)?.takeIf {
                    (intent == "wandering" || intent == "mine-between-orders" || intent == actor.route?.wanderWalk?.activity ||
                        intent == actor.plan.idleReason) && citizenIdleForRemark(actor, resident)
                }
            })
    }
}

internal fun citizenSupplyDestinationStatus(type: BuildingType?): String = when (type) {
    BuildingType.TAVERN -> "moving-to-tavern"
    BuildingType.TOWN_HALL -> "moving-to-town-hall"
    else -> "moving-to-storage"
}

internal fun citizenOutingStatus(plan: CitizenPlan, worker: CivWorker, activity: String): String =
    if (activity != "checking-street" && plan.type == BuildingType.QUARRY && plan.idleReason == "waiting-orders" &&
        worker.assignment != null && plan.token.assignmentId == worker.assignment && plan.token.completedCycles == worker.completedCycles)
        "mine-between-orders" else activity

/** A checked section can be walked while the worker is still finding the rest of the route. */
internal fun citizenObservedTravelStatus(activity: String, route: CitizenRoute?, yielding: Boolean = false): String {
    if (activity !in CITIZEN_TRAVEL_STATUSES) return activity
    if (yielding) return "route-blocked"
    if (route == null) return "route-preparing"
    val motion = route.motion
    return when {
        motion.waitingForCollision || route.nativeCollisionTicks > 0 || route.bodyBlockedSince != null -> "route-blocked"
        motion.searching && motion.remainingNodes == 0 -> "route-searching"
        route.awaitingRouteRetry() -> "route-preparing"
        motion.failure != null || route.completion?.cancelReason != null -> "route-unreachable"
        route.awaitingReadiness || route.preparationRetryAt != null -> "route-preparing"
        route.completion != null || motion.finished ->
            if (route.intermediate || motion.continuation) "route-preparing" else "route-stopped"
        motion.turning -> "route-preparing"
        motion.navigating -> activity
        else -> "route-stopped"
    }
}

private val CITIZEN_TRAVEL_STATUSES = setOf(
    "to-work", "moving-to-work", "moving-to-storage", "moving-to-tavern", "moving-to-town-hall",
    "returning-output", "moving-to-pickup", "carrying-cargo", "to-store", "mine-descending", "mine-returning",
    "collecting-items", "wandering", "meeting", "to-campfire", "to-meal", "to-shelter", "to-lesson", "patrolling",
    "walk-park", "walk-board", "walk-bakery", "walk-tavern", "walk-library", "walk-university", "walk-neighbourhood",
    "checking-street", "walk-street", "mine-between-orders",
)
