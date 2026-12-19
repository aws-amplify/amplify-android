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

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.Test

/** A context's users and closed bit in one word (§5.16): who may take a user, and when the SDK clients close. */
class UserCountTest {
    private var idle = 0
    private val count = UserCount { idle++ }

    @Test
    fun `closed with no user, it is idle at once and takes no user after`() {
        // Given: a user taken and given back
        count.acquire() shouldBe true
        count.release()

        // When
        val closed = count.close()

        // Then: this call closed it and ran onIdle, and from then on nothing takes a user and a close does nothing
        closed shouldBe true
        idle shouldBe 1
        count.isClosed shouldBe true
        count.acquire() shouldBe false
        count.close() shouldBe false
        idle shouldBe 1
        count.users shouldBe 0
    }

    @Test
    fun `closed while users hold it, it is idle only when the last gives it back`() {
        // Given: three users
        repeat(3) { count.acquire() shouldBe true }

        // When: it is closed, then each user gives it back
        count.close() shouldBe true
        val idleAfterEach = List(3) {
            count.release()
            idle
        }

        // Then: onIdle ran once, at the last release, and no user was taken after the close
        idleAfterEach shouldBe listOf(0, 0, 1)
        count.acquire() shouldBe false
        count.users shouldBe 0
    }

    @Test
    fun `a holder retains one more user also once it is closed, and the clients wait for both to go back`() {
        // Given: a user held, as a transfer's entry holds one
        count.acquire() shouldBe true

        // When: it is closed, and the holder retains a user for an abort, then gives its own back
        count.close() shouldBe true
        count.retain()
        count.release()

        // Then: the retained user still holds it, so it isn't idle
        count.users shouldBe 1
        idle shouldBe 0

        // When: the retained user goes back
        count.release()

        // Then: idle, once
        count.users shouldBe 0
        idle shouldBe 1
    }

    @Test
    fun `a retain with no user held is a bug that changes nothing, closed or not`() {
        // Given / When / Then: open, then closed, a retain without a user throws and leaves the word as it was
        shouldThrow<IllegalStateException> { count.retain() }.message shouldBe
            "A client context was retained with no user to hold it."
        count.users shouldBe 0
        count.close()
        shouldThrow<IllegalStateException> { count.retain() }
        count.users shouldBe 0
        count.isClosed shouldBe true
        idle shouldBe 1
    }

    @Test
    fun `a release with no user to give back is a bug that changes nothing, closed or not`() {
        // Given / When / Then: open, then closed, a release without a user throws and leaves the word as it was
        shouldThrow<IllegalStateException> { count.release() }.message shouldBe
            "A client context was released more often than it was acquired."
        count.users shouldBe 0
        count.isClosed shouldBe false
        count.close()
        shouldThrow<IllegalStateException> { count.release() }
        count.isClosed shouldBe true
        idle shouldBe 1
    }
}
