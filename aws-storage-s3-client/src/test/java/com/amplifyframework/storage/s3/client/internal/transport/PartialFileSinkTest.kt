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

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * downloadFile's partial file sink over a temporary directory (§5.15): positional writes through one channel until a
 * release, a cut that never makes or lengthens a file, the bytes it still holds, the fsync that makes an empty file,
 * a discard, and a rendering without the path.
 */
class PartialFileSinkTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val opens = AtomicInteger()

    // A sink over [name] in the test's folder that counts the times it opens its file.
    private fun sink(name: String = ".video.mp4.amplify-s3-id.part"): PartialFileSink {
        val file = File(folder.root, name)
        return PartialFileSink(file) {
            opens.incrementAndGet()
            RandomAccessFile(it, "rw")
        }
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `writes go at their positions through one channel, which a release closes and the next write opens again`() {
        // Given: a sink whose file isn't there yet
        val sink = sink()

        // When: an attempt writes bytes 4 to 7, then 0 to 3, and is released; the next writes bytes 8 to 9
        sink.write(4, bytes(4, 5, 6, 7, 99), 0, 4)
        sink.write(0, bytes(9, 0, 1, 2, 3), 1, 4)
        sink.release()
        val opensForTheFirst = opens.get()
        sink.write(8, bytes(8, 9), 0, 2)
        sink.release()

        // Then: one open per attempt, and each byte at its position
        opensForTheFirst shouldBe 1
        opens.get() shouldBe 2
        sink.file.readBytes().toList() shouldBe (0..9).map { it.toByte() }
    }

    @Test
    fun `a cut shortens only a file that is there, never making one or lengthening it`() {
        // Given: a sink whose file isn't there, and one of 10 bytes
        val missing = sink("missing.part")
        val present = sink().apply {
            write(0, ByteArray(10) { it.toByte() }, 0, 10)
            release()
        }

        // When: the first is cut to 0; the second to 4, then to 8
        missing.truncate(0)
        present.truncate(4)
        present.truncate(8)
        present.release()

        // Then: no file was made; the other holds its first 4 bytes
        missing.file.exists().shouldBeFalse()
        present.file.readBytes().toList() shouldBe listOf<Byte>(0, 1, 2, 3)
    }

    @Test
    fun `it says how many of the bytes asked for its file still holds, none once deleted`() {
        // Given: a partial of 300 bytes
        val sink = sink().apply {
            write(0, ByteArray(300), 0, 300)
            release()
        }

        // When / Then: all of 200, 300 of 500, and none once the file is gone
        sink.holding(200) shouldBe 200
        sink.holding(500) shouldBe 300
        sink.file.delete().shouldBeTrue()
        sink.holding(100) shouldBe 0
    }

    @Test
    fun `a force with no channel open makes an empty file for an object with no byte, and closes what it opened`() {
        // Given: a sink whose file isn't there, as for an empty object
        val sink = sink()

        // When: it is forced twice, with no attempt between
        sink.force()
        sink.force()

        // Then: an empty file, opened and closed each time
        sink.file.exists().shouldBeTrue()
        sink.file.length() shouldBe 0
        opens.get() shouldBe 2
    }

    @Test
    fun `a force while an attempt writes uses that attempt's channel and leaves it open`() {
        // Given: an attempt that has written 4 bytes
        val sink = sink()
        sink.write(0, bytes(1, 2, 3, 4), 0, 4)

        // When: a checkpoint forces it, and the attempt writes on
        sink.force()
        sink.write(4, bytes(5, 6), 0, 2)
        sink.release()

        // Then: one channel for both, and every byte there
        opens.get() shouldBe 1
        sink.file.readBytes().toList() shouldBe listOf<Byte>(1, 2, 3, 4, 5, 6)
    }

    @Test
    fun `a discarded sink writes, cuts and forces nothing more`() {
        // Given: a sink with 4 bytes written
        val sink = sink()
        sink.write(0, bytes(1, 2, 3, 4), 0, 4)

        // When: it is discarded, then written, cut and forced
        sink.discard()
        sink.write(4, bytes(5, 6), 0, 2)
        sink.truncate(1)
        sink.force()

        // Then: the file is as it was at the discard, and no channel was opened again
        sink.file.readBytes().toList() shouldBe listOf<Byte>(1, 2, 3, 4)
        opens.get() shouldBe 1
    }

    @Test
    fun `a file that can't be opened fails with the file system's IOException, and its rendering names no path`() {
        // Given: a partial whose directory is gone
        val sink = PartialFileSink(File(folder.root, "gone/.video.mp4.amplify-s3-id.part"))

        // When / Then: its first write throws the IOException the effect makes the local file's; its own text never
        // names the file
        shouldThrow<IOException> { sink.write(0, bytes(1), 0, 1) }
        sink.toString() shouldNotContain folder.root.path
        sink.toString() shouldBe "PartialFileSink"
    }
}
