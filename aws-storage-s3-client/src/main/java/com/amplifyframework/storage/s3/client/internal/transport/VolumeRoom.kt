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
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException

/**
 * The room on a volume, the one rule downloadFile's free-space check and uploadData's staging share (§5.15): `StatFs`'s
 * available bytes, or, from API 26, what the StorageManager [storage], looked up at the first check that asks it, says
 * the app can allocate there, if that is more. StorageManager's answer counts cache the system may clear but keeps back
 * the low-storage reserve, up to 500 MiB, which a write that fits needn't leave, and StatFs's leaves that cache out, so
 * the larger answer is Swift's room, the larger of the free bytes and what purging would make. Nothing allocates, so
 * only the system's own trim clears that cache, as free space falls; Swift's check makes no purge call either.
 * Blocking: for an effect's lane. [statFs] is a seam.
 */
internal class VolumeRoom(
    storage: () -> StorageManager? = { null },
    private val statFs: (String) -> Long = { StatFs(it).availableBytes }
) {
    private val storage: StorageManager? by lazy(storage)

    /**
     * The bytes the app can still write on [directory]'s volume, cache the system may clear included; null when
     * neither answers. StatFs's bytes alone answer once they cover [needed], as Swift reads its costlier figure only
     * when the free bytes fall short; with no [needed], both are read.
     */
    fun availableBytes(directory: File, needed: Long? = null): Long? {
        val free = try {
            statFs(directory.path)
        } catch (e: IllegalArgumentException) {
            // StatFs's statvfs failed, as for a directory that is gone.
            null
        }
        if (free != null && needed != null && free >= needed) return free
        // Below API 26 StorageManager has no answer, so it isn't looked up.
        val allocatable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            storage?.let { allocatable(it, directory) }
        } else {
            null
        }
        return listOfNotNull(free, allocatable).maxOrNull()
    }

    // What the app may allocate there, cache it can clear included; null for a volume StorageManager doesn't know.
    @RequiresApi(Build.VERSION_CODES.O)
    private fun allocatable(storage: StorageManager, directory: File): Long? = try {
        storage.getAllocatableBytes(storage.getUuidForPath(directory))
    } catch (e: IOException) {
        null
    }
}
