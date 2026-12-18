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

import androidx.sqlite.execSQL
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.support.ForkedLock
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.StoreCloser
import com.amplifyframework.storage.s3.client.support.TestDriver
import com.amplifyframework.storage.s3.client.support.everyField
import com.amplifyframework.storage.s3.client.support.location
import com.amplifyframework.storage.s3.client.support.namedRow
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.rows
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.testPart
import com.amplifyframework.storage.s3.client.support.testRecord
import com.amplifyframework.storage.s3.client.support.withConnection
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.io.RandomAccessFile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/** The SQLite store's own rules: its files, its row format, its settings, its lock and its failures (plan §5.11). */
class SQLiteTransferStoreTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val closer = StoreCloser()
    private val logger = RecordingLogger()
    private val hash = "7854079d79d63ca3"

    // Real threads and files (D67).
    private fun test(block: suspend () -> Unit): TestResult = runTest(timeout = 50.seconds) {
        try {
            block()
        } finally {
            closer.closeAll()
        }
    }

    private fun store(directory: File, scope: ScopeKey = photos, driver: TestDriver = TestDriver()) =
        closer.track(sqliteStore(directory, scope, logger = logger, driver = driver))

    private fun warnings() = logger.messages.filter { it.first == LogLevel.Warn }.map { it.second }

    @Test
    fun `nothing is created before the first call, which makes only the store, its lock and SQLite's files`() = test {
        // Given: a store whose directory doesn't exist
        val directory = File(folder.root, "amplify-s3")
        var asked = 0
        val store = closer.track(
            SQLiteTransferStore(
                photos,
                directory = { directory.also { asked++ } },
                lane = Dispatchers.IO.limitedParallelism(1),
                logger = logger
            )
        )
        val before = directory.exists()

        // When
        val loaded = store.load()

        // Then: the directory was asked for once, at the open
        before.shouldBeFalse()
        asked shouldBe 1
        loaded.shouldBeEmpty()
        val names = directory.list().orEmpty().toSet()
        val file = "awss3transfer_$hash.db"
        names.filterNot { it == "$file-wal" || it == "$file-shm" } shouldContainExactlyInAnyOrder
            listOf(file, "$file.lock")
    }

    @Test
    fun `a new store has the schema, WAL, version 1 and its scope's meta row in NFD`() = test {
        // Given: a store of a bucket spelled with a composed é
        val directory = folder.newFolder()
        val scope = ScopeKey.of("caf\u00E9", "us-east-1")

        // When
        store(directory, scope).open() shouldBe StoreMode.Persistent

        // Then: version 1, in WAL, with the plan's tables and index, and a meta row with the NFD bucket
        withConnection(location(directory, scope).storeFile) { connection ->
            connection.queryText("PRAGMA journal_mode") shouldBe "wal"
            connection.queryLong("PRAGMA user_version") shouldBe 1
            connection.rows("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name").flatten() shouldBe
                listOf("meta", "parts", "tombstones", "transfers")
            connection.rows(
                "SELECT name, tbl_name, sql IS NOT NULL FROM sqlite_master WHERE type = 'index' AND sql IS NOT NULL"
            ) shouldBe
                listOf(listOf("transfers_by_age", "transfers", 1L))
            connection.rows("SELECT id, schema_version, bucket, region FROM meta") shouldBe
                listOf(listOf(1L, 1L, "cafe\u0301", "us-east-1"))
        }
    }

    @Test
    fun `the schema is pinned, every column's name, type, nullability and default included`() = test {
        // Given / When: a new store
        val directory = folder.newFolder()
        store(directory).open()

        // Then: schema v1 as the plan writes it, and the writer's columns, in order, are the table's
        withConnection(location(directory).storeFile) { connection ->
            val transfers = connection.rows(
                "SELECT name, type, \"notnull\", dflt_value, pk FROM pragma_table_info('transfers')"
            )
                .map { (name, type, notNull, default, pk) ->
                    listOfNotNull(
                        name,
                        type,
                        "NOT NULL".takeIf {
                            notNull == 1L
                        },
                        default?.let { "DEFAULT $it" },
                        "PK".takeIf {
                            pk !=
                                0L
                        }
                    )
                        .joinToString(" ")
                }
            transfers shouldBe listOf(
                "id TEXT NOT NULL PK",
                "revision INTEGER NOT NULL",
                "sequence INTEGER NOT NULL",
                "kind TEXT NOT NULL",
                "status TEXT NOT NULL",
                "delivered INTEGER NOT NULL DEFAULT 0",
                "object_key BLOB NOT NULL",
                "created_at_ms INTEGER NOT NULL",
                "updated_at_ms INTEGER NOT NULL",
                "content_type TEXT",
                "metadata_json TEXT NOT NULL DEFAULT '{}'",
                "sse_algorithm TEXT",
                "sse_kms_key_id TEXT",
                "accelerate INTEGER NOT NULL DEFAULT 0",
                "stall_timeout_ms INTEGER",
                "local_path TEXT",
                "partial_name TEXT",
                "staged_name TEXT",
                "source_size INTEGER",
                "source_mtime_ns INTEGER",
                "source_ctime_ns INTEGER",
                "source_inode INTEGER",
                "source_dev INTEGER",
                "range_first INTEGER",
                "range_last INTEGER",
                "pinned_etag TEXT",
                "restarted INTEGER NOT NULL DEFAULT 0",
                "bytes_transferred INTEGER NOT NULL DEFAULT 0",
                "total_bytes INTEGER",
                "upload_id TEXT",
                "part_size INTEGER",
                "result_etag TEXT",
                "result_version_id TEXT",
                "result_last_modified_ms INTEGER",
                "result_size INTEGER",
                "result_content_type TEXT",
                "result_metadata_json TEXT",
                "last_error_json TEXT",
                "client_tag TEXT"
            )
            transfers.map { it.substringBefore(' ') } shouldBe TransferStoreRows.columns(everyField()).map { it.first }
            connection.rows("SELECT name, type, \"notnull\", pk FROM pragma_table_info('parts')") shouldBe listOf(
                listOf("transfer_id", "TEXT", 1L, 1L),
                listOf("number", "INTEGER", 1L, 2L),
                listOf("size", "INTEGER", 1L, 0L),
                listOf("etag", "TEXT", 1L, 0L),
                listOf("updated_at_ms", "INTEGER", 1L, 0L)
            )
            connection.rows(
                "SELECT \"table\", \"from\", \"to\", on_delete FROM pragma_foreign_key_list('parts')"
            ) shouldBe
                listOf(listOf("transfers", "transfer_id", "id", "CASCADE"))
            connection.rows("SELECT name, type, \"notnull\", pk FROM pragma_table_info('tombstones')") shouldBe listOf(
                listOf("id", "TEXT", 1L, 1L),
                listOf("revision", "INTEGER", 1L, 0L)
            )
            connection.rows("SELECT name FROM pragma_index_info('transfers_by_age')").flatten() shouldBe
                listOf("created_at_ms", "sequence", "id")
            connection.rows("SELECT name, type, \"notnull\", pk FROM pragma_table_info('meta')") shouldBe listOf(
                listOf("id", "INTEGER", 0L, 1L),
                listOf("schema_version", "INTEGER", 1L, 0L),
                listOf("bucket", "TEXT", 1L, 0L),
                listOf("region", "TEXT", 1L, 0L)
            )
            // pragma_table_info doesn't show a CHECK; the table's SQL does.
            connection.queryText("SELECT sql FROM sqlite_master WHERE name = 'meta'")!! shouldContain
                "id INTEGER PRIMARY KEY CHECK (id = 1)"
        }
    }

    @Test
    fun `the row format is pinned`() = test {
        // Given: a store holding a record with every field set, and one of its parts, written later
        val directory = folder.newFolder()
        val store = store(directory)
        val record = everyField()
        store.upsert(record)
        store.upsertPart(testPart("every-field", 2, updatedAtMs = 1_786_000_200_500), revision = 8)

        // When: the rows are read through a connection of the test's own
        val (row, part) = withConnection(location(directory).storeFile) { connection ->
            connection.namedRow("SELECT * FROM transfers") to connection.rows("SELECT * FROM parts")
        }

        // Then: each column holds what the schema documents: texts, flags as 0 and 1, the key as a BLOB of its
        // UTF-8, dates in ms, JSON with sorted keys, the part's write dating the transfer, and the stall timeout in ms
        row shouldBe mapOf(
            "id" to "every-field",
            "revision" to 8L,
            "sequence" to 41L,
            "kind" to "upload_file",
            "status" to "paused",
            "delivered" to 1L,
            "object_key" to record.key.encodeToByteArray().toList(),
            "created_at_ms" to 1_786_000_000_123L,
            "updated_at_ms" to 1_786_000_200_500L,
            "content_type" to "image/jpeg; name=\"caf\u00E9\"",
            "metadata_json" to "{\"Author\":\"Zo\u00EB\",\"empty\":\"\",\"note\":\"a \\\"quoted\\\"\\u0000 value\"}",
            "sse_algorithm" to "aws:kms",
            "sse_kms_key_id" to "alias/transfers-key",
            "accelerate" to 1L,
            "stall_timeout_ms" to 90_000L,
            "local_path" to "/storage/emulated/0/Pictures/photo one \u00E9.jpg",
            "partial_name" to ".photo one.jpg.amplify-s3-every-field.part",
            "staged_name" to "every-field.data",
            "source_size" to Long.MAX_VALUE,
            "source_mtime_ns" to 1_786_000_000_123_456_789L,
            "source_ctime_ns" to -1L,
            "source_inode" to 9_007_199_254_740_993L,
            "source_dev" to 66_309L,
            "range_first" to 1_000L,
            "range_last" to 1_099L,
            "pinned_etag" to "\"pinned\"",
            "restarted" to 1L,
            "bytes_transferred" to 64L,
            "total_bytes" to 100L,
            "upload_id" to "upload-1",
            "part_size" to 5_242_880L,
            "result_etag" to "\"etag-1\"",
            "result_version_id" to "version-1",
            "result_last_modified_ms" to 1_785_000_000_250L,
            "result_size" to 5_000_000_000L,
            "result_content_type" to "image/jpeg",
            "result_metadata_json" to "{\"author\":\"Zo\u00EB\"}",
            "last_error_json" to "{\"case\":\"service\",\"code\":\"SlowDown\",\"description\":\"S3 is busy.\"," +
                "\"status\":503,\"suggestion\":\"Retry later.\"}",
            "client_tag" to "user-1"
        )
        part shouldBe listOf(listOf("every-field", 2L, 20L, "\"etag-2\"", 1_786_000_200_500L))
    }

    @Test
    fun `an empty field is NULL, and a range open at its end has no last byte`() = test {
        // Given: a download with only the required fields and a range from byte 5
        val directory = folder.newFolder()
        store(directory).upsert(
            testRecord("download", kind = TransferKind.DOWNLOAD_FILE).copy(range = S3ByteRange.From(5))
        )

        // When
        val row = withConnection(location(directory).storeFile) { it.namedRow("SELECT * FROM transfers") }

        // Then: the defaults are the schema's, and every optional column is NULL but range_first
        row.filterValues { it != null }.keys shouldContainExactlyInAnyOrder listOf(
            "id", "revision", "sequence", "kind", "status", "delivered", "object_key", "created_at_ms",
            "updated_at_ms", "metadata_json", "accelerate", "range_first", "restarted", "bytes_transferred"
        )
        row["metadata_json"] shouldBe "{}"
        row["range_first"] shouldBe 5L
        listOf("delivered", "accelerate", "restarted", "bytes_transferred").forEach { row[it] shouldBe 0L }
    }

    @Test
    fun `each flag is stored in its own column`() = test {
        // Given: three records, each with one of the three flags set
        val directory = folder.newFolder()
        val store = store(directory)
        store.upsert(testRecord("delivered", created = 1).copy(delivered = true))
        store.upsert(testRecord("accelerated", created = 2).copy(accelerate = true))
        store.upsert(testRecord("restarted", kind = TransferKind.DOWNLOAD_FILE, created = 3).copy(restarted = true))

        // When
        val flags = withConnection(location(directory).storeFile) {
            it.rows("SELECT id, delivered, accelerate, restarted FROM transfers ORDER BY created_at_ms")
        }

        // Then: everyField, the row golden's record, sets all three, so only this tells them apart
        flags shouldBe listOf(
            listOf("delivered", 1L, 0L, 0L),
            listOf("accelerated", 0L, 1L, 0L),
            listOf("restarted", 0L, 0L, 1L)
        )
    }

    @Test
    fun `a stall interval is kept in whole milliseconds, rounded up, so no positive one reads as disabled`() = test {
        // Given: uploads whose intervals are 1.5 ms, 0.001 ms, 2 ms and disabled
        val directory = folder.newFolder()
        val store = store(directory)
        val intervals = listOf(1_500.microseconds, 1.microseconds, 2.milliseconds)
        intervals.forEachIndexed { index, interval ->
            store.upsert(
                testRecord(
                    "upload-$index",
                    created = index.toLong()
                ).copy(stallTimeout = S3StallTimeout.Interval(interval))
            )
        }
        store.upsert(testRecord("disabled", created = 9).copy(stallTimeout = S3StallTimeout.Disabled))

        // When
        val loaded = store.load().map { it.record.stallTimeout }

        // Then
        loaded shouldBe listOf(
            S3StallTimeout.Interval(2.milliseconds),
            S3StallTimeout.Interval(1.milliseconds),
            S3StallTimeout.Interval(2.milliseconds),
            S3StallTimeout.Disabled
        )
    }

    @Test
    fun `the store's own connection has the settings the store relies on`() = test {
        // Given / When: a store opened through a driver that lets the test reach its connection, which another
        // connection can't read these from
        val driver = TestDriver()
        store(folder.newFolder(), driver = driver).open()
        val connection = driver.connections.single()

        // Then: WAL with synchronous NORMAL (1), foreign keys on, a 2 s busy timeout
        connection.queryText("PRAGMA journal_mode") shouldBe "wal"
        connection.queryLong("PRAGMA synchronous") shouldBe 1
        connection.queryLong("PRAGMA foreign_keys") shouldBe 1
        connection.queryLong("PRAGMA busy_timeout") shouldBe 2_000
    }

    @Test
    fun `a store that can't use WAL syncs every commit, and says so once`() = test {
        // Given: a driver for which asking for WAL leaves the journal mode as it was, as a file system without shared
        // memory does
        val driver = TestDriver(rewrite = { if (it == "PRAGMA journal_mode = WAL") "PRAGMA journal_mode" else it })
        val store = store(folder.newFolder(), driver = driver)

        // When
        val mode = store.open()
        store.upsert(testRecord("upload"))

        // Then: synchronous FULL (2), since NORMAL isn't power-loss safe in rollback-journal mode
        mode shouldBe StoreMode.Persistent
        driver.connections.single().queryLong("PRAGMA synchronous") shouldBe 2
        warnings() shouldBe listOf("Transfer store $hash can't use WAL, journal mode delete: it syncs every commit.")
    }

    @Test
    fun `records and parts outlive the store, and an earlier process's tombstones are purged when it opens`() = test {
        // Given: a store holding a record with every field set and a part, and a deleted transfer; then closed
        val directory = folder.newFolder()
        val first = store(directory)
        first.upsert(everyField())
        first.upsertPart(testPart("every-field", 1), revision = 8)
        first.upsert(testRecord("deleted", revision = 2, created = 1))
        first.delete(TransferId("deleted")) shouldBe 3
        first.close()

        // When: a new store opens the file, and writes the deleted transfer at revision 1
        val second = store(directory)
        val mode = second.open()
        val tombstones =
            withConnection(location(directory).storeFile) { it.queryLong("SELECT count(*) FROM tombstones") }
        val loaded = second.load()
        val stale = second.upsert(testRecord("deleted", revision = 1, created = 1))

        // Then: the record dated by its part's write, its part, and no tombstone, so no write of this process can be
        // refused by an earlier one's delete
        mode shouldBe StoreMode.Persistent
        loaded shouldBe listOf(
            StoredTransfer(
                everyField().copy(revision = 8, updatedAtMs = testPart("every-field", 1).updatedAtMs),
                listOf(testPart("every-field", 1))
            )
        )
        tombstones shouldBe 0
        stale.shouldBeTrue()
    }

    @Test
    fun `a purge that fails is logged, and the store still opens`() = test {
        // Given: a store's file with a tombstone, whose tombstones table is then dropped
        val directory = folder.newFolder()
        val first = store(directory)
        first.upsert(testRecord("upload"))
        first.delete(TransferId("upload"))
        first.close()
        withConnection(location(directory).storeFile) { it.execSQL("DROP TABLE tombstones") }

        // When
        val mode = store(directory).open()

        // Then
        mode shouldBe StoreMode.Persistent
        warnings() shouldBe listOf("Transfer store $hash could not purge its tombstones: SQLite error 1.")
    }

    @Test
    fun `every kind and status is stored as its own text, and loads as written`() = test {
        // Given: an undelivered record of each kind in each status
        val directory = folder.newFolder()
        val store = store(directory)
        val kinds = listOf("upload_file", "upload_data", "download_file")
        val statuses = listOf("waiting", "in_progress", "moving", "paused", "completed", "failed", "cancelled")
        TransferKind.entries.map { it.storedName } shouldBe kinds
        TransferStatus.entries.map { it.storedName } shouldBe statuses
        val written = TransferKind.entries.flatMap { kind ->
            TransferStatus.entries.map { status -> kind to status }
        }.mapIndexed { index, (kind, status) ->
            testRecord(
                "${kind.storedName}-${status.storedName}",
                kind = kind,
                status = status,
                created = index.toLong()
            )
        }
        written.forEach { store.upsert(it) }

        // When
        val texts = withConnection(location(directory).storeFile) {
            it.rows("SELECT kind, status FROM transfers ORDER BY created_at_ms")
        }
        val loaded = store.load()

        // Then
        texts shouldBe kinds.flatMap { kind -> statuses.map { status -> listOf(kind, status) } }
        loaded.map { it.record } shouldBe written
    }

    @Test
    fun `an unknown kind or status loads as a record that can't be rebuilt, never as a failure`() = test {
        // Given: a store whose record another version gave a kind and a status this one doesn't know
        val directory = folder.newFolder()
        val store = store(directory)
        store.upsert(testRecord("copy").copy(delivered = true))
        withConnection(location(directory).storeFile) {
            it.execSQL("UPDATE transfers SET kind = 'copy', status = 'archived'")
        }

        // When
        val loaded = store.load().single().record

        // Then: it loads with their texts, unsettled though delivered, since its status might not be terminal
        loaded.kind shouldBe StoredKind.Unknown("copy")
        loaded.status shouldBe StoredStatus.Unknown("archived")
        loaded.isSettled.shouldBeFalse()
        warnings().shouldBeEmpty()
    }

    @Test
    fun `a record that can't be read is skipped and deleted with its parts, and only its column is logged`() = test {
        // Given: a store holding a good record, and for each damage a record with a part, damaged by another
        // connection
        val directory = folder.newFolder()
        val store = store(directory)
        val good = testRecord("good", created = -1)
        store.upsert(good)
        val damages = listOf(
            "object_key = 42" to "object_key",
            "object_key = x'C328'" to "object_key",
            "object_key = CAST(x'C328' AS TEXT)" to "object_key",
            "metadata_json = 'not json'" to "metadata_json",
            "metadata_json = '{\"a\":1}'" to "metadata_json",
            "local_path = 'Pictures/photo.jpg'" to "local_path",
            "local_path = '/a' || char(0) || 'b'" to "local_path",
            "partial_name = '../photo.jpg'" to "partial_name",
            "partial_name = ''" to "partial_name",
            "partial_name = '.'" to "partial_name",
            "partial_name = 'a' || char(0) || 'b'" to "partial_name",
            "staged_name = 'a/b.data'" to "staged_name",
            "staged_name = ''" to "staged_name",
            "staged_name = '.'" to "staged_name",
            "staged_name = 'a' || char(0) || 'b'" to "staged_name",
            "range_first = NULL, range_last = 5" to "range_first",
            "range_first = 10, range_last = 5" to "range_last",
            "range_first = -1" to "range_first",
            "stall_timeout_ms = -1" to "stall_timeout_ms",
            "delivered = 'yes'" to "delivered",
            "revision = 'x'" to "revision",
            "created_at_ms = 1.5" to "created_at_ms",
            "sse_algorithm = NULL, sse_kms_key_id = 'alias/key'" to "sse_kms_key_id",
            "last_error_json = '{}'" to "last_error_json",
            "source_size = -1" to "source_size",
            "bytes_transferred = -1" to "bytes_transferred",
            "total_bytes = -1" to "total_bytes",
            "part_size = 0" to "part_size",
            "result_size = -1" to "result_size",
            "result_metadata_json = '[]'" to "result_metadata_json"
        )

        damages.forEachIndexed { index, (damage, column) ->
            withClue(damage) {
                val id = "damaged-$index"
                store.upsert(testRecord(id, created = index.toLong(), key = "private/us-east-1:abcd/$index.jpg"))
                store.upsertPart(testPart(id, 1), revision = 2)
                withConnection(location(directory).storeFile) {
                    it.execSQL("UPDATE transfers SET $damage WHERE id = '$id'")
                }
                val warned = warnings().size

                // When
                val loaded = store.load()

                // Then: the good record loads; the damaged one and its part are gone; the log names its column, and
                // neither the key nor the ID
                loaded.map { it.record } shouldBe listOf(good)
                withConnection(location(directory).storeFile) { connection ->
                    connection.queryLong("SELECT count(*) FROM transfers WHERE id = '$id'") shouldBe 0
                    connection.queryLong("SELECT count(*) FROM parts WHERE transfer_id = '$id'") shouldBe 0
                }
                warnings().drop(warned) shouldBe
                    listOf("Transfer store $hash skipped and deleted a record whose $column could not be read.")
            }
        }
    }

    @Test
    fun `a part that can't be read is skipped and deleted, and its transfer loads without it`() = test {
        // Given: a transfer with four parts, three of them damaged by another connection
        val directory = folder.newFolder()
        val store = store(directory)
        store.upsert(testRecord("upload"))
        (1..4).forEach { store.upsertPart(testPart("upload", it), revision = 1L + it) }
        withConnection(location(directory).storeFile) { connection ->
            connection.execSQL("UPDATE parts SET etag = x'00' WHERE number = 2")
            connection.execSQL("UPDATE parts SET size = -1 WHERE number = 3")
            connection.execSQL("UPDATE parts SET number = 0 WHERE number = 4")
        }

        // When
        val loaded = store.load().single()

        // Then
        loaded.parts shouldBe listOf(testPart("upload", 1))
        withConnection(location(directory).storeFile) { it.queryLong("SELECT count(*) FROM parts") } shouldBe 1
        // Read in part-number order: the part numbered 0 first.
        warnings() shouldBe listOf("number", "etag", "size").map {
            "Transfer store $hash skipped and deleted a part whose $it could not be read."
        }
    }

    @Test
    fun `a key stored as TEXT loads as its UTF-8, a NUL included`() = test {
        // Given: a record whose key, with a NUL, an accent and an emoji, another connection turned into TEXT
        val directory = folder.newFolder()
        val store = store(directory)
        val record = testRecord("upload", key = "public/caf\u00E9 \u0000\uD83C\uDFD4.jpg")
        store.upsert(record)
        val stored = withConnection(location(directory).storeFile) {
            it.execSQL("UPDATE transfers SET object_key = CAST(object_key AS TEXT)")
            it.rows("SELECT typeof(object_key), length(CAST(object_key AS BLOB)) FROM transfers")
        }

        // When
        val loaded = store.load().map { it.record }

        // Then: the key as written, read from the cell's bytes, where text past the NUL would be lost to SQL
        stored shouldBe listOf(listOf("text", record.key.encodeToByteArray().size.toLong()))
        loaded shouldBe listOf(record)
        warnings().shouldBeEmpty()
    }

    @Test
    fun `a column missing from transfers fails the load, and deletes no row`() = test {
        // Given: a store holding two records, whose client_tag column another connection drops, as a faulty
        // migration could
        val directory = folder.newFolder()
        val store = store(directory)
        store.upsert(testRecord("first"))
        store.upsert(testRecord("second", created = 1))
        withConnection(location(directory).storeFile) { it.execSQL("ALTER TABLE transfers DROP COLUMN client_tag") }

        // When
        val error = shouldThrow<AmplifyS3TransferException> { store.load() }

        // Then: a fault of the schema, not of a row's value, so every row is still there
        error.message shouldBe "The transfer store's records could not be read."
        withConnection(location(directory).storeFile) { it.queryLong("SELECT count(*) FROM transfers") } shouldBe 2
        warnings() shouldBe listOf("Transfer store $hash could not read its records: no client_tag column.")
    }

    @Test
    fun `a cleanup of skipped rows that fails to commit still returns the records read`() = test {
        // Given: a store holding a good record and one whose kind another connection made a BLOB, and a driver
        // whose next commit after deleting a row fails as a full disk does
        val directory = folder.newFolder()
        val driver = TestDriver()
        val store = store(directory, driver = driver)
        val good = testRecord("good")
        store.upsert(good)
        store.upsert(testRecord("damaged", created = 1))
        withConnection(location(directory).storeFile) {
            it.execSQL("UPDATE transfers SET kind = x'00' WHERE id = 'damaged'")
        }
        var deleted = false
        driver.failing = { sql ->
            if (sql.startsWith("DELETE FROM transfers WHERE rowid")) deleted = true
            IllegalStateException("Error code: 13, message: database or disk is full").takeIf {
                deleted && sql == "COMMIT"
            }
        }

        // When: it loads; then loads again, once the disk has room
        val first = store.load()
        driver.failing = { null }
        val kept = withConnection(location(directory).storeFile) { it.queryLong("SELECT count(*) FROM transfers") }
        val second = store.load()

        // Then: both loads return the good record; the first's cleanup rolled back, and the second's deleted the row
        first.map { it.record } shouldBe listOf(good)
        kept shouldBe 2
        second.map { it.record } shouldBe listOf(good)
        withConnection(location(directory).storeFile) { it.queryLong("SELECT count(*) FROM transfers") } shouldBe 1
        warnings() shouldBe listOf(
            "Transfer store $hash skipped and deleted a record whose kind could not be read.",
            "Transfer store $hash could not delete the rows it skipped: SQLite error 13.",
            "Transfer store $hash skipped and deleted a record whose kind could not be read."
        )
    }

    @Test
    fun `a value the reader would refuse or change is refused at write, so no row is lost or altered later`() = test {
        // Given: a store holding a good record; and records whose values the reader would refuse, or whose texts hold
        // an unpaired surrogate, which SQLite's UTF-8 merges with the next character: a caption cut inside an emoji
        // would end its metadata's JSON string with the closing quote merged in, so the JSON wouldn't parse
        val directory = folder.newFolder()
        val store = store(directory)
        val good = testRecord("good")
        store.upsert(good)
        val records = listOf(
            testRecord("relative").copy(localPath = File("Pictures/photo.jpg")) to "local_path",
            testRecord("path-nul").copy(localPath = File("/storage/photo\u0000.jpg")) to "local_path",
            testRecord("path-surrogate").copy(localPath = File("/storage/photo\uD800.jpg")) to "local_path",
            testRecord("partial").copy(partialName = "..") to "partial_name",
            testRecord("partial-empty").copy(partialName = "") to "partial_name",
            testRecord("partial-dot").copy(partialName = ".") to "partial_name",
            testRecord("partial-nul").copy(partialName = "a\u0000b") to "partial_name",
            testRecord("staged").copy(stagedName = "a/b.data") to "staged_name",
            testRecord("staged-empty").copy(stagedName = "") to "staged_name",
            testRecord("staged-dot").copy(stagedName = ".") to "staged_name",
            testRecord("staged-nul").copy(stagedName = "a\u0000b") to "staged_name",
            testRecord("surrogate", key = "private/photo\uD800.jpg") to "object_key",
            testRecord("caption").copy(metadata = mapOf("caption" to "x\uD83D")) to "metadata_json",
            testRecord("metadata-name").copy(metadata = mapOf("\uDE00" to "x")) to "metadata_json",
            testRecord("result-metadata").copy(resultMetadata = mapOf("caption" to "\uDE00x")) to
                "result_metadata_json",
            testRecord("content-type").copy(contentType = "image/\uD800") to "content_type",
            testRecord("kms-key").copy(sse = StoredSse("aws:kms", "alias/\uDFFF")) to "sse_kms_key_id",
            testRecord("closed").copy(range = S3ByteRange.Closed(5, 4)) to "range_last",
            testRecord("from").copy(range = S3ByteRange.From(-1)) to "range_first",
            testRecord("zero").copy(stallTimeout = S3StallTimeout.Interval(Duration.ZERO)) to "stall_timeout_ms",
            testRecord(
                "infinite"
            ).copy(stallTimeout = S3StallTimeout.Interval(Duration.INFINITE)) to "stall_timeout_ms",
            testRecord("source-size").copy(sourceSize = -1) to "source_size",
            testRecord("bytes").copy(bytesTransferred = -1) to "bytes_transferred",
            testRecord("total-bytes").copy(totalBytes = -1) to "total_bytes",
            testRecord("part-size").copy(partSize = 0) to "part_size",
            testRecord("result-size").copy(resultSize = -1) to "result_size"
        )

        // When / Then: each write fails with the save texts and logs its column, never its value
        records.forEach { (record, column) ->
            withClue(column) {
                val error = shouldThrow<AmplifyS3TransferException> { store.upsert(record) }
                error.message shouldBe "The transfer store could not save the transfer."
                error.recoverySuggestion shouldBe "The transfer continues, but won't resume after the app restarts."
                error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe UnstorableValue::class.java.name
                warnings().last() shouldBe
                    "Transfer store $hash could not save transfer ${record.id.value}: an unstorable $column value."
            }
        }
        listOf(
            testPart("good", 0) to "number",
            testPart("good", 10_001) to "number",
            testPart("good", 1).copy(size = -1) to "size",
            testPart("good", 1, eTag = "\"\uD800\"") to "etag"
        )
            .forEach { (part, column) ->
                withClue(column) {
                    shouldThrow<AmplifyS3TransferException> { store.upsertPart(part, revision = 2) }
                    warnings().last() shouldBe
                        "Transfer store $hash could not save a part of transfer good: an unstorable $column value."
                }
            }
        store.load().map { it.record } shouldBe listOf(good)
    }

    @Test
    fun `a second store in this JVM keeps its transfers in memory, and the other process still finds the lock held`() =
        test {
            // Given: a store that holds the scope's file, with a record in it
            val directory = folder.newFolder()
            val first = store(directory)
            first.upsert(testRecord("in-the-file"))

            // When: a second store of the scope opens, writes and loads; the first then closes; a third opens
            val secondMode = store(directory).let { second ->
                val mode = second.open()
                second.upsert(testRecord("in-memory"))
                second.load().map { it.record.id.value } shouldBe listOf("in-memory")
                ForkedLock.canLock(location(directory).lockFile).shouldBeFalse()
                first.load().map { it.record.id.value } shouldBe listOf("in-the-file")
                first.close()
                second.open() shouldBe mode
                second.load().map { it.record.id.value } shouldBe listOf("in-memory")
                mode
            }
            val third = store(directory)

            // Then: the second opened no channel of the lock file, which would have dropped the first's lock; it
            // stays memory-only, said so once, and the third gets the file
            secondMode shouldBe StoreMode.MemoryOnly(MemoryOnlyReason.HELD_IN_THIS_JVM)
            third.open() shouldBe StoreMode.Persistent
            third.load().map { it.record.id.value } shouldBe listOf("in-the-file")
            warnings() shouldBe
                listOf("Transfer store $hash keeps its transfers in memory: another store in this process holds it.")
        }

    @Test
    fun `another process holding the lock makes the store memory-only for its life`() = test {
        // Given: another process that holds the scope's lock
        val directory = folder.newFolder()
        directory.mkdirs()
        val holder = ForkedLock.hold(location(directory).lockFile)

        // When: a store opens and writes, and opens again once that process has exited
        val store = store(directory)
        val mode = try {
            store.open().also { store.upsert(testRecord("in-memory")) }
        } finally {
            holder.close()
        }
        val modeAfter = store.open()

        // Then: memory-only for its life, its records never in the file; a new store then gets the file
        mode shouldBe StoreMode.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE)
        modeAfter shouldBe mode
        store.load().map { it.record.id.value } shouldBe listOf("in-memory")
        location(directory).storeFile.exists().shouldBeFalse()
        store(directory).load().shouldBeEmpty()
        warnings() shouldBe listOf(
            "Transfer store $hash keeps its transfers in memory: another process holds it, so they won't resume " +
                "after the app restarts."
        )
    }

    @Test
    fun `other code's lock on the lock file in this process makes the store memory-only, and stays in place`() = test {
        // Given: code outside the stores that locks the scope's lock file in this JVM
        val directory = folder.newFolder()
        val foreign = RandomAccessFile(location(directory).lockFile, "rw").channel
        val foreignLock = foreign.tryLock().shouldNotBeNull()

        try {
            // When
            val mode = store(directory).open()

            // Then: the store opened no file, and left the channel it opened in place, so that lock still holds
            mode shouldBe StoreMode.MemoryOnly(MemoryOnlyReason.LOCKED_BY_OTHER_CODE)
            ForkedLock.canLock(location(directory).lockFile).shouldBeFalse()
            location(directory).storeFile.exists().shouldBeFalse()
            warnings() shouldBe listOf(
                "Transfer store $hash keeps its transfers in memory: other code in this process locks its lock file."
            )
        } finally {
            foreignLock.release()
            foreign.close()
        }
    }

    @Test
    fun `closing releases the lock, and the next store takes the file`() = test {
        // Given: a store holding a record
        val directory = folder.newFolder()
        val store = store(directory)
        store.upsert(testRecord("upload"))

        // When
        store.close()
        store.close()

        // Then
        ForkedLock.canLock(location(directory).lockFile).shouldBeTrue()
        store(directory).load().map { it.record.id.value } shouldBe listOf("upload")
    }

    @Test
    fun `a failed write is logged and thrown, rolls back, and the store goes on working`() = test {
        // Given: a store holding a transfer whose key names an identity, and a parts table another connection drops
        val directory = folder.newFolder()
        val store = store(directory)
        store.upsert(testRecord("upload", key = "private/us-east-1:abcd/photo.jpg"))
        withConnection(location(directory).storeFile) { it.execSQL("DROP TABLE parts") }

        // When: a part is written, then another transfer
        val error = shouldThrow<AmplifyS3TransferException> { store.upsertPart(testPart("upload", 1), revision = 2) }
        val other = store.upsert(testRecord("other", created = 1))

        // Then: SQLite's error underneath, redacted; the transfer kept its revision, so the part's write rolled back;
        // the log has the ID and SQLite's code, but not the key
        error.message shouldBe "The transfer store could not save the transfer."
        error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "androidx.sqlite.SQLiteException"
        other.shouldBeTrue()
        withConnection(location(directory).storeFile) {
            it.queryLong("SELECT revision FROM transfers WHERE id = 'upload'")
        } shouldBe 1
        warnings() shouldBe listOf("Transfer store $hash could not save a part of transfer upload: SQLite error 1.")
        warnings().forEach { it shouldNotContain "abcd" }
    }

    @Test
    fun `each failed write says what failed, and a failed delete keeps the record`() = test {
        // Given: a store holding a transfer, whose tombstones table another connection drops
        val directory = folder.newFolder()
        val store = store(directory)
        store.upsert(testRecord("stored"))
        withConnection(location(directory).storeFile) { it.execSQL("DROP TABLE tombstones") }

        // When: a new transfer is written, the stored one deleted, then written at a newer revision
        val save = shouldThrow<AmplifyS3TransferException> { store.upsert(testRecord("new", created = 1)) }
        val delete = shouldThrow<AmplifyS3TransferException> { store.delete(TransferId("stored")) }
        val updated = store.upsert(testRecord("stored", revision = 2, status = TransferStatus.PAUSED))

        // Then: the delete's transaction rolled back, so the record is still there
        save.message shouldBe "The transfer store could not save the transfer."
        delete.message shouldBe "The transfer store could not delete the transfer."
        delete.recoverySuggestion shouldBe "Its record stays in the store; the transfer itself is not affected."
        updated.shouldBeTrue()
        store.load().map { it.record } shouldBe
            listOf(testRecord("stored", revision = 2, status = TransferStatus.PAUSED))
        warnings() shouldBe listOf(
            "Transfer store $hash could not save transfer new: SQLite error 1.",
            "Transfer store $hash could not delete transfer stored: SQLite error 1."
        )
    }

    @Test
    fun `a failed load says so, and a full disk's code is logged`() = test {
        // Given: a store whose next INSERT fails as a full disk does, and whose parts table is then dropped
        val directory = folder.newFolder()
        val driver = TestDriver()
        val store = store(directory, driver = driver)
        store.open()
        driver.failing = { sql ->
            IllegalStateException("Error code: 13, message: database or disk is full").takeIf {
                sql.startsWith("INSERT INTO transfers")
            }
        }

        // When
        shouldThrow<AmplifyS3TransferException> { store.upsert(testRecord("upload")) }
        driver.failing = { null }
        withConnection(location(directory).storeFile) { it.execSQL("DROP TABLE parts") }
        val read = shouldThrow<AmplifyS3TransferException> { store.load() }

        // Then
        read.message shouldBe "The transfer store's records could not be read."
        read.recoverySuggestion shouldBe "Transfers from earlier launches can't be resumed; new ones still run."
        warnings() shouldBe listOf(
            "Transfer store $hash could not save transfer upload: SQLite error 13.",
            "Transfer store $hash could not read its records: SQLite error 1."
        )
    }

    @Test
    fun `deleteAll deletes every transfer in one transaction, and none when one of its deletes fails`() = test {
        // Given: a store holding three transfers, and a driver that counts the transactions begun
        val directory = folder.newFolder()
        val driver = TestDriver()
        val store = store(directory, driver = driver)
        listOf("a", "b", "c").forEachIndexed { index, id -> store.upsert(testRecord(id, created = index.toLong())) }
        var transactions = 0
        driver.failing = { sql ->
            if (sql == "BEGIN IMMEDIATE") transactions += 1
            null
        }

        // When: two are deleted at once
        store.deleteAll(listOf(TransferId("a"), TransferId("b")))
        val begun = transactions

        // Then: in one transaction
        begun shouldBe 1
        store.load().map { it.record.id.value } shouldBe listOf("c")

        // When: a batch whose second delete fails as a full disk does
        store.upsert(testRecord("d", created = 3))
        var deletes = 0
        driver.failing = { sql ->
            if (sql == "DELETE FROM transfers WHERE id = ?") deletes += 1
            IllegalStateException("Error code: 13, message: database or disk is full").takeIf {
                deletes == 2 && sql == "DELETE FROM transfers WHERE id = ?"
            }
        }
        val failure = shouldThrow<AmplifyS3TransferException> {
            store.deleteAll(listOf(TransferId("c"), TransferId("d")))
        }
        driver.failing = { null }

        // Then: the first delete rolled back with the second, and the failure is a delete's, counted in the log
        failure.message shouldBe "The transfer store could not delete the transfer."
        store.load().map { it.record.id.value } shouldBe listOf("c", "d")
        warnings() shouldBe listOf("Transfer store $hash could not delete 2 transfers: SQLite error 13.")
    }
}
