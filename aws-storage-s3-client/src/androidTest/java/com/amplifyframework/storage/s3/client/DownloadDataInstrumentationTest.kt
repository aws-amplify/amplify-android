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

import androidx.test.ext.junit.runners.AndroidJUnit4
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.PutObjectResponse
import aws.sdk.kotlin.services.s3.putObject
import aws.smithy.kotlin.runtime.content.ByteStream
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.result.Result
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlin.random.Random
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * downloadData against the test backend's bucket, signed as the guest: the stored object, a closed range and an open
 * one, a pause and a resume, of an object and of a range, an object replaced while its download is paused, once and
 * then paused again, and a cancel. A pause or a cancel that the download outruns, finishing first, skips its test. Every
 * object a test stores is under its own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class DownloadDataInstrumentationTest : S3DeviceTestBase() {
    /** downloadData returns the bytes s3Client.putObject stored, and the object as its response describes it. */
    @Test
    fun downloadDataReturnsTheStoredObject() = deviceTest {
        // Given: 256 KiB of seeded bytes stored under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("download.bin")
        val data = objectBytes(256 * 1024)

        val (stored, result) = prefix.cleaningUp(client.s3Client, bucket) {
            val stored = client.s3Client.put(bucket, key, data)

            // When
            stored to client.downloadData(S3Path.fromString(key)).result().valueOrFail()
        }

        // Then: the bytes, and the item with the key, the size, the ETag S3 gave the upload and its content type
        result.data.contentEquals(data) shouldBe true
        result.item.path shouldBe key
        result.item.size shouldBe data.size.toLong()
        result.item.eTag.shouldNotBeNull() shouldBe stored.eTag
        result.item.contentType shouldBe "application/octet-stream"
    }

    /** A closed range returns those bytes, both ends included, and the item the whole object's size. */
    @Test
    fun aRangedDownloadReturnsTheRange() = deviceTest {
        // Given: 1 MiB of seeded bytes stored under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("ranged.bin")
        val data = objectBytes(1024 * 1024)

        val result = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, key, data)

            // When: bytes 1,000 to 1,999 are downloaded
            client.downloadData(
                S3Path.fromString(key),
                S3DownloadDataOptions { bytesRange = S3ByteRange.Closed(1_000, 1_999) }
            ).result().valueOrFail()
        }

        // Then: those 1,000 bytes, and the whole object's size
        result.data.contentEquals(data.copyOfRange(1_000, 2_000)) shouldBe true
        result.item.size shouldBe data.size.toLong()
    }

    /** A range from an offset returns the object's tail from there. */
    @Test
    fun anOpenEndedRangeReturnsTheTail() = deviceTest {
        // Given: 1 MiB of seeded bytes stored under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("tail.bin")
        val data = objectBytes(1024 * 1024)
        val offset = data.size - 100_000

        val result = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, key, data)

            // When: the object is downloaded from 100,000 bytes before its end
            client.downloadData(
                S3Path.fromString(key),
                S3DownloadDataOptions { bytesRange = S3ByteRange.From(offset.toLong()) }
            ).result().valueOrFail()
        }

        // Then: the last 100,000 bytes
        result.data.contentEquals(data.copyOfRange(offset, data.size)) shouldBe true
    }

    /** A download paused once bytes arrive resumes from them and returns the whole object. */
    @Test
    fun aPausedDownloadResumesAndCompletes() = deviceTest {
        // Given: 16 MiB of seeded bytes stored under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("paused.bin")
        val data = objectBytes(BIG)

        val (paused, result) = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, key, data)
            val operation = client.downloadData(S3Path.fromString(key))

            // When: it is paused once its first bytes arrive, then resumed
            val paused = operation.pauseOnceBytesArrive()
            operation.resume()
            paused to operation.result().valueOrFail()
        }

        // Then: it returns all of the object, and, unless every byte came before the pause took effect, it was paused
        // with part of it
        result.data.contentEquals(data) shouldBe true
        assumeTrue("Every byte arrived before the pause took effect.", paused.transferredBytes < BIG)
        paused.transferredBytes shouldBeInRange (1L until BIG.toLong())
    }

    /** A ranged download paused once bytes arrive resumes inside its range and returns the range. */
    @Test
    fun aPausedRangedDownloadResumesInsideItsRange() = deviceTest {
        // Given: 16 MiB of seeded bytes stored under a new prefix, and a range of most of it
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("paused-range.bin")
        val data = objectBytes(BIG)
        val range = S3ByteRange.Closed(1_000, BIG - 1_001L)

        val result = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, key, data)
            val operation = client.downloadData(S3Path.fromString(key), S3DownloadDataOptions { bytesRange = range })

            // When
            operation.pauseOnceBytesArrive()
            operation.resume()
            operation.result().valueOrFail()
        }

        // Then: exactly the range's bytes
        result.data.contentEquals(data.copyOfRange(1_000, BIG - 1_000)) shouldBe true
    }

    /** A download whose object is replaced while it is paused starts again for the new object and returns it. */
    @Test
    fun aDownloadPausedWhileItsObjectIsReplacedGetsTheNewObject() = deviceTest {
        // Given: 16 MiB of one seed stored under a new prefix, and as much of another to replace it with
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("replaced.bin")
        val first = objectBytes(BIG, seed = 1)
        val second = objectBytes(BIG, seed = 2)

        val (firstETag, result) = prefix.cleaningUp(client.s3Client, bucket) {
            val stored = client.s3Client.put(bucket, key, first)
            val operation = client.downloadData(S3Path.fromString(key))

            // When: it is paused once bytes arrive, the object is replaced, and it is resumed
            operation.pauseOnceBytesArrive()
            client.s3Client.put(bucket, key, second)
            operation.resume()
            stored.eTag to operation.result().valueOrFail()
        }

        // Then: unless the first object's every byte came before the pause took effect, so its download finished, the
        // new object, with nothing of the first, whichever way S3 answered the resume
        assumeTrue("The download finished before the pause took effect.", result.item.eTag != firstETag)
        result.data.contentEquals(second) shouldBe true
    }

    /** One replaced while paused, then paused again, still returns exactly the new object, pinned to it. */
    @Test
    fun aDownloadPausedAgainAfterItsObjectIsReplacedGetsTheNewObject() = deviceTest {
        // Given: 16 MiB of one seed stored under a new prefix, and as much of another to replace it with
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("replaced-again.bin")
        val first = objectBytes(BIG, seed = 1)
        val second = objectBytes(BIG, seed = 2)

        val result = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, key, first)
            val operation = client.downloadData(S3Path.fromString(key))
            val firstPause = operation.pauseOnceBytesArrive()
            client.s3Client.put(bucket, key, second)
            operation.resume()

            // When: it is paused again once the new object's bytes pass what the first had, so its pin is the new
            // object's, then resumed
            operation.pauseOnceBytesArrive(after = firstPause.transferredBytes)
            operation.resume()
            operation.result().valueOrFail()
        }

        // Then: the new object
        result.data.contentEquals(second) shouldBe true
    }

    /** A download cancelled once bytes arrive fails with the cancel's error, CANCELLED. */
    @Test
    fun aCancelledDownloadFailsCancelled() = deviceTest {
        // Given: 16 MiB of seeded bytes stored under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("cancelled.bin")
        val data = objectBytes(BIG)

        val (result, state) = prefix.cleaningUp(client.s3Client, bucket) {
            client.s3Client.put(bucket, key, data)
            val operation = client.downloadData(S3Path.fromString(key))

            // When: it is cancelled once its first bytes arrive
            operation.progress.first { it.transferredBytes > 0 || it.state.isFinished() }
            operation.cancel()
            operation.result() to operation.state
        }

        // Then: unless the download finished first, it failed with the cancel's error, cancelled
        assumeTrue("The download finished before the cancel took effect.", result is Result.Failure)
        result.errorOrFail<AmplifyS3CancelledException>().message shouldBe "The download was cancelled."
        state shouldBe S3TransferState.CANCELLED
    }

    // Pauses once more than [after] bytes have arrived, and returns the snapshot once paused; skips the test when the
    // download finishes first.
    private suspend fun S3Operation<S3DownloadDataResult>.pauseOnceBytesArrive(after: Long = 0): S3TransferProgress {
        val arrived = progress.first { it.transferredBytes > after || it.state.isFinished() }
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
        /** An object large enough that a pause or a cancel lands before its download ends: 16 MiB. */
        const val BIG = 16 * 1024 * 1024
    }
}
