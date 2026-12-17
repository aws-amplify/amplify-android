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
import kotlin.time.Instant

/** An object in a bucket; each API's documentation says which fields it fills. */
@ExperimentalAmplifyApi
data class S3Item @JvmOverloads constructor(
    /** The object key. */
    val path: String,
    /** The size in bytes; for a ranged download, the whole object's. */
    val size: Long? = null,
    /** When S3 last modified the object. */
    val lastModified: Instant? = null,
    /** The entity tag as S3 sends it, quotes included. */
    val eTag: String? = null,
    /** The object's content type. */
    val contentType: String? = null,
    /**
     * User metadata without the `x-amz-meta-` prefix: an upload's as its options gave it, which S3 may store otherwise
     * (see the upload options' `metadata`); a read's as S3 returns it, names lowercase, a value outside ASCII possibly
     * an RFC 2047 encoded word, and no space at either end of a value, which a header drops.
     */
    val metadata: Map<String, String> = emptyMap(),
    /** The version ID in a versioned bucket; from `remove`/`removeMany`, the delete marker's, "null" if suspended. */
    val versionId: String? = null
)
