package ru.arc.civs

import it.unimi.dsi.fastutil.longs.LongOpenHashSet

/** Small negative footprint for one obstructed slice. Only a final cut, immediately
 * followed by its signed turf, can use it. Ordinary earthwork never builds this set. */
internal class CivsBankClearance(private val plan: CivPlacementPlan, slice: List<CivPlanBlock>,
    protected: Set<CivPosition>) {
    private val terrain = requireNotNull(plan.terrain)
    private val snow = hashSetOf<CivPosition>()
    private val sides = LongOpenHashSet(slice.size * 4)
    private var cursor = 0

    init {
        for (cell in slice) {
            if (cell.after != "minecraft:air") continue
            val p = cell.position
            val top = p.copy(y = p.y + 1)
            if (top !in terrain.platformEdgeCells.orEmpty()) snow += top
            sides.add(civsTerrainKey(p.x + 1, p.z))
            sides.add(civsTerrainKey(p.x - 1, p.z))
            sides.add(civsTerrainKey(p.x, p.z + 1))
            sides.add(civsTerrainKey(p.x, p.z - 1))
        }
        protected.forEach(::exclude)
        terrain.requiredGrass.orEmpty().forEach(::exclude)
        terrain.waterFloors().forEach(::exclude)
    }

    private fun exclude(p: CivPosition) {
        snow.remove(p)
        sides.remove(civsTerrainKey(p.x, p.z))
    }

    // At most 16 source cells. Yield between slices of immutable metadata just as
    // for other scans. No second world scan, per-building index or new chunk loads.
    private val size = terrain.blocks.size + plan.blocks.size
    fun advance(): Boolean {
        if (cursor == size) return true
        val end = minOf(cursor + 128, size)
        while (cursor < end) {
            val cell = if (cursor < terrain.blocks.size) terrain.blocks[cursor]
                else plan.blocks[cursor - terrain.blocks.size]
            exclude(cell.position)
            cursor++
        }
        return cursor == size
    }

    fun freeTop(p: CivPosition) = cursor == size && p in snow
    fun freeColumn(key: Long) = cursor == size && key in sides
}
