package ru.arc.civs

import java.util.UUID

/** A later street may have shared the same paid pavement without replacing it.
 * Bind both its grade and the subset it actually built to the saved job. */
data class CivRoadDeckPeer(val owner: UUID, val capture: CivPerimeterCapture,
    val route: List<CivPosition>, val paid: List<CivPosition>) {
    internal fun detached() = copy(route = java.util.List.copyOf(route), paid = java.util.List.copyOf(paid))
}

/** Some older receipts lowered only the middle of a flat, three-wide embankment.
 * The first reverse lip then met the previous climb without a landing. Restore
 * the retained bed in one payment, without digging into either bank. */
internal class CivsRoadDeck private constructor(
    val proof: CivRoadGround,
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

    private fun job(city: Settlement, source: CivBuilding, old: CivRoadRouteOverride, peer: CivRoadDeckPeer?): CivRoadUpkeep {
        fun target(lane: List<CivPosition>) = CivRoadUpkeep(city.id, city.worldId, city.owner, source.id, source,
            lane[1].copy(y = lane[1].y - 1), CivsRoadFork.PATH, old.originalRoute, emptyList())
        return target(lanes[1]).copy(stairRow = CivRoadStairRow(
            listOf(target(lanes.first()), target(lanes.last())), retiredGrade = old, deckPeer = peer))
    }

    // Both landings must be shared at their original height. Merely
    // crossing a shoulder or starting on the street partway is insufficient.
    private fun parallel(route: List<CivPosition>): Boolean = lanes.first().let { left ->
        java.util.Collections.indexOfSubList(route, left) >= 0 ||
            java.util.Collections.indexOfSubList(route, left.asReversed()) >= 0
    } || lanes.last().let { right ->
        java.util.Collections.indexOfSubList(route, right) >= 0 ||
            java.util.Collections.indexOfSubList(route, right.asReversed()) >= 0
    }

    companion object {
        private fun shape(city: Settlement, source: CivBuilding, old: CivRoadRouteOverride, proof: CivRoadGround): CivsRoadDeck? {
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
            return CivsRoadDeck(proof, lanes, CivsSettlementLayout.pathStair(city.style, dx, dz),
                CivsSettlementLayout.pathStair(city.style, -dx, -dz))
        }

        fun checked(city: Settlement, target: CivRoadUpkeep): CivsRoadDeck {
            val row = requireNotNull(target.stairRow)
            val old = requireNotNull(row.retiredGrade)
            val deck = requireNotNull(old.restored.orEmpty().asSequence().filter { it.near(target.floor) }
                .mapNotNull { shape(city, target.source, old, it) }
                .singleOrNull { it.job(city, target.source, old, row.deckPeer) == target })
            row.deckPeer?.let { peer ->
                val b = requireNotNull(city.building(peer.owner))
                require(b.id != target.source.id && b.phase == BuildingPhase.ACTIVE && !b.type.isInfrastructure &&
                    peer.capture.valid() && peer.capture.id == CivsWarehouseRefit.retainedPlanId(b))
                validateRoadWalk(city, peer.route, minimum = 4)
                require(peer.route.last() == b.entrance && deck.parallel(peer.route))
                require(peer.paid.size <= deck.floors.size && deck.floors.filter { it in peer.paid } == peer.paid)
            }
            return deck
        }

        /** Retire one run. All other payments and the order in which they
         * were made must survive an interrupted multi-section repair. */
        fun remaining(city: Settlement, target: CivRoadUpkeep): Map<String, CivRoadRouteOverride>? {
            val proof = checked(city, target).proof
            val previous = requireNotNull(target.stairRow?.retiredGrade)
            val paid = requireNotNull(previous.restored) - proof
            val key = target.source.id.toString()
            val all = city.roadRouteOverrides.orEmpty()
            if (paid.isEmpty()) return (all - key).takeIf { it.isNotEmpty() }
            val start = previous.route.indexOf(proof.walk.first())
            val route = previous.route.toMutableList()
            for (i in proof.walk.indices) route[start + i] = previous.originalRoute[start + i]
            val updated = previous.copy(route = route.toList(), restored = paid)
            updated.validated(city, target.source)
            return all + (key to updated)
        }

        /** The old cursor may have selected a single column before the new
         * network was published. Only reject new submissions, never replay. */
        fun obsolete(city: Settlement, work: CivWorldWork): Boolean {
            if (work.upkeep?.stairRow?.retiredGrade != null) return false
            for ((owner, previous) in city.roadRouteOverrides ?: return false) for (proof in previous.restored.orEmpty()) {
                if (owner != proof.owner.toString() || proof.walk.first().y >= proof.oldFeet ||
                    work.changes.none { proof.near(it.position) }) continue
                val source = city.building(proof.owner) ?: continue
                val deck = shape(city, source, previous, proof) ?: continue
                if (work.changes.any { (p) -> deck.floors.any { it.x == p.x && it.z == p.z } }) return true
            }
            return false
        }

        /** The old proof alone cannot reclaim a captured shoulder, a new crossing or a neighbour's land. */
        fun repairs(city: Settlement, access: CivAutonomousAccess, profiles: Map<UUID, Map<Long, CivPosition>>,
            protected: MutableSet<Long>, replayFormerRows: Boolean,
            reserved: (Long) -> Boolean): List<CivRoadUpkeep> {
            val overrides = city.roadRouteOverrides ?: return emptyList()
            val jobs = mutableListOf<CivRoadUpkeep>()
            for ((key, old) in overrides) section@ for (proof in old.restored.orEmpty()) {
                if (replayFormerRows && old.restored?.size != 1) continue
                if (key != proof.owner.toString()) continue
                val source = city.building(proof.owner) ?: continue
                val deck = shape(city, source, old, proof) ?: continue
                // Even when a new claim vetoes the repair, do not let the
                // ordinary one-column pass reopen this obsolete trench.
                deck.floors.mapTo(protected) { civsTerrainKey(it.x, it.z) }
                if (!CivsRoadGrounds.confirmed(city, access, key, old, proof, emptyMap())) continue
                val caps = access.sharedRoadCaptures.getValue(source.id).preparedFor(old.originalRoute)
                if (deck.floors.any { floor ->
                        val k = civsTerrainKey(floor.x, floor.z)
                        floor !in caps || reserved(k) ||
                            access.reservedFortificationPorts.any { CivsAutonomousGeometry.horizontalContains(it, floor) }
                    }) continue
                var peer: CivRoadDeckPeer? = null
                for ((id, profile) in profiles) {
                    if (id == source.id || deck.floors.none { civsTerrainKey(it.x, it.z) in profile }) continue
                    val shared = access.sharedRoadCaptures[id] ?: continue@section
                    if (replayFormerRows || peer != null || city.building(id) != shared.source || shared.source.phase != BuildingPhase.ACTIVE ||
                        shared.source.type.isInfrastructure || access.routes[id] != shared.route || !deck.parallel(shared.route) ||
                        deck.floors.any { floor -> profile[civsTerrainKey(floor.x, floor.z)]?.let { it != floor } == true })
                        continue@section
                    val otherCaps = shared.preparedFor(shared.route)
                    peer = CivRoadDeckPeer(id, shared.capture, shared.route, deck.floors.filter { it in otherCaps })
                }
                jobs += deck.job(city, source, old, peer)
            }
            return jobs
        }
    }
}
