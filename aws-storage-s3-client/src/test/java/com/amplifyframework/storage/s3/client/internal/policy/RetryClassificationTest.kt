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
package com.amplifyframework.storage.s3.client.internal.policy

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.NoSuchUpload
import aws.sdk.kotlin.services.s3.model.S3Exception
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProvider
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProviderException
import aws.smithy.kotlin.runtime.client.endpoints.EndpointProviderException
import aws.smithy.kotlin.runtime.collections.Attributes
import aws.smithy.kotlin.runtime.http.HttpErrorCode
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.engine.HttpClientEngineClosedException
import aws.smithy.kotlin.runtime.http.operation.AttemptTimeoutException
import aws.smithy.kotlin.runtime.http.request.HttpRequest
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.internal.client.CredentialsRecorder
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.errors.S3ErrorMapper
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.DeviceFailures
import com.amplifyframework.storage.s3.client.support.PeerFailures
import com.amplifyframework.storage.s3.client.support.REQUEST_TIMEOUT_MESSAGE
import com.amplifyframework.storage.s3.client.support.S3Call
import com.amplifyframework.storage.s3.client.support.asThrown
import com.amplifyframework.storage.s3.client.support.connectTimeout
import com.amplifyframework.storage.s3.client.support.connectionRefused
import com.amplifyframework.storage.s3.client.support.droppedConnection
import com.amplifyframework.storage.s3.client.support.failed
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.gate
import com.amplifyframework.storage.s3.client.support.measuredBodyFailures
import com.amplifyframework.storage.s3.client.support.okHttpFailure
import com.amplifyframework.storage.s3.client.support.requestTimeout
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.socketTimeout
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.tlsFailure
import com.amplifyframework.storage.s3.client.support.unknownHost
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.UnknownHostException
import java.nio.file.NoSuchFileException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * §5.7's classification table over what real SDK calls throw (kotlin-sdk probe S8, PRB-A): S3's responses through a
 * client whose engine answers as S3 would, and the OkHttp engine's failures with the shapes the probes recorded, each
 * thrown inside a real SDK call, which makes one attempt, as the transfer clients do (D41). Robolectric, since building
 * an SDK client reads `android.os.Build`.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class RetryClassificationTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val second = 1_000_000_000L

    /**
     * A client whose engine gives each request [answer], making one attempt per call, as a transfer client does, with
     * [configure]'s settings too.
     */
    private class Fixture(configure: S3Client.Config.Builder.() -> Unit = {}) {
        @Volatile
        var answer: suspend (HttpRequest) -> HttpResponse = { s3Response(200) }
        val engine = CapturingHttpEngine { answer(it) }
        val client = testClient(
            engine = engine,
            options = AmplifyS3ClientOptions {
                configureClient {
                    retryStrategy { maxAttempts = 1 }
                    configure()
                }
            }
        )
        val own = client.core.context.clients.client("us-east-1", accelerate = false)

        /** What [call] throws when S3 answers with [response], as the attempt's failure, the recorder's included. */
        suspend fun failure(call: S3Call, response: HttpResponse): AttemptOutcome.Failed {
            answer = { response }
            return failure { call.send(own) }
        }

        /** What [body] throws, run with a recorder as an attempt's effect is, as the attempt's failure. */
        suspend fun failure(body: suspend () -> Unit): AttemptOutcome.Failed {
            val recorder = CredentialsRecorder()
            val thrown = try {
                withContext(recorder) { body() }
                error("The call was expected to fail.")
            } catch (e: Throwable) {
                e.asThrown()
            }
            return AttemptOutcome.Failed(thrown, recorder.lastFailure)
        }
    }

    @Test
    fun `S3's responses are classified by code, then by status`() = runTest(timeout = 100.seconds) {
        // Given: S3's answers to real calls, as the SDK reports them, bodiless HEAD answers and a 200 carrying S3's
        // error among them
        val fixture = Fixture()
        fun xml(status: Int, code: String) = s3Response(status, s3ErrorXml(code, "S3's message for $code"))
        val rows = listOf(
            Triple(S3Call.GET, xml(403, "RequestTimeTooSkewed"), RetryClass.CLOCK_SKEW),
            Triple(S3Call.GET, xml(400, "RequestExpired"), RetryClass.CLOCK_SKEW),
            Triple(S3Call.GET, xml(403, "RequestInTheFuture"), RetryClass.CLOCK_SKEW),
            Triple(S3Call.PUT, xml(400, "ExpiredToken"), RetryClass.EXPIRED_CREDENTIALS),
            Triple(S3Call.GET, xml(400, "TokenRefreshRequired"), RetryClass.EXPIRED_CREDENTIALS),
            Triple(S3Call.GET, xml(403, "ExpiredToken"), RetryClass.REFUSED),
            // Swift's rows "429", "408", "503", "503 SlowDown", "503 ServiceUnavailable" and "400 Throttling"
            // (RetryPolicyTests.swift:53-63): throttling is a 429, SlowDown or Throttling, and a 503 with another code
            // or none is transient; a 408 is a request timeout, which takes the no-response rule (spikes S8, S6)
            Triple(S3Call.HEAD, s3Response(429), RetryClass.THROTTLED),
            Triple(S3Call.GET, s3Response(408), RetryClass.REQUEST_TIMEOUT),
            Triple(S3Call.HEAD, s3Response(503), RetryClass.TRANSIENT),
            Triple(S3Call.GET, xml(503, "SlowDown"), RetryClass.THROTTLED),
            Triple(S3Call.GET, xml(503, "ServiceUnavailable"), RetryClass.TRANSIENT),
            Triple(S3Call.GET, xml(400, "Throttling"), RetryClass.THROTTLED),
            // A 429 is throttling whatever its code, checked before the transient codes, as Swift checks it
            Triple(S3Call.GET, xml(429, "InternalError"), RetryClass.THROTTLED),
            // Codes S3 doesn't send, which Swift's policy doesn't list: a 400 is refused, a 429 throttled by its status
            Triple(S3Call.GET, xml(400, "ThrottlingException"), RetryClass.REFUSED),
            Triple(S3Call.GET, xml(400, "RequestLimitExceeded"), RetryClass.REFUSED),
            Triple(S3Call.GET, xml(429, "TooManyRequestsException"), RetryClass.THROTTLED),
            Triple(S3Call.PUT, xml(500, "SlowDown"), RetryClass.THROTTLED),
            Triple(S3Call.HEAD, s3Response(500), RetryClass.TRANSIENT),
            Triple(S3Call.HEAD, s3Response(502), RetryClass.TRANSIENT),
            Triple(S3Call.HEAD, s3Response(504), RetryClass.TRANSIENT),
            // S3's RequestTimeout whatever its status, as the devices got it at a thaw: S3's message, and the
            // connection closed (spike S8)
            Triple(S3Call.GET, xml(400, "RequestTimeout"), RetryClass.REQUEST_TIMEOUT),
            Triple(
                S3Call.PUT,
                s3Response(
                    400,
                    s3ErrorXml("RequestTimeout", REQUEST_TIMEOUT_MESSAGE),
                    headers = mapOf("Connection" to "close")
                ),
                RetryClass.REQUEST_TIMEOUT
            ),
            Triple(S3Call.GET, xml(500, "RequestTimeout"), RetryClass.REQUEST_TIMEOUT),
            Triple(S3Call.GET, xml(500, "InternalError"), RetryClass.TRANSIENT),
            Triple(S3Call.GET, xml(409, "OperationAborted"), RetryClass.TRANSIENT),
            Triple(S3Call.GET, xml(503, "InternalError"), RetryClass.TRANSIENT),
            Triple(S3Call.COPY, xml(200, "InternalError"), RetryClass.TRANSIENT),
            Triple(S3Call.GET, s3Response(500, "Internal error, not XML"), RetryClass.TRANSIENT),
            Triple(S3Call.GET, xml(412, "PreconditionFailed"), RetryClass.PRECONDITION_FAILED),
            Triple(S3Call.GET, xml(416, "InvalidRange"), RetryClass.RANGE_NOT_SATISFIABLE),
            Triple(S3Call.PUT, xml(404, "NoSuchUpload"), RetryClass.NO_SUCH_UPLOAD),
            Triple(S3Call.ABORT, xml(404, "NoSuchUpload"), RetryClass.NO_SUCH_UPLOAD),
            Triple(S3Call.PUT, xml(400, "InvalidPart"), RetryClass.INVALID_PART),
            Triple(S3Call.GET, xml(403, "AccessDenied"), RetryClass.REFUSED),
            Triple(S3Call.HEAD, s3Response(403), RetryClass.REFUSED),
            Triple(S3Call.HEAD, s3Response(404), RetryClass.REFUSED),
            Triple(S3Call.GET, xml(404, "NoSuchKey"), RetryClass.REFUSED),
            Triple(S3Call.GET, xml(400, "InvalidArgument"), RetryClass.REFUSED),
            Triple(
                S3Call.HEAD,
                s3Response(301, headers = mapOf("x-amz-bucket-region" to "eu-west-1")),
                RetryClass.REFUSED
            ),
            Triple(S3Call.GET, xml(501, "NotImplemented"), RetryClass.REFUSED),
            Triple(S3Call.GET, s3Response(404, "Not Found, not XML"), RetryClass.REFUSED)
        )

        // When / Then
        rows.forEach { (call, response, expected) ->
            withClue("$call ${response.status}") {
                RetryPolicy.classify(fixture.failure(call, response)) shouldBe
                    expected
            }
        }
        // The typed exception an abort's NoSuchUpload is, so the code, not the type, decides
        fixture.failure(S3Call.ABORT, xml(404, "NoSuchUpload")).error.shouldBeInstanceOf<NoSuchUpload>()
    }

    @Test
    fun `failures without a response are classified by what failed`() = runTest(timeout = 100.seconds) {
        // Given: what the OkHttp engine throws, inside a real call: the probes' refused connection, unknown host, read
        // timeout and dropped connection, a connect timeout, a TLS failure, a reset in the body and an unroutable host;
        // the copy loop's truncated body; another engine's timeouts, coded with no I/O cause; an upload file that
        // vanished inside OkHttp, as java.io and java.nio report it; an engine failure with no code or I/O cause, and
        // another error
        val fixture = Fixture()
        val rows = listOf(
            connectionRefused() to RetryClass.NO_RESPONSE,
            unknownHost() to RetryClass.NO_RESPONSE,
            socketTimeout() to RetryClass.NO_RESPONSE,
            droppedConnection() to RetryClass.NO_RESPONSE,
            connectTimeout() to RetryClass.NO_RESPONSE,
            tlsFailure() to RetryClass.NO_RESPONSE,
            HttpException(SocketException("Connection reset"), retryable = true) to RetryClass.NO_RESPONSE,
            HttpException(NoRouteToHostException("No route to host"), retryable = true) to RetryClass.NO_RESPONSE,
            EOFException("\\n not found: limit=0") to RetryClass.NO_RESPONSE,
            ProtocolException("unexpected end of stream") to RetryClass.NO_RESPONSE,
            HttpException("timed out", HttpErrorCode.CONNECT_TIMEOUT) to RetryClass.NO_RESPONSE,
            HttpException("timed out", HttpErrorCode.SOCKET_TIMEOUT) to RetryClass.NO_RESPONSE,
            HttpException(FileNotFoundException("/data/photo.jpg (No such file or directory)"), retryable = true) to
                RetryClass.LOCAL_FILE,
            HttpException(NoSuchFileException("/data/photo.jpg"), retryable = true) to RetryClass.LOCAL_FILE,
            HttpException("The engine failed.") to RetryClass.UNKNOWN,
            IllegalStateException("A bug.") to RetryClass.UNKNOWN
        )

        // When / Then
        rows.forEach { (thrown, expected) ->
            withClue(thrown.toString()) {
                fixture.answer = { throw thrown }
                val failure = fixture.failure { S3Call.PUT.send(fixture.own) }
                failure.error shouldBeSameInstanceAs thrown
                RetryPolicy.classify(failure) shouldBe expected
            }
        }
    }

    @Test
    fun `the measured failures with no response are no response, whatever their leaf`() =
        runTest(timeout = 100.seconds) {
            // Given: the chains spikes J2, J3 and S10 measured (gate 4.8), each thrown inside a real call: bodies cut
            // short as OkHttp and okio report them, a reset, h2's bare length check, a stale chunked upload and a
            // broken pipe; on ART, a host lookup over a GaiException, refused connections over an ErrnoException and a
            // ConnectException, a connect timeout, and a handshake closed early, whose EOFException isn't a cut body
            // and which refused no certificate; and S2's and S8's at a network cut or a thaw (gate 0c): an aborted
            // socket, a connect aborted over ECONNABORTED, and Okio's timeouts over a closed or an aborted socket
            val fixture = Fixture()
            val rows = measuredBodyFailures() + DeviceFailures.network + DeviceFailures.unknownHost

            // When / Then: the same instance, and no response, counted only when its attempt was countable (G2)
            rows.forEach { thrown ->
                withClue(thrown.toString()) {
                    fixture.answer = { throw thrown }
                    val failure = fixture.failure { S3Call.PUT.send(fixture.own) }
                    failure.error shouldBeSameInstanceAs thrown
                    RetryPolicy.classify(failure) shouldBe RetryClass.NO_RESPONSE
                }
            }
        }

    @Test
    fun `certificate failures are permanent, whatever their attempt's countability`() = runTest(timeout = 100.seconds) {
        // Given: the certificate chains spike S10 measured on ART, each thrown inside a real call: untrusted and
        // expired chains and a certificate for another host; OkHttp's other peer failures under a pinner: no pin
        // matched, and an untrusted chain Android's chain cleaner wraps (gate 4.7); and OkHttp's fast fallback, whose
        // first route was refused and whose other route's untrusted chain is suppressed in that failure, which the
        // error mapper reads as untrusted
        val fixture = Fixture()
        val untrusted = "The server's TLS certificate could not be trusted."
        val refusedPeer = "The server's TLS certificate was not accepted for S3's host."
        val fastFallback = HttpException(
            ConnectException("Failed to connect to /[::1]:443").apply {
                addSuppressed(
                    SSLHandshakeException("Trust anchor for certification path not found.").apply {
                        initCause(CertificateException("Trust anchor for certification path not found."))
                    }
                )
            },
            retryable = true
        )
        val rows = listOf(
            DeviceFailures.untrusted to untrusted,
            DeviceFailures.expired to untrusted,
            DeviceFailures.hostnameMismatch to refusedPeer,
            PeerFailures.pinMismatch to refusedPeer,
            PeerFailures.cleanedUntrusted to untrusted,
            fastFallback to untrusted
        )

        // When / Then: each is permanent, as Swift's -1201 to -1204 are for the default checks
        // (RetryPolicy.swift:107-117), and the pinner's too, which Swift's data requests never apply: it fails the
        // request at once with its certificate text, counting nothing, in the foreground and in the background
        rows.forEach { (thrown, message) ->
            withClue(thrown.toString()) {
                fixture.answer = { throw thrown }
                val failure = fixture.failure { S3Call.PUT.send(fixture.own) }
                failure.error shouldBeSameInstanceAs thrown
                RetryPolicy.classify(failure) shouldBe RetryClass.UNKNOWN
                listOf(true, false).forEach { countable ->
                    val budget = RetryBudget()
                    val decision = RetryPolicy(fixedRandom(0.5)).decide(failure, S3Action.UPLOAD, countable, budget)
                    decision.shouldBeInstanceOf<RetryDecision.Fail>().error.message shouldBe message
                    budget shouldBe RetryBudget()
                }
            }
        }
    }

    @Test
    fun `a 2xx the SDK can't parse is transient, and so counted`() = runTest(timeout = 100.seconds) {
        // Given: the SDK's DeserializationException for a CompleteMultipartUpload 200 holding only the XML
        // declaration, with no I/O failure behind it (spike J4 1n)
        val fixture = Fixture()
        val unparsable = fixture.failure(S3Call.COMPLETE, s3Response(200, "<?xml version=\"1.0\"?>\n\n"))

        // When / Then: transient, as Swift's SDK calls classify a ResponseDecodingError, so counted whatever the
        // attempt's countability, then the unreadable response's unknown error (gate 4.12): a Complete's after its own
        // 1 + 9 attempts, as Swift's completeDecision counts a body the SDK can't parse, and another request's after
        // 1 + 3 on the shared tier
        unparsable.error.javaClass.name shouldBe S3ErrorMapper.DESERIALIZATION_EXCEPTION
        RetryPolicy.classify(unparsable) shouldBe RetryClass.TRANSIENT
        listOf(S3Action.COMPLETE_MULTIPART to 10, S3Action.LIST_PARTS to 4).forEach { (action, attempts) ->
            withClue(action) {
                val policy = RetryPolicy(fixedRandom(0.5))
                val budget = RetryBudget()
                val decisions = List(attempts) { policy.decide(unparsable, action, false, budget) }
                decisions.dropLast(1).all { it is RetryDecision.RetryAfter && it.counted } shouldBe true
                decisions.last().shouldBeInstanceOf<RetryDecision.Fail>().error.message shouldBe
                    "S3's response could not be read."
            }
        }
    }

    @Test
    fun `a timeout set in configureClient, endpoint rules and a closed engine are classified by type`() =
        runTest(timeout = 100.seconds) {
            // Given: attempts that time out, acceleration with a dotted bucket, and an engine the app closed
            val timeouts = Fixture { attemptTimeout = 1.seconds }
            timeouts.answer = { awaitCancellation() }
            val plain = Fixture()
            val closed = Fixture()
            closed.engine.close()

            // When
            val timedOut = timeouts.failure { S3Call.HEAD.send(timeouts.own) }
            val endpoint = plain.failure {
                S3Call.HEAD.send(
                    plain.client.core.context.clients.client("us-east-1", true),
                    bucket = "my.dotted.bucket"
                )
            }
            val engineClosed = closed.failure { S3Call.HEAD.send(closed.own) }

            // Then: a timed-out attempt got no whole response; the other two are configuration, permanent
            RetryPolicy.classify(timedOut) shouldBe RetryClass.NO_RESPONSE
            endpoint.error.shouldBeInstanceOf<EndpointProviderException>()
            RetryPolicy.classify(endpoint) shouldBe RetryClass.CONFIGURATION
            engineClosed.error.shouldBeInstanceOf<HttpClientEngineClosedException>()
            RetryPolicy.classify(engineClosed) shouldBe RetryClass.CONFIGURATION
        }

    @Test
    fun `the credentials provider's failures are credentials, and unreachable when an IOException is behind them`() =
        runTest(timeout = 100.seconds) {
            // Given: the app's provider failing outright, failing because it couldn't reach its service, throwing the
            // I/O error itself, giving up on an SDK client's attempt timeout, or on another engine's connect timeout,
            // coded with no I/O cause, or failing on a certificate a TLS check refused, as behind an HTTPS-intercepting
            // proxy; and providers set in configureClient, which no recorder sees, failing both ways, a refused
            // certificate among the unreachable
            fun own(failure: Exception) = testClient(
                engine = CapturingHttpEngine(),
                credentials = AwsCredentialsProvider<AwsCredentials> { throw failure }
            )
            fun replaced(failure: Exception) = Fixture {
                credentialsProvider = object : CredentialsProvider {
                    override suspend fun resolve(attributes: Attributes): Credentials = throw failure
                }
            }
            val outright = IllegalStateException("The user is signed out.")
            val unreachable = IllegalStateException("Cognito is unreachable.", UnknownHostException("cognito-identity"))
            val io = UnknownHostException("cognito-identity")
            val timedOut = checkNotNull(runCatching { withTimeout(1) { awaitCancellation() } }.exceptionOrNull())
            val attemptTimeout = AttemptTimeoutException("Attempt #1 exceeded configured timeout of 1s", timedOut)
            val coded = HttpException("connect timed out", HttpErrorCode.CONNECT_TIMEOUT)
            val certificate = IllegalStateException(
                "Cognito's certificate was refused.",
                HttpException(
                    SSLHandshakeException("Trust anchor for certification path not found.").apply {
                        initCause(CertificateException("Trust anchor for certification path not found."))
                    },
                    retryable = true
                )
            )
            val cases = listOf(
                Triple(own(outright), outright, RetryClass.CREDENTIALS),
                Triple(own(unreachable), unreachable, RetryClass.CREDENTIALS_UNREACHABLE),
                Triple(own(io), io, RetryClass.CREDENTIALS_UNREACHABLE),
                Triple(own(attemptTimeout), attemptTimeout, RetryClass.CREDENTIALS_UNREACHABLE),
                Triple(own(coded), coded, RetryClass.CREDENTIALS_UNREACHABLE),
                Triple(own(certificate), certificate, RetryClass.CREDENTIALS_UNREACHABLE)
            )

            // When / Then: the app's own provider's failure is recorded, and wins; a refused certificate behind it
            // keeps step 2, where an S3 request's is permanent
            cases.forEach { (client, thrown, expected) ->
                withClue(thrown.toString()) {
                    val failure = Fixture().failure {
                        S3Call.PUT.send(client.core.context.clients.client("us-east-1", accelerate = false))
                    }
                    failure.providerFailure shouldBeSameInstanceAs thrown
                    RetryPolicy.classify(failure) shouldBe expected
                    RetryPolicy.mapped(failure, S3Action.UPLOAD).shouldBeInstanceOf<AmplifyS3CredentialsException>()
                        .cause shouldBeSameInstanceAs thrown
                }
            }
            // And: a provider that bounds its own fetch with withTimeout, which gives up while the call goes on, so its
            // TimeoutCancellationException is its failure, not the call's cancellation
            val bounded = testClient(
                engine = CapturingHttpEngine(),
                credentials = AwsCredentialsProvider<AwsCredentials> { withTimeout(10) { awaitCancellation() } }
            )
            val boundedFailure = Fixture().failure {
                S3Call.PUT.send(bounded.core.context.clients.client("us-east-1", accelerate = false))
            }
            boundedFailure.providerFailure.shouldBeInstanceOf<TimeoutCancellationException>()
            RetryPolicy.classify(boundedFailure) shouldBe RetryClass.CREDENTIALS_UNREACHABLE
            val typed = replaced(CredentialsProviderException("No credentials in the profile."))
            val typedIo = replaced(CredentialsProviderException("STS is unreachable.", IOException("reset")))
            val typedCertificate =
                replaced(CredentialsProviderException("STS's certificate was refused.", DeviceFailures.untrusted))
            RetryPolicy.classify(typed.failure { S3Call.PUT.send(typed.own) }) shouldBe RetryClass.CREDENTIALS
            RetryPolicy.classify(typedIo.failure { S3Call.PUT.send(typedIo.own) }) shouldBe
                RetryClass.CREDENTIALS_UNREACHABLE
            val certificateFailure = typedCertificate.failure { S3Call.PUT.send(typedCertificate.own) }
            RetryPolicy.classify(certificateFailure) shouldBe RetryClass.CREDENTIALS_UNREACHABLE
            RetryPolicy.mapped(certificateFailure, S3Action.UPLOAD).shouldBeInstanceOf<AmplifyS3CredentialsException>()
        }

    @Test
    fun `every throttling row reaches the 20 s cap, then fails`() = runTest(timeout = 100.seconds) {
        // Given: each throttling response S3 sends, as real calls report them, a 429 whatever its code among them, and
        // an RNG that returns nearly 1
        val fixture = Fixture()
        val throttled = listOf(
            S3Call.HEAD to s3Response(429),
            S3Call.GET to s3Response(503, s3ErrorXml("SlowDown", "Reduce your request rate.")),
            S3Call.GET to s3Response(400, s3ErrorXml("Throttling", "Retry.")),
            S3Call.GET to s3Response(429, s3ErrorXml("TooManyRequestsException", "Retry."))
        )
        val policy = RetryPolicy(fixedRandom(1 - Math.ulp(1.0)))
        val bounds = listOf(0.5, 1.0, 2.0, 4.0, 8.0, 16.0, 20.0).map { (it * second).toLong() }

        // When / Then: each is retried seven times, below bounds that double from 0.5 s to the cap, and the eighth fails
        // with that attempt's error, with S3's status
        throttled.forEach { (call, response) ->
            withClue("$call ${response.status}") {
                val failure = fixture.failure(call, response)
                val budget = RetryBudget()
                bounds.forEach { bound ->
                    val delay = (
                        policy.decide(
                            failure,
                            S3Action.UPLOAD,
                            true,
                            budget
                        ) as RetryDecision.RetryAfter
                        ).delay
                    delay shouldBeLessThan bound
                    delay shouldBeGreaterThanOrEqual bound - bound / 100
                }
                val last = policy.decide(
                    failure,
                    S3Action.UPLOAD,
                    true,
                    budget
                ).shouldBeInstanceOf<RetryDecision.Fail>()
                last.error.statusCode shouldBe response.status.value
            }
        }
    }

    @Test
    fun `the countability matrix, visible x usable x epoch x response`() = runTest(timeout = 100.seconds) {
        // Given: a failure with no response, a read timeout; one with S3's response, a 500; and request timeouts, S3's
        // 400 RequestTimeout as the devices got it and a 408, all from real calls; and an attempt's start, visible or
        // only held, on a usable network or not, and its end: unchanged, either epoch grown, visibility or validation
        // gained, or either lost with no epoch grown
        val fixture = Fixture()
        fixture.answer = { throw socketTimeout() }
        val noResponse = fixture.failure { S3Call.PUT.send(fixture.own) }
        val response = fixture.failure(S3Call.PUT, s3Response(500))
        val requestTimeout =
            fixture.failure(S3Call.PUT, s3Response(400, s3ErrorXml("RequestTimeout", REQUEST_TIMEOUT_MESSAGE)))
        val proxyTimeout = fixture.failure(S3Call.GET, s3Response(408))
        val ends = mapOf<String, (RunGate) -> RunGate>(
            "unchanged" to { it },
            "grant epoch grown" to { it.with(it.grant.copy(epoch = it.grant.epoch + 1)) },
            "network epoch grown" to { it.with(it.network.copy(epoch = it.network.epoch + 1)) },
            "made visible" to { it.with(it.grant.copy(visible = true)) },
            "validated" to { it.with(it.network.copy(validated = true)) },
            "hidden, no epoch grown" to { it.with(it.grant.copy(visible = false)) },
            "unvalidated, no epoch grown" to { it.with(it.network.copy(validated = false)) }
        )
        val keepsCountable = setOf("unchanged", "made visible", "validated")
        val policy = RetryPolicy(fixedRandom(0.5))

        // When / Then: S3's response counts whatever the attempt was; no response and a request timeout count only for
        // an attempt visible and usable from its start to its end, with neither epoch changed (G2)
        val failures = mapOf(
            "no response" to noResponse,
            "S3's 500" to response,
            "S3's RequestTimeout" to requestTimeout,
            "a 408" to proxyTimeout
        )
        listOf(true, false).forEach { visible ->
            listOf(true, false).forEach { usable ->
                ends.forEach { (change, end) ->
                    val start = gate(visible = visible, usable = usable)
                    val countable = RunGate.countable(start, end(start))
                    failures.forEach { (kind, failure) ->
                        withClue("visible=$visible usable=$usable $change $kind") {
                            val budget = RetryBudget()
                            val decision = policy.decide(failure, S3Action.UPLOAD, countable, budget)
                            val counted = kind == "S3's 500" || (visible && usable && change in keepsCountable)
                            (decision as RetryDecision.RetryAfter).counted shouldBe counted
                            budget.transient shouldBe if (counted) 1 else 0
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `the devices' orderings of a failure and the network's block are uncounted`() = runTest(timeout = 100.seconds) {
        // Given: what the devices' attempts failed with, from real calls: an open socket the platform aborted (spike
        // S2's and S6's shape) and S3's RequestTimeout at a thaw (S8); and the states the monitors post, each epoch
        // grown as their then() grows it
        val fixture = Fixture()
        fixture.answer = { throw okHttpFailure(SocketException("Software caused connection abort")) }
        val aborted = fixture.failure { S3Call.PUT.send(fixture.own) }
        val timedOut =
            fixture.failure(S3Call.PUT, s3Response(400, s3ErrorXml("RequestTimeout", REQUEST_TIMEOUT_MESSAGE)))
        val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)
        val blocked = usable.then(available = true, validated = true, blocked = true)
        val visible = GrantState(visible = true, holdAttached = false, epoch = 0)
        val held = GrantState(visible = false, holdAttached = true, epoch = 1)
        val orderings = mapOf(
            // S6, under Doze and battery saver while hidden: the socket error up to 9 ms before
            // onBlockedStatusChanged(true), so the attempt ends before the block reaches the gate
            "hidden, the failure before the block" to (RunGate(held, usable) to RunGate(held, usable)),
            // And the order S2 measured, the callback 1-13 ms first
            "hidden, the block before the failure" to (RunGate(held, usable) to RunGate(held, blocked)),
            // S6's HOME runs: a visible start, the block 0-52 ms before onActivityStopped, and the failure 5-30 s later
            "visible, the block at HOME before the activity stop" to (
                RunGate(visible, usable) to
                    RunGate(visible, blocked).with(visible.then(visible = false, holdAttached = false))
                )
        )
        val policy = RetryPolicy(fixedRandom(0.5))

        // When / Then: each is uncounted, whichever failure, so it backs off and never fails (G2, unchanged)
        orderings.forEach { (ordering, ends) ->
            val (start, end) = ends
            mapOf("aborted" to aborted, "RequestTimeout" to timedOut).forEach { (kind, failure) ->
                withClue("$ordering, $kind") {
                    val countable = RunGate.countable(start, end)
                    countable shouldBe false
                    val budget = RetryBudget()
                    (policy.decide(failure, S3Action.UPLOAD, countable, budget) as RetryDecision.RetryAfter)
                        .counted shouldBe false
                    budget.transient shouldBe 0
                }
            }
        }
    }

    @Test
    fun `the pure tests' S3 failures carry, classify and map as real ones do`() = runTest(timeout = 100.seconds) {
        // Given: the S3 failures RetryPolicyTest builds, and the same answers to real calls, S3's message included
        val fixture = Fixture()
        fun xml(status: Int, code: String) = s3Response(status, s3ErrorXml(code, "S3's message for $code"))
        val pairs = listOf(
            s3Failure(500) to s3Response(500),
            s3Failure(502) to s3Response(502),
            s3Failure(504) to s3Response(504),
            s3Failure(503) to s3Response(503),
            s3Failure(408) to s3Response(408),
            s3Failure(429) to s3Response(429),
            s3Failure(400, "Throttling") to xml(400, "Throttling"),
            s3Failure(503, "SlowDown") to xml(503, "SlowDown"),
            s3Failure(503, "InternalError") to xml(503, "InternalError"),
            s3Failure(400, "ExpiredToken") to xml(400, "ExpiredToken"),
            s3Failure(400, "TokenRefreshRequired") to xml(400, "TokenRefreshRequired"),
            s3Failure(403, "RequestTimeTooSkewed") to xml(403, "RequestTimeTooSkewed"),
            s3Failure(400, "RequestExpired") to xml(400, "RequestExpired"),
            s3Failure(403, "RequestInTheFuture") to xml(403, "RequestInTheFuture"),
            s3Failure(403, "AccessDenied") to xml(403, "AccessDenied"),
            s3Failure(404, "NoSuchKey") to xml(404, "NoSuchKey"),
            requestTimeout() to s3Response(400, s3ErrorXml("RequestTimeout", REQUEST_TIMEOUT_MESSAGE))
        )

        // When / Then: both carry S3's message and request ID alike, classify alike, and map to the same leaf, texts,
        // status, code and request ID
        pairs.forEach { (built, answer) ->
            withClue(answer.status) {
                val real = fixture.failure(S3Call.HEAD.takeIf { answer.body.contentLength == 0L } ?: S3Call.GET, answer)
                val realMetadata = real.error.shouldBeInstanceOf<S3Exception>().sdkErrorMetadata
                built.sdkErrorMetadata.errorMessage shouldBe realMetadata.errorMessage
                built.sdkErrorMetadata.requestId shouldBe realMetadata.requestId
                RetryPolicy.classify(failed(built)) shouldBe RetryPolicy.classify(real)
                val builtError = RetryPolicy.mapped(failed(built), S3Action.UPLOAD)
                val realError = RetryPolicy.mapped(real, S3Action.UPLOAD)
                builtError::class shouldBe realError::class
                builtError.message shouldBe realError.message
                builtError.recoverySuggestion shouldBe realError.recoverySuggestion
                builtError.statusCode shouldBe realError.statusCode
                builtError.s3ErrorCode shouldBe realError.s3ErrorCode
                (builtError.cause as RedactedCause).requestId shouldBe (realError.cause as RedactedCause).requestId
            }
        }
    }
}
