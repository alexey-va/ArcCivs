package ru.arc.civs

/** Retiring stairs needs the same three lanes as installing them. A path is
 * 15/16 high, so lowering one end of a short crest on its own strands walkers
 * at the next block. Derive the entire cut from the two retained walks. */
internal class CivsRoadLevelCut private constructor(
    private val repair: CivRoadRouteOverride, private val run: IntRange,
) {
    private val first = repair.route[run.first]
    private val anchor = if (first == repair.originalRoute[run.first]) run.first + 1 else run.first
    private val dx = first.x - repair.route[run.first - 1].x
    private val dz = first.z - repair.route[run.first - 1].z

    private fun floor(i: Int, side: Int): CivPosition {
        val p = repair.route[i]
        return CivPosition(p.x + side * dz, p.y - 1, p.z - side * dx)
    }

    private fun downhill(i: Int) = when {
        repair.route[i].y > repair.route[i - 1].y -> -1
        i < repair.route.lastIndex && repair.route[i].y > repair.route[i + 1].y -> 1
        else -> 0
    }

    private fun finish(i: Int, style: String): String {
        val slope = downhill(i)
        return if (slope == 0) CivsRoadFork.PATH else CivsSettlementLayout.pathStair(style, slope * dx, slope * dz)
    }

    /** A cut cannot assume neighbouring repairs will also be carried out. */
    fun walk(side: Int) = (run.first - 1..minOf(run.last + 1, repair.route.lastIndex)).map { i ->
        val p = repair.route[i]
        CivPosition(p.x + side * dz, p.y, p.z - side * dx)
    }

    fun workRow(changed: CivPosition) = floor(run.first + (changed.x - first.x) * dx + (changed.z - first.z) * dz, 0)

    fun floors() = run.flatMap { i -> (-1..1).map { floor(i, it) } }

    private fun row(c: CivRoadUpkeep): CivRoadStairRow? {
        val profile = CivsAutonomousTerraform.roadProfile(repair.route)
        val old = CivsAutonomousTerraform.roadProfile(repair.originalRoute)
        fun at(x: Int, z: Int) = profile[civsTerrainKey(x, z)]
        for (i in run) for (side in -1..1) {
            val p = floor(i, side)
            val slope = downhill(i)
            val lower = if (slope == 0) null else floor(i + slope, side)
            if (at(p.x, p.z) != p || old[civsTerrainKey(p.x, p.z)]?.y != repair.originalRoute[i].y - 1 ||
                CivsSettlementLayout.routeDownhill(p, repair.route) != lower) return null
        }
        fun wing(side: Int): CivRoadUpkeep {
            val p = floor(anchor, side)
            val neighbours = listOfNotNull(at(p.x - 1, p.z), at(p.x + 1, p.z), at(p.x, p.z - 1), at(p.x, p.z + 1))
                .filter { kotlin.math.abs(it.y - p.y) <= 1 }
            return c.copy(floor = p, neighbours = neighbours, stairRow = null)
        }
        return CivRoadStairRow(listOf(wing(-1), wing(1)), levelCut = true).also { it.compiledCut = this }
    }

    /** Only lower the original ribbon. An older column payment may have
     * finished any subset already. It gets neither a new edit nor a charge. */
    fun changes(city: Settlement, c: CivRoadUpkeep, read: (CivPosition) -> String?): List<CivPlanBlock>? {
        val pavement by lazy(LazyThreadSafetyMode.NONE) { CivsRoadMaintenance.ownedPavement(city, c) }
        val changes = arrayListOf<CivPlanBlock>()
        for (side in -1..1) for (i in run) {
            val p = floor(i, side)
            val after = finish(i, city.style)
            val before = read(p) ?: return null
            val top = repair.originalRoute[i].y - 1
            if (before != after && before != CivsRoadFork.PATH && !CivsRoadMaintenance.clearanceGround(before)) return null
            for (y in top downTo p.y + 1) {
                val at = p.copy(y = y)
                val data = read(at) ?: return null
                if (CivsTownHallApproach.air(data)) continue
                if (!CivsRoadMaintenance.clearanceGround(data) && data !in pavement[at].orEmpty()) return null
                changes += CivPlanBlock(at, data, "minecraft:air")
            }
            if (before != after) changes += CivPlanBlock(p, before, after)
        }
        return changes
    }

    fun outside(site: CivConstructionSite) = (-1..1).all { side -> walk(side).all(site::outside) }

    /** A waiting builder may close a torn row, never start an intact one. */
    fun split(edits: List<CivPlanBlock>): Boolean {
        val touched = edits.mapTo(hashSetOf()) { civsTerrainKey(it.position.x, it.position.z) }
        return edits.any { (p, before, after) ->
            if ("_stairs[" !in before || after != "minecraft:air") return@any false
            val i = run.first + (p.x - first.x) * dx + (p.z - first.z) * dz
            i in run && (-1..1).any { side -> floor(i, side).let { civsTerrainKey(it.x, it.z) !in touched } }
        }
    }

    fun validateChanges(city: Settlement, c: CivRoadUpkeep, edits: List<CivPlanBlock>) {
        require(edits.size in 1..run.count() * 3 * 4)
        if (c.waitingBatch != null) require(split(edits))
        val saved = edits.associateBy { it.position }
        require(edits == changes(city, c) { at ->
            val i = run.first + (at.x - first.x) * dx + (at.z - first.z) * dz
            saved[at]?.before ?: if (at.y == repair.route[i].y - 1) finish(i, city.style) else "minecraft:air"
        })
    }

    companion object {
        /** Never open a grade or pave its old top while construction is waiting.
         * A previously committed grade still needs a native check for a torn row. */
        fun waitingRepairs(jobs: List<CivRoadUpkeep>): List<CivRoadUpkeep> {
            val retiring by lazy(LazyThreadSafetyMode.NONE) { hashSetOf<CivPosition>() }
            for (job in jobs) {
                val proposal = job.routeOverride ?: continue
                val cut = job.stairRow?.compiledCut ?: continue
                for (i in cut.run) for (side in -1..1)
                    retiring += cut.floor(i, side).copy(y = proposal.originalRoute[i].y - 1)
            }
            return jobs.filter { it.waitingRepair &&
                it.floor !in retiring && it.stairRow?.wings?.none { wing -> wing.floor in retiring } != false }
        }

        /** A shifted climb also promotes the unchanged upper landing to a tread.
         * Stop there. No turn, rise in the ground, or unrelated shoulder is part of the cut. */
        fun span(repair: CivRoadRouteOverride, run: IntRange): IntRange? {
            if (repair.restored != null) return null
            if (repair.hump(run)) return run
            if (run.count() > 8 || !repair.terrace(run)) return null
            val route = repair.route
            val a = run.first - 1
            val b = run.last + 1
            val climb = route[b].y > route[a].y
            val top = if (climb) b else a
            val low = if (climb) a else b
            val direction = if (climb) 1 else -1
            if (top == 0 || route[low + direction].y != route[low].y ||
                route[top].y != route[top - direction].y + 1 ||
                repair.originalRoute[top - direction].y != route[top].y) return null
            val dx = route[a + 1].x - route[a].x
            val dz = route[a + 1].z - route[a].z
            for (i in a + 1..b) {
                val p = route[i]
                if (p.x - route[i - 1].x != dx || p.z - route[i - 1].z != dz ||
                    direction * (p.y - route[i - 1].y) < 0 ||
                    i in run && repair.originalRoute[i].y - p.y !in 1..3) return null
            }
            return if (climb) run.first..b else a..run.last
        }

        private fun plain(c: CivRoadUpkeep) = c.junction == null && c.forkPartner == null && c.hall == null &&
            c.wallCleanup == null && c.verge == null && c.waitingBatch == null && !c.requirePreparedCap

        private fun eligible(c: CivRoadUpkeep, repair: CivRoadRouteOverride) = c.route == repair.route && plain(c)

        // Only a matching flat path may share an already paid row. Two touching shoulders
        // are not a crossing, and a stair, authored cap or a missing witness still holds it.
        private fun sharedPath(c: CivRoadUpkeep, centre: CivPosition, cut: CivsRoadLevelCut): Boolean {
            val route = c.route ?: return false
            return c.after == CivsRoadFork.PATH && c.authoredAfter == null && c.stairRow == null &&
                !c.source.type.isInfrastructure && plain(c) &&
                cut.run.any { cut.repair.route[it] in route } &&
                CivsAutonomousTerraform.roadProfileContains(route, centre.copy(y = centre.y - 1)) &&
                CivsAutonomousTerraform.roadProfileContains(route, c.floor)
        }

        private fun find(c: CivRoadUpkeep, repair: CivRoadRouteOverride): CivsRoadLevelCut? {
            if (repair.restored != null || !eligible(c, repair)) return null
            val feet = c.floor.copy(y = c.floor.y + 1)
            val run = repair.runs().firstOrNull { repair.route[it.first] == feet } ?: return null
            return CivsRoadLevelCut(repair, span(repair, run) ?: return null)
        }

        fun checked(city: Settlement, c: CivRoadUpkeep): CivsRoadLevelCut {
            val repair = requireNotNull(c.routeOverride ?: city.roadRouteOverrides?.get(c.source.id.toString()))
            require(c.waitingBatch == null || c.routeOverride == null)
            val original = if (c.waitingBatch == null) c else c.copy(waitingBatch = null)
            val cut = requireNotNull(find(original, repair))
            require(c.stairRow != null && c.after == cut.finish(cut.anchor, city.style) && c.stairRow == cut.row(original))
            return cut
        }

        /** Keep the raw columns as witnesses for old receipts. Only the builder
         * projection folds work, and only if all three lanes survived exclusions. */
        fun compile(targets: List<CivRoadUpkeep>, overrides: Map<String, CivRoadRouteOverride>?,
            byFloor: MutableMap<CivPosition, CivRoadUpkeep>): Set<CivPosition> {
            val held = hashSetOf<CivPosition>()
            for (c in targets) {
                val proposal = c.routeOverride ?: continue
                val cut = find(c, proposal) ?: continue
                val row = cut.row(c)
                if (row == null) held += c.floor
                else byFloor.putIfAbsent(c.floor, c.copy(stairRow = row))
            }
            if (overrides.isNullOrEmpty()) return held
            val columns by lazy(LazyThreadSafetyMode.NONE) { targets.associateBy { it.floor } }
            for ((id, repair) in overrides) {
                if (repair.restored != null) continue
                for (run in repair.runs()) {
                    val span = span(repair, run) ?: continue
                    val cut = CivsRoadLevelCut(repair, span)
                    val floors = cut.floors()
                    // Losing one witness to a crossing, a reserved plot or an
                    // earlier street cannot release single-column work elsewhere.
                    held.addAll(floors)
                    val centre = columns[cut.floor(run.first, 0)] ?: continue
                    val c = if (centre.source.id.toString() == id) centre else {
                        // An older plot can finish later and claim the centre. The original owner
                        // must still have a current target with exactly its retained walk.
                        if (!repair.hump(run) || !sharedPath(centre, repair.route[run.first], cut)) continue
                        val owner = java.util.UUID.fromString(id)
                        val proof = targets.firstOrNull { it.planId == owner && it.routeOverride == null && eligible(it, repair) } ?: continue
                        centre.copy(planId = owner, source = proof.source, route = repair.route)
                    }
                    if (floors.withIndex().any { (index, p) -> p in byFloor || columns[p]?.let {
                            val at = span.first + index / 3
                            it.routeOverride == null && if (it.source == c.source) eligible(it, repair) &&
                                (if (cut.downhill(at) != 0) "_stairs[" in it.after else it.after == CivsRoadFork.PATH)
                            else repair.hump(run) && sharedPath(it, repair.route[at], cut)
                        } != true }) continue
                    val row = cut.row(c) ?: continue
                    val job = c.copy(stairRow = row)
                    for (p in floors) byFloor[p] = job
                }
            }
            held.removeAll(byFloor.keys)
            return held
        }
    }
}
