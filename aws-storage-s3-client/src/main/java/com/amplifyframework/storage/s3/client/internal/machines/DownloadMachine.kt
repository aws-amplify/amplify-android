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
import com.amplifyframework.storage.s3.client.AmplifyS3ServiceException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3DownloadDataResult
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
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.policy.RetryBudget
import com.amplifyframework.storage.s3.client.internal.policy.RetryClass
import com.amplifyframework.storage.s3.client.internal.policy.RetryDecision
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.policy.plusSaturating
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.transport.DataSink
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget

/**
 * downloadData's transfer (§5.14, §5.15): a GetObject of a key, or of a range of it, into [sink]'s one array, never
 * persisted (D48).
 * - An invalid range fails it before anything else; then its path resolves once, with the identity ID provider of the
 *   client that submitted it.
 * - Each attempt is one GetObject with a data-request slot (D45). The first asks for the range as given and pins the
 *   ETag of its first 2xx; each later one asks for the rest, `bytes=<first + n>-<last or empty>`, with `If-Match` on
 *   the pin, where n is the bytes kept, which a pause, a stop and a failure all keep (MC 19). With no pin, nothing kept
 *   can be checked, so it asks for the range again; with every byte kept that the pinned response gives, when that
 *   response holds the transfer's bytes as a paused attempt's 2xx must, it asks for nothing, and the data is finished.
 * - The sink holds at most its ceiling, the device's for one download (gate S15): an array whose peak, with the one it
 *   copies from, would pass it fails downloadData with [AmplifyS3ValidationException] before it is allocated, as does
 *   an `OutOfMemoryError` in an attempt while the sink has an array, the copy's, the SDK's or the credentials
 *   provider's; neither is retried.
 * - A 2xx is taken only where [placement] puts it, and its body only if it is as long as the response says, as Swift's
 *   checks go: a whole object's running first attempt takes any 2xx and body, and a 206 without `Content-Range` any
 *   body. A resumed attempt's that isn't the transfer's bytes from where it asked, or would run past its range by its
 *   headers, or its 416, starts the range again from its first byte, uncounted, still pinned; a running ranged first
 *   attempt's fails with [AmplifyS3ServiceException]. One of another ETag, or a 412, starts the range again once
 *   without the pin, and the next time fails.
 * - A size above [DataSink.MAXIMUM_SIZE] that a response gives fails it with [AmplifyS3ValidationException] before
 *   anything is allocated, as an `OutOfMemoryError` where the sink allocates does (D48).
 * - A failure is retried as the retry policy says, from what the attempt kept; a resume starts a new budget. A block's
 *   cut asks again at once, uncounted, behind the closed gate; a gate change is ignored, as no stall watchdog runs for
 *   a download (§5.19).
 * - A pause stops the attempt, whose report decides: a 2xx that already came wins if it holds the range, a whole
 *   object's too (T7), else the download stays paused, or goes on, from the range's first byte; without a 2xx, its
 *   bytes stay for the resume. Once the body is in, the sink cuts its array to it: a pause then is a no-op, and a
 *   cancel, as anywhere, ends the download at once.
 * - No attempt starts before the one before it has reported (G10), so the sink's first n bytes stay the pinned ones.
 * - Two departures from [TransferMachine]'s rules: [sink] is the transfer's, which a copy shares, and [finished] reads
 *   it, once its checkpoint is in and no effect writes it.
 */
internal class DownloadMachine private constructor(
    val id: TransferId,
    private val path: S3Path,
    private val scope: ScopeKey,
    private val accelerate: Boolean,
    private val range: S3ByteRange?,
    // The transfer's bytes: the coordinator's effects write them, and only finished() reads them, once none does.
    private val sink: DataSink,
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
    private var item: S3Item?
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
        sink = sink,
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
        item = null
    )

    /**
     * The bytes received, which never decrease (T9), out of the range's size, or the fewer bytes S3 sends for a range
     * past the object's end, or the size a response gives without a closed range; never out of fewer than the bytes
     * received, which a version the download started over from may have taken past the result's size. `PAUSED` from a
     * pause until its resume, also while the stopped attempt reports; `IN_PROGRESS` while an attempt runs, before its
     * first byte too, and while its data is finished; `WAITING` otherwise.
     */
    override val progress: S3TransferProgress
        get() = S3TransferProgress(transferred, total, state)

    override val deadline: Long?
        get() = (phase as? Phase.BackingOff)?.until

    private val state: S3TransferState
        get() = when (val current = phase) {
            Phase.Idle, is Phase.WaitingForSlot, is Phase.BackingOff -> WAITING
            is Phase.Resolving -> if (current.paused) PAUSED else WAITING
            is Phase.Running, is Phase.Finishing -> IN_PROGRESS
            is Phase.Stopping -> current.then.shown
            Phase.Paused -> PAUSED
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
            is TransferEvent.Checkpointed -> finished(event.tag)
            is TransferEvent.CheckpointFailed ->
                if ((phase as? Phase.Finishing)?.tag == event.tag) fail(event.error) else NONE
            TransferEvent.Due -> due(context)
            is TransferEvent.Fail -> fail(event.error)
            // Only an upload's watchdog follows the gate (§5.19).
            is TransferEvent.GateChanged -> NONE
            // A transfer that isn't persisted is never rebuilt, and only uploads and file downloads have the rest.
            is TransferEvent.Bound, is TransferEvent.Inspected, is TransferEvent.InspectFailed,
            TransferEvent.DestinationChecked, is TransferEvent.DestinationFailed, is TransferEvent.SpaceChecked,
            is TransferEvent.Staged, is TransferEvent.StageFailed, TransferEvent.StageSkipped, is TransferEvent.Moved,
            is TransferEvent.MoveFailed, is TransferEvent.PartialDeleted, is TransferEvent.Saved -> NONE
        }
    }

    // The sink is the transfer's, shared: a copy answers what-if questions, and its actions are never carried out.
    override fun deepCopy(): TransferMachine = DownloadMachine(
        id = id,
        path = path,
        scope = scope,
        accelerate = accelerate,
        range = range,
        sink = sink,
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
        item = item
    )

    private fun start(): List<TransferAction> {
        if (phase != Phase.Idle) return NONE
        // Before the path, so an invalid range asks no identity ID provider (§4.7).
        range?.let(DownloadErrors::invalidRange)?.let { return fail(it) }
        phase = Phase.Resolving(paused = false)
        return listOf(TransferAction.ResolveKey(path))
    }

    private fun command(command: TransferCommand): List<TransferAction> = when (command) {
        TransferCommand.PAUSE -> pause()
        TransferCommand.RESUME -> resume()
        // The coordinator cancels its attempt or its want, and the sink goes with the transfer.
        TransferCommand.CANCEL -> fail(DownloadErrors.cancelled())
    }

    private fun pause(): List<TransferAction> {
        when (val current = phase) {
            is Phase.Resolving -> phase = current.copy(paused = true)
            is Phase.WaitingForSlot -> {
                phase = Phase.Paused
                return listOf(TransferAction.CancelAttempt(current.tag))
            }
            // Its report decides: its 2xx wins if it holds the range (T7), else it is paused from the range's first
            // byte; without one, with what it kept.
            is Phase.Running -> {
                phase = Phase.Stopping(current.attempt, AfterStop.PAUSE)
                return listOf(TransferAction.StopAttempt(current.attempt.tag))
            }
            is Phase.Stopping -> phase = current.copy(then = current.then.paused())
            is Phase.BackingOff -> phase = Phase.Paused
            // The data's last step, which a pause doesn't stop (T7); before the start, there is nothing to pause.
            Phase.Idle, Phase.Paused, is Phase.Finishing, is Phase.Finished -> Unit
        }
        return NONE
    }

    private fun resume(): List<TransferAction> {
        when (val current = phase) {
            is Phase.Resolving -> phase = current.copy(paused = false)
            is Phase.Stopping -> if (current.then.shown == PAUSED) {
                budget = RetryBudget()
                phase = current.copy(then = current.then.resumed())
            }
            Phase.Paused -> {
                budget = RetryBudget()
                return beginAttempt()
            }
            Phase.Idle, is Phase.WaitingForSlot, is Phase.Running, is Phase.BackingOff, is Phase.Finishing,
            is Phase.Finished -> Unit
        }
        return NONE
    }

    private fun resolved(key: String): List<TransferAction> {
        val current = phase as? Phase.Resolving ?: return NONE
        this.key = key
        if (current.paused) {
            phase = Phase.Paused
            return NONE
        }
        return beginAttempt()
    }

    // The next attempt waits for a slot; with no pin, nothing kept can be checked, so it asks for the range again. With
    // every byte of the pinned version kept, by the size a response that holds them gave, as a stop after the last one
    // counted leaves them, nothing is left to ask for; with more, a body longer than its response said, the range
    // starts again.
    private fun beginAttempt(): List<TransferAction> {
        if (key == null) {
            phase = Phase.Resolving(paused = false)
            return listOf(TransferAction.ResolveKey(path))
        }
        if (pin == null) kept = 0
        attempt += 1
        val tag = AttemptTag(id, 0, attempt)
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
        return listOf(TransferAction.StartAttempt(tag, get))
    }

    private fun responded(tag: AttemptTag, response: ObjectResponse): List<TransferAction> {
        val current = phase as? Phase.Running ?: return NONE
        val attempt = current.attempt
        if (attempt.tag != tag || attempt.base != null) return NONE
        return when (val verdict = take(attempt, response, running = true, paused = false)) {
            is Verdict.Taken -> {
                phase = Phase.Running(verdict.attempt)
                NONE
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
        if (size != null && size > DataSink.MAXIMUM_SIZE) return Verdict.Refused(fail(DataSink.tooLarge(size)))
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

    // The object changed: the range starts again once from its first byte, with no pin; the next time it fails.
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
        return startAgain(attempt, running, paused)
    }

    // The range again from its first byte, uncounted, once a running attempt has reported.
    private fun startAgain(attempt: Attempt, running: Boolean, paused: Boolean): List<TransferAction> {
        kept = 0
        if (running) {
            phase = Phase.Stopping(attempt, if (paused) AfterStop.RESTART_PAUSED else AfterStop.RESTART)
            return listOf(TransferAction.StopAttempt(attempt.tag))
        }
        return next(paused)
    }

    // Its bytes count once its response is taken; they never decrease, as its counter's never do.
    private fun progressed(tag: AttemptTag, bytes: Long): List<TransferAction> {
        val current = phase as? Phase.Running ?: return NONE
        val attempt = current.attempt
        val base = attempt.base
        if (attempt.tag != tag || base == null || bytes <= attempt.bytes) return NONE
        phase = Phase.Running(attempt.copy(bytes = bytes))
        received(base.plusSaturating(bytes))
        return NONE
    }

    private fun ended(
        tag: AttemptTag,
        outcome: AttemptOutcome,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> = when (val current = phase) {
        is Phase.Running -> if (current.attempt.tag == tag) {
            runningEnded(current.attempt, outcome, countable, context)
        } else {
            NONE
        }
        is Phase.Stopping -> if (current.attempt.tag ==
            tag
        ) {
            stoppedEnded(current.attempt, current.then, outcome)
        } else {
            NONE
        }
        else -> NONE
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
    // Swift's holdsBytes checks, but for a whole object's first attempt and a 206 without `Content-Range`; then the sink
    // cuts its array to the data.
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

    // The data's last step, with all [size] of its bytes in the sink, which cuts its array to them off the pump.
    private fun finishing(tag: AttemptTag, size: Long): List<TransferAction> {
        kept = size
        received(size)
        phase = Phase.Finishing(tag, size)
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
                    next(paused)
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

    private fun next(paused: Boolean): List<TransferAction> {
        if (!paused) return beginAttempt()
        phase = Phase.Paused
        return NONE
    }

    private fun due(context: MachineContext): List<TransferAction> {
        val current = phase as? Phase.BackingOff ?: return NONE
        return if (context.now >= current.until) beginAttempt() else NONE
    }

    // The sink cut its array to the data, which no attempt writes any more: the download's result.
    private fun finished(tag: AttemptTag): List<TransferAction> {
        val current = phase as? Phase.Finishing ?: return NONE
        if (current.tag != tag) return NONE
        val data = sink.data?.takeIf { it.size.toLong() == current.size }
            ?: return fail(CoordinatorErrors.defect(IllegalStateException("The download's sink lost its bytes.")))
        received(data.size.toLong())
        // The data's size, unless a version the download started over from counted more (T9).
        total = transferred
        val item = item ?: S3Item(key.orEmpty())
        return finish(Result.Success(TransferValue.Data(S3DownloadDataResult(item, data))))
    }

    private fun received(position: Long) {
        transferred = maxOf(transferred, position)
        total?.let { if (it < transferred) total = transferred }
    }

    private fun fail(error: AmplifyS3Exception): List<TransferAction> = finish(Result.Failure(error))

    private fun finish(outcome: TransferOutcome): List<TransferAction> {
        val state = when (outcome) {
            is Result.Success -> COMPLETED
            is Result.Failure -> if (outcome.error is AmplifyS3CancelledException) CANCELLED else FAILED
        }
        phase = Phase.Finished(state)
        return listOf(TransferAction.Finish(outcome))
    }

    private sealed interface Phase {
        data object Idle : Phase

        /** Waiting for the key; [paused] once paused meanwhile. */
        data class Resolving(val paused: Boolean) : Phase

        data class WaitingForSlot(val tag: AttemptTag) : Phase

        data class Running(val attempt: Attempt) : Phase

        /** Waiting for a stopped attempt's report, which leads to [then]. */
        data class Stopping(val attempt: Attempt, val then: AfterStop) : Phase

        data class BackingOff(val until: Long) : Phase

        data object Paused : Phase

        /** Waiting for the sink to cut its array to the data's [size] bytes. */
        data class Finishing(val tag: AttemptTag, val size: Long) : Phase

        data class Finished(val state: S3TransferState) : Phase
    }

    /** What a stopped attempt's report leads to, and the state shown meanwhile. */
    private enum class AfterStop(val shown: S3TransferState) {
        PAUSE(PAUSED),
        PAUSE_THEN_RESUME(WAITING),
        RESTART(WAITING),
        RESTART_PAUSED(PAUSED);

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

    private companion object {
        val NONE = emptyList<TransferAction>()
    }
}

/** The download machine's own errors; none names a key. */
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
}
