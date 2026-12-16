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
package com.amplifyframework.storage.s3.client.internal.transport

import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.support.racing
import com.amplifyframework.storage.s3.client.support.withThreads
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** One attempt's progress counter: changes post at most one pending input, and none is lost (G4). */
class ProgressCounterTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val tag = AttemptTag(TransferId("transfer"), 0, 1)

    @Test
    fun `a change posts once while an input is pending, and a drain lets the next change post`() {
        // Given
        val posts = AtomicInteger()
        val counter = ProgressCounter(tag, limit = null) { posts.incrementAndGet() }

        // When: three changes, a drain, then one more; nothing for a count of 0 or less
        counter.add(10)
        counter.add(20)
        counter.add(0)
        counter.add(-5)
        val first = counter.drain()
        counter.add(30)

        // Then
        first shouldBe 30
        posts.get() shouldBe 2
        counter.drain() shouldBe 60
    }

    @Test
    fun `counts are clamped to the payload and never overflow`() {
        // Given
        val clamped = ProgressCounter(tag, limit = 100) {}
        val unbounded = ProgressCounter(tag, limit = null) {}

        // When: a resent request counts its bytes again; huge counts add up
        clamped.add(70)
        clamped.add(70)
        unbounded.add(Long.MAX_VALUE - 1)
        unbounded.add(10)

        // Then
        clamped.drain() shouldBe 100
        unbounded.drain() shouldBe Long.MAX_VALUE
    }

    @Test
    fun `a download's response posts, is taken once, and only the first counts`() {
        // Given
        val posts = AtomicInteger()
        val counter = ProgressCounter(tag, limit = null) { posts.incrementAndGet() }
        val first = ObjectResponse(200, "\"a\"", null, 100, null, null, null, emptyMap())
        val second = first.copy(eTag = "\"b\"")

        // When
        val before = counter.takeResponse()
        counter.respond(first)
        counter.respond(second)

        // Then
        before.shouldBeNull()
        posts.get() shouldBe 1
        counter.takeResponse() shouldBe first
        counter.takeResponse().shouldBeNull()
    }

    @Test
    fun `64 threads adding while the pump drains lose no bytes, and leave at most one input pending`() =
        runTest(timeout = 50.seconds) {
            withThreads(64) { threads ->
                repeat(200) { round ->
                    // Given: a counter whose posts the test counts, flagging any post made while one is pending
                    val pending = AtomicInteger()
                    val overlapping = AtomicBoolean()
                    val counter = ProgressCounter(tag, limit = null) {
                        if (pending.incrementAndGet() > 1) overlapping.set(true)
                    }
                    val addersDone = AtomicInteger()
                    val lastDrained = AtomicLong()

                    // When: 63 threads add a byte 100 times each, while one applies each posted input as the pump does,
                    // until the adders are done and no input is pending
                    racing(threads, 64) { index ->
                        if (index == 0) {
                            while (addersDone.get() < 63 || pending.get() > 0) {
                                if (pending.get() > 0) {
                                    pending.decrementAndGet()
                                    lastDrained.set(counter.drain())
                                }
                            }
                        } else {
                            repeat(100) { counter.add(1) }
                            addersDone.incrementAndGet()
                        }
                    }

                    // Then: the last input applied read every byte, so none was left unposted (G4), and never were two
                    // inputs pending at once
                    withClue("round $round") {
                        lastDrained.get() shouldBe 6_300
                        overlapping.get() shouldBe false
                    }
                }
            }
        }
}
