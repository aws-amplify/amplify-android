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

import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.StoredSse
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.JvmFileInspector
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.moves
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What uploadFile saves (§5.11, D35): Swift's UploadFilePersistenceTests ported by name where they port. The record is
 * written once the key is known, at each pause and resume and at the end, before the handle gets the result (T3), and
 * deleted once a result() call returns it; one that no call took stays, undelivered; a store failure leaves the
 * upload running in memory.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class UploadFilePersistenceTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val bucketScope = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)
    private val path = S3Path.fromString(KEY)

    private fun EngineHarness.client(options: AmplifyS3ClientOptions = AmplifyS3ClientOptions.defaults()) =
        testClient(options = options, runtime = runtime)

    private fun file(size: Int = 100, name: String = "photo.jpg"): File =
        folder.newFile(name).apply { writeBytes(ByteArray(size) { it.toByte() }) }

    // Waits until the bucket's coordinator has applied everything sent to it and its writes are acknowledged.
    private suspend fun EngineHarness.quiet() = runtime.registry.coordinator(bucketScope).quiesce()

    @Test
    fun `the record is written as the upload goes, then deleted once its result is taken`() = engineTest { engine ->
        // Given: an upload with a content type, metadata, SSE-S3 and a stall timeout of its own, whose first PutObject
        // sends 40 bytes and waits, and whose second succeeds
        engine.transport.script(
            PUT,
            moves(40, then = waitsFor(CompletableDeferred(), putSucceeds())),
            returning(PutOutcome("\"etag\"", "version-1"))
        )
        val client = engine.client()
        val local = file(100)
        val options = S3UploadFileOptions {
            contentType = "image/jpeg"
            metadata = mapOf("caption" to "Café")
            serverSideEncryption = S3ServerSideEncryption.AES256
            progressStallTimeout = S3StallTimeout.Interval(90.seconds)
        }
        val operation = client.uploadFile(path, local, options)
        val id = operation.transferId
        runCurrent()

        // When: it is paused and resumed, completes, and its result is taken
        operation.pause()
        runCurrent()
        operation.resume()
        val item = operation.result().shouldBeSuccess().data.item
        engine.quiet()

        // Then: waiting once the key is known, paused, waiting, completed, then deleted, nothing left
        engine.store.writes shouldBe listOf(
            "upsert $id 1 waiting",
            "upsert $id 2 paused",
            "upsert $id 3 waiting",
            "upsert $id 4 completed",
            "delete $id"
        )
        engine.store.stored.shouldBeEmpty()

        // And: every record is an uploadFile of the key from the file, with its identity as inspected, the content
        // type, the metadata, SSE and the upload's own stall timeout, no part size, created at submission and not
        // delivered; the completed one has the object
        val identity = JvmFileInspector.inspect(local)
        engine.store.upserted.forEach { record ->
            record.id shouldBe TransferId(id)
            record.kind shouldBe TransferKind.UPLOAD_FILE
            record.key shouldBe KEY
            record.localPath shouldBe local
            record.sourceSize shouldBe 100
            record.sourceMtimeNs shouldBe identity.mtimeNs
            record.sourceCtimeNs shouldBe identity.ctimeNs
            record.sourceInode shouldBe identity.inode
            record.sourceDevice shouldBe identity.device
            record.totalBytes shouldBe 100
            record.contentType shouldBe "image/jpeg"
            record.metadata shouldBe mapOf("caption" to "Café")
            record.sse shouldBe StoredSse.of(S3ServerSideEncryption.AES256)
            record.stallTimeout shouldBe S3StallTimeout.Interval(90.seconds)
            record.partSize.shouldBeNull()
            record.createdAtMs shouldBe EPOCH_MS
            record.delivered shouldBe false
        }
        val completed = engine.store.upserted.last()
        completed.resultETag shouldBe item.eTag
        completed.resultVersionId shouldBe "version-1"
        completed.resultSize shouldBe 100
        completed.resultContentType shouldBe "image/jpeg"
        completed.resultMetadata shouldBe mapOf("caption" to "Café")
    }

    @Test
    fun `the first record waits for the key, so a pause while the identity ID provider runs is saved with it`() =
        engineTest { engine ->
            // Given: a client whose identity ID provider waits
            val identityAsked = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<String>()
            val client = engine.client(
                AmplifyS3ClientOptions {
                    identityIdProvider = IdentityIdProvider {
                        identityAsked.complete(Unit)
                        answer.await()
                    }
                }
            )
            val operation = client.uploadFile(S3Path.fromIdentityId { "private/$it/photo.jpg" }, file(100))
            identityAsked.await()

            // When: it is paused while the provider runs, which then answers
            operation.pause()
            runCurrent()
            val beforeKey = engine.store.writes
            answer.complete("us-east-1:abcd")
            engine.quiet()

            // Then: nothing was saved before the key was known; then one paused record of the resolved key, and no
            // request was sent
            beforeKey.shouldBeEmpty()
            engine.store.writes shouldBe listOf("upsert ${operation.transferId} 1 paused")
            engine.store.upserted.single().key shouldBe "private/us-east-1:abcd/photo.jpg"
            engine.transport.calls.shouldBeEmpty()
            operation.state shouldBe S3TransferState.PAUSED
            operation.cancel()
            engine.quiet()
        }

    @Test
    fun `a result no result() call took is kept undelivered, a failure with its error, their operations released`() =
        engineTest { engine ->
            // Given: two uploads whose operations are released, one that completes and one that S3 refuses
            engine.transport.script(PUT, putSucceeds(), throwing(s3Failure(403, "AccessDenied")))
            val client = engine.client()
            val completed = client.uploadFile(path, file(10, "completed.bin"))
            runCurrent()
            val refused = client.uploadFile(path, file(10, "refused.bin"))
            listOf(completed, refused).forEach { engine.release(TransferId(it.transferId)) }

            // When: they run to their end, and nothing takes their results
            advanceUntilIdle()
            engine.quiet()

            // Then: neither was cancelled for its release, since both are persisted, and both records stay,
            // undelivered: the completed one, and the failed one with access denied, its status and its code
            val stored = engine.store.stored.associate { it.record.id.value to it.record }
            stored.getValue(completed.transferId).run {
                status shouldBe TransferStatus.COMPLETED
                delivered shouldBe false
            }
            stored.getValue(refused.transferId).run {
                status shouldBe TransferStatus.FAILED
                delivered shouldBe false
                lastError.shouldNotBeNull().run {
                    case shouldBe "access_denied"
                    status shouldBe 403
                    code shouldBe "AccessDenied"
                }
            }
        }

    @Test
    fun `a store that fails the pause write leaves the upload running in memory`() = engineTest(
        store = RecordingTransferStore(failing = { it.endsWith(" paused") })
    ) { engine ->
        // Given: an upload whose first PutObject waits, and whose second succeeds; the store fails paused writes
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), putSucceeds())
        val client = engine.client()
        val operation = client.uploadFile(path, file(100))
        val id = operation.transferId
        runCurrent()

        // When: it is paused and resumed
        operation.pause()
        runCurrent()
        operation.resume()
        val result = operation.result()
        engine.quiet()

        // Then: it completed; after the failed write its record was deleted, and nothing more was written
        result.shouldBeSuccess()
        engine.store.writes shouldBe listOf("upsert $id 1 waiting", "upsert $id 2 paused", "delete $id")
        engine.store.stored.shouldBeEmpty()
    }

    private companion object {
        const val KEY = "public/photo.jpg"
    }
}
