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
package com.amplifyframework.storage.s3.client.internal

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The state behind one [S3Operation]: the transfer's one result, its progress snapshots and its commands. The
 * coordinator publishes snapshots and finishes it; the first finish wins (T1), and after it snapshots and commands
 * change nothing. Its lock guards only the latch, which stores the result and the final snapshot, the command hand-off
 * and the taken notice, so no app code runs under it; suspended waiters and collectors resume only through [delivery]
 * (T10).
 */
internal class TransferHandle<T : Any>(
    val id: TransferId,
    initial: S3TransferProgress,
    private val control: TransferControl,
    private val delivery: TransferDelivery
) {
    private val lock = ReentrantLock()

    // Guarded by lock: true from the first finish on.
    private var finished = false

    // Guarded by lock: true once a result() call has told the control, or a listing's hand-out marked it.
    private var taken = false

    // Written with the latch, before the final snapshot, so a caller that sees the terminal state reads it.
    @Volatile
    private var stored: Result<T, AmplifyS3Exception>? = null

    // No parent job, so a cancelled waiter never cancels it; it resumes the waiters that suspended before the finish.
    private val outcome = CompletableDeferred<Result<T, AmplifyS3Exception>>()

    // Once terminal, the value stays: finish writes it under the lock, and publish never replaces it.
    private val snapshots = MutableStateFlow(initial)

    // Latest first, the terminal snapshot last. Read on the delivery dispatcher, so a write resumes a delivery
    // coroutine, never a collector; conflated, so a slow collector skips ahead.
    private val upstream: Flow<S3TransferProgress> = snapshots
        .transformWhile {
            emit(it)
            !it.state.isTerminal
        }
        .buffer(Channel.CONFLATED)
        .flowOn(delivery.dispatcher)

    /** The latest snapshot; once finished, the final one. */
    val snapshot: S3TransferProgress
        get() = snapshots.value

    /** The latest snapshot's state. */
    val state: S3TransferState
        get() = snapshot.state

    /**
     * Whether its result is delivered (D35): a result() call told the control, set before its notice goes, so the
     * notice can be told apart, or a listing's hand-out marked it ([markTaken]).
     */
    val isTaken: Boolean
        get() = lock.withLock { taken }

    /** The progress collectors subscribed now: a test hook, so tests can check that none outlives its collector. */
    val subscriptionCount: Int
        get() = snapshots.subscriptionCount.value

    /** The progress of [owner], its operation, which the flow holds, collected or not, keeping it reachable (G8). */
    fun progress(owner: Any): Flow<S3TransferProgress> = flow {
        emitAll(upstream)
        keepAlive(owner)
    }

    /** Hands [command] to the control under the lock, so commands keep their call order and none follows the finish. */
    fun command(command: TransferCommand) {
        lock.withLock { if (!finished) control.send(id, command) }
    }

    /** Stores a non-terminal [snapshot]; ignored once the terminal one is stored. */
    fun publish(snapshot: S3TransferProgress) {
        require(!snapshot.state.isTerminal) { "A terminal snapshot comes only with finish." }
        // Lock-free, so the pump never waits on a command; a racing finish fails the CAS, and the retry keeps it.
        snapshots.update { if (it.state.isTerminal) it else snapshot }
    }

    /**
     * Latches [result] and its terminal [final] snapshot unless the handle is finished: the first call wins and returns
     * true. From then on result() returns it at once; waiters that suspended before resume in the delivery scope,
     * possibly after this returns.
     */
    fun finish(result: Result<T, AmplifyS3Exception>, final: S3TransferProgress): Boolean {
        require(final.state.isTerminal) { "finish needs a terminal snapshot." }
        lock.withLock {
            if (finished) return false
            finished = true
            stored = result
            snapshots.value = final
        }
        delivery.scope.launch { outcome.complete(result) }
        return true
    }

    /**
     * Marks a finished handle's result delivered, as `listTransfers` does once a call has returned it (D35); a later
     * result() returns it without telling the control. Returns false if a result() call took it first.
     */
    fun markTaken(): Boolean = lock.withLock {
        if (taken) return false
        taken = true
        true
    }

    /**
     * The result: a latched one at once, even to a cancelled caller; otherwise it waits, and a cancelled waiter gets
     * `CancellationException` while the transfer goes on. The control learns of it under the lock before any call
     * returns it, once, unless a listing marked it taken first (D35).
     */
    suspend fun result(): Result<T, AmplifyS3Exception> {
        val result = stored ?: outcome.await()
        lock.withLock {
            if (!taken) {
                taken = true
                control.taken(id)
            }
        }
        return result
    }

    companion object {
        /** A handle finished at creation with [error], at 0 of [totalBytes] bytes, whose controls do nothing. */
        fun <T : Any> failed(
            error: AmplifyS3Exception,
            totalBytes: Long?,
            // A test seam: a lane that never runs shows that the failure needs none.
            delivery: TransferDelivery = TransferDelivery.shared
        ): TransferHandle<T> {
            val final = S3TransferProgress(0, totalBytes, S3TransferState.FAILED)
            val failure = Result.Failure(error)
            return TransferHandle<T>(TransferId.random(), final, NoOpControl, delivery).apply {
                lock.withLock {
                    finished = true
                    stored = failure
                }
                // Nothing can wait for it yet, so it completes here.
                outcome.complete(failure)
            }
        }
    }
}

/** Whether a transfer in this state has its result. */
internal val S3TransferState.isTerminal: Boolean
    get() = when (this) {
        S3TransferState.WAITING, S3TransferState.IN_PROGRESS, S3TransferState.PAUSED -> false
        S3TransferState.COMPLETED, S3TransferState.FAILED, S3TransferState.CANCELLED -> true
    }

/**
 * Uses [owner] after a suspension point, which makes the caller a state machine whose continuation holds [owner] while
 * it is suspended. Not inline, so the call stays; the shared consumer rules keep every captured field under R8.
 */
internal fun keepAlive(owner: Any) {
    System.identityHashCode(owner)
}

/** An operation that has already failed with [error], its one snapshot at 0 of [totalBytes] bytes. */
internal fun <T : Any> failedOperation(error: AmplifyS3Exception, totalBytes: Long? = null) =
    S3Operation(TransferHandle.failed<T>(error, totalBytes))
