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

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * downloadFile's sink (§5.15): the partial [file] beside the local file, written at its positions through one channel,
 * opened at the first use and closed by [release] at the end of the attempt or checkpoint that opened it, so a paused
 * download holds no descriptor. [truncate] cuts only a file that is there, never making one; [holding] says how many
 * kept bytes the file still has; [force] is the fsync, which makes an empty file for an object with no byte. Once
 * [discard]ed it writes nothing more. Calls are serialized, so a checkpoint's fsync and the copy loop's writes take
 * turns. [open] opens the file for writing, making it if it isn't there; a test seam.
 */
internal class PartialFileSink(
    val file: File,
    private val open: (File) -> RandomAccessFile = { RandomAccessFile(it, "rw") }
) : DownloadSink {
    // Guarded by this: the open file, and whether the transfer let go of it.
    private var handle: RandomAccessFile? = null
    private var discarded = false

    @Synchronized
    override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
        if (discarded) return
        val channel = channel()
        val bytes = ByteBuffer.wrap(buffer, offset, length)
        var at = position
        while (bytes.hasRemaining()) at += channel.write(bytes, at)
    }

    @Synchronized
    override fun truncate(size: Long) {
        if (discarded || (handle == null && !file.exists())) return
        val channel = channel()
        if (channel.size() > size) channel.truncate(size)
    }

    @Synchronized
    override fun holding(bytes: Long): Long = minOf(bytes, handle?.channel?.size() ?: file.length())

    @Synchronized
    override fun force() {
        if (discarded) return
        val opened = handle == null
        try {
            channel().force(true)
        } finally {
            // A checkpoint after its attempt ended closes what it opened; one during an attempt leaves its channel.
            if (opened) release()
        }
    }

    @Synchronized
    override fun release() {
        try {
            handle?.close()
        } catch (e: IOException) {
            // A failed close loses nothing force() made durable, and the next use opens the file again.
        } finally {
            handle = null
        }
    }

    @Synchronized
    override fun discard() {
        discarded = true
        release()
    }

    private fun channel(): FileChannel = (handle ?: open(file).also { handle = it }).channel

    // Never the path (D25).
    override fun toString(): String = "PartialFileSink"
}
