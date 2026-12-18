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

import android.content.Context
import android.os.UserManager
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.amplifyframework.foundation.logging.AmplifyLogging
import com.amplifyframework.foundation.logging.Logger
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.EngineClock
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * A scope's store, `<directory>/awss3transfer_<hash16>.db` on the bundled driver, opened at the first call in §5.11's
 * order. Damage found anywhere from the open to the first load sets the file aside for a new one. Its connection and
 * state are used only on [lane], one call at a time, with no lock across a database call. Its logs give the store's
 * hash and SQLite's code or the error's class, never a key, a path or a message.
 */
internal class SQLiteTransferStore(
    val scope: ScopeKey,
    // The `amplify-s3` directory; called only once the user is unlocked, since `noBackupFilesDir` creates its own.
    private val directory: () -> File,
    private val lane: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val clock: EngineClock = EngineClock.Default,
    private val logger: Logger = AmplifyLogging.logger<AmplifyS3Client>(),
    private val userUnlocked: () -> Boolean = { true },
    // Test seams: a driver that wraps the bundled one, and migrations with a version 2.
    private val driver: SQLiteDriver = BundledSQLiteDriver(),
    private val migrations: List<Migration> = TransferStoreSchema.migrations
) : TransferStore {
    private val hash16 = scope.hash16
    private var state: State = State.Unopened

    // The records while memory-only.
    private var memory = TransferTable()

    // The lock file this store holds: once taken, kept until close(), through failed opens too.
    private var heldLock: File? = null

    private sealed interface State {
        data object Unopened : State

        // Loaded once step 9, the first load, is done: until then, damage still sets the file aside.
        class Open(val connection: SQLiteConnection, val location: TransferStoreLocation) : State {
            var loaded = false
        }

        class MemoryOnly(val reason: MemoryOnlyReason) : State

        // A locked user's open is tried again at the first call after the unlock, any other at the first 30 s later.
        class OutOfReach(val since: Long, val failure: AmplifyS3TransferException, val userLocked: Boolean) : State

        data object Closed : State
    }

    // What one open attempt came to; diagnostic is for the log.
    private sealed interface Attempt {
        class Opened(val connection: SQLiteConnection, val location: TransferStoreLocation) : Attempt

        class MemoryOnly(val reason: MemoryOnlyReason) : Attempt

        class OutOfReach(
            val failure: AmplifyS3TransferException,
            val diagnostic: String,
            val userLocked: Boolean = false
        ) : Attempt
    }

    override suspend fun open(): StoreMode = onLane { openNow() }

    override suspend fun load(): List<StoredTransfer> = onLane {
        val open = opened() ?: return@onLane memory.load()
        if (!open.loaded) return@onLane firstLoad(open)
        attempt(TransferStoreFailure::read, READ_ACTION) { loadRows(open.connection) }
    }

    override suspend fun upsert(record: TransferRecord): Boolean = onLane {
        val connection = opened()?.connection ?: return@onLane memory.upsert(record)
        attempt(TransferStoreFailure::save, "could not save transfer ${record.id.value}") {
            upsertRow(connection, record)
        }
    }

    override suspend fun upsertPart(part: PartRecord, revision: Long): Boolean = onLane {
        val connection = opened()?.connection ?: return@onLane memory.upsertPart(part, revision)
        attempt(TransferStoreFailure::save, "could not save a part of transfer ${part.transferId.value}") {
            upsertPartRow(connection, part, revision)
        }
    }

    override suspend fun delete(id: TransferId): Long = onLane {
        val connection = opened()?.connection ?: return@onLane memory.delete(id)
        attempt(TransferStoreFailure::delete, "could not delete transfer ${id.value}") {
            connection.immediateTransaction { deleteRow(connection, id) }
        }
    }

    // All or none: one that fails rolls back the others.
    override suspend fun deleteAll(ids: List<TransferId>): List<Long> = onLane {
        val connection = opened()?.connection ?: return@onLane ids.map { memory.delete(it) }
        attempt(TransferStoreFailure::delete, "could not delete ${ids.size} transfers") {
            connection.immediateTransaction { ids.map { deleteRow(connection, it) } }
        }
    }

    override suspend fun close() = onLane {
        (state as? State.Open)?.connection?.closeQuietly()
        state = State.Closed
        memory = TransferTable()
        heldLock?.let { ScopeLocks.release(it, this) }
        heldLock = null
    }

    // A call runs to its end once made, as the in-memory store's do: withContext(lane) alone skips it if cancelled.
    private suspend fun <T> onLane(block: () -> T): T = withContext(NonCancellable) { withContext(lane) { block() } }

    // The open store, or null while memory-only; opens the store first, and throws while it can't.
    private fun opened(): State.Open? {
        openNow()
        return state as? State.Open
    }

    private fun openNow(): StoreMode {
        when (val current = state) {
            is State.Open -> return StoreMode.Persistent
            is State.MemoryOnly -> return StoreMode.MemoryOnly(current.reason)
            State.Closed -> throw TransferStoreFailure.closed()
            is State.OutOfReach -> {
                val due = if (current.userLocked) userUnlocked() else clock.now() - current.since >= RETRY_AFTER_NANOS
                if (!due) throw current.failure.fresh()
            }
            State.Unopened -> Unit
        }
        return enter(attemptOpen())
    }

    // Takes the state an open attempt came to; throws while out of reach.
    private fun enter(attempt: Attempt): StoreMode = when (attempt) {
        is Attempt.Opened -> {
            state = State.Open(attempt.connection, attempt.location)
            StoreMode.Persistent
        }
        is Attempt.MemoryOnly -> {
            state = State.MemoryOnly(attempt.reason)
            logger.warn { "Transfer store $hash16 keeps its transfers in memory: ${explain(attempt.reason)}." }
            StoreMode.MemoryOnly(attempt.reason)
        }
        is Attempt.OutOfReach -> {
            state = State.OutOfReach(clock.now(), attempt.failure, attempt.userLocked)
            val retry = if (attempt.userLocked) {
                "at the first need after the unlock"
            } else {
                "at the next need, after ${RETRY_AFTER.inWholeSeconds} s"
            }
            logger.warn { "${attempt.failure.message} Store $hash16, ${attempt.diagnostic}; it is tried again $retry." }
            throw attempt.failure.fresh()
        }
    }

    // Steps 1 to 8; step 9, the first load, is the caller's.
    private fun attemptOpen(): Attempt = try {
        attemptSteps()
    } catch (e: Exception) {
        Attempt.OutOfReach(TransferStoreFailure.open(e), describe(e))
    } catch (e: LinkageError) {
        // The native library couldn't load: this device can't run the store, so its transfers run in memory.
        Attempt.OutOfReach(TransferStoreFailure.open(e), describe(e))
    }

    private fun attemptSteps(): Attempt {
        if (!userUnlocked()) {
            return Attempt.OutOfReach(TransferStoreFailure.userLocked(), "the user is locked", userLocked = true)
        }
        val location = TransferStoreLocation(directory(), hash16)
        val folder = location.directory
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) {
            return Attempt.OutOfReach(TransferStoreFailure.directory(null), "the directory could not be made")
        }
        // A directory that moved since a failed open leaves the old lock behind: this store holds one at a time.
        heldLock?.takeIf { it != location.lockFile }?.let { ScopeLocks.release(it, this) }
        when (val lock = ScopeLocks.tryLockExclusive(location.lockFile, this)) {
            ScopeLocks.Outcome.Acquired -> heldLock = location.lockFile
            ScopeLocks.Outcome.HeldInThisJvm -> return Attempt.MemoryOnly(MemoryOnlyReason.HELD_IN_THIS_JVM)
            ScopeLocks.Outcome.HeldElsewhere -> return Attempt.MemoryOnly(MemoryOnlyReason.LOCK_HELD_ELSEWHERE)
            ScopeLocks.Outcome.HeldByOtherCode -> return Attempt.MemoryOnly(MemoryOnlyReason.LOCKED_BY_OTHER_CODE)
            is ScopeLocks.Outcome.Failed ->
                return Attempt.OutOfReach(TransferStoreFailure.lock(lock.error), describe(lock.error))
        }
        return openFile(location, setAsideDamage = true)
    }

    // Steps 4 to 8, under the lock. A damaged file is set aside and a new one opened, once.
    private fun openFile(location: TransferStoreLocation, setAsideDamage: Boolean): Attempt {
        var opened: SQLiteConnection? = null
        try {
            val connection = driver.open(location.storeFile.path).also { opened = it }
            connection.exec("PRAGMA busy_timeout = $BUSY_TIMEOUT_MS")
            val prepared = TransferStoreSchema.prepare(connection, scope, migrations)
            if (prepared is TransferStoreSchema.Prepared.Refused) {
                connection.closeQuietly()
                return Attempt.MemoryOnly(prepared.reason)
            }
            // Only now: in the migrations' transaction, one that rebuilds a table couldn't turn them off.
            connection.exec("PRAGMA foreign_keys = ON")
            val journalMode = connection.queryText("PRAGMA journal_mode = WAL")
            if (journalMode.equals("wal", ignoreCase = true)) {
                connection.exec("PRAGMA synchronous = NORMAL")
            } else {
                // Rollback-journal mode is not power-loss safe at NORMAL.
                connection.exec("PRAGMA synchronous = FULL")
                logger.warn {
                    "Transfer store $hash16 can't use WAL, journal mode $journalMode: it syncs every commit."
                }
            }
            // Every page and index, some of which no load reads: damage there would fail writes at every launch.
            if (connection.queryText("PRAGMA integrity_check(1)") != "ok") throw DamagedStore(FAILED_CHECK)
            purgeTombstones(connection)
            return Attempt.Opened(connection, location)
        } catch (e: Exception) {
            opened?.closeQuietly()
            if (!isDamage(e) || !setAsideDamage) return Attempt.OutOfReach(TransferStoreFailure.open(e), describe(e))
            return replaceDamaged(location, e)
        }
    }

    // Still under the lock: sets the damaged file aside and opens a new one, where damage is only out of reach.
    private fun replaceDamaged(location: TransferStoreLocation, damage: Exception): Attempt {
        if (!setAside(location)) return Attempt.OutOfReach(TransferStoreFailure.damaged(damage), describe(damage))
        logger.warn {
            "Transfer store $hash16 was damaged, ${describe(damage)}: it was set aside as $CORRUPT_SUFFIX, and a new " +
                "one started, so its transfers can't be resumed."
        }
        return openFile(location, setAsideDamage = false)
    }

    // Older .corrupt files go first, for one generation; the store moves last, so a failed rename leaves it in place.
    private fun setAside(location: TransferStoreLocation): Boolean {
        val files = location.sideFiles + location.storeFile
        files.forEach { File(it.path + CORRUPT_SUFFIX).delete() }
        return files.all { !it.exists() || it.renameTo(File(it.path + CORRUPT_SUFFIX)) }
    }

    // Step 8, for persistent stores only: no write from before an earlier process's delete can still arrive.
    private fun purgeTombstones(connection: SQLiteConnection) {
        try {
            connection.exec("DELETE FROM tombstones")
        } catch (e: Exception) {
            if (isDamage(e)) throw e
            // A tombstone refuses only writes of its own ID, which no transfer of this process has.
            logger.warn { "Transfer store $hash16 could not purge its tombstones: ${describe(e)}." }
        }
    }

    // Step 9: damage the first load meets sets the file aside, as the open's would; a later load's fails only itself.
    private fun firstLoad(open: State.Open): List<StoredTransfer> = try {
        loadRows(open.connection).also { open.loaded = true }
    } catch (e: Exception) {
        if (!isDamage(e)) {
            logger.warn { "Transfer store $hash16 $READ_ACTION: ${describe(e)}." }
            throw TransferStoreFailure.read(e)
        }
        open.connection.closeQuietly()
        val mode = enter(replaceDamaged(open.location, e))
        (state as? State.Open)?.loaded = true
        if (mode == StoreMode.Persistent) emptyList() else memory.load()
    }

    private inline fun <T> attempt(
        failure: (Throwable) -> AmplifyS3TransferException,
        action: String,
        block: () -> T
    ): T = try {
        block()
    } catch (e: Exception) {
        logger.warn { "Transfer store $hash16 $action: ${describe(e)}." }
        throw failure(e)
    }

    // Reads in one transaction and deletes the rows it skipped in another, whose failure leaves them for the next load.
    private fun loadRows(connection: SQLiteConnection): List<StoredTransfer> {
        val read = connection.immediateTransaction { readRows(connection) }
        if (read.skippedParts.isNotEmpty() || read.skippedRecords.isNotEmpty()) {
            try {
                connection.immediateTransaction {
                    deleteRows(connection, "parts", read.skippedParts)
                    deleteRows(connection, "transfers", read.skippedRecords)
                }
            } catch (e: Exception) {
                logger.warn { "Transfer store $hash16 could not delete the rows it skipped: ${describe(e)}." }
            }
        }
        return read.records.filterNot { it.isSettled }.map { StoredTransfer(it, read.parts[it.id].orEmpty()) }
    }

    private class Rows(
        val records: List<TransferRecord>,
        val parts: Map<TransferId, List<PartRecord>>,
        val skippedRecords: List<Long>,
        val skippedParts: List<Long>
    )

    private fun readRows(connection: SQLiteConnection): Rows {
        val parts = HashMap<TransferId, MutableList<PartRecord>>()
        val skippedParts = mutableListOf<Long>()
        connection.prepare("SELECT rowid, ${TransferStoreRows.PART_COLUMNS} FROM parts ORDER BY transfer_id, number")
            .use { statement ->
                val row = RowReader(statement)
                while (statement.step()) {
                    try {
                        val part = TransferStoreRows.part(row)
                        parts.getOrPut(part.transferId) { mutableListOf() } += part
                    } catch (e: UndecodableColumn) {
                        skippedParts += statement.getLong(0)
                        logger.warn {
                            "Transfer store $hash16 skipped and deleted a part whose ${e.column} could not be read."
                        }
                    }
                }
            }
        val records = mutableListOf<TransferRecord>()
        val skippedRecords = mutableListOf<Long>()
        connection.prepare("SELECT rowid, * FROM transfers ORDER BY created_at_ms, sequence, id")
            .use { statement ->
                val row = RowReader(statement)
                while (statement.step()) {
                    try {
                        records += TransferStoreRows.record(row)
                    } catch (e: UndecodableColumn) {
                        skippedRecords += statement.getLong(0)
                        logger.warn {
                            "Transfer store $hash16 skipped and deleted a record whose ${e.column} could not be read."
                        }
                    }
                }
            }
        return Rows(records, parts, skippedRecords, skippedParts)
    }

    // Deletes rows the load skipped, each on its own, so one that can't be deleted is only skipped again next time.
    private fun deleteRows(connection: SQLiteConnection, table: String, rowIds: List<Long>) {
        rowIds.forEach { rowId ->
            try {
                connection.exec("DELETE FROM $table WHERE rowid = ?", rowId)
            } catch (e: Exception) {
                logger.warn { "Transfer store $hash16 could not delete a skipped row: ${describe(e)}." }
            }
        }
    }

    // The SQL is built from the schema's column names only; every value is bound.
    private fun upsertRow(connection: SQLiteConnection, record: TransferRecord): Boolean {
        val columns = TransferStoreRows.columns(record)
        val names = columns.map { it.first }
        return connection.immediateTransaction {
            val stored = storedRevision(connection, record.id)
            val tombstone = if (stored == null) tombstone(connection, record.id) else null
            when {
                stored != null && record.revision <= stored.revision -> false
                stored != null -> {
                    val assignments = names.drop(1).joinToString { "$it = ?" }
                    val values = columns.drop(1).map { it.second } + record.id.value
                    connection.exec("UPDATE transfers SET $assignments WHERE id = ?", *values.toTypedArray())
                    if (stored.uploadId != record.uploadId) {
                        connection.exec("DELETE FROM parts WHERE transfer_id = ?", record.id.value)
                    }
                    true
                }
                tombstone != null && record.revision <= tombstone -> false
                else -> {
                    connection.exec("DELETE FROM tombstones WHERE id = ?", record.id.value)
                    val placeholders = names.joinToString { "?" }
                    connection.exec(
                        "INSERT INTO transfers (${names.joinToString()}) VALUES ($placeholders)",
                        *columns.map { it.second }.toTypedArray()
                    )
                    true
                }
            }
        }
    }

    private fun upsertPartRow(connection: SQLiteConnection, part: PartRecord, revision: Long): Boolean {
        val values = TransferStoreRows.partColumns(part)
        return connection.immediateTransaction {
            val stored = storedRevision(connection, part.transferId)
            if (stored == null || revision <= stored.revision) return@immediateTransaction false
            connection.exec(
                "UPDATE transfers SET revision = ?, updated_at_ms = ? WHERE id = ?",
                revision,
                part.updatedAtMs,
                part.transferId.value
            )
            connection.exec(
                "INSERT OR REPLACE INTO parts (${TransferStoreRows.PART_COLUMNS}) VALUES (?, ?, ?, ?, ?)",
                *values.toTypedArray()
            )
            true
        }
    }

    // Inside the caller's transaction.
    private fun deleteRow(connection: SQLiteConnection, id: TransferId): Long {
        val newest = storedRevision(connection, id)?.revision ?: tombstone(connection, id) ?: 0
        connection.exec("DELETE FROM parts WHERE transfer_id = ?", id.value)
        connection.exec("DELETE FROM transfers WHERE id = ?", id.value)
        connection.exec("INSERT OR REPLACE INTO tombstones (id, revision) VALUES (?, ?)", id.value, newest + 1)
        return newest + 1
    }

    private class StoredRevision(val revision: Long, val uploadId: String?)

    private fun storedRevision(connection: SQLiteConnection, id: TransferId): StoredRevision? =
        connection.prepare("SELECT revision, upload_id FROM transfers WHERE id = ?").use { statement ->
            statement.bindText(1, id.value)
            if (!statement.step()) return@use null
            StoredRevision(statement.getLong(0), if (statement.isNull(1)) null else statement.getText(1))
        }

    private fun tombstone(connection: SQLiteConnection, id: TransferId): Long? =
        connection.queryLong("SELECT revision FROM tombstones WHERE id = ?", id.value)

    private fun explain(reason: MemoryOnlyReason): String = when (reason) {
        MemoryOnlyReason.LOCK_HELD_ELSEWHERE -> "another process holds it, so they won't resume after the app restarts"
        MemoryOnlyReason.HELD_IN_THIS_JVM -> "another store in this process holds it"
        MemoryOnlyReason.LOCKED_BY_OTHER_CODE -> "other code in this process locks its lock file"
        MemoryOnlyReason.NEWER_VERSION -> "a newer version of AmplifyS3Client wrote it, so it is left as it is"
        MemoryOnlyReason.OTHER_SCOPE -> "it belongs to another bucket or region, so it is left as it is"
    }

    // A new exception for each throw: one caller's scope adds its own failures to a thrown one as suppressed.
    private fun AmplifyS3TransferException.fresh() =
        AmplifyS3TransferException(message.orEmpty(), recoverySuggestion, cause)

    companion object {
        /** How long after a failed open the next call tries again, but for a locked user's; calls before then fail. */
        val RETRY_AFTER: Duration = 30.seconds

        /** The suffix a damaged store and its side files are set aside under; one generation is kept. */
        const val CORRUPT_SUFFIX = ".corrupt"

        private val RETRY_AFTER_NANOS = RETRY_AFTER.inWholeNanoseconds

        private const val BUSY_TIMEOUT_MS = 2_000

        private const val READ_ACTION = "could not read its records"

        private const val FAILED_CHECK = "a failed integrity check"

        /** The store of [scope] for a client: in [base], the client's test directory, or else `noBackupFilesDir`. */
        fun create(
            context: Context,
            base: File?,
            scope: ScopeKey,
            lane: CoroutineDispatcher,
            clock: EngineClock,
            logger: Logger
        ) = SQLiteTransferStore(
            scope = scope,
            directory = { TransferStoreLocation.directory(context, base) },
            lane = lane,
            clock = clock,
            logger = logger,
            userUnlocked = { isUserUnlocked(context) }
        )

        /** Whether credential-encrypted storage, which holds `noBackupFilesDir`, is readable: from the first unlock. */
        fun isUserUnlocked(context: Context): Boolean =
            (context.getSystemService(Context.USER_SERVICE) as? UserManager)?.isUserUnlocked ?: true
    }
}
