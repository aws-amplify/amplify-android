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

import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import com.amplifyframework.storage.s3.client.internal.policy.plusSaturating
import com.amplifyframework.storage.s3.client.internal.work.HoldAnswer
import com.amplifyframework.storage.s3.client.internal.work.HoldOutcome
import com.amplifyframework.storage.s3.client.internal.work.HoldRun
import com.amplifyframework.storage.s3.client.internal.work.HoldWorkInfo
import java.util.UUID

/**
 * A coordinator's hold machine (§5.9), confined to its pump. While the coordinator wants a hold it keeps the scope's
 * one hold work, deciding from single-flight WorkManager calls, one query or enqueue at a time: a request made during
 * an enqueue asks again once its operation reports, and a detach or a stop during a query drops its answer and asks
 * again once the hold is wanted, while an answer read across a runnable transition alone stands. It completes each
 * run attached here once nothing has been runnable for 5 s, as its coordinator says: idle, or to retry while saved
 * transfers wait for a client (D44); its coordinator may also let them go at once. It reads only its own work, never
 * a transfer's state (G5); it enqueues from the pump, in apply order (G6); its own REPLACE never cancels a run
 * attached here (G3); it respects the app's cancel of the work, which a stop's query finding no work is too (cancel,
 * then prune), until the next runnable transition (D53), and asks once more 30 s after WorkManager couldn't be had;
 * and it leaves a retried run's backoff to WorkManager until the hold rises again, whose query replaces it, as it
 * does a stopped run's while nothing is runnable, and WorkManager's own re-run of a stopped run too.
 */
internal class HoldControl(
    private val host: Host,
    /** False for a test engine with no WorkManager, which asks nothing, though runs may attach and detach. */
    private val keepsHold: Boolean = true
) {
    /** What the hold machine asks of its coordinator, always on the pump. */
    interface Host {
        /** The clock's monotonic nanoseconds. */
        fun now(): Long

        /**
         * Launches query [token] of the scope's hold work, whose answer comes to [answered]; [afterUnavailable] for the
         * one re-query after WorkManager couldn't be had, which warns if it still can't be (D53).
         */
        fun query(token: Long, afterUnavailable: Boolean)

        /** Enqueues the scope's hold work as [token], whose operation's result comes to [workOp]. */
        fun enqueue(token: Long, policy: ExistingWorkPolicy, expedited: Boolean)

        /** Completes [run]'s outcome, off the pump. */
        fun complete(run: HoldRun, outcome: HoldOutcome)

        /** How runs let go once nothing has been runnable for 5 s end (D44). */
        fun outcome(): HoldOutcome

        /** The coordinator's attached runs changed by [delta], each [withNetwork] if WorkManager gave it one. */
        fun runsChanged(delta: Int, withNetwork: Boolean)

        /** This process doesn't run WorkManager's workers: it holds nothing from now on (D53). */
        fun otherProcess()

        /** A query or an enqueue failed; logged once. */
        fun failed(call: String)

        /** A deadline was set, which a tick then gives to [ticked]. */
        fun note(deadline: Long)
    }

    /** What the machine knows of the work while no run is attached here. */
    enum class Mode {
        /** None asked for, or none known to be pending. */
        IDLE,

        /** Asked for, or found pending. */
        REQUESTED,

        /** The app cancelled it, which holds until a runnable transition. */
        CANCELLED_BY_APP
    }

    private var mode = Mode.IDLE
    private val runs = LinkedHashSet<HoldRun>()
    private val finishing = HashSet<HoldRun>()

    // The finishing runs let go to retry, until each detaches; then the work of each that retried, was stopped or
    // cancelled unwanted, or stopped with nothing runnable, with WorkManager's count while it ran, for the next query,
    // until it re-runs.
    private val retrying = HashSet<HoldRun>()
    private val unreset = LinkedHashMap<UUID, Int>()
    private var call: Call? = null
    private var recheck: Reasons? = null
    private var transitioned = false
    private var lastToken = 0L

    /**
     * Whether the hold is wanted, debounced: it rises at once, and at a run's attach; it falls once the predicate has
     * been false for 5 s, at once when the coordinator lets its runs go or the process holds nothing, or at the answer
     * to a stop's query when the stop left nothing runnable.
     */
    var wanted = false
        private set

    private var fallsAt: Long? = null
    private var retryAt: Long? = null

    // Why the call that failed was made, which its re-query asks for again.
    private var retryReasons: Reasons? = null

    /** The machine's earliest deadline: the debounce's end or a re-query's. */
    val deadline: Long?
        get() = listOfNotNull(fallsAt, retryAt).minOrNull()

    /** Whether a run attached here holds the scope: attached, and not let go. */
    val hasLiveRun: Boolean
        get() = runs.any { it !in finishing }

    /** Whether a live run here has no network, so the grant it gives may rest on the importance alone (§5.8). */
    val hasLiveRunWithoutNetwork: Boolean
        get() = runs.any { it !in finishing && !it.startedWithNetwork }

    /** Whether [run] is attached here, so its detach is one of this machine's. */
    fun isAttached(run: HoldRun): Boolean = run in runs

    /** A submit, a resume, a bind or regained visibility: something may run that couldn't, the next settle sees. */
    fun transition() {
        transitioned = true
    }

    /** After every input, with the hold predicate [wantsNow]: the debounce, then a rise's or a transition's query. */
    fun settle(wantsNow: Boolean) {
        val rose = debounce(wantsNow)
        val transition = transitioned
        transitioned = false
        // The app's cancel ends at a runnable transition, whatever is wanted then.
        if (transition && mode == Mode.CANCELLED_BY_APP) mode = Mode.IDLE
        if (!wanted || hasLiveRun || (!rose && !transition)) return
        // A run let go to retry backs its work off once it ends: its detach asks, so the query replaces that backoff
        // rather than append behind it.
        if (retrying.isNotEmpty()) return
        // Every run here finishing needs one more; a requested work is asked about again only at a transition.
        if (runs.isNotEmpty() || mode == Mode.IDLE || (mode == Mode.REQUESTED && transition)) {
            ask(Reasons(runnable = true))
        }
    }

    /**
     * A tick at [now], with the hold predicate [wantsNow]: the debounce's end, and the re-query after a failure, which
     * asks again for the reasons of the call that failed.
     */
    fun ticked(now: Long, wantsNow: Boolean) {
        if (fallsAt?.let { it <= now } == true) {
            fallsAt = null
            if (!wantsNow) fall(host.outcome())
        }
        if (retryAt?.let { it <= now } == true) {
            val reasons = retryReasons ?: Reasons()
            retryAt = null
            retryReasons = null
            if (wanted && runs.isEmpty() && mode == Mode.IDLE) ask(reasons)
        }
        deadline?.let(host::note)
    }

    /** Query [token]'s [answer]; null when the query itself failed. */
    fun answered(token: Long, answer: HoldAnswer?) {
        val query = call as? Query ?: return
        if (query.token != token) return
        call = null
        val later = recheck
        recheck = null
        // A run detached or stopped during the query may have changed its work since the read: ask again for both, if
        // the hold is wanted; else decide() drops the answer, and unreset keeps the counts for the next rise. A
        // runnable transition changes no work, and no enqueue of ours overlaps a query, so the answer stands for both.
        if (later != null && (later.detach || later.stop) && wanted) {
            ask(query.reasons + later)
            return
        }
        val reasons = later?.let { query.reasons + it } ?: query.reasons
        when (answer) {
            null -> failed("query", reasons)
            // The next need asks again; a persisted submit already failed at the coordinator's probe (D53). An app may
            // initialize WorkManager later in Application.onCreate than this asked, so it is asked once more in 30 s.
            is HoldAnswer.Unavailable -> {
                if (runs.isEmpty()) mode = Mode.IDLE
                if (wanted && !reasons.afterUnavailable) retryLater(reasons.copy(afterUnavailable = true))
            }
            HoldAnswer.OtherProcess -> {
                // No hold can be had here, now or later: nothing is wanted from now on, with no debounce, and a run
                // that attached during the query is let go at once.
                if (runs.isEmpty()) mode = Mode.IDLE
                fallsAt = null
                fall(HoldOutcome.IDLE)
                host.otherProcess()
            }
            is HoldAnswer.Work -> decide(answer.infos, reasons)
        }
    }

    /** Enqueue [token]'s operation ended with [failure], or null. */
    fun workOp(token: Long, failure: Throwable?) {
        val enqueue = call as? Enqueue ?: return
        if (enqueue.token != token) return
        call = null
        if (failure != null) failed("enqueue", enqueue.reasons)
        recheck?.let { later ->
            recheck = null
            ask(later)
        }
    }

    /** [run] attached: WorkManager started it, whether this machine asked for it or not. */
    fun attached(run: HoldRun) {
        if (!runs.add(run)) return
        // WorkManager runs the work again, so it has reset it.
        unreset.remove(run.id)
        host.runsChanged(1, run.startedWithNetwork)
        // Held until nothing has been runnable for 5 s, so a run WorkManager started itself waits for runnable work.
        wanted = true
    }

    /**
     * [run] detached, [stopped] by WorkManager, [retried], or [cancelled] by a cancellation that isn't a stop; a run
     * not attached here is ignored. [wantsNow] is the hold predicate, read once the run is removed.
     */
    fun detached(
        run: HoldRun,
        stopped: Boolean,
        retried: Boolean,
        cancelled: Boolean = false,
        wantsNow: () -> Boolean
    ) {
        if (!runs.remove(run)) return
        host.runsChanged(-1, run.startedWithNetwork)
        val finished = finishing.remove(run) && !stopped
        // Removed whatever ended it, so one WorkManager stopped after the let-go holds back no later query.
        val letGoToRetry = retrying.remove(run)
        // Until WorkManager resets the work of a run that retried here, it shows it RUNNING at the worker's count + 1.
        if (letGoToRetry && retried && !stopped) unreset[run.id] = run.attempt + 1
        if (hasLiveRun) return
        if (runs.isEmpty()) mode = Mode.IDLE
        // A stop or cancellation asks nothing while unwanted: its count waits for the next query, as a retry's does.
        if ((stopped || cancelled) && !wanted) unreset[run.id] = maxOf(unreset[run.id] ?: 0, run.attempt + 1)
        // Idle while unwanted, so the next rise asks, and its query replaces the work backing off (§5.10 step 7).
        if (!wanted) {
            // A query in flight read the work before this detach: a rise before its answer asks again.
            if (call is Query) recheck = recheck?.copy(detach = true) ?: Reasons(detach = true)
            return
        }
        if (retried && !stopped) {
            // The hold rose again since the let-go, as at a client's bind: the last such run's detach asks, as a
            // detach, so an answer read before it is dropped, and the query replaces the work rather than append
            // behind its backoff. A run that retried by itself, as on a bug, leaves its work to WorkManager's backoff
            // (step 6), Requested until a runnable transition.
            when {
                !letGoToRetry -> mode = Mode.REQUESTED
                retrying.isEmpty() -> ask(Reasons(runnable = true, detach = true))
            }
            return
        }
        // After a stop WorkManager keeps the work ENQUEUED, perhaps backing off for hours: a query decides. Until it
        // resets the work, WorkManager shows it RUNNING with the stopped run's count, one above the worker's own. A
        // cancellation that isn't a stop, a collected future among them, may leave it FAILED (spike S14): asked alike.
        val stoppedAt = if (stopped || cancelled) mapOf(run.id to run.attempt + 1) else emptyMap()
        ask(
            Reasons(
                detach = true,
                stop = !finished,
                stopDetach = stopped,
                ended = stoppedAt,
                nothingRunnable = stopped && !wantsNow()
            )
        )
    }

    /**
     * Lets every live run go now with [outcome], without the debounce: at the bind wait's end, or once a load can't
     * read the store's file (§5.9). The hold falls; a run let go to retry backs off as WorkManager times it.
     */
    fun letGo(outcome: HoldOutcome) {
        fallsAt = null
        fall(outcome)
    }

    /** At shutdown, which only tests do: every attached run is let go to retry, so no worker waits for ever. */
    fun abandon() {
        runs.forEach { it.outcome.complete(HoldOutcome.RETRY) }
    }

    /** What the machine holds, for tests. */
    fun snapshot() = HoldSnapshot(
        mode = mode,
        runs = runs.toList(),
        finishing = finishing.toList(),
        retrying = retrying.toList(),
        querying = call is Query,
        enqueuing = call is Enqueue,
        recheck = recheck != null,
        wanted = wanted,
        fallsAt = fallsAt,
        retryAt = retryAt
    )

    // Returns whether the hold rose.
    private fun debounce(wantsNow: Boolean): Boolean {
        if (wantsNow) {
            fallsAt = null
            if (wanted) return false
            wanted = true
            return true
        }
        if (wanted && fallsAt == null) fallsAt = host.now().plusSaturating(DEBOUNCE).also(host::note)
        return false
    }

    private fun fall(outcome: HoldOutcome) {
        wanted = false
        runs.filter { it !in finishing }.forEach { run ->
            finishing += run
            if (outcome == HoldOutcome.RETRY) retrying += run
            host.complete(run, outcome)
        }
    }

    // A failed call's re-query, still owed, goes with any call asked before it, with its reasons, and the counts of the
    // runs that retried here go with the next query.
    private fun ask(reasons: Reasons) {
        if (!keepsHold) return
        if (call != null) {
            recheck = recheck?.plus(reasons) ?: reasons
            return
        }
        val asked = (retryReasons?.plus(reasons) ?: reasons).withEnded(unreset)
        unreset.clear()
        retryAt = null
        retryReasons = null
        val token = ++lastToken
        call = Query(token, asked)
        host.query(token, asked.afterUnavailable)
    }

    // §5.9's rows for an answer, in order, once a stop that left nothing runnable has left the work as it is: a
    // backed-off work runs now, as a run stopped or let go to retry here does whose work WorkManager hasn't reset yet,
    // which reads RUNNING at that run's count; a pending one is left to WorkManager, as is WorkManager's own re-run of
    // such a run, the same work RUNNING at a higher count, which attaches; a running one not held here gets one more
    // after it; the app's cancel is respected after a detach, and so is no work at all after a stop, which WorkManager
    // keeps ENQUEUED unless the app cancelled and pruned it; else a new work.
    private fun decide(infos: List<HoldWorkInfo>, reasons: Reasons) {
        // A live run here holds the scope: an answer from before it started changes nothing (G3).
        if (hasLiveRun) return
        if (!wanted) {
            if (runs.isEmpty()) mode = Mode.IDLE
            return
        }
        val unfinished = infos.filter { !it.state.isFinished }
        // After a stop that left nothing runnable, as in a headless run's bind wait, and nothing asked since, the work's
        // backoff stands (§5.10 step 6) and the hold falls now: the next rise's query, with the stopped run's count,
        // replaces it. The app's cancel is respected as after any detach, no work at all after a stop among it.
        if (reasons.nothingRunnable) {
            val cancelled = unfinished.isEmpty() &&
                (infos.any { it.state == WorkInfo.State.CANCELLED } || (reasons.stopDetach && infos.isEmpty()))
            mode = if (cancelled) Mode.CANCELLED_BY_APP else Mode.IDLE
            reasons.ended.forEach { (id, count) -> unreset[id] = maxOf(unreset[id] ?: count, count) }
            fallsAt = null
            wanted = false
            return
        }
        val expedited = !reasons.stop
        when {
            unfinished.any { it.state == WorkInfo.State.ENQUEUED && it.nextRunInMs > DUE_WITHIN_MS } ||
                unfinished.any(reasons::notReset) ->
                enqueue(ExistingWorkPolicy.REPLACE, expedited, reasons)
            unfinished.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED } ||
                unfinished.any(reasons::rerun) ->
                mode = Mode.REQUESTED
            unfinished.any { it.state == WorkInfo.State.RUNNING } ->
                enqueue(ExistingWorkPolicy.APPEND_OR_REPLACE, expedited, reasons)
            reasons.detach &&
                !reasons.runnable &&
                (infos.any { it.state == WorkInfo.State.CANCELLED } || (reasons.stopDetach && infos.isEmpty())) ->
                mode = Mode.CANCELLED_BY_APP
            else -> enqueue(ExistingWorkPolicy.REPLACE, expedited, reasons)
        }
    }

    private fun enqueue(policy: ExistingWorkPolicy, expedited: Boolean, reasons: Reasons) {
        val token = ++lastToken
        call = Enqueue(token, reasons)
        mode = Mode.REQUESTED
        host.enqueue(token, policy, expedited)
    }

    // The call asked for [reasons], with those of a runnable transition during a failed query; its re-query in 30 s
    // asks for them again, so on its own it neither ends the app's cancel nor expedites a REPLACE after a stop.
    private fun failed(what: String, reasons: Reasons) {
        if (runs.isEmpty()) mode = Mode.IDLE
        host.failed(what)
        retryLater(reasons)
    }

    // A query for [reasons] in 30 s, while the hold is wanted.
    private fun retryLater(reasons: Reasons) {
        retryReasons = retryReasons?.plus(reasons) ?: reasons
        retryAt = host.now().plusSaturating(RETRY_AFTER).also(host::note)
    }

    /**
     * Why a query is asked: [runnable] after a runnable transition, which ends the app's cancel; [detach] after any
     * detach, when a cancelled work is the app's; [stop] after a stop, or after a detach of a run the machine hadn't
     * let go, whose REPLACE isn't expedited; [stopDetach] after WorkManager stopped one, when no work at all is the
     * app's cancel; [ended] the works whose runs were stopped, cancelled or let go to retry here, each with the count
     * WorkManager showed while its latest such run ran: it reads RUNNING at that count until WorkManager resets or
     * fails it, and higher once WorkManager runs it again; [afterUnavailable] the one re-query after WorkManager
     * couldn't be had and nothing else, so a need asked with it keeps a re-query of its own; [nothingRunnable] after a
     * stop that left nothing runnable, with nothing asked since, so the work's backoff stands.
     */
    private data class Reasons(
        val runnable: Boolean = false,
        val detach: Boolean = false,
        val stop: Boolean = false,
        val stopDetach: Boolean = false,
        val ended: Map<UUID, Int> = emptyMap(),
        val afterUnavailable: Boolean = false,
        val nothingRunnable: Boolean = false
    ) {
        /** These reasons and [other], asked after them, which alone say whether a stop left nothing runnable. */
        operator fun plus(other: Reasons) = Reasons(
            runnable || other.runnable,
            detach || other.detach,
            stop || other.stop,
            stopDetach || other.stopDetach,
            ended,
            afterUnavailable && other.afterUnavailable,
            other.nothingRunnable
        ).withEnded(other.ended)

        /** These reasons with the works of [counts] ended too, each at the higher of its counts. */
        fun withEnded(counts: Map<UUID, Int>) =
            copy(ended = (ended.keys + counts.keys).associateWith { listOfNotNull(ended[it], counts[it]).max() })

        /** Whether [info] is a run that ended here whose work WorkManager hasn't reset: RUNNING at that run's count. */
        fun notReset(info: HoldWorkInfo) =
            info.state == WorkInfo.State.RUNNING && ended[info.id]?.let { info.runAttemptCount <= it } == true

        /** Whether [info] is WorkManager's own re-run of a run that ended here: that work RUNNING at a higher count. */
        fun rerun(info: HoldWorkInfo) =
            info.state == WorkInfo.State.RUNNING && ended[info.id]?.let { info.runAttemptCount > it } == true
    }

    private sealed interface Call {
        val token: Long
    }

    private class Query(override val token: Long, val reasons: Reasons) : Call

    private class Enqueue(override val token: Long, val reasons: Reasons) : Call

    companion object {
        /** How long the predicate stays false before the hold falls: 5 s, which one transfer's end and the next fit in. */
        const val DEBOUNCE = 5_000_000_000L

        /**
         * How long after a failed query or enqueue, or once after WorkManager couldn't be had, the machine asks again
         * while the hold is wanted: 30 s.
         */
        const val RETRY_AFTER = 30_000_000_000L

        /** An ENQUEUED work due later than this is backing off, and is replaced so it runs now: 1 s. */
        const val DUE_WITHIN_MS = 1_000L
    }
}

/** What a hold machine holds, for tests. */
internal data class HoldSnapshot(
    val mode: HoldControl.Mode,
    val runs: List<HoldRun>,
    val finishing: List<HoldRun>,
    /** The finishing runs let go to retry, until each detaches. */
    val retrying: List<HoldRun>,
    val querying: Boolean,
    val enqueuing: Boolean,
    val recheck: Boolean,
    val wanted: Boolean,
    val fallsAt: Long?,
    val retryAt: Long?
)
