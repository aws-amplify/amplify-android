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
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class SdkClientCacheTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val root = mockk<S3Client>(relaxed = true)

    @Test
    fun `the default pair is the root, and each other pair is copied from it once`() {
        // Given: a cache whose copies are recorded
        val copies = Collections.synchronizedList(mutableListOf<Triple<S3Client, String, Boolean>>())
        val cache = SdkClientCache(root, "us-east-1") { from, region, accelerate ->
            copies += Triple(from, region, accelerate)
            mockk(relaxed = true)
        }

        // When: four pairs are each looked up twice
        val pairs = listOf("us-east-1" to false, "us-east-1" to true, "eu-west-1" to false, "eu-west-1" to true)
        val first = pairs.map { (region, accelerate) -> cache.client(region, accelerate) }
        val second = pairs.map { (region, accelerate) -> cache.client(region, accelerate) }

        // Then: the default pair is the root itself; each other pair was copied from the root, once
        first[0] shouldBeSameInstanceAs root
        first.zip(second).forEach { (made, found) -> found shouldBeSameInstanceAs made }
        copies shouldContainExactlyInAnyOrder listOf(
            Triple(root, "us-east-1", true),
            Triple(root, "eu-west-1", false),
            Triple(root, "eu-west-1", true)
        )
    }

    @Test
    fun `data and control clients are copies of the root, one per pair or region, the default's included`() {
        // Given: a cache whose data, control and request copies are recorded apart
        val dataCopies = Collections.synchronizedList(mutableListOf<Triple<S3Client, String, Boolean>>())
        val controlCopies = Collections.synchronizedList(mutableListOf<Pair<S3Client, String>>())
        val requestCopies = Collections.synchronizedList(mutableListOf<Triple<S3Client, String, Boolean>>())
        val cache = SdkClientCache(
            root,
            "us-east-1",
            dataCopy = { from, region, accelerate ->
                dataCopies += Triple(from, region, accelerate)
                mockk(relaxed = true)
            },
            controlCopy = { from, region ->
                controlCopies += from to region
                mockk(relaxed = true)
            }
        ) { from, region, accelerate ->
            requestCopies += Triple(from, region, accelerate)
            mockk(relaxed = true)
        }

        // When: the data clients of two pairs and the control clients of two regions, each looked up twice, and the
        // default pair's request client
        fun lookUp() = listOf(
            cache.dataClient("us-east-1", false),
            cache.dataClient("eu-west-1", true),
            cache.controlClient("us-east-1"),
            cache.controlClient("eu-west-1")
        )
        val first = lookUp()
        val second = lookUp()
        val request = cache.client("us-east-1", accelerate = false)

        // Then: each was copied from the root once, by its own kind's copy, even the default region's, which isn't
        // the root; the four are distinct; the request client is still the root, and no request copy was made (D41)
        first.zip(second).forEach { (made, found) -> found shouldBeSameInstanceAs made }
        first.forEachIndexed { index, client -> first.drop(index + 1).forEach { it shouldNotBeSameInstanceAs client } }
        first.forEach { it shouldNotBeSameInstanceAs root }
        request shouldBeSameInstanceAs root
        dataCopies shouldContainExactlyInAnyOrder listOf(
            Triple(root, "us-east-1", false),
            Triple(root, "eu-west-1", true)
        )
        controlCopies shouldContainExactlyInAnyOrder listOf(root to "us-east-1", root to "eu-west-1")
        requestCopies shouldBe emptyList()
    }

    @Test
    fun `two first lookups that overlap share one client, and the other copy is closed`() {
        // Given: copies that hold the first build until the second lookup is building too
        val builds = AtomicInteger()
        val secondBuildStarted = CompletableDeferred<Unit>()
        val made = Collections.synchronizedList(mutableListOf<S3Client>())
        val cache = SdkClientCache(root, "us-east-1") { _, _, _ ->
            val client = mockk<S3Client>(relaxed = true)
            made += client
            // Blocks a worker thread on purpose, to hold this build while the other one runs.
            when (builds.getAndIncrement()) {
                0 -> runBlocking { withTimeout(10.seconds) { secondBuildStarted.await() } }
                else -> secondBuildStarted.complete(Unit)
            }
            client
        }

        // When: two threads look up the same new pair at once
        val found = runBlocking {
            withTimeout(30.seconds) {
                List(2) { async(Dispatchers.IO) { cache.client("eu-west-1", accelerate = false) } }.awaitAll()
            }
        }

        // Then: both builds ran; both lookups and a later one get the copy stored first, whichever that was; the
        // other copy was closed once, so it holds no share of the engine, and the stored one wasn't
        builds.get() shouldBe 2
        val stored = found[0]
        found[1] shouldBeSameInstanceAs stored
        cache.client("eu-west-1", accelerate = false) shouldBeSameInstanceAs stored
        val other = made.single { it !== stored }
        verify(exactly = 1) { other.close() }
        verify(exactly = 0) { stored.close() }
    }

    @Test
    fun `close closes the root and every copy of each kind once, on its lane, and a lookup after it copies nothing`() {
        // Given: a cache with two request copies, a data copy and a control copy, and a close lane that runs what it is
        // given only when the test says
        val made = mutableListOf<S3Client>()
        val cache = countingCache(made)
        cache.client("eu-west-1", accelerate = false)
        cache.client("us-east-1", accelerate = true)
        cache.dataClient("us-east-1", accelerate = false)
        cache.controlClient("eu-west-1")
        val lane = QueueingDispatcher()

        // When: closed twice, then looked up, for each kind, for a pair it has and one it hasn't
        cache.close(lane, RecordingLogger())
        cache.close(lane, RecordingLogger())
        val failures = listOf(
            { cache.client("eu-west-1", accelerate = false) },
            { cache.client("ap-south-1", accelerate = false) },
            { cache.dataClient("us-east-1", accelerate = false) },
            { cache.dataClient("ap-south-1", accelerate = true) },
            { cache.controlClient("eu-west-1") },
            { cache.controlClient("ap-south-1") }
        ).map { lookup -> shouldThrow<AmplifyS3ConfigurationException> { lookup() } }

        // Then: one close task, which closed nothing until it ran, and no copy of any kind made after the close
        lane.tasks.size shouldBe 1
        verify(exactly = 0) { root.close() }
        lane.runAll()
        verify(exactly = 1) { root.close() }
        made.size shouldBe 4
        made.forEach { verify(exactly = 1) { it.close() } }
        failures.forEach { it.message shouldBe "This AmplifyS3Client is closed." }
    }

    @Test
    fun `a copy of any kind made while the cache closes is closed at once and never handed out`() {
        // Given: for each kind, a cache whose copy of a new pair is made while the cache closes, as a racing last
        // release would
        val lookups = mapOf<String, SdkClientCache.() -> S3Client>(
            "request" to { client("eu-west-1", accelerate = false) },
            "data" to { dataClient("eu-west-1", accelerate = true) },
            "control" to { controlClient("eu-west-1") }
        )
        lookups.forEach { (kind, lookup) ->
            withClue(kind) {
                val root = mockk<S3Client>(relaxed = true)
                val copy = mockk<S3Client>(relaxed = true)
                val lane = QueueingDispatcher()
                lateinit var cache: SdkClientCache
                val closing: () -> S3Client = {
                    cache.close(lane, RecordingLogger())
                    copy
                }
                cache = SdkClientCache(
                    root,
                    "us-east-1",
                    dataCopy = { _, _, _ -> closing() },
                    controlCopy = { _, _ -> closing() }
                ) { _, _, _ -> closing() }

                // When
                val error = shouldThrow<AmplifyS3ConfigurationException> { cache.lookup() }

                // Then: the lookup failed closed, and the copy, which close's task doesn't hold, was closed at once,
                // once
                error.message shouldBe "This AmplifyS3Client is closed."
                verify(exactly = 1) { copy.close() }
                lane.runAll()
                verify(exactly = 1) { root.close() }
                verify(exactly = 1) { copy.close() }
            }
        }
    }

    @Test
    fun `a close that throws is logged at debug by its class, and the other clients still close`() {
        // Given: a root whose close throws an error naming a path, a copy of each kind, and a log sink that throws too
        every { root.close() } throws IllegalStateException("Can't close /data/user/0/com.example/files")
        val made = mutableListOf<S3Client>()
        val cache = countingCache(made)
        cache.client("eu-west-1", accelerate = false)
        cache.dataClient("eu-west-1", accelerate = false)
        cache.controlClient("eu-west-1")
        val logger = RecordingLogger().apply { throwing = { IllegalStateException("The sink failed.") } }
        val lane = QueueingDispatcher()

        // When
        cache.close(lane, logger)
        lane.runAll()

        // Then: the copies still closed, the failure was logged by class only, and nothing escaped the close's task
        made.size shouldBe 3
        made.forEach { verify(exactly = 1) { it.close() } }
        logger.messages shouldBe listOf(
            LogLevel.Debug to
                "An SDK client of a closed AmplifyS3Client failed to close: java.lang.IllegalStateException."
        )
    }

    @Test
    fun `an error a close throws is logged too, and the others still close`() {
        // Given: a root and a copy of each kind whose closes each throw an error, not an exception, as a broken
        // SDK-managed engine's could
        val attempts = AtomicInteger()
        fun failing(client: S3Client) = client.also {
            every { it.close() } answers {
                attempts.incrementAndGet()
                throw CloseError()
            }
        }
        failing(root)
        val cache = SdkClientCache(
            root,
            "us-east-1",
            dataCopy = { _, _, _ -> failing(mockk(relaxed = true)) },
            controlCopy = { _, _ -> failing(mockk(relaxed = true)) }
        ) { _, _, _ -> failing(mockk(relaxed = true)) }
        cache.client("eu-west-1", accelerate = false)
        cache.client("us-east-1", accelerate = true)
        cache.dataClient("us-east-1", accelerate = false)
        cache.controlClient("us-east-1")
        val logger = RecordingLogger()
        val lane = QueueingDispatcher()

        // When
        cache.close(lane, logger)
        lane.runAll()

        // Then: each was closed once, each failure logged by class, and none escaped the close's task
        attempts.get() shouldBe 5
        val failed = "An SDK client of a closed AmplifyS3Client failed to close: ${CloseError::class.java.name}."
        logger.messages shouldBe List(5) { LogLevel.Debug to failed }
    }

    @Test
    fun `awaitClosed returns only once close's task has closed every client`() = runTest(timeout = 10.seconds) {
        // Given: a cache with a copy of each kind, whose root's close, on a lane of real threads, holds until let go
        val made = mutableListOf<S3Client>()
        val cache = countingCache(made)
        cache.client("eu-west-1", accelerate = false)
        cache.dataClient("eu-west-1", accelerate = false)
        cache.controlClient("eu-west-1")
        val closing = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        every { root.close() } answers {
            closing.countDown()
            letGo.await(5, TimeUnit.SECONDS)
            Unit
        }
        try {
            // When: a wait starts, then the cache is closed, and its task reaches the root's close
            val waiting = async { cache.awaitClosed() }
            testScheduler.runCurrent()
            cache.close(Dispatchers.IO, RecordingLogger())
            closing.await(5, TimeUnit.SECONDS) shouldBe true
            testScheduler.runCurrent()

            // Then: it still waits while the root closes
            waiting.isCompleted shouldBe false

            // When: the root's close returns
            letGo.countDown()
            waiting.await()

            // Then: it returned once the root and every copy had closed, once each
            verify(exactly = 1) { root.close() }
            made.forEach { verify(exactly = 1) { it.close() } }
        } finally {
            letGo.countDown()
        }
    }

    // A cache whose copies of every kind are mocks it adds to [made], in the order made.
    private fun countingCache(made: MutableList<S3Client>): SdkClientCache {
        fun copy() = mockk<S3Client>(relaxed = true).also { made += it }
        return SdkClientCache(
            root,
            "us-east-1",
            dataCopy = { _, _, _ -> copy() },
            controlCopy = { _, _ -> copy() }
        ) { _, _, _ -> copy() }
    }

    // An error from a client's close.
    private class CloseError : Error("A close failed.")

    // A lane that keeps what it is given until the test runs it.
    private class QueueingDispatcher : CoroutineDispatcher() {
        val tasks = mutableListOf<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks += block
        }

        fun runAll() = tasks.toList().also { tasks.clear() }.forEach { it.run() }
    }
}
