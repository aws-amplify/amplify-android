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
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.errors.S3ResponseDetails
import com.amplifyframework.storage.s3.client.internal.errors.httpResponse
import com.amplifyframework.storage.s3.client.internal.policy.RetryClass
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.support.MIB
import com.amplifyframework.storage.s3.client.support.MemorySink
import com.amplifyframework.storage.s3.client.support.RecordingCounter
import com.amplifyframework.storage.s3.client.support.WireClient
import com.amplifyframework.storage.s3.client.support.asThrown
import com.amplifyframework.storage.s3.client.support.failed
import com.amplifyframework.storage.s3.client.support.payload
import com.amplifyframework.storage.s3.client.support.randomFile
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.uploaded
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.FileNotFoundException
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The transport's requests and results on the wire (§5.6): the SDK's own OkHttp engine against MockWebServer 5 on
 * 127.0.0.1, over http://, where the SDK also reads a small body for its SHA-256. Robolectric, since building an SDK
 * client reads `android.os.Build`.
 */
@RunWith(RobolectricTestRunner::class)
class SdkTransportWireTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val lastModified = "Wed, 16 Dec 2026 10:00:00 GMT"
    private val lastModifiedMs = 1_797_415_200_000L

    private fun counter(limit: Long? = null) = RecordingCounter(limit).counter

    private fun ok(body: String? = null, vararg headers: Pair<String, String>): MockResponse =
        MockResponse.Builder().code(200).apply {
            headers.forEach { (name, value) -> setHeader(name, value) }
            body?.let(::body)
        }.build()

    private fun s3Error(status: Int, code: String, extra: String = ""): MockResponse = MockResponse.Builder()
        .code(status)
        .setHeader("Content-Type", "application/xml")
        .body(s3ErrorXml(code, "S3's message for $code", extra = extra))
        .build()

    private fun xml(element: String, content: String) =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<$element xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" +
            "$content</$element>"

    private fun initiated(uploadId: String) = xml(
        "InitiateMultipartUploadResult",
        "<Bucket>my-app-bucket</Bucket><Key>photos/a.jpg</Key><UploadId>$uploadId</UploadId>"
    )

    private fun completed(eTag: String) =
        xml("CompleteMultipartUploadResult", "<Bucket>my-app-bucket</Bucket><Key>photos/a.jpg</Key><ETag>$eTag</ETag>")

    private fun parts(truncated: Boolean?, next: String?, vararg numbers: Int) = xml(
        "ListPartsResult",
        "<Bucket>my-app-bucket</Bucket><Key>photos/a.jpg</Key><UploadId>upload-1</UploadId>" +
            next?.let { "<NextPartNumberMarker>$it</NextPartNumberMarker>" }.orEmpty() +
            truncated?.let { "<IsTruncated>$it</IsTruncated>" }.orEmpty() +
            numbers.joinToString("") {
                "<Part><PartNumber>$it</PartNumber><ETag>\"e$it\"</ETag><Size>5242880</Size></Part>"
            }
    )

    private fun RecordedRequest.metadataHeaders() =
        headers.names().filter { it.startsWith("x-amz-meta-", ignoreCase = true) }

    private fun RecordedRequest.headersStarting(prefix: String) =
        headers.names().filter { it.startsWith(prefix, ignoreCase = true) }

    @Test
    fun `a PutObject carries the content type, the encoded metadata, SSE and the KMS key, and returns the object`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: a 100-byte file, and S3's 200 with an ETag and a version ID
                val file = randomFile(100)
                wire.server.enqueue(ok(null, "ETag" to "\"put\"", "x-amz-version-id" to "v1"))
                val counter = RecordingCounter(100)

                // When
                val outcome = wire.transport.putObject(
                    PutRequest(
                        wire.target(),
                        "image/jpeg",
                        mapOf("note" to "café", "camera" to "X100"),
                        S3ServerSideEncryption.awsKms("key-1"),
                        100
                    ),
                    UploadBody.FileRegion(file, 0, 99),
                    counter.counter
                )

                // Then: one PUT of the file to the key, its headers as D16 and D17 say, and S3's ETag and version
                val request = wire.request()
                request.method shouldBe "PUT"
                request.url.encodedPath shouldBe "/my-app-bucket/photos/a.jpg"
                request.headers["Content-Type"] shouldBe "image/jpeg"
                request.headers["Content-Length"] shouldBe "100"
                request.headers["x-amz-meta-note"] shouldBe "=?UTF-8?B?Y2Fmw6k=?="
                request.headers["x-amz-meta-camera"] shouldBe "X100"
                request.headers["x-amz-server-side-encryption"] shouldBe "aws:kms"
                request.headers["x-amz-server-side-encryption-aws-kms-key-id"] shouldBe "key-1"
                request.payload().contentEquals(file.readBytes()) shouldBe true
                outcome shouldBe PutOutcome("\"put\"", "v1")
                counter.bytes shouldBe 100
            }
        }

    @Test
    fun `a PutObject without a content type sends octet-stream, and one without SSE or metadata sends none`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: two uploads, one with SSE-S3, one with nothing, and 200s, the second without an ETag
                val file = randomFile(10)
                wire.server.enqueue(ok(null, "ETag" to "\"a\""))
                wire.server.enqueue(ok())

                // When
                val sse = wire.transport.putObject(
                    PutRequest(wire.target(), null, emptyMap(), S3ServerSideEncryption.AES256, 10),
                    UploadBody.FileRegion(file, 0, 9),
                    counter()
                )
                val plain = wire.transport.putObject(
                    PutRequest(wire.target(), null, emptyMap(), null, 10),
                    UploadBody.FileRegion(file, 0, 9),
                    counter()
                )

                // Then: both send application/octet-stream and no metadata; SSE-S3 names its algorithm and no key; a
                // PutObject without an ETag stores the object all the same, so its outcome has none
                val requests = List(2) { wire.request() }
                requests.forEach {
                    it.headers["Content-Type"] shouldBe "application/octet-stream"
                    it.metadataHeaders().shouldBeEmpty()
                }
                requests[0].headers["x-amz-server-side-encryption"] shouldBe "AES256"
                requests[0].headers["x-amz-server-side-encryption-aws-kms-key-id"].shouldBeNull()
                requests[1].headersStarting("x-amz-server-side-encryption").shouldBeEmpty()
                sse shouldBe PutOutcome("\"a\"", null)
                plain shouldBe PutOutcome(null, null)
            }
        }

    @Test
    fun `a CreateMultipartUpload carries what PutObject does, and an UploadPart none of it`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: S3's answers to a Create, to a part and to a second Create, and a file whose bytes 100,000 to
                // 599,999 are the part
                val file = randomFile(700_000)
                wire.server.enqueue(ok(initiated("upload-1")))
                wire.server.enqueue(uploaded("\"part-2\""))
                wire.server.enqueue(ok(initiated("upload-2")))

                // When: a Create with SSE-S3, a part, and a Create with the app's KMS key and no content type
                val uploadId = wire.transport.createMultipartUpload(
                    CreateRequest(wire.target(), "video/mp4", mapOf("note" to "naïve"), S3ServerSideEncryption.AES256)
                )
                val eTag = wire.transport.uploadPart(
                    PartRequest(wire.target(), uploadId, 2, 500_000),
                    UploadBody.FileRegion(file, 100_000, 599_999),
                    counter(500_000)
                )
                val kmsUploadId = wire.transport.createMultipartUpload(
                    CreateRequest(wire.target(), null, emptyMap(), S3ServerSideEncryption.awsKms("key-2"))
                )

                // Then: the Create has the content type, the encoded metadata and SSE; the part has its number and the
                // upload ID, its bytes and no SSE, metadata or checksum header (§5.6); the second Create has the KMS
                // key, which V2 dropped from multipart uploads (D16), and octet-stream, which the SDK sets only for a
                // PutObject (D17)
                val create = wire.request()
                create.method shouldBe "POST"
                create.url.queryParameterNames.contains("uploads") shouldBe true
                create.headers["Content-Type"] shouldBe "video/mp4"
                create.headers["x-amz-meta-note"] shouldBe UploadHeaders.headerValue("naïve")
                create.headers["x-amz-server-side-encryption"] shouldBe "AES256"
                create.headers["x-amz-server-side-encryption-aws-kms-key-id"].shouldBeNull()
                uploadId shouldBe "upload-1"
                val part = wire.request()
                part.method shouldBe "PUT"
                part.url.queryParameter("partNumber") shouldBe "2"
                part.url.queryParameter("uploadId") shouldBe "upload-1"
                part.metadataHeaders().shouldBeEmpty()
                part.headersStarting("x-amz-server-side-encryption").shouldBeEmpty()
                part.headersStarting("x-amz-checksum").shouldBeEmpty()
                part.headers["x-amz-sdk-checksum-algorithm"].shouldBeNull()
                part.payload().contentEquals(file.readBytes().copyOfRange(100_000, 600_000)) shouldBe true
                eTag shouldBe "\"part-2\""
                val kms = wire.request()
                kms.headers["Content-Type"] shouldBe "application/octet-stream"
                kms.headers["x-amz-server-side-encryption"] shouldBe "aws:kms"
                kms.headers["x-amz-server-side-encryption-aws-kms-key-id"] shouldBe "key-2"
                kms.metadataHeaders().shouldBeEmpty()
                kmsUploadId shouldBe "upload-2"
            }
        }

    @Test
    fun `a metadata value that isn't printable ASCII goes on the Create RFC 2047 encoded, as on a PutObject`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: Swift's four values (MultipartUploadTests.swift:152-191), and one with a space at either end;
                // S3's answers to a Create and to a PutObject (D17)
                val metadata = mapOf(
                    "camera" to "X100",
                    "city" to "Zürich",
                    "tokyo" to "東京",
                    "note" to "a\tb",
                    "draft" to " Draft "
                )
                wire.server.enqueue(ok(initiated("upload-1")))
                wire.server.enqueue(ok(null, "ETag" to "\"put\""))
                val file = randomFile(10)

                // When
                wire.transport.createMultipartUpload(CreateRequest(wire.target(), null, metadata, null))
                wire.transport.putObject(
                    PutRequest(wire.target(), null, metadata, null, 10),
                    UploadBody.FileRegion(file, 0, 9),
                    counter()
                )

                // Then: both carry Swift's headers, printable ASCII as given and any other value as one encoded word
                // of its UTF-8; the padded value went as given, and reached the server as OkHttp trimmed it
                List(2) { wire.request() }.forEach { request ->
                    withClue(request.method) {
                        request.headers["x-amz-meta-camera"] shouldBe "X100"
                        request.headers["x-amz-meta-city"] shouldBe "=?UTF-8?B?WsO8cmljaA==?="
                        request.headers["x-amz-meta-tokyo"] shouldBe "=?UTF-8?B?5p2x5Lqs?="
                        request.headers["x-amz-meta-note"] shouldBe "=?UTF-8?B?YQli?="
                        request.headers["x-amz-meta-draft"] shouldBe "Draft"
                    }
                }
            }
        }

    @Test
    fun `metadata names that differ only in case reach S3 as one header, the first in sorted order`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: two names a header can't tell apart, among others, which the SDK would send as one header of
                // both values, and S3's answers to a PutObject and to a Create
                val metadata = linkedMapOf("author" to "Bo", "camera" to "X100", "Author" to "Ana")
                wire.server.enqueue(ok(null, "ETag" to "\"put\""))
                wire.server.enqueue(ok(initiated("upload-1")))
                val file = randomFile(10)

                // When: both are sent, as Swift's Create is, with no validation error
                wire.transport.putObject(
                    PutRequest(wire.target(), null, metadata, null, 10),
                    UploadBody.FileRegion(file, 0, 9),
                    counter()
                )
                wire.transport.createMultipartUpload(CreateRequest(wire.target(), null, metadata, null))

                // Then: each carried one x-amz-meta-author line, with the value of the name first in sorted order
                List(2) { wire.request() }.forEach { request ->
                    withClue(request.method) {
                        request.headers.values("x-amz-meta-author") shouldBe listOf("Ana")
                        request.headers["x-amz-meta-camera"] shouldBe "X100"
                    }
                }
            }
        }

    @Test
    fun `a PutObject or a Create with a header it can't send fails as validation, before anything is sent`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: a metadata name with a colon, which OkHttp passes and which corrupts a request (spike J1), and,
                // apart, a content type outside printable ASCII, each on a PutObject and on a Create
                val file = randomFile(10)
                val headers = listOf(mapOf("a:b" to "v") to null, emptyMap<String, String>() to "image/jpég")

                // When / Then: each fails with the header rules' own error, and nothing reached the server
                headers.forEach { (metadata, contentType) ->
                    val expected = UploadHeaders.failure(metadata, contentType, null).shouldNotBeNull().message
                    val calls = listOf<suspend () -> Unit>(
                        {
                            wire.transport.putObject(
                                PutRequest(wire.target(), contentType, metadata, null, 10),
                                UploadBody.FileRegion(file, 0, 9),
                                counter()
                            )
                        },
                        {
                            wire.transport.createMultipartUpload(
                                CreateRequest(wire.target(), contentType, metadata, null)
                            )
                        }
                    )
                    calls.forEachIndexed { index, call ->
                        withClue("$expected, call $index") {
                            val thrown = runCatching { call() }.exceptionOrNull().shouldNotBeNull()
                            thrown.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe expected
                        }
                    }
                }
                wire.server.requestCount shouldBe 0
            }
        }

    @Test
    fun `a CompleteMultipartUpload names every part in number order, whatever order it was given them in`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: three parts given out of order, and S3's result with a version ID
                wire.server.enqueue(ok(completed("\"done-3\""), "x-amz-version-id" to "v2"))
                val parts = listOf(CompletedPart(3, "\"c\""), CompletedPart(1, "\"a\""), CompletedPart(2, "\"b\""))

                // When
                val outcome = wire.transport.completeMultipartUpload(CompleteRequest(wire.target(), "upload-1", parts))

                // Then: a POST with the upload ID whose body names parts 1, 2 and 3, each with its ETag verbatim
                val request = wire.request()
                request.method shouldBe "POST"
                request.url.queryParameter("uploadId") shouldBe "upload-1"
                val body = request.body?.utf8().orEmpty()
                Regex("<PartNumber>(\\d+)</PartNumber>").findAll(body).map { it.groupValues[1] }.toList() shouldBe
                    listOf("1", "2", "3")
                Regex("<ETag>([^<]*)</ETag>").findAll(body).map { it.groupValues[1] }.toList() shouldBe
                    listOf("\"a\"", "\"b\"", "\"c\"")
                outcome shouldBe CompleteOutcome("\"done-3\"", "v2")
            }
        }

    @Test
    fun `an Abort sends its upload ID, a ListParts page its marker and no max-parts, and a HEAD reads the object`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: S3's answers: an Abort's 204, a truncated ListParts page, and a HEAD's headers
                wire.server.enqueue(MockResponse.Builder().code(204).build())
                wire.server.enqueue(ok(parts(true, "3", 3)))
                wire.server.enqueue(
                    ok(
                        null,
                        "Content-Length" to "12582912",
                        "ETag" to "\"abc-3\"",
                        "Last-Modified" to lastModified,
                        "x-amz-version-id" to "v3"
                    )
                )

                // When
                wire.transport.abortMultipartUpload(AbortRequest(wire.target(), "upload-1"))
                val page = wire.transport.listParts(ListPartsRequest(wire.target(), "upload-1"), marker = 2)
                val head = wire.transport.headObject(HeadRequest(wire.target()))

                // Then
                val abort = wire.request()
                abort.method shouldBe "DELETE"
                abort.url.queryParameter("uploadId") shouldBe "upload-1"
                val list = wire.request()
                list.method shouldBe "GET"
                list.url.queryParameter("uploadId") shouldBe "upload-1"
                list.url.queryParameter("part-number-marker") shouldBe "2"
                list.url.queryParameter("max-parts").shouldBeNull()
                page shouldBe PartsPage(listOf(ListedPart(3, 5_242_880, "\"e3\"")), nextMarker = 3)
                wire.request().method shouldBe "HEAD"
                head shouldBe HeadOutcome(12_582_912, "\"abc-3\"", lastModifiedMs, "v3")
            }
        }

    @Test
    fun `a GetObject sends its Range and If-Match as given, and reports the response before its body`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: bytes 100 to 199 of a 300-byte object, and S3's 206 for them
                val body = Random(5).nextBytes(100)
                wire.server.enqueue(
                    MockResponse.Builder()
                        .code(206)
                        .setHeader("Content-Range", "bytes 100-199/300")
                        .setHeader("ETag", "\"pin\"")
                        .setHeader("x-amz-version-id", "v1")
                        .setHeader("Content-Type", "image/jpeg")
                        .setHeader("Last-Modified", lastModified)
                        .setHeader("x-amz-meta-camera", "X100")
                        .body(okio.Buffer().write(body))
                        .build()
                )
                val sink = MemorySink()
                val recording = RecordingCounter(100)

                // When: a resumed attempt, which asks for its range with the pinned ETag
                val outcome = wire.transport.getObject(
                    GetRequest(wire.target(), S3ByteRange.Closed(100, 199), "\"pin\""),
                    sink,
                    recording.counter
                )

                // Then: the strings sent verbatim, no checksum mode (V2 parity), the response's status and headers
                // given before the body, its post the first and at 0 bytes, and the body at the sink's position 0
                val request = wire.request()
                request.method shouldBe "GET"
                request.headers["Range"] shouldBe "bytes=100-199"
                request.headers["If-Match"] shouldBe "\"pin\""
                request.headers["x-amz-checksum-mode"].shouldBeNull()
                val response = ObjectResponse(
                    status = 206,
                    eTag = "\"pin\"",
                    versionId = "v1",
                    contentLength = 100,
                    contentRange = ContentRange(100, 199, 300),
                    lastModifiedMs = lastModifiedMs,
                    contentType = "image/jpeg",
                    metadata = mapOf("camera" to "X100")
                )
                recording.counter.takeResponse() shouldBe response
                recording.posted.first() shouldBe 0L
                outcome shouldBe GetOutcome(response, 100)
                sink.content.contentEquals(body) shouldBe true
                recording.bytes shouldBe 100
            }
        }

    @Test
    fun `a GetObject tells its sink the response after its counter and before the body, and a sink's I-O is local`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: S3's 206 for bytes 100 to 199, twice; a sink that records what it is told, in order, and one
                // whose response handling fails with an I/O error, as a partial file's would
                repeat(2) {
                    wire.server.enqueue(
                        MockResponse.Builder()
                            .code(206)
                            .setHeader("ETag", "\"pin\"")
                            .setHeader("Content-Range", "bytes 100-199/300")
                            .body("x".repeat(100))
                            .build()
                    )
                }
                val recording = RecordingCounter(100)
                val events = mutableListOf<String>()
                val sink = object : DownloadSink {
                    override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
                        events += "write $position"
                    }

                    override fun truncate(size: Long) = Unit

                    override fun force() = Unit

                    override fun respond(response: ObjectResponse) {
                        events +=
                            "respond ${response.status}, counter told: ${recording.counter.takeResponse() != null}"
                    }
                }
                val failing = object : DownloadSink by MemorySink() {
                    override fun respond(response: ObjectResponse): Unit = throw java.io.IOException("Read-only")
                }
                val request = GetRequest(wire.target(), S3ByteRange.Closed(100, 199), "\"pin\"")

                // When
                wire.transport.getObject(request, sink, recording.counter)
                val error = runCatching { wire.transport.getObject(request, failing, counter()) }.exceptionOrNull()

                // Then: the response reached the counter, then the sink, before the body's first byte went at its
                // position 0; a sink's failure there is the local file's, as its writes' are (§5.7 step 7)
                events.first() shouldBe "respond 206, counter told: true"
                events.drop(1).first() shouldBe "write 0"
                error.shouldNotBeNull().asThrown().shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe
                    "The downloaded file could not be written."
            }
        }

    @Test
    fun `a GetObject reports the status that came, whatever its Content-Range implies`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: an endpoint's 200 to a ranged GET that carries a Content-Range, and its 206 that carries none;
                // the download machines act on the status (§5.7: a 200 to a resumed request restarts it)
                wire.server.enqueue(
                    MockResponse.Builder().code(200).setHeader("Content-Range", "bytes 0-9/10").body("0123456789")
                        .build()
                )
                wire.server.enqueue(MockResponse.Builder().code(206).body("0123456789").build())

                // When
                val outcomes = List(2) {
                    val request = GetRequest(wire.target(), S3ByteRange.From(0), null)
                    wire.transport.getObject(request, MemorySink(), counter())
                }

                // Then: the statuses on the wire, which the interceptor recorded, not the ones Content-Range implies
                outcomes.map { it.response.status } shouldBe listOf(200, 206)
                outcomes[0].response.contentRange shouldBe ContentRange(0, 9, 10)
                outcomes[1].response.contentRange.shouldBeNull()
                outcomes.map { it.bytes } shouldBe listOf(10L, 10L)
            }
        }

    @Test
    fun `a GetObject of an open range, or of the whole object, sends no more than it asks`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: S3's 206 for an open range, and its 200 for the whole object, with no body
                wire.server.enqueue(
                    MockResponse.Builder()
                        .code(206)
                        .setHeader("Content-Range", "bytes 100-299/300")
                        .body("x".repeat(200))
                        .build()
                )
                wire.server.enqueue(ok())

                // When
                val ranged = RecordingCounter(null)
                val open = GetRequest(wire.target(), S3ByteRange.From(100), null)
                wire.transport.getObject(open, MemorySink(), ranged.counter)
                val whole = RecordingCounter(null)
                val empty = wire.transport.getObject(GetRequest(wire.target(), null, null), MemorySink(), whole.counter)

                // Then: "bytes=100-", then no Range, and neither sent If-Match; an empty 200 is a whole empty object
                val first = wire.request()
                first.headers["Range"] shouldBe "bytes=100-"
                first.headers["If-Match"].shouldBeNull()
                ranged.counter.takeResponse().shouldNotBeNull().contentRange shouldBe ContentRange(100, 299, 300)
                wire.request().headers["Range"].shouldBeNull()
                empty.response.status shouldBe 200
                empty.response.contentRange.shouldBeNull()
                empty.bytes shouldBe 0
            }
        }

    @Test
    fun `a Create without an upload ID, or a part without an ETag, fails at once with Swift's unknown error`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: 200s to two Creates, an empty one, which the SDK takes for a result without an upload ID
                // (spike J4 1x), and one with an empty upload ID; and to two parts, one without an ETag and one with
                // an empty one
                wire.server.enqueue(ok())
                wire.server.enqueue(ok(initiated("")))
                wire.server.enqueue(ok())
                wire.server.enqueue(ok(null, "ETag" to ""))
                val file = randomFile(10)
                val create: suspend () -> Unit = {
                    wire.transport.createMultipartUpload(CreateRequest(wire.target(), null, emptyMap(), null))
                }
                val part: suspend () -> Unit = {
                    wire.transport.uploadPart(
                        PartRequest(wire.target(), "upload-1", 1, 10),
                        UploadBody.FileRegion(file, 0, 9),
                        counter()
                    )
                }
                val noUploadId = "S3 created the multipart upload without returning its upload ID."
                val noETag = "S3 took a part of the upload without returning its ETag."
                val cases = listOf(
                    Triple("a Create's empty 200", create, noUploadId),
                    Triple("a Create's empty upload ID", create, noUploadId),
                    Triple("a part's 200 without an ETag", part, noETag),
                    Triple("a part's empty ETag", part, noETag)
                )

                // When / Then: each fails after its one request with Swift's unknown error and suggestion, with no
                // cause, which the policy fails at once and the mapper passes on as it is (MultipartEffect.swift:60-63,
                // MultipartUploadMachine+Ending.swift:114-117)
                cases.forEach { (name, call, message) ->
                    withClue(name) {
                        val before = wire.server.requestCount
                        val thrown = runCatching { call() }.exceptionOrNull().shouldNotBeNull().asThrown()
                        val error = thrown.shouldBeInstanceOf<AmplifyS3UnknownException>()
                        error.message shouldBe message
                        error.recoverySuggestion shouldBe "Start the upload again."
                        error.cause.shouldBeNull()
                        wire.server.requestCount shouldBe before + 1
                        RetryPolicy.classify(failed(thrown)) shouldBe RetryClass.UNKNOWN
                        RetryPolicy.mapped(failed(thrown), S3Action.UPLOAD) shouldBeSameInstanceAs thrown
                    }
                }
            }
        }

    @Test
    fun `a Complete's 2xx without an ETag names no object, and is transient as one the SDK can't parse`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: an empty 200 to a Complete, with a version ID, which the SDK takes for a result without an
                // ETag (spike J4 1o); a Complete 200 whose ETag is empty; and a Complete 200 holding only the XML
                // declaration, which the SDK can't parse (1n)
                wire.server.enqueue(ok(null, "x-amz-version-id" to "v9"))
                wire.server.enqueue(ok(completed("")))
                wire.server.enqueue(ok("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n\n"))
                val complete: suspend () -> CompleteOutcome = {
                    wire.transport.completeMultipartUpload(
                        CompleteRequest(wire.target(), "upload-1", listOf(CompletedPart(1, "\"a\"")))
                    )
                }
                val names = listOf("an empty 200", "an empty ETag", "a body the SDK can't parse")

                // When / Then: each fails after its one request; the first two with the transport's error, as Swift's
                // Complete effect reads such an answer (107f92dfc, MultipartEffect.swift's completed), naming no key,
                // the last with the SDK's own; each is transient, so counted, on the Complete's own count, and an
                // unknown error that says S3's response couldn't be read
                names.forEachIndexed { index, name ->
                    withClue(name) {
                        val before = wire.server.requestCount
                        val thrown = runCatching { complete() }.exceptionOrNull().shouldNotBeNull().asThrown()
                        if (index < 2) {
                            thrown.shouldBeInstanceOf<CompletedWithoutETagException>()
                            thrown.toString() shouldNotContain "photos"
                        }
                        wire.server.requestCount shouldBe before + 1
                        RetryPolicy.classify(failed(thrown)) shouldBe RetryClass.TRANSIENT
                        val mapped = RetryPolicy.mapped(failed(thrown), S3Action.COMPLETE_MULTIPART)
                        mapped.shouldBeInstanceOf<AmplifyS3UnknownException>()
                        mapped.message shouldBe "S3's response could not be read."
                        mapped.recoverySuggestion shouldBe "This is usually temporary. Retry the operation later."
                    }
                }
            }
        }

    @Test
    fun `a listed part without its number or ETag is dropped, and one without its size kept without one`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: ListParts pages without the upload ID, as an endpoint other than S3 might send them: the
                // last, whose parts lack their number, their ETag or their size, but one; and a truncated one with no
                // marker, whose highest-numbered part lacks its ETag
                val last = "<IsTruncated>false</IsTruncated>" +
                    "<Part><ETag>\"e1\"</ETag><Size>5242880</Size></Part>" +
                    "<Part><PartNumber>2</PartNumber><Size>5242880</Size></Part>" +
                    "<Part><PartNumber>3</PartNumber><ETag>\"e3\"</ETag></Part>" +
                    "<Part><PartNumber>4</PartNumber><ETag>\"e4\"</ETag><Size>5242880</Size></Part>"
                val truncated = "<IsTruncated>true</IsTruncated>" +
                    "<Part><PartNumber>5</PartNumber><ETag>\"e5\"</ETag><Size>5242880</Size></Part>" +
                    "<Part><PartNumber>6</PartNumber><Size>5242880</Size></Part>"
                wire.server.enqueue(ok(xml("ListPartsResult", last)))
                wire.server.enqueue(ok(xml("ListPartsResult", truncated)))

                // When
                val first = wire.transport.listParts(ListPartsRequest(wire.target(), "u"), null)
                val second = wire.transport.listParts(ListPartsRequest(wire.target(), "u"), 4)

                // Then: as Swift reads a page (MultipartEffect.swift:178-185), each read whole, one request each: a
                // part without a number or an ETag dropped, so the upload sends it again, and one without a size kept
                // without one; a dropped part's number still the next marker, so the pager doesn't go back
                first shouldBe PartsPage(
                    listOf(ListedPart(3, null, "\"e3\""), ListedPart(4, 5_242_880, "\"e4\"")),
                    nextMarker = null
                )
                second shouldBe PartsPage(listOf(ListedPart(5, 5_242_880, "\"e5\"")), nextMarker = 6)
                wire.server.requestCount shouldBe 2
            }
        }

    @Test
    fun `a HEAD without Content-Length reads no size`() = runTest(timeout = 60.seconds) {
        WireClient().use { wire ->
            // Given: a HEAD's 200 without Content-Length, with an ETag
            wire.server.enqueue(
                MockResponse.Builder().code(200).removeHeader("Content-Length").setHeader("ETag", "\"h\"").build()
            )

            // When
            val head = wire.transport.headObject(HeadRequest(wire.target()))

            // Then: a size it doesn't know, never 0, after one request and nothing to retry, as Swift's HEAD reads one
            // (TransferCoordinator+Reconcile.swift:39-58)
            head shouldBe HeadOutcome(null, "\"h\"", null, null)
            wire.server.requestCount shouldBe 1
        }
    }

    @Test
    fun `a file that ends before its region fails the attempt with no response, though its body is aws-chunked`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: a 2 MiB part of a file cut to 1.5 MiB since its inspection; aws-chunked, the body would end as
                // a whole one, since OkHttp checks no length for it, and S3 would refuse it, a permanent failure
                val file = randomFile(3 * MIB / 2)
                wire.server.enqueue(uploaded("\"short\"", bodySize = 2 * MIB))

                // When
                val thrown = runCatching {
                    wire.transport.uploadPart(
                        PartRequest(wire.target(), "u", 1, 2 * MIB),
                        UploadBody.FileRegion(file, 0, 2 * MIB - 1),
                        counter(2 * MIB)
                    )
                }.exceptionOrNull().shouldNotBeNull().asThrown()

                // Then: an I/O failure with no response, naming no path, so the next attempt's inspection decides
                val chain = generateSequence(thrown) { it.cause }.toList()
                withClue(chain.joinToString(" <- ") { it.javaClass.name }) {
                    chain.any { it is java.io.EOFException && it.message == "The file ended before its region did." }
                        .shouldBeTrue()
                }
                RetryPolicy.classify(failed(thrown)) shouldBe RetryClass.NO_RESPONSE
            }
        }

    @Test
    fun `each call is one attempt, whatever S3 answers`() = runTest(timeout = 60.seconds) {
        WireClient().use { wire ->
            // Given: S3's 500 to every one of the eight calls, its 503 SlowDown, which the SDK's own policy retries,
            // and a connection closed before any answer
            val file = randomFile(10)
            val target = wire.target()
            val body = UploadBody.FileRegion(file, 0, 9)
            val parts = listOf(CompletedPart(1, "\"a\""))
            val calls: List<suspend () -> Unit> = listOf(
                { wire.transport.putObject(PutRequest(target, null, emptyMap(), null, 10), body, counter()) },
                { wire.transport.uploadPart(PartRequest(target, "u", 1, 10), body, counter()) },
                { wire.transport.getObject(GetRequest(target, null, null), MemorySink(), counter()) },
                { wire.transport.createMultipartUpload(CreateRequest(target, null, emptyMap(), null)) },
                { wire.transport.completeMultipartUpload(CompleteRequest(target, "u", parts)) },
                { wire.transport.abortMultipartUpload(AbortRequest(target, "u")) },
                { wire.transport.listParts(ListPartsRequest(target, "u"), null) },
                { wire.transport.headObject(HeadRequest(target)) }
            )

            // When / Then: each failed after exactly one request, with S3's status in the SDK's own exception
            calls.forEachIndexed { index, call ->
                withClue(index) {
                    // A HEAD's answer has no body, which would be read as the next answer on the connection.
                    val headAnswer = MockResponse.Builder().code(500).build()
                    wire.server.enqueue(if (index == 7) headAnswer else s3Error(500, "InternalError"))
                    val before = wire.server.requestCount
                    val thrown = runCatching { call() }.exceptionOrNull().shouldNotBeNull().asThrown()
                    thrown.shouldBeInstanceOf<S3Exception>().httpResponse.shouldNotBeNull().status.value shouldBe 500
                    wire.server.requestCount shouldBe before + 1
                }
            }
            wire.server.enqueue(s3Error(503, "SlowDown"))
            val throttled = runCatching { calls[0]() }.exceptionOrNull().shouldNotBeNull().asThrown()
            RetryPolicy.classify(failed(throttled)) shouldBe RetryClass.THROTTLED
            wire.server.requestCount shouldBe calls.size + 1
        }
        WireClient().use { fresh ->
            // And: a connection, new, closed before any answer
            fresh.server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())

            // When
            val dropped = runCatching { fresh.transport.headObject(HeadRequest(fresh.target())) }.exceptionOrNull()

            // Then: one request, and a failure with no response
            RetryPolicy.classify(failed(dropped.shouldNotBeNull().asThrown())) shouldBe RetryClass.NO_RESPONSE
            fresh.server.requestCount shouldBe 1
        }
    }

    @Test
    fun `a bodiless request on a stale pooled connection is sent again by OkHttp, below the call's one attempt`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: a HEAD that pools a connection, and S3 closing it as the next HEAD arrives (PRB-A:E4's shape)
                wire.server.enqueue(ok(null, "Content-Length" to "1"))
                wire.server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
                wire.server.enqueue(ok(null, "Content-Length" to "2"))
                wire.transport.headObject(HeadRequest(wire.target()))

                // When
                val head = wire.transport.headObject(HeadRequest(wire.target()))

                // Then: OkHttp sent it again on a new connection, and the call got its answer, with no retry of the
                // SDK's or the engine's policy (gate 8: bodiless and small replayable requests)
                head.size shouldBe 2
                wire.server.requestCount shouldBe 3
            }
        }

    @Test
    fun `a 408 is sent once more by OkHttp, below the call's one attempt`() = runTest(timeout = 60.seconds) {
        WireClient().use { wire ->
            // Given: a proxy's 408 to a HEAD, then S3's answer; two 408s to another HEAD; and a 408 to a part of
            // 1.5 MiB, whose aws-chunked body is one-shot
            fun timedOut() = MockResponse.Builder().code(408).build()
            wire.server.enqueue(timedOut())
            wire.server.enqueue(ok(null, "Content-Length" to "3"))
            repeat(3) { wire.server.enqueue(timedOut()) }
            val size = 3 * MIB / 2
            val file = randomFile(size)

            // When
            val head = wire.transport.headObject(HeadRequest(wire.target()))
            val afterAnswer = wire.server.requestCount
            val twice = runCatching { wire.transport.headObject(HeadRequest(wire.target())) }
                .exceptionOrNull().shouldNotBeNull().asThrown()
            val afterTwice = wire.server.requestCount
            val part = runCatching {
                wire.transport.uploadPart(
                    PartRequest(wire.target(), "u", 1, size),
                    UploadBody.FileRegion(file, 0, size - 1),
                    counter(size)
                )
            }.exceptionOrNull().shouldNotBeNull().asThrown()

            // Then: OkHttp sent the first HEAD again by itself, and the call got S3's answer; it gave up at a second
            // 408, which the call threw and the policy calls a request timeout, counted on the transient tier only
            // when its attempt is countable (spikes S8, S6); it never sent the one-shot body again
            // (RetryAndFollowUpInterceptor.kt:232-255)
            head.size shouldBe 3
            afterAnswer shouldBe 2
            afterTwice shouldBe 4
            S3ResponseDetails.of(twice).shouldNotBeNull().statusCode shouldBe 408
            RetryPolicy.classify(failed(twice)) shouldBe RetryClass.REQUEST_TIMEOUT
            S3ResponseDetails.of(part).shouldNotBeNull().statusCode shouldBe 408
            wire.server.requestCount shouldBe 5
        }
    }

    @Test
    fun `S3's error responses come as the SDK made them, and the policy classifies each by code then status`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: a bodiless 404 to a HEAD, a 412 and a 416 to GETs, a 503 SlowDown to a PUT, S3's 404
                // NoSuchUpload and 400 InvalidPart to Completes with S3's extra elements, and 200s to Completes that
                // embed S3's errors, which the SDK reports as 500s keeping the code (spike J4 1a, 1b, 1f, 1g)
                val file = randomFile(10)
                val target = wire.target()
                val head: suspend () -> Unit = { wire.transport.headObject(HeadRequest(target)) }
                val get: suspend () -> Unit = {
                    val request = GetRequest(target, S3ByteRange.From(10), "\"pin\"")
                    wire.transport.getObject(request, MemorySink(), counter())
                }
                val put: suspend () -> Unit = {
                    val request = PutRequest(target, null, emptyMap(), null, 10)
                    wire.transport.putObject(request, UploadBody.FileRegion(file, 0, 9), counter())
                }
                val complete: suspend () -> Unit = {
                    val request = CompleteRequest(target, "u", listOf(CompletedPart(1, "\"a\"")))
                    wire.transport.completeMultipartUpload(request)
                }
                fun embedded(code: String) = ok(s3ErrorXml(code, "S3's message for $code"))
                val cases = listOf(
                    Triple(MockResponse.Builder().code(404).build(), head, RetryClass.REFUSED),
                    Triple(s3Error(412, "PreconditionFailed"), get, RetryClass.PRECONDITION_FAILED),
                    Triple(s3Error(416, "InvalidRange"), get, RetryClass.RANGE_NOT_SATISFIABLE),
                    Triple(s3Error(503, "SlowDown"), put, RetryClass.THROTTLED),
                    Triple(s3Error(404, "NoSuchUpload", "<UploadId>u</UploadId>"), complete, RetryClass.NO_SUCH_UPLOAD),
                    Triple(
                        s3Error(400, "InvalidPart", "<UploadId>u</UploadId><PartNumber>1</PartNumber>"),
                        complete,
                        RetryClass.INVALID_PART
                    ),
                    Triple(embedded("InternalError"), complete, RetryClass.TRANSIENT),
                    Triple(embedded("SlowDown"), complete, RetryClass.THROTTLED),
                    Triple(embedded("NoSuchUpload"), complete, RetryClass.NO_SUCH_UPLOAD),
                    Triple(embedded("InvalidPart"), complete, RetryClass.INVALID_PART),
                    Triple(embedded("AccessDenied"), complete, RetryClass.TRANSIENT)
                )
                val statuses = listOf(404, 412, 416, 503, 404, 400, 500, 500, 500, 500, 500)
                val codes = listOf(
                    "NotFound", "PreconditionFailed", "InvalidRange", "SlowDown", "NoSuchUpload", "InvalidPart",
                    "InternalError", "SlowDown", "NoSuchUpload", "InvalidPart", "AccessDenied"
                )

                // When / Then
                cases.forEachIndexed { index, (response, call, expected) ->
                    withClue(codes[index]) {
                        wire.server.enqueue(response)
                        val thrown = runCatching { call() }.exceptionOrNull().shouldNotBeNull().asThrown()
                        val details = S3ResponseDetails.of(thrown).shouldNotBeNull()
                        details.statusCode shouldBe statuses[index]
                        details.errorCode shouldBe codes[index]
                        RetryPolicy.classify(failed(thrown)) shouldBe expected
                    }
                }
            }
        }

    @Test
    fun `a file gone since its inspection fails as a local file's, before anything is sent`() =
        runTest(timeout = 60.seconds) {
            WireClient().use { wire ->
                // Given: a small file and one over 1 MiB, deleted after the upload inspected them
                val small = randomFile(100).apply { delete() }
                val large = randomFile(2 * MIB).apply { delete() }
                val uploads: List<suspend () -> Unit> = listOf(
                    {
                        wire.transport.putObject(
                            PutRequest(wire.target(), null, emptyMap(), null, 100),
                            UploadBody.FileRegion(small, 0, 99),
                            counter()
                        )
                    },
                    {
                        wire.transport.uploadPart(
                            PartRequest(wire.target(), "u", 1, 100),
                            UploadBody.FileRegion(small, 0, 99),
                            counter()
                        )
                    },
                    {
                        wire.transport.uploadPart(
                            PartRequest(wire.target(), "u", 2, 2 * MIB),
                            UploadBody.FileRegion(large, 0, 2 * MIB - 1),
                            counter()
                        )
                    }
                )

                // When / Then: the file's FileNotFoundException is in the chain (§5.7 step 5), so the policy calls it
                // a local file's failure, the mapper's local-file error, and no request reached the server
                uploads.forEachIndexed { index, upload ->
                    withClue(index) {
                        val thrown = runCatching { upload() }.exceptionOrNull().shouldNotBeNull().asThrown()
                        val chain = generateSequence(thrown) { it.cause }.toList()
                        withClue(chain.joinToString(" <- ") { it.javaClass.name }) {
                            chain.any { it is FileNotFoundException } shouldBe true
                        }
                        RetryPolicy.classify(failed(thrown)) shouldBe RetryClass.LOCAL_FILE
                        RetryPolicy.mapped(failed(thrown), S3Action.UPLOAD)
                            .shouldBeInstanceOf<AmplifyS3LocalFileException>()
                    }
                }
                wire.server.requestCount shouldBe 0
            }
        }

    @Test
    fun `a Content-Range is read only as a byte range in order`() {
        // Given / When / Then
        parseContentRange("bytes 0-99/300") shouldBe ContentRange(0, 99, 300)
        parseContentRange("bytes 0-0/*") shouldBe ContentRange(0, 0, null)
        listOf(null, "", "bytes 99-0/300", "bytes */300", "items 0-9/10", "bytes 0-99/x", "bytes 1-2/3 ").forEach {
            withClue(it) { parseContentRange(it).shouldBeNull() }
        }
    }
}
