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

import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.SQLiteTransferStore
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler

/**
 * The process-death harness's core (§7 rule 6): "processes" that are runtimes over one store [directory], each with
 * real SQLite stores and an engine of its own on [scheduler]. A test kills one at any input boundary, as a process
 * death would: nothing queued is applied or written, the connection closes and the scope's lock is released, before
 * the next starts. The hold PR adds WorkManager's database, and recovery the warm start and the hold run.
 */
internal class ProcessDeathHarness(private val directory: File, private val scheduler: TestCoroutineScheduler) {
    private val running = mutableListOf<EngineHarness>()

    /** Starts the next process: an engine whose stores are the scope's SQLite files in the directory. */
    fun start(): EngineHarness {
        val engine = EngineHarness(scheduler, stores = { scope, lane -> store(scope, lane) })
        running += engine
        return engine
    }

    /** Kills [process], which never runs again. */
    suspend fun kill(process: EngineHarness) {
        running -= process
        process.runtime.killForTests()
    }

    /** Kills every process still running, for a test's end, so no lock outlives it in this JVM. */
    suspend fun killAll() {
        running.toList().forEach { kill(it) }
    }

    /** Where [scope]'s files are. */
    fun location(scope: ScopeKey = photos) = location(directory, scope)

    // On the writer's lane and behind the engine's log guard, as in production, so its calls run when the test advances
    // the scheduler, and a sink that throws changes nothing they do.
    private fun EngineHarness.store(scope: ScopeKey, lane: CoroutineDispatcher) = SQLiteTransferStore(
        scope = scope,
        directory = { directory },
        lane = lane,
        clock = clock,
        logger = environment.logger
    )
}
