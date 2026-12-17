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

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import com.amplifyframework.foundation.logging.Logger
import com.amplifyframework.storage.s3.client.internal.coordinator.GateListener
import com.amplifyframework.storage.s3.client.internal.coordinator.GateMonitors
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The platform's monitors as a runtime's coordinators hear them (§5.8): the process's grant and its default network,
 * registered in [scope] at the first [start], once, never on the caller's thread. Until their first reads the gate is
 * closed, so the first requests wait for them, and the grant isn't known. The network's unblocking has the grant read
 * the importance again, as a job's start lifts the block from API 35 (spike S2).
 */
internal class PlatformMonitors(
    private val appContext: Context,
    private val logger: Logger,
    private val scope: CoroutineScope,
    val grant: ProcessGrantMonitor,
    val network: NetworkMonitor
) : GateMonitors {
    private val started = AtomicBoolean(false)

    // Guarded by the network monitor's lock, under which it calls its listeners.
    private var networkBlocked = false

    init {
        network.subscribe { state ->
            if (networkBlocked && !state.blocked) grant.networkUnblocked()
            networkBlocked = state.blocked
        }
    }

    override val gate: RunGate
        get() = RunGate(grant.state, network.state)

    override val pollsImportance: Boolean
        get() = true

    override fun start() {
        if (started.compareAndSet(false, true)) scope.launch { register() }
    }

    override fun subscribe(listener: GateListener) {
        grant.subscribe(listener::grant)
        network.subscribe(listener::network)
    }

    override fun holdRuns(delta: Int, withNetwork: Boolean) = grant.holdRuns(delta, withNetwork)

    override fun reread() = grant.reread()

    // A context that fails is logged, never thrown: without the network's monitor the network is assumed usable.
    private fun register() {
        try {
            val application = appContext as? Application
            if (application != null) {
                grant.register(application)
            } else {
                logger.warn { "The transfer engine has no Application, so only the importance makes it visible." }
                grant.reread()
            }
        } catch (e: RuntimeException) {
            logger.warn { "The transfer engine can't watch the app's activities: ${e.javaClass.name}." }
            // The importance alone then decides, and its first read makes the grant known.
            grant.reread()
        }
        val registered = try {
            appContext.getSystemService(ConnectivityManager::class.java)?.let(network::register) ?: false
        } catch (e: RuntimeException) {
            false
        }
        if (!registered) {
            network.assumeUsable()
            logger.warn { "The transfer engine can't watch the default network, so it assumes one is available." }
        }
    }

    companion object {
        /** The process's monitors over [appContext], which nothing reads until [start]. */
        fun create(appContext: Context, logger: Logger): PlatformMonitors {
            // One lane: importance reads run one at a time, in order.
            val scope = CoroutineScope(
                SupervisorJob() + Dispatchers.IO.limitedParallelism(1) + CoroutineName("amplify-s3-monitors")
            )
            return PlatformMonitors(
                appContext,
                logger,
                scope,
                ProcessGrantMonitor(scope, ProcessGrantMonitor::memoryStateImportance),
                NetworkMonitor()
            )
        }
    }
}
