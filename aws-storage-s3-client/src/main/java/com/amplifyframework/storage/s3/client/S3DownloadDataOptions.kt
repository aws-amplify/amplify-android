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

/** Options for `downloadData`: `S3DownloadDataOptions { … }` in Kotlin, `builder()…build()` in Java. */
@ExperimentalAmplifyApi
data class S3DownloadDataOptions internal constructor(
    /** The bucket; default null, `clientConfiguration.bucket`. */
    val bucket: S3Bucket?,
    /** Overrides the client's `useAccelerateEndpoint`; default null, which inherits it. */
    val useAccelerateEndpoint: Boolean?,
    /** Downloads only these bytes; default null, the whole object; a resume stays inside the range. */
    val bytesRange: S3ByteRange?
) {
    companion object {
        @JvmStatic
        fun builder() = Builder()

        @JvmSynthetic
        operator fun invoke(func: Builder.() -> Unit) = Builder().apply(func).build()

        @JvmStatic
        fun defaults() = builder().build()
    }

    /** Builds [S3DownloadDataOptions]; each property's default is the one documented on the options. */
    class Builder internal constructor() {
        var bucket: S3Bucket? = null
            @JvmSynthetic set
        var useAccelerateEndpoint: Boolean? = null
            @JvmSynthetic set
        var bytesRange: S3ByteRange? = null
            @JvmSynthetic set

        fun bucket(value: S3Bucket?) = apply { bucket = value }
        fun useAccelerateEndpoint(value: Boolean?) = apply { useAccelerateEndpoint = value }
        fun bytesRange(value: S3ByteRange?) = apply { bytesRange = value }
        fun build() = S3DownloadDataOptions(
            bucket = bucket,
            useAccelerateEndpoint = useAccelerateEndpoint,
            bytesRange = bytesRange
        )
    }
}
