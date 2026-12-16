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

import aws.sdk.kotlin.services.s3.model.DeleteObjectRequest
import aws.sdk.kotlin.services.s3.model.DeleteObjectResponse
import aws.smithy.kotlin.runtime.http.HttpMethod
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import com.amplifyframework.annotations.ExperimentalAmplifyApi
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
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.util.concurrent.atomic.AtomicInteger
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

/** remove through a real SDK client whose HTTP engine records each request and answers it; needs Robolectric. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class RemoveTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    // The default bucket in us-east-1, with a buckets entry in eu-west-1.
    private val configuration = AmplifyS3ClientConfiguration(
        region = "us-east-1",
        bucket = "my-app-bucket",
        buckets = mapOf("archive" to S3BucketInfo("my-archive", "eu-west-1"))
    )

    // A delete's 403 suggestion, without the sentence about a missing object that a read's has.
    private val deleteDenied = "Check that the IAM policy of the credentials, and the bucket policy, allow " +
        "s3:DeleteObject on this path. A missing object is not the cause: S3 answers an allowed delete of one with " +
        "success."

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

    // S3's answer to a DELETE, the same for a key it removed and for one that never existed, with [headers].
    private fun deleted(headers: Map<String, String> = emptyMap()): HttpResponse = s3Response(204, headers = headers)

    @Test
    fun `remove sends one DeleteObject with only the bucket and the key, as given, and no HEAD first`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, and whose DeleteObject output is replaced by one with
            // no field set
            val engine = CapturingHttpEngine { deleted() }
            val recorder = OperationRecorder(output = DeleteObjectResponse { })
            val client = testClient(
                options = AmplifyS3ClientOptions { configureClient { interceptors += recorder } },
                engine = engine
            )

            // When
            val item = client.remove(S3Path.fromString("photos/a b.jpg")).shouldBeSuccess().data

            // Then: one DeleteObject whose input is the default bucket and the key, every other field unset, so no
            // version ID, and no other operation, so whether the object exists is left to S3; it is sent as a DELETE
            // of the key, its "/" kept and its space percent-encoded, with the SDK's x-id query and no other, signed
            // for us-east-1; the item has the key as given as its path, and no other value
            recorder.operations shouldBe listOf(
                "DeleteObject" to DeleteObjectRequest {
                    bucket = "my-app-bucket"
                    key = "photos/a b.jpg"
                }
            )
            engine.requests.map { it.method to it.url.toString() } shouldBe listOf(
                HttpMethod.DELETE to
                    "https://my-app-bucket.s3.us-east-1.amazonaws.com/photos/a%20b.jpg?x-id=DeleteObject"
            )
            engine.requests.single().authorization shouldContain "/us-east-1/s3/aws4_request"
            item shouldBe S3Item("photos/a b.jpg")
        }

    @Test
    fun `the item's version ID is the delete marker's as S3 sends it, the word null if suspended, none unversioned`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering the DELETE with 204 as a versioned bucket does, with its delete marker's version ID
            // and headers the item has no field for; as a bucket whose versioning is suspended does, with the version
            // ID "null"; and as a bucket without versioning does, with neither
            val versionId = "3HL4kqtJlcpXroDTDmJ+rmSpXd3dIbrHY+MTRCxf3vjVBH40Nr8X8gdRQBpUMLUo"
            val cases = listOf(
                mapOf(
                    "x-amz-version-id" to versionId,
                    "x-amz-delete-marker" to "true",
                    "x-amz-request-charged" to "requester"
                ) to S3Item("a.txt", versionId = versionId),
                mapOf("x-amz-version-id" to "null", "x-amz-delete-marker" to "true") to
                    S3Item("a.txt", versionId = "null"),
                emptyMap<String, String>() to S3Item("a.txt")
            )

            cases.forEach { (headers, expected) ->
                val logger = RecordingLogger()
                val client = testClient(engine = CapturingHttpEngine { deleted(headers) }, logger = logger)

                // When
                val item = client.remove(S3Path.fromString("a.txt")).shouldBeSuccess().data

                // Then: the key and the version ID verbatim, the suspended bucket's the four-letter string rather than
                // null; nothing else, since S3 says nothing else about the object; and a success logs nothing
                withClue(headers) {
                    item shouldBe expected
                    logger.messages.shouldBeEmpty()
                }
            }
        }

    @Test
    fun `no header of S3's 204 can fail the call, so S3's answer that it removed the object comes back as the item`() =
        runTest(timeout = 10.seconds) {
            // Given: a server other than S3 answering the DELETE with a 204 whose x-amz-delete-marker isn't a boolean
            // and whose x-amz-request-charged is a value S3 never sends
            val engine = CapturingHttpEngine {
                deleted(mapOf("x-amz-delete-marker" to "maybe", "x-amz-request-charged" to "everyone"))
            }

            // When
            val result = testClient(engine = engine).remove(S3Path.fromString("a.txt"))

            // Then: the SDK's DeleteObject deserializer reads the two with toBoolean() and fromValue, which take any
            // value, and the version ID as it is, so the call succeeds with the key, unlike a HEAD's unparseable header
            result.shouldBeSuccess().data shouldBe S3Item("a.txt")
        }

    @Test
    fun `the bucket option picks the bucket the request names and the region it goes to, never accelerated`() =
        runTest(timeout = 10.seconds) {
            // Given: a client with useAccelerateEndpoint on, whose default bucket is in us-east-1, with "archive" in
            // eu-west-1
            val engine = CapturingHttpEngine { deleted() }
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

            // When: remove deletes one key in each bucket
            cases.forEach { (bucket, _) ->
                client.remove(S3Path.fromString("a.txt"), S3RemoveOptions { this.bucket = bucket }).shouldBeSuccess()
            }

            // Then: each DELETE goes to its bucket's regional host, not the accelerate endpoint, signed for its region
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
    fun `a dotted bucket is removed from with acceleration on, since the DELETE skips the acceleration check`() =
        runTest(timeout = 10.seconds) {
            // Given: a client with useAccelerateEndpoint on whose default bucket has a dot, which an accelerated
            // request refuses
            val engine = CapturingHttpEngine { deleted() }
            val client = testClient(
                configuration.copy(bucket = "my.app.bucket"),
                options = AmplifyS3ClientOptions { useAccelerateEndpoint = true },
                engine = engine
            )

            // When
            val item = client.remove(S3Path.fromString("a.txt")).shouldBeSuccess().data

            // Then: the DELETE goes path-style to the regional host, as an unaccelerated request does
            engine.requests.map { it.url.toString() } shouldBe listOf(
                "https://s3.us-east-1.amazonaws.com/my.app.bucket/a.txt?x-id=DeleteObject"
            )
            item shouldBe S3Item("a.txt")
        }

    @Test
    fun `an object the credentials may not remove is access denied with a delete's suggestion, and no key shows`() =
        runTest(timeout = 10.seconds) {
            // Given: a key that holds an identity ID, and S3 answering the DELETE with 403 AccessDenied, whose message
            // names the key's ARN; then a server that answers it with a bodiless 403
            val key = "private/us-east-1:abcd/secret.txt"
            val message = "User: arn:aws:sts::123456789012:assumed-role/unauthRole/CognitoIdentityCredentials is " +
                "not authorized to perform: s3:DeleteObject on resource: \"arn:aws:s3:::my-app-bucket/$key\""
            val cases = listOf(
                Triple(
                    s3Response(403, s3ErrorXml("AccessDenied", message)),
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
                )
            )

            cases.forEach { (answer, expected, described) ->
                val engine = CapturingHttpEngine { answer }
                val logger = RecordingLogger()
                val client = testClient(engine = engine, logger = logger)

                // When
                val error = client.remove(S3Path.fromString(key)).shouldBeFailure().error

                // Then: access denied with status and code, its suggestion a delete's, without the sentence about a
                // missing object, and with no code the clock and credentials sentence too; after one request, which
                // the SDK doesn't retry; one debug line, exactly, and no text or log line holds the key
                withClue(described) {
                    error shouldMatch expected
                    error.cause.shouldBeInstanceOf<RedactedCause>()
                    engine.requests.size shouldBe 1
                    logger.messages shouldBe listOf(
                        LogLevel.Debug to "Could not remove the object: $described, cause " +
                            "aws.sdk.kotlin.services.s3.model.S3Exception."
                    )
                    error.shouldNotShow(key)
                }
            }
        }

    @Test
    fun `a missing bucket is a not-found error, and neither the error nor the log holds the key`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 answering the DELETE with 404 NoSuchBucket, whose message holds the key, which holds an
            // identity ID
            val key = "private/us-east-1:abcd/secret.txt"
            val engine = CapturingHttpEngine {
                s3Response(404, s3ErrorXml("NoSuchBucket", "The specified bucket does not exist, so $key stays"))
            }
            val logger = RecordingLogger()
            val client = testClient(engine = engine, logger = logger)

            // When
            val error = client.remove(S3Path.fromString(key)).shouldBeFailure().error

            // Then: not found, saying the bucket doesn't exist, with status and code, after one request; DeleteObject
            // has no modeled errors, so the SDK's S3Exception is underneath; one debug line, and no text or log line
            // holds the key
            error shouldMatch Expected(
                AmplifyS3NotFoundException::class,
                "The bucket does not exist. S3 returned HTTP 404 NoSuchBucket.",
                "Check the bucket's name and region in AmplifyS3ClientConfiguration, or in the S3Bucket passed in " +
                    "the options.",
                statusCode = 404,
                s3ErrorCode = "NoSuchBucket"
            )
            engine.requests.size shouldBe 1
            logger.messages shouldBe listOf(
                LogLevel.Debug to "Could not remove the object: AmplifyS3NotFoundException, HTTP 404 NoSuchBucket, " +
                    "request REQXML, cause aws.sdk.kotlin.services.s3.model.S3Exception."
            )
            error.shouldNotShow(key)
        }

    @Test
    fun `a bucket, path or region the client can't use sends nothing and resolves no credentials, bucket first`() =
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
            data class Case(
                val name: String,
                val path: S3Path,
                val bucket: S3Bucket?,
                val provider: IdentityIdProvider?,
                val expected: Expected
            )
            val cases = listOf(
                Case(
                    "an empty path",
                    S3Path.fromString(""),
                    null,
                    counting,
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path is empty.",
                        "Pass the object's key, such as \"public/photo.jpg\"."
                    )
                ),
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
                    "a path with a \"..\" segment, which the HTTP client would resolve",
                    S3Path.fromString("photos/../a.txt"),
                    null,
                    counting,
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path has a \"..\" segment.",
                        "Remove the \".\" and \"..\" segments from the path: this client refuses them in every key, " +
                            "since the HTTP client would resolve them in a URL's path."
                    )
                ),
                Case(
                    "a path with an unpaired surrogate, which the SDK would send as the key \"photo?.jpg\"",
                    S3Path.fromString("photo\uD800.jpg"),
                    null,
                    counting,
                    Expected(
                        AmplifyS3ValidationException::class,
                        "The path has an unpaired UTF-16 surrogate, which UTF-8 can't encode.",
                        "Remove the unpaired surrogate, which cutting a string inside an emoji can leave: the SDK " +
                            "would send it as \"?\", so the request would name another key."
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
                ),
                // It passes the client's region charset, but no DNS label starts with a hyphen.
                Case(
                    "a fromBucketInfo region the SDK's endpoint rules refuse",
                    S3Path.fromString("a.txt"),
                    S3Bucket.fromBucketInfo(S3BucketInfo("my-photos", "-eu-west-1")),
                    counting,
                    Expected(
                        AmplifyS3ConfigurationException::class,
                        "No S3 endpoint fits this request: Invalid region: region was not a valid DNS name.",
                        "Check the region, the bucket name and useAccelerateEndpoint, and any endpoint setting made " +
                            "in configureClient."
                    )
                )
            )

            cases.forEach { case ->
                val engine = CapturingHttpEngine { deleted() }
                val credentials = CountingCredentials()
                val client = testClient(
                    configuration,
                    options = AmplifyS3ClientOptions { identityIdProvider = case.provider },
                    engine = engine,
                    credentials = credentials
                )

                // When
                val error = client.remove(case.path, S3RemoveOptions { bucket = case.bucket }).shouldBeFailure().error

                // Then: the resolvers' error, or for the region the endpoint rules', which S3's auth scheme provider
                // resolves before the SDK asks for credentials; nothing sent and no credentials asked for
                withClue(case.name) {
                    error shouldMatch case.expected
                    engine.requests.shouldBeEmpty()
                    credentials.calls shouldBe 0
                }
            }

            // and the counting provider was never asked: the bucket fails before the path is resolved, and a string
            // path never asks; what the throwing provider threw is the credentials error's cause, as it is
            identityCalls.get() shouldBe 0
            val providerFailure = testClient(options = AmplifyS3ClientOptions { identityIdProvider = throwing })
                .remove(identityPath).shouldBeFailure().error
            providerFailure.cause shouldBeSameInstanceAs thrown
        }

    @Test
    fun `an identity path asks the identity ID provider once per call, and the item's path is the key it built`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose SDK operations are recorded, and whose identity ID provider counts its calls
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
                engine = CapturingHttpEngine { deleted() }
            )
            val path = S3Path.fromIdentityId { "private/$it/photo.jpg" }

            // When: remove deletes the path twice
            val first = client.remove(path).shouldBeSuccess().data
            val second = client.remove(path).shouldBeSuccess().data

            // Then: both DeleteObjects name the key with the identity ID, both items have it as their path, and the
            // provider was asked once per call
            val key = "private/us-east-1:identity-1/photo.jpg"
            recorder.operations.map { (it.second as DeleteObjectRequest).key } shouldBe listOf(key, key)
            first shouldBe S3Item(key)
            second shouldBe first
            identityCalls.get() shouldBe 2
        }

    @Test
    fun `a cancelled caller gets its CancellationException, not the item, even when S3 removed the object anyway`() =
        runTest(timeout = 10.seconds) {
            // Given: a client whose credentials and identity ID providers count their calls, and whose engine holds
            // the first request it gets until it is cancelled, and the next at a gate that ignores cancellation, then
            // answers that S3 removed the object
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
                deleted(mapOf("x-amz-version-id" to "version-2"))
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

            // When: each path is removed by a caller cancelled before it calls; then one by a caller cancelled while
            // S3 holds its DELETE; then one by a caller cancelled before S3 answers that it removed the object
            val before = paths.map { path -> inCancelledCaller { client.remove(path) } }
            var during: Any? = null
            val caller = launch {
                during = try {
                    client.remove(S3Path.fromString("a.txt"))
                } catch (e: CancellationException) {
                    e
                }
            }
            reached.await()
            caller.cancelAndJoin()
            val answered = gate.endWhenCancelled(this) { client.remove(S3Path.fromString("a.txt")) }

            // Then: each caller got a CancellationException rather than a result, the last too, though S3 removed the
            // object, unlike Swift's, which returns the item; the first two sent nothing and asked neither provider,
            // and the others sent one request each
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
            // Given: a client whose engine holds the DELETE at a gate that ignores cancellation, then answers that S3
            // removed the object, with the delete marker's version ID
            val gate = CancellationGate()
            val engine = CapturingHttpEngine {
                gate.pass()
                deleted(mapOf("x-amz-version-id" to "version-2"))
            }
            val client = testClient(engine = engine)
            var outcome: Result<S3Item, AmplifyS3Exception>? = null

            // When: a caller removes the key inside withContext(NonCancellable) and is cancelled before S3 answers
            val thrown = gate.endWhenCancelled(this) {
                outcome = withContext(NonCancellable) { client.remove(S3Path.fromString("a.txt")) }
            }

            // Then: the call wasn't cancelled with its caller, so it returned the item, with the version ID, and threw
            // nothing, after one request
            thrown.shouldBeNull()
            outcome.shouldBeInstanceOf<Result.Success<S3Item>>().data shouldBe S3Item("a.txt", versionId = "version-2")
            engine.requests.size shouldBe 1
        }
}
