package ru.arc.civs

import java.util.UUID

/**
 * The old four slots could hold four maximum-size projects. Share that cell budget between smaller
 * builds while retaining the last four even for unusually long states. Store and runtime have separate owners.
 */
internal class CivsPlanCache<V : Any>(private val weight: (V) -> Int) {
    private class Entry<V>(val value: V, val weight: Int)
    private val byUse = LinkedHashMap<UUID, Entry<V>>(LIMIT, .75f, true)

    operator fun get(id: UUID): V? = byUse[id]?.value

    operator fun set(id: UUID, value: V) {
        if (byUse[id]?.value === value) return
        byUse[id] = Entry(value, weight(value))
        if (byUse.size <= MINIMUM) return
        var total = byUse.values.sumOf { it.weight.toLong() }
        val oldest = byUse.values.iterator()
        while (byUse.size > MINIMUM && (byUse.size > LIMIT || total > BUDGET)) {
            total -= oldest.next().weight
            oldest.remove()
        }
    }

    fun remove(id: UUID) { byUse.remove(id) }
    fun removeIf(expired: (UUID, V) -> Boolean) { byUse.entries.removeIf { (id, entry) -> expired(id, entry.value) } }
    fun clear() { byUse.clear() }

    private companion object {
        const val MINIMUM = 4
        const val LIMIT = 16
        const val BUDGET = MINIMUM * CivsStore.MAX_PLAN_BLOCKS
    }
}

/** Count cells, auxiliary positions and long block states. Only called when preparing a plan off Main. */
internal fun CivPlacementPlan.cacheWeight(): Int {
    fun cells(blocks: List<CivPlanBlock>) = blocks.sumOf { 1 + (it.before.length + it.after.length) / 128 }
    val buildingCost = cells(blocks) + building.transit.orEmpty().size
    val land = terrain ?: return buildingCost
    return buildingCost + cells(land.blocks) + land.route.size + land.waterFoundations.orEmpty().size +
        land.requiredGrass.orEmpty().size + land.paidGateFloors.orEmpty().size + land.paidWaterFloors.orEmpty().size
}
