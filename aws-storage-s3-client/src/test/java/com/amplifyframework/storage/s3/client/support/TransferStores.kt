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
package com.amplifyframework.storage.s3.client.support

import androidx.sqlite.SQLITE_DATA_BLOB
import androidx.sqlite.SQLITE_DATA_FLOAT
import androidx.sqlite.SQLITE_DATA_INTEGER
import androidx.sqlite.SQLITE_DATA_TEXT
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.amplifyframework.storage.s3.client.AmplifyS3ServiceException
import com.amplifyframework.storage.s3.client.S3ByteRange
import com.amplifyframework.storage.s3.client.S3ServerSideEncryption
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.EngineClock
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.Migration
import com.amplifyframework.storage.s3.client.internal.store.PartRecord
import com.amplifyframework.storage.s3.client.internal.store.SQLiteTransferStore
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.StoredKind
import com.amplifyframework.storage.s3.client.internal.store.StoredSse
import com.amplifyframework.storage.s3.client.internal.store.StoredStatus
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.store.TransferStore
import com.amplifyframework.storage.s3.client.internal.store.TransferStoreLocation
import com.amplifyframework.storage.s3.client.internal.store.TransferStoreSchema
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers

/** `my-photos` in `us-east-1`, whose hash is the golden `7854079d79d63ca3`. */
internal val photos = ScopeKey.of("my-photos", "us-east-1")

/** Another bucket in the same region. */
internal val videos = ScopeKey.of("my-videos", "us-east-1")

/** The date [testRecord] counts from: 2023-11-14. */
internal const val EPOCH_MS = 1_700_000_000_000L

/** When a test writes a part, unless it needs a date of its own: later than any [testRecord]'s dates. */
internal const val PART_WRITTEN_MS = EPOCH_MS + 100_000

/** A record with only the required fields, created [created] ms after [EPOCH_MS] and updated 1 ms later. */
internal fun testRecord(
    id: String,
    revision: Long = 1,
    kind: StoredKind = TransferKind.UPLOAD_FILE,
    status: StoredStatus = TransferStatus.IN_PROGRESS,
    created: Long = 0,
    sequence: Long = 0,
    key: String = "public/photo.jpg"
) = TransferRecord(
    id = TransferId(id),
    revision = revision,
    sequence = sequence,
    kind = kind,
    status = status,
    key = key,
    createdAtMs = EPOCH_MS + created,
    updatedAtMs = EPOCH_MS + created + 1
)

/**
 * A record with every field set to a value that is easy to get wrong: a key with a NUL, an accent and an emoji,
 * metadata with a NUL and quotes, the largest size, a negative time, a path with a space, and a failure with S3's
 * status and code. No two of its number columns hold one value, so a swap of two shows; its three flags are all set.
 */
internal fun everyField(id: String = "every-field", revision: Long = 7) = TransferRecord(
    id = TransferId(id),
    revision = revision,
    sequence = 41,
    kind = TransferKind.UPLOAD_FILE,
    status = TransferStatus.PAUSED,
    key = "public/photos/caf\u00E9 \u0000\uD83C\uDFD4.jpg",
    createdAtMs = 1_786_000_000_123,
    updatedAtMs = 1_786_000_100_987,
    delivered = true,
    contentType = "image/jpeg; name=\"caf\u00E9\"",
    metadata = mapOf("note" to "a \"quoted\"\u0000 value", "Author" to "Zo\u00EB", "empty" to ""),
    sse = StoredSse.of(S3ServerSideEncryption.awsKms("alias/transfers-key")),
    accelerate = true,
    stallTimeout = S3StallTimeout.Interval(90.seconds),
    localPath = File("/storage/emulated/0/Pictures/photo one \u00E9.jpg"),
    partialName = ".photo one.jpg.amplify-s3-$id.part",
    stagedName = "$id.data",
    sourceSize = Long.MAX_VALUE,
    sourceMtimeNs = 1_786_000_000_123_456_789,
    sourceCtimeNs = -1,
    // 2^53 + 1, which no Double holds.
    sourceInode = 9_007_199_254_740_993,
    sourceDevice = 66_309,
    range = S3ByteRange.Closed(1_000, 1_099),
    pinnedETag = "\"pinned\"",
    restarted = true,
    bytesTransferred = 64,
    totalBytes = 100,
    uploadId = "upload-1",
    partSize = 5_242_880,
    resultETag = "\"etag-1\"",
    resultVersionId = "version-1",
    resultLastModifiedMs = 1_785_000_000_250,
    resultSize = 5_000_000_000,
    resultContentType = "image/jpeg",
    resultMetadata = mapOf("author" to "Zo\u00EB"),
    lastError = StoredError.of(
        AmplifyS3ServiceException("S3 is busy.", "Retry later.", statusCode = 503, s3ErrorCode = "SlowDown")
    ),
    clientTag = "user-1"
)

/** Part [number] of [id]: its size is 10 bytes a number. */
internal fun testPart(id: String, number: Int, eTag: String = "\"etag-$number\"", updatedAtMs: Long = PART_WRITTEN_MS) =
    PartRecord(TransferId(id), number, number * 10L, eTag, updatedAtMs)

/** An SQLite store of [scope] in [directory], on a lane of its own, that never retries sooner than the clock says. */
internal fun sqliteStore(
    directory: File,
    scope: ScopeKey = photos,
    clock: EngineClock = EngineClock.Default,
    logger: RecordingLogger = RecordingLogger(),
    userUnlocked: () -> Boolean = { true },
    driver: SQLiteDriver = BundledSQLiteDriver(),
    migrations: List<Migration> = TransferStoreSchema.migrations
) = SQLiteTransferStore(
    scope = scope,
    directory = { directory },
    lane = Dispatchers.IO.limitedParallelism(1),
    clock = clock,
    logger = logger,
    userUnlocked = userUnlocked,
    driver = driver,
    migrations = migrations
)

/** Where [scope]'s store goes in [directory]. */
internal fun location(directory: File, scope: ScopeKey = photos) = TransferStoreLocation(directory, scope.hash16)

/** Closes every store a test made, so no lock outlives it in this JVM. */
internal class StoreCloser {
    private val stores = CopyOnWriteArrayList<TransferStore>()

    fun <T : TransferStore> track(store: T): T = store.also { stores += it }

    /** Closes each store, the rest too if one throws, then throws the first failure. */
    suspend fun closeAll() {
        val failures = stores.mapNotNull { store -> runCatching { store.close() }.exceptionOrNull() }
        val first = failures.firstOrNull() ?: return
        failures.drop(1).forEach { first.addSuppressed(it) }
        throw first
    }
}

/** A connection of the test's own to [file], beside any the store has, closed after [block]. */
internal fun <T> withConnection(file: File, block: (SQLiteConnection) -> T): T {
    val connection = BundledSQLiteDriver().open(file.path)
    try {
        return block(connection)
    } finally {
        connection.close()
    }
}

/** Every row [sql] returns, each column as SQLite gives it: Long, Double, String, ByteArray or null. */
internal fun SQLiteConnection.rows(sql: String): List<List<Any?>> = prepare(sql).use { statement ->
    buildList {
        while (statement.step()) add(List(statement.getColumnCount()) { statement.value(it) })
    }
}

/** One row of [sql] by column name. */
internal fun SQLiteConnection.namedRow(sql: String): Map<String, Any?> = prepare(sql).use { statement ->
    check(statement.step()) { "No row" }
    statement.getColumnNames().withIndex().associate { (index, name) -> name to statement.value(index) }
}

private fun SQLiteStatement.value(index: Int): Any? = when (getColumnType(index)) {
    SQLITE_DATA_INTEGER -> getLong(index)
    SQLITE_DATA_FLOAT -> getDouble(index)
    SQLITE_DATA_TEXT -> getText(index)
    SQLITE_DATA_BLOB -> getBlob(index).toList()
    else -> null
}

/**
 * The bundled driver, with connections a test can reach once the store is idle, SQL it can rewrite, and statements
 * it can make fail: what the store's own connection is set to, and failures SQLite won't give on demand.
 */
internal class TestDriver(private val rewrite: (String) -> String = { it }) : SQLiteDriver {
    private val real = BundledSQLiteDriver()

    /** Every connection the store opened, oldest first. */
    val connections = CopyOnWriteArrayList<Connection>()

    /** How many times the store asked for a connection, those SQLite couldn't open included. */
    val opened = AtomicInteger()

    /** The error a statement fails with when it is prepared; null lets it run. */
    @Volatile
    var failing: (sql: String) -> Throwable? = { null }

    override fun open(fileName: String): SQLiteConnection {
        opened.incrementAndGet()
        return Connection(real.open(fileName)).also { connections += it }
    }

    /** A connection of the store's, which says whether the store closed it. */
    inner class Connection(private val connection: SQLiteConnection) : SQLiteConnection by connection {
        @Volatile
        var isClosed = false
            private set

        override fun prepare(sql: String): SQLiteStatement {
            failing(sql)?.let { throw it }
            return connection.prepare(rewrite(sql))
        }

        override fun close() {
            isClosed = true
            connection.close()
        }
    }
}
