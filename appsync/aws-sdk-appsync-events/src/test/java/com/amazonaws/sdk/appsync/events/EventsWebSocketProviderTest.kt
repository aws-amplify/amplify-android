/*
 * Copyright 2025 Amazon.com, Inc. or its affiliates. All Rights Reserved.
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
package com.amazonaws.sdk.appsync.events

import com.amazonaws.sdk.appsync.events.data.UserClosedConnectionException
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import java.net.SocketTimeoutException
import junit.framework.TestCase.fail
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EventsWebSocketProviderTest {
    private val provider = EventsWebSocketProvider(
        mockk(),
        mockk(),
        mockk(),
        mockk(),
        null
    )

    @Before
    fun setup() {
        // Given
        mockkConstructor(EventsWebSocket::class)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `multiple calls return same instance when not closed`() = runTest {
        every { anyConstructed<EventsWebSocket>().isClosed } returns false
        // introduce small random connect delay to mimic real scenario
        coEvery { anyConstructed<EventsWebSocket>().connect() } coAnswers {
            val randomDelay = Random.nextLong(0, 20)
            delay(randomDelay)
        }

        // launch multiple calls at once
        val calls = IntRange(1, 10).map {
            backgroundScope.async { provider.getConnectedWebSocket() }
        }

        // verify that all connections have the same instance and that we didn't end up with multiple websockets
        val results = calls.awaitAll()
        val firstConnection = results.first()
        results.forEach {
            firstConnection shouldBeSameInstanceAs it
        }
        coVerify(exactly = 1) {
            anyConstructed<EventsWebSocket>().connect()
        }
    }

    @Test
    fun `new connection created when previous connection is closed`() = runTest {
        // Given
        mockkConstructor(EventsWebSocket::class)
        coEvery { anyConstructed<EventsWebSocket>().connect() } answers {}

        // When
        // Create initial websocket connection
        every { anyConstructed<EventsWebSocket>().isClosed } answers { false }
        val firstConnection = provider.getConnectedWebSocket()

        // Before second attempt, set isClosed check to true so second attempt attempts another connection
        every { anyConstructed<EventsWebSocket>().isClosed } answers { true }
        val secondConnection = provider.getConnectedWebSocket()

        // Before third attempt, set isClosed check to false so third attempt reuses second connection
        every { anyConstructed<EventsWebSocket>().isClosed } answers { false }
        val thirdConnection = provider.getConnectedWebSocket()

        // Then
        coVerify(exactly = 2) {
            anyConstructed<EventsWebSocket>().connect()
        }
        firstConnection shouldNotBeSameInstanceAs secondConnection
        secondConnection shouldBeSameInstanceAs thirdConnection
    }

    @Test
    fun `getConnectedWebSocket failure will try new connection on second call`() = runTest {
        // Given
        mockkConstructor(EventsWebSocket::class)
        coEvery { anyConstructed<EventsWebSocket>().connect() } throws SocketTimeoutException()
        every { anyConstructed<EventsWebSocket>().isClosed } answers { false }

        // When
        // Force a connect exception, such as a network error
        val exception = try {
            provider.getConnectedWebSocket()
        } catch (e: Exception) {
            e
        }

        // Then
        // Ensure first attempt failed
        if (exception !is SocketTimeoutException) {
            fail("Expected exception calling getConnectedWebSocket")
        }

        // Given
        // Set up for second attempt to succeed
        coEvery { anyConstructed<EventsWebSocket>().connect() } answers {}

        // When
        // Attempt second connection
        val secondConnection = provider.getConnectedWebSocket()

        // Then
        // Verify second connection succeeded
        secondConnection.isClosed shouldBe false
        coVerify(exactly = 2) {
            anyConstructed<EventsWebSocket>().connect()
        }
    }

    @Test
    fun `cancelling the first caller does not cancel the attempt others joined`() = runTest {
        val provider = EventsWebSocketProvider(
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            null,
            StandardTestDispatcher(testScheduler)
        )
        val connectGate = CompletableDeferred<Unit>()
        every { anyConstructed<EventsWebSocket>().isClosed } returns false
        coEvery { anyConstructed<EventsWebSocket>().connect() } coAnswers { connectGate.await() }

        // The first caller triggers the connection attempt; the second joins the same attempt.
        val first = launch { provider.getConnectedWebSocket() }
        val second = async { provider.getConnectedWebSocket() }
        runCurrent()

        // Cancelling the caller that started the attempt must not cancel the attempt itself.
        first.cancel()
        connectGate.complete(Unit)
        advanceUntilIdle()

        second.await().isClosed shouldBe false
        coVerify(exactly = 1) {
            anyConstructed<EventsWebSocket>().connect()
        }
    }

    @Test
    fun `close cancels in progress attempt and next call reconnects`() = runTest {
        val provider = EventsWebSocketProvider(
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            null,
            StandardTestDispatcher(testScheduler)
        )
        val firstConnectGate = CompletableDeferred<Unit>()
        every { anyConstructed<EventsWebSocket>().isClosed } returns false
        coEvery { anyConstructed<EventsWebSocket>().connect() } coAnswers { firstConnectGate.await() }

        val firstAttempt = async { runCatching { provider.getConnectedWebSocket() } }
        runCurrent()
        val joinedAttempt = async { runCatching { provider.getConnectedWebSocket() } }
        runCurrent()

        // Closing the provider cancels the in-progress attempt. Callers awaiting it are not themselves cancelled;
        // they are told the connection was closed by the user.
        provider.close()
        firstConnectGate.complete(Unit)
        advanceUntilIdle()
        firstAttempt.isCancelled shouldBe false
        joinedAttempt.isCancelled shouldBe false
        firstAttempt.await().exceptionOrNull().shouldBeInstanceOf<UserClosedConnectionException>()
        joinedAttempt.await().exceptionOrNull().shouldBeInstanceOf<UserClosedConnectionException>()

        // A subsequent call succeeds on a fresh scope.
        coEvery { anyConstructed<EventsWebSocket>().connect() } answers {}
        provider.getConnectedWebSocket().isClosed shouldBe false
    }
}
