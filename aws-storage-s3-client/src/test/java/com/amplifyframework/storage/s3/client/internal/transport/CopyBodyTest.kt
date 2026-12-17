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

import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.io.EOFException
import aws.smithy.kotlin.runtime.io.SdkBuffer
import aws.smithy.kotlin.runtime.io.SdkByteReadChannel
import aws.smithy.kotlin.runtime.io.SdkSource
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.policy.RetryClass
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.support.MemorySink
import com.amplifyframework.storage.s3.client.support.RecordingCounter
import com.amplifyframework.storage.s3.client.support.failed
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.IOException
import java.net.ProtocolException
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The GetObject copy loop (§5.6, gate 4.6): each chunk at its position from the attempt's first byte, counted as it is
 * written, a cancel checked before each read, and an `IOException` judged by where it came from.
 */
// SdkByteReadChannel(ByteArray), the SDK's own channel over an array, is internal to it.
@OptIn(InternalApi::class)
class CopyBodyTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val data = Random(3).nextBytes(200_000)

    // A body whose reads deliver [sizes] bytes in turn, then whatever [end] does: the end of the body by default; its
    // close throws [closeFailure], if any, as an h2 stream's can when its reset can't be written.
    private class Scripted(
        private val data: ByteArray,
        private val sizes: List<Int>,
        private val closeFailure: Throwable? = null,
        private val end: () -> Long = { -1 }
    ) : ByteStream.SourceStream() {
        var reads = 0
        var closed = false

        override val contentLength: Long = data.size.toLong()

        override fun readFrom(): SdkSource = object : SdkSource {
            private var position = 0
            private var left = sizes.firstOrNull() ?: 0

            // Each step's bytes, over as many reads as the reader's limit takes.
            override fun read(sink: SdkBuffer, limit: Long): Long {
                if (reads == sizes.size) return end()
                val count = minOf(left.toLong(), limit).toInt()
                sink.write(data, position, count)
                position += count
                left -= count
                if (left == 0 && ++reads < sizes.size) left = sizes[reads]
                return count.toLong()
            }

            override fun close() {
                closed = true
                closeFailure?.let { throw it }
            }
        }
    }

    @Test
    fun `a body's bytes go to the sink in order from position 0, each chunk counted as it is written`() =
        runTest(timeout = 10.seconds) {
            // Given: a body of 200,000 bytes that arrives in uneven reads, one larger than a chunk
            val body = Scripted(data, listOf(1, 70_000, 64 * 1024, 3, 200_000 - 1 - 70_000 - 64 * 1024 - 3))
            val sink = MemorySink()
            val counter = RecordingCounter(200_000)

            // When
            val written = copyBody(body, sink, counter.counter)

            // Then: every byte at its place, the count at the payload, and the source closed
            written shouldBe 200_000
            sink.content.contentEquals(data) shouldBe true
            counter.bytes shouldBe 200_000
            body.closed shouldBe true
        }

    @Test
    fun `an in-memory body, a channel body and no body are copied too`() = runTest(timeout = 10.seconds) {
        // Given: the body as bytes, as a channel, and none, as a 200 with Content-Length 0 gives
        val bytes = ByteStream.fromBytes(data)
        val channel = object : ByteStream.ChannelStream() {
            override val contentLength: Long = data.size.toLong()

            override fun readFrom(): SdkByteReadChannel = SdkByteReadChannel(data)
        }

        // When
        val sinks = List(3) { MemorySink() }
        val counts = listOf(bytes, channel, null).mapIndexed { index, body ->
            copyBody(body, sinks[index], RecordingCounter(null).counter)
        }

        // Then
        counts shouldBe listOf(200_000L, 200_000L, 0L)
        sinks[0].content.contentEquals(data) shouldBe true
        sinks[1].content.contentEquals(data) shouldBe true
        sinks[2].content.size shouldBe 0
    }

    @Test
    fun `a body cut short is the network's failure, thrown as it is, after the bytes that came`() =
        runTest(timeout = 10.seconds) {
            // Given: OkHttp's cut over HTTP/1.1, and the SDK's own end-of-stream check, which an h2 cut gives
            // (spike J3): neither is wrapped by the loop
            val cuts = listOf(
                ProtocolException("unexpected end of stream"),
                EOFException("Expected 300000 bytes but received 150001 bytes.")
            )

            cuts.forEach { cut ->
                val body = Scripted(data, listOf(50_000, 100_001)) { throw cut }
                val sink = MemorySink()
                val counter = RecordingCounter(null)

                // When
                val thrown = shouldThrow<IOException> { copyBody(body, sink, counter.counter) }

                // Then: the same instance, which the retry policy takes for a failure with no response, never a
                // local file's; every byte before the cut was written and counted
                thrown shouldBeSameInstanceAs cut
                RetryPolicy.classify(failed(thrown)) shouldBe RetryClass.NO_RESPONSE
                counter.bytes shouldBe 150_001
                sink.content.contentEquals(data.copyOf(150_001)) shouldBe true
                body.closed shouldBe true
            }
        }

    @Test
    fun `a sink that can't be written is the local file's failure, whatever IOException it threw`() =
        runTest(timeout = 10.seconds) {
            // Given: a sink on storage that filled up, whose error names the partial file, and a body whose close then
            // fails too, with a text that names the host
            val sink = MemorySink().apply {
                failure = IOException("/data/user/0/com.example/files/.a.part: No space left on device")
            }
            val closeFailure = IOException("unexpected end of stream on https://my-app-bucket.s3.amazonaws.com/...")
            val body = Scripted(data, listOf(1_000), closeFailure)

            // When
            val error = shouldThrow<AmplifyS3LocalFileException> {
                copyBody(body, sink, RecordingCounter(null).counter)
            }

            // Then: a local file's error, never a request with no response, with the sink's error redacted under it;
            // the failed close isn't attached to it raw, where a stack trace would print it (D25), and the body closed
            error.message shouldBe "The downloaded file could not be written."
            error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe IOException::class.java.name
            error.suppressed.shouldBeEmpty()
            body.closed shouldBe true
            RetryPolicy.classify(failed(error)) shouldBe RetryClass.LOCAL_FILE
        }

    @Test
    fun `a cancel stops the loop before its next read`() = runTest(timeout = 10.seconds) {
        // Given: a body that never ends, and a sink that cancels the copy as it writes the third chunk
        val reads = mutableListOf<Int>()
        val body = object : ByteStream.SourceStream() {
            override val contentLength: Long? = null

            override fun readFrom(): SdkSource = object : SdkSource {
                override fun read(sink: SdkBuffer, limit: Long): Long {
                    reads += reads.size + 1
                    sink.write(data, 0, 10)
                    return 10
                }

                override fun close() = Unit
            }
        }
        lateinit var copy: Deferred<Long>
        val sink = object : DownloadSink {
            override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
                if (position == 20L) copy.cancel()
            }

            override fun truncate(size: Long) = Unit

            override fun force() = Unit
        }

        // When
        copy = async { copyBody(body, sink, RecordingCounter(null).counter) }

        // Then: it ends with the cancellation, having read nothing after the chunk it was writing
        shouldThrow<CancellationException> { copy.await() }
        reads.size shouldBe 3
    }
}
