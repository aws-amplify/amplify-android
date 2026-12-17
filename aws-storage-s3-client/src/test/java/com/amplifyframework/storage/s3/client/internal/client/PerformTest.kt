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
package com.amplifyframework.storage.s3.client.internal.client

import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.sdk.kotlin.services.s3.presigners.presignGetObject
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProviderException
import aws.smithy.kotlin.runtime.collections.emptyAttributes
import aws.smithy.kotlin.runtime.http.HttpException
import aws.smithy.kotlin.runtime.http.operation.AttemptTimeoutException
import aws.smithy.kotlin.runtime.http.operation.CallTimeoutException
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3NotFoundException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.support.CancellationGate
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.S3Call
import com.amplifyframework.storage.s3.client.support.SignallingBackoff
import com.amplifyframework.storage.s3.client.support.asThrown
import com.amplifyframework.storage.s3.client.support.headTestObject
import com.amplifyframework.storage.s3.client.support.s3ErrorXml
import com.amplifyframework.storage.s3.client.support.s3Response
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.IOException
import java.net.UnknownHostException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** How perform and the recording credentials provider classify a call's failure; the SDK cases need Robolectric. */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(RobolectricTestRunner::class)
class PerformTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val action = S3Action.GET_PROPERTIES
    private val logger = RecordingLogger()

    // Runs [body] in a child of [scope], and returns what it threw once [cancelWhen] has returned and it is cancelled.
    private suspend fun CoroutineScope.cancelled(cancelWhen: suspend () -> Unit, body: suspend () -> Unit): Throwable? {
        var thrown: Throwable? = null
        val caller = launch {
            try {
                body()
            } catch (e: Throwable) {
                thrown = e
            }
        }
        cancelWhen()
        caller.cancelAndJoin()
        return thrown
    }

    @Test
    fun `a failure of the app's credentials provider is a credentials error with what it threw as the cause`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that throws, and a client whose requests reach a capturing engine
            val failure = IllegalStateException("The session of user@example.com expired.")
            val engine = CapturingHttpEngine()
            val client = testClient(engine = engine, credentials = AwsCredentialsProvider { throw failure })
            val own = client.core.context.clients.client("us-east-1", accelerate = false)

            // When: the client's own request runs in perform, and the app's s3Client request outside it
            val error = shouldThrow<AmplifyS3CredentialsException> { perform(action, logger) { own.headTestObject() } }
            val direct = shouldThrow<IllegalStateException> { client.s3Client.headTestObject() }

            // Then: the SDK asked the provider in the calling coroutine, where perform's recorder saw the failure;
            // s3Client's caller gets the provider's own error; nothing was sent; the debug line names the classes only
            error.message shouldBe "The credentials provider could not provide credentials."
            error.recoverySuggestion shouldBe
                "Check the credentials provider passed to AmplifyS3Client; the cause is the error it threw."
            error.cause shouldBeSameInstanceAs failure
            direct.asThrown() shouldBeSameInstanceAs failure
            engine.requests.shouldBeEmpty()
            logger.messages shouldBe listOf(
                LogLevel.Debug to "Could not get the object's properties: AmplifyS3CredentialsException, cause " +
                    "java.lang.IllegalStateException."
            )
            logger.causes shouldBe listOf(null)
        }

    @Test
    fun `a recorded provider failure wins over the SDK's exception types and an AmplifyS3Exception, as in Swift`() =
        runTest(timeout = 10.seconds) {
            // Given: the app's provider throwing the SDK's CredentialsProviderException, one throwing an
            // AmplifyS3Exception, as a test double can, and a call that throws its own after the provider failed
            val sdkTyped = CredentialsProviderException("No credentials in the profile.")
            val ownTyped = AmplifyS3NotFoundException("The object does not exist.", "Check the path.")
            val providerFailure = IllegalStateException("expired")
            val (sdkTypedClient, ownTypedClient, failingClient) = listOf(sdkTyped, ownTyped, providerFailure).map {
                testClient(credentials = AwsCredentialsProvider { throw it })
                    .core.context.clients.client("us-east-1", accelerate = false)
            }

            suspend fun failure(call: suspend () -> Unit) =
                shouldThrow<AmplifyS3Exception> { perform(action, logger) { call() } }

            // When
            val sdkTypedError = failure { sdkTypedClient.headTestObject() }
            val ownTypedError = failure { ownTypedClient.headTestObject() }
            val laterError = failure {
                shouldThrow<IllegalStateException> { failingClient.headTestObject() }
                throw AmplifyS3NotFoundException("The object does not exist.", "Check the path.")
            }

            // Then: each is a credentials error for the client's provider, with what that provider threw as the cause
            listOf(sdkTypedError to sdkTyped, ownTypedError to ownTyped, laterError to providerFailure)
                .forEach { (error, thrown) ->
                    error.shouldBeInstanceOf<AmplifyS3CredentialsException>()
                    error.recoverySuggestion shouldBe
                        "Check the credentials provider passed to AmplifyS3Client; the cause is the error it threw."
                    error.cause shouldBeSameInstanceAs thrown
                }
        }

    @Test
    fun `a provider that the SDK's attempt or call timeout cancels gives the timeout, not a credentials error`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that waits until it is cancelled, behind an attempt timeout and behind a call timeout
            val credentials = AwsCredentialsProvider<AwsCredentials> { awaitCancellation() }
            val attemptEngine = CapturingHttpEngine()
            val callEngine = CapturingHttpEngine()
            fun own(engine: CapturingHttpEngine, options: AmplifyS3ClientOptions) =
                testClient(engine = engine, options = options, credentials = credentials)
                    .core.context.clients.client("us-east-1", accelerate = false)
            val attempt = own(attemptEngine, AmplifyS3ClientOptions { configureClient { attemptTimeout = 1.seconds } })
            val call = own(callEngine, AmplifyS3ClientOptions { configureClient { callTimeout = 1.seconds } })

            // When: each runs in perform, its caller active throughout
            val attemptError = shouldThrow<AmplifyS3Exception> { perform(action, logger) { attempt.headTestObject() } }
            val callError = shouldThrow<AmplifyS3Exception> { perform(action, logger) { call.headTestObject() } }

            // Then: the SDK's timeout cancelled the provider, so it isn't the provider's failure; nothing was sent
            listOf(attemptError, callError).forEach {
                it.shouldBeInstanceOf<AmplifyS3UnknownException>()
                it.message shouldBe "The request to S3 timed out."
            }
            attemptError.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe
                AttemptTimeoutException::class.java.name
            callError.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe CallTimeoutException::class.java.name
            attemptEngine.requests.shouldBeEmpty()
            callEngine.requests.shouldBeEmpty()
        }

    @Test
    fun `any other failure is mapped, decided by the provider's last call`() = runTest(timeout = 10.seconds) {
        // Given: a provider that fails only its first call, and an engine that fails every request with an I/O error
        // naming a local path
        var calls = 0
        val credentials = AwsCredentialsProvider<AwsCredentials> {
            if (calls++ == 0) throw IllegalStateException("expired")
            AwsCredentials.Static("AKIDEXAMPLE", "secret")
        }
        val engine = CapturingHttpEngine { throw IOException("Can't read /data/user/0/com.example/files/a.txt") }
        val own = testClient(engine = engine, credentials = credentials).core.context.clients
            .client("us-east-1", accelerate = false)

        // When: one perform makes a call the provider fails, then one the engine fails
        val error = shouldThrow<AmplifyS3UnknownException> {
            perform(action, logger) {
                shouldThrow<IllegalStateException> { own.headTestObject() }
                own.headTestObject()
            }
        }

        // Then: the provider's later success cleared its failure, so the engine's failure is a network error, and its
        // message reaches neither the texts nor the stack trace
        error.message shouldBe "A network problem stopped the request. It may not have reached S3."
        error.recoverySuggestion shouldBe "Check the network connection, then retry the operation."
        error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.io.IOException"
        error.stackTraceToString() shouldNotContain "/data/user/0"
        engine.requests.size shouldBe calls - 1
    }

    @Test
    fun `a provider's own CancellationException while its caller is active is a credentials error`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that gives up with its own CancellationException, such as a timeout inside it
            val gaveUp = CancellationException("The provider gave up.")
            val engine = CapturingHttpEngine()
            val own = testClient(engine = engine, credentials = AwsCredentialsProvider { throw gaveUp })
                .core.context.clients.client("us-east-1", accelerate = false)

            // When
            val error = shouldThrow<AmplifyS3CredentialsException> { perform(action, logger) { own.headTestObject() } }

            // Then: decided by the caller, which is still active, not by the exception's type; nothing was sent
            error.cause shouldBeSameInstanceAs gaveUp
            currentCoroutineContext().isActive shouldBe true
            engine.requests.shouldBeEmpty()
        }

    @Test
    fun `a provider that ends with its caller's cancellation ends in the caller's CancellationException`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that waits until it is cancelled, as one does that honours cancellation
            val reached = CompletableDeferred<Unit>()
            val engine = CapturingHttpEngine()
            val own = testClient(
                engine = engine,
                credentials = AwsCredentialsProvider {
                    reached.complete(Unit)
                    awaitCancellation()
                }
            ).core.context.clients.client("us-east-1", accelerate = false)

            // When: the caller is cancelled while the provider waits
            val thrown = cancelled({ reached.await() }) { perform(action, logger) { own.headTestObject() } }

            // Then: the cancellation, not a credentials error, and nothing sent or logged
            thrown.shouldBeInstanceOf<CancellationException>()
            engine.requests.shouldBeEmpty()
            logger.messages.shouldBeEmpty()
        }

    @Test
    fun `a call that fails once its caller is cancelled ends in the cancellation, and the hidden failure is logged`() =
        runTest(timeout = 10.seconds) {
            // Given: a call that throws a typed error after its caller is cancelled, and a presigner whose credentials
            // provider, which can't be cancelled, fails after its caller is cancelled
            val typedGate = CancellationGate()
            val providerGate = CancellationGate()
            val credentials = AwsCredentialsProvider<AwsCredentials> {
                providerGate.pass()
                throw IllegalStateException("expired")
            }
            val own = testClient(credentials = credentials).core.context.clients.client("us-east-1", accelerate = false)
            val request = GetObjectRequest {
                bucket = testConfiguration.bucket
                key = "a.txt"
            }

            // When: each runs in perform, its caller cancelled while it waits at its gate
            val typed = typedGate.endWhenCancelled(this) {
                perform(action, logger) {
                    typedGate.pass()
                    throw AmplifyS3NotFoundException("The object does not exist.", "Check the path.")
                }
            }
            val provider = providerGate.endWhenCancelled(this) {
                perform(action, logger) { own.presignGetObject(request, 15.minutes) }
            }

            // Then: neither caller gets the error the call threw, nor the credentials error the recorder would give;
            // each failure that hid is logged at debug
            typed.shouldBeInstanceOf<CancellationException>()
            provider.shouldBeInstanceOf<CancellationException>()
            logger.messages shouldBe listOf(
                LogLevel.Debug to "Could not get the object's properties: cancelled, after AmplifyS3NotFoundException.",
                LogLevel.Debug to "Could not get the object's properties: cancelled, after " +
                    "AmplifyS3CredentialsException, cause java.lang.IllegalStateException."
            )
            logger.causes shouldBe listOf(null, null)
        }

    @Test
    fun `a cancel while the request waits for S3 ends in the caller's CancellationException`() =
        runTest(timeout = 10.seconds) {
            // Given: an engine that holds the request until it is cancelled
            val reached = CompletableDeferred<Unit>()
            val engine = CapturingHttpEngine {
                reached.complete(Unit)
                awaitCancellation()
            }
            val own = testClient(engine = engine).core.context.clients.client("us-east-1", accelerate = false)

            // When: the caller is cancelled mid-request
            val thrown = cancelled({ reached.await() }) { perform(action, logger) { own.headTestObject() } }

            // Then
            thrown.shouldBeInstanceOf<CancellationException>()
            engine.requests.size shouldBe 1
            logger.messages.shouldBeEmpty()
        }

    @Test
    fun `a cancel during the SDK's retry backoff ends in the caller's CancellationException, with no retry`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 throttling every request, and the SDK's own backoff, which signals when a retry waits
            val backoff = SignallingBackoff()
            val engine = CapturingHttpEngine { s3Response(503, s3ErrorXml("SlowDown", "Reduce your request rate.")) }
            val client = testClient(
                engine = engine,
                options = AmplifyS3ClientOptions { configureClient { retryStrategy { delayProvider = backoff } } }
            )
            val own = client.core.context.clients.client("us-east-1", accelerate = false)

            // When: the caller is cancelled while the first retry waits
            val thrown = cancelled({ backoff.entered.await() }) { perform(action, logger) { S3Call.GET.send(own) } }

            // Then: the cancellation, after one request; the throttled response never reached perform
            thrown.shouldBeInstanceOf<CancellationException>()
            backoff.entered.await() shouldBe 1
            engine.requests.size shouldBe 1
            logger.messages.shouldBeEmpty()
        }

    @Test
    fun `each failure is logged once at debug, with S3's status, code, request ID and cause classes but no key`() =
        runTest(timeout = 10.seconds) {
            // Given: S3 refusing a read of a private key with its same-account message, which names the object's ARN,
            // and an engine whose host lookup fails, naming the bucket's host
            val key = "private/us-east-1:abcd/photo.jpg"
            val message = "User: arn:aws:sts::123456789012:assumed-role/authRole/CognitoIdentityCredentials is not " +
                "authorized to perform: s3:GetObject on resource: \"arn:aws:s3:::my-app-bucket/$key\""
            val refusing = testClient(
                engine = CapturingHttpEngine { s3Response(403, s3ErrorXml("AccessDenied", message)) },
                logger = logger
            ).core
            val host = "my-app-bucket.s3.us-east-1.amazonaws.com"
            val lookupFails = testClient(
                engine = CapturingHttpEngine { throw HttpException(UnknownHostException(host), retryable = true) },
                logger = logger
            ).core

            // When: each call runs in its client's own perform
            listOf(refusing, lookupFails).forEach { core ->
                val own = core.context.clients.client("us-east-1", accelerate = false)
                shouldThrow<Exception> { core.perform(action) { S3Call.GET.send(own, key) } }
            }

            // Then: one line each in the clients' logger, naming every class of the redacted cause chain, and no
            // throwable, which a log sink would print with its message
            logger.messages shouldBe listOf(
                LogLevel.Debug to "Could not get the object's properties: AmplifyS3AccessDeniedException, HTTP 403 " +
                    "AccessDenied, request REQXML, cause aws.sdk.kotlin.services.s3.model.S3Exception.",
                LogLevel.Debug to "Could not get the object's properties: AmplifyS3UnknownException, cause " +
                    "aws.smithy.kotlin.runtime.http.HttpException < java.net.UnknownHostException."
            )
            logger.causes shouldBe listOf(null, null)
        }

    @Test
    fun `a value, an AmplifyS3Exception and a CancellationException pass through`() = runTest(timeout = 10.seconds) {
        // Given
        val typed = AmplifyS3NotFoundException("The object does not exist.", "Check the path.")
        val cancelled = CancellationException("cancelled")

        // When / Then
        perform(action, logger) { 42 } shouldBe 42
        shouldThrow<AmplifyS3NotFoundException> { perform(action, logger) { throw typed } } shouldBeSameInstanceAs
            typed
        shouldThrow<CancellationException> {
            perform(action, logger) { throw cancelled }
        }.asThrown() shouldBeSameInstanceAs
            cancelled
    }

    @Test
    fun `the recording provider throws what the app's provider throws, and records only inside a recorder`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that fails its first two calls
            val failure = IllegalStateException("expired")
            var calls = 0
            val provider = RecordingCredentialsProvider(
                AwsCredentialsProvider {
                    if (calls++ < 2) throw failure
                    AwsCredentials.Static("AKIDEXAMPLE", "secret")
                }
            )
            val recorder = CredentialsRecorder()

            // When: one call without a recorder, then a failing and a succeeding call with one
            val outside = shouldThrow<IllegalStateException> { provider.resolve(emptyAttributes()) }
            val afterFailure = withContext(recorder) {
                shouldThrow<IllegalStateException> { provider.resolve(emptyAttributes()) }
                recorder.lastFailure
            }
            val credentials = withContext(recorder) { provider.resolve(emptyAttributes()) }

            // Then: the error is the provider's own, the same instance; the recorder saw the failure, and the success
            // cleared it
            outside shouldBeSameInstanceAs failure
            afterFailure shouldBeSameInstanceAs failure
            recorder.lastFailure.shouldBeNull()
            credentials.accessKeyId shouldBe "AKIDEXAMPLE"
        }
}
