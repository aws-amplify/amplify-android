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

import aws.sdk.kotlin.services.s3.model.Delete
import aws.sdk.kotlin.services.s3.model.DeleteObjectsRequest
import aws.sdk.kotlin.services.s3.model.ObjectIdentifier
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.support.CancellationGate
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.CountingCredentials
import com.amplifyframework.storage.s3.client.support.OperationRecorder
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.authorization
import com.amplifyframework.storage.s3.client.support.host
import com.amplifyframework.storage.s3.client.support.inCancelledCaller
import com.amplifyframework.storage.s3.client.support.s3DeleteResult
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testCredentials
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** removeMany through a real SDK client whose HTTP engine records each request and answers it; needs Robolectric. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class RemoveManyTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    // The default bucket in us-east-1, with a buckets entry in eu-west-1.
    private val configuration = AmplifyS3ClientConfiguration(
        region = "us-east-1",
        bucket = "my-app-bucket",
        buckets = mapOf("archive" to S3BucketInfo("my-archive", "eu-west-1"))
    )

    // A delete's 403 suggestion, which REMOVE_MANY gets as REMOVE does.
    private val deleteDenied = "Check that the IAM policy of the credentials, and the bucket policy, allow " +
        "s3:DeleteObject on this path. A missing object is not the cause: S3 answers an allowed delete of one with " +
        "success."

    private val retryLater = "This is usually temporary. Retry the operation later."

    // A client whose SDK calls never retry, so each failure costs one request.
    private val noRetries = AmplifyS3ClientOptions { configureClient { retryStrategy { maxAttempts = 1 } } }

    private val entryWithoutKey = Expected(
        AmplifyS3UnknownException::class,
        "S3's delete response has an entry without a key.",
        "Retry the operation; if it fails the same way, check any endpoint set in configureClient, since S3 sends " +
            "the key of every object it reports."
    )

    /** What a failure should be. */
    private data class Expected(
        val type: KClass<out AmplifyS3Exception>,
        val message: String,
        val suggestion: String,
        val statusCode: Int? = null,
        val s3ErrorCode: String? = null
    )

    private infix fun AmplifyS3Exception.shouldMatch(expected: Expected) = withClue(expected.message) {
        this::class shouldBe expected.type
        message shouldBe expected.message
        recoverySuggestion shouldBe expected.suggestion
        statusCode shouldBe expected.statusCode
        s3ErrorCode shouldBe expected.s3ErrorCode
    }

    // Each renders the error a caller or a log sink can see; none may hold [text].
    private fun AmplifyS3Exception.shouldNotShow(text: String) = listOf(
        message.orEmpty(),
        recoverySuggestion,
        toString(),
        stackTraceToString()
    ).forEach { it shouldNotContain text }

    // The refusal of a path with [character], a code point XML 1.0 can't carry.
    private fun notXml(character: String) = Expected(
        AmplifyS3ValidationException::class,
        "A path has the character $character, which XML 1.0 can't carry, and removeMany sends its paths to S3 as XML.",
        "Remove that object with AmplifyS3Client.remove, which sends its key in the URL."
    )

    // The DeleteObjects input for [keys] in [bucket]: the keys alone, Quiet false, every other field unset.
    private fun expectedInput(keys: List<String>, bucket: String = "my-app-bucket") = DeleteObjectsRequest {
        this.bucket = bucket
        delete = Delete {
            objects = keys.map { sent -> ObjectIdentifier { key = sent } }
            quiet = false
        }
    }

    // S3's answer to a DeleteObjects that reports [removed] as removed and [denied] as AccessDenied, in that order.
    private fun deleteResult(removed: List<String>, denied: List<String> = emptyList()): HttpResponse = s3DeleteResult(
        removed.joinToString("") { "<Deleted><Key>${it.xmlEscaped()}</Key></Deleted>" } +
            denied.joinToString("") {
                "<Error><Key>${it.xmlEscaped()}</Key><Code>AccessDenied</Code><Message>Access Denied</Message></Error>"
            }
    )

    // The text as XML element content, with a CR left raw, as S3 sends it.
    private fun String.xmlEscaped() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    // An engine that answers each DeleteObjects by reporting every key it sent as removed.
    private fun removingEngine() = CapturingHttpEngine { deleteResult(it.deleteBody().keys) }

    /**
     * A DeleteObjects body's keys and its Quiet value, as a conforming XML parser reads them, as S3's does: it reads a
     * raw CR or CRLF as an LF, so a CR the SDK left raw would come back changed.
     */
    private data class DeleteBody(val keys: List<String>, val quiet: String?)

    private val HttpRequest.bodyBytes: ByteArray
        get() = (body as HttpBody.Bytes).bytes()

    private fun HttpRequest.deleteBody(): DeleteBody {
        val factory = DocumentBuilderFactory.newInstance()
        // No document type, so no entity is ever resolved.
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(bodyBytes))
        fun texts(tag: String) = document.getElementsByTagName(tag).let { nodes ->
            List(nodes.length) { nodes.item(it).textContent }
        }
        return DeleteBody(texts("Key"), texts("Quiet").singleOrNull())
    }

    // The header names a SigV4 Authorization header signs.
    private val HttpRequest.signedHeaders: List<String>
        get() = authorization.substringAfter("SignedHeaders=", "").substringBefore(",").split(';')

    // The CRC-32 (IEEE) of [body] as x-amz-checksum-crc32 carries it: its four bytes, big-endian, in base64.
    private fun crc32Checksum(body: ByteArray): String {
        val crc = CRC32().apply { update(body) }.value
        return Base64.getEncoder().encodeToString(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(crc.toInt()).array())
    }

    private fun paths(keys: List<String>) = keys.map { S3Path.fromString(it) }

    @Test
    fun `the keys go in order, 1,000 to a DeleteObjects, and the result joins every batch's entries in order`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, and whose engine answers each DeleteObjects with its
            // first key as AccessDenied and its other keys as removed
            val recorder = OperationRecorder()
            val engine = CapturingHttpEngine { request ->
                val keys = request.deleteBody().keys
                deleteResult(removed = keys.drop(1), denied = keys.take(1))
            }
            val client = testClient(
                options = AmplifyS3ClientOptions { configureClient { interceptors += recorder } },
                engine = engine
            )
            val keys = List(2_500) { "photos/$it.jpg" }

            // When
            val result = client.removeMany(paths(keys)).shouldBeSuccess().data

            // Then: three DeleteObjects, the first 1,000 keys, the next 1,000 and the last 500, in order, each with
            // only the default bucket, the keys and Quiet false; removedItems has the other 2,497 keys in order, each
            // with only its path, failures the first key of each batch, in order, with S3's code and message, and
            // nothing is unsent
            recorder.operations.map { (it.second as DeleteObjectsRequest).delete?.objects?.size } shouldBe
                listOf(1_000, 1_000, 500)
            recorder.operations shouldBe keys.chunked(1_000).map { "DeleteObjects" to expectedInput(it) }
            val failed = listOf(keys[0], keys[1_000], keys[2_000])
            result shouldBe S3RemoveManyResult(
                removedItems = keys.filterNot { it in failed }.map { S3Item(it) },
                failures = failed.map { S3RemoveManyResult.Failure(it, "AccessDenied", "Access Denied", null) },
                unsentPaths = emptyList()
            )
        }

    @Test
    fun `an empty list sends nothing, asks neither provider, and returns an empty result`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose engine records requests, and whose credentials and identity ID providers count
            // their calls
            val identityCalls = AtomicInteger()
            val credentials = CountingCredentials()
            val engine = removingEngine()
            val client = testClient(
                options = AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                },
                engine = engine,
                credentials = credentials
            )

            // When
            val result = client.removeMany(emptyList()).shouldBeSuccess().data

            // Then
            result shouldBe S3RemoveManyResult(emptyList(), emptyList(), emptyList())
            engine.requests.shouldBeEmpty()
            credentials.calls shouldBe 0
            identityCalls.get() shouldBe 0
        }

    @Test
    fun `each request is a signed POST of the delete subresource with the CRC32 of the body the SDK sends`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose engine records requests and reports every key as removed
            val engine = removingEngine()
            val client = testClient(engine = engine)

            // When
            val result = client.removeMany(paths(listOf("photos/a.jpg", "photos/b.jpg"))).shouldBeSuccess().data

            // Then: one POST of "/?delete=", the SDK writing the empty value's "=", to the default bucket's regional
            // host, with an application/xml body; its x-amz-checksum-crc32 is the CRC-32 of that body, which the SDK
            // computed, and it has no Content-MD5, and no x-amz-sdk-checksum-algorithm, which this SDK sends only for
            // an input that names an algorithm; the signature is for us-east-1 and covers the checksum; both keys come
            // back removed
            val request = engine.requests.single()
            request.method shouldBe HttpMethod.POST
            request.url.toString() shouldBe "https://my-app-bucket.s3.us-east-1.amazonaws.com/?delete="
            request.headers["Content-Type"] shouldBe "application/xml"
            request.headers["x-amz-checksum-crc32"] shouldBe crc32Checksum(request.bodyBytes)
            request.headers["Content-MD5"].shouldBeNull()
            request.headers["x-amz-sdk-checksum-algorithm"].shouldBeNull()
            request.authorization shouldContain "/us-east-1/s3/aws4_request"
            request.signedHeaders shouldContain "x-amz-checksum-crc32"
            result shouldBe S3RemoveManyResult(listOf(S3Item("photos/a.jpg"), S3Item("photos/b.jpg")), emptyList())
        }

    @Test
    fun `the keys are sent as given, duplicates included, with each CR escaped, so an XML parser reads each back`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose engine records requests and answers with an empty DeleteResult, and keys with a
            // space, the characters XML escapes, quotes, a tab, an LF, a CR, a CRLF, U+007F, U+0085, U+2028, U+FFFD, a
            // private-use character, non-Latin letters and an emoji, the first one again at the end
            val engine = CapturingHttpEngine { s3DeleteResult("") }
            val client = testClient(engine = engine)
            val keys = listOf(
                "photos/a b.jpg",
                "a<b>&\"'.txt",
                "tab\tline\nfeed",
                "carriage\rreturn",
                "crlf\r\n.txt",
                "del\u007Fnext\u0085line\u2028replacement\uFFFD",
                "private\uE000use",
                "\u00E9/\u65E5\u672C/\uD83D\uDE00.txt",
                "photos/a b.jpg"
            )

            // When
            val result = client.removeMany(paths(keys)).shouldBeSuccess().data

            // Then: one request, from whose body a conforming XML parser reads each key exactly, in order, the
            // duplicate included, and Quiet as "false"; no CR is raw, since the SDK writes it as a character
            // reference, which S3's parser keeps; S3 reported nothing, so the result is empty
            val request = engine.requests.single()
            request.deleteBody() shouldBe DeleteBody(keys, quiet = "false")
            val body = request.bodyBytes.decodeToString()
            body shouldNotContain "\r"
            body shouldContain "<Key>carriage&#xD;return</Key>"
            result shouldBe S3RemoveManyResult(emptyList(), emptyList())
        }

    @Test
    fun `the result has what S3 reported for each key, removed with the delete marker's version ID or failed`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 reporting "photos/a.jpg" as removed; "photos/b.jpg" with a delete marker and its version ID,
            // as a versioned bucket does, and a VersionId, which S3 sends only for a version the request names;
            // "photos/c.jpg" with the delete marker version ID "null", as a bucket whose versioning is suspended does;
            // "private/d.jpg" as AccessDenied; and "photos/e.jpg" as InternalError with the version ID "v1"
            val marker = "3HL4kqtJlcpXroDTDmJ+rmSpXd3dIbrHY+MTRCxf3vjVBH40Nr8X8gdRQBpUMLUo"
            val internalError = "We encountered an internal error. Please try again."
            val engine = CapturingHttpEngine {
                s3DeleteResult(
                    "<Deleted><Key>photos/a.jpg</Key></Deleted>" +
                        "<Deleted><Key>photos/b.jpg</Key><VersionId>v0</VersionId><DeleteMarker>true</DeleteMarker>" +
                        "<DeleteMarkerVersionId>$marker</DeleteMarkerVersionId></Deleted>" +
                        "<Deleted><Key>photos/c.jpg</Key><DeleteMarker>true</DeleteMarker>" +
                        "<DeleteMarkerVersionId>null</DeleteMarkerVersionId></Deleted>" +
                        "<Error><Key>private/d.jpg</Key><Code>AccessDenied</Code><Message>Access Denied</Message>" +
                        "</Error><Error><Key>photos/e.jpg</Key><VersionId>v1</VersionId><Code>InternalError</Code>" +
                        "<Message>$internalError</Message></Error>"
                )
            }
            val logger = RecordingLogger()
            val client = testClient(engine = engine, logger = logger)
            val keys = listOf("photos/a.jpg", "photos/b.jpg", "photos/c.jpg", "private/d.jpg", "photos/e.jpg")

            // When
            val result = client.removeMany(paths(keys)).shouldBeSuccess().data

            // Then: each removed key with only its path and the delete marker's version ID as S3 sent it, the
            // suspended bucket's the four-letter string; each failure with S3's code, message and version ID; S3's
            // order kept; and a call whose batch S3 answered logs nothing, though some keys failed
            result shouldBe S3RemoveManyResult(
                removedItems = listOf(
                    S3Item("photos/a.jpg"),
                    S3Item("photos/b.jpg", versionId = marker),
                    S3Item("photos/c.jpg", versionId = "null")
                ),
                failures = listOf(
                    S3RemoveManyResult.Failure("private/d.jpg", "AccessDenied", "Access Denied", null),
                    S3RemoveManyResult.Failure("photos/e.jpg", "InternalError", internalError, "v1")
                )
            )
            logger.messages.shouldBeEmpty()
        }

    @Test
    fun `each echoed key is reported as sent, exactly, else by its form with CR and CRLF read as LF, if unshared`() =
        runTest(timeout = 10.seconds) {
            // Given: echoes with raw CRs, as S3 sends them and the SDK's parser keeps them; the same echoes with each
            // CR or CRLF read as an LF, as a parser with XML's line-end rule gives them; a CR key sent twice, echoed
            // as LF; two keys that differ only in Unicode normalization; forms that two sent keys share, echoed both
            // ways; and an echo of no sent key
            data class Case(
                val name: String,
                val sent: List<String>,
                val response: String,
                val removed: List<String>,
                val failed: List<String> = emptyList()
            )
            val withCrs = listOf("dir/a\r\nb.txt", "dir/c\rd.txt", "dir/e\rf.txt")
            val shared = listOf("x\r\ny", "x\ny", "p\r\nq", "p\rq")
            fun deleted(vararg keys: String) = keys.joinToString("") { "<Deleted><Key>$it</Key></Deleted>" }
            fun denied(key: String) =
                "<Error><Key>$key</Key><Code>AccessDenied</Code><Message>Access Denied</Message></Error>"
            val cases = listOf(
                Case(
                    "raw line ends, as S3 echoes them",
                    withCrs,
                    deleted("dir/a\r\nb.txt", "dir/c\rd.txt") + denied("dir/e\rf.txt"),
                    removed = withCrs.take(2),
                    failed = withCrs.drop(2)
                ),
                Case(
                    "each CR or CRLF read as an LF",
                    withCrs,
                    deleted("dir/a\nb.txt", "dir/c\nd.txt") + denied("dir/e\nf.txt"),
                    removed = withCrs.take(2),
                    failed = withCrs.drop(2)
                ),
                Case(
                    "a CR key sent twice, whose form is still that key's alone",
                    listOf("dir/c\rd.txt", "dir/c\rd.txt"),
                    deleted("dir/c\nd.txt", "dir/c\nd.txt"),
                    removed = listOf("dir/c\rd.txt", "dir/c\rd.txt")
                ),
                Case(
                    "an NFC and an NFD key, which are two objects in S3",
                    listOf("photos/caf\u00E9.jpg", "photos/cafe\u0301.jpg"),
                    deleted("photos/cafe\u0301.jpg", "photos/caf\u00E9.jpg"),
                    removed = listOf("photos/cafe\u0301.jpg", "photos/caf\u00E9.jpg")
                ),
                Case(
                    "forms two sent keys share, read as LF, which keep S3's form",
                    shared,
                    deleted("x\ny", "x\ny", "p\nq", "p\nq"),
                    removed = listOf("x\ny", "x\ny", "p\nq", "p\nq")
                ),
                Case(
                    "forms two sent keys share, echoed raw",
                    shared,
                    deleted("x\r\ny", "x\ny", "p\r\nq", "p\rq"),
                    removed = shared
                ),
                Case(
                    "an echo of no sent key, which is kept as S3 sent it",
                    listOf("a.txt"),
                    deleted("b.txt"),
                    removed = listOf("b.txt")
                )
            )

            cases.forEach { case ->
                val client = testClient(engine = CapturingHttpEngine { s3DeleteResult(case.response) })

                // When
                val result = client.removeMany(paths(case.sent)).shouldBeSuccess().data

                // Then: each path is the key as sent, in S3's order, CRs included, wherever one sent key matches
                withClue(case.name) {
                    result.removedItems.map { it.path } shouldBe case.removed
                    result.failures.map { it.path } shouldBe case.failed
                }
            }
        }

    @Test
    fun `an entry without a key, or with an empty one, fails a first batch as unknown, whether removed or not`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering with a removed entry that has a delete marker but no key; an AccessDenied error
            // without a key; and a removed entry with an empty key beside one with the key
            val responses = listOf(
                "<Deleted><DeleteMarker>true</DeleteMarker><DeleteMarkerVersionId>marker-1</DeleteMarkerVersionId>" +
                    "</Deleted>",
                "<Error><Code>AccessDenied</Code><Message>Access Denied</Message></Error>",
                "<Deleted><Key>photos/a.jpg</Key></Deleted><Deleted><Key></Key></Deleted>"
            )

            responses.forEach { elements ->
                val engine = CapturingHttpEngine { s3DeleteResult(elements) }
                val client = testClient(engine = engine)

                // When
                val error = client.removeMany(paths(listOf("photos/a.jpg"))).shouldBeFailure().error

                // Then: unknown, suggesting a retry, with no status, no S3 code and nothing underneath, after one
                // request: the entry can't be reported
                withClue(elements) {
                    error shouldMatch entryWithoutKey
                    error.cause.shouldBeNull()
                    engine.requests.size shouldBe 1
                }
            }
        }

    @Test
    fun `every batch goes to the bucket the option names, through its region's client, never accelerated`() =
        runTest(timeout = 10.seconds) {
            // Given: a client with useAccelerateEndpoint on, whose default bucket is in us-east-1, with "archive" in
            // eu-west-1, and 1,001 keys, two batches
            val engine = removingEngine()
            val client = testClient(
                configuration,
                options = AmplifyS3ClientOptions { useAccelerateEndpoint = true },
                engine = engine
            )
            val cases = listOf(
                S3Bucket.fromBucketInfo(S3BucketInfo("my-photos", "ap-south-1")) to "ap-south-1",
                S3Bucket.fromOutputs("archive") to "eu-west-1",
                null to "us-east-1"
            )
            val keys = List(1_001) { "photos/$it.jpg" }

            // When: removeMany removes the keys in each bucket
            val results = cases.map { (bucket, _) ->
                client.removeMany(paths(keys), S3RemoveManyOptions { this.bucket = bucket }).shouldBeSuccess().data
            }

            // Then: two DeleteObjects per bucket, 1,000 keys and then 1, each to its bucket's regional host, not the
            // accelerate endpoint, signed for its region; every key comes back removed
            engine.requests.map { it.host } shouldBe listOf(
                "my-photos.s3.ap-south-1.amazonaws.com",
                "my-photos.s3.ap-south-1.amazonaws.com",
                "my-archive.s3.eu-west-1.amazonaws.com",
                "my-archive.s3.eu-west-1.amazonaws.com",
                "my-app-bucket.s3.us-east-1.amazonaws.com",
                "my-app-bucket.s3.us-east-1.amazonaws.com"
            )
            engine.requests.map { it.deleteBody().keys.size } shouldBe listOf(1_000, 1, 1_000, 1, 1_000, 1)
            engine.requests.zip(cases.flatMap { listOf(it, it) }).forEach { (request, case) ->
                withClue(case) { request.authorization shouldContain "/${case.second}/s3/aws4_request" }
            }
            results.forEach { it.removedItems.map { item -> item.path } shouldBe keys }
        }

    @Test
    fun `a dotted bucket's keys are removed with acceleration on, since DeleteObjects skips the acceleration check`() =
        runTest(timeout = 10.seconds) {
            // Given: a client with useAccelerateEndpoint on whose default bucket has a dot, which an accelerated
            // request refuses
            val engine = removingEngine()
            val client = testClient(
                configuration.copy(bucket = "my.app.bucket"),
                options = AmplifyS3ClientOptions { useAccelerateEndpoint = true },
                engine = engine
            )

            // When
            val result = client.removeMany(paths(listOf("a.txt"))).shouldBeSuccess().data

            // Then: the DeleteObjects goes path-style to the regional host, as an unaccelerated request does
            engine.requests.map { it.url.toString() } shouldBe
                listOf("https://s3.us-east-1.amazonaws.com/my.app.bucket/?delete=")
            result.removedItems shouldBe listOf(S3Item("a.txt"))
        }

    @Test
    fun `a first batch that fails as a whole fails the call, sends no later batch, and shows no key`() =
        runTest(timeout = 10.seconds) {
            // Given: 2,001 keys, three batches, each with an identity ID, and S3 answering the first DeleteObjects
            // with 503 SlowDown, 403 AccessDenied, a bodiless 403, 404 NoSuchBucket, or 200 with an InternalError
            // body, the messages naming a key, on a client whose SDK calls never retry
            val prefix = "private/us-east-1:abcd/secret/"
            val keys = List(2_001) { "$prefix$it.jpg" }
            val denied = "User: arn:aws:sts::123456789012:assumed-role/unauthRole/CognitoIdentityCredentials is not " +
                "authorized to perform: s3:DeleteObject on resource: \"arn:aws:s3:::my-app-bucket/${keys[0]}\""
            val cases = listOf(
                Triple(
                    s3Response(503, s3ErrorXml("SlowDown", "Please reduce your request rate for ${keys[0]}")),
                    Expected(
                        AmplifyS3ServiceException::class,
                        "S3 could not complete the request. S3 returned HTTP 503 SlowDown.",
                        retryLater,
                        statusCode = 503,
                        s3ErrorCode = "SlowDown"
                    ),
                    "AmplifyS3ServiceException, HTTP 503 SlowDown, request REQXML"
                ),
                Triple(
                    s3Response(403, s3ErrorXml("AccessDenied", denied)),
                    Expected(
                        AmplifyS3AccessDeniedException::class,
                        "S3 denied access. S3 returned HTTP 403 AccessDenied.",
                        deleteDenied,
                        statusCode = 403,
                        s3ErrorCode = "AccessDenied"
                    ),
                    "AmplifyS3AccessDeniedException, HTTP 403 AccessDenied, request REQXML"
                ),
                Triple(
                    s3Response(403),
                    Expected(
                        AmplifyS3AccessDeniedException::class,
                        "S3 denied access. S3 returned HTTP 403 with no error code.",
                        "$deleteDenied S3 sent no error code (a HEAD response never has one), so this can also be " +
                            "a wrong device clock or rejected credentials.",
                        statusCode = 403
                    ),
                    "AmplifyS3AccessDeniedException, HTTP 403 with no error code, request REQHDR"
                ),
                Triple(
                    s3Response(404, s3ErrorXml("NoSuchBucket", "The bucket is gone, so ${keys[0]} stays")),
                    Expected(
                        AmplifyS3NotFoundException::class,
                        "The bucket does not exist. S3 returned HTTP 404 NoSuchBucket.",
                        "Check the bucket's name and region in AmplifyS3ClientConfiguration, or in the S3Bucket " +
                            "passed in the options.",
                        statusCode = 404,
                        s3ErrorCode = "NoSuchBucket"
                    ),
                    "AmplifyS3NotFoundException, HTTP 404 NoSuchBucket, request REQXML"
                ),
                // The SDK reads a 200 whose body is S3's <Error> as a 500.
                Triple(
                    s3Response(200, s3ErrorXml("InternalError", "We could not remove ${keys[0]}.")),
                    Expected(
                        AmplifyS3ServiceException::class,
                        "S3 could not complete the request. S3 returned HTTP 500 InternalError.",
                        retryLater,
                        statusCode = 500,
                        s3ErrorCode = "InternalError"
                    ),
                    "AmplifyS3ServiceException, HTTP 500 InternalError, request REQXML"
                )
            )

            cases.forEach { (answer, expected, described) ->
                val engine = CapturingHttpEngine { answer }
                val logger = RecordingLogger()
                val client = testClient(options = noRetries, engine = engine, logger = logger)

                // When
                val error = client.removeMany(paths(keys)).shouldBeFailure().error

                // Then: the batch's mapped error, with a delete's 403 suggestion, after one request, so no later
                // batch is sent; one debug line, exactly, and no text or log line holds a key
                withClue(described) {
                    error shouldMatch expected
                    error.cause.shouldBeInstanceOf<RedactedCause>()
                    engine.requests.size shouldBe 1
                    logger.messages shouldBe listOf(
                        LogLevel.Debug to "Could not remove the objects: $described, cause " +
                            "aws.sdk.kotlin.services.s3.model.S3Exception."
                    )
                    error.shouldNotShow(prefix)
                }
            }
        }

    @Test
    fun `a later batch that fails as a whole returns its keys as failures and leaves the keys after it unsent`() =
        runTest(timeout = 10.seconds) {
            // Given: 2,500 keys, three batches, each with an identity ID; S3 reporting the first batch's first key as
            // AccessDenied and its other keys as removed, and the second batch failing as a whole: with 503 SlowDown,
            // whose message names a key; with 403 AccessDenied, whose message names the principal, the account and a
            // key; with 200 and an InternalError body; with no response, after an I/O error; with an entry without a
            // key; or because the app's credentials provider fails for it; on a client whose SDK calls never retry
            val prefix = "private/us-east-1:abcd/secret/"
            val keys = List(2_500) { "$prefix$it.jpg" }
            val slowDown = "Please reduce your request rate for ${keys[1_000]}"
            val denied = "User: arn:aws:sts::123456789012:assumed-role/unauthRole/CognitoIdentityCredentials is not " +
                "authorized to perform: s3:DeleteObject on resource: \"arn:aws:s3:::my-app-bucket/${keys[1_000]}\""
            val internalError = "We could not remove ${keys[1_000]}."
            data class Case(
                val name: String,
                val code: String?,
                // S3's message for the batch, which no rendering of the result may hold.
                val s3Message: String? = null,
                // A provider failure stops the request before it reaches the engine.
                val reachedEngine: Int = 2,
                val credentials: AwsCredentialsProvider<AwsCredentials> = testCredentials,
                val second: suspend (HttpRequest) -> HttpResponse = { deleteResult(it.deleteBody().keys) }
            )
            val providerCalls = AtomicInteger()
            val failingOnItsSecondCall = AwsCredentialsProvider<AwsCredentials> {
                if (providerCalls.incrementAndGet() == 2) throw IllegalStateException("The session expired.")
                testCredentials.resolve()
            }
            val cases = listOf(
                Case("503 SlowDown", "SlowDown", slowDown) { s3Response(503, s3ErrorXml("SlowDown", slowDown)) },
                Case("403 AccessDenied", "AccessDenied", denied) {
                    s3Response(403, s3ErrorXml("AccessDenied", denied))
                },
                Case("an InternalError body with 200", "InternalError", internalError) {
                    s3Response(200, s3ErrorXml("InternalError", internalError))
                },
                Case("an I/O error", null) {
                    throw HttpException(IOException("Connection reset by peer"), retryable = true)
                },
                Case("an entry without a key", null) {
                    s3DeleteResult("<Deleted><DeleteMarker>true</DeleteMarker></Deleted>")
                },
                Case("the credentials provider failing", null, reachedEngine = 1, credentials = failingOnItsSecondCall)
            )

            cases.forEach { case ->
                val requests = AtomicInteger()
                val engine = CapturingHttpEngine { request ->
                    when (requests.incrementAndGet()) {
                        1 -> request.deleteBody().keys.let { deleteResult(removed = it.drop(1), denied = it.take(1)) }
                        2 -> case.second(request)
                        else -> throw AssertionError("A third batch was sent.")
                    }
                }
                val logger = RecordingLogger()
                val client = testClient(
                    options = noRetries,
                    engine = engine,
                    logger = logger,
                    credentials = case.credentials
                )

                // When
                val result = client.removeMany(paths(keys)).shouldBeSuccess().data

                // Then: success, as an earlier batch's outcome is known: the first batch's other keys removed; its
                // per-key failure, then each key of the second, in order, with that batch's S3 code, or none without
                // one, and neither a message nor a version ID; the third batch's keys unsent, in order, and never sent;
                // no rendering of the result holds S3's message for the batch, and no log line holds a key
                withClue(case.name) {
                    result shouldBe S3RemoveManyResult(
                        removedItems = keys.subList(1, 1_000).map { S3Item(it) },
                        failures = listOf(S3RemoveManyResult.Failure(keys[0], "AccessDenied", "Access Denied", null)) +
                            keys.subList(1_000, 2_000).map { S3RemoveManyResult.Failure(it, case.code, null, null) },
                        unsentPaths = keys.drop(2_000)
                    )
                    engine.requests.size shouldBe case.reachedEngine
                    case.s3Message?.let { result.toString() shouldNotContain it }
                    result.toString() shouldNotContain "arn:aws"
                    logger.messages.forEach { (_, message) -> message shouldNotContain prefix }
                }
            }
            providerCalls.get() shouldBe 2
        }

    @Test
    fun `a last batch that fails as a whole adds its keys after the earlier per-key failures, leaving none unsent`() =
        runTest(timeout = 10.seconds) {
            // Given: 2,500 keys, three batches; S3 reporting the first batch's first key as AccessDenied and its other
            // keys as removed, every key of the second as removed, and failing the third, the last, as a whole with
            // 503 SlowDown; on a client whose SDK calls never retry
            val keys = List(2_500) { "photos/$it.jpg" }
            val requests = AtomicInteger()
            val engine = CapturingHttpEngine { request ->
                val sent = request.deleteBody().keys
                when (requests.incrementAndGet()) {
                    1 -> deleteResult(removed = sent.drop(1), denied = sent.take(1))
                    2 -> deleteResult(sent)
                    else -> s3Response(503, s3ErrorXml("SlowDown", "Please reduce your request rate."))
                }
            }
            val client = testClient(options = noRetries, engine = engine)

            // When
            val result = client.removeMany(paths(keys)).shouldBeSuccess().data

            // Then: success, as earlier batches' outcomes are known: the first two batches' other keys removed; the
            // first batch's per-key failure, then each key of the third, in order, with its S3 code and no message;
            // nothing unsent, as no batch follows the last; three requests
            result shouldBe S3RemoveManyResult(
                removedItems = keys.subList(1, 2_000).map { S3Item(it) },
                failures = listOf(S3RemoveManyResult.Failure(keys[0], "AccessDenied", "Access Denied", null)) +
                    keys.drop(2_000).map { S3RemoveManyResult.Failure(it, "SlowDown", null, null) },
                unsentPaths = emptyList()
            )
            engine.requests.size shouldBe 3
        }

    @Test
    fun `an invalid bucket, path or key sends nothing and resolves no credentials, each path before the next`() =
        runTest(timeout = 10.seconds) {
            // Given: identity ID providers that count their calls, are missing, or throw; 1,500 valid paths; and an
            // identity path
            val identityCalls = AtomicInteger()
            val counting = IdentityIdProvider {
                identityCalls.incrementAndGet()
                "us-east-1:identity-1"
            }
            val thrown = IllegalStateException("The session expired.")
            val throwing = IdentityIdProvider { throw thrown }
            val valid = List(1_500) { S3Path.fromString("photos/$it.jpg") }
            val photo = S3Path.fromString("photos/a.jpg")
            val identityPath = S3Path.fromIdentityId { "private/$it/a.jpg" }
            val videos = S3Bucket.fromOutputs("videos")
            val unknownName = Expected(
                AmplifyS3ValidationException::class,
                "No bucket named \"videos\" is in AmplifyS3ClientConfiguration.buckets.",
                "Pass a name from buckets, or S3Bucket.fromBucketInfo with the bucket's name and region."
            )
            data class Case(
                val name: String,
                val paths: List<S3Path>,
                val expected: Expected,
                val bucket: S3Bucket? = null,
                val provider: IdentityIdProvider? = counting
            )
            val xmlCases = listOf(
                0x0 to "U+0000",
                0x1 to "U+0001",
                0x8 to "U+0008",
                0xB to "U+000B",
                0xC to "U+000C",
                0xE to "U+000E",
                0x1F to "U+001F",
                0xFFFE to "U+FFFE",
                0xFFFF to "U+FFFF"
            ).map { (codePoint, name) ->
                Case(
                    "a path with $name after a valid one",
                    listOf(photo, S3Path.fromString("photos/a${Char(codePoint)}b.jpg")),
                    notXml(name)
                )
            }
            val cases = listOf(
                Case(
                    "an empty path after 1,500 valid ones",
                    valid + S3Path.fromString("") + valid.take(3),
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path is empty.",
                        "Pass the object's key, such as \"public/photo.jpg\"."
                    )
                ),
                Case(
                    "a path that starts with \"/\" after three valid ones",
                    valid.take(3) + S3Path.fromString("/a.txt"),
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path starts with \"/\".",
                        "Remove the leading \"/\": paths are used as given, so \"/photo.jpg\" and \"photo.jpg\" are " +
                            "different keys."
                    )
                ),
                // Refused as in every key, though DeleteObjects carries its keys in the body, not the URL's path.
                Case(
                    "a path with a \"..\" segment",
                    listOf(photo, S3Path.fromString("photos/../a.txt")),
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path has a \"..\" segment.",
                        "Remove the \".\" and \"..\" segments from the path: this client refuses them in every key, " +
                            "since the HTTP client would resolve them in a URL's path."
                    )
                ),
                Case(
                    "a path with an unpaired surrogate, which the path rules refuse before the XML check",
                    listOf(photo, S3Path.fromString("photo\uD800.jpg")),
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path has an unpaired UTF-16 surrogate, which UTF-8 can't encode.",
                        "Remove the unpaired surrogate, which cutting a string inside an emoji can leave: the SDK " +
                            "would send it as \"?\", so the request would name another key."
                    )
                ),
                Case(
                    "a path with U+0001 after 1,500 valid ones, in what would be the second batch",
                    valid + S3Path.fromString("photos/a\u0001b.jpg"),
                    notXml("U+0001")
                ),
                Case(
                    "a path with U+0001 before an identity path, which is then never resolved",
                    listOf(S3Path.fromString("photos/a\u0001b.jpg"), identityPath),
                    notXml("U+0001")
                ),
                Case(
                    "identity paths with an unknown fromOutputs name",
                    listOf(identityPath, photo),
                    unknownName,
                    videos
                ),
                Case("no paths with an unknown fromOutputs name", emptyList(), unknownName, videos),
                Case(
                    "no paths with a fromBucketInfo bucket whose name is empty",
                    emptyList(),
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The bucket in S3Bucket.fromBucketInfo has an empty or blank bucket name.",
                        "Set its S3BucketInfo.bucketName to the bucket's name."
                    ),
                    S3Bucket.fromBucketInfo(S3BucketInfo("", "eu-west-1"))
                ),
                Case(
                    "an identity path on a client without an identity ID provider",
                    listOf(photo, identityPath),
                    Expected(
                        AmplifyS3ConfigurationException::class,
                        "S3Path.fromIdentityId needs an identity ID provider, and this client has none.",
                        "Pass identityIdProvider in AmplifyS3ClientOptions when you create the AmplifyS3Client."
                    ),
                    provider = null
                ),
                Case(
                    "an identity path whose provider throws",
                    listOf(photo, identityPath),
                    Expected(
                        AmplifyS3CredentialsException::class,
                        "The identity ID provider could not provide an identity ID.",
                        "Check the identityIdProvider passed to AmplifyS3Client; the cause is the error it threw."
                    ),
                    provider = throwing
                ),
                // It passes the client's region charset, but no DNS label starts with a hyphen.
                Case(
                    "a fromBucketInfo region the SDK's endpoint rules refuse",
                    listOf(photo),
                    Expected(
                        AmplifyS3ConfigurationException::class,
                        "No S3 endpoint fits this request: Invalid region: region was not a valid DNS name.",
                        "Check the region, the bucket name and useAccelerateEndpoint, and any endpoint setting made " +
                            "in configureClient."
                    ),
                    S3Bucket.fromBucketInfo(S3BucketInfo("my-photos", "-eu-west-1"))
                )
            ) + xmlCases

            cases.forEach { case ->
                val engine = removingEngine()
                val credentials = CountingCredentials()
                val client = testClient(
                    configuration,
                    options = AmplifyS3ClientOptions { identityIdProvider = case.provider },
                    engine = engine,
                    credentials = credentials
                )

                // When
                val error = client.removeMany(case.paths, S3RemoveManyOptions { bucket = case.bucket })
                    .shouldBeFailure().error

                // Then: the first failing check's error, or for the region the endpoint rules', which S3's auth scheme
                // provider resolves before the SDK asks for credentials; nothing sent and no credentials asked for
                withClue(case.name) {
                    error shouldMatch case.expected
                    engine.requests.shouldBeEmpty()
                    credentials.calls shouldBe 0
                }
            }

            // and the counting provider was never asked: the bucket fails before any path is resolved, a string path
            // never asks, and a key is checked before the next path resolves; what the throwing provider threw is the
            // credentials error's cause, as it is
            identityCalls.get() shouldBe 0
            val providerFailure = testClient(options = AmplifyS3ClientOptions { identityIdProvider = throwing })
                .removeMany(listOf(identityPath)).shouldBeFailure().error
            providerFailure.cause shouldBeSameInstanceAs thrown
        }

    @Test
    fun `identity paths share one identity ID, the provider asked once for the whole call and each function once`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, whose engine reports every key as removed, and whose
            // identity ID provider counts its calls; and 2,500 identity paths whose functions count theirs
            val identityCalls = AtomicInteger()
            val functionCalls = AtomicInteger()
            val recorder = OperationRecorder()
            val client = testClient(
                options = AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                    configureClient { interceptors += recorder }
                },
                engine = removingEngine()
            )
            val identityPaths = List(2_500) { index ->
                S3Path.fromIdentityId {
                    functionCalls.incrementAndGet()
                    "private/$it/$index.jpg"
                }
            }

            // When
            val result = client.removeMany(identityPaths).shouldBeSuccess().data

            // Then: three DeleteObjects with the 2,500 keys in order, each with the identity ID; the provider was
            // asked once and each function once; every key comes back removed
            val keys = List(2_500) { "private/us-east-1:identity-1/$it.jpg" }
            recorder.operations.map { it.second } shouldBe keys.chunked(1_000).map { expectedInput(it) }
            identityCalls.get() shouldBe 1
            functionCalls.get() shouldBe 2_500
            result.removedItems.map { it.path } shouldBe keys
        }

    @Test
    fun `a caller cancelled before the call gets its CancellationException, and nothing is sent`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose credentials and identity ID providers count their calls, and whose engine records
            // requests
            val identityCalls = AtomicInteger()
            val credentials = CountingCredentials()
            val engine = removingEngine()
            val client = testClient(
                options = AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                },
                engine = engine,
                credentials = credentials
            )
            val pathLists = listOf(
                List(1_001) { S3Path.fromString("photos/$it.jpg") },
                listOf(S3Path.fromIdentityId { "private/$it/a.jpg" }),
                emptyList()
            )

            // When: each list is removed by a caller cancelled before it calls
            val outcomes = pathLists.map { inCancelledCaller { client.removeMany(it) } }

            // Then: each gets a CancellationException rather than a result, the empty list's too, though it would send
            // nothing; nothing is sent and neither provider is asked
            outcomes.forEach { it.shouldBeInstanceOf<CancellationException>() }
            engine.requests.shouldBeEmpty()
            credentials.calls shouldBe 0
            identityCalls.get() shouldBe 0
        }

    @Test
    fun `a caller cancelled while a batch is in flight gets its CancellationException, and no next batch is sent`() =
        runTest(timeout = 10.seconds) {
            // Given: 1,001 keys, two batches; a client whose engine holds its first request until it is cancelled;
            // and one whose engine holds it at a gate that ignores cancellation, then reports its keys removed
            val keys = List(1_001) { "photos/$it.jpg" }
            val reached = CompletableDeferred<Unit>()
            val held = CapturingHttpEngine {
                reached.complete(Unit)
                awaitCancellation()
            }
            val gate = CancellationGate()
            val answered = CapturingHttpEngine { request ->
                gate.pass()
                deleteResult(request.deleteBody().keys)
            }
            val heldClient = testClient(engine = held)
            val answeredClient = testClient(engine = answered)

            // When: the first client's caller is cancelled while S3 holds its batch; the second's while its batch's
            // answer is held, so it arrives after the cancel
            var during: Any? = null
            val caller = launch {
                during = try {
                    heldClient.removeMany(paths(keys))
                } catch (e: CancellationException) {
                    e
                }
            }
            reached.await()
            caller.cancelAndJoin()
            val between = gate.endWhenCancelled(this) { answeredClient.removeMany(paths(keys)) }

            // Then: each caller got a CancellationException rather than a result, after one request: the second batch
            // is never sent, though the first batch's keys may be gone
            during.shouldBeInstanceOf<CancellationException>()
            between.shouldBeInstanceOf<CancellationException>()
            held.requests.size shouldBe 1
            answered.requests.size shouldBe 1
        }

    @Test
    fun `a caller cancelled while the last batch is in flight gets its CancellationException, not the result`() =
        runTest(timeout = 10.seconds) {
            // Given: 1,001 keys, two batches, and a client whose engine reports the first batch's keys removed, then
            // holds the second at a gate that ignores cancellation, and reports its key removed too
            val keys = List(1_001) { "photos/$it.jpg" }
            val gate = CancellationGate()
            val calls = AtomicInteger()
            val engine = CapturingHttpEngine { request ->
                if (calls.incrementAndGet() == 2) gate.pass()
                deleteResult(request.deleteBody().keys)
            }
            val client = testClient(engine = engine)

            // When: the caller is cancelled while the last batch is held, so its answer arrives after the cancel
            val thrown = gate.endWhenCancelled(this) { client.removeMany(paths(keys)) }

            // Then: a CancellationException, as for any other request API S3 answers after a cancel, rather than the
            // result Swift returns, though S3 applied both batches, which were both sent
            thrown.shouldBeInstanceOf<CancellationException>()
            engine.requests.map { it.deleteBody().keys.size } shouldBe listOf(1_000, 1)
        }

    @Test
    fun `in withContext(NonCancellable) a cancelled caller still gets every batch's outcome, as the KDoc advises`() =
        runTest(timeout = 10.seconds) {
            // Given: 1,001 keys, two batches, and a client whose engine reports every key removed, holding the second
            // batch at a gate that ignores cancellation
            val keys = List(1_001) { "photos/$it.jpg" }
            val gate = CancellationGate()
            val calls = AtomicInteger()
            val engine = CapturingHttpEngine { request ->
                if (calls.incrementAndGet() == 2) gate.pass()
                deleteResult(request.deleteBody().keys)
            }
            val client = testClient(engine = engine)
            var outcome: Result<S3RemoveManyResult, AmplifyS3Exception>? = null

            // When: a caller removes the keys inside withContext(NonCancellable) and is cancelled while the second
            // batch is held
            val thrown = gate.endWhenCancelled(this) {
                outcome = withContext(NonCancellable) { client.removeMany(paths(keys)) }
            }

            // Then: the call wasn't cancelled with its caller, so it returned every key as removed and threw nothing,
            // after both batches
            thrown.shouldBeNull()
            outcome.shouldBeInstanceOf<Result.Success<S3RemoveManyResult>>().data shouldBe
                S3RemoveManyResult(keys.map { S3Item(it) }, emptyList())
            engine.requests.size shouldBe 2
        }
}
