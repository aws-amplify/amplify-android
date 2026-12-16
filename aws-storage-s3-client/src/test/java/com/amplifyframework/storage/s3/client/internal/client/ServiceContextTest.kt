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
package com.amplifyframework.storage.s3.client.internal.client

import aws.sdk.kotlin.services.s3.S3Client
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.testConfiguration
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import io.mockk.verify
import java.lang.ref.WeakReference
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** A client context's users, its closed state, its weak client reference and the runtime's poll of it (§5.16, D36). */
@OptIn(ExperimentalAmplifyApi::class)
class ServiceContextTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val root = mockk<S3Client>(relaxed = true)
    private val copies = mutableListOf<S3Client>()
    private val clients = SdkClientCache(root, testConfiguration.region) { _, _, _ ->
        mockk<S3Client>(relaxed = true).also { copies += it }
    }

    // A client the test holds, so its weak reference stays set until the test clears it.
    private val held = mockk<AmplifyS3Client>()

    // A context whose SDK clients, [clients] unless a test passes its own, close on this test's scheduler.
    private fun TestScope.context(
        client: WeakReference<AmplifyS3Client>? = WeakReference(held),
        clients: SdkClientCache = this@ServiceContextTest.clients
    ) = ServiceContext(
        settings = ClientSettings.validate(testConfiguration, AmplifyS3ClientOptions.defaults()),
        identityIdProvider = null,
        clients = clients,
        client = client,
        closeOn = StandardTestDispatcher(testScheduler),
        logger = RecordingLogger()
    )

    @Test
    fun `closed with no user, it closes each of its SDK clients once, on its close lane, and hands out none after`() =
        runTest(timeout = 10.seconds) {
            // Given: a context whose cache holds its root copy and two copies
            val context = context()
            clients.client("eu-west-1", accelerate = false)
            clients.client("us-east-1", accelerate = true)

            // When
            val closed = context.close()

            // Then: closed, and no lookup hands out a client any more, though none is closed until its lane runs
            closed shouldBe true
            context.isClosed shouldBe true
            shouldThrow<AmplifyS3ConfigurationException> { clients.client("eu-west-1", accelerate = false) }
            verify(exactly = 0) { root.close() }

            // When: the lane runs, and the context is closed again
            testScheduler.advanceUntilIdle()
            context.close() shouldBe false
            testScheduler.advanceUntilIdle()

            // Then: the root copy and both copies were closed once each
            verify(exactly = 1) { root.close() }
            copies.forEach { verify(exactly = 1) { it.close() } }
        }

    @Test
    fun `closed while users hold it, it keeps its SDK clients open until the last one gives it back`() =
        runTest(timeout = 10.seconds) {
            // Given: a transfer's and a call's users
            val context = context()
            context.acquire() shouldBe true
            context.acquire() shouldBe true

            // When: it is closed, then one user gives it back
            context.close()
            context.release()
            testScheduler.advanceUntilIdle()

            // Then: nothing new takes a user, the one left still uses the clients, and none is closed
            context.acquire() shouldBe false
            context.acquireForBind() shouldBe false
            context.userCount shouldBe 1
            clients.client("us-east-1", accelerate = false)
            verify(exactly = 0) { root.close() }

            // When: the last user gives it back
            context.release()
            testScheduler.advanceUntilIdle()

            // Then: the clients closed, once
            context.userCount shouldBe 0
            verify(exactly = 1) { root.close() }
        }

    @Test
    fun `once the GC clears its client, a rebuilt transfer can't bind it, and the next poll closes it as close does`() =
        runTest(timeout = 10.seconds) {
            // Given: a context whose client is held, with a copy, tracked as its runtime tracks each client
            val reference = WeakReference(held)
            val context = context(reference)
            val collected = CollectedClients()
            val tracked = collected.track(held, context)
            clients.client("eu-west-1", accelerate = false)
            collected.closeCollected()
            context.isBindable shouldBe true
            context.isClosed shouldBe false

            // When: both references are cleared and the runtime's enqueued, as a collection of the client does
            reference.clear()
            tracked.enqueue()

            // Then: before the poll, a bind takes no user, though the context isn't closed yet
            context.isBindable shouldBe false
            context.acquireForBind() shouldBe false
            context.isClosed shouldBe false
            context.userCount shouldBe 0

            // When: the runtime polls, twice
            collected.closeCollected()
            collected.closeCollected()
            testScheduler.advanceUntilIdle()

            // Then: it was closed as close() closes it, its root copy and copy closed once each, and it isn't tracked
            context.isClosed shouldBe true
            context.acquire() shouldBe false
            context.close() shouldBe false
            verify(exactly = 1) { root.close() }
            copies.forEach { verify(exactly = 1) { it.close() } }
            collected.size shouldBe 0
        }

    @Test
    fun `a poll closes only a collected client's context, and one its users hold keeps its clients until the last`() =
        runTest(timeout = 10.seconds) {
            // Given: two tracked contexts, one whose client is held, and one whose client is collected while a user,
            // a transfer's, holds it
            val collected = CollectedClients()
            val keptRoot = mockk<S3Client>(relaxed = true)
            val kept = context(clients = SdkClientCache(keptRoot, testConfiguration.region))
            collected.track(held, kept)
            val reference = WeakReference(held)
            val dropped = context(reference)
            val tracked = collected.track(held, dropped)
            dropped.acquire() shouldBe true

            // When: the second's client is collected, and the runtime polls
            reference.clear()
            tracked.enqueue()
            collected.closeCollected()
            testScheduler.advanceUntilIdle()

            // Then: only the second is closed; its user still holds it, so nothing is closed yet
            kept.isClosed shouldBe false
            dropped.isClosed shouldBe true
            collected.size shouldBe 1
            verify(exactly = 0) { root.close() }

            // When: its user gives it back
            dropped.release()
            testScheduler.advanceUntilIdle()

            // Then: its SDK clients closed, once, and the held client's didn't
            verify(exactly = 1) { root.close() }
            verify(exactly = 0) { keptRoot.close() }
        }

    @Test
    fun `a context with no client, as engine tests make, binds until it is closed`() = runTest(timeout = 10.seconds) {
        // Given
        val context = context(client = null)

        // When / Then: a bind takes a user while it is open, and none once it is closed
        context.acquireForBind() shouldBe true
        context.release()
        context.close()
        context.isBindable shouldBe false
        context.acquireForBind() shouldBe false
    }
}
