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
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.mockk.mockk
import io.mockk.verify
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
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
}
