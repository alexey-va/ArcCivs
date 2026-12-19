package ru.arc.civs

import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.ServicePriority
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.observability.RuntimeHealthContribution
import ru.arc.observability.RuntimeHealthState
import ru.arc.paper.api.ArcBlockProtectionService
import ru.arc.paper.network.BackendTransfer
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.logging.Level

/** Main-thread authority over small immutable city records; all IO goes through the Core executor. */
class CivsService(
    private val plugin: Plugin,
    private val tasks: LifecycleTaskScope,
    private val settings: CivsSettings,
    private val store: CivsStore,
    private val blueprints: CivsBlueprints,
    private val executor: Executor,
    worldAdapter: CivsWorld? = null,
    previewRenderer: CivsPreviewRenderer? = null,
    citizenRuntime: CivsCitizens? = null,
    nativeWork: ru.arc.core.BudgetedTaskQueue? = null,
    private val backendTransfer: BackendTransfer? = null,
    onCitizensCreated: (CivsCitizens) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    boundaryRenderer: CivsBoundaryRenderer? = null,
    storageAdapter: CivsStorage? = null,
    private val offlinePlayerData: ru.arc.paper.player.PaperOfflinePlayerData? = null,
    supplyExecutor: Executor? = null,
    private val residentFoods: CivsResidentFoods = CivsResidentFoods.BREAD_ONLY,
    planningExecutor: Executor = executor,
    private val labBackend: Boolean = false,
) : CivsUiHost, Listener, AutoCloseable {
    private var cities = linkedMapOf<UUID, Settlement>()
    private val labGrowth = CivsLabGrowth(clock)
    private val busy = mutableSetOf<UUID>()
    private val cityAvailability = linkedMapOf<UUID, ArrayDeque<CompletableFuture<Unit>>>()
    private val unhealthy = mutableSetOf<UUID>()
    private val completions = mutableSetOf<CompletableFuture<*>>()
    private val lastInjury = mutableMapOf<UUID, CivDeathContext>()
    private val quarryStockWarnings = mutableSetOf<UUID>()
    private var initialized = false
    private var closed = false
    private var citizenDrain = CompletableFuture.completedFuture<Void>(null)
    private var planBoardDrain = CompletableFuture.completedFuture<Void>(null)
    private var loading = false
    private var loadFailure: String? = null
    private var geometryGeneration = 0L
    private val records = CivsCityRecords({ cities }, busy, unhealthy, { closed }, { loading },
        { loadFailure }, { geometryGeneration }, { completions.size })
    private val villageTravel = CivsVillageTravel(plugin, tasks, records, ::ready)
    private val world = worldAdapter ?: CivsWorld(plugin, tasks, navigationSettings = settings.navigation,
        nativeWork = nativeWork) { cities.values }
    private val workstations = CivsWorkstations(blueprints::workstations, plugin.logger)
    private val roadMaintenance = CivsRoadMaintenance(world,
        registerSurface = { cityId, position -> footTraffic.registerSurface(cityId, position) },
        paymentPossible = ::roadUpkeepPaymentPossible, constructionSite = { city, order -> construction.site(city, order) },
        planningBuildingStock = ::planningBuildingStock, clock = clock)
    private val layoutDebug = CivsLayoutDebug(plugin.dataFolder.toPath(), tasks, executor, { id ->
        store.loadPlan(id).whenComplete { _, failure ->
            if (failure != null) plugin.logger.log(Level.WARNING, "ArcCivs layout export could not read plan=$id", failure)
        }
    }, clock, blueprints::fortification)
    private val autonomousPlacement = CivsAutonomousPlacement(blueprints, world, planningExecutor, { city -> cityPlans.loadAutonomousAccess(city) },
        store::saveSchematic, store::deleteSchematic, plugin.server.unsafe.dataVersion)
    private val autonomousDevelopment = CivsAutonomousDevelopment(plugin, tasks, world, blueprints,
        autonomousPlacement, executor, { cities }, busy, unhealthy, { construction.isPlacing(it) }, ::ready, { closed },
        { city -> cityPlans.loadAutonomousPlans(city) }, ::settlementActive, { id, action -> afterCityAvailable(id, action) },
        { id, transform -> mutate(id, transform = transform) },
        { id, transform -> afterCityAvailable(id) { mutate(id, transform = transform) } },
        { city, design, reservedPlot -> admitRoadDevelopment(city, reservedPlot = reservedPlot) {
            buildingRequests.commitAutonomousDesign(city, design)
        } }, { construction.pulse() }, clock,
        developmentFinished = roadMaintenance::developmentFinished,
        storagePriority = ::storagePriority,
        developmentAdmission = roadMaintenance::admitDevelopment,
        planningAdmission = { city, reservedPlot ->
            !inventoryJournal.pending(city.id) && roadMaintenance.admitPlanning(city, reservedPlot != null, reservedPlot) {
                citizens.canReassign(city.id, it)
            }
        },
        acceleratedCity = { labGrowth.cityId()?.let(cities::get)?.takeIf(::labGrowthActive)?.id })
    private val physics = CivsPhysics(plugin, tasks)
    private val controlCleanup = CivsControlCleanup(plugin) { owner, block -> world.canModify(owner, block) }
    private val boundary = boundaryRenderer ?: CivsBoundaryRenderer(plugin, tasks, nativeWork)
    private val storage: CivsStorage = (storageAdapter ?: CivsStorage(plugin)).also {
        it.beginReceiptBootstrap()
        it.validateUpkeepNative = ::validateUpkeepNative
        it.validateMineNative = ::validateMineNative
        it.validateMineOpeningNative = { tx -> mineMaintenance.validateNative(tx) }
        it.validateAuthoredVegetationNative = { tx -> authoredVegetationRepair.validateNative(tx) }
        it.validatePlatformEdgeNative = { tx, fresh -> platformEdgeMaintenance.validateNative(tx, fresh) }
        it.validateGateRefitNative = { tx -> gateMaintenance.validateNative(tx) }
        it.validateWarehouseRefitNative = { tx -> warehouseMaintenance.validateNative(tx) }
    }
    private val renderer = previewRenderer ?: CivsPreviewRenderer(plugin, tasks, nativeWork)
    private val planBoardSnapshots = CivsPlanBoardSnapshots(tasks, executor, { id ->
        if (ready()) cities[id]?.takeUnless { id in unhealthy || it.pendingDeletion != null } else null
    }, { city -> cityPlans.loadPlanBoardPlans(city) })
    private val planBoards = CivsPlanBoardRenderer(plugin, tasks, nativeWork, executor, planBoardSnapshots::snapshot)
    private val protection = CivsProtection(cities = { cities.values.toList() }, available = { ready() }, protectedWorlds = settings.worlds,
        worldLocked = storage::isWorldLocked, forestryPath = { worldId, x, z ->
            cityPlans.forestryPath(worldId, x, z)
        }, citizenCollision = { worldId, point -> citizens.growthBlocked(worldId, point) })
    private val sharedProtection = object : ArcBlockProtectionService {
        override fun isProtected(worldId: UUID, x: Int, y: Int, z: Int): Boolean =
            protection.isProtected(worldId, x, y, z)

        override fun permitsSchematicMutation(owner: String, worldId: UUID, x: Int, y: Int, z: Int): Boolean {
            if (!Bukkit.isPrimaryThread()) return false
            if (owner != "arccivs-construction") return !isProtected(worldId, x, y, z)
            return construction.permitsSchematicMutation(worldId, x, y, z)
        }
    }
    lateinit var ui: CivsUi
    internal var corpseLocation: (UUID, UUID, Long) -> org.bukkit.Location? = { _, _, _ -> null }
    private val footTraffic = CivsFootTraffic(plugin) { if (ready()) cities.values.filter { it.id !in unhealthy } else emptyList() }
    private val worksites = CivsWorksites(plugin, world, ::planningBuildingStock,
        storage::isWorldLocked, { it in unhealthy },
        { cityPlans.forestryRoute(it.id) }, settings = settings.worksites,
        initialMineBlock = { city, building, point, before -> cityPlans.initialMineBlock(city, building, point, before) },
        writePending = { it in busy })
    private val chunkLoading = CivsChunkLoading(plugin, settings.maximumLoadedChunks,
        permissions = CivsChunkPermissions(plugin, clock), clock = clock).also { storage.collectedChunkLease = it::retainLoaded }
    private val testingPermissions = CivsChunkPermissions(plugin, clock, CIVS_TESTING_PERMISSION)
    private val controlInstallations = CivsControlInstallations(plugin, world, storage, chunkLoading, { cities },
        busy, unhealthy, ::ready) { id, transform -> mutate(id, transform = transform) }
    private val citizens: CivsCitizens = (citizenRuntime ?: CivsCitizens(plugin, ::residentSettlements,
        ::deliver, { player, cityId, workerId ->
            if (cities[cityId]?.autonomy != null && player.hasPermission("arccivs.admin")) ui.openWorker(player, cityId, workerId)
            else if (city(player)?.id == cityId) ui.openWorker(player, cityId, workerId)
        }, finishResidentMeal = { cityId, meal -> residentLife.finishMeal(cityId, meal) },
        deliverTavernMeal = ::deliverTavernMeal,
        finishResidentLesson = { cityId, proof -> residentLife.finishLesson(cityId, proof) },
        finishResidentRest = { cityId, workerId, minute -> residentLife.finishRest(cityId, workerId, minute) },
        maxActive = settings.maximumNpcs, viewerRange = settings.viewerRange, hurt = ::hurtResident,
        surfaceSpeed = footTraffic, workPlan = { city, worker -> roadMaintenance.plan(city, worker) ?: worksites.plan(city, worker) },
        workIdleReason = worksites::idleReason, courierPlan = ::courierPlan, pickupCargo = ::pickupCargo, dropoffCargo = ::dropoffCargo,
        doorBlocked = { worldId, point -> !ready() || storage.isWorldLocked(worldId, point) },
        productionReady = ::productionReady, workInputsReady = ::workInputsReady, workStatusInputs = ::workStatusInputs,
        workstation = workstations::select,
        sleepingFloors = blueprints::sleepingFloors,
        cityById = ::residentCity,
        backgroundActive = chunkLoading::active,
        backgroundHydrating = chunkLoading::hydrating,
        navigationTasks = tasks, navigationWork = nativeWork, navigationSettings = settings.navigation,
        courierFailed = { cityId, workerId, cargo ->
            if (supply.plan(cityId, workerId)?.cargo == cargo) supply.release(cityId, workerId, failed = true)
        },
        workPositionFailed = { city, worker, work, temporary ->
            if (work.upkeep != null) roadMaintenance.rejectStanding(city, worker, work, temporary)
            else worksites.rejectStanding(city, worker, work, temporary)
        },
        residentSupplySource = ::residentSupplySource,
        prepareSupplies = { c, w, b -> residentSupplies.prepareResidentSupplies(c, w, b) },
        builderSuppliesDue = ::builderSuppliesDue,
        residentFoodSource = { city, worker -> residentSupplies.citizensFeetForFood(worker.id)?.let {
            storage.residentFoodSource(city, worker, it)
        } },
        tavernFoodSource = { city, worker -> residentSupplies.citizensFeetForFood(worker.id)?.let {
            storage.residentFoodSource(city, worker, it, tavernService = true)
        } },
        pickupResidentFood = ::pickupResidentFood,
        residentFoods = residentFoods,
        craftPlan = ::craftPlan,
        craftDelivery = { cityId, workerId, assignment, cycle, nextAt, jobId, at ->
            residentSupplies.deliverCraft(cityId, workerId, assignment, cycle, nextAt, jobId, at)
        },
        craftSupplies = { c, w, b, job -> residentSupplies.prepareResidentSupplies(c, w, b, job) },
        constructionFocus = { cityId, orderId -> construction.focus(cityId, orderId) },
        constructionSite = { cityId, orderId -> construction.site(cityId, orderId) },
        collectionAvailable = ::collectionAvailable, collectionHome = ::collectedHome,
        pickupGround = ::pickupGround, depositCollected = ::depositCollected,
        immortalResidents = { id -> cities[id]?.let(::immortalResidents) == true },
        acceleratedWork = ::labGrowthActive,
        labCourierRecoveryAllowed = { city, worker, trip, points ->
            labBackend && ready() && city.id !in unhealthy && courierPlan(city, worker) == trip &&
                plugin.server.getWorld(city.worldId)?.takeIf { it.name == "arccivs_lab" && it.name in settings.worlds }?.let { native ->
                    points.all { point ->
                        point.y in native.minHeight until native.maxHeight && city.contains(point.x, point.z) &&
                            !storage.isWorldLocked(city.worldId, point) && citizenChunkReady(native, point.x shr 4, point.z shr 4) &&
                            native.getBlockAt(point.x, point.y, point.z).let { block ->
                                native.worldBorder.isInside(block.location) && world.canModify(city.owner, block)
                            }
                    }
                } == true
        }, foodRecoveryAllowed = ::residentRecoveryPointAllowed,
        nightShelterRecoveryAllowed = ::residentRecoveryPointAllowed)).also(onCitizensCreated)
    @Volatile private var health = RuntimeHealthContribution(state = RuntimeHealthState.STARTING)
    private val supply = CivsSupplyDispatcher(tasks, nativeWork,
        { cityId, retained -> cargoRequests.captureSupply(cityId, retained) },
        { snapshot, plans -> cargoRequests.validateSupply(snapshot, plans) }, supplyExecutor, clock,
        validateProduction = { snapshot -> cargoRequests.validateProduction(snapshot) },
        onSupplyAccepted = { snapshot -> residentSupplies.issueGarrisonStock(snapshot) })

    private val construction: CivsConstructionRuntime = CivsConstructionRuntime(plugin, tasks, world,
        blueprints, store, executor, physics, storage, citizens, footTraffic, { cities }, busy, unhealthy,
        ::ready, { closed }, ::settlementActive,
        { id, action -> afterCityAvailable(id, action) }, { id, transform -> mutate(id, transform = transform) },
        { city, building -> buildingRequests.activateBuilding(city, building, selectedQueuedBuilding = building.id) },
        { city, order, required -> buildingRequests.payBatch(city, order, required) }, ::updateHealth, clock,
        handoffHallControl = { city, order -> controlRelocations.handoffHall(city, order) },
        acceleratedPlacement = ::labGrowthActive, returnCompletedStorage = ::returnCompletedStorage, admitQueued = ::admitQueuedConstruction,
        stageBatch = { id, progress ->
            val city = mutationSource(id, allowDeletion = false)
            commitMutation(id) { store.stageBatch(city, progress) }
        }, onMushroomCut = { id -> vegetation.mushroomCut(id) })

    private fun verifyRoadReceipt(tx: CivInventoryTransaction, replay: Boolean): CompletableFuture<Unit> {
        val source = cityPlans.verifyHallCaptures(tx, replay)
        return if (tx.upkeep?.work?.upkeep?.waitingBatch == null) source
        else source.thenCombine(construction.verifyRoadSite(tx)) { _, _ -> Unit }
    }

    private val inventoryJournal: CivsInventoryJournal = CivsInventoryJournal(plugin, tasks, store, storage, { cities }, busy,
        unhealthy, { closed }, { city -> publish(city) }, { id, transform -> mutate(id, transform = transform) },
        ::track, { tx -> cargoRequests.validateNativeCollected(tx) }, ::resurrectionRejection, ::requestResurrectionAdmission,
        ::inventoryRetired, ::updateHealth, clock,
        verifyGateCaptures = { tx -> gateMaintenance.verifyCaptures(tx) },
        verifyHallCaptures = { tx -> verifyRoadReceipt(tx, replay = false) },
        replayHallCaptures = { tx -> verifyRoadReceipt(tx, replay = true) },
        verifyWarehouseCaptures = { tx -> warehouseMaintenance.verifyCaptures(tx) },
        requireBufferedPickupArrival = citizens::requireStorageArrival,
        verifyAuthoredVegetationSource = { tx -> authoredVegetationRepair.verifySource(tx) },
        verifyPlatformEdgeSource = { tx -> platformEdgeMaintenance.verifySource(tx) })

    private val gateMaintenance: CivsGateMaintenance = CivsGateMaintenance(plugin, this, records, tasks, executor, store, blueprints,
        world, storage, inventoryJournal, { city -> cityPlans.loadAutonomousPlans(city) }, construction::isPlacing,
        citizens::growthBlocked)

    private val warehouseMaintenance: CivsWarehouseMaintenance = CivsWarehouseMaintenance(plugin, this, records, tasks, executor, store, blueprints,
        world, storage, inventoryJournal, { city -> cityPlans.loadAutonomousPlans(city) }, construction::isPlacing,
        citizens::growthBlocked)

    private val mineMaintenance = CivsMineMaintenance(this, records, tasks, world, storage, inventoryJournal,
        { city, building, point, before -> cityPlans.initialMineBlock(city, building, point, before) },
        construction::isPlacing, citizens::growthBlocked)

    private val authoredVegetationRepair = CivsAuthoredVegetationRepair(this, records, tasks,
        blueprints::authoredVegetationRepair, world, storage, inventoryJournal, construction::isPlacing, citizens::growthBlocked)

    private val platformEdgeMaintenance = CivsPlatformEdgeMaintenance(this, records, tasks, executor, store,
        world, storage, inventoryJournal, construction::isPlacing, citizens::growthBlocked)

    private val vegetation = CivsVillageVegetation(plugin, tasks, planningExecutor,
        { city -> cityPlans.loadVegetationPlans(city) },
        { id -> cities[id]?.takeUnless { closed || id in unhealthy } },
        { city, block -> world.canModify(city.owner, block, Material.AIR) }, storage::isWorldLocked,
        citizens::growthBlocked, citizens::terrainChanged, clock, nativeWork = nativeWork)

    private val storageRelocations = CivsStorageRelocations(
        tasks, store, storage, inventoryJournal, records, checkMain = ::checkMain, ready = ::ready,
        reserveCity = ::reserveCity, releaseCity = ::releaseCity, track = ::track)

    private val controlRelocations = CivsControlRelocations(plugin, tasks, world, storage, controlInstallations,
        blueprints::interiorControls, { cities.values }, { city -> ready() && city.id !in busy && city.id !in unhealthy &&
            !inventoryJournal.pending(city.id) && settlementActive(city) }, storageRelocations::relocateControlStorage,
        { id, transform -> afterCityAvailable(id) { mutate(id, transform = transform) } }, clock,
        blocked = citizens::growthBlocked)

    private val workerCommits = CivsWorkerCommits(this, tasks, storage, worksites, citizens, world,
        physics, inventoryJournal, roadMaintenance, construction, blueprints, { cities })

    private val residentManagement = CivsResidentManagement(this, storage, worksites, citizens)

    private val forestryLeafLoot = CivsForestryLeafLoot({ cities }, ::ready, { city, point -> storage.foodCanModify(city, point) },
        { cityId -> cargoRequests.collectionAvailable(cityId) }, { cityId, workerId, entities -> cargoRequests.collectForestryLeafLoot(cityId, workerId, entities) })

    private val residentLife = CivsResidentLifeRuntime(plugin, tasks, citizens, chunkLoading, settings.viewerRange,
        { cities }, busy, unhealthy, ::settlementActive,
        { id, action -> afterCityAvailable(id, action) }, { id, action -> afterCityAvailable(id, action) },
        { id, transform -> mutateCity(id, allowDeletion = false, buffered = true, transform = transform) }, clock, residentFoods,
        maintenanceAssignment = roadMaintenance::maintenanceAssignment,
        maintenanceHeld = roadMaintenance::holdsAssignment,
        provisionStaffing = { city -> cargoRequests.provisionStaffing(city) })

    private val placement: CivsPlacementSession
    private val buildingRequests: CivsBuildingRequests
    private val residentSupplies: CivsResidentSupplies
    private val cargoRequests: CivsCargoRequests
    private val storageActions: CivsStorageActions
    private val deletion: CivsDeletionRequests
    private val diagnostics: CivsCityDiagnostics
    private val membership: CivsCityMembership
    private val cityResearch: CivsCityResearch
    private val cityPlans: CivsCityPlans
    private val villageSites: CivsVillageSites

    init {
        controlInstallations.controlOccupied = citizens::growthBlocked
        controlInstallations.campApproachAllowed = ::approachRepairAllowed
        placement = CivsPlacementSession(this,
            records,
            buildingRequestsOwner = { buildingRequests },
            diagnosticsOwner = { diagnostics },
            plugin = plugin,
            tasks = tasks,
            settings = settings,
            blueprints = blueprints,
            renderer = renderer,
            boundary = boundary)
        buildingRequests = CivsBuildingRequests(this,
            records,
            placementOwner = { placement },
            storageActionsOwner = { storageActions },
            membershipOwner = { membership },
            tasks = tasks,
            settings = settings,
            store = store,
            blueprints = blueprints,
            executor = executor,
            world = world,
            autonomousPlacement = autonomousPlacement,
            controlInstallations = controlInstallations,
            construction = construction)
        residentSupplies = CivsResidentSupplies(this,
            records,
            cargoRequestsOwner = { cargoRequests },
            plugin = plugin,
            tasks = tasks,
            residentFoods = residentFoods,
            world = world,
            roadMaintenance = roadMaintenance,
            storage = storage,
            citizens = citizens,
            supply = supply,
            construction = construction,
            inventoryJournal = inventoryJournal)
        cargoRequests = CivsCargoRequests(this,
            records,
            residentSuppliesOwner = { residentSupplies },
            plugin = plugin,
            tasks = tasks,
            residentFoods = residentFoods,
            world = world,
            storage = storage,
            citizens = citizens,
            supply = supply,
            construction = construction,
            inventoryJournal = inventoryJournal)
        storageActions = CivsStorageActions(this,
            records,
            residentSuppliesOwner = { residentSupplies },
            cargoRequestsOwner = { cargoRequests },
            researchOwner = { cityResearch },
            plugin = plugin,
            tasks = tasks,
            store = store,
            executor = executor,
            blueprints = blueprints,
            world = world,
            roadMaintenance = roadMaintenance,
            storage = storage,
            worksites = worksites,
            controlInstallations = controlInstallations,
            supply = supply,
            construction = construction,
            inventoryJournal = inventoryJournal)
        deletion = CivsDeletionRequests(this,
            records,
            placementOwner = { placement },
            buildingRequestsOwner = { buildingRequests },
            membershipOwner = { membership },
            plugin = plugin,
            tasks = tasks,
            world = world,
            controlCleanup = controlCleanup,
            boundary = boundary,
            storage = storage,
            controlInstallations = controlInstallations,
            citizens = citizens,
            construction = construction,
            inventoryJournal = inventoryJournal)
        diagnostics = CivsCityDiagnostics(this,
            records,
            placementOwner = { placement },
            buildingRequestsOwner = { buildingRequests },
            plugin = plugin,
            blueprints = blueprints,
            world = world,
            layoutDebug = layoutDebug,
            autonomousDevelopment = autonomousDevelopment,
            storage = storage,
            worksites = worksites,
            chunkLoading = chunkLoading,
            testingPermissions = testingPermissions,
            citizens = citizens,
            supply = supply,
            roadMaintenance = roadMaintenance,
            construction = construction,
            inventoryJournal = inventoryJournal,
            residentLife = residentLife,
            lastInjury = lastInjury)
        membership = CivsCityMembership(this,
            records,
            buildingRequestsOwner = { buildingRequests },
            plugin = plugin,
            tasks = tasks,
            store = store,
            executor = executor,
            backendTransfer = backendTransfer)
        cityResearch = CivsCityResearch(this,
            records,
            tasks = tasks,
            storage = storage,
            researchSupply = { city -> supply.observation(city.id) }, requestEvidence = cargoRequests::evidenceNeeded)
        cityPlans = CivsCityPlans(this,
            records,
            tasks = tasks,
            store = store,
            executor = executor,
            roadMaintenance = roadMaintenance)
        citizens.settlementFrames = ::settlementWorkFrame
        citizens.reportMissingSurface = roadMaintenance::reportMissingSurface
        villageSites = CivsVillageSites(plugin, tasks, settings, blueprints, world, planningExecutor,
            cities = { cities.values.toList() }, ready = ::ready,
            checkSpace = { worldId, center -> buildingRequests.checkSettlementSpace(worldId, center) },
            retainLoaded = chunkLoading::retainLoaded, found = buildingRequests::foundAutomatic,
            chunksReady = chunkLoading::handoffReady,
            bootstrapAllowed = testingPermissions::allowed,
            bootstrapFailure = testingPermissions::handoffFailure,
            capture = if (planningExecutor !== executor)
                CivsVillageSearchCapture(plugin.dataFolder.toPath(), plugin.pluginMeta.version, plugin.logger) else null)
        storage.residentFoods = residentFoods
        storage.forestryLeafCurrentCity = { cities[it] }
        storage.relocationCurrentCity = { cities[it] }
        storage.terrainChanged = world::terrainChanged
        storage.foodCanModify = { city, position ->
            plugin.server.getWorld(city.worldId)?.takeIf { position.y in it.minHeight until it.maxHeight &&
                it.isChunkLoaded(position.x shr 4, position.z shr 4) }
                ?.getBlockAt(position.x, position.y, position.z)?.let { world.canModify(city.owner, it) } == true
        }
        storage.farmWaterCanModify = { city, position ->
            plugin.server.getWorld(city.worldId)?.takeIf { position.y in it.minHeight until it.maxHeight &&
                it.isChunkLoaded(position.x shr 4, position.z shr 4) }
                ?.getBlockAt(position.x, position.y, position.z)?.let { world.canModify(city.owner, it, Material.WATER) } == true
        }
        worksites.productionOrder = ::productionOrder
        citizens.courierControlAllowed = { city, point -> storage.foodCanModify(city, point) }
        citizens.productionOrder = ::productionOrder
        worksites.mutationBlocked = citizens::growthBlocked
        worksites.residentFeet = citizens::residentFeet
        worksites.deliveringWorldWork = citizens::deliveringWorldWork
        citizens.residentLifeEnabled = true
        citizens.returnResidentOutputs = { cityId, workerId, buildingId -> residentSupplies.returnResidentOutputs(cityId, workerId, buildingId) }
        citizens.worksiteTerrainChanged = worksites::changed
        citizens.siteTerrainEdited = autonomousDevelopment::terrainChanged
        citizens.worksiteWorldUnloaded = worksites::forgetWorld
        citizens.worksiteChunkUnloaded = worksites::forgetChunk
        world.onTerrainChanged = citizens::terrainChanged
        storage.onSupplyChanged = cargoRequests::inputsChanged
        storage.onSupplyNeeded = cargoRequests::evidenceNeeded
        chunkLoading.onActivityChanged = cargoRequests::inputsChanged
        citizens.supplyActivityChanged = cargoRequests::inputsChanged
        world.scanChunks = chunkLoading::request
        world.accessRepairBlocked = { cityId, worldId, point ->
            !ready() || cityId in unhealthy || storage.isWorldLocked(worldId, point) || construction.holdsAccessRepairCell(cityId, point)
        }
        controlCleanup.terrainChanged = world::terrainChanged
        plugin.server.pluginManager.registerEvents(this, plugin)
        plugin.server.pluginManager.registerEvents(protection, plugin)
        plugin.server.pluginManager.registerEvents(forestryLeafLoot, plugin)
        plugin.server.servicesManager.register(ArcBlockProtectionService::class.java, sharedProtection, plugin, ServicePriority.Normal)
        var residentGroupTick = 0
        tasks.runTimer(1, 1) {
            residentGroupTick = (residentGroupTick + 1) % 5
            val activeCities = if (ready()) cities.values.filter { it.id !in unhealthy } else emptyList()
            val residentChunks = if (ready()) citizens.chunkPositions() else emptyMap()
            chunkLoading.pulse(activeCities, if (ready()) inventoryJournal.pendingNativeChunks() else emptyList(),
                activeCities.associate { city -> city.id to (residentChunks[city.id].orEmpty() + cityPlans.chunkPositions(city.id)) })
            citizens.prepareNavigation(activeCities, chunkLoading::active)
            testingPermissions.pulse(if (ready()) cities.values.filter { it.pendingDeletion == null }.mapNotNull { city ->
                plugin.server.getWorld(city.worldId)?.let { city.owner to it.name }
            } + villageSites.bootstrapSubjects() else emptyList())
            resumeCityActions()
            if (ready()) supply.pulse()
            if (ready()) forestryLeafLoot.pulse()
            if (ready()) {
                val viewers = citizens.advanceNavigationFrame()
                // Every fifth tick already runs the work handoff and supply tasks.
                if (residentGroupTick != 0) citizens.pulseResidentGroup(now(), viewers)
            }
            if (ready()) vegetation.pulse(cities.values)
        }
        tasks.runTimer(5, 5) { if (ready()) fieldWork.run() }
        tasks.runTimer(20, 20) { pulse() }
        tasks.runTimer(20, 20) { flushCities() }
    }

    fun start(): CompletableFuture<Unit> = loadCities()
    fun health(): RuntimeHealthContribution = health

    internal fun foundVillages(referenceId: UUID, count: Int, prefix: String, batch: Int = 0): CompletableFuture<Any> {
        checkMain()
        rejectIf(!ready(), "not-ready")
        val reference = cities[referenceId] ?: throw CivsRejection("city-not-found")
        rejectIf(reference.autonomy == null || reference.pendingDeletion != null, "invalid-reference-city")
        rejectIf(!testingAllowed(reference), "not-authorized")
        val allowEarlyNativeProof = labBackend && plugin.server.getWorld(reference.worldId)?.name == "arccivs_lab"
        return villageSites.search(reference, count, prefix, batch = batch, allowEarlyNativeProof = allowEarlyNativeProof)
            .thenApply { it }
    }

    internal fun foundVillageAt(owner: UUID, worldName: String, style: String, name: String,
        anchor: CivPosition, resetEpoch: UUID? = null): CompletableFuture<Any> {
        checkMain()
        rejectIf(!ready(), "not-ready")
        val target = plugin.server.getWorld(worldName) ?: throw CivsRejection("world-unavailable")
        rejectIf(target.name !in settings.worlds, "world-not-allowed")
        rejectIf(resetEpoch != null && (store.homeServer()?.value != "lab" || target.name != "arccivs_lab"), "not-authorized")
        return villageSites.bootstrap(CivVillageBootstrap(owner, target.uid, style, name, anchor, resetEpoch)).thenApply { it }
    }

    internal fun villageSearchStatus(): Map<String, Any?> = villageSites.status()

    internal fun cancelVillageSearch() {
        checkMain()
        villageSites.cancel("console-cancelled")
    }

    override fun canChangeSettlementSetting(player: Player, setting: CivSettlementSetting): Boolean =
        ready() && city(player)?.owner == player.uniqueId && player.hasPermission(CIVS_TESTING_PERMISSION) &&
            (setting != CivSettlementSetting.CHUNK_LOADING || player.hasPermission(CIVS_CHUNK_PERMISSION))

    override fun setSettlementSetting(player: Player, setting: CivSettlementSetting, enabled: Boolean): CompletableFuture<Unit> =
        cityAction("settlement_setting", player, "setting" to setting, "enabled" to enabled) { city ->
            mutate(city.id) { current ->
                rejectIf(!player.isOnline || current.owner != player.uniqueId || !canChangeSettlementSetting(player, setting), "not-authorized")
                changedSettlementSetting(current, setting, enabled)
            }.thenApply { saved ->
                CivsDiagnostics.event("settlement_setting_changed", "city" to saved.id, "owner" to saved.owner,
                    "player" to player.uniqueId, "setting" to setting, "enabled" to enabled, "revision" to saved.revision)
                Unit
            }
        }

    /** Console routing supplies administrator authority; the city's owner must still hold the feature permission. */
    internal fun configureSettlementSetting(cityId: UUID, setting: CivSettlementSetting, enabled: Boolean): CompletableFuture<Unit> =
        action("settlement_setting_console", null, "city" to cityId, "setting" to setting, "enabled" to enabled) {
            afterCityAvailable(cityId) {
                mutate(cityId) { city ->
                    rejectIf(enabled && !testingAllowed(city), "not-authorized")
                    changedSettlementSetting(city, setting, enabled)
                }.thenApply { saved ->
                    CivsDiagnostics.event("settlement_setting_changed", "city" to saved.id, "owner" to saved.owner,
                        "source" to "console", "setting" to setting, "enabled" to enabled, "revision" to saved.revision)
                    Unit
                }
            }
        }

    private fun changedSettlementSetting(city: Settlement, setting: CivSettlementSetting, enabled: Boolean): Settlement {
        if (enabled && setting == CivSettlementSetting.GARRISON_SUPPLIES && !CivsVillageProvisions.supported(city))
            throw CivsRejection("garrison-requires-physical-village")
        val before = city.settings ?: CivSettlementSettings()
        val after = before.with(setting, enabled)
        return if (before == after) city else CivsRules.validate(city.copy(settings = after, revision = Math.addExact(city.revision, 1)))
    }

    internal fun configureLabGrowth(cityId: UUID, action: String): Map<String, Any?> {
        checkMain()
        rejectIf(!labBackend, "lab-growth-unavailable")
        rejectIf(!ready(), "not-ready")
        val city = cities[cityId]
        if (city == null) {
            if (action != "off" || !labGrowth.stop(cityId)) throw CivsRejection("city-not-found")
            CivsDiagnostics.event("lab_growth_mode", "city" to cityId, "active" to false)
            return mapOf("schema" to 1, "city" to cityId, "active" to false)
        }
        val changed = when (action) {
            "on" -> {
                rejectIf(!labGrowthEligible(city), "lab-growth-ineligible")
                rejectIf(!testingAllowed(city), "not-authorized")
                labGrowth.start(city)
            }
            "off" -> labGrowth.stop(cityId)
            "status" -> false
            else -> throw CivsRejection("invalid-lab-growth-arguments")
        }
        val active = labGrowthActive(city)
        if (changed) CivsDiagnostics.event("lab_growth_mode", "city" to cityId, "world" to city.worldId,
            "active" to active, "revision" to city.revision)
        return labGrowth.debug(city) + mapOf("schema" to 1, "city" to cityId, "world" to city.worldId,
            "revision" to city.revision, "active" to active, "eligible" to labGrowthEligible(city),
            "last_autonomy" to autonomousDevelopment.progress(cityId),
            "autonomy_retry_at" to autonomousDevelopment.debug(cityId)["retry_at"],
            "construction" to construction.debug(city),
            "queue_failure" to construction.queueFailure(cityId, city.constructionQueue?.firstOrNull()))
    }

    private fun labGrowthEligible(city: Settlement): Boolean =
        city.autonomy?.paused == false && city.pendingDeletion == null && city.id !in unhealthy &&
            CivsAutoStorageMigration.ready(city) && plugin.server.getWorld(city.worldId)?.let {
                it.name == "arccivs_lab" && it.name in settings.worlds
            } == true

    internal fun labGrowthActive(city: Settlement): Boolean =
        labBackend && ready() && labGrowth.active(city) && labGrowthEligible(city) && testingAllowed(city)

    internal fun testingAllowed(city: Settlement): Boolean = plugin.server.getWorld(city.worldId)?.let {
        testingPermissions.allowed(city.owner, it.name)
    } == true

    internal fun immortalResidents(city: Settlement): Boolean = CivsResidentLife.autonomousImmortality(city) ||
        city.settings?.immortalResidents == true && testingAllowed(city)
    override fun ready(): Boolean = initialized && !closed && !loading
    override fun unavailableReason(): String? = loadFailure ?: if (!initialized && unhealthy.isNotEmpty()) "storage-unavailable" else null
    override fun styles(): List<String> = blueprints.availableStyles(BuildingType.TOWN_HALL)
    override fun styles(type: BuildingType): List<String> = blueprints.availableStyles(type)
    override fun parks(): List<CivBlueprintChoice> = blueprints.parks()
    override fun blueprintChoices(type: BuildingType, style: String): List<CivBlueprintChoice> = blueprints.choices(type, style)
    override fun maximumBuildingLevel(building: CivBuilding): Int = blueprints.maximumLevel(building)
    override fun settlements(): List<Settlement> = cities.values.toList()

    private val settlementFrames = CivsSettlementFrames()

    /** Admit one planning view without reading native inventories or blocks. */
    internal fun settlementWorkFrame(cityId: UUID): CivSettlementWorkFrame? =
        residentCity(cityId)?.let { city ->
            CivSettlementWorkFrame(city, citizens.residentReadFrame(), storage.settlementSupplyRead(city),
                cityPlans.courierRoads(city), settlementFrames.territory(city))
        }

    internal fun planningBuildingStock(city: Settlement, buildingId: UUID): Map<String, Long> =
        storage.planningBuildingStock(city, buildingId).orEmpty()

    internal fun requestSupplyEvidence(cityId: UUID) = cargoRequests.evidenceNeeded(cityId)

    private fun residentRecoveryPointAllowed(city: Settlement, point: CivPosition): Boolean =
        ready() && city.id !in unhealthy && !storage.isWorldLocked(city.worldId, point) &&
            storage.foodCanModify(city, point)

    private fun availableToResidents(city: Settlement): Boolean = city.id !in unhealthy && city.pendingDeletion == null
    private fun residentCity(cityId: UUID): Settlement? = if (ready()) cities[cityId]?.takeIf(::availableToResidents) else null
    internal fun residentSettlements(): List<Settlement> = if (ready()) cities.values.filter(::availableToResidents) else emptyList()
    internal fun corpseSettlements(): List<Settlement> = if (ready()) cities.values.filter {
        it.id !in unhealthy && it.pendingDeletion == null
    } else emptyList()
    override fun city(player: Player): Settlement? = cities.values.firstOrNull { it.autonomy == null && it.canManage(player.uniqueId) }
    /** UI admission is blocked only by recovery/deletion, never by an ordinary in-flight save. */
    override fun cityBusy(player: Player): Boolean = city(player)?.let { it.id in unhealthy || it.pendingDeletion != null } == true
    override fun foundingAllowed(): Boolean = settings.worlds.isNotEmpty()
    override fun activeNpcCount(): Int = citizens.activeCount()

    override fun setAutonomousPaused(player: Player, cityId: UUID, paused: Boolean): CompletableFuture<Unit> =
        action("autonomy_pause", player, "city" to cityId, "paused" to paused) {
            requireReady(player)
            rejectIf(!player.hasPermission("arccivs.admin"), "not-authorized")
            afterCityAvailable(cityId) {
                rejectIf(!player.isOnline || !player.hasPermission("arccivs.admin"), "not-authorized")
                mutate(cityId) { CivsAutonomy.setPaused(it, paused) }.thenApply {
                    autonomousDevelopment.paused(cityId)
                    CivsDiagnostics.event("autonomous_paused", "city" to cityId, "paused" to paused)
                    Unit
                }
            }
        }

    /** Main-thread reservation wait; callers re-read and validate state after every handoff. */
    internal fun <T> afterCityAvailable(cityId: UUID, action: () -> CompletableFuture<T>): CompletableFuture<T> {
        checkMain()
        rejectIf(!ready(), "not-ready")
        rejectIf(cityId in unhealthy, "storage-unavailable")
        if (cityId !in busy && cityAvailability[cityId].isNullOrEmpty()) return action()
        val result = tracked<T>()
        val available = tracked<Unit>()
        cityAvailability.getOrPut(cityId) { ArrayDeque() }.addLast(available)
        available.whenComplete { _, availabilityFailure ->
            if (result.isDone) return@whenComplete
            if (availabilityFailure != null) {
                result.completeExceptionally(availabilityFailure)
                return@whenComplete
            }
            runCatching {
                rejectIf(!ready(), "not-ready")
                rejectIf(cityId in unhealthy, "storage-unavailable")
                action().whenComplete { value, failure ->
                    if (failure == null) result.complete(value) else result.completeExceptionally(failure)
                }
            }.onFailure(result::completeExceptionally)
        }
        return result
    }

    private fun resumeCityActions() {
        // Release one waiter in arrival order; CompletableFuture sibling callbacks do not guarantee FIFO.
        cityAvailability.keys.filter { !ready() || it !in busy || it in unhealthy }.forEach { cityId ->
            val waiting = cityAvailability[cityId] ?: return@forEach
            val available = waiting.removeFirst()
            if (waiting.isEmpty()) cityAvailability.remove(cityId)
            available.complete(Unit)
        }
    }

    override fun recruit(player: Player): CompletableFuture<Unit> = cityAction("recruit", player) {
        throw CivsRejection("population-natural")
    }
    override fun assign(player: Player, workerId: UUID, buildingId: UUID?): CompletableFuture<Unit> = cityAction("assign", player, "worker" to workerId, "building" to buildingId) { city ->
        mutate(city.id) { CivsRules.assign(it, player.uniqueId, workerId, buildingId, now()) }.thenApply { Unit }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun rememberInjury(event: CivsResidentDamageEvent) {
        val source = (event.source as? org.bukkit.entity.Projectile)?.shooter as? org.bukkit.entity.Entity ?: event.source
        val location = citizens.residentFeet(event.workerId) ?: event.location
        val killerName = (source as? Player)?.name ?: source?.customName()?.let {
            net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(it)
                .filterNot(Char::isISOControl).take(64).takeIf(String::isNotBlank)
        }
        lastInjury[event.workerId] = CivDeathContext(CivPosition(location.blockX, location.blockY, location.blockZ), now(),
            killerName, source?.type?.name, event.cause.name, location.y)
    }

    internal fun hurtResident(cityId: UUID, workerId: UUID, damage: Double): CompletableFuture<Settlement> {
        val death = lastInjury.remove(workerId) ?: CivDeathContext(cities[cityId]?.center ?: CivPosition(0, 0, 0), now())
        return action("resident_injury", null, "city" to cityId, "worker" to workerId, "damage" to damage,
            "damage_cause" to death.cause, "source" to death.killerType, "position" to death.position) {
            afterCityAvailable(cityId) {
                mutate(cityId) { CivsRules.hurtResident(it, it.owner, workerId, damage, death,
                    immortal = immortalResidents(it)) }.thenApply { saved ->
                    saved.corpses.orEmpty().firstOrNull { it.worker.id == workerId }?.let { corpse ->
                        CivsDiagnostics.event("resident_death", "city" to cityId, "worker" to workerId,
                            "cause" to corpse.cause, "killer" to corpse.killerType, "position" to corpse.position,
                            "expires_at" to corpse.expiresAt)
                    }
                    saved
                }
            }
        }
    }

    internal fun corpseCity(player: Player, cityId: UUID): Settlement {
        requireReady(player)
        val city = cities[cityId] ?: throw CivsRejection("no-city")
        rejectIf(!(if (city.autonomy != null) player.hasPermission("arccivs.admin") else city.canManage(player.uniqueId)), "not-authorized")
        rejectIf(city.id in unhealthy, "storage-unavailable")
        rejectIf(city.pendingDeletion != null, "deletion-pending")
        return city
    }

    override fun inspectResident(player: Player, cityId: UUID, workerId: UUID): Settlement {
        requireReady(player)
        val city = cities[cityId] ?: throw CivsRejection("no-city")
        rejectIf(if (city.autonomy != null) !player.hasPermission("arccivs.admin")
            else !city.canManage(player.uniqueId), "not-authorized")
        rejectIf(city.id in unhealthy, "storage-unavailable")
        rejectIf(city.pendingDeletion != null, "deletion-pending")
        rejectIf(city.workers.none { it.id == workerId }, "worker-not-found")
        return city
    }

    override fun corpseItems(player: Player, workerId: UUID) = residentManagement.corpseItems(player, workerId)
    override fun corpseItems(player: Player, cityId: UUID, workerId: UUID) = residentManagement.corpseItems(player, cityId, workerId)
    override fun transferCorpseItem(player: Player, workerId: UUID, npcSlot: Int, click: org.bukkit.event.inventory.ClickType) =
        residentManagement.transferCorpseItem(player, workerId, npcSlot, click)
    override fun transferCorpseItem(player: Player, cityId: UUID, workerId: UUID, npcSlot: Int, click: org.bukkit.event.inventory.ClickType) =
        residentManagement.transferCorpseItem(player, cityId, workerId, npcSlot, click)
    fun resurrect(player: Player, cityId: UUID, workerId: UUID, diedAt: Long) = residentManagement.resurrect(player, cityId, workerId, diedAt)
    override fun supplyWorker(player: Player, workerId: UUID, material: String) = residentManagement.supplyWorker(player, workerId, material)
    override fun returnWorkerItem(player: Player, workerId: UUID, material: String) = residentManagement.returnWorkerItem(player, workerId, material)
    override fun feedWorker(player: Player, workerId: UUID) = residentManagement.feedWorker(player, workerId)
    override fun residentItems(player: Player, workerId: UUID) = residentManagement.residentItems(player, workerId)
    override fun residentItems(player: Player, cityId: UUID, workerId: UUID) = residentManagement.residentItems(player, cityId, workerId)
    override fun toolRequest(player: Player, workerId: UUID) = residentManagement.toolRequest(player, workerId)
    override fun giveRequestedTool(player: Player, workerId: UUID) = residentManagement.giveRequestedTool(player, workerId)
    override fun workerRequest(player: Player, workerId: UUID) = residentManagement.workerRequest(player, workerId)
    override fun giveWorkerRequest(player: Player, workerId: UUID, material: String) = residentManagement.giveWorkerRequest(player, workerId, material)
    override fun buildingRequest(player: Player, buildingId: UUID) = residentManagement.buildingRequest(player, buildingId)
    override fun giveBuildingRequest(player: Player, buildingId: UUID, material: String) = residentManagement.giveBuildingRequest(player, buildingId, material)
    override fun summonWorker(player: Player, buildingId: UUID) = residentManagement.summonWorker(player, buildingId)
    override fun transferResidentItem(player: Player, workerId: UUID, npcSlot: Int?, playerSlot: Int?, click: org.bukkit.event.inventory.ClickType) =
        residentManagement.transferResidentItem(player, workerId, npcSlot, playerSlot, click)
    override fun retryConstruction(player: Player, cityId: UUID): CompletableFuture<Unit> = action("retry_construction", player, "city" to cityId) {
        afterCityAvailable(cityId) {
            requireReady(player)
            rejectIf(!player.isOnline, "player-offline")
            val city = cities[cityId] ?: throw CivsRejection("no-city")
            rejectIf(!city.canManage(player.uniqueId) && !player.hasPermission("arccivs.admin"), "not-authorized")
            val order = city.construction ?: throw CivsRejection("no-construction")
            mutate(cityId) { CivsRules.retryConstruction(it, it.owner, order.id) }.thenApply { Unit }
        }
    }
    /** Console maintenance follows the same order state machine and native revalidation as the menu. */
    fun retryConstruction(cityId: UUID): CompletableFuture<Unit> = action("retry_construction_console", null, "city" to cityId) {
        checkMain()
        rejectIf(!ready(), "not-ready")
        afterCityAvailable(cityId) {
            val city = cities[cityId] ?: throw CivsRejection("no-city")
            rejectIf(city.pendingDeletion != null, "deletion-pending")
            val order = city.construction ?: throw CivsRejection("no-construction")
            mutate(cityId) { CivsRules.retryConstruction(it, it.owner, order.id) }.thenApply { Unit }
        }
    }
    override fun reload(player: Player): CompletableFuture<Unit> = action("reload", player) {
        rejectIf(!player.hasPermission("arccivs.admin"), "not-authorized")
        rejectIf(busy.isNotEmpty() || construction.activeCount != 0 || placement.loadingCount != 0, "city-busy")
        plugin.reloadConfig()
        // Store.load also flushes before replacing its RAM generation.
        loadCities(CivsSettings.chunkLoadingMaximum(plugin.config, plugin.logger::warning))
    }

    private fun deliver(cityId: UUID, workerId: UUID, assignment: UUID, cycle: Long, nextAt: Long, constructionId: UUID?, at: Long): CompletableFuture<Settlement> =
        workerCommits.deliver(cityId, workerId, assignment, cycle, nextAt, constructionId, at)
    private fun validateUpkeepNative(tx: CivInventoryTransaction): CivInventoryApplyResult? = workerCommits.validateUpkeepNative(tx)
    private fun validateMineNative(tx: CivInventoryTransaction): CivInventoryApplyResult? = workerCommits.validateMineNative(tx)

    internal fun upkeepRequirements(city: Settlement): Map<UUID, Map<String, Long>> = roadMaintenance.requirements(city)

    private fun roadUpkeepPaymentPossible(city: Settlement, cost: Long): Boolean? {
        val snapshot = supply.observation(city.id)
        val possible = CivsRoadMaintenance.paymentPossible(city, snapshot, cost)
        if (possible == true) return true
        val observation = snapshot?.inputKey as? CivSupplyObservation
        if (possible == false && observation != null && storage.supplyCaptureCurrent(city, observation.capture)) return false
        if (city.inventory?.mode == CivStorageMode.PHYSICAL) requestSupplyEvidence(city.id)
        return null
    }

    private fun admitQueuedConstruction(city: Settlement, prioritySite: UUID?, action: () -> CompletableFuture<Unit>) =
        admitRoadDevelopment(city, prioritySite = prioritySite, action = action)

    private fun admitRoadDevelopment(city: Settlement, prioritySite: UUID? = null, reservedPlot: UUID? = null,
        action: () -> CompletableFuture<Unit>): CompletableFuture<Unit> {
        if (inventoryJournal.pending(city.id))
            return CompletableFuture.failedFuture(CivsRejection("city-busy", mapOf("stage" to "inventory-journal")))
        if (!roadMaintenance.admitDevelopment(city, prioritySite, reservedPlot))
            return CompletableFuture.failedFuture(CivsRejection("city-busy", mapOf("stage" to "road-maintenance")))
        val result = runCatching(action).getOrElse {
            roadMaintenance.developmentFinished(city.id)
            return CompletableFuture.failedFuture(it)
        }
        result.whenCompleteSync(tasks) { _, _ -> roadMaintenance.developmentFinished(city.id) }
        return result
    }

    internal fun evacuateConstruction(initial: Settlement, plan: CivPlacementPlan, cells: List<CivPlanBlock>,
        admit: (Settlement) -> Unit): CompletableFuture<Settlement> =
        storageRelocations.evacuateConstruction(initial, plan, cells, admit)

    private fun returnCompletedStorage(cityId: UUID) = storageActions.pulseConstructionStorage(cityId)

    internal fun returnConstructionStorage(city: Settlement, group: CivConstructionStorageBuffer,
        part: CivConstructionStoragePart): CompletableFuture<Settlement> =
        storageRelocations.returnConstructionStorage(city, group, part)

    internal fun inventoryMutation(
        cityId: UUID, prepare: (Settlement) -> CivStoragePlan?,
        sourcePlayer: Player? = null,
        keepViewersOpen: Boolean = false,
        freshAdmission: ((Settlement) -> Unit)? = null,
        trading: Boolean = false,
        fieldWork: CivWorldWork? = null,
        transition: (Settlement, CivInventory) -> Settlement,
    ): CompletableFuture<Settlement> {
        checkMain()
        rejectIf(!ready(), "not-ready")
        rejectIf(cityId in busy || cityId in unhealthy, "city-busy")
        val city = cities[cityId] ?: throw CivsRejection("no-city")
        rejectIf(city.pendingDeletion != null, "deletion-pending")
        val id = UUID.randomUUID()
        if (trading) storage.reserveTrade(city, id, requireNotNull(sourcePlayer))
        else if (fieldWork != null && sourcePlayer == null && city.inventory?.mode == CivStorageMode.PHYSICAL &&
            city.building(fieldWork.buildingId)?.type == BuildingType.FARM) storage.reserveFieldWork(city, id, fieldWork)
        else storage.reserve(city, id, sourcePlayer)
        val tx = try {
            val prepared = prepare(city) ?: run {
                storage.unlock(id)
                return CompletableFuture.completedFuture(city)
            }
            val after = transition(city, prepared.inventoryAfter)
            require((prepared.trade != null) == trading)
            if (after == city && prepared.changes.isEmpty() && prepared.residentTransfer == null && prepared.worldChanges.orEmpty().isEmpty()) {
                storage.unlock(id)
                return CompletableFuture.completedFuture(city)
            }
            require(after.revision == city.revision + 1)
            if (prepared.cargoPickup != null || prepared.trade != null) requireNotNull(freshAdmission)
            CivInventoryTransaction(id, city.id, city.revision, after, prepared.changes, prepared.playerDebit,
                prepared.residentTransfer, prepared.worldChanges, mine = prepared.mine,
                autoSupplyBuildingId = prepared.autoSupplyBuildingId, cargoDropoff = prepared.cargoDropoff,
                cargoPickup = prepared.cargoPickup, trade = prepared.trade, bufferPickup = prepared.bufferPickup?.let { storage.captureBufferedPickup(city, it, prepared.changes) })
                .also { storage.seal(it, keepViewersOpen) }
        } catch (failure: Exception) { storage.unlock(id); throw failure }
        return if (tx.cargoPickup != null || tx.mixedBufferPickup())
            inventoryJournal.submitCargoPickup(city, tx, local = true) { freshAdmission?.invoke(city) }
        else if (tx.trade != null)
            inventoryJournal.submitTrade(city, tx) { requireNotNull(freshAdmission)(city) }
        else inventoryJournal.submit(tx, city, fieldWork)
    }

    /** Native player-only operations share the existing exact receipt without inventing town stock. */
    internal fun nativePlayerMutation(cityId: UUID, player: Player, keepViewersOpen: Boolean = false,
        prepare: (Settlement, UUID) -> CivInventoryTransaction?): CompletableFuture<Settlement> {
        checkMain()
        rejectIf(!ready(), "not-ready")
        rejectIf(cityId in busy || cityId in unhealthy, "city-busy")
        val city = cities[cityId] ?: throw CivsRejection("no-city")
        rejectIf(city.pendingDeletion != null, "deletion-pending")
        val id = UUID.randomUUID()
        storage.reserve(city, id, player)
        val tx = try {
            val prepared = prepare(city, id) ?: run { storage.unlock(id); return CompletableFuture.completedFuture(city) }
            prepared.also { storage.seal(it, keepViewersOpen) }
        } catch (failure: Exception) { storage.unlock(id); throw failure }
        return inventoryJournal.submit(tx)
    }

    private fun requestResurrectionAdmission(tx: CivInventoryTransaction) {
        val debit = tx.resurrection ?: return
        val current = cities[tx.cityId] ?: return
        plugin.server.getWorld(current.worldId)?.let { world ->
            if (current.workers.any { it.id == debit.corpse.worker.id }) citizens.requestAdmissionAt(current.id,
                debit.corpse.worker.id, org.bukkit.Location(world, debit.position.x + .5, debit.feetY, debit.position.z + .5))
        }
    }

    private fun resurrectionRejection(tx: CivInventoryTransaction, current: Settlement, fresh: Boolean): Throwable? {
        val debit = requireNotNull(tx.resurrection)
        val accepted = org.bukkit.Location(plugin.server.getWorld(current.worldId), debit.position.x + .5,
            debit.feetY, debit.position.z + .5)
        return runCatching {
            rejectIf(current.pendingDeletion != null, "deletion-pending")
            rejectIf(current.corpses.orEmpty().firstOrNull { it.worker.id == debit.corpse.worker.id } != debit.corpse,
                "resurrection-changed")
            CivsRules.resurrect(current, debit.playerId, debit.corpse.worker.id, debit.corpse.diedAt, now(),
                administrator = current.autonomy != null)
            rejectIf(!civsCorpseStandingSafe(accepted), "corpse-unavailable")
            if (fresh) {
                val player = plugin.server.getPlayer(debit.playerId) ?: throw CivsRejection("player-offline")
                residentManagement.corpse(player, corpseCity(player, current.id), debit.corpse.worker.id, debit.corpse.diedAt)
                val actual = corpseLocation(current.id, debit.corpse.worker.id, debit.corpse.diedAt)
                rejectIf(actual == null || actual.world?.uid != current.worldId ||
                    actual.distanceSquared(accepted) > .0001, "corpse-unavailable")
            }
        }.exceptionOrNull()
    }

    private fun inventoryRetired(tx: CivInventoryTransaction, recoveryPath: Boolean): Settlement {
        if (tx.worldChanges.orEmpty().isNotEmpty())
            citizens.terrainChanged(tx.after.worldId, tx.worldChanges.orEmpty().map { it.position })
        if (recoveryPath) tx.platformEdge?.let { receipt ->
            CivsDiagnostics.event("platform_edge_recovered", "city" to tx.cityId, "building" to receipt.buildingId,
                "transaction" to tx.id, "cells" to receipt.cells.size, "revision" to tx.after.revision)
        }
        tx.warehouseRefit?.let { receipt ->
            cityPlans.loadAutonomousAccess(tx.after).whenCompleteSync(tasks) { _, failure ->
                if (failure != null) log("reload refitted warehouse ${receipt.beforeBuilding.id}", failure, tx.cityId)
            }
            CivsDiagnostics.event("warehouse_refit_committed", "city" to tx.cityId, "warehouse" to receipt.beforeBuilding.id,
                "transaction" to tx.id, "capture" to receipt.replacement.id, "blocks" to receipt.changes().size,
                "revision" to tx.after.revision, "recovery_path" to recoveryPath)
        }
        tx.gateRefit?.let { receipt ->
            cityPlans.loadAutonomousAccess(tx.after).whenCompleteSync(tasks) { _, failure ->
                if (failure != null) log("reload refitted gate ${receipt.beforeBuilding.id}", failure, tx.cityId)
            }
            CivsDiagnostics.event("gate_refit_committed", "city" to tx.cityId, "gate" to receipt.beforeBuilding.id,
                "transaction" to tx.id, "capture" to receipt.replacement.id, "blocks" to receipt.changes().size,
                "revision" to tx.after.revision, "recovery_path" to recoveryPath)
        }
        tx.containerRelocation?.let { move ->
            storage.refreshBuilding(tx.after, move.building)
            CivsDiagnostics.event("upgrade_storage_relocated", "city" to tx.cityId, "transaction" to tx.id,
                "building" to move.building.id, "containers" to move.containers.size, "slots" to move.changes().size,
                "recovery_path" to recoveryPath)
        }
        tx.upkeep?.let { receipt ->
            val work = receipt.work
            val upkeep = requireNotNull(work.upkeep)
            if (upkeep.routeOverride != null || upkeep.stairRow?.retiredGrade != null) {
                val gradeLoad = roadMaintenance.awaitGradeNetwork(tx.after)
                cityPlans.loadAutonomousAccess(tx.after).whenCompleteSync(tasks) { _, failure ->
                    roadMaintenance.gradeNetworkCompleted(tx.cityId, gradeLoad)
                    if (failure != null) {
                        log("reload repaired autonomous road ${tx.cityId}", failure, tx.cityId)
                    }
                }
            } else roadMaintenance.upkeepRetired(tx.after, upkeep)
            val surfaceChange = work.changes.firstOrNull { it.position == upkeep.floor }
            val wholeGrade = upkeep.wholeGrade()
            var surfaces = 0
            var foundation = 0
            for (change in work.changes) {
                if (wholeGrade) {
                    if (change.after == "minecraft:air") continue
                    if (change.after == "minecraft:cobblestone") foundation++
                    else {
                        surfaces++
                        footTraffic.registerSurface(tx.cityId, change.position)
                    }
                } else if (change.position.y == upkeep.floor.y) surfaces++
                else if (change.position.y < upkeep.floor.y) foundation++
            }
            if (!wholeGrade && upkeep.after != CivsEntrancePath.GRASS) {
                footTraffic.registerSurface(tx.cityId, upkeep.floor)
                upkeep.stairRow?.wings?.forEach { footTraffic.registerSurface(tx.cityId, it.floor) }
            }
            CivsDiagnostics.event("road_upkeep_committed", "city" to tx.cityId, "worker" to work.workerId,
                "cycle" to work.cycle, "transaction" to tx.id, "revision" to tx.after.revision,
                "source_building" to upkeep.source.id, "floor" to upkeep.floor,
                "before" to surfaceChange?.before, "after" to upkeep.after,
                "surface_changed" to (surfaces > 0),
                "stair_row_width" to upkeep.stairRow?.let { it.wings.size + 1 },
                "surfaces_changed" to surfaces,
                "turn_repaired" to upkeep.stairRow?.turnFlight?.takeIf { it },
                "deck_restored" to true.takeIf { upkeep.stairRow?.retiredGrade != null },
                "cleared_cover" to work.changes.size - surfaces - foundation,
                "foundation_blocks" to foundation,
                "stone_spent" to receipt.stockBefore.stone - tx.after.stock.stone,
                "native_cobblestone_spent" to (work.inputs["COBBLESTONE"] ?: 0L),
                "recovery_path" to recoveryPath)
        }
        tx.autonomousVisual?.let { receipt ->
            CivsDiagnostics.event("autonomous_world_work_committed", "city" to tx.cityId,
                "worker" to receipt.work.workerId, "cycle" to receipt.work.cycle, "transaction" to tx.id,
                "revision" to tx.after.revision, "status" to receipt.work.status,
                "blocks" to receipt.work.changes.size, "mining_step" to receipt.work.miningStep,
                "native_outputs" to 0, "economic_credit" to false, "recovery_path" to recoveryPath)
        }
        // Recovery publication can still be hidden by unhealthy; retry after releasing that gate.
        requestResurrectionAdmission(tx)
        physics.enqueue(tx.after.worldId, tx.worldChanges.orEmpty())
        CivsDiagnostics.event("inventory_committed", "city" to tx.cityId, "transaction" to tx.id, "revision" to tx.after.revision)
        tx.collected?.let { transfer ->
            val items = if (transfer.ground.isNotEmpty()) transfer.ground.sumOf {
                it.before.amount - (it.after?.amount ?: 0)
            } else transfer.containers.sumOf { (it.after?.amount ?: 0) - (it.before?.amount ?: 0) }
            val event = when {
                transfer.forestryLeafLoot != null -> "forestry_leaf_loot_collected"
                transfer.food?.materialized?.let { it > 0 } == true -> "resident_food_materialized"
                transfer.food != null -> "resident_food_picked_up"
                transfer.ground.isNotEmpty() -> "resident_ground_collected"
                else -> "resident_home_deposited"
            }
            CivsDiagnostics.event(event,
                "city" to tx.cityId, "worker" to transfer.workerId, "transaction" to tx.id,
                "revision" to tx.after.revision, "homeId" to transfer.homeId, "items" to kotlin.math.abs(items),
                "food_stock_before" to transfer.food?.stockBefore?.food, "food_stock_after" to tx.after.stock.food,
                "building" to (transfer.forestryLeafLoot?.buildingId ?: transfer.food?.buildingId),
                "container" to transfer.containers.firstOrNull()?.container?.takeIf { transfer.food != null }?.let { "${it.x},${it.y},${it.z}" },
                "material" to transfer.food?.material,
                "slots" to if (transfer.ground.isNotEmpty()) transfer.ground.size else transfer.containers.size)
        }
        tx.residentTransfer?.let { transfer ->
            val before = transfer.before.filterNotNull().groupingBy { it.material }.fold(0) { total, item -> total + item.amount }
            val resident = tx.after.workers.firstOrNull { it.id == transfer.workerId }
                ?: tx.after.corpses.orEmpty().first { it.worker.id == transfer.workerId }.worker
            val after = CivsEquipment.materials(resident)
            for (material in (before.keys + after.keys).sorted()) {
                val previous = before[material]?.toLong() ?: 0L
                val current = after[material] ?: 0L
                if (previous != current) CivsDiagnostics.event("resident_transfer_committed",
                    "city" to tx.cityId, "transaction" to tx.id, "worker" to transfer.workerId,
                    "player" to transfer.playerId, "material" to material, "before" to previous,
                    "after" to current, "delta" to current - previous)
            }
        }
        tx.trade?.let { trade ->
            CivsDiagnostics.event("settlement_trade_committed", "city" to tx.cityId, "transaction" to tx.id,
                "player" to trade.playerId, "market" to trade.marketId, "material" to trade.offer.material,
                "quantity" to trade.offer.amount, "direction" to trade.offer.direction, "emeralds" to 1, "mint" to 0)
        }
        val current = cities.getValue(tx.cityId)
        tx.resurrection?.let { debit ->
            CivsDiagnostics.event("resident_resurrected", "city" to tx.cityId, "worker" to debit.corpse.worker.id,
                "died_at" to debit.corpse.diedAt, "transaction" to tx.id, "player" to debit.playerId)
        }
        return current
    }

    internal fun mutate(cityId: UUID, allowDeletion: Boolean = false, transform: (Settlement) -> Settlement): CompletableFuture<Settlement> =
        mutateCity(cityId, allowDeletion, buffered = false, transform)

    private fun mutationSource(cityId: UUID, allowDeletion: Boolean): Settlement {
        checkMain()
        rejectIf(closed, "not-ready")
        rejectIf(cityId in unhealthy, "storage-unavailable")
        rejectIf(cityId in busy, "city-busy")
        val city = cities[cityId] ?: throw CivsRejection("no-city")
        rejectIf(city.pendingDeletion != null && !allowDeletion, "deletion-pending")
        return city
    }

    private fun mutateCity(cityId: UUID, allowDeletion: Boolean, buffered: Boolean,
        transform: (Settlement) -> Settlement): CompletableFuture<Settlement> {
        val city = mutationSource(cityId, allowDeletion)
        val next = transform(city)
        if (next == city) return CompletableFuture.completedFuture(city)
        return commitMutation(cityId) { if (buffered) store.stage(next) else store.save(next) }
    }

    private inline fun commitMutation(cityId: UUID, persist: () -> CompletableFuture<Settlement>): CompletableFuture<Settlement> {
        busy += cityId
        val result = tracked<Settlement>()
        persist().whenCompleteSync(tasks) { saved, failure ->
            if (failure == null) {
                val accepted = requireNotNull(saved)
                publish(accepted).whenCompleteSync(tasks) { _, publishFailure ->
                    busy -= cityId
                    if (publishFailure == null) result.complete(accepted)
                    else {
                        unhealthy += cityId
                        log("publish accepted settlement $cityId revision ${accepted.revision}", publishFailure, cityId)
                        result.completeExceptionally(publishFailure)
                    }
                    updateHealth()
                }
            } else {
                busy -= cityId
                val rejected = failure.storageAdmissionRejection()?.asRejection() ?: CivsDiagnostics.rejection(failure)
                if (rejected != null) result.completeExceptionally(rejected)
                else {
                    unhealthy += cityId
                    log("save settlement $cityId", failure, cityId)
                    result.completeExceptionally(CivsRejection("storage-unavailable"))
                }
            }
            updateHealth()
        }
        return result
    }

    private var cityFlush: CompletableFuture<Unit>? = null

    private fun flushCities() {
        if (!ready() || cityFlush?.isDone == false) return
        val flush = store.flushNext()
        cityFlush = flush
        flush.whenCompleteSync(tasks) { _, failure ->
            if (failure != null && failure.storageAdmissionRejection() == null) {
                // A failed checkpoint retains the RAM state and its receipts; maintenance reload retries it.
                val checkpoint = generateSequence(failure) { it.cause }.filterIsInstance<CivsCheckpointFailure>().firstOrNull()
                unhealthy.addAll(checkpoint?.failures?.keys ?: cities.keys)
                log("checkpoint settlements", failure)
                updateHealth()
            }
        }
    }

    private fun loadCities(maximumLoadedChunks: Int = settings.maximumLoadedChunks): CompletableFuture<Unit> {
        checkMain()
        rejectIf(loading || closed, "not-ready")
        labGrowth.clear()
        villageSites.cancel("reload")
        loading = true
        fieldWork.cancel()
        maintenance.cancel()
        planBoardSnapshots.retain(emptySet())
        planBoards.pulse(emptyList())
        autonomousDevelopment.reset()
        cityPlans.clear()
        settlementFrames.clear()
        construction.resetSites()
        roadMaintenance.clear()
        supply.clear()
        cargoRequests.clearObservations()
        loadFailure = null
        quarryStockWarnings.clear()
        storage.cancelCollectedPersistence()
        chunkLoading.reset(maximumLoadedChunks)
        placement.cancelAll("reload")
        citizens.pulse(now()) // Provider is empty while loading: despawn previous runtime actors.
        val result = tracked<Unit>()
        val materialized = tracked<List<Settlement>>()
        inventoryJournal.bootstrap().thenCompose { store.load() }.whenCompleteSync(tasks) { records, failure ->
            if (failure != null) materialized.completeExceptionally(failure)
            else if (closed) materialized.completeExceptionally(CivsRejection("not-ready"))
            else runCatching {
                // A pending immutable receipt must finish its own revision before a cargo migration can follow it.
                val migrated = requireNotNull(records).map { if (inventoryJournal.pending(it.id)) it else CivsLogistics.materializeCargo(it) }
                val writes = migrated.zip(records).filter { (after, before) -> after != before }.map { (after, _) -> store.save(after) }
                CompletableFuture.allOf(*writes.toTypedArray()).whenComplete { _, writeFailure ->
                    if (writeFailure == null) materialized.complete(migrated) else materialized.completeExceptionally(writeFailure)
                }
            }.onFailure(materialized::completeExceptionally)
        }
        val initialMines = materialized.thenCompose { records ->
            val plans = records.map { city -> cityPlans.prepareInitialMines(city).thenApply { city.id to it } }
            CompletableFuture.allOf(*plans.toTypedArray()).thenApply { plans.associate { it.join() } }
        }
        materialized.thenApplyAsync({ records ->
            val members = records.filter { it.autonomy == null }.flatMap { it.members + it.owner }
            require(members.distinct().size == members.size) { "A player belongs to more than one settlement" }
            val missingNames = records.flatMap { city ->
                (city.members + city.owner).filter { it.toString() !in city.memberNames.orEmpty() }
            }
            val recovered = offlinePlayerData?.names(missingNames)
            recovered?.failures?.forEach { (id, reason) ->
                CivsDiagnostics.event("member_name_unavailable", "player" to id, "reason" to reason)
            }
            Triple(records.associateByTo(linkedMapOf(), Settlement::id), CivsProtection.prepare(records),
                recovered?.names?.mapNotNull { (id, name) -> name?.let { id to it } }?.toMap().orEmpty())
        }, executor).thenCombine(initialMines) { loaded, proofs -> loaded to proofs }.whenCompleteSync(tasks) { loaded, failure ->
            if (closed) { result.completeExceptionally(CivsRejection("not-ready")); return@whenCompleteSync }
            loading = false
            if (failure != null) {
                initialized = false
                loadFailure = "storage-unavailable"
                log("load settlements", failure)
                result.completeExceptionally(failure)
            } else runCatching {
                val (state, proofs) = requireNotNull(loaded)
                val (records, prepared, recovered) = state
                proofs.forEach { (city, mines) -> cityPlans.publishInitialMines(city, mines) }
                storage.replaceCities(records.values)
                cities = records
                construction.loadLegacyRetries(records.values)
                membership.recoveredNames(recovered)
                residentLife.resetMinuteClock()
                citizens.reconcileResidents()
                protection.publish(prepared)
                geometryGeneration++
                unhealthy.clear()
                unhealthy.addAll(inventoryJournal.pendingCityIds())
                construction.clearQueueFailures()
                deletion.clearFailures()
                initialized = true
                result.complete(Unit)
                autonomousDevelopment.pulseAccessRepair()
                construction.pulse()
            }.onFailure { initialized = false; result.completeExceptionally(it); log("validate settlements", it) }
            updateHealth()
        }
        return result
    }

    /** Publish geometry together with its prepared protection index; concurrent cities retry a stale candidate. */
    internal fun publish(city: Settlement): CompletableFuture<Unit> = publish(city.id, city)

    internal fun publish(cityId: UUID, city: Settlement?): CompletableFuture<Unit> = try {
        publishCity(cityId, city)
    } catch (failure: Exception) {
        CompletableFuture.failedFuture(failure)
    }

    private fun publishCity(cityId: UUID, city: Settlement?): CompletableFuture<Unit> {
        if (closed || loading) return CompletableFuture.failedFuture(CivsRejection("not-ready"))
        val previous = cities[cityId]
        if (city != null && previous != null && civsSameBuildingLayout(previous.buildings, city.buildings) && previous.sameConstructionFootprints(city) && previous.members == city.members &&
            previous.inventory?.containers == city.inventory?.containers && previous.pendingControls == city.pendingControls && previous.pendingDeletion == city.pendingDeletion &&
            previous.owner == city.owner && previous.worldId == city.worldId && cityPlans.initialMinesUnchanged(previous, city)) {
            cities[city.id] = city
            citizens.cityPublished(previous, city)
            cityPlans.refreshUpkeep(previous, city)?.whenCompleteSync(tasks) { _, failure ->
                if (failure != null) log("refresh road sources", failure, city.id)
            }
            val supplyChanged = if (CivsAutonomy.legacyStock(city)) previous.revision != city.revision
                else civSupplyInputs(previous) != civSupplyInputs(city)
            if (supplyChanged) cargoRequests.cityPublished(city)
            return CompletableFuture.completedFuture(Unit)
        }
        val expected = geometryGeneration
        val snapshot = cities.values.filter { it.id != cityId } + listOfNotNull(city)
        val refreshInitialMines = city != null && !cityPlans.initialMinesUnchanged(previous, city)
        val initialMines = if (refreshInitialMines) cityPlans.prepareInitialMines(requireNotNull(city))
            else CompletableFuture.completedFuture<List<CivsCityPlans.InitialMineProof>>(emptyList())
        val protectionIndex = CompletableFuture.supplyAsync({ CivsProtection.prepare(snapshot) }, executor)
        val result = tracked<Unit>()
        protectionIndex.thenCombine(initialMines) { prepared, proofs -> prepared to proofs }.whenCompleteSync(tasks) { candidate, failure ->
            if (closed || loading) result.completeExceptionally(CivsRejection("not-ready"))
            else if (failure != null) result.completeExceptionally(failure)
            else if (geometryGeneration != expected) publish(cityId, city).whenComplete { _, retryFailure ->
                if (retryFailure == null) result.complete(Unit) else result.completeExceptionally(retryFailure)
            } else runCatching {
                val (prepared, proofs) = requireNotNull(candidate)
                if (city == null) storage.removeCity(cityId) else storage.updateCity(city)
                val replaced = if (city == null) cities.remove(cityId) else cities.put(cityId, city)
                citizens.cityPublished(replaced, city)
                if (refreshInitialMines) cityPlans.publishInitialMines(cityId, proofs)
                if (city == null) {
                    supply.remove(cityId)
                    cargoRequests.forgetObservation(cityId)
                    cityPlans.remove(cityId)
                    settlementFrames.remove(cityId)
                }
                else cargoRequests.cityPublished(city)
                protection.publish(prepared)
                geometryGeneration++
            }.onSuccess { result.complete(Unit) }.onFailure(result::completeExceptionally)
        }
        return result
    }

    private fun pulse() {
        if (closed) return
        construction.retain()
        placement.expire()
        if (ready()) pulseQuarryStaffing()
        citizens.pulse(now())
        plugin.server.onlinePlayers.forEach({ player -> placement.refreshBoundary(player) })
        if (ready()) maintenance.run()
        else refreshBoards()
        updateHealth()
    }

    // Keep movement and interaction responsive. Yield between independent jobs and read current
    // cities when each job starts. Never enqueue another pass behind an unfinished one.
    private val fieldWork = CivsMaintenance(nativeWork, ::ready, { log("field work", it) },
        { cargoRequests.pulseSupply() }, { worksites.pulse(cities.values) }, { citizens.pulseFieldWork(now()) })
    private val maintenance = CivsMaintenance(nativeWork, ::ready, { log("settlement maintenance", it) },
        {
            cities.values.asSequence().filter { it.id !in busy && it.id !in unhealthy && it.pendingDeletion == null }
                .forEach { city -> roadMaintenance.backfillSurfaces(city) { worker ->
                    if (city.construction?.phase == ConstructionPhase.WAITING_MATERIALS) citizens.availableForRoad(city, worker)
                    else citizens.canReassign(city.id, worker)
                } }
        },
        { inventoryJournal.recover() }, { mineMaintenance.pulse() }, ::pulseCorpses, { deletion.pulseDeletions() },
        { controlInstallations.pulse(::now, ::initialAutonomousApproachAllowed, buildingRequests::repairInitialAutonomousApproach) },
        { controlRelocations.pulse() }, { residentLife.pulseImmigration() }, { cityResearch.pulseResearch() },
        { residentLife.pulseAutoAssignments() }, { residentLife.pulsePopulation() }, { membership.pulseMemberNames() },
        { storageActions.pulseStorage() }, { storageActions.pulseAutoStorage() },
        { residentSupplies.pulseAutoSupplies() }, { residentSupplies.pulseTestingSupplies() },
        { construction.pulseQueue() }, { autonomousDevelopment.pulseAccessRepair() },
        { autonomousDevelopment.pulse() }, { construction.pulse() }, ::refreshBoards)

    private fun refreshBoards() {
        val visibleCities = if (ready()) cities.values.filter { it.id !in unhealthy && it.pendingDeletion == null } else emptyList()
        planBoardSnapshots.retain(visibleCities.mapTo(hashSetOf(), Settlement::id))
        planBoards.pulse(visibleCities)
    }

    private fun pulseQuarryStaffing() {
        for (city in cities.values) {
            if (city.id in busy || city.id in unhealthy || city.pendingDeletion != null || inventoryJournal.pending(city.id) ||
                !CivsRules.needsQuarryStaffingReconciliation(city)) continue
            if (city.inventory != null && CivsRules.excessQuarryWorkers(city).any { it.pendingStock?.let { stock -> stock != Stock() } == true }) {
                if (quarryStockWarnings.add(city.id)) CivsDiagnostics.record(plugin.logger, Level.WARNING, city.id,
                    CivsDiagnostics.line("quarry_staffing_waiting", "city" to city.id, "reason" to "physical-pending-stock"))
                continue
            }
            val next = CivsRules.reconcileQuarryStaffing(city, now(), residentFoods) { citizens.canReassign(city.id, it) }
            if (next == city) continue
            runCatching { mutate(city.id) { next } }.onSuccess { future ->
                future.whenCompleteSync(tasks) { _, failure ->
                    if (failure != null) log("reconcile quarry staff ${city.id}", failure, city.id)
                }
            }.onFailure { log("reconcile quarry staff ${city.id}", it, city.id) }
            return
        }
    }

    private fun pulseCorpses() {
        lastInjury.keys.retainAll(cities.values.flatMap { it.workers }.mapTo(hashSetOf(), CivWorker::id))
        val city = cities.values.firstOrNull { it.id !in busy && it.id !in unhealthy &&
            it.corpses.orEmpty().any { corpse -> corpse.expiresAt <= now() } } ?: return
        mutate(city.id) { current -> current.copy(corpses = current.corpses.orEmpty().filter { it.expiresAt > now() },
            revision = current.revision + 1) }.whenComplete { _, error ->
            if (error != null) log("expire resident corpses ${city.id}", error, city.id)
        }
    }

    private fun approachRepairAllowed(city: Settlement): Boolean = ready() && city.id !in unhealthy &&
        !inventoryJournal.pending(city.id) && !construction.isPlacing(city.id) && settlementActive(city)

    /** The repair owner already holds the city reservation during proof; inventory and native locks remain independent fences. */
    internal fun initialAutonomousApproachAllowed(city: Settlement): Boolean {
        if (!approachRepairAllowed(city)) return false
        val hall = controlInstallations.initialAutonomousHall(city) ?: return false
        val points = listOfNotNull(hall.control) + (-1..1).map { dy -> hall.entrance.copy(y = Math.addExact(hall.entrance.y, dy)) }
        return points.none { storage.isWorldLocked(city.worldId, it) }
    }

    internal fun settlementActive(city: Settlement): Boolean = chunkLoading.active(city.id) ||
        plugin.server.onlinePlayers.any { it.world.uid == city.worldId && city.contains(it.location.blockX, it.location.blockZ) }
    @EventHandler(priority = org.bukkit.event.EventPriority.HIGHEST, ignoreCancelled = false)
    fun controlClicked(event: org.bukkit.event.player.PlayerInteractEvent) {
        if (event.action != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK || event.hand != org.bukkit.inventory.EquipmentSlot.HAND) return
        val player = event.player
        if (!ready() || placement.selection(player) != null || placement.preview(player) != null) return
        val block = event.clickedBlock ?: return
        val point = CivPosition(block.x, block.y, block.z)
        if (!protection.isControl(block.world.uid, point)) return
        val autonomous = cities.values.firstOrNull { it.autonomy != null && it.worldId == block.world.uid &&
            it.buildings.any { b -> b.control == point } }
        if (autonomous != null) {
            event.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY)
            event.setUseItemInHand(org.bukkit.event.Event.Result.DENY)
            if (!player.hasPermission("arccivs.use") || !::ui.isInitialized) return
            val building = autonomous.buildings.first { it.control == point }
            tasks.runSync { if (player.isOnline && ready()) ui.openBuildingInspection(player, autonomous.id, building.id) }
            return
        }
        val city = city(player)?.takeIf { it.worldId == block.world.uid } ?: return
        val building = city.buildings.firstOrNull { it.control == point } ?: return
        event.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY)
        event.setUseItemInHand(org.bukkit.event.Event.Result.DENY)
        if (!player.hasPermission("arccivs.use") || !::ui.isInitialized) return
        tasks.runSync {
            if (player.isOnline && ready()) {
                if (building.type == BuildingType.TOWN_HALL) ui.open(player)
                else ui.openBuilding(player, city.id, building.id)
            }
        }
    }

    internal fun saveCapturedCity(plan: CivPlacementPlan, bytes: ByteArray, city: Settlement): CompletableFuture<Settlement> =
        store.saveSchematic(plan.id, bytes).thenCompose { store.savePlan(plan) }.thenCompose { store.save(city) }
    override fun tradeView(player: Player, cityId: UUID): CivTradeView {
        requireReady(player)
        val city = cities[cityId] ?: throw CivsRejection("city-not-found")
        rejectIf(cityId in unhealthy || cityId in busy, "city-busy")
        return tradeView(player, city)
    }

    private fun tradeView(player: Player, city: Settlement): CivTradeView {
        val cityId = city.id
        val market = CivsTrade.checkAccess(city, player)
        val snapshot = supply.observation(cityId)
        val observation = snapshot?.inputKey as? CivSupplyObservation
        val fresh = snapshot != null && observation != null && CivsAutoSupplies.observed(city, snapshot) &&
            storage.supplyCaptureCurrent(city, observation.capture, requireComplete = true)
        val stock = storage.tradeStock(city, market.id)
        if (!fresh) supply.request(cityId)
        return CivTradeView(cityId, city.name, market.id, stock["EMERALD"] ?: 0L,
            if (fresh) CivsTrade.offers(city, requireNotNull(snapshot), stock) else emptyList(), refreshing = !fresh)
    }

    override fun trade(player: Player, cityId: UUID, offer: CivTradeOffer): CompletableFuture<Unit> =
        action("settlement_trade", player, "city" to cityId, "material" to offer.material, "direction" to offer.direction) {
            val view = tradeView(player, cityId)
            rejectIf(view.refreshing, "trade-refreshing")
            rejectIf(offer !in view.offers, "trade-offer-changed")
            inventoryMutation(cityId, { city ->
                val current = tradeView(player, cityId)
                rejectIf(current.refreshing || offer !in current.offers, "trade-offer-changed")
                storage.prepareTrade(city, player, offer)
            }, sourcePlayer = player, trading = true, freshAdmission = { city ->
                requireReady(player)
                val current = tradeView(player, city)
                rejectIf(current.refreshing || offer !in current.offers, "trade-offer-changed")
            }) { city, inventory ->
                city.copy(inventory = inventory, revision = Math.addExact(city.revision, 1))
            }.thenApply {
                supply.request(cityId)
                Unit
            }
        }

    internal fun managed(player: Player, allowDeletion: Boolean = false): Settlement {
        requireReady(player)
        val city = city(player) ?: throw membership.remoteCity(player)?.let {
            CivsRejection("remote-city", mapOf("server" to it.server.value))
        } ?: CivsRejection("no-city")
        rejectIf(city.id in unhealthy, "storage-unavailable")
        rejectIf(city.pendingDeletion != null && !allowDeletion, "deletion-pending")
        return city
    }
    internal fun requireReady(player: Player) {
        checkMain()
        rejectIf(!ready(), "not-ready")
        rejectIf(!player.hasPermission("arccivs.use"), "not-authorized")
    }
    internal fun near(player: Player, worldId: UUID, point: CivPosition) {
        rejectIf(player.world.uid != worldId || player.location.toVector().distanceSquared(org.bukkit.util.Vector(point.x.toDouble(), point.y.toDouble(), point.z.toDouble())) > 96.0 * 96.0, "too-far")
    }
    internal fun updateHealth() {
        health = RuntimeHealthContribution(
            state = when { closed || !initialized && !loading -> RuntimeHealthState.DOWN; loading -> RuntimeHealthState.STARTING; unhealthy.isNotEmpty() -> RuntimeHealthState.DEGRADED; else -> RuntimeHealthState.UP },
            recoveryBacklog = cities.values.count { it.construction != null } + unhealthy.count { it !in cities },
            activeLeases = placement.previewCount + placement.selectionCount + construction.activeCount + chunkLoading.retainedChunks,
            schemas = mapOf("city" to 1, "plan" to 1),
            dependencies = mapOf("storage" to (initialized && unhealthy.isEmpty())),
        )
    }
    internal fun <T> tracked(): CompletableFuture<T> = CompletableFuture<T>().also(::track)
    internal fun track(future: CompletableFuture<*>) {
        completions += future
        future.whenComplete { _, _ -> if (Bukkit.isPrimaryThread()) completions -= future else tasks.runSync { completions -= future } }
    }
    internal fun <T> action(name: String, player: Player? = null, vararg fields: Pair<String, Any?>,
        block: () -> CompletableFuture<T>): CompletableFuture<T> {
        checkMain()
        val id = UUID.randomUUID()
        val started = System.nanoTime()
        val actor = player?.let(CivsDiagnostics::actor) ?: emptyArray()
        CivsDiagnostics.event("operation_start", "operation" to name, "request" to id, *actor, *fields)
        val result = try { block() } catch (error: Exception) { CompletableFuture.failedFuture(error) }
        return result.whenComplete { _, failure ->
            val rejection = CivsDiagnostics.rejection(failure)
            val rejectionSource = if (name == "deliver") CivsDiagnostics.rejectionSource(failure) else null
            if (failure != null && rejection == null) CivsDiagnostics.record(Level.WARNING,
                fields.firstOrNull { it.first == "city" }?.second as? UUID,
                "ArcCivs operation $name failed (request=$id)", plugin.logger, failure)
            CivsDiagnostics.event("operation_end", "operation" to name, "request" to id, *actor, *fields,
                "outcome" to if (failure == null) "success" else if (rejection != null) "rejected" else "failed",
                "reason" to rejection?.reason, "detail" to rejection?.values,
                *rejectionSource?.let { arrayOf("rejection_source" to it) }.orEmpty(),
                "cause" to CivsDiagnostics.cause(failure)?.javaClass?.simpleName,
                "duration_ms" to (System.nanoTime() - started) / 1_000_000)
        }
    }

    /** Queue intent, then re-read authority, position and stock in the action's normal entrypoint. */
    internal fun <T> cityAction(name: String, player: Player, vararg fields: Pair<String, Any?>,
        allowDeletion: Boolean = false, block: (Settlement) -> CompletableFuture<T>): CompletableFuture<T> {
        val inspected = runCatching { managed(player, allowDeletion).id }.getOrNull()
        val context = if (fields.none { it.first == "city" } && inspected != null) arrayOf("city" to inspected, *fields) else fields
        return action(name, player, *context) {
            val cityId = managed(player, allowDeletion).id
            afterCityAvailable(cityId) {
                rejectIf(!player.isOnline, "player-offline")
                val current = managed(player, allowDeletion)
                rejectIf(current.id != cityId, "stale-city")
                block(current)
            }
        }
    }
    private fun rejectIf(condition: Boolean, reason: String) { if (condition) throw CivsRejection(reason) }
    internal fun now() = clock()
    internal fun log(context: String, error: Throwable, cityId: UUID? = null) =
        CivsDiagnostics.record(Level.WARNING, cityId, "ArcCivs could not $context", plugin.logger, error)
    internal fun checkMain() = check(Bukkit.isPrimaryThread()) { "ArcCivs authority must run on Paper's main thread" }

    @EventHandler fun quit(event: PlayerQuitEvent) {
        placement.cancelPreview(event.player.uniqueId, "logout")
        boundary.clear(event.player.uniqueId)
        membership.forget(event.player.uniqueId)
    }
    @EventHandler fun worldChanged(event: PlayerChangedWorldEvent) { placement.cancelPreview(event.player.uniqueId, "world-changed"); boundary.clear(event.player.uniqueId) }

    override fun close() {
        if (closed) return
        closed = true
        initialized = false
        fieldWork.cancel()
        maintenance.cancel()
        villageSites.close()
        layoutDebug.close()
        planBoardSnapshots.close()
        planBoardDrain = runCatching { planBoards.closeAsync() }
            .getOrElse { CompletableFuture.failedFuture(it) }
        autonomousDevelopment.cancel()
        workstations.close()
        controlRelocations.close()
        vegetation.close()
        roadMaintenance.clear()
        cityPlans.clear()
        settlementFrames.clear()
        supply.close()
        HandlerList.unregisterAll(this)
        lastInjury.clear()
        construction.close()
        citizenDrain = runCatching { citizens.closeAsync() }
            .getOrElse { CompletableFuture.failedFuture(it) }
        storage.cancelCollectedPersistence()
        runCatching { chunkLoading.close() }.onFailure { log("release settlement chunks", it) }
        testingPermissions.close()
        physics.close()
        autonomousPlacement.close()
        world.close()
        HandlerList.unregisterAll(protection)
        HandlerList.unregisterAll(forestryLeafLoot)
        plugin.server.servicesManager.unregister(ArcBlockProtectionService::class.java, sharedProtection)
        renderer.close()
        boundary.close()
        storage.close()
        controlInstallations.clear()
        placement.clearPreviewsAndSelections()
        membership.clear()
        placement.clearLoads()
        completions.toList().forEach { it.completeExceptionally(CivsRejection("not-ready")) }
        completions.clear()
        cityAvailability.clear()
        buildingRequests.clearAccepted()
        updateHealth()
    }

    fun drained(): CompletableFuture<Void> = CompletableFuture.allOf(renderer.drained(), boundary.drained(), citizenDrain,
        supply.drained(), layoutDebug.drained(), planBoardDrain, planBoardSnapshots.drained(), controlRelocations.drained())

    internal fun reserveCity(cityId: UUID) { busy += cityId }
    internal fun releaseCity(cityId: UUID) { busy -= cityId }
    internal fun quarantineCity(cityId: UUID) { unhealthy += cityId }
    internal fun invalidateReadiness(reason: String? = null) {
        initialized = false
        if (reason != null) loadFailure = reason
    }
    internal fun commitCapturedRecord(city: Settlement): CompletableFuture<Settlement> = store.save(city)
    internal fun deleteRecord(city: Settlement): CompletableFuture<Unit> = store.delete(city)

    internal fun repairBuildingStorage(cityId: UUID, buildingId: UUID): CompletableFuture<Map<String, Int>> = storageActions.repairBuildingStorage(cityId, buildingId)

    internal fun repairMineOpening(cityId: UUID, buildingId: UUID): CompletableFuture<Map<String, Any?>> =
        action("mine_opening_repair", null, "city" to cityId, "building" to buildingId) {
            afterCityAvailable(cityId) { mineMaintenance.request(cityId, buildingId) }
        }

    internal fun repairAuthoredVegetation(cityId: UUID, buildingId: UUID, region: CivBox): CompletableFuture<Map<String, Any?>> =
        action("authored_vegetation_repair", null, "city" to cityId, "building" to buildingId) {
            afterCityAvailable(cityId) { authoredVegetationRepair.request(cityId, buildingId, region) }
        }

    internal fun repairPlatformEdge(cityId: UUID, buildingId: UUID, window: CivPlatformEdgeWindow, proof: String?):
        CompletableFuture<Map<String, Any?>> =
        action("platform_edge_repair", null, "city" to cityId, "building" to buildingId, "apply" to (proof != null)) {
            afterCityAvailable(cityId) { platformEdgeMaintenance.request(cityId, buildingId, window, proof) }
        }

    internal fun refitWarehouse(cityId: UUID, buildingId: UUID, proof: String?): CompletableFuture<Map<String, Any?>> =
        action("warehouse_refit", null, "city" to cityId, "warehouse" to buildingId, "apply" to (proof != null)) {
            warehouseMaintenance.request(cityId, buildingId, proof)
        }

    internal fun refitGate(cityId: UUID, gateId: UUID, proof: String?): CompletableFuture<Map<String, Any?>> =
        action("gate_refit", null, "city" to cityId, "gate" to gateId, "apply" to (proof != null)) {
            gateMaintenance.request(cityId, gateId, proof)
        }

    internal fun infillWall(cityId: UUID, gateId: UUID, wallId: UUID, proof: String?): CompletableFuture<Map<String, Any?>> =
        action("wall_infill", null, "city" to cityId, "gate" to gateId, "wall" to wallId, "apply" to (proof != null)) {
            checkMain()
            rejectIf(!ready(), "not-ready")
            rejectIf(cityId in busy || cityId in unhealthy || inventoryJournal.pending(cityId) || construction.isPlacing(cityId), "city-busy")
            val city = cities[cityId] ?: throw CivsRejection("no-city")
            rejectIf(city.autonomy?.paused != false || city.pendingDeletion != null, "stale-development")
            rejectIf(proof != null && !proof.matches(Regex("[0-9a-f]{64}")), "wall-infill-invalid-proof")
            val target = CivsWallInfill.target(city, gateId, wallId)
            val result = tracked<Map<String, Any?>>()
            reserveCity(cityId)
            var reserved = true
            fun release() { if (reserved) { reserved = false; releaseCity(cityId) } }
            fun current() { rejectIf(!ready() || cities[cityId] != city || construction.isPlacing(cityId), "stale-city") }
            fun fail(error: Throwable) { release(); result.completeExceptionally(error); updateHealth() }
            val pendingIds = (city.buildings.filter { it.phase == BuildingPhase.SITE }.map { it.id } +
                city.constructionOrders().map(CivConstruction::id) + city.constructionQueue.orEmpty().mapNotNull { id ->
                    city.building(id)?.takeIf { it.phase == BuildingPhase.ACTIVE && city.constructionOrder(id) == null }?.let(::queuedDesignId)
                }).distinct()
            val pending = pendingIds.map(store::loadPlan)
            val preparation = CompletableFuture.allOf(*pending.toTypedArray()).thenApply {
                pending.mapIndexed { index, loaded ->
                    val plan = loaded.join() ?: throw CivsRejection("wall-infill-source-missing")
                    rejectIf(plan.id != pendingIds[index] || plan.cityId != city.id || plan.worldId != city.worldId,
                        "wall-infill-source-missing")
                    plan
                }
            }.thenCompose { accepted -> autonomousPlacement.wallInfill(city, gateId, wallId, accepted) }
            preparation.whenCompleteSync(tasks) prepared@ { design, failure ->
                if (failure != null) { fail(failure); return@prepared }
                runCatching {
                    current()
                    val proposal = requireNotNull(design)
                    val b = proposal.blueprint
                    world.captureAutonomousSite(city.id, city.owner, city.worldId, b.building, b.cells, proposal.terrain)
                        .whenCompleteSync(tasks) captured@ { native, captureFailure ->
                            if (captureFailure != null) { fail(captureFailure); return@captured }
                            runCatching {
                                current()
                                val plan = requireNotNull(native).copy(id = b.building.id, capturedSha256 = b.snapshot.fileSha256)
                                val actualProof = CivsWallInfill.proof(city, target, plan)
                                val summary = linkedMapOf<String, Any?>("city" to cityId, "gate" to gateId, "wall" to wallId,
                                    "building" to b.building.id, "bounds" to b.building.bounds, "entrance" to b.building.entrance,
                                    "proof" to actualProof, "source_sha256" to b.snapshot.fileSha256,
                                    "materials" to CivsMaterials.required(plan).toSortedMap(), "structural_materials" to b.materials.toSortedMap(),
                                    "route_cells" to plan.terrain?.route.orEmpty().size,
                                    "terrain_changed_cells" to plan.terrain?.blocks.orEmpty().count { it.before != it.after },
                                    "current_order" to city.construction?.id, "existing_order_unchanged" to true,
                                    "queued" to false, "phase" to "unaccepted", "revision" to city.revision)
                                if (proof == null) {
                                    release(); result.complete(summary + ("state" to "preview")); return@captured
                                }
                                rejectIf(proof != actualProof, "wall-infill-stale-preview")
                                // The ordinary owner recaptures and saves this exact paid SITE. It never marks it built.
                                release()
                                // Explicit queue admission preserves upkeep priority at the existing queue activation guard.
                                buildingRequests.commitAutonomousDesign(city, proposal, plan)
                                    .whenCompleteSync(tasks) { _, commitFailure ->
                                        if (commitFailure != null) fail(commitFailure)
                                        else {
                                            val saved = requireNotNull(cities[cityId])
                                            result.complete(summary + mapOf("state" to "queued", "queued" to true,
                                                "phase" to saved.building(b.building.id)?.phase?.name,
                                                "revision" to saved.revision,
                                                "existing_order_unchanged" to (saved.construction == city.construction)))
                                        }
                                    }
                            }.onFailure(::fail)
                        }
                }.onFailure(::fail)
            }
            result
        }

    internal fun armNavigationDebug(city: UUID, worker: UUID, cycle: Long, goal: CivPosition,
        save: (CitizenNavigationDebugFrame) -> CompletableFuture<Map<String, Any?>>): CitizenNavigationDebugArm {
        check(org.bukkit.Bukkit.isPrimaryThread())
        if (!ready()) throw CivsRejection("not-ready")
        return citizens.armNavigationDebug(city, worker, cycle, goal, save)
    }

    fun debugLayout(cityId: UUID, terrain: Boolean): CompletableFuture<Map<String, Any?>> = diagnostics.debugLayout(cityId, terrain)

    internal fun debugTerrainAt(cityId: UUID, workerId: UUID, origin: CivPosition): Map<String, Any?> = diagnostics.debugTerrainAt(cityId, workerId, origin)

    internal fun operatorSnapshot(): Map<String, Any?> = diagnostics.summary() + mapOf(
        "maximum_cities" to settings.maximumCities, "maximum_npcs" to settings.maximumNpcs,
        "max_navigation_jobs" to settings.navigation.maximumJobs, "native_budget_ms" to settings.navigation.nativeBudgetMillis,
        "lab" to labBackend, "checkpoints" to checkpointDebug(),
    )

    fun debugState(system: String, cityId: UUID?, workerId: UUID?): Map<String, Any?> = diagnostics.debugState(system, cityId, workerId)

    internal fun checkpointDebug(): Map<String, Any> = store.checkpointStats().let { stats -> mapOf(
        "interval_seconds" to CivsStore.CHECKPOINT_INTERVAL_MILLIS / 1_000,
        "dirty_cities" to stats.dirtyCities,
        "full_city_writes" to stats.fullCityWrites.values.sum(),
        "full_city_writes_by_reason" to stats.fullCityWrites.mapKeys { it.key.name.lowercase() },
        "measurement" to "last-published-storage-lane-snapshot",
    ) }

    override fun remoteCity(player: Player): CivsNetworkCity? = membership.remoteCity(player)

    override fun memberName(city: Settlement, memberId: UUID): String = membership.memberName(city, memberId)

    override fun refreshCity(player: Player): CompletableFuture<Unit> = membership.refreshCity(player)

    override fun transferHome(player: Player): CompletableFuture<Unit> = membership.transferHome(player)

    override fun visitVillage(player: Player, cityId: UUID): CompletableFuture<Unit> =
        action("visit_village", player, "city" to cityId) {
            requireReady(player)
            villageTravel.visit(player, cityId).also(::track)
        }

    override fun quarryStock(city: Settlement, miners: List<CivWorker>): CivsQuarryStock? {
        if (cities[city.id] !== city || city.autonomy?.paused != false || city.id in busy || city.id in unhealthy) return null
        return supply.quarryStock(city, miners, storage::supplyReviewUnchanged)
    }

    override fun workerStatus(workerId: UUID): String = diagnostics.workerStatus(workerId)
    override fun workerActivity(cityId: UUID, workerId: UUID): CivsWorkerActivity = diagnostics.workerActivity(cityId, workerId)

    override fun residentGreeting(cityId: UUID, workerId: UUID, playerId: UUID): String? =
        citizens.news.greeting(cityId, workerId, playerId)

    override fun workerStatusInputs(workerId: UUID): List<String> = diagnostics.workerStatusInputs(workerId)

    override fun buildingStatus(buildingId: UUID): String = diagnostics.buildingStatus(buildingId)
    override fun buildingStatus(cityId: UUID, buildingId: UUID): String = diagnostics.buildingStatus(cityId, buildingId)

    override fun preview(player: Player): CivsPreviewView? = placement.preview(player)

    override fun selection(player: Player): CivsSelectionView? = placement.selection(player)

    override fun beginFoundingSelection(player: Player, name: String, style: String): CompletableFuture<Unit> = placement.beginFoundingSelection(player, name, style)

    override fun beginAutonomousSelection(player: Player, name: String, style: String): CompletableFuture<Unit> = placement.beginAutonomousSelection(player, name, style)

    override fun nextAutonomyGoal(cityId: UUID): CivAutonomyGoal? = diagnostics.nextAutonomyGoal(cityId)

    override fun autonomyStatus(cityId: UUID): CivsAutonomyView? = diagnostics.autonomyStatus(cityId)

    override fun research(player: Player, cityId: UUID): CivResearchView = cityResearch.research(player, cityId)

    override fun industry(player: Player, cityId: UUID): CivIndustryView = cityResearch.industry(player, cityId)

    override fun beginResearch(player: Player, cityId: UUID, research: CivResearchId): CompletableFuture<Unit> = cityResearch.beginResearch(player, cityId, research)

    override fun setResearchPaused(player: Player, cityId: UUID, projectId: UUID, paused: Boolean): CompletableFuture<Unit> = cityResearch.setResearchPaused(player, cityId, projectId, paused)

    override fun beginBuildingSelection(player: Player, type: BuildingType): CompletableFuture<Unit> = placement.beginBuildingSelection(player, type)

    override fun beginBuildingSelection(player: Player, type: BuildingType, style: String): CompletableFuture<Unit> = placement.beginBuildingSelection(player, type, style)

    override fun beginBlueprintSelection(player: Player, type: BuildingType, style: String, entryId: String): CompletableFuture<Unit> = placement.beginBlueprintSelection(player, type, style, entryId)

    override fun beginPlanBoardSelection(player: Player, cityId: UUID): CompletableFuture<Unit> = placement.beginPlanBoardSelection(player, cityId)

    override fun selectGround(player: Player, selectionId: UUID, target: CivsGroundTarget): CompletableFuture<Unit> = placement.selectGround(player, selectionId, target)

    override fun cancelSelection(player: Player, reason: String) = placement.cancelSelection(player, reason)

    override fun upgradeBuilding(player: Player, buildingId: UUID): CompletableFuture<Unit> = buildingRequests.upgradeBuilding(player, buildingId)

    override fun rotatePreview(player: Player, degrees: Int): CompletableFuture<Unit> = placement.rotatePreview(player, degrees)

    override fun movePreview(player: Player): CompletableFuture<Unit> = placement.movePreview(player)

    override fun movePreview(player: Player, target: CivsGroundTarget): CompletableFuture<Unit> = placement.movePreview(player, target)

    override fun nudgePreview(player: Player, direction: CivsPreviewMove): CompletableFuture<Unit> = placement.nudgePreview(player, direction)

    override fun cancelPreview(player: Player) = placement.cancelPreview(player)

    override fun confirmPreview(player: Player): CompletableFuture<Unit> = buildingRequests.confirmPreview(player)

    override fun buildingMaterials(player: Player, buildingId: UUID): CompletableFuture<Map<String, Long>> = storageActions.buildingMaterials(player, buildingId)

    override fun supplyConstruction(player: Player, buildingId: UUID): CompletableFuture<CivsSupplyResult> = storageActions.supplyConstruction(player, buildingId)

    override fun supplyConstruction(player: Player, buildingId: UUID, hutId: UUID): CompletableFuture<CivsSupplyResult> = storageActions.supplyConstruction(player, buildingId, hutId)

    override fun grantConstructionMaterials(player: Player, buildingId: UUID): CompletableFuture<CivsSupplyResult> = storageActions.grantConstructionMaterials(player, buildingId)

    override fun grantConstructionMaterials(player: Player, buildingId: UUID, hutId: UUID): CompletableFuture<CivsSupplyResult> = storageActions.grantConstructionMaterials(player, buildingId, hutId)

    override fun supplyBuilderMaterials(player: Player, workerId: UUID): CompletableFuture<CivsSupplyResult> = storageActions.supplyBuilderMaterials(player, workerId)

    override fun grantBuilderMaterials(player: Player, workerId: UUID): CompletableFuture<CivsSupplyResult> = storageActions.grantBuilderMaterials(player, workerId)

    override fun startBuilding(player: Player, buildingId: UUID): CompletableFuture<Unit> = buildingRequests.startBuilding(player, buildingId)

    override fun addMember(player: Player, name: String): CompletableFuture<Unit> = membership.addMember(player, name)

    override fun removeMember(player: Player, memberId: UUID): CompletableFuture<Unit> = membership.removeMember(player, memberId)

    internal fun productionOrder(city: Settlement, worker: CivWorker): CivProductionOrder? = residentSupplies.productionOrder(city, worker)
    internal fun forestrySurplusDebug(cityId: UUID?): Map<String, Any?> = residentSupplies.forestrySurplusDebug(cityId)
    internal fun researchAdmissionDebug(city: Settlement): Map<String, Any?> = cityResearch.admissionDebug(city)

    internal fun craftPlan(city: Settlement, worker: CivWorker): CivCraftJob? = residentSupplies.craftPlan(city, worker)

    internal fun craftRequired(city: Settlement, buildingId: UUID): Map<String, Long> = residentSupplies.craftRequired(city, buildingId)

    internal fun upkeepSupplyRequests(city: Settlement, stock: (UUID) -> Map<String, Long>): List<CivSupplyRequest> = residentSupplies.upkeepSupplyRequests(city, stock)

    internal fun productionReady(city: Settlement, worker: CivWorker): Boolean = residentSupplies.productionReady(city, worker)

    internal fun workStatusInputs(city: Settlement, worker: CivWorker): List<String> = residentSupplies.workStatusInputs(city, worker)

    /** Fresh accepted native capacity, never inferred from an empty/stale supply result. */
    private fun storagePriority(city: Settlement): BuildingType? {
        if (city.autonomy?.requestedWorkshop != null) return null
        val snapshot = supply.observation(city.id)
        val capture = (snapshot?.inputKey as? CivSupplyObservation)?.capture
        if (snapshot == null || !CivsAutoSupplies.observed(city, snapshot) || capture?.complete != true) {
            requestSupplyEvidence(city.id)
            return null
        }
        val priority = CivsAutonomy.missingConsumer(city, snapshot) ?: run {
            val warehouses = city.buildings.filter { it.type == BuildingType.WAREHOUSE && it.phase == BuildingPhase.ACTIVE }
            if (warehouses.isEmpty() || warehouses.any { (capture.stores[it.id]?.capacity?.emptySlots ?: Int.MAX_VALUE) > 2 })
                return null
            BuildingType.WAREHOUSE
        }
        val age = capture.startedAtMillis?.let { now() - it }
        if (age != null && age in 0L..10_000L && storage.supplyCaptureCurrent(city, capture, requireComplete = true)) return priority
        requestSupplyEvidence(city.id)
        return null
    }

    internal fun requireAutonomousStorage(city: Settlement, buildingId: UUID? = null) = residentSupplies.requireAutonomousStorage(city, buildingId)

    internal fun workInputsReady(city: Settlement, worker: CivWorker): Boolean = residentSupplies.workInputsReady(city, worker)
    internal fun builderSuppliesDue(city: Settlement, worker: CivWorker): Boolean = residentSupplies.builderSuppliesDue(city, worker)

    internal fun residentSupplySource(city: Settlement, worker: CivWorker): UUID? = residentSupplies.residentSupplySource(city, worker)

    internal fun pickupResidentFood(cityId: UUID, workerId: UUID, source: CivResidentFoodSource): CompletableFuture<Settlement> = residentSupplies.pickupResidentFood(cityId, workerId, source)

    internal fun deliverTavernMeal(cityId: UUID, delivery: CivTavernDelivery): CompletableFuture<Settlement> = residentSupplies.deliverTavernMeal(cityId, delivery)

    internal fun returnResidentOutputs(cityId: UUID, workerId: UUID, buildingId: UUID): CompletableFuture<Settlement> = residentSupplies.returnResidentOutputs(cityId, workerId, buildingId)

    internal fun prepareResidentSupplies(cityId: UUID, workerId: UUID, buildingId: UUID, craftJobId: UUID? = null): CompletableFuture<Settlement> = residentSupplies.prepareResidentSupplies(cityId, workerId, buildingId, craftJobId)

    internal fun courierPlan(city: Settlement, worker: CivWorker): CivCourierPlan? = cargoRequests.courierPlan(city, worker)

    internal fun pickupCargo(cityId: UUID, workerId: UUID, requested: CivCargo): CompletableFuture<Settlement> = cargoRequests.pickupCargo(cityId, workerId, requested)

    internal fun dropoffCargo(cityId: UUID, workerId: UUID, requested: CivCargo, destinationId: UUID): CompletableFuture<Settlement> = cargoRequests.dropoffCargo(cityId, workerId, requested, destinationId)

    internal fun collectionAvailable(cityId: UUID): Boolean = cargoRequests.collectionAvailable(cityId)

    internal fun collectedHome(city: Settlement, worker: CivWorker): CivCollectedHome? = cargoRequests.collectedHome(city, worker)

    internal fun pickupGround(cityId: UUID, workerId: UUID, entities: List<UUID>): CompletableFuture<Settlement> = cargoRequests.pickupGround(cityId, workerId, entities)

    internal fun depositCollected(cityId: UUID, workerId: UUID, destination: CivPosition?): CompletableFuture<Settlement> = cargoRequests.depositCollected(cityId, workerId, destination)

    override fun availableMaterials(player: Player): Map<String, Long> = storageActions.availableMaterials(player)
    override fun availableMaterialsView(player: Player): CompletableFuture<CivsMaterialsView> = storageActions.availableMaterialsView(player)

    override fun constructionAvailable(player: Player, buildingId: UUID): Map<String, Long> = storageActions.constructionAvailable(player, buildingId)

    override fun localMaterials(player: Player, buildingId: UUID): Map<String, Long> = storageActions.localMaterials(player, buildingId)

    override fun supplyRequests(player: Player): List<CivSupplyRequest> = storageActions.supplyRequests(player)

    override fun carpentry(player: Player, buildingId: UUID): CivCarpentryView? = storageActions.carpentry(player, buildingId)

    override fun setStorageMode(player: Player, mode: CivStorageMode): CompletableFuture<Unit> = storageActions.setStorageMode(player, mode)

    override fun materializeStorage(player: Player): CompletableFuture<Unit> = storageActions.materializeStorage(player)

    override fun inspectBuilding(player: Player, cityId: UUID, buildingId: UUID): Settlement = storageActions.inspectBuilding(player, cityId, buildingId)

    override fun openBuildingInventory(player: Player, cityId: UUID, buildingId: UUID): CompletableFuture<Unit> = storageActions.openBuildingInventory(player, cityId, buildingId)

    override fun inspectionMaterials(player: Player, cityId: UUID, buildingId: UUID): Map<String, Long> = storageActions.inspectionMaterials(player, cityId, buildingId)

    override fun openBuildingInventory(player: Player, buildingId: UUID): CompletableFuture<Unit> = storageActions.openBuildingInventory(player, buildingId)

    override fun buildingControl(player: Player, buildingId: UUID): CompletableFuture<CivPosition> = storageActions.buildingControl(player, buildingId)

    override fun relocateControl(player: Player, buildingId: UUID, expectedTarget: CivPosition): CompletableFuture<Unit> = storageActions.relocateControl(player, buildingId, expectedTarget)

    override fun depositMaterials(player: Player, buildingId: UUID): CompletableFuture<Unit> = storageActions.depositMaterials(player, buildingId)

    override fun withdrawMaterial(player: Player, buildingId: UUID, material: String): CompletableFuture<Unit> = storageActions.withdrawMaterial(player, buildingId, material)

    override fun registerContainer(player: Player): CompletableFuture<Unit> = storageActions.registerContainer(player)

    override fun unregisterContainer(player: Player, position: CivPosition): CompletableFuture<Unit> = storageActions.unregisterContainer(player, position)

    override fun setProduction(player: Player, buildingId: UUID, material: String): CompletableFuture<Unit> = storageActions.setProduction(player, buildingId, material)

    override fun setForesterSpecies(player: Player, cityId: UUID, buildingId: UUID, material: String): CompletableFuture<Unit> = storageActions.setForesterSpecies(player, cityId, buildingId, material)

    override fun deleteCity(player: Player, expectedCityId: UUID, confirmationName: String): CompletableFuture<Unit> = deletion.deleteCity(player, expectedCityId, confirmationName)

    override fun deleteBuilding(player: Player, expectedCityId: UUID, buildingId: UUID): CompletableFuture<Unit> = deletion.deleteBuilding(player, expectedCityId, buildingId)

    internal fun prepareTestingConstructionSupplies(cityId: UUID): CompletableFuture<Settlement> = residentSupplies.prepareTestingConstructionSupplies(cityId)

    companion object {
        internal fun areasOverlap(a: CivPosition, ar: Int, b: CivPosition, br: Int): Boolean =
            kotlin.math.abs(a.x.toLong() - b.x) <= ar.toLong() + br && kotlin.math.abs(a.z.toLong() - b.z) <= ar.toLong() + br
    }
}
