package ru.arc.civs

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.TileState
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.Waterlogged
import org.bukkit.block.data.type.Stairs
import org.bukkit.plugin.Plugin
import java.util.IdentityHashMap
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor

import ru.arc.civs.CivsTerrainPolicy.fullTerraformSupport
import ru.arc.civs.CivsTerrainPolicy.naturalTerraform
import ru.arc.civs.CivsTerrainPolicy.sameConstructionState

/** Current native road-maintenance geometry and authority, without inventory or journal ownership. */
internal class CivsRoadWorld(
    private val plugin: Plugin,
    private val cities: () -> Collection<Settlement>,
    private val canModify: (UUID, Block, Material?) -> Boolean,
    private val isClosed: () -> Boolean,
) {
    /** Exact pre-receipt probe. A healthy column never consumes another stone. */
    internal fun roadUpkeepPending(city: Settlement, work: CivWorldWork): Boolean {
        check(Bukkit.isPrimaryThread())
        val upkeep = work.upkeep ?: return false
        if (!upkeep.queueAllows(city) || city.id != upkeep.cityId || city.worldId != upkeep.worldId || city.owner != upkeep.owner ||
            city.building(upkeep.source.id) != upkeep.source) return false
        val cell = work.changes.firstOrNull() ?: return false
        val world = plugin.server.getWorld(city.worldId) ?: return false
        upkeep.stairRow?.let { row ->
            if (row.levelCut) return levelChanges(city, world, upkeep) == work.changes
            if (row.retiredGrade != null) return deckChanges(city, world, upkeep) == work.changes
            if (row.turnFlight) return turnChanges(city, world, upkeep) == work.changes
            return row.lanes(upkeep).all { lane ->
                val p = lane.floor
                world.isChunkLoaded(p.x shr 4, p.z shr 4) && p.y in world.minHeight until world.maxHeight &&
                    (work.changes.any { it.position == p } || world.getBlockAt(p.x, p.y, p.z).blockData.asString == lane.after)
            } && work.changes.all { (p, before) ->
                world.isChunkLoaded(p.x shr 4, p.z shr 4) && p.y in world.minHeight until world.maxHeight &&
                    world.getBlockAt(p.x, p.y, p.z).blockData.asString == before
            }
        }
        if (!world.isChunkLoaded(cell.position.x shr 4, cell.position.z shr 4) ||
            cell.position.y !in world.minHeight until world.maxHeight || !bankMeetsHill(world, upkeep)) return false
        if (work.changes.none { it.position == upkeep.floor } &&
            !CivsRoadMaintenance.sameSurface(upkeep, world.getBlockAt(upkeep.floor.x, upkeep.floor.y, upkeep.floor.z).blockData,
                Bukkit.createBlockData(upkeep.after))) return false
        return work.changes.all { change -> change.position.y in world.minHeight until world.maxHeight &&
            world.getBlockAt(change.position.x, change.position.y, change.position.z).blockData.asString == change.before }
    }

    /** Discovery is externally budgeted. This method never loads chunks or writes a block. */
    internal fun captureRoadUpkeep(city: Settlement, worker: CivWorker, upkeep: CivRoadUpkeep,
        registerSurface: ((UUID, CivPosition) -> Unit)? = null, rejectedStandings: Set<CivPosition> = emptySet()): CivWorldWork? =
        captureRoadUpkeep(city, worker, upkeep, registerSurface, rejectedStandings, null, null)

    internal fun captureRoadUpkeep(city: Settlement, worker: CivWorker, upkeep: CivRoadUpkeep,
        registerSurface: ((UUID, CivPosition) -> Unit)?, rejectedStandings: Set<CivPosition>,
        waitingSite: CivConstructionSite?, observedHealthy: (() -> Unit)?): CivWorldWork? {
        check(Bukkit.isPrimaryThread())
        if (!upkeep.queueAllows(city)) return null
        val world = plugin.server.getWorld(city.worldId) ?: return null
        val p = upkeep.floor
        if (!world.isChunkLoaded(p.x shr 4, p.z shr 4) ||
            p.y !in world.minHeight + 1 until world.maxHeight - CivsRoadMaintenance.MAX_CLEARANCE) return null
        if (upkeep.verge != null) {
            val (target, changes) = CivsRoadVerge.cut(upkeep) { at ->
                if (at.y !in world.minHeight until world.maxHeight) "" else world.getBlockAt(at.x, at.y, at.z).blockData.asString
            } ?: return null
            return offer(city, world, worker, target, changes, rejectedStandings, waitingSite, false, emptyMap())
        }
        val row = upkeep.stairRow
        if (row != null) {
            if (row.retiredGrade != null) {
                if (waitingSite != null) return null
                val changes = deckChanges(city, world, upkeep) ?: return null
                if (changes.isEmpty()) return null
                return offer(city, world, worker, upkeep, changes, rejectedStandings, null, false, emptyMap())
            }
            if (row.turnFlight || row.levelCut) {
                if (waitingSite != null && (!row.levelCut || upkeep.routeOverride != null || upkeep.waitingBatch == null ||
                        !(row.compiledCut ?: CivsRoadLevelCut.checked(city, upkeep)).outside(waitingSite))) return null
                val changes = (if (row.levelCut) levelChanges(city, world, upkeep)
                    else turnChanges(city, world, upkeep)) ?: return null
                if (changes.isEmpty() || waitingSite != null &&
                    !(row.compiledCut ?: CivsRoadLevelCut.checked(city, upkeep)).split(changes)) {
                    observedHealthy?.invoke()
                    return null
                }
                return offer(city, world, worker, upkeep, changes, rejectedStandings, waitingSite, false, emptyMap())
            }
            upkeep.raisedWalk()?.let { lift ->
                val complete = lift.raisedChanges(city.style)
                if (complete.any { (at, before) -> !world.isChunkLoaded(at.x shr 4, at.z shr 4) ||
                    at.y !in world.minHeight until world.maxHeight || world.getBlockAt(at.x, at.y, at.z).blockData.asString != before })
                    return null
                return offer(city, world, worker, upkeep, complete, rejectedStandings, waitingSite, false, emptyMap())
            }
            upkeep.loweredWalk()?.let { cut ->
                val complete = cut.loweredChanges(city.style) { at ->
                    if (at.y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(at.x shr 4, at.z shr 4) ||
                        waitingSite?.outside(at) == false) null
                    else world.getBlockAt(at.x, at.y, at.z).blockData.asString
                } ?: return null
                return offer(city, world, worker, upkeep, complete, rejectedStandings, waitingSite, false, emptyMap())
            }
            val changes = arrayListOf<CivPlanBlock>()
            for (lane in row.lanes(upkeep)) {
                if (waitingSite?.outside(lane.floor) == false) return null
                if (row.curb != null) {
                    val at = lane.floor
                    if (!world.isChunkLoaded(at.x shr 4, at.z shr 4)) return null
                    when (val before = world.getBlockAt(at.x, at.y, at.z).blockData.asString) {
                        CivsRoadCurb.STONE -> changes += CivPlanBlock(at, before, lane.after)
                        lane.after -> Unit
                        else -> return null
                    }
                } else changes += captureColumn(city, world, lane, registerSurface, straight = true) ?: return null
            }
            if (changes.isEmpty()) { observedHealthy?.invoke(); return null }
            return offer(city, world, worker, upkeep, changes, rejectedStandings, waitingSite,
                changes.any { it.position.y < p.y }, emptyMap())
        }
        val changes = captureColumn(city, world, upkeep, registerSurface, straight = false) ?: return null
        if (changes.isEmpty()) { observedHealthy?.invoke(); return null }
        val hall = upkeep.hall?.let { CivsTownHallApproach.from(city, upkeep.source, it) }
        val yard = if (hall != null) hall.surfaces.filterKeys(hall::yard)
            else if (upkeep.source.bounds.contains(p.x, p.y, p.z)) CivsWorksiteLayouts.forecourt(upkeep.source)
            else emptyMap()
        return offer(city, world, worker, upkeep, changes, rejectedStandings, waitingSite,
            changes.any { it.position.y < p.y }, if (yard[p] == upkeep.after) yard else emptyMap())
    }

    /** A plain path has no state properties. Scan its headroom once, materialising a
     * clearance list only for an obstacle. Air is never copied into a repair receipt. */
    private fun pathObstacles(world: World, p: CivPosition): List<String>? {
        for (dy in 1..CivsRoadMaintenance.MAX_CLEARANCE) {
            val first = world.getBlockAt(p.x, p.y + dy, p.z)
            if (first.type.isAir) continue
            return List(CivsRoadMaintenance.MAX_CLEARANCE) { index ->
                when {
                    index + 1 < dy -> "minecraft:air"
                    index + 1 == dy -> first.blockData.asString
                    else -> world.getBlockAt(p.x, p.y + index + 1, p.z).blockData.asString
                }
            }
        }
        return null
    }

    /** Null vetoes the entire job. An empty list is a healthy lane, checked again before payment. */
    private fun captureColumn(city: Settlement, world: World, upkeep: CivRoadUpkeep,
        registerSurface: ((UUID, CivPosition) -> Unit)?, straight: Boolean): List<CivPlanBlock>? {
        val p = upkeep.floor
        if (straight && (!world.isChunkLoaded(p.x shr 4, p.z shr 4) ||
            p.y !in world.minHeight + 1 until world.maxHeight - CivsRoadMaintenance.MAX_CLEARANCE)) return null
        val block = world.getBlockAt(p.x, p.y, p.z)
        val shared = CivsGateSharedApproaches.repair(city, upkeep)
        // Only banks and stairs can need entrance bedding. Keep gates, forks, yards,
        // custom earthwork and flights on the full foundation and permission checks.
        val obstacles = if (!straight && upkeep.after == CivsStreetStairs.PATH && shared == null &&
            upkeep.hall == null && upkeep.forkPartner == null && upkeep.wallCleanup == null &&
            !upkeep.source.bounds.contains(p.x, p.y, p.z) && block.type == Material.DIRT_PATH)
            pathObstacles(world, p) ?: return emptyList()
        else null
        val after = Bukkit.createBlockData(upkeep.after)
        val path = upkeep.route?.let { CivsEntrancePath.from(upkeep.source, it) }
            ?.takeIf { upkeep.routeOverride == null && upkeep.junction == null && it.surface(p, city.style) == upkeep.after }
        val hall = upkeep.hall?.let { CivsTownHallApproach.from(city, upkeep.source, it) }
        if (upkeep.hall != null && hall?.surfaces?.get(p) != upkeep.after) return null
        val bank = path?.bank(p) == true || hall?.bank(p) == true || upkeep.terraceBank() || upkeep.wallCleanup != null
        val forecourt = hall?.yard(p) ?: (upkeep.source.bounds.contains(p.x, p.y, p.z) &&
            CivsWorksiteLayouts.forecourt(upkeep.source)[p] == upkeep.after)
        val lowered = hall?.loweredFrom(p)
        val pavement by lazy(LazyThreadSafetyMode.NONE) { CivsRoadMaintenance.ownedPavement(city, upkeep) }
        val matches = if (straight) block.blockData.asString == after.asString
            else CivsRoadMaintenance.sameSurface(upkeep, block.blockData, after)
        val change = if (matches) null else {
            val before = block.blockData.asString
            if (before == CivsRoadCurb.STONE && CivsRoadCurb.crossing(upkeep)) return null
            if (upkeep.requirePreparedCap && before != "minecraft:coarse_dirt") return null
            if (upkeep.wallCleanup?.let { before != it.authored.after } == true) return null
            if (upkeep.forkPartner != null) {
                if (!CivsRoadFork.landing(upkeep).replaceable(p, before)) return null
            } else if (hall != null) {
                if (!hall.fundedBefore(p, before)) return null
            } else if (bank && upkeep.wallCleanup == null && !CivsRoadMaintenance.bankBefore(before) || forecourt && !CivsRoadMaintenance.forecourtSoil(before) ||
                !bank && !forecourt && !roadUpkeepReplaceable(block) && before !in pavement[p].orEmpty()) return null
            CivPlanBlock(p, block.blockData.asString, after.asString)
        }
        val foundation = mutableListOf<CivPlanBlock>()
        val below = world.getBlockAt(p.x, p.y - 1, p.z)
        if (shared != null || upkeep.forkPartner != null) {
            // Reusing an already walkable corridor never licenses new foundations or an open cut.
            if (!roadUpkeepSupport(below)) return null
        } else if (hall?.retiredShoulder(p) == true || lowered != null) {
            if (lowered == null && change == null || !roadUpkeepSupport(below) || block.type.isAir) return null
        } else if (hall != null && !forecourt) {
            for (depth in 1..CivsAutonomousTerraform.MAXIMUM_CHANGE) {
                val y = p.y - depth
                if (y < world.minHeight) return null
                val support = world.getBlockAt(p.x, y, p.z)
                val data = support.blockData.asString
                val at = p.copy(y = y)
                val bedding = hall.paidFinish(at, data)
                if (!CivsTownHallApproach.air(data) && !CivsTownHallApproach.cover(data) && !bedding) {
                    if (!(if (foundation.isEmpty()) roadUpkeepSupport(support) else roadUpkeepGround(support))) return null
                    break
                }
                if (depth == CivsAutonomousTerraform.MAXIMUM_CHANGE || city.inventory?.mode != CivStorageMode.PHYSICAL) return null
                foundation += CivPlanBlock(at, data, "minecraft:dirt")
            }
            foundation.reverse()
        } else if (path?.bedding(p, below.blockData.asString, city.style) == true) {
            if (city.inventory?.mode != CivStorageMode.PHYSICAL) return null
            foundation += CivPlanBlock(p.copy(y = p.y - 1), below.blockData.asString, "minecraft:dirt")
        } else if (!forecourt && change != null && block.type.isAir && city.inventory?.mode == CivStorageMode.PHYSICAL &&
            upkeep.route != null && (upkeep.routeOverride == null || upkeep.routeOverride.runs().any(upkeep.routeOverride::terrace))) {
            for (depth in 1..CivsAutonomousTerraform.MAXIMUM_CHANGE) {
                val y = p.y - depth
                if (y < world.minHeight) return null
                val support = world.getBlockAt(p.x, y, p.z)
                val paid = support.blockData.asString in pavement[p.copy(y = y)].orEmpty()
                if (!support.type.isAir && !paid) {
                    val supported = if (foundation.isEmpty()) roadUpkeepSupport(support) else roadUpkeepGround(support)
                    if (!supported) return null
                    break
                }
                if (depth == CivsAutonomousTerraform.MAXIMUM_CHANGE || upkeep.terraceBank() && depth >= CivsRoadTerraces.MAX_BANK_FILL ||
                    upkeep.routeOverride != null && depth > CivsRoadTerraces.MAX_DEPTH) return null
                foundation += CivPlanBlock(p.copy(y = y), support.blockData.asString,
                    if (bank) "minecraft:dirt" else "minecraft:cobblestone")
            }
            foundation.reverse()
        }
        val clearance = obstacles ?: (1..if (forecourt || bank && hall == null) 2 else CivsRoadMaintenance.MAX_CLEARANCE).map { dy ->
            world.getBlockAt(p.x, p.y + dy, p.z).blockData.asString
        }
        val cover = if (upkeep.forkPartner != null) {
            if (clearance.any { !CivsTownHallApproach.air(it) }) return null
            emptyList()
        } else if (shared != null) {
            val changes = mutableListOf<CivPlanBlock>()
            for ((index, data) in clearance.withIndex()) {
                if (CivsTownHallApproach.air(data)) continue
                if (bank && data == "minecraft:snow[layers=1]") continue
                if (bank || index >= 2 || data !in setOf("minecraft:snow[layers=1]", "minecraft:short_grass", "minecraft:fern")) return null
                changes += CivPlanBlock(p.copy(y = p.y + index + 1), data, "minecraft:air")
            }
            changes
        } else if (hall?.retiredShoulder(p) == true) {
            if (clearance.any { !CivsTownHallApproach.air(it) }) return null
            emptyList()
        } else if (hall != null) {
            val changes = mutableListOf<CivPlanBlock>()
            for ((index, data) in clearance.withIndex()) {
                if (CivsTownHallApproach.air(data) || bank && data.startsWith("minecraft:snow[layers=")) continue
                val at = p.copy(y = p.y + index + 1)
                if (!CivsTownHallApproach.cover(data) && (forecourt || !hall.mayClear(p, at, data))) return null
                changes += CivPlanBlock(at, data, "minecraft:air")
            }
            changes
        } else if (bank || forecourt) {
            if (clearance.any { !CivsTownHallApproach.air(it) }) return null
            emptyList()
        } else CivsRoadMaintenance.covers(p, clearance) ?: CivsRoadMaintenance.covers(p, clearance, pavement) ?: return null
        val changes = foundation + listOfNotNull(change) + cover
        if (changes.isEmpty()) {
            val stairs = block.blockData as? Stairs
            if (registerSurface != null && stairs != null && stairs.material != Material.COBBLESTONE_STAIRS &&
                stairs.half == Bisected.Half.BOTTOM && !stairs.isWaterlogged && !isClosed() && city.autonomy != null &&
                world.worldBorder.isInside(block.location)) {
                try { upkeep.validated(city) } catch (_: IllegalArgumentException) { return null }
                if (canModify(city.owner, block, after.material)) registerSurface(city.id, p)
            }
            return emptyList()
        }
        if (!bankMeetsHill(world, upkeep)) return null
        return changes
    }

    private fun offer(city: Settlement, world: World, worker: CivWorker, upkeep: CivRoadUpkeep,
        changes: List<CivPlanBlock>, rejectedStandings: Set<CivPosition>, waitingSite: CivConstructionSite?,
        foundation: Boolean, yard: Map<CivPosition, String>): CivWorldWork? {
        val assignment = worker.assignment ?: return null
        val retired = upkeep.stairRow?.retiredGrade
        val p = if (upkeep.stairRow?.levelCut == true) {
            val cut = upkeep.stairRow.compiledCut ?: CivsRoadLevelCut.checked(city, upkeep)
            cut.workRow(changes.minBy { it.position.y }.position)
        } else if (retired == null) upkeep.floor else {
            // The only unfinished row can be at the opposite end of the cut.
            val walk = CivsRoadDeck.checked(city, upkeep).proof.walk
            val changed = changes.first().position
            if (walk[0].x == walk[1].x) changed.copy(x = upkeep.floor.x) else changed.copy(z = upkeep.floor.z)
        }
        // An active building and its planned upgrade can share an ID but have different bounds.
        val protectedBounds by lazy(LazyThreadSafetyMode.NONE) { IdentityHashMap<CivBuilding, CivBox>() }
        val standingHeights = listOf(1, 0, 2, 3) + if (foundation) listOf(-1, -2, -3) else emptyList()
        val offsets = when {
            upkeep.stairRow == null -> SIDES
            upkeep.loweredWalk() != null || upkeep.stairRow.retiredGrade != null || upkeep.stairRow.levelCut -> CUT_STANDS
            else -> ROW_STANDS
        }
        for (dy in standingHeights) for ((dx, dz) in offsets) {
            val standing = CivPosition(p.x + dx, p.y + dy, p.z + dz)
            if (standing.x == upkeep.floor.x && standing.z == upkeep.floor.z) continue
            if (upkeep.stairRow != null && changes.any { it.position.x == standing.x && it.position.z == standing.z }) continue
            if (upkeep.stairRow?.wings?.any { it.floor.x == standing.x && it.floor.z == standing.z } == true) continue
            if (standing in rejectedStandings || waitingSite?.outside(standing) == false) continue
            if (!city.contains(standing.x, standing.z) || !citizenControlClear(city, standing) ||
                !citizenStandable(world, standing) || !citizenPacketBodyClear(world,
                    CitizenPoint(standing.x + .5, standing.y.toDouble(), standing.z + .5), false)) continue
            if (civsProtectedBuildings(city).any { building ->
                    if (building.type == BuildingType.ROAD) return@any false
                    if (building == upkeep.source && standing.copy(y = standing.y - 1) in yard) return@any false
                    val bounds = protectedBounds.getOrPut(building) { CivsAutonomousGeometry.futureBounds(city, building) }
                    CivsAutonomousGeometry.horizontalContains(bounds, standing) ||
                        CivsWorksiteLayouts.isField(building, standing.x, standing.z)
                }) continue
            val eye = Location(world, standing.x + .5, standing.y + 1.62, standing.z + .5)
            val focus = changes.asReversed().firstOrNull { citizenCanReachBlock(world, eye, it.position) }?.position ?: continue
            val work = CivWorldWork(worker.id, worker.completedCycles, assignment, standing, changes,
                status = "repairing-road", focus = focus, upkeep = upkeep.detached())
            try { validateRoadUpkeep(city, work); return work }
            catch (_: CivsRejection) { return null }
        }
        return null
    }

    private companion object {
        val SIDES = listOf(1 to 0, 0 to 1, -1 to 0, 0 to -1)
        val ROW_STANDS = SIDES + listOf(-1 to 1, 1 to 1, -1 to -1, 1 to -1)
        // The entire first row and the lip behind it belong to the same payment.
        val CUT_STANDS = SIDES.map { (x, z) -> x * 2 to z * 2 }
    }

    /** Sealed receipts recheck native authority on both first application and recovery. No arrival fiction. */
    internal fun validateRoadUpkeep(city: Settlement, work: CivWorldWork) {
        check(Bukkit.isPrimaryThread())
        requireCivs(!isClosed(), "not-ready")
        val upkeep = work.upkeep ?: throw CivsRejection("stale-worksite")
        try { upkeep.validated(city) } catch (_: IllegalArgumentException) { throw CivsRejection("stale-worksite") }
        requireCivs(city.autonomy != null && city.pendingDeletion == null, "not-authorized")
        try { CivsRoadMaintenance.validateChanges(city, upkeep, work.changes) }
        catch (_: IllegalArgumentException) { throw CivsRejection("stale-worksite") }
        val row = upkeep.stairRow
        if (row == null) return validateColumn(city, upkeep, work, null)
        if (row.retiredGrade != null) return validateDeck(city, upkeep, work)
        if (row.turnFlight) return validateTurnFlight(city, upkeep, work)
        val projected = work.changes.associateBy { it.position }
        if (row.levelCut || upkeep.raisedWalk() != null || upkeep.loweredWalk() != null) {
            // The full cut already checks every original cap, clearance, claim and
            // both walking directions. Fresh work must also prove the exact images.
            val world = plugin.server.getWorld(city.worldId) ?: throw CivsRejection("world-unloaded")
            if (row.levelCut) validateLevelCut(city, world, upkeep, work.changes, projected)
            for ((p, before, after) in work.changes) {
                requireCivs(p.y in world.minHeight until world.maxHeight, "outside-world")
                requireCivs(world.isChunkLoaded(p.x shr 4, p.z shr 4), "chunks-unloaded")
                val cell = world.getBlockAt(p.x, p.y, p.z)
                val now = cell.blockData.asString
                requireCivs(now == before || now == after, "world-changed")
                if (now != after && after != "minecraft:air" && after != "minecraft:cobblestone") {
                    for ((dx, dz) in SIDES) {
                        val x = p.x + dx
                        val z = p.z + dz
                        requireCivs(world.isChunkLoaded(x shr 4, z shr 4), "chunks-unloaded")
                        requireCivs(civsRoadSideSafe(world.getBlockAt(x, p.y, z)), "protected-terrain")
                    }
                }
                requireCivs(canModify(city.owner, cell, Bukkit.createBlockData(after).material), "lands-denied")
            }
        }
        for (lane in row.lanes(upkeep))
            validateColumn(city, lane, work.copy(upkeep = lane, changes = lane.columnChanges(work.changes)), projected,
                checkCut = lane.floor == upkeep.floor || lane.source.id != upkeep.source.id, requireBearing = row.curb != null)
    }

    private fun levelChanges(city: Settlement, world: World, upkeep: CivRoadUpkeep) =
        (upkeep.stairRow?.compiledCut ?: CivsRoadLevelCut.checked(city, upkeep)).changes(city, upkeep) { p ->
            if (p.y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(p.x shr 4, p.z shr 4)) null
            else world.getBlockAt(p.x, p.y, p.z).blockData.asString
        }

    private fun validateLevelCut(city: Settlement, world: World, upkeep: CivRoadUpkeep, changes: List<CivPlanBlock>,
        projected: Map<CivPosition, CivPlanBlock>) {
        val cut = CivsRoadLevelCut.checked(city, upkeep)
        val lanes = (-1..1).map(cut::walk)
        // Even a completely finished wing must be available. A transient chunk
        // miss must not quarantine an otherwise recoverable paid receipt.
        for (lane in lanes) for (p in lane)
            requireCivs(citizenChunkReady(world, p.x shr 4, p.z shr 4), "chunks-unloaded")
        fun read(p: CivPosition): Block {
            requireCivs(p.y in world.minHeight until world.maxHeight, "outside-world")
            requireCivs(world.isChunkLoaded(p.x shr 4, p.z shr 4), "chunks-unloaded")
            return world.getBlockAt(p.x, p.y, p.z)
        }
        val expected = cut.changes(city, upkeep) { p -> projected[p]?.before ?: read(p).blockData.asString }
        requireCivs(expected == changes, "world-changed")
        for (floor in cut.floors()) {
            val base = read(floor.copy(y = floor.y - 1))
            requireCivs(roadUpkeepGround(base) && fullTerraformSupport(base), "protected-terrain")
        }
        val collision = projectedCollision(projected.mapValues { Bukkit.createBlockData(it.value.after) }, ::read)
        for (lane in lanes) requireCivs(roadHalfStepWalk(world, lane, collision) != null &&
            roadHalfStepWalk(world, lane.asReversed(), collision) != null, "autonomy-no-path")
    }

    private fun deckChanges(city: Settlement, world: World, upkeep: CivRoadUpkeep) =
        CivsRoadDeck.checked(city, upkeep).changes { p ->
            if (p.y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(p.x shr 4, p.z shr 4)) null
            else world.getBlockAt(p.x, p.y, p.z).blockData.asString
        }

    private fun validateDeck(city: Settlement, upkeep: CivRoadUpkeep, work: CivWorldWork) {
        val deck = CivsRoadDeck.checked(city, upkeep)
        val world = plugin.server.getWorld(city.worldId) ?: throw CivsRejection("world-unloaded")
        val neighbours = cities().filter { it.worldId == city.worldId && it.id != city.id } + city
        val proposed = work.changes.associateBy { it.position }
        val finish = Bukkit.createBlockData(CivsRoadFork.PATH)
        fun read(p: CivPosition): Block {
            requireCivs(p.y in world.minHeight until world.maxHeight, "outside-world")
            requireCivs(world.isChunkLoaded(p.x shr 4, p.z shr 4), "chunks-unloaded")
            return world.getBlockAt(p.x, p.y, p.z)
        }
        requireCivs(deck.changes { proposed[it]?.before ?: read(it).blockData.asString } == work.changes, "world-changed")
        for (p in deck.floors) {
            requireRoadColumn(city, p, world, neighbours)
            val block = read(p)
            val change = proposed[p]
            val support = read(p.copy(y = p.y - 1))
            if (change == null) {
                requireCivs(block.type == Material.COARSE_DIRT || block.type == Material.DIRT_PATH, "world-changed")
            } else {
                val actual = block.blockData.asString
                requireCivs(actual == change.before || actual == change.after, "world-changed")
                requireCivs(canModify(city.owner, block, finish.material), "lands-denied")
                for ((dx, dz) in SIDES)
                    requireCivs(civsRoadSideSafe(read(p.copy(x = p.x + dx, z = p.z + dz))), "protected-terrain")
            }
            // Even a signed rectangle cannot fill a new hole. Only a paid path
            // under the opening is proof of the old one-block cut.
            if (change?.before == "minecraft:air")
                requireCivs(support.type == Material.DIRT_PATH || block.type == Material.DIRT_PATH &&
                    support.type == Material.DIRT, "protected-terrain")
            else requireCivs(roadUpkeepSupport(support), "protected-terrain")
            for (dy in 1..CivsRoadMaintenance.MAX_CLEARANCE)
                requireCivs(read(p.copy(y = p.y + dy)).type.isAir, "protected-terrain")
        }
        val collision = projectedCollision(proposed.mapValues { finish }, ::read)
        for (lane in deck.lanes) requireCivs(roadHalfStepWalk(world, lane, collision) != null &&
            roadHalfStepWalk(world, lane.asReversed(), collision) != null, "autonomy-no-path")
    }

    private fun turnChanges(city: Settlement, world: World, upkeep: CivRoadUpkeep) =
        CivsRoadTurnFlight.checked(upkeep, city.style).changes { p ->
            if (p.y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(p.x shr 4, p.z shr 4)) null
            else world.getBlockAt(p.x, p.y, p.z).blockData.asString
        }

    /** A paid corner has two overlapping cross-sections. Validate the six final
     * treads together, even on replay when a subset has already been placed. */
    private fun validateTurnFlight(city: Settlement, upkeep: CivRoadUpkeep, work: CivWorldWork) {
        val turn = CivsRoadTurnFlight.checked(upkeep, city.style)
        val world = plugin.server.getWorld(city.worldId) ?: throw CivsRejection("world-unloaded")
        val neighbours = cities().filter { it.worldId == city.worldId && it.id != city.id } + city
        val projected = hashMapOf<CivPosition, BlockData>()
        val stair = Bukkit.createBlockData(turn.stair)
        fun read(p: CivPosition): Block {
            requireCivs(p.y in world.minHeight until world.maxHeight, "outside-world")
            requireCivs(world.isChunkLoaded(p.x shr 4, p.z shr 4), "chunks-unloaded")
            return world.getBlockAt(p.x, p.y, p.z)
        }
        for (p in turn.floors) {
            requireRoadColumn(city, p, world, neighbours)
            val block = read(p)
            val change = work.changes.firstOrNull { it.position == p }
            val actual = block.blockData.asString
            requireCivs(actual == turn.stair || actual == change?.before, "world-changed")
            if (change != null) {
                requireCivs(canModify(city.owner, block, stair.material), "lands-denied")
                for ((dx, dz) in SIDES)
                    requireCivs(civsRoadSideSafe(read(p.copy(x = p.x + dx, z = p.z + dz))), "protected-terrain")
            }
            val support = read(p.copy(y = p.y - 1))
            // The one lower signed cap stays under the inside stair. A covered
            // path can become ordinary dirt during a native save or restart.
            if (p == turn.raised) {
                requireCivs(support.type == Material.COARSE_DIRT || support.type == Material.DIRT_PATH ||
                    actual == turn.stair && support.type == Material.DIRT, "protected-terrain")
            } else requireCivs(roadUpkeepSupport(support), "protected-terrain")
            for (dy in 1..CivsRoadMaintenance.MAX_CLEARANCE)
                requireCivs(read(p.copy(y = p.y + dy)).type.isAir, "protected-terrain")
            projected[p] = stair
        }
        val collision = projectedCollision(projected, ::read)
        for (section in turn.lanes + listOf(turn.corner))
            requireCivs(roadHalfStepWalk(world, section, collision) != null &&
                roadHalfStepWalk(world, section.asReversed(), collision) != null, "autonomy-no-path")
    }

    private fun validateColumn(city: Settlement, upkeep: CivRoadUpkeep, work: CivWorldWork,
        projectedRow: Map<CivPosition, CivPlanBlock>?, checkCut: Boolean = true, requireBearing: Boolean = false) {
        val cell = work.changes.firstOrNull { it.position == upkeep.floor }
        val foundation = work.changes.filter { it.position.y < upkeep.floor.y }.associateBy { it.position }
        val world = plugin.server.getWorld(city.worldId) ?: throw CivsRejection("world-unloaded")
        fun read(p: CivPosition): Block {
            requireCivs(p.y in world.minHeight until world.maxHeight, "outside-world")
            requireCivs(world.isChunkLoaded(p.x shr 4, p.z shr 4), "chunks-unloaded")
            return world.getBlockAt(p.x, p.y, p.z)
        }
        val p = upkeep.floor
        val shared = CivsGateSharedApproaches.repair(city, upkeep)
        val hall = upkeep.hall?.let { CivsTownHallApproach.from(city, upkeep.source, it) }
        val forecourt = if (hall != null) hall.yard(p) else
            upkeep.source.bounds.contains(p.x, p.y, p.z) && CivsWorksiteLayouts.forecourt(upkeep.source)[p] == upkeep.after
        val bank = if (hall != null) hall.bank(p) else upkeep.wallCleanup != null || upkeep.terraceBank() || upkeep.after == CivsEntrancePath.GRASS &&
            upkeep.route?.let { CivsEntrancePath.from(upkeep.source, it)?.bank(p) } == true
        val supportPosition = p.copy(y = (foundation.keys.minOfOrNull { it.y } ?: p.y) - 1)
        requireCivs(world.worldBorder.isInside(Location(world, p.x + .5, p.y.toDouble(), p.z + .5)), "outside-border")
        val all = cities().filter { it.id != city.id } + city
        for (other in all) {
            if (other.worldId != city.worldId) continue
            requireCivs(other.id == city.id || !other.contains(p.x, p.z), "city-overlap")
            val positions = work.changes.map { it.position } + p + if (foundation.isNotEmpty()) listOf(supportPosition) else emptyList()
            requireCivs(positions.none { other.inventory?.containers?.contains(it) == true }, "registered-container")
            requireCivs(other.pendingControls.orEmpty().none { it.position in positions || it.approach.orEmpty().any { c -> c.position in positions } },
                "building-overlap")
            for (building in civsProtectedBuildings(other)) {
                requireCivs(building.control !in positions, "building-overlap")
                val ownRoad = other.id == city.id && building == upkeep.source && building.type == BuildingType.ROAD &&
                    building.transit.orEmpty().contains(p.copy(y = p.y + 1))
                val ownYard = forecourt && other.id == city.id && building == upkeep.source &&
                    building.control?.let { it.x == p.x && it.z == p.z } != true
                requireCivs((ownRoad || ownYard || !CivsAutonomousGeometry.horizontalContains(CivsAutonomousGeometry.futureBounds(other, building), p)) &&
                    !CivsWorksiteLayouts.isField(building, p.x, p.z), "building-overlap")
            }
        }
        val block = read(p)
        val after = Bukkit.createBlockData(upkeep.after)
        val already = if (projectedRow != null) block.blockData.asString == after.asString
            else CivsRoadMaintenance.sameSurface(upkeep, block.blockData, after)
        requireCivs(cell?.let { block.blockData.asString == it.before } == true || already, "world-changed")
        requireCivs(block.state !is TileState && !block.isLiquid &&
            (block.blockData as? Waterlogged)?.isWaterlogged != true, "protected-terrain")
        requireCivs(already || when {
            upkeep.forkPartner != null -> CivsRoadFork.landing(upkeep).replaceable(p, block.blockData.asString)
            hall != null -> hall.fundedBefore(p, block.blockData.asString)
            upkeep.wallCleanup != null -> block.blockData.asString == upkeep.wallCleanup.authored.after
            bank -> CivsRoadMaintenance.bankBefore(block.blockData.asString)
            forecourt -> CivsRoadMaintenance.forecourtSoil(block.blockData.asString)
            else -> roadUpkeepReplaceable(block) || block.blockData.asString in CivsRoadMaintenance.ownedPavement(city, upkeep)[p].orEmpty()
        }, "protected-terrain")
        // A new half step removes side support. Do not make adjacent torches, ladders or decor pop as loot.
        if (!already && (after is Stairs || after.material == Material.DIRT_PATH)) for ((dx, dz) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
            val beside = read(p.copy(x = p.x + dx, z = p.z + dz))
            requireCivs(civsRoadSideSafe(beside) || hall != null && CivsTownHallApproach.cover(beside.blockData.asString), "protected-terrain")
        }
        val support = read(supportPosition)
        upkeep.verge?.let { seed ->
            val edge = read(seed)
            requireCivs((edge.type == Material.COARSE_DIRT ||
                edge.type != Material.COBBLESTONE && CivsRoadMaintenance.surface(edge.blockData.asString)) &&
                read(seed.copy(y = seed.y + 1)).type.isAir && read(seed.copy(y = seed.y + 2)).type.isAir, "world-changed")
            // The first paid tread opens the override. Wait for the actual three-lane shelf before cutting its banks.
            val repair = requireNotNull(city.roadRouteOverrides?.get(upkeep.source.id.toString()))
            val walk = requireNotNull(CivsRoadVerge.proof(repair, upkeep)).walk
            val mid = walk[walk.size / 2]
            val dx = walk[1].x - walk[0].x
            val dz = walk[1].z - walk[0].z
            for (side in -1..1) {
                val lane = CivPosition(mid.x + side * dz, mid.y - 1, mid.z - side * dx)
                requireCivs(read(lane).type == Material.DIRT_PATH && read(lane.copy(y = mid.y)).type.isAir, "world-changed")
            }
            requireCivs(CivsRoadMaintenance.clearanceGround(support.blockData.asString) &&
                (CivsRoadVerge.nominal(upkeep).floor == p || support.type == Material.STONE), "protected-terrain")
        }
        val supported = if (foundation.isNotEmpty()) roadUpkeepGround(support) else roadUpkeepSupport(support) ||
            !requireBearing && support.type.isAir && upkeep.preparedCentre &&
            (work.changes.singleOrNull()?.before == "minecraft:coarse_dirt" ||
                projectedRow != null && already && work.changes.isEmpty()) &&
            flankedPreparedCentre(world, upkeep, after, projectedRow)
        requireCivs(supported, "autonomy-no-path")
        if (foundation.isNotEmpty()) {
            requireCivs(canModify(city.owner, support, null), "lands-denied")
            for ((position, change) in foundation) {
                val native = read(position)
                requireCivs(native.blockData.asString == change.before || native.blockData.asString == change.after, "world-changed")
                requireCivs(native.state !is TileState && !native.isLiquid &&
                    (native.blockData as? Waterlogged)?.isWaterlogged != true, "protected-terrain")
                requireCivs(canModify(city.owner, native, Bukkit.createBlockData(change.after).material), "lands-denied")
            }
        }
        requireCivs(canModify(city.owner, block, after.material), "lands-denied")
        val cover = work.changes.filter { it.position.y > p.y }.associateBy { it.position }
        for (dy in 1..maxOf(2, cover.keys.maxOfOrNull { it.y - p.y } ?: 0)) {
            val head = read(p.copy(y = p.y + dy))
            val clear = cover[CivPosition(head.x, head.y, head.z)]
            if (clear == null) requireCivs(head.type.isAir || hall != null && bank && head.type == Material.SNOW ||
                shared != null && bank && head.blockData.asString == "minecraft:snow[layers=1]", "world-changed")
            else {
                requireCivs(head.blockData.asString == clear.before || head.blockData.asString == clear.after, "world-changed")
                requireCivs(head.state !is TileState && !head.isLiquid &&
                    (head.blockData as? Waterlogged)?.isWaterlogged != true, "protected-terrain")
                requireCivs(canModify(city.owner, head, Material.AIR), "lands-denied")
                // Removing a bank must not spill fluid or later detach an unjournalled supported block.
                if (upkeep.verge != null || CivsRoadMaintenance.clearanceGround(clear.before) || CivsRoadMaintenance.surface(clear.before)) {
                    val above = head.y + 1
                    if (p.copy(y = above) !in cover) {
                        val top = read(p.copy(y = above))
                        requireCivs(top.type.isAir, "protected-terrain")
                    }
                    for ((dx, dz) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                        val beside = read(p.copy(x = p.x + dx, y = head.y, z = p.z + dz))
                        requireCivs(civsRoadSideSafe(beside) || hall != null && CivsTownHallApproach.cover(beside.blockData.asString), "protected-terrain")
                    }
                }
            }
        }

        // Stairs have two levels, not a fictional full cube. Actual neighbours retain their native shapes.
        val localAfter = roadUpkeepBoxes(if (already) block.blockData else after).map { it.at(CivPosition(0, 0, 0)) }
        val supportAfter = if (foundation.isEmpty()) emptyList() else
            roadUpkeepBoxes(Bukkit.createBlockData(Material.COBBLESTONE)).map { it.at(CivPosition(0, 0, 0)) }
        val collisions = hashMapOf<CivPosition, CitizenCollisionSnapshot>()
        fun collision(x: Int, y: Int, z: Int): CitizenCollisionSnapshot = collisions.getOrPut(CivPosition(x, y, z)) {
            val at = CivPosition(x, y, z)
            val native = read(at)
            val projected = projectedRow?.get(at)
            val local = when {
                at == p || projected?.after == upkeep.after -> localAfter
                at in foundation -> supportAfter
                at in cover || projected?.after == "minecraft:air" -> emptyList()
                projected?.after == "minecraft:dirt" || projected?.after == "minecraft:cobblestone" ->
                    listOf(org.bukkit.util.BoundingBox(0.0, 0.0, 0.0, 1.0, 1.0, 1.0))
                projected != null -> roadUpkeepBoxes(Bukkit.createBlockData(projected.after)).map { it.at(CivPosition(0, 0, 0)) }
                else -> native.collisionShape.boundingBoxes.map { it.clone() }
            }
            CitizenCollisionSnapshot(if (at == p || at in cover || at in foundation || projected != null) false else native.isLiquid,
                at != p && projected == null && citizenRouteOpenable(native.blockData) != null, local,
                local.map { it.clone().shift(x.toDouble(), y.toDouble(), z.toDouble()) })
        }
        val top = localAfter.filter { .5 in it.minX..it.maxX && .5 in it.minZ..it.maxZ }.maxOf { it.maxY }
        val future = CitizenPoint(p.x + .5, p.y + top, p.z + .5)
        if (!(hall != null && bank && read(p.copy(y = p.y + 1)).type == Material.SNOW))
            requireCivs(citizenPacketBodyClear(world, future, false, collision = ::collision), "autonomy-no-path")
        requireCivs(citizenPacketCampfireClear(world, future), "autonomy-no-path")
        if (shared != null) {
            requireCivs(shared.route.all { step -> (((step.x - 2) shr 4)..((step.x + 2) shr 4)).all { x ->
                (((step.z - 2) shr 4)..((step.z + 2) shr 4)).all { z -> citizenChunkReady(world, x, z) }
            } }, "chunks-unloaded")
            val connector = CivsGateSharedApproaches.connector(shared)
            // Pave the terminal first. A healthy terminal may instead publish the route with the
            // first exact obsolete-floor receipt; no empty work or free resource credit is created.
            if (connector != p) requireCivs(read(connector).blockData.asString == "minecraft:dirt_path", "world-changed")
            requireCivs(roadHalfStepWalk(world, shared.route, ::collision) != null &&
                roadHalfStepWalk(world, shared.route.asReversed(), ::collision) != null, "autonomy-no-path")
        }
        if (upkeep.forkPartner != null) {
            val landing = CivsRoadFork.landing(upkeep)
            if (landing.singleRise && p != landing.floors.first() &&
                projectedRow?.get(landing.floors.first())?.after != upkeep.after)
                requireCivs(read(landing.floors.first()).blockData.asString == upkeep.after, "world-changed")
            val neighbours = if (landing.crossings.isEmpty()) emptyList() else all.filter { it.worldId == city.worldId }
            requireCivs(landing.floors.all { at ->
                val tread = read(at)
                if (landing.crossings.isNotEmpty()) {
                    requireRoadColumn(city, at, world, neighbours)
                    requireCivs(canModify(city.owner, tread, after.material), "lands-denied")
                    for ((dx, dz) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1))
                        requireCivs(civsRoadSideSafe(read(at.copy(x = at.x + dx, z = at.z + dz))), "protected-terrain")
                }
                val backing = read(at.copy(y = at.y - 1))
                val data = tread.blockData.asString
                val finished = data == upkeep.after
                // Neighbour updates can turn the path under an already installed tread into dirt.
                (finished || landing.replaceable(at, data)) &&
                    (if (landing.lowerTread(at)) backing.type == Material.DIRT_PATH || backing.type == Material.COARSE_DIRT ||
                            finished && backing.type == Material.DIRT
                        else CivsRoadMaintenance.clearanceGround(backing.blockData.asString)) && fullTerraformSupport(backing) &&
                    (1..if (landing.crossings.isEmpty()) 2 else CivsRoadMaintenance.MAX_CLEARANCE).all { dy ->
                        read(at.copy(y = at.y + dy)).type.isAir
                    }
            }, "protected-terrain")
            for (route in listOf(landing.main, landing.branch)) {
                requireCivs(roadHalfStepWalk(world, route, ::collision) != null &&
                    roadHalfStepWalk(world, route.asReversed(), ::collision) != null, "autonomy-no-path")
            }
            // Prove the finished three lanes before paying for the first tread. Only the current
            // receipt writes a block, and both existing streets must remain passable during work.
            if (landing.crossings.isNotEmpty()) {
                val projected = landing.floors.associateWith { at ->
                    CitizenCollisionSnapshot(false, false, localAfter,
                        localAfter.map { it.clone().shift(at.x.toDouble(), at.y.toDouble(), at.z.toDouble()) })
                }
                fun joined(x: Int, y: Int, z: Int) = projected[CivPosition(x, y, z)] ?: collision(x, y, z)
                for (row in landing.crossings)
                    requireCivs(roadHalfStepWalk(world, row, ::joined) != null &&
                        roadHalfStepWalk(world, row.asReversed(), ::joined) != null, "autonomy-no-path")
            }
        }
        if (hall != null) {
            for (check in hall.crossingChecks(p,work.changes)) {
                requireCivs((check.before+check.after).all { step -> (-1..1).all { dx -> (-1..1).all { dz ->
                    citizenChunkReady(world, (step.x + dx) shr 4, (step.z + dz) shr 4)
                } } }, "chunks-unloaded")
                fun open(route: List<CivPosition>, proposed: Boolean): Boolean {
                    if (route.size < 2) return false
                    val snapshot = if (proposed) ::collision else null
                    return roadHalfStepWalk(world,route,snapshot) != null &&
                        roadHalfStepWalk(world,route.asReversed(),snapshot) != null
                }
                val sides by lazy(LazyThreadSafetyMode.NONE) {
                    hall.adjacentWalks(check.before).filter { side ->
                        side.subList(1,side.lastIndex).all { feet ->
                            val floor = feet.copy(y = feet.y - 1)
                            val below = floor.copy(y = floor.y - 1)
                            val support = read(below)
                            read(floor).blockData.asString == hall.surfaces[floor] && roadUpkeepSupport(support) &&
                                !hall.paidFinish(below,support.blockData.asString) &&
                                (1..CivsRoadMaintenance.MAX_CLEARANCE).all { dy -> read(floor.copy(y=floor.y+dy)).type.isAir }
                        }
                    }
                }
                // A previous receipt may already have handed this edge to the adjacent finished lane.
                // Recheck that connection when changing either endpoint, even if the direct edge is closed.
                if (check.before.isEmpty() || open(check.before,false) || sides.any { open(it,false) })
                    requireCivs(open(check.before,true) || open(check.after,true) || sides.any { open(it,true) },"autonomy-no-path")
            }
        }
        upkeep.junction?.let { validateRoadJunction(city, upkeep, it, world, all) }
        val repair = upkeep.routeOverride ?: city.roadRouteOverrides?.get(upkeep.source.id.toString())
        if (checkCut) repair?.runs()?.forEach { run ->
            val section = repair.route.subList(run.first - 1, minOf(repair.route.size, run.last + 2))
            if (section.none { abs(it.x.toLong() - p.x) <= 1L && abs(it.z.toLong() - p.z) <= 1L }) return@forEach
            if (repair.bendStep(run) && upkeep.junction?.let { it.repair == repair && it.run == run.first } == true) {
                // Its complete shared profile was checked above; the old paid stair is journalled cover.
            } else if (repair.hump(run) || repair.terrace(run)) {
                validateRoadCut(city, upkeep, repair, run, world, all, projectedRow?.values ?: work.changes)
            } else {
                if (upkeep.routeOverride != null) {
                    for (index in run) requireCivs(read(repair.originalRoute[index].let { it.copy(y = it.y - 1) }).type.isAir, "world-changed")
                    for (feet in section) {
                        val surface = read(feet.copy(y = feet.y - 1))
                        val support = read(feet.copy(y = feet.y - 2))
                        requireCivs(surface.state !is TileState && !surface.isLiquid &&
                            (surface.blockData as? Waterlogged)?.isWaterlogged != true &&
                            (roadUpkeepGround(surface) || CivsRoadMaintenance.surface(surface.blockData.asString)), "protected-terrain")
                        requireCivs(roadUpkeepGround(support) && fullTerraformSupport(support) ||
                            CivsRoadMaintenance.surface(support.blockData.asString) && civsRetainedRouteStep(support.blockData), "autonomy-no-path")
                    }
                }
                requireCivs(roadHalfStepWalk(world, section, ::collision) != null, "autonomy-no-path")
            }
        }

        for (neighbour in upkeep.neighbours) {
            val floor = read(neighbour)
            if (!roadUpkeepGround(floor) && !civsRetainedRouteStep(floor.blockData) &&
                !CivsRoadMaintenance.landing(floor.blockData.asString)) continue
            // A neighbouring tread in this payment will no longer be a 15/16 path.
            // Project its top before checking its body against the completed row.
            val boxes = if (projectedRow?.containsKey(neighbour) == true)
                collision(neighbour.x, neighbour.y, neighbour.z).localBoxes else floor.collisionShape.boundingBoxes
            val top = boxes.filter { .5 in it.minX..it.maxX && .5 in it.minZ..it.maxZ }
                .maxOfOrNull { it.maxY } ?: continue
            val beside = CitizenPoint(neighbour.x + .5, neighbour.y + top, neighbour.z + .5)
            // Adjacent unfinished banks are future jobs, not mandatory traversal edges of this job.
            if (!citizenPacketBodyClear(world, beside, false)) continue
            requireCivs(citizenPacketBodyClear(world, beside, false, collision = ::collision) &&
                citizenPacketStepClear(world, beside, future, false, ::collision) &&
                citizenPacketStepClear(world, future, beside, false, ::collision), "autonomy-no-path")
        }
    }

    private fun requireRoadColumn(city: Settlement, floor: CivPosition, world: World, neighbours: List<Settlement>) {
        requireCivs(city.contains(floor.x, floor.z) && world.worldBorder.isInside(
            Location(world, floor.x + .5, floor.y.toDouble(), floor.z + .5)), "outside-border")
        for (other in neighbours) {
            requireCivs(other.id == city.id || !other.contains(floor.x, floor.z), "city-overlap")
            fun column(p: CivPosition) = p.x == floor.x && p.z == floor.z
            requireCivs(other.inventory?.containers.orEmpty().none(::column) &&
                other.pendingControls.orEmpty().none { column(it.position) || it.approach.orEmpty().any { c -> column(c.position) } },
                "building-overlap")
            requireCivs(civsProtectedBuildings(other).none {
                CivsAutonomousGeometry.horizontalContains(CivsAutonomousGeometry.futureBounds(other, it), floor) ||
                    CivsWorksiteLayouts.isField(it, floor.x, floor.z) || it.control?.let(::column) == true
            }, "building-overlap")
        }
    }

    private fun projectedCollision(projected: Map<CivPosition, BlockData>, read: (CivPosition) -> Block):
        (Int, Int, Int) -> CitizenCollisionSnapshot {
        fun collision(x: Int, y: Int, z: Int): CitizenCollisionSnapshot {
            val p = CivPosition(x, y, z)
            val data = projected[p]
            val block = if (data == null) read(p) else null
            val boxes = if (data?.material?.isAir == true) emptyList()
                else if (data != null) roadUpkeepBoxes(data).map { it.at(CivPosition(0, 0, 0)) }
                else requireNotNull(block).collisionShape.boundingBoxes.map { it.clone() }
            return CitizenCollisionSnapshot(block?.isLiquid == true, block?.let { citizenRouteOpenable(it.blockData) != null } == true,
                boxes, boxes.map { it.clone().shift(x.toDouble(), y.toDouble(), z.toDouble()) })
        }
        val cache = hashMapOf<CivPosition, CitizenCollisionSnapshot>()
        return { x, y, z -> cache.getOrPut(CivPosition(x, y, z)) { collision(x, y, z) } }
    }

    /** A shared cut projects the same merged network that subsequent paid column receipts will use. */
    private fun validateRoadJunction(city: Settlement, upkeep: CivRoadUpkeep, junction: CivRoadJunction,
        world: World, settlements: List<Settlement>) {
        val targets = junction.targets(city, after = true)
        val prior = junction.targets(city, after = false).associateBy { civsTerrainKey(it.floor.x, it.floor.z) }
        val pavement by lazy(LazyThreadSafetyMode.NONE) { CivsRoadMaintenance.ownedPavement(city, upkeep) }
        val neighbours = settlements.filter { it.worldId == city.worldId }
        val projected = hashMapOf<CivPosition, BlockData>()
        fun read(p: CivPosition): Block {
            requireCivs(p.y in world.minHeight until world.maxHeight, "outside-world")
            requireCivs(world.isChunkLoaded(p.x shr 4, p.z shr 4), "chunks-unloaded")
            return world.getBlockAt(p.x, p.y, p.z)
        }
        for (target in targets) {
            val floor = target.floor
            requireRoadColumn(city, floor, world, neighbours)
            val block = read(floor)
            val finish = Bukkit.createBlockData(target.after)
            val before = prior[civsTerrainKey(floor.x, floor.z)]?.takeIf { it.floor == floor }?.after
            requireCivs(roadUpkeepReplaceable(block) || sameConstructionState(block.blockData, finish) ||
                block.blockData.asString == before, "protected-terrain")
            requireCivs(block.state !is TileState && !block.isLiquid && (block.blockData as? Waterlogged)?.isWaterlogged != true,
                "protected-terrain")
            val support = read(floor.copy(y = floor.y - 1))
            requireCivs(roadUpkeepGround(support) && fullTerraformSupport(support) ||
                CivsRoadMaintenance.surface(support.blockData.asString) && civsRetainedRouteStep(support.blockData), "autonomy-no-path")
            val clearance = (1..CivsRoadMaintenance.MAX_CLEARANCE).map {
                read(floor.copy(y = floor.y + it)).blockData.asString
            }
            val cover = CivsRoadMaintenance.covers(floor, clearance)
                ?: CivsRoadMaintenance.covers(floor, clearance, pavement) ?: throw CivsRejection("protected-terrain")
            requireCivs(canModify(city.owner, block, finish.material), "lands-denied")
            if (finish is Stairs || finish.material == Material.DIRT_PATH) for ((dx, dz) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1))
                requireCivs(civsRoadSideSafe(read(floor.copy(x = floor.x + dx, z = floor.z + dz))), "protected-terrain")
            for (change in cover) {
                val head = read(change.position)
                requireCivs(head.state !is TileState && !head.isLiquid && (head.blockData as? Waterlogged)?.isWaterlogged != true,
                    "protected-terrain")
                requireCivs(canModify(city.owner, head, Material.AIR), "lands-denied")
                val above = change.position.copy(y = change.position.y + 1)
                requireCivs(cover.any { it.position == above } || read(above).type.isAir, "protected-terrain")
                for ((dx, dz) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1))
                    requireCivs(civsRoadSideSafe(read(change.position.copy(x = floor.x + dx, z = floor.z + dz))), "protected-terrain")
                projected[change.position] = Bukkit.createBlockData(Material.AIR)
            }
            projected[floor] = finish
        }
        val collision = projectedCollision(projected, ::read)
        for (owner in junction.owners) {
            val route = if (owner.source.id == junction.repairOwner) junction.repair.route else owner.route
            val keys = junction.columns()
            val indices = route.indices.filter { civsTerrainKey(route[it].x, route[it].z) in keys }
            if (indices.isEmpty()) continue // A shoulder can overlap without the centreline entering this cut.
            val section = route.subList(maxOf(0, indices.first() - 1), minOf(route.size, indices.last() + 2))
            requireCivs(section.size >= 2 && roadHalfStepWalk(world, section, collision) != null &&
                roadHalfStepWalk(world, section.asReversed(), collision) != null, "autonomy-no-path")
        }
    }

    /** Preflight only: bounded final cut geometry never supplies navigation arrival or work credit. */
    private fun validateRoadCut(city: Settlement, upkeep: CivRoadUpkeep, repair: CivRoadRouteOverride,
        run: IntRange, world: World, settlements: List<Settlement>, receipt: Collection<CivPlanBlock>) {
        val section = repair.route.subList(run.first - 1, run.last + 2)
        val restored = repair.restored?.single { it.matches(repair.originalRoute, repair.route, run) }
        val columns = CivsAutonomousTerraform.roadProfile(section).keys
        // A section's endpoint shoulder may belong to the next rise in this same accepted
        // terrace. Keep the bounded columns, but never project a second, clipped grade there.
        val accepted = CivsAutonomousTerraform.roadProfile(repair.route)
        val profile = accepted.filterKeys { it in columns }
        val levels = accepted.mapValues { it.value.y }
        val turns = CivsSettlementLayout.turnFloors(repair.route)
        val pavement by lazy(LazyThreadSafetyMode.NONE) { CivsRoadMaintenance.ownedPavement(city, upkeep) }
        val neighbours = settlements.filter { it.worldId == city.worldId }
        val projected = hashMapOf<CivPosition, BlockData>()
        // A Block is a live handle. Never share a handle or a projected state with another capture or commit.
        val seen = if (restored == null) null else hashMapOf<CivPosition, Block>()
        fun read(p: CivPosition): Block {
            requireCivs(p.y in world.minHeight until world.maxHeight, "outside-world")
            requireCivs(world.isChunkLoaded(p.x shr 4, p.z shr 4), "chunks-unloaded")
            return seen?.get(p) ?: world.getBlockAt(p.x, p.y, p.z).also { seen?.put(p, it) }
        }
        for (floor in profile.values) {
            requireRoadColumn(city, floor, world, neighbours)
            val block = read(floor)
            val finish = Bukkit.createBlockData(CivsSettlementLayout.pathPavement(floor, levels, city.style,
                atTurn = floor in turns, downhill = CivsSettlementLayout.routeDownhill(floor, repair.route)))
            if (restored != null) {
                // A restart may observe any already paid subset of this receipt. Reconstruct only
                // those exact before-images. Every other column must still be original or finished.
                fun before(y: Int): String {
                    val at = floor.copy(y = y)
                    val actual = read(at).blockData.asString
                    val entry = receipt.firstOrNull { it.position == at } ?: return actual
                    requireCivs(actual == entry.before || actual == entry.after, "world-changed")
                    return entry.before
                }
                val old = restored.oldFeet - 1
                val current = before(old)
                val finished = before(floor.y) == finish.asString
                val previous = restored.previousFloor(floor)
                val raised = previous != null && !finished && before(floor.y) == "minecraft:cobblestone"
                if (raised) {
                    // This is the paid crest of the previous grade. A matching top alone is
                    // insufficient: a replaced stair, missing support or foreign layer vetoes the cut.
                    val top = requireNotNull(previous)
                    requireCivs(top > floor.y && (current == "minecraft:coarse_dirt" ||
                        current == "minecraft:dirt_path" || current == "minecraft:cobblestone") &&
                        (old + 1 until top).all { before(it) == "minecraft:cobblestone" } &&
                        before(top) in pavement[floor.copy(y = top)].orEmpty(), "world-changed")
                } else if (floor.y != old || !finished) {
                    val cap = current == "minecraft:coarse_dirt" || current == "minecraft:dirt_path"
                    val original = when {
                        !finished -> cap
                        floor.y > old -> cap || current == "minecraft:cobblestone"
                        else -> CivsTownHallApproach.air(current)
                    }
                    requireCivs(original, "world-changed")
                    if (floor.y < old && !finished)
                        requireCivs(CivsRoadMaintenance.clearanceGround(before(floor.y)), "world-changed")
                    if (floor.y > old && !finished) requireCivs(CivsTownHallApproach.air(before(floor.y)), "world-changed")
                    for (y in minOf(old, floor.y) + 1 until maxOf(old, floor.y)) {
                        val data = before(y)
                        val valid = if (floor.y > old) {
                            if (finished) data == "minecraft:cobblestone" else CivsTownHallApproach.air(data)
                        } else if (finished) CivsTownHallApproach.air(data) else data == "minecraft:dirt"
                        requireCivs(valid, "world-changed")
                    }
                }
                val clearAbove = if (raised) requireNotNull(previous) else maxOf(old, floor.y)
                for (y in clearAbove + 1..floor.y + CivsRoadMaintenance.MAX_CLEARANCE)
                    requireCivs(CivsTownHallApproach.air(before(y)), "world-changed")
                val base = read(floor.copy(y = minOf(old, floor.y) - 1))
                requireCivs(CivsRoadMaintenance.clearanceGround(base.blockData.asString) &&
                    roadUpkeepGround(base), "protected-terrain")
            }
            requireCivs(roadUpkeepReplaceable(block) || sameConstructionState(block.blockData, finish), "protected-terrain")
            requireCivs(block.state !is TileState && !block.isLiquid && (block.blockData as? Waterlogged)?.isWaterlogged != true,
                "protected-terrain")
            var supported = false
            for (depth in 1..CivsRoadTerraces.MAX_DEPTH + 1) {
                val position = floor.copy(y = floor.y - depth)
                val support = read(position)
                if (roadUpkeepGround(support) && fullTerraformSupport(support)) { supported = true; break }
                requireCivs(repair.terrace(run) && depth <= CivsRoadTerraces.MAX_DEPTH &&
                    (support.type.isAir || support.blockData.asString in pavement[position].orEmpty()) &&
                    support.state !is TileState && !support.isLiquid &&
                    (support.blockData as? Waterlogged)?.isWaterlogged != true, "autonomy-no-path")
                requireCivs(canModify(city.owner, support, Material.COBBLESTONE), "lands-denied")
                projected[position] = Bukkit.createBlockData(Material.COBBLESTONE)
            }
            requireCivs(supported, "autonomy-no-path")
            val clearance = (1..CivsRoadMaintenance.MAX_CLEARANCE).map {
                read(floor.copy(y = floor.y + it)).blockData.asString
            }
            val cover = CivsRoadMaintenance.covers(floor, clearance)
                ?: CivsRoadMaintenance.covers(floor, clearance, pavement) ?: throw CivsRejection("protected-terrain")
            requireCivs(canModify(city.owner, block, finish.material), "lands-denied")
            for (change in cover) {
                val head = read(change.position)
                requireCivs(head.state !is TileState && !head.isLiquid && (head.blockData as? Waterlogged)?.isWaterlogged != true,
                    "protected-terrain")
                requireCivs(canModify(city.owner, head, Material.AIR), "lands-denied")
                val above = change.position.copy(y = change.position.y + 1)
                requireCivs(cover.any { it.position == above } || read(above).type.isAir, "protected-terrain")
                for ((dx, dz) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1))
                    requireCivs(civsRoadSideSafe(read(change.position.copy(x = floor.x + dx, z = floor.z + dz))), "protected-terrain")
                projected[change.position] = Bukkit.createBlockData(Material.AIR)
            }
            projected[floor] = finish
        }
        val collision = projectedCollision(projected, ::read)
        val heat = if (restored == null) null else CitizenRoadHeat(world)
        requireCivs(roadHalfStepWalk(world, section, collision, heat) != null &&
            roadHalfStepWalk(world, section.asReversed(), collision, heat) != null, "autonomy-no-path")
    }

    /** A decorative shoulder can join the natural slope one block below its crown.
     * A neighbouring tread or another built-up shoulder cannot prop up a freestanding dirt post. */
    private fun bankMeetsHill(world: World, upkeep: CivRoadUpkeep): Boolean {
        if (!upkeep.terraceBank()) return true
        val p = upkeep.floor
        return requireNotNull(upkeep.route).any { centre ->
            val dx = p.x - centre.x
            val dz = p.z - centre.z
            if (!(abs(dx) == 2 && dz == 0 || abs(dz) == 2 && dx == 0)) return@any false
            val x = p.x + dx / 2
            val z = p.z + dz / 2
            if (!world.isChunkLoaded(x shr 4, z shr 4)) return@any false
            val outside = world.getBlockAt(x, p.y - 1, z)
            CivsRoadMaintenance.clearanceGround(outside.blockData.asString) && fullTerraformSupport(outside)
        }
    }

    /** A captured centre may span one column beside a grounded tread in the same receipt.
     * The bearing must already exist. Never infer support from a proposed foundation. */
    private fun flankedPreparedCentre(world: World, upkeep: CivRoadUpkeep, after: BlockData,
        projectedRow: Map<CivPosition, CivPlanBlock>?): Boolean {
        val p = upkeep.floor
        val route = upkeep.route ?: return false
        val i = route.indexOf(p.copy(y = p.y + 1))
        if (i !in 1 until route.lastIndex) return false
        val a = route[i - 1]
        val b = route[i + 1]
        if (a.x != b.x && a.z != b.z) return false
        return upkeep.neighbours.any { side ->
            if (side.y != p.y || (a.x == b.x && side.z != p.z) || (a.z == b.z && side.x != p.x) ||
                !world.isChunkLoaded(side.x shr 4, side.z shr 4)) return@any false
            val lane = world.getBlockAt(side.x, side.y, side.z)
            val bearing = world.getBlockAt(side.x, side.y - 1, side.z)
            (lane.blockData.asString == after.asString || projectedRow?.get(side)?.after == after.asString) &&
                CivsRoadMaintenance.clearanceGround(bearing.blockData.asString) &&
                fullTerraformSupport(bearing)
        }
    }

    private fun roadUpkeepGround(block: Block): Boolean =
        naturalTerraform(block) && fullTerraformSupport(block)

    private fun roadUpkeepSupport(block: Block): Boolean = roadUpkeepGround(block) ||
        CivsRoadMaintenance.surface(block.blockData.asString) && civsRetainedRouteStep(block.blockData) &&
        block.collisionShape.boundingBoxes.any { it.maxY == 1.0 && it.maxX > it.minX && it.maxZ > it.minZ }

    private fun roadUpkeepReplaceable(block: Block): Boolean = block.type.isAir || roadUpkeepGround(block) ||
        CivsRoadMaintenance.surface(block.blockData.asString) && civsRetainedRouteStep(block.blockData)

}

/** Read-only neighbours. Dry cover beside a flight is neither a tread nor a bearing. */
internal fun civsRoadSideSafe(block: Block): Boolean {
    val type = block.type
    if (type.isAir) return true
    // Pale moss can cling to the side that a stair would remove.
    if (type == Material.PALE_MOSS_CARPET) return false
    if (type in CivsTerrainPolicy.AUTONOMOUS_PLANTS)
        return !block.isLiquid && (block.blockData as? Waterlogged)?.isWaterlogged != true
    return naturalTerraform(block) && fullTerraformSupport(block) ||
        civsRetainedRouteStep(block.blockData) || CivsRoadMaintenance.landing(block.blockData.asString)
}

private fun requireCivs(condition: Boolean, reason: String) { if (!condition) throw CivsRejection(reason) }
