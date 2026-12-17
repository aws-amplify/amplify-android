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

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.abortMultipartUpload
import aws.sdk.kotlin.services.s3.completeMultipartUpload
import aws.sdk.kotlin.services.s3.createMultipartUpload
import aws.sdk.kotlin.services.s3.headObject
import aws.sdk.kotlin.services.s3.listParts
import aws.sdk.kotlin.services.s3.model.CompletedMultipartUpload
import aws.sdk.kotlin.services.s3.model.CompletedPart as SdkCompletedPart
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.sdk.kotlin.services.s3.model.GetObjectResponse
import aws.sdk.kotlin.services.s3.model.ListPartsResponse
import aws.sdk.kotlin.services.s3.model.ServerSideEncryption
import aws.sdk.kotlin.services.s3.putObject
import aws.sdk.kotlin.services.s3.uploadPart
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.io.SdkBuffer
import aws.smithy.kotlin.runtime.io.SdkSource
import aws.smithy.kotlin.runtime.time.epochMilliseconds
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.internal.client.BucketResolver
import com.amplifyframework.storage.s3.client.internal.client.SdkClientCache
import com.amplifyframework.storage.s3.client.internal.coordinator.CoordinatorErrors
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.withContext

/**
 * The transfer engine's requests through the SDK (§5.6), on [clients]' transfer clients, copies of the root with one
 * attempt per call (D41). A data request (PutObject, UploadPart, GetObject) goes on a data client, which counts an
 * upload's bytes and logs nothing, through S3 Transfer Acceleration when its target says so, after D33's name check; a
 * control request (Create, Complete, Abort, ListParts, HeadObject) on a control client, which logs as `configureClient`
 * says and is never accelerated. Every request is signed when sent; nothing is presigned. Below a call only OkHttp
 * sends a request again, as [TransferTransport] says: after a stale pooled connection, or once more after a 408 that
 * asks for no wait, a 503 with `Retry-After: 0` or a 421 on a coalesced HTTP/2 connection. Before sending, it refuses
 * headers it can't carry (validation), D33's buckets (configuration) and a content length that isn't its body's (a
 * machine's bug); after, a failure is thrown as the SDK threw it, for the retry policy, and a Create, a part or a
 * Complete answered without its upload ID or ETag is one of [TransportErrors]. [openFile] opens an upload's file; a
 * test seam.
 */
internal class SdkTransport(
    private val clients: SdkClientCache,
    private val openFile: (File) -> RandomAccessFile = { RandomAccessFile(it, "r") }
) : TransferTransport {
    override suspend fun putObject(request: PutRequest, body: UploadBody, counter: ProgressCounter): PutOutcome {
        checkLength(request.contentLength, body)
        UploadHeaders.failure(request.metadata, request.contentType, request.sse)?.let { throw it }
        val client = dataClient(request.target)
        val response = withSink(counter) {
            client.putObject {
                bucket = request.target.scope.bucket
                key = request.target.key
                contentType = UploadHeaders.contentType(request.contentType)
                metadata = UploadHeaders.encoded(request.metadata)
                serverSideEncryption = request.sse?.algorithm()
                ssekmsKeyId = request.sse?.keyId
                contentLength = request.contentLength
                this.body = body.toByteStream(openFile)
            }
        }
        return PutOutcome(response.eTag, response.versionId)
    }

    override suspend fun uploadPart(request: PartRequest, body: UploadBody, counter: ProgressCounter): String {
        checkLength(request.contentLength, body)
        val client = dataClient(request.target)
        val response = withSink(counter) {
            client.uploadPart {
                bucket = request.target.scope.bucket
                key = request.target.key
                uploadId = request.uploadId
                partNumber = request.partNumber
                contentLength = request.contentLength
                this.body = body.toByteStream(openFile)
            }
        }
        val eTag = response.eTag
        if (eTag.isNullOrEmpty()) throw TransportErrors.missingPartETag()
        return eTag
    }

    override suspend fun getObject(request: GetRequest, sink: DownloadSink, counter: ProgressCounter): GetOutcome {
        val client = dataClient(request.target)
        val input = GetObjectRequest {
            bucket = request.target.scope.bucket
            key = request.target.key
            range = request.range?.header()
            ifMatch = request.ifMatch
        }
        return withSink(counter) { progress ->
            client.getObject(input) { response ->
                val received = response.toObjectResponse(progress.status)
                counter.respond(received)
                // The sink's own I/O, as its writes are: the local file's (§5.7 step 7).
                try {
                    sink.respond(received)
                } catch (e: IOException) {
                    throw CoordinatorErrors.sinkFailed(e)
                }
                // Kept in the sink, so a stop that lands while the SDK closes the response still returns it (T7).
                GetOutcome(received, copyBody(response.body, sink, counter)).also { progress.result = Returned(it) }
            }
        }
    }

    override suspend fun createMultipartUpload(request: CreateRequest): String {
        UploadHeaders.failure(request.metadata, request.contentType, request.sse)?.let { throw it }
        val response = controlClient(request.target).createMultipartUpload {
            bucket = request.target.scope.bucket
            key = request.target.key
            contentType = UploadHeaders.contentType(request.contentType)
            metadata = UploadHeaders.encoded(request.metadata)
            serverSideEncryption = request.sse?.algorithm()
            ssekmsKeyId = request.sse?.keyId
        }
        val uploadId = response.uploadId
        if (uploadId.isNullOrEmpty()) throw TransportErrors.missingUploadId()
        return uploadId
    }

    override suspend fun completeMultipartUpload(request: CompleteRequest): CompleteOutcome {
        val response = controlClient(request.target).completeMultipartUpload {
            bucket = request.target.scope.bucket
            key = request.target.key
            uploadId = request.uploadId
            // In number order, which S3 requires, whatever order the parts were given in.
            multipartUpload = CompletedMultipartUpload {
                parts = request.parts.sortedBy { it.number }.map { part ->
                    SdkCompletedPart {
                        partNumber = part.number
                        eTag = part.eTag
                    }
                }
            }
        }
        // An empty 200 deserializes to a result without an ETag (spike J4 1o), and S3 answers 200 before it completes
        // the upload, so one whose ETag is missing or empty names no object (Swift's 107f92dfc).
        val eTag = response.eTag
        if (eTag.isNullOrEmpty()) throw TransportErrors.completedWithoutETag()
        return CompleteOutcome(eTag, response.versionId)
    }

    override suspend fun abortMultipartUpload(request: AbortRequest) {
        controlClient(request.target).abortMultipartUpload {
            bucket = request.target.scope.bucket
            key = request.target.key
            uploadId = request.uploadId
        }
    }

    // Never the SDK's listPartsPaginated, which pages forever on a truncated page without a marker (spike J4), and no
    // max-parts: S3's default, 1,000, is also its most.
    override suspend fun listParts(request: ListPartsRequest, marker: Int?): PartsPage {
        val response = controlClient(request.target).listParts {
            bucket = request.target.scope.bucket
            key = request.target.key
            uploadId = request.uploadId
            partNumberMarker = marker?.toString()
        }
        return response.toPartsPage()
    }

    override suspend fun headObject(request: HeadRequest): HeadOutcome {
        val response = controlClient(request.target).headObject {
            bucket = request.target.scope.bucket
            key = request.target.key
        }
        // A header S3 didn't send is null, the size included, as in Swift.
        return HeadOutcome(
            response.contentLength,
            response.eTag,
            response.lastModified?.epochMilliseconds,
            response.versionId
        )
    }

    // PutObject, UploadPart and GetObject: accelerated when the target says so, once D33's check passes.
    private fun dataClient(target: ObjectTarget): S3Client {
        if (target.accelerate) BucketResolver.checkAcceleration(target.scope.bucket)
        return clients.dataClient(target.scope.region, target.accelerate)
    }

    // Create, Complete, Abort, ListParts and HeadObject: never accelerated (D33).
    private fun controlClient(target: ObjectTarget): S3Client = clients.controlClient(target.scope.region)
}

/**
 * Swift's errors for a 2xx without what its call exists for (spike J4), none naming a key: a Create's or a part's is
 * unknown, so the request fails at once, with no cause; a Complete's is a response that couldn't be read, so its own
 * count sends it again. Any other call reads what came: a listed part without its number or ETag is dropped, so the
 * upload sends it again, and any other field S3 didn't send is null.
 */
internal object TransportErrors {
    /** A CreateMultipartUpload 2xx without an upload ID, or with an empty one. */
    fun missingUploadId() = AmplifyS3UnknownException(
        "S3 created the multipart upload without returning its upload ID.",
        "Start the upload again."
    )

    /** An UploadPart 2xx without an ETag, or with an empty one. */
    fun missingPartETag() = AmplifyS3UnknownException(
        "S3 took a part of the upload without returning its ETag.",
        "Start the upload again."
    )

    /** A CompleteMultipartUpload 2xx without an ETag, or with an empty one (Swift's 107f92dfc). */
    fun completedWithoutETag() = CompletedWithoutETagException()
}

/**
 * A Complete's 2xx that names no object, as Swift's `CompletedWithoutETag`: S3 answers 200 before it has completed the
 * upload, and can still fail it after, so a body cut short, which the SDK reads as a result without an ETag, says
 * nothing about the object. As Swift reads it, inside its `ResponseDecodingError`, it is a response that couldn't be
 * read: the policy counts it as transient, on the Complete's own count, and the mapper gives it the unknown text that
 * says S3's response couldn't be read. If S3 did complete the upload meanwhile, the next Complete's `NoSuchUpload` goes
 * to HeadObject.
 */
internal class CompletedWithoutETagException :
    Exception("S3 answered CompleteMultipartUpload with a 2xx that names no object: its ETag is missing or empty.")

/**
 * Runs [call] with [counter]'s [ProgressSink] in its context, for the data clients' interceptor. A stopped
 * attempt's 2xx wins (T7): `withContext`, and the SDK's own scope before it, end a call whose coroutine was cancelled
 * after its 2xx came with the cancellation, so the value [call] returned, else the one the interceptor or [call]
 * recorded in the sink, is returned. A call that got neither rethrows.
 */
internal suspend fun <T> withSink(counter: ProgressCounter, call: suspend (ProgressSink) -> T): T {
    val sink = ProgressSink(counter)
    var returned: Returned<T>? = null
    try {
        withContext(sink) { returned = Returned(call(sink)) }
    } catch (e: CancellationException) {
        // The sink holds only what its call returns: an upload's response, recorded by the interceptor, or a download's
        // outcome, recorded by getObject.
        @Suppress("UNCHECKED_CAST")
        (returned ?: sink.result as Returned<T>?)?.let { return it.value }
        throw e
    }
    return checkNotNull(returned).value
}

// A call's value, so a null value and no value differ.
internal class Returned<T>(val value: T)

// A request's length and its body's must agree, else OkHttp fails the request mid-body; a machine's bug, never sent.
private fun checkLength(contentLength: Long, body: UploadBody) {
    require(contentLength == body.length) { "A request's content length differs from its body's." }
}

/**
 * The body as the SDK sends it: a file region read in place each time it is sent, through [openFile]; a whole array as
 * `ByteStream.fromBytes`; an array's region as a replayable source over it. A file gone since the inspection fails with
 * its `FileNotFoundException` as soon as the SDK opens the body (§5.7 step 5), where the SDK's own file sources check
 * that the file exists first and fail with an `IllegalArgumentException` naming its path.
 */
internal fun UploadBody.toByteStream(openFile: (File) -> RandomAccessFile = { RandomAccessFile(it, "r") }): ByteStream =
    when (this) {
        is UploadBody.FileRegion -> FileRegionStream(file, start, length, openFile)
        is UploadBody.Bytes ->
            if (offset == 0 && size == data.size) ByteStream.fromBytes(data) else ArrayRegionStream(data, offset, size)
    }

// [length] bytes of [file] from [start], read afresh each time they are sent. The SDK opens a body over 1 MiB when it
// signs it, which OkHttp may never send (a refusal before 100 Continue, a failed connection, a stop), so opening checks
// that the file is there and holds no handle: a source opens the file at its first read, and its close closes it.
private class FileRegionStream(
    private val file: File,
    private val start: Long,
    private val length: Long,
    private val openFile: (File) -> RandomAccessFile
) : ByteStream.SourceStream() {
    override val contentLength: Long = length

    override val isOneShot: Boolean = false

    override fun readFrom(): SdkSource {
        openFile(file).close()
        return FileRegionSource()
    }

    private inner class FileRegionSource : SdkSource {
        private var opened: RandomAccessFile? = null
        private var left = length
        private val chunk by lazy(LazyThreadSafetyMode.NONE) {
            ByteArray(minOf(length, FILE_CHUNK.toLong()).toInt().coerceAtLeast(1))
        }

        override fun read(sink: SdkBuffer, limit: Long): Long {
            if (left == 0L) return -1
            val read = (opened ?: open()).read(chunk, 0, minOf(limit, left, chunk.size.toLong()).toInt())
            // Cut or replaced since its inspection: a failure with no response, where an aws-chunked body, whose length
            // OkHttp doesn't check, would end as a whole one; the next attempt's inspection finds the change.
            if (read == -1) throw EOFException("The file ended before its region did.")
            sink.write(chunk, 0, read)
            left -= read
            return read.toLong()
        }

        private fun open(): RandomAccessFile = openFile(file).also { handle ->
            try {
                handle.seek(start)
            } catch (e: IOException) {
                handle.close()
                throw e
            }
            opened = handle
        }

        override fun close() {
            opened?.close()
            opened = null
        }
    }
}

// A file region's read size, as the copy loop's.
private const val FILE_CHUNK = 64 * 1024

// Bytes offset until offset + size of data, read in place, from the start each time they are sent.
private class ArrayRegionStream(private val data: ByteArray, private val offset: Int, private val size: Int) :
    ByteStream.SourceStream() {
    override val contentLength: Long = size.toLong()

    override val isOneShot: Boolean = false

    override fun readFrom(): SdkSource = object : SdkSource {
        private var position = offset

        override fun read(sink: SdkBuffer, limit: Long): Long {
            val left = offset + size - position
            if (left == 0) return -1
            val count = minOf(limit, left.toLong()).toInt()
            sink.write(data, position, count)
            position += count
            return count.toLong()
        }

        override fun close() = Unit
    }
}

// S3's names for the two algorithms.
private fun S3ServerSideEncryption.algorithm(): ServerSideEncryption = ServerSideEncryption.fromValue(algorithm)

/** The `Range` header for [this]: `bytes=first-last` or `bytes=first-`. */
internal fun S3ByteRange.header(): String = when (this) {
    is S3ByteRange.Closed -> "bytes=$first-$last"
    is S3ByteRange.From -> "bytes=$first-"
}

// What the download machine checks before the body; the status from the interceptor, else what Content-Range implies.
private fun GetObjectResponse.toObjectResponse(status: Int?): ObjectResponse = ObjectResponse(
    status = status ?: if (contentRange != null) PARTIAL_CONTENT else OK,
    eTag = eTag,
    versionId = versionId,
    contentLength = contentLength,
    contentRange = parseContentRange(contentRange),
    lastModifiedMs = lastModified?.epochMilliseconds,
    contentType = contentType,
    metadata = metadata.orEmpty()
)

private const val OK = 200
private const val PARTIAL_CONTENT = 206

// RFC 9110's byte range: "bytes first-last/size", the size "*" when unknown.
private val contentRangePattern = Regex("^bytes (\\d+)-(\\d+)/(\\d+|\\*)$")

/** A `Content-Range` header's range; null for none, or for one that isn't a byte range in order. */
internal fun parseContentRange(header: String?): ContentRange? {
    val match = header?.let(contentRangePattern::matchEntire) ?: return null
    val (first, last, size) = match.destructured
    val firstByte = first.toLongOrNull() ?: return null
    val lastByte = last.toLongOrNull() ?: return null
    if (lastByte < firstByte) return null
    val total = if (size == "*") null else size.toLongOrNull() ?: return null
    return ContentRange(firstByte, lastByte, total)
}

/**
 * One ListParts page as the pager reads it (spike J4, gate 4.10): its parts, none for a page without any; and the
 * marker the next page starts after, while there are more: while `IsTruncated` is true, or, without `IsTruncated`,
 * while an integer `NextPartNumberMarker` comes. That marker, else the page's highest part number; a marker that isn't
 * an integer counts as absent. As in Swift, a part without its number or ETag is dropped, so the upload sends it again,
 * one without its size is kept without one, and the page's upload ID isn't read.
 */
internal fun ListPartsResponse.toPartsPage(): PartsPage {
    val pageParts = parts.orEmpty()
    val listed = pageParts.mapNotNull { part ->
        val number = part.partNumber ?: return@mapNotNull null
        val eTag = part.eTag ?: return@mapNotNull null
        ListedPart(number, part.size, eTag)
    }
    val marker = nextPartNumberMarker?.toIntOrNull()
    val more = isTruncated ?: (marker != null)
    val next = if (more) marker ?: pageParts.mapNotNull { it.partNumber }.maxOrNull() else null
    return PartsPage(listed, next)
}
