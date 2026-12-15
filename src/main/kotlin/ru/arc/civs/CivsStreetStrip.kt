package ru.arc.civs

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import kotlin.math.abs

/**
 * The closest centre owns a road column. On a tie the lower centre wins.
 * A hairpin may therefore steal the outside of an earlier flight from two
 * blocks away, without ever touching its centre. Check both directions.
 * Reused inside one detached search. Flat streets need only the centre map.
 */
internal class CivsStreetStrip {
    private val centres = Long2IntOpenHashMap().apply { defaultReturnValue(Int.MAX_VALUE) }
    private var wings: Long2IntOpenHashMap? = null

    fun clear() {
        centres.clear()
        wings?.clear()
    }

    fun centre(x: Int, y: Int, z: Int) {
        centres.put(civsTerrainKey(x, z), y)
    }

    fun row(x: Int, y: Int, z: Int, dx: Int, dz: Int) {
        val map = wings ?: Long2IntOpenHashMap().also { it.defaultReturnValue(Int.MIN_VALUE); wings = it }
        map.put(civsTerrainKey(x + dz, z - dx), y)
        map.put(civsTerrainKey(x - dz, z + dx), y)
    }

    fun acceptsCentre(x: Int, y: Int, z: Int, key: Long): Boolean {
        if (centres.containsKey(key)) return false
        val steps = wings ?: return true
        return steps.get(key) == Int.MIN_VALUE &&
            steps.get(civsTerrainKey(x - 1, z)) <= y && steps.get(civsTerrainKey(x + 1, z)) <= y &&
            steps.get(civsTerrainKey(x, z - 1)) <= y && steps.get(civsTerrainKey(x, z + 1)) <= y
    }

    private fun acceptsSide(x: Int, y: Int, z: Int): Boolean {
        val key = civsTerrainKey(x, z)
        return !centres.containsKey(key) && wings?.containsKey(key) != true &&
            centres.get(civsTerrainKey(x - 1, z)) >= y && centres.get(civsTerrainKey(x + 1, z)) >= y &&
            centres.get(civsTerrainKey(x, z - 1)) >= y && centres.get(civsTerrainKey(x, z + 1)) >= y
    }

    fun acceptsRow(x: Int, y: Int, z: Int, dx: Int, dz: Int) =
        acceptsSide(x + dz, y, z - dx) && acceptsSide(x - dz, y, z + dx)

    /** A final fit to the terrain can introduce new steps after the search.
     * The original path is still available if the fit folds onto itself. */
    fun fits(route: List<CivPosition>): Boolean {
        clear()
        var previousRow = -1
        for ((i, p) in route.withIndex()) {
            if (!acceptsCentre(p.x, p.y, p.z, civsTerrainKey(p.x, p.z))) return false
            centre(p.x, p.y, p.z)
            if (i == 0) continue
            val a = route[i - 1]
            if (a.y == p.y) continue
            val dx = p.x - a.x
            val dz = p.z - a.z
            if (abs(dx) + abs(dz) != 1) return false
            if (previousRow != i - 1) {
                if (!acceptsRow(a.x, a.y, a.z, dx, dz)) return false
                row(a.x, a.y, a.z, dx, dz)
            }
            if (!acceptsRow(p.x, p.y, p.z, dx, dz)) return false
            row(p.x, p.y, p.z, dx, dz)
            previousRow = i
        }
        return true
    }
}
