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

import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.policy.RetryBudget
import com.amplifyframework.storage.s3.client.internal.transport.CompletedPart
import java.util.TreeSet

/** Where one part of a multipart upload is (§5.14). */
internal sealed interface PartState {
    /** Not uploaded, and not being uploaded: it starts once the upload has a data-request slot for it. */
    data object Pending : PartState

    /** Waits until [until], in the clock's nanoseconds, for its next attempt; it holds no slot meanwhile. */
    data class BackingOff(val until: Long) : PartState

    /** Attempt [tag] runs, and has sent [sent] bytes. */
    data class Running(val tag: AttemptTag, val sent: Long) : PartState

    /** Attempt [tag] was stopped, and its result still comes; at [until] it is taken as ended (T6). */
    data class Stopping(val tag: AttemptTag, val until: Long) : PartState

    /** S3 holds it, with this ETag. */
    data class Uploaded(val eTag: String) : PartState
}

/**
 * One part: its number from 1, its place in the source, its state, its attempts and its retry budget, which the policy
 * spends in place (D42).
 */
internal data class Part(
    val number: Int,
    val offset: Long,
    val size: Long,
    val state: PartState,
    /** The attempts begun so far; the next one's tag takes the next number (T5). */
    val attempts: Int,
    val budget: RetryBudget
)

/**
 * A multipart upload's parts, regions of its source and never copies (D47). It indexes the parts in flight, and counts
 * the parts S3 holds and the bytes sent as parts change, so nothing read after every event scans every part: an
 * upload can have 10,000.
 */
internal class MultipartParts private constructor(
    /** The plan the parts follow; null for a source too large for one. */
    val plan: PartPlan?,
    private val parts: Array<Part>,
    // The parts neither pending nor uploaded, by number.
    private val unsettled: TreeSet<Int>,
    // Every part from this number on is pending, and has never left pending.
    private var nextUnstarted: Int,
    // The pending parts below nextUnstarted.
    private val pendingAgain: TreeSet<Int>
) {
    /** How many parts S3 holds. */
    var uploadedCount = 0
        private set

    /** The bytes of the parts S3 holds. */
    var uploadedBytes = 0L
        private set

    /** The bytes the running parts' attempts have sent. */
    var sentBytes = 0L
        private set

    private var running = 0
    private var stopping = 0

    // The running parts whose attempts have bytes left to send.
    private var sending = 0

    val count: Int
        get() = parts.size

    /** Every part, in number order: a copy, each budget copied too, so nothing in it changes. */
    val all: List<Part>
        get() = parts.map { it.copy(budget = it.budget.copy()) }

    /** The lowest-numbered pending part; null for none. */
    val firstPending: Int?
        get() = if (pendingAgain.isEmpty()) nextUnstarted.takeIf { it <= parts.size } else pendingAgain.first()

    /** Whether S3 holds every part. */
    val allUploaded: Boolean
        get() = parts.isNotEmpty() && uploadedCount == parts.size

    val isRunning: Boolean
        get() = running > 0

    /** Whether a running part's attempt has bytes left to send, as its progress reports count them (§5.19). */
    val isSending: Boolean
        get() = sending > 0

    val isStopping: Boolean
        get() = stopping > 0

    /** The earliest end of a backoff or of a stopped attempt's bound; null for none. */
    val deadline: Long?
        get() = unsettled.mapNotNull { number ->
            when (val state = parts[number - 1].state) {
                is PartState.BackingOff -> state.until
                is PartState.Stopping -> state.until
                else -> null
            }
        }.minOrNull()

    /** The parts in flight, backing off or stopped, by number: a copy, so callers may change them as they go. */
    val unsettledNumbers: List<Int>
        get() = unsettled.toList()

    /** The parts S3 holds, in number order, as CompleteMultipartUpload names them. */
    val uploadedParts: List<CompletedPart>
        get() = parts.mapNotNull { part ->
            (part.state as? PartState.Uploaded)?.let { CompletedPart(part.number, it.eTag) }
        }

    /** Part [number], whose budget is the one the policy spends; null outside the plan. */
    operator fun get(number: Int): Part? = parts.getOrNull(number - 1)

    fun set(number: Int, state: PartState) {
        val part = get(number) ?: return
        if (part.state == state) return
        leave(part)
        parts[number - 1] = part.copy(state = state)
        enter(parts[number - 1])
    }

    /** The tag of part [number]'s next attempt of [transfer]'s, which it counts (T5); null for no such part. */
    fun beginAttempt(number: Int, transfer: TransferId): AttemptTag? {
        val part = get(number) ?: return null
        parts[number - 1] = part.copy(attempts = part.attempts + 1)
        return AttemptTag(transfer, number, part.attempts + 1)
    }

    /** Gives every part a full budget, as a resume does (D42). */
    fun resetBudgets() {
        parts.indices.forEach { parts[it] = parts[it].copy(budget = RetryBudget()) }
    }

    /** A copy that shares no mutable state: its parts and their budgets are copies, and its indexes too. */
    fun deepCopy(): MultipartParts = MultipartParts(
        plan,
        Array(parts.size) { parts[it].copy(budget = parts[it].budget.copy()) },
        TreeSet(unsettled),
        nextUnstarted,
        TreeSet(pendingAgain)
    ).also {
        it.uploadedCount = uploadedCount
        it.uploadedBytes = uploadedBytes
        it.sentBytes = sentBytes
        it.running = running
        it.stopping = stopping
        it.sending = sending
    }

    private fun leave(part: Part) {
        val number = part.number
        when (val state = part.state) {
            PartState.Pending -> if (number >= nextUnstarted) {
                // The parts it skips stay pending.
                (nextUnstarted until number).forEach { pendingAgain += it }
                nextUnstarted = number + 1
            } else {
                pendingAgain -= number
            }
            is PartState.Uploaded -> {
                uploadedCount -= 1
                uploadedBytes -= part.size
            }
            is PartState.Running -> {
                sentBytes -= state.sent
                running -= 1
                if (state.sent < part.size) sending -= 1
                unsettled -= number
            }
            is PartState.Stopping -> {
                stopping -= 1
                unsettled -= number
            }
            is PartState.BackingOff -> unsettled -= number
        }
    }

    private fun enter(part: Part) {
        val number = part.number
        when (val state = part.state) {
            PartState.Pending -> if (number < nextUnstarted) pendingAgain += number
            is PartState.Uploaded -> {
                uploadedCount += 1
                uploadedBytes += part.size
            }
            is PartState.Running -> {
                sentBytes += state.sent
                running += 1
                if (state.sent < part.size) sending += 1
                unsettled += number
            }
            is PartState.Stopping -> {
                stopping += 1
                unsettled += number
            }
            is PartState.BackingOff -> unsettled += number
        }
    }

    companion object {
        /** The parts [plan] splits a source into, all pending with a full budget each; none without a plan. */
        fun of(plan: PartPlan?): MultipartParts {
            val parts = Array(plan?.count ?: 0) { index ->
                val planned = checkNotNull(plan?.partOrNull(index + 1))
                Part(
                    planned.number,
                    planned.offset,
                    planned.size,
                    PartState.Pending,
                    attempts = 0,
                    budget = RetryBudget()
                )
            }
            return MultipartParts(plan, parts, TreeSet(), nextUnstarted = 1, pendingAgain = TreeSet())
        }
    }
}
