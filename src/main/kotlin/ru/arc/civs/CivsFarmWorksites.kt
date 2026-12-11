package ru.arc.civs

import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.data.Ageable
import java.util.UUID
import java.util.logging.Level
import ru.arc.civs.requireWorksite as requireCivs

/** Owns all farmers' retained fields, action priority and native crop admission. */
internal class CivsFarmWorksites(context: CivsWorksiteContext, approaches: CivsWorksiteApproaches) :
    CivsProfessionWorksite(context, approaches) {
    override val type = BuildingType.FARM
    override val toolSuffix = "_HOE"
    override fun pausedStatus(city: Settlement, worker: CivWorker): String? = context.currentNeed(city, worker)?.status?.takeIf {
        CivsEquipment.slots(worker)[4]?.material?.endsWith(toolSuffix) == true
    }
    val scans = hashMapOf<UUID, CivsFarmWorksite>()
    private val reportedFarmSelections = hashMapOf<UUID, Int>()

    override fun hasBudget(city: Settlement, worker: CivWorker, building: CivBuilding, current: CivWorldWork?): Boolean =
        context.discoveryBudget.columns > 0 || scans[worker.id]?.harvest?.any { !farmClaimed(city, worker, building, it) } == true

    override fun propose(city: Settlement, worker: CivWorker, building: CivBuilding, world: World,
        current: CivWorldWork?, order: CivProductionOrder?): CivWorksiteDiscovery {
        if (current?.seedCompost == true) return CivWorksiteDiscovery.Retained
        val compostFromStorage = if (current == null || current.cropCare) compostSource(city, worker, building) else null
        val known = scans[worker.id]?.takeIf { it.building == building }
        val scan = if (current == null && known != null && !known.needsExpansionRefresh() &&
            (compostFromStorage == null || !known.needsCompostRefresh()) &&
            known.harvest.any { !farmClaimed(city, worker, building, it) }) known
            else scanFarm(city, worker, building, world)
        // A stock refresh may give newly proven surplus after watering was selected. In-flight care is fenced by the shared receipt owner.
        val compost = compostFromStorage?.let { compost(city, worker, building, world, scan, it) }
        if (compost != null || context.spotSearchPending) return result(compost, current)
        if (current != null && (!current.cropCare || scan.harvest.none { !farmClaimed(city, worker, building, it) }))
            return CivWorksiteDiscovery.Retained
        return result(toolWork(city, worker, building, world, current)
            ?: farm(city, worker, building, world, scan, harvestOnly = current != null), current)
    }

    override fun continuePaidWork(city: Settlement, worker: CivWorker, building: CivBuilding, world: World): CivWorldWork? {
        val fromStorage = compostSource(city, worker, building) ?: return null
        val scan = scans[worker.id]?.takeIf { it.building == building && !it.needsCompostRefresh() }
            ?: scanFarm(city, worker, building, world)
        return compost(city, worker, building, world, scan, fromStorage)
    }

    override fun selected(workerId: UUID, work: CivWorldWork) { scans[workerId]?.selected(work.focus) }
    override fun validatePlan(city: Settlement, worker: CivWorker, building: CivBuilding, world: World, work: CivWorldWork) {
        super.validatePlan(city, worker, building, world, work)
        if (building.farmFieldVersion == CivsFarmFields.VERSION) {
            val irrigation = CivsFarmFields.water(building).toSet()
            work.changes.filter { it.position in irrigation }.forEach { cell ->
                requireCivs(cell.after == "minecraft:water[level=0]" &&
                    CivsFarmExpansion.waterSafe(building, cell.position, { context.read(city, building, world, it) }), "stale-worksite")
            }
            val weedGround = irrigation.firstOrNull { point -> work.changes.any { cell ->
                cell.position.x == point.x && cell.position.z == point.z && cell.position.y in point.y + 1..point.y + 2 &&
                    Bukkit.createBlockData(cell.before).material in CivsFarmWorksite.WEEDS
            } }
            if (weedGround != null) {
                val expected = CivsFarmWorksite.irrigationWeeds(weedGround) { context.read(city, building, world, it) }
                requireCivs(!expected.isNullOrEmpty() && work.changes == expected && work.inputs.isEmpty() &&
                    work.outputs.isEmpty() && work.status == "working-field", "stale-worksite")
            } else {
                val draining = CivsFarmFields.draining(building)
                work.changes.filter { it.position.copy(y = it.position.y - 1) in draining }.forEach { cell ->
                    val top = context.read(city, building, world, cell.position) ?: throw CivsRejection("protected-area")
                    val age = top.blockData as? Ageable
                    requireCivs(top.type == CivsFarmWorksite.cropAndSeed(building).first && age != null && age.age == age.maximumAge &&
                        cell.after == "minecraft:air" && work.inputs.isEmpty(), "stale-worksite")
                }
            }
        }
        if (work.cropCare) {
            val focus = work.focus ?: throw CivsRejection("stale-worksite")
            val crop = context.read(city, building, world, focus) ?: throw CivsRejection("protected-area")
            val soil = context.read(city, building, world, focus.copy(y = focus.y - 1)) ?: throw CivsRejection("protected-area")
            val age = crop.blockData as? Ageable
            requireCivs(soil.type == Material.FARMLAND && crop.type == CivsFarmWorksite.cropAndSeed(building).first &&
                age != null && age.age < age.maximumAge, "stale-worksite")
            if (work.seedCompost) {
                requireCivs(city.inventory?.mode == CivStorageMode.PHYSICAL && crop.type == Material.WHEAT &&
                    work.inputs == CivsFarmWorksite.COMPOST_INPUTS && work.outputs.isEmpty() &&
                    (work.seedCompostFromStorage || CivsFarmWorksite.bagCanCompost(city, worker)) &&
                    work.changes == CivsFarmWorksite.cropCareChanges(world, crop, soil, requireNotNull(age),
                        fertilizing = true, compost = true), "stale-worksite")
            }
            requireCivs(work.status != "watering" || !world.hasStorm() || world.getHighestBlockYAt(focus.x, focus.z) > focus.y,
                "stale-worksite")
            val irrigation = CivsWorksiteLayouts.irrigation(building)
            if (building.farmFieldVersion == CivsFarmFields.VERSION) {
                val ground = focus.copy(y = focus.y - 1)
                requireCivs(irrigation.any { CivsFarmFields.hydrates(it, ground) &&
                    context.read(city, building, world, it)?.type == Material.WATER }, "stale-worksite")
            } else irrigation.forEach { point ->
                val water = context.read(city, building, world, point) ?: throw CivsRejection("protected-area")
                requireCivs(CivsFarmWorksite.irrigated(building, water), "stale-worksite")
            }
        }
    }
    override fun changed(workerId: UUID, building: CivBuilding, point: CivPosition) { scans[workerId]?.changed(point) }
    override fun protectionChanged(workerId: UUID, building: CivBuilding?, affected: (CivPosition, Int) -> Boolean) {
        scans[workerId]?.protectionChanged { affected(it, 0) }
    }
    override fun forget(workerId: UUID, building: CivBuilding?, buildingStillUsed: Boolean) {
        scans.remove(workerId); reportedFarmSelections.remove(workerId)
    }
    override fun retain(workerIds: Set<UUID>, buildingIds: Set<UUID>) {
        scans.keys.retainAll(workerIds); reportedFarmSelections.keys.retainAll(workerIds)
    }
    override fun containsChunk(workerId: UUID, building: CivBuilding, chunk: Pair<Int, Int>): Boolean =
        chunk in scans[workerId]?.chunks.orEmpty()
    override fun reportSelected(city: Settlement, worker: CivWorker, building: CivBuilding, work: CivWorldWork) {
            scans[worker.id]?.takeIf { Bukkit.getCurrentTick() - reportedFarmSelections.getOrDefault(worker.id, -100) >= 100 }?.let { scan ->
                reportedFarmSelections[worker.id] = Bukkit.getCurrentTick()
                CivsDiagnostics.record(Level.INFO, city.id, CivsDiagnostics.line("farm_work_selected", "city" to city.id, "worker" to worker.id,
                    "building" to building.id, "cycle" to worker.completedCycles, "status" to work.status,
                    "point" to work.focus, "ripe_known" to scan.harvest.size,
                    "ripe_available" to scan.harvest.count { !farmClaimed(city, worker, building, it) },
                    "field_examined" to scan.examined, "field_size" to scan.plots.size, "scan_cursor" to scan.next), context.plugin.logger)
            }
    }

    private fun scanFarm(city: Settlement, worker: CivWorker, building: CivBuilding, world: World): CivsFarmWorksite {
        val scan = scans[worker.id]?.takeIf { it.building == building }
            ?: CivsFarmWorksite(building).also { scans[worker.id] = it }
        val autonomous = CivsAutonomousWorksites.supports(city, building)
        scan.refresh(world, autonomous,
            available = { if (autonomous) emptyMap() else CivsEquipment.available(worker, context.stock(city, building.id)) },
            maximumColumns = context.discoveryBudget.columns,
            admitColumn = {
                if (context.nanoTime() >= context.discoveryBudget.deadline) false else { context.discoveryBudget.columns--; true }
            }, read = { context.read(city, building, world, it) })
        return scan
    }

    private fun compostSource(city: Settlement, worker: CivWorker, building: CivBuilding): Boolean? {
        if (city.inventory?.mode != CivStorageMode.PHYSICAL || worker.cargo != null ||
            CivsFarmWorksite.cropAndSeed(building).first != Material.WHEAT) return null
        if (CivsFarmWorksite.bagCanCompost(city, worker)) return false
        val nativeSeeds = context.stock(city, building.id)["WHEAT_SEEDS"] ?: return null
        return if (nativeSeeds >= CivsFarmWorksite.nativeCompostMinimum(city, worker, building)) true else null
    }

    private fun compost(city: Settlement, worker: CivWorker, building: CivBuilding, world: World,
        scan: CivsFarmWorksite, fromStorage: Boolean): CivWorldWork? {
        val selection = scan.compost(world, approaches.workSpots[worker.id]?.target,
            claimed = { farmClaimed(city, worker, building, it) },
            read = { point, _ -> context.read(city, building, world, point) },
            admit = { point -> admit(city, worker, building, world, point, fromStorage) })
        return (selection as? CivsFarmWorksite.Selection.Ready)?.work
    }

    /** Every farmer can harvest the whole field; admitted targets keep coworkers from duplicating it. */
    fun farmClaimed(city: Settlement, worker: CivWorker, building: CivBuilding, soil: CivPosition): Boolean = city.workers.any { other ->
        other.id != worker.id && other.assignment == building.id && context.plan(city, other)?.focus?.let { focus ->
            focus == soil || focus == soil.copy(y = soil.y + 1)
        } == true
    }

    private fun farm(city: Settlement, worker: CivWorker, building: CivBuilding, world: World,
        scan: CivsFarmWorksite, harvestOnly: Boolean): CivWorldWork? {
        val autonomous = CivsAutonomousWorksites.supports(city, building)
        val selection = scan.select(worker, world, autonomous, harvestOnly,
            available = { if (autonomous) mapOf(CivsFarmWorksite.cropAndSeed(building).second to 1L)
                else CivsEquipment.available(worker, context.stock(city, building.id)) },
            pending = approaches.workSpots[worker.id]?.target,
            claimed = { farmClaimed(city, worker, building, it) },
            read = { point, report -> context.read(city, building, world, point, worker = worker.takeIf { report }) },
            blocked = { need -> context.blocked(worker, need.status, need.material, point = need.point,
                reason = need.reason, blockMaterial = need.blockMaterial) },
            admit = { point -> admit(city, worker, building, world, point) })
        return when (selection) {
            is CivsFarmWorksite.Selection.Ready -> selection.work
            CivsFarmWorksite.Selection.Exhausted -> {
                if (context.needs.getValue(worker.id).status == "searching-work") context.blocked(worker, "waiting-growth")
                null
            }
            CivsFarmWorksite.Selection.Unavailable, CivsFarmWorksite.Selection.Pending -> null
        }
    }

    private fun admit(city: Settlement, worker: CivWorker, building: CivBuilding, world: World, point: CivPosition,
        compostFromStorage: Boolean = false): CivsFarmWorksite.Attempt {
        val standing = approaches.beside(city, worker, building, world, point)
        return CivsFarmWorksite.Attempt(standing?.let { approach -> { action ->
            context.work(worker, building, approach, action.changes, action.inputs, action.outputs,
                action.status, action.duration, focus = action.focus).copy(seedCompostFromStorage = compostFromStorage)
        } }, context.spotSearchPending)
    }
}
