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

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The process's default network (§5.8), from `registerDefaultNetworkCallback`: available with
 * `NET_CAPABILITY_INTERNET`, not VALIDATED, so VPN-only networks still try; validated as API 26+ reports it, and always
 * below; blocked as `onBlockedStatusChanged` says (API 29+), as WorkManager's own tracker uses it, and a new default
 * network blocked until it says. Each change goes to every subscriber in order, under its lock, by `trySend` alone;
 * each loss, a switch of the default network included, and each change from usable to not usable grows the epoch.
 */
internal class NetworkMonitor(private val sdkInt: Int = Build.VERSION.SDK_INT) {
    private val lock = ReentrantLock()

    // Guarded by lock.
    private var network: Network? = null
    private var internet = false
    private var validated = false
    private var blocked = false
    private var switchedNetwork = false
    private var unmonitored = false
    private val listeners = ArrayList<(NetworkState) -> Unit>()

    // Read off the lock, for a new network's capabilities.
    @Volatile
    private var connectivity: ConnectivityManager? = null

    /** The network now, which a coordinator built now starts from; unavailable until the first callback. */
    @Volatile
    var state = NetworkState(available = false, validated = false, blocked = false, epoch = 0)
        private set

    /** The default network's callback; its calls come on ConnectivityManager's thread. */
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // Below API 26 no capabilities may follow onAvailable, so they are read here, off the lock.
            val capabilities = try {
                connectivity?.getNetworkCapabilities(network)
            } catch (e: RuntimeException) {
                null
            }
            changed {
                if (this@NetworkMonitor.network != null && this@NetworkMonitor.network != network) switched()
                this@NetworkMonitor.network = network
                // From API 29 its blocked status follows in the same dispatch, so until then it counts as blocked.
                blocked = sdkInt >= BLOCKED_STATUS_FROM
                if (capabilities != null) read(capabilities) else assumeInternet()
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = changed {
            if (network == this@NetworkMonitor.network) read(networkCapabilities)
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) = changed {
            if (network == this@NetworkMonitor.network) this@NetworkMonitor.blocked = blocked
        }

        override fun onLost(network: Network) = changed {
            if (network == this@NetworkMonitor.network) {
                this@NetworkMonitor.network = null
                internet = false
                validated = false
                blocked = false
            }
        }
    }

    /**
     * Registers [callback] with [connectivity], whose first call gives the network; false, with an available, usable
     * network assumed from then on, when the platform refuses it, as with a SecurityException or past its callback limit.
     */
    fun register(connectivity: ConnectivityManager): Boolean {
        this.connectivity = connectivity
        return try {
            connectivity.registerDefaultNetworkCallback(callback)
            true
        } catch (e: RuntimeException) {
            assumeUsable()
            false
        }
    }

    /** Assumes an available, usable network from now on, as a coordinator does with no monitor. */
    fun assumeUsable() = changed { unmonitored = true }

    /** [listener] hears each change from now on, starting with the current state; it must only `trySend`. */
    fun subscribe(listener: (NetworkState) -> Unit) = lock.withLock {
        listeners += listener
        listener(state)
    }

    // Under lock.
    private fun read(capabilities: NetworkCapabilities) {
        internet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        validated = sdkInt < VALIDATED_FROM || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    // Under lock: a default network has INTERNET; its validation waits for its capabilities from API 26.
    private fun assumeInternet() {
        internet = true
        validated = sdkInt < VALIDATED_FROM
    }

    // Under lock: an attempt that began on the old network ran across a loss, so the next state counts one.
    private fun switched() {
        switchedNetwork = true
    }

    private inline fun changed(change: () -> Unit) = lock.withLock {
        change()
        val from = if (switchedNetwork) state.then(available = false, validated = false, blocked = false) else state
        switchedNetwork = false
        val next = if (unmonitored) {
            from.then(available = true, validated = true, blocked = false)
        } else {
            from.then(available = network != null && internet, validated = validated, blocked = blocked)
        }
        if (next == state) return@withLock
        state = next
        listeners.forEach { it(next) }
    }

    private companion object {
        // Below API 26 the default network's validation isn't reported reliably, so it counts as validated.
        const val VALIDATED_FROM = 26

        // From API 29 onAvailable is always followed by onBlockedStatusChanged, after the capabilities and links.
        const val BLOCKED_STATUS_FROM = 29
    }
}
