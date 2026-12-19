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

import android.os.StatFs
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.Os
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import kotlinx.coroutines.yield

/** How many bytes one staging step writes: 8 MiB, the step of Swift's copies and staging. */
internal const val STAGING_STEP = 8 * 1_024 * 1_024

/** What uploadData stages (§5.15): the app's array, or the stream the bridge stack's InputStream entry passes (D21). */
internal sealed interface StagingSource {
    /** Its bytes' count; null for a stream, whose end alone says it. */
    val size: Long?

    /** The app's array, read in place, never copied or written. */
    class Bytes(val data: ByteArray) : StagingSource {
        override val size: Long
            get() = data.size.toLong()

        override fun toString(): String = "Bytes(${data.size})"
    }

    /** A stream, read from where it stands to its end once its call has returned, and never closed. */
    class Stream(val stream: InputStream) : StagingSource {
        override val size: Long?
            get() = null

        override fun toString(): String = "Stream"
    }
}

/**
 * The transfer's staged file's name in the scope's staging directory, `<id>.data` (§5.11), each character but ASCII
 * letters, digits and `-` percent-encoded, as Swift names it, so no ID names a file elsewhere.
 */
internal fun TransferId.stagedFileName(): String {
    val name = value.encodeToByteArray().joinToString("") { byte ->
        val char = (byte.toInt() and 0xFF).toChar()
        if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char == '-') {
            char.toString()
        } else {
            "%" + (byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0')
        }
    }
    return "$name.data"
}

/** What staging asks of the file system besides its writes: blocking calls, for the effect's lane. */
internal interface StagingFiles {
    /**
     * Whether [directory]'s volume has room for [bytes] more, cache the system may clear counted, as downloadFile's
     * free-space check counts it; null when the volume reports nothing.
     */
    fun hasRoom(directory: File, bytes: Long): Boolean?

    /**
     * Makes [directory], and each parent it lacks, unless it is a directory already, as Swift's `createDirectory`.
     *
     * @throws IOException if it can't, with the file system's text, such as ENOSPC's on a device with no storage left.
     */
    fun makeDirectory(directory: File)
}

/**
 * The device's: room once [VolumeRoom]'s answer, the one downloadFile's free-space check reads, covers the bytes:
 * `StatFs`'s available bytes, or, from API 26, what the StorageManager [storage], looked up at the first check StatFs
 * can't pass, can allocate on the volume, if that is more. Nothing is allocated, so the system clears the cache it
 * counted only as free space falls, as Swift's check makes no purge call; a write's ENOSPC stays the backstop.
 * Directories are made with `Os.mkdir`, whose errno, unlike `File.mkdirs`' false, says a full device's ENOSPC.
 * [mkdir] and [statFs] are seams.
 */
internal class AndroidStagingFiles(
    storage: () -> StorageManager? = { null },
    private val mkdir: (String, Int) -> Unit = Os::mkdir,
    statFs: (String) -> Long = { StatFs(it).availableBytes }
) : StagingFiles {
    private val room = VolumeRoom(storage, statFs)

    override fun hasRoom(directory: File, bytes: Long): Boolean? =
        room.availableBytes(directory, needed = bytes)?.let { it >= bytes }

    override fun makeDirectory(directory: File) {
        if (directory.isDirectory) return
        directory.parentFile?.let(::makeDirectory)
        try {
            mkdir(directory.path, OWNER_ONLY)
        } catch (e: ErrnoException) {
            // EEXIST: a directory another staging made meanwhile, or a file in the way. The errno's text names no path.
            if (e.errno == EEXIST && directory.isDirectory) return
            throw IOException(e.message, e)
        }
    }

    private companion object {
        // Linux's value, the same on every Android ABI; OsConstants' are read from native code at startup.
        const val EEXIST = 17

        // rwx------, as File.mkdirs makes it under an app's umask.
        const val OWNER_ONLY = 0b111_000_000
    }
}

/**
 * Writes [source] to [file] in the scope's staging directory, which [files] makes if need be: [step] bytes at a time,
 * each step after [beforeStep] and a point where a cancel lands, so a staging no longer wanted stops before its next
 * step; then forces the file to storage, so no record names bytes that aren't there. [files] must find room for the
 * bytes, with no margin, as Swift's check has none: an array's once, before anything is written; a stream's for each
 * step, before its write. A file it doesn't finish, a cancelled one included, is deleted. Blocking: for the io lane.
 *
 * @throws AmplifyS3LocalFileException if the volume is short of room, the file system fails, the directory included,
 *   or the stream can't be read; a cancel's `CancellationException` once its file is deleted.
 */
internal suspend fun stageData(
    source: StagingSource,
    file: File,
    files: StagingFiles,
    step: Int = STAGING_STEP,
    beforeStep: suspend (written: Long) -> Unit = {}
): File {
    require(step > 0) { "A staging step writes at least one byte." }
    try {
        val directory = checkNotNull(file.parentFile)
        files.makeDirectory(directory)
        // Swift's best-effort check: a write's ENOSPC stays the backstop.
        source.size?.let { if (it > 0) requireRoom(files, directory, it) }
        RandomAccessFile(file, "rw").use { output ->
            output.setLength(0)
            when (source) {
                is StagingSource.Bytes -> writeArray(source.data, output, step, beforeStep)
                is StagingSource.Stream -> writeStream(source.stream, output, step, beforeStep) {
                    requireRoom(files, directory, it.toLong())
                }
            }
            output.channel.force(true)
        }
        return file
    } catch (e: Throwable) {
        file.delete()
        throw if (e is IOException) UploadDataErrors.stagingFailed(e) else e
    }
}

// Each step goes from the array itself: a FileChannel copies a heap buffer into a direct one of its size, which the
// writing thread then keeps, on Android on the Java heap.
private suspend fun writeArray(
    data: ByteArray,
    output: RandomAccessFile,
    step: Int,
    beforeStep: suspend (Long) -> Unit
) {
    var written = 0
    while (written < data.size) {
        beforeStep(written.toLong())
        yield()
        val count = minOf(step, data.size - written)
        output.write(data, written, count)
        written += count
    }
}

// Each step reads as much as it can of [step] bytes, checks the room for them, then writes them.
private suspend fun writeStream(
    stream: InputStream,
    output: RandomAccessFile,
    step: Int,
    beforeStep: suspend (Long) -> Unit,
    checkRoom: (Int) -> Unit
) {
    val buffer = ByteArray(step)
    var written = 0L
    while (true) {
        beforeStep(written)
        yield()
        val count = fill(stream, buffer)
        if (count == 0) return
        checkRoom(count)
        output.write(buffer, 0, count)
        written += count
        if (count < step) return
    }
}

// The stream's next bytes, as many as [buffer] holds unless it ends first; its failure is the app's stream's.
private fun fill(stream: InputStream, buffer: ByteArray): Int {
    var filled = 0
    while (filled < buffer.size) {
        val read = try {
            stream.read(buffer, filled, buffer.size - filled)
        } catch (e: IOException) {
            throw UploadDataErrors.streamUnreadable(e)
        }
        if (read < 0) break
        filled += read
    }
    return filled
}

// Room for [bytes] alone; a volume that reports nothing passes.
private fun requireRoom(files: StagingFiles, directory: File, bytes: Long) {
    if (files.hasRoom(directory, bytes) == false) throw UploadDataErrors.noRoom()
}

/** The errors uploadData's staging and its staged copy fail with, as Swift's name the data; none names a path. */
internal object UploadDataErrors {
    private const val START_AGAIN = "Start the upload again."
    private const val FREE_STORAGE = "Check that the device has free storage, then start the upload again."
    private const val NOT_WRITTEN = "The data to upload could not be written to the transfer's staging directory."

    /** The file system failed a step; [cause], redacted, is its error. */
    fun stagingFailed(cause: IOException) = AmplifyS3LocalFileException(
        NOT_WRITTEN,
        if (cause.isOutOfStorage()) FREE_STORAGE else START_AGAIN,
        RedactedCause(cause)
    )

    /** The volume reported less room than the bytes need: nothing was written. */
    fun noRoom() = AmplifyS3LocalFileException(NOT_WRITTEN, FREE_STORAGE)

    /** The app's stream failed as it was read; [cause], redacted, is what it threw. */
    fun streamUnreadable(cause: IOException) = AmplifyS3LocalFileException(
        "The stream to upload could not be read.",
        "Check that the stream can be read to its end, then start the upload again.",
        RedactedCause(cause)
    )

    /** A stream on a coordinator that keeps its records in memory, which stages nothing (G9); it wasn't read. */
    fun streamNotStaged() = AmplifyS3TransferException(
        "The stream could not be uploaded, since this bucket's transfers are kept in memory, which stages nothing.",
        "Read the stream into memory or into a file, then upload that instead."
    )

    /** The client's copy is gone, or something that isn't a regular file is in its place. */
    fun copyMissing(cause: Throwable? = null) =
        AmplifyS3LocalFileException("The client's copy of the data to upload is missing.", START_AGAIN, cause)

    /** The client's copy isn't the file the upload inspected first. */
    fun copyChanged() = AmplifyS3LocalFileException(
        "The client's copy of the data to upload changed after the upload started.",
        START_AGAIN
    )

    /** The app can't read the client's copy. */
    fun copyUnreadable(cause: Throwable?) =
        AmplifyS3LocalFileException("The client's copy of the data to upload could not be read.", START_AGAIN, cause)

    /**
     * [error], an inspection's or a request's failure of the staged copy, with the copy's texts and its redacted cause,
     * but none for an inspection that found the copy missing, as Swift's has none; a failure that isn't the file's
     * passes through.
     */
    fun ofStagedCopy(error: AmplifyS3Exception): AmplifyS3Exception = when (error.message) {
        changedText -> copyChanged()
        unreadableText -> copyUnreadable(error.cause)
        in missingTexts -> copyMissing()
        // The transport's file gone since its inspection, the only local-file error a request ends with.
        else -> if (error is AmplifyS3LocalFileException) copyMissing(error.cause) else error
    }

    private val missingTexts by lazy {
        listOf(UploadSourceErrors.missing(), UploadSourceErrors.directory(), UploadSourceErrors.notRegular())
            .map { it.message }
    }
    private val unreadableText by lazy { UploadSourceErrors.unreadable().message }
    private val changedText by lazy { UploadSourceErrors.changed().message }

    // ENOSPC or EDQUOT, by Android's errno text or the JVM's strerror, read and never shown.
    private fun IOException.isOutOfStorage(): Boolean = generateSequence<Throwable>(this) { it.cause }.take(8).any {
        val text = it.message.orEmpty()
        outOfStorage.any(text::contains)
    }

    private val outOfStorage = listOf("ENOSPC", "EDQUOT", "No space left on device", "Disk quota exceeded")
}
