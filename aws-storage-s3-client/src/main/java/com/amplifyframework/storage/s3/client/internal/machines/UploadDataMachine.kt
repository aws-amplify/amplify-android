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
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.coordinator.PumpDispatcher
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.UploadDataErrors
import java.io.File

/**
 * uploadData's upload, a pure and total [TransferMachine] confined to its coordinator's pump (§5.14, §5.15): it
 * resolves the key, stages its bytes, then hands the upload to an [UploadMachine] of what came of the staging and of
 * that key, which gets every event from then on, as Swift's UploadDataMachine hands its staged file on (2635d5f7b).
 * - The key resolves first, so the identity ID provider is asked once, before anything is written, and a key that
 *   isn't valid writes nothing; the upload's path is then the key, as a `fromString` path, whose resolve only checks
 *   the string, so an identity that changes during the staging can't move the object.
 * - The coordinator stages on the scope's lock holder alone (G9): the bytes then go to a file the client owns, which
 *   the upload inspects, names in its records and sends, and which is deleted once the upload ends; anywhere else they
 *   stay in memory and are sent from the array, and a stream, which has none, fails unread.
 * - After the checks made before the operation returned: the key, the free space and the staging, the staging's
 *   failure `localFile`, then the upload's headers and size; no record is written before the upload's first.
 * - Its progress counts out of the bytes' count from the first snapshot, a stream's from its staged copy's; it is
 *   `WAITING` while the key resolves and it stages, `PAUSED` once paused meanwhile, and a pause or a resume then
 *   carries over to the staging and the upload. A cancel ends it at once, and a staging stops before its next step.
 * - A staging in flight isn't an attempt: no run gate holds it or cuts it short, and the gate's changes, which reach
 *   only a transfer with an attempt in flight, and a stop of the hold run, reach the upload it hands on (§5.8, §5.9).
 */
internal class UploadDataMachine private constructor(
    private val upload: UploadRequest,
    // The bytes, until the staging answers: an array kept in memory is then the upload's.
    private var data: StagingSource?,
    private val size: Long?,
    private val watchdog: StallWatchdog?,
    private val sameFile: (stored: SourceIdentity, now: SourceIdentity, file: File) -> Boolean,
    phase: Phase,
    // The key, once resolved: the upload of what came of the staging sends to it.
    private var key: String?,
    // The upload of what came of the staging.
    private var handedTo: UploadMachine?
) : TransferMachine {
    /**
     * A machine for [upload] of [source]: [watchdog] is the upload's own, null for none; [sameFile] is the identity rule
     * of the engine's file inspector, which the staged copy is checked by before each later attempt and each part.
     */
    constructor(
        upload: UploadRequest,
        source: StagingSource,
        watchdog: StallWatchdog?,
        sameFile: (stored: SourceIdentity, now: SourceIdentity, file: File) -> Boolean
    ) : this(upload, source, source.size, watchdog, sameFile, Phase.Idle, key = null, handedTo = null)

    /** Where the upload is; like every member, read only on its coordinator's pump. */
    var phase: Phase = phase
        get() {
            PumpDispatcher.checkCurrent()
            return field
        }
        private set

    override val progress: S3TransferProgress
        get() {
            PumpDispatcher.checkCurrent()
            val handed = handedTo?.progress ?: return S3TransferProgress(0, size, state)
            return handed.copy(totalBytes = handed.totalBytes ?: size)
        }

    override val deadline: Long?
        get() {
            PumpDispatcher.checkCurrent()
            return handedTo?.deadline
        }

    // While it stages, paused or not; never while the key resolves.
    override val wantsStaging: Boolean
        get() {
            PumpDispatcher.checkCurrent()
            return phase is Phase.Staging
        }

    // The staged copy, once its upload has it.
    override val ownedFile: File?
        get() {
            PumpDispatcher.checkCurrent()
            return handedTo?.ownedFile
        }

    override fun awaitsStop(tag: AttemptTag): Boolean {
        PumpDispatcher.checkCurrent()
        return handedTo?.awaitsStop(tag) ?: true
    }

    // The upload it handed on decides what a stop of the hold run saves; before that it has written nothing (§5.9).
    override fun holdStopped(): List<TransferAction> {
        PumpDispatcher.checkCurrent()
        return handedTo?.holdStopped() ?: emptyList()
    }

    override fun deepCopy(): TransferMachine {
        PumpDispatcher.checkCurrent()
        val copy = handedTo?.deepCopy() as UploadMachine?
        return UploadDataMachine(upload, data, size, watchdog?.copy(), sameFile, phase, key, copy)
    }

    override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> {
        PumpDispatcher.checkCurrent()
        handedTo?.let { return it.transition(event, context) }
        if (phase is Phase.Finished) return emptyList()
        return when (event) {
            TransferEvent.Start -> start()
            is TransferEvent.Command -> command(event.command)
            is TransferEvent.Resolved -> resolved(event.key)
            // Before anything is written, so with no file to delete and no record to save first (T3).
            is TransferEvent.ResolveFailed -> if (phase is Phase.Resolving) finish(event.error) else emptyList()
            is TransferEvent.Staged -> staged(event.file, context)
            TransferEvent.StageSkipped -> skipped(context)
            is TransferEvent.StageFailed -> if (phase is Phase.Staging) finish(event.error) else emptyList()
            // Startup cleanup's verdict on a transfer it loaded (§5.18).
            is TransferEvent.Fail -> finish(event.error)
            // Only the upload of what came of the staging has these: before it, no attempt runs and nothing is watched,
            // so a gate change has nothing to hold.
            is TransferEvent.Bound, is TransferEvent.Inspected, is TransferEvent.InspectFailed,
            TransferEvent.DestinationChecked, is TransferEvent.DestinationFailed, is TransferEvent.SpaceChecked,
            is TransferEvent.SlotGranted, is TransferEvent.AttemptStarted, is TransferEvent.Progress,
            is TransferEvent.AttemptEnded, is TransferEvent.Checkpointed, is TransferEvent.CheckpointFailed,
            is TransferEvent.Moved, is TransferEvent.MoveFailed, is TransferEvent.PartialDeleted,
            is TransferEvent.Saved, is TransferEvent.GateChanged, TransferEvent.Due -> emptyList()
        }
    }

    // The key first, as V2 and Swift resolve it: the provider is asked before any byte is written.
    private fun start(): List<TransferAction> {
        if (phase != Phase.Idle) return emptyList()
        phase = Phase.Resolving(paused = false)
        return listOf(TransferAction.ResolveKey(upload.path))
    }

    private fun command(command: TransferCommand): List<TransferAction> {
        if (command == TransferCommand.CANCEL) return finish(UploadMachine.cancelled())
        val paused = command == TransferCommand.PAUSE
        phase = when (phase) {
            is Phase.Resolving -> Phase.Resolving(paused)
            is Phase.Staging -> Phase.Staging(paused)
            else -> return emptyList()
        }
        return emptyList()
    }

    // Stages the bytes once the key is known, paused if the upload was.
    private fun resolved(resolvedKey: String): List<TransferAction> {
        val current = phase as? Phase.Resolving ?: return emptyList()
        key = resolvedKey
        phase = Phase.Staging(current.paused)
        return listOf(TransferAction.Stage(checkNotNull(data)))
    }

    // The bytes are in [file], which only the client writes: its upload starts as uploadFile's does, with the file's
    // checks.
    private fun staged(file: File, context: MachineContext): List<TransferAction> {
        val current = phase as? Phase.Staging ?: return emptyList()
        data = null
        return handOff(UploadSource.StagedCopy(file), current.paused, context)
    }

    // Kept in memory: an array is sent from where it is; a stream, which has no array, fails unread.
    private fun skipped(context: MachineContext): List<TransferAction> {
        val current = phase as? Phase.Staging ?: return emptyList()
        val bytes = data as? StagingSource.Bytes ?: return finish(UploadDataErrors.streamNotStaged())
        data = null
        return handOff(UploadSource.Bytes(bytes.data), current.paused, context)
    }

    // Starts the upload of [source] to the key as a string, whose resolve never asks the provider again, paused if this
    // one was, as uploadFile hands a large file to its multipart upload.
    private fun handOff(source: UploadSource, paused: Boolean, context: MachineContext): List<TransferAction> {
        val machine = UploadMachine(upload.withPath(S3Path.fromString(checkNotNull(key))), source, watchdog, sameFile)
        handedTo = machine
        phase = Phase.Uploading
        val start = machine.transition(TransferEvent.Start, context)
        if (!paused) return start
        return start + machine.transition(TransferEvent.Command(TransferCommand.PAUSE), context)
    }

    // Ends it before its upload began, so with no record to save first (T3).
    private fun finish(error: AmplifyS3Exception): List<TransferAction> {
        data = null
        val state = if (error is AmplifyS3CancelledException) S3TransferState.CANCELLED else S3TransferState.FAILED
        phase = Phase.Finished(state)
        return listOf(TransferAction.Finish(Result.Failure(error)))
    }

    private val state: S3TransferState
        get() = when (val current = phase) {
            is Phase.Resolving -> if (current.paused) S3TransferState.PAUSED else S3TransferState.WAITING
            is Phase.Staging -> if (current.paused) S3TransferState.PAUSED else S3TransferState.WAITING
            is Phase.Finished -> current.state
            // No bytes move before the staging; its upload's progress is read once it has one.
            Phase.Idle, Phase.Uploading -> S3TransferState.WAITING
        }

    /** Where uploadData's upload is before its upload of what came of the staging takes over. */
    sealed interface Phase {
        /** Not started. */
        data object Idle : Phase

        /** Its key resolves, before anything is written; [paused] once paused meanwhile. */
        data class Resolving(val paused: Boolean) : Phase

        /** Its bytes are staged, or wait for the store to say whether they will be; [paused] once paused meanwhile. */
        data class Staging(val paused: Boolean) : Phase

        /** Handed to its upload, which gets every event from then on. */
        data object Uploading : Phase

        /** Ended in [state], a failed or cancelled one, before its upload began. */
        data class Finished(val state: S3TransferState) : Phase
    }
}
