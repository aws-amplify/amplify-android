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

import android.app.ActivityManager.RunningAppProcessInfo
import androidx.work.Data
import androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE
import androidx.work.ExistingWorkPolicy.REPLACE
import androidx.work.WorkInfo
import androidx.work.WorkInfo.State.BLOCKED
import androidx.work.WorkInfo.State.CANCELLED
import androidx.work.WorkInfo.State.ENQUEUED
import androidx.work.WorkInfo.State.FAILED
import androidx.work.WorkInfo.State.RUNNING
import androidx.work.WorkInfo.State.SUCCEEDED
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.internal.coordinator.HoldControl.Mode.CANCELLED_BY_APP
import com.amplifyframework.storage.s3.client.internal.coordinator.HoldControl.Mode.IDLE
import com.amplifyframework.storage.s3.client.internal.coordinator.HoldControl.Mode.REQUESTED
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.work.HoldOutcome
import com.amplifyframework.storage.s3.client.internal.work.HoldResult
import com.amplifyframework.storage.s3.client.internal.work.HoldRun
import com.amplifyframework.storage.s3.client.internal.work.HoldWorkData
import com.amplifyframework.storage.s3.client.internal.work.runHold
import com.amplifyframework.storage.s3.client.support.CountingMonitors
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeHoldScheduler
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.Importance
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.Submitted
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.moves
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.testPlatformMonitors
import com.amplifyframework.storage.s3.client.support.videos
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The hold machine (§5.9) on the coordinator's side, against [FakeHoldScheduler], whose runs are the worker's own
 * `runHold`: each row of its table, the debounce, the runnable transitions, WorkManager that can't be had (D53), and
 * G3, G5, G6 and G9's races, on virtual time. The bind wait's rows, and its retries, are [TransferBindWaitTest]'s.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferHoldTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val EngineHarness.fake: FakeHoldScheduler
        get() = checkNotNull(holds)

    // A persisted transfer that waits, runnable, sending nothing, until it is cancelled.
    private fun EngineHarness.waiting(): Submitted = submit(machine(persists = true, startsAttempt = false), true)

    private suspend fun EngineHarness.hold() = coordinator.snapshot().hold

    private fun EngineHarness.states() = fake.work.infos(photos).map { it.state }

    private fun EngineHarness.enqueued() = fake.enqueues.map { it.policy to it.expedited }

    // A persisted upload that runs: each PutObject it sends waits until the test ends, so it pauses and resumes.
    private fun EngineHarness.uploading(): Submitted {
        repeat(PUTS) { transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds())) }
        return submit(machine(persists = true), persisted = true)
    }

    // The scope's one hold work, as the fake database keeps it.
    private fun EngineHarness.onlyWork() = checkNotNull(fake.work.work(photos, fake.work.infos(photos).single().id))

    // The runnable transitions other than a submit (§5.9), the last a pause and resume of [upload] within 5 s.
    private fun TestScope.transitions(engine: EngineHarness, upload: Submitted): List<Pair<String, () -> Unit>> =
        listOf(
            "regained visibility" to {
                engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
                runCurrent()
                engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 1))
            },
            "a bind" to { engine.coordinator.bind(testContext()) },
            "a resume" to {
                upload.operation.pause()
                runCurrent()
                upload.operation.resume()
            }
        )

    @Test
    fun `a persisted transfer that becomes runnable enqueues one expedited REPLACE, and a second enqueues nothing`() =
        engineTest(holds = true) { engine ->
            // Given: a scope with no hold work
            // When: a persisted transfer is submitted and becomes runnable
            engine.waiting()
            runCurrent()

            // Then: one query found nothing, so one expedited REPLACE left the work ENQUEUED: Requested
            engine.fake.queries shouldHaveSize 1
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.states() shouldBe listOf(ENQUEUED)
            engine.hold().mode shouldBe REQUESTED

            // When: a second transfer is submitted, a runnable transition
            engine.waiting()
            runCurrent()

            // Then: it asked again, found the work due, and enqueued nothing more
            engine.fake.queries shouldHaveSize 2
            engine.fake.enqueues shouldHaveSize 1
            engine.hold().mode shouldBe REQUESTED
        }

    @Test
    fun `a transfer that isn't persisted wants the hold only while the process isn't visible`() =
        engineTest(holds = true) { engine ->
            // Given: a visible process and a waiting transfer that isn't persisted
            engine.submit(engine.machine(startsAttempt = false))
            runCurrent()

            // Then: no hold is asked for
            engine.fake.queries.shouldBeEmpty()

            // When: the process stops being visible
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            runCurrent()

            // Then: the hold rose: one query, one REPLACE
            engine.enqueued() shouldBe listOf(REPLACE to true)
        }

    @Test
    fun `an attached run is let go idle 5 s after the last transfer ends, and its work succeeds`() =
        engineTest(holds = true) { engine ->
            // Given: a persisted transfer whose hold work runs and attached here
            val transfer = engine.waiting()
            runCurrent()
            val run = engine.fake.start()
            runCurrent()
            engine.hold().runs.map { it.id } shouldBe listOf(run)

            // When: the transfer is cancelled, and 4.9 s pass
            transfer.operation.cancel()
            runCurrent()
            advanceTimeBy(4_900)
            runCurrent()

            // Then: the run is still held
            engine.hold().finishing.shouldBeEmpty()
            engine.fake.runningIds shouldBe setOf(run)

            // When: 5 s have passed
            advanceTimeBy(100)
            runCurrent()

            // Then: it was let go idle, its work SUCCEEDED, it detached, and nothing more was asked for
            engine.states() shouldBe listOf(SUCCEEDED)
            engine.hold().run {
                runs.shouldBeEmpty()
                mode shouldBe IDLE
                wanted shouldBe false
            }
            engine.fake.queries shouldHaveSize 1
            engine.fake.enqueues shouldHaveSize 1
        }

    @Test
    fun `a transfer that ends and another that starts within 5 s keep the run attached`() =
        engineTest(holds = true) { engine ->
            // Given: a run attached for a persisted transfer
            val first = engine.waiting()
            runCurrent()
            val run = engine.fake.start()
            runCurrent()

            // When: the transfer is cancelled, and 3 s later another starts
            first.operation.cancel()
            runCurrent()
            advanceTimeBy(3_000)
            engine.waiting()
            runCurrent()

            // Then: 10 s on, the run is still held, not finishing, and nothing was asked of WorkManager again
            advanceTimeBy(10_000)
            runCurrent()
            engine.hold().run {
                runs.map { it.id } shouldBe listOf(run)
                finishing.shouldBeEmpty()
                fallsAt shouldBe null
            }
            engine.fake.queries shouldHaveSize 1
            engine.fake.enqueues shouldHaveSize 1
        }

    @Test
    fun `a run WorkManager started itself attaches in Idle, loads the store, and ends idle with nothing runnable`() =
        engineTest(holds = true) { engine ->
            // Given: hold work an earlier process left ENQUEUED, and a coordinator that has asked for nothing
            engine.fake.work.enqueue(photos, REPLACE, expedited = false)

            // When: WorkManager starts it
            engine.fake.start()
            runCurrent()

            // Then: it attached in Idle with no query, and the run loaded the store, once for its epoch
            val attached = engine.coordinator.snapshot()
            attached.hold.runs shouldHaveSize 1
            attached.reattach.shouldBeInstanceOf<Reattach.Done>()
            engine.store.log shouldBe listOf("open", "load")
            engine.fake.queries.shouldBeEmpty()

            // When: 5 s pass with nothing runnable
            advanceTimeBy(5_000)
            runCurrent()

            // Then: it ended idle and its work SUCCEEDED
            engine.states() shouldBe listOf(SUCCEEDED)
            engine.hold().runs.shouldBeEmpty()
        }

    @Test
    fun `a run attached while a query is in flight is kept, and the query's outdated answer replaces nothing`() =
        engineTest(holds = true) { engine ->
            // Given: a query whose answer, read when the scope had no work, is held
            val answer = CompletableDeferred<Unit>()
            engine.fake.queryGate = answer
            engine.waiting()
            runCurrent()
            engine.hold().querying shouldBe true

            // When: WorkManager starts work it had, which attaches, and then the outdated answer arrives
            engine.fake.work.enqueue(photos, REPLACE, expedited = false)
            val run = engine.fake.start()
            runCurrent()
            engine.fake.queryGate = null
            answer.complete(Unit)
            runCurrent()

            // Then: the run is held, our own REPLACE never came, so it was never cancelled (G3)
            engine.hold().run {
                runs.map { it.id } shouldBe listOf(run)
                querying shouldBe false
            }
            engine.fake.enqueues.shouldBeEmpty()
            engine.states() shouldBe listOf(RUNNING)
        }

    @Test
    fun `a stopped run detaches, and its work, due again, is left to WorkManager, which re-runs and re-attaches it`() =
        engineTest(holds = true) { engine ->
            // Given: a runnable persisted transfer whose hold run has run for 10 minutes
            engine.waiting()
            runCurrent()
            val first = engine.fake.start()
            runCurrent()
            advanceTimeBy(10.minutes)

            // When: WorkManager stops it, as JobScheduler does at about 10 minutes
            engine.fake.stop(first)
            runCurrent()

            // Then: it detached; the query after the stop found the work ENQUEUED and due, so nothing was enqueued
            engine.hold().run {
                runs.shouldBeEmpty()
                mode shouldBe REQUESTED
            }
            engine.fake.queries shouldHaveSize 2
            engine.fake.enqueues shouldHaveSize 1
            engine.fake.work.infos(photos).single().run {
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 1
                nextRunInMs shouldBeLessThanOrEqual 0
            }

            // When: WorkManager runs it again
            val second = engine.fake.start()
            runCurrent()

            // Then: the same work attached again
            second shouldBe first
            engine.hold().runs.map { it.id } shouldBe listOf(first)
        }

    @Test
    fun `a stopped run whose work backs off past 1 s is replaced by a request that isn't expedited`() =
        engineTest(holds = true) { engine ->
            // Given: a runnable persisted transfer whose hold run just started
            engine.waiting()
            runCurrent()
            val first = engine.fake.start()
            runCurrent()

            // When: WorkManager stops it at once, so its next run backs off 30 s
            engine.fake.stop(first)
            runCurrent()

            // Then: the query after the stop replaced it with a fresh request, not expedited, which resets its count
            engine.enqueued() shouldBe listOf(REPLACE to true, REPLACE to false)
            engine.fake.work.infos(photos).single().run {
                (id == first) shouldBe false
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 0
            }
            engine.hold().mode shouldBe REQUESTED
        }

    @Test
    fun `the app's cancel is respected after a detach until a runnable transition, which enqueues again`() =
        engineTest(holds = true) { engine ->
            // Given: a run attached for a persisted transfer
            engine.waiting()
            runCurrent()
            engine.fake.start()
            runCurrent()

            // When: the app calls cancelAllWork, which stops the run
            engine.fake.cancelByApp()
            runCurrent()

            // Then: the query after the detach found the work CANCELLED: the machine respects it
            engine.states() shouldBe listOf(CANCELLED)
            engine.hold().mode shouldBe CANCELLED_BY_APP
            engine.fake.enqueues shouldHaveSize 1

            // When: a minute passes with the transfer still waiting, and no runnable transition
            advanceTimeBy(1.minutes)
            runCurrent()

            // Then: nothing more was asked
            engine.fake.queries shouldHaveSize 2

            // When: a new persisted transfer is submitted: a runnable transition
            engine.waiting()
            runCurrent()

            // Then: the transition ended the app's cancel: a REPLACE enqueued the work again
            engine.enqueued() shouldBe listOf(REPLACE to true, REPLACE to true)
            engine.states() shouldBe listOf(ENQUEUED)
            engine.hold().mode shouldBe REQUESTED
        }

    @Test
    fun `a requested work found succeeded, failed or cancelled at a runnable transition is replaced`() =
        engineTest(holds = true) { engine ->
            // Given: a requested work
            engine.waiting()
            runCurrent()
            val ends = listOf(SUCCEEDED, FAILED, CANCELLED)

            ends.forEachIndexed { index, end ->
                // When: WorkManager finishes it with no attach here, and a persisted transfer is submitted
                val work = engine.fake.work.infos(photos).single()
                checkNotNull(engine.fake.work.work(photos, work.id)).state = end
                engine.waiting()
                runCurrent()

                // Then: the transition's query replaced it
                engine.fake.enqueues shouldHaveSize index + 2
                engine.fake.enqueues.last().policy shouldBe REPLACE
                engine.states() shouldBe listOf(ENQUEUED)
            }
        }

    @Test
    fun `a running work not attached here gets one more after it, appended`() = engineTest(holds = true) { engine ->
        // Given: hold work WorkManager is starting, whose run hasn't attached here yet
        engine.fake.work.enqueue(photos, REPLACE, expedited = false)
        engine.fake.work.startDue(photos)

        // When: a persisted transfer is submitted
        engine.waiting()
        runCurrent()

        // Then: APPEND_OR_REPLACE chained one more work behind it, BLOCKED until it ends
        engine.enqueued() shouldBe listOf(APPEND_OR_REPLACE to true)
        engine.states() shouldBe listOf(RUNNING, BLOCKED)
        engine.hold().mode shouldBe REQUESTED

        // When: another persisted transfer is submitted before the run attaches, a runnable transition
        engine.waiting()
        runCurrent()

        // Then: its query found the BLOCKED one, which waits for the running one: nothing more was chained
        engine.fake.queries shouldHaveSize 2
        engine.enqueued() shouldBe listOf(APPEND_OR_REPLACE to true)
        engine.states() shouldBe listOf(RUNNING, BLOCKED)
    }

    @Test
    fun `an attach racing the debounce's idle ends with exactly one more run`() = engineTest(holds = true) { engine ->
        // Given: a run attached for a transfer that ended, the wake armed for the debounce's end 5 s later
        val first = engine.waiting()
        runCurrent()
        val run = engine.fake.start()
        runCurrent()
        first.operation.cancel()
        runCurrent()
        val armed = engine.coordinator.snapshot()

        // When: at 5 s the debounce's tick lets the run go idle, and a new transfer arrives before the run detaches
        advanceTimeBy(5_000)
        engine.coordinator.tick(armed.wakeGeneration, engine.clock.now())
        engine.waiting()
        runCurrent()

        // Then: one more work was appended behind the finishing one, which then succeeded and detached
        engine.enqueued() shouldBe listOf(REPLACE to true, APPEND_OR_REPLACE to true)
        engine.states() shouldBe listOf(SUCCEEDED, ENQUEUED)
        engine.hold().runs.shouldBeEmpty()

        // When: WorkManager runs it
        val next = engine.fake.start()
        runCurrent()

        // Then: exactly one more run attached, for the new transfer, and nothing more was enqueued
        (next == run) shouldBe false
        engine.hold().runs.map { it.id } shouldBe listOf(next)
        engine.fake.enqueues shouldHaveSize 2
    }

    @Test
    fun `a query in flight when the hold falls and rises again enqueues once, on its own answer`() =
        engineTest(holds = true) { engine ->
            // Given: a query held in flight for a transfer that is then cancelled, so after 5 s the hold falls
            val answer = CompletableDeferred<Unit>()
            engine.fake.queryGate = answer
            val first = engine.waiting()
            runCurrent()
            first.operation.cancel()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            engine.hold().wanted shouldBe false

            // When: another transfer makes it rise again, and then the first answer arrives
            engine.waiting()
            runCurrent()
            engine.hold().recheck shouldBe true
            engine.fake.queryGate = null
            answer.complete(Unit)
            runCurrent()

            // Then: a rise changes no work, so the answer stood for it: no other query, and one REPLACE enqueued
            engine.fake.queries shouldHaveSize 1
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.hold().mode shouldBe REQUESTED
        }

    @Test
    fun `a stop racing a terminal write leaves at most one more run, which ends idle`() =
        engineTest(holds = true) { engine ->
            // Given: a run attached for one persisted transfer
            val transfer = engine.waiting()
            runCurrent()
            val run = engine.fake.start()
            runCurrent()

            // When: the transfer's terminal write and WorkManager's stop race
            transfer.operation.cancel()
            engine.fake.stop(run)
            runCurrent()

            // Then: the transfer finished, and at most one work remains for the scope
            transfer.operation.result().shouldBeFailure()
            engine.fake.work.infos(photos).filter { !it.state.isFinished } shouldHaveSize 1
            advanceTimeBy(1.minutes)
            runCurrent()

            // When: WorkManager runs what remains
            engine.fake.start()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()

            // Then: that run found nothing and ended idle, and nothing more was asked for
            engine.fake.work.infos(photos).filter { !it.state.isFinished }.shouldBeEmpty()
            engine.hold().run {
                runs.shouldBeEmpty()
                wanted shouldBe false
            }
            engine.fake.enqueues.size.toLong() shouldBeLessThanOrEqual 2
        }

    @Test
    fun `a WorkManager that can't be had fails saved transfers before they start, and the next need asks again`() =
        engineTest(holds = true) { engine ->
            // Given: a WorkManager the app hasn't initialised, and a hidden transfer that isn't persisted
            engine.fake.unavailable = IllegalStateException("WorkManager is not initialized properly.")
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            val data = engine.submit(engine.machine(startsAttempt = false))

            // When: a persisted transfer is submitted
            val saved = engine.waiting()
            runCurrent()

            // Then: the persisted transfer failed with the configuration error before its machine started, its
            // suggestion the transfer's own, so nothing was written, loaded, sent or enqueued; the transfer that isn't
            // persisted runs on without a hold (D53)
            val error = saved.operation.result().shouldBeFailure().error
            error.shouldBeInstanceOf<AmplifyS3ConfigurationException>()
            error.message.orEmpty() shouldStartWith "WorkManager is not initialized"
            error.recoverySuggestion shouldBe "Let WorkManager's initializer run, or call WorkManager.initialize in " +
                "Application.onCreate, or implement Configuration.Provider in your Application; then start the " +
                "transfer again."
            engine.log.lines(saved.id).shouldBeEmpty()
            engine.store.log.shouldBeEmpty()
            engine.transport.calls.shouldBeEmpty()
            data.handle.state shouldBe S3TransferState.WAITING
            engine.fake.enqueues.shouldBeEmpty()
            engine.hold().mode shouldBe IDLE

            // When: WorkManager can be had, and the next need comes
            engine.fake.unavailable = null
            val next = engine.waiting()
            runCurrent()

            // Then: its probe found it, so it started, and its query enqueued the hold work
            engine.fake.probes.get() shouldBe 2
            engine.log.lines(next.id) shouldBe listOf("start")
            engine.enqueued() shouldBe listOf(REPLACE to true)
            next.handle.state shouldBe S3TransferState.WAITING
        }

    @Test
    fun `a persisted submit waits for WorkManager's answer, and hears the commands sent meanwhile once it starts`() =
        engineTest(holds = true) { engine ->
            // Given: a probe of WorkManager whose answer is held
            val answer = CompletableDeferred<Unit>()
            engine.fake.probeGate = answer

            // When: two persisted transfers are submitted, and the second is cancelled while they wait
            val first = engine.waiting()
            val second = engine.waiting()
            runCurrent()
            second.operation.cancel()
            runCurrent()

            // Then: one probe is out for both; no machine started, and nothing was written or asked of WorkManager
            engine.fake.probes.get() shouldBe 1
            engine.coordinator.snapshot().awaitingWorkManager shouldBe listOf(first.id, second.id)
            engine.log.lines(first.id).shouldBeEmpty()
            engine.store.log.shouldBeEmpty()
            engine.fake.queries.shouldBeEmpty()

            // When: WorkManager is found
            engine.fake.probeGate = null
            answer.complete(Unit)
            runCurrent()

            // Then: both started, in order; the second heard its cancel after its start and ended cancelled
            engine.log.lines(first.id) shouldBe listOf("start")
            engine.log.lines(second.id) shouldBe listOf("start", "cancel")
            second.operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            first.handle.state shouldBe S3TransferState.WAITING
            engine.enqueued() shouldBe listOf(REPLACE to true)

            // When: a third comes, WorkManager known
            val third = engine.waiting()
            runCurrent()

            // Then: it started at once, with no other probe
            engine.fake.probes.get() shouldBe 1
            engine.log.lines(third.id) shouldBe listOf("start")
        }

    @Test
    fun `a warm start's quiet probe that finds no WorkManager asks again for a persisted submit that waited on it`() =
        engineTest(holds = true) { engine ->
            // Given: WorkManager the app initialises later in Application.onCreate than the bucket's warm start asks
            // for it, that warm start's probe held
            engine.fake.unavailable = IllegalStateException("WorkManager is not initialized properly.")
            val answer = CompletableDeferred<Unit>()
            engine.fake.probeGate = answer
            engine.coordinator.warmStart()
            runCurrent()

            // When: a persisted transfer is submitted while that probe is out, WorkManager is then initialised, and the
            // probe answers
            val saved = engine.waiting()
            runCurrent()
            engine.fake.unavailable = null
            answer.complete(Unit)
            runCurrent()

            // Then: the quiet probe's failure failed nothing: a need's probe followed, which found WorkManager, so the
            // transfer started and its query enqueued the hold work (D53)
            engine.fake.probes.get() shouldBe 2
            engine.fake.quietProbes.get() shouldBe 1
            engine.log.lines(saved.id) shouldBe listOf("start")
            engine.enqueued() shouldBe listOf(REPLACE to true)
        }

    @Test
    fun `a persisted submit that waited on a warm start's quiet probe fails only after a need's probe finds none`() =
        engineTest(holds = true) { engine ->
            // Given: WorkManager the app never initialises, and a warm start's probe of it, held
            engine.fake.unavailable = IllegalStateException("WorkManager is not initialized properly.")
            val answer = CompletableDeferred<Unit>()
            engine.fake.probeGate = answer
            engine.coordinator.warmStart()
            runCurrent()

            // When: a persisted transfer is submitted while that probe is out, and the probe answers
            val saved = engine.waiting()
            runCurrent()
            answer.complete(Unit)
            runCurrent()

            // Then: it failed with the configuration error once a need's probe, which the scheduler logs, found none
            engine.fake.probes.get() shouldBe 2
            engine.fake.quietProbes.get() shouldBe 1
            saved.operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ConfigurationException>()
            engine.log.lines(saved.id).shouldBeEmpty()
        }

    @Test
    fun `a warm start's quiet probe that finds no WorkManager asks again for a list that waited on it`() =
        engineTest(holds = true) { engine ->
            // Given: WorkManager the app initialises later in Application.onCreate than the bucket's warm start asks
            // for it, that warm start's probe held
            engine.fake.unavailable = IllegalStateException("WorkManager is not initialized properly.")
            val answer = CompletableDeferred<Unit>()
            engine.fake.probeGate = answer
            engine.coordinator.warmStart()
            runCurrent()

            // When: the app lists its transfers while that probe is out, WorkManager is then initialised, and the probe
            // answers
            val listing = async { engine.coordinator.listTransfers(engine.context) }
            runCurrent()
            val waiting = engine.coordinator.snapshot().waitingLists
            engine.fake.unavailable = null
            answer.complete(Unit)
            runCurrent()

            // Then: the list waited on that probe, whose failure failed nothing: a need's probe followed, which found
            // WorkManager, so the list answered, with nothing to list (D53)
            waiting shouldHaveSize 1
            engine.fake.probes.get() shouldBe 2
            engine.fake.quietProbes.get() shouldBe 1
            listing.await().shouldBeSuccess().data.shouldBeEmpty()
        }

    @Test
    fun `a list that waited on a warm start's quiet probe fails only after a need's probe finds no WorkManager`() =
        engineTest(holds = true) { engine ->
            // Given: WorkManager the app never initialises, and a warm start's probe of it, held
            engine.fake.unavailable = IllegalStateException("WorkManager is not initialized properly.")
            val answer = CompletableDeferred<Unit>()
            engine.fake.probeGate = answer
            engine.coordinator.warmStart()
            runCurrent()

            // When: the app lists its transfers while that probe is out, and the probe answers
            val listing = async { engine.coordinator.listTransfers(engine.context) }
            runCurrent()
            val waiting = engine.coordinator.snapshot().waitingLists
            answer.complete(Unit)
            runCurrent()

            // Then: the list waited on that probe, and failed with the configuration error once a need's probe, which
            // the scheduler logs, found none
            waiting shouldHaveSize 1
            engine.fake.probes.get() shouldBe 2
            engine.fake.quietProbes.get() shouldBe 1
            listing.await().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ConfigurationException>()
        }

    @Test
    fun `a query that finds WorkManager can't be had fails no transfer that started`() =
        engineTest(holds = true) { engine ->
            // Given: a persisted transfer that started once WorkManager was found, its hold work requested
            val saved = engine.waiting()
            runCurrent()
            engine.hold().mode shouldBe REQUESTED

            // When: a later query, which a hidden transfer that isn't persisted asks for, finds WorkManager can't be
            // had, as a rebuilt record's would before any probe
            engine.fake.unavailable = IllegalStateException("WorkManager is not initialized properly.")
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            engine.submit(engine.machine(startsAttempt = false))
            runCurrent()

            // Then: the answer failed nothing: the persisted transfer waits on, its record as it was written
            engine.fake.queries shouldHaveSize 2
            saved.handle.state shouldBe S3TransferState.WAITING
            engine.store.upserted.filter { it.id == saved.id }.map { it.status } shouldBe
                listOf(TransferStatus.IN_PROGRESS)
            engine.hold().mode shouldBe IDLE
        }

    @Test
    fun `a query before WorkManager is found is quiet, and its one re-query 30 s later, which finds it, isn't`() =
        engineTest(holds = true) { engine ->
            // Given: a hidden process whose WorkManager the app initializes later in Application.onCreate than the
            // hold is first wanted (D53)
            engine.fake.unavailable = IllegalStateException("WorkManager is not initialized properly.")
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))

            // When: a transfer that isn't persisted starts, which wants the hold while hidden, and the app then
            // initializes WorkManager
            engine.submit(engine.machine(startsAttempt = false))
            runCurrent()
            val first = engine.hold()
            engine.fake.unavailable = null

            // Then: its query, made before any probe or query had found WorkManager, was quiet, and found none; the
            // machine is idle, and asks again in 30 s
            engine.fake.queries shouldHaveSize 1
            engine.fake.quietQueries.get() shouldBe 1
            first.mode shouldBe IDLE
            first.retryAt shouldBe 30_000_000_000L
            engine.fake.enqueues.shouldBeEmpty()

            // When: the 30 s pass, and a persisted transfer is then submitted
            advanceTimeBy(30_000)
            runCurrent()
            val reQueried = engine.enqueued()
            engine.waiting()
            runCurrent()

            // Then: the re-query, not quiet, found no work and enqueued the hold; the submit's query, WorkManager now
            // found, wasn't quiet either, and found the work due
            reQueried shouldBe listOf(REPLACE to true)
            engine.fake.queries shouldHaveSize 3
            engine.fake.quietQueries.get() shouldBe 1
            engine.fake.enqueues shouldHaveSize 1
        }

    @Test
    fun `a need that asks in the re-query's place after WorkManager couldn't be had keeps a re-query of its own`() =
        engineTest(holds = true) { engine ->
            // Given: a hidden process whose WorkManager isn't initialized yet, and a transfer that isn't persisted,
            // whose quiet query found WorkManager can't be had, so it asks again, loudly, in 30 s
            engine.fake.unavailable = IllegalStateException("WorkManager is not initialized properly.")
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            engine.submit(engine.machine(startsAttempt = false))
            runCurrent()
            engine.hold().retryAt shouldBe 30_000_000_000L

            // When: 5 s later a bind, the next need, asks in its place, still before the app initializes WorkManager
            advanceTimeBy(5_000)
            engine.coordinator.bind(testContext())
            runCurrent()

            // Then: its query was quiet too, and its own answer, that WorkManager can't be had, asks once more 30 s
            // after it
            engine.fake.queries shouldHaveSize 2
            engine.fake.quietQueries.get() shouldBe 2
            engine.hold().retryAt shouldBe 35_000_000_000L

            // When: the app initializes WorkManager a second later, and the 30 s pass
            advanceTimeBy(1_000)
            engine.fake.unavailable = null
            advanceTimeBy(29_000)
            runCurrent()

            // Then: asked again, not quietly, it found no work, and enqueued the hold, expedited
            engine.fake.queries shouldHaveSize 3
            engine.fake.quietQueries.get() shouldBe 2
            engine.enqueued() shouldBe listOf(REPLACE to true)
        }

    @Test
    fun `a need during the re-query after WorkManager couldn't be had keeps a re-query of its own`() =
        engineTest(holds = true) { engine ->
            // Given: a hidden process whose WorkManager isn't initialized yet, a transfer that isn't persisted, and the
            // loud re-query 30 s after its quiet first query found WorkManager can't be had, its answer held in flight
            engine.fake.unavailable = IllegalStateException("WorkManager is not initialized properly.")
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            engine.submit(engine.machine(startsAttempt = false))
            runCurrent()
            val answer = CompletableDeferred<Unit>()
            engine.fake.queryGate = answer
            advanceTimeBy(30_000)
            runCurrent()
            engine.hold().querying shouldBe true

            // When: a bind, the next need, comes meanwhile, and the re-query's answer, that WorkManager can't be had,
            // then arrives
            engine.coordinator.bind(testContext())
            runCurrent()
            engine.fake.queryGate = null
            answer.complete(Unit)
            runCurrent()

            // Then: that answer is the bind's too, so it asks once more 30 s on; only the first query was quiet
            engine.fake.queries shouldHaveSize 2
            engine.fake.quietQueries.get() shouldBe 1
            engine.hold().retryAt shouldBe 60_000_000_000L

            // When: the app initializes WorkManager, and the 30 s pass
            engine.fake.unavailable = null
            advanceTimeBy(30_000)
            runCurrent()

            // Then: asked again, not quietly, it found no work, and enqueued the hold, expedited
            engine.fake.queries shouldHaveSize 3
            engine.fake.quietQueries.get() shouldBe 1
            engine.enqueued() shouldBe listOf(REPLACE to true)
        }

    @Test
    fun `a failed enqueue is logged once however often it fails, and asked again 30 s after each failure`() =
        engineTest(holds = true) { engine ->
            // Given: an enqueue whose operation fails
            engine.fake.enqueueFailure = IllegalStateException("The work database is full.")

            // When: a persisted transfer is submitted
            engine.waiting()
            runCurrent()

            // Then: it failed, was logged, the machine is idle, and the wake sleeps until the re-query 30 s on
            engine.fake.work.infos(photos).shouldBeEmpty()
            engine.coordinator.snapshot().run {
                hold.mode shouldBe IDLE
                hold.retryAt shouldBe 30_000_000_000L
                wakeDeadline shouldBe 30_000_000_000L
            }

            // When: 30 s pass, and the re-query's enqueue fails too
            engine.fake.enqueueFailure = IllegalStateException("The work database is still full.")
            advanceTimeBy(30_000)
            runCurrent()

            // Then: it asked again, failed again, and will ask once more 30 s on, logged only the first time
            engine.fake.queries shouldHaveSize 2
            engine.hold().retryAt shouldBe 60_000_000_000L
            engine.logger.messages.count { (level, text) -> level == LogLevel.Warn && "a hold work" in text } shouldBe 1

            // When: 30 s more pass
            advanceTimeBy(30_000)
            runCurrent()

            // Then: it asked again and enqueued the work
            engine.fake.queries shouldHaveSize 3
            engine.states() shouldBe listOf(ENQUEUED)
            engine.hold().mode shouldBe REQUESTED
        }

    @Test
    fun `a lock holder outside WorkManager's process enqueues no hold, and logs it once`() =
        engineTest(holds = true) { engine ->
            // Given: a process that doesn't run WorkManager's workers
            engine.fake.workersHere = false

            // When: two persisted transfers are submitted
            engine.waiting()
            runCurrent()
            engine.waiting()
            runCurrent()

            // Then: the first query found the process isn't WorkManager's; nothing was enqueued, no query followed,
            // and it said so once (G9)
            engine.fake.queries shouldHaveSize 1
            engine.fake.enqueues.shouldBeEmpty()
            engine.logger.messages.count { "doesn't run WorkManager's workers" in it.second } shouldBe 1
        }

    @Test
    fun `a coordinator whose store another process holds wants no hold`() = engineTest(
        store = RecordingTransferStore(mode = StoreMode.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE)),
        holds = true
    ) { engine ->
        // Given: a scope whose lock another process holds, so its store keeps records in memory
        // When: a persisted transfer is submitted, and the store's load says so
        engine.waiting()
        runCurrent()

        // Then: no hold was asked for at all (G9)
        engine.coordinator.snapshot().reattach shouldBe Reattach.Refused(MemoryOnlyReason.LOCK_HELD_ELSEWHERE)
        engine.fake.queries.shouldBeEmpty()
        engine.hold().wanted shouldBe false
    }

    // Ported from Swift's testAMemoryOnlyStoreSkipsReattach, whose new upload still runs on the scope's session.
    @Test
    fun `a memory-only store skips reattach and still holds, for every reason but another process's lock`() =
        runTest(timeout = 30.seconds) {
            MemoryOnlyReason.entries.filter { it != MemoryOnlyReason.LOCK_HELD_ELSEWHERE }.forEach { reason ->
                withClue(reason) {
                    // Given: a scope whose store keeps its records in memory for a reason that isn't another process's
                    val store = RecordingTransferStore(mode = StoreMode.MemoryOnly(reason))
                    val engine = EngineHarness(testScheduler, store = store, holds = true)
                    engine.running {
                        // When: a persisted transfer is submitted, and the store's load says so
                        engine.waiting()
                        runCurrent()

                        // Then: reattach was skipped, and the transfer holds: one query, one expedited REPLACE
                        engine.coordinator.snapshot().reattach shouldBe Reattach.Refused(reason)
                        engine.fake.queries shouldHaveSize 1
                        engine.enqueued() shouldBe listOf(REPLACE to true)
                        engine.hold().wanted shouldBe true
                    }
                }
            }
        }

    @Test
    fun `no query starts while an enqueue's operation is pending, and the enqueue is made on the pump`() =
        engineTest(holds = true) { engine ->
            // Given: an enqueue whose operation hasn't reported
            val reported = CompletableDeferred<Unit>()
            engine.fake.operationGate = reported
            engine.waiting()
            runCurrent()
            engine.hold().enqueuing shouldBe true

            // When: a runnable transition comes while it is pending
            engine.waiting()
            runCurrent()

            // Then: no query started: the transition waits for the operation (G6)
            engine.fake.queries shouldHaveSize 1
            engine.hold().recheck shouldBe true

            // When: the operation reports
            engine.fake.operationGate = null
            reported.complete(Unit)
            runCurrent()

            // Then: the query that followed it saw the work it enqueued, and enqueued nothing more; the enqueue was
            // made on the pump, from apply (G6)
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.enqueues.single().onPump shouldBe true
            engine.hold().run {
                recheck shouldBe false
                mode shouldBe REQUESTED
            }
        }

    @Test
    fun `an answer that comes once the hold has fallen enqueues nothing`() = engineTest(holds = true) { engine ->
        // Given: a query held in flight for a transfer that is then cancelled
        val answer = CompletableDeferred<Unit>()
        engine.fake.queryGate = answer
        val transfer = engine.waiting()
        runCurrent()
        transfer.operation.cancel()
        runCurrent()

        // When: the hold falls 5 s later, and then the answer arrives
        advanceTimeBy(5_000)
        runCurrent()
        answer.complete(Unit)
        runCurrent()

        // Then: it found no work, but nothing is wanted: no enqueue, and the machine is idle
        engine.fake.enqueues.shouldBeEmpty()
        engine.hold().run {
            mode shouldBe IDLE
            querying shouldBe false
        }
    }

    @Test
    fun `a rise that finds the work backing off replaces it, expedited, so it runs now`() =
        engineTest(holds = true) { engine ->
            // Given: hold work that ran once and backs off 30 s, as a retried run leaves it
            val backingOff = engine.fake.work.enqueue(photos, REPLACE, expedited = false)
            backingOff.runAttemptCount = 1

            // When: a persisted transfer is submitted
            engine.waiting()
            runCurrent()

            // Then: the query found it due later than 1 s, so a REPLACE, expedited for a first run, made a new work
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.work.infos(photos).single().run {
                (id == backingOff.id) shouldBe false
                runAttemptCount shouldBe 0
                nextRunInMs shouldBeLessThanOrEqual 0
            }
        }

    @Test
    fun `a run WorkManager starts itself while the app's cancel is respected attaches`() =
        engineTest(holds = true) { engine ->
            // Given: a scope whose work the app cancelled after a detach
            engine.waiting()
            runCurrent()
            engine.fake.start()
            runCurrent()
            engine.fake.cancelByApp()
            runCurrent()
            engine.hold().mode shouldBe CANCELLED_BY_APP

            // When: WorkManager starts work it had, as a new process's would
            engine.fake.work.enqueue(photos, APPEND_OR_REPLACE, expedited = false)
            val run = engine.fake.start()
            runCurrent()

            // Then: the run attached, and holds the scope
            engine.hold().runs.map { it.id } shouldBe listOf(run)
        }

    @Test
    fun `each coordinator reads and enqueues only its own scope's hold work`() = engineTest(holds = true) { engine ->
        // Given: two scopes, each with a persisted transfer
        engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
        engine.submit(
            engine.machine(persists = true, startsAttempt = false),
            persisted = true,
            coordinator = engine.runtime.registry.coordinator(videos)
        )

        // When
        runCurrent()

        // Then: each asked about its own work and enqueued its own (G5)
        engine.fake.queries shouldContainExactlyInAnyOrder listOf(photos, videos)
        engine.fake.enqueues.map { it.scope } shouldContainExactlyInAnyOrder listOf(photos, videos)
        engine.fake.work.infos(photos) shouldHaveSize 1
        engine.fake.work.infos(videos) shouldHaveSize 1
    }

    @Test
    fun `a detach of a run that isn't attached here is ignored`() = engineTest(holds = true) { engine ->
        // Given: a requested hold
        engine.waiting()
        runCurrent()

        // When: a run that never attached detaches
        engine.coordinator.detachHold(
            HoldRun(UUID.randomUUID(), photos, attempt = 0),
            stopped = true,
            retried = false,
            stopReason = null
        )
        runCurrent()

        // Then: nothing changed
        engine.fake.queries shouldHaveSize 1
        engine.hold().mode shouldBe REQUESTED
    }

    @Test
    fun `a cancellation of a run's outcome that isn't a stop asks at once, and replaces the work's backoff`() =
        engineTest(holds = true) { engine ->
            // Given: a run attached for a persisted transfer
            engine.waiting()
            runCurrent()
            val run = engine.fake.start()
            runCurrent()

            // When: its outcome is cancelled, as a bug would, while WorkManager hasn't stopped it
            engine.hold().runs.single().outcome.cancel()
            runCurrent()

            // Then: the worker returned retry, never failure, so WorkManager backed its work off; its detach asked
            // about the work at once, rather than leave it to that backoff, and replaced it with a request that isn't
            // expedited, due now; the cancellation was logged as a warning
            engine.fake.runningIds.shouldBeEmpty()
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to true, REPLACE to false)
            engine.fake.work.infos(photos).single().run {
                (id == run) shouldBe false
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 0
                nextRunInMs shouldBeLessThanOrEqual 0
            }
            engine.hold().mode shouldBe REQUESTED
            engine.logger.messages.count { (level, text) ->
                level == LogLevel.Warn && "cancelled without a stop" in text
            } shouldBe 1
        }

    @Test
    fun `a run whose worker's future is collected asks at once, and replaces its work, RUNNING, FAILED or pruned`() =
        runTest(timeout = 10.seconds) {
            listOf(READ_FIRST, "read once it has", PRUNED_FIRST).forEach { row ->
                withClue(row) {
                    val readFirst = row == READ_FIRST

                    // Given: a run attached for a persisted transfer
                    val engine = EngineHarness(testScheduler, holds = true)
                    engine.running {
                        engine.waiting()
                        runCurrent()
                        val run = engine.fake.start()
                        runCurrent()

                        // When: its worker's future is collected, as spike S14's unpinned worker's was: the
                        // completer's finalizer cancels the run with no stop, and WorkManager FAILs its work, after the
                        // query that follows reads it or before
                        engine.fake.resetsLate = readFirst
                        if (row == PRUNED_FIRST) engine.fake.beforeRead = { engine.fake.work.prune() }
                        engine.fake.collect(run)
                        runCurrent()

                        // Then: the detach asked about the work, and replaced it, RUNNING at the cancelled run's count,
                        // FAILED, or gone, which after a run that wasn't stopped isn't the app's cancel, with a request
                        // that isn't expedited, due now; nothing was appended
                        engine.fake.queries shouldHaveSize 2
                        engine.enqueued() shouldBe listOf(REPLACE to true, REPLACE to false)
                        engine.fake.work.infos(photos).single().run {
                            (id == run) shouldBe false
                            state shouldBe ENQUEUED
                            runAttemptCount shouldBe 0
                        }
                    }
                }
            }
        }

    @Test
    fun `a query that finds WorkManager can't be had, while the hold is wanted, asks once more 30 s later`() =
        engineTest(holds = true, gate = { HIDDEN }) { engine ->
            // Given: a hidden process whose WorkManager isn't initialized yet, as when the app initializes it later
            // in Application.onCreate than the client's warm start asks (D53)
            engine.fake.unavailable = IllegalStateException("WorkManager is not initialized properly.")

            // When: a transfer that isn't persisted starts, which wants the hold while the process is hidden
            engine.submit(engine.machine(startsAttempt = false))
            runCurrent()

            // Then: its query found WorkManager can't be had and enqueued nothing, and it asks again in 30 s
            engine.fake.queries shouldHaveSize 1
            engine.hold().run {
                mode shouldBe IDLE
                retryAt shouldBe 30_000_000_000L
            }
            engine.fake.enqueues.shouldBeEmpty()

            // When: the app initializes WorkManager, and the 30 s pass
            engine.fake.unavailable = null
            advanceTimeBy(30_000)
            runCurrent()

            // Then: asked again, it found no work, and enqueued the hold
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to true)
        }

    @Test
    fun `a re-query that still finds WorkManager can't be had asks nothing more until the next need`() =
        engineTest(holds = true, gate = { HIDDEN }) { engine ->
            // Given: a hidden process whose WorkManager is never initialized, and a transfer that isn't persisted
            engine.fake.unavailable = IllegalStateException("WorkManager is not initialized properly.")
            engine.submit(engine.machine(startsAttempt = false))
            runCurrent()

            // When: its query and the one re-query 30 s later both find WorkManager can't be had, and 5 minutes pass
            advanceTimeBy(30_000)
            runCurrent()
            engine.fake.queries shouldHaveSize 2
            advanceTimeBy(5.minutes)
            runCurrent()

            // Then: nothing more was asked
            engine.fake.queries shouldHaveSize 2
            engine.hold().retryAt shouldBe null

            // When: the next need comes, a bind
            engine.coordinator.bind(testContext())
            runCurrent()

            // Then: it asked again, and will once more in 30 s
            engine.fake.queries shouldHaveSize 3
            engine.hold().retryAt shouldBe testScheduler.currentTime * 1_000_000 + 30_000_000_000L
            engine.fake.enqueues.shouldBeEmpty()
        }

    @Test
    fun `a warm start asks for WorkManager, which initialises it on demand`() = engineTest(holds = true) { engine ->
        // When: a client is built for the scope
        engine.coordinator.warmStart()
        runCurrent()

        // Then: WorkManager was probed once, and nothing was enqueued for an empty store
        engine.fake.probes.get() shouldBe 1
        engine.fake.enqueues.shouldBeEmpty()
    }

    @Test
    fun `a shutdown lets every attached run go to retry`() = runTest(timeout = 10.seconds) {
        // Given: an engine with a run attached
        val engine = EngineHarness(testScheduler, holds = true)
        engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
        runCurrent()
        engine.fake.start()
        runCurrent()
        val run = engine.coordinator.snapshot().hold.runs.single()

        // When: its runtime stops for good
        engine.runtime.shutdownForTests()
        runCurrent()

        // Then: the run was let go to retry, so its worker didn't wait for ever
        run.outcome.await() shouldBe HoldOutcome.RETRY
        engine.fake.runningIds.shouldBeEmpty()
        engine.checkEnd()
    }

    @Test
    fun `a run whose data is foreign, newer or another scope's fails, and attaches nothing`() =
        engineTest(holds = true) { engine ->
            // Given: data of a newer format, with no bucket, and data whose tags name another scope
            val tags = FakeHoldScheduler.tags(photos)
            val newer = Data.Builder().putAll(HoldWorkData.encode(photos)).putInt(HoldWorkData.VERSION_KEY, 2).build()
            val bucketless = Data.Builder().putInt(HoldWorkData.VERSION_KEY, 1).build()

            // When: a run of each starts
            val results = listOf(
                newer to tags,
                bucketless to tags,
                HoldWorkData.encode(videos) to tags
            ).map { (data, runTags) ->
                runHold(UUID.randomUUID(), 0, false, data, runTags, { engine.runtime }, { false }) { null }
            }
            runCurrent()

            // Then: each failed, none attached, and each was logged without its bucket
            results shouldBe List(3) { HoldResult.FAILURE }
            engine.runtime.registry.all.shouldBeEmpty()
            val logged = engine.logger.messages.filter { "hold work" in it.second }
            logged shouldHaveSize 3
            logged.forEach { (level, text) ->
                level shouldBe LogLevel.Warn
                ("my-photos" in text || "my-videos" in text) shouldBe false
            }
        }

    @Test
    fun `the hold's debounce is a coordinator deadline the wake serves`() = engineTest(holds = true) { engine ->
        // Given: a run attached for a transfer
        val transfer = engine.waiting()
        runCurrent()
        engine.fake.start()
        runCurrent()

        // When: the transfer ends at 2 s
        advanceTimeBy(2_000)
        transfer.operation.cancel()
        runCurrent()

        // Then: the wake sleeps until the debounce's end, 5 s later
        engine.coordinator.snapshot().run {
            hold.fallsAt shouldBe 7_000_000_000L
            wakeDeadline shouldBe 7_000_000_000L
        }
        advanceTimeBy(5_000)
        runCurrent()
        engine.coordinator.snapshot().run {
            ticks shouldBeGreaterThan 0L
            hold.runs.shouldBeEmpty()
        }
    }

    @Test
    fun `a stopped run WorkManager hasn't reset yet reads RUNNING, and a request that isn't expedited replaces it`() =
        engineTest(holds = true) { engine ->
            // Given: a persisted transfer's hold work nine runs in, as nine stops leave it, due now
            engine.waiting()
            runCurrent()
            engine.onlyWork().apply {
                runAttemptCount = 8
                lastEnqueueMs -= 64.minutes.inWholeMilliseconds
            }
            val run = engine.fake.start()
            runCurrent()

            // When: WorkManager stops it, and the query after the detach reads the work before WorkManager resets it
            engine.fake.resetsLate = true
            engine.fake.stop(run)
            runCurrent()

            // Then: the RUNNING work it read was the stopped run's own, back ENQUEUED until 128 min after its enqueue,
            // so a REPLACE that isn't expedited made a fresh work, due now, its count reset; nothing was appended
            engine.enqueued() shouldBe listOf(REPLACE to true, REPLACE to false)
            engine.fake.work.infos(photos).single().run {
                (id == run) shouldBe false
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 0
                nextRunInMs shouldBeLessThanOrEqual 0
            }
            engine.hold().mode shouldBe REQUESTED
        }

    @Test
    fun `WorkManager's re-run of a stopped run, read RUNNING before it attaches, is left to it and attaches`() =
        engineTest(holds = true) { engine ->
            // Given: a runnable persisted transfer whose hold run has run for 10 minutes, its work's first
            engine.waiting()
            runCurrent()
            val first = engine.fake.start()
            runCurrent()
            advanceTimeBy(10.minutes)

            // When: WorkManager stops it, and starts its work again before the query after the stop reads it, as it
            // does within about 25 ms of a stop (spike S1), the re-run attaching only after the answer
            val attach = CompletableDeferred<Unit>()
            engine.fake.rerunsBeforeRead = attach
            engine.fake.stop(first)
            runCurrent()

            // Then: the query read the same work RUNNING one run on, WorkManager's re-run, which it left alone: no
            // REPLACE stopped it
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.work.infos(photos).single().run {
                id shouldBe first
                state shouldBe RUNNING
                runAttemptCount shouldBe 2
            }
            engine.hold().run {
                runs.shouldBeEmpty()
                mode shouldBe REQUESTED
            }

            // When: the re-run attaches
            attach.complete(Unit)
            runCurrent()

            // Then: it holds the scope, and nothing more was asked of WorkManager
            engine.hold().runs.map { it.id to it.attempt } shouldBe listOf(first to 1)
            engine.fake.runningIds shouldBe setOf(first)
            engine.fake.queries shouldHaveSize 2
            engine.fake.enqueues shouldHaveSize 1
        }

    @Test
    fun `WorkManager's re-run of a stopped run that attaches while the query after the stop is in flight is kept`() =
        engineTest(holds = true) { engine ->
            // Given: a runnable persisted transfer whose hold run has run for 10 minutes
            engine.waiting()
            runCurrent()
            val first = engine.fake.start()
            runCurrent()
            advanceTimeBy(10.minutes)

            // When: WorkManager stops it and starts its work again before the query after the stop reads it, and the
            // re-run attaches while that query's answer is held
            val attach = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Unit>()
            engine.fake.rerunsBeforeRead = attach
            engine.fake.queryGate = answer
            engine.fake.stop(first)
            runCurrent()
            engine.hold().querying shouldBe true
            attach.complete(Unit)
            runCurrent()
            engine.fake.queryGate = null
            answer.complete(Unit)
            runCurrent()

            // Then: the re-run holds the scope, and the answer, read before it attached, enqueued nothing (G3)
            engine.hold().run {
                runs.map { it.id to it.attempt } shouldBe listOf(first to 1)
                querying shouldBe false
            }
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.runningIds shouldBe setOf(first)
        }

    @Test
    fun `a run that attaches while the query finding another process is in flight is let go at once`() =
        engineTest(holds = true) { engine ->
            // Given: a process that doesn't run WorkManager's workers, and the first query, which finds that out, held
            // in flight for a persisted transfer
            engine.fake.workersHere = false
            val answer = CompletableDeferred<Unit>()
            engine.fake.queryGate = answer
            engine.waiting()
            runCurrent()
            engine.hold().querying shouldBe true

            // When: WorkManager starts work it had here all the same, as its GreedyScheduler does in its default
            // process, the run attaches, and then the answer arrives
            engine.fake.work.enqueue(photos, REPLACE, expedited = false)
            val run = engine.fake.start()
            runCurrent()
            engine.hold().runs.map { it.id } shouldBe listOf(run)
            engine.fake.queryGate = null
            answer.complete(Unit)
            runCurrent()

            // Then: this process holds nothing, so the run was let go idle at once, with no debounce, and its work
            // SUCCEEDED; nothing was enqueued
            engine.states() shouldBe listOf(SUCCEEDED)
            engine.hold().run {
                runs.shouldBeEmpty()
                wanted shouldBe false
                mode shouldBe IDLE
            }
            engine.fake.enqueues.shouldBeEmpty()
        }

    @Test
    fun `a run that attaches after the answer finding another process is let go by the 5 s debounce`() =
        engineTest(holds = true) { engine ->
            // Given: a process that doesn't run WorkManager's workers, which its first query, for a persisted transfer,
            // found out
            engine.fake.workersHere = false
            engine.waiting()
            runCurrent()
            engine.fake.queries shouldHaveSize 1

            // When: WorkManager starts work it had here all the same, as its GreedyScheduler does in its default
            // process, the run attaches, and 4.9 s pass
            engine.fake.work.enqueue(photos, REPLACE, expedited = false)
            val run = engine.fake.start()
            runCurrent()
            engine.hold().fallsAt shouldBe 5_000_000_000L
            advanceTimeBy(4_900)
            runCurrent()

            // Then: the run is still held, as any run WorkManager starts itself, though nothing is wanted here
            engine.hold().runs.map { it.id } shouldBe listOf(run)
            engine.fake.runningIds shouldBe setOf(run)

            // When: 5 s have passed
            advanceTimeBy(100)
            runCurrent()

            // Then: it was let go idle and its work SUCCEEDED; nothing more was asked or enqueued
            engine.states() shouldBe listOf(SUCCEEDED)
            engine.hold().run {
                runs.shouldBeEmpty()
                wanted shouldBe false
            }
            engine.fake.queries shouldHaveSize 1
            engine.fake.enqueues.shouldBeEmpty()
        }

    @Test
    fun `a run attaching after the answer finding another process that is stopped within 5 s asks one more query`() =
        engineTest(holds = true) { engine ->
            // Given: a process that doesn't run WorkManager's workers, which its first query, for a persisted transfer,
            // found out, and a run WorkManager started there all the same, as its GreedyScheduler does in its default
            // process, attached
            engine.fake.workersHere = false
            engine.waiting()
            runCurrent()
            engine.fake.work.enqueue(photos, REPLACE, expedited = false)
            val run = engine.fake.start()
            runCurrent()
            engine.hold().runs.map { it.id } shouldBe listOf(run)

            // When: WorkManager stops it 1 s on, within its debounce, as when its network constraint is lost
            advanceTimeBy(1_000)
            engine.fake.stop(run, WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY)
            runCurrent()

            // Then: its detach asked one more query, which found another process again: nothing was enqueued or is
            // wanted, the process said so only once, and the work, ENQUEUED again, is left to WorkManager
            engine.fake.queries shouldHaveSize 2
            engine.fake.enqueues.shouldBeEmpty()
            engine.hold().run {
                runs.shouldBeEmpty()
                wanted shouldBe false
                querying shouldBe false
                mode shouldBe IDLE
            }
            engine.logger.messages.count { "doesn't run WorkManager's workers" in it.second } shouldBe 1
            engine.states() shouldBe listOf(ENQUEUED)
        }

    @Test
    fun `a submit during the first query leaves its answer standing, so a stream of submits still enqueues`() =
        engineTest(holds = true) { engine ->
            // Given: a query held in flight for a persisted transfer, each query after it held in turn
            var held = CompletableDeferred<Unit>()
            engine.fake.queryGate = held
            engine.waiting()
            runCurrent()

            repeat(5) {
                // When: another persisted transfer comes, the first while that query is in flight and each later one
                // asking a query of its own, and then the query in flight answers
                engine.waiting()
                runCurrent()
                val answering = held
                held = CompletableDeferred()
                engine.fake.queryGate = held
                answering.complete(Unit)
                runCurrent()
            }

            // Then: the first answer enqueued the work, the submit during its query changing nothing it read, and
            // each later submit's query found that work due
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.queries shouldHaveSize 5
            engine.hold().mode shouldBe REQUESTED
        }

    @Test
    fun `a transfer that isn't persisted wants no hold until the grant's first read, which found the app visible`() =
        runTest(timeout = 10.seconds) {
            // Given: the process's monitors, not yet started, in an app in the foreground
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
            val monitors = testPlatformMonitors(CoroutineScope(StandardTestDispatcher(testScheduler)), importance)
            val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
            engine.running {
                // When: a transfer that isn't persisted is the first work, which starts the monitors
                engine.submit(engine.machine(startsAttempt = false))
                runCurrent()

                // Then: until the first read the grant wasn't known, so nothing was asked, and the read found the app
                // visible, so nothing is wanted
                engine.coordinator.snapshot().gate.grant.run {
                    known shouldBe true
                    visible shouldBe true
                }
                engine.fake.queries.shouldBeEmpty()
                engine.hold().wanted shouldBe false

                // When: the app leaves the foreground, as the next read finds
                importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
                monitors.reread()
                runCurrent()

                // Then: the hold rose
                engine.enqueued() shouldBe listOf(REPLACE to true)
            }
        }

    @Test
    fun `the grant's first read finding the app visible regains nothing, so a requested work isn't asked about`() =
        engineTest(
            gate = {
                RunGate(
                    GrantState(
                        visible = false,
                        holdAttached = false,
                        epoch = 0,
                        activityStarted = false,
                        known = false
                    ),
                    NetworkState(available = true, validated = true, blocked = false, epoch = 0)
                )
            },
            holds = true
        ) { engine ->
            // Given: a coordinator whose grant hasn't been read, and a persisted transfer whose hold work is requested
            engine.waiting()
            runCurrent()
            engine.hold().mode shouldBe REQUESTED

            // When: the first read finds the app visible
            engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
            runCurrent()

            // Then: no visibility was regained, so nothing was asked
            engine.fake.queries shouldHaveSize 1

            // When: the app loses visibility and regains it
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            runCurrent()
            engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 1))
            runCurrent()

            // Then: that is a runnable transition, which asks about the requested work again
            engine.fake.queries shouldHaveSize 2
        }

    @Test
    fun `the app's cancel ends at regained visibility, a bind or a resume, each enqueuing the work again`() =
        engineTest(holds = true) { engine ->
            // Given: a persisted upload that runs
            val upload = engine.uploading()
            runCurrent()
            upload.handle.state shouldBe S3TransferState.IN_PROGRESS

            transitions(engine, upload).forEachIndexed { index, (name, transition) ->
                withClue(name) {
                    // Given: WorkManager runs the work, and the app's cancelAllWork stops the run
                    engine.fake.start()
                    runCurrent()
                    engine.fake.cancelByApp()
                    runCurrent()
                    engine.hold().mode shouldBe CANCELLED_BY_APP

                    // When: the transition comes
                    transition()
                    runCurrent()

                    // Then: it ended the app's cancel: a REPLACE enqueued the work again
                    engine.fake.enqueues shouldHaveSize index + 2
                    engine.fake.enqueues.last().policy shouldBe REPLACE
                    engine.states() shouldBe listOf(ENQUEUED)
                    engine.hold().mode shouldBe REQUESTED
                }
            }
        }

    @Test
    fun `a bound client's lists and binds are no runnable transition, and a new client's list is one`() =
        engineTest(holds = true) { engine ->
            // Given: a run attached for a persisted transfer, and the app's cancelAllWork, which stops the run
            engine.waiting()
            runCurrent()
            engine.fake.start()
            runCurrent()
            engine.fake.cancelByApp()
            runCurrent()
            engine.hold().mode shouldBe CANCELLED_BY_APP
            val queries = engine.fake.queries.size

            // When: the client that submitted lists three times, each call binding its context before its WorkManager
            // check (§4.7), and its context is bound again, as a registration binds one
            repeat(3) { engine.coordinator.listTransfers(engine.context).shouldBeSuccess() }
            engine.coordinator.bind(engine.context)
            runCurrent()

            // Then: none of them binds anything, so the app's cancel stands, and nothing is asked
            engine.hold().mode shouldBe CANCELLED_BY_APP
            engine.fake.queries shouldHaveSize queries
            engine.fake.enqueues shouldHaveSize 1
            engine.states() shouldBe listOf(CANCELLED)

            // When: a client not bound here lists
            val listing = testContext()
            engine.coordinator.listTransfers(listing).shouldBeSuccess()
            runCurrent()

            // Then: its context's bind is a runnable transition, as a new client's registration is: a REPLACE
            // enqueued the work again
            engine.fake.enqueues shouldHaveSize 2
            engine.fake.enqueues.last().policy shouldBe REPLACE
            engine.states() shouldBe listOf(ENQUEUED)
            engine.hold().mode shouldBe REQUESTED

            // When: both clients list again while the work waits for its run
            val asked = engine.fake.queries.size
            repeat(3) {
                engine.coordinator.listTransfers(engine.context).shouldBeSuccess()
                engine.coordinator.listTransfers(listing).shouldBeSuccess()
            }
            runCurrent()

            // Then: nothing more is asked of WorkManager
            engine.fake.queries shouldHaveSize asked
            engine.fake.enqueues shouldHaveSize 2
        }

    @Test
    fun `a requested work found succeeded or failed is replaced at regained visibility, a bind or a resume`() =
        engineTest(holds = true) { engine ->
            // Given: a persisted upload that runs, its hold work requested
            val upload = engine.uploading()
            runCurrent()
            engine.hold().mode shouldBe REQUESTED
            val ends = listOf(SUCCEEDED, FAILED, SUCCEEDED)

            transitions(engine, upload).zip(ends).forEachIndexed { index, (transition, end) ->
                withClue(transition.first) {
                    // When: WorkManager finishes the work with no attach here, and the transition comes
                    engine.onlyWork().state = end
                    transition.second()
                    runCurrent()

                    // Then: its query replaced the finished work
                    engine.fake.enqueues shouldHaveSize index + 2
                    engine.fake.enqueues.last().policy shouldBe REPLACE
                    engine.states() shouldBe listOf(ENQUEUED)
                }
            }
        }

    @Test
    fun `a transfer submitted while the query after the app's cancel is in flight ends that cancel`() =
        engineTest(holds = true) { engine ->
            // Given: a run attached for a persisted transfer, and the query after its detach held in flight
            engine.waiting()
            runCurrent()
            engine.fake.start()
            runCurrent()
            val held = CompletableDeferred<Unit>()
            engine.fake.queryGate = held

            // When: the app cancels the work, and a new persisted transfer is submitted during the detach's query
            engine.fake.cancelByApp()
            runCurrent()
            engine.hold().querying shouldBe true
            engine.waiting()
            runCurrent()
            engine.hold().recheck shouldBe true
            engine.fake.queryGate = null
            held.complete(Unit)
            runCurrent()

            // Then: the answer stood for both, and the submit's runnable transition ended the cancel: a REPLACE
            // enqueued the work, with no other query
            engine.fake.queries shouldHaveSize 2
            engine.fake.enqueues.map { it.policy } shouldBe listOf(REPLACE, REPLACE)
            engine.states() shouldBe listOf(ENQUEUED)
            engine.hold().mode shouldBe REQUESTED
        }

    @Test
    fun `a query after the app's cancel that fails is asked again in 30 s for its own reasons, so the cancel stands`() =
        engineTest(holds = true) { engine ->
            // Given: a run attached for a persisted transfer
            engine.waiting()
            runCurrent()
            engine.fake.start()
            runCurrent()

            // When: the app's cancelAllWork stops the run, and the query after its detach fails
            engine.fake.queryFailure = IllegalStateException("The work database is damaged.")
            engine.fake.cancelByApp()
            runCurrent()
            engine.hold().run {
                mode shouldBe IDLE
                retryAt shouldBe 30_000_000_000L
            }

            // When: 30 s pass with no runnable transition
            advanceTimeBy(30_000)
            runCurrent()

            // Then: the re-query, after a detach and no transition, found the work CANCELLED: the app's cancel stands
            engine.fake.queries shouldHaveSize 3
            engine.hold().mode shouldBe CANCELLED_BY_APP
            engine.fake.enqueues shouldHaveSize 1
            engine.states() shouldBe listOf(CANCELLED)
        }

    @Test
    fun `a REPLACE after a stop that fails is asked for again in 30 s, still not expedited`() =
        engineTest(holds = true) { engine ->
            // Given: a run attached for a persisted transfer, its work five runs in, so a stop backs it off 4 minutes
            engine.waiting()
            runCurrent()
            engine.onlyWork().apply {
                runAttemptCount = 4
                lastEnqueueMs -= 4.minutes.inWholeMilliseconds
            }
            val run = engine.fake.start()
            runCurrent()

            // When: WorkManager stops it, and the REPLACE the query after the stop asks for fails
            engine.fake.enqueueFailure = IllegalStateException("The work database is full.")
            engine.fake.stop(run)
            runCurrent()
            engine.hold().retryAt shouldBe 30_000_000_000L

            // When: 30 s pass
            advanceTimeBy(30_000)
            runCurrent()

            // Then: the re-query found the work still backing off, and replaced it with a request that isn't expedited
            engine.enqueued() shouldBe listOf(REPLACE to true, REPLACE to false, REPLACE to false)
            engine.fake.work.infos(photos).single().run {
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 0
            }
        }

    @Test
    fun `a query that fails is logged once and asked again after 30 s, which enqueues the work`() =
        engineTest(holds = true) { engine ->
            // Given: a query that fails, as a damaged work database's would
            engine.fake.queryFailure = IllegalStateException("The work database is damaged.")

            // When: a persisted transfer is submitted
            engine.waiting()
            runCurrent()

            // Then: it was logged, nothing was enqueued, and the wake sleeps until the re-query 30 s on
            val warned = engine.logger.messages.count { (level, text) ->
                level == LogLevel.Warn &&
                    "query failed" in text
            }
            warned shouldBe 1
            engine.fake.enqueues.shouldBeEmpty()
            engine.coordinator.snapshot().run {
                hold.mode shouldBe IDLE
                hold.retryAt shouldBe 30_000_000_000L
                wakeDeadline shouldBe 30_000_000_000L
            }

            // When: 30 s pass
            advanceTimeBy(30_000)
            runCurrent()

            // Then: the re-query found no work, and enqueued it
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to true)
        }

    @Test
    fun `a paused transfer isn't runnable, so the run is let go 5 s after the pause, and a resume holds again`() =
        engineTest(holds = true) { engine ->
            // Given: a persisted upload that runs, with a run attached
            val upload = engine.uploading()
            runCurrent()
            engine.fake.start()
            runCurrent()

            // When: it is paused, and 5 s pass
            upload.operation.pause()
            runCurrent()
            upload.handle.state shouldBe S3TransferState.PAUSED
            engine.coordinator.snapshot().holdRunnable shouldBe 0
            advanceTimeBy(5_000)
            runCurrent()

            // Then: nothing was runnable for 5 s: the run was let go idle, and its work SUCCEEDED
            engine.states() shouldBe listOf(SUCCEEDED)
            engine.hold().run {
                runs.shouldBeEmpty()
                wanted shouldBe false
            }

            // When: it is resumed
            upload.operation.resume()
            runCurrent()

            // Then: it is runnable again, so the hold rose, and its query replaced the finished work
            engine.coordinator.snapshot().holdRunnable shouldBe 1
            engine.enqueued() shouldBe listOf(REPLACE to true, REPLACE to true)
            engine.states() shouldBe listOf(ENQUEUED)
        }

    @Test
    fun `a transfer counts runnable once however many steps it takes, so its end lets the run go 5 s later`() =
        engineTest(holds = true) { engine ->
            // Given: a persisted upload whose PutObject waits, then reports progress twice and succeeds
            val put = CompletableDeferred<Unit>()
            engine.transport.script(PUT, waitsFor(put, moves(40, 60, then = putSucceeds())))
            val upload = engine.submit(engine.machine(persists = true), persisted = true)
            runCurrent()
            engine.fake.start()
            runCurrent()
            engine.coordinator.snapshot().holdRunnable shouldBe 1

            // When: it runs to its end, through its slot grant, two progress steps and its success
            put.complete(Unit)
            runCurrent()

            // Then: it completed and counts for nothing, so 5 s later the run was let go idle
            upload.operation.result().shouldBeSuccess()
            engine.coordinator.snapshot().holdRunnable shouldBe 0
            advanceTimeBy(5_000)
            runCurrent()
            engine.states() shouldBe listOf(SUCCEEDED)
        }

    @Test
    fun `a work due within 1 s is left to WorkManager, and one due later than that is replaced`() =
        engineTest(holds = true) { engine ->
            // Given: two scopes' hold work, each run once and backing off 30 s: one due in 0.5 s, the other in 1.5 s
            listOf(photos to 29_500L, videos to 28_500L).forEach { (scope, sinceEnqueue) ->
                engine.fake.work.enqueue(scope, REPLACE, expedited = false).apply {
                    runAttemptCount = 1
                    lastEnqueueMs -= sinceEnqueue
                }
            }

            // When: each scope gets a persisted transfer
            engine.waiting()
            engine.submit(
                engine.machine(persists = true, startsAttempt = false),
                persisted = true,
                coordinator = engine.runtime.registry.coordinator(videos)
            )
            runCurrent()

            // Then: only the one due later than 1 s was replaced
            engine.fake.enqueues.map { it.scope to it.policy } shouldBe listOf(videos to REPLACE)
            engine.fake.work.infos(photos).single().runAttemptCount shouldBe 1
        }

    @Test
    fun `a run that attaches while the store loads is held until the load has answered, then 5 s more`() =
        engineTest(holds = true) { engine ->
            // Given: a store whose load takes long, as a large or damaged one's can, and work WorkManager kept
            val loading = CompletableDeferred<Unit>()
            engine.store.holding = { line -> loading.takeIf { line == "load" } }
            engine.fake.work.enqueue(photos, REPLACE, expedited = false)

            // When: WorkManager starts it, so its run attaches and loads the store, and 10 s pass
            engine.fake.start()
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            // Then: the run is held, its debounce not begun
            engine.coordinator.snapshot().run {
                reattach.shouldBeInstanceOf<Reattach.Loading>()
                hold.runs shouldHaveSize 1
                hold.finishing.shouldBeEmpty()
                hold.fallsAt shouldBe null
            }

            // When: the load answers, with nothing to rebuild
            loading.complete(Unit)
            runCurrent()

            // Then: the debounce began then, and 5 s later the run was let go idle
            engine.hold().fallsAt shouldBe 15_000_000_000L
            advanceTimeBy(5_000)
            runCurrent()
            engine.states() shouldBe listOf(SUCCEEDED)
        }

    @Test
    fun `a run whose reattach finds the store out of reach retries at once, its work backing off`() = engineTest(
        store = RecordingTransferStore(failing = { it == "open" }),
        holds = true,
        storeExists = { true }
    ) { engine ->
        // Given: work WorkManager kept for a scope whose store file can't be opened
        val work = engine.fake.work.enqueue(photos, REPLACE, expedited = false)

        // When: WorkManager starts it, and its reattach finds the store out of reach, with nothing runnable
        engine.fake.start()
        runCurrent()

        // Then: §5.9's Retry, at once, not after the 5 s debounce: the run's transfers are in a store it can't read,
        // so its work backs off 30 s, the coordinator leaving it to WorkManager until the hold rises again, and the
        // next need reads the store again
        engine.coordinator.snapshot().run {
            reattach.shouldBeInstanceOf<Reattach.OutOfReach>()
            hold.runs.shouldBeEmpty()
            hold.mode shouldBe IDLE
        }
        engine.fake.work.infos(photos).single().run {
            id shouldBe work.id
            state shouldBe ENQUEUED
            runAttemptCount shouldBe 1
            nextRunInMs shouldBe 30_000L
        }
        engine.fake.enqueues.shouldBeEmpty()
        engine.logger.messages shouldContain
            (LogLevel.Debug to "Transfer coordinator ${photos.hash16} can't reach its store, so its hold run retries.")
    }

    @Test
    fun `a coordinator starts the gate's monitors at its first submit, store load or hold run, never when built`() =
        runTest(timeout = 10.seconds) {
            val monitors = CountingMonitors()
            val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
            engine.running {
                // Given: three scopes' coordinators, built
                val music = ScopeKey.of("my-music", "us-east-1")
                val built = listOf(photos, videos, music).map { engine.runtime.registry.coordinator(it) }
                runCurrent()
                monitors.starts.get() shouldBe 0

                // When: the first gets a transfer that isn't persisted, which loads no store
                engine.submit(engine.machine(startsAttempt = false))
                runCurrent()

                // Then: the submit started them
                monitors.starts.get() shouldBe 1

                // When: WorkManager starts the second's hold work, and its run attaches
                engine.fake.work.enqueue(videos, REPLACE, expedited = false)
                engine.fake.start(videos)
                runCurrent()

                // Then: the run's store load started them
                monitors.starts.get() shouldBe 2

                // When: a client is built for the third: a warm start
                built[2].warmStart()
                runCurrent()

                // Then: its store load started them
                monitors.starts.get() shouldBe 3
            }
        }

    @Test
    fun `a shutdown lets a run go to retry whose attach it never applied`() = runTest(timeout = 10.seconds) {
        // Given: a coordinator, and a run whose attach is sent but not yet applied
        val engine = EngineHarness(testScheduler, holds = true)
        val coordinator = engine.coordinator
        runCurrent()
        val run = HoldRun(UUID.randomUUID(), photos, attempt = 0)
        coordinator.attachHold(run) shouldBe true

        // When: its runtime stops for good before the pump applies it
        engine.runtime.shutdownForTests()

        // Then: the run was let go to retry, so its worker doesn't wait for ever
        run.outcome.isCompleted shouldBe true
        run.outcome.await() shouldBe HoldOutcome.RETRY
        engine.checkEnd()
    }

    private companion object {
        // The PutObjects an uploading() transfer may send: its first, and one per resume.
        const val PUTS = 4

        // The rows of the collected-future test that read before WorkManager fails the work, and after the app's prune.
        const val READ_FIRST = "read before WorkManager fails the work"
        const val PRUNED_FIRST = "the app's prune first"

        // A hidden process on a usable network, its grant known, with no hold run attached.
        val HIDDEN = RunGate(
            GrantState(visible = false, holdAttached = false, epoch = 0),
            NetworkState(available = true, validated = true, blocked = false, epoch = 0)
        )
    }
}
