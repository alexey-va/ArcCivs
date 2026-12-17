package ru.arc.civs

import org.bukkit.entity.Player
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

internal class CivsBuildingRequests(
    private val authority: CivsService,
    private val records: CivsCityRecords,
    private val placementOwner: () -> CivsPlacementSession,
    private val storageActionsOwner: () -> CivsStorageActions,
    private val membershipOwner: () -> CivsCityMembership,
    private val tasks: LifecycleTaskScope,
    private val settings: CivsSettings,
    private val store: CivsStore,
    private val blueprints: CivsBlueprints,
    private val executor: Executor,
    private val world: CivsWorld,
    private val autonomousPlacement: CivsAutonomousPlacement,
    private val controlInstallations: CivsControlInstallations,
    private val construction: CivsConstructionRuntime,
) {
    private val placement get() = placementOwner()
    private val storageActions get() = storageActionsOwner()
    private val membership get() = membershipOwner()
    private val pendingConfirmations = mutableMapOf<UUID, CompletableFuture<Unit>>()
    private val pendingBuildingOrders = mutableMapOf<Pair<UUID, UUID>, CompletableFuture<Unit>>()
    private val pendingFounders = mutableMapOf<UUID, FoundingReservation>()
    private data class FoundingReservation(val cityId: UUID, val worldId: UUID, val center: CivPosition)

    fun foundingPending(playerId: UUID): Boolean = playerId in pendingFounders
    val founderCount get() = pendingFounders.size
    val confirmationCount get() = pendingConfirmations.size
    val orderCount get() = pendingBuildingOrders.size
    fun clearAccepted() { pendingConfirmations.clear(); pendingBuildingOrders.clear() }

    fun requireFounder(player: Player, autonomous: Boolean = false) {
        rejectIf(autonomous && !player.hasPermission("arccivs.admin"), "not-authorized")
        rejectIf(!autonomous && (authority.city(player) != null || membership.remoteCity(player) != null) || player.uniqueId in pendingFounders, "already-member")
    }

    fun upgradeBuilding(player: Player, buildingId: UUID): CompletableFuture<Unit> = authority.action("upgrade_building", player, "building" to buildingId) {
        val city = authority.managed(player)
        val key = city.id to buildingId
        pendingBuildingOrders[key]?.takeUnless { it.isDone }?.let { return@action it }
        val building = city.building(buildingId) ?: throw CivsRejection("building-not-found")
        rejectIf(city.constructionOrder(buildingId) != null, "construction-busy")
        rejectIf(building.phase != BuildingPhase.ACTIVE, "invalid-building")
        rejectIf(building.level >= authority.maximumBuildingLevel(building), "invalid-level")
        CivsResearch.required(building.type, building.level + 1)?.let { rejectIf(!CivsResearch.has(city, it), "research-required") }
        rejectIf(building.type != BuildingType.TOWN_HALL && building.level >= city.level(), "town-hall-level-required")
        authority.near(player, city.worldId, building.entrance)
        if (buildingId in city.constructionQueue.orEmpty()) return@action CompletableFuture.completedFuture(Unit)
        rejectIf(pendingConfirmations[player.uniqueId]?.isDone == false, "city-busy")
        placement.cancelPreview(player.uniqueId, "upgrade-started")
        // Upgrades reuse immutable preparation and the durable order transaction, without a placement preview.
        val result = placement.prepare(player, city.id, city.name, CivsBlueprints.styleOf(building) ?: city.style, building.type, building.level + 1, building.id,
            building.anchor, true, building.rotation, fixedEntrance = building.entrance)
            .thenCompose { confirmPreview(player) }
        pendingBuildingOrders[key] = result
        result.whenCompleteSync(tasks) { _, failure ->
            if (pendingBuildingOrders[key] === result) {
                pendingBuildingOrders.remove(key)
                if (failure != null && placement.draft(player.uniqueId)?.let { it.upgrading && it.blueprint.building.id == buildingId } == true)
                    placement.cancelPreview(player.uniqueId, "upgrade-failed")
            }
        }
        result
    }

    fun confirmPreview(player: Player): CompletableFuture<Unit> = authority.action("confirm_preview", player) {
        val preview = placement.currentPreview(player)
        pendingConfirmations[player.uniqueId]?.takeUnless { it.isDone }?.let { return@action it }
        val result = if (preview.cityId == null) confirmPreview(player, preview)
        else authority.afterCityAvailable(preview.cityId) { confirmPreview(player, preview) }
        pendingConfirmations[player.uniqueId] = result
        result.whenCompleteSync(tasks) { _, _ ->
            if (pendingConfirmations[player.uniqueId] === result) pendingConfirmations.remove(player.uniqueId)
        }
        result
    }

    fun confirmPreview(player: Player, preview: CivsPlacementPreview): CompletableFuture<Unit> {
        rejectIf(placement.currentPreview(player) !== preview || !player.isOnline, "preview-expired")
        val blueprint = preview.blueprint
        rejectIf(blueprint.building.type.isInfrastructure, "invalid-building")
        val cityCenter = blueprint.building.control ?: blueprint.building.entrance
        authority.near(player, blueprint.worldId, blueprint.building.entrance)
        val cityId = preview.cityId ?: UUID.randomUUID()
        val previousCity = preview.cityId?.let { placement.managedPlacement(player, it, blueprint.building.type) }
        val queuedUpgrade = preview.upgrading && previousCity?.let {
            it.construction != null || it.constructionQueue.orEmpty().isNotEmpty()
        } == true
        if (preview.upgrading) {
            val existing = previousCity?.building(blueprint.building.id) ?: throw CivsRejection("building-not-found")
            rejectIf(existing.phase != BuildingPhase.ACTIVE || existing.level + 1 != blueprint.building.level, "invalid-building")
            rejectIf(previousCity.constructionOrder(existing.id) != null, "construction-busy")
            if (existing.id in previousCity.constructionQueue.orEmpty()) {
                placement.cancelPreview(player.uniqueId)
                return CompletableFuture.completedFuture(Unit)
            }
        }
        if (preview.upgrading && !queuedUpgrade && previousCity?.building(blueprint.building.id)?.control != blueprint.building.control) {
            return storageActions.relocateControl(player, blueprint.building.id, requireNotNull(blueprint.building.control))
                .thenCompose { authority.afterCityAvailable(cityId) { confirmPreview(player, preview) } }
        }
        rejectIf(cityId in records.busy || cityId in records.unhealthy, "city-busy")
        if (previousCity == null) {
            requireFounder(player, preview.autonomous)
            checkSettlementSpace(blueprint.worldId, cityCenter)
            pendingFounders[player.uniqueId] = FoundingReservation(cityId, blueprint.worldId, cityCenter)
        }
        authority.reserveCity(cityId)
        val result = authority.tracked<Unit>()
        val captureOwner = previousCity?.owner ?: player.uniqueId
        val previous = previousCity?.building(blueprint.building.id)
        val adminPlacement = previousCity == null && player.hasPermission("arccivs.admin")
        val capture = if (preview.upgrading && !queuedUpgrade) world.capture(cityId, captureOwner, blueprint.worldId,
            blueprint.building, blueprint.cells, previous, constructionStorage = true)
        else if (queuedUpgrade) world.captureSite(cityId, captureOwner, blueprint.worldId,
            blueprint.building, blueprint.cells, previous)
        else world.captureManualFoundation(cityId, captureOwner, blueprint.worldId, blueprint.building,
            blueprint.cells, executor, previous, autonomous = preview.autonomous, adminPlacement = adminPlacement).thenCompose { terrain ->
            if (preview.autonomous && !adminPlacement) world.captureAutonomousSite(cityId, captureOwner, blueprint.worldId,
                blueprint.building, blueprint.cells, terrain)
            else world.captureSite(cityId, captureOwner, blueprint.worldId, blueprint.building,
                blueprint.cells, previous, terrain, adminPlacement = adminPlacement)
        }
        capture.whenCompleteSync(tasks) { captured, captureFailure ->
            if (captureFailure != null) return@whenCompleteSync finishReservation(cityId, player.uniqueId, result, captureFailure)
            runCatching {
                rejectIf(!player.isOnline || placement.draft(player.uniqueId) !== preview, "preview-expired")
                authority.near(player, blueprint.worldId, blueprint.building.entrance)
                val placementCity = previousCity?.let {
                    placement.managedPlacement(player, it.id, blueprint.building.type).also { current -> rejectIf(current != it, "stale-city") }
                }
                val capturedPlan = requireNotNull(captured).copy(capturedSha256 = blueprint.snapshot.fileSha256,
                    adminPlacement = adminPlacement)
                if (preview.upgrading && !queuedUpgrade) {
                    startOrder(player.uniqueId, records.cities.getValue(cityId), capturedPlan, blueprint.sourceBytes, admit = { current ->
                        rejectIf(!player.isOnline || placement.currentPreview(player) !== preview ||
                            placement.managedPlacement(player, cityId, blueprint.building.type) != current, "preview-expired")
                        authority.near(player, blueprint.worldId, blueprint.building.entrance)
                    }).whenCompleteSync(tasks) { _, failure ->
                        if (failure == null) placement.cancelPreview(player.uniqueId)
                        finishReservation(cityId, player.uniqueId, result, failure)
                    }
                } else {
                    val control = if (queuedUpgrade || blueprint.building.type == BuildingType.DECORATION) null else controlInstallations.prepare(cityId, blueprint.worldId,
                        previousCity?.owner ?: player.uniqueId, blueprint.building, prepareApproach = capturedPlan.terrain == null)
                    // Queued upgrades have a separate immutable capture; the original SITE payload stays owned by its building.
                    val plan = capturedPlan.copy(id = if (queuedUpgrade) queuedUpgradeId(blueprint.building.id, blueprint.building.level)
                        else blueprint.building.id)
                    val placed = if (queuedUpgrade) CivsRules.enqueue(records.cities.getValue(cityId), player.uniqueId, blueprint.building.id)
                    else if (previousCity == null) {
                        checkSettlementSpace(blueprint.worldId, cityCenter, player.uniqueId)
                        requireFounderAfterCapture(player, preview.autonomous, adminPlacement)
                        CivsMembership.remember((if (preview.autonomous) CivsAutonomy::found else CivsRules::found).invoke(cityId, player.uniqueId, preview.cityName, blueprint.worldId,
                            cityCenter, settings.radius, preview.style, blueprint.building, authority.now()), mapOf(player.uniqueId to player.name))
                    } else if (placementCity?.autonomy != null) {
                        // Only managedPlacement's explicit Auto board branch may use the domain owner.
                        val site = CivsRules.placeSite(placementCity, placementCity.owner, blueprint.building)
                        CivsRules.enqueue(site, placementCity.owner, blueprint.building.id).copy(revision = placementCity.revision + 1)
                    } else CivsRules.placeSite(requireNotNull(placementCity), player.uniqueId, blueprint.building)
                    val next = if (control == null) placed else CivsRules.validate(placed.copy(pendingControls = placed.pendingControls.orEmpty() + control))
                    // File writes may finish after permissions or the selected city changed. Recheck on Main
                    // immediately before the city commit; other capture owners keep their existing save path.
                    store.saveSchematic(plan.id, blueprint.sourceBytes).thenCompose { store.savePlan(plan) }.thenCompose {
                        tasks.callSync {
                            rejectIf(!player.isOnline || placement.draft(player.uniqueId) !== preview, "preview-expired")
                            authority.requireReady(player)
                            authority.near(player, blueprint.worldId, blueprint.building.entrance)
                            if (placementCity == null) requireFounderAfterCapture(player, preview.autonomous, adminPlacement)
                            else rejectIf(placement.managedPlacement(player, cityId, blueprint.building.type) != placementCity, "stale-city")
                            authority.commitCapturedRecord(next)
                        }.thenCompose { it }
                    }.whenCompleteSync(tasks) { saved, saveFailure ->
                            if (saveFailure != null) {
                                val rejected = CivsDiagnostics.rejection(saveFailure)
                                if (rejected != null) {
                                    cleanupCaptured(plan.id).whenCompleteSync(tasks) { _, _ ->
                                        finishReservation(cityId, player.uniqueId, result, rejected)
                                    }
                                }
                                else {
                                    // Unknown commit outcomes keep the site capture for canonical recovery.
                                    authority.quarantineCity(cityId); authority.invalidateReadiness()
                                    authority.log("commit building design $cityId", saveFailure, cityId)
                                    finishReservation(cityId, player.uniqueId, result, CivsRejection("storage-unavailable"))
                                }
                            } else authority.publish(requireNotNull(saved)).whenCompleteSync(tasks) { _, publishFailure ->
                                if (publishFailure == null) {
                                    placement.cancelPreview(player.uniqueId)
                                    if (queuedUpgrade) {
                                        CivsDiagnostics.event("construction_enqueued", "city" to cityId, "building" to plan.building.id,
                                            "position" to (saved.constructionQueue.orEmpty().indexOf(plan.building.id) + 1), "upgrade" to true)
                                        finishReservation(cityId, player.uniqueId, result, null)
                                        return@whenCompleteSync
                                    }
                                    CivsDiagnostics.event("site_committed", "city" to cityId, "building" to plan.building.id,
                                        "control" to saved.building(plan.building.id)?.control)
                                    authority.releaseCity(cityId)
                                    runCatching { controlInstallations.install(cityId, plan.building.id) }.onSuccess { installed ->
                                        installed.whenCompleteSync(tasks) { _, controlFailure ->
                                            finishReservation(cityId, player.uniqueId, result, controlFailure)
                                        }
                                    }.onFailure { finishReservation(cityId, player.uniqueId, result, it) }
                                } else {
                                    authority.quarantineCity(cityId)
                                    finishReservation(cityId, player.uniqueId, result, publishFailure)
                                }
                            }
                        }
                }
            }.onFailure { finishReservation(cityId, player.uniqueId, result, it) }
        }
        return result
    }

    private fun requireFounderAfterCapture(player: Player, autonomous: Boolean = false, adminPlacement: Boolean = false) {
        rejectIf((autonomous || adminPlacement) && !player.hasPermission("arccivs.admin"), "not-authorized")
        rejectIf(!autonomous && (authority.city(player) != null || membership.remoteCity(player) != null), "already-member")
    }

    /** A searched town uses the ordinary SITE/grant/control transaction, with no manual administrator terrain bypass. */
    fun foundAutomatic(admission: CivVillageSiteAdmission): CompletableFuture<Settlement> {
        authority.checkMain()
        val proposed = admission.city
        val blueprint = admission.blueprint
        val hall = blueprint.building
        fun current() {
            rejectIf(!authority.ready() || !admission.current(), "not-ready")
            rejectIf(world.scanWorld(proposed.worldId)?.name !in settings.worlds, "world-not-allowed")
            rejectIf(!authority.testingAllowed(proposed), "not-authorized")
            rejectIf(proposed.id in records.unhealthy, "storage-unavailable")
        }
        current()
        records.cities[proposed.id]?.let { existing ->
            rejectIf(!CivsVillageSiteScoring.sameRequest(existing, proposed), "city-conflict")
            return CompletableFuture.completedFuture(existing)
        }
        rejectIf(proposed.autonomy == null || proposed.pendingDeletion != null || proposed.workers.isNotEmpty() ||
            proposed.construction != null || proposed.buildings.singleOrNull()?.id != hall.id ||
            proposed.worldId != blueprint.worldId || proposed.owner in pendingFounders || proposed.id in records.busy ||
            proposed.center != (hall.control ?: hall.entrance) || proposed.radius != settings.radius ||
            proposed.settings != CivSettlementSettings(chunkLoading = true, immortalResidents = true,
                autoConstructionMaterials = false), "invalid-state")
        val layout = proposed.autonomy?.plan
        if (layout != null) {
            CivsSettlementPlans.validate(proposed, layout)
            rejectIf(!CivsSettlementGrowth.covers(proposed, layout), "autonomy-no-site")
        }
        rejectIf(records.cities.values.any { it.name.equals(proposed.name, ignoreCase = true) }, "city-name-conflict")
        checkSettlementSpace(proposed.worldId, proposed.center)
        pendingFounders[proposed.owner] = FoundingReservation(proposed.id, proposed.worldId, proposed.center)
        authority.reserveCity(proposed.id)
        val result = authority.tracked<Settlement>()
        var commitAttempted = false
        fun finish(failure: Throwable?, saved: Settlement? = null) {
            authority.releaseCity(proposed.id)
            if (pendingFounders[proposed.owner]?.cityId == proposed.id) pendingFounders.remove(proposed.owner)
            if (failure == null) result.complete(requireNotNull(saved)) else result.completeExceptionally(failure)
            authority.updateHealth()
        }
        val capture = runCatching { world.captureAutonomousSite(proposed.id, proposed.owner, proposed.worldId,
            hall, blueprint.cells, admission.terrain) }.getOrElse {
            finish(it)
            return result
        }
        val capturedApproach = capture.thenApplyAsync({ plan -> plan to controlInstallations.provedInitialApproach(hall, plan.terrain) }, executor)
        capturedApproach.whenCompleteSync(tasks) { prepared, captureFailure ->
            if (captureFailure != null) { finish(captureFailure); return@whenCompleteSync }
            runCatching {
                val (captured, approach) = requireNotNull(prepared)
                current()
                rejectIf(records.cities.containsKey(proposed.id) || records.cities.values.any {
                    it.name.equals(proposed.name, ignoreCase = true)
                }, "city-name-conflict")
                checkSettlementSpace(proposed.worldId, proposed.center, proposed.owner)
                val control = controlInstallations.prepareProvedInitialApproach(proposed.id, proposed.worldId, proposed.owner,
                    proposed.buildings.single(), approach)
                val next = CivsRules.validate(proposed.copy(pendingControls = listOf(control)))
                val plan = captured.copy(id = hall.id, capturedSha256 = blueprint.snapshot.fileSha256,
                    adminPlacement = false)
                store.saveSchematic(plan.id, blueprint.sourceBytes).thenCompose { store.savePlan(plan) }.thenCompose {
                    tasks.callSync {
                        current()
                        rejectIf(records.cities.containsKey(proposed.id) || records.cities.values.any {
                            it.name.equals(proposed.name, ignoreCase = true)
                        }, "city-name-conflict")
                        checkSettlementSpace(proposed.worldId, proposed.center, proposed.owner)
                        commitAttempted = true
                        authority.commitCapturedRecord(next)
                    }.thenCompose { it }
                }.whenCompleteSync(tasks) { saved, saveFailure ->
                    if (saveFailure != null) {
                        if (commitAttempted && CivsDiagnostics.rejection(saveFailure) == null) {
                            // An unknown SQL outcome keeps its exact source/capture for canonical reload recovery.
                            authority.quarantineCity(proposed.id)
                            authority.invalidateReadiness()
                            authority.log("commit automatic founding ${proposed.id}", saveFailure, proposed.id)
                            finish(CivsRejection("storage-unavailable"))
                        } else cleanupCaptured(plan.id).whenCompleteSync(tasks) { _, _ -> finish(saveFailure) }
                    } else authority.publish(requireNotNull(saved)).whenCompleteSync(tasks) { _, publishFailure ->
                        if (publishFailure != null) {
                            authority.quarantineCity(proposed.id)
                            finish(publishFailure)
                        } else {
                            CivsDiagnostics.event("autonomous_village_founded", "city" to saved.id, "owner" to saved.owner,
                                "name" to saved.name, "style" to saved.style, "center" to saved.center,
                                "plots" to (layout?.plots?.size ?: proposed.buildings.size))
                            // The existing pending-control recovery also owns interrupted installation.
                            authority.releaseCity(proposed.id)
                            runCatching { controlInstallations.install(proposed.id, hall.id) }.onSuccess { installed ->
                                installed.whenCompleteSync(tasks) { _, failure ->
                                    if (failure != null) authority.log("install automatic founding control ${proposed.id}", failure, proposed.id)
                                }
                            }.onFailure { authority.log("install automatic founding control ${proposed.id}", it, proposed.id) }
                            finish(null, saved)
                        }
                    }
                }
            }.onFailure { finish(it) }
        }
        return result
    }

    /** Recover only a founding SITE's missing entrance, preserving its immutable design and existing control inventory. */
    fun repairInitialAutonomousApproach(city: Settlement): CompletableFuture<Unit> {
        authority.checkMain()
        val hall = controlInstallations.initialAutonomousHall(city) ?: throw CivsRejection("stale-building")
        rejectIf(city.id in records.busy || city.id in records.unhealthy, "city-busy")
        fun current(): Settlement {
            val latest = records.cities[city.id] ?: throw CivsRejection("no-city")
            rejectIf(!authority.ready() || !authority.initialAutonomousApproachAllowed(latest), "city-busy")
            rejectIf(latest.revision != city.revision || latest.owner != city.owner || latest.worldId != city.worldId ||
                latest.center != city.center || latest.style != city.style || latest.settings != city.settings ||
                controlInstallations.initialAutonomousHall(latest) != hall, "stale-building")
            return latest
        }
        current()
        controlInstallations.requirePresent(city.worldId, hall) // Recovery never installs a second free barrel.
        authority.reserveCity(city.id)
        var ownsReservation = true
        val result = authority.tracked<Unit>()
        fun release() {
            if (ownsReservation) { ownsReservation = false; authority.releaseCity(city.id) }
        }
        fun finish(failure: Throwable?) {
            release()
            if (failure == null) result.complete(Unit) else result.completeExceptionally(failure)
            authority.updateHealth()
        }
        val proof = runCatching {
            store.loadPlan(hall.id).thenCompose { saved ->
                val plan = requireNotNull(saved) { "Missing founding design ${hall.id}" }
                requireQueuedDesign(plan, city, hall)
                rejectIf(plan.adminPlacement || plan.terrain?.route?.isNotEmpty() == true, "invalid-plan")
                blueprints.recover(plan).thenApplyAsync({ snapshot -> CivsBlueprints.worldCells(snapshot, hall.anchor) }, executor)
            }.thenCompose { cells ->
                tasks.callSync {
                    current()
                    controlInstallations.requirePresent(city.worldId, hall)
                    world.captureManualFoundation(city.id, city.owner, city.worldId, hall, cells, executor,
                        previous = hall, autonomous = true, adminPlacement = false)
                }.thenCompose { it }.thenCompose { terrain ->
                    tasks.callSync {
                        current()
                        controlInstallations.requirePresent(city.worldId, hall)
                        world.captureAutonomousSite(city.id, city.owner, city.worldId, hall, cells, terrain, previous = hall)
                    }.thenCompose { it }
                }
            }.thenApplyAsync({ captured -> controlInstallations.provedInitialApproach(hall, captured.terrain) }, executor)
        }.getOrElse { CompletableFuture.failedFuture(it) }
        proof.whenCompleteSync(tasks) approachReady@ { changes, failure ->
            if (failure != null) { finish(failure); return@approachReady }
            runCatching {
                current()
                controlInstallations.requirePresent(city.worldId, hall)
                val receipt = controlInstallations.prepareProvedInitialApproach(city.id, city.worldId, city.owner, hall,
                    requireNotNull(changes))
                if (receipt.approach.isNullOrEmpty()) { finish(null); return@approachReady }
                // No asynchronous gap: mutate takes its own reservation immediately on the same Main callback.
                release()
                authority.mutate(city.id) {
                    val latest = current()
                    CivsRules.validate(latest.copy(pendingControls = latest.pendingControls.orEmpty() + receipt,
                        revision = Math.addExact(latest.revision, 1)))
                }.whenCompleteSync(tasks) { _, saveFailure ->
                    if (saveFailure != null) finish(saveFailure)
                    else runCatching { controlInstallations.install(city.id, hall.id) }
                        .onSuccess { installed -> installed.whenCompleteSync(tasks) { _, installFailure -> finish(installFailure) } }
                        .onFailure(::finish)
                }
            }.onFailure(::finish)
        }
        return result
    }

    fun startBuilding(player: Player, buildingId: UUID): CompletableFuture<Unit> = authority.action("construction_order", player, "building" to buildingId) {
        val offered = authority.managed(player)
        val cityId = offered.id
        val key = cityId to buildingId
        pendingBuildingOrders[key]?.takeUnless { it.isDone }?.let { return@action it }
        val offeredBuilding = offered.building(buildingId) ?: throw CivsRejection("building-not-found")
        rejectIf(offeredBuilding.phase != BuildingPhase.SITE, "invalid-building")
        val result = authority.afterCityAvailable(cityId) {
            val city = authority.managed(player)
            rejectIf(city.id != cityId || !player.isOnline, "not-authorized")
            val building = city.building(buildingId) ?: throw CivsRejection("building-not-found")
            rejectIf(building.phase != BuildingPhase.SITE, "invalid-building")
            authority.near(player, city.worldId, building.entrance)
            construction.clearQueueFailure(city.id, buildingId)
            if (city.construction != null || city.constructionQueue.orEmpty().isNotEmpty()) {
                authority.mutate(city.id) { CivsRules.enqueue(it, player.uniqueId, buildingId) }.thenApply { saved ->
                    if (saved.revision != city.revision) CivsDiagnostics.event("construction_enqueued", "city" to city.id,
                        "building" to buildingId, "position" to (saved.constructionQueue.orEmpty().indexOf(buildingId) + 1))
                    Unit
                }
            } else activateBuilding(city, building, player)
        }
        pendingBuildingOrders[key] = result
        result.whenCompleteSync(tasks) { _, _ ->
            if (pendingBuildingOrders[key] === result) pendingBuildingOrders.remove(key)
        }
        result
    }

    private fun cleanupCaptured(id: UUID): CompletableFuture<Unit> =
        runCatching { store.deletePlan(id).thenCompose { store.deleteSchematic(id) }.handle { _, failure ->
            if (failure != null) authority.log("clean captured plan $id", failure)
            Unit
        } }.getOrElse { authority.log("clean captured plan $id", it); CompletableFuture.completedFuture(Unit) }

    fun cleanupQueuedUpgrades(city: Settlement, buildingIds: Set<UUID>) {
        city.deferredConstruction.orEmpty().filter { it.buildingId in buildingIds && it.id != it.buildingId }.forEach { cleanupCaptured(it.id) }
        city.buildings.filter { it.id in buildingIds && it.id in city.constructionQueue.orEmpty() && it.phase == BuildingPhase.ACTIVE &&
            city.constructionOrder(it.id) == null }
            .forEach { cleanupCaptured(queuedDesignId(it)) }
    }

    fun activateBuilding(city: Settlement, building: CivBuilding, player: Player? = null,
                         selectedQueuedBuilding: UUID? = null): CompletableFuture<Unit> {
        val buildingId = building.id
        val actor = player?.uniqueId ?: city.owner
        rejectIf(city.pendingDeletion != null, "deletion-pending")
        rejectIf(city.construction != null || city.id in records.busy, "city-busy")
        rejectIf(city.constructionOrder(buildingId) != null || selectedQueuedBuilding != null &&
            (selectedQueuedBuilding != buildingId || buildingId !in city.constructionQueue.orEmpty()), "stale-construction")
        if (building.phase == BuildingPhase.SITE) controlInstallations.requirePresent(city.worldId, building)
        requireAssignedBuilder(city, building.id)
        authority.reserveCity(city.id)
        val result = authority.tracked<Unit>()
        var ownsReservation = true
        fun completeActivation(failure: Throwable?) {
            if (ownsReservation) { ownsReservation = false; authority.releaseCity(city.id) }
            if (failure == null) result.complete(Unit) else result.completeExceptionally(failure)
            authority.updateHealth()
        }
        val designId = queuedDesignId(building)
        store.loadPlan(designId).thenCompose { plan ->
            requireNotNull(plan) { "Missing queued design $buildingId" }
            requireQueuedDesign(plan, city, building)
            blueprints.recover(plan).thenCombine(store.loadSchematic(designId)) { snapshot, bytes ->
                Triple(plan, snapshot, requireNotNull(bytes))
            }
        }.whenCompleteSync(tasks) { loaded, failure ->
            if (failure != null) return@whenCompleteSync completeActivation(failure)
            runCatching {
                val (sitePlan, snapshot, bytes) = requireNotNull(loaded)
                val target = if (building.phase == BuildingPhase.SITE) building.copy(phase = BuildingPhase.CONSTRUCTING)
                    else sitePlan.building.copy(production = building.production)
                if (target.control != building.control) {
                    ownsReservation = false
                    authority.releaseCity(city.id)
                    val automaticUpgrade = city.autonomy != null && !sitePlan.adminPlacement && target.level == building.level + 1
                    storageActions.relocateControl(city, building, requireNotNull(target.control),
                        autonomousUpgrade = automaticUpgrade).whenCompleteSync(tasks) { relocated, relocationFailure ->
                        if (relocationFailure != null) completeActivation(relocationFailure)
                        else runCatching { activateBuilding(requireNotNull(relocated), requireNotNull(relocated.building(buildingId)), player, selectedQueuedBuilding) }
                            .onSuccess { activated -> activated.whenCompleteSync(tasks) { _, activationFailure ->
                                completeActivation(activationFailure)
                            } }.onFailure { completeActivation(it) }
                    }
                    return@whenCompleteSync
                }
                controlInstallations.requirePresent(city.worldId, building)
                CompletableFuture.supplyAsync({ CivsBlueprints.worldCells(snapshot, target.anchor,
                    decoration = target.type == BuildingType.DECORATION) }, executor).whenCompleteSync(tasks) cellsReady@ { cells, cellsFailure ->
                    if (cellsFailure != null) return@cellsReady completeActivation(cellsFailure)
                    // Waiting designs reserve against fresh before-images, never the terrain at confirmation.
                    val blueprint = CivBlueprint(target, city.worldId, snapshot, requireNotNull(cells), emptyList(), bytes)
                    val capturedDesign: CompletableFuture<Pair<CivPlacementPlan, CivPaidApproachReuse?>> =
                        if (player == null && civsAutonomousHallSite(city, building) && !sitePlan.adminPlacement &&
                            sitePlan.capturedSha256 != null && sitePlan.terrain?.route.isNullOrEmpty())
                            autonomousPlacement.captureHallSite(city, blueprint).thenApply { it to null }
                        else {
                            val design = when {
                                building.phase == BuildingPhase.SITE && (sitePlan.adminPlacement || city.autonomy == null ||
                                    sitePlan.terrain?.route?.isEmpty() == true) ->
                                    world.captureManualFoundation(city.id, city.owner, city.worldId, target,
                                        blueprint.cells, executor, building, adminPlacement = sitePlan.adminPlacement)
                                        .thenApply { CivAutonomousDesign(blueprint, it) }
                                city.autonomy != null && building.phase == BuildingPhase.SITE ->
                                    autonomousPlacement.prepareExisting(city, blueprint, sitePlan.terrain?.waterFoundations.orEmpty(),
                                        sitePlan.terrain?.requiredGrass.orEmpty(), sitePlan.terrain?.paidGateFloors.orEmpty())
                                else -> CompletableFuture.completedFuture(CivAutonomousDesign(blueprint, sitePlan.terrain))
                            }
                            design.thenCompose { prepared ->
                                captureQueuedDesign(city, building, sitePlan, prepared).thenApply { it to prepared.paidApproach }
                            }
                        }
                    capturedDesign.whenCompleteSync(tasks) capturedReady@ { prepared, captureFailure ->
                            if (captureFailure != null) return@capturedReady completeActivation(captureFailure)
                            runCatching {
                                val (captured, reuse) = requireNotNull(prepared)
                                rejectIf(!authority.ready() || records.cities[city.id]?.pendingDeletion != null, "not-ready")
                                if (player != null) {
                                    rejectIf(!player.isOnline, "not-authorized")
                                    authority.near(player, city.worldId, building.entrance)
                                }
                                controlInstallations.requirePresent(city.worldId, building)
                                if (CivsInfrastructureRebuild.refit(building, target)) rejectIf(
                                    captured.blocks.associate { it.position to it.before } !=
                                        sitePlan.blocks.associate { it.position to it.before }, "world-changed")
                                val replacement = reuse?.let {
                                    // A crash can leave the freshly prepared building journal ahead of the city save.
                                    rejectIf(sitePlan.terrain?.route != it.original && sitePlan.terrain?.route != it.route ||
                                        captured.terrain?.route != it.route, "stale-development")
                                    QueuedApproach(city, building, it)
                                }
                                startOrder(actor, records.cities.getValue(city.id), captured.copy(capturedSha256 = sitePlan.capturedSha256), bytes,
                                    replacement, selectedQueuedBuilding, admit = { current ->
                                    if (player != null) {
                                        rejectIf(!player.isOnline || !current.canManage(player.uniqueId), "not-authorized")
                                        authority.near(player, city.worldId, building.entrance)
                                    }
                                })
                                    .whenCompleteSync(tasks) { _, orderFailure ->
                                        if (orderFailure == null && building.phase == BuildingPhase.ACTIVE) cleanupCaptured(designId)
                                        completeActivation(orderFailure)
                                    }
                            }.onFailure { completeActivation(it) }
                        }
                }
            }.onFailure { completeActivation(it) }
        }
        return result
    }

    private fun captureQueuedDesign(city: Settlement, previous: CivBuilding, queued: CivPlacementPlan,
        design: CivAutonomousDesign): CompletableFuture<CivPlacementPlan> {
        val target = design.blueprint.building
        val cells = design.blueprint.cells
        val terrain = design.terrain
        fun capture() = world.capture(city.id, city.owner, city.worldId, target, cells, previous, terrain,
            adminPlacement = queued.adminPlacement, constructionStorage = true,
            acceptedStorage = queued.blocks.filter(::civsStorageChangingCell))
        if (queued.adminPlacement || previous.type != BuildingType.WALL || target.type != BuildingType.WALL ||
            !CivsInfrastructureRebuild.refit(previous, target) || terrain == null || terrain.route.size < 3) return capture()

        val sourceId = CivsGateRefit.retainedPlanId(previous)
        return store.loadPlan(sourceId).thenCompose { saved ->
            val source = saved ?: throw CivsRejection("gate-refit-source-missing")
            rejectIf(source.id != sourceId || source.cityId != city.id || source.worldId != city.worldId ||
                source.building.copy(phase = BuildingPhase.ACTIVE) != previous || source.adminPlacement ||
                source.capturedSha256 == null, "gate-refit-source-missing")
            if (terrain.route == source.terrain?.route) return@thenCompose capture()
            val captures = city.buildings.filter { it.phase == BuildingPhase.ACTIVE && it.id != previous.id }
                .map { store.loadPlan(CivsWarehouseRefit.retainedPlanId(it)) }
            CompletableFuture.allOf(*captures.toTypedArray()).thenApplyAsync({
                CivsAutonomousPlacement.wallRefitApproach(city, source, listOf(source) + captures.mapNotNull { it.join() })
                    ?: throw CivsRejection("autonomy-no-path")
            }, executor).thenCompose { approach ->
                world.captureWallRefit(target, cells, previous, terrain, approach, proposal = false,
                    acceptedStorage = queued.blocks.filter(::civsStorageChangingCell))
            }
        }
    }

    /** The route and the order become visible together in the existing city save. */
    private class QueuedApproach(val source: Settlement, val site: CivBuilding, val reuse: CivPaidApproachReuse) {
        private val key = civsPlanBoardLayoutKey(source)

        fun apply(city: Settlement): Settlement {
            val state = city.autonomy
            val plan = state?.plan
            val slot = plan?.plots?.singleOrNull { it.building.id == site.id }
            if (city.id != source.id || city.owner != source.owner || city.worldId != source.worldId ||
                city.pendingDeletion != null || city.construction != null || site.id !in city.constructionQueue.orEmpty() ||
                state?.paused != false || plan == null || plan != source.autonomy?.plan ||
                civsPlanBoardLayoutKey(city) != key || site.phase != BuildingPhase.SITE ||
                !civsSameBuildingGeometry(city.building(site.id), site) || !civsSameBuildingGeometry(slot?.building, site) ||
                plan.routes[site.id.toString()] != reuse.original) throw CivsRejection("stale-development")
            val updated = plan.copy(revision = Math.addExact(plan.revision, 1L),
                routes = plan.routes + (site.id.toString() to reuse.route))
            CivsSettlementPlans.validate(city, updated)
            return city.copy(autonomy = state.copy(plan = updated))
        }
    }

    /** Starting an order reserves the immutable design; each worked row pays independently later. */
    private fun startOrder(actor: UUID, city: Settlement, plan: CivPlacementPlan, bytes: ByteArray,
        replacement: QueuedApproach? = null, selectedQueuedBuilding: UUID? = null, admit: (Settlement) -> Unit = {}): CompletableFuture<Settlement> {
        rejectIf(city.construction != null, "construction-busy")
        replacement?.apply(city) // Fence the captured site and forecast before writing either prepared journal.
        rejectIf(!CivsAutoStorageMigration.ready(city), "materials-migration-pending")
        rejectIf(city.inventory == null && city.autonomy == null, "materials-migration-pending")
        rejectIf(!city.canManage(actor), "not-authorized")
        val building = plan.building
        val source = city.building(building.id)
        val retarget = civsAutonomousHallRetarget(city, source, building)
        if (retarget) {
            val control = requireNotNull(source?.control)
            rejectIf(plan.id == building.id || plan.capturedSha256 == null || plan.adminPlacement,
                "invalid-plan")
            rejectIf(plan.blocks.any { it.position == control } ||
                plan.terrain?.blocks.orEmpty().any { it.position == control }, "hall-source-overlap")
        }
        requireAssignedBuilder(city, building.id)
        if (building.type == BuildingType.TOWN_HALL && building.level > city.level()) {
            rejectIf(records.cities.values.any { it.id != city.id && it.worldId == city.worldId &&
                CivsService.areasOverlap(city.center, city.radius + 32, it.center, it.radius) }, "city-overlap")
        }
        rejectIf(city.pendingControls.orEmpty().any { it.buildingId == building.id }, "city-busy")
        val approach = if (retarget || plan.terrain != null || building.type.isInfrastructure || building.type == BuildingType.DECORATION) null
            else controlInstallations.prepare(city.id, city.worldId, city.owner, building).takeIf { !it.approach.isNullOrEmpty() }
        val result = authority.tracked<Settlement>()
        val deferred = city.deferredConstruction.orEmpty()
        val earlyRows = replacement == null && plan.terrain != null && city.autonomy?.plan != null &&
            city.inventory?.mode == CivStorageMode.PHYSICAL && construction.supportsStreetRows()
        // Read one immutable reservation at a time. Neither native reads nor full-plan comparisons run on Main.
        val compatible = deferred.fold(CompletableFuture.completedFuture(Unit)) { previous, order ->
            previous.thenCompose { store.loadPlan(order.id) }.thenApplyAsync({ held ->
                if (held == null || held.id != order.id || held.cityId != city.id || held.worldId != city.worldId ||
                    held.building != order.plannedBuilding) throw CivsRejection("stale-construction")
                rejectIf(!civsConstructionPlansCompatible(held, plan, approach?.approach.orEmpty()), "building-overlap")
            }, executor)
        }
        compatible.thenApplyAsync({
            val terrainBatches = civsTerraformBatches(plan)
            val terrain = plan.terrain
            val street = if (earlyRows && terrain != null &&
                city.autonomy?.plan?.routes?.get(building.id.toString()) == terrain.route)
                CivsStreetStairs.batches(plan, city.style, terrainBatches.size) else emptyList()
            val required = CivsMaterials.required(plan)
            val materials = if (street.isEmpty()) required else required +
                ("COBBLESTONE" to Math.addExact(required["COBBLESTONE"] ?: 0L, 3L * street.size))
            val automaticPreparation = terrainBatches.size.takeIf { it > 0 && plan.terrain?.route?.isEmpty() == true }
            val batches = CivConstructionBatches(terrainBatches.size + street.size +
                civsMaterialBatches(plan, atomicPairs = true).size, 16, atomicPairs = true,
                stairStyle = city.style.takeIf { street.isNotEmpty() })
            val order = CivConstruction(plan.id, building.id, building.level, batches.total, 0,
                if (automaticPreparation != null) ConstructionPhase.READY_TO_PLACE else ConstructionPhase.CONSTRUCTING,
                if (CivsAutonomy.legacyStock(city) && !CivsPlanBoardBlueprint.refit(city.building(building.id), building))
                    CivsAutonomy.cost(building.type, building.level, materials) else Stock(),
                plannedBuilding = building, batches = batches, materials = materials,
                payment = if (CivsAutonomy.legacyStock(city)) null else CivConstructionPayment(),
                blocksRequired = plan.blocks.count { it.before != it.after } + terrain?.blocks.orEmpty().count { it.before != it.after } +
                    3 * street.size,
                blocksPlaced = 0, preparationWorkplace = terrainBatches.firstOrNull()?.workplace ?: plan.terrain?.route?.lastOrNull(),
                automaticPreparationBatches = automaticPreparation)
            // A deferred blueprint was compared against the original bed. Preserve that agreement.
            val frozen = if (deferred.isEmpty()) CivsStreetStairs.preparePaths(plan, street) else plan
            Triple(order, plan.blocks.filter(::civsStorageChangingCell), frozen)
        }, executor).thenCompose { prepared ->
            val frozen = prepared.third
            store.saveSchematic(plan.id, bytes).thenCompose { store.savePlan(frozen) }.thenCompose {
                // Order captures are deleted on completion; keep the admitted access road with its building.
                if (!retarget && city.autonomy != null && (plan.terrain != null || CivsInfrastructureRebuild.stage(building) > 0)) {
                    val retained = CivsGateRefit.retainedPlanId(building)
                    store.saveSchematic(retained, bytes).thenCompose { store.savePlan(frozen.copy(id = retained)) }
                }
                else CompletableFuture.completedFuture(plan)
            }.thenApply { prepared }
        }.whenCompleteSync(tasks) { preparedOrder, failure ->
            if (failure != null) { authority.releaseCity(city.id); result.completeExceptionally(failure) }
            else runCatching {
                requireAssignedBuilder(records.cities.getValue(city.id), building.id)
                val (order, changingHolders) = requireNotNull(preparedOrder)
                val materials = requireNotNull(order.materials)
                val batches = requireNotNull(order.batches)
                fun reserved(before: Settlement): Settlement {
                    admit(before)
                    rejectIf(before.deferredConstruction.orEmpty() != deferred, "stale-construction")
                    rejectIf(retarget && before != city, "stale-building")
                    val base = replacement?.apply(before) ?: before
                    return CivsConstructionRules.reserveBuild(base, actor, building, order, selectedQueuedBuilding).let { next ->
                        if (approach == null) next else CivsRules.validate(next.copy(
                            pendingControls = next.pendingControls.orEmpty() + approach))
                    }
                }
                // All placement, actor, builder, cost and order checks succeed before any existing holder is emptied.
                reserved(city)
                authority.releaseCity(city.id)
                authority.evacuateConstruction(city, plan, changingHolders, admit).thenCompose { available ->
                    authority.mutate(city.id) { before ->
                        rejectIf(before != available, "stale-city")
                        reserved(before)
                    }
                }
                    .whenCompleteSync(tasks) { saved, reserveFailure ->
                    if (reserveFailure != null) result.completeExceptionally(reserveFailure)
                    else {
                        CivsDiagnostics.event("construction_reserved", "city" to city.id, "order" to order.id,
                            "building" to building.id, "batches" to batches.total, "materials" to materials, "payment" to "per_batch")
                        if (approach == null) result.complete(saved)
                        else runCatching { controlInstallations.install(city.id, building.id) }.onSuccess { installed ->
                            installed.whenCompleteSync(tasks) { applied, installFailure ->
                                if (installFailure == null) result.complete(applied) else result.completeExceptionally(installFailure)
                            }
                        }.onFailure(result::completeExceptionally)
                    }
                }
            }.onFailure { authority.releaseCity(city.id); result.completeExceptionally(it) }
        }
        return result
    }

    private fun requireAssignedBuilder(city: Settlement, buildingId: UUID) {
        rejectIf(city.workers.none { worker -> worker.assignment?.let(city::building)?.let { assigned ->
            assigned.type == BuildingType.BUILDER_HUT && (assigned.phase == BuildingPhase.ACTIVE || assigned.id == buildingId) ||
                assigned.type == BuildingType.TOWN_HALL && CivsRules.legacyHallBuilder(city)
        } == true }, "builder-required")
    }

    private fun finishReservation(cityId: UUID, playerId: UUID, future: CompletableFuture<Unit>, failure: Throwable?) {
        authority.releaseCity(cityId)
        if (pendingFounders[playerId]?.cityId == cityId) pendingFounders.remove(playerId)
        if (failure == null) future.complete(Unit) else future.completeExceptionally(failure)
        authority.updateHealth()
    }

    fun commitAutonomousDesign(city: Settlement, design: CivAutonomousDesign,
        expectedCapture: CivPlacementPlan? = null): CompletableFuture<Unit> {
        val blueprint = design.blueprint
        val previous = city.building(blueprint.building.id)
        val result = authority.tracked<Unit>()
        authority.reserveCity(city.id)
        val capture = runCatching {
            val wallApproach = design.wallApproach
            if (previous == null) world.captureAutonomousSite(city.id, city.owner, city.worldId, blueprint.building, blueprint.cells, design.terrain)
            else if (wallApproach != null) world.captureWallRefit(blueprint.building, blueprint.cells, previous,
                requireNotNull(design.terrain), wallApproach, proposal = true)
            else world.captureSite(city.id, city.owner, city.worldId, blueprint.building, blueprint.cells, previous,
                design.terrain.takeIf { design.infrastructureSource != null })
        }
            .getOrElse { authority.releaseCity(city.id); return CompletableFuture.failedFuture(it) }
        capture.whenCompleteSync(tasks) { captured, captureFailure ->
            if (captureFailure != null) { authority.releaseCity(city.id); result.completeExceptionally(captureFailure); return@whenCompleteSync }
            runCatching {
                rejectIf(!authority.ready() || records.cities[city.id] != city || city.autonomy?.paused != false, "stale-development")
                design.infrastructureSource?.let { source ->
                    rejectIf(!CivsInfrastructureRebuild.refit(previous, blueprint.building) ||
                        !CivsInfrastructureRebuild.matchesSource(source, requireNotNull(captured)), "world-changed")
                }
                expectedCapture?.let { expected ->
                    rejectIf(requireNotNull(captured).copy(id = expected.id, capturedSha256 = expected.capturedSha256) != expected ||
                        expected.capturedSha256 != blueprint.snapshot.fileSha256, "wall-infill-stale-preview")
                }
                val control = if (previous == null && !blueprint.building.type.isInfrastructure && blueprint.building.type != BuildingType.DECORATION)
                    controlInstallations.prepare(city.id, city.worldId, city.owner, blueprint.building,
                        prepareApproach = design.terrain == null) else null
                val placed = if (previous == null) CivsRules.placeSite(city, city.owner, blueprint.building) else city
                val queued = CivsRules.enqueue(placed, city.owner, blueprint.building.id)
                val next = CivsRules.validate(queued.copy(revision = city.revision + 1,
                    autonomy = queued.autonomy?.let { it.copy(layoutHalfWidth = it.layoutHalfWidth ?: CivsSettlementLayout.frame(city).halfWidth) },
                    pendingControls = if (control == null) queued.pendingControls else queued.pendingControls.orEmpty() + control))
                val plan = requireNotNull(captured).copy(id = if (previous == null) blueprint.building.id
                    else if (CivsInfrastructureRebuild.refit(previous, blueprint.building)) queuedDesignId(previous)
                    else queuedUpgradeId(previous.id, blueprint.building.level), capturedSha256 = blueprint.snapshot.fileSha256)
                authority.saveCapturedCity(plan, blueprint.sourceBytes, next).whenCompleteSync(tasks) { saved, saveFailure ->
                    if (saveFailure != null) {
                        authority.releaseCity(city.id)
                        if (CivsDiagnostics.rejection(saveFailure) == null) authority.quarantineCity(city.id)
                        result.completeExceptionally(saveFailure)
                    } else authority.publish(requireNotNull(saved)).whenCompleteSync(tasks) { _, publishFailure ->
                        authority.releaseCity(city.id)
                        if (publishFailure != null) { authority.quarantineCity(city.id); result.completeExceptionally(publishFailure) }
                        else {
                            CivsDiagnostics.event("autonomous_goal_queued", "city" to city.id, "building" to plan.building.id,
                                "type" to plan.building.type, "level" to plan.building.level,
                                "entrance" to plan.building.entrance, "rotation" to plan.building.rotation, "revision" to saved.revision)
                            result.complete(Unit) // The existing controls/queue recovery finishes after this durable intent.
                        }
                    }
                }
            }.onFailure { authority.releaseCity(city.id); result.completeExceptionally(it) }
        }
        return result
    }

    fun payBatch(city: Settlement, order: CivConstruction, required: Map<String, Long>): CompletableFuture<Settlement> =
        authority.inventoryMutation(city.id, { current ->
            if (CivsRules.constructionStorageInputs(current, order.buildingId, required).isNotEmpty()) null
            else CivStoragePlan(requireNotNull(current.inventory), emptyList())
        }, keepViewersOpen = true) { before, inventory ->
            CivsRules.payBatch(before, before.owner, order.id, order.workDone, required).copy(inventory = inventory)
        }.whenComplete { saved, failure ->
            if (failure == null && saved?.construction?.payment?.reservedBatch == order.workDone)
                CivsDiagnostics.event("construction_batch_paid", "city" to city.id, "order" to order.id,
                "batch" to order.workDone, "materials" to required, "revision" to saved.revision)
        }
    fun checkSettlementSpace(worldId: UUID, center: CivPosition, ignoreFounder: UUID? = null) {
        rejectIf(records.cities.size + pendingFounders.keys.count { it != ignoreFounder } >= settings.maximumCities, "settlement-limit")
        rejectIf(records.cities.values.any { it.worldId == worldId && CivsService.areasOverlap(center, settings.radius + CivsRules.MAX_TERRITORY_GROWTH, it.center, it.radius + (3 - it.level()) * 32) } ||
            pendingFounders.any { (owner, place) -> owner != ignoreFounder && place.worldId == worldId && CivsService.areasOverlap(center, settings.radius + CivsRules.MAX_TERRITORY_GROWTH, place.center, settings.radius + CivsRules.MAX_TERRITORY_GROWTH) }, "city-overlap")
    }

    private fun rejectIf(condition: Boolean, reason: String) { if (condition) throw CivsRejection(reason) }
}
