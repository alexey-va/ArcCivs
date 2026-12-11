package ru.arc.civs

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Bukkit
import org.bukkit.Material
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executor

class CivsFarmBedsTest : FunSpec({
    val profiles = checkNotNull(CivsWorksiteLayouts::class.java.getResourceAsStream("/farm-beds.json"))
        .bufferedReader().use { JsonParser.parseReader(it).asJsonArray }
    val sites = profiles.flatMap { profile ->
        val row = profile.asJsonObject
        row.getAsJsonObject("sources").entrySet().map { (id, hash) ->
            id to JsonObject().apply {
                addProperty("schematicId", id)
                add("schematicSha256", hash)
                add("farm", row["before"])
            }
        }
    }.toMap()
    val oak = sites.keys.single { it.startsWith("civs/v2/medievaloak/") && it.endsWith("/a40d6bd4208fa89faf0b/level1") }
    beforeEach { CivsWorksiteLayouts.installCatalog(sites) }
    afterEach { CivsWorksiteLayouts.installCatalog(emptyMap()) }

    test("surveyed beds rotate with the farm and omit paths water and the medieval centerpiece") {
        sites.size shouldBe 52
        for (id in sites.keys) for (rotation in listOf(0, 90, 180, 270)) {
            val level = id.last().digitToInt()
            val farm = spatialBuilding("medievaloak", "farmer", level, CivPosition(-102, 75, 43), rotation).copy(schematicId = id)
            val soil = CivsWorksiteLayouts.field(farm)
            val water = CivsWorksiteLayouts.irrigation(farm)
            soil.toSet().size shouldBe soil.size
            soil.all { it !in water && water.any { source -> CivsFarmFields.hydrates(source, it) } } shouldBe true
            val bounds = requireNotNull(CivsWorksiteLayouts.fieldBounds(farm))
            (water + soil).all { bounds.contains(it.x, it.y, it.z) && CivsWorksiteLayouts.isField(farm, it.x, it.z) } shouldBe true
            val entry = CivsWorksiteLayouts.vector(CivsWorksiteLayouts.site(farm)!!.getAsJsonObject("farm")["workEntry"])
            val door = CivsWorksiteLayouts.point(farm, entry)
            CivsWorksiteLayouts.isField(farm, door.x, door.z) shouldBe false
            if (id.startsWith("civs/v2/medieval")) {
                val y = if (level == 1) 1 else 0
                soil.size shouldBe 72
                water.size shouldBe 4
                soil.map { CivsMinePlan.localPoint(farm, it) }.toSet() shouldBe (7..15).flatMap { x ->
                    (-12..-4).filterNot { z -> x in 10..12 && z in -9..-7 }.map { z -> CivPosition(x, y, z) }
                }.toSet()
            }
        }
    }

    test("a changed digest or a manually chosen field retains the supplied layout") {
        val building = spatialBuilding("medievaloak", "farmer", 1, CivPosition(0, 63, 0)).copy(schematicId = oak)
        val site = sites.getValue(oak)
        site.getAsJsonObject("farm").getAsJsonArray("soilCells").size() shouldBe 80
        for (changed in listOf(site.deepCopy().apply { addProperty("schematicSha256", "0".repeat(64)) },
            site.deepCopy().apply { getAsJsonObject("farm").getAsJsonArray("soilCells").remove(0) })) {
            CivsWorksiteLayouts.installCatalog(mapOf(oak to changed))
            CivsWorksiteLayouts.site(building) shouldBe changed
            CivsWorksiteLayouts.previousFarm(building) shouldBe null
            CivsWorksiteLayouts.newFarmVersion(oak) shouldBe null
        }
    }

    test("only old farms protect their exterior soil and crops with the original owner permissions") {
        val (original, work) = visualReceiptFixture("farmer")
        val visitor = UUID.randomUUID()
        for (rotation in listOf(0, 90, 180, 270)) for (closed in listOf(false, true)) {
            val base = original.building(work.buildingId)!!.copy(schematicId = oak, rotation = rotation)
            val bounds = CivsWorksiteLayouts.worldBounds(base, CivPosition(-5, -2, -24), CivPosition(19, 23, -1))
            val legacy = base.copy(bounds = bounds)
            val fresh = legacy.copy(farmFieldVersion = CivsWorksiteLayouts.newFarmVersion(oak))
            fresh.farmFieldVersion shouldBe 2
            val city = if (closed) original else original.copy(autonomy = null)
            fun snapshot(farm: CivBuilding) = CivsProtection.prepare(listOf(city.copy(buildings = listOf(farm))))
            val old = snapshot(legacy)
            val current = snapshot(fresh)
            old.geometry.size shouldBe current.geometry.size + 1
            old.cropCells.size shouldBe current.cropCells.size + 81
            fun protected(snapshot: CivsProtection.Snapshot, point: CivPosition, actor: UUID) =
                snapshot.worlds.getValue(city.worldId).contains(point.x, point.y, point.z, actor)
            fun at(x: Int, y: Int, z: Int) = CivsWorksiteLayouts.point(base, CivPosition(x, y, z))
            val exterior = at(22, 1, -17)
            if (rotation == 0) exterior shouldBe CivPosition(22, 64, -17)
            for (p in listOf(exterior, at(22, 0, -17), at(26, 0, -13), at(30, 1, -9))) {
                protected(old, p, visitor) shouldBe true
                protected(old, p, city.owner) shouldBe closed
                protected(current, p, visitor) shouldBe false
                protected(current, p, city.owner) shouldBe false
                CivsWorksiteLayouts.isField(legacy, p.x, p.z) shouldBe true
                CivsWorksiteLayouts.isField(fresh, p.x, p.z) shouldBe false
            }
            for (p in listOf(at(21, 1, -17), at(22, 2, -17), at(22, -1, -17))) protected(old, p, visitor) shouldBe false
            for (snapshot in listOf(old, current)) {
                protected(snapshot, at(7, 2, -12), visitor) shouldBe true
                protected(snapshot, at(7, 2, -12), city.owner) shouldBe closed
            }
            CivsWorksiteLayouts.field(legacy) shouldBe CivsWorksiteLayouts.field(fresh)
        }
    }

    test("saved surveyed farms and upgraded levels remain valid across manual and missing catalogs") {
        val (original, work) = visualReceiptFixture("farmer")
        val farm = original.building(work.buildingId)!!.copy(schematicId = oak, farmFieldVersion = CivsWorksiteLayouts.newFarmVersion(oak))
        val city = original.copy(revision = 0, buildings = original.buildings.map { if (it.id == farm.id) farm else it })
        val dir = Files.createTempDirectory("civs-surveyed-farm-")
        try {
            CivsStore(dir, Executor(Runnable::run)).use { it.save(city).join() }
            val changed = sites.getValue(oak).deepCopy().apply { getAsJsonObject("farm").getAsJsonArray("soilCells").remove(0) }
            for (catalog in listOf(mapOf(oak to changed), emptyMap())) {
                CivsWorksiteLayouts.installCatalog(catalog)
                CivsStore(dir, Executor(Runnable::run)).use { it.load().join().single() shouldBe city }
                for (level in 1..3) CivsFarmFields.validReference(city,
                    farm.copy(level = level, schematicId = oak.dropLast(1) + level)) shouldBe true
                for (bad in listOf(farm.copy(level = 2), farm.copy(schematicId = "unknown/level1"),
                    farm.copy(type = BuildingType.HOUSE), farm.copy(farmFieldVersion = 3)))
                    CivsFarmFields.validReference(city, bad) shouldBe false
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    test("only a sealed historical action can still use the old exterior field") {
        val (original, work) = visualReceiptFixture("farmer")
        val farm = original.building(work.buildingId)!!.copy(schematicId = oak)
        val city = original.copy(buildings = original.buildings.map { if (it.id == farm.id) farm else it })
        fun crop(x: Int, y: Int, z: Int) = work.changes.single().copy(position = CivPosition(x, y, z))
        val exterior = crop(22, 64, -17)
        val bed = crop(7, 65, -12)
        val old = work.copy(changes = listOf(exterior))
        val current = work.copy(changes = listOf(bed))
        CivsWorksiteLayouts.installCatalog(mapOf(oak to sites.getValue(oak).deepCopy().apply { addProperty("schematicSha256", "0".repeat(64)) }))
        val accepted = autonomousVisualTransaction(city, old)
        CivsWorksiteLayouts.installCatalog(sites)
        requireNotNull(accepted.autonomousVisual).validated(accepted.after)
        CivsAutonomousWorksites.validate(city, current)
        shouldThrow<CivsRejection> { CivsAutonomousWorksites.validate(city, old) }
        CivsAutonomousWorksites.validate(city, old, sealedReceipt = true)
        val fresh = city.copy(buildings = city.buildings.map { if (it.id == farm.id) farm.copy(farmFieldVersion = 2) else it })
        shouldThrow<CivsRejection> { CivsAutonomousWorksites.validate(fresh, old, sealedReceipt = true) }
        shouldThrow<CivsRejection> { CivsAutonomousWorksites.validate(city,
            work.copy(changes = listOf(exterior, bed)), sealedReceipt = true) }
        shouldThrow<CivsRejection> { CivsAutonomousWorksites.validate(city, work.copy(changes = listOf(crop(11, 65, -8)))) }
    }

    test("a covered source hydrates the bed without replacing a slab with water") {
        MockBukkitTestRuntime.open().use { paper ->
            val world = CivsWorksiteWorldFixture("covered-field", Material.DIRT).also(paper.server::addWorld)
            val farm = spatialBuilding("medievaloak", "farmer", 1, CivPosition(0, 63, 0))
                .copy(schematicId = sites.keys.first { it.startsWith("civs/v2/cavern/") && it.endsWith("level1") })
            val source = CivsWorksiteLayouts.irrigation(farm).single()
            val block = world.getBlockAt(source.x, source.y, source.z)
            block.blockData = Bukkit.createBlockData("minecraft:oak_slab[type=top,waterlogged=true]")
            CivsFarmWorksite.irrigated(farm, block) shouldBe true
            block.blockData = Bukkit.createBlockData("minecraft:oak_slab[type=top,waterlogged=false]")
            CivsFarmWorksite.irrigated(farm, block) shouldBe false
            block.type shouldBe Material.OAK_SLAB
        }
    }
})
