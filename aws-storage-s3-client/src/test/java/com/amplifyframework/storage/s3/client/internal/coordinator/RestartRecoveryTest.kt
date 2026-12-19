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
import androidx.work.WorkInfo.State.ENQUEUED
import androidx.work.WorkInfo.State.SUCCEEDED
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.CANCELLED
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeHoldScheduler
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.ProcessDeathHarness
import com.amplifyframework.storage.s3.client.support.SAVED_OBJECT
import com.amplifyframework.storage.s3.client.support.SAVED_UPLOAD_KEY
import com.amplifyframework.storage.s3.client.support.abortsSent
import com.amplifyframework.storage.s3.client.support.construct
import com.amplifyframework.storage.s3.client.support.earlierRecord
import com.amplifyframework.storage.s3.client.support.gets
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.puts
import com.amplifyframework.storage.s3.client.support.register
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.savedDownload
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.submitDownloadFile
import com.amplifyframework.storage.s3.client.support.submitUpload
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * Restart recovery (§5.22, §7 rule 6, D50): the process-death harness kills a process at each crash window of a
 * single-part upload and a download, over real SQLite stores and the shared fake WorkManager database, and the next
 * process repairs it with what recovery gives it: a client's construction, whose warm start loads each bucket whose
 * store file exists and starts its startup cleanup, WorkManager's re-run of the hold work, which attaches and
 * reattaches, or, for a result, a list. A run with no client waits 10 s for one, then retries; a client built later
 * binds what waits and replaces the backed-off work, and starts the cleanup the run left waiting for a context: an
 * owed abort, or a staged file's sweep. The mid-PutObject, mid-part (multipart) and mid-download windows are
 * ReattachRestartTest's, through a hand-sent warm start; multipart's Create and Complete windows are still to add.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RestartRecoveryTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val EngineHarness.fake: FakeHoldScheduler
        get() = checkNotNull(holds)

    // A 100-byte file, as an app saved one to upload.
    private fun photo(): File = folder.newFile("photo.jpg").apply { writeBytes(ByteArray(100) { it.toByte() }) }

    // The records the store in [directory] holds, read between two processes.
    private suspend fun savedRecords(directory: File): List<TransferRecord> {
        val store = sqliteStore(directory)
        val records = store.load().map { it.record }
        store.close()
        return records
    }

    /**
     * A process that dies before its pump applies its first persisted submit leaves nothing, as its handle died too
     * (§5.22's first row), and with no earlier launch's store no store file: the next process's client construction
     * builds no coordinator and opens nothing, though it still asks for WorkManager (D50). A death later in that
     * window, once the submit's load opened the store, leaves an empty store, which the next construction opens and
     * loads, as the next test shows.
     *
     * - Given: a first process whose persisted upload is submitted, and which dies before its pump applies the submit
     * - When:
     *    - a second process builds a client of the bucket
     * - Then:
     *    - there was no store file, and its warm start probed WorkManager, built no coordinator and made no file; no
     *      hold work exists and nothing was sent
     */
    @Test
    fun `a kill before a persisted submit is applied leaves no store file, so the next construction opens nothing`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.submitUpload(photo())
            harness.kill(first)
            val storeAfterTheKill = harness.location().storeFile.exists()

            // When
            val second = harness.start()
            second.construct()
            advanceUntilIdle()
            val built = second.runtime.registry.all
            harness.killAll()

            // Then
            storeAfterTheKill.shouldBeFalse()
            second.fake.probes.get() shouldBe 1
            built.shouldBeEmpty()
            stores.list().orEmpty().toList().shouldBeEmpty()
            harness.work.infos(photos).shouldBeEmpty()
            second.transport.calls.shouldBeEmpty()
        }

    /**
     * A store file with no record in it, as a death after a persisted submit's load opened the store and before its
     * first record write leaves it, or an earlier launch whose transfers all settled: the next construction finds the
     * file, so it builds the bucket's coordinator, which opens and loads the store and resumes nothing.
     *
     * - Given: a first process whose list opened the bucket's store, which holds nothing, and which then dies
     * - When:
     *    - a second process builds a client of the bucket
     * - Then:
     *    - the store file was there; the warm start built the coordinator, whose load found nothing, and no hold work
     *      exists and nothing was sent
     */
    @Test
    fun `an empty store file a killed process left is opened and loaded by the next construction, resuming nothing`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.coordinator.listTransfers(first.context).shouldBeSuccess().data.shouldBeEmpty()
            harness.kill(first)
            val storeAfterTheKill = harness.location().storeFile.isFile

            // When
            val second = harness.start()
            second.construct()
            advanceUntilIdle()
            val reattach = second.coordinator.snapshot().reattach
            harness.killAll()

            // Then
            storeAfterTheKill.shouldBeTrue()
            reattach shouldBe Reattach.Done(epoch = 1, loaded = emptyList())
            harness.work.infos(photos).shouldBeEmpty()
            second.transport.calls.shouldBeEmpty()
        }

    /**
     * A record whose hold work never committed, as a death between the first record write and the enqueue leaves it,
     * resumes at the next client's construction alone (§5.22's second row, G3): the warm start loads the store,
     * rebuilds the upload, binds the new client's context, which sends it again whole, and the hold work is enqueued.
     *
     * - Given: a first process whose upload saved its first record and sends its PutObject, while the hold's query,
     *   held, never let it enqueue the hold work
     * - When:
     *    - the process dies, and a second process builds a client of the bucket
     * - Then:
     *    - no hold work was left and the record was saved waiting; the second process sent one PutObject of the whole
     *      file with its client's context, completed the upload, and enqueued the hold work, expedited
     */
    @Test
    fun `a record whose hold enqueue never committed resumes at the next client's construction`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val local = photo()
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.fake.queryGate = CompletableDeferred()
            first.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val upload = first.submitUpload(local, key = SAVED_UPLOAD_KEY)
            advanceUntilIdle()
            val queried = first.fake.queries.size

            // When
            harness.kill(first)
            val workAtTheKill = harness.work.infos(photos)
            val atTheKill = savedRecords(stores).single()
            val second = harness.start()
            second.transport.script(PUT, putSucceeds("\"etag-1\""))
            second.construct()
            advanceUntilIdle()
            val kept = second.coordinator.snapshot().keptResults
            harness.killAll()

            // Then
            queried shouldBe 1
            workAtTheKill.shouldBeEmpty()
            atTheKill.id shouldBe upload.id
            atTheKill.status shouldBe TransferStatus.WAITING
            val put = second.transport.puts().single()
            (put.body as UploadBody.FileRegion).run { start to endInclusive } shouldBe (0L to 99L)
            second.transportContexts.single() shouldBeSameInstanceAs second.context
            kept.getValue(upload.id).shouldBeInstanceOf<Result.Success<*>>()
            savedRecords(stores).single().status shouldBe TransferStatus.COMPLETED
            second.fake.enqueues.map { it.policy to it.expedited } shouldBe listOf(REPLACE to true)
            harness.work.infos(photos).single().state shouldBe ENQUEUED
        }

    /**
     * Hold work RUNNING at a death is ENQUEUED at WorkManager's next start (§5.22's third row): its re-run in the next
     * process builds the scope's coordinator, which has no client yet but finds the context of a client registered
     * before the attach, so it binds at once, with no bind wait, and resumes the upload; the client's own warm start,
     * which comes after, loads nothing again.
     *
     * - Given: a first process whose upload sends its PutObject under an attached hold run
     * - When:
     *    - the process dies mid-run; 30 s on a second process registers a client of the bucket, WorkManager runs the
     *      work there, and the client's warm start runs once the run is done
     * - Then:
     *    - the work was ENQUEUED with its one attempt; its run in the second process attached, loaded the store once,
     *      sent the PutObject with the registered client's context and completed it, and ended idle: the work
     *      SUCCEEDED at its second attempt
     */
    @Test
    fun `the hold's re-run after a kill attaches, and its reattach resumes the upload with a registered client`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val upload = first.submitUpload(photo(), key = SAVED_UPLOAD_KEY)
            advanceUntilIdle()
            val run = first.fake.start()
            advanceUntilIdle()

            // When
            harness.kill(first)
            val atTheKill = harness.work.infos(photos).single()
            advanceTimeBy(30_000)
            val second = harness.start()
            second.register(second.context)
            second.transport.script(PUT, putSucceeds("\"etag-1\""))
            second.fake.start()
            advanceUntilIdle()
            val afterTheRun = second.coordinator.snapshot()
            second.runtime.warmStart(setOf(photos))
            advanceUntilIdle()
            val afterTheWarmStart = second.coordinator.snapshot().reattach
            harness.killAll()

            // Then
            atTheKill.id shouldBe run
            atTheKill.state shouldBe ENQUEUED
            atTheKill.runAttemptCount shouldBe 1
            afterTheRun.reattach shouldBe Reattach.Done(epoch = 1, loaded = listOf(upload.id))
            afterTheRun.keptResults.getValue(upload.id).shouldBeInstanceOf<Result.Success<*>>()
            afterTheWarmStart shouldBe Reattach.Done(epoch = 1, loaded = listOf(upload.id))
            second.transportContexts.single() shouldBeSameInstanceAs second.context
            second.transport.puts() shouldHaveSize 1
            second.logger.messages.none { "hold run" in it.second }.shouldBeTrue()
            harness.work.infos(photos).single().run {
                id shouldBe run
                state shouldBe SUCCEEDED
                runAttemptCount shouldBe 2
            }
        }

    /**
     * Hold work left ENQUEUED and due, with a download's record, as a death before the work first ran leaves them: the
     * next client's construction resumes the download from its checkpoint and leaves the due work to WorkManager,
     * whose run attaches and holds it (§5.22's third row).
     *
     * - Given: a store holding a download saved in progress at a 400-byte checkpoint, pinned, and its scope's hold work
     *   ENQUEUED and due
     * - When:
     *    - a process builds a client of the bucket, whose GetObject waits; WorkManager runs the work; the GetObject
     *      then answers
     * - Then:
     *    - nothing was enqueued; the run attached while the download ran; the download asked for the rest with
     *      If-Match, wrote the object whole, and the work SUCCEEDED
     */
    @Test
    fun `hold work left enqueued is left to WorkManager, whose run holds the download the construction resumed`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val seeding = sqliteStore(stores)
            seeding.upsert(savedDownload(local, kept = 400))
            seeding.close()
            val harness = ProcessDeathHarness(stores, testScheduler)
            val left = harness.work.enqueue(photos, REPLACE, expedited = false)

            // When
            val process = harness.start()
            val get = CompletableDeferred<Unit>()
            process.transport.script(
                GET,
                waitsFor(get, serves(partialObject(400, 999, 1_000), SAVED_OBJECT.copyOfRange(400, 1_000)))
            )
            process.construct()
            runCurrent()
            process.fake.start()
            runCurrent()
            val attached = process.coordinator.snapshot().hold.runs.map { it.id }
            get.complete(Unit)
            advanceUntilIdle()
            harness.killAll()

            // Then
            process.fake.enqueues.shouldBeEmpty()
            attached shouldBe listOf(left.id)
            process.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(S3ByteRange.From(400) to ETAG_1)
            local.readBytes().contentEquals(SAVED_OBJECT).shouldBeTrue()
            harness.work.infos(photos).single().state shouldBe SUCCEEDED
        }

    /**
     * Hold work left with a download's record, which WorkManager runs in the next process before any client's warm
     * start, a client registered before the run's attach: the run's reattach rebuilds the download, binds that
     * client's context at once, with no bind wait, and resumes it from its checkpoint with If-Match; the run ends idle
     * once it completes (§5.22's third row, §5.10 steps 3-4).
     *
     * - Given: a store holding a download saved in progress at a 400-byte checkpoint, pinned, and its scope's hold work
     *   ENQUEUED and due
     * - When:
     *    - a process registers a client of the bucket, WorkManager runs the work there, and its GetObject answers
     * - Then:
     *    - the run's attach loaded the store and bound the client's context; the download asked for the rest with
     *      If-Match, with that context, wrote the object whole, and the work SUCCEEDED with nothing enqueued
     */
    @Test
    fun `the hold's re-run resumes a saved download with a client registered before its attach`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val seeding = sqliteStore(stores)
            val saved = savedDownload(local, kept = 400)
            seeding.upsert(saved)
            seeding.close()
            val harness = ProcessDeathHarness(stores, testScheduler)
            harness.work.enqueue(photos, REPLACE, expedited = false)

            // When
            val process = harness.start()
            process.register(process.context)
            process.transport.script(
                GET,
                serves(partialObject(400, 999, 1_000), SAVED_OBJECT.copyOfRange(400, 1_000))
            )
            process.fake.start()
            advanceUntilIdle()
            val snapshot = process.coordinator.snapshot()
            harness.killAll()

            // Then
            snapshot.reattach shouldBe Reattach.Done(epoch = 1, loaded = listOf(saved.id))
            snapshot.waitingForContext shouldBe 0
            process.transportContexts.single() shouldBeSameInstanceAs process.context
            process.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(S3ByteRange.From(400) to ETAG_1)
            local.readBytes().contentEquals(SAVED_OBJECT).shouldBeTrue()
            process.fake.enqueues.shouldBeEmpty()
            harness.work.infos(photos).single().state shouldBe SUCCEEDED
        }

    /**
     * A process that dies after a file download's rename, before its terminal write, leaves a record saying moving,
     * no partial and a complete destination (§5.22's rename row): the next process's client construction loads it,
     * and the rebuilt download, its rename found made, completes with no request.
     *
     * - Given: a first process whose download of 1,000 bytes was renamed into place, killed before the rename's result
     *   came back
     * - When:
     *    - a second process builds a client of the bucket
     * - Then:
     *    - nothing was sent; the download completed into its destination, which holds the object, kept for a list
     */
    @Test
    fun `a kill after a download's rename is completed by the next construction, with no request`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val harness = ProcessDeathHarness(stores, testScheduler)
            val renamed = CompletableDeferred<Unit>()
            val first = harness.start(
                runEffect = { request ->
                    val outcome = perform(request)
                    if (request is EffectRequest.Move) {
                        renamed.complete(Unit)
                        awaitCancellation()
                    }
                    outcome
                }
            )
            val small = objectBytes(1_000)
            first.transport.script(GET, serves(wholeObject(1_000), small))
            val download = first.submitDownloadFile(local)
            advanceUntilIdle()
            val renamedBeforeTheKill = renamed.isCompleted
            harness.kill(first)
            val atTheKill = savedRecords(stores).single()

            // When
            val second = harness.start()
            second.construct()
            advanceUntilIdle()
            val kept = second.coordinator.snapshot().keptResults
            harness.killAll()

            // Then
            renamedBeforeTheKill.shouldBeTrue()
            atTheKill.status shouldBe TransferStatus.MOVING
            second.transport.calls.shouldBeEmpty()
            val result = kept.getValue(download.id).shouldBeInstanceOf<Result.Success<*>>()
            (result.data as TransferValue.Download).result.localFile shouldBe local
            local.readBytes().contentEquals(small).shouldBeTrue()
        }

    /**
     * The kill-and-restart sequence gate 0c's S3 measured: the system kills the process 5 s into an attached run and
     * restarts it within milliseconds, WorkManager's ForceStopRunnable sets the RUNNING work back to ENQUEUED (the
     * harness's restart), with its one attempt counted, so it waits for its backoff from the enqueue, 25 s on; the
     * restarted process's client construction then finds it backing off and replaces it, expedited, so a run attaches
     * now and holds the resumed upload.
     *
     * - Given: a first process whose upload sends its PutObject under a run attached at the enqueue
     * - When:
     *    - the process dies 5 s into the run, and 10 ms later the restarted process builds its client, whose PutObject
     *      waits; WorkManager starts the work that is due, and the PutObject then answers
     * - Then:
     *    - at the restart the work was ENQUEUED at one attempt, 24.99 s from its next run; the construction replaced
     *      it, expedited, with one due now; its run attached while the upload ran, and SUCCEEDED once it completed
     */
    @Test
    fun `a restarted process's construction replaces the backed-off hold work, expedited, so a run attaches now`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val upload = first.submitUpload(photo(), key = SAVED_UPLOAD_KEY)
            advanceUntilIdle()
            first.fake.start()
            runCurrent()

            // When
            advanceTimeBy(5_000)
            harness.kill(first)
            advanceTimeBy(10)
            val atTheRestart = harness.work.infos(photos).single()
            val second = harness.start()
            val put = CompletableDeferred<Unit>()
            second.transport.script(PUT, waitsFor(put, putSucceeds("\"etag-1\"")))
            second.construct()
            runCurrent()
            val replaced = harness.work.infos(photos).single()
            second.fake.start()
            runCurrent()
            val attached = second.coordinator.snapshot().hold.runs.map { it.id }
            put.complete(Unit)
            advanceUntilIdle()
            val kept = second.coordinator.snapshot().keptResults
            harness.killAll()

            // Then
            atTheRestart.state shouldBe ENQUEUED
            atTheRestart.runAttemptCount shouldBe 1
            atTheRestart.nextRunInMs shouldBe 24_990L
            second.fake.enqueues.map { it.policy to it.expedited } shouldBe listOf(REPLACE to true)
            replaced.id shouldNotBe atTheRestart.id
            replaced.runAttemptCount shouldBe 0
            replaced.nextRunInMs shouldBe 0L
            attached shouldBe listOf(replaced.id)
            kept.getValue(upload.id).shouldBeInstanceOf<Result.Success<*>>()
            harness.work.infos(photos).single().state shouldBe SUCCEEDED
        }

    /**
     * With no client in the next process, WorkManager's re-run of the hold holds the rebuilt upload for its 10 s bind
     * wait, then retries, so WorkManager backs the work off (§5.10 step 6); a client built 20 s later binds the upload,
     * which is sent with its context, and the bind's query replaces the backed-off work, expedited, whose run then
     * ends idle (step 7).
     *
     * - Given: a first process whose upload sends its PutObject under an attached hold run, killed mid-run
     * - When:
     *    - 30 s on, WorkManager runs the work in a second process with no client, and 10 s pass; 20 s later the
     *      process builds a client of the bucket, and WorkManager then starts the work that is due
     * - Then:
     *    - the run held the upload, waiting for a context, until 10 s, then retried: the work backs off 60 s at its
     *      second attempt, with nothing sent; the client's PutObject completed the upload, the bind replaced the work,
     *      expedited, and the new run SUCCEEDED
     */
    @Test
    fun `with no client the next process's run retries after 10 s, and a client built later binds and replaces it`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val upload = first.submitUpload(photo(), key = SAVED_UPLOAD_KEY)
            advanceUntilIdle()
            first.fake.start()
            advanceUntilIdle()
            harness.kill(first)

            // When
            advanceTimeBy(30_000)
            val second = harness.start()
            second.fake.start()
            runCurrent()
            advanceTimeBy(9_999)
            runCurrent()
            val waiting = second.coordinator.snapshot()
            advanceTimeBy(1)
            runCurrent()
            val retried = harness.work.infos(photos).single()
            val sentBeforeTheClient = second.transport.calls.size
            advanceTimeBy(20_000)
            second.transport.script(PUT, putSucceeds("\"etag-1\""))
            second.construct()
            runCurrent()
            val replaced = harness.work.infos(photos).single()
            second.fake.start()
            advanceUntilIdle()
            val kept = second.coordinator.snapshot().keptResults
            harness.killAll()

            // Then
            waiting.hold.runs shouldHaveSize 1
            waiting.transferContexts[upload.id].shouldBeNull()
            waiting.waitingForContext shouldBe 1
            retried.state shouldBe ENQUEUED
            retried.runAttemptCount shouldBe 2
            retried.nextRunInMs shouldBe 60_000L
            sentBeforeTheClient shouldBe 0
            second.transportContexts.single() shouldBeSameInstanceAs second.context
            kept.getValue(upload.id).shouldBeInstanceOf<Result.Success<*>>()
            second.fake.enqueues.map { it.policy to it.expedited } shouldBe listOf(REPLACE to true)
            replaced.id shouldNotBe retried.id
            replaced.runAttemptCount shouldBe 0
            harness.work.infos(photos).single().run {
                id shouldBe replaced.id
                state shouldBe SUCCEEDED
            }
        }

    /**
     * A result a `result()` call returned just before the process died, its record's delete not yet applied, is
     * handed out again by the next process's list: delivery is at least once across a crash (D35, §5.22).
     *
     * - Given: a first process whose upload completed and whose `result()` returned it
     * - When:
     *    - the process dies before its pump applies the result's delete, and a client of a second process lists
     * - Then:
     *    - the store still held the completed record, undelivered; the list handed it out once more, its result the
     *      object, after which the store holds nothing
     */
    @Test
    fun `a result returned just before a kill is handed out again by the next process's list`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(PUT, putSucceeds("\"etag-1\""))
            val upload = first.submitUpload(photo(), key = SAVED_UPLOAD_KEY)
            val returned = upload.operation.result()

            // When
            harness.kill(first)
            val atTheKill = savedRecords(stores).single()
            val second = harness.start()
            val listed = second.coordinator.listTransfers(second.context).shouldBeSuccess().data
            val again = (listed.single().kind as S3Transfer.Kind.Upload).operation.result()
            second.coordinator.quiesce()
            harness.killAll()

            // Then
            returned.shouldBeSuccess()
            atTheKill.status shouldBe TransferStatus.COMPLETED
            atTheKill.delivered.shouldBeFalse()
            listed.single().transferId shouldBe upload.id.value
            again.shouldBeSuccess().data.item.eTag shouldBe "\"etag-1\""
            savedRecords(stores).shouldBeEmpty()
        }

    /**
     * A result a list handed out just before the process died, its record's delete not yet applied, is handed out
     * again by the next process's list (D35, §5.22).
     *
     * - Given: an upload that completed in a first process with no `result()` call, and a second process whose list
     *   handed it out
     * - When:
     *    - the second process dies before its pump applies the hand-out's delete, and a client of a third lists
     * - Then:
     *    - both lists hand it out, and the store then holds nothing
     */
    @Test
    fun `a result handed out just before a kill is handed out again by the next process's list`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(PUT, putSucceeds("\"etag-1\""))
            val upload = first.submitUpload(photo(), key = SAVED_UPLOAD_KEY)
            advanceUntilIdle()
            harness.kill(first)
            val second = harness.start()
            val handedOut = second.coordinator.listTransfers(second.context).shouldBeSuccess().data

            // When
            harness.kill(second)
            val third = harness.start()
            val again = third.coordinator.listTransfers(third.context).shouldBeSuccess().data
            third.coordinator.quiesce()
            harness.killAll()

            // Then
            handedOut.map { it.transferId } shouldBe listOf(upload.id.value)
            again.map { it.transferId } shouldBe listOf(upload.id.value)
            savedRecords(stores).shouldBeEmpty()
        }

    /**
     * A download's record whose partial file is gone, as a death between deleting a partial and tombstoning its record
     * leaves it, starts again from the first byte at the next client's construction, still pinned (§5.22's last row).
     *
     * - Given: a store holding a download saved in progress at a 400-byte checkpoint, pinned, whose partial is gone
     * - When:
     *    - a process builds a client of the bucket
     * - Then:
     *    - it asked for the whole object with If-Match on the pin, and wrote it whole
     */
    @Test
    fun `a download whose partial is gone starts again from the first byte at the next construction`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val saved = savedDownload(local, kept = 400)
            File(local.parentFile, checkNotNull(saved.partialName)).delete().shouldBeTrue()
            val seeding = sqliteStore(stores)
            seeding.upsert(saved)
            seeding.close()
            val harness = ProcessDeathHarness(stores, testScheduler)

            // When
            val process = harness.start()
            process.transport.script(GET, serves(wholeObject(SAVED_OBJECT.size.toLong()), SAVED_OBJECT))
            process.construct()
            advanceUntilIdle()
            harness.killAll()

            // Then
            process.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(null to ETAG_1)
            local.readBytes().contentEquals(SAVED_OBJECT).shouldBeTrue()
        }

    /**
     * A finished record still owing its multipart upload's abort, as a kill before a cancelled upload's abort went
     * leaves it (§5.22's owed-abort row, seeded): WorkManager's re-run in a process with no client loads it, and
     * startup cleanup waits for a client's context, sending nothing, while the run holds for none of it and ends idle
     * 5 s after its load; a client built later starts the cleanup at its registration, and the abort goes with that
     * client's context. Swift's call waits for a cleanup a client made during it starts
     * (`testACallWaitsForTheStartupCleanupThatAClientCreatedDuringTheWaitStarts`); the plan's run doesn't.
     *
     * - Given: a store holding a cancelled upload's delivered record with its upload ID, and its scope's hold work
     *   ENQUEUED and due
     * - When:
     *    - WorkManager runs the work in a process with no client, and 5 s pass; then the process builds a client of the
     *      bucket
     * - Then:
     *    - the run ended idle with nothing sent, the cleanup due; the construction sent the abort with its client's
     *      context, and the store then holds nothing
     */
    @Test
    fun `an abort a killed process owed waits through a headless run, and the next construction sends it`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val seeding = sqliteStore(stores)
            seeding.upsert(earlierRecord("cancelled", status = CANCELLED, delivered = true, uploadId = "mpu-1"))
            seeding.close()
            val harness = ProcessDeathHarness(stores, testScheduler)
            harness.work.enqueue(photos, REPLACE, expedited = false)

            // When
            val process = harness.start()
            process.fake.start()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            val afterTheRun = process.coordinator.snapshot()
            val workAfterTheRun = harness.work.infos(photos).single().state
            val sentBeforeTheClient = process.transport.calls.size
            process.transport.script(ABORT, returning(Unit))
            process.construct()
            advanceUntilIdle()
            harness.killAll()

            // Then
            workAfterTheRun shouldBe SUCCEEDED
            sentBeforeTheClient shouldBe 0
            afterTheRun.cleanup.phase shouldBe "Due"
            process.transport.abortsSent shouldBe listOf("mpu-1")
            process.transportContexts.single() shouldBeSameInstanceAs process.context
            savedRecords(stores).shouldBeEmpty()
        }

    /**
     * A hold run holds for none of startup cleanup's work (§5.18's WorkManager row): with a client registered before
     * the run's attach, the run's load starts the cleanup, whose abort of what a killed process owed is still in flight
     * when the run ends idle 5 s after the load, and settles after it. Swift's background-events call waits for that
     * abort (`testACallWaitsForTheStartupCleanupsAbort`), as the plan doesn't.
     *
     * - Given: a store holding a cancelled upload's delivered record with its upload ID, its scope's hold work ENQUEUED
     *   and due, and a client of the bucket registered, whose abort S3 holds
     * - When:
     *    - WorkManager runs the work, 5 s pass, and S3 then answers the abort
     * - Then:
     *    - the abort was sent at the load with the client's context, and the run SUCCEEDED while it was in flight; once
     *      it answered, the store holds nothing
     */
    @Test
    fun `a hold run holds for none of startup cleanup's aborts, which a client registered before it starts`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val seeding = sqliteStore(stores)
            seeding.upsert(earlierRecord("cancelled", status = CANCELLED, delivered = true, uploadId = "mpu-1"))
            seeding.close()
            val harness = ProcessDeathHarness(stores, testScheduler)
            harness.work.enqueue(photos, REPLACE, expedited = false)
            val process = harness.start()
            process.register(process.context)
            val answered = CompletableDeferred<Unit>()
            process.transport.script(ABORT, waitsFor(answered, returning(Unit)))

            // When
            process.fake.start()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            val sentAtTheRunsEnd = process.transport.abortsSent
            val workAtTheRunsEnd = harness.work.infos(photos).single().state
            answered.complete(Unit)
            advanceUntilIdle()
            harness.killAll()

            // Then
            sentAtTheRunsEnd shouldBe listOf("mpu-1")
            process.transportContexts.single() shouldBeSameInstanceAs process.context
            workAtTheRunsEnd shouldBe SUCCEEDED
            savedRecords(stores).shouldBeEmpty()
        }

    /**
     * What a kill during uploadData's staging leaves (§5.22's staging row, seeded: uploadData is PR 26's): a staged
     * file and a record that doesn't name it. WorkManager's re-run with no client fails the record, which can't resume,
     * and keeps it for a list, but leaves the sweep waiting for a client's context, as the rest of startup cleanup, so
     * the file stays; the next construction's sweep deletes it, as no record names it.
     *
     * - Given: a store holding an uploadData record saved in progress with no staged name, its staged file planted in
     *   the bucket's staging directory, and its scope's hold work ENQUEUED and due
     * - When:
     *    - WorkManager runs the work in a process with no client, and 5 s pass; then the process builds a client of the
     *      bucket
     * - Then:
     *    - the run failed the record, kept for a list, and ended idle with the file there and the cleanup due; the
     *      construction's sweep deleted the file, and the store's own files stay
     */
    @Test
    fun `a file a kill left staging stays through a headless run, and the next construction sweeps it`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val seeding = sqliteStore(stores)
            val record = earlierRecord("data-1", kind = TransferKind.UPLOAD_DATA)
            seeding.upsert(record)
            seeding.close()
            val harness = ProcessDeathHarness(stores, testScheduler)
            harness.work.enqueue(photos, REPLACE, expedited = false)
            val staging = harness.location().stagingDirectory.apply { mkdirs() }
            val staged = File(staging, "${record.id.value}.data").apply { writeBytes(ByteArray(8)) }

            // When
            val process = harness.start()
            process.fake.start()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            val afterTheRun = process.coordinator.snapshot()
            val stagedAfterTheRun = staged.exists()
            val workAfterTheRun = harness.work.infos(photos).single().state
            process.construct()
            advanceUntilIdle()
            harness.killAll()

            // Then
            afterTheRun.undelivered.single().record.run {
                id shouldBe record.id
                status shouldBe TransferStatus.FAILED
            }
            workAfterTheRun shouldBe SUCCEEDED
            stagedAfterTheRun.shouldBeTrue()
            afterTheRun.cleanup.phase shouldBe "Due"
            staged.exists().shouldBeFalse()
            harness.location().storeFile.exists().shouldBeTrue()
            harness.location().lockFile.exists().shouldBeTrue()
        }

    /**
     * Two clients built for the bucket, one after the other, warm it up once: one load and one PutObject (§5.4's "a
     * warm start loads once", across a restart). Both register before either warm start runs, so the second finds no
     * coordinator and binds nothing; one registered while the load is out binds, and takes the upload
     * (TransferRuntimeTest).
     *
     * - Given: a store holding the upload a killed process saved
     * - When:
     *    - a process builds two clients of the bucket, both registered before either warm start runs
     * - Then:
     *    - the store was loaded once, by the first warm start, and the upload sent once, with the first client's
     *      context
     */
    @Test
    fun `two clients built in the next process warm the bucket up once`() = runTest(timeout = 50.seconds) {
        // Given
        val stores = folder.newFolder()
        val harness = ProcessDeathHarness(stores, testScheduler)
        val first = harness.start()
        first.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
        val upload = first.submitUpload(photo(), key = SAVED_UPLOAD_KEY)
        advanceUntilIdle()
        harness.kill(first)

        // When
        val second = harness.start()
        second.transport.script(PUT, putSucceeds("\"etag-1\""))
        second.construct()
        second.construct(testContext())
        advanceUntilIdle()
        val snapshot = second.coordinator.snapshot()
        harness.killAll()

        // Then
        snapshot.reattach shouldBe Reattach.Done(epoch = 1, loaded = listOf(upload.id))
        second.transport.puts() shouldHaveSize 1
        second.transportContexts.single() shouldBeSameInstanceAs second.context
        snapshot.keptResults.getValue(upload.id).shouldBeInstanceOf<Result.Success<*>>()
    }

    /**
     * A client that lists after the warm start's load binds nothing the load bound: the saved upload keeps the context
     * of the client built first (D50), where Swift's first call binds its own client first.
     *
     * - Given: a store holding the upload a killed process saved
     * - When:
     *    - a process builds two clients of the bucket, whose warm start loads the store while the PutObject waits
     *    - then the second client lists
     * - Then:
     *    - the upload kept the first client's context, and its PutObject was sent with it
     */
    @Test
    fun `a client that lists after the warm start's load leaves the saved upload with the client built first`() =
        runTest(timeout = 50.seconds) {
            // Given
            val stores = folder.newFolder()
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val upload = first.submitUpload(photo(), key = SAVED_UPLOAD_KEY)
            advanceUntilIdle()
            harness.kill(first)

            // When
            val second = harness.start()
            val sent = CompletableDeferred<Unit>()
            second.transport.script(PUT, waitsFor(sent, putSucceeds("\"etag-1\"")))
            val lister = testContext()
            second.construct()
            second.construct(lister)
            advanceUntilIdle()
            second.coordinator.listTransfers(lister).shouldBeSuccess()
            val snapshot = second.coordinator.snapshot()
            sent.complete(Unit)
            advanceUntilIdle()
            harness.killAll()

            // Then
            snapshot.transferContexts.getValue(upload.id) shouldBeSameInstanceAs second.context
            second.transportContexts.single() shouldBeSameInstanceAs second.context
        }
}
