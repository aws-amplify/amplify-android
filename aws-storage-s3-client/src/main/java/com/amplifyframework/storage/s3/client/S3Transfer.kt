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
package com.amplifyframework.storage.s3.client

import com.amplifyframework.annotations.ExperimentalAmplifyApi
import java.io.File
import kotlin.time.Instant

/** A transfer `listTransfers` found, with an operation onto it. */
@ExperimentalAmplifyApi
class S3Transfer internal constructor(
    /** The transfer's direction, with its operation. */
    val kind: Kind,
    /** The resolved object key. */
    val path: String,
    /** The bucket and region the transfer targets. */
    val bucket: S3BucketInfo,
    /** The local file; null for `uploadData`. */
    val localFile: File?,
    /** When the transfer started. */
    val createdAt: Instant
) {
    /** The operation's `transferId`. */
    val transferId: String
        get() = when (kind) {
            is Kind.Upload -> kind.operation.transferId
            is Kind.Download -> kind.operation.transferId
        }

    /** The transfer's direction. May gain subtypes in a minor release: give a `when` over it an `else` branch. */
    sealed class Kind {
        /** An `uploadFile` or `uploadData` transfer. */
        class Upload(val operation: S3Operation<S3UploadResult>) : Kind()

        /** A `downloadFile` transfer. */
        class Download(val operation: S3Operation<S3DownloadResult>) : Kind()
    }
}
