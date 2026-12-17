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
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.WireClient
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.beInstanceOf
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.ByteArrayOutputStream
import java.time.DateTimeException
import java.util.zip.GZIPOutputStream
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
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * downloadData end to end, in real time, through the client's own runtime and SDK transport, against MockWebServer 5 on
 * 127.0.0.1 or a capturing engine: a body cut short resumed on the wire with the rest and If-Match, a header the SDK
 * can't parse (S3/serde/GetObjectOperationDeserializer.kt:68), pinned as getProperties pins it, a gzipped object kept
 * as stored, S3's 416, and a credentials provider that fails. Nothing goes to AWS.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class DownloadDataWireTest {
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

    // Runs [block] with a client of MockWebServer, then stops the client's own transfer runtime and closes both.
    private suspend fun withWire(block: suspend (WireClient) -> Unit) = WireClient().use { wire ->
        try {
            block(wire)
        } finally {
            wire.client.core.runtime.shutdownForTests()
        }
    }

    @Test
    fun `a body cut short is resumed on the wire with the rest of the object and If-Match on its ETag`() =
        runTest(timeout = 100.seconds) {
            withWire { wire ->
                // Given: S3's 200 for a 300,000-byte object whose connection drops after 100,000 bytes, then its 206
                // for the rest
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
                val result = wire.client.downloadData(S3Path.fromString("photos/a.jpg")).result()

                // Then: the first GET asked for the whole object, path-style, with no Range or If-Match; the retry,
                // after the cut counted as a failure with no response, for bytes=100000- with If-Match on the ETag;
                // the data is the object, its item the whole object's
                val first = wire.request()
                first.method shouldBe "GET"
                first.url.encodedPath shouldBe "/my-app-bucket/photos/a.jpg"
                first.headers["Range"].shouldBeNull()
                first.headers["If-Match"].shouldBeNull()
                val second = wire.request()
                second.headers["Range"] shouldBe "bytes=100000-"
                second.headers["If-Match"] shouldBe "\"etag-1\""
                val data = result.shouldBeSuccess().data
                data.data.contentEquals(objectBytes) shouldBe true
                data.item.size shouldBe 300_000
                data.item.eTag shouldBe "\"etag-1\""
            }
        }

    @Test
    fun `a Last-Modified the SDK can't parse fails the download as unknown at once, and an Expires can't`() =
        runTest(timeout = 100.seconds) {
            withWire { wire ->
                // Given: a server other than S3 answering a GET with a Last-Modified in ISO 8601, which isn't an HTTP
                // date, then one on a day that doesn't exist, then with an Expires that isn't a date
                val failing: List<Pair<String, KClass<out Throwable>>> = listOf(
                    "2026-12-15T10:00:00Z" to ParseException::class,
                    "Wed, 31 Feb 2015 07:28:00 GMT" to DateTimeException::class
                )
                failing.forEach { (value, _) ->
                    wire.server.enqueue(
                        MockResponse.Builder().code(200).setHeader("Last-Modified", value).body("x").build()
                    )
                }
                wire.server.enqueue(MockResponse.Builder().code(200).setHeader("Expires", "tomorrow").body("x").build())

                // When / Then: the parser's error (Instant.fromRfc5322) fails each download after its one GET, as the
                // client's generic unknown error, never retried, with that error redacted underneath, as for
                // getProperties' HeadObject
                failing.forEach { (value, type) ->
                    withClue(value) {
                        val error = wire.client.downloadData(S3Path.fromString("photos/a.jpg")).result()
                            .shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3UnknownException>()
                        error.message shouldBe "The client could not download the object."
                        error.recoverySuggestion shouldBe "Retry the operation."
                        error.cause.shouldBeInstanceOf<RedactedCause>().original() should beInstanceOf(type)
                    }
                }
                // and the SDK's ExpiresFieldInterceptor drops an Expires it can't parse, so the download succeeds
                wire.client.downloadData(
                    S3Path.fromString("photos/a.jpg")
                ).result().shouldBeSuccess().data.data shouldBe
                    "x".encodeToByteArray()
                wire.server.requestCount shouldBe 3
            }
        }

    @Test
    fun `an object stored with Content-Encoding gzip downloads as stored, whole and as a range`() =
        runTest(timeout = 100.seconds) {
            withWire { wire ->
                // Given: an object stored gzipped with Content-Encoding: gzip, which S3 sends as stored, whole and as a
                // range of its stored bytes
                val stored = ByteArrayOutputStream().also { out ->
                    GZIPOutputStream(out).use { it.write(objectBytes, 0, 50_000) }
                }.toByteArray()
                wire.server.enqueue(
                    MockResponse.Builder()
                        .code(200)
                        .setHeader("ETag", "\"etag-1\"")
                        .setHeader("Content-Encoding", "gzip")
                        .body(Buffer().write(stored))
                        .build()
                )
                wire.server.enqueue(
                    MockResponse.Builder()
                        .code(206)
                        .setHeader("ETag", "\"etag-1\"")
                        .setHeader("Content-Encoding", "gzip")
                        .setHeader("Content-Range", "bytes 10-19/${stored.size}")
                        .body(Buffer().write(stored, 10, 10))
                        .build()
                )

                // When
                val whole = wire.client.downloadData(S3Path.fromString("photos/a.js")).result().shouldBeSuccess().data
                val range = wire.client.downloadData(
                    S3Path.fromString("photos/a.js"),
                    S3DownloadDataOptions { bytesRange = S3ByteRange.Closed(10, 19) }
                ).result().shouldBeSuccess().data

                // Then: each request asked for no decoding, as smithy-kotlin's OkHttp engine always does, so the bytes
                // are the stored ones, matching the item's size and a range of them, as Swift's identity override
                // makes its own
                List(2) { wire.request().headers["Accept-Encoding"] } shouldBe listOf("identity", "identity")
                whole.data.contentEquals(stored) shouldBe true
                whole.item.size shouldBe stored.size.toLong()
                range.data.contentEquals(stored.copyOfRange(10, 20)) shouldBe true
            }
        }

    @Test
    fun `a range that starts past the object's end fails with S3's 416 as the download's service error`() =
        runTest(timeout = 100.seconds) {
            withWire { wire ->
                // Given: S3's 416 InvalidRange for a range that starts past the object's end
                wire.server.enqueue(
                    MockResponse.Builder()
                        .code(416)
                        .setHeader("Content-Type", "application/xml")
                        .body(s3ErrorXml("InvalidRange", "The requested range is not satisfiable"))
                        .build()
                )

                // When
                val error = wire.client.downloadData(
                    S3Path.fromString("photos/a.jpg"),
                    S3DownloadDataOptions { bytesRange = S3ByteRange.From(5_000) }
                ).result().shouldBeFailure().error

                // Then: one GET for bytes=5000-, failing with the 416 row's text, status and code, never retried
                wire.request().headers["Range"] shouldBe "bytes=5000-"
                error.shouldBeInstanceOf<AmplifyS3ServiceException>()
                error.message shouldBe "The byte range starts at or past the object's end. S3 returned HTTP 416 " +
                    "InvalidRange."
                error.statusCode shouldBe 416
                error.s3ErrorCode shouldBe "InvalidRange"
                wire.server.requestCount shouldBe 1
            }
        }

    @Test
    fun `a credentials provider that fails fails the download with credentials, and nothing is sent`() =
        runTest(timeout = 100.seconds) {
            // Given: a client whose credentials provider throws, its requests captured
            val failure = IllegalStateException("No session.")
            val engine = CapturingHttpEngine()
            val client =
                testClient(engine = engine, credentials = AwsCredentialsProvider<AwsCredentials> { throw failure })

            // When
            val error = client.downloadData(S3Path.fromString("public/photo.jpg")).result().shouldBeFailure().error
            client.core.runtime.shutdownForTests()

            // Then: the credentials error, with the provider's throwable as its cause, at its first attempt; nothing
            // reached the engine
            error.shouldBeInstanceOf<AmplifyS3CredentialsException>()
            error.cause shouldBeSameInstanceAs failure
            engine.requests.shouldBeEmpty()
        }
}
