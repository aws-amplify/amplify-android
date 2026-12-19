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
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.CREATE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.JvmFileInspector
import com.amplifyframework.storage.s3.client.support.PartGates
import com.amplifyframework.storage.s3.client.support.aborted
import com.amplifyframework.storage.s3.client.support.abortedUploads
import com.amplifyframework.storage.s3.client.support.callsOf
import com.amplifyframework.storage.s3.client.support.completed
import com.amplifyframework.storage.s3.client.support.created
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.partUploaded
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.sparseFile
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What a multipart upload saves in its bucket's transfer store (§5.11): the upload ID and each part's ETag as they
 * arrive, and a failed or cancelled upload's record, upload ID and all, until the abort of its upload clears or S3
 * refuses it, which the policy sends again as any request (T4, D35, D41), in rewrites that date nothing. Swift's
 * MultipartUploadPersistenceTests ported by name; a result counts as delivered once a result() call returned it.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MultipartUploadPersistenceTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val bucketScope = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)
    private val path = S3Path.fromString(KEY)

    private fun EngineHarness.client() =
        testClient(options = AmplifyS3ClientOptions { multipartUploadThreshold = 100 }, runtime = runtime)

    private suspend fun EngineHarness.quiet() = runtime.registry.coordinator(bucketScope).quiesce()

    // An upload of two parts, 5 MiB and a byte, whose parts' calls run until cancelled, and whose abort answers as
    // [abort] does.
    private fun EngineHarness.runningUpload(abort: Answer): S3Operation<S3UploadResult> {
        transport.script(CREATE, created())
        transport.script(UPLOAD_PART, *Array(2) { waitsFor(CompletableDeferred(), partUploaded) })
        transport.script(ABORT, abort)
        return client().uploadFile(path, sparseFile(folder.root, "video.mov", 5 * MIB + 1))
    }

    @Test
    fun `the upload ID and each part's ETag are saved as they arrive`() = engineTest { engine ->
        // Given: an upload of 5 MiB and a byte with a content type and metadata, whose parts wait at gates and whose
        // Complete is held
        val gates = PartGates()
        val completing = CompletableDeferred<Unit>()
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, gates.answer, gates.answer)
        engine.transport.script(COMPLETE, waitsFor(completing, completed("\"etag-mpu\"", "version-1")))
        val local = File(folder.root, "video.mov").apply { writeBytes(ByteArray((5 * MIB + 1).toInt())) }
        val options = S3UploadFileOptions {
            contentType = "video/quicktime"
            metadata = mapOf("camera" to "X100")
        }
        val operation = engine.client().uploadFile(path, local, options)
        val id = operation.transferId
        runCurrent()

        // When: part 2 completes, then part 1; the stored parts are read while the Complete runs, which then returns
        gates.upload(KEY, 2)
        runCurrent()
        gates.upload(KEY, 1)
        runCurrent()
        val parts = engine.store.stored.single().parts
        completing.complete(Unit)
        operation.result().shouldBeSuccess()
        engine.quiet()

        // Then: written in order: the record waiting without an upload ID; again with it; part 2, then part 1, each
        // at the next revision; the completed record; then, its result taken, the delete
        engine.store.writes shouldBe listOf(
            "upsert $id 1 waiting",
            "upsert $id 2 waiting",
            "part $id 2 3",
            "part $id 1 4",
            "upsert $id 5 completed",
            "delete $id"
        )
        parts.map { Triple(it.number, it.size, it.eTag) } shouldBe
            listOf(Triple(1, 5 * MIB, "\"etag-1\""), Triple(2, 1L, "\"etag-2\""))

        // And: every record is an uploadFile of the key from the file, with its identity, the content type, the
        // metadata and the 5 MiB part size; the upload ID from the second on, and the object's ETag and version last
        val identity = JvmFileInspector.inspect(local)
        val records = engine.store.upserted
        records.forEach { record ->
            record.id shouldBe TransferId(id)
            record.kind shouldBe TransferKind.UPLOAD_FILE
            record.key shouldBe KEY
            record.localPath shouldBe local
            record.sourceSize shouldBe 5 * MIB + 1
            record.sourceMtimeNs shouldBe identity.mtimeNs
            record.sourceInode shouldBe identity.inode
            record.contentType shouldBe "video/quicktime"
            record.metadata shouldBe mapOf("camera" to "X100")
            record.partSize shouldBe 5 * MIB
            record.delivered shouldBe false
            record.lastError.shouldBeNull()
        }
        records.map { it.uploadId } shouldBe listOf(null, "mpu-1", "mpu-1")
        records.map { it.resultETag } shouldBe listOf(null, null, "\"etag-mpu\"")
        records.map { it.resultVersionId } shouldBe listOf(null, null, "version-1")
    }

    @Test
    fun `a cancelled upload's record is kept until its abort clears`() = engineTest { engine ->
        // Given: an upload of two parts whose calls run, and whose abort is held
        val aborting = CompletableDeferred<Unit>()
        val operation = engine.runningUpload(waitsFor(aborting, aborted))
        val id = operation.transferId
        runCurrent()

        // When: it is cancelled, and 5 s later its result taken
        operation.cancel()
        runCurrent()
        advanceTimeBy(5_000)
        operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
        runCurrent()

        // Then: while the abort runs, the cancel was saved at 3, the terminal record at 4, and at 5 the same record
        // marked delivered, each with mpu-1, and nothing was deleted
        engine.transport.callsOf(ABORT).size shouldBe 1
        engine.store.writes shouldBe listOf(
            "upsert $id 1 waiting",
            "upsert $id 2 waiting",
            "upsert $id 3 cancelled",
            "upsert $id 4 cancelled",
            "upsert $id 5 cancelled"
        )
        engine.store.upserted.map { it.uploadId } shouldBe listOf(null, "mpu-1", "mpu-1", "mpu-1", "mpu-1")
        engine.store.upserted.map { it.delivered } shouldBe listOf(false, false, false, false, true)
        engine.store.upserted.last().lastError.shouldNotBeNull().case shouldBe "cancelled"

        // And: the rewrite marking it delivered, 5 s on, dates nothing, so the seven days a record is kept count from
        // its terminal write (§5.11)
        engine.store.upserted.map { it.updatedAtMs } shouldBe List(5) { EPOCH_MS }

        // When: the abort returns
        aborting.complete(Unit)
        engine.quiet()

        // Then: the record is deleted, and the store holds nothing
        engine.store.writes.last() shouldBe "delete $id"
        engine.store.stored.shouldBeEmpty()
    }

    @Test
    fun `a record whose abort fails keeps its upload ID`() = engineTest { engine ->
        // Given: an upload of two parts whose calls run, and whose abort S3 fails with 403 InvalidAccessKeyId, which
        // the policy doesn't retry and new credentials may get past, so it isn't a refusal of the abort
        val operation = engine.runningUpload(throwing(s3Failure(403, "InvalidAccessKeyId")))
        val id = operation.transferId
        runCurrent()

        // When: it is cancelled, and its result taken
        operation.cancel()
        operation.result().shouldBeFailure()
        engine.quiet()

        // Then: the last write is the cancelled record marked delivered, with mpu-1, which a load returns as still to
        // be aborted; nothing was deleted, and the coordinator lets the transfer go
        engine.store.writes shouldBe listOf(
            "upsert $id 1 waiting",
            "upsert $id 2 waiting",
            "upsert $id 3 cancelled",
            "upsert $id 4 cancelled",
            "upsert $id 5 cancelled"
        )
        engine.store.stored.single().record.run {
            status shouldBe TransferStatus.CANCELLED
            uploadId shouldBe "mpu-1"
            delivered shouldBe true
            owesAbort shouldBe true
        }
        engine.runtime.registry.coordinator(bucketScope).snapshot().transfers.shouldBeEmpty()
    }

    @Test
    fun `a record whose abort S3 refuses goes`() = engineTest { engine ->
        // Given: an upload of two parts whose calls run, and whose abort S3 refuses with 403 AccessDenied, as without
        // s3:AbortMultipartUpload, so a later try would be refused too
        val operation = engine.runningUpload(throwing(s3Failure(403, "AccessDenied")))
        val id = operation.transferId
        runCurrent()

        // When: it is cancelled, and its result taken
        operation.cancel()
        operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
        engine.quiet()

        // Then: S3 got one abort; the record lets go of the upload as after a cleared abort, so the last write is its
        // delete, and the store holds nothing for a later launch's cleanup to abort again
        engine.transport.abortedUploads shouldBe listOf("mpu-1")
        engine.store.writes.last() shouldBe "delete $id"
        engine.store.stored.shouldBeEmpty()
    }

    @Test
    fun `an abort that finds no upload clears it`() = engineTest { engine ->
        // Given: an upload of two parts whose calls run, and whose abort is held, then answered with 404 NoSuchUpload
        val aborting = CompletableDeferred<Unit>()
        val operation = engine.runningUpload(waitsFor(aborting, throwing(s3Failure(404, "NoSuchUpload"))))
        val id = operation.transferId
        runCurrent()

        // When: it is cancelled and its result taken, then the abort is let go
        operation.cancel()
        operation.result().shouldBeFailure()
        runCurrent()
        val marked = engine.store.upserted.last()
        aborting.complete(Unit)
        engine.quiet()

        // Then: the cancelled record was saved marked delivered, with mpu-1, then deleted: S3 has no such upload, as
        // after an abort it makes
        marked.uploadId shouldBe "mpu-1"
        marked.delivered shouldBe true
        engine.store.writes.last() shouldBe "delete $id"
        engine.store.stored.shouldBeEmpty()
        engine.transport.abortedUploads shouldBe listOf("mpu-1")
    }

    @Test
    fun `an undelivered record loses its upload ID once the abort clears`() = engineTest { engine ->
        // Given: an upload of two parts whose parts run, part 1's to be refused with 403, whose abort is held, and
        // whose result nothing takes
        val refused = CompletableDeferred<Unit>()
        val aborting = CompletableDeferred<Unit>()
        engine.transport.script(CREATE, created())
        engine.transport.script(
            UPLOAD_PART,
            waitsFor(refused, throwing(s3Failure(403, "AccessDenied"))),
            waitsFor(CompletableDeferred(), partUploaded)
        )
        engine.transport.script(ABORT, waitsFor(aborting, aborted))
        val operation = engine.client().uploadFile(path, sparseFile(folder.root, "video.mov", 5 * MIB + 1))
        val id = operation.transferId

        // When: part 1 fails while part 2 runs, and the abort returns 5 s later
        runCurrent()
        refused.complete(Unit)
        runCurrent()
        advanceTimeBy(5_000)
        aborting.complete(Unit)
        engine.quiet()

        // Then: the failure was saved at 3 and 4 with mpu-1, then at 5 without an upload ID, a rewrite that dates
        // nothing (§5.11); the store holds that record, failed, undelivered, with access denied and S3's status and
        // code, for listTransfers
        engine.store.writes shouldBe listOf(
            "upsert $id 1 waiting",
            "upsert $id 2 waiting",
            "upsert $id 3 failed",
            "upsert $id 4 failed",
            "upsert $id 5 failed"
        )
        engine.store.upserted.map { it.uploadId } shouldBe listOf(null, "mpu-1", "mpu-1", "mpu-1", null)
        engine.store.upserted.map { it.updatedAtMs } shouldBe List(5) { EPOCH_MS }
        engine.store.stored.single().record.run {
            status shouldBe TransferStatus.FAILED
            delivered shouldBe false
            uploadId.shouldBeNull()
            lastError.shouldNotBeNull().run {
                case shouldBe "access_denied"
                status shouldBe 403
                code shouldBe "AccessDenied"
            }
        }
        engine.transport.abortedUploads shouldBe listOf("mpu-1")
        operation.state shouldBe S3TransferState.FAILED
    }

    @Test
    fun `an abort that clears before the terminal write is saved still drops an untaken record's upload ID`() =
        engineTest { engine ->
            // Given: an upload of two parts whose part 1 S3 refuses with 403 while part 2 runs on, and whose terminal
            // write, its fourth, is held
            val refused = CompletableDeferred<Unit>()
            val terminal = CompletableDeferred<Unit>()
            engine.store.holding = { line -> terminal.takeIf { line.endsWith(" 4 failed") } }
            engine.transport.script(CREATE, created())
            engine.transport.script(
                UPLOAD_PART,
                waitsFor(refused, throwing(s3Failure(403, "AccessDenied"))),
                waitsFor(CompletableDeferred(), partUploaded)
            )
            engine.transport.script(ABORT, aborted)
            val operation = engine.client().uploadFile(path, sparseFile(folder.root, "video.mov", 5 * MIB + 1))
            runCurrent()

            // When: part 1 fails, and the abort returns while the terminal write is held; then the write is done, and
            // nothing takes the result
            refused.complete(Unit)
            runCurrent()
            val aborted = engine.transport.abortedUploads
            val delivered = operation.state
            terminal.complete(Unit)
            engine.quiet()

            // Then: the abort cleared before the result was delivered, so the delivery closes the record, which loses
            // the upload ID S3 no longer holds
            aborted shouldBe listOf("mpu-1")
            delivered shouldNotBe S3TransferState.FAILED
            operation.state shouldBe S3TransferState.FAILED
            engine.store.stored.single().record.uploadId.shouldBeNull()
        }

    @Test
    fun `an abort that clears settles only the record of its own upload`() = engineTest { engine ->
        // Given: uploads A and B of two parts each, whose parts run until stopped, and whose aborts wait at gates of
        // their own: A's to be taken, B's to fail with 403 InvalidAccessKeyId, a failure that isn't a refusal
        val gates = mapOf("mpu-a" to CompletableDeferred<Unit>(), "mpu-b" to CompletableDeferred<Unit>())
        val abort: Answer = {
            val uploadId = (request as AbortRequest).uploadId
            gates.getValue(uploadId).await()
            if (uploadId == "mpu-b") throw s3Failure(403, "InvalidAccessKeyId")
            Unit
        }
        engine.transport.script(CREATE, created("mpu-a"), created("mpu-b"))
        engine.transport.script(UPLOAD_PART, *Array(4) { waitsFor(CompletableDeferred(), partUploaded) })
        engine.transport.script(ABORT, abort, abort)
        val uploads = listOf("a", "b").map { name ->
            engine.client().uploadFile(
                S3Path.fromString("public/$name.mov"),
                sparseFile(folder.root, "$name.mov", 5 * MIB + 1)
            ).also { runCurrent() }
        }

        // When: both are cancelled and their results taken; then A's abort is taken, then B's fails
        uploads.forEach { it.cancel() }
        uploads.forEach { it.result().shouldBeFailure() }
        runCurrent()
        val inFlight = engine.transport.abortedUploads
        gates.getValue("mpu-a").complete(Unit)
        runCurrent()
        gates.getValue("mpu-b").complete(Unit)
        engine.quiet()

        // Then: both aborts were in flight at once; A's record went, and B's keeps its upload ID for startup cleanup,
        // marked delivered
        inFlight shouldContainExactlyInAnyOrder listOf("mpu-a", "mpu-b")
        engine.store.stored.map { it.record.uploadId to it.record.delivered } shouldBe listOf("mpu-b" to true)
    }

    @Test
    fun `a record keeps its upload ID while its abort is sent again, and goes once it clears`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: an upload of two parts whose calls run, and whose abort S3 answers with 503 SlowDown, then takes
            val operation = engine.runningUpload(throwing(s3Failure(503, "SlowDown")))
            engine.transport.script(ABORT, aborted)
            val id = operation.transferId
            runCurrent()

            // When: it is cancelled and its result taken; then the clock reaches the abort's backoff's end, 0.25 s
            // with a jitter of one half
            operation.cancel()
            operation.result().shouldBeFailure()
            runCurrent()
            val waiting = engine.store.stored.single().record
            advanceTimeBy(250)
            runCurrent()
            engine.quiet()

            // Then: while the abort backed off, the record kept mpu-1, marked delivered; the second abort cleared it,
            // so it was deleted, and nothing warned
            waiting.uploadId shouldBe "mpu-1"
            waiting.delivered shouldBe true
            engine.transport.abortedUploads shouldBe listOf("mpu-1", "mpu-1")
            engine.store.writes.last() shouldBe "delete $id"
            engine.store.stored.shouldBeEmpty()
            engine.logger.messages.none { (level, _) -> level == LogLevel.Warn } shouldBe true
        }

    private companion object {
        const val KEY = "public/video.mov"
        const val MIB = 1_024L * 1_024
    }
}
