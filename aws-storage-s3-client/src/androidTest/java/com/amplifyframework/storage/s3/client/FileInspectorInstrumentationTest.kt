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

package com.amplifyframework.storage.s3.client

import android.content.Context
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.amplifyframework.storage.s3.client.internal.transport.AndroidFileInspector
import com.amplifyframework.storage.s3.client.internal.transport.isBlockBacked
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The upload source inspector on the device's own storage (spike S11): an app file's identity, the changes it catches,
 * and the sources it refuses, a named pipe without opening it. Nothing is sent to S3.
 */
@RunWith(AndroidJUnit4::class)
class FileInspectorInstrumentationTest : S3DeviceTestBase() {
    private val inspector = AndroidFileInspector()

    private val directory = File(
        ApplicationProvider.getApplicationContext<Context>().cacheDir,
        "s3-client-inspector-${UUID.randomUUID()}"
    ).apply { mkdirs() }

    @After
    fun deleteFiles() {
        directory.deleteRecursively()
    }

    /** An app file stays the same file while nothing writes to it, and is another once a byte is appended. */
    @Test
    fun anAppFileStaysTheSameFileUntilItIsWritten() = deviceTest {
        // Given: a 1 KiB file in the app's cache and its identity
        val file = File(directory, "source.bin").apply { writeBytes(ByteArray(1024) { it.toByte() }) }
        val stored = inspector.inspect(file)

        // When: it is inspected again, then a byte is appended and it is inspected once more
        val again = inspector.inspect(file)
        file.appendBytes(byteArrayOf(1))
        val appended = inspector.inspect(file)

        // Then: the identity has the file's size, and only the unchanged file is the same file
        stored.size shouldBe 1024
        appended.size shouldBe 1025
        inspector.isSameFile(stored, again, file) shouldBe true
        inspector.isSameFile(stored, appended, file) shouldBe false
    }

    /**
     * A file replaced by another of the same size and modification time is another file in app storage, which is on a
     * block device, so the inode and status-change time are compared too; skips on a device where it isn't.
     */
    @Test
    fun aFileReplacedWithTheSameSizeAndTimeIsAnotherFile() = deviceTest {
        // Given: a file in the app's cache whose time is set to a whole second, and its identity
        val time = (System.currentTimeMillis() / 1000 - 60) * 1000
        val file = File(directory, "source.bin").apply { writeBytes(ByteArray(1024)) }
        file.setLastModified(time) shouldBe true
        val stored = inspector.inspect(file)
        assumeTrue("The app's cache isn't on a block device here (spike S11).", isBlockBacked(stored.device))

        // When: another file with the same bytes and time is renamed over it
        val replacement = File(directory, "replacement.bin").apply { writeBytes(ByteArray(1024)) }
        replacement.setLastModified(time) shouldBe true
        replacement.renameTo(file) shouldBe true
        val now = inspector.inspect(file)

        // Then: size and time are the same, and still it isn't the same file
        now.size shouldBe stored.size
        now.mtimeNs shouldBe stored.mtimeNs
        inspector.isSameFile(stored, now, file) shouldBe false
    }

    /** A directory and a path with nothing at it are refused with the local file's errors, which name no path. */
    @Test
    fun aDirectoryAndAMissingFileAreRefused() = deviceTest {
        // Given: a directory, and a path in it with nothing there
        val missing = File(directory, "missing.bin")

        // When
        val errors = listOf(directory, missing).map {
            shouldThrow<AmplifyS3LocalFileException> { inspector.inspect(it) }
        }

        // Then: each gets its own sentence, and no text holds the directory's path
        errors.map { it.message } shouldBe listOf(
            "The file to upload is a directory, which can't be uploaded.",
            "The file to upload is missing."
        )
        errors.forEach { error ->
            listOf(error.message.orEmpty(), error.recoverySuggestion, error.toString()).forEach {
                it shouldNotContain directory.path
            }
        }
    }

    /**
     * A named pipe with no writer is refused as not a regular file, and the inspection returns: it never opens the
     * pipe, which would block until a writer came (D47). Skips where the device won't make a pipe.
     */
    @Test
    fun aNamedPipeIsRefusedWithoutBeingOpened() = deviceTest {
        // Given: a named pipe in the app's cache that nothing writes to
        val pipe = File(directory, "pipe")
        val made = runCatching { Os.mkfifo(pipe.path, OsConstants.S_IRUSR or OsConstants.S_IWUSR) }
        assumeTrue("The device refused to make a named pipe.", made.isSuccess)

        // When
        val error = shouldThrow<AmplifyS3LocalFileException> { inspector.inspect(pipe) }

        // Then
        error.message shouldBe "The file to upload is not a regular file."
        error.toString() shouldNotContain pipe.path
    }
}
