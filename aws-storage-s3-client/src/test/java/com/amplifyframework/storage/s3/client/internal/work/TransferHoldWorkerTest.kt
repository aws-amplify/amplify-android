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
package com.amplifyframework.storage.s3.client.internal.work

import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkInfo.State.ENQUEUED
import androidx.work.WorkInfo.State.FAILED
import androidx.work.WorkInfo.State.RUNNING
import androidx.work.WorkInfo.State.SUCCEEDED
import androidx.work.WorkManager
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.internal.coordinator.HoldControl
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.TestWorkManager
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.settle
import com.amplifyframework.storage.s3.client.support.waitingTransfer
import com.amplifyframework.storage.s3.client.support.workManagerTest
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The hold work under real WorkManager (§7): `WorkManagerTestInitHelper`, synchronous executors, `TestDriver` for
 * constraints and stops, and a test `Clock` on WorkManager's `Configuration`, so its post-stop backoff is WorkManager's
 * own. WorkManager builds [TransferHoldWorker] by its class name each run.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class TransferHoldWorkerTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private lateinit var work: TestWorkManager

    @Before
    fun setUp() {
        work = TestWorkManager()
    }

    @After
    fun tearDown() = work.close()

    @Test
    fun `WorkManager builds the worker by its class name, and its run attaches, is let go idle and succeeds`() =
        workManagerTest(work) { engine ->
            // Given: a persisted transfer, for which the coordinator enqueued the scope's hold work
            val transfer = engine.waitingTransfer()
            settle()
            val enqueued = work.infos().single()
            enqueued.state shouldBe ENQUEUED
            enqueued.tags shouldContainAll setOf("amplify-s3", "amplify-s3-7854079d79d63ca3")

            // When: its network is there, so WorkManager starts it, building the worker by its class name
            work.driver.setAllConstraintsMet(enqueued.id)
            settle()

            // Then: the run attached here
            work.infos().single().state shouldBe RUNNING
            engine.coordinator.snapshot().hold.runs.map { it.id } shouldBe listOf(enqueued.id)

            // When: the transfer is cancelled, and 5 s pass
            transfer.operation.cancel()
            settle()
            advanceTimeBy(5_000)
            settle()

            // Then: the run was let go idle, its work SUCCEEDED, and it detached
            work.infos().single().state shouldBe SUCCEEDED
            engine.coordinator.snapshot().hold.runs.shouldBeEmpty()
        }

    @Test
    fun `a stop detaches the run, its work goes back to ENQUEUED, and its next run attaches again`() =
        workManagerTest(work) { engine ->
            // Given: a run attached for a persisted transfer, a minute old: its worker's count is 0, and WorkManager
            // shows 1 while it runs
            engine.waitingTransfer()
            settle()
            val id = work.infos().single().id
            work.driver.setAllConstraintsMet(id)
            settle()
            engine.coordinator.snapshot().hold.runs.single().attempt shouldBe 0
            work.infos().single().runAttemptCount shouldBe 1
            work.advance(1.minutes)

            // When: WorkManager stops it
            work.driver.stopRunningWorkWithReason(id, WorkInfo.STOP_REASON_TIMEOUT)
            settle()

            // Then: it detached; its work is ENQUEUED, one attempt counted and due now, so it was left as it is
            engine.coordinator.snapshot().hold.run {
                runs.shouldBeEmpty()
                mode shouldBe HoldControl.Mode.REQUESTED
            }
            work.infos().single().run {
                this.id shouldBe id
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 1
            }

            // When: WorkManager runs it again
            work.driver.setAllConstraintsMet(id)
            settle()

            // Then: the same work attached again, its worker counting the stopped run, and WorkManager shows one more
            // while it runs: the relation that tells a stopped run's work from WorkManager's re-run of it
            engine.coordinator.snapshot().hold.runs.single().run {
                this.id shouldBe id
                attempt shouldBe 1
            }
            work.infos().single().run {
                state shouldBe RUNNING
                runAttemptCount shouldBe 2
            }
        }

    // On API 31, where a first run is expedited, so the REPLACE's request not being expedited is the coordinator's
    // doing.
    @Test
    @Config(sdk = [31])
    fun `nine stops 10 minutes apart leave 9 attempts and a run 128 minutes on, which a plain REPLACE replaces`() =
        workManagerTest(work) { engine ->
            // Given: the hold work of a persisted transfer, enqueued at the clock's start, expedited as a first run
            engine.waitingTransfer()
            settle()
            val first = work.infos().single()
            val enqueuedAt = work.clock.timeMillis
            checkNotNull(work.spec(first.id)).expedited shouldBe true

            // When: WorkManager runs and stops it nine times, each run 10 minutes long, as JobScheduler's window is
            repeat(9) { round ->
                work.driver.setAllConstraintsMet(first.id)
                settle()
                engine.coordinator.snapshot().hold.runs.map { it.id } shouldBe listOf(first.id)
                work.advance(10.minutes)
                work.driver.stopRunningWorkWithReason(first.id, WorkInfo.STOP_REASON_TIMEOUT)
                // WorkManager resets the work at once; the coordinator hears of the last stop only below.
                if (round < 8) settle()
            }

            // Then: before the coordinator hears of the ninth stop, WorkManager counts 9 attempts, and waits until
            // 30 s × 2^8 after the enqueue, which a stop never moves
            val stopped = work.infos().single()
            stopped.id shouldBe first.id
            stopped.state shouldBe ENQUEUED
            stopped.runAttemptCount shouldBe 9
            stopped.nextScheduleTimeMillis shouldBe enqueuedAt + 128.minutes.inWholeMilliseconds

            // When: the coordinator hears of it
            settle()

            // Then: its query replaced the work with a fresh request that isn't expedited, its count reset
            val replaced = work.infos().single()
            replaced.id shouldNotBe first.id
            replaced.state shouldBe ENQUEUED
            replaced.runAttemptCount shouldBe 0
            checkNotNull(work.spec(replaced.id)).expedited shouldBe false
        }

    @Test
    fun `a cancellation that isn't a stop retries the work, which WorkManager never fails`() =
        workManagerTest(work) { engine ->
            // Given: a run attached for a persisted transfer
            engine.waitingTransfer()
            settle()
            val id = work.infos().single().id
            work.driver.setAllConstraintsMet(id)
            settle()

            // When: its outcome is cancelled, as a bug would, while WorkManager hasn't stopped it
            engine.coordinator.snapshot().hold.runs.single().outcome.cancel()
            settle()

            // Then: the worker returned retry, never FAILED, and the coordinator left the work to WorkManager's
            // backoff: the same work, ENQUEUED, one attempt counted
            work.infos().single().run {
                this.id shouldBe id
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 1
            }
            engine.coordinator.snapshot().hold.mode shouldBe HoldControl.Mode.REQUESTED
        }

    @Test
    fun `hold work whose data is malformed fails`() = workManagerTest(work) { engine ->
        // Given: the scope's hold work with data of a newer format, as a later version could have saved
        val request = OneTimeWorkRequestBuilder<TransferHoldWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag(HoldWorkData.TAG)
            .addTag(HoldWorkData.scopeTag(photos.hash16))
            .setInputData(
                Data.Builder().putAll(HoldWorkData.encode(photos)).putInt(HoldWorkData.VERSION_KEY, 2).build()
            )
            .build()
        work.workManager.enqueueUniqueWork(HoldWorkData.uniqueName(photos.hash16), ExistingWorkPolicy.REPLACE, request)
            .result.get()

        // When: WorkManager runs it
        work.driver.setAllConstraintsMet(request.id)
        settle()

        // Then: it FAILED, and no coordinator was built for it
        work.infos().single().state shouldBe FAILED
        engine.runtime.registry.all.shouldBeEmpty()
    }

    @Test
    fun `a run WorkManager started itself attaches to a coordinator it builds, with no client, and ends idle`() =
        workManagerTest(work) { engine ->
            // Given: the scope's hold work, as an earlier process enqueued it, and no coordinator yet
            val request = holdRequest(photos, expedited = false)
            work.workManager.enqueueUniqueWork(
                HoldWorkData.uniqueName(photos.hash16),
                ExistingWorkPolicy.REPLACE,
                request
            )
                .result.get()
            engine.runtime.registry.all.shouldBeEmpty()

            // When: WorkManager runs it
            work.driver.setAllConstraintsMet(request.id)
            settle()

            // Then: the worker built the scope's coordinator, and attached in Idle, asking WorkManager nothing
            engine.runtime.registry.all.map { it.scope } shouldBe listOf(photos)
            engine.coordinator.snapshot().hold.run {
                runs.map { it.id } shouldBe listOf(request.id)
                querying shouldBe false
            }

            // When: 5 s pass with nothing runnable
            advanceTimeBy(5_000)
            settle()

            // Then: it ended idle
            work.infos().single().state shouldBe SUCCEEDED
        }

    @Test
    fun `a WorkManager that can't be had fails saved transfers as misconfigured, logged once, until it is found`():
        TestResult {
        // Given: a scheduler whose first two getInstance calls throw, as a damaged work database's open does, naming
        // the database's path
        val calls = AtomicInteger()
        val logger = RecordingLogger()
        val scheduler = {
            WorkManagerHoldScheduler(
                work.context,
                logger,
                instance = { context ->
                    if (calls.getAndIncrement() < 2) throw IllegalStateException("Cannot open $DATABASE_PATH")
                    WorkManager.getInstance(context)
                },
                runsWorkers = { _, _ -> true }
            )
        }
        return workManagerTest(work, scheduler) { engine ->
            // When: two persisted transfers are submitted, one after the other
            val failed = List(2) {
                val saved = engine.waitingTransfer()
                settle()
                saved
            }

            // Then: each failed with the configuration error before it started, nothing was enqueued, and it was
            // logged once, naming no path
            failed.forEach {
                it.operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ConfigurationException>()
            }
            work.infos().shouldBeEmpty()
            logger.messages.count { (level, text) -> level == LogLevel.Warn && "not initialized" in text } shouldBe 1
            logger.messages.filter { DATABASE_PATH in it.second }.shouldBeEmpty()

            // When: the next need comes
            engine.waitingTransfer()
            settle()

            // Then: getInstance was asked again and succeeded, and the hold work was enqueued
            calls.get() shouldBe 3
            work.infos().single().state shouldBe ENQUEUED
        }
    }

    private companion object {
        const val DATABASE_PATH = "/data/user/0/com.example/no_backup/androidx.work.workdb"
    }
}
