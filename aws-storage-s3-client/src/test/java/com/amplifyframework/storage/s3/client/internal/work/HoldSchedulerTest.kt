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
import android.app.ActivityManager.RunningAppProcessInfo
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.WorkManager
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.photos
import com.google.common.util.concurrent.ListenableFuture
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowApplication
import org.robolectric.shadows.ShadowProcess

/**
 * The hold's scheduler over WorkManager (§5.9, D53): which process runs WorkManager's workers, as the manifest's
 * `SystemJobService`, `Configuration.defaultProcessName` and the process's own name say; what an enqueue's failure
 * reports; and a WorkManager that can't be had, which a process its workers don't run in reads as holding nothing,
 * and WorkManager's own process as a misconfiguration.
 */
@RunWith(RobolectricTestRunner::class)
class HoldSchedulerTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val main: String
        get() = context.packageName
    private val remote: String
        get() = "$main:remote"
    private val plain = Configuration.Builder().build()

    /** An operation's result future that has failed with [error], as WorkManager's does when its block throws. */
    private class FailedFuture(private val error: Throwable) : ListenableFuture<Operation.State.SUCCESS> {
        override fun addListener(listener: Runnable, executor: Executor) = executor.execute(listener)

        override fun cancel(mayInterruptIfRunning: Boolean) = false

        override fun isCancelled() = false

        override fun isDone() = true

        override fun get(): Operation.State.SUCCESS = throw ExecutionException(error)

        override fun get(timeout: Long, unit: TimeUnit): Operation.State.SUCCESS = throw ExecutionException(error)
    }

    // A scheduler over [workManager], in a process that runs WorkManager's workers.
    private suspend fun found(workManager: WorkManager) = WorkManagerHoldScheduler(
        context,
        RecordingLogger(),
        instance = { workManager },
        runsWorkers = { _, _ -> true },
        sdkInt = 30
    ).also { it.probe() shouldBe null }

    @Test
    @Config(sdk = [30])
    fun `the main process runs WorkManager's workers, and another runs them only as the app's default process`() {
        // Given: SystemJobService declared with no process of its own, so in the main process
        val remoteDefault = Configuration.Builder().setDefaultProcessName(remote).build()

        // When: this is the main process
        ShadowApplication.setProcessName(main)

        // Then: it runs them, WorkManager's configuration known or not
        runsWorkManagerWorkers(context, plain) shouldBe true
        runsWorkManagerWorkers(context, null) shouldBe true

        // When: this is another process
        ShadowApplication.setProcessName(remote)

        // Then: it runs them only where the app made it WorkManager's default process, which needs the configuration
        runsWorkManagerWorkers(context, plain) shouldBe false
        runsWorkManagerWorkers(context, remoteDefault) shouldBe true
        runsWorkManagerWorkers(context, null) shouldBe false
    }

    @Test
    @Config(sdk = [30])
    fun `a SystemJobService declared in another process runs the workers there, not in the main process`() {
        // Given: an app that declares WorkManager's job service in its remote process
        shadowOf(context.packageManager).addOrUpdateService(
            ServiceInfo().apply {
                packageName = main
                name = SYSTEM_JOB_SERVICE
                processName = remote
                applicationInfo = context.applicationInfo
            }
        )

        // Then: the remote process runs them, and the main one doesn't
        ShadowApplication.setProcessName(remote)
        runsWorkManagerWorkers(context, plain) shouldBe true
        ShadowApplication.setProcessName(main)
        runsWorkManagerWorkers(context, plain) shouldBe false
    }

    @Test
    @Config(sdk = [24])
    fun `below API 28 the process's name comes from the running processes, and an unknown one counts as the main`() {
        // Given: this process's PID
        val activities = checkNotNull(context.getSystemService(ActivityManager::class.java))
        ShadowProcess.setPid(PID)

        // When: the running processes name this one the remote process
        shadowOf(activities).setProcesses(listOf(RunningAppProcessInfo(remote, PID, arrayOf(main))))

        // Then: it doesn't run WorkManager's workers
        runsWorkManagerWorkers(context, plain) shouldBe false

        // When: they name it the main process
        shadowOf(activities).setProcesses(listOf(RunningAppProcessInfo(main, PID, arrayOf(main))))

        // Then: it does
        runsWorkManagerWorkers(context, plain) shouldBe true

        // When: none of them is this one
        shadowOf(activities).setProcesses(listOf(RunningAppProcessInfo(remote, PID + 1, arrayOf(main))))

        // Then: an unknown name counts as this one, which holds as the main process would
        runsWorkManagerWorkers(context, plain) shouldBe true
    }

    @Test
    fun `an enqueue whose operation fails reports what its block threw`() = runTest(timeout = 10.seconds) {
        // Given: a WorkManager whose enqueue operation fails, as a full work database's would
        val failure = IllegalStateException("The work database is full.")
        val operation = mockk<Operation> { every { result } returns FailedFuture(failure) }
        val workManager = mockk<WorkManager> {
            every {
                enqueueUniqueWork(any<String>(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>())
            } returns operation
        }
        val scheduler = found(workManager)

        // When
        var reported: Throwable? = null
        scheduler.enqueue(photos, ExistingWorkPolicy.REPLACE, expedited = false) { reported = it }

        // Then: the cause itself, not WorkManager's ExecutionException, so the coordinator asks again in 30 s
        reported shouldBeSameInstanceAs failure
    }

    @Test
    fun `an enqueue that throws reports what it threw`() = runTest(timeout = 10.seconds) {
        // Given: a WorkManager whose enqueue throws before it makes an operation
        val failure = IllegalArgumentException("The request is malformed.")
        val workManager = mockk<WorkManager> {
            every {
                enqueueUniqueWork(any<String>(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>())
            } throws failure
        }
        val scheduler = found(workManager)

        // When
        var reported: Throwable? = null
        scheduler.enqueue(photos, ExistingWorkPolicy.REPLACE, expedited = false) { reported = it }

        // Then
        reported shouldBeSameInstanceAs failure
    }

    @Test
    fun `a process WorkManager's workers don't run in, which can't have WorkManager, holds nothing and logs nothing`() =
        runTest(timeout = 10.seconds) {
            // Given: a secondary process, where WorkManager's default initializer never runs, so getInstance throws
            val logger = RecordingLogger()
            val scheduler = WorkManagerHoldScheduler(
                context,
                logger,
                instance = { throw IllegalStateException("WorkManager is not initialized properly.") },
                runsWorkers = { _, configuration -> configuration != null },
                sdkInt = 30
            )

            // When: a warm start probes WorkManager, and a query asks for the scope's hold work
            val probed = scheduler.probe()
            val answer = scheduler.query(photos)

            // Then: no misconfiguration: the probe lets its saved transfers start, and they run only while it is
            // visible (D53), with nothing logged as a warning
            probed shouldBe null
            answer shouldBe HoldAnswer.OtherProcess
            logger.messages.filter { it.first == LogLevel.Warn }.shouldBeEmpty()
        }

    @Test
    fun `WorkManager's own process that can't have WorkManager is misconfigured, logged once`() =
        runTest(timeout = 10.seconds) {
            // Given: the main process, with WorkManager's initializer disabled and no provider
            val logger = RecordingLogger()
            val scheduler = WorkManagerHoldScheduler(
                context,
                logger,
                instance = { throw IllegalStateException("WorkManager is not initialized properly.") },
                runsWorkers = { _, _ -> true },
                sdkInt = 30
            )

            // When: a probe and two queries find it can't be had
            val probed = scheduler.probe()
            val answers = List(2) { scheduler.query(photos) }

            // Then: each says so, with what getInstance threw, and it was logged once
            probed.shouldBeInstanceOf<IllegalStateException>()
            answers.forEach { it.shouldBeInstanceOf<HoldAnswer.Unavailable>() }
            logger.messages.count { (level, text) -> level == LogLevel.Warn && "not initialized" in text } shouldBe 1
        }

    @Test
    fun `a warm start's quiet probe logs a WorkManager it can't have at debug, leaving the warning to a need's`() =
        runTest(timeout = 10.seconds) {
            // Given: WorkManager's own process, where the app initialises WorkManager later than a warm start asks
            val logger = RecordingLogger()
            val scheduler = WorkManagerHoldScheduler(
                context,
                logger,
                instance = { throw IllegalStateException("WorkManager is not initialized properly.") },
                runsWorkers = { _, _ -> true },
                sdkInt = 30
            )

            // When: a warm start probes quietly, and a need then probes
            val quiet = scheduler.probe(quiet = true)
            val loggedByTheWarmStart = logger.messages.toList()
            val loud = scheduler.probe()

            // Then: both found none; the quiet probe logged at debug only, so the need's still logged the warning
            quiet.shouldBeInstanceOf<IllegalStateException>()
            loud.shouldBeInstanceOf<IllegalStateException>()
            loggedByTheWarmStart shouldBe
                listOf(LogLevel.Debug to "WorkManager is not initialized yet (java.lang.IllegalStateException).")
            logger.messages.filter { it.first == LogLevel.Warn }.map { it.second } shouldBe listOf(
                "WorkManager is not initialized (java.lang.IllegalStateException), so new persisted transfers and " +
                    "listTransfers fail, and saved transfers can't continue in the background, until it is: let its " +
                    "initializer run, or initialize it in Application.onCreate. Initialized any later, it can crash " +
                    "the app whenever the system starts it in the background for saved transfers."
            )
        }

    @Test
    fun `a quiet query logs a WorkManager it can't have at debug, leaving the warning to a loud one`() =
        runTest(timeout = 10.seconds) {
            // Given: WorkManager's own process, where the app initialises WorkManager later than a warm start's load
            // raises the hold
            val logger = RecordingLogger()
            val scheduler = WorkManagerHoldScheduler(
                context,
                logger,
                instance = { throw IllegalStateException("WorkManager is not initialized properly.") },
                runsWorkers = { _, _ -> true },
                sdkInt = 30
            )

            // When: a query asks quietly, and its re-query then asks as any other does
            val quiet = scheduler.query(photos, quiet = true)
            val loggedByTheQuietOne = logger.messages.toList()
            val loud = scheduler.query(photos)

            // Then: both found none, with what getInstance threw; the quiet one logged at debug only, so the loud one
            // still logged the warning
            quiet.shouldBeInstanceOf<HoldAnswer.Unavailable>().error.shouldBeInstanceOf<IllegalStateException>()
            loud.shouldBeInstanceOf<HoldAnswer.Unavailable>()
            loggedByTheQuietOne shouldBe
                listOf(LogLevel.Debug to "WorkManager is not initialized yet (java.lang.IllegalStateException).")
            logger.messages.filter { it.first == LogLevel.Warn }.map { it.second } shouldBe listOf(
                "WorkManager is not initialized (java.lang.IllegalStateException), so new persisted transfers and " +
                    "listTransfers fail, and saved transfers can't continue in the background, until it is: let its " +
                    "initializer run, or initialize it in Application.onCreate. Initialized any later, it can crash " +
                    "the app whenever the system starts it in the background for saved transfers."
            )
        }

    @Test
    fun `whether this process runs WorkManager's workers is read from the manifest alone, without WorkManager`() {
        // Given: schedulers whose WorkManager mustn't be asked for, in the manifest's worker process and in another
        val checked = mutableListOf<Configuration?>()
        fun scheduler(here: Boolean) = WorkManagerHoldScheduler(
            context,
            RecordingLogger(),
            instance = { error("WorkManager was asked for.") },
            runsWorkers = { _, configuration ->
                checked += configuration
                here
            },
            sdkInt = 30
        )
        val workers = scheduler(here = true)
        val other = scheduler(here = false)

        // When: each is asked twice
        val answers = List(2) { workers.runsWorkersHere() } + List(2) { other.runsWorkersHere() }

        // Then: by the manifest, with no configuration, read once each
        answers shouldBe listOf(true, true, false, false)
        checked shouldBe listOf(null, null)
    }

    private companion object {
        const val PID = 4242
        const val SYSTEM_JOB_SERVICE = "androidx.work.impl.background.systemjob.SystemJobService"
    }
}
