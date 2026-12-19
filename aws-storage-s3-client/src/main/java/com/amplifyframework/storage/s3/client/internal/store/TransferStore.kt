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

import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause

/** How an open store keeps its records. */
internal sealed interface StoreMode {
    /** In the scope's file, which this process holds locked: the records outlive it. */
    data object Persistent : StoreMode

    /** In memory, for the store's life, because of [reason]; the file is left as it is. */
    data class MemoryOnly(val reason: MemoryOnlyReason) : StoreMode
}

/** Why a store keeps its records in memory for its life. */
internal enum class MemoryOnlyReason {
    /** Another process holds the scope's lock: its transfers are that process's. */
    LOCK_HELD_ELSEWHERE,

    /** Another store in this JVM holds the lock, as a second test runtime's does. */
    HELD_IN_THIS_JVM,

    /** Code other than the stores locks the lock file in this process. */
    LOCKED_BY_OTHER_CODE,

    /** A newer version of the client wrote the file. */
    NEWER_VERSION,

    /** The file's `meta` row names another bucket or region. */
    OTHER_SCOPE
}

/**
 * One scope's transfer records: a write is taken only above the newest revision held for its transfer, a tombstone's
 * included, so callers keep each transfer's writes in order. Calls may come from any thread, and each runs to its end
 * once made, its caller cancelled or not; failures are [AmplifyS3TransferException], whose texts name no key or path.
 */
internal interface TransferStore {
    /**
     * Opens the store unless it is open, and says how it keeps its records; every other call opens it first. Throws
     * while the store is out of reach, which is retried 30 s after a failed open, or after a locked user's unlock, and
     * once it is closed.
     */
    suspend fun open(): StoreMode

    /**
     * What a launch still has work for or a result to report, oldest first by creation date, sequence and the ID's
     * UTF-8, each with its parts in number order: records not terminal, terminal ones not delivered, and failed or
     * cancelled ones with an upload ID to abort.
     */
    suspend fun load(): List<StoredTransfer>

    /**
     * Writes [record] unless the store holds it, or its tombstone, at the same or a newer revision; a record with
     * another upload ID drops the stored parts. Returns whether it was written.
     */
    suspend fun upsert(record: TransferRecord): Boolean

    /**
     * Writes [part] as revision [revision] of its transfer, which takes that revision and the part's date. Ignored
     * unless the transfer is stored, at an older revision. Returns whether it was written.
     */
    suspend fun upsertPart(part: PartRecord, revision: Long): Boolean

    /**
     * Deletes the transfer and its parts, leaving a tombstone at the revision after the newest the store held for it,
     * or 1 for one it never held; returns that revision.
     */
    suspend fun delete(id: TransferId): Long

    /** Deletes each of [ids] as [delete] does, in one transaction where the store has them; returns their revisions. */
    suspend fun deleteAll(ids: List<TransferId>): List<Long> = ids.map { delete(it) }

    /** Closes the store and lets go of its file; every later call throws. Calling it again does nothing. */
    suspend fun close()
}

/** The errors a transfer store throws; none names a key, a path or SQLite's message. */
internal object TransferStoreFailure {
    const val NOT_SAVED =
        "Transfers for this bucket still run, but are not saved, so they won't resume after the app restarts."

    fun userLocked() = AmplifyS3TransferException(
        "The transfer store can't be opened before the device is first unlocked.",
        NOT_SAVED
    )

    fun directory(cause: Throwable?) = failure("The transfer store's directory could not be created.", NOT_SAVED, cause)

    fun lock(cause: Throwable) =
        failure("The transfer store's lock file could not be opened or locked.", NOT_SAVED, cause)

    fun damaged(cause: Throwable) = failure(
        "The transfer store's file is damaged, and could not be set aside.",
        NOT_SAVED,
        cause
    )

    fun open(cause: Throwable) = failure("The transfer store could not be opened.", NOT_SAVED, cause)

    fun closed() = AmplifyS3TransferException(
        "The transfer store is closed.",
        "The transfer continues, but is not saved, so it won't resume after the app restarts."
    )

    fun read(cause: Throwable) = failure(
        "The transfer store's records could not be read.",
        "Transfers from earlier launches can't be resumed; new ones still run.",
        cause
    )

    fun save(cause: Throwable) = failure(
        "The transfer store could not save the transfer.",
        "The transfer continues, but won't resume after the app restarts.",
        cause
    )

    fun delete(cause: Throwable) = failure(
        "The transfer store could not delete the transfer.",
        "Its record stays in the store; the transfer itself is not affected.",
        cause
    )

    // A foreign throwable is kept only as a redacted record: an I/O error's message can name a path.
    private fun failure(message: String, suggestion: String, cause: Throwable?) =
        AmplifyS3TransferException(message, suggestion, cause?.let(::RedactedCause))
}
