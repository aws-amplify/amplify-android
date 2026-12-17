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

import aws.sdk.kotlin.services.s3.model.CopyObjectRequest
import aws.sdk.kotlin.services.s3.model.MetadataDirective
import aws.sdk.kotlin.services.s3.model.ObjectNotInActiveTierError
import aws.sdk.kotlin.services.s3.model.S3Exception
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.errors.S3ErrorMapper
import com.amplifyframework.storage.s3.client.support.CancellationGate
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.CountingCredentials
import com.amplifyframework.storage.s3.client.support.OperationRecorder
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.authorization
import com.amplifyframework.storage.s3.client.support.inCancelledCaller
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.testClient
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
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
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

/** copy through a real SDK client whose HTTP engine records each request and answers it; needs Robolectric. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class CopyTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    // The default bucket in us-east-1, with a buckets entry in eu-west-1.
    private val configuration = AmplifyS3ClientConfiguration(
        region = "us-east-1",
        bucket = "my-app-bucket",
        buckets = mapOf("archive" to S3BucketInfo("my-archive", "eu-west-1"))
    )

    // The LastModified and quoted ETag of S3's documented CopyObject response, which copyResult() answers with.
    private val lastModified = Instant.fromEpochSeconds(1_255_369_830)
    private val eTag = "\"9b2cf535f27731c974343645a3985328\""

    private val accessPoint = "arn:aws:s3:us-east-1:123456789012:accesspoint/my-ap"
    private val retryLater = "This is usually temporary. Retry the operation later."
    private val checkWithCode =
        "The message has S3's status and error code: check the request against them before retrying."

    // A client whose SDK calls never retry, so each failure costs one request.
    private val noRetries = AmplifyS3ClientOptions { configureClient { retryStrategy { maxAttempts = 1 } } }

    private val sameObject = Expected(
        AmplifyS3ValidationException::class,
        "The source and the destination are the same object.",
        "Pass another destination key or bucket: copy changes none of the object's metadata, so S3 refuses to copy " +
            "an object onto itself."
    )
    private val arnSource = Expected(
        AmplifyS3ValidationException::class,
        "The source bucket is an ARN, which copy can't name as its source.",
        "Pass the source bucket's name, or its access point's alias, in S3CopyOptions.sourceBucket."
    )
    private val emptyPath = Expected(
        AmplifyS3ValidationException::class,
        "The path is empty.",
        "Pass the object's key, such as \"public/photo.jpg\"."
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

    // S3's 200 answer to a CopyObject, with [headers], whose CopyObjectResult holds [elements]: by default the
    // LastModified and ETag of S3's docs.
    private fun copyResult(
        elements: String = "<LastModified>2009-10-12T17:50:30.000Z</LastModified>" +
            "<ETag>&quot;9b2cf535f27731c974343645a3985328&quot;</ETag>",
        headers: Map<String, String> = emptyMap()
    ): HttpResponse = s3Response(
        200,
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<CopyObjectResult " +
            "xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">$elements</CopyObjectResult>",
        headers
    )

    // The header names a SigV4 Authorization header signs.
    private val HttpRequest.signedHeaders: List<String>
        get() = authorization.substringAfter("SignedHeaders=", "").substringBefore(",").split(';')

    // The JDK's form encoding turned into RFC 3986's, as AWS's signers do: an encoder of the same rule, written apart.
    private fun independentlyEncoded(key: String) = URLEncoder.encode(key, "UTF-8")
        .replace("+", "%20").replace("*", "%2A").replace("%7E", "~").replace("%2F", "/")

    private fun path(key: String) = S3Path.fromString(key)

    @Test
    fun `copy sends one CopyObject with the destination's bucket and key, the encoded source and COPY, nothing else`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, and whose engine answers with an empty 200
            val recorder = OperationRecorder()
            val client = testClient(
                options = AmplifyS3ClientOptions { configureClient { interceptors += recorder } },
                engine = CapturingHttpEngine()
            )

            // When
            val item = client.copy(path("photos/a b.jpg"), path("photos/b c.jpg")).shouldBeSuccess().data

            // Then: one CopyObject whose input is the default bucket, the destination key as given, the source as the
            // bucket and the encoded key, and the COPY directive, every other field unset, so no tagging directive,
            // ACL, storage class or encryption; the item has the destination key and, from a bodiless 200, nothing else
            recorder.operations shouldBe listOf(
                "CopyObject" to CopyObjectRequest {
                    bucket = "my-app-bucket"
                    key = "photos/b c.jpg"
                    copySource = "my-app-bucket/photos/a%20b.jpg"
                    metadataDirective = MetadataDirective.Copy
                }
            )
            item shouldBe S3Item("photos/b c.jpg")
        }

    @Test
    fun `the request is a signed PUT of the destination key with no body, the source and COPY in signed headers`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose engine records requests and answers with S3's CopyObjectResult
            val engine = CapturingHttpEngine { copyResult() }
            val client = testClient(engine = engine)

            // When
            client.copy(path("photos/a b.jpg"), path("photos/b c.jpg")).shouldBeSuccess()

            // Then: one PUT to the default bucket's regional host, of the destination key with its "/" kept and its
            // space percent-encoded, with the SDK's x-id query and no other, and no body; x-amz-copy-source is the
            // header as built and x-amz-metadata-directive "COPY", both signed, for us-east-1
            val request = engine.requests.single()
            request.method shouldBe HttpMethod.PUT
            request.url.toString() shouldBe
                "https://my-app-bucket.s3.us-east-1.amazonaws.com/photos/b%20c.jpg?x-id=CopyObject"
            request.body.contentLength shouldBe 0L
            request.headers["x-amz-copy-source"] shouldBe "my-app-bucket/photos/a%20b.jpg"
            request.headers["x-amz-metadata-directive"] shouldBe "COPY"
            request.authorization shouldContain "/us-east-1/s3/aws4_request"
            request.signedHeaders shouldContain "x-amz-copy-source"
            request.signedHeaders shouldContain "x-amz-metadata-directive"
        }

    @Test
    fun `the source key is percent-encoded once, byte by byte, keeping only unreserved characters and the slash`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose engine records requests, and source keys with a space, "+", a "?" before what reads
            // as a version ID, "#", a "%" alone and before "20", every printable ASCII character, control characters,
            // an é precomposed (NFC) and decomposed (NFD), non-Latin letters and an emoji, repeated and trailing "/",
            // and the unreserved characters alone
            val printableAscii = (0x20..0x7E).map { Char(it) }.joinToString("")
            val cases = listOf(
                "photos/a b.jpg" to "photos/a%20b.jpg",
                "a+b.txt" to "a%2Bb.txt",
                "a?versionId=1" to "a%3FversionId%3D1",
                "a#b.txt" to "a%23b.txt",
                "100%.txt" to "100%25.txt",
                "a%20b.txt" to "a%2520b.txt",
                printableAscii to "%20%21%22%23%24%25%26%27%28%29%2A%2B%2C-./0123456789%3A%3B%3C%3D%3E%3F%40" +
                    "ABCDEFGHIJKLMNOPQRSTUVWXYZ%5B%5C%5D%5E_%60abcdefghijklmnopqrstuvwxyz%7B%7C%7D~",
                "a${Char(0)}b\t\n\r${Char(0x1F)}${Char(0x7F)}.txt" to "a%00b%09%0A%0D%1F%7F.txt",
                "caf${Char(0xE9)}.txt" to "caf%C3%A9.txt",
                "cafe${Char(0x301)}.txt" to "cafe%CC%81.txt",
                "\u65E5\u672C/\uD83D\uDE00.txt" to "%E6%97%A5%E6%9C%AC/%F0%9F%98%80.txt",
                "a/b//c/" to "a/b//c/",
                "AZaz09-._~" to "AZaz09-._~"
            )
            val engine = CapturingHttpEngine { copyResult() }
            val client = testClient(engine = engine)

            // When: each key is copied to "copy.txt"
            cases.forEach { (key, _) -> client.copy(path(key), path("copy.txt")).shouldBeSuccess() }

            // Then: each header is the bucket, "/", and the key with every other byte of its UTF-8 as an upper-case
            // escape, each byte of a non-ASCII character on its own and the two spellings of é apart, exactly as the
            // engine received it; the JDK's encoder, turned into RFC 3986's, gives the same table
            engine.requests.map { it.headers["x-amz-copy-source"] } shouldBe
                cases.map { "my-app-bucket/${it.second}" }
            cases.forEach { (key, encoded) -> withClue(key) { independentlyEncoded(key) shouldBe encoded } }
        }

    @Test
    fun `the request goes to the destination bucket's region, never accelerated, and the header names the source's`() =
        runTest(timeout = 10.seconds) {
            // Given: a client with useAccelerateEndpoint on, whose default bucket is in us-east-1, with "archive" in
            // eu-west-1; a fromBucketInfo bucket in ap-south-1, a dotted one and a legacy upper-case one, which
            // acceleration refuses, and one in "-eu-west-1", which S3's endpoint rules refuse
            val engine = CapturingHttpEngine { copyResult() }
            val client = testClient(
                configuration,
                options = AmplifyS3ClientOptions { useAccelerateEndpoint = true },
                engine = engine
            )
            val photos = S3Bucket.fromBucketInfo(S3BucketInfo("my-photos", "ap-south-1"))
            val archive = S3Bucket.fromOutputs("archive")
            val dotted = S3Bucket.fromBucketInfo(S3BucketInfo("my.dotted.bucket", "us-east-1"))
            val legacy = S3Bucket.fromBucketInfo(S3BucketInfo("MyLegacyBucket", "us-east-1"))
            val unroutable = S3Bucket.fromBucketInfo(S3BucketInfo("my-old-photos", "-eu-west-1"))
            data class Case(val options: S3CopyOptions, val url: String, val region: String, val copySource: String)
            val cases = listOf(
                Case(
                    S3CopyOptions.defaults(),
                    "https://my-app-bucket.s3.us-east-1.amazonaws.com/b.txt?x-id=CopyObject",
                    "us-east-1",
                    "my-app-bucket/a.txt"
                ),
                Case(
                    S3CopyOptions { destinationBucket = archive },
                    "https://my-archive.s3.eu-west-1.amazonaws.com/b.txt?x-id=CopyObject",
                    "eu-west-1",
                    "my-app-bucket/a.txt"
                ),
                Case(
                    S3CopyOptions { sourceBucket = photos },
                    "https://my-app-bucket.s3.us-east-1.amazonaws.com/b.txt?x-id=CopyObject",
                    "us-east-1",
                    "my-photos/a.txt"
                ),
                Case(
                    S3CopyOptions {
                        sourceBucket = archive
                        destinationBucket = photos
                    },
                    "https://my-photos.s3.ap-south-1.amazonaws.com/b.txt?x-id=CopyObject",
                    "ap-south-1",
                    "my-archive/a.txt"
                ),
                Case(
                    S3CopyOptions {
                        sourceBucket = archive
                        destinationBucket = archive
                    },
                    "https://my-archive.s3.eu-west-1.amazonaws.com/b.txt?x-id=CopyObject",
                    "eu-west-1",
                    "my-archive/a.txt"
                ),
                Case(
                    S3CopyOptions { destinationBucket = dotted },
                    "https://s3.us-east-1.amazonaws.com/my.dotted.bucket/b.txt?x-id=CopyObject",
                    "us-east-1",
                    "my-app-bucket/a.txt"
                ),
                Case(
                    S3CopyOptions { sourceBucket = dotted },
                    "https://my-app-bucket.s3.us-east-1.amazonaws.com/b.txt?x-id=CopyObject",
                    "us-east-1",
                    "my.dotted.bucket/a.txt"
                ),
                Case(
                    S3CopyOptions { sourceBucket = legacy },
                    "https://my-app-bucket.s3.us-east-1.amazonaws.com/b.txt?x-id=CopyObject",
                    "us-east-1",
                    "MyLegacyBucket/a.txt"
                ),
                Case(
                    S3CopyOptions { sourceBucket = unroutable },
                    "https://my-app-bucket.s3.us-east-1.amazonaws.com/b.txt?x-id=CopyObject",
                    "us-east-1",
                    "my-old-photos/a.txt"
                )
            )

            // When: "a.txt" is copied to "b.txt" with each case's buckets
            cases.forEach { copyCase ->
                client.copy(path("a.txt"), path("b.txt"), copyCase.options).shouldBeSuccess()
            }

            // Then: each PUT goes to its destination's regional host, the dotted bucket path-style as an unaccelerated
            // request goes, signed for that region, with the source's bucket name before the key in the header; the
            // source is never accelerated, so a name acceleration refuses doesn't fail the copy, and its region is
            // never used, so even one the endpoint rules refuse doesn't either
            engine.requests.map { it.url.toString() } shouldBe cases.map { it.url }
            engine.requests.map { it.headers["x-amz-copy-source"] } shouldBe cases.map { it.copySource }
            engine.requests.zip(cases).forEach { (request, copyCase) ->
                withClue(copyCase) { request.authorization shouldContain "/${copyCase.region}/s3/aws4_request" }
            }
        }

    @Test
    fun `the item has the copy's date, ETag and version ID from S3's response, and nothing else`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering the PUT with 200: as its docs show a copy into a versioned bucket, with the copy's
            // x-amz-version-id, the source's x-amz-copy-source-version-id and headers the item has no field for,
            // and a CopyObjectResult with checksums too; with an empty CopyObjectResult; as for a copy from a
            // versioned bucket into an unversioned one, with only the source's version ID; with the version ID
            // "null", as a bucket whose versioning is suspended sends; and with no body at all
            val versionId = "QUpfdndhfd8438MNFDN93jdnJFkdmqnh893"
            val sourceVersionId = "3/L4kqtJlcpXroDTDmJ+rmSpXd3dIbrHY+MTRCxf3vjVBH40Nr8X8gdRQBpUMLUo"
            val cases = listOf(
                copyResult(
                    "<LastModified>2009-10-12T17:50:30.000Z</LastModified>" +
                        "<ETag>&quot;9b2cf535f27731c974343645a3985328&quot;</ETag>" +
                        "<ChecksumCRC64NVME>3SdV1y6O2ys=</ChecksumCRC64NVME><ChecksumType>FULL_OBJECT</ChecksumType>",
                    mapOf(
                        "x-amz-version-id" to versionId,
                        "x-amz-copy-source-version-id" to sourceVersionId,
                        "x-amz-server-side-encryption" to "AES256",
                        "x-amz-request-charged" to "requester"
                    )
                ) to S3Item("photos/b.jpg", lastModified = lastModified, eTag = eTag, versionId = versionId),
                copyResult("") to S3Item("photos/b.jpg"),
                copyResult(headers = mapOf("x-amz-copy-source-version-id" to sourceVersionId)) to
                    S3Item("photos/b.jpg", lastModified = lastModified, eTag = eTag),
                copyResult(headers = mapOf("x-amz-version-id" to "null")) to
                    S3Item("photos/b.jpg", lastModified = lastModified, eTag = eTag, versionId = "null"),
                s3Response(200) to S3Item("photos/b.jpg")
            )

            cases.forEach { (answer, expected) ->
                val logger = RecordingLogger()
                val client = testClient(engine = CapturingHttpEngine { answer }, logger = logger)

                // When
                val item = client.copy(path("photos/a.jpg"), path("photos/b.jpg")).shouldBeSuccess().data

                // Then: the destination key, the date, the ETag with its quotes, and the copy's version ID, verbatim
                // and never the source's; S3 says nothing else about the copy, so no size, content type or metadata,
                // and a success logs nothing
                withClue(expected) {
                    item shouldBe expected
                    logger.messages.shouldBeEmpty()
                }
            }
        }

    @Test
    fun `a response the SDK can't read fails the call as an unknown error after one request, though S3 copied`() =
        runTest(timeout = 10.seconds) {
            // Given: a server other than S3 answering the PUT with 200 and a CopyObjectResult whose LastModified isn't
            // a date, then with a body that isn't XML
            val answers = listOf(
                copyResult("<LastModified>yesterday</LastModified><ETag>&quot;9b2c&quot;</ETag>"),
                s3Response(200, "<<not xml")
            )

            answers.forEach { answer ->
                val engine = CapturingHttpEngine { answer }

                // When
                val error = testClient(engine = engine).copy(path("a.txt"), path("b.txt")).shouldBeFailure().error

                // Then: the SDK's deserializer fails the whole call, so unlike Swift, which reports a copy S3 made
                // with no date, this is the unreadable-response error, the SDK's DeserializationException redacted
                // underneath, after one request, which the SDK doesn't retry
                error shouldMatch Expected(
                    AmplifyS3UnknownException::class,
                    "S3's response could not be read.",
                    retryLater
                )
                val thrown = Class.forName(error.cause.shouldBeInstanceOf<RedactedCause>().className)
                generateSequence<Class<*>>(thrown) { it.superclass }.map { it.name }.toList() shouldContain
                    S3ErrorMapper.DESERIALIZATION_EXCEPTION
                engine.requests.size shouldBe 1
            }
        }

    @Test
    fun `a missing source is a not-found error after one request, and neither key shows in the error or the log`() =
        runTest(timeout = 10.seconds) {
            // Given: keys that hold an identity ID, and S3 answering the PUT with 404 NoSuchKey, whose message and Key
            // element hold the source key, on a client whose SDK calls never retry
            val source = "private/us-east-1:abcd/secret.txt"
            val destination = "private/us-east-1:abcd/copy.txt"
            val engine = CapturingHttpEngine {
                s3Response(
                    404,
                    s3ErrorXml("NoSuchKey", "The specified key does not exist: $source", extra = "<Key>$source</Key>")
                )
            }
            val logger = RecordingLogger()
            val client = testClient(options = noRetries, engine = engine, logger = logger)

            // When
            val error = client.copy(path(source), path(destination)).shouldBeFailure().error

            // Then: not found, saying the object doesn't exist, with status and code, after one request; CopyObject
            // models no NoSuchKey, so the SDK's S3Exception is underneath; one debug line, exactly, and no text or log
            // line holds either key
            error shouldMatch Expected(
                AmplifyS3NotFoundException::class,
                "The object does not exist. S3 returned HTTP 404 NoSuchKey.",
                "Check the path, and that the object was uploaded to this bucket.",
                statusCode = 404,
                s3ErrorCode = "NoSuchKey"
            )
            engine.requests.size shouldBe 1
            logger.messages shouldBe listOf(
                LogLevel.Debug to "Could not copy the object: AmplifyS3NotFoundException, HTTP 404 NoSuchKey, " +
                    "request REQXML, cause aws.sdk.kotlin.services.s3.model.S3Exception."
            )
            listOf(source, destination).forEach { key ->
                error.shouldNotShow(key)
                logger.messages.forEach { (_, message) -> message shouldNotContain key }
            }
        }

    @Test
    fun `S3's other refusals map as for every API, and a source over 5 GiB gets its own text`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering the PUT, on a client whose SDK calls never retry, with 404 NoSuchBucket, 403
            // AccessDenied, 403 ObjectNotInActiveTierError, which the SDK reads into an error type of its own for
            // CopyObject, 400 InvalidRequest for a source over 5 GiB, 400 InvalidRequest for another reason, and 501
            // NotImplemented, as S3 answers a tagged source copied into a directory bucket
            data class Case(val answer: HttpResponse, val expected: Expected, val causeClass: KClass<*>)
            val cases = listOf(
                Case(
                    s3Response(404, s3ErrorXml("NoSuchBucket", "The specified bucket does not exist")),
                    Expected(
                        AmplifyS3NotFoundException::class,
                        "The bucket does not exist. S3 returned HTTP 404 NoSuchBucket.",
                        "Check the bucket's name and region in AmplifyS3ClientConfiguration, or in the S3Bucket " +
                            "passed in the options.",
                        404,
                        "NoSuchBucket"
                    ),
                    S3Exception::class
                ),
                Case(
                    s3Response(403, s3ErrorXml("AccessDenied", "Access Denied")),
                    Expected(
                        AmplifyS3AccessDeniedException::class,
                        "S3 denied access. S3 returned HTTP 403 AccessDenied.",
                        "Check that the IAM policy of the credentials, and the bucket policy, allow this action on " +
                            "this path. S3 also answers 403 to a read of an object that does not exist when the " +
                            "credentials cannot list the bucket.",
                        403,
                        "AccessDenied"
                    ),
                    S3Exception::class
                ),
                Case(
                    s3Response(
                        403,
                        s3ErrorXml(
                            "ObjectNotInActiveTierError",
                            "The source object of the COPY operation is not in the active tier."
                        )
                    ),
                    Expected(
                        AmplifyS3ServiceException::class,
                        "The object is archived. S3 returned HTTP 403 ObjectNotInActiveTierError.",
                        "Restore the archived object, then try again.",
                        403,
                        "ObjectNotInActiveTierError"
                    ),
                    ObjectNotInActiveTierError::class
                ),
                Case(
                    s3Response(
                        400,
                        s3ErrorXml(
                            "InvalidRequest",
                            "The specified copy source is larger than the maximum allowable size for a copy source: " +
                                "5368709120"
                        )
                    ),
                    Expected(
                        AmplifyS3ServiceException::class,
                        "The source object is larger than 5 GiB, the most one CopyObject copies. S3 returned HTTP " +
                            "400 InvalidRequest.",
                        "Copy an object over 5 GiB in parts, with UploadPartCopy through s3Client: copy sends one " +
                            "CopyObject and doesn't copy in parts.",
                        400,
                        "InvalidRequest"
                    ),
                    S3Exception::class
                ),
                Case(
                    s3Response(400, s3ErrorXml("InvalidRequest", "The x-amz-copy-source header is malformed.")),
                    Expected(
                        AmplifyS3ServiceException::class,
                        "S3 refused the request. S3 returned HTTP 400 InvalidRequest.",
                        checkWithCode,
                        400,
                        "InvalidRequest"
                    ),
                    S3Exception::class
                ),
                Case(
                    s3Response(501, s3ErrorXml("NotImplemented", "A header you provided implies functionality.")),
                    Expected(
                        AmplifyS3ServiceException::class,
                        "S3 refused the request. S3 returned HTTP 501 NotImplemented.",
                        checkWithCode,
                        501,
                        "NotImplemented"
                    ),
                    S3Exception::class
                )
            )

            cases.forEach { copyCase ->
                val engine = CapturingHttpEngine { copyCase.answer }
                val client = testClient(options = noRetries, engine = engine)

                // When
                val error = client.copy(path("a.txt"), path("b.txt")).shouldBeFailure().error

                // Then: each its subtype, with the mapper's texts, status and code, and the SDK's own error type
                // redacted underneath, after one request; only S3's text for the size limit gets the 5 GiB text
                withClue(copyCase.expected.message) {
                    error shouldMatch copyCase.expected
                    error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe copyCase.causeClass.java.name
                    engine.requests.size shouldBe 1
                }
            }
        }

    @Test
    fun `a 200 whose body is S3's error is the 500 the SDK makes of it, which it retries until a copy succeeds`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering every PUT with 200 and an InternalError body, as it answers a copy that fails after
            // it started, on a client with the SDK's default retries and on one whose SDK calls never retry; and S3
            // answering a third client's first PUT that way and its second with the CopyObjectResult
            val failed = { s3Response(200, s3ErrorXml("InternalError", "We encountered an internal error.")) }
            val retrying = CapturingHttpEngine { failed() }
            val once = CapturingHttpEngine { failed() }
            val calls = AtomicInteger()
            val recovering = CapturingHttpEngine { if (calls.incrementAndGet() == 1) failed() else copyResult() }
            val internalError = Expected(
                AmplifyS3ServiceException::class,
                "S3 could not complete the request. S3 returned HTTP 500 InternalError.",
                retryLater,
                500,
                "InternalError"
            )

            // When
            val retried = testClient(engine = retrying).copy(path("a.txt"), path("b.txt")).shouldBeFailure().error
            val unretried = testClient(options = noRetries, engine = once).copy(path("a.txt"), path("b.txt"))
                .shouldBeFailure().error
            val recovered = testClient(engine = recovering).copy(path("a.txt"), path("b.txt")).shouldBeSuccess().data

            // Then: the SDK's interceptor reads the body and makes the 200 a 500, which its retry policy retries, so
            // the default client sends the PUT three times, as three attempts of one call, then fails as for a 500,
            // and the client that never retries once; the third returns the second answer's item
            retried shouldMatch internalError
            unretried shouldMatch internalError
            retrying.requests.map { it.headers["amz-sdk-request"] } shouldBe
                listOf("attempt=1; max=3", "attempt=2; max=3", "attempt=3; max=3")
            once.requests.size shouldBe 1
            recovering.requests.size shouldBe 2
            recovered shouldBe S3Item("b.txt", lastModified = lastModified, eTag = eTag)
        }

    @Test
    fun `an invalid bucket or path sends nothing and resolves no credentials, the buckets first, the source's first`() =
        runTest(timeout = 10.seconds) {
            // Given: identity ID providers that count their calls, are missing, or throw; an identity path; and the
            // texts of the resolvers' refusals, a fromBucketInfo bucket's, and a fromOutputs name's that can't be
            // quoted, naming the option it was passed as
            val identityCalls = AtomicInteger()
            val counting = IdentityIdProvider {
                identityCalls.incrementAndGet()
                "us-east-1:identity-1"
            }
            val throwing = IdentityIdProvider { throw IllegalStateException("The session expired.") }
            val identityPath = S3Path.fromIdentityId { "private/$it/a.txt" }
            val videos = S3Bucket.fromOutputs("videos")
            val archive = S3Bucket.fromOutputs("archive")
            val controlNamed = S3Bucket.fromOutputs("arch${Char(7)}ive")
            val unnamed = S3Bucket.fromBucketInfo(S3BucketInfo("", "eu-west-1"))
            val regionless = S3Bucket.fromBucketInfo(S3BucketInfo("my-photos", ""))
            val leadingSlash = Expected(
                AmplifyS3ValidationException::class,
                "The path starts with \"/\".",
                "Remove the leading \"/\": paths are used as given, so \"/photo.jpg\" and \"photo.jpg\" are " +
                    "different keys."
            )
            val unknownName = Expected(
                AmplifyS3ValidationException::class,
                "No bucket named \"videos\" is in AmplifyS3ClientConfiguration.buckets.",
                "Pass a name from buckets, or S3Bucket.fromBucketInfo with the bucket's name and region."
            )
            fun unnamedAs(option: String) = Expected(
                AmplifyS3ValidationException::class,
                "The bucket in S3Bucket.fromBucketInfo, passed as S3CopyOptions.$option, has an empty or blank " +
                    "bucket name.",
                "Set its S3BucketInfo.bucketName to the bucket's name."
            )
            fun controlCharacterAs(option: String) = Expected(
                AmplifyS3ValidationException::class,
                "No bucket in AmplifyS3ClientConfiguration.buckets has the name passed to S3Bucket.fromOutputs in " +
                    "S3CopyOptions.$option, which contains a control character.",
                "Pass a name from buckets, or S3Bucket.fromBucketInfo with the bucket's name and region."
            )
            data class Case(
                val name: String,
                val source: S3Path,
                val destination: S3Path,
                val buckets: Pair<S3Bucket?, S3Bucket?>,
                val expected: Expected,
                val provider: IdentityIdProvider? = counting
            )
            val none = null to null
            val cases = listOf(
                Case("an empty source", path(""), path("b.txt"), none, emptyPath),
                Case("a destination that starts with \"/\"", path("a.txt"), path("/b.txt"), none, leadingSlash),
                Case("both paths invalid, the source empty", path(""), path("/b.txt"), none, emptyPath),
                Case("both paths invalid, the source with a \"/\"", path("/a.txt"), path(""), none, leadingSlash),
                Case("an unknown source name", path("a.txt"), path("b.txt"), videos to null, unknownName),
                Case("an unknown destination name", path("a.txt"), path("b.txt"), null to videos, unknownName),
                Case("an unnamed source", path("a.txt"), path("b.txt"), unnamed to null, unnamedAs("sourceBucket")),
                Case(
                    "an unnamed destination",
                    path("a.txt"),
                    path("b.txt"),
                    null to unnamed,
                    unnamedAs("destinationBucket")
                ),
                Case(
                    "a source name with a control character, to a configured bucket",
                    path("a.txt"),
                    path("b.txt"),
                    controlNamed to archive,
                    controlCharacterAs("sourceBucket")
                ),
                Case(
                    "a configured source, to a name with a control character",
                    path("a.txt"),
                    path("b.txt"),
                    archive to controlNamed,
                    controlCharacterAs("destinationBucket")
                ),
                Case(
                    "a regionless source and an unknown destination",
                    path("a.txt"),
                    path("b.txt"),
                    regionless to videos,
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The bucket \"my-photos\" in S3Bucket.fromBucketInfo, passed as S3CopyOptions.sourceBucket, " +
                            "has an empty or blank region.",
                        "Set its S3BucketInfo.region to the bucket's region, such as \"us-east-1\"."
                    )
                ),
                Case(
                    "an unknown source and a regionless destination",
                    path("a.txt"),
                    path("b.txt"),
                    videos to regionless,
                    unknownName
                ),
                Case("an empty source, an unknown destination", path(""), path("b.txt"), null to videos, unknownName),
                Case("identity paths, an unknown destination", identityPath, identityPath, null to videos, unknownName),
                Case(
                    "an identity source on a client without an identity ID provider",
                    identityPath,
                    path("b.txt"),
                    none,
                    Expected(
                        AmplifyS3ConfigurationException::class,
                        "S3Path.fromIdentityId needs an identity ID provider, and this client has none.",
                        "Pass identityIdProvider in AmplifyS3ClientOptions when you create the AmplifyS3Client."
                    ),
                    provider = null
                ),
                Case(
                    "an identity destination whose provider throws",
                    path("a.txt"),
                    identityPath,
                    none,
                    Expected(
                        AmplifyS3CredentialsException::class,
                        "The identity ID provider could not provide an identity ID.",
                        "Check the identityIdProvider passed to AmplifyS3Client; the cause is the error it threw."
                    ),
                    provider = throwing
                ),
                // It passes the client's region charset, but no DNS label starts with a hyphen.
                Case(
                    "a destination region the SDK's endpoint rules refuse",
                    path("a.txt"),
                    path("b.txt"),
                    null to S3Bucket.fromBucketInfo(S3BucketInfo("my-photos", "-eu-west-1")),
                    Expected(
                        AmplifyS3ConfigurationException::class,
                        "No S3 endpoint fits this request: Invalid region: region was not a valid DNS name.",
                        "Check the region, the bucket name and useAccelerateEndpoint, and any endpoint setting made " +
                            "in configureClient."
                    )
                )
            )

            cases.forEach { copyCase ->
                val engine = CapturingHttpEngine { copyResult() }
                val credentials = CountingCredentials()
                val client = testClient(
                    configuration,
                    options = AmplifyS3ClientOptions { identityIdProvider = copyCase.provider },
                    engine = engine,
                    credentials = credentials
                )
                val options = S3CopyOptions {
                    sourceBucket = copyCase.buckets.first
                    destinationBucket = copyCase.buckets.second
                }

                // When
                val error = client.copy(copyCase.source, copyCase.destination, options).shouldBeFailure().error

                // Then: the first failing check's error, in the order source bucket, destination bucket, source path,
                // destination path; the region passes the resolver, and the endpoint rules, which S3's auth scheme
                // provider runs before the SDK asks for credentials, refuse it; nothing is sent, no credentials asked
                withClue(copyCase.name) {
                    error shouldMatch copyCase.expected
                    engine.requests.shouldBeEmpty()
                    credentials.calls shouldBe 0
                }
            }

            // and the counting provider was never asked: a bucket fails before any path resolves, and a string path
            // never asks
            identityCalls.get() shouldBe 0
        }

    @Test
    fun `a copy onto itself and an ARN source are validation errors before any request, and NFC and NFD keys differ`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose credentials and identity ID providers count their calls, and buckets that name the
            // default bucket again, in its region and in another; an access point ARN, and a bucket whose name starts
            // with "arn" but isn't one; and an identity path
            val identityCalls = AtomicInteger()
            val credentials = CountingCredentials()
            val engine = CapturingHttpEngine { copyResult() }
            val client = testClient(
                configuration,
                options = AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                },
                engine = engine,
                credentials = credentials
            )
            val sameBucket = S3Bucket.fromBucketInfo(S3BucketInfo("my-app-bucket", "us-east-1"))
            val sameBucketElsewhere = S3Bucket.fromBucketInfo(S3BucketInfo("my-app-bucket", "eu-west-1"))
            val arn = S3Bucket.fromBucketInfo(S3BucketInfo(accessPoint, "us-east-1"))
            val arnold = S3Bucket.fromBucketInfo(S3BucketInfo("arnold-photos", "us-east-1"))
            val identityPath = S3Path.fromIdentityId { "private/$it/a.txt" }
            fun buckets(source: S3Bucket?, destination: S3Bucket?) = S3CopyOptions {
                sourceBucket = source
                destinationBucket = destination
            }
            val refused = listOf(
                Triple("a.txt" to "a.txt", S3CopyOptions.defaults(), sameObject),
                Triple("a.txt" to "a.txt", buckets(null, sameBucket), sameObject),
                Triple("a.txt" to "a.txt", buckets(sameBucketElsewhere, null), sameObject),
                Triple("a.txt" to "b.txt", buckets(arn, null), arnSource),
                Triple("a.txt" to "a.txt", buckets(arn, arn), sameObject),
                Triple("a.txt" to "", buckets(arn, null), emptyPath)
            )

            // When: each pair of keys is copied with its buckets; identity paths that build the same key; and, on a
            // client whose default bucket is the ARN, from the default bucket
            val errors = refused.map { (keys, options) ->
                client.copy(path(keys.first), path(keys.second), options).shouldBeFailure().error
            }
            val identity = client.copy(identityPath, identityPath).shouldBeFailure().error
            val arnDefault = testClient(configuration.copy(bucket = accessPoint), engine = engine)
                .copy(path("a.txt"), path("b.txt"), buckets(null, S3Bucket.fromOutputs("archive")))
                .shouldBeFailure().error

            // Then: the same bucket name and key is the same object, whatever its references or regions, since the
            // source's region is never used, and is checked before the ARN, which is checked after the paths; neither
            // text holds a key or the ARN; nothing is sent, no credentials are resolved, and the identity paths asked
            // for the identity ID once
            errors.zip(refused).forEach { (error, case) ->
                withClue(case) {
                    error shouldMatch case.third
                    error.shouldNotShow(accessPoint)
                    error.shouldNotShow("a.txt")
                }
            }
            identity shouldMatch sameObject
            identity.shouldNotShow("private/us-east-1:identity-1/a.txt")
            arnDefault shouldMatch arnSource
            engine.requests.shouldBeEmpty()
            credentials.calls shouldBe 0
            identityCalls.get() shouldBe 1

            // When: an é key is copied to its other spelling in the same bucket, and a key to its upper-case one; a
            // key to itself in another bucket; a key from the bucket whose name starts with "arn"; and a key into
            // the ARN, which the SDK's endpoint rules route to the access point
            val nfc = "caf${Char(0xE9)}.txt"
            val nfd = "cafe${Char(0x301)}.txt"
            client.copy(path(nfc), path(nfd)).shouldBeSuccess()
            client.copy(path("a.txt"), path("A.txt")).shouldBeSuccess()
            client.copy(path("a.txt"), path("a.txt"), buckets(null, S3Bucket.fromOutputs("archive"))).shouldBeSuccess()
            client.copy(path("a.txt"), path("b.txt"), buckets(arnold, null)).shouldBeSuccess()
            client.copy(path("a.txt"), path("b.txt"), buckets(null, arn)).shouldBeSuccess()

            // Then: all five are sent: Kotlin compares keys by code unit, as S3 does, so the two spellings and the two
            // cases are two objects each; a copy between buckets is never onto itself; and only "arn:" starts an ARN
            engine.requests.map { it.url.toString() to it.headers["x-amz-copy-source"] } shouldBe listOf(
                "https://my-app-bucket.s3.us-east-1.amazonaws.com/cafe%CC%81.txt?x-id=CopyObject" to
                    "my-app-bucket/caf%C3%A9.txt",
                "https://my-app-bucket.s3.us-east-1.amazonaws.com/A.txt?x-id=CopyObject" to "my-app-bucket/a.txt",
                "https://my-archive.s3.eu-west-1.amazonaws.com/a.txt?x-id=CopyObject" to "my-app-bucket/a.txt",
                "https://my-app-bucket.s3.us-east-1.amazonaws.com/b.txt?x-id=CopyObject" to "arnold-photos/a.txt",
                "https://my-ap-123456789012.s3-accesspoint.us-east-1.amazonaws.com/b.txt?x-id=CopyObject" to
                    "my-app-bucket/a.txt"
            )
        }

    @Test
    fun `identity paths share one identity ID, the provider asked once per call, and the header escapes its colon`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, and whose identity ID provider and path functions
            // count their calls
            val identityCalls = AtomicInteger()
            val sourceCalls = AtomicInteger()
            val destinationCalls = AtomicInteger()
            val recorder = OperationRecorder()
            val client = testClient(
                options = AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                    configureClient { interceptors += recorder }
                },
                engine = CapturingHttpEngine()
            )
            val source = S3Path.fromIdentityId {
                sourceCalls.incrementAndGet()
                "private/$it/a.jpg"
            }
            val destination = S3Path.fromIdentityId {
                destinationCalls.incrementAndGet()
                "private/$it/b.jpg"
            }

            // When: copy runs twice
            val first = client.copy(source, destination).shouldBeSuccess().data
            val second = client.copy(source, destination).shouldBeSuccess().data

            // Then: both CopyObjects name the destination key with the identity ID, and the source with the ID's ":"
            // escaped; both items have the destination key; the provider and each function were called once per call
            val key = "private/us-east-1:identity-1/b.jpg"
            val inputs = recorder.operations.map { it.second as CopyObjectRequest }
            inputs.map { it.key to it.copySource } shouldBe
                List(2) { key to "my-app-bucket/private/us-east-1%3Aidentity-1/a.jpg" }
            first shouldBe S3Item(key)
            second shouldBe first
            identityCalls.get() shouldBe 2
            sourceCalls.get() shouldBe 2
            destinationCalls.get() shouldBe 2
        }

    @Test
    fun `a cancelled caller gets its CancellationException, not the item, even when S3 made the copy anyway`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose credentials and identity ID providers count their calls, and whose engine holds
            // the first request it gets until it is cancelled, and the next at a gate that ignores cancellation, then
            // answers that S3 made the copy
            val identityCalls = AtomicInteger()
            val credentials = CountingCredentials()
            val reached = CompletableDeferred<Unit>()
            val gate = CancellationGate()
            val engine = CapturingHttpEngine {
                if (!reached.isCompleted) {
                    reached.complete(Unit)
                    awaitCancellation()
                }
                gate.pass()
                copyResult(headers = mapOf("x-amz-version-id" to "version-2"))
            }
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
            val pairs = listOf(
                path("a.txt") to path("b.txt"),
                S3Path.fromIdentityId { "private/$it/a.txt" } to S3Path.fromIdentityId { "private/$it/b.txt" }
            )

            // When: each pair is copied by a caller cancelled before it calls; then one by a caller cancelled while S3
            // holds its PUT; then one by a caller cancelled before S3 answers that it made the copy
            val before = pairs.map { (source, destination) -> inCancelledCaller { client.copy(source, destination) } }
            var during: Any? = null
            val caller = launch {
                during = try {
                    client.copy(path("a.txt"), path("b.txt"))
                } catch (e: CancellationException) {
                    e
                }
            }
            reached.await()
            caller.cancelAndJoin()
            val answered = gate.endWhenCancelled(this) { client.copy(path("a.txt"), path("b.txt")) }

            // Then: each caller got a CancellationException rather than a result, the last too, though S3 made the
            // copy, unlike Swift's, which returns the item; the first two sent nothing and asked neither provider, and
            // the others sent one request each
            before.forEach { it.shouldBeInstanceOf<CancellationException>() }
            during.shouldBeInstanceOf<CancellationException>()
            answered.shouldBeInstanceOf<CancellationException>()
            engine.requests.size shouldBe 2
            credentials.calls shouldBe 2
            identityCalls.get() shouldBe 0
        }

    @Test
    fun `in withContext(NonCancellable) a cancelled caller still gets the item, as the KDoc advises`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose engine holds the PUT at a gate that ignores cancellation, then answers that S3 made
            // the copy, with its version ID
            val gate = CancellationGate()
            val engine = CapturingHttpEngine {
                gate.pass()
                copyResult(headers = mapOf("x-amz-version-id" to "version-2"))
            }
            val client = testClient(engine = engine)
            var outcome: Result<S3Item, AmplifyS3Exception>? = null

            // When: a caller copies inside withContext(NonCancellable) and is cancelled before S3 answers
            val thrown = gate.endWhenCancelled(this) {
                outcome = withContext(NonCancellable) { client.copy(path("a.txt"), path("b.txt")) }
            }

            // Then: the call wasn't cancelled with its caller, so it returned the item, with the date, the ETag and the
            // version ID, and threw nothing, after one request
            thrown.shouldBeNull()
            outcome.shouldBeInstanceOf<Result.Success<S3Item>>().data shouldBe
                S3Item("b.txt", lastModified = lastModified, eTag = eTag, versionId = "version-2")
            engine.requests.size shouldBe 1
        }
}
