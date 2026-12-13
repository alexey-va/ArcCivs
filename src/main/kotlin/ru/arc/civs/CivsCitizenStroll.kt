package ru.arc.civs

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sqrt

/** Points of interest are directions for an outing. They grant no entrance, work or inventory access. */
internal class CitizenStrollPlace(val building: CivBuilding, val status: String, val landmark: CitizenPoint,
    private val cells: Object2IntOpenHashMap<CivPosition>?, private val distances: ShortArray?) {
    val hasStreet get() = distances != null

    fun nearby(at: CitizenPoint, road: Int = roadSteps(at)): Boolean =
        road <= 4 && (road >= 0 || status != CivsCitizenStroll.STREET) &&
            abs(at.y - landmark.y) <= 2.0 && at.distanceSquared(landmark) in 2.0..10.0

    fun roadSteps(at: CitizenPoint): Int = if (distances == null) -1 else
        roadSteps(CivPosition(kotlin.math.floor(at.x).toInt(), citizenSupportY(at.y), kotlin.math.floor(at.z).toInt()))

    fun roadSteps(support: CivPosition?): Int {
        if (support == null || distances == null || cells == null) return -1
        val index = cells.getInt(support)
        return if (index < 0) -1 else distances[index].toInt()
    }

    fun direct(at: CitizenPoint) = sqrt(at.distanceSquared(landmark)).toInt()

    /** A spur painted towards the door can be a dead end. Never compare its air distance to street length. */
    fun preference(start: CitizenPoint, fromRoad: Int, feet: CitizenPoint, road: Int): Int = when {
        fromRoad >= 0 && road < 0 -> -2048
        nearby(feet, road) -> 4096
        fromRoad < 0 && road >= 0 -> 2048 - road.coerceAtMost(512)
        fromRoad >= 0 -> (fromRoad - road).coerceIn(-24, 24) * 56
        else -> (direct(start) - direct(feet)).coerceIn(-24, 24) * 56
    }
}

/**
 * Reuse the accepted street grades at publication, off the server thread. A handful of shared,
 * reverse distance tables lets a walker choose the correct arm of a bend with no per-walker
 * village search. The ordinary short flood still has to prove every step against the real floor.
 */
internal object CivsCitizenStroll {
    private const val MAX_PLACES = 12
    private const val MAX_CELLS = 4096
    const val STREET = "walk-street"
    private class Stop(val building: CivBuilding, val status: String, val at: CivPosition)

    private fun status(building: CivBuilding): String? = when (building.type) {
        BuildingType.DECORATION -> if (CivsParks.isPark(building.schematicId)) "walk-park" else null
        BuildingType.PLAN_BOARD -> "walk-board"
        BuildingType.BAKERY -> "walk-bakery"
        BuildingType.TAVERN -> "walk-tavern"
        BuildingType.LIBRARY -> "walk-library"
        BuildingType.UNIVERSITY -> "walk-university"
        BuildingType.HOUSE -> "walk-neighbourhood"
        else -> null
    }

    fun places(buildings: List<CivBuilding>, supports: Set<CivPosition> = emptySet(),
               routes: Map<UUID, List<CivPosition>> = emptyMap()): List<CitizenStrollPlace> {
        val venues = buildings.filter { it.phase == BuildingPhase.ACTIVE && status(it) != null }
            .sortedBy { it.type == BuildingType.HOUSE }.take(MAX_PLACES)
        if (supports.isEmpty() || supports.size > MAX_CELLS)
            return venues.map { CitizenStrollPlace(it, requireNotNull(status(it)), it.entrance.point(), null, null) }
        val stops = venues.mapTo(ArrayList()) { Stop(it, requireNotNull(status(it)), it.entrance) }
        if (stops.size < 2 && routes.isNotEmpty()) addStreetStops(stops, buildings, routes, supports)
        if (stops.isEmpty()) return emptyList()
        val cells = Object2IntOpenHashMap<CivPosition>(supports.size)
        cells.defaultReturnValue(-1)
        val grades = supports.toList()
        for (i in grades.indices) cells.put(grades[i], i)
        val edges = IntArray(grades.size * 4) { -1 }
        for (i in grades.indices) {
            val p = grades[i]
            for (direction in 0..3) {
                val x = p.x + when (direction) { 0 -> 1; 1 -> -1; else -> 0 }
                val z = p.z + when (direction) { 2 -> 1; 3 -> -1; else -> 0 }
                var next = cells.getInt(CivPosition(x, p.y, z))
                if (next < 0) next = cells.getInt(CivPosition(x, p.y + 1, z))
                if (next < 0) next = cells.getInt(CivPosition(x, p.y - 1, z))
                edges[4 * i + direction] = next
            }
        }
        val queue = IntArray(grades.size)
        return stops.map { stop ->
            val door = stop.at
            var nearest = -1
            var distance = 17L
            for (i in grades.indices) {
                val p = grades[i]
                val dx = p.x.toLong() - door.x
                val dy = p.y.toLong() + 1 - door.y
                val dz = p.z.toLong() - door.z
                val d = dx * dx + dy * dy + dz * dz
                if (abs(dy) <= 1 && d < distance) { nearest = i; distance = d }
                if (d == 0L) break
            }
            val remaining = if (nearest < 0) null else ShortArray(grades.size) { -1 }.also { steps ->
                var read = 0
                var write = 1
                queue[0] = nearest
                steps[nearest] = 0
                while (read < write) {
                    val i = queue[read++]
                    for (edge in 4 * i until 4 * i + 4) {
                        val next = edges[edge]
                        if (next < 0 || steps[next] >= 0) continue
                        steps[next] = (steps[i] + 1).toShort()
                        queue[write++] = next
                    }
                }
            }
            CitizenStrollPlace(stop.building, stop.status, door.point(), cells, remaining)
        }
    }

    /** Until public venues open, vary the stops along paid branches, away from the hall and loading doors. */
    private fun addStreetStops(stops: MutableList<Stop>, buildings: List<CivBuilding>,
                               routes: Map<UUID, List<CivPosition>>, supports: Set<CivPosition>) {
        for (building in buildings) {
            if (building.phase != BuildingPhase.ACTIVE) continue
            when (building.type) {
                BuildingType.BUILDER_HUT, BuildingType.FORESTER, BuildingType.QUARRY, BuildingType.FARM -> Unit
                else -> continue
            }
            val route = routes[building.id] ?: continue
            if (route.lastIndex < 18 || route.last() != building.entrance) continue
            val far = minOf(60, route.lastIndex * 2 / 3)
            for (target in intArrayOf(far, far / 2)) {
                if (stops.size >= MAX_PLACES) return
                // A shared branch can pass another loading door. Move the stop a few cells back.
                for (index in target downTo maxOf(12, target - 6)) {
                    val p = route[index]
                    if (p.copy(y = p.y - 1) !in supports) continue
                    if (p.within(route.first(), 10) || stops.any { p.within(it.at, 12) } ||
                        buildings.any { it.bounds.contains(p.x, p.y, p.z) ||
                            p.within(it.entrance, 6) }) continue
                    stops += Stop(building, STREET, p)
                    break
                }
            }
        }
    }

    private fun CivPosition.within(other: CivPosition, radius: Int): Boolean {
        val dx = x.toDouble() - other.x
        val dy = y.toDouble() - other.y
        val dz = z.toDouble() - other.z
        return dx * dx + dy * dy + dz * dz < radius * radius
    }

    fun choose(places: List<CitizenStrollPlace>, at: CitizenPoint, previous: UUID?, turn: Int,
               lastStop: CitizenPoint? = null, occupied: Int = 0): CitizenStrollPlace? {
        if (places.isEmpty()) return null
        val first = Math.floorMod(turn, places.size)
        var street: CitizenStrollPlace? = null
        var sameBranch: CitizenStrollPlace? = null
        for (offset in places.indices) {
            val index = (first + offset) % places.size
            if (occupied and (1 shl index) != 0) continue
            val place = places[index]
            if (place.landmark == lastStop || place.landmark.distanceSquared(at) !in 100.0..5184.0) continue
            if (previous == place.building.id) {
                if (place.status == STREET && sameBranch == null) sameBranch = place
                continue
            }
            if (place.status != STREET) return place
            if (street == null) street = place
        }
        return street ?: sameBranch
    }
}
