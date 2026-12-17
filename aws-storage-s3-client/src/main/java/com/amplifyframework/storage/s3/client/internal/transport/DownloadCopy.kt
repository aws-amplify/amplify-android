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

import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.io.SdkBuffer
import aws.smithy.kotlin.runtime.io.SdkByteReadChannel
import aws.smithy.kotlin.runtime.io.SdkSource
import com.amplifyframework.storage.s3.client.internal.coordinator.CoordinatorErrors
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The copy loop's read size: a cancel stops the loop within one read while bytes flow (§5.6, spike S10). */
internal const val COPY_CHUNK = 64 * 1024

/**
 * Copies a GetObject body into [sink] from its position 0, counting each chunk written into [counter], and returns the
 * bytes written; null, a body-less response, writes nothing. It checks for cancellation before each read, which
 * `writeToFile` doesn't (kotlin-sdk.md §1 fact 2). Where an `IOException` comes from decides what it is (§5.7, gate
 * 4.6): one from reading the body is the network's, thrown as it is, the SDK's own `EOFException` for a body cut short
 * over h2 included; one from [sink] is the local file's, an `AmplifyS3LocalFileException`. A read blocked on a stalled
 * body ends only at the engine's socket read timeout, about 30 s by default (spike S10).
 */
internal suspend fun copyBody(body: ByteStream?, sink: DownloadSink, counter: ProgressCounter): Long {
    val copy = Copy(sink, counter)
    when (body) {
        null -> Unit
        is ByteStream.Buffer -> copy.bytes(body.bytes())
        is ByteStream.SourceStream -> {
            val source = body.readFrom()
            try {
                copy.source(source)
            } catch (e: Throwable) {
                // Not `use`, which would attach a failed close raw to a public error (D25): the copy's failure decides.
                runCatching { source.close() }
                throw e
            }
            source.close()
        }
        is ByteStream.ChannelStream -> copy.channel(body.readFrom())
    }
    return copy.written
}

// One body's copy: a buffer the reads fill, and a chunk that each read is written to the sink through.
private class Copy(private val sink: DownloadSink, private val counter: ProgressCounter) {
    private val buffer = SdkBuffer()
    private val chunk = ByteArray(COPY_CHUNK)

    var written = 0L
        private set

    suspend fun source(source: SdkSource) {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (source.read(buffer, COPY_CHUNK.toLong()) == -1L) return
            drain()
        }
    }

    suspend fun channel(channel: SdkByteReadChannel) {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (channel.read(buffer, COPY_CHUNK.toLong()) == -1L) return
            drain()
        }
    }

    suspend fun bytes(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            currentCoroutineContext().ensureActive()
            val length = minOf(COPY_CHUNK, bytes.size - offset)
            write(bytes, offset, length)
            offset += length
        }
    }

    private fun drain() {
        while (buffer.size > 0) {
            val length = buffer.read(chunk, 0, minOf(buffer.size, COPY_CHUNK.toLong()).toInt())
            write(chunk, 0, length)
        }
    }

    private fun write(bytes: ByteArray, offset: Int, length: Int) {
        try {
            sink.write(written, bytes, offset, length)
        } catch (e: IOException) {
            throw CoordinatorErrors.sinkFailed(e)
        }
        written += length
        counter.add(length.toLong())
    }
}
