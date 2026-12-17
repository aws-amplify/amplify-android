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

import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import com.amplifyframework.storage.s3.client.support.JvmFileInspector
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * The upload source's identity (D47, spike S11): the JVM inspector over real files, which has a block device's facts
 * (gate 4.17), and the identity rule as a table over the device numbers, inodes and times S11 measured on emulators.
 */
class FileInspectorTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val inspector = JvmFileInspector

    private fun file(name: String, size: Int): File = folder.newFile(name).apply { writeBytes(ByteArray(size)) }

    // A JVM test changes a file's size or sets its times, never relying on two writes landing in different ticks.
    private fun File.setModified(epochSeconds: Long) =
        Files.setLastModifiedTime(toPath(), FileTime.from(epochSeconds, TimeUnit.SECONDS))

    @Test
    fun `a regular file's identity is read without opening it, and an untouched file is the same file`() {
        // Given
        val source = file("a.bin", 10)

        // When
        val first = inspector.inspect(source)
        val again = inspector.inspect(source)

        // Then: its size, an inode, a regular file's mode, the fixed block device, and a modification time
        first.size shouldBe 10
        first.inode shouldBeGreaterThan 0
        first.isRegularFile shouldBe true
        first.device shouldBe JvmFileInspector.DEVICE
        first.mtimeNs shouldBeGreaterThan 0
        inspector.isSameFile(first, again, source) shouldBe true
    }

    @Test
    fun `a file whose size or modification time changed, or that was replaced, is another file`() {
        // Given: three files' identities
        val grown = file("grown.bin", 10)
        val touched = file("touched.bin", 10).apply { setModified(1_797_460_851) }
        val replaced = file("replaced.bin", 10).apply { setModified(1_797_460_851) }
        val before = listOf(grown, touched, replaced).map(inspector::inspect)

        // When: one grows a byte, one gets another modification time, and one is replaced by a file of its size and
        // time renamed over it, as an atomic save does
        grown.appendBytes(ByteArray(1))
        touched.setModified(1_797_460_852)
        val replacement = file("replacement.bin", 10).apply { setModified(1_797_460_851) }
        Files.move(replacement.toPath(), replaced.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val after = listOf(grown, touched, replaced).map(inspector::inspect)

        // Then: each is another file; the replacement only by its inode, on a block device
        before.zip(after).forEachIndexed { index, (stored, now) ->
            withClue(index) { inspector.isSameFile(stored, now, replaced) shouldBe false }
        }
        before[2].size shouldBe after[2].size
        before[2].mtimeNs shouldBe after[2].mtimeNs
    }

    @Test
    fun `nothing there, a directory, a named pipe and an unreadable file are local-file errors naming no path`() {
        // Given: a missing file, a directory, and, where the system can make them, a named pipe and a file the user
        // can't read
        val missing = File(folder.root, "missing.bin")
        val directory = folder.newFolder("photos")

        // When / Then
        inspector.refusal(missing) shouldBe
            ("The file to upload is missing." to "Check that the file exists, then start the upload again.")
        inspector.refusal(directory) shouldBe (
            "The file to upload is a directory, which can't be uploaded." to "Pass a file, then start the upload again."
            )
        val pipe = File(folder.root, "pipe")
        val made = runCatching { ProcessBuilder("mkfifo", pipe.path).start().waitFor(10, TimeUnit.SECONDS) }
        if (made.isSuccess && pipe.exists()) {
            // A pipe that nothing writes would block an open forever, so a refusal shows nothing opened it.
            inspector.refusal(pipe) shouldBe (
                "The file to upload is not a regular file." to
                    "Pass a regular file, such as one the app wrote, then start the upload again."
                )
        }
        // Root, as on some CI runners, reads every file.
        val locked = file("locked.bin", 10).apply { setReadable(false, false) }
        if (!locked.canRead()) {
            inspector.refusal(locked) shouldBe (
                "The file to upload could not be read." to
                    "Check that the app can read the file, then start the upload again."
                )
        }
    }

    // The texts of the refusal of [file], which must not hold its path.
    private fun FileInspector.refusal(file: File): Pair<String?, String> {
        val error = shouldThrow<AmplifyS3LocalFileException> { inspect(file) }
        listOf(error.message, error.recoverySuggestion, error.toString()).forEach {
            it.orEmpty() shouldNotContain folder.root.path
        }
        return error.message to error.recoverySuggestion
    }

    @Test
    fun `the identity rule follows spike S11's measurements, never comparing the device`() {
        // Given: S11's transitions on emulators, each an identity stored and one read later, with the API level and
        // the volume (raw/state-api{24,30,36}-after-rebooted2.json; gate 4.18)
        val fuse24 = 21L // 0:21, API 24's FUSE daemon
        val ext4 = 65_056L // 254:32, API 24's app storage
        val file = 0x81B0 // a regular file, 0100660
        fun identity(device: Long, inode: Long, mtimeNs: Long, ctimeNs: Long = mtimeNs, size: Long = 65_536) =
            SourceIdentity(size, mtimeNs, ctimeNs, inode, device, file)
        fun fuse(inode: Long, mtimeNs: Long) = identity(fuse24, inode, mtimeNs)
        val api24 = 1_797_460_874_000_000_000
        val api36 = 1_797_465_347_028_000_045
        val scanned = 1_797_461_116_096_000_035
        val renamed = 1_797_461_121_892_000_037
        val cases = listOf(
            // API 24's FUSE daemon renumbers inodes after a cache eviction and a reboot: the same file
            Case("API 24 FUSE inode 39 -> 72", fuse(39, api24), fuse(72, api24), 24, same = true),
            Case("API 24 FUSE inode 39 -> 50", fuse(39, api24), fuse(50, api24), 24, same = true),
            // ...which from API 30 MediaProvider's FUSE never does, so an inode change there is a change
            Case("API 30 FUSE inode 39 -> 72", fuse(39, api24), fuse(72, api24), 30, same = false),
            // API 36's FUSE device changes at each reboot; the device is never compared
            Case(
                "API 36 FUSE dev 0:97 -> 0:72",
                identity(97, 229_445, api36),
                identity(72, 229_445, api36),
                36,
                same = true
            ),
            // API 30's boot scan moves a shared file's ctime by 94.5 s, and its device 0:63 -> 0:59: the same file
            Case(
                "API 30 boot-scan ctime",
                identity(63, 237_644, scanned),
                identity(59, 237_644, scanned, ctimeNs = 1_797_461_210_592_000_006),
                30,
                same = true
            ),
            // ext4 replace-by-rename keeps the size and mtime, and changes the inode: a change
            Case(
                "ext4 replace by rename 115619 -> 115622",
                identity(ext4, 115_619, 1_797_460_857_000_000_000),
                identity(ext4, 115_622, 1_797_460_857_000_000_000, ctimeNs = 1_797_460_859_000_000_000),
                24,
                SourceVolume.OTHER,
                same = false
            ),
            // FUSE from API 30, replace-by-rename, inode 237650 -> 237651: a change
            Case(
                "API 30 FUSE replace by rename",
                identity(63, 237_650, renamed, ctimeNs = 1_797_461_121_900_000_037),
                identity(63, 237_651, renamed, ctimeNs = 1_797_461_123_032_000_038),
                30,
                same = false
            ),
            // ...but ext4 reuses a freed inode at once, so a delete and a re-create with the size and the mtime passes:
            // a known limit
            Case(
                "API 30 FUSE inode 237650 reused",
                identity(63, 237_650, renamed),
                identity(63, 237_650, renamed, ctimeNs = 1_797_461_130_000_000_000),
                30,
                same = true
            ),
            // A rewrite that restores the mtime moves only the ctime: a change on ext4, the same file on FUSE (a known
            // limit)
            Case(
                "ext4 modify, mtime restored",
                identity(64_772, 132_446, 1_797_461_084_680_000_020),
                identity(64_772, 132_446, 1_797_461_084_680_000_020, ctimeNs = 1_797_461_085_788_000_020),
                30,
                SourceVolume.OTHER,
                same = false
            ),
            Case(
                "FUSE modify, mtime restored",
                identity(63, 237_648, 1_797_461_119_556_000_036, ctimeNs = 1_797_461_119_564_000_036),
                identity(63, 237_648, 1_797_461_119_556_000_036, ctimeNs = 1_797_461_120_724_000_037),
                30,
                same = true
            ),
            // A whole-second API 24 mtime, 1797460851 s, in nanoseconds; one second on is a change
            Case(
                "API 24 whole-second mtime",
                identity(ext4, 115_602, 1_797_460_851_000_000_000),
                identity(ext4, 115_602, 1_797_460_852_000_000_000),
                24,
                SourceVolume.OTHER,
                same = false
            ),
            // On a removable volume only size and mtime count, not the inode or ctime (UNVERIFIED, S11.i)
            Case(
                "removable volume, inode and ctime",
                identity(45_313, 12, api24),
                identity(45_313, 99, api24, ctimeNs = 1),
                36,
                SourceVolume.REMOVABLE,
                same = true
            ),
            // A size change is a change wherever the file is
            Case(
                "removable volume, size",
                identity(45_313, 12, api24),
                identity(45_313, 12, api24, size = 65_537),
                36,
                SourceVolume.REMOVABLE,
                same = false
            ),
            // FUSE from API 30 on a volume that isn't emulated storage: size and mtime only
            Case(
                "FUSE elsewhere from 30",
                identity(97, 1, api36),
                identity(97, 2, api36),
                36,
                SourceVolume.OTHER,
                true
            ),
            // A same-size rewrite in place moves only the mtime where the ctime isn't compared: on FUSE from API 30
            // and below it, and on removable volumes, the mtime alone finds it
            Case(
                "API 30 FUSE rewrite in place",
                identity(63, 237_648, scanned),
                identity(63, 237_648, scanned + 1_000_000, ctimeNs = scanned),
                30,
                same = false
            ),
            Case("API 24 FUSE rewrite in place", fuse(39, api24), fuse(39, api24 + 1_000_000_000), 24, same = false),
            Case(
                "removable volume, rewrite in place",
                identity(45_313, 12, api24),
                identity(45_313, 12, api24 + 2_000_000_000, ctimeNs = api24),
                36,
                SourceVolume.REMOVABLE,
                same = false
            ),
            // One side block-backed and the other FUSE, as Android/data moved from ext4 on API 30 to FUSE on API 34
            // (S11.c) across an OS update: FUSE's rule, so a ctime that moved, as FUSE scans move it, isn't a change
            Case(
                "block-backed, then FUSE",
                identity(64_772, 132_446, scanned),
                identity(97, 132_446, scanned, ctimeNs = scanned + 30_000_000_000),
                34,
                same = true
            ),
            Case(
                "FUSE, then block-backed",
                identity(97, 132_446, scanned),
                identity(64_772, 132_446, scanned, ctimeNs = scanned + 30_000_000_000),
                34,
                same = true
            ),
            // API 29 is below MediaProvider's FUSE, whose legacy daemon numbers inodes per lookup: not a change
            Case("API 29 FUSE inode 39 -> 72", fuse(39, api24), fuse(72, api24), 29, same = true)
        )

        // When / Then
        cases.forEach { case ->
            withClue(case.name) { case.stored.isSameFile(case.now, case.sdkInt, case.volume) shouldBe case.same }
        }
    }

    private class Case(
        val name: String,
        val stored: SourceIdentity,
        val now: SourceIdentity,
        val sdkInt: Int,
        val volume: SourceVolume = SourceVolume.EMULATED,
        val same: Boolean
    )

    @Test
    fun `a file that isn't regular now is another file, whatever else matches`() {
        // Given: a regular file's identity, and the same fields with a directory's, a FIFO's and a socket's type
        val stored = SourceIdentity(10, 1, 1, 5, JvmFileInspector.DEVICE, 0x81A4)
        val types = listOf(0x41ED, 0x11A4, 0xC1A4)

        // When / Then
        types.forEach { mode -> stored.isSameFile(stored.copy(mode = mode), 36, SourceVolume.OTHER) shouldBe false }
        stored.isSameFile(stored.copy(mode = 0x8180), 36, SourceVolume.OTHER) shouldBe true
    }

    @Test
    fun `a device number is read as bionic's major() reads it, so a big minor isn't a block device`() {
        // Given: block devices 254:32, 253:4 and 4096:1, and FUSE devices 0:21 and 0:0x12345 (a minor over 255)
        val blocks = listOf(65_056L, 64_772L, (0x1000L shl 32) or 1L)
        val fuse = listOf(21L, (0x12300L shl 12) or 0x45L)

        // When / Then
        blocks.forEach { withClue(it) { isBlockBacked(it) shouldBe true } }
        fuse.forEach { withClue(it) { isBlockBacked(it) shouldBe false } }
    }

    @Test
    fun `a path's volume comes from where it is`() {
        // Given / When / Then: emulated shared storage by any of its names, other volumes under /storage and /mnt, and
        // app storage, adopted storage's included, which is block-backed as /data is
        val volumes = mapOf(
            "/storage/emulated/0/Download/a.jpg" to SourceVolume.EMULATED,
            "/storage/emulated/10/DCIM/a.jpg" to SourceVolume.EMULATED,
            "/sdcard/Download/a.jpg" to SourceVolume.EMULATED,
            "/storage/self/primary/a.jpg" to SourceVolume.EMULATED,
            "/storage/1A2B-3C4D/DCIM/a.jpg" to SourceVolume.REMOVABLE,
            "/mnt/media_rw/1A2B-3C4D/a.jpg" to SourceVolume.REMOVABLE,
            "/storage/emulated/a.jpg" to SourceVolume.REMOVABLE,
            "/data/user/0/com.example/files/a.jpg" to SourceVolume.OTHER,
            "/data/data/com.example/cache/a.jpg" to SourceVolume.OTHER,
            "/mnt/expand/4e5c7a2b-1f3d-4b6a-9c8e-0d2f1a3b5c7e/user/0/com.example/files/a.jpg" to SourceVolume.OTHER
        )
        volumes.forEach { (path, volume) -> withClue(path) { SourceVolume.of(path) shouldBe volume } }
    }
}
