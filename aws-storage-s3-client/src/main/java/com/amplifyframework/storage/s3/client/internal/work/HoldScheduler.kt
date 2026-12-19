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
package com.amplifyframework.storage.s3.client.internal.work

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.amplifyframework.foundation.logging.Logger
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first

/** What a query of a scope's hold work found (§5.9). */
internal sealed interface HoldAnswer {
    /**
     * WorkManager can't be had: `getInstance` threw [error]. Not cached, so the next need asks again, and the hold
     * machine once more 30 s later (D53).
     */
    data class Unavailable(val error: Throwable) : HoldAnswer

    /** This process doesn't run WorkManager's workers, so it holds nothing (D53, G9). */
    data object OtherProcess : HoldAnswer

    /** The scope's hold work as WorkManager keeps it; empty for none. */
    data class Work(val infos: List<HoldWorkInfo>) : HoldAnswer
}

/** One hold work as a query read it: WorkManager's state of the work, never a transfer's (G5). */
internal data class HoldWorkInfo(
    val id: UUID,
    val state: WorkInfo.State,
    val runAttemptCount: Int,
    /** Milliseconds from the query, on WorkManager's clock, until it may run: 0 or less once due. */
    val nextRunInMs: Long
)

/** The process's WorkManager as the hold work uses it: one per runtime; tests use a fake. */
internal interface HoldScheduler {
    /**
     * WorkManager's `getInstance`, kept once it succeeds: null when WorkManager can be had, or when this process isn't
     * one its workers run in, where D53 expects it can't be had; else what it threw. A [quiet] probe, a warm start's,
     * logs that failure at debug and leaves the once-only warning to a need's.
     */
    suspend fun probe(quiet: Boolean = false): Throwable?

    /**
     * Whether the manifest runs WorkManager's workers in this process, read without WorkManager: a PackageManager call,
     * kept once read, so never on the pump.
     */
    fun runsWorkersHere(): Boolean

    /**
     * Reads [scope]'s hold work, off the pump: `getInstance` first, then this process's role, then the work. A [quiet]
     * query, one asked before WorkManager was found other than the one re-query after it couldn't be had, logs a
     * WorkManager it can't have at debug, as a quiet probe does.
     */
    suspend fun query(scope: ScopeKey, quiet: Boolean = false): HoldAnswer

    /**
     * Enqueues [scope]'s hold work with [policy], expedited if [expedited] on API 31+: non-blocking, so the pump calls
     * it, in apply order (G6), once a query has found WorkManager. [done] gets the operation's failure, or null, once.
     */
    fun enqueue(scope: ScopeKey, policy: ExistingWorkPolicy, expedited: Boolean, done: (Throwable?) -> Unit)
}

/**
 * The hold work through the process's WorkManager. `getInstance` is asked again at each need until it succeeds, and
 * its first instance is kept (D53); no lock is held across a WorkManager call (§5.3). Where `getInstance` throws in a
 * process WorkManager's workers don't run in, as its default initializer runs only in the main process, that process
 * holds nothing, as D53 says, rather than failing as misconfigured. A query that finds the work FAILED before any run,
 * as an app `WorkerFactory` that throws leaves it, says so once per process (spike S14).
 */
internal class WorkManagerHoldScheduler(
    private val appContext: Context,
    private val logger: Logger,
    // Test seams: a WorkManager that can't be had at first, a process check without PackageManager, and an API level.
    private val instance: (Context) -> WorkManager = { WorkManager.getInstance(it) },
    private val runsWorkers: (Context, Configuration?) -> Boolean = ::runsWorkManagerWorkers,
    private val sdkInt: Int = Build.VERSION.SDK_INT
) : HoldScheduler {
    private val found = AtomicReference<WorkManager?>(null)
    private val loggedUnavailable = AtomicBoolean(false)
    private val loggedFactory = AtomicBoolean(false)

    // Read once each, workersHere by the first query that finds WorkManager, declaredHere by the warm start's process
    // check or the first call that can't: a PackageManager call, and below API 28 an ActivityManager one, off the pump.
    @Volatile
    private var workersHere: Boolean? = null

    @Volatile
    private var declaredHere: Boolean? = null

    override suspend fun probe(quiet: Boolean): Throwable? = try {
        workManager()
        null
    } catch (e: Exception) {
        when {
            !declaredHere() -> null
            quiet -> notYet(e)
            else -> unavailable(e)
        }
    }

    override fun runsWorkersHere(): Boolean = declaredHere()

    override suspend fun query(scope: ScopeKey, quiet: Boolean): HoldAnswer {
        val workManager = try {
            workManager()
        } catch (e: Exception) {
            return when {
                !declaredHere() -> HoldAnswer.OtherProcess
                quiet -> HoldAnswer.Unavailable(notYet(e))
                else -> HoldAnswer.Unavailable(unavailable(e))
            }
        }
        val here = workersHere ?: runsWorkers(appContext, workManager.configuration).also { workersHere = it }
        if (!here) return HoldAnswer.OtherProcess
        val infos = workManager.getWorkInfosForUniqueWorkFlow(HoldWorkData.uniqueName(scope.hash16)).first()
        if (infos.any { it.state == WorkInfo.State.FAILED && it.runAttemptCount == 0 }) failedBeforeRun()
        val now = workManager.configuration.clock.currentTimeMillis()
        return HoldAnswer.Work(
            infos.map { HoldWorkInfo(it.id, it.state, it.runAttemptCount, it.nextScheduleTimeMillis - now) }
        )
    }

    override fun enqueue(scope: ScopeKey, policy: ExistingWorkPolicy, expedited: Boolean, done: (Throwable?) -> Unit) {
        val operation = try {
            val workManager = checkNotNull(found.get()) { "No query found WorkManager before an enqueue." }
            val request = holdRequest(scope, expedited = expedited && sdkInt >= EXPEDITED_FROM)
            workManager.enqueueUniqueWork(HoldWorkData.uniqueName(scope.hash16), policy, request)
        } catch (e: Exception) {
            done(e)
            return
        }
        val result = operation.result
        result.addListener({ done(failureOf(result)) }, DIRECT)
    }

    // The first success is kept; a failure isn't, so the next need asks again.
    private fun workManager(): WorkManager = found.get() ?: instance(appContext).also { found.compareAndSet(null, it) }

    // Whether WorkManager's workers would run here by the manifest alone: what a process that can't have it goes by.
    private fun declaredHere(): Boolean = declaredHere ?: runsWorkers(appContext, null).also { declaredHere = it }

    // An app may initialise WorkManager later in Application.onCreate than a client's warm start asks (D53).
    private fun notYet(error: Exception): Exception = error.also {
        logger.debug { "WorkManager is not initialized yet (${error.javaClass.name})." }
    }

    // A warm start's resumed transfers run on while the app is visible: only new persisted ones and lists fail.
    private fun unavailable(error: Exception): Exception = error.also {
        if (loggedUnavailable.compareAndSet(false, true)) {
            logger.warn {
                "WorkManager is not initialized (${error.javaClass.name}), so new persisted transfers and " +
                    "listTransfers fail, and saved transfers can't continue in the background, until it is: let its " +
                    "initializer run, or initialize it in Application.onCreate. Initialized any later, it can crash " +
                    "the app whenever the system starts it in the background for saved transfers."
            }
        }
    }

    // WorkManager fails a work whose worker it couldn't build before the work runs, at runAttemptCount 0.
    private fun failedBeforeRun() {
        if (loggedFactory.compareAndSet(false, true)) {
            logger.warn {
                "A transfer hold work failed before its worker ran, as when the app's WorkerFactory throws: a " +
                    "WorkerFactory must return null for workers it doesn't create, or saved transfers run only " +
                    "while the app is visible."
            }
        }
    }

    private companion object {
        // Expedited work needs ForegroundInfo below API 31, which the hold work doesn't give (D55).
        const val EXPEDITED_FROM = 31

        // The operation's future is done when its listener runs, so get() doesn't block.
        val DIRECT = Executor { it.run() }

        fun failureOf(future: Future<*>): Throwable? = try {
            future.get()
            null
        } catch (e: ExecutionException) {
            e.cause ?: e
        } catch (e: Exception) {
            e
        }
    }
}

/** The 30 s base of the hold work's exponential backoff (§5.9). */
internal const val HOLD_BACKOFF_SECONDS = 30L

/**
 * [scope]'s hold work request (§5.9): [TransferHoldWorker], a connected network, a 30 s exponential backoff, both tags
 * and the scope's `Data`; no initial delay, and expedited, falling back to a regular job, only if [expedited].
 */
internal fun holdRequest(scope: ScopeKey, expedited: Boolean): OneTimeWorkRequest {
    val hash16 = scope.hash16
    val builder = OneTimeWorkRequestBuilder<TransferHoldWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, HOLD_BACKOFF_SECONDS, TimeUnit.SECONDS)
        .addTag(HoldWorkData.TAG)
        .addTag(HoldWorkData.scopeTag(hash16))
        .setInputData(HoldWorkData.encode(scope))
    if (expedited) builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
    return builder.build()
}

/** WorkManager's JobScheduler service, named rather than imported: the class is WorkManager's own. */
private const val SYSTEM_JOB_SERVICE = "androidx.work.impl.background.systemjob.SystemJobService"

/**
 * Whether this process runs WorkManager's workers (D53): it is the process `SystemJobService` is declared in, or
 * `Configuration.defaultProcessName` when the app sets one; with no [configuration], as when WorkManager can't be had,
 * only the declared process. A PackageManager call, and below API 28 an ActivityManager one, so never on the pump; an
 * unknown process name counts as this one.
 */
internal fun runsWorkManagerWorkers(context: Context, configuration: Configuration?): Boolean {
    val current = currentProcessName(context) ?: return true
    val declared = systemJobServiceProcess(context) ?: context.applicationInfo.processName
    return current == declared || (configuration != null && current == configuration.defaultProcessName)
}

private fun currentProcessName(context: Context): String? = if (Build.VERSION.SDK_INT >= 28) {
    Application.getProcessName()
} else {
    val pid = Process.myPid()
    val activities = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    activities?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName
}

private fun systemJobServiceProcess(context: Context): String? = try {
    val component = ComponentName(context.packageName, SYSTEM_JOB_SERVICE)
    val info = if (Build.VERSION.SDK_INT >= 33) {
        context.packageManager.getServiceInfo(component, PackageManager.ComponentInfoFlags.of(0))
    } else {
        @Suppress("DEPRECATION") // The flags overload is API 33+.
        context.packageManager.getServiceInfo(component, 0)
    }
    info.processName
} catch (e: PackageManager.NameNotFoundException) {
    null
} catch (e: RuntimeException) {
    null
}
