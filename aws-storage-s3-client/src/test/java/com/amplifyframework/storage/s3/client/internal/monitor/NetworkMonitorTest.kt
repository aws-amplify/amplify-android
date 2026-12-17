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

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import androidx.test.core.app.ApplicationProvider
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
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
 * The process's default network (§5.8) as `registerDefaultNetworkCallback` reports it, through Robolectric's
 * ConnectivityManager on API 30, since `onBlockedStatusChanged` is API 29+: available with INTERNET, validated,
 * blocked, and the epoch each loss grows. A new default network's callbacks come in the platform's order, from API 29
 * its blocked status last. API 25's and 28's cases are the monitor's own API level.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class NetworkMonitorTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val connectivity = ApplicationProvider.getApplicationContext<Context>()
        .getSystemService(ConnectivityManager::class.java)

    private val wifi: Network = ShadowNetwork.newInstance(1)
    private val cellular: Network = ShadowNetwork.newInstance(2)

    private fun capabilities(vararg capabilities: Int): NetworkCapabilities = ShadowNetworkCapabilities.newInstance()
        .also { created -> capabilities.forEach { shadowOf(created).addCapability(it) } }

    private val validated = capabilities(NET_CAPABILITY_INTERNET, NET_CAPABILITY_VALIDATED)

    // [network] becomes the default as the platform reports one from API 29, in one dispatch: onAvailable, its
    // capabilities, then its blocked status.
    private fun NetworkMonitor.becomes(network: Network, capabilities: NetworkCapabilities, blocked: Boolean = false) {
        callback.onAvailable(network)
        callback.onCapabilitiesChanged(network, capabilities)
        callback.onBlockedStatusChanged(network, blocked)
    }

    @Test
    fun `the default network's callbacks make it available, validated and blocked as they say`() {
        // Given: a monitor registered with the platform, which hears nothing yet
        val monitor = NetworkMonitor(sdkInt = 30)
        monitor.register(connectivity) shouldBe true
        shadowOf(connectivity).networkCallbacks shouldContain monitor.callback
        monitor.state shouldBe NetworkState(available = false, validated = false, blocked = false, epoch = 0)

        // When: a default network with INTERNET comes, not yet validated, and not blocked
        monitor.becomes(wifi, capabilities(NET_CAPABILITY_INTERNET))

        // Then: available, so requests may start, but not usable, so their failures don't count
        monitor.state shouldBe NetworkState(available = true, validated = false, blocked = false, epoch = 0)
        monitor.state.usable shouldBe false

        // When: it is validated
        monitor.callback.onCapabilitiesChanged(wifi, validated)

        // Then: usable
        monitor.state shouldBe NetworkState(available = true, validated = true, blocked = false, epoch = 0)
        monitor.state.usable shouldBe true

        // When: the platform blocks the app's network access, as Doze or a cached-app block does, and then unblocks it
        monitor.callback.onBlockedStatusChanged(wifi, true)
        val blocked = monitor.state
        monitor.callback.onBlockedStatusChanged(wifi, false)

        // Then: blocked, which closes the gate and grows the epoch, then usable again with that epoch
        blocked shouldBe NetworkState(available = true, validated = true, blocked = true, epoch = 1)
        monitor.state shouldBe NetworkState(available = true, validated = true, blocked = false, epoch = 1)
    }

    @Test
    fun `a loss and a switch of the default network grow the epoch, and another network's callbacks change nothing`() {
        // Given: a usable default network
        val monitor = NetworkMonitor(sdkInt = 30)
        monitor.becomes(wifi, validated)

        // When: another network's callbacks come
        monitor.callback.onCapabilitiesChanged(cellular, capabilities())
        monitor.callback.onBlockedStatusChanged(cellular, true)
        monitor.callback.onLost(cellular)

        // Then: nothing changed
        monitor.state shouldBe NetworkState(available = true, validated = true, blocked = false, epoch = 0)

        // When: the default network switches to cellular, validated already, as when Wi-Fi drops
        monitor.register(connectivity)
        shadowOf(connectivity).setNetworkCapabilities(cellular, validated)
        val heard = mutableListOf<NetworkState>()
        monitor.subscribe { heard += it }
        monitor.becomes(cellular, validated)

        // Then: an attempt that began on Wi-Fi ran across a loss, so the new network's states have a new epoch; it
        // counted as blocked only until its own blocked status came, in the same dispatch
        heard shouldBe listOf(
            NetworkState(available = true, validated = true, blocked = false, epoch = 0),
            NetworkState(available = true, validated = true, blocked = true, epoch = 1),
            NetworkState(available = true, validated = true, blocked = false, epoch = 1)
        )

        // When: the default network is lost
        monitor.callback.onLost(cellular)

        // Then: unavailable, with a new epoch
        monitor.state shouldBe NetworkState(available = false, validated = false, blocked = false, epoch = 2)
    }

    @Test
    fun `on API 28 a switch between two usable default networks grows the epoch once, by the switch rule alone`() {
        // Given: an API 28 monitor, which no blocked status reaches, registered with the platform, its default network
        // a usable Wi-Fi
        val monitor = NetworkMonitor(sdkInt = 28)
        monitor.register(connectivity)
        shadowOf(connectivity).setNetworkCapabilities(wifi, validated)
        shadowOf(connectivity).setNetworkCapabilities(cellular, validated)
        monitor.callback.onAvailable(wifi)
        monitor.callback.onCapabilitiesChanged(wifi, validated)
        val heard = mutableListOf<NetworkState>()
        monitor.subscribe { heard += it }

        // When: the default network switches to a cellular network that is validated already, with no loss of Wi-Fi
        // first, as a switch can arrive below API 29: onAvailable, then its capabilities
        monitor.callback.onAvailable(cellular)
        monitor.callback.onCapabilitiesChanged(cellular, validated)

        // Then: usable throughout, so only the switch grew the epoch, and an attempt that ran across it doesn't count
        heard shouldBe listOf(
            NetworkState(available = true, validated = true, blocked = false, epoch = 0),
            NetworkState(available = true, validated = true, blocked = false, epoch = 1)
        )
    }

    @Test
    fun `below API 26 a default network counts as validated, and its capabilities are read at onAvailable`() {
        // Given: an API 25 monitor, and a network the platform says has INTERNET only
        val monitor = NetworkMonitor(sdkInt = 25)
        monitor.register(connectivity)
        shadowOf(connectivity).setNetworkCapabilities(wifi, capabilities(NET_CAPABILITY_INTERNET))

        // When: it becomes the default network, with no capabilities callback after
        monitor.callback.onAvailable(wifi)

        // Then: available and usable, read from the platform
        monitor.state shouldBe NetworkState(available = true, validated = true, blocked = false, epoch = 0)
    }

    @Test
    fun `a default network without INTERNET isn't available`() {
        // Given
        val monitor = NetworkMonitor(sdkInt = 30)

        // When: the default network can't reach the internet
        monitor.callback.onAvailable(wifi)
        monitor.callback.onCapabilitiesChanged(wifi, capabilities(NET_CAPABILITY_VALIDATED))

        // Then
        monitor.state.available shouldBe false
    }

    @Test
    fun `a registration the platform refuses assumes an available, usable network`() {
        // Given: a ConnectivityManager that refuses the callback, as some devices do, or past its callback limit
        val refusing = mockk<ConnectivityManager> {
            every { registerDefaultNetworkCallback(any()) } throws SecurityException("Not allowed.")
        }
        val monitor = NetworkMonitor(sdkInt = 30)

        // When
        val registered = monitor.register(refusing)

        // Then: not registered, and the gate's network is open, as with no monitor
        registered shouldBe false
        monitor.state shouldBe NetworkState(available = true, validated = true, blocked = false, epoch = 0)
    }

    @Test
    fun `a subscriber hears the current state first, then each change once, in order`() {
        // Given: a monitor whose default network is available
        val monitor = NetworkMonitor(sdkInt = 30)
        monitor.becomes(wifi, validated)

        // When: a subscriber joins, a callback that changes nothing comes, and then the network is lost
        val heard = mutableListOf<NetworkState>()
        monitor.subscribe { heard += it }
        monitor.callback.onCapabilitiesChanged(wifi, validated)
        monitor.callback.onLost(wifi)

        // Then
        heard shouldBe listOf(
            NetworkState(available = true, validated = true, blocked = false, epoch = 0),
            NetworkState(available = false, validated = false, blocked = false, epoch = 1)
        )
    }

    @Test
    fun `a blocked app's new default network is never heard unblocked, at registration or at a switch`() {
        // Given: a registered monitor's subscriber, and an app whose network access the platform blocks, as API 35's
        // block of a backgrounded app does (spike S1)
        val monitor = NetworkMonitor(sdkInt = 35)
        monitor.register(connectivity)
        shadowOf(connectivity).setNetworkCapabilities(wifi, validated)
        shadowOf(connectivity).setNetworkCapabilities(cellular, validated)
        val heard = mutableListOf<NetworkState>()
        monitor.subscribe { heard += it }

        // When: the first default network comes, as the platform reports it, and then the default switches to cellular
        monitor.becomes(wifi, validated, blocked = true)
        monitor.becomes(cellular, validated, blocked = true)

        // Then: no state heard let a request start, between the callbacks either; the switch grew the epoch once
        heard.filter { it.available && !it.blocked }.shouldBeEmpty()
        heard.last() shouldBe NetworkState(available = true, validated = true, blocked = true, epoch = 1)

        // When: the platform lifts the block, as when the app returns to the foreground
        monitor.callback.onBlockedStatusChanged(cellular, false)

        // Then: usable, a gain growing no epoch
        monitor.state shouldBe NetworkState(available = true, validated = true, blocked = false, epoch = 1)
    }
}
