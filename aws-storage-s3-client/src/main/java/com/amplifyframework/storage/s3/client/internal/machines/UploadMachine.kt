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
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.PumpDispatcher
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.policy.RetryBudget
import com.amplifyframework.storage.s3.client.internal.policy.RetryDecision
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.policy.plusSaturating
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.StoredSse
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.internal.transport.UploadHeaders
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import java.io.File

/** What an uploadFile asks for, fixed when its operation returns; the machine's copies share it. */
internal class UploadRequest(
    val id: TransferId,
    val path: S3Path,
    /** The file to upload; a relative one fails as the upload starts. */
    val local: File,
    val scope: ScopeKey,
    val accelerate: Boolean,
    /** As sent: the option's, else `application/octet-stream` (D17). */
    val contentType: String,
    val metadata: Map<String, String>,
    val sse: S3ServerSideEncryption?,
    /** The upload's own stall timeout, which its records keep; null inherits the client's (D15). */
    val stallTimeout: S3StallTimeout?,
    /** A file larger than this many bytes is a multipart upload. */
    val multipartUploadThreshold: Long,
    /** The client's part size, which a multipart upload's parts start from. */
    val multipartUploadPartSize: Long
) {
    // Never the path, the key or the metadata (D25).
    override fun toString(): String = "UploadRequest(${id.value}, ${scope.hash16}, accelerate=$accelerate)"
}

/**
 * uploadFile's upload, a pure and total [TransferMachine], confined to its coordinator's pump (§5.14, §5.15): one
 * PutObject, or a multipart upload.
 * - in §4.7's order: a relative `local` fails at once; the file is inspected without being opened, so only a regular
 *   file the app can read goes on (D47); then the headers are checked (D17), with the metadata names' case, as in
 *   Swift, for a file larger than the threshold (`>`), which then goes to a [MultipartUploadMachine], started, and
 *   paused if the upload was, which gets every event from then on; otherwise the path resolves, and the rest of this
 *   list is the single-part route's;
 * - each attempt is one PutObject of the whole file, with its content type, metadata and SSE (D16), in a data-request
 *   slot (D45); every attempt after the first inspects the file again before it wants its slot, and one that isn't the
 *   file the upload inspected first, by [sameFile], fails the upload with `localFile`;
 * - a pause stops the running attempt, and a 2xx that attempt still reports completes the upload, also once a resume
 *   has started another (T7); a resume gives the request a new budget (D42) and sends the whole file again;
 * - the stall watchdog watches only while an attempt runs: armed at its start, re-armed by every progress report below
 *   the payload, and disarmed once the count reaches it, when the engine's socket timeouts bound the wait (§5.19); an
 *   empty file reports no progress, so its attempt is watched until it ends, as in Swift. Until it is disarmed, it
 *   follows the run gate (§5.8, spike S6): held while the gate is closed, armed for a full interval when it opens again
 *   or the network's epoch grows, and a stall after any change cancels the attempt and backs off, uncounted;
 * - its record is written once the key resolves, at each pause and resume, and at its end (§5.11); a stop of the hold
 *   run that kept the process asks for nothing ([holdStopped]), since a single PutObject has nothing to checkpoint,
 *   and a multipart upload's machine, which gets it too, has nothing either (§5.9).
 */
internal class UploadMachine private constructor(
    private val upload: UploadRequest,
    private val watchdog: StallWatchdog?,
    private val sameFile: (stored: SourceIdentity, now: SourceIdentity, file: File) -> Boolean,
    phase: Phase,
    private var source: SourceIdentity?,
    private var key: String?,
    private var attempt: Int,
    private var budget: RetryBudget,
    private var transferred: Long,
    private var item: S3Item?,
    private val stopped: MutableSet<AttemptTag>,
    // The multipart upload a file larger than the threshold went to, which gets every event from then on, the gate's
    // changes among them, which its parts' watchdog follows.
    private var multipart: MultipartUploadMachine?
) : TransferMachine {
    /**
     * A machine for [upload]: [watchdog] is the upload's own, null for none; [sameFile] is the identity rule of the
     * engine's file inspector, so the machine never reads the device's API level.
     */
    constructor(
        upload: UploadRequest,
        watchdog: StallWatchdog?,
        sameFile: (stored: SourceIdentity, now: SourceIdentity, file: File) -> Boolean
    ) : this(
        upload,
        watchdog,
        sameFile,
        Phase.Idle,
        source = null,
        key = null,
        attempt = 0,
        budget = RetryBudget(),
        transferred = 0,
        item = null,
        stopped = mutableSetOf(),
        multipart = null
    )

    /** Where the upload is; like every member, read only on its coordinator's pump. */
    var phase: Phase = phase
        get() {
            PumpDispatcher.checkCurrent()
            return field
        }
        private set

    // The tag of its latest attempt.
    private val currentTag: AttemptTag
        get() = AttemptTag(upload.id, 0, attempt)

    override val progress: S3TransferProgress
        get() {
            PumpDispatcher.checkCurrent()
            multipart?.let { return it.progress }
            return S3TransferProgress(transferred, source?.size?.let { maxOf(it, transferred) }, state)
        }

    override val deadline: Long?
        get() {
            PumpDispatcher.checkCurrent()
            multipart?.let { return it.deadline }
            return when (val current = phase) {
                is Phase.BackingOff -> current.until
                is Phase.Running -> watchdog?.deadline
                else -> null
            }
        }

    override val wantsStaging: Boolean
        get() {
            PumpDispatcher.checkCurrent()
            return false
        }

    // The app's own file, never deleted.
    override val ownedFile: File?
        get() {
            PumpDispatcher.checkCurrent()
            return null
        }

    // A stop of the hold run (§5.9) leaves nothing to save: the record already holds what a relaunch needs, and a
    // PutObject can't go on from a byte, so a killed attempt is sent again whole. The attempt in flight runs on. Handed
    // to a multipart upload, it is that machine's.
    override fun holdStopped(): List<TransferAction> {
        PumpDispatcher.checkCurrent()
        multipart?.let { return it.holdStopped() }
        return emptyList()
    }

    // Handed to a multipart upload, which stops awaiting a part's stopped attempt at its 30 s (T6).
    override fun awaitsStop(tag: AttemptTag): Boolean {
        PumpDispatcher.checkCurrent()
        return multipart?.awaitsStop(tag) ?: true
    }

    override fun deepCopy(): TransferMachine {
        PumpDispatcher.checkCurrent()
        return UploadMachine(
            upload,
            watchdog?.copy(),
            sameFile,
            phase,
            source,
            key,
            attempt,
            budget.copy(),
            transferred,
            item,
            stopped.toMutableSet(),
            multipart?.deepCopy() as MultipartUploadMachine?
        )
    }

    override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> {
        PumpDispatcher.checkCurrent()
        multipart?.let { return it.transition(event, context) }
        if (phase is Phase.Finished) return emptyList()
        return when (event) {
            TransferEvent.Start -> start()
            is TransferEvent.Command -> command(event.command)
            is TransferEvent.Inspected -> inspected(event.source, context)
            is TransferEvent.InspectFailed -> inspectFailed(event.error)
            is TransferEvent.Resolved -> resolved(event.key)
            is TransferEvent.ResolveFailed -> resolveFailed(event.error)
            is TransferEvent.SlotGranted -> slotGranted(event.tag, context)
            is TransferEvent.Progress -> progressed(event.tag, event.bytes, context)
            is TransferEvent.AttemptEnded -> attemptEnded(event, context)
            is TransferEvent.GateChanged -> gateChanged(event.change, context)
            TransferEvent.Due -> due(context)
            // Startup cleanup's verdict on a transfer it loaded (§5.18).
            is TransferEvent.Fail -> cancelLive() + finish(failure(event.error))
            // Never rebound: reattach is PR 28's. A single-part upload stages, checks, moves and checkpoints nothing,
            // reads no download's response, and asks to confirm no write.
            is TransferEvent.Bound, TransferEvent.DestinationChecked, is TransferEvent.DestinationFailed,
            is TransferEvent.SpaceChecked, is TransferEvent.Staged, is TransferEvent.StageFailed,
            TransferEvent.StageSkipped, is TransferEvent.AttemptStarted, is TransferEvent.Checkpointed,
            is TransferEvent.CheckpointFailed, is TransferEvent.Moved, is TransferEvent.MoveFailed,
            is TransferEvent.PartialDeleted, is TransferEvent.Saved -> emptyList()
        }
    }

    private fun start(): List<TransferAction> {
        if (phase != Phase.Idle) return emptyList()
        if (!upload.local.isAbsolute) return finish(failure(relativeLocal()))
        return inspect(Phase.Inspecting(paused = false))
    }

    // As in Swift, the phase alone decides what an answer does: while Verifying, the first to come decides, one asked
    // before a pause and a resume included; in any later phase it is ignored.
    private fun inspect(next: Phase): List<TransferAction> {
        phase = next
        return listOf(TransferAction.Inspect(upload.local))
    }

    private fun inspected(found: SourceIdentity, context: MachineContext): List<TransferAction> {
        val current = phase
        return when {
            current is Phase.Inspecting -> checked(found, current.paused, context)
            // An attempt after the first sends the file only while it is the one the upload inspected (D47).
            current != Phase.Verifying -> emptyList()
            sameFile(checkNotNull(source), found, upload.local) -> want()
            else -> finish(failure(UploadSourceErrors.changed()))
        }
    }

    private fun inspectFailed(error: AmplifyS3Exception): List<TransferAction> = when (phase) {
        is Phase.Inspecting, Phase.Verifying -> finish(failure(error))
        else -> emptyList()
    }

    // §4.7's order after the file's checks: the headers, then the size, then the path, which a multipart upload
    // resolves after its own size check. A multipart upload's headers also refuse two metadata names equal but for
    // case, each name checked beside its characters, as Swift's are (c7588e4c4), since its Create would send one.
    private fun checked(found: SourceIdentity, paused: Boolean, context: MachineContext): List<TransferAction> {
        source = found
        val multipart = found.size > upload.multipartUploadThreshold
        UploadHeaders.failure(upload.metadata, upload.contentType, upload.sse, refuseCaseDuplicates = multipart)
            ?.let { return finish(failure(it)) }
        if (multipart) return routeToMultipart(found, paused, context)
        phase = Phase.Resolving(paused)
        return listOf(TransferAction.ResolveKey(upload.path))
    }

    // Hands the upload to a multipart upload of the inspected file, from the client's part size, with the identity rule
    // that checks the file before each part and the Complete (D47), and starts it, paused if the upload was (§5.15).
    private fun routeToMultipart(
        found: SourceIdentity,
        paused: Boolean,
        context: MachineContext
    ): List<TransferAction> {
        val machine = MultipartUploadMachine(
            MultipartUpload(
                id = upload.id,
                kind = TransferKind.UPLOAD_FILE,
                path = upload.path,
                scope = upload.scope,
                accelerate = upload.accelerate,
                contentType = upload.contentType,
                metadata = upload.metadata,
                sse = upload.sse,
                stallTimeout = upload.stallTimeout,
                source = PartSource.OfFile(upload.local, found, sameFile),
                partSize = upload.multipartUploadPartSize
            ),
            watchdog
        )
        multipart = machine
        phase = Phase.Multipart
        val start = machine.transition(TransferEvent.Start, context)
        if (!paused) return start
        return start + machine.transition(TransferEvent.Command(TransferCommand.PAUSE), context)
    }

    // A path that doesn't resolve fails the upload before its first record.
    private fun resolveFailed(error: AmplifyS3Exception): List<TransferAction> {
        if (phase !is Phase.Resolving) return emptyList()
        return finish(failure(error))
    }

    private fun resolved(resolvedKey: String): List<TransferAction> {
        val current = phase as? Phase.Resolving ?: return emptyList()
        key = resolvedKey
        if (current.paused) {
            phase = Phase.Paused
            return persist(WriteReason.KEY_RESOLVED)
        }
        // Only later attempts inspect the file again (D47): this one sends it unchecked, however long its slot takes.
        val want = want()
        return persist(WriteReason.KEY_RESOLVED) + want
    }

    // A new attempt's tag, which waits for its data-request slot (D45).
    private fun want(): List<TransferAction> {
        attempt += 1
        val tag = currentTag
        phase = Phase.WaitingForSlot(tag)
        return listOf(TransferAction.WantSlot(tag))
    }

    // An attempt after the first: the file is inspected again before it is sent.
    private fun verify(): List<TransferAction> {
        watchdog?.disarm()
        return inspect(Phase.Verifying)
    }

    private fun slotGranted(tag: AttemptTag, context: MachineContext): List<TransferAction> {
        if (phase != Phase.WaitingForSlot(tag)) return emptyList()
        phase = Phase.Running(tag)
        watchdog?.arm(context.now)
        val size = checkNotNull(source).size
        val put = AttemptRequest.Put(
            PutRequest(
                target = ObjectTarget(upload.scope, checkNotNull(key), upload.accelerate),
                contentType = upload.contentType,
                metadata = upload.metadata,
                sse = upload.sse,
                contentLength = size
            ),
            UploadBody.FileRegion(upload.local, 0, size - 1)
        )
        return listOf(TransferAction.StartAttempt(tag, put))
    }

    private fun progressed(tag: AttemptTag, bytes: Long, context: MachineContext): List<TransferAction> {
        if (phase != Phase.Running(tag)) return emptyList()
        val size = checkNotNull(source).size
        transferred = maxOf(transferred, minOf(bytes, size))
        // By the attempt's own count, never [transferred] (T9): below the payload it re-arms, a count that stood still
        // too (gate 6.1), unless the closed gate holds it; at the payload it disarms, held or not, and the engine's
        // socket timeouts bound the wait for S3's answer.
        if (bytes >= size) watchdog?.disarm() else watchdog?.arm(context.now)
        return emptyList()
    }

    // Only a running PutObject's watchdog follows the gate; one the body's end disarmed stays so (§5.19, spike S6).
    private fun gateChanged(change: GateChange, context: MachineContext): List<TransferAction> {
        if (phase is Phase.Running) watchdog?.gateChanged(change, context.now)
        return emptyList()
    }

    private fun attemptEnded(event: TransferEvent.AttemptEnded, context: MachineContext): List<TransferAction> {
        if (phase == Phase.Running(event.tag)) {
            watchdog?.disarm()
            return when (val outcome = event.outcome) {
                is AttemptOutcome.Put -> completed(outcome.result)
                is AttemptOutcome.Failed -> failed(outcome, event.countable, context)
                // Only a stopped attempt ends so; another was cancelled from outside: counted as transient (§5.5).
                AttemptOutcome.Interrupted ->
                    failed(AttemptOutcome.Failed(ForeignCancellation(null)), event.countable, context)
                is AttemptOutcome.UploadPart, is AttemptOutcome.Get, is AttemptOutcome.Created,
                is AttemptOutcome.Completed, is AttemptOutcome.PartsListed, is AttemptOutcome.Headed ->
                    finish(failure(otherAnswer()))
            }
        }
        if (!stopped.remove(event.tag)) return emptyList()
        // A stopped attempt's 2xx: S3 has the file, so it completes the upload, whatever a resume has started since
        // (T7); any other end of it changes nothing.
        val put = event.outcome as? AttemptOutcome.Put ?: return emptyList()
        return cancelLive() + completed(put.result)
    }

    private fun completed(result: PutOutcome): List<TransferAction> {
        val size = checkNotNull(source).size
        // Every byte is sent (T9).
        transferred = maxOf(transferred, size)
        val uploaded = S3Item(
            path = checkNotNull(key),
            size = size,
            eTag = result.eTag,
            contentType = upload.contentType,
            metadata = upload.metadata,
            versionId = result.versionId
        )
        item = uploaded
        return finish(Result.Success(TransferValue.Upload(S3UploadResult(uploaded))))
    }

    private fun failed(
        outcome: AttemptOutcome.Failed,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> = when (val decision = context.retry.decide(outcome, S3Action.UPLOAD, countable, budget)) {
        RetryDecision.RetryNow -> verify()
        is RetryDecision.RetryAfter -> {
            phase = Phase.BackingOff(context.now.plusSaturating(decision.delay))
            emptyList()
        }
        is RetryDecision.Fail -> finish(failure(decision.error))
    }

    private fun due(context: MachineContext): List<TransferAction> = when (val current = phase) {
        is Phase.BackingOff -> if (context.now >= current.until) verify() else emptyList()
        is Phase.Running -> stall(current.tag, context)
        else -> emptyList()
    }

    // A stall fails the upload, unless the gate changed under the attempt: then it backs off, uncounted (§5.19).
    private fun stall(tag: AttemptTag, context: MachineContext): List<TransferAction> {
        val stalled = watchdog?.takeIf { it.check(context.now) } ?: return emptyList()
        val cancel = listOf(TransferAction.CancelAttempt(tag))
        if (!stalled.isInterrupted) return cancel + finish(failure(stalled.stalled()))
        stalled.disarm()
        return cancel + failed(AttemptOutcome.Failed(AttemptInterruption.stalled()), countable = false, context)
    }

    private fun command(command: TransferCommand): List<TransferAction> = when (command) {
        TransferCommand.PAUSE -> pause()
        TransferCommand.RESUME -> resume()
        TransferCommand.CANCEL -> cancelLive() + finish(failure(cancelled()))
    }

    private fun pause(): List<TransferAction> = when (val current = phase) {
        is Phase.Inspecting -> {
            phase = Phase.Inspecting(paused = true)
            emptyList()
        }
        is Phase.Resolving -> {
            phase = Phase.Resolving(paused = true)
            emptyList()
        }
        // Nothing runs: the want is given up, a backoff forgotten, and an inspection's answer while paused ignored.
        is Phase.WaitingForSlot -> {
            phase = Phase.Paused
            listOf(TransferAction.CancelAttempt(current.tag)) + persist(WriteReason.PAUSED)
        }
        Phase.Verifying, is Phase.BackingOff -> {
            phase = Phase.Paused
            persist(WriteReason.PAUSED)
        }
        // Its slot is free at once, and its result still comes (T7).
        is Phase.Running -> {
            watchdog?.disarm()
            stopped += current.tag
            phase = Phase.Paused
            listOf(TransferAction.StopAttempt(current.tag)) + persist(WriteReason.PAUSED)
        }
        Phase.Idle, Phase.Paused, is Phase.Finished, Phase.Multipart -> emptyList()
    }

    private fun resume(): List<TransferAction> = when (val current = phase) {
        is Phase.Inspecting -> {
            phase = Phase.Inspecting(paused = false)
            emptyList()
        }
        is Phase.Resolving -> {
            phase = Phase.Resolving(paused = false)
            emptyList()
        }
        // A full budget (D42), and the whole file again once it is inspected again.
        Phase.Paused -> {
            budget = RetryBudget()
            val check = verify()
            persist(WriteReason.RESUMED) + check
        }
        Phase.Idle, Phase.Verifying, is Phase.WaitingForSlot, is Phase.Running, is Phase.BackingOff,
        is Phase.Finished, Phase.Multipart -> emptyList()
    }

    // The attempt that wants its slot or runs, which a finish that isn't its own end cancels.
    private fun cancelLive(): List<TransferAction> = when (val current = phase) {
        is Phase.WaitingForSlot -> listOf(TransferAction.CancelAttempt(current.tag))
        is Phase.Running -> listOf(TransferAction.CancelAttempt(current.tag))
        else -> emptyList()
    }

    // The terminal record, if the key is known, before the finish (T3).
    private fun finish(outcome: TransferOutcome): List<TransferAction> {
        val error = (outcome as? Result.Failure)?.error
        val state = when {
            error == null -> S3TransferState.COMPLETED
            error is AmplifyS3CancelledException -> S3TransferState.CANCELLED
            else -> S3TransferState.FAILED
        }
        watchdog?.disarm()
        stopped.clear()
        phase = Phase.Finished(state)
        return persist(WriteReason.TERMINAL, error) + TransferAction.Finish(outcome)
    }

    // The record as the upload stands, once its key is known: what a relaunch needs to go on or to report its result.
    private fun persist(reason: WriteReason, error: AmplifyS3Exception? = null): List<TransferAction> {
        val resolvedKey = key ?: return emptyList()
        val identity = checkNotNull(source)
        val record = TransferRecord(
            id = upload.id,
            revision = 0,
            sequence = 0,
            kind = TransferKind.UPLOAD_FILE,
            status = status,
            key = resolvedKey,
            createdAtMs = 0,
            updatedAtMs = 0,
            contentType = upload.contentType,
            metadata = upload.metadata,
            sse = upload.sse?.let(StoredSse::of),
            accelerate = upload.accelerate,
            stallTimeout = upload.stallTimeout,
            localPath = upload.local,
            sourceSize = identity.size,
            sourceMtimeNs = identity.mtimeNs,
            sourceCtimeNs = identity.ctimeNs,
            sourceInode = identity.inode,
            sourceDevice = identity.device,
            totalBytes = identity.size,
            resultETag = item?.eTag,
            resultVersionId = item?.versionId,
            resultSize = item?.size,
            resultContentType = item?.contentType,
            resultMetadata = item?.metadata,
            lastError = error?.let(StoredError::of)
        )
        return listOf(TransferAction.Persist(record, reason))
    }

    private val state: S3TransferState
        get() = when (val current = phase) {
            is Phase.Inspecting -> if (current.paused) S3TransferState.PAUSED else S3TransferState.WAITING
            is Phase.Resolving -> if (current.paused) S3TransferState.PAUSED else S3TransferState.WAITING
            Phase.Paused -> S3TransferState.PAUSED
            is Phase.Running -> S3TransferState.IN_PROGRESS
            // No bytes move: it waits for the file's checks, the key, a slot or its next attempt.
            Phase.Idle, Phase.Verifying, is Phase.WaitingForSlot, is Phase.BackingOff -> S3TransferState.WAITING
            is Phase.Finished -> current.state
            // Its multipart upload's, which progress reads.
            Phase.Multipart -> S3TransferState.WAITING
        }

    private val status: TransferStatus
        get() = when (state) {
            S3TransferState.WAITING -> TransferStatus.WAITING
            S3TransferState.IN_PROGRESS -> TransferStatus.IN_PROGRESS
            S3TransferState.PAUSED -> TransferStatus.PAUSED
            S3TransferState.COMPLETED -> TransferStatus.COMPLETED
            S3TransferState.FAILED -> TransferStatus.FAILED
            S3TransferState.CANCELLED -> TransferStatus.CANCELLED
        }

    /** §5.14's upload phases, but reattach's, which is PR 28's, and the hand-off to a multipart upload. */
    sealed interface Phase {
        /** Not started. */
        data object Idle : Phase

        /** Its file is inspected; [paused] once paused meanwhile. */
        data class Inspecting(val paused: Boolean) : Phase

        /** Its path resolves; [paused] once paused meanwhile. */
        data class Resolving(val paused: Boolean) : Phase

        /** Its file is inspected again before an attempt after the first. */
        data object Verifying : Phase

        /** Attempt [tag] waits for its data-request slot. */
        data class WaitingForSlot(val tag: AttemptTag) : Phase

        /** Attempt [tag] runs. */
        data class Running(val tag: AttemptTag) : Phase

        /** It waits until [until], the clock's monotonic nanoseconds, to try again. */
        data class BackingOff(val until: Long) : Phase

        /** Paused by its operation; a resume inspects the file again. */
        data object Paused : Phase

        /** Ended in [state], a terminal one. */
        data class Finished(val state: S3TransferState) : Phase

        /** Handed to its multipart upload, which gets every event from then on. */
        data object Multipart : Phase
    }

    companion object {
        /** What a cancel ends an upload with. */
        fun cancelled() = AmplifyS3CancelledException("The upload was cancelled.", "Start the upload again.")

        /** A `local` with a relative path, which names no path. */
        fun relativeLocal() = AmplifyS3ValidationException(
            "The file to upload has a relative path.",
            "Pass a File with an absolute path, such as File(context.filesDir, \"photo.jpg\")."
        )

        /** An attempt that came back with another request's answer: the coordinator's bug. */
        fun otherAnswer() = AmplifyS3UnknownException(
            "The upload's request came back with another request's answer.",
            "Start the upload again; if this happens again, report it."
        )

        private fun failure(error: AmplifyS3Exception): TransferOutcome = Result.Failure(error)
    }
}
