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
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.coordinator.PumpDispatcher
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.policy.RetryBudget
import com.amplifyframework.storage.s3.client.internal.policy.RetryClass
import com.amplifyframework.storage.s3.client.internal.policy.RetryDecision
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.policy.plusSaturating
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.PartRecord
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.StoredSse
import com.amplifyframework.storage.s3.client.internal.store.StoredTransfer
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompleteRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompletedPart
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListPartsRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.TransportErrors
import com.amplifyframework.storage.s3.client.internal.transport.UploadDataErrors
import com.amplifyframework.storage.s3.client.internal.transport.UploadHeaders
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import java.io.File
import java.security.MessageDigest

/**
 * A multipart upload's state machine (§5.14): total, pure and confined to its coordinator's pump, which every
 * [TransferMachine] member checks (§7 rule 4); its internal views are for tests. Its rules:
 * - it splits its source as [PartPlan] says, failing one too large as it starts; its key resolves once, then the
 *   Create carries the object's settings, which no part does (D16, D17);
 * - its parts start only once the upload ID's write is done (§5.22), each with a data-request slot it asks for one at
 *   a time, lowest part first; a grant it doesn't want asks for nothing, so the slot lapses back (D45); a file, the
 *   app's or uploadData's staged copy, is inspected before each want, one inspection at a time, and once more before
 *   the Complete, so no write during a part's wait or send goes unseen; one that changed, by the engine inspector's
 *   rule, or can't be inspected, ends the upload (D47), a staged copy with the copy's texts;
 * - each request retries on a budget of its own, as the context's policy decides, and a resume from paused, or of a
 *   paused Create, gives each a full one (D41, D42): a Complete that fails for a reason that may pass is sent again
 *   from the Complete's own count, `NoSuchUpload` is confirmed by HeadObject and `InvalidPart` repaired once through
 *   ListParts (§5.7); any other failure aborts the upload, and so does one ListParts can't repair;
 * - its stall watchdog watches only while a running part has bytes left to send, and a stall ends the upload (§5.19).
 *   Meanwhile it follows the run gate (§5.8, spike S6): held while the gate is closed, armed for a full interval when
 *   it opens again or the network's epoch grows, and a stall after any change cancels the running parts, each backing
 *   off uncounted. A block's cut leaves every budget as it was: a part is pending again at once, and a control request
 *   sent again, for the closed gate to hold; the cut leaves a Create in flight alone, so its answer decides (T8);
 * - a pause stops the running parts, a stopped part's 2xx still counting, and is a no-op once S3 holds every part
 *   (T6, T7); a cancel, a failure, a stall or cleanup's `Fail` stops them and finishes once each has reported, or after
 *   30 s, aborting the upload (T4, T6); a cancel while the Create is in flight waits for it (T8); one while completing,
 *   the Complete in flight or waiting to be sent again, is saved at once and lets the Complete decide, with at most one
 *   more sent after a failure the policy retries (D41), and a HeadObject sent after a cancel decides at its first
 *   failure; cleanup's `Fail` leaves the Complete to S3 once S3 has taken every part;
 * - it writes its record at the key, the upload ID, each pause and resume, its terminal record once the outcome is
 *   decided and again as it finishes, with what it knows then, such as a late Create's upload ID; each part's ETag as
 *   S3 takes it. A stop of the hold run that kept the process asks for nothing ([holdStopped]): its parts are sent in
 *   place, so there is nothing to checkpoint, and the record already holds the upload ID (§5.9);
 * - rebuilt from its record and parts ([rebuilt]), once bound it checks its parts against S3's with ListParts before
 *   any part starts, sent again until S3 answers or refuses it; S3's ETags win (§5.17 step 4, Swift's 871acc3b3), and
 *   once the check is through, every part S3 holds completes it without inspecting its file, as in Swift. One saved
 *   paused with no upload ID wants no context until a resume ([wantsContext]).
 */
internal class MultipartUploadMachine private constructor(
    // Swapped once at its finish for its array's release.
    private var upload: MultipartUpload,
    // Armed only while a running part has bytes left to send; null for none, a rebuilt one's until its bind (D15).
    private var watchdog: StallWatchdog?,
    /** Its parts, for tests; only the machine changes them. */
    internal val parts: MultipartParts
) : TransferMachine {
    /** A machine for [upload]; [watchdog] is the upload's own, null for none (D15). */
    constructor(upload: MultipartUpload, watchdog: StallWatchdog?) : this(
        upload,
        watchdog,
        MultipartParts.of(PartPlan.ofOrNull(upload.source.size, upload.partSize))
    )

    /** Where it is, for tests. */
    internal var phase: Phase = Phase.Idle
        private set

    /** Its key once resolved, for tests. */
    internal var key: String? = null
        private set

    /** The upload S3 holds for it, for tests; null before the Create and once S3 has no such upload. */
    internal var uploadId: String? = null
        private set

    /** The slot want it has asked for and not yet had granted, for tests; at most one at a time. */
    internal var want: AttemptTag? = null
        private set

    /** Its control request in flight, for tests: the Create, Complete, ListParts or HeadObject; part 0's tags (T5). */
    internal var control: AttemptTag? = null
        private set

    // Whether the write with the upload ID is done, so parts may start (§5.22).
    private var uploadIdSaved = false
    private var controlAttempts = 0

    /** Its inspection of a file before a part's want or the Complete, for tests (D47). */
    internal var sourceCheck = SourceCheck.NONE
        private set

    // Each control request's budget, which the policy spends in place (D41, D42); a resume starts each again.
    private var createBudget = RetryBudget()
    private var completeBudget = RetryBudget()
    private var listBudget = RetryBudget()
    private var headBudget = RetryBudget()

    // The reattach check's ListParts', apart from the InvalidPart relist's.
    private var checkBudget = RetryBudget()

    // Rebuilt from its record: a part's NoSuchUpload goes to HeadObject, as its check may have been skipped.
    private var rebuilt = false

    // Rebuilt from a record with no stall timeout of its own: it takes its bound client's (D15).
    private var inheritsStallTimeout = false

    // Rebuilt from a record saved paused, which its bind needn't save again.
    private var recordPaused = false

    // Whether ListParts already repaired an InvalidPart: once only.
    private var relisted = false

    // The error the upload ends with once that is decided, or the Complete's NoSuchUpload or InvalidPart.
    private var ending: AmplifyS3Exception? = null
    private var item: S3Item? = null
    private var transferred = 0L

    // When it started, by the device's wall clock: HeadObject takes only an object made since (§5.7).
    private var startedAtMs: Long? = null

    override val progress: S3TransferProgress
        get() {
            PumpDispatcher.checkCurrent()
            return S3TransferProgress(transferred, upload.source.size, state)
        }

    // It stages nothing.
    override val wantsStaging: Boolean
        get() {
            PumpDispatcher.checkCurrent()
            return false
        }

    // uploadData's staged copy, which a rebuilt one owns, as a live one's UploadMachine does; the app's file never.
    override val ownedFile: File?
        get() {
            PumpDispatcher.checkCurrent()
            if (upload.kind != TransferKind.UPLOAD_DATA) return null
            return (upload.source as? PartSource.OfFile)?.file
        }

    // Saved paused with no upload ID, its bind saves and sends nothing; with one, it sends ListParts, as Swift's link.
    override val wantsContext: Boolean
        get() {
            PumpDispatcher.checkCurrent()
            val current = phase
            return !(current is Phase.Reattaching && current.paused && recordPaused && uploadId == null)
        }

    override val deadline: Long?
        get() {
            PumpDispatcher.checkCurrent()
            return when (val current = phase) {
                Phase.Uploading -> listOfNotNull(watchdog?.deadline, parts.deadline).minOrNull()
                // A paused upload's stopped attempts, each taken as ended at its 30 s (T6).
                Phase.Paused -> parts.deadline
                is Phase.Aborting -> if (current.awaitingCreate) null else parts.deadline
                is Phase.CreatingBackoff -> current.until
                is Phase.CompletingBackoff -> current.until
                is Phase.Relisting -> current.until
                is Phase.Confirming -> current.until
                // No part runs while its parts are checked.
                is Phase.Reconciling -> current.until
                Phase.Idle, is Phase.Resolving, is Phase.Creating, Phase.Checking, is Phase.Completing,
                is Phase.Finished, is Phase.Reattaching -> null
            }
        }

    // A part's stopped attempt until it reports or its 30 s are over, and the control request in flight, which a cancel
    // may have the coordinator withdraw.
    override fun awaitsStop(tag: AttemptTag): Boolean {
        PumpDispatcher.checkCurrent()
        if (tag.part == 0) return tag == control
        val state = parts[tag.part]?.state
        return state is PartState.Stopping && state.tag == tag
    }

    /** What it holds, for tests: its fields, its watchdog and its parts, not the counts the parts keep of them. */
    internal val view: MultipartView
        get() = MultipartView(
            phase, key, uploadId, uploadIdSaved, want, control, controlAttempts,
            listOf(createBudget, completeBudget, listBudget, headBudget, checkBudget).map { it.copy() }, relisted,
            ending?.let(StoredError::of), item, transferred, startedAtMs, watchdog?.deadline, watchdog?.isObserving,
            watchdog?.isHeld, watchdog?.isInterrupted, sourceCheck, parts.all
        )

    override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> {
        PumpDispatcher.checkCurrent()
        // A finished machine absorbs every event (T2).
        if (phase is Phase.Finished) return emptyList()
        return when (event) {
            TransferEvent.Start -> start(context)
            is TransferEvent.Command -> when (event.command) {
                TransferCommand.PAUSE -> pause(context)
                TransferCommand.RESUME -> resume(context)
                TransferCommand.CANCEL -> cancel(context)
            }
            is TransferEvent.Resolved -> resolved(event.key)
            is TransferEvent.ResolveFailed ->
                if (phase is Phase.Resolving) finish(Result.Failure(event.error)) else emptyList()
            is TransferEvent.SlotGranted -> slotGranted(event.tag, context)
            is TransferEvent.Progress -> progressed(event.tag, event.bytes, context)
            is TransferEvent.AttemptEnded -> attemptEnded(event, context)
            is TransferEvent.Saved -> saved(event.reason)
            is TransferEvent.GateChanged -> gateChanged(event.change, context)
            TransferEvent.Due -> due(context)
            is TransferEvent.Fail -> fail(event.error, context)
            is TransferEvent.Inspected -> checked(event.source, error = null, context)
            is TransferEvent.InspectFailed -> checked(found = null, event.error, context)
            is TransferEvent.Bound -> bound(event.context)
            // Its route checked its headers; it stages, downloads and moves nothing.
            TransferEvent.DestinationChecked, is TransferEvent.DestinationFailed, is TransferEvent.SpaceChecked,
            is TransferEvent.Staged, is TransferEvent.StageFailed, TransferEvent.StageSkipped,
            is TransferEvent.AttemptStarted, is TransferEvent.Checkpointed, is TransferEvent.CheckpointFailed,
            is TransferEvent.Moved, is TransferEvent.MoveFailed, is TransferEvent.PartialDeleted -> emptyList()
        }
    }

    // A stop of the hold run (§5.9) leaves nothing to save: its parts are regions of the source sent in place, with no
    // copy or partial file to checkpoint, each part S3 takes is written as it comes, and the record holds the upload
    // ID, its write confirmed before any part starts. The attempts in flight run on.
    override fun holdStopped(): List<TransferAction> {
        PumpDispatcher.checkCurrent()
        return emptyList()
    }

    override fun deepCopy(): TransferMachine {
        PumpDispatcher.checkCurrent()
        return MultipartUploadMachine(upload, watchdog?.copy(), parts.deepCopy()).also { copy ->
            copy.phase = phase
            copy.key = key
            copy.uploadId = uploadId
            copy.want = want
            copy.control = control
            copy.uploadIdSaved = uploadIdSaved
            copy.controlAttempts = controlAttempts
            copy.sourceCheck = sourceCheck
            copy.createBudget = createBudget.copy()
            copy.completeBudget = completeBudget.copy()
            copy.listBudget = listBudget.copy()
            copy.headBudget = headBudget.copy()
            copy.checkBudget = checkBudget.copy()
            copy.rebuilt = rebuilt
            copy.inheritsStallTimeout = inheritsStallTimeout
            copy.recordPaused = recordPaused
            copy.relisted = relisted
            copy.ending = ending
            copy.item = item
            copy.transferred = transferred
            copy.startedAtMs = startedAtMs
        }
    }

    // What the handle shows: in progress while a part runs or the upload completes, paused while paused, and waiting
    // while no bytes move, as while ListParts or HeadObject runs (D14).
    private val state: S3TransferState
        get() = when (val current = phase) {
            is Phase.Resolving -> if (current.paused) S3TransferState.PAUSED else S3TransferState.WAITING
            is Phase.Creating -> if (current.paused) S3TransferState.PAUSED else S3TransferState.WAITING
            Phase.Paused -> S3TransferState.PAUSED
            Phase.Uploading -> if (parts.isRunning) S3TransferState.IN_PROGRESS else S3TransferState.WAITING
            Phase.Checking, is Phase.Completing -> S3TransferState.IN_PROGRESS
            is Phase.Confirming -> if (current.paused) S3TransferState.PAUSED else S3TransferState.WAITING
            // No part runs until the check is through.
            is Phase.Reattaching -> if (current.paused) S3TransferState.PAUSED else S3TransferState.WAITING
            is Phase.Reconciling -> if (current.paused) S3TransferState.PAUSED else S3TransferState.WAITING
            Phase.Idle, is Phase.CreatingBackoff, is Phase.CompletingBackoff, is Phase.Relisting, is Phase.Aborting ->
                S3TransferState.WAITING
            is Phase.Finished -> current.state
        }

    // Commands

    private fun start(context: MachineContext): List<TransferAction> {
        if (phase != Phase.Idle) return emptyList()
        if (parts.plan == null) return finish(Result.Failure(tooLarge()))
        startedAtMs = context.wallNow
        phase = Phase.Resolving(paused = false)
        return listOf(TransferAction.ResolveKey(upload.path))
    }

    private fun pause(context: MachineContext): List<TransferAction> = when (val current = phase) {
        is Phase.Resolving -> {
            phase = Phase.Resolving(paused = true)
            emptyList()
        }
        // The Create can't be stopped: the upload is paused once it is made.
        is Phase.Creating -> if (current.paused) {
            emptyList()
        } else {
            phase = Phase.Creating(paused = true)
            persist(WriteReason.PAUSED)
        }
        // No Create is in flight, so the upload pauses before it, and a resume sends it.
        is Phase.CreatingBackoff -> {
            phase = Phase.Paused
            persist(WriteReason.PAUSED)
        }
        Phase.Uploading -> {
            watchdog?.disarm()
            phase = Phase.Paused
            // The file may change while paused, so an inspection in flight starts no part.
            if (sourceCheck == SourceCheck.ASKED) sourceCheck = SourceCheck.STALE
            persist(WriteReason.PAUSED) + stopParts(context) + withdrawWant()
        }
        // HeadObject can't be stopped, and decides; the upload shows paused meanwhile.
        is Phase.Confirming -> {
            if (!current.cancelRequested) phase = current.copy(paused = true)
            emptyList()
        }
        // Its bind saves it paused; the check still runs, and no part starts after it.
        is Phase.Reattaching -> {
            phase = Phase.Reattaching(paused = true)
            emptyList()
        }
        is Phase.Reconciling -> if (current.paused) {
            emptyList()
        } else {
            phase = current.copy(paused = true)
            persist(WriteReason.PAUSED)
        }
        // S3 holds every part once it checks the file before the Complete, and nothing stops a Complete, in flight or
        // due, nor ListParts deciding one, nor an abort (T7).
        Phase.Idle, Phase.Paused, Phase.Checking, is Phase.Completing, is Phase.CompletingBackoff, is Phase.Relisting,
        is Phase.Aborting, is Phase.Finished -> emptyList()
    }

    private fun resume(context: MachineContext): List<TransferAction> = when (val current = phase) {
        is Phase.Resolving -> {
            phase = Phase.Resolving(paused = false)
            emptyList()
        }
        is Phase.Creating -> if (current.paused) {
            resetBudgets()
            phase = Phase.Creating(paused = false)
            persist(WriteReason.RESUMED)
        } else {
            emptyList()
        }
        Phase.Paused -> {
            resetBudgets()
            when {
                uploadId != null -> {
                    phase = Phase.Uploading
                    expireStops(context)
                    persist(WriteReason.RESUMED) + askSlot()
                }
                // Paused before the Create, whose key is known: the resume sends it.
                key != null -> {
                    val create = sendCreate()
                    persist(WriteReason.RESUMED) + create
                }
                else -> emptyList()
            }
        }
        is Phase.Confirming -> {
            phase = current.copy(paused = false)
            emptyList()
        }
        is Phase.Reattaching -> {
            phase = Phase.Reattaching(paused = false)
            emptyList()
        }
        // The parts start once the check is through.
        is Phase.Reconciling -> if (current.paused) {
            resetBudgets()
            phase = current.copy(paused = false)
            persist(WriteReason.RESUMED)
        } else {
            emptyList()
        }
        Phase.Idle, is Phase.CreatingBackoff, Phase.Uploading, Phase.Checking, is Phase.Completing,
        is Phase.CompletingBackoff, is Phase.Relisting, is Phase.Aborting, is Phase.Finished -> emptyList()
    }

    private fun cancel(context: MachineContext): List<TransferAction> = when (val current = phase) {
        Phase.Idle, is Phase.Resolving -> finish(Result.Failure(cancelled()))
        is Phase.Creating -> awaitCreate(cancelled())
        // No Complete has been sent, so S3 has made no object.
        is Phase.CreatingBackoff, Phase.Uploading, Phase.Paused, Phase.Checking -> end(cancelled(), context)
        // The Complete in flight decides; the cancel is saved at once, so a relaunch meanwhile aborts the upload.
        is Phase.Completing -> if (current.cancelRequested) {
            emptyList()
        } else {
            phase = current.copy(cancelRequested = true)
            persistTerminal(cancelled())
        }
        // The backoff stands in for the SDK's retries of Swift's Complete, which a cancel doesn't stop (D41), and the
        // Complete that failed may have made the object: the cancel is saved at once, and the next Complete decides.
        is Phase.CompletingBackoff -> if (current.cancelRequested) {
            emptyList()
        } else {
            phase = current.copy(cancelRequested = true)
            persistTerminal(cancelled())
        }
        // The last Complete failed, so the cancel ends the upload now.
        is Phase.Relisting -> cancelControl() + finish(Result.Failure(cancelled()))
        // No part runs, and no Complete has been sent: the upload S3 holds, if any, is aborted at once.
        is Phase.Reattaching -> end(cancelled(), context)
        is Phase.Reconciling -> cancelControl() + end(cancelled(), context)
        // S3 has no such upload: HeadObject decides whether it made the object, one sent after the cancel at its first
        // failure.
        is Phase.Confirming -> {
            phase = current.copy(paused = false, cancelRequested = true)
            emptyList()
        }
        is Phase.Aborting, is Phase.Finished -> emptyList()
    }

    // Startup cleanup ends a stored upload as a cancel does, but once the Complete is sent it leaves it, in flight or
    // waiting to be sent again, and what decides one, to S3: the source's change no longer matters. The check's
    // ListParts answers first (d5befa530, d9c01a2a2).
    private fun fail(error: AmplifyS3Exception, context: MachineContext): List<TransferAction> = when (phase) {
        Phase.Idle, is Phase.Resolving -> finish(Result.Failure(error))
        is Phase.Creating -> awaitCreate(error)
        is Phase.CreatingBackoff, Phase.Uploading, Phase.Paused, Phase.Checking, is Phase.Reattaching ->
            end(error, context)
        is Phase.Reconciling -> {
            ending = error
            emptyList()
        }
        is Phase.Completing, is Phase.CompletingBackoff, is Phase.Relisting, is Phase.Confirming, is Phase.Aborting,
        is Phase.Finished -> emptyList()
    }

    // The key and the Create

    private fun resolved(resolvedKey: String): List<TransferAction> {
        val current = phase as? Phase.Resolving ?: return emptyList()
        key = resolvedKey
        if (current.paused) {
            phase = Phase.Paused
            return persist(WriteReason.KEY_RESOLVED)
        }
        val create = sendCreate()
        return persist(WriteReason.KEY_RESOLVED) + create
    }

    private fun sendCreate(): List<TransferAction> {
        val target = target() ?: return emptyList()
        phase = Phase.Creating(paused = false)
        val request = CreateRequest(target, upload.contentType, upload.metadata, upload.sse)
        return listOf(TransferAction.StartAttempt(nextControl(), AttemptRequest.Create(request)))
    }

    // The Create in flight can't be stopped, nor cut by a block: its result ends the upload, and an upload it made is
    // aborted (T8).
    private fun awaitCreate(error: AmplifyS3Exception): List<TransferAction> {
        ending = error
        phase = Phase.Aborting(awaitingCreate = true)
        return persistTerminal(error)
    }

    private fun createEnded(
        paused: Boolean,
        outcome: AttemptOutcome,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> = when (outcome) {
        // The transport fails a Create S3 answers without an upload ID with this error (PR 19), which the policy fails
        // at once; a blank one it passes fails the same way.
        is AttemptOutcome.Created -> if (outcome.uploadId.isBlank()) {
            finish(Result.Failure(TransportErrors.missingUploadId()))
        } else {
            uploadId = outcome.uploadId
            phase = if (paused) Phase.Paused else Phase.Uploading
            // Parts start once this write is done, so a crash before then leaks at most an empty upload (§5.22).
            persist(WriteReason.UPLOAD_ID, confirm = true)
        }
        is AttemptOutcome.Failed -> createFailed(paused, outcome, countable, context)
        AttemptOutcome.Interrupted -> createFailed(paused, cancelledFromOutside(), countable, context)
        else -> unexpected(outcome)
    }

    private fun createFailed(
        paused: Boolean,
        failure: AttemptOutcome.Failed,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> =
        when (val decision = context.retry.decide(failure, S3Action.CREATE_MULTIPART, countable, createBudget)) {
            RetryDecision.RetryNow -> if (paused) pausedBeforeCreate() else sendCreate()
            is RetryDecision.RetryAfter -> if (paused) {
                pausedBeforeCreate()
            } else {
                phase = Phase.CreatingBackoff(context.now.plusSaturating(decision.delay))
                emptyList()
            }
            is RetryDecision.Fail -> finish(Result.Failure(decision.error))
        }

    // Paused before the Create, as its paused record says; a resume sends it.
    private fun pausedBeforeCreate(): List<TransferAction> {
        phase = Phase.Paused
        return emptyList()
    }

    // Parts

    // Asks for a slot for the lowest pending part, once the upload ID's write is done, and one want at a time; a file is
    // inspected first, one inspection at a time (D47).
    private fun askSlot(): List<TransferAction> {
        if (phase != Phase.Uploading || !uploadIdSaved || want != null || parts.firstPending == null) {
            return emptyList()
        }
        val source = upload.source as? PartSource.OfFile
        if (source?.sameFile == null) return wantPart()
        if (sourceCheck != SourceCheck.NONE) return emptyList()
        sourceCheck = SourceCheck.ASKED
        return listOf(TransferAction.Inspect(source.file))
    }

    private fun wantPart(): List<TransferAction> {
        val number = parts.firstPending ?: return emptyList()
        val tag = parts.beginAttempt(number, upload.id) ?: return emptyList()
        want = tag
        return listOf(TransferAction.WantSlot(tag))
    }

    // An inspection's answer: one asked before a pause asks again, if a part still waits; one asked while uploading
    // starts the lowest pending part's want, and one asked once S3 holds every part the Complete, if the file is still
    // the one the route inspected; else it ends the upload. Once the upload ends, none acts.
    private fun checked(
        found: SourceIdentity?,
        error: AmplifyS3Exception?,
        context: MachineContext
    ): List<TransferAction> {
        val asked = sourceCheck
        if (asked == SourceCheck.NONE) return emptyList()
        sourceCheck = SourceCheck.NONE
        if (asked == SourceCheck.STALE) return askSlot()
        val checking = phase == Phase.Checking
        if (!checking && (phase != Phase.Uploading || want != null || parts.firstPending == null)) return emptyList()
        if (error != null) return end(stagedCopyError(error), context)
        val source = upload.source as PartSource.OfFile
        val same = checkNotNull(source.sameFile)(source.identity, checkNotNull(found), source.file)
        return when {
            !same -> end(stagedCopyError(UploadSourceErrors.changed()), context)
            checking -> complete()
            else -> wantPart()
        }
    }

    // S3 holds every part: a file, the app's or uploadData's staged copy, is inspected once more, as no request reads it
    // after the last part's check, so a write during any part's wait for its slot or its send ends the upload before
    // the Complete joins two versions of the file (D47); any other source, as an array, completes at once. No inspection
    // is in flight: the last want followed one's answer.
    private fun checkBeforeComplete(): List<TransferAction> {
        val source = upload.source as? PartSource.OfFile
        if (source?.sameFile == null) return complete()
        watchdog?.disarm()
        phase = Phase.Checking
        sourceCheck = SourceCheck.ASKED
        return withdrawWant() + TransferAction.Inspect(source.file)
    }

    // A want given up, which nothing then grants (D45).
    private fun withdrawWant(): List<TransferAction> {
        val tag = want ?: return emptyList()
        want = null
        return listOf(TransferAction.CancelAttempt(tag))
    }

    // The slot it wants starts its part; a grant it doesn't want asks for nothing, so the slot lapses back (D45).
    private fun slotGranted(tag: AttemptTag, context: MachineContext): List<TransferAction> {
        if (tag != want) return emptyList()
        want = null
        val part = parts[tag.part]
        if (phase != Phase.Uploading || part == null || part.state != PartState.Pending) return askSlot()
        val target = target()
        val id = uploadId
        if (target == null || id == null) return emptyList()
        parts.set(part.number, PartState.Running(tag, sent = 0))
        watchdog?.arm(context.now)
        val request = AttemptRequest.UploadPart(
            PartRequest(target, id, part.number, part.size),
            upload.source.body(part.offset, part.size)
        )
        return listOf(TransferAction.StartAttempt(tag, request)) + askSlot()
    }

    private fun progressed(tag: AttemptTag, bytes: Long, context: MachineContext): List<TransferAction> {
        val part = parts[tag.part] ?: return emptyList()
        val running = part.state as? PartState.Running ?: return emptyList()
        if (running.tag != tag) return emptyList()
        // At most the part's size, and never fewer than reported before (T9).
        parts.set(part.number, running.copy(sent = minOf(maxOf(running.sent, bytes), part.size)))
        countProgress()
        // Once every running part's body is sent, the engine's socket timeouts bound the wait for S3's answers; a
        // report below a part's size arms the watchdog again, its count grown or not (§5.19).
        if (bytes >= part.size && !parts.isSending) watchdog?.disarm() else watchdog?.arm(context.now)
        return emptyList()
    }

    private fun partEnded(
        tag: AttemptTag,
        outcome: AttemptOutcome,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> {
        val part = parts[tag.part] ?: return createdElsewhere(outcome)
        return when (val current = part.state) {
            is PartState.Running -> if (current.tag == tag) {
                runningEnded(part, outcome, countable, context)
            } else {
                createdElsewhere(outcome)
            }
            is PartState.Stopping -> if (current.tag == tag) {
                stoppedEnded(part, outcome, context)
            } else {
                createdElsewhere(outcome)
            }
            else -> createdElsewhere(outcome)
        }
    }

    private fun runningEnded(
        part: Part,
        outcome: AttemptOutcome,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> = when (outcome) {
        is AttemptOutcome.UploadPart -> uploaded(part.number, outcome.eTag, context)
        is AttemptOutcome.Failed -> partFailed(part, outcome, countable, context)
        AttemptOutcome.Interrupted -> partFailed(part, cancelledFromOutside(), countable, context)
        else -> {
            parts.set(part.number, PartState.Pending)
            createdElsewhere(outcome) + end(unexpectedAnswer(), context)
        }
    }

    private fun partFailed(
        part: Part,
        failure: AttemptOutcome.Failed,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> {
        // The part's own budget, which the policy spends in place; uploadData's texts name the data, as Swift's do.
        val action = if (upload.kind == TransferKind.UPLOAD_DATA) S3Action.UPLOAD_DATA else S3Action.UPLOAD
        val decision = context.retry.decide(failure, action, countable, part.budget)
        return when (decision) {
            RetryDecision.RetryNow -> {
                parts.set(part.number, PartState.Pending)
                disarmUnlessSending()
                askSlot()
            }
            is RetryDecision.RetryAfter -> {
                // It gives up its slot while it waits.
                parts.set(part.number, PartState.BackingOff(context.now.plusSaturating(decision.delay)))
                disarmUnlessSending()
                emptyList()
            }
            is RetryDecision.Fail -> {
                parts.set(part.number, PartState.Pending)
                // A rebuilt upload's check may have been skipped: its part's NoSuchUpload goes to HeadObject too.
                if (rebuilt && RetryPolicy.classify(failure) == RetryClass.NO_SUCH_UPLOAD) {
                    confirmGone(decision.error, paused = false, cancelRequested = false, context)
                } else {
                    end(stagedCopyError(decision.error), context)
                }
            }
        }
    }

    // uploadData's staged copy found missing, changed or unreadable by a check, or gone since one by a part's request,
    // fails with the copy's texts, as its single PUT's does.
    private fun stagedCopyError(error: AmplifyS3Exception): AmplifyS3Exception {
        val staged = upload.kind == TransferKind.UPLOAD_DATA && upload.source is PartSource.OfFile
        return if (staged) UploadDataErrors.ofStagedCopy(error) else error
    }

    // A stopped attempt that finished first left S3 its part, which counts while the upload goes on (T6, T7).
    private fun stoppedEnded(part: Part, outcome: AttemptOutcome, context: MachineContext): List<TransferAction> {
        val going = phase == Phase.Uploading || phase == Phase.Paused
        if (going && outcome is AttemptOutcome.UploadPart && outcome.eTag.isNotBlank()) {
            return uploaded(part.number, outcome.eTag, context)
        }
        parts.set(part.number, PartState.Pending)
        val aborting = phase == Phase.Aborting(awaitingCreate = false)
        return when {
            aborting && !parts.isStopping -> finish(Result.Failure(ending ?: cancelled()))
            else -> createdElsewhere(outcome) + askSlot()
        }
    }

    // S3 holds part [number]: its ETag is written, and once S3 holds every part the upload completes, its file checked.
    private fun uploaded(number: Int, eTag: String, context: MachineContext): List<TransferAction> {
        if (eTag.isBlank()) {
            // The Complete couldn't name it: the transport's error for a part without an ETag (PR 19), as Swift's
            // machine fails one.
            parts.set(number, PartState.Pending)
            return end(TransportErrors.missingPartETag(), context)
        }
        parts.set(number, PartState.Uploaded(eTag))
        countProgress()
        if (parts.isSending) watchdog?.arm(context.now) else watchdog?.disarm()
        val written = persistPart(number, eTag)
        return if (parts.allUploaded) written + checkBeforeComplete() else written + askSlot()
    }

    // Stops the running parts, whose results still come (T6), and sets those backing off pending again.
    private fun stopParts(context: MachineContext): List<TransferAction> = parts.unsettledNumbers.mapNotNull { number ->
        when (val current = parts[number]?.state) {
            is PartState.Running -> {
                parts.set(number, PartState.Stopping(current.tag, context.now.plusSaturating(STOP_TIMEOUT_NANOS)))
                TransferAction.StopAttempt(current.tag)
            }
            is PartState.BackingOff -> {
                parts.set(number, PartState.Pending)
                null
            }
            else -> null
        }
    }

    // Takes every stopped attempt whose 30 s are over as ended: its part is pending again (T6).
    private fun expireStops(context: MachineContext) {
        parts.unsettledNumbers.forEach { number ->
            val current = parts[number]?.state
            if (current is PartState.Stopping && current.until <= context.now) parts.set(number, PartState.Pending)
        }
    }

    private fun wakeBackoffs(context: MachineContext) {
        parts.unsettledNumbers.forEach { number ->
            val current = parts[number]?.state
            if (current is PartState.BackingOff && current.until <= context.now) parts.set(number, PartState.Pending)
        }
    }

    // Stops watching for a stall unless a running part has bytes left to send.
    private fun disarmUnlessSending() {
        if (!parts.isSending) watchdog?.disarm()
    }

    // Only the parts are watched, and only while uploading: the watchdog, armed while a part sends, follows the gate;
    // one every body's end disarmed stays so, and a control request's result decides alone (§5.19, spike S6).
    private fun gateChanged(change: GateChange, context: MachineContext): List<TransferAction> {
        if (phase == Phase.Uploading) watchdog?.gateChanged(change, context.now)
        return emptyList()
    }

    // A stall after the gate changed under the parts in flight is the engine's doing, not theirs: each running part is
    // cancelled and backs off, uncounted, and the next attempts start clean (§5.19, spike S6).
    private fun interrupted(context: MachineContext): List<TransferAction> {
        watchdog?.disarm()
        val stall = AttemptOutcome.Failed(AttemptInterruption.stalled())
        val cancelled = parts.unsettledNumbers.flatMap { number ->
            val part = parts[number]
            val running = part?.state as? PartState.Running ?: return@flatMap emptyList()
            listOf(TransferAction.CancelAttempt(running.tag)) + partFailed(part, stall, countable = false, context)
        }
        wakeBackoffs(context)
        expireStops(context)
        return cancelled + askSlot()
    }

    private fun countProgress() {
        transferred = maxOf(transferred, parts.uploadedBytes + parts.sentBytes)
    }

    // The Complete and what decides it

    // Sends the Complete; one sent after a cancel decides it.
    private fun complete(cancelRequested: Boolean = false): List<TransferAction> {
        val target = target() ?: return emptyList()
        val id = uploadId ?: return emptyList()
        watchdog?.disarm()
        phase = Phase.Completing(cancelRequested, sentAfterCancel = cancelRequested)
        val request = CompleteRequest(target, id, parts.uploadedParts)
        return withdrawWant() + TransferAction.StartAttempt(nextControl(), AttemptRequest.Complete(request))
    }

    private fun completeEnded(
        current: Phase.Completing,
        outcome: AttemptOutcome,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> = when (outcome) {
        is AttemptOutcome.Completed -> completed(outcome.result.eTag, outcome.result.versionId)
        is AttemptOutcome.Failed -> completeFailed(current, outcome, countable, context)
        AttemptOutcome.Interrupted -> completeFailed(current, cancelledFromOutside(), countable, context)
        else -> unexpected(outcome)
    }

    private fun completeFailed(
        current: Phase.Completing,
        failure: AttemptOutcome.Failed,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> {
        when (RetryPolicy.classify(failure)) {
            // An earlier Complete whose answer was lost may have made the object (MC 22): HeadObject decides, and
            // nothing is aborted, since S3 has no such upload.
            RetryClass.NO_SUCH_UPLOAD -> return confirmGone(
                RetryPolicy.mapped(failure, S3Action.COMPLETE_MULTIPART),
                paused = false,
                current.cancelRequested,
                context
            )
            // A late write of an earlier attempt can replace a part S3 holds; its ETag is then S3's to give, once.
            RetryClass.INVALID_PART -> if (!current.cancelRequested && !relisted) {
                relisted = true
                ending = RetryPolicy.mapped(failure, S3Action.COMPLETE_MULTIPART)
                return sendListParts()
            }
            else -> Unit
        }
        val decision = context.retry.decide(failure, S3Action.COMPLETE_MULTIPART, countable, completeBudget)
        // S3 may have made the object of a Complete whose answer was lost, so a cancel while it was in flight lets one
        // more decide, as the SDK's retries of Swift's would (D41); that one's failure ends the upload.
        return when {
            decision is RetryDecision.Fail ->
                finish(Result.Failure(if (current.cancelRequested) cancelled() else decision.error))
            current.sentAfterCancel -> finish(Result.Failure(cancelled()))
            decision is RetryDecision.RetryAfter -> {
                phase = Phase.CompletingBackoff(context.now.plusSaturating(decision.delay), current.cancelRequested)
                emptyList()
            }
            else -> complete(current.cancelRequested)
        }
    }

    private fun sendListParts(): List<TransferAction> {
        val target = target() ?: return emptyList()
        val id = uploadId ?: return emptyList()
        phase = Phase.Relisting(until = null)
        val request = ListPartsRequest(target, id)
        return listOf(TransferAction.StartAttempt(nextControl(), AttemptRequest.ListParts(request)))
    }

    private fun listEnded(outcome: AttemptOutcome, countable: Boolean, context: MachineContext): List<TransferAction> =
        when (outcome) {
            is AttemptOutcome.PartsListed -> listed(outcome.parts)
            is AttemptOutcome.Failed -> listFailed(outcome, countable, context)
            AttemptOutcome.Interrupted -> listFailed(cancelledFromOutside(), countable, context)
            else -> unexpected(outcome)
        }

    // The Complete goes again with S3's ETags only when S3 holds every part at the plan's size (§5.7); one listed
    // without its size counts, as Swift's reconcile takes one, since only one of another size isn't the plan's.
    private fun listed(listed: List<ListedPart>): List<TransferAction> {
        val held = listed.associateBy { it.number }
        val matching = (1..parts.count).all { number ->
            val part = held[number]
            part != null && (part.size == null || part.size == parts[number]?.size) && part.eTag.isNotBlank()
        }
        if (!matching) return finish(Result.Failure(ending ?: unexpectedAnswer()))
        val written = (1..parts.count).flatMap { number ->
            val eTag = held.getValue(number).eTag
            if ((parts[number]?.state as? PartState.Uploaded)?.eTag == eTag) {
                emptyList()
            } else {
                parts.set(number, PartState.Uploaded(eTag))
                persistPart(number, eTag)
            }
        }
        return written + complete()
    }

    private fun listFailed(
        failure: AttemptOutcome.Failed,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> {
        val decision = context.retry.decide(failure, S3Action.LIST_PARTS, countable, listBudget)
        return when (decision) {
            RetryDecision.RetryNow -> sendListParts()
            is RetryDecision.RetryAfter -> {
                phase = Phase.Relisting(context.now.plusSaturating(decision.delay))
                emptyList()
            }
            // The parts can't be checked, so the InvalidPart stands; an upload S3 no longer has isn't aborted.
            is RetryDecision.Fail -> {
                if (RetryPolicy.classify(failure) == RetryClass.NO_SUCH_UPLOAD) uploadId = null
                finish(Result.Failure(ending ?: decision.error))
            }
        }
    }

    // S3 has no such upload: the parts in flight stop, and HeadObject decides, else [error]; no abort (§5.7).
    private fun confirmGone(
        error: AmplifyS3Exception,
        paused: Boolean,
        cancelRequested: Boolean,
        context: MachineContext
    ): List<TransferAction> {
        watchdog?.disarm()
        ending = error
        val stops = stopParts(context) + withdrawWant()
        return stops + sendHead(cancelRequested, paused)
    }

    // Sends HeadObject; one sent after a cancel decides at its first failure.
    private fun sendHead(cancelRequested: Boolean, paused: Boolean = false): List<TransferAction> {
        val target = target() ?: return emptyList()
        phase = Phase.Confirming(until = null, paused, cancelRequested, sentAfterCancel = cancelRequested)
        return listOf(TransferAction.StartAttempt(nextControl(), AttemptRequest.Head(HeadRequest(target))))
    }

    private fun headEnded(
        current: Phase.Confirming,
        outcome: AttemptOutcome,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> = when (outcome) {
        is AttemptOutcome.Headed -> {
            // S3 has no such upload, so it is aborted neither way; the upload's object completes it, paused or not.
            uploadId = null
            if (made(outcome.result)) {
                completed(outcome.result.eTag, outcome.result.versionId)
            } else {
                finish(Result.Failure(if (current.cancelRequested) cancelled() else ending ?: cancelled()))
            }
        }
        is AttemptOutcome.Failed -> headFailed(current, outcome, countable, context)
        AttemptOutcome.Interrupted -> headFailed(current, cancelledFromOutside(), countable, context)
        else -> {
            uploadId = null
            unexpected(outcome)
        }
    }

    private fun headFailed(
        current: Phase.Confirming,
        failure: AttemptOutcome.Failed,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> {
        // As the Complete sent after a cancel does, so D43's uncounted failures can't keep a cancelled upload going;
        // whether S3 made the object isn't known, and S3 has no upload to abort.
        if (current.sentAfterCancel) {
            uploadId = null
            return finish(Result.Failure(cancelled()))
        }
        val decision = context.retry.decide(failure, S3Action.HEAD_UPLOADED, countable, headBudget)
        return when (decision) {
            RetryDecision.RetryNow -> sendHead(current.cancelRequested, current.paused)
            is RetryDecision.RetryAfter -> {
                phase = current.copy(until = context.now.plusSaturating(decision.delay))
                emptyList()
            }
            // Whether S3 made the object isn't known: the Complete's NoSuchUpload stands, with no abort.
            is RetryDecision.Fail -> {
                uploadId = null
                finish(Result.Failure(if (current.cancelRequested) cancelled() else ending ?: decision.error))
            }
        }
    }

    // Whether the upload made [head]: S3 holds every part, the ETag is the one those parts make, the size is the
    // source's, and S3 dated it no earlier than the start less the allowance, so another upload of the key, of as many
    // parts or not, isn't taken for it; S3 dates by its clock, the start by the device's. A header S3 didn't send,
    // the size included, takes no object, as in Swift.
    private fun made(head: HeadOutcome): Boolean {
        if (!parts.allUploaded) return false
        val expected = multipartETag(parts.uploadedParts) ?: return false
        val eTag = head.eTag?.trim('"')?.lowercase() ?: return false
        val modified = head.lastModifiedMs ?: return false
        val since = startedAtMs ?: return false
        return eTag == expected && head.size == upload.source.size && modified >= since - CLOCK_SKEW_ALLOWANCE_MS
    }

    // Its item: the ETag and version ID from S3, the rest from the request.
    private fun completed(eTag: String?, versionId: String?): List<TransferAction> {
        val key = key ?: return finish(Result.Failure(unexpectedAnswer()))
        val made = S3Item(
            path = key,
            size = upload.source.size,
            eTag = eTag,
            contentType = upload.contentType,
            metadata = upload.metadata,
            versionId = versionId
        )
        item = made
        return finish(Result.Success(TransferValue.Upload(S3UploadResult(made))))
    }

    // After a relaunch

    // Takes its client's stall timeout unless its record had one (D15), saves its restart, and checks its parts, paused
    // or not; with no upload ID it creates the upload again unless paused (§5.17 step 4).
    private fun bound(context: ServiceContext): List<TransferAction> {
        if (inheritsStallTimeout) {
            inheritsStallTimeout = false
            watchdog = StallWatchdog.of(context.settings.progressStallTimeout)
        }
        val current = phase as? Phase.Reattaching ?: return emptyList()
        val next = when {
            uploadId != null -> sendCheck(current.paused)
            current.paused -> {
                phase = Phase.Paused
                emptyList()
            }
            else -> sendCreate()
        }
        val saved = when {
            !current.paused -> persist(WriteReason.RESTARTED)
            recordPaused -> emptyList()
            else -> persist(WriteReason.PAUSED)
        }
        return saved + next
    }

    // The check's ListParts, which no part starts before.
    private fun sendCheck(paused: Boolean): List<TransferAction> {
        val target = target() ?: return emptyList()
        val id = uploadId ?: return emptyList()
        phase = Phase.Reconciling(paused, until = null)
        val request = ListPartsRequest(target, id)
        return listOf(TransferAction.StartAttempt(nextControl(), AttemptRequest.ListParts(request)))
    }

    private fun checkEnded(
        current: Phase.Reconciling,
        outcome: AttemptOutcome,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> = when (outcome) {
        is AttemptOutcome.PartsListed -> partsListed(outcome.parts, current.paused, context)
        is AttemptOutcome.Failed -> checkFailed(current, outcome, countable, context)
        AttemptOutcome.Interrupted -> checkFailed(current, cancelledFromOutside(), countable, context)
        else -> unexpected(outcome)
    }

    // Swift's partsListed: S3's ETag wins for a part of the plan's size or none, and any other part is sent again; a
    // listing the pager ended early is S3's answer, as in Swift.
    private fun partsListed(listed: List<ListedPart>, paused: Boolean, context: MachineContext): List<TransferAction> {
        val held = listed.associateBy { it.number }
        val written = (1..parts.count).flatMap { number ->
            val part = parts[number] ?: return@flatMap emptyList()
            val eTag = held[number]?.takeIf {
                it.size == null || it.size == part.size
            }?.eTag?.takeIf { it.isNotBlank() }
            val stored = (part.state as? PartState.Uploaded)?.eTag
            when {
                eTag != null && eTag != stored -> {
                    parts.set(number, PartState.Uploaded(eTag))
                    persistPart(number, eTag)
                }
                eTag == null && stored != null -> {
                    parts.set(number, PartState.Pending)
                    emptyList()
                }
                else -> emptyList()
            }
        }
        countProgress()
        return written + reconciled(paused, context)
    }

    // NoSuchUpload goes to HeadObject; one that may pass is sent again, within its budget once cleanup failed the
    // upload (d9c01a2a2); a refusal skips the check, the stored parts standing.
    private fun checkFailed(
        current: Phase.Reconciling,
        failure: AttemptOutcome.Failed,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> {
        if (RetryPolicy.classify(failure) == RetryClass.NO_SUCH_UPLOAD) {
            val gone = RetryPolicy.mapped(failure, S3Action.LIST_PARTS)
            return confirmGone(gone, current.paused, cancelRequested = false, context)
        }
        val decision = if (ending == null) {
            context.retry.checkDecision(failure, countable, checkBudget)
        } else {
            context.retry.decide(failure, S3Action.LIST_PARTS, countable, checkBudget)
        }
        return when (decision) {
            RetryDecision.RetryNow -> sendCheck(current.paused)
            is RetryDecision.RetryAfter -> {
                phase = current.copy(until = context.now.plusSaturating(decision.delay))
                emptyList()
            }
            is RetryDecision.Fail -> reconciled(current.paused, context)
        }
    }

    // Every part S3 holds completes it without the file, as Swift's does; else it ends or goes on.
    private fun reconciled(paused: Boolean, context: MachineContext): List<TransferAction> {
        if (parts.allUploaded) return complete()
        ending?.let { return end(it, context) }
        if (paused) {
            phase = Phase.Paused
            return emptyList()
        }
        phase = Phase.Uploading
        return askSlot()
    }

    // Control results

    private fun attemptEnded(event: TransferEvent.AttemptEnded, context: MachineContext): List<TransferAction> {
        val tag = event.tag
        if (tag.transfer != upload.id) return emptyList()
        if (tag.part != 0) return partEnded(tag, event.outcome, event.countable, context)
        // A control result is its own only for the request in flight (T5); a Create result it doesn't await is
        // aborted, unless it is the upload's own (T8).
        if (tag != control) return createdElsewhere(event.outcome)
        control = null
        return when (val current = phase) {
            is Phase.Creating -> createEnded(current.paused, event.outcome, event.countable, context)
            is Phase.Aborting -> {
                (event.outcome as? AttemptOutcome.Created)?.uploadId?.takeIf { it.isNotBlank() }?.let { uploadId = it }
                finish(Result.Failure(ending ?: cancelled()))
            }
            is Phase.Completing -> completeEnded(current, event.outcome, event.countable, context)
            is Phase.Relisting -> listEnded(event.outcome, event.countable, context)
            is Phase.Confirming -> headEnded(current, event.outcome, event.countable, context)
            is Phase.Reconciling -> checkEnded(current, event.outcome, event.countable, context)
            // No control request is in flight in these.
            Phase.Idle, is Phase.Resolving, is Phase.CreatingBackoff, Phase.Uploading, Phase.Paused, Phase.Checking,
            is Phase.CompletingBackoff, is Phase.Finished, is Phase.Reattaching -> createdElsewhere(event.outcome)
        }
    }

    private fun createdElsewhere(outcome: AttemptOutcome): List<TransferAction> {
        val created = outcome as? AttemptOutcome.Created ?: return emptyList()
        val target = target() ?: return emptyList()
        if (created.uploadId == uploadId || created.uploadId.isBlank()) return emptyList()
        return listOf(TransferAction.AbortUpload(AbortRequest(target, created.uploadId)))
    }

    // An answer of another request than the one in flight: the coordinator's bug, which ends the upload.
    private fun unexpected(outcome: AttemptOutcome): List<TransferAction> =
        createdElsewhere(outcome) + finish(Result.Failure(unexpectedAnswer()))

    private fun cancelControl(): List<TransferAction> {
        val tag = control ?: return emptyList()
        control = null
        return listOf(TransferAction.CancelAttempt(tag))
    }

    private fun nextControl(): AttemptTag {
        controlAttempts += 1
        return AttemptTag(upload.id, 0, controlAttempts).also { control = it }
    }

    private fun saved(reason: WriteReason): List<TransferAction> {
        if (reason != WriteReason.UPLOAD_ID || uploadId == null || uploadIdSaved) return emptyList()
        uploadIdSaved = true
        return askSlot()
    }

    private fun due(context: MachineContext): List<TransferAction> = when (val current = phase) {
        Phase.Uploading -> {
            val stalled = watchdog?.takeIf { it.check(context.now) }
            when {
                stalled == null -> {
                    wakeBackoffs(context)
                    expireStops(context)
                    askSlot()
                }
                stalled.isInterrupted -> interrupted(context)
                else -> end(stalled.stalled(), context)
            }
        }
        // So that a stopped attempt that never reports keeps its part stopped no longer than 30 s (T6).
        Phase.Paused -> {
            expireStops(context)
            emptyList()
        }
        is Phase.Aborting -> if (current.awaitingCreate) {
            emptyList()
        } else {
            expireStops(context)
            if (parts.isStopping) emptyList() else finish(Result.Failure(ending ?: cancelled()))
        }
        is Phase.CreatingBackoff -> if (context.reached(current.until)) sendCreate() else emptyList()
        is Phase.CompletingBackoff ->
            if (context.reached(current.until)) complete(current.cancelRequested) else emptyList()
        is Phase.Relisting -> if (context.reached(current.until)) sendListParts() else emptyList()
        is Phase.Confirming ->
            if (context.reached(current.until)) sendHead(current.cancelRequested, current.paused) else emptyList()
        // Paused or not, the check goes on.
        is Phase.Reconciling -> if (context.reached(current.until)) sendCheck(current.paused) else emptyList()
        Phase.Idle, is Phase.Resolving, is Phase.Creating, Phase.Checking, is Phase.Completing, is Phase.Finished,
        is Phase.Reattaching -> emptyList()
    }

    // Ending

    // Ends the upload with [error]: the running parts stop, and once each has reported, or its 30 s are over, the
    // upload finishes and is aborted (T6); its terminal record is written at once, so a relaunch aborts, not resumes.
    private fun end(error: AmplifyS3Exception, context: MachineContext): List<TransferAction> {
        watchdog?.disarm()
        ending = error
        expireStops(context)
        val stops = stopParts(context) + withdrawWant()
        if (!parts.isStopping) return stops + finish(Result.Failure(error))
        phase = Phase.Aborting(awaitingCreate = false)
        return persistTerminal(error) + stops
    }

    // Writes the terminal record with what it knows now, then aborts an upload S3 holds that ends without its object
    // (T4); its record keeps the upload ID for the abort.
    private fun finish(outcome: TransferOutcome): List<TransferAction> {
        val error = (outcome as? Result.Failure)?.error
        val state = when (error) {
            null -> S3TransferState.COMPLETED
            is AmplifyS3CancelledException -> S3TransferState.CANCELLED
            else -> S3TransferState.FAILED
        }
        if (error == null) transferred = maxOf(transferred, upload.source.size)
        watchdog?.disarm()
        val actions = withdrawWant() + persistTerminal(error)
        phase = Phase.Finished(state)
        val target = target()
        val id = uploadId
        val abort = if (error != null && target != null && id != null) {
            listOf(TransferAction.AbortUpload(AbortRequest(target, id)))
        } else {
            emptyList()
        }
        // An array it no longer sends goes, so the ended machine a kept result holds keeps no payload.
        upload = upload.released()
        return actions + abort + TransferAction.Finish(outcome)
    }

    // Records

    private fun persist(reason: WriteReason, confirm: Boolean = false): List<TransferAction> {
        val status = when (state) {
            S3TransferState.PAUSED -> TransferStatus.PAUSED
            S3TransferState.IN_PROGRESS -> TransferStatus.IN_PROGRESS
            else -> TransferStatus.WAITING
        }
        return record(status, error = null)?.let { listOf(TransferAction.Persist(it, reason, confirm)) }.orEmpty()
    }

    // The record of the outcome decided: written at once, and again at the finish with what came since (T3).
    private fun persistTerminal(error: AmplifyS3Exception?): List<TransferAction> {
        val status = when (error) {
            null -> TransferStatus.COMPLETED
            is AmplifyS3CancelledException -> TransferStatus.CANCELLED
            else -> TransferStatus.FAILED
        }
        val record = record(status, error) ?: return emptyList()
        return listOf(TransferAction.Persist(record, WriteReason.TERMINAL))
    }

    // The record once the key is known: what a relaunch needs, the upload ID and part size with it; the coordinator
    // sets the revision and the dates. An app's file is named by its path, uploadData's staged copy by its name in the
    // staging directory.
    private fun record(status: TransferStatus, error: AmplifyS3Exception?): TransferRecord? {
        val key = key ?: return null
        val file = upload.source as? PartSource.OfFile
        val staged = upload.kind == TransferKind.UPLOAD_DATA
        val identity = file?.identity
        val made = item
        return TransferRecord(
            id = upload.id,
            revision = 0,
            sequence = 0,
            kind = upload.kind,
            status = status,
            key = key,
            createdAtMs = 0,
            updatedAtMs = 0,
            contentType = upload.contentType,
            metadata = upload.metadata,
            sse = upload.sse?.let(StoredSse::of),
            accelerate = upload.accelerate,
            stallTimeout = upload.stallTimeout,
            localPath = file?.file?.takeUnless { staged },
            stagedName = file?.file?.name?.takeIf { staged },
            sourceSize = identity?.size,
            sourceMtimeNs = identity?.mtimeNs,
            sourceCtimeNs = identity?.ctimeNs,
            sourceInode = identity?.inode,
            sourceDevice = identity?.device,
            totalBytes = upload.source.size,
            uploadId = uploadId,
            partSize = parts.plan?.partSize,
            resultETag = made?.eTag,
            resultVersionId = made?.versionId,
            resultSize = made?.size,
            resultContentType = made?.contentType,
            resultMetadata = made?.metadata,
            lastError = error?.let(StoredError::of)
        )
    }

    private fun persistPart(number: Int, eTag: String): List<TransferAction> {
        val part = parts[number] ?: return emptyList()
        return listOf(TransferAction.PersistPart(PartRecord(upload.id, number, part.size, eTag, updatedAtMs = 0)))
    }

    private fun resetBudgets() {
        parts.resetBudgets()
        createBudget = RetryBudget()
        completeBudget = RetryBudget()
        listBudget = RetryBudget()
        headBudget = RetryBudget()
        checkBudget = RetryBudget()
    }

    private fun target(): ObjectTarget? = key?.let { ObjectTarget(upload.scope, it, upload.accelerate) }

    /** Where the upload is. */
    internal sealed interface Phase {
        data object Idle : Phase

        /** Waiting for the key. */
        data class Resolving(val paused: Boolean) : Phase

        /** Waiting for the Create in flight. */
        data class Creating(val paused: Boolean) : Phase

        /** Waiting until [until] to send the Create again. */
        data class CreatingBackoff(val until: Long) : Phase

        /** Uploading its parts, each as its state says. */
        data object Uploading : Phase

        /**
         * No part starts until a resume, while stopped parts report or are taken as ended at their 30 s (T6); before
         * the Create when it has no upload ID.
         */
        data object Paused : Phase

        /** S3 holds every part; waiting for the inspection of a file before the Complete (D47). */
        data object Checking : Phase

        /** Waiting for the Complete in flight; [cancelRequested] once cancelled, [sentAfterCancel] if sent after it. */
        data class Completing(val cancelRequested: Boolean, val sentAfterCancel: Boolean) : Phase

        /** Waiting until [until] to send the Complete again; [cancelRequested] once cancelled: the next one decides. */
        data class CompletingBackoff(val until: Long, val cancelRequested: Boolean) : Phase

        /** Listing the parts S3 holds after the Complete's InvalidPart; backing off until [until] when set. */
        data class Relisting(val until: Long?) : Phase

        /**
         * Asking HeadObject whether S3 made the object after a NoSuchUpload; backing off until [until] when set.
         * [paused] once paused, which HeadObject doesn't stop; [cancelRequested] once cancelled, which it decides;
         * [sentAfterCancel] if the HeadObject in flight was sent after it, whose failure then ends the upload.
         */
        data class Confirming(
            val until: Long?,
            val paused: Boolean,
            val cancelRequested: Boolean,
            val sentAfterCancel: Boolean
        ) : Phase

        /** Ending once the Create in flight comes back ([awaitingCreate], T8), or once every stopped part has (T6). */
        data class Aborting(val awaitingCreate: Boolean) : Phase

        data class Finished(val state: S3TransferState) : Phase

        /** Rebuilt from its record, waiting for a client's context (§5.10); [paused] if saved or since paused so. */
        data class Reattaching(val paused: Boolean) : Phase

        /** Checking its parts with ListParts, which no part starts before; backing off until [until] when set. */
        data class Reconciling(val paused: Boolean, val until: Long?) : Phase
    }

    companion object {
        /** How long a stopped part's attempt has to report before it is taken as ended (T6). */
        const val STOP_TIMEOUT_NANOS = 30_000_000_000L

        /**
         * How much earlier than the upload's start, by the device's clock, S3 may date its object (§5.7): the clock
         * skew S3 allows a signed request. The SDK's skew correction lets the device's clock be further off (D42).
         */
        const val CLOCK_SKEW_ALLOWANCE_MS = 15 * 60 * 1_000L

        private const val HEX_DIGITS = "0123456789abcdef"

        /**
         * The upload [stored] saved unfinished, of [source], the app's file or uploadData's staged copy, which it then
         * owns, in [scope]'s bucket (§5.17 step 4): its record's request, its plan from its part size, its stored
         * parts and HeadObject's start from its creation. Null for a record it can't go on from: not an unfinished
         * upload's, without a part size the plan keeps, or with an unknown SSE.
         */
        fun rebuilt(stored: StoredTransfer, scope: ScopeKey, source: PartSource): MultipartUploadMachine? {
            val record = stored.record
            val kind = record.kind as? TransferKind ?: return null
            if (kind == TransferKind.DOWNLOAD_FILE) return null
            val status = record.status as? TransferStatus ?: return null
            if (status.isTerminal || status == TransferStatus.MOVING) return null
            val partSize = record.partSize ?: return null
            val sse = record.sse?.let { it.toOption() ?: return null }
            val upload = MultipartUpload(
                id = record.id,
                kind = kind,
                path = S3Path.fromString(record.key),
                scope = scope,
                accelerate = record.accelerate,
                contentType = record.contentType ?: UploadHeaders.DEFAULT_CONTENT_TYPE,
                metadata = record.metadata,
                sse = sse,
                stallTimeout = record.stallTimeout,
                source = source,
                partSize = partSize
            )
            val machine = MultipartUploadMachine(upload, record.stallTimeout?.let(StallWatchdog::of))
            if (machine.parts.plan?.partSize != partSize) return null
            val paused = status == TransferStatus.PAUSED
            machine.key = record.key
            machine.uploadId = record.uploadId
            // Its record holds the upload ID (§5.22).
            machine.uploadIdSaved = record.uploadId != null
            machine.startedAtMs = record.createdAtMs
            machine.rebuilt = true
            machine.inheritsStallTimeout = record.stallTimeout == null
            machine.recordPaused = paused
            stored.parts.forEach { part ->
                val planned = machine.parts[part.number]
                if (planned != null && planned.size == part.size && part.eTag.isNotBlank()) {
                    machine.parts.set(part.number, PartState.Uploaded(part.eTag))
                }
            }
            machine.countProgress()
            machine.phase = Phase.Reattaching(paused)
            return machine
        }

        /** A source that 10,000 parts of 5 GiB can't hold (§4.7). */
        fun tooLarge() = AmplifyS3ValidationException(
            "The file is too large to upload: a multipart upload holds at most 10,000 parts of 5 GiB.",
            "Upload a file of at most 53,687,091,200,000 bytes."
        )

        /** The upload's cancel: uploadFile's, whichever route it took. */
        fun cancelled() = UploadMachine.cancelled()

        /** An answer of another request than the attempt's, a coordinator bug. */
        fun unexpectedAnswer() = AmplifyS3UnknownException(
            "The upload got an answer to a request it didn't send.",
            "Start the upload again; if this happens again, report it."
        )

        /**
         * The ETag S3 gives the object a multipart upload of [parts] makes: the MD5 of the parts' 16-byte digests in
         * part order, in lower-case hex, then "-" and the parts' count; null for no parts, or a part whose ETag, quotes
         * trimmed, isn't 32 hex digits, which matches no object.
         */
        fun multipartETag(parts: List<CompletedPart>): String? {
            if (parts.isEmpty()) return null
            // S3's own formula, not a security check: an ETag names content, and proves nothing.
            val md5 = MessageDigest.getInstance("MD5")
            parts.forEach { part -> md5.update(digestOf(part.eTag) ?: return null) }
            return buildString {
                md5.digest().forEach { byte ->
                    append(HEX_DIGITS[(byte.toInt() shr 4) and 0xf])
                    append(HEX_DIGITS[byte.toInt() and 0xf])
                }
                append("-${parts.size}")
            }
        }

        // The 16 bytes of a part's ETag, the hex of an MD5, quotes trimmed; null for any other ETag.
        private fun digestOf(eTag: String): ByteArray? {
            val hex = eTag.trim('"')
            if (hex.length != 32) return null
            val digest = ByteArray(16)
            for (index in digest.indices) {
                val high = hexValue(hex[2 * index])
                val low = hexValue(hex[2 * index + 1])
                if (high < 0 || low < 0) return null
                digest[index] = ((high shl 4) or low).toByte()
            }
            return digest
        }

        // An ASCII hex digit's value, in either case; -1 for any other character.
        private fun hexValue(digit: Char): Int = when (digit) {
            in '0'..'9' -> digit - '0'
            in 'a'..'f' -> digit - 'a' + 10
            in 'A'..'F' -> digit - 'A' + 10
            else -> -1
        }

        // An Interrupted end of an attempt the machine didn't stop: cancelled from outside, a counted failure (§5.5).
        private fun cancelledFromOutside() = AttemptOutcome.Failed(ForeignCancellation(null))

        private fun MachineContext.reached(until: Long?): Boolean = until != null && until <= now
    }
}

/** What a [MultipartUploadMachine] holds, for tests. */
internal data class MultipartView(
    val phase: MultipartUploadMachine.Phase,
    val key: String?,
    val uploadId: String?,
    val uploadIdSaved: Boolean,
    val want: AttemptTag?,
    val control: AttemptTag?,
    val controlAttempts: Int,
    val controlBudgets: List<RetryBudget>,
    val relisted: Boolean,
    val ending: StoredError?,
    val item: S3Item?,
    val transferred: Long,
    val startedAtMs: Long?,
    val watchdogDeadline: Long?,
    val watchdogObserving: Boolean?,
    val watchdogHeld: Boolean?,
    val watchdogInterrupted: Boolean?,
    val sourceCheck: SourceCheck,
    val parts: List<Part>
) {
    // Never the key (D25).
    override fun toString(): String = "MultipartView(phase=$phase, uploadId=$uploadId, uploadIdSaved=$uploadIdSaved, " +
        "want=$want, control=$control, controlAttempts=$controlAttempts, controlBudgets=$controlBudgets, " +
        "relisted=$relisted, ending=$ending, eTag=${item?.eTag}, transferred=$transferred, startedAtMs=$startedAtMs, " +
        "watchdogDeadline=$watchdogDeadline, watchdogObserving=$watchdogObserving, watchdogHeld=$watchdogHeld, " +
        "watchdogInterrupted=$watchdogInterrupted, sourceCheck=$sourceCheck, parts=$parts)"
}

/** A multipart upload's inspection of a file before a part's want or the Complete (D47): one at a time. */
internal enum class SourceCheck {
    /** None in flight. */
    NONE,

    /** In flight: a file still the one the route inspected starts the lowest pending part's want, or the Complete. */
    ASKED,

    /** In flight, asked before a pause: its answer starts nothing, and another is asked if a part still waits. */
    STALE
}
