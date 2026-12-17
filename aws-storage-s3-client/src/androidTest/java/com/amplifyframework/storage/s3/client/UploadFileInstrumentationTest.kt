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
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.headObject
import aws.sdk.kotlin.services.s3.model.HeadObjectResponse
import aws.sdk.kotlin.services.s3.model.ServerSideEncryption
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * uploadFile against the test backend's bucket, signed as the guest: one PutObject of a small file, as S3 stores it,
 * read back with getProperties or the SDK's own HeadObject; SSE-S3 and SSE-KMS on that one PutObject; a non-ASCII
 * and a padded metadata value; and a missing file. Every object a test stores is under its own TestPrefix.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class UploadFileInstrumentationTest : S3DeviceTestBase() {
    private val directory = File(
        ApplicationProvider.getApplicationContext<Context>().cacheDir,
        "s3-client-upload-${UUID.randomUUID()}"
    )

    // Made for each attempt, since the retry rule runs this instance again after @After deleted it.
    @Before
    fun makeDirectory() {
        directory.mkdirs()
    }

    @After
    fun deleteFiles() {
        directory.deleteRecursively()
    }

    /** An upload with a content type and metadata stores them, and getProperties reads them back. */
    @Test
    fun uploadFileStoresItsContentTypeAndMetadata() = deviceTest {
        // Given: a small file, a key under a new prefix, a content type and a metadata entry named in mixed case
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("typed.txt")
        val data = "uploadFile stores this file.".encodeToByteArray()
        val local = file("typed.txt", data)
        val options = S3UploadFileOptions {
            contentType = "text/plain"
            metadata = mapOf("Color" to "blue")
        }

        val (item, stored) = prefix.cleaningUp(client.s3Client, bucket) {
            // When
            val item = client.uploadFile(S3Path.fromString(key), local, options).result().valueOrFail().item
            item to client.getProperties(S3Path.fromString(key)).valueOrFail()
        }

        // Then: the value is the object, its metadata as given, with S3's ETag; S3 stored the size, the content type
        // and the metadata, its name in lowercase, under the same ETag
        item.path shouldBe key
        item.size shouldBe data.size.toLong()
        item.contentType shouldBe "text/plain"
        item.metadata shouldBe mapOf("Color" to "blue")
        item.lastModified.shouldBeNull()
        stored.size shouldBe data.size.toLong()
        stored.contentType shouldBe "text/plain"
        stored.metadata shouldBe mapOf("color" to "blue")
        stored.eTag.shouldNotBeNull() shouldBe item.eTag
    }

    /** An upload without a content type sends application/octet-stream, which S3 stores and the value reports. */
    @Test
    fun uploadFileWithoutAContentTypeStoresOctetStream() = deviceTest {
        // Given: a small file and a key under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("untyped.bin")
        val local = file("untyped.bin", ByteArray(64) { it.toByte() })

        val (item, stored) = prefix.cleaningUp(client.s3Client, bucket) {
            // When
            val item = client.uploadFile(S3Path.fromString(key), local).result().valueOrFail().item
            item to client.getProperties(S3Path.fromString(key)).valueOrFail()
        }

        // Then
        item.contentType shouldBe "application/octet-stream"
        stored.contentType shouldBe "application/octet-stream"
        stored.metadata shouldBe emptyMap()
        stored.eTag shouldBe item.eTag
    }

    /** A missing file fails with localFile, its texts naming no path, and nothing is stored. */
    @Test
    fun uploadFileOfAMissingFileFailsWithLocalFile() = deviceTest {
        // Given: a file that isn't there, and a key under a new prefix
        val client = IntegClients.client()
        val key = TestPrefix.create().key("missing.txt")
        val missing = File(directory, "missing.txt")

        // When
        val result = client.uploadFile(S3Path.fromString(key), missing).result()
        val error = result.errorOrFail<AmplifyS3LocalFileException>()

        // Then: the inspection's error, naming neither the path nor the key; getProperties finds nothing there
        error.message shouldBe "The file to upload is missing."
        listOf(error.message.orEmpty(), error.recoverySuggestion, error.toString()).forEach {
            it shouldNotContain missing.path
            it shouldNotContain key
        }
        client.getProperties(S3Path.fromString(key)).errorOrFail<AmplifyS3NotFoundException>()
    }

    /**
     * A small upload with SSE-S3 is one PutObject that asks for AES256: S3 stores it so, and its ETag is the bytes'
     * MD5, a plain one, where a multipart upload's would end in "-1".
     */
    @Test
    fun aSmallSseS3UploadIsOnePutWithAes256() = deviceTest {
        // Given: a 1 KiB file and a key under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("sse-s3.bin")
        val data = ByteArray(1024) { (it % 249).toByte() }
        val local = file("sse-s3.bin", data)
        val options = S3UploadFileOptions { serverSideEncryption = S3ServerSideEncryption.AES256 }

        val (item, stored) = prefix.cleaningUp(client.s3Client, bucket) {
            // When
            val item = client.uploadFile(S3Path.fromString(key), local, options).result().valueOrFail().item
            item to client.s3Client.head(bucket, key)
        }

        // Then
        stored.serverSideEncryption shouldBe ServerSideEncryption.Aes256
        item.eTag shouldBe "\"${md5(data)}\""
        stored.eTag shouldBe item.eTag
    }

    /** A small upload with SSE-KMS and the AWS managed key is one PutObject that S3 encrypts with KMS, naming a key. */
    @Test
    fun aSmallSseKmsUploadIsEncryptedWithKms() = deviceTest {
        // Given: a 1 KiB file and a key under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("sse-kms.bin")
        val local = file("sse-kms.bin", ByteArray(1024) { it.toByte() })
        val options = S3UploadFileOptions { serverSideEncryption = S3ServerSideEncryption.AWS_KMS }

        val (item, stored) = prefix.cleaningUp(client.s3Client, bucket) {
            // When
            val item = client.uploadFile(S3Path.fromString(key), local, options).result().valueOrFail().item
            item to client.s3Client.head(bucket, key)
        }

        // Then: S3 encrypted it with KMS and names the key, and its ETag is a single PUT's, with no part count
        stored.serverSideEncryption shouldBe ServerSideEncryption.AwsKms
        stored.ssekmsKeyId.shouldNotBeNull()
        stored.eTag.shouldNotBeNull() shouldBe item.eTag
        item.eTag.shouldNotBeNull() shouldNotContain "-"
    }

    /**
     * A metadata value that isn't ASCII goes as an RFC 2047 encoded word of its UTF-8 (D17), and reads back as that
     * value: getProperties returns S3's text, which decodes to it. A padded ASCII value goes as given, as in Swift, so
     * S3 stores it without the spaces a header can't keep.
     */
    @Test
    fun aNonAsciiMetadataValueRoundTrips() = deviceTest {
        // Given: a small file, a key under a new prefix, a value with a character outside ASCII, and one with a space
        // at either end
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("city.txt")
        val local = file("city.txt", "Grüezi".encodeToByteArray())
        val given = mapOf("city" to "Zürich", "country" to "CH", "note" to " padded ")
        val options = S3UploadFileOptions { metadata = given }

        val (item, stored) = prefix.cleaningUp(client.s3Client, bucket) {
            // When
            val item = client.uploadFile(S3Path.fromString(key), local, options).result().valueOrFail().item
            item to client.getProperties(S3Path.fromString(key)).valueOrFail()
        }

        // Then: the value reports the metadata as given; S3 kept the ASCII value as it is, the padded one without its
        // spaces, and returns the other as an encoded word, or as the value itself, which decodes to it
        item.metadata shouldBe given
        stored.metadata["country"] shouldBe "CH"
        stored.metadata["note"] shouldBe "padded"
        decoded(stored.metadata["city"].shouldNotBeNull()) shouldBe "Zürich"
    }

    // A file of [data] in the test's own directory.
    private fun file(name: String, data: ByteArray): File = File(directory, name).apply { writeBytes(data) }

    private suspend fun S3Client.head(bucket: String, key: String): HeadObjectResponse = headObject {
        this.bucket = bucket
        this.key = key
    }

    private companion object {
        // RFC 2047's B encoded word, as S3 returns a metadata value that isn't ASCII.
        val encodedWord = Regex("^=\\?(?i:utf-8)\\?[Bb]\\?([A-Za-z0-9+/=]*)\\?=$")

        // The value an encoded word holds, or [value] as it is when it isn't one.
        fun decoded(value: String): String {
            val match = encodedWord.matchEntire(value) ?: return value
            return String(Base64.decode(match.groupValues[1], Base64.DEFAULT), Charsets.UTF_8)
        }

        fun md5(data: ByteArray): String = MessageDigest.getInstance("MD5").digest(data).joinToString("") {
            (it.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }
}
