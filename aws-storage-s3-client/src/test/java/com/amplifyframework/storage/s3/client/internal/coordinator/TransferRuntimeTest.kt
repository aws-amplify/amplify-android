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
import android.os.UserManager
import androidx.sqlite.execSQL
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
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
import com.amplifyframework.storage.s3.client.support.collectGarbageUntil
import com.amplifyframework.storage.s3.client.support.construct
import com.amplifyframework.storage.s3.client.support.isolatedRuntime
import com.amplifyframework.storage.s3.client.support.location
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.racing
import com.amplifyframework.storage.s3.client.support.rows
import com.amplifyframework.storage.s3.client.support.savedUpload
import com.amplifyframework.storage.s3.client.support.sqliteStore
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.testRecord
import com.amplifyframework.storage.s3.client.support.videos
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.storage.s3.client.support.withConnection
import com.amplifyframework.storage.s3.client.support.withThreads
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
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

    @Test
    fun `a warm start asks for WorkManager first, then warms each scope whose store file exists, and no other`() =
        runTest(timeout = 10.seconds) {
            // Given: an engine where only the photos scope has a store file, and a WorkManager whose getInstance waits
            val checked = CopyOnWriteArrayList<ScopeKey>()
            val engine = EngineHarness(holds = true, scheduler = testScheduler, storeExists = { scope ->
                checked += scope
                scope == photos
            })
            val probe = CompletableDeferred<Unit>()
            checkNotNull(engine.holds).probeGate = probe
            engine.running {
                // When: a client of both scopes is built, and WorkManager then answers
                engine.construct(scopes = setOf(photos, videos))
                val launched = engine.runtime.registry.all
                runCurrent()
                val whileProbing = checked.toList()
                probe.complete(Unit)
                runCurrent()

                // Then: the construction built nothing; nothing was looked for while WorkManager was asked, quietly;
                // then each scope was looked for, and only photos got a coordinator, which loaded its store
                launched.shouldBeEmpty()
                whileProbing.shouldBeEmpty()
                checkNotNull(engine.holds).quietProbes.get() shouldBe 2
                checked shouldBe listOf(photos, videos)
                engine.runtime.registry.all.map { it.scope } shouldBe listOf(photos)
                engine.coordinator.snapshot().reattach shouldBe Reattach.Done(epoch = 1, loaded = emptyList())
                engine.store.log shouldBe listOf("open", "load")
                engine.logger.messages shouldContain
                    (LogLevel.Debug to "A client's warm start loads the stores of 1 of its 2 buckets.")
            }
        }

    @Test
    fun `a second client built while the first's warm start loads binds, so the saved upload takes its context`() =
        runTest(timeout = 10.seconds) {
            // Given: an engine whose scope's store holds an upload saved in progress, and whose load waits
            val engine = EngineHarness(testScheduler, storeExists = { true })
            val saved = savedUpload(folder.newFile("photo.jpg").apply { writeBytes(ByteArray(100) { it.toByte() }) })
            engine.store.seed(saved)
            engine.transport.script(PUT, putSucceeds())
            val load = CompletableDeferred<Unit>()
            engine.store.holding = { line -> load.takeIf { line == "load" } }
            val first = testContext()
            val second = testContext()
            engine.running {
                // When: a client is built, and its warm start builds the coordinator and starts the load; a second
                // client is built, and the load then answers
                engine.construct(first)
                runCurrent()
                val built = engine.runtime.registry.all.size
                engine.construct(second)
                runCurrent()
                load.complete(Unit)
                advanceUntilIdle()

                // Then: the second's registration found the coordinator, so it bound (§5.10 step 4), and the upload
                // took its context ahead of the first's, its PutObject sent with it; delivered, it holds none (§5.16)
                built shouldBe 1
                engine.transportContexts.single() shouldBeSameInstanceAs second
                engine.coordinator.snapshot().keptResults.getValue(saved.id).shouldBeInstanceOf<Result.Success<*>>()
            }
        }

    @Test
    fun `a warm start's store check that throws leaves that scope to its next need, logged with no path`() =
        runTest(timeout = 10.seconds) {
            // Given: an engine whose check of the videos scope's store file throws, its message naming a path
            val engine = EngineHarness(testScheduler, storeExists = { scope ->
                if (scope == videos) throw SecurityException("/data/user/0/com.example/no_backup is denied")
                true
            })
            engine.running {
                // When: a client of both scopes is built
                engine.construct(scopes = setOf(videos, photos))
                runCurrent()

                // Then: photos was warmed and videos left alone, logged at debug by its hash and the error's class
                engine.runtime.registry.all.map { it.scope } shouldBe listOf(photos)
                engine.logger.messages.filter { "looked for" in it.second } shouldBe listOf(
                    LogLevel.Debug to
                        "Transfer store ${videos.hash16} could not be looked for: java.lang.SecurityException."
                )
            }
        }

    @Test
    fun `a kill or a stop cancels a warm start still to run, and one launched after builds and asks for nothing`() =
        runTest(timeout = 10.seconds) {
            listOf<Pair<String, suspend (TransferRuntime) -> Unit>>(
                "a kill" to { it.killForTests() },
                "a stop" to { it.shutdownForTests() }
            ).forEach { (name, stop) ->
                // Given: an engine whose scope has a store file
                val engine = EngineHarness(testScheduler, holds = true, storeExists = { true })

                // When: a client's warm start is launched, the runtime stops before it runs, and another is launched
                engine.construct()
                stop(engine.runtime)
                engine.runtime.warmStart(setOf(photos))
                runCurrent()

                // Then: neither asked for WorkManager or built a coordinator
                withClue(name) {
                    checkNotNull(engine.holds).probes.get() shouldBe 0
                    engine.runtime.registry.all.shouldBeEmpty()
                }
                engine.checkEnd()
            }
        }

    @Test
    fun `a client closed before its warm start runs gets none, so nothing is asked for or loaded`() =
        runTest(timeout = 10.seconds) {
            // Given: an engine whose scope has a store file
            val engine = EngineHarness(testScheduler, holds = true, storeExists = { true })
            engine.running {
                // When: a client is built, and closed before its warm start runs
                val closing = testContext()
                engine.construct(closing)
                closing.close()
                runCurrent()

                // Then: its warm start asked for no WorkManager and built no coordinator, as a closed Swift client
                // runs nothing
                checkNotNull(engine.holds).probes.get() shouldBe 0
                engine.runtime.registry.all.shouldBeEmpty()
                engine.logger.messages shouldContain
                    (LogLevel.Debug to "A client's warm start skips a client closed before it ran.")
            }
        }

    @Test
    fun `a client closed while its warm start asks for WorkManager gets no coordinator, so no store is loaded`() =
        runTest(timeout = 10.seconds) {
            // Given: an engine whose scope has a store file, and a WorkManager whose getInstance waits
            val engine = EngineHarness(testScheduler, holds = true, storeExists = { true })
            val probe = CompletableDeferred<Unit>()
            checkNotNull(engine.holds).probeGate = probe
            engine.running {
                // When: a client is built, its warm start asks for WorkManager, and the client is closed before
                // WorkManager answers
                val closing = testContext()
                engine.construct(closing)
                runCurrent()
                val asked = checkNotNull(engine.holds).probes.get()
                closing.close()
                probe.complete(Unit)
                runCurrent()

                // Then: having asked, it built no coordinator, so the store wasn't opened
                asked shouldBe 1
                engine.runtime.registry.all.shouldBeEmpty()
                engine.store.log.shouldBeEmpty()
                engine.logger.messages shouldContain
                    (LogLevel.Debug to "A client's warm start skips a client closed before it ran.")
            }
        }

    @Test
    fun `a client the GC collects before its warm start runs gets none, so nothing is asked for or loaded`() =
        runTest(timeout = 10.seconds) {
            // Given: an engine whose scope has a store file
            val engine = EngineHarness(testScheduler, holds = true, storeExists = { true })
            engine.running {
                // When: a client nothing references is built, and the GC collects it before its warm start runs
                val client = constructUnreferenced(engine)
                collectGarbageUntil { client.get() == null }
                runCurrent()

                // Then: as for a closed client, nothing was asked for, built or opened
                checkNotNull(engine.holds).probes.get() shouldBe 0
                engine.runtime.registry.all.shouldBeEmpty()
                engine.store.log.shouldBeEmpty()
                engine.logger.messages shouldContain
                    (LogLevel.Debug to "A client's warm start skips a client closed before it ran.")
            }
        }

    @Test
    fun `a kill or a stop while a warm start asks for WorkManager ends it, logging no failed ask`() =
        runTest(timeout = 10.seconds) {
            listOf<Pair<String, suspend (TransferRuntime) -> Unit>>(
                "a kill" to { it.killForTests() },
                "a stop" to { it.shutdownForTests() }
            ).forEach { (name, stop) ->
                // Given: an engine whose scope has a store file, and a WorkManager whose getInstance waits
                val engine = EngineHarness(testScheduler, holds = true, storeExists = { true })
                checkNotNull(engine.holds).probeGate = CompletableDeferred()

                // When: a client's warm start asks for WorkManager, and the runtime stops while it waits
                engine.construct()
                runCurrent()
                val asked = checkNotNull(engine.holds).probes.get()
                stop(engine.runtime)

                // Then: the stop cancelled the ask, which isn't logged as one that failed, and nothing was built
                withClue(name) {
                    asked shouldBe 1
                    engine.logger.messages.filter { "could not ask for WorkManager" in it.second }.shouldBeEmpty()
                    engine.runtime.registry.all.shouldBeEmpty()
                }
                engine.checkEnd()
            }
        }

    @Test
    fun `before the device's first unlock a warm start asks for nothing, neither WorkManager nor a store`() =
        runTest(timeout = 10.seconds) {
            // Given: an engine whose scope has a store file, on a device not yet unlocked
            val checked = CopyOnWriteArrayList<ScopeKey>()
            val engine = EngineHarness(
                testScheduler,
                holds = true,
                storeExists = { scope ->
                    checked += scope
                    true
                },
                userUnlocked = { false }
            )
            engine.running {
                // When: a client is built, and what it launched runs
                engine.construct()
                runCurrent()

                // Then: WorkManager wasn't asked for, which would initialise it where it can't open its database, no
                // store was looked for, and nothing was built
                checkNotNull(engine.holds).probes.get() shouldBe 0
                checked.shouldBeEmpty()
                engine.runtime.registry.all.shouldBeEmpty()
                val skipped = "A client's warm start asks for nothing before the device's first unlock; its " +
                    "buckets' stores load at their first need after the unlock."
                engine.logger.messages shouldContain (LogLevel.Debug to skipped)
            }
        }

    @Test
    fun `a warm start whose unlock check throws counts the device as locked, so it asks for nothing`() =
        runTest(timeout = 10.seconds) {
            // Given: an engine whose scope has a store file, and whose check of the device's unlock throws, as a
            // UserManager call the platform refuses
            val checked = CopyOnWriteArrayList<ScopeKey>()
            val engine = EngineHarness(
                testScheduler,
                holds = true,
                storeExists = { scope ->
                    checked += scope
                    true
                },
                userUnlocked = { throw SecurityException("/data/user/0/com.example is denied") }
            )
            engine.running {
                // When: a client is built, and what it launched runs
                engine.construct()
                runCurrent()

                // Then: as before the first unlock, WorkManager wasn't asked for, which would initialise it where it
                // may crash the process, no store was looked for and nothing was built; logged by the error's class
                checkNotNull(engine.holds).probes.get() shouldBe 0
                checked.shouldBeEmpty()
                engine.runtime.registry.all.shouldBeEmpty()
                val failed = "A client's warm start could not check the device's unlock: java.lang.SecurityException."
                engine.logger.messages shouldContain (LogLevel.Debug to failed)
            }
        }

    @Test
    fun `a warm start whose process check throws counts the process as WorkManager's, so it probes and loads`() =
        runTest(timeout = 10.seconds) {
            // Given: an engine whose scope has a store file, and whose check of the manifest's worker process throws
            val engine = EngineHarness(testScheduler, holds = true, storeExists = { true })
            checkNotNull(engine.holds).workersCheckFailure = SecurityException("com.example:worker is denied")
            engine.running {
                // When: a client is built, and what it launched runs
                engine.construct()
                runCurrent()

                // Then: as with an unknown process name, it counted as this process: WorkManager was asked for,
                // quietly, and the scope's store loaded; logged by the error's class
                checkNotNull(engine.holds).quietProbes.get() shouldBe 2
                engine.coordinator.snapshot().reattach shouldBe Reattach.Done(epoch = 1, loaded = emptyList())
                engine.store.log shouldBe listOf("open", "load")
                val failed = "A client's warm start could not check its process: java.lang.SecurityException."
                engine.logger.messages shouldContain (LogLevel.Debug to failed)
            }
        }

    @Test
    fun `a warm start in a process that doesn't run WorkManager's workers asks for nothing`() =
        runTest(timeout = 10.seconds) {
            // Given: an engine whose scope has a store file, in a process the manifest runs no workers in (G9)
            val checked = CopyOnWriteArrayList<ScopeKey>()
            val engine = EngineHarness(testScheduler, holds = true, storeExists = { scope ->
                checked += scope
                true
            })
            checkNotNull(engine.holds).workersHere = false
            engine.running {
                // When: a client is built, and what it launched runs
                engine.construct()
                runCurrent()

                // Then: WorkManager wasn't asked for, which would initialise it here, and no store was looked for or
                // loaded, so the bucket's lock is left to WorkManager's process; the first need here loads it
                checkNotNull(engine.holds).probes.get() shouldBe 0
                checked.shouldBeEmpty()
                engine.runtime.registry.all.shouldBeEmpty()
                engine.store.log.shouldBeEmpty()
            }
        }

    @Test
    fun `the process's environment finds a scope's store file, and looks for none before the first unlock`() =
        runTest(timeout = 10.seconds) {
            // Given: a base directory whose photos store an earlier launch left, and contexts of an unlocked user and
            // of one not yet unlocked
            val base = folder.newFolder()
            val directory = File(base, TransferStoreLocation.DIRECTORY_NAME)
            val earlier = sqliteStore(directory)
            earlier.upsert(testRecord("saved"))
            earlier.close()
            val unlocked = mockk<Context> { every { getSystemService(Context.USER_SERVICE) } returns null }
            val users = mockk<UserManager> { every { isUserUnlocked } returns false }
            val locked = mockk<Context> { every { getSystemService(Context.USER_SERVICE) } returns users }

            // When: each one's environment looks for the two scopes' store files; the locked one's also with no base
            // directory, as in production, where the store files are in noBackupFilesDir
            val found = EngineEnvironment.production(unlocked, base).storeExists
            val foundWhileLocked = EngineEnvironment.production(locked, base).storeExists
            val inProductionWhileLocked = EngineEnvironment.production(locked)

            // Then: an unlocked user's finds the one there; a locked one's finds none, and says the device is locked,
            // asking the context only for its user, never for noBackupFilesDir, and neither made a file
            found(photos).shouldBeTrue()
            found(videos).shouldBeFalse()
            foundWhileLocked(photos).shouldBeFalse()
            inProductionWhileLocked.storeExists(photos).shouldBeFalse()
            inProductionWhileLocked.userUnlocked().shouldBeFalse()
            verify(exactly = 3) { locked.getSystemService(Context.USER_SERVICE) }
            confirmVerified(locked)
            location(directory, videos).storeFile.exists().shouldBeFalse()
        }

    // Builds a client nothing references, returned weakly; not suspending, so no frame of the test keeps it.
    private fun constructUnreferenced(engine: EngineHarness): WeakReference<ServiceContext> {
        val context = testContext()
        engine.construct(context)
        return WeakReference(context)
    }
}
