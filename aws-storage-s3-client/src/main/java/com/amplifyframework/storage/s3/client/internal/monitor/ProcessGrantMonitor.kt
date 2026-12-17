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
package com.amplifyframework.storage.s3.client.internal.monitor

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.Application
import android.os.Build
import android.os.Bundle
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The process's grant (§5.8): visible while an activity of the app is started or its importance is 100, 125 (its own
 * FGS) or 200, never 130 or 150, which a perceptible or screen-off top app reports below API 26 and 28; hold-attached
 * while some coordinator has a job-backed hold run attached. From API 31, where a cached process can be frozen, and
 * from 35 cut off its network, a run is job-backed if WorkManager gave it a network, as only a JobScheduler start does,
 * or while the latest importance read is at most 230, a job-bound process's; a GreedyScheduler run alone (400)
 * attaches but grants nothing (spike S6). A read from before a detach, or before a first run with no network attached,
 * backs no run, as the job that bound the process may be gone. Below 31 any attached run grants. Each change goes to
 * every subscriber in order, under its lock, by `trySend` alone; each loss of visibility or of the hold's grant grows
 * the epoch. Until its first read or started activity the grant isn't known, which the hold reads as neither visible
 * nor hidden.
 *
 * The importance, a binder call, is read in [reads], one read at a time, never under a lock: at registration, at each
 * activity start and stop, 1 s after the last started activity stops, and when a coordinator polls; from API 31 also
 * at each run's attach and at each detach that leaves the grant to the importance alone, 1 s and 5 s after either but
 * an attach with a network, and when the network is unblocked while a run that isn't backed is attached. The last stop
 * leaves visibility to the importance, so the grant is lost only once a read finds it not visible.
 */
internal class ProcessGrantMonitor(
    private val reads: CoroutineScope,
    /** The process's importance now; null when it can't be read. */
    private val readImportance: () -> Int?,
    private val sdkInt: Int = Build.VERSION.SDK_INT
) : Application.ActivityLifecycleCallbacks {
    private val lock = ReentrantLock()

    // Guarded by lock. The importance is the latest read's, null before one or when it failed.
    private var activities = 0
    private var importanceVisible = false
    private var importance: Int? = null
    private var holdRuns = 0
    private var networkRuns = 0
    private var known = false
    private val listeners = ArrayList<(GrantState) -> Unit>()

    // Whether an attached run isn't job-backed, read off the lock when the network is unblocked.
    @Volatile
    private var unbacked = false

    /** The grant now, which a coordinator built now starts from: not known until the first read or started activity. */
    @Volatile
    var state = GrantState(visible = false, holdAttached = false, epoch = 0, activityStarted = false, known = false)
        private set

    /** Counts [application]'s started activities from now on, and reads the importance, which covers earlier ones. */
    fun register(application: Application) {
        application.registerActivityLifecycleCallbacks(this)
        reread()
    }

    /** [listener] hears each change from now on, starting with the current state; it must only `trySend`. */
    fun subscribe(listener: (GrantState) -> Unit) = lock.withLock {
        listeners += listener
        listener(state)
    }

    /** The process's attached hold runs changed by [delta], each [withNetwork] if WorkManager gave it one. */
    fun holdRuns(delta: Int, withNetwork: Boolean) {
        val jobBacked = sdkInt >= JOB_BACKED_FROM
        var onImportance = false
        changed {
            // The job that bound the process at the last read may be gone, so only a later read backs a run.
            if (jobBacked && (delta < 0 || (holdRuns == 0 && !withNetwork))) importance = null
            holdRuns = (holdRuns + delta).coerceAtLeast(0)
            if (withNetwork) networkRuns = (networkRuns + delta).coerceAtLeast(0)
            onImportance = holdRuns > 0 && networkRuns == 0
        }
        if (!jobBacked || (delta < 0 && !onImportance)) return
        reread()
        if (delta > 0 && withNetwork) return
        // A job's binding, and its end, show in the importance only later (spikes S1 and S6).
        reads.launch {
            delay(UNBACKED_REREAD)
            readNow()
            delay(UNBACKED_LAST_REREAD - UNBACKED_REREAD)
            readNow()
        }
    }

    /** The default network was unblocked, as from API 35 a job's start does (spike S2): a run may be backed now. */
    fun networkUnblocked() {
        if (unbacked) reread()
    }

    /** Reads the importance again, in [reads]. */
    fun reread() {
        reads.launch { readNow() }
    }

    override fun onActivityStarted(activity: Activity) {
        changed { activities += 1 }
        reread()
    }

    override fun onActivityStopped(activity: Activity) {
        // An activity started before registration stops uncounted: the importance read at registration covered it.
        val noneStarted = lock.withLock {
            activities = (activities - 1).coerceAtLeast(0)
            update()
            activities == 0
        }
        reread()
        // The importance lags the last stop, as the system moves the process down.
        if (noneStarted) {
            reads.launch {
                delay(LAST_STOP_REREAD)
                readNow()
            }
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit

    private fun readNow() {
        val importance = try {
            readImportance()
        } catch (e: Exception) {
            null
        }
        // A read that fails still makes the grant known: not visible, unless an activity is started, nor backed.
        changed {
            importanceVisible = importance in VISIBLE_IMPORTANCES
            this.importance = importance
            known = true
        }
    }

    private inline fun changed(change: () -> Unit) = lock.withLock {
        change()
        update()
    }

    // Under lock: posts the new state, if it is new, to every listener in order.
    private fun update() {
        if (activities > 0) known = true
        val backed = holdRuns > 0 &&
            (sdkInt < JOB_BACKED_FROM || networkRuns > 0 || importance?.let { it <= JOB_BOUND_IMPORTANCE } == true)
        unbacked = holdRuns > 0 && !backed
        val next = state.then(
            visible = activities > 0 || importanceVisible,
            holdAttached = backed,
            activityStarted = activities > 0,
            known = known
        )
        if (next == state) return
        state = next
        listeners.forEach { it(next) }
    }

    companion object {
        /** The importances that make a process visible: an explicit set, not `≤ 200` (§5.8). */
        val VISIBLE_IMPORTANCES = setOf(
            RunningAppProcessInfo.IMPORTANCE_FOREGROUND,
            RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE,
            RunningAppProcessInfo.IMPORTANCE_VISIBLE
        )

        /** How long after the last started activity stops the importance is read once more. */
        val LAST_STOP_REREAD: Duration = 1.seconds

        /** From this API level a hold run grants only while job-backed (spike S6). */
        const val JOB_BACKED_FROM = 31

        /** A job-bound process's importance, `IMPORTANCE_PERCEPTIBLE` (API 26+): at or below it a run is backed. */
        const val JOB_BOUND_IMPORTANCE = 230

        /**
         * How long after a run with no network attaches, or a detach leaves the grant to the importance, the importance
         * is read again first: 1 s.
         */
        val UNBACKED_REREAD: Duration = 1.seconds

        /** How long after either the importance is read the last time: 5 s. */
        val UNBACKED_LAST_REREAD: Duration = 5.seconds

        /** The process's importance, through `getMyMemoryState`: a binder call. */
        fun memoryStateImportance(): Int = RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance
    }
}
