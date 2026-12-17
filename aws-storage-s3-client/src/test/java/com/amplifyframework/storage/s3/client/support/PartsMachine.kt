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
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.PumpDispatcher
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.machines.TransferOutcome
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * A machine for slot tests, shaped like a multipart upload of [parts] parts of [key]: it wants a slot for every part
 * not yet uploaded, starts an UploadPart with each grant, and completes once every part is uploaded, a stopped part's
 * ETag included (T6), which gives up that part's newer want. A pause stops its running parts, whose slots are free at
 * once (D45), and gives up its wants; a resume wants a slot for each part left, as its next attempt; a cancel ends it.
 * It checks that it runs on its pump.
 */
internal class PartsMachine(
    val id: TransferId,
    private val key: String,
    private val parts: Int,
    private val log: MachineLog
) : TransferMachine {
    private val attempts = IntArray(parts + 1)
    private val uploaded = BooleanArray(parts + 1)
    private val running = HashSet<Int>()
    private var paused = false
    private var final: S3TransferState? = null

    /** The tag of [part]'s [attempt]-th attempt. */
    fun tag(part: Int, attempt: Int = 1) = AttemptTag(id, part, attempt)

    override val progress: S3TransferProgress
        get() {
            onPump()
            val state = final ?: when {
                paused -> S3TransferState.PAUSED
                running.isEmpty() -> S3TransferState.WAITING
                else -> S3TransferState.IN_PROGRESS
            }
            return S3TransferProgress((1..parts).count { uploaded[it] } * PART_SIZE, parts * PART_SIZE, state)
        }

    override val deadline: Long?
        get() {
            onPump()
            return null
        }

    override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> {
        onPump()
        if (final != null) return emptyList()
        return when (event) {
            TransferEvent.Start -> wantSlots()
            is TransferEvent.SlotGranted -> granted(event.tag)
            is TransferEvent.AttemptEnded -> ended(event.tag, event.outcome)
            is TransferEvent.Command -> when (event.command) {
                TransferCommand.PAUSE -> pause()
                TransferCommand.RESUME -> resume()
                TransferCommand.CANCEL -> cancel()
            }
            else -> emptyList()
        }
    }

    // Slot tests ask no what-if question, so its copy is itself, as ScriptedMachine's is.
    override fun deepCopy(): TransferMachine = this

    private fun current(part: Int) = AttemptTag(id, part, attempts[part])

    private fun pending() = (1..parts).filter { !uploaded[it] && it !in running }

    private fun wantSlots(): List<TransferAction> = pending().map { part ->
        attempts[part] += 1
        TransferAction.WantSlot(current(part))
    }

    private fun granted(tag: AttemptTag): List<TransferAction> {
        val part = tag.part
        if (paused || tag != current(part) || part in running || uploaded[part]) return emptyList()
        running += part
        log.append(id, "slot $part.${tag.attempt}")
        val request = PartRequest(ObjectTarget(photos, key, accelerate = false), "upload-$key", part, PART_SIZE)
        return listOf(
            TransferAction.StartAttempt(
                tag,
                AttemptRequest.UploadPart(request, UploadBody.FileRegion(File("/dev/null"), 0, PART_SIZE - 1))
            )
        )
    }

    private fun ended(tag: AttemptTag, outcome: AttemptOutcome): List<TransferAction> {
        val superseded = tag != current(tag.part)
        if (!superseded) running -= tag.part
        return when (outcome) {
            is AttemptOutcome.UploadPart -> {
                // A stopped attempt's ETag counts (T6), so the part's newer attempt, if it only wants a slot, goes.
                val withdrawal = if (superseded && tag.part !in running && !uploaded[tag.part]) {
                    listOf(TransferAction.CancelAttempt(current(tag.part)))
                } else {
                    emptyList()
                }
                uploaded[tag.part] = true
                withdrawal + if ((1..parts).all { uploaded[it] }) finish(Result.Success(done)) else emptyList()
            }
            is AttemptOutcome.Failed -> finish(
                Result.Failure(
                    outcome.error as? AmplifyS3Exception ?: AmplifyS3TransferException("A part failed.", "Retry.")
                )
            )
            else -> emptyList()
        }
    }

    private fun pause(): List<TransferAction> {
        if (paused) return emptyList()
        paused = true
        val stops = running.map { TransferAction.StopAttempt(current(it)) }
        val withdrawals = pending().map { TransferAction.CancelAttempt(current(it)) }
        running.clear()
        return stops + withdrawals
    }

    private fun resume(): List<TransferAction> {
        if (!paused) return emptyList()
        paused = false
        return wantSlots()
    }

    private fun cancel(): List<TransferAction> {
        val stops = running.map { TransferAction.CancelAttempt(current(it)) } +
            pending().map { TransferAction.CancelAttempt(current(it)) }
        running.clear()
        return stops + finish(Result.Failure(TestTransferMachine.cancelled))
    }

    private fun finish(outcome: TransferOutcome): List<TransferAction> {
        final = when {
            outcome is Result.Success -> S3TransferState.COMPLETED
            (outcome as Result.Failure).error === TestTransferMachine.cancelled -> S3TransferState.CANCELLED
            else -> S3TransferState.FAILED
        }
        return listOf(TransferAction.Finish(outcome))
    }

    private val done: TransferValue
        get() = TransferValue.Upload(S3UploadResult(S3Item(path = key, size = parts * PART_SIZE)))

    private fun onPump() {
        if (!PumpDispatcher.isCurrent) {
            log.offPump()
            error("A parts machine was called off its coordinator's pump.")
        }
    }

    companion object {
        /** Each part's size: S3's smallest. */
        const val PART_SIZE = 5L * 1024 * 1024
    }
}

/**
 * UploadPart answers that wait, each at the gate of its part of its key, until [upload] opens it, cancellably unless
 * the gates hold on through a cancel, as a part S3 already answered would; each returns the part's ETag.
 */
internal class PartGates(private val holdThroughCancel: Boolean = false) {
    private val gates = ConcurrentHashMap<Pair<String, Int>, CompletableDeferred<Unit>>()

    private fun gate(key: String, part: Int) = gates.getOrPut(key to part) { CompletableDeferred() }

    /** One answer, for any call. */
    val answer: Answer = {
        val request = request as PartRequest
        val gate = gate(request.target.key, request.partNumber)
        if (holdThroughCancel) withContext(NonCancellable) { gate.await() } else gate.await()
        "\"etag-${request.partNumber}\""
    }

    /** Lets [key]'s [part] return. */
    fun upload(key: String, part: Int) = gate(key, part).complete(Unit)
}

/** The key and part number of each UploadPart call [transport] has had, oldest first. */
internal fun partsMade(transport: FakeTransport): List<Pair<String, Int>> = transport.calls
    .filter { it.operation == FakeTransport.Operation.UPLOAD_PART }
    .map { (it.request as PartRequest).let { request -> request.target.key to request.partNumber } }
