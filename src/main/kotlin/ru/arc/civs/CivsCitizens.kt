package ru.arc.civs

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockIgniteEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.event.world.WorldUnloadEvent
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.npc.PacketNpcProfile
import ru.arc.paper.npc.PacketNpcInteraction
import ru.arc.paper.npc.PacketPlayerNpc
import ru.arc.paper.npc.PaperPacketNpcs
import ru.arc.paper.api.ArcSceneBounds
import ru.arc.paper.api.ArcSceneEntityInfo
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.logging.Level

/** Bounded resident simulation; Core owns only the client-side player representation. */
class CivsCitizens(
    private val plugin: Plugin,
    private val cityProvider: () -> Collection<Settlement>,
    private val delivery: (UUID, UUID, UUID, Long, Long, UUID?, Long) -> CompletableFuture<Settlement>,
    private val interact: (Player, UUID, UUID) -> Unit,
    finishResidentMeal: (UUID, CivResidentMeal) -> CompletableFuture<Settlement>,
    deliverTavernMeal: (UUID, CivTavernDelivery) -> CompletableFuture<Settlement>,
    finishResidentLesson: (UUID, CivResidentLessonProof) -> CompletableFuture<Settlement>,
    finishResidentRest: (UUID, UUID, Long) -> CompletableFuture<Settlement>,
    private val maxActive: Int = CivsSettings.DEFAULT_NPCS,
    private val viewerRange: Int = 96,
    private val hurt: (UUID, UUID, Double) -> CompletableFuture<Settlement> = { _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("storage-unavailable")) },
    private val footstep: ((UUID, UUID, PacketPlayerNpc, Location, Location) -> Unit)? = null,
    private val courierPlan: (Settlement, CivWorker) -> CivCourierPlan? = { _, _ -> null },
    private val pickupCargo: (UUID, UUID, CivCargo) -> CompletableFuture<Settlement> = { _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("storage-unavailable")) },
    private val surfaceSpeed: (org.bukkit.block.Block) -> Double = { 1.0 },
    private val workPlan: (Settlement, CivWorker) -> CivWorldWork? = { _, _ -> null },
    private val workIdleReason: (Settlement, CivWorker) -> String = { _, _ -> "waiting-growth" },
    private val dropoffCargo: (UUID, UUID, CivCargo, UUID) -> CompletableFuture<Settlement> = { _, _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("storage-unavailable")) },
    private val doorBlocked: (UUID, CivPosition) -> Boolean = { _, _ -> false },
    private val constructionFocus: (UUID, UUID) -> CivPosition? = { _, _ -> null },
    packetOwner: PaperPacketNpcs? = null,
    private val productionReady: (Settlement, CivWorker) -> Boolean = { _, _ -> true },
    private val workInputsReady: (Settlement, CivWorker) -> Boolean = { _, _ -> true },
    private val residentSupplySource: (Settlement, CivWorker) -> UUID? = { _, _ -> null },
    private val residentFoodSource: (Settlement, CivWorker) -> CivResidentFoodSource? = { _, _ -> null },
    private val tavernFoodSource: (Settlement, CivWorker) -> CivResidentFoodSource? = { _, _ -> null },
    private val residentFoods: CivsResidentFoods = CivsResidentFoods.BREAD_ONLY,
    private val pickupResidentFood: (UUID, UUID, CivResidentFoodSource) -> CompletableFuture<Settlement> = { _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("resident-food-missing")) },
    private val prepareSupplies: (UUID, UUID, UUID) -> CompletableFuture<Settlement> = { _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("storage-unavailable")) },
    private val backgroundActive: (UUID) -> Boolean = { false },
    private val backgroundHydrating: (UUID) -> Boolean = { false },
    navigationTasks: LifecycleTaskScope? = null,
    navigationWork: BudgetedTaskQueue? = null,
    navigationExecutor: Executor? = null,
    private val navigationClock: () -> Long = System::currentTimeMillis,
    private val courierFailed: (UUID, UUID, CivCargo) -> Unit = { _, _, _ -> },
    private val workPositionFailed: (Settlement, CivWorker, CivWorldWork, Boolean) -> Boolean = { _, _, _, _ -> false },
    private val craftPlan: (Settlement, CivWorker) -> CivCraftJob? = { _, _ -> null },
    private val craftDelivery: (UUID, UUID, UUID, Long, Long, UUID, Long) -> CompletableFuture<Settlement> = { _, _, _, _, _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("stale-delivery")) },
    private val craftSupplies: (UUID, UUID, UUID, UUID) -> CompletableFuture<Settlement> = { _, _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("stale-delivery")) },
    private val constructionSite: (UUID, UUID) -> CivConstructionSite? = { _, _ -> null },
    private val collectionAvailable: (UUID) -> Boolean = { false },
    private val collectionHome: (Settlement, CivWorker) -> CivCollectedHome? = { _, _ -> null },
    private val pickupGround: (UUID, UUID, List<UUID>) -> CompletableFuture<Settlement> = { _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("storage-unavailable")) },
    private val depositCollected: (UUID, UUID, CivPosition?) -> CompletableFuture<Settlement> = { _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("storage-unavailable")) },
    private val immortalResidents: (UUID) -> Boolean = { false },
    private val navigationSettings: CivsNavigationSettings = CivsNavigationSettings(),
    private val recoveryClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val workStatusInputs: (Settlement, CivWorker) -> List<String> = { _, _ -> emptyList() },
    private val workstation: ((Settlement, CivWorker) -> CivWorkstation?)? = null,
    navigationContextFree: ((org.bukkit.block.data.BlockData) -> Boolean)? = null,
    acceleratedWork: (Settlement) -> Boolean = { false },
    labCourierRecoveryAllowed: (Settlement, CivWorker, CivCourierPlan, List<CivPosition>) -> Boolean = { _, _, _, _ -> false },
    foodRecoveryAllowed: (Settlement, CivPosition) -> Boolean = { _, _ -> false },
    nightShelterRecoveryAllowed: (Settlement, CivPosition) -> Boolean = { _, _ -> false },
    sleepingFloors: (CivBuilding) -> CompletableFuture<CivSleepingFloorMask> = {
        CompletableFuture.completedFuture(CivSleepingFloorMask(emptyList())) },
    cityById: ((UUID) -> Settlement?)? = null,
    builderSuppliesDue: (Settlement, CivWorker) -> Boolean = { _, _ -> true },
) : Listener, AutoCloseable {
    private val runtime = CitizenRuntime(plugin, navigationSettings.entityCollisions, cityById, cityProvider)
    internal var residentLifeEnabled: Boolean
        get() = runtime.residentLifeEnabled
        set(value) { runtime.residentLifeEnabled = value }
    internal var returnResidentOutputs: (UUID, UUID, UUID) -> CompletableFuture<Settlement> = { _, _, _ ->
        CompletableFuture.failedFuture(CivsRejection("storage-unavailable")) }
    internal var worksiteTerrainChanged: (UUID, CivPosition) -> Unit = { _, _ -> }
    internal var siteTerrainEdited: (UUID, CivPosition) -> Unit = { _, _ -> }
    internal var worksiteWorldUnloaded: (UUID) -> Unit = {}
    internal var worksiteChunkUnloaded: (UUID, Int, Int) -> Unit = { _, _, _ -> }
    private val packets: PaperPacketNpcs
    private val ownsNavigationTasks = navigationTasks == null
    private val residentTasks = navigationTasks ?: LifecycleTaskScope(BukkitTaskScheduler(plugin))
    private val navigation = CivsResidentNavigation(residentTasks, navigationWork, navigationExecutor,
        settings = navigationSettings, snapshotContextFree = navigationContextFree)
    internal var settlementFrames: ((UUID) -> CivSettlementWorkFrame?)? = null
    private val standaloneFrames = CivsSettlementFrames()
    private val paths = CivsPaths()
    private val threats: CivsResidentThreats
    private val life: CivsCitizenLife
    private val collisions: CivsCitizenCollisions
    private val routes: CivsCitizenRoutes
    private val motion: CivsCitizenMotion
    internal val traversal get() = runtime.traversal
    private val shelter: CivsCitizenShelters
    private val couriers: CivsCitizenCouriers
    private val leisure: CivsCitizenLeisure
    internal var residentConversations: CitizenConversationDeck?
        get() = leisure.conversations
        set(value) { leisure.conversations = value }
    internal var courierControlAllowed: (Settlement, CivPosition) -> Boolean
        get() = routes.courierControlAllowed
        set(value) { routes.courierControlAllowed = value }
    internal var reportMissingSurface: ((Settlement, CivPosition) -> Unit)?
        get() = routes.reportMissingSurface
        set(value) { routes.reportMissingSurface = value }
    internal var showIdleNap: ((Location, Float, Double) -> CivsIdleNapVisual)?
        get() = leisure.nap.show
        set(value) { leisure.nap.show = value }
    private val workRuntime: CivsCitizenWork
    private val logistics: CivsCitizenLogistics
    private val combat: CivsCitizenCombat
    private val observations: CivsCitizenObservations
    private val plans: CivsCitizenPlanning
    internal var productionOrder: ((Settlement, CivWorker) -> CivProductionOrder?)?
        get() = plans.productionOrder
        set(value) { plans.productionOrder = value }
    private val equipment: CivsCitizenEquipment
    private val audience: CivsCitizenAudience
    private val skins: List<CitizenSkin>
    private val actors = runtime.actors
    private class ResidentUpdate(val actor: CitizenActor, val group: Int, var workerIndex: Int, var lastRoadPlanAt: Long)
    private val residentGroups = List(16) { linkedSetOf<ResidentUpdate>() }
    // Fill the original ticks 4/9/14/19 first, so a small roster still spans the whole second.
    private val residentAdmissionOrder = residentGroups.indices.sortedBy { (it + 1) % 4 }
    private val residentUpdates = mutableMapOf<UUID, ResidentUpdate>()
    private var nextResidentGroup = 0
    private var occupiedGroups = emptyList<Int>()
    private var leisureShareOffset = 0
    private var wanderToShare = 0
    private var campToShare = 0
    private var collectionToShare = 0
    private val nextCollector = arrayOfNulls<UUID>(residentGroups.size)
    private val statuses = runtime.statuses
    private val admission = CivsCitizenAdmissions({ city, world, point, viewers -> audience.activeAt(city, world, point, viewers) }) { worldId, body ->
        actors.values.any { actor ->
            actor.npc.isValid && actor.worldId == worldId &&
                (citizenStandingBounds(actor.npc.location, actor.npc.scale).overlaps(body) ||
                    actor.idleNap?.bounds?.overlaps(body) == true ||
                    actor.route?.let { it.motion.reservedDestination(it.target) }
                        ?.let { citizenStandingBounds(it, actor.npc.scale).overlaps(body) } == true ||
                    actor.sleepPose?.takeIf { actor.sleeping }?.bounds?.overlaps(body) == true ||
                    actor.shelterPose?.takeIf { actor.sheltering }?.bounds?.overlaps(body) == true)
        }
    }
    private val closed = runtime.closed
    private var retirement: CompletableFuture<Void>? = null
    private val campfires = CivsCampfires()
    private val voices = CivsCitizenVoices(plugin.config)
    private val pendingHarm = runtime.pendingHarm
    internal var residentStepAllowed: (PacketPlayerNpc, Location, Location) -> Boolean = { _, _, _ -> true }

    internal fun collisionActors(): Collection<PacketPlayerNpc> {
        checkCitizenMainThread()
        return actors.values.map { it.npc }
    }

    /** Current feet and accepted journey endpoints extend the developed chunk envelope. */
    internal fun chunkPositions(): Map<UUID, Collection<CivPosition>> {
        checkCitizenMainThread()
        val positions = linkedMapOf<UUID, MutableList<CivPosition>>()
        for (actor in actors.values) {
            if (!actor.npc.isValid || runtime.cityById(actor.cityId)?.worldId != actor.worldId) continue
            val points = positions.getOrPut(actor.cityId) { mutableListOf() }
            actor.npc.location.let { points += CivPosition(it.blockX, it.blockY, it.blockZ) }
            points += actor.plan.storage
            actor.plan.workplace?.let { points += it }
            actor.combatDestination?.let { points += it }
            actor.pendingChunkTarget?.let { points += it }
            actor.route?.let { route ->
                route.deferredGate?.let { points += it }
                points += CivPosition(kotlin.math.floor(route.from.x).toInt(), kotlin.math.floor(route.from.y).toInt(),
                    kotlin.math.floor(route.from.z).toInt())
                points += CivPosition(route.target.blockX, route.target.blockY, route.target.blockZ)
            }
        }
        return positions
    }

    /** Typed player-collision seam; short contact transit never authorizes a recovery endpoint. */
    internal fun passingBodies(npc: PacketPlayerNpc): Boolean {
        checkCitizenMainThread()
        return actors.values.firstOrNull { it.npc === npc }?.let(collisions::passingBodies) == true
    }

    /** Natural tree growth happens later than tending; protect the bodies present at that instant. */
    internal fun growthBlocked(worldId: UUID, point: CivPosition): Boolean {
        checkCitizenMainThread()
        val block = BoundingBox(point.x.toDouble(), point.y.toDouble(), point.z.toDouble(),
            point.x + 1.0, point.y + 1.0, point.z + 1.0)
        // The resident runtime already caps this collection; no native entity/world scan.
        return actors.values.any { actor -> actor.worldId == worldId && actor.npc.isValid &&
            actor.occupiedBody().overlaps(block) }
    }

    /** Logical grounded feet stay stable while the sleeping mesh has a pose-only lift. */
    internal fun residentFeet(workerId: UUID): Location? {
        checkCitizenMainThread()
        val actor = actors[workerId]?.takeIf { it.npc.isValid } ?: return null
        return actor.idleNap?.ground?.clone() ?: actor.mealVisit?.seatedFrom?.clone()
            ?: actor.sleepOrigin?.clone() ?: actor.npc.location.clone()
    }

    internal fun residentCollectionFeet(workerId: UUID, allowNight: Boolean = false): Location? {
        checkCitizenMainThread()
        val actor = actors[workerId]?.takeIf { it.npc.isValid } ?: return null
        if (actor.traversal != null || actor.npc.isSeated || actor.sleeping || !allowNight && actor.sheltering || actor.attacker != null || workerId in pendingHarm ||
            !allowNight && actor.npc.world.time in 12_000L..23_000L) return null
        return actor.npc.location.clone()
    }
    init {
        require(maxActive in 1..CivsSettings.MAXIMUM_NPCS && viewerRange in 1..96)
        checkCitizenMainThread()
        skins = loadCitizenSkins()
        packets = packetOwner ?: PaperPacketNpcs(plugin, "civs-residents")
        packets.enableSceneObservation()
        threats = CivsResidentThreats(plugin, attacked = { worker, monster -> combat.defend(worker, monster) }, mobProtected = immortalResidents,
            discovered = { worker, monster -> if (residentLifeEnabled) combat.defend(worker, monster) }, injury = { worker, amount -> combat.damage(worker, amount) })
        collisions = CivsCitizenCollisions(runtime,
            routesOwner = { routes },
            leisureOwner = { leisure },
            workOwner = { workRuntime },
            logisticsOwner = { logistics },
            audienceOwner = { audience },
            lifeOwner = { life },
            recoveryClock = recoveryClock,
            residentStepAllowed = { npc, from, to -> residentStepAllowed(npc, from, to) })
        routes = CivsCitizenRoutes(runtime,
            collisionsOwner = { collisions },
            shelterOwner = { shelter },
            couriersOwner = { couriers },
            leisureOwner = { leisure },
            workOwner = { workRuntime },
            logisticsOwner = { logistics },
            lifeOwner = { life },
            navigation = navigation,
            paths = paths,
            surfaceSpeed = surfaceSpeed,
            workPositionFailed = workPositionFailed,
            recoveryClock = recoveryClock,
            courierFailed = courierFailed,
            remove = ::remove,
            labCourierRecoveryAllowed = labCourierRecoveryAllowed,
            foodRecoveryAllowed = foodRecoveryAllowed,
            nightShelterRecoveryAllowed = nightShelterRecoveryAllowed,
            workFrame = { id ->
                val provider = settlementFrames
                if (provider != null) provider(id)
                else cityProvider().firstOrNull { it.id == id }?.let {
                    CivSettlementWorkFrame(it, residentReadFrame(), CivSettlementSupplyRead.EMPTY, CivsPaths.RetainedRoads.EMPTY,
                        standaloneFrames.territory(it))
                }
            })
        motion = CivsCitizenMotion(runtime,
            collisionsOwner = { collisions },
            routesOwner = { routes },
            workOwner = { workRuntime },
            logisticsOwner = { logistics },
            audienceOwner = { audience },
            navigation = navigation,
            paths = paths,
            threats = threats,
            admission = admission,
            footstep = footstep,
            surfaceSpeed = surfaceSpeed,
            doorBlocked = doorBlocked,
            navigationClock = navigationClock)
        shelter = CivsCitizenShelters(runtime,
            collisionsOwner = { collisions },
            routesOwner = { routes },
            lifeOwner = { life },
            loadFloors = sleepingFloors)
        couriers = CivsCitizenCouriers(runtime,
            routesOwner = { routes },
            leisureOwner = { leisure },
            workOwner = { workRuntime },
            logisticsOwner = { logistics },
            paths = paths,
            residentFoods = residentFoods,
            craftPlan = craftPlan,
            navigationSettings = navigationSettings,
            productionOrder = { city, worker -> productionOrder?.invoke(city, worker) })
        leisure = CivsCitizenLeisure(runtime,
            collisionsOwner = { collisions },
            routesOwner = { routes },
            logisticsOwner = { logistics },
            lifeOwner = { life },
            threats = threats,
            campfires = campfires,
            voices = voices)
        workRuntime = CivsCitizenWork(runtime,
            routesOwner = { routes },
            shelterOwner = { shelter },
            couriersOwner = { couriers },
            leisureOwner = { leisure },
            logisticsOwner = { logistics },
            combatOwner = { combat },
            audienceOwner = { audience },
            lifeOwner = { life },
            navigation = navigation,
            paths = paths,
            constructionFocus = constructionFocus,
            workInputsReady = workInputsReady,
            builderSuppliesDue = builderSuppliesDue,
            constructionSite = constructionSite,
            worksiteTerrainChanged = { world, point -> worksiteTerrainChanged(world, point) },
            remove = ::remove)
        logistics = CivsCitizenLogistics(runtime,
            routesOwner = { routes },
            couriersOwner = { couriers },
            leisureOwner = { leisure },
            workOwner = { workRuntime },
            delivery = delivery,
            pickupCargo = pickupCargo,
            dropoffCargo = dropoffCargo,
            workInputsReady = workInputsReady,
            residentSupplySource = residentSupplySource,
            residentFoodSource = residentFoodSource,
            residentFoods = residentFoods,
            pickupResidentFood = pickupResidentFood,
            prepareSupplies = prepareSupplies,
            craftDelivery = craftDelivery,
            craftSupplies = craftSupplies,
            collectionAvailable = collectionAvailable,
            collectionHome = collectionHome,
            pickupGround = pickupGround,
            depositCollected = depositCollected,
            returnResidentOutputs = { city, worker, building -> returnResidentOutputs(city, worker, building) })
        combat = CivsCitizenCombat(runtime,
            collisionsOwner = { collisions },
            routesOwner = { routes },
            shelterOwner = { shelter },
            couriersOwner = { couriers },
            leisureOwner = { leisure },
            workOwner = { workRuntime },
            equipmentOwner = { equipment },
            lifeOwner = { life },
            threats = threats,
            hurt = hurt,
            immortalResidents = immortalResidents,
            remove = ::remove)
        observations = CivsCitizenObservations(runtime,
            workOwner = { workRuntime },
            logisticsOwner = { logistics },
            audienceOwner = { audience },
            lifeOwner = { life },
            navigation = navigation,
            admission = admission,
            maxActive = maxActive,
            viewerRange = viewerRange,
            navigationClock = navigationClock,
            workStatusInputs = workStatusInputs)
        plans = CivsCitizenPlanning(runtime,
            routesOwner = { routes },
            couriersOwner = { couriers },
            leisureOwner = { leisure },
            workOwner = { workRuntime },
            logisticsOwner = { logistics },
            equipmentOwner = { equipment },
            lifeOwner = { life },
            courierPlan = courierPlan,
            workPlan = workPlan,
            workIdleReason = workIdleReason,
            productionReady = productionReady,
            workInputsReady = workInputsReady,
            craftPlan = craftPlan,
            workstation = workstation,
            remove = ::remove, residentFoods = residentFoods, acceleratedWork = acceleratedWork)
        equipment = CivsCitizenEquipment(runtime,
            threats = threats)
        audience = CivsCitizenAudience(runtime,
            viewerRange = viewerRange,
            backgroundActive = backgroundActive,
            backgroundHydrating = backgroundHydrating,
            remove = ::remove)
        life = CivsCitizenLife(runtime, residentFoods, threats,
            residentStepAllowed = { npc, from, to -> residentStepAllowed(npc, from, to) },
            tavernFoodSource = tavernFoodSource, pickupResidentFood = pickupResidentFood,
            finishResidentMeal = finishResidentMeal,
            deliverTavernMeal = deliverTavernMeal,
            finishResidentLesson = finishResidentLesson,
            finishResidentRest = finishResidentRest,
            collisionsOwner = { collisions }, routesOwner = { routes }, workOwner = { workRuntime },
            leisureOwner = { leisure }, logisticsOwner = { logistics }, equipmentOwner = { equipment })
        packets.onInteract = { player, npc, action ->
            val actor = actors.values.firstOrNull { it.npc === npc }
            if (!closed.get() && actor != null) {
                if (action == PacketNpcInteraction.ATTACK) threats.playerAttack(player, actor.workerId, npc)
                else {
                    val resident = cityProvider().firstOrNull { it.id == actor.cityId }?.workers?.firstOrNull { it.id == actor.workerId }
                    voices.greet(actor.cityId, actor.workerId, npc, player, resident?.let(CivsResidents::sex))
                    interact(player, actor.cityId, actor.workerId)
                }
            }
        }
        plugin.server.pluginManager.registerEvents(this, plugin)
        plugin.logger.info("ArcCivs resident backend=packets maximum=$maxActive viewer_range=$viewerRange " +
            "pathfinding=async-a-star path_jobs_max=${navigationSettings.maximumJobs} " +
            "path_nodes_per_batch=${navigationSettings.searchNodesPerBatch} " +
            "path_capture_budget=${navigationSettings.nativeOperationsPerTick}steps/${navigationSettings.nativeBudgetMillis}ms " +
            "path_capture_owner=" + if (navigationWork != null) "shared-native-work" else "resident-navigation")
    }

    fun pulse(nowMillis: Long) {
        checkCitizenMainThread()
        if (closed.get()) return
        runtime.residentObservedAt = nowMillis
        // Carry an unused opportunity straight into the next window. Share only newly replenished credits.
        val unusedWander = if (nextResidentGroup == residentGroups.size) runtime.wanderBudget else 0
        val unusedCamp = if (nextResidentGroup == residentGroups.size) runtime.campBudget else 0
        val unusedCollection = if (nextResidentGroup == residentGroups.size) runtime.collectionBudget else 0
        runtime.wanderBudget = 8 // Aggregate native target checks across all idle actors, not eight per NPC.
        runtime.campBudget = 2 // At most two six-place campfire admission searches for the entire owner.
        runtime.collectionBudget = 2 // Two 32-item discoveries or four-holder home checks across the whole owner.
        runtime.recoveryBudget = 2 // At most two bounded safe-position searches after real route failures per pulse.
        runtime.constructionBudget = 2 // Each construction inspects at most sixteen exterior columns, once while valid.
        val viewers = audience.viewers()
        leisure.viewers = viewers
        drainResidentReceipts(nowMillis)
        val cities = cityProvider().associateBy { it.id }
        combat.retain(cities.keys, nowMillis)
        workRuntime.retainConstruction(cities.values)
        paths.retain(cities)
        val workers = buildMap {
            for (city in cities.values) for (worker in city.workers) put(worker.id, city to worker)
        }
        voices.retain(workers.keys)
        statuses.keys.retainAll(workers.keys)
        admission.retain(workers.keys, actors.keys, cities.keys)

        // Finish every outstanding group before publishing this round, including coarse pulse-only callers.
        for (actor in actors.values.toList()) {
            if (actors[actor.workerId] !== actor) continue
            val row = workers[actor.workerId]
            if (row == null || row.first.id != actor.cityId) {
                remove(actor, "unavailable")
                continue
            }
            val slot = residentUpdates[actor.workerId]
            if (slot == null || slot.group >= nextResidentGroup) {
                updateResident(slot ?: registerUpdate(actor, row.first.workers.indexOf(row.second)), nowMillis, viewers)
            } else if (!actor.npc.isValid || actor.worldId != row.first.worldId) remove(actor, "unavailable")
            else if (!audience.activeAt(actor.cityId, actor.worldId, actor.npc.location.point(), viewers) &&
                !audience.hydrating(actor.cityId)) remove(actor, "sleeping")
        }
        if (nextResidentGroup != 0 && occupiedGroups.isNotEmpty()) {
            leisureShareOffset = (leisureShareOffset + 1) % occupiedGroups.size
        }
        nextResidentGroup = 0

        var budget = citizenSpawnBudget(0, maxActive)
        var replacedBackground = false
        val nearby = mutableListOf<Settlement>()
        val background = mutableListOf<Settlement>()
        val activeCounts = actors.values.groupingBy { it.cityId }.eachCount().toMutableMap()
        for (city in cities.values) {
            if (city.workers.size == (activeCounts[city.id] ?: 0)) continue
            val watched = audience.nearCity(city, viewers)
            val world = plugin.server.getWorld(city.worldId)
            if (world != null && !audience.hydrating(city.id) && (watched || backgroundActive(city.id))) {
                (if (watched) nearby else background).add(city)
            } else {
                val reason = if (world == null) "world-unloaded" else "sleeping"
                for (worker in city.workers) if (worker.id !in actors && worker.id !in pendingHarm) {
                    statuses[worker.id] = reason
                    admission.dormant(city, worker, reason, nowMillis)
                }
            }
        }
        for (id in pendingHarm) if (id !in actors) workers[id]?.let { (city, worker) ->
            admission.record(city, worker, null, null, "injury-pending", nowMillis)
        }
        val candidates = admission.candidates(nearby, background) { it.id !in actors && it.id !in pendingHarm }.map { (city, worker) ->
            val plan = plans.plan(city, worker)
            val origin = plan?.let { admission.origin(city, worker.id, it) }
            val visible = origin != null && citizenHasViewer(city.worldId, origin.point(), viewers, viewerRange)
            // Only probe the home chunk early when it can turn an unseen admission into a watched one.
            val watchedHomeOnly = if (visible || viewers.isEmpty() || plan == null) null else
                admission.homeEntrance(city, worker, plan)?.takeIf { home ->
                    citizenHasViewer(city.worldId, home.point(), viewers, viewerRange) &&
                        plugin.server.getWorld(city.worldId)?.let { citizenChunkReady(it, home.x shr 4, home.z shr 4) } == true
                }
            AdmissionPlan(city, worker, plan, origin, visible || watchedHomeOnly != null, watchedHomeOnly)
        }.sortedWith(compareByDescending<AdmissionPlan> { it.visible }
            // Retry blocked homes after fresh visible candidates, even when the blocked town has fewer active residents.
            .thenBy { admission.lastHomeMiss(it.worker.id, it.watchedHomeOnly) }
            .thenBy { (activeCounts[it.city.id] ?: 0).toDouble() / it.city.workers.size }
            .thenBy { admission.lastCityTurn(it.city.id) }.thenBy { admission.lastWorkerTurn(it.worker.id) })
        for ((city, worker, plan, origin, visible, watchedHomeOnly) in candidates) {
            val workerId = worker.id
            val world = plugin.server.getWorld(city.worldId)
            val reason = when {
                plan == null -> "storage-unavailable"
                world == null -> "world-unloaded"
                !audience.activeAt(city.id, city.worldId, (watchedHomeOnly ?: requireNotNull(origin)).point(), viewers) -> "sleeping"
                !plan.chunksReady(world) -> "chunk-unloaded"
                else -> null
            }
            if (reason != null) {
                statuses[workerId] = reason
                if (reason == "sleeping") admission.sleeping(workerId)
                admission.record(city, worker, plan, world, reason, nowMillis)
                continue
            }
            if (budget == 0) {
                statuses[workerId] = "waiting"
                admission.record(city, worker, plan, world, "spawn-budget", nowMillis)
                continue
            }
            val retry = admission.retry(workerId, plan)
            if (!retry.ready(nowMillis)) {
                admission.record(city, worker, plan, world, "spawn-retry-cooldown", nowMillis, retry)
                continue
            }
            val idleSlot = if (actors.size < maxActive || !visible && replacedBackground) null else {
                val usefulWork = !visible && plan?.workplace != null && plan.idleReason == null &&
                    plan.workMillis != Long.MAX_VALUE && citizenHasCapacity(city, plan)
                if (!visible && requireNotNull(world).time in 12_000L..23_000L) null
                else replacement(city, visible, usefulWork, workers, activeCounts, viewers, nowMillis)
            }
            if (actors.size >= maxActive && idleSlot == null) {
                statuses[workerId] = "capacity"
                admission.record(city, worker, plan, world, "capacity", nowMillis, retry)
                continue
            }
            budget-- // Failed spawns consume the same per-pulse budget as successful spawns.
            var npc: PacketPlayerNpc? = null
            try {
                requireNotNull(plan)
                val workerIndex = city.workers.indexOf(worker)
                // Only a free background slot may fall back from a watched home to an unseen depot.
                val fallback = if (watchedHomeOnly == null || idleSlot == null && backgroundActive(city.id))
                    requireNotNull(origin) else null
                val search = admission.spawnPoint(city, requireNotNull(world), fallback, workerIndex, viewers, nowMillis,
                    plan, viewerRange, watchedHomeOnly)
                val point = search.point?.location(world)
                if (point == null) {
                    if (fallback == null) {
                        // The failed home probe affects queue order only. The city got no slot and the depot was never tried.
                        statuses[workerId] = if (idleSlot == null) "waiting" else "capacity"
                        admission.record(city, worker, plan, world, "no-visible-home-spawn", nowMillis, retry, search)
                        continue
                    }
                    admission.failed(workerId, plan, retry, nowMillis)
                    statuses[workerId] = "route-unreachable"
                    admission.record(city, worker, plan, world, "no-safe-spawn", nowMillis, retry, search)
                    if (retry.attempts == 1 || retry.attempts == 3) CivsDiagnostics.record(plugin.logger, Level.WARNING, city.id, CivsDiagnostics.line(
                        "citizen_spawn_blocked", "city" to city.id, "worker" to workerId, "origin" to origin,
                        "attempt" to retry.attempts, "retry_at" to retry.nextAttemptAt,
                        "candidates" to search.inspected, "rejections" to search.rejections))
                    continue
                }
                val skin = citizenSkin(skins, worker)
                npc = packets.spawnPlayer(point, PacketNpcProfile(workerId, "civ_" + workerId.toString().replace("-", "").take(12),
                    skin.texture, skin.signature))
                npc.viewRange = viewerRange.toDouble()
                val actor = CitizenActor(city.id, workerId, city.worldId, npc, plan)
                equipment.setEquipment(actor, plan)
                if (idleSlot != null) {
                    remove(idleSlot, "capacity")
                    admission.recordTurn(idleSlot.cityId, idleSlot.workerId, nowMillis)
                    activeCounts[idleSlot.cityId] = activeCounts.getValue(idleSlot.cityId) - 1
                    if (!visible) replacedBackground = true
                }
                actors[workerId] = actor
                registerUpdate(actor, workerIndex)
                equipment.syncResident(npc, worker, plan)
                admission.accepted(city.id, workerId, nowMillis)
                workRuntime.update(actor, city, world, nowMillis)
                if (actors[workerId] === actor) {
                    activeCounts[city.id] = (activeCounts[city.id] ?: 0) + 1
                    CivsDiagnostics.event("citizen_spawn", "city" to city.id,
                        "worker" to workerId, "type" to "PACKET_PLAYER",
                        "skin" to skin.name, "tool" to (CivsEquipment.slots(worker)[4]?.material ?: citizenTool(plan)?.name))
                }
            } catch (error: Exception) {
                actors.remove(workerId)?.let { actor ->
                    forgetUpdate(workerId)
                    life.cancel(actor)
                    logistics.cancel(actor)
                    actor.cycle.close()
                }
                runCatching { npc?.remove() }.onFailure { CivsDiagnostics.record(plugin.logger, Level.WARNING, city.id,
                    "ArcCivs failed to remove rejected NPC city=${city.id} worker=$workerId", it) }
                admission.failed(workerId, plan, retry, nowMillis)
                statuses[workerId] = "unavailable"
                admission.record(city, worker, plan, world, "spawn-failed", nowMillis, retry)
                if (retry.attempts == 1 || retry.exhausted) CivsDiagnostics.record(plugin.logger, Level.WARNING, city.id,
                    "ArcCivs NPC spawn failed city=${city.id} worker=$workerId attempt=${retry.attempts}", error)
            }
        }
        if (viewers.isNotEmpty()) campfires.scanOne(Bukkit.getCurrentTick()) { plugin.server.getWorld(it) }
        threats.pulse(actors.values.filter { it.workerId !in pendingHarm && it.npc.isValid }
            .map { CivsThreatTarget(it.cityId, it.workerId, it.npc) }, nowMillis)
        observations.publishReadFrame(workers, nowMillis, supplyActivityChanged)
        wanderToShare = (runtime.wanderBudget - unusedWander).coerceAtLeast(0)
        campToShare = (runtime.campBudget - unusedCamp).coerceAtLeast(0)
        collectionToShare = (runtime.collectionBudget - unusedCollection).coerceAtLeast(0)
    }

    private data class AdmissionPlan(val city: Settlement, val worker: CivWorker, val plan: CitizenPlan?,
        val origin: CivPosition?, val visible: Boolean, val watchedHomeOnly: CivPosition?)

    /** Keep observed actors and accepted episodes. A fair turn retires only an unseen idle resident, after a safe spawn was found. */
    private fun replacement(city: Settlement, visible: Boolean, usefulWork: Boolean, workers: Map<UUID, Pair<Settlement, CivWorker>>,
        activeCounts: Map<UUID, Int>, viewers: List<CitizenViewer>, now: Long): CitizenActor? {
        val destinationCount = activeCounts[city.id] ?: 0
        val rotationCutoff = now - CivsRules.PRODUCTION_INTERVAL
        val cityTurnDue = admission.lastCityTurn(city.id) <= rotationCutoff
        var best: CitizenActor? = null
        var bestShare = -1.0
        var oldest = Long.MAX_VALUE
        for (actor in actors.values) {
            val (town, worker) = workers[actor.workerId] ?: continue
            val count = activeCounts.getValue(town.id)
            val since = admission.lastWorkerTurn(actor.workerId)
            if (!visible) {
                // A tavernkeeper waiting at the counter can yield to a viewer even without an idle reason.
                if (actor.plan.idleReason == null) continue
                val rotationDue = cityTurnDue && since <= rotationCutoff
                if (town.id == city.id) {
                    if (!usefulWork && !rotationDue) continue
                } else if (!citizenCanShareSlot(count, town.workers.size, destinationCount, city.workers.size, rotationDue)) continue
            }
            if (worker.cargo != null || worker.hasCollectedItems == true || worker.pendingStock != null ||
                actor.workDetour != null || actor.outputReturn != null || actor.tavernService != null || actor.mineVisit != null ||
                actor.traversal != null || actor.pendingChunkTarget != null || actor.route?.let { it.wanderWalk == null } == true ||
                !observations.canReassign(actor.cityId, actor.workerId) ||
                citizenHasViewer(actor.worldId, actor.npc.location.point(), viewers, viewerRange)) continue
            val share = count.toDouble() / town.workers.size
            if (share > bestShare || share == bestShare && since < oldest) {
                best = actor
                bestShare = share
                oldest = since
            }
        }
        return best
    }

    private fun registerUpdate(actor: CitizenActor, workerIndex: Int): ResidentUpdate {
        val group = residentAdmissionOrder.minBy { residentGroups[it].size }
        val slot = ResidentUpdate(actor, group, workerIndex, runtime.residentObservedAt)
        residentGroups[group] += slot
        residentUpdates[actor.workerId] = slot
        return slot
    }

    private fun forgetUpdate(workerId: UUID) {
        residentUpdates.remove(workerId)?.let { residentGroups[it.group].remove(it) }
    }

    internal val news get() = leisure.news

    internal fun cityPublished(previous: Settlement?, current: Settlement?) {
        retireRemovedResidents(previous, current)
        news.publish(previous, current)
    }

    /** A published roster removal cancels its actor before any later handoff or movement tick. */
    internal fun retireRemovedResidents(previous: Settlement?, current: Settlement?) {
        if (previous == null || actors.isEmpty()) return
        val roster = current?.takeIf { it.worldId == previous.worldId && it.pendingDeletion == null }?.workers.orEmpty()
        if (previous.workers === roster || previous.workers.size <= roster.size &&
            previous.workers.indices.all { previous.workers[it].id == roster[it].id }) return
        val retained = roster.mapTo(hashSetOf()) { it.id }
        for (worker in previous.workers) {
            if (worker.id in retained) continue
            val actor = actors[worker.id]?.takeIf { it.cityId == previous.id } ?: continue
            remove(actor, if (worker.id in pendingHarm) "dead" else "unavailable")
        }
    }

    private fun drainResidentReceipts(nowMillis: Long) {
        logistics.drainCompletions(nowMillis)
        logistics.drainSupplies(nowMillis)
        life.drainResidentLife(nowMillis)
        logistics.drainCollected(nowMillis)
        combat.drainHarm()
    }

    /** Defer road searches only for the same sleeping builder, never a batch or transfer. */
    private fun restingRoadPlan(actor: CitizenActor, city: Settlement, worker: CivWorker): CitizenPlan? {
        val saved = actor.plan
        if (!actor.sleeping || !actor.sheltering || actor.alarmSheltering || actor.attacker != null || actor.route != null ||
            saved.type != BuildingType.BUILDER_HUT || !CivsRoadMaintenance.eligible(city) ||
            saved.worldWork?.upkeep?.waitingBatch != null || worker.assignment?.let(city::building)?.phase != BuildingPhase.ACTIVE) return null
        val base = citizenPlan(city, worker) ?: return null
        return saved.takeIf { base.type == saved.type && base.token == saved.token && base.storage == saved.storage &&
            (base.idleReason == "no-construction" || base.idleReason == "queued-construction") &&
            (saved.idleReason == base.idleReason || saved.worldWork?.upkeep != null) }
    }

    private fun updateResident(slot: ResidentUpdate, nowMillis: Long, viewers: List<CitizenViewer>) {
        val actor = slot.actor
        val city = runtime.cityById(actor.cityId)
        if (city == null || city.id != actor.cityId || city.pendingDeletion != null ||
            city.worldId != actor.worldId || !actor.npc.isValid) {
            remove(actor, "unavailable")
            return
        }
        // Published citizen lists keep their order across cycle receipts. A roster edit can change the index.
        val worker = city.workers.getOrNull(slot.workerIndex)?.takeIf { it.id == actor.workerId } ?: run {
            slot.workerIndex = city.workers.indexOfFirst { it.id == actor.workerId }
            city.workers.getOrNull(slot.workerIndex)
        }
        if (worker == null) {
            remove(actor, "unavailable")
            return
        }
        if (worker.id in pendingHarm) {
            statuses[worker.id] = "injury-pending"
            return
        }
        val world = plugin.server.getWorld(city.worldId)
        val night = world != null && world.time in 12_000L..23_000L
        val resting = if (night) restingRoadPlan(actor, city, worker) else null
        val plan = when {
            resting == null -> {
                slot.lastRoadPlanAt = nowMillis
                plans.currentPlan(actor, city, worker)
            }
            resting.worldWork == null || nowMillis - slot.lastRoadPlanAt in 0L until 30_000L ||
                routes.transferPending(actor) -> resting
            else -> {
                // A frozen night must not hold an obsolete repair and its materials forever.
                // Recheck even a shelter detour, keeping the exact cycle for unchanged work.
                slot.lastRoadPlanAt = nowMillis
                val fresh = plans.plan(city, worker)
                if (fresh?.worldWork == resting.worldWork) resting else fresh
            }
        }
        val reason = when {
            world == null -> "world-unloaded"
            actor.npc.world.uid != city.worldId -> "unavailable"
            !audience.activeAt(city.id, city.worldId, actor.npc.location.point(), viewers) -> "sleeping"
            plan == null -> "storage-unavailable"
            !citizenChunkReady(world, actor.npc.location.blockX shr 4, actor.npc.location.blockZ shr 4) ||
                !plan.chunksReady(world) || actor.route?.demandChunks?.ready(world) == false -> "chunk-unloaded"
            else -> null
        }
        if (reason != null) {
            if (actor.idleNap != null) leisure.nap.stop(actor)
            if (actor.social.visit?.partnerId != null && actor.npc.isValid) leisure.stopCamp(actor, reason)
            if (reason == "chunk-unloaded" && backgroundActive(city.id) && plan != null) {
                // The new plan may precede the next chunk-owner pulse and actor reconciliation.
                actor.pendingChunkTarget = plan.workplace ?: plan.storage
                return
            }
            // Retiring the actor here would withdraw the very endpoint whose chunks are loading.
            // Work waits here. Navigation checks the local steps of an existing watched street walk.
            if ((reason == "sleeping" || reason == "chunk-unloaded") && audience.hydrating(city.id)) return
            remove(actor, reason)
            return
        }
        if (actor.route != null) actor.pendingChunkTarget = null // This accepted route passed readiness above.
        if (!plans.reconcilePlan(actor, requireNotNull(plan), city)) return
        try {
            equipment.syncResident(actor.npc, worker, requireNotNull(plan))
            workRuntime.update(actor, city, requireNotNull(world), nowMillis, night)
            // Reassignment can leave a resident with no next trip. Walk out to the known tunnel mouth before idling.
            if (actor.traversal == CitizenRouteAction.CRAWL && actor.route == null && !routes.navigationHeld(actor) &&
                routes.startRoute(actor, world, actor.crawlEntrance ?: actor.plan.storage, nowMillis)) actor.route?.crawlExitOnly = true
        } catch (error: Exception) {
            routes.pause(actor, "route-unreachable", nowMillis)
            runtime.logFailure(actor, "navigation", error)
        }
    }

    /** Advance one ordinary group ahead of the next work handoff; every group keeps its 20-tick period. */
    internal fun pulseResidentGroup(nowMillis: Long, navigationViewers: List<CitizenViewer>? = null) {
        checkCitizenMainThread()
        if (closed.get() || nextResidentGroup == residentGroups.size) return
        val index = nextResidentGroup++
        val group = residentGroups[index]
        if (index == 0) {
            // One occupied group and standalone full pulses can use their whole allowance immediately.
            occupiedGroups = residentGroups.indices.filter { residentGroups[it].isNotEmpty() }
            val split = occupiedGroups.size > 1
            wanderToShare = if (split) minOf(wanderToShare, runtime.wanderBudget) else 0
            campToShare = if (split) minOf(campToShare, runtime.campBudget) else 0
            // Even after two unused searches, reserve one rotating opportunity. Otherwise early
            // groups alternating their empty-search cooldowns can take both before later groups run.
            collectionToShare = if (split) minOf(maxOf(1, collectionToShare), runtime.collectionBudget) else 0
            runtime.wanderBudget -= wanderToShare
            runtime.campBudget -= campToShare
            runtime.collectionBudget -= collectionToShare
        }
        // Spread new credits evenly among occupied slots and rotate who receives the first credit.
        val seat = occupiedGroups.indexOf(index)
        val count = occupiedGroups.size
        val remaining = if (seat < 0) 0 else count - (seat + leisureShareOffset) % count
        fun share(credits: Int) = if (remaining == 0) 0 else
            remaining * credits / count - (remaining - 1) * credits / count
        runtime.wanderBudget += share(wanderToShare)
        val campShare = share(campToShare)
        runtime.campBudget += campShare
        val collectionShare = share(collectionToShare)
        runtime.collectionBudget += collectionShare
        // Keep the four existing receipt opportunities, including a quarter whose last slot was retired.
        val drain = index % 4 == 3 && (index - 3..index).any { residentGroups[it].isNotEmpty() }
        if (group.isEmpty() && !drain) return
        runtime.residentObservedAt = nowMillis
        if (drain) drainResidentReceipts(nowMillis)
        if (group.isEmpty()) return
        val viewers = navigationViewers ?: audience.viewers()
        leisure.viewers = viewers
        val slots = group.toList()
        // The camp queue can turn twice between two collection turns. Follow the next worker
        // around the same ring independently, holding only this group's newly granted search.
        val collector = if (collectionShare != 0 && slots.size > 1) {
            val first = slots.indexOfFirst { it.actor.workerId == nextCollector[index] }.coerceAtLeast(0)
            nextCollector[index] = slots[(first + 1) % slots.size].actor.workerId
            slots[first].takeIf { it.actor.collectionRetryAt <= nowMillis }
        } else null
        if (collector != null) runtime.collectionBudget -= collectionShare
        for (slot in slots) {
            if (slot === collector) runtime.collectionBudget += collectionShare
            if (actors[slot.actor.workerId] === slot.actor) updateResident(slot, nowMillis, viewers)
        }
        if ((campShare != 0 || campToShare == 0) && slots.size > 1 && group.remove(slots.first())) group += slots.first()
    }

    /** Hand over admitted work, courier transfers and short idle legs on the existing bounded pulse. */
    internal fun pulseFieldWork(nowMillis: Long) {
        checkCitizenMainThread()
        if (closed.get()) return
        // Both owner cadences can submit observed resident-life and work receipts.
        runtime.residentObservedAt = nowMillis
        val viewers = audience.viewers()
        leisure.viewers = viewers
        logistics.drainCompletions(nowMillis)
        // At most eight existing actors, rotated after admission; no spawn, scan or threat pulse.
        // Extra worksite kinds use slots only for admitted work or a brief committed handoff.
        val candidates = actors.values.filter { it.workerId !in pendingHarm &&
            it.npc.isValid && !it.sleeping && !it.sheltering && it.attacker == null && it.foodSource == null &&
            it.supplyPickup == null && it.social.visit == null &&
            (it.plan.type in setOf(BuildingType.FARM, BuildingType.BUILDER_HUT) ||
                it.plan.type in CivsWorksites.TYPES && (it.plan.worldWork != null || workRuntime.workActivityStatus(it, it.plan) != null) ||
                it.plan.type == BuildingType.WAREHOUSE && it.plan.courier != null) }.take(8)
        for (actor in candidates) {
            citizenRotateAfterAdmission(actors, actor.workerId)
            val city = runtime.cityById(actor.cityId)?.takeIf { it.pendingDeletion == null } ?: continue
            val worker = city.workers.firstOrNull { it.id == actor.workerId } ?: continue
            val world = actor.npc.world
            if (world.uid != city.worldId || world.time in 12_000L..23_000L ||
                !audience.activeAt(city.id, city.worldId, actor.npc.location.point(), viewers)) continue
            val plan = plans.currentPlan(actor, city, worker) ?: continue
            if (plan.worldWork == null && plan.token.constructionId == null && plan.idleReason != "searching-work" && plan.courier == null || !plan.chunksReady(world) ||
                !citizenChunkReady(world, actor.npc.location.blockX shr 4, actor.npc.location.blockZ shr 4) ||
                actor.route?.demandChunks?.ready(world) == false) continue
            if (!plans.reconcilePlan(actor, plan, city)) continue
            try {
                equipment.syncResident(actor.npc, worker, plan)
                workRuntime.update(actor, city, world, nowMillis)
            } catch (error: Exception) {
                routes.pause(actor, "route-unreachable", nowMillis)
                runtime.logFailure(actor, "field-handoff", error)
            }
        }
        // Keep leisure handoffs responsive without another timer or another native admission budget.
        // Work handoffs retain all eight slots; at most four idle actors share the normal wander budget.
        val idle = actors.values.filter { it.plan.idleReason == "unassigned" && it.workerId !in pendingHarm &&
            it.npc.isValid && !it.sleeping && !it.sheltering && it.attacker == null && it.foodSource == null &&
            it.supplyPickup == null && !logistics.collectedPending(it) && it.social.visit == null }.take(4)
        for (actor in idle) {
            citizenRotateAfterAdmission(actors, actor.workerId)
            val city = runtime.cityById(actor.cityId)?.takeIf { it.pendingDeletion == null } ?: continue
            val worker = city.workers.firstOrNull { it.id == actor.workerId } ?: continue
            val world = actor.npc.world
            if (world.uid != city.worldId || world.time in 12_000L..23_000L ||
                !audience.activeAt(city.id, city.worldId, actor.npc.location.point(), viewers)) continue
            val plan = plans.currentPlan(actor, city, worker)?.takeIf { it.idleReason == "unassigned" } ?: continue
            if (!plan.chunksReady(world) || !citizenChunkReady(world, actor.npc.location.blockX shr 4, actor.npc.location.blockZ shr 4) ||
                actor.route?.demandChunks?.ready(world) == false || !plans.reconcilePlan(actor, plan, city)) continue
            try {
                equipment.syncResident(actor.npc, worker, plan)
                workRuntime.update(actor, city, world, nowMillis)
            } catch (error: Exception) {
                routes.pause(actor, "route-unreachable", nowMillis)
                runtime.logFailure(actor, "idle-handoff", error)
            }
        }
    }

    /** A committed resurrection may prefer its body site; normal admission still proves safe loaded feet. */
    internal fun requestAdmissionAt(cityId: UUID, workerId: UUID, location: Location) {
        checkCitizenMainThread()
        if (closed.get() || workerId in actors) return
        val city = cityProvider().firstOrNull { it.id == cityId && it.worldId == location.world?.uid &&
            it.pendingDeletion == null && it.workers.any { worker -> worker.id == workerId } } ?: return
        if (!location.x.isFinite() || !location.y.isFinite() || !location.z.isFinite() ||
            !city.contains(location.blockX, location.blockZ)) return
        admission.requestAt(cityId, workerId, CivPosition(location.blockX, location.blockY, location.blockZ))
    }

    /** The UI owns management/reach checks. Moving an existing actor never completes work or a receipt. */
    internal fun summon(city: Settlement, buildingId: UUID): Boolean {
        checkCitizenMainThread()
        if (closed.get()) return false
        val current = cityProvider().firstOrNull { it.id == city.id && it.pendingDeletion == null } ?: return false
        val building = current.building(buildingId) ?: return false
        val actor = current.workers.asSequence().filter { citizenSummonEligible(current, it, buildingId) }
            .mapNotNull { actors[it.id] }.firstOrNull {
                it.npc.isValid && it.cityId == current.id && it.worldId == current.worldId && it.npc.world.uid == current.worldId &&
                    it.workerId !in pendingHarm &&
                    it.cycle.phase !in setOf(CitizenPhase.PICKING_UP, CitizenPhase.DELIVERING)
            } ?: return false
        val worker = current.workers.first { it.id == actor.workerId }
        val nextPlan = plans.plan(current, worker) ?: return false
        val npc = actor.npc
        val world = npc.world
        val viewers = audience.viewers()
        val safe: (CivPosition) -> Boolean = { point ->
            citizenStandable(world, point) && citizenPacketBodyClear(world, point.point(), false) &&
                citizenIdleTerrain(world, point, current.buildings) && citizenControlClear(current, point) &&
                citizenRouteCellAllowed(current, setOf(building.id), point.x, point.z) &&
                audience.activeAt(current.id, current.worldId, point.point(), viewers) &&
                point.location(world).let { destination -> collisions.residentMoveAllowed(actor, destination, destination) &&
                    actors.values.none { other -> other !== actor && other.npc.isValid && other.worldId == current.worldId &&
                        other.npc.location.distanceSquared(destination) < .8 * .8 } }
        }
        val point = if (building.control != null) citizenStorageTarget(current, building, world, safe)
            else citizenRecoveryTarget(current, building.entrance, safe)
        val destination = point?.location(world) ?: return false
        val previous = npc.location
        destination.yaw = previous.yaw
        leisure.stopCamp(actor, "summoned")
        routes.cancelRoute(actor, destination)
        actor.cycle.close()
        actor.plan = nextPlan
        actor.cycle = nextPlan.cycle()
        actor.targets.clear()
        actor.sheltering = false
        actor.shelter = null
        actor.shelterPose = null
        actor.shelterHome = null
        actor.shelterFeet = null
        actor.wander = CitizenWander(actor.workerId)
        actor.footsteps.reset()
        npc.teleport(destination)
        statuses[actor.workerId] = "waiting"
        CivsDiagnostics.event("resident_summoned", "city" to current.id, "worker" to worker.id,
            "building" to buildingId, "distance" to previous.distance(destination), "destination" to point)
        return true
    }

    /** Capacity observations can wake only this exact accepted shipment; delivery still proves actual arrival. */
    internal fun retryCargoDelivery(cityId: UUID, workerId: UUID, shipmentId: UUID): Boolean {
        checkCitizenMainThread()
        val actor = actors[workerId]?.takeIf { it.cityId == cityId && it.npc.isValid } ?: return true
        if (actor.plan.courier?.let { it.carrying && it.cargo.id == shipmentId } != true) return true
        // A completed future may still await the actor drain. Keep its capacity wake until failDelivery has installed the pause.
        if (actor.cycle.phase == CitizenPhase.DELIVERING) return false
        if (actor.cycle.phase == CitizenPhase.PAUSED && actor.cycle.reason == "storage-full") actor.cycle.resume()
        return true
    }

    /** Rechecked by the item receipt owner after waiting for another city commit. */
    internal fun requireStorageArrival(cityId: UUID, workerId: UUID, buildingId: UUID) {
        storageArrival(cityId, workerId, buildingId, null)
    }

    /** A nearby arrival binds the native credit to this building's control barrel. */
    internal fun requireCargoDropoffArrival(cityId: UUID, workerId: UUID, buildingId: UUID, cargo: CivCargo): Boolean =
        storageArrival(cityId, workerId, buildingId, cargo)

    private fun storageArrival(cityId: UUID, workerId: UUID, buildingId: UUID, dropoff: CivCargo?): Boolean {
        checkCitizenMainThread()
        val actor = actors[workerId]?.takeIf { it.cityId == cityId && it.npc.isValid }
            ?: throw CivsRejection("storage-unavailable")
        val city = runtime.cityById(cityId) ?: throw CivsRejection("no-city")
        val building = city.building(buildingId) ?: throw CivsRejection("building-not-found")
        val control = building.control ?: throw CivsRejection("control-missing")
        val entity = actor.npc
        if (actor.traversal != null || entity.world.uid != city.worldId || actor.workerId in pendingHarm ||
            actor.supplyPickup?.buildingId != buildingId &&
                actor.cycle.phase !in setOf(CitizenPhase.PICKING_UP, CitizenPhase.DELIVERING)) throw CivsRejection("route-unreachable")
        if (dropoff != null && (actor.cycle.phase != CitizenPhase.DELIVERING ||
            actor.plan.courier?.let { it.carrying && it.cargo == dropoff && it.destinationBuildingId == buildingId } != true))
            throw CivsRejection("stale-delivery")
        if (citizenAtStorage(entity.world, entity.location.point(), control) && citizenCanReachBlock(entity, control)) return false
        if (dropoff != null && routes.canDropoffAtControl(actor, city, building, entity.location)) return true
        throw CivsRejection("route-unreachable")
    }

    /** Abstract production uses the prepared entrances; item receipts still require their real barrel. */
    internal fun requireAutonomousDelivery(cityId: UUID, workerId: UUID, token: CitizenToken): CitizenPlan {
        checkCitizenMainThread()
        val actor = actors[workerId]?.takeIf { it.cityId == cityId && it.npc.isValid }
            ?: throw CivsRejection("route-unreachable")
        val city = cityProvider().firstOrNull { it.id == cityId } ?: throw CivsRejection("no-city")
        val worker = city.workers.firstOrNull { it.id == workerId } ?: throw CivsRejection("worker-not-found")
        val current = citizenPlan(city, worker) ?: throw CivsRejection("stale-delivery")
        val observed = actor.plan
        val collecting = CivsAutonomousLogistics.staffed(city) && observed.type?.let(CivsRules::resource) != null
        val expected = observed.token.copy(industryRecipe = token.industryRecipe)
        val currentSchedule = current.token.copy(industryRecipe = token.industryRecipe)
        if (city.autonomy?.paused != false || city.inventory != null || city.pendingDeletion != null ||
            currentSchedule != token || expected != token || observed.autonomousWork == null ||
            observed.autonomousWork != worker.assignment?.let(city::building) || !collecting && observed.workplace != current.workplace ||
            observed.storage != current.storage || current.idleReason !in listOf(null, "waiting-reassignment", "waiting-orders", "waiting-inputs"))
            throw CivsRejection("stale-delivery")
        if (closed.get() || actor.sheltering || actor.workerId in pendingHarm ||
            actor.cycle.phase != CitizenPhase.DELIVERING || actor.npc.world.uid != city.worldId ||
            !routes.arrivedAt(actor, city, actor.npc.world, if (collecting) requireNotNull(observed.workplace) else current.storage))
            throw CivsRejection("route-unreachable")
        return observed
    }

    internal fun autonomousVisualWork(cityId: UUID, workerId: UUID): CivWorldWork? {
        checkCitizenMainThread()
        return actors[workerId]?.takeIf { it.cityId == cityId }?.plan?.worldWork?.takeIf { it.autonomousVisual }
    }

    internal fun deliveringWorldWork(cityId: UUID, work: CivWorldWork): Boolean {
        checkCitizenMainThread()
        val actor = actors[work.workerId] ?: return false
        return actor.cityId == cityId && actor.cycle.phase == CitizenPhase.DELIVERING && actor.plan.worldWork == work
    }

    internal fun pendingStockDelivery(cityId: UUID, workerId: UUID): Stock? {
        checkCitizenMainThread()
        return actors[workerId]?.takeIf { it.cityId == cityId }?.plan?.pendingStockDelivery
    }

    /** Saved goods need an actual depot arrival, but never another observed production session. */
    internal fun requirePendingStockDelivery(cityId: UUID, workerId: UUID, token: CitizenToken): CivPendingStockDelivery {
        checkCitizenMainThread()
        val actor = actors[workerId]?.takeIf { it.cityId == cityId && it.npc.isValid }
            ?: throw CivsRejection("route-unreachable")
        val city = cityProvider().firstOrNull { it.id == cityId } ?: throw CivsRejection("no-city")
        val worker = city.workers.firstOrNull { it.id == workerId } ?: throw CivsRejection("worker-not-found")
        val pending = actor.plan.pendingStockDelivery ?: throw CivsRejection("stale-delivery")
        val destination = city.buildings.firstOrNull { CivsRules.isDepot(it) && it.entrance == actor.plan.storage }
            ?: throw CivsRejection("stale-delivery")
        if (city.autonomy?.paused != false || city.inventory != null || city.pendingDeletion != null ||
            actor.plan.token != token || worker.assignment != token.assignmentId || worker.completedCycles != token.completedCycles ||
            worker.nextDeliveryAt != token.nextDeliveryAt || worker.pendingStock != pending || pending == Stock()) throw CivsRejection("stale-delivery")
        if (closed.get() || actor.sheltering || workerId in pendingHarm || actor.cycle.phase != CitizenPhase.DELIVERING ||
            actor.npc.world.uid != city.worldId || !routes.arrivedAt(actor, city, actor.npc.world, actor.plan.storage))
            throw CivsRejection("route-unreachable")
        return CivPendingStockDelivery(pending, destination.id)
    }

    internal fun requireAutonomousObservedSession(cityId: UUID, workerId: UUID) {
        checkCitizenMainThread()
        val actor = actors[workerId]?.takeIf { it.cityId == cityId } ?: throw CivsRejection("route-unreachable")
        val city = cityProvider().firstOrNull { it.id == cityId } ?: throw CivsRejection("no-city")
        val worker = city.workers.firstOrNull { it.id == workerId } ?: throw CivsRejection("worker-not-found")
        val session = actor.autonomousVisualSession ?: throw CivsRejection("work-not-observed")
        if (session.token != actor.plan.token || session.building != worker.assignment?.let(city::building) ||
            session.token.completedCycles != worker.completedCycles || session.token.nextDeliveryAt != worker.nextDeliveryAt ||
            !session.ready) throw CivsRejection("work-not-observed")
    }

    internal fun acceptedIndustryWork(city: Settlement, worker: CivWorker): CivIndustryWork? {
        checkCitizenMainThread()
        val actor = actors[worker.id]?.takeIf { it.cityId == city.id } ?: return null
        val token = actor.plan.token
        return actor.plan.industryWork?.takeIf { token.assignmentId == worker.assignment && token.completedCycles == worker.completedCycles &&
            token.nextDeliveryAt == worker.nextDeliveryAt && it.building == worker.assignment?.let(city::building) }
    }

    /** Research/new native recipes must match the very session observed by this actor before any receipt. */
    internal fun requireSelectedWorkDelivery(cityId: UUID, workerId: UUID, token: CitizenToken, craftJob: CivCraftJob? = null) {
        checkCitizenMainThread()
        val city = cityProvider().firstOrNull { it.id == cityId } ?: throw CivsRejection("no-city")
        val worker = city.workers.firstOrNull { it.id == workerId } ?: throw CivsRejection("worker-not-found")
        val actor = actors[workerId]?.takeIf { it.cityId == cityId && it.npc.isValid } ?: throw CivsRejection("route-unreachable")
        val base = citizenPlan(city, worker) ?: throw CivsRejection("stale-delivery")
        if (craftJob != null && !CivsCarpentry.valid(city, worker, craftJob)) throw CivsRejection("stale-delivery")
        val current = if (craftJob == null) base else base.copy(token = base.token.copy(craftJobId = craftJob.id))
        val station = actor.plan.workstation
        val indoorWork = station != null && station.standing == actor.plan.workplace && !actor.plan.completeAtWorkplace &&
            current.type in CivsWorkstations.TYPES && actor.plan.type == current.type &&
            worker.assignment?.let(city::building)?.let { CivsWorkstations.valid(city, it, actor.npc.world, station) } == true
        if (current.token != token || actor.plan.token != token || current.idleReason != null ||
            !indoorWork && actor.plan.workplace != current.workplace || actor.plan.storage != current.storage ||
            actor.sheltering || workerId in pendingHarm || closed.get()) throw CivsRejection("stale-delivery")
        requireStorageArrival(cityId, workerId, requireNotNull(token.assignmentId))
    }

    /** The receipt owner rechecks the same real block after an asynchronous city wait. */
    internal fun requireWorldWorkArrival(cityId: UUID, workerId: UUID, work: CivWorldWork) {
        checkCitizenMainThread()
        val actor = actors[workerId]?.takeIf { it.cityId == cityId && it.npc.isValid }
            ?: throw CivsRejection("route-unreachable")
        val city = cityProvider().firstOrNull { it.id == cityId } ?: throw CivsRejection("no-city")
        val worker = city.workers.firstOrNull { it.id == workerId } ?: throw CivsRejection("worker-not-found")
        if (closed.get() || actor.sheltering || actor.workerId in pendingHarm ||
            actor.cycle.phase != CitizenPhase.DELIVERING || actor.plan.worldWork != work ||
            work.workerId != workerId || worker.assignment != work.buildingId ||
            worker.completedCycles != work.cycle || actor.npc.world.uid != city.worldId ||
            !routes.canWorkFrom(actor, work)) throw CivsRejection("route-unreachable")
    }

    internal fun validateTavernPickup(cityId: UUID, keeperId: UUID, guestId: UUID, buildingId: UUID, material: String,
        expectedTicket: UUID? = null) = life.validateTavernPickup(cityId, keeperId, guestId, buildingId, material, expectedTicket)

    internal fun validateTavernDelivery(cityId: UUID, proof: CivTavernDelivery) = life.validateTavernDelivery(cityId, proof)

    internal fun validateResidentMeal(cityId: UUID, plan: CivResidentMeal) = life.validateResidentMeal(cityId, plan)

    internal fun validateResidentLesson(cityId: UUID, proof: CivResidentLessonProof) = life.validateResidentLesson(cityId, proof)

    internal fun validateResidentRest(cityId: UUID, workerId: UUID) = life.validateResidentRest(cityId, workerId)

    internal fun terrainChanged(worldId: UUID, positions: Collection<CivPosition>) {
        checkCitizenMainThread()
        if (closed.get()) return
        positions.forEach { invalidateTerrain(worldId, it) }
    }
    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        leisure.releaseUnseen(audience.pruneViewers(event.player.uniqueId))
        leisure.nap.releaseUnseen(event.player.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onWorldChange(event: PlayerChangedWorldEvent) = leisure.releaseUnseen(audience.pruneViewers())

    private fun invalidateCampfire(block: org.bukkit.block.Block) {
        if (block.type == Material.CAMPFIRE || block.type == Material.SOUL_CAMPFIRE)
            campfires.invalidate(block.world.uid, block.x shr 4, block.z shr 4)
    }

    private fun invalidatePath(block: org.bukkit.block.Block) {
        val world = block.world.uid
        val point = CivPosition(block.x, block.y, block.z)
        paths.invalidateBlock(world, point)
        invalidateEdit(world, point)
    }

    // Physics notifications, random ticks and routine work must refresh movement and jobs immediately.
    // Only explicit edits wake a failed site search early. Its normal retry still covers ambient changes.
    private fun invalidateEdit(block: org.bukkit.block.Block) =
        invalidateEdit(block.world.uid, CivPosition(block.x, block.y, block.z))

    private fun invalidateEdit(world: UUID, point: CivPosition) {
        invalidateTerrain(world, point)
        siteTerrainEdited(world, point)
    }

    private fun invalidateTerrain(block: org.bukkit.block.Block) =
        invalidateTerrain(block.world.uid, CivPosition(block.x, block.y, block.z))

    private fun invalidateTerrain(world: UUID, point: CivPosition) {
        navigation.changed(world, point)
        worksiteTerrainChanged(world, point)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCampfirePlace(event: BlockPlaceEvent) {
        invalidateCampfire(event.blockPlaced)
        // Trails' unchanged BlockPlaceEvent is a protection probe, not a new obstacle.
        if (event.blockPlaced.blockData != event.blockReplacedState.blockData) invalidatePath(event.blockPlaced)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCampfireBreak(event: BlockBreakEvent) {
        invalidateCampfire(event.block)
        invalidatePath(event.block)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBucketFill(event: org.bukkit.event.player.PlayerBucketFillEvent) = invalidateEdit(event.block)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBucketEmpty(event: org.bukkit.event.player.PlayerBucketEmptyEvent) = invalidateEdit(event.block)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCampfireIgnite(event: BlockIgniteEvent) = invalidateCampfire(event.block)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCampfireInteract(event: PlayerInteractEvent) {
        event.clickedBlock?.let { invalidateCampfire(it); invalidateTerrain(it) }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainGrowth(event: org.bukkit.event.block.BlockGrowEvent) = invalidateTerrain(event.block)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainForm(event: org.bukkit.event.block.BlockFormEvent) = invalidateTerrain(event.block)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainSpread(event: org.bukkit.event.block.BlockSpreadEvent) = invalidateTerrain(event.block)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainDecay(event: org.bukkit.event.block.LeavesDecayEvent) = invalidateTerrain(event.block)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainBurn(event: org.bukkit.event.block.BlockBurnEvent) = invalidateEdit(event.block)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainPhysics(event: org.bukkit.event.block.BlockPhysicsEvent) = invalidateTerrain(event.block)
    @EventHandler(priority = EventPriority.MONITOR)
    fun onTerrainRedstone(event: org.bukkit.event.block.BlockRedstoneEvent) {
        if (event.oldCurrent != event.newCurrent) invalidateTerrain(event.block)
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainBlockExplosion(event: org.bukkit.event.block.BlockExplodeEvent) {
        event.blockList().forEach(::invalidateEdit)
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainEntityExplosion(event: org.bukkit.event.entity.EntityExplodeEvent) {
        event.blockList().forEach(::invalidateEdit)
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainFade(event: org.bukkit.event.block.BlockFadeEvent) = invalidateTerrain(event.block)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainFlow(event: org.bukkit.event.block.BlockFromToEvent) = invalidateTerrain(event.toBlock)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainFluid(event: org.bukkit.event.block.FluidLevelChangeEvent) = invalidateTerrain(event.block)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainEntity(event: org.bukkit.event.entity.EntityChangeBlockEvent) = invalidateTerrain(event.block)
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainTree(event: org.bukkit.event.world.StructureGrowEvent) {
        event.blocks.forEach { invalidateEdit(it.world.uid, CivPosition(it.x, it.y, it.z)) }
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFertilize(event: org.bukkit.event.block.BlockFertilizeEvent) {
        event.blocks.forEach { invalidateEdit(it.world.uid, CivPosition(it.x, it.y, it.z)) }
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainPiston(event: org.bukkit.event.block.BlockPistonExtendEvent) {
        invalidateEdit(event.block)
        invalidateEdit(event.block.getRelative(event.direction))
        event.blocks.forEach { invalidateEdit(it); invalidateEdit(it.getRelative(event.direction)) }
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onTerrainPistonRetract(event: org.bukkit.event.block.BlockPistonRetractEvent) {
        invalidateEdit(event.block)
        // Paper's empty retract event reports facing; populated events report movement.
        val facing = (event.block.blockData as? org.bukkit.block.data.Directional)?.facing ?: event.direction
        invalidateEdit(event.block.getRelative(facing))
        event.blocks.forEach { invalidateEdit(it); invalidateEdit(it.getRelative(event.direction)) }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onWorldUnload(event: WorldUnloadEvent) {
        runtime.navigationChunks?.invalidate(event.world)
        campfires.removeWorld(event.world.uid)
        paths.removeWorld(event.world.uid)
        navigation.removeWorld(event.world.uid)
        worksiteWorldUnloaded(event.world.uid)
        actors.values.toList().filter { it.worldId == event.world.uid }.forEach { remove(it, "world-unloaded") }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkLoad(event: ChunkLoadEvent) {
        runtime.navigationChunks?.invalidate(event.world)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onChunkUnload(event: ChunkUnloadEvent) {
        runtime.navigationChunks?.invalidate(event.world)
        campfires.invalidate(event.world.uid, event.chunk.x, event.chunk.z)
        paths.invalidateChunk(event.world.uid, event.chunk.x, event.chunk.z)
        navigation.removeChunk(event.world.uid, event.chunk.x, event.chunk.z)
        worksiteChunkUnloaded(event.world.uid, event.chunk.x, event.chunk.z)
        actors.values.toList().filter { actor ->
            actor.worldId == event.world.uid && (actor.route?.demandChunks?.contains(event.chunk.x, event.chunk.z) == true ||
                actor.plan.storage.inChunk(event.chunk.x, event.chunk.z) ||
                actor.plan.workplace?.inChunk(event.chunk.x, event.chunk.z) == true ||
                actor.npc.isValid && actor.npc.location.let { it.blockX shr 4 == event.chunk.x && it.blockZ shr 4 == event.chunk.z })
        }.forEach { remove(it, "chunk-unloaded") }
    }

    private fun remove(actor: CitizenActor, reason: String) {
        runtime.traversal.clear(actor)
        actor.pendingChunkTarget = null
        leisure.nap.stop(actor, restoreStanding = false)
        couriers.releaseCourierSource(actor, runtime.residentObservedAt)
        runCatching { life.stopMeal(actor) }.onFailure { runtime.logFailure(actor, "stop-meal", it) }
        actors.remove(actor.workerId)
        forgetUpdate(actor.workerId)
        life.cancel(actor)
        logistics.cancel(actor)
        actor.cycle.close()
        runCatching { leisure.stopCamp(actor, reason); routes.cancelRoute(actor) }.onFailure { runtime.logFailure(actor, "cancel", it) }
        runCatching { threats.remove(actor.workerId) }.onFailure { runtime.logFailure(actor, "threat-retirement", it) }
        runCatching { actor.npc.remove() }.onFailure { runtime.logFailure(actor, "destroy", it) }
        statuses[actor.workerId] = reason
        CivsDiagnostics.event("citizen_retired", "city" to actor.cityId, "worker" to actor.workerId, "reason" to reason)
    }

    /** Terminal cleanup includes the actor's admitted client IDs, even if an observer cancels its copy. */
    fun closeAsync(): CompletableFuture<Void> {
        checkCitizenMainThread()
        retirement?.let { return it.copy() }
        val result = CompletableFuture<Void>()
        retirement = result
        closed.set(true)
        campfires.clear()
        voices.clear()
        navigation.clear()
        if (ownsNavigationTasks) residentTasks.close()
        paths.clear()
        val failure = runCatching { threats.close() }.exceptionOrNull()
        HandlerList.unregisterAll(this)
        packets.onInteract = null
        for (actor in actors.values) {
            runtime.traversal.clear(actor)
            leisure.nap.stop(actor, restoreStanding = false)
            runCatching { life.stopMeal(actor) }.onFailure { runtime.logFailure(actor, "stop-meal", it) }
            actor.cycle.close(); actor.route?.motion?.cancel(); actor.route?.previousMotion?.cancel()
        }
        actors.clear()
        residentUpdates.clear()
        residentGroups.forEach { it.clear() }
        observations.clearReadFrame()
        standaloneFrames.clear()
        combat.clear()
        life.close()
        shelter.close()
        logistics.close()
        pendingHarm.clear()
        admission.clear()
        workRuntime.clear()
        statuses.clear()
        val packetRetirement = try { packets.closeAsync() }
            catch (error: Throwable) { CompletableFuture.failedFuture<Void>(error) }
        CompletableFuture.allOf(packetRetirement, navigation.drained()).whenComplete { _, error ->
            val terminal = failure ?: error
            if (failure != null && error != null && failure !== error) failure.addSuppressed(error)
            if (terminal == null) result.complete(null) else result.completeExceptionally(terminal)
        }
        return result.copy()
    }

    override fun close() { closeAsync() }

    internal fun nudgeResident(npc: PacketPlayerNpc, impulse: Vector): Boolean = collisions.nudgeResident(npc, impulse)

    internal fun prepareNavigation(cities: Collection<Settlement>, active: (UUID) -> Boolean) =
        navigation.prepareNavigation(cities, active)

    fun activateNavigating() {
        advanceNavigationFrame()
    }

    internal fun advanceNavigationFrame() = motion.activateNavigating()

    internal fun courierSources(cityId: UUID, courierId: UUID): Map<UUID, CivPosition> = couriers.courierSources(cityId, courierId)

    internal fun courierPosition(cityId: UUID, workerId: UUID): CivPosition? = couriers.courierPosition(cityId, workerId)

    internal fun courierUnavailable(cityId: UUID, workerId: UUID): Boolean = couriers.courierUnavailable(cityId, workerId)

    internal fun armNavigationDebug(city: UUID, worker: UUID, cycle: Long, goal: CivPosition,
        save: (CitizenNavigationDebugFrame) -> CompletableFuture<Map<String, Any?>>): CitizenNavigationDebugArm =
        routes.armNavigationDebug(city, worker, cycle, goal, save)

    internal var supplyActivityChanged: (UUID) -> Unit = {}
    internal fun residentReadFrame(): CivResidentReadFrame = observations.readFrame()

    internal fun courierSupplySources(cityId: UUID, retainedSources: Set<UUID> = emptySet()): Map<UUID, CivPosition> = couriers.courierSupplySources(cityId, retainedSources)

    internal fun courierSourceCurrent(cityId: UUID, cargo: CivCargo): Boolean = couriers.courierSourceCurrent(cityId, cargo)

    internal fun requireCargoPickupArrival(cityId: UUID, workerId: UUID, cargo: CivCargo) = couriers.requireCargoPickupArrival(cityId, workerId, cargo)

    internal fun constructionReady(cityId: UUID, orderId: UUID): Boolean = workRuntime.constructionReady(cityId, orderId)

    internal fun requireConstructionArrival(cityId: UUID, workerId: UUID, orderId: UUID) = workRuntime.requireConstructionArrival(cityId, workerId, orderId)

    internal fun constructionPlaced(cityId: UUID, orderId: UUID, position: CivPosition, material: Material) = workRuntime.constructionPlaced(cityId, orderId, position, material)

    internal fun damage(workerId: UUID, amount: Double) = combat.damage(workerId, amount)

    fun reconcileResidents() = combat.reconcileResidents()

    fun status(workerId: UUID): String = observations.status(workerId)

    internal fun observedStatus(city: Settlement, worker: CivWorker): String? = observations.observedStatus(city, worker)

    fun statusInputs(workerId: UUID): List<String> = observations.statusInputs(workerId)

    fun activeCount(): Int = observations.activeCount()

    internal fun debug(cityId: UUID?, workerId: UUID?): Map<String, Any?> =
        observations.debug(cityId, workerId) + ("road_travel" to paths.roadTravel(cityId))

    internal fun debugSharedRoutes(cityId: UUID?): Map<String, Any> = navigation.debugSharedRoutes(cityId)

    internal fun awakeResidentIds(cityId: UUID): Set<UUID> = observations.awakeResidentIds(cityId)

    internal fun workingResidentIds(cityId: UUID): Set<UUID> = observations.workingResidentIds(cityId)

    internal fun canReassign(cityId: UUID, workerId: UUID): Boolean = observations.canReassign(cityId, workerId)
    internal fun availableForRoad(city: Settlement, workerId: UUID): Boolean =
        observations.canReassign(city.id, workerId, city.construction?.id)

    fun workplaceSnapshots(): List<CivsWorkplaceSnapshot> = observations.workplaceSnapshots()
    internal fun visibleWorkplaceSnapshots(viewers: List<CitizenViewer>) = observations.workplaceSnapshots(viewers)

    fun hologramSnapshots(): List<CivsNpcHologramSnapshot> = observations.hologramSnapshots()
    internal fun visibleHologramSnapshots(viewers: List<CitizenViewer>) = observations.hologramSnapshots(viewers)

    fun sceneEntityInformation(text: CivsText, bounds: ArcSceneBounds, entityIds: Set<String>, limit: Int): List<ArcSceneEntityInfo> = observations.sceneEntityInformation(text, bounds, entityIds, limit)

}

private fun CivPosition.inChunk(x: Int, z: Int) = this.x shr 4 == x && this.z shr 4 == z
