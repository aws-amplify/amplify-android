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
package com.amplifyframework.storage.s3.client.internal.machines

import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import java.io.File

/**
 * What a multipart upload sends, as its route gives it once the source is inspected and its headers checked: the
 * object's settings ride the Create alone, never a part (D16, D17). Its `toString` names no path or key (D25).
 */
internal class MultipartUpload(
    val id: TransferId,
    /** The kind its records are written as: an upload's. */
    val kind: TransferKind,
    val path: S3Path,
    val scope: ScopeKey,
    /** Whether its parts go through S3 Transfer Acceleration; its control requests never do (D33). */
    val accelerate: Boolean,
    /** As sent: the option's, else `application/octet-stream`, which its route resolves (D17). */
    val contentType: String,
    /** As given: the Create's transport sends it by `UploadHeaders`' rules, and the records and the item keep it so. */
    val metadata: Map<String, String>,
    val sse: S3ServerSideEncryption?,
    /** The upload's own stall timeout, for its records; null inherits the client's. */
    val stallTimeout: S3StallTimeout?,
    val source: PartSource,
    /** The configured part size, which [PartPlan] starts from. */
    val partSize: Long
) {
    init {
        require(kind != TransferKind.DOWNLOAD_FILE) { "A multipart upload's records are an upload's." }
    }

    override fun toString(): String = "MultipartUpload(${id.value}, ${scope.hash16}, $source)"
}

/** What a multipart upload's parts are regions of, sent in place and never copied (D47). */
internal sealed interface PartSource {
    /** Its size, in bytes. */
    val size: Long

    /** The body that sends [length] of its bytes from [offset]. */
    fun body(offset: Long, length: Long): UploadBody

    /**
     * A file, with the identity its route inspected (D47). With [sameFile], the engine inspector's identity rule, it is
     * the app's file, inspected again before each part's attempt and before the Complete; without, one only the client
     * writes.
     */
    class OfFile(
        val file: File,
        val identity: SourceIdentity,
        val sameFile: ((stored: SourceIdentity, now: SourceIdentity, file: File) -> Boolean)? = null
    ) : PartSource {
        override val size: Long
            get() = identity.size

        override fun body(offset: Long, length: Long): UploadBody =
            UploadBody.FileRegion(file, offset, offset + length - 1)

        // Never the path (D25).
        override fun toString(): String = "OfFile(${identity.size} bytes)"
    }

    /** uploadData's bytes, on a coordinator that keeps its records in memory and so stages nothing (§5.15, G9). */
    class OfBytes(val data: ByteArray) : PartSource {
        override val size: Long
            get() = data.size.toLong()

        override fun body(offset: Long, length: Long): UploadBody =
            UploadBody.Bytes(data, offset.toInt(), length.toInt())

        override fun toString(): String = "OfBytes(${data.size} bytes)"
    }
}
