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
import androidx.sqlite.execSQL
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.internal.monitor.PlatformMonitors
import com.amplifyframework.storage.s3.client.internal.registry.ScopeKey
import com.amplifyframework.storage.s3.client.internal.store.InMemoryTransferStore
import com.amplifyframework.storage.s3.client.internal.store.MemoryOnlyReason
import com.amplifyframework.storage.s3.client.internal.store.StoreMode
import com.amplifyframework.storage.s3.client.internal.store.TransferStoreLocation
import com.amplifyframework.storage.s3.client.internal.work.WorkManagerHoldScheduler
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.ForkedLock
import com.amplifyframework.storage.s3.client.support.ProcessDeathHarness
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.isolatedRuntime
import com.amplifyframework.storage.s3.client.support.location
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.racing
import com.amplifyframework.storage.s3.client.support.rows
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.testRecord
import com.amplifyframework.storage.s3.client.support.videos
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.storage.s3.client.support.withConnection
import com.amplifyframework.storage.s3.client.support.withThreads
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/** The process's transfer engine: one coordinator per scope (SW-C8), its stores' files, and stopping it in tests. */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferRuntimeTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `making a runtime and its coordinators reads nothing from the context`() = runTest(timeout = 30.seconds) {
        // Given: a context that answers nothing
        val context = mockk<Context>()

        // When: the process's environment over it builds a runtime and two scopes' coordinators, with their stores
        val runtime = TransferRuntime(EngineEnvironment.production(context))
        runtime.registry.coordinator(ScopeKey.of("my-photos", "us-east-1"))
        runtime.registry.coordinator(ScopeKey.of("my-videos", "us-east-1"))
        runtime.shutdownForTests()

        // Then: nothing was asked of it, so no file and no WorkManager call
        confirmVerified(context)
    }

    @Test
    fun `the process's environment hears the platform's monitors, from a closed gate, and holds through WorkManager`() {
        // Given: a context that answers nothing
        val context = mockk<Context>()

        // When: the process's environment is built over it
        val environment = EngineEnvironment.production(context)

        // Then: its coordinators hear the platform's monitors, whose gate is closed until their first reads, keep
        // their hold through WorkManager, reading nothing yet, and run startup cleanup again every 24 h (§5.18)
        val monitors = environment.monitors.shouldBeInstanceOf<PlatformMonitors>()
        monitors.gate.isOpen shouldBe false
        monitors.gate.grant.known shouldBe false
        environment.holds.shouldBeInstanceOf<WorkManagerHoldScheduler>()
        environment.cleanupInterval shouldBe 24.hours.inWholeNanoseconds
        confirmVerified(context)
    }

    @Test
    fun `the process's stores log behind the engine's guard, so a sink that throws changes nothing they do`() =
        runTest(timeout = 30.seconds) {
            // Given: a store file an earlier launch left in a base directory, holding a transfer to resume and a record
            // whose key isn't UTF-8, which a first load skips, warns of and deletes; and an app's log sink that throws
            // at every log, as one writing to a closed file would
            val base = folder.newFolder()
            val directory = File(base, TransferStoreLocation.DIRECTORY_NAME)
            val earlier = sqliteStore(directory)
            earlier.upsert(testRecord("resume-me"))
            earlier.upsert(testRecord("bad-row"))
            earlier.close()
            withConnection(location(directory).storeFile) {
                it.execSQL("UPDATE transfers SET object_key = x'C328' WHERE id = 'bad-row'")
            }
            val logger = RecordingLogger().apply { throwing = { IllegalStateException("The sink's file is closed.") } }
            val context = mockk<Context> { every { getSystemService(Context.USER_SERVICE) } returns null }

            // When: the process's environment over that base directory makes the scope's store, which opens and loads
            val store = EngineEnvironment.production(context, base, logger = logger)
                .stores(photos, Dispatchers.IO.limitedParallelism(1))
            val mode = store.open()
            val loaded = store.load().map { it.record.id.value }
            store.close()

            // Then: the store warned, its sink threw, and the load went on as if the sink had taken it: the transfer
            // to resume loaded, and the record it skipped is gone from the file
            logger.messages.map { it.first } shouldContain LogLevel.Warn
            mode shouldBe StoreMode.Persistent
            loaded shouldBe listOf("resume-me")
            withConnection(location(directory).storeFile) { it.rows("SELECT id FROM transfers") } shouldBe
                listOf(listOf("resume-me"))
        }

    @Test
    fun `64 concurrent first uses of a scope build one coordinator, which NFC and NFD spellings share`() =
        runTest(timeout = 30.seconds) {
            // Given: an engine whose coordinators never run, and a bucket name spelled composed and decomposed
            val dispatcher = StandardTestDispatcher(testScheduler)
            val runtime = TransferRuntime(
                EngineEnvironment(
                    dispatchers = EngineDispatchers(dispatcher, dispatcher),
                    stores = { _, _ -> InMemoryTransferStore() }
                )
            )
            val spellings =
                listOf(ScopeKey.of("caf\u00E9-uploads", "us-east-1"), ScopeKey.of("cafe\u0301-uploads", "us-east-1"))

            // When: 64 threads ask for the scope at once, half in each spelling
            val coordinators = withThreads(64) { threads ->
                racing(threads, 64) { index -> runtime.registry.coordinator(spellings[index % 2]) }
            }

            // Then: one coordinator, for every thread
            coordinators.distinct() shouldHaveSize 1
            runtime.registry.all shouldBe coordinators.distinct()
            launch { runtime.shutdownForTests() }
            advanceUntilIdle()
        }

    @Test
    fun `a second runtime in this JVM keeps its transfers in memory, and another process still finds the lock held`() =
        runTest(timeout = 50.seconds) {
            // Given: two runtimes over one store directory, as two test runtimes in one JVM would be
            val harness = ProcessDeathHarness(folder.newFolder(), testScheduler)
            val first = harness.start()
            val second = harness.start()
            listOf(first, second).forEach { it.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds())) }

            // When: each runs a persisted transfer, the first runtime first
            first.submit(first.machine(persists = true), persisted = true)
            advanceUntilIdle()
            second.submit(second.machine(persists = true), persisted = true)
            advanceUntilIdle()

            // Then: the first holds the file; the second opened no channel of its lock, so it keeps its transfers in
            // memory and another process still finds the lock held, until the first is killed (SW-C8)
            first.coordinator.snapshot().reattach shouldBe Reattach.Done(epoch = 1, loaded = emptyList())
            second.coordinator.snapshot().reattach shouldBe Reattach.Refused(MemoryOnlyReason.HELD_IN_THIS_JVM)
            ForkedLock.canLock(harness.location().lockFile).shouldBeFalse()
            harness.kill(first)
            ForkedLock.canLock(harness.location().lockFile).shouldBeTrue()
            harness.killAll()
        }

    @Test
    fun `shutdownForTests finishes the queued writes, closes the stores and fails later submits at once`() =
        runTest(timeout = 10.seconds) {
            // Given: a persisted transfer whose first writes wait for the store
            val engine = EngineHarness(testScheduler)
            val saved = CompletableDeferred<Unit>()
            engine.store.holdAll(saved)
            val first = engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
            runCurrent()

            // When: the runtime stops while they wait, the store then saves, and another transfer is submitted
            val stop = launch { engine.runtime.shutdownForTests() }
            runCurrent()
            saved.complete(Unit)
            advanceUntilIdle()
            val late = engine.submit(engine.machine(persists = true), persisted = true)

            // Then: the queued writes were made, then the store closed; the late transfer failed at once, and no other
            // coordinator can be built
            stop.isCompleted.shouldBeTrue()
            engine.store.log shouldBe listOf("open", "load", "upsert ${first.id.value} 1 in_progress", "close")
            late.handle.state shouldBe FAILED
            val error = late.operation.result().shouldBeFailure().error
            error.shouldBeInstanceOf<AmplifyS3UnknownException>().message shouldBe
                "The transfer could not start because this bucket's transfers have stopped."
            shouldThrow<IllegalStateException> { engine.runtime.registry.coordinator(videos) }
            engine.checkEnd()
        }

    @Test
    fun `racing first calls for the process's runtime make one runtime`() = runTest(timeout = 30.seconds) {
        // Given: no process runtime yet, and a context that answers nothing, since making one reads nothing from it
        val saved = TransferRuntime.replaceProcessRuntimeForTests(null)
        try {
            val context = mockk<Context>()

            // When: 64 threads ask for it at once
            val runtimes = withThreads(64) { threads -> racing(threads, 64) { TransferRuntime.get(context) } }

            // Then: one runtime, for every thread
            runtimes.distinct() shouldHaveSize 1
        } finally {
            TransferRuntime.replaceProcessRuntimeForTests(saved)
        }
    }

    @Test
    fun `installed runtimes stand in for the process's in turn, and one that stopped never does again`() =
        runTest(timeout = 30.seconds) {
            // Given: the process's runtime, and four test runtimes
            val process = isolatedRuntime()
            val saved = TransferRuntime.replaceProcessRuntimeForTests(process)
            try {
                val context = mockk<Context>()
                val (first, second, third, fourth) = List(4) { isolatedRuntime() }

                // When: two are installed and stop in the order they were installed; then two more, stopping in the
                // other order
                TransferRuntime.install(first)
                TransferRuntime.install(second)
                val whileBoth = TransferRuntime.get(context)
                first.killForTests()
                val afterFirst = TransferRuntime.get(context)
                second.killForTests()
                val afterBoth = TransferRuntime.get(context)
                TransferRuntime.install(third)
                TransferRuntime.install(fourth)
                fourth.shutdownForTests()
                val afterFourth = TransferRuntime.get(context)
                third.shutdownForTests()

                // Then: the latest installed one stood in while it ran, and a stopped one never came back; with none
                // left, the process's own did
                whileBoth shouldBeSameInstanceAs second
                afterFirst shouldBeSameInstanceAs second
                afterBoth shouldBeSameInstanceAs process
                afterFourth shouldBeSameInstanceAs third
                TransferRuntime.get(context) shouldBeSameInstanceAs process
            } finally {
                TransferRuntime.replaceProcessRuntimeForTests(saved)
            }
        }
}
