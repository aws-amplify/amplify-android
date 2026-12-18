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
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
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
import com.amplifyframework.storage.s3.client.internal.transport.UploadDataErrors
import com.amplifyframework.storage.s3.client.internal.transport.UploadHeaders
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import com.amplifyframework.storage.s3.client.internal.transport.storedIdentity
import java.io.File

/** What an upload asks for, but what it sends, fixed when its operation returns; the machine's copies share it. */
internal class UploadRequest(
    val id: TransferId,
    val path: S3Path,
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
    /** This request to [path] instead: uploadData's upload goes to the key it resolved, as a `fromString` path. */
    fun withPath(path: S3Path) = UploadRequest(
        id = id,
        path = path,
        scope = scope,
        accelerate = accelerate,
        contentType = contentType,
        metadata = metadata,
        sse = sse,
        stallTimeout = stallTimeout,
        multipartUploadThreshold = multipartUploadThreshold,
        multipartUploadPartSize = multipartUploadPartSize
    )

    // Never the path, the key or the metadata (D25).
    override fun toString(): String = "UploadRequest(${id.value}, ${scope.hash16}, accelerate=$accelerate)"
}

/** What an upload sends (§5.15): uploadFile's file, or uploadData's bytes, staged or in memory. */
internal sealed interface UploadSource {
    /** The kind its records are written as. */
    val kind: TransferKind

    /** uploadFile's file, the app's: a relative one fails, and it is checked again before each later request (D47). */
    class AppFile(val file: File) : UploadSource {
        override val kind: TransferKind
            get() = TransferKind.UPLOAD_FILE

        override fun toString(): String = "AppFile"
    }

    /** uploadData's bytes, staged in [file]: only the client writes it, and it is deleted once the upload ends. */
    class StagedCopy(val file: File) : UploadSource {
        override val kind: TransferKind
            get() = TransferKind.UPLOAD_DATA

        override fun toString(): String = "StagedCopy"
    }

    /**
     * uploadData's bytes, sent from the app's array on a coordinator that stages nothing (G9); [data] is null in the
     * source an ended upload keeps, so a result kept for listTransfers holds no payload.
     */
    class Bytes private constructor(val size: Long, val data: ByteArray?) : UploadSource {
        constructor(data: ByteArray) : this(data.size.toLong(), data)

        override val kind: TransferKind
            get() = TransferKind.UPLOAD_DATA

        /** This source without its array, for an upload that no longer sends it. */
        fun released(): Bytes = Bytes(size, null)

        override fun toString(): String = "Bytes($size)"
    }
}

/**
 * uploadFile's upload, and uploadData's once its bytes are staged or kept in memory: a pure and total
 * [TransferMachine], confined to its coordinator's pump (§5.14, §5.15): one PutObject, or a multipart upload.
 * - in §4.7's order: an app's file with a relative path fails at once; a file is inspected without being opened, so
 *   only a regular file the app can read goes on (D47), and bytes in memory need no inspection; then the headers are
 *   checked (D17), with the metadata names' case, as in Swift, for a source larger than the threshold (`>`), which
 *   then goes to a [MultipartUploadMachine], started, and paused if the upload was, which gets every event from then
 *   on; otherwise the path resolves, and the rest of this list is the single-part route's;
 * - each attempt is one PutObject of the whole source, with its content type, metadata and SSE (D16), in a
 *   data-request slot (D45); every attempt after the first inspects a file again before it wants its slot, and one
 *   that isn't the file the upload inspected first, by [sameFile], fails the upload with `localFile`;
 * - a pause stops the running attempt, and a 2xx that attempt still reports completes the upload, also once a resume
 *   has started another (T7); a resume gives the request a new budget (D42) and sends the whole source again;
 * - the stall watchdog watches only while an attempt runs: armed at its start, re-armed by every progress report below
 *   the payload, and disarmed once the count reaches it, when the engine's socket timeouts bound the wait (§5.19); an
 *   empty source reports no progress, so its attempt is watched until it ends, as in Swift. Until it is disarmed, it
 *   follows the run gate (§5.8, spike S6): held while the gate is closed, armed for a full interval when it opens
 *   again or the network's epoch grows, and a stall after any change cancels the attempt and backs off, uncounted;
 * - its record is written once the key resolves, at each pause and resume, and at its end (§5.11); uploadData's owns
 *   its staged copy, and its failures of it have the copy's texts, as Swift's do. A stop of the hold run that kept the
 *   process asks for nothing ([holdStopped]), since a single PutObject has nothing to checkpoint, and a multipart
 *   upload's machine, which gets it too, has nothing either (§5.9);
 * - rebuilt from its record ([rebuilt]), the app's file or uploadData's staged copy, it waits for a client's context
 *   (§5.10), the gate's changes asking nothing of it, then saves its restart, inspects its file again, as every
 *   attempt after the first does, and sends it whole, from byte 0, with its record's stall timeout, else that
 *   client's (D15); one saved paused stays paused, wanting no context ([wantsContext]), until a resume, which inspects
 *   the file first.
 */
internal class UploadMachine private constructor(
    private val upload: UploadRequest,
    // Swapped once for its array's release, as the upload ends or goes to its multipart upload.
    private var source: UploadSource,
    private var watchdog: StallWatchdog?,
    // Whether it takes its client's stall timeout once a context binds it: rebuilt from a record with none of its own.
    private var inheritsStallTimeout: Boolean,
    private val sameFile: (stored: SourceIdentity, now: SourceIdentity, file: File) -> Boolean,
    phase: Phase,
    private var identity: SourceIdentity?,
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
     * A machine for [upload] of [source]: [watchdog] is the upload's own, null for none; [sameFile] is the identity rule
     * of the engine's file inspector, so the machine never reads the device's API level.
     */
    constructor(
        upload: UploadRequest,
        source: UploadSource,
        watchdog: StallWatchdog?,
        sameFile: (stored: SourceIdentity, now: SourceIdentity, file: File) -> Boolean
    ) : this(
        upload,
        source,
        watchdog,
        inheritsStallTimeout = false,
        sameFile,
        Phase.Idle,
        identity = null,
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

    // Its bytes' count: an array's, or a file's once inspected.
    private val size: Long?
        get() = (source as? UploadSource.Bytes)?.size ?: identity?.size

    // The file it reads, if its source is one.
    private val file: File?
        get() = when (val current = source) {
            is UploadSource.AppFile -> current.file
            is UploadSource.StagedCopy -> current.file
            is UploadSource.Bytes -> null
        }

    override val progress: S3TransferProgress
        get() {
            PumpDispatcher.checkCurrent()
            multipart?.let { return it.progress }
            return S3TransferProgress(transferred, size?.let { maxOf(it, transferred) }, state)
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

    // uploadData's staged copy; the app's own file is never deleted.
    override val ownedFile: File?
        get() {
            PumpDispatcher.checkCurrent()
            return (source as? UploadSource.StagedCopy)?.file
        }

    // Rebuilt paused, its bind saves and sends nothing, so it takes a context only once a resume needs one.
    override val wantsContext: Boolean
        get() {
            PumpDispatcher.checkCurrent()
            multipart?.let { return it.wantsContext }
            return phase != Phase.Paused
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
            source,
            watchdog?.copy(),
            inheritsStallTimeout,
            sameFile,
            phase,
            identity,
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
            TransferEvent.Start -> start(context)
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
            is TransferEvent.Bound -> bound(event.context)
            // uploadData stages before its upload starts, and a single-part upload checks, moves and checkpoints
            // nothing, reads no download's response, and asks to confirm no write.
            TransferEvent.DestinationChecked, is TransferEvent.DestinationFailed,
            is TransferEvent.SpaceChecked, is TransferEvent.Staged, is TransferEvent.StageFailed,
            TransferEvent.StageSkipped, is TransferEvent.AttemptStarted, is TransferEvent.Checkpointed,
            is TransferEvent.CheckpointFailed, is TransferEvent.Moved, is TransferEvent.MoveFailed,
            is TransferEvent.PartialDeleted, is TransferEvent.Saved -> emptyList()
        }
    }

    private fun start(context: MachineContext): List<TransferAction> {
        if (phase != Phase.Idle) return emptyList()
        return when (val current = source) {
            is UploadSource.AppFile -> if (current.file.isAbsolute) {
                inspect(Phase.Inspecting(paused = false))
            } else {
                finish(failure(relativeLocal()))
            }
            is UploadSource.StagedCopy -> inspect(Phase.Inspecting(paused = false))
            // Nothing to inspect: the headers, the size and the path, as after a file's checks.
            is UploadSource.Bytes -> checked(paused = false, context)
        }
    }

    // A rebuilt upload has its client's context, and that client's stall timeout unless its record had one (D15): it
    // saves its restart, so its record is dated from this launch, and inspects its file before it sends it again whole
    // (§5.17 step 4). One paused meanwhile asks for the inspection, then saves itself paused, as Swift's link does, so
    // the answer is ignored; one rebuilt paused stays paused.
    private fun bound(context: ServiceContext): List<TransferAction> {
        if (inheritsStallTimeout) {
            inheritsStallTimeout = false
            watchdog = StallWatchdog.of(context.settings.progressStallTimeout)
        }
        val current = phase as? Phase.Reattaching ?: return emptyList()
        val check = verify()
        if (current.paused) return check + pause()
        return persist(WriteReason.RESTARTED) + check
    }

    // As in Swift, the phase alone decides what an answer does: while Verifying, the first to come decides, one asked
    // before a pause and a resume included; in any later phase it is ignored.
    private fun inspect(next: Phase): List<TransferAction> {
        phase = next
        return listOf(TransferAction.Inspect(checkNotNull(file)))
    }

    private fun inspected(found: SourceIdentity, context: MachineContext): List<TransferAction> {
        val current = phase
        return when {
            current is Phase.Inspecting -> {
                identity = found
                checked(current.paused, context)
            }
            // An attempt after the first sends the file only while it is the one the upload inspected (D47).
            current != Phase.Verifying -> emptyList()
            sameFile(checkNotNull(identity), found, checkNotNull(file)) -> want()
            else -> finish(failure(fileError(UploadSourceErrors.changed())))
        }
    }

    private fun inspectFailed(error: AmplifyS3Exception): List<TransferAction> = when (phase) {
        is Phase.Inspecting, Phase.Verifying -> finish(failure(fileError(error)))
        else -> emptyList()
    }

    // §4.7's order after the source's checks: the headers, then the size, then the path, which a multipart upload
    // resolves after its own size check. A multipart upload's headers also refuse two metadata names equal but for
    // case, each name checked beside its characters, as Swift's are (c7588e4c4), since its Create would send one.
    private fun checked(paused: Boolean, context: MachineContext): List<TransferAction> {
        val multipart = checkNotNull(size) > upload.multipartUploadThreshold
        UploadHeaders.failure(upload.metadata, upload.contentType, upload.sse, refuseCaseDuplicates = multipart)
            ?.let { return finish(failure(it)) }
        if (multipart) return routeToMultipart(paused, context)
        phase = Phase.Resolving(paused)
        return listOf(TransferAction.ResolveKey(upload.path))
    }

    // Hands the upload to a multipart upload of the source, from the client's part size, with the identity rule that
    // checks a file, the app's or the staged copy as Swift's part copies do, before each part and the Complete (D47),
    // and starts it, paused if the upload was (§5.15). An array has nothing to check, and is the multipart's alone.
    private fun routeToMultipart(paused: Boolean, context: MachineContext): List<TransferAction> {
        val parts = when (val current = source) {
            is UploadSource.AppFile -> PartSource.OfFile(current.file, checkNotNull(identity), sameFile)
            is UploadSource.StagedCopy -> PartSource.OfFile(current.file, checkNotNull(identity), sameFile)
            is UploadSource.Bytes -> PartSource.OfBytes(checkNotNull(current.data))
        }
        releaseBytes()
        val machine = MultipartUploadMachine(
            MultipartUpload(
                id = upload.id,
                kind = source.kind,
                path = upload.path,
                scope = upload.scope,
                accelerate = upload.accelerate,
                contentType = upload.contentType,
                metadata = upload.metadata,
                sse = upload.sse,
                stallTimeout = upload.stallTimeout,
                source = parts,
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

    // An attempt after the first: a file is inspected again before it is sent; an array has nothing to check.
    private fun verify(): List<TransferAction> {
        watchdog?.disarm()
        if (file == null) return want()
        return inspect(Phase.Verifying)
    }

    private fun slotGranted(tag: AttemptTag, context: MachineContext): List<TransferAction> {
        if (phase != Phase.WaitingForSlot(tag)) return emptyList()
        phase = Phase.Running(tag)
        watchdog?.arm(context.now)
        val size = checkNotNull(size)
        val body = when (val current = source) {
            is UploadSource.Bytes -> checkNotNull(current.data).let { UploadBody.Bytes(it, 0, it.size) }
            else -> UploadBody.FileRegion(checkNotNull(file), 0, size - 1)
        }
        val put = AttemptRequest.Put(
            PutRequest(
                target = ObjectTarget(upload.scope, checkNotNull(key), upload.accelerate),
                contentType = upload.contentType,
                metadata = upload.metadata,
                sse = upload.sse,
                contentLength = size
            ),
            body
        )
        return listOf(TransferAction.StartAttempt(tag, put))
    }

    private fun progressed(tag: AttemptTag, bytes: Long, context: MachineContext): List<TransferAction> {
        if (phase != Phase.Running(tag)) return emptyList()
        val size = checkNotNull(size)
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
        val size = checkNotNull(size)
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
    ): List<TransferAction> = when (val decision = context.retry.decide(outcome, action, countable, budget)) {
        RetryDecision.RetryNow -> verify()
        is RetryDecision.RetryAfter -> {
            phase = Phase.BackingOff(context.now.plusSaturating(decision.delay))
            emptyList()
        }
        is RetryDecision.Fail -> finish(failure(fileError(decision.error)))
    }

    // What its requests do, for the mapper's texts: uploadData's name the data, as Swift's do.
    private val action: S3Action
        get() = if (source.kind == TransferKind.UPLOAD_DATA) S3Action.UPLOAD_DATA else S3Action.UPLOAD

    // [error], an inspection's or a request's, with the texts of the staged copy for uploadData, which the app never
    // had as a file.
    private fun fileError(error: AmplifyS3Exception): AmplifyS3Exception =
        if (source is UploadSource.StagedCopy) UploadDataErrors.ofStagedCopy(error) else error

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
        // Its record already says how it stood: it saves itself paused once bound (bound).
        is Phase.Reattaching -> {
            phase = Phase.Reattaching(paused = true)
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
        is Phase.Reattaching -> {
            phase = Phase.Reattaching(paused = false)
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
        val actions = persist(WriteReason.TERMINAL, error) + TransferAction.Finish(outcome)
        releaseBytes()
        return actions
    }

    // An array it no longer sends goes, so the ended machine a kept result holds keeps no payload.
    private fun releaseBytes() {
        (source as? UploadSource.Bytes)?.let { source = it.released() }
    }

    // The record as the upload stands, once its key is known: what a relaunch needs to go on or to report its result.
    // An app's file is named by its path; uploadData's staged copy by its name in the staging directory, which
    // listTransfers shows as no file; bytes in memory name none, and have no identity.
    private fun persist(reason: WriteReason, error: AmplifyS3Exception? = null): List<TransferAction> {
        val resolvedKey = key ?: return emptyList()
        val record = TransferRecord(
            id = upload.id,
            revision = 0,
            sequence = 0,
            kind = source.kind,
            status = status,
            key = resolvedKey,
            createdAtMs = 0,
            updatedAtMs = 0,
            contentType = upload.contentType,
            metadata = upload.metadata,
            sse = upload.sse?.let(StoredSse::of),
            accelerate = upload.accelerate,
            stallTimeout = upload.stallTimeout,
            localPath = (source as? UploadSource.AppFile)?.file,
            stagedName = (source as? UploadSource.StagedCopy)?.file?.name,
            sourceSize = identity?.size,
            sourceMtimeNs = identity?.mtimeNs,
            sourceCtimeNs = identity?.ctimeNs,
            sourceInode = identity?.inode,
            sourceDevice = identity?.device,
            totalBytes = size,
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
            is Phase.Reattaching -> if (current.paused) S3TransferState.PAUSED else S3TransferState.WAITING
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

    /** §5.14's single-part upload phases, and the hand-off to a multipart upload. */
    sealed interface Phase {
        /** Not started. */
        data object Idle : Phase

        /** Rebuilt from its record, it waits for a client's context (§5.10); [paused] once paused meanwhile. */
        data class Reattaching(val paused: Boolean) : Phase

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
        /**
         * The single-part [record] saved unfinished, to go on with in [scope]'s bucket once a client's context binds
         * it, its file checked by [sameFile]: an uploadFile's of the app's file, or an uploadData's of [stagedCopy],
         * the client's copy its record names, which it still owns. Its key, request and file identity are the
         * record's, its progress starts at 0 (T9), and its budget is new. A paused one stays paused. Null for a record
         * it can't go on from: of another kind, finished or of a status it doesn't know, a multipart upload's, or
         * without its file or its file's identity, or with an encryption this version can't send.
         */
        fun rebuilt(
            record: TransferRecord,
            scope: ScopeKey,
            sameFile: (stored: SourceIdentity, now: SourceIdentity, file: File) -> Boolean,
            stagedCopy: File? = null
        ): UploadMachine? {
            val source = when (record.kind) {
                TransferKind.UPLOAD_FILE ->
                    UploadSource.AppFile(record.localPath?.takeIf { it.isAbsolute } ?: return null)
                TransferKind.UPLOAD_DATA -> UploadSource.StagedCopy(stagedCopy ?: return null)
                else -> return null
            }
            val status = record.status as? TransferStatus ?: return null
            if (status.isTerminal || status == TransferStatus.MOVING) return null
            // A multipart upload's, which MultipartUploadMachine.rebuilt goes on with from its parts.
            if (record.partSize != null || record.uploadId != null) return null
            val identity = storedIdentity(
                size = record.sourceSize ?: return null,
                mtimeNs = record.sourceMtimeNs ?: return null,
                ctimeNs = record.sourceCtimeNs ?: return null,
                inode = record.sourceInode ?: return null,
                device = record.sourceDevice ?: return null
            )
            val sse = record.sse?.let { it.toOption() ?: return null }
            val upload = UploadRequest(
                id = record.id,
                path = S3Path.fromString(record.key),
                scope = scope,
                accelerate = record.accelerate,
                contentType = record.contentType ?: UploadHeaders.DEFAULT_CONTENT_TYPE,
                metadata = record.metadata,
                sse = sse,
                stallTimeout = record.stallTimeout,
                // The record has the route: the threshold that chose it, and the part size, aren't read again.
                multipartUploadThreshold = identity.size,
                multipartUploadPartSize = PartPlan.MINIMUM_PART_SIZE
            )
            return UploadMachine(
                upload,
                source,
                watchdog = record.stallTimeout?.let(StallWatchdog::of),
                inheritsStallTimeout = record.stallTimeout == null,
                sameFile = sameFile,
                phase = if (status == TransferStatus.PAUSED) Phase.Paused else Phase.Reattaching(paused = false),
                identity = identity,
                key = record.key,
                attempt = 0,
                budget = RetryBudget(),
                transferred = 0,
                item = null,
                stopped = mutableSetOf(),
                multipart = null
            )
        }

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
