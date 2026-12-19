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

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.storage.StorageManager
import android.system.ErrnoException
import androidx.test.core.app.ApplicationProvider
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.internal.coordinator.EngineEnvironment
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

/**
 * The device's room for staging, by the rule downloadFile's free space shares ([VolumeRoom]): StatFs's available bytes,
 * and from API 26, only when they fall short, the larger of them and what StorageManager can allocate, which nothing
 * allocates, as Swift never purges; and the staging directory, made by `Os.mkdir`, whose errno reaches the staging's
 * error. Robolectric runs API 24 and 26 over a fake StatFs, a fake mkdir and a MockK StorageManager, and the production
 * environment over Robolectric's StatFs and mkdir.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidStagingFilesTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val directory = File("/data/user/0/com.example/no_backup/amplify-s3/7854079d79d63ca3")

    // StorageManager.UUID_DEFAULT's value, which API 24 doesn't have.
    private val volume: UUID = UUID.fromString("41217664-9172-527a-b3d5-edabb50a7d69")

    // A StorageManager that can allocate [bytes] on the volume, or that knows no volume for the directory; an
    // allocation, which the rule never makes, would succeed.
    private fun storage(bytes: Long? = null): StorageManager = mockk {
        if (bytes == null) {
            every { getUuidForPath(directory) } throws IOException("Failed to find a storage device for $directory")
        } else {
            every { getUuidForPath(directory) } returns volume
            every { getAllocatableBytes(volume) } returns bytes
            every { allocateBytes(volume, any()) } just Runs
        }
    }

    // The app's context but for its StorageManager, [storage], whose lookups it counts.
    private class StorageContext(private val storage: StorageManager) :
        ContextWrapper(ApplicationProvider.getApplicationContext()) {
        var lookups = 0

        override fun getSystemService(name: String): Any? {
            if (name != Context.STORAGE_SERVICE) return super.getSystemService(name)
            lookups += 1
            return storage
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun `below API 26 StatFs's available bytes decide, and StorageManager isn't looked up`() {
        // Given: a StatFs with 300 MiB available, and a StorageManager lookup that fails the test
        val files = AndroidStagingFiles(storage = { throw AssertionError("StorageManager was looked up.") }) { path ->
            path shouldBe directory.path
            300L * MIB
        }

        // When / Then: exactly 300 MiB fit, one byte more doesn't
        files.hasRoom(directory, 300L * MIB) shouldBe true
        files.hasRoom(directory, 300L * MIB + 1) shouldBe false
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `from API 26 room StatFs has passes without asking StorageManager`() {
        // Given: a nearly full device, whose StorageManager would keep back its low-storage reserve and say 0, with 450
        // MiB available by StatFs, and a StorageManager lookup that fails the test
        val files = AndroidStagingFiles(storage = { throw AssertionError("StorageManager was looked up.") }) {
            450L * MIB
        }

        // When / Then
        files.hasRoom(directory, 450L * MIB) shouldBe true
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `from API 26 room StatFs lacks passes if StorageManager can allocate it, and is refused if not, unallocated`() {
        // Given: 450 MiB by StatFs, and StorageManagers that can allocate 2,000 MiB, as with cache the system may clear,
        // and only 900 MiB
        val clearable = storage(bytes = 2_000L * MIB)
        val short = storage(bytes = 900L * MIB)

        // When
        val passed = AndroidStagingFiles(storage = { clearable }) { 450L * MIB }.hasRoom(directory, 1_000L * MIB)
        val refused = AndroidStagingFiles(storage = { short }) { 450L * MIB }.hasRoom(directory, 1_000L * MIB)

        // Then: the first has room, the larger answer covering the bytes, the second hasn't; neither allocates, as
        // Swift never purges, so the system clears that cache only as free space falls
        passed shouldBe true
        refused shouldBe false
        verify(exactly = 0) { clearable.allocateBytes(any<UUID>(), any()) }
        verify(exactly = 0) { short.allocateBytes(any<UUID>(), any()) }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `a volume StorageManager doesn't know, or none, leaves StatFs's answer, and two failures leave none`() {
        // Given: a StorageManager that knows no volume for the directory, none at all, one that can't allocate, and a
        // StatFs that fails too
        val unknownVolume = AndroidStagingFiles(storage = { storage(bytes = null) }) { 7L * MIB }
        val noManager = AndroidStagingFiles(storage = { null }) { 7L * MIB }
        val cantAllocate = AndroidStagingFiles(storage = {
            mockk {
                every { getUuidForPath(directory) } returns volume
                every { getAllocatableBytes(volume) } throws IOException("Allocation isn't supported.")
            }
        }) { 7L * MIB }
        val neither = AndroidStagingFiles(storage = { storage(bytes = null) }) {
            throw IllegalArgumentException("Invalid path: $it")
        }
        val managerOnly = AndroidStagingFiles(storage = { storage(bytes = 11L * MIB) }) {
            throw IllegalArgumentException("Invalid path: $it")
        }

        // When / Then: StatFs's 7 MiB decide the first three; with neither answering, nothing is known; with StatFs
        // failing, StorageManager's 11 MiB decide
        listOf(unknownVolume, noManager, cantAllocate).forEach { files ->
            files.hasRoom(directory, 7L * MIB) shouldBe true
            files.hasRoom(directory, 8L * MIB) shouldBe false
        }
        neither.hasRoom(directory, 1).shouldBeNull()
        managerOnly.hasRoom(directory, 11L * MIB) shouldBe true
        managerOnly.hasRoom(directory, 12L * MIB) shouldBe false
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `the StorageManager is looked up once, at the first check StatFs can't pass`() {
        // Given: a lookup that counts its calls, and a StatFs with 1 byte available
        var lookups = 0
        val manager = storage(bytes = 2)
        val files = AndroidStagingFiles(storage = {
            lookups += 1
            manager
        }) { 1 }

        // When / Then: none for a check StatFs passes, one for two it can't
        files.hasRoom(directory, 1) shouldBe true
        lookups shouldBe 0
        files.hasRoom(directory, 2) shouldBe true
        files.hasRoom(directory, 2) shouldBe true
        lookups shouldBe 1
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `from API 26 the production environment reads the app's StorageManager once StatFs falls short`() {
        // Given: a volume StatFs reports full, and an app whose StorageManager can allocate 2,000 MiB
        ShadowStatFs.registerStats(directory, 100, 0, 0)
        val manager = storage(bytes = 2_000L * MIB)
        val context = StorageContext(manager)
        val files = EngineEnvironment.production(context, folder.root).stagingFiles

        // When
        val room = files.hasRoom(directory, 100L * MIB)

        // Then: StorageManager was looked up once, and its answer gave the room, allocating nothing
        room shouldBe true
        context.lookups shouldBe 1
        verify(exactly = 0) { manager.allocateBytes(any<UUID>(), any()) }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun `below API 26 the production environment reads StatFs alone`() {
        // Given: a volume StatFs reports full, and an app with a StorageManager, which has no answer below API 26
        ShadowStatFs.registerStats(directory, 100, 0, 0)
        val context = StorageContext(mockk())
        val files = EngineEnvironment.production(context, folder.root).stagingFiles

        // When / Then: no room, and StorageManager never looked up
        files.hasRoom(directory, 100L * MIB) shouldBe false
        context.lookups shouldBe 0
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun `the staging directory is made by mkdir for the app alone, its missing parents first`() {
        // Given: a staging directory whose parent isn't there either, and a mkdir that makes the directory it is asked
        // for, as the platform's does, recording each call
        val base = File(folder.root, "amplify-s3")
        val staging = File(base, "7854079d79d63ca3")
        val made = mutableListOf<Pair<String, Int>>()
        val files = AndroidStagingFiles(mkdir = { path, mode ->
            made += path to mode
            File(path).mkdir()
        })

        // When: it is made, then made again
        files.makeDirectory(staging)
        files.makeDirectory(staging)

        // Then: its parent was made first, then it, each rwx------; the second call found it there and asked nothing
        staging.isDirectory shouldBe true
        made shouldBe listOf(base.path to "700".toInt(8), staging.path to "700".toInt(8))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `mkdir's ENOSPC on a full device reaches the staging, which suggests freeing storage`() = runTest {
        // Given: a full device, whose mkdir fails with ENOSPC, and a staged file whose directory isn't there yet
        val files = AndroidStagingFiles(statFs = { 0 }, mkdir = { _, _ -> throw ErrnoException("mkdir", ENOSPC) })
        val file = File(File(folder.root, "7854079d79d63ca3"), "upload-1.data")

        // When
        val made = shouldThrow<IOException> { files.makeDirectory(checkNotNull(file.parentFile)) }
        val staging = shouldThrow<AmplifyS3LocalFileException> {
            stageData(StagingSource.Bytes(ByteArray(10)), file, files)
        }

        // Then: mkdir's error is underneath, the text the errno's, which names no path; the staging fails with it,
        // redacted, before the room is asked, and suggests freeing storage, as Swift's createDirectory's ENOSPC does
        made.message.shouldNotBeNull() shouldContain "ENOSPC"
        made.message.shouldNotBeNull() shouldNotContain folder.root.path
        made.cause.shouldBeInstanceOf<ErrnoException>().errno shouldBe ENOSPC
        val underneath = staging.cause.shouldBeInstanceOf<RedactedCause>().original()
        underneath.shouldBeInstanceOf<IOException>().cause.shouldBeInstanceOf<ErrnoException>().errno shouldBe ENOSPC
        staging.recoverySuggestion shouldBe "Check that the device has free storage, then start the upload again."
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `an EEXIST of a directory made meanwhile passes, and one of a file in the way fails with its errno`() {
        // Given: a mkdir that answers EEXIST, for a directory another staging made just before, and for a file in the
        // directory's place
        val raced = File(folder.root, "raced")
        val blocked = File(folder.root, "blocked").apply { writeBytes(byteArrayOf(1)) }
        val files = AndroidStagingFiles(mkdir = { path, _ ->
            if (path == raced.path) raced.mkdir()
            throw ErrnoException("mkdir", EEXIST)
        })

        // When
        files.makeDirectory(raced)
        val error = shouldThrow<IOException> { files.makeDirectory(blocked) }

        // Then: the first is the directory it asked for; the second fails with EEXIST underneath, which suggests only
        // starting again
        raced.isDirectory shouldBe true
        error.cause.shouldBeInstanceOf<ErrnoException>().errno shouldBe EEXIST
        UploadDataErrors.stagingFailed(error).recoverySuggestion shouldBe "Start the upload again."
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun `the production environment makes the staging directory with the platform's mkdir`() {
        // Given: the production environment, and a staging directory whose parent isn't there either
        val staging = File(File(folder.root, "amplify-s3"), "7854079d79d63ca3")
        val files = EngineEnvironment.production(ApplicationProvider.getApplicationContext(), folder.root).stagingFiles

        // When
        files.makeDirectory(staging)

        // Then
        staging.isDirectory shouldBe true
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `the staging's room is the free space a file download reads, by one rule`() {
        // Given: StatFs and StorageManager answers, each read by both seams: StatFs's 450 MiB alone; StorageManager's
        // 2,000 MiB more than them; and StorageManager's 0, as on a nearly full device, less than them
        val answers = listOf(null, 2_000L * MIB, 0L)

        answers.forEach { allocatable ->
            val manager = if (allocatable == null) null else storage(bytes = allocatable)
            val staging = AndroidStagingFiles(storage = { manager }) { 450L * MIB }
            val downloads = AndroidDownloadFiles(storage = { manager }, statFs = { 450L * MIB })

            // When
            val available = checkNotNull(downloads.availableBytes(directory))

            // Then: the staging has room for exactly the bytes a download reads as free, and not one more
            staging.hasRoom(directory, available) shouldBe true
            staging.hasRoom(directory, available + 1) shouldBe false
        }
    }

    private companion object {
        const val MIB = 1_024L * 1_024

        // Linux's values.
        const val EEXIST = 17
        const val ENOSPC = 28
    }
}
