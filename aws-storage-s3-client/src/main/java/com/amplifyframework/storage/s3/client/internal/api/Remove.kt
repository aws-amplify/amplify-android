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

import aws.sdk.kotlin.services.s3.deleteObject
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3RemoveOptions
import com.amplifyframework.storage.s3.client.internal.client.pathResolver
import com.amplifyframework.storage.s3.client.internal.errors.S3Action

/**
 * remove's body, still named for the PR 01 shell so AmplifyS3Client.kt keeps its call: the bucket, then the path, so
 * an invalid one sends nothing and resolves no credentials, then one DeleteObject, never accelerated (D33), with no
 * HEAD first, since S3 answers a key that doesn't exist as one it removed.
 */
internal suspend fun AmplifyS3Client.removeShell(
    path: S3Path,
    options: S3RemoveOptions
): Result<S3Item, AmplifyS3Exception> = core.request {
    val buckets = core.context.buckets
    val scope = buckets.scope(options.bucket, accelerate = false)
    val key = core.context.pathResolver().key(path)
    val response = core.perform(S3Action.REMOVE) {
        buckets.client(scope, accelerate = false).deleteObject {
            bucket = scope.bucket
            this.key = key
        }
    }
    // Only the delete marker's version ID, if any, as S3 sent it: "null" when versioning is suspended (D31).
    S3Item(path = key, versionId = response.versionId)
}
