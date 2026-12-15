package ru.arc.civs

import org.bukkit.Material

enum class CivStorageMode { PHYSICAL, VIRTUAL }

/** Both storage modes hold the same vanilla items; changing mode never creates materials. */
data class CivInventory(
    val mode: CivStorageMode,
    val materials: Map<String, Long> = emptyMap(),
    val containers: List<CivPosition> = emptyList(),
    val buildingMaterials: Map<String, Map<String, Long>>? = null,
    val constructionBuffers: Map<String, CivConstructionStorageBuffer>? = null,
) {
    fun validated(): CivInventory = apply {
        require(mode != null && materials != null && containers != null)
        require(materials.size <= MAX_MATERIALS && materials.all { (key, value) ->
            MATERIAL_ID.matches(key) && value in 1..MAX_AMOUNT
        })
        buildingMaterials?.let { stores ->
            require(stores.size <= CivsRules.MAX_BUILDINGS)
            stores.forEach { (id, items) ->
                require(java.util.UUID.fromString(id).toString() == id)
                require(items.size <= MAX_MATERIALS && items.all { (key, value) -> MATERIAL_ID.matches(key) && value in 1..MAX_AMOUNT })
            }
        }
        constructionBuffers?.let { buffers ->
            require(buffers.isNotEmpty() && buffers.size <= CivsRules.MAX_SITES)
            val ids = mutableSetOf<java.util.UUID>()
            buffers.forEach { (id, group) ->
                group.owner.validate()
                require(id == group.owner.original.id.toString() && group.parts.isNotEmpty() &&
                    group.parts == group.parts.sortedBy { it.id })
                group.parts.forEach { it.validate(); require(ids.add(it.id)) }
            }
        }
        require(containers.size <= MAX_CONTAINERS && containers.distinct().size == containers.size)
    }

    internal fun requireStorageMode(requested: CivStorageMode) {
        if (mode != requested && !constructionBuffers.isNullOrEmpty()) throw CivsRejection("storage-busy")
    }

    fun buildingStock(buildingId: java.util.UUID): Map<String, Long> = buildingMaterials?.get(buildingId.toString()).orEmpty()

    companion object {
        fun buildingCapacity(building: CivBuilding): Long = 27L * 64 * building.level

        const val MAX_CONTAINERS = 16
        const val MAX_MATERIALS = 512
        const val MAX_AMOUNT = 1_000_000L
        private val MATERIAL_ID = Regex("[A-Z][A-Z0-9_]{0,63}")

        fun starting(stock: Stock, mode: CivStorageMode = CivStorageMode.PHYSICAL): CivInventory = CivInventory(
            mode, mapOf("OAK_LOG" to stock.wood, "COBBLESTONE" to stock.stone, "BREAD" to stock.food).filterValues { it > 0 },
        )
    }
}

internal fun Settlement.materializationDepot(): CivBuilding =
    buildings.firstOrNull { it.type == BuildingType.WAREHOUSE && it.phase == BuildingPhase.ACTIVE }
        ?: buildings.first { it.type == BuildingType.TOWN_HALL }

/** Fixed deterministic layer tiles; a completed NPC trip authorizes exactly one tile. */
data class CivConstructionBatches(val total: Int, val size: Int = 64, val atomicPairs: Boolean? = null,
    /** V1. Only a new physical street gets paid rows after the earthwork prefix. */
    val stairStyle: String? = null)

internal data class CivBuildBatch(val minimum: CivPosition, val maximum: CivPosition,
    val terrainStart: Int? = null, val terrainCount: Int = 0, val workplace: CivPosition? = null,
    val stair: CivsStreetStairs.Row? = null) {
    val preparation get() = terrainStart != null || stair != null
}

/** Preserve the planner's safe cut/fill order and finish each approach segment before advancing. */
internal fun civsTerraformBatches(plan: CivPlacementPlan, size: Int = 16): List<CivBuildBatch> {
    val terrain = plan.terrain ?: return emptyList()
    require(size in 1..16)
    val result = mutableListOf<CivBuildBatch>()
    terrain.blocks.forEachIndexed { index, cell ->
        val p = cell.position
        val routeIndex = terrain.route.indices.minByOrNull { i ->
            val r = terrain.route[i]
            kotlin.math.abs(r.x.toLong() - p.x) + kotlin.math.abs(r.z.toLong() - p.z)
        }
        val standing = routeIndex?.let { terrain.route[(it - 3).coerceAtLeast(0)] }
        val previous = result.lastOrNull()
        if (previous != null && previous.terrainCount < size && previous.workplace == standing) {
            result[result.lastIndex] = previous.copy(
                minimum = CivPosition(minOf(previous.minimum.x, p.x), minOf(previous.minimum.y, p.y), minOf(previous.minimum.z, p.z)),
                maximum = CivPosition(maxOf(previous.maximum.x, p.x), maxOf(previous.maximum.y, p.y), maxOf(previous.maximum.z, p.z)),
                terrainCount = previous.terrainCount + 1)
        } else result += CivBuildBatch(p, p, index, 1, standing)
    }
    return result
}

internal fun civsBatchBlocks(plan: CivPlacementPlan, batch: CivBuildBatch?): List<CivPlanBlock> =
    if (batch?.stair != null) batch.stair.cells
    else if (batch?.terrainStart != null) requireNotNull(plan.terrain).blocks.subList(batch.terrainStart,
        batch.terrainStart + batch.terrainCount)
    else if (batch == null) plan.blocks else plan.blocks.filter { cell -> cell.position.let {
        it.x in batch.minimum.x..batch.maximum.x && it.y in batch.minimum.y..batch.maximum.y &&
            it.z in batch.minimum.z..batch.maximum.z
    } }

internal fun civsBuildBatches(bounds: CivBox, size: Int = 256): List<CivBuildBatch> {
    require(size in 1..256)
    val width = minOf(16, size)
    val depth = maxOf(1, size / width)
    return buildList {
        for (y in bounds.min.y..bounds.max.y) {
            var z = bounds.min.z
            while (z <= bounds.max.z) {
                var x = bounds.min.x
                while (x <= bounds.max.x) {
                    add(CivBuildBatch(CivPosition(x, y, z), CivPosition(minOf(bounds.max.x, x + width - 1), y, minOf(bounds.max.z, z + depth - 1))))
                    x += width
                }
                z += depth
            }
        }
    }
}

/** Empty air and already-correct terrain do not consume invisible builder trips. */
internal fun civsBuildBatches(plan: CivPlacementPlan, size: Int = 256): List<CivBuildBatch> {
    val tiles = civsBuildBatches(plan.building.bounds, size)
    val minimum = plan.building.bounds.min
    val width = minOf(16, size)
    val depth = maxOf(1, size / width)
    fun key(p: CivPosition) = Triple((p.x - minimum.x) / width, p.y, (p.z - minimum.z) / depth)
    val changed = plan.blocks.asSequence().filter { it.before != it.after }.map { key(it.position) }.toHashSet()
    return tiles.filter { key(it.minimum) in changed }.ifEmpty { listOf(tiles.first()) }
}

/** New orders pay short, homogeneous rows instead of requiring a mixed 256-cell tile. */
internal fun civsMaterialBatches(plan: CivPlacementPlan, size: Int = 16, atomicPairs: Boolean = false): List<CivBuildBatch> {
    require(size in 1..16)
    val changed = plan.blocks.filter { it.before != it.after }.sortedWith(compareBy({ it.position.y }, { it.position.z }, { it.position.x }))
    val result = mutableListOf<CivBuildBatch>()
    var cost: Map<String, Long>? = null
    val costsByState = hashMapOf<String, Map<String, Long>>()
    val cells = if (atomicPairs) plan.blocks.associateBy { it.position } else emptyMap()
    val consumed = hashSetOf<CivPosition>()
    for (cell in changed) {
        if (!consumed.add(cell.position)) continue
        val companion = if (atomicPairs) civsPairedPosition(cell.position, cell.after)?.let(cells::get)
            ?.takeIf { it.after.substringBefore('[') == cell.after.substringBefore('[') &&
                civsPairedPosition(it.position, it.after) == cell.position } else null
        if (companion != null) {
            consumed += companion.position
            val p = cell.position
            val q = companion.position
            result += CivBuildBatch(CivPosition(minOf(p.x, q.x), minOf(p.y, q.y), minOf(p.z, q.z)),
                CivPosition(maxOf(p.x, q.x), maxOf(p.y, q.y), maxOf(p.z, q.z)))
            cost = null
            continue
        }
        val required = costsByState.getOrPut(cell.after) { CivsMaterials.batchKey(cell.after) }
        val previous = result.lastOrNull()
        if (previous != null && required == cost && cell.position.y == previous.maximum.y &&
            cell.position.z == previous.maximum.z && cell.position.x == previous.maximum.x + 1 &&
            cell.position.x - previous.minimum.x < size) {
            result[result.lastIndex] = previous.copy(maximum = cell.position)
        } else result += CivBuildBatch(cell.position, cell.position)
        cost = required
    }
    return result.ifEmpty { listOf(CivBuildBatch(plan.blocks.first().position, plan.blocks.first().position)) }
}

internal fun civsConstructionBatches(plan: CivPlacementPlan, order: CivConstruction): List<CivBuildBatch> {
    val earth = civsTerraformBatches(plan)
    val street = order.batches?.stairStyle?.let { CivsStreetStairs.batches(plan, it, earth.size) }.orEmpty()
    return earth + street + (if (order.payment != null || order.batches?.atomicPairs == true)
        civsMaterialBatches(plan, requireNotNull(order.batches).size, order.batches.atomicPairs == true)
    else civsBuildBatches(plan, requireNotNull(order.batches).size)).map { batch ->
        // An authored control can be upstairs until its staircase exists. Keep the proven outside entrance.
        if (plan.terrain == null) batch else batch.copy(workplace = plan.terrain.route.lastOrNull() ?: plan.building.entrance)
    }
}

/** Only native two-cell blocks; trapdoors and ordinary bisected-looking states remain single blocks. */
internal fun civsPairedPosition(p: CivPosition, state: String): CivPosition? {
    val material = state.substringBefore('[')
    val properties = state.substringAfter('[', "").substringBefore(']').split(',').mapNotNull {
        val parts = it.split('=', limit = 2)
        if (parts.size == 2) parts[0] to parts[1] else null
    }.toMap()
    if (material.endsWith("_bed")) {
        val direction = when (properties["part"]) { "foot" -> 1; "head" -> -1; else -> return null }
        return when (properties["facing"]) {
            "north" -> p.copy(z = p.z - direction)
            "south" -> p.copy(z = p.z + direction)
            "east" -> p.copy(x = p.x + direction)
            "west" -> p.copy(x = p.x - direction)
            else -> null
        }
    }
    if (!material.endsWith("_door") && material.removePrefix("minecraft:") !in setOf(
            "sunflower", "lilac", "rose_bush", "peony", "tall_grass", "large_fern", "pitcher_plant", "small_dripleaf", "tall_seagrass")) return null
    return when (properties["half"]) {
        "lower", "bottom" -> p.copy(y = p.y + 1)
        "upper", "top" -> p.copy(y = p.y - 1)
        else -> null
    }
}

/** Vanilla obtainability rules, shared by estimates and the final reservation. No creative/OP bypass. */
internal object CivsMaterials {
    fun required(plan: CivPlacementPlan): Map<String, Long> {
        val result = sortedMapOf<String, Long>()
        val costsByState = hashMapOf<String, Map<String, Long>>()
        for (cell in plan.blocks) {
            if (cell.before == cell.after) continue
            costsByState.getOrPut(cell.after) { requirements(cell.after) }
                .forEach { (material, count) -> result.merge(material, count, Math::addExact) }
        }
        return result
    }

    /** Already persisted row indices keep their original grouping when water becomes free. */
    fun batchKey(blockData: String): Map<String, Long> = requirements(blockData, freeWater = false)

    fun unpaid(materials: Map<String, Long>): Map<String, Long> = materials.filterKeys { it != "WATER_BUCKET" }

    fun requirements(blockData: String): Map<String, Long> = requirements(blockData, freeWater = true)

    private fun requirements(blockData: String, freeWater: Boolean): Map<String, Long> {
        val id = blockData.substringBefore('[').removePrefix("minecraft:").uppercase(java.util.Locale.ROOT)
        val states = blockData.substringAfter('[', "").removeSuffix("]").split(',').mapNotNull {
            val pair = it.split('=', limit = 2)
            if (pair.size == 2) pair[0] to pair[1] else null
        }.toMap()
        if (id in setOf("AIR", "CAVE_AIR", "VOID_AIR", "BARRIER", "STRUCTURE_VOID")) return emptyMap()
        if (freeWater && id == "WATER") return emptyMap()
        if ((id.endsWith("_DOOR") || id in TALL_PLANTS) && states["half"] == "upper") return emptyMap()
        if (id.endsWith("_BED") && states["part"] == "head") return emptyMap()
        if (freeWater && id == "WATER_CAULDRON") return mapOf("CAULDRON" to 1L)
        if (id in setOf("WATER_CAULDRON", "LAVA_CAULDRON", "POWDER_SNOW_CAULDRON"))
            return mapOf("CAULDRON" to 1L, id.removeSuffix("_CAULDRON") + "_BUCKET" to 1L)
        val mapped = when {
            id.startsWith("POTTED_") -> return mapOf("FLOWER_POT" to 1L, item(id.removePrefix("POTTED_")) to 1L)
            id.endsWith("_WALL_HANGING_SIGN") -> id.replace("_WALL_HANGING_SIGN", "_HANGING_SIGN")
            id.endsWith("_WALL_SIGN") -> id.replace("_WALL_SIGN", "_SIGN")
            id.endsWith("_WALL_TORCH") -> id.replace("_WALL_TORCH", "_TORCH")
            id == "WALL_TORCH" -> "TORCH"
            id.endsWith("_WALL_HEAD") -> id.replace("_WALL_HEAD", "_HEAD")
            id.endsWith("_WALL_SKULL") -> id.replace("_WALL_SKULL", "_SKULL")
            id.endsWith("_WALL_BANNER") -> id.replace("_WALL_BANNER", "_BANNER")
            else -> ITEM_ALIASES[id] ?: id
        }
        val count = when {
            id.endsWith("_SLAB") && states["type"] == "double" -> 2L
            id == "SNOW" -> states["layers"]?.toLongOrNull() ?: 1L
            id.endsWith("CANDLE") -> states["candles"]?.toLongOrNull() ?: 1L
            id == "SEA_PICKLE" -> states["pickles"]?.toLongOrNull() ?: 1L
            else -> 1L
        }
        val costs = linkedMapOf(item(mapped) to count)
        if (!freeWater && states["waterlogged"] == "true") costs.merge("WATER_BUCKET", 1L, Math::addExact)
        return costs
    }

    private fun item(name: String): String = (Material.getMaterial(name) ?: Material.matchMaterial(name))
        ?.takeIf { it.isItem && !it.isAir }?.name
        ?: throw CivsRejection("unsupported-material", mapOf("material" to name))

    private val TALL_PLANTS = setOf("TALL_GRASS", "LARGE_FERN", "SUNFLOWER", "LILAC", "ROSE_BUSH", "PEONY", "TALL_SEAGRASS", "PITCHER_PLANT")
    private val ITEM_ALIASES = mapOf(
        "FIRE" to "FIRE_CHARGE", "SOUL_FIRE" to "FIRE_CHARGE",
        "WATER" to "WATER_BUCKET", "LAVA" to "LAVA_BUCKET", "FARMLAND" to "DIRT", "DIRT_PATH" to "DIRT",
        "WHEAT" to "WHEAT_SEEDS", "CARROTS" to "CARROT", "POTATOES" to "POTATO", "BEETROOTS" to "BEETROOT_SEEDS",
        "COCOA" to "COCOA_BEANS", "PUMPKIN_STEM" to "PUMPKIN_SEEDS", "ATTACHED_PUMPKIN_STEM" to "PUMPKIN_SEEDS",
        "MELON_STEM" to "MELON_SEEDS", "ATTACHED_MELON_STEM" to "MELON_SEEDS", "SWEET_BERRY_BUSH" to "SWEET_BERRIES",
        "REDSTONE_WIRE" to "REDSTONE", "TRIPWIRE" to "STRING", "BAMBOO_SAPLING" to "BAMBOO",
        "CAVE_VINES" to "GLOW_BERRIES", "CAVE_VINES_PLANT" to "GLOW_BERRIES", "KELP_PLANT" to "KELP",
        "TWISTING_VINES_PLANT" to "TWISTING_VINES", "WEEPING_VINES_PLANT" to "WEEPING_VINES",
    )
}

internal object CivsProduction {
    val forgeOrders = listOf("IRON_SHOVEL", "IRON_AXE", "IRON_PICKAXE", "IRON_HOE", "IRON_NUGGET", "LANTERN")
    const val WHEAT_PER_LOAF = 3L

    /** One full Auto order can refill the public pantry. A single recipe still admits work. */
    fun bakeryCapacity(city: Settlement): Long = if (city.autonomy?.paused == false &&
        city.inventory?.mode == CivStorageMode.PHYSICAL)
        (CivsResidentFood.tavernStock(city) - 1) / CivsProductionOrders.MAX_CYCLES + 1 else 1L

    fun breadInputs(loaves: Long) = mapOf("WHEAT" to Math.multiplyExact(WHEAT_PER_LOAF, loaves))

    fun bakingInputs(city: Settlement, worker: CivWorker, ordered: Long, localWheat: Long, room: Long): Map<String, Long> {
        val available = CivsEquipment.usableCount(worker, "WHEAT") + minOf(localWheat, room)
        // Even a missing observation must recheck the first real recipe at the normal pickup boundary.
        return breadInputs((available / WHEAT_PER_LOAF).coerceIn(1L, minOf(ordered, bakeryCapacity(city))))
    }

    /** Pin one accepted order before either side of the receipt. An observed trip can finish during review. */
    fun bakingBatch(city: Settlement, building: CivBuilding, worker: CivWorker, order: CivProductionOrder?): Long {
        val ordered = order?.takeIf { it.matches(worker) && it.matches(building) && it.material == "BREAD" }
            ?.unitsPerCycle ?: 1L
        val funded = CivsEquipment.usableCount(worker, "WHEAT") / WHEAT_PER_LOAF
        return funded.coerceIn(1L, minOf(ordered, bakeryCapacity(city)))
    }

    fun deliveryInputs(city: Settlement, building: CivBuilding, worker: CivWorker?, bakeryLoaves: Long?): Map<String, Long> {
        if (bakeryLoaves == null) return inputs(building)
        if (building.type != BuildingType.BAKERY || worker?.assignment != building.id ||
            bakeryLoaves !in 1L..bakeryCapacity(city)) throw CivsRejection("invalid-delivery")
        return breadInputs(bakeryLoaves)
    }

    fun options(type: BuildingType): List<String> = when (type) {
        BuildingType.TOWN_HALL -> listOf("BOOK")
        BuildingType.FORESTER -> listOf("OAK_LOG", "SPRUCE_LOG", "BIRCH_LOG", "JUNGLE_LOG", "ACACIA_LOG", "DARK_OAK_LOG")
        BuildingType.QUARRY -> listOf("COBBLESTONE", "STONE", "COBBLED_DEEPSLATE")
        BuildingType.FARM -> listOf("WHEAT", "CARROT", "POTATO")
        BuildingType.SAWMILL -> listOf("OAK_PLANKS", "SPRUCE_PLANKS", "BIRCH_PLANKS", "JUNGLE_PLANKS", "ACACIA_PLANKS", "DARK_OAK_PLANKS")
        BuildingType.BLACKSMITH -> forgeOrders + listOf("BUCKET", "SHEARS")
        BuildingType.SMELTERY -> listOf("CHARCOAL", "STONE", "IRON_INGOT", "GLASS")
        BuildingType.CRUSHER -> listOf("GRAVEL", "SAND")
        BuildingType.STONEMASON -> listOf("STONE_BRICKS", "STONE_BRICK_SLAB", "STONE_BRICK_STAIRS", "GLASS_PANE")
        BuildingType.LIBRARY -> listOf("WRITABLE_BOOK")
        BuildingType.BAKERY -> listOf("BREAD")
        else -> emptyList()
    }

    fun options(city: Settlement, building: CivBuilding): List<String> = options(building.type).filter { material -> when (material) {
        "IRON_INGOT", "IRON_NUGGET", "LANTERN" -> CivsResearch.has(city, CivResearchId.METALLURGY)
        "GLASS", "GLASS_PANE" -> CivsResearch.has(city, CivResearchId.GLASSWORK)
        "SAND" -> building.level >= 2 && CivsResearch.has(city, CivResearchId.MATERIALS)
        "BUCKET", "SHEARS" -> CivsResearch.has(city, CivResearchId.ENGINEERING)
        else -> true
    } }

    fun amount(building: CivBuilding): Long = amount(building.type, material(building)) ?: CivsRules.deliveryAmount(building)

    fun amount(type: BuildingType, material: String?): Long? = if (type == BuildingType.SMELTERY) 8
        else if (type == BuildingType.CRUSHER) 1 else when (material) {
        "BOOK", "WRITABLE_BOOK", "IRON_SHOVEL", "IRON_AXE", "IRON_PICKAXE", "IRON_HOE", "BREAD", "BUCKET", "SHEARS", "LANTERN" -> 1L
        "OAK_PLANKS", "SPRUCE_PLANKS", "BIRCH_PLANKS", "JUNGLE_PLANKS", "ACACIA_PLANKS", "DARK_OAK_PLANKS",
        "STONE_BRICKS", "STONE_BRICK_STAIRS" -> 4L
        "STONE_BRICK_SLAB" -> 6L
        "IRON_NUGGET" -> 9L
        "GLASS_PANE" -> 16L
        else -> null
    }

    fun inputs(city: Settlement, building: CivBuilding): Map<String, Long> =
        if (building.type == BuildingType.UNIVERSITY) CivsResearch.inputs(city, building) else inputs(building)

    fun inputs(building: CivBuilding): Map<String, Long> = inputs(building.type, material(building))

    fun inputs(type: BuildingType, material: String?): Map<String, Long> = if (type == BuildingType.SMELTERY) when (material) {
        "CHARCOAL" -> mapOf("OAK_LOG" to 8L, "OAK_PLANKS" to 6L)
        "STONE" -> mapOf("COBBLESTONE" to 8L, "CHARCOAL" to 1L)
        "IRON_INGOT" -> mapOf("RAW_IRON" to 8L, "CHARCOAL" to 1L)
        "GLASS" -> mapOf("SAND" to 8L, "CHARCOAL" to 1L)
        else -> emptyMap()
    } else if (type == BuildingType.CRUSHER) when (material) {
        "GRAVEL" -> mapOf("COBBLESTONE" to 2L)
        "SAND" -> mapOf("GRAVEL" to 2L)
        else -> emptyMap()
    } else when (material) {
        "BOOK" -> mapOf("PAPER" to 3L, "LEATHER" to 1L)
        "WRITABLE_BOOK" -> mapOf("BOOK" to 1L, "FEATHER" to 1L, "INK_SAC" to 1L)
        "BREAD" -> breadInputs(1L)
        "OAK_PLANKS", "SPRUCE_PLANKS", "BIRCH_PLANKS", "JUNGLE_PLANKS", "ACACIA_PLANKS", "DARK_OAK_PLANKS" ->
            mapOf(material.removeSuffix("_PLANKS") + "_LOG" to 1L)
        "STONE_BRICKS" -> mapOf("STONE" to 4L)
        "STONE_BRICK_SLAB" -> mapOf("STONE_BRICKS" to 3L)
        "STONE_BRICK_STAIRS" -> mapOf("STONE_BRICKS" to 6L)
        "GLASS_PANE" -> mapOf("GLASS" to 6L)
        "IRON_NUGGET" -> mapOf("IRON_INGOT" to 1L)
        "LANTERN" -> mapOf("IRON_NUGGET" to 8L, "TORCH" to 1L)
        "IRON_SHOVEL" -> mapOf("IRON_INGOT" to 1L, "STICK" to 2L)
        "IRON_AXE", "IRON_PICKAXE" -> mapOf("IRON_INGOT" to 3L, "STICK" to 2L)
        "IRON_HOE" -> mapOf("IRON_INGOT" to 2L, "STICK" to 2L)
        "BUCKET" -> mapOf("IRON_INGOT" to 3L)
        "SHEARS" -> mapOf("IRON_INGOT" to 2L)
        else -> emptyMap()
    }

    fun material(building: CivBuilding): String? = options(building.type).let { choices ->
        building.production?.takeIf { it in choices } ?: choices.firstOrNull()
    }
}
