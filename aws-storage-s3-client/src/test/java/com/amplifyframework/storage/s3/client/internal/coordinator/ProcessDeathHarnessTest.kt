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
package com.amplifyframework.storage.s3.client.internal.coordinator

import androidx.work.WorkInfo.State.ENQUEUED
import androidx.work.WorkInfo.State.RUNNING
import androidx.work.WorkInfo.State.SUCCEEDED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.PAUSED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.ProcessDeathHarness
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.videos
import com.amplifyframework.storage.s3.client.support.waitsFor
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/** The process-death harness's core (§7 rule 6): a kill at an input boundary, and what the next process finds. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProcessDeathHarnessTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a kill at an input boundary keeps exactly the acknowledged writes, and the next process loads them`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process with a persisted transfer whose first record is saved and whose attempt runs,
            // and a second transfer whose submit the pump hasn't applied
            val directory = folder.newFolder()
            val harness = ProcessDeathHarness(directory, testScheduler)
            val first = harness.start()
            first.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val running = first.submit(first.machine(persists = true), persisted = true)
            advanceUntilIdle()
            first.submit(first.machine(persists = true), persisted = true)

            // When: the process dies there; a second starts a second later, warms the scope up, runs a transfer to its
            // end without taking its result, and dies with its pause of a third sent but not yet applied
            harness.kill(first)
            advanceTimeBy(1_000)
            val second = harness.start()
            second.transport.script(PUT, putSucceeds(), waitsFor(CompletableDeferred(), putSucceeds()))
            second.coordinator.warmStart()
            val finished = second.submit(second.machine(persists = true), persisted = true)
            advanceUntilIdle()
            val loadedBySecond = second.coordinator.snapshot().reattach
            advanceTimeBy(1_000)
            val paused = second.submit(second.machine(persists = true), persisted = true)
            advanceUntilIdle()
            paused.operation.pause()
            harness.kill(second)
            val third = harness.start()
            third.coordinator.warmStart()
            advanceUntilIdle()
            val loadedByThird = third.coordinator.snapshot().reattach
            harness.killAll()

            // Then: the second found the first's saved transfer alone; the third found it, the finished one kept for
            // listTransfers, and the third transfer as last saved, in progress; the file says the same
            loadedBySecond shouldBe Reattach.Done(epoch = 1, loaded = listOf(running.id))
            finished.handle.state shouldBe COMPLETED
            loadedByThird shouldBe Reattach.Done(epoch = 1, loaded = listOf(running.id, finished.id, paused.id))
            val store = sqliteStore(directory)
            store.load().map { it.record.id to it.record.status } shouldBe listOf(
                running.id to TransferStatus.IN_PROGRESS,
                finished.id to TransferStatus.COMPLETED,
                paused.id to TransferStatus.IN_PROGRESS
            )
            store.close()
        }

    @Test
    fun `a kill drops the writes its pumps queued and no writer made, in every scope`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process with a persisted transfer in each of two scopes, whose first records are saved and
            // whose attempts run
            val directory = folder.newFolder()
            val harness = ProcessDeathHarness(directory, testScheduler)
            val first = harness.start()
            first.transport.script(
                PUT,
                waitsFor(CompletableDeferred(), putSucceeds()),
                waitsFor(CompletableDeferred(), putSucceeds())
            )
            val photo = first.submit(first.machine(persists = true), persisted = true)
            val video = first.submit(
                first.machine(persists = true),
                persisted = true,
                coordinator = first.runtime.registry.coordinator(videos)
            )
            advanceUntilIdle()

            // When: both are paused, and the pumps apply the pauses, queueing their writes; the process dies before
            // either writer runs, and a second process warms both scopes up
            photo.operation.pause()
            video.operation.pause()
            yield()
            val statesAtTheKill = listOf(photo.handle.state, video.handle.state)
            harness.kill(first)
            val second = harness.start()
            val coordinators = listOf(photos, videos).map { second.runtime.registry.coordinator(it) }
            coordinators.forEach { it.warmStart() }
            advanceUntilIdle()
            val loaded = coordinators.map { it.snapshot().reattach }
            harness.killAll()

            // Then: each pause was applied before the kill, yet neither paused write was made: the next process loads
            // each transfer as its first record left it, in progress, and so do the files
            statesAtTheKill shouldBe listOf(PAUSED, PAUSED)
            loaded shouldBe listOf(
                Reattach.Done(epoch = 1, loaded = listOf(photo.id)),
                Reattach.Done(epoch = 1, loaded = listOf(video.id))
            )
            listOf(photos to photo.id, videos to video.id).forEach { (scope, id) ->
                val store = sqliteStore(directory, scope)
                store.load().map { Triple(it.record.id, it.record.revision, it.record.status) } shouldBe
                    listOf(Triple(id, 1L, TransferStatus.IN_PROGRESS))
                store.close()
            }
        }

    @Test
    fun `a kill leaves the hold work ENQUEUED, and a run in the next process attaches and loads the store`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process with a runnable persisted transfer, whose hold run attached
            val harness = ProcessDeathHarness(folder.newFolder(), testScheduler)
            val first = harness.start()
            val saved = first.submit(first.machine(persists = true, startsAttempt = false), persisted = true)
            advanceUntilIdle()
            val run = checkNotNull(first.holds).start()
            advanceUntilIdle()
            harness.work.infos(photos).single().state shouldBe RUNNING

            // When: the process dies mid-run
            harness.kill(first)

            // Then: WorkManager's next start finds the work ENQUEUED, its one attempt counted
            harness.work.infos(photos).single().run {
                id shouldBe run
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 1
            }

            // When: 30 s on, WorkManager runs it in a second process, which has no client
            advanceTimeBy(30_000)
            val second = harness.start()
            checkNotNull(second.holds).start()
            advanceUntilIdle()

            // Then: the run built the scope's coordinator and loaded the saved transfer for reattach; with nothing
            // rebuilt to run, it ended idle once the debounce passed
            second.coordinator.snapshot().reattach shouldBe Reattach.Done(epoch = 1, loaded = listOf(saved.id))
            harness.work.infos(photos).single().state shouldBe SUCCEEDED
            harness.killAll()
        }
}
