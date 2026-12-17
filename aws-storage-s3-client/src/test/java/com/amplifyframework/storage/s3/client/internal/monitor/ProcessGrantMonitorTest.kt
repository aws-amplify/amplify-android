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
package com.amplifyframework.storage.s3.client.internal.monitor

import android.app.Activity
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.Application
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferCoordinator
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.work.HoldRun
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.HEAD
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.Importance
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.testPlatformMonitors
import com.amplifyframework.storage.s3.client.support.waitsFor
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The process's grant (§5.8): the started-activity count, a registration after activities started, the explicit
 * importance set, hold runs and epochs, as the Application's lifecycle callbacks and `getMyMemoryState` give them;
 * then, through the process's real monitors wired to a coordinator, its 30 s importance poll, on virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProcessGrantMonitorTest {
    private val activity = mockk<Activity>()
    private val head = AttemptRequest.Head(HeadRequest(ObjectTarget(photos, "a.txt", accelerate = false)))
    private val uploaded = TransferValue.Upload(S3UploadResult(S3Item("a.txt")))

    // A grant monitor as on [sdkInt], API 36 unless a test says.
    private fun TestScope.monitor(importance: Importance, sdkInt: Int = 36) =
        ProcessGrantMonitor(CoroutineScope(StandardTestDispatcher(testScheduler)), importance::read, sdkInt)

    // The process's monitors over this test's scheduler, reading [importance], on a usable network, as on [sdkInt].
    private fun TestScope.monitors(importance: Importance, sdkInt: Int = 36) =
        testPlatformMonitors(CoroutineScope(StandardTestDispatcher(testScheduler)), importance, sdkInt = sdkInt)

    // A transfer that sends one HeadObject, a control request, and ends with it.
    private fun EngineHarness.control(): TransferId {
        val id = TransferId.random()
        val tag = AttemptTag(id, 0, 1)
        submit(
            ScriptedMachine(id) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(TransferAction.StartAttempt(tag, head))
                    is TransferEvent.AttemptEnded -> listOf(TransferAction.Finish(Result.Success(uploaded)))
                    else -> emptyList()
                }
            },
            id
        )
        return id
    }

    // A transfer that aborts a multipart upload, the coordinator's own action, and ends at once.
    private fun EngineHarness.aborting() {
        val id = TransferId.random()
        val abort = AbortRequest(ObjectTarget(photos, "b.txt", accelerate = false), "upload-1")
        submit(
            ScriptedMachine(id) { event ->
                if (event == TransferEvent.Start) {
                    listOf(TransferAction.AbortUpload(abort), TransferAction.Finish(Result.Success(uploaded)))
                } else {
                    emptyList()
                }
            },
            id
        )
    }

    @Test
    fun `a started activity makes the process visible, and once its importance follows its stop, it isn't`() =
        runTest(timeout = 10.seconds) {
            // Given: a monitor registered while the app is cached, so not visible
            val importance = Importance()
            val monitor = monitor(importance)
            val application = mockk<Application>(relaxed = true)
            monitor.register(application)
            runCurrent()
            verify { application.registerActivityLifecycleCallbacks(monitor) }
            monitor.state shouldBe GrantState(visible = false, holdAttached = false, epoch = 0, activityStarted = false)

            // When: an activity starts, and the app is in the foreground
            importance.now = RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            monitor.onActivityStarted(activity)
            runCurrent()

            // Then: visible, from the activity
            monitor.state shouldBe GrantState(visible = true, holdAttached = false, epoch = 0, activityStarted = true)

            // When: it stops, while the importance still lags at the foreground's
            monitor.onActivityStopped(activity)
            runCurrent()

            // Then: still visible, on the importance alone
            monitor.state shouldBe GrantState(visible = true, holdAttached = false, epoch = 0, activityStarted = false)

            // When: the app is cached, and 1 s passes since the last stop
            importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
            advanceTimeBy(1_000)
            runCurrent()

            // Then: the second read found it: not visible, the loss growing the epoch
            monitor.state shouldBe GrantState(visible = false, holdAttached = false, epoch = 1, activityStarted = false)
        }

    @Test
    fun `a registration after an activity started sees it through the importance, and its uncounted stop`() =
        runTest(timeout = 10.seconds) {
            // Given: an activity already started when the monitor registers
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
            val monitor = monitor(importance)

            // When
            monitor.register(mockk(relaxed = true))
            runCurrent()

            // Then: visible, on the importance read at registration
            monitor.state.visible shouldBe true

            // When: that activity stops, which the count never saw start, and the app is then cached
            importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
            monitor.onActivityStopped(activity)
            runCurrent()

            // Then: the count stays at 0, and the read at the stop takes visibility away
            monitor.state shouldBe GrantState(visible = false, holdAttached = false, epoch = 1, activityStarted = false)

            // When: an activity starts again
            monitor.onActivityStarted(activity)
            runCurrent()

            // Then: one activity is counted
            monitor.state.activityStarted shouldBe true
        }

    @Test
    fun `only the importances 100, 125 and 200 make the process visible`() = runTest(timeout = 10.seconds) {
        // Given: each importance a process can report, among them API 26's perceptible and API 28's screen-off top
        val visible = listOf(
            RunningAppProcessInfo.IMPORTANCE_FOREGROUND,
            RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE,
            RunningAppProcessInfo.IMPORTANCE_VISIBLE
        )
        val hidden = listOf(130, 150, 230, 300, 325, 400, 1_000)

        (visible.map { it to true } + hidden.map { it to false }).forEach { (level, expected) ->
            // When: the monitor reads it
            val monitor = monitor(Importance(level))
            monitor.reread()
            runCurrent()

            // Then: known, and visible only for the three
            (level to monitor.state.visible) shouldBe (level to expected)
            monitor.state.known shouldBe true
        }
    }

    @Test
    fun `the grant isn't known until the first read or started activity, and a read that fails makes it known`() =
        runTest(timeout = 10.seconds) {
            // Given: monitors that have read nothing yet
            val unread = monitor(Importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND))
            val started = monitor(Importance())
            val failing = ProcessGrantMonitor(
                CoroutineScope(StandardTestDispatcher(testScheduler)),
                readImportance = { throw SecurityException("No memory state for this process.") }
            )

            // Then: none is known
            listOf(unread, started, failing).forEach { it.state.known shouldBe false }

            // When: one hears an activity start before any read, and another reads, failing
            started.onActivityStarted(activity)
            failing.reread()

            // Then: the activity made the first known at once; the failed read, once it ran, made the other known,
            // not visible
            started.state shouldBe GrantState(visible = true, holdAttached = false, epoch = 0, activityStarted = true)
            runCurrent()
            failing.state shouldBe GrantState(visible = false, holdAttached = false, epoch = 0, activityStarted = false)
            unread.state.known shouldBe false
        }

    @Test
    fun `job-backed hold runs grant the process, and the last one's end takes the grant back with a new epoch`() =
        runTest(timeout = 10.seconds) {
            // Given: a process whose grant hasn't been read
            val monitor = monitor(Importance())

            // When: two runs that JobScheduler started attach, and one detaches
            monitor.holdRuns(1, withNetwork = true)
            monitor.holdRuns(1, withNetwork = true)
            monitor.holdRuns(-1, withNetwork = true)

            // Then: still granted, though visibility isn't known yet
            monitor.state shouldBe
                GrantState(visible = false, holdAttached = true, epoch = 0, activityStarted = false, known = false)
            monitor.state.isGranted shouldBe true

            // When: the last one detaches
            monitor.holdRuns(-1, withNetwork = true)

            // Then: not granted, its loss growing the epoch
            monitor.state shouldBe
                GrantState(visible = false, holdAttached = false, epoch = 1, activityStarted = false, known = false)
        }

    @Test
    fun `from API 31 a run grants only while job-backed, by the network it started with or an importance up to 230`() =
        runTest(timeout = 10.seconds) {
            // Given: a cached process on API 31
            val importance = Importance()
            val monitor = monitor(importance, sdkInt = 31)

            // When: a run with no network attaches, as GreedyScheduler starts one in-process
            monitor.holdRuns(1, withNetwork = false)
            runCurrent()

            // Then: the importance was read at the attach, cached, so the run grants nothing
            importance.reads shouldBe 1
            monitor.state shouldBe GrantState(visible = false, holdAttached = false, epoch = 0, activityStarted = false)

            // When: JobScheduler binds the process, and the re-read 1 s after the attach comes
            importance.now = RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE
            advanceTimeBy(1_000)
            runCurrent()

            // Then: job-bound at 230, so the run is backed and grants
            importance.reads shouldBe 2
            monitor.state shouldBe GrantState(visible = false, holdAttached = true, epoch = 0, activityStarted = false)

            // When: the binding ends before the re-read 5 s after the attach
            importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
            advanceTimeBy(4_000)
            runCurrent()

            // Then: the backed grant is lost, with a new epoch, and nothing more is read
            importance.reads shouldBe 3
            monitor.state shouldBe GrantState(visible = false, holdAttached = false, epoch = 1, activityStarted = false)
            advanceTimeBy(60_000)
            runCurrent()
            importance.reads shouldBe 3

            // When: a run that JobScheduler started attaches, with a network
            monitor.holdRuns(1, withNetwork = true)

            // Then: it grants at once, before any read; its attach is read once, with no re-reads
            monitor.state shouldBe GrantState(visible = false, holdAttached = true, epoch = 1, activityStarted = false)
            advanceTimeBy(60_000)
            runCurrent()
            importance.reads shouldBe 4
        }

    @Test
    fun `below API 31 any attached run grants, and its attach reads nothing`() = runTest(timeout = 10.seconds) {
        // Given: a cached process on API 30, where no freezer or network cut needs a job behind a run (spike S6)
        val importance = Importance()
        val monitor = monitor(importance, sdkInt = 30)

        // When: a run with no network attaches
        monitor.holdRuns(1, withNetwork = false)
        advanceTimeBy(60_000)
        runCurrent()

        // Then: it grants, and nothing was read for it
        monitor.state.holdAttached shouldBe true
        importance.reads shouldBe 0
    }

    @Test
    fun `from API 31 no read from before a run with no network attaches backs it, so it waits for its own reads`() =
        runTest(timeout = 10.seconds) {
            listOf(false, true).forEach { readWithNoRun ->
                withClue(if (readWithNoRun) "a read while no run was attached" else "the last run's attach read") {
                    // Given: a hidden process on API 34, job-bound at 230 under a run JobScheduler started, read at its
                    // attach, which then detached; in one row, read at 230 again while no run was attached
                    val importance = Importance(RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE)
                    val monitor = monitor(importance, sdkInt = 34)
                    monitor.holdRuns(1, withNetwork = true)
                    runCurrent()
                    monitor.holdRuns(-1, withNetwork = true)
                    if (readWithNoRun) {
                        monitor.reread()
                        runCurrent()
                    }
                    val heard = mutableListOf<GrantState>()
                    monitor.subscribe { heard += it }

                    // When: the process is cached, and a run with no network attaches, as WorkManager's re-run does
                    // 11-28 ms after a window ends (spike S6)
                    importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
                    monitor.holdRuns(1, withNetwork = false)

                    // Then: the 230 from before backs nothing, so no state granted the run before its own reads, nor
                    // after them, at 400
                    monitor.state.holdAttached shouldBe false
                    runCurrent()
                    advanceTimeBy(5_000)
                    runCurrent()
                    heard.none { it.holdAttached } shouldBe true
                    monitor.state shouldBe
                        GrantState(visible = false, holdAttached = false, epoch = 1, activityStarted = false)
                }
            }
        }

    @Test
    fun `from API 31 a detach that leaves the grant to the importance reads it again, now and 1 s and 5 s on`() =
        runTest(timeout = 10.seconds) {
            // Given: a hidden process on API 34, job-bound at 230, with a run JobScheduler started, with a network, and
            // one GreedyScheduler started for another scope, with none, read at each attach and 1 s and 5 s after the
            // second
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE)
            val monitor = monitor(importance, sdkInt = 34)
            monitor.holdRuns(1, withNetwork = true)
            monitor.holdRuns(1, withNetwork = false)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            importance.reads shouldBe 4
            monitor.state shouldBe GrantState(visible = false, holdAttached = true, epoch = 0, activityStarted = false)

            // When: the run with the network detaches as its job ends, the importance still 230, as it can be at a
            // window's stop (spike S6)
            monitor.holdRuns(-1, withNetwork = true)

            // Then: no read from before backs the other run, so the grant is lost at once, with a new epoch
            monitor.state shouldBe GrantState(visible = false, holdAttached = false, epoch = 1, activityStarted = false)

            // When: the read at the detach comes
            runCurrent()

            // Then: it found 230, so the other run is backed again
            importance.reads shouldBe 5
            monitor.state.holdAttached shouldBe true

            // When: the job's end reaches the importance, and the re-read 1 s after the detach comes
            importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
            advanceTimeBy(1_000)
            runCurrent()

            // Then: the grant is lost again, with another epoch; the re-read 5 s after the detach is the last
            importance.reads shouldBe 6
            monitor.state shouldBe GrantState(visible = false, holdAttached = false, epoch = 2, activityStarted = false)
            advanceTimeBy(60_000)
            runCurrent()
            importance.reads shouldBe 7

            // When: the last run detaches
            monitor.holdRuns(-1, withNetwork = false)
            advanceTimeBy(60_000)
            runCurrent()

            // Then: nothing is read for it, with no run left to back
            importance.reads shouldBe 7
        }

    @Test
    fun `an activity recreated while visible, as battery saver does, keeps the grant with no new epoch`() =
        runTest(timeout = 10.seconds) {
            // Given: a visible app, its activity started and its importance 100
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
            val monitor = monitor(importance)
            monitor.register(mockk(relaxed = true))
            monitor.onActivityStarted(activity)
            runCurrent()
            val heard = mutableListOf<GrantState>()
            monitor.subscribe { heard += it }

            // When: battery saver turns on, recreating the activity: the count goes 1, 0, 1 within 20 ms (spike S6)
            monitor.onActivityStopped(activity)
            advanceTimeBy(20)
            monitor.onActivityStarted(activity)
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()

            // Then: visible throughout, at the epoch it had
            heard.map { it.visible }.distinct() shouldBe listOf(true)
            heard.map { it.epoch }.distinct() shouldBe listOf(0L)
            monitor.state shouldBe GrantState(visible = true, holdAttached = false, epoch = 0, activityStarted = true)
        }

    @Test
    fun `a subscriber hears the current state first, then each change once, in order`() =
        runTest(timeout = 10.seconds) {
            // Given: a monitor with a job-backed hold run attached, its visibility not yet read
            val monitor = monitor(Importance())
            monitor.holdRuns(1, withNetwork = true)

            // When: a subscriber joins, and then the run detaches and an activity starts
            val heard = mutableListOf<GrantState>()
            monitor.subscribe { heard += it }
            monitor.holdRuns(-1, withNetwork = true)
            monitor.onActivityStarted(activity)
            runCurrent()

            // Then: every state in the order it came, none twice; the activity made the grant known
            heard shouldBe listOf(
                GrantState(visible = false, holdAttached = true, epoch = 0, activityStarted = false, known = false),
                GrantState(visible = false, holdAttached = false, epoch = 1, activityStarted = false, known = false),
                GrantState(visible = true, holdAttached = false, epoch = 1, activityStarted = true)
            )
        }

    @Test
    fun `with a transfer running on the importance alone, 125 then 400 with no callback loses the grant in 30 s`() =
        runTest(timeout = 10.seconds) {
            // Given: an app whose own FGS makes it visible, with no started activity, and a running upload
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)
            val monitors = monitors(importance)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors)
            engine.running {
                engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
                val upload = engine.submit(engine.machine())
                runCurrent()
                upload.handle.state shouldBe S3TransferState.IN_PROGRESS
                engine.coordinator.snapshot().importancePollAt shouldBe 30_000_000_000L

                // When: the FGS stops, which has no callback, and 30 s pass
                importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
                advanceTimeBy(30_000)
                runCurrent()

                // Then: the poll read the importance again, and the coordinator lost its grant with a new epoch
                importance.reads shouldBe 2
                engine.coordinator.snapshot().gate.grant shouldBe
                    GrantState(visible = false, holdAttached = false, epoch = 1, activityStarted = false)
            }
        }

    @Test
    fun `a running transfer polls the importance only once visibility rests on it alone, a hold run attached or not`() =
        runTest(timeout = 10.seconds) {
            // Given: a visible app, with a started activity, and a running upload
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
            val monitors = monitors(importance)
            val grant = monitors.grant
            grant.onActivityStarted(activity)
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors)
            engine.running {
                engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
                engine.submit(engine.machine())
                runCurrent()

                // Then: the activity's callbacks say when visibility ends, so nothing is polled
                engine.coordinator.snapshot().importancePollAt shouldBe null

                // When: the activity stops, the app's own FGS keeps it visible, and a hold run attaches
                importance.now = RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
                grant.onActivityStopped(activity)
                grant.holdRuns(1, withNetwork = true)
                runCurrent()

                // Then: the run grants the process but says nothing of its visibility, which rests on the importance
                // alone: the poll is armed
                engine.coordinator.snapshot().importancePollAt shouldBe 30_000_000_000L

                // When: the run detaches
                grant.holdRuns(-1, withNetwork = true)
                runCurrent()

                // Then: the poll stays armed
                engine.coordinator.snapshot().importancePollAt shouldBe 30_000_000_000L
            }
        }

    @Test
    fun `with a hold run attached, an FGS that stops is seen within 30 s, so a hidden download keeps the hold`() =
        runTest(timeout = 10.seconds) {
            // Given: an app visible through its own FGS, with no started activity; a persisted upload that waits and a
            // download that isn't persisted; and the hold run JobScheduler started for them, attached
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)
            val monitors = monitors(importance)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
            engine.running {
                val saved = engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
                engine.submit(engine.machine(startsAttempt = false))
                runCurrent()
                checkNotNull(engine.holds).start(withNetwork = true)
                runCurrent()
                engine.coordinator.snapshot().run {
                    gate.grant.holdAttached shouldBe true
                    gate.grant.visible shouldBe true
                    importancePollAt shouldBe 30_000_000_000L
                }

                // When: the FGS stops, which has no callback, the process reading 230 as a job-bound one does (spike
                // S1), and 30 s pass
                importance.now = RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE
                advanceTimeBy(30_000)
                runCurrent()

                // Then: the poll found the app hidden
                engine.coordinator.snapshot().gate.grant.visible shouldBe false

                // When: the persisted upload ends, and 5 s pass
                saved.operation.cancel()
                runCurrent()
                advanceTimeBy(5_000)
                runCurrent()

                // Then: the download, hidden, still wants the hold, so the run is held
                engine.coordinator.snapshot().hold.run {
                    runs shouldHaveSize 1
                    finishing.shouldBeEmpty()
                    wanted shouldBe true
                }
            }
        }

    @Test
    fun `with no transfer, no importance poll is armed, visible or hidden`() = runTest(timeout = 10.seconds) {
        listOf(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE, RunningAppProcessInfo.IMPORTANCE_CACHED)
            .forEach { level ->
                // Given: a process visible on the importance alone, or hidden, and a coordinator with nothing to do
                val importance = Importance(level)
                val monitors = monitors(importance)
                monitors.start()
                runCurrent()
                val engine = EngineHarness(testScheduler, monitors = monitors)
                engine.running {
                    engine.coordinator.snapshot()

                    // When: a minute passes
                    advanceTimeBy(60_000)
                    runCurrent()

                    // Then: nothing was polled, since nothing waits or runs
                    engine.coordinator.snapshot().run {
                        importancePollAt shouldBe null
                        wakeDeadline shouldBe null
                    }
                    importance.reads shouldBe 1
                }
            }
    }

    @Test
    fun `work waiting with no grant polls the importance, so an FGS that starts opens the gate`() =
        runTest(timeout = 10.seconds) {
            // Given: a cached process, so a closed gate, and an upload waiting behind it for its slot
            val importance = Importance()
            val monitors = monitors(importance)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors)
            engine.running {
                engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
                val upload = engine.submit(engine.machine())
                runCurrent()
                engine.transport.calls.shouldBeEmpty()
                engine.coordinator.snapshot().importancePollAt shouldBe 30_000_000_000L

                // When: the app starts its own FGS, and 30 s pass
                importance.now = RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
                advanceTimeBy(30_000)
                runCurrent()

                // Then: the poll found it visible, so the upload's request started
                engine.coordinator.snapshot().gate.grant.visible shouldBe true
                engine.transport.calls.size shouldBe 1
                upload.handle.state shouldBe S3TransferState.IN_PROGRESS
            }
        }

    @Test
    fun `a control request parked behind a closed gate polls the importance, and is sent once an FGS opens it`() =
        runTest(timeout = 10.seconds) {
            // Given: a cached process, so a closed gate, and a transfer's HeadObject parked behind it
            val importance = Importance()
            val monitors = monitors(importance)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors)
            engine.running {
                engine.transport.script(HEAD, returning(HeadOutcome(100, "\"etag\"", null, null)))
                val id = engine.control()
                runCurrent()
                engine.coordinator.snapshot().run {
                    parked[id] shouldBe listOf(AttemptTag(id, 0, 1))
                    slotWants.values.flatten().shouldBeEmpty()
                    importancePollAt shouldBe 30_000_000_000L
                }

                // When: the app starts its own FGS, and 30 s pass
                importance.now = RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
                advanceTimeBy(30_000)
                runCurrent()

                // Then: the poll opened the gate, and the HeadObject was sent
                engine.transport.calls.map { it.operation } shouldBe listOf(HEAD)
            }
        }

    @Test
    fun `an abort parked behind a closed gate polls the importance, and is sent once an FGS opens it`() =
        runTest(timeout = 10.seconds) {
            // Given: a cached process, so a closed gate, and an abort parked behind it, its transfer ended
            val importance = Importance()
            val monitors = monitors(importance)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors)
            engine.running {
                engine.transport.script(ABORT, returning(Unit))
                engine.aborting()
                runCurrent()
                engine.coordinator.snapshot().run {
                    parkedAborts shouldBe 1
                    importancePollAt shouldBe 30_000_000_000L
                }

                // When: the app starts its own FGS, and 30 s pass
                importance.now = RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
                advanceTimeBy(30_000)
                runCurrent()

                // Then: the poll opened the gate, and the abort was sent
                engine.transport.calls.map { it.operation } shouldBe listOf(ABORT)
                engine.coordinator.snapshot().parkedAborts shouldBe 0
            }
        }

    @Test
    fun `below API 31, any hold run attaching grants a hidden process, and its detach takes the grant back`() =
        runTest(timeout = 10.seconds) {
            // Given: a hidden process on API 30, whose coordinator hears its monitors, which haven't started
            val monitors = monitors(Importance(), sdkInt = 30)
            val engine = EngineHarness(testScheduler, monitors = monitors)
            engine.running {
                val coordinator: TransferCoordinator = engine.coordinator
                runCurrent()
                coordinator.snapshot().gate.grant.isGranted shouldBe false

                // When: a hold run that GreedyScheduler started attaches, with no network, which starts the monitors
                val run = HoldRun(UUID.randomUUID(), coordinator.scope, attempt = 0, startedWithNetwork = false)
                coordinator.attachHold(run)
                runCurrent()

                // Then: the process is granted, with no freezer or network cut to back it against (spike S6), its first
                // read done, and the coordinator heard it
                coordinator.snapshot().gate.grant shouldBe
                    GrantState(visible = false, holdAttached = true, epoch = 0, activityStarted = false)

                // When: it detaches
                coordinator.detachHold(run, stopped = true, retried = false, stopReason = null)
                runCurrent()

                // Then: the grant is gone, with a new epoch
                coordinator.snapshot().gate.grant shouldBe
                    GrantState(visible = false, holdAttached = false, epoch = 1, activityStarted = false)
            }
        }

    @Test
    fun `from API 31 an upload under a run with no network at 400 waits, sending nothing, until a read finds 230`() =
        runTest(timeout = 10.seconds) {
            // Given: a cached app on API 35, and a persisted upload, which wants the hold
            val importance = Importance()
            val monitors = monitors(importance, sdkInt = 35)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
            engine.running {
                engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
                val upload = engine.submit(engine.machine(persists = true), persisted = true)
                runCurrent()

                // When: GreedyScheduler runs the hold in-process, with no network and no job behind it, as after a
                // window ends in a non-active bucket (spike S6)
                checkNotNull(engine.holds).start(withNetwork = false)
                runCurrent()
                advanceTimeBy(1_000)
                runCurrent()

                // Then: the run attached and holds the scope, but grants nothing, read at its attach and 1 s on: the
                // upload is WAITING, and no request was sent
                engine.coordinator.snapshot().run {
                    hold.runs shouldHaveSize 1
                    gate.grant.holdAttached shouldBe false
                    gate.isOpen shouldBe false
                }
                importance.reads shouldBe 3
                upload.handle.state shouldBe S3TransferState.WAITING
                engine.transport.calls.shouldBeEmpty()

                // When: JobScheduler binds the process, and the re-read 5 s after the attach comes
                importance.now = RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE
                advanceTimeBy(4_000)
                runCurrent()

                // Then: the run is backed, so the gate opened and the PutObject was sent
                engine.coordinator.snapshot().gate.grant.holdAttached shouldBe true
                engine.transport.calls.size shouldBe 1
                upload.handle.state shouldBe S3TransferState.IN_PROGRESS
            }
        }

    @Test
    fun `after a window ends, WorkManager's re-run grants nothing, so a new upload waits, one in flight runs on`() =
        runTest(timeout = 10.seconds) {
            // Given: a hidden app on API 34, job-bound at 230 under the hold run JobScheduler started, with a network,
            // and a persisted upload whose PutObject is in flight under it after 10 minutes
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE)
            val monitors = monitors(importance, sdkInt = 34)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
            engine.running {
                val fake = checkNotNull(engine.holds)
                engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
                val inFlight = engine.submit(engine.machine(persists = true), persisted = true)
                runCurrent()
                val first = fake.start(withNetwork = true)
                runCurrent()
                engine.transport.calls.size shouldBe 1
                advanceTimeBy(10.minutes)
                runCurrent()
                val heard = mutableListOf<GrantState>()
                monitors.grant.subscribe { heard += it }

                // When: the window ends: JobScheduler stops the run (reason 3), its job's end drops the process to
                // 400, a second persisted upload becomes runnable, and WorkManager's GreedyScheduler re-runs the work
                // in-process, with no network, the reads 1 s and 5 s after it finding 400 too (spike S6)
                importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
                fake.stop(first)
                runCurrent()
                engine.transport.script(PUT, putSucceeds())
                val next = engine.submit(engine.machine(persists = true), persisted = true)
                runCurrent()
                fake.start(withNetwork = false)
                runCurrent()
                advanceTimeBy(5_000)
                runCurrent()

                // Then: the re-run holds the scope, but no state after the stop granted it, before its reads or after
                // them, so the second upload is WAITING with no request; the PutObject in flight since before the
                // stop runs on, IN_PROGRESS, as nothing cancels an attempt the grant's loss finds in flight
                engine.coordinator.snapshot().run {
                    hold.runs shouldHaveSize 1
                    gate.grant shouldBe
                        GrantState(visible = false, holdAttached = false, epoch = 1, activityStarted = false)
                    gate.isOpen shouldBe false
                }
                heard.drop(1).none { it.holdAttached } shouldBe true
                next.handle.state shouldBe S3TransferState.WAITING
                engine.transport.calls.size shouldBe 1
                inFlight.handle.state shouldBe S3TransferState.IN_PROGRESS
            }
        }

    @Test
    fun `a window's end holds the watchdog of a PutObject in flight, and a stall after the gate reopens backs off`() =
        runTest(timeout = 10.seconds) {
            // Given: a hidden app on API 34, job-bound at 230 under the hold run JobScheduler started, with a network,
            // and a persisted upload with S6's 20 s stall timeout, whose PutObject moves no byte
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE)
            val monitors = monitors(importance, sdkInt = 34)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
            engine.running {
                val fake = checkNotNull(engine.holds)
                engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), putSucceeds())
                val twenty = S3StallTimeout.Interval(20.seconds)
                val upload = engine.submit(engine.machine(persists = true, stallTimeout = twenty), persisted = true)
                runCurrent()
                val first = fake.start(withNetwork = true)
                runCurrent()
                engine.transport.calls.size shouldBe 1

                // When: 5 s on, the window ends: JobScheduler stops the run, its job's end drops the process to 400,
                // and GreedyScheduler re-runs the work in-process with no network, its reads finding 400 (spike S6);
                // 25 s more pass with no byte, past the stall timeout, as a freeze would leave the PutObject
                advanceTimeBy(5_000)
                importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
                fake.stop(first)
                runCurrent()
                fake.start(withNetwork = false)
                runCurrent()
                advanceTimeBy(25_000)
                runCurrent()

                // Then: the grant's loss closed the gate under the attempt, holding its watchdog, so nothing stalled:
                // the PutObject runs on, IN_PROGRESS
                engine.coordinator.snapshot().gate.isOpen shouldBe false
                engine.transport.calls.single().cancelled shouldBe false
                upload.handle.state shouldBe S3TransferState.IN_PROGRESS

                // When: a job binds the process, which the 30 s poll for the hidden run with no network reads
                importance.now = RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE
                advanceTimeBy(5_000)
                runCurrent()

                // Then: the run is backed, so the gate opened under the attempt, arming its watchdog afresh
                engine.coordinator.snapshot().gate.grant.holdAttached shouldBe true
                upload.handle.state shouldBe S3TransferState.IN_PROGRESS

                // When: the PutObject moves no byte for the 20 s after the reopening
                advanceTimeBy(20_000)
                runCurrent()

                // Then: the stall, of an attempt the gate changed under, was an uncounted interruption, not a failure:
                // the attempt was cancelled and the upload backs off, WAITING
                engine.transport.calls.single().cancelled shouldBe true
                upload.handle.state shouldBe S3TransferState.WAITING

                // When: the backoff ends
                advanceTimeBy(60_000)
                runCurrent()

                // Then: a fresh PutObject completed the upload, which heard the gate close and open under its attempt,
                // then its watchdog's window open 10 s after the reopening, the stall, and its backoff's end
                engine.transport.calls.size shouldBe 2
                upload.handle.state shouldBe S3TransferState.COMPLETED
                engine.log.lines(upload.id) shouldBe
                    listOf("start", "gate closed", "gate opened", "due", "due", "due", "ended 2 put")
            }
        }

    @Test
    fun `a run backed at its attach opens the gate at once, as any run below API 31 does`() =
        runTest(timeout = 10.seconds) {
            data class Row(val name: String, val sdkInt: Int, val importance: Int, val withNetwork: Boolean)
            listOf(
                Row("a JobScheduler start's network, at 400", 35, RunningAppProcessInfo.IMPORTANCE_CACHED, true),
                Row("no network, at 230", 35, RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE, false),
                Row("no network, at 400, on API 30", 30, RunningAppProcessInfo.IMPORTANCE_CACHED, false)
            ).forEach { row ->
                withClue(row.name) {
                    // Given: a hidden app, and a persisted upload waiting behind the closed gate for the hold
                    val importance = Importance(row.importance)
                    val monitors = monitors(importance, sdkInt = row.sdkInt)
                    monitors.start()
                    runCurrent()
                    val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
                    engine.running {
                        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
                        engine.submit(engine.machine(persists = true), persisted = true)
                        runCurrent()
                        engine.transport.calls.shouldBeEmpty()

                        // When: its hold run attaches
                        checkNotNull(engine.holds).start(withNetwork = row.withNetwork)
                        runCurrent()

                        // Then: it grants at once, so the PutObject was sent
                        engine.coordinator.snapshot().gate.grant.holdAttached shouldBe true
                        engine.transport.calls.size shouldBe 1
                    }
                }
            }
        }

    @Test
    fun `a hidden run with no network polls the importance, so a job's binding is seen, and then the binding's end`() =
        runTest(timeout = 10.seconds) {
            // Given: a cached app on API 35, and a persisted transfer that waits, wanting no slot, so nothing else polls
            val importance = Importance()
            val monitors = monitors(importance, sdkInt = 35)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
            engine.running {
                engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
                runCurrent()
                engine.coordinator.snapshot().importancePollAt shouldBe null

                // When: a run with no network attaches, and the re-reads 1 s and 5 s after its attach find it cached
                checkNotNull(engine.holds).start(withNetwork = false)
                runCurrent()
                advanceTimeBy(5_000)
                runCurrent()

                // Then: its grant rests on that run, so the 30 s poll is armed
                importance.reads shouldBe 4
                engine.coordinator.snapshot().run {
                    gate.grant.isGranted shouldBe false
                    importancePollAt shouldBe 30_000_000_000L
                }

                // When: a job binds the process, and the poll comes
                importance.now = RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE
                advanceTimeBy(25_000)
                runCurrent()

                // Then: it read 230, so the run is backed; the grant rests on the importance alone, so the poll stays
                // armed
                importance.reads shouldBe 5
                engine.coordinator.snapshot().run {
                    gate.grant shouldBe
                        GrantState(visible = false, holdAttached = true, epoch = 0, activityStarted = false)
                    importancePollAt shouldBe 60_000_000_000L
                }

                // When: that job ends, as another of the app's jobs can, with no callback, and the next poll comes
                importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
                advanceTimeBy(30_000)
                runCurrent()

                // Then: it read 400, so the run's grant is lost, with a new epoch, and the poll goes on
                importance.reads shouldBe 6
                engine.coordinator.snapshot().run {
                    gate.grant shouldBe
                        GrantState(visible = false, holdAttached = false, epoch = 1, activityStarted = false)
                    importancePollAt shouldBe 90_000_000_000L
                }
            }
        }

    @Test
    fun `a hidden run with a network polls nothing, as its grant doesn't rest on the importance`() =
        runTest(timeout = 10.seconds) {
            // Given: a cached app on API 35, and a persisted transfer that waits, wanting no slot, so nothing else polls
            val importance = Importance()
            val monitors = monitors(importance, sdkInt = 35)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
            engine.running {
                engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
                runCurrent()

                // When: the run JobScheduler started attaches, with a network, and a minute passes
                checkNotNull(engine.holds).start(withNetwork = true)
                runCurrent()
                advanceTimeBy(60_000)
                runCurrent()

                // Then: it grants, read only at registration and its attach, and no poll is armed
                importance.reads shouldBe 2
                engine.coordinator.snapshot().run {
                    gate.grant.holdAttached shouldBe true
                    importancePollAt shouldBe null
                }
            }
        }

    @Test
    fun `a coordinator built after a change starts from the monitors' state and hears what follows`() =
        runTest(timeout = 10.seconds) {
            // Given: monitors whose grant has seen an activity start
            val monitors = monitors(Importance())
            monitors.grant.onActivityStarted(activity)

            // When: a coordinator is built, and then the activity stops and the importance says cached
            val engine = EngineHarness(testScheduler, monitors = monitors)
            engine.running {
                val coordinator = engine.coordinator
                runCurrent()
                val start = coordinator.snapshot().gate
                monitors.grant.onActivityStopped(activity)
                runCurrent()

                // Then: it started visible on a usable network, and heard the loss
                start shouldBe RunGate(
                    GrantState(visible = true, holdAttached = false, epoch = 0, activityStarted = true),
                    NetworkState(available = true, validated = true, blocked = false, epoch = 0)
                )
                coordinator.snapshot().gate.grant.visible shouldBe false
            }
        }
}
