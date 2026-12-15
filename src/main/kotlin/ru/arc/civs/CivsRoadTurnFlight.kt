package ru.arc.civs

import java.util.UUID
import kotlin.math.abs

/**
 * An older paid approach could turn and climb on the very next block. The
 * inside shoulder of its first tread then belonged to the lower street too.
 * Keep that signed block as bedding. The second row needs this new step in
 * order to have a downhill neighbour in all three lanes.
 */
internal class CivsRoadTurnFlight private constructor(
    val lanes: List<List<CivPosition>>,
    val corner: List<CivPosition>,
    val raised: CivPosition,
    val stair: String,
    private val formerHallBank: Boolean,
) {
    // The positions in each lane are feet, the receipt and capture use floors.
    val floors = lanes.flatMap { lane -> (1..2).map { lane[it].copy(y = lane[it].y - 1) } }
    val signed = floors.map { if (it == raised) it.copy(y = it.y - 1) else it }

    fun changes(read: (CivPosition) -> String?): List<CivPlanBlock>? {
        val result = ArrayList<CivPlanBlock>(6)
        for (p in floors) {
            val before = read(p) ?: return null
            if (before == stair) continue
            // The inner upper block can also be absent after the former
            // hall bank was cut. Its signed floor and support are both
            // required and verified again on native capture and replay.
            if (before == "minecraft:air") {
                if (p != raised && p != floors.last()) return null
            } else if (before == CivsEntrancePath.GRASS) {
                if (!formerHallBank || p != floors[2] && p != floors[3]) return null
            } else if (p == raised || before != CivsStreetStairs.BED && before != CivsRoadFork.PATH) return null
            result += CivPlanBlock(p, before, stair)
        }
        return result
    }

    fun validateChanges(changes: List<CivPlanBlock>) {
        require(changes.size in 1..6)
        val original = changes.associateBy { it.position }
        require(changes == this.changes { p -> original[p]?.before ?: stair })
    }

    class Schedule {
        val jobs = hashMapOf<CivPosition, CivRoadUpkeep>()
        val protected = hashSetOf<CivPosition>()
        val upper = hashSetOf<CivPosition>()
    }

    companion object {
        private fun witnessed(target: CivRoadUpkeep) = target.preparedCap && target.route != null &&
            !target.source.type.isInfrastructure && target.routeOverride == null && target.junction == null &&
            target.forkPartner == null && target.hall == null && target.wallCleanup == null &&
            target.verge == null && target.waitingBatch == null && !target.requirePreparedCap

        fun shape(centre: CivRoadUpkeep, style: String): CivsRoadTurnFlight? {
            if (!witnessed(centre) || "_stairs[" !in centre.after) return null
            val route = requireNotNull(centre.route)
            val first = centre.floor.copy(y = centre.floor.y + 1)
            return shape(route, route.indexOf(first), style, centre.stairRow?.formerHallBank == true)?.takeIf { it.stair == centre.after }
        }

        private fun shape(route: List<CivPosition>, i: Int, style: String, formerHallBank: Boolean = false): CivsRoadTurnFlight? {
            if (i !in 2 until route.lastIndex - 1) return null
            val first = route[i]
            val sign = if (route[i - 1].y == first.y - 1) 1 else -1
            val low = route[i - sign]
            val lead = route[i - 2 * sign]
            val second = route[i + sign]
            val next = route[i + 2 * sign]
            val dx = first.x - low.x
            val dz = first.z - low.z
            val sx = lead.x - low.x
            val sz = lead.z - low.z
            if (abs(dx) + abs(dz) != 1 || abs(sx) + abs(sz) != 1 || dx * sx + dz * sz != 0 ||
                low.y != first.y - 1 || lead.y != low.y ||
                second != CivPosition(first.x + dx, first.y + 1, first.z + dz) ||
                next.x != second.x + dx || next.z != second.z + dz || next.y !in second.y..second.y + 1) return null
            val section = listOf(low, first, second, next)
            val lanes = (-1..1).map { side -> section.map { it.copy(x = it.x + sx * side, z = it.z + sz * side) } }
            val raised = CivPosition(first.x + sx, first.y - 1, first.z + sz)
            return CivsRoadTurnFlight(lanes, listOf(lead) + section, raised,
                CivsSettlementLayout.pathStair(style, -dx, -dz), formerHallBank)
        }

        /** Called on the retained-plan executor, never from a resident tick. */
        fun repairs(city: Settlement, targets: List<CivRoadUpkeep>, access: CivAutonomousAccess,
            profiles: Map<UUID, Map<Long, CivPosition>>, replayFormerRows: Boolean, reserved: (Long) -> Boolean): Schedule {
            val result = Schedule()
            val index by lazy(LazyThreadSafetyMode.NONE) { targets.associateBy { it.floor } }
            // The former hall sometimes planted turf on the two signed centre
            // caps. Reconstruct that precise bank once on the plan executor.
            val former by lazy(LazyThreadSafetyMode.NONE) {
                access.hallWitness?.takeIf { it.onAxisGrades }?.let {
                    access.hallApproach(city, it.copy(onAxisGrades = false))
                }
            }
            for ((owner, route) in access.routes) for (i in 2 until route.lastIndex - 1) {
                if (route[i - 1].y == route[i].y || route[i + 1].y == route[i].y) continue
                val shape = shape(route, i, city.style) ?: continue
                // Later claims may veto the repair. They never authorize a flat
                // maintenance job to remove one of the previously paid treads.
                result.protected.addAll(shape.signed)
                val centre = index[shape.signed[2]] ?: continue
                val source = centre.source
                if (source.id != owner || centre.route != route || centre.after != shape.stair ||
                    source.id.toString() in city.roadRouteOverrides.orEmpty()) continue
                // A second destination may use the very same corner. Check
                // its full ordered walk and grade once, not once per lane.
                if (profiles.any { (id, other) ->
                        id != owner && shape.signed.any { civsTerrainKey(it.x, it.z) in other } &&
                            (replayFormerRows || city.building(id)?.type?.isInfrastructure != false ||
                                java.util.Collections.indexOfSubList(access.routes[id].orEmpty(), shape.corner) < 0 ||
                                shape.signed.any { other[civsTerrainKey(it.x, it.z)] != it })
                    }) continue
                if (!shape.signed.all { p ->
                        val k = civsTerrainKey(p.x, p.z)
                        val target = index[p]
                        p !in result.jobs && target != null && target.source == source && target.route == route && witnessed(target) &&
                            !reserved(k) && profiles[source.id]?.get(k) == p &&
                            access.reservedFortificationPorts.none { CivsAutonomousGeometry.horizontalContains(it, p) }
                    }) continue
                val wings = listOf(index.getValue(shape.signed[0]), index.getValue(shape.signed[4]))
                val bank = former?.let { it.bank(shape.floors[2]) && it.bank(shape.floors[3]) } == true
                val job = centre.copy(stairRow = CivRoadStairRow(wings, turnFlight = true, formerHallBank = bank))
                for (p in shape.signed) result.jobs[p] = job
                val top = shape.lanes[1].last()
                if (top.y > route[i].y + 1) result.upper.add(top.copy(y = top.y - 1))
            }
            return result
        }

        fun checked(centre: CivRoadUpkeep, style: String): CivsRoadTurnFlight {
            val turn = requireNotNull(shape(centre, style))
            val row = requireNotNull(centre.stairRow)
            require(row.turnFlight && !row.fullDescent && row.wings.size == 2)
            for ((i, wing) in row.wings.withIndex()) require(wing.stairRow == null && witnessed(wing) &&
                wing.source == centre.source && wing.route == centre.route && wing.floor == turn.signed[i * 4])
            val route = requireNotNull(centre.route)
            require(turn.signed.all { CivsAutonomousTerraform.roadProfileContains(route, it) })
            return turn
        }
    }
}
