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
package com.amplifyframework.storage.s3.client.internal.coordinator

import androidx.work.ExistingWorkPolicy.REPLACE
import androidx.work.WorkInfo.State.SUCCEEDED
import com.amplifyframework.annotations.ExperimentalAmplifyApi
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3LocalFileException
import com.amplifyframework.storage.s3.client.AmplifyS3ServiceException
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3DownloadResult
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ClientSettings
import com.amplifyframework.storage.s3.client.internal.client.SdkClientCache
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.machines.DownloadErrors
import com.amplifyframework.storage.s3.client.internal.machines.PartPlan
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferOutcome
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.policy.StallWatchdog
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.SQLiteTransferStore
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.StoredKind
import com.amplifyframework.storage.s3.client.internal.store.StoredSse
import com.amplifyframework.storage.s3.client.internal.store.StoredStatus
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.CompletedPart
import com.amplifyframework.storage.s3.client.internal.transport.GetRequest
import com.amplifyframework.storage.s3.client.internal.transport.ListedPart
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartsPage
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.internal.transport.stagedFileName
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeHoldScheduler
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.LIST_PARTS
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.SAVED_DOWNLOAD_KEY
import com.amplifyframework.storage.s3.client.support.SAVED_OBJECT
import com.amplifyframework.storage.s3.client.support.SAVED_UPLOAD_KEY
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.Submitted
import com.amplifyframework.storage.s3.client.support.aborted
import com.amplifyframework.storage.s3.client.support.abortedUploads
import com.amplifyframework.storage.s3.client.support.abortsSent
import com.amplifyframework.storage.s3.client.support.callsOf
import com.amplifyframework.storage.s3.client.support.complete
import com.amplifyframework.storage.s3.client.support.completed
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.gets
import com.amplifyframework.storage.s3.client.support.partUploaded
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.puts
import com.amplifyframework.storage.s3.client.support.register
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.savedDownload
import com.amplifyframework.storage.s3.client.support.savedMultipartUpload
import com.amplifyframework.storage.s3.client.support.savedPart
import com.amplifyframework.storage.s3.client.support.savedUpload
import com.amplifyframework.storage.s3.client.support.savedUploadData
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.sparseFile
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.stagedCopy
import com.amplifyframework.storage.s3.client.support.submitUpload
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.uploadRecord
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.mockk
import java.io.File
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * Reattach on the coordinator (§5.17, §5.10): the records an earlier process saved meet a coordinator that loads them
 * at its first need, on virtual time, a fake transport and the JVM's file inspector. Swift's ReattachTests,
 * ReattachDownloadTests and ReattachCredentialsTests are ported by name where the logic ports, without the link to an
 * earlier launch's tasks, which Android never has (D50): a result "listed once" here is one the coordinator keeps once
 * for a list, and ReattachListingTest ports the hand-outs, but for a rebuilt uploadData's, which its test here lists.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
class ReattachTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val files = AtomicInteger()

    // A file of [size] bytes in the test's folder, as an app saved one to upload.
    private fun source(size: Int = 100): File =
        folder.newFile("photo-${files.incrementAndGet()}.jpg").apply { writeBytes(ByteArray(size) { it.toByte() }) }

    // A client's context whose stall timeout is [stallTimeout].
    private fun contextWith(stallTimeout: S3StallTimeout) = ServiceContext(
        settings = ClientSettings.validate(
            testConfiguration,
            AmplifyS3ClientOptions { progressStallTimeout = stallTimeout }
        ),
        identityIdProvider = null,
        clients = SdkClientCache(mockk(), testConfiguration.region)
    )

    // A client's context whose client is [client], weakly, as a client's construction makes it.
    private fun contextOf(client: WeakReference<AmplifyS3Client>) = ServiceContext(
        settings = ClientSettings.validate(testConfiguration, AmplifyS3ClientOptions.defaults()),
        identityIdProvider = null,
        clients = SdkClientCache(mockk(relaxed = true), testConfiguration.region),
        client = client
    )

    // Sends transfer [id] [command] as its handle would, which only a listing makes for a rebuilt one.
    private fun EngineHarness.command(id: TransferId, command: TransferCommand) = coordinator.control.send(id, command)

    private suspend fun EngineHarness.snapshot() = coordinator.snapshot()

    // The error a kept result failed with.
    private fun TransferOutcome.failure(): AmplifyS3Exception = (this as Result.Failure).error

    // A listed upload's operation.
    private fun S3Transfer.upload(): S3Operation<S3UploadResult> = (kind as S3Transfer.Kind.Upload).operation

    // MARK: A record of each kind and state

    /**
     * An upload an earlier process saved in progress is rebuilt once the store loads, takes the registered client's
     * context, checks its file against its record, and is sent again, whole, from byte 0 (§5.17 step 4). With no
     * handle, its result is kept for listTransfers.
     *
     * - Given: an upload saved in progress at revision 3, of a 100-byte file, and a client registered for its bucket
     * - When:
     *    - a warm start, as a client's construction sends, warms the bucket up, and S3 answers the PutObject 200
     * - Then:
     *    - its restart is saved waiting at revision 4, dated from this launch with its record's creation and order;
     *      its file is inspected, then one PutObject sends the whole file with the record's request and the client's
     *      context; it completes at revision 5, its record kept, undelivered, and its result kept with the object,
     *      holding no context
     */
    @Test
    fun `an upload saved in progress takes a client's context, checks its file and is sent whole again`() =
        runTest(timeout = 10.seconds) {
            val effects = mutableListOf<String>()
            val engine = EngineHarness(
                testScheduler,
                runEffect = { request ->
                    when (request) {
                        is EffectRequest.Inspect -> effects += "inspect ${request.file.name}"
                        is EffectRequest.Attempt -> effects += "attempt ${request.request.javaClass.simpleName}"
                        else -> Unit
                    }
                    perform(request)
                }
            )
            engine.running {
                // Given
                val local = source()
                val saved = savedUpload(local)
                engine.store.seed(saved)
                engine.register(engine.context)
                engine.transport.script(PUT, putSucceeds("\"etag-1\""))

                // When
                engine.coordinator.warmStart()
                advanceUntilIdle()

                // Then
                engine.store.writes shouldBe listOf("upsert upload-1 4 waiting", "upsert upload-1 5 completed")
                effects shouldBe listOf("inspect ${local.name}", "attempt Put")
                engine.store.upserted.map { it.createdAtMs to it.sequence }.toSet() shouldBe
                    setOf(saved.createdAtMs to saved.sequence)
                val put = engine.transport.puts().single()
                put.request shouldBe PutRequest(
                    ObjectTarget(photos, KEY, accelerate = false),
                    "image/jpeg",
                    mapOf("camera" to "X100"),
                    null,
                    100
                )
                (put.body as UploadBody.FileRegion).run { Triple(file, start, endInclusive) } shouldBe
                    Triple(local, 0L, 99L)
                val snapshot = engine.snapshot()
                engine.transportContexts.single() shouldBeSameInstanceAs engine.context
                // Kept for a list, it holds no context.
                snapshot.transferContexts[saved.id].shouldBeNull()
                snapshot.keptResults[saved.id] shouldBe Result.Success(
                    TransferValue.Upload(
                        S3UploadResult(
                            S3Item(
                                path = KEY,
                                size = 100,
                                eTag = "\"etag-1\"",
                                contentType = "image/jpeg",
                                metadata = mapOf("camera" to "X100")
                            )
                        )
                    )
                )
                engine.store.stored.single().record.run {
                    status shouldBe TransferStatus.COMPLETED
                    delivered.shouldBeFalse()
                }
            }
        }

    /**
     * An upload saved waiting goes on as one saved in progress does.
     *
     * - Given: an upload saved waiting, and a client registered for its bucket
     * - When:
     *    - the bucket warms up
     * - Then:
     *    - it restarts at revision 4 and completes with one PutObject
     */
    @Test
    fun `an upload saved waiting goes on as one saved in progress does`() = engineTest { engine ->
        // Given
        engine.store.seed(savedUpload(source(), status = TransferStatus.WAITING))
        engine.register(engine.context)
        engine.transport.script(PUT, putSucceeds())

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        engine.store.writes shouldBe listOf("upsert upload-1 4 waiting", "upsert upload-1 5 completed")
        engine.transport.puts() shouldHaveSize 1
    }

    /**
     * A paused upload stays paused, sending nothing and counting for no hold, and takes no client's context until a
     * resume, which only its handle sends, needs one, as Swift's takes one at its first request; the resume checks its
     * file and sends it (Swift's testAPausedUploadStaysPausedAndResumes).
     *
     * - Given: an upload saved paused, and a client registered for its bucket
     * - When:
     *    - the bucket warms up, and then the upload is resumed
     * - Then:
     *    - it has no context and holds no user, writes nothing, sends nothing and isn't runnable; the resume takes the
     *      client's context and saves it waiting at revision 4, and it completes at 5 with one PutObject, sent with it
     */
    @Test
    fun `an upload saved paused stays paused until a resume sends it`() = engineTest { engine ->
        // Given
        val saved = savedUpload(source(), status = TransferStatus.PAUSED)
        engine.store.seed(saved)
        engine.register(engine.context)
        engine.transport.script(PUT, putSucceeds())

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()
        val paused = engine.snapshot()
        val usersWhilePaused = engine.context.userCount
        val writesWhilePaused = engine.store.writes

        // Then
        paused.transfers shouldBe listOf(saved.id)
        paused.transferContexts[saved.id].shouldBeNull()
        usersWhilePaused shouldBe 0
        paused.holdRunnable shouldBe 0
        writesWhilePaused.shouldBeEmpty()
        engine.transport.calls.shouldBeEmpty()

        // When
        engine.command(saved.id, TransferCommand.RESUME)
        advanceUntilIdle()

        // Then
        engine.store.writes shouldBe listOf("upsert upload-1 4 waiting", "upsert upload-1 5 completed")
        engine.snapshot().transferContexts[saved.id].shouldBeNull()
        engine.transport.puts() shouldHaveSize 1
        engine.transportContexts.single() shouldBeSameInstanceAs engine.context
    }

    /**
     * A running download with nothing of its earlier attempt left asks for the rest after its checkpoint, with
     * `If-Match` on the version it was pinned to, and one that was never pinned asks for the object from its first
     * byte (Swift's testARunningDownloadWithNoTaskStartsAgainWithIfMatch). Each finishes with no handle, its result
     * kept once, naming its local file (testADownloadFileFinishingWithNoHandleIsListedOnce).
     *
     * - Given: a download saved in progress pinned at 400 of 1,000 bytes, its partial holding them, and one saved
     *   unpinned; a client registered for the bucket
     * - When:
     *    - the bucket warms up, and S3 sends what each asks for
     * - Then:
     *    - the pinned one asks for `bytes=400-` with `If-Match`, the other for the whole object without it; each local
     *      file holds the object; each saved its restart, its move and its end; each result is kept once
     */
    @Test
    fun `a running download resumes from its checkpoint with If-Match, and one never pinned from its first byte`() =
        engineTest { engine ->
            // Given
            val pinned = savedDownload(File(folder.newFolder(), "pinned.mp4"))
            val unpinned = savedDownload(File(folder.newFolder(), "unpinned.mp4"), id = "download-2", pinned = false)
            engine.store.seed(pinned, unpinned)
            engine.register(engine.context)
            val byIfMatch: Answer = {
                if ((request as GetRequest).ifMatch == ETAG_1) {
                    serves(partialObject(400, 999, 1_000), BYTES.copyOfRange(400, 1_000))(this)
                } else {
                    serves(wholeObject(1_000), BYTES)(this)
                }
            }
            engine.transport.script(GET, byIfMatch, byIfMatch)

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // Then
            engine.transport.gets.map { it.range to it.ifMatch }.toSet() shouldBe
                setOf(S3ByteRange.From(400) to ETAG_1, null to null)
            listOf(pinned, unpinned).forEach { record ->
                val local = checkNotNull(record.localPath)
                local.readBytes().contentEquals(BYTES).shouldBeTrue()
                engine.store.writes.filter { it.startsWith("upsert ${record.id.value} ") } shouldBe listOf(
                    "upsert ${record.id.value} 5 waiting",
                    "upsert ${record.id.value} 6 moving",
                    "upsert ${record.id.value} 7 completed"
                )
            }
            val kept = engine.snapshot().keptResults
            kept.keys shouldBe setOf(pinned.id, unpinned.id)
            val result = (kept.getValue(pinned.id) as Result.Success).data as TransferValue.Download
            result.result.localFile shouldBe pinned.localPath
            result.result.item.eTag shouldBe ETAG_1
        }

    /**
     * A paused download stays paused, taking no client's context until its resume, and resumes from its checkpoint
     * when told, as Swift's does from its resume data (Swift's testAPausedDownloadResumesFromItsSavedResumeData).
     *
     * - Given: a download saved paused, pinned at 400 of 1,000 bytes, and a client registered for the bucket
     * - When:
     *    - the bucket warms up, and then the download is resumed
     * - Then:
     *    - it has no context and sends nothing while paused; the resume asks for `bytes=400-` with `If-Match`, with the
     *      client's context, and the local file holds the object
     */
    @Test
    fun `a paused download stays paused, and resumes from its checkpoint`() = engineTest { engine ->
        // Given
        val saved = savedDownload(File(folder.newFolder(), "video.mp4"), status = TransferStatus.PAUSED)
        engine.store.seed(saved)
        engine.register(engine.context)
        engine.transport.script(GET, serves(partialObject(400, 999, 1_000), BYTES.copyOfRange(400, 1_000)))

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()
        val contextWhilePaused = engine.snapshot().transferContexts[saved.id]
        val whilePaused = engine.transport.calls.size
        engine.command(saved.id, TransferCommand.RESUME)
        advanceUntilIdle()

        // Then
        contextWhilePaused.shouldBeNull()
        whilePaused shouldBe 0
        engine.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(S3ByteRange.From(400) to ETAG_1)
        engine.transportContexts.single() shouldBeSameInstanceAs engine.context
        checkNotNull(saved.localPath).readBytes().contentEquals(BYTES).shouldBeTrue()
    }

    /**
     * A download saved `moving` whose rename was made, its partial gone and its local file at the record's bytes, is
     * complete: it is repaired with no request (§5.22).
     *
     * - Given: a download saved `moving` at 1,000 bytes, its partial already renamed onto its local file
     * - When:
     *    - the bucket warms up with a client registered
     * - Then:
     *    - it completes with no request, its result naming the local file
     */
    @Test
    fun `a download saved moving whose rename was made completes with no request`() = engineTest { engine ->
        // Given
        val local = File(folder.newFolder(), "video.mp4")
        val saved = savedDownload(local, status = TransferStatus.MOVING, kept = 1_000)
        check(File(local.parentFile, checkNotNull(saved.partialName)).renameTo(local))
        engine.store.seed(saved)
        engine.register(engine.context)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        engine.transport.calls.shouldBeEmpty()
        val kept = engine.snapshot().keptResults.getValue(saved.id) as Result.Success
        (kept.data as TransferValue.Download).result.localFile shouldBe local
        engine.store.writes.last() shouldBe "upsert download-1 5 completed"
    }

    // MARK: The local file

    /**
     * A rebuilt upload whose file changed since its record, by the engine inspector's identity rule, or went missing,
     * fails with `localFile` when it checks the file at its bind, before it sends anything again (D47; Swift's
     * testAnUploadWhoseFileChangedOrIsMissingFailsWithLocalFile, its uploadFile cases and its staged copy's, plus a
     * file re-dated). A rebuilt uploadData whose staged copy is gone, or changed by the same rule, fails with the
     * copy's text, a changed copy deleted at its end, and its records name the copy, never a local file.
     *
     * - Given: uploads saved in progress of a file that has grown since, one whose modification time was set back, one
     *   that is gone, and one that another file of its size and modification time has replaced, and two uploadData
     *   saved in progress, one whose staged copy is gone and one whose copy has grown since; a client registered
     * - When:
     *    - the bucket warms up
     * - Then:
     *    - each saves its restart, then fails at its next revision with `AmplifyS3LocalFileException`, naming a changed
     *      file, a changed file, a missing file, a changed file, the client's missing copy of the data and its changed
     *      copy, the last two with their "Start the upload again."; the uploadData's records keep naming their copies,
     *      and the changed copy is gone; no PutObject is sent
     */
    @Test
    fun `a rebuilt upload whose file changed or is missing fails with localFile before anything is sent`() =
        engineTest(directory = folder.newFolder()) { engine ->
            // Given
            val grown = source()
            val redated = source()
            val gone = source()
            val replaced = source()
            val replacement = source()
            val staged = engine.stagedCopy("e-data")
            val grownCopy = engine.stagedCopy("f-data")
            val modified = FileTime.fromMillis(1_800_000_000_000)
            listOf(replaced, replacement).forEach { Files.setLastModifiedTime(it.toPath(), modified) }
            val records = listOf(
                savedUpload(grown, id = "a-upload", created = 1),
                savedUpload(redated, id = "b-upload", created = 2),
                savedUpload(gone, id = "c-upload", created = 3),
                savedUpload(replaced, id = "d-upload", created = 4),
                savedUploadData(staged, id = "e-data", created = 5),
                savedUploadData(grownCopy, id = "f-data", created = 6)
            )
            grown.appendBytes(ByteArray(20))
            Files.setLastModifiedTime(redated.toPath(), FileTime.fromMillis(redated.lastModified() - 60_000))
            check(gone.delete())
            Files.move(replacement.toPath(), replaced.toPath(), StandardCopyOption.REPLACE_EXISTING)
            check(staged.delete())
            grownCopy.appendBytes(ByteArray(20))
            engine.store.seed(*records.toTypedArray())
            engine.register(engine.context)

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // Then
            engine.transport.calls.shouldBeEmpty()
            val kept = engine.snapshot().keptResults
            val errors = records.map { kept.getValue(it.id).failure() }
            errors.forEach { it.shouldBeInstanceOf<AmplifyS3LocalFileException>() }
            errors.map { it.message } shouldBe listOf(
                "The file to upload changed after the upload started.",
                "The file to upload changed after the upload started.",
                "The file to upload is missing.",
                "The file to upload changed after the upload started.",
                "The client's copy of the data to upload is missing.",
                "The client's copy of the data to upload changed after the upload started."
            )
            errors.takeLast(2).map { it.recoverySuggestion } shouldBe List(2) { "Start the upload again." }
            records.forEach { record ->
                engine.store.writes.filter { it.startsWith("upsert ${record.id.value} ") } shouldBe
                    listOf("upsert ${record.id.value} 4 waiting", "upsert ${record.id.value} 5 failed")
            }
            listOf("e-data" to staged, "f-data" to grownCopy).forEach { (id, copy) ->
                val dataRecords = engine.store.upserted.filter { it.id.value == id }
                dataRecords.map { Triple(it.kind, it.stagedName, it.localPath) } shouldBe
                    List(2) { Triple(TransferKind.UPLOAD_DATA, copy.name, null) }
            }
            grownCopy.exists().shouldBeFalse()
        }

    // MARK: uploadData's staged copy

    /**
     * A rebuilt uploadData still owns the client's staged copy of its data: once it completes and its terminal record
     * is written (T3), the copy goes, a multipart upload's too, while a finished uploadData whose copy went by design
     * is kept with its result, nothing failed; a list then hands each out once, with no local file (Swift's
     * testARebuiltUploadDataThatCompletesRemovesItsStagedCopy, MC 26's test gap, to the hand-out).
     *
     * - Given: a completed uploadData no handle got, whose copy is gone; an uploadData saved in progress of a 100-byte
     *   staged copy; and a multipart uploadData saved in progress as `mpu-1`, of a three-part staged copy, with parts 1
     *   and 2 stored and listed by S3; a client registered, and a store that sees whether each copy is there as its
     *   completed record is written
     * - When:
     *    - the bucket warms up, S3 answering each request; then the transfers are listed, and each result taken
     * - Then:
     *    - the finished one is kept with its object, unwritten; the single-part one completes with its PutObject's ETag
     *      and the multipart one with the Complete's, naming its three parts; each copy was there when its completed
     *      record was written and is gone after; each record's last write is that completed one, its record kept,
     *      naming its copy and no local file; the list has the three, oldest first, as uploads with no local file,
     *      each result its object's, and each record is then deleted
     */
    @Test
    fun `a rebuilt uploadData that completes removes its staged copy`() =
        engineTest(directory = folder.newFolder()) { engine ->
            // Given
            val part = PartPlan.MINIMUM_PART_SIZE
            val done = savedUploadData(engine.stagedCopy("upload-0"), id = "upload-0").copy(
                status = TransferStatus.COMPLETED,
                resultETag = "\"etag-done\"",
                resultSize = 100
            )
            check(File(engine.stagingDirectory(), TransferId("upload-0").stagedFileName()).delete())
            val single = engine.stagedCopy("upload-1")
            val multipart =
                sparseFile(engine.stagingDirectory(), TransferId("upload-2").stagedFileName(), 2 * part + 100)
            engine.store.seed(
                done,
                savedUploadData(single, id = "upload-1", created = 1),
                savedUploadData(multipart, id = "upload-2", created = 2).copy(uploadId = "mpu-1", partSize = part)
            )
            engine.store.seedParts(
                savedPart(1, "\"etag-1\"", id = "upload-2"),
                savedPart(2, "\"etag-2\"", id = "upload-2")
            )
            val present = ConcurrentHashMap<String, Boolean>()
            engine.store.holding = { line ->
                if (line.startsWith("upsert ") && line.endsWith(" completed")) {
                    val id = TransferId(line.split(' ')[1])
                    present[id.value] = File(engine.stagingDirectory(), id.stagedFileName()).exists()
                }
                null
            }
            engine.register(engine.context)
            engine.transport.script(PUT, putSucceeds("\"etag-0\""))
            engine.transport.script(
                LIST_PARTS,
                returning(PartsPage(listOf(ListedPart(1, part, "\"etag-1\""), ListedPart(2, part, "\"etag-2\"")), null))
            )
            engine.transport.script(UPLOAD_PART, partUploaded)
            engine.transport.script(COMPLETE, completed())

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val snapshot = engine.snapshot()
            val writes = engine.store.writes
            val stored = engine.store.stored.map { it.record }
            val listed = engine.coordinator.listTransfers(engine.context).shouldBeSuccess().data
            val listedETags = listed.map { it.upload().result().shouldBeSuccess().data.item.eTag }
            advanceUntilIdle()

            // Then
            snapshot.undelivered.single().record shouldBe done
            val eTags = listOf("upload-1", "upload-2").map { id ->
                val value = (snapshot.keptResults.getValue(TransferId(id)) as Result.Success).data
                (value as TransferValue.Upload).result.item.eTag
            }
            eTags shouldBe listOf("\"etag-0\"", "\"etag-mpu\"")
            engine.transport.callsOf(COMPLETE).single().complete.parts shouldBe
                (1..3).map { CompletedPart(it, "\"etag-$it\"") }
            present shouldBe mapOf("upload-1" to true, "upload-2" to true)
            single.exists().shouldBeFalse()
            multipart.exists().shouldBeFalse()
            engine.stagedFiles().shouldBeEmpty()
            val body = engine.transport.puts().single().body as UploadBody.FileRegion
            Triple(body.file, body.start, body.endInclusive) shouldBe Triple(single, 0L, 99L)
            val own = writes.groupBy { it.split(' ')[1] }
            own["upload-0"].shouldBeNull()
            own["upload-1"] shouldBe listOf("upsert upload-1 4 waiting", "upsert upload-1 5 completed")
            own["upload-2"] shouldBe
                listOf("upsert upload-2 6 waiting", "part upload-2 3 7", "upsert upload-2 8 completed")
            val rebuilt = stored.filter { it.id.value != "upload-0" }
            rebuilt.map { it.id.value } shouldBe listOf("upload-1", "upload-2")
            rebuilt.forEach { record ->
                record.status shouldBe TransferStatus.COMPLETED
                record.delivered.shouldBeFalse()
                record.kind shouldBe TransferKind.UPLOAD_DATA
                record.stagedName shouldBe record.id.stagedFileName()
                record.localPath.shouldBeNull()
            }
            listed.map { it.transferId } shouldBe listOf("upload-0", "upload-1", "upload-2")
            listed.map { it.localFile } shouldBe listOf(null, null, null)
            listedETags shouldBe listOf("\"etag-done\"", "\"etag-0\"", "\"etag-mpu\"")
            engine.store.writes.drop(writes.size).toSet() shouldBe
                setOf("delete upload-0", "delete upload-1", "delete upload-2")
            engine.store.stored.shouldBeEmpty()
        }

    /**
     * An uploadData record no machine can go on from, of a status this version doesn't know, without its file's
     * modification time, or with an encryption this version can't send, is saved failed, and its staged copy goes
     * after that write, as an ended upload's does (§5.15), so a death between the two leaves the failed record naming
     * the copy, never a copy no record names before the write. The memory route's record, which names no copy, fails
     * too. Cleanup's sweep, which a client's context starts, spares the staged files of the records failed here, a
     * transfer's of a kind this version doesn't know among them, and deletes one no record names.
     *
     * - Given: those three uploadData records, each with its copy staged, the memory route's, and a record of an
     *   unknown kind naming a staged file; another file in the staging directory; and a store whose failed writes
     *   wait
     * - When:
     *    - the bucket warms up, and the writes then go through
     * - Then:
     *    - every file a record names is there while the writes wait, the other swept; then each record is saved
     *      failed at its next revision, and the uploads are kept with the upload's texts, but not the unknown kind,
     *      which no list could show; the three copies are gone, and the unknown kind's file is left; nothing is sent
     */
    @Test
    fun `an uploadData no machine can go on from is saved failed, then its staged copy deleted`() =
        engineTest(directory = folder.newFolder()) { engine ->
            // Given
            val unknown = engine.stagedCopy("a-data")
            val undated = engine.stagedCopy("b-data")
            val encrypted = engine.stagedCopy("c-data")
            val streamed = engine.stagedCopy("e-stream")
            val unnamed = engine.stagedCopy("f-other")
            val records = listOf(
                savedUploadData(unknown, id = "a-data", created = 1).copy(status = StoredStatus.of("staging")),
                savedUploadData(undated, id = "b-data", created = 2).copy(sourceMtimeNs = null),
                savedUploadData(encrypted, id = "c-data", created = 3).copy(sse = StoredSse("aws:fsx", null)),
                savedUploadData(source(), id = "d-data", created = 4).copy(
                    stagedName = null,
                    sourceSize = null,
                    sourceMtimeNs = null,
                    sourceCtimeNs = null,
                    sourceInode = null,
                    sourceDevice = null
                ),
                savedUploadData(streamed, id = "e-stream", created = 5).copy(kind = StoredKind.of("upload_stream"))
            )
            engine.store.seed(*records.toTypedArray())
            val writes = CompletableDeferred<Unit>()
            engine.store.holding = { line -> writes.takeIf { line.endsWith(" failed") } }
            engine.register(engine.context)

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val whileTheWritesWait = engine.stagedFiles()
            val writtenWhileTheyWait = engine.store.writes
            writes.complete(Unit)
            advanceUntilIdle()

            // Then
            whileTheWritesWait shouldBe listOf(unknown, undated, encrypted, streamed).map { it.name }.sorted()
            writtenWhileTheyWait.shouldBeEmpty()
            engine.store.writes shouldBe records.map { "upsert ${it.id.value} 4 failed" }
            engine.stagedFiles() shouldBe listOf(streamed.name)
            val kept = engine.snapshot().undelivered
            kept.map { it.id } shouldBe records.dropLast(1).map { it.id }
            kept.map { it.outcome.failure().message } shouldBe List(4) {
                "The upload saved in the transfer store could not be resumed, so it was stopped."
            }
            engine.transport.calls.shouldBeEmpty()
        }

    /**
     * A load whose read of the staging directory threw carries no directory, so an unfinished uploadData naming its
     * copy, single-part or multipart, is one no machine can go on from: it is saved failed at its next revision and
     * kept with the upload's texts, the multipart one's naming its abort, its upload ID kept for cleanup, whose abort
     * of it is the only request. No copy is deleted, since none can be located, and no pump locates the directory
     * itself (checkEnd).
     *
     * - Given: an engine that keeps no files, so locating its scope's files throws; an uploadData saved in progress
     *   naming its staged copy, and a multipart one as `mpu-1`, each copy of 100 bytes; a client registered; and S3
     *   failing the abort with a 403 no retry gets past
     * - When:
     *    - the bucket warms up
     * - Then:
     *    - the writer logs at debug that it couldn't read the staging directory, naming only the store and the error's
     *      class, and only cleanup's failed abort warns; each record is saved failed at revision 4 and kept once, the
     *      multipart one's error saying its upload is to be aborted, its record keeping its upload ID; S3 got only the
     *      abort of `mpu-1`, and both copies are still there
     */
    @Test
    fun `an uploadData whose load couldn't read the staging directory is saved failed`() = engineTest { engine ->
        // Given
        val directory = folder.newFolder()
        val copies = listOf("a-data", "b-data").map { id ->
            File(directory, TransferId(id).stagedFileName()).apply { writeBytes(ByteArray(100) { it.toByte() }) }
        }
        val records = listOf(
            savedUploadData(copies[0], id = "a-data", created = 1),
            savedUploadData(copies[1], id = "b-data", created = 2)
                .copy(uploadId = "mpu-1", partSize = PartPlan.MINIMUM_PART_SIZE)
        )
        engine.store.seed(*records.toTypedArray())
        engine.register(engine.context)
        engine.transport.script(ABORT, throwing(s3Failure(403, "InvalidAccessKeyId")))

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        val unread = "The writer of store ${photos.hash16} could not read its staging directory, on " +
            "${IllegalStateException::class.java.name}."
        engine.logger.messages shouldContain (LogLevel.Debug to unread)
        engine.logger.messages.filter { (level, _) -> level == LogLevel.Warn }.map { it.second } shouldBe listOf(
            "Transfer coordinator ${photos.hash16} could not abort multipart upload mpu-1, whose parts S3 keeps " +
                "until a later cleanup aborts it, for at most 7 days, or the bucket's lifecycle rule removes them."
        )
        engine.store.writes shouldBe listOf("upsert a-data 4 failed", "upsert b-data 4 failed")
        engine.store.stored.map { it.record.status to it.record.uploadId } shouldBe
            listOf(TransferStatus.FAILED to null, TransferStatus.FAILED to "mpu-1")
        val kept = engine.snapshot().undelivered
        kept.map { it.id } shouldBe records.map { it.id }
        kept.map { it.outcome.failure().message } shouldBe listOf(
            "The upload saved in the transfer store could not be resumed, so it was stopped.",
            "The upload saved in the transfer store could not be resumed, so it was stopped, and its multipart " +
                "upload is to be aborted."
        )
        engine.transport.abortsSent shouldBe listOf("mpu-1")
        copies.forEach { it.exists().shouldBeTrue() }
    }

    /**
     * Finished records no handle got are kept once for listTransfers, each with the result it holds: a completed
     * upload's object, a completed download's object and local file, a failed upload's error with its case, texts,
     * status and code, and a cancelled download's cancel. A failed multipart upload whose result was delivered only
     * waits for its abort, which cleanup sends, and a completed download without its local file holds no result: both
     * stay in the store alone (Swift's testAFinishedRecordNoHandleGotIsListedOnceThenDeleted,
     * testAFailedRecordIsListedWithTheErrorItSaved, testADeliveredRecordThatOnlyAwaitsItsAbortIsLeftToCleanup and
     * testAFinishedDownloadRecordIsListedOnceWithItsFile, up to the hand-out).
     *
     * - Given: those six records
     * - When:
     *    - the bucket warms up
     * - Then:
     *    - four are kept, oldest first, with their results and final snapshots; nothing is written or sent
     */
    @Test
    fun `finished records no handle got are kept once with their results, and the rest left in the store`() =
        engineTest { engine ->
            // Given
            val local = File(folder.newFolder(), "video.mp4")
            val slowDown = AmplifyS3ServiceException(
                "S3 could not complete the request. S3 returned HTTP 503 SlowDown.",
                "Retry the operation later.",
                statusCode = 503,
                s3ErrorCode = "SlowDown"
            )
            val completedUpload = savedUpload(source(), id = "a-upload", created = 1).copy(
                status = TransferStatus.COMPLETED,
                resultETag = "\"etag-1\"",
                resultVersionId = "version-1",
                resultSize = 100,
                resultContentType = "image/jpeg",
                resultMetadata = mapOf("camera" to "X100")
            )
            val completedDownload = savedDownload(local, id = "b-download", created = 2).copy(
                status = TransferStatus.COMPLETED,
                resultETag = ETAG_1,
                resultSize = 1_000,
                resultLastModifiedMs = 1_700_000_000_000
            )
            val failedUpload = savedUpload(source(), id = "c-upload", created = 3)
                .copy(status = TransferStatus.FAILED, lastError = StoredError.of(slowDown))
            val cancelledDownload = savedDownload(File(folder.newFolder(), "other.mp4"), id = "d-download", created = 4)
                .copy(status = TransferStatus.CANCELLED)
            val owesAbort = savedUpload(source(), id = "e-upload", created = 5)
                .copy(status = TransferStatus.FAILED, delivered = true, uploadId = "mpu-1", partSize = 5_242_880)
            val noFile = savedDownload(File(folder.newFolder(), "gone.mp4"), id = "f-download", created = 6)
                .copy(status = TransferStatus.COMPLETED, localPath = null)
            engine.store.seed(completedUpload, completedDownload, failedUpload, cancelledDownload, owesAbort, noFile)

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // Then
            val kept = engine.snapshot().undelivered
            kept.map { it.id.value } shouldBe listOf("a-upload", "b-download", "c-upload", "d-download")
            kept[0].outcome shouldBe Result.Success(
                TransferValue.Upload(
                    S3UploadResult(
                        S3Item(
                            path = KEY,
                            size = 100,
                            eTag = "\"etag-1\"",
                            contentType = "image/jpeg",
                            metadata = mapOf("camera" to "X100"),
                            versionId = "version-1"
                        )
                    )
                )
            )
            kept[0].final shouldBe S3TransferProgress(100, 100, S3TransferState.COMPLETED)
            val download = (kept[1].outcome as Result.Success).data as TransferValue.Download
            download.result shouldBe S3DownloadResult(
                S3Item(
                    path = VIDEO_KEY,
                    size = 1_000,
                    lastModified = kotlin.time.Instant.fromEpochMilliseconds(1_700_000_000_000),
                    eTag = ETAG_1
                ),
                local
            )
            kept[1].final shouldBe S3TransferProgress(1_000, 1_000, S3TransferState.COMPLETED)
            val restored = kept[2].outcome.failure().shouldBeInstanceOf<AmplifyS3ServiceException>()
            listOf(restored.message, restored.recoverySuggestion, restored.statusCode, restored.s3ErrorCode) shouldBe
                listOf(slowDown.message, slowDown.recoverySuggestion, 503, "SlowDown")
            restored.cause.shouldBeNull()
            kept[2].final shouldBe S3TransferProgress(0, 100, S3TransferState.FAILED)
            kept[3].outcome.failure().message shouldBe DownloadErrors.cancelled().message
            kept[3].final.state shouldBe S3TransferState.CANCELLED
            engine.store.writes.shouldBeEmpty()
            engine.transport.calls.shouldBeEmpty()
            engine.snapshot().transfers.shouldBeEmpty()
        }

    /**
     * A finished record's outcome follows its kind, and so do the texts of one that kept no error: a completed
     * uploadData holds its object, a cancelled upload of either kind the upload's cancel, and a failed one the error
     * of a transfer that failed in an earlier launch; an uploadData saved in a state this version doesn't know fails
     * as an upload, and a cancelled record of a kind it doesn't know is never kept, as no list could show it, as
     * Swift's store drops such a row at its read (§5.17).
     *
     * - Given: a completed uploadData no handle got, a cancelled uploadData and a cancelled uploadFile that kept no
     *   error, a failed uploadFile that kept none, an uploadData in a state this version doesn't know, and a
     *   cancelled record of a kind it doesn't know that kept no error
     * - When:
     *    - the bucket warms up
     * - Then:
     *    - the first five are kept, oldest first: the first with its object, the next two with the upload's cancel,
     *      the fourth failed as `AmplifyS3UnknownException` from an earlier launch, and the fifth saved failed with the
     *      upload's texts; the last is neither kept nor written
     */
    @Test
    fun `a finished record's outcome and texts follow its kind, uploadData's included`() = engineTest { engine ->
        // Given
        val completedData = savedUpload(source(), id = "a-data", created = 1).copy(
            kind = TransferKind.UPLOAD_DATA,
            status = TransferStatus.COMPLETED,
            resultETag = "\"etag-1\"",
            resultSize = 100
        )
        val cancelledData = savedUpload(source(), id = "b-data", created = 2)
            .copy(kind = TransferKind.UPLOAD_DATA, status = TransferStatus.CANCELLED)
        val cancelledFile = savedUpload(source(), id = "c-upload", created = 3).copy(status = TransferStatus.CANCELLED)
        val failedFile = savedUpload(source(), id = "d-upload", created = 4).copy(status = TransferStatus.FAILED)
        val unknownData = savedUpload(source(), id = "e-data", created = 5)
            .copy(kind = TransferKind.UPLOAD_DATA, status = StoredStatus.of("staging"))
        val cancelledUnknown = savedUpload(source(), id = "f-stream", created = 6)
            .copy(kind = StoredKind.of("upload_stream"), status = TransferStatus.CANCELLED)
        engine.store.seed(completedData, cancelledData, cancelledFile, failedFile, unknownData, cancelledUnknown)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        val kept = engine.snapshot().undelivered
        kept.map { it.id.value } shouldBe listOf("a-data", "b-data", "c-upload", "d-upload", "e-data")
        kept[0].outcome shouldBe
            Result.Success(TransferValue.Upload(S3UploadResult(S3Item(path = KEY, size = 100, eTag = "\"etag-1\""))))
        listOf(kept[1], kept[2]).forEach { cancelled ->
            val error = cancelled.outcome.failure().shouldBeInstanceOf<AmplifyS3CancelledException>()
            error.message shouldBe "The upload was cancelled."
            error.recoverySuggestion shouldBe "Start the upload again."
        }
        val earlier = kept[3].outcome.failure().shouldBeInstanceOf<AmplifyS3UnknownException>()
        (earlier.message to earlier.recoverySuggestion) shouldBe
            ("The transfer failed in an earlier launch of the app." to "Start the transfer again.")
        val unknown = kept[4].outcome.failure().shouldBeInstanceOf<AmplifyS3TransferException>()
        (unknown.message to unknown.recoverySuggestion) shouldBe (
            "The upload saved in the transfer store could not be resumed, so it was stopped." to
                "Start the upload again."
            )
        engine.store.writes shouldBe listOf("upsert e-data 4 failed")
    }

    // MARK: A record no machine can go on from

    /**
     * A record no machine can go on from fails, rather than being skipped for good (MC 26): it is saved failed at its
     * next revision with its upload ID, so cleanup aborts its parts, dated from this launch, as Swift's failUnrebuilt
     * dates it, so the 7-day rules of startup cleanup (PR 30) count from its failure, and kept once for listTransfers,
     * with its multipart upload named as to be aborted. A second need reads nothing again, so it is kept once (Swift's
     * testARecordItCannotRebuildIsListedOnceAsFailed, up to the hand-out, which ReattachListingTest ports).
     *
     * - Given: an upload saved in a state this version doesn't know, with its upload ID `mpu-1`, and a launch 8 days
     *   after its record was written
     * - When:
     *    - the bucket warms up, and then warms up again
     * - Then:
     *    - one write, failed at revision 4 with the upload ID and the error, undelivered, so it owes its abort, and
     *      dated from this launch; it is kept once, so dated, failed with `AmplifyS3TransferException`'s multipart text
     *      and no cause; the only request is cleanup's abort of `mpu-1`, which S3 fails here with a 403 not retried, so the record
     *      keeps its upload ID
     */
    @Test
    fun `a record no machine can go on from is saved failed and kept once, its abort owed`() = engineTest { engine ->
        // Given
        val saved = savedUpload(source(), status = StoredStatus.of("uploading")).copy(uploadId = "mpu-1")
        engine.store.seed(saved)
        engine.register(engine.context)
        engine.transport.script(ABORT, throwing(s3Failure(403, "InvalidAccessKeyId")))
        engine.clock.wallOffsetMs = 8L * 24 * 60 * 60 * 1000
        val launchedAt = engine.clock.wallNow()

        // When
        engine.coordinator.warmStart()
        runCurrent()
        val failed = engine.store.stored.single().record
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        engine.store.writes shouldBe listOf("upsert upload-1 4 failed")
        failed.uploadId shouldBe "mpu-1"
        failed.delivered.shouldBeFalse()
        failed.owesAbort.shouldBeTrue()
        failed.lastError shouldBe StoredError.of(ReattachErrors.cannotResume(saved))
        failed.updatedAtMs shouldBe launchedAt
        failed.updatedAtMs shouldNotBe saved.updatedAtMs
        val kept = engine.snapshot().undelivered.single()
        kept.record shouldBe failed
        val error = kept.outcome.failure().shouldBeInstanceOf<AmplifyS3TransferException>()
        error.message shouldBe "The upload saved in the transfer store could not be resumed, so it was stopped, and " +
            "its multipart upload is to be aborted."
        error.recoverySuggestion shouldBe "Start the upload again."
        error.cause.shouldBeNull()
        kept.final shouldBe S3TransferProgress(0, 100, S3TransferState.FAILED)
        engine.store.log.count { it == "load" } shouldBe 1
        engine.transport.abortsSent shouldBe listOf("mpu-1")
    }

    /**
     * When the store fails the write of a record no machine can go on from, the writer deletes the record, as it does
     * after any failed write (D49), so nothing stale is left to rebuild; the failure, with its upload ID, then rests on
     * the result this process keeps for listTransfers, whose abort startup cleanup sends (PR 30).
     *
     * - Given: an upload saved in a state this version doesn't know, with its upload ID `mpu-1`, and a store whose
     *   write of a failed record fails
     * - When:
     *    - the bucket warms up
     * - Then:
     *    - the failed write is followed by the record's delete, and the store holds nothing; the kept result is failed,
     *      undelivered, with its upload ID, so it owes its abort
     */
    @Test
    fun `a record no machine can go on from whose failed write fails is deleted, its failure kept`() = engineTest(
        store = RecordingTransferStore(failing = { line -> line.endsWith(" failed") })
    ) { engine ->
        // Given
        val saved = savedUpload(source(), status = StoredStatus.of("uploading")).copy(uploadId = "mpu-1")
        engine.store.seed(saved)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        engine.store.writes shouldBe listOf("upsert upload-1 4 failed", "delete upload-1")
        engine.store.stored.shouldBeEmpty()
        val kept = engine.snapshot().undelivered.single().record
        kept.status shouldBe TransferStatus.FAILED
        kept.uploadId shouldBe "mpu-1"
        kept.owesAbort.shouldBeTrue()
    }

    /**
     * Records the machines reject fail with their kind's texts and nothing underneath: an upload's without its file's
     * modification time, a download's without its local file, and one of a kind this version doesn't know, a
     * "transfer", which isn't kept, as no list shows it: Swift's store drops such a row at its read (Swift's
     * testAnUploadOrDownloadRecordItCannotRebuildIsListedOnceThenRemoved, whose hand-out ReattachListingTest ports).
     *
     * - Given: those three records, oldest first
     * - When:
     *    - the bucket warms up
     * - Then:
     *    - each is saved failed at its next revision with its kind's texts; the first two are kept, in that order, and
     *      the last waits in the store alone
     */
    @Test
    fun `records the machines reject are saved failed with their kind's texts`() = engineTest { engine ->
        // Given
        val upload = savedUpload(source(), id = "a-upload", created = 1).copy(sourceMtimeNs = null)
        val download = savedDownload(File(folder.newFolder(), "video.mp4"), id = "b-download", created = 2)
            .copy(localPath = null)
        val unknown = savedUpload(source(), id = "c-stream", created = 3).copy(kind = StoredKind.of("upload_stream"))
        engine.store.seed(upload, download, unknown)

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        engine.store.writes shouldBe
            listOf("upsert a-upload 4 failed", "upsert b-download 5 failed", "upsert c-stream 4 failed")
        val kept = engine.snapshot().undelivered
        kept.map { it.id.value } shouldBe listOf("a-upload", "b-download")
        val unknownRecord = engine.store.stored.single { it.record.id == unknown.id }.record
        val errors = kept.map { it.outcome.failure() } + checkNotNull(unknownRecord.lastError).toException()
        errors.map { it.message to it.recoverySuggestion } shouldBe listOf(
            "The upload saved in the transfer store could not be resumed, so it was stopped." to
                "Start the upload again.",
            "The download saved in the transfer store could not be resumed, so it was stopped." to
                "Start the download again.",
            "The transfer saved in the transfer store could not be resumed, so it was stopped." to
                "Start the transfer again."
        )
        errors.forEach { it.cause.shouldBeNull() }
        unknownRecord.kind shouldBe StoredKind.of("upload_stream")
    }

    /**
     * A download no machine can go on from deletes its partial before its failed record, as a failed download does
     * (§5.15), so a death between the two leaves a record that fails again, never a partial no record names; its local
     * file is left alone.
     *
     * - Given: a download saved in a state this version doesn't know, its partial holding 400 bytes, a local file, and
     *   a store whose write of the failed record waits
     * - When:
     *    - the bucket warms up, and the write then goes through
     * - Then:
     *    - the partial is gone while the write waits; the record is then saved failed, and the local file holds what it
     *      held
     */
    @Test
    fun `a download no machine can go on from deletes its partial first, and keeps its local file`() =
        engineTest { engine ->
            // Given
            val local = File(folder.newFolder(), "video.mp4").apply { writeText("older") }
            val saved = savedDownload(local, status = StoredStatus.of("verifying"))
            val partial = File(local.parentFile, checkNotNull(saved.partialName))
            engine.store.seed(saved)
            val write = CompletableDeferred<Unit>()
            engine.store.holding = { line -> write.takeIf { line == "upsert download-1 5 failed" } }

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val partialWhileTheWriteWaits = partial.exists()
            val writtenWhileItWaits = engine.store.writes
            write.complete(Unit)
            advanceUntilIdle()

            // Then
            partialWhileTheWriteWaits.shouldBeFalse()
            writtenWhileItWaits.shouldBeEmpty()
            engine.store.writes shouldBe listOf("upsert download-1 5 failed")
            partial.exists().shouldBeFalse()
            local.readText() shouldBe "older"
        }

    /**
     * Past 1,000 kept results, a finished record stays in the store alone, for a later process, and a record no machine
     * can go on from is still saved failed, so it is listed later, though not kept now.
     *
     * - Given: 1,001 completed uploads no handle got, then one saved in a state this version doesn't know
     * - When:
     *    - the bucket warms up
     * - Then:
     *    - the 1,000 oldest are kept; the last completed one is not, and the unknown one is saved failed but not kept
     */
    @Test
    fun `past 1,000 kept results the rest wait in the store, and an unrebuildable record is still saved failed`() =
        engineTest(timeout = 30.seconds) { engine ->
            // Given
            val local = source()
            val completed = (0 until 1_001).map { index ->
                savedUpload(local, id = "done-%04d".format(index), created = index.toLong())
                    .copy(status = TransferStatus.COMPLETED)
            }
            val unknown = savedUpload(local, id = "unknown", created = 2_000).copy(status = StoredStatus.of("x"))
            engine.store.seed(*(completed + unknown).toTypedArray())

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // Then
            val kept = engine.snapshot().undelivered
            kept shouldHaveSize TransferCoordinator.UNDELIVERED_LIMIT
            kept.map { it.id } shouldBe completed.take(1_000).map { it.id }
            engine.store.writes shouldBe listOf("upsert unknown 4 failed")
        }

    // MARK: The transfers taken in before the load

    /**
     * A read of the store after one that failed rebuilds no transfer this coordinator took in before it, though the
     * store holds its record: that transfer already ran here (SW-C6's analogue; Swift's
     * testReadingTheStoreAgainLeavesTransfersTakenInMeanwhileAlone). That holds for one taken in after the failed read
     * as for one taken in before it.
     *
     * - Given: a store whose open fails, and two uploads S3 refuses with AccessDenied, each saving its first record but
     *   neither its failed record nor the delete after it; the first runs after a warm start's failed read, and the
     *   second while the read its own submit asked for is still in flight, and fails too
     * - When:
     *    - their results are taken, the store opens again, and a warm start reads it
     * - Then:
     *    - each failed once, with access denied, and the store still holds both first records, waiting; the read
     *      rebuilt neither, kept neither, and sent nothing more: two PutObjects in all
     */
    @Test
    fun `a read after a failed one spares the transfers taken in until then`() = engineTest(
        store = RecordingTransferStore(
            failing = { line -> line == "open" || line.endsWith(" failed") || line.startsWith("delete") }
        )
    ) { engine ->
        // Given
        engine.transport.script(PUT, throwing(s3Failure(403, "AccessDenied")), throwing(s3Failure(403, "AccessDenied")))
        engine.coordinator.warmStart()
        advanceUntilIdle()
        val first = engine.submitUpload(source(), "public/first.jpg")
        val second = engine.submitUpload(source(), "public/second.jpg")
        val errors = listOf(first, second).map { it.operation.result().shouldBeFailure().error }
        advanceUntilIdle()
        val outOfReach = engine.snapshot().reattach

        // When
        engine.store.failing = { line -> line.endsWith(" failed") || line.startsWith("delete") }
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        outOfReach.shouldBeInstanceOf<Reattach.OutOfReach>()
        errors.map { it.javaClass.simpleName } shouldBe
            listOf("AmplifyS3AccessDeniedException", "AmplifyS3AccessDeniedException")
        engine.store.stored.map { it.record.id to it.record.status }.toSet() shouldBe
            setOf(first.id to TransferStatus.WAITING, second.id to TransferStatus.WAITING)
        val snapshot = engine.snapshot()
        snapshot.reattach.shouldBeInstanceOf<Reattach.Done>().loaded.toSet() shouldBe setOf(first.id, second.id)
        snapshot.transfers.shouldBeEmpty()
        snapshot.undelivered.shouldBeEmpty()
        engine.transport.calls.filter { it.operation == PUT } shouldHaveSize 2
    }

    /**
     * Transfers submitted before, while or after the store loads are each taken in once and sent once, and the
     * transfer the load rebuilds once: a submit during the load is never dropped (SW-C6; Swift's
     * testTransfersSubmittedAsTheStoreIsReattachedAreNeverCancelled, without its tasks). The load, queued ahead of the
     * new upload's first write, never holds its record here, so a duplicate is pinned by the read after a failed one
     * instead (`a read after a failed one spares the transfers taken in until then`). No transfer stays in the set of
     * those taken in before the load once its records are applied, nor joins it after.
     *
     * - Given: in each of three rounds, a store holding an upload saved in progress, whose load waits at a gate
     * - When:
     *    - a new upload is submitted before the warm start, while its load waits, or once it is through
     * - Then:
     *    - in each round both uploads complete, each with one PutObject, the coordinator holds each once, and its set
     *      of transfers taken in before the load is empty
     */
    @Test
    fun `a transfer submitted before, while or after the store loads is sent once, and the saved one once`() =
        runTest(timeout = 30.seconds) {
            listOf("before", "while", "after").forEach { round ->
                val engine = EngineHarness(testScheduler)
                engine.running {
                    // Given
                    val saved = savedUpload(source())
                    engine.store.seed(saved)
                    val gate = CompletableDeferred<Unit>()
                    engine.store.holding = { line -> gate.takeIf { line == "load" } }
                    engine.transport.script(PUT, putSucceeds(), putSucceeds())

                    // When
                    var submitted: Submitted? = null
                    if (round == "before") submitted = engine.submitUpload(source())
                    engine.coordinator.warmStart()
                    runCurrent()
                    if (round == "while") submitted = engine.submitUpload(source())
                    gate.complete(Unit)
                    advanceUntilIdle()
                    if (round == "after") submitted = engine.submitUpload(source())
                    advanceUntilIdle()
                    val new = checkNotNull(submitted)

                    // Then
                    withClue(round) {
                        val snapshot = engine.snapshot()
                        snapshot.transfers.count { it == new.id } shouldBe 1
                        snapshot.transfers.count { it == saved.id } shouldBe 1
                        snapshot.takenInBeforeLoad shouldBe 0
                        engine.transport.puts("public/new.jpg") shouldHaveSize 1
                        engine.transport.puts() shouldHaveSize 1
                        new.operation.result().shouldBeInstanceOf<Result.Success<*>>()
                    }
                }
            }
        }

    /**
     * Rebuilt transfers take this coordinator's next places in its order, in load order, whatever sequence their
     * records keep, as Swift's reattach counts them (PR 22's note): so a slot that frees goes to a rebuilt upload
     * before an upload submitted after the load, the earliest submitted first (D45).
     *
     * - Given: five uploads saved in progress whose records keep the sequences 501 to 505, a client registered, and
     *   PutObjects of which the first four wait
     * - When:
     *    - the bucket warms up, a new upload is submitted, and then the first PutObject, then the rest, go through
     * - Then:
     *    - four PutObjects ran while the slots were busy; the fifth rebuilt upload was sent before the new one
     */
    @Test
    fun `rebuilt transfers come before a transfer submitted after the load`() =
        engineTest(timeout = 30.seconds) { engine ->
            // Given
            val saved = (1..5).map { index ->
                savedUpload(source(), id = "saved-$index", created = index.toLong()).copy(sequence = 500L + index)
            }
            engine.store.seed(*saved.toTypedArray())
            engine.register(engine.context)
            val gates = List(TransferCoordinator.SLOT_LIMIT) { CompletableDeferred<Unit>() }
            gates.forEach { engine.transport.script(PUT, waitsFor(it, putSucceeds())) }
            engine.transport.script(PUT, putSucceeds(), putSucceeds())

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()
            engine.submitUpload(source(), "public/new.jpg")
            advanceUntilIdle()
            val sentWhileTheSlotsWereBusy = engine.transport.calls.count { it.operation == PUT }
            gates.first().complete(Unit)
            advanceUntilIdle()
            gates.drop(1).forEach { it.complete(Unit) }
            advanceUntilIdle()

            // Then
            sentWhileTheSlotsWereBusy shouldBe TransferCoordinator.SLOT_LIMIT
            engine.transport.calls.filter { it.operation == PUT }.map { (it.request as PutRequest).target.key } shouldBe
                List(5) { KEY } + "public/new.jpg"
        }

    // MARK: The context a rebuilt transfer takes (§5.10)

    /**
     * A rebuilt transfer takes the first open context bound to the coordinator, a client's that used the bucket, before
     * one only registered for it (Swift's testABoundClientIsTakenBeforeARegisteredOne).
     *
     * - Given: an upload saved in progress, a client registered for the bucket, and another that submitted a transfer
     *   that isn't persisted, binding its context
     * - When:
     *    - the bucket warms up
     * - Then:
     *    - the rebuilt upload runs with the bound client's context, and its PutObject is sent with it
     */
    @Test
    fun `a rebuilt transfer takes a bound client's context before a registered one's`() = engineTest { engine ->
        // Given
        val saved = savedUpload(source())
        engine.store.seed(saved)
        val registered = testContext()
        engine.register(registered)
        val bound = testContext()
        engine.submit(engine.machine(startsAttempt = false), context = bound)
        engine.transport.script(PUT, putSucceeds())

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        engine.snapshot().transferContexts[saved.id].shouldBeNull()
        engine.transport.puts() shouldHaveSize 1
        engine.transportContexts.single() shouldBeSameInstanceAs bound
    }

    /**
     * With no client bound, a rebuilt transfer takes the first client registered for its bucket, and keeps that
     * context, with the user it took, when that client closes and another binds later, through a retry, as a transfer
     * a client started keeps its client's (Swift's testATransferFoundInTheStoreKeepsTheContextItTook).
     *
     * - Given: an upload saved in progress, two clients registered, and a first PutObject that S3 answers 503
     * - When:
     *    - the bucket warms up; then the first client closes, a third registers, binding, and the retry is sent
     * - Then:
     *    - the upload took the first registered context, and kept it, closed, after the third bound: both
     *      PutObjects are sent with it; it completes, giving back the user it held, and, kept for a list, has no
     *      context
     */
    @Test
    fun `a rebuilt transfer takes the first registered client's context, and keeps it`() = engineTest { engine ->
        // Given
        val saved = savedUpload(source())
        engine.store.seed(saved)
        val first = testContext()
        engine.register(first)
        engine.register(testContext())
        engine.transport.script(PUT, throwing(s3Failure(503)), putSucceeds())

        // When
        engine.coordinator.warmStart()
        runCurrent()
        val took = engine.snapshot().transferContexts[saved.id]
        val usersBeforeTheClose = first.userCount
        first.close()
        val later = testContext()
        engine.register(later)
        advanceUntilIdle()

        // Then
        took shouldBeSameInstanceAs first
        usersBeforeTheClose shouldBe 1
        val snapshot = engine.snapshot()
        snapshot.transferContexts[saved.id].shouldBeNull()
        snapshot.boundContexts shouldContain later
        engine.transport.puts() shouldHaveSize 2
        engine.transportContexts shouldHaveSize 2
        engine.transportContexts.forEach { it shouldBeSameInstanceAs first }
        snapshot.keptResults.getValue(saved.id).shouldBeInstanceOf<Result.Success<*>>()
        first.isClosed.shouldBeTrue()
        first.userCount shouldBe 0
    }

    /**
     * A rebuilt transfer never takes a closed client's context: with only a closed client bound and none of its bucket
     * registered, it waits, sending nothing, and runs once an open client registers, with that client's context
     * (Swift's testATransferFoundInTheStoreWaitsForAnOpenClient, whose link saves the restart before the bind;
     * departure 7).
     *
     * - Given: an upload saved in progress, and a coordinator bound to one client, then closed, with no client of its
     *   bucket registered
     * - When:
     *    - the bucket's store loads, and later an open client registers, binding its context
     * - Then:
     *    - until then it has no context, writes nothing, sends nothing and counts as runnable, the closed client still
     *      bound but lending it no user; then it takes the open one's context, restarts and completes
     */
    @Test
    fun `a rebuilt transfer waits for an open client of its bucket, then runs with its context`() =
        engineTest { engine ->
            // Given
            val saved = savedUpload(source())
            engine.store.seed(saved)
            engine.transport.script(PUT, putSucceeds())
            val closed = testContext()
            engine.coordinator.bind(closed)
            runCurrent()
            closed.close() shouldBe true

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val waiting = engine.snapshot()
            val writesWhileWaiting = engine.store.writes
            val client = testContext()
            engine.register(client)
            advanceUntilIdle()

            // Then
            waiting.boundContexts shouldBe listOf(closed)
            waiting.transfers shouldBe listOf(saved.id)
            waiting.transferContexts[saved.id].shouldBeNull()
            waiting.holdRunnable shouldBe 1
            writesWhileWaiting.shouldBeEmpty()
            closed.userCount shouldBe 0
            val bound = engine.snapshot()
            bound.transferContexts[saved.id].shouldBeNull()
            engine.store.writes shouldBe listOf("upsert upload-1 4 waiting", "upsert upload-1 5 completed")
            engine.transport.puts() shouldHaveSize 1
            engine.transportContexts.single() shouldBeSameInstanceAs client
        }

    /**
     * With no client bound, a rebuilt transfer takes the first open client registered for its bucket, skipping a
     * closed one and one the GC collected, registered before it (Swift's
     * testATransferFoundInTheStoreSkipsAClosedRegisteredClient, plus a released client).
     *
     * - Given: an upload saved in progress, and three clients registered for its bucket before its coordinator was
     *   built, so none is bound: a closed one, one whose client the GC collected, and an open one
     * - When:
     *    - the bucket warms up
     * - Then:
     *    - its PutObject went with the open client's context; the other two lent it no user, and the open one's went
     *      back at its delivery
     */
    @Test
    fun `a rebuilt transfer skips a closed or released client registered before an open one`() = engineTest { engine ->
        // Given
        val saved = savedUpload(source())
        engine.store.seed(saved)
        val closed = testContext().apply { close() }
        engine.register(closed)
        val released = contextOf(WeakReference<AmplifyS3Client>(null))
        engine.register(released)
        val open = testContext()
        engine.register(open)
        engine.transport.script(PUT, putSucceeds())

        // When
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // Then
        val snapshot = engine.snapshot()
        snapshot.boundContexts.shouldBeEmpty()
        snapshot.transferContexts[saved.id].shouldBeNull()
        engine.transportContexts.single() shouldBeSameInstanceAs open
        snapshot.keptResults.getValue(saved.id).shouldBeInstanceOf<Result.Success<*>>()
        closed.userCount shouldBe 0
        released.userCount shouldBe 0
        open.userCount shouldBe 0
    }

    /**
     * A client the GC collects without close() is skipped as a closed one is, though a transfer it started keeps its
     * context alive: a rebuilt transfer takes the next open client's (Swift's
     * testAReleasedClientsContextIsSkippedWhileItsTransferRuns, as Swift arranges it). A's own upload is persisted, so
     * the store loads while A lives, and the saved upload, paused, takes no context until its resume.
     *
     * - Given: an upload saved paused, and client A, whose own persisted transfer's PutObject runs and loads the store,
     *   which the GC then collects
     * - When:
     *    - client B lists, and the saved upload is resumed through the listed operation
     * - Then:
     *    - the load gave the saved upload no context; A's context is closed, its transfer still holding it; the saved
     *      upload took B's context, and its PutObject went with it, after A's own went with A's
     */
    @Test
    fun `a released client's context is skipped while its transfer runs`() = engineTest { engine ->
        // Given
        val saved = savedUpload(source(), status = TransferStatus.PAUSED)
        engine.store.seed(saved)
        val held = CompletableDeferred<Unit>()
        engine.transport.script(PUT, waitsFor(held, putSucceeds()), putSucceeds())
        val clientA = mockk<AmplifyS3Client>()
        val reference = WeakReference(clientA)
        val contextA = contextOf(reference)
        val tracked = engine.runtime.collectedClients.track(clientA, contextA)
        engine.register(contextA)
        val running = engine.submit(engine.machine(persists = true), persisted = true, context = contextA)
        runCurrent()
        val atTheLoad = engine.snapshot()
        reference.clear()
        tracked.enqueue()

        // When
        val contextB = testContext()
        engine.register(contextB)
        val listed = engine.coordinator.listTransfers(contextB).shouldBeSuccess().data
        val upload = listed.single { it.transferId == saved.id.value }.upload()
        upload.resume()
        runCurrent()

        // Then
        atTheLoad.reattach.shouldBeInstanceOf<Reattach.Done>().loaded shouldContain saved.id
        atTheLoad.transferContexts[saved.id].shouldBeNull()
        contextA.isClosed.shouldBeTrue()
        val snapshot = engine.snapshot()
        snapshot.transferContexts[running.id] shouldBeSameInstanceAs contextA
        snapshot.transferContexts[saved.id].shouldBeNull()
        engine.transportContexts shouldHaveSize 2
        engine.transportContexts[0] shouldBeSameInstanceAs contextA
        engine.transportContexts[1] shouldBeSameInstanceAs contextB
        held.complete(Unit)
        advanceUntilIdle()
        running.operation.result().shouldBeInstanceOf<Result.Success<*>>()
        upload.result().shouldBeSuccess()
    }

    /**
     * A context that refuses its bind, closed, or left by a client the GC collected, after the coordinator read it as
     * bindable, is skipped for good, and the rebuilt transfer takes the next one's user instead (§5.16, PR 27's
     * acquireForBind).
     *
     * - Given: in each of two rounds, an upload saved in progress; a coordinator whose bound client is closed, or
     *   collected, as its registered contexts are read, after the bound ones; and an open registered one
     * - When:
     *    - the bucket warms up
     * - Then:
     *    - the upload took the open context, holding one of its users until its delivery, and its PutObject went with
     *      it; the refusing one lent it none
     */
    @Test
    fun `a context whose bind is refused is skipped for the next`() = runTest(timeout = 10.seconds) {
        listOf("closed", "collected").forEach { round ->
            val engine = EngineHarness(testScheduler)
            val client = WeakReference(mockk<AmplifyS3Client>())
            val refusing = contextOf(client)
            val open = testContext()
            val armed = AtomicBoolean(false)
            val coordinator = TransferCoordinator(photos, engine.environment) {
                if (armed.get()) if (round == "closed") refusing.close() else client.clear()
                listOf(open)
            }
            try {
                // Given
                val saved = savedUpload(source())
                engine.store.seed(saved)
                val put = CompletableDeferred<Unit>()
                engine.transport.script(PUT, waitsFor(put, putSucceeds()))
                coordinator.bind(refusing)
                runCurrent()
                val boundFirst = coordinator.snapshot().boundContexts

                // When
                armed.set(true)
                coordinator.warmStart()
                runCurrent()
                val running = coordinator.snapshot()
                val users = open.userCount
                put.complete(Unit)
                advanceUntilIdle()

                // Then
                withClue(round) {
                    boundFirst shouldBe listOf(refusing)
                    refusing.isBindable.shouldBeFalse()
                    running.transferContexts[saved.id] shouldBeSameInstanceAs open
                    users shouldBe 2
                    refusing.userCount shouldBe 0
                    engine.transportContexts.single() shouldBeSameInstanceAs open
                    coordinator.snapshot().keptResults.getValue(saved.id).shouldBeInstanceOf<Result.Success<*>>()
                    open.userCount shouldBe 0
                }
            } finally {
                coordinator.shutdown()
            }
            engine.runtime.shutdownForTests()
            engine.checkEnd()
        }
    }

    /**
     * An abort waiting for a context skips one that refuses its bind, closed, or left by a client the GC collected,
     * after the coordinator read it as bindable, and goes with the next one's user, as a rebuilt transfer does (§5.16,
     * PR 27's acquireForBind).
     *
     * - Given: in each of two rounds, a multipart upload saved in progress as `mpu-1`, cancelled while no client's
     *   context is bound or registered, so its abort waits for one; a client whose context is closed, or collected, as
     *   the registered contexts are read, after the bound ones; and an open registered one
     * - When:
     *    - that client binds
     * - Then:
     *    - the abort of `mpu-1` went with the open context, holding two of its users while S3 answered, its run's and
     *      its try's, and none after; the refusing one lent it none, and no abort waits
     */
    @Test
    fun `an abort waiting for a context skips one whose bind is refused for the next`() =
        runTest(timeout = 10.seconds) {
            listOf("closed", "collected").forEach { round ->
                val engine = EngineHarness(testScheduler)
                // Held strongly until the round clears it, so no GC collects the client before.
                val held = AtomicReference<AmplifyS3Client?>(mockk())
                val client = WeakReference(checkNotNull(held.get()))
                val refusing = contextOf(client)
                val open = testContext()
                val armed = AtomicBoolean(false)
                val coordinator = TransferCoordinator(photos, engine.environment) {
                    if (armed.get()) {
                        if (round == "closed") {
                            refusing.close()
                        } else {
                            held.set(null)
                            client.clear()
                        }
                        listOf(open)
                    } else {
                        emptyList()
                    }
                }
                try {
                    // Given
                    val video = sparseFile(folder.newFolder(), "video.mov", 2 * PartPlan.MINIMUM_PART_SIZE + 100)
                    val saved = savedMultipartUpload(video)
                    engine.store.seed(saved)
                    val answered = CompletableDeferred<Unit>()
                    engine.transport.script(ABORT, waitsFor(answered, aborted))
                    coordinator.warmStart()
                    runCurrent()
                    coordinator.control.send(saved.id, TransferCommand.CANCEL)
                    runCurrent()
                    val waiting = coordinator.snapshot().abortsAwaitingContext

                    // When
                    armed.set(true)
                    coordinator.bind(refusing)
                    runCurrent()
                    val users = open.userCount
                    answered.complete(Unit)
                    advanceUntilIdle()

                    // Then
                    withClue(round) {
                        waiting shouldBe listOf("mpu-1")
                        refusing.isBindable.shouldBeFalse()
                        engine.transport.abortedUploads shouldBe listOf("mpu-1")
                        engine.transportContexts.single() shouldBeSameInstanceAs open
                        users shouldBe 2
                        refusing.userCount shouldBe 0
                        open.userCount shouldBe 0
                        coordinator.snapshot().abortsAwaitingContext.shouldBeEmpty()
                    }
                } finally {
                    coordinator.shutdown()
                }
                engine.runtime.shutdownForTests()
                engine.checkEnd()
            }
        }

    /**
     * A rebuilt transfer holds one user of the context it takes, from its bind until its delivery, as a submitted one
     * holds its client's from its submit (§5.16); one saved paused whose bind would save and send nothing, as this
     * single-part upload, takes none until its resume binds it, as Swift's takes a context only at its first request.
     * Its result kept for listTransfers holds none, and nor does a finished record kept for one, or a record no machine
     * can go on from (D35).
     *
     * - Given: an upload saved paused, a finished upload no handle got, and an upload saved in a state this version
     *   doesn't know; a client registered, and a PutObject that waits
     * - When:
     *    - the bucket warms up, and the paused upload is then resumed, its PutObject sent and then answered
     * - Then:
     *    - paused, it held no user of the client's context, and the two kept records none; resumed, it held one, and
     *      its PutObject one of its own; once it completed, its result kept, none was left
     */
    @Test
    fun `a rebuilt transfer holds a user of its context until its delivery, and kept results hold none`() =
        engineTest { engine ->
            // Given
            val paused = savedUpload(source(), status = TransferStatus.PAUSED, created = 1)
            val finished = savedUpload(source(), id = "upload-2", status = TransferStatus.FAILED, created = 2)
            val unknown = savedUpload(source(), id = "upload-3", status = StoredStatus.of("uploading"), created = 3)
            engine.store.seed(paused, finished, unknown)
            val client = testContext()
            engine.register(client)
            val put = CompletableDeferred<Unit>()
            engine.transport.script(PUT, waitsFor(put, putSucceeds()))

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val whilePaused = client.userCount
            val kept = engine.snapshot().undelivered.map { it.id }.toSet()
            engine.command(paused.id, TransferCommand.RESUME)
            runCurrent()
            val whileSent = client.userCount
            put.complete(Unit)
            advanceUntilIdle()

            // Then
            whilePaused shouldBe 0
            kept shouldBe setOf(finished.id, unknown.id)
            whileSent shouldBe 2
            engine.snapshot().keptResults.getValue(paused.id).shouldBeInstanceOf<Result.Success<*>>()
            client.userCount shouldBe 0
        }

    /**
     * A pause of a rebuilt transfer waiting for its bind reaches its machine at once, as Swift's does: it shows paused,
     * no longer counts for the hold, and is saved paused once bound; a resume then sends it. A cancel ends one at once,
     * bound or not (Swift's testAPauseBeforeAnUploadsLinkAppliesAfterIt, at the coordinator).
     *
     * - Given: two uploads saved in progress, and no client of their bucket
     * - When:
     *    - once loaded, the first is paused and the second cancelled; then a client registers; then the first resumes
     * - Then:
     *    - the cancel saves the second cancelled at once, its result kept; the first counts for no hold, writes nothing
     *      until the bind, which saves it paused, sending nothing; the resume saves it waiting and sends it
     */
    @Test
    fun `a pause before the bind applies once bound, and a cancel at once`() = engineTest { engine ->
        // Given
        val paused = savedUpload(source(), id = "a-upload", created = 1)
        val cancelled = savedUpload(source(), id = "b-upload", created = 2)
        engine.store.seed(paused, cancelled)
        engine.transport.script(PUT, putSucceeds())
        engine.coordinator.warmStart()
        advanceUntilIdle()
        val runnableAtTheLoad = engine.snapshot().holdRunnable

        // When
        engine.command(paused.id, TransferCommand.PAUSE)
        engine.command(cancelled.id, TransferCommand.CANCEL)
        advanceUntilIdle()
        val beforeTheBind = engine.store.writes
        val runnableBeforeTheBind = engine.snapshot().holdRunnable
        engine.register(testContext())
        advanceUntilIdle()
        val atTheBind = engine.store.writes
        val sentWhilePaused = engine.transport.calls.size
        engine.command(paused.id, TransferCommand.RESUME)
        advanceUntilIdle()

        // Then
        runnableAtTheLoad shouldBe 2
        beforeTheBind shouldBe listOf("upsert b-upload 4 cancelled")
        runnableBeforeTheBind shouldBe 0
        engine.snapshot().keptResults.getValue(cancelled.id).failure()
            .shouldBeInstanceOf<AmplifyS3CancelledException>()
        atTheBind shouldBe beforeTheBind + "upsert a-upload 4 paused"
        sentWhilePaused shouldBe 0
        engine.store.writes shouldBe atTheBind + listOf("upsert a-upload 5 waiting", "upsert a-upload 6 completed")
    }

    /**
     * The commands a rebuilt transfer waiting for its bind holds keep their order: a resume of one saved paused waits
     * for a context, and so does a pause after it, so the machine hears both, in order, once bound; a resume of one
     * paused before the bind waits too, and then restarts it.
     *
     * - Given: an upload saved paused and one saved in progress, and no client of their bucket
     * - When:
     *    - the first is resumed and then paused, the second paused and then resumed; then a client registers
     * - Then:
     *    - before the bind nothing is written or sent and neither counts for the hold; at the bind the first saves its
     *      resume and its pause and sends nothing, and the second restarts and is sent
     */
    @Test
    fun `a resume and a pause before the bind are heard in order once bound`() = engineTest { engine ->
        // Given
        val resumedThenPaused = savedUpload(source(), id = "a-upload", status = TransferStatus.PAUSED, created = 1)
        val pausedThenResumed = savedUpload(source(), id = "b-upload", created = 2)
        engine.store.seed(resumedThenPaused, pausedThenResumed)
        engine.transport.script(PUT, putSucceeds())
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // When
        engine.command(resumedThenPaused.id, TransferCommand.RESUME)
        engine.command(resumedThenPaused.id, TransferCommand.PAUSE)
        engine.command(pausedThenResumed.id, TransferCommand.PAUSE)
        engine.command(pausedThenResumed.id, TransferCommand.RESUME)
        advanceUntilIdle()
        val beforeTheBind = engine.store.writes
        val runnableBeforeTheBind = engine.snapshot().holdRunnable
        engine.register(testContext())
        advanceUntilIdle()

        // Then
        beforeTheBind.shouldBeEmpty()
        runnableBeforeTheBind shouldBe 0
        engine.store.writes.filter { it.startsWith("upsert a-upload ") } shouldBe
            listOf("upsert a-upload 4 waiting", "upsert a-upload 5 paused")
        engine.store.writes.filter { it.startsWith("upsert b-upload ") } shouldBe
            listOf("upsert b-upload 4 waiting", "upsert b-upload 5 completed")
        engine.transport.calls.map { it.operation } shouldBe listOf(PUT)
        engine.snapshot().keptResults.keys shouldBe setOf(pausedThenResumed.id)
    }

    /**
     * A resume of a rebuilt transfer saved paused waits for its bind too: with no context, it would need one for its
     * request, so it is held, and applied once a client binds it.
     *
     * - Given: an upload saved paused, and no client of its bucket
     * - When:
     *    - once loaded, it is resumed; then a client registers
     * - Then:
     *    - the resume writes and sends nothing and leaves it paused; at the bind it saves it waiting and sends it,
     *      with that client's context, and it completes
     */
    @Test
    fun `a resume before the bind waits for it`() = engineTest { engine ->
        // Given
        val saved = savedUpload(source(), status = TransferStatus.PAUSED)
        engine.store.seed(saved)
        engine.transport.script(PUT, putSucceeds())
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // When
        engine.command(saved.id, TransferCommand.RESUME)
        advanceUntilIdle()
        val beforeTheBind = engine.store.writes
        val sentBeforeTheBind = engine.transport.calls.size
        val runnableBeforeTheBind = engine.snapshot().holdRunnable
        val client = testContext()
        engine.register(client)
        advanceUntilIdle()

        // Then
        beforeTheBind.shouldBeEmpty()
        sentBeforeTheBind shouldBe 0
        runnableBeforeTheBind shouldBe 0
        engine.store.writes shouldBe listOf("upsert upload-1 4 waiting", "upsert upload-1 5 completed")
        engine.transportContexts.single() shouldBeSameInstanceAs client
        engine.snapshot().transferContexts[saved.id].shouldBeNull()
        engine.snapshot().keptResults.getValue(saved.id).shouldBeInstanceOf<Result.Success<*>>()
    }

    /**
     * A cancel of a rebuilt transfer waiting for its bind goes through at once though a resume is held before it, as a
     * cancel reaches Swift's machine at once: the transfer ends cancelled, and what was held goes with it.
     *
     * - Given: an upload saved paused, and no client of its bucket
     * - When:
     *    - once loaded, it is resumed, which waits for the bind, and then cancelled; then a client registers
     * - Then:
     *    - before the bind it is saved cancelled at revision 4, its result kept; the bind writes and sends nothing
     */
    @Test
    fun `a cancel after a held resume goes through at once, and the resume goes with it`() = engineTest { engine ->
        // Given
        val saved = savedUpload(source(), status = TransferStatus.PAUSED)
        engine.store.seed(saved)
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // When
        engine.command(saved.id, TransferCommand.RESUME)
        engine.command(saved.id, TransferCommand.CANCEL)
        advanceUntilIdle()
        val beforeTheBind = engine.store.writes
        val kept = engine.snapshot().keptResults
        engine.register(testContext())
        advanceUntilIdle()

        // Then
        beforeTheBind shouldBe listOf("upsert upload-1 4 cancelled")
        kept.getValue(saved.id).failure().shouldBeInstanceOf<AmplifyS3CancelledException>()
        engine.store.writes shouldBe beforeTheBind
        engine.transport.calls.shouldBeEmpty()
    }

    /**
     * A rebuilt upload whose record has no stall timeout of its own takes that of the client whose context binds it,
     * though that client registers after the load; one with its own keeps that (D15; Swift's
     * testARebuiltUploadTakesItsClientsStallTimeout and
     * testAnAdoptedUploadTakesTheStallTimeoutOfAClientThatBindsLater).
     *
     * - Given: an upload saved in progress with no stall timeout of its own, one with 90 s, and PutObjects that make no
     *   progress; no client of the bucket at the load
     * - When:
     *    - a client whose stall timeout is 30 s registers after the load, and time passes
     * - Then:
     *    - the first fails 30 s into its attempt with the stall's error; the second is still running then, and fails
     *      90 s into it; every record the second writes keeps its 90 s, and every one the first writes keeps none, so
     *      a later launch rebuilds each as this one did
     */
    @Test
    fun `a rebuilt upload takes the stall timeout of the client that binds it, unless its record has one`() =
        engineTest(timeout = 30.seconds) { engine ->
            // Given
            val inheriting = savedUpload(source(), id = "a-upload", created = 1)
            val ninety = S3StallTimeout.Interval(90.seconds)
            val own = savedUpload(source(), id = "b-upload", created = 2, stallTimeout = ninety)
            engine.store.seed(inheriting, own)
            engine.transport.script(
                PUT,
                waitsFor(CompletableDeferred(), putSucceeds()),
                waitsFor(CompletableDeferred(), putSucceeds())
            )
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // When
            engine.register(contextWith(S3StallTimeout.Interval(30.seconds)))
            runCurrent()
            advanceTimeBy(31_000)
            runCurrent()
            val at31 = engine.snapshot().keptResults
            advanceTimeBy(60_000)
            runCurrent()

            // Then
            at31.keys shouldBe setOf(inheriting.id)
            at31.getValue(inheriting.id).failure().message shouldBe StallWatchdog.stallError(30_000_000_000).message
            val kept = engine.snapshot().keptResults
            kept.getValue(own.id).failure().message shouldBe StallWatchdog.stallError(90_000_000_000).message
            val written = engine.store.upserted.groupBy({ it.id }, { it.stallTimeout })
            written.getValue(own.id) shouldBe listOf(ninety, ninety)
            written.getValue(inheriting.id) shouldBe listOf(null, null)
        }

    // MARK: A cancel at each stage (MC 29)

    /**
     * A cancel ends a rebuilt upload at each stage it can wait in, its record saved cancelled and its result kept,
     * and whatever it waited for then changes nothing: its client's context, its file's check, a slot, its PutObject,
     * or its backoff after a failure (MC 29's body).
     *
     * - Given: in each of five rounds, an upload saved in progress brought to one stage
     * - When:
     *    - it is cancelled, and then what it waited for ends: a client registers, the check comes back, another
     *      upload's PutObject frees its slot, the PutObject ends cancelled, or the backoff passes
     * - Then:
     *    - its last write is its cancelled record, its result is the cancel, its PutObject, if one ran, was cancelled,
     *      and no other PutObject of it was sent
     */
    @Test
    fun `a cancel ends a rebuilt upload at each stage, its record saved cancelled`() = runTest(timeout = 30.seconds) {
        val inspectGate = CompletableDeferred<Unit>()
        val slotGates = List(TransferCoordinator.SLOT_LIMIT) { CompletableDeferred<Unit>() }
        // Each stage: how the upload is brought to it, and then how what it waits for there ends.
        val stages = listOf<Triple<String, EngineStep, EngineStep>>(
            Triple("waiting for a client's context", { engine ->
                engine.coordinator.warmStart()
                advanceUntilIdle()
            }, { engine ->
                engine.register(engine.context)
                runCurrent()
            }),
            Triple("checking its file", { engine ->
                engine.register(engine.context)
                engine.coordinator.warmStart()
                runCurrent()
            }, { _ ->
                inspectGate.complete(Unit)
                runCurrent()
            }),
            Triple("waiting for a slot", { engine ->
                slotGates.forEach { gate ->
                    engine.transport.script(PUT, waitsFor(gate, putSucceeds()))
                    engine.submit(engine.machine())
                }
                engine.coordinator.warmStart()
                runCurrent()
            }, { _ ->
                slotGates.first().complete(Unit)
                runCurrent()
            }),
            Triple("running its PutObject", { engine ->
                engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
                engine.register(engine.context)
                engine.coordinator.warmStart()
                runCurrent()
            }, { _ -> runCurrent() }),
            Triple("backing off after a failure", { engine ->
                engine.transport.script(PUT, throwing(s3Failure(503)))
                engine.register(engine.context)
                engine.coordinator.warmStart()
                runCurrent()
            }, { _ ->
                advanceTimeBy(60_000)
                runCurrent()
            })
        )
        stages.forEach { (stage, reach, ends) ->
            val engine = EngineHarness(
                testScheduler,
                runEffect = { request ->
                    if (stage == "checking its file" && request is EffectRequest.Inspect) inspectGate.await()
                    perform(request)
                }
            )
            engine.running {
                // Given
                val saved = savedUpload(source())
                engine.store.seed(saved)
                reach(engine)

                // When
                engine.command(saved.id, TransferCommand.CANCEL)
                runCurrent()
                ends(engine)

                // Then
                withClue(stage) {
                    engine.store.writes shouldBe if (stage == "waiting for a client's context") {
                        listOf("upsert upload-1 4 cancelled")
                    } else {
                        listOf("upsert upload-1 4 waiting", "upsert upload-1 5 cancelled")
                    }
                    engine.snapshot().keptResults.getValue(saved.id).failure()
                        .shouldBeInstanceOf<AmplifyS3CancelledException>()
                    val puts = engine.transport.puts()
                    val sent = stage == "running its PutObject" || stage == "backing off after a failure"
                    puts.size shouldBe if (sent) 1 else 0
                    if (stage == "running its PutObject") puts.single().cancelled.shouldBeTrue()
                }
            }
        }
    }

    /**
     * A cancel ends a rebuilt download waiting for its client's context at once, needing none: its record is saved
     * cancelled first, as a cancelled download's is, then its partial is deleted, and its result kept; a client that
     * registers later changes nothing.
     *
     * - Given: a download saved in progress, its partial holding 400 bytes, and no client of its bucket
     * - When:
     *    - once loaded, it is cancelled, and then a client registers
     * - Then:
     *    - its one write is its cancelled record at revision 5; its partial is gone and its local file never made; its
     *      result is the download's cancel; nothing is sent
     */
    @Test
    fun `a cancel ends a rebuilt download waiting for its context, its partial deleted`() = engineTest { engine ->
        // Given
        val local = File(folder.newFolder(), "video.mp4")
        val saved = savedDownload(local)
        val partial = File(local.parentFile, checkNotNull(saved.partialName))
        engine.store.seed(saved)
        engine.coordinator.warmStart()
        advanceUntilIdle()

        // When
        engine.command(saved.id, TransferCommand.CANCEL)
        advanceUntilIdle()
        engine.register(engine.context)
        advanceUntilIdle()

        // Then
        engine.store.writes shouldBe listOf("upsert download-1 5 cancelled")
        partial.exists().shouldBeFalse()
        local.exists().shouldBeFalse()
        engine.snapshot().keptResults.getValue(saved.id).failure().message shouldBe DownloadErrors.cancelled().message
        engine.transport.calls.shouldBeEmpty()
    }

    /**
     * A rebuilt download cancelled before its bind takes no client's context while its partial is deleted, since its
     * end needs none: a client that registers then, or a transfer submitted then, lends it no context and no user.
     *
     * - Given: a download saved paused and one saved in progress, no client of their bucket, and their partials'
     *   deletes held
     * - When:
     *    - once loaded, both are cancelled; while the deletes wait, a client registers and an upload is submitted;
     *      then the deletes go through
     * - Then:
     *    - while they waited, neither had a context and the client lent no user; both then ended cancelled, saved so at
     *      revision 5, their partials gone, still with no context, and no user of either client was left
     */
    @Test
    fun `a rebuilt download cancelled before its bind takes no context while its partial is deleted`() =
        runTest(timeout = 10.seconds) {
            val deletes = CompletableDeferred<Unit>()
            val engine = EngineHarness(testScheduler, runEffect = { request ->
                if (request is EffectRequest.DeleteFile) deletes.await()
                perform(request)
            })
            engine.running {
                // Given
                val paused = savedDownload(
                    File(folder.newFolder(), "a.mp4"),
                    id = "a-download",
                    status = TransferStatus.PAUSED,
                    created = 1
                )
                val running = savedDownload(File(folder.newFolder(), "b.mp4"), id = "b-download", created = 2)
                val ids = setOf(paused.id, running.id)
                val partials = listOf(paused, running).map {
                    File(checkNotNull(it.localPath).parentFile, checkNotNull(it.partialName))
                }
                engine.store.seed(paused, running)
                engine.transport.script(PUT, putSucceeds())
                engine.coordinator.warmStart()
                advanceUntilIdle()

                // When
                engine.command(paused.id, TransferCommand.CANCEL)
                engine.command(running.id, TransferCommand.CANCEL)
                advanceUntilIdle()
                val client = testContext()
                engine.register(client)
                advanceUntilIdle()
                val registered = engine.snapshot().transferContexts.filterKeys { it in ids }
                val lent = client.userCount
                engine.submitUpload(source())
                advanceUntilIdle()
                val submitted = engine.snapshot().transferContexts.filterKeys { it in ids }
                deletes.complete(Unit)
                advanceUntilIdle()

                // Then
                registered shouldBe mapOf(paused.id to null, running.id to null)
                lent shouldBe 0
                submitted shouldBe registered
                val after = engine.snapshot()
                after.transferContexts.filterKeys { it in ids } shouldBe registered
                ids.forEach { id ->
                    after.keptResults.getValue(id).failure().shouldBeInstanceOf<AmplifyS3CancelledException>()
                }
                engine.store.writes.filter { "-download " in it } shouldBe
                    listOf("upsert a-download 5 cancelled", "upsert b-download 5 cancelled")
                partials.forEach { it.exists().shouldBeFalse() }
                engine.transport.puts(key = "public/new.jpg") shouldHaveSize 1
                client.userCount shouldBe 0
                engine.context.userCount shouldBe 0
            }
        }

    /**
     * A resume held before a rebuilt download's cancel goes with the cancel, and one sent after the cancel isn't held,
     * so neither binds the download while its partial is deleted, as its end needs no context.
     *
     * - Given: two downloads saved paused, no client of their bucket, and their partials' deletes held
     * - When:
     *    - once loaded, the first is resumed, which waits for a context, and then cancelled; the second is cancelled
     *      and then resumed; then a client registers, and the deletes go through
     * - Then:
     *    - neither took a context or a user, while the deletes waited or after; both ended cancelled, their partials
     *      gone, and nothing was sent
     */
    @Test
    fun `a resume before or after a rebuilt download's cancel binds nothing while its partial is deleted`() =
        runTest(timeout = 10.seconds) {
            val deletes = CompletableDeferred<Unit>()
            val engine = EngineHarness(testScheduler, runEffect = { request ->
                if (request is EffectRequest.DeleteFile) deletes.await()
                perform(request)
            })
            engine.running {
                // Given
                val heldFirst = savedDownload(
                    File(folder.newFolder(), "a.mp4"),
                    id = "a-download",
                    status = TransferStatus.PAUSED,
                    created = 1
                )
                val resumedAfter = savedDownload(
                    File(folder.newFolder(), "b.mp4"),
                    id = "b-download",
                    status = TransferStatus.PAUSED,
                    created = 2
                )
                val ids = setOf(heldFirst.id, resumedAfter.id)
                val partials = listOf(heldFirst, resumedAfter).map {
                    File(checkNotNull(it.localPath).parentFile, checkNotNull(it.partialName))
                }
                engine.store.seed(heldFirst, resumedAfter)
                engine.coordinator.warmStart()
                advanceUntilIdle()

                // When
                engine.command(heldFirst.id, TransferCommand.RESUME)
                engine.command(heldFirst.id, TransferCommand.CANCEL)
                engine.command(resumedAfter.id, TransferCommand.CANCEL)
                engine.command(resumedAfter.id, TransferCommand.RESUME)
                advanceUntilIdle()
                val client = testContext()
                engine.register(client)
                advanceUntilIdle()
                val whileDeleting = engine.snapshot().transferContexts.filterKeys { it in ids }
                val lent = client.userCount
                deletes.complete(Unit)
                advanceUntilIdle()

                // Then
                whileDeleting shouldBe mapOf(heldFirst.id to null, resumedAfter.id to null)
                lent shouldBe 0
                val after = engine.snapshot()
                after.transferContexts.filterKeys { it in ids } shouldBe whileDeleting
                ids.forEach { id ->
                    after.keptResults.getValue(id).failure().shouldBeInstanceOf<AmplifyS3CancelledException>()
                }
                engine.store.writes shouldBe listOf("upsert a-download 5 cancelled", "upsert b-download 5 cancelled")
                partials.forEach { it.exists().shouldBeFalse() }
                engine.transport.calls.shouldBeEmpty()
                client.userCount shouldBe 0
            }
        }

    /**
     * A cancel of a `moving` download waiting for its client's context waits for its repair, which only a bind starts,
     * since a move decides its own end (PR 22's rule; known limit 4): a rename already made then completes it.
     *
     * - Given: a download saved `moving`, its partial already renamed onto its local file, and no client of its bucket
     * - When:
     *    - once loaded, it is cancelled, and then a client registers
     * - Then:
     *    - until the bind it is unfinished, counted runnable, with nothing written or kept; once bound it completes
     *      with no request, its result naming the local file
     */
    @Test
    fun `a cancel of a moving download waiting for its context waits for its repair at the bind`() =
        engineTest { engine ->
            // Given
            val local = File(folder.newFolder(), "video.mp4")
            val saved = savedDownload(local, status = TransferStatus.MOVING, kept = 1_000)
            check(File(local.parentFile, checkNotNull(saved.partialName)).renameTo(local))
            engine.store.seed(saved)
            engine.coordinator.warmStart()
            advanceUntilIdle()

            // When
            engine.command(saved.id, TransferCommand.CANCEL)
            advanceUntilIdle()
            val beforeTheBind = engine.snapshot()
            val writtenBeforeTheBind = engine.store.writes
            engine.register(engine.context)
            advanceUntilIdle()

            // Then
            beforeTheBind.transfers shouldBe listOf(saved.id)
            beforeTheBind.holdRunnable shouldBe 1
            beforeTheBind.keptResults.keys.shouldBeEmpty()
            writtenBeforeTheBind.shouldBeEmpty()
            val kept = engine.snapshot().keptResults.getValue(saved.id) as Result.Success
            (kept.data as TransferValue.Download).result.localFile shouldBe local
            engine.store.writes shouldBe listOf("upsert download-1 5 completed")
            engine.transport.calls.shouldBeEmpty()
        }

    /**
     * A list, or a hold run, ended while the store loads leaves nothing waiting in the coordinator, and the load
     * still goes on to rebuild the saved transfer, which runs (MC 29's body).
     *
     * - Given: a store holding an upload saved in progress, whose load waits at a gate, a client registered, a
     *   listTransfers call waiting for the load and a hold run attached
     * - When:
     *    - the call's caller is cancelled and WorkManager stops the run, then the load goes through
     * - Then:
     *    - the call waited no more once its caller gave up, before the load's end, and was offered nothing; the run is
     *      no longer attached, and the upload completed
     */
    @Test
    fun `a list or a hold run ended while the store loads leaves nothing waiting`() =
        engineTest(holds = true) { engine ->
            // Given
            val saved = savedUpload(source())
            engine.store.seed(saved)
            val gate = CompletableDeferred<Unit>()
            engine.store.holding = { line -> gate.takeIf { line == "load" } }
            engine.register(engine.context)
            engine.transport.script(PUT, putSucceeds())
            val list = launch { engine.coordinator.listTransfers(engine.context) }
            val fake = checkNotNull(engine.holds)
            fake.work.enqueue(photos, REPLACE, expedited = false)
            val run = fake.start()
            runCurrent()
            val whileLoading = engine.snapshot()

            // When
            list.cancel()
            fake.stop(run)
            runCurrent()
            val beforeTheLoadsEnd = engine.snapshot()
            gate.complete(Unit)
            runCurrent()

            // Then
            whileLoading.waitingLists shouldHaveSize 1
            whileLoading.hold.runs shouldHaveSize 1
            beforeTheLoadsEnd.reattach.shouldBeInstanceOf<Reattach.Loading>()
            beforeTheLoadsEnd.waitingLists.shouldBeEmpty()
            val after = engine.snapshot()
            after.waitingLists.shouldBeEmpty()
            after.listOffers.keys.shouldBeEmpty()
            after.hold.runs.shouldBeEmpty()
            fake.runningIds.shouldBeEmpty()
            after.keptResults.getValue(saved.id).shouldBeInstanceOf<Result.Success<*>>()
        }

    // MARK: The store

    /**
     * A store out of reach when reattach first reads it, as before the device is first unlocked, is read again at the
     * next need, a warm start here, which then rebuilds and keeps what an earlier process saved (Swift's
     * testAStoreThatCouldNotBeOpenedIsReadAtTheNextList, whose lists ReattachListingTest ports).
     *
     * - Given: a store whose open fails, holding a paused upload and a completed download no handle got
     * - When:
     *    - the bucket warms up, the store's open then works, and the bucket warms up again
     * - Then:
     *    - the first need finds the store out of reach, with the error the store failed with, which a list gives
     *      (D37); the second reads it, rebuilding the paused upload and keeping the download's result
     */
    @Test
    fun `a store out of reach is read again at the next need, and its records then rebuilt`() =
        engineTest(store = RecordingTransferStore(failing = { it == "open" })) { engine ->
            // Given
            val upload = savedUpload(source(), status = TransferStatus.PAUSED, created = 1)
            val download = savedDownload(File(folder.newFolder(), "video.mp4"), created = 2)
                .copy(status = TransferStatus.COMPLETED, resultETag = ETAG_1)
            engine.store.seed(upload, download)

            // When
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val first = engine.snapshot().reattach
            engine.store.failing = { false }
            engine.coordinator.warmStart()
            advanceUntilIdle()
            val second = engine.snapshot().reattach

            // Then
            first.shouldBeInstanceOf<Reattach.OutOfReach>().error.message shouldBe "The test store failed on purpose."
            second shouldBe Reattach.Done(epoch = 2, loaded = listOf(upload.id, download.id))
            val snapshot = engine.snapshot()
            snapshot.transfers shouldBe listOf(upload.id)
            snapshot.undelivered.map { it.id } shouldBe listOf(download.id)
        }

    /**
     * A store whose open failed is opened again only once 30 s have passed (§5.11), however often it is needed, and the
     * records it then reads are rebuilt.
     *
     * - Given: a store file an earlier process left holding an upload in progress, and a directory the first open
     *   can't make, which is then fixed
     * - When:
     *    - a warm start at 0 s, another at 10 s and a third at 31 s
     * - Then:
     *    - the first two find the store out of reach, with the same error, the second without opening it again; the
     *      third opens it, and the upload is rebuilt and sent
     */
    @Test
    fun `a failed open is retried only after 30 s, and the records are then rebuilt`() = runTest(timeout = 30.seconds) {
        // Given
        val directory = folder.newFolder()
        val local = source()
        val saved = savedUpload(local)
        val seeding = sqliteStore(directory)
        seeding.upsert(saved)
        seeding.close()
        val place = AtomicReference(File(folder.newFile("not-a-directory"), "amplify-s3"))
        val engine = EngineHarness(
            testScheduler,
            stores = { scope, lane -> SQLiteTransferStore(scope, { place.get() }, lane, clock, environment.logger) }
        )
        engine.running {
            engine.register(engine.context)
            engine.transport.script(PUT, putSucceeds())

            // When
            engine.coordinator.warmStart()
            runCurrent()
            val atZero = engine.snapshot().reattach
            place.set(directory)
            advanceTimeBy(10_000)
            engine.coordinator.warmStart()
            runCurrent()
            val atTen = engine.snapshot().reattach
            val sentAtTen = engine.transport.calls.size
            advanceTimeBy(21_000)
            engine.coordinator.warmStart()
            runCurrent()
            advanceUntilIdle()

            // Then
            val openFailure = atZero.shouldBeInstanceOf<Reattach.OutOfReach>().error.message
            atTen.shouldBeInstanceOf<Reattach.OutOfReach>().error.message shouldBe openFailure
            sentAtTen shouldBe 0
            engine.snapshot().reattach shouldBe Reattach.Done(epoch = 3, loaded = listOf(saved.id))
            engine.transport.puts() shouldHaveSize 1
            engine.snapshot().keptResults.getValue(saved.id).shouldBeInstanceOf<Result.Success<*>>()
        }
    }

    /**
     * A store that keeps its records in memory, for any reason, has nothing of earlier launches: reattach reads
     * nothing and rebuilds nothing, and new uploads run over it (Swift's testAMemoryOnlyStoreSkipsReattach). The
     * answer that it keeps them in memory empties the set of transfers taken in before the load, which no later one
     * joins.
     *
     * - Given: for each reason, a memory-only store that also holds an upload's record, and a client registered
     * - When:
     *    - the bucket warms up as a new upload is submitted, and another upload runs once the store has answered
     * - Then:
     *    - the store was never loaded, and reattach was refused for the reason; the saved upload sent nothing, both new
     *      ones completed, and no transfer is left taken in before the load
     */
    @Test
    fun `a memory-only store reattaches nothing, and a new upload runs over it`() = runTest(timeout = 30.seconds) {
        MemoryOnlyReason.entries.forEach { reason ->
            val engine = EngineHarness(testScheduler, RecordingTransferStore(StoreMode.MemoryOnly(reason)))
            engine.running {
                // Given
                val saved = savedUpload(source())
                engine.store.seed(saved)
                engine.register(engine.context)
                engine.transport.script(PUT, putSucceeds(), putSucceeds())

                // When
                engine.coordinator.warmStart()
                val new = engine.submitUpload(source())
                advanceUntilIdle()
                val answered = engine.snapshot()
                val later = engine.submitUpload(source(), "public/later.jpg")
                advanceUntilIdle()

                // Then
                withClue(reason) {
                    engine.store.log.count { it == "load" } shouldBe 0
                    answered.reattach shouldBe Reattach.Refused(reason)
                    val snapshot = engine.snapshot()
                    snapshot.transfers shouldBe listOf(new.id, later.id)
                    answered.takenInBeforeLoad shouldBe 0
                    snapshot.takenInBeforeLoad shouldBe 0
                    engine.transport.puts().shouldBeEmpty()
                    new.operation.result().shouldBeInstanceOf<Result.Success<*>>()
                    later.operation.result().shouldBeInstanceOf<Result.Success<*>>()
                }
            }
        }
    }

    // MARK: The triggers

    /**
     * Each need for the store loads it once and reattaches what it holds: a warm start, a persisted submit, a list and
     * a hold run; a transfer that isn't persisted loads nothing (§5.17 step 1).
     *
     * - Given: for each trigger, a store holding an upload saved in progress, and a client registered
     * - When:
     *    - the trigger comes, twice: a second hold run starts once the first has ended
     * - Then:
     *    - one load, and the saved upload rebuilt and sent; a downloadData-like submit alone loads nothing
     */
    @Test
    fun `a warm start, a persisted submit, a list or a hold run each loads the store once and reattaches it`() =
        runTest(timeout = 30.seconds) {
            val triggers = listOf<Pair<String, suspend TestScope.(EngineHarness) -> Unit>>(
                "a warm start" to { engine -> engine.coordinator.warmStart() },
                "a persisted submit" to { engine -> engine.submitUpload(source()) },
                "a list" to { engine -> engine.coordinator.listTransfers(engine.context).shouldBeSuccess() },
                "a hold run" to { engine ->
                    val fake = checkNotNull(engine.holds)
                    if (fake.work.infos(photos).none { it.state == androidx.work.WorkInfo.State.ENQUEUED }) {
                        fake.work.enqueue(photos, REPLACE, expedited = false)
                    }
                    fake.start()
                }
            )
            triggers.forEach { (name, trigger) ->
                val engine = EngineHarness(testScheduler, holds = true)
                engine.running {
                    // Given
                    engine.store.seed(savedUpload(source()))
                    engine.register(engine.context)
                    engine.transport.script(PUT, putSucceeds(), putSucceeds(), putSucceeds())

                    // When
                    trigger(engine)
                    advanceUntilIdle()
                    trigger(engine)
                    advanceUntilIdle()

                    // Then
                    withClue(name) {
                        engine.store.log.count { it == "load" } shouldBe 1
                        engine.snapshot().reattach.shouldBeInstanceOf<Reattach.Done>()
                        engine.transport.puts() shouldHaveSize 1
                    }
                }
            }
            val engine = EngineHarness(testScheduler)
            engine.running {
                engine.submit(engine.machine(startsAttempt = false))
                advanceUntilIdle()
                engine.store.log.count { it == "load" } shouldBe 0
                engine.snapshot().reattach shouldBe Reattach.Idle
            }
        }

    /**
     * A list binds its client's context, waits for the load its need starts, and then lists what reattach made of the
     * store's records, as Swift's awaits reattach; a later list is answered at once, reading the store no more, and
     * one after the coordinator stopped lists nothing, as Swift's does.
     *
     * - Given: a store holding an upload saved paused, whose load waits at a gate
     * - When:
     *    - a client lists while the load waits, the load goes through, and it lists again; then the coordinator stops,
     *      and it lists a third time
     * - Then:
     *    - the first call waited in the coordinator, then listed the upload, paused; the second listed it with the same
     *      operation; the client is bound; the store was loaded once; the third listed nothing
     */
    @Test
    fun `a list waits for the load in flight, then lists what reattach made of it`() = runTest(timeout = 10.seconds) {
        val engine = EngineHarness(testScheduler)
        val coordinator = engine.coordinator
        // Given
        engine.store.seed(savedUpload(source(), status = TransferStatus.PAUSED))
        val gate = CompletableDeferred<Unit>()
        engine.store.holding = { line -> gate.takeIf { line == "load" } }
        val client = testContext()

        // When
        val first = async { coordinator.listTransfers(client) }
        runCurrent()
        val waited = first.isCompleted
        val waiting = coordinator.snapshot().waitingLists
        gate.complete(Unit)
        val listed = first.await().shouldBeSuccess().data
        val again = coordinator.listTransfers(client).shouldBeSuccess().data
        val bound = coordinator.snapshot().boundContexts
        engine.runtime.shutdownForTests()
        val stopped = coordinator.listTransfers(client)

        // Then
        waited.shouldBeFalse()
        waiting shouldHaveSize 1
        listed.map { it.transferId } shouldBe listOf("upload-1")
        listed.single().upload().state shouldBe S3TransferState.PAUSED
        again.single().upload() shouldBeSameInstanceAs listed.single().upload()
        bound shouldContain client
        engine.store.log.count { it == "load" } shouldBe 1
        stopped.shouldBeSuccess().data.shouldBeEmpty()
        engine.checkEnd()
    }

    /**
     * A list waiting for the load in flight lists nothing once the coordinator stops: it never waits past the stop,
     * as Swift's lists nothing once its coordinator's inbox is done.
     *
     * - Given: a store holding an upload saved paused, whose load waits at a gate, and a call waiting for it
     * - When:
     *    - the coordinator stops, and the load then goes through
     * - Then:
     *    - the call lists nothing as the coordinator stops, before the load ends
     */
    @Test
    fun `a list waiting for the load lists nothing once the coordinator stops`() = runTest(timeout = 10.seconds) {
        val engine = EngineHarness(testScheduler)
        // Given
        engine.store.seed(savedUpload(source(), status = TransferStatus.PAUSED))
        val gate = CompletableDeferred<Unit>()
        engine.store.holding = { line -> gate.takeIf { line == "load" } }
        val list = async { engine.coordinator.listTransfers(engine.context) }
        runCurrent()
        val waiting = engine.snapshot().waitingLists

        // When
        val stop = launch { engine.runtime.shutdownForTests() }
        runCurrent()
        val listedAtTheStop = list.isCompleted
        gate.complete(Unit)
        stop.join()

        // Then
        waiting shouldHaveSize 1
        listedAtTheStop.shouldBeTrue()
        list.await().shouldBeSuccess().data.shouldBeEmpty()
        engine.checkEnd()
    }

    /**
     * A list is answered though applying the load's records, or its own bind, hits a defect: the pump logs it and
     * goes on, never leaving a call waiting. One that waited for the load lists what it rebuilt, as Swift's defer
     * ends its waits once the load is through; one whose own bind threw fails as the coordinator's bug, through its
     * input's defect, offering nothing, where Swift's list can't fail.
     *
     * - Given: a coordinator whose registered contexts can't be read, as a registry's bug would have it, and a store
     *   holding an upload saved in progress
     * - When:
     *    - a client lists, waiting for the load, whose bind of the rebuilt upload throws; a second client lists, and
     *      its bind of the upload throws too; then the contexts can be read, and a third client lists
     * - Then:
     *    - the first call listed the upload, and the second failed with the list's internal error, so nothing waits;
     *      two defects were logged, naming no transfer; the third call listed the upload too, its bind having given it
     *      the first call's context, with which it was sent and completed
     */
    @Test
    fun `a list is answered though applying the load or the list's own bind hits a defect`() =
        runTest(timeout = 10.seconds) {
            val engine = EngineHarness(testScheduler)
            val readable = AtomicBoolean(false)
            val coordinator = TransferCoordinator(photos, engine.environment) {
                check(readable.get()) { "The registry can't be read." }
                emptyList()
            }
            try {
                // Given
                val saved = savedUpload(source())
                engine.store.seed(saved)
                engine.transport.script(PUT, putSucceeds())
                val first = testContext()

                // When
                val atTheLoad = async { coordinator.listTransfers(first) }
                runCurrent()
                val atTheBind = async { coordinator.listTransfers(testContext()) }
                runCurrent()
                val listedAtTheLoad = atTheLoad.isCompleted
                val listedAtTheBind = atTheBind.isCompleted
                readable.set(true)
                val unbound = coordinator.snapshot()
                val third = coordinator.listTransfers(testContext()).shouldBeSuccess().data
                advanceUntilIdle()

                // Then
                listedAtTheLoad.shouldBeTrue()
                listedAtTheBind.shouldBeTrue()
                val listed = atTheLoad.await().shouldBeSuccess().data
                listed.map { it.transferId } shouldBe listOf("upload-1")
                val error = atTheBind.await().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3UnknownException>()
                error.message shouldBe "The transfers could not be listed because of an internal error."
                third.map { it.transferId } shouldBe listOf("upload-1")
                unbound.waitingLists.shouldBeEmpty()
                unbound.transferContexts[saved.id].shouldBeNull()
                engine.logger.messages.count { (_, message) ->
                    message.endsWith("hit an internal error: ${IllegalStateException::class.java.name}.")
                } shouldBe 2
                listed.single().upload().state shouldBe S3TransferState.COMPLETED
                coordinator.snapshot().untakenResults shouldBe listOf(saved.id)
                engine.transportContexts.single() shouldBeSameInstanceAs first
            } finally {
                coordinator.shutdown()
            }
            engine.runtime.shutdownForTests()
            engine.checkEnd()
        }

    /**
     * A submit's bind of the rebuilt transfers that hits a defect is only logged, as a client's bind's is: the transfer
     * the submit took in runs on, and the rebuilt one waits.
     *
     * - Given: a coordinator whose registered contexts can't be read, as a registry's bug would have it, and an upload
     *   saved in progress, rebuilt at the warm start, whose bind throws
     * - When:
     *    - a client submits a transfer, and its submit's bind of the rebuilt upload throws too
     * - Then:
     *    - the submitted transfer completed; two defects were logged, naming no transfer; the rebuilt upload waits
     */
    @Test
    fun `a submit whose bind of the rebuilt transfers hits a defect still runs its transfer`() =
        runTest(timeout = 10.seconds) {
            val engine = EngineHarness(testScheduler)
            val readable = AtomicBoolean(false)
            val coordinator = TransferCoordinator(photos, engine.environment) {
                check(readable.get()) { "The registry can't be read." }
                emptyList()
            }
            try {
                // Given
                val saved = savedUpload(source())
                engine.store.seed(saved)
                engine.transport.script(PUT, putSucceeds())
                coordinator.warmStart()
                advanceUntilIdle()

                // When
                val submitted = engine.submit(engine.machine(), coordinator = coordinator)
                advanceUntilIdle()
                // A snapshot reads the registry too.
                readable.set(true)
                val after = coordinator.snapshot()

                // Then
                submitted.handle.state shouldBe S3TransferState.COMPLETED
                engine.logger.messages.count { (_, message) ->
                    message.endsWith("hit an internal error: ${IllegalStateException::class.java.name}.")
                } shouldBe 2
                after.transferContexts[saved.id].shouldBeNull()
                engine.transport.puts(key = "public/test.txt") shouldHaveSize 1
            } finally {
                coordinator.shutdown()
            }
            engine.runtime.shutdownForTests()
            engine.checkEnd()
        }

    /**
     * A held resume's bind that hits a defect is only logged, as a client's bind's is: the rebuilt transfer isn't
     * failed, its resume waits, and the next bind sends it.
     *
     * - Given: an upload saved paused, loaded on a coordinator with no client, whose registered contexts then can't be
     *   read, as a registry's bug would have it
     * - When:
     *    - it is resumed, and the resume's bind throws; then the contexts can be read, and a client lists
     * - Then:
     *    - one defect was logged, naming no transfer; the upload was neither failed nor bound, and wrote nothing; the
     *      list's bind gave it the client's context, its held resume restarted it, and it completed with that context
     */
    @Test
    fun `a held resume whose bind hits a defect fails no transfer, and waits for the next bind`() =
        runTest(timeout = 10.seconds) {
            val engine = EngineHarness(testScheduler)
            val readable = AtomicBoolean(true)
            val coordinator = TransferCoordinator(photos, engine.environment) {
                check(readable.get()) { "The registry can't be read." }
                emptyList()
            }
            try {
                // Given
                val saved = savedUpload(source(), status = TransferStatus.PAUSED)
                engine.store.seed(saved)
                engine.transport.script(PUT, putSucceeds())
                coordinator.warmStart()
                advanceUntilIdle()
                readable.set(false)

                // When
                coordinator.control.send(saved.id, TransferCommand.RESUME)
                advanceUntilIdle()
                val writesAfterTheDefect = engine.store.writes
                readable.set(true)
                val held = coordinator.snapshot()
                val client = testContext()
                coordinator.listTransfers(client).shouldBeSuccess().data.map { it.transferId } shouldBe
                    listOf(saved.id.value)
                advanceUntilIdle()

                // Then
                engine.logger.messages.count { (_, message) ->
                    message.endsWith("hit an internal error: ${IllegalStateException::class.java.name}.")
                } shouldBe 1
                writesAfterTheDefect.shouldBeEmpty()
                held.transfers shouldBe listOf(saved.id)
                held.transferContexts[saved.id].shouldBeNull()
                held.keptResults.keys.shouldBeEmpty()
                engine.store.writes shouldBe listOf("upsert upload-1 4 waiting", "upsert upload-1 5 completed")
                engine.transportContexts.single() shouldBeSameInstanceAs client
            } finally {
                coordinator.shutdown()
            }
            engine.runtime.shutdownForTests()
            engine.checkEnd()
        }

    /**
     * An uploadData staging that waits for the store's load goes on though applying the load's records hits a defect,
     * as a list's wait ends then (G9): the pump logs the defect, and the load's answer still reaches the staging.
     *
     * - Given: a coordinator whose registered contexts can't be read, as a registry's bug would have it, a store
     *   holding an upload saved in progress, and a persisted transfer whose staging waits for the load
     * - When:
     *    - the store loads, and the bind of the rebuilt upload throws
     * - Then:
     *    - one defect was logged, naming no transfer, and the bytes were staged in the transfer's own file, which its
     *      machine heard of
     */
    @Test
    fun `a staging waiting for the load goes on though applying the load hits a defect`() =
        runTest(timeout = 10.seconds) {
            val engine = EngineHarness(testScheduler, directory = folder.newFolder())
            val coordinator = TransferCoordinator(photos, engine.environment) { error("The registry can't be read.") }
            try {
                // Given
                engine.store.seed(savedUpload(source()))
                val id = TransferId.random()
                val machine = ScriptedMachine(id, stages = true) { event ->
                    when (event) {
                        TransferEvent.Start -> listOf(
                            TransferAction.Persist(uploadRecord(id, TransferStatus.WAITING), WriteReason.KEY_RESOLVED),
                            TransferAction.Stage(StagingSource.Bytes(ByteArray(4)))
                        )
                        else -> emptyList()
                    }
                }

                // When
                engine.submit(machine, id, persisted = true, coordinator = coordinator)
                advanceUntilIdle()

                // Then
                engine.logger.messages.count { (_, message) ->
                    message.endsWith("hit an internal error: ${IllegalStateException::class.java.name}.")
                } shouldBe 1
                val staged = machine.events.filterIsInstance<TransferEvent.Staged>().single()
                staged.file shouldBe File(engine.stagingDirectory(), id.stagedFileName())
                staged.file.length() shouldBe 4
            } finally {
                coordinator.shutdown()
            }
            engine.runtime.shutdownForTests()
            engine.checkEnd()
        }

    /**
     * A list binds its client's context, which binds the transfers rebuilt from the store that still wait for one, as
     * a client that lists counts as bound (§5.10), and then lists them.
     *
     * - Given: an upload saved in progress, loaded with no client of its bucket, so it waits
     * - When:
     *    - a client lists
     * - Then:
     *    - the call lists the upload, which takes that client's context, restarts and is sent, and its PutObject goes
     *      with that context
     */
    @Test
    fun `a list binds the rebuilt transfers waiting for a context`() = engineTest { engine ->
        // Given
        val saved = savedUpload(source())
        engine.store.seed(saved)
        engine.transport.script(PUT, putSucceeds())
        engine.coordinator.warmStart()
        advanceUntilIdle()
        val waiting = engine.snapshot().transferContexts[saved.id]

        // When
        val client = testContext()
        val listed = engine.coordinator.listTransfers(client).shouldBeSuccess().data
        advanceUntilIdle()

        // Then
        waiting.shouldBeNull()
        listed.map { it.transferId } shouldBe listOf("upload-1")
        engine.snapshot().transferContexts[saved.id].shouldBeNull()
        engine.store.writes shouldBe listOf("upsert upload-1 4 waiting", "upsert upload-1 5 completed")
        engine.transportContexts.single() shouldBeSameInstanceAs client
    }

    // MARK: The hold (§5.9)

    /**
     * A rebuilt transfer counts for the hold from its first step, and, not being a submit, neither waits for
     * WorkManager's probe nor is refused when WorkManager can't be had, as a persisted submit is (D53); the hold's
     * query finds it can't be had, which fails nothing, then or 30 s later, when PR 20's gate follow-up asks once more,
     * and only once.
     *
     * - Given: WorkManager that can't be had, an upload saved in progress, a client registered, and a PutObject that
     *   waits
     * - When:
     *    - the bucket warms up, 30 s pass, then 60 s more, and the PutObject then succeeds
     * - Then:
     *    - the warm start probed WorkManager; the upload was rebuilt, counted runnable and sent, and the hold asked
     *      once; at 30 s it had asked twice, and at 90 s still twice; the upload was sent once, and it completed
     */
    @Test
    fun `a rebuilt transfer counts for the hold and runs though WorkManager can't be had`() =
        engineTest(holds = true) { engine ->
            // Given
            val fake: FakeHoldScheduler = checkNotNull(engine.holds)
            fake.unavailable = IllegalStateException("WorkManager is not initialized")
            val saved = savedUpload(source())
            engine.store.seed(saved)
            engine.register(engine.context)
            val put = CompletableDeferred<Unit>()
            engine.transport.script(PUT, waitsFor(put, putSucceeds()))

            // When
            engine.coordinator.warmStart()
            runCurrent()
            val runnable = engine.snapshot().holdRunnable
            val sent = engine.transport.puts().size
            val queried = fake.queries.size
            advanceTimeBy(30_001)
            runCurrent()
            val queriedAt30 = fake.queries.size
            advanceTimeBy(60_000)
            runCurrent()
            val queriedAt90 = fake.queries.size
            put.complete(Unit)
            runCurrent()

            // Then
            fake.probes.get() shouldBe 1
            runnable shouldBe 1
            sent shouldBe 1
            queried shouldBe 1
            queriedAt30 shouldBe 2
            queriedAt90 shouldBe 2
            engine.transport.puts() shouldHaveSize 1
            engine.snapshot().keptResults.getValue(saved.id).shouldBeInstanceOf<Result.Success<*>>()
        }

    /**
     * A hold run in a process with no client loads the store and keeps its rebuilt transfer, which waits for a
     * client's context, runnable for the run's 10 s bind wait, so the run holds; once a client registers within it, the
     * transfer runs, and the run ends idle once nothing is runnable for 5 s. TransferBindWaitTest has the wait's end.
     *
     * - Given: hold work an earlier process left, a store holding an upload saved in progress, and no client
     * - When:
     *    - WorkManager starts the run, 5 s pass, and a client registers
     * - Then:
     *    - the run attached and holds, the upload waiting with no context; then the upload is sent and completes, and
     *      the work SUCCEEDED
     */
    @Test
    fun `a hold run with no client keeps its rebuilt transfer until a client binds it`() =
        engineTest(holds = true) { engine ->
            // Given
            val fake: FakeHoldScheduler = checkNotNull(engine.holds)
            fake.work.enqueue(photos, REPLACE, expedited = false)
            val saved = savedUpload(source())
            engine.store.seed(saved)
            engine.transport.script(PUT, putSucceeds())

            // When
            fake.start()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            val holding = engine.snapshot()
            engine.register(engine.context)
            advanceUntilIdle()

            // Then
            holding.hold.runs shouldHaveSize 1
            holding.transferContexts[saved.id].shouldBeNull()
            engine.transport.puts() shouldHaveSize 1
            engine.snapshot().keptResults.getValue(saved.id).shouldBeInstanceOf<Result.Success<*>>()
            fake.work.infos(photos).map { it.state } shouldBe listOf(SUCCEEDED)
        }

    /**
     * A bound client's list binds nothing new, so it leaves the app's cancel of the hold work standing, unless the load
     * it needs then rebuilds a saved transfer that can run once bound: that transfer's bind is a runnable transition,
     * which ends the cancel; a paused one's isn't.
     *
     * - Given: a store whose open fails, holding an upload saved in progress, and a persisted transfer of the client,
     *   whose hold run the app's cancelAllWork stopped
     * - When:
     *    - the client lists, the store's open then works, and the client lists again
     * - Then:
     *    - the first list fails, the store out of reach, and the cancel stands; the second's load rebuilds the upload,
     *      which the list has and which takes the client's context, and the cancel ends: a REPLACE enqueued the work
     *      again
     */
    @Test
    fun `a bound client's list whose load binds a runnable rebuilt transfer ends the app's cancel of the hold work`() =
        engineTest(store = RecordingTransferStore(failing = { it == "open" }), holds = true) { engine ->
            // Given
            val fake: FakeHoldScheduler = checkNotNull(engine.holds)
            val saved = savedUpload(source())
            engine.store.seed(saved)
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val waiting = engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
            runCurrent()
            fake.start()
            runCurrent()
            fake.cancelByApp()
            runCurrent()
            engine.snapshot().hold.mode shouldBe HoldControl.Mode.CANCELLED_BY_APP
            val enqueues = fake.enqueues.size

            // When
            val first = engine.coordinator.listTransfers(engine.context)
            runCurrent()
            val standing = engine.snapshot()
            val enqueuedThen = fake.enqueues.size
            engine.store.failing = { false }
            val second = engine.coordinator.listTransfers(engine.context)
            runCurrent()

            // Then
            first.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>()
            standing.reattach.shouldBeInstanceOf<Reattach.OutOfReach>()
            standing.hold.mode shouldBe HoldControl.Mode.CANCELLED_BY_APP
            standing.transfers shouldBe listOf(waiting.id)
            enqueuedThen shouldBe enqueues
            second.shouldBeSuccess().data.map { it.transferId } shouldContain saved.id.value
            val snapshot = engine.snapshot()
            snapshot.reattach.shouldBeInstanceOf<Reattach.Done>().loaded shouldContain saved.id
            snapshot.transferContexts[saved.id] shouldBeSameInstanceAs engine.context
            snapshot.hold.mode shouldBe HoldControl.Mode.REQUESTED
            fake.enqueues shouldHaveSize enqueues + 1
            fake.enqueues.last().policy shouldBe REPLACE
        }

    /**
     * A bound client's list whose load binds only paused rebuilt transfers leaves the app's cancel of the hold work
     * standing: a paused transfer can't run once bound, so its bind is no runnable transition (D53). The paused upload
     * takes no context at all until its resume, and the paused multipart upload takes one for its ListParts, which runs
     * paused, as Swift's link sends it.
     *
     * - Given: a store whose open fails, holding an upload and a multipart upload saved paused, the second's ListParts
     *   finding no part, and a persisted transfer of the client, whose hold run the app's cancelAllWork stopped
     * - When:
     *    - the client lists, the store's open then works, and the client lists again
     * - Then:
     *    - the second list's load rebuilds both: the upload has no context, and the multipart upload the client's,
     *      with which its ListParts alone was sent; the cancel stands, and nothing was enqueued
     */
    @Test
    fun `a bound client's list whose load binds only paused rebuilt transfers leaves the app's cancel standing`() =
        engineTest(store = RecordingTransferStore(failing = { it == "open" }), holds = true) { engine ->
            // Given
            val fake: FakeHoldScheduler = checkNotNull(engine.holds)
            val paused = savedUpload(source(), status = TransferStatus.PAUSED, created = 1)
            val video = sparseFile(folder.root, "video.mov", 2 * PartPlan.MINIMUM_PART_SIZE + 100)
            val multipart = savedMultipartUpload(video, id = "upload-2", status = TransferStatus.PAUSED, created = 2)
            engine.store.seed(paused, multipart)
            engine.transport.script(LIST_PARTS, returning(PartsPage(emptyList(), null)))
            engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
            runCurrent()
            fake.start()
            runCurrent()
            fake.cancelByApp()
            runCurrent()
            engine.snapshot().hold.mode shouldBe HoldControl.Mode.CANCELLED_BY_APP
            val enqueues = fake.enqueues.size

            // When
            val first = engine.coordinator.listTransfers(engine.context)
            runCurrent()
            engine.store.failing = { false }
            val second = engine.coordinator.listTransfers(engine.context)
            runCurrent()

            // Then
            first.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3TransferException>()
            val listed = second.shouldBeSuccess().data.map { it.transferId }
            listed shouldContain paused.id.value
            listed shouldContain multipart.id.value
            val snapshot = engine.snapshot()
            val loaded = snapshot.reattach.shouldBeInstanceOf<Reattach.Done>().loaded
            loaded shouldContain paused.id
            loaded shouldContain multipart.id
            snapshot.transferContexts[paused.id].shouldBeNull()
            snapshot.transferContexts[multipart.id] shouldBeSameInstanceAs engine.context
            engine.transport.calls.map { it.operation } shouldBe listOf(LIST_PARTS)
            snapshot.hold.mode shouldBe HoldControl.Mode.CANCELLED_BY_APP
            fake.enqueues shouldHaveSize enqueues
        }

    /**
     * A bind of a rebuilt transfer that can run is a runnable transition though an abort it then starts hits a
     * defect: the transition comes before the aborts, and an abort's defect is only logged.
     *
     * - Given: an upload saved paused and a multipart upload saved in progress as `mpu-2`, loaded with no client; the
     *   multipart upload cancelled, so its abort waits for a context; a persisted transfer of a client, whose submit's
     *   bind starts that abort with a transport that can't be made, as an engine's bug would have it, so it still
     *   waits; and the app's cancelAllWork stopping the hold run
     * - When:
     *    - the paused upload is resumed, which binds it to the client's context, and the abort's start throws again
     * - Then:
     *    - the upload has the client's context; the app's cancel of the hold work ended, a REPLACE enqueueing the work
     *      again; the abort of `mpu-2` still waits; two defects were logged, naming no transfer
     */
    @Test
    fun `a bind's runnable transition outlives a defect in an abort it then starts`() = runTest(timeout = 10.seconds) {
        val failNext = AtomicBoolean(false)
        val engine = EngineHarness(testScheduler, holds = true, transports = {
            check(!failNext.getAndSet(false)) { "No transport." }
            transport
        })
        engine.running {
            // Given
            val fake: FakeHoldScheduler = checkNotNull(engine.holds)
            val paused = savedUpload(source(), status = TransferStatus.PAUSED, created = 1)
            val video = sparseFile(folder.root, "video.mov", 2 * PartPlan.MINIMUM_PART_SIZE + 100)
            val multipart = savedMultipartUpload(video, id = "upload-2", uploadId = "mpu-2", created = 2)
            engine.store.seed(paused, multipart)
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            engine.coordinator.warmStart()
            runCurrent()
            engine.command(multipart.id, TransferCommand.CANCEL)
            runCurrent()
            failNext.set(true)
            engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
            runCurrent()
            fake.start()
            runCurrent()
            fake.cancelByApp()
            runCurrent()
            val cancelled = engine.snapshot().hold.mode
            val enqueues = fake.enqueues.size

            // When
            failNext.set(true)
            engine.command(paused.id, TransferCommand.RESUME)
            runCurrent()

            // Then
            cancelled shouldBe HoldControl.Mode.CANCELLED_BY_APP
            val after = engine.snapshot()
            after.transferContexts[paused.id] shouldBeSameInstanceAs engine.context
            after.hold.mode shouldBe HoldControl.Mode.REQUESTED
            fake.enqueues shouldHaveSize enqueues + 1
            fake.enqueues.last().policy shouldBe REPLACE
            after.abortsAwaitingContext shouldBe listOf("mpu-2")
            engine.logger.messages.count { (_, message) ->
                message.endsWith("hit an internal error: ${IllegalStateException::class.java.name}.")
            } shouldBe 2
        }
    }

    private companion object {
        const val KEY = SAVED_UPLOAD_KEY
        const val VIDEO_KEY = SAVED_DOWNLOAD_KEY
        val BYTES = SAVED_OBJECT
    }
}

// What a test does to an engine on its scheduler: brings a transfer to a stage, or ends what it waits for there.
private typealias EngineStep = suspend TestScope.(EngineHarness) -> Unit
