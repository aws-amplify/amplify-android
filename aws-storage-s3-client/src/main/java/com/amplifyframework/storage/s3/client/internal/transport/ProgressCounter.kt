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
 */
internal class ProgressCounter(
    val tag: AttemptTag,
    /** The payload's size, which counts are clamped to, since a resent request counts its bytes again; null: none. */
    private val limit: Long?,
    private val post: (ProgressCounter) -> Unit
) {
    private val bytes = AtomicLong()
    private val pending = AtomicBoolean()
    private val response = AtomicReference<ObjectResponse?>(null)
    private val responseTaken = AtomicBoolean()

    /** Adds [count] bytes; a count of 0 or less changes nothing. */
    fun add(count: Long) {
        if (count <= 0) return
        bytes.getAndUpdate { current ->
            val sum = if (current > Long.MAX_VALUE - count) Long.MAX_VALUE else current + count
            limit?.let { minOf(it, sum) } ?: sum
        }
        signal()
    }

    /** Records a download's response, which comes before its body; only the first counts. */
    fun respond(value: ObjectResponse) {
        if (response.compareAndSet(null, value)) signal()
    }

    /** The bytes so far: the pump's read, which clears the pending flag first. */
    fun drain(): Long {
        pending.set(false)
        return bytes.get()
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
