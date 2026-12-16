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
package com.amplifyframework.storage.s3.client.internal.store

import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.internal.TransferId
import java.io.File

/** A transfer's kind as stored: a [TransferKind], or the text of a kind this version doesn't know. */
internal sealed interface StoredKind {
    /** The text the store writes; a kind's never changes. */
    val storedName: String

    /** A kind this version doesn't know: its record loads, and can't be rebuilt. */
    data class Unknown(override val storedName: String) : StoredKind

    companion object {
        /** The kind [text] names. */
        fun of(text: String): StoredKind = TransferKind.entries.firstOrNull { it.storedName == text } ?: Unknown(text)
    }
}

/** The API a persisted transfer came from; `downloadData` is never persisted. */
internal enum class TransferKind(override val storedName: String) : StoredKind {
    UPLOAD_FILE("upload_file"),
    UPLOAD_DATA("upload_data"),
    DOWNLOAD_FILE("download_file")
}

/** A transfer's status as stored: a [TransferStatus], or the text of one this version doesn't know. */
internal sealed interface StoredStatus {
    /** The text the store writes; a status's never changes. */
    val storedName: String

    /** A status this version doesn't know: its record loads, unsettled, and can't be rebuilt. */
    data class Unknown(override val storedName: String) : StoredStatus

    companion object {
        /** The status [text] names. */
        fun of(text: String): StoredStatus =
            TransferStatus.entries.firstOrNull { it.storedName == text } ?: Unknown(text)
    }
}

/** Where a persisted transfer is; [MOVING] is a download renaming its partial file onto its destination. */
internal enum class TransferStatus(override val storedName: String) : StoredStatus {
    WAITING("waiting"),
    IN_PROGRESS("in_progress"),
    MOVING("moving"),
    PAUSED("paused"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled");

    /** Completed, failed or cancelled. */
    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

/** Server-side encryption as stored, with S3's name of its [algorithm]. */
internal data class StoredSse(val algorithm: String, val kmsKeyId: String?) {
    /** The option this is; null for an algorithm this version doesn't know, or a key with SSE-S3. */
    fun toOption(): S3ServerSideEncryption? = when (algorithm) {
        S3ServerSideEncryption.AES256.algorithm -> S3ServerSideEncryption.AES256.takeIf { kmsKeyId == null }
        S3ServerSideEncryption.AWS_KMS.algorithm ->
            kmsKeyId?.let { S3ServerSideEncryption.awsKms(it) } ?: S3ServerSideEncryption.AWS_KMS
        else -> null
    }

    companion object {
        /** [option] as stored. */
        fun of(option: S3ServerSideEncryption) = StoredSse(option.algorithm, option.keyId)
    }
}

/**
 * What the store keeps of one transfer: its request, how far it got, and its outcome. Each field says which kinds use
 * it; the others leave it empty. Dates are wall-clock milliseconds since the epoch.
 */
internal data class TransferRecord(
    val id: TransferId,
    /** The transfer's write count: each write of it, its parts' included, takes the next; older ones are ignored. */
    val revision: Long,
    /** Submission order in the process that created it, after [createdAtMs], for the load order. */
    val sequence: Long,
    val kind: StoredKind,
    val status: StoredStatus,
    /** The resolved object key, which may hold any character S3 allows, NUL included. */
    val key: String,
    val createdAtMs: Long,
    /** When the record was last written; part writes and download checkpoints date it too. */
    val updatedAtMs: Long,
    /** Whether a `result()` call or `listTransfers` handed out the terminal result. */
    val delivered: Boolean = false,
    /** Uploads: the `Content-Type` to send. */
    val contentType: String? = null,
    /** Uploads: the metadata to send. */
    val metadata: Map<String, String> = emptyMap(),
    /** Uploads: the server-side encryption to ask for; null for the bucket's default. */
    val sse: StoredSse? = null,
    /** Whether data requests go through S3 Transfer Acceleration's endpoint. */
    val accelerate: Boolean = false,
    /** Uploads: the upload's own stall timeout, kept in whole milliseconds, rounded up; null inherits the client's. */
    val stallTimeout: S3StallTimeout? = null,
    /** Uploads: the source file; downloads: the destination. Absolute. */
    val localPath: File? = null,
    /** File downloads: the partial file's name, beside [localPath]. */
    val partialName: String? = null,
    /** `uploadData`: the staged file's name in the scope's staging directory. */
    val stagedName: String? = null,
    /** Uploads: the source's size when the transfer was created; this and the next four identify the file. */
    val sourceSize: Long? = null,
    /** Uploads: the source's modification time, in nanoseconds since the epoch. */
    val sourceMtimeNs: Long? = null,
    /** Uploads: the source's status-change time, in nanoseconds since the epoch. */
    val sourceCtimeNs: Long? = null,
    /** Uploads: the source's inode number. */
    val sourceInode: Long? = null,
    /** Uploads: the device the source is on. */
    val sourceDevice: Long? = null,
    /** Downloads: the bytes asked for. */
    val range: S3ByteRange? = null,
    /** File downloads: the ETag the first response pinned, which every later attempt must match. */
    val pinnedETag: String? = null,
    /** File downloads: whether the object changed and the download started over once (the 412 restart). */
    val restarted: Boolean = false,
    /** File downloads: the bytes of the partial file synced to disk, where a rebuilt download resumes. */
    val bytesTransferred: Long = 0,
    /** The transfer's total bytes, once known. */
    val totalBytes: Long? = null,
    /** Multipart uploads: S3's upload ID; a failed or cancelled upload keeps it until its abort clears. */
    val uploadId: String? = null,
    /** Multipart uploads: the part size. */
    val partSize: Long? = null,
    /** A completed transfer's object, for its result's item: the ETag, as S3 sends it. */
    val resultETag: String? = null,
    /** The object's version ID, in a versioned bucket. */
    val resultVersionId: String? = null,
    /** The object's `Last-Modified`. */
    val resultLastModifiedMs: Long? = null,
    /** The object's size; for a ranged download, the whole object's. */
    val resultSize: Long? = null,
    /** The object's content type. */
    val resultContentType: String? = null,
    /** The object's metadata; null when not known. */
    val resultMetadata: Map<String, String>? = null,
    /** The error a failed or cancelled transfer ended with. */
    val lastError: StoredError? = null,
    /** Null in the beta; a later option sets it, and binding a rebuilt transfer must match it. */
    val clientTag: String? = null
) {
    /** Whether the status is terminal; an unknown status isn't. */
    val isTerminal: Boolean
        get() = (status as? TransferStatus)?.isTerminal == true

    /** Whether a failed or cancelled multipart upload still has to be aborted. */
    val owesAbort: Boolean
        get() = (status == TransferStatus.FAILED || status == TransferStatus.CANCELLED) && uploadId != null

    /** Whether nothing is left to do or report: terminal, delivered and owing no abort, so `load` skips it. */
    val isSettled: Boolean
        get() = isTerminal && delivered && !owesAbort
}

/** One uploaded part of a multipart upload: its number from 1, its size, S3's ETag and when it was written. */
internal data class PartRecord(
    val transferId: TransferId,
    val number: Int,
    val size: Long,
    val eTag: String,
    val updatedAtMs: Long
)

/** A record as the store loads it, with its parts in part-number order. */
internal data class StoredTransfer(val record: TransferRecord, val parts: List<PartRecord>)
