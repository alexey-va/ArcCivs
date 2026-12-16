package ru.arc.civs

import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import java.util.Base64

/** UI command only; durable receipts always name an ordinary player storage slot. */
internal const val CIVS_RESIDENT_CURSOR_SLOT = -1

/** Plain stacks keep the small legacy representation; custom components retain native bytes. */
data class CivResidentItem(val material: String, val amount: Int, val data: String? = null) {
    fun validated(): CivResidentItem = apply {
        require(validMaterial(material) && amount in 1..MAX_AMOUNT)
        data?.let { require(it.length <= 32_768 && Base64.getDecoder().decode(it).size <= 24_576) }
    }

    internal fun validatedConstruction(): CivResidentItem = apply {
        require(validMaterial(material) && amount in 1..99)
        data?.let { require(it.length <= CivsStore.MAX_INVENTORY_TRANSACTION_BYTES && Base64.getDecoder().decode(it).isNotEmpty()) }
    }

    fun stack(): ItemStack = decode(false)
    internal fun constructionStack(): ItemStack = decode(true)

    private fun decode(construction: Boolean): ItemStack {
        if (construction) validatedConstruction() else validated()
        val type = Material.getMaterial(material)?.takeIf { it.isItem && !it.isAir }
            ?: throw CivsRejection("unsupported-material", mapOf("material" to material))
        val item = data?.let { ItemStack.deserializeBytes(Base64.getDecoder().decode(it)) } ?: ItemStack(type)
        require(item.type == type && amount <= item.maxStackSize)
        return item.also { it.amount = amount }
    }

    companion object {
        internal const val MAX_AMOUNT = 64

        private fun validMaterial(value: String): Boolean {
            if (value.length !in 1..64 || value[0] !in 'A'..'Z') return false
            for (i in 1 until value.length) {
                val c = value[i]
                if (c !in 'A'..'Z' && c !in '0'..'9' && c != '_') return false
            }
            return true
        }

        fun of(item: ItemStack?): CivResidentItem? = encode(item, false)
        internal fun ofConstruction(item: ItemStack?): CivResidentItem? = encode(item, true)

        private fun encode(item: ItemStack?, construction: Boolean): CivResidentItem? {
            if (item == null || item.type.isAir || item.amount <= 0) return null
            require(item.amount <= item.maxStackSize)
            val data = if (item.isSimilar(ItemStack(item.type))) null else
                Base64.getEncoder().encodeToString(item.clone().also { it.amount = 1 }.serializeAsBytes())
            return CivResidentItem(item.type.name, item.amount, data).let { if (construction) it.validatedConstruction() else it.validated() }
        }
    }
}

internal object CivsEquipment {
    const val SLOTS = 33
    // Only legacy cargo migration can extend a bag; normal pickups keep their original capacity.
    const val MAX_SLOTS = SLOTS + 64
    const val BAG = 6

    fun slots(worker: CivWorker): List<CivResidentItem?> = worker.items ?: MutableList<CivResidentItem?>(SLOTS) { null }.also { slots ->
        worker.inventory.orEmpty().forEach { (material, amount) ->
            val item = CivResidentItem(material, amount.toInt())
            val gear = armorSlot(material) ?: if (material != "BREAD" && slots[4] == null) 4 else null
            val slot = gear ?: (BAG until SLOTS).first { slots[it] == null }
            slots[slot] = item
        }
    }

    fun hasAxe(worker: CivWorker): Boolean = slots(worker)[4]?.material?.endsWith("_AXE") == true

    fun armorSlot(material: String): Int? = when {
        material.endsWith("_HELMET") || material in setOf("CARVED_PUMPKIN", "PLAYER_HEAD", "TURTLE_HELMET") -> 0
        material.endsWith("_CHESTPLATE") || material == "ELYTRA" -> 1
        material.endsWith("_LEGGINGS") -> 2
        material.endsWith("_BOOTS") -> 3
        else -> null
    }

    fun materials(worker: CivWorker): Map<String, Long> = slots(worker).filterNotNull()
        .groupingBy(CivResidentItem::material).fold(0L) { count, item -> count + item.amount }

    fun replace(worker: CivWorker, slots: List<CivResidentItem?>): CivWorker {
        validate(slots)
        worker.cargo?.takeIf { it.inventoryBacked }?.let { cargo ->
            if (slots.filterNotNull().filter { it.material == cargo.material && it.data == null }.sumOf(CivResidentItem::amount) < cargo.amount)
                throw CivsRejection("resident-item-reserved")
        }
        return worker.copy(inventory = null, items = slots.take(maxOf(SLOTS, slots.indexOfLast { it != null } + 1)))
    }

    fun plainCount(worker: CivWorker, material: String): Int = plainCount(worker, material, 0)

    fun plainBagCount(worker: CivWorker, material: String): Int = plainCount(worker, material, BAG)

    private fun plainCount(worker: CivWorker, material: String, from: Int): Int {
        val items = slots(worker)
        var count = 0
        for (index in from until items.size) {
            val item = items[index] ?: continue
            if (item.material == material && item.data == null) count += item.amount
        }
        return count
    }

    fun usableCount(worker: CivWorker, material: String): Int = plainCount(worker, material) -
        (worker.cargo?.takeIf { it.inventoryBacked && it.material == material }?.amount?.toInt() ?: 0)

    /** A native Item can be picked up only when its whole stack fits in the ordinary bag. */
    internal fun canCollectGround(slots: List<CivResidentItem?>, stack: ItemStack): Boolean {
        val maximum = minOf(stack.maxStackSize, CivResidentItem.MAX_AMOUNT)
        if (stack.amount !in 1..maximum) return false
        val item = CivResidentItem.of(stack) ?: return false
        var remaining = item.amount
        for (slot in BAG until SLOTS) {
            remaining -= groundRoom(slots[slot], item, maximum)
            if (remaining <= 0) return true
        }
        return false
    }

    /** Ground belongings go into bag slots only; finding gear never changes the resident's equipment. */
    internal fun collectGround(worker: CivWorker, item: CivResidentItem): Pair<CivWorker, Int> {
        val slots = slots(worker).toMutableList()
        val maximum = minOf(item.stack().maxStackSize, CivResidentItem.MAX_AMOUNT)
        var remaining = item.amount
        for (empty in listOf(false, true)) for (slot in BAG until SLOTS) {
            val before = slots[slot]
            if (remaining == 0 || (before == null) != empty) continue
            val moved = minOf(remaining, groundRoom(before, item, maximum))
            if (moved <= 0) continue
            slots[slot] = item.copy(amount = (before?.amount ?: 0) + moved)
            remaining -= moved
        }
        val moved = item.amount - remaining
        return (if (moved == 0) worker else replace(worker, slots).copy(hasCollectedItems = true)) to moved
    }

    private fun groundRoom(before: CivResidentItem?, item: CivResidentItem, maximum: Int): Int = when {
        before == null -> maximum
        before.material == item.material && before.data == item.data -> (maximum - before.amount).coerceAtLeast(0)
        else -> 0
    }

    /** Equipment, food, work inputs and any shipment remain personal; only spare bag contents can go home. */
    internal fun homeSurplus(worker: CivWorker, reserve: Map<String, Long>): Map<Int, Int> {
        val remaining = reserve.toMutableMap()
        worker.cargo?.let { remaining.merge(it.material, it.amount, Math::addExact) }
        return buildMap {
            slots(worker).forEachIndexed { slot, item ->
                if (slot < BAG || item == null) return@forEachIndexed
                val material = Material.valueOf(item.material)
                if (material.maxDurability > 0 || armorSlot(item.material) != null || item.material == "SHIELD") return@forEachIndexed
                val keep = if (item.data == null) minOf(item.amount.toLong(), remaining[item.material] ?: 0L).toInt() else 0
                if (keep > 0) remaining[item.material] = remaining.getValue(item.material) - keep
                if (item.amount > keep) put(slot, item.amount - keep)
            }
        }
    }

    fun inputsReady(worker: CivWorker, inputs: Map<String, Long>, stock: Map<String, Long>): Boolean =
        storageInputs(worker, inputs).all { (material, count) -> (stock[material] ?: 0L) >= count }

    fun available(worker: CivWorker, stock: Map<String, Long>): Map<String, Long> = stock.toMutableMap().also { total ->
        slots(worker).filterNotNull().filter { it.data == null }.map(CivResidentItem::material).distinct().forEach {
            total.merge(it, usableCount(worker, it).toLong(), Long::plus)
        }
    }

    /** Carried plain supplies are consumed first; native storage owns only the remainder. */
    fun storageInputs(worker: CivWorker, inputs: Map<String, Long>): Map<String, Long> = inputs.mapValues { (material, count) ->
        (count - usableCount(worker, material)).coerceAtLeast(0)
    }.filterValues { it > 0 }

    fun consumeInputs(worker: CivWorker, inputs: Map<String, Long>): CivWorker = inputs.entries.fold(worker) { current, (material, count) ->
        val carried = minOf(count, usableCount(current, material).toLong()).toInt()
        if (carried == 0) current else consume(current, material, carried)
    }

    /** A native stripping use costs one durability, with the ordinary Unbreaking roll.
     * The returned equipment is committed with the same receipt as the paid log and output. */
    fun strippedWithAxe(worker: CivWorker): List<CivResidentItem?> {
        val items = slots(worker).toMutableList()
        val axe = items[4]?.stack()?.takeIf { it.type.name.endsWith("_AXE") }
            ?: throw CivsRejection("resident-tool-missing")
        val meta = axe.itemMeta as? org.bukkit.inventory.meta.Damageable
            ?: throw CivsRejection("resident-tool-missing")
        if (meta.isUnbreakable) return items
        val unbreaking = axe.getEnchantmentLevel(org.bukkit.enchantments.Enchantment.UNBREAKING).coerceAtLeast(0)
        if (java.util.concurrent.ThreadLocalRandom.current().nextLong(unbreaking.toLong() + 1) == 0L) {
            meta.damage += 1
            items[4] = if (meta.damage >= axe.type.maxDurability.toInt()) null else {
                axe.itemMeta = meta
                CivResidentItem.of(axe)
            }
        }
        return items
    }

    fun supplyRoom(worker: CivWorker, material: Material): Int = supplyRoom(slots(worker), material)

    fun supplyRoom(items: List<CivResidentItem?>, material: Material): Int {
        val maximum = material.maxStackSize
        var room = 0
        for (index in BAG until minOf(SLOTS, items.size)) {
            val item = items[index]
            if (item == null) room += maximum
            else if (item.material == material.name && item.data == null) room += maximum - item.amount
        }
        return room
    }

    /** Plan a complete storage pickup; a full bag leaves the original equipment untouched. */
    fun collectSupplies(worker: CivWorker, supplies: Map<String, Long>): CivWorker {
        val items = slots(worker).toMutableList()
        supplies.forEach { (material, amount) ->
            val maximum = Material.valueOf(material).maxStackSize
            require(amount in 1..((SLOTS - BAG) * 64).toLong())
            if (insert(items, CivResidentItem(material, amount.toInt()), amount.toInt(), maximum) != amount.toInt())
                throw CivsRejection("resident-inventory-full")
        }
        return replace(worker, items)
    }

    /** Preserve every pre-upgrade shipment, even when its former separate cargo exceeded bag space. */
    fun materializeLegacyCargo(worker: CivWorker, cargo: CivCargo): CivWorker {
        val items = slots(worker).toMutableList()
        val maximum = Material.valueOf(cargo.material).maxStackSize
        var remaining = cargo.amount.toInt()
        remaining -= insert(items, CivResidentItem(cargo.material, 1), remaining, maximum)
        while (remaining > 0) {
            require(items.size < MAX_SLOTS)
            val amount = minOf(remaining, maximum)
            items += CivResidentItem(cargo.material, amount)
            remaining -= amount
        }
        return replace(worker, items).copy(cargo = cargo.copy(inventoryBacked = true))
    }

    fun giveRequestedSupply(worker: CivWorker, player: Player, material: Material, amount: Long): Pair<CivWorker, List<CivNativePlayerSlot>> {
        require(amount in 1..material.maxStackSize.toLong())
        return giveRequestedSupplies(worker, player, mapOf(material.name to amount)).also { (_, changes) ->
            if (changes.isEmpty()) throw CivsRejection(if (supplyRoom(worker, material) == 0) "resident-inventory-full" else "resident-item-missing")
        }
    }

    fun giveRequestedSupplies(worker: CivWorker, player: Player, required: Map<String, Long>): Pair<CivWorker, List<CivNativePlayerSlot>> {
        require(required.values.all { it > 0 })
        val items = slots(worker).toMutableList()
        val changes = mutableListOf<CivNativePlayerSlot>()
        val remaining = required.toMutableMap()
        for (slot in 0..35) {
            val native = player.inventory.getItem(slot)?.takeIf {
                (remaining[it.type.name] ?: 0L) > 0 && it.amount > 0 && it.isSimilar(ItemStack(it.type))
            } ?: continue
            val before = requireNotNull(CivResidentItem.of(native))
            val needed = remaining.getValue(before.material)
            val moved = insert(items, before, minOf(needed, before.amount.toLong()).toInt(), native.maxStackSize)
            if (moved == 0) continue
            changes += CivNativePlayerSlot(slot, before, before.copy(amount = before.amount - moved).takeIf { it.amount > 0 })
            remaining[before.material] = needed - moved
        }
        return (if (changes.isEmpty()) worker else replace(worker, items)) to changes
    }

    /** Explicit creative/admin issuance still fits actual resident slots. */
    fun grantSupplies(worker: CivWorker, required: Map<String, Long>): Pair<CivWorker, Map<String, Long>> {
        val items = slots(worker).toMutableList()
        val moved = required.toSortedMap().mapValues { (material, count) ->
            require(count > 0)
            val maximum = Material.valueOf(material).maxStackSize
            insert(items, CivResidentItem(material, 1), count.coerceAtMost((SLOTS * 64).toLong()).toInt(), maximum).toLong()
        }.filterValues { it > 0 }
        return (if (moved.isEmpty()) worker else replace(worker, items)) to moved
    }

    fun requestedTool(city: Settlement, worker: CivWorker): Material? {
        val building = worker.assignment?.let(city::building)?.takeIf { it.phase == BuildingPhase.ACTIVE } ?: return null
        val type = CivsRules.effectiveWorkType(city, building)
        if (type !in CivsWorksites.TYPES) return null
        val material = Material.valueOf(requireNotNull(CivsResidents.tool(type)))
        val suffix = material.name.substringAfter('_')
        return material.takeUnless { slots(worker)[4]?.material?.endsWith("_$suffix") == true }
    }

    /** Lowest native tier, then enchantments, remaining durability and stable player slot order. */
    fun cheapestTool(player: Player, requested: Material): Int? {
        val suffix = requested.name.substringAfter('_')
        val tiers = listOf("WOODEN", "GOLDEN", "STONE", "COPPER", "IRON", "DIAMOND", "NETHERITE")
        return (0..35).filter { index -> player.inventory.getItem(index)?.let {
            it.amount > 0 && it.type.name.substringAfter('_') == suffix && it.type.name.substringBefore('_') in tiers
        } == true }.minWithOrNull(compareBy<Int>(
            { tiers.indexOf(player.inventory.getItem(it)!!.type.name.substringBefore('_')) },
            { player.inventory.getItem(it)!!.enchantments.values.sum() + if (player.inventory.getItem(it)!!.itemMeta.isUnbreakable) 1000 else 0 },
            { index -> player.inventory.getItem(index)!!.let { it.type.maxDurability.toInt() - ((it.itemMeta as? org.bukkit.inventory.meta.Damageable)?.damage ?: 0) } },
            { it }))
    }

    fun canEquipRequestedTool(worker: CivWorker): Boolean = slots(worker).let { slots ->
        slots[4] == null || (BAG until SLOTS).any { slots[it] == null }
    }

    fun giveRequestedTool(worker: CivWorker, player: Player, requested: Material): Pair<CivWorker, List<CivNativePlayerSlot>> {
        val index = cheapestTool(player, requested) ?: throw CivsRejection("resident-item-missing")
        val before = requireNotNull(CivResidentItem.of(player.inventory.getItem(index)))
        return equipRequestedTool(worker, before.copy(amount = 1)) to listOf(CivNativePlayerSlot(index, before,
            before.copy(amount = before.amount - 1).takeIf { it.amount > 0 }))
    }

    fun equipRequestedTool(worker: CivWorker, item: CivResidentItem): CivWorker {
        require(item.amount == 1)
        val items = slots(worker).toMutableList()
        items[4]?.let { previous ->
            val free = (BAG until SLOTS).firstOrNull { items[it] == null } ?: throw CivsRejection("resident-inventory-full")
            items[free] = previous
        }
        items[4] = item
        return replace(worker, items)
    }

    fun supply(worker: CivWorker, material: String, returning: Boolean): CivWorker {
        if (returning) return consume(worker, material, 1)
        val slots = slots(worker).toMutableList()
        if (insert(slots, CivResidentItem(material, 1), 1, if (material == "BREAD") 16 else 1) == 0)
            throw CivsRejection("resident-inventory-full")
        return replace(worker, slots)
    }

    /** Plans only touched player slots; the resident's saved slots are already the city-owned state. */
    fun transfer(worker: CivWorker, player: Player, npcSlot: Int?, playerSlot: Int?, click: ClickType): Pair<CivWorker, List<CivNativePlayerSlot>> {
        require(npcSlot != null || playerSlot != null)
        require(click in setOf(ClickType.LEFT, ClickType.RIGHT, ClickType.SHIFT_LEFT, ClickType.SHIFT_RIGHT))
        val slots = slots(worker).toMutableList()
        val changes = mutableListOf<CivNativePlayerSlot>()
        if (playerSlot != null) {
            require(playerSlot in 0..35)
            val native = player.inventory.getItem(playerSlot)
            val item = CivResidentItem.of(native) ?: throw CivsRejection("resident-item-missing")
            val amount = if (click == ClickType.RIGHT) 1 else item.amount
            val moved = if (npcSlot == null) insert(slots, item, amount, requireNotNull(native).maxStackSize) else {
                require(npcSlot in 0 until SLOTS)
                val previous = slots[npcSlot]
                if (npcSlot < 4 && armorSlot(item.material) != npcSlot || previous != null &&
                    (previous.material != item.material || previous.data != item.data)) throw CivsRejection("resident-slot-occupied")
                val maximum = if (npcSlot < BAG) 1 else requireNotNull(native).maxStackSize
                minOf(amount, maximum - (previous?.amount ?: 0)).coerceAtLeast(0).also { moved ->
                    if (moved > 0) slots[npcSlot] = item.copy(amount = (previous?.amount ?: 0) + moved)
                }
            }
            if (moved == 0) throw CivsRejection("resident-inventory-full")
            changes += CivNativePlayerSlot(playerSlot, item, item.copy(amount = item.amount - moved).takeIf { it.amount > 0 })
        } else {
            val index = requireNotNull(npcSlot)
            require(index in slots.indices)
            val item = slots[index] ?: throw CivsRejection("resident-item-missing")
            val requested = minOf(if (click == ClickType.RIGHT) 1 else item.amount,
                if (item.data == null) usableCount(worker, item.material) else item.amount)
            if (requested <= 0) throw CivsRejection("resident-item-reserved")
            var remaining = requested
            val source = item.stack()
            val maximum = source.maxStackSize
            // Merge exact native payloads first, then fill empty player storage cells.
            for (empty in listOf(false, true)) for (slot in 0..35) {
                if (remaining == 0) break
                val native = player.inventory.getItem(slot)?.takeUnless { it.type.isAir || it.amount <= 0 }
                if ((native == null) != empty || native != null &&
                    (native.amount >= maximum || !native.isSimilar(source))) continue
                val before = CivResidentItem.of(native)
                if ((before == null) != empty || before != null && (before.material != item.material || before.data != item.data)) continue
                val moved = minOf(remaining, maximum - (before?.amount ?: 0))
                if (moved <= 0) continue
                changes += CivNativePlayerSlot(slot, before, item.copy(amount = (before?.amount ?: 0) + moved))
                remaining -= moved
            }
            val moved = requested - remaining
            if (moved == 0) throw CivsRejection("storage-full")
            slots[index] = item.copy(amount = item.amount - moved).takeIf { it.amount > 0 }
        }
        return replace(worker, slots) to changes
    }

    private fun insert(slots: MutableList<CivResidentItem?>, item: CivResidentItem, amount: Int, maximum: Int): Int {
        var remaining = amount
        val gear = armorSlot(item.material) ?: if (maximum == 1) { if (item.material == "SHIELD") 5 else 4 } else null
        if (gear != null && slots[gear] == null) {
            slots[gear] = item.copy(amount = 1)
            remaining--
        }
        for (empty in listOf(false, true)) for (slot in BAG until SLOTS) {
            if (remaining == 0) break
            val before = slots[slot]
            if ((before == null) != empty || before != null && (before.material != item.material || before.data != item.data)) continue
            val moved = minOf(remaining, maximum - (before?.amount ?: 0))
            if (moved <= 0) continue
            slots[slot] = item.copy(amount = (before?.amount ?: 0) + moved)
            remaining -= moved
        }
        return amount - remaining
    }

    fun validate(slots: List<CivResidentItem?>) {
        require(slots.size in SLOTS..MAX_SLOTS)
        slots.forEachIndexed { index, item ->
            item?.validated()
            if (index < 4 && item != null) require(armorSlot(item.material) == index && item.amount == 1)
            if (index in 4..5 && item != null) require(item.amount == 1)
        }
    }

    fun consume(worker: CivWorker, material: String, amount: Int): CivWorker {
        require(amount > 0)
        if (amount > usableCount(worker, material)) throw CivsRejection(
            if (amount <= plainCount(worker, material)) "resident-item-reserved" else "resident-item-missing")
        val slots = slots(worker).toMutableList()
        var remaining = amount
        for (index in slots.indices) {
            val item = slots[index]?.takeIf { it.material == material && it.data == null } ?: continue
            val used = minOf(item.amount, remaining)
            slots[index] = if (used == item.amount) null else item.copy(amount = item.amount - used)
            remaining -= used
            if (remaining == 0) break
        }
        if (remaining > 0) throw CivsRejection("resident-item-missing")
        return replace(worker, slots)
    }
}
