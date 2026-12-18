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

import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.store.InMemoryTransferStore
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.store.TransferStore
import com.amplifyframework.storage.s3.client.support.JitteredStore
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.WritesAsEffects
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.testRecord
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/** The FIFO store writer (§5.11): Swift's StoreWriterTests ported, MC 17's pending deletes and SW-C9's control. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreWriterTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val acknowledged = CopyOnWriteArrayList<StoreToken>()
    private val loads = CopyOnWriteArrayList<Pair<Int, LoadResult>>()

    // A writer on a lane of the test's scheduler, as a coordinator makes it, its scope's staging directory [staging]'s.
    private fun TestScope.writer(
        store: TransferStore,
        logger: RecordingLogger = RecordingLogger(),
        staging: () -> File = { error("This test's scope stages nothing.") }
    ) = StoreWriter(
        store = store,
        scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler).limitedParallelism(1)),
        hash16 = photos.hash16,
        logger = logger,
        acknowledge = { acknowledged += it },
        loaded = { epoch, result -> loads += epoch to result },
        stagingDirectory = staging
    )

    private fun token(id: String, write: Long) = StoreToken(TransferId(id), write)

    private fun upsert(id: String, revision: Long) = StoreWriter.Write.Upsert(testRecord(id, revision))

    @Test
    fun `writes apply in the order they were enqueued, so none brings a deleted record back`() =
        runTest(timeout = 10.seconds) {
            // Given: a writer over an in-memory store whose every write waits a seeded jitter first
            val store = InMemoryTransferStore()
            val writer = writer(JitteredStore(store, Random(9)))

            // When: 100 transfers each enqueue an upsert at revision 1, one at revision 2, and a delete, all at once
            var number = 0L
            repeat(100) { index ->
                val id = "transfer-$index"
                listOf(upsert(id, 1), upsert(id, 2), StoreWriter.Write.Delete).forEach { write ->
                    writer.enqueue(write, token(id, ++number)) shouldBe true
                }
            }
            writer.flush()

            // Then: every write was acknowledged, in enqueue order, and the store holds no record
            acknowledged.map { it.write } shouldBe (1L..300L).toList()
            store.load().shouldBeEmpty()
        }

    @Test
    fun `a load reads the store in order with the writes`() = runTest(timeout = 10.seconds) {
        // Given
        val store = InMemoryTransferStore()
        val writer = writer(store)

        // When: a record is written, the store is loaded, and another record is written
        writer.enqueue(upsert("a", 1), token("a", 1))
        writer.load(epoch = 1)
        writer.enqueue(upsert("b", 1), token("b", 2))
        writer.flush()

        // Then: the load has the first record alone; the store then holds both
        loads.single().first shouldBe 1
        loads.single().second.shouldBeInstanceOf<LoadResult.Records>().transfers.map { it.record.id.value } shouldBe
            listOf("a")
        store.load().map { it.record.id.value } shouldBe listOf("a", "b")
    }

    @Test
    fun `a load gives no records of earlier launches from a memory-only store, or one it can't open or read`() =
        runTest(timeout = 10.seconds) {
            // Given: a memory-only store holding a record, a store that can't be opened, and one that can't be read
            val memoryOnly = InMemoryTransferStore(StoreMode.MemoryOnly(MemoryOnlyReason.HELD_IN_THIS_JVM))
            memoryOnly.upsert(testRecord("a"))
            val stores = listOf(
                memoryOnly,
                RecordingTransferStore(failing = { it == "open" }),
                RecordingTransferStore(failing = { it == "load" })
            )

            // When: each is loaded
            stores.forEachIndexed { index, store ->
                writer(store).run {
                    load(epoch = index)
                    flush()
                }
            }

            // Then: memory-only for the first, with its reason; out of reach for the others, with the store's error
            loads.map { it.first } shouldBe listOf(0, 1, 2)
            loads[0].second shouldBe LoadResult.MemoryOnly(MemoryOnlyReason.HELD_IN_THIS_JVM)
            loads.drop(1).forEach {
                it.second.shouldBeInstanceOf<LoadResult.Unreadable>().error.message shouldBe
                    "The test store failed on purpose."
            }
        }

    @Test
    fun `a load reads the staging directory only for an unfinished uploadData naming its copy`() =
        runTest(timeout = 10.seconds) {
            // Given: stores each holding one record: an uploadFile with a staged name, a finished uploadData, an
            // unfinished one naming no copy, and one naming its copy, over writers that count their reads of the
            // staging directory; then the last record over a writer whose read throws
            val directory = folder.newFolder()
            val unfinished = testRecord("data", kind = TransferKind.UPLOAD_DATA).copy(stagedName = "data.data")
            val records = listOf(
                testRecord("file").copy(stagedName = "file.data"),
                unfinished.copy(status = TransferStatus.COMPLETED),
                unfinished.copy(stagedName = null),
                unfinished
            )
            val reads = AtomicInteger()
            val logger = RecordingLogger()

            // When: each is loaded
            records.forEachIndexed { index, record ->
                val store = InMemoryTransferStore().apply { upsert(record) }
                writer(store) { directory.also { reads.incrementAndGet() } }.run {
                    load(epoch = index)
                    flush()
                }
            }
            val throwing = InMemoryTransferStore().apply { upsert(unfinished) }
            writer(throwing, logger) { error("No directory.") }.run {
                load(epoch = 4)
                flush()
            }

            // Then: only the record naming its copy had the directory read, once, which its load carries; the read
            // that threw loads the records with no directory, and logs only the scope and the error's class
            reads.get() shouldBe 1
            loads.map { it.second.shouldBeInstanceOf<LoadResult.Records>().stagingDirectory } shouldBe
                listOf(null, null, null, directory, null)
            loads.map { result -> (result.second as LoadResult.Records).transfers.map { it.record.id.value } } shouldBe
                listOf(listOf("file"), listOf("data"), listOf("data"), listOf("data"), listOf("data"))
            logger.messages shouldBe listOf(
                LogLevel.Debug to "The writer of store ${photos.hash16} could not read its staging directory, on " +
                    "java.lang.IllegalStateException."
            )
        }

    @Test
    fun `a failed write leaves its transfer memory-only, its record deleted and its later writes skipped`() =
        runTest(timeout = 10.seconds) {
            // Given: a store that fails transfer b's upsert at revision 2
            val store = RecordingTransferStore(failing = { it == "upsert b 2 in_progress" })
            val writer = writer(store)

            // When: a and b are written at revision 1, b at 2 and 3, and a at 2
            listOf("a" to 1L, "b" to 1L, "b" to 2L, "b" to 3L, "a" to 2L).forEachIndexed { index, (id, revision) ->
                writer.enqueue(upsert(id, revision), token(id, index + 1L))
            }
            writer.flush()

            // Then: b's failure deleted b, b's later write never reached the store, a was saved, and every write was
            // acknowledged in order
            store.log shouldBe listOf(
                "upsert a 1 in_progress",
                "upsert b 1 in_progress",
                "upsert b 2 in_progress",
                "delete b",
                "upsert a 2 in_progress"
            )
            acknowledged.map { it.write } shouldBe listOf(1L, 2L, 3L, 4L, 5L)
            store.stored.map { it.record.id.value to it.record.revision } shouldBe listOf("a" to 2L)
        }

    @Test
    fun `a failed delete is retried before its transfer's later writes, after a write that succeeds, and at close`() =
        runTest(timeout = 10.seconds) {
            // Given: three stores that fail b's second upsert and b's first deletes, as a full disk would until it
            // has room again: two deletes for the first two, so a retry fails too, one for the third
            fun store(failingDeletes: Int): RecordingTransferStore {
                var deletes = 0
                return RecordingTransferStore(
                    failing = { line ->
                        line == "upsert b 2 in_progress" || line == "delete b" && ++deletes <= failingDeletes
                    }
                )
            }
            val laterWrites = store(failingDeletes = 2)
            val otherSuccess = store(failingDeletes = 2)
            val atClose = store(failingDeletes = 1)

            // When: in each, b is written at revisions 1 and 2, so its record stays when its delete fails too; then b
            // writes twice more; a writes; or the writer closes
            listOf(laterWrites, otherSuccess, atClose).forEach { store ->
                writer(store).run {
                    enqueue(upsert("b", 1), token("b", 1))
                    enqueue(upsert("b", 2), token("b", 2))
                    when (store) {
                        laterWrites -> {
                            enqueue(upsert("b", 3), token("b", 3))
                            enqueue(upsert("b", 4), token("b", 4))
                        }
                        otherSuccess -> {
                            enqueue(upsert("a", 1), token("a", 3))
                            enqueue(upsert("a", 2), token("a", 4))
                        }
                    }
                    flush()
                    if (store == atClose) close()
                }
            }

            // Then: b's stale record was deleted at its last try in each, so no later launch finds it (MC 17)
            laterWrites.log shouldBe listOf(
                "upsert b 1 in_progress",
                "upsert b 2 in_progress",
                "delete b",
                "delete b",
                "delete b"
            )
            otherSuccess.log shouldBe listOf(
                "upsert b 1 in_progress",
                "upsert b 2 in_progress",
                "delete b",
                "upsert a 1 in_progress",
                "delete b",
                "upsert a 2 in_progress",
                "delete b"
            )
            atClose.log shouldBe listOf(
                "upsert b 1 in_progress",
                "upsert b 2 in_progress",
                "delete b",
                "delete b",
                "close"
            )
            listOf(laterWrites, otherSuccess, atClose).forEach { store ->
                withClue(store.log) { store.stored.none { it.record.id.value == "b" } shouldBe true }
            }
        }

    @Test
    fun `close finishes the queued writes, then closes the store, and refuses later items`() =
        runTest(timeout = 10.seconds) {
            // Given: a writer with a write queued
            val store = RecordingTransferStore()
            val writer = writer(store)
            writer.enqueue(upsert("a", 1), token("a", 1))

            // When
            writer.close()

            // Then: the write was saved before the store closed; later items are refused, and a flush returns at once
            store.log shouldBe listOf("upsert a 1 in_progress", "close")
            writer.enqueue(StoreWriter.Write.Delete, token("a", 2)).shouldBeFalse()
            writer.load(epoch = 1).shouldBeFalse()
            writer.flush()
            acknowledged.map { it.write } shouldBe listOf(1L)
        }

    @Test
    fun `a halt drops the queued items and closes the store`() = runTest(timeout = 10.seconds) {
        // Given: a writer with two writes and a load queued, none run yet
        val store = RecordingTransferStore()
        val writer = writer(store)
        writer.enqueue(upsert("a", 1), token("a", 1))
        writer.load(epoch = 1)
        writer.enqueue(upsert("b", 1), token("b", 2))

        // When
        writer.halt()
        writer.awaitHalt()

        // Then: none of them ran, nothing was acknowledged, and the store was closed
        store.log shouldBe listOf("close")
        acknowledged.shouldBeEmpty()
        loads.shouldBeEmpty()
    }

    @Test
    fun `a halt while a write runs lets it end, and drops the items queued behind it and the pending deletes`() =
        runTest(timeout = 10.seconds) {
            // Given: a store that fails b's second write and its delete, so b's delete is pending, and that holds a's
            // write at a gate even through a cancellation, as a SQLite call runs to its end once made
            val gate = CompletableDeferred<Unit>()
            val store = RecordingTransferStore(failing = { it == "upsert b 2 in_progress" || it == "delete b" })
            store.shielded = true
            store.holding = { line -> gate.takeIf { line == "upsert a 1 in_progress" } }
            val writer = writer(store)
            writer.enqueue(upsert("b", 1), token("b", 1))
            writer.enqueue(upsert("b", 2), token("b", 2))
            writer.enqueue(upsert("a", 1), token("a", 3))
            writer.enqueue(upsert("c", 1), token("c", 4))
            writer.load(epoch = 1)
            runCurrent()

            // When: the writer halts while a's write waits, and then that write ends
            writer.halt()
            gate.complete(Unit)
            writer.awaitHalt()

            // Then: a's write was made, as a write in flight at a process death may be; nothing queued after it ran,
            // and b's pending delete got no try after the halt, as no write follows a death
            store.log shouldBe listOf(
                "upsert b 1 in_progress",
                "upsert b 2 in_progress",
                "delete b",
                "upsert a 1 in_progress",
                "close"
            )
            loads.shouldBeEmpty()
        }

    @Test
    fun `a halt while a load opens the store lets the open end, and the load reads nothing after it`() =
        runTest(timeout = 10.seconds) {
            // Given: a store that holds its open at a gate even through a cancellation, as SQLite's open runs to its
            // end once made, and a load waiting there
            val gate = CompletableDeferred<Unit>()
            val store = RecordingTransferStore()
            store.shielded = true
            store.holding = { line -> gate.takeIf { line == "open" } }
            val writer = writer(store)
            writer.load(epoch = 1)
            runCurrent()

            // When: the writer halts while the open waits, and then the open ends
            writer.halt()
            gate.complete(Unit)
            writer.awaitHalt()

            // Then: the open was made, but not the load's second store call, and no load came back, as a load under
            // way at a process death reads nothing more
            store.log shouldBe listOf("open", "close")
            loads.shouldBeEmpty()
        }

    @Test
    fun `a halt of an idle writer makes no store call, not even its pending delete's`() =
        runTest(timeout = 10.seconds) {
            // Given: a writer whose lane runs each task at once on the thread that dispatches it, as a woken IO worker
            // that runs before the halting thread's next statement would; its store fails b's second write and b's
            // first delete, so b's delete is pending while the writer waits for its next item
            var deletes = 0
            val store = RecordingTransferStore(
                failing = { it == "upsert b 2 in_progress" || it == "delete b" && ++deletes == 1 }
            )
            val immediate = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
            }
            val writer = StoreWriter(
                store = store,
                scope = CoroutineScope(SupervisorJob() + immediate),
                hash16 = photos.hash16,
                logger = RecordingLogger(),
                acknowledge = { acknowledged += it },
                loaded = { epoch, result -> loads += epoch to result }
            )
            writer.enqueue(upsert("b", 1), token("b", 1))
            writer.enqueue(upsert("b", 2), token("b", 2))
            val beforeHalt = store.log

            // When
            writer.halt()
            val atHalt = store.log
            writer.awaitHalt()

            // Then: the halt woke the writer cancelled, so it made no store call, b's retry included, as a death makes
            // none; only the close followed
            beforeHalt shouldBe listOf("upsert b 1 in_progress", "upsert b 2 in_progress", "delete b")
            atHalt shouldBe beforeHalt
            store.log shouldBe beforeHalt + "close"
        }

    @Test
    fun `a flush returns once the writer halts, though the halt drops its item`() = runTest(timeout = 10.seconds) {
        // Given: a writer whose store holds a's write, and a flush queued behind it
        val gate = CompletableDeferred<Unit>()
        val store = RecordingTransferStore()
        store.holding = { line -> gate.takeIf { line == "upsert a 1 in_progress" } }
        val writer = writer(store)
        writer.enqueue(upsert("a", 1), token("a", 1))
        val flushed = launch { writer.flush() }
        runCurrent()

        // When: the writer halts, which cancels the held write and drops the flush's item
        writer.halt()
        writer.awaitHalt()
        advanceUntilIdle()

        // Then: the flush returned, with nothing written
        flushed.isCompleted shouldBe true
        store.writes.shouldBeEmpty()
    }

    @Test
    fun `a halt while a write runs drops the file deletes queued behind it`() = runTest(timeout = 10.seconds) {
        // Given: a store that holds a's write at a gate through a cancellation, and, queued behind it, the delete of a
        // file a finished transfer leaves
        val gate = CompletableDeferred<Unit>()
        val store = RecordingTransferStore()
        store.shielded = true
        store.holding = { line -> gate.takeIf { line == "upsert a 1 in_progress" } }
        val file = folder.newFile("staged.data")
        val writer = writer(store)
        writer.enqueue(upsert("a", 1), token("a", 1))
        writer.deleteFiles(TransferId("b"), listOf(file))
        runCurrent()

        // When: the writer halts while a's write waits, and then that write ends
        writer.halt()
        gate.complete(Unit)
        writer.awaitHalt()

        // Then: a's write was made, and the file, whose delete was queued behind it, is still there
        store.log shouldBe listOf("upsert a 1 in_progress", "close")
        file.exists() shouldBe true
    }

    @Test
    fun `an Error from the store or a file's delete costs its item alone, and one from a load makes it unreadable`() =
        runTest(timeout = 10.seconds) {
            // Given: a store that throws an OutOfMemoryError at its load and at b's first write, as a store short of
            // heap would, and a file whose delete throws one too
            val store = RecordingTransferStore(
                failing = { it == "load" || it == "upsert b 1 in_progress" },
                failure = { OutOfMemoryError("The test store ran out on purpose.") }
            )
            val file = object : File(folder.root, "staged.data") {
                override fun delete(): Boolean = throw OutOfMemoryError("The test file ran out on purpose.")
            }
            val writer = writer(store)

            // When: the store is loaded, a and b are written, the file is deleted, then a is written again
            writer.load(epoch = 1)
            writer.enqueue(upsert("a", 1), token("a", 1))
            writer.enqueue(upsert("b", 1), token("b", 2))
            writer.deleteFiles(TransferId("c"), listOf(file))
            writer.enqueue(upsert("a", 2), token("a", 3))
            writer.flush()

            // Then: the load came back unreadable; b runs unsaved, its record deleted; the writer went on, saving a,
            // and acknowledged every write
            loads.single().second.shouldBeInstanceOf<LoadResult.Unreadable>().error.message shouldBe
                "The transfer store's records could not be read."
            store.log shouldBe listOf(
                "open",
                "load",
                "upsert a 1 in_progress",
                "upsert b 1 in_progress",
                "delete b",
                "upsert a 2 in_progress"
            )
            acknowledged.map { it.write } shouldBe listOf(1L, 2L, 3L)
            store.stored.map { it.record.id.value to it.record.revision } shouldBe listOf("a" to 2L)
        }

    @Test
    fun `a delete write that fails is retried after a later write that succeeds, and at close`() =
        runTest(timeout = 10.seconds) {
            // Given: two stores whose first delete of a fails, as a busy store's would
            fun store(): RecordingTransferStore {
                var deletes = 0
                return RecordingTransferStore(failing = { line -> line == "delete a" && ++deletes == 1 })
            }
            val afterSuccess = store()
            val atClose = store()

            // When: in each, a is written and then deleted; then b is written, or the writer closes
            listOf(afterSuccess, atClose).forEach { store ->
                writer(store).run {
                    enqueue(upsert("a", 1), token("a", 1))
                    enqueue(StoreWriter.Write.Delete, token("a", 2))
                    if (store == afterSuccess) enqueue(upsert("b", 1), token("b", 3))
                    flush()
                    if (store == atClose) close()
                }
            }

            // Then: a's delete was tried again in each, so a's record is gone (MC 17)
            afterSuccess.log shouldBe listOf("upsert a 1 in_progress", "delete a", "upsert b 1 in_progress", "delete a")
            atClose.log shouldBe listOf("upsert a 1 in_progress", "delete a", "delete a", "close")
            listOf(afterSuccess, atClose).forEach { store ->
                withClue(store.log) { store.stored.none { it.record.id.value == "a" } shouldBe true }
            }
        }

    @Test
    fun `a store that holds its file forgets an earlier process's tombstones before the first write`() =
        runBlocking<Unit> {
            // Given: a store's file holding the tombstone of a transfer deleted at revision 2, which refuses revision 1
            val directory = folder.newFolder()
            val earlier = sqliteStore(directory)
            earlier.upsert(testRecord("deleted", revision = 1))
            earlier.delete(TransferId("deleted"))
            earlier.upsert(testRecord("deleted", revision = 1)) shouldBe false
            earlier.close()

            // When: a writer over a new store of the file writes the transfer at revision 1, then loads
            val writer = StoreWriter(
                store = sqliteStore(directory),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)),
                hash16 = photos.hash16,
                logger = RecordingLogger(),
                acknowledge = { acknowledged += it },
                loaded = { epoch, result -> loads += epoch to result }
            )
            writer.enqueue(upsert("deleted", 1), token("deleted", 1))
            writer.load(epoch = 1)
            writer.close()

            // Then: the write was taken, since the open purged the tombstone first
            loads.single().second.shouldBeInstanceOf<LoadResult.Records>().transfers.map { it.record.id.value } shouldBe
                listOf("deleted")
        }

    @Test
    fun `writes run as effects resurrect deletes in most of 2,000 jittered runs, and the FIFO writer in none`() =
        runTest(timeout = 50.seconds) {
            // Given: in each seeded run, four transfers that each write revision 1, then 2, then delete, interleaved in
            // a random order that keeps each transfer's own, over stores whose every write waits a seeded jitter
            var modelRuns = 0
            var writerRuns = 0
            repeat(RUNS) { seed ->
                val random = Random(seed)
                val writes = interleaved(random)
                val jitter = random.nextInt()

                // When: the negative control runs each write as an effect of its own, all at once; the writer is given
                // them all at once too, so the jitter lands every write of either at any point between the others
                val modelStore = InMemoryTransferStore()
                val model = WritesAsEffects(JitteredStore(modelStore, Random(jitter)), this)
                writes.forEach { (id, write) -> model.enqueue(write, TransferId(id)) }
                advanceUntilIdle()
                if (modelStore.load().isNotEmpty()) modelRuns += 1

                val writerStore = InMemoryTransferStore()
                val writer = writer(JitteredStore(writerStore, Random(jitter)))
                writes.forEachIndexed { index, (id, write) -> writer.enqueue(write, token(id, index + 1L)) }
                writer.flush()
                if (writerStore.load().isNotEmpty()) writerRuns += 1
                writer.close()
            }

            // Then: about four runs in five resurrect a record under the control, since a transfer's delete lands
            // first in one order of three; none does under the writer
            modelRuns shouldBeGreaterThan RUNS / 2
            writerRuns shouldBe 0
        }

    @Test
    fun `a batched delete is one store call, acknowledged once, in order with the writes`() =
        runTest(timeout = 10.seconds) {
            // Given: a store holding three transfers
            val store = RecordingTransferStore()
            store.seed(testRecord("a"), testRecord("b", created = 1), testRecord("c", created = 2))
            val writer = writer(store)

            // When: an upsert, a batch of two deletes, and another upsert
            writer.enqueue(upsert("c", 2), token("c", 1))
            writer.enqueue(StoreWriter.Write.DeleteAll(listOf(TransferId("a"), TransferId("b"))), token("a", 2))
            writer.enqueue(upsert("c", 3), token("c", 3))
            writer.flush()

            // Then: one call for the batch, between the upserts, and one acknowledgement each
            store.writes shouldBe listOf("upsert c 2 in_progress", "delete-all a b", "upsert c 3 in_progress")
            acknowledged.map { it.write } shouldBe listOf(1L, 2L, 3L)
            store.stored.map { it.record.id.value } shouldBe listOf("c")
        }

    @Test
    fun `a batched delete that fails deletes each alone, and keeps the one that fails pending`() =
        runTest(timeout = 10.seconds) {
            // Given: a store whose batched deletes fail, and whose first delete of b fails too
            val store = RecordingTransferStore()
            store.seed(testRecord("a"), testRecord("b", created = 1), testRecord("c", created = 2))
            var failsB = true
            store.failing =
                { line -> line.startsWith("delete-all") || (line == "delete b" && failsB.also { failsB = false }) }
            val writer = writer(store)

            // When: the three are deleted at once, then another transfer is written
            writer.enqueue(StoreWriter.Write.DeleteAll(listOf("a", "b", "c").map(::TransferId)), token("a", 1))
            writer.enqueue(upsert("d", 1), token("d", 2))
            writer.flush()

            // Then: each went alone once the batch failed, and b again once the next write succeeded
            store.writes shouldBe listOf(
                "delete-all a b c",
                "delete a",
                "delete b",
                "delete c",
                "upsert d 1 in_progress",
                "delete b"
            )
            store.stored.map { it.record.id.value } shouldBe listOf("d")
            acknowledged.map { it.write } shouldBe listOf(1L, 2L)
        }

    @Test
    fun `a batched delete skips a transfer its failed write deleted, and retries one whose delete is pending`() =
        runTest(timeout = 10.seconds) {
            // Given: two transfers whose upserts fail; the delete after x's fails too, and y's succeeds
            val store = RecordingTransferStore()
            var failsDelete = true
            store.failing = { line ->
                line.startsWith("upsert") || (line == "delete x" && failsDelete.also { failsDelete = false })
            }
            val writer = writer(store)
            writer.enqueue(upsert("x", 1), token("x", 1))
            writer.enqueue(upsert("y", 1), token("y", 2))

            // When: both are deleted at once
            writer.enqueue(StoreWriter.Write.DeleteAll(listOf(TransferId("x"), TransferId("y"))), token("x", 3))
            writer.flush()

            // Then: the batch held x alone, whose delete was pending; y's record was already gone
            store.writes shouldBe listOf(
                "upsert x 1 in_progress",
                "delete x",
                "upsert y 1 in_progress",
                "delete y",
                "delete-all x"
            )
        }

    @Test
    fun `a read for startup cleanup's re-run comes to its own callback, in order with the writes`() =
        runTest(timeout = 10.seconds) {
            // Given: a writer whose re-run reads are recorded apart from its loads
            val store = InMemoryTransferStore()
            val reads = CopyOnWriteArrayList<Pair<Int, LoadResult>>()
            val writer = StoreWriter(
                store = store,
                scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler).limitedParallelism(1)),
                hash16 = photos.hash16,
                logger = RecordingLogger(),
                acknowledge = { acknowledged += it },
                loaded = { epoch, result -> loads += epoch to result },
                reread = { run, result -> reads += run to result }
            )

            // When: a record is written, the store is read for run 3, and another record is written
            writer.enqueue(upsert("a", 1), token("a", 1))
            writer.read(run = 3)
            writer.enqueue(upsert("b", 1), token("b", 2))
            writer.flush()

            // Then: the read had the first record alone, and no load came
            reads.single().first shouldBe 3
            reads.single().second.shouldBeInstanceOf<LoadResult.Records>().transfers.map { it.record.id.value } shouldBe
                listOf("a")
            loads.shouldBeEmpty()
        }

    @Test
    fun `files to delete given as a function are found when their turn comes, and one that throws costs its item`() =
        runTest(timeout = 10.seconds) {
            // Given: a store that holds a's write at a gate, and behind it the delete of a file found only then, the
            // delete of files whose finding throws, and b's write
            val gate = CompletableDeferred<Unit>()
            val store = RecordingTransferStore()
            store.holding = { line -> gate.takeIf { line == "upsert a 1 in_progress" } }
            val file = folder.newFile("a.data")
            var found = 0
            val writer = writer(store)
            writer.enqueue(upsert("a", 1), token("a", 1))
            writer.deleteFiles(TransferId("a")) {
                found += 1
                listOf(file)
            }
            writer.deleteFiles(TransferId("c")) { error("The test's files can't be found.") }
            writer.enqueue(upsert("b", 1), token("b", 2))

            // When: the writer reaches a's held write
            runCurrent()

            // Then: the file wasn't looked for yet, and is there
            found shouldBe 0
            file.exists() shouldBe true

            // When: a's write goes
            gate.complete(Unit)
            writer.flush()

            // Then: the file was found once, after a's write, and went; the throw cost only its own item
            found shouldBe 1
            file.exists().shouldBeFalse()
            store.writes shouldBe listOf("upsert a 1 in_progress", "upsert b 1 in_progress")
            acknowledged.map { it.write } shouldBe listOf(1L, 2L)
        }

    // Four transfers' upsert 1, upsert 2 and delete, in a random interleaving that keeps each transfer's order.
    private fun interleaved(random: Random): List<Pair<String, StoreWriter.Write>> {
        val pending = List(4) { index ->
            val id = "transfer-$index"
            ArrayDeque(listOf(id to upsert(id, 1), id to upsert(id, 2), id to StoreWriter.Write.Delete))
        }
        return buildList {
            while (pending.any { it.isNotEmpty() }) add(pending.filter { it.isNotEmpty() }.random(random).removeFirst())
        }
    }

    private companion object {
        const val RUNS = 2_000
    }
}
