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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Options for `getUrl`: `S3GetUrlOptions { … }` in Kotlin, `builder()…build()` in Java. */
@ExperimentalAmplifyApi
data class S3GetUrlOptions internal constructor(
    /**
     * How long the URL is valid; default null, `defaultUrlExpiration`; finite, at least 1 second, signed in whole
     * seconds; above 7 days, which S3 refuses whenever the URL is used, it warns and signs anyway.
     */
    val expires: Duration?,
    /** The bucket; default null, `clientConfiguration.bucket`. */
    val bucket: S3Bucket?,
    /** The HTTP method the URL is signed for; default GET. */
    val method: S3AccessMethod,
    /** Sends one HeadObject before presigning a GET URL; ignored for PUT, which sends nothing; default false. */
    val validateObjectExistence: Boolean,
    /** Overrides the client's `useAccelerateEndpoint`; default null, which inherits it. */
    val useAccelerateEndpoint: Boolean?
) {
    companion object {
        @JvmStatic
        fun builder() = Builder()

        @JvmSynthetic
        operator fun invoke(func: Builder.() -> Unit) = Builder().apply(func).build()

        @JvmStatic
        fun defaults() = builder().build()
    }

    /** Builds [S3GetUrlOptions]; each property's default is the one documented on the options. */
    class Builder internal constructor() {
        var expires: Duration? = null
            @JvmSynthetic set
        var bucket: S3Bucket? = null
            @JvmSynthetic set
        var method: S3AccessMethod = S3AccessMethod.GET
            @JvmSynthetic set
        var validateObjectExistence: Boolean = false
            @JvmSynthetic set
        var useAccelerateEndpoint: Boolean? = null
            @JvmSynthetic set

        fun expires(value: Duration?) = apply { expires = value }

        /** [expires] in whole seconds, for Java, which can't pass a `kotlin.time.Duration`. */
        fun expiresSeconds(seconds: Long) = apply { expires = seconds.seconds }

        fun bucket(value: S3Bucket?) = apply { bucket = value }
        fun method(value: S3AccessMethod) = apply { method = value }
        fun validateObjectExistence(value: Boolean) = apply { validateObjectExistence = value }
        fun useAccelerateEndpoint(value: Boolean?) = apply { useAccelerateEndpoint = value }
        fun build() = S3GetUrlOptions(
            expires = expires,
            bucket = bucket,
            method = method,
            validateObjectExistence = validateObjectExistence,
            useAccelerateEndpoint = useAccelerateEndpoint
        )
    }
}
