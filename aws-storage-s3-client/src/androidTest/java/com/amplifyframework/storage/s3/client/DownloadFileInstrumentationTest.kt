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
import android.os.Build
import android.os.Environment
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.PutObjectResponse
import aws.sdk.kotlin.services.s3.putObject
import aws.smithy.kotlin.runtime.content.ByteStream
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.io.File
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * downloadFile against the test backend's bucket, signed as the guest, into a directory of the test's own: the stored
 * object, a closed range, a file there replaced, a pause and a resume, a missing directory, and the app's external
 * files directory, a volume of its own, where the partial beside the local file is renamed in place (spike S13); a
 * name over 255 bytes there, and from API 30 a name Pictures doesn't take, each refused before any request. A pause
 * that the download outruns skips its test, and so does the Pictures test where Pictures refuses this APK's writes.
 * Every object a test stores is under its own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class DownloadFileInstrumentationTest : S3DeviceTestBase() {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var directory: File

    // Made before each attempt, so a Device Farm retry after a DNS failure finds it.
    @Before
    fun makeDirectory() {
        directory = File(context.filesDir, "s3-client-download-${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    /** downloadFile writes the bytes s3Client.putObject stored, its item is the object, and no partial is left. */
    @Test
    fun downloadFileWritesTheStoredObject() = deviceTest {
        // Given: 256 KiB of seeded bytes stored under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("download.bin")
        val data = objectBytes(256 * 1024)
        val local = File(directory, "download.bin")

        val (stored, result) = prefix.cleaningUp(client.s3Client, bucket) {
            val stored = client.s3Client.put(bucket, key, data)

            // When
            stored to client.downloadFile(S3Path.fromString(key), local).result().valueOrFail()
        }

        // Then: the file holds the bytes, alone in its directory; the result names it, and the item has the key, the
        // size, the ETag S3 gave the upload and its content type
        local.readBytes().contentEquals(data) shouldBe true
        directory.list().orEmpty().toList() shouldBe listOf("download.bin")
        result.localFile shouldBe local
        result.item.path shouldBe key
        result.item.size shouldBe data.size.toLong()
        result.item.eTag.shouldNotBeNull() shouldBe stored.eTag
        result.item.contentType shouldBe "application/octet-stream"
    }

    /** A closed range writes those bytes, both ends included, and the item has the whole object's size. */
    @Test
    fun aRangedDownloadFileWritesTheRange() = deviceTest {
        // Given: 1 MiB of seeded bytes stored under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("ranged.bin")
        val data = objectBytes(1024 * 1024)
        val local = File(directory, "ranged.bin")

        val result = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, key, data)

            // When: bytes 1,000 to 1,999 are downloaded
            client.downloadFile(
                S3Path.fromString(key),
                local,
                S3DownloadFileOptions { bytesRange = S3ByteRange.Closed(1_000, 1_999) }
            ).result().valueOrFail()
        }

        // Then: those 1,000 bytes, and the whole object's size
        local.readBytes().contentEquals(data.copyOfRange(1_000, 2_000)) shouldBe true
        result.item.size shouldBe data.size.toLong()
    }

    /** A file already at the local file is replaced by the object. */
    @Test
    fun downloadFileReplacesAFileThere() = deviceTest {
        // Given: 256 KiB stored under a new prefix, and a local file that holds other bytes
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("replaced.bin")
        val data = objectBytes(256 * 1024)
        val local = File(directory, "replaced.bin").apply { writeBytes(objectBytes(1_000, seed = 9)) }

        prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, key, data)

            // When
            client.downloadFile(S3Path.fromString(key), local).result().valueOrFail()
        }

        // Then: the file is the object, and nothing else is beside it
        local.readBytes().contentEquals(data) shouldBe true
        directory.list().orEmpty().toList() shouldBe listOf("replaced.bin")
    }

    /** A download paused once bytes arrive resumes from them and writes the whole object. */
    @Test
    fun aPausedDownloadFileResumesAndWritesTheObject() = deviceTest {
        // Given: 16 MiB of seeded bytes stored under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("paused.bin")
        val data = objectBytes(BIG)
        val local = File(directory, "paused.bin")

        val paused = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, key, data)
            val operation = client.downloadFile(S3Path.fromString(key), local)

            // When: it is paused once its first bytes arrive, then resumed
            val paused = operation.pauseOnceBytesArrive()
            operation.resume()
            operation.result().valueOrFail()
            paused
        }

        // Then: the file is all of the object; unless every byte came before the pause took effect, it was paused with
        // part of it
        local.readBytes().contentEquals(data) shouldBe true
        directory.list().orEmpty().toList() shouldBe listOf("paused.bin")
        assumeTrue("Every byte arrived before the pause took effect.", paused.transferredBytes < BIG)
        paused.transferredBytes shouldBeInRange (1L until BIG.toLong())
    }

    /** A local file in a directory that doesn't exist fails with the local file's error, and nothing is made. */
    @Test
    fun downloadFileToAMissingDirectoryFailsWithLocalFile() = deviceTest {
        // Given: a key under a new prefix, never stored, and a local file in a directory that doesn't exist
        val client = IntegClients.client()
        val key = TestPrefix.create().key("missing.bin")
        val missing = File(directory, "missing")

        // When
        val result = client.downloadFile(S3Path.fromString(key), File(missing, "missing.bin")).result()

        // Then: the local file's error, before any request, and no directory was made
        result.errorOrFail<AmplifyS3LocalFileException>().message shouldBe "The local file's directory does not exist."
        missing.exists() shouldBe false
    }

    /** In the app's external files directory, another volume than its private files, the partial is renamed there. */
    @Test
    fun aDownloadToExternalFilesDirIsRenamedInPlace() = deviceTest {
        // Given: the app's external files directory, when the device has one mounted, a directory of the test's own in
        // it, and 1 MiB stored under a new prefix
        val external = context.getExternalFilesDir(null)
        assumeTrue("The device has no external files directory mounted.", external != null)
        val target = File(checkNotNull(external), "s3-client-download-${UUID.randomUUID()}").apply { mkdirs() }
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("external.bin")
        val data = objectBytes(1024 * 1024)
        val local = File(target, "external.bin")

        try {
            prefix.cleaningUp(client.s3Client, bucket) {
                client.s3Client.put(bucket, key, data)

                // When
                client.downloadFile(S3Path.fromString(key), local).result().valueOrFail()
            }

            // Then: the file is the object, renamed from its partial in its own directory, which holds nothing else
            local.readBytes().contentEquals(data) shouldBe true
            target.list().orEmpty().toList() shouldBe listOf("external.bin")
        } finally {
            target.deleteRecursively()
        }
    }

    /**
     * A local file whose name is over 255 bytes fails with the local file's error before any request, in the app's
     * external files directory too, where FUSE-BPF answers it with ENOENT from API 34 (spike S13, 1d).
     */
    @Test
    fun downloadFileWithANameOver255BytesFailsWithLocalFile() = deviceTest {
        // Given: the app's external files directory, when the device has one mounted, a directory of the test's own in
        // it, a key under a new prefix, never stored, and a local file whose name is 256 bytes
        val external = context.getExternalFilesDir(null)
        assumeTrue("The device has no external files directory mounted.", external != null)
        val target = File(checkNotNull(external), "s3-client-download-${UUID.randomUUID()}").apply { mkdirs() }
        val client = IntegClients.client()
        val key = TestPrefix.create().key("long.bin")
        val local = File(target, "a".repeat(252) + ".bin")

        try {
            // When
            val result = client.downloadFile(S3Path.fromString(key), local).result()

            // Then: the name's own error, never a missing key's, so nothing was sent, and nothing was made
            result.errorOrFail<AmplifyS3LocalFileException>().message shouldBe
                "The local file's name or path is longer than the file system allows."
            target.list().orEmpty().toList() shouldBe emptyList()
        } finally {
            target.deleteRecursively()
        }
    }

    /**
     * From API 30, a local file in Pictures whose name isn't an image's fails with the refused name's error before any
     * request, and leaves nothing there (spike S13, 1a). This test APK targets API 24, so from API 30 MediaProvider
     * takes it for a legacy app, which without a storage permission may not write to Pictures, and with one is held to
     * no media type: Pictures refuses it first, and the test skips. An app targeting API 30 or later, such as the
     * validation app, runs the real check.
     */
    @Test
    fun downloadFileToPicturesWithANonImageNameFailsWithLocalFile() = deviceTest {
        // Given: API 30 or later, where MediaProvider decides the names Pictures takes, and a Pictures that takes this
        // APK's writes; a key under a new prefix, never stored; and a local file in Pictures, named for this test,
        // with a .txt extension
        assumeTrue("Pictures takes any name below API 30.", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        @Suppress("DEPRECATION")
        val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        val writable = runCatching { Os.access(pictures.path, OsConstants.W_OK or OsConstants.X_OK) }
        assumeTrue("Pictures doesn't accept this APK's writes.", writable.getOrDefault(false))
        val client = IntegClients.client()
        val key = TestPrefix.create().key("notes.txt")
        val stem = "s3-client-download-${UUID.randomUUID()}"
        val local = File(pictures, "$stem.txt")

        // When
        val result = client.downloadFile(S3Path.fromString(key), local).result()

        // Then: the refused name's error, never a missing key's or the directory's, so the partial's open refused it
        // and nothing was sent; neither the local file nor its partial, which carries its stem, is there
        result.errorOrFail<AmplifyS3LocalFileException>().message shouldBe
            "The local file's folder doesn't accept a file with this name."
        pictures.list().orEmpty().filter { stem in it } shouldBe emptyList()
    }

    // Pauses once bytes have arrived, and returns the snapshot once paused; skips the test when the download finishes
    // first.
    private suspend fun S3Operation<S3DownloadResult>.pauseOnceBytesArrive(): S3TransferProgress {
        val arrived = progress.first { it.transferredBytes > 0 || it.state.isFinished() }
        assumeTrue("The download finished before it could be paused.", !arrived.state.isFinished())
        pause()
        val paused = Await.firstOrNull { progress.first().takeIf { it.state != S3TransferState.IN_PROGRESS } }
        assumeTrue("The download didn't pause in time.", paused?.state == S3TransferState.PAUSED)
        return checkNotNull(paused)
    }

    private fun S3TransferState.isFinished() =
        this == S3TransferState.COMPLETED || this == S3TransferState.FAILED || this == S3TransferState.CANCELLED

    // Seeded bytes with no short period, so bytes at the wrong offset never match.
    private fun objectBytes(size: Int, seed: Int = 7): ByteArray = Random(seed).nextBytes(size)

    // Stores [data] at [key] as the guest.
    private suspend fun S3Client.put(bucket: String, key: String, data: ByteArray): PutObjectResponse = putObject {
        this.bucket = bucket
        this.key = key
        body = ByteStream.fromBytes(data)
    }

    private companion object {
        /** An object large enough that a pause lands before its download ends: 16 MiB. */
        const val BIG = 16 * 1024 * 1024
    }
}
