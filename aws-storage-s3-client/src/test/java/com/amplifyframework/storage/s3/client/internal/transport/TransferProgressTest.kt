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

import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.io.SdkBuffer
import aws.smithy.kotlin.runtime.io.SdkByteReadChannel
import aws.smithy.kotlin.runtime.io.SdkSource
import com.amplifyframework.storage.s3.client.support.RecordingCounter
import com.amplifyframework.storage.s3.client.support.asThrown
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.File
import java.io.FileNotFoundException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test

/** The counting body (spike J2, gate 4.1-4.5) and the sink's T7 rule, on bodies built here. */
class TransferProgressTest {
    private val payload = ByteArray(1_000) { it.toByte() }

    // A body of [payload] that hands out a fresh source from its start each time it is opened, unless it is one-shot,
    // when every opening gets its one source, which reads on from where it stopped.
    private class Source(
        private val payload: ByteArray,
        override val isOneShot: Boolean,
        override val isDuplex: Boolean = false,
        private val failure: Throwable? = null
    ) : HttpBody.SourceContent() {
        var opens = 0

        override val contentLength: Long = payload.size.toLong()

        private val only: SdkSource by lazy { source() }

        override fun readFrom(): SdkSource {
            opens += 1
            return if (isOneShot) only else source()
        }

        private fun source() = object : SdkSource {
            private var position = 0

            override fun read(sink: SdkBuffer, limit: Long): Long {
                failure?.let { throw it }
                if (position == payload.size) return -1
                val count = minOf(limit, (payload.size - position).toLong()).toInt()
                sink.write(payload, position, count)
                position += count
                return count.toLong()
            }

            override fun close() = Unit
        }
    }

    // Reads [body] to its end once, as OkHttp writes it, and returns the bytes read.
    private fun HttpBody.sendOnce(limit: Long = Long.MAX_VALUE): ByteArray {
        val source = (this as HttpBody.SourceContent).readFrom()
        val buffer = SdkBuffer()
        var read = 0L
        while (read < limit) {
            val count = source.read(buffer, minOf(300, limit - read))
            if (count == -1L) break
            read += count
        }
        source.close()
        return buffer.readByteArray()
    }

    @Test
    fun `a counted source keeps the delegate's length and flags, and opens it again for each pass`() {
        // Given: a replayable body and a one-shot duplex one
        val replayable = Source(payload, isOneShot = false)
        val oneShot = Source(payload, isOneShot = true, isDuplex = true)

        // When
        val counted = countedBody(replayable, RecordingCounter(null).counter).shouldNotBeNull()
        val countedOneShot = countedBody(oneShot, RecordingCounter(null).counter).shouldNotBeNull()
        val bytes = List(2) { counted.sendOnce() }

        // Then: OkHttp sees what it would have, so it resends the replayable body and never the one-shot one, and each
        // pass reads the delegate afresh, which V2's wrapper doesn't
        counted.contentLength shouldBe 1_000
        counted.isOneShot shouldBe false
        counted.isDuplex shouldBe false
        countedOneShot.isOneShot shouldBe true
        countedOneShot.isDuplex shouldBe true
        bytes.forEach { it.contentEquals(payload) shouldBe true }
        replayable.opens shouldBe 2
    }

    @Test
    fun `a resend counts the largest pass, never the sum, and every read still signals`() {
        // Given: a replayable body whose first pass is cut after 600 bytes, as a stale pooled connection's is
        val recording = RecordingCounter(1_000)
        val counted = countedBody(Source(payload, isOneShot = false), recording.counter).shouldNotBeNull()

        // When: the first pass sends 600 bytes, then OkHttp sends the body again, whole
        counted.sendOnce(limit = 600)
        val afterFirst = recording.bytes
        counted.sendOnce()

        // Then: 600 after the first pass, and 1,000 at the end, never 1,600 or the payload early; each 300-byte read
        // posted, the second pass's first two at the first pass's 600, so a stall watchdog sees the bytes move
        afterFirst shouldBe 600
        recording.bytes shouldBe 1_000
        recording.posted shouldBe listOf(300L, 600L, 600L, 600L, 900L, 1_000L)
    }

    @Test
    fun `a one-shot body opened twice counts on in the same pass`() {
        // Given: a one-shot body, which hands out its one source, read 400 bytes, then opened again for 400 more
        val recording = RecordingCounter(1_000)
        val counted = countedBody(Source(payload, isOneShot = true), recording.counter).shouldNotBeNull()

        // When
        val first = counted.sendOnce(limit = 400)
        val second = counted.sendOnce(limit = 400)

        // Then: one pass of 800 bytes, not two of 400, over the body's bytes 0 to 799
        recording.bytes shouldBe 800
        (first + second).contentEquals(payload.copyOf(800)) shouldBe true
    }

    @Test
    fun `every body the transport sends gives its whole payload each time it is opened, as a resend opens it again`() {
        // Given: a whole array, wrapped as the interceptor wraps ByteStream.fromBytes, an array's region and a file's
        // region, each made as the transport makes them
        val data = ByteArray(1_010) { (it * 7).toByte() }
        val file = File.createTempFile("region", ".bin").apply {
            deleteOnExit()
            writeBytes(data)
        }
        val expected = data.copyOfRange(10, 1_010)
        val whole = countedBody(HttpBody.fromBytes(expected), RecordingCounter(1_000).counter).shouldNotBeNull()
        val streams = listOf(
            "array region" to UploadBody.Bytes(data, 10, 1_000).toByteStream(),
            "file region" to UploadBody.FileRegion(file, 10, 1_009).toByteStream()
        )

        // When / Then: two passes, each of the whole payload from its first byte
        withClue("whole array") { List(2) { whole.sendOnce() }.forEach { it.contentEquals(expected) shouldBe true } }
        streams.forEach { (kind, stream) ->
            withClue(kind) {
                val source = stream.shouldBeInstanceOf<ByteStream.SourceStream>()
                source.isOneShot shouldBe false
                List(2) { source.readFrom().readAll() }.forEach { it.contentEquals(expected) shouldBe true }
            }
        }
    }

    // Reads [this] source to its end in 300-byte reads, and closes it.
    private fun SdkSource.readAll(): ByteArray {
        val buffer = SdkBuffer()
        while (read(buffer, 300) != -1L) Unit
        close()
        return buffer.readByteArray()
    }

    @Test
    fun `an in-memory body becomes a replayable source over the same bytes, and nothing else goes uncounted`() {
        // Given: an array body, as ByteStream.fromBytes makes, an empty body, and a channel body
        val bytes = HttpBody.fromBytes(payload)
        val channel = object : HttpBody.ChannelContent() {
            override fun readFrom(): SdkByteReadChannel = error("not read")
        }
        val recording = RecordingCounter(1_000)

        // When
        val counted = countedBody(bytes, recording.counter).shouldNotBeNull()
        val sent = counted.sendOnce()

        // Then: the same length and bytes, replayable, and counted; the empty body has nothing to count, and a channel
        // body, which the transport never sends, isn't wrapped
        counted.shouldBeInstanceOf<HttpBody.SourceContent>()
        counted.contentLength shouldBe 1_000
        counted.isOneShot shouldBe false
        sent.contentEquals(payload) shouldBe true
        recording.bytes shouldBe 1_000
        countedBody(HttpBody.Empty, recording.counter).shouldBeNull()
        countedBody(channel, recording.counter).shouldBeNull()
    }

    @Test
    fun `a delegate's failure passes through as it is`() {
        // Given: a file region whose file vanished, read by OkHttp
        val missing = FileNotFoundException("/data/user/0/com.example/files/a.jpg (No such file or directory)")
        val counted = countedBody(Source(payload, isOneShot = false, failure = missing), RecordingCounter(null).counter)

        // When / Then: the same instance, so the retry policy finds it in the chain and calls it a local file's
        shouldThrow<FileNotFoundException> { counted.shouldNotBeNull().sendOnce() } shouldBeSameInstanceAs missing
    }

    @Test
    fun `a call that returned keeps its value though its coroutine was cancelled meanwhile`() =
        runTest(timeout = 10.seconds) {
            // Given: calls that cancel their own coroutine and then return, as a stop landing just as a 2xx arrives
            // does, one through withSink and one through a plain withContext
            val counter = RecordingCounter(null).counter
            var kept: String? = null
            var lost: String? = null
            var lostWith: Throwable? = null

            // When
            launch {
                val job = checkNotNull(currentCoroutineContext()[Job])
                kept = withSink(counter) { sink ->
                    sink.counter shouldBeSameInstanceAs counter
                    currentCoroutineContext()[ProgressSink] shouldBeSameInstanceAs sink
                    job.cancel()
                    "2xx"
                }
            }.join()
            launch {
                val job = checkNotNull(currentCoroutineContext()[Job])
                try {
                    lost = withContext(ProgressSink(counter)) {
                        job.cancel()
                        "2xx"
                    }
                } catch (e: CancellationException) {
                    lostWith = e
                }
            }.join()

            // Then: withSink returned the call's value (T7); withContext replaced it with the cancellation
            kept shouldBe "2xx"
            lost.shouldBeNull()
            lostWith.shouldBeInstanceOf<CancellationException>()
        }

    @Test
    fun `a call stopped once its result was in the sink returns that result, which the SDK's own scope would drop`() =
        runTest(timeout = 10.seconds) {
            // Given: a call that records its result in the sink, as the interceptor's last hook does for an upload and
            // getObject does for a download, then is cancelled before it returns, as the SDK's scope ends it
            val counter = RecordingCounter(null).counter
            var kept: String? = null

            // When
            val job = launch {
                val attempt = checkNotNull(currentCoroutineContext()[Job])
                kept = withSink(counter) { sink ->
                    sink.result = Returned("2xx")
                    attempt.cancel()
                    kotlinx.coroutines.yield()
                    "never"
                }
            }
            job.join()

            // Then: the recorded result, from a stopped call (T7)
            job.isCancelled shouldBe true
            kept shouldBe "2xx"
        }

    @Test
    fun `a call that didn't return rethrows its failure or its cancellation`() = runTest(timeout = 10.seconds) {
        // Given: a call that fails, and one whose coroutine is cancelled before it returns
        val counter = RecordingCounter(null).counter
        val failure = IllegalStateException("A bug.")

        // When / Then
        shouldThrow<IllegalStateException> { withSink(counter) { throw failure } }.asThrown() shouldBeSameInstanceAs
            failure
        var cancelled: Throwable? = null
        launch {
            try {
                withSink(counter) {
                    checkNotNull(currentCoroutineContext()[Job]).cancel()
                    kotlinx.coroutines.yield()
                    "never"
                }
            } catch (e: CancellationException) {
                cancelled = e
            }
        }.join()
        cancelled.shouldBeInstanceOf<CancellationException>()
    }
}
