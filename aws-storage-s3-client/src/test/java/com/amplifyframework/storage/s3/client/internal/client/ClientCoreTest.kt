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

import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.failedOperation
import com.amplifyframework.storage.s3.client.support.CancellationGate
import com.amplifyframework.storage.s3.client.support.asThrown
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.mockk
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ClientCoreTest {
    private val core = ClientCore(mockk(), mockk(), ClientLifecycle(), ClientDependencies(logger = mockk()), mockk())
    private val invalid = AmplifyS3ValidationException("The path is empty.", "Pass a key.")

    // A foreign error whose message names a local path, which no text or stack trace may repeat.
    private fun foreign() = IllegalStateException("Can't read /data/user/0/com.example/files/a.txt")

    @Test
    fun `a request returns its value, and an AmplifyS3Exception as its failure`() = runTest(timeout = 10.seconds) {
        // Given / When / Then
        core.request { "value" } shouldBeSuccess "value"
        core.request<String> { throw invalid } shouldBeFailure invalid
    }

    @Test
    fun `a request's other exceptions are unknown errors, and only a CancellationException propagates`() =
        runTest(timeout = 10.seconds) {
            // Given
            val cancelled = CancellationException("cancelled")

            // When
            val error = core.request<String> { throw foreign() }.shouldBeFailure().error

            // Then: an unknown error with a redacted cause, and the cancellation unchanged
            error.shouldBeUnexpected("java.lang.IllegalStateException")
            val thrown = shouldThrow<CancellationException> { core.request<String> { throw cancelled } }
            thrown.asThrown() shouldBeSameInstanceAs cancelled
        }

    @Test
    fun `a request whose caller is cancelled ends in the cancellation, even when its body then fails`() =
        runTest(timeout = 10.seconds) {
            // Given: bodies that fail after their caller is cancelled, with a typed error and with a foreign one
            val failures = listOf(invalid, foreign())

            // When: each runs in a request whose caller is cancelled while the body waits at a gate that ignores it
            val thrown = failures.map { failure ->
                val gate = CancellationGate()
                gate.endWhenCancelled(this) {
                    core.request<String> {
                        gate.pass()
                        throw failure
                    }
                }
            }

            // Then: each caller ends in a CancellationException, not a failure
            thrown.zip(failures).forEach { (error, failure) ->
                withClue(failure) { error.shouldBeInstanceOf<CancellationException>() }
            }
        }

    @Test
    fun `a transfer that fails to start returns an operation that has already failed`() =
        runTest(timeout = 10.seconds) {
            // Given: a start that returns an operation, and starts that throw a typed error, a foreign error and a
            // CancellationException, which never cancels a transfer's caller
            val started = failedOperation<S3UploadResult>(invalid)

            // When
            val returned = core.transfer { started }
            val typed = core.transfer<S3UploadResult>(totalBytes = 3) { throw invalid }
            val other = core.transfer<S3UploadResult>(totalBytes = 3) { throw foreign() }
            val cancelled = core.transfer<S3UploadResult> { throw CancellationException("cancelled") }

            // Then: the started operation as it is; the failures as operations that failed, with the total given,
            // and the other errors, the CancellationException included, as unknown errors with a redacted cause
            returned shouldBeSameInstanceAs started
            typed.result() shouldBeFailure invalid
            typed.progress.toList() shouldBe listOf(S3TransferProgress(0, 3, S3TransferState.FAILED))
            other.result().shouldBeFailure().error.shouldBeUnexpected("java.lang.IllegalStateException")
            other.progress.toList() shouldBe listOf(S3TransferProgress(0, 3, S3TransferState.FAILED))
            cancelled.result().shouldBeFailure().error.shouldBeUnexpected("java.util.concurrent.CancellationException")
        }

    // The unknown error for an exception of class [className]: fixed texts, and a cause that names only the class.
    private fun AmplifyS3Exception.shouldBeUnexpected(className: String) {
        shouldBeInstanceOf<AmplifyS3UnknownException>()
        message shouldBe "The client failed unexpectedly."
        recoverySuggestion shouldBe "Retry the operation."
        cause.shouldBeInstanceOf<RedactedCause>().className shouldBe className
        stackTraceToString() shouldNotContain "/data/user/0"
    }
}
