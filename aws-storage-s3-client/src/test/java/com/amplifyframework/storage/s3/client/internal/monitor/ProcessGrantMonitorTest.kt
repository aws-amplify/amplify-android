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
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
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

    private fun TestScope.monitor(importance: Importance) =
        ProcessGrantMonitor(CoroutineScope(StandardTestDispatcher(testScheduler)), importance::read)

    // The process's monitors over this test's scheduler, reading [importance], on a usable network.
    private fun TestScope.monitors(importance: Importance) =
        testPlatformMonitors(CoroutineScope(StandardTestDispatcher(testScheduler)), importance)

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
            val failing = ProcessGrantMonitor(CoroutineScope(StandardTestDispatcher(testScheduler))) {
                throw SecurityException("No memory state for this process.")
            }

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
    fun `hold runs grant the process, and the last one's end takes the grant back with a new epoch`() =
        runTest(timeout = 10.seconds) {
            // Given: a process whose grant hasn't been read
            val monitor = monitor(Importance())

            // When: two runs attach, and one detaches
            monitor.holdRuns(1)
            monitor.holdRuns(1)
            monitor.holdRuns(-1)

            // Then: still granted, though visibility isn't known yet
            monitor.state shouldBe
                GrantState(visible = false, holdAttached = true, epoch = 0, activityStarted = false, known = false)
            monitor.state.isGranted shouldBe true

            // When: the last one detaches
            monitor.holdRuns(-1)

            // Then: not granted, its loss growing the epoch
            monitor.state shouldBe
                GrantState(visible = false, holdAttached = false, epoch = 1, activityStarted = false, known = false)
        }

    @Test
    fun `a subscriber hears the current state first, then each change once, in order`() =
        runTest(timeout = 10.seconds) {
            // Given: a monitor with a hold run attached, its visibility not yet read
            val monitor = monitor(Importance())
            monitor.holdRuns(1)

            // When: a subscriber joins, and then the run detaches and an activity starts
            val heard = mutableListOf<GrantState>()
            monitor.subscribe { heard += it }
            monitor.holdRuns(-1)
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
                grant.holdRuns(1)
                runCurrent()

                // Then: the run grants the process but says nothing of its visibility, which rests on the importance
                // alone: the poll is armed
                engine.coordinator.snapshot().importancePollAt shouldBe 30_000_000_000L

                // When: the run detaches
                grant.holdRuns(-1)
                runCurrent()

                // Then: the poll stays armed
                engine.coordinator.snapshot().importancePollAt shouldBe 30_000_000_000L
            }
        }

    @Test
    fun `with a hold run attached, an FGS that stops is seen within 30 s, so a hidden download keeps the hold`() =
        runTest(timeout = 10.seconds) {
            // Given: an app visible through its own FGS, with no started activity; a persisted upload that waits and a
            // download that isn't persisted; and the hold run WorkManager started for them, attached
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)
            val monitors = monitors(importance)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
            engine.running {
                val saved = engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
                engine.submit(engine.machine(startsAttempt = false))
                runCurrent()
                checkNotNull(engine.holds).start()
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
    fun `a hold run attaching grants a hidden process, and its detach takes the grant back`() =
        runTest(timeout = 10.seconds) {
            // Given: a hidden process whose coordinator hears its monitors, which haven't started
            val monitors = monitors(Importance())
            val engine = EngineHarness(testScheduler, monitors = monitors)
            engine.running {
                val coordinator: TransferCoordinator = engine.coordinator
                runCurrent()
                coordinator.snapshot().gate.grant.isGranted shouldBe false

                // When: a hold run attaches, which starts the monitors
                val run = HoldRun(UUID.randomUUID(), coordinator.scope, attempt = 0)
                coordinator.attachHold(run)
                runCurrent()

                // Then: the process is granted, its first read done, and the coordinator heard it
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
