package ru.arc.civs

/** Select and reconcile one resident production or travel assignment. */
internal class CivsCitizenPlanning(
    private val runtime: CitizenRuntime,
    private val routesOwner: () -> CivsCitizenRoutes,
    private val couriersOwner: () -> CivsCitizenCouriers,
    private val leisureOwner: () -> CivsCitizenLeisure,
    private val workOwner: () -> CivsCitizenWork,
    private val logisticsOwner: () -> CivsCitizenLogistics,
    private val equipmentOwner: () -> CivsCitizenEquipment,
    private val lifeOwner: () -> CivsCitizenLife,
    private val courierPlan: (Settlement, CivWorker) -> CivCourierPlan?,
    private val workPlan: (Settlement, CivWorker) -> CivWorldWork?,
    private val workIdleReason: (Settlement, CivWorker) -> String,
    private val productionReady: (Settlement, CivWorker) -> Boolean,
    private val workInputsReady: (Settlement, CivWorker) -> Boolean,
    private val craftPlan: (Settlement, CivWorker) -> CivCraftJob?,
    private val workstation: ((Settlement, CivWorker) -> CivWorkstation?)?,
    private val remove: (CitizenActor, String) -> Unit,
    private val residentFoods: CivsResidentFoods = CivsResidentFoods.BREAD_ONLY,
    private val acceleratedWork: (Settlement) -> Boolean = { false },
) {
    var productionOrder: ((Settlement, CivWorker) -> CivProductionOrder?)? = null

    private val routes get() = routesOwner()
    private val couriers get() = couriersOwner()
    private val leisure get() = leisureOwner()
    private val workRuntime get() = workOwner()
    private val logistics get() = logisticsOwner()
    private val equipment get() = equipmentOwner()
    private val life get() = lifeOwner()

    /** Native transfers keep their observed plan; an approaching courier never owns a producer's work. */
    fun currentPlan(actor: CitizenActor, city: Settlement, worker: CivWorker): CitizenPlan? {
        if (city.inventory != null && actor.plan.courier?.let { !it.carrying && it.cargo.sourceWorkerId != null } == true)
            return plan(city, worker)
        val pending = actor.plan.pendingStockDelivery
        // A retry may pause an accepted self-delivery just as a courier becomes staffed. Keep its exact
        // saved goods/schedule; temporary capacity changes must not turn this return into new production.
        if (pending != null && actor.cycle.phase == CitizenPhase.PAUSED && city.autonomy?.paused == false &&
            city.pendingDeletion == null && city.inventory == null && worker.cargo == null &&
            worker.pendingStock == pending && actor.plan.token ==
                CitizenToken(worker.assignment, worker.completedCycles, worker.nextDeliveryAt, null) &&
            city.buildings.any { CivsRules.isDepot(it) && it.entrance == actor.plan.storage }) return actor.plan
        val outputPaused = workRuntime.outputFullPause(actor, city, worker) != null &&
            fullFarmWork(city, worker, actor.plan.type) == null
        val acceptedDetour = (actor.workDetour != null || actor.mealVisit != null || actor.tavernService != null ||
            actor.outputReturn != null || actor.foodSource != null || outputPaused) &&
            worker.assignment == actor.plan.token.assignmentId && worker.completedCycles == actor.plan.token.completedCycles
        return if (actor.supplyPickup != null || logistics.collectedPending(actor) || acceptedDetour) actor.plan
            else citizenCurrentPlan(actor.plan, actor.cycle.phase) { plan(city, worker) }
    }

    fun reconcilePlan(actor: CitizenActor, nextPlan: CitizenPlan, city: Settlement): Boolean {
        if (actor.bodyContact?.let { it.token != nextPlan.token } == true) actor.bodyContact = null
        val mineEpisode = actor.mineRouteEpisode.key
        val mineActive = nextPlan.type == BuildingType.QUARRY && nextPlan.courier == null &&
            !actor.sheltering && !actor.returningToWarehouse && actor.attacker == null && actor.foodSource == null &&
            actor.social.visit == null
        val discoveringMineWork = mineActive && nextPlan.idleReason == "searching-work" &&
            mineEpisode?.buildingId == nextPlan.token.assignmentId && mineEpisode?.cycle == nextPlan.token.completedCycles
        actor.mineRouteEpisode.retain(if (discoveringMineWork) mineEpisode else if (mineActive)
            nextPlan.worldWork?.let { CivsMineRouteEpisode.key(it) } else null)
        val restartVisual = actor.cycle.phase == CitizenPhase.CLOSED && nextPlan.worldWork?.autonomousVisual == true
        if (restartVisual || actor.plan != nextPlan && (!citizenPlansContinue(actor.plan, nextPlan) ||
                actor.plan.courier?.carrying != nextPlan.courier?.carrying)) {
            if (citizenStorageNeedsReset(actor.plan.storage, nextPlan.storage, actor.npc.location.point(),
                    CivsLogistics.maximumTransferDistance(city))) {
                remove(actor, "waiting")
                return false
            }
            couriers.releaseCourierSource(actor, runtime.residentObservedAt, nextPlan.courier?.carrying == true)
            life.stopMeal(actor)
            // A sleeping resident has no work trip to cancel when the same job becomes available.
            // The shelter owner checks the occupied room and handles waking on the same update.
            val keepNightSleep = actor.sleeping && actor.sheltering && actor.route == null &&
                actor.npc.world.time in 12_000L..23_000L && actor.plan.token.assignmentId == nextPlan.token.assignmentId &&
                actor.plan.type == nextPlan.type && actor.plan.courier == nextPlan.courier
            if (!keepNightSleep) routes.cancelRoute(actor)
            leisure.stopCamp(actor, "plan-changed")
            actor.cycle.close()
            actor.workDetour = null
            actor.outputReturn = null
            actor.mentorVisit = null
            if (actor.plan.storage != nextPlan.storage || actor.plan.workplace != nextPlan.workplace) actor.targets.clear()
            actor.plan = nextPlan
            actor.cycle = nextPlan.cycle()
            if (nextPlan.worldWork == null && nextPlan.autonomousWork != null &&
                actor.autonomousVisualSession?.let { it.token == nextPlan.token && it.ready } == true)
                actor.cycle.returnWithObservedWork()
            actor.returningToWarehouse = false
            actor.wander = CitizenWander(actor.workerId)
            actor.equipmentItems = null
            equipment.setEquipment(actor, nextPlan)
        } else actor.plan = nextPlan
        workRuntime.reconcileMineVisit(actor, city)
        return true
    }

    fun plan(city: Settlement, worker: CivWorker): CitizenPlan? {
        val resident = runtime.actors[worker.id]
        val retained = resident?.plan?.token
        val finishingCycle = retained?.assignmentId == worker.assignment && retained?.completedCycles == worker.completedCycles &&
            retained?.nextDeliveryAt == worker.nextDeliveryAt && resident?.cycle?.phase !in setOf(null, CitizenPhase.IDLE, CitizenPhase.CLOSED)
        if (!CivsResidentLife.autonomousImmortality(city) && !CivsResidents.isChild(worker) &&
            (worker.life?.adultMinutes ?: 0) >= CivsResidentLife.lifespanMinutes(worker) &&
            worker.cargo == null && !finishingCycle) {
            val home = citizenHomeBuilding(city, worker) ?: return null
            // Finish an accepted cycle, then leave a visible idle boundary for the durable life owner.
            return CitizenPlan(CitizenToken(worker.assignment, worker.completedCycles, worker.nextDeliveryAt, null),
                worker.assignment?.let(city::building)?.control ?: home.entrance, null,
                worker.assignment?.let(city::building)?.type, 0, "old-age-retirement")
        }
        val courier = if (CivsResidents.isChild(worker)) null else courierPlan(city, worker)?.takeUnless {
            city.inventory != null && !it.carrying && it.cargo.sourceWorkerId != null
        }
        var base = citizenPlan(city, worker, courier) ?: return null
        if (CivsRules.excessQuarryWorkers(city).any { it.id == worker.id }) {
            runtime.actors[worker.id]?.autonomousVisualSession = null
            val returning = when {
                base.courier != null || base.pendingStockDelivery != null -> base
                worker.pendingStock?.let { it != Stock() } == true ||
                    CivsLogistics.workerExcess(city, worker, foods = residentFoods).isNotEmpty() ->
                    // Keep the real workplace/token for ordinary returns, never another mine action.
                    base.copy(workMillis = 0, idleReason = "waiting-reassignment", autonomousWork = null)
                else -> return null
            }
            return if (city.autonomy?.paused == true) returning.copy(idleReason = "autonomy-paused") else returning
        }
        if (city.autonomy?.paused == true) return base.copy(idleReason = "autonomy-paused")
        if (base.pendingStockDelivery != null) {
            runtime.actors[worker.id]?.autonomousVisualSession = null
            return base
        }
        val building = worker.assignment?.let(city::building)
        val actor = runtime.actors[worker.id]
        // A full output holder is a known pause, not a request for another mine/worksite search.
        val outputPaused = actor != null && workRuntime.outputFullPause(actor, city, worker) != null
        val farmWork = if (outputPaused) fullFarmWork(city, worker, base.type) else null
        if (outputPaused && farmWork == null) return base.copy(idleReason = "storage-full")
        val nativeAuto = building?.let { CivsAutonomousWorksites.supports(city, it) } == true && base.autonomousWork != null
        val session = if (nativeAuto && actor != null) {
            val required = CivsResidents.workDuration(worker, base.workMillis)
            actor.autonomousVisualSession?.takeIf { it.token == base.token && it.building == building }?.also {
                it.required(required)
            } ?: CivAutonomousVisualSession(base.token, requireNotNull(building), required).also {
                actor.autonomousVisualSession = it
            }
        } else null
        if (!nativeAuto) actor?.autonomousVisualSession = null
        if (session?.ready == true) {
            if (!citizenHasCapacity(city, base)) return base.copy(idleReason = "storage-full")
            // Complete the already observed native subaction before taking its economic trip.
            val currentActor = requireNotNull(actor)
            if (currentActor.plan.worldWork?.autonomousVisual == true && currentActor.cycle.phase in setOf(
                    CitizenPhase.TO_WORK, CitizenPhase.WORKING, CitizenPhase.READY, CitizenPhase.DELIVERING)) return currentActor.plan
            return base.copy(workMillis = 0, workplace = if (base.completeAtWorkplace)
                currentActor.plan.workplace ?: base.workplace else base.workplace)
        }
        if (base.type == BuildingType.BUILDER_HUT && (base.idleReason in setOf("no-construction", "queued-construction") &&
            CivsRoadMaintenance.eligible(city) || base.idleReason == "waiting-materials")) {
            workPlan(city, worker)?.takeIf { it.upkeep != null && (base.token.constructionId == null ||
                it.upkeep.waitingBatch?.orderId == base.token.constructionId) }?.let { work ->
                base = base.copy(token = base.token.copy(constructionId = null), workplace = work.standing, workMillis = work.durationMillis, idleReason = null,
                    completeAtWorkplace = true, worldWork = work)
            }
        }
        if (base.type == BuildingType.BUILDER_HUT) {
            base.token.constructionId?.let { orderId ->
                val workplace = workRuntime.constructionWorkplace(city, orderId)
                if (workplace != null) base = base.copy(workplace = workplace)
                else if (base.idleReason in listOf(null, "placing")) return base.copy(idleReason = "construction-paused")
            }
        }
        if (!CivsAutonomy.legacyStock(city) && base.type in CivsCarpentry.workshops && base.idleReason == null) {
            val job = craftPlan(city, worker)
            base = if (job == null && base.type == BuildingType.SAWMILL) base.copy(idleReason = "waiting-orders")
                else if (job != null) base.copy(token = base.token.copy(craftJobId = job.id),
                    suppliesNeeded = !CivsEquipment.inputsReady(worker, job.inputs, emptyMap())) else base
        }
        val orders = productionOrder
        if (orders != null && building != null && base.courier == null && base.idleReason == null &&
            base.token.craftJobId == null && base.type !in CivsWorksites.TYPES && CivsProductionOrders.applies(city, building)) {
            val order = orders(city, worker)
            if (order == null || !order.matches(building) || !order.allows(order.configured)) {
                // Preserve an observed cycle, including its supplies or depot trip, while demand is reviewed.
                actor?.takeIf {
                    it.cycle.phase != CitizenPhase.IDLE && it.cycle.phase != CitizenPhase.CLOSED &&
                        it.plan.token == base.token && it.plan.type == base.type && it.plan.idleReason == null &&
                        it.plan.storage == base.storage &&
                        (it.plan.workplace == base.workplace || it.plan.workstation != null)
                }?.let { return it.plan }
                return base.copy(workMillis = 0, idleReason = "waiting-orders")
            }
        }
        if (workstation != null && !CivsAutonomy.legacyStock(city) && base.type in CivsWorkstations.TYPES &&
            base.courier == null && base.worldWork == null) {
            // A selected machine belongs to this exact cycle, including its supply/meal detours.
            val accepted = actor?.plan?.takeIf { it.token == base.token }
            val station = accepted?.workstation ?: if (accepted == null || actor.cycle.phase in setOf(
                    CitizenPhase.IDLE, CitizenPhase.PAUSED, CitizenPhase.CLOSED, CitizenPhase.TO_STORAGE))
                workstation(city, worker) else null
            if (station != null) base = base.copy(workplace = station.standing, workstation = station, completeAtWorkplace = false)
            else if (accepted == null || actor.cycle.phase in setOf(CitizenPhase.IDLE, CitizenPhase.PAUSED, CitizenPhase.CLOSED,
                    CitizenPhase.TO_STORAGE)) base = base.copy(idleReason = base.idleReason ?: "workstation-unavailable")
        }
        val admitted = if (base.idleReason == null && !productionReady(city, worker)) base.copy(idleReason = "waiting-inputs") else base
        val planned = if (CivsAutonomy.legacyStock(city) && admitted.type != BuildingType.FORESTER && !nativeAuto || admitted.courier != null ||
            admitted.type !in CivsWorksites.TYPES || admitted.idleReason != null) admitted else {
            val work = farmWork ?: workPlan(city, worker)
            if (work == null) {
                val reason = workIdleReason(city, worker)
                if (nativeAuto && reason == "waiting-growth") base else base.copy(idleReason = reason)
            } else base.copy(workplace = work.standing, workMillis = work.durationMillis,
                completeAtWorkplace = true, worldWork = work, autonomousWork = if (work.autonomousVisual) null else base.autonomousWork)
        }
        val accelerated = acceleratedWork(city) && (planned.idleReason == null || planned.idleReason == "placing") &&
            (planned.worldWork?.let { !it.autonomousVisual && it.changes.isNotEmpty() } == true ||
                planned.type == BuildingType.BUILDER_HUT && CivsLabGrowth.paidConstruction(city, planned.token.constructionId))
        val baseMillis = if (accelerated) CivsLabGrowth.workMillis(planned.workMillis) else planned.workMillis
        return planned.copy(workMillis = if (nativeAuto && planned.worldWork == null && session != null)
            session.remainingMillis else CivsResidents.workDuration(worker, baseMillis),
            suppliesNeeded = !workInputsReady(city, worker))
    }

    private fun fullFarmWork(city: Settlement, worker: CivWorker, type: BuildingType?): CivWorldWork? =
        if (type == BuildingType.FARM && city.inventory?.mode == CivStorageMode.PHYSICAL)
            workPlan(city, worker)?.takeIf { it.worksWithFullFarmStore } else null
}
