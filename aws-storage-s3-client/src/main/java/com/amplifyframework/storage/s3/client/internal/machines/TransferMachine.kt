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
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.S3DownloadDataResult
import com.amplifyframework.storage.s3.client.S3DownloadResult
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import java.io.File

/**
 * One transfer's state machine: a mutable class confined to its coordinator's pump. [transition] is total: it answers
 * every event in every state, never throws, suspends or runs app code, and reads only its arguments, so no I/O, clock
 * or RNG. Its rules:
 * - it returns exactly one [TransferAction.Finish] in its life; from then on its state is terminal and it absorbs every
 *   event (T1, T2);
 * - a transfer that wrote a record writes its terminal one before its Finish, and after it only its terminal one
 *   again, as a multipart upload does as it finishes, with what it learned since the outcome was decided (T3);
 * - every attempt has a new [AttemptTag], and an event of any other attempt is stale (T5);
 * - [progress]'s bytes never decrease, across a resume, a restart or a rebuild (T9).
 */
internal interface TransferMachine {
    /** What the transfer's handle shows; terminal once it has returned [TransferAction.Finish]. */
    val progress: S3TransferProgress

    /**
     * When it next wants [TransferEvent.Due], in the clock's monotonic nanoseconds; null for never. The coordinator
     * reads it after each event; one left at or before the `Due` it was just given waits for its next event (§5.19).
     */
    val deadline: Long?

    /**
     * Whether uploadData's staging still wants its bytes: read on the pump after each step, and once it is false the
     * coordinator cancels the staging, which stops before its next step and deletes its file; a `Staged` that still
     * comes back, its last step done before the cancel landed, has its file deleted and reaches no machine.
     */
    val wantsStaging: Boolean
        get() = false

    /**
     * The file the client wrote for the transfer, deleted once its terminal record is acknowledged, whatever the
     * outcome; null for none.
     */
    val ownedFile: File?
        get() = null

    /**
     * Whether, rebuilt and waiting for a client's context, it wants one now: false while its bind would save and send
     * nothing, as one saved paused with no parts to check, which takes one only once a command needs it, as Swift's
     * takes one at its first effect that needs credentials (§5.10), or a download that is ending. Read only before its
     * bind.
     */
    val wantsContext: Boolean
        get() = true

    /**
     * Whether it still awaits the result of attempt [tag], which it stopped (T6); the coordinator forgets a stop the
     * machine took as ended, as a multipart upload takes one at its 30 s, so whatever that attempt reports is dropped.
     */
    fun awaitsStop(tag: AttemptTag): Boolean = true

    /** Applies [event]: changes the machine, and returns what the coordinator carries out, in order. */
    fun transition(event: TransferEvent, context: MachineContext): List<TransferAction>

    /**
     * WorkManager stopped the hold run that kept the process, which may be killed before the transfer's next write
     * (§5.9): what makes the work it holds durable now, by [transition]'s rules, which the coordinator carries out as
     * an event's actions. Nothing, unless a machine saves something then: a file download's checkpoint.
     */
    fun holdStopped(): List<TransferAction> = emptyList()

    /** A copy that shares no mutable state, for a what-if question. */
    fun deepCopy(): TransferMachine
}

/** What a machine works with besides its own state. */
internal class MachineContext(
    /** The clock's monotonic nanoseconds; for [TransferEvent.Due], when the wake woke. */
    val now: Long,
    /** Wall-clock milliseconds, to compare with a record's dates. */
    val wallNow: Long,
    /** How a failed attempt's request is retried, with the engine's jitter (§5.7). */
    val retry: RetryPolicy
)

/**
 * One attempt of one request, which its effect, its progress and its result carry: [part] is 0 for a transfer's own
 * requests, its single-part upload, its download and its multipart control requests, and the part number from 1 for a
 * part; [attempt] grows with every attempt of the transfer's part, so no two attempts of a process share a tag.
 */
internal data class AttemptTag(val transfer: TransferId, val part: Int, val attempt: Int)

/** A transfer's one result. */
internal typealias TransferOutcome = Result<TransferValue, AmplifyS3Exception>

/** What a transfer API's operation returns, for each kind of transfer. */
internal sealed interface TransferValue {
    /** uploadFile and uploadData. */
    data class Upload(val result: S3UploadResult) : TransferValue

    /** downloadFile. */
    data class Download(val result: S3DownloadResult) : TransferValue

    /** downloadData. */
    data class Data(val result: S3DownloadDataResult) : TransferValue
}

/**
 * An upload source's identity, from `Os.stat` (D47): a change between attempts, or across a relaunch, is a change to
 * the file. Times are in nanoseconds since the epoch.
 */
internal data class SourceIdentity(
    val size: Long,
    val mtimeNs: Long,
    val ctimeNs: Long,
    val inode: Long,
    val device: Long,
    val mode: Int
)
