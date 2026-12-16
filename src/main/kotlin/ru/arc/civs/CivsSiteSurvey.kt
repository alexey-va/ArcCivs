package ru.arc.civs

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import org.bukkit.HeightMap
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Tag
import ru.arc.civs.CivsTerrainPolicy.naturalTerraform
import ru.arc.civs.CivsTerrainPolicy.fullTerraformSupport
import ru.arc.civs.CivsTerrainPolicy.MAXIMUM_TREE_READS

/** A full survey visits every column once, X first. Its coordinates are implicit in the rectangle. */
private class SurfaceRaster(private val minX: Int, private val minZ: Int, private val width: Int, private val depth: Int) :
    AbstractMap<Long, CivTerrainSurfaceColumn>() {
    private val cells = ArrayList<CivTerrainSurfaceColumn>(width * depth)
    override val values: Collection<CivTerrainSurfaceColumn> = java.util.Collections.unmodifiableList(cells)

    fun append(column: CivTerrainSurfaceColumn) { cells += column }

    private fun keyAt(index: Int) = civsTerrainKey(minX + index % width, minZ + index / width)

    fun copyColumns() = Long2ObjectOpenHashMap<CivTerrainSurfaceColumn>(cells.size).also { target ->
        for (index in cells.indices) target.put(keyAt(index), cells[index])
    }

    override fun get(key: Long): CivTerrainSurfaceColumn? {
        val x = (key shr 32) - minX
        val z = key.toInt().toLong() - minZ
        if (x !in 0L until width.toLong() || z !in 0L until depth.toLong()) return null
        return cells[z.toInt() * width + x.toInt()]
    }

    override fun containsKey(key: Long): Boolean = get(key) != null
    override val entries: Set<Map.Entry<Long, CivTerrainSurfaceColumn>> = object : AbstractSet<Map.Entry<Long, CivTerrainSurfaceColumn>>() {
        override val size get() = cells.size
        override fun iterator(): Iterator<Map.Entry<Long, CivTerrainSurfaceColumn>> = cells.indices.asSequence().map { index ->
            java.util.AbstractMap.SimpleImmutableEntry(keyAt(index), cells[index])
        }.iterator()
    }
}

/** Preserve primitive traversal when the detached route search takes its private copy. */
internal fun CivTerrainSurface.copyColumns() = when (val source = columns) {
    is SurfaceRaster -> source.copyColumns()
    else -> Long2ObjectOpenHashMap(source)
}

/** Captures settlement surface columns, including any explicitly requested water-depth probes. */
internal class AutonomousHeightField(access: CivsWorld, private val citySnapshot: Settlement, envelope: CivBuilding,
    private val previous: CivBuilding?, waterColumns: Set<Long>,
    private val prospective: Boolean = false, private val requested: List<CivPosition>? = null,
    private val localFootprint: Boolean = false, markWaterTop: Boolean = false) :
    CivsWorldScan<CivTerrainSurface>(access, citySnapshot.id, citySnapshot.owner, citySnapshot.worldId, envelope) {
    private val shore = requested != null && !prospective
    // A thawed gate apron can extend past the old wall depth mask. Retain the
    // observed material in the existing survey, without another downward probe.
    private val markWaterTop = markWaterTop || requested == null && !localFootprint &&
        !prospective && citySnapshot.autonomy?.plan?.grid != null
    private val radius = citySnapshot.radius.coerceIn(0, 127)
    private val width = if (localFootprint) building.bounds.max.x - building.bounds.min.x + 1 else radius * 2 + 1
    private val depth = if (localFootprint) building.bounds.max.z - building.bounds.min.z + 1 else width
    private val area = (requested?.size?.toLong() ?: (width.toLong() * depth)).also {
        requireCivs(it in 0L..CivsAutonomousTerraform.MAXIMUM_SURFACE_COLUMNS.toLong(), "autonomy-search-budget")
    }.toInt()
    // Explicit sample requests already own their keys. Detach the full survey's caller-owned water mask.
    private val waterColumns = if (requested == null) LongOpenHashSet(waterColumns) else waterColumns
    private val raster = if (requested == null) SurfaceRaster(
        if (localFootprint) building.bounds.min.x else Math.subtractExact(citySnapshot.center.x, radius),
        if (localFootprint) building.bounds.min.z else Math.subtractExact(citySnapshot.center.z, radius), width, depth) else null
    private val samples = if (requested != null) Long2ObjectLinkedOpenHashMap<CivTerrainSurfaceColumn>(area) else null
    private var topY: Int? = null
    private var waterTopY: Int? = null
    private var probeY = 0
    private var probes = 0

    override fun validateIdentity(city: Settlement?) {
        if (prospective) requireCivs(city == null, "stale-building")
        else requireUnchangedBuilding(city, previous)
    }
    override fun step() {
        if (index == area) return finish(CivTerrainSurface(world.minHeight, world.maxHeight, raster ?: requireNotNull(samples)))
        val sample = requested?.get(index)
        val x = sample?.x ?: if (localFootprint) building.bounds.min.x + index % width
            else Math.addExact(citySnapshot.center.x, index % width - radius)
        val z = sample?.z ?: if (localFootprint) building.bounds.min.z + index / width
            else Math.addExact(citySnapshot.center.z, index / width - radius)
        val key = civsTerrainKey(x, z)
        fun complete(ground: Int, natural: Boolean, loaded: Boolean = true, water: CivTerrainSurfaceColumn? = null,
            dirtPath: Boolean = false, cleanGrass: Boolean = false) {
            val column = water?.copy(topY = topY ?: ground) ?:
                CivTerrainSurfaceColumn(ground, natural, loaded, topY ?: ground, dirtPath = dirtPath, cleanGrass = cleanGrass)
            if (raster != null) raster.append(column) else requireNotNull(samples).put(key, column)
            index++; topY = null; waterTopY = null; probes = 0
        }
        if (!world.isChunkLoaded(x shr 4, z shr 4) ||
            !world.worldBorder.isInside(Location(world, x + .5, building.anchor.y.toDouble(), z + .5))) {
            complete(world.minHeight, false, false)
            return
        }
        if (topY == null) {
            probeY = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING)
            topY = probeY
            if (shore && probeY != sample?.y) { complete(probeY, false); return }
        }
        if (probeY !in world.minHeight until world.maxHeight) {
            complete(waterTopY ?: probeY, false)
            return
        }
        // This step already checked the live chunk, border and Y range, including for a resumed probe.
        val block = world.getBlockAt(x, probeY, z)
        probes++
        val material = block.type
        val mushroom = civsGiantMushroom(material)
        if ((prospective || shore || mushroom) && !ownerCanModify(block, if (mushroom) Material.AIR else null)) {
            complete(probeY, false)
            return
        }
        val waterTop = waterTopY
        if (waterTop != null) {
            if (material == Material.WATER && waterTop.toLong() - probeY < CivsWorld.MAXIMUM_SURFACE_WATER_DEPTH) {
                probeY--
                return
            }
            val water = civsWaterSurfaceColumn(waterTop, probeY, material,
                !mushroom && naturalTerraform(block) && (!shore || fullTerraformSupport(block)))
            complete(waterTop, false, water = water ?: observedWater(waterTop))
            return
        }
        if (material == Material.WATER && (key in waterColumns || markWaterTop)) {
            if (key in waterColumns) { waterTopY = probeY; probeY-- }
            else complete(probeY, false, water = observedWater(probeY))
            return
        }
        if (shore) { complete(probeY, false); return }
        if (material == Material.DIRT_PATH) {
            complete(probeY, false, dirtPath = true)
            return
        }
        // Ordinary ground is solid, has no block entity and cannot be waterlogged. Do not construct
        // BlockData and a full BlockState for each of the 65k columns in a settlement survey.
        if (material in CivsTerrainPolicy.TERRAFORM_GROUND) {
            complete(probeY, true, cleanGrass = material == Material.GRASS_BLOCK && topY == probeY)
            return
        }
        val clearable = naturalTerraform(block)
        if (clearable && material.isSolid && !mushroom && !Tag.LOGS.isTagged(material) &&
            block.blockData !is org.bukkit.block.data.type.Leaves)
            complete(probeY, true)
        else if (!clearable || probes >= MAXIMUM_TREE_READS) complete(probeY, false) else probeY--
    }

    private fun observedWater(y: Int) = if (markWaterTop && y == topY)
        CivTerrainSurfaceColumn(y, natural = false, waterTopY = y) else null
}
