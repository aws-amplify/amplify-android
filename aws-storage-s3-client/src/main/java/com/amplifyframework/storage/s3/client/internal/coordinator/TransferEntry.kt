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
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.S3DownloadDataResult
import com.amplifyframework.storage.s3.client.S3DownloadResult
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.OperationRef
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferControl
import com.amplifyframework.storage.s3.client.internal.TransferDelivery
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.machines.AttemptInterruption
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.machines.TransferOutcome
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import java.io.File

/**
 * A transfer its coordinator drives: confined to the pump. It holds the handle strongly until the transfer is
 * delivered and forgotten, the operation weakly, and the submitting client's context strongly, with one of its users,
 * until its delivery (T3), so the transfer keeps its credentials and SDK clients after that client is closed (§5.16);
 * kept past it for listTransfers, it holds neither. One rebuilt from the store has no handle until a listing makes it
 * one, which it then reports to, and no context until a client's binds it, which it then keeps, with one of its users,
 * until its delivery (§5.10).
 */
internal class TransferEntry(
    val id: TransferId,
    /** The kind its records are written as; null for one that is never persisted. */
    val kind: TransferKind?,
    /** Its machine; once its result is kept, untaken, for listTransfers, a [FinishedMachine]. */
    var machine: TransferMachine,
    /** Its handle; null for one rebuilt from the store until its first listing makes it one (§5.17). */
    var handle: HandleRef<*>?,
    /**
     * The context of the client it runs with; null for one rebuilt from the store until a client's binds it, and once
     * its result is kept for listTransfers.
     */
    var context: ServiceContext?,
    /** Its place in the order the coordinator took its transfers in, from 1. */
    val sequence: Long,
    /** When it was submitted, in wall-clock milliseconds: every record it writes carries it. */
    val createdAtMs: Long,
    /** The progress its handle was last given. */
    var reported: S3TransferProgress
) {
    val persisted: Boolean
        get() = kind != null

    /** Its operation, weakly: the same instance until the app lets go of it. */
    var operation: OperationRef? = null

    /** The submission order its records carry: its [sequence], or, rebuilt, the order of the process that made it. */
    var recordSequence: Long = sequence

    /** The revision of its latest write, which the next write goes past. */
    var revision = 0L

    /** The record it last wrote; null until its first write. */
    var record: TransferRecord? = null

    /** The number of its latest write, until the writer acknowledges it. */
    var unacknowledgedWrite: Long? = null

    /** The writes its machine asked to confirm, by number, with their reasons, until each is acknowledged. */
    val confirmations = HashMap<Long, WriteReason>()

    /** Its result, from its machine's Finish on: the handle gets it once its last write is acknowledged (T3). */
    var outcome: TransferOutcome? = null

    /**
     * Whether its handle has its result. D35's delivery is apart: its own handle's `result()` call returning it, or a
     * listing's hand-out, which marks the handle taken; either settles its record in `closeRecord`, as the end of its
     * abort does.
     */
    var deliveredToHandle = false

    /**
     * Whether it still holds the user of [context] its submit took, or, rebuilt from the store, its bind took: given
     * back once, at its delivery (T3), as Swift's coordinator lets go of a transfer's context there, delivered to a
     * handle or kept for listTransfers (§5.16). False for a rebuilt one until it is bound.
     */
    var holdsUser = context != null

    /**
     * Whether it finished with no handle, as one rebuilt from the store may, its result kept for listTransfers, whose
     * first listing of it makes its handle and finishes it at once.
     */
    var resultKept = false

    /**
     * The commands it holds while rebuilt and waiting for a client's context: a resume while it shows paused, and each
     * pause or resume after, in order; heard once bound.
     */
    val heldCommands = mutableListOf<TransferCommand>()

    /** The listTransfers call its finished result is offered to, until that call settles (§5.17); null for none. */
    var offeredTo: Long? = null

    /** Whether its machine threw: it is failed, and given nothing again. */
    var broken = false

    /** The file its machine last said it owns, read after each step while the machine was sound; null for none. */
    var ownedFile: File? = null

    /** Its attempts the coordinator still routes results of, by tag; any other attempt's are stale (T5). */
    val attempts = HashMap<AttemptTag, AttemptState>()

    /** The attempts waiting for a data-request slot, in the order asked; the slot allocator grants them. */
    val slotWants = ArrayDeque<AttemptTag>()

    /** The data-request slots it holds: its running data attempts', and a grant being given (D45). */
    var slotsHeld = 0

    /** How many slots its machine has asked for, so a grant's step that asks for one again is seen (D45). */
    var slotsAsked = 0L

    /** Its control requests waiting for the run gate to open, in the order started (G1). */
    val parked = LinkedHashMap<AttemptTag, AttemptRequest>()

    /** Its machine's deadline as read after its last step, while sound; null for none. */
    var deadline: Long? = null

    /** The time of the `Due` it was last given, until its next event; a deadline at or before it waits (§5.19). */
    var dueAt: Long? = null

    /** The deadline the wake may serve: none while its machine kept one past the `Due` it was given. */
    val activeDeadline: Long?
        get() = deadline?.takeUnless { due -> dueAt?.let { due <= it } == true }

    /** Whether an uncounted failure of it has been logged, which happens once per transfer (D43). */
    var loggedUncounted = false

    /** How the coordinator counts it for the hold (§5.9): runnable once unfinished and not shown paused. */
    var holdCount = HoldCount.NONE

    /** Whether it was cancelled: a control request it sends after that, which the gate would hold, isn't held. */
    var cancelRequested = false

    /** The abort of its own multipart upload, once its machine asks for it: its record waits for it (T4). */
    var abort: AbortState? = null

    /** uploadData's staging effect while it runs, which the coordinator cancels once its machine stops wanting it. */
    var stageEffect: EffectId? = null

    /** uploadData's bytes, while the store's load hasn't yet said whether this process holds the scope's lock (G9). */
    var pendingStage: StagingSource? = null

    /** Whether its last write was its terminal record, after which it writes only that one again, and its delivery. */
    val wroteTerminal: Boolean
        get() = record?.isTerminal == true

    /** A file download's partial file, beside its destination, as its last record names it; null for none. */
    val partialFile: File?
        get() {
            val written = record?.takeIf { it.kind == TransferKind.DOWNLOAD_FILE } ?: return null
            val name = written.partialName ?: return null
            return written.localPath?.parentFile?.let { File(it, name) }
        }
}

/** Where the abort of a failed or cancelled multipart upload's own upload is (T4), which its record waits for. */
internal sealed interface AbortState {
    /** Sent, waiting for the gate or to be sent again, or for another abort of [uploadId] to end. */
    data class Pending(val uploadId: String) : AbortState

    /**
     * S3 aborted the upload, has no such upload, or refused it with `AccessDenied`, which a later try would be too: the
     * record lets go of the upload either way.
     */
    data object Cleared : AbortState

    /** It failed otherwise, and the policy gave up on it: the record keeps the upload ID for startup cleanup. */
    data object Failed : AbortState
}

/** How a transfer counts for the hold (§5.9): a runnable one is unfinished and not shown paused. */
internal enum class HoldCount {
    /** Not runnable. */
    NONE,

    /** Runnable and never persisted: it wants the hold only while the process isn't visible. */
    UNPERSISTED,

    /** Runnable and persisted, with a client's context. */
    PERSISTED,

    /** Rebuilt from the store and runnable, waiting for a client's context: it counts only during a bind wait. */
    WAITING_FOR_CONTEXT
}

/**
 * One attempt in flight: its effect, its request, the run gate it started under, for its countability (G2), and
 * whether the machine stopped it, so its result still follows (T6), or the coordinator cut it short.
 */
internal class AttemptState(val effect: EffectId, val request: AttemptRequest, val start: RunGate) {
    var stopping = false

    /**
     * What the coordinator cut it short with, once the network had been blocked for 2 s (§5.8 rule 2, spike S6); its
     * result still follows, a 2xx that had returned included (T7), anything else as this uncounted interruption.
     */
    var interruption: AttemptInterruption? = null

    /** Neither stopped nor cut short: its progress reaches its machine, and its failure may count. */
    val live: Boolean
        get() = !stopping && interruption == null

    /**
     * Whether a stop or a cancel frees its slot at once: an upload's, so a pause frees it (D45). A download's is freed
     * once its effect has ended, since its copy loop may still write until then (G10).
     */
    val freesSlotAtStop: Boolean
        get() = request is AttemptRequest.Put || request is AttemptRequest.UploadPart
}

/**
 * A transfer's handle, whatever its result type: the coordinator publishes to it, finishes it with an outcome, and
 * lists its transfer with an operation onto it.
 */
internal class HandleRef<T : Any> private constructor(
    val handle: TransferHandle<T>,
    private val unwrap: (TransferValue) -> T?,
    // The kind listTransfers lists its transfer as; null for downloadData's, which is never listed.
    private val listedAs: ((S3Operation<T>) -> S3Transfer.Kind)?
) {
    /** Publishes a non-terminal snapshot. */
    fun publish(progress: S3TransferProgress) = handle.publish(progress)

    /**
     * Whether its result is delivered (D35): this handle's result() told the control, so a taken notice of its ID is
     * its own, or a listing's hand-out marked it.
     */
    val taken: Boolean
        get() = handle.isTaken

    /** Marks the result delivered for a listing's hand-out; false if a result() call took it first. */
    fun markTaken(): Boolean = handle.markTaken()

    /** A new operation onto this handle, for a listing of a transfer whose operation was released. */
    fun newOperation(): S3Operation<T> = S3Operation(handle)

    /** The kind its transfer is listed as, with [operation] onto this handle; null for downloadData's. */
    fun listedKind(operation: S3Operation<*>): S3Transfer.Kind? {
        // Sound: the entry tracks only operations onto this handle, its submit's or a listing's, of its result type.
        @Suppress("UNCHECKED_CAST")
        val own = operation as S3Operation<T>
        return listedAs?.invoke(own)
    }

    /**
     * Fails a handle whose transfer was never taken in, at the bytes and total it shows, without its machine; returns
     * whether this call finished it.
     */
    fun refuse(error: AmplifyS3Exception): Boolean = finish(Result.Failure(error), handle.snapshot)

    /**
     * Finishes the handle with [outcome], its final snapshot at [last]'s bytes and total in the state the result has:
     * completed, cancelled for [AmplifyS3CancelledException], else failed. Returns whether this call finished it.
     */
    fun finish(outcome: TransferOutcome, last: S3TransferProgress): Boolean {
        val result: Result<T, AmplifyS3Exception> = when (outcome) {
            is Result.Success -> unwrap(outcome.data)?.let { Result.Success(it) }
                ?: Result.Failure(CoordinatorErrors.mismatchedResult())
            is Result.Failure -> outcome
        }
        return handle.finish(result, finalSnapshot(result, last))
    }

    companion object {
        /** An uploadFile or uploadData handle. */
        fun upload(handle: TransferHandle<S3UploadResult>) =
            HandleRef(handle, { (it as? TransferValue.Upload)?.result }) { S3Transfer.Kind.Upload(it) }

        /** A downloadFile handle. */
        fun download(handle: TransferHandle<S3DownloadResult>) =
            HandleRef(handle, { (it as? TransferValue.Download)?.result }) { S3Transfer.Kind.Download(it) }

        /** A downloadData handle, never listed. */
        fun data(handle: TransferHandle<S3DownloadDataResult>) =
            HandleRef(handle, { (it as? TransferValue.Data)?.result }, listedAs = null)

        /**
         * A listing's new handle of transfer [id] of [kind], showing [initial]: one rebuilt from the store gets it at
         * its first listing, and a finished one no handle got to hold its result (Swift's `operation(of:)`).
         */
        fun of(
            kind: TransferKind,
            id: TransferId,
            initial: S3TransferProgress,
            control: TransferControl,
            delivery: TransferDelivery
        ): HandleRef<*> = when (kind) {
            TransferKind.UPLOAD_FILE, TransferKind.UPLOAD_DATA ->
                upload(TransferHandle(id, initial, control, delivery))
            TransferKind.DOWNLOAD_FILE -> download(TransferHandle(id, initial, control, delivery))
        }
    }
}

/**
 * The final snapshot of a transfer that ended with [result]: [last]'s bytes and total, completed, cancelled for
 * [AmplifyS3CancelledException], else failed.
 */
internal fun finalSnapshot(result: Result<*, AmplifyS3Exception>, last: S3TransferProgress): S3TransferProgress {
    val state = when (result) {
        is Result.Success -> S3TransferState.COMPLETED
        is Result.Failure ->
            if (result.error is AmplifyS3CancelledException) S3TransferState.CANCELLED else S3TransferState.FAILED
    }
    return S3TransferProgress(last.transferredBytes, last.totalBytes, state)
}

/**
 * What an entry holds in place of its machine once its result is kept, untaken, for listTransfers, whether its handle
 * has it (`deliveredToHandle`) or it finished with none (`resultKept`), as Swift keeps an `UndeliveredTransfer` with no
 * machine: its final snapshot, and nothing it can do.
 */
internal class FinishedMachine(override val progress: S3TransferProgress) : TransferMachine {
    override val deadline: Long?
        get() = null

    override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> = emptyList()

    override fun deepCopy(): TransferMachine = this
}
