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

import androidx.work.ExistingWorkPolicy.REPLACE
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.api.UPLOAD_STALL_TIMEOUT_SUGGESTION
import com.amplifyframework.storage.s3.client.internal.api.uploadData
import com.amplifyframework.storage.s3.client.internal.client.CredentialsRecorder
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectOutcome
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.perform
import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.FileInspector
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.internal.transport.stageData
import com.amplifyframework.storage.s3.client.internal.transport.stagedFileName
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.CREATE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.JvmFileInspector
import com.amplifyframework.storage.s3.client.support.JvmStagingFiles
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.aborted
import com.amplifyframework.storage.s3.client.support.abortedUploads
import com.amplifyframework.storage.s3.client.support.callsOf
import com.amplifyframework.storage.s3.client.support.complete
import com.amplifyframework.storage.s3.client.support.completed
import com.amplifyframework.storage.s3.client.support.create
import com.amplifyframework.storage.s3.client.support.created
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.part
import com.amplifyframework.storage.s3.client.support.partUploaded
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.region
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * uploadData through a client, on the engine's coordinator with a fake transport, virtual time and a staging directory
 * of the test's own (§5.15, §4.7): the checks before it returns and their order after, the key resolved before anything
 * is written, the staging and its room, the route, the staged copy's records, checks and deletion, pause, resume and
 * cancel, and the memory route of a coordinator that stages nothing. Swift's UploadDataTests ported by name where they
 * port. Robolectric, since a client builds an SDK client.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class UploadDataTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val bucketScope = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)
    private val path = S3Path.fromString(KEY)
    private val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)

    // A client on the engine, its transfers through the engine's fake transport, whose threshold is [threshold].
    private fun EngineHarness.client(threshold: Long = 100, configure: AmplifyS3ClientOptions.Builder.() -> Unit = {}) =
        testClient(
            options = AmplifyS3ClientOptions {
                multipartUploadThreshold = threshold
                configure()
            },
            runtime = runtime
        )

    // [size] bytes in a pattern of period 251, a prime, which divides no mebibyte, part size or step.
    private fun pattern(size: Int) = ByteArray(size) { (it % 251).toByte() }

    // The operation's staged file, in the client's bucket's staging directory.
    private fun EngineHarness.stagedFile(operation: S3Operation<*>): File =
        File(stagingDirectory(bucketScope), TransferId(operation.transferId).stagedFileName())

    private val FakeTransport.Call.put: PutRequest
        get() = request as PutRequest

    // A PutObject's success that keeps the bytes of the file it sends, read as it is sent.
    private fun keepingBody(into: MutableList<ByteArray>, eTag: String = "\"etag-1\""): FakeTransport.Call.() -> Any? =
        {
            into += when (val sent = body) {
                is UploadBody.FileRegion -> sent.file.readBytes()
                is UploadBody.Bytes -> sent.data.copyOfRange(sent.offset, sent.offset + sent.size)
                null -> error("A PutObject has a body.")
            }
            PutOutcome(eTag, null)
        }

    // The operation's latest snapshot.
    private suspend fun S3Operation<*>.snapshot(): S3TransferProgress = progress.first()

    private fun TestScope.advanceTo(seconds: Double) {
        advanceTimeBy((seconds * 1_000).toLong() - currentTime)
        runCurrent()
    }

    // The staging effect, but with steps of [step] bytes, each after [beforeStep]; its failure is the effect's, as
    // perform gives it.
    private fun steppedStaging(
        step: Int,
        beforeStep: suspend (Long) -> Unit
    ): suspend (EffectRequest) -> EffectOutcome = { request ->
        if (request is EffectRequest.Stage) {
            try {
                EffectOutcome.Staged(stageData(request.source, request.file(), request.files, step, beforeStep))
            } catch (e: AmplifyS3Exception) {
                EffectOutcome.Failed(e)
            }
        } else {
            perform(request)
        }
    }

    // The JVM's inspector, recording the file of each inspection.
    private class RecordingInspector : FileInspector {
        val inspected = CopyOnWriteArrayList<File>()

        override fun inspect(file: File): SourceIdentity = JvmFileInspector.inspect(file).also { inspected += file }

        override fun isSameFile(stored: SourceIdentity, now: SourceIdentity, file: File): Boolean =
            JvmFileInspector.isSameFile(stored, now, file)
    }

    // The staging effect, but each staging held at the gate of its turn before it writes anything.
    private fun heldStaging(gates: List<CompletableDeferred<Unit>>): suspend (EffectRequest) -> EffectOutcome {
        val stagings = AtomicInteger()
        return { request ->
            if (request is EffectRequest.Stage) gates[stagings.getAndIncrement()].await()
            perform(request)
        }
    }

    // MARK: The staging and the route

    @Test
    fun `data of the threshold's size is staged, then uploaded with one PutObject of the staged file`() =
        engineTest(directory = folder.root) { engine ->
            // Given: a client whose threshold is 100 bytes, and 100 bytes of data
            val sent = mutableListOf<ByteArray>()
            engine.transport.script(PUT, keepingBody(sent))
            val client = engine.client()
            val data = pattern(100)

            // When
            val operation = client.uploadData(path, data, S3UploadDataOptions { contentType = "text/plain" })
            val result = operation.result()

            // Then: one PutObject of the key in the client's bucket, of the whole staged file, `<transfer ID>.data` in
            // the bucket's staging directory, which held the bytes as it was sent
            val call = engine.transport.calls.single()
            call.put shouldBe PutRequest(
                target = ObjectTarget(bucketScope, KEY, accelerate = false),
                contentType = "text/plain",
                metadata = emptyMap(),
                sse = null,
                contentLength = 100
            )
            call.region.file shouldBe engine.stagedFile(operation)
            call.region.file.name shouldBe "${operation.transferId}.data"
            sent.single().contentEquals(data).shouldBeTrue()

            // And: the value is the object; once the result is delivered the staging directory is empty
            result.shouldBeSuccess().data.item shouldBe S3Item(
                path = KEY,
                size = 100,
                eTag = "\"etag-1\"",
                contentType = "text/plain",
                metadata = emptyMap()
            )
            advanceUntilIdle()
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }

    @Test
    fun `data over the threshold is a multipart upload of the staged file, its records naming it`(): TestResult {
        val inspector = RecordingInspector()
        return engineTest(directory = folder.root, inspector = inspector) { engine ->
            // Given: a client whose threshold is 100 bytes, and 5 MiB and 100 bytes of data
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, partUploaded, partUploaded)
            engine.transport.script(COMPLETE, completed())
            val client = engine.client()
            val data = pattern(5 * MIB + 100)

            // When
            val operation = client.uploadData(path, data)
            val result = operation.result()
            advanceUntilIdle()

            // Then: a Create, then parts 1 and 2 as regions of the staged file, the first 5 MiB and the last 100 bytes,
            // then a Complete of both
            val parts = engine.transport.callsOf(UPLOAD_PART)
            parts.map { it.part.partNumber } shouldBe listOf(1, 2)
            parts.map { it.region.file } shouldBe listOf(engine.stagedFile(operation), engine.stagedFile(operation))
            parts.map { it.region.start to it.region.endInclusive } shouldBe
                listOf(0L to 5L * MIB - 1, 5L * MIB to 5L * MIB + 99)
            engine.transport.callsOf(COMPLETE).single().complete.parts.map { it.number } shouldBe listOf(1, 2)

            // And: every record is uploadData's, naming the staged file and no app file, with every byte and the 5 MiB
            // part size; the value has every byte, and the staging directory is empty once it is delivered
            val records = engine.store.upserted
            records.shouldNotBeEmpty()
            records.forEach { record ->
                withClue(record.status) {
                    record.kind shouldBe TransferKind.UPLOAD_DATA
                    record.stagedName shouldBe engine.stagedFile(operation).name
                    record.localPath.shouldBeNull()
                    record.totalBytes shouldBe data.size.toLong()
                    record.partSize shouldBe 5L * MIB
                }
            }
            result.shouldBeSuccess().data.item.size shouldBe data.size.toLong()
            engine.stagedFiles(bucketScope).shouldBeEmpty()

            // And: the staged file was inspected first, then before each of the two parts and once S3 held both,
            // before the Complete, as an app's file is (D47), and as Swift checks it at each part's copy
            inspector.inspected shouldBe List(4) { engine.stagedFile(operation) }
        }
    }

    @Test
    fun `the client's part size reaches the parts`() = engineTest(directory = folder.root) { engine ->
        // Given: a client whose threshold is 100 bytes and whose part size is 6 MiB, and 12 MiB of data
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, partUploaded, partUploaded)
        engine.transport.script(COMPLETE, completed())
        val client = engine.client { multipartUploadPartSize = 6L * MIB }

        // When
        val operation = client.uploadData(path, pattern(12 * MIB))
        operation.result().shouldBeSuccess().data.item.size shouldBe 12L * MIB

        // Then: two regions of the staged file of 6 MiB each, a Complete naming both, and 6 MiB in every record, as
        // Swift's testTheClientsPartSizeReachesTheParts has them
        val parts = engine.transport.callsOf(UPLOAD_PART)
        parts.map { it.region.start to it.region.endInclusive } shouldBe
            listOf(0L to 6L * MIB - 1, 6L * MIB to 12L * MIB - 1)
        engine.transport.callsOf(COMPLETE).single().complete.parts.map { it.number } shouldBe listOf(1, 2)
        engine.store.upserted.shouldNotBeEmpty()
        engine.store.upserted.map { it.partSize }.distinct() shouldBe listOf(6L * MIB)
    }

    @Test
    fun `data with server-side encryption at or below the threshold is still one PutObject, with its SSE`() =
        engineTest(directory = folder.root) { engine ->
            // Given: 10 bytes with SSE-S3
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()

            // When
            client.uploadData(
                path,
                pattern(10),
                S3UploadDataOptions {
                    serverSideEncryption = S3ServerSideEncryption.AES256
                }
            ).result().shouldBeSuccess()

            // Then: one PutObject that asks for AES256 (D16), where Swift's is one part of a multipart upload
            engine.transport.calls.single().put.sse shouldBe S3ServerSideEncryption.AES256
        }

    @Test
    fun `data without a content type is sent as application octet-stream, on either route`() =
        engineTest(directory = folder.root) { engine ->
            // Given: a client whose threshold is 100 bytes, and uploads at and over it that name no content type
            engine.transport.script(PUT, putSucceeds())
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, partUploaded)
            engine.transport.script(COMPLETE, completed())
            val client = engine.client()

            // When
            val single = client.uploadData(path, pattern(10)).result().shouldBeSuccess().data
            val multipart = client.uploadData(path, pattern(200)).result().shouldBeSuccess().data

            // Then: the PutObject and the Create send the default (D17), and both items and every record have it
            engine.transport.callsOf(PUT).single().put.contentType shouldBe OCTET_STREAM
            engine.transport.callsOf(CREATE).single().create.contentType shouldBe OCTET_STREAM
            listOf(single, multipart).map { it.item.contentType } shouldBe listOf(OCTET_STREAM, OCTET_STREAM)
            engine.store.upserted.shouldNotBeEmpty()
            engine.store.upserted.map { it.contentType }.distinct() shouldBe listOf(OCTET_STREAM)
        }

    @Test
    fun `the coordinator stages in steps, and a cancel between them stops it and deletes its file`(): TestResult {
        // Given: staging in steps of 4 bytes that waits before its second step
        val held = CompletableDeferred<Unit>()
        val steps = mutableListOf<Long>()
        val staging = steppedStaging(step = 4) { written ->
            steps += written
            if (written == 4L) held.await()
        }
        return engineTest(directory = folder.root, runEffect = staging) { engine ->
            val client = engine.client()

            // When: 10 bytes are staged up to the second step, then the upload is cancelled
            val operation = client.uploadData(path, pattern(10))
            runCurrent()
            val stagedBeforeTheCancel = engine.stagedFile(operation).length()
            val snapshot = operation.snapshot()
            operation.cancel()
            advanceUntilIdle()

            // Then: the first step wrote 4 bytes, and the upload showed 0 of 10 waiting; the cancel ended it with the
            // upload's texts, the staging stopped before its second step and deleted its file; nothing was sent or
            // saved
            stagedBeforeTheCancel shouldBe 4
            snapshot shouldBe S3TransferProgress(0, 10, S3TransferState.WAITING)
            steps shouldBe listOf(0L, 4L)
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            operation.snapshot() shouldBe S3TransferProgress(0, 10, S3TransferState.CANCELLED)
            engine.stagedFiles(bucketScope).shouldBeEmpty()
            engine.transport.calls.shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
        }
    }

    @Test
    fun `a staged file that comes back to a cancelled transfer is deleted`(): TestResult {
        // Given: staging that writes the whole file, then waits before it reports
        val reported = CompletableDeferred<Unit>()
        val staging: suspend (EffectRequest) -> EffectOutcome = { request ->
            if (request is EffectRequest.Stage) {
                val file = stageData(request.source, request.file(), request.files)
                reported.await()
                EffectOutcome.Staged(file)
            } else {
                perform(request)
            }
        }
        return engineTest(directory = folder.root, runEffect = staging) { engine ->
            val client = engine.client()
            val operation = client.uploadData(path, pattern(10))
            runCurrent()
            val written = engine.stagedFiles(bucketScope)

            // When: it is cancelled while its staging is about to report, and the report comes before the cancel of
            // its effect, which the finish sends off the pump, lands
            operation.cancel()
            reported.complete(Unit)
            advanceUntilIdle()

            // Then: the file was there, and is gone; the upload is cancelled, with nothing sent
            written shouldBe listOf("${operation.transferId}.data")
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            engine.stagedFiles(bucketScope).shouldBeEmpty()
            engine.transport.calls.shouldBeEmpty()
        }
    }

    @Test
    fun `a device one byte short of the bytes fails with nothing written, and exactly enough uploads`(): TestResult {
        // Given: a volume with room for 99 bytes at its first ask and for 100 after, and staging that records its steps
        val room = JvmStagingFiles { ask -> if (ask == 1) 99 else 100 }
        val steps = mutableListOf<Long>()
        val staging = steppedStaging(step = STEP) { steps += it }
        return engineTest(directory = folder.root, stagingFiles = room, runEffect = staging) { engine ->
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()

            // When: 100 bytes are uploaded, then 100 more
            val short = client.uploadData(path, pattern(100))
            val error = short.result().shouldBeFailure().error
            advanceUntilIdle()
            val stepsWhenShort = steps.toList()
            val stagedWhenShort = engine.stagedFiles(bucketScope)
            val callsWhenShort = engine.transport.calls.size
            val writesWhenShort = engine.store.writes.toList()
            val exact = client.uploadData(path, pattern(100)).result()

            // Then: the first fails with localFile, with the free-storage suggestion, before any step; no file in the
            // staging directory, nothing sent or saved, and a final snapshot of 0 of 100 bytes, failed
            error.shouldBeInstanceOf<AmplifyS3LocalFileException>()
            error.message shouldBe "The data to upload could not be written to the transfer's staging directory."
            error.recoverySuggestion shouldBe "Check that the device has free storage, then start the upload again."
            stepsWhenShort.shouldBeEmpty()
            stagedWhenShort.shouldBeEmpty()
            callsWhenShort shouldBe 0
            writesWhenShort.shouldBeEmpty()
            short.progress.toList() shouldBe listOf(S3TransferProgress(0, 100, S3TransferState.FAILED))

            // And: the second, with exactly the room its bytes need and no margin past them, is staged in one step and
            // sent; each ask was for the 100 bytes alone, as Swift's check asks
            exact.shouldBeSuccess()
            steps shouldBe listOf(0L)
            engine.transport.callsOf(PUT).single().put.contentLength shouldBe 100
            room.needed shouldBe listOf(100L, 100L)
        }
    }

    @Test
    fun `a write that fails fails the upload with localFile, its key resolved once before it`(): TestResult {
        // Given: an identity path whose provider records its calls, and staging that records its start, in one list
        val order = CopyOnWriteArrayList<String>()
        val staging: suspend (EffectRequest) -> EffectOutcome = { request ->
            if (request is EffectRequest.Stage) order += "staging"
            perform(request)
        }
        return engineTest(directory = folder.root, runEffect = staging) { engine ->
            // And: a file in the bucket's staging directory's place
            engine.stagingDirectory(bucketScope).also { it.parentFile!!.mkdirs() }.writeBytes(byteArrayOf(1))
            val client = engine.client {
                identityIdProvider = IdentityIdProvider { "us-east-1:abcd".also { order += "provider" } }
            }

            // When
            val operation = client.uploadData(S3Path.fromIdentityId { "private/$it/notes.txt" }, pattern(10))
            val error = operation.result().shouldBeFailure().error

            // Then: the staging's text, starting again its suggestion, the file system's error redacted underneath;
            // the provider was asked once, before the write, as Swift asks it, and nothing was sent or saved
            error.shouldBeInstanceOf<AmplifyS3LocalFileException>()
            error.message shouldBe "The data to upload could not be written to the transfer's staging directory."
            error.recoverySuggestion shouldBe "Start the upload again."
            order shouldBe listOf("provider", "staging")
            operation.snapshot() shouldBe S3TransferProgress(0, 10, S3TransferState.FAILED)
            engine.transport.calls.shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
        }
    }

    @Test
    fun `an identity path's key resolves before the bytes are written`(): TestResult {
        // Given: a client whose threshold is 100 bytes, staging held before it writes anything, and an identity ID
        // provider that answers "us-east-1:a" until the test says otherwise, counting its calls
        val gates = List(2) { CompletableDeferred<Unit>() }
        return engineTest(directory = folder.root, runEffect = heldStaging(gates)) { engine ->
            engine.transport.script(PUT, putSucceeds())
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, partUploaded)
            engine.transport.script(COMPLETE, completed())
            val identity = AtomicReference("us-east-1:a")
            val asks = AtomicInteger()
            val client = engine.client {
                identityIdProvider = IdentityIdProvider {
                    asks.incrementAndGet()
                    identity.get()
                }
            }
            val path = S3Path.fromIdentityId { "private/$it/notes.txt" }

            // When: 10 bytes are uploaded while their staging is held; the provider then answers "us-east-1:b", and
            // the staging goes on; then the same from "us-east-1:a" with 150 bytes, a multipart upload
            val single = client.uploadData(path, pattern(10))
            runCurrent()
            val asksWhileSingleHeld = asks.get()
            val stagedWhileSingleHeld = engine.stagedFiles(bucketScope)
            identity.set("us-east-1:b")
            gates[0].complete(Unit)
            val singleItem = single.result().shouldBeSuccess().data.item
            advanceUntilIdle()
            identity.set("us-east-1:a")
            val multipart = client.uploadData(path, pattern(150))
            runCurrent()
            val asksWhileMultipartHeld = asks.get()
            val stagedWhileMultipartHeld = engine.stagedFiles(bucketScope)
            identity.set("us-east-1:b")
            gates[1].complete(Unit)
            val multipartItem = multipart.result().shouldBeSuccess().data.item
            advanceUntilIdle()

            // Then: while each staging was held, the provider had been asked once for its upload, and nothing was
            // staged; the PutObject, the Create, every record and both items have the first identity's key; the
            // provider was asked once per upload
            val key = "private/us-east-1:a/notes.txt"
            asksWhileSingleHeld shouldBe 1
            stagedWhileSingleHeld.shouldBeEmpty()
            asksWhileMultipartHeld shouldBe 2
            stagedWhileMultipartHeld.shouldBeEmpty()
            engine.transport.callsOf(PUT).single().put.target.key shouldBe key
            engine.transport.callsOf(CREATE).single().create.target.key shouldBe key
            listOf(singleItem.path, multipartItem.path) shouldBe listOf(key, key)
            engine.store.upserted.shouldNotBeEmpty()
            engine.store.upserted.map { it.key }.distinct() shouldBe listOf(key)
            asks.get() shouldBe 2
        }
    }

    @Test
    fun `an identity path's key that isn't valid fails before anything is written`(): TestResult {
        // Given: staging that counts its starts, and a provider that answers "us-east-1:abcd" and counts its calls
        val stagings = AtomicInteger()
        val staging: suspend (EffectRequest) -> EffectOutcome = { request ->
            if (request is EffectRequest.Stage) stagings.incrementAndGet()
            perform(request)
        }
        return engineTest(directory = folder.root, runEffect = staging) { engine ->
            val asks = AtomicInteger()
            val client = engine.client {
                identityIdProvider = IdentityIdProvider { "us-east-1:abcd".also { asks.incrementAndGet() } }
            }
            val paths = mapOf(
                S3Path.fromIdentityId { "" } to "The path is empty.",
                S3Path.fromIdentityId { "/$it/notes.txt" } to "The path starts with \"/\".",
                S3Path.fromIdentityId { "private/$it/../notes.txt" } to "The path has a \"..\" segment."
            )

            // When: 10 bytes are uploaded to identity paths that resolve to an empty key, to one starting with "/",
            // and to one with a ".." segment
            val errors = paths.keys.map { client.uploadData(it, pattern(10)).result().shouldBeFailure().error }
            advanceUntilIdle()

            // Then: validation, with each key's text, the provider asked once for each; no staging started, so no
            // staging directory exists, and nothing was sent or saved
            errors.forEach { it.shouldBeInstanceOf<AmplifyS3ValidationException>() }
            errors.map { it.message } shouldBe paths.values.toList()
            asks.get() shouldBe 3
            stagings.get() shouldBe 0
            engine.stagingDirectory(bucketScope).exists().shouldBeFalse()
            engine.transport.calls.shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
        }
    }

    @Test
    fun `an upload whose headers S3 can't take fails once the bytes are staged, before its first record`(): TestResult {
        // Given: staging that waits before its only step, and metadata whose name a header can't hold
        val held = CompletableDeferred<Unit>()
        return engineTest(directory = folder.root, runEffect = steppedStaging(step = STEP) { held.await() }) { engine ->
            val client = engine.client()

            // When: the upload waits at its staging, then the staging goes on
            val operation = client.uploadData(
                path,
                pattern(10),
                S3UploadDataOptions {
                    metadata = mapOf("bad:name" to "x")
                }
            )
            runCurrent()
            val whileStaging = operation.state
            val stagedWhileWaiting = engine.stagedFiles(bucketScope)
            held.complete(Unit)
            val error = operation.result().shouldBeFailure().error
            advanceUntilIdle()

            // Then: it still waited while its file was staged; then validation; the staged file is gone, and the store
            // was never written
            whileStaging shouldBe S3TransferState.WAITING
            stagedWhileWaiting shouldBe listOf("${operation.transferId}.data")
            error.shouldBeInstanceOf<AmplifyS3ValidationException>()
            engine.stagedFiles(bucketScope).shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
            engine.transport.calls.shouldBeEmpty()
        }
    }

    // MARK: Records, pause and resume

    @Test
    fun `metadata names equal but for case fail a multipart upload before any request, and one PutObject sends it`() =
        engineTest(directory = folder.root) { engine ->
            // Given: a client whose threshold is 100 bytes, and metadata with two names equal but for case
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()
            val options = S3UploadDataOptions { metadata = mapOf("Camera" to "X100", "camera" to "X200") }

            // When: one upload over the threshold, then one at it
            val multipart = client.uploadData(path, pattern(200), options).result().shouldBeFailure().error
            val single = client.uploadData(path, pattern(10), options).result()
            advanceUntilIdle()

            // Then: the multipart upload fails once its bytes are staged, before any request, with uploadFile's text,
            // as its Create would send only one of the names; the single PutObject goes, as Swift's does; neither
            // leaves its staged copy
            multipart.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                "Two metadata names differ only in case, and a multipart upload sends its metadata as headers, " +
                "whose names ignore case, so it would send only one of them."
            engine.transport.callsOf(CREATE).shouldBeEmpty()
            single.shouldBeSuccess()
            engine.transport.calls.single().put.contentLength shouldBe 10
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }

    @Test
    fun `a paused upload keeps its staged file, which its records name, and the resumed PutObject sends it again`() =
        engineTest(directory = folder.root) { engine ->
            // Given: an upload of 100 bytes whose first PutObject waits, and whose second sends the staged file
            val sent = mutableListOf<ByteArray>()
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), keepingBody(sent))
            val client = engine.client()
            val data = pattern(100)
            val operation = client.uploadData(
                path,
                data,
                S3UploadDataOptions {
                    contentType = "text/plain"
                    metadata = mapOf("color" to "blue")
                }
            )
            runCurrent()

            // When: it is paused
            operation.pause()
            advanceUntilIdle()
            val staged = engine.stagedFile(operation)
            val keptWhilePaused = staged.readBytes()

            // Then: the staged file stays, holding the bytes
            keptWhilePaused.contentEquals(data).shouldBeTrue()
            operation.snapshot().state shouldBe S3TransferState.PAUSED

            // When: it is resumed and completes
            operation.resume()
            operation.result().shouldBeSuccess()
            advanceUntilIdle()

            // Then: the second PutObject sent the staged file again; the store got waiting, paused, waiting and
            // completed, then the delete, each uploadData's record of the key and the staged file with its identity,
            // the content type and the metadata, and no part size or stall timeout of its own; the file is gone
            sent.single().contentEquals(data).shouldBeTrue()
            val id = operation.transferId
            engine.store.writes shouldBe listOf(
                "upsert $id 1 waiting",
                "upsert $id 2 paused",
                "upsert $id 3 waiting",
                "upsert $id 4 completed",
                "delete $id"
            )
            engine.store.upserted.forEach { record ->
                record.kind shouldBe TransferKind.UPLOAD_DATA
                record.key shouldBe KEY
                record.stagedName shouldBe "$id.data"
                record.localPath.shouldBeNull()
                record.sourceSize shouldBe 100
                (record.sourceMtimeNs != null && record.sourceInode != null).shouldBeTrue()
                record.contentType shouldBe "text/plain"
                record.metadata shouldBe mapOf("color" to "blue")
                record.partSize.shouldBeNull()
                record.stallTimeout.shouldBeNull()
            }
            staged.exists().shouldBeFalse()
        }

    @Test
    fun `a pause while the bytes are staged carries over, saving a paused record after the inspection`(): TestResult {
        // Given: staging that waits before its only step
        val held = CompletableDeferred<Unit>()
        return engineTest(directory = folder.root, runEffect = steppedStaging(step = STEP) { held.await() }) { engine ->
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()
            val operation = client.uploadData(path, pattern(10))
            runCurrent()

            // When: it is paused while staged, then the staging ends
            operation.pause()
            runCurrent()
            val whileStaged = operation.snapshot()
            held.complete(Unit)
            advanceUntilIdle()

            // Then: it showed paused at 0 of 10; once staged, inspected and its key checked again, only a paused record
            // was written, and nothing sent; the staged file is kept
            whileStaged shouldBe S3TransferProgress(0, 10, S3TransferState.PAUSED)
            engine.store.writes shouldBe listOf("upsert ${operation.transferId} 1 paused")
            engine.transport.calls.shouldBeEmpty()
            engine.stagedFile(operation).exists().shouldBeTrue()

            // And: a resume sends it
            operation.resume()
            operation.result().shouldBeSuccess()
        }
    }

    @Test
    fun `progress counts out of the data's size from the first snapshot`() =
        engineTest(directory = folder.root) { engine ->
            // Given: a PutObject of 1,000 bytes that reports 400 sent, then waits
            val gate = CompletableDeferred<Unit>()
            engine.transport.script(PUT, {
                checkNotNull(counter).add(400)
                gate.await()
                PutOutcome("\"etag\"", null)
            })
            val client = engine.client(threshold = 1_000)

            // When / Then: 0 of 1,000 waiting as uploadData returns, 400 of 1,000 in progress, then every byte
            val operation = client.uploadData(path, pattern(1_000))
            operation.snapshot() shouldBe S3TransferProgress(0, 1_000, S3TransferState.WAITING)
            runCurrent()
            operation.snapshot() shouldBe S3TransferProgress(400, 1_000, S3TransferState.IN_PROGRESS)
            gate.complete(Unit)
            operation.result().shouldBeSuccess()
            operation.snapshot() shouldBe S3TransferProgress(1_000, 1_000, S3TransferState.COMPLETED)
        }

    @Test
    fun `an empty upload, such as a folder marker, stages an empty file and completes at 0 of 0 bytes, all done`() =
        engineTest(directory = folder.root, stagingFiles = JvmStagingFiles { 0 }) { engine ->
            // Given: a volume that reports no room at all
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()

            // When: no bytes are uploaded to a key ending in "/"
            val operation = client.uploadData(S3Path.fromString("public/folder/"), ByteArray(0))
            val first = operation.snapshot()
            val result = operation.result()
            advanceUntilIdle()

            // Then: 0 of 0 bytes waiting at first, with no fraction; one PutObject of no bytes, sent from the staged
            // file, no room asked; the item has no bytes, the last snapshot is 0 of 0 bytes, completed, its fraction 1,
            // as Swift's is once completed, so a progress bar ends full; and the staged file is gone
            first shouldBe S3TransferProgress(0, 0, S3TransferState.WAITING)
            first.fractionCompleted.shouldBeNull()
            engine.transport.calls.single().put.contentLength shouldBe 0
            engine.transport.calls.single().region.file shouldBe engine.stagedFile(operation)
            engine.stagingFiles.asked.shouldBeEmpty()
            result.shouldBeSuccess().data.item.size shouldBe 0
            operation.snapshot() shouldBe S3TransferProgress(0, 0, S3TransferState.COMPLETED)
            operation.snapshot().fractionCompleted shouldBe 1.0
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }

    @Test
    fun `a credentials provider that can't reach its service leaves the staged copy for the PutObject sent again`() =
        engineTest(directory = folder.root, random = fixedRandom(0.5)) { engine ->
            // Given: a PutObject whose credentials provider can't reach its service, as one behind a dead network fails
            // (D6), then a PutObject that keeps the bytes it sends
            val unreachable = IOException("Unable to resolve host cognito-identity.us-east-1.amazonaws.com")
            val sent = mutableListOf<ByteArray>()
            engine.transport.script(
                PUT,
                {
                    currentCoroutineContext()[CredentialsRecorder]?.lastFailure = unreachable
                    throw unreachable
                },
                keepingBody(sent)
            )
            val client = engine.client()
            val data = pattern(10)

            // When: its first attempt fails, and it waits out its backoff
            val operation = client.uploadData(path, data)
            runCurrent()
            val stateInTheBackoff = operation.state
            val stagedInTheBackoff = engine.stagedFiles(bucketScope)
            val result = operation.result()
            advanceUntilIdle()

            // Then: the failure may pass, so the upload backed off with its staged copy kept, then sent the copy again,
            // the bytes as staged, and completed; the copy went once it ended, as Swift's keeps its bytes through a
            // presign's retry (ea9a560a2)
            stateInTheBackoff shouldBe S3TransferState.WAITING
            stagedInTheBackoff shouldBe listOf("${operation.transferId}.data")
            result.shouldBeSuccess()
            engine.transport.callsOf(PUT) shouldHaveSize 2
            sent.single().contentEquals(data).shouldBeTrue()
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }

    @Test
    fun `a paused upload whose staged file went fails on resume with the client's copy's text`() =
        engineTest(directory = folder.root) { engine ->
            // Given: a paused upload, whose staged file is then deleted
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val client = engine.client()
            val operation = client.uploadData(path, pattern(10))
            runCurrent()
            operation.pause()
            advanceUntilIdle()
            engine.stagedFile(operation).delete().shouldBeTrue()

            // When
            operation.resume()
            val error = operation.result().shouldBeFailure().error

            // Then: the inspection before the next attempt finds it missing, with the copy's texts; no new PutObject
            error.shouldBeInstanceOf<AmplifyS3LocalFileException>()
            error.message shouldBe "The client's copy of the data to upload is missing."
            error.recoverySuggestion shouldBe "Start the upload again."
            engine.transport.callsOf(PUT).size shouldBe 1
        }

    // MARK: The staged file's end

    @Test
    fun `a failed upload deletes its staged file once its record is saved`() =
        engineTest(directory = folder.root) { engine ->
            // Given: a PutObject S3 refuses
            engine.transport.script(PUT, throwing(s3Failure(403, "AccessDenied")))
            val client = engine.client()

            // When
            val operation = client.uploadData(path, pattern(10))
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
            advanceUntilIdle()

            // Then: the failed record was saved, and the file is gone
            engine.store.writes.last { it.startsWith("upsert") } shouldBe "upsert ${operation.transferId} 2 failed"
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }

    @Test
    fun `a cancelled upload deletes its staged file, a multipart one's once it is aborted`() =
        engineTest(directory = folder.root) { engine ->
            // Given: one PutObject and one multipart upload's part that wait
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, waitsFor(CompletableDeferred(), partUploaded))
            engine.transport.script(ABORT, aborted)
            val client = engine.client()
            val single = client.uploadData(path, pattern(10))
            val multipart = client.uploadData(path, pattern(200))
            runCurrent()

            // When
            single.cancel()
            multipart.cancel()
            advanceUntilIdle()

            // Then: both are cancelled, the multipart upload aborted, and neither staged file is left
            single.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            multipart.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            engine.transport.abortedUploads shouldBe listOf("mpu-1")
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }

    @Test
    fun `a store failure leaves the upload in memory, and its staged file still goes`(): TestResult {
        // Given: a store that fails every write
        val store = RecordingTransferStore(failing = { it.startsWith("upsert") })
        return engineTest(store = store, directory = folder.root) { engine ->
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()

            // When
            val operation = client.uploadData(path, pattern(10))
            operation.result().shouldBeSuccess()
            advanceUntilIdle()

            // Then: it completed in memory; the store holds nothing, and the staged file is gone
            store.stored.shouldBeEmpty()
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }
    }

    @Test
    fun `an upload whose operation is released runs on, its record kept for listTransfers, and its file still goes`() =
        engineTest(directory = folder.root) { engine ->
            // Given: an upload whose PutObject waits
            val gate = CompletableDeferred<Unit>()
            engine.transport.script(PUT, waitsFor(gate, putSucceeds()))
            val client = engine.client()
            val operation = client.uploadData(path, pattern(10))
            val id = TransferId(operation.transferId)
            runCurrent()

            // When: its operation is released, as a collection would, then its PutObject returns
            engine.release(id)
            runCurrent()
            gate.complete(Unit)
            advanceUntilIdle()

            // Then: a persisted upload isn't cancelled: it completed, its record is kept undelivered, and its file is
            // gone
            engine.store.stored.single().record.run {
                status shouldBe TransferStatus.COMPLETED
                delivered.shouldBeFalse()
                stagedName shouldBe id.stagedFileName()
            }
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }

    // MARK: A coordinator that stages nothing

    @Test
    fun `a coordinator whose records are kept in memory uploads the array itself, staging nothing`(): TestResult {
        // Given: a store kept in memory, as another process holds the scope's lock (G9)
        val store = RecordingTransferStore(StoreMode.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE))
        return engineTest(store = store, directory = folder.root) { engine ->
            engine.transport.script(PUT, putSucceeds())
            engine.transport.script(CREATE, created())
            engine.transport.script(UPLOAD_PART, partUploaded, partUploaded)
            engine.transport.script(COMPLETE, completed())
            val client = engine.client()
            val small = pattern(100)
            val large = pattern(5 * MIB + 3)

            // When: one upload at the threshold and one over it
            client.uploadData(path, small).result().shouldBeSuccess()
            client.uploadData(path, large).result().shouldBeSuccess()
            advanceUntilIdle()

            // Then: the PutObject sends the app's array, and the parts are regions of the other, never copies; no
            // staging was tried, so no staging directory exists and the room was never asked; the records are
            // uploadData's and name no file
            val put = engine.transport.callsOf(PUT).single().body.shouldBeInstanceOf<UploadBody.Bytes>()
            (put.data === small).shouldBeTrue()
            engine.transport.callsOf(UPLOAD_PART).map { it.body.shouldBeInstanceOf<UploadBody.Bytes>() }.map {
                (it.data === large) to (it.offset to it.size)
            } shouldBe listOf(true to (0 to 5 * MIB), true to (5 * MIB to 3))
            engine.stagingDirectory(bucketScope).exists().shouldBeFalse()
            engine.stagingFiles.asked.shouldBeEmpty()
            store.upserted.shouldNotBeEmpty()
            store.upserted.forEach {
                it.kind shouldBe TransferKind.UPLOAD_DATA
                it.stagedName.shouldBeNull()
                it.localPath.shouldBeNull()
            }
        }
    }

    @Test
    fun `a store out of reach keeps the bytes in memory too`(): TestResult {
        // Given: a store that can't be opened
        val store = RecordingTransferStore(failing = { it == "open" })
        return engineTest(store = store, directory = folder.root) { engine ->
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()

            // When
            client.uploadData(path, pattern(10)).result().shouldBeSuccess()

            // Then: the array was sent, and nothing staged
            engine.transport.calls.single().body.shouldBeInstanceOf<UploadBody.Bytes>()
            engine.stagingDirectory(bucketScope).exists().shouldBeFalse()
        }
    }

    @Test
    fun `a pause while the store loads carries over to an upload from memory`(): TestResult {
        // Given: a store kept in memory, as another process holds the scope's lock, whose open waits at a gate
        val opened = CompletableDeferred<Unit>()
        val store = RecordingTransferStore(StoreMode.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE)).apply {
            holding = { if (it == "open") opened else null }
        }
        return engineTest(store = store, directory = folder.root) { engine ->
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()
            val data = pattern(10)
            val operation = client.uploadData(path, data)
            runCurrent()

            // When: it is paused before the store answers, then the store opens
            operation.pause()
            runCurrent()
            opened.complete(Unit)
            advanceUntilIdle()

            // Then: the upload from memory is paused, with nothing sent
            operation.snapshot().state shouldBe S3TransferState.PAUSED
            engine.transport.calls.shouldBeEmpty()

            // And: a resume sends the array itself
            operation.resume()
            operation.result().shouldBeSuccess()
            val sent = engine.transport.calls.single().body.shouldBeInstanceOf<UploadBody.Bytes>()
            (sent.data === data).shouldBeTrue()
        }
    }

    // MARK: The stream entry

    @Test
    fun `a stream through the bridge's entry is staged, then sent from its copy, its total known once inspected`() =
        engineTest(directory = folder.root) { engine ->
            // Given: a stream of 10 bytes
            val sent = mutableListOf<ByteArray>()
            engine.transport.script(PUT, keepingBody(sent))
            val client = engine.client()
            val data = pattern(10)

            // When: the internal entry the bridge stack calls uploads it
            val operation = client.core.uploadData(
                path,
                StagingSource.Stream(ByteArrayInputStream(data)),
                S3UploadDataOptions.defaults()
            )
            val first = operation.snapshot()
            val result = operation.result()
            advanceUntilIdle()

            // Then: no total at first; one PutObject of the staged copy, of its 10 bytes, which held the stream's; the
            // item has them, and the staged file is gone once delivered
            first shouldBe S3TransferProgress(0, null, S3TransferState.WAITING)
            engine.transport.calls.single().put.contentLength shouldBe 10
            sent.single().contentEquals(data).shouldBeTrue()
            result.shouldBeSuccess().data.item.size shouldBe 10
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }

    @Test
    fun `a stream through the bridge's entry on a coordinator that stages nothing fails unread`(): TestResult {
        // Given: a store kept in memory, as another process holds the scope's lock, and a stream that fails if read
        val store = RecordingTransferStore(StoreMode.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE))
        return engineTest(store = store, directory = folder.root) { engine ->
            val unread = object : InputStream() {
                override fun read(): Int = throw AssertionError("The stream was read.")
            }
            val client = engine.client()

            // When
            val operation = client.core.uploadData(path, StagingSource.Stream(unread), S3UploadDataOptions.defaults())
            val error = operation.result().shouldBeFailure().error

            // Then: transfer, with the stream's texts, and nothing staged or sent
            error.shouldBeInstanceOf<AmplifyS3TransferException>().message shouldBe
                "The stream could not be uploaded, since this bucket's transfers are kept in memory, " +
                "which stages nothing."
            error.recoverySuggestion shouldBe "Read the stream into memory or into a file, then upload that instead."
            engine.stagingDirectory(bucketScope).exists().shouldBeFalse()
            engine.transport.calls.shouldBeEmpty()
        }
    }

    // MARK: The run gate and the hold (PRs 18, 20)

    @Test
    fun `a staging isn't an attempt, so a block of the network neither cuts nor holds it, only the PutObject waits`():
        TestResult {
        // Given: staging held before it writes anything
        val gates = List(1) { CompletableDeferred<Unit>() }
        return engineTest(directory = folder.root, runEffect = heldStaging(gates)) { engine ->
            engine.transport.script(PUT, putSucceeds())
            val coordinator = engine.runtime.registry.coordinator(bucketScope)

            // When: the network is blocked, then an upload is submitted, its staging started behind the closed gate and
            // still in flight at the 2 s cut; the staging then goes on, still blocked
            coordinator.network(usable.copy(blocked = true, epoch = 1))
            val operation = engine.client().uploadData(path, pattern(10))
            advanceTo(3.0)
            val whileBlocked = operation.snapshot()
            gates[0].complete(Unit)
            runCurrent()

            // Then: the gate held nothing and the cut stopped nothing, as no attempt ran; the bytes were staged, the
            // copy inspected and the first record saved, and only the PutObject waits for the gate, unsent
            whileBlocked shouldBe S3TransferProgress(0, 10, S3TransferState.WAITING)
            engine.stagedFiles(bucketScope) shouldBe listOf("${operation.transferId}.data")
            engine.store.writes shouldBe listOf("upsert ${operation.transferId} 1 waiting")
            engine.transport.calls.shouldBeEmpty()
            operation.state shouldBe S3TransferState.WAITING

            // When: the network is unblocked
            coordinator.network(usable.copy(epoch = 1))

            // Then: the PutObject sends the staged copy, which goes once the upload completes
            operation.result().shouldBeSuccess()
            engine.transport.calls.single().region.file shouldBe engine.stagedFile(operation)
            advanceUntilIdle()
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }
    }

    @Test
    fun `a block a second before a quiet PutObject's window ends holds its watchdog, so the cut ends it, no stall`() =
        engineTest(directory = folder.root, random = fixedRandom(0.5)) { engine ->
            // Given: an upload with a 20 s stall timeout whose PutObject moves no byte, so its watchdog's window, open
            // from 10 s, ends at 20 s
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()), putSucceeds("\"fresh\""))
            val coordinator = engine.runtime.registry.coordinator(bucketScope)
            val options = S3UploadDataOptions { progressStallTimeout = S3StallTimeout.Interval(20.seconds) }
            val operation = engine.client().uploadData(path, pattern(10), options)
            runCurrent()

            // When: at 19 s the network is blocked
            advanceTo(19.0)
            coordinator.network(usable.copy(blocked = true, epoch = 1))

            // Then: the gate's change reached the upload past the hand-off, and the closed gate held its watchdog, so
            // the window's end at 20 s stalled nothing
            advanceTo(20.999)
            operation.state shouldBe S3TransferState.IN_PROGRESS
            engine.transport.calls.single().cancelled.shouldBeFalse()

            // When: the block reaches 2 s
            advanceTo(21.0)

            // Then: the cut stopped the PutObject, uncounted, and the upload waits for the gate, its staged copy kept
            engine.transport.calls.single().cancelled.shouldBeTrue()
            operation.state shouldBe S3TransferState.WAITING
            engine.stagedFiles(bucketScope) shouldBe listOf("${operation.transferId}.data")

            // When: the network is unblocked
            coordinator.network(usable.copy(epoch = 1))

            // Then: a fresh PutObject of the staged copy completed the upload, which then deleted the copy
            operation.result().shouldBeSuccess().data.item.eTag shouldBe "\"fresh\""
            engine.transport.calls.map { it.region.file }.distinct() shouldBe listOf(engine.stagedFile(operation))
            advanceUntilIdle()
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }

    @Test
    fun `an upload waits for WorkManager's probe, and the hold counts it while it stages and sends, then lets go`():
        TestResult {
        // Given: staging held before it writes anything
        val gates = List(1) { CompletableDeferred<Unit>() }
        return engineTest(directory = folder.root, runEffect = heldStaging(gates), holds = true) { engine ->
            // And: WorkManager's probe held, and a PutObject that waits for S3
            val fake = checkNotNull(engine.holds)
            val probe = CompletableDeferred<Unit>()
            fake.probeGate = probe
            val answer = CompletableDeferred<Unit>()
            engine.transport.script(PUT, waitsFor(answer, putSucceeds()))
            val coordinator = engine.runtime.registry.coordinator(bucketScope)

            // When: it uploads while the probe is out
            val operation = engine.client().uploadData(path, pattern(10))
            runCurrent()

            // Then: persisted, it waits for WorkManager's answer before its machine starts, so nothing was staged,
            // saved, asked of WorkManager or sent (D53)
            coordinator.snapshot().awaitingWorkManager shouldBe listOf(TransferId(operation.transferId))
            operation.snapshot() shouldBe S3TransferProgress(0, 10, S3TransferState.WAITING)
            engine.stagedFiles(bucketScope).shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
            fake.queries.shouldBeEmpty()
            engine.transport.calls.shouldBeEmpty()

            // When: WorkManager is found
            fake.probeGate = null
            probe.complete(Unit)
            runCurrent()

            // Then: its key resolved and its staging began; it counts for the hold while it stages, before its first
            // record, and the hold rose at once: one query of its scope, then one expedited REPLACE
            coordinator.snapshot().holdRunnable shouldBe 1
            fake.queries shouldBe listOf(bucketScope)
            fake.enqueues.map { it.policy to it.expedited } shouldBe listOf(REPLACE to true)
            engine.store.writes.shouldBeEmpty()

            // When: the staging goes on
            gates[0].complete(Unit)
            runCurrent()

            // Then: its PutObject of the staged copy runs, still counted
            engine.transport.calls.single().region.file shouldBe engine.stagedFile(operation)
            operation.state shouldBe S3TransferState.IN_PROGRESS
            coordinator.snapshot().holdRunnable shouldBe 1

            // When: S3 answers, and 5 s pass
            answer.complete(Unit)
            operation.result().shouldBeSuccess()
            advanceTimeBy(5_000)
            runCurrent()

            // Then: nothing has been runnable for 5 s, so the hold fell, and the staged copy is gone
            coordinator.snapshot().holdRunnable shouldBe 0
            coordinator.snapshot().hold.wanted shouldBe false
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }
    }

    @Test
    fun `a stop of the hold run saves nothing for an uploadData, whose staging and PutObject run on`(): TestResult {
        // Given: staging held before it writes anything
        val gates = List(1) { CompletableDeferred<Unit>() }
        return engineTest(directory = folder.root, runEffect = heldStaging(gates), holds = true) { engine ->
            // And: an upload whose PutObject waits for S3, and the hold run started for it while its bytes are staged
            val fake = checkNotNull(engine.holds)
            val answer = CompletableDeferred<Unit>()
            engine.transport.script(PUT, waitsFor(answer, putSucceeds()))
            val operation = engine.client().uploadData(path, pattern(10))
            runCurrent()
            val staging = fake.start(bucketScope)
            runCurrent()

            // When: WorkManager stops the run while the bytes are staged, then the staging goes on
            fake.stop(staging)
            runCurrent()
            val atTheFirstStop = engine.store.writes.toList()
            gates[0].complete(Unit)
            runCurrent()

            // And: the hold work runs again, and WorkManager stops that run while the PutObject runs
            val sending = fake.start(bucketScope)
            runCurrent()
            val written = engine.store.writes.toList()
            fake.stop(sending)
            runCurrent()
            val atTheSecondStop = engine.store.writes.toList()
            answer.complete(Unit)
            val result = operation.result()

            // Then: neither stop wrote anything (§5.9): the first came before any record, the second reached the upload
            // of the staged copy, whose single PutObject has nothing to checkpoint; the staging went on, the PutObject
            // ran on uncancelled, and its 2xx completed the upload
            atTheFirstStop.shouldBeEmpty()
            written shouldBe listOf("upsert ${operation.transferId} 1 waiting")
            atTheSecondStop shouldBe written
            engine.transport.calls.single().cancelled.shouldBeFalse()
            result.shouldBeSuccess().data.item.size shouldBe 10
        }
    }

    // MARK: The checks before uploadData returns

    @Test
    fun `a stall timeout that isn't valid fails before anything is written`() =
        engineTest(directory = folder.root) { engine ->
            // Given: stall timeouts of 0, of -1 s and an infinite one
            val client = engine.client()
            val invalid = listOf(Duration.ZERO, (-1).seconds, Duration.INFINITE)

            invalid.forEach { duration ->
                withClue(duration) {
                    // When
                    val operation = client.uploadData(
                        path,
                        pattern(10),
                        S3UploadDataOptions {
                            progressStallTimeout = S3StallTimeout.Interval(duration)
                        }
                    )

                    // Then: it has already failed when it returns, with the stall timeout's texts, at 0 of 10 bytes
                    operation.state shouldBe S3TransferState.FAILED
                    val error = operation.result().shouldBeFailure().error
                    error.shouldBeInstanceOf<AmplifyS3ValidationException>()
                    error.recoverySuggestion shouldBe UPLOAD_STALL_TIMEOUT_SUGGESTION
                    operation.progress.toList() shouldBe listOf(S3TransferProgress(0, 10, S3TransferState.FAILED))
                }
            }

            // And: no coordinator was built, nothing staged, sent or saved
            advanceUntilIdle()
            engine.runtime.registry.all.shouldBeEmpty()
            engine.stagingDirectory(bucketScope).exists().shouldBeFalse()
            engine.transport.calls.shouldBeEmpty()
            engine.store.log.shouldBeEmpty()
        }

    @Test
    fun `a key that is invalid without resolving fails before anything is written`() =
        engineTest(directory = folder.root) { engine ->
            // Given: paths whose keys are known not to be valid, and an identity path on a client with no provider
            val client = engine.client()
            val paths = mapOf(
                S3Path.fromString("") to "The path is empty.",
                S3Path.fromString("/notes.txt") to "The path starts with \"/\".",
                S3Path.fromString("a".repeat(1_025)) to
                    "The path is 1025 bytes long in UTF-8; S3 keys are at most 1024 bytes.",
                S3Path.fromString("public/../notes.txt") to "The path has a \"..\" segment.",
                S3Path.fromIdentityId { "private/$it/notes.txt" } to
                    "S3Path.fromIdentityId needs an identity ID provider, and this client has none."
            )

            paths.forEach { (path, message) ->
                withClue(message) {
                    // When
                    val operation = client.uploadData(path, pattern(10))

                    // Then: it has already failed when it returns, with the text the path's resolution gives
                    operation.state shouldBe S3TransferState.FAILED
                    operation.result().shouldBeFailure().error.message shouldBe message
                    operation.snapshot() shouldBe S3TransferProgress(0, 10, S3TransferState.FAILED)
                }
            }

            // And: no coordinator, staging, request or write
            advanceUntilIdle()
            engine.runtime.registry.all.shouldBeEmpty()
            engine.stagingDirectory(bucketScope).exists().shouldBeFalse()
            engine.transport.calls.shouldBeEmpty()
            engine.store.log.shouldBeEmpty()
        }

    @Test
    fun `before it returns the bucket is checked first, then the stall timeout, then the path`() =
        engineTest(directory = folder.root) { engine ->
            // Given: a bucket name the client's buckets lack, a stall timeout of 0 and an empty key, together and apart
            val client = engine.client()
            val zero = S3StallTimeout.Interval(Duration.ZERO)
            val unknown = S3Bucket.fromOutputs("archive")

            // When
            val all = client.uploadData(
                S3Path.fromString(""),
                pattern(10),
                S3UploadDataOptions {
                    bucket = unknown
                    progressStallTimeout = zero
                }
            ).result().shouldBeFailure().error
            val stallAndPath = client.uploadData(
                S3Path.fromString(""),
                pattern(10),
                S3UploadDataOptions {
                    progressStallTimeout = zero
                }
            ).result().shouldBeFailure().error

            // Then
            all.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                "No bucket named \"archive\" is in AmplifyS3ClientConfiguration.buckets."
            stallAndPath.recoverySuggestion shouldBe UPLOAD_STALL_TIMEOUT_SUGGESTION
        }

    @Test
    fun `uploadFile still checks its file before its key`() = engineTest(directory = folder.root) { engine ->
        // Given: a file that isn't there, to an empty key
        val client = engine.client()

        // When
        val error = client.uploadFile(S3Path.fromString(""), File(folder.root, "missing.jpg")).result()
            .shouldBeFailure().error

        // Then: the file's error, from its coordinator, as before
        error.shouldBeInstanceOf<AmplifyS3LocalFileException>().message shouldBe "The file to upload is missing."
        engine.runtime.registry.all.size shouldBe 1
    }

    @Test
    fun `the options' bucket and acceleration reach the upload, staged in that bucket's own directory`() =
        engineTest(directory = folder.root) { engine ->
            // Given: a bucket of the app's own, accelerated
            val other = S3BucketInfo("my-other-bucket", "us-west-2")
            val otherScope = ScopeKey.of(other.bucketName, other.region)
            val sent = mutableListOf<ByteArray>()
            engine.transport.script(PUT, keepingBody(sent))
            val client = engine.client()

            // When
            val operation = client.uploadData(
                path,
                pattern(10),
                S3UploadDataOptions {
                    bucket = S3Bucket.fromBucketInfo(other)
                    useAccelerateEndpoint = true
                }
            )
            operation.result().shouldBeSuccess()

            // Then: an accelerated PutObject of the other bucket, of a file in its own staging directory, on its own
            // coordinator
            val call = engine.transport.calls.single()
            call.put.target shouldBe ObjectTarget(otherScope, KEY, accelerate = true)
            call.region.file.parentFile shouldBe engine.stagingDirectory(otherScope)
            engine.runtime.registry.all.single().scope shouldBe otherScope
        }

    @Test
    fun `the upload's stall timeout wins over the client's, and a stall deletes the staged file`() =
        engineTest(directory = folder.root) { engine ->
            // Given: a client with a 60 s stall timeout, and an upload with its own 20 s, whose PutObject never moves
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val client = engine.client { progressStallTimeout = S3StallTimeout.Interval(60.seconds) }

            // When
            val operation = client.uploadData(
                path,
                pattern(10),
                S3UploadDataOptions {
                    progressStallTimeout = S3StallTimeout.Interval(20.seconds)
                }
            )
            runCurrent()
            advanceTo(21.0)
            val stateAt21 = operation.state
            advanceUntilIdle()

            // Then: it stalled by 21 s, naming 20 seconds, its PutObject cancelled; its records keep its own stall
            // timeout, and its staged file is gone
            stateAt21 shouldBe S3TransferState.FAILED
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>()
                .message shouldBe "The upload made no progress for 20 seconds, so it was stopped."
            engine.transport.calls.single().cancelled.shouldBeTrue()
            engine.store.upserted.map { it.stallTimeout }.distinct() shouldBe
                listOf(S3StallTimeout.Interval(20.seconds))
            engine.stagedFiles(bucketScope).shouldBeEmpty()
        }

    private companion object {
        const val KEY = "public/notes.txt"
        const val MIB = 1_024 * 1_024
        const val STEP = 8 * MIB
        const val OCTET_STREAM = "application/octet-stream"
    }
}
