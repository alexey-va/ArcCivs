package ru.arc.civs

import java.util.UUID

/** Some older receipts lowered only the middle of a flat, three-wide embankment.
 * The first reverse lip then met the previous climb without a landing. Restore
 * the retained bed in one payment, without digging into either bank. */
internal class CivsRoadDeck private constructor(
    val lanes: List<List<CivPosition>>,
    private val firstLip: String,
    private val lastLip: String,
) {
    val floors = lanes.flatMap { lane -> lane.subList(1, lane.lastIndex).map { it.copy(y = it.y - 1) } }

    fun changes(read: (CivPosition) -> String?): List<CivPlanBlock>? {
        val length = lanes.first().size - 2
        val complete = BooleanArray(length)
        val states = ArrayList<String>(floors.size)
        var unfinished = -1
        for ((i, floor) in floors.withIndex()) {
            val before = read(floor) ?: return null
            states += before
            if (before == CivsRoadFork.PATH) continue
            val row = i % length
            if (before == CivsStreetStairs.BED) {
                if (unfinished == -1) unfinished = row
                continue
            }
            val expected = when (row) {
                0 -> firstLip
                length - 1 -> lastLip
                else -> "minecraft:air"
            }
            if (before != expected) return null
            complete[row] = true
        }
        // Pay for the final surface once. If only the rough bed is left,
        // finish a single row so the old cut can retire with real work.
        if (unfinished != -1 && complete.none { it }) complete[unfinished] = true
        val result = arrayListOf<CivPlanBlock>()
        for ((i, floor) in floors.withIndex()) if (complete[i % length] && states[i] != CivsRoadFork.PATH) {
            result += CivPlanBlock(floor, states[i], CivsRoadFork.PATH)
        }
        return result
    }

    fun validateChanges(changes: List<CivPlanBlock>) {
        require(changes.size in 1..floors.size)
        val edits = changes.associateBy { it.position }
        require(this.changes { edits[it]?.before ?: CivsRoadFork.PATH } == changes)
    }

    private fun job(city: Settlement, source: CivBuilding, old: CivRoadRouteOverride): CivRoadUpkeep {
        fun target(lane: List<CivPosition>) = CivRoadUpkeep(city.id, city.worldId, city.owner, source.id, source,
            lane[1].copy(y = lane[1].y - 1), CivsRoadFork.PATH, old.originalRoute, emptyList())
        return target(lanes[1]).copy(stairRow = CivRoadStairRow(
            listOf(target(lanes.first()), target(lanes.last())), retiredGrade = old))
    }

    companion object {
        private fun shape(city: Settlement, source: CivBuilding, old: CivRoadRouteOverride): CivsRoadDeck? {
            val proof = old.restored?.singleOrNull() ?: return null
            if (source.phase != BuildingPhase.ACTIVE || source.id != proof.owner || proof.priorWalk != null ||
                city.inventory?.mode != CivStorageMode.PHYSICAL || proof.walk.any { it.y != proof.oldFeet - 1 } ||
                city.roadRouteOverrides?.get(source.id.toString()) != old) return null
            old.validated(city, source)
            val start = old.route.indexOf(proof.walk.first())
            val end = start + proof.walk.lastIndex
            val original = old.originalRoute
            if (start < 2 || end + 2 >= original.size || old.route.subList(start, end + 1) != proof.walk ||
                CivsRoadGrounds.levelLandings(original, start, proof.walk.size, proof.oldFeet)) return null
            val dx = proof.walk[1].x - proof.walk[0].x
            val dz = proof.walk[1].z - proof.walk[0].z
            val section = original.subList(start - 2, end + 3)
            val lanes = (-1..1).map { side -> section.map { p -> p.copy(x = p.x + side * dz, z = p.z - side * dx) } }
            return CivsRoadDeck(lanes, CivsSettlementLayout.pathStair(city.style, dx, dz),
                CivsSettlementLayout.pathStair(city.style, -dx, -dz))
        }

        fun checked(city: Settlement, target: CivRoadUpkeep): CivsRoadDeck {
            val old = requireNotNull(target.stairRow?.retiredGrade)
            val deck = requireNotNull(shape(city, target.source, old))
            require(deck.job(city, target.source, old) == target)
            return deck
        }

        /** The old cursor may have selected a single column before the new
         * network was published. Only reject new submissions, never replay. */
        fun obsolete(city: Settlement, work: CivWorldWork): Boolean {
            if (work.upkeep?.stairRow?.retiredGrade != null) return false
            for ((owner, previous) in city.roadRouteOverrides ?: return false) {
                val proof = previous.restored?.singleOrNull() ?: continue
                if (owner != proof.owner.toString() || proof.walk.first().y >= proof.oldFeet ||
                    work.changes.none { proof.near(it.position) }) continue
                val source = city.building(proof.owner) ?: continue
                val deck = shape(city, source, previous) ?: continue
                if (work.changes.any { (p) -> deck.floors.any { it.x == p.x && it.z == p.z } }) return true
            }
            return false
        }

        /** The old proof alone cannot reclaim a captured shoulder, a new crossing or a neighbour's land. */
        fun repairs(city: Settlement, access: CivAutonomousAccess, profiles: Map<UUID, Map<Long, CivPosition>>,
            protected: MutableSet<Long>,
            reserved: (Long) -> Boolean): List<CivRoadUpkeep> {
            val overrides = city.roadRouteOverrides ?: return emptyList()
            return overrides.mapNotNull { (key, old) ->
                val proof = old.restored?.singleOrNull() ?: return@mapNotNull null
                val source = city.building(proof.owner) ?: return@mapNotNull null
                if (key != source.id.toString()) return@mapNotNull null
                val deck = shape(city, source, old) ?: return@mapNotNull null
                // Even when a new claim vetoes the repair, do not let the
                // ordinary one-column pass reopen this obsolete trench.
                deck.floors.mapTo(protected) { civsTerrainKey(it.x, it.z) }
                if (!CivsRoadGrounds.confirmed(city, access, key, old, proof, emptyMap())) return@mapNotNull null
                val caps = access.sharedRoadCaptures.getValue(source.id).preparedFor(old.originalRoute)
                if (deck.floors.any { floor ->
                        val k = civsTerrainKey(floor.x, floor.z)
                        floor !in caps || reserved(k) || profiles.any { (id, other) -> id != source.id && k in other } ||
                            access.reservedFortificationPorts.any { CivsAutonomousGeometry.horizontalContains(it, floor) }
                    }) return@mapNotNull null
                deck.job(city, source, old)
            }
        }
    }
}
