package ru.arc.civs

import java.util.UUID

/** A real container and its pickup position; the receipt owner rechecks live contents and reach. */
data class CivResidentFoodSource(val buildingId: UUID, val container: CivPosition, val standing: CivPosition,
    val material: String = "BREAD", val servingFor: UUID? = null, val servingTicket: UUID? = null,
    /** A planning hint for scarce shared food. The receipt still debits the actual plain slots. */
    val contestedPortions: Int? = null) {
    internal val pickupLimit get() = if (contestedPortions == null) CivsResidentFood.BATCH else 1
}

/** FOOD is converted once at 1:1. Pickup transfers existing bread; neither transition feeds a resident. */
data class CivResidentFoodReceipt(val buildingId: UUID, val stockBefore: Stock, val materialized: Int = 0,
    val material: String = "BREAD", val servingFor: UUID? = null, val servingTicket: UUID? = null) {
    fun validated(city: Settlement, transfer: CivCollectedTransfer) {
        val worker = city.workers.single { it.id == transfer.workerId }
        val building = city.building(buildingId) ?: error("Missing food building")
        require(CivsResidentFood.eligible(city, worker, building))
        require(servingTicket == null || servingFor != null)
        servingFor?.let { guestId ->
            val guest = city.workers.single { it.id == guestId }
            require(materialized == 0 && CivsTavernMeals.keeper(city, worker, guest, building))
        }
        require(transfer.ground.isEmpty() && transfer.homeId == null && transfer.containers.isNotEmpty())
        require(materialized in 0..CivsResidentFood.BATCH)
        require(material.matches(Regex("[A-Z][A-Z0-9_]{0,63}")))
        val after = CivsEquipment.slots(worker)
        var carried = 0
        repeat(maxOf(transfer.before.size, after.size)) { slot ->
            val before = transfer.before.getOrNull(slot)
            val next = after.getOrNull(slot)
            if (before != next) {
                require(slot >= CivsEquipment.BAG && (before == null || before.material == material && before.data == null) &&
                    next?.material == material && next.data == null && next.amount > (before?.amount ?: 0))
                carried += next.amount - (before?.amount ?: 0)
            }
        }
        var native = 0
        transfer.containers.forEach { change ->
            require(change.containerType in CIVS_STORAGE_TYPES && change.slot in 0..26 && change.before != change.after)
            require(city.contains(change.container.x, change.container.z) &&
                (change.container == building.control || building.phase == BuildingPhase.ACTIVE &&
                    building.bounds.contains(change.container.x, change.container.y, change.container.z)))
            require(city.buildings.none { it.id != building.id && it.control == change.container })
            require(change.container != building.control || change.containerType == "BARREL")
            listOfNotNull(change.before, change.after).forEach {
                it.validated()
                require(it.material == material && it.data == null)
            }
            val delta = (change.after?.amount ?: 0) - (change.before?.amount ?: 0)
            require(if (materialized > 0) delta > 0 else delta < 0)
            native += delta
        }
        if (materialized > 0) {
            require(city.autonomy != null && city.inventory == null && carried == 0 && native == materialized && material == "BREAD")
            require(CivsResidentFood.reserveBuilding(city, building))
            require(stockBefore.food >= materialized && city.stock == stockBefore.copy(food = stockBefore.food - materialized))
        } else require(city.stock == stockBefore && carried in 1..CivsResidentFood.BATCH && native == -carried)
    }
}

internal object CivsResidentFood {
    // Retain the existing four-bread supply batch; no new hunger, reward or production rate.
    const val BATCH = 4

    /** Only the last portions in a shared store need a turn. Private supplies retain their usual batch. */
    fun contestedPortions(city: Settlement, building: CivBuilding, stock: Long): Int? {
        if (stock < 1L || stock >= city.workers.size + BATCH - 1L || !reserveBuilding(city, building)) return null
        val hungry = city.workers.count { it.cargo == null && CivsResidents.hunger(it) <= 6 }
        // The usual batch is safe only when it leaves at least one unit per other hungry resident.
        return stock.toInt().takeIf { hungry > 1 && it - BATCH < hungry - 1 }
    }

    fun unfedMinutes(worker: CivWorker): Long? = worker.life?.let { it.awakeMinutes - (it.lastMealMinute ?: 0L) }

    val mealPriority = compareBy<CivWorker>(CivsResidents::hunger)
        .thenByDescending { unfedMinutes(it) ?: 0L }
        .thenBy { it.id }

    fun allowsNearbyPickup(city: Settlement, servingFor: UUID?, servingTicket: UUID?): Boolean =
        city.inventory?.mode != CivStorageMode.VIRTUAL && servingFor == null && servingTicket == null

    fun tavern(city: Settlement): CivBuilding? = city.buildings.firstOrNull {
        it.type == BuildingType.TAVERN && it.phase == BuildingPhase.ACTIVE && it.control != null
    }

    fun tavernStock(city: Settlement): Long = (city.workers.size.toLong() * BATCH).coerceIn(BATCH.toLong(), 64L)

    fun localBakery(city: Settlement): CivBuilding? {
        if (city.autonomy?.paused != false || city.inventory?.mode != CivStorageMode.PHYSICAL) return null
        return city.buildings.firstOrNull { bakery ->
            bakery.type == BuildingType.BAKERY && bakery.control != null && CivsRules.productionAvailable(city, bakery) &&
                city.workers.any { it.assignment == bakery.id && !CivsResidents.isChild(it) }
        }
    }

    fun reserveBuilding(city: Settlement, building: CivBuilding): Boolean = building.phase == BuildingPhase.ACTIVE &&
        building.type in setOf(BuildingType.TOWN_HALL, BuildingType.WAREHOUSE, BuildingType.TAVERN)

    fun eligible(city: Settlement, worker: CivWorker, building: CivBuilding): Boolean =
        city.pendingDeletion == null && city.autonomy?.paused != true && city.workers.any { it.id == worker.id } &&
            (building.type in setOf(BuildingType.TOWN_HALL,
                BuildingType.TAVERN, BuildingType.WAREHOUSE) || building.id == worker.homeId || building.id == worker.assignment)
}
