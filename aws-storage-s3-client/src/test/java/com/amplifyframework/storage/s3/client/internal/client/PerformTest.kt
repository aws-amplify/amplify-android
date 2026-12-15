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
import aws.smithy.kotlin.runtime.collections.emptyAttributes
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.credentials.AwsCredentials
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.AmplifyS3NotFoundException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.support.CancellationGate
import com.amplifyframework.storage.s3.client.support.CapturingHttpEngine
import com.amplifyframework.storage.s3.client.support.asThrown
import com.amplifyframework.storage.s3.client.support.headTestObject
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
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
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

    private val action = "get the object's properties"

    @Test
    fun `a failure of the app's credentials provider is a credentials error with what it threw as the cause`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that throws, and a client whose requests reach a capturing engine
            val failure = IllegalStateException("The session of user@example.com expired.")
            val engine = CapturingHttpEngine()
            val client = testClient(engine = engine, credentials = AwsCredentialsProvider { throw failure })
            val own = client.core.context.clients.client("us-east-1", accelerate = false)

            // When: the client's own request runs in perform, and the app's s3Client request outside it
            val error = shouldThrow<AmplifyS3CredentialsException> { perform(action) { own.headTestObject() } }
            val direct = shouldThrow<IllegalStateException> { client.s3Client.headTestObject() }

            // Then: the SDK asked the provider in the calling coroutine, where perform's recorder saw the failure;
            // s3Client's caller gets the provider's own error; nothing was sent
            error.message shouldBe "The credentials provider could not provide credentials."
            error.recoverySuggestion shouldBe
                "Check the credentials provider passed to AmplifyS3Client; the cause is the error it threw."
            error.cause shouldBeSameInstanceAs failure
            direct.asThrown() shouldBeSameInstanceAs failure
            engine.requests.shouldBeEmpty()
        }

    @Test
    fun `any other failure is an unknown error with a redacted cause, decided by the provider's last call`() =
        runTest(timeout = 10.seconds) {
            // Given: a provider that fails only its first call, and an engine that fails every request with a message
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
                perform(action) {
                    shouldThrow<IllegalStateException> { own.headTestObject() }
                    own.headTestObject()
                }
            }

            // Then: the provider's later success cleared its failure, so the engine's failure is unknown, and its
            // message reaches neither the texts nor the stack trace
            error.message shouldBe "The client could not get the object's properties."
            error.recoverySuggestion shouldBe "Retry the operation."
            error.cause.shouldBeInstanceOf<RedactedCause>()
            error.stackTraceToString() shouldNotContain "/data/user/0"
            engine.requests.size shouldBe calls - 1
        }

    @Test
    fun `a call that fails once its caller is cancelled ends in the cancellation, as in Swift`() =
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
                perform(action) {
                    typedGate.pass()
                    throw AmplifyS3NotFoundException("The object does not exist.", "Check the path.")
                }
            }
            val provider = providerGate.endWhenCancelled(this) {
                perform(action) { own.presignGetObject(request, 15.minutes) }
            }

            // Then: neither caller gets the error the call threw, nor the credentials error the recorder would give
            typed.shouldBeInstanceOf<CancellationException>()
            provider.shouldBeInstanceOf<CancellationException>()
        }

    @Test
    fun `a value, an AmplifyS3Exception and a CancellationException pass through`() = runTest(timeout = 10.seconds) {
        // Given
        val typed = AmplifyS3NotFoundException("The object does not exist.", "Check the path.")
        val cancelled = CancellationException("cancelled")

        // When / Then
        perform(action) { 42 } shouldBe 42
        shouldThrow<AmplifyS3NotFoundException> { perform(action) { throw typed } } shouldBeSameInstanceAs typed
        shouldThrow<CancellationException> { perform(action) { throw cancelled } }.asThrown() shouldBeSameInstanceAs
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
