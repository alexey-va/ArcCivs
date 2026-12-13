package ru.arc.civs

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.data.Ageable
import org.bukkit.block.data.Waterlogged

internal val CivWorldWork.seedCompost: Boolean get() = status == "fertilizing" && "WHEAT_SEEDS" in inputs
internal val CivWorldWork.worksWithFullFarmStore: Boolean get() = !autonomousVisual &&
    (cropCare || status == "working-field" && (outputs["WHEAT"] ?: 0L) > 0L)

/** Retained knowledge and native action selection for one worker's authored field. */
internal class CivsFarmWorksite(val building: CivBuilding) {
    val plots = CivsWorksiteLayouts.field(building)
    private val columns = Long2ObjectOpenHashMap<CivPosition>(plots.size).also { index ->
        for (plot in plots) index.put(civsTerrainKey(plot.x, plot.z), plot)
    }
    private val addedColumns = if (building.farmFieldVersion == CivsFarmFields.VERSION)
        CivsFarmFields.added(building).toHashSet() else emptySet()
    val chunks = plots.mapTo(hashSetOf()) { (it.x shr 4) to (it.z shr 4) }
    var next = 0
        private set
    var examined = 0
        private set
    var lastFocus: CivPosition? = null
        private set
    private val ripe = linkedSetOf<CivPosition>()
    // The value records whether this unplanted plot is already farmland.
    private val unplanted = linkedMapOf<CivPosition, Boolean>()
    private val careable = linkedSetOf<CivPosition>()
    private val immature = linkedMapOf<CivPosition, Boolean>()
    private val dirty = linkedSetOf<CivPosition>()
    val harvest: Set<CivPosition> get() = ripe
    val field: Set<CivPosition> get() = unplanted.keys
    val care: Set<CivPosition> get() = careable

    data class Attempt(val finish: ((CivWorkAction) -> CivWorldWork)?, val pending: Boolean)
    sealed interface Selection {
        data class Ready(val work: CivWorldWork) : Selection
        data object Unavailable : Selection
        data object Pending : Selection
        data object Exhausted : Selection
    }

    fun selected(focus: CivPosition?) { lastFocus = focus }
    fun changed(point: CivPosition) { columns[civsTerrainKey(point.x, point.z)]?.let { dirty += it } }
    fun protectionChanged(affected: (CivPosition) -> Boolean) { plots.filterTo(dirty, affected) }

    private fun establishmentTurn(worker: CivWorker) = addedColumns.isNotEmpty() && worker.completedCycles % 2L == 1L

    fun needsExpansionRefresh(): Boolean = addedColumns.isNotEmpty() &&
        (examined < plots.size || dirty.any { it in addedColumns })

    fun needsCompostRefresh(): Boolean = examined < plots.size || dirty.isNotEmpty()

    /** The caller admits every column against the pulse shared with the other worksite types. */
    fun refresh(world: World, autonomous: Boolean, available: () -> Map<String, Long>, maximumColumns: Int,
        admitColumn: () -> Boolean, read: (CivPosition) -> Block?) {
        val supplies by lazy(available)
        val crop = cropAndSeed(building).first
        repeat(minOf(maximumColumns, plots.size)) {
            if (!admitColumn()) return
            val changed = dirty.firstOrNull()
            val point = changed ?: plots[next]
            if (changed != null) dirty.remove(changed) else {
                next = (next + 1) % plots.size
                examined = minOf(examined + 1, plots.size)
            }
            ripe.remove(point); unplanted.remove(point); careable.remove(point); immature.remove(point)
            val soil = read(point) ?: return@repeat
            val top = read(point.copy(y = point.y + 1)) ?: return@repeat
            if (soil.type !in SOILS || top.type != crop && !top.type.isAir && top.type !in WEEDS) return@repeat
            if (soil.type == Material.FARMLAND && top.type == crop) {
                val age = top.blockData as? Ageable ?: return@repeat
                if (age.age == age.maximumAge) ripe += point
                else {
                    // A dry plot must have room for both the ordinary watering stage and the extra stage.
                    immature[point] = age.age + 2 <= age.maximumAge
                    if (cropCareChanges(world, top, soil, age,
                            autonomous || (supplies["BONE_MEAL"] ?: 0) > 0).isNotEmpty()) careable += point
                }
            } else if (top.type != crop) unplanted[point] = soil.type == Material.FARMLAND
        }
    }

    fun compost(world: World, pending: CivPosition?, claimed: (CivPosition) -> Boolean,
        read: (CivPosition, Boolean) -> Block?, admit: (CivPosition) -> Attempt): Selection? {
        if (immature.isEmpty()) return null
        val irrigation = CivsWorksiteLayouts.irrigation(building)
        val water = irrigation.filter { irrigated(building, read(it, false)) }
        val expanded = building.farmFieldVersion == CivsFarmFields.VERSION
        if (!expanded && water.size != irrigation.size) return null
        val pendingSoil = pending?.let { it.copy(y = it.y - 1) }
        val raining = world.hasStorm()
        val candidates = (listOfNotNull(pendingSoil?.takeIf { it in immature }).asSequence() +
            immature.keys.asSequence().filter { it != pendingSoil })
            .filter { (raining || immature.getValue(it)) && !claimed(it) }
        for (ground in candidates.take(16)) {
            if (expanded && water.none { CivsFarmFields.hydrates(it, ground) }) continue
            val focus = ground.copy(y = ground.y + 1)
            careCrop(world, focus, emptyMap(), autonomous = false, read, admit, compost = true)?.let { return it }
        }
        return null
    }

    /** Read/claim/admission keep their existing owners; drops are captured only after the shared stance admission succeeds. */
    fun select(worker: CivWorker, world: World, autonomous: Boolean, harvestOnly: Boolean,
        available: () -> Map<String, Long>, pending: CivPosition?, claimed: (CivPosition) -> Boolean,
        read: (CivPosition, Boolean) -> Block?, blocked: (CivWorkNeed) -> Unit,
        admit: (CivPosition) -> Attempt): Selection {
        if (!autonomous && CivsEquipment.slots(worker)[4]?.material?.endsWith("_HOE") != true) return Selection.Unavailable
        val (crop, seed) = cropAndSeed(building)
        // A paid Auto field owns its seeds; this planning allowance never creates a carried item.
        val supplies by lazy(available)
        fun need(value: CivWorkNeed): Selection { blocked(value); return Selection.Unavailable }
        val expanded = building.farmFieldVersion == CivsFarmFields.VERSION
        val draining = if (expanded) CivsFarmFields.draining(building) else emptySet()
        var irrigationReady = true
        val availableWater = ArrayList<CivPosition>()
        for (point in CivsWorksiteLayouts.irrigation(building)) {
            val block = read(point, true) ?: return Selection.Unavailable
            if (irrigated(building, block)) {
                if (expanded) availableWater += point
                continue
            }
            irrigationReady = false
            // An authored waterlogged slab or trapdoor is never a hole to excavate.
            if (CivsWorksiteLayouts.coveredIrrigation(building)) return need(CivWorkNeed("worksite-obstacle",
                point = point, reason = "irrigation-ground", blockMaterial = block.type.name))
            if (expanded && claimed(point)) continue
            if (expanded && point in draining) {
                val top = read(point.copy(y = point.y + 1), true) ?: return Selection.Unavailable
                if (top.type == crop) {
                    val age = top.blockData as? Ageable ?: return Selection.Unavailable
                    // Retiring a live plot is an ordinary mature harvest, never a forced clear or a replant.
                    if (age.age != age.maximumAge || claimed(point)) continue
                    val attempt = admit(position(top))
                    val finish = attempt.finish ?: return if (attempt.pending) Selection.Pending else Selection.Unavailable
                    return Selection.Ready(finish(CivWorkAction(listOf(change(top, "minecraft:air")), outputs = drops(top, worker))))
                }
                if (!top.type.isAir) return need(CivWorkNeed("worksite-obstacle", point = position(top), reason = "irrigation-crop"))
            }
            if (harvestOnly) { if (expanded) continue else return Selection.Unavailable }
            val frozenSource = !autonomous && !expanded && block.type == Material.ICE
            if (block.type !in SOILS && !frozenSource) return need(CivWorkNeed("worksite-soil", point = point,
                reason = "irrigation-ground", blockMaterial = block.type.name))
            if (expanded) {
                val weeds = irrigationWeeds(point) { read(it, true) }
                    ?: return need(CivWorkNeed("worksite-obstacle", point = point, reason = "irrigation-crop"))
                if (weeds.isNotEmpty()) {
                    val focus = weeds.last().position
                    val attempt = admit(focus)
                    val finish = attempt.finish ?: return if (attempt.pending) Selection.Pending else Selection.Unavailable
                    return Selection.Ready(finish(CivWorkAction(weeds, focus = focus)))
                }
            }
            if (expanded && !CivsFarmExpansion.waterSafe(building, point, { read(it, true) }))
                return need(CivWorkNeed("worksite-no-access", point = point, reason = "irrigation-bank"))
            val attempt = admit(point)
            val finish = attempt.finish ?: return if (attempt.pending) Selection.Pending else Selection.Unavailable
            return Selection.Ready(finish(CivWorkAction(listOf(change(block, Material.WATER.createBlockData().asString)))))
        }
        val from = lastFocus ?: building.entrance
        val nearest = compareBy<CivPosition> { if (pending == it || pending == it.copy(y = it.y + 1)) 0 else 1 }
            .thenBy { val dx = from.x.toDouble() - it.x; val dz = from.z.toDouble() - it.z; dx * dx + dz * dz }
            .thenBy { it.x }.thenBy { it.z }
        // An immature plant on the planned channel delays only the soil it would water.
        val canPlant = !harvestOnly && (irrigationReady || expanded) && examined == plots.size
        fun watered(soil: CivPosition): Boolean =
            irrigationReady || availableWater.any { CivsFarmFields.hydrates(it, soil) }
        val ground by lazy { unplanted.keys.filter(::watered).sortedWith(nearest) }
        // Try one new plot on alternating completed cycles, leaving room for harvest if it cannot be worked.
        val firstAdded = if (canPlant && establishmentTurn(worker)) {
            val added = ground.asSequence().filter { it in addedColumns }
            added.firstOrNull { unplanted[it] == true && !claimed(it) } ?: added.firstOrNull { !claimed(it) }
        } else null
        val candidates = sequence {
            if (firstAdded != null) yield(firstAdded)
            yieldAll(ripe.sortedWith(nearest))
            if (!canPlant) return@sequence
            // Visit the next authored plot instead of repeatedly boosting the plant we just left.
            val after = plots.indexOfFirst { it == lastFocus || it.copy(y = it.y + 1) == lastFocus } + 1
            val care = plots.indices.map { plots[(after + it) % plots.size] }
                .filter { it in careable && watered(it) }
                .sortedBy { if (pending == it || pending == it.copy(y = it.y + 1)) 0 else 1 }
            yieldAll(ground.asSequence().filter { it != firstAdded })
            yieldAll(care)
        }
        var checked = 0
        for (soilPoint in candidates) {
            if (claimed(soilPoint)) continue
            if (checked++ == 16) return need(CivWorkNeed("searching-work"))
            val wasHarvest = soilPoint in ripe
            ripe.remove(soilPoint); unplanted.remove(soilPoint); careable.remove(soilPoint)
            val soil = read(soilPoint, false) ?: continue
            val top = read(soilPoint.copy(y = soilPoint.y + 1), false) ?: continue
            if (soil.type !in SOILS || top.type != crop && !top.type.isAir && top.type !in WEEDS) continue
            if (soil.type == Material.FARMLAND && top.type == crop) {
                val age = top.blockData as? Ageable ?: continue
                if (age.age < age.maximumAge) {
                    if (harvestOnly || wasHarvest) continue
                    val care = careCrop(world, position(top), supplies, autonomous, read, admit)
                    if (care != null) {
                        careable += soilPoint
                        return care
                    }
                    continue
                }
                ripe += soilPoint
            } else {
                if (harvestOnly || wasHarvest) continue
                unplanted[soilPoint] = soil.type == Material.FARMLAND
            }
            val focus = if (soil.type == Material.FARMLAND) position(top) else soilPoint
            val attempt = admit(focus)
            val finish = attempt.finish
            if (finish == null) {
                if (attempt.pending) return Selection.Pending
                ripe.remove(soilPoint); unplanted.remove(soilPoint)
                continue
            }
            if (soil.type != Material.FARMLAND) {
                if (top.type == crop) continue
                return Selection.Ready(finish(CivWorkAction(listOf(change(soil, "minecraft:farmland[moisture=7]")) +
                    if (top.type in WEEDS) listOf(change(top, "minecraft:air")) else emptyList())))
            }
            if (top.type == crop) {
                val age = top.blockData as? Ageable ?: continue
                if (age.age != age.maximumAge) continue
                val drops = (if (autonomous) emptyMap() else drops(top, worker)).toMutableMap()
                val seedCount = drops[seed] ?: 0
                val replant = seedCount > 0 || (supplies[seed] ?: 0) > 0
                if (seedCount > 0) put(drops, seed, seedCount - 1)
                val inputs = if (replant && seedCount == 0L) mapOf(seed to 1L) else emptyMap()
                return Selection.Ready(finish(CivWorkAction(listOf(change(top,
                    if (replant) crop.createBlockData().asString else "minecraft:air")), inputs, drops)))
            }
            if ((supplies[seed] ?: 0) > 0) return Selection.Ready(finish(CivWorkAction(
                listOf(change(top, crop.createBlockData().asString)), mapOf(seed to 1))))
            blocked(CivWorkNeed("waiting-seeds", seed))
        }
        if (examined < plots.size) return need(CivWorkNeed("searching-work"))
        return Selection.Exhausted
    }

    private fun careCrop(world: World, focus: CivPosition, available: Map<String, Long>, autonomous: Boolean,
        read: (CivPosition, Boolean) -> Block?, admit: (CivPosition) -> Attempt, compost: Boolean = false): Selection? {
        val crop = read(focus, false) ?: return null
        val soil = read(focus.copy(y = focus.y - 1), false) ?: return null
        val age = crop.blockData as? Ageable ?: return null
        if (soil.type != Material.FARMLAND || crop.type != cropAndSeed(building).first || age.age == age.maximumAge) return null
        val fertilizing = compost || autonomous || (available["BONE_MEAL"] ?: 0) > 0
        val changes = cropCareChanges(world, crop, soil, age, fertilizing, compost)
        if (changes.isEmpty()) return null
        val attempt = admit(focus)
        val finish = attempt.finish ?: return if (attempt.pending) Selection.Pending else null
        val inputs = when {
            compost -> COMPOST_INPUTS
            fertilizing && !autonomous -> mapOf("BONE_MEAL" to 1L)
            else -> emptyMap()
        }
        return Selection.Ready(finish(CivWorkAction(changes, inputs,
            status = if (fertilizing) "fertilizing" else "watering", duration = 4_000, focus = focus)))
    }

    companion object {
        fun irrigated(building: CivBuilding, block: Block?): Boolean = block?.type == Material.WATER ||
            CivsWorksiteLayouts.coveredIrrigation(building) && (block?.blockData as? Waterlogged)?.isWaterlogged == true

        private const val COMPOST_SEEDS = 16L
        val COMPOST_INPUTS = mapOf("WHEAT_SEEDS" to COMPOST_SEEDS)

        fun bagCanCompost(city: Settlement, worker: CivWorker): Boolean =
            CivsEquipment.usableCount(worker, "WHEAT_SEEDS") >= sowingReserve(city, worker) + COMPOST_SEEDS

        fun nativeCompostMinimum(city: Settlement, worker: CivWorker, building: CivBuilding): Long =
            maxOf(sowingReserve(city, worker), CivsLogistics.desiredStock(city, building)["WHEAT_SEEDS"] ?: 0L) + COMPOST_SEEDS

        private fun sowingReserve(city: Settlement, worker: CivWorker): Long =
            CivsLogistics.workerWorkReserve(city, worker).getValue("WHEAT_SEEDS")

        fun cropAndSeed(building: CivBuilding): Pair<Material, String> = when (CivsProduction.material(building)) {
            "CARROT" -> Material.CARROTS to "CARROT"
            "POTATO" -> Material.POTATOES to "POTATO"
            else -> Material.WHEAT to "WHEAT_SEEDS"
        }

        /** Clear only the admitted body cells, upper first, without leaving half of a tall weed. */
        fun irrigationWeeds(ground: CivPosition, read: (CivPosition) -> Block?): List<CivPlanBlock>? {
            val body = (2 downTo 1).map { read(ground.copy(y = ground.y + it)) ?: return null }
            if (body.any { !it.type.isAir && it.type !in WEEDS }) return null
            return body.filter { it.type in WEEDS }.map { change(it, "minecraft:air") }
        }

        fun cropCareChanges(world: World, crop: Block, soil: Block, age: Ageable, fertilizing: Boolean,
            compost: Boolean = false): List<CivPlanBlock> = buildList {
            val rainExposed = world.hasStorm() && world.getHighestBlockYAt(crop.x, crop.z) <= crop.y
            // Compost pays for one stage beyond ordinary watering, and is only spent if that stage fits.
            val stages = if (compost && !rainExposed) 2 else 1
            if (compost && age.age + stages > age.maximumAge) return@buildList
            if (!rainExposed && soil.blockData.asString != "minecraft:farmland[moisture=7]")
                add(change(soil, "minecraft:farmland[moisture=7]"))
            // Exposed rain needs no watering; accepted fertilizer still advances exactly one immature stage.
            if (!rainExposed || fertilizing)
                add(change(crop, (age.clone() as Ageable).also { it.age += stages }.asString))
        }

        private fun drops(block: Block, worker: CivWorker): Map<String, Long> = block.getDrops(
            CivsEquipment.slots(worker)[4]?.stack() ?: org.bukkit.inventory.ItemStack(Material.AIR)).filter { !it.type.isAir }
            .groupingBy { it.type.name }.fold(0L) { count, item -> count + item.amount }
        private fun change(block: Block, after: String) = CivPlanBlock(position(block), block.blockData.asString, after)
        private fun position(block: Block) = CivPosition(block.x, block.y, block.z)
        private fun put(map: MutableMap<String, Long>, key: String, value: Long) { if (value > 0) map[key] = value else map.remove(key) }
        private val SOILS = setOf(Material.DIRT, Material.GRASS_BLOCK, Material.COARSE_DIRT, Material.ROOTED_DIRT, Material.FARMLAND)
        val WEEDS = setOf(Material.SHORT_GRASS, Material.TALL_GRASS, Material.FERN, Material.LARGE_FERN)
    }
}
