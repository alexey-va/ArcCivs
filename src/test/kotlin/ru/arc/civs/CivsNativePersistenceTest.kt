package ru.arc.civs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletableFuture

class CivsNativePersistenceTest : FunSpec({
    fun street(size: Int, chunks: Int) = List(size) { i ->
        val p = CivPosition((i % chunks - 4) * 16 + i / chunks, 67, -1)
        CivPlanBlock(p, "minecraft:coarse_dirt", "minecraft:dirt_path")
    }

    test("Auto4 STREET confirms 79 scattered blocks only after both cold reads") {
        val changes = street(79, 9)
        val saved = mutableListOf<CivPlanBlock>()
        val first = CompletableFuture<Unit>()
        val last = CompletableFuture<Unit>()
        val result = civsPersistTerrainChunks(changes) { group ->
            group.size shouldBe if (saved.isEmpty()) 8 else 1
            group.all { run -> run.map { it.position.x shr 4 }.distinct().size == 1 } shouldBe true
            val gate = if (saved.isEmpty()) first else last
            saved += group.flatten()
            gate
        }
        saved.size shouldBe 71
        result.isDone shouldBe false
        first.complete(Unit)
        saved.size shouldBe changes.size
        saved.toSet() shouldBe changes.toSet()
        result.isDone shouldBe false
        last.complete(Unit)
        result.join() shouldBe Unit
    }

    test("a failed middle group never schedules a later save or acknowledges a partial receipt") {
        val calls = mutableListOf<Int>()
        val failure = CivsNativePersistenceRetry("region busy")
        val result = civsPersistTerrainChunks(street(18, 18)) { group ->
            calls += group.size
            if (calls.size == 2) CompletableFuture.failedFuture(failure) else CompletableFuture.completedFuture(Unit)
        }
        calls shouldBe listOf(8, 8)
        shouldThrow<CompletionException> { result.join() }.cause shouldBe failure
    }

    test("cancelling the in-flight native operation during shutdown stops the chain") {
        val gate = CompletableFuture<Unit>()
        var calls = 0
        val result = civsPersistTerrainChunks(street(17, 17)) { calls++; gate }
        gate.cancel(false)
        result.isCompletedExceptionally shouldBe true
        calls shouldBe 1
    }

    test("one save up to eight chunks and bounded groups even at the terrain write limit") {
        for (size in listOf(1, 3, 8, 9, 16, 17, CivsPlatformEdge.WRITES)) {
            val groups = mutableListOf<Int>()
            civsPersistTerrainChunks(street(size, size)) {
                groups += it.size
                CompletableFuture.completedFuture(Unit)
            }.join()
            groups shouldBe (1..size).chunked(8).map { it.size }
        }
        for (size in listOf(0, CivsPlatformEdge.WRITES + 1)) shouldThrow<IllegalArgumentException> {
            civsPersistTerrainChunks(street(size, 9)) { error("must not attempt native persistence") }
        }
    }

    test("native persistence admits only the verified Purpur and Paper builds") {
        civsSupportsNativeItemPersistence("1.21.11-2568-f57bd86 (MC: 1.21.11)") shouldBe true
        civsSupportsNativeItemPersistence("26.3-273-f9a9898 (MC: 26.3)") shouldBe true
        civsSupportsNativeItemPersistence("26.3-277-1f0289c (MC: 26.3)") shouldBe true
        civsSupportsNativeItemPersistence("26.3-2662-f819952 (MC: 26.3)") shouldBe true
        civsSupportsNativeItemPersistence("26.3-277-f819952 (MC: 26.3)") shouldBe false
        civsSupportsNativeItemPersistence("26.3-2662-1f0289c (MC: 26.3)") shouldBe false
        civsSupportsNativeItemPersistence("26.3-2662-f819952 (MC: 26.4)") shouldBe false
        civsSupportsNativeItemPersistence("26.3-274-f9a9898 (MC: 26.3)") shouldBe false
        civsSupportsNativeItemPersistence("26.3-273-0000000 (MC: 26.3)") shouldBe false
        civsSupportsNativeItemPersistence("1.21.11-2569-f57bd86 (MC: 1.21.11)") shouldBe false
    }

    test("native IO failures remain retryable through reflection and future wrappers while mismatches fail closed") {
        val disk = IOException("force failed")
        val retry = civsNativePersistenceFailure(CompletionException(InvocationTargetException(disk)))
        (retry is CivsNativePersistenceRetry) shouldBe true
        retry.cause shouldBe disk
        val mismatch = IllegalStateException("Removed Item is still on disk")
        civsNativePersistenceFailure(CompletionException(InvocationTargetException(mismatch))) shouldBe mismatch
        val timeout = CivsNativePersistenceRetry("Native persistence timed out")
        civsNativePersistenceFailure(CompletionException(timeout)) shouldBe timeout
    }

    fun region(header: Int = 0x201, length: Int = 2, compression: Int = 2,
        check: (FileChannel) -> Unit) {
        val file = Files.createTempFile("civs-region-proof", ".mca")
        try {
            FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
                val contents = ByteBuffer.allocate(8192 + 6)
                contents.putInt(0, header)
                contents.putInt(8192, length)
                contents.put(8196, compression.toByte())
                channel.write(contents)
                channel.force(true)
                check(channel)
            }
        } finally { Files.deleteIfExists(file) }
    }

    test("readback accepts a complete internal record and a genuinely empty header") {
        region { channel ->
            civsVerifyRegionHeader(channel, 0, 0x201)
            civsVerifyRegionHeader(channel, 1, 0)
        }
    }

    test("cached new offset after failed native header write is never acknowledged") {
        region(header = 0x201) { channel ->
            shouldThrow<IllegalStateException> { civsVerifyRegionHeader(channel, 0, 0x301) }
        }
    }

    test("cached deletion after failed native header write is never acknowledged") {
        region(header = 0x201) { channel ->
            shouldThrow<IllegalStateException> { civsVerifyRegionHeader(channel, 0, 0) }
        }
    }

    test("truncated header and partially written region payload fail closed") {
        region(length = 128) { channel ->
            shouldThrow<IllegalStateException> { civsVerifyRegionHeader(channel, 0, 0x201) }
            channel.truncate(2)
            shouldThrow<IllegalStateException> { civsVerifyRegionHeader(channel, 0, 0x201) }
        }
    }

    test("external records cannot borrow the internal region force acknowledgement") {
        region(compression = 130) { channel ->
            shouldThrow<IllegalStateException> { civsVerifyRegionHeader(channel, 0, 0x201) }
        }
    }

    test("invalid sector locations or lengths cannot masquerade as native state") {
        region(header = 0x101) { channel ->
            shouldThrow<IllegalStateException> { civsVerifyRegionHeader(channel, 0, 0x101) }
        }
        region(length = 4096) { channel ->
            shouldThrow<IllegalStateException> { civsVerifyRegionHeader(channel, 0, 0x201) }
        }
    }
})
