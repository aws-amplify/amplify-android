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
import com.amplifyframework.storage.s3.client.S3DownloadDataOptions
import com.amplifyframework.storage.s3.client.S3DownloadDataResult
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.HandleRef
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRequest
import com.amplifyframework.storage.s3.client.internal.machines.DownloadMachine
import com.amplifyframework.storage.s3.client.internal.transport.DataSink
import com.amplifyframework.storage.s3.client.internal.transport.DeviceCeiling

/**
 * downloadData's body, still named for the PR 01 shell so AmplifyS3Client.kt's call is unchanged: after the closed
 * check, the bucket and D33's acceleration rule, before it returns, so an invalid one fails the operation at once and
 * builds no coordinator; then the transfer runs on its scope's coordinator, which checks the range, resolves the path
 * once and sends each attempt's GetObject. It is never persisted, so never listed: no one could get its result after a
 * restart. Its sink holds at most the device's ceiling, which the process reads at its first downloadData allocation,
 * on an I/O thread, from the client's application context (gate S15).
 */
internal fun AmplifyS3Client.downloadDataShell(
    path: S3Path,
    options: S3DownloadDataOptions
): S3Operation<S3DownloadDataResult> = core.transfer {
    val context = core.context
    val accelerate = options.useAccelerateEndpoint ?: context.settings.useAccelerateEndpoint
    val scope = context.buckets.scope(options.bucket, accelerate)
    val id = TransferId.random()
    val appContext = core.appContext
    val sink = DataSink(ceiling = { DeviceCeiling.process(appContext).bytes })
    val machine = DownloadMachine(id, path, scope, accelerate, options.bytesRange, sink)
    val coordinator = core.runtime.registry.coordinator(scope)
    val handle = TransferHandle<S3DownloadDataResult>(
        id,
        machine.progress,
        coordinator.control,
        core.runtime.environment.delivery
    )
    val operation = S3Operation(handle)
    coordinator.submit(TransferRequest(id, kind = null, machine, HandleRef.data(handle), operation, context))
    operation
}
