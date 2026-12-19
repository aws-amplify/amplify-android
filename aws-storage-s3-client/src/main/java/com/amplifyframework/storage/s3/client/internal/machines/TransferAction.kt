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

import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.internal.coordinator.WriteReason
import com.amplifyframework.storage.s3.client.internal.store.PartRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompleteRequest
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.DownloadSink
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListPartsRequest
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import java.io.File

/**
 * What a machine asks of its coordinator: every machine's actions (D69). Each effect action is answered by one
 * [TransferEvent]; the others are the coordinator's own work.
 */
internal sealed interface TransferAction {
    /** Resolves [path] with the identity ID provider of the transfer's client; [TransferEvent.Resolved] follows. */
    data class ResolveKey(val path: S3Path) : TransferAction

    /** Checks and identifies an upload's source with `Os.stat`, refusing a non-regular file before any open (D47). */
    data class Inspect(val file: File) : TransferAction

    /**
     * Checks a download's [destination] before any request: its parent an existing, writable directory, and it no
     * directory (§4.7, §5.15); [TransferEvent.DestinationChecked] or [TransferEvent.DestinationFailed] follows.
     */
    data class CheckDestination(val destination: File) : TransferAction

    /** Reads how many bytes [directory]'s volume can take; [TransferEvent.SpaceChecked] follows. */
    data class CheckFreeSpace(val directory: File) : TransferAction

    /**
     * Stages uploadData's [source] in the scope's staging directory, 8 MiB a step while it is wanted, on the scope's
     * lock holder only; [TransferEvent.Staged] or [TransferEvent.StageFailed] follows, or, on a coordinator that keeps
     * its records in memory or for a transfer that isn't persisted, [TransferEvent.StageSkipped] (G9).
     */
    class Stage(val source: StagingSource) : TransferAction {
        override fun toString(): String = "Stage($source)"
    }

    /**
     * Asks for a data-request slot for attempt [tag]; [TransferEvent.SlotGranted] follows at a settle with a slot free,
     * the run gate open and the transfer first in line, unless a lapse has stopped that settle's granting (D45, G1). A
     * cancel or a stop of [tag] before then gives the want up, and nothing reports for it; cancel a want no longer
     * needed, whose grant would only lapse, and stop the granting until the next input if it were the transfer's last.
     */
    data class WantSlot(val tag: AttemptTag) : TransferAction

    /**
     * Sends [request] as attempt [tag]; [TransferEvent.AttemptEnded] follows, after any progress. A data request starts
     * only in the step its slot's grant is given, else the grant lapses and the start is the machine's bug; a control
     * request starts at once, or once the run gate opens (G1).
     */
    data class StartAttempt(val tag: AttemptTag, val request: AttemptRequest) : TransferAction

    /** Cancels attempt [tag], or its wait for a slot or the gate; whatever it then reports is stale, and dropped (T5). */
    data class CancelAttempt(val tag: AttemptTag) : TransferAction

    /**
     * Cancels attempt [tag], whose result still follows, a 2xx that had already returned included (T6, T7); a control
     * request still waiting for the gate ends interrupted, never sent. A [tag] that only wants its slot never started:
     * its want is given up and nothing reports for it, as with [CancelAttempt].
     */
    data class StopAttempt(val tag: AttemptTag) : TransferAction

    /**
     * Makes [sink] durable up to [bytes] for attempt [tag], a partial file's fsync, or a downloadData's array cut to its
     * data; [TransferEvent.Checkpointed] follows, with the bytes the sink holds of those, or with none, as unopenable,
     * for a partial file there that the app may no longer open.
     */
    data class Checkpoint(val tag: AttemptTag, val sink: DownloadSink, val bytes: Long) : TransferAction

    /** Renames [partial] onto [destination], in one directory; [TransferEvent.Moved] follows. */
    data class Move(val partial: File, val destination: File) : TransferAction

    /** Deletes the partial [file]; [TransferEvent.PartialDeleted] follows, before the record may go. */
    data class DeletePartial(val file: File) : TransferAction

    /**
     * Writes [record] for [reason], unless the transfer isn't persisted; the coordinator sets revision and dates. With
     * [confirm], [TransferEvent.Saved] follows once the writer has the write done, saved or not, as a multipart upload
     * needs before its parts start (§5.22).
     */
    data class Persist(val record: TransferRecord, val reason: WriteReason, val confirm: Boolean = false) :
        TransferAction

    /** Writes the ETag of a part S3 holds, unless the transfer isn't persisted; it dates the transfer. */
    data class PersistPart(val part: PartRecord) : TransferAction

    /** Ends the transfer; its handle gets [outcome] once the transfer's last write is acknowledged (T3). */
    data class Finish(val outcome: TransferOutcome) : TransferAction

    /** Aborts a multipart upload, at most one abort per upload ID at a time (T4); it may outlive the transfer. */
    data class AbortUpload(val request: AbortRequest) : TransferAction
}

/** The request an attempt sends: Put, UploadPart and Get are data requests, which hold a slot (D45). */
internal sealed interface AttemptRequest {
    /** Whether it moves an object's bytes, so it needs a data-request slot. */
    val isDataRequest: Boolean
        get() = false

    /** The bytes it can move, which its progress is clamped to; null when unknown. */
    val payload: Long?
        get() = null

    /** A single-part upload of [body]. */
    data class Put(val request: PutRequest, val body: UploadBody) : AttemptRequest {
        override val isDataRequest: Boolean
            get() = true

        override val payload: Long
            get() = body.length
    }

    /** One part of a multipart upload. */
    data class UploadPart(val request: PartRequest, val body: UploadBody) : AttemptRequest {
        override val isDataRequest: Boolean
            get() = true

        override val payload: Long
            get() = body.length
    }

    /**
     * A download attempt into [sink], which holds [from] bytes already: the attempt checks that it still holds them,
     * opens it, making a partial file that isn't there, and cuts it to them first, and its body's bytes go on from
     * there (§5.13, §5.15, spike S13). [expected] is the bytes it asks for, when known; [wholeObject] says the transfer
     * asks for no range, so a 200 to a resumed request starts the body again at 0, where a ranged transfer restarts
     * (§5.14); [limit] is the most bytes a resumed range holds, when known, so a body that would run past it goes
     * nowhere.
     */
    data class Get(
        val request: GetRequest,
        val sink: DownloadSink,
        val from: Long,
        val expected: Long?,
        val wholeObject: Boolean,
        val limit: Long? = null
    ) : AttemptRequest {
        override val isDataRequest: Boolean
            get() = true

        override val payload: Long?
            get() = expected
    }

    /** CreateMultipartUpload. */
    data class Create(val request: CreateRequest) : AttemptRequest

    /** CompleteMultipartUpload. */
    data class Complete(val request: CompleteRequest) : AttemptRequest

    /** Every page of ListParts. */
    data class ListParts(val request: ListPartsRequest) : AttemptRequest

    /** HeadObject. */
    data class Head(val request: HeadRequest) : AttemptRequest
}
