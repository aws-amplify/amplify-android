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
package com.amplifyframework.storage.s3.client.support

import android.app.ActivityManager.RunningAppProcessInfo
import android.app.Application
import android.net.ConnectivityManager
import android.os.Build
import com.amplifyframework.storage.s3.client.internal.coordinator.GateMonitors
import com.amplifyframework.storage.s3.client.internal.monitor.NetworkMonitor
import com.amplifyframework.storage.s3.client.internal.monitor.PlatformMonitors
import com.amplifyframework.storage.s3.client.internal.monitor.ProcessGrantMonitor
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope

/** The importance `getMyMemoryState` reports [now], cached unless a test says, and how many times it was read. */
internal class Importance(@Volatile var now: Int = RunningAppProcessInfo.IMPORTANCE_CACHED) {
    @Volatile
    var reads = 0
        private set

    fun read(): Int {
        reads += 1
        return now
    }
}

/**
 * The process's real monitors over a mock Application, registering and reading in [scope]: the grant reads
 * [importance], with hold runs granting as on [sdkInt], and the network, whose callback the mock ConnectivityManager
 * takes and never calls, is usable unless a test passes a [network] of its own. Nothing is read until a coordinator's
 * first work starts them.
 */
internal fun testPlatformMonitors(
    scope: CoroutineScope,
    importance: Importance,
    logger: RecordingLogger = RecordingLogger(),
    network: NetworkMonitor = NetworkMonitor().apply { assumeUsable() },
    sdkInt: Int = Build.VERSION.SDK_INT
): PlatformMonitors {
    val connectivity = mockk<ConnectivityManager>(relaxed = true)
    val application = mockk<Application>(relaxed = true) {
        every { getSystemService(ConnectivityManager::class.java) } returns connectivity
    }
    val grant = ProcessGrantMonitor(scope, importance::read, sdkInt)
    return PlatformMonitors(application, logger, scope, grant, network)
}

/** A test's fixed [gate] that counts the times a coordinator starts it. */
internal class CountingMonitors(gate: RunGate = RunGate.UNMONITORED) : GateMonitors by GateMonitors.fixed({ gate }) {
    val starts = AtomicInteger()

    override fun start() {
        starts.incrementAndGet()
    }
}
