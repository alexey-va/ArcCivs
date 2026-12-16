package ru.arc.civs

/** One payment for the entire cross-section. The centre is the ordinary target. */
data class CivRoadStairRow(val wings: List<CivRoadUpkeep>, val fullDescent: Boolean = false,
    val turnFlight: Boolean = false, val retiredGrade: CivRoadRouteOverride? = null, val deckPeer: CivRoadDeckPeer? = null,
    val formerHallBank: Boolean = false, val levelCut: Boolean = false, val curb: CivPerimeterCapture? = null) {
    // A native observation can use the off-thread projection. It is not a
    // receipt witness. Copies, validation and recovery always rederive the cut.
    @Transient internal var compiledCut: CivsRoadLevelCut? = null

    internal fun detached() = copy(wings = wings.map { it.detached() }, retiredGrade = retiredGrade?.detached(),
        deckPeer = deckPeer?.detached())

    internal fun lanes(centre: CivRoadUpkeep): List<CivRoadUpkeep> =
        if (wings.size == 2) listOf(wings[0], centre.copy(stairRow = null), wings[1])
        else listOf(centre.copy(stairRow = null), wings.single())

    internal fun validate(city: Settlement, centre: CivRoadUpkeep) {
        require(city.inventory?.mode == CivStorageMode.PHYSICAL && centre.stairRow === this)
        if (curb != null) CivsRoadCurb.validate(centre)
        if (levelCut) {
            CivsRoadLevelCut.checked(city, centre)
            return
        }
        require(retiredGrade != null || deckPeer == null)
        require(!formerHallBank || turnFlight && retiredGrade == null && centre.routeOverride == null)
        if (retiredGrade != null) {
            CivsRoadDeck.checked(city, centre)
            return
        }
        if (centre.routeOverride != null) {
            // Only the centre can publish the override. Its wings are projections
            // of that very same signed section, never additional route changes.
            // Before full sections, a deep cut could start with a single paid stair
            // row. Recreate that exact projection only when replaying its old receipt.
            require(this == CivsRoadStairRows.opening(centre.copy(stairRow = null), fullDescent))
            if (!fullDescent) require(CivsRoadStairRows.aligned(centre, wings))
            return
        }
        require(!fullDescent)
        if (turnFlight) CivsRoadTurnFlight.checked(centre, city.style)
        else if (curb == null) require(CivsRoadStairRows.aligned(centre, wings))
        for (wing in wings) {
            require(wing.stairRow == null && wing.routeOverride == null && wing.waitingBatch == null && wing.queueAllows(city))
            wing.validated(city)
        }
    }

    /** Partition by column, never by list order. A resumed lane can already be finished. */
    internal fun validateChanges(city: Settlement, centre: CivRoadUpkeep, changes: List<CivPlanBlock>) {
        if (curb != null) {
            require(changes.size in 1..3 && changes == lanes(centre).filter { lane -> changes.any { it.position == lane.floor } }
                .map { CivPlanBlock(it.floor, CivsRoadCurb.STONE, CivsRoadFork.PATH) })
            return
        }
        if (levelCut) return CivsRoadLevelCut.checked(city, centre).validateChanges(city, centre, changes)
        if (retiredGrade != null) return CivsRoadDeck.checked(city, centre).validateChanges(changes)
        if (turnFlight) return CivsRoadTurnFlight.checked(centre, city.style).validateChanges(changes)
        centre.raisedWalk()?.let { walk ->
            require(changes == walk.raisedChanges(city.style))
            return
        }
        centre.loweredWalk()?.let { walk ->
            val saved = changes.associateBy { it.position }
            require(changes == walk.loweredChanges(city.style) { saved[it]?.before })
            return
        }
        require(changes.size in 1..3 * (CivsAutonomousTerraform.MAXIMUM_CHANGE + CivsRoadMaintenance.MAX_CLEARANCE))
        var seen = 0
        for (lane in lanes(centre)) {
            val part = lane.columnChanges(changes)
            if (part.isNotEmpty()) CivsRoadMaintenance.validateChanges(city, lane, part)
            seen += part.size
        }
        require(seen == changes.size)
    }
}

internal fun CivRoadUpkeep.columnChanges(changes: List<CivPlanBlock>) =
    changes.filter { it.position.x == floor.x && it.position.z == floor.z }

/** An isolated first upward row would block all three lanes of an existing
 * level road. Only a short, fully witnessed lift can open in one payment.
 * The ordinary road and previously started repairs keep their existing grade. */
private const val MAX_GRADE_ROWS = 8

internal fun CivRoadUpkeep.raisedWalk(): CivRoadGround? = if (stairRow == null) null else
    routeOverride?.restored?.lastOrNull()?.takeIf { it.priorWalk == null && it.walk.first().y > it.oldFeet }

// Do not reinterpret older, already paid one-column receipts on recovery.
internal fun CivRoadUpkeep.measuredDescent() = routeOverride?.restored?.lastOrNull()?.takeIf { grade ->
    grade.priorWalk == null && grade.walk.firstOrNull()?.let { it.y < grade.oldFeet } == true
}

internal fun CivRoadUpkeep.loweredWalk(): CivRoadGround? =
    if (stairRow?.fullDescent == true) measuredDescent() else null

/** Lower a short signed section together with both lips. A single lowered path block
 * between full blocks is a 17/16 step. No worker should ever leave that trap behind.
 * The same function reproduces every saved before-image and finish after restart. */
internal fun CivRoadGround.loweredChanges(style: String, read: (CivPosition) -> String?): List<CivPlanBlock>? {
    if (walk.size !in CivsRoadGrounds.MIN_CHANGED..MAX_GRADE_ROWS || priorWalk != null) return null
    val dx = walk[1].x - walk[0].x
    val dz = walk[1].z - walk[0].z
    fun height(i: Int) = walk.getOrNull(i)?.y ?: oldFeet
    val changes = arrayListOf<CivPlanBlock>()
    // At most (8 * (3 + 1) + 2) * 3 cells. Finish a lane before touching the next.
    for (side in -1..1) for (i in -1..walk.size) {
        val feet = height(i)
        if (i in walk.indices && oldFeet - feet !in 1..CivsRoadTerraces.MAX_DEPTH) return null
        val cap = CivPosition(walk.first().x + i * dx + side * dz, oldFeet - 1, walk.first().z + i * dz - side * dx)
        val before = read(cap)
        if (before != "minecraft:dirt_path" && before != "minecraft:coarse_dirt") return null
        val surface = when {
            height(i - 1) < feet -> CivsSettlementLayout.pathStair(style, -dx, -dz)
            height(i + 1) < feet -> CivsSettlementLayout.pathStair(style, dx, dz)
            else -> "minecraft:dirt_path"
        }
        if (feet == oldFeet) {
            changes += CivPlanBlock(cap, before, surface)
            continue
        }
        changes += CivPlanBlock(cap, before, "minecraft:air")
        for (y in cap.y - 1 downTo feet) {
            val at = cap.copy(y = y)
            if (read(at) != "minecraft:dirt") return null
            changes += CivPlanBlock(at, "minecraft:dirt", "minecraft:air")
        }
        val floor = cap.copy(y = feet - 1)
        val ground = read(floor) ?: return null
        if (!CivsRoadMaintenance.clearanceGround(ground)) return null
        changes += CivPlanBlock(floor, ground, surface)
    }
    return changes
}

internal fun CivRoadGround.raisedChanges(style: String): List<CivPlanBlock> {
    require(walk.size in CivsRoadGrounds.MIN_CHANGED..MAX_GRADE_ROWS && priorWalk == null)
    val dx = walk[1].x - walk[0].x
    val dz = walk[1].z - walk[0].z
    // At most eight signed rows. Apply lane by lane so two routes stay clear
    // even while replaying the individual before-images of a paid receipt.
    return buildList {
        for (side in -1..1) for ((i, feet) in walk.withIndex()) {
            require(feet.y - oldFeet in 1..CivsRoadTerraces.MAX_DEPTH)
            val surface = when {
                (walk.getOrNull(i - 1)?.y ?: oldFeet) < feet.y -> CivsSettlementLayout.pathStair(style, -dx, -dz)
                (walk.getOrNull(i + 1)?.y ?: oldFeet) < feet.y -> CivsSettlementLayout.pathStair(style, dx, dz)
                else -> "minecraft:dirt_path"
            }
            for (y in oldFeet until feet.y) {
                val at = CivPosition(feet.x + side * dz, y, feet.z - side * dx)
                add(CivPlanBlock(at, "minecraft:air", if (y == feet.y - 1) surface else "minecraft:cobblestone"))
            }
        }
    }
}

/** Compiled once, on the retained-plan executor. A missing wing never becomes a one-block job. */
internal class CivsRoadStairRows private constructor(private val byFloor: Map<CivPosition, CivRoadUpkeep>,
    private val hasTurns: Boolean, private val held: Set<CivPosition>) {
    fun at(floor: CivPosition) = byFloor[floor]

    fun reportable(target: CivRoadUpkeep) = target.floor !in held && (!requiresRow(target) || byFloor.containsKey(target.floor))

    fun job(target: CivRoadUpkeep): CivRoadUpkeep? {
        if (target.floor in held) return null
        if (!requiresRow(target)) {
            val grouped = byFloor[target.floor]
            if (target.stairRow?.curb != null || grouped?.stairRow?.curb != null) return target.takeIf { it === grouped }
            if (grouped?.stairRow?.levelCut == true) return grouped.takeIf { it.floor == target.floor }
            if (hasTurns && grouped?.stairRow?.turnFlight == true) return null
            return target
        }
        return byFloor[target.floor]?.takeIf { it.floor == target.floor }
    }

    companion object {
        private fun requiresRow(target: CivRoadUpkeep) = isTread(target) || target.measuredDescent() != null

        private fun isTread(target: CivRoadUpkeep): Boolean {
            if (target.verge != null || target.wallCleanup != null || "_stairs[" !in target.after) return false
            // Some authored ROAD strips have always been exactly one block wide.
            // Their accepted bounds, never a missing target, establish that width.
            if (target.source.type == BuildingType.ROAD && target.authoredAfter != null) {
                val box = target.source.bounds
                val across = side(target, 1) ?: return true
                if (if (across.x == target.floor.x) box.min.z == box.max.z else box.min.x == box.max.x) return false
            }
            return true
        }

        private fun side(centre: CivRoadUpkeep, delta: Int): CivPosition? {
            val p = centre.floor
            return when (centre.after.substringAfter("[facing=").substringBefore(',')) {
                "north", "south" -> p.copy(x = p.x + delta)
                "east", "west" -> p.copy(z = p.z + delta)
                else -> null
            }
        }

        fun aligned(c: CivRoadUpkeep, wings: List<CivRoadUpkeep>): Boolean {
            if (!isTread(c) || !c.after.endsWith(",half=bottom,shape=straight,waterlogged=false]") ||
                wings.any { !isTread(it) || it.after != c.after || it.hall != c.hall || it.forkPartner != c.forkPartner }) return false
            val left = side(c, -1) ?: return false
            val right = side(c, 1) ?: return false
            if (wings.size == 1) {
                // A retained access can run flush with its own building. A missing
                // witness, a blocked block or a future reservation cannot narrow a road.
                val wing = wings.single()
                val wall = when (wing.floor) { left -> right; right -> left; else -> return false }
                if (c.source.type.isInfrastructure || c.hall != null || c.forkPartner != null || c.routeOverride != null ||
                    wing.source != c.source || wing.route != c.route || !c.source.bounds.contains(wall.x, wall.y, wall.z)) return false
            } else if (wings.size != 2 || wings[0].floor != left || wings[1].floor != right) return false
            if (c.hall != null || c.forkPartner != null || c.source.type == BuildingType.ROAD)
                return wings.all { it.source == c.source }
            return c.route?.contains(c.floor.copy(y = c.floor.y + 1)) == true
        }

        /** New terrain is not in the old target list. Require a full shoulder and
         * a lower landing on both sides of the very first change of grade. */
        fun opening(c: CivRoadUpkeep, fullDescent: Boolean = c.measuredDescent() != null): CivRoadStairRow? {
            val repair = c.routeOverride ?: return null
            if (c.junction != null || c.waitingBatch != null || repair.route != c.route) return null
            repair.restored?.lastOrNull()?.let { proof ->
                if (proof.priorWalk == null && proof.walk.first().y > proof.oldFeet) {
                    if (proof.walk.size > MAX_GRADE_ROWS) return null
                    val feet = c.floor.copy(y = c.floor.y + 1)
                    if (feet != proof.walk.first() && feet != proof.walk.last()) return null
                }
            }
            val high = c.floor
            val descent = if (fullDescent) c.measuredDescent() ?: return null else null
            if (descent != null && (descent.walk.size !in CivsRoadGrounds.MIN_CHANGED..MAX_GRADE_ROWS ||
                    descent.walk.first() != high.copy(y = high.y + 1))) return null
            val low = CivsSettlementLayout.routeDownhill(high, repair.route)
            if (low == null && descent == null) return null
            val profile = CivsAutonomousTerraform.roadProfile(repair.route)
            fun at(x: Int, z: Int) = profile[civsTerrainKey(x, z)]
            fun wing(offset: Int): CivRoadUpkeep? {
                val p = if (descent == null) side(c, offset) ?: return null
                    else if (descent.walk[1].x == high.x) high.copy(x = high.x + offset)
                    else high.copy(z = high.z + offset)
                if (at(p.x, p.z) != p) return null
                if (low != null) {
                    val down = low.copy(x = low.x + p.x - high.x, z = low.z + p.z - high.z)
                    if (at(down.x, down.z) != down || CivsSettlementLayout.routeDownhill(p, repair.route) != down) return null
                }
                val neighbours = listOfNotNull(at(p.x - 1, p.z), at(p.x + 1, p.z), at(p.x, p.z - 1), at(p.x, p.z + 1))
                    .filter { kotlin.math.abs(it.y - p.y) <= 1 }
                return c.copy(floor = p, neighbours = neighbours)
            }
            return CivRoadStairRow(listOf(wing(-1) ?: return null, wing(1) ?: return null), fullDescent)
        }

        /** Two parallel routes may share two of their three treads. The route
         * that continued straight into the rise has priority over the branch
         * that just turned alongside it, even if its plot was reserved later. */
        private fun straightLead(c: CivRoadUpkeep): Int {
            val route = c.route ?: return 0
            val p = c.floor
            val end = route.indexOf(p.copy(y = p.y + 1))
            if (end < 1) return 0
            val dx = p.x - route[end - 1].x
            val dz = p.z - route[end - 1].z
            var start = end - 1
            while (start > 0 && route[start].x - route[start - 1].x == dx &&
                route[start].z - route[start - 1].z == dz) start--
            return end - start
        }

        fun compile(targets: List<CivRoadUpkeep>, turns: Map<CivPosition, CivRoadUpkeep> = emptyMap(),
            buildings: List<CivBuilding> = emptyList(),
            overrides: Map<String, CivRoadRouteOverride>? = null): CivsRoadStairRows? {
            val treads = targets.filter { requiresRow(it) || it.stairRow?.curb != null }
            val byFloor = hashMapOf<CivPosition, CivRoadUpkeep>()
            byFloor.putAll(turns)
            val held = if (buildings.isNotEmpty()) CivsRoadLevelCut.compile(targets, overrides, byFloor) else emptySet()
            if (treads.isEmpty() && byFloor.isEmpty() && held.isEmpty()) return null
            val candidates = treads.filter { it.routeOverride == null && it.floor !in held && it.stairRow?.curb == null }.associateBy { it.floor }
            for (c in treads) {
                if (c.floor in held || byFloor[c.floor]?.stairRow?.levelCut == true) continue
                if (c.stairRow?.curb != null) {
                    val lanes = c.stairRow.lanes(c)
                    if (lanes.none { it.floor in byFloor || it.floor in held }) for (lane in lanes) byFloor[lane.floor] = c
                    continue
                }
                if (c.routeOverride != null) {
                    val row = opening(c) ?: continue
                    byFloor[c.floor] = c.copy(stairRow = row)
                    continue
                }
                if (c.floor in byFloor) continue
                val wings = listOfNotNull(candidates[side(c, -1)], candidates[side(c, 1)])
                if (wings.any { it.floor in byFloor } || !aligned(c, wings)) continue
                // Only an adjacent, complete alternative needs a tie break.
                // Keep the worker's distance order for every ordinary row.
                if (buildings.isNotEmpty() && wings.size == 2 && c.route != null && wings.any { other ->
                        if (other.source.id == c.source.id || other.route == null) return@any false
                        val outer = candidates[side(other, if (other === wings.first()) -1 else 1)] ?: return@any false
                        if (outer.floor in byFloor || !aligned(other, if (other === wings.first()) listOf(outer, c)
                                else listOf(c, outer))) return@any false
                        val lead = straightLead(c)
                        val rival = straightLead(other)
                        rival > lead || rival == lead && buildings.indexOf(other.source) < buildings.indexOf(c.source)
                    }) continue
                val job = c.copy(stairRow = CivRoadStairRow(wings))
                byFloor[c.floor] = job
                for (wing in wings) byFloor[wing.floor] = job
            }
            return CivsRoadStairRows(byFloor, turns.isNotEmpty(), held)
        }
    }
}
