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
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.PumpDispatcher
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.MultipartUpload
import com.amplifyframework.storage.s3.client.internal.machines.MultipartUploadMachine
import com.amplifyframework.storage.s3.client.internal.machines.MultipartUploadMachine.Phase
import com.amplifyframework.storage.s3.client.internal.machines.PartSource
import com.amplifyframework.storage.s3.client.internal.machines.PartState
import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable

/** Runs [block] in a pump task, as a coordinator runs machine code, which each TransferMachine member checks. */
internal fun <T> onPump(block: () -> T): T {
    var result: kotlin.Result<T>? = null
    PumpDispatcher(Direct).dispatch(EmptyCoroutineContext, Runnable { result = runCatching(block) })
    return checkNotNull(result).getOrThrow()
}

/** A machine test's body, run in a pump task. */
internal fun machineTest(body: () -> Unit) = onPump(body)

// Runs each task at once, on the dispatching thread.
private object Direct : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
}

/** The uploads machine tests make: `/tmp/video.mov` to `public/video.mov` in `my-app-bucket`, as upload `mpu-1`. */
internal object MultipartFixture {
    val id = TransferId("upload-1")
    const val KEY = "public/video.mov"
    const val UPLOAD_ID = "mpu-1"
    val local = File("/tmp/video.mov")
    val scope: ScopeKey = ScopeKey.of("my-app-bucket", "us-east-1")
    const val MIB = 1_024L * 1_024
    const val PART_SIZE = 5 * MIB

    /** The wall clock at 0 s on the test clock: 2026-12-16T00:00:00Z. */
    const val START_MS = 1_797_379_200_000L

    /** The target of every request, unaccelerated. */
    val target = ObjectTarget(scope, KEY, accelerate = false)

    /** The identity the route inspected for a source of [size] bytes. */
    fun identity(size: Long) = SourceIdentity(
        size = size,
        mtimeNs = 7_000_000_000,
        ctimeNs = 8_000_000_000,
        inode = 42,
        device = 3,
        mode = 0x81A4
    )

    /** An upload of [parts] parts of 5 MiB, the last [lastPart] bytes long if given, watched by [watchdog] if given. */
    fun machine(
        parts: Int = 6,
        lastPart: Long? = null,
        contentType: String = "video/quicktime",
        metadata: Map<String, String> = emptyMap(),
        accelerate: Boolean = false,
        sse: S3ServerSideEncryption? = null,
        stallTimeout: S3StallTimeout? = null,
        watchdog: StallWatchdog? = null
    ) = machine(
        size = (parts - 1) * PART_SIZE + (lastPart ?: PART_SIZE),
        contentType = contentType,
        metadata = metadata,
        accelerate = accelerate,
        sse = sse,
        stallTimeout = stallTimeout,
        watchdog = watchdog
    )

    /** An upload of a file of [size] bytes, from [partSize]. */
    fun machine(
        size: Long,
        partSize: Long = PART_SIZE,
        contentType: String = "video/quicktime",
        metadata: Map<String, String> = emptyMap(),
        accelerate: Boolean = false,
        sse: S3ServerSideEncryption? = null,
        stallTimeout: S3StallTimeout? = null,
        source: PartSource = PartSource.OfFile(local, identity(size)),
        kind: TransferKind = TransferKind.UPLOAD_FILE,
        watchdog: StallWatchdog? = null
    ) = MultipartUploadMachine(
        MultipartUpload(
            id = id,
            kind = kind,
            path = S3Path.fromString(KEY),
            scope = scope,
            accelerate = accelerate,
            contentType = contentType,
            metadata = metadata,
            sse = sse,
            stallTimeout = stallTimeout,
            source = source,
            partSize = partSize
        ),
        watchdog
    )

    /** The tag of part [part]'s [attempt]; part 0's are the control requests'. */
    fun tag(part: Int, attempt: Int = 1) = AttemptTag(id, part, attempt)

    /**
     * The context at [seconds] on the test clock, whose retries draw at one half: full-jitter tiers wait half of each
     * bound, and the Complete's count and uncounted failures three quarters.
     */
    fun at(seconds: Double) =
        MachineContext(nanos(seconds), START_MS + (seconds * 1_000).roundToLong(), RetryPolicy(fixedRandom(0.5)))

    fun nanos(seconds: Double): Long = (seconds * 1_000_000_000).roundToLong()

    /** Part [part]'s ETag, `"etag-<part>"`. */
    fun eTag(part: Int) = "\"etag-$part\""

    /** A part ETag as S3 gives one: the quoted lower-case hex of an MD5, here of `part-<part>`. */
    fun hexETag(part: Int) = "\"${hex(md5("part-$part".encodeToByteArray()))}\""

    /**
     * The ETag of the object a multipart upload of parts with [eTags], each the hex of an MD5, makes, computed apart
     * from the machine's: the MD5 of their digests, then "-" and their count.
     */
    fun multipartETag(eTags: List<String>): String {
        val digests = eTags.flatMap { eTag -> eTag.trim('"').chunked(2).map { it.toInt(16).toByte() } }
        return "${hex(md5(digests.toByteArray()))}-${eTags.size}"
    }

    private fun md5(bytes: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(bytes)

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}

/** Attempt [tag]'s end with [outcome]. */
internal fun ended(tag: AttemptTag, outcome: AttemptOutcome, countable: Boolean = true) =
    TransferEvent.AttemptEnded(tag, outcome, countable)

/** An attempt S3 failed with [status] and [code], as the SDK throws S3's answer. */
internal fun failed(status: Int, code: String? = null) = AttemptOutcome.Failed(s3Failure(status, code))

/** Gives each of [events] at [at] seconds, on a pump, and returns the last one's actions. */
internal fun MultipartUploadMachine.give(vararg events: TransferEvent, at: Double = 0.0): List<TransferAction> =
    onPump {
        var actions = emptyList<TransferAction>()
        events.forEach { actions = transition(it, MultipartFixture.at(at)) }
        actions
    }

/** Resolves the key and creates the upload as `mpu-1`, whose write is then done: it wants a slot for part 1. */
internal fun MultipartUploadMachine.create(at: Double = 0.0): List<TransferAction> {
    give(TransferEvent.Start, TransferEvent.Resolved(MultipartFixture.KEY), at = at)
    answer(AttemptOutcome.Created(MultipartFixture.UPLOAD_ID), at = at)
    return give(TransferEvent.Saved(WriteReason.UPLOAD_ID), at = at)
}

/** Grants the slot it wants, which must be for [part]: that part's attempt runs. */
internal fun MultipartUploadMachine.startPart(part: Int, at: Double = 0.0): List<TransferAction> {
    val wanted = checkNotNull(want) { "The upload wants no slot." }
    check(wanted.part == part) { "The upload wants a slot for part ${wanted.part}, not $part." }
    return give(TransferEvent.SlotGranted(wanted), at = at)
}

/** The tag of part [part]'s attempt that runs or was stopped; a tag never begun if none. */
internal fun MultipartUploadMachine.partTag(part: Int): AttemptTag = when (val state = parts[part]?.state) {
    is PartState.Running -> state.tag
    is PartState.Stopping -> state.tag
    else -> MultipartFixture.tag(part, 99)
}

/** S3 takes part [part]'s attempt that runs or was stopped, with its ETag; with [hexETags], one as S3 gives. */
internal fun MultipartUploadMachine.upload(
    part: Int,
    at: Double = 0.0,
    hexETags: Boolean = false
): List<TransferAction> {
    val eTag = if (hexETags) MultipartFixture.hexETag(part) else MultipartFixture.eTag(part)
    return give(ended(partTag(part), AttemptOutcome.UploadPart(eTag)), at = at)
}

/** Sends every part to S3 in turn, so the upload is completing; with [hexETags], each with an ETag as S3 gives. */
internal fun MultipartUploadMachine.uploadEveryPart(at: Double = 0.0, hexETags: Boolean = false) {
    (1..parts.count).forEach { part ->
        startPart(part, at = at)
        upload(part, at = at, hexETags = hexETags)
    }
}

/** Answers its control request in flight with [outcome]. */
internal fun MultipartUploadMachine.answer(
    outcome: AttemptOutcome,
    at: Double = 0.0,
    countable: Boolean = true
): List<TransferAction> {
    val tag = checkNotNull(control) { "No control request is in flight." }
    return give(ended(tag, outcome, countable), at = at)
}

/**
 * Its phase's name: "uploading", "creating paused", "completing cancelled" (while the Complete sent before the cancel
 * runs), "completing after the cancel", "completing backoff cancelled", "confirming backoff paused", "confirming after
 * the cancel" (while a HeadObject sent after it runs), "aborting for the Create", "reattaching paused", "reconciling
 * backoff paused" …
 */
internal val MultipartUploadMachine.phaseName: String
    get() = when (val current = phase) {
        Phase.Idle -> "idle"
        is Phase.Resolving -> if (current.paused) "resolving paused" else "resolving"
        is Phase.Creating -> if (current.paused) "creating paused" else "creating"
        is Phase.CreatingBackoff -> "creating backoff"
        Phase.Uploading -> "uploading"
        Phase.Paused -> "paused"
        Phase.Checking -> "checking"
        is Phase.Completing -> when {
            current.sentAfterCancel -> "completing after the cancel"
            current.cancelRequested -> "completing cancelled"
            else -> "completing"
        }
        is Phase.CompletingBackoff ->
            if (current.cancelRequested) "completing backoff cancelled" else "completing backoff"
        is Phase.Relisting -> if (current.until == null) "relisting" else "relisting backoff"
        is Phase.Confirming -> if (current.sentAfterCancel) {
            "confirming after the cancel"
        } else {
            listOfNotNull(
                "confirming",
                "backoff".takeIf { current.until != null },
                "paused".takeIf { current.paused },
                "cancelled".takeIf { current.cancelRequested }
            ).joinToString(" ")
        }
        is Phase.Aborting -> if (current.awaitingCreate) "aborting for the Create" else "aborting"
        is Phase.Finished -> current.state.name.lowercase()
        is Phase.Reattaching -> if (current.paused) "reattaching paused" else "reattaching"
        is Phase.Reconciling -> listOfNotNull(
            "reconciling",
            "backoff".takeIf { current.until != null },
            "paused".takeIf { current.paused }
        ).joinToString(" ")
    }

/**
 * Each action as "resolve key", "inspect", "want 2.1" (part 2's attempt 1), "send 2.1", "create", "complete 1,2,3",
 * "list parts", "head object", "cancel 2.1", "stop 2.1", "persist waiting KEY_RESOLVED", "persist waiting UPLOAD_ID
 * confirmed", "persist part 2", "abort mpu-1", "finish completed" or "finish <stored error case>".
 */
internal fun describe(actions: List<TransferAction>): List<String> = actions.map { action ->
    when (action) {
        is TransferAction.ResolveKey -> "resolve key"
        is TransferAction.Inspect -> "inspect"
        is TransferAction.WantSlot -> "want ${action.tag.label}"
        is TransferAction.StartAttempt -> when (val request = action.request) {
            is AttemptRequest.UploadPart -> "send ${action.tag.label}"
            is AttemptRequest.Create -> "create"
            is AttemptRequest.Complete -> "complete " + request.request.parts.joinToString(",") { "${it.number}" }
            is AttemptRequest.ListParts -> "list parts"
            is AttemptRequest.Head -> "head object"
            is AttemptRequest.Put, is AttemptRequest.Get -> "start ${request.javaClass.simpleName}"
        }
        is TransferAction.CancelAttempt -> "cancel ${action.tag.label}"
        is TransferAction.StopAttempt -> "stop ${action.tag.label}"
        is TransferAction.Persist ->
            "persist ${action.record.status.storedName} ${action.reason}" + if (action.confirm) " confirmed" else ""
        is TransferAction.PersistPart -> "persist part ${action.part.number}"
        is TransferAction.AbortUpload -> "abort ${action.request.uploadId}"
        is TransferAction.Finish -> when (val outcome = action.outcome) {
            is Result.Success -> "finish completed"
            is Result.Failure -> "finish ${StoredError.of(outcome.error).case}"
        }
        else -> action.javaClass.simpleName
    }
}

private val AttemptTag.label: String
    get() = "$part.$attempt"

/** The records [actions] ask to write. */
internal fun records(actions: List<TransferAction>): List<TransferRecord> =
    actions.filterIsInstance<TransferAction.Persist>().map { it.record }

/** The item [actions] complete the upload with; null unless they complete it. */
internal fun completedItem(actions: List<TransferAction>): S3Item? = actions.filterIsInstance<TransferAction.Finish>()
    .firstNotNullOfOrNull { ((it.outcome as? Result.Success)?.data as? TransferValue.Upload)?.result?.item }

/** The error [actions] finish the upload with; null unless they fail it. */
internal fun finishedError(actions: List<TransferAction>): AmplifyS3Exception? =
    actions.filterIsInstance<TransferAction.Finish>().firstNotNullOfOrNull { (it.outcome as? Result.Failure)?.error }
