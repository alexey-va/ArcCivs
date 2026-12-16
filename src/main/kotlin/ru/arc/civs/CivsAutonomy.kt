package ru.arc.civs

import java.util.UUID

/** Only active minutes advance recruitment; pausing or restarting never catches up offline time. */
data class CivAutonomy(val paused: Boolean = false, val recruitmentMinutes: Int = 0,
    val layoutHalfWidth: Int? = null,
    /** Legacy closed products; converted once before physical Auto production starts. */
    val products: Map<CivIndustryProduct, Long>? = null,
    /** Adopted geometry only; unpaid plots are not sites, stock, workers or construction receipts. */
    val plan: CivSettlementPlan? = null,
    /** Legacy capacity observation; physical Auto reads ordinary native storage. */
    val storage: Map<String, CivAutonomousStore>? = null,
    /** A local consumer selected from a full native workplace. Keep its parcel choice across restarts. */
    val requestedWorkshop: BuildingType? = null)

data class CivAutonomyGoal(
    val type: BuildingType,
    val targetLevel: Int,
    val buildingId: UUID?,
    val cost: Stock,
    val missing: Stock,
) {
    val ready: Boolean get() = missing == Stock()
}

/** Auto owns planning and assignments; legacy closed prices remain only for saved pre-migration work. */
object CivsAutonomy {
    fun legacyStock(city: Settlement): Boolean = city.autonomy != null && city.inventory == null

    const val RECRUITMENT_MINUTES = 2
    const val HOUSE_COUNT = 16
    val baseProfile = listOf(BuildingType.BUILDER_HUT, BuildingType.FORESTER, BuildingType.QUARRY,
        BuildingType.FARM, BuildingType.WAREHOUSE, BuildingType.TOWN_HALL, BuildingType.HOUSE, BuildingType.PLAN_BOARD,
        BuildingType.TAVERN, BuildingType.GUARD_TOWER)
    private val industryProfile = listOf(BuildingType.UNIVERSITY, BuildingType.SMELTERY, BuildingType.CRUSHER, BuildingType.BLACKSMITH)
    private val expansionProfile = listOf(BuildingType.WAREHOUSE, BuildingType.FORESTER, BuildingType.QUARRY,
        BuildingType.FARM, BuildingType.FARM)
    val profile = baseProfile + industryProfile
    val completeProfile = baseProfile + List(HOUSE_COUNT - 1) { BuildingType.HOUSE } + industryProfile + expansionProfile
    internal val consumers = listOf(BuildingType.BAKERY, BuildingType.CRUSHER, BuildingType.SAWMILL,
        BuildingType.STONEMASON, BuildingType.SMELTERY, BuildingType.BLACKSMITH, BuildingType.LIBRARY)
    val plotTypes = profile.toSet() + consumers
    val allowedTypes = plotTypes + setOf(BuildingType.WALL, BuildingType.GATE, BuildingType.ROAD, BuildingType.PLAN_BOARD, BuildingType.DECORATION)
    private val upgrades = listOf(BuildingType.FORESTER, BuildingType.QUARRY, BuildingType.FARM,
        BuildingType.WAREHOUSE, BuildingType.HOUSE, BuildingType.BUILDER_HUT, BuildingType.TAVERN, BuildingType.GUARD_TOWER)

    fun cost(type: BuildingType, targetLevel: Int, materials: Map<String, Long>? = null): Stock {
        if (type !in allowedTypes || targetLevel !in 1..type.maxLevel) throw CivsRejection("invalid-building")
        if (type == BuildingType.DECORATION) return CivsDecorationCost.cost(materials ?: throw CivsRejection("blueprint-unavailable"))
        if (type == BuildingType.TOWN_HALL && targetLevel == 1) return Stock(32, 24, 4)
        val industry = when (type) {
            BuildingType.UNIVERSITY -> Stock(48, 32, 8)
            BuildingType.SMELTERY, BuildingType.BLACKSMITH -> Stock(32, 24)
            BuildingType.CRUSHER -> Stock(24, 24)
            else -> null
        }
        if (industry != null) {
            val multiplier = targetLevel.toLong() * targetLevel
            return Stock(industry.wood * multiplier, industry.stone * multiplier, industry.food * multiplier)
        }
        val regular = CivsRules.cost(type, targetLevel)
        return if (type == BuildingType.BUILDER_HUT) {
            val multiplier = targetLevel.toLong() * targetLevel
            Stock(16 * multiplier, 8 * multiplier)
        } else regular
    }

    fun found(
        id: UUID, owner: UUID, name: String, worldId: UUID, center: CivPosition,
        radius: Int, style: String, townHall: CivBuilding, now: Long,
    ): Settlement = CivsRules.validate(CivsRules.found(id, owner, name, worldId, center, radius, style, townHall, now)
        .let { city -> city.copy(autonomy = CivAutonomy(layoutHalfWidth = CivsSettlementGrowth.initialHalfWidth(city))) })

    private fun goal(city: Settlement, building: CivBuilding) = goal(city, building.type,
        if (building.phase == BuildingPhase.SITE) 1 else if (CivsPlanBoardBlueprint.needsRefit(building)) building.level
            else building.level + 1, building.id)

    /** Finish accepted sites before adding another; the hall waits for a real hut and sustainable producers. */
    fun nextGoal(city: Settlement, maximumLevel: (CivBuilding) -> Int = { it.type.maxLevel }): CivAutonomyGoal? {
        if (city.autonomy?.paused != false || city.pendingDeletion != null || city.construction != null) return null
        val hut = city.buildings.firstOrNull { it.type == BuildingType.BUILDER_HUT }
        if (hut == null) return goal(city, BuildingType.BUILDER_HUT, 1, null)
        if (hut.phase == BuildingPhase.SITE) return goal(city, hut)
        val physical = city.inventory?.mode == CivStorageMode.PHYSICAL
        val hallPrerequisites = if (physical) listOf(BuildingType.BUILDER_HUT, BuildingType.FORESTER, BuildingType.QUARRY)
            else baseProfile.takeWhile { it != BuildingType.TOWN_HALL }
        val hallReady = hallPrerequisites.all { type ->
            city.buildings.any { it.type == type && it.phase == BuildingPhase.ACTIVE }
        }
        city.constructionQueue.orEmpty().mapNotNull(city::building).filter { it.type != BuildingType.DECORATION }.firstOrNull {
            it.type != BuildingType.TOWN_HALL || it.phase != BuildingPhase.SITE || hallReady
        }?.let { return goal(city, it) }
        city.buildings.filter { it.phase == BuildingPhase.SITE && it.type !in setOf(BuildingType.TOWN_HALL, BuildingType.DECORATION) }
            .minByOrNull { profile.indexOf(it.type) }?.let { return goal(city, it) }
        city.buildings.firstOrNull(CivsPlanBoardBlueprint::needsRefit)?.let {
            return goal(city, BuildingType.PLAN_BOARD, it.level, it.id)
        }
        // Physical construction keeps its ordinary per-row supplies instead of waiting for another plot.
        if (physical && hallReady) city.buildings.firstOrNull {
            it.type == BuildingType.TOWN_HALL && it.phase == BuildingPhase.SITE
        }?.let { return goal(city, it) }
        val workshop = workshopGoal(city)
        if (workshop != null) {
            // A new storage request can arrive after the ordinary parcel was adopted but before its
            // SITE exists. Finish that one reservation first. The workshop request remains durable.
            val plan = city.autonomy.plan ?: return workshop
            val plot = plan.plots.singleOrNull { !it.isGarden() && city.building(it.building.id) == null }
                ?: return workshop
            val building = plot.building
            if (building.type == workshop.type || building.level != 1 || building.type !in plotTypes ||
                plan.routes[building.id.toString()]?.lastOrNull() != building.entrance) return workshop
            return profileGoal(city, maximumLevel)?.takeIf {
                it.type == building.type && it.targetLevel == 1 && it.buildingId == null &&
                    CivsSettlementPlans.next(city, it.type) == plot
            } ?: workshop
        }
        return profileGoal(city, maximumLevel)
    }

    private fun profileGoal(city: Settlement, maximumLevel: (CivBuilding) -> Int): CivAutonomyGoal? {
        val hall = city.buildings.first { it.type == BuildingType.TOWN_HALL }
        var hallUpgrade: CivAutonomyGoal? = null
        for (type in baseProfile) {
            val existing = city.buildings.firstOrNull { it.type == type }
            if (existing == null) {
                // An established full village must not lose upgrades to a newly added amenity.
                if (type == BuildingType.PLAN_BOARD && CivsRules.buildingCount(city) >= CivsRules.MAX_BUILDINGS) continue
                return goal(city, type, 1, null)
            }
            if (existing.phase == BuildingPhase.SITE) return goal(city, existing)
            if (type == BuildingType.HOUSE && existing.phase == BuildingPhase.ACTIVE) {
                if (hall.phase == BuildingPhase.ACTIVE && hall.level == 1 && maximumLevel(hall) >= 2) {
                    val upgrade = goal(city, hall)
                    if (upgrade.ready) return upgrade
                    hallUpgrade = upgrade
                }
                if (hall.level >= 2) city.buildings.asSequence()
                    .filter { needsFamilyHomeUpgrade(city, it) && maximumLevel(it) > it.level }
                    .map { goal(city, it) }.firstOrNull { it.ready }?.let { return it }
            }
        }
        if (city.buildings.count { it.type == BuildingType.HOUSE } < 3 && CivsRules.buildingCount(city) < CivsRules.MAX_BUILDINGS)
            return goal(city, BuildingType.HOUSE, 1, null)
        hallUpgrade?.let { return it }
        for (type in upgrades) {
            val building = city.buildings.firstOrNull { it.type == type && it.level < 2 && maximumLevel(it) >= 2 } ?: continue
            return goal(city, type, 2, building.id)
        }
        for (type in industryProfile) {
            if (type == BuildingType.BLACKSMITH && !CivsResearch.has(city, CivResearchId.METALLURGY)) continue
            if (CivsResearch.required(type, 1)?.let { !CivsResearch.has(city, it) } == true) continue
            val building = city.buildings.firstOrNull { it.type == type }
            if (building == null) return goal(city, type, 1, null)
            if (building.phase == BuildingPhase.SITE) return goal(city, building)
        }
        if (CivsResearch.has(city, CivResearchId.MATERIALS)) {
            for (type in listOf(BuildingType.UNIVERSITY, BuildingType.SMELTERY, BuildingType.CRUSHER)) {
                val building = city.buildings.firstOrNull { it.type == type && it.level < 2 && maximumLevel(it) >= 2 } ?: continue
                return goal(city, type, 2, building.id)
            }
        }
        if (CivsResearch.has(city, CivResearchId.ENGINEERING)) {
            if (hall.level < 3 && maximumLevel(hall) >= 3) return goal(city, BuildingType.TOWN_HALL, 3, hall.id)
            for (type in listOf(BuildingType.UNIVERSITY, BuildingType.SMELTERY, BuildingType.CRUSHER)) {
                val building = city.buildings.firstOrNull { it.type == type && it.level < 3 && maximumLevel(it) >= 3 } ?: continue
                return goal(city, type, 3, building.id)
            }
            if (hall.level >= 3) {
                // A constrained legacy perimeter must not hide useful upgrades behind a missing new parcel.
                for (type in upgrades + industryProfile) {
                    if (type == BuildingType.BLACKSMITH && !CivsResearch.has(city, CivResearchId.METALLURGY)) continue
                    val building = city.buildings.firstOrNull { it.type == type && it.phase == BuildingPhase.ACTIVE &&
                        it.level < minOf(it.type.maxLevel, maximumLevel(it), hall.level) &&
                        CivsResearch.required(type, it.level + 1)?.let { required -> !CivsResearch.has(city, required) } != true
                    } ?: continue
                    return goal(city, building)
                }
                val types = lateGrowthTypes(city)
                val next = plannedGrowthAlternative(city, types) ?: types.firstOrNull()
                if (next != null) return goal(city, next, 1, null)
            }
        }
        if (hall.level >= 3 && CivsResearch.has(city, CivResearchId.ENGINEERING) &&
            completeProfile.groupingBy { it }.eachCount().all { (type, count) -> city.buildings.count { it.type == type } >= count }) {
            pendingFortifications(city).firstOrNull()?.let { plot ->
                // Exact native materials are priced by the ordinary captured construction owner.
                return CivAutonomyGoal(BuildingType.DECORATION, 1, city.building(plot.building.id)?.id, Stock(), Stock())
            }
        }
        return null
    }

    /** Extra shops may replace repeat outposts, never the last homes. */
    internal fun needsHomeSlots(city: Settlement): Boolean {
        if (city.autonomy?.plan?.grid == null) return false
        val missing = HOUSE_COUNT - city.buildings.count { it.type == BuildingType.HOUSE }
        return missing > 0 && CivsRules.MAX_BUILDINGS - CivsRules.buildingCount(city) <= missing
    }

    private fun lateGrowthTypes(city: Settlement): List<BuildingType> {
        if (CivsRules.buildingCount(city) >= CivsRules.MAX_BUILDINGS) return emptyList()
        if (needsHomeSlots(city)) return listOf(BuildingType.HOUSE)
        return (expansionProfile.distinct() + BuildingType.HOUSE).filter { type ->
            city.buildings.count { it.type == type } < completeProfile.count { it == type }
        }
    }

    internal fun laterGrowthTypes(city: Settlement, primary: BuildingType): List<BuildingType> {
        if (city.inventory?.mode != CivStorageMode.PHYSICAL || city.level() < 3 ||
            !CivsResearch.has(city, CivResearchId.ENGINEERING) ||
            city.buildings.none { it.type == primary } || city.buildings.any { it.phase != BuildingPhase.ACTIVE })
            return emptyList()
        val types = lateGrowthTypes(city)
        if (types.firstOrNull() != primary) return emptyList()
        return types.drop(1).filter { it != BuildingType.HOUSE || hasHousingShortage(city) }
    }

    internal fun hasHousingShortage(city: Settlement): Boolean =
        city.workers.size >= CivsRules.beds(city) && city.workers.size < CivsRules.residentLimit(city)

    private fun plannedGrowthAlternative(city: Settlement, types: List<BuildingType>): BuildingType? {
        if (city.inventory?.mode != CivStorageMode.PHYSICAL || types.size < 2) return null
        val plan = city.autonomy?.plan ?: return null
        val plot = plan.plots.singleOrNull { !it.isGarden() && city.building(it.building.id) == null } ?: return null
        val type = plot.building.type
        if (type == types.first() || type !in types || plot.building.level != 1) return null
        return type.takeIf { CivsSettlementPlans.next(city, type) == plot }
    }

    internal fun pendingFortifications(city: Settlement): List<CivSettlementPlot> = CivsSettlementPlans.current(city)?.plots
        .orEmpty().filter { it.fortification != null && city.building(it.building.id)?.phase != BuildingPhase.ACTIVE }

    internal fun workshopGoal(city: Settlement): CivAutonomyGoal? {
        val type = city.autonomy?.requestedWorkshop ?: return null
        if (city.inventory?.mode != CivStorageMode.PHYSICAL || city.level() < 2 ||
            CivsRules.buildingCount(city) >= CivsRules.MAX_BUILDINGS || city.buildings.any { it.type == type }) return null
        if (type !in profile && needsHomeSlots(city) &&
            city.autonomy.plan?.plots?.none { it.building.type == type } == true) return null
        val required = if (type == BuildingType.BLACKSMITH) CivResearchId.METALLURGY else CivsResearch.required(type, 1)
        val next = if (required == null || CivsResearch.has(city, required)) type else BuildingType.UNIVERSITY
        return if (city.buildings.any { it.type == next }) null else goal(city, next, 1, null)
    }

    /** A full producer or depot can fund a local customer from its actual unreserved ingredients. */
    internal fun missingConsumer(city: Settlement, snapshot: CivSupplySnapshot): BuildingType? {
        if (city.autonomy?.paused != false || city.autonomy.requestedWorkshop != null ||
            city.inventory?.mode != CivStorageMode.PHYSICAL || city.level() < 2 || city.pendingDeletion != null ||
            city.construction != null || !city.constructionQueue.isNullOrEmpty() ||
            city.buildings.any { it.phase != BuildingPhase.ACTIVE } || CivsRules.buildingCount(city) >= CivsRules.MAX_BUILDINGS) return null
        val full = snapshot.stores.values.filter { store ->
            store.type == BuildingType.WAREHOUSE && store.capacity.emptySlots == 0 ||
                store.outputMaterial != null && store.capacity.outputEmptySlots == 0
        }
        if (full.isEmpty()) return null
        fun surplus(store: CivSupplyStore, material: String): Long = ((store.stock[material] ?: 0L) -
            (store.bufferedStock[material] ?: 0L) - (store.desiredStock[material] ?: 0L)).coerceAtLeast(0)
        return consumers.firstOrNull { type ->
            (type in profile || !needsHomeSlots(city)) &&
                city.buildings.none { it.type == type } && CivsProduction.options(type).any { output ->
                val inputs = CivsProduction.inputs(type, output)
                inputs.isNotEmpty() && inputs.any { (material, count) -> full.any { surplus(it, material) >= count } } &&
                    inputs.all { (material, count) -> snapshot.stores.values.any { surplus(it, material) >= count } }
            }
        }
    }

    /** Caller supplies fresh capacity pressure; an accepted site or order keeps its existing priority. */
    internal fun capacityGoal(city: Settlement, maximumLevel: (CivBuilding) -> Int): CivAutonomyGoal? {
        if (city.autonomy?.paused != false || city.inventory?.mode != CivStorageMode.PHYSICAL || city.pendingDeletion != null ||
            city.construction != null || city.constructionQueue.orEmpty().isNotEmpty() ||
            city.buildings.any { it.phase == BuildingPhase.SITE } || city.autonomy.requestedWorkshop != null) return null
        val warehouse = city.buildings.firstOrNull { it.type == BuildingType.WAREHOUSE && it.phase == BuildingPhase.ACTIVE &&
            it.level < minOf(it.type.maxLevel, maximumLevel(it), city.level()) } ?: return null
        return goal(city, warehouse.type, warehouse.level + 1, warehouse.id)
    }

    /** Read-only UI projection of the next goal after the current accepted construction finishes. */
    fun nextGoalAfterCurrent(city: Settlement, maximumLevel: (CivBuilding) -> Int = { it.type.maxLevel }): CivAutonomyGoal? {
        val autonomy = city.autonomy ?: return null
        if (city.pendingDeletion != null) return null
        val order = city.construction
        var projected = city.copy(autonomy = autonomy.copy(paused = false))
        if (order != null) {
            val building = (order.plannedBuilding ?: city.building(order.buildingId)) ?: return null
            val completed = building.copy(level = order.targetLevel, phase = BuildingPhase.ACTIVE)
            projected = projected.copy(construction = null,
                buildings = city.buildings.map { if (it.id == completed.id) completed else it }.let {
                    if (it.any { building -> building.id == completed.id }) it else it + completed
                },
                constructionQueue = city.constructionQueue?.filterNot { it == completed.id })
        }
        return nextGoal(projected, maximumLevel)
    }

    internal fun goal(city: Settlement, type: BuildingType, level: Int, id: UUID?): CivAutonomyGoal {
        val price = if (!legacyStock(city)) Stock() else if (id?.let(city::building)?.let(CivsPlanBoardBlueprint::needsRefit) == true &&
            type == BuildingType.PLAN_BOARD && level == 1) Stock() else cost(type, level)
        val missing = if (!legacyStock(city)) Stock() else Stock((price.wood - city.stock.wood).coerceAtLeast(0),
            (price.stone - city.stock.stone).coerceAtLeast(0), (price.food - city.stock.food).coerceAtLeast(0))
        return CivAutonomyGoal(type, level, id, price, missing)
    }

    private fun needsFamilyHomeUpgrade(city: Settlement, home: CivBuilding): Boolean {
        val population = city.workers.size
        if (home.type != BuildingType.HOUSE || home.phase != BuildingPhase.ACTIVE || home.level >= city.level() ||
            population !in CivsPopulation.IMMIGRANT_POPULATION until CivsRules.residentLimit(city) ||
            city.workers.count(CivsResidents::isChild) >= CivsPopulation.NURSERY_PLACES ||
            city.families.orEmpty().none { it.homeId == home.id }) return false
        val beds = CivsPopulation.houseBeds(home)
        val upgradedBeds = CivsPopulation.houseBeds(home.copy(level = home.level + 1))
        return city.workers.count { it.homeId == home.id } in beds until upgradedBeds &&
            population < CivsRules.beds(city) + upgradedBeds - beds
    }

    internal fun infrastructureDue(city: Settlement, ordinary: CivAutonomyGoal?): Boolean {
        if (ordinary?.ready == true) {
            if (city.autonomy?.requestedWorkshop != null && ordinary.buildingId == null &&
                workshopGoal(city) != null) return false
            val housingPriority = when (ordinary.type) {
                BuildingType.HOUSE -> if (ordinary.targetLevel == 1)
                    city.buildings.none { it.type == BuildingType.HOUSE && it.phase == BuildingPhase.ACTIVE }
                else ordinary.buildingId?.let(city::building)?.let {
                    ordinary.targetLevel == it.level + 1 && needsFamilyHomeUpgrade(city, it)
                } == true
                BuildingType.TOWN_HALL -> ordinary.targetLevel == 2 && city.level() == 1 &&
                    city.buildings.any { it.type == BuildingType.HOUSE && it.phase == BuildingPhase.ACTIVE }
                else -> false
            }
            if (housingPriority || ordinary.buildingId == null && ordinary.targetLevel == 1 &&
                city.level() >= 3 && CivsResearch.has(city, CivResearchId.ENGINEERING) &&
                plannedGrowthAlternative(city, lateGrowthTypes(city)) == ordinary.type) return false
        }
        val adopted = CivsSettlementPlans.current(city)
        return pendingFortifications(city).isEmpty() && city.buildings.count { it.type.isInfrastructure } < CivsRules.MAX_INFRASTRUCTURE &&
            (ordinary == null || ordinary.targetLevel > 1 || adopted != null &&
                city.buildings.lastOrNull()?.type?.isInfrastructure != true) &&
            (if (adopted == null) baseProfile.filterNot { it == BuildingType.PLAN_BOARD }
                else baseProfile.take(6)).all { type ->
                city.buildings.any { it.type == type && it.phase == BuildingPhase.ACTIVE }
            }
    }

    internal fun missingBuilderForAcceptedWork(city: Settlement): Boolean {
        if (city.autonomy?.paused != false || city.pendingDeletion != null) return false
        val buildingId = city.construction?.buildingId ?: city.constructionQueue?.firstOrNull() ?: return false
        return CivsRules.constructionWorkers(city, buildingId).isEmpty()
    }

    /** Recover a missing critical profession after deaths, without interrupting accepted work. */
    internal fun criticalAssignment(city: Settlement, canReassign: (UUID) -> Boolean): Pair<UUID, UUID>? =
        criticalAssignment(city, upkeepBuilderNeeded = false, canReassign = canReassign)

    internal fun criticalAssignment(city: Settlement, upkeepBuilderNeeded: Boolean,
        canReassign: (UUID) -> Boolean): Pair<UUID, UUID>? {
        if (city.autonomy?.paused != false || city.pendingDeletion != null) return null
        fun unstaffed(building: CivBuilding) = CivsRules.slots(city, building) > 0 &&
            city.workers.none { it.assignment == building.id }
        val acceptedBuilderNeeded = missingBuilderForAcceptedWork(city)
        val builder = if (acceptedBuilderNeeded || upkeepBuilderNeeded) {
            city.buildings.firstOrNull { CivsRules.isBuilder(city, it) && CivsRules.builderCanWork(city, it) && unstaffed(it) &&
                (acceptedBuilderNeeded || it.type == BuildingType.BUILDER_HUT && it.phase == BuildingPhase.ACTIVE) }
        } else null
        val hungryFarm = city.buildings.firstOrNull { it.type == BuildingType.FARM && legacyStock(city) && city.stock.food < CivsRules.RECRUIT_FOOD &&
            CivsRules.productionAvailable(city, it) && unstaffed(it) }
        // A staffed tavern returns its keeper before builder recovery borrows the last raw producer.
        val urgent = builder ?: hungryFarm
        val returningTavernkeeper = builder != null && city.buildings.any { CivsRules.staffedTavern(city, it) }
        val industry = CivsIndustry.desiredBuilding(city)?.takeIf(::unstaffed)
        val noIdleWorkers = city.workers.none { worker -> worker.assignment == null && !CivsResidents.isChild(worker) && worker.cargo == null }
        val missingProducer = if (!noIdleWorkers) null else listOf(BuildingType.FARM, BuildingType.FORESTER, BuildingType.QUARRY).firstNotNullOfOrNull { type ->
            city.buildings.firstOrNull { it.type == type && CivsRules.productionAvailable(city, it) && unstaffed(it) }
        }
        val warehouse = city.buildings.firstOrNull { it.type == BuildingType.WAREHOUSE &&
            it.phase == BuildingPhase.ACTIVE && it.control != null && unstaffed(it) }?.takeIf {
            // Industry recovery bypasses bulk idle assignment; keep its courier prerequisite first.
            noIdleWorkers || industry != null
        }
        val tavern = city.buildings.firstOrNull { it.type == BuildingType.TAVERN &&
            it.phase == BuildingPhase.ACTIVE && it.control != null && unstaffed(it) }?.takeIf {
            city.workers.none { worker -> worker.assignment == null && !CivsResidents.isChild(worker) && worker.cargo == null }
        }
        val target = urgent ?: warehouse ?: missingProducer ?: industry ?: tavern
        target ?: return null
        val returningQuarryStaff = CivsRules.excessQuarryWorkers(city).mapTo(hashSetOf()) { it.id }
        val worker = city.workers.sortedBy { worker -> when {
            worker.assignment == null -> 0
            returningTavernkeeper && worker.assignment.let(city::building)?.type == BuildingType.TAVERN -> 1
            else -> 2
        } }.firstOrNull { worker ->
            worker.id !in returningQuarryStaff && !CivsResidents.isChild(worker) &&
                worker.cargo == null && worker.pendingStock == null && worker.hasCollectedItems != true &&
                worker.assignment?.toString() !in city.forestryJobs.orEmpty() &&
                !(city.construction != null && worker.assignment?.let(city::building)?.let { CivsRules.isBuilder(city, it) } == true) &&
                (target.type != BuildingType.TAVERN || worker.assignment?.let(city::building)?.type != BuildingType.TAVERN ||
                    city.workers.count { it.assignment == worker.assignment } > 1) &&
                dispensable(city, worker, preserveRaw = upkeepBuilderNeeded && !acceptedBuilderNeeded ||
                    urgent == null || returningTavernkeeper) && canReassign(worker.id)
        } ?: return null
        return worker.id to target.id
    }

    private fun dispensable(city: Settlement, worker: CivWorker, preserveRaw: Boolean = true): Boolean {
        val assigned = worker.assignment?.let(city::building) ?: return true
        if ((assigned.type == BuildingType.FARM || preserveRaw && assigned.type in setOf(BuildingType.FORESTER, BuildingType.QUARRY)) &&
            city.workers.count { it.assignment == assigned.id } <= 1) return false
        if (CivsRules.isBuilder(city, assigned) && (city.construction != null || city.constructionQueue.orEmpty().isNotEmpty())) return false
        if (assigned.type == BuildingType.WAREHOUSE && city.workers.count { it.assignment == assigned.id } <= 1) return false
        return true
    }

    /** Finish an accepted trip first; the next cycle exposes the ordinary safe-idle reassignment seam. */
    internal fun waitingReassignment(city: Settlement, worker: CivWorker): Boolean {
        if (city.autonomy?.paused != false || city.pendingDeletion != null || !dispensable(city, worker) || worker.cargo != null || worker.pendingStock != null ||
            worker.hasCollectedItems == true || worker.assignment?.toString() in city.forestryJobs.orEmpty()) return false
        val target = CivsIndustry.desiredBuilding(city)?.takeIf { building -> city.workers.none { it.assignment == building.id } } ?: return false
        if (worker.assignment == target.id || city.workers.any { !CivsResidents.isChild(it) && it.assignment == null && it.cargo == null }) return false
        return worker.assignment?.let(city::building)?.type in setOf(BuildingType.FARM, BuildingType.FORESTER, BuildingType.QUARRY,
            BuildingType.BUILDER_HUT, BuildingType.GUARD_TOWER, BuildingType.UNIVERSITY, BuildingType.SMELTERY, BuildingType.CRUSHER, BuildingType.BLACKSMITH)
    }

    fun setPaused(city: Settlement, paused: Boolean): Settlement {
        CivsRules.validate(city)
        val autonomy = city.autonomy ?: throw CivsRejection("invalid-state")
        return changed(city, city.copy(autonomy = autonomy.copy(paused = paused)))
    }

    /** Called after population's one-minute hunger/age step, never from wall-clock elapsed time. */
    fun activeMinute(
        city: Settlement,
        nextName: (Settlement, UUID, CivSex) -> String = CivsNames::name,
        nextId: () -> UUID = UUID::randomUUID,
    ): Settlement {
        CivsRules.validate(city)
        val autonomy = city.autonomy ?: return city
        if (autonomy.paused || city.pendingDeletion != null || !legacyStock(city)) return city
        val stock = city.stock
        val residents = city.workers
        // Food is debited by the observed meal receipt, including awake idle residents.
        var next = city
        val initialAdmissionsPending = (city.immigration?.remaining ?: 0) > 0
        val room = residents.size < minOf(CivsRules.populationLimit(city), CivsRules.beds(city))
        var minutes = if (!initialAdmissionsPending && room) minOf(RECRUITMENT_MINUTES, autonomy.recruitmentMinutes + 1) else 0
        if (minutes == RECRUITMENT_MINUTES && stock.food >= CivsRules.RECRUIT_FOOD) {
            val home = city.buildings.filter { it.type == BuildingType.TOWN_HALL ||
                it.type.isResidence && it.phase == BuildingPhase.ACTIVE }.firstOrNull { building ->
                residents.count { it.homeId == building.id } < if (building.type == BuildingType.TOWN_HALL)
                    CivsPopulation.IMMIGRANT_POPULATION else CivsPopulation.houseBeds(building)
            }
            if (home != null) {
                val id = nextId()
                if (residents.any { it.id == id }) throw CivsRejection("duplicate-worker")
                val sex = CivsPopulation.nextImmigrantSex(next)
                next = next.copy(stock = stock.copy(food = stock.food - CivsRules.RECRUIT_FOOD),
                    workers = residents + CivWorker(id, nextName(next, id, sex).trim(), null,
                        sex = sex, homeId = home.id, hunger = 20))
                minutes = 0
            }
        }
        return changed(city, next.copy(autonomy = autonomy.copy(recruitmentMinutes = minutes)))
    }

    private fun changed(before: Settlement, after: Settlement): Settlement {
        if (before == after) return before
        if (before.revision == Long.MAX_VALUE) throw CivsRejection("arithmetic-overflow")
        return CivsRules.validate(after.copy(revision = before.revision + 1))
    }
}
