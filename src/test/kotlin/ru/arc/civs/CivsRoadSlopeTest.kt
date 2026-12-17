package ru.arc.civs

import com.google.gson.Gson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.math.abs

class CivsRoadSlopeTest : FunSpec({
    val turf = "minecraft:grass_block[snowy=false]"
    val dirt = "minecraft:dirt"
    val air = "minecraft:air"
    val edge = (0..11).map { x -> CivPosition(x, 66 + (x - 6).coerceIn(0, 3), 0) }
    val observed = intArrayOf(67, 68, 68, 69, 70, 71, 71, 71, 71, 71, 71, 70)
    fun raw(p: CivPosition): String {
        if (p.z == 0) return if (p.y > edge[p.x].y) air else "minecraft:coarse_dirt"
        val cap = observed[p.x]
        return when {
            p.y == cap -> turf
            p.y > cap -> air
            p.y < 67 -> "minecraft:stone"
            else -> dirt
        }
    }
    fun build(changed: Map<CivPosition, String> = emptyMap()) = CivsRoadSlope.shape(edge, 0, 1) { p ->
        changed[p] ?: raw(p)
    }
    fun verified(shape: CivsRoadSlope.Shape): Boolean {
        val before = shape.cells.associate { it.position to it.before } + shape.witnesses.associate { it.position to it.state }
        return shape == CivsRoadSlope.shape(edge, 0, 1) { before[it] ?: throw CivsRejection("platform-edge-proof") }
    }

    test("a five-block north face tapers along the flight and never alters a tread or either end") {
        val shape = requireNotNull(build())
        shape.profiles[5].map { it.y } shouldBe listOf(66, 67, 68, 69, 70, 71)
        shape.profiles[6].map { it.y } shouldBe listOf(66, 67, 68, 69, 70, 71)
        shape.profiles[7].map { it.y } shouldBe listOf(67, 68, 69, 70, 71)
        shape.profiles[8].map { it.y } shouldBe listOf(68, 69, 70, 71)
        shape.profiles[9].map { it.y } shouldBe listOf(69, 70, 71)
        shape.cells.all { it.position.z in 1..4 && it.position.x in 1..10 && it.after in setOf(air, turf) } shouldBe true
        val after = shape.cells.associate { it.position to it.after }
        fun height(x: Int, z: Int) = (72 downTo 65).first { y ->
            val p = CivPosition(x, y, z)
            (after[p] ?: raw(p)) == turf
        }
        for (x in 0..11) for (z in 1..5) {
            val top = height(x, z)
            check(abs(top - if (z > 1) height(x, z - 1) else edge[x].y) <= 1)
            if (x != 0) check(abs(top - height(x - 1, z)) <= 1)
        }
        build(after) shouldBe null
        check(shape.cells.size <= CivsPlatformEdge.WRITES)
    }

    test("both signs and orientations fit the declared survey and see exactly the same profile") {
        for ((dx, dz) in listOf(0 to 1, 0 to -1, 1 to 0, -1 to 0)) {
            fun rotate(p: CivPosition) = CivPosition(8040 + dz * p.x + dx * p.z, p.y, 12111 - dx * p.x + dz * p.z)
            val rotated = edge.map(::rotate)
            val samples = CivsRoadSlope.samples(rotated, dx, dz).toSet()
            val actual = CivsRoadSlope.shape(rotated, dx, dz) { p ->
                check(p in samples)
                val u = p.x - 8040
                val v = p.z - 12111
                raw(CivPosition(dz * u - dx * v, p.y, dx * u + dz * v))
            }
            actual!!.cells shouldBe build()!!.cells.map { it.copy(position = rotate(it.position)) }
        }
        shouldThrow<CivsRejection> { CivsRoadSlope.shape(edge, 1, 0, ::raw) }
        shouldThrow<CivsRejection> { CivsRoadSlope.shape(edge.drop(1) + edge.first(), 0, 1, ::raw) }
        shouldThrow<CivsRejection> { CivsRoadSlope.shape(edge.take(4), 0, 1, ::raw) }
    }

    test("do not pierce stone, buried obstructions, cavities, overhangs or a wet neighbour") {
        for ((p, value) in listOf(CivPosition(5, 68, 1) to "minecraft:stone",
            CivPosition(5, 69, 1) to "minecraft:chest[facing=east,type=single,waterlogged=false]",
            CivPosition(5, 70, 1) to air, CivPosition(5, 66, 1) to air,
            CivPosition(5, 72, 1) to "minecraft:oak_log[axis=y]",
            CivPosition(5, 73, 1) to "minecraft:gravel",
            CivPosition(5, 71, 5) to "minecraft:water[level=0]",
            CivPosition(5, 72, 5) to "minecraft:oak_slab[type=bottom,waterlogged=true]",
            CivPosition(5, 67, 0) to "minecraft:dirt", CivPosition(5, 71, 3) to "minecraft:dirt")) {
            shouldThrow<CivsRejection> { build(mapOf(p to value)) }
        }
    }

    test("never dig a disconnected trench behind intact turf or tolerate a new cross-face cliff") {
        val clear = { p: CivPosition -> when {
            p.z == 0 -> air
            p.z > 1 -> error("read beyond an intact shoulder")
            p.y == edge[p.x].y + 1 -> turf
            p.y <= edge[p.x].y -> dirt
            else -> air
        } }
        CivsRoadSlope.shape(edge, 0, 1, clear) shouldBe null
        val bank = (65..73).associate { y -> CivPosition(4, y, 1) to when {
            y == 67 -> turf
            y > 67 -> air
            else -> dirt
        } }
        // The next ray must not expose a high uncut side at depth two.
        shouldThrow<CivsRejection> { build(bank) }
    }

    test("one verified pair of tall grass is cleared from the top, false halves and isolated extras fail closed") {
        val a = CivPosition(5, 72, 1)
        val b = a.copy(y = 73)
        val cover = mapOf(a to "minecraft:tall_grass[half=lower]", b to "minecraft:tall_grass[half=upper]")
        val shape = requireNotNull(build(cover))
        shape.cells.filter { it.position in cover }.map { it.position } shouldBe listOf(b, a)
        verified(shape) shouldBe true
        for (p in listOf(a, b)) shouldThrow<CivsRejection> { build(cover - p) }
        shouldThrow<CivsRejection> { build(cover + (b.copy(y = 74) to "minecraft:torch")) }
    }

    test("cold replay binds the full ordered changes, cap, supports, side witnesses and former air") {
        val shape = requireNotNull(build())
        val gson = Gson()
        val cold = gson.fromJson(gson.toJson(shape), CivsRoadSlope.Shape::class.java)
        verified(cold) shouldBe true
        verified(cold.copy(cells = cold.cells.reversed())) shouldBe false
        shouldThrow<CivsRejection> { verified(cold.copy(cells = cold.cells.drop(1))) }
        shouldThrow<CivsRejection> { verified(cold.copy(witnesses = cold.witnesses.drop(1))) }
        val formerAir = CivPosition(5, 72, 1)
        cold.witnesses.single { it.position == formerAir }.state shouldBe air
        val after = cold.cells.associate { it.position to it.after }
        check(cold.witnesses.none { it.position in after })
        shouldThrow<CivsRejection> { build(mapOf(formerAir to "minecraft:barrel[facing=north,open=false]")) }
    }

    test("reject a clipped join, a bad direction and a strip too large for one atomic journal") {
        val flat = (0..25).map { CivPosition(it, 66, 0) }
        shouldThrow<CivsRejection> { CivsRoadSlope.samples(flat + CivPosition(26, 66, 0), 0, 1) }
        shouldThrow<CivsRejection> { CivsRoadSlope.samples(flat, 1, 1) }
        val ex = shouldThrow<CivsRejection> {
            CivsRoadSlope.shape(flat, 0, 1) { p ->
                val t = (67 + minOf(p.x, 25 - p.x, 4))
                when {
                    p.z == 0 || p.y > t -> air
                    p.y == t -> turf
                    else -> dirt
                }
            }
        }
        ex.reason shouldBe "platform-edge-size"
        shouldThrow<CivsRejection> { CivsRoadSlope.shape(edge.subList(1, 11), 0, 1, ::raw) }
    }

    test("an unchanged andesite end curb at exactly the road elevation can border the first turf cut") {
        val end = CivPosition(0, 66, 1)
        val join = mapOf(end to "minecraft:andesite", end.copy(y = 67) to air)
        val shape = requireNotNull(build(join))
        shape.profiles.first() shouldBe listOf(edge.first(), end)
        shape.cells.none { it.position.x == 0 } shouldBe true
        shape.witnesses.single { it.position == end }.state shouldBe "minecraft:andesite"
        verified(shape) shouldBe true
        shouldThrow<CivsRejection> { build(join + (end to "minecraft:cobblestone")) }
        shouldThrow<CivsRejection> { build(join + (end.copy(y = 65) to air)) }
        shouldThrow<CivsRejection> { build(join + (end.copy(x = 1, y = 67) to "minecraft:andesite")) }
    }

    test("an isolated turf ridge can meet the tread and a lower intact yard without exposing a two-block lip") {
        val street = listOf(66, 66, 67, 68, 68, 69).mapIndexed { x, y -> CivPosition(x, y, 0) }
        val front = listOf(66, 67, 70, 71, 71, 69)
        val yard = listOf(66, 66, 66, 67, 67, 68)
        fun scene(p: CivPosition): String {
            val x = p.x
            if (p.z == 0) return when {
                p.y > street[x].y -> air
                x == 2 || x == 3 -> "minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]"
                else -> "minecraft:dirt_path"
            }
            val top = if (p.z == 1) front[x] else yard[x]
            return when {
                p.y > top -> air
                p.y == top -> turf
                else -> dirt
            }
        }
        fun cut(extra: Map<CivPosition, String> = emptyMap()) =
            CivsRoadSlope.shape(street, 0, 1) { p -> extra[p] ?: scene(p) }
        val shape = requireNotNull(cut())
        shape.profiles.map { it[1].y } shouldBe listOf(66, 67, 67, 68, 68, 69)
        shape.profiles[2].map { it.y } shouldBe listOf(67, 67, 66)
        shape.cells.all { it.position.z == 1 && it.position.x in 2..4 } shouldBe true
        shape.cells.size shouldBe 12
        val before = shape.cells.associate { it.position to it.before } + shape.witnesses.associate { it.position to it.state }
        CivsRoadSlope.shape(street, 0, 1) { before.getValue(it) } shouldBe shape
        cut(shape.cells.associate { it.position to it.after }) shouldBe null
        val far = CivPosition(2, 67, 2)
        shape.witnesses.single { it.position == far }.state shouldBe air
        for ((p, value) in listOf(far to "minecraft:barrel[facing=north,open=false]",
            far to "minecraft:water[level=0]", far.copy(y = 66) to "minecraft:dirt_path",
            far.copy(y = 65) to air, far.copy(z = 1) to "minecraft:andesite",
            street[2] to "minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=true]",
            street[2] to "minecraft:chest[facing=east,type=single,waterlogged=false]")) {
            shouldThrow<CivsRejection> { cut(mapOf(p to value)) }
        }
    }
})
