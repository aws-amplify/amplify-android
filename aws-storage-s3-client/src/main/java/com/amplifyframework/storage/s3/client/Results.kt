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
import java.net.URL
import kotlin.time.Instant

/** An upload's result: the key, the size at the start, the ETag, the version ID, and the content type and metadata. */
@ExperimentalAmplifyApi
data class S3UploadResult(val item: S3Item)

/** A `downloadFile` result: the object as the response described it, and the file written. */
@ExperimentalAmplifyApi
data class S3DownloadResult(val item: S3Item, val localFile: File)

/**
 * A `downloadData` result: the object as the response described it, and the bytes; equal by content. Every `result()`
 * call returns the same array: copy it before changing it.
 */
@ExperimentalAmplifyApi
class S3DownloadDataResult(val item: S3Item, val data: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is S3DownloadDataResult && other.item == item && other.data.contentEquals(data)

    override fun hashCode(): Int = 31 * item.hashCode() + data.contentHashCode()

    override fun toString(): String = "S3DownloadDataResult(item=$item, data=${data.size} bytes)"
}

/**
 * A presigned URL and when it expires: S3 refuses it from [expiresAt], or sooner if the signing credentials expire
 * first, and refuses every use of a URL signed for more than 7 days (604,800 s). Equal by the URL's text ([URL.equals]
 * resolves host names); [toString] leaves the URL out, since anyone who has it can use it.
 */
@ExperimentalAmplifyApi
class S3GetUrlResult(val url: URL, val expiresAt: Instant) {
    override fun equals(other: Any?): Boolean =
        other is S3GetUrlResult && other.url.toExternalForm() == url.toExternalForm() && other.expiresAt == expiresAt

    override fun hashCode(): Int = 31 * url.toExternalForm().hashCode() + expiresAt.hashCode()

    override fun toString(): String = "S3GetUrlResult(expiresAt=$expiresAt)"
}

/** One page of `list`. */
@ExperimentalAmplifyApi
data class S3ListResult(
    /**
     * The objects, in key order (unordered for directory buckets), each with its key, size, last-modified date and
     * ETag, but no content type, metadata or version ID.
     */
    val items: List<S3Item>,
    /** With [S3SubpathStrategy.Exclude], the full prefixes grouped under the delimiter, in S3's order; else empty. */
    val excludedSubpaths: List<String>,
    /** The token for the next page; null on the last one. */
    val nextToken: String?
) {
    /** Whether [nextToken] is set. */
    val hasNextPage: Boolean
        get() = nextToken != null
}

/**
 * Every page of `listAll`, appended in order, the items with what `list` gives them; [excludedSubpaths] isn't
 * de-duplicated across pages.
 */
@ExperimentalAmplifyApi
data class S3ListAllResult(val items: List<S3Item>, val excludedSubpaths: List<String>)

/** What a `removeMany` call did; deleting is idempotent, so retrying [failures] and [unsentPaths] is safe. */
@ExperimentalAmplifyApi
data class S3RemoveManyResult @JvmOverloads constructor(
    /**
     * One item per key S3 reported deleted, keys that never existed included, in S3's order per batch: its key as sent,
     * or S3's echo when no single sent key matches it, and, in a versioned bucket, the delete marker's version ID; its
     * other fields are null and its metadata empty.
     */
    val removedItems: List<S3Item>,
    /** S3's per-key errors, then each key of a later batch that failed as a whole, with that batch's S3 code. */
    val failures: List<Failure>,
    /** Keys never sent, in input order, because an earlier batch failed as a whole; empty otherwise. */
    val unsentPaths: List<String> = emptyList()
) {
    /** A key S3 did not report deleted, or a key of a later batch that failed as a whole. */
    data class Failure(
        /** The key as sent, or S3's echo when no single sent key matches it. */
        val path: String,
        /**
         * S3's error code, such as "AccessDenied", for the key or its whole batch; null when S3 sent none, though the
         * SDK reports a 404 without a body as "NotFound".
         */
        val code: String?,
        /**
         * S3's message for the key, data that may hold it; null when S3 sent none, and for a key of a batch that
         * failed as a whole.
         */
        val message: String?,
        /** The version ID the entry named, if any. */
        val versionId: String?
    )
}
