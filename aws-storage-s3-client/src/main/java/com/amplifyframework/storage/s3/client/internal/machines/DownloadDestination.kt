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
package com.amplifyframework.storage.s3.client.internal.machines

import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.transport.DataSink
import com.amplifyframework.storage.s3.client.internal.transport.DownloadSink
import com.amplifyframework.storage.s3.client.internal.transport.PartialFileSink
import java.io.File

// A partial file's extension when its local file's name has none.
private const val PART_EXTENSION = "part"

// What every partial file's name holds before its transfer's ID.
private const val TAG_PREFIX = "amplify-s3-"

/** Where a download's bytes go (§5.15); its sink is the transfer's, which every copy of its machine shares. */
internal sealed interface DownloadDestination {
    /** What its attempts write. */
    val sink: DownloadSink

    /** downloadData's: one array, never persisted (D48). */
    class Memory(override val sink: DataSink) : DownloadDestination

    /** downloadFile's: [partial], beside [local], which [sink] writes and the move renames onto [local]; persisted. */
    class LocalFile(val local: File, val partial: File, override val sink: PartialFileSink) : DownloadDestination {
        /**
         * Transfer [id]'s next partial file, for one the app can no longer open: the next generation's name, after
         * [partial]'s, beside it, written by a sink like [sink]; nothing is opened.
         */
        fun next(id: TransferId): LocalFile {
            val name = DownloadDestination.partialName(local, id, generationOf(partial.name, id) + 1)
            val next = File(partial.parentFile, name)
            return LocalFile(local, next, sink.at(next))
        }

        // Never a path (D25).
        override fun toString(): String = "LocalFile"
    }

    companion object {
        /** The most bytes of UTF-8 a file name can have on Android's file systems. */
        const val MAXIMUM_NAME_BYTES = 255

        /**
         * The partial file's name for transfer [id]'s download into [local]: `.<stem>.amplify-s3-<id>.<extension>`,
         * where `<extension>` follows the last dot of [local]'s name and `<stem>` precedes it, so the media store reads
         * one MIME type for both, as a shared media folder needs from API 30, where `Pictures/` refuses §5.15's
         * `.part` (spike S13, 1a); `.<name>.amplify-s3-<id>.part` for a name with no extension. Past
         * [MAXIMUM_NAME_BYTES], `.amplify-s3-<id>.<extension>`, then `.amplify-s3-<id>.part`. A [generation] after
         * the first follows the ID as `-<generation>`, with the same fallbacks.
         */
        fun partialName(local: File, id: TransferId, generation: Int = 0): String {
            val name = local.name
            val dot = name.lastIndexOf('.')
            val extension = name.substring(dot + 1).takeIf { dot >= 0 && it.isNotEmpty() }
            val stem = if (extension != null) name.substring(0, dot) else name
            val tag = "$TAG_PREFIX${id.value}" + if (generation > 0) "-$generation" else ""
            val last = extension ?: PART_EXTENSION
            val candidates = listOf(".$stem.$tag.$last", ".$tag.$last", ".$tag.$PART_EXTENSION")
            return candidates.firstOrNull { it.toByteArray(Charsets.UTF_8).size <= MAXIMUM_NAME_BYTES }
                ?: candidates.last()
        }

        /** Transfer [id]'s download into [local], its partial file beside it; nothing is opened. */
        fun of(local: File, id: TransferId): LocalFile {
            val partial = File(local.parentFile, partialName(local, id))
            return LocalFile(local, partial, PartialFileSink(partial))
        }
    }
}

// The generation of [name], transfer [id]'s partial file's: n for `-<n>` after the ID, else the first, 0.
private fun generationOf(name: String, id: TransferId): Int {
    val tag = "$TAG_PREFIX${id.value}-"
    val at = name.lastIndexOf(tag)
    if (at < 0) return 0
    return name.substring(at + tag.length).takeWhile { it in '0'..'9' }.toIntOrNull() ?: 0
}

/**
 * A download attempt found the partial file holding only [held] of the bytes it kept, as one another app or the
 * system cut or deleted holds: it sent nothing, and the machine goes on from [held], uncounted. Never the app's.
 */
internal class PartialFileShortened(val held: Long) :
    Exception("The partial file holds fewer bytes than the download kept: $held.")

/**
 * A download attempt found the partial file there but the app may no longer open it, its open refused with EACCES or
 * EPERM, as a device crash leaves a shared folder's partial with no owner from API 30 (spike S13, 2b): it sent
 * nothing, and the machine goes on from 0, uncounted, under a new partial name. Never the app's.
 */
internal class PartialFileUnopenable : Exception("The partial file is there, but the app may not open it.")
