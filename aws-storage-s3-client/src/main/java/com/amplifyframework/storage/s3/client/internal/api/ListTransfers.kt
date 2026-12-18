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

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.S3ListTransfersOptions
import com.amplifyframework.storage.s3.client.S3Transfer

/**
 * listTransfers' body, still named for the PR 01 shell so AmplifyS3Client.kt's call is unchanged (§4.7, D37): after
 * the closed check, the bucket, whose failure builds no coordinator; then its scope's coordinator binds the client,
 * waits for WorkManager's answer and the store's load, and lists. No `withContext` wraps the call, so the coordinator
 * checks the caller's own cancellation before it hands out a finished transfer.
 */
internal suspend fun AmplifyS3Client.listTransfersShell(
    options: S3ListTransfersOptions
): Result<List<S3Transfer>, AmplifyS3Exception> = core.request {
    val scope = core.context.buckets.scope(options.bucket, accelerate = false)
    when (val listed = core.runtime.registry.coordinator(scope).listTransfers(core.context)) {
        is Result.Success -> listed.data
        is Result.Failure -> throw listed.error
    }
}
