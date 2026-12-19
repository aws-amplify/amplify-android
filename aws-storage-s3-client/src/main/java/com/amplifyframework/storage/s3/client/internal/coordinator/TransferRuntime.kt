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
import com.amplifyframework.storage.s3.client.internal.registry.CoordinatorRegistry
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The process's transfer engine: its registry of one coordinator per scope, and the environment they share. One for
 * the process, made lazily and kept; tests make their own, and [install] one where code asks the process's.
 */
internal class TransferRuntime(val environment: EngineEnvironment) {
    /** Each scope's coordinator and registered client contexts. */
    val registry: CoordinatorRegistry<TransferCoordinator> = CoordinatorRegistry(build = ::build)

    /**
     * Its clients and their contexts, weakly: the next poll after the GC collects a client without close() closes its
     * context, if a transfer, an effect or an abort still holds it (D36).
     */
    val collectedClients = CollectedClients()

    // Lock-only, under the registry's lock; the coordinator reads the registry's contexts later, from its pump, and
    // polls for collected clients after each input. It hears the monitors from here on, starting with their state now,
    // so no change between its build and this is lost.
    private fun build(scope: ScopeKey) =
        TransferCoordinator(scope, environment, collectedClients::closeCollected) { registry.contexts(scope) }
            .also(environment.monitors::subscribe)

    /**
     * Stops every coordinator for good, as tests do after each test: queued writes and pending deletes are done, stores
     * close and let go of their files, and later submits fail at once. The runtime is never the process's again.
     */
    suspend fun shutdownForTests() {
        registry.close().forEach { it.shutdown() }
        uninstall(this)
    }

    /**
     * Stops every coordinator at once, as a process death does: every one halts before any is waited for, so none
     * applies another input or makes another queued write, though one under way runs to its end; then each store
     * closes its connection and lets go of its lock, so another runtime can take the files.
     */
    suspend fun killForTests() {
        val coordinators = registry.close()
        coordinators.forEach { it.halt() }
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
