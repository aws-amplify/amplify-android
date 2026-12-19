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

    /** This upload without the array of a source in memory, once it has ended, so a kept result holds no payload. */
    fun released(): MultipartUpload {
        val bytes = source as? PartSource.OfBytes ?: return this
        return MultipartUpload(
            id = id,
            kind = kind,
            path = path,
            scope = scope,
            accelerate = accelerate,
            contentType = contentType,
            metadata = metadata,
            sse = sse,
            stallTimeout = stallTimeout,
            source = bytes.released(),
            partSize = partSize
        )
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
     * inspected again before each part's attempt and before the Complete, as uploadFile's file and uploadData's staged
     * copy are, but for a rebuilt upload's Complete of parts S3 already held; without, never.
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

    /**
     * uploadData's bytes, on a coordinator that keeps its records in memory and so stages nothing (§5.15, G9); [data]
     * is null in the source an ended upload keeps.
     */
    class OfBytes private constructor(override val size: Long, val data: ByteArray?) : PartSource {
        constructor(data: ByteArray) : this(data.size.toLong(), data)

        override fun body(offset: Long, length: Long): UploadBody =
            UploadBody.Bytes(checkNotNull(data) { "An ended upload sends no part." }, offset.toInt(), length.toInt())

        /** This source without its array, for an upload that has ended. */
        fun released(): OfBytes = OfBytes(size, null)

        override fun toString(): String = "OfBytes($size bytes)"
    }
}
