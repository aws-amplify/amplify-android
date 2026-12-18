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
package com.amplifyframework.storage.s3.client.internal.machines

import com.amplifyframework.storage.s3.client.internal.policy.RetryBudget
import com.amplifyframework.storage.s3.client.internal.transport.CompletedPart
import com.amplifyframework.storage.s3.client.support.MultipartFixture.MIB
import com.amplifyframework.storage.s3.client.support.MultipartFixture.PART_SIZE
import com.amplifyframework.storage.s3.client.support.MultipartFixture.id
import com.amplifyframework.storage.s3.client.support.MultipartFixture.tag
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.Test

/** The part list: regions of a plan, indexed so that nothing read after an event scans every part (§5.14). */
class MultipartPartsTest {
    private val full = RetryBudget()

    @Test
    fun `the parts are the plan's regions, all pending, and none without a plan`() {
        // Given: a plan of 2 parts of 5 MiB and one of 1 MiB, and no plan
        // When
        val parts = parts(2 * PART_SIZE + MIB)
        val none = MultipartParts.of(null)

        // Then: each part starts where the last ends, pending, with no attempt and a full budget; with no plan there
        // are none, and none is pending or uploaded
        parts.all shouldBe listOf(
            Part(1, 0, PART_SIZE, PartState.Pending, 0, full),
            Part(2, PART_SIZE, PART_SIZE, PartState.Pending, 0, full),
            Part(3, 2 * PART_SIZE, MIB, PartState.Pending, 0, full)
        )
        parts.firstPending shouldBe 1
        parts.allUploaded.shouldBeFalse()
        none.count shouldBe 0
        none.firstPending.shouldBeNull()
        none.allUploaded.shouldBeFalse()
    }

    @Test
    fun `the lowest pending part comes first, a part pending again before those never started`() {
        // Given: four parts, the first three started
        val parts = parts(4 * PART_SIZE)
        (1..3).forEach { parts.set(it, PartState.Running(tag(it), 0)) }
        parts.firstPending shouldBe 4

        // When: part 2 backs off, then is pending again, and part 1 is too
        parts.set(2, PartState.BackingOff(10))
        val whileBackingOff = parts.firstPending
        parts.set(2, PartState.Pending)
        val second = parts.firstPending
        parts.set(1, PartState.Pending)

        // Then: 4 while part 2 backs off, then 2, then 1; once 1 runs again 2 is next, and then 4
        whileBackingOff shouldBe 4
        second shouldBe 2
        parts.firstPending shouldBe 1
        parts.set(1, PartState.Running(tag(1, 2), 0))
        parts.firstPending shouldBe 2
        parts.set(2, PartState.Running(tag(2, 2), 0))
        parts.firstPending shouldBe 4
    }

    @Test
    fun `a part that leaves pending ahead of the others leaves them pending`() {
        // Given: five parts, all pending
        val parts = parts(5 * PART_SIZE)

        // When: part 4 is uploaded first, as a relisting or reconcile can make it
        parts.set(4, PartState.Uploaded("\"etag-4\""))

        // Then: parts 1, 2, 3 and 5 are still pending, lowest first
        val seen = mutableListOf<Int>()
        while (true) {
            val next = parts.firstPending ?: break
            seen += next
            parts.set(next, PartState.Uploaded("\"etag-$next\""))
        }
        seen shouldBe listOf(1, 2, 3, 5)
        parts.allUploaded.shouldBeTrue()
    }

    @Test
    fun `the counts and bytes follow the parts' states`() {
        // Given: three parts of 5 MiB
        val parts = parts(3 * PART_SIZE)

        // When: part 1 runs with 2 MiB sent, part 2 is stopped, part 3 uploaded
        parts.set(1, PartState.Running(tag(1), 2 * MIB))
        parts.set(2, PartState.Stopping(tag(2), 30))
        parts.set(3, PartState.Uploaded("\"etag-3\""))

        // Then: one running, with bytes left to send, one stopping, one uploaded, and each one's bytes; then each
        // change moves them, part 1 sending no more once its whole 5 MiB is sent
        parts.isRunning.shouldBeTrue()
        parts.isSending.shouldBeTrue()
        parts.isStopping.shouldBeTrue()
        parts.sentBytes shouldBe 2 * MIB
        parts.uploadedCount shouldBe 1
        parts.uploadedBytes shouldBe PART_SIZE
        parts.uploadedParts shouldBe listOf(CompletedPart(3, "\"etag-3\""))
        parts.unsettledNumbers shouldBe listOf(1, 2)

        parts.set(1, PartState.Running(tag(1), 3 * MIB))
        parts.sentBytes shouldBe 3 * MIB
        parts.isSending.shouldBeTrue()
        parts.set(1, PartState.Running(tag(1), PART_SIZE))
        parts.isRunning.shouldBeTrue()
        parts.isSending.shouldBeFalse()
        parts.set(1, PartState.Uploaded("\"etag-1\""))
        parts.set(2, PartState.Uploaded("\"etag-2\""))
        parts.isRunning.shouldBeFalse()
        parts.isSending.shouldBeFalse()
        parts.isStopping.shouldBeFalse()
        parts.sentBytes shouldBe 0
        parts.uploadedBytes shouldBe 3 * PART_SIZE
        parts.allUploaded.shouldBeTrue()
        parts.unsettledNumbers.shouldBeEmpty()
        parts.uploadedParts.map { it.number } shouldBe listOf(1, 2, 3)
    }

    @Test
    fun `the deadline is the earliest backoff or stopped attempt's bound`() {
        // Given: three parts
        val parts = parts(3 * PART_SIZE)
        parts.deadline.shouldBeNull()

        // When: part 1 runs, part 2 backs off until 50, part 3's stopped attempt is bound at 30
        parts.set(1, PartState.Running(tag(1), 0))
        parts.set(2, PartState.BackingOff(50))
        parts.set(3, PartState.Stopping(tag(3), 30))

        // Then: 30, then 50 once part 3 is pending, then none once part 2 is
        parts.deadline shouldBe 30
        parts.set(3, PartState.Pending)
        parts.deadline shouldBe 50
        parts.set(2, PartState.Pending)
        parts.deadline.shouldBeNull()
    }

    @Test
    fun `each attempt of a part has a tag of its own, and a part outside the plan has none`() {
        // Given: two parts
        val parts = parts(2 * PART_SIZE)

        // When / Then: part 1's attempts count up, part 2's on their own, and parts 0 and 3 have no attempts
        parts.beginAttempt(1, id) shouldBe tag(1, 1)
        parts.beginAttempt(1, id) shouldBe tag(1, 2)
        parts.beginAttempt(2, id) shouldBe tag(2, 1)
        parts[1]?.attempts shouldBe 2
        parts.beginAttempt(0, id).shouldBeNull()
        parts.beginAttempt(3, id).shouldBeNull()
        parts[3].shouldBeNull()
    }

    @Test
    fun `a deep copy shares nothing that changes`() {
        // Given: three parts, part 1 running and parts 2 and 3 with spent budgets, which the policy spends in place,
        // part 2 backing off
        val parts = parts(3 * PART_SIZE)
        parts.set(1, PartState.Running(tag(1), MIB))
        parts.set(2, PartState.BackingOff(10))
        checkNotNull(parts[2]).budget.transient = 1
        checkNotNull(parts[3]).budget.throttled = 2
        val before = parts.all

        // When: a copy is changed in every way, its part 3's budget spent in place
        val copy = parts.deepCopy()
        copy.set(1, PartState.Uploaded("\"etag-1\""))
        copy.set(2, PartState.Pending)
        copy.set(3, PartState.Running(tag(3), 2 * MIB))
        copy.beginAttempt(3, id)
        checkNotNull(copy[3]).budget.throttled = 5
        copy.resetBudgets()

        // Then: the original is as it was, its budgets and its indexes too, while the copy has every change; a
        // snapshot of the parts holds copies of the budgets, which a later spend leaves as they were
        parts.all shouldBe before
        parts[2]?.budget shouldBe RetryBudget(transient = 1)
        parts[3]?.budget shouldBe RetryBudget(throttled = 2)
        parts.firstPending shouldBe 3
        parts.sentBytes shouldBe MIB
        parts.uploadedCount shouldBe 0
        parts.deadline shouldBe 10
        copy.firstPending shouldBe 2
        copy.sentBytes shouldBe 2 * MIB
        copy.uploadedCount shouldBe 1
        copy.deadline.shouldBeNull()
        copy[2]?.budget shouldBe full
        checkNotNull(parts[2]).budget.transient = 3
        before[1].budget shouldBe RetryBudget(transient = 1)
    }

    @Test
    fun `a deep copy keeps the counts it was taken with`() {
        // Given: four parts: 1 uploaded, 2 running with 1 MiB sent, 3 stopped, 4 pending
        val parts = parts(4 * PART_SIZE)
        parts.set(1, PartState.Uploaded("\"etag-1\""))
        parts.set(2, PartState.Running(tag(2), MIB))
        parts.set(3, PartState.Stopping(tag(3), 30))

        // When: it is copied, and S3 takes the copy's other three parts
        val copy = parts.deepCopy()
        val counts = Triple(copy.uploadedCount, copy.uploadedBytes, copy.sentBytes)
        val flags = copy.isRunning to copy.isStopping
        val sending = copy.isSending
        val pending = copy.firstPending
        (2..4).forEach { copy.set(it, PartState.Uploaded("\"etag-$it\"")) }

        // Then: the copy starts with the original's counts, one running and one stopped, and holding every part is all
        // uploaded, none running or stopped; the original keeps its own counts
        counts shouldBe Triple(1, PART_SIZE, MIB)
        flags shouldBe (true to true)
        sending.shouldBeTrue()
        pending shouldBe 4
        copy.allUploaded.shouldBeTrue()
        (copy.isRunning to copy.isStopping) shouldBe (false to false)
        copy.isSending.shouldBeFalse()
        copy.sentBytes shouldBe 0
        Triple(parts.uploadedCount, parts.uploadedBytes, parts.sentBytes) shouldBe Triple(1, PART_SIZE, MIB)
        (parts.isRunning to parts.isStopping) shouldBe (true to true)
        parts.isSending.shouldBeTrue()
        parts.allUploaded.shouldBeFalse()
    }

    private fun parts(size: Long) = MultipartParts.of(PartPlan.ofOrNull(size, PART_SIZE))
}
