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

import aws.sdk.kotlin.services.s3.model.S3Exception
import aws.smithy.kotlin.runtime.http.HttpErrorCode
import aws.smithy.kotlin.runtime.http.HttpException
import com.amplifyframework.storage.s3.client.internal.errors.httpResponse
import com.amplifyframework.storage.s3.client.internal.policy.RetryClass
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.support.MIB
import com.amplifyframework.storage.s3.client.support.RecordingCounter
import com.amplifyframework.storage.s3.client.support.UploadCutServer
import com.amplifyframework.storage.s3.client.support.WireClient
import com.amplifyframework.storage.s3.client.support.asThrown
import com.amplifyframework.storage.s3.client.support.failed
import com.amplifyframework.storage.s3.client.support.payload
import com.amplifyframework.storage.s3.client.support.randomFile
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.uploaded
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Upload progress as spike J2 measured it (D46, gate 4.1-4.5, 4.21): bytes counted as OkHttp takes them, after every
 * read the SDK makes first, one pass per write and the largest pass reported, clamped to the payload. Over http://,
 * where the SDK reads a small body for its SHA-256 too, against the SDK's own OkHttp engine on 127.0.0.1.
 */
@RunWith(RobolectricTestRunner::class)
class TransmitCountingTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private enum class Call { PUT, PART }

    // One upload of [body] as [call], counted by [recording], a counter of its own unless given, which is returned.
    private suspend fun WireClient.send(
        call: Call,
        body: UploadBody,
        recording: RecordingCounter = RecordingCounter(body.length)
    ): RecordingCounter {
        when (call) {
            Call.PUT -> transport.putObject(
                PutRequest(target(), null, emptyMap(), null, body.length),
                body,
                recording.counter
            )
            Call.PART ->
                transport.uploadPart(PartRequest(target(), "upload-1", 1, body.length), body, recording.counter)
        }
        return recording
    }

    private fun File.region() = UploadBody.FileRegion(this, 0, length() - 1)

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    @Test
    fun `each payload byte is counted once at every size, though the SDK read small bodies before sending them`() =
        runTest(timeout = 100.seconds) {
            WireClient().use { wire ->
                // Given: PutObject and UploadPart of files around 1 MiB, where the SDK stops pre-reading and starts
                // aws-chunked framing, and at 5 MiB
                val sizes = listOf(0L, 1, MIB - 1, MIB, MIB + 1, 5 * MIB)
                Call.entries.forEach { call ->
                    sizes.forEach { size ->
                        withClue("$call of $size bytes") {
                            val file = randomFile(size)
                            wire.server.enqueue(uploaded(bodySize = size))

                            // When
                            val recording = wire.send(call, file.region())

                            // Then: the server got the payload byte for byte; the count is the payload, never the
                            // pre-reads (a ≤ 1 MiB body's payload hash, which proves the SDK read it while signing,
                            // and a PutObject's CRC32), which would reach the payload before the send's own pass
                            // began, nor aws-chunked framing, which the wire's length shows
                            val request = wire.request()
                            val bytes = file.readBytes()
                            request.payload().contentEquals(bytes) shouldBe true
                            recording.bytes shouldBe size
                            if (size in 1..MIB) {
                                request.headers["x-amz-content-sha256"] shouldBe sha256(bytes)
                                if (call == Call.PUT) request.headers["x-amz-checksum-crc32"].shouldNotBeNull()
                                recording.posted.indexOfFirst { it == size } shouldBe recording.posted.lastIndex
                            }
                            if (size > MIB) {
                                request.headers["Content-Encoding"] shouldBe "aws-chunked"
                                request.headers["x-amz-decoded-content-length"] shouldBe size.toString()
                                request.bodySize shouldBeGreaterThan size
                            }
                            recording.posted.zipWithNext().all { (a, b) -> b >= a } shouldBe true
                        }
                    }
                }
            }
        }

    @Test
    fun `every body the transport sends is counted, an in-memory one included`() = runTest(timeout = 100.seconds) {
        WireClient().use { wire ->
            // Given: a file region, a whole array, which the SDK sends as HttpBody.Bytes, and an array's region, at 1
            // MiB, 1 MiB + 1 and 5 MiB (gate 4.3)
            listOf(MIB, MIB + 1, 5 * MIB).forEach { size ->
                val data = Random(size.toInt()).nextBytes((size + 10).toInt())
                val file = File.createTempFile("region", ".bin").apply {
                    deleteOnExit()
                    writeBytes(data)
                }
                val bodies = listOf(
                    "file region" to UploadBody.FileRegion(file, 10, 10 + size - 1),
                    "whole array" to UploadBody.Bytes(data.copyOfRange(10, (10 + size).toInt()), 0, size.toInt()),
                    "array region" to UploadBody.Bytes(data, 10, size.toInt())
                )
                bodies.forEach { (kind, body) ->
                    withClue("$kind of $size bytes") {
                        wire.server.enqueue(uploaded(bodySize = size))

                        // When
                        val recording = wire.send(Call.PUT, body)

                        // Then: the payload sent and counted; a whole array always as Content-Length
                        val request = wire.request()
                        request.payload().contentEquals(data.copyOfRange(10, (10 + size).toInt())) shouldBe true
                        recording.bytes shouldBe size
                        if (kind == "whole array") request.headers["Content-Length"] shouldBe size.toString()
                    }
                }
            }
        }
    }

    @Test
    fun `a small body resent after a whole pass counts the payload once`() = runTest(timeout = 60.seconds) {
        WireClient().use { wire ->
            // Given: a pooled connection that S3 closes after reading the next request whole, which OkHttp sends
            // again on a new connection (PRB-A:E4)
            wire.server.enqueue(uploaded())
            wire.send(Call.PUT, randomFile(10).region())
            wire.server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
            wire.server.enqueue(uploaded("\"resent\""))
            val before = wire.server.requestCount

            // When: counted with no clamp, so two passes summed would show as twice the payload
            val recording = wire.send(Call.PUT, randomFile(MIB).region(), RecordingCounter(null))

            // Then: the server read it twice, and the count is the payload, never twice it
            wire.server.requestCount shouldBe before + 2
            recording.bytes shouldBe MIB
            recording.posted.all { it <= MIB } shouldBe true
        }
    }

    @Test
    fun `a small body resent after part of a pass never shows the whole payload early`() =
        runTest(timeout = 60.seconds) {
            // Given: a server that reads a quarter of the second request on a connection and closes it, so OkHttp sends
            // that request again on a new connection, and a counter that holds OkHttp's writer past the cut until the
            // server has closed, so the first pass ends short whatever the kernel's buffers could take
            UploadCutServer(cutAfter = MIB / 4).use { server ->
                WireClient(server.port).use { wire ->
                    wire.send(Call.PUT, randomFile(10).region())
                    val late = AtomicBoolean()

                    // When
                    val recording = wire.send(Call.PUT, randomFile(MIB).region(), server.holdingCounter(MIB, late))

                    // Then: the count reached the payload only with the resend's last read, where a sum clamped to
                    // the payload (PR 17's counter) would have shown it with most of the resend to send; it never fell
                    withClue(server.log.toString()) {
                        server.awaitCut() shouldBe true
                        late.get() shouldBe false
                        server.log.any { it.startsWith("connection 1") } shouldBe true
                        recording.bytes shouldBe MIB
                        recording.posted.indexOfFirst { it == MIB } shouldBe recording.posted.lastIndex
                        recording.posted.zipWithNext().all { (a, b) -> b >= a } shouldBe true
                    }
                }
            }
        }

    @Test
    fun `a body over 1 MiB is never resent, so a stale connection fails the call with no response`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: aws-chunked bodies, one-shot to OkHttp, each on a pooled connection that S3 closes after
                // reading the request (spike J2)
                listOf(MIB + 1, 5 * MIB).forEach { size ->
                    withClue(size) {
                        wire.server.enqueue(uploaded())
                        wire.send(Call.PUT, randomFile(10).region())
                        wire.server.enqueue(
                            MockResponse.Builder()
                                .apply { if (size >= 2 * MIB) add100Continue() }
                                .onResponseStart(SocketEffect.CloseSocket())
                                .build()
                        )
                        val before = wire.server.requestCount

                        // When
                        val thrown = runCatching { wire.send(Call.PART, randomFile(size).region()) }.exceptionOrNull()

                        // Then: one request, and OkHttp's end of stream, which the policy counts as no response
                        val error = thrown.shouldNotBeNull().asThrown().shouldBeInstanceOf<HttpException>()
                        error.errorCode shouldBe HttpErrorCode.CONNECTION_CLOSED
                        error.cause.shouldBeInstanceOf<IOException>().message.orEmpty() shouldStartWith
                            "unexpected end of stream on "
                        RetryPolicy.classify(failed(error)) shouldBe RetryClass.NO_RESPONSE
                        wire.server.requestCount shouldBe before + 1
                    }
                }
            }
        }

    @Test
    fun `a body over 1 MiB cut halfway fails with the broken connection, unsent again`() =
        runTest(timeout = 60.seconds) {
            // Given: a server that reads half of the second request on a connection and closes it, while the writer is
            // held past the cut, so the body can't have gone whole into the kernel's buffers
            UploadCutServer(cutAfter = MIB / 2).use { server ->
                WireClient(server.port).use { wire ->
                    wire.send(Call.PUT, randomFile(10).region())
                    val late = AtomicBoolean()

                    // When
                    val thrown = runCatching {
                        wire.send(Call.PART, randomFile(3 * MIB).region(), server.holdingCounter(3 * MIB, late))
                    }.exceptionOrNull()

                    // Then: the engine's failure over the socket's, with no response, and no second connection
                    server.awaitCut() shouldBe true
                    late.get() shouldBe false
                    val error = thrown.shouldNotBeNull().asThrown().shouldBeInstanceOf<HttpException>()
                    generateSequence<Throwable>(error) { it.cause }.any { it is SocketException } shouldBe true
                    RetryPolicy.classify(failed(error)) shouldBe RetryClass.NO_RESPONSE
                    server.log.none { it.startsWith("connection 1") } shouldBe true
                }
            }
        }

    @Test
    fun `a refusal before 100 Continue counts nothing, and each attempt counts from 0`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: S3's 403 to a 5 MiB part before it asks for the body, then two uploads with a counter each
                wire.server.enqueue(
                    MockResponse.Builder()
                        .code(403)
                        .doNotReadRequestBody()
                        .setHeader("Content-Type", "application/xml")
                        .body(s3ErrorXml("AccessDenied", "Access Denied"))
                        .build()
                )
                val file = randomFile(5 * MIB)

                // When
                val refused = RecordingCounter(5 * MIB)
                val error = runCatching {
                    wire.transport.uploadPart(
                        PartRequest(wire.target(), "u", 1, 5 * MIB),
                        file.region(),
                        refused.counter
                    )
                }.exceptionOrNull()
                wire.server.enqueue(uploaded(bodySize = 5 * MIB))
                wire.server.enqueue(uploaded(bodySize = 5 * MIB))
                val first = wire.send(Call.PART, file.region())
                val second = wire.send(Call.PART, file.region())

                // Then: the body was never sent, so nothing counted; each later attempt counted the payload from 0
                error.shouldNotBeNull().asThrown().shouldBeInstanceOf<S3Exception>().httpResponse.shouldNotBeNull()
                    .status.value shouldBe 403
                wire.request().headers["Expect"] shouldBe "100-continue"
                refused.bytes shouldBe 0
                refused.posted.firstOrNull().shouldBeNull()
                first.bytes shouldBe 5 * MIB
                second.bytes shouldBe 5 * MIB
            }
        }
}
