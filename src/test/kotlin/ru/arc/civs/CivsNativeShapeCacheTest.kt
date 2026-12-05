package ru.arc.civs

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bukkit.Material
import org.bukkit.block.data.BlockData
import ru.arc.paper.testing.MockBukkitTestRuntime

class CivsNativeShapeCacheTest : FunSpec({
    test("a cached collision shape and a block's liquid flag are independent capabilities") {
        MockBukkitTestRuntime.open(CivsWorksiteServerFixture()).use { paper ->
            val block = paper.server.createBlockData(Material.STONE)
            val geometry = CitizenNativeShapeCache(GeometryData::class.java)
            val cached = GeometryData(block, GeometryState(true))
            geometry.contextFree(cached) shouldBe true
            geometry.contextFree(GeometryData(block, GeometryState(false))) shouldBe false
            geometry.liquid(cached) shouldBe null
            geometry.contextFree(block) shouldBe false

            val liquid = CitizenNativeShapeCache(LiquidData::class.java)
            val water = LiquidData(block, LiquidState())
            liquid.liquid(water) shouldBe true
            liquid.contextFree(water) shouldBe false
            liquid.liquid(block) shouldBe null
        }
    }
})

private class GeometryData(block: BlockData, val state: GeometryState) : BlockData by block
private class GeometryState(private val cached: Boolean) { fun `moonrise$hasCache`() = cached }
private class LiquidData(block: BlockData, val state: LiquidState) : BlockData by block
private class LiquidState { fun liquid() = true }
