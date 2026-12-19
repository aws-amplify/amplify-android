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
import android.system.ErrnoException
import android.system.StructStat
import android.system.StructTimespec
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The device's inspector over `StructStat`s a fake `Os.stat` gives (gate 4.15): whole seconds below API 27 and
 * nanoseconds from it, the file type by its mask, and errno values as local-file errors. Robolectric runs API 24, 27
 * and 30, where the platform's `StructStat` and `ErrnoException` are real; the rule itself is [FileInspectorTest]'s.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidFileInspectorTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    // A file the app can read, which canRead() is asked about, and a status for it with the API 24 constructor.
    private val readable: File by lazy { folder.newFile("a.bin") }

    private fun secondsStatus(mode: Int, size: Long = 65_536) = StructStat(
        65_056, 115_619, mode, 1, 10_074, 10_074, 0, size, 1_797_460_851, 1_797_460_857, 1_797_460_859, 4_096, 128
    )

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun `below API 27 a status's times are whole seconds`() {
        // Given: API 24's StructStat, which has no nanoseconds; from API 27 its seconds constructor fills timespecs,
        // so the whole-second branch runs only below
        Build.VERSION.SDK_INT shouldBe Build.VERSION_CODES.N
        val inspector = AndroidFileInspector { secondsStatus(0x81B0) }

        // When
        val identity = inspector.inspect(readable)

        // Then
        identity shouldBe SourceIdentity(
            size = 65_536,
            mtimeNs = 1_797_460_857_000_000_000,
            ctimeNs = 1_797_460_859_000_000_000,
            inode = 115_619,
            device = 65_056,
            mode = 0x81B0
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O_MR1])
    fun `from API 27 a status's times have their nanoseconds`() {
        // Given: API 27's StructStat, with timespecs, as S11 read them on API 30: the access time, the modification
        // time, and the status-change time after the boot scan moved it
        Build.VERSION.SDK_INT shouldBe Build.VERSION_CODES.O_MR1
        // Lint's guard for the timespec constructor; the line above already fails the test below API 27.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val status = StructStat(
                64_772,
                237_644,
                0x81C0,
                1,
                10_166,
                10_166,
                0,
                65_536,
                StructTimespec(1_797_461_114, 968_000_034),
                StructTimespec(1_797_461_116, 96_000_035),
                StructTimespec(1_797_461_210, 592_000_006),
                4_096,
                128
            )
            val inspector = AndroidFileInspector { status }

            // When
            val identity = inspector.inspect(readable)

            // Then: the modification and status-change times, each its own, to the nanosecond, never the access time
            identity.mtimeNs shouldBe 1_797_461_116_096_000_035
            identity.ctimeNs shouldBe 1_797_461_210_592_000_006
            identity.inode shouldBe 237_644
        }
    }

    @Test
    fun `nothing there, a directory, a named pipe, an unreadable file and a refused stat are local-file errors`() {
        // Given: stat failing with ENOENT, ENOTDIR and EACCES, and succeeding for a directory, a FIFO, and a regular
        // file the app can't read
        val missing = AndroidFileInspector { throw ErrnoException("stat", 2) }
        val notDirectory = AndroidFileInspector { throw ErrnoException("stat", 20) }
        val refused = AndroidFileInspector { throw ErrnoException("stat", 13) }
        val directory = AndroidFileInspector { secondsStatus(0x41C0) }
        val pipe = AndroidFileInspector { secondsStatus(0x11B0) }
        val regular = AndroidFileInspector { secondsStatus(0x81B0) }
        val absent = File(folder.root, "absent.bin")

        // When / Then: the texts the inspection gives each; a stat's own errno is a redacted cause
        shouldThrow<AmplifyS3LocalFileException> { missing.inspect(absent) }.run {
            message shouldBe "The file to upload is missing."
            cause.shouldBeInstanceOf<RedactedCause>().className shouldBe ErrnoException::class.java.name
        }
        shouldThrow<AmplifyS3LocalFileException> { notDirectory.inspect(absent) }.message shouldBe
            "The file to upload is missing."
        shouldThrow<AmplifyS3LocalFileException> { refused.inspect(absent) }.message shouldBe
            "The file to upload could not be read."
        shouldThrow<AmplifyS3LocalFileException> { directory.inspect(readable) }.message shouldBe
            "The file to upload is a directory, which can't be uploaded."
        shouldThrow<AmplifyS3LocalFileException> { pipe.inspect(readable) }.message shouldBe
            "The file to upload is not a regular file."
        shouldThrow<AmplifyS3LocalFileException> { regular.inspect(absent) }.message shouldBe
            "The file to upload could not be read."
    }

    @Test
    fun `attributes reads any file's identity without its readability, and gives null for nothing there`() {
        // Given: stat succeeding for a directory and for a regular file the app can't read, and failing with ENOENT,
        // ENOTDIR and EACCES
        val directory = AndroidFileInspector { secondsStatus(0x41C0) }
        val regular = AndroidFileInspector { secondsStatus(0x81B0) }
        val missing = AndroidFileInspector { throw ErrnoException("stat", 2) }
        val notDirectory = AndroidFileInspector { throw ErrnoException("stat", 20) }
        val refused = AndroidFileInspector { throw ErrnoException("stat", 13) }
        val absent = File(folder.root, "absent.bin")

        // When / Then: startup cleanup's read (§5.18) gives a directory's identity and an unreadable file's as they
        // are, null for nothing there, and throws for a stat it was refused, as the inspection does
        directory.attributes(readable).shouldNotBeNull().mode shouldBe 0x41C0
        regular.attributes(absent).shouldNotBeNull().size shouldBe 65_536
        missing.attributes(absent).shouldBeNull()
        notDirectory.attributes(absent).shouldBeNull()
        shouldThrow<AmplifyS3LocalFileException> { refused.attributes(absent) }.run {
            message shouldBe "The file to upload could not be read."
            cause.shouldBeInstanceOf<RedactedCause>()
        }
    }

    @Test
    fun `isDirectoryItself reads lstat's own type, so a link to a directory is none, and an error none either`() {
        // Given: lstat finding a directory, a symbolic link, a regular file, nothing there and a folder it may not
        // search; stat, which follows a link, would find a directory each time
        val directory = AndroidFileInspector(lstat = { secondsStatus(0x41C0) }) { secondsStatus(0x41C0) }
        val link = AndroidFileInspector(lstat = { secondsStatus(0xA1FF) }) { secondsStatus(0x41C0) }
        val regular = AndroidFileInspector(lstat = { secondsStatus(0x81B0) }) { secondsStatus(0x41C0) }
        val missing = AndroidFileInspector(lstat = { throw ErrnoException("lstat", 2) }) { secondsStatus(0x41C0) }
        val refused = AndroidFileInspector(lstat = { throw ErrnoException("lstat", 13) }) { secondsStatus(0x41C0) }

        // When / Then: only the directory itself is one; startup cleanup's sweep deletes the others as they are
        directory.isDirectoryItself(readable) shouldBe true
        link.isDirectoryItself(readable) shouldBe false
        regular.isDirectoryItself(readable) shouldBe false
        missing.isDirectoryItself(readable) shouldBe false
        refused.isDirectoryItself(readable) shouldBe false
    }

    // On FUSE, a file whose inode the FUSE daemon renumbered (spike S11): the inode is all that changed.
    private val stored = SourceIdentity(65_536, 1_797_460_874_000_000_000, 1_797_460_874_000_000_000, 39, 21, 0x81B0)
    private val renumbered = stored.copy(inode = 72)

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun `its identity rule uses the device's API level and the path's volume`() {
        // Given: API 24, whose FUSE daemon renumbers inodes
        Build.VERSION.SDK_INT shouldBe Build.VERSION_CODES.N
        val inspector = AndroidFileInspector { secondsStatus(0x81B0) }

        // When / Then: the same file on API 24's FUSE daemon, and a changed one off FUSE
        inspector.isSameFile(stored, renumbered, File("/storage/emulated/0/Download/a.bin")) shouldBe true
        val block = stored.copy(device = 65_056)
        inspector.isSameFile(block, renumbered.copy(device = 65_056), File("/data/a.bin")) shouldBe false
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun `from API 30 its identity rule compares a FUSE inode on emulated storage only`() {
        // Given: API 30, whose MediaProvider FUSE passes the lower file's inode through
        Build.VERSION.SDK_INT shouldBe Build.VERSION_CODES.R
        val inspector = AndroidFileInspector { secondsStatus(0x81B0) }

        // When / Then: a changed inode under emulated storage is another file, by the path's volume; anywhere else
        // on FUSE, size and time decide
        inspector.isSameFile(stored, renumbered, File("/storage/emulated/0/Download/a.bin")) shouldBe false
        inspector.isSameFile(stored, renumbered, File("/data/user/0/com.example/files/a.bin")) shouldBe true
    }
}
