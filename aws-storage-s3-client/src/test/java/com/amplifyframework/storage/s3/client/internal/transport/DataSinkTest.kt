/*
 * Copyright 2026 Amazon.com, Inc. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License").
 * You may not use this file except in compliance with the License.
 * A copy of the License is located at
 *
 *  http://aws.amazon.com/apache2.0
 *
 * or in the "license" file accompanying this file. This file is distributed
 * on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */
package com.amplifyframework.storage.s3.client.internal.transport

import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.support.objectBytes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.Test

/**
 * downloadData's sink (D48): one array sized from the response and kept across a pause, grown by doubling without a
 * size, cut to the data at the end, and the ways an object too large for memory fails before an array of its size
 * exists: the array's cap, the ceiling (gate S15), which its tests set through its seam, and an OutOfMemoryError; a
 * restart that lets the old array go before it makes a new one, and a discard. An allocator that records its sizes
 * stands in for the heap.
 */
class DataSinkTest {
    // Makes each array asked for, recording its size, unless [refuse] says the heap can't hold it.
    private class Allocator(private val refuse: (Int) -> Boolean = { false }) {
        val sizes = mutableListOf<Int>()

        fun allocate(size: Int): ByteArray {
            sizes += size
            if (refuse(
                    size
                )
            ) {
                throw OutOfMemoryError("Failed to allocate a $size byte allocation with 25165824 free bytes")
            }
            return ByteArray(size)
        }
    }

    @Test
    fun `a size a response gives makes one array, which is the data, with no copy, once its bytes are in`() {
        // Given: a sink, and an object of 200 KiB
        val allocator = Allocator()
        val sink = DataSink(allocate = allocator::allocate)
        val bytes = objectBytes(200 * 1024)

        // When: the response's size is reserved and the body is written in 64 KiB chunks, then cut to the data
        sink.reserve(bytes.size.toLong())
        val reserved = sink.data
        bytes.indices.step(COPY_CHUNK).forEach { at ->
            sink.write(at.toLong(), bytes, at, minOf(COPY_CHUNK, bytes.size - at))
        }
        sink.force()

        // Then: one array of the object's size was made, it is the data, and the cut copied nothing
        reserved.shouldBeNull()
        allocator.sizes shouldBe listOf(bytes.size)
        sink.data shouldBe bytes
    }

    @Test
    fun `with no size, the array grows by doubling from one chunk, and is cut to the data at the end`() {
        // Given: a sink that no response gave a size, and 300,000 bytes to write
        val allocator = Allocator()
        val sink = DataSink(allocate = allocator::allocate)
        val bytes = objectBytes(300_000)

        // When: they are written in 64 KiB chunks, then the array is cut
        bytes.indices.step(COPY_CHUNK).forEach { at ->
            sink.write(at.toLong(), bytes, at, minOf(COPY_CHUNK, bytes.size - at))
        }
        val beforeCut = allocator.sizes.toList()
        sink.force()

        // Then: 64 KiB, doubling to 512 KiB, then one array of the data's size
        beforeCut shouldBe listOf(65_536, 131_072, 262_144, 524_288)
        allocator.sizes.last() shouldBe 300_000
        sink.data shouldBe bytes
    }

    @Test
    fun `truncate keeps the array, so a resumed attempt writes on after the bytes that count`() {
        // Given: a sink of a 1,000-byte object holding 600 bytes, then a stray 100 bytes of a stopped attempt
        val allocator = Allocator()
        val sink = DataSink(allocate = allocator::allocate)
        val bytes = objectBytes(1_000)
        sink.reserve(1_000)
        sink.write(0, bytes, 0, 600)
        sink.write(600, ByteArray(100) { 7 }, 0, 100)

        // When: the next attempt keeps the 600 bytes counted, reserves the transfer's size again from its response, as
        // the attempt's sink does, and writes the rest from there
        sink.truncate(600)
        sink.reserve(1_000)
        sink.write(600, bytes, 600, 400)
        sink.force()

        // Then: the data is the object, in the one array the response sized; a truncate past the end changes nothing
        sink.data shouldBe bytes
        allocator.sizes shouldBe listOf(1_000)
        sink.truncate(2_000)
        sink.data shouldBe bytes
    }

    @Test
    fun `a reserve of another size keeps the bytes that count below it`() {
        // Given: a sink sized for a 1,000-byte version, with 300 bytes of it
        val sink = DataSink()
        val bytes = objectBytes(1_000)
        sink.reserve(1_000)
        sink.write(0, bytes, 0, 300)

        // When: the next response is of 200 bytes, as for a smaller version after a restart, which kept nothing
        sink.truncate(0)
        sink.reserve(200)
        sink.write(0, bytes, 0, 200)
        sink.force()

        // Then: the data is those 200 bytes; a reserve below what counts keeps what fits
        sink.data shouldBe bytes.copyOf(200)
        val shrunk = DataSink()
        shrunk.reserve(100)
        shrunk.write(0, bytes, 0, 100)
        shrunk.reserve(50)
        shrunk.force()
        shrunk.data shouldBe bytes.copyOf(50)
    }

    @Test
    fun `a size above Int MAX_VALUE minus 8 is a validation error before anything is allocated`() {
        // Given: a sink whose allocator records every array asked for
        val allocator = Allocator()
        val sink = DataSink(allocate = allocator::allocate)

        // When: a response gives Int.MAX_VALUE − 7 bytes, one more than an array holds, and a write without a size
        // would need as many
        val reserved = shouldThrow<AmplifyS3ValidationException> { sink.reserve(Int.MAX_VALUE - 7L) }
        val written = shouldThrow<AmplifyS3ValidationException> {
            sink.write(Int.MAX_VALUE - 8L, ByteArray(1), 0, 1)
        }

        // Then: both are the client's own validation error, pointing to downloadFile, with no cause, and no array
        // was asked for
        listOf(reserved to 2_147_483_640L, written to 2_147_483_640L).forEach { (error, size) ->
            error.message shouldBe "The download is $size bytes, more than the 2147483639 bytes one ByteArray holds."
            error.recoverySuggestion shouldBe "Use downloadFile for an object this large, or download a bytesRange " +
                "of it of at most 2147483639 bytes."
            error.cause.shouldBeNull()
        }
        allocator.sizes.shouldBeEmpty()
        DataSink.MAXIMUM_SIZE shouldBe Int.MAX_VALUE - 8
    }

    @Test
    fun `an OutOfMemoryError at the allocation is a validation error, the error redacted underneath`() {
        // Given: a heap that can't hold 512 MiB, and a sink that grows past what it holds
        val allocator = Allocator(refuse = { it >= 512 * 1024 * 1024 })
        val sink = DataSink(allocate = allocator::allocate)
        val growing = DataSink(allocate = Allocator(refuse = { it > COPY_CHUNK })::allocate)
        growing.write(0, ByteArray(COPY_CHUNK), 0, COPY_CHUNK)

        // When: a response gives 512 MiB, and the growing one needs a second chunk
        val reserved = shouldThrow<AmplifyS3ValidationException> { sink.reserve(512L * 1024 * 1024) }
        val grown = shouldThrow<AmplifyS3ValidationException> {
            growing.write(COPY_CHUNK.toLong(), ByteArray(1), 0, 1)
        }

        // Then: each is the client's validation error, pointing to downloadFile, the OutOfMemoryError redacted under
        // it, the reserve's naming the size the response gave and the growth's the bytes it held, not the array it
        // asked for; the sink still has no array, and the growing one keeps what it held
        reserved.message shouldBe "The app's memory can't hold the download's 536870912 bytes."
        reserved.recoverySuggestion shouldBe
            "Use downloadFile for an object this large, or download a smaller bytesRange of it."
        reserved.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe OutOfMemoryError::class.java.name
        grown.message shouldBe "The app's memory can't hold the download past its first 65536 bytes."
        grown.recoverySuggestion shouldBe reserved.recoverySuggestion
        grown.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe OutOfMemoryError::class.java.name
        sink.data shouldBe ByteArray(0)
        growing.force()
        growing.data shouldBe ByteArray(COPY_CHUNK)
    }

    @Test
    fun `a reserve up to the ceiling allocates, and one byte more is a validation error before any allocation`() {
        // Given: two sinks whose ceiling is 1,000 bytes, each with an allocator that records every array asked for
        val fits = Allocator()
        val over = Allocator()
        val atCeiling = DataSink(ceiling = { 1_000 }, allocate = fits::allocate)
        val pastCeiling = DataSink(ceiling = { 1_000 }, allocate = over::allocate)

        // When: one response gives 1,000 bytes, the other 1,001
        atCeiling.reserve(1_000)
        val error = shouldThrow<AmplifyS3ValidationException> { pastCeiling.reserve(1_001) }

        // Then: the first array was made; the second is the client's validation error pointing to downloadFile, with
        // no cause, and no array was asked for
        fits.sizes shouldBe listOf(1_000)
        error.message shouldBe "The download is 1001 bytes, more than the 1000 bytes of memory one download may use " +
            "in this app."
        error.recoverySuggestion shouldBe
            "Use downloadFile for an object this large, or download a smaller bytesRange of it."
        error.cause.shouldBeNull()
        over.sizes.shouldBeEmpty()
    }

    @Test
    fun `the ceiling is one download's, so two sinks on one ceiling each reserve up to it`() {
        // Given: the sinks of two downloads running at once, on one device's ceiling of 1,000 bytes
        val allocator = Allocator()
        val ceiling = { 1_000L }
        val first = DataSink(ceiling = ceiling, allocate = allocator::allocate)
        val second = DataSink(ceiling = ceiling, allocate = allocator::allocate)

        // When: each response gives 1,000 bytes, the second's while the first's array is held
        first.reserve(1_000)
        second.reserve(1_000)

        // Then: both arrays were made, 2,000 bytes at once: each sink counts only its own arrays against the ceiling,
        // so downloads at once, and paused ones, add up
        allocator.sizes shouldBe listOf(1_000, 1_000)
        listOf(first, second).map { it.hasArray } shouldBe listOf(true, true)
    }

    @Test
    fun `a reserve that keeps bytes counts the array they are copied from against the ceiling`() {
        // Given: two sinks whose ceiling is 1,000 bytes, each sized for a 400-byte response and holding 300 bytes of
        // it; the second's next attempt keeps none of them, as a restart doesn't
        val allocator = Allocator()
        val keeping = DataSink(ceiling = { 1_000 }, allocate = allocator::allocate).apply {
            reserve(400)
            write(0, objectBytes(400), 0, 300)
        }
        val restarted = DataSink(ceiling = { 1_000 }, allocate = allocator::allocate).apply {
            reserve(400)
            write(0, objectBytes(400), 0, 300)
            truncate(0)
        }

        // When: a response gives the first 601 bytes, then 600, and the second 1,000
        val error = shouldThrow<AmplifyS3ValidationException> { keeping.reserve(601) }
        keeping.reserve(600)
        restarted.reserve(1_000)

        // Then: 601 bytes and the 400-byte array they'd be copied from pass the ceiling, refused before any allocation;
        // 600 reach it and are allocated, keeping the 300 bytes; the restart's old array goes first, so 1,000 fit
        error.message shouldBe "The download's 601 bytes would take 1001 bytes of memory at once, more than the " +
            "1000 bytes one download may use in this app."
        error.cause.shouldBeNull()
        allocator.sizes shouldBe listOf(400, 400, 600, 1_000)
        keeping.held shouldBe 300
    }

    @Test
    fun `a doubling whose two arrays would pass the ceiling is a validation error naming the bytes held`() {
        // Given: a sink that no response gave a size, whose ceiling is three copy chunks, 196,608 bytes
        val allocator = Allocator()
        val sink = DataSink(ceiling = { 3L * COPY_CHUNK }, allocate = allocator::allocate)
        val bytes = objectBytes(3 * COPY_CHUNK)

        // When: three chunks are written, the third needing the array to double from two chunks to four
        sink.write(0, bytes, 0, COPY_CHUNK)
        sink.write(COPY_CHUNK.toLong(), bytes, COPY_CHUNK, COPY_CHUNK)
        val error = shouldThrow<AmplifyS3ValidationException> {
            sink.write(2L * COPY_CHUNK, bytes, 2 * COPY_CHUNK, COPY_CHUNK)
        }

        // Then: the first doubling, one chunk to two, held three chunks at once, the ceiling, and was allocated; the
        // second's six would pass it, so it was refused before its allocation, naming the bytes held, which the sink
        // keeps
        allocator.sizes shouldBe listOf(COPY_CHUNK, 2 * COPY_CHUNK)
        error.message shouldBe "The download can't grow past its first 131072 bytes: that would take 393216 bytes of " +
            "memory at once, more than the 196608 bytes one download may use in this app."
        error.recoverySuggestion shouldBe
            "Use downloadFile for an object this large, or download a smaller bytesRange of it."
        error.cause.shouldBeNull()
        sink.force()
        sink.data shouldBe bytes.copyOf(2 * COPY_CHUNK)
    }

    @Test
    fun `a cut whose array and data would pass the ceiling is a validation error`() {
        // Given: a sink that no response gave a size, whose ceiling is 200,000 bytes, holding 100,000 bytes in an
        // array grown to two copy chunks, 131,072 bytes
        val allocator = Allocator()
        val sink = DataSink(ceiling = { 200_000 }, allocate = allocator::allocate)
        val bytes = objectBytes(100_000)
        bytes.indices.step(COPY_CHUNK).forEach { at ->
            sink.write(at.toLong(), bytes, at, minOf(COPY_CHUNK, bytes.size - at))
        }

        // When: it is cut to the data
        val error = shouldThrow<AmplifyS3ValidationException> { sink.force() }

        // Then: the data's 100,000 bytes and the 131,072-byte array they'd be copied from pass the ceiling, so the cut
        // was refused before its allocation
        allocator.sizes shouldBe listOf(COPY_CHUNK, 2 * COPY_CHUNK)
        error.message shouldBe "The download's 100000 bytes would take 231072 bytes of memory at once, more than " +
            "the 200000 bytes one download may use in this app."
        error.cause.shouldBeNull()
    }

    @Test
    fun `a size above Int MAX_VALUE minus 8 is still too large for one array, whatever the ceiling`() {
        // Given: a sink whose ceiling is 1,000 bytes
        val allocator = Allocator()
        val sink = DataSink(ceiling = { 1_000 }, allocate = allocator::allocate)

        // When: a response gives Int.MAX_VALUE − 7 bytes, and a write without a size would need as many
        val reserved = shouldThrow<AmplifyS3ValidationException> { sink.reserve(Int.MAX_VALUE - 7L) }
        val written = shouldThrow<AmplifyS3ValidationException> {
            sink.write(Int.MAX_VALUE - 8L, ByteArray(1), 0, 1)
        }

        // Then: the array's cap comes first, so both are its error, and nothing was allocated
        listOf(reserved, written).forEach { error ->
            error.message shouldBe "The download is 2147483640 bytes, more than the 2147483639 bytes one ByteArray " +
                "holds."
        }
        allocator.sizes.shouldBeEmpty()
    }

    @Test
    fun `a reserve with no bytes that count lets go of the old array before it makes the new one`() {
        // Given: a sink sized for a 1,000-byte version, with 300 bytes of it, which a restart for a 1,200-byte version
        // cuts to none; its allocator records what the sink holds when it is asked for an array
        val held = mutableListOf<ByteArray?>()
        lateinit var sink: DataSink
        sink = DataSink { size ->
            held += sink.data
            ByteArray(size)
        }
        sink.reserve(1_000)
        sink.write(0, objectBytes(1_000), 0, 300)
        sink.truncate(0)

        // When: the restart's response reserves the new version's size
        sink.reserve(1_200)

        // Then: the old array was gone before the new one was asked for, so the heap never holds both, and the new one
        // is the sink's
        held.map { it?.size } shouldBe listOf(0, 0)
        sink.write(0, objectBytes(1_200, seed = 4), 0, 1_200)
        sink.data shouldBe objectBytes(1_200, seed = 4)
    }

    @Test
    fun `a discarded sink holds no array and takes no more bytes`() {
        // Given: a sink of a 1,000-byte object holding 600 bytes, whose transfer ended without its result
        val allocator = Allocator()
        val sink = DataSink(allocate = allocator::allocate)
        sink.reserve(1_000)
        sink.write(0, objectBytes(1_000), 0, 600)

        // When: it lets go of its bytes, and a stopped attempt's late chunk and a reserve come after
        sink.discard()
        sink.write(600, ByteArray(COPY_CHUNK), 0, COPY_CHUNK)
        sink.reserve(2_000)
        sink.force()

        // Then: it holds an empty array, and nothing after the first array was allocated
        sink.data shouldBe ByteArray(0)
        allocator.sizes shouldBe listOf(1_000)
    }

    @Test
    fun `an empty object's data is an empty array, and a cut of an exact array makes none`() {
        // Given: sinks for an empty object, reserved or not, and one whose array is exact
        val allocator = Allocator()
        val reserved = DataSink(allocate = allocator::allocate).apply { reserve(0) }
        val unsized = DataSink(allocate = allocator::allocate)
        val exact = DataSink(allocate = allocator::allocate).apply {
            reserve(3)
            write(0, byteArrayOf(1, 2, 3), 0, 3)
        }
        val array = exact.data

        // When: each is cut to its data
        listOf(reserved, unsized, exact).forEach { it.force() }

        // Then: the empty ones' data is empty, nothing was allocated for them, and the exact one is the same array
        reserved.data shouldBe ByteArray(0)
        unsized.data shouldBe ByteArray(0)
        exact.data shouldBeSameInstanceAs array
        allocator.sizes shouldBe listOf(3)
    }
}
