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
package com.amplifyframework.storage.s3.client.internal.transport

import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import java.io.File

/**
 * The transfer engine's S3 requests, one SDK call per attempt: one per client context. Below a call only OkHttp sends
 * a request again, a bodiless or replayable one: on a new connection when a pooled one fails (spike J2), or once more
 * after a 408 that asks for no wait, a 503 with `Retry-After: 0` or a 421 on a coalesced HTTP/2 connection. Before
 * sending, a call refuses what it can't send: headers it can't carry (`AmplifyS3ValidationException`), acceleration for
 * a bucket that can't have it (`AmplifyS3ConfigurationException`, D33), and a content length that isn't its body's
 * (`IllegalArgumentException`, a machine's bug). Any other failure is thrown as it is, for the retry policy to
 * classify, with two exceptions: an `IOException` from [DownloadSink.respond] or [DownloadSink.write] is the local
 * file's, so [getObject] throws it as an `AmplifyS3LocalFileException`, as the effect does for the sink's cut and force
 * (§5.7 step 7); and a 2xx without what its call exists for is Swift's error for it (spike J4): a Create without an
 * upload ID, or a part without an ETag, an `AmplifyS3UnknownException`, which fails its request at once, and a Complete
 * without an ETag a response that couldn't be read, which its own count sends again (Swift's 107f92dfc). Any other 2xx
 * is read as it came: a listed part without its number or ETag is dropped, so the upload sends it again, and any other
 * field S3 didn't send is null. Cancelling the calling coroutine cancels the call.
 */
internal interface TransferTransport {
    /** One PutObject of [body], counting the bytes sent into [counter]; S3's ETag and version ID. */
    suspend fun putObject(request: PutRequest, body: UploadBody, counter: ProgressCounter): PutOutcome

    /** One UploadPart of [body], counting the bytes sent into [counter]; the part's ETag. */
    suspend fun uploadPart(request: PartRequest, body: UploadBody, counter: ProgressCounter): String

    /**
     * One GetObject into [sink], reporting the response to [counter], then to [sink], before its body, then the bytes
     * it wrote; the attempt's first byte goes at [sink]'s position 0, so the effect gives it the attempt's sink, which
     * places the body by the response.
     */
    suspend fun getObject(request: GetRequest, sink: DownloadSink, counter: ProgressCounter): GetOutcome

    /** One CreateMultipartUpload; S3's upload ID. */
    suspend fun createMultipartUpload(request: CreateRequest): String

    /** One CompleteMultipartUpload, its parts in number order. */
    suspend fun completeMultipartUpload(request: CompleteRequest): CompleteOutcome

    /** One AbortMultipartUpload. */
    suspend fun abortMultipartUpload(request: AbortRequest)

    /** One ListParts page after [marker], the part number the last page ended at; null for the first. */
    suspend fun listParts(request: ListPartsRequest, marker: Int?): PartsPage

    /** One HeadObject of the object a multipart upload S3 no longer has would have made. */
    suspend fun headObject(request: HeadRequest): HeadOutcome
}

/**
 * Where a request goes: the scope's bucket and region, the object key, and whether a data request is accelerated,
 * which every caller states (D33); the transport ignores it for control requests.
 */
internal class ObjectTarget(val scope: ScopeKey, val key: String, val accelerate: Boolean) {
    override fun equals(other: Any?): Boolean =
        other is ObjectTarget && other.scope == scope && other.key == key && other.accelerate == accelerate

    override fun hashCode(): Int = (scope.hashCode() * 31 + key.hashCode()) * 31 + accelerate.hashCode()

    // Never the key (D25).
    override fun toString(): String = "ObjectTarget(${scope.hash16}, accelerate=$accelerate)"
}

/** A single-part upload: the content type, metadata and server-side encryption ride its headers (D16, D17). */
internal data class PutRequest(
    val target: ObjectTarget,
    val contentType: String?,
    val metadata: Map<String, String>,
    val sse: S3ServerSideEncryption?,
    val contentLength: Long
)

/** One part of multipart upload [uploadId]: no SSE, metadata or checksum. */
internal data class PartRequest(
    val target: ObjectTarget,
    val uploadId: String,
    val partNumber: Int,
    val contentLength: Long
)

/** A download attempt: [range] is the bytes still wanted, and [ifMatch] the ETag pinned by the first response. */
internal data class GetRequest(val target: ObjectTarget, val range: S3ByteRange?, val ifMatch: String?)

/** The start of a multipart upload, with what PutObject would carry but its length. */
internal data class CreateRequest(
    val target: ObjectTarget,
    val contentType: String?,
    val metadata: Map<String, String>,
    val sse: S3ServerSideEncryption?
)

/** The end of multipart upload [uploadId], naming every part in number order. */
internal data class CompleteRequest(val target: ObjectTarget, val uploadId: String, val parts: List<CompletedPart>)

/** A part as CompleteMultipartUpload names it. */
internal data class CompletedPart(val number: Int, val eTag: String)

/** The abort of multipart upload [uploadId]. */
internal data class AbortRequest(val target: ObjectTarget, val uploadId: String)

/** The parts S3 holds of multipart upload [uploadId], every page. */
internal data class ListPartsRequest(val target: ObjectTarget, val uploadId: String)

/** The headers of the object at [target]. */
internal data class HeadRequest(val target: ObjectTarget)

/** What PutObject made. */
internal data class PutOutcome(val eTag: String?, val versionId: String?)

/** What CompleteMultipartUpload made; the transport fails a 2xx without an ETag, which names no object. */
internal data class CompleteOutcome(val eTag: String?, val versionId: String?)

/** One ListParts page; [nextMarker] is null on the last. */
internal data class PartsPage(val parts: List<ListedPart>, val nextMarker: Int?)

/** A part S3 holds; [size] is null when ListParts didn't give it. */
internal data class ListedPart(val number: Int, val size: Long?, val eTag: String)

/** What HeadObject read; each field is null when S3 didn't send it. */
internal data class HeadOutcome(val size: Long?, val eTag: String?, val lastModifiedMs: Long?, val versionId: String?)

/** What a download's response said before its body: its status and the headers the download machine checks. */
internal data class ObjectResponse(
    val status: Int,
    val eTag: String?,
    val versionId: String?,
    val contentLength: Long?,
    /** `Content-Range`'s first byte, last byte and the object's size, for a 206. */
    val contentRange: ContentRange?,
    val lastModifiedMs: Long?,
    val contentType: String?,
    val metadata: Map<String, String>
)

/** A 206's `Content-Range: bytes first-last/size`; [size] is null for `*`. */
internal data class ContentRange(val first: Long, val last: Long, val size: Long?)

/** What GetObject came to: its response and the bytes its body wrote into the sink. */
internal data class GetOutcome(val response: ObjectResponse, val bytes: Long)

/** What an upload attempt sends: a region of a file, read in place, or of the array a memory-only upload holds. */
internal sealed interface UploadBody {
    /** How many bytes it sends. */
    val length: Long

    /** Bytes [start] to [endInclusive] of [file]; an empty file is `0` to `-1`. */
    class FileRegion(val file: File, val start: Long, val endInclusive: Long) : UploadBody {
        override val length: Long
            get() = endInclusive - start + 1

        // Never the path (D25).
        override fun toString(): String = "FileRegion($start..$endInclusive)"
    }

    /** [size] bytes of [data] from [offset]. */
    class Bytes(val data: ByteArray, val offset: Int, val size: Int) : UploadBody {
        override val length: Long
            get() = size.toLong()

        override fun toString(): String = "Bytes($offset+$size)"
    }
}

/**
 * Where a download's body goes: a partial file, or the array of a downloadData. Writes are positional, so a stray late
 * chunk rewrites the same pinned bytes (G10); every method blocks, so only the I/O dispatchers call them. An
 * `IOException` from any of them is the local file's failure, never the network's (§5.7 step 7).
 */
internal interface DownloadSink {
    /**
     * Writes [length] bytes of [buffer] from [offset] at [position], counted from this sink's first byte: the
     * transfer's for a partial file or array, the attempt's for the attempt's sink the transport is given.
     */
    fun write(position: Long, buffer: ByteArray, offset: Int, length: Int)

    /** Cuts the sink to [size] bytes, before an attempt that resumes from there. */
    fun truncate(size: Long)

    /** Makes every byte written so far durable: an fsync for a file, the array cut to them for a downloadData's. */
    fun force()

    /** Told the attempt's 2xx response before its body's first write, which the attempt's sink places by it (§5.14). */
    fun respond(response: ObjectResponse) = Unit

    /** Makes room for [size] bytes in all, the transfer's whole length as a response gives it: a downloadData's array. */
    fun reserve(size: Long) = Unit

    /** Lets go of what it holds once its transfer has ended without taking it: a downloadData's array. */
    fun discard() = Unit

    /** How many of its first [bytes] it still holds: fewer for a partial file something else cut or deleted. */
    fun holding(bytes: Long): Long = bytes

    /** Closes what the attempt or checkpoint that just ended opened, which the next opens again: a file's channel. */
    fun release() = Unit

    /**
     * Opens what an attempt writes before the attempt sends anything, so a refusal comes before any request: a partial
     * file, made if it isn't there.
     */
    fun open() = Unit
}
