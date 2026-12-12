package ru.arc.civs

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import ru.arc.paper.npc.PacketNpcPose
import java.util.UUID
import kotlin.math.abs
import kotlin.random.Random

internal enum class CitizenTransferReaction(path: String, commonLines: Int) {
    FULL_BARREL("full-barrel", 7), FULL_BAG("full-bag", 3), UNDELIVERED("undelivered", 3);

    private val prefix = "workers.transfer.$path."
    private val lines = List(commonLines) { "${prefix}line-$it" }

    fun draw(previous: String?, random: Random = Random.Default): String {
        val outburst = "${prefix}outburst"
        if (this == FULL_BARREL && previous != outburst && random.nextInt(24) == 0) return outburst
        return lines.filterNot { it == previous }.random(random)
    }
}

internal data class CitizenRemark(val key: String, val tick: Int) {
    fun visible(now: Int): String? = key.takeIf { now - tick in 0 until CITIZEN_BUBBLE_TICKS }
}

private const val CHILD_PARK_REMARK = "workers.street-park-child"

internal fun citizenIdleForRemark(actor: CitizenActor, worker: CivWorker): Boolean =
    actor.cycle.phase == CitizenPhase.IDLE && (actor.plan.idleReason in IDLE_REMARK_REASONS ||
        actor.plan.idleReason == "playing" && actor.idleRemark?.key == CHILD_PARK_REMARK) &&
        CivsResidents.hunger(worker) > 14 && worker.cargo == null && worker.pendingStock == null

private val IDLE_REMARK_REASONS = setOf("unassigned", "no-construction", "no-research", "waiting-orders",
    "waiting-reassignment", "waiting-growth", "storage-surplus")

/** Campfire, conversation and idle-walk admission and interruption. */
internal class CivsCitizenLeisure(
    private val runtime: CitizenRuntime,
    private val collisionsOwner: () -> CivsCitizenCollisions,
    private val routesOwner: () -> CivsCitizenRoutes,
    private val logisticsOwner: () -> CivsCitizenLogistics,
    private val lifeOwner: () -> CivsCitizenLife,
    private val threats: CivsResidentThreats,
    private val campfires: CivsCampfires,
    private val voices: CivsCitizenVoices,
) {
    private val collisions get() = collisionsOwner()
    private val routes get() = routesOwner()
    private val logistics get() = logisticsOwner()
    private val life get() = lifeOwner()
    val news = CivsVillageNews { Bukkit.getCurrentTick() }
    val nap = CivsCitizenNap(runtime, collisionsOwner)
    private val idleSpeakers = mutableSetOf<CitizenActor>()
    var viewers: List<CitizenViewer> = emptyList()
        set(value) {
            field = value
            if (idleSpeakers.isEmpty()) return
            val tick = Bukkit.getCurrentTick()
            idleSpeakers.removeIf { actor ->
                if (actor.idleRemark?.visible(tick) == null) return@removeIf true
                if (observed(actor)) return@removeIf false
                actor.idleRemark = null
                true
            }
        }
    var conversations: CitizenConversationDeck? = null
    private var nextStreetCheck: Int? = null

    private fun observed(actor: CitizenActor): Boolean = viewers.isNotEmpty() && actor.npc.isValid &&
        citizenHasViewer(actor.worldId, actor.npc.location.point(), viewers, CITIZEN_CONVERSATION_RANGE)

    fun reactToTransfer(actor: CitizenActor, control: CivPosition, reaction: CitizenTransferReaction) {
        if (actor.sleeping || actor.sheltering || actor.workerId in runtime.pendingHarm || !observed(actor) ||
            actor.npc.world.uid != actor.worldId ||
            !citizenAtStorage(actor.npc.world, actor.npc.location.point(), control)) return
        val tick = Bukkit.getCurrentTick()
        val previous = actor.transferRemark
        if (previous?.visible(tick) != null) return
        actor.transferRemark = CitizenRemark(reaction.draw(previous?.key), tick)
    }

    fun remarkWhileIdle(actor: CitizenActor, worker: CivWorker) {
        if (viewers.isEmpty() || !citizenIdleForRemark(actor, worker)) return
        val tick = Bukkit.getCurrentTick()
        val due = actor.nextIdleRemarkTick
        if (due == null) {
            actor.nextIdleRemarkTick = tick + Random.nextInt(200, 901)
            return
        }
        if (tick - due < 0) return
        actor.nextIdleRemarkTick = tick + Random.nextInt(1_200, 2_101)
        // A returning audience or newly idle group does not replay missed remarks together.
        if (tick - due > 40 || actor.transferRemark?.visible(tick) != null || !observed(actor)) return
        val previous = actor.idleRemark?.key
        actor.idleRemark = CitizenRemark(residentIdleRemark(worker.id, previous), tick)
        idleSpeakers += actor
    }

    fun releaseUnseen(remaining: List<CitizenViewer>) {
        viewers = remaining
        for (actor in runtime.actors.values) {
            if (actor.streetScene != null && !citizenHasViewer(actor.worldId, actor.npc.location.point(), remaining, 6))
                actor.releaseStreetScene()
            if (actor.social.visit != null && !observed(actor)) stopCamp(actor, "audience-left")
        }
    }

    /** One spectator from the current audience. A passing wave leaves the entire walk to its movement owner. */
    fun streetScene(actor: CitizenActor, worker: CivWorker, world: World, previous: CitizenStreetScene?): Boolean {
        if (viewers.isEmpty() || actor.traversal != null || actor.pendingChunkTarget != null ||
            actor.social.visit != null || actor.mealVisit != null || actor.mentorVisit != null) return false
        val tick = Bukkit.getCurrentTick()
        if (previous == null) {
            if (nextStreetCheck?.let { tick - it < 0 } == true || actor.nextStreetTick?.let { tick - it < 0 } == true ||
                actor.idleRemark?.visible(tick) != null || actor.transferRemark?.visible(tick) != null ||
                actor.nextIdleRemarkTick?.let { tick - it >= 0 } == true) return false
            actor.nextStreetTick = tick + 40 + Math.floorMod(actor.workerId.hashCode(), 41)
        } else if (previous.finished(tick) || actor.route != null) return false
        val child = CivsResidents.isChild(worker)
        if (child && CivsResidents.hunger(worker) <= 14 || !child && !citizenIdleForRemark(actor, worker) ||
            actor.npc.isSeated || actor.npc.pose != PacketNpcPose.STANDING) return false
        val route = actor.route
        if (route != null && (route.wanderWalk == null || citizenObservedTravelStatus("wandering", route) != "wandering")) return false
        val at = actor.npc.location
        val feet = at.point()
        val visitor = viewers.firstOrNull { it.worldId == actor.worldId && abs(it.point.y - feet.y) <= 1.5 &&
            it.point.distanceSquared(feet) in 2.25..36.0 &&
            (previous == null || it.point.distanceSquared(previous.viewer) <= 9.0) }?.point ?: return false
        val eye = at.add(0.0, actor.npc.eyeHeight, 0.0)
        val focus = Location(world, visitor.x, visitor.y + 1.62, visitor.z)
        val (yaw, pitch) = citizenLookDirection(eye, focus)
        if (route != null && abs(citizenAngleChange(actor.npc.bodyYaw, yaw)) > 55f) return false
        if (!citizenBlockTraceReady(world, eye, CivPosition(focus.blockX, focus.blockY, focus.blockZ))) return false
        if (previous == null || previous.enteringBeat(tick)) {
            // Share a four-tick backoff on a blocked sightline.
            if (previous == null) nextStreetCheck = tick + 4
            if (!threats.visible(eye, focus)) return false
        }
        fun shelteredRain() = !child && world.hasStorm() && world.getHighestBlockYAt(eye.blockX, eye.blockZ) > eye.blockY &&
            world.getHighestBlockYAt(focus.blockX, focus.blockZ) < focus.blockY
        if (previous?.action == CitizenStreetAction.RAIN && !shelteredRain()) return false
        val scene = previous ?: run {
            actor.nextStreetTick = tick + 900 + Math.floorMod(actor.workerId.hashCode(), 601)
            nextStreetCheck = tick + 80
            if (route != null) {
                actor.npc.swingOffHand()
                if (route.wanderWalk?.territory?.nearPark(feet) == true) {
                    actor.idleRemark = CitizenRemark(if (child) CHILD_PARK_REMARK else "workers.street-park", tick)
                    if (!child) actor.nextIdleRemarkTick = tick + Random.nextInt(1_200, 2_101)
                    idleSpeakers += actor
                }
                return false
            }
            val action = citizenStreetAction(child, shelteredRain(), world.time) ?: return false
            CivsDiagnostics.event("citizen_street_scene", "city" to actor.cityId, "worker" to actor.workerId, "action" to action)
            CitizenStreetScene(action, tick, visitor)
        }
        scene.perform(actor, tick, yaw, pitch)
        if (scene.action == CitizenStreetAction.RAIN && tick - scene.startedAt >= 20) {
            actor.idleRemark = CitizenRemark("workers.street-rain", scene.startedAt + 20)
            idleSpeakers += actor
        }
        return true
    }

    fun speak(actor: CitizenActor, event: CitizenVoiceEvent) {
        if (actor.sheltering || actor.sleeping || actor.workerId in runtime.pendingHarm ||
            actor.route?.motion?.navigating == true || !observed(actor)) return
        val player = actor.npc
        val resident = runtime.cityProvider().firstOrNull { it.id == actor.cityId }?.workers?.firstOrNull { it.id == actor.workerId }
        runCatching { voices.say(actor.cityId, actor.workerId, player, event, Bukkit.getCurrentTick(), runtime.plugin.server.onlinePlayers,
            resident?.let(CivsResidents::sex)) }
            .onFailure { runtime.logFailure(actor, "voice", it) }
    }

    fun stopCamp(actor: CitizenActor, reason: String = "interrupted") {
        actor.releaseStreetScene()
        if (actor.idleNap != null) nap.stop(actor)
        val visit = actor.social.visit ?: return
        actor.social.finish(Bukkit.getCurrentTick())
        if (idleSpeakers.remove(actor)) actor.idleRemark = null
        actor.nextIdleRemarkTick = null
        CivsDiagnostics.event(if (visit.partnerId == null) "citizen_campfire" else "citizen_meeting",
            "city" to actor.cityId, "worker" to actor.workerId,
            "action" to "end", "reason" to reason, "fire" to visit.fire?.position, "partner" to visit.partnerId, "seat" to visit.seat,
            "actual" to actor.npc.takeIf { it.isValid }?.location?.point()?.coordinates())
        routes.cancelRoute(actor)
        if (visit.partnerId != null) {
            actor.wander.finish(runtime.residentObservedAt, true)
            runtime.actors[visit.partnerId]?.takeIf { it.social.visit?.partnerId == actor.workerId }
                ?.let { stopCamp(it, "partner-$reason") }
        }
    }

    fun gather(actor: CitizenActor, city: Settlement, worker: CivWorker, world: World, now: Long): Boolean {
        val routine = actor.social
        var visit = routine.visit
        if (visit == null && (viewers.isEmpty() || runtime.campBudget == 0)) return false
        val tick = Bukkit.getCurrentTick()
        if (visit == null) {
            val evening = actor.plan.idleReason == null
            if (actor.route?.let { it.wanderWalk == null } == true ||
                !routine.available(tick, world.fullTime / 24_000, evening) || !observed(actor)) return false
            runtime.campBudget--
            citizenRotateAfterAdmission(runtime.actors, actor.workerId)
            if (startMeeting(actor, city, worker, world, now, tick))
                return continueMeeting(actor, city, worker, world, tick)
            val origin = citizenIdleBuilding(city, worker) ?: return false
            val anchor = citizenIdleAnchor(city, origin)
            val allowed = city.buildings.filter { it.id == origin.id || it.type == BuildingType.TOWN_HALL }.mapTo(hashSetOf()) { it.id }
            val place = campfires.nearby(world, city, anchor, tick).asSequence().take(4).filter { fire ->
                citizenRouteCellAllowed(city, allowed, fire.position.x, fire.position.z) &&
                    citizenCampfireLit(world, fire.position) &&
                    runtime.actors.values.count { it.social.visit?.fire == fire } < 6
            }.mapNotNull { fire -> citizenCampSeats(fire.position, actor.workerId).firstOrNull { point ->
                citizenRouteCellAllowed(city, allowed, point.x, point.z) && citizenControlClear(city, point) &&
                    runtime.actors.values.none { other -> other !== actor && other.worldId == city.worldId &&
                        (other.social.visit?.seat?.let { it.x == point.x && it.z == point.z } == true ||
                            other.npc.isValid && other.npc.location.point().distanceSquared(point.point()) < 1.4 * 1.4) } &&
                    citizenIdleTerrain(world, point, city.buildings) && citizenStandable(world, point) &&
                    citizenCampfireVisible(world, point, fire.position)
            }?.let { fire to it } }.firstOrNull()
            if (place == null) {
                routine.discoveryMiss(tick)
                return false
            }
            val (fire, seat) = place
            if (actor.route?.wanderWalk != null) routes.cancelRoute(actor)
            routine.start(fire, seat, tick, world.fullTime / 24_000, evening)
            visit = requireNotNull(routine.visit)
            CivsDiagnostics.event("citizen_campfire", "city" to actor.cityId, "worker" to actor.workerId,
                "action" to "start", "fire" to fire.position, "seat" to seat, "evening" to evening)
            if (!routes.startRoute(actor, world, seat, now, idleAnchor = fire.position)) {
                stopCamp(actor, "route-unavailable")
                return false
            }
        } else if (!observed(actor)) {
            stopCamp(actor, "audience-left")
            return false
        }
        val activeVisit = requireNotNull(visit)
        if (activeVisit.partnerId != null) return continueMeeting(actor, city, worker, world, tick)
        val fire = requireNotNull(activeVisit.fire)
        if (routine.expired(tick) || !citizenCampfireLit(world, fire.position) ||
            !citizenIdleTerrain(world, activeVisit.seat, city.buildings)) {
            stopCamp(actor, if (routine.expired(tick)) {
                if (activeVisit.arrivedAt == null) "travel-timeout" else "rest-finished"
            } else "fire-or-seat-unavailable")
            return false
        }
        if (!citizenCampfireVisible(world, activeVisit.seat, fire.position)) {
            stopCamp(actor, "fire-occluded")
            return false
        }
        if (citizenArrived(actor.npc.location, activeVisit.seat.location(world))) {
            if (!citizenCampfireVisible(world, actor.npc.location.clone().add(0.0, actor.npc.eyeHeight, 0.0), fire.position)) {
                stopCamp(actor, "fire-occluded-at-arrival")
                return false
            }
            if (activeVisit.arrivedAt == null) {
                routes.cancelRoute(actor)
                activeVisit.arrivedAt = tick
                CivsDiagnostics.event("citizen_campfire", "city" to actor.cityId, "worker" to actor.workerId,
                    "action" to "arrived", "fire" to fire.position, "seat" to activeVisit.seat)
            }
            val company = runtime.actors.values.firstOrNull { other -> other !== actor &&
                other.social.visit?.let { it.fire == activeVisit.fire && it.arrivedAt != null } == true &&
                other.npc.isValid }
            if (!activeVisit.greeted && company != null) {
                activeVisit.greeted = true
                speak(actor, CitizenVoiceEvent.GREET)
            } else speak(actor, CitizenVoiceEvent.IDLE)
            val player = actor.npc
            val focus = company?.npc?.location?.add(0.0, 1.4, 0.0)
                ?: Location(world, fire.position.x + .5, fire.position.y + .4, fire.position.z + .5)
            citizenLookDirection(player.location.clone().add(0.0, player.eyeHeight, 0.0), focus).let { (yaw, pitch) -> routes.look(player, yaw, pitch) }
            life.creditRest(actor, city, worker, tick)
            runtime.statuses[actor.workerId] = "campfire"
            return true
        }
        val route = actor.route
        if (activeVisit.arrivedAt != null || route == null || route.completion != null ||
            !route.chunks.ready(world) || route.timedOut(now)) {
            stopCamp(actor, if (activeVisit.arrivedAt != null) "left-seat" else "route-ended")
            return false
        }
        runtime.statuses[actor.workerId] = "to-campfire"
        return true
    }

    /** Reuse the social admission budget and lifecycle for a short pair encounter without a fireplace. */
    private fun startMeeting(actor: CitizenActor, city: Settlement, worker: CivWorker, world: World, now: Long, tick: Int): Boolean {
        if (conversations == null || !actor.social.meetingAvailable(tick) || !freeToTalk(actor, worker)) return false
        val from = actor.npc.location
        var partner: CitizenActor? = null
        var otherWorker: CivWorker? = null
        var nearest = 6.0 * 6.0
        for (resident in city.workers) {
            val other = runtime.actors[resident.id] ?: continue
            if (other === actor || other.cityId != city.id || other.worldId != city.worldId || !other.npc.isValid ||
                other.npc.world != world || other.route?.let { it.wanderWalk == null } == true) continue
            val distance = other.npc.location.distanceSquared(from)
            if (distance > nearest || !other.social.meetingAvailable(tick) || !freeToTalk(other, resident) || !observed(other)) continue
            nearest = distance
            partner = other
            otherWorker = resident
        }
        if (partner == null || otherWorker == null) return false
        val home = citizenIdleBuilding(city, worker) ?: return false
        val otherHome = citizenIdleBuilding(city, otherWorker) ?: return false
        val otherFrom = partner.npc.location
        fun meet(first: CivPosition, second: CivPosition, approach: Boolean): Boolean {
            routes.cancelRoute(actor)
            routes.cancelRoute(partner)
            actor.social.startMeeting(partner.workerId, first, tick)
            partner.social.startMeeting(actor.workerId, second, tick)
            if (approach && (!routes.startRoute(actor, world, first, now, idleAnchor = home.entrance) ||
                !routes.startRoute(partner, world, second, now, idleAnchor = otherHome.entrance))) {
                stopCamp(actor, "route-unavailable")
                return false
            }
            CivsDiagnostics.event("citizen_meeting", "city" to city.id, "worker" to actor.workerId,
                "partner" to partner.workerId, "action" to "start", "seat" to first, "partner_seat" to second)
            return true
        }
        val here = CivPosition(from.blockX, from.blockY, from.blockZ)
        val there = CivPosition(otherFrom.blockX, otherFrom.blockY, otherFrom.blockZ)
        if (nearest in 1.3 * 1.3..3.5 * 3.5 && abs(from.y - otherFrom.y) <= 1.0 &&
            citizenArrived(from, here.location(world)) && citizenArrived(otherFrom, there.location(world)) &&
            threats.visible(from.clone().add(0.0, actor.npc.eyeHeight, 0.0), otherFrom.clone().add(0.0, partner.npc.eyeHeight, 0.0)))
            return meet(here, there, approach = false)
        val middle = CivPosition(kotlin.math.floor((from.x + otherFrom.x) / 2).toInt(),
            from.blockY, kotlin.math.floor((from.z + otherFrom.z) / 2).toInt())
        val halls = city.buildings.filter { it.type == BuildingType.TOWN_HALL }.map { it.id }
        val firstAccess = (halls + home.id).toSet()
        val secondAccess = (halls + otherHome.id).toSet()
        fun safe(other: CitizenActor, origin: CivBuilding, allowed: Set<UUID>, seat: CivPosition): Boolean =
            citizenWithinIdleArea(origin.entrance, seat.point()) &&
                citizenRouteCellAllowed(city, allowed, seat.x, seat.z) &&
                citizenControlClear(city, seat) && collisions.idleDestinationFree(other, seat.location(world)) &&
                citizenStandable(world, seat) && citizenIdleTerrain(world, seat, city.buildings)
        // Six pairs / twelve standing checks at most; no block-volume or population scan beyond 48 owned runtime.actors.
        for ((dx, dz) in listOf(1 to 0, 0 to 1)) for (dy in listOf(0, 1, -1)) {
            var first = CivPosition(middle.x - dx, middle.y + dy, middle.z - dz)
            var second = CivPosition(middle.x + dx, middle.y + dy, middle.z + dz)
            if (from.point().distanceSquared(first.point()) + otherFrom.point().distanceSquared(second.point()) >
                from.point().distanceSquared(second.point()) + otherFrom.point().distanceSquared(first.point())) {
                val swap = first; first = second; second = swap
            }
            if (!safe(actor, home, firstAccess, first) || !safe(partner, otherHome, secondAccess, second) ||
                !threats.visible(first.location(world).add(0.0, actor.npc.eyeHeight, 0.0),
                    second.location(world).add(0.0, partner.npc.eyeHeight, 0.0))) continue
            return meet(first, second, approach = true)
        }
        return false
    }

    private fun freeToTalk(actor: CitizenActor, worker: CivWorker): Boolean =
        actor.cycle.phase == CitizenPhase.IDLE && actor.plan.idleReason in MEETING_IDLE_REASONS &&
            !CivsResidents.isChild(worker) && CivsResidents.hunger(worker) > 14 && worker.cargo == null && worker.pendingStock == null &&
            !actor.sleeping && !actor.sheltering && actor.idleNap == null && actor.attacker == null &&
            actor.workerId !in runtime.pendingHarm && actor.terrainObstructedAt == null && actor.residentYield == null &&
            actor.foodSource == null && actor.mealVisit == null && actor.tavernService == null && actor.supplyPickup == null &&
            !logistics.collectedPending(actor) && actor.collectionSeek == null && actor.collectionHome == null &&
            !actor.returningToWarehouse && actor.outputReturn == null && actor.plan.courier == null

    private fun continueMeeting(actor: CitizenActor, city: Settlement, worker: CivWorker, world: World, tick: Int): Boolean {
        val visit = actor.social.visit ?: return false
        val partner = runtime.actors[visit.partnerId]?.takeIf { it.cityId == city.id && it.npc.isValid &&
            it.social.visit?.partnerId == actor.workerId }
        if (partner == null || !observed(partner) || actor.social.expired(tick) || !freeToTalk(actor, worker) ||
            !citizenStandable(world, visit.seat) || !citizenIdleTerrain(world, visit.seat, city.buildings)) {
            stopCamp(actor, if (partner == null) "partner-unavailable" else "visit-ended")
            return false
        }
        val otherVisit = requireNotNull(partner.social.visit)
        if (!citizenArrived(actor.npc.location, visit.seat.location(world))) {
            val route = actor.route
            if (visit.arrivedAt != null || route == null || route.completion != null ||
                !route.chunks.ready(world) || route.motion.waitingForCollision && runtime.navigationTick - route.progressTick >= 40) {
                stopCamp(actor, "approach-blocked")
                return false
            }
            runtime.statuses[actor.workerId] = "meeting"
            return true
        }
        if (visit.arrivedAt == null) { routes.cancelRoute(actor); visit.arrivedAt = tick }
        val eye = actor.npc.location.add(0.0, actor.npc.eyeHeight, 0.0)
        val otherEye = partner.npc.location.add(0.0, partner.npc.eyeHeight, 0.0)
        val (yaw, pitch) = citizenLookDirection(eye, otherEye)
        actor.lookYaw = yaw
        actor.lookPitch = pitch
        if (otherVisit.arrivedAt == null) { runtime.statuses[actor.workerId] = "meeting"; return true }
        if (eye.distanceSquared(otherEye) > 4.0 * 4.0 || !threats.visible(eye, otherEye)) {
            stopCamp(actor, "partner-occluded")
            return false
        }
        val facing = abs(citizenAngleChange(actor.npc.bodyYaw, yaw)) <= 20f
        val dialogue = visit.conversation ?: run {
            if (!facing || abs(citizenAngleChange(partner.npc.bodyYaw, yaw + 180f)) > 20f) {
                runtime.statuses[actor.workerId] = "meeting"
                return true
            }
            CitizenConversation(news.conversation(city, tick) ?: requireNotNull(conversations).draw(), actor.workerId, tick).also {
                visit.conversation = it
                otherVisit.conversation = it
            }
        }
        if (facing && dialogue.speak(actor.workerId, tick)) {
            actor.npc.swingMainHand()
            speak(actor, if (visit.greeted) CitizenVoiceEvent.IDLE else CitizenVoiceEvent.GREET)
            visit.greeted = true
        }
        life.creditRest(actor, city, worker, tick)
        runtime.statuses[actor.workerId] = "talking"
        return true
    }

    fun wander(actor: CitizenActor, city: Settlement, world: World, now: Long, outsideHome: Boolean = false) {
        if (world.uid != actor.worldId) return
        val walking = actor.wander.needed(actor, viewers, runtime.navigationTick)
        val waitingAtWork = actor.plan.idleReason == "waiting-tool" || actor.plan.idleReason == "storage-surplus"
        // A mine exit or a return to a post is real travel, unlike a local outing.
        if (!walking && !outsideHome && !waitingAtWork && actor.wander.exitWalk == null) return
        val worker = city.workers.firstOrNull { it.id == actor.workerId } ?: return
        val home = citizenIdleBuilding(city, worker) ?: return
        val at = actor.npc.location
        val minePost = outsideHome && !inside(home, home.entrance.x, home.entrance.z)
        val workPost = !outsideHome && worker.assignment == home.id && waitingAtWork
        if ((minePost || workPost) && travelToPost(actor, city, world, home, now,
                !citizenWithinIdleArea(home.entrance, at.point()) || minePost && inside(home, at.blockX, at.blockZ))) return
        actor.wander.exitWalk?.let { walk ->
            val post = requireNotNull(walk.departureBuilding)
            if (walk.territory.matches(city) && !routes.needsWanderStop(actor, city)) {
                if (travelToPost(actor, city, world, post, now, false) && actor.route != null) return
            } else if (actor.route?.let { it.wanderWalk == null && it.idleAnchor == post.entrance } == true) {
                routes.cancelRoute(actor)
            }
            actor.wander.exitWalk = null
        }
        if (!walking) return
        val active = actor.route
        if (active != null) {
            val walk = active.wanderWalk ?: return
            if (civsSameBuildingGeometry(walk.home, home) && walk.outsideHome == outsideHome) {
                if (walk.continuous && routes.needsWanderStop(actor, city)) walk.outingLimit = walk.legLimit
                // Spend this group’s credit while the resident still has a few steps left.
                if (walk.canExtend && runtime.wanderBudget > 0 && walk.territory.matches(city)) {
                    val post = walk.pendingExit(at, walk.remaining.lastOrNull() ?: active.target.point())
                    if (post != null) {
                        actor.wander.exitWalk = walk
                        if (travelToPost(actor, city, world, post, now, true)) return
                    }
                    if (walk.remaining.size + active.motion.remainingNodes <= 5) {
                        runtime.wanderBudget--
                        citizenRotateAfterAdmission(runtime.actors, actor.workerId)
                        routes.extendWander(actor, city, active, walk, now)
                    }
                }
                return
            }
            routes.cancelRoute(actor)
        }
        if (!actor.wander.ready(now, spreadStarts = city.workers.size > 1)) return
        val shortHandoff = runtime.wanderBudget <= 0
        if (shortHandoff) {
            if (runtime.wanderHandoffs <= 0 || routes.needsWanderStop(actor, city)) return
            runtime.wanderHandoffs--
        } else runtime.wanderBudget--
        citizenRotateAfterAdmission(runtime.actors, actor.workerId)
        val touring = !outsideHome && !waitingAtWork && worker.cargo == null && worker.pendingStock == null &&
            !CivsResidents.isChild(worker) && actor.cycle.phase == CitizenPhase.IDLE &&
            actor.plan.idleReason in STROLL_REASONS && !actor.wander.clearingPassage(runtime.navigationTick)
        routes.startWander(actor, city, home, outsideHome, now, shortHandoff, touring)
    }

    /** Use the actual entrance for an idle return across the village, then resume local roaming. */
    private fun travelToPost(actor: CitizenActor, city: Settlement, world: World, home: CivBuilding,
                             now: Long, needed: Boolean): Boolean {
        val anchor = home.entrance
        val route = actor.route?.takeIf { it.wanderWalk == null && it.idleAnchor == anchor && it.authored == anchor }
        if (route == null) {
            if (!needed) return false
            if (runtime.wanderBudget <= 0 || !actor.wander.ready(now, returning = true) ||
                actor.route?.let { it.wanderWalk == null } == true) return true
            runtime.wanderBudget--
            citizenRotateAfterAdmission(runtime.actors, actor.workerId)
            if (actor.route != null) routes.cancelRoute(actor)
            if (!routes.startRoute(actor, world, anchor, now, idleAnchor = anchor)) actor.wander.finish(now, false)
            return true
        }
        val bodyClear = routes.arrivalBodyClear(actor)
        if (!bodyClear && route.motion.failure == null && route.completion?.cancelReason == null) return true
        val outcome = if (!route.chunks.ready(world)) CitizenNavigationOutcome.STOPPED else
            citizenNavigationOutcome(route.completion, bodyClear && citizenArrived(actor.npc.location, route.target),
                route.timing.elapsed(now), route.timeoutMillis, route.motion.navigating, route.motion.searching)
        if (outcome == CitizenNavigationOutcome.PENDING) return true
        val arrived = outcome == CitizenNavigationOutcome.ARRIVED ||
            !citizenSafeIdlePosition(world, anchor, actor.npc.location.point(), city.buildings) &&
                routes.recoverNavigation(actor, route.target, now, idleAnchor = anchor)
        if (actor.route === route) routes.cancelRoute(actor)
        actor.wander.finish(now, arrived, resumeImmediately = true)
        return true
    }

    private fun inside(building: CivBuilding, x: Int, z: Int): Boolean =
        x in building.bounds.min.x..building.bounds.max.x && z in building.bounds.min.z..building.bounds.max.z

    private companion object {
        val STROLL_REASONS = setOf("unassigned", "no-construction", "waiting-growth", "waiting-orders", "no-research")
        val MEETING_IDLE_REASONS = setOf("unassigned", "no-construction", "waiting-growth", "waiting-tool",
            "waiting-orders", "waiting-materials", "construction-paused")
    }
}
