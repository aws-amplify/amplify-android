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
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.net.url.Url
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.support.CancellationGate
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.CountingCredentials
import com.amplifyframework.storage.s3.client.support.OperationRecorder
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.TestClock
import com.amplifyframework.storage.s3.client.support.authorization
import com.amplifyframework.storage.s3.client.support.expectedQuerySignature
import com.amplifyframework.storage.s3.client.support.host
import com.amplifyframework.storage.s3.client.support.inCancelledCaller
import com.amplifyframework.storage.s3.client.support.parameter
import com.amplifyframework.storage.s3.client.support.queryParameters
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testCredentials
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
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

/**
 * getUrl through a real SDK client, presigning offline with static test credentials at a fixed time, whose HTTP engine
 * records each request it is sent; needs Robolectric.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class GetUrlTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    // The default bucket in us-east-1, with a buckets entry in ap-south-1.
    private val configuration = AmplifyS3ClientConfiguration(
        region = "us-east-1",
        bucket = "my-app-bucket",
        buckets = mapOf("archive" to S3BucketInfo("my-archive", "ap-south-1"))
    )

    // The time each client signs at unless a test moves its clock; the signature's date, and so expiresAt, drop the
    // 250 ms, as S3 counts a URL's lifetime from that date.
    private val signingTime = Instant.parse("2026-12-15T10:00:00.250Z")
    private val signedAt = Instant.parse("2026-12-15T10:00:00Z")
    private val clock = TestClock(signingTime)

    private fun client(
        options: AmplifyS3ClientOptions = AmplifyS3ClientOptions.defaults(),
        engine: CapturingHttpEngine = CapturingHttpEngine(),
        credentials: AwsCredentialsProvider<AwsCredentials> = testCredentials,
        logger: RecordingLogger = RecordingLogger()
    ) = testClient(configuration, options, engine, logger = logger, credentials = credentials, clock = clock)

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

    // Each renders the error a caller or a log sink can see; none may hold the key, as given or as a request path or
    // URL holds it, with its colon percent-encoded.
    private fun AmplifyS3Exception.shouldNotShow(key: String) = listOf(
        message.orEmpty(),
        recoverySuggestion,
        toString(),
        stackTraceToString()
    ).forEach { text -> listOf(key, key.replace(":", "%3A")).forEach { text shouldNotContain it } }

    // The query a URL presigned for [operation] has before its signature: signed at [date] for [region] with
    // [accessKey], valid for [seconds], with the session token as the URL carries it, if any, and only the host header.
    private fun signedQuery(
        operation: String,
        region: String = "us-east-1",
        seconds: Long = 900,
        date: String = "20261215T100000Z",
        accessKey: String = "AKIDEXAMPLE",
        token: String? = null
    ): String = "x-id=$operation&X-Amz-Algorithm=AWS4-HMAC-SHA256" +
        "&X-Amz-Credential=$accessKey%2F${date.take(8)}%2F$region%2Fs3%2Faws4_request&X-Amz-Date=$date" +
        "&X-Amz-Expires=$seconds" + token?.let { "&X-Amz-Security-Token=$it" }.orEmpty() + "&X-Amz-SignedHeaders=host"

    // The URL's text up to its signature, which every presign puts last.
    private fun URL.withoutSignature(): String {
        queryParameters.last().first shouldBe "X-Amz-Signature"
        return toExternalForm().substringBeforeLast("&X-Amz-Signature=")
    }

    // Fails unless the URL's signature is the one S3 expects for [method] with only the host header signed.
    private fun URL.shouldBeSignedFor(method: String, secretAccessKey: String = "secret") =
        parameter("X-Amz-Signature") shouldBe expectedQuerySignature(this, method, secretAccessKey)

    @Test
    fun `by default the URL is a GET of the key on the default bucket for 900 seconds, and nothing is sent`() =
        runTest(timeout = 10.seconds) {
            // Given: a client with the default options and static credentials, whose provider counts its calls
            val engine = CapturingHttpEngine()
            val credentials = CountingCredentials()
            val logger = RecordingLogger()
            val client = client(engine = engine, credentials = credentials, logger = logger)

            // When
            val result = client.getUrl(S3Path.fromString("photos/a b.jpg")).shouldBeSuccess().data

            // Then: an HTTPS URL with no port for the key on the default bucket's host, a presigned GetObject valid
            // for 900 seconds, signed at the client's time for us-east-1 with the access key and only the host
            // header, with no session token; expiresAt is 900 seconds after that time in whole seconds, from the
            // wall clock's one reading; nothing was sent, the credentials were asked once, and nothing was logged
            result.url.withoutSignature() shouldBe
                "https://my-app-bucket.s3.us-east-1.amazonaws.com/photos/a%20b.jpg?" + signedQuery("GetObject")
            result.url.shouldBeSignedFor("GET")
            result.expiresAt shouldBe signedAt + 900.seconds
            clock.wallReads.get() shouldBe 1
            engine.requests.shouldBeEmpty()
            credentials.calls shouldBe 1
            logger.messages.shouldBeEmpty()
        }

    @Test
    fun `expires overrides defaultUrlExpiration, which applies when it is null, and Java's expiresSeconds sets it`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose defaultUrlExpiration is 60 seconds
            val logger = RecordingLogger()
            val client = client(AmplifyS3ClientOptions { defaultUrlExpiration = 60.seconds }, logger = logger)
            val cases = listOf(
                S3GetUrlOptions.defaults() to 60L,
                S3GetUrlOptions { expires = 1.seconds } to 1L,
                S3GetUrlOptions { expires = 1.hours } to 3_600L,
                S3GetUrlOptions { expires = 7.days } to 604_800L,
                S3GetUrlOptions.builder().expiresSeconds(90).build() to 90L
            )

            cases.forEach { (options, seconds) ->
                // When
                val result = client.getUrl(S3Path.fromString("a.txt"), options).shouldBeSuccess().data

                // Then: signed for those seconds, which expiresAt adds to the signing time
                withClue(options) {
                    result.url.parameter("X-Amz-Expires") shouldBe "$seconds"
                    result.expiresAt shouldBe signedAt + seconds.seconds
                }
            }
            // and none is above 7 days, so nothing was logged
            logger.messages.shouldBeEmpty()
        }

    @Test
    fun `an expiry is signed for its whole seconds, rounded down, so the URL never lasts longer than asked`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose defaultUrlExpiration is 60.5 seconds
            val logger = RecordingLogger()
            val client = client(AmplifyS3ClientOptions { defaultUrlExpiration = 60.5.seconds }, logger = logger)
            val cases = listOf(null to 60L, 90.9.seconds to 90L, 1.999.seconds to 1L, 604_800.9.seconds to 604_800L)

            cases.forEach { (expires, seconds) ->
                // When
                val result = client.getUrl(S3Path.fromString("a.txt"), S3GetUrlOptions { this.expires = expires })
                    .shouldBeSuccess().data

                // Then: the whole seconds, both in the URL and in expiresAt
                withClue(expires) {
                    result.url.parameter("X-Amz-Expires") shouldBe "$seconds"
                    result.expiresAt shouldBe signedAt + seconds.seconds
                }
            }
            // and none warns: rounded down, 604,800.9 seconds is not above 7 days
            logger.messages.shouldBeEmpty()
        }

    @Test
    fun `an expiry that isn't finite and at least 1 second is a validation error, checked before anything else`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose credentials and identity ID providers count their calls; each call also has an
            // identity path, a fromOutputs name that buckets doesn't have, and validateObjectExistence
            val engine = CapturingHttpEngine()
            val credentials = CountingCredentials()
            val identityCalls = AtomicInteger()
            val client = client(
                AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                },
                engine,
                credentials
            )
            val cases = listOf(
                0.seconds to "0s",
                999.milliseconds to "999ms",
                (-1).seconds to "-1s",
                Duration.INFINITE to "Infinity",
                -Duration.INFINITE to "-Infinity",
                // What Java's expiresSeconds(Long.MAX_VALUE) gives: past Duration's finite range, so infinite.
                Long.MAX_VALUE.seconds to "Infinity"
            )

            cases.forEach { (expires, text) ->
                // When
                val options = S3GetUrlOptions {
                    this.expires = expires
                    bucket = S3Bucket.fromOutputs("videos")
                    validateObjectExistence = true
                }
                val error = client.getUrl(S3Path.fromIdentityId { "private/$it/a.txt" }, options)
                    .shouldBeFailure().error

                // Then: validation naming the expiry, not the bucket
                withClue(text) {
                    error shouldMatch Expected(
                        AmplifyS3ValidationException::class,
                        "expires is $text; it must be finite and at least 1 second.",
                        "Pass a duration of at least 1 second, such as 15 minutes (900 seconds), or null to use " +
                            "defaultUrlExpiration."
                    )
                }
            }
            // and nothing was sent or signed, and the identity ID provider was never asked
            engine.requests.shouldBeEmpty()
            credentials.calls shouldBe 0
            identityCalls.get() shouldBe 0
        }

    @Test
    fun `an expiry above 7 days logs one warning naming it, and is signed anyway`() = runTest(timeout = 10.seconds) {
        // Given: a key that holds an identity ID, and expiries above 604,800 seconds, the largest finite one included
        val key = "private/us-east-1:abcd/photo.jpg"
        val cases = listOf(604_801L, 30.days.inWholeSeconds, 4_611_686_018_427_387L)

        cases.forEach { seconds ->
            val logger = RecordingLogger()
            val client = client(logger = logger)

            // When
            val result = client.getUrl(S3Path.fromString(key), S3GetUrlOptions { expires = seconds.seconds })
                .shouldBeSuccess().data

            // Then: signed for those seconds, and one warning that names them and S3's limit, not the key
            withClue(seconds) {
                result.url.parameter("X-Amz-Expires") shouldBe "$seconds"
                result.expiresAt shouldBe signedAt + seconds.seconds
                logger.messages shouldBe listOf(
                    LogLevel.Warn to "The URL's expiry is $seconds seconds, but S3 refuses a presigned URL that is " +
                        "valid for more than 604800 seconds (7 days)."
                )
            }
        }

        // and the warning comes with the expiry check, before a bucket that then fails, so it doesn't say a URL was
        // signed
        val logger = RecordingLogger()
        val options = S3GetUrlOptions {
            expires = 8.days
            bucket = S3Bucket.fromOutputs("videos")
        }
        client(logger = logger).getUrl(S3Path.fromString(key), options).shouldBeFailure().error
            .shouldBeInstanceOf<AmplifyS3ValidationException>()
        logger.messages.map { it.first } shouldBe listOf(LogLevel.Warn)
    }

    @Test
    fun `a default above 7 days warns at creation and for each URL signed with it, but not for a shorter expires`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose defaultUrlExpiration is 8 days, 691,200 seconds
            val logger = RecordingLogger()
            val client = client(AmplifyS3ClientOptions { defaultUrlExpiration = 8.days }, logger = logger)

            // When: two URLs are signed with the default, then one with an expires of 1 hour
            val urls = List(2) { client.getUrl(S3Path.fromString("a.txt")).shouldBeSuccess().data.url }
            val hour = client.getUrl(S3Path.fromString("a.txt"), S3GetUrlOptions { expires = 1.hours })
                .shouldBeSuccess().data.url

            // Then: the two are signed for 691,200 seconds and the third for 3,600; the constructor's warning names
            // the option, each call with the default logs its own, and the 1-hour call logs nothing
            urls.forEach { it.parameter("X-Amz-Expires") shouldBe "691200" }
            hour.parameter("X-Amz-Expires") shouldBe "3600"
            val limit = "but S3 refuses a presigned URL that is valid for more than 604800 seconds (7 days)."
            logger.messages shouldBe listOf(
                LogLevel.Warn to "defaultUrlExpiration is 691200 seconds, $limit",
                LogLevel.Warn to "The URL's expiry is 691200 seconds, $limit",
                LogLevel.Warn to "The URL's expiry is 691200 seconds, $limit"
            )
        }

    @Test
    fun `a bucket or path the client refuses signs and sends nothing, the bucket and acceleration checked first`() =
        runTest(timeout = 10.seconds) {
            // Given: identity ID providers that count their calls or are missing; each call has validateObjectExistence
            val identityCalls = AtomicInteger()
            val counting = IdentityIdProvider {
                identityCalls.incrementAndGet()
                "us-east-1:identity-1"
            }
            val identityPath = S3Path.fromIdentityId { "private/$it/a.txt" }
            val videos = S3Bucket.fromOutputs("videos")
            val unknownName = Expected(
                AmplifyS3ValidationException::class,
                "No bucket named \"videos\" is in AmplifyS3ClientConfiguration.buckets.",
                "Pass a name from buckets, or S3Bucket.fromBucketInfo with the bucket's name and region."
            )
            val noAcceleration = { bucket: String ->
                Expected(
                    AmplifyS3ConfigurationException::class,
                    "S3 Transfer Acceleration can't be used with the bucket \"$bucket\", whose name has a dot or an " +
                        "upper-case letter.",
                    "Set useAccelerateEndpoint to false in this operation's options, or in AmplifyS3ClientOptions: " +
                        "S3 Transfer Acceleration needs a bucket name without dots or upper-case letters."
                )
            }
            data class Case(
                val name: String,
                val path: S3Path,
                val options: S3GetUrlOptions.Builder.() -> Unit,
                val expected: Expected,
                val provider: IdentityIdProvider? = counting,
                val clientAccelerates: Boolean = false
            )
            val cases = listOf(
                Case(
                    "an empty path",
                    S3Path.fromString(""),
                    {},
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path is empty.",
                        "Pass the object's key, such as \"public/photo.jpg\"."
                    )
                ),
                Case(
                    "a key of 1,025 bytes",
                    S3Path.fromString("a".repeat(1_025)),
                    {},
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path is 1025 bytes long in UTF-8; S3 keys are at most 1024 bytes.",
                        "Use a shorter path."
                    )
                ),
                Case(
                    "a fromOutputs name that buckets doesn't have",
                    S3Path.fromString("a.txt"),
                    { bucket = videos },
                    unknownName
                ),
                Case("an identity path and an unknown name", identityPath, { bucket = videos }, unknownName),
                Case(
                    "an identity path on a client without an identity ID provider",
                    identityPath,
                    {},
                    Expected(
                        AmplifyS3ConfigurationException::class,
                        "S3Path.fromIdentityId needs an identity ID provider, and this client has none.",
                        "Pass identityIdProvider in AmplifyS3ClientOptions when you create the AmplifyS3Client."
                    ),
                    provider = null
                ),
                Case(
                    "an identity path and a dotted bucket the option accelerates",
                    identityPath,
                    {
                        bucket = S3Bucket.fromBucketInfo(S3BucketInfo("my.photos", "eu-west-1"))
                        useAccelerateEndpoint = true
                    },
                    noAcceleration("my.photos")
                ),
                Case(
                    "an identity path and an upper-case bucket the client accelerates",
                    identityPath,
                    { bucket = S3Bucket.fromBucketInfo(S3BucketInfo("MyPhotos", "eu-west-1")) },
                    noAcceleration("MyPhotos"),
                    clientAccelerates = true
                )
            )

            cases.forEach { case ->
                val engine = CapturingHttpEngine()
                val credentials = CountingCredentials()
                val client = client(
                    AmplifyS3ClientOptions {
                        identityIdProvider = case.provider
                        useAccelerateEndpoint = case.clientAccelerates
                    },
                    engine,
                    credentials
                )

                // When
                val options = S3GetUrlOptions {
                    validateObjectExistence = true
                    case.options(this)
                }
                val error = client.getUrl(case.path, options).shouldBeFailure().error

                // Then: the resolvers' error; nothing sent, signed or asked for
                withClue(case.name) {
                    error shouldMatch case.expected
                    engine.requests.shouldBeEmpty()
                    credentials.calls shouldBe 0
                }
            }
            // and the counting provider was never asked: the bucket and its acceleration rule fail before the path
            identityCalls.get() shouldBe 0
        }

    @Test
    fun `a PUT URL is presigned for PutObject, and both URLs sign only the host header`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose engine records requests
            val engine = CapturingHttpEngine()
            val client = client(engine = engine)
            val path = S3Path.fromString("photos/a.jpg")

            // When: a GET URL and a PUT URL are presigned for one key
            val get = client.getUrl(path).shouldBeSuccess().data
            val put = client.getUrl(path, S3GetUrlOptions { method = S3AccessMethod.PUT }).shouldBeSuccess().data

            // Then: both are for the key on the default bucket's host, with the same parameters but the operation's
            // x-id; each signature is the one S3 expects for its method with only the host header, so any content
            // type can be uploaded, and the PUT's doesn't sign a GET
            val start = "https://my-app-bucket.s3.us-east-1.amazonaws.com/photos/a.jpg?"
            get.url.withoutSignature() shouldBe start + signedQuery("GetObject")
            put.url.withoutSignature() shouldBe start + signedQuery("PutObject")
            get.url.shouldBeSignedFor("GET")
            put.url.shouldBeSignedFor("PUT")
            put.url.parameter("X-Amz-Signature") shouldNotBe expectedQuerySignature(put.url, "GET", "secret")
            put.expiresAt shouldBe get.expiresAt
            engine.requests.shouldBeEmpty()
        }

    @Test
    fun `validateObjectExistence sends one HeadObject for a GET, to the regional host, and none for a PUT`() =
        runTest(timeout = 10.seconds) {
            // Given: a client with useAccelerateEndpoint on, whose SDK operations are recorded and whose engine
            // answers each request with 200
            val engine = CapturingHttpEngine()
            val recorder = OperationRecorder()
            val client = client(
                AmplifyS3ClientOptions {
                    useAccelerateEndpoint = true
                    configureClient { interceptors += recorder }
                },
                engine
            )
            val path = S3Path.fromString("a.txt")

            // When: a GET with validateObjectExistence, a PUT with it, and a GET without it
            val urls = listOf(
                S3GetUrlOptions { validateObjectExistence = true },
                S3GetUrlOptions {
                    validateObjectExistence = true
                    method = S3AccessMethod.PUT
                },
                S3GetUrlOptions.defaults()
            ).map { client.getUrl(path, it).shouldBeSuccess().data.url }

            // Then: only the first sent a request, one HeadObject of the bucket and key on the regional host, since
            // acceleration is for data requests and URLs (D33); presigning runs no SDK operation; all three URLs are
            // for the acceleration host, signed for the bucket's region
            recorder.operations shouldBe listOf(
                "HeadObject" to HeadObjectRequest {
                    bucket = "my-app-bucket"
                    key = "a.txt"
                }
            )
            engine.requests.map { it.method to it.url.toString() } shouldBe listOf(
                HttpMethod.HEAD to "https://my-app-bucket.s3.us-east-1.amazonaws.com/a.txt"
            )
            urls.map { it.host } shouldBe List(3) { "my-app-bucket.s3-accelerate.amazonaws.com" }
            val credential = "AKIDEXAMPLE%2F20261215%2Fus-east-1%2Fs3%2Faws4_request"
            urls.forEach { it.parameter("X-Amz-Credential") shouldBe credential }

            // and on a client without acceleration, a GET whose own option accelerates also checks on the regional
            // host, while its URL is for the acceleration host
            val plainEngine = CapturingHttpEngine()
            val options = S3GetUrlOptions {
                validateObjectExistence = true
                useAccelerateEndpoint = true
            }
            val url = client(engine = plainEngine).getUrl(path, options).shouldBeSuccess().data.url
            plainEngine.requests.map { it.method to it.url.toString() } shouldBe listOf(
                HttpMethod.HEAD to "https://my-app-bucket.s3.us-east-1.amazonaws.com/a.txt"
            )
            url.host shouldBe "my-app-bucket.s3-accelerate.amazonaws.com"
        }

    @Test
    fun `a missing object is a not-found error, and one the credentials may not read access denied, with no URL`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering the HEAD with a bodiless 404, then with a bodiless 403, for a key that holds an
            // identity ID
            val key = "private/us-east-1:abcd/secret.txt"
            val cases = listOf(
                Triple(
                    404,
                    Expected(
                        AmplifyS3NotFoundException::class,
                        "The object or its bucket does not exist. S3 returned HTTP 404 NotFound.",
                        "Check the path, and the bucket's name and region.",
                        statusCode = 404,
                        s3ErrorCode = "NotFound"
                    ),
                    "AmplifyS3NotFoundException, HTTP 404 NotFound, request REQHDR, cause " +
                        "aws.sdk.kotlin.services.s3.model.NotFound"
                ),
                Triple(
                    403,
                    Expected(
                        AmplifyS3AccessDeniedException::class,
                        "S3 denied access. S3 returned HTTP 403 with no error code.",
                        "Check that the IAM policy of the credentials, and the bucket policy, allow this action on " +
                            "this path. S3 also answers 403 to a read of an object that does not exist when the " +
                            "credentials cannot list the bucket. S3 sent no error code (a HEAD response never has " +
                            "one), so this can also be a wrong device clock or rejected credentials.",
                        statusCode = 403
                    ),
                    "AmplifyS3AccessDeniedException, HTTP 403 with no error code, request REQHDR, cause " +
                        "aws.sdk.kotlin.services.s3.model.S3Exception"
                )
            )

            cases.forEach { (status, expected, described) ->
                val engine = CapturingHttpEngine { s3Response(status) }
                val credentials = CountingCredentials()
                val logger = RecordingLogger()
                val client = client(engine = engine, credentials = credentials, logger = logger)

                // When
                val error = client.getUrl(S3Path.fromString(key), S3GetUrlOptions { validateObjectExistence = true })
                    .shouldBeFailure().error

                // Then: the mapper's error after one request; the credentials were asked once, for the HEAD, so no
                // URL was signed; one debug line, exactly, names the check, and no text holds the key
                withClue(status) {
                    error shouldMatch expected
                    engine.requests.size shouldBe 1
                    credentials.calls shouldBe 1
                    logger.messages shouldBe listOf(
                        LogLevel.Debug to "Could not check that the object exists: $described."
                    )
                    error.shouldNotShow(key)
                }
            }
        }

    @Test
    fun `validateObjectExistence checks the URL's bucket and key, and an identity path asks for its ID once`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose identity ID provider answers "us-east-1:identity-1" and counts its calls
            val engine = CapturingHttpEngine()
            val identityCalls = AtomicInteger()
            val client = client(
                AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                },
                engine
            )
            val options = S3GetUrlOptions {
                bucket = S3Bucket.fromOutputs("archive")
                validateObjectExistence = true
            }

            // When
            val result = client.getUrl(S3Path.fromIdentityId { "private/$it/a.txt" }, options).shouldBeSuccess().data

            // Then: one HEAD of the key with the identity ID on "my-archive" in ap-south-1, signed for ap-south-1; the
            // URL is for the same host and key, signed for ap-south-1; the provider was asked once
            val url = "https://my-archive.s3.ap-south-1.amazonaws.com/private/us-east-1%3Aidentity-1/a.txt"
            engine.requests.map { it.method to it.url.toString() } shouldBe listOf(HttpMethod.HEAD to url)
            engine.requests.single().authorization shouldContain "/ap-south-1/s3/aws4_request"
            result.url.withoutSignature() shouldBe "$url?" + signedQuery("GetObject", region = "ap-south-1")
            result.url.shouldBeSignedFor("GET")
            identityCalls.get() shouldBe 1
        }

    @Test
    fun `the bucket option picks a URL's host and signing region, and acceleration comes from the option or client`() =
        runTest(timeout = 10.seconds) {
            // Given: a client without acceleration, and a second client with useAccelerateEndpoint on
            val plain = client()
            val accelerated = client(AmplifyS3ClientOptions { useAccelerateEndpoint = true })
            val photos = S3Bucket.fromBucketInfo(S3BucketInfo("my-photos", "eu-west-1"))
            val dotted = S3Bucket.fromBucketInfo(S3BucketInfo("my.dotted.bucket", "us-east-1"))
            data class Case(
                val name: String,
                val client: AmplifyS3Client,
                val options: S3GetUrlOptions.Builder.() -> Unit,
                val start: String,
                val region: String
            )
            val cases = listOf(
                Case(
                    "the default bucket",
                    plain,
                    {},
                    "https://my-app-bucket.s3.us-east-1.amazonaws.com/a.txt",
                    "us-east-1"
                ),
                Case(
                    "a fromBucketInfo bucket",
                    plain,
                    { bucket = photos },
                    "https://my-photos.s3.eu-west-1.amazonaws.com/a.txt",
                    "eu-west-1"
                ),
                Case(
                    "a buckets entry",
                    plain,
                    { bucket = S3Bucket.fromOutputs("archive") },
                    "https://my-archive.s3.ap-south-1.amazonaws.com/a.txt",
                    "ap-south-1"
                ),
                Case(
                    "the option's acceleration",
                    plain,
                    { useAccelerateEndpoint = true },
                    "https://my-app-bucket.s3-accelerate.amazonaws.com/a.txt",
                    "us-east-1"
                ),
                Case(
                    "the option's acceleration in another region",
                    plain,
                    {
                        bucket = photos
                        useAccelerateEndpoint = true
                    },
                    "https://my-photos.s3-accelerate.amazonaws.com/a.txt",
                    "eu-west-1"
                ),
                Case(
                    "a dotted bucket, without acceleration",
                    plain,
                    { bucket = dotted },
                    "https://s3.us-east-1.amazonaws.com/my.dotted.bucket/a.txt",
                    "us-east-1"
                ),
                Case(
                    "the client's acceleration",
                    accelerated,
                    {},
                    "https://my-app-bucket.s3-accelerate.amazonaws.com/a.txt",
                    "us-east-1"
                ),
                Case(
                    "the client's acceleration, turned off by the option",
                    accelerated,
                    { useAccelerateEndpoint = false },
                    "https://my-app-bucket.s3.us-east-1.amazonaws.com/a.txt",
                    "us-east-1"
                ),
                // The option lifts the acceleration rule as well as the acceleration host.
                Case(
                    "the client's acceleration, turned off by the option for a dotted bucket",
                    accelerated,
                    {
                        bucket = dotted
                        useAccelerateEndpoint = false
                    },
                    "https://s3.us-east-1.amazonaws.com/my.dotted.bucket/a.txt",
                    "us-east-1"
                )
            )

            val methods = listOf(S3AccessMethod.GET to "GetObject", S3AccessMethod.PUT to "PutObject")

            cases.forEach { case ->
                methods.forEach { (method, operation) ->
                    // When: a GET URL and a PUT URL
                    val options = S3GetUrlOptions {
                        case.options(this)
                        this.method = method
                    }
                    val url = case.client.getUrl(S3Path.fromString("a.txt"), options).shouldBeSuccess().data.url

                    // Then: each for the bucket's regional host, path-style for the dotted name, or the acceleration
                    // host, signed for its method and the bucket's region
                    withClue("${case.name}, $method") {
                        url.withoutSignature() shouldBe "${case.start}?" + signedQuery(operation, region = case.region)
                        url.shouldBeSignedFor(method.name)
                    }
                }
            }
        }

    @Test
    fun `a session token is in the URL as the SDK encodes it, and credentials without one give a URL without it`() =
        runTest(timeout = 10.seconds) {
            // Given: temporary credentials whose session token holds +, / and =, which the SDK escapes, and -, _, .
            // and ~, which it leaves as they are
            val token = "IQoJb3+Jp/Z2l=uX-2_V.j~E=="
            val temporary = AwsCredentialsProvider<AwsCredentials> {
                AwsCredentials.Temporary("ASIAEXAMPLE", "temporary-secret", token, signingTime + 1.hours)
            }
            val client = client(credentials = temporary)

            // When: a GET URL and a PUT URL are presigned
            val urls = listOf(S3AccessMethod.GET, S3AccessMethod.PUT).associateWith { method ->
                client.getUrl(S3Path.fromString("a.txt"), S3GetUrlOptions { this.method = method })
                    .shouldBeSuccess().data.url
            }

            // Then: each has the temporary access key and the token, which decodes to the token, and is signed with
            // the temporary secret; the URL isn't rewritten (D29), so the token is exactly as the SDK encoded it
            val encoded = "IQoJb3%2BJp%2FZ2l%3DuX-2_V.j~E%3D%3D"
            urls.forEach { (method, url) ->
                withClue(method) {
                    val operation = if (method == S3AccessMethod.GET) "GetObject" else "PutObject"
                    url.withoutSignature() shouldBe "https://my-app-bucket.s3.us-east-1.amazonaws.com/a.txt?" +
                        signedQuery(operation, accessKey = "ASIAEXAMPLE", token = encoded)
                    URLDecoder.decode(url.parameter("X-Amz-Security-Token"), "UTF-8") shouldBe token
                    url.shouldBeSignedFor(method.name, "temporary-secret")
                }
            }
            // and static credentials, as in the default test, give a URL with no token
            client().getUrl(S3Path.fromString("a.txt")).shouldBeSuccess().data.url.queryParameters
                .map { it.first }.contains("X-Amz-Security-Token") shouldBe false
        }

    @Test
    fun `a configureClient endpoint's port stays in the URL, and the SDK writes no scheme's default port`() =
        runTest(timeout = 10.seconds) {
            // Given: endpoints set in configureClient: a local server on port 9000, one on 443 over http and one on
            // http's default port 80, all path-style, and S3's own host with https's default port 443
            val cases = listOf(
                Triple("http://localhost:9000", true, "http://localhost:9000/my-app-bucket/a.txt"),
                Triple("http://localhost:443", true, "http://localhost:443/my-app-bucket/a.txt"),
                Triple("http://localhost:80", true, "http://localhost/my-app-bucket/a.txt"),
                Triple(
                    "https://s3.us-east-1.amazonaws.com:443",
                    false,
                    "https://my-app-bucket.s3.us-east-1.amazonaws.com/a.txt"
                )
            )

            cases.forEach { (endpoint, pathStyle, start) ->
                val engine = CapturingHttpEngine()
                val client = client(
                    AmplifyS3ClientOptions {
                        configureClient {
                            endpointUrl = Url.parse(endpoint)
                            forcePathStyle = pathStyle
                        }
                    },
                    engine
                )

                // When: a GET URL and a PUT URL are presigned
                val get = client.getUrl(S3Path.fromString("a.txt")).shouldBeSuccess().data.url
                val put = client.getUrl(S3Path.fromString("a.txt"), S3GetUrlOptions { method = S3AccessMethod.PUT })
                    .shouldBeSuccess().data.url

                // Then: each keeps the port that isn't its scheme's default, as the SDK wrote it, and has none for
                // http on 80 or https on 443; each is signed for the host and port it names, and nothing was sent
                withClue(endpoint) {
                    get.withoutSignature() shouldBe "$start?" + signedQuery("GetObject")
                    put.withoutSignature() shouldBe "$start?" + signedQuery("PutObject")
                    get.shouldBeSignedFor("GET")
                    put.shouldBeSignedFor("PUT")
                    engine.requests.shouldBeEmpty()
                }
            }
        }

    @Test
    fun `a failure of the credentials provider while signing is a credentials error, and nothing is sent`() =
        runTest(timeout = 10.seconds) {
            // Given: a credentials provider that throws
            val thrown = IllegalStateException("The session expired.")
            val engine = CapturingHttpEngine()
            val logger = RecordingLogger()
            val client = client(engine = engine, credentials = AwsCredentialsProvider { throw thrown }, logger = logger)

            // When
            val error = client.getUrl(S3Path.fromString("a.txt")).shouldBeFailure().error

            // Then: a credentials error with what the provider threw as the cause, as it is; nothing sent; one debug
            // line says the URL could not be created
            error shouldMatch Expected(
                AmplifyS3CredentialsException::class,
                "The credentials provider could not provide credentials.",
                "Check the credentials provider passed to AmplifyS3Client; the cause is the error it threw."
            )
            error.cause shouldBeSameInstanceAs thrown
            engine.requests.shouldBeEmpty()
            logger.messages shouldBe listOf(
                LogLevel.Debug to "Could not create the URL: AmplifyS3CredentialsException, cause " +
                    "java.lang.IllegalStateException."
            )
        }

    @Test
    fun `an endpoint rule that refuses the URL is a configuration error, found once the credentials are asked`() =
        runTest(timeout = 10.seconds) {
            // Given: a fromBucketInfo bucket whose region starts with a hyphen, which no DNS label does; and
            // acceleration on a client whose configureClient forces path-style addressing, which the accelerated copy
            // keeps
            val cases = listOf(
                Triple(
                    AmplifyS3ClientOptions.defaults(),
                    S3GetUrlOptions { bucket = S3Bucket.fromBucketInfo(S3BucketInfo("my-photos", "-eu-west-1")) },
                    Expected(
                        AmplifyS3ConfigurationException::class,
                        "No S3 endpoint fits this request: Invalid region: region was not a valid DNS name.",
                        "Check the region, the bucket name and useAccelerateEndpoint, and any endpoint setting made " +
                            "in configureClient."
                    )
                ),
                Triple(
                    AmplifyS3ClientOptions { configureClient { forcePathStyle = true } },
                    S3GetUrlOptions { useAccelerateEndpoint = true },
                    Expected(
                        AmplifyS3ConfigurationException::class,
                        "No S3 endpoint fits this request: Path-style addressing cannot be used with S3 Accelerate.",
                        "Turn off useAccelerateEndpoint for this bucket: S3 Transfer Acceleration cannot be used " +
                            "with path-style addressing or a bucket name that contains a dot."
                    )
                )
            )

            cases.forEach { (clientOptions, options, expected) ->
                val engine = CapturingHttpEngine()
                val credentials = CountingCredentials()
                val client = client(clientOptions, engine, credentials)

                // When
                val error = client.getUrl(S3Path.fromString("a.txt"), options).shouldBeFailure().error

                // Then: the endpoint rules' configuration error, with nothing sent; the SDK's presigner resolves the
                // credentials before the endpoint (Presigner.kt:32-34), unlike its own requests, so they were asked
                withClue(expected.message) {
                    error shouldMatch expected
                    error.cause.shouldBeInstanceOf<RedactedCause>()
                    engine.requests.shouldBeEmpty()
                    credentials.calls shouldBe 1
                }
            }
        }

    @Test
    fun `an endpoint whose URL java's URL class can't hold is a configuration error, which doesn't show the URL`() =
        runTest(timeout = 10.seconds) {
            // Given: a configureClient endpoint with the ws scheme, which the SDK presigns for and java.net.URL has no
            // handler for, and a key that holds an identity ID
            val key = "private/us-east-1:abcd/photo.jpg"
            val engine = CapturingHttpEngine()
            val logger = RecordingLogger()
            val client = client(
                AmplifyS3ClientOptions {
                    configureClient {
                        endpointUrl = Url.parse("ws://localhost:9000")
                        forcePathStyle = true
                    }
                },
                engine,
                logger = logger
            )

            // When
            val error = client.getUrl(S3Path.fromString(key)).shouldBeFailure().error

            // Then: a configuration error, not the network error that java.net.URL's MalformedURLException, an
            // IOException, would map to, with that exception redacted underneath; nothing sent; one debug line; no
            // text holds the key
            error shouldMatch Expected(
                AmplifyS3ConfigurationException::class,
                "The presigned URL can't be made a java.net.URL.",
                "Check any endpoint set in configureClient: a presigned URL needs an http or https endpoint."
            )
            error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.net.MalformedURLException"
            engine.requests.shouldBeEmpty()
            logger.messages shouldBe listOf(
                LogLevel.Debug to "Could not create the URL: AmplifyS3ConfigurationException, cause " +
                    "java.net.MalformedURLException."
            )
            error.shouldNotShow(key)
        }

    @Test
    fun `a cancelled caller gets its CancellationException, not a failure, and signs and sends nothing`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose credentials and identity ID providers count their calls
            val engine = CapturingHttpEngine()
            val credentials = CountingCredentials()
            val identityCalls = AtomicInteger()
            val client = client(
                AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityCalls.incrementAndGet()
                        "us-east-1:identity-1"
                    }
                },
                engine,
                credentials
            )
            val cases = listOf(
                S3Path.fromString("a.txt") to S3GetUrlOptions.defaults(),
                S3Path.fromIdentityId { "private/$it/a.txt" } to S3GetUrlOptions.defaults(),
                S3Path.fromString("a.txt") to S3GetUrlOptions { validateObjectExistence = true }
            )

            // When: each is presigned by a caller cancelled before it calls
            val outcomes = cases.map { (path, options) -> inCancelledCaller { client.getUrl(path, options) } }

            // Then: each caller got a CancellationException rather than a result; nothing was sent, and neither
            // provider was asked
            outcomes.forEach { it.shouldBeInstanceOf<CancellationException>() }
            engine.requests.shouldBeEmpty()
            credentials.calls shouldBe 0
            identityCalls.get() shouldBe 0
        }

    @Test
    fun `a cancel while the HEAD is in flight, or while the credentials are asked for the URL, gives no URL`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose engine holds the HEAD until it is cancelled, and a second client whose credentials
            // provider ignores the cancel and then answers; both count their credentials calls
            val reached = CompletableDeferred<Unit>()
            val heldHead = CapturingHttpEngine {
                reached.complete(Unit)
                awaitCancellation()
            }
            val headCredentials = CountingCredentials()
            val checking = client(engine = heldHead, credentials = headCredentials)
            val gate = CancellationGate()
            val signCalls = AtomicInteger()
            val signEngine = CapturingHttpEngine()
            val signing = client(
                engine = signEngine,
                credentials = AwsCredentialsProvider {
                    signCalls.incrementAndGet()
                    gate.pass()
                    testCredentials.resolve()
                }
            )

            // When: the first presigns a GET with validateObjectExistence and its caller is cancelled while S3 holds
            // the HEAD; the second presigns a GET and its caller is cancelled while its provider is asked
            var duringHead: Any? = null
            val caller = launch {
                duringHead = try {
                    checking.getUrl(S3Path.fromString("a.txt"), S3GetUrlOptions { validateObjectExistence = true })
                } catch (e: CancellationException) {
                    e
                }
            }
            reached.await()
            caller.cancelAndJoin()
            val duringSigning = gate.endWhenCancelled(this) { signing.getUrl(S3Path.fromString("a.txt")) }

            // Then: both callers got a CancellationException and no URL; the first sent its one HEAD, with the
            // credentials asked once to sign it, and the second sent nothing, its provider asked once
            duringHead.shouldBeInstanceOf<CancellationException>()
            duringSigning.shouldBeInstanceOf<CancellationException>()
            heldHead.requests.size shouldBe 1
            headCredentials.calls shouldBe 1
            signEngine.requests.shouldBeEmpty()
            signCalls.get() shouldBe 1
        }

    @Test
    fun `expiresAt and the signature's date are one reading, in whole seconds, taken after the URL's credentials`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose clock moves 7 seconds on each time its credentials are asked, once for the HEAD
            // and once for the URL, and 5 seconds on when S3 answers the HEAD
            val engine = CapturingHttpEngine {
                clock.wall += 5.seconds
                s3Response(200)
            }
            val client = client(
                engine = engine,
                credentials = AwsCredentialsProvider {
                    clock.wall += 7.seconds
                    testCredentials.resolve()
                }
            )

            // When
            val result = client.getUrl(S3Path.fromString("a.txt"), S3GetUrlOptions { validateObjectExistence = true })
                .shouldBeSuccess().data

            // Then: both count from 19 seconds after the start, in whole seconds, once the URL's credentials are in, so
            // a slow provider doesn't shorten the URL; the wall clock was read once
            result.url.parameter("X-Amz-Date") shouldBe "20261215T100019Z"
            result.expiresAt shouldBe signedAt + 19.seconds + 900.seconds
            clock.wall shouldBe signingTime + 19.seconds
            clock.wallReads.get() shouldBe 1
        }
}
