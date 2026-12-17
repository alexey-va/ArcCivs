package ru.arc.civs

/** Vertical steps away from a level pad. One extra horizontal block can form a shallow shelf. */
internal object CivsSlopeContour {
    const val REACH = 5

    fun distance(bounds: CivBox, x: Int, z: Int) = distance(bounds, x, z, REACH)

    fun distance(bounds: CivBox, x: Int, z: Int, reach: Int): Int {
        val rimX = x.coerceIn(bounds.min.x, bounds.max.x)
        val rimZ = z.coerceIn(bounds.min.z, bounds.max.z)
        val dx = kotlin.math.abs(x.toLong() - rimX)
        val dz = kotlin.math.abs(z.toLong() - rimZ)
        val band = maxOf(dx, dz) + minOf(dx, dz) / 2
        if (band > reach) return reach
        // Move the shelf every two to four blocks. Coarse spatial noise shifts the bends
        // without moving the first row or creating isolated bumps. Use the nearest rim
        // point so the same phase applies across a ray and around a corner.
        val phase = Math.floorMod(rimX.toLong() + rimZ, 28)
        val patch = (rimX shr 3) * 73_856_093 xor ((rimZ shr 3) * 19_349_663)
        val jitter = (patch ushr 24) and 1
        val shelf = 1 + (minOf(phase, 28 - phase) + jitter) / 3
        return band.toInt() - if (band > shelf) 1 else 0
    }
}
