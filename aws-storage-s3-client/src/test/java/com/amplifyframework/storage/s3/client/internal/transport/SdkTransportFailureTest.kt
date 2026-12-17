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

import aws.smithy.kotlin.runtime.client.ResponseInterceptorContext
import aws.smithy.kotlin.runtime.http.Headers
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpErrorCode
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.interceptors.HttpInterceptor
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.io.EOFException
import aws.smithy.kotlin.runtime.io.SdkBuffer
import aws.smithy.kotlin.runtime.io.SdkSource
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.policy.RetryClass
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.LOOPBACK
import com.amplifyframework.storage.s3.client.support.MIB
import com.amplifyframework.storage.s3.client.support.MemorySink
import com.amplifyframework.storage.s3.client.support.RecordingCounter
import com.amplifyframework.storage.s3.client.support.WireClient
import com.amplifyframework.storage.s3.client.support.asThrown
import com.amplifyframework.storage.s3.client.support.failed
import com.amplifyframework.storage.s3.client.support.randomFile
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.uploaded
import io.kotest.assertions.withClue
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ProtocolException
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import mockwebserver3.SocketEffect
import okio.Buffer
import okio.BufferedSink
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * How the transport's requests fail and stop (§5.6, §5.7): GetObject bodies cut short as spike J3 measured them, a
 * download sink that fails, and how long a cancel takes in each phase (spike S10), in real time, against the SDK's own
 * OkHttp engine on 127.0.0.1.
 */
@RunWith(RobolectricTestRunner::class)
class SdkTransportFailureTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val objectBytes = Random(11).nextBytes(300_000)

    // A body that writes [bytes] and then ends, though its length says [declared]: a connection cut mid-body.
    private class ShortBody(private val declared: Long, private val bytes: ByteArray) : MockResponseBody {
        override val contentLength: Long = declared

        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
            sink.flush()
        }
    }

    // A body that writes [prefix], then waits for [release] before ending short: a stalled connection.
    private class StalledBody(private val prefix: ByteArray, private val release: CountDownLatch) : MockResponseBody {
        override val contentLength: Long = prefix.size * 4L

        override fun writeTo(sink: BufferedSink) {
            sink.write(prefix)
            sink.flush()
            release.await(30, TimeUnit.SECONDS)
        }
    }

    // What one GetObject of [range] into [sink] threw; null if it returned.
    private suspend fun WireClient.download(range: S3ByteRange? = null, sink: MemorySink, counter: RecordingCounter) =
        runCatching { transport.getObject(GetRequest(target(), range, null), sink, counter.counter) }.exceptionOrNull()

    @Test
    fun `a body cut short fails at the next read with OkHttp's own error, after every byte that came`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: a 200 of 300,000 bytes cut after 150,001, a 206 of bytes 100,000 to 199,999 one byte short,
                // and a chunked body cut mid-stream, each followed by a shutdown of the connection (spike J3)
                wire.server.enqueue(
                    MockResponse.Builder()
                        .code(200)
                        .setHeader("ETag", "\"pin\"")
                        .setHeader("Content-Length", objectBytes.size)
                        .body(ShortBody(objectBytes.size.toLong(), objectBytes.copyOf(150_001)))
                        .onResponseEnd(SocketEffect.ShutdownConnection)
                        .build()
                )
                wire.server.enqueue(
                    MockResponse.Builder()
                        .code(206)
                        .setHeader("Content-Range", "bytes 100000-199999/300000")
                        .setHeader("Content-Length", 100_000)
                        .body(ShortBody(100_000, objectBytes.copyOfRange(100_000, 199_999)))
                        .onResponseEnd(SocketEffect.ShutdownConnection)
                        .build()
                )
                wire.server.enqueue(
                    MockResponse.Builder()
                        .code(200)
                        .chunkedBody(Buffer().write(objectBytes), 65_536)
                        .onResponseBody(SocketEffect.ShutdownConnection)
                        .build()
                )
                val cases = listOf(
                    Triple(null, 150_001, 0),
                    Triple(S3ByteRange.Closed(100_000, 199_999), 99_999, 100_000),
                    Triple(null, -1, 0)
                )
                val statuses = listOf(200, 206, 200)

                // When / Then: each threw OkHttp's ProtocolException, wrapped as SDK_UNKNOWN, which the policy counts
                // as no response and the mapper as a network problem; the response was reported all the same, and
                // every byte that came is in the sink, at its place
                cases.forEachIndexed { index, (range, expected, from) ->
                    withClue(index) {
                        val sink = MemorySink()
                        val counter = RecordingCounter(null)
                        val error = wire.download(range, sink, counter).shouldNotBeNull().asThrown()
                        counter.counter.takeResponse().shouldNotBeNull().status shouldBe statuses[index]
                        val engine = error.shouldBeInstanceOf<HttpException>()
                        engine.errorCode shouldBe HttpErrorCode.SDK_UNKNOWN
                        engine.cause.shouldBeInstanceOf<ProtocolException>().message shouldBe "unexpected end of stream"
                        RetryPolicy.classify(failed(error)) shouldBe RetryClass.NO_RESPONSE
                        RetryPolicy.mapped(failed(error), S3Action.DOWNLOAD).message shouldBe
                            "A network problem stopped the request. It may not have reached S3."
                        val got = sink.content
                        if (expected >= 0) got.size shouldBe expected
                        got.contentEquals(objectBytes.copyOfRange(from, from + got.size)) shouldBe true
                        counter.bytes shouldBe got.size.toLong()
                    }
                }
            }
        }

    @Test
    fun `a body the SDK's length check finds short, as over h2, is a failure with no response, not a local file's`() =
        runTest(timeout = 60.seconds) {
            // Given: a 200 whose Content-Length says 300,000 and whose body ends after 150,001 bytes without an error,
            // as OkHttp's source does over h2 (spike J3), so the SDK's ResponseLengthValidationInterceptor reports it
            val engine = CapturingHttpEngine {
                HttpResponse(
                    HttpStatusCode.OK,
                    Headers { append("Content-Length", objectBytes.size.toString()) },
                    object : HttpBody.SourceContent() {
                        override val contentLength: Long = objectBytes.size.toLong()

                        override fun readFrom(): SdkSource = ShortSource(objectBytes.copyOf(150_001))
                    }
                )
            }
            val client = testClient(engine = engine)
            val transport = client.core.context.transport
            val sink = MemorySink()
            val counter = RecordingCounter(null)

            // When
            val target = ObjectTarget(client.core.context.buckets.scope(null, false), "a.bin", false)
            val error = runCatching {
                transport.getObject(GetRequest(target, null, null), sink, counter.counter)
            }.exceptionOrNull().shouldNotBeNull().asThrown()

            // Then: the SDK's own EOFException, unwrapped, which the loop throws as the network's, never as the sink's
            error.shouldBeInstanceOf<EOFException>().message shouldBe "Expected 300000 bytes but received 150001 " +
                "bytes. The connection may have been closed prematurely."
            RetryPolicy.classify(failed(error)) shouldBe RetryClass.NO_RESPONSE
            sink.content.size shouldBe 150_001
        }

    private class ShortSource(private val bytes: ByteArray) : SdkSource {
        private var position = 0

        override fun read(sink: SdkBuffer, limit: Long): Long {
            if (position == bytes.size) return -1
            val count = minOf(limit, (bytes.size - position).toLong()).toInt()
            sink.write(bytes, position, count)
            position += count
            return count.toLong()
        }

        override fun close() = Unit
    }

    @Test
    fun `a sink that can't be written fails the download as a local file, not the network`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: a whole object, and a sink on storage that filled up
                wire.server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(objectBytes)).build())
                val sink = MemorySink().apply { failure = IOException("No space left on device") }

                // When
                val error = wire.download(sink = sink, counter = RecordingCounter(null)).shouldNotBeNull().asThrown()

                // Then
                error.shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
                    "The downloaded file could not be written."
                RetryPolicy.classify(failed(error)) shouldBe RetryClass.LOCAL_FILE
            }
        }

    // How long cancelAndJoin takes once [started] says the call is where the test wants it, in real time.
    private suspend fun cancelTime(call: suspend () -> Unit, started: suspend () -> Unit): Duration =
        withContext(Dispatchers.Default) {
            val job: Job = launch { call() }
            withTimeout(20.seconds) { started() }
            val start = System.nanoTime()
            job.cancelAndJoin()
            (System.nanoTime() - start).nanoseconds
        }

    @Test
    fun `a cancel stops a call at once while it waits for headers, sends its body, or copies a flowing body`() =
        runTest(timeout = 100.seconds) {
            WireClient().use { wire ->
                // Given: a HEAD whose answer is 5 s away; a 20 MiB PutObject whose body S3 doesn't read; and a body
                // that comes 64 KiB every 100 ms
                wire.server.enqueue(MockResponse.Builder().code(200).headersDelay(5, TimeUnit.SECONDS).build())
                wire.server.enqueue(
                    MockResponse.Builder()
                        .add100Continue()
                        .doNotReadRequestBody()
                        .headersDelay(5, TimeUnit.SECONDS)
                        .build()
                )
                wire.server.enqueue(
                    MockResponse.Builder()
                        .code(200)
                        .body(Buffer().write(ByteArray(10 * MIB.toInt())))
                        .throttleBody(64 * 1024L, 100, TimeUnit.MILLISECONDS)
                        .build()
                )
                val file = randomFile(20 * MIB)
                val upload = RecordingCounter(20 * MIB)
                val download = RecordingCounter(null)

                // When
                val headers = cancelTime(
                    { wire.transport.headObject(HeadRequest(wire.target())) },
                    { wire.request() }
                )
                val body = cancelTime(
                    {
                        wire.transport.putObject(
                            PutRequest(wire.target(), null, emptyMap(), null, 20 * MIB),
                            UploadBody.FileRegion(file, 0, 20 * MIB - 1),
                            upload.counter
                        )
                    },
                    { while (upload.bytes == 0L) delay(10.milliseconds) }
                )
                val copy = cancelTime(
                    { wire.transport.getObject(GetRequest(wire.target(), null, null), MemorySink(), download.counter) },
                    { while (download.bytes == 0L) delay(10.milliseconds) }
                )

                // Then: each well within a second; S10 measured 1-46 ms, 1-3 ms and 121-174 ms on emulators
                listOf(headers, body, copy).forEach { it shouldBeLessThan 2.seconds }
                upload.bytes shouldBeLessThan 20 * MIB
            }
        }

    @Test
    fun `a cancel of a copy stalled mid-body returns only when the engine's read times out`() =
        runTest(timeout = 100.seconds) {
            // Given: an engine whose socket read timeout is 2 s, and a body that stalls after 128 KiB (spike S10)
            val release = CountDownLatch(1)
            WireClient { httpClient { socketReadTimeout = 2.seconds } }.use { wire ->
                try {
                    wire.server.enqueue(
                        MockResponse.Builder().code(200).body(StalledBody(ByteArray(128 * 1024), release)).build()
                    )
                    val download = RecordingCounter(null)

                    // When: the copy is cancelled once the 128 KiB arrived
                    val request = GetRequest(wire.target(), null, null)
                    val elapsed = cancelTime(
                        { wire.transport.getObject(request, MemorySink(), download.counter) },
                        { while (download.bytes < 128 * 1024) delay(10.milliseconds) }
                    )

                    // Then: the blocked read ignored the cancel until it timed out, about 2 s after the last byte
                    elapsed shouldBeGreaterThan 1.seconds
                    elapsed shouldBeLessThan 10.seconds
                } finally {
                    release.countDown()
                }
            }
        }

    /** Cancels [job] in the SDK's last hook once its call has S3's 2xx: a stop that lands just after it came. */
    private class StopAfterExecution : HttpInterceptor {
        @Volatile
        var job: Job? = null

        override fun readAfterExecution(context: ResponseInterceptorContext<Any, Any, HttpRequest?, HttpResponse?>) {
            if (context.response.isSuccess) job?.cancel()
        }
    }

    // What [call] returned in a coroutine of its own that [stop] may cancel, and whether it ended cancelled.
    private suspend fun <T> stoppable(stop: (Job) -> Unit, call: suspend () -> T): Pair<T?, Boolean> = coroutineScope {
        var value: T? = null
        val job = launch(start = CoroutineStart.LAZY) { value = call() }
        stop(job)
        job.start()
        job.join()
        value to job.isCancelled
    }

    @Test
    fun `an upload stopped once S3's 2xx came returns it, though the SDK's own scope ends with the cancellation`() =
        runTest(timeout = 60.seconds) {
            // Given: a hook that stops the attempt after the SDK has S3's 200 for a PutObject and for a part (T7)
            val stop = StopAfterExecution()
            WireClient(configure = { interceptors += stop }).use { wire ->
                wire.server.enqueue(uploaded("\"put\""))
                wire.server.enqueue(uploaded("\"part\""))
                val body = UploadBody.FileRegion(randomFile(10), 0, 9)

                // When
                val put = stoppable({ stop.job = it }) {
                    val request = PutRequest(wire.target(), null, emptyMap(), null, 10)
                    wire.transport.putObject(request, body, RecordingCounter(10).counter)
                }
                val part = stoppable({ stop.job = it }) {
                    val request = PartRequest(wire.target(), "u", 1, 10)
                    wire.transport.uploadPart(request, body, RecordingCounter(10).counter)
                }

                // Then: both attempts were stopped, and both returned S3's answer, which wins (T7, §5.5)
                put shouldBe (PutOutcome("\"put\"", null) to true)
                part shouldBe ("\"part\"" to true)
                wire.server.requestCount shouldBe 2
            }
        }

    @Test
    fun `a download stopped once its body was copied returns it, as it closes the response`() =
        runTest(timeout = 60.seconds) {
            // Given: a whole object whose body cancels the attempt as the copy loop closes it, after its last byte
            val job = AtomicReference<Job?>()
            val engine = CapturingHttpEngine {
                HttpResponse(
                    HttpStatusCode.OK,
                    Headers {
                        append("Content-Length", "100")
                        append("ETag", "\"pin\"")
                    },
                    object : HttpBody.SourceContent() {
                        override val contentLength: Long = 100

                        override fun readFrom(): SdkSource = object : SdkSource {
                            private val bytes = ShortSource(objectBytes.copyOf(100))

                            override fun read(sink: SdkBuffer, limit: Long): Long = bytes.read(sink, limit)

                            override fun close() {
                                job.get()?.cancel()
                            }
                        }
                    }
                )
            }
            val client = testClient(engine = engine)
            val target = ObjectTarget(client.core.context.buckets.scope(null, false), "a.bin", false)
            val sink = MemorySink()

            // When
            val (outcome, stopped) = stoppable({ job.set(it) }) {
                client.core.context.transport.getObject(
                    GetRequest(target, null, null),
                    sink,
                    RecordingCounter(null).counter
                )
            }

            // Then: the attempt was stopped, and its whole body, already in the sink, came back as its outcome (T7)
            stopped shouldBe true
            outcome.shouldNotBeNull().bytes shouldBe 100
            outcome.response.eTag shouldBe "\"pin\""
            sink.content.contentEquals(objectBytes.copyOf(100)) shouldBe true
        }

    /** Opens files as a body does, counting the handles opened and closed. */
    private class CountingFiles {
        val opened = AtomicInteger()
        val closed = AtomicInteger()

        fun open(file: File): RandomAccessFile = object : RandomAccessFile(file, "r") {
            private val once = AtomicBoolean()

            override fun close() {
                if (once.compareAndSet(false, true)) closed.incrementAndGet()
                super.close()
            }
        }.also { opened.incrementAndGet() }
    }

    @Test
    fun `a body over 1 MiB that is never sent leaves no file open, refused, unconnected or stopped`() =
        runTest(timeout = 60.seconds) {
            // Given: 3 MiB parts, which the SDK opens when it signs them, aws-chunked; S3's 403 before it asks for
            // the body, a port nothing listens on, and S3 holding its answer until the attempt is stopped
            val file = randomFile(3 * MIB)
            val body = UploadBody.FileRegion(file, 0, 3 * MIB - 1)
            val request = { wire: WireClient -> PartRequest(wire.target(), "u", 1, 3 * MIB) }
            val refusal = MockResponse.Builder()
                .code(403)
                .doNotReadRequestBody()
                .setHeader("Content-Type", "application/xml")
                .body(s3ErrorXml("AccessDenied", "Access Denied"))
                .build()
            val closedPort = ServerSocket(0, 1, LOOPBACK).use { it.localPort }

            // When / Then: each attempt ends, and every handle it opened was closed, before any GC
            WireClient().use { wire ->
                val files = CountingFiles()
                val transport = SdkTransport(wire.client.core.context.clients, files::open)
                wire.server.enqueue(refusal)
                runCatching { transport.uploadPart(request(wire), body, RecordingCounter(null).counter) }
                    .exceptionOrNull().shouldNotBeNull()
                withClue("refused") { files.handles() }
            }
            WireClient(closedPort).use { wire ->
                val files = CountingFiles()
                val transport = SdkTransport(wire.client.core.context.clients, files::open)
                runCatching { transport.uploadPart(request(wire), body, RecordingCounter(null).counter) }
                    .exceptionOrNull().shouldNotBeNull()
                withClue("unconnected") { files.handles() }
            }
            WireClient().use { wire ->
                val files = CountingFiles()
                val transport = SdkTransport(wire.client.core.context.clients, files::open)
                wire.server.enqueue(
                    MockResponse.Builder().doNotReadRequestBody().headersDelay(5, TimeUnit.SECONDS).build()
                )
                cancelTime(
                    { transport.uploadPart(request(wire), body, RecordingCounter(null).counter) },
                    { wire.request() }
                )
                withClue("stopped") { files.handles() }
            }
        }

    // Every handle opened was closed, and at least one was opened, to check the file.
    private fun CountingFiles.handles() {
        (opened.get() to closed.get()).let { (opened, closed) ->
            opened shouldBeGreaterThan 0
            closed shouldBe opened
        }
    }

    @Test
    fun `the missing upload ID and part ETag errors name no key and carry no cause`() {
        // Given / When: the transport's errors for a Create without its upload ID and a part without its ETag, as the
        // retry policy fails a request with them
        val errors = listOf(TransportErrors.missingUploadId(), TransportErrors.missingPartETag()).map { error ->
            RetryPolicy.mapped(failed(error), S3Action.UPLOAD).also { it shouldBeSameInstanceAs error }
        }

        // Then: Swift's unknown errors, their texts fixed phrases, with nothing underneath to print
        // (MultipartUploadMachineTests.swift:871-893)
        errors.map { it.shouldBeInstanceOf<AmplifyS3UnknownException>().message } shouldBe listOf(
            "S3 created the multipart upload without returning its upload ID.",
            "S3 took a part of the upload without returning its ETag."
        )
        errors.forEach {
            it.recoverySuggestion shouldBe "Start the upload again."
            it.cause shouldBe null
        }
    }
}
