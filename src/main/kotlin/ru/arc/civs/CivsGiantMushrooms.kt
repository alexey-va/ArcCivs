package ru.arc.civs

import org.bukkit.Material
import org.bukkit.block.data.BlockData
import kotlin.math.abs

/** A whole vanilla mushroom reconstructed from a completed cut and loaded, exact before-images. */
internal class CivMushroomHarvest(
    val cells: List<CivVegetationCell>, val witnesses: List<CivVegetationCell>,
) {
    val chunks = (cells + witnesses).mapTo(hashSetOf()) { it.position.x shr 4 to (it.position.z shr 4) }

    // Leave the cap centre and the top of the stem together until the final slice.
    fun batchSize(cursor: Int): Int = (cells.size - cursor).let { if (it < 2 * SLICE) it else SLICE }

    companion object { const val SLICE = 8 }
}

internal fun civsMushroomCut(cell: CivPlanBlock): Boolean =
    mushroomType(cell.before) != null && mushroomType(cell.after) == null

private fun mushroomType(state: String): Material? = if ("mushroom" !in state) null else when (state.substringBefore('[')) {
    "minecraft:mushroom_stem" -> Material.MUSHROOM_STEM
    "minecraft:red_mushroom_block" -> Material.RED_MUSHROOM_BLOCK
    "minecraft:brown_mushroom_block" -> Material.BROWN_MUSHROOM_BLOCK
    else -> null
}

// The skirt of a red cap is an open ring at each of three heights. A brown cap is one flat disc.
// Fixed offsets, never a flood through neighbouring caps. Leave the centre until last.
private val redCap = buildList {
    for (dy in -3..-1) for (dx in -2..2) for (dz in -2..2)
        if ((abs(dx) == 2) != (abs(dz) == 2)) add(CivPosition(dx, dy, dz))
    for (dx in -1..1) for (dz in -1..1) if (dx != 0 || dz != 0) add(CivPosition(dx, 0, dz))
    add(CivPosition(0, 0, 0))
}
private val brownCap = buildList {
    for (dx in -3..3) for (dz in -3..3)
        if ((dx != 0 || dz != 0) && (abs(dx) < 3 || abs(dz) < 3)) add(CivPosition(dx, 0, dz))
    add(CivPosition(0, 0, 0))
}

internal fun civsMushroomHarvests(city: Settlement, plans: List<CivPlacementPlan>,
    snapshot: (CivPosition) -> BlockData?, allowed: (CivPosition) -> Boolean): List<CivMushroomHarvest> {
    val completed = city.buildings.filter { it.phase == BuildingPhase.ACTIVE }
        .associate { CivsWarehouseRefit.retainedPlanId(it) to it.id }
    val cuts = linkedMapOf<CivPosition, CivPlanBlock>()
    val authored = hashSetOf<CivPosition>()
    for (plan in plans) {
        if (completed[plan.id] != plan.building.id || plan.cityId != city.id || plan.worldId != city.worldId) continue
        // The schematic can replace AIR from an earlier terrain cut at the same position.
        for (cell in plan.terrain?.blocks.orEmpty().asSequence() + plan.blocks.asSequence()) {
            val p = cell.position
            if (mushroomType(cell.after) != null) authored += p
            else if (mushroomType(cell.before) != null) cuts[p] = cell
            else cuts[p]?.let { if (it.after == cell.before) cuts[p] = it.copy(after = cell.after) }
            if (cuts.size + authored.size > CivsVillageVegetation.MAXIMUM_CELLS) return emptyList()
        }
    }
    if (cuts.isEmpty()) return emptyList()
    val result = mutableListOf<CivMushroomHarvest>()
    val examined = hashSetOf<CivPosition>()
    val claimed = hashSetOf<CivPosition>()
    var reads = CivsVillageVegetation.MAXIMUM_CELLS
    fun sample(p: CivPosition): BlockData? = if (--reads < 0 || p in authored || p in claimed) null else snapshot(p)
    fun original(p: CivPosition): Material? = cuts[p]?.let { mushroomType(it.before) } ?: sample(p)?.material

    fun inspect(top: CivPosition, cap: Material) {
        if (top in examined || original(top) != cap) return
        examined += top
        if (original(top.copy(y = top.y - 1)) != Material.MUSHROOM_STEM) return
        val cells = mutableListOf<CivVegetationCell>()
        val witnesses = mutableListOf<CivVegetationCell>()
        var removed = 0
        fun part(p: CivPosition, expected: Material): Boolean {
            val actual = sample(p) ?: return false
            val observation = CivVegetationCell(p, actual.asString, log = false, leaf = false)
            val cut = cuts[p]
            if (cut != null) {
                if (mushroomType(cut.before) != expected || cut.after != observation.before) return false
                witnesses += observation
            } else {
                if (!allowed(p)) return false
                if (actual.material == expected) cells += observation
                else if (actual.material.isAir && cells.isEmpty()) {
                    removed++
                    witnesses += observation
                } else return false
            }
            return true
        }
        val offsets = if (cap == Material.RED_MUSHROOM_BLOCK) redCap else brownCap
        for (i in 0 until offsets.lastIndex) {
            val d = offsets[i]
            if (!part(CivPosition(top.x + d.x, top.y + d.y, top.z + d.z), cap)) return
        }
        var height = 0
        while (height <= 12) {
            val below = top.copy(y = top.y - height - 1)
            val material = original(below) ?: return
            if (material != Material.MUSHROOM_STEM && !material.isAir) break
            height++
        }
        if (height !in 4..6 && height != 8 && height != 10 && height != 12) return
        val soil = top.copy(y = top.y - height - 1)
        val ground = sample(soil) ?: return
        if (ground.material !in CivsTerrainPolicy.AUTONOMOUS_SOIL) return
        for (dy in height downTo 1)
            if (!part(top.copy(y = top.y - dy), Material.MUSHROOM_STEM)) return
        if (!part(top, cap) || cells.isEmpty()) return
        // After a restart only a prefix of our exact, fixed-size slices may be absent.
        if (removed != 0 && (removed % CivMushroomHarvest.SLICE != 0 || cells.size < CivMushroomHarvest.SLICE)) return
        // Keep one verified cut and the rooted soil at the two ends for cheap rechecks between slices.
        val proof = witnesses.indexOfFirst { it.position in cuts }
        if (proof < 0) return
        if (proof != 0) witnesses.add(0, witnesses.removeAt(proof))
        witnesses += CivVegetationCell(soil, ground.asString, log = false, leaf = false)
        claimed += cells.map { it.position }
        claimed += witnesses.map { it.position }
        result += CivMushroomHarvest(cells, witnesses)
    }

    for ((p, cut) in cuts) {
        if (reads <= 0) break
        if (p in claimed || p in authored) continue
        val material = mushroomType(cut.before) ?: continue
        if (material == Material.MUSHROOM_STEM) {
            for (dy in 1..12) {
                val top = p.copy(y = p.y + dy)
                val cap = original(top) ?: break
                if (citizenMushroomCap(cap)) inspect(top, cap)
                if (cap != Material.MUSHROOM_STEM) break
            }
        } else {
            for (d in if (material == Material.RED_MUSHROOM_BLOCK) redCap else brownCap) {
                if (p in claimed || reads <= 0) break
                inspect(CivPosition(p.x - d.x, p.y - d.y, p.z - d.z), material)
            }
        }
    }
    return result
}
