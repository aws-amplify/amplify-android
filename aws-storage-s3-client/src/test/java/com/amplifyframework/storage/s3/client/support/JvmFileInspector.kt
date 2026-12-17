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

import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import com.amplifyframework.storage.s3.client.internal.transport.FileInspector
import com.amplifyframework.storage.s3.client.internal.transport.SourceVolume
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import com.amplifyframework.storage.s3.client.internal.transport.checkedReadable
import com.amplifyframework.storage.s3.client.internal.transport.isSameFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit

/**
 * §7's Files seam: the JVM's `unix:*` attributes, which open nothing, with fixed facts (gate 4.17): every file is on
 * [DEVICE], a block device, and on no removable volume, so the identity rule compares the inode and status-change time.
 * A macOS `unix:dev` would read as FUSE under Linux's decoding, and a CI runner's temporary directory may be on tmpfs.
 */
internal object JvmFileInspector : FileInspector {
    /** The device every identity has: 254:32, a block device's, as API 24's app storage was in spike S11. */
    const val DEVICE = 65_056L

    /** The API level the rule is applied for. */
    const val SDK_INT = 36

    override fun inspect(file: File): SourceIdentity {
        val attributes = try {
            Files.readAttributes(file.toPath(), "unix:*")
        } catch (e: NoSuchFileException) {
            throw UploadSourceErrors.missing(e)
        } catch (e: IOException) {
            throw UploadSourceErrors.unreadable(e)
        }
        return SourceIdentity(
            size = attributes.getValue("size") as Long,
            mtimeNs = (attributes.getValue("lastModifiedTime") as FileTime).to(TimeUnit.NANOSECONDS),
            ctimeNs = (attributes.getValue("ctime") as FileTime).to(TimeUnit.NANOSECONDS),
            inode = attributes.getValue("ino") as Long,
            device = DEVICE,
            mode = attributes.getValue("mode") as Int
        ).checkedReadable(file)
    }

    override fun isSameFile(stored: SourceIdentity, now: SourceIdentity, file: File): Boolean =
        stored.isSameFile(now, SDK_INT, SourceVolume.OTHER)
}
