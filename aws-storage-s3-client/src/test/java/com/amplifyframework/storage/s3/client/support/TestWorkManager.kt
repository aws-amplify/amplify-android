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

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.model.WorkSpec
import androidx.work.impl.model.WorkSpecDao
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestClock
import androidx.work.testing.TestDriver
import androidx.work.testing.WorkManagerTestInitHelper
import com.amplifyframework.storage.s3.client.internal.coordinator.TransferRuntime
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.work.HoldScheduler
import com.amplifyframework.storage.s3.client.internal.work.HoldWorkData
import com.amplifyframework.storage.s3.client.internal.work.WorkManagerHoldScheduler
import java.util.UUID
import java.util.concurrent.Executor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Real WorkManager under Robolectric (§7): `WorkManagerTestInitHelper` with [clock] as WorkManager's clock, a
 * synchronous worker executor and, unless a test gives its own [taskExecutor], WorkManager's synchronous task executors.
 * Its scheduler starts work only when [driver] says its constraints are met, and stops it when [driver] says. It builds
 * workers by their class names unless a test gives an app's [workerFactory].
 */
internal class TestWorkManager(
    val clock: TestClock = TestClock(EPOCH_MS),
    taskExecutor: Executor? = null,
    workerFactory: WorkerFactory? = null
) {
    val context: Context = ApplicationProvider.getApplicationContext()

    init {
        val configuration = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .setClock(clock)
            .apply { taskExecutor?.let(::setTaskExecutor) }
            .apply { workerFactory?.let(::setWorkerFactory) }
            .build()
        if (taskExecutor == null) {
            WorkManagerTestInitHelper.initializeTestWorkManager(context, configuration)
        } else {
            WorkManagerTestInitHelper.initializeTestWorkManager(
                context,
                configuration,
                WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS
            )
        }
    }

    val workManager: WorkManager
        get() = WorkManager.getInstance(context)

    val driver: TestDriver
        get() = checkNotNull(WorkManagerTestInitHelper.getTestDriver(context))

    /** A scheduler over this WorkManager, in a process that runs its workers. */
    fun scheduler(logger: RecordingLogger = RecordingLogger(), sdkInt: Int = android.os.Build.VERSION.SDK_INT) =
        WorkManagerHoldScheduler(context, logger, runsWorkers = { _, _ -> true }, sdkInt = sdkInt)

    /** [scope]'s hold work, as WorkManager reports it. */
    fun infos(scope: ScopeKey = photos): List<WorkInfo> =
        workManager.getWorkInfosForUniqueWork(HoldWorkData.uniqueName(scope.hash16)).get()

    /** Work [id]'s state, as WorkManager reports it; null once it is gone. */
    fun state(id: UUID): WorkInfo.State? = workManager.getWorkInfoById(id).get()?.state

    /** Whether WorkManager's processor still runs work [id], awaiting its worker's future. */
    fun awaitsWorker(id: UUID): Boolean = WorkManagerImpl.getInstance(context).processor.isEnqueued(id.toString())

    /**
     * Work [id]'s spec as WorkManager saved it: what the request asked for, expedited or not included. Read through
     * reflection, since its database's Room supertype isn't on the tests' compile classpath.
     */
    fun spec(id: UUID): WorkSpec? {
        val manager = WorkManagerImpl.getInstance(context)
        val database = WorkManagerImpl::class.java.getMethod("getWorkDatabase").invoke(manager)
        val specs = database.javaClass.getMethod("workSpecDao").invoke(database) as WorkSpecDao
        return specs.getWorkSpec(id.toString())
    }

    /** Moves WorkManager's clock on by [by]. */
    fun advance(by: Duration) {
        clock.timeMillis += by.inWholeMilliseconds
    }

    /** Closes WorkManager's database, after each test. */
    fun close() = WorkManagerTestInitHelper.closeWorkDatabase()
}

/**
 * Runs what is due on the engine's scheduler, a few rounds, so a worker WorkManager starts or stops and the
 * coordinator's answer to it both happen: WorkManager's own executors, its main-thread one included, are synchronous.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.settle() {
    repeat(SETTLE_ROUNDS) { runCurrent() }
}

private const val SETTLE_ROUNDS = 5

/**
 * Runs [body] with an engine that holds through [scheduler], over [work]'s WorkManager, installed as the process's
 * runtime so the worker WorkManager builds finds its coordinators, its store files where [storeExists] says; bounded
 * at 30 s, then the runtime stops, what its stop let go settles, and the engine's end is checked as every engine
 * test's is.
 */
internal fun workManagerTest(
    work: TestWorkManager,
    scheduler: () -> HoldScheduler = { work.scheduler() },
    storeExists: (ScopeKey) -> Boolean = { false },
    body: suspend TestScope.(EngineHarness) -> Unit
): TestResult = runTest(timeout = 30.seconds) {
    val engine = EngineHarness(testScheduler, workManager = scheduler(), storeExists = storeExists)
    TransferRuntime.install(engine.runtime)
    try {
        body(engine)
    } catch (e: Throwable) {
        engine.store.release()
        engine.runtime.killForTests()
        throw e
    }
    engine.runtime.shutdownForTests()
    settle()
    engine.checkEnd()
}

/** A persisted transfer that waits, runnable, sending nothing, until it is cancelled: it wants the hold. */
internal fun EngineHarness.waitingTransfer(): Submitted =
    submit(machine(persists = true, startsAttempt = false), persisted = true)
