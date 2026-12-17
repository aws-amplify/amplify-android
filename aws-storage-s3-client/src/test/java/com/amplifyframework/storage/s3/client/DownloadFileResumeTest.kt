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
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.PAUSED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.perform
import com.amplifyframework.storage.s3.client.internal.machines.DownloadDestination
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.GetOutcome
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.internal.work.HoldRun
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.ETAG_2
import com.amplifyframework.storage.s3.client.support.FakeTransport
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.droppedConnection
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.gets
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.resubmitDownload
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.servesCut
import com.amplifyframework.storage.s3.client.support.servesHeld
import com.amplifyframework.storage.s3.client.support.socketTimeout
import com.amplifyframework.storage.s3.client.support.submitDownload
import com.amplifyframework.storage.s3.client.support.submitDownloadFile
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * downloadFile's partial file through pauses, resumes, restarts and its end, on a fake transport, virtual time and a
 * temporary directory (§5.11, §5.13, §5.15): its records as written, a resume from its checkpoint with If-Match, a
 * 412 that cuts the partial, a resume with no pin, a partial deleted while paused, a checkpoint every 8 MiB, a cancel
 * saved at once, and a cancel or failure that deletes the partial only once nothing writes it, a pause or cancel while
 * it is moved, a first GetObject that waits for the first record, and a stop of the hold run that checkpoints a running
 * download (§5.9), one a 2 s block cut short included (§5.8). Every GetObject records whether every earlier one had
 * ended as it started (G10).
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
class DownloadFileResumeTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    // Whether each GetObject, as it started, found every earlier one ended (G10), in call order.
    private val alone = CopyOnWriteArrayList<Boolean>()

    // Scripts each answer for the next GetObjects, each checking that it runs alone.
    private fun FakeTransport.gets(vararg answers: Answer) = script(
        GET,
        *answers.map { answer ->
            val checked: Answer = {
                alone += calls.takeWhile { it !== this }.all { it.ended }
                answer()
            }
            checked
        }.toTypedArray()
    )

    private val mib = 1024 * 1024

    @Test
    fun `its record is saved at its key, pause, checkpoint, resume and move, then completed, and deleted once taken`() =
        engineTest { engine ->
            // Given: a download of a 1,000-byte object whose first attempt holds after 400 bytes
            val local = File(folder.newFolder(), "video.mp4")
            val bytes = objectBytes(1_000)
            engine.transport.gets(
                servesHeld(wholeObject(1_000), bytes, before = 400),
                serves(partialObject(400, 999, 1_000), bytes.copyOfRange(400, 1_000))
            )
            val download = engine.submitDownloadFile(local)
            advanceUntilIdle()

            // When: it is paused, then resumed, and its result taken
            download.operation.pause()
            advanceUntilIdle()
            download.operation.resume()
            download.operation.result().shouldBeSuccess()
            advanceUntilIdle()

            // Then: the store was opened and loaded, then the records went in order: waiting once the key was known,
            // paused at once, paused again with the 400 bytes its checkpoint made durable, waiting at the resume,
            // moving, completed, then deleted once the result was taken (D35); every record is the file download's
            val id = download.id.value
            engine.store.log.take(2) shouldBe listOf("open", "load")
            engine.store.writes shouldBe listOf(
                "upsert $id 1 waiting",
                "upsert $id 2 paused",
                "upsert $id 3 paused",
                "upsert $id 4 waiting",
                "upsert $id 5 moving",
                "upsert $id 6 completed",
                "delete $id"
            )
            val records = engine.store.upserted
            records.map { it.bytesTransferred } shouldBe listOf(0L, 0L, 400L, 400L, 1_000L, 1_000L)
            records.map { it.pinnedETag } shouldBe listOf(null, ETAG_1, ETAG_1, ETAG_1, ETAG_1, ETAG_1)
            records.forEach { record ->
                record.kind shouldBe TransferKind.DOWNLOAD_FILE
                record.key shouldBe "public/video.mp4"
                record.localPath shouldBe local
                record.partialName shouldBe download.partial.name
            }
            local.readBytes().contentEquals(bytes).shouldBeTrue()
        }

    @Test
    fun `a paused download resumes from its checkpoint with If-Match, its stopped attempt's stray chunk cut`() =
        engineTest { engine ->
            // Given: a download whose first attempt, once stopped, writes one more chunk of 64 bytes before it ends,
            // and whose second records the partial's length as it is sent
            val directory = folder.newFolder()
            val local = File(directory, "video.mp4")
            val bytes = objectBytes(1_000)
            lateinit var partial: File
            val lengthAtResume = CompletableDeferred<Long>()
            val rest = serves(partialObject(400, 999, 1_000), bytes.copyOfRange(400, 1_000))
            engine.transport.gets(
                servesHeld(wholeObject(1_000), bytes, before = 400, stray = 64),
                {
                    lengthAtResume.complete(partial.length())
                    rest()
                }
            )
            val download = engine.submitDownloadFile(local)
            partial = download.partial
            advanceUntilIdle()

            // When: it is paused, and resumed once it has reported and checkpointed
            download.operation.pause()
            advanceUntilIdle()
            val partialWhilePaused = download.partial.length()
            val paused = download.handle.snapshot
            download.operation.resume()
            download.operation.result().shouldBeSuccess()

            // Then: paused at the 400 bytes counted, the stray chunk in the partial past them; the resume asked for the
            // rest after 400 with If-Match, alone, from a partial cut to 400 first (G10); the file is the object, whole
            partialWhilePaused shouldBe 464
            paused.transferredBytes shouldBe 400
            lengthAtResume.await() shouldBe 400
            engine.transport.gets.map { it.range to it.ifMatch } shouldBe
                listOf(null to null, S3ByteRange.From(400) to ETAG_1)
            alone shouldBe listOf(true, true)
            local.readBytes().contentEquals(bytes).shouldBeTrue()
            directory.list().orEmpty().toList() shouldBe listOf("video.mp4")
        }

    @Test
    fun `a 412 restart cuts the partial, so the file is the new version only, never spliced`() = engineTest { engine ->
        // Given: a download paused after 800 bytes of a 1,000-byte object, which is replaced by a 500-byte one
        val local = File(folder.newFolder(), "video.mp4")
        val first = objectBytes(1_000, seed = 1)
        val second = objectBytes(500, seed = 2)
        engine.transport.gets(
            servesHeld(wholeObject(1_000), first, before = 800),
            throwing(s3Failure(412, "PreconditionFailed")),
            serves(wholeObject(500, eTag = ETAG_2), second)
        )
        val download = engine.submitDownloadFile(local)
        advanceUntilIdle()
        download.operation.pause()
        advanceUntilIdle()

        // When: it is resumed, and its If-Match gets S3's 412
        download.operation.resume()
        val result = download.operation.result().shouldBeSuccess().data

        // Then: the restart asked for the whole object with no If-Match, its partial cut to 0 first, so the file holds
        // the 500 new bytes and none of the old 800; the item is the new version's
        engine.transport.gets.map { it.range to it.ifMatch } shouldBe
            listOf(null to null, S3ByteRange.From(800) to ETAG_1, null to null)
        alone shouldBe listOf(true, true, true)
        local.length() shouldBe 500
        local.readBytes().contentEquals(second).shouldBeTrue()
        result.item.eTag shouldBe ETAG_2
        engine.store.upserted.single { it.restarted && it.bytesTransferred == 0L && it.pinnedETag == null }
    }

    @Test
    fun `a download with no ETag to pin asks for the whole object again at its resume, and saves no checkpoint`() =
        engineTest { engine ->
            // Given: a download whose responses have no ETag, as an endpoint other than S3 may send, paused at 400
            val local = File(folder.newFolder(), "video.mp4")
            val bytes = objectBytes(1_000)
            engine.transport.gets(
                servesHeld(wholeObject(1_000, eTag = null), bytes, before = 400),
                serves(wholeObject(1_000, eTag = null), bytes)
            )
            val download = engine.submitDownloadFile(local)
            advanceUntilIdle()
            download.operation.pause()
            advanceUntilIdle()

            // When
            download.operation.resume()
            download.operation.result().shouldBeSuccess()

            // Then: nothing kept can be checked against a version, so the resume asked for all of it with no If-Match
            // (§5.15), and no record ever named bytes the partial held
            engine.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(null to null, null to null)
            engine.store.upserted.map { it.bytesTransferred }.dropLast(2).all { it == 0L }.shouldBeTrue()
            local.readBytes().contentEquals(bytes).shouldBeTrue()
        }

    @Test
    fun `a partial deleted while paused makes the resume ask from the first byte again, still pinned`() =
        engineTest { engine ->
            // Given: a download paused at 400 bytes, checkpointed, whose partial a cache cleaner then deletes
            val local = File(folder.newFolder(), "video.mp4")
            val bytes = objectBytes(1_000)
            engine.transport.gets(
                servesHeld(wholeObject(1_000), bytes, before = 400),
                serves(wholeObject(1_000), bytes)
            )
            val download = engine.submitDownloadFile(local)
            advanceUntilIdle()
            download.operation.pause()
            advanceUntilIdle()
            download.partial.delete().shouldBeTrue()

            // When
            download.operation.resume()
            download.operation.result().shouldBeSuccess()

            // Then: the resumed attempt found nothing kept and sent nothing; the next asked for the whole object with
            // If-Match on the pin, so no hole was ever written before the body (§5.15); the file is the object
            engine.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(null to null, null to ETAG_1)
            local.readBytes().contentEquals(bytes).shouldBeTrue()
        }

    @Test
    fun `a large download saves a checkpoint every 8 MiB, each once its checkpoint effect has reported`(): TestResult {
        // The store's writes as each checkpoint effect ends, by the bytes it made durable.
        val writesAtCheckpoint = CopyOnWriteArrayList<Pair<Long, Int>>()
        lateinit var store: RecordingTransferStore
        return engineTest(
            runEffect = { request ->
                val outcome = perform(request)
                if (request is EffectRequest.Checkpoint) writesAtCheckpoint += request.bytes to store.writes.size
                outcome
            }
        ) { engine ->
            // Given: a 20 MiB object whose body comes 1 MiB at a time
            store = engine.store
            val local = File(folder.newFolder(), "video.mp4")
            val bytes = objectBytes(20 * mib)
            engine.transport.gets(servesInSteps(wholeObject(bytes.size.toLong()), bytes, step = mib))
            val download = engine.submitDownloadFile(local)

            // When
            download.operation.result().shouldBeSuccess()

            // Then: checkpoints of 8 and 16 MiB, in progress, between the first record and the move, each saved only
            // after its effect, the fsync, had ended; then the move's fsync of all 20 MiB, before the moving record
            val id = download.id.value
            engine.store.writes shouldBe listOf(
                "upsert $id 1 waiting",
                "upsert $id 2 in_progress",
                "upsert $id 3 in_progress",
                "upsert $id 4 moving",
                "upsert $id 5 completed"
            )
            engine.store.upserted.map { it.bytesTransferred } shouldBe
                listOf(0L, 8L * mib, 16L * mib, 20L * mib, 20L * mib)
            writesAtCheckpoint shouldBe listOf(8L * mib to 1, 16L * mib to 2, 20L * mib to 3)
            local.readBytes().contentEquals(bytes).shouldBeTrue()
        }
    }

    @Test
    fun `a cancel saves the cancelled record at once, and deletes the partial only once the stopped attempt ended`():
        TestResult {
        // Whether the stopped GetObject had ended when the partial's delete ran.
        val endedAtDelete = CompletableDeferred<Boolean>()
        lateinit var transport: FakeTransport
        return engineTest(
            runEffect = { request ->
                if (request is EffectRequest.DeleteFile) endedAtDelete.complete(transport.calls.single().ended)
                perform(request)
            }
        ) { engine ->
            // Given: a running download with 400 bytes in its partial, its GetObject held
            transport = engine.transport
            val directory = folder.newFolder()
            val local = File(directory, "video.mp4")
            engine.transport.gets(servesHeld(wholeObject(1_000), objectBytes(1_000), before = 400))
            val download = engine.submitDownloadFile(local)
            advanceUntilIdle()
            val partialBefore = download.partial.exists()

            // When
            download.operation.cancel()
            val error = download.operation.result().shouldBeFailure().error

            // Then: the cancelled record is the last write, the only one after the first; the GetObject was cancelled
            // and had ended when the partial's delete ran (§5.13); no file is left
            partialBefore.shouldBeTrue()
            error.shouldBeInstanceOf<AmplifyS3CancelledException>().message shouldBe "The download was cancelled."
            engine.transport.calls.single().cancelled.shouldBeTrue()
            endedAtDelete.await().shouldBeTrue()
            directory.list().orEmpty().toList().shouldBeEmpty()
            engine.store.writes shouldBe listOf(
                "upsert ${download.id.value} 1 waiting",
                "upsert ${download.id.value} 2 cancelled"
            )
            download.handle.state shouldBe CANCELLED
        }
    }

    @Test
    fun `a cancel of a paused download deletes the bytes its pause kept, its cancelled record saved first`() =
        engineTest { engine ->
            // Given: a download paused at 400 bytes, their checkpoint saved
            val directory = folder.newFolder()
            val local = File(directory, "video.mp4")
            engine.transport.gets(servesHeld(wholeObject(1_000), objectBytes(1_000), before = 400))
            val download = engine.submitDownloadFile(local)
            advanceUntilIdle()
            download.operation.pause()
            advanceUntilIdle()
            val partialWhilePaused = download.partial.length()

            // When
            download.operation.cancel()
            val error = download.operation.result().shouldBeFailure().error
            advanceUntilIdle()

            // Then: the cancelled record follows the paused ones, saved before the partial's delete, as Swift saves it;
            // the partial is gone, and the cancelled result's record stays until it is taken (D35)
            partialWhilePaused shouldBe 400
            error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            val id = download.id.value
            engine.store.writes shouldBe listOf(
                "upsert $id 1 waiting",
                "upsert $id 2 paused",
                "upsert $id 3 paused",
                "upsert $id 4 cancelled",
                "delete $id"
            )
            engine.store.upserted.last().bytesTransferred shouldBe 400
            download.partial.exists().shouldBeFalse()
            directory.list().orEmpty().toList().shouldBeEmpty()
            download.handle.state shouldBe CANCELLED
        }

    @Test
    fun `a download's first GetObject waits for its first record's write, so no partial exists that no record names`() =
        engineTest { engine ->
            // Given: a store whose open and load wait at a gate, as a first open or a busy writer does
            val gate = CompletableDeferred<Unit>()
            engine.store.holding = { line -> gate.takeIf { line == "open" } }
            val directory = folder.newFolder()
            val local = File(directory, "video.mp4")
            val bytes = objectBytes(1_000)
            engine.transport.gets(serves(wholeObject(1_000), bytes))
            val download = engine.submitDownloadFile(local)

            // When: everything else runs while the store waits; then it goes on
            advanceUntilIdle()
            val callsWhileWaiting = engine.transport.calls.size
            val namesWhileWaiting = directory.list().orEmpty().toList()
            val checkedWhileWaiting = engine.files.checked.toList()
            gate.complete(Unit)
            download.operation.result().shouldBeSuccess()

            // Then: the local file was checked meanwhile, but nothing was sent and no partial made until the first
            // record was saved (§5.22); then the download ran as usual
            checkedWhileWaiting shouldBe listOf(local)
            callsWhileWaiting shouldBe 0
            namesWhileWaiting.shouldBeEmpty()
            engine.store.writes.first() shouldBe "upsert ${download.id.value} 1 waiting"
            local.readBytes().contentEquals(bytes).shouldBeTrue()
        }

    @Test
    fun `a failure after a retry deletes the partial, then saves the failed record`() = engineTest { engine ->
        // Given: a download whose connection drops after 400 bytes, and whose retry finds the object gone
        val directory = folder.newFolder()
        val local = File(directory, "video.mp4")
        val bytes = objectBytes(1_000)
        engine.transport.gets(
            servesCut(wholeObject(1_000), bytes, before = 400, failure = droppedConnection()),
            throwing(s3Failure(404, "NoSuchKey"))
        )
        val download = engine.submitDownloadFile(local)

        // When
        val error = download.operation.result().shouldBeFailure().error

        // Then: the retry asked for the rest with If-Match (MC 19); its 404 failed the download, whose partial went
        // before its failed record; nothing is left in the directory
        engine.transport.gets.map { it.range to it.ifMatch } shouldBe
            listOf(null to null, S3ByteRange.From(400) to ETAG_1)
        error.shouldBeInstanceOf<AmplifyS3NotFoundException>()
        directory.list().orEmpty().toList().shouldBeEmpty()
        engine.store.writes.last() shouldBe "upsert ${download.id.value} 2 failed"
    }

    @Test
    fun `a pause while the file is moved does nothing, and a cancel then lets the rename decide`(): TestResult {
        val moving = CompletableDeferred<Unit>()
        return engineTest(
            runEffect = { request ->
                // Every rename waits until the test lets it go.
                if (request is EffectRequest.Move) moving.await()
                perform(request)
            }
        ) { engine ->
            // Given: two downloads of 100 bytes whose renames wait
            val directory = folder.newFolder()
            val renamed = File(directory, "renamed.bin")
            val refused = File(directory, "refused.bin")
            val bytes = objectBytes(100)
            engine.transport.gets(serves(wholeObject(100), bytes), serves(wholeObject(100), bytes))
            val succeeds = engine.submitDownloadFile(renamed)
            val fails = engine.submitDownloadFile(refused)
            advanceUntilIdle()
            val statesWhileMoving = listOf(succeeds, fails).map { it.handle.state }

            // When: both are paused, then cancelled; a directory is made at the second's local file; the renames go
            listOf(succeeds, fails).forEach { it.operation.pause() }
            advanceUntilIdle()
            val statesAfterPause = listOf(succeeds, fails).map { it.handle.state }
            listOf(succeeds, fails).forEach { it.operation.cancel() }
            advanceUntilIdle()
            val finishedBeforeTheRename = listOf(succeeds, fails).map { it.handle.state.isTerminal() }
            refused.mkdir()
            moving.complete(Unit)
            val results = listOf(succeeds, fails).map { it.operation.result() }

            // Then: the pause did nothing and the cancel waited (T7); the rename that worked completed its download,
            // and the one the directory refused ended cancelled, its partial deleted, the directory left
            statesWhileMoving shouldBe listOf(IN_PROGRESS, IN_PROGRESS)
            statesAfterPause shouldBe listOf(IN_PROGRESS, IN_PROGRESS)
            finishedBeforeTheRename shouldBe listOf(false, false)
            results[0].shouldBeSuccess()
            renamed.readBytes().contentEquals(bytes).shouldBeTrue()
            succeeds.handle.state shouldBe COMPLETED
            results[1].shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3CancelledException>()
            fails.handle.state shouldBe CANCELLED
            fails.partial.exists().shouldBeFalse()
            refused.isDirectory.shouldBeTrue()
            directory.list().orEmpty().sorted() shouldBe listOf("refused.bin", "renamed.bin")
        }
    }

    @Test
    fun `a stop of a hold run attached here saves a running download's bytes at once, however few, and it runs on`():
        TestResult {
        // The bytes each checkpoint effect was asked to make durable, in order.
        val checkpoints = CopyOnWriteArrayList<Long>()
        return engineTest(
            holds = true,
            runEffect = { request ->
                if (request is EffectRequest.Checkpoint) checkpoints += request.bytes
                perform(request)
            }
        ) { engine ->
            // Given: a download whose GetObject holds after 400 of 1,000 bytes, and a hold run attached for it
            val local = File(folder.newFolder(), "video.mp4")
            val bytes = objectBytes(1_000)
            val gate = CompletableDeferred<Unit>()
            engine.transport.gets(servesHeld(wholeObject(1_000), bytes, before = 400, gate = gate))
            val download = engine.submitDownloadFile(local)
            runCurrent()
            val fake = checkNotNull(engine.holds)
            fake.start()
            runCurrent()

            // When: a run never attached here detaches, stopped; the attached run ends retrying, not stopped, as a
            // cancel of its outcome makes it; a bind has the work enqueued again; WorkManager runs it, then stops it
            val stray = HoldRun(UUID.randomUUID(), photos, attempt = 0)
            engine.coordinator.detachHold(stray, stopped = true, retried = false, stopReason = null)
            runCurrent()
            engine.coordinator.snapshot().hold.runs.single().outcome.cancel()
            runCurrent()
            val beforeTheStop = checkpoints.toList() to engine.store.writes.toList()
            engine.coordinator.bind(testContext())
            runCurrent()
            val run = fake.start()
            runCurrent()
            fake.stop(run)
            runCurrent()
            val atTheStop = engine.store.writes.toList()
            gate.complete(Unit)
            download.operation.result().shouldBeSuccess()

            // Then: neither detach before the stop asked for a checkpoint; the stop checkpointed the 400 bytes in, far
            // short of 8 MiB, and saved them, pinned (§5.9, §5.11), while the GetObject ran on to the move's fsync
            val id = download.id.value
            beforeTheStop shouldBe (emptyList<Long>() to listOf("upsert $id 1 waiting"))
            atTheStop shouldBe listOf("upsert $id 1 waiting", "upsert $id 2 in_progress")
            engine.store.upserted[1].bytesTransferred shouldBe 400
            engine.store.upserted[1].pinnedETag shouldBe ETAG_1
            checkpoints shouldBe listOf(400L, 1_000L)
            engine.transport.calls.single().cancelled.shouldBeFalse()
            engine.store.writes.drop(2) shouldBe listOf("upsert $id 3 moving", "upsert $id 4 completed")
            local.readBytes().contentEquals(bytes).shouldBeTrue()
        }
    }

    @Test
    fun `a hold run's stop saves nothing for a paused or moving download, a downloadData or an upload`(): TestResult {
        val checkpoints = CopyOnWriteArrayList<Long>()
        val rename = CompletableDeferred<Unit>()
        return engineTest(
            holds = true,
            runEffect = { request ->
                if (request is EffectRequest.Checkpoint) checkpoints += request.bytes
                if (request is EffectRequest.Move) rename.await()
                perform(request)
            }
        ) { engine ->
            // Given: a file download paused at 400 bytes, another whose rename waits, a downloadData and an upload
            // whose requests hold, and a hold run attached for them
            val directory = folder.newFolder()
            engine.transport.gets(servesHeld(wholeObject(1_000), objectBytes(1_000), before = 400))
            val paused = engine.submitDownloadFile(File(directory, "paused.mp4"))
            runCurrent()
            paused.operation.pause()
            runCurrent()
            engine.transport.gets(serves(wholeObject(1_000), objectBytes(1_000)))
            val moving = engine.submitDownloadFile(File(directory, "moving.mp4"))
            runCurrent()
            engine.transport.gets(servesHeld(wholeObject(1_000), objectBytes(1_000), before = 400))
            val data = engine.submitDownload()
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            engine.submit(engine.machine(persists = true), persisted = true)
            runCurrent()
            val fake = checkNotNull(engine.holds)
            val run = fake.start()
            runCurrent()
            val checkpointed = checkpoints.toList()
            val written = engine.store.writes.toList()

            // When
            fake.stop(run)
            runCurrent()

            // Then: the pause's checkpoint and the move's fsync came before it; the stop asked for no checkpoint and
            // wrote nothing, as the paused bytes are saved, the moving ones durable, and an array is never persisted
            checkpointed shouldBe listOf(400L, 1_000L)
            checkpoints shouldBe checkpointed
            engine.store.writes shouldBe written
            listOf(paused.handle.state, moving.handle.state, data.handle.state) shouldBe
                listOf(PAUSED, IN_PROGRESS, IN_PROGRESS)
            rename.complete(Unit)
            moving.operation.result().shouldBeSuccess()
        }
    }

    @Test
    fun `a hold run's stop after a block's cut saves what the cut attempt kept, and the rest follows the block`():
        TestResult {
        val checkpoints = CopyOnWriteArrayList<Long>()
        return engineTest(
            holds = true,
            runEffect = { request ->
                if (request is EffectRequest.Checkpoint) checkpoints += request.bytes
                perform(request)
            }
        ) { engine ->
            // Given: a download whose first GetObject, once 400 of 1,000 bytes are in, reads on through any cancel
            // until its read times out, then writes a stray chunk of 64 bytes and fails; whose second records the
            // partial's length as it is sent; and a hold run attached for it
            val local = File(folder.newFolder(), "video.mp4")
            val bytes = objectBytes(1_000)
            val readTimeout = CompletableDeferred<Unit>()
            lateinit var partial: File
            val lengthAtResume = CompletableDeferred<Long>()
            val rest = serves(partialObject(400, 999, 1_000), bytes.copyOfRange(400, 1_000))
            engine.transport.gets(
                servesUntilTimeout(wholeObject(1_000), bytes, before = 400, stray = 64, timeout = readTimeout),
                {
                    lengthAtResume.complete(partial.length())
                    rest()
                }
            )
            val download = engine.submitDownloadFile(local)
            partial = download.partial
            runCurrent()
            val fake = checkNotNull(engine.holds)
            val run = fake.start()
            runCurrent()

            // When: the network is blocked, as Data Saver blocks it in the background, and stays so for 2 s, which cuts
            // the GetObject short; WorkManager then stops the hold run while the cut read runs on (spike S10)
            engine.coordinator.network(NetworkState(available = true, validated = true, blocked = true, epoch = 1))
            runCurrent()
            advanceTimeBy(2.seconds)
            runCurrent()
            val atTheCut = download.handle.snapshot
            val beforeTheStop = checkpoints.toList() to engine.store.writes.toList()
            fake.stop(run)
            runCurrent()
            val atTheStop = engine.store.writes.toList()
            val readingAtTheStop = !engine.transport.calls.single().ended

            // When: the read times out, and a minute passes with the network still blocked
            readTimeout.complete(Unit)
            runCurrent()
            advanceTimeBy(60.seconds)
            runCurrent()
            val behindTheBlock = download.handle.snapshot
            val partialBehindTheBlock = partial.length()
            val sentBehindTheBlock = engine.transport.gets.size

            // Then: from the cut the download showed WAITING with its 400 bytes, and neither the block nor the cut asked
            // for a checkpoint; the stop checkpointed those 400, far short of 8 MiB, and saved them pinned, as its
            // machine, not yet told of the cut, showed them, while the cut read ran on (§5.9, §5.11); the read's end
            // kept them, its stray chunk in the partial past them, and nothing was sent behind the block, nor logged
            // as a failure with no response
            val id = download.id.value
            atTheCut shouldBe S3TransferProgress(400, 1_000, WAITING)
            beforeTheStop shouldBe (emptyList<Long>() to listOf("upsert $id 1 waiting"))
            atTheStop shouldBe listOf("upsert $id 1 waiting", "upsert $id 2 in_progress")
            readingAtTheStop.shouldBeTrue()
            engine.store.upserted[1].bytesTransferred shouldBe 400
            engine.store.upserted[1].pinnedETag shouldBe ETAG_1
            behindTheBlock shouldBe S3TransferProgress(400, 1_000, WAITING)
            partialBehindTheBlock shouldBe 464
            sentBehindTheBlock shouldBe 1
            engine.logger.messages.count { (_, message) -> "got no response" in message } shouldBe 0

            // When: the block ends
            engine.coordinator.network(NetworkState(available = true, validated = true, blocked = false, epoch = 1))
            download.operation.result().shouldBeSuccess()

            // Then: the next GetObject asked for the rest after the 400 kept, with If-Match, alone, from a partial cut
            // to 400 first (G10); then the move, and the file is the object, whole
            engine.transport.gets.map { it.range to it.ifMatch } shouldBe
                listOf(null to null, S3ByteRange.From(400) to ETAG_1)
            lengthAtResume.await() shouldBe 400
            alone shouldBe listOf(true, true)
            checkpoints shouldBe listOf(400L, 1_000L)
            engine.store.writes.drop(2).take(2) shouldBe listOf("upsert $id 3 moving", "upsert $id 4 completed")
            local.readBytes().contentEquals(bytes).shouldBeTrue()
        }
    }

    @Test
    fun `a rebuilt download's writes go on from its record's revision, creation date and order`() =
        engineTest { engine ->
            // Given: a record an earlier process saved at revision 4, pinned at 400 of 1,000 bytes, with its partial
            val directory = folder.newFolder()
            val local = File(directory, "video.mp4")
            val bytes = objectBytes(1_000)
            val record = TransferRecord(
                id = TransferId("rebuilt"),
                revision = 4,
                sequence = 9,
                kind = TransferKind.DOWNLOAD_FILE,
                status = TransferStatus.IN_PROGRESS,
                key = "public/video.mp4",
                createdAtMs = 1_234,
                updatedAtMs = 5_678,
                localPath = local,
                partialName = DownloadDestination.partialName(local, TransferId("rebuilt")),
                pinnedETag = ETAG_1,
                bytesTransferred = 400,
                totalBytes = 1_000
            )
            File(directory, checkNotNull(record.partialName)).writeBytes(bytes.copyOf(400))
            engine.store.seed(record)
            engine.transport.gets(serves(partialObject(400, 999, 1_000), bytes.copyOfRange(400, 1_000)))

            // When: it is submitted rebuilt, bound to the harness's context, and its result taken
            val download = engine.resubmitDownload(record)
            download.operation.result().shouldBeSuccess()
            advanceUntilIdle()

            // Then: its restart, its move and its end take revisions 5 to 7, each keeping the record's creation date
            // and submission order, then the delete; it asked for the rest after 400 with If-Match
            engine.store.writes shouldBe listOf(
                "upsert rebuilt 5 waiting",
                "upsert rebuilt 6 moving",
                "upsert rebuilt 7 completed",
                "delete rebuilt"
            )
            engine.store.upserted.map { it.createdAtMs to it.sequence }.toSet() shouldBe setOf(1_234L to 9L)
            engine.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(S3ByteRange.From(400) to ETAG_1)
            local.readBytes().contentEquals(bytes).shouldBeTrue()
        }

    // Answers a GetObject with [response] and the first [before] bytes of [body], then reads on through any cancel
    // until [timeout] opens, as a body read blocked in a socket does until its read timeout (spike S10); then a chunk
    // of [stray] bytes more, which its copy loop had read, reaches the partial, and the read fails.
    private fun servesUntilTimeout(
        response: ObjectResponse,
        body: ByteArray,
        before: Int,
        stray: Int,
        timeout: CompletableDeferred<Unit>
    ): Answer = {
        checkNotNull(counter).respond(response)
        checkNotNull(sink).respond(response)
        checkNotNull(sink).write(0, body, 0, before)
        checkNotNull(counter).add(before.toLong())
        withContext(NonCancellable) { timeout.await() }
        checkNotNull(sink).write(before.toLong(), body, before, stray)
        throw socketTimeout()
    }

    // Answers a GetObject as the SDK transport does, writing [body] [step] bytes at a time and letting others run
    // between steps, so each step's count reaches the machine on its own.
    private fun servesInSteps(response: ObjectResponse, body: ByteArray, step: Int): Answer = {
        checkNotNull(counter).respond(response)
        checkNotNull(sink).respond(response)
        var at = 0
        while (at < body.size) {
            val length = minOf(step, body.size - at)
            checkNotNull(sink).write(at.toLong(), body, at, length)
            checkNotNull(counter).add(length.toLong())
            at += length
            yield()
        }
        GetOutcome(response, body.size.toLong())
    }

    private fun S3TransferState.isTerminal() = this == COMPLETED || this == CANCELLED || this == S3TransferState.FAILED
}
