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

import com.amplifyframework.storage.s3.client.AmplifyS3ValidationException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause

/**
 * downloadData's sink (D48): one array, made at the transfer's size once a response gives it, and kept across a pause;
 * grown by doubling while no response gives it, up to [MAXIMUM_SIZE]. Writes are positional; [truncate] sets how many
 * of its bytes count and keeps the array, and [force] cuts the array to them, which [data] then is, with no copy when
 * the response gave the size. A size above [MAXIMUM_SIZE], or an `OutOfMemoryError` where it allocates, is an
 * [AmplifyS3ValidationException] pointing to downloadFile, before any array of that size exists. One attempt writes at
 * a time (G10); [allocate] makes its arrays, a test seam. Once [discard]ed, it holds no array and takes no more bytes.
 */
internal class DataSink(private val allocate: (Int) -> ByteArray = ::ByteArray) : DownloadSink {
    // Guarded by this: the array, how many of its bytes count, from the transfer's first byte, and whether it let go.
    private var array = EMPTY
    private var length = 0
    private var discarded = false

    /** The data once [force] has cut the array to the bytes that count; null while it holds more. */
    val data: ByteArray?
        @Synchronized get() = array.takeIf { it.size == length }

    /**
     * Makes the array exactly [size] bytes, keeping the bytes that count below it, unless it is that size already.
     *
     * @throws AmplifyS3ValidationException for a size above [MAXIMUM_SIZE], before allocating, or when the array can't
     *   be allocated.
     */
    @Synchronized
    override fun reserve(size: Long) {
        require(size >= 0) { "A download's size can't be negative." }
        if (discarded) return
        if (size > MAXIMUM_SIZE) throw tooLarge(size)
        if (size.toInt() != array.size) array = resized(size.toInt())
    }

    /** Writes at [position], growing the array by doubling when it ends sooner; throws as [reserve] does. */
    @Synchronized
    override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
        if (discarded) return
        val end = position + length
        if (end > array.size) array = resized(grownSize(end), growing = true)
        buffer.copyInto(array, position.toInt(), offset, offset + length)
        if (end > this.length) this.length = end.toInt()
    }

    /** Counts only the first [size] bytes, keeping the array, so a resumed attempt writes over the rest. */
    @Synchronized
    override fun truncate(size: Long) {
        if (size < length) length = size.toInt()
    }

    /** Cuts the array to the bytes that count, which [data] then is; throws as [reserve] does. */
    @Synchronized
    override fun force() {
        if (array.size != length) array = resized(length)
    }

    /** Lets go of the array, which its transfer, ended without a result, never takes; later writes change nothing. */
    @Synchronized
    override fun discard() {
        discarded = true
        array = EMPTY
        length = 0
    }

    // A new array of [size] bytes, with the bytes that count below it; with none, the old one goes first, so a restart
    // for a version of another size never holds both. An OutOfMemoryError while [growing] names the bytes held.
    private fun resized(size: Int, growing: Boolean = false): ByteArray {
        if (length == 0) array = EMPTY
        val next = try {
            allocate(size)
        } catch (e: OutOfMemoryError) {
            throw if (growing) outOfMemoryGrowing(length.toLong(), e) else outOfMemory(size.toLong(), e)
        }
        val kept = minOf(length, size)
        array.copyInto(next, 0, 0, kept)
        length = kept
        return next
    }

    // Double, from one copy chunk, to at least [end], at most the largest array.
    private fun grownSize(end: Long): Int {
        if (end > MAXIMUM_SIZE) throw tooLarge(end)
        return maxOf(end, minOf(MAXIMUM_SIZE.toLong(), maxOf(array.size * 2L, COPY_CHUNK.toLong()))).toInt()
    }

    companion object {
        /** The most bytes one array holds on the JVM and on ART, `Int.MAX_VALUE − 8`: downloadData's most (D48). */
        const val MAXIMUM_SIZE = Int.MAX_VALUE - 8

        private val EMPTY = ByteArray(0)

        /** A download whose bytes are more than one array holds: [size] is the transfer's, a range's or the object's. */
        fun tooLarge(size: Long) = AmplifyS3ValidationException(
            "The download is $size bytes, more than the $MAXIMUM_SIZE bytes one ByteArray holds.",
            "Use downloadFile for an object this large, or download a bytesRange of it of at most $MAXIMUM_SIZE bytes."
        )

        /** The array for a download's [size] bytes could not be allocated; the cause is the error, redacted. */
        fun outOfMemory(size: Long, error: OutOfMemoryError) = AmplifyS3ValidationException(
            "The app's memory can't hold the download's $size bytes.",
            OUT_OF_MEMORY_SUGGESTION,
            RedactedCause(error)
        )

        /** The array of a download no response gave the size of could not grow past [held] bytes; as [outOfMemory]. */
        fun outOfMemoryGrowing(held: Long, error: OutOfMemoryError) = AmplifyS3ValidationException(
            "The app's memory can't hold the download past its first $held bytes.",
            OUT_OF_MEMORY_SUGGESTION,
            RedactedCause(error)
        )

        private const val OUT_OF_MEMORY_SUGGESTION =
            "Use downloadFile for an object this large, or download a smaller bytesRange of it."
    }
}
