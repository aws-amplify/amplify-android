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
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3RemoveManyOptions
import com.amplifyframework.storage.s3.client.S3RemoveManyResult
import com.amplifyframework.storage.s3.client.internal.notYetImplemented

// PR 01 shell; the removeMany PR replaces the body inside request, which checks first that the client is open.
@Suppress("UNUSED_PARAMETER")
internal suspend fun AmplifyS3Client.removeManyShell(
    paths: List<S3Path>,
    options: S3RemoveManyOptions
): Result<S3RemoveManyResult, AmplifyS3Exception> = core.request { throw notYetImplemented("removeMany") }
