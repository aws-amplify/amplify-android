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

import android.content.Context
import com.amplifyframework.storage.s3.client.internal.client.CollectedClients
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.registry.CoordinatorRegistry
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.work.HoldScheduler
import java.lang.ref.WeakReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * The process's transfer engine: its registry of one coordinator per scope, the environment they share, and the warm
 * starts of the clients built in it. One for the process, made lazily and kept; tests make their own, and [install]
 * one where code asks the process's.
 */
internal class TransferRuntime(val environment: EngineEnvironment) {
    /** Each scope's coordinator and registered client contexts. */
    val registry: CoordinatorRegistry<TransferCoordinator> = CoordinatorRegistry(build = ::build)

    /**
     * Its clients and their contexts, weakly: the next poll after the GC collects a client without close() closes its
     * context, if a transfer, an effect or an abort still holds it (D36).
     */
    val collectedClients = CollectedClients()

    // Where clients' warm starts run, off their constructors' threads, for the runtime's life; each catches its own
    // failures, so this only logs one that escaped, a bug.
    private val warmStarts = CoroutineScope(
        SupervisorJob() + environment.dispatchers.io + CoroutineName("amplify-s3-warm-start") +
            CoroutineExceptionHandler { _, error ->
                environment.logger.warn { "A client's warm start failed unexpectedly: ${error.javaClass.name}." }
            }
    )

    // Lock-only, under the registry's lock; the coordinator reads the registry's contexts later, from its pump, and
    // polls for collected clients after each input. It hears the monitors from here on, starting with their state now,
    // so no change between its build and this is lost.
    private fun build(scope: ScopeKey) =
        TransferCoordinator(scope, environment, collectedClients::closeCollected) { registry.contexts(scope) }
            .also(environment.monitors::subscribe)

    /**
     * A client was built for [scopes] (§5.4 step 6, D50): off the caller's thread, WorkManager is asked for, which
     * initialises it on demand, then each scope whose store file exists gets its coordinator and a warm start, which
     * loads the store, resumes what an earlier process left and starts startup cleanup with a client's context
     * (§5.18); a scope with no store gets nothing, so nothing is opened or created for it. Before the device's first
     * unlock, or in a process that doesn't run WorkManager's workers, nothing is asked for: that process's stores load,
     * and are cleaned up, at their first need after the unlock. A [client] closed or collected by the time it runs gets
     * none, as a closed Swift client runs nothing. Only launches, so the constructor calls it last and does no I/O.
     */
    fun warmStart(scopes: Set<ScopeKey>, client: ServiceContext? = null) {
        // Weakly, so a client the app drops before this runs goes with its context (D36).
        val context = client?.let(::WeakReference)
        warmStarts.launch { warmStartNow(scopes, context) }
    }

    private suspend fun warmStartNow(scopes: Set<ScopeKey>, client: WeakReference<ServiceContext>?) {
        if (closed(client)) return
        // Before the unlock no store can be seen, and WorkManager initialised on demand would crash the process; the
        // unlock doesn't run this again.
        if (!unlocked()) {
            environment.logger.debug {
                "A client's warm start asks for nothing before the device's first unlock; its buckets' stores load " +
                    "at their first need after the unlock."
            }
            return
        }
        // Elsewhere it would reset the work its own process runs, and a load would hold the bucket's lock (G9, D53).
        val holds = environment.holds
        if (holds != null && !runsWorkersHere(holds)) {
            environment.logger.debug { "A client's warm start skips a process that doesn't run WorkManager's workers." }
            return
        }
        // Whatever the stores hold, an on-demand initialisation reschedules what a force stop or a reboot left (D50);
        // quiet, as an app may initialise WorkManager later in Application.onCreate (D53).
        try {
            holds?.probe(quiet = true)
        } catch (e: Exception) {
            if (e is CancellationException && !currentCoroutineContext().isActive) throw e
            environment.logger.debug { "A client's warm start could not ask for WorkManager: ${e.javaClass.name}." }
        }
        var warmed = 0
        for (scope in scopes) {
            currentCoroutineContext().ensureActive()
            if (closed(client)) return
            if (!hasStore(scope)) continue
            val coordinator = try {
                registry.coordinator(scope)
            } catch (e: IllegalStateException) {
                // The runtime has stopped, which only tests do.
                return
            }
            coordinator.warmStart()
            warmed += 1
        }
        environment.logger.debug { "A client's warm start loads the stores of $warmed of its ${scopes.size} buckets." }
    }

    // A client closed or collected before its warm start ran gets none (Settled 6).
    private fun closed(client: WeakReference<ServiceContext>?): Boolean {
        val closed = client != null && client.get()?.isBindable != true
        if (closed) environment.logger.debug { "A client's warm start skips a client closed before it ran." }
        return closed
    }

    // A check that throws counts as locked, so nothing is asked for.
    private fun unlocked(): Boolean = try {
        environment.userUnlocked()
    } catch (e: Exception) {
        environment.logger.debug { "A client's warm start could not check the device's unlock: ${e.javaClass.name}." }
        false
    }

    // A check that throws counts as this process, as an unknown process name does.
    private fun runsWorkersHere(holds: HoldScheduler): Boolean = try {
        holds.runsWorkersHere()
    } catch (e: Exception) {
        environment.logger.debug { "A client's warm start could not check its process: ${e.javaClass.name}." }
        true
    }

    // A check that throws, as one the platform refuses, leaves that scope to its next need.
    private fun hasStore(scope: ScopeKey): Boolean = try {
        environment.storeExists(scope)
    } catch (e: Exception) {
        environment.logger.debug { "Transfer store ${scope.hash16} could not be looked for: ${e.javaClass.name}." }
        false
    }

    /**
     * Stops every coordinator for good, as tests do after each test: queued writes and pending deletes are done, stores
     * close and let go of their files, and later submits fail at once; a warm start still to run never does. The
     * runtime is never the process's again.
     */
    suspend fun shutdownForTests() {
        warmStarts.coroutineContext.job.cancelAndJoin()
        registry.close().forEach { it.shutdown() }
        uninstall(this)
    }

    /**
     * Stops every coordinator at once, as a process death does: every one halts before any is waited for, so none
     * applies another input or makes another queued write, though one under way runs to its end; then each store
     * closes its connection and lets go of its lock, so another runtime can take the files. A warm start still to run
     * never does.
     */
    suspend fun killForTests() {
        val warming = warmStarts.coroutineContext.job.also { it.cancel() }
        val coordinators = registry.close()
        coordinators.forEach { it.halt() }
        warming.join()
        coordinators.forEach { it.awaitHalt() }
        uninstall(this)
    }

    companion object {
        private val lock = ReentrantLock()

        // Guarded by lock: the runtime get() made, and the ones tests installed over it, the latest last.
        private var process: TransferRuntime? = null
        private val installed = ArrayList<TransferRuntime>()

        // What get() returns: the latest installed runtime, or else the process's own.
        @Volatile
        private var current: TransferRuntime? = null

        /** The process's runtime, made at the first call with [appContext], which construction reads nothing from. */
        fun get(appContext: Context): TransferRuntime = current ?: lock.withLock {
            current ?: TransferRuntime(EngineEnvironment.production(appContext)).also {
                process = it
                current = it
            }
        }

        /** Makes [runtime] the process's until it stops, over the runtimes installed before it; tests only. */
        fun install(runtime: TransferRuntime) = lock.withLock {
            installed += runtime
            current = runtime
        }

        /**
         * Puts [runtime] in place of the runtime get() made, and returns that one: a test seam, so a test can race the
         * first get() and then put the process's runtime back.
         */
        fun replaceProcessRuntimeForTests(runtime: TransferRuntime?): TransferRuntime? = lock.withLock {
            process.also {
                process = runtime
                current = installed.lastOrNull() ?: runtime
            }
        }

        // A runtime that stopped is never the process's again: the latest one still installed is, or else get()'s own.
        private fun uninstall(runtime: TransferRuntime) = lock.withLock {
            installed.remove(runtime)
            if (process === runtime) process = null
            current = installed.lastOrNull() ?: process
        }
    }
}
