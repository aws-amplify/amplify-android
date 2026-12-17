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

import com.amplifyframework.storage.s3.client.AmplifyS3AccessDeniedException
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.support.JvmStagingFiles
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * uploadData's staging on its own (§5.15, D47): its steps, its file, the room it needs, a stream's steps, its failures
 * and its texts. Swift's StagingDirectoryTests ported by name where they port; the staged file's protection class and
 * backup flag are Apple's alone, and `noBackupFilesDir` is never backed up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StagingFilesTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val mib = 1_024 * 1_024

    // The staging directory's file for transfer "upload-1", its directory not yet made.
    private fun target(): File = File(File(folder.root, "7854079d79d63ca3"), "upload-1.data")

    // [size] bytes in a pattern of period 251, which divides no step.
    private fun pattern(size: Int) = ByteArray(size) { (it % 251).toByte() }

    // How many more bytes the JVM's direct buffers hold once [block] has run on a thread of its own, still running.
    private fun directGrowth(block: suspend () -> Unit): Long {
        val direct = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).single { it.name == "direct" }
        val thread = Executors.newSingleThreadExecutor()
        try {
            val before = direct.memoryUsed
            thread.submit(Callable { runBlocking { block() } }).get()
            return direct.memoryUsed - before
        } finally {
            thread.shutdown()
        }
    }

    // A stream of [data] that records whether it was closed, and fails its [failingRead]-th read if given.
    private class RecordingStream(data: ByteArray, private val failingRead: Int? = null) : InputStream() {
        private val bytes = ByteArrayInputStream(data)
        var closed = false
        var reads = 0

        override fun read(): Int = throw AssertionError("Staging reads in bulk.")

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            reads += 1
            if (reads == failingRead) throw IOException("Broken pipe reading /data/user/0/com.example/files/a.jpg")
            return bytes.read(b, off, len)
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `a transfer's bytes are staged in a file of its own, a step at a time, in order`() =
        runTest(timeout = 10.seconds) {
            // Given: 10 bytes, staged in steps of 4 into a directory that doesn't exist yet
            val data = pattern(10)
            val steps = mutableListOf<Long>()
            val files = JvmStagingFiles()

            // When
            val file = stageData(StagingSource.Bytes(data), target(), files, step = 4) { steps += it }

            // Then: the directory was made, the file is the transfer's, it holds the bytes, and each step started at the
            // bytes written so far; the room was asked once, of the staging directory, for the bytes alone
            file shouldBe target()
            file.readBytes().contentEquals(data).shouldBeTrue()
            steps shouldBe listOf(0L, 4L, 8L)
            files.asked shouldBe listOf(target().parentFile)
            files.needed shouldBe listOf(10L)
        }

    @Test
    fun `8 MiB and 1 byte take two steps of the default step`() = runTest(timeout = 10.seconds) {
        // Given: one byte more than a step
        val data = pattern(STAGING_STEP + 1)
        val steps = mutableListOf<Long>()

        // When
        val file = stageData(StagingSource.Bytes(data), target(), JvmStagingFiles()) { steps += it }

        // Then
        STAGING_STEP shouldBe 8 * mib
        steps shouldBe listOf(0L, STAGING_STEP.toLong())
        file.readBytes().contentEquals(data).shouldBeTrue()
    }

    @Test
    fun `a second staging of a transfer replaces its file`() = runTest(timeout = 10.seconds) {
        // Given: a file already there, longer than the bytes
        target().parentFile!!.mkdirs()
        target().writeBytes(pattern(64))

        // When
        val file = stageData(StagingSource.Bytes(byteArrayOf(9, 8, 7)), target(), JvmStagingFiles())

        // Then: it holds the new bytes alone
        file.readBytes().toList() shouldBe listOf<Byte>(9, 8, 7)
    }

    @Test
    fun `no bytes make an empty file with no step and no question of room`() = runTest(timeout = 10.seconds) {
        // Given: an empty array, on a volume that reports no room at all
        val files = JvmStagingFiles { 0 }
        val steps = mutableListOf<Long>()

        // When
        val file = stageData(StagingSource.Bytes(ByteArray(0)), target(), files) { steps += it }

        // Then
        file.exists().shouldBeTrue()
        file.length() shouldBe 0
        steps.shouldBeEmpty()
        files.asked.shouldBeEmpty()
    }

    @Test
    fun `the first step refuses bytes the volume reports no room for, writing nothing`() =
        runTest(timeout = 10.seconds) {
            // Given: 100 bytes, and volumes with room for 99 bytes, for exactly 100, and that report nothing, as Swift's
            // test has them; the short one notes whether the file exists when it is asked
            var fileWhenAsked: Boolean? = null
            val short = JvmStagingFiles {
                fileWhenAsked = target().exists()
                99
            }
            val exact = JvmStagingFiles { 100 }
            val silent = JvmStagingFiles { null }
            val steps = mutableListOf<Long>()

            // When
            val refused = shouldThrow<AmplifyS3LocalFileException> {
                stageData(StagingSource.Bytes(pattern(100)), target(), short, step = 40) { steps += it }
            }
            val nothingWritten = target().parentFile!!.list().orEmpty().toList()
            val enough = stageData(StagingSource.Bytes(pattern(100)), target(), exact, step = 40)
            val unknown = stageData(StagingSource.Bytes(pattern(100)), File(folder.newFolder(), "b.data"), silent)

            // Then: the short volume's staging is refused before its file exists and before any step, with the
            // free-storage suggestion, its directory empty; exactly enough passes, with no margin past the bytes, and
            // so does a volume that reports nothing; each asks once, for exactly the 100 bytes
            refused.message shouldBe "The data to upload could not be written to the transfer's staging directory."
            refused.recoverySuggestion shouldBe "Check that the device has free storage, then start the upload again."
            fileWhenAsked shouldBe false
            steps.shouldBeEmpty()
            nothingWritten.shouldBeEmpty()
            enough.length() shouldBe 100
            unknown.length() shouldBe 100
            listOf(short, exact, silent).map { it.needed } shouldBe listOf(listOf(100L), listOf(100L), listOf(100L))
        }

    @Test
    fun `a stream is staged a step at a time, its room checked before each step's write`() =
        runTest(timeout = 10.seconds) {
            // Given: a stream of 10 bytes, staged in steps of 4, on a volume whose room the test records
            val data = pattern(10)
            val stream = RecordingStream(data)
            val files = JvmStagingFiles()
            val steps = mutableListOf<Long>()

            // When
            val file = stageData(StagingSource.Stream(stream), target(), files, step = 4) { steps += it }

            // Then: three steps of 4, 4 and 2 bytes, each asking for the room first, and none before the first step,
            // as the stream's size is unknown; the file holds the stream's bytes, and the stream is still open
            file.readBytes().contentEquals(data).shouldBeTrue()
            steps shouldBe listOf(0L, 4L, 8L)
            files.asked.size shouldBe 3
            files.needed shouldBe listOf(4L, 4L, 2L)
            stream.closed.shouldBeFalse()
        }

    @Test
    fun `a stream of whole steps asks for room once a step, and not for its end`() = runTest(timeout = 10.seconds) {
        // Given: a stream of 8 bytes, staged in steps of 4
        val data = pattern(8)
        val files = JvmStagingFiles()

        // When
        val file = stageData(StagingSource.Stream(RecordingStream(data)), target(), files, step = 4)

        // Then: two asks, one for each step's bytes, none for the read that found the end
        file.readBytes().contentEquals(data).shouldBeTrue()
        files.needed shouldBe listOf(4L, 4L)
    }

    @Test
    fun `an empty stream makes an empty file with no question of room`() = runTest(timeout = 10.seconds) {
        // Given: an empty stream, on a volume that reports no room at all
        val files = JvmStagingFiles { 0 }

        // When
        val file = stageData(StagingSource.Stream(RecordingStream(ByteArray(0))), target(), files, step = 4)

        // Then: as an empty array's
        file.exists().shouldBeTrue()
        file.length() shouldBe 0
        files.asked.shouldBeEmpty()
    }

    @Test
    fun `a stream's step the volume has no room for fails, deleting what it wrote`() = runTest(timeout = 10.seconds) {
        // Given: a stream of 10 bytes in steps of 4, on a volume with room for the first step, then for 3 bytes
        val stream = RecordingStream(pattern(10))
        val files = JvmStagingFiles { ask -> if (ask == 1) 4 else 3 }

        // When
        val error = shouldThrow<AmplifyS3LocalFileException> {
            stageData(StagingSource.Stream(stream), target(), files, step = 4)
        }

        // Then: the second step's check, for its 4 bytes alone, fails it, and no file is left
        error.recoverySuggestion shouldBe "Check that the device has free storage, then start the upload again."
        files.needed shouldBe listOf(4L, 4L)
        target().exists().shouldBeFalse()
    }

    @Test
    fun `a stream that fails as it is read fails with its own text, deleting what was written`() =
        runTest(timeout = 10.seconds) {
            // Given: a stream whose second read fails with an error naming a path
            val stream = RecordingStream(pattern(10), failingRead = 2)

            // When
            val error = shouldThrow<AmplifyS3LocalFileException> {
                stageData(StagingSource.Stream(stream), target(), JvmStagingFiles(), step = 4)
            }

            // Then: the stream's text, its error redacted underneath, no file left, the stream never closed
            error.message shouldBe "The stream to upload could not be read."
            error.recoverySuggestion shouldBe
                "Check that the stream can be read to its end, then start the upload again."
            error.cause.shouldBeInstanceOf<RedactedCause>()
            error.toString() shouldNotContain "/data/user"
            target().exists().shouldBeFalse()
            stream.closed.shouldBeFalse()
        }

    @Test
    fun `a cancel before a step stops the staging there and deletes its file`() = runTest(timeout = 10.seconds) {
        // Given: a staging of 10 bytes in steps of 4 that waits before its second step
        val held = CompletableDeferred<Unit>()
        val staging = async {
            stageData(StagingSource.Bytes(pattern(10)), target(), JvmStagingFiles(), step = 4) {
                if (it == 4L) held.await()
            }
        }
        runCurrent()
        val writtenBeforeTheCancel = target().length()

        // When: it is cancelled there
        staging.cancel()
        runCurrent()

        // Then: it wrote its first step, then stopped, leaving no file
        writtenBeforeTheCancel shouldBe 4
        shouldThrow<CancellationException> { staging.await() }
        target().exists().shouldBeFalse()
    }

    @Test
    fun `a cancel lands between steps where nothing else suspends, an array's and a stream's`() =
        runTest(timeout = 10.seconds) {
            // Given: an array and a stream of 10 bytes each, staged in steps of 4, each cancelling its own job in its
            // second step's hook, which doesn't suspend, as the effect's hook never does
            val sources = listOf(StagingSource.Bytes(pattern(10)), StagingSource.Stream(RecordingStream(pattern(10))))

            sources.forEach { source ->
                val steps = mutableListOf<Long>()
                val staging = async {
                    stageData(source, target(), JvmStagingFiles(), step = 4) {
                        steps += it
                        if (it == 4L) currentCoroutineContext().job.cancel()
                    }
                }

                // When
                runCurrent()

                // Then: the cancel lands before the second step's write, and no file is left
                withClue(source) {
                    shouldThrow<CancellationException> { staging.await() }
                    steps shouldBe listOf(0L, 4L)
                    target().exists().shouldBeFalse()
                }
            }
        }

    @Test
    fun `a file that can't be opened fails with the staging text, naming no path`() = runTest(timeout = 10.seconds) {
        // Given: a directory where the file should be, which the staging can't open
        target().mkdirs()

        // When
        val error = shouldThrow<AmplifyS3LocalFileException> {
            stageData(StagingSource.Bytes(pattern(10)), target(), JvmStagingFiles())
        }

        // Then: the staging's text, starting again its suggestion, the file system's error redacted underneath, which
        // named the path
        error.message shouldBe "The data to upload could not be written to the transfer's staging directory."
        error.recoverySuggestion shouldBe "Start the upload again."
        error.cause.shouldBeInstanceOf<RedactedCause>()
        listOf(error.message.orEmpty(), error.toString()).forEach { it shouldNotContain folder.root.path }
    }

    @Test
    fun `a step goes to the file from its bytes, so no thread keeps a direct buffer of its size`() {
        // Given: an array and a stream of one step each, staged on threads of their own
        val data = pattern(STAGING_STEP)

        // When
        val arrayGrowth = directGrowth { stageData(StagingSource.Bytes(data), target(), JvmStagingFiles()) }
        val streamGrowth = directGrowth {
            val file = File(folder.newFolder(), "s.data")
            stageData(StagingSource.Stream(RecordingStream(data)), file, JvmStagingFiles())
        }

        // Then: neither leaves a direct buffer of the step's 8 MiB, which a FileChannel's write of a heap buffer would
        // keep cached on its thread, on Android on the Java heap
        arrayGrowth shouldBeLessThan mib.toLong()
        streamGrowth shouldBeLessThan mib.toLong()
    }

    @Test
    fun `a staging directory that can't be made fails before anything is written`() = runTest(timeout = 10.seconds) {
        // Given: a file in the staging directory's place
        target().parentFile!!.writeBytes(byteArrayOf(1))

        // When
        val error = shouldThrow<AmplifyS3LocalFileException> {
            stageData(StagingSource.Bytes(pattern(10)), target(), JvmStagingFiles())
        }

        // Then: the staging's text, starting again its suggestion, as the device isn't full, and the file in its place
        // is untouched
        error.message shouldBe "The data to upload could not be written to the transfer's staging directory."
        error.recoverySuggestion shouldBe "Start the upload again."
        target().parentFile!!.isFile.shouldBeTrue()
    }

    @Test
    fun `a staging directory a full device can't make suggests freeing storage, as Swift's ENOSPC does`() =
        runTest(timeout = 10.seconds) {
            // Given: a device with no storage left, where making the staging directory fails as Android's mkdir does
            val enospc = IOException("mkdir failed: ENOSPC (No space left on device)")
            val files = JvmStagingFiles(directoryFailure = enospc)

            // When
            val error = shouldThrow<AmplifyS3LocalFileException> {
                stageData(StagingSource.Bytes(pattern(10)), target(), files)
            }

            // Then: the staging's text with the free-storage suggestion, its error redacted underneath, before the room
            // was asked or anything written
            error.message shouldBe "The data to upload could not be written to the transfer's staging directory."
            error.recoverySuggestion shouldBe "Check that the device has free storage, then start the upload again."
            error.cause.shouldBeInstanceOf<RedactedCause>()
            files.asked.shouldBeEmpty()
            target().parentFile!!.exists().shouldBeFalse()
        }

    @Test
    fun `a staging failure suggests freeing storage only when none is left`() {
        // Given: Android's ENOSPC, the JVM's, a quota's, one under a wrapper, and a refusal
        val full = listOf(
            IOException("write failed: ENOSPC (No space left on device)"),
            IOException("No space left on device"),
            IOException("write failed: EDQUOT (Disk quota exceeded)"),
            IOException("The copy failed.", IOException("No space left on device"))
        )
        val refused = IOException("open failed: EACCES (Permission denied)")

        // When / Then
        full.forEach {
            UploadDataErrors.stagingFailed(it).recoverySuggestion shouldBe
                "Check that the device has free storage, then start the upload again."
        }
        UploadDataErrors.stagingFailed(refused).recoverySuggestion shouldBe "Start the upload again."
    }

    @Test
    fun `the inspector's errors of the staged copy get the copy's texts, and other errors pass through`() {
        // Given: each inspection's error, the mapper's local-file error of a file gone before its body was read, and
        // S3's refusal
        val unreadable = UploadSourceErrors.unreadable(IOException("EACCES"))
        val gone =
            AmplifyS3LocalFileException("The file to send could not be read.", "Check.", RedactedCause(IOException()))
        val denied = AmplifyS3AccessDeniedException("S3 denied access.", "Check.")

        // When / Then
        listOf(UploadSourceErrors.missing(), UploadSourceErrors.directory(), UploadSourceErrors.notRegular()).forEach {
            UploadDataErrors.ofStagedCopy(it).message shouldBe "The client's copy of the data to upload is missing."
        }
        UploadDataErrors.ofStagedCopy(unreadable).run {
            message shouldBe "The client's copy of the data to upload could not be read."
            cause shouldBeSameInstanceAs unreadable.cause
        }
        UploadDataErrors.ofStagedCopy(UploadSourceErrors.changed()).message shouldBe
            "The client's copy of the data to upload changed after the upload started."
        UploadDataErrors.ofStagedCopy(gone).run {
            message shouldBe "The client's copy of the data to upload is missing."
            cause shouldBeSameInstanceAs gone.cause
        }
        UploadDataErrors.ofStagedCopy(denied) shouldBeSameInstanceAs denied
    }

    @Test
    fun `a staged file's name stays inside the staging directory for any transfer ID`() {
        // Given: a transfer's UUID, and IDs with a slash, dots, a space and a character outside ASCII
        val uuid = TransferId("2f1c4b9e-7a3d-4e0f-9c11-6b2a8d5e4f30")

        // When / Then: a UUID is its own name; every other character is percent-encoded, as Swift names its files
        uuid.stagedFileName() shouldBe "2f1c4b9e-7a3d-4e0f-9c11-6b2a8d5e4f30.data"
        TransferId("../a b").stagedFileName() shouldBe "%2E%2E%2Fa%20b.data"
        TransferId("café").stagedFileName() shouldBe "caf%C3%A9.data"
    }
}
