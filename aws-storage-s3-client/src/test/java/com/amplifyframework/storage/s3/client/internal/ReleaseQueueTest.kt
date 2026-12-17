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
package com.amplifyframework.storage.s3.client.internal

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.support.ManualReleaseQueue
import com.amplifyframework.storage.s3.client.support.RecordingControl
import com.amplifyframework.storage.s3.client.support.snapshot
import io.kotest.assertions.fail
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.lang.ref.Reference
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** How the coordinator learns that an operation was released (D36), and what keeps one from it (G8). */
@OptIn(ExperimentalCoroutinesApi::class)
class ReleaseQueueTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val stalled = AmplifyS3TransferException("The upload stalled.", "Start the upload again.")

    @Test
    fun `the GC's queue asks for a timed poll, since a collection comes with no input`() {
        // Given / When / Then: the coordinator polls such a queue every 10 s while a transfer that isn't persisted runs
        // (D36); a test's manual queue, whose releases come with an input, asks for one only when timed as the GC's is
        GcReleaseQueue().needsTimedPoll shouldBe true
        ManualReleaseQueue().needsTimedPoll shouldBe false
        ManualReleaseQueue(timed = true).needsTimedPoll shouldBe true
    }

    @Test
    fun `a manual release does what a collection does, once`() {
        // Given: two tracked operations
        val queue = ManualReleaseQueue()
        val kept = failedOperation<Int>(stalled)
        val dropped = failedOperation<Int>(stalled)
        val keptRef = queue.track(TransferId(kept.transferId), kept)
        val droppedRef = queue.track(TransferId(dropped.transferId), dropped)
        val before = queue.poll()

        // When: one is released, twice
        queue.release(droppedRef.id)
        queue.release(droppedRef.id)

        // Then: only it reads null, and one poll reports it, once
        before.shouldBeEmpty()
        droppedRef.get() shouldBe null
        keptRef.get() shouldBeSameInstanceAs kept
        queue.poll() shouldBe listOf(droppedRef.id)
        queue.poll().shouldBeEmpty()
    }

    @Test
    fun `one poll reports every operation released since the last one, and the next reports none`() {
        // Given: three tracked operations, which the test holds
        val queue = GcReleaseQueue()
        val operations = List(3) { failedOperation<Int>(stalled) }
        val refs = operations.map { queue.track(TransferId(it.transferId), it) }
        val before = queue.poll()

        // When: each reference is cleared and enqueued, as a collection does
        refs.forEach { (it as Reference<*>).enqueue() }

        // Then: one poll reports all three, the next none, and each reference reads null
        before.shouldBeEmpty()
        queue.poll() shouldContainExactlyInAnyOrder refs.map { it.id }
        queue.poll().shouldBeEmpty()
        refs.map { it.isLive() } shouldBe listOf(false, false, false)
    }

    @Test
    fun `a pending result or a running collector keeps its operation, and a dropped one is released once`() =
        runTest(timeout = 50.seconds) {
            // Given: three transfers whose operations the queue tracks and the test never holds: one whose result()
            // is pending, one being collected, and one dropped at once. The test keeps each returned reference to the
            // end, as the coordinator's entries will: the JVM never reports one that is itself unreachable
            val queue = GcReleaseQueue()
            val delivery = TransferDelivery(StandardTestDispatcher(testScheduler))
            val (awaited, collected, dropped) = List(3) {
                TransferHandle<Int>(TransferId.random(), snapshot(WAITING), RecordingControl(), delivery)
            }
            val refs = ConcurrentHashMap<TransferId, OperationRef>()
            val track = { handle: TransferHandle<Int> ->
                S3Operation(handle).also { refs[handle.id] = queue.track(handle.id, it) }
            }
            val results = mutableListOf<Result<Int, AmplifyS3Exception>>()
            val seen = mutableListOf<S3TransferProgress>()
            val awaiter = launch { results += track(awaited).result() }
            val collector = launch { track(collected).progress.collect { seen += it } }
            track(dropped)
            runCurrent()

            // When: the GC runs until it has released the dropped operation
            val released = mutableListOf<TransferId>()
            collectGarbageUntil {
                released += queue.poll()
                dropped.id in released
            }

            // Then: only the dropped one was released, and only its reference reads null
            seen shouldBe listOf(snapshot(WAITING))
            released shouldBe listOf(dropped.id)
            refs.getValue(dropped.id).isLive() shouldBe false
            refs.getValue(awaited.id).isLive() shouldBe true
            refs.getValue(collected.id).isLive() shouldBe true

            // When: both transfers finish, so the result returns and the collection completes
            awaited.finish(Result.Success(1), snapshot(COMPLETED, 100))
            collected.finish(Result.Success(2), snapshot(COMPLETED, 100))
            awaiter.join()
            collector.join()

            // Then: they are released too, each once
            collectGarbageUntil {
                released += queue.poll()
                released.size >= 3
            }
            released shouldContainExactlyInAnyOrder listOf(dropped.id, awaited.id, collected.id)
            results shouldBe listOf(Result.Success(1))
            seen shouldBe listOf(snapshot(WAITING), snapshot(COMPLETED, 100))
            refs.values.map { it.isLive() } shouldBe listOf(false, false, false)
        }

    // Reads the reference in a frame of its own, so no operation lingers in the test's frame for the GC to find.
    private fun OperationRef.isLive() = get() != null

    // A failure means the JVM ignored System.gc(), something holds an operation, or a reference itself was dropped.
    private fun collectGarbageUntil(done: () -> Boolean) {
        repeat(50) {
            System.gc()
            Thread.sleep(10)
            if (done()) return
        }
        fail("50 collections didn't release every operation that nothing holds.")
    }
}
