package ru.arc.civs

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonElement
import java.nio.file.Files
import java.nio.file.Path

/** A manual workshop uses the ordinary profession, unlocks and material costs of its building type. */
enum class CivWorkshopVariant(val type: BuildingType, val output: String, val research: CivResearchId?) {
    GLASSBLOWER(BuildingType.STONEMASON, "GLASS_PANE", CivResearchId.GLASSWORK),
    MECHANIC(BuildingType.BLACKSMITH, "LANTERN", CivResearchId.METALLURGY),
    STONESMELTERY(BuildingType.SMELTERY, "STONE", null),
}

/** Small, immutable placement choices. Private source voxels never enter the public plugin. */
data class CivBlueprintChoice(val id: String, val style: String, val type: BuildingType,
    val label: String, val maxLevel: Int, val size: List<Int> = emptyList(), val category: String = "buildings",
    val workshop: CivWorkshopVariant? = null)

internal data class CivBlueprintCatalogEntry(
    val id: String, val sourceId: String, val style: String, val family: String, val revision: String,
    val type: BuildingType, val level: Int, val maxLevel: Int, val hash: String,
    val size: List<Int>, val origin: List<Int>, val control: List<Int>, val worksite: JsonObject?,
    val dining: List<CivPosition>, val libraryId: String = id, val workshop: CivWorkshopVariant? = null,
) {
    val familyKey get() = Triple(style, family, revision)
    fun choice() = CivBlueprintChoice(id, style, type, family.substringAfterLast('/'), maxLevel, size, decorationCategory(family), workshop)

    private fun decorationCategory(path: String): String = when {
        listOf("fountain", "well", "pond", "waterfall").any(path::contains) -> "water"
        listOf("wall", "gate", "tower", "fortification").any(path::contains) -> "walls"
        listOf("road", "path", "bridge", "rail").any(path::contains) -> "roads"
        listOf("garden", "park", "tree", "agriculture", "field").any(path::contains) -> "gardens"
        listOf("statue", "monument", "sculpture", "obelisk").any(path::contains) -> "monuments"
        listOf("supply", "camp", "ship", "boat", "cart").any(path::contains) -> "supplies"
        path.startsWith("decorations/") -> "details"
        else -> "buildings"
    }
}

/** The curation manifest accounts for rejected inputs too; only READY entries become choices. */
internal class CivBlueprintCatalog private constructor(
    val present: Boolean,
    val sourceCount: Int,
    val rejectedCount: Int,
    private val current: List<CivBlueprintCatalogEntry>,
    private val retained: List<CivBlueprintCatalogEntry>,
) {
    private val manual = current + current.mapNotNull(::workshop)
    private val byId = (retained + retained.mapNotNull(::workshop) + manual).associateBy { it.id }
    private val levels = byId.values.groupBy { it.familyKey }
    // Built with this immutable catalog on its existing loader, before publication to gameplay.
    // Accepted revisions stay in byId/levels; only current level-one families enter new-site choices.
    private val autonomousByType = current.filter { it.level == 1 }
        .filterNot { it.type == BuildingType.WAREHOUSE && it.style == "farthest-frontier" && it.family in warehouseRackAnnexes }
        .groupBy { it.type }.mapValues { (type, available) ->
            val required = when (type) {
                BuildingType.TOWN_HALL, BuildingType.UNIVERSITY, BuildingType.SMELTERY, BuildingType.CRUSHER -> 3
                else -> minOf(2, type.maxLevel)
            }
            available.filter { it.maxLevel >= required }.ifEmpty { available }
                .sortedWith(compareByDescending<CivBlueprintCatalogEntry> { it.maxLevel }
                    .thenBy { it.style }.thenBy { it.family }.thenBy { it.id })
        }
    private val autonomousByStyle = autonomousByType.mapValues { (_, entries) ->
        entries.groupBy { it.style }.mapValues { (_, matches) -> matches.first() }
    }
    val worksiteLayouts = byId.values.mapNotNull { entry -> entry.worksite?.let { entry.id to it.deepCopy() } }.toMap()

    fun entry(id: String): CivBlueprintCatalogEntry? = byId[id]
    private fun variants(entries: List<CivBlueprintCatalogEntry>, type: BuildingType, style: String?) = entries.asSequence()
        .filter { it.type == type && it.level == 1 && (style == null || it.style == style) }
        .sortedWith(compareBy<CivBlueprintCatalogEntry> { it.workshop != null }.thenBy { it.family }.thenBy { it.id })

    fun choices(type: BuildingType, style: String? = null): List<CivBlueprintChoice> =
        variants(manual, type, style).map { it.choice() }.toList()

    fun styles(type: BuildingType? = null): List<String> = manual.asSequence()
        .filter { it.level == 1 && (type == null || it.type == type) }.map { it.style }.distinct().sorted().toList()

    val parks = current.filter { it.type == BuildingType.DECORATION && it.level == 1 && CivsParks.isPark(it.id) }
        .sortedBy { it.id }.map { it.choice() }

    // Computed with the catalogue, never by scanning thousands of entries on a development pulse.
    private val scenery = current.asSequence()
        .filter { it.type == BuildingType.DECORATION && it.level == 1 && it.family.startsWith("decorations/") &&
            it.size[0] <= 15 && it.size[2] <= 15 && it.size[1] <= 12 }
        .map { it.choice() }.sortedBy { it.id }.toList().let { all ->
            val compact = all.filter { it.id == CivsParks.SMALL_PARK || it.id == CivsParks.BENCH }
                .sortedBy { it.id == CivsParks.BENCH }
            val local = all.groupBy { it.style }
            current.mapTo(mutableSetOf()) { it.style }.associateWith { style ->
                CivsParks.choices(local[style].orEmpty(), compact)
            }
        }
    fun smallDecorations(style: String): List<CivBlueprintChoice> = scenery[style].orEmpty()

    fun default(style: String, type: BuildingType, level: Int): CivBlueprintCatalogEntry? {
        val first = variants(current, type, style).firstOrNull { it.maxLevel >= level } ?: return null
        return upgrade(first.id, level)
    }

    /** New automatic buildings may mix styles; accepted revisions never use this selection again. */
    fun autonomous(style: String, type: BuildingType): CivBlueprintCatalogEntry? =
        autonomousByStyle[type]?.get(style) ?: autonomousByType[type]?.firstOrNull()

    /** Only unaccepted automatic sites may try another capable family after the preferred footprint cannot fit. */
    fun autonomousAlternatives(style: String, type: BuildingType): List<CivBlueprintCatalogEntry> {
        val preferred = autonomous(style, type) ?: return emptyList()
        return autonomousByType[type].orEmpty().filter { it.id != preferred.id }
            .sortedWith(compareBy<CivBlueprintCatalogEntry> { if (it.style == style) 0 else 1 }
            .thenBy { it.size[0].toLong() * it.size[2] }.thenBy { it.id })
    }

    fun upgrade(id: String, targetLevel: Int): CivBlueprintCatalogEntry? = byId[id]?.let { source ->
        levels[source.familyKey]?.singleOrNull { it.level == targetLevel && it.type == source.type }
    }

    companion object {
        val EMPTY = CivBlueprintCatalog(false, 0, 0, emptyList(), emptyList())
        private val hash = Regex("[a-f0-9]{64}")
        private val revision = Regex("[a-f0-9]{20}")
        private val style = Regex("[a-z0-9][a-z0-9_-]{0,79}")
        private val id = Regex("civs/v2/[a-z0-9_-]+/[a-z0-9_-]+/[a-f0-9]{20}/level[1-3]")
        private val checks = setOf("source-hashes", "shared-max-level-frame", "ground-origin", "front-door-route",
            "one-control", "storage-provenance", "fluid-boundary", "full-cell-readback")
        private val warehouseRackAnnexes = setOf("craftsmanship/masonry/leftwarehouse", "craftsmanship/masonry/rightwarehouse")

        // Only reviewed level-one cuts with a payable bill, reachable workstation and control-barrel route.
        // A new conversion needs its own review. The manifest still pins the full file digest for each load.
        private val workshopRevisions = mapOf(
            CivWorkshopVariant.GLASSBLOWER to setOf(
                "407cb8c5fd185b98b0fb", "6666cb77acef34b1e23c", "048dec06e8c710daaf66", "405a8a380330e52badcc",
                "a42d673d202e60756589", "2ced60348879a8eda7ee", "533e350e04f3eb95eaae", "c92c4972ba2195caf0a8",
                "9b7cd67f5c687a2bc48a", "b1981f80c63bfbf2e5f9", "7fec283303ec0d5fc21f", "ab49d63f7b76d97d0fb2",
                "925242ce433ac697480c", "03b0ffaec9d151e6e29b", "bb1498d71b5d2e9d7bbd", "653ff39e08bf6dc67a28",
                "7940de332a54d640f768", "5c5ab75c8521a7589c99", "c6165d563e7c70770b20", "aa759a1d7fa868fc9794",
                "1665e77c702629029d41", "5be504198d2bf8e1dab1", "4bdddb9dfda076b8565d", "bea668792f3a187439da",
                "f8a607003ea8801e2824", "ba0a8051c024d7dc9b57", "ed14d9aa2f1354f11ace", "e7497002b43afbc640e9",
                "26cbdfd78a4317adebc8", "b25d74c9eb36a6e982b1", "939dc286754767efc629", "9fe20a1f12dc36245205",
            ),
            CivWorkshopVariant.MECHANIC to setOf(
                "147609e77b37ced72599", "e310b3bf088e40916338", "f7d7bd41ac0bce61e96d", "e375fc3a24c803168acf",
                "cf9aaffec69afe933e4f", "4de9e7d524cdf9c757ad", "bf2f31eb93cc87e9b8b9", "484e0ef8693485af8c2b",
                "f2aa07d884001501b130", "82d90c8b543d5708b2be", "cb45b26d2a0c91564244", "b5667c6252548d64d3ac",
                "deb6832823ab25bd8859", "dca3ce1d0937818c96e9", "11ca067fbd9eb4160e83", "9dc64711cad423b4c231",
                "970fbd06cdd59edd2340", "2cbabf3830d556a021f3", "48d81e6b3adfc8728183", "4a1b3f5d1fd2eef2aa16",
                "9f1b9419943b2becf230", "107f3865c489c9a8edfc", "698025a68549632b8ec3",
            ),
            CivWorkshopVariant.STONESMELTERY to setOf(
                "20f100b137d137dce7a9", "1cac40870e5a1bd8020f", "a3ae7934b403c4ffcb07", "937c2dfb80fb68898008",
                "4514d93bbf37e12f9c64", "de2b81681b2716d67722", "5ff34dbcc7af188a92ff", "f231727d710ced9896e0",
                "57d6cd901c4f10a4429c", "d4e7f31c195fd20aed41", "9867ed5376903e0898fd", "d8dc754929d51eb483fb",
                "544210a16a4504a67297", "5b5a87c92893ebdf261d", "17a1fd501064397a7291", "81f4dcf9295cd69b53ba",
                "ee14009168648e8faedd", "e26de6c1bc1d0b3ab0e1", "d52fe9cc316a69ba21fb", "d96fa1cde86f7b3c662a",
                "19eef401a17ffc64c33f", "53dc30964232f9a02e81", "9a5e8feb5c7e47fc78a0", "9d59452224183b239b21",
                "d5a424262cdd51093221", "7c8dba18542466fad018", "e3515facbe9cea503330", "7d70d02c5d2a54171d20",
                "a82dc2099e0b694c71a8",
            ),
        )

        private fun workshop(source: CivBlueprintCatalogEntry): CivBlueprintCatalogEntry? {
            if (source.type != BuildingType.DECORATION || source.level != 1 || source.maxLevel != 1) return null
            val variant = workshopRevisions.entries.firstOrNull { source.revision in it.value }?.key ?: return null
            if (!source.family.endsWith("/${variant.name.lowercase()}1") || !source.sourceId.endsWith("/${source.family}")) return null
            val site = source.worksite?.deepCopy() ?: return null
            if (site["family"]?.asString != source.family || site["maxSupportedLevel"]?.asInt != 1 ||
                site.getAsJsonObject("upgradeSchematics")?.get("1")?.asString != source.id) return null
            // The extra segment cannot be a physical v2 ID. Preserve the original decoration and source bytes.
            val prefix = "civs/v2/${source.style}/"
            val alias = prefix + "workshop/" + source.id.removePrefix(prefix)
            site.addProperty("schematicId", alias)
            site.addProperty("type", variant.type.name)
            site.getAsJsonObject("upgradeSchematics").addProperty("1", alias)
            return source.copy(id = alias, type = variant.type, worksite = site, workshop = variant)
        }

        fun load(root: Path): CivBlueprintCatalog {
            val file = root.resolve("civs/v2/catalog.json")
            if (!Files.exists(file)) return EMPTY
            require(Files.isRegularFile(file) && Files.size(file) in 1..64_000_000L) { "Invalid blueprint catalog size" }
            val document = Files.newBufferedReader(file).use { JsonParser.parseReader(it).asJsonObject }
            return parse(document).also { catalog ->
                catalog.byId.values.forEach { entry ->
                    val path = root.resolve(entry.libraryId + ".schem").normalize()
                    require(path.startsWith(root.normalize()) && Files.isRegularFile(path)) { "Missing curated blueprint: ${entry.id}" }
                }
            }
        }

        /** Production load requires the complete pinned source inventory; small synthetic fixtures use an explicit count. */
        internal fun parse(document: JsonObject, expectedSources: Int = 14_830): CivBlueprintCatalog {
            require(document["schemaVersion"].asInt == 2 && document["completeInventory"].asBoolean)
            require(document["privateAssetsOnly"].asBoolean && hash.matches(document["recipeSha256"].asString))
            require(hash.matches(document["sourceInventorySha256"].asString))
            val rows = document.getAsJsonArray("entries")
            require(rows.size() == expectedSources && document["totalSources"].asInt == expectedSources)
            require(rows.map { it.asJsonObject["sourceId"].asString }.toSet().size == expectedSources)
            rows.forEach { value ->
                val row = value.asJsonObject
                require(row["sourceId"].asString.length in 1..512 && hash.matches(row["sourceSha256"].asString) &&
                    hash.matches(row["convertedSha256"].asString))
                require(row["verdict"].asString in setOf("READY", "REJECTED", "METADATA_ONLY"))
                require(row["verdict"].asString == "READY" || row.getAsJsonArray("reasons").size() > 0)
            }
            val current = rows.filter { it.asJsonObject["verdict"].asString == "READY" }.map { entry(it.asJsonObject) }
            val retainedRows = document.getAsJsonArray("retainedEntries")
            require((retainedRows?.size() ?: 0) <= 45_000)
            val retained = retainedRows?.map { entry(it.asJsonObject) }.orEmpty()
            require(current.map { it.id }.distinct().size == current.size && retained.map { it.id }.distinct().size == retained.size)
            val all = retained + current
            all.groupBy { it.id }.values.forEach { duplicates -> require(duplicates.all { it == duplicates.first() }) }
            all.distinctBy { it.id }.groupBy { it.familyKey }.values.forEach { family ->
                val first = family.first()
                require(family.map { it.level }.sorted() == (1..first.maxLevel).toList())
                require(family.all { it.type == first.type && it.size == first.size && it.origin == first.origin &&
                    it.control == first.control && it.maxLevel == first.maxLevel })
                val links = family.associate { it.level.toString() to it.id }
                family.forEach { entry ->
                    val declared = entry.worksite?.getAsJsonObject("upgradeSchematics")?.entrySet()?.associate { it.key to it.value.asString }
                    require((declared == null && entry.type != BuildingType.QUARRY) || declared == links)
                }
            }
            return CivBlueprintCatalog(true, rows.size(), rows.size() - current.size, current.toList(), retained.toList())
        }

        private fun entry(row: JsonObject): CivBlueprintCatalogEntry {
            val identifier = row["schematicId"].asString
            val styleId = row["style"].asString
            val family = row["family"].asString
            val rev = row["revision"].asString
            val type = BuildingType.valueOf(row["type"].asString)
            val level = row["level"].asInt
            val maxLevel = row["maxSupportedLevel"].asInt
            fun vector(key: String) = row.getAsJsonArray(key).also { require(it.size() == 3) }.map { it.asInt }
            val size = vector("size"); val origin = vector("origin"); val control = vector("control")
            require(id.matches(identifier) && style.matches(styleId) && revision.matches(rev) &&
                identifier.startsWith("civs/v2/$styleId/") && identifier.endsWith("/$rev/level$level"))
            require(family.length in 1..256 && !family.contains("..") && type != BuildingType.PLAN_BOARD && !type.isInfrastructure)
            require(level in 1..maxLevel && maxLevel in 1..type.maxLevel && row["referenceLevel"].asInt == maxLevel)
            require(size.all { it in 1..256 } && size.fold(1L) { a, b -> a * b } in 1..50_000L)
            require(origin[0] in 0 until size[0] && origin[1] in 0 until size[1] - 2 && origin[2] == size[2])
            require(control.indices.all { control[it] in 0 until size[it] })
            require(row["surface"].asInt in 1..6_000 && hash.matches(row["sha256"].asString))
            require(row.getAsJsonArray("checks").map { it.asString }.containsAll(checks))
            val worksite = row["worksite"]?.takeUnless { it.isJsonNull }?.asJsonObject?.deepCopy()
            worksite?.let { site ->
                boundedMetadata(site)
                require(site["schematicId"].asString == identifier && site["schematicSha256"].asString == row["sha256"].asString &&
                    site["type"].asString == type.name && site["level"].asInt == level)
                val bounds = site.getAsJsonObject("schematicBounds")
                require(bounds.getAsJsonArray("min").map { it.asInt } == origin.map { -it } &&
                    bounds.getAsJsonArray("max").map { it.asInt } == size.indices.map { size[it] - origin[it] - 1 })
                require(site.getAsJsonArray("entrance").map { it.asInt } == listOf(0, 1, 0))
                site.getAsJsonObject("hallApproach")?.let { approach ->
                    require(type == BuildingType.TOWN_HALL && approach.keySet() == setOf("axis", "rows"))
                    val axis = approach["axis"].asInt
                    require(axis in -1..1 && origin[0] + axis - 1 >= 0 && origin[0] + axis + 1 < size[0])
                    require(approach.getAsJsonArray("rows").let { rows -> rows.size() <= minOf(origin[2], 12) &&
                        rows.all { it.asString in CivsWorksiteLayouts.HALL_PAVING } })
                }
                site.getAsJsonArray("forecourt")?.let { rows ->
                    require(type != BuildingType.DECORATION && origin[0] in 1 until size[0] - 1 &&
                        rows.size() in 1..minOf(8, size[2]) && rows.all { it.isJsonPrimitive &&
                            it.asString in setOf("minecraft:dirt_path", "minecraft:stone_bricks", "minecraft:cobblestone") })
                }
            }
            if (type in setOf(BuildingType.FORESTER, BuildingType.FARM, BuildingType.QUARRY)) {
                val role = when (type) { BuildingType.FORESTER -> "forester"; BuildingType.FARM -> "farm"; else -> "mine" }
                require(worksite?.has(role) == true && worksite["schematicId"].asString == identifier &&
                    worksite["schematicSha256"].asString == row["sha256"].asString)
                val geometry = worksite.getAsJsonObject(role)
                when (type) {
                    BuildingType.FARM -> require(geometry.getAsJsonArray("soilCells").size() in 1..128 &&
                        geometry.getAsJsonArray("irrigationCells").size() in 1..16)
                    BuildingType.QUARRY -> require(geometry["ladderFacing"].asString in setOf("north", "south", "east", "west") &&
                        geometry.getAsJsonArray("ladderBottom").size() == 3 && geometry.getAsJsonArray("shaftCenter").size() == 3 &&
                        geometry.getAsJsonArray("floors").size() in 1..3)
                    else -> require(geometry.getAsJsonArray("workEntry").size() == 3 && geometry.has("searchBounds"))
                }
            }
            val dining = row.getAsJsonArray("dining")?.map { point ->
                val values = point.asJsonArray.also { require(it.size() == 3) }.map { it.asInt }
                require(values.indices.all { values[it] in 0 until size[it] })
                CivPosition(values[0] - origin[0], values[1] - origin[1], values[2] - origin[2])
            }.orEmpty()
            require(dining.size <= 6 && dining.distinct().size == dining.size)
            return CivBlueprintCatalogEntry(identifier, row["sourceId"].asString, styleId, family, rev, type,
                level, maxLevel, row["sha256"].asString, size, origin, control, worksite, dining)
        }

        private fun boundedMetadata(root: JsonElement) {
            var remaining = 8_000
            fun visit(value: JsonElement, depth: Int) {
                require(--remaining >= 0 && depth <= 10)
                when {
                    value.isJsonObject -> value.asJsonObject.entrySet().forEach { (key, child) ->
                        require(key.length <= 64); visit(child, depth + 1)
                    }
                    value.isJsonArray -> { require(value.asJsonArray.size() <= 1_024); value.asJsonArray.forEach { visit(it, depth + 1) } }
                    value.isJsonPrimitive && value.asJsonPrimitive.isNumber -> require(value.asString.matches(Regex("-?[0-9]{1,4}")) && value.asInt in -512..512)
                    value.isJsonPrimitive && value.asJsonPrimitive.isString -> require(value.asString.length <= 512)
                    else -> require(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean || value.isJsonNull)
                }
            }
            visit(root, 0)
        }
    }
}
