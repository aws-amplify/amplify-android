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

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkInfo.State.ENQUEUED
import androidx.work.WorkInfo.State.FAILED
import androidx.work.WorkInfo.State.RUNNING
import androidx.work.WorkInfo.State.SUCCEEDED
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.internal.coordinator.HoldControl
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeHoldScheduler
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.TestWorkManager
import com.amplifyframework.storage.s3.client.support.construct
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.puts
import com.amplifyframework.storage.s3.client.support.register
import com.amplifyframework.storage.s3.client.support.savedUpload
import com.amplifyframework.storage.s3.client.support.settle
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.waitingTransfer
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.storage.s3.client.support.workManagerTest
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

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

    @get:Rule
    val folder = TemporaryFolder()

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
    fun `a cancellation that isn't a stop retries the work, never failing it, and its detach replaces the backoff`() =
        workManagerTest(work) { engine ->
            // Given: a run attached for a persisted transfer
            engine.waitingTransfer()
            settle()
            val id = work.infos().single().id
            work.driver.setAllConstraintsMet(id)
            settle()

            // When: its outcome is cancelled, as a bug would, while WorkManager hasn't stopped it
            engine.coordinator.snapshot().hold.runs.single().outcome.cancel()

            // Then: the worker returned retry, never failure: WorkManager backs the same work off, one attempt counted
            work.infos().single().run {
                this.id shouldBe id
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 1
                nextScheduleTimeMillis shouldBe work.clock.timeMillis + 30_000
            }

            // When: the coordinator hears of the detach
            settle()

            // Then: it asked about the work at once rather than leave it to that backoff, and replaced it with a fresh
            // request, due now
            work.infos().single().run {
                (this.id == id) shouldBe false
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 0
            }
            engine.coordinator.snapshot().hold.mode shouldBe HoldControl.Mode.REQUESTED
        }

    @Test
    fun `the app's cancelAllWork then pruneWork leaves no work, which the stop's query takes for the app's cancel`() =
        workManagerTest(work) { engine ->
            // Given: a run attached for a persisted transfer
            engine.waitingTransfer()
            settle()
            val id = work.infos().single().id
            work.driver.setAllConstraintsMet(id)
            settle()
            engine.coordinator.snapshot().hold.runs.map { it.id } shouldBe listOf(id)

            // When: the app cancels all its work and prunes it at once, so the prune deletes the cancelled work before
            // the query that follows the run's stop reads it, on WorkManager's serial executor (spike S14)
            work.workManager.cancelAllWork().result.get()
            work.workManager.pruneWork().result.get()
            settle()

            // Then: the run detached, and its query found no work at all, which only the app's cancel and prune leave
            // after a stop: the cancel is respected, so nothing was enqueued, as a minute on still shows
            work.infos().shouldBeEmpty()
            engine.coordinator.snapshot().hold.run {
                runs.shouldBeEmpty()
                mode shouldBe HoldControl.Mode.CANCELLED_BY_APP
            }
            advanceTimeBy(60_000)
            settle()
            work.infos().shouldBeEmpty()

            // When: a runnable transition comes, a bind
            engine.coordinator.bind(testContext())
            settle()

            // Then: the cancel ended, and the hold work was enqueued again
            work.infos().single().state shouldBe ENQUEUED
            engine.coordinator.snapshot().hold.mode shouldBe HoldControl.Mode.REQUESTED
        }

    // On API 31, where the worker reads each stop's reason.
    @Test
    @Config(sdk = [31])
    fun `every stop takes the same path whatever its reason, a detach and a query that leaves the due work alone`() =
        workManagerTest(work) { engine ->
            // Given: the hold work of a persisted transfer
            engine.waitingTransfer()
            settle()
            val id = work.infos().single().id
            listOf(
                WorkInfo.STOP_REASON_TIMEOUT,
                WorkInfo.STOP_REASON_DEVICE_STATE,
                WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY,
                WorkInfo.STOP_REASON_CANCELLED_BY_APP
            ).forEachIndexed { round, reason ->
                withClue("reason $reason") {
                    // Given: its run attached, 10 minutes on, so the work is due again after the stop
                    work.driver.setAllConstraintsMet(id)
                    settle()
                    engine.coordinator.snapshot().hold.runs.map { it.id } shouldBe listOf(id)
                    work.advance(10.minutes)

                    // When: WorkManager stops it for this reason: a window or an expedited budget (3), Doze from
                    // JobScheduler (4), WorkManager's own stop at a network block (7), or the app's cancel (1)
                    work.driver.stopRunningWorkWithReason(id, reason)
                    settle()

                    // Then: it detached and logged the reason, and the query found the same work due, so it left it
                    // to WorkManager and enqueued nothing
                    engine.coordinator.snapshot().hold.run {
                        runs.shouldBeEmpty()
                        mode shouldBe HoldControl.Mode.REQUESTED
                    }
                    work.infos().single().run {
                        this.id shouldBe id
                        state shouldBe ENQUEUED
                        runAttemptCount shouldBe round + 1
                    }
                    engine.logger.messages.count { "stopped a hold run for reason $reason." in it.second } shouldBe 1
                }
            }
        }

    // On API 30, where the worker reads no reason, so JobScheduler's own reason never reaches the engine.
    @Test
    @Config(sdk = [30])
    fun `a stop below API 31 reaches the engine with no reason, and takes the same path`() =
        workManagerTest(work) { engine ->
            // Given: a run attached for a persisted transfer, a minute old
            engine.waitingTransfer()
            settle()
            val id = work.infos().single().id
            work.driver.setAllConstraintsMet(id)
            settle()
            work.advance(1.minutes)

            // When: WorkManager stops it with the unknown reason JobScheduler gives on API 30
            work.driver.stopRunningWorkWithReason(id, WorkInfo.STOP_REASON_UNKNOWN)
            settle()

            // Then: it detached, its stop logged with no reason, and the due work was left to WorkManager
            engine.coordinator.snapshot().hold.run {
                runs.shouldBeEmpty()
                mode shouldBe HoldControl.Mode.REQUESTED
            }
            work.infos().single().run {
                this.id shouldBe id
                state shouldBe ENQUEUED
            }
            engine.logger.messages.map { it.second }.filter { "stopped a hold run" in it } shouldBe
                listOf("Transfer coordinator 7854079d79d63ca3: WorkManager stopped a hold run.")
        }

    @Test
    fun `work an app's WorkerFactory fails to build is FAILED before it runs, which a query logs once`(): TestResult {
        // Given: an app WorkerFactory that throws for every class, as one that doesn't return null for workers it
        // doesn't create can (spike S14)
        work.close()
        work = TestWorkManager(workerFactory = ThrowingFactory)
        val logger = RecordingLogger()
        return workManagerTest(work, { work.scheduler(logger) }) { engine ->
            // When: a persisted transfer's hold work is enqueued, and WorkManager runs it
            engine.waitingTransfer()
            settle()
            work.driver.setAllConstraintsMet(work.infos().single().id)
            settle()

            // Then: WorkManager FAILED it at runAttemptCount 0, its worker never built, and nothing attached
            work.infos().single().run {
                state shouldBe FAILED
                runAttemptCount shouldBe 0
            }
            engine.coordinator.snapshot().hold.runs.shouldBeEmpty()

            // When: two runnable transitions come, each of which replaces the work, which WorkManager runs
            repeat(2) {
                engine.coordinator.bind(testContext())
                settle()
                work.driver.setAllConstraintsMet(work.infos().single().id)
                settle()
            }

            // Then: each query found the work FAILED before its worker ran; that was logged once, as a warning that
            // names the factory and no bucket, key or path, and each new work failed the same way
            val warned = logger.messages.filter { (level, text) -> level == LogLevel.Warn && "WorkerFactory" in text }
            warned.size shouldBe 1
            ("my-photos" in warned.single().second) shouldBe false
            work.infos().single().run {
                state shouldBe FAILED
                runAttemptCount shouldBe 0
            }
        }
    }

    @Test
    fun `a run attached through the worker stays RUNNING through forced collections, which fail an unpinned worker`() =
        workManagerTest(work) { engine ->
            // Given: a run attached through the worker WorkManager built, of which the test holds no reference, and a
            // control worker that awaits a deferred nothing else references, as spike S14's unpinned one did
            val hold = attachedRun(engine)
            val control = OneTimeWorkRequestBuilder<UnpinnedWorker>().build()
            work.workManager.enqueue(control).result.get()
            work.driver.setAllConstraintsMet(control.id)
            settle()
            work.state(control.id) shouldBe RUNNING

            // When: the JVM collects until a sentinel is gone, and runs the finalizers that collection queued until
            // the control's failure shows
            collectGarbage { work.state(control.id) == FAILED }
            settle()

            // Then: the control's future was collected, so WorkManager FAILed it past its doWork, as on a device; the
            // hold's is reachable from the runtime, so WorkManager still awaits it, its work RUNNING, its run attached
            work.state(control.id) shouldBe FAILED
            work.awaitsWorker(hold) shouldBe true
            work.state(hold) shouldBe RUNNING
            engine.coordinator.snapshot().hold.runs.map { it.id } shouldBe listOf(hold)
        }

    // On API 31, where a run grants by the network WorkManager gave it (API 28+).
    @Test
    @Config(sdk = [31])
    fun `the worker tells its run whether WorkManager gave it a network, as only a JobScheduler start does`() =
        workManagerTest(work) { engine ->
            // Given: a persisted transfer, which wants the hold
            val transfer = engine.waitingTransfer()
            settle()

            // When: a run of the scope's hold work runs with a network, as SystemJobService gives one, and another with
            // none, as GreedyScheduler gives
            val results = listOf(ShadowNetwork.newInstance(1), null).map { network ->
                val worker = TestListenableWorkerBuilder.from(work.context, TransferHoldWorker::class.java)
                    .setInputData(HoldWorkData.encode(photos))
                    .setTags(FakeHoldScheduler.tags(photos).toList())
                    .apply { network?.let(::setNetwork) }
                    .build()
                val result = async { worker.doWork() }
                settle()

                // Then: its run attached, saying whether it had one
                engine.coordinator.snapshot().hold.runs.single { it.id == worker.id }.startedWithNetwork shouldBe
                    (network != null)
                result
            }

            // When: the transfer ends, and 5 s pass
            transfer.operation.cancel()
            settle()
            advanceTimeBy(5_000)
            settle()

            // Then: both runs were let go idle
            results.map { it.await() } shouldBe List(2) { ListenableWorker.Result.success() }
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
            val warned = logger.messages.filter { (level, text) -> level == LogLevel.Warn && "not initialized" in text }
            warned.size shouldBe 1
            // It names the crash an initialization later than Application.onCreate risks (spike S14).
            ("can crash the app" in warned.single().second) shouldBe true
            logger.messages.filter { DATABASE_PATH in it.second }.shouldBeEmpty()

            // When: the next need comes
            engine.waitingTransfer()
            settle()

            // Then: getInstance was asked again and succeeded, and the hold work was enqueued
            calls.get() shouldBe 3
            work.infos().single().state shouldBe ENQUEUED
        }
    }

    // On API 31, where the REPLACE a bind makes is expedited.
    @Test
    @Config(sdk = [31])
    fun `a headless run with no client retries at its bind wait's end, and a later client's bind replaces the work`() =
        workManagerTest(work) { engine ->
            // Given: an upload an earlier process saved, no client of its bucket, and the scope's hold work that
            // WorkManager kept, which it starts, building the worker by its class name
            val saved = savedUpload(folder.newFile("photo.jpg").apply { writeBytes(ByteArray(100)) })
            engine.store.seed(saved)
            work.workManager.enqueueUniqueWork(
                HoldWorkData.uniqueName(photos.hash16),
                ExistingWorkPolicy.REPLACE,
                holdRequest(photos, expedited = false)
            ).result.get()
            val kept = work.infos().single().id
            work.driver.setAllConstraintsMet(kept)
            settle()
            val attached = engine.coordinator.snapshot().hold.runs.map { it.id }

            // When: the run's 10 s bind wait passes with no client
            advanceTimeBy(10_000)
            settle()

            // Then: the worker returned retry, so WorkManager keeps the work ENQUEUED, one attempt counted, its next
            // run 30 s on by WorkManager's own clock, and nothing was sent
            attached shouldBe listOf(kept)
            work.infos().single().run {
                id shouldBe kept
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 1
                nextScheduleTimeMillis shouldBe work.clock.timeMillis + 30_000
            }
            engine.coordinator.snapshot().hold.runs.shouldBeEmpty()
            engine.transport.calls.shouldBeEmpty()

            // When: a client of the bucket registers, and its PutObject succeeds
            engine.transport.script(PUT, putSucceeds())
            engine.register(engine.context)
            settle()

            // Then: the upload was sent and completed, and the bind's query found the work backing off and replaced it
            // with a new one, expedited, its count reset
            engine.coordinator.snapshot().keptResults.getValue(saved.id).shouldBeInstanceOf<Result.Success<*>>()
            val replaced = work.infos().single()
            replaced.id shouldNotBe kept
            replaced.state shouldBe ENQUEUED
            replaced.runAttemptCount shouldBe 0
            checkNotNull(work.spec(replaced.id)).expedited shouldBe true
        }

    // On API 31, where the REPLACE the re-query makes is expedited.
    @Test
    @Config(sdk = [31])
    fun `a warm start that resumes a saved upload before WorkManager is initialized warns of nothing, and holds it`():
        TestResult {
        // Given: an upload an earlier process saved, its store file there, and WorkManager that the app initializes
        // later in Application.onCreate than its client's warm start asks for it (D53)
        val initialized = AtomicBoolean(false)
        val logger = RecordingLogger()
        val scheduler = {
            WorkManagerHoldScheduler(
                work.context,
                logger,
                instance = { context ->
                    check(initialized.get()) { "WorkManager is not initialized properly." }
                    WorkManager.getInstance(context)
                },
                runsWorkers = { _, _ -> true }
            )
        }
        return workManagerTest(work, scheduler, storeExists = { true }) { engine ->
            engine.store.seed(savedUpload(folder.newFile("photo.jpg").apply { writeBytes(ByteArray(100)) }))
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))

            // When: the client is built and its warm start runs, and the app then initializes WorkManager
            engine.construct()
            settle()
            val afterTheWarmStart = engine.coordinator.snapshot().hold
            initialized.set(true)

            // Then: the warm start's load resumed the upload, which raised the hold; its query found no WorkManager,
            // logged at debug as the two probes were, and asks again in 30 s
            engine.transport.puts() shouldHaveSize 1
            afterTheWarmStart.wanted shouldBe true
            afterTheWarmStart.mode shouldBe HoldControl.Mode.IDLE
            afterTheWarmStart.retryAt shouldBe 30_000_000_000L
            logger.messages shouldBe List(3) {
                LogLevel.Debug to "WorkManager is not initialized yet (java.lang.IllegalStateException)."
            }
            work.infos().shouldBeEmpty()

            // When: the 30 s pass
            advanceTimeBy(30_000)
            settle()

            // Then: the re-query found WorkManager and enqueued the hold work, expedited, and nothing warned
            checkNotNull(work.spec(work.infos().single().id)).expedited shouldBe true
            (logger.messages + engine.logger.messages).filter { it.first == LogLevel.Warn }.shouldBeEmpty()
        }
    }

    @Test
    fun `a hold query before WorkManager is found warns only at its one re-query 30 s later, which can't have it`():
        TestResult {
        // Given: an upload an earlier process saved, its store file there, and WorkManager that the app never
        // initializes
        val calls = AtomicInteger()
        val logger = RecordingLogger()
        val scheduler = {
            WorkManagerHoldScheduler(
                work.context,
                logger,
                instance = {
                    calls.incrementAndGet()
                    throw IllegalStateException("WorkManager is not initialized properly.")
                },
                runsWorkers = { _, _ -> true }
            )
        }
        return workManagerTest(work, scheduler, storeExists = { true }) { engine ->
            engine.store.seed(savedUpload(folder.newFile("photo.jpg").apply { writeBytes(ByteArray(100)) }))
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))

            // When: the client is built and its warm start runs, and 29.999 s pass
            engine.construct()
            settle()
            advanceTimeBy(29_999)
            settle()
            val warnedBefore = logger.messages.filter { it.first == LogLevel.Warn }

            // When: 1 ms more, then 5 minutes
            advanceTimeBy(1)
            settle()
            advanceTimeBy(5.minutes)
            settle()

            // Then: the re-query warned, once, failing nothing: the upload the warm start resumed still runs. The hold
            // asked nothing more: getInstance was asked by the two probes, the query and its re-query alone
            warnedBefore.shouldBeEmpty()
            logger.messages.filter { it.first == LogLevel.Warn }.map { it.second } shouldBe listOf(
                "WorkManager is not initialized (java.lang.IllegalStateException), so new persisted transfers and " +
                    "listTransfers fail, and saved transfers can't continue in the background, until it is: let its " +
                    "initializer run, or initialize it in Application.onCreate. Initialized any later, it can crash " +
                    "the app whenever the system starts it in the background for saved transfers."
            )
            engine.transport.puts() shouldHaveSize 1
            engine.coordinator.snapshot().holdRunnable shouldBe 1
            calls.get() shouldBe 4
            engine.coordinator.snapshot().hold.retryAt shouldBe null
        }
    }

    // A persisted transfer's hold run, attached through the worker WorkManager built: only its work's ID is returned,
    // so nothing of this call's frame keeps the run reachable.
    private suspend fun TestScope.attachedRun(engine: EngineHarness): UUID {
        engine.waitingTransfer()
        settle()
        val id = work.infos().single().id
        work.driver.setAllConstraintsMet(id)
        settle()
        engine.coordinator.snapshot().hold.runs.map { it.id } shouldBe listOf(id)
        return id
    }

    // Collects until an object only weakly reachable is gone, then runs finalizers until [done], each within a bound,
    // and a few rounds more: runFinalization doesn't wait for one the finalizer thread is already running.
    private fun collectGarbage(done: () -> Boolean) {
        val sentinel = WeakReference(Any())
        var rounds = 0
        while (sentinel.get() != null) {
            check(rounds++ < GC_ROUNDS) { "Nothing was collected in $GC_ROUNDS rounds." }
            System.gc()
            System.runFinalization()
        }
        val until = System.nanoTime() + FINALIZERS_WAIT_NS
        while (!done() && System.nanoTime() < until) {
            System.runFinalization()
            Thread.sleep(FINALIZERS_POLL_MS)
        }
        repeat(FINALIZERS_MORE) {
            System.gc()
            System.runFinalization()
            Thread.sleep(FINALIZERS_POLL_MS)
        }
    }

    private companion object {
        const val DATABASE_PATH = "/data/user/0/com.example/no_backup/androidx.work.workdb"

        // How many forced collections a sentinel may take to go.
        const val GC_ROUNDS = 20

        // How long, in real time, the finalizers a collection queued may take to show, polled every 10 ms; then the
        // rounds run after them, for any finalizer the polled one came before.
        const val FINALIZERS_WAIT_NS = 5_000_000_000L
        const val FINALIZERS_POLL_MS = 10L
        const val FINALIZERS_MORE = 3
    }

    /** An app's WorkerFactory that throws for every worker, so WorkManager builds none. */
    private object ThrowingFactory : WorkerFactory() {
        override fun createWorker(
            appContext: Context,
            workerClassName: String,
            workerParameters: WorkerParameters
        ): ListenableWorker = throw IllegalStateException("This factory builds no workers.")
    }
}

/**
 * A worker that awaits a deferred nothing else references, so its future's completer is reachable only through what
 * it awaits: a collection fails it, as spike S14's unpinned control was. WorkManager builds it by its class name.
 */
internal class UnpinnedWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        CompletableDeferred<Unit>().await()
        return Result.success()
    }
}
