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
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectOutcome
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.perform
import com.amplifyframework.storage.s3.client.internal.machines.DownloadMachine
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.ObjectResponse
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.ETAG_1
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.GET
import com.amplifyframework.storage.s3.client.support.FileDownloadSubmitted
import com.amplifyframework.storage.s3.client.support.ProcessDeathHarness
import com.amplifyframework.storage.s3.client.support.gets
import com.amplifyframework.storage.s3.client.support.objectBytes
import com.amplifyframework.storage.s3.client.support.partialObject
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.resubmitDownload
import com.amplifyframework.storage.s3.client.support.serves
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.submitDownloadFile
import com.amplifyframework.storage.s3.client.support.wholeObject
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.io.File
import java.io.RandomAccessFile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * downloadFile across a process death, with the process-death harness (§7 rule 6) over real SQLite stores and a
 * temporary directory: a process downloads and is killed at an input boundary, and the next rebuilds the transfer
 * from its saved record, as reattach will (§5.15, §5.22): from min(checkpoint, length) with If-Match, from 0 without a
 * pin, from what a stop of its hold run saved, after a 2 s block's cut too, and a `moving` record, pinned or not,
 * completed if its rename was made, a cancel at once included, or moved if it wasn't; a cancel is saved before its
 * stopped attempt reports, so a death then leaves no record to resume.
 */
@OptIn(ExperimentalAmplifyApi::class, ExperimentalCoroutinesApi::class)
class DownloadFileRestartTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val mib = 1024 * 1024
    private val bytes = objectBytes(20 * mib)

    // Answers a GetObject as the SDK transport does with [response], writing [body] a MiB at a time, letting others run
    // between steps; once [before] bytes are in, it waits until cancelled, as a connection a process death ends.
    private fun servesUntilKilled(response: ObjectResponse, body: ByteArray, before: Int): Answer = {
        checkNotNull(counter).respond(response)
        checkNotNull(sink).respond(response)
        var at = 0
        while (at < before) {
            val length = minOf(mib, before - at)
            checkNotNull(sink).write(at.toLong(), body, at, length)
            checkNotNull(counter).add(length.toLong())
            at += length
            yield()
        }
        awaitCancellation()
    }

    // Answers a GetObject with [response] and the first [before] bytes of [body], then blocks through its cancel until
    // [gate] opens, as a read blocked in a socket does until its timeout.
    private fun servesStalled(
        response: ObjectResponse,
        body: ByteArray,
        before: Int,
        gate: CompletableDeferred<Unit>
    ): Answer = {
        checkNotNull(counter).respond(response)
        checkNotNull(sink).respond(response)
        checkNotNull(sink).write(0, body, 0, before)
        checkNotNull(counter).add(before.toLong())
        withContext(NonCancellable) { gate.await() }
        throw CancellationException("The read ended at its timeout.")
    }

    // The one record the store in [directory] holds, read between two processes.
    private suspend fun savedRecord(directory: File): TransferRecord {
        val store = sqliteStore(directory)
        val record = store.load().single().record
        store.close()
        return record
    }

    // A first process that downloads [bytes] into [local] with [response], killed once 12 MiB are in, after its 8 MiB
    // checkpoint; returns the download.
    private suspend fun TestScope.killedAt12MiB(
        harness: ProcessDeathHarness,
        local: File,
        response: ObjectResponse = wholeObject(bytes.size.toLong())
    ): FileDownloadSubmitted {
        val first = harness.start()
        first.transport.script(GET, servesUntilKilled(response, bytes, before = 12 * mib))
        val download = first.submitDownloadFile(local)
        advanceUntilIdle()
        harness.kill(first)
        return download
    }

    @Test
    fun `a download killed mid-body resumes in the next process from its checkpoint, with If-Match`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process killed with 12 MiB of a 20 MiB object in its partial, its checkpoint at 8 MiB
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = killedAt12MiB(harness, local)
            val partialAtTheKill = first.partial.length()
            val record = savedRecord(stores)

            // When: the next process rebuilds it from its record
            val second = harness.start()
            second.transport.script(
                GET,
                serves(partialObject(8L * mib, 20L * mib - 1, 20L * mib), bytes.copyOfRange(8 * mib, 20 * mib))
            )
            val rebuilt = second.resubmitDownload(record)
            val result = rebuilt.operation.result()
            advanceUntilIdle()
            harness.killAll()

            // Then: the record said in progress at the 8 MiB its checkpoint made durable, pinned; the rebuilt download
            // cut its partial to that, asked for the rest with If-Match, and wrote the object, whole
            partialAtTheKill shouldBe 12L * mib
            record.status shouldBe TransferStatus.IN_PROGRESS
            record.bytesTransferred shouldBe 8L * mib
            record.pinnedETag shouldBe ETAG_1
            result.shouldBeSuccess()
            second.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(S3ByteRange.From(8L * mib) to ETAG_1)
            local.readBytes().contentEquals(bytes).shouldBeTrue()
            first.partial.exists().shouldBeFalse()
        }

    @Test
    fun `a download killed after a stop of its hold run resumes in the next process from what the stop saved`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process with 12 MiB of a 20 MiB object in, its checkpoint at 8 MiB, whose hold run
            // WorkManager stops before the process is killed
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(GET, servesUntilKilled(wholeObject(bytes.size.toLong()), bytes, before = 12 * mib))
            first.submitDownloadFile(local)
            advanceUntilIdle()
            val fake = checkNotNull(first.holds)
            val run = fake.start()
            advanceUntilIdle()
            fake.stop(run)
            advanceUntilIdle()
            harness.kill(first)
            val record = savedRecord(stores)

            // When: the next process rebuilds it from its record
            val second = harness.start()
            second.transport.script(
                GET,
                serves(partialObject(12L * mib, 20L * mib - 1, 20L * mib), bytes.copyOfRange(12 * mib, 20 * mib))
            )
            val result = second.resubmitDownload(record).operation.result()
            advanceUntilIdle()
            harness.killAll()

            // Then: the stop saved all 12 MiB, not the 8 its last checkpoint had (§5.9, §5.11), so the rebuilt
            // download asked only for the rest, with If-Match, and wrote the object, whole
            record.status shouldBe TransferStatus.IN_PROGRESS
            record.bytesTransferred shouldBe 12L * mib
            record.pinnedETag shouldBe ETAG_1
            result.shouldBeSuccess()
            second.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(S3ByteRange.From(12L * mib) to ETAG_1)
            local.readBytes().contentEquals(bytes).shouldBeTrue()
        }

    @Test
    fun `a download a 2 s block cut short, killed after a stop of its hold run, resumes from the bytes the cut kept`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process with 12 MiB of a 20 MiB object in, its checkpoint at 8 MiB, and a hold run
            // attached for it
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            first.transport.script(GET, servesUntilKilled(wholeObject(bytes.size.toLong()), bytes, before = 12 * mib))
            val download = first.submitDownloadFile(local)
            advanceUntilIdle()
            val fake = checkNotNull(first.holds)
            val run = fake.start()
            advanceUntilIdle()

            // When: the network is blocked for 2 s, which cuts the GetObject short, and the download waits behind the
            // closed gate; WorkManager then stops the hold run, and the process is killed
            first.coordinator.network(NetworkState(available = true, validated = true, blocked = true, epoch = 1))
            runCurrent()
            advanceTimeBy(2.seconds)
            runCurrent()
            val shownBehindTheBlock = download.handle.snapshot
            fake.stop(run)
            runCurrent()
            harness.kill(first)
            val record = savedRecord(stores)

            // When: the next process rebuilds it from its record
            val second = harness.start()
            second.transport.script(
                GET,
                serves(partialObject(12L * mib, 20L * mib - 1, 20L * mib), bytes.copyOfRange(12 * mib, 20 * mib))
            )
            val result = second.resubmitDownload(record).operation.result()
            advanceUntilIdle()
            harness.killAll()

            // Then: the cut ended the GetObject, uncounted, its 12 MiB kept, and nothing more went out behind the
            // block; the stop saved all 12, not the 8 its last checkpoint had, waiting, pinned (§5.8, §5.9, §5.11), so
            // the rebuilt download asked only for the rest, with If-Match, and wrote the object, whole
            shownBehindTheBlock shouldBe S3TransferProgress(12L * mib, 20L * mib, S3TransferState.WAITING)
            first.transport.calls.single().cancelled.shouldBeTrue()
            record.status shouldBe TransferStatus.WAITING
            record.bytesTransferred shouldBe 12L * mib
            record.pinnedETag shouldBe ETAG_1
            result.shouldBeSuccess()
            second.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(S3ByteRange.From(12L * mib) to ETAG_1)
            local.readBytes().contentEquals(bytes).shouldBeTrue()
        }

    @Test
    fun `a partial cut shorter than its checkpoint between processes resumes from what it holds`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process killed after its 8 MiB checkpoint, whose partial is then cut to 5 MiB
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = killedAt12MiB(harness, local)
            RandomAccessFile(first.partial, "rw").use { it.setLength(5L * mib) }
            val record = savedRecord(stores)

            // When
            val second = harness.start()
            second.transport.script(
                GET,
                serves(partialObject(5L * mib, 20L * mib - 1, 20L * mib), bytes.copyOfRange(5 * mib, 20 * mib))
            )
            val result = second.resubmitDownload(record).operation.result()
            advanceUntilIdle()
            harness.killAll()

            // Then: min(checkpoint, length) is 5 MiB: the one GetObject asked from there, pinned (§5.15)
            result.shouldBeSuccess()
            second.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(S3ByteRange.From(5L * mib) to ETAG_1)
            local.readBytes().contentEquals(bytes).shouldBeTrue()
        }

    @Test
    fun `a partial without a pin starts again from the first byte in the next process`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process killed mid-body of a response with no ETag, which pins nothing
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val harness = ProcessDeathHarness(stores, testScheduler)
            killedAt12MiB(harness, local, wholeObject(bytes.size.toLong(), eTag = null))
            val record = savedRecord(stores)

            // When
            val second = harness.start()
            second.transport.script(GET, serves(wholeObject(bytes.size.toLong(), eTag = null), bytes))
            val result = second.resubmitDownload(record).operation.result()
            advanceUntilIdle()
            harness.killAll()

            // Then: no pin, so no bytes saved, and the next process asked for the whole object, with no If-Match
            record.pinnedETag shouldBe null
            record.bytesTransferred shouldBe 0
            result.shouldBeSuccess()
            second.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(null to null)
            local.readBytes().contentEquals(bytes).shouldBeTrue()
        }

    @Test
    fun `a process killed after the rename, before the terminal write, leaves a moving record the next completes`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process whose rename was made, killed before its result came back (§5.22)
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
            renamed.isCompleted.shouldBeTrue()
            harness.kill(first)
            val record = savedRecord(stores)

            // When: the next process rebuilds it
            val second = harness.start()
            val result = second.resubmitDownload(record).operation.result().shouldBeSuccess().data
            advanceUntilIdle()
            harness.killAll()

            // Then: the record said moving with every byte; its partial is gone and the local file has the record's
            // bytes, so it completed with no request, its item from the record
            record.status shouldBe TransferStatus.MOVING
            record.bytesTransferred shouldBe 1_000
            download.partial.exists().shouldBeFalse()
            second.transport.calls.shouldBeEmpty()
            result.localFile shouldBe local
            result.item.eTag shouldBe ETAG_1
            result.item.size shouldBe 1_000
            local.readBytes().contentEquals(small).shouldBeTrue()
        }

    @Test
    fun `a cancel at once after a renamed download's rebuild waits for its repair, which completes it`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process whose rename was made, killed before its result came back (§5.22)
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start(
                runEffect = { request ->
                    val outcome = perform(request)
                    if (request is EffectRequest.Move) awaitCancellation()
                    outcome
                }
            )
            val small = objectBytes(1_000)
            first.transport.script(GET, serves(wholeObject(1_000), small))
            first.submitDownloadFile(local)
            advanceUntilIdle()
            harness.kill(first)
            val record = savedRecord(stores)

            // When: the next process rebuilds it and cancels it at once, which it hears before its repair has found
            // anything
            val second = harness.start()
            val rebuilt = second.resubmitDownload(record)
            rebuilt.operation.cancel()
            val result = rebuilt.operation.result()
            advanceUntilIdle()
            harness.killAll()

            // Then: the repair is part of the move, which decides (§5.13, §5.15): the rename was made, so the download
            // completed, with no request, and the local file keeps the object the cancel can no longer undo
            record.status shouldBe TransferStatus.MOVING
            result.shouldBeSuccess().data.localFile shouldBe local
            second.transport.calls.shouldBeEmpty()
            local.readBytes().contentEquals(small).shouldBeTrue()
        }

    @Test
    fun `a moving record with no pin whose rename was made completes in the next process, with no request`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process downloading a response with no ETag, whose rename was made, killed before its
            // result came back
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start(
                runEffect = { request ->
                    val outcome = perform(request)
                    if (request is EffectRequest.Move) awaitCancellation()
                    outcome
                }
            )
            val small = objectBytes(1_000)
            first.transport.script(GET, serves(wholeObject(1_000, eTag = null), small))
            val download = first.submitDownloadFile(local)
            advanceUntilIdle()
            harness.kill(first)
            val record = savedRecord(stores)

            // When: the next process rebuilds it
            val second = harness.start()
            val result = second.resubmitDownload(record).operation.result().shouldBeSuccess().data
            advanceUntilIdle()
            harness.killAll()

            // Then: the record said moving with every byte and no pin; every byte was durable at that write, so the
            // gone partial and the local file at the record's bytes complete it, as with a pin (§5.22)
            record.status shouldBe TransferStatus.MOVING
            record.pinnedETag shouldBe null
            record.bytesTransferred shouldBe 1_000
            download.partial.exists().shouldBeFalse()
            second.transport.calls.shouldBeEmpty()
            result.localFile shouldBe local
            local.readBytes().contentEquals(small).shouldBeTrue()
        }

    @Test
    fun `a cancel is saved before its stalled attempt reports, so a process death then leaves nothing to resume`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process downloading into a file that held older bytes, whose GetObject, once 1 MiB is in,
            // stalls through its cancel, as a read blocked in a socket does until its timeout
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4").apply { writeText("an older video") }
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start()
            val stalled = CompletableDeferred<Unit>()
            first.transport.script(GET, servesStalled(wholeObject(bytes.size.toLong()), bytes, mib, stalled))
            val download = first.submitDownloadFile(local)
            advanceUntilIdle()

            // When: it is cancelled, and the process dies before the stopped attempt reports
            download.operation.cancel()
            advanceUntilIdle()
            val stateAtTheKill = download.handle.state
            launch { stalled.complete(Unit) }
            harness.kill(first)
            val record = savedRecord(stores)

            // Then: the cancelled record was saved at the cancel, as Swift saves it, so no rebuild resumes it, and the
            // older file stays; the partial it names is startup cleanup's to delete (§5.18)
            stateAtTheKill shouldBe S3TransferState.IN_PROGRESS
            record.status shouldBe TransferStatus.CANCELLED
            DownloadMachine.rebuilt(record, photos) shouldBe null
            record.partialName shouldBe download.partial.name
            download.partial.exists().shouldBeTrue()
            local.readText() shouldBe "an older video"
        }

    @Test
    fun `a process killed after its moving write, before the rename, leaves a partial the next process moves`() =
        runTest(timeout = 50.seconds) {
            // Given: a first process killed while its rename waits, its moving record saved, its partial whole
            val stores = folder.newFolder()
            val directory = folder.newFolder()
            val local = File(directory, "video.mp4")
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start(
                runEffect = { request ->
                    if (request is EffectRequest.Move) awaitCancellation()
                    perform(request)
                }
            )
            val small = objectBytes(1_000)
            first.transport.script(GET, serves(wholeObject(1_000), small))
            val download = first.submitDownloadFile(local)
            advanceUntilIdle()
            harness.kill(first)
            val record = savedRecord(stores)

            // When
            val second = harness.start()
            val result = second.resubmitDownload(record).operation.result()
            advanceUntilIdle()
            harness.killAll()

            // Then: the partial was still there, so its rename was never made: the next process checked the local file,
            // made the partial durable, saved it as moving and renamed it, with no request
            record.status shouldBe TransferStatus.MOVING
            result.shouldBeSuccess()
            second.transport.calls.shouldBeEmpty()
            local.readBytes().contentEquals(small).shouldBeTrue()
            download.partial.exists().shouldBeFalse()
            directory.list().orEmpty().toList() shouldBe listOf("video.mp4")
        }

    @Test
    fun `a moving record whose partial and local file are both gone starts again from the first byte`() =
        runTest(timeout = 50.seconds) {
            // Given: a moving record left by a renamed download, whose local file is then deleted
            val stores = folder.newFolder()
            val local = File(folder.newFolder(), "video.mp4")
            val harness = ProcessDeathHarness(stores, testScheduler)
            val first = harness.start(
                runEffect = { request ->
                    val outcome: EffectOutcome = perform(request)
                    if (request is EffectRequest.Move) awaitCancellation()
                    outcome
                }
            )
            val small = objectBytes(1_000)
            first.transport.script(GET, serves(wholeObject(1_000), small))
            first.submitDownloadFile(local)
            advanceUntilIdle()
            harness.kill(first)
            local.delete().shouldBeTrue()
            val record = savedRecord(stores)

            // When
            val second = harness.start()
            second.transport.script(GET, serves(wholeObject(1_000), small))
            val result = second.resubmitDownload(record).operation.result()
            advanceUntilIdle()
            harness.killAll()

            // Then: neither file has the bytes, so it asked for the whole object again, still pinned, and wrote it
            result.shouldBeSuccess()
            second.transport.gets.map { it.range to it.ifMatch } shouldBe listOf(null to ETAG_1)
            local.readBytes().contentEquals(small).shouldBeTrue()
        }
}
