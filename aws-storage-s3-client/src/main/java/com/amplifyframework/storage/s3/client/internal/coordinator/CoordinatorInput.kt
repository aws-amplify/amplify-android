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
package com.amplifyframework.storage.s3.client.internal.coordinator

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.StoredTransfer
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.transport.ProgressCounter
import com.amplifyframework.storage.s3.client.internal.work.HoldRun
import java.io.File
import kotlinx.coroutines.CompletableDeferred

/**
 * Everything that reaches a coordinator: its pump applies each in inbox order, one at a time. A hold query's answer is
 * its effect's outcome.
 */
internal sealed interface CoordinatorInput {
    /** A transfer API's new transfer. */
    data class Submit(val request: TransferRequest) : CoordinatorInput

    /**
     * A client registered for the scope while the coordinator runs: a context for transfers no client submitted, as a
     * listing client's is, which its [ListTransfers] binds.
     */
    data class Bind(val context: ServiceContext) : CoordinatorInput

    /** A client was built for the scope: load the store, so transfers of an earlier launch resume (D50). */
    data object WarmStart : CoordinatorInput

    /** The store's records as load [epoch] read them, through the writer, in order with its writes. */
    data class Loaded(val epoch: Int, val result: LoadResult) : CoordinatorInput

    /** The store's records as startup cleanup's re-run [run] read them, in order with the writes (§5.18). */
    data class CleanupRead(val run: Int, val result: LoadResult) : CoordinatorInput

    /**
     * A listTransfers call [token] of [context]'s client, the list trigger (§5.17): it binds [context], and [reply]
     * gets the scope's transfers once WorkManager has answered and the store's load is applied, or what fails the
     * call; it completes off the pump (T10).
     */
    data class ListTransfers(
        val token: Long,
        val context: ServiceContext,
        val reply: CompletableDeferred<Result<List<S3Transfer>, AmplifyS3Exception>>
    ) : CoordinatorInput

    /**
     * Call [token] returned its transfers ([taken]), so the finished ones it was offered are delivered, or gave them up,
     * cancelled, so they stay for the next call; always its last input (§5.17).
     */
    data class ListSettled(val token: Long, val taken: Boolean) : CoordinatorInput

    /** An operation's pause, resume or cancel, in the order the app called them. */
    data class Command(val id: TransferId, val command: TransferCommand) : CoordinatorInput

    /** A `result()` call returned transfer [id]'s result: delivered (D35), if its handle is the transfer's own. */
    data class ResultTaken(val id: TransferId) : CoordinatorInput

    /** Effect [id]'s one result. */
    data class Effect(val id: EffectId, val outcome: EffectOutcome) : CoordinatorInput

    /** Attempt [tag]'s counter changed. */
    data class Progress(val tag: AttemptTag, val counter: ProgressCounter) : CoordinatorInput

    /** The writer finished write [token], saved or not. */
    data class Persisted(val token: StoreToken) : CoordinatorInput

    /** Transfer [id]'s operation was collected. */
    data class Released(val id: TransferId) : CoordinatorInput

    /** The wake of [generation] woke at [now], the clock's monotonic nanoseconds; any other generation's is stale. */
    data class Tick(val generation: Long, val now: Long) : CoordinatorInput

    /** The process's grant changed (§5.8). */
    data class Grant(val state: GrantState) : CoordinatorInput

    /** The process's default network changed (§5.8). */
    data class Network(val state: NetworkState) : CoordinatorInput

    /** A run of the scope's hold work started and attached (§5.9). */
    data class HoldAttached(val run: HoldRun) : CoordinatorInput

    /**
     * [run] ended: [stopped] by WorkManager, with the stop's reason on API 31+; [retried]; or [cancelled] by a
     * cancellation that isn't a stop.
     */
    data class HoldDetached(
        val run: HoldRun,
        val stopped: Boolean,
        val retried: Boolean,
        val cancelled: Boolean,
        val stopReason: Int?
    ) : CoordinatorInput

    /** Enqueue [token]'s operation ended, with its [failure] or null. */
    data class WorkOp(val token: Long, val failure: Throwable?) : CoordinatorInput

    /** Completes [done] once every write queued before it is acknowledged: `quiesce()`. */
    data class Barrier(val done: CompletableDeferred<Unit>) : CoordinatorInput

    /** Completes [reply] with what the coordinator holds now; tests only. */
    data class Snapshot(val reply: CompletableDeferred<CoordinatorSnapshot>) : CoordinatorInput
}

/** A new transfer, as a transfer API submits it. */
internal class TransferRequest(
    val id: TransferId,
    /** The kind its records are written as; null for a transfer that is never persisted: downloadData. */
    val kind: TransferKind?,
    val machine: TransferMachine,
    val handle: HandleRef<*>,
    /** Held strongly until the coordinator takes the transfer in, and only weakly from then on. */
    val operation: S3Operation<*>,
    /**
     * The client that submitted it, whose credentials it runs with, even after that client is closed: the submit takes
     * one of its users, which the transfer holds until its delivery (§5.16).
     */
    val context: ServiceContext,
    /**
     * The record an earlier process saved, for a transfer rebuilt from it: the coordinator goes on from its revision,
     * creation and order, and gives the machine `Bound` with [context] instead of `Start`; its submit takes the user as
     * a bind does, so a client the GC collected fails it closed too (D36). Only tests submit these: reattach builds its
     * entries from the store's load, as Swift's does.
     */
    val rebuilt: TransferRecord? = null
)

/** Identifies one effect in its coordinator. */
@JvmInline
internal value class EffectId(val value: Long)

/** Identifies one store write: the transfer it is of, and its number in its coordinator, from 1. */
internal data class StoreToken(val transfer: TransferId, val write: Long)

/** What a load read. */
internal sealed interface LoadResult {
    /** The store holds its file: these are its unsettled records, oldest first, and the staging directory they need. */
    data class Records(val transfers: List<StoredTransfer>, val stagingDirectory: File? = null) : LoadResult

    /** The store keeps its records in memory for its life, so it has nothing of earlier launches. */
    data class MemoryOnly(val reason: MemoryOnlyReason) : LoadResult

    /**
     * The store can't be opened or read now; the next need asks again. [saved] is false when no store file exists, so
     * nothing an earlier launch saved can wait in it.
     */
    data class Unreadable(val error: AmplifyS3TransferException, val saved: Boolean = true) : LoadResult
}
