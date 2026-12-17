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

import app.cash.turbine.test
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.PAUSED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.internal.TransferCommand.CANCEL
import com.amplifyframework.storage.s3.client.internal.TransferCommand.PAUSE
import com.amplifyframework.storage.s3.client.internal.TransferCommand.RESUME
import com.amplifyframework.storage.s3.client.internal.TransferDelivery
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.failedOperation
import com.amplifyframework.storage.s3.client.support.RecordingControl
import com.amplifyframework.storage.s3.client.support.inCancelledCaller
import com.amplifyframework.storage.s3.client.support.snapshot
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The public operation forwards to its handle; Swift's S3OperationTests ported. */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
class S3OperationTest {

    @Test
    fun `an operation reads its transferId, each snapshot's state, its progress and its result from its handle`() =
        runTest(timeout = 10.seconds) {
            // Given: an operation on a waiting transfer
            val id = TransferId("4f9d6c1e-0b7a-4c55-9a3e-2f1b8d7c6e5a")
            val delivery = TransferDelivery(StandardTestDispatcher(testScheduler))
            val handle = TransferHandle<S3UploadResult>(id, snapshot(WAITING), RecordingControl(), delivery)
            val operation = S3Operation(handle)
            val uploaded = S3UploadResult(S3Item(path = "public/a.jpg", size = 100, eTag = "\"etag\""))

            // When / Then: the state follows each snapshot, and the flow gets each, then completes after the final one
            operation.progress.test {
                awaitItem() shouldBe snapshot(WAITING)
                operation.state shouldBe WAITING
                handle.publish(snapshot(IN_PROGRESS, 40))
                operation.state shouldBe IN_PROGRESS
                awaitItem() shouldBe snapshot(IN_PROGRESS, 40)
                handle.publish(snapshot(PAUSED, 40))
                operation.state shouldBe PAUSED
                awaitItem() shouldBe snapshot(PAUSED, 40)
                handle.finish(Result.Success(uploaded), snapshot(COMPLETED, 100))
                operation.state shouldBe COMPLETED
                awaitItem() shouldBe snapshot(COMPLETED, 100)
                awaitComplete()
            }

            // Then: the result is the handle's, and so is the ID, the same on every read
            operation.result() shouldBeSuccess uploaded
            operation.transferId shouldBe id.value
            operation.transferId shouldBeSameInstanceAs operation.transferId
        }

    @Test
    fun `a caller of result() that is cancelled while it waits leaves the transfer and the other caller alone`() =
        runTest(timeout = 10.seconds) {
            // Given: two coroutines waiting for the result of an operation in progress
            val control = RecordingControl()
            val delivery = TransferDelivery(StandardTestDispatcher(testScheduler))
            val handle = TransferHandle<Int>(TransferId.random(), snapshot(IN_PROGRESS, 40), control, delivery)
            val operation = S3Operation(handle)
            var thrown: Throwable? = null
            val leaving = launch {
                try {
                    operation.result()
                } catch (e: CancellationException) {
                    thrown = e
                    throw e
                }
            }
            val staying = async { operation.result() }
            runCurrent()

            // When: one of them is cancelled
            leaving.cancelAndJoin()

            // Then: it threw CancellationException, and nothing reached the transfer
            thrown.shouldBeInstanceOf<CancellationException>()
            operation.state shouldBe IN_PROGRESS
            control.commands.shouldBeEmpty()
            control.taken.shouldBeEmpty()

            // When / Then: the transfer finishes, and the other caller gets the result and takes it
            handle.finish(Result.Success(7), snapshot(COMPLETED, 100)) shouldBe true
            staying.await() shouldBeSuccess 7
            control.taken shouldBe listOf(handle.id)
        }

    @Test
    fun `an operation's controls send their commands through its handle, in order, until it finishes`() {
        // Given: an operation on a transfer in progress
        val control = RecordingControl()
        val delivery = TransferDelivery(StandardTestDispatcher())
        val handle = TransferHandle<S3UploadResult>(TransferId.random(), snapshot(IN_PROGRESS, 10), control, delivery)
        val operation = S3Operation(handle)

        // When: each control, the finish, then each control again
        operation.pause()
        operation.resume()
        operation.cancel()
        val cancelled = AmplifyS3CancelledException("The transfer was cancelled.", "Start the transfer again.")
        handle.finish(Result.Failure(cancelled), snapshot(CANCELLED, 10))
        operation.pause()
        operation.resume()
        operation.cancel()

        // Then: three commands with the transfer's ID, and none after the finish
        control.commands.map { it.id to it.command } shouldBe listOf(
            handle.id to PAUSE,
            handle.id to RESUME,
            handle.id to CANCEL
        )
    }

    @Test
    fun `an already-failed operation is finished at creation`() = runTest(timeout = 10.seconds) {
        // Given: two operations that failed at the call, as a closed client's transfer APIs return them
        val closed = AmplifyS3ConfigurationException(
            "This AmplifyS3Client is closed.",
            "Create a new AmplifyS3Client, and use it instead of this one."
        )
        val operation = failedOperation<S3UploadResult>(closed)
        val other = failedOperation<S3UploadResult>(closed, totalBytes = 3)

        // When: its controls are used, and its progress and result are read twice
        operation.pause()
        operation.resume()
        operation.cancel()
        repeat(2) {
            operation.progress.toList() shouldBe listOf(S3TransferProgress(0, null, FAILED))
            operation.result() shouldBeFailure closed
        }

        // Then: it stays failed, the other shows its total, and each has a transferId of its own, a lower-case UUID
        operation.state shouldBe FAILED
        other.progress.toList() shouldBe listOf(S3TransferProgress(0, 3, FAILED))
        UUID.fromString(operation.transferId).toString() shouldBe operation.transferId
        operation.transferId shouldNotBe other.transferId

        // And: such a handle refuses a second finish
        val handle = TransferHandle.failed<Int>(closed, totalBytes = null)
        handle.finish(Result.Success(1), snapshot(COMPLETED, 100)) shouldBe false
        handle.snapshot shouldBe S3TransferProgress(0, null, FAILED)
        handle.result() shouldBeFailure closed
    }

    @Test
    fun `an already-failed operation's result needs no delivery, so a cancelled caller gets it at once`() =
        runTest(timeout = 10.seconds) {
            // Given: an already-failed operation whose delivery lane never runs
            val closed = AmplifyS3ConfigurationException("This AmplifyS3Client is closed.", "Create a new client.")
            val lane = TransferDelivery(StandardTestDispatcher(TestCoroutineScheduler()))
            val operation = S3Operation(TransferHandle.failed<Int>(closed, totalBytes = null, delivery = lane))

            // When: a cancelled coroutine asks for its result, twice
            val outcomes = List(2) { inCancelledCaller { operation.result() } }

            // Then: each call returned the failure, with nothing to wait for
            outcomes shouldBe List(2) { Result.Failure(closed) }
        }
}
