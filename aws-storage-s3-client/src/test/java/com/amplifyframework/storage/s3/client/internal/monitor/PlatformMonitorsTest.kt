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
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import androidx.work.WorkInfo
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.Importance
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.TestTransferMachine
import com.amplifyframework.storage.s3.client.support.okHttpFailure
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.testPlatformMonitors
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.net.SocketException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

/**
 * The process's monitors (§5.8): nothing is read until the first work starts them, then each callback is registered
 * once, in the monitors' own lane, never on the caller's thread, and a first request waits for their first reads; and
 * a coordinator over them hears every change, in the order the platform gives them when the app leaves the foreground
 * on API 35 (spike S1).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PlatformMonitorsTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private fun TestScope.lane() = CoroutineScope(StandardTestDispatcher(testScheduler))

    // A default network's capabilities as the platform reports a working one.
    private fun validated() = ShadowNetworkCapabilities.newInstance().also {
        shadowOf(it).addCapability(NET_CAPABILITY_INTERNET)
        shadowOf(it).addCapability(NET_CAPABILITY_VALIDATED)
    }

    @Test
    fun `the monitors read nothing until started, then register each callback once, in their own lane`() =
        runTest(timeout = 10.seconds) {
            // Given: the process's monitors over an application and its ConnectivityManager
            val connectivity = mockk<ConnectivityManager>(relaxed = true)
            val application = mockk<Application>(relaxed = true) {
                every { getSystemService(ConnectivityManager::class.java) } returns connectivity
            }
            val importance = Importance()
            val lane = lane()
            val grant = ProcessGrantMonitor(lane, importance::read)
            val monitors = PlatformMonitors(application, RecordingLogger(), lane, grant, NetworkMonitor(sdkInt = 30))

            // Then: the gate is closed and the grant unknown until the first reads
            monitors.gate.isOpen shouldBe false
            monitors.gate.grant.known shouldBe false

            // When: started three times, as a first submit, a hold run and another scope's warm start would
            repeat(3) { monitors.start() }

            // Then: nothing was registered or read on the caller's thread
            verify(exactly = 0) { application.registerActivityLifecycleCallbacks(any()) }
            verify(exactly = 0) { connectivity.registerDefaultNetworkCallback(any()) }
            importance.reads shouldBe 0

            // When: the monitors' lane runs
            runCurrent()

            // Then: each callback was registered once and the importance read once, so the grant is known
            verify(exactly = 1) { application.registerActivityLifecycleCallbacks(grant) }
            verify(exactly = 1) { connectivity.registerDefaultNetworkCallback(monitors.network.callback) }
            importance.reads shouldBe 1
            monitors.gate.grant.known shouldBe true
        }

    @Test
    fun `monitors whose context gives no Application or ConnectivityManager log it and assume a usable network`() =
        runTest(timeout = 10.seconds) {
            // Given: a context that is no Application and has no ConnectivityManager
            val context = mockk<Context> { every { getSystemService(ConnectivityManager::class.java) } returns null }
            val logger = RecordingLogger()
            val importance = Importance()
            val lane = lane()
            val grant = ProcessGrantMonitor(lane, importance::read)
            val monitors = PlatformMonitors(context, logger, lane, grant, NetworkMonitor())

            // When
            monitors.start()
            runCurrent()

            // Then: the network is assumed usable, the importance alone read, and each gap logged as a warning,
            // reading nothing else of the context
            monitors.network.state shouldBe NetworkState(available = true, validated = true, blocked = false, epoch = 0)
            importance.reads shouldBe 1
            monitors.gate.grant.known shouldBe true
            logger.messages.count { it.first == LogLevel.Warn } shouldBe 2
            verify { context.getSystemService(ConnectivityManager::class.java) }
            confirmVerified(context)
        }

    @Test
    fun `an Application that refuses its lifecycle callbacks still has the importance read`() =
        runTest(timeout = 10.seconds) {
            // Given: an application whose callbacks can't be registered
            val application = mockk<Application>(relaxed = true) {
                every { registerActivityLifecycleCallbacks(any()) } throws IllegalStateException("No callbacks.")
                every { getSystemService(ConnectivityManager::class.java) } returns null
            }
            val logger = RecordingLogger()
            val importance = Importance()
            val lane = lane()
            val grant = ProcessGrantMonitor(lane, importance::read)
            val monitors = PlatformMonitors(application, logger, lane, grant, NetworkMonitor())

            // When
            monitors.start()
            runCurrent()

            // Then: it was logged, and the importance alone decides, read once, so the grant is known
            logger.messages.count { (level, text) -> level == LogLevel.Warn && "activities" in text } shouldBe 1
            importance.reads shouldBe 1
            monitors.gate.grant.known shouldBe true
        }

    @Test
    fun `a coordinator over the platform's monitors hears the network's callbacks and the process's hold runs`() =
        runTest(timeout = 10.seconds) {
            // Given: a coordinator built over the process's monitors before any network callback
            val monitors = testPlatformMonitors(lane(), Importance(), network = NetworkMonitor(sdkInt = 30))
            val engine = EngineHarness(testScheduler, monitors = monitors)
            engine.running {
                val coordinator = engine.coordinator
                runCurrent()
                coordinator.snapshot().gate.network.available shouldBe false

                // When: the default network comes, validated and not blocked, as the platform reports one
                val wifi = ShadowNetwork.newInstance(1)
                val validated = ShadowNetworkCapabilities.newInstance().also {
                    shadowOf(it).addCapability(NET_CAPABILITY_INTERNET)
                    shadowOf(it).addCapability(NET_CAPABILITY_VALIDATED)
                }
                monitors.network.callback.onAvailable(wifi)
                monitors.network.callback.onCapabilitiesChanged(wifi, validated)
                monitors.network.callback.onBlockedStatusChanged(wifi, false)
                runCurrent()

                // Then: the coordinator heard it
                coordinator.snapshot().gate.network shouldBe
                    NetworkState(available = true, validated = true, blocked = false, epoch = 0)

                // When: it is lost
                monitors.network.callback.onLost(wifi)
                runCurrent()

                // Then: the coordinator heard the loss, with a new epoch
                coordinator.snapshot().gate.network shouldBe
                    NetworkState(available = false, validated = false, blocked = false, epoch = 1)

                // When: another scope's coordinator has a hold run attached, which JobScheduler started
                monitors.holdRuns(1, withNetwork = true)
                runCurrent()

                // Then: this coordinator's grant holds too
                coordinator.snapshot().gate.grant.holdAttached shouldBe true
                monitors.holdRuns(-1, withNetwork = true)
            }
        }

    @Test
    fun `a first request waits behind the closed gate for the monitors' first reads, then is sent once, countable`() =
        runTest(timeout = 10.seconds) {
            // Given: an app in the foreground, and the process's monitors in a lane of their own, which runs only when
            // the test runs it, so a coordinator's first request comes before their first reads
            val lane = TestCoroutineScheduler()
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
            val network = NetworkMonitor(sdkInt = 30)
            val monitors =
                testPlatformMonitors(CoroutineScope(StandardTestDispatcher(lane)), importance, network = network)
            val engine = EngineHarness(testScheduler, monitors = monitors)
            engine.running {
                engine.transport.script(PUT, putSucceeds())
                val ended = mutableListOf<TransferEvent.AttemptEnded>()
                val machine = TestTransferMachine(engine.log, onEvent = { event ->
                    if (event is TransferEvent.AttemptEnded) ended += event
                })

                // When: a PutObject's transfer is the first work, which starts the monitors
                val upload = engine.submit(machine)
                runCurrent()

                // Then: nothing was read yet, so the gate is closed and the grant unknown: the request waits for its
                // slot, WAITING, with no transport call
                importance.reads shouldBe 0
                engine.coordinator.snapshot().gate.run {
                    isOpen shouldBe false
                    grant.known shouldBe false
                }
                upload.handle.state shouldBe S3TransferState.WAITING
                engine.transport.calls.shouldBeEmpty()

                // When: the lane runs, reading the foreground, and the default network's first callbacks say it is
                // validated and not blocked
                lane.runCurrent()
                val wifi = ShadowNetwork.newInstance(1)
                val validated = ShadowNetworkCapabilities.newInstance().also {
                    shadowOf(it).addCapability(NET_CAPABILITY_INTERNET)
                    shadowOf(it).addCapability(NET_CAPABILITY_VALIDATED)
                }
                network.callback.onAvailable(wifi)
                network.callback.onCapabilitiesChanged(wifi, validated)
                network.callback.onBlockedStatusChanged(wifi, false)
                runCurrent()

                // Then: the request was sent once, its attempt countable, and the upload completed
                importance.reads shouldBe 1
                engine.transport.calls.size shouldBe 1
                ended.single().countable shouldBe true
                upload.handle.state shouldBe S3TransferState.COMPLETED
            }
        }

    @Test
    fun `on API 35, an attempt the network block cuts after the app leaves fails uncounted, waits, and resumes`() =
        runTest(timeout = 10.seconds) {
            listOf(false, true).forEach { lagging ->
                withClue(if (lagging) "the importance lagging the stop" else "the importance read at the stop") {
                    // Given: an app in the foreground, its default network usable as the platform reports it, and an
                    // upload whose PutObject is in flight
                    val importance = Importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
                    val network = NetworkMonitor(sdkInt = 35)
                    val monitors = testPlatformMonitors(lane(), importance, network = network)
                    val activity = mockk<Activity>()
                    val wifi = ShadowNetwork.newInstance(1)
                    val validated = ShadowNetworkCapabilities.newInstance().also {
                        shadowOf(it).addCapability(NET_CAPABILITY_INTERNET)
                        shadowOf(it).addCapability(NET_CAPABILITY_VALIDATED)
                    }
                    monitors.grant.onActivityStarted(activity)
                    network.callback.onAvailable(wifi)
                    network.callback.onCapabilitiesChanged(wifi, validated)
                    network.callback.onBlockedStatusChanged(wifi, false)
                    val engine = EngineHarness(testScheduler, monitors = monitors)
                    engine.running {
                        val cut = CompletableDeferred<Unit>()
                        val aborted = okHttpFailure(SocketException("Software caused connection abort"))
                        engine.transport.script(PUT, waitsFor(cut, throwing(aborted)), putSucceeds())
                        val ended = mutableListOf<TransferEvent.AttemptEnded>()
                        val machine = TestTransferMachine(engine.log, retries = true, onEvent = { event ->
                            if (event is TransferEvent.AttemptEnded) ended += event
                        })
                        val upload = engine.submit(machine)
                        runCurrent()
                        upload.handle.state shouldBe S3TransferState.IN_PROGRESS

                        // When: the user leaves the app: its last activity stops and the importance read at the stop
                        // finds it cached, unless it lags; the platform then blocks its network, and the open socket
                        // dies, as on API 35 and 36 about 6 s after HOME
                        if (!lagging) importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
                        monitors.grant.onActivityStopped(activity)
                        runCurrent()
                        network.callback.onBlockedStatusChanged(wifi, true)
                        runCurrent()
                        cut.complete(Unit)
                        runCurrent()

                        // Then: the failure didn't count, and the upload waits behind the closed gate, sending nothing,
                        // for as long as the app stays away
                        ended.single().countable shouldBe false
                        importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
                        advanceTimeBy(60_000)
                        runCurrent()
                        engine.coordinator.snapshot().gate.grant.visible shouldBe false
                        upload.handle.state shouldBe S3TransferState.WAITING
                        engine.transport.calls.size shouldBe 1
                        engine.logger.messages.count { (level, text) ->
                            level == LogLevel.Info && "got no response" in text
                        } shouldBe 1

                        // When: the user returns to the app, which lifts the block
                        importance.now = RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                        monitors.grant.onActivityStarted(activity)
                        network.callback.onBlockedStatusChanged(wifi, false)
                        runCurrent()

                        // Then: its next attempt was sent at once, and the upload completed
                        engine.transport.calls.size shouldBe 2
                        upload.handle.state shouldBe S3TransferState.COMPLETED
                    }
                }
            }
        }

    @Test
    fun `on API 35, a failure and the block are uncounted in any order once an epoch moved, else counted once`() =
        runTest(timeout = 10.seconds) {
            // The orders the platform's callbacks and an attempt's failure reached the app in, after HOME: S2's
            // block first, S6's failure first under Doze and battery saver, the block before the activity's stop under
            // battery saver and Data Saver, and the failure before the block with the importance lagging the stop
            data class Row(val name: String, val lagging: Boolean, val steps: List<String>, val counted: Boolean)
            listOf(
                Row("the stop, the block, the failure", lagging = false, listOf(STOP, BLOCK, FAIL), counted = false),
                Row("the stop, the failure, the block", lagging = false, listOf(STOP, FAIL, BLOCK), counted = false),
                Row("the block, the stop, the failure", lagging = false, listOf(BLOCK, STOP, FAIL), counted = false),
                Row("the failure, the block, the importance lagging", lagging = true, listOf(STOP, FAIL, BLOCK), true)
            ).forEach { row ->
                withClue(row.name) {
                    // Given: an app in the foreground on a usable network, and an upload whose PutObject is in flight
                    val importance = Importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
                    val network = NetworkMonitor(sdkInt = 35)
                    val monitors = testPlatformMonitors(lane(), importance, network = network)
                    val activity = mockk<Activity>()
                    val wifi = ShadowNetwork.newInstance(1)
                    monitors.grant.onActivityStarted(activity)
                    network.callback.onAvailable(wifi)
                    network.callback.onCapabilitiesChanged(wifi, validated())
                    network.callback.onBlockedStatusChanged(wifi, false)
                    val engine = EngineHarness(testScheduler, monitors = monitors)
                    engine.running {
                        val cut = CompletableDeferred<Unit>()
                        val aborted = okHttpFailure(SocketException("Software caused connection abort"))
                        engine.transport.script(PUT, waitsFor(cut, throwing(aborted)), putSucceeds())
                        val ended = mutableListOf<TransferEvent.AttemptEnded>()
                        val machine = TestTransferMachine(engine.log, retries = true, onEvent = { event ->
                            if (event is TransferEvent.AttemptEnded) ended += event
                        })
                        val upload = engine.submit(machine)
                        runCurrent()

                        // When: the user leaves the app, and its last activity's stop, the network block and the
                        // PutObject's failure reach the coordinator in this row's order; the read at the stop finds the
                        // app cached, unless the importance lags
                        row.steps.forEach { step ->
                            when (step) {
                                STOP -> {
                                    if (!row.lagging) importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
                                    monitors.grant.onActivityStopped(activity)
                                }
                                BLOCK -> network.callback.onBlockedStatusChanged(wifi, true)
                                FAIL -> cut.complete(Unit)
                            }
                            runCurrent()
                        }

                        // Then: uncounted once the grant's or the network's epoch had moved; else counted once, which
                        // the 1 + 3 budget absorbs (§5.8 rule 3); either way the upload waits behind the closed gate
                        ended.single().countable shouldBe row.counted
                        importance.now = RunningAppProcessInfo.IMPORTANCE_CACHED
                        advanceTimeBy(60_000)
                        runCurrent()
                        upload.handle.state shouldBe S3TransferState.WAITING
                        engine.transport.calls.size shouldBe 1

                        // When: the user returns to the app, which lifts the block
                        importance.now = RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                        monitors.grant.onActivityStarted(activity)
                        network.callback.onBlockedStatusChanged(wifi, false)
                        runCurrent()

                        // Then: its next attempt was sent at once, and the upload completed
                        engine.transport.calls.size shouldBe 2
                        upload.handle.state shouldBe S3TransferState.COMPLETED
                    }
                }
            }
        }

    @Test
    fun `callbacks queued across a freeze are applied in order, one network epoch on, and the attempt is uncounted`() =
        runTest(timeout = 10.seconds) {
            // Given: an app in the foreground on a usable network, and an upload whose PutObject is in flight
            val network = NetworkMonitor(sdkInt = 35)
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
            val monitors = testPlatformMonitors(lane(), importance, network = network)
            val wifi = ShadowNetwork.newInstance(1)
            monitors.grant.onActivityStarted(mockk())
            network.callback.onAvailable(wifi)
            network.callback.onCapabilitiesChanged(wifi, validated())
            network.callback.onBlockedStatusChanged(wifi, false)
            val engine = EngineHarness(testScheduler, monitors = monitors)
            engine.running {
                val thaw = CompletableDeferred<Unit>()
                val reset = okHttpFailure(SocketException("Connection reset"))
                engine.transport.script(PUT, waitsFor(thaw, throwing(reset)), putSucceeds())
                val ended = mutableListOf<TransferEvent.AttemptEnded>()
                val machine = TestTransferMachine(engine.log, retries = true, onEvent = { event ->
                    if (event is TransferEvent.AttemptEnded) ended += event
                })
                val upload = engine.submit(machine)
                runCurrent()
                val before = engine.coordinator.snapshot().gate.network

                // When: the blocked and unblocked callbacks queued while the process was frozen come 9 ms apart at the
                // thaw (spike S8), and the PutObject then fails
                network.callback.onBlockedStatusChanged(wifi, true)
                network.callback.onBlockedStatusChanged(wifi, false)
                runCurrent()
                val after = engine.coordinator.snapshot().gate.network
                thaw.complete(Unit)
                runCurrent()

                // Then: the coordinator applied both, in order: unblocked, one epoch on; so the failure was uncounted,
                // and the next attempt, sent after its backoff, completed the upload
                after shouldBe before.copy(epoch = before.epoch + 1)
                ended.single().countable shouldBe false
                advanceTimeBy(60_000)
                runCurrent()
                engine.transport.calls.size shouldBe 2
                upload.handle.state shouldBe S3TransferState.COMPLETED
            }
        }

    @Test
    fun `a hold enqueued while the network is blocked starts its waiting upload once it attaches and is unblocked`() =
        runTest(timeout = 10.seconds) {
            listOf(true, false).forEach { unblockFirst ->
                withClue(if (unblockFirst) "the unblocking first, as measured" else "the attach first") {
                    // Given: a cached app on API 35 whose network the platform cut, and a persisted upload waiting
                    // behind the closed gate, whose hold work was enqueued while blocked
                    val importance = Importance()
                    val network = NetworkMonitor(sdkInt = 35)
                    val monitors = testPlatformMonitors(lane(), importance, network = network, sdkInt = 35)
                    val wifi = ShadowNetwork.newInstance(1)
                    network.callback.onAvailable(wifi)
                    network.callback.onCapabilitiesChanged(wifi, validated())
                    network.callback.onBlockedStatusChanged(wifi, true)
                    monitors.start()
                    runCurrent()
                    val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
                    engine.running {
                        engine.transport.script(PUT, putSucceeds())
                        val upload = engine.submit(engine.machine(persists = true), persisted = true)
                        runCurrent()
                        val hold = checkNotNull(engine.holds)
                        hold.enqueues.size shouldBe 1

                        // When: the enqueue lifts the block, 15-17 ms after it on 35 and 36 (spike S2), and the run
                        // JobScheduler starts attaches, with a network, in this order or the other
                        val unblock = { network.callback.onBlockedStatusChanged(wifi, false) }
                        val attach = { hold.start(withNetwork = true) }
                        val reads = importance.reads
                        (if (unblockFirst) unblock else attach)()
                        runCurrent()

                        // Then: nothing was sent until both had come; an unblocking with no run attached read nothing
                        engine.transport.calls.shouldBeEmpty()
                        if (unblockFirst) importance.reads shouldBe reads
                        (if (unblockFirst) attach else unblock)()
                        runCurrent()
                        engine.transport.calls.size shouldBe 1
                        upload.handle.state shouldBe S3TransferState.COMPLETED
                    }
                }
            }
        }

    @Test
    fun `an unblocked network has the importance read again, so a run that a job's start backs opens the gate`() =
        runTest(timeout = 10.seconds) {
            // Given: a cached app on API 35 whose network the platform cut, a persisted upload waiting behind the
            // closed gate, and the hold run GreedyScheduler started for it, with no network, read cached at its
            // attach, 1 s and 5 s on
            val importance = Importance()
            val network = NetworkMonitor(sdkInt = 35)
            val monitors = testPlatformMonitors(lane(), importance, network = network, sdkInt = 35)
            val wifi = ShadowNetwork.newInstance(1)
            network.callback.onAvailable(wifi)
            network.callback.onCapabilitiesChanged(wifi, validated())
            network.callback.onBlockedStatusChanged(wifi, true)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
            engine.running {
                engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
                engine.submit(engine.machine(persists = true), persisted = true)
                runCurrent()
                checkNotNull(engine.holds).start(withNetwork = false)
                runCurrent()
                advanceTimeBy(10_000)
                runCurrent()
                importance.reads shouldBe 4
                engine.transport.calls.shouldBeEmpty()

                // When: JobScheduler starts the run's job, which binds the process and lifts the block (spike S2)
                importance.now = RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE
                network.callback.onBlockedStatusChanged(wifi, false)
                runCurrent()

                // Then: the unblocking had the importance read at once, long before the 30 s poll, so the run is
                // backed, the gate open, and the PutObject sent
                importance.reads shouldBe 5
                engine.coordinator.snapshot().gate.run {
                    grant.holdAttached shouldBe true
                    isOpen shouldBe true
                }
                engine.transport.calls.size shouldBe 1
            }
        }

    @Test
    fun `the network monitor's block under Data Saver cuts a hidden PutObject at 2 s, and the next run resumes it`() =
        runTest(timeout = 10.seconds) {
            // Given: a hidden app on API 34, job-bound at 230 under the hold run JobScheduler started, with a network,
            // on a usable network as the platform reports it, and a persisted upload whose PutObject moves no byte
            val importance = Importance(RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE)
            val network = NetworkMonitor(sdkInt = 34)
            val monitors = testPlatformMonitors(lane(), importance, network = network, sdkInt = 34)
            val wifi = ShadowNetwork.newInstance(1)
            network.callback.onAvailable(wifi)
            network.callback.onCapabilitiesChanged(wifi, validated())
            network.callback.onBlockedStatusChanged(wifi, false)
            monitors.start()
            runCurrent()
            val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
            engine.running {
                val hold = checkNotNull(engine.holds)
                engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), putSucceeds())
                val ended = mutableListOf<TransferEvent.AttemptEnded>()
                val machine = TestTransferMachine(engine.log, persists = true, onEvent = { event ->
                    if (event is TransferEvent.AttemptEnded) ended += event
                })
                val upload = engine.submit(machine, persisted = true)
                runCurrent()
                val first = hold.start(withNetwork = true)
                runCurrent()
                engine.transport.calls.size shouldBe 1

                // When: Data Saver blocks the network, WorkManager stops the run 6 ms later (reason 7), as on the 34
                // image (spike S6), and the block lasts 1.999 s
                network.callback.onBlockedStatusChanged(wifi, true)
                runCurrent()
                advanceTimeBy(6)
                hold.stop(first, WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY)
                runCurrent()
                advanceTimeBy(1_993)
                runCurrent()

                // Then: the PutObject runs on
                engine.transport.calls.single().cancelled shouldBe false
                upload.handle.state shouldBe S3TransferState.IN_PROGRESS

                // When: the block reaches 2 s
                advanceTimeBy(1)
                runCurrent()

                // Then: the coordinator cut the attempt short, uncounted, and the upload waits, sending nothing
                engine.transport.calls.single().cancelled shouldBe true
                ended.single().countable shouldBe false
                upload.handle.state shouldBe S3TransferState.WAITING

                // When: Data Saver is turned off, and JobScheduler runs the hold work again, with a network
                network.callback.onBlockedStatusChanged(wifi, false)
                runCurrent()
                hold.start(withNetwork = true)
                runCurrent()

                // Then: a fresh PutObject completed the upload, which heard the block close the gate under its attempt
                engine.transport.calls.size shouldBe 2
                upload.handle.state shouldBe S3TransferState.COMPLETED
                engine.log.lines(upload.id) shouldBe listOf("start", "gate closed", "ended 1 failed", "ended 2 put")
            }
        }

    private companion object {
        // The steps of the order test: the last activity's stop, the network block, and the attempt's failure.
        const val STOP = "stop"
        const val BLOCK = "block"
        const val FAIL = "fail"
    }
}
