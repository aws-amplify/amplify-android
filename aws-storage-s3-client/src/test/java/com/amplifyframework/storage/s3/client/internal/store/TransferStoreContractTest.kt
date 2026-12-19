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
package com.amplifyframework.storage.s3.client.internal.store

import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.support.StoreCloser
import com.amplifyframework.storage.s3.client.support.everyField
import com.amplifyframework.storage.s3.client.support.inCancelledCaller
import com.amplifyframework.storage.s3.client.support.location
import com.amplifyframework.storage.s3.client.support.racing
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.testPart
import com.amplifyframework.storage.s3.client.support.testRecord
import com.amplifyframework.storage.s3.client.support.withConnection
import com.amplifyframework.storage.s3.client.support.withThreads
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import java.io.File
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * The rules every store keeps (plan §5.11): each test but the last runs on an SQLite store that holds its file, an
 * SQLite store that keeps its records in memory because another store held the lock when it opened, and an in-memory
 * store. Swift's TransferStoreContractTests, ported by name where the logic ports.
 */
class TransferStoreContractTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val closer = StoreCloser()
    private val persistentDirectories = mutableMapOf<TransferStore, File>()

    // A fresh store of each kind, named for failure messages, all closed when [block] ends. Real threads (D67).
    private fun eachStore(block: suspend (name: String, store: TransferStore) -> Unit) = runTest(timeout = 50.seconds) {
        try {
            val directory = folder.newFolder()
            val persistent = closer.track(sqliteStore(directory))
            persistent.open() shouldBe StoreMode.Persistent
            persistentDirectories[persistent] = directory
            val lockedDirectory = folder.newFolder()
            val holder = closer.track(sqliteStore(lockedDirectory))
            holder.open() shouldBe StoreMode.Persistent
            val memoryOnly = closer.track(sqliteStore(lockedDirectory))
            memoryOnly.open() shouldBe StoreMode.MemoryOnly(MemoryOnlyReason.HELD_IN_THIS_JVM)
            // Memory-only for its life, even once the holder lets go.
            holder.close()
            listOf(
                "SQLiteTransferStore" to persistent,
                "SQLiteTransferStore, memory-only" to memoryOnly,
                "InMemoryTransferStore" to closer.track(InMemoryTransferStore())
            ).forEach { (name, store) -> withClue(name) { block(name, store) } }
        } finally {
            closer.closeAll()
        }
    }

    @Test
    fun `every field of a record round-trips`() = eachStore { _, store ->
        // Given: a record with every field set, one with only the required ones, and one of each other kind, with a
        // range open at its end, a one-byte range, a disabled stall timeout, a 1 ms interval, and texts of a kind and
        // a status this version doesn't know; and one record for each flag alone, so no two flags can be swapped
        val written = listOf(
            testRecord("required-only", created = 10),
            testRecord(
                "download",
                kind = TransferKind.DOWNLOAD_FILE,
                status = TransferStatus.MOVING,
                created = 20,
                key = ""
            )
                .copy(range = S3ByteRange.From(5), sse = StoredSse.of(S3ServerSideEncryption.AES256)),
            testRecord("data", kind = TransferKind.UPLOAD_DATA, status = TransferStatus.WAITING, created = 30)
                .copy(stallTimeout = S3StallTimeout.Disabled, range = S3ByteRange.Closed(0, 0)),
            testRecord(
                "unknown",
                kind = StoredKind.Unknown("copy"),
                status = StoredStatus.Unknown("archived"),
                created = 40
            )
                .copy(stallTimeout = S3StallTimeout.Interval(1.milliseconds)),
            testRecord("delivered", created = 50).copy(delivered = true),
            testRecord("accelerated", created = 60).copy(accelerate = true),
            testRecord("restarted", kind = TransferKind.DOWNLOAD_FILE, created = 70).copy(restarted = true),
            everyField()
        )

        // When: they are written, newest first, and loaded
        written.reversed().forEach { store.upsert(it).shouldBeTrue() }
        val loaded = store.load()

        // Then: each loads exactly as written, oldest first, with no parts
        loaded.map { it.record } shouldBe written
        loaded.forEach { it.parts shouldBe emptyList() }
    }

    @Test
    fun `every field of a part round-trips, in part-number order`() = eachStore { _, store ->
        // Given: a stored transfer
        store.upsert(testRecord("upload"))

        // When: parts 3, 1 and 2 are written, then part 1 again with another ETag and date
        store.upsertPart(testPart("upload", 3), revision = 2)
        store.upsertPart(testPart("upload", 1), revision = 3)
        store.upsertPart(testPart("upload", 2, eTag = ""), revision = 4)
        store.upsertPart(testPart("upload", 1, eTag = "\"etag-1b\"", updatedAtMs = 5), revision = 5)

        // Then: parts 1, 2 and 3, part 1 as last written
        store.load().single().parts shouldBe listOf(
            testPart("upload", 1, eTag = "\"etag-1b\"", updatedAtMs = 5),
            testPart("upload", 2, eTag = ""),
            testPart("upload", 3)
        )
    }

    @Test
    fun `an upsert at the stored revision or an older one is ignored`() = eachStore { _, store ->
        // Given: a transfer at revision 2
        val stored = testRecord("upload", revision = 2)
        store.upsert(stored)

        // When: it is written again at revision 2 and at revision 1, each with another key
        val equal = store.upsert(testRecord("upload", revision = 2, key = "public/equal.jpg"))
        val older = store.upsert(testRecord("upload", revision = 1, key = "public/older.jpg"))

        // Then
        equal.shouldBeFalse()
        older.shouldBeFalse()
        store.load().map { it.record } shouldBe listOf(stored)
    }

    @Test
    fun `a deleted transfer doesn't come back at a stale revision`() = eachStore { _, store ->
        // Given: a transfer written at revisions 1 and 2, then deleted
        store.upsert(testRecord("upload", revision = 1))
        store.upsert(testRecord("upload", revision = 2))
        val tombstone = store.delete(TransferId("upload"))

        // When: it is written at revision 2, the last one stored, and at revision 3, the tombstone's
        val older = store.upsert(testRecord("upload", revision = 2))
        val equal = store.upsert(testRecord("upload", revision = 3))

        // Then
        tombstone shouldBe 3
        older.shouldBeFalse()
        equal.shouldBeFalse()
        store.load() shouldBe emptyList()
    }

    @Test
    fun `a write newer than a tombstone is taken, and the next delete counts from it`() = eachStore { _, store ->
        // Given: a transfer deleted at revision 2
        store.upsert(testRecord("upload", revision = 1))
        store.delete(TransferId("upload")) shouldBe 2

        // When: it is written at revision 3, then deleted again
        val newer = store.upsert(testRecord("upload", revision = 3))
        val loaded = store.load()
        val tombstone = store.delete(TransferId("upload"))

        // Then
        newer.shouldBeTrue()
        loaded.map { it.record.revision } shouldBe listOf(3)
        tombstone shouldBe 4
    }

    @Test
    fun `a delete leaves its tombstone at the revision after the newest the store held`() = eachStore { _, store ->
        // Given: a transfer at revision 4
        store.upsert(testRecord("upload", revision = 4))

        // When: it is deleted twice, and a transfer the store never held is deleted; then each is written at the
        // revision its last delete returned, and the first again one revision later
        val first = store.delete(TransferId("upload"))
        val second = store.delete(TransferId("upload"))
        val unknown = store.delete(TransferId("never-stored"))
        val atSecond = store.upsert(testRecord("upload", revision = 6))
        val stale = store.upsert(testRecord("never-stored", revision = 1))
        val newer = store.upsert(testRecord("upload", revision = 7))

        // Then: the second delete raised the tombstone to 6, so a write at 6 is refused and one at 7 taken; the unknown
        // transfer's tombstone, at 1, refuses a write at revision 1
        listOf(first, second, unknown) shouldBe listOf(5L, 6L, 1L)
        atSecond.shouldBeFalse()
        stale.shouldBeFalse()
        newer.shouldBeTrue()
    }

    @Test
    fun `a delete removes the transfer's parts`() = eachStore { _, store ->
        // Given: a transfer with two parts
        store.upsert(testRecord("upload"))
        store.upsertPart(testPart("upload", 1), revision = 2)
        store.upsertPart(testPart("upload", 2), revision = 3)

        // When: it is deleted, then written again at a newer revision
        store.delete(TransferId("upload"))
        store.upsert(testRecord("upload", revision = 5))

        // Then
        store.load().map { it.parts } shouldBe listOf(emptyList())
    }

    @Test
    fun `deleteAll deletes each transfer and its parts as delete does, each tombstoned at its next revision`() =
        eachStore { _, store ->
            // Given: a transfer at revision 4 with a part, one at revision 2, and one that isn't deleted
            store.upsert(testRecord("upload", revision = 4))
            store.upsertPart(testPart("upload", 1), revision = 5)
            store.upsert(testRecord("download", revision = 2, kind = TransferKind.DOWNLOAD_FILE, created = 1))
            store.upsert(testRecord("kept", created = 2))

            // When: they and a transfer the store never held are deleted at once, then each is written again at the
            // revision its delete returned
            val revisions = store.deleteAll(listOf("upload", "download", "never-stored").map(::TransferId))
            val refused = listOf(
                store.upsert(testRecord("upload", revision = 6)),
                store.upsert(testRecord("download", revision = 3)),
                store.upsert(testRecord("never-stored", revision = 1))
            )

            // Then: each tombstone is the next revision of its own, so each write at it is refused; the parts went,
            // and the other transfer stays
            revisions shouldBe listOf(6L, 3L, 1L)
            refused shouldBe listOf(false, false, false)
            store.load().map { it.record.id.value } shouldBe listOf("kept")
            store.upsert(testRecord("upload", revision = 7)).shouldBeTrue()
            store.load().first { it.record.id.value == "upload" }.parts shouldBe emptyList()
            store.deleteAll(emptyList()) shouldBe emptyList()
        }

    @Test
    fun `a part is written only for a stored transfer, at a newer revision`() = eachStore { _, store ->
        // Given: a transfer at revision 3, and a deleted transfer
        store.upsert(testRecord("upload", revision = 3))
        store.upsert(testRecord("deleted", revision = 1, created = 1))
        store.delete(TransferId("deleted"))

        // When: parts are written for the first at revisions 3 and 2, for the deleted one at a newer revision, and
        // for one the store never held, each dated later than the transfer
        val written = listOf(
            store.upsertPart(testPart("upload", 1), revision = 3),
            store.upsertPart(testPart("upload", 1), revision = 2),
            store.upsertPart(testPart("deleted", 1), revision = 9),
            store.upsertPart(testPart("never-stored", 1), revision = 1)
        )

        // Then: none is taken, and the transfer keeps its revision, its date and no parts
        written shouldBe listOf(false, false, false, false)
        store.load().map { it.record to it.parts } shouldBe listOf(testRecord("upload", revision = 3) to emptyList())
    }

    @Test
    fun `a part's write gives the transfer its revision and its date`() = eachStore { _, store ->
        // Given: a transfer at revision 1
        store.upsert(testRecord("upload", revision = 1))

        // When: a part is written at revision 2, a later date, then the transfer at revisions 2 and 3
        val part = store.upsertPart(testPart("upload", 1), revision = 2)
        val afterPart = store.load().single().record
        val equal = store.upsert(testRecord("upload", revision = 2, status = TransferStatus.PAUSED))
        val newer = store.upsert(testRecord("upload", revision = 3, status = TransferStatus.PAUSED))

        // Then: the part dated the transfer, which startup cleanup reads its age from
        part.shouldBeTrue()
        afterPart.revision shouldBe 2
        afterPart.updatedAtMs shouldBe testPart("upload", 1).updatedAtMs
        equal.shouldBeFalse()
        newer.shouldBeTrue()
        store.load().single().let {
            it.record.status shouldBe TransferStatus.PAUSED
            it.parts shouldBe listOf(testPart("upload", 1))
        }
    }

    @Test
    fun `another upload ID drops the stored parts, and the same one keeps them`() = eachStore { _, store ->
        // Given: a multipart upload with a part
        val record = testRecord("upload").copy(uploadId = "upload-1")
        store.upsert(record)
        store.upsertPart(testPart("upload", 1), revision = 2)

        // When: it is written with the same upload ID, then with another
        store.upsert(record.copy(revision = 3))
        val sameUpload = store.load().single()
        store.upsert(record.copy(revision = 4, uploadId = "upload-2"))
        val otherUpload = store.load().single()

        // Then
        sameUpload.parts.size shouldBe 1
        otherUpload.parts shouldBe emptyList()
        otherUpload.record.uploadId shouldBe "upload-2"
    }

    @Test
    fun `load returns what a launch still needs, oldest first`() = eachStore { _, store ->
        // Given: a record in each status, delivered or not, with and without an upload to abort; two created at the
        // same time, told apart by sequence, whose IDs sort the other way; and two with the same date and sequence
        // whose IDs sort one way by their UTF-8, as SQLite sorts, and the other by UTF-16 code unit, as Kotlin's
        // String does (U+FFFD > U+D83D)
        fun record(id: String, status: StoredStatus, delivered: Boolean, uploadId: String? = null) =
            testRecord(id, status = status, created = 100).copy(delivered = delivered, uploadId = uploadId)
        val records = listOf(
            record("waiting", TransferStatus.WAITING, delivered = false),
            record("in-progress", TransferStatus.IN_PROGRESS, delivered = true),
            record("moving", TransferStatus.MOVING, delivered = true),
            record("paused", TransferStatus.PAUSED, delivered = false),
            record("completed", TransferStatus.COMPLETED, delivered = false),
            record("completed-delivered", TransferStatus.COMPLETED, delivered = true, uploadId = "upload-1"),
            record("failed-to-abort", TransferStatus.FAILED, delivered = true, uploadId = "upload-2"),
            record("failed-delivered", TransferStatus.FAILED, delivered = true),
            record("cancelled", TransferStatus.CANCELLED, delivered = false),
            record("cancelled-to-abort", TransferStatus.CANCELLED, delivered = true, uploadId = "upload-3"),
            record("cancelled-delivered", TransferStatus.CANCELLED, delivered = true),
            record("unknown-delivered", StoredStatus.Unknown("archived"), delivered = true)
        )
        val later = testRecord("a-sequence-1", created = 50, sequence = 1)
        val earlier = testRecord("z-sequence-0", created = 50, sequence = 0)
        val replacement = testRecord("\uFFFD-replacement", created = 5)
        val emoji = testRecord("\uD83D\uDE00-emoji", created = 5)

        // When: they are written in a shuffled order and loaded
        (records + later + earlier + replacement + emoji).shuffled(Random(16)).forEach { store.upsert(it) }
        val loaded = store.load()

        // Then: not terminal; terminal and not delivered; failed or cancelled with an upload to abort; an unknown
        // status, which might not be terminal; by date, then sequence, then the ID's UTF-8
        loaded.map { it.record.id.value } shouldBe listOf(
            "\uFFFD-replacement",
            "\uD83D\uDE00-emoji",
            "z-sequence-0",
            "a-sequence-1",
            "cancelled",
            "cancelled-to-abort",
            "completed",
            "failed-to-abort",
            "in-progress",
            "moving",
            "paused",
            "unknown-delivered",
            "waiting"
        )
    }

    @Test
    fun `concurrent writers lose nothing`() = eachStore { _, store ->
        // Given / When: 32 threads at once each write a transfer, four of its parts, then the transfer paused
        withThreads(32) { threads ->
            racing(threads, 32) { index ->
                val id = "transfer-$index"
                store.upsert(testRecord(id, revision = 1, created = index.toLong()))
                (1..4).forEach { number -> store.upsertPart(testPart(id, number), revision = 1L + number) }
                store.upsert(testRecord(id, revision = 6, status = TransferStatus.PAUSED, created = index.toLong()))
            }
        }
        val loaded = store.load()

        // Then: every transfer is paused at revision 6 with its four parts, and the file of the store that holds one
        // passes SQLite's integrity check
        loaded.map { it.record.id.value } shouldBe List(32) { "transfer-$it" }
        loaded.forEach {
            it.record.revision shouldBe 6
            it.record.status shouldBe TransferStatus.PAUSED
            it.parts.map { part -> part.number } shouldBe listOf(1, 2, 3, 4)
        }
        persistentDirectories[store]?.let { directory ->
            withConnection(location(directory).storeFile) { connection ->
                connection.prepare("PRAGMA integrity_check").use { statement ->
                    statement.step().shouldBeTrue()
                    statement.getText(0) shouldBe "ok"
                }
            }
        }
    }

    @Test
    fun `racing writes of one transfer keep the newest`() = eachStore { _, store ->
        // Given / When: 64 threads at once write one transfer, each at its own revision, in a shuffled order
        val revisions = (1L..64L).shuffled(Random(64))
        val taken = withThreads(64) { threads ->
            racing(threads, 64) { index ->
                val revision = revisions[index]
                revision.takeIf { store.upsert(testRecord("raced", revision = revision, key = "public/$revision.jpg")) }
            }
        }.filterNotNull()

        // Then: the newest was taken, and is what loads
        taken shouldContain 64L
        store.load().single().record.let {
            it.revision shouldBe 64
            it.key shouldBe "public/64.jpg"
        }
    }

    @Test
    fun `a closed store refuses every call, and closing it again does nothing`() = eachStore { _, store ->
        // Given: a store holding a transfer, closed twice
        store.upsert(testRecord("upload"))
        store.close()
        store.close()

        // When / Then: each call fails, saying the store is closed
        val calls: List<suspend () -> Unit> = listOf(
            { store.open() },
            { store.load() },
            { store.upsert(testRecord("upload", revision = 2)) },
            { store.upsertPart(testPart("upload", 1), revision = 3) },
            { store.delete(TransferId("upload")) }
        )
        calls.forEach { call ->
            val error = shouldThrow<AmplifyS3TransferException> { call() }
            error.message shouldBe "The transfer store is closed."
            error.recoverySuggestion shouldBe
                "The transfer continues, but is not saved, so it won't resume after the app restarts."
        }
    }

    @Test
    fun `a call from a cancelled caller runs to its end, a close included`() = eachStore { _, store ->
        // Given / When: callers cancelled before they call, as cleanup in a finally block after a cancel is; one writes
        // a transfer, and another closes the store
        val written = coroutineScope { inCancelledCaller { store.upsert(testRecord("upload")) } }
        val loaded = store.load().map { it.record.id.value }
        val closed = coroutineScope { inCancelledCaller { store.close() } }

        // Then: both ran, as the in-memory store's calls always do; the store is closed, and a store that held its
        // file let go of it, so the next one takes the file and finds the write
        written shouldBe true
        loaded shouldBe listOf("upload")
        closed shouldBe Unit
        shouldThrow<AmplifyS3TransferException> { store.load() }.message shouldBe "The transfer store is closed."
        persistentDirectories[store]?.let { directory ->
            val next = closer.track(sqliteStore(directory))
            next.open() shouldBe StoreMode.Persistent
            next.load().map { it.record.id.value } shouldBe listOf("upload")
        }
    }

    @Test
    fun `an in-memory store reports the mode it was made with`() = runTest(timeout = 10.seconds) {
        // Given / When / Then
        InMemoryTransferStore().open() shouldBe StoreMode.Persistent
        InMemoryTransferStore(StoreMode.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE)).open() shouldBe
            StoreMode.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE)
    }
}
