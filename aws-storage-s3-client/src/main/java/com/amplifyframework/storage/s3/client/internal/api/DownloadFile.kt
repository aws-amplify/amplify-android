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
import com.amplifyframework.storage.s3.client.internal.failedOperation
import com.amplifyframework.storage.s3.client.internal.notYetImplemented
import java.io.File

// PR 01 shell; the downloadFile PR replaces this file's body.
@Suppress("UNUSED_PARAMETER")
internal fun AmplifyS3Client.downloadFileShell(
    path: S3Path,
    local: File,
    options: S3DownloadFileOptions
): S3Operation<S3DownloadResult> = failedOperation(notYetImplemented("downloadFile"))
