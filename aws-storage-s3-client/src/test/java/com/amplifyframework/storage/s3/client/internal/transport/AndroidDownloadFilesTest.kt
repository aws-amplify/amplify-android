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
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.StructStat
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.util.UUID
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The device's file seam for downloads over fake `Os` calls (§4.7, §5.15): the checks before a first request by the
 * file types `stat` and `lstat` give and `access`'s answer, a name too long, another app's file on FUSE and a file in a
 * folder of the app's own there (spike S13), the rename's errno values as errors, and the free space from StatFs, or
 * from StorageManager from API 26 where that gives more. Robolectric gives the platform's `StructStat` and
 * `ErrnoException`.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidDownloadFilesTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val local = File("/data/user/0/com.example/files/video.mp4")

    // A status of the given type on [device], owned by [uid], with the API 24 constructor: a directory, a regular file
    // or a symbolic link, by default the app's own on a block device's ext4, major 254.
    private fun status(mode: Int, device: Long = 65_056, uid: Int = APP) =
        StructStat(device, 1, mode, 1, uid, uid, 0, 4_096, 0, 0, 0, 4_096, 8)

    // A FUSE mount's device, as MediaProvider's from API 30: major 0, no block device below it.
    private val fuse = 0x31L

    private val directory = 0x41F9
    private val regular = 0x81B0
    private val link = 0xA1FF

    private fun errno(errno: Int) = ErrnoException("call", errno)

    // Files whose calls answer as given, in the app [APP]'s process; every call not given fails the test.
    private fun files(
        stat: (String) -> StructStat = { status(directory) },
        lstat: (String) -> StructStat = { throw errno(ENOENT) },
        access: (String, Int) -> Boolean = { _, _ -> true },
        rename: (String, String) -> Unit = { _, _ -> error("No rename expected.") },
        statFs: (String) -> Long = { error("No StatFs expected.") },
        storage: StorageManager? = null
    ) = AndroidDownloadFiles({ storage }, stat, lstat, access, rename, statFs) { APP }

    @Test
    fun `a writable directory passes with nothing, a file or a link at the local file`() {
        // Given: what lstat finds at the local file: nothing, a regular file, a link to anything
        val there = listOf<(String) -> StructStat>(
            { throw errno(ENOENT) },
            { status(regular) },
            { status(link) }
        )
        val asked = mutableListOf<Pair<String, Int>>()

        // When / Then: each passes, having asked to write and search the local file's directory
        there.forEach { lstat ->
            files(
                lstat = lstat,
                access = { path, mode ->
                    asked += path to mode
                    true
                }
            ).checkDestination(local)
        }
        asked.toSet() shouldBe setOf("/data/user/0/com.example/files" to 3)
    }

    @Test
    fun `no directory, a file in its place or on the way to it, and a directory at the local file each fail as such`() {
        // Given: stat's ENOENT and ENOTDIR for the directory, a regular file there, a directory at the local file, and
        // the root, which has no directory
        val cases = listOf(
            files(stat = { throw errno(ENOENT) }) to "The local file's directory does not exist.",
            files(stat = { throw errno(ENOTDIR) }) to "The local file's directory is not a directory.",
            files(stat = { status(regular) }) to "The local file's directory is not a directory.",
            files(lstat = { status(directory) }) to "The local file is a directory, which a download doesn't replace."
        )

        // When / Then: each is the local file's error with its own text and no cause
        cases.forEach { (files, message) ->
            withClue(message) {
                val error = shouldThrow<AmplifyS3LocalFileException> { files.checkDestination(local) }
                error.message shouldBe message
                error.cause.shouldBeNull()
            }
        }
        shouldThrow<AmplifyS3LocalFileException> { files().checkDestination(File("/")) }.message shouldBe
            "The local file is a directory, which a download doesn't replace."
    }

    @Test
    fun `a directory the app can't write to or read fails as unwritable, any errno redacted underneath`() {
        // Given: access refusing with EACCES, access answering false, stat refusing with EACCES, lstat with EACCES
        val refusals = listOf(
            files(access = { _, _ -> throw errno(EACCES) }),
            files(access = { _, _ -> false }),
            files(stat = { throw errno(EACCES) }),
            files(lstat = { throw errno(EACCES) })
        )

        // When
        val errors = refusals.map { shouldThrow<AmplifyS3LocalFileException> { it.checkDestination(local) } }

        // Then: one text, and the errno exception, if any, only as a redacted cause
        errors.forEach { it.message shouldBe "The app can't write to the local file's directory." }
        errors[0].cause.shouldBeInstanceOf<RedactedCause>().original().shouldBeInstanceOf<ErrnoException>()
        errors[1].cause.shouldBeNull()
        errors[2].cause.shouldBeInstanceOf<RedactedCause>()
        errors[3].cause.shouldBeInstanceOf<RedactedCause>()
    }

    @Test
    fun `a name or path too long for the file system fails as such, wherever the checks meet it`() {
        // Given: ENAMETOOLONG from stat of the directory, from access, and from lstat of the local file, as for a name
        // over 255 bytes
        val cases = listOf(
            files(stat = { throw errno(ENAMETOOLONG) }),
            files(access = { _, _ -> throw errno(ENAMETOOLONG) }),
            files(lstat = { throw errno(ENAMETOOLONG) })
        )

        // When
        val errors = cases.map { shouldThrow<AmplifyS3LocalFileException> { it.checkDestination(local) } }

        // Then: its own text and advice, never the unwritable directory's, and no cause that could name the path
        errors.forEach { error ->
            error.message shouldBe "The local file's name or path is longer than the file system allows."
            error.recoverySuggestion shouldBe
                "Pass a local file whose name is at most 255 bytes in UTF-8, then start the download again."
            error.cause.shouldBeNull()
        }
    }

    @Test
    fun `a name over 255 bytes of UTF-8 fails as too long before any call, and one of 255 passes`() {
        // Given: names of 256 bytes, in ASCII and in 2-byte UTF-8, as FUSE-BPF answers with ENOENT from API 34 (spike
        // S13, 1d), and of 255 bytes, each in a directory whose every call is counted
        val calls = mutableListOf<String>()
        val counted = files(
            stat = {
                calls += "stat"
                status(directory)
            },
            lstat = {
                calls += "lstat"
                throw errno(ENOENT)
            },
            access = { _, _ ->
                calls += "access"
                true
            }
        )
        val tooLong = listOf("a".repeat(256), "é".repeat(128))
        val longest = listOf("a".repeat(255), "é".repeat(127) + "a")

        // When
        val errors = tooLong.map { name ->
            shouldThrow<AmplifyS3LocalFileException> { counted.checkDestination(File(local.parentFile, name)) }
        }
        val callsBefore = calls.toList()
        longest.forEach { counted.checkDestination(File(local.parentFile, it)) }

        // Then: each too long one fails as such with no call made, so before any request; the longest names pass
        errors.forEach { error ->
            error.message shouldBe "The local file's name or path is longer than the file system allows."
            error.cause.shouldBeNull()
        }
        callsBefore.shouldBeEmpty()
        calls shouldBe List(2) { listOf("stat", "access", "lstat") }.flatten()
    }

    @Test
    fun `a regular file on FUSE the app may not write fails as not replaceable, on a block device it passes`() {
        // Given: a regular file at the local file on FUSE, in a folder MediaProvider owns, as another app's in a shared
        // folder from API 30 (spike S13, 1e), which access refuses with EACCES, with EPERM, or answers false; the same
        // file on a block device, where access would refuse it; one on FUSE the app may write; and nothing there
        val asked = mutableListOf<Pair<String, Int>>()
        fun refusing(answer: () -> Boolean) = { path: String, mode: Int ->
            asked += path to mode
            if (path == local.path) answer() else true
        }
        val shared = { _: String -> status(directory, fuse, MEDIA_PROVIDER) }
        val refusals = listOf<() -> Boolean>({ throw errno(EACCES) }, { throw errno(EPERM) }, { false })
        val refused = refusals.map { answer ->
            shouldThrow<AmplifyS3LocalFileException> {
                files(shared, lstat = { status(regular, fuse) }, access = refusing(answer)).checkDestination(local)
            }
        }
        val onFuseAsked = asked.toList()
        asked.clear()

        // When: the others are checked, the block device's in a folder not the app's either
        files(
            stat = { status(directory, uid = MEDIA_PROVIDER) },
            lstat = { status(regular, uid = MEDIA_PROVIDER) },
            access = refusing { throw errno(EACCES) }
        ).checkDestination(local)
        val onBlockAsked = asked.toList()
        files(shared, lstat = { status(regular, fuse) }, access = refusing { true }).checkDestination(local)
        val nothing = files(shared, lstat = { throw errno(ENOENT) }, access = refusing { throw errno(EACCES) })
        nothing.checkDestination(local)

        // Then: each refusal on FUSE fails before any request, with no cause, having asked to write the local file;
        // on a block device only the directory is asked, the rename replacing a read-only file of the app's own
        refused.forEach { error ->
            error.message shouldBe "The local file exists, and the app isn't allowed to replace it."
            error.recoverySuggestion shouldBe "Pass a new name, or a file this app created, then start the download " +
                "again."
            error.cause.shouldBeNull()
        }
        onFuseAsked.distinct() shouldBe listOf(local.parentFile!!.path to 3, local.path to 2)
        onBlockAsked shouldBe listOf(local.parentFile!!.path to 3)
    }

    @Test
    fun `a regular file on FUSE in a folder of the app's own is left to the rename, whatever access says of it`() {
        // Given: a local file in the app's external files directory, on FUSE but in a folder the app's uid owns, as
        // FUSE-BPF serves Android/data from API 34, where access reads a file's own mode bits (spike S13's facts); a
        // file there the app made read-only, which access refuses with EACCES
        val external = File("/storage/emulated/0/Android/data/com.example/files/video.mp4")
        val asked = mutableListOf<Pair<String, Int>>()
        val files = files(
            stat = { status(directory, fuse) },
            lstat = { status(regular, fuse) },
            access = { path, mode ->
                asked += path to mode
                if (path == external.path) throw errno(EACCES) else true
            }
        )

        // When
        files.checkDestination(external)

        // Then: it passes, only the directory asked, as the rename replaces a read-only file in a folder it may write
        asked shouldBe listOf(external.parentFile!!.path to 3)
    }

    @Test
    fun `the rename gives the partial's size, and its errno decides the error`() {
        // Given: a partial of 7 bytes, beside a local file whose directory is there, and one whose directory is gone
        val partial = File(folder.root, ".video.mp4.amplify-s3-id.part").apply { writeBytes(ByteArray(7)) }
        val beside = File(folder.root, "video.mp4")
        val gone = File(folder.root, "gone/video.mp4")
        val renamed = mutableListOf<Pair<String, String>>()

        // When
        val size = files(rename = { from, to -> renamed += from to to }).move(partial, beside)
        val errors = listOf(EISDIR, ENOTEMPTY, EEXIST, ENOTDIR, ENOENT, EIO).associateWith { code ->
            shouldThrow<AmplifyS3LocalFileException> {
                files(rename = { _, _ -> throw errno(code) }).move(partial, beside)
            }
        }
        val missing = shouldThrow<AmplifyS3LocalFileException> {
            files(rename = { _, _ -> throw errno(ENOENT) }).move(partial, gone)
        }

        // Then: one rename of the partial onto the local file, its size returned; a directory there is refused; a file
        // in the directory's place, or the directory gone, has its own text; anything else is the move's failure, its
        // errno redacted underneath
        renamed shouldBe listOf(partial.path to beside.path)
        size shouldBe 7
        listOf(EISDIR, ENOTEMPTY, EEXIST).forEach { code ->
            errors.getValue(code).message shouldBe "The local file is a directory, which a download doesn't replace."
        }
        errors.getValue(ENOTDIR).message shouldBe "The local file's directory is not a directory."
        missing.message shouldBe "The local file's directory does not exist."
        listOf(ENOENT, EIO).forEach { code ->
            val error = errors.getValue(code)
            error.message shouldBe "The downloaded file could not be moved to the local file."
            error.recoverySuggestion shouldBe "Check that the app can write to the local file's directory and that " +
                "the device has free storage, then start the download again."
            error.cause.shouldBeInstanceOf<RedactedCause>().original().shouldBeInstanceOf<ErrnoException>()
        }
    }

    @Test
    fun `a rename refused is the file there not replaceable, or the directory unwritable, and a long name too long`() {
        // Given: a partial beside a local file; renames refused with EPERM and with EACCES, as for a file another app
        // made in a shared folder during the download (spike S13, 1e), lstat finding the partial there, as it always is
        // at the rename, and a file at the local file or none; and one refused with ENAMETOOLONG
        val partial = File(folder.root, ".video.mp4.amplify-s3-id.mp4").apply { writeBytes(ByteArray(7)) }
        val beside = File(folder.root, "video.mp4")
        fun refused(code: Int, there: List<File>) = shouldThrow<AmplifyS3LocalFileException> {
            val paths = there.map { it.path }
            val lstat = { path: String -> if (path in paths) status(regular, fuse) else throw errno(ENOENT) }
            files(lstat = lstat, rename = { _, _ -> throw errno(code) }).move(partial, beside)
        }

        // When
        val withAFile = listOf(EPERM, EACCES).map { refused(it, listOf(partial, beside)) }
        val withNone = listOf(EPERM, EACCES).map { refused(it, listOf(partial)) }
        val tooLong = refused(ENAMETOOLONG, listOf(partial))

        // Then: the file there can't be replaced, with no cause; with none, the directory can't be written, its errno
        // redacted underneath; a name too long has its own text and no cause, never the move's
        withAFile.forEach { error ->
            error.message shouldBe "The local file exists, and the app isn't allowed to replace it."
            error.cause.shouldBeNull()
        }
        withNone.forEach { error ->
            error.message shouldBe "The app can't write to the local file's directory."
            error.cause.shouldBeInstanceOf<RedactedCause>().original().shouldBeInstanceOf<ErrnoException>()
        }
        tooLong.message shouldBe "The local file's name or path is longer than the file system allows."
        tooLong.cause.shouldBeNull()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun `below API 26 the free space is StatFs's available bytes, and none when StatFs can't read the volume`() {
        // Given: StatFs answering 4,096 bytes, then failing as for a directory that is gone; a StorageManager, unused
        val storage = mockk<StorageManager>()
        val answering = files(statFs = { 4_096 }, storage = storage)
        val failing = files(statFs = { throw IllegalArgumentException("Invalid path: /gone") })

        // When / Then
        answering.availableBytes(File("/data/files")) shouldBe 4_096
        failing.availableBytes(File("/gone")).shouldBeNull()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `from API 26 the free space is the larger of what StorageManager can allocate and StatFs's`() {
        // Given: a StorageManager that knows the volumes of two directories, and not of a third: on the first it can
        // allocate more than StatFs has free, as with cache it may clear; on the second nothing, as on a nearly full
        // device, where it keeps back its low-storage reserve of up to 500 MiB
        val roomy = UUID.randomUUID()
        val full = UUID.randomUUID()
        val cached = File("/data/files")
        val reserved = File("/data/full")
        val unknown = File("/mnt/media_rw/1234-5678")
        val storage = mockk<StorageManager> {
            every { getUuidForPath(cached) } returns roomy
            every { getUuidForPath(reserved) } returns full
            every { getUuidForPath(unknown) } throws IOException("Failed to find a storage device for /mnt/media_rw")
            every { getAllocatableBytes(roomy) } returns 9_000
            every { getAllocatableBytes(full) } returns 0
        }
        val free = 450L * 1024 * 1024
        val files = files(statFs = { if (it == reserved.path) free else 4_096 }, storage = storage)

        // When / Then: the allocatable bytes where they are more, StatFs's free bytes where they are, and StatFs's
        // where StorageManager doesn't know the volume
        files.availableBytes(cached) shouldBe 9_000
        files.availableBytes(reserved) shouldBe free
        files.availableBytes(unknown) shouldBe 4_096
    }

    private companion object {
        // The app's uid, and MediaProvider's, which owns a shared folder from API 30, as S13 found them on API 34.
        const val APP = 10_193
        const val MEDIA_PROVIDER = 10_185

        const val EPERM = 1
        const val ENOENT = 2
        const val EIO = 5
        const val EACCES = 13
        const val EEXIST = 17
        const val ENOTDIR = 20
        const val EISDIR = 21
        const val ENAMETOOLONG = 36
        const val ENOTEMPTY = 39
    }
}
