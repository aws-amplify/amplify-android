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
import com.amplifyframework.storage.s3.client.S3UploadDataOptions
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ClientCore
import com.amplifyframework.storage.s3.client.internal.client.PathResolver
import com.amplifyframework.storage.s3.client.internal.client.validationError
import com.amplifyframework.storage.s3.client.internal.machines.UploadDataMachine
import com.amplifyframework.storage.s3.client.internal.machines.UploadRequest
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.UploadHeaders

/** uploadData's body, still named for the PR 01 shell so AmplifyS3Client.kt keeps its call (§4.7, §5.15). */
internal fun AmplifyS3Client.uploadDataShell(
    path: S3Path,
    data: ByteArray,
    options: S3UploadDataOptions
): S3Operation<S3UploadResult> = core.uploadData(path, StagingSource.Bytes(data), options)

/**
 * uploadData's transfer of [source], which the bridge stack's `@InternalAmplifyApi` InputStream entry calls with a
 * stream (D21). Before it returns: the closed check, the bucket with its acceleration rule (D33), the upload's own stall
 * timeout (D15), then the path's checks that need no identity ID, any of which fails the operation at once, with
 * nothing written. Then, through its coordinator, the key resolves before anything is written, as Swift resolves it;
 * the bytes are staged on the scope's lock holder after a check of the room, or kept in memory (G9); and the upload
 * checks the headers and the size. The staging reads [source] after this returns, and never closes a stream.
 * Persisted, it starts once its coordinator has found WorkManager, and the hold counts it while it is neither paused
 * nor finished, its key's resolve and its staging included (§5.9, D53).
 */
internal fun ClientCore.uploadData(
    path: S3Path,
    source: StagingSource,
    options: S3UploadDataOptions
): S3Operation<S3UploadResult> = transfer(totalBytes = source.size) {
    val settings = context.settings
    val accelerate = options.useAccelerateEndpoint ?: settings.useAccelerateEndpoint
    val scope = context.buckets.scope(options.bucket, accelerate)
    options.progressStallTimeout?.validationError(UPLOAD_STALL_TIMEOUT_SUGGESTION)?.let { throw it }
    // Before anything is written, as Swift checks: a path known to be invalid fails however long it waits.
    PathResolver.keyFailure(path, context.identityIdProvider)?.let { throw it }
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
    val machine = UploadDataMachine(
        upload,
        source,
        watchdog = StallWatchdog.resolve(options.progressStallTimeout, settings.progressStallTimeout),
        sameFile = runtime.environment.inspector::isSameFile
    )
    submitUpload(upload, TransferKind.UPLOAD_DATA, machine, totalBytes = source.size)
}
