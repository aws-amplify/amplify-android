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

/** Options for `list`: `S3ListOptions { … }` in Kotlin, `builder()…build()` in Java. */
@ExperimentalAmplifyApi
data class S3ListOptions internal constructor(
    /** Whether objects under nested prefixes are returned or grouped into `excludedSubpaths`; default Include. */
    val subpathStrategy: S3SubpathStrategy,
    /**
     * The most entries in the page, objects and excluded subpaths together; from 1, S3 sends at most 1,000; default
     * 1,000.
     */
    val pageSize: Int,
    /** The bucket; default null, `clientConfiguration.bucket`. */
    val bucket: S3Bucket?,
    /** The previous page's `nextToken`, sent with the same path, bucket and strategy; default null, the first page. */
    val nextToken: String?
) {
    companion object {
        @JvmStatic
        fun builder() = Builder()

        @JvmSynthetic
        operator fun invoke(func: Builder.() -> Unit) = Builder().apply(func).build()

        @JvmStatic
        fun defaults() = builder().build()
    }

    /** Builds [S3ListOptions]; each property's default is the one documented on the options. */
    class Builder internal constructor() {
        var subpathStrategy: S3SubpathStrategy = S3SubpathStrategy.Include
            @JvmSynthetic set
        var pageSize: Int = 1_000
            @JvmSynthetic set
        var bucket: S3Bucket? = null
            @JvmSynthetic set
        var nextToken: String? = null
            @JvmSynthetic set

        fun subpathStrategy(value: S3SubpathStrategy) = apply { subpathStrategy = value }
        fun pageSize(value: Int) = apply { pageSize = value }
        fun bucket(value: S3Bucket?) = apply { bucket = value }
        fun nextToken(value: String?) = apply { nextToken = value }
        fun build() = S3ListOptions(
            subpathStrategy = subpathStrategy,
            pageSize = pageSize,
            bucket = bucket,
            nextToken = nextToken
        )
    }
}
