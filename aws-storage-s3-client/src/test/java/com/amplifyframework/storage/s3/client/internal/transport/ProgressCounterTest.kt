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

/** One attempt's progress counter: the largest pass, clamped; at most one pending input, and none lost (G4). */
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

        // When: one pass counts more than the payload, as aws-chunked framing adds to it; huge counts add up
        clamped.add(70)
        clamped.add(70)
        unbounded.add(Long.MAX_VALUE - 1)
        unbounded.add(10)

        // Then
        clamped.drain() shouldBe 100
        unbounded.drain() shouldBe Long.MAX_VALUE
    }

    @Test
    fun `a new pass counts from 0, and the count is the largest pass, never their sum, and never falls`() {
        // Given: a 100-byte upload's counter, whose posts the test reads as the pump would
        val counts = mutableListOf<Long>()
        lateinit var counter: ProgressCounter
        counter = ProgressCounter(tag, limit = 100) { counts += it.drain() }

        // When: a pass of 60 bytes, cut, then OkHttp's resend of the whole body, as two passes of one attempt
        counter.add(60)
        counter.startPass()
        counter.add(30)
        counter.add(30)
        counter.add(40)

        // Then: 60 until the resend passed it, then the resend's own count, up to the payload; each read posted, the
        // ones that didn't grow the count included (spike J2)
        counts shouldBe listOf(60L, 60L, 60L, 100L)
        counter.drain() shouldBe 100
    }

    @Test
    fun `an attempt counts no more than its body`() {
        // Given: a 100-byte upload's counter
        val counter = ProgressCounter(tag, limit = 100) {}

        // When: its pass reads 150 bytes, as a body's aws-chunked framing or a resend within the pass would add, then
        // 50 more
        counter.add(150)
        val first = counter.drain()
        counter.add(50)

        // Then: the body's 100 bytes both times, as Swift counts a report past the total (Swift's
        // testAnAttemptCountsNoMoreThanItsBody, UploadMachineTests.swift:598-617 on slot 21)
        first shouldBe 100
        counter.drain() shouldBe 100
    }

    @Test
    fun `a part's progress is counted within its size`() {
        // Given: an upload of two 5 MiB parts, each with an attempt's counter, whose counts the test adds as a
        // multipart machine would
        val mib = 1024L * 1024
        val first = ProgressCounter(AttemptTag(TransferId("transfer"), 1, 1), limit = 5 * mib) {}
        val second = ProgressCounter(AttemptTag(TransferId("transfer"), 2, 1), limit = 5 * mib) {}
        val shown = mutableListOf<Long>()
        fun show() {
            shown += first.drain() + second.drain()
        }

        // When: part 1 sends 3 MiB, then sends its body again and reaches 1 MiB; part 2 sends 1 MiB, then 5 MiB more
        // in the same pass
        first.add(3 * mib)
        show()
        first.startPass()
        first.add(mib)
        show()
        second.add(mib)
        show()
        second.add(5 * mib)
        show()

        // Then: 3, 3, 4, then 8 MiB of 10: each part at most its size, and never less than it counted before (Swift's
        // testAPartsProgressIsCountedWithinItsSize, MultipartUploadMachineTests.swift:1757-1777 on slot 22)
        shown shouldBe listOf(3 * mib, 3 * mib, 4 * mib, 8 * mib)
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
    fun `64 threads adding and starting passes while the pump drains never see the count fall or go unposted`() =
        runTest(timeout = 50.seconds) {
            withThreads(64) { threads ->
                repeat(200) { round ->
                    // Given: a counter whose posts the test counts, flagging a post made while one is pending
                    val pending = AtomicInteger()
                    val overlapping = AtomicBoolean()
                    val counter = ProgressCounter(tag, limit = 5_000) {
                        if (pending.incrementAndGet() > 1) overlapping.set(true)
                    }
                    val racersDone = AtomicInteger()
                    val lastDrained = AtomicLong()
                    val fell = AtomicBoolean()

                    // When: 62 threads add a byte 100 times each and one starts 20 passes, as resends would, while one
                    // applies each posted input as the pump does, until the others are done and no input is pending
                    racing(threads, 64) { index ->
                        when (index) {
                            0 -> while (racersDone.get() < 63 || pending.get() > 0) {
                                if (pending.get() > 0) {
                                    pending.decrementAndGet()
                                    val count = counter.drain()
                                    if (count < lastDrained.get()) fell.set(true)
                                    lastDrained.set(count)
                                }
                            }
                            1 -> {
                                repeat(20) { counter.startPass() }
                                racersDone.incrementAndGet()
                            }
                            else -> {
                                repeat(100) { counter.add(1) }
                                racersDone.incrementAndGet()
                            }
                        }
                    }

                    // Then: the last input applied read the count as it ended, so none was left unposted; the count
                    // never fell, and never were two inputs pending at once
                    withClue("round $round") {
                        lastDrained.get() shouldBe counter.drain()
                        fell.get() shouldBe false
                        overlapping.get() shouldBe false
                    }
                }
            }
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
