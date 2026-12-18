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

import android.system.ErrnoException
import com.amplifyframework.storage.s3.client.internal.machines.PartialFileUnopenable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * downloadFile's sink (§5.15): the partial [file] beside the local file, written at its positions through one channel,
 * which each attempt [open]s before it sends anything, and [release] closes at the end of the attempt or checkpoint
 * that opened it, so a paused download holds no descriptor. [truncate] cuts only a file that is there, never making
 * one; [holding] says how many kept bytes the file still has; [force] is the fsync, which makes an empty file for an
 * object with no byte, its open refused as [open]'s is. Once [discard]ed it writes nothing more. Calls are serialized,
 * so a checkpoint's fsync and the copy loop's writes take turns. [openFile] opens the file for writing, making it if it
 * isn't there; a test seam.
 */
internal class PartialFileSink(
    val file: File,
    private val openFile: (File) -> RandomAccessFile = { RandomAccessFile(it, "rw") }
) : DownloadSink {
    // Guarded by this: the open file, and whether the transfer let go of it.
    private var handle: RandomAccessFile? = null
    private var discarded = false

    /**
     * Opens the file for writing, making it if it isn't there, so a refusal comes before any request (spike S13): one
     * of a new file, EPERM or EACCES as from API 30 a shared folder gives a name with a character FAT doesn't allow,
     * or a shared media folder one not of its media type, fails with [DownloadFileErrors.refusedName]; one of the file
     * there, as a device crash leaves a shared folder's partial with no owner, with [PartialFileUnopenable]; any other
     * failure is the IOException.
     */
    @Synchronized
    override fun open() {
        if (discarded) return
        refusableChannel()
    }

    /** A sink like this one, its [openFile] included, over [file], nothing opened: a download's next partial file's. */
    fun at(file: File) = PartialFileSink(file, openFile)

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

    // With no attempt's channel open, as for a rebuilt download whose checkpoint holds every byte, the fsync is the
    // first to open the file, which a device crash may have left unopenable (spike S13, 2b).
    @Synchronized
    override fun force() {
        if (discarded) return
        val opened = handle == null
        try {
            refusableChannel().force(true)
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

    private fun channel(): FileChannel = (handle ?: openFile(file).also { handle = it }).channel

    // The channel, its open refused with EPERM or EACCES as [open] says.
    private fun refusableChannel(): FileChannel = try {
        channel()
    } catch (e: FileNotFoundException) {
        // Android's open gives the errno as its FileNotFoundException's cause.
        val errno = (e.cause as? ErrnoException)?.errno
        if (errno != EPERM && errno != EACCES) throw e
        throw if (file.exists()) PartialFileUnopenable() else DownloadFileErrors.refusedName()
    }

    // Never the path (D25).
    override fun toString(): String = "PartialFileSink"

    private companion object {
        // Linux's values, the same on every Android ABI; OsConstants' are read from native code at startup.
        const val EPERM = 1
        const val EACCES = 13
    }
}
