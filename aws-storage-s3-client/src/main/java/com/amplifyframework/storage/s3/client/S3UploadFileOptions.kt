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

/** Options for `uploadFile`: `S3UploadFileOptions { … }` in Kotlin, `builder()…build()` in Java. */
@ExperimentalAmplifyApi
data class S3UploadFileOptions internal constructor(
    /**
     * User metadata without `x-amz-meta-`, sent as headers: a value outside printable ASCII as one RFC 2047 encoded
     * word of its UTF-8, which S3 decodes; any other value as given, so spaces at either end are dropped, since a
     * header can't keep them, and an RFC 2047 encoded word in a value is sent as it is, and S3 may decode it before
     * storing it. Of names that differ only in case, a single PUT sends only the first in sorted order, and a multipart
     * upload fails with a validation error before any request; a name that isn't an HTTP token fails with a validation
     * error, as does metadata over S3's 2,048 bytes, counting the names sent and their values: an encoded value at
     * about 4/3 of its UTF-8 bytes plus 12, any other as given, spaces at either end included, though they aren't sent.
     * ASCII is the portable choice; default empty.
     */
    val metadata: Map<String, String>,
    /** The bucket; default null, `clientConfiguration.bucket`. */
    val bucket: S3Bucket?,
    /**
     * The content type; default null, which sends `application/octet-stream`; outside printable ASCII fails with a
     * validation error.
     */
    val contentType: String?,
    /** Overrides the client's `useAccelerateEndpoint`; default null, which inherits it. */
    val useAccelerateEndpoint: Boolean?,
    /** Server-side encryption; default null, the bucket's default encryption. */
    val serverSideEncryption: S3ServerSideEncryption?,
    /** Overrides the client's `progressStallTimeout`; default null, which inherits it. */
    val progressStallTimeout: S3StallTimeout?
) {
    companion object {
        @JvmStatic
        fun builder() = Builder()

        @JvmSynthetic
        operator fun invoke(func: Builder.() -> Unit) = Builder().apply(func).build()

        @JvmStatic
        fun defaults() = builder().build()
    }

    /** Builds [S3UploadFileOptions]; each property's default is the one documented on the options. */
    class Builder internal constructor() {
        var metadata: Map<String, String> = emptyMap()
            @JvmSynthetic set
        var bucket: S3Bucket? = null
            @JvmSynthetic set
        var contentType: String? = null
            @JvmSynthetic set
        var useAccelerateEndpoint: Boolean? = null
            @JvmSynthetic set
        var serverSideEncryption: S3ServerSideEncryption? = null
            @JvmSynthetic set
        var progressStallTimeout: S3StallTimeout? = null
            @JvmSynthetic set

        fun metadata(value: Map<String, String>) = apply { metadata = value }
        fun bucket(value: S3Bucket?) = apply { bucket = value }
        fun contentType(value: String?) = apply { contentType = value }
        fun useAccelerateEndpoint(value: Boolean?) = apply { useAccelerateEndpoint = value }
        fun serverSideEncryption(value: S3ServerSideEncryption?) = apply { serverSideEncryption = value }
        fun progressStallTimeout(value: S3StallTimeout?) = apply { progressStallTimeout = value }
        fun build() = S3UploadFileOptions(
            metadata = metadata.toMap(),
            bucket = bucket,
            contentType = contentType,
            useAccelerateEndpoint = useAccelerateEndpoint,
            serverSideEncryption = serverSideEncryption,
            progressStallTimeout = progressStallTimeout
        )
    }
}
