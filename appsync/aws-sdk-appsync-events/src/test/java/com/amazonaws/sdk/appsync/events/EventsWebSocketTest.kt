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

import app.cash.turbine.test
import com.amazonaws.sdk.appsync.core.AppSyncRequest
import com.amazonaws.sdk.appsync.events.data.ConnectException
import com.amazonaws.sdk.appsync.events.data.WebSocketMessage
import com.amazonaws.sdk.appsync.events.mocks.TestAuthorizer
import com.amazonaws.sdk.appsync.events.utils.JsonUtils
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.net.SocketException
import java.net.UnknownHostException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Test

internal class EventsWebSocketTest {
    private val url = "https://11111111111111111111111111.appsync-api.us-east-1.amazonaws.com/event"
    private val eventsEndpoints = EventsEndpoints(
        "https://11111111111111111111111111.appsync-api.us-east-1.amazonaws.com/event"
    )
    private val connectAuthorizer = TestAuthorizer()
    private val okHttpClient = mockk<OkHttpClient>(relaxed = true)
    private val websocket = mockk<WebSocket>(relaxed = true)
    private val json = JsonUtils.createJsonForLibrary()

    private fun TestScope.createEventsWebSocket() = EventsWebSocket(
        eventsEndpoints,
        connectAuthorizer,
        okHttpClient,
        json,
        null,
        StandardTestDispatcher(testScheduler)
    )

    @Test
    fun `test ConnectAppSyncRequest values`() {
        // Setup test data
        val request = Request.Builder()
            .url(url)
            .header("key", "value")
            .build()

        val connectRequest = ConnectAppSyncRequest(eventsEndpoints, request)

        connectRequest.method shouldBe AppSyncRequest.HttpMethod.POST
        connectRequest.body shouldBe "{}"
        connectRequest.headers shouldBe mapOf("key" to "value")
        connectRequest.url shouldBe eventsEndpoints.websocketBaseEndpoint.toString()
    }

    @Test
    fun `test Websocket request values`() = runTest {
        val eventsWebSocket = createEventsWebSocket()
        val requestSlot = slot<Request>()
        val ack = """ { "type": "connection_ack", "connectionTimeoutMs": 10000 } """
        every { okHttpClient.newWebSocket(capture(requestSlot), any()) } answers {
            val listener = arg<WebSocketListener>(1)

            launch {
                listener.onMessage(websocket, ack)
            }
            websocket
        }

        eventsWebSocket.connect()

        val capturedRequest = requestSlot.captured
        capturedRequest.url.toString() shouldBe
            "https://11111111111111111111111111.appsync-realtime-api.us-east-1.amazonaws.com/event/realtime"
        capturedRequest.headers.size shouldBe 4
        capturedRequest.headers["Sec-WebSocket-Protocol"] shouldBe "aws-appsync-event-ws"
        capturedRequest.headers["host"] shouldBe "11111111111111111111111111.appsync-api.us-east-1.amazonaws.com"
        capturedRequest.headers["x-amz-user-agent"] shouldStartWith "aws-appsync-events-android#1."
        capturedRequest.headers["testKey"] shouldBe "default"
        capturedRequest.body shouldBe null
    }

    @Test
    fun `on open send connection init`() = runTest {
        val eventsWebSocket = createEventsWebSocket()
        val expectedInit = """{"type":"connection_init"}"""
        getConnectedWebSocket(eventsWebSocket)

        eventsWebSocket.onOpen(websocket, mockk())

        verify { websocket.send(expectedInit) }
        eventsWebSocket.isClosed shouldBe false
    }

    @Test
    fun `connect fails if websocket reports closed`() = runTest {
        val eventsWebSocket = createEventsWebSocket()
        shouldThrow<ConnectException> {
            getFailedWebSocket(eventsWebSocket)
        }

        verify { websocket.cancel() }
    }

    @Test
    fun `cancelling connect while awaiting connection ack cancels the socket`() = runTest {
        val eventsWebSocket = createEventsWebSocket()
        // The server never acks, so connect() suspends after the socket has been opened.
        every { okHttpClient.newWebSocket(any(), any()) } returns websocket

        val connectJob = launch { eventsWebSocket.connect() }
        runCurrent()
        verify { okHttpClient.newWebSocket(any(), any()) }

        connectJob.cancel()
        advanceUntilIdle()

        verify(exactly = 1) { websocket.cancel() }
    }

    @Test
    fun `test disconnect with flush`() = runTest {
        val eventsWebSocket = createEventsWebSocket()
        val expectedTimeout = 10000L
        val expectedInit = """{"type":"connection_init"}"""

        every { websocket.close(any(), any()) } answers {
            launch {
                eventsWebSocket.onClosed(websocket, 1000, "User initiated disconnect")
            }
            true
        }

        getConnectedWebSocket(eventsWebSocket, expectedTimeout)
        eventsWebSocket.onOpen(websocket, mockk())
        verify { websocket.send(expectedInit) }
        eventsWebSocket.isClosed shouldBe false

        eventsWebSocket.events.test {
            eventsWebSocket.disconnect(true)

            val event = awaitItem()
            event shouldBe WebSocketMessage.Closed(WebSocketDisconnectReason.UserInitiated)
            eventsWebSocket.isClosed shouldBe true
        }
    }

    @Test
    fun `test disconnect without flush`() = runTest {
        val eventsWebSocket = createEventsWebSocket()
        val expectedTimeout = 10000L
        val expectedInit = """{"type":"connection_init"}"""

        every { websocket.cancel() } answers {
            launch {
                eventsWebSocket.onClosed(websocket, 1000, "User initiated disconnect")
            }
        }

        getConnectedWebSocket(eventsWebSocket, expectedTimeout)
        eventsWebSocket.onOpen(websocket, mockk())
        verify { websocket.send(expectedInit) }
        eventsWebSocket.isClosed shouldBe false

        eventsWebSocket.events.test {
            eventsWebSocket.disconnect(false)

            val event = awaitItem()
            event shouldBe WebSocketMessage.Closed(WebSocketDisconnectReason.UserInitiated)
            eventsWebSocket.isClosed shouldBe true
        }
    }

    @Test
    fun `disconnect completes when the socket reports closed synchronously on cancel`() = runTest {
        // disconnect() resumes inline the moment its closed-listener signals that it is listening, and cancel()
        // reports the closure synchronously. The listener must already be subscribed to the events flow when it
        // signals, or the Closed event is dropped and disconnect() never returns.
        val dispatcher = InlineResumeDispatcher()
        val eventsWebSocket = EventsWebSocket(eventsEndpoints, connectAuthorizer, okHttpClient, json, null, dispatcher)
        every { websocket.cancel() } answers {
            eventsWebSocket.onFailure(websocket, SocketException("Socket closed"), null)
        }
        getConnectedWebSocket(eventsWebSocket)

        val disconnectJob = launch { eventsWebSocket.disconnect(flushEvents = false) }
        runCurrent()
        dispatcher.runQueued()
        runCurrent()

        disconnectJob.isCompleted shouldBe true
        eventsWebSocket.isClosed shouldBe true
    }

    @Test
    fun `on unexpected failure send close with service reason`() = runTest {
        val eventsWebSocket = createEventsWebSocket()
        val expectedTimeout = 10000L
        val expectedInit = """{"type":"connection_init"}"""
        getConnectedWebSocket(eventsWebSocket, expectedTimeout)
        eventsWebSocket.onOpen(websocket, mockk())
        verify { websocket.send(expectedInit) }

        eventsWebSocket.events.test {
            eventsWebSocket.onFailure(websocket, mockk(), mockk())

            val event = awaitItem()
            event shouldBe WebSocketMessage.Closed(WebSocketDisconnectReason.Service())
            eventsWebSocket.isClosed shouldBe true
        }
    }

    @Test
    fun `on timeout failure send close with timeout reason`() = runTest {
        val eventsWebSocket = createEventsWebSocket()
        val expectedTimeout = 1L
        val expectedInit = """{"type":"connection_init"}"""

        getConnectedWebSocket(eventsWebSocket, expectedTimeout)
        eventsWebSocket.onOpen(websocket, mockk())
        verify { websocket.send(expectedInit) }

        // Advance virtual time so the ConnectionTimeoutTimer fires and sets disconnectReason = Timeout
        testScheduler.advanceTimeBy(expectedTimeout)
        testScheduler.runCurrent()

        eventsWebSocket.events.test {
            eventsWebSocket.onFailure(websocket, mockk(), mockk())

            val event = awaitItem()
            event shouldBe WebSocketMessage.Closed(WebSocketDisconnectReason.Timeout)
            eventsWebSocket.isClosed shouldBe true
        }
    }

    @Test
    fun `send without authorizers`() = runTest {
        val eventsWebSocket = createEventsWebSocket()
        val expectedTimeout = 1000L
        val expectedInit = """{"type":"connection_init"}"""
        getConnectedWebSocket(eventsWebSocket, expectedTimeout)
        eventsWebSocket.onOpen(websocket, mockk())
        verify { websocket.send(expectedInit) }
        val unsubscribeMessage = WebSocketMessage.Send.Subscription.Unsubscribe("abc-123")
        val expectedUnsubscribe = """
            {
               "id":"abc-123",
               "type":"unsubscribe"
            }""".replace("\\s+".toRegex(), "")

        eventsWebSocket.send(unsubscribeMessage)

        verify { websocket.send(expectedUnsubscribe) }
    }

    @Test
    fun `send with authorizers appends auth values`() = runTest {
        val eventsWebSocket = createEventsWebSocket()
        val expectedTimeout = 1L
        val expectedInit = """{"type":"connection_init"}"""
        getConnectedWebSocket(eventsWebSocket, expectedTimeout)
        eventsWebSocket.onOpen(websocket, mockk())
        verify { websocket.send(expectedInit) }

        val publishMessage = WebSocketMessage.Send.Publish(
            id = "123",
            channel = "default/channel",
            events = JsonArray(listOf(JsonPrimitive(true)))
        )

        val expectedPublish = """
            {
                "channel":"default/channel",
                "events":[true],
                "id":"123",
                "type":"publish",
                "authorization": {
                    "host":"11111111111111111111111111.appsync-api.us-east-1.amazonaws.com",
                    "testKey":"default"
                }
            }""".replace("\\s+".toRegex(), "")

        eventsWebSocket.sendWithAuthorizer(publishMessage, TestAuthorizer())

        verify { websocket.send(expectedPublish) }
    }

    private suspend fun getConnectedWebSocket(eventsWebSocket: EventsWebSocket, timeout: Long = 10000) =
        coroutineScope {
            val ack = """ { "type": "connection_ack", "connectionTimeoutMs": $timeout } """
            every { okHttpClient.newWebSocket(any(), any()) } answers {
                val listener = arg<WebSocketListener>(1)
                launch {
                    listener.onMessage(websocket, ack)
                }
                websocket
            }

            eventsWebSocket.connect()
        }

    /**
     * Queues the start of each coroutine until [runQueued], then resumes it inline after that. This lets a waiting
     * coroutine run in the middle of the coroutine that resumed it, the way a second thread could on a real device.
     */
    private class InlineResumeDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        private val startedJobs = mutableSetOf<Job>()

        override fun isDispatchNeeded(context: CoroutineContext) = context[Job]?.let { startedJobs.add(it) } ?: true

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runQueued() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    private suspend fun getFailedWebSocket(
        eventsWebSocket: EventsWebSocket,
        cause: Throwable = UnknownHostException()
    ) = coroutineScope {
        every { okHttpClient.newWebSocket(any(), any()) } answers {
            val listener = arg<WebSocketListener>(1)
            launch {
                listener.onFailure(websocket, cause, null)
            }
            websocket
        }

        eventsWebSocket.connect()
    }
}
