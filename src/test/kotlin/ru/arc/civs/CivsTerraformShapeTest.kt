package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import org.bukkit.block.data.Waterlogged
import org.bukkit.util.BoundingBox
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation

class CivsTerraformShapeTest : FunSpec({
    test("terrain surveys share the fixed walking geometry and keep checking unknown shapes") {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
                var reads = 0
                val world = CivsWorksiteWorldFixture("earthworks", collisionForData = { data ->
                    reads++
                    when (data.material) {
                        Material.OAK_SLAB -> listOf(BoundingBox(0.0, 0.0, 0.0, 1.0, .5, 1.0))
                        Material.DIRT_PATH, Material.FARMLAND -> listOf(BoundingBox(0.0, 0.0, 0.0, 1.0, .9375, 1.0))
                        Material.SHORT_GRASS -> emptyList()
                        else -> null
                    }
                }).also(paper.server::addWorld)
                world.loadChunk(0, 0)
                val block = world.getBlockAt(0, 63, 0)
                for (type in listOf(Material.STONE, Material.GRASS_BLOCK, Material.COARSE_DIRT, Material.DIRT_PATH,
                    Material.SAND, Material.GRAVEL, Material.OAK_PLANKS, Material.AIR)) {
                    block.type = type
                    CivsTerrainPolicy.fullTerraformSupport(block) shouldBe !type.isAir
                    CivsTerrainPolicy.passableTerraform(block) shouldBe type.isAir
                }
                reads shouldBe 0
                block.type = Material.OAK_SLAB
                CivsTerrainPolicy.fullTerraformSupport(block) shouldBe false
                CivsTerrainPolicy.passableTerraform(block) shouldBe false
                block.blockData = block.blockData.also { (it as Waterlogged).isWaterlogged = true }
                CivsTerrainPolicy.naturalTerraform(block) shouldBe false
                CivsTerrainPolicy.fullTerraformSupport(block) shouldBe false
                block.type = Material.FARMLAND
                CivsTerrainPolicy.fullTerraformSupport(block) shouldBe true
                block.type = Material.SHORT_GRASS
                CivsTerrainPolicy.passableTerraform(block) shouldBe true
                block.type = Material.BARREL
                CivsTerrainPolicy.naturalTerraform(block) shouldBe false
                (reads >= 4) shouldBe true
            }
        }
    }
})
