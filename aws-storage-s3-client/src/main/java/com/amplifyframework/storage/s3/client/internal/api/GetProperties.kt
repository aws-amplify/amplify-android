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

import aws.sdk.kotlin.services.s3.headObject
import aws.sdk.kotlin.services.s3.model.HeadObjectResponse
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.S3GetPropertiesOptions
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.internal.client.pathResolver
import com.amplifyframework.storage.s3.client.internal.client.toKotlinInstant
import com.amplifyframework.storage.s3.client.internal.errors.S3Action

/**
 * getProperties' body, still named for the PR 01 shell so AmplifyS3Client.kt is unchanged: the bucket, then the path,
 * so an invalid one sends nothing and resolves no credentials (an identity path asks for its ID first), then one
 * HeadObject, never accelerated (D33).
 */
internal suspend fun AmplifyS3Client.getPropertiesShell(
    path: S3Path,
    options: S3GetPropertiesOptions
): Result<S3Item, AmplifyS3Exception> = core.request {
    val buckets = core.context.buckets
    val scope = buckets.scope(options.bucket, accelerate = false)
    val key = core.context.pathResolver().key(path)
    val response = core.perform(S3Action.GET_PROPERTIES) {
        buckets.client(scope, accelerate = false).headObject {
            bucket = scope.bucket
            this.key = key
        }
    }
    response.toItem(key)
}

// The SDK has lowercased the metadata names and removed their x-amz-meta- prefix; any header it parses, such as
// Last-Modified or Content-Length, has already failed the call as an unknown error if it couldn't parse it.
private fun HeadObjectResponse.toItem(key: String) = S3Item(
    path = key,
    size = contentLength,
    lastModified = lastModified?.toKotlinInstant(),
    eTag = eTag,
    contentType = contentType,
    metadata = metadata.orEmpty(),
    versionId = versionId
)
