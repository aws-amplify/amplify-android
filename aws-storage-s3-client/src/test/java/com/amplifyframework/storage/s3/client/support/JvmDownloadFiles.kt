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

import com.amplifyframework.storage.s3.client.internal.machines.DownloadDestination
import com.amplifyframework.storage.s3.client.internal.transport.DownloadFileErrors
import com.amplifyframework.storage.s3.client.internal.transport.DownloadFiles
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.util.concurrent.CopyOnWriteArrayList

/**
 * §7's Files seam for downloads: java.nio over a test's temporary directories, checked and renamed by the device's
 * rules (a name over 255 bytes, a missing directory, a file in its place, a directory at the local file, a rename that
 * replaces a file), with [available] as the free space the volume has, the fake StatFs, and a record of each call.
 * Permissions aren't checked here: a CI runner's root reads every directory as writable, and another app's file needs
 * another uid; the device's own class is tested over `Os` seams.
 */
internal class JvmDownloadFiles(
    /** What a free-space check answers; null, as when StatFs can't read the volume. */
    @Volatile var available: Long? = Long.MAX_VALUE
) : DownloadFiles {
    /** Every local file checked, oldest first. */
    val checked = CopyOnWriteArrayList<File>()

    /** Every directory whose free space was asked, oldest first. */
    val spaceAsked = CopyOnWriteArrayList<File>()

    /** Every rename asked for, partial to local, oldest first. */
    val moves = CopyOnWriteArrayList<Pair<File, File>>()

    override fun checkDestination(local: File) {
        checked += local
        if (local.name.toByteArray(Charsets.UTF_8).size > DownloadDestination.MAXIMUM_NAME_BYTES) {
            throw DownloadFileErrors.nameTooLong()
        }
        val directory = local.parentFile ?: throw DownloadFileErrors.directory()
        if (!directory.exists()) {
            // A file on the way to it is in the directory's place, as stat's ENOTDIR says.
            val nearest = generateSequence(directory.parentFile) { it.parentFile }.firstOrNull { it.exists() }
            val underAFile = nearest?.isFile == true
            throw if (underAFile) DownloadFileErrors.notADirectory() else DownloadFileErrors.missingDirectory()
        }
        if (!directory.isDirectory) throw DownloadFileErrors.notADirectory()
        if (Files.isDirectory(local.toPath(), LinkOption.NOFOLLOW_LINKS)) throw DownloadFileErrors.directory()
    }

    override fun availableBytes(directory: File): Long? {
        spaceAsked += directory
        return available
    }

    override fun move(partial: File, local: File): Long {
        moves += partial to local
        // rename(2) refuses a directory at the target, whatever the JVM's own move would do with an empty one.
        if (Files.isDirectory(local.toPath(), LinkOption.NOFOLLOW_LINKS)) throw DownloadFileErrors.directory()
        val size = partial.length()
        try {
            Files.move(partial.toPath(), local.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: NoSuchFileException) {
            throw if (local.parentFile?.exists() == false) {
                DownloadFileErrors.missingDirectory()
            } else {
                DownloadFileErrors.moveFailed(e)
            }
        } catch (e: IOException) {
            throw DownloadFileErrors.moveFailed(e)
        }
        return size
    }
}
