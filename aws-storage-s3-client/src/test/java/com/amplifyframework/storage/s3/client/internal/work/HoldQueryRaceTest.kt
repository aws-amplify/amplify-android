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

import androidx.work.WorkInfo
import androidx.work.WorkInfo.State.ENQUEUED
import com.amplifyframework.storage.s3.client.internal.coordinator.HoldControl
import com.amplifyframework.storage.s3.client.support.TestWorkManager
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.waitingTransfer
import com.amplifyframework.storage.s3.client.support.workManagerTest
import io.kotest.matchers.shouldBe
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A query racing an enqueue (§7, G6), under real WorkManager in `PRESERVE_EXECUTORS` with a task executor the test owns:
 * WorkManager's commands and Room's queries wait in it until the test runs them, on its one thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class HoldQueryRaceTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    /**
     * Holds every task until [runAll], which runs them on the calling thread, those they queue included; once
     * [released], it runs each at once, as closing WorkManager's database waits for one.
     */
    private class HeldExecutor : Executor {
        private val tasks = LinkedBlockingQueue<Runnable>()

        @Volatile
        private var released = false

        override fun execute(command: Runnable) {
            if (released) command.run() else tasks.put(command)
        }

        fun runAll() {
            while (true) (tasks.poll() ?: return).run()
        }

        fun release() {
            released = true
            runAll()
        }
    }

    private val executor = HeldExecutor()
    private lateinit var work: TestWorkManager

    @Before
    fun setUp() {
        work = TestWorkManager(taskExecutor = executor)
        // WorkManager's own start-up tasks, such as its force-stop check.
        executor.runAll()
    }

    @After
    fun tearDown() {
        executor.release()
        work.close()
    }

    // Runs the engine and the held executor in turns, the executor first, until [done] holds after the engine's turn:
    // a Room query takes several turns. A task the engine queues in the last turn waits for the next call.
    private suspend fun TestScope.pumpUntil(done: suspend () -> Boolean) {
        repeat(PUMP_ROUNDS) {
            executor.runAll()
            runCurrent()
            if (done()) return
        }
        error("The engine and WorkManager didn't settle in $PUMP_ROUNDS turns.")
    }

    // The scope's hold work, read through the held executor.
    private fun infos(): List<WorkInfo> {
        val future = work.workManager.getWorkInfosForUniqueWork(HoldWorkData.uniqueName(photos.hash16))
        executor.runAll()
        return future.get()
    }

    @Test
    fun `no query reads before an enqueue's operation commits, so a transition racing it makes one work`() =
        workManagerTest(work) { engine ->
            try {
                // Given: a persisted transfer whose query answered, empty, so the coordinator asked for a REPLACE,
                // which waits in WorkManager's executor
                engine.waitingTransfer()
                runCurrent()
                pumpUntil { engine.coordinator.snapshot().hold.enqueuing }

                // When: a second transfer comes while the enqueue hasn't committed
                engine.waitingTransfer()
                runCurrent()

                // Then: no query started; the transition waits for the operation
                engine.coordinator.snapshot().hold.run {
                    querying shouldBe false
                    recheck shouldBe true
                }

                // When: WorkManager runs its commands, the enqueue first, then the query that follows it
                pumpUntil { engine.coordinator.snapshot().hold.run { !querying && !enqueuing && !recheck } }

                // Then: that query found the work enqueued, so the scope has one work
                infos().map { it.state } shouldBe listOf(ENQUEUED)
                engine.coordinator.snapshot().hold.mode shouldBe HoldControl.Mode.REQUESTED
            } catch (e: Throwable) {
                // A query still waiting in the executor would hold the engine's stop for ever.
                executor.release()
                throw e
            }
        }

    private companion object {
        const val PUMP_ROUNDS = 50
    }
}
