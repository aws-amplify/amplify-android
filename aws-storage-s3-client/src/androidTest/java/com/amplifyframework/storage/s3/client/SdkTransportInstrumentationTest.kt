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
import aws.sdk.kotlin.services.s3.headObject
import aws.sdk.kotlin.services.s3.model.HeadObjectResponse
import aws.sdk.kotlin.services.s3.model.ServerSideEncryption
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.errors.S3Action
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.policy.RetryClass
import com.amplifyframework.storage.s3.client.internal.policy.RetryPolicy
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompleteRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompletedPart
import com.amplifyframework.storage.s3.client.internal.transport.ContentRange
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.DownloadSink
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListPartsRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.PartsPage
import com.amplifyframework.storage.s3.client.internal.transport.ProgressCounter
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.TransferTransport
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The transfer engine's transport against the test backend's bucket, signed as the guest, one SDK call per request:
 * what PutObject and a multipart upload send, as S3 stores it, and what GetObject, HeadObject and ListParts read back.
 * Every object a test stores is under its own TestPrefix; an upload a test leaves is aborted where the guest may abort,
 * and otherwise ended by the prefix's lifecycle rule (infra/README.md).
 */
@OptIn(ExperimentalAmplifyApi::class)
@RunWith(AndroidJUnit4::class)
class SdkTransportInstrumentationTest : S3DeviceTestBase() {
    private val directory = File(
        ApplicationProvider.getApplicationContext<Context>().cacheDir,
        "s3-client-transport-${UUID.randomUUID()}"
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

    /**
     * PutObject from a file stores its content type, its metadata, a value that isn't ASCII as RFC 2047's encoded word
     * and a value with a space at either end without them, as a header carries it, and SSE-S3, counting the payload
     * once; GetObject reads a range of it pinned to its ETag, and HeadObject its size.
     */
    @Test
    fun putObjectStoresItsHeadersAndGetObjectReadsARangeOfIt() = deviceTest {
        // Given: a 256 KiB file of known bytes, a key under a new prefix, and a counter for each request with a body
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val target = target(prefix.key("transport.bin"))
        val data = ByteArray(256 * 1024) { (it % 251).toByte() }
        val file = File(directory, "transport.bin").apply { writeBytes(data) }
        val transport = client.transport()
        val sent = counter(limit = data.size.toLong())
        val received = counter(limit = null)
        val sink = ArraySink(1000)

        val readBack = prefix.cleaningUp(client.s3Client, bucket) {
            // When
            val put = transport.putObject(
                PutRequest(
                    target,
                    contentType = "image/jpeg",
                    metadata = mapOf("camera" to "X100", "caption" to "Café", "draft" to " Draft "),
                    sse = S3ServerSideEncryption.AES256,
                    contentLength = data.size.toLong()
                ),
                UploadBody.FileRegion(file, 0, data.size - 1L),
                sent
            )
            val stored = client.s3Client.headObject {
                this.bucket = bucket
                key = target.key
            }
            val got = transport.getObject(GetRequest(target, S3ByteRange.Closed(1000, 1999), put.eTag), sink, received)
            ReadBack(put, stored, got, transport.headObject(HeadRequest(target)))
        }

        // Then: S3 stored the content type, the ASCII values as they are, the padded one as OkHttp trimmed it, as
        // Swift's Create sends one, the other as an encoded word of its UTF-8, and SSE-S3; the counter counted the
        // payload once
        val (put, stored, got, head) = readBack
        stored.contentType shouldBe "image/jpeg"
        stored.metadata.orEmpty()["camera"] shouldBe "X100"
        stored.metadata.orEmpty()["draft"] shouldBe "Draft"
        decodedWord(stored.metadata.orEmpty()["caption"].shouldNotBeNull()) shouldBe "Café"
        stored.serverSideEncryption shouldBe ServerSideEncryption.Aes256
        sent.drain() shouldBe data.size.toLong()

        // and the range came back as a 206 of those bytes under the upload's ETag, its response reported before them
        got.response.status shouldBe 206
        got.response.contentRange shouldBe ContentRange(1000, 1999, data.size.toLong())
        got.response.eTag.shouldNotBeNull() shouldBe put.eTag
        got.bytes shouldBe 1000
        sink.data shouldBe data.copyOfRange(1000, 2000)
        received.takeResponse() shouldBe got.response
        received.drain() shouldBe 1000

        // and HeadObject read the object's size and ETag
        head.size shouldBe data.size.toLong()
        head.eTag shouldBe put.eTag
    }

    /**
     * A multipart upload from a file: Create carries the content type and metadata, the parts go up last first, and
     * Complete, given them in that order, names them in number order, so S3 joins them in the file's order.
     */
    @Test
    fun aMultipartUploadJoinsItsPartsInNumberOrder() = deviceTest {
        // Given: a file of a 5 MiB first part and a 1 KiB last part, and a key under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val target = target(prefix.key("parts.bin"))
        val data = ByteArray(FIRST_PART + LAST_PART) { (it % 253).toByte() }
        val file = File(directory, "parts.bin").apply { writeBytes(data) }
        val transport = client.transport()
        val tail = ArraySink(LAST_PART)

        val stored = prefix.cleaningUp(client.s3Client, bucket) {
            // When
            val uploadId = transport.createMultipartUpload(
                CreateRequest(target, "application/zip", mapOf("kind" to "parts"), sse = null)
            )
            abortingOnFailure(transport, target, uploadId) {
                val last = transport.uploadPart(
                    PartRequest(target, uploadId, partNumber = 2, contentLength = LAST_PART.toLong()),
                    UploadBody.FileRegion(file, FIRST_PART.toLong(), data.size - 1L),
                    counter(LAST_PART.toLong())
                )
                val first = transport.uploadPart(
                    PartRequest(target, uploadId, partNumber = 1, contentLength = FIRST_PART.toLong()),
                    UploadBody.FileRegion(file, 0, FIRST_PART - 1L),
                    counter(FIRST_PART.toLong())
                )
                transport.completeMultipartUpload(
                    CompleteRequest(target, uploadId, listOf(CompletedPart(2, last), CompletedPart(1, first)))
                )
            }
            transport.getObject(GetRequest(target, S3ByteRange.From(FIRST_PART.toLong()), null), tail, counter(null))
            client.s3Client.headObject {
                this.bucket = bucket
                key = target.key
            }
        }

        // Then: one object of both parts, the content type and metadata Create carried, a two-part ETag, and the
        // last part's bytes at its end
        stored.contentLength shouldBe data.size.toLong()
        stored.contentType shouldBe "application/zip"
        stored.metadata shouldBe mapOf("kind" to "parts")
        stored.eTag.shouldNotBeNull() shouldEndWith "-2\""
        tail.data shouldBe data.copyOfRange(FIRST_PART, data.size)
    }

    /**
     * ListParts reads an upload's one part, and Abort ends the upload, after which ListParts is NoSuchUpload. Skips
     * where the guest may not list parts, as on V2's backend, whose Gen 2 access lacks `s3:ListMultipartUploadParts`
     * and `s3:AbortMultipartUpload` (infra/README.md).
     */
    @Test
    fun listPartsReadsAnUploadsPartsAndAbortEndsTheUpload() = deviceTest {
        // Given: an upload of one 1 KiB part from memory, under a new prefix
        val client = IntegClients.client()
        val bucket = IntegClients.configuration.bucket
        val prefix = TestPrefix.create()
        val target = target(prefix.key("listed.bin"))
        val data = ByteArray(1024) { it.toByte() }
        val transport = client.transport()

        val (eTag, page, afterAbort) = prefix.cleaningUp(client.s3Client, bucket) {
            val uploadId = transport.createMultipartUpload(CreateRequest(target, null, emptyMap(), sse = null))
            abortingOnFailure(transport, target, uploadId) {
                val eTag = transport.uploadPart(
                    PartRequest(target, uploadId, partNumber = 1, contentLength = data.size.toLong()),
                    UploadBody.Bytes(data, 0, data.size),
                    counter(data.size.toLong())
                )

                // When
                val page = runCatching { transport.listParts(ListPartsRequest(target, uploadId), marker = null) }
                page.exceptionOrNull()?.let { error ->
                    val refused = RetryPolicy.classify(AttemptOutcome.Failed(error)) == RetryClass.REFUSED
                    assumeTrue("The guest may not list an upload's parts here (infra/README.md).", !refused)
                }
                transport.abortMultipartUpload(AbortRequest(target, uploadId))
                val afterAbort = runCatching { transport.listParts(ListPartsRequest(target, uploadId), marker = null) }
                Triple(eTag, page.getOrThrow(), afterAbort.exceptionOrNull())
            }
        }

        // Then: the page lists the part with its size and ETag and is the last; after the abort the upload is gone
        page shouldBe PartsPage(listOf(ListedPart(1, data.size.toLong(), eTag)), nextMarker = null)
        val gone = afterAbort.shouldNotBeNull()
        RetryPolicy.classify(AttemptOutcome.Failed(gone)) shouldBe RetryClass.NO_SUCH_UPLOAD
    }

    /**
     * A file gone by the time its body is read fails as the local file's, by its `FileNotFoundException`, and the
     * client's error for it holds no path (§5.7 step 5).
     */
    @Test
    fun aFileGoneBeforeItsBodyIsReadFailsAsTheLocalFiles() = deviceTest {
        // Given: a file deleted after its region was taken, and a key under a new prefix, where nothing is stored
        val client = IntegClients.client()
        val target = target(TestPrefix.create().key("gone.bin"))
        val file = File(directory, "gone.bin").apply { writeBytes(ByteArray(1024)) }
        val body = UploadBody.FileRegion(file, 0, 1023)
        file.delete() shouldBe true

        // When
        val error = runCatching {
            client.transport().putObject(PutRequest(target, null, emptyMap(), null, 1024), body, counter(1024))
        }.exceptionOrNull().shouldNotBeNull()

        // Then: the retry policy fails it as the local file's, and the client's error names no path
        val failed = AttemptOutcome.Failed(error)
        withClue(error.toString()) { RetryPolicy.classify(failed) shouldBe RetryClass.LOCAL_FILE }
        val mapped = RetryPolicy.mapped(failed, S3Action.UPLOAD).shouldBeInstanceOf<AmplifyS3LocalFileException>()
        listOf(mapped.message.orEmpty(), mapped.recoverySuggestion, mapped.toString()).forEach {
            it shouldNotContain file.path
        }
    }

    // What the first test read back: the upload's outcome, S3's own HEAD, the range and the transport's HEAD.
    private data class ReadBack(
        val put: PutOutcome,
        val stored: HeadObjectResponse,
        val got: GetOutcome,
        val head: HeadOutcome
    )

    // A download sink of a known size, its bytes at their positions.
    private class ArraySink(size: Int) : DownloadSink {
        val data = ByteArray(size)

        override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) {
            buffer.copyInto(data, position.toInt(), offset, offset + length)
        }

        override fun truncate(size: Long) = Unit

        override fun force() = Unit
    }

    private companion object {
        // S3's smallest part but the last, and a last part.
        const val FIRST_PART = 5 * 1024 * 1024
        const val LAST_PART = 1024

        // RFC 2047's B encoded word, as S3 returns a metadata value that isn't ASCII.
        val encodedWord = Regex("^=\\?(?i:utf-8)\\?[Bb]\\?([A-Za-z0-9+/=]*)\\?=$")

        // The client's transfer transport, as the engine gets it.
        fun AmplifyS3Client.transport(): TransferTransport = core.context.transport

        // The default bucket's object [key], never accelerated: V2's bucket has no acceleration.
        fun target(key: String): ObjectTarget {
            val configuration = IntegClients.configuration
            return ObjectTarget(ScopeKey.of(configuration.bucket, configuration.region), key, accelerate = false)
        }

        // An attempt's counter, whose posts no pump reads.
        fun counter(limit: Long?) = ProgressCounter(AttemptTag(TransferId.random(), 0, 1), limit) { }

        fun decodedWord(value: String): String {
            val match = encodedWord.matchEntire(value) ?: throw AssertionError("Not an encoded word: $value")
            return String(Base64.decode(match.groupValues[1], Base64.DEFAULT), Charsets.UTF_8)
        }

        // Runs [block]; when it fails, aborts [uploadId] as well as the guest may, then rethrows.
        suspend fun <T> abortingOnFailure(
            transport: TransferTransport,
            target: ObjectTarget,
            uploadId: String,
            block: suspend () -> T
        ): T = try {
            block()
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                runCatching { transport.abortMultipartUpload(AbortRequest(target, uploadId)) }
                    .exceptionOrNull()
                    ?.let(error::addSuppressed)
            }
            throw error
        }
    }
}
