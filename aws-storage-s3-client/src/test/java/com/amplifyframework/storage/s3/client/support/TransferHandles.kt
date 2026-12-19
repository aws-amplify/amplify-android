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
package com.amplifyframework.storage.s3.client.support

import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.internal.OperationRef
import com.amplifyframework.storage.s3.client.internal.ReleaseQueue
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferControl
import com.amplifyframework.storage.s3.client.internal.TransferDelivery
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.isTerminal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher

/** A snapshot of a 100-byte transfer in [state], at [bytes] bytes. */
internal fun snapshot(state: S3TransferState, bytes: Long = 0) = S3TransferProgress(bytes, 100, state)

/** A handle with an Int result whose progress flows and results are delivered on [dispatcher]. */
internal fun testHandle(
    dispatcher: CoroutineDispatcher,
    control: TransferControl = RecordingControl(),
    initial: S3TransferProgress = snapshot(S3TransferState.WAITING)
) = TransferHandle<Int>(TransferId.random(), initial, control, TransferDelivery(dispatcher))

/** A control that records every command, with the thread that sent it, and every taken notice, in arrival order. */
internal class RecordingControl : TransferControl {
    /** One command as the control got it; [afterTerminal]: the watched handle's state was terminal by then. */
    data class Sent(val id: TransferId, val command: TransferCommand, val thread: Thread, val afterTerminal: Boolean)

    private val sent = ConcurrentLinkedQueue<Sent>()
    private val count = AtomicInteger()
    private val takenIds = ConcurrentLinkedQueue<TransferId>()

    @Volatile
    private var watched: TransferHandle<*>? = null

    /**
     * Records with each command whether [handle]'s state was terminal: an exact check, since send runs under the
     * handle's lock and finish writes the terminal snapshot under it. Reading the state takes no lock.
     */
    fun watch(handle: TransferHandle<*>) {
        watched = handle
    }

    override fun send(id: TransferId, command: TransferCommand) {
        sent += Sent(id, command, Thread.currentThread(), afterTerminal = watched?.state?.isTerminal == true)
        count.incrementAndGet()
    }

    override fun taken(id: TransferId) {
        takenIds += id
    }

    /** Every command so far, in arrival order. */
    val commands: List<Sent>
        get() = sent.toList()

    /** How many commands have arrived. */
    val commandCount: Int
        get() = count.get()

    /** Every taken notice so far, in arrival order. */
    val taken: List<TransferId>
        get() = takenIds.toList()
}

/**
 * A [ReleaseQueue] whose releases tests make: [release] does at once what a collection does, deterministically. Its
 * next [failingPolls] polls throw, as a bug in a poll would. A test sends an input after a release, so the queue needs
 * no timed poll unless it is [timed], as the GC's is.
 */
internal class ManualReleaseQueue(private val timed: Boolean = false) : ReleaseQueue {
    private val tracked = ConcurrentHashMap<TransferId, Ref>()
    private val released = ConcurrentLinkedQueue<TransferId>()

    override val needsTimedPoll: Boolean
        get() = timed

    /** How many of the next polls throw. */
    val failingPolls = AtomicInteger()

    /** What the next track throws, as a bug would, then null again; a test seam for listTransfers' defect path. */
    @Volatile
    var trackFailure: (() -> Throwable)? = null

    override fun track(id: TransferId, operation: S3Operation<*>): OperationRef {
        trackFailure?.let { failure ->
            trackFailure = null
            throw failure()
        }
        return Ref(id, operation).also { tracked[id] = it }
    }

    override fun poll(): List<TransferId> {
        if (failingPolls.getAndUpdate { maxOf(it - 1, 0) } > 0) error("The test release queue failed on purpose.")
        return buildList { while (true) add(released.poll() ?: break) }
    }

    /** Releases transfer [id]'s operation as a collection would: its reference reads null, and one poll reports it. */
    fun release(id: TransferId) {
        val ref = tracked.remove(id) ?: return
        ref.operation = null
        released += id
    }

    // Holds its operation strongly, so only release() lets go of it, whatever the GC does.
    private class Ref(override val id: TransferId, operation: S3Operation<*>) : OperationRef {
        @Volatile
        var operation: S3Operation<*>? = operation

        override fun get() = operation
    }
}
