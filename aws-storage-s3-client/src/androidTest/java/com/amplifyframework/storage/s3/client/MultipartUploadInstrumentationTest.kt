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
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.abortMultipartUpload
import aws.sdk.kotlin.services.s3.completeMultipartUpload
import aws.sdk.kotlin.services.s3.createMultipartUpload
import aws.sdk.kotlin.services.s3.headObject
import aws.sdk.kotlin.services.s3.listMultipartUploads
import aws.sdk.kotlin.services.s3.model.CompletedMultipartUpload
import aws.sdk.kotlin.services.s3.model.CompletedPart
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.sdk.kotlin.services.s3.model.HeadObjectResponse
import aws.sdk.kotlin.services.s3.model.S3Exception
import aws.sdk.kotlin.services.s3.model.ServerSideEncryption
import aws.sdk.kotlin.services.s3.putObject
import aws.sdk.kotlin.services.s3.uploadPart
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.content.toByteArray
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.result.Result
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * uploadFile as a multipart upload against the test backend's bucket, signed as the guest: three parts, a pause and a
 * resume, a cancel that leaves no upload, SSE-KMS on the Create, a non-ASCII metadata value, which S3 decodes, and
 * S3's multipart ETag for each encryption, which the client computes to check HeadObject's object after a Complete's
 * NoSuchUpload. Swift's MultipartUploadTests ported by name where they port; an SSE upload at or below the threshold
 * is one PutObject here (D16), which UploadFileInstrumentationTest checks, and S3's 2 KB of metadata as sent is
 * checked on both routes.
 * Every object a test stores is under its own TestPrefix; a multipart upload it leaves is aborted where the guest may
 * list them, a failed, cancelled or timed-out test's too, and else left to the prefix's lifecycle rule.
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class MultipartUploadInstrumentationTest : S3DeviceTestBase() {
    private val directory = File(
        ApplicationProvider.getApplicationContext<Context>().cacheDir,
        "s3-client-multipart-${UUID.randomUUID()}"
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

    /** A file of 12 MiB goes up in three parts of 5, 5 and 2 MiB, which S3 joins in order. */
    @Test
    fun aFileOf12MiBGoesUpInThreeParts() = deviceTest {
        // Given: a client with the default threshold and part size, 5 MiB, and a file of 12 MiB in a pattern whose
        // period divides no mebibyte, so a part cut at a wrong offset shows
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("multipart.mp4")
        val data = pattern(12 * MIB)
        val local = file("multipart.mp4", data)
        val options = S3UploadFileOptions {
            contentType = "video/mp4"
            metadata = mapOf("color" to "blue")
        }

        val operation = client.uploadFile(S3Path.fromString(key), local, options)
        val (item, stored, read) = prefix.cleaningUp(client.s3Client, bucket) {
            abortingUploads(client.s3Client, bucket, prefix) {
                // When
                val item = operation.result().valueOrFail().item
                val stored = client.getProperties(S3Path.fromString(key)).valueOrFail()
                Triple(item, stored, client.s3Client.read(bucket, key))
            }
        }

        // Then: the item has the key, the size, the content type, the metadata and an ETag naming three parts; S3 has
        // the same size, ETag and version, the content type and the metadata, and the file's bytes; the final
        // snapshot is every byte, completed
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
        read.shouldNotBeNull().contentEquals(data) shouldBe true
        operation.progress.toList() shouldBe
            listOf(S3TransferProgress(data.size.toLong(), data.size.toLong(), S3TransferState.COMPLETED))
    }

    /** A multipart upload paused once bytes are sent resumes, sends the parts S3 doesn't have, and completes. */
    @Test
    fun aPausedMultipartUploadResumesAndCompletes() = deviceTest {
        // Given: a file of 12 MiB
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("paused.bin")
        val data = pattern(12 * MIB)
        val local = file("paused.bin", data)

        val (item, read) = prefix.cleaningUp(client.s3Client, bucket) {
            abortingUploads(client.s3Client, bucket, prefix) {
                // When: it is paused once its progress shows bytes, and resumed once it shows paused; the test skips if
                // the upload completed before it could pause, and fails if it failed first
                val operation = client.uploadFile(S3Path.fromString(key), local)
                val sending = operation.reaches { it.transferredBytes > 0 }
                assumeTrue("The upload finished before it could be paused.", sending)
                operation.pause()
                val paused = operation.reaches { it.state == S3TransferState.PAUSED }
                assumeTrue("The upload finished before it paused.", paused)
                operation.resume()
                val item = operation.result().valueOrFail().item
                item to client.s3Client.read(bucket, key)
            }
        }

        // Then: the object has the whole file
        item.size shouldBe data.size.toLong()
        read.shouldNotBeNull().contentEquals(data) shouldBe true
    }

    /**
     * A cancelled multipart upload is aborted, so S3 stores no object and soon lists no upload under the prefix; the
     * last check needs `s3:ListBucketMultipartUploads`, which only the dedicated test backend grants, and skips without
     * it.
     */
    @Test
    fun aCancelledMultipartUploadLeavesNoUpload() = deviceTest {
        // Given: a file of 12 MiB
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("cancelled.bin")
        val local = file("cancelled.bin", pattern(12 * MIB))

        prefix.cleaningUp(client.s3Client, bucket) {
            // Its checks inside too, so an upload the client failed to abort is aborted after they fail.
            abortingUploads(client.s3Client, bucket, prefix) {
                // When: it is cancelled once its progress shows bytes; a Complete in flight then decides, so the test
                // skips if the upload completed first, and fails if it failed first
                val operation = client.uploadFile(S3Path.fromString(key), local)
                val sending = operation.reaches { it.transferredBytes > 0 }
                assumeTrue("The upload finished before it could be cancelled.", sending)
                operation.cancel()
                val result = operation.result()
                assumeTrue("The upload completed before the cancel could stop it.", result !is Result.Success)

                // Then: cancelled; S3 stores no object, and soon lists no multipart upload under the prefix
                result.errorOrFail<AmplifyS3CancelledException>()
                client.getProperties(S3Path.fromString(key)).errorOrFail<AmplifyS3NotFoundException>()
                val left = Await.firstOrNull(timeout = 30.seconds) {
                    client.s3Client.uploadsUnder(bucket, prefix).takeIf { it.isEmpty() }
                }
                left.shouldNotBeNull()
            }
        }
    }

    /** A multipart upload with SSE-KMS and the AWS managed key, which its Create asks for, is stored encrypted so. */
    @Test
    fun anUploadWithSseKmsIsEncryptedWithKms() = deviceTest {
        // Given: a file of 6 MiB, over the threshold
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("sse-kms.bin")
        val local = file("sse-kms.bin", pattern(6 * MIB))
        val options = S3UploadFileOptions { serverSideEncryption = S3ServerSideEncryption.AWS_KMS }

        val (item, head) = prefix.cleaningUp(client.s3Client, bucket) {
            abortingUploads(client.s3Client, bucket, prefix) {
                // When
                val item = client.uploadFile(S3Path.fromString(key), local, options).result().valueOrFail().item
                item to client.s3Client.head(bucket, key)
            }
        }

        // Then: S3 encrypted it with KMS and names the key; its ETag names two parts
        head.serverSideEncryption shouldBe ServerSideEncryption.AwsKms
        head.ssekmsKeyId.shouldNotBeNull()
        head.eTag shouldBe item.eTag
        item.eTag.shouldNotBeNull() shouldEndWith "-2\""
    }

    /**
     * A multipart upload with a customer managed key is stored encrypted with it; the role needs `kms:Decrypt` on the
     * key as well as `kms:GenerateDataKey`. Only the dedicated test backend has one, and the test skips without it.
     */
    @Test
    fun anUploadWithACustomerManagedKeyIsEncryptedWithIt() = deviceTest {
        val keyId = IntegConfig.customerManagedKeyId()
        assumeTrue("Needs a customer managed KMS key, which only the dedicated test backend has.", keyId != null)
        checkNotNull(keyId)
        // Given: a file of 6 MiB, over the threshold
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("sse-kms-customer.bin")
        val local = file("sse-kms-customer.bin", pattern(6 * MIB))
        val options = S3UploadFileOptions { serverSideEncryption = S3ServerSideEncryption.awsKms(keyId) }

        val head = prefix.cleaningUp(client.s3Client, bucket) {
            abortingUploads(client.s3Client, bucket, prefix) {
                // When
                client.uploadFile(S3Path.fromString(key), local, options).result().valueOrFail()
                client.s3Client.head(bucket, key)
            }
        }

        // Then: S3 encrypted it with KMS, under that key
        head.serverSideEncryption shouldBe ServerSideEncryption.AwsKms
        head.ssekmsKeyId.shouldNotBeNull() shouldContain keyId
    }

    /**
     * A multipart upload's Create sends a value outside ASCII as an RFC 2047 encoded word, which S3 decodes; each
     * value reads back as S3 returns it, verbatim or encoded again, and decodes to the value.
     */
    @Test
    fun aMultipartUploadStoresANonAsciiMetadataValue() = deviceTest {
        // Given: a file of 6 MiB, and values outside Latin-1 and inside it
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("metadata.bin")
        val local = file("metadata.bin", pattern(6 * MIB))
        val metadata = mapOf("city" to "Zürich", "tokyo" to "東京")

        val (item, stored) = prefix.cleaningUp(client.s3Client, bucket) {
            abortingUploads(client.s3Client, bucket, prefix) {
                // When
                val options = S3UploadFileOptions { this.metadata = metadata }
                val item = client.uploadFile(S3Path.fromString(key), local, options).result().valueOrFail().item
                item to client.getProperties(S3Path.fromString(key)).valueOrFail()
            }
        }

        // Then: the item has the metadata as given, and S3's values decode to it
        item.metadata shouldBe metadata
        decoded(stored.metadata["city"].shouldNotBeNull()) shouldBe "Zürich"
        decoded(stored.metadata["tokyo"].shouldNotBeNull()) shouldBe "東京"
    }

    /**
     * S3 decodes an RFC 2047 encoded word in a metadata header before it stores the value, which both upload routes'
     * metadata counts on (D17). Neither UploadFileInstrumentationTest's aNonAsciiMetadataValueRoundTrips (PutObject)
     * nor aMultipartUploadStoresANonAsciiMetadataValue (the Create) can show it, since S3 may return a decoded value
     * B-encoded, as the client sent it; a Q-encoded word, sent with s3Client, does: it comes back decoded, not as the
     * word sent (Swift's 7feda649a).
     */
    @Test
    fun s3DecodesAnRFC2047EncodedMetadataValue() = deviceTest {
        // Given: the metadata "city" as a Q-encoded word of "Zürich" that encodes its "Z" too, which no encoding S3
        // returns would give back
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("decoded.bin")
        val sent = "=?UTF-8?Q?=5A=C3=BCrich?="

        val city = prefix.cleaningUp(client.s3Client, bucket) {
            // When: s3Client puts a 1-byte object with it, then reads the object's headers
            client.s3Client.putObject {
                this.bucket = bucket
                this.key = key
                metadata = mapOf("city" to sent)
                body = ByteStream.fromBytes("x".encodeToByteArray())
            }
            client.s3Client.head(bucket, key).metadata?.get("city")
        }

        // Then: the object's city, which the test logs, is "Zürich", verbatim or RFC 2047-encoded, and not the Q word
        // sent
        Log.i(TAG, "HeadObject returned the metadata value sent as $sent as: $city")
        city.shouldNotBeNull() shouldNotBe sent
        decoded(city) shouldBe "Zürich"
    }

    /**
     * S3 counts an RFC 2047-encoded metadata value at its encoded size against its 2 KB (Swift's 90a848d4f): both
     * routes send metadata as headers (D17), so uploadFile refuses such metadata with validation on both, before any
     * request, where S3 would refuse it with MetadataTooLarge.
     */
    @Test
    fun s3CountsAnEncodedMetadataValueAtItsEncodedSize() = deviceTest {
        // Given: "description" with 560 "東", 1,691 bytes of UTF-8 and 2,263 as sent, the name counted in both
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val key = prefix.key("metadata-size.bin")
        val value = "東".repeat(560)
        val encoded = "=?UTF-8?B?" + Base64.encodeToString(value.encodeToByteArray(), Base64.NO_WRAP) + "?="
        ("description".length + encoded.length) shouldBe 2_263
        val options = S3UploadFileOptions { metadata = mapOf("description" to value) }

        prefix.cleaningUp(client.s3Client, bucket) {
            abortingUploads(client.s3Client, bucket, prefix) {
                // When: s3Client sends a Create and a PutObject with the encoded word, and uploadFile uploads files of
                // 6 MiB and of 10 bytes with the value
                val create = runCatching {
                    client.s3Client.createMultipartUpload {
                        this.bucket = bucket
                        this.key = key
                        metadata = mapOf("description" to encoded)
                    }
                }.exceptionOrNull()
                val put = runCatching {
                    client.s3Client.putObject {
                        this.bucket = bucket
                        this.key = key
                        metadata = mapOf("description" to encoded)
                        body = ByteStream.fromBytes(ByteArray(10))
                    }
                }.exceptionOrNull()
                val large = client.uploadFile(S3Path.fromString(key), file("large.bin", pattern(6 * MIB)), options)
                    .result()
                val small = client.uploadFile(S3Path.fromString(key), file("small.bin", pattern(10)), options).result()

                // Then: S3 refuses both with MetadataTooLarge, so S3 counts the word as sent; uploadFile refuses both
                // routes with validation, and nothing is stored
                listOf(create, put).forEach { failure ->
                    (failure as? S3Exception).shouldNotBeNull().sdkErrorMetadata.errorCode shouldBe "MetadataTooLarge"
                }
                listOf(large, small).forEach { it.errorOrFail<AmplifyS3ValidationException>() }
                client.getProperties(S3Path.fromString(key)).errorOrFail<AmplifyS3NotFoundException>()
            }
        }
    }

    /**
     * The ETag S3 gives a multipart upload's object is the MD5 of its parts' 16-byte ETag digests, in part order, then
     * "-" and the count, which the client computes to check the object HeadObject finds after a Complete's
     * NoSuchUpload (Swift's c07f97b5f); AWS doesn't document it for each encryption, so this checks it for each.
     */
    @Test
    fun theMultipartETagFormulaHoldsForEachEncryption() = deviceTest {
        // Given: for no encryption, SSE-S3 and SSE-KMS with the AWS managed key, a multipart upload made with s3Client
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val parts = listOf(pattern(5 * MIB), pattern(1))
        val encryptions = listOf(
            "none" to null,
            "sse-s3" to ServerSideEncryption.Aes256,
            "sse-kms" to ServerSideEncryption.AwsKms
        )

        prefix.cleaningUp(client.s3Client, bucket) {
            abortingUploads(client.s3Client, bucket, prefix) {
                encryptions.forEach { (name, encryption) ->
                    // When: a part of 5 MiB and one of a byte are uploaded, and the upload completed
                    val key = prefix.key("etag-$name.bin")
                    val uploadId = client.s3Client.createMultipartUpload {
                        this.bucket = bucket
                        this.key = key
                        serverSideEncryption = encryption
                    }.uploadId.shouldNotBeNull()
                    val completed = parts.mapIndexed { index, bytes ->
                        val eTag = client.s3Client.uploadPart {
                            this.bucket = bucket
                            this.key = key
                            this.uploadId = uploadId
                            partNumber = index + 1
                            body = ByteStream.fromBytes(bytes)
                        }.eTag.shouldNotBeNull()
                        CompletedPart {
                            partNumber = index + 1
                            this.eTag = eTag
                        }
                    }
                    val output = client.s3Client.completeMultipartUpload {
                        this.bucket = bucket
                        this.key = key
                        this.uploadId = uploadId
                        multipartUpload = CompletedMultipartUpload { this.parts = completed }
                    }

                    // Then: its ETag, quotes trimmed, is the MD5 of the two parts' digests, then "-2"
                    output.eTag.shouldNotBeNull().trim('"') shouldBe multipartETag(completed.map { it.eTag.orEmpty() })
                }
            }
        }
    }

    // A file of [data] in the test's own directory.
    private fun file(name: String, data: ByteArray): File = File(directory, name).apply { writeBytes(data) }

    // Whether the operation's progress meets [condition] within a minute; false if the upload completes first. One that
    // fails or is cancelled first fails the test with its result's error rather than letting it skip (Swift's
    // e2768d1b0).
    private suspend fun S3Operation<*>.reaches(condition: (S3TransferProgress) -> Boolean): Boolean {
        val reached = Await.firstOrNull(timeout = 60.seconds) {
            progress.first().takeIf { condition(it) || it.state in ENDED }
        } ?: throw AssertionError("Gave up after 60 s waiting for the upload's progress.")
        if (condition(reached)) return true
        result().valueOrFail()
        return false
    }

    // Runs [block], then aborts each multipart upload S3 lists under [prefix], within TestPrefix.CLEANUP_TIMEOUT of
    // real time, so a test that fails, is cancelled or times out leaves no parts; where the guest may not list them,
    // they are left to the prefix's lifecycle rule (infra/README.md).
    private suspend fun <T> abortingUploads(
        s3Client: S3Client,
        bucket: String,
        prefix: TestPrefix,
        block: suspend () -> T
    ): T = try {
        block()
    } finally {
        // NonCancellable, so a cancelled test still aborts them; Default, so the bound is real time in runTest; a
        // failure here never replaces the block's.
        runCatching {
            withContext(NonCancellable + Dispatchers.Default) {
                withTimeout(TestPrefix.CLEANUP_TIMEOUT) { s3Client.abortUploadsUnder(bucket, prefix) }
            }
        }
    }

    // Aborts each multipart upload S3 lists under [prefix].
    private suspend fun S3Client.abortUploadsUnder(bucket: String, prefix: TestPrefix) {
        listMultipartUploads {
            this.bucket = bucket
            this.prefix = prefix.value
        }.uploads.orEmpty().forEach { upload ->
            abortMultipartUpload {
                this.bucket = bucket
                key = upload.key
                uploadId = upload.uploadId
            }
        }
    }

    // The keys of the multipart uploads S3 lists under [prefix]; skips the test if the guest may not list them.
    private suspend fun S3Client.uploadsUnder(bucket: String, prefix: TestPrefix): List<String> = try {
        listMultipartUploads {
            this.bucket = bucket
            this.prefix = prefix.value
        }.uploads.orEmpty().mapNotNull { it.key }
    } catch (e: S3Exception) {
        assumeTrue(
            "The test role may not list multipart uploads (s3:ListBucketMultipartUploads), so the abort can't be " +
                "checked.",
            e.sdkErrorMetadata.errorCode != "AccessDenied"
        )
        throw e
    }

    private suspend fun S3Client.head(bucket: String, key: String): HeadObjectResponse = headObject {
        this.bucket = bucket
        this.key = key
    }

    private suspend fun S3Client.read(bucket: String, key: String): ByteArray? = getObject(
        GetObjectRequest {
            this.bucket = bucket
            this.key = key
        }
    ) { it.body?.toByteArray() }

    private companion object {
        const val MIB = 1_024 * 1_024

        // Within logcat's 23 characters.
        const val TAG = "S3MultipartUploadTest"

        val ENDED = setOf(S3TransferState.COMPLETED, S3TransferState.FAILED, S3TransferState.CANCELLED)

        // An RFC 2047 encoded word in UTF-8, B or Q, as S3 may return a metadata value that isn't ASCII.
        val encodedWord = Regex("^=\\?(?i:utf-8)\\?(?:[Bb]\\?([A-Za-z0-9+/=]*)|[Qq]\\?([^?]*))\\?=$")

        // [size] bytes in a pattern of period 251, a prime, which divides no mebibyte or part size.
        fun pattern(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

        // The text of [value]'s encoded words, joined across the spaces between them, as Swift's decodingRFC2047 reads
        // it, or [value] as it is when it isn't such words.
        fun decoded(value: String): String {
            val texts = value.split(' ').filter { it.isNotEmpty() }.map { word ->
                val match = encodedWord.matchEntire(word) ?: return value
                val bytes = if (match.groups[1] != null) {
                    Base64.decode(match.groupValues[1], Base64.DEFAULT)
                } else {
                    quotedPrintableBytes(match.groupValues[2]) ?: return value
                }
                String(bytes, Charsets.UTF_8)
            }
            return texts.joinToString("")
        }

        // The bytes of RFC 2047's Q encoding, as Swift's: "_" is a space and "=XX" a byte in hex; null for an "="
        // without two hex digits.
        fun quotedPrintableBytes(text: String): ByteArray? {
            val input = text.encodeToByteArray()
            val bytes = ByteArrayOutputStream()
            var index = 0
            while (index < input.size) {
                when (val byte = input[index].toInt()) {
                    '_'.code -> bytes.write(' '.code)
                    '='.code -> {
                        if (index + 2 >= input.size) return null
                        val hex = input.decodeToString(index + 1, index + 3)
                        bytes.write(hex.toUByteOrNull(16)?.toInt() ?: return null)
                        index += 2
                    }
                    else -> bytes.write(byte)
                }
                index += 1
            }
            return bytes.toByteArray()
        }

        // S3's multipart ETag of parts with [eTags], computed apart from the client's: the MD5 of their digests, then
        // "-" and their count.
        fun multipartETag(eTags: List<String>): String {
            val digests = eTags.flatMap { eTag -> eTag.trim('"').chunked(2).map { it.toInt(16).toByte() } }
            val md5 = MessageDigest.getInstance("MD5").digest(digests.toByteArray())
            return md5.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') } + "-${eTags.size}"
        }
    }
}
