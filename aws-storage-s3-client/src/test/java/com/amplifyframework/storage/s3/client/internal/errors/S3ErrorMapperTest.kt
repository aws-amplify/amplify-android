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
package com.amplifyframework.storage.s3.client.internal.errors

import aws.sdk.kotlin.runtime.ConfigurationException
import aws.sdk.kotlin.services.s3.model.InvalidObjectState
import aws.sdk.kotlin.services.s3.model.NoSuchBucket
import aws.sdk.kotlin.services.s3.model.NoSuchKey
import aws.sdk.kotlin.services.s3.model.NoSuchUpload
import aws.sdk.kotlin.services.s3.model.NotFound
import aws.sdk.kotlin.services.s3.model.S3Exception
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProvider
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProviderChain
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProviderException
import aws.smithy.kotlin.runtime.client.endpoints.EndpointProviderException
import aws.smithy.kotlin.runtime.collections.Attributes
import aws.smithy.kotlin.runtime.http.Headers
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpErrorCode
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngineClosedException
import aws.smithy.kotlin.runtime.http.operation.AttemptTimeoutException
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.identity.IdentityProviderException
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.io.source
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.storage.s3.client.AmplifyS3AccessDeniedException
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3NotFoundException
import com.amplifyframework.storage.s3.client.AmplifyS3ServiceException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.internal.transport.CompletedWithoutETagException
import com.amplifyframework.storage.s3.client.internal.transport.TransportErrors
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.DeviceFailures
import com.amplifyframework.storage.s3.client.support.PeerFailures
import com.amplifyframework.storage.s3.client.support.S3Call
import com.amplifyframework.storage.s3.client.support.asThrown
import com.amplifyframework.storage.s3.client.support.measuredBodyFailures
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.testClient
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.File
import java.io.FileNotFoundException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.NoSuchFileException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * How the mapper classifies what real SDK calls throw, through a capturing engine: S3's responses, failures without
 * one, endpoint rules and credentials. Each SDK error is the SDK's own, from the response the engine gives it.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class S3ErrorMapperTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val accessDenied = "Check that the IAM policy of the credentials, and the bucket policy, allow this " +
        "action on this path. S3 also answers 403 to a read of an object that does not exist when the credentials " +
        "cannot list the bucket."
    private val deleteDenied = "Check that the IAM policy of the credentials, and the bucket policy, allow " +
        "s3:DeleteObject on this path. A missing object is not the cause: S3 answers an allowed delete of one with " +
        "success."
    private val noCode = " S3 sent no error code (a HEAD response never has one), so this can also be a wrong device " +
        "clock or rejected credentials."
    private val rejectedCredentials = "Check that the credentials provider returns current, valid credentials and " +
        "that the device clock is correct, then retry the operation."
    private val retryLater = "This is usually temporary. Retry the operation later."
    private val setRegion =
        "Set the bucket's region in AmplifyS3ClientConfiguration, or in the S3Bucket passed in the options."
    private val checkNetwork = "Check the network connection, then retry the operation."
    private val checkEndpoint = "Check the region, the bucket name and useAccelerateEndpoint, and any endpoint " +
        "setting made in configureClient."
    private val checkWithCode =
        "The message has S3's status and error code: check the request against them before retrying."
    private val checkStatus = "The message has S3's status: check the request against it before retrying."

    /** What a mapped error should be. */
    private data class Expected(
        val type: KClass<out AmplifyS3Exception>,
        val message: String,
        val suggestion: String,
        val statusCode: Int? = null,
        val s3ErrorCode: String? = null
    )

    private fun notFound(message: String, suggestion: String, status: Int, code: String?) =
        Expected(AmplifyS3NotFoundException::class, message, suggestion, status, code)

    private fun accessDenied(message: String, suggestion: String, status: Int, code: String?) =
        Expected(AmplifyS3AccessDeniedException::class, message, suggestion, status, code)

    private fun service(message: String, suggestion: String, status: Int, code: String?) =
        Expected(AmplifyS3ServiceException::class, message, suggestion, status, code)

    private fun unknown(message: String, suggestion: String) =
        Expected(AmplifyS3UnknownException::class, message, suggestion)

    /** A client whose engine gives each request [answer], and the SDK client for its default region. */
    private class Fixture(options: AmplifyS3ClientOptions = AmplifyS3ClientOptions.defaults()) {
        @Volatile
        var answer: suspend (HttpRequest) -> HttpResponse = { s3Response(200) }
        val engine = CapturingHttpEngine { answer(it) }
        val client = testClient(engine = engine, options = options)
        val own = client.core.context.clients.client("us-east-1", accelerate = false)

        /** What [call] fails with, through perform, when S3 answers with [response]. */
        suspend fun failure(call: S3Call, response: HttpResponse): AmplifyS3Exception {
            answer = { response }
            return failure { call.send(own) }
        }

        /** What [body] fails with, through perform. */
        suspend fun failure(body: suspend () -> Unit): AmplifyS3Exception =
            shouldThrow<AmplifyS3Exception> { client.core.perform(S3Action.GET_PROPERTIES) { body() } }
    }

    // An error that is its own cause, as in a cycle; reading its cause too often fails the test at once.
    private class Looping : IllegalStateException("looping") {
        private var reads = 0
        override val cause: Throwable
            get() = if (++reads > 1_000) throw AssertionError("the cause was read $reads times") else this
    }

    private fun AmplifyS3Exception.shouldMatch(expected: Expected) = withClue(expected.message) {
        this::class shouldBe expected.type
        message shouldBe expected.message
        recoverySuggestion shouldBe expected.suggestion
        statusCode shouldBe expected.statusCode
        s3ErrorCode shouldBe expected.s3ErrorCode
        cause.shouldBeInstanceOf<RedactedCause>()
    }

    @Test
    fun `S3's not-found responses are not-found errors that say what is missing`() = runTest(timeout = 60.seconds) {
        // Given: a GetObject answered NoSuchKey, a bodiless HeadObject 404, a ListObjectsV2 answered NoSuchBucket and
        // an AbortMultipartUpload answered NoSuchUpload
        val fixture = Fixture()

        // When
        val noSuchKey = fixture.failure(S3Call.GET, s3Response(404, s3ErrorXml("NoSuchKey", "The key does not exist.")))
        val bodiless = fixture.failure(S3Call.HEAD, s3Response(404))
        val noSuchBucket =
            fixture.failure(S3Call.LIST, s3Response(404, s3ErrorXml("NoSuchBucket", "The bucket does not exist")))
        val noSuchUpload =
            fixture.failure(S3Call.ABORT, s3Response(404, s3ErrorXml("NoSuchUpload", "The upload does not exist.")))

        // Then: each names what is missing, with S3's status and code, the SDK's own exception underneath
        noSuchKey.shouldMatch(
            notFound(
                "The object does not exist. S3 returned HTTP 404 NoSuchKey.",
                "Check the path, and that the object was uploaded to this bucket.",
                404,
                "NoSuchKey"
            )
        )
        bodiless.shouldMatch(
            notFound(
                "The object or its bucket does not exist. S3 returned HTTP 404 NotFound.",
                "Check the path, and the bucket's name and region.",
                404,
                "NotFound"
            )
        )
        noSuchBucket.shouldMatch(
            notFound(
                "The bucket does not exist. S3 returned HTTP 404 NoSuchBucket.",
                "Check the bucket's name and region in AmplifyS3ClientConfiguration, or in the S3Bucket passed in " +
                    "the options.",
                404,
                "NoSuchBucket"
            )
        )
        noSuchUpload.shouldMatch(
            notFound(
                "The multipart upload no longer exists. S3 returned HTTP 404 NoSuchUpload.",
                "Start the upload again.",
                404,
                "NoSuchUpload"
            )
        )
        listOf(noSuchKey, bodiless, noSuchBucket, noSuchUpload).map { (it.cause as RedactedCause).className } shouldBe
            listOf(NoSuchKey::class, NotFound::class, NoSuchBucket::class, NoSuchUpload::class).map { it.java.name }
    }

    @Test
    fun `S3's refusals are access-denied errors, by a code that rejects the credentials or by the status`() =
        runTest(timeout = 60.seconds) {
            // Given: S3 refusing with each code that rejects the credentials, a malformed authorization header that
            // doesn't blame the region, a 403 AccessDenied, and a bodiless HEAD 403 and 401
            val fixture = Fixture()
            fun rejected(status: Int, code: String) = accessDenied(
                "S3 did not accept the request's credentials. S3 returned HTTP $status $code.",
                rejectedCredentials,
                status,
                code
            )
            val cases = listOf(
                Pair(S3Call.GET, s3Response(400, s3ErrorXml("ExpiredToken", "The token has expired."))) to
                    rejected(400, "ExpiredToken"),
                Pair(S3Call.GET, s3Response(400, s3ErrorXml("InvalidToken", "The token is malformed."))) to
                    rejected(400, "InvalidToken"),
                Pair(S3Call.GET, s3Response(400, s3ErrorXml("TokenRefreshRequired", "Refresh the token."))) to
                    rejected(400, "TokenRefreshRequired"),
                Pair(S3Call.GET, s3Response(403, s3ErrorXml("InvalidAccessKeyId", "No such key ID."))) to
                    rejected(403, "InvalidAccessKeyId"),
                Pair(S3Call.GET, s3Response(403, s3ErrorXml("SignatureDoesNotMatch", "No match."))) to
                    rejected(403, "SignatureDoesNotMatch"),
                Pair(S3Call.GET, s3Response(403, s3ErrorXml("InvalidSecurity", "Not valid."))) to
                    rejected(403, "InvalidSecurity"),
                Pair(S3Call.GET, s3Response(403, s3ErrorXml("RequestTimeTooSkewed", "Too large."))) to
                    rejected(403, "RequestTimeTooSkewed"),
                Pair(
                    S3Call.GET,
                    s3Response(
                        400,
                        s3ErrorXml("AuthorizationHeaderMalformed", "A non-empty Access Key must be provided")
                    )
                ) to rejected(400, "AuthorizationHeaderMalformed"),
                Pair(
                    S3Call.GET,
                    s3Response(
                        400,
                        s3ErrorXml(
                            "AuthorizationHeaderMalformed",
                            "The authorization header is malformed; the Credential is mal-formed; expecting " +
                                "&quot;&lt;YOUR-AKID&gt;/YYYYMMDD/REGION/SERVICE/aws4_request&quot;."
                        )
                    )
                ) to rejected(400, "AuthorizationHeaderMalformed"),
                Pair(S3Call.GET, s3Response(403, s3ErrorXml("AccessDenied", "Access Denied"))) to accessDenied(
                    "S3 denied access. S3 returned HTTP 403 AccessDenied.",
                    accessDenied,
                    403,
                    "AccessDenied"
                ),
                Pair(S3Call.HEAD, s3Response(403)) to accessDenied(
                    "S3 denied access. S3 returned HTTP 403 with no error code.",
                    "$accessDenied$noCode",
                    403,
                    null
                ),
                Pair(S3Call.HEAD, s3Response(401)) to accessDenied(
                    "The request was not authenticated. S3 returned HTTP 401 with no error code.",
                    "Check the credentials provider, and any endpoint set in configureClient.",
                    401,
                    null
                )
            ).map { (request, expected) -> Triple(request.first, request.second, expected) }

            // When / Then
            cases.forEach { (call, response, expected) -> fixture.failure(call, response).shouldMatch(expected) }
        }

    @Test
    fun `a 403 gets a delete's suggestion for both remove actions, and the read sentence for every other`() =
        runTest(timeout = 60.seconds) {
            // Given: the SDK's errors for a DeleteObject answered with 403 AccessDenied in S3's XML, and with a bodiless
            // 403, and the suggestion each action's 403 should get
            val fixture = Fixture()
            fixture.answer = { s3Response(403, s3ErrorXml("AccessDenied", "Access Denied")) }
            val coded = shouldThrow<S3Exception> { S3Call.DELETE.send(fixture.own) }.asThrown() as Exception
            fixture.answer = { s3Response(403) }
            val bodiless = shouldThrow<S3Exception> { S3Call.DELETE.send(fixture.own) }.asThrown() as Exception
            val suggestions = mapOf(
                S3Action.GET_PROPERTIES to accessDenied,
                S3Action.CHECK_EXISTENCE to accessDenied,
                S3Action.CREATE_URL to accessDenied,
                S3Action.LIST to accessDenied,
                S3Action.REMOVE to deleteDenied,
                S3Action.REMOVE_MANY to deleteDenied,
                S3Action.COPY to accessDenied,
                S3Action.UPLOAD to accessDenied,
                S3Action.UPLOAD_DATA to accessDenied,
                S3Action.DOWNLOAD to accessDenied,
                S3Action.CREATE_MULTIPART to accessDenied,
                S3Action.COMPLETE_MULTIPART to accessDenied,
                S3Action.ABORT_MULTIPART to accessDenied,
                S3Action.LIST_PARTS to accessDenied,
                S3Action.HEAD_UPLOADED to accessDenied
            )

            // When / Then: every action is listed, so a new one has to pick its text; each maps both errors to access
            // denied with its suggestion, a delete's without the missing-object sentence a read's has, and without a
            // code both add the same sentence
            suggestions.keys shouldBe S3Action.entries.toSet()
            suggestions.forEach { (action, suggestion) ->
                withClue(action) {
                    S3ErrorMapper.map(coded, action).shouldMatch(
                        accessDenied(
                            "S3 denied access. S3 returned HTTP 403 AccessDenied.",
                            suggestion,
                            403,
                            "AccessDenied"
                        )
                    )
                    S3ErrorMapper.map(bodiless, action).shouldMatch(
                        accessDenied(
                            "S3 denied access. S3 returned HTTP 403 with no error code.",
                            suggestion + noCode,
                            403,
                            null
                        )
                    )
                }
            }
        }

    @Test
    fun `S3's other responses are service errors that say whether to retry, set the region or restore`() =
        runTest(timeout = 60.seconds) {
            // Given: S3 answering with the transient codes and statuses, a redirect, the region mismatches, the
            // presigned-parameter error, archived objects, a 412 with and without a body (only a resumed download sends
            // a precondition, so S3's coded one says the object changed), acceleration that is off, a copy source over
            // 5 GiB, a 416 with and without a code, other codes, and a CopyObject 200 whose body is S3's error, which
            // the SDK reports as 500
            val fixture = Fixture()
            val region = mapOf("x-amz-bucket-region" to "eu-west-1")
            val archived = "Restore the archived object, then try again."
            val invalidRange = "Check bytesRange against the object's size: a range must start at or before the " +
                "object's last byte, so an empty object has none; pass no bytesRange to download a whole object."
            val cases = listOf(
                Triple(
                    S3Call.GET,
                    s3Response(503, s3ErrorXml("SlowDown", "Reduce your request rate.")),
                    service(
                        "S3 could not complete the request. S3 returned HTTP 503 SlowDown.",
                        retryLater,
                        503,
                        "SlowDown"
                    )
                ),
                Triple(
                    S3Call.GET,
                    s3Response(500, s3ErrorXml("InternalError", "Internal error.")),
                    service(
                        "S3 could not complete the request. S3 returned HTTP 500 InternalError.",
                        retryLater,
                        500,
                        "InternalError"
                    )
                ),
                Triple(
                    S3Call.COPY,
                    s3Response(200, s3ErrorXml("InternalError", "Internal error.")),
                    service(
                        "S3 could not complete the request. S3 returned HTTP 500 InternalError.",
                        retryLater,
                        500,
                        "InternalError"
                    )
                ),
                Triple(
                    S3Call.GET,
                    s3Response(400, s3ErrorXml("RequestTimeout", "Your socket timed out.")),
                    service(
                        "S3 could not complete the request. S3 returned HTTP 400 RequestTimeout.",
                        retryLater,
                        400,
                        "RequestTimeout"
                    )
                ),
                Triple(
                    S3Call.GET,
                    s3Response(409, s3ErrorXml("OperationAborted", "Try again.")),
                    service(
                        "S3 could not complete the request. S3 returned HTTP 409 OperationAborted.",
                        retryLater,
                        409,
                        "OperationAborted"
                    )
                ),
                Triple(
                    S3Call.HEAD,
                    s3Response(408),
                    service(
                        "S3 could not complete the request. S3 returned HTTP 408 with no error code.",
                        retryLater,
                        408,
                        null
                    )
                ),
                Triple(
                    S3Call.HEAD,
                    s3Response(429),
                    service(
                        "S3 could not complete the request. S3 returned HTTP 429 with no error code.",
                        retryLater,
                        429,
                        null
                    )
                ),
                Triple(
                    S3Call.HEAD,
                    s3Response(503),
                    service(
                        "S3 could not complete the request. S3 returned HTTP 503 with no error code.",
                        retryLater,
                        503,
                        null
                    )
                ),
                *listOf(500, 502, 504).map { status ->
                    Triple(
                        S3Call.HEAD,
                        s3Response(status),
                        service(
                            "S3 could not complete the request. S3 returned HTTP $status with no error code.",
                            retryLater,
                            status,
                            null
                        )
                    )
                }.toTypedArray(),
                Triple(
                    S3Call.GET,
                    s3Response(301, s3ErrorXml("PermanentRedirect", "Use the endpoint."), region),
                    service(
                        "S3 redirected the request, which the client does not follow. S3 returned HTTP 301 " +
                            "PermanentRedirect. The bucket is in eu-west-1.",
                        setRegion,
                        301,
                        "PermanentRedirect"
                    )
                ),
                Triple(
                    S3Call.HEAD,
                    s3Response(301, headers = region),
                    service(
                        "S3 redirected the request, which the client does not follow. S3 returned HTTP 301 with no " +
                            "error code. The bucket is in eu-west-1.",
                        setRegion,
                        301,
                        null
                    )
                ),
                Triple(
                    S3Call.GET,
                    s3Response(
                        400,
                        s3ErrorXml(
                            "AuthorizationHeaderMalformed",
                            "The authorization header is malformed; the region 'us-east-1' is wrong; expecting " +
                                "'eu-west-1'",
                            region = "eu-west-1"
                        ),
                        region
                    ),
                    service(
                        "The request was signed for another region than the bucket's. S3 returned HTTP 400 " +
                            "AuthorizationHeaderMalformed. The bucket is in eu-west-1.",
                        setRegion,
                        400,
                        "AuthorizationHeaderMalformed"
                    )
                ),
                Triple(
                    S3Call.GET,
                    s3Response(400, s3ErrorXml("IllegalLocationConstraintException", "Incompatible."), region),
                    service(
                        "The request was sent to another region than the bucket's. S3 returned HTTP 400 " +
                            "IllegalLocationConstraintException. The bucket is in eu-west-1.",
                        setRegion,
                        400,
                        "IllegalLocationConstraintException"
                    )
                ),
                Triple(
                    S3Call.GET,
                    s3Response(
                        400,
                        s3ErrorXml(
                            "AuthorizationQueryParametersError",
                            "Error parsing the X-Amz-Credential parameter; the region 'us-east-1' is wrong; " +
                                "expecting 'eu-west-1'"
                        )
                    ),
                    service(
                        "The request was signed for another region than the bucket's. S3 returned HTTP 400 " +
                            "AuthorizationQueryParametersError.",
                        setRegion,
                        400,
                        "AuthorizationQueryParametersError"
                    )
                ),
                Triple(
                    S3Call.GET,
                    s3Response(
                        400,
                        s3ErrorXml("AuthorizationQueryParametersError", "X-Amz-Expires must be less than a week")
                    ),
                    service(
                        "S3 refused the presigned request's parameters. S3 returned HTTP 400 " +
                            "AuthorizationQueryParametersError.",
                        "Check any endpoint set in configureClient, and that the credentials provider returns a " +
                            "valid access key ID. If both are right, this is a bug in AmplifyS3Client: report it " +
                            "with the stack trace, which has S3's request ID.",
                        400,
                        "AuthorizationQueryParametersError"
                    )
                ),
                Triple(
                    S3Call.GET,
                    s3Response(403, s3ErrorXml("InvalidObjectState", "Wrong storage class.")),
                    service(
                        "The object is archived. S3 returned HTTP 403 InvalidObjectState.",
                        archived,
                        403,
                        "InvalidObjectState"
                    )
                ),
                Triple(
                    S3Call.COPY,
                    s3Response(403, s3ErrorXml("ObjectNotInActiveTierError", "Not in the active tier.")),
                    service(
                        "The object is archived. S3 returned HTTP 403 ObjectNotInActiveTierError.",
                        archived,
                        403,
                        "ObjectNotInActiveTierError"
                    )
                ),
                Triple(
                    S3Call.GET,
                    s3Response(412, s3ErrorXml("PreconditionFailed", "A precondition failed.")),
                    service(
                        "The object changed while it was being downloaded. S3 returned HTTP 412 PreconditionFailed.",
                        "Start the download again.",
                        412,
                        "PreconditionFailed"
                    )
                ),
                Triple(
                    S3Call.HEAD,
                    s3Response(412),
                    service(
                        "S3 refused the request. S3 returned HTTP 412 with no error code.",
                        checkStatus,
                        412,
                        null
                    )
                ),
                Triple(
                    S3Call.HEAD,
                    s3Response(304),
                    service(
                        "S3 reported the object as not modified. S3 returned HTTP 304 with no error code.",
                        "Retry the operation without a conditional header.",
                        304,
                        null
                    )
                ),
                Triple(
                    S3Call.HEAD,
                    s3Response(400, headers = region),
                    service(
                        "S3 refused the request. S3 returned HTTP 400 with no error code. The bucket is in eu-west-1.",
                        "S3 sent no error code (a HEAD response never has one); a 400 without one usually means " +
                            "expired or invalid credentials, a request signed for another region, or an object " +
                            "encrypted with a customer-provided key (SSE-C), which AmplifyS3Client can't read. Check " +
                            "the credentials provider, the device clock, the bucket's region and the object's " +
                            "encryption.",
                        400,
                        null
                    )
                ),
                Triple(
                    S3Call.PUT,
                    s3Response(400, s3ErrorXml("InvalidRequest", "S3 Transfer Acceleration is not configured.")),
                    service(
                        "S3 Transfer Acceleration is not on for this bucket. S3 returned HTTP 400 InvalidRequest.",
                        "Turn on Transfer Acceleration for the bucket, or turn off useAccelerateEndpoint.",
                        400,
                        "InvalidRequest"
                    )
                ),
                Triple(
                    S3Call.COPY,
                    s3Response(
                        400,
                        s3ErrorXml(
                            "InvalidRequest",
                            "The specified copy source is larger than the maximum allowable size for a copy source: " +
                                "5368709120"
                        )
                    ),
                    service(
                        "The source object is larger than 5 GiB, the most one CopyObject copies. S3 returned " +
                            "HTTP 400 InvalidRequest.",
                        "Copy an object over 5 GiB in parts, with UploadPartCopy through s3Client: copy sends one " +
                            "CopyObject and doesn't copy in parts.",
                        400,
                        "InvalidRequest"
                    )
                ),
                Triple(
                    S3Call.PUT,
                    s3Response(400, s3ErrorXml("InvalidRequest", "Bad request.")),
                    service(
                        "S3 refused the request. S3 returned HTTP 400 InvalidRequest.",
                        checkWithCode,
                        400,
                        "InvalidRequest"
                    )
                ),
                Triple(
                    S3Call.GET,
                    s3Response(416, s3ErrorXml("InvalidRange", "Not satisfiable.")),
                    service(
                        "The byte range starts at or past the object's end. S3 returned HTTP 416 InvalidRange.",
                        invalidRange,
                        416,
                        "InvalidRange"
                    )
                ),
                Triple(
                    S3Call.GET,
                    s3Response(416),
                    service(
                        "The byte range starts at or past the object's end. S3 returned HTTP 416 with no error code.",
                        invalidRange,
                        416,
                        null
                    )
                ),
                Triple(
                    S3Call.GET,
                    s3Response(501, s3ErrorXml("NotImplemented", "Not implemented.")),
                    service(
                        "S3 refused the request. S3 returned HTTP 501 NotImplemented.",
                        checkWithCode,
                        501,
                        "NotImplemented"
                    )
                )
            )

            // When / Then
            cases.forEach { (call, response, expected) -> fixture.failure(call, response).shouldMatch(expected) }
            fixture.failure(S3Call.GET, s3Response(403, s3ErrorXml("InvalidObjectState", "Archived.")))
                .cause.shouldBeInstanceOf<RedactedCause>().className shouldBe InvalidObjectState::class.java.name

            // Then: the SDK retried SlowDown but, as for every S3 error, didn't mark it retryable, so the surrogate
            // claims nothing either way
            val throttled = fixture.failure(S3Call.GET, s3Response(503, s3ErrorXml("SlowDown", "Slow down.")))
                .cause.shouldBeInstanceOf<RedactedCause>()
            throttled.retryable.shouldBeNull()
            throttled.toString() shouldNotContain "retryable"
        }

    @Test
    fun `a wrong signing region is read from the region header, then the error body the SDK kept, then the message`() =
        runTest(timeout = 60.seconds) {
            // Given: a malformed authorization header whose message doesn't blame the region, with the region only in
            // the error body, which the SDK has already parsed, there with whitespace around it, only in the header, in
            // neither, and with values that aren't regions (other characters, empty or longer than 64), which are
            // dropped; and one whose message alone blames the region
            val fixture = Fixture()
            val malformed = "The authorization header is malformed."
            val wrongRegion = "The request was signed for another region than the bucket's. S3 returned HTTP 400 " +
                "AuthorizationHeaderMalformed."
            fun answer(region: String?, headers: Map<String, String> = emptyMap(), message: String = malformed) =
                s3Response(400, s3ErrorXml("AuthorizationHeaderMalformed", message, region), headers)

            // When
            val inBody = fixture.failure(S3Call.GET, answer(region = "eu-west-1"))
            val padded = fixture.failure(S3Call.GET, answer(region = "\n  eu-west-1 \n"))
            val inHeader = fixture.failure(S3Call.GET, answer(null, mapOf("X-Amz-Bucket-Region" to "ap-south-1")))
            val bothDiffer =
                fixture.failure(S3Call.GET, answer("eu-west-1", mapOf("x-amz-bucket-region" to "ap-south-1")))
            val inMessage = fixture.failure(
                S3Call.GET,
                answer(null, message = "The authorization header is malformed; the region 'us-east-1' is wrong.")
            )
            val nowhere = fixture.failure(S3Call.GET, answer(region = null))
            val notRegions = listOf(
                answer("../private/a b", mapOf("x-amz-bucket-region" to "EU-WEST-1")),
                answer(region = ""),
                answer(null, mapOf("x-amz-bucket-region" to "")),
                answer(region = "a".repeat(65))
            ).map { fixture.failure(S3Call.GET, it) }

            // Then: the body's region and the header's each blame the region and are named, the header's first; S3's
            // message alone blames it without naming one; with none of them, it is the credentials
            inBody.message shouldBe "$wrongRegion The bucket is in eu-west-1."
            padded.message shouldBe "$wrongRegion The bucket is in eu-west-1."
            inHeader.message shouldBe "$wrongRegion The bucket is in ap-south-1."
            bothDiffer.message shouldBe "$wrongRegion The bucket is in ap-south-1."
            inMessage.message shouldBe wrongRegion
            listOf(inBody, padded, inHeader, bothDiffer, inMessage).forEach { it.recoverySuggestion shouldBe setRegion }
            (listOf(nowhere) + notRegions).forEach {
                it.shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
                it.message shouldBe
                    "S3 did not accept the request's credentials. S3 returned HTTP 400 AuthorizationHeaderMalformed."
            }
        }

    @Test
    fun `an error body's Region is matched in linear time, so a hostile body maps at once`() =
        runTest(timeout = 60.seconds) {
            // Given: the SDK's error for a malformed authorization header whose body, under 64 KiB, has a Region of
            // 60,000 spaces and then an element, which a backtracking pattern takes hours over
            val fixture = Fixture()
            val body = s3ErrorXml("AuthorizationHeaderMalformed", "Malformed.", " ".repeat(60_000) + "<X/>")
            fixture.answer = { s3Response(400, body) }
            val sdkError = shouldThrow<S3Exception> { S3Call.GET.send(fixture.own) }.asThrown() as Exception

            // When: it is mapped on another thread, which the test stops waiting for after 10 s
            val mapped = CompletableFuture.supplyAsync { S3ErrorMapper.map(sdkError, S3Action.GET_PROPERTIES) }

            // Then: the Region holds no region, so it is the credentials
            mapped.get(10, TimeUnit.SECONDS).shouldMatch(
                accessDenied(
                    "S3 did not accept the request's credentials. S3 returned HTTP 400 AuthorizationHeaderMalformed.",
                    rejectedCredentials,
                    400,
                    "AuthorizationHeaderMalformed"
                )
            )
        }

    @Test
    fun `the error body's region is read only for the signature-format codes, and only up to 64 KiB`() =
        runTest(timeout = 60.seconds) {
            // Given: a redirect whose body names a region but no header does, and a region mismatch whose body is
            // over 64 KiB
            val fixture = Fixture()
            val padding = "<Padding>" + "x".repeat(64 * 1024) + "</Padding>"

            // When
            val redirect = fixture.failure(
                S3Call.GET,
                s3Response(301, s3ErrorXml("PermanentRedirect", "Use the endpoint.", region = "eu-west-1"))
            )
            val oversized = fixture.failure(
                S3Call.GET,
                s3Response(400, s3ErrorXml("AuthorizationHeaderMalformed", "Malformed.", "eu-west-1", padding))
            )

            // Then: neither names the region from the body
            redirect.message shouldBe
                "S3 redirected the request, which the client does not follow. S3 returned HTTP 301 PermanentRedirect."
            oversized.shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
        }

    @Test
    fun `an error body that isn't S3's XML is an unknown error without S3's status`() = runTest(timeout = 60.seconds) {
        // Given: a GetObject 404 whose body is plain text, and a ListObjectsV2 200 whose body can't be read
        val fixture = Fixture()

        // When
        val errorBody = fixture.failure(S3Call.GET, s3Response(404, "Not Found"))
        val successBody = fixture.failure(S3Call.LIST, s3Response(200, "not xml"))

        // Then: both say S3's response could not be read; the success body's error is the SDK's
        // DeserializationException, which the mapper matches by a name the module's consumer rules keep from R8
        val unreadable = unknown("S3's response could not be read.", retryLater)
        errorBody.shouldMatch(unreadable)
        successBody.shouldMatch(unreadable)
        (errorBody.cause as RedactedCause).className shouldBe S3Exception::class.java.name
        val deserialization = Class.forName((successBody.cause as RedactedCause).className)
        generateSequence<Class<*>>(deserialization) { it.superclass }.map { it.name }.toList() shouldContain
            S3ErrorMapper.DESERIALIZATION_EXCEPTION
        File("consumer-rules.pro").readLines() shouldContain
            "-keepnames class ${S3ErrorMapper.DESERIALIZATION_EXCEPTION}"
    }

    @Test
    fun `failures without a response are unknown or local-file errors, by what failed`() =
        runTest(timeout = 60.seconds) {
            // Given: an engine that fails as OkHttp's does, an HTTP exception with the I/O error as its cause, for a
            // host lookup, a refused connection, a socket timeout, TLS failures from an untrusted certificate (as the
            // JDK and Android report it, and suppressed behind another route's refusal, as OkHttp's fast fallback
            // throws it) and another TLS failure, a file that vanished (as java.io and java.nio report it), a connect
            // timeout without a cause, and with other errors
            val fixture = Fixture()
            val network = unknown("A network problem stopped the request. It may not have reached S3.", checkNetwork)
            val untrusted = unknown(
                "The server's TLS certificate could not be trusted.",
                "Check that the device's date and time are correct, and that no proxy or filter intercepts HTTPS, " +
                    "then retry the operation."
            )
            val localFile = Expected(
                AmplifyS3LocalFileException::class,
                "The file to send could not be read.",
                "Check that the file exists, is not a folder, and that the app can read it."
            )
            fun handshake(cause: Throwable) =
                SSLHandshakeException("PKIX path building failed").apply { initCause(cause) }
            val certificate = CertificateException("unable to find valid certification path")
            val file = "/data/user/0/com.example/files/photo.jpg"
            val cases = listOf(
                HttpException(UnknownHostException("my-app-bucket.s3.us-east-1.amazonaws.com"), retryable = true) to
                    unknown(
                        "S3's host could not be found.",
                        "Check the network connection, and the region, the bucket name and any endpoint set in " +
                            "configureClient."
                    ),
                HttpException(ConnectException("Failed to connect"), retryable = true) to network,
                HttpException(SocketTimeoutException("timeout"), HttpErrorCode.SOCKET_TIMEOUT, true) to network,
                HttpException(handshake(certificate), HttpErrorCode.TLS_NEGOTIATION_ERROR, true) to untrusted,
                HttpException(
                    handshake(CertPathValidatorException("Trust anchor for certification path not found.")),
                    HttpErrorCode.TLS_NEGOTIATION_ERROR,
                    true
                ) to untrusted,
                HttpException(
                    ConnectException("Failed to connect to /[::1]:443").apply { addSuppressed(handshake(certificate)) },
                    HttpErrorCode.TLS_NEGOTIATION_ERROR,
                    true
                ) to untrusted,
                HttpException(SSLHandshakeException("Handshake failed"), HttpErrorCode.TLS_NEGOTIATION_ERROR, true) to
                    network,
                HttpException(FileNotFoundException("$file (No such file or directory)"), retryable = true) to
                    localFile,
                HttpException(NoSuchFileException(file), retryable = true) to localFile,
                HttpException("connect timed out", HttpErrorCode.CONNECT_TIMEOUT) to network,
                HttpException("The engine failed.") to
                    unknown("The client could not get the object's properties.", "Retry the operation."),
                IllegalStateException("A bug.") to
                    unknown("The client could not get the object's properties.", "Retry the operation.")
            )

            // When / Then: none carries a status or an S3 code
            cases.forEach { (thrown, expected) ->
                fixture.answer = { throw thrown }
                fixture.failure { S3Call.PUT.send(fixture.own) }.shouldMatch(expected)
            }
        }

    @Test
    fun `a timeout and a closed engine get their own texts`() = runTest(timeout = 60.seconds) {
        // Given: a client whose attempts time out, and one whose engine the app closed
        val timeouts = Fixture(AmplifyS3ClientOptions { configureClient { attemptTimeout = 1.seconds } })
        timeouts.answer = { awaitCancellation() }
        val closed = Fixture()
        closed.engine.close()

        // When
        val timedOut = timeouts.failure { S3Call.HEAD.send(timeouts.own) }
        val engineClosed = closed.failure { S3Call.HEAD.send(closed.own) }

        // Then
        timedOut.shouldMatch(
            unknown(
                "The request to S3 timed out.",
                "Check the network connection, and any timeout set in configureClient, then retry the operation."
            )
        )
        (timedOut.cause as RedactedCause).className shouldBe AttemptTimeoutException::class.java.name
        engineClosed.shouldMatch(
            Expected(
                AmplifyS3ConfigurationException::class,
                "The HTTP engine is closed.",
                "Close s3Client at most once, and keep any HTTP engine set in configureClient open while the client " +
                    "uses it."
            )
        )
        (engineClosed.cause as RedactedCause).className shouldBe HttpClientEngineClosedException::class.java.name
    }

    @Test
    fun `a cause chain that loops is walked a bounded number of times`() {
        // Given: an error that is its own cause, which a walk without a bound reads forever
        val looping = Looping()

        // When
        val error = S3ErrorMapper.map(looping, S3Action.GET_PROPERTIES)

        // Then: the generic unknown error, with MAX_DEPTH surrogates
        error.shouldMatch(unknown("The client could not get the object's properties.", "Retry the operation."))
        generateSequence(error.cause) { it.cause }.count() shouldBe RedactedCause.MAX_DEPTH
    }

    @Test
    fun `endpoint rules are configuration errors, three of them with their own texts and none with its message`() =
        runTest(timeout = 60.seconds) {
            // Given: acceleration with a dotted bucket, acceleration with FIPS, a region the SDK accepts but that
            // isn't a host label, and an ARN the rules refuse
            val plain = Fixture()
            val fips = Fixture(AmplifyS3ClientOptions { configureClient { useFips = true } })
            val clients = plain.client.core.context.clients
            val fipsClients = fips.client.core.context.clients

            // When
            val dotted = plain.failure {
                S3Call.HEAD.send(clients.client("us-east-1", accelerate = true), bucket = "my.dotted.bucket")
            }
            val withFips = fips.failure { S3Call.HEAD.send(fipsClients.client("us-east-1", accelerate = true)) }
            val badRegion = plain.failure { S3Call.HEAD.send(clients.client("-us-east-1", accelerate = false)) }
            val arn = plain.failure {
                S3Call.HEAD.send(plain.own, bucket = "arn:aws:s3:us-east-1:123456789012:private/us-east-1:abcd")
            }

            // Then
            dotted.shouldMatch(
                Expected(
                    AmplifyS3ConfigurationException::class,
                    "No S3 endpoint fits this request: Path-style addressing cannot be used with S3 Accelerate.",
                    "Turn off useAccelerateEndpoint for this bucket: S3 Transfer Acceleration cannot be used with " +
                        "path-style addressing or a bucket name that contains a dot."
                )
            )
            withFips.shouldMatch(
                Expected(
                    AmplifyS3ConfigurationException::class,
                    "No S3 endpoint fits this request: Accelerate cannot be used with FIPS.",
                    "Turn off useAccelerateEndpoint, or FIPS in configureClient: S3 Transfer Acceleration has no " +
                        "FIPS endpoint."
                )
            )
            badRegion.shouldMatch(
                Expected(
                    AmplifyS3ConfigurationException::class,
                    "No S3 endpoint fits this request: Invalid region: region was not a valid DNS name.",
                    checkEndpoint
                )
            )
            arn.shouldMatch(
                Expected(AmplifyS3ConfigurationException::class, "No S3 endpoint fits this request.", checkEndpoint)
            )
            listOf(dotted, withFips, badRegion, arn).forEach {
                (it.cause as RedactedCause).className shouldBe EndpointProviderException::class.java.name
            }
            plain.engine.requests.shouldBeEmpty()
            fips.engine.requests.shouldBeEmpty()
        }

    @Test
    fun `a provider failure is a credentials error when recorded or typed, and neither otherwise`() =
        runTest(timeout = 60.seconds) {
            // Given: the app's own provider failing, which the recorder sees; providers set in configureClient, which
            // no recorder sees: one that throws the SDK's CredentialsProviderException, the SDK's chain, which throws
            // its IdentityProviderException when no provider in it resolves, and one that throws another error
            val ownFailure = IllegalStateException("The session expired.")
            val recorded = testClient(credentials = AwsCredentialsProvider { throw ownFailure })
            fun throwing(failure: Exception) = object : CredentialsProvider {
                override suspend fun resolve(attributes: Attributes): Credentials = throw failure
            }
            fun replaced(provider: CredentialsProvider) =
                Fixture(AmplifyS3ClientOptions { configureClient { credentialsProvider = provider } })
            val typed = replaced(throwing(CredentialsProviderException("No credentials in the profile.")))
            val chain = replaced(CredentialsProviderChain(throwing(CredentialsProviderException("No profile."))))
            val neither = replaced(throwing(IllegalStateException("No session.")))

            // When
            val recordedError = shouldThrow<AmplifyS3CredentialsException> {
                recorded.core.perform(S3Action.GET_PROPERTIES) {
                    S3Call.HEAD.send(recorded.core.context.clients.client("us-east-1", accelerate = false))
                }
            }
            val typedErrors = listOf(typed, chain).map { fixture -> fixture.failure { S3Call.HEAD.send(fixture.own) } }
            val neitherError = neither.failure { S3Call.HEAD.send(neither.own) }

            // Then: the recorded failure keeps what the provider threw; the typed ones name configureClient, with a
            // redacted cause; the other is an unknown error; nothing was sent
            recordedError.cause shouldBeSameInstanceAs ownFailure
            recordedError.recoverySuggestion shouldBe
                "Check the credentials provider passed to AmplifyS3Client; the cause is the error it threw."
            typedErrors.forEach {
                it.shouldMatch(
                    Expected(
                        AmplifyS3CredentialsException::class,
                        "The credentials provider could not provide credentials.",
                        "Check the credentials provider set in configureClient."
                    )
                )
            }
            typedErrors.map { (it.cause as RedactedCause).className } shouldBe
                listOf(CredentialsProviderException::class.java.name, IdentityProviderException::class.java.name)
            neitherError.shouldMatch(
                unknown("The client could not get the object's properties.", "Retry the operation.")
            )
            listOf(typed, chain, neither).forEach { it.engine.requests.shouldBeEmpty() }
        }

    @Test
    fun `an AmplifyS3Exception passes through, and the SDK's configuration error is a configuration error`() =
        runTest(timeout = 60.seconds) {
            // Given
            val fixture = Fixture()
            val typed = AmplifyS3NotFoundException("The object does not exist.", "Check the path.")

            // When
            val passed = fixture.failure { throw typed }
            val configuration = fixture.failure { throw ConfigurationException("No region in /data/profile.") }

            // Then
            passed shouldBe typed
            configuration.shouldMatch(
                Expected(
                    AmplifyS3ConfigurationException::class,
                    "The S3 SDK client is not configured correctly.",
                    "Check what configureClient sets, and any AWS_ environment variables or aws. system properties " +
                        "the app sets."
                )
            )
        }

    @Test
    fun `the device's and the transport's failures without a response get the texts their causes call for`() =
        runTest(timeout = 60.seconds) {
            // Given: the chains spikes J2, J3 and S10 measured (gate 4.8): bodies cut short, h2's length check, a
            // stale chunked upload and a broken pipe; on ART, a host lookup, refused connections, a connect timeout, a
            // handshake closed early and a reset, and spikes S2's and S8's aborted sockets and connect and Okio's
            // timeouts after a freeze (gate 0c); untrusted and expired certificates; and a certificate for another
            // host, which no device clock can cause, so its suggestion leaves the clock out (gate 4.7); and OkHttp's
            // other peer failures under a pinner: no pin matched, and an untrusted chain that Android's chain cleaner
            // wraps in the same SSLPeerUnverifiedException, which is still an untrusted certificate
            val fixture = Fixture()
            val network = unknown("A network problem stopped the request. It may not have reached S3.", checkNetwork)
            val untrusted = unknown(
                "The server's TLS certificate could not be trusted.",
                "Check that the device's date and time are correct, and that no proxy or filter intercepts HTTPS, " +
                    "then retry the operation."
            )
            val refusedPeer = unknown(
                "The server's TLS certificate was not accepted for S3's host.",
                "Check any endpoint or certificate pinner set in configureClient, and that no proxy or filter " +
                    "intercepts HTTPS, then retry the operation."
            )
            val cases = measuredBodyFailures().map { it to network } +
                DeviceFailures.network.map { it to network } +
                listOf(
                    DeviceFailures.unknownHost to unknown(
                        "S3's host could not be found.",
                        "Check the network connection, and the region, the bucket name and any endpoint set in " +
                            "configureClient."
                    ),
                    DeviceFailures.untrusted to untrusted,
                    DeviceFailures.expired to untrusted,
                    DeviceFailures.hostnameMismatch to refusedPeer,
                    PeerFailures.pinMismatch to refusedPeer,
                    PeerFailures.cleanedUntrusted to untrusted
                )

            // When / Then: each thrown inside a real call; none carries a status or an S3 code
            cases.forEach { (thrown, expected) ->
                withClue(thrown.toString()) {
                    fixture.answer = { throw thrown }
                    fixture.failure { S3Call.PUT.send(fixture.own) }.shouldMatch(expected)
                }
            }
        }

    @Test
    fun `S3's errors in a 200, an empty chunked 404 and an expired request's 403 map by code, then status`() =
        runTest(timeout = 60.seconds) {
            // Given: 200s to a CompleteMultipartUpload that carry S3's errors, which the SDK reports as 500s keeping
            // the code (spike J4 1g); a 404 whose chunked body is empty, which the SDK can't parse (1r); and the 403
            // S3 gives an expired presigned request, its AccessDenied "Request has expired" (3a)
            val fixture = Fixture()
            fun embedded(code: String) = s3Response(200, s3ErrorXml(code, "S3's message for $code"))
            fun unfinished(code: String) =
                service("S3 could not complete the request. S3 returned HTTP 500 $code.", retryLater, 500, code)
            val emptyChunked = HttpResponse(
                HttpStatusCode.NotFound,
                Headers { append("x-amz-request-id", "REQHDR") },
                object : HttpBody.SourceContent() {
                    override val contentLength: Long? = null

                    override fun readFrom(): SdkSource = ByteArray(0).source()
                }
            )
            val cases = listOf(
                Triple(S3Call.COMPLETE, embedded("SlowDown"), unfinished("SlowDown")),
                Triple(
                    S3Call.COMPLETE,
                    embedded("InvalidPart"),
                    service(
                        "A part of the multipart upload isn't one S3 holds. S3 returned HTTP 500 InvalidPart.",
                        "Start the upload again.",
                        500,
                        "InvalidPart"
                    )
                ),
                Triple(
                    S3Call.COMPLETE,
                    embedded("NoSuchUpload"),
                    notFound(
                        "The multipart upload no longer exists. S3 returned HTTP 500 NoSuchUpload.",
                        "Start the upload again.",
                        500,
                        "NoSuchUpload"
                    )
                ),
                Triple(S3Call.COMPLETE, embedded("AccessDenied"), unfinished("AccessDenied")),
                Triple(S3Call.COMPLETE, emptyChunked, unknown("S3's response could not be read.", retryLater)),
                Triple(
                    S3Call.GET,
                    s3Response(
                        403,
                        s3ErrorXml(
                            "AccessDenied",
                            "Request has expired",
                            extra = "<X-Amz-Expires>900</X-Amz-Expires><Expires>2026-12-16T10:15:00Z</Expires>"
                        )
                    ),
                    accessDenied(
                        "S3 denied access. S3 returned HTTP 403 AccessDenied.",
                        accessDenied,
                        403,
                        "AccessDenied"
                    )
                )
            )

            // When / Then
            cases.forEach { (call, response, expected) -> fixture.failure(call, response).shouldMatch(expected) }
        }

    @Test
    fun `a CompleteMultipartUpload's codes say what S3 lacks, and to start the upload again`() =
        runTest(timeout = 60.seconds) {
            // Given: S3's answers to a Complete that the multipart upload fails with once neither HeadObject nor
            // ListParts settles them (§5.7): 404 NoSuchUpload, and 400 InvalidPart, whose message names a part
            val fixture = Fixture()

            // When
            val noSuchUpload = fixture.failure(
                S3Call.COMPLETE,
                s3Response(404, s3ErrorXml("NoSuchUpload", "The specified multipart upload does not exist."))
            )
            val invalidPart = fixture.failure(
                S3Call.COMPLETE,
                s3Response(400, s3ErrorXml("InvalidPart", "One or more of the specified parts could not be found."))
            )

            // Then: not found, and a service error, each with S3's status and code and none of its message
            noSuchUpload.shouldMatch(
                notFound(
                    "The multipart upload no longer exists. S3 returned HTTP 404 NoSuchUpload.",
                    "Start the upload again.",
                    404,
                    "NoSuchUpload"
                )
            )
            invalidPart.shouldMatch(
                service(
                    "A part of the multipart upload isn't one S3 holds. S3 returned HTTP 400 InvalidPart.",
                    "Start the upload again.",
                    400,
                    "InvalidPart"
                )
            )
        }

    @Test
    fun `a Complete's 2xx that names no object is the unreadable-response error`() {
        // Given: the transport's failure for a CompleteMultipartUpload 2xx without an ETag, or with an empty one, which
        // Swift reads as an unreadable response (107f92dfc)
        val unnamed = TransportErrors.completedWithoutETag()

        // When
        val error = S3ErrorMapper.map(unnamed, S3Action.COMPLETE_MULTIPART)

        // Then: the error of a body the SDK couldn't parse, its cause redacted
        error.shouldMatch(unknown("S3's response could not be read.", retryLater))
        (error.cause as RedactedCause).className shouldBe CompletedWithoutETagException::class.java.name
    }
}
