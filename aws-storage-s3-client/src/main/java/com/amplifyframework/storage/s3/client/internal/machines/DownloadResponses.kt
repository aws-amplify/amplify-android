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

import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.internal.policy.plusSaturating
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import kotlin.time.Instant

/** The first byte the range asks for. */
internal val S3ByteRange.firstByte: Long
    get() = when (this) {
        is S3ByteRange.Closed -> first
        is S3ByteRange.From -> first
    }

/**
 * The bytes a closed range holds, at most `Long.MAX_VALUE`; null for a range from an offset, whose size only S3's
 * response gives, and for one the download refuses.
 */
internal val S3ByteRange.size: Long?
    get() = (this as? S3ByteRange.Closed)?.takeIf { it.first >= 0 && it.last >= it.first }
        ?.let { (it.last - it.first).plusSaturating(1) }

/** The rest of the range once its first [kept] bytes are held. */
internal fun S3ByteRange.after(kept: Long): S3ByteRange = when (this) {
    is S3ByteRange.Closed -> S3ByteRange.Closed(first.plusSaturating(kept), last)
    is S3ByteRange.From -> S3ByteRange.From(first.plusSaturating(kept))
}

/** The bytes the body holds: its `Content-Length`, else its `Content-Range`'s; null when the response says neither. */
internal val ObjectResponse.bodyLength: Long?
    get() = contentLength ?: contentRange?.let { it.last - it.first + 1 }

/** Whether a body of [bytes] is as long as the response says; any is for a 206 without `Content-Range`, as in Swift. */
internal fun ObjectResponse.holdsBody(bytes: Long): Boolean =
    (status == PARTIAL_CONTENT && contentRange == null) || bodyLength.let { it == null || it == bytes }

/**
 * The object the response describes, read as getProperties reads a HeadObject's: its ETag, version ID, content type and
 * metadata as S3 sends them, and the whole object's size, from a 206's `Content-Range`, else a 200's `Content-Length`.
 */
internal fun ObjectResponse.toItem(key: String) = S3Item(
    path = key,
    size = if (status == PARTIAL_CONTENT) contentRange?.size else contentLength,
    lastModified = lastModifiedMs?.let { Instant.fromEpochMilliseconds(it) },
    eTag = eTag,
    contentType = contentType,
    metadata = metadata,
    versionId = versionId
)

/** What a download attempt's 2xx is to its transfer, whose bytes count from its range's first byte (§5.14). */
internal sealed interface Placement {
    /** The body's first byte is the transfer's byte [base]. */
    data class At(val base: Long) : Placement

    /** An ETag other than the one the attempt sent as `If-Match`: the object changed. */
    data object OtherVersion : Placement

    /**
     * Not the transfer's bytes from where the attempt asked: another first or last byte, more than a resumed range
     * holds, or a range's whole object.
     */
    data object Misplaced : Placement
}

/**
 * Where [response], the 2xx of an attempt that kept [from] bytes and asked for [asked] with `If-Match` [ifMatch], puts
 * its body in the transfer, which [wholeObject] says asks for no range, and whose resumed range holds at most [limit]
 * bytes, when known; the download machine and the attempt's sink both read it, so what one takes the other writes
 * (G10).
 * - An attempt that asks for no range, a whole object's first, takes any 2xx at 0, as Swift's new download without a
 *   range does.
 * - A 206 is at [from] if its `Content-Range` starts at the byte asked for and ends at the transfer's last byte the
 *   object has; one without a `Content-Range` is taken, unchecked, as Swift's holdsBytes takes a response that says
 *   too little to check. Neither is placed if its body's length would take the transfer past [limit], as Swift cancels
 *   a resumed task that reports more than its resumedRangeLimit.
 * - Any other 2xx is the whole object, from its byte 0: at 0 for a first attempt that asked from the object's byte 0,
 *   if the object ends where the range does, and for a resumed attempt of a whole object, whose first [from] bytes are
 *   then the kept ones again, as its ETag is the pin's.
 */
internal fun placement(
    response: ObjectResponse,
    asked: S3ByteRange?,
    ifMatch: String?,
    from: Long,
    wholeObject: Boolean,
    limit: Long?
): Placement {
    if (ifMatch != null && response.eTag != ifMatch) return Placement.OtherVersion
    if (asked == null) return Placement.At(0)
    val first = asked.firstByte
    val last = (asked as? S3ByteRange.Closed)?.last
    if (response.status == PARTIAL_CONTENT) {
        val fits = limit == null || response.bodyLength.let { it == null || from.plusSaturating(it) <= limit }
        val range = response.contentRange ?: return if (fits) Placement.At(from) else Placement.Misplaced
        // The last byte the transfer wants that the object has; unknown for a size of "*".
        val lastByte = range.size?.let { size -> minOf(last ?: Long.MAX_VALUE, size - 1) }
        val holds = fits && range.first == first && (lastByte == null || range.last == lastByte)
        return if (holds) Placement.At(from) else Placement.Misplaced
    }
    val size = response.contentLength
    return when {
        from == 0L && first == 0L && (last == null || size == null || last >= size - 1) -> Placement.At(0)
        from > 0 && wholeObject -> Placement.At(0)
        else -> Placement.Misplaced
    }
}

private const val PARTIAL_CONTENT = 206
