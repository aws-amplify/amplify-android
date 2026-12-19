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

import android.system.ErrnoException
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.PAUSED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.PumpDispatcher
import com.amplifyframework.storage.s3.client.internal.coordinator.Reattach
import com.amplifyframework.storage.s3.client.internal.coordinator.perform
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.machines.DownloadDestination
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.SQLiteTransferStore
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.PartialFileSink
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.CREATE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.SAVED_OBJECT
import com.amplifyframework.storage.s3.client.support.aborted
import com.amplifyframework.storage.s3.client.support.created
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.gets
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.savedDownload
import com.amplifyframework.storage.s3.client.support.servesHeld
import com.amplifyframework.storage.s3.client.support.testClient
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * listTransfers through the client (D37, §5.17), Swift's ListTransfersTests ported by name where they port, on the
 * engine harness's runtime: a fake transport, virtual time and the JVM's file seams, behind a real AmplifyS3Client.
 * Which transfers it lists, in which order, with which operation; a finished one once, in two phases, also while its
 * abort is in flight; a download whose record says more, or less, than its handle; a closed client's paused upload; its
 * bucket; the store out of reach or refused; WorkManager's answer; and the user of its client's context the call holds
 * while it waits. Building the client reads `android.os.Build`, and an unopenable partial needs the platform's
 * `ErrnoException`, hence Robolectric.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ListTransfersTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val defaultScope = ScopeKey.of(testConfiguration.bucket, testConfiguration.region)
    private val defaultBucket = S3BucketInfo(testConfiguration.bucket, testConfiguration.region)
    private val path = S3Path.fromString(KEY)

    // A client whose transfers run on [engine]'s runtime, so on its fake transport, files and virtual time.
    private fun EngineHarness.client(
        configuration: AmplifyS3ClientConfiguration = testConfiguration,
        options: AmplifyS3ClientOptions = AmplifyS3ClientOptions.defaults()
    ) = testClient(configuration = configuration, options = options, runtime = runtime)

    private fun file(size: Int = 10, name: String = "photo.jpg"): File =
        folder.newFile(name).apply { writeBytes(ByteArray(size) { it.toByte() }) }

    // Waits until the default bucket's coordinator has applied everything sent to it and its writes are acknowledged.
    private suspend fun EngineHarness.quiet() = runtime.registry.coordinator(defaultScope).quiesce()

    // A PutObject that waits for [gate], then succeeds.
    private fun heldPut(gate: CompletableDeferred<Unit> = CompletableDeferred()) = waitsFor(gate, putSucceeds())

    private fun S3Transfer.uploadOperation(): S3Operation<S3UploadResult> =
        kind.shouldBeInstanceOf<S3Transfer.Kind.Upload>().operation

    private fun S3Transfer.downloadOperation(): S3Operation<S3DownloadResult> =
        kind.shouldBeInstanceOf<S3Transfer.Kind.Download>().operation

    @Test
    fun `a running upload is listed with its own operation, and what it is`() = engineTest { engine ->
        // Given: an upload of a local file to public/photo.jpg, submitted at 5 s, whose PutObject runs, and whose
        // operation the app holds
        engine.transport.script(PUT, heldPut())
        val client = engine.client()
        val local = file()
        advanceTimeBy(5_000)
        val operation = client.uploadFile(path, local)
        runCurrent()

        // When: the default bucket's transfers are listed
        val listed = client.listTransfers().shouldBeSuccess().data

        // Then: the upload alone, with that same operation and its ID, its key, the default bucket and region, the
        // local file and when it was submitted
        val transfer = listed.single()
        transfer.uploadOperation() shouldBeSameInstanceAs operation
        transfer.transferId shouldBe operation.transferId
        transfer.path shouldBe KEY
        transfer.bucket shouldBe defaultBucket
        transfer.localFile shouldBe local
        transfer.createdAt shouldBe Instant.fromEpochMilliseconds(EPOCH_MS + 5_000)
        operation.state shouldBe IN_PROGRESS
    }

    @Test
    fun `every persisted kind is listed oldest first, each with its local file, and downloadData never is`() =
        engineTest(directory = folder.newFolder("staging")) { engine ->
            // Given: an uploadFile submitted at 1 s, an uploadData at 2 s, a downloadFile at 3 s and a downloadData at
            // 4 s, all running
            engine.transport.script(PUT, heldPut(), heldPut())
            engine.transport.script(
                GET,
                servesHeld(wholeObject(1_000), objectBytes(1_000), before = 100),
                servesHeld(wholeObject(1_000), objectBytes(1_000), before = 100)
            )
            val client = engine.client()
            val local = file()
            val destination = File(folder.newFolder("downloads"), "video.mp4")
            advanceTimeBy(1_000)
            val upload = client.uploadFile(path, local)
            runCurrent()
            advanceTimeBy(1_000)
            val data = client.uploadData(S3Path.fromString("public/notes.txt"), ByteArray(10) { it.toByte() })
            runCurrent()
            advanceTimeBy(1_000)
            val download = client.downloadFile(S3Path.fromString("public/video.mp4"), destination)
            runCurrent()
            advanceTimeBy(1_000)
            val memory = client.downloadData(S3Path.fromString("public/song.mp3"))
            runCurrent()

            // When
            val listed = client.listTransfers().shouldBeSuccess().data

            // Then: the three persisted ones in the order they started, two uploads and a download with their own
            // operations, the uploadFile's file, no file for the uploadData, and the download's destination; the
            // downloadData, running, is not listed
            listed.map { it.transferId } shouldBe listOf(upload.transferId, data.transferId, download.transferId)
            listed[0].uploadOperation() shouldBeSameInstanceAs upload
            listed[1].uploadOperation() shouldBeSameInstanceAs data
            listed[2].downloadOperation() shouldBeSameInstanceAs download
            listed.map { it.localFile } shouldBe listOf(local, null, destination)
            listed.map { it.path } shouldBe listOf(KEY, "public/notes.txt", "public/video.mp4")
            listed.map { it.bucket } shouldBe listOf(defaultBucket, defaultBucket, defaultBucket)
            listed.map { it.createdAt } shouldBe listOf(
                Instant.fromEpochMilliseconds(EPOCH_MS + 1_000),
                Instant.fromEpochMilliseconds(EPOCH_MS + 2_000),
                Instant.fromEpochMilliseconds(EPOCH_MS + 3_000)
            )
            memory.state shouldBe IN_PROGRESS
        }

    @Test
    fun `a transfer whose operation was released is listed with a new one, which two lists at once agree on`() =
        engineTest { engine ->
            // Given: a running upload whose operation the app has released
            val gate = CompletableDeferred<Unit>()
            engine.transport.script(PUT, waitsFor(gate, putSucceeds("\"etag-1\"")))
            val client = engine.client()
            val original = client.uploadFile(path, file())
            val id = original.transferId
            runCurrent()
            engine.release(TransferId(id))
            runCurrent()

            // When: the transfers are listed twice at once, and then the PutObject completes
            val first = async { client.listTransfers() }
            val second = async { client.listTransfers() }
            val one = first.await().shouldBeSuccess().data
            val other = second.await().shouldBeSuccess().data

            // Then: both have the upload with one and the same new operation, of its ID, in progress; its result is the
            // uploaded object
            one.map { it.transferId } shouldBe listOf(id)
            other.map { it.transferId } shouldBe listOf(id)
            val relisted = one.single().uploadOperation()
            other.single().uploadOperation() shouldBeSameInstanceAs relisted
            relisted shouldNotBeSameInstanceAs original
            relisted.transferId shouldBe id
            relisted.state shouldBe IN_PROGRESS
            gate.complete(Unit)
            relisted.result().shouldBeSuccess().data.item.eTag shouldBe "\"etag-1\""
        }

    @Test
    fun `an operation a progress collector holds is listed as that same instance, though the app let go of it`() =
        engineTest(gcReleases = true, timeout = 30.seconds) { engine ->
            // Given: a running upload whose operation the app let go of, keeping a weak reference, while a collector
            // still collects its progress, whose flow holds the operation (G8)
            val gate = CompletableDeferred<Unit>()
            engine.transport.script(PUT, heldPut(gate))
            val client = engine.client()
            val (watched, collector) = uploadWhileCollected(client, file())
            runCurrent()
            repeat(5) { System.gc() }

            // When
            val listed = client.listTransfers().shouldBeSuccess().data

            // Then: the collected operation is still there, and listed as itself (D34)
            val held = watched.get().shouldNotBeNull()
            listed.single().uploadOperation() shouldBeSameInstanceAs held
            gate.complete(Unit)
            collector.join()
        }

    // Starts an upload of [local] and a collector of its progress, so only the collector's flow holds the operation.
    private fun TestScope.uploadWhileCollected(
        client: AmplifyS3Client,
        local: File
    ): Pair<WeakReference<S3Operation<S3UploadResult>>, Job> {
        val operation = client.uploadFile(path, local)
        val progress = operation.progress
        return WeakReference(operation) to launch { progress.collect {} }
    }

    @Test
    fun `a finished transfer no result() call took is listed once, then its record goes`() = engineTest { engine ->
        // Given: an upload whose operation was released while it ran, and which then completed, so the store keeps its
        // completed record, undelivered
        val gate = CompletableDeferred<Unit>()
        engine.transport.script(PUT, waitsFor(gate, returning(PutOutcome("\"etag-1\"", "version-1"))))
        val client = engine.client()
        val id = client.uploadFile(path, file()).transferId
        runCurrent()
        engine.release(TransferId(id))
        gate.complete(Unit)
        advanceUntilIdle()
        engine.quiet()
        engine.store.writes shouldBe listOf("upsert $id 1 waiting", "upsert $id 2 completed")

        // When: the transfers are listed, and listed again
        val listed = client.listTransfers().shouldBeSuccess().data

        // Then: the first list has the upload, completed, its result the object at once; the record is then deleted,
        // and the second list is empty
        listed.map { it.transferId } shouldBe listOf(id)
        val finished = listed.single().uploadOperation()
        finished.state shouldBe COMPLETED
        finished.result().shouldBeSuccess().data.item shouldBe S3Item(
            path = KEY,
            size = 10,
            eTag = "\"etag-1\"",
            contentType = "application/octet-stream",
            versionId = "version-1"
        )
        engine.quiet()
        engine.store.writes shouldBe listOf("upsert $id 1 waiting", "upsert $id 2 completed", "delete $id")
        client.listTransfers().shouldBeSuccess().data.shouldBeEmpty()
    }

    @Test
    fun `a downloadFile finishing with no result() call is listed once, its result naming its local file`() =
        engineTest { engine ->
            // Given: a download to a local file whose operation was released while it ran, and which then completed
            // (Swift's testADownloadFileFinishingWithNoHandleIsListedOnce)
            val gate = CompletableDeferred<Unit>()
            val bytes = objectBytes(10)
            engine.transport.script(GET, servesHeld(wholeObject(10), bytes, before = 0, gate = gate))
            val client = engine.client()
            val destination = File(folder.newFolder("downloads"), "video.mp4")
            val id = client.downloadFile(S3Path.fromString("public/video.mp4"), destination).transferId
            runCurrent()
            engine.release(TransferId(id))
            gate.complete(Unit)
            advanceUntilIdle()

            // When: the transfers are listed, its result taken from the list, and they are listed again
            val listed = client.listTransfers().shouldBeSuccess().data
            val result = listed.single().downloadOperation().result().shouldBeSuccess().data
            val again = client.listTransfers().shouldBeSuccess().data

            // Then: the first list has it as a download of its local file, whose result names that file, which holds
            // the object; the second list is empty
            listed.map { it.transferId } shouldBe listOf(id)
            listed.single().localFile shouldBe destination
            result.localFile shouldBe destination
            destination.readBytes().contentEquals(bytes) shouldBe true
            again.shouldBeEmpty()
        }

    @Test
    fun `a cancelled download is listed unfinished until its partial is deleted, then once, cancelled`(): TestResult {
        val deletes = CompletableDeferred<Unit>()
        return engineTest(
            runEffect = { request ->
                // Every file's delete waits until the test lets it go.
                if (request is EffectRequest.DeleteFile) deletes.await()
                perform(request)
            }
        ) { engine ->
            // Given: a download to a local file with 4 of its 10 bytes received, which the app cancels: its record is
            // saved cancelled at once, but it ends only once its partial is deleted, which waits (PR 22's note)
            engine.transport.script(GET, servesHeld(wholeObject(10), objectBytes(10), before = 4))
            val client = engine.client()
            val destination = File(folder.newFolder("downloads"), "video.mp4")
            val operation = client.downloadFile(S3Path.fromString("public/video.mp4"), destination)
            val id = operation.transferId
            advanceUntilIdle()
            operation.cancel()
            advanceUntilIdle()
            engine.quiet()
            val saved = engine.store.stored.single().record.status

            // When: the transfers are listed while the delete waits, then once it is done, and again
            val whileDeleting = client.listTransfers().shouldBeSuccess().data
            val stateWhileDeleting = operation.state
            deletes.complete(Unit)
            advanceUntilIdle()
            val listed = client.listTransfers().shouldBeSuccess().data
            val again = client.listTransfers().shouldBeSuccess().data
            engine.quiet()

            // Then: the first list had it unfinished, as the app's own operation, though its record said cancelled; once
            // its partial went it ended cancelled, the next list handed it out once, as that operation, and its record
            // then went; the last list is empty, and the folder holds no file
            saved shouldBe TransferStatus.CANCELLED
            whileDeleting.single().downloadOperation() shouldBeSameInstanceAs operation
            stateWhileDeleting shouldBe IN_PROGRESS
            listed.single().downloadOperation() shouldBeSameInstanceAs operation
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            again.shouldBeEmpty()
            engine.store.writes.last() shouldBe "delete $id"
            destination.parentFile.shouldNotBeNull().list().orEmpty().toList().shouldBeEmpty()
        }
    }

    @Test
    fun `a saved download restarted under its next partial name is listed with the bytes it had`(): TestResult {
        // The saved download's partial refuses its open with EACCES, as Android's open does; any other file opens.
        val refused = AtomicReference<File?>()
        val partials = { file: File ->
            PartialFileSink(file) { opened ->
                if (opened == refused.get()) {
                    throw FileNotFoundException("${opened.path}: open failed").apply {
                        initCause(ErrnoException("open", EACCES))
                    }
                }
                RandomAccessFile(opened, "rw")
            }
        }
        return engineTest(partialFiles = partials) { engine ->
            // Given: a download an earlier process saved at 400 of 1,000 bytes, its partial there but no longer the
            // app's to open, as after a device crash in a shared folder, whose next GetObject waits; a client of the
            // bucket, which then warms up, so the download goes on from 0 under its next partial name, saved with no
            // bytes, while it shows the 400 it had (T9, PR 22's note)
            val local = File(folder.newFolder("downloads"), "video.mp4")
            val record = savedDownload(local)
            val old = File(local.parentFile, checkNotNull(record.partialName))
            refused.set(old)
            engine.store.seed(record)
            val gate = CompletableDeferred<Unit>()
            engine.transport.script(GET, servesHeld(wholeObject(1_000), SAVED_OBJECT, before = 0, gate = gate))
            val client = engine.client()
            engine.runtime.registry.coordinator(defaultScope).warmStart()
            advanceUntilIdle()
            val saved = engine.store.upserted.map { it.partialName to it.bytesTransferred }

            // When: the transfers are listed while that GetObject waits, and it then completes
            val operation = client.listTransfers().shouldBeSuccess().data.single().downloadOperation()
            val shown = operation.progress.first()
            gate.complete(Unit)
            val result = operation.result().shouldBeSuccess().data

            // Then: its record named the next partial with no bytes, while the listed operation showed the 400 of 1,000
            // it had, in progress; it asked for the whole object with If-Match, and its result names the local file,
            // which holds the object
            saved shouldBe listOf(old.name to 400L, DownloadDestination.partialName(local, record.id, 1) to 0L)
            shown shouldBe S3TransferProgress(400, 1_000, IN_PROGRESS)
            engine.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(null to ETAG_1)
            result.localFile shouldBe local
            local.readBytes().contentEquals(SAVED_OBJECT) shouldBe true
        }
    }

    @Test
    fun `a result only a progress collector saw is listed once, and its record then goes`() = engineTest { engine ->
        // Given: an upload whose progress the app collects, which S3 refuses with 403 AccessDenied; once its collector
        // has the final snapshot, the app lets go of its operation, never calling result() (MC 15)
        val gate = CompletableDeferred<Unit>()
        engine.transport.script(PUT, waitsFor(gate, throwing(s3Failure(403, "AccessDenied"))))
        val client = engine.client()
        val operation = client.uploadFile(path, file())
        val id = operation.transferId
        val seen = async { operation.progress.toList() }
        runCurrent()
        gate.complete(Unit)
        val snapshots = seen.await()
        engine.release(TransferId(id))
        engine.quiet()

        // When: the transfers are listed, and listed again
        val listed = client.listTransfers().shouldBeSuccess().data

        // Then: the collector got the failed final snapshot, and the store kept the failed record; the first list has
        // the upload, failed with access denied; the record is then deleted, and the second list is empty
        snapshots.last().state shouldBe FAILED
        listed.map { it.transferId } shouldBe listOf(id)
        val failed = listed.single().uploadOperation()
        failed.state shouldBe FAILED
        failed.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
        engine.quiet()
        engine.store.writes shouldBe listOf("upsert $id 1 waiting", "upsert $id 2 failed", "delete $id")
        client.listTransfers().shouldBeSuccess().data.shouldBeEmpty()
    }

    @Test
    fun `a failed upload is listed once while its abort is in flight`() = engineTest { engine ->
        // Given: a multipart upload whose operation the app let go of, and whose part then failed with S3's 403
        // AccessDenied, so it ended and sent its AbortMultipartUpload, which S3 holds (Swift's
        // testAFailedUploadIsListedOnceWhileItsAbortIsInFlight)
        val part = CompletableDeferred<Unit>()
        val abort = CompletableDeferred<Unit>()
        engine.transport.script(CREATE, created())
        engine.transport.script(UPLOAD_PART, waitsFor(part, throwing(s3Failure(403, "AccessDenied"))))
        engine.transport.script(ABORT, waitsFor(abort, aborted))
        val client = engine.client(options = AmplifyS3ClientOptions { multipartUploadThreshold = 100 })
        val id = client.uploadFile(path, file(101)).transferId
        runCurrent()
        engine.release(TransferId(id))
        engine.quiet()
        part.complete(Unit)
        advanceUntilIdle()
        engine.quiet()
        val beforeTheList = engine.runtime.registry.coordinator(defaultScope).snapshot()

        // When: the transfers are listed while the abort is held, then the abort goes through, and they are listed
        // again
        val listed = client.listTransfers().shouldBeSuccess().data
        val error = listed.single().uploadOperation().result().shouldBeFailure().error
        engine.quiet()
        val marked = engine.store.stored.single().record
        abort.complete(Unit)
        advanceUntilIdle()
        engine.quiet()
        val again = client.listTransfers().shouldBeSuccess().data

        // Then: its result went to no result() call, its record waiting for the abort; the first list has the upload,
        // failed with AccessDenied, and its record is saved delivered, keeping the upload ID; once the abort clears the
        // record is deleted, and the second list is empty
        beforeTheList.abortsInFlight shouldBe setOf("mpu-1")
        listed.map { it.transferId } shouldBe listOf(id)
        error.shouldBeInstanceOf<AmplifyS3AccessDeniedException>()
        marked.delivered shouldBe true
        marked.uploadId shouldBe "mpu-1"
        engine.store.writes.last() shouldBe "delete $id"
        again.shouldBeEmpty()
    }

    @Test
    fun `a finished transfer whose operation the app holds, untaken, is listed once with that operation`() =
        engineTest { engine ->
            // Given: an upload that completed, whose operation the app holds without calling result()
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()
            val operation = client.uploadFile(path, file())
            val id = operation.transferId
            advanceUntilIdle()

            // When: the transfers are listed twice, and the app then calls result()
            val listed = client.listTransfers().shouldBeSuccess().data
            val again = client.listTransfers().shouldBeSuccess().data
            val result = operation.result()
            engine.quiet()

            // Then: the first list has the upload with that same operation, completed; the second list is empty; the
            // later result() still returns the object, and the record was deleted once, at the hand-out
            listed.single().uploadOperation() shouldBeSameInstanceAs operation
            operation.state shouldBe COMPLETED
            again.shouldBeEmpty()
            result.shouldBeSuccess()
            engine.store.writes.count { it == "delete $id" } shouldBe 1
        }

    @Test
    fun `a transfer that finished before the store was read again is listed once, not twice`() =
        engineTest(store = RecordingTransferStore(failing = { it == "load" })) { engine ->
            // Given: an upload taken in while its store couldn't be read, which then completed with no result() call,
            // so the store holds its completed record, undelivered
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()
            val id = client.uploadFile(path, file()).transferId
            advanceUntilIdle()
            engine.store.failing = { false }

            // When: the transfers are listed, which reads the store again
            val listed = client.listTransfers().shouldBeSuccess().data

            // Then: the read found the upload's record; the list has the upload once, completed, and its record then
            // goes, so the next list is empty (reattach's guard spares a transfer taken in before the load, SW-C6)
            val coordinator = engine.runtime.registry.coordinator(defaultScope)
            coordinator.snapshot().reattach shouldBe Reattach.Done(epoch = 2, loaded = listOf(TransferId(id)))
            listed.map { it.transferId } shouldBe listOf(id)
            listed.single().uploadOperation().state shouldBe COMPLETED
            engine.quiet()
            engine.store.writes.last() shouldBe "delete $id"
            client.listTransfers().shouldBeSuccess().data.shouldBeEmpty()
        }

    @Test
    fun `a transfer whose result() took it while the store was read again isn't listed, though the read found it`() =
        engineTest(store = RecordingTransferStore(failing = { it == "load" })) { engine ->
            // Given: an upload taken in while its store couldn't be read, which then completed while the app held its
            // operation, and a store whose next read waits (Swift's
            // testATransferThatFinishedAsTheStoreWasReadIsNotListedAgain)
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()
            val operation = client.uploadFile(path, file())
            val id = operation.transferId
            advanceUntilIdle()
            val load = CompletableDeferred<Unit>()
            engine.store.failing = { false }
            engine.store.holding = { if (it == "load") load else null }

            // When: the transfers are listed, which reads the store again after the upload's completed record, and
            // the app's result() takes the result while that read waits, so its record's delete comes after the read
            val listing = async { client.listTransfers() }
            runCurrent()
            operation.result().shouldBeSuccess()
            load.complete(Unit)
            val listed = listing.await().shouldBeSuccess().data

            // Then: the read found the completed record, yet the list doesn't have the upload, whose result a
            // result() call returned (D35), and its record then goes (reattach's guard keeps the load from
            // listing it)
            val coordinator = engine.runtime.registry.coordinator(defaultScope)
            coordinator.snapshot().reattach shouldBe Reattach.Done(epoch = 2, loaded = listOf(TransferId(id)))
            listed.shouldBeEmpty()
            engine.quiet()
            engine.store.writes shouldBe listOf("upsert $id 1 waiting", "upsert $id 2 completed", "delete $id")
            client.listTransfers().shouldBeSuccess().data.shouldBeEmpty()
        }

    @Test
    fun `the list is oldest first by creation date, then in the order the coordinator took the transfers in`() =
        engineTest { engine ->
            // Given: three running uploads: the second submitted after the device's clock went back 10 s, the third
            // when the first was, by the clock
            engine.transport.script(PUT, heldPut(), heldPut(), heldPut())
            val client = engine.client()
            val first = client.uploadFile(S3Path.fromString("public/1.jpg"), file(name = "1.jpg"))
            runCurrent()
            engine.clock.wallOffsetMs = -10_000
            val second = client.uploadFile(S3Path.fromString("public/2.jpg"), file(name = "2.jpg"))
            runCurrent()
            engine.clock.wallOffsetMs = 0
            val third = client.uploadFile(S3Path.fromString("public/3.jpg"), file(name = "3.jpg"))
            runCurrent()

            // When
            val listed = client.listTransfers().shouldBeSuccess().data

            // Then: the second first, by its earlier date; then the first and the third, which share one, in the order
            // they were taken in
            listed.map { it.transferId } shouldBe listOf(second, first, third).map { it.transferId }
            listed.map { it.createdAt } shouldBe listOf(EPOCH_MS - 10_000, EPOCH_MS, EPOCH_MS)
                .map { Instant.fromEpochMilliseconds(it) }
        }

    @Test
    fun `a transfer waiting for its slot is listed as its operation shows it, waiting`() = engineTest { engine ->
        // Given: five running uploads, four of which hold the scope's data-request slots (D45)
        engine.transport.script(PUT, heldPut(), heldPut(), heldPut(), heldPut())
        val client = engine.client()
        val operations = (1..5).map { client.uploadFile(S3Path.fromString("public/$it.jpg"), file(name = "$it.jpg")) }
        runCurrent()

        // When
        val listed = client.listTransfers().shouldBeSuccess().data

        // Then: in order, four in progress and the fifth waiting, as each one's handle was last told
        listed.map { it.transferId } shouldBe operations.map { it.transferId }
        listed.map { it.uploadOperation().state } shouldBe
            listOf(IN_PROGRESS, IN_PROGRESS, IN_PROGRESS, IN_PROGRESS, WAITING)
    }

    @Test
    fun `a transfer whose key never resolved is never listed, and its failure reaches only its handle`() =
        engineTest { engine ->
            // Given: an upload whose client's identity ID provider fails, so its key is never known
            val client = engine.client(
                options = AmplifyS3ClientOptions {
                    identityIdProvider =
                        IdentityIdProvider { throw IOException("offline") }
                }
            )
            val operation = client.uploadFile(S3Path.fromIdentityId { "private/$it/photo.jpg" }, file())
            advanceUntilIdle()

            // When
            val listed = client.listTransfers().shouldBeSuccess().data

            // Then: nothing is listed or written, the coordinator let go of the transfer at its delivery, as Swift's
            // closeRecord does, and its handle has the failure
            listed.shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
            engine.runtime.registry.coordinator(defaultScope).snapshot().transfers.shouldBeEmpty()
            operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CredentialsException>()
        }

    @Test
    fun `a call cancelled while it waits for the store hands out nothing, and the next call lists the transfer`() =
        engineTest(store = RecordingTransferStore(failing = { it == "load" })) { engine ->
            // Given: a completed upload no result() call took, which ran while its store couldn't be read, and a store
            // whose next read waits (Swift's testACancelledCallHandsOutNothing)
            engine.transport.script(PUT, putSucceeds())
            val client = engine.client()
            val id = client.uploadFile(path, file()).transferId
            advanceUntilIdle()
            val load = CompletableDeferred<Unit>()
            engine.store.failing = { false }
            engine.store.holding = { if (it == "load") load else null }
            val writes = engine.store.writes

            // When: the transfers are listed, the call is cancelled while the read waits, the read goes on, and they
            // are listed again
            val listing = async { client.listTransfers() }
            runCurrent()
            listing.cancel()
            load.complete(Unit)
            advanceUntilIdle()
            val cancelled = runCatching { listing.await() }
            val coordinator = engine.runtime.registry.coordinator(defaultScope).snapshot()

            // Then: the first call ended cancelled, and nothing was written or left waiting; the second lists the
            // upload, completed
            cancelled.exceptionOrNull().shouldBeInstanceOf<CancellationException>()
            engine.store.writes shouldBe writes
            coordinator.waitingLists.shouldBeEmpty()
            coordinator.listOffers shouldBe emptyMap()
            val listed = client.listTransfers().shouldBeSuccess().data
            listed.map { it.transferId } shouldBe listOf(id)
            listed.single().uploadOperation().state shouldBe COMPLETED
        }

    @Test
    fun `a bucket that is not valid fails as validation, and builds no coordinator`() = engineTest { engine ->
        // Given: a client
        val client = engine.client()
        val cases = listOf(
            S3Bucket.fromOutputs(
                "missing"
            ) to "No bucket named \"missing\" is in AmplifyS3ClientConfiguration.buckets.",
            S3Bucket.fromBucketInfo(S3BucketInfo("", "us-east-1")) to
                "The bucket in S3Bucket.fromBucketInfo has an empty or blank bucket name."
        )

        cases.forEach { (bucket, message) ->
            // When: the transfers of a fromOutputs name that buckets lacks are listed, and those of a fromBucketInfo
            // bucket with an empty name
            val result = client.listTransfers(S3ListTransfersOptions { this.bucket = bucket })

            // Then: each fails as validation naming the problem, and no coordinator was built
            withClue(message) {
                result.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ValidationException>().message shouldBe
                    message
            }
        }
        engine.runtime.registry.all.shouldBeEmpty()
    }

    @Test
    fun `each bucket lists its own transfers, with its bucket and region`() = engineTest { engine ->
        // Given: running uploads to the default bucket and to my-photos in eu-west-1, named photos in buckets
        val photos = S3BucketInfo("my-photos", "eu-west-1")
        val client = engine.client(configuration = testConfiguration.copy(buckets = mapOf("photos" to photos)))
        engine.transport.script(PUT, heldPut(), heldPut())
        val toDefault = client.uploadFile(S3Path.fromString("public/a.jpg"), file(name = "a.jpg"))
        val toPhotos = client.uploadFile(
            S3Path.fromString("public/b.jpg"),
            file(name = "b.jpg"),
            S3UploadFileOptions { bucket = S3Bucket.fromOutputs("photos") }
        )
        runCurrent()

        // When: the default bucket's transfers are listed, and my-photos'
        val defaults = client.listTransfers().shouldBeSuccess().data
        val photoTransfers = client.listTransfers(S3ListTransfersOptions { bucket = S3Bucket.fromBucketInfo(photos) })
            .shouldBeSuccess().data

        // Then: each list has its bucket's upload alone, with that bucket and region
        defaults.map { it.transferId } shouldBe listOf(toDefault.transferId)
        defaults.map { it.bucket } shouldBe listOf(defaultBucket)
        photoTransfers.map { it.transferId } shouldBe listOf(toPhotos.transferId)
        photoTransfers.map { it.bucket } shouldBe listOf(photos)
    }

    @Test
    fun `a store out of reach fails the call with transfer, and the next call asks the store again`() =
        engineTest(store = RecordingTransferStore(failing = { it == "open" })) { engine ->
            // Given: a running upload in a bucket whose store can't be opened, as one out of reach can't
            engine.transport.script(PUT, heldPut())
            val client = engine.client()
            val operation = client.uploadFile(path, file())
            runCurrent()

            // When: the transfers are listed while the store can't be opened, then once it can
            val refused = client.listTransfers()
            engine.store.failing = { false }
            val listed = client.listTransfers()

            // Then: the first call fails with the store's own text and the list's suggestion, its cause the store's;
            // the second asked the store to open again, which this one, unlike SQLite's, does at once, and lists the
            // upload, which ran on meanwhile (D37)
            val error = refused.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>()
            error.message shouldBe "The test store failed on purpose."
            error.recoverySuggestion shouldBe STORE_LATER
            error.cause.shouldBeNull()
            listed.shouldBeSuccess().data.map { it.transferId } shouldBe listOf(operation.transferId)
            engine.store.log.count { it == "open" } shouldBe 3
            operation.state shouldBe IN_PROGRESS
        }

    @Test
    fun `a store that can't be opened before the device's first unlock fails the call, and a call after it lists`() =
        runTest(timeout = 30.seconds) {
            // Given: a running upload whose bucket's SQLite store can't be opened until the user unlocks the device
            val unlocked = AtomicBoolean(false)
            val stores = folder.newFolder("stores")
            val engine = EngineHarness(
                testScheduler,
                stores = { scope, lane ->
                    SQLiteTransferStore(
                        scope,
                        directory = { stores },
                        lane = lane,
                        clock = clock,
                        logger = environment.logger,
                        userUnlocked = { unlocked.get() }
                    )
                }
            )
            engine.running {
                engine.transport.script(PUT, heldPut())
                val client = engine.client()
                val operation = client.uploadFile(path, file())
                testScheduler.runCurrent()

                // When: the transfers are listed while locked, then after the unlock
                val locked = client.listTransfers()
                unlocked.set(true)
                val listed = client.listTransfers()

                // Then: the first call fails with the store's text and no cause; the second opens the store and lists
                // the upload, which ran on, unsaved, meanwhile
                val error = locked.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>()
                error.message shouldBe "The transfer store can't be opened before the device is first unlocked."
                error.recoverySuggestion shouldBe STORE_LATER
                error.cause.shouldBeNull()
                listed.shouldBeSuccess().data.map { it.transferId } shouldBe listOf(operation.transferId)
                engine.runtime.registry.coordinator(
                    defaultScope
                ).snapshot().reattach.shouldBeInstanceOf<Reattach.Done>()
            }
        }

    @Test
    fun `a store whose open failed is opened again only half a minute later, as the call's suggestion says`() =
        runTest(timeout = 30.seconds) {
            // Given: a running upload whose bucket's SQLite store couldn't make its directory, as a file was in its way
            val blocker = folder.newFile("blocker")
            val engine = EngineHarness(
                testScheduler,
                stores = { scope, lane ->
                    SQLiteTransferStore(
                        scope,
                        directory = { File(blocker, "stores") },
                        lane = lane,
                        clock = clock,
                        logger = environment.logger,
                        userUnlocked = { true }
                    )
                }
            )
            engine.running {
                engine.transport.script(PUT, heldPut())
                val client = engine.client()
                val operation = client.uploadFile(path, file())
                testScheduler.runCurrent()

                // When: the file is removed, and the transfers are listed at once, 29 s after the failed open, and 30 s
                // after it
                blocker.delete()
                val first = client.listTransfers()
                testScheduler.advanceTimeBy(29_000)
                val early = client.listTransfers()
                testScheduler.advanceTimeBy(1_000)
                val listed = client.listTransfers()

                // Then: the first two fail with the list's suggestion, since the store tries no open again before its
                // 30 s are over (PR 16); the third opens it and lists the upload, which ran on meanwhile
                listOf(first, early).forEach { refused ->
                    val error = refused.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>()
                    error.recoverySuggestion shouldBe STORE_LATER
                }
                listed.shouldBeSuccess().data.map { it.transferId } shouldBe listOf(operation.transferId)
                engine.runtime.registry.coordinator(
                    defaultScope
                ).snapshot().reattach.shouldBeInstanceOf<Reattach.Done>()
            }
        }

    @Test
    fun `a store that keeps its records in memory lists this process's transfers, and says so once`() =
        runTest(timeout = 30.seconds) {
            MemoryOnlyReason.entries.forEach { reason ->
                // Given: a running upload in a bucket whose store is refused, or another's, for this reason
                val engine = EngineHarness(testScheduler, RecordingTransferStore(StoreMode.MemoryOnly(reason)))
                engine.running {
                    engine.transport.script(PUT, heldPut())
                    val client = engine.client()
                    val operation = client.uploadFile(path, file(name = "$reason.jpg"))
                    testScheduler.runCurrent()

                    // When: the transfers are listed twice
                    val first = client.listTransfers().shouldBeSuccess().data
                    val second = client.listTransfers().shouldBeSuccess().data

                    // Then: each lists the upload, the store was never read, and one log line says why (D37)
                    withClue(reason) {
                        first.map { it.transferId } shouldBe listOf(operation.transferId)
                        second.map { it.transferId } shouldBe listOf(operation.transferId)
                        engine.store.log.count { it == "load" } shouldBe 0
                        engine.logger.messages.count { (_, message) ->
                            message.endsWith(
                                "lists only this process's transfers: its store keeps its records in memory " +
                                    "(${reason.name.lowercase()})."
                            )
                        } shouldBe 1
                    }
                }
            }
        }

    @Test
    fun `a call waits for WorkManager's answer before it reads the store`() = engineTest(holds = true) { engine ->
        // Given: a client, and a WorkManager whose getInstance waits
        val holds = checkNotNull(engine.holds)
        val probe = CompletableDeferred<Unit>()
        holds.probeGate = probe
        val client = engine.client()

        // When: the transfers are listed, and WorkManager then answers
        val listing = async { client.listTransfers() }
        runCurrent()
        val whileProbed = engine.store.log
        probe.complete(Unit)
        val listed = listing.await()

        // Then: nothing was read until WorkManager answered; then the store was, and the list is empty (§4.7). It was
        // asked twice: by the client's warm start, which found no store file, and by the call
        whileProbed.shouldBeEmpty()
        listed.shouldBeSuccess().data.shouldBeEmpty()
        engine.store.log shouldBe listOf("open", "load")
        holds.probes.get() shouldBe 2
    }

    @Test
    fun `a call where WorkManager can't be had fails as configuration, and reads nothing`() =
        engineTest(holds = true) { engine ->
            // Given: a client in a process whose WorkManager can't be had
            val holds = checkNotNull(engine.holds)
            holds.unavailable = IllegalStateException("WorkManager is not initialized properly.")
            val client = engine.client()

            // When: the transfers are listed, and listed again once WorkManager can be had
            val refused = client.listTransfers()
            advanceUntilIdle()
            val readWhileRefused = engine.store.log
            val probesWhileRefused = holds.probes.get()
            holds.unavailable = null
            val listed = client.listTransfers()

            // Then: the first call fails with WorkManager's configuration error, its suggestion the list's, having
            // read nothing; the second asks again, reads the store and lists nothing (D53). The client's warm start
            // asked once too, before the first call
            readWhileRefused.shouldBeEmpty()
            probesWhileRefused shouldBe 2
            val error = refused.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ConfigurationException>()
            error.message shouldBe
                "WorkManager is not initialized: saved transfers can't continue in the background without it."
            error.recoverySuggestion shouldBe "Let WorkManager's initializer run, or call WorkManager.initialize in " +
                "Application.onCreate, or implement Configuration.Provider in your Application; then list the " +
                "transfers again."
            error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.lang.IllegalStateException"
            listed.shouldBeSuccess().data.shouldBeEmpty()
            engine.store.log shouldBe listOf("open", "load")
            holds.probes.get() shouldBe 3
        }

    @Test
    fun `an unconfined caller never resumes on the pump`() = engineTest { engine ->
        // Given: a running upload, and a caller that resumes wherever its reply completes
        engine.transport.script(PUT, heldPut())
        val client = engine.client()
        val operation = client.uploadFile(path, file())
        runCurrent()
        var onPump: Boolean? = null
        var listed: List<S3Transfer>? = null

        // When
        launch(Dispatchers.Unconfined) {
            listed = client.listTransfers().shouldBeSuccess().data
            onPump = PumpDispatcher.isCurrent
        }
        advanceUntilIdle()

        // Then: it got the list off the pump, since the reply completes on the delivery lane (T10)
        onPump shouldBe false
        listed.shouldNotBeNull().map { it.transferId } shouldBe listOf(operation.transferId)
    }

    @Test
    fun `a closed client's paused upload is listed by a client made before the close, and resumes with its context`() =
        engineTest { engine ->
            // Given: clients A and B of the bucket, and A's upload, paused before it sent anything and saved so, whose
            // operation the app let go of; A is then closed
            engine.transport.script(PUT, putSucceeds())
            val a = engine.client()
            val b = engine.client()
            val upload = a.uploadFile(path, file())
            val id = upload.transferId
            upload.pause()
            advanceUntilIdle()
            engine.quiet()
            val writesWhilePaused = engine.store.writes
            engine.release(TransferId(id))
            a.close()

            // When: B lists the bucket's transfers, and resumes the upload with the listed operation
            val listed = b.listTransfers().shouldBeSuccess().data
            val operation = listed.single().uploadOperation()
            val stateWhenListed = operation.state
            operation.resume()
            val result = operation.result()
            engine.quiet()

            // Then: B listed it paused, under a new operation; its one PutObject went with A's context, as A's
            // credentials sign it in this process, and completed; its record then went, and A's context holds no user
            writesWhilePaused shouldBe listOf("upsert $id 1 paused")
            listed.map { it.transferId } shouldBe listOf(id)
            operation shouldNotBeSameInstanceAs upload
            stateWhenListed shouldBe PAUSED
            result.shouldBeSuccess()
            engine.transportContexts.single() shouldBeSameInstanceAs a.core.context
            engine.store.writes.last() shouldBe "delete $id"
            a.core.context.userCount shouldBe 0
        }

    @Test
    fun `listTransfers holds a user of its own while it waits`() = engineTest { engine ->
        // Given: a client whose bucket's store holds its first read (Swift's
        // testListTransfersHoldsALeaseOfItsOwnWhileItWaits, a user of the client's context in place of the lease)
        val load = CompletableDeferred<Unit>()
        engine.store.holding = { if (it == "load") load else null }
        val client = engine.client()
        val context = client.core.context

        // When: the transfers are listed, the client is closed while the call waits, and the read then goes on
        val listing = async { client.listTransfers() }
        runCurrent()
        client.close()
        val usersAfterTheClose = context.userCount
        val closed = context.isClosed
        load.complete(Unit)
        val listed = listing.await()
        advanceUntilIdle()

        // Then: after the close the call held the context's one user, so its SDK clients stayed open under it; the call
        // returns no transfer, and its user then went back, the last
        closed shouldBe true
        usersAfterTheClose shouldBe 1
        listed.shouldBeSuccess().data.shouldBeEmpty()
        context.userCount shouldBe 0
    }

    private companion object {
        const val KEY = "public/photo.jpg"

        // Linux's value, as Android's open gives it.
        const val EACCES = 13
        const val STORE_LATER =
            "Call listTransfers again later, such as once the device is unlocked or after half a minute."
    }
}
