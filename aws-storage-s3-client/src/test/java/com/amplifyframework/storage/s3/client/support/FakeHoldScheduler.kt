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

import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkInfo.State.BLOCKED
import androidx.work.WorkInfo.State.CANCELLED
import androidx.work.WorkInfo.State.ENQUEUED
import androidx.work.WorkInfo.State.FAILED
import androidx.work.WorkInfo.State.RUNNING
import androidx.work.WorkInfo.State.SUCCEEDED
import com.amplifyframework.storage.s3.client.internal.coordinator.PumpDispatcher
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.work.HOLD_BACKOFF_SECONDS
import com.amplifyframework.storage.s3.client.internal.work.HoldAnswer
import com.amplifyframework.storage.s3.client.internal.work.HoldResult
import com.amplifyframework.storage.s3.client.internal.work.HoldScheduler
import com.amplifyframework.storage.s3.client.internal.work.HoldWorkData
import com.amplifyframework.storage.s3.client.internal.work.HoldWorkInfo
import com.amplifyframework.storage.s3.client.internal.work.TransferHoldWorker
import com.amplifyframework.storage.s3.client.internal.work.runHold
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * WorkManager's database as the hold work sees it, which a process-death harness's "processes" share (§7 rule 6):
 * each scope's chain of hold work under WorkManager's rules for REPLACE, APPEND_OR_REPLACE, a stop, a retry, the
 * app's cancel and the exponential backoff, on [wallNow]'s milliseconds. Thread-safe.
 */
internal class FakeWorkDatabase(private val wallNow: () -> Long) {
    /** One hold work, as WorkManager keeps it. */
    class Work(val id: UUID, val scope: ScopeKey, val expedited: Boolean) {
        var state: WorkInfo.State = ENQUEUED
        var runAttemptCount = 0
        var lastEnqueueMs = 0L

        /** The work it runs after, as APPEND_OR_REPLACE chains it. */
        var after: Work? = null
    }

    private val lock = ReentrantLock()
    private val chains = HashMap<ScopeKey, MutableList<Work>>()

    /** Enqueues [scope]'s work with [policy]: REPLACE cancels and deletes the chain; APPEND_OR_REPLACE chains to it. */
    fun enqueue(scope: ScopeKey, policy: ExistingWorkPolicy, expedited: Boolean): Work = lock.withLock {
        val chain = chains.getOrPut(scope) { mutableListOf() }
        val work = Work(UUID.randomUUID(), scope, expedited).also { it.lastEnqueueMs = wallNow() }
        when (policy) {
            ExistingWorkPolicy.REPLACE -> chain.clear()
            ExistingWorkPolicy.APPEND_OR_REPLACE -> {
                val leaves = chain.filter { leaf -> chain.none { it.after === leaf } }
                if (leaves.any { it.state == FAILED || it.state == CANCELLED }) {
                    chain.clear()
                } else {
                    leaves.lastOrNull()?.let { leaf ->
                        work.after = leaf
                        if (leaf.state != SUCCEEDED) work.state = BLOCKED
                    }
                }
            }
            else -> error("The hold enqueues with REPLACE or APPEND_OR_REPLACE only.")
        }
        chain += work
        work
    }

    /** [scope]'s chain as a query reads it, with each work's time to its next run. */
    fun infos(scope: ScopeKey): List<HoldWorkInfo> = lock.withLock {
        val now = wallNow()
        chains[scope].orEmpty().map { HoldWorkInfo(it.id, it.state, it.runAttemptCount, nextRunAt(it) - now) }
    }

    /** [scope]'s work [id], or null once it is deleted. */
    fun work(scope: ScopeKey, id: UUID): Work? = lock.withLock { chains[scope]?.firstOrNull { it.id == id } }

    /** [scope]'s RUNNING work. */
    fun running(scope: ScopeKey): List<Work> = lock.withLock { chains[scope].orEmpty().filter { it.state == RUNNING } }

    /** Starts [scope]'s due ENQUEUED work, as a scheduler would, counting the start; null for none due. */
    fun startDue(scope: ScopeKey): Work? = lock.withLock {
        val now = wallNow()
        val due = chains[scope]?.firstOrNull { it.state == ENQUEUED && nextRunAt(it) <= now } ?: return null
        due.state = RUNNING
        due.runAttemptCount += 1
        due
    }

    /** [work]'s run ended with [result]; a stop's ([result] null) sets it ENQUEUED without moving its enqueue time. */
    fun ended(work: Work, result: HoldResult?) = lock.withLock {
        if (work.state != RUNNING) return@withLock
        when (result) {
            null -> work.state = ENQUEUED
            HoldResult.SUCCESS -> {
                work.state = SUCCEEDED
                chains[work.scope].orEmpty().filter { it.after === work && it.state == BLOCKED }.forEach {
                    it.state = ENQUEUED
                    it.lastEnqueueMs = wallNow()
                }
            }
            HoldResult.RETRY -> {
                work.state = ENQUEUED
                work.lastEnqueueMs = wallNow()
            }
            HoldResult.FAILURE -> work.state = FAILED
        }
    }

    /** The app's `pruneWork`: every finished work is deleted. */
    fun prune() = lock.withLock {
        chains.values.forEach { chain -> chain.removeAll { it.state.isFinished } }
    }

    /** The app's `cancelAllWork`: every unfinished work is CANCELLED. */
    fun cancelAll() = lock.withLock {
        chains.values.flatten().filter { !it.state.isFinished }.forEach { it.state = CANCELLED }
    }

    /** A process death: at the next initialisation WorkManager turns RUNNING into ENQUEUED, as ForceStopRunnable does. */
    fun restart() = lock.withLock {
        chains.values.flatten().filter { it.state == RUNNING }.forEach { it.state = ENQUEUED }
    }

    // WM:impl/model/WorkSpec.kt: an ENQUEUED work that ran waits 30 s × 2^(runAttemptCount − 1), at most 5 h.
    private fun nextRunAt(work: Work): Long = when {
        work.state != ENQUEUED -> Long.MAX_VALUE
        work.runAttemptCount == 0 -> work.lastEnqueueMs
        else -> {
            val delay = HOLD_BACKOFF_SECONDS * 1_000 * (1L shl (work.runAttemptCount - 1).coerceAtMost(20))
            work.lastEnqueueMs + delay.coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private companion object {
        // WM:WorkRequest.kt's MAX_BACKOFF_MILLIS: 5 h.
        const val MAX_BACKOFF_MS = 5 * 60 * 60 * 1_000L
    }
}

/**
 * The coordinator side's WorkManager (§7), over [work]: it records each probe, query and enqueue, can hold a probe, a
 * query or an operation, and fails or refuses as a test sets. A test starts, stops and cancels runs as WorkManager
 * would, with a network or without, collects a run's future as the garbage collector would, and can have a stopped
 * run's work reset late or re-run before a query reads it; each run is the worker's own [runHold] in [runs], with
 * [runtime]'s coordinators.
 */
internal class FakeHoldScheduler(
    val work: FakeWorkDatabase,
    private val runs: CoroutineScope,
    private val runtime: () -> TransferRuntime
) : HoldScheduler {
    /** What `getInstance` throws while set. */
    @Volatile
    var unavailable: Throwable? = null

    /** Whether this process runs WorkManager's workers, by its manifest and by WorkManager's configuration alike. */
    @Volatile
    var workersHere = true

    /** What the manifest's process check throws while set, as a PackageManager call the platform refuses. */
    @Volatile
    var workersCheckFailure: Throwable? = null

    /** While set, each probe waits for it. */
    @Volatile
    var probeGate: CompletableDeferred<Unit>? = null

    /** While set, each query waits for it. */
    @Volatile
    var queryGate: CompletableDeferred<Unit>? = null

    /** What the next query throws, as a damaged work database would; null for an answer. */
    @Volatile
    var queryFailure: Throwable? = null

    /**
     * While set, a stopped run's work stays RUNNING until the next query has read it, as when that query reaches
     * WorkManager's executor before WorkerWrapper's reset does; so does a collected run's work before its failure.
     */
    @Volatile
    var resetsLate = false

    /**
     * While set, the next query finds WorkManager's own re-run of a stopped run, as WorkManager starts one within
     * milliseconds of a stop (spike S1): before the read, the stopped run's work is reset and started again, and that
     * run attaches only once this completes.
     */
    @Volatile
    var rerunsBeforeRead: CompletableDeferred<Unit>? = null

    /** While set, what the next query runs before it reads, as an app call WorkManager's executor ran first. */
    @Volatile
    var beforeRead: (() -> Unit)? = null

    /** While set, each enqueue's operation waits for it before it reports. */
    @Volatile
    var operationGate: CompletableDeferred<Unit>? = null

    /** What the next enqueue's operation fails with, which enqueues nothing; null for success. */
    @Volatile
    var enqueueFailure: Throwable? = null

    /** One enqueue the coordinator made, [onPump] if from its pump, as G6 needs. */
    data class Enqueued(
        val scope: ScopeKey,
        val policy: ExistingWorkPolicy,
        val expedited: Boolean,
        val work: UUID?,
        val onPump: Boolean
    )

    val probes = AtomicInteger()

    /** The probes among [probes] that were quiet, a warm start's. */
    val quietProbes = AtomicInteger()
    val queries = CopyOnWriteArrayList<ScopeKey>()

    /**
     * The queries among [queries] that were quiet: asked before the coordinator found WorkManager, other than the one
     * re-query after it couldn't be had.
     */
    val quietQueries = AtomicInteger()
    val enqueues = CopyOnWriteArrayList<Enqueued>()

    private class Run(val work: FakeWorkDatabase.Work, var job: Job? = null) {
        @Volatile
        var stopped = false

        @Volatile
        var stopReason: Int? = null

        @Volatile
        var collected = false

        @Volatile
        var dead = false
    }

    private val running = ConcurrentHashMap<UUID, Run>()

    // The resets of stopped runs' works that wait for the next query to read them first.
    private val lateResets = ConcurrentLinkedQueue<() -> Unit>()

    override suspend fun probe(quiet: Boolean): Throwable? {
        probes.incrementAndGet()
        if (quiet) quietProbes.incrementAndGet()
        val failure = unavailable
        probeGate?.await()
        return failure
    }

    override fun runsWorkersHere(): Boolean {
        workersCheckFailure?.let { throw it }
        return workersHere
    }

    // Read first, then held at the gate, so a held answer can be one a race outdated.
    override suspend fun query(scope: ScopeKey, quiet: Boolean): HoldAnswer {
        queries += scope
        if (quiet) quietQueries.incrementAndGet()
        queryFailure?.let { failure ->
            queryFailure = null
            throw failure
        }
        rerunsBeforeRead?.let { attach ->
            rerunsBeforeRead = null
            while (true) (lateResets.poll() ?: break)()
            start(scope, attachAfter = attach)
        }
        beforeRead?.let { call ->
            beforeRead = null
            call()
        }
        val answer = when {
            unavailable != null -> HoldAnswer.Unavailable(unavailable!!)
            !workersHere -> HoldAnswer.OtherProcess
            else -> HoldAnswer.Work(work.infos(scope))
        }
        // WorkManager's late resets, which this read came before.
        while (true) (lateResets.poll() ?: break)()
        queryGate?.await()
        return answer
    }

    override fun enqueue(scope: ScopeKey, policy: ExistingWorkPolicy, expedited: Boolean, done: (Throwable?) -> Unit) {
        val failure = enqueueFailure.also { enqueueFailure = null }
        val added = if (failure == null) {
            // WorkManager stops a running work it replaces, as the app's cancel does.
            if (policy == ExistingWorkPolicy.REPLACE) work.running(scope).forEach { stopRun(it.id, CANCELLED_BY_APP) }
            work.enqueue(scope, policy, expedited)
        } else {
            null
        }
        enqueues += Enqueued(scope, policy, expedited, added?.id, PumpDispatcher.isCurrent)
        val gate = operationGate
        if (gate == null) {
            done(failure)
        } else {
            runs.launch {
                gate.await()
                done(failure)
            }
        }
    }

    /**
     * WorkManager starts [scope]'s due work and returns its ID: the worker's own run, attaching to its coordinator once
     * [attachAfter], if set, completes, [withNetwork] as a JobScheduler start gives one and a GreedyScheduler start
     * doesn't. The worker gets the count from before the start, as WorkerParameters does.
     */
    fun start(
        scope: ScopeKey = photos,
        attachAfter: CompletableDeferred<Unit>? = null,
        withNetwork: Boolean = false
    ): UUID {
        val started = checkNotNull(work.startDue(scope)) { "No hold work of the scope is due." }
        val run = Run(started)
        running[started.id] = run
        val attempt = started.runAttemptCount - 1
        run.job = runs.launch {
            val result = try {
                attachAfter?.await()
                runHold(
                    started.id,
                    attempt,
                    withNetwork,
                    HoldWorkData.encode(scope),
                    tags(scope),
                    runtime,
                    { run.stopped }
                ) { run.stopReason }
            } catch (e: CancellationException) {
                null
            }
            running.remove(started.id, run)
            if (run.dead) return@launch
            val stopped = run.stopped
            // WorkerWrapper FAILs a work whose worker's future was collected, whatever the worker returns.
            val ended = if (run.collected) HoldResult.FAILURE else result.takeIf { !stopped }
            if ((stopped || run.collected) && resetsLate) {
                lateResets += { work.ended(started, ended) }
            } else {
                work.ended(started, ended)
            }
        }
        return started.id
    }

    /**
     * WorkManager stops run [id] for [reason], null as the worker reads none below API 31: its work goes back to
     * ENQUEUED once the run has ended.
     */
    fun stop(id: UUID, reason: Int? = WorkInfo.STOP_REASON_TIMEOUT) {
        check(stopRun(id, reason)) { "Hold work $id isn't running." }
    }

    /**
     * Run [id]'s future is collected while it waits, as spike S14's unpinned worker's was: its completer's finalizer
     * cancels the run's coroutine with no stop, and WorkManager FAILs its work.
     */
    fun collect(id: UUID) {
        val run = checkNotNull(running[id]) { "Hold work $id isn't running." }
        run.collected = true
        run.job?.cancel()
    }

    /** The app's `cancelAllWork`: every unfinished work is CANCELLED and each running one stopped. */
    fun cancelByApp() {
        running.keys.toList().forEach { stopRun(it, CANCELLED_BY_APP) }
        work.cancelAll()
    }

    private fun stopRun(id: UUID, reason: Int?): Boolean {
        val run = running[id] ?: return false
        run.stopReason = reason
        run.stopped = true
        run.job?.cancel()
        return true
    }

    /** The process dies: its runs end with it, reporting nothing, and WorkManager's next start finds them ENQUEUED. */
    fun die() {
        running.values.toList().forEach { run ->
            run.dead = true
            run.job?.cancel()
        }
        work.restart()
    }

    /** The IDs of the runs going on now. */
    val runningIds: Set<UUID>
        get() = running.keys.toSet()

    companion object {
        const val CANCELLED_BY_APP = WorkInfo.STOP_REASON_CANCELLED_BY_APP

        /** [scope]'s hold work's tags, the worker's class name among them, as WorkManager adds it. */
        fun tags(scope: ScopeKey): Set<String> = setOf(
            TransferHoldWorker::class.java.name,
            HoldWorkData.TAG,
            HoldWorkData.scopeTag(scope.hash16)
        )
    }
}
