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

import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.store.PartRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferKind.DOWNLOAD_FILE
import com.amplifyframework.storage.s3.client.internal.store.TransferKind.UPLOAD_DATA
import com.amplifyframework.storage.s3.client.internal.store.TransferKind.UPLOAD_FILE
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord

/**
 * Why a machine writes its record: §5.11's write policy, fixed for every kind, so what dates a record is the same in
 * every machine. Nothing else writes: a retry doesn't. A part's ETag is a part write, not a record write.
 */
internal enum class WriteReason(private val kinds: Set<TransferKind>) {
    /** The first write, once the key resolves: from here the transfer is listable. */
    KEY_RESOLVED(setOf(UPLOAD_FILE, UPLOAD_DATA, DOWNLOAD_FILE)),

    /** A pause. */
    PAUSED(setOf(UPLOAD_FILE, UPLOAD_DATA, DOWNLOAD_FILE)),

    /** A resume. */
    RESUMED(setOf(UPLOAD_FILE, UPLOAD_DATA, DOWNLOAD_FILE)),

    /** The restart of a transfer rebuilt from its record. */
    RESTARTED(setOf(UPLOAD_FILE, UPLOAD_DATA, DOWNLOAD_FILE)),

    /** A multipart upload's upload ID; its parts start only once this write is acknowledged (§5.22). */
    UPLOAD_ID(setOf(UPLOAD_FILE, UPLOAD_DATA)),

    /** A checkpoint's bytes, pin and total, after the fsync: at most once per 8 MiB, at a pause and a hold detach. */
    CHECKPOINT(setOf(DOWNLOAD_FILE)),

    /** The 412 restart: `restarted` set, no bytes, no pin. */
    OBJECT_CHANGED(setOf(DOWNLOAD_FILE)),

    /** The start of the move, after the last checkpoint's fsync, so a crash mid-rename is repaired (§5.22). */
    MOVING(setOf(DOWNLOAD_FILE)),

    /** The terminal state, with the result's fields or the error. */
    TERMINAL(setOf(UPLOAD_FILE, UPLOAD_DATA, DOWNLOAD_FILE));

    /** Whether a transfer of [kind] writes for this reason. */
    fun allows(kind: TransferKind): Boolean = kind in kinds
}

/**
 * The rules a machine's writes must keep, checked before the coordinator enqueues one: a write that breaks one is the
 * machine's bug, which fails its transfer. Texts name the transfer ID, never a key or a path.
 */
internal object WritePolicy {
    /**
     * Checks [record], written for [reason] by transfer [id] of [kind]; [written] says whether the transfer has a
     * record, and [finished] whether its last write was the terminal one, which only a terminal write may follow, as a
     * multipart upload's does at its finish, with what it learned since the outcome was decided.
     *
     * @throws IllegalStateException for a write the policy doesn't allow.
     */
    fun checkRecord(
        id: TransferId,
        kind: TransferKind,
        record: TransferRecord,
        reason: WriteReason,
        written: Boolean,
        finished: Boolean
    ) {
        val name = "Transfer ${id.value}"
        check(record.id == id) { "$name wrote another transfer's record." }
        check(record.kind == kind) { "$name wrote a record of another kind." }
        check(reason.allows(kind)) { "$name, of kind ${kind.storedName}, wrote for $reason." }
        check((reason == WriteReason.TERMINAL) == record.isTerminal) {
            "$name wrote its record as ${record.status.storedName} for $reason."
        }
        check(!finished || reason == WriteReason.TERMINAL) { "$name wrote after its terminal record." }
        check(written || reason == WriteReason.KEY_RESOLVED || reason == WriteReason.TERMINAL) {
            "$name wrote for $reason before the write that follows its key."
        }
        check(!written || reason != WriteReason.KEY_RESOLVED) { "$name wrote for KEY_RESOLVED twice." }
    }

    /**
     * Checks [part], written by transfer [id] of [kind]; [uploadId] is its last record's upload ID, and [finished]
     * whether its last write was the terminal one.
     *
     * @throws IllegalStateException for a part write the policy doesn't allow.
     */
    fun checkPart(id: TransferId, kind: TransferKind, part: PartRecord, uploadId: String?, finished: Boolean) {
        val name = "Transfer ${id.value}"
        check(part.transferId == id) { "$name wrote another transfer's part." }
        check(kind == UPLOAD_FILE || kind == UPLOAD_DATA) { "$name, of kind ${kind.storedName}, wrote a part." }
        check(uploadId != null) { "$name wrote a part before its upload ID's record." }
        check(!finished) { "$name wrote a part after its terminal record." }
    }
}
