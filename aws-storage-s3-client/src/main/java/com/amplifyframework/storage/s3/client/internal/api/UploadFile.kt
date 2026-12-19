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
package com.amplifyframework.storage.s3.client.internal.api

import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadFileOptions
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ClientCore
import com.amplifyframework.storage.s3.client.internal.client.validationError
import com.amplifyframework.storage.s3.client.internal.coordinator.HandleRef
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRequest
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.machines.UploadMachine
import com.amplifyframework.storage.s3.client.internal.machines.UploadRequest
import com.amplifyframework.storage.s3.client.internal.machines.UploadSource
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.transport.UploadHeaders
import java.io.File

/**
 * uploadFile's body, still named for the PR 01 shell so AmplifyS3Client.kt keeps its call (§4.7, §5.15). Before it
 * returns: the closed check, the bucket with its acceleration rule (D33), then the upload's own stall timeout (D15),
 * any of which fails the operation at once. The upload's machine then checks the rest on its bucket's coordinator: the
 * local path, the file, the headers, the size, then the path, so an invalid one sends nothing; a file larger than the
 * threshold goes up in parts of the client's part size, its headers refusing two metadata names equal but for case.
 * Persisted, it starts once its coordinator has found WorkManager, and the hold counts it while it is neither paused
 * nor finished (§5.9, D53).
 */
internal fun AmplifyS3Client.uploadFileShell(
    path: S3Path,
    local: File,
    options: S3UploadFileOptions
): S3Operation<S3UploadResult> = core.transfer {
    val settings = core.context.settings
    val accelerate = options.useAccelerateEndpoint ?: settings.useAccelerateEndpoint
    val scope = core.context.buckets.scope(options.bucket, accelerate)
    options.progressStallTimeout?.validationError(UPLOAD_STALL_TIMEOUT_SUGGESTION)?.let { throw it }
    val upload = UploadRequest(
        id = TransferId.random(),
        path = path,
        scope = scope,
        accelerate = accelerate,
        contentType = UploadHeaders.contentType(options.contentType),
        // Its own copy, which the pump reads.
        metadata = options.metadata.toMap(),
        sse = options.serverSideEncryption,
        stallTimeout = options.progressStallTimeout,
        multipartUploadThreshold = settings.multipartUploadThreshold,
        multipartUploadPartSize = settings.multipartUploadPartSize
    )
    val machine = UploadMachine(
        upload,
        UploadSource.AppFile(local),
        watchdog = StallWatchdog.resolve(options.progressStallTimeout, settings.progressStallTimeout),
        sameFile = core.runtime.environment.inspector::isSameFile
    )
    core.submitUpload(upload, TransferKind.UPLOAD_FILE, machine, totalBytes = null)
}

/** An upload's suggestion for its own stall timeout that isn't valid. */
internal const val UPLOAD_STALL_TIMEOUT_SUGGESTION =
    "Pass S3StallTimeout.Interval with a positive, finite duration (S3StallTimeout.seconds from Java), " +
        "S3StallTimeout.Disabled to turn the stall timeout off for this upload, or null to use the client's."

/**
 * Hands [machine], [upload]'s, to the coordinator of its scope, persisted as [kind], and returns its operation, its
 * first snapshot at 0 of [totalBytes]; a coordinator that has stopped fails it at once, and one whose WorkManager can't
 * be had fails it before it starts (D53).
 */
internal fun ClientCore.submitUpload(
    upload: UploadRequest,
    kind: TransferKind,
    machine: TransferMachine,
    totalBytes: Long?
): S3Operation<S3UploadResult> {
    val coordinator = runtime.registry.coordinator(upload.scope)
    val handle = TransferHandle<S3UploadResult>(
        upload.id,
        S3TransferProgress(0, totalBytes, S3TransferState.WAITING),
        coordinator.control,
        runtime.environment.delivery
    )
    val operation = S3Operation(handle)
    coordinator.submit(TransferRequest(upload.id, kind, machine, HandleRef.upload(handle), operation, context))
    return operation
}
