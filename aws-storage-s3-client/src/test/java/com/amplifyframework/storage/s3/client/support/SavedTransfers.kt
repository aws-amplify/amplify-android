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

import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.machines.DownloadDestination
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import java.io.File
import java.lang.ref.WeakReference

/** [count] whole days in milliseconds, as the 7-day rules count them. */
internal fun days(count: Int): Long = count * 86_400_000L

/** 24 h in the clock's nanoseconds: startup cleanup's re-run interval. */
internal const val DAY_NANOS = 86_400_000_000_000L

/**
 * A record an earlier launch saved of transfer [id] at [revision]: last written [ageMs] before the engine's wall clock
 * starts ([EPOCH_MS]), and created a second before that.
 */
internal fun earlierRecord(
    id: String,
    kind: TransferKind = TransferKind.UPLOAD_FILE,
    status: TransferStatus = TransferStatus.IN_PROGRESS,
    ageMs: Long = 0,
    delivered: Boolean = false,
    uploadId: String? = null,
    revision: Long = 3,
    key: String = "public/$id.jpg"
) = TransferRecord(
    id = TransferId(id),
    revision = revision,
    sequence = 1,
    kind = kind,
    status = status,
    key = key,
    createdAtMs = EPOCH_MS - ageMs - 1_000,
    updatedAtMs = EPOCH_MS - ageMs,
    delivered = delivered,
    uploadId = uploadId,
    lastError = StoredError.of(TestTransferMachine.cancelled).takeIf { status == TransferStatus.CANCELLED }
)

/** This upload record with [file] as its source, identified as [JvmFileInspector] reads it now, readable or not. */
internal fun TransferRecord.withSource(file: File): TransferRecord {
    val identity = checkNotNull(JvmFileInspector.attributes(file))
    return copy(
        localPath = file,
        sourceSize = identity.size,
        sourceMtimeNs = identity.mtimeNs,
        sourceCtimeNs = identity.ctimeNs,
        sourceInode = identity.inode,
        sourceDevice = identity.device,
        totalBytes = identity.size
    )
}

/** This download record into [local], naming its partial file beside it as the download names it. */
internal fun TransferRecord.into(local: File): TransferRecord =
    copy(localPath = local, partialName = DownloadDestination.partialName(local, id))

/** The partial file this download record names, beside its local file. */
internal val TransferRecord.partial: File
    get() = File(checkNotNull(localPath).parentFile, checkNotNull(partialName))

/** Loads the scope's store and binds [context], as a client's construction and its first call would: cleanup runs. */
internal fun EngineHarness.startCleanup(context: ServiceContext = this.context) {
    coordinator.warmStart()
    coordinator.bind(context)
}

/**
 * Binds a context of its own, which only the Bind input holds until it is applied, and returns it weakly; not
 * suspending, so no frame of the test keeps it.
 */
internal fun EngineHarness.bindWeakly(): WeakReference<ServiceContext> {
    val context = testContext()
    coordinator.bind(context)
    return WeakReference(context)
}

/** Collects garbage until [done]; a failure means something keeps a context only weak references should hold. */
internal fun collectGarbageUntil(done: () -> Boolean) {
    repeat(50) {
        System.gc()
        Thread.sleep(10)
        if (done()) return
    }
    error("50 collections didn't release the context that only weak references hold.")
}

/** The upload IDs of the aborts sent so far, in order. */
internal val FakeTransport.abortsSent: List<String>
    get() = calls.filter { it.operation == FakeTransport.Operation.ABORT }.map { (it.request as AbortRequest).uploadId }

/** What the store holds of transfer [id] now: null once it is deleted, or settled. */
internal fun RecordingTransferStore.record(id: String): TransferRecord? =
    stored.firstOrNull { it.record.id.value == id }?.record
