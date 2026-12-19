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

import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.store.PartRecord
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.StoredTransfer
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStore
import com.amplifyframework.storage.s3.client.internal.store.TransferTable
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * A store that keeps its records in a [TransferTable], as the in-memory store does, in [mode], and records every call
 * it is given, in order, as a line: "open", "load", "upsert <id> <revision> <status>", "part <id> <number>
 * <revision>", "delete <id>", "delete-all <id> <id> …" or "close". A call whose line [failing] picks is recorded,
 * then throws what [failure] makes, as a full disk would; a call first waits at the gate [holding] gives its line, if
 * any, so a test holds the writer, and with [shielded] it waits there through its caller's cancellation, as a SQLite
 * call runs to its end. Unlike the in-memory store, it can still be read once closed.
 */
internal class RecordingTransferStore(
    private val mode: StoreMode = StoreMode.Persistent,
    @Volatile var failing: (String) -> Boolean = { false },
    private val failure: () -> Throwable = {
        AmplifyS3TransferException("The test store failed on purpose.", "Nothing to do.")
    }
) : TransferStore {
    private val lock = ReentrantLock()
    private val table = TransferTable()
    private val lines = mutableListOf<String>()
    private val upsertedRecords = mutableListOf<TransferRecord>()

    // Guarded by lock: every gate a call has waited at, for release.
    private val gates = mutableListOf<CompletableDeferred<Unit>>()

    /** The gate a call with this line waits at until it completes; null lets the call through. */
    @Volatile
    var holding: (String) -> CompletableDeferred<Unit>? = { null }

    /** Whether a held call waits at its gate even once its caller is cancelled. */
    @Volatile
    var shielded = false

    /** Makes every call wait at [gate]. */
    fun holdAll(gate: CompletableDeferred<Unit>) {
        holding = { gate }
    }

    /** Holds no call from now on, and lets through every call waiting at a gate, a shielded one included. */
    fun release() {
        val held = lock.withLock {
            holding = { null }
            shielded = false
            gates.toList()
        }
        held.forEach { it.complete(Unit) }
    }

    /** Every call so far, as its line, oldest first. */
    val log: List<String>
        get() = lock.withLock { lines.toList() }

    /** The writes so far: the lines of upserts, parts and deletes. */
    val writes: List<String>
        get() = log.filter { it.startsWith("upsert") || it.startsWith("part") || it.startsWith("delete") }

    /** Every record an upsert gave it without failing, oldest first, those its revision refused included. */
    val upserted: List<TransferRecord>
        get() = lock.withLock { upsertedRecords.toList() }

    /** What a load would return now, without counting as one. */
    val stored: List<StoredTransfer>
        get() = lock.withLock { table.load() }

    /** Holds [records], as an earlier launch left them, without recording writes. */
    fun seed(vararg records: TransferRecord) = lock.withLock { records.forEach { table.upsert(it) } }

    /** Holds [parts] of records seeded before, each at its record's next revision, as an earlier launch wrote them. */
    fun seedParts(vararg parts: PartRecord) = lock.withLock {
        parts.forEach { part ->
            val record = checkNotNull(table.load().firstOrNull { it.record.id == part.transferId }).record
            check(table.upsertPart(part, record.revision + 1)) { "A seeded part should be written." }
        }
    }

    override suspend fun open(): StoreMode = call("open") { mode }

    override suspend fun load(): List<StoredTransfer> = call("load") { table.load() }

    override suspend fun upsert(record: TransferRecord): Boolean =
        call("upsert ${record.id.value} ${record.revision} ${record.status.storedName}") {
            upsertedRecords += record
            table.upsert(record)
        }

    override suspend fun upsertPart(part: PartRecord, revision: Long): Boolean =
        call("part ${part.transferId.value} ${part.number} $revision") { table.upsertPart(part, revision) }

    override suspend fun delete(id: TransferId): Long = call("delete ${id.value}") { table.delete(id) }

    override suspend fun deleteAll(ids: List<TransferId>): List<Long> =
        call("delete-all ${ids.joinToString(" ") { it.value }}") { ids.map { table.delete(it) } }

    override suspend fun close() = call("close") {}

    private suspend fun <T> call(line: String, block: () -> T): T {
        // Taken under the lock, so a release either sees the gate or comes before it.
        lock.withLock { holding(line)?.also { gates += it } }?.let { gate ->
            if (shielded) withContext(NonCancellable) { gate.await() } else gate.await()
        }
        lock.withLock { lines += line }
        if (failing(line)) throw failure()
        return lock.withLock { block() }
    }
}
