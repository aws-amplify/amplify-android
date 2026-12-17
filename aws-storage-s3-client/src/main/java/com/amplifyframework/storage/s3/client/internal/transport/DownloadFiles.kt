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

import android.os.Build
import android.os.StatFs
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.Os
import android.system.StructStat
import androidx.annotation.RequiresApi
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.machines.DownloadDestination
import java.io.File
import java.io.IOException

/**
 * What downloadFile asks of the file system about its local file (§4.7, §5.15): blocking calls, for the coordinator's
 * blocking-I/O lane. Their errors name no path.
 */
internal interface DownloadFiles {
    /**
     * Checks [local] before a download's first request: its name is at most 255 bytes of UTF-8, its directory is
     * there, is a directory and the app can write to it, [local] itself isn't a directory, and a regular file there on
     * a file system with no block device, in a folder not the app's own, as a shared folder is from API 30, is one the
     * app may write. A symbolic link at [local] passes, as the move replaces the link.
     *
     * @throws AmplifyS3LocalFileException if any of these fails.
     */
    fun checkDestination(local: File)

    /** The bytes the app can still write on [directory]'s volume, cache it may clear included; null when unknown. */
    fun availableBytes(directory: File): Long?

    /**
     * Renames [partial] onto [local], in their one directory: one step, which replaces a file or a symbolic link there
     * and never a directory. Returns the file's size.
     *
     * @throws AmplifyS3LocalFileException if the rename fails, which leaves [local] as it was.
     */
    fun move(partial: File, local: File): Long
}

/**
 * The device's: `Os.stat`, `Os.lstat`, `Os.access` and `Os.rename`, whose errno values decide the error, and
 * `Os.getuid`, the app's [uid], which owns a folder of the app's own; the free space is `StatFs`'s available bytes, or,
 * from API 26, what the StorageManager [storage], looked up at the first free-space check, can allocate, if that is
 * more. The other functions are test seams.
 */
internal class AndroidDownloadFiles(
    storage: () -> StorageManager? = { null },
    private val stat: (String) -> StructStat = Os::stat,
    private val lstat: (String) -> StructStat = Os::lstat,
    private val access: (String, Int) -> Boolean = Os::access,
    private val rename: (String, String) -> Unit = Os::rename,
    private val statFs: (String) -> Long = { StatFs(it).availableBytes },
    private val uid: () -> Int = Os::getuid
) : DownloadFiles {
    private val storage: StorageManager? by lazy(storage)

    override fun checkDestination(local: File) {
        // Before any call: FUSE-BPF, from API 34, answers a longer name with ENOENT, not ENAMETOOLONG (spike S13, 1d).
        if (local.name.toByteArray(Charsets.UTF_8).size > DownloadDestination.MAXIMUM_NAME_BYTES) {
            throw DownloadFileErrors.nameTooLong()
        }
        // Only the root has no parent, and it is a directory.
        val directory = local.parentFile ?: throw DownloadFileErrors.directory()
        val status = try {
            stat(directory.path)
        } catch (e: ErrnoException) {
            throw when (e.errno) {
                ENOENT -> DownloadFileErrors.missingDirectory()
                ENOTDIR -> DownloadFileErrors.notADirectory()
                ENAMETOOLONG -> DownloadFileErrors.nameTooLong()
                else -> DownloadFileErrors.unwritable(e)
            }
        }
        if ((status.st_mode and S_IFMT) != S_IFDIR) throw DownloadFileErrors.notADirectory()
        val writable = try {
            access(directory.path, W_OK or X_OK)
        } catch (e: ErrnoException) {
            throw if (e.errno == ENAMETOOLONG) DownloadFileErrors.nameTooLong() else DownloadFileErrors.unwritable(e)
        }
        if (!writable) throw DownloadFileErrors.unwritable()
        // What is itself there, as rename sees it: a link is replaced, whatever it points to.
        val there = try {
            lstat(local.path)
        } catch (e: ErrnoException) {
            if (e.errno == ENOENT) return
            throw if (e.errno == ENAMETOOLONG) DownloadFileErrors.nameTooLong() else DownloadFileErrors.unwritable(e)
        }
        val type = there.st_mode and S_IFMT
        if (type == S_IFDIR) throw DownloadFileErrors.directory()
        // Another app's file in a shared folder, which the rename would refuse with EPERM once every byte is in (spike
        // S13, 1e). A block device's, or one in a folder of the app's own, as FUSE-BPF's Android/data is from API 34,
        // where access reads the file's own mode bits, is left to the rename, which replaces a read-only file there.
        if (type == S_IFREG && !isBlockBacked(there.st_dev) && status.st_uid != uid() && !mayWrite(local)) {
            throw DownloadFileErrors.notReplaceable()
        }
    }

    // Whether access(2) lets the app write [local]: EACCES or EPERM says no; any other answer is the rename's to give.
    private fun mayWrite(local: File): Boolean = try {
        access(local.path, W_OK)
    } catch (e: ErrnoException) {
        e.errno != EACCES && e.errno != EPERM
    }

    // The larger answer: StorageManager's keeps back the low-storage reserve, up to 500 MiB, which a download that fits
    // needn't leave, and StatFs's leaves out cache the system may clear.
    override fun availableBytes(directory: File): Long? {
        val free = try {
            statFs(directory.path)
        } catch (e: IllegalArgumentException) {
            // StatFs's statvfs failed, as for a directory that is gone.
            null
        }
        val manager = storage
        val allocatable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager != null) {
            allocatable(manager, directory)
        } else {
            null
        }
        return listOfNotNull(free, allocatable).maxOrNull()
    }

    override fun move(partial: File, local: File): Long {
        val size = partial.length()
        try {
            rename(partial.path, local.path)
        } catch (e: ErrnoException) {
            throw when (e.errno) {
                EISDIR, ENOTEMPTY, EEXIST -> DownloadFileErrors.directory()
                ENOTDIR -> DownloadFileErrors.notADirectory()
                ENAMETOOLONG -> DownloadFileErrors.nameTooLong()
                // A file there another app made, as in a shared folder during the download (spike S13, 1e); with none,
                // the directory refused the write.
                EPERM, EACCES ->
                    if (exists(local)) DownloadFileErrors.notReplaceable() else DownloadFileErrors.unwritable(e)
                ENOENT ->
                    if (local.parentFile?.exists() == false) {
                        DownloadFileErrors.missingDirectory()
                    } else {
                        DownloadFileErrors.moveFailed(e)
                    }
                else -> DownloadFileErrors.moveFailed(e)
            }
        }
        return size
    }

    // Whether lstat finds anything at [local], a link included.
    private fun exists(local: File): Boolean = try {
        lstat(local.path)
        true
    } catch (e: ErrnoException) {
        false
    }

    // What the app may allocate there, cache it can clear included; null for a volume StorageManager doesn't know.
    @RequiresApi(Build.VERSION_CODES.O)
    private fun allocatable(storage: StorageManager, directory: File): Long? = try {
        storage.getAllocatableBytes(storage.getUuidForPath(directory))
    } catch (e: IOException) {
        null
    }

    private companion object {
        // Linux's values, the same on every Android ABI; OsConstants' are read from native code at startup.
        const val EPERM = 1
        const val ENOENT = 2
        const val EACCES = 13
        const val EEXIST = 17
        const val ENOTDIR = 20
        const val EISDIR = 21
        const val ENAMETOOLONG = 36
        const val ENOTEMPTY = 39
        const val W_OK = 2
        const val X_OK = 1
        const val S_IFMT = 0xF000
        const val S_IFDIR = 0x4000
        const val S_IFREG = 0x8000
    }
}

/** The errors downloadFile's local file fails with; none names the file or its directory. */
internal object DownloadFileErrors {
    /** Nothing is at the local file's directory's path. */
    fun missingDirectory() = AmplifyS3LocalFileException(
        "The local file's directory does not exist.",
        "Create the directory, or pass a local file in one that exists, then start the download again."
    )

    /** Something other than a directory is at the local file's directory's path, or on the way to it. */
    fun notADirectory() = AmplifyS3LocalFileException(
        "The local file's directory is not a directory.",
        "Pass a local file in a directory that exists, then start the download again."
    )

    /** The app can't write to the local file's directory, or can't read what is there. */
    fun unwritable(cause: Throwable? = null) = AmplifyS3LocalFileException(
        "The app can't write to the local file's directory.",
        "Pass a local file in a directory the app can write to, such as context.filesDir, then start the download " +
            "again.",
        cause?.let(::RedactedCause)
    )

    /** The local file's name, or its path, is longer than the file system takes: ENAMETOOLONG. */
    fun nameTooLong() = AmplifyS3LocalFileException(
        "The local file's name or path is longer than the file system allows.",
        "Pass a local file whose name is at most 255 bytes in UTF-8, then start the download again."
    )

    /** A directory is at the local file's path. */
    fun directory() = AmplifyS3LocalFileException(
        "The local file is a directory, which a download doesn't replace.",
        "Pass the path of a file to write, then start the download again."
    )

    /** A file at the local file's path that the app may not replace, as another app's in a shared folder. */
    fun notReplaceable() = AmplifyS3LocalFileException(
        "The local file exists, and the app isn't allowed to replace it.",
        "Pass a new name, or a file this app created, then start the download again."
    )

    /**
     * The local file's folder refuses a new file of the partial's name, as from API 30 a shared folder does one with a
     * character FAT doesn't allow, and a shared media folder one not of its media type.
     */
    fun refusedName() = AmplifyS3LocalFileException(
        "The local file's folder doesn't accept a file with this name.",
        "Use a name without \" * : < > ? \\ | or control characters, and in a shared media folder such as Pictures " +
            "one of the folder's media type, such as .jpg; or download to app storage, then start the download again."
    )

    /** The rename onto the local file failed for another reason, the file system's error underneath. */
    fun moveFailed(cause: Throwable) = AmplifyS3LocalFileException(
        "The downloaded file could not be moved to the local file.",
        "Check that the app can write to the local file's directory and that the device has free storage, then " +
            "start the download again.",
        RedactedCause(cause)
    )
}
