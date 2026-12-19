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
package com.amplifyframework.storage.s3.client.internal.coordinator

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3DownloadResult
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.DownloadErrors
import com.amplifyframework.storage.s3.client.internal.machines.DownloadMachine
import com.amplifyframework.storage.s3.client.internal.machines.MultipartUploadMachine
import com.amplifyframework.storage.s3.client.internal.machines.PartSource
import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.machines.TransferOutcome
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.machines.UploadMachine
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.StoredKind
import com.amplifyframework.storage.s3.client.internal.store.StoredTransfer
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.PartialFileSink
import com.amplifyframework.storage.s3.client.internal.transport.storedIdentity
import java.io.File
import kotlin.time.Instant

/**
 * How far reattach has come (§5.17): once per store epoch, a load whose records are rebuilt, kept for listTransfers
 * or failed as they are applied.
 */
internal sealed interface Reattach {
    data object Idle : Reattach

    data class Loading(val epoch: Int) : Reattach

    /** Load [epoch] read the records of [loaded], which reattach rebuilt, kept or failed, or left to cleanup. */
    data class Done(val epoch: Int, val loaded: List<TransferId>) : Reattach

    /**
     * The store keeps its records in memory for its life, none of earlier launches: no staging or sweep, and no hold
     * where another process holds the lock (G9).
     */
    data class Refused(val reason: MemoryOnlyReason) : Reattach

    /**
     * The store could not be opened or read, as its own [error] says; the next need asks again, sparing the transfers
     * taken in until then.
     */
    data class OutOfReach(val error: AmplifyS3TransferException) : Reattach
}

/**
 * A finished transfer no handle got, which listTransfers hands out once, with a new operation holding its result: one
 * an earlier launch saved finished, or one reattach failed. [record] is its latest record, [outcome] the result it
 * holds, an error with no cause, [final] its last snapshot, and [sequence] its place in the coordinator's order. Its
 * kind is one this version knows, as no list could show another.
 */
internal class UndeliveredTransfer(
    val record: TransferRecord,
    val outcome: TransferOutcome,
    val final: S3TransferProgress,
    val sequence: Long
) {
    val id: TransferId
        get() = record.id

    /** The listTransfers call it is offered to, until that call settles (§5.17); null for none. Its coordinator's. */
    var offeredTo: Long? = null

    companion object {
        /**
         * The finished [record] an earlier launch saved, which no handle got, with the result it holds; null for one
         * that holds none, as a completed download without its local file, or one of a kind this version doesn't know,
         * which no list shows, as Swift's store drops such a row at its read.
         */
        fun loaded(record: TransferRecord, sequence: Long): UndeliveredTransfer? {
            val outcome = record.restoredOutcome() ?: return null
            return UndeliveredTransfer(record, outcome, record.finalProgress, sequence)
        }
    }
}

/**
 * The result a finished record holds: the object as the upload made it or the download got it, or the error it ended
 * with, its case, texts, status and code kept, not its cause (§5.17); null for one that isn't finished, a completed
 * download without its local file, or one of a kind this version doesn't know, which no list shows, as Swift's store
 * drops such a row at its read.
 */
internal fun TransferRecord.restoredOutcome(): TransferOutcome? {
    val known = kind as? TransferKind ?: return null
    return when (status) {
        TransferStatus.COMPLETED -> completedValue(known)?.let { Result.Success(it) }
        TransferStatus.FAILED -> Result.Failure(lastError?.toException() ?: ReattachErrors.failedInEarlierLaunch())
        TransferStatus.CANCELLED -> Result.Failure(lastError?.toException() ?: ReattachErrors.cancelled(known))
        else -> null
    }
}

/**
 * A finished record's last snapshot: every byte of a completed one, the record's total, and none of one that failed or
 * was cancelled, whose bytes are gone, as in Swift.
 */
internal val TransferRecord.finalProgress: S3TransferProgress
    get() {
        val total = totalBytes
        val state = when (status) {
            TransferStatus.COMPLETED -> S3TransferState.COMPLETED
            TransferStatus.CANCELLED -> S3TransferState.CANCELLED
            else -> S3TransferState.FAILED
        }
        val transferred = if (state == S3TransferState.COMPLETED) total ?: 0 else 0
        return S3TransferProgress(transferred, total, state)
    }

// A completed record's value, of [kind]: the item its result fields describe, with a download's local file.
private fun TransferRecord.completedValue(kind: TransferKind): TransferValue? {
    val item = S3Item(
        path = key,
        size = resultSize,
        lastModified = resultLastModifiedMs?.let { Instant.fromEpochMilliseconds(it) },
        eTag = resultETag,
        contentType = resultContentType,
        metadata = resultMetadata.orEmpty(),
        versionId = resultVersionId
    )
    return when (kind) {
        TransferKind.UPLOAD_FILE, TransferKind.UPLOAD_DATA -> TransferValue.Upload(S3UploadResult(item))
        TransferKind.DOWNLOAD_FILE -> localPath?.let { TransferValue.Download(S3DownloadResult(item, it)) }
    }
}

/**
 * The machine that goes on with [stored]'s unfinished transfer in [scope]'s bucket, an upload's file checked by
 * [sameFile], the engine inspector's identity rule (D47), uploadData's the staged copy its record names in
 * [stagingDirectory], and a download's partial file written through the sink [partials] makes; null for a record no
 * machine can go on from, which reattach fails (§5.17 step 3). A part size or an upload ID makes a multipart upload's.
 */
internal fun rebuiltMachine(
    stored: StoredTransfer,
    scope: ScopeKey,
    stagingDirectory: File?,
    sameFile: (stored: SourceIdentity, now: SourceIdentity, file: File) -> Boolean,
    partials: (File) -> PartialFileSink
): TransferMachine? {
    val record = stored.record
    val multipart = record.partSize != null || record.uploadId != null
    return when (record.kind as? TransferKind) {
        TransferKind.DOWNLOAD_FILE -> DownloadMachine.rebuilt(record, scope, partials)
        TransferKind.UPLOAD_FILE -> if (multipart) {
            record.localPath?.takeIf { it.isAbsolute }?.let { rebuiltMultipart(stored, scope, it, sameFile) }
        } else {
            UploadMachine.rebuilt(record, scope, sameFile)
        }
        TransferKind.UPLOAD_DATA -> record.stagedCopy(stagingDirectory)?.let { copy ->
            if (multipart) {
                rebuiltMultipart(stored, scope, copy, sameFile)
            } else {
                UploadMachine.rebuilt(record, scope, sameFile, copy)
            }
        }
        null -> null
    }
}

/** The staged copy an uploadData's record names in the scope's [stagingDirectory]; null for any other, or none. */
internal fun TransferRecord.stagedCopy(stagingDirectory: File?): File? {
    if (kind != TransferKind.UPLOAD_DATA) return null
    val name = stagedName ?: return null
    return stagingDirectory?.let { File(it, name) }
}

// The multipart upload of [file], checked by [sameFile] against its record's identity (D47); null without all of it.
private fun rebuiltMultipart(
    stored: StoredTransfer,
    scope: ScopeKey,
    file: File,
    sameFile: (stored: SourceIdentity, now: SourceIdentity, file: File) -> Boolean
): MultipartUploadMachine? {
    val record = stored.record
    val identity = storedIdentity(
        size = record.sourceSize ?: return null,
        mtimeNs = record.sourceMtimeNs ?: return null,
        ctimeNs = record.sourceCtimeNs ?: return null,
        inode = record.sourceInode ?: return null,
        device = record.sourceDevice ?: return null
    )
    return MultipartUploadMachine.rebuilt(stored, scope, PartSource.OfFile(file, identity, sameFile))
}

/** The errors reattach ends a saved transfer with; none names a key or a path. */
internal object ReattachErrors {
    /**
     * An unfinished [record] no machine can go on from, which reattach stops; with an upload ID, its multipart upload
     * is to be aborted, which startup cleanup does (§5.17, §5.18). Swift's texts; a kind this version doesn't know is
     * a "transfer".
     */
    fun cannotResume(record: TransferRecord): AmplifyS3TransferException {
        if (record.uploadId != null) {
            return AmplifyS3TransferException(
                "The upload saved in the transfer store could not be resumed, so it was stopped, and its multipart " +
                    "upload is to be aborted.",
                "Start the upload again."
            )
        }
        val noun = noun(record.kind)
        return AmplifyS3TransferException(
            "The $noun saved in the transfer store could not be resumed, so it was stopped.",
            "Start the $noun again."
        )
    }

    /** A failed record that kept no error, which this version never writes. */
    fun failedInEarlierLaunch(): AmplifyS3Exception = AmplifyS3UnknownException(
        "The transfer failed in an earlier launch of the app.",
        "Start the transfer again."
    )

    /** A cancelled record of [kind] that kept no error: its machine's cancel. */
    fun cancelled(kind: TransferKind): AmplifyS3CancelledException = when (kind) {
        TransferKind.DOWNLOAD_FILE -> DownloadErrors.cancelled()
        TransferKind.UPLOAD_FILE, TransferKind.UPLOAD_DATA -> UploadMachine.cancelled()
    }

    private fun noun(kind: StoredKind): String = when (kind as? TransferKind) {
        TransferKind.DOWNLOAD_FILE -> "download"
        TransferKind.UPLOAD_FILE, TransferKind.UPLOAD_DATA -> "upload"
        null -> "transfer"
    }
}
