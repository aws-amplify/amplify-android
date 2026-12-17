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
import aws.sdk.kotlin.services.s3.abortMultipartUpload
import aws.sdk.kotlin.services.s3.listMultipartUploads
import aws.sdk.kotlin.services.s3.listObjectsV2
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

/**
 * uploadData against the test backend's bucket, signed as the guest: a small payload with one PutObject, one of 12 MiB
 * in three parts, each read back with getProperties and downloadData, as Swift's are, and no data to a key that ends
 * in "/", which getProperties and remove then find.
 * Swift's UploadDataTests ported by name. Every object a test stores is under its own TestPrefix; a multipart upload it
 * leaves is aborted where the guest may list them, and else left to the prefix's lifecycle rule.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class UploadDataInstrumentationTest : S3DeviceTestBase() {
    /** A small payload goes up with one PutObject, with its content type and metadata, and comes back byte for byte. */
    @Test
    fun uploadDataSendsASmallPayloadWithOnePut() = deviceTest {
        // Given: 1 KiB of data, and a key under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("data.txt")
        val data = pattern(1_024)
        val options = S3UploadDataOptions {
            contentType = "text/plain"
            metadata = mapOf("color" to "blue")
        }

        val operation = client.uploadData(S3Path.fromString(key), data, options)
        val (item, stored, read) = prefix.cleaningUp(client.s3Client, bucket) {
            // When
            val item = operation.result().valueOrFail().item
            val stored = client.getProperties(S3Path.fromString(key)).valueOrFail()
            Triple(item, stored, client.downloadData(S3Path.fromString(key)).result().valueOrFail().data)
        }

        // Then: the item has the key, the size, the content type, the metadata and a single PUT's ETag, naming no
        // parts; S3 has the same size, ETag and version, the content type and the metadata, and the data's bytes,
        // which downloadData brings back; the final snapshot is every byte, completed
        item.path shouldBe key
        item.size shouldBe data.size.toLong()
        item.contentType shouldBe "text/plain"
        item.metadata shouldBe mapOf("color" to "blue")
        item.eTag.shouldNotBeNull() shouldNotContain "-"
        stored.size shouldBe data.size.toLong()
        stored.eTag shouldBe item.eTag
        stored.versionId shouldBe item.versionId
        stored.contentType shouldBe "text/plain"
        stored.metadata["color"] shouldBe "blue"
        read.contentEquals(data) shouldBe true
        operation.progress.toList() shouldBe
            listOf(S3TransferProgress(data.size.toLong(), data.size.toLong(), S3TransferState.COMPLETED))
    }

    /** A payload of 12 MiB goes up in three parts, of 5, 5 and 2 MiB, which S3 joins in order. */
    @Test
    fun uploadDataSendsALargePayloadInThreeParts() = deviceTest {
        // Given: a client with the default threshold and part size, 5 MiB, and 12 MiB of data in a pattern whose
        // period divides no mebibyte, so a part cut at a wrong offset shows
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("data.mp4")
        val data = pattern(12 * MIB)
        val options = S3UploadDataOptions {
            contentType = "video/mp4"
            metadata = mapOf("color" to "blue")
        }

        val operation = client.uploadData(S3Path.fromString(key), data, options)
        val (item, stored, read) = prefix.cleaningUp(client.s3Client, bucket) {
            abortingUploads(client.s3Client, bucket, prefix) {
                // When
                val item = operation.result().valueOrFail().item
                val stored = client.getProperties(S3Path.fromString(key)).valueOrFail()
                Triple(item, stored, client.downloadData(S3Path.fromString(key)).result().valueOrFail().data)
            }
        }

        // Then: the item has the key, 12 MiB, the content type, the metadata and an ETag naming three parts; S3 has the
        // same size, ETag and version, the content type and the metadata, and the data's bytes, which downloadData
        // brings back; the final snapshot is every byte, completed
        item.path shouldBe key
        item.size shouldBe data.size.toLong()
        item.contentType shouldBe "video/mp4"
        item.metadata shouldBe mapOf("color" to "blue")
        item.eTag.shouldNotBeNull() shouldEndWith "-3\""
        stored.size shouldBe data.size.toLong()
        stored.eTag shouldBe item.eTag
        stored.versionId shouldBe item.versionId
        stored.contentType shouldBe "video/mp4"
        stored.metadata["color"] shouldBe "blue"
        read.contentEquals(data) shouldBe true
        operation.progress.toList() shouldBe
            listOf(S3TransferProgress(data.size.toLong(), data.size.toLong(), S3TransferState.COMPLETED))
    }

    /**
     * A key that ends in "/", as a folder marker's does, keeps it: S3 stores the object uploadData sends at that key,
     * and getProperties and remove find it there, so S3 took the signature over the path with its "/".
     */
    @Test
    fun aKeyEndingInASlashIsUploadedWithIt() = deviceTest {
        // Given: no data, and the key "folder/" under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("folder/")

        val (item, listed, size) = prefix.cleaningUp(client.s3Client, bucket) {
            // When: it is uploaded, the keys under the prefix's "folder" are listed, the object is read, and then
            // removed with the client's remove
            val item = client.uploadData(S3Path.fromString(key), ByteArray(0)).result().valueOrFail().item
            val listed = client.s3Client.listObjectsV2 {
                this.bucket = bucket
                this.prefix = prefix.key("folder")
            }.contents.orEmpty().mapNotNull { it.key }
            val size = client.getProperties(S3Path.fromString(key)).valueOrFail().size
            client.remove(S3Path.fromString(key)).valueOrFail()

            // Then, before the prefix's cleanup could delete it: once removed, getProperties finds nothing there
            client.getProperties(S3Path.fromString(key)).errorOrFail<AmplifyS3NotFoundException>()
            Triple(item, listed, size)
        }

        // And: the item's path is the key; the listing holds only the key, with its "/"; the object had 0 bytes
        item.path shouldBe key
        listed shouldBe listOf(key)
        size shouldBe 0
    }

    // Runs [block], then aborts each multipart upload S3 lists under [prefix], within TestPrefix.CLEANUP_TIMEOUT of
    // real time, so a test that fails, is cancelled or times out leaves no parts where the guest may list them.
    private suspend fun <T> abortingUploads(
        s3Client: S3Client,
        bucket: String,
        prefix: TestPrefix,
        block: suspend () -> T
    ): T = try {
        block()
    } finally {
        // NonCancellable, so a cancelled test still aborts them; Default, so the bound is real time; a failure here,
        // such as the guest's refusal to list them, never replaces the block's.
        runCatching {
            withContext(NonCancellable + Dispatchers.Default) {
                withTimeout(TestPrefix.CLEANUP_TIMEOUT) {
                    s3Client.listMultipartUploads {
                        this.bucket = bucket
                        this.prefix = prefix.value
                    }.uploads.orEmpty().forEach { upload ->
                        s3Client.abortMultipartUpload {
                            this.bucket = bucket
                            key = upload.key
                            uploadId = upload.uploadId
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val MIB = 1_024 * 1_024

        // [size] bytes in a pattern of period 251, a prime, which divides no mebibyte, part size or staging step.
        fun pattern(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }
    }
}
