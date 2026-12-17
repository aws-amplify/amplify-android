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

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.PumpDispatcher
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.machines.AttemptInterruption
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.machines.TransferOutcome
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.policy.RetryBudget
import com.amplifyframework.storage.s3.client.internal.policy.RetryClass
import com.amplifyframework.storage.s3.client.internal.policy.RetryDecision
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.policy.plusSaturating
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A machine for coordinator tests, shaped like a single-part upload of [total] bytes to [key]: one PutObject attempt
 * at a time, each with a new tag, each started with the data-request slot it first asks for (D45). A pause stops its
 * attempt, whose 2xx still completes it (T7); a resume starts the next. With [persists] it writes its record once
 * started, at a pause, a resume and its end; with [resolves] it resolves that path first; it owns [owned] from its
 * start on, as uploadData owns its staged copy once staged. It logs every event in [log] but its slot grants, so the
 * logs read as the coordinator's own events, and every call checks that it runs on its coordinator's pump, which [log]
 * counts when it doesn't.
 *
 * A failed attempt fails it, unless it [retries], as an upload machine does: by the engine's retry policy, backing off
 * until a deadline; an interruption is no failure, so the policy decides it whatever [retries] says: after a block's
 * cut it wants a slot again at once, and after a stall's it backs off. With a [stallTimeout] its watchdog is armed
 * while an attempt runs and re-armed by progress, and it hears how the run gate changes under the attempt; a stall
 * fails it, unless the gate changed under the attempt, when it is cut short as an uncounted interruption (§5.19). With
 * [ignoresDue] it keeps any deadline that passes, as a machine's bug would.
 *
 * For the coordinator's safety nets it can break its own habits: start no attempt ([startsAttempt]), leave its attempt
 * to the coordinator when it finishes ([cancelsItsAttempts]), write for another reason ([rewrites]), or throw from
 * [onEvent], which sees every event first.
 */
internal class TestTransferMachine private constructor(
    val id: TransferId,
    private val config: Config,
    private var phase: Phase,
    private var started: Boolean,
    private var attempt: Int,
    private var bytes: Long,
    private var final: S3TransferState?,
    private var budget: RetryBudget,
    private val watchdog: StallWatchdog?,
    private var backoffUntil: Long?
) : TransferMachine {
    /** What a machine does, which its copies share. */
    class Config(
        val total: Long,
        val key: String,
        val persists: Boolean,
        val resolves: S3Path?,
        val startsAttempt: Boolean,
        val cancelsItsAttempts: Boolean,
        val rewrites: Map<WriteReason, WriteReason>,
        val owned: File?,
        val retries: Boolean,
        val ignoresDue: Boolean,
        val onEvent: (TransferEvent) -> Unit,
        val log: MachineLog
    )

    enum class Phase { WAITING, RESOLVING, WAITING_FOR_SLOT, RUNNING, BACKING_OFF, PAUSED, FINISHED }

    constructor(
        log: MachineLog,
        id: TransferId = TransferId.random(),
        total: Long = 100,
        key: String = "public/test.txt",
        persists: Boolean = false,
        resolves: S3Path? = null,
        startsAttempt: Boolean = true,
        cancelsItsAttempts: Boolean = true,
        rewrites: Map<WriteReason, WriteReason> = emptyMap(),
        owned: File? = null,
        retries: Boolean = false,
        stallTimeout: S3StallTimeout = S3StallTimeout.Disabled,
        ignoresDue: Boolean = false,
        onEvent: (TransferEvent) -> Unit = {}
    ) : this(
        id,
        Config(
            total,
            key,
            persists,
            resolves,
            startsAttempt,
            cancelsItsAttempts,
            rewrites,
            owned,
            retries,
            ignoresDue,
            onEvent,
            log
        ),
        Phase.WAITING,
        started = false,
        attempt = 0,
        bytes = 0,
        final = null,
        budget = RetryBudget(),
        watchdog = StallWatchdog.of(stallTimeout),
        backoffUntil = null
    )

    /** The tag of the latest attempt. */
    val currentTag: AttemptTag
        get() = AttemptTag(id, 0, attempt)

    override val progress: S3TransferProgress
        get() {
            onPump()
            val state = when (phase) {
                Phase.WAITING, Phase.RESOLVING, Phase.WAITING_FOR_SLOT, Phase.BACKING_OFF -> S3TransferState.WAITING
                Phase.RUNNING -> S3TransferState.IN_PROGRESS
                Phase.PAUSED -> S3TransferState.PAUSED
                Phase.FINISHED -> checkNotNull(final)
            }
            return S3TransferProgress(bytes, config.total, state)
        }

    override val deadline: Long?
        get() {
            onPump()
            return when (phase) {
                Phase.BACKING_OFF -> backoffUntil
                Phase.RUNNING -> watchdog?.deadline
                else -> null
            }
        }

    override val ownedFile: File?
        get() {
            onPump()
            return config.owned.takeIf { started }
        }

    override fun deepCopy(): TransferMachine {
        onPump()
        return TestTransferMachine(
            id,
            config,
            phase,
            started,
            attempt,
            bytes,
            final,
            budget.copy(),
            watchdog?.copy(),
            backoffUntil
        )
    }

    override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> {
        onPump()
        if (event !is TransferEvent.SlotGranted) config.log.append(id, describe(event))
        config.onEvent(event)
        if (phase == Phase.FINISHED) return emptyList()
        if (event == TransferEvent.Start) started = true
        return when (event) {
            TransferEvent.Start -> if (config.resolves != null) {
                phase = Phase.RESOLVING
                listOf(TransferAction.ResolveKey(config.resolves))
            } else {
                started()
            }
            is TransferEvent.Resolved -> if (phase == Phase.RESOLVING) started() else emptyList()
            is TransferEvent.ResolveFailed -> if (phase ==
                Phase.RESOLVING
            ) {
                finish(Result.Failure(event.error))
            } else {
                emptyList()
            }
            is TransferEvent.Command -> command(event.command)
            is TransferEvent.SlotGranted -> if (phase == Phase.WAITING_FOR_SLOT && event.tag == currentTag) {
                phase = Phase.RUNNING
                watchdog?.arm(context.now)
                listOf(TransferAction.StartAttempt(currentTag, put))
            } else {
                emptyList()
            }
            is TransferEvent.Progress -> {
                if (phase == Phase.RUNNING && event.tag == currentTag && event.bytes > bytes) {
                    bytes = event.bytes
                    watchdog?.arm(context.now)
                }
                emptyList()
            }
            is TransferEvent.AttemptEnded -> if (event.tag == currentTag) ended(event, context) else emptyList()
            is TransferEvent.GateChanged -> {
                if (phase == Phase.RUNNING) watchdog?.gateChanged(event.change, context.now)
                emptyList()
            }
            TransferEvent.Due -> due(context)
            // It has a fixed key and size, one part, no file of its own to check, stage or move, and no store to
            // be rebuilt from.
            else -> emptyList()
        }
    }

    private fun started(): List<TransferAction> {
        val write = if (config.persists) {
            listOf(
                persist(TransferStatus.IN_PROGRESS, WriteReason.KEY_RESOLVED)
            )
        } else {
            listOf()
        }
        if (!config.startsAttempt) {
            phase = Phase.WAITING
            return write
        }
        return write + beginAttempt()
    }

    // A new tag, which first waits for a slot; the attempt starts with the slot's grant.
    private fun beginAttempt(): List<TransferAction> {
        attempt += 1
        phase = Phase.WAITING_FOR_SLOT
        return listOf(TransferAction.WantSlot(currentTag))
    }

    private val put: AttemptRequest
        get() = AttemptRequest.Put(
            PutRequest(
                ObjectTarget(photos, config.key, accelerate = false),
                "text/plain",
                emptyMap(),
                null,
                config.total
            ),
            UploadBody.FileRegion(File("/dev/null"), 0, config.total - 1)
        )

    private fun command(command: TransferCommand): List<TransferAction> = when (command) {
        TransferCommand.PAUSE -> when (phase) {
            Phase.RUNNING -> {
                phase = Phase.PAUSED
                watchdog?.disarm()
                listOf(TransferAction.StopAttempt(currentTag)) + persisted(TransferStatus.PAUSED, WriteReason.PAUSED)
            }
            // A want given up, or a backoff forgotten: nothing ran.
            Phase.WAITING_FOR_SLOT, Phase.BACKING_OFF -> {
                val withdraw = if (phase ==
                    Phase.WAITING_FOR_SLOT
                ) {
                    listOf(TransferAction.CancelAttempt(currentTag))
                } else {
                    listOf()
                }
                phase = Phase.PAUSED
                backoffUntil = null
                withdraw + persisted(TransferStatus.PAUSED, WriteReason.PAUSED)
            }
            else -> emptyList()
        }
        TransferCommand.RESUME -> if (phase == Phase.PAUSED) {
            // A resume resets the request's budget (D42).
            budget = RetryBudget()
            persisted(TransferStatus.IN_PROGRESS, WriteReason.RESUMED) + beginAttempt()
        } else {
            emptyList()
        }
        TransferCommand.CANCEL -> {
            val running = phase == Phase.RUNNING && config.cancelsItsAttempts
            val stop = if (running || phase == Phase.WAITING_FOR_SLOT) {
                listOf(TransferAction.CancelAttempt(currentTag))
            } else {
                emptyList()
            }
            stop + finish(Result.Failure(cancelled))
        }
    }

    private fun ended(event: TransferEvent.AttemptEnded, context: MachineContext): List<TransferAction> =
        when (val outcome = event.outcome) {
            // A 2xx that returned completes the upload, paused or not (T7).
            is AttemptOutcome.Put -> {
                bytes = config.total
                val item = S3Item(path = config.key, size = config.total, eTag = outcome.result.eTag)
                finish(Result.Success(TransferValue.Upload(S3UploadResult(item))))
            }
            is AttemptOutcome.Failed -> if (phase ==
                Phase.RUNNING
            ) {
                failed(outcome, event.countable, context)
            } else {
                emptyList()
            }
            else -> emptyList()
        }

    private fun failed(
        outcome: AttemptOutcome.Failed,
        countable: Boolean,
        context: MachineContext
    ): List<TransferAction> {
        watchdog?.disarm()
        if (!config.retries && RetryPolicy.classify(outcome) != RetryClass.INTERRUPTION) {
            val error = outcome.error as? AmplifyS3Exception
                ?: AmplifyS3TransferException("The test upload failed.", "Retry the upload.")
            return finish(Result.Failure(error))
        }
        return when (val decision = context.retry.decide(outcome, S3Action.UPLOAD, countable, budget)) {
            RetryDecision.RetryNow -> beginAttempt()
            is RetryDecision.RetryAfter -> {
                phase = Phase.BACKING_OFF
                backoffUntil = context.now.plusSaturating(decision.delay)
                emptyList()
            }
            is RetryDecision.Fail -> finish(Result.Failure(decision.error))
        }
    }

    private fun due(context: MachineContext): List<TransferAction> {
        if (config.ignoresDue) return emptyList()
        return when (phase) {
            Phase.BACKING_OFF -> if (backoffUntil?.let { context.now >= it } == true) {
                backoffUntil = null
                beginAttempt()
            } else {
                emptyList()
            }
            Phase.RUNNING -> when {
                watchdog?.check(context.now) != true -> emptyList()
                // A stall of an attempt the gate changed under: cut short, then backed off uncounted (§5.19).
                watchdog.isInterrupted -> listOf(TransferAction.CancelAttempt(currentTag)) +
                    failed(AttemptOutcome.Failed(AttemptInterruption.stalled()), countable = false, context)
                else -> listOf(TransferAction.CancelAttempt(currentTag)) + finish(Result.Failure(watchdog.stalled()))
            }
            else -> emptyList()
        }
    }

    private fun finish(outcome: TransferOutcome): List<TransferAction> {
        final = when (outcome) {
            is Result.Success -> S3TransferState.COMPLETED
            is Result.Failure ->
                if (outcome.error is AmplifyS3CancelledException) S3TransferState.CANCELLED else S3TransferState.FAILED
        }
        phase = Phase.FINISHED
        watchdog?.disarm()
        backoffUntil = null
        val status = when (final) {
            S3TransferState.COMPLETED -> TransferStatus.COMPLETED
            S3TransferState.CANCELLED -> TransferStatus.CANCELLED
            else -> TransferStatus.FAILED
        }
        val error = (outcome as? Result.Failure)?.error
        return persisted(status, WriteReason.TERMINAL, error) + TransferAction.Finish(outcome)
    }

    private fun persisted(status: TransferStatus, reason: WriteReason, error: AmplifyS3Exception? = null) =
        if (config.persists) listOf(persist(status, reason, error)) else emptyList()

    private fun persist(status: TransferStatus, reason: WriteReason, error: AmplifyS3Exception? = null) =
        TransferAction.Persist(
            TransferRecord(
                id = id,
                revision = 0,
                sequence = 0,
                kind = TransferKind.UPLOAD_FILE,
                status = status,
                key = config.key,
                createdAtMs = 0,
                updatedAtMs = 0,
                totalBytes = config.total,
                lastError = error?.let(StoredError::of)
            ),
            config.rewrites[reason] ?: reason
        )

    private fun onPump() {
        if (!PumpDispatcher.isCurrent) {
            config.log.offPump()
            error("A test machine was called off its coordinator's pump.")
        }
    }

    companion object {
        /** The error a cancel finishes the transfer with. */
        val cancelled = AmplifyS3CancelledException("The upload was cancelled.", "Start the upload again.")

        /** "start", "pause", "resume", "cancel", "resolved", "progress 1 40", "ended 1 put", "ended 1 failed", "due" … */
        fun describe(event: TransferEvent): String = when (event) {
            TransferEvent.Start -> "start"
            is TransferEvent.Command -> event.command.name.lowercase()
            is TransferEvent.Resolved -> "resolved"
            is TransferEvent.ResolveFailed -> "resolve failed"
            is TransferEvent.Progress -> "progress ${event.tag.attempt} ${event.bytes}"
            is TransferEvent.AttemptStarted -> "started ${event.tag.attempt} ${event.response.status}"
            is TransferEvent.AttemptEnded -> "ended ${event.tag.attempt} " + when (event.outcome) {
                is AttemptOutcome.Put -> "put"
                is AttemptOutcome.Failed -> "failed"
                AttemptOutcome.Interrupted -> "interrupted"
                else -> "other"
            }
            TransferEvent.Due -> "due"
            is TransferEvent.GateChanged -> "gate " + event.change.name.lowercase().replace('_', ' ')
            else -> "other ${event.javaClass.simpleName}"
        }
    }
}

/** What test machines were told, by transfer and across them, in order, and how often one was called off its pump. */
internal class MachineLog {
    private val lock = ReentrantLock()
    private val lines = HashMap<TransferId, MutableList<String>>()
    private val ordered = mutableListOf<Pair<TransferId, String>>()
    private var offPumpCalls = 0

    fun append(id: TransferId, line: String) {
        lock.withLock {
            lines.getOrPut(id) { mutableListOf() } += line
            ordered += id to line
        }
    }

    /** What the machines of [names]' transfers were told, in the one order the pump told them, as "name: line". */
    fun interleaved(names: Map<TransferId, String>): List<String> = lock.withLock {
        ordered.filter { it.first in names }.map { (id, line) -> "${names.getValue(id)}: $line" }
    }

    fun offPump() {
        lock.withLock { offPumpCalls += 1 }
    }

    /** What transfer [id]'s machine was told, oldest first. */
    fun lines(id: TransferId): List<String> = lock.withLock { lines[id].orEmpty().toList() }

    /** How many machine calls ran off their pump: 0 in every test. */
    val offPumpCount: Int
        get() = lock.withLock { offPumpCalls }
}
