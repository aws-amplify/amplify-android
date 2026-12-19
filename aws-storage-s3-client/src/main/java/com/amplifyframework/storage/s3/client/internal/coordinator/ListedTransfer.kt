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

import com.amplifyframework.storage.s3.client.S3BucketInfo
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import kotlin.time.Instant
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select

/**
 * A listTransfers call's two phases, once its input is sent: awaits [reply], or [stopped]'s end, which gives
 * [nothing], then [settle]s true as its last step, in the caller's own context, or false on any other path. A caller
 * cancelled meanwhile hands out nothing, though select returns a reply already complete without checking that.
 */
internal suspend fun <T> awaitAndSettle(
    reply: Deferred<T>,
    stopped: Job,
    nothing: T,
    settle: (taken: Boolean) -> Unit
): T {
    var settled = false
    try {
        val listed = select<T> {
            reply.onAwait { it }
            stopped.onJoin { nothing }
        }
        currentCoroutineContext().ensureActive()
        settle(true)
        settled = true
        return listed
    } finally {
        if (!settled) settle(false)
    }
}

/**
 * [record]'s transfer of [kind] in [bucket], as listTransfers lists it with [listed]'s operation: its key, its local
 * file, none for uploadData, and when it was submitted (Swift's `S3Transfer(_:kind:in:)`).
 */
internal fun listedTransfer(record: TransferRecord, kind: TransferKind, listed: S3Transfer.Kind, bucket: S3BucketInfo) =
    S3Transfer(
        kind = listed,
        path = record.key,
        bucket = bucket,
        localFile = when (kind) {
            TransferKind.UPLOAD_FILE, TransferKind.DOWNLOAD_FILE -> record.localPath
            TransferKind.UPLOAD_DATA -> null
        },
        createdAt = Instant.fromEpochMilliseconds(record.createdAtMs)
    )

/** One transfer of a list, with what orders it: its creation, then the order its coordinator took it in, then its ID. */
internal class ListedEntry(
    val transfer: S3Transfer,
    val createdAtMs: Long,
    val sequence: Long,
    val id: TransferId
) {
    companion object {
        /** D37's order: oldest first by creation, then sequence, then ID. */
        val ORDER: Comparator<ListedEntry> = compareBy({ it.createdAtMs }, { it.sequence }, { it.id.value })
    }
}
