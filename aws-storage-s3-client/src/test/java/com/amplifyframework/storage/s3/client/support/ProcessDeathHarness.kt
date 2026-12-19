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

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectOutcome
import com.amplifyframework.storage.s3.client.internal.coordinator.EffectRequest
import com.amplifyframework.storage.s3.client.internal.coordinator.perform
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.SQLiteTransferStore
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler

/**
 * The process-death harness's core (§7 rule 6): "processes" that are runtimes over one store [directory] and one
 * WorkManager database, [work], each with real SQLite stores, a fake WorkManager over [work] and an engine of its own
 * on [scheduler]. A test kills one at any input boundary, as a process death would: nothing queued is applied or
 * written, its hold runs end reporting nothing, the connection closes and the scope's lock is released, and
 * WorkManager's next start finds RUNNING work ENQUEUED, before the next process starts. Unlike a death, a kill cancels
 * each effect, so a staging in flight deletes its partial file: a test of that crash plants the file itself. A
 * process's client construction warms up each scope whose store file is in the directory, as production's does (§5.4).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ProcessDeathHarness(private val directory: File, private val scheduler: TestCoroutineScheduler) {
    private val running = mutableListOf<EngineHarness>()

    /** WorkManager's database, which outlives every process. */
    val work = FakeWorkDatabase { EPOCH_MS + scheduler.currentTime }

    /**
     * Starts the next process: an engine whose stores are the scope's SQLite files in the directory, which holds its
     * staging directories too, its effects run as [runEffect] does, its cleanup run again every [cleanupInterval] if a
     * test passes one, its stores opened through [driver].
     */
    fun start(
        runEffect: suspend (EffectRequest) -> EffectOutcome = ::perform,
        cleanupInterval: Long? = null,
        driver: SQLiteDriver = BundledSQLiteDriver()
    ): EngineHarness {
        val engine = EngineHarness(
            scheduler,
            stores = { scope, lane -> store(scope, lane, driver) },
            runEffect = runEffect,
            holds = true,
            work = work,
            directory = directory,
            cleanupInterval = cleanupInterval,
            storeExists = { scope -> location(scope).storeFile.isFile }
        )
        running += engine
        return engine
    }

    /** Kills [process], which never runs again, and checks its end as every engine test's is. */
    suspend fun kill(process: EngineHarness) {
        stop(process)
        process.checkEnd()
    }

    /** Kills every process still running, for a test's end, so no lock outlives it in this JVM, then checks each. */
    suspend fun killAll() {
        val processes = running.toList()
        processes.forEach { stop(it) }
        processes.forEach { it.checkEnd() }
    }

    private suspend fun stop(process: EngineHarness) {
        running -= process
        process.holds?.die()
        process.runtime.killForTests()
    }

    /** Where [scope]'s files are. */
    fun location(scope: ScopeKey = photos) = location(directory, scope)

    // On the writer's lane and behind the engine's log guard, as in production, so its calls run when the test advances
    // the scheduler, and a sink that throws changes nothing they do.
    private fun EngineHarness.store(scope: ScopeKey, lane: CoroutineDispatcher, driver: SQLiteDriver) =
        SQLiteTransferStore(
            scope = scope,
            directory = { this@ProcessDeathHarness.directory },
            lane = lane,
            clock = clock,
            logger = environment.logger,
            driver = driver
        )
}
