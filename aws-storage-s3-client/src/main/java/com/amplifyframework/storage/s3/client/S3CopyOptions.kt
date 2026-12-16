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

/** Options for `copy`: `S3CopyOptions { … }` in Kotlin, `builder()…build()` in Java. */
@ExperimentalAmplifyApi
data class S3CopyOptions internal constructor(
    /** The source's bucket; default null; only its name is sent, so an ARN is a validation error. */
    val sourceBucket: S3Bucket?,
    /** The destination's bucket; default null; the request goes to its region. */
    val destinationBucket: S3Bucket?
) {
    companion object {
        @JvmStatic
        fun builder() = Builder()

        @JvmSynthetic
        operator fun invoke(func: Builder.() -> Unit) = Builder().apply(func).build()

        @JvmStatic
        fun defaults() = builder().build()
    }

    /** Builds [S3CopyOptions]; each property's default is the one documented on the options. */
    class Builder internal constructor() {
        var sourceBucket: S3Bucket? = null
            @JvmSynthetic set
        var destinationBucket: S3Bucket? = null
            @JvmSynthetic set

        fun sourceBucket(value: S3Bucket?) = apply { sourceBucket = value }
        fun destinationBucket(value: S3Bucket?) = apply { destinationBucket = value }
        fun build() = S3CopyOptions(sourceBucket, destinationBucket)
    }
}
