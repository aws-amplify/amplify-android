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

import java.util.concurrent.atomic.AtomicLong

/**
 * A client context's users and its closed bit in one atomic word (§5.16); lock-free and thread-safe. [acquire] takes a
 * user only while the bit is clear, [retain] one more for a holder of one, [close] sets the bit for good, and [onIdle]
 * runs exactly once, in the call that leaves the word closed with no user: [close] itself when no user holds it, else
 * the last [release] after it.
 */
internal class UserCount(private val onIdle: () -> Unit) {
    private val word = AtomicLong()

    /** Whether [close] has run. */
    val isClosed: Boolean
        get() = word.get() and CLOSED != 0L

    /** How many users hold it now. */
    val users: Long
        get() = word.get() and USERS

    /** Takes a user unless it is closed; each true is matched by one [release]. */
    fun acquire(): Boolean {
        while (true) {
            val current = word.get()
            if (current and CLOSED != 0L) return false
            if (word.compareAndSet(current, current + 1)) return true
        }
    }

    /**
     * Takes one more user for a holder of one, closed or not: the held one keeps the word from idle, so this one can't
     * revive it. Each call is matched by one [release].
     *
     * @throws IllegalStateException with no user held, a bug, leaving the word as it was.
     */
    fun retain() {
        while (true) {
            val current = word.get()
            check(current and USERS > 0) { "A client context was retained with no user to hold it." }
            if (word.compareAndSet(current, current + 1)) return
        }
    }

    /**
     * Gives back a user [acquire] or [retain] took; runs [onIdle] if it was the last after [close].
     *
     * @throws IllegalStateException with no user to give back, a bug, leaving the word as it was.
     */
    fun release() {
        while (true) {
            val current = word.get()
            check(current and USERS > 0) { "A client context was released more often than it was acquired." }
            val next = current - 1
            if (word.compareAndSet(current, next)) {
                if (next == CLOSED) onIdle()
                return
            }
        }
    }

    /** Sets the closed bit; returns whether this call set it, and runs [onIdle] if no user holds it. */
    fun close(): Boolean {
        while (true) {
            val current = word.get()
            if (current and CLOSED != 0L) return false
            if (word.compareAndSet(current, current or CLOSED)) {
                if (current == 0L) onIdle()
                return true
            }
        }
    }

    private companion object {
        // The top bit below the sign; the users fill the bits under it, far more than a process can hold.
        const val CLOSED = 1L shl 62
        const val USERS = CLOSED - 1
    }
}
