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
package com.amplifyframework.storage.s3.client.support

import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3DownloadDataResult
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.coordinator.HandleRef
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferCoordinator
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.DownloadMachine
import com.amplifyframework.storage.s3.client.internal.transport.COPY_CHUNK
import com.amplifyframework.storage.s3.client.internal.transport.ContentRange
import com.amplifyframework.storage.s3.client.internal.transport.DataSink
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred

/** [size] seeded random bytes: no short period, so bytes at the wrong offset never match by chance. */
internal fun objectBytes(size: Int, seed: Int = 3): ByteArray = Random(seed).nextBytes(size)

/** S3's ETag of the object a test downloads, quotes included, and of the object that replaces it. */
internal const val ETAG_1 = "\"etag-1\""
internal const val ETAG_2 = "\"etag-2\""

/** A 200 that S3 sends for a whole object of [size] bytes. */
internal fun wholeObject(
    size: Long,
    eTag: String? = ETAG_1,
    contentLength: Long? = size,
    versionId: String? = null,
    lastModifiedMs: Long? = null,
    contentType: String? = null,
    metadata: Map<String, String> = emptyMap()
) = ObjectResponse(200, eTag, versionId, contentLength, null, lastModifiedMs, contentType, metadata)

/** A 206 that S3 sends for bytes [first] to [last] of an object of [size] bytes, "*" for null. */
internal fun partialObject(first: Long, last: Long, size: Long?, eTag: String? = ETAG_1) =
    ObjectResponse(206, eTag, null, last - first + 1, ContentRange(first, last, size), null, null, emptyMap())

/**
 * Answers a GetObject as the SDK transport does: [response] to the call's counter, then to its sink, then [body] into
 * the sink from position 0 in chunks of [chunk] bytes, each counted once written.
 */
internal fun serves(response: ObjectResponse, body: ByteArray, chunk: Int = COPY_CHUNK): Answer = {
    respond(response)
    write(body, 0, body.size, chunk)
    GetOutcome(response, body.size.toLong())
}

/**
 * As [serves], but holds after the first [before] bytes of [body] until [gate] opens. Cancelled there, it first writes
 * [stray] bytes more, as a copy loop's chunk that was being written when the cancel came would (G10), then ends.
 */
internal fun servesHeld(
    response: ObjectResponse,
    body: ByteArray,
    before: Int,
    gate: CompletableDeferred<Unit> = CompletableDeferred(),
    stray: Int = 0
): Answer = {
    respond(response)
    write(body, 0, before)
    try {
        gate.await()
    } catch (e: CancellationException) {
        write(body, before, minOf(body.size, before + stray))
        throw e
    }
    write(body, before, body.size)
    GetOutcome(response, body.size.toLong())
}

/** As [serves], but fails with [failure] after the first [before] bytes of [body], as a connection cut mid-body does. */
internal fun servesCut(response: ObjectResponse, body: ByteArray, before: Int, failure: Throwable): Answer = {
    respond(response)
    write(body, 0, before)
    throw failure
}

// What the SDK transport tells before a body: the counter first, then the sink, which places the body.
private fun FakeTransport.Call.respond(response: ObjectResponse) {
    checkNotNull(counter).respond(response)
    checkNotNull(sink).respond(response)
}

// Bytes [from] until [to] of [body], at their own positions in the attempt's sink, each chunk counted once written.
private fun FakeTransport.Call.write(body: ByteArray, from: Int, to: Int, chunk: Int = COPY_CHUNK) {
    var at = from
    while (at < to) {
        val length = minOf(chunk, to - at)
        checkNotNull(sink).write(at.toLong(), body, at, length)
        checkNotNull(counter).add(length.toLong())
        at += length
    }
}

/** A downloadData transfer submitted as the API submits one: its handle and operation, held by the test, and sink. */
internal class DownloadSubmitted(
    val id: TransferId,
    val handle: TransferHandle<S3DownloadDataResult>,
    val operation: S3Operation<S3DownloadDataResult>,
    val sink: DataSink
) {
    /** The tag of its [attempt]-th attempt. */
    fun tag(attempt: Int = 1) = AttemptTag(id, 0, attempt)
}

/**
 * Submits a downloadData transfer of [path], or of [range] of it, to [coordinator] as the API does: never persisted,
 * into [sink], with a handle and an operation of its own.
 */
internal fun EngineHarness.submitDownload(
    range: S3ByteRange? = null,
    path: S3Path = S3Path.fromString("public/video.mp4"),
    sink: DataSink = DataSink(),
    accelerate: Boolean = false,
    context: ServiceContext = this.context,
    coordinator: TransferCoordinator = this.coordinator
): DownloadSubmitted {
    val id = TransferId.random()
    val machine = DownloadMachine(id, path, coordinator.scope, accelerate, range, sink)
    val handle = TransferHandle<S3DownloadDataResult>(id, machine.progress, coordinator.control, delivery)
    val operation = S3Operation(handle)
    coordinator.submit(TransferRequest(id, null, machine, HandleRef.data(handle), operation, context))
    return DownloadSubmitted(id, handle, operation, sink)
}

/** The GetObject requests the transport was sent, oldest first. */
internal val FakeTransport.gets: List<GetRequest>
    get() = calls.filter { it.operation == FakeTransport.Operation.GET }.map { it.request as GetRequest }

/** A [DataSink] whose arrays the test keeps, in the order the sink made them, to see their sizes and their bytes. */
internal class RecordingSink {
    val arrays = CopyOnWriteArrayList<ByteArray>()
    val sink = DataSink { size -> ByteArray(size).also { arrays += it } }
}
