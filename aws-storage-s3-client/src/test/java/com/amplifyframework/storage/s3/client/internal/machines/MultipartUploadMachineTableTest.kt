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

import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.transport.CompleteOutcome
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.support.MultipartFixture.KEY
import com.amplifyframework.storage.s3.client.support.MultipartFixture.MIB
import com.amplifyframework.storage.s3.client.support.MultipartFixture.PART_SIZE
import com.amplifyframework.storage.s3.client.support.MultipartFixture.START_MS
import com.amplifyframework.storage.s3.client.support.MultipartFixture.UPLOAD_ID
import com.amplifyframework.storage.s3.client.support.MultipartFixture.at
import com.amplifyframework.storage.s3.client.support.MultipartFixture.eTag
import com.amplifyframework.storage.s3.client.support.MultipartFixture.hexETag
import com.amplifyframework.storage.s3.client.support.MultipartFixture.identity
import com.amplifyframework.storage.s3.client.support.MultipartFixture.machine
import com.amplifyframework.storage.s3.client.support.MultipartFixture.multipartETag
import com.amplifyframework.storage.s3.client.support.MultipartFixture.nanos
import com.amplifyframework.storage.s3.client.support.MultipartFixture.tag
import com.amplifyframework.storage.s3.client.support.answer
import com.amplifyframework.storage.s3.client.support.create
import com.amplifyframework.storage.s3.client.support.describe
import com.amplifyframework.storage.s3.client.support.ended
import com.amplifyframework.storage.s3.client.support.failed
import com.amplifyframework.storage.s3.client.support.give
import com.amplifyframework.storage.s3.client.support.machineTest
import com.amplifyframework.storage.s3.client.support.partTag
import com.amplifyframework.storage.s3.client.support.phaseName
import com.amplifyframework.storage.s3.client.support.startPart
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.uploadEveryPart
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.io.File
import java.io.IOException
import org.junit.Test

/**
 * The multipart upload machine's whole state × event table (§5.14): 29 fixtures, at least one in each phase it can
 * reach, built from the events a real upload would have had, by every kind of event in PR 17's vocabulary, gate 0c's
 * `GateChanged` among them, with the engine's retry policy at a jitter of one half and a 60 s stall watchdog. Each has
 * the deadline its phase sets; each cell is given to a fresh fixture and checked for its next phase and actions, and a
 * cell the table leaves out must ask for nothing and change nothing. Cells cover §5.7's budgets and multipart specials,
 * T2, T5-T8, a cancel while completing or confirming, and the run gate's changes and a block's cut (§5.8).
 */
class MultipartUploadMachineTableTest {
    private class Cell(val next: String?, val actions: List<String>)

    // A cell whose fixture moves to [next].
    private fun cell(next: String, vararg actions: String) = Cell(next, actions.toList())

    // A cell whose fixture stays in its phase, which may still change: a part's state, a budget.
    private fun stays(vararg actions: String) = Cell(null, actions.toList())

    /** One kind of event, given at [at] seconds, built for the fixture it is given to, whose tags it may need. */
    private class TableEvent(
        val name: String,
        val at: Double = 0.0,
        val build: (MultipartUploadMachine) -> TransferEvent
    )

    private enum class Control { CREATE, COMPLETE, LIST, HEAD }

    private val pauseEvent = TransferEvent.Command(TransferCommand.PAUSE)
    private val resumeEvent = TransferEvent.Command(TransferCommand.RESUME)
    private val cancelEvent = TransferEvent.Command(TransferCommand.CANCEL)
    private val changed = AmplifyS3LocalFileException("The file to upload changed.", "Start the upload again.")
    private val invalidPath = AmplifyS3ValidationException("The path is empty.", "Pass the object's key.")
    private val response = ObjectResponse(200, null, null, 0, null, null, null, emptyMap())

    // An attempt the coordinator cut short once the network had been blocked for 2 s (§5.8 rule 2).
    private val cut = AttemptOutcome.Failed(AttemptInterruption.blocked())

    // S3's parts: every part at the plan's size, part 3's ETag from a late write; and one part short.
    private val listed = (1..8).map { ListedPart(it, PART_SIZE, if (it == 3) "\"etag-3-late\"" else hexETag(it)) }

    // The object the upload made, as HeadObject reads it, its ETag the one its parts make, and an earlier upload's of
    // three parts.
    private val made = HeadOutcome(8 * PART_SIZE, "\"${multipartETag((1..8).map(::hexETag))}\"", START_MS, "version-1")
    private val other = made.copy(eTag = "\"0123-3\"")

    // The control request in flight, if any: part 0's tags (T5).
    private fun MultipartUploadMachine.controlRequest(): Control? = when (val current = phase) {
        is MultipartUploadMachine.Phase.Creating -> Control.CREATE
        is MultipartUploadMachine.Phase.Aborting -> Control.CREATE.takeIf { current.awaitingCreate }
        is MultipartUploadMachine.Phase.Completing -> Control.COMPLETE
        is MultipartUploadMachine.Phase.Relisting -> Control.LIST.takeIf { current.until == null }
        is MultipartUploadMachine.Phase.Confirming -> Control.HEAD.takeIf { current.until == null }
        else -> null
    }

    // An answer of [request]: the request in flight's when it is that one, else one with a tag never in flight.
    private fun MultipartUploadMachine.answerTag(request: Control) =
        control?.takeIf { controlRequest() == request } ?: tag(0, 98)

    private fun MultipartUploadMachine.controlTag() = control ?: tag(0, 98)

    private val events = listOf(
        TableEvent("start") { TransferEvent.Start },
        TableEvent("pause") { TransferEvent.Command(TransferCommand.PAUSE) },
        TableEvent("resume") { TransferEvent.Command(TransferCommand.RESUME) },
        TableEvent("resume at 30 s", 30.0) { TransferEvent.Command(TransferCommand.RESUME) },
        TableEvent("cancel") { TransferEvent.Command(TransferCommand.CANCEL) },
        TableEvent("fail") { TransferEvent.Fail(changed) },
        TableEvent("bound") { TransferEvent.Bound(testContext()) },
        TableEvent("resolved") { TransferEvent.Resolved(KEY) },
        TableEvent("resolve failed") { TransferEvent.ResolveFailed(invalidPath) },
        // Another machine's events, and inspections, which only an upload of a file with the identity rule asks for,
        // the app's or the staged copy, as none of these fixtures is (its own tests are MultipartUploadMachineTest's)
        TableEvent("inspected") { TransferEvent.Inspected(identity(8 * PART_SIZE)) },
        TableEvent("inspect failed") { TransferEvent.InspectFailed(changed) },
        TableEvent("destination checked") { TransferEvent.DestinationChecked },
        TableEvent("destination failed") { TransferEvent.DestinationFailed(changed) },
        TableEvent("space checked") { TransferEvent.SpaceChecked(1L shl 30) },
        TableEvent("staged") { TransferEvent.Staged(File("/tmp/staged.data")) },
        TableEvent("stage failed") { TransferEvent.StageFailed(changed) },
        TableEvent("stage skipped") { TransferEvent.StageSkipped },
        TableEvent("attempt started") { TransferEvent.AttemptStarted(it.partTag(4), response) },
        TableEvent("checkpointed") { TransferEvent.Checkpointed(it.partTag(4), MIB) },
        TableEvent("checkpoint failed") { TransferEvent.CheckpointFailed(it.partTag(4), changed) },
        TableEvent("moved") { TransferEvent.Moved(MIB) },
        TableEvent("move failed") { TransferEvent.MoveFailed(changed) },
        TableEvent("partial deleted") { TransferEvent.PartialDeleted(File("/tmp/partial.part")) },
        // Writes done
        TableEvent("saved upload ID") { TransferEvent.Saved(WriteReason.UPLOAD_ID) },
        TableEvent("saved paused") { TransferEvent.Saved(WriteReason.PAUSED) },
        // Slots: the one it wants, else one it never asked for; one for part 3's first attempt; and one for the control
        // request in flight, else for a control request never sent
        TableEvent("slot granted") { TransferEvent.SlotGranted(it.want ?: tag(5, 9)) },
        TableEvent("slot granted again") { TransferEvent.SlotGranted(tag(3, 1)) },
        TableEvent("slot granted for the control request") { TransferEvent.SlotGranted(it.control ?: tag(0, 99)) },
        // Parts: part 4's attempt that runs, part 2's that was stopped, else attempts never begun
        TableEvent("progress") { TransferEvent.Progress(it.partTag(4), MIB) },
        TableEvent("part uploaded") { ended(it.partTag(4), AttemptOutcome.UploadPart(eTag(4))) },
        TableEvent("part failed 500") { ended(it.partTag(4), failed(500, "InternalError")) },
        TableEvent("part failed 403") { ended(it.partTag(4), failed(403, "AccessDenied")) },
        TableEvent("part failed NoSuchUpload") { ended(it.partTag(4), failed(404, "NoSuchUpload")) },
        TableEvent("part failed without a response") {
            ended(it.partTag(4), AttemptOutcome.Failed(IOException("reset")), countable = false)
        },
        TableEvent("part interrupted") { ended(it.partTag(4), AttemptOutcome.Interrupted) },
        TableEvent("part answered as a Put") { ended(it.partTag(4), AttemptOutcome.Put(PutOutcome("\"put\"", null))) },
        TableEvent("stopped part uploaded") {
            ended(it.partTag(2), AttemptOutcome.UploadPart(eTag(2)), countable = false)
        },
        TableEvent("stopped part uploaded with a blank ETag") {
            ended(it.partTag(2), AttemptOutcome.UploadPart(" "), countable = false)
        },
        TableEvent("stopped part interrupted") {
            ended(it.partTag(2), AttemptOutcome.Interrupted, countable = false)
        },
        // Control requests: each answer as the request in flight's when it is that request, else as a stray one
        TableEvent("created") { ended(it.answerTag(Control.CREATE), AttemptOutcome.Created(UPLOAD_ID)) },
        TableEvent("created another") { ended(it.answerTag(Control.CREATE), AttemptOutcome.Created("mpu-2")) },
        TableEvent("created blank") { ended(it.answerTag(Control.CREATE), AttemptOutcome.Created(" ")) },
        TableEvent("completed") {
            ended(it.answerTag(Control.COMPLETE), AttemptOutcome.Completed(CompleteOutcome("\"0123-8\"", null)))
        },
        TableEvent("parts listed") { ended(it.answerTag(Control.LIST), AttemptOutcome.PartsListed(listed)) },
        TableEvent("parts listed short") {
            ended(it.answerTag(Control.LIST), AttemptOutcome.PartsListed(listed.dropLast(1)))
        },
        TableEvent("headed made") { ended(it.answerTag(Control.HEAD), AttemptOutcome.Headed(made)) },
        TableEvent("headed other") { ended(it.answerTag(Control.HEAD), AttemptOutcome.Headed(other)) },
        TableEvent("control failed 500") { ended(it.controlTag(), failed(500, "InternalError")) },
        // The policy retries ExpiredToken once at once (§5.7)
        TableEvent("control failed ExpiredToken") { ended(it.controlTag(), failed(400, "ExpiredToken")) },
        TableEvent("control failed 403") { ended(it.controlTag(), failed(403, "AccessDenied")) },
        TableEvent("control failed NoSuchUpload") { ended(it.controlTag(), failed(404, "NoSuchUpload")) },
        TableEvent("control failed InvalidPart") { ended(it.controlTag(), failed(400, "InvalidPart")) },
        TableEvent("control interrupted") { ended(it.controlTag(), AttemptOutcome.Interrupted) },
        TableEvent("control answered as a Get") {
            ended(it.controlTag(), AttemptOutcome.Get(GetOutcome(response, 0)))
        },
        TableEvent("created stale") { ended(tag(0, 99), AttemptOutcome.Created("mpu-3")) },
        // The run gate at 10 s: closed under the attempts in flight, opened again, and the network's or the grant's
        // epoch grown under an open gate (§5.8); and a block's cut of part 4's attempt or of the control request in
        // flight, never countable
        TableEvent("gate closed", 10.0) { TransferEvent.GateChanged(GateChange.CLOSED) },
        TableEvent("gate opened", 10.0) { TransferEvent.GateChanged(GateChange.OPENED) },
        TableEvent("network changed", 10.0) { TransferEvent.GateChanged(GateChange.NETWORK_CHANGED) },
        TableEvent("grant changed", 10.0) { TransferEvent.GateChanged(GateChange.GRANT_CHANGED) },
        TableEvent("part cut short") { ended(it.partTag(4), cut, countable = false) },
        TableEvent("control cut short") { ended(it.controlTag(), cut, countable = false) },
        // Time: part 3's backoff and the Create's, the Complete's, ListParts' and HeadObject's end at 0.25 s, the
        // stopped attempts' bounds at 30 s
        TableEvent("due") { TransferEvent.Due },
        TableEvent("due at 0.25 s", 0.25) { TransferEvent.Due },
        TableEvent("due at 30 s", 30.0) { TransferEvent.Due }
    )

    // The fixtures by name, each built from the events a real upload would have had; all of 8 parts of 5 MiB, watched
    // for 60 s.
    private val fixtures: Map<String, () -> MultipartUploadMachine> = linkedMapOf(
        "idle" to { watched() },
        "resolving" to { watched().apply { give(TransferEvent.Start) } },
        "resolving paused" to { watched().apply { give(TransferEvent.Start, pauseEvent) } },
        "creating" to ::creating,
        "creating paused" to { creating().apply { give(pauseEvent) } },
        "creating backoff" to { creating().apply { answer(failed(500, "InternalError")) } },
        "paused before the Create" to {
            watched().apply { give(TransferEvent.Start, pauseEvent, TransferEvent.Resolved(KEY)) }
        },
        "uploading unsaved" to { creating().apply { answer(AttemptOutcome.Created(UPLOAD_ID)) } },
        "uploading" to ::uploading,
        "paused" to { uploading().apply { give(pauseEvent) } },
        "completing" to ::completing,
        "completing cancelled" to { completing().apply { give(cancelEvent) } },
        "completing after the cancel" to {
            completing().apply {
                give(cancelEvent)
                answer(failed(500, "InternalError"))
                give(TransferEvent.Due, at = 0.375)
            }
        },
        "completing backoff" to { completing().apply { answer(failed(500, "InternalError")) } },
        // Cancelled while the Complete was in flight, which then failed as the policy retries
        "completing backoff cancelled" to {
            completing().apply {
                give(cancelEvent)
                answer(failed(500, "InternalError"))
            }
        },
        "relisting" to ::relisting,
        "relisting backoff" to { relisting().apply { answer(failed(500, "InternalError")) } },
        "confirming" to ::confirming,
        "confirming paused" to { confirming().apply { give(pauseEvent) } },
        "confirming cancelled" to { confirming().apply { give(cancelEvent) } },
        "confirming backoff" to { confirming().apply { answer(failed(500, "InternalError")) } },
        "confirming backoff paused" to {
            confirming().apply {
                answer(failed(500, "InternalError"))
                give(pauseEvent)
            }
        },
        "confirming backoff cancelled" to {
            confirming().apply {
                give(cancelEvent)
                answer(failed(500, "InternalError"))
            }
        },
        // Cancelled while the Complete was in flight, which then found no upload: HeadObject goes after the cancel
        "confirming after the cancel" to {
            completing().apply {
                give(cancelEvent)
                answer(failed(404, "NoSuchUpload"))
            }
        },
        "aborting for the Create" to { creating().apply { give(cancelEvent) } },
        "aborting" to { uploading().apply { give(cancelEvent) } },
        "completed" to {
            completing().apply { answer(AttemptOutcome.Completed(CompleteOutcome("\"0123-8\"", null))) }
        },
        "failed" to { creating().apply { answer(failed(403, "AccessDenied")) } },
        "cancelled" to { watched().apply { give(TransferEvent.Start, cancelEvent) } }
    )

    private val finished = setOf("completed", "failed", "cancelled")
    private val withoutKey = setOf("idle", "resolving", "resolving paused")

    // The phase of the fixtures not named after theirs.
    private val phaseOf = mapOf("paused before the Create" to "paused", "uploading unsaved" to "uploading")

    // Cells every unfinished fixture has, unless its own say otherwise: a stray Create result is aborted once the key
    // is known (T8). A grant it doesn't want asks for nothing, so its slot lapses back (D45).
    private fun defaults(name: String): Map<String, Cell> = if (name in finished || name in withoutKey) {
        emptyMap()
    } else {
        mapOf("created stale" to stays("abort mpu-3"))
    }

    // The deadline each fixture's phase sets, in seconds; the others have none.
    private val deadlines = mapOf(
        "creating backoff" to 0.25,
        "uploading" to 0.25,
        "paused" to 30.0,
        "completing backoff" to 0.375,
        "completing backoff cancelled" to 0.375,
        "relisting backoff" to 0.25,
        "confirming backoff" to 0.25,
        "confirming backoff paused" to 0.25,
        "confirming backoff cancelled" to 0.25,
        "aborting" to 30.0
    )

    // The cells that change something, by fixture, then by event.
    private val cells: Map<String, Map<String, Cell>> = mapOf(
        "idle" to mapOf(
            "start" to cell("resolving", "resolve key"),
            "cancel" to cell("cancelled", "finish cancelled"),
            "fail" to cell("failed", "finish local_file")
        ),
        "resolving" to mapOf(
            "pause" to cell("resolving paused"),
            "cancel" to cell("cancelled", "finish cancelled"),
            "fail" to cell("failed", "finish local_file"),
            "resolved" to cell("creating", "persist waiting KEY_RESOLVED", "create"),
            "resolve failed" to cell("failed", "finish validation")
        ),
        "resolving paused" to mapOf(
            "resume" to cell("resolving"),
            "resume at 30 s" to cell("resolving"),
            "cancel" to cell("cancelled", "finish cancelled"),
            "fail" to cell("failed", "finish local_file"),
            "resolved" to cell("paused", "persist paused KEY_RESOLVED"),
            "resolve failed" to cell("failed", "finish validation")
        ),
        "creating" to mapOf(
            "pause" to cell("creating paused", "persist paused PAUSED"),
            "cancel" to cell("aborting for the Create", "persist cancelled TERMINAL"),
            "fail" to cell("aborting for the Create", "persist failed TERMINAL"),
            "created" to cell("uploading", "persist waiting UPLOAD_ID confirmed"),
            "created another" to cell("uploading", "persist waiting UPLOAD_ID confirmed"),
            "created blank" to cell("failed", "persist failed TERMINAL", "finish unknown"),
            "control failed 500" to cell("creating backoff"),
            "control failed ExpiredToken" to cell("creating", "create"),
            "control cut short" to cell("creating", "create"),
            "control failed 403" to cell("failed", "persist failed TERMINAL", "finish access_denied"),
            "control failed NoSuchUpload" to cell("failed", "persist failed TERMINAL", "finish not_found"),
            "control failed InvalidPart" to cell("failed", "persist failed TERMINAL", "finish service"),
            "control interrupted" to cell("creating backoff"),
            "control answered as a Get" to cell("failed", "persist failed TERMINAL", "finish unknown")
        ),
        "creating paused" to mapOf(
            "resume" to cell("creating", "persist waiting RESUMED"),
            "resume at 30 s" to cell("creating", "persist waiting RESUMED"),
            "cancel" to cell("aborting for the Create", "persist cancelled TERMINAL"),
            "fail" to cell("aborting for the Create", "persist failed TERMINAL"),
            "created" to cell("paused", "persist paused UPLOAD_ID confirmed"),
            "created another" to cell("paused", "persist paused UPLOAD_ID confirmed"),
            "created blank" to cell("failed", "persist failed TERMINAL", "finish unknown"),
            "control failed 500" to cell("paused"),
            "control failed ExpiredToken" to cell("paused"),
            "control cut short" to cell("paused"),
            "control failed 403" to cell("failed", "persist failed TERMINAL", "finish access_denied"),
            "control failed NoSuchUpload" to cell("failed", "persist failed TERMINAL", "finish not_found"),
            "control failed InvalidPart" to cell("failed", "persist failed TERMINAL", "finish service"),
            "control interrupted" to cell("paused"),
            "control answered as a Get" to cell("failed", "persist failed TERMINAL", "finish unknown")
        ),
        "creating backoff" to mapOf(
            "pause" to cell("paused", "persist paused PAUSED"),
            "cancel" to cell("cancelled", "persist cancelled TERMINAL", "finish cancelled"),
            "fail" to cell("failed", "persist failed TERMINAL", "finish local_file"),
            "created" to stays("abort mpu-1"),
            "created another" to stays("abort mpu-2"),
            "due at 0.25 s" to cell("creating", "create"),
            "due at 30 s" to cell("creating", "create")
        ),
        "paused before the Create" to mapOf(
            "resume" to cell("creating", "persist waiting RESUMED", "create"),
            "resume at 30 s" to cell("creating", "persist waiting RESUMED", "create"),
            "cancel" to cell("cancelled", "persist cancelled TERMINAL", "finish cancelled"),
            "fail" to cell("failed", "persist failed TERMINAL", "finish local_file"),
            "created" to stays("abort mpu-1"),
            "created another" to stays("abort mpu-2")
        ),
        "uploading unsaved" to mapOf(
            "pause" to cell("paused", "persist paused PAUSED"),
            "cancel" to cell("cancelled", "persist cancelled TERMINAL", "abort mpu-1", "finish cancelled"),
            "fail" to cell("failed", "persist failed TERMINAL", "abort mpu-1", "finish local_file"),
            "saved upload ID" to stays("want 1.1"),
            "created another" to stays("abort mpu-2")
        ),
        "uploading" to mapOf(
            "pause" to cell("paused", "persist paused PAUSED", "stop 4.1", "cancel 5.1"),
            "cancel" to cell("aborting", "persist cancelled TERMINAL", "stop 4.1", "cancel 5.1"),
            "fail" to cell("aborting", "persist failed TERMINAL", "stop 4.1", "cancel 5.1"),
            "slot granted" to stays("send 5.1", "want 6.1"),
            "progress" to stays(),
            "part uploaded" to stays("persist part 4"),
            "part failed 500" to stays(),
            "part failed 403" to cell("aborting", "persist failed TERMINAL", "cancel 5.1"),
            "part failed NoSuchUpload" to cell("aborting", "persist failed TERMINAL", "cancel 5.1"),
            "part failed without a response" to stays(),
            "part interrupted" to stays(),
            "part answered as a Put" to cell("aborting", "persist failed TERMINAL", "cancel 5.1"),
            "stopped part uploaded" to stays("persist part 2"),
            "stopped part uploaded with a blank ETag" to stays(),
            "stopped part interrupted" to stays(),
            "created another" to stays("abort mpu-2"),
            // Part 4's watchdog follows the gate, held, armed until 60 s or left running, each change making its stall
            // an uncounted interruption; a cut makes part 4 pending again, the want for part 5 standing
            "gate closed" to stays(),
            "gate opened" to stays(),
            "network changed" to stays(),
            "grant changed" to stays(),
            "part cut short" to stays(),
            "due at 0.25 s" to stays(),
            "due at 30 s" to stays()
        ),
        "paused" to mapOf(
            "resume" to cell("uploading", "persist waiting RESUMED", "want 3.3"),
            "resume at 30 s" to cell("uploading", "persist waiting RESUMED", "want 2.2"),
            "cancel" to cell("aborting", "persist cancelled TERMINAL"),
            "fail" to cell("aborting", "persist failed TERMINAL"),
            "part uploaded" to stays("persist part 4"),
            "part failed 500" to stays(),
            "part failed 403" to stays(),
            "part failed NoSuchUpload" to stays(),
            "part failed without a response" to stays(),
            "part interrupted" to stays(),
            "part answered as a Put" to stays(),
            "stopped part uploaded" to stays("persist part 2"),
            "stopped part uploaded with a blank ETag" to stays(),
            "stopped part interrupted" to stays(),
            "created another" to stays("abort mpu-2"),
            "part cut short" to stays(),
            "due at 30 s" to stays()
        ),
        "completing" to mapOf(
            "cancel" to cell("completing cancelled", "persist cancelled TERMINAL"),
            "created another" to stays("abort mpu-2"),
            "completed" to cell("completed", "persist completed TERMINAL", "finish completed"),
            "control failed 500" to cell("completing backoff"),
            "control failed ExpiredToken" to cell("completing", "complete 1,2,3,4,5,6,7,8"),
            "control cut short" to cell("completing", "complete 1,2,3,4,5,6,7,8"),
            "control failed 403" to cell("failed", "persist failed TERMINAL", "abort mpu-1", "finish access_denied"),
            "control failed NoSuchUpload" to cell("confirming", "head object"),
            "control failed InvalidPart" to cell("relisting", "list parts"),
            "control interrupted" to cell("completing backoff"),
            "control answered as a Get" to cell("failed", "persist failed TERMINAL", "abort mpu-1", "finish unknown")
        ),
        // The Complete in flight at the cancel decides, but a failure the policy retries may have made the object:
        // one more Complete decides then
        "completing cancelled" to mapOf(
            "created another" to stays("abort mpu-2"),
            "completed" to cell("completed", "persist completed TERMINAL", "finish completed"),
            "control failed 500" to cell("completing backoff cancelled"),
            "control failed ExpiredToken" to cell("completing after the cancel", "complete 1,2,3,4,5,6,7,8"),
            "control cut short" to cell("completing after the cancel", "complete 1,2,3,4,5,6,7,8"),
            "control failed 403" to cancelledWithAbort,
            "control failed NoSuchUpload" to cell("confirming after the cancel", "head object"),
            "control failed InvalidPart" to cancelledWithAbort,
            "control interrupted" to cell("completing backoff cancelled"),
            "control answered as a Get" to cell("failed", "persist failed TERMINAL", "abort mpu-1", "finish unknown")
        ),
        "completing after the cancel" to mapOf(
            "created another" to stays("abort mpu-2"),
            "completed" to cell("completed", "persist completed TERMINAL", "finish completed"),
            "control failed 500" to cancelledWithAbort,
            "control failed ExpiredToken" to cancelledWithAbort,
            "control cut short" to cancelledWithAbort,
            "control failed 403" to cancelledWithAbort,
            "control failed NoSuchUpload" to cell("confirming after the cancel", "head object"),
            "control failed InvalidPart" to cancelledWithAbort,
            "control interrupted" to cancelledWithAbort,
            "control answered as a Get" to cell("failed", "persist failed TERMINAL", "abort mpu-1", "finish unknown")
        ),
        // The Complete that failed may have made the object, so a cancel lets the next decide (D41), and cleanup's Fail
        // leaves it to S3, which has every part
        "completing backoff" to mapOf(
            "cancel" to cell("completing backoff cancelled", "persist cancelled TERMINAL"),
            "created another" to stays("abort mpu-2"),
            "due at 30 s" to cell("completing", "complete 1,2,3,4,5,6,7,8")
        ),
        "completing backoff cancelled" to mapOf(
            "created another" to stays("abort mpu-2"),
            "due at 30 s" to cell("completing after the cancel", "complete 1,2,3,4,5,6,7,8")
        ),
        "relisting" to mapOf(
            "cancel" to cell(
                "cancelled",
                "cancel 0.3",
                "persist cancelled TERMINAL",
                "abort mpu-1",
                "finish cancelled"
            ),
            "created another" to stays("abort mpu-2"),
            "parts listed" to cell("completing", "persist part 3", "complete 1,2,3,4,5,6,7,8"),
            "parts listed short" to failedWithInvalidPart,
            "control failed 500" to cell("relisting backoff"),
            "control failed ExpiredToken" to cell("relisting", "list parts"),
            "control cut short" to cell("relisting", "list parts"),
            "control failed 403" to failedWithInvalidPart,
            "control failed NoSuchUpload" to cell("failed", "persist failed TERMINAL", "finish service"),
            "control failed InvalidPart" to failedWithInvalidPart,
            "control interrupted" to cell("relisting backoff"),
            "control answered as a Get" to cell("failed", "persist failed TERMINAL", "abort mpu-1", "finish unknown")
        ),
        "relisting backoff" to mapOf(
            "cancel" to cancelledWithAbort,
            "created another" to stays("abort mpu-2"),
            "due at 0.25 s" to cell("relisting", "list parts"),
            "due at 30 s" to cell("relisting", "list parts")
        ),
        "confirming" to mapOf(
            "pause" to cell("confirming paused"),
            "cancel" to cell("confirming cancelled"),
            "created another" to stays("abort mpu-2"),
            "headed made" to cell("completed", "persist completed TERMINAL", "finish completed"),
            "headed other" to failedNotFound,
            "control failed 500" to cell("confirming backoff"),
            "control failed ExpiredToken" to cell("confirming", "head object"),
            "control cut short" to cell("confirming", "head object"),
            "control failed 403" to failedNotFound,
            "control failed NoSuchUpload" to failedNotFound,
            "control failed InvalidPart" to failedNotFound,
            "control interrupted" to cell("confirming backoff"),
            "control answered as a Get" to cell("failed", "persist failed TERMINAL", "finish unknown")
        ),
        // A pause shows the upload paused, and HeadObject still decides
        "confirming paused" to mapOf(
            "resume" to cell("confirming"),
            "resume at 30 s" to cell("confirming"),
            "cancel" to cell("confirming cancelled"),
            "created another" to stays("abort mpu-2"),
            "headed made" to cell("completed", "persist completed TERMINAL", "finish completed"),
            "headed other" to failedNotFound,
            "control failed 500" to cell("confirming backoff paused"),
            "control failed ExpiredToken" to cell("confirming paused", "head object"),
            "control cut short" to cell("confirming paused", "head object"),
            "control failed 403" to failedNotFound,
            "control failed NoSuchUpload" to failedNotFound,
            "control failed InvalidPart" to failedNotFound,
            "control interrupted" to cell("confirming backoff paused"),
            "control answered as a Get" to cell("failed", "persist failed TERMINAL", "finish unknown")
        ),
        // The HeadObject in flight at the cancel decides, and one more after a failure the policy retries
        "confirming cancelled" to mapOf(
            "created another" to stays("abort mpu-2"),
            "headed made" to cell("completed", "persist completed TERMINAL", "finish completed"),
            "headed other" to cancelledWithoutAbort,
            "control failed 500" to cell("confirming backoff cancelled"),
            "control failed ExpiredToken" to cell("confirming after the cancel", "head object"),
            "control cut short" to cell("confirming after the cancel", "head object"),
            "control failed 403" to cancelledWithoutAbort,
            "control failed NoSuchUpload" to cancelledWithoutAbort,
            "control failed InvalidPart" to cancelledWithoutAbort,
            "control interrupted" to cell("confirming backoff cancelled"),
            "control answered as a Get" to cell("failed", "persist failed TERMINAL", "finish unknown")
        ),
        "confirming backoff" to mapOf(
            "pause" to cell("confirming backoff paused"),
            "cancel" to cell("confirming backoff cancelled"),
            "created another" to stays("abort mpu-2"),
            "due at 0.25 s" to cell("confirming", "head object"),
            "due at 30 s" to cell("confirming", "head object")
        ),
        // HeadObject is sent again paused, as the upload still shows
        "confirming backoff paused" to mapOf(
            "resume" to cell("confirming backoff"),
            "resume at 30 s" to cell("confirming backoff"),
            "cancel" to cell("confirming backoff cancelled"),
            "created another" to stays("abort mpu-2"),
            "due at 0.25 s" to cell("confirming paused", "head object"),
            "due at 30 s" to cell("confirming paused", "head object")
        ),
        "confirming backoff cancelled" to mapOf(
            "created another" to stays("abort mpu-2"),
            "due at 0.25 s" to cell("confirming after the cancel", "head object"),
            "due at 30 s" to cell("confirming after the cancel", "head object")
        ),
        // A HeadObject sent after the cancel decides at its first failure, counted or not, as a Complete sent then does
        "confirming after the cancel" to mapOf(
            "created another" to stays("abort mpu-2"),
            "headed made" to cell("completed", "persist completed TERMINAL", "finish completed"),
            "headed other" to cancelledWithoutAbort,
            "control failed 500" to cancelledWithoutAbort,
            "control failed ExpiredToken" to cancelledWithoutAbort,
            "control cut short" to cancelledWithoutAbort,
            "control failed 403" to cancelledWithoutAbort,
            "control failed NoSuchUpload" to cancelledWithoutAbort,
            "control failed InvalidPart" to cancelledWithoutAbort,
            "control interrupted" to cancelledWithoutAbort,
            "control answered as a Get" to cell("failed", "persist failed TERMINAL", "finish unknown")
        ),
        // The finish writes the cancelled record again, with the upload ID the Create made
        "aborting for the Create" to mapOf(
            "created" to cell("cancelled", "persist cancelled TERMINAL", "abort mpu-1", "finish cancelled"),
            "created another" to cell("cancelled", "persist cancelled TERMINAL", "abort mpu-2", "finish cancelled"),
            "created blank" to cancelledWithoutAbort,
            "control failed 500" to cancelledWithoutAbort,
            "control failed ExpiredToken" to cancelledWithoutAbort,
            "control cut short" to cancelledWithoutAbort,
            "control failed 403" to cancelledWithoutAbort,
            "control failed NoSuchUpload" to cancelledWithoutAbort,
            "control failed InvalidPart" to cancelledWithoutAbort,
            "control interrupted" to cancelledWithoutAbort,
            "control answered as a Get" to cancelledWithoutAbort
        ),
        "aborting" to mapOf(
            "part uploaded" to stays(),
            "part failed 500" to stays(),
            "part failed 403" to stays(),
            "part failed NoSuchUpload" to stays(),
            "part failed without a response" to stays(),
            "part interrupted" to stays(),
            "part answered as a Put" to stays(),
            "stopped part uploaded" to stays(),
            "stopped part uploaded with a blank ETag" to stays(),
            "stopped part interrupted" to stays(),
            "created another" to stays("abort mpu-2"),
            "part cut short" to stays(),
            "due at 30 s" to cancelledWithAbort
        ),
        "completed" to emptyMap(),
        "failed" to emptyMap(),
        "cancelled" to emptyMap()
    )

    private val cancelledWithAbort: Cell
        get() = cell("cancelled", "persist cancelled TERMINAL", "abort mpu-1", "finish cancelled")

    private val cancelledWithoutAbort: Cell
        get() = cell("cancelled", "persist cancelled TERMINAL", "finish cancelled")

    private val failedWithInvalidPart: Cell
        get() = cell("failed", "persist failed TERMINAL", "abort mpu-1", "finish service")

    private val failedNotFound: Cell
        get() = cell("failed", "persist failed TERMINAL", "finish not_found")

    // The table

    @Test
    fun `the phases before the upload exists answer every event as the table says`() =
        assertTable("idle", "resolving", "resolving paused", "creating", "creating paused", "creating backoff")

    @Test
    fun `the phases with an upload answer every event as the table says`() = machineTest {
        // Given: the uploading fixture has a part in each state, and wants part 5's slot
        uploading().parts.all.map { it.state } shouldBe listOf(
            PartState.Uploaded(eTag(1)),
            PartState.Stopping(tag(2, 1), nanos(30.0)),
            PartState.BackingOff(nanos(0.25)),
            PartState.Running(tag(4, 1), 0),
            PartState.Pending,
            PartState.Pending,
            PartState.Pending,
            PartState.Pending
        )
        uploading().want shouldBe tag(5, 1)
        assertTable("paused before the Create", "uploading unsaved", "uploading", "paused")
    }

    @Test
    fun `the phases that complete answer every event as the table says`() = assertTable(
        "completing",
        "completing cancelled",
        "completing after the cancel",
        "completing backoff",
        "completing backoff cancelled",
        "relisting",
        "relisting backoff",
        "confirming",
        "confirming paused",
        "confirming cancelled",
        "confirming backoff",
        "confirming backoff paused",
        "confirming backoff cancelled",
        "confirming after the cancel"
    )

    @Test
    fun `the aborting phases answer every event as the table says`() =
        assertTable("aborting for the Create", "aborting")

    // T2, T7 and T8

    @Test
    fun `a finished machine absorbs every event`() = machineTest {
        // Given: a completed, a failed and a cancelled upload
        assertTable("completed", "failed", "cancelled")

        // When: each is given every kind of event in a row, an hour later
        // Then: none asks for anything, and each keeps its phase, its snapshot and no deadline (T2)
        finished.forEach { name ->
            val machine = fixture(name)
            val view = machine.view
            events.forEach { event ->
                withClue("$name × ${event.name}") {
                    describe(machine.give(event.build(machine), at = 3_600.0)).shouldBeEmpty()
                }
            }
            machine.view shouldBe view
            machine.phaseName shouldBe name
            machine.deadline.shouldBeNull()
        }
    }

    @Test
    fun `a pause while completing, or while ListParts decides the Complete, is a no-op`() = machineTest {
        // Given: an upload whose eight parts S3 holds, completing, waiting to send its Complete again, and relisting;
        // a pause while HeadObject runs shows the upload paused, which the table checks
        listOf("completing", "completing backoff", "relisting").forEach { name ->
            val machine = fixture(name)
            val view = machine.view

            // When: it is paused and resumed
            val actions = listOf(machine.give(pauseEvent), machine.give(resumeEvent))

            // Then: neither asks for anything, and it stays as it was, every byte counted (T7)
            withClue(name) {
                actions.forEach { describe(it).shouldBeEmpty() }
                machine.view shouldBe view
                machine.progress.transferredBytes shouldBe 8 * PART_SIZE
            }
        }
    }

    @Test
    fun `a Create result outside creating becomes an abort`() = machineTest {
        // Given: a machine in each phase that isn't finished, and three Create results: the upload's own ID, another
        // with the upload's key, and one with a tag never in flight
        val awaiting = setOf("creating", "creating paused", "aborting for the Create")
        val withUpload = setOf("uploading unsaved", "uploading", "paused") + fixtures.keys.filter {
            it.startsWith("completing") || it.startsWith("relisting") || it.startsWith("confirming") || it == "aborting"
        }
        val results = listOf("mpu-1", "mpu-2")
        fixtures.keys.filter { it !in finished }.forEach { name ->
            results.forEach { uploadId ->
                // When: each, afresh, gets the result as its Create's, or as a stray one where none is awaited
                val machine = fixture(name)
                val actions =
                    describe(machine.give(ended(machine.answerTag(Control.CREATE), AttemptOutcome.Created(uploadId))))
                val stray = fixture(name).let { describe(it.give(ended(tag(0, 99), AttemptOutcome.Created(uploadId)))) }

                // Then: while the Create is awaited the result is the upload's, whatever its ID (T8); elsewhere it is
                // aborted, but the upload's own once it exists, which asks for nothing; a stray one is aborted
                // wherever the key is known, but the upload's own
                withClue("$name × $uploadId") {
                    when {
                        name in awaiting -> machine.uploadId shouldBe uploadId
                        name in withoutKey -> actions.shouldBeEmpty()
                        name in withUpload && uploadId == UPLOAD_ID -> actions.shouldBeEmpty()
                        else -> actions shouldBe listOf("abort $uploadId")
                    }
                    val own = uploadId == UPLOAD_ID && name in withUpload
                    stray shouldBe if (name in withoutKey || own) emptyList() else listOf("abort $uploadId")
                }
            }
        }
    }

    // deepCopy, and the vocabulary

    @Test
    fun `a deep copy answers every event as its original would, and shares nothing with it`() = machineTest {
        // Given: every fixture, and a deep copy of each
        fixtures.keys.forEach { name ->
            events.forEach { event ->
                val original = fixture(name)
                val before = original.view
                val copy = original.deepCopy() as MultipartUploadMachine
                val copiedView = copy.view
                val fresh = fixture(name)

                // When: the copy is given the event, then the original
                val copied = describe(copy.give(event.build(copy), at = event.at))
                val afterCopy = original.view
                val own = describe(original.give(event.build(original), at = event.at))

                // Then: the copy starts as the original is and answers as a fresh fixture does; the original is
                // unchanged by it, then answers the same (§5.14)
                withClue("$name × ${event.name}") {
                    copiedView shouldBe before
                    copy.view shouldBe fresh.also { it.give(event.build(it), at = event.at) }.view
                    afterCopy shouldBe before
                    own shouldBe copied
                    original.view shouldBe copy.view
                }
            }
        }
    }

    @Test
    fun `the table gives every event and every attempt outcome of the vocabulary`() = machineTest {
        // Given: the table's events, built for every fixture
        val built = fixtures.keys.flatMap { name -> events.map { it.build(fixture(name)) } }

        // When / Then: they are of every TransferEvent type and every AttemptOutcome type, so a type PR 17's
        // vocabulary gains has to be added here
        built.map { it::class }.toSet() shouldContainAll TransferEvent::class.sealedSubclasses
        built.filterIsInstance<TransferEvent.AttemptEnded>().map { it.outcome::class }.toSet() shouldContainAll
            AttemptOutcome::class.sealedSubclasses
        events.map { it.name }.toSet().size shouldBe events.size
    }

    // Checks every cell of [names], each given afresh: its actions and next phase, and for a cell the table leaves
    // out no action and no change at all; progress never decreases (T9). Each fixture has its phase's deadline.
    private fun assertTable(vararg names: String) = machineTest {
        val eventNames = events.map { it.name }.toSet()
        assertSoftly {
            names.forEach { name ->
                val expected = defaults(name) + cells.getValue(name)
                withClue("$name: cells for no event") { (expected.keys - eventNames).shouldBeEmpty() }
                val own = fixture(name).phaseName
                withClue("the fixture $name") { own shouldBe (phaseOf[name] ?: name) }
                val deadline = deadlines[name]?.let(::nanos)
                withClue("the fixture $name's deadline") { fixture(name).deadline shouldBe deadline }
                events.forEach { event ->
                    val machine = fixture(name)
                    val before = machine.view
                    val progress = machine.progress
                    val actions = describe(machine.give(event.build(machine), at = event.at))
                    val cell = expected[event.name]
                    withClue("$name × ${event.name}") {
                        actions shouldBe cell?.actions.orEmpty()
                        machine.phaseName shouldBe (cell?.next ?: own)
                        if (cell == null) machine.view shouldBe before
                        (machine.progress.transferredBytes >= progress.transferredBytes) shouldBe true
                        machine.progress.totalBytes shouldBe progress.totalBytes
                    }
                }
            }
        }
    }

    private fun fixture(name: String): MultipartUploadMachine = fixtures.getValue(name)()

    // Eight parts of 5 MiB, watched for 60 s: part 4's watchdog, armed at 0 s, waits until 50 s.
    private fun watched() = machine(parts = 8, watchdog = StallWatchdog(nanos(60.0)))

    private fun creating() = watched().apply { give(TransferEvent.Start, TransferEvent.Resolved(KEY)) }

    // Eight parts, one in each state: 1 uploaded; 2 stopped by a pause and a resume at 0 s, its attempt not yet ended,
    // bound at 30 s; 3 backing off after a 500, until 0.25 s; 4 running; 5 pending, its slot wanted; 6 to 8 pending.
    private fun uploading() = watched().apply {
        create()
        startPart(1)
        startPart(2)
        give(pauseEvent)
        give(ended(tag(1), AttemptOutcome.UploadPart(eTag(1)), countable = false))
        give(resumeEvent)
        startPart(3)
        give(ended(tag(3, 2), failed(500, "InternalError")))
        startPart(4)
    }

    // Its parts' ETags are S3's hex, so HeadObject can tell its object.
    private fun completing() = watched().apply {
        create()
        uploadEveryPart(hexETags = true)
    }

    private fun relisting() = completing().apply { answer(failed(400, "InvalidPart")) }

    private fun confirming() = completing().apply { answer(failed(404, "NoSuchUpload")) }
}
