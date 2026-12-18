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

import com.amplifyframework.foundation.logging.Logger
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.registry.Hash16
import com.amplifyframework.storage.s3.client.internal.store.PartRecord
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.StoredTransfer
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStore
import com.amplifyframework.storage.s3.client.internal.store.TransferStoreFailure
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/**
 * Writes a coordinator's records to its store one at a time, in the order the pump queued them, on [scope]'s one
 * lane, and acknowledges each, saved or not. No write overtakes an earlier one, so a stale upsert can never follow its
 * transfer's delete and bring it back (SW-C9); loads are ordered with the writes, and so are the deletes of the files a
 * finished transfer leaves, so its record never goes before them (§5.15).
 * - A store failure never fails a transfer: after a failed write the transfer runs unsaved. Its record is deleted, so
 *   nothing stale is left to resume, and its later writes are skipped. A throwable of any kind costs only its item.
 * - A delete that fails goes into a pending set, retried before each later write of its transfer, after any write
 *   that succeeds, and at [close] (MC 17).
 * - The store logs its own failures, once; the writer logs only transfer IDs, at debug.
 */
internal class StoreWriter(
    private val store: TransferStore,
    private val scope: CoroutineScope,
    private val hash16: Hash16,
    private val logger: Logger,
    private val acknowledge: (StoreToken) -> Unit,
    private val loaded: (epoch: Int, result: LoadResult) -> Unit,
    // The scope's staging directory, which reads the app's directory: read here, off the pump, by a load that needs it.
    private val stagingDirectory: () -> File = { error("This store's scope stages nothing.") },
    /** Where a read for startup cleanup's re-run goes (§5.18). */
    private val reread: (run: Int, result: LoadResult) -> Unit = { _, _ -> },
    /** Whether the store's file exists, read on the lane only after a load that couldn't reach the store. */
    private val storeExists: () -> Boolean = { true }
) {
    /** One write of one transfer. */
    sealed interface Write {
        data class Upsert(val record: TransferRecord) : Write

        /** A part's record, as revision [revision] of its transfer. */
        data class Part(val part: PartRecord, val revision: Long) : Write

        data object Delete : Write

        /**
         * Startup cleanup's deletes of [ids], in one store transaction (§5.18); should it fail, each goes alone, so one
         * that can't costs only itself.
         */
        data class DeleteAll(val ids: List<TransferId>) : Write
    }

    private sealed interface Item {
        class Write(val write: StoreWriter.Write, val token: StoreToken) : Item

        /** A read for load [epoch], or with [cleanup] for startup cleanup's re-run [epoch]. */
        class Load(val epoch: Int, val cleanup: Boolean = false) : Item

        /** The files [files] gives, found on the writer's lane when the item's turn comes. */
        class DeleteFiles(val transfer: TransferId, val files: () -> List<File>) : Item

        class Flush(val done: CompletableDeferred<Unit>) : Item
    }

    private val items = Channel<Item>(Channel.UNLIMITED)

    // Both touched only by the writer's coroutine.
    private val unsaved = HashSet<TransferId>()
    private val pendingDeletes = LinkedHashSet<TransferId>()

    private val job: Job = scope.launch {
        for (item in items) {
            // A halt drops what is still queued, even while the writer runs (§7 rule 6).
            ensureActive()
            try {
                when (item) {
                    is Item.Write -> write(item.write, item.token)
                    is Item.Load -> if (item.cleanup) reread(item.epoch, load()) else loaded(item.epoch, load())
                    is Item.DeleteFiles -> delete(item.transfer, item.files())
                    is Item.Flush -> item.done.complete(Unit)
                }
            } catch (e: Throwable) {
                // Only a halt's own cancellation ends the writer: anything else costs this item, not the later ones.
                if (e is CancellationException && !isActive) throw e
                logger.debug { "The writer of store $hash16 dropped an item on ${e.javaClass.name}." }
            }
        }
        // A close gets here, its queued items done, so a pending delete gets its last try. A writer halted during its
        // last item may too, but each retry throws at its check before any store call; other halts throw above.
        retryPendingDeletes()
    }

    /** Queues [write] as [token]; false once the writer is closed or halted, when the write is dropped. */
    fun enqueue(write: Write, token: StoreToken): Boolean = items.trySend(Item.Write(write, token)).isSuccess

    /** Queues load [epoch], whose result comes to the loaded callback; false once the writer is closed or halted. */
    fun load(epoch: Int): Boolean = items.trySend(Item.Load(epoch)).isSuccess

    /** Queues startup cleanup's read for re-run [run], whose result comes to the reread callback; false once closed. */
    fun read(run: Int): Boolean = items.trySend(Item.Load(run, cleanup = true)).isSuccess

    /** Queues deleting [files] of transfer [transfer], after every write queued before; false once closed. */
    fun deleteFiles(transfer: TransferId, files: List<File>): Boolean = deleteFiles(transfer) { files }

    /** As [deleteFiles], with [files] called on the writer's lane, so a path read only off the pump is read there. */
    fun deleteFiles(transfer: TransferId, files: () -> List<File>): Boolean =
        items.trySend(Item.DeleteFiles(transfer, files)).isSuccess

    /** Returns once every item queued before the call is done, or once the writer is closed or halted; tests only. */
    suspend fun flush() {
        val done = CompletableDeferred<Unit>()
        if (!items.trySend(Item.Flush(done)).isSuccess) return
        // A halt drops the item, so the writer's end returns too.
        select {
            done.onAwait {}
            job.onJoin {}
        }
    }

    /** Refuses later items, finishes the queued ones, retries the pending deletes and closes the store. */
    suspend fun close() {
        items.close()
        job.join()
        store.close()
    }

    /**
     * Stops at once, without suspending, as a process death does: a busy writer makes no store call after the one
     * under way, and, cancelled before its queue closes, not even an idle one makes another queued write or close()'s
     * retries of its pending deletes; tests only.
     */
    fun halt() {
        job.cancel()
        items.close()
    }

    /** Once [halt]ed: returns when the writer has ended, after closing the store, which lets go of its file. */
    suspend fun awaitHalt() {
        job.join()
        store.close()
    }

    private suspend fun write(write: Write, token: StoreToken) {
        val id = token.transfer
        try {
            if (write is Write.DeleteAll) {
                deleteAll(write.ids)
            } else if (id in unsaved) {
                // Skipped, but its record may still be in the store.
                if (id in pendingDeletes) retryDelete(id)
            } else if (attempt { apply(write, id) }) {
                if (pendingDeletes.isNotEmpty()) retryPendingDeletes()
            } else {
                unsaved += id
                logger.debug { "Transfer ${id.value} in store $hash16 is no longer saved: a write failed." }
                // A failed record or part write leaves a stale record unless this delete succeeds.
                if (write == Write.Delete || !attempt { store.delete(id) }) {
                    pendingDeletes += id
                    logger.debug { "Transfer ${id.value}'s record in store $hash16 is deleted later." }
                }
            }
        } finally {
            acknowledge(token)
        }
    }

    private suspend fun apply(write: Write, id: TransferId) {
        when (write) {
            is Write.Upsert -> store.upsert(write.record)
            is Write.Part -> store.upsertPart(write.part, write.revision)
            Write.Delete -> store.delete(id)
            is Write.DeleteAll -> store.deleteAll(write.ids)
        }
    }

    // A transfer whose write failed had its record deleted then, unless that delete is pending, which this retries.
    private suspend fun deleteAll(ids: List<TransferId>) {
        val batch = ids.filter { it !in unsaved || it in pendingDeletes }
        if (batch.isEmpty()) return
        if (attempt { store.deleteAll(batch) }) {
            pendingDeletes -= batch.toSet()
            if (pendingDeletes.isNotEmpty()) retryPendingDeletes()
            return
        }
        batch.forEach { id ->
            if (attempt { store.delete(id) }) {
                pendingDeletes -= id
            } else {
                pendingDeletes += id
                logger.debug { "Transfer ${id.value}'s record in store $hash16 is deleted later." }
            }
        }
    }

    // A file that can't be deleted stays, and only its transfer's ID is logged.
    private fun delete(id: TransferId, files: List<File>) {
        files.forEach { file ->
            if (!file.delete() && file.exists()) {
                logger.debug { "A file of transfer ${id.value} in store $hash16 could not be deleted." }
            }
        }
    }

    private suspend fun retryPendingDeletes() {
        pendingDeletes.toList().forEach { retryDelete(it) }
    }

    private suspend fun retryDelete(id: TransferId) {
        if (attempt { store.delete(id) }) pendingDeletes -= id
    }

    // Whether [block] returned rather than threw, whatever it threw; the store has logged its own failures. Only a
    // halt's cancellation escapes, before any store call it would have made: a call already made runs to its end.
    private suspend fun attempt(block: suspend () -> Unit): Boolean = try {
        currentCoroutineContext().ensureActive()
        block()
        true
    } catch (e: Throwable) {
        if (e is CancellationException && !currentCoroutineContext().isActive) throw e
        false
    }

    private suspend fun load(): LoadResult = try {
        currentCoroutineContext().ensureActive()
        when (val mode = store.open()) {
            StoreMode.Persistent -> {
                // A halt while the open ran stops the load here: no store call follows the one under way.
                currentCoroutineContext().ensureActive()
                val transfers = store.load()
                LoadResult.Records(transfers, stagingDirectoryFor(transfers))
            }
            is StoreMode.MemoryOnly -> LoadResult.MemoryOnly(mode.reason)
        }
    } catch (e: Throwable) {
        if (e is CancellationException && !currentCoroutineContext().isActive) throw e
        LoadResult.Unreadable(e as? AmplifyS3TransferException ?: TransferStoreFailure.read(e), saved = saved())
    }

    // A check that throws counts as a file, which something saved may wait in.
    private fun saved(): Boolean = try {
        storeExists()
    } catch (e: Exception) {
        true
    }

    // Read only for an unfinished uploadData's staged copy; one that can't be read loads the records with none.
    private fun stagingDirectoryFor(transfers: List<StoredTransfer>): File? {
        val named = transfers.any { (record) ->
            record.kind == TransferKind.UPLOAD_DATA && !record.isTerminal && record.stagedName != null
        }
        if (!named) return null
        return try {
            stagingDirectory()
        } catch (e: Exception) {
            logger.debug { "The writer of store $hash16 could not read its staging directory, on ${e.javaClass.name}." }
            null
        }
    }
}
