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

import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.servesHeld
import com.amplifyframework.storage.s3.client.support.submitDownload
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * A downloadData whose operation the app lets go of (D36, G8), with the GC's own release queue: one that nothing holds
 * is cancelled once the GC collects its operation, since nothing could get its result, while a pending `result()` or a
 * progress collector keeps it running. Bounded GC loops, as PR 15's release test runs them.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
class DownloadDataReleaseTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private class Started(
        val awaited: TransferHandle<S3DownloadDataResult>,
        val collected: TransferHandle<S3DownloadDataResult>,
        val dropped: TransferHandle<S3DownloadDataResult>,
        val result: Deferred<Result<S3DownloadDataResult, AmplifyS3Exception>>,
        val collector: Job
    )

    // Not suspending, so no frame of the test keeps an operation: the result's waiter holds the first, the collector
    // the second, and nothing the third.
    private fun TestScope.startThree(engine: EngineHarness, seen: MutableList<S3TransferState>): Started {
        val downloads = List(3) { engine.submitDownload() }
        val awaitedOperation = downloads[0].operation
        val collectedOperation = downloads[1].operation
        return Started(
            awaited = downloads[0].handle,
            collected = downloads[1].handle,
            dropped = downloads[2].handle,
            result = async { awaitedOperation.result() },
            collector = launch { collectedOperation.progress.collect { seen += it.state } }
        )
    }

    // Collects garbage and lets the coordinator's 10 s release poll run until [done]; a failure means something held
    // the operation, or the JVM ignored System.gc().
    private fun TestScope.collectGarbageUntil(done: () -> Boolean) {
        repeat(50) {
            System.gc()
            Thread.sleep(10)
            advanceTimeBy(10_001.milliseconds)
            runCurrent()
            if (done()) return
        }
        error("50 collections didn't release the download that nothing holds.")
    }

    @Test
    fun `a download nothing holds is cancelled once collected, and an awaited or collected one runs on`() =
        engineTest(gcReleases = true, timeout = 50.seconds) { engine ->
            // Given: three downloads whose GetObjects hold after 10 bytes: one whose result is awaited, one whose
            // progress is collected, and one whose operation is dropped at once
            val gates = List(3) { CompletableDeferred<Unit>() }
            gates.forEach { engine.transport.script(GET, servesHeld(wholeObject(100), objectBytes(100), 10, it)) }
            val seen = mutableListOf<S3TransferState>()
            val started = startThree(engine, seen)
            runCurrent()

            // When: the GC runs until the dropped one is released
            collectGarbageUntil { started.dropped.state == CANCELLED }

            // Then: only the dropped one was cancelled, its GetObject too; the others run on
            started.awaited.state shouldBe IN_PROGRESS
            started.collected.state shouldBe IN_PROGRESS
            engine.transport.calls[2].cancelled.shouldBeTrue()

            // When: the others' bodies arrive
            gates.take(2).forEach { it.complete(Unit) }
            runCurrent()

            // Then: the awaited result and the collected progress both end completed
            started.result.await().shouldBeSuccess().data.data.size shouldBe 100
            started.collector.join()
            seen.last() shouldBe COMPLETED
            started.collected.state shouldBe COMPLETED
        }

    @Test
    fun `result() called on a temporary operation completes under forced GC`() =
        engineTest(gcReleases = true, timeout = 50.seconds) { engine ->
            // Given: a download whose GetObject holds, whose result is awaited on the operation as a temporary, as
            // client.downloadData(path).result() does
            val gate = CompletableDeferred<Unit>()
            val bytes = objectBytes(100)
            engine.transport.script(GET, servesHeld(wholeObject(100), bytes, 10, gate))
            var handle: TransferHandle<S3DownloadDataResult>? = null
            val result = async { engine.submitDownload().also { handle = it.handle }.operation.result() }
            runCurrent()

            // When: the GC runs and the release poll comes ten times while it waits
            repeat(10) {
                System.gc()
                Thread.sleep(10)
                advanceTimeBy(10_001.milliseconds)
                runCurrent()
            }
            val whileWaiting = checkNotNull(handle).state
            gate.complete(Unit)
            runCurrent()

            // Then: the pending result() kept its operation, so the download ran on and completed (G8)
            whileWaiting shouldBe IN_PROGRESS
            result.await().shouldBeSuccess().data.data shouldBe bytes
        }
}
