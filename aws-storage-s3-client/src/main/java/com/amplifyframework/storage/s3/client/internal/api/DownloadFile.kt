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
import com.amplifyframework.storage.s3.client.S3DownloadFileOptions
import com.amplifyframework.storage.s3.client.S3DownloadResult
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.HandleRef
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRequest
import com.amplifyframework.storage.s3.client.internal.machines.DownloadMachine
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import java.io.File

/**
 * downloadFile's body, still named for the PR 01 shell so AmplifyS3Client.kt's call is unchanged: after the closed
 * check, the bucket and D33's acceleration rule, before it returns, so an invalid one fails the operation at once; then
 * the transfer runs on its scope's coordinator, which checks the range, a relative [local], the path, and [local]'s
 * directory before any request (§4.7). It is persisted as a file download, its partial file beside [local] (§5.15).
 */
internal fun AmplifyS3Client.downloadFileShell(
    path: S3Path,
    local: File,
    options: S3DownloadFileOptions
): S3Operation<S3DownloadResult> = core.transfer {
    val context = core.context
    val accelerate = options.useAccelerateEndpoint ?: context.settings.useAccelerateEndpoint
    val scope = context.buckets.scope(options.bucket, accelerate)
    val id = TransferId.random()
    val machine = DownloadMachine.toFile(id, path, scope, accelerate, options.bytesRange, local)
    val coordinator = core.runtime.registry.coordinator(scope)
    val handle = TransferHandle<S3DownloadResult>(
        id,
        machine.progress,
        coordinator.control,
        core.runtime.environment.delivery
    )
    val operation = S3Operation(handle)
    val request =
        TransferRequest(id, TransferKind.DOWNLOAD_FILE, machine, HandleRef.download(handle), operation, context)
    coordinator.submit(request)
    operation
}
