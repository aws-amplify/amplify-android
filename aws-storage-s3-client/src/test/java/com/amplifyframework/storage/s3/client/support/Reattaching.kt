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

import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.machines.DownloadDestination
import com.amplifyframework.storage.s3.client.internal.machines.PartPlan
import com.amplifyframework.storage.s3.client.internal.machines.UploadMachine
import com.amplifyframework.storage.s3.client.internal.machines.UploadRequest
import com.amplifyframework.storage.s3.client.internal.machines.UploadSource
import com.amplifyframework.storage.s3.client.internal.store.PartRecord
import com.amplifyframework.storage.s3.client.internal.store.StoredStatus
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.stagedFileName
import java.io.File

/** The key every saved upload of the reattach tests is of. */
internal const val SAVED_UPLOAD_KEY = "public/photo.jpg"

/** The key every saved download of the reattach tests is of. */
internal const val SAVED_DOWNLOAD_KEY = "public/video.mp4"

/** The object every saved download of the reattach tests is of: 1,000 bytes. */
internal val SAVED_OBJECT: ByteArray = objectBytes(1_000)

/**
 * The uploadFile record of [local] an earlier process saved at revision 3, a JPEG with one metadata entry, with the
 * file's identity as the JVM's inspector reads it now, so a rebuild finds the same file.
 */
internal fun savedUpload(
    local: File,
    id: String = "upload-1",
    status: StoredStatus = TransferStatus.IN_PROGRESS,
    created: Long = 0,
    stallTimeout: S3StallTimeout? = null
): TransferRecord {
    val identity = JvmFileInspector.inspect(local)
    return TransferRecord(
        id = TransferId(id),
        revision = 3,
        sequence = 5,
        kind = TransferKind.UPLOAD_FILE,
        status = status,
        key = SAVED_UPLOAD_KEY,
        createdAtMs = EPOCH_MS + created,
        updatedAtMs = EPOCH_MS + created + 1,
        contentType = "image/jpeg",
        metadata = mapOf("camera" to "X100"),
        stallTimeout = stallTimeout,
        localPath = local,
        sourceSize = identity.size,
        sourceMtimeNs = identity.mtimeNs,
        sourceCtimeNs = identity.ctimeNs,
        sourceInode = identity.inode,
        sourceDevice = identity.device,
        totalBytes = identity.size
    )
}

/**
 * The multipart uploadFile record of [local] an earlier process saved, as [savedUpload]'s, to [key], as upload
 * [uploadId] of parts of [partSize]; parts seeded after it each take its next revision.
 */
internal fun savedMultipartUpload(
    local: File,
    id: String = "upload-1",
    status: StoredStatus = TransferStatus.IN_PROGRESS,
    uploadId: String? = "mpu-1",
    partSize: Long = PartPlan.MINIMUM_PART_SIZE,
    key: String = SAVED_UPLOAD_KEY,
    created: Long = 0
): TransferRecord = savedUpload(local, id, status, created).copy(key = key, uploadId = uploadId, partSize = partSize)

/**
 * The uploadData record an earlier process saved of [copy], its staged copy in the scope's staging directory, as
 * [savedUpload]'s: of kind `upload_data`, naming the copy by `staged_name`, with no local file.
 */
internal fun savedUploadData(
    copy: File,
    id: String = "upload-1",
    status: StoredStatus = TransferStatus.IN_PROGRESS,
    created: Long = 0
): TransferRecord = savedUpload(copy, id, status, created).copy(
    kind = TransferKind.UPLOAD_DATA,
    localPath = null,
    stagedName = copy.name
)

/** Transfer [id]'s staged copy of [bytes] in [photos]' staging directory, as uploadData stages it. */
internal fun EngineHarness.stagedCopy(id: String, bytes: ByteArray = ByteArray(100) { it.toByte() }): File {
    val directory = stagingDirectory().apply { mkdirs() }
    return File(directory, TransferId(id).stagedFileName()).apply { writeBytes(bytes) }
}

/** Part [number] of saved upload [id], of [size] bytes, as S3 took it with [eTag]. */
internal fun savedPart(number: Int, eTag: String, size: Long = PartPlan.MINIMUM_PART_SIZE, id: String = "upload-1") =
    PartRecord(TransferId(id), number, size, eTag, updatedAtMs = EPOCH_MS + 2)

/**
 * The downloadFile record into [local] an earlier process saved at revision 4, of [SAVED_OBJECT]: pinned at [kept]
 * bytes, or unpinned with none kept; its partial, beside [local], holds the first [kept] bytes.
 */
internal fun savedDownload(
    local: File,
    id: String = "download-1",
    status: StoredStatus = TransferStatus.IN_PROGRESS,
    kept: Long = 400,
    pinned: Boolean = true,
    created: Long = 0
): TransferRecord {
    val transfer = TransferId(id)
    val partial = File(local.parentFile, DownloadDestination.partialName(local, transfer))
    partial.writeBytes(SAVED_OBJECT.copyOf(kept.toInt()))
    return TransferRecord(
        id = transfer,
        revision = 4,
        sequence = 9,
        kind = TransferKind.DOWNLOAD_FILE,
        status = status,
        key = SAVED_DOWNLOAD_KEY,
        createdAtMs = EPOCH_MS + created,
        updatedAtMs = EPOCH_MS + created + 1,
        localPath = local,
        partialName = partial.name,
        pinnedETag = ETAG_1.takeIf { pinned },
        bytesTransferred = if (pinned) kept else 0,
        totalBytes = SAVED_OBJECT.size.toLong()
    )
}

/** Registers [context] for [photos], as a client's construction registers its context (§5.10). */
internal fun EngineHarness.register(context: ServiceContext) = runtime.registry.register(context, setOf(photos))

/**
 * Submits an uploadFile of [local] to [key] as the API does: persisted, its file checked by the JVM's rule, a multipart
 * upload of 5 MiB parts past [multipartUploadThreshold].
 */
internal fun EngineHarness.submitUpload(
    local: File,
    key: String = "public/new.jpg",
    multipartUploadThreshold: Long = Long.MAX_VALUE
): Submitted {
    val id = TransferId.random()
    val upload = UploadRequest(
        id = id,
        path = S3Path.fromString(key),
        scope = photos,
        accelerate = false,
        contentType = "image/jpeg",
        metadata = emptyMap(),
        sse = null,
        stallTimeout = null,
        multipartUploadThreshold = multipartUploadThreshold,
        multipartUploadPartSize = PartPlan.MINIMUM_PART_SIZE
    )
    val machine = UploadMachine(upload, UploadSource.AppFile(local), null, JvmFileInspector::isSameFile)
    return submit(machine, id, persisted = true)
}

/** The PutObject calls the transport was sent of [key], oldest first. */
internal fun FakeTransport.puts(key: String = SAVED_UPLOAD_KEY): List<FakeTransport.Call> = calls.filter {
    it.operation == FakeTransport.Operation.PUT && (it.request as PutRequest).target.key == key
}
