package ru.arc.civs

import com.google.gson.JsonObject
import java.util.concurrent.ConcurrentHashMap

/** Native scenery belongs to the paid Auto worksite; economic sessions retain their own receipt. */
internal object CivsAutonomousWorksites {
    val TYPES = setOf(BuildingType.FARM, BuildingType.QUARRY)

    fun supports(city: Settlement, building: CivBuilding): Boolean =
        city.autonomy != null && city.inventory == null && building.type in TYPES &&
            CivsWorksiteLayouts.site(building)?.let { site ->
                if (building.type == BuildingType.FARM) site.has("farm") else CivsMinePlan.forBuilding(building) != null
            } == true

    fun visual(city: Settlement, building: CivBuilding, work: CivWorldWork): CivWorldWork =
        if (!supports(city, building)) work else work.copy(inputs = emptyMap(), outputs = emptyMap(),
            equipmentAfter = null, autonomousVisual = true).also {
                requireWork(building.type != BuildingType.QUARRY || it.miningPlanVersion == CivsMinePlan.VERSION)
                validate(city, it)
            }

    /** Natural growth may continue after a sealed visual write. An exact untouched preimage still wins. */
    fun nativeAfterMatches(cell: CivPlanBlock, actual: String): Boolean {
        if (actual == cell.after) return true
        if (actual == cell.before) return false
        val expectedCrop = cropState.matchEntire(cell.after)
        val actualCrop = cropState.matchEntire(actual)
        if (expectedCrop != null && actualCrop != null)
            return expectedCrop.groupValues[1] == actualCrop.groupValues[1] &&
                actualCrop.groupValues[2].toInt() >= expectedCrop.groupValues[2].toInt()
        return cell.after == "minecraft:farmland[moisture=7]" && farmlandState.matches(actual)
    }

    /** Pure receipt boundary. Live access, native before states and occupancy remain the existing owners' checks. */
    fun validate(city: Settlement, work: CivWorldWork, sealedReceipt: Boolean = false) {
        val building = city.building(work.buildingId) ?: throw CivsRejection("building-not-found")
        val worker = city.workers.firstOrNull { it.id == work.workerId } ?: throw CivsRejection("worker-not-found")
        requireWork(supports(city, building) && city.autonomy?.paused == false && city.pendingDeletion == null &&
            CivsRules.workplaceAvailable(city, building))
        requireWork(worker.assignment == building.id && worker.completedCycles == work.cycle && worker.cargo == null)
        requireWork(!CivsResidents.isChild(worker))
        requireWork(work.autonomousVisual && work.inputs.isEmpty() && work.outputs.isEmpty() && work.equipmentAfter == null &&
            work.forestry == null && work.upkeep == null && work.changes.size in 1..128 && work.durationMillis > 0)
        requireWork(work.changes.map { it.position }.distinct().size == work.changes.size)
        requireWork(work.changes.all { cell ->
            city.contains(cell.position.x, cell.position.z) && cell.before != cell.after
        })
        if (building.type == BuildingType.FARM) {
            requireWork(work.miningStep == null && work.miningPlanVersion == null && !work.miningGenerator)
            requireWork(work.status in setOf("working-field", "watering", "fertilizing"))
            // A sealed pre-correction receipt must fit one complete field, never a mixture of both.
            fun matches(farm: JsonObject) = work.changes.all { fieldChangeAllowed(building, farm, work.status, it) }
            requireWork(matches(requireNotNull(CivsWorksiteLayouts.site(building)?.getAsJsonObject("farm"))) ||
                sealedReceipt && CivsWorksiteLayouts.previousFarm(building)?.let(::matches) == true)
        } else {
            val domain = domain(building, work.miningPlanVersion ?: CivsMinePlan.VERSION)
            requireWork(work.changes.all { local(building, it.position) in domain.cells })
            val plan = CivsMinePlan.forBuilding(building, work.miningPlanVersion ?: CivsMinePlan.VERSION)
                ?: throw CivsRejection("worksite-layout")
            requireWork(work.status in setOf("digging-mine", "securing-mine") && work.miningPlanVersion == plan.version &&
                work.miningStep?.let { it in 0L..plan.steps.size.toLong() } == true)
            val allowed = setOf("AIR", "COBBLESTONE", "LADDER", "TORCH") + plan.structuralMaterials
            requireWork(work.changes.all { cell -> material(cell.after) in allowed ||
                work.miningGenerator && material(cell.after) == "STONE" && local(building, cell.position) == plan.generator })
            requireWork(work.changes.none { material(it.after) == "AIR" && material(it.before) in
                setOf("WATER", "LAVA", "BEDROCK", "BARRIER", "END_PORTAL_FRAME", "END_PORTAL", "NETHER_PORTAL") &&
                !(material(it.before) == "LAVA" && CivsMineSafety.clearingLava(work)) })
        }
    }

    private fun fieldChangeAllowed(building: CivBuilding, farm: JsonObject, status: String, cell: CivPlanBlock): Boolean {
        val point = local(building, cell.position)
        fun contains(key: String, target: CivPosition) = farm.getAsJsonArray(key).any { CivsWorksiteLayouts.vector(it) == target }
        val before = material(cell.before)
        if (contains("irrigationCells", point)) return farm["coveredIrrigation"]?.asBoolean != true &&
            status == "working-field" && before in SOILS && cell.after == "minecraft:water[level=0]"
        if (contains("soilCells", point)) return before in SOILS && cell.after == "minecraft:farmland[moisture=7]"
        if (!contains("soilCells", point.copy(y = point.y - 1))) return false
        val crop = when (CivsProduction.material(building)) { "CARROT" -> "carrots"; "POTATO" -> "potatoes"; else -> "wheat" }
        return if (status == "watering" || status == "fertilizing") (0..6).any { age ->
            cell.before == "minecraft:$crop[age=$age]" && cell.after == "minecraft:$crop[age=${age + 1}]"
        }
        else cell.after == "minecraft:$crop[age=0]" && (before == "AIR" || before in WEEDS || cell.before == "minecraft:$crop[age=7]") ||
            cell.after == "minecraft:air" && before in WEEDS
    }

    /** Exact column runs include the existing mine safety shell, without protecting the empty gaps between branches. */
    fun protectionBounds(building: CivBuilding): List<CivBox> =
        if (building.type == BuildingType.FARM) CivsWorksiteLayouts.farmProtectionBounds(building)
        else domain(building).boxes.map { box -> CivsWorksiteLayouts.worldBounds(building, box.min, box.max) }

    private data class Domain(val cells: Set<CivPosition>, val boxes: List<CivBox>)
    private val domains = ConcurrentHashMap<Pair<String, Int>, Domain>()

    private fun domain(building: CivBuilding, version: Int = CivsMinePlan.VERSION): Domain = domains.computeIfAbsent(building.schematicId to version) {
        val cells = linkedSetOf<CivPosition>()
        if (building.type == BuildingType.QUARRY) {
            val plan = CivsMinePlan.forBuilding(building, version) ?: throw CivsRejection("worksite-layout")
            cells += plan.steps.map { it.point }
            val sides = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
            // Same possible native shell as CivsWorksites.mineFrontier; fluid-only neighbours are never written.
            for ((x, z) in plan.shaftColumns) for (y in plan.lowest..plan.bottom.y) {
                cells += CivPosition(x, y, z)
                for ((dx, dz) in sides) cells += CivPosition(x + dx, y, z + dz)
            }
            for (floor in listOfNotNull(plan.entranceLanding) + plan.floors) {
                val columns = floor.cells.mapTo(hashSetOf()) { it.x to it.z }
                for (support in floor.cells) {
                    for (height in 0..floor.height + 1) cells += support.copy(y = support.y + height)
                    for ((dx, dz) in sides) {
                        val x = support.x + dx; val z = support.z + dz
                        if ((x to z) in plan.shaftColumns || (x to z) in columns) continue
                        for (height in 1..floor.height) cells += CivPosition(x, support.y + height, z)
                    }
                }
            }
        }
        requireWork(cells.isNotEmpty())
        val boxes = cells.groupBy { it.x to it.z }.flatMap { (column, values) ->
            val ys = values.map { it.y }.sorted()
            buildList {
                var low = ys.first(); var high = low
                for (y in ys.drop(1)) {
                    if (y == high + 1) high = y else {
                        add(CivBox(CivPosition(column.first, low, column.second), CivPosition(column.first, high, column.second)))
                        low = y; high = y
                    }
                }
                add(CivBox(CivPosition(column.first, low, column.second), CivPosition(column.first, high, column.second)))
            }
        }
        Domain(cells, boxes)
    }

    private fun local(building: CivBuilding, point: CivPosition): CivPosition = CivsMinePlan.localPoint(building, point)
    private fun material(state: String): String = state.substringBefore('[').removePrefix("minecraft:").uppercase()
    private val SOILS = setOf("DIRT", "GRASS_BLOCK", "COARSE_DIRT", "ROOTED_DIRT", "FARMLAND")
    private val WEEDS = setOf("SHORT_GRASS", "TALL_GRASS", "FERN", "LARGE_FERN")
    private val cropState = Regex("minecraft:(wheat|carrots|potatoes)\\[age=([0-7])]")
    private val farmlandState = Regex("minecraft:farmland\\[moisture=[0-7]]")
    private fun requireWork(condition: Boolean) { if (!condition) throw CivsRejection("stale-worksite") }
}
