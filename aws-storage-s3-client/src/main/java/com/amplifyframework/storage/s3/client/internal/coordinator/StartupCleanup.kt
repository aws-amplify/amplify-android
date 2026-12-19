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
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.machines.SourceIdentity
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.StoredError
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.FileInspector
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.UploadSourceErrors
import com.amplifyframework.storage.s3.client.internal.transport.isDirectory
import com.amplifyframework.storage.s3.client.internal.transport.isRegularFile
import com.amplifyframework.storage.s3.client.internal.transport.storedIdentity
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Startup cleanup (§5.18, D51): what earlier launches left in a store that holds its file, so only the scope lock's
 * holder runs it (G9). It never ages out a transfer that is paused, moving or has an upload ID, and never aborts one
 * that can resume. Confined to its coordinator's pump; its file work runs as effects; it logs counts and upload IDs,
 * never a key or a path.
 * - As reattach rebuilds the load's records, an unfinished one that had not run for 7 days fails rather than restart.
 * - Once a client's context is available, finished records' owed aborts are sent, results no one had for 7 days go,
 *   finished downloads' partials go, rebuilt uploads' files are checked, and the staging directory is swept.
 * - Every 24 h of process life on the monotonic clock, which stops in deep sleep (D52), while the store has records,
 *   it runs again from a new read of the store.
 */
internal class StartupCleanup(private val host: Host) {
    /** What the cleanup asks of its coordinator, on the pump. */
    interface Host {
        val scope: ScopeKey
        val logger: Logger
        val inspector: FileInspector

        /** The scope's staging directory, read only off the pump. */
        val stagingDirectory: () -> File

        fun wallNow(): Long

        /** Whether a transfer of this process holds [id], whose record is then that transfer's to settle. */
        fun isLive(id: TransferId): Boolean

        /** The record of transfer [id] here while it is unfinished; null once it has finished or gone. */
        fun unfinishedRecord(id: TransferId): TransferRecord?

        /** The record of the result kept for a list as [id]; null for none, as once a list has handed it out. */
        fun keptRecord(id: TransferId): TransferRecord?

        /** Kept result [id], if there is one, holds [record] from now on, so a list's later write follows it. */
        fun keepRecord(id: TransferId, record: TransferRecord)

        /** Kept result [id] leaves the list, as its record goes. */
        fun dropKept(id: TransferId)

        /** Gives transfer [id] here the verdict [error] as `TransferEvent.Fail`, unless it finished; whether it did. */
        fun failTransfer(id: TransferId, error: AmplifyS3Exception): Boolean

        /** Queues [write] of transfer [id], which no entry runs, after every write queued before. */
        fun write(id: TransferId, write: StoreWriter.Write)

        /** Queues deleting [files] of transfer [id], after every write queued before. */
        fun deleteFiles(id: TransferId, files: List<File>)

        /** Queues deleting transfer [id]'s staged copy [name], after every write queued before. */
        fun deleteStaged(id: TransferId, name: String)

        /** Launches the cleanup's [request] on the blocking-I/O lane; its outcome comes back here. */
        fun launch(request: EffectRequest)

        /** Aborts were queued: the coordinator sends those the gate and the cap allow. */
        fun abortsQueued()

        /** A run ended; [readRecords] says whether the store held, or may hold, any record. */
        fun runEnded(readRecords: Boolean)
    }

    private sealed interface Phase {
        /** No read of the store has been applied: before the load, or while it is memory-only or out of reach. */
        data object Idle : Phase

        /** Prepared from a read; waits for a client's context. */
        class Due(val work: Work) : Phase

        /** Started; the sweep's listing is still to come. */
        class Started(val keptFiles: Set<String>, val readRecords: Boolean) : Phase

        /** The last run ended; the next comes with the coordinator's 24 h deadline. */
        data object Done : Phase

        /** A re-run's read of the store is out. */
        data object Reading : Phase
    }

    // What a run acts on besides the transfers the coordinator runs: the finished records the store held when it was
    // read, the rebuilt uploads whose files it checks, and the staged copies of the records reattach failed at this
    // load, which the sweep spares: the writer deletes a stale record's, or an uploadData's, after its failed record.
    private class Work(
        val finished: List<Finished>,
        val uploads: List<TransferId>,
        val keptFiles: Set<String>,
        val readRecords: Boolean
    )

    // A finished record the store held; [kept] if a list could hand it out as it was read.
    private class Finished(val record: TransferRecord, val kept: Boolean)

    // A finished record that waits for its upload's abort; [removes] says whether it goes once that settles, as one
    // stale by then does too, and [kept] whether it is a result kept for a list, whose entry its settle updates.
    private class Waiting(val record: TransferRecord, val removes: Boolean, val kept: Boolean)

    private var phase: Phase = Phase.Idle

    // The records waiting for each upload's abort, by upload ID (T4), and the aborts queued for the cap, in order.
    private val waiting = HashMap<String, MutableList<Waiting>>()
    private val queued = ArrayDeque<QueuedAbort>()

    // The records an abort settled while a re-run's read was out or waited for a context, which that read predates.
    private val settledSinceRead = HashSet<TransferId>()

    /** Whether a read is prepared and waits for a client's context. */
    val isDue: Boolean
        get() = phase is Phase.Due

    /** Whether the last run has ended. */
    val isDone: Boolean
        get() = phase == Phase.Done

    /** Whether aborts of the cleanup's wait for the gate or the cap. */
    val hasQueuedAborts: Boolean
        get() = queued.isNotEmpty()

    /**
     * Fails [record], unfinished, which reattach rebuilt a machine for, if it had not run for 7 days: written failed
     * now, and then its partial and staged copy deleted; needs no context, as it has nothing in S3 to abort. Returns
     * that failed record, or null for one that isn't stale, which reattach takes in.
     */
    fun failIfStale(record: TransferRecord): TransferRecord? {
        val now = host.wallNow()
        val failure = staleFailure(record, now) ?: return null
        return fail(record, failure, now)
    }

    /**
     * Keeps what a run acts on of [records], a read of the store as reattach left it, each record it failed as its
     * failed copy, but for the records of the transfers here: of those, the [rebuilt] ones' files are checked. The
     * records of [failed] were failed as they were applied, those of [stale] for their age, so this run's sweep spares
     * their staged copies; the writer deletes a stale record's, or an uploadData's, after its failed record. An
     * unfinished record is its transfer's, or the next load's.
     */
    fun prepare(
        records: List<TransferRecord>,
        rebuilt: Set<TransferId> = emptySet(),
        stale: Set<TransferId> = emptySet(),
        failed: Set<TransferId> = stale
    ) {
        if (phase != Phase.Idle && phase != Phase.Reading) return
        val finished = ArrayList<Finished>()
        val uploads = ArrayList<TransferId>()
        val keptFiles = HashSet<String>()
        for (record in records) {
            if (record.id in rebuilt) {
                uploads += record.id
                continue
            }
            if (host.isLive(record.id) || !record.isTerminal) continue
            // Nothing reads a finished record's staged copy again; one failed here goes only after its failed record.
            if (record.id in failed) record.stagedName?.let(keptFiles::add)
            finished += Finished(record, kept = host.keptRecord(record.id) != null)
        }
        phase = Phase.Due(Work(finished, uploads, keptFiles, readRecords = records.isNotEmpty()))
        log(
            "read ${records.size} saved transfers for its cleanup; ${stale.size} that had not run for more than " +
                "$STALE_DAYS days failed."
        )
    }

    /**
     * Starts the prepared run, if one waits, with [context], a client's context its caller holds a user of meanwhile,
     * which its aborts are sent with: only the queued aborts hold it, each with a user of its own from its queueing,
     * past the run while the gate is closed or the cap is full, until its last try is answered, so it is sent though
     * its client closed or was collected meanwhile, as in Swift.
     * A result kept for a list that a list has handed out since is delivered, and one stale now leaves the list.
     */
    fun startIfDue(context: ServiceContext) {
        val due = phase as? Phase.Due ?: return
        val work = due.work
        val now = host.wallNow()
        val removals = ArrayList<TransferId>()
        var aborts = 0
        for (finished in work.finished) {
            val id = finished.record.id
            // A transfer here took the record in since the read: it settles it.
            if (host.isLive(id)) continue
            // An abort settled it since the read, whose copy predates that settle's write.
            if (id in settledSinceRead) continue
            val kept = if (finished.kept) host.keptRecord(id) else null
            // Handed out since: its record is gone, or written delivered while its abort is owed.
            val delivered = finished.record.delivered || (finished.kept && kept == null)
            val record = kept ?: finished.record
            // In order with the writes, so before its record goes (§5.15).
            partialOf(record)?.let { host.deleteFiles(id, listOf(it)) }
            val stale = !delivered && isStale(record, now)
            if (stale && kept != null) host.dropKept(id)
            if (record.owesAbort) {
                queueAbort(Waiting(record, removes = delivered || stale, kept = kept != null && !stale), context)
                aborts += 1
            } else if (stale) {
                removals += id
            }
        }
        settledSinceRead.clear()
        deleteAll(removals)
        phase = Phase.Started(work.keptFiles, work.readRecords)
        host.abortsQueued()
        val sources = work.uploads.mapNotNull { host.unfinishedRecord(it)?.let(::checkedSource) }
        if (sources.isNotEmpty()) host.launch(EffectRequest.CheckSources(sources, host.inspector))
        host.launch(EffectRequest.ListStaging(host.stagingDirectory))
        log(
            "starts its cleanup: $aborts finished transfers' multipart uploads to abort, ${removals.size} finished " +
                "transfers no list had for more than $STALE_DAYS days to remove, and ${sources.size} uploads' local " +
                "files to check."
        )
    }

    /**
     * The next queued abort to send, taken off the queue with the user of its context it holds, which the caller then
     * keeps until its last try is answered; null for none. One whose records an abort of a transfer's own settled
     * meanwhile is dropped, its user given back, and so is one whose upload such an abort has in flight (T4): its
     * records wait for that abort's answer.
     */
    fun nextAbort(inFlight: Set<String>): QueuedAbort? {
        while (true) {
            val next = queued.removeFirstOrNull() ?: return null
            val uploadId = next.request.uploadId
            if (uploadId in waiting && uploadId !in inFlight) return next
            next.context.release()
        }
    }

    /** Whether records of the cleanup's wait for the abort of [uploadId], queued or in flight. */
    fun waitsFor(uploadId: String): Boolean = uploadId in waiting

    /**
     * Forgets the abort of [uploadId] the coordinator took but couldn't make a run of, having given back its user: its
     * records wait for a later run.
     */
    fun dropAbort(uploadId: String) {
        waiting.remove(uploadId)
    }

    /** Gives back the user each queued abort holds, as its coordinator stops for good: none is sent. */
    fun releaseQueued() {
        queued.forEach { it.context.release() }
        queued.clear()
    }

    /**
     * An abort of [uploadId], the cleanup's or a transfer's own, ended with [answer]. Cleared or refused, its records
     * settle; failed, only those last written more than 7 days ago do, and the rest wait for a later run (D51). A
     * settled record goes if it was to go when queued, is stale now, or is a kept result a list handed out since; else
     * it is kept without its upload ID, and so is its kept result's entry; a re-run's read that predates that write
     * leaves it.
     */
    fun abortEnded(uploadId: String, answer: AbortAnswer) {
        val records = waiting.remove(uploadId) ?: return
        val now = host.wallNow()
        val settled = if (answer == AbortAnswer.FAILED) records.filter { isStale(it.record, now) } else records
        // Its writes queue after a read out now, or one waiting for a context, whose copies would abort it again.
        if (phase == Phase.Reading || phase is Phase.Due) settled.forEach { settledSinceRead += it.record.id }
        val removed = ArrayList<TransferId>()
        val rewritten = ArrayList<TransferRecord>()
        settled.forEach { waited ->
            val id = waited.record.id
            val kept = if (waited.kept) host.keptRecord(id) else null
            // Decided now: an abort may have waited past the 7 days for the gate (G1), or across a re-run's read.
            if (waited.removes || (waited.kept && kept == null) || isStale(waited.record, now)) {
                if (kept != null) host.dropKept(id)
                removed += id
            } else {
                rewritten += kept ?: waited.record
            }
        }
        deleteAll(removed)
        // A rewrite dates nothing (§5.11), so a kept result's 7 days still run from its terminal write.
        rewritten.forEach { record ->
            val written = record.copy(revision = record.revision + 1, uploadId = null)
            host.write(record.id, StoreWriter.Write.Upsert(written))
            host.keepRecord(record.id, written)
        }
        // The upload ID, which is neither a key nor a path, so that the upload can be found.
        if (answer == AbortAnswer.REFUSED) {
            host.logger.warn {
                "Transfer coordinator ${host.scope.hash16} was refused the abort of multipart upload $uploadId " +
                    "(AccessDenied): the credentials need s3:AbortMultipartUpload. No record keeps the upload; its " +
                    "parts stay until the bucket's lifecycle rule removes them."
            }
        }
        if (answer == AbortAnswer.FAILED && settled.isNotEmpty()) {
            host.logger.warn {
                "Transfer coordinator ${host.scope.hash16} gives up on the abort of a multipart upload that has " +
                    "failed for more than $STALE_DAYS days, which ${settled.size} records named; its parts stay " +
                    "until the bucket's lifecycle rule removes them."
            }
        }
        if (answer == AbortAnswer.FAILED && settled.size < records.size) {
            host.logger.warn {
                "Transfer coordinator ${host.scope.hash16} could not abort multipart upload $uploadId, whose " +
                    "parts S3 keeps until a later cleanup aborts it, for at most $STALE_DAYS days, or the " +
                    "bucket's lifecycle rule removes them."
            }
        }
    }

    /**
     * Gives each rebuilt upload whose file the check found missing or changed the verdict as `TransferEvent.Fail`, as
     * Swift's `.fail` does, for its machine to decide; one that has finished or gone since gets nothing, uncounted.
     */
    fun sourcesChecked(failures: List<SourceFailure>) {
        var found = 0
        failures.forEach { failure -> if (host.failTransfer(failure.id, failure.error)) found += 1 }
        log("found $found unfinished uploads of its store whose local file is missing or changed.")
    }

    /**
     * Deletes each entry of the staging directory, of [names], but a transfer's here, checked now, after the listing,
     * so a transfer submitted meanwhile keeps its file; unparseable names go too, and so do the copies of results kept
     * for a list, which need none, but not a copy a record failed at this load names: the writer deletes a stale
     * record's, or an uploadData's, after its failed record, and a later run sweeps any other.
     */
    fun stagingListed(names: List<String>) {
        val started = phase as? Phase.Started ?: return
        phase = Phase.Done
        val unneeded = names.filter { name ->
            name !in started.keptFiles && stagedTransferId(name)?.let(host::isLive) != true
        }
        if (unneeded.isNotEmpty()) {
            host.launch(EffectRequest.DeleteStaged(host.stagingDirectory, unneeded, host.inspector))
        }
        log("deletes ${unneeded.size} of the ${names.size} entries of its staging directory, which no transfer needs.")
        host.runEnded(started.readRecords)
    }

    /** The sweep's deletes ended: [swept] says how many went and how many stayed. */
    fun swept(swept: EffectOutcome.Swept?) {
        if (swept == null || swept.left == 0) return
        log("left ${swept.left} entries of its staging directory it could not delete.")
    }

    /** Takes the next run's turn if the last one has ended: then the coordinator reads the store for it. */
    fun rerun(): Boolean {
        if (phase != Phase.Done) return false
        phase = Phase.Reading
        return true
    }

    /** A re-run's read of the store: prepared as the first run's records are; a failed one ends the run. */
    fun read(result: LoadResult) {
        if (phase != Phase.Reading) return
        if (result is LoadResult.Records) {
            prepare(result.transfers.map { it.record })
        } else {
            phase = Phase.Done
            settledSinceRead.clear()
            // A store that couldn't be read may still hold records: the next run comes as after any other.
            host.runEnded(readRecords = true)
        }
    }

    /** What the cleanup holds, for tests: its phase, the queued aborts' upload IDs and those records wait for. */
    fun snapshot(nextRunAt: Long?) = CleanupSnapshot(
        phase = phase.javaClass.simpleName,
        queuedAborts = queued.map { it.request.uploadId },
        waitingAborts = waiting.keys.toSet(),
        nextRunAt = nextRunAt
    )

    // Writes [record] failed with [error] at its next revision, dated [now], then deletes, each only by its own name,
    // an upload's staged copy, as a transfer's own goes after its terminal record (T3), and a download's partial, as a
    // cancel's does; a failed download deletes its partial first, and either order survives a death.
    private fun fail(record: TransferRecord, error: AmplifyS3Exception, now: Long): TransferRecord {
        val failed = record.copy(
            revision = record.revision + 1,
            status = TransferStatus.FAILED,
            updatedAtMs = now,
            delivered = false,
            lastError = StoredError.of(error)
        )
        host.write(record.id, StoreWriter.Write.Upsert(failed))
        partialOf(failed)?.let { host.deleteFiles(record.id, listOf(it)) }
        failed.stagedName?.takeIf { stagedTransferId(it) == record.id }?.let { host.deleteStaged(record.id, it) }
        return failed
    }

    // Queues the abort of [record]'s upload unless an earlier record has (T4), with a user of [context] of its own; the
    // record waits for it either way.
    private fun queueAbort(record: Waiting, context: ServiceContext) {
        val uploadId = record.record.uploadId ?: return
        val records = waiting[uploadId]
        if (records == null) {
            context.retain()
            waiting[uploadId] = mutableListOf(record)
            val target = ObjectTarget(host.scope, record.record.key, record.record.accelerate)
            queued.addLast(QueuedAbort(AbortRequest(target, uploadId), context))
        } else if (records.none { it.record.id == record.record.id }) {
            records += record
        }
    }

    // One write for all of [ids], so a store full of stale results is emptied in one transaction (§5.18).
    private fun deleteAll(ids: List<TransferId>) {
        if (ids.isNotEmpty()) host.write(ids.first(), StoreWriter.Write.DeleteAll(ids))
    }

    private fun log(message: String) {
        host.logger.debug { "Transfer coordinator ${host.scope.hash16} $message" }
    }

    companion object {
        /** How many days a record may go unwritten before the cleanup takes it as stale. */
        const val STALE_DAYS = 7

        /** [STALE_DAYS] in wall-clock milliseconds: a record last written longer ago is stale; exactly this, not. */
        const val STALE_AGE_MS = STALE_DAYS * 86_400_000L

        /** The most aborts in flight at once, a transfer's own and the cleanup's alike. */
        const val ABORT_LIMIT = 4

        /**
         * How often the cleanup runs again while the store has records: 24 h of the monotonic clock's nanoseconds,
         * which, as `System.nanoTime`'s, stop in deep sleep (D52), so on a device that sleeps it comes later by the
         * wall clock.
         */
        const val RERUN_INTERVAL = 86_400_000_000_000L

        /** Whether [record] was last written more than [STALE_AGE_MS] before [wallNow], by the wall clock (D52). */
        fun isStale(record: TransferRecord, wallNow: Long): Boolean = record.updatedAtMs < wallNow - STALE_AGE_MS

        /** What a transfer of [kind] that had not run for 7 days fails with: nothing in S3 to resume or abort. */
        fun staleFailure(kind: TransferKind): AmplifyS3TransferException {
            val noun = if (kind == TransferKind.DOWNLOAD_FILE) "download" else "upload"
            return AmplifyS3TransferException(
                "The $noun had not run for more than $STALE_DAYS days, so it was stopped.",
                "Start the $noun again."
            )
        }

        // The failure of an unfinished [record] as reattach rebuilds it: a stale one's, which isn't paused or moving
        // and has no upload ID, which ListParts, HeadObject and the file check decide (D51); null for any other.
        private fun staleFailure(record: TransferRecord, wallNow: Long): AmplifyS3TransferException? {
            val kind = record.kind as? TransferKind ?: return null
            val status = record.status as? TransferStatus ?: return null
            val ages = status == TransferStatus.WAITING || status == TransferStatus.IN_PROGRESS
            return if (ages && record.uploadId == null && isStale(record, wallNow)) staleFailure(kind) else null
        }

        // A rebuilt uploadFile upload's file and the identity its record saved; null for one that saved no whole
        // identity. A paused one's missing file is left to its resume, as Swift leaves it: its volume may come back.
        private fun checkedSource(record: TransferRecord): CheckedSource? {
            if (record.kind != TransferKind.UPLOAD_FILE || record.status !is TransferStatus) return null
            val file = record.localPath?.takeIf { it.isAbsolute } ?: return null
            val stored = storedIdentity(
                size = record.sourceSize ?: return null,
                mtimeNs = record.sourceMtimeNs ?: return null,
                ctimeNs = record.sourceCtimeNs ?: return null,
                inode = record.sourceInode ?: return null,
                device = record.sourceDevice ?: return null
            )
            return CheckedSource(record.id, file, stored, waitsForResume = record.status == TransferStatus.PAUSED)
        }

        // A file download's partial beside its local file, as its record names it; none once it completed, as its
        // rename took the partial. Only a name that carries the transfer's ID, so no record can name another file.
        private fun partialOf(record: TransferRecord): File? {
            if (record.kind != TransferKind.DOWNLOAD_FILE || record.status == TransferStatus.COMPLETED) return null
            val name = record.partialName?.takeIf { it.contains("amplify-s3-${record.id.value}") } ?: return null
            return record.localPath?.parentFile?.let { File(it, name) }
        }
    }
}

/** An abort of the cleanup's waiting for the gate or the cap, with the context it is sent with and a user of it. */
internal class QueuedAbort(val request: AbortRequest, val context: ServiceContext) {
    override fun toString(): String = "QueuedAbort(${request.uploadId})"
}

/**
 * A rebuilt upload [id]'s file and the identity its record saved, for startup cleanup's check (§5.18);
 * [waitsForResume] for a paused upload, whose missing file is left to its resume, as one on an SD card or a USB drive
 * not mounted now may come back.
 */
internal class CheckedSource(
    val id: TransferId,
    val file: File,
    val stored: SourceIdentity,
    val waitsForResume: Boolean
) {
    /**
     * The upload's `localFile` failure if its file is missing, but for one that [waitsForResume], isn't a regular file
     * or is another file, with the texts of the upload's own check; null if it is the same, or can't be read now, which
     * the upload's own check then meets.
     */
    fun check(inspector: FileInspector): SourceFailure? {
        val found = try {
            inspector.attributes(file)
        } catch (e: Exception) {
            return null
        }
        val error = when {
            found == null -> if (waitsForResume) return null else UploadSourceErrors.missing()
            found.isDirectory -> UploadSourceErrors.directory()
            !found.isRegularFile -> UploadSourceErrors.notRegular()
            !inspector.isSameFile(stored, found, file) -> UploadSourceErrors.changed()
            else -> return null
        }
        return SourceFailure(id, error)
    }

    // Never the path or the key (D25).
    override fun toString(): String = "CheckedSource(${id.value})"
}

/** Upload [id], whose file failed startup cleanup's check, with the error it fails with. */
internal class SourceFailure(val id: TransferId, val error: AmplifyS3Exception) {
    override fun toString(): String = "SourceFailure(${id.value})"
}

/** What a coordinator's startup cleanup holds, for tests. */
internal data class CleanupSnapshot(
    val phase: String,
    /** The upload IDs of the cleanup's aborts waiting for the gate or the cap, in order. */
    val queuedAborts: List<String>,
    /** The upload IDs whose abort finished records wait for, queued or in flight. */
    val waitingAborts: Set<String>,
    /** When the next run is due, in the clock's nanoseconds; null for none armed. */
    val nextRunAt: Long?
)

/**
 * Startup cleanup's file check: each upload whose file fails it, in order; on the blocking-I/O lane. A `stat` that
 * hangs on a FUSE, SD or USB volume that stops answering holds that lane, and the file work queued behind it.
 */
internal suspend fun checkSources(request: EffectRequest.CheckSources): EffectOutcome {
    val failures = request.sources.mapNotNull { source ->
        currentCoroutineContext().ensureActive()
        source.check(request.inspector)
    }
    return EffectOutcome.SourcesChecked(failures)
}

/** The staging directory's entries' names; none for a directory that isn't there or can't be read. */
internal fun listStaging(request: EffectRequest.ListStaging): EffectOutcome =
    EffectOutcome.StagingListed(request.directory().list()?.toList().orEmpty())

/**
 * Deletes each of the sweep's entries, as Swift removes any: a file, a link but never what it points to, or a
 * directory with everything in it, each level read with the inspector's `lstat`.
 */
internal fun deleteStaged(request: EffectRequest.DeleteStaged): EffectOutcome {
    val directory = request.directory()
    val left = request.names.count { name -> !deleteEntry(File(directory, name), request.inspector) }
    return EffectOutcome.Swept(deleted = request.names.size - left, left = left)
}

// Deletes [entry], a directory once what it holds is gone; whether it went.
private fun deleteEntry(entry: File, inspector: FileInspector): Boolean {
    if (inspector.isDirectoryItself(entry)) entry.list()?.forEach { deleteEntry(File(entry, it), inspector) }
    return entry.delete() || !entry.exists()
}

/** The staged file's suffix: uploadData stages `<id>.data` in the scope's staging directory (§5.11). */
private const val STAGED_SUFFIX = ".data"

/**
 * The transfer a staged file's name names, `<id>.data` with each character of the ID but ASCII letters, digits and
 * `-` percent-encoded from its UTF-8, as uploadData names it; null for any other name, a non-canonical one included.
 */
internal fun stagedTransferId(name: String): TransferId? {
    if (!name.endsWith(STAGED_SUFFIX) || name.length == STAGED_SUFFIX.length) return null
    val encoded = name.substring(0, name.length - STAGED_SUFFIX.length)
    val bytes = ByteArrayOutputStream()
    var index = 0
    while (index < encoded.length) {
        val char = encoded[index]
        if (char.isUnreserved()) {
            bytes.write(char.code)
            index += 1
            continue
        }
        if (char != '%') return null
        val high = encoded.getOrNull(index + 1)?.upperHex() ?: return null
        val low = encoded.getOrNull(index + 2)?.upperHex() ?: return null
        val byte = high * 16 + low
        // An unreserved character is never encoded, so its escape isn't the name of any ID.
        if (byte < 0x80 && byte.toChar().isUnreserved()) return null
        bytes.write(byte)
        index += 3
    }
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return try {
        TransferId(decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString())
    } catch (e: CharacterCodingException) {
        null
    }
}

private fun Char.isUnreserved() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '-'

// An upper-case hex digit's value; null for any other character, a lower-case digit included.
private fun Char.upperHex(): Int? = when (this) {
    in '0'..'9' -> this - '0'
    in 'A'..'F' -> this - 'A' + 10
    else -> null
}
