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
package com.amplifyframework.storage.s3.client

import aws.smithy.kotlin.runtime.time.ParseException
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.support.WireClient
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.beInstanceOf
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.time.DateTimeException
import kotlin.random.Random
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import mockwebserver3.SocketEffect
import okio.Buffer
import okio.BufferedSink
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * downloadFile end to end, in real time, through the client's own runtime and SDK transport, into a temporary
 * directory, against MockWebServer 5 on 127.0.0.1: a body cut short resumed on the wire into the partial file with the
 * rest and If-Match, and a header the SDK can't parse (S3/serde/GetObjectOperationDeserializer.kt:68), pinned as
 * downloadData and getProperties pin it. Nothing goes to AWS.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class DownloadFileWireTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    @get:Rule
    val folder = TemporaryFolder()

    private val objectBytes = Random(13).nextBytes(300_000)

    // A body that writes [bytes] and then ends, though its length says [declared]: a connection cut mid-body.
    private class ShortBody(private val declared: Long, private val bytes: ByteArray) : MockResponseBody {
        override val contentLength: Long = declared

        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
            sink.flush()
        }
    }

    // Runs [block] with a client of MockWebServer, then stops the client's own transfer runtime and closes both.
    private suspend fun withWire(block: suspend (WireClient) -> Unit) = WireClient().use { wire ->
        try {
            block(wire)
        } finally {
            wire.client.core.runtime.shutdownForTests()
        }
    }

    @Test
    fun `a body cut short is resumed on the wire into the partial file, with the rest and If-Match on its ETag`() =
        runTest(timeout = 100.seconds) {
            withWire { wire ->
                // Given: S3's 200 for a 300,000-byte object whose connection drops after 100,000 bytes, then its 206
                // for the rest
                val directory = folder.newFolder()
                val local = File(directory, "a.jpg")
                wire.server.enqueue(
                    MockResponse.Builder()
                        .code(200)
                        .setHeader("ETag", "\"etag-1\"")
                        .setHeader("Content-Length", objectBytes.size)
                        .body(ShortBody(objectBytes.size.toLong(), objectBytes.copyOf(100_000)))
                        .onResponseEnd(SocketEffect.ShutdownConnection)
                        .build()
                )
                wire.server.enqueue(
                    MockResponse.Builder()
                        .code(206)
                        .setHeader("ETag", "\"etag-1\"")
                        .setHeader("Content-Range", "bytes 100000-299999/300000")
                        .body(Buffer().write(objectBytes, 100_000, 200_000))
                        .build()
                )

                // When
                val result = wire.client.downloadFile(S3Path.fromString("photos/a.jpg"), local).result()

                // Then: the first GET asked for the whole object with no Range or If-Match; the retry for bytes=100000-
                // with If-Match on the ETag; the file is the object, the partial gone, the item the whole object's
                val first = wire.request()
                first.url.encodedPath shouldBe "/my-app-bucket/photos/a.jpg"
                first.headers["Range"].shouldBeNull()
                first.headers["If-Match"].shouldBeNull()
                val second = wire.request()
                second.headers["Range"] shouldBe "bytes=100000-"
                second.headers["If-Match"] shouldBe "\"etag-1\""
                val data = result.shouldBeSuccess().data
                local.readBytes().contentEquals(objectBytes).shouldBeTrue()
                directory.list().orEmpty().toList() shouldBe listOf("a.jpg")
                data.localFile shouldBe local
                data.item.size shouldBe 300_000
            }
        }

    @Test
    fun `a Last-Modified the SDK can't parse fails the download as unknown at once, writing no file`() =
        runTest(timeout = 100.seconds) {
            withWire { wire ->
                // Given: a server other than S3 answering a GET with a Last-Modified in ISO 8601, which isn't an HTTP
                // date, then one on a day that doesn't exist
                val directory = folder.newFolder()
                val failing: List<Pair<String, KClass<out Throwable>>> = listOf(
                    "2026-12-15T10:00:00Z" to ParseException::class,
                    "Wed, 31 Feb 2015 07:28:00 GMT" to DateTimeException::class
                )
                failing.forEach { (value, _) ->
                    wire.server.enqueue(
                        MockResponse.Builder().code(200).setHeader("Last-Modified", value).body("x").build()
                    )
                }

                // When / Then: the parser's error fails each download after its one GET, as the client's generic
                // unknown error, never retried, with that error redacted underneath; no local file or partial is left
                failing.forEach { (value, type) ->
                    withClue(value) {
                        val error = wire.client.downloadFile(
                            S3Path.fromString("photos/a.jpg"),
                            File(directory, "a.jpg")
                        )
                            .result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3UnknownException>()
                        error.message shouldBe "The client could not download the object."
                        error.recoverySuggestion shouldBe "Retry the operation."
                        error.cause.shouldBeInstanceOf<RedactedCause>().original() should beInstanceOf(type)
                    }
                }
                wire.server.requestCount shouldBe 2
                directory.list().orEmpty().toList().shouldBeEmpty()
            }
        }
}
