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

import android.annotation.SuppressLint
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.StructStat
import androidx.annotation.RequiresApi
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import java.io.File

/**
 * Reads an upload source's identity without opening it, so a named pipe can't block the caller (D47): a blocking call,
 * for the coordinator's blocking-I/O lane. Its errors name no path.
 */
internal interface FileInspector {
    /**
     * [file]'s identity, once it is found to be a regular file the app can read.
     *
     * @throws AmplifyS3LocalFileException if nothing is there, it is a directory or anything else that isn't a regular
     *   file, or the app can't read it.
     */
    fun inspect(file: File): SourceIdentity

    /**
     * [file]'s identity whatever it is, as startup cleanup checks it (§5.18): null when nothing is there; it throws
     * when the file can't be reached now. The default inspects it, so it finds no file missing.
     */
    fun attributes(file: File): SourceIdentity? = inspect(file)

    /**
     * Whether [file] is itself a directory, by `lstat`, so a symbolic link to one is not, as startup cleanup's sweep
     * asks before it deletes what one holds; false when nothing is there or it can't be read. The default says false,
     * so a sweep with it deletes no directory's entries.
     */
    fun isDirectoryItself(file: File): Boolean = false

    /** Whether [now], read from [file], is still the file [stored] identified, by [SourceIdentity.isSameFile]. */
    fun isSameFile(stored: SourceIdentity, now: SourceIdentity, file: File): Boolean
}

/**
 * The device's inspector: `Os.stat`, which follows a symbolic link as an open would, and `Os.lstat`, which doesn't;
 * [lstat] and [stat] are test seams.
 */
internal class AndroidFileInspector(
    private val lstat: (String) -> StructStat = Os::lstat,
    private val stat: (String) -> StructStat = Os::stat
) : FileInspector {
    override fun inspect(file: File): SourceIdentity {
        val status = try {
            stat(file.path)
        } catch (e: ErrnoException) {
            val missing = e.errno == ENOENT || e.errno == ENOTDIR
            throw if (missing) UploadSourceErrors.missing(e) else UploadSourceErrors.unreadable(e)
        }
        return identity(status).checkedReadable(file)
    }

    // Swift's attributes(of:): the same stat, without the readability check, which needs no open either.
    override fun attributes(file: File): SourceIdentity? {
        val status = try {
            stat(file.path)
        } catch (e: ErrnoException) {
            if (e.errno == ENOENT || e.errno == ENOTDIR) return null
            throw UploadSourceErrors.unreadable(e)
        }
        return identity(status)
    }

    // API 21's lstat, so the sweep needs no java.nio.file, which API 26 brings.
    override fun isDirectoryItself(file: File): Boolean = try {
        (lstat(file.path).st_mode and S_IFMT) == S_IFDIR
    } catch (e: ErrnoException) {
        false
    }

    private fun identity(status: StructStat) = SourceIdentity(
        size = status.st_size,
        mtimeNs = status.mtimeNs(),
        ctimeNs = status.ctimeNs(),
        inode = status.st_ino,
        device = status.st_dev,
        mode = status.st_mode
    )

    override fun isSameFile(stored: SourceIdentity, now: SourceIdentity, file: File): Boolean =
        stored.isSameFile(now, Build.VERSION.SDK_INT, SourceVolume.of(file.path))

    // Nanoseconds from API 27, where StructStat has them; whole seconds before, which every time then has (spike S11).
    private fun StructStat.mtimeNs(): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) nanos(this, modified = true) else st_mtime * NANOS

    private fun StructStat.ctimeNs(): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) nanos(this, modified = false) else st_ctime * NANOS

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    private fun nanos(status: StructStat, modified: Boolean): Long {
        val time = if (modified) status.st_mtim else status.st_ctim
        return time.tv_sec * NANOS + time.tv_nsec
    }

    private companion object {
        // Linux's errno values, the same on every Android ABI; OsConstants' are read from native code at startup.
        const val ENOENT = 2
        const val ENOTDIR = 20
    }
}

/**
 * [stored] is still the file when the case that applies, the first of these, says so (spike S11): a file that isn't
 * regular now, or whose size or modification time changed, has changed; on a removable volume (an SD card or a USB
 * drive, vfat or exFAT, whose inode numbers aren't kept on disk) size and time are all that is compared; a file on a
 * block device both times must also keep its inode and status-change time; a file on FUSE (MediaProvider's) from API
 * 30, on emulated shared storage, must keep its inode, which FUSE passes through from the file below; anywhere else
 * size and time decide. `st_dev` is never compared: FUSE devices change across reboots. The status-change time isn't
 * compared on FUSE, where MediaProvider's scans move it.
 */
internal fun SourceIdentity.isSameFile(now: SourceIdentity, sdkInt: Int, volume: SourceVolume): Boolean {
    if (!now.isRegularFile || now.size != size || now.mtimeNs != mtimeNs) return false
    if (volume == SourceVolume.REMOVABLE) return true
    return when {
        isBlockBacked(device) && isBlockBacked(now.device) -> now.inode == inode && now.ctimeNs == ctimeNs
        sdkInt >= FUSE_INODE_SDK && volume == SourceVolume.EMULATED -> now.inode == inode
        else -> true
    }
}

/**
 * The identity a record keeps of an upload's source, which has no mode: a regular file's, the only kind an upload
 * inspects and goes on with.
 */
internal fun storedIdentity(size: Long, mtimeNs: Long, ctimeNs: Long, inode: Long, device: Long) =
    SourceIdentity(size, mtimeNs, ctimeNs, inode, device, S_IFREG)

/** Whether it is a regular file: `S_ISREG` by its mask, so the JVM's tests need no `OsConstants`. */
internal val SourceIdentity.isRegularFile: Boolean
    get() = (mode and S_IFMT) == S_IFREG

/** Whether it is a directory: `S_ISDIR` by its mask. */
internal val SourceIdentity.isDirectory: Boolean
    get() = (mode and S_IFMT) == S_IFDIR

/**
 * Whether [device] is a block device's: its major number, decoded as bionic's `major()` does, isn't 0, which a FUSE or
 * sdcardfs mount has, with no device below it.
 */
internal fun isBlockBacked(device: Long): Boolean {
    val high = (device ushr MAJOR_HIGH_SHIFT) and MAJOR_HIGH_MASK
    val low = (device ushr MAJOR_LOW_SHIFT) and MAJOR_LOW_MASK
    return (high or low) != 0L
}

/** Where a path is, as the identity rule needs to know: from the path alone, so the rule runs off the device too. */
internal enum class SourceVolume {
    /** Emulated shared storage: `/storage/emulated/<user>/`, `/sdcard/` or `/storage/self/primary/`. */
    EMULATED,

    /** Another volume under `/storage/` or `/mnt/`, such as an SD card or a USB drive, but adopted storage. */
    REMOVABLE,

    /** App-private storage, adopted storage under `/mnt/expand/` (ext4 or f2fs on a block device), and the rest. */
    OTHER;

    companion object {
        private val emulatedUser = Regex("^/storage/emulated/\\d+/")

        // Prefixes that recognize a path the app passes; nothing is read or written at them.
        @SuppressLint("SdCardPath")
        private val emulatedLinks = listOf("/sdcard/", "/storage/self/primary/", "/mnt/sdcard/")

        // An SD card formatted as internal storage, where an app moved there keeps its private files.
        private const val ADOPTED = "/mnt/expand/"

        /** The volume [path], an absolute path, is on. */
        fun of(path: String): SourceVolume = when {
            emulatedUser.containsMatchIn(path) || emulatedLinks.any(path::startsWith) -> EMULATED
            path.startsWith(ADOPTED) -> OTHER
            path.startsWith("/storage/") || path.startsWith("/mnt/") -> REMOVABLE
            else -> OTHER
        }
    }
}

/** The errors an upload's source fails with when it is inspected; none names the file. */
internal object UploadSourceErrors {
    /** Nothing is at the path, or a part of it isn't a directory. */
    fun missing(cause: Throwable? = null) = AmplifyS3LocalFileException(
        "The file to upload is missing.",
        "Check that the file exists, then start the upload again.",
        cause?.let(::RedactedCause)
    )

    /** A directory is at the path. */
    fun directory() = AmplifyS3LocalFileException(
        "The file to upload is a directory, which can't be uploaded.",
        "Pass a file, then start the upload again."
    )

    /** Something else that isn't a regular file is at the path, such as a named pipe or a socket. */
    fun notRegular() = AmplifyS3LocalFileException(
        "The file to upload is not a regular file.",
        "Pass a regular file, such as one the app wrote, then start the upload again."
    )

    /** The app can't read the file. */
    fun unreadable(cause: Throwable? = null) = AmplifyS3LocalFileException(
        "The file to upload could not be read.",
        "Check that the app can read the file, then start the upload again.",
        cause?.let(::RedactedCause)
    )

    /** The file isn't the one the upload started with, by [SourceIdentity.isSameFile]. */
    fun changed() = AmplifyS3LocalFileException(
        "The file to upload changed after the upload started.",
        "Start the upload again once nothing is writing to the file."
    )
}

/**
 * This identity, if it is a regular file's that the app can read; `File.canRead` asks `access(2)`, which opens nothing.
 *
 * @throws AmplifyS3LocalFileException for a directory, anything else that isn't a regular file, or one the app can't
 *   read.
 */
internal fun SourceIdentity.checkedReadable(file: File): SourceIdentity {
    when {
        isDirectory -> throw UploadSourceErrors.directory()
        !isRegularFile -> throw UploadSourceErrors.notRegular()
        !file.canRead() -> throw UploadSourceErrors.unreadable()
    }
    return this
}

private const val NANOS = 1_000_000_000L

// From API 30, MediaProvider's FUSE (and FUSE-BPF) passes the lower file's inode through; before, the FUSE daemon
// numbers inodes per lookup (spike S11).
private const val FUSE_INODE_SDK = 30

// st_mode's file-type mask and two of its types, as Linux defines them.
private const val S_IFMT = 0xF000
private const val S_IFREG = 0x8000
private const val S_IFDIR = 0x4000

// bionic's major(): ((dev >> 32) & 0xfffff000) | ((dev >> 8) & 0xfff).
private const val MAJOR_HIGH_SHIFT = 32
private const val MAJOR_HIGH_MASK = 0xfffff000L
private const val MAJOR_LOW_SHIFT = 8
private const val MAJOR_LOW_MASK = 0xfffL
