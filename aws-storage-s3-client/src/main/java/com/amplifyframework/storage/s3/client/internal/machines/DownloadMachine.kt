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

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3ServiceException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3DownloadDataResult
import com.amplifyframework.storage.s3.client.S3DownloadResult
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.PAUSED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.CoordinatorErrors
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.policy.RetryBudget
import com.amplifyframework.storage.s3.client.internal.policy.RetryClass
import com.amplifyframework.storage.s3.client.internal.policy.RetryDecision
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.policy.plusSaturating
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.DataSink
import com.amplifyframework.storage.s3.client.internal.transport.DownloadSink
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartialFileSink
import java.io.File
import kotlin.time.Instant

/**
 * downloadData's and downloadFile's transfer (§5.14, §5.15): a GetObject of a key, or of a range of it, into its
 * [destination]: downloadData's one array, never persisted (D48), or downloadFile's partial file beside its local file,
 * persisted and renamed onto it at the end.
 * - An invalid range fails it before anything else, and a file download's relative path next; then its path resolves
 *   once, with the identity ID provider of the client that submitted it.
 * - Each attempt is one GetObject with a data-request slot (D45). The first asks for the range as given and pins the
 *   ETag of its first 2xx; each later one asks for the rest, `bytes=<first + n>-<last or empty>`, with `If-Match` on
 *   the pin, where n is the bytes kept, which a pause, a stop and a failure all keep (MC 19). With no pin, nothing kept
 *   can be checked, so it asks for the range again; with every byte kept that the pinned response gives, when that
 *   response holds the transfer's bytes as a paused attempt's 2xx must, it asks for nothing, and the data is finished.
 * - downloadData's sink holds at most its ceiling, the device's for one download (gate S15): an array whose peak, with
 *   the one it copies from, would pass it fails downloadData with [AmplifyS3ValidationException] before it is
 *   allocated, as does an `OutOfMemoryError` in an attempt while the sink has an array, the copy's, the SDK's or the
 *   credentials provider's; neither is retried. A file download's partial has no ceiling.
 * - A 2xx is taken only where [placement] puts it, and its body only if it is as long as the response says, as Swift's
 *   checks go: a whole object's running first attempt takes any 2xx and body, and a 206 without `Content-Range` any
 *   body. A resumed attempt's that isn't the transfer's bytes from where it asked, or would run past its range by its
 *   headers, or its 416, starts the range again from its first byte, uncounted, still pinned; a running ranged first
 *   attempt's fails with [AmplifyS3ServiceException]. One of another ETag, or a 412, starts the range again once
 *   without the pin, and the next time fails.
 * - A size above [DataSink.MAXIMUM_SIZE] that a response gives fails downloadData with [AmplifyS3ValidationException]
 *   before anything is allocated, as an `OutOfMemoryError` where the sink allocates does (D48).
 * - A failure is retried as the retry policy says, from what the attempt kept; a resume starts a new budget. A block's
 *   cut asks again at once, uncounted, behind the closed gate, from what the attempt kept, which a stop of the hold run
 *   checkpoints for a file download, before the cut reports or after; a gate change is ignored in every phase, as no
 *   stall watchdog runs for a download (§5.19).
 * - A pause stops the attempt, whose report decides: a 2xx that already came wins if it holds the range, a whole
 *   object's too (T7), else the download stays paused, or goes on, from the range's first byte; without a 2xx, its
 *   bytes stay for the resume. Once the body is in, the sink makes it durable: downloadData's cuts its array to it, and
 *   a cancel, as anywhere, ends that download at once; a pause then is a no-op.
 * - No attempt starts before the one before it has reported (G10), so the sink's first n bytes stay the pinned ones.
 * - A file download (§5.15) writes its record once its key is known, and at a pause, a resume, a 412 restart, a
 *   checkpoint, its move and its end (§5.11); its first request waits until that first record is saved and its local
 *   file checked, once per process. The free space is checked after its first response. A checkpoint, an fsync and a
 *   write of the bytes it made durable, comes at most once per 8 MiB, at a pause, and at a stop of the hold run, for
 *   any bytes past the last ([holdStopped]). Once every byte is in, the move puts it in place: an fsync, the record
 *   saved as `moving`, then one rename. A pause then is a no-op, and a cancel waits for the move: a rename that
 *   succeeds completes the download, and one that fails, or a partial found short, unopenable or not durable, ends it
 *   cancelled. Any other end waits for the attempt and checkpoint that may still write the partial, deletes the
 *   partial, then writes the terminal record; a cancel writes that record first, so no rebuild resumes it. A partial
 *   found shorter than the bytes kept, as when something cut or deleted it, goes on from what it holds; one the app may
 *   no longer open, found by an attempt or by the move's fsync, an empty object's too, goes on from 0 under the next
 *   partial name, which a confirmed record names before any attempt makes the file, the old file deleted if it can be
 *   (spike S13). A rebuilt download, from its record ([rebuilt]), waits for its client's context, but one saved paused
 *   wants none until a resume, and one that ends first none ([wantsContext]); once bound it goes on from its
 *   checkpoint, a partial without a pin from 0, and a `moving` one, whose repair is part of its move, completes if its
 *   rename was made, else moves.
 * - Two departures from [TransferMachine]'s rules: the sink is the transfer's, which a copy shares, and downloadData's
 *   finish reads it, once its checkpoint is in and no effect writes it.
 */
internal class DownloadMachine private constructor(
    val id: TransferId,
    private val path: S3Path,
    private val scope: ScopeKey,
    private val accelerate: Boolean,
    private val range: S3ByteRange?,
    // The transfer's bytes: the coordinator's effects write them, and only downloadData's finish reads them, once none
    // does. A file download's is replaced by its next partial file's when the app may no longer open its partial.
    private var destination: DownloadDestination,
    private var phase: Phase,
    private var key: String?,
    private var attempt: Int,
    private var budget: RetryBudget,
    private var pin: String?,
    private var restarted: Boolean,
    private var kept: Long,
    // The transfer's bytes as the last response taken gives their number, the pinned version's, if that response holds
    // them as a paused attempt's 2xx must (T7); null without one.
    private var pinnedSize: Long?,
    private var transferred: Long,
    private var total: Long?,
    private var item: S3Item?,
    // A file download's own state; null for downloadData.
    private val file: FileState?
) : TransferMachine {
    constructor(
        id: TransferId,
        path: S3Path,
        scope: ScopeKey,
        accelerate: Boolean,
        range: S3ByteRange?,
        sink: DataSink = DataSink()
    ) : this(
        id = id,
        path = path,
        scope = scope,
        accelerate = accelerate,
        range = range,
        destination = DownloadDestination.Memory(sink),
        phase = Phase.Idle,
        key = null,
        attempt = 0,
        budget = RetryBudget(),
        pin = null,
        restarted = false,
        kept = 0,
        pinnedSize = null,
        transferred = 0,
        // A closed range has its size from the start; a range from an offset, like none, waits for S3's.
        total = range?.size,
        item = null,
        file = null
    )

    private val sink: DownloadSink
        get() = destination.sink

    /**
     * The bytes received, which never decrease (T9), out of the range's size, or the fewer bytes S3 sends for a range
     * past the object's end, or the size a response gives without a closed range; never out of fewer than the bytes
     * received, which a version the download started over from may have taken past the result's size. `PAUSED` from a
     * pause until its resume, also while the stopped attempt reports; `IN_PROGRESS` while an attempt runs, before its
     * first byte too, and while its data is finished or its file moved, a `moving` record's repair included; `WAITING`
     * otherwise.
     */
    override val progress: S3TransferProgress
        get() = S3TransferProgress(transferred, total, state)

    override val deadline: Long?
        get() = (phase as? Phase.BackingOff)?.until

    // Only while waiting for its bind: rebuilt paused, or ending, its bind would save and send nothing.
    override val wantsContext: Boolean
        get() = phase is Phase.Reattaching

    private val state: S3TransferState
        get() = when (val current = phase) {
            Phase.Idle, is Phase.WaitingForSlot, is Phase.BackingOff -> WAITING
            is Phase.Resolving -> if (current.paused) PAUSED else WAITING
            is Phase.CheckingDestination -> when {
                current.paused -> PAUSED
                repairingMove -> IN_PROGRESS
                else -> WAITING
            }
            is Phase.Reattaching -> when {
                current.paused -> PAUSED
                current.moving -> IN_PROGRESS
                else -> WAITING
            }
            is Phase.Running, is Phase.Finishing, is Phase.Moving, is Phase.Repairing -> IN_PROGRESS
            is Phase.Stopping -> current.then.shown
            Phase.Paused -> PAUSED
            is Phase.Ending -> current.shown
            is Phase.Finished -> current.state
        }

    override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> {
        if (phase is Phase.Finished) return NONE
        return when (event) {
            TransferEvent.Start -> start()
            is TransferEvent.Command -> command(event.command)
            is TransferEvent.Resolved -> resolved(event.key)
            is TransferEvent.ResolveFailed -> if (phase is Phase.Resolving) fail(event.error) else NONE
            is TransferEvent.SlotGranted -> slotGranted(event.tag)
            is TransferEvent.AttemptStarted -> responded(event.tag, event.response)
            is TransferEvent.Progress -> progressed(event.tag, event.bytes)
            is TransferEvent.AttemptEnded -> ended(event.tag, event.outcome, event.countable, context)
            is TransferEvent.Checkpointed ->
                if (event.unopenable) checkpointUnopenable(event.tag) else checkpointed(event.tag, event.bytes)
            is TransferEvent.CheckpointFailed -> checkpointFailed(event.tag, event.error)
            TransferEvent.Due -> due(context)
            is TransferEvent.Fail -> fail(event.error)
            // Only an upload's watchdog follows the gate (§5.19): ignored in every phase, a file download's too.
            is TransferEvent.GateChanged -> NONE
            // A file download's; downloadData is never in their phases.
            is TransferEvent.Bound -> bound()
            TransferEvent.DestinationChecked -> destinationChecked()
            is TransferEvent.DestinationFailed -> destinationFailed(event.error)
            is TransferEvent.SpaceChecked -> spaceChecked(event.availableBytes)
            is TransferEvent.Inspected -> repaired(event.source.size)
            is TransferEvent.InspectFailed -> repaired(null)
            is TransferEvent.Saved -> saved(event.reason)
            is TransferEvent.Moved -> moved(event.size)
            is TransferEvent.MoveFailed -> moveFailed(event.error)
            is TransferEvent.PartialDeleted -> partialDeleted()
            // Only uploadData stages.
            is TransferEvent.Staged, is TransferEvent.StageFailed, TransferEvent.StageSkipped -> NONE
        }
    }

    // The sink is the transfer's, shared: a copy answers what-if questions, and its actions are never carried out.
    override fun deepCopy(): TransferMachine = DownloadMachine(
        id = id,
        path = path,
        scope = scope,
        accelerate = accelerate,
        range = range,
        destination = destination,
        phase = phase,
        key = key,
        attempt = attempt,
        budget = budget.copy(),
        pin = pin,
        restarted = restarted,
        kept = kept,
        pinnedSize = pinnedSize,
        transferred = transferred,
        total = total,
        item = item,
        file = file?.copy()
    )

    // A stop of the hold run (§5.9): a file download on its way saves what it kept past its last checkpoint now,
    // however little, as the process may be killed before its next 8 MiB, what an attempt a block cut short kept
    // included, reported or not; a paused one saved it at its pause.
    override fun holdStopped(): List<TransferAction> = when (phase) {
        is Phase.Running, is Phase.WaitingForSlot, is Phase.BackingOff -> maybeCheckpoint(forced = true)
        else -> NONE
    }

    private fun start(): List<TransferAction> {
        if (phase != Phase.Idle) return NONE
        // Before the path, so an invalid range or local file asks no identity ID provider (§4.7).
        range?.let(DownloadErrors::invalidRange)?.let { return fail(it) }
        localFile?.takeUnless { it.local.isAbsolute }?.let { return fail(DownloadErrors.relativeLocal()) }
        phase = Phase.Resolving(paused = false)
        return listOf(TransferAction.ResolveKey(path))
    }

    private fun command(command: TransferCommand): List<TransferAction> = when (command) {
        TransferCommand.PAUSE -> pause()
        TransferCommand.RESUME -> resume()
        // downloadData's ends at once, its attempt or want cancelled by the coordinator, its sink with the transfer; a
        // file download's is saved at once, then waits for what writes its partial, which it then deletes; once every
        // byte is in, the move decides.
        TransferCommand.CANCEL -> fail(DownloadErrors.cancelled())
    }

    private fun pause(): List<TransferAction> {
        // A `moving` record's repair is part of its move, which a pause doesn't stop.
        if (repairingMove) return NONE
        when (val current = phase) {
            is Phase.Resolving -> phase = current.copy(paused = true)
            // Saved paused at once, as the handle shows it (Swift parity), and paused once checked.
            is Phase.CheckingDestination -> if (!current.paused) {
                phase = current.copy(paused = true)
                return persist(WriteReason.PAUSED)
            }
            is Phase.Reattaching -> phase = current.copy(paused = true)
            is Phase.WaitingForSlot -> {
                phase = Phase.Paused
                return listOf(TransferAction.CancelAttempt(current.tag)) + persist(WriteReason.PAUSED) +
                    maybeCheckpoint()
            }
            // Its report decides: its 2xx wins if it holds the range (T7), else it is paused from the range's first
            // byte; without one, with what it kept. A file download is saved paused at once, and checkpointed after.
            is Phase.Running -> {
                phase = Phase.Stopping(current.attempt, AfterStop.PAUSE)
                return listOf(TransferAction.StopAttempt(current.attempt.tag)) + persist(WriteReason.PAUSED)
            }
            is Phase.Stopping -> {
                val then = current.then.paused()
                phase = current.copy(then = then)
                if (then != current.then) return persist(WriteReason.PAUSED)
            }
            is Phase.BackingOff -> {
                phase = Phase.Paused
                return persist(WriteReason.PAUSED) + maybeCheckpoint()
            }
            // The data's last step and the move, which a pause doesn't stop (T7); before the start, or at the end,
            // there is nothing to pause.
            Phase.Idle, Phase.Paused, is Phase.Repairing, is Phase.Finishing, is Phase.Moving, is Phase.Ending,
            is Phase.Finished -> Unit
        }
        return NONE
    }

    private fun resume(): List<TransferAction> {
        when (val current = phase) {
            is Phase.Resolving -> phase = current.copy(paused = false)
            is Phase.CheckingDestination -> if (current.paused) {
                phase = current.copy(paused = false)
                return persist(WriteReason.RESUMED)
            }
            is Phase.Reattaching -> phase = current.copy(paused = false)
            is Phase.Stopping -> if (current.then.shown == PAUSED) {
                budget = RetryBudget()
                phase = current.copy(then = current.then.resumed())
                return persist(WriteReason.RESUMED)
            }
            Phase.Paused -> {
                budget = RetryBudget()
                val next = beginAttempt()
                return persist(WriteReason.RESUMED) + next
            }
            Phase.Idle, is Phase.Repairing, is Phase.WaitingForSlot, is Phase.Running, is Phase.BackingOff,
            is Phase.Finishing, is Phase.Moving, is Phase.Ending, is Phase.Finished -> Unit
        }
        return NONE
    }

    // The key is known: a file download's first record, which makes it listable (§5.11), confirmed, as its first
    // request waits for it; then its attempts.
    private fun resolved(key: String): List<TransferAction> {
        val current = phase as? Phase.Resolving ?: return NONE
        this.key = key
        if (current.paused) {
            phase = Phase.Paused
            return persist(WriteReason.KEY_RESOLVED, confirm = true)
        }
        val next = beginAttempt()
        return persist(WriteReason.KEY_RESOLVED, confirm = true) + next
    }

    // The next attempt waits for a slot, once a file download's local file is checked in this process and the record
    // that names its partial saved, its first or its next partial's, so no partial is made that no record names
    // (§5.22); with no pin, nothing kept can be checked, so it asks for the range again. With every byte of the pinned
    // version kept, by the size a response that holds them gave, as a stop after the last one counted leaves them,
    // nothing is left to ask for; with more, a body longer than its response said, the range starts again.
    private fun beginAttempt(): List<TransferAction> {
        if (key == null) {
            phase = Phase.Resolving(paused = false)
            return listOf(TransferAction.ResolveKey(path))
        }
        val local = localFile
        if (local != null && !(fileState.destinationChecked && fileState.recordSaved)) {
            phase = Phase.CheckingDestination(paused = false)
            // Its check runs beside the first record's write; one already done isn't asked again.
            return if (fileState.destinationChecked) NONE else listOf(TransferAction.CheckDestination(local.local))
        }
        attempt += 1
        val tag = AttemptTag(id, 0, attempt)
        // A `moving` record's partial, still there, held every byte at its moving write: it is made durable and moved
        // again, pinned or not, since no request is left to check a version against (§5.22).
        file?.movedSize?.let { size ->
            file.movedSize = null
            return finishing(tag, size)
        }
        if (pin == null) kept = 0
        val size = listOfNotNull(pinnedSize, range?.size).minOrNull()
        if (pin != null && size != null && kept >= size) {
            if (kept == size) return finishing(tag, size)
            kept = 0
        }
        phase = Phase.WaitingForSlot(tag)
        return listOf(TransferAction.WantSlot(tag))
    }

    private fun slotGranted(tag: AttemptTag): List<TransferAction> {
        if ((phase as? Phase.WaitingForSlot)?.tag != tag) return NONE
        val key = key ?: return beginAttempt()
        val asked = when {
            kept == 0L -> range
            range == null -> S3ByteRange.From(kept)
            else -> range.after(kept)
        }
        // A resumed range holds no more than Swift's resumedRangeLimit allows: a closed range's size, or the size its
        // pinned response gave for one from an offset.
        val limit = if (kept > 0 && range != null) range.size ?: pinnedSize else null
        val attempt = Attempt(tag, from = kept, asked = asked, ifMatch = pin, limit = limit)
        phase = Phase.Running(attempt)
        val request = GetRequest(ObjectTarget(scope, key, accelerate), asked, pin)
        val get = AttemptRequest.Get(
            request,
            sink,
            from = kept,
            expected = asked?.size,
            wholeObject = range == null,
            limit = limit
        )
        file?.let {
            // From here the partial may be there, and this attempt may write it until it reports.
            it.inFlight = tag
            it.partialMayExist = true
        }
        return listOf(TransferAction.StartAttempt(tag, get))
    }

    private fun responded(tag: AttemptTag, response: ObjectResponse): List<TransferAction> {
        val current = phase as? Phase.Running ?: return NONE
        val attempt = current.attempt
        if (attempt.tag != tag || attempt.base != null) return NONE
        return when (val verdict = take(attempt, response, running = true, paused = false)) {
            is Verdict.Taken -> {
                phase = Phase.Running(verdict.attempt)
                askForSpace(verdict.attempt, response)
            }
            is Verdict.Refused -> verdict.actions
        }
    }

    /**
     * Takes [response], [attempt]'s 2xx, where [placement] puts it: the first one pins its ETag, and the object, the
     * total and the size cap come from it, and the transfer's size if it holds the transfer's bytes as T7 reads them.
     * Otherwise the range starts again, or the download fails, as the class says; a [running] attempt is stopped
     * first, so it reports before another starts (G10), then it waits [paused] or not.
     */
    private fun take(attempt: Attempt, response: ObjectResponse, running: Boolean, paused: Boolean): Verdict {
        val where = placement(
            response,
            attempt.asked,
            attempt.ifMatch,
            attempt.from,
            wholeObject = range == null,
            limit = attempt.limit
        )
        val placed = when (where) {
            is Placement.At -> where
            Placement.OtherVersion ->
                return Verdict.Refused(changed(attempt, running, paused, DownloadErrors.changed(response.status)))
            Placement.Misplaced -> return Verdict.Refused(misplaced(attempt, response.status, running, paused))
        }
        val size = response.bodyLength?.let { placed.base.plusSaturating(it) }
        // Only an array has a most size; a file has the volume's free space, checked once the response is taken.
        if (file == null && size != null && size > DataSink.MAXIMUM_SIZE) {
            return Verdict.Refused(fail(DataSink.tooLarge(size)))
        }
        if (pin == null) pin = response.eTag
        // A whole object's part, which its first attempt takes as Swift's does, isn't every byte: a resume after the
        // part's last byte asks for the rest, as Swift's resume data does, rather than finishing with the part.
        pinnedSize = size?.takeIf { held(attempt, response) is Placement.At }
        key?.let { item = response.toItem(it) }
        size?.let { total = maxOf(it, transferred) }
        return Verdict.Taken(attempt.copy(base = placed.base))
    }

    // Where [response] puts its body if it holds the transfer's bytes as a paused attempt's 2xx must (T7), as Swift's
    // pausedTaskFinished checks it: a whole object's first attempt read as one asked from byte 0.
    private fun held(attempt: Attempt, response: ObjectResponse): Placement = placement(
        response,
        attempt.asked ?: S3ByteRange.From(0),
        attempt.ifMatch,
        attempt.from,
        wholeObject = range == null,
        limit = attempt.limit
    )

    // Not the transfer's bytes from where it asked, or more than its range holds: a resumed attempt asks again from the
    // range's first byte; a first one's endpoint ignored the range.
    private fun misplaced(attempt: Attempt, status: Int, running: Boolean, paused: Boolean): List<TransferAction> =
        if (attempt.from > 0) startAgain(attempt, running, paused) else fail(DownloadErrors.notTheRange(status))

    // The object changed: the range starts again once from its first byte, with no pin, which a file download saves
    // (restarted, no bytes, no pin) before its next attempt cuts the partial; the next time it fails.
    private fun changed(
        attempt: Attempt,
        running: Boolean,
        paused: Boolean,
        error: AmplifyS3Exception
    ): List<TransferAction> {
        if (restarted) return fail(error)
        restarted = true
        pin = null
        pinnedSize = null
        val next = startAgain(attempt, running, paused)
        return persist(WriteReason.OBJECT_CHANGED) + next
    }

    // The range again from its first byte, uncounted, once a running attempt has reported; nothing of the partial is
    // durable from then on, as the next attempt cuts it to 0, and a checkpoint in flight no longer counts.
    private fun startAgain(attempt: Attempt, running: Boolean, paused: Boolean): List<TransferAction> {
        kept = 0
        file?.let {
            it.checkpointed = 0
            it.checkpointing = null
            it.checkpointWanted = false
            it.checkpointForced = false
        }
        if (running) {
            phase = Phase.Stopping(attempt, if (paused) AfterStop.RESTART_PAUSED else AfterStop.RESTART)
            return listOf(TransferAction.StopAttempt(attempt.tag))
        }
        return next(paused)
    }

    // Its bytes count once its response is taken; they never decrease, as its counter's never do. A file download's
    // checkpoint comes once 8 MiB more of them are in.
    private fun progressed(tag: AttemptTag, bytes: Long): List<TransferAction> {
        val current = phase as? Phase.Running ?: return NONE
        val attempt = current.attempt
        val base = attempt.base
        if (attempt.tag != tag || base == null || bytes <= attempt.bytes) return NONE
        phase = Phase.Running(attempt.copy(bytes = bytes))
        received(base.plusSaturating(bytes))
        return maybeCheckpoint()
    }

    private fun ended(
        tag: AttemptTag,
        outcome: AttemptOutcome,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> {
        // Its effect has ended, so it writes the partial no more.
        val reported = file?.inFlight == tag
        if (reported) fileState.inFlight = null
        return when (val current = phase) {
            is Phase.Running -> if (current.attempt.tag == tag) {
                runningEnded(current.attempt, outcome, countable, context)
            } else {
                NONE
            }
            is Phase.Stopping -> if (current.attempt.tag == tag) {
                stoppedEnded(current.attempt, current.then, outcome)
            } else {
                NONE
            }
            is Phase.Ending -> if (reported) endingStep() else NONE
            else -> NONE
        }
    }

    private fun runningEnded(
        attempt: Attempt,
        outcome: AttemptOutcome,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> = when (outcome) {
        is AttemptOutcome.Get -> got(attempt, outcome.result, paused = false)
        is AttemptOutcome.Failed -> failed(attempt, outcome, countable, context)
        // Only a stopped attempt is interrupted, and nothing else ends a GetObject: ask again from what it kept.
        else -> {
            kept = attempt.kept
            beginAttempt()
        }
    }

    // Its body is in the sink, taken as at its response if it wasn't yet, and kept if as long as the response says, as
    // Swift's holdsBytes checks, but for a whole object's first attempt and a 206 without `Content-Range`; then the
    // sink makes it durable.
    private fun got(attempt: Attempt, result: GetOutcome, paused: Boolean): List<TransferAction> {
        val taken = if (attempt.base == null) {
            when (val verdict = take(attempt, result.response, running = false, paused = paused)) {
                is Verdict.Taken -> verdict.attempt
                is Verdict.Refused -> return verdict.actions
            }
        } else {
            attempt
        }
        if (attempt.asked != null && !result.response.holdsBody(result.bytes)) {
            return misplaced(taken, result.response.status, running = false, paused = paused)
        }
        return finishing(attempt.tag, (taken.base ?: taken.from).plusSaturating(result.bytes))
    }

    // The data's last step, with all [size] of its bytes in the sink: downloadData's cuts its array to them, and a
    // file download's partial is made durable, off the pump.
    private fun finishing(tag: AttemptTag, size: Long): List<TransferAction> {
        kept = size
        received(size)
        phase = Phase.Finishing(tag, size)
        file?.let {
            // This checkpoint is the one that counts now; one in flight before it no longer does.
            it.checkpointing = tag
            it.checkpointWanted = false
            it.checkpointForced = false
        }
        return listOf(TransferAction.Checkpoint(tag, sink, size))
    }

    private fun failed(
        attempt: Attempt,
        failure: AttemptOutcome.Failed,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> {
        // What its body wrote of the pinned version stays for the next attempt (MC 19).
        kept = attempt.kept
        (failure.error as? PartialFileShortened)?.let { return shortened(it.held) }
        if (failure.error is PartialFileUnopenable) return unopenable(paused = false)
        return when (RetryPolicy.classify(failure)) {
            // The pin no longer matches: the object changed (§5.14).
            RetryClass.PRECONDITION_FAILED -> if (attempt.ifMatch != null) {
                changed(attempt, running = false, paused = false, RetryPolicy.mapped(failure, S3Action.DOWNLOAD))
            } else {
                retried(failure, countable, context)
            }
            // A resumed offset past the end: every byte kept of a version whose size no response gave, or an endpoint
            // that checks the range before If-Match, as S3 doesn't. The range again, still pinned, whose 412 tells.
            RetryClass.RANGE_NOT_SATISFIABLE -> if (attempt.from > 0) {
                startAgain(attempt, running = false, paused = false)
            } else {
                retried(failure, countable, context)
            }
            else -> retried(failure, countable, context)
        }
    }

    // The partial holds only [held] of the bytes kept, which its attempt found before sending anything: the rest is
    // asked for again from there, still pinned, uncounted, as a rebuild goes on from min(checkpoint, length) (§5.15).
    private fun shortened(held: Long): List<TransferAction> {
        kept = minOf(kept, held)
        file?.let { it.checkpointed = minOf(it.checkpointed, held) }
        return beginAttempt()
    }

    // The partial is there, but its attempt, or the move's fsync, found that the app may no longer open it, as a device
    // crash leaves a shared folder's (spike S13, 2b): as one holding nothing, the download goes on from 0, uncounted
    // and still pinned, but under the next partial name, which a confirmed record names before any attempt makes the
    // file; the old file is deleted if it can be, and only an end waits for that. Its next attempt waits for that
    // record, [paused] or not; a checkpoint in flight, of the old file, no longer counts.
    private fun unopenable(paused: Boolean): List<TransferAction> {
        val state = fileState
        val old = checkNotNull(localFile)
        kept = 0
        state.checkpointed = 0
        state.checkpointing = null
        state.checkpointWanted = false
        state.checkpointForced = false
        state.recordSaved = false
        state.oldDeletes += 1
        destination = old.next(id)
        phase = Phase.CheckingDestination(paused)
        return listOf(TransferAction.DeletePartial(old.partial)) + persist(WriteReason.RESTARTED, confirm = true)
    }

    private fun retried(failure: AttemptOutcome.Failed, countable: Boolean, context: MachineContext) =
        when (val decision = context.retry.decide(failure, S3Action.DOWNLOAD, countable, budget)) {
            RetryDecision.RetryNow -> beginAttempt()
            is RetryDecision.RetryAfter -> {
                phase = Phase.BackingOff(context.now.plusSaturating(decision.delay))
                NONE
            }
            is RetryDecision.Fail -> fail(decision.error)
        }

    // A stopped attempt's report: a pause's 2xx wins if it holds the range (T7), else it is paused, or resumed; a
    // restart's starts the range again, whatever it reports, its body never having been written (placement).
    private fun stoppedEnded(attempt: Attempt, then: AfterStop, outcome: AttemptOutcome): List<TransferAction> =
        when (then) {
            AfterStop.PAUSE, AfterStop.PAUSE_THEN_RESUME -> {
                val paused = then == AfterStop.PAUSE
                if (outcome is AttemptOutcome.Get) {
                    stoppedGot(attempt, outcome.result, paused)
                } else {
                    kept = attempt.kept
                    val error = (outcome as? AttemptOutcome.Failed)?.error
                    (error as? PartialFileShortened)?.let { kept = it.held }
                    if (error is PartialFileUnopenable) unopenable(paused) else next(paused)
                }
            }
            AfterStop.RESTART -> next(paused = false)
            AfterStop.RESTART_PAUSED -> next(paused = true)
        }

    // A pause's 2xx (T7), taken only if it holds the range as Swift's pausedTaskFinished checks it, a whole object's as
    // asked from byte 0, taken at its response or not; else the range starts again, pinned to its ETag if nothing was.
    private fun stoppedGot(attempt: Attempt, result: GetOutcome, paused: Boolean): List<TransferAction> {
        val response = result.response
        val where = held(attempt, response)
        // Another version's goes on to take, which starts the range again for it, or fails, as at a response.
        if (where == Placement.Misplaced || (where is Placement.At && !response.holdsBody(result.bytes))) {
            if (pin == null) pin = response.eTag
            return startAgain(attempt, running = false, paused = paused)
        }
        return got(attempt, result, paused)
    }

    // A file download's pause, once nothing runs, makes the bytes it kept durable (§5.11).
    private fun next(paused: Boolean): List<TransferAction> {
        if (!paused) return beginAttempt()
        phase = Phase.Paused
        return maybeCheckpoint()
    }

    private fun due(context: MachineContext): List<TransferAction> {
        val current = phase as? Phase.BackingOff ?: return NONE
        return if (context.now >= current.until) beginAttempt() else NONE
    }

    private fun checkpointed(tag: AttemptTag, bytes: Long): List<TransferAction> {
        val state = file ?: return finished(tag)
        if (state.checkpointing != tag) return NONE
        state.checkpointing = null
        return when (val current = phase) {
            is Phase.Ending -> endingStep()
            is Phase.Finishing -> moveOnceHeld(current, bytes)
            // The bytes it made durable, saved; then the next checkpoint, if one was wanted meanwhile.
            else -> {
                val saved = if (bytes > state.checkpointed) {
                    state.checkpointed = bytes
                    persist(WriteReason.CHECKPOINT)
                } else {
                    NONE
                }
                val again = if (state.checkpointWanted) {
                    val forced = state.checkpointForced
                    state.checkpointWanted = false
                    state.checkpointForced = false
                    maybeCheckpoint(forced)
                } else {
                    NONE
                }
                saved + again
            }
        }
    }

    // The fsync, the first to open the partial, found it there but no longer the app's to open (spike S13, 2b): none of
    // its bytes are durable, an empty object's none included. At the move, the download goes on from 0 under the next
    // partial name, as when an attempt finds it so, or ends cancelled if a cancel came meanwhile; anywhere else it is a
    // checkpoint that made nothing more durable, and the next attempt finds the same.
    private fun checkpointUnopenable(tag: AttemptTag): List<TransferAction> {
        // Only a partial file's open is refused.
        val state = file ?: return NONE
        if (phase !is Phase.Finishing) return checkpointed(tag, 0)
        if (state.checkpointing != tag) return NONE
        state.checkpointing = null
        return if (state.cancelledWhileMoving) ending(DownloadErrors.cancelled()) else unopenable(paused = false)
    }

    private fun checkpointFailed(tag: AttemptTag, error: AmplifyS3Exception): List<TransferAction> {
        val state = file ?: return if ((phase as? Phase.Finishing)?.tag == tag) fail(error) else NONE
        if (state.checkpointing != tag) return NONE
        state.checkpointing = null
        // A partial that can't be made durable can't be resumed from, nor moved into place: at the move, its failure
        // ends the download, cancelled if a cancel came meanwhile.
        return when (phase) {
            is Phase.Ending -> endingStep()
            is Phase.Finishing -> ending(if (state.cancelledWhileMoving) DownloadErrors.cancelled() else error)
            else -> fail(error)
        }
    }

    // downloadData's sink cut its array to the data, which no attempt writes any more: the download's result.
    private fun finished(tag: AttemptTag): List<TransferAction> {
        val current = phase as? Phase.Finishing ?: return NONE
        if (current.tag != tag) return NONE
        val memory = destination as? DownloadDestination.Memory ?: return NONE
        val data = memory.sink.data?.takeIf { it.size.toLong() == current.size }
            ?: return fail(CoordinatorErrors.defect(IllegalStateException("The download's sink lost its bytes.")))
        received(data.size.toLong())
        // The data's size, unless a version the download started over from counted more (T9).
        total = transferred
        val item = item ?: S3Item(key.orEmpty())
        return finish(Result.Success(TransferValue.Data(S3DownloadDataResult(item, data))))
    }

    // A file download's partial is durable with [held] of its [Phase.Finishing.size] bytes: all of them, and it is
    // saved as moving, then renamed once that write is done (§5.22); fewer, as when something cut it since they were
    // counted, and the rest is asked for again, still pinned, unless a cancel came meanwhile, which then ends it.
    private fun moveOnceHeld(current: Phase.Finishing, held: Long): List<TransferAction> {
        val state = fileState
        if (held < current.size) {
            return if (state.cancelledWhileMoving) ending(DownloadErrors.cancelled()) else shortened(held)
        }
        state.checkpointed = current.size
        phase = Phase.Moving(current.tag, current.size, renaming = false)
        return persist(WriteReason.MOVING, confirm = true)
    }

    private fun saved(reason: WriteReason): List<TransferAction> = when (reason) {
        // The first record, and the one that names the next partial, which only that switch confirms.
        WriteReason.KEY_RESOLVED, WriteReason.RESTARTED -> partialNamed()
        WriteReason.MOVING -> {
            val current = phase as? Phase.Moving
            if (current == null || current.renaming) {
                NONE
            } else {
                phase = current.copy(renaming = true)
                val local = checkNotNull(localFile)
                listOf(TransferAction.Move(local.partial, local.local))
            }
        }
        else -> NONE
    }

    // A file download's record that names its partial, its first or its next partial's, is in the store: its next
    // attempt may start once its local file is checked too.
    private fun partialNamed(): List<TransferAction> {
        val state = file ?: return NONE
        state.recordSaved = true
        val current = phase as? Phase.CheckingDestination ?: return NONE
        if (!state.destinationChecked) return NONE
        if (current.paused) {
            phase = Phase.Paused
            return maybeCheckpoint()
        }
        return beginAttempt()
    }

    // The rename put the file in place: the download's result, its total the bytes received, as downloadData's is.
    private fun moved(size: Long): List<TransferAction> {
        val current = phase as? Phase.Moving ?: return NONE
        if (!current.renaming) return NONE
        return completed(size)
    }

    // The rename failed, leaving the local file as it was: the partial goes, and the download ends with the move's
    // error, or cancelled if a cancel came while it moved (§5.13).
    private fun moveFailed(error: AmplifyS3Exception): List<TransferAction> {
        val current = phase as? Phase.Moving ?: return NONE
        if (!current.renaming) return NONE
        return ending(if (fileState.cancelledWhileMoving) DownloadErrors.cancelled() else error)
    }

    private fun completed(size: Long): List<TransferAction> {
        val local = checkNotNull(localFile)
        received(size)
        // The file's size, unless a version the download started over from counted more (T9).
        total = transferred
        val item = item ?: S3Item(key.orEmpty())
        return finish(Result.Success(TransferValue.Download(S3DownloadResult(item, local.local))))
    }

    // The local file's checks failed: before any request, the download's end; in a `moving` record's repair, a move
    // that can't be made, which ends it cancelled if a cancel came meanwhile, as a failed rename does.
    private fun destinationFailed(error: AmplifyS3Exception): List<TransferAction> = when {
        phase !is Phase.CheckingDestination -> NONE
        repairingMove -> ending(if (fileState.cancelledWhileMoving) DownloadErrors.cancelled() else error)
        else -> fail(error)
    }

    // The local file's checks passed: the attempts may start once the first record is saved, or, paused meanwhile, the
    // download stays paused.
    private fun destinationChecked(): List<TransferAction> {
        val current = phase as? Phase.CheckingDestination ?: return NONE
        fileState.destinationChecked = true
        if (current.paused) {
            phase = Phase.Paused
            return maybeCheckpoint()
        }
        return beginAttempt()
    }

    // The first response's body doesn't fit the volume as it stands when the answer comes: the bytes kept since the ask
    // are already written, so they need no more room, and once every byte is in, the bytes fit. Too little fails the
    // download as the local file's (§5.15).
    private fun spaceChecked(available: Long?): List<TransferAction> {
        val state = file ?: return NONE
        val end = state.spaceEnd ?: return NONE
        state.spaceEnd = null
        val held = when (val current = phase) {
            is Phase.Running -> current.attempt.kept
            // A pause's attempt keeps what it wrote; a restart's bytes go.
            is Phase.Stopping -> if (current.then.restarts) kept else current.attempt.kept
            // Every byte is in, or the download ends anyway.
            is Phase.Finishing, is Phase.Moving, is Phase.Ending -> return NONE
            else -> kept
        }
        val needed = maxOf(0, end - held)
        if (needed == 0L || available == null || available >= needed) return NONE
        return fail(DownloadErrors.noSpace(needed, available))
    }

    // A file download's first response in this process: the free space for its body's bytes, once.
    private fun askForSpace(attempt: Attempt, response: ObjectResponse): List<TransferAction> {
        val state = file ?: return NONE
        if (state.spaceAsked) return NONE
        state.spaceAsked = true
        val length = response.bodyLength ?: return NONE
        val base = attempt.base ?: return NONE
        state.spaceEnd = base.plusSaturating(length)
        val local = checkNotNull(localFile)
        return listOf(TransferAction.CheckFreeSpace(local.local.parentFile ?: local.local))
    }

    // A rebuilt download has its client's context: it restarts its attempt from its checkpoint, saved first, so its
    // record is dated from this launch; a `moving` one first finds out whether its rename was made.
    private fun bound(): List<TransferAction> {
        val current = phase as? Phase.Reattaching ?: return NONE
        if (current.moving) {
            phase = Phase.Repairing(partialGone = false)
            return listOf(TransferAction.Inspect(checkNotNull(localFile).partial))
        }
        if (current.paused) {
            phase = Phase.Paused
            return persist(WriteReason.PAUSED)
        }
        val next = beginAttempt()
        return persist(WriteReason.RESTARTED) + next
    }

    // A `moving` record's repair (§5.22), pinned or not, part of its move, so whatever came meanwhile: a partial still
    // there was never renamed, so it is moved once its checks pass; one gone, with the local file at its record's
    // bytes, was, and the download is complete. With nothing to move, a cancel or a failure that came meanwhile ends
    // it; else it starts again from the range's first byte.
    private fun repaired(size: Long?): List<TransferAction> {
        val current = phase as? Phase.Repairing ?: return NONE
        val local = checkNotNull(localFile)
        val state = fileState
        if (!current.partialGone) {
            if (size == null) {
                phase = current.copy(partialGone = true)
                return listOf(TransferAction.Inspect(local.local))
            }
            return beginAttempt()
        }
        if (size != null && size == state.movedSize) return completed(size)
        if (state.cancelledWhileMoving) return ending(DownloadErrors.cancelled())
        state.failedWhileMoving?.let { return ending(it) }
        kept = 0
        pinnedSize = null
        state.checkpointed = 0
        state.movedSize = null
        val next = beginAttempt()
        return persist(WriteReason.RESTARTED) + next
    }

    // A delete reported: while an old partial's is in flight it is that one's, which an end then goes on from, as the
    // end's own delete waits for it; else the end's own, which finishes it.
    private fun partialDeleted(): List<TransferAction> {
        val state = file ?: return NONE
        if (state.oldDeletes > 0) {
            state.oldDeletes -= 1
            return endingStep()
        }
        val current = phase as? Phase.Ending ?: return NONE
        if (!current.deleting) return NONE
        return finish(Result.Failure(current.error))
    }

    // A file download's checkpoint when one is due: once 8 MiB more are in while an attempt runs, or the bytes kept
    // once paused, or, [forced] by a hold's stop, any kept past the last; one at a time, another wanted meanwhile
    // waiting for it. With no pin nothing kept can be resumed.
    private fun maybeCheckpoint(forced: Boolean = false): List<TransferAction> {
        val state = file ?: return NONE
        if (pin == null) return NONE
        val bytes = when (val current = phase) {
            is Phase.Running -> current.attempt.kept.takeIf { forced || it - state.checkpointed >= CHECKPOINT_INTERVAL }
            is Phase.WaitingForSlot, is Phase.BackingOff -> kept.takeIf { forced }
            Phase.Paused -> kept
            else -> null
        }?.takeIf { it > state.checkpointed } ?: return NONE
        if (state.checkpointing != null) {
            state.checkpointWanted = true
            if (forced) state.checkpointForced = true
            return NONE
        }
        // A tag of its own, past every attempt's, so its report is told apart from the data's last checkpoint.
        attempt += 1
        val tag = AttemptTag(id, 0, attempt)
        state.checkpointing = tag
        return listOf(TransferAction.Checkpoint(tag, sink, bytes))
    }

    private fun received(position: Long) {
        transferred = maxOf(transferred, position)
        total?.let { if (it < transferred) total = transferred }
    }

    // downloadData ends at once; a file download waits for what may still write its partial, which it then deletes.
    private fun fail(error: AmplifyS3Exception): List<TransferAction> =
        if (file == null) finish(Result.Failure(error)) else end(error)

    // A file download's end with [error] (§5.13). Once every byte is in, the move decides, from its fsync to its
    // rename (§5.15), a `moving` record's repair included: a cancel is remembered, and any other end dropped, but for a
    // repair's first, which ends it if nothing is moved; only the move's own failure ends it otherwise.
    private fun end(error: AmplifyS3Exception): List<TransferAction> {
        val repairing = repairingMove
        return when {
            phase is Phase.Ending || phase is Phase.Finished -> NONE
            phase !is Phase.Finishing && phase !is Phase.Moving && !repairing -> ending(error)
            else -> {
                val state = fileState
                if (error is AmplifyS3CancelledException) {
                    state.cancelledWhileMoving = true
                } else if (repairing && state.failedWhileMoving == null) {
                    state.failedWhileMoving = error
                }
                NONE
            }
        }
    }

    // A `moving` record's repair, part of its move: waiting for its context, inspecting its files, and checking the
    // local file before a partial still there is moved.
    private val repairingMove: Boolean
        get() = when (val current = phase) {
            is Phase.Reattaching -> current.moving
            is Phase.Repairing -> true
            is Phase.CheckingDestination -> file?.movedSize != null
            else -> false
        }

    // The end itself: the running attempt stopped, or its want given up, then, once neither the attempt nor a
    // checkpoint can still write the partial, the partial deleted, before the terminal record and the finish. A
    // cancel's record is written at once, as Swift writes it, so a process death meanwhile never resumes the download:
    // the partial its settled record names is then startup cleanup's (§5.18).
    private fun ending(error: AmplifyS3Exception): List<TransferAction> {
        val current = phase
        val running = fileState.inFlight
        val stop = when {
            running != null && current !is Phase.Stopping -> listOf(TransferAction.StopAttempt(running))
            current is Phase.WaitingForSlot -> listOf(TransferAction.CancelAttempt(current.tag))
            else -> NONE
        }
        val shown = state
        val saved = if (error is AmplifyS3CancelledException) {
            persist(WriteReason.TERMINAL, error, status = TransferStatus.CANCELLED)
        } else {
            NONE
        }
        phase = Phase.Ending(error, shown, deleting = false, recorded = saved.isNotEmpty())
        return stop + saved + endingStep()
    }

    // The next step of an end, once nothing writes the partial and an old partial's delete has reported: its delete,
    // then, once deleted, the finish.
    private fun endingStep(): List<TransferAction> {
        val current = phase as? Phase.Ending ?: return NONE
        val state = fileState
        if (current.deleting || state.inFlight != null || state.checkpointing != null || state.oldDeletes > 0) {
            return NONE
        }
        if (!state.partialMayExist) return finish(Result.Failure(current.error))
        phase = current.copy(deleting = true)
        return listOf(TransferAction.DeletePartial(checkNotNull(localFile).partial))
    }

    // A file download's terminal record goes before its finish (T3), unless a cancel wrote it already; downloadData
    // writes none.
    private fun finish(outcome: TransferOutcome): List<TransferAction> {
        val recorded = (phase as? Phase.Ending)?.recorded == true
        val state = when (outcome) {
            is Result.Success -> COMPLETED
            is Result.Failure -> if (outcome.error is AmplifyS3CancelledException) CANCELLED else FAILED
        }
        phase = Phase.Finished(state)
        val write = if (recorded) NONE else persist(WriteReason.TERMINAL, (outcome as? Result.Failure)?.error)
        return write + TransferAction.Finish(outcome)
    }

    /**
     * A file download's record for [reason], once its key is known, as the download stands, in [status]: what a
     * rebuild needs to go on, the bytes its checkpoint made durable, and its result or [error]; the coordinator sets
     * revision and dates. downloadData writes none (D48).
     */
    private fun persist(
        reason: WriteReason,
        error: AmplifyS3Exception? = null,
        confirm: Boolean = false,
        status: TransferStatus = this.status
    ): List<TransferAction> {
        val state = file ?: return NONE
        val local = checkNotNull(localFile)
        val key = key ?: return NONE
        if (!state.written && reason != WriteReason.KEY_RESOLVED) return NONE
        state.written = true
        val item = item
        val record = TransferRecord(
            id = id,
            revision = 0,
            sequence = 0,
            kind = TransferKind.DOWNLOAD_FILE,
            status = status,
            key = key,
            createdAtMs = 0,
            updatedAtMs = 0,
            accelerate = accelerate,
            localPath = local.local,
            partialName = local.partial.name,
            range = range,
            pinnedETag = pin,
            restarted = restarted,
            bytesTransferred = state.checkpointed,
            totalBytes = total,
            resultETag = item?.eTag,
            resultVersionId = item?.versionId,
            resultLastModifiedMs = item?.lastModified?.toEpochMilliseconds(),
            resultSize = item?.size,
            resultContentType = item?.contentType,
            resultMetadata = item?.metadata,
            lastError = error?.let(StoredError::of)
        )
        return listOf(TransferAction.Persist(record, reason, confirm))
    }

    // The status its record says: `moving` from the moving write on, else the state it shows.
    private val status: TransferStatus
        get() = if (phase is Phase.Moving) {
            TransferStatus.MOVING
        } else {
            when (state) {
                WAITING -> TransferStatus.WAITING
                IN_PROGRESS -> TransferStatus.IN_PROGRESS
                PAUSED -> TransferStatus.PAUSED
                COMPLETED -> TransferStatus.COMPLETED
                FAILED -> TransferStatus.FAILED
                CANCELLED -> TransferStatus.CANCELLED
            }
        }

    private val localFile: DownloadDestination.LocalFile?
        get() = destination as? DownloadDestination.LocalFile

    private val fileState: FileState
        get() = checkNotNull(file)

    private sealed interface Phase {
        data object Idle : Phase

        /** Waiting for the key; [paused] once paused meanwhile. */
        data class Resolving(val paused: Boolean) : Phase

        /**
         * A file download's local file checked, and the record that names its partial saved, before its first request
         * in this process, or its first under its next partial name; [paused] as above.
         */
        data class CheckingDestination(val paused: Boolean) : Phase

        /** Rebuilt from its record, waiting for a client's context; [moving] for a `moving` record's. */
        data class Reattaching(val paused: Boolean, val moving: Boolean) : Phase

        /** A `moving` record's files inspected: its partial, then, once that is gone, the local file. */
        data class Repairing(val partialGone: Boolean) : Phase

        data class WaitingForSlot(val tag: AttemptTag) : Phase

        data class Running(val attempt: Attempt) : Phase

        /** Waiting for a stopped attempt's report, which leads to [then]. */
        data class Stopping(val attempt: Attempt, val then: AfterStop) : Phase

        data class BackingOff(val until: Long) : Phase

        data object Paused : Phase

        /** Waiting for the sink to make the data's [size] bytes durable: an array cut, or the move's fsync. */
        data class Finishing(val tag: AttemptTag, val size: Long) : Phase

        /** A file download's [size] bytes saved as moving, then [renaming] onto the local file. */
        data class Moving(val tag: AttemptTag, val size: Long, val renaming: Boolean) : Phase

        /**
         * A file download ending with [error], showing [shown]: waiting for what writes its partial, then [deleting];
         * [recorded] once its terminal record is written, as a cancel's is at once.
         */
        data class Ending(
            val error: AmplifyS3Exception,
            val shown: S3TransferState,
            val deleting: Boolean,
            val recorded: Boolean = false
        ) : Phase

        data class Finished(val state: S3TransferState) : Phase
    }

    /** What a stopped attempt's report leads to, and the state shown meanwhile. */
    private enum class AfterStop(val shown: S3TransferState) {
        PAUSE(PAUSED),
        PAUSE_THEN_RESUME(WAITING),
        RESTART(WAITING),
        RESTART_PAUSED(PAUSED);

        /** Whether the range starts again, so the stopped attempt's bytes go. */
        val restarts: Boolean
            get() = this == RESTART || this == RESTART_PAUSED

        fun paused(): AfterStop = when (this) {
            PAUSE, PAUSE_THEN_RESUME -> PAUSE
            RESTART, RESTART_PAUSED -> RESTART_PAUSED
        }

        fun resumed(): AfterStop = when (this) {
            PAUSE, PAUSE_THEN_RESUME -> PAUSE_THEN_RESUME
            RESTART, RESTART_PAUSED -> RESTART
        }
    }

    /**
     * One attempt, which kept [from] bytes and asked for [asked] with `If-Match` [ifMatch], of a range that holds at
     * most [limit] bytes once resumed: its body goes at [base], once its response is taken, and has written [bytes] as
     * counted.
     */
    private data class Attempt(
        val tag: AttemptTag,
        val from: Long,
        val asked: S3ByteRange?,
        val ifMatch: String?,
        val limit: Long?,
        val base: Long? = null,
        val bytes: Long = 0
    ) {
        /** The bytes the sink holds of the pinned version once it ends: those before it, then its body's after them. */
        val kept: Long
            get() = base?.let { maxOf(from, it.plusSaturating(bytes)) } ?: from
    }

    private sealed interface Verdict {
        data class Taken(val attempt: Attempt) : Verdict

        data class Refused(val actions: List<TransferAction>) : Verdict
    }

    /** A file download's own state, which a copy copies. */
    private class FileState(
        /** Whether its first record is written, from which on its writes go to the store. */
        var written: Boolean = false,
        /**
         * Whether the record that names its partial is saved, its first or its next partial's, which its next request
         * waits for (§5.22).
         */
        var recordSaved: Boolean = false,
        /** The bytes of the partial a checkpoint made durable, which its records name. */
        var checkpointed: Long = 0,
        /** The checkpoint in flight that counts: its fsync may still open the partial. */
        var checkpointing: AttemptTag? = null,
        /** Whether a checkpoint came due while another was in flight. */
        var checkpointWanted: Boolean = false,
        /** Whether a hold's stop wanted it, so it saves any bytes past the last checkpoint. */
        var checkpointForced: Boolean = false,
        /** The attempt that may still write the partial: started, its report not in. */
        var inFlight: AttemptTag? = null,
        /** Whether its local file was checked in this process, as before a first request. */
        var destinationChecked: Boolean = false,
        /** Whether the free space was asked about, at the first response this process took. */
        var spaceAsked: Boolean = false,
        /** Where that response's body ends, while its free-space check runs. */
        var spaceEnd: Long? = null,
        /** Whether a partial may be there: once an attempt started, and for a rebuilt download. */
        var partialMayExist: Boolean = false,
        /** Whether a cancel came while it moved, from its last fsync on, which a move that can't be made ends with. */
        var cancelledWhileMoving: Boolean = false,
        /** The first other end that came during a `moving` record's repair, which ends it if nothing is moved. */
        var failedWhileMoving: AmplifyS3Exception? = null,
        /** A rebuilt `moving` record's bytes, every one durable at its moving write, until its repair uses them. */
        var movedSize: Long? = null,
        /** The deletes in flight of partials the app could no longer open, which an end's own delete waits for. */
        var oldDeletes: Int = 0
    ) {
        fun copy() = FileState(
            written = written,
            recordSaved = recordSaved,
            checkpointed = checkpointed,
            checkpointing = checkpointing,
            checkpointWanted = checkpointWanted,
            checkpointForced = checkpointForced,
            inFlight = inFlight,
            destinationChecked = destinationChecked,
            spaceAsked = spaceAsked,
            spaceEnd = spaceEnd,
            partialMayExist = partialMayExist,
            cancelledWhileMoving = cancelledWhileMoving,
            failedWhileMoving = failedWhileMoving,
            movedSize = movedSize,
            oldDeletes = oldDeletes
        )
    }

    companion object {
        private val NONE = emptyList<TransferAction>()

        /** How many more bytes a running file download's checkpoint waits for: 8 MiB (§5.11). */
        const val CHECKPOINT_INTERVAL = 8L * 1024 * 1024

        /** downloadFile's transfer of [path], or of [range] of it, into [local], its partial file beside it. */
        fun toFile(
            id: TransferId,
            path: S3Path,
            scope: ScopeKey,
            accelerate: Boolean,
            range: S3ByteRange?,
            local: File,
            destination: DownloadDestination.LocalFile = DownloadDestination.of(local, id)
        ) = DownloadMachine(
            id = id,
            path = path,
            scope = scope,
            accelerate = accelerate,
            range = range,
            destination = destination,
            phase = Phase.Idle,
            key = null,
            attempt = 0,
            budget = RetryBudget(),
            pin = null,
            restarted = false,
            kept = 0,
            pinnedSize = null,
            transferred = 0,
            total = range?.size,
            item = null,
            file = FileState()
        )

        /**
         * The file download [record] saved unfinished, to go on with in [scope]'s bucket once a client's context binds
         * it: from its checkpoint, pinned, or from 0 without a pin; a paused one stays paused, and a `moving` one,
         * pinned or not, repairs first (§5.15, §5.22). Its progress starts at the checkpoint (T9). Null for a record it
         * can't go on from: of another kind, terminal, or without its local file, the file's directory or its partial's
         * name. [partials] makes the sink of the partial file the record names; a test seam.
         */
        fun rebuilt(
            record: TransferRecord,
            scope: ScopeKey,
            partials: (File) -> PartialFileSink = { PartialFileSink(it) }
        ): DownloadMachine? {
            if (record.kind != TransferKind.DOWNLOAD_FILE) return null
            val status = record.status as? TransferStatus ?: return null
            if (status.isTerminal) return null
            val local = record.localPath?.takeIf { it.isAbsolute } ?: return null
            val directory = local.parentFile ?: return null
            val name = record.partialName ?: return null
            val partial = File(directory, name)
            val pinned = record.pinnedETag
            val moving = status == TransferStatus.MOVING
            val checkpoint = if (pinned != null) record.bytesTransferred else 0
            // Every byte is kept when the checkpoint is the total, the pinned response's size, as it is once moving.
            val everyByte = pinned != null && (moving || checkpoint == record.totalBytes)
            return DownloadMachine(
                id = record.id,
                path = S3Path.fromString(record.key),
                scope = scope,
                accelerate = record.accelerate,
                range = record.range,
                destination = DownloadDestination.LocalFile(local, partial, partials(partial)),
                phase = if (status == TransferStatus.PAUSED) {
                    Phase.Paused
                } else {
                    Phase.Reattaching(paused = false, moving = moving)
                },
                key = record.key,
                attempt = 0,
                budget = RetryBudget(),
                pin = pinned,
                restarted = record.restarted,
                kept = checkpoint,
                pinnedSize = checkpoint.takeIf { everyByte },
                transferred = record.bytesTransferred,
                total = record.totalBytes?.let { maxOf(it, record.bytesTransferred) },
                item = record.restoredItem(),
                file = FileState(
                    written = true,
                    recordSaved = true,
                    checkpointed = checkpoint,
                    partialMayExist = true,
                    // Its moving write came after the fsync of every byte, whatever the pin.
                    movedSize = record.bytesTransferred.takeIf { moving }
                )
            )
        }

        // The object a record's result fields describe, once a response gave them; null before.
        private fun TransferRecord.restoredItem(): S3Item? {
            if (resultETag == null && resultSize == null && resultLastModifiedMs == null) return null
            return S3Item(
                path = key,
                size = resultSize,
                lastModified = resultLastModifiedMs?.let { Instant.fromEpochMilliseconds(it) },
                eTag = resultETag,
                contentType = resultContentType,
                metadata = resultMetadata.orEmpty(),
                versionId = resultVersionId
            )
        }
    }
}

/** The download machine's own errors; none names a key or a path. */
internal object DownloadErrors {
    private const val RANGE_SUGGESTION =
        "Pass offsets that count from 0, both ends included, such as S3ByteRange.Closed(0, 1023) for the first KiB, " +
            "or S3ByteRange.From(1024) for the rest of the object after it."

    /** The operation's cancel. */
    fun cancelled() = AmplifyS3CancelledException("The download was cancelled.", "Start the download again.")

    /** A range that starts below 0, or a closed one that ends before it starts; null for a range S3 can be asked. */
    fun invalidRange(range: S3ByteRange): AmplifyS3ValidationException? = when {
        range.firstByte < 0 -> AmplifyS3ValidationException(
            "bytesRange starts at byte ${range.firstByte}; it must start at byte 0 or later.",
            RANGE_SUGGESTION
        )
        range is S3ByteRange.Closed && range.last < range.first -> AmplifyS3ValidationException(
            "bytesRange ends at byte ${range.last}, before its first byte, ${range.first}.",
            RANGE_SUGGESTION
        )
        else -> null
    }

    /** A first attempt's 2xx that isn't the range, as from an endpoint that ignores `Range` and sends the object. */
    fun notTheRange(status: Int) = AmplifyS3ServiceException(
        "The response is not the byte range asked for. S3 returned HTTP $status.",
        "Check the endpoint and any HTTP interceptors set in configureClient: S3 answers a range with its bytes.",
        statusCode = status
    )

    /** A 2xx of another ETag than the pinned one, once the download has started over for a changed object. */
    fun changed(status: Int) = AmplifyS3ServiceException(
        "The object changed while it was being downloaded. S3 returned HTTP $status with another ETag.",
        "Start the download again.",
        statusCode = status
    )

    /** downloadFile's local file given with a relative path. */
    fun relativeLocal() = AmplifyS3ValidationException(
        "The local file to download to has a relative path.",
        "Pass a File with an absolute path, such as File(context.filesDir, \"photo.jpg\")."
    )

    /** The [needed] bytes still to come, which a volume with room for [available] more can't take. */
    fun noSpace(needed: Long, available: Long) = AmplifyS3LocalFileException(
        "The device has room for $available more bytes, too few for the download's other $needed bytes.",
        "Free up storage on the device, then start the download again."
    )
}
