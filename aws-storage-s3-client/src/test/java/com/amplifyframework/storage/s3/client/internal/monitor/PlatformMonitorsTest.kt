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

                // When: another scope's coordinator has a hold run attached
                monitors.holdRuns(1)
                runCurrent()

                // Then: this coordinator's grant holds too
                coordinator.snapshot().gate.grant.holdAttached shouldBe true
                monitors.holdRuns(-1)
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
}
