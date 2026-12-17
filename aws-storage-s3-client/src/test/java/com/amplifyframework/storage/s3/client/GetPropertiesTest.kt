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

import aws.sdk.kotlin.services.s3.model.HeadObjectRequest
import aws.sdk.kotlin.services.s3.model.HeadObjectResponse
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.time.ParseException
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.CountingCredentials
import com.amplifyframework.storage.s3.client.support.OperationRecorder
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.authorization
import com.amplifyframework.storage.s3.client.support.host
import com.amplifyframework.storage.s3.client.support.inCancelledCaller
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.s3ResponseWithNamesAsSent
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.beInstanceOf
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.time.DateTimeException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** getProperties through a real SDK client whose HTTP engine records each request and answers it; needs Robolectric. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class GetPropertiesTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    // The default bucket in us-east-1, with a buckets entry in eu-west-1.
    private val configuration = AmplifyS3ClientConfiguration(
        region = "us-east-1",
        bucket = "my-app-bucket",
        buckets = mapOf("archive" to S3BucketInfo("my-archive", "eu-west-1"))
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

    // Each renders the error a caller or a log sink can see; none may hold the key.
    private fun AmplifyS3Exception.shouldNotShow(key: String) = listOf(
        message.orEmpty(),
        recoverySuggestion,
        toString(),
        stackTraceToString()
    ).forEach { it shouldNotContain key }

    @Test
    fun `getProperties sends one HeadObject with only the bucket and the key, as given`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, and whose HeadObject output is replaced by one with no
            // field set, not even a metadata map
            val engine = CapturingHttpEngine()
            val recorder = OperationRecorder(output = HeadObjectResponse { })
            val client = testClient(
                options = AmplifyS3ClientOptions { configureClient { interceptors += recorder } },
                engine = engine
            )

            // When
            val item = client.getProperties(S3Path.fromString("photos/a b.jpg")).shouldBeSuccess().data

            // Then: one HeadObject whose input is the default bucket and the key, every other field unset, sent as one
            // HEAD with no query; the item has the key as its path, no other value, and empty metadata
            recorder.operations shouldBe listOf(
                "HeadObject" to HeadObjectRequest {
                    bucket = "my-app-bucket"
                    key = "photos/a b.jpg"
                }
            )
            engine.requests.map { it.method to it.url.toString() } shouldBe listOf(
                HttpMethod.HEAD to "https://my-app-bucket.s3.us-east-1.amazonaws.com/photos/a%20b.jpg"
            )
            item shouldBe S3Item("photos/a b.jpg")
        }

    @Test
    fun `every field of the item comes from S3's HEAD response, through the SDK`() = runTest(timeout = 10.seconds) {
        // Given: S3 answering the HEAD with a 5 TiB Content-Length, Last-Modified, a quoted multipart ETag,
        // Content-Type, three x-amz-meta- headers, one of them RFC 2047 encoded, x-amz-version-id, and headers the item
        // has no field for, a valid Expires among them
        val versionId = "3HL4kqtJlcpXroDTDmJ+rmSpXd3dIbrHY+MTRCxf3vjVBH40Nr8X8gdRQBpUMLUo"
        val engine = CapturingHttpEngine {
            s3Response(
                200,
                headers = mapOf(
                    "Content-Length" to "5497558138880",
                    "Last-Modified" to "Wed, 21 Oct 2015 07:28:00 GMT",
                    "ETag" to "\"3858f62230ac3c915f300c664312c11f-9\"",
                    "Content-Type" to "image/jpeg",
                    "x-amz-meta-color" to "blue",
                    "x-amz-meta-camera-model" to "X100",
                    "x-amz-meta-caption" to "=?UTF-8?B?Q2Fmw6k=?=",
                    "x-amz-version-id" to versionId,
                    "x-amz-missing-meta" to "1",
                    "x-amz-server-side-encryption" to "AES256",
                    "Cache-Control" to "max-age=60",
                    "Accept-Ranges" to "bytes",
                    "Expires" to "Thu, 22 Oct 2015 07:28:00 GMT"
                )
            )
        }
        val logger = RecordingLogger()
        val client = testClient(engine = engine, logger = logger)

        // When
        val item = client.getProperties(S3Path.fromString("photos/a.jpg")).shouldBeSuccess().data

        // Then: one HEAD to the default bucket's host for the key; the item has the key, the size as a Long, the
        // date, the ETag with its quotes and parts suffix, the content type, the metadata without its prefix and
        // still encoded, and the version ID; no other header is metadata, and a success logs nothing
        engine.requests.map { it.method to it.url.toString() } shouldBe listOf(
            HttpMethod.HEAD to "https://my-app-bucket.s3.us-east-1.amazonaws.com/photos/a.jpg"
        )
        item shouldBe S3Item(
            path = "photos/a.jpg",
            size = 5_497_558_138_880,
            lastModified = Instant.fromEpochSeconds(1_445_412_480),
            eTag = "\"3858f62230ac3c915f300c664312c11f-9\"",
            contentType = "image/jpeg",
            metadata = mapOf("color" to "blue", "camera-model" to "X100", "caption" to "=?UTF-8?B?Q2Fmw6k=?="),
            versionId = versionId
        )
        logger.messages.shouldBeEmpty()
    }

    @Test
    fun `metadata names come back in lowercase whatever case the server sends them in`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering the HEAD with x-amz-meta- names in mixed and upper case, in headers that keep the
            // case they were sent in, as the OkHttp engine's do
            val engine = CapturingHttpEngine {
                s3ResponseWithNamesAsSent(200, "X-Amz-Meta-Camera-Model" to "X100", "X-AMZ-META-COLOR" to "blue")
            }
            val client = testClient(engine = engine)

            // When
            val item = client.getProperties(S3Path.fromString("a.txt")).shouldBeSuccess().data

            // Then: the SDK's ExpiresFieldInterceptor rebuilt the response into the SDK's own headers, which name every
            // header in lowercase, before the deserializer took the names that start with a lowercase x-amz-meta-
            item.metadata shouldBe mapOf("camera-model" to "X100", "color" to "blue")
        }

    @Test
    fun `a response without the optional headers gives null fields and empty metadata`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering the HEAD with only Content-Length 0, and then with only its request ID headers
            val cases = listOf(
                mapOf("Content-Length" to "0") to S3Item("a.txt", size = 0),
                emptyMap<String, String>() to S3Item("a.txt")
            )

            cases.forEach { (headers, expected) ->
                val client = testClient(engine = CapturingHttpEngine { s3Response(200, headers = headers) })

                // When
                val item = client.getProperties(S3Path.fromString("a.txt")).shouldBeSuccess().data

                // Then: the first has size 0 and the second none; neither has a date, an ETag, a content type,
                // metadata or a version ID
                withClue(headers) { item shouldBe expected }
            }
        }

    @Test
    fun `a header the SDK can't parse fails the call, whether or not the item has its field, and Expires can't`() =
        runTest(timeout = 10.seconds) {
            // Given: a server other than S3 answering each HEAD with one header the SDK's HeadObject deserializer fails
            // to parse: a Last-Modified in ISO 8601, which isn't an HTTP date, and one on a day that doesn't exist; a
            // Content-Length that isn't a number; and the six the item has no field for, three counts, two durations
            // and a date; then with an Expires that isn't a date, and one on a day that doesn't exist
            val failing = listOf(
                ("Last-Modified" to "2026-12-15T10:00:00Z") to ParseException::class,
                ("Last-Modified" to "Wed, 31 Feb 2015 07:28:00 GMT") to DateTimeException::class,
                ("Content-Length" to "12 bytes") to NumberFormatException::class,
                ("x-amz-missing-meta" to "n/a") to NumberFormatException::class,
                ("x-amz-mp-parts-count" to "two") to NumberFormatException::class,
                ("x-amz-tagging-count" to "n/a") to NumberFormatException::class,
                ("x-amz-object-lock-event-hold-duration-days" to "n/a") to NumberFormatException::class,
                ("x-amz-object-lock-event-hold-duration-years" to "n/a") to NumberFormatException::class,
                ("x-amz-object-lock-retain-until-date" to "tomorrow") to ParseException::class
            )
            val path = S3Path.fromString("a.txt")
            val unknown = Expected(
                AmplifyS3UnknownException::class,
                "The client could not get the object's properties.",
                "Retry the operation."
            )

            failing.forEach { (header, type) ->
                val engine = CapturingHttpEngine { s3Response(200, headers = mapOf(header)) }

                // When
                val error = testClient(engine = engine).getProperties(path).shouldBeFailure().error

                // Then: the parser's error (toLong(), toInt(), Instant.fromRfc5322 or Instant.fromIso8601) fails the
                // call, after one request, as the client's generic unknown error, with that error redacted underneath
                withClue(header) {
                    error shouldMatch unknown
                    error.cause.shouldBeInstanceOf<RedactedCause>().original() should beInstanceOf(type)
                    engine.requests.size shouldBe 1
                }
            }
            listOf("tomorrow", "Wed, 31 Feb 2015 07:28:00 GMT").forEach { value ->
                val engine = CapturingHttpEngine { s3Response(200, headers = mapOf("Expires" to value)) }

                // When / Then: the SDK's ExpiresFieldInterceptor drops an Expires it can't parse before
                // deserialization, so the call succeeds
                withClue(value) {
                    testClient(engine = engine).getProperties(path).shouldBeSuccess().data shouldBe S3Item("a.txt")
                }
            }
        }

    @Test
    fun `a missing object is a not-found error, and neither the error nor the log holds the key`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering the HEAD with a bodiless 404, and a key that holds an identity ID
            val key = "private/us-east-1:abcd/secret.txt"
            val engine = CapturingHttpEngine { s3Response(404) }
            val logger = RecordingLogger()
            val client = testClient(engine = engine, logger = logger)

            // When
            val error = client.getProperties(S3Path.fromString(key)).shouldBeFailure().error

            // Then: not found, saying that the object or its bucket doesn't exist, with status 404 and the SDK's
            // NotFound code, after one request; one debug line with the subtype, status, code and request ID, so no
            // log line holds the key, and no text does
            error shouldMatch Expected(
                AmplifyS3NotFoundException::class,
                "The object or its bucket does not exist. S3 returned HTTP 404 NotFound.",
                "Check the path, and the bucket's name and region.",
                statusCode = 404,
                s3ErrorCode = "NotFound"
            )
            engine.requests.size shouldBe 1
            logger.messages shouldBe listOf(
                LogLevel.Debug to "Could not get the object's properties: AmplifyS3NotFoundException, HTTP 404 " +
                    "NotFound, request REQHDR, cause aws.sdk.kotlin.services.s3.model.NotFound."
            )
            error.shouldNotShow(key)
        }

    @Test
    fun `an object the credentials may not read is an access-denied error, which doesn't hold the key`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering the HEAD with a bodiless 403
            val key = "private/us-east-1:abcd/secret.txt"
            val engine = CapturingHttpEngine { s3Response(403) }
            val client = testClient(engine = engine)

            // When
            val error = client.getProperties(S3Path.fromString(key)).shouldBeFailure().error

            // Then: access denied, with status 403 and no code, whose suggestion adds that S3 answers so to a read of a
            // missing object the credentials can't list, and that a HEAD's refusal without a code can also be the
            // clock or the credentials; after one request, and no text holds the key
            error shouldMatch Expected(
                AmplifyS3AccessDeniedException::class,
                "S3 denied access. S3 returned HTTP 403 with no error code.",
                "Check that the IAM policy of the credentials, and the bucket policy, allow this action on this " +
                    "path. S3 also answers 403 to a read of an object that does not exist when the credentials " +
                    "cannot list the bucket. S3 sent no error code (a HEAD response never has one), so this can " +
                    "also be a wrong device clock or rejected credentials.",
                statusCode = 403
            )
            engine.requests.size shouldBe 1
            error.shouldNotShow(key)
        }

    @Test
    fun `a bucket or path the client refuses sends nothing and resolves no credentials, the bucket checked first`() =
        runTest(timeout = 10.seconds) {
            // Given: identity ID providers that count their calls, are missing, or throw; and an identity path
            val identityCalls = AtomicInteger()
            val counting = IdentityIdProvider {
                identityCalls.incrementAndGet()
                "us-east-1:identity-1"
            }
            val thrown = IllegalStateException("The session expired.")
            val throwing = IdentityIdProvider { throw thrown }
            val identityPath = S3Path.fromIdentityId { "private/$it/a.txt" }
            val videos = S3Bucket.fromOutputs("videos")
            val unknownName = Expected(
                AmplifyS3ValidationException::class,
                "No bucket named \"videos\" is in AmplifyS3ClientConfiguration.buckets.",
                "Pass a name from buckets, or S3Bucket.fromBucketInfo with the bucket's name and region."
            )
            val emptyPath = Expected(
                AmplifyS3ValidationException::class,
                "The path is empty.",
                "Pass the object's key, such as \"public/photo.jpg\"."
            )
            data class Case(
                val name: String,
                val path: S3Path,
                val bucket: S3Bucket?,
                val provider: IdentityIdProvider?,
                val expected: Expected
            )
            val cases = listOf(
                Case("an empty path", S3Path.fromString(""), null, counting, emptyPath),
                Case(
                    "a path that starts with \"/\"",
                    S3Path.fromString("/a.txt"),
                    null,
                    counting,
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path starts with \"/\".",
                        "Remove the leading \"/\": paths are used as given, so \"/photo.jpg\" and \"photo.jpg\" are " +
                            "different keys."
                    )
                ),
                Case(
                    "a fromOutputs name that buckets doesn't have",
                    S3Path.fromString("a.txt"),
                    videos,
                    counting,
                    unknownName
                ),
                Case(
                    "a fromBucketInfo bucket with an empty name",
                    S3Path.fromString("a.txt"),
                    S3Bucket.fromBucketInfo(S3BucketInfo("", "eu-west-1")),
                    counting,
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The bucket in S3Bucket.fromBucketInfo has an empty or blank bucket name.",
                        "Set its S3BucketInfo.bucketName to the bucket's name."
                    )
                ),
                Case("an empty path and an unknown name", S3Path.fromString(""), videos, counting, unknownName),
                Case("an identity path and an unknown name", identityPath, videos, counting, unknownName),
                Case(
                    "an identity path on a client without an identity ID provider",
                    identityPath,
                    null,
                    null,
                    Expected(
                        AmplifyS3ConfigurationException::class,
                        "S3Path.fromIdentityId needs an identity ID provider, and this client has none.",
                        "Pass identityIdProvider in AmplifyS3ClientOptions when you create the AmplifyS3Client."
                    )
                ),
                Case(
                    "an identity path whose provider throws",
                    identityPath,
                    null,
                    throwing,
                    Expected(
                        AmplifyS3CredentialsException::class,
                        "The identity ID provider could not provide an identity ID.",
                        "Check the identityIdProvider passed to AmplifyS3Client; the cause is the error it threw."
                    )
                )
            )

            cases.forEach { case ->
                val engine = CapturingHttpEngine()
                val credentials = CountingCredentials()
                val client = testClient(
                    configuration,
                    options = AmplifyS3ClientOptions { identityIdProvider = case.provider },
                    engine = engine,
                    credentials = credentials
                )

                // When
                val error = client.getProperties(case.path, S3GetPropertiesOptions { bucket = case.bucket })
                    .shouldBeFailure().error

                // Then: the resolvers' error; nothing sent and no credentials asked for
                withClue(case.name) {
                    error shouldMatch case.expected
                    engine.requests.shouldBeEmpty()
                    credentials.calls shouldBe 0
                }
            }

            // and the counting provider was never asked: the bucket fails before the path is resolved; what the
            // throwing provider threw is the credentials error's cause, as it is
            identityCalls.get() shouldBe 0
            val providerFailure = testClient(options = AmplifyS3ClientOptions { identityIdProvider = throwing })
                .getProperties(identityPath).shouldBeFailure().error
            providerFailure.cause shouldBeSameInstanceAs thrown
        }

    @Test
    fun `a region the SDK's endpoint rules refuse is a configuration error, before any credentials or request`() =
        runTest(timeout = 10.seconds) {
            // Given: a fromBucketInfo bucket whose region passes the client's charset but starts with a hyphen, which
            // no DNS label does, and a credentials provider that counts its calls
            val engine = CapturingHttpEngine()
            val credentials = CountingCredentials()
            val client = testClient(engine = engine, credentials = credentials)
            val bucket = S3Bucket.fromBucketInfo(S3BucketInfo("my-photos", "-eu-west-1"))
            val options = S3GetPropertiesOptions { this.bucket = bucket }

            // When
            val error = client.getProperties(S3Path.fromString("a.txt"), options).shouldBeFailure().error

            // Then: the endpoint rules' configuration error; S3's auth scheme provider resolves the endpoint before the
            // SDK resolves credentials (DefaultS3AuthSchemeProvider.kt:31-32), so nothing was sent and the provider
            // wasn't asked
            error shouldMatch Expected(
                AmplifyS3ConfigurationException::class,
                "No S3 endpoint fits this request: Invalid region: region was not a valid DNS name.",
                "Check the region, the bucket name and useAccelerateEndpoint, and any endpoint setting made in " +
                    "configureClient."
            )
            error.cause.shouldBeInstanceOf<RedactedCause>()
            engine.requests.shouldBeEmpty()
            credentials.calls shouldBe 0
        }

    @Test
    fun `an identity path asks the identity ID provider once per call, and the item's path is the key it built`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, whose identity ID provider counts its calls, and to
            // whose HEADs S3 answers with Content-Length 3
            val identityCalls = AtomicInteger()
            val recorder = OperationRecorder()
            val client = testClient(
                options = AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                    configureClient { interceptors += recorder }
                },
                engine = CapturingHttpEngine { s3Response(200, headers = mapOf("Content-Length" to "3")) }
            )
            val path = S3Path.fromIdentityId { "private/$it/photo.jpg" }

            // When: getProperties reads the path twice
            val first = client.getProperties(path).shouldBeSuccess().data
            val second = client.getProperties(path).shouldBeSuccess().data

            // Then: both HeadObjects name the key with the identity ID, both items have it as their path, and the
            // provider was asked once per call
            val key = "private/us-east-1:identity-1/photo.jpg"
            recorder.operations.map { (it.second as HeadObjectRequest).key } shouldBe listOf(key, key)
            first shouldBe S3Item(key, size = 3)
            second shouldBe first
            identityCalls.get() shouldBe 2
        }

    @Test
    fun `the bucket option picks the bucket the request names and the region it goes to`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose default bucket is in us-east-1, with "archive" in eu-west-1
            val engine = CapturingHttpEngine()
            val client = testClient(configuration, engine = engine)
            val cases = listOf(
                S3Bucket.fromBucketInfo(S3BucketInfo("my-photos", "ap-south-1")) to "ap-south-1",
                S3Bucket.fromOutputs("archive") to "eu-west-1",
                null to "us-east-1"
            )

            // When: getProperties reads one key in each bucket
            cases.forEach { (bucket, _) ->
                client.getProperties(S3Path.fromString("a.txt"), S3GetPropertiesOptions { this.bucket = bucket })
                    .shouldBeSuccess()
            }

            // Then: each HEAD goes to its bucket's host in its region, signed for that region
            engine.requests.map { it.host } shouldBe listOf(
                "my-photos.s3.ap-south-1.amazonaws.com",
                "my-archive.s3.eu-west-1.amazonaws.com",
                "my-app-bucket.s3.us-east-1.amazonaws.com"
            )
            engine.requests.zip(cases).forEach { (request, case) ->
                withClue(case) { request.authorization shouldContain "/${case.second}/s3/aws4_request" }
            }
        }

    @Test
    fun `the HEAD never uses S3 Transfer Acceleration, nor the acceleration check`() = runTest(timeout = 10.seconds) {
        // Given: two clients with useAccelerateEndpoint on, the second with a dotted default bucket, which an
        // accelerated request refuses
        val engine = CapturingHttpEngine()
        val options = AmplifyS3ClientOptions { useAccelerateEndpoint = true }
        val plain = testClient(options = options, engine = engine)
        val dotted = testClient(configuration.copy(bucket = "my.app.bucket"), options = options, engine = engine)

        // When
        plain.getProperties(S3Path.fromString("a.txt")).shouldBeSuccess()
        dotted.getProperties(S3Path.fromString("a.txt")).shouldBeSuccess()

        // Then: both go to the regional host, the dotted bucket path-style, as an unaccelerated request does
        engine.requests.map { it.url.toString() } shouldBe listOf(
            "https://my-app-bucket.s3.us-east-1.amazonaws.com/a.txt",
            "https://s3.us-east-1.amazonaws.com/my.app.bucket/a.txt"
        )
    }

    @Test
    fun `a cancelled caller gets its CancellationException, not a failure, and before any request asks no provider`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose credentials and identity ID providers count their calls, and whose engine holds
            // a request until it is cancelled
            val identityCalls = AtomicInteger()
            val credentials = CountingCredentials()
            val reached = CompletableDeferred<Unit>()
            val engine = CapturingHttpEngine {
                reached.complete(Unit)
                awaitCancellation()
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
            val paths = listOf(S3Path.fromString("a.txt"), S3Path.fromIdentityId { "private/$it/a.txt" })

            // When: each path is read by a caller cancelled before it calls; then one is read by a caller cancelled
            // while S3 holds its HEAD
            val before = paths.map { path -> inCancelledCaller { client.getProperties(path) } }
            var during: Any? = null
            val caller = launch {
                during = try {
                    client.getProperties(S3Path.fromString("a.txt"))
                } catch (e: CancellationException) {
                    e
                }
            }
            reached.await()
            caller.cancelAndJoin()

            // Then: each caller got a CancellationException rather than a result; the first two sent nothing and asked
            // neither provider, and the third sent its one request
            before.forEach { it.shouldBeInstanceOf<CancellationException>() }
            during.shouldBeInstanceOf<CancellationException>()
            engine.requests.size shouldBe 1
            credentials.calls shouldBe 1
            identityCalls.get() shouldBe 0
        }
}
