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

import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.policy.GateChange
import com.amplifyframework.storage.s3.client.internal.transport.CompleteOutcome
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/**
 * What a machine is told: every machine's events, so later machine PRs fill transitions, not this list (D69). Each
 * effect's result is one event; an attempt's events carry its tag.
 */
internal sealed interface TransferEvent {
    /** The transfer was submitted; a transfer rebuilt from its record is given [Bound] instead. */
    data object Start : TransferEvent

    /** The operation paused, resumed or cancelled it, in the order the app called them. */
    data class Command(val command: TransferCommand) : TransferEvent

    /** A rebuilt transfer took a client's context, whose settings it now runs with (§5.10). */
    data class Bound(val context: ServiceContext) : TransferEvent

    /** The path resolved to [key]. */
    data class Resolved(val key: String) : TransferEvent

    /** The path could not be resolved. */
    data class ResolveFailed(val error: AmplifyS3Exception) : TransferEvent

    /** The upload's source is a regular file the app can read, with this identity. */
    data class Inspected(val source: SourceIdentity) : TransferEvent

    /** The upload's source failed its checks, or could not be inspected. */
    data class InspectFailed(val error: AmplifyS3Exception) : TransferEvent

    /** The download's destination can take the file: its parent a writable directory, and it no directory (§4.7). */
    data object DestinationChecked : TransferEvent

    /** The download's destination can't take the file, or could not be checked; nothing was sent. */
    data class DestinationFailed(val error: AmplifyS3Exception) : TransferEvent

    /** The bytes a directory's volume can take now; null when they could not be read. */
    data class SpaceChecked(val availableBytes: Long?) : TransferEvent

    /** uploadData's bytes were staged in [file], which the transfer owns. */
    data class Staged(val file: File) : TransferEvent

    /** uploadData's bytes could not be staged; no file is left. */
    data class StageFailed(val error: AmplifyS3Exception) : TransferEvent

    /**
     * uploadData's bytes stay in memory, unstaged, as the coordinator doesn't hold the scope's lock, its store kept in
     * memory or out of reach, or the transfer isn't persisted (G9).
     */
    data object StageSkipped : TransferEvent

    /**
     * A data-request slot is attempt [tag]'s for this step: start it now, or the grant lapses (D45) and the slot is
     * offered to the transfer's next want. Unless the transfer finishes in this step, a lapse that leaves it no want, or
     * whose step asks for a slot again, stops the granting to every transfer until the coordinator's next input, as
     * Swift's per-upload grant does.
     */
    data class SlotGranted(val tag: AttemptTag) : TransferEvent

    /** A download attempt's response arrived, before its body: the first 2xx pins the ETag (§5.14). */
    data class AttemptStarted(val tag: AttemptTag, val response: ObjectResponse) : TransferEvent

    /** An attempt has moved [bytes] so far, counted as §5.6 says. */
    data class Progress(val tag: AttemptTag, val bytes: Long) : TransferEvent

    /**
     * An attempt ended. [countable] says whether a failure with no response, or a request timeout, may spend the
     * request's budget: never for an attempt the machine stopped or the coordinator cut short, and otherwise only for
     * one that ran wholly visible on a usable network, with neither epoch changed (G2). Any other failure with an S3
     * response counts by its class whatever it says.
     */
    data class AttemptEnded(val tag: AttemptTag, val outcome: AttemptOutcome, val countable: Boolean) : TransferEvent

    /**
     * The sink is durable for attempt [tag] up to [bytes], those asked, or fewer that a partial file something cut
     * still holds, or none, as [unopenable], for one there that the app may no longer open, its fsync the first to
     * open it (spike S13, 2b), which an empty object's 0 bytes couldn't tell apart from every byte; the record write
     * follows.
     */
    data class Checkpointed(val tag: AttemptTag, val bytes: Long, val unopenable: Boolean = false) : TransferEvent

    /** The partial file could not be made durable for attempt [tag]. */
    data class CheckpointFailed(val tag: AttemptTag, val error: AmplifyS3Exception) : TransferEvent

    /** The partial file, of [size] bytes, replaced the destination in one rename. */
    data class Moved(val size: Long) : TransferEvent

    /** The partial file could not be moved onto the destination. */
    data class MoveFailed(val error: AmplifyS3Exception) : TransferEvent

    /** The partial file [file] was deleted, or was already gone: its record may go now (§5.15). */
    data class PartialDeleted(val file: File) : TransferEvent

    /** The write it asked to confirm, for [reason], is done: saved, or failed, which leaves the transfer unsaved. */
    data class Saved(val reason: WriteReason) : TransferEvent

    /**
     * The run gate changed under the transfer's attempts in flight that its machine hasn't stopped, those a block cut
     * short included, as [change] says (§5.8): none of them runs wholly with the gate open and no epoch change any
     * more. An upload gives it to its watchdog, so a stall of such an attempt is an uncounted interruption, never a
     * failure, and a reopening re-arms a watchdog the closure held (§5.19, spike S6). A machine with no watchdog
     * ignores it.
     */
    data class GateChanged(val change: GateChange) : TransferEvent

    /** [TransferMachine.deadline] has passed. */
    data object Due : TransferEvent

    /** Startup cleanup ends a transfer loaded from the store with [error] (§5.18). */
    data class Fail(val error: AmplifyS3Exception) : TransferEvent
}

/** What one attempt came to. */
internal sealed interface AttemptOutcome {
    /** PutObject made the object. */
    data class Put(val result: PutOutcome) : AttemptOutcome

    /** UploadPart stored the part, with this ETag. */
    data class UploadPart(val eTag: String) : AttemptOutcome

    /** GetObject's body is in the sink. */
    data class Get(val result: GetOutcome) : AttemptOutcome

    /** CreateMultipartUpload made upload [uploadId]. */
    data class Created(val uploadId: String) : AttemptOutcome

    /** CompleteMultipartUpload made the object. */
    data class Completed(val result: CompleteOutcome) : AttemptOutcome

    /**
     * ListParts listed the parts S3 holds, in number order: every page to the last, or, should S3's paging repeat a
     * marker or run past 10,000 pages, the pages read until then.
     */
    data class PartsListed(val parts: List<ListedPart>) : AttemptOutcome

    /** HeadObject read the object. */
    data class Headed(val result: HeadOutcome) : AttemptOutcome

    /**
     * The request failed: [error] is the transport's, as thrown, for the retry policy to classify, except that a
     * `CancellationException` the coordinator didn't cause comes as a [ForeignCancellation]; a download sink that
     * couldn't be opened or cut before the request as an `AmplifyS3LocalFileException`, a local file's failure (§5.7
     * step 7), a partial name its folder refuses included; a partial file found before the request holding fewer than
     * the bytes kept as a [PartialFileShortened], and one there that the app may no longer open as a
     * [PartialFileUnopenable] (spike S13); downloadData's `OutOfMemoryError` while its sink has an array as the sink's
     * `AmplifyS3ValidationException` (gate S15); and an attempt the coordinator cut short as an [AttemptInterruption].
     * [providerFailure] is what the client's credentials provider threw in the attempt's last call of it, if that
     * failed, which the policy blames first (D6); never beside that `OutOfMemoryError`, the provider's included.
     */
    data class Failed(val error: Throwable, val providerFailure: Throwable? = null) : AttemptOutcome

    /** The machine stopped the attempt before it ended: not a failure, and never counted. */
    data object Interrupted : AttemptOutcome
}

/**
 * An attempt ended with a `CancellationException` the coordinator didn't cause, the transport's or a provider's own
 * ([cause]), or cancelled from outside with none. Not a `CancellationException` itself, so the retry policy counts it
 * as a transient failure (§5.5), or a credentials one when the credentials provider threw it (D6); never given to the
 * app.
 */
internal class ForeignCancellation(cause: CancellationException?) :
    Exception("The request was cancelled unexpectedly.", cause)

/**
 * An attempt the engine cut short, never counted, whatever its attempt's countability, and never given to the app
 * (§5.8, §5.19, spike S6): the coordinator's, once the default network has been blocked for 2 s without a break, or an
 * upload machine's, at a stall of an attempt the run gate changed under.
 */
internal class AttemptInterruption private constructor(
    message: String,
    /**
     * Whether the retry policy backs the request off, as an uncounted failure with no response, or starts it again at
     * once, its budget untouched: a stall's backs off; a block's doesn't, as the closed gate holds the next attempt
     * until it reopens.
     */
    val backsOff: Boolean
) : Exception(message) {
    companion object {
        /** The coordinator's, for an attempt in flight once the network has been blocked for 2 s. */
        fun blocked() = AttemptInterruption(
            "The network was blocked for 2 s, so the attempt was stopped.",
            backsOff = false
        )

        /** An upload machine's, for its attempt that stalled after the run gate changed under it. */
        fun stalled() = AttemptInterruption("The attempt stalled after the run gate changed under it.", backsOff = true)
    }
}
