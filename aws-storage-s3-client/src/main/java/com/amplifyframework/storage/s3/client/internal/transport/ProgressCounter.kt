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

import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * One attempt's progress: the transport adds the bytes it moves, from any thread, and the coordinator's pump reads
 * them. [post] runs only when a change flips the pending flag, and [drain] clears it before it reads, so at most one
 * Progress input per attempt is pending and none is lost (G4).
 *
 * An upload's body can be sent more than once in one attempt: OkHttp writes a replayable body again on a new
 * connection when a pooled one fails. Each write is a pass, which [startPass] begins at 0, and the count is the
 * largest pass so far, clamped to [limit], never the sum of the passes (spike J2), so it never falls: after a partial
 * pass, a resend stays below the payload until it passes that pass; after a whole pass, the count stays at the payload
 * while the resend runs. A count at the payload means handed to the socket, not delivered. A download has one pass.
 */
internal class ProgressCounter(
    val tag: AttemptTag,
    /** The payload's size, which counts are clamped to, since aws-chunked framing is counted too; null: none. */
    private val limit: Long?,
    private val post: (ProgressCounter) -> Unit
) {
    private val pass = AtomicLong()
    private val largest = AtomicLong()
    private val pending = AtomicBoolean()
    private val response = AtomicReference<ObjectResponse?>(null)
    private val responseTaken = AtomicBoolean()

    /** Begins another pass of the same bytes, from 0; the count keeps the largest pass so far. */
    fun startPass() = pass.set(0)

    /**
     * Adds [count] bytes to the current pass; a count of 0 or less changes nothing. Every positive count signals,
     * whether or not the count grows, so a resend keeps reporting while its pass is below the largest.
     */
    fun add(count: Long) {
        if (count <= 0) return
        val sum = pass.updateAndGet { current ->
            if (current > Long.MAX_VALUE - count) Long.MAX_VALUE else current + count
        }
        val clamped = limit?.let { minOf(it, sum) } ?: sum
        largest.accumulateAndGet(clamped, ::maxOf)
        signal()
    }

    /** Records a download's response, which comes before its body; only the first counts. */
    fun respond(value: ObjectResponse) {
        if (response.compareAndSet(null, value)) signal()
    }

    /** The count so far, which never falls: the pump's read, which clears the pending flag first. */
    fun drain(): Long {
        pending.set(false)
        return largest.get()
    }

    /** The response, the first time it is asked for once it has come; null otherwise. */
    fun takeResponse(): ObjectResponse? {
        val value = response.get() ?: return null
        return value.takeIf { responseTaken.compareAndSet(false, true) }
    }

    private fun signal() {
        if (pending.compareAndSet(false, true)) post(this)
    }
}
