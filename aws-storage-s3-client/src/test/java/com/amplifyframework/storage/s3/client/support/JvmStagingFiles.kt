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

import com.amplifyframework.storage.s3.client.internal.transport.StagingFiles
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * §7's staging seam on the JVM, a fake StatFs and mkdir: each ask, numbered from 1, has room when what [answer] gives
 * it covers the bytes, plenty unless a test sets its own, and none is known when it gives null; each is recorded with
 * its directory and its bytes. A directory not yet there is made with `File.mkdirs`, unless a test sets the
 * [directoryFailure] its making throws, as a full device's ENOSPC.
 */
internal class JvmStagingFiles(
    @Volatile var directoryFailure: IOException? = null,
    @Volatile var answer: (ask: Int) -> Long? = { Long.MAX_VALUE }
) : StagingFiles {
    private val asks = CopyOnWriteArrayList<Pair<File, Long>>()

    /** The directory of each ask, oldest first. */
    val asked: List<File>
        get() = asks.map { it.first }

    /** The bytes each ask needed, oldest first. */
    val needed: List<Long>
        get() = asks.map { it.second }

    override fun hasRoom(directory: File, bytes: Long): Boolean? {
        asks += directory to bytes
        return answer(asks.size)?.let { it >= bytes }
    }

    override fun makeDirectory(directory: File) {
        if (directory.isDirectory) return
        directoryFailure?.let { throw it }
        if (!directory.mkdirs() && !directory.isDirectory) throw IOException("The staging directory could not be made.")
    }
}
