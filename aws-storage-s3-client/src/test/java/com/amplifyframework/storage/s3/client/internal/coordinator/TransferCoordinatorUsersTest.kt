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
import androidx.work.ExistingWorkPolicy
import aws.sdk.kotlin.services.s3.S3Client
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3CancelledException
import com.amplifyframework.storage.s3.client.AmplifyS3Client
import com.amplifyframework.storage.s3.client.AmplifyS3ClientOptions
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.IdentityIdProvider
import com.amplifyframework.storage.s3.client.S3Operation
import com.amplifyframework.storage.s3.client.S3Path
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState.CANCELLED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferHandle
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ClientCore
import com.amplifyframework.storage.s3.client.internal.client.ClientDependencies
import com.amplifyframework.storage.s3.client.internal.client.ClientLifecycle
import com.amplifyframework.storage.s3.client.internal.client.ClientSettings
import com.amplifyframework.storage.s3.client.internal.client.SdkClientCache
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.store.TransferKind
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.CreateRequest
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.ProgressCounter
import com.amplifyframework.storage.s3.client.internal.transport.PutOutcome
import com.amplifyframework.storage.s3.client.internal.transport.PutRequest
import com.amplifyframework.storage.s3.client.internal.transport.StagingSource
import com.amplifyframework.storage.s3.client.internal.transport.TransferTransport
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.HEAD
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.RecordingLogger
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.Submitted
import com.amplifyframework.storage.s3.client.support.TestTransferMachine
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.socketTimeout
import com.amplifyframework.storage.s3.client.support.testConfiguration
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.uploadRecord
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * A transfer's user of its client's context (§5.16): its submit takes one, or fails closed, and gives it back at its
 * delivery; each effect that carries the context, sent, unsent or cut short, holds one of its own until its result is
 * applied, a staging none, as Swift's stageData, and an abort's run one from its request until its last try is
 * answered, so a closed client's SDK clients close only once its last transfer is delivered and its last such effect
 * and abort have ended, whatever the gate, the hold, a block's cut, a forgotten stop or a result no one takes do
 * meanwhile; a closed context binds nothing. §7 rule 5's seeded runs race them on virtual time with calls, binds and a
 * close.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferCoordinatorUsersTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)

    // The object every scripted transfer's requests name.
    private val target = ObjectTarget(photos, "public/a.txt", accelerate = false)

    // A hidden process with no hold run on a usable network: the run gate is closed (G1).
    private val hidden = RunGate(
        GrantState(visible = false, holdAttached = false, epoch = 0),
        NetworkState(available = true, validated = true, blocked = false, epoch = 0)
    )

    @Test
    fun `a submit takes a user of its context, which it gives back at its delivery`() = engineTest { engine ->
        // Given: a transfer that isn't persisted, and one that is
        val context = testContext()
        engine.transport.script(PUT, putSucceeds(), putSucceeds())

        // When: both are submitted
        val memory = engine.submit(engine.machine(), context = context)
        val saved = engine.submit(engine.machine(persists = true), persisted = true, context = context)

        // Then: each took a user at its submit, before the pump ran
        context.userCount shouldBe 2

        // When: both complete
        advanceUntilIdle()

        // Then: each gave its user back at its delivery, before either result was taken; the persisted one is kept for
        // its result (D35), holding none
        context.userCount shouldBe 0
        engine.coordinator.snapshot().transfers shouldBe listOf(saved.id)
        memory.operation.result().shouldBeSuccess()
        saved.operation.result().shouldBeSuccess()
        advanceUntilIdle()
        context.userCount shouldBe 0
        engine.coordinator.snapshot().transfers.shouldBeEmpty()
    }

    @Test
    fun `a closed client's submit takes no user`() = engineTest { engine ->
        // Given: a closed context
        val context = testContext()
        context.close()
        val machine = engine.machine()

        // When
        val refused = engine.submit(machine, context = context)

        // Then: its handle failed before the pump ran, at the bytes it showed, with the closed error and no cause
        refused.handle.snapshot shouldBe S3TransferProgress(0, 100, FAILED)
        advanceUntilIdle()
        val error = refused.operation.result().shouldBeFailure().error
        error.shouldBeInstanceOf<AmplifyS3ConfigurationException>()
        error.message shouldBe "This AmplifyS3Client is closed."
        error.cause shouldBe null

        // And: the coordinator never took it in, nor did its machine hear of it, and it took no user
        engine.log.lines(machine.id).shouldBeEmpty()
        engine.coordinator.snapshot().transfers.shouldBeEmpty()
        context.userCount shouldBe 0
    }

    @Test
    fun `a submit the coordinator refuses gives its user back`() = runTest(timeout = 10.seconds) {
        // Given: a context, a first transfer held at its attempt, and a machine whose progress throws at its take-in
        val engine = EngineHarness(testScheduler)
        val context = testContext()
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
        val first = engine.machine()
        engine.submit(first, context = context)
        val broken = object : TransferMachine {
            override val progress: S3TransferProgress
                get() = error("No progress at all.")

            override val deadline: Long?
                get() = null

            override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> = emptyList()

            override fun deepCopy(): TransferMachine = this
        }

        // When: a second transfer with the first's ID, and the broken one, are submitted
        val duplicate = engine.submit(engine.machine(id = first.id), context = context)
        val failed = engine.submit(broken, TransferId.random(), context = context)
        advanceUntilIdle()

        // Then: both failed, and only the first transfer's user and its attempt's are held
        duplicate.operation.result().shouldBeFailure()
        failed.operation.result().shouldBeFailure()
        context.userCount shouldBe 2

        // When: the coordinator stops, and another transfer is submitted to it
        engine.runtime.shutdownForTests()
        val stopped = engine.submit(engine.machine(), context = context)

        // Then: it failed at once, giving its user back; the first's two stay with the stopped coordinator, whose inbox
        // is closed, so its cancelled attempt's result is never applied
        stopped.handle.state shouldBe FAILED
        context.userCount shouldBe 2
    }

    @Test
    fun `a closed context's SDK clients close only once its last transfer is delivered and its attempt has ended`() =
        engineTest { engine ->
            // Given: a context whose root copy a mock counts the closes of, closing on this engine's lane, and an
            // upload of it held at its attempt
            val root = mockk<S3Client>(relaxed = true)
            val context = countedContext(root, engine.dispatcher)
            val gate = CompletableDeferred<Unit>()
            engine.transport.script(PUT, waitsFor(gate, putSucceeds()))
            val upload = engine.submit(engine.machine(), context = context)
            advanceUntilIdle()

            // When: its client is closed
            context.close() shouldBe true
            advanceUntilIdle()

            // Then: the upload and its attempt each hold a user, so nothing is closed
            context.userCount shouldBe 2
            verify(exactly = 0) { root.close() }

            // When: the upload completes
            gate.complete(Unit)
            advanceUntilIdle()

            // Then: its attempt's user and its own went back, the last ones, so the root copy closed, once
            upload.operation.result().shouldBeSuccess()
            context.userCount shouldBe 0
            verify(exactly = 1) { root.close() }
        }

    @Test
    fun `an effect in flight keeps the SDK clients when no transfer does`() = engineTest { engine ->
        // Given: a closed client's upload whose PutObject goes on past its cancel, as a request deaf to cancellation
        // does, and the client's root copy counted, closing on this engine's lane
        val root = mockk<S3Client>(relaxed = true)
        val context = countedContext(root, engine.dispatcher)
        val gate = CompletableDeferred<Unit>()
        engine.transport.script(PUT, {
            withContext(NonCancellable) { gate.await() }
            PutOutcome("\"etag\"", null)
        })
        val upload = engine.submit(engine.machine(), context = context)
        advanceUntilIdle()
        try {
            context.close() shouldBe true

            // When: the upload is cancelled, delivered and forgotten while its attempt still runs
            upload.operation.cancel()
            advanceUntilIdle()

            // Then: no transfer holds the context, but the attempt holds a user of its own, so nothing is closed
            upload.handle.state shouldBe CANCELLED
            engine.coordinator.snapshot().transfers.shouldBeEmpty()
            context.userCount shouldBe 1
            verify(exactly = 0) { root.close() }
        } finally {
            // When: the attempt ends, its result stale; ended either way, so a failure isn't hidden by a teardown
            // waiting on it
            gate.complete(Unit)
        }
        advanceUntilIdle()

        // Then: its result, stale, reached no machine, and its user, the last, went back once it was applied, so the
        // root copy closed once
        engine.log.lines(upload.id) shouldBe listOf("start", "cancel")
        context.userCount shouldBe 0
        verify(exactly = 1) { root.close() }
    }

    @Test
    fun `a terminal record no handle got is kept, and its transfer holds no user`() = engineTest { engine ->
        // Given: a closed client's persisted upload, whose root copy is counted, closing on this engine's lane
        val root = mockk<S3Client>(relaxed = true)
        val context = countedContext(root, engine.dispatcher)
        engine.transport.script(PUT, putSucceeds())
        val upload = engine.submit(engine.machine(persists = true), persisted = true, context = context)
        context.close() shouldBe true

        // When: it completes, and no result() takes its result
        advanceUntilIdle()

        // Then: its terminal record stays undelivered, never deleted, and its entry stays for listTransfers (D35)
        val id = upload.id.value
        engine.store.writes shouldBe listOf("upsert $id 1 in_progress", "upsert $id 2 completed")
        engine.coordinator.snapshot().transfers shouldBe listOf(upload.id)

        // And: it gave its user back at its delivery, the last, so the root copy closed once before any result()
        context.userCount shouldBe 0
        verify(exactly = 1) { root.close() }
    }

    @Test
    fun `a persisted transfer that ends before it is listable gives its user back at its delivery`() =
        engineTest { engine ->
            // Given: a persisted upload of an identity path whose provider throws, so it fails before its first write,
            // of a client whose root copy a mock counts the closes of, closing on this engine's lane
            val root = mockk<S3Client>(relaxed = true)
            val context = countedContext(root, engine.dispatcher, IdentityIdProvider { throw IOException("offline") })
            val unresolved = engine.submit(
                TestTransferMachine(engine.log, persists = true, resolves = S3Path.fromIdentityId { "private/$it/a" }),
                persisted = true,
                context = context
            )
            advanceUntilIdle()

            // Then: delivered with no record, so never listable, it holds no user and is let go, though its result
            // isn't taken: its handle keeps the result, as Swift's closeRecord forgets such a transfer
            context.userCount shouldBe 0
            engine.coordinator.snapshot().transfers.shouldBeEmpty()

            // When: its client is closed
            context.close() shouldBe true
            advanceUntilIdle()

            // Then: no user holds the context, so its root copy closed at the close, before any result()
            verify(exactly = 1) { root.close() }

            // When: its result is taken
            unresolved.operation.result().shouldBeFailure()
            advanceUntilIdle()

            // Then: nothing written, and the root copy closed only the once
            engine.coordinator.snapshot().transfers.shouldBeEmpty()
            engine.store.log shouldBe listOf("open", "load")
            context.userCount shouldBe 0
            verify(exactly = 1) { root.close() }
        }

    @Test
    fun `an abort holds a user of its own, so a closed client's SDK clients close only once it has ended`() =
        engineTest { engine ->
            // Given: a closed client's transfer, not persisted, that at its start aborts a multipart upload and
            // finishes, its abort held, and the client's root copy counted, closing on this engine's lane
            val root = mockk<S3Client>(relaxed = true)
            val context = countedContext(root, engine.dispatcher)
            val gate = CompletableDeferred<Unit>()
            engine.transport.script(ABORT, waitsFor(gate, returning(Unit)))
            val machine = cancelledWithAbort("upload-1")
            val upload = engine.submit(machine, machine.id, context = context)
            context.close() shouldBe true

            // When: the transfer starts, launches its abort, finishes and is forgotten while the abort is held
            advanceUntilIdle()

            // Then: its entry and its user are gone, but the abort's run holds one of its own, and its try one more,
            // so nothing is closed
            upload.handle.state shouldBe CANCELLED
            engine.coordinator.snapshot().transfers.shouldBeEmpty()
            context.userCount shouldBe 2
            verify(exactly = 0) { root.close() }

            // When: the abort ends
            gate.complete(Unit)
            advanceUntilIdle()

            // Then: its run's and its try's users, the last, went back, so the root copy closed once
            engine.transport.calls.map { it.operation } shouldBe listOf(ABORT)
            engine.coordinator.snapshot().abortsInFlight.shouldBeEmpty()
            context.userCount shouldBe 0
            verify(exactly = 1) { root.close() }
        }

    @Test
    fun `a multipart abort in flight keeps the SDK clients after close, though its transfer's result isn't taken`() =
        engineTest { engine ->
            // Given: a closed client's persisted transfer that saves its record with its upload ID, then at its start
            // aborts that upload and finishes, its abort held, and the client's root copy counted, closing on this
            // engine's lane
            val root = mockk<S3Client>(relaxed = true)
            val context = countedContext(root, engine.dispatcher)
            val gate = CompletableDeferred<Unit>()
            engine.transport.script(ABORT, waitsFor(gate, returning(Unit)))
            val machine = cancelledWithOwnAbort("upload-1")
            val upload = engine.submit(machine, machine.id, persisted = true, context = context)
            context.close() shouldBe true

            // When: it is delivered, its result never taken, while the abort is held
            advanceUntilIdle()

            // Then: the entry, kept for its result and its record's abort, gave its user back at its delivery, and
            // holds no context; the abort's run and its try hold theirs
            upload.handle.state shouldBe CANCELLED
            engine.coordinator.snapshot().run {
                transfers shouldBe listOf(upload.id)
                transferContexts[upload.id] shouldBe null
            }
            context.userCount shouldBe 2
            verify(exactly = 0) { root.close() }

            // When: the abort ends
            gate.complete(Unit)
            advanceUntilIdle()

            // Then: the root copy closed once, with the result still untaken, its record rid of the upload ID
            engine.coordinator.snapshot().transfers shouldBe listOf(upload.id)
            engine.store.stored.single().record.uploadId shouldBe null
            context.userCount shouldBe 0
            verify(exactly = 1) { root.close() }
        }

    @Test
    fun `an abort waiting for the closed gate holds its user, so the SDK clients close once it is sent and ends`() =
        engineTest(gate = { hidden }) { engine ->
            // Given: a closed gate, and a closed client's transfer that at its start aborts a multipart upload and
            // finishes, with the client's root copy counted, closing on this engine's lane
            val root = mockk<S3Client>(relaxed = true)
            val context = countedContext(root, engine.dispatcher)
            engine.transport.script(ABORT, returning(Unit))
            val machine = cancelledWithAbort("upload-1")
            val upload = engine.submit(machine, machine.id, context = context)
            context.close() shouldBe true

            // When: the transfer finishes and is forgotten while its abort waits for the gate
            advanceUntilIdle()

            // Then: nothing was sent, and the waiting abort's run holds a user, so nothing is closed
            upload.handle.state shouldBe CANCELLED
            engine.transport.calls.shouldBeEmpty()
            engine.coordinator.snapshot().parkedAborts shouldBe 1
            context.userCount shouldBe 1
            verify(exactly = 0) { root.close() }

            // When: the process becomes visible, so the gate opens
            engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
            advanceUntilIdle()

            // Then: the abort was sent with its client's SDK clients open, and its run's and its try's users, the last,
            // then went back
            engine.transport.calls.map { it.operation } shouldBe listOf(ABORT)
            context.userCount shouldBe 0
            verify(exactly = 1) { root.close() }
        }

    @Test
    fun `an abort sent again keeps its run's user through its backoff, and each try holds one more`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a closed client's transfer, not persisted, that at its start aborts a multipart upload and
            // finishes; S3 answers the abort with 500 InternalError, then takes it, the users counted as each try is
            // sent; the client's root copy counted, closing on this engine's lane
            val root = mockk<S3Client>(relaxed = true)
            val context = countedContext(root, engine.dispatcher)
            val users = mutableListOf<Long>()
            engine.transport.script(
                ABORT,
                {
                    users += context.userCount
                    throw s3Failure(500, "InternalError")
                },
                { users += context.userCount }
            )
            val machine = cancelledWithAbort("upload-1")
            val upload = engine.submit(machine, machine.id, context = context)
            context.close() shouldBe true

            // When: the transfer finishes and is forgotten, and the abort's first try fails
            runCurrent()

            // Then: the abort waits out its backoff with no try in flight, its run holding the one user left, so
            // nothing is closed
            upload.handle.state shouldBe CANCELLED
            engine.coordinator.snapshot().run {
                transfers.shouldBeEmpty()
                abortsInFlight shouldBe setOf("upload-1")
                effects shouldBe 0
            }
            context.userCount shouldBe 1
            verify(exactly = 0) { root.close() }

            // When: the backoff ends, at 0.25 s with a jitter of one half, and S3 takes the second try
            advanceTimeBy(250)
            runCurrent()

            // Then: each try went with the run's user and one of its own; once the second cleared the upload, both
            // went back, the last, so the root copy closed once
            users shouldBe listOf(2L, 2L)
            engine.transport.calls.map { it.operation } shouldBe listOf(ABORT, ABORT)
            engine.coordinator.snapshot().abortsInFlight.shouldBeEmpty()
            context.userCount shouldBe 0
            verify(exactly = 1) { root.close() }
        }

    @Test
    fun `a staging in flight holds no user beyond its transfer's, whose delivery closes the SDK clients`(): TestResult {
        // Given: staging that writes its file only once the test lets it, deaf to a cancel meanwhile
        val gate = CompletableDeferred<Unit>()
        val staging: suspend (EffectRequest) -> EffectOutcome = { request ->
            if (request is EffectRequest.Stage) withContext(NonCancellable) { gate.await() }
            withContext(NonCancellable) { perform(request) }
        }
        return engineTest(runEffect = staging, directory = folder.root) { engine ->
            // Given: a closed client's persisted transfer that stages its bytes at its start and ends cancelled at a
            // cancel, its root copy counted, closing on this engine's lane
            val root = mockk<S3Client>(relaxed = true)
            val context = countedContext(root, engine.dispatcher)
            val machine = ScriptedMachine(stages = true) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(TransferAction.Stage(StagingSource.Bytes(ByteArray(4))))
                    TransferEvent.Command(TransferCommand.CANCEL) ->
                        listOf(TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled)))
                    else -> emptyList()
                }
            }
            val upload = engine.submit(machine, machine.id, persisted = true, context = context)
            runCurrent()
            try {
                context.close() shouldBe true

                // Then: its staging runs, once the store's load let it start, with no user of its own, as Swift's
                // stageData carries no context: the transfer's is the only one
                engine.coordinator.snapshot().effects shouldBe 1
                context.userCount shouldBe 1

                // When: it is cancelled, so delivered, while its staging runs on
                upload.operation.cancel()
                runCurrent()

                // Then: the transfer gave back the last user at its delivery, so the root copy closed once, while the
                // staging, which uses no SDK client, runs on
                upload.handle.state shouldBe CANCELLED
                engine.coordinator.snapshot().effects shouldBe 1
                context.userCount shouldBe 0
                verify(exactly = 1) { root.close() }
            } finally {
                // When: the staging ends, having written its file; ended either way, so a failure isn't hidden by a
                // teardown waiting on it
                gate.complete(Unit)
            }
            advanceUntilIdle()

            // Then: the file, which no machine took, was deleted, the staging's effect is gone, and the root copy
            // closed only the once
            machine.events.filterIsInstance<TransferEvent.Staged>().shouldBeEmpty()
            engine.stagedFiles().shouldBeEmpty()
            engine.coordinator.snapshot().effects shouldBe 0
            context.userCount shouldBe 0
            verify(exactly = 1) { root.close() }
        }
    }

    @Test
    fun `an attempt withdrawn unsent holds a user of its own until its result is applied`() =
        engineTest(gate = { hidden }) { engine ->
            // Given: a closed gate, and a closed client's transfer whose CreateMultipartUpload waits for it, which ends
            // cancelled once it hears of the Create's end, noting the users then; the client's root copy counted,
            // closing on this engine's lane
            val root = mockk<S3Client>(relaxed = true)
            val context = countedContext(root, engine.dispatcher)
            val id = TransferId.random()
            val tag = AttemptTag(id, 0, 1)
            val create = AttemptRequest.Create(CreateRequest(target, "text/plain", emptyMap(), null))
            val heard = mutableListOf<Long>()
            val machine = ScriptedMachine(id) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(TransferAction.StartAttempt(tag, create))
                    is TransferEvent.AttemptEnded -> {
                        heard += context.userCount
                        listOf(TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled)))
                    }
                    else -> emptyList()
                }
            }
            val upload = engine.submit(machine, id, context = context)
            runCurrent()
            context.close() shouldBe true
            engine.coordinator.snapshot().parked[id] shouldBe listOf(tag)

            // When: it is cancelled, which withdraws the Create, unsent
            upload.operation.cancel()
            advanceUntilIdle()

            // Then: the Create ended interrupted, sent to no one, holding a user of its own beside its transfer's as
            // its result was applied; delivered, the transfer gave its user back, and the Create's own, the last, then
            // went back, so the root copy closed once
            machine.events.filterIsInstance<TransferEvent.AttemptEnded>().single().outcome shouldBe
                AttemptOutcome.Interrupted
            heard shouldBe listOf(2L)
            engine.transport.calls.shouldBeEmpty()
            upload.handle.state shouldBe CANCELLED
            context.userCount shouldBe 0
            verify(exactly = 1) { root.close() }
        }

    @Test
    fun `an attempt a block cut short holds its user until its effect ends, and its restart holds one of its own`() =
        engineTest { engine ->
            // Given: a closed client's upload whose first PutObject no cancel reaches for 10 s, then fails as a socket
            // timeout, and whose second succeeds, the users counted as each is sent; the client's root copy counted,
            // closing on this engine's lane
            val root = mockk<S3Client>(relaxed = true)
            val context = countedContext(root, engine.dispatcher)
            val users = mutableListOf<Long>()
            engine.transport.script(
                PUT,
                {
                    users += context.userCount
                    withContext(NonCancellable) { delay(10_000) }
                    throw socketTimeout()
                },
                {
                    users += context.userCount
                    PutOutcome("\"etag\"", null)
                }
            )
            val upload = engine.submit(engine.machine(retries = true), context = context)
            runCurrent()
            context.close() shouldBe true

            // When: the network is blocked for 2 s, which cuts the attempt short, and the block then ends
            engine.coordinator.network(usable.copy(blocked = true, epoch = 1))
            advanceTimeBy(2_000)
            runCurrent()
            val shownAtTheCut = upload.handle.state
            engine.coordinator.network(usable.copy(epoch = 1))
            runCurrent()

            // Then: the cut attempt's effect still runs, holding its user beside its transfer's, so nothing is closed
            shownAtTheCut shouldBe WAITING
            context.userCount shouldBe 2
            verify(exactly = 0) { root.close() }

            // When: its effect ends, and the upload starts its request again
            advanceUntilIdle()

            // Then: the restart went with a user of its own, and completed the upload; delivered, it gave its user
            // back, and the restart its own, the last, so the root copy closed once
            users shouldBe listOf(2L, 2L)
            upload.operation.result().shouldBeSuccess()
            context.userCount shouldBe 0
            verify(exactly = 1) { root.close() }
        }

    @Test
    fun `a stop its transfer took as ended keeps its user until its effect ends`() = engineTest { engine ->
        // Given: a closed client's transfer whose HeadObject goes on past its stop, as a request deaf to a cancel
        // does, and that takes the stop as ended at a resume, as a multipart upload takes a stopped part at its 30 s;
        // the client's root copy counted, closing on this engine's lane
        val root = mockk<S3Client>(relaxed = true)
        val context = countedContext(root, engine.dispatcher)
        val gate = CompletableDeferred<Unit>()
        engine.transport.script(HEAD, {
            withContext(NonCancellable) { gate.await() }
            HeadOutcome(size = 4, eTag = "\"etag\"", lastModifiedMs = null, versionId = null)
        })
        val id = TransferId.random()
        val tag = AttemptTag(id, 0, 1)
        var awaited = true
        val machine = ScriptedMachine(id, awaits = { awaited }) { event ->
            when (event) {
                TransferEvent.Start -> listOf(
                    TransferAction.StartAttempt(tag, AttemptRequest.Head(HeadRequest(target)))
                )
                TransferEvent.Command(TransferCommand.PAUSE) -> listOf(TransferAction.StopAttempt(tag))
                TransferEvent.Command(TransferCommand.RESUME) -> {
                    awaited = false
                    emptyList()
                }
                TransferEvent.Command(TransferCommand.CANCEL) ->
                    listOf(TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled)))
                else -> emptyList()
            }
        }
        val upload = engine.submit(machine, id, context = context)
        runCurrent()
        try {
            context.close() shouldBe true

            // When: it stops its HeadObject, then takes the stop as ended
            engine.coordinator.control.send(id, TransferCommand.PAUSE)
            runCurrent()
            engine.coordinator.control.send(id, TransferCommand.RESUME)
            runCurrent()

            // Then: the coordinator forgot the attempt, but its effect runs on, holding its user beside the transfer's
            engine.coordinator.snapshot().run {
                attempts[id] shouldBe emptySet()
                effects shouldBe 1
            }
            context.userCount shouldBe 2

            // When: the transfer is cancelled, so delivered and forgotten
            upload.operation.cancel()
            runCurrent()

            // Then: the HeadObject's effect holds the last user, so nothing is closed
            upload.handle.state shouldBe CANCELLED
            engine.coordinator.snapshot().transfers.shouldBeEmpty()
            context.userCount shouldBe 1
            verify(exactly = 0) { root.close() }
        } finally {
            // When: the HeadObject ends; ended either way, so a failure isn't hidden by a teardown waiting on it
            gate.complete(Unit)
        }
        advanceUntilIdle()

        // Then: its result reached no machine, and its user, the last, went back, so the root copy closed once
        machine.events.filterIsInstance<TransferEvent.AttemptEnded>().shouldBeEmpty()
        context.userCount shouldBe 0
        verify(exactly = 1) { root.close() }
    }

    @Test
    fun `a persisted submit that WorkManager can't be had for gives its user back`() =
        engineTest(holds = true) { engine ->
            // Given: a WorkManager the app hasn't initialised, and a client's context whose root copy is counted,
            // closing on this engine's lane
            checkNotNull(engine.holds).unavailable = IllegalStateException("WorkManager is not initialized properly.")
            val root = mockk<S3Client>(relaxed = true)
            val context = countedContext(root, engine.dispatcher)

            // When: a persisted transfer is submitted, and its client closed while it waits for WorkManager's answer
            val saved = engine.submit(
                engine.machine(persists = true, startsAttempt = false),
                persisted = true,
                context = context
            )
            context.userCount shouldBe 1
            context.close() shouldBe true
            advanceUntilIdle()

            // Then: it failed before its machine started, giving its user back, the last, so the root copy closed once
            saved.operation.result().shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ConfigurationException>()
            engine.log.lines(saved.id).shouldBeEmpty()
            context.userCount shouldBe 0
            verify(exactly = 1) { root.close() }
        }

    @Test
    fun `a closed client's saved transfer keeps its scope's hold run until it ends, then closes its clients`() =
        engineTest(holds = true) { engine ->
            // Given: a closed client's persisted transfer that waits, runnable, its scope's hold run attached, and the
            // client's root copy counted, closing on this engine's lane
            val root = mockk<S3Client>(relaxed = true)
            val context = countedContext(root, engine.dispatcher)
            val saved = engine.submit(
                engine.machine(persists = true, startsAttempt = false),
                persisted = true,
                context = context
            )
            runCurrent()
            val run = checkNotNull(engine.holds).start()
            runCurrent()
            context.close() shouldBe true

            // When: 10 s pass
            advanceTimeBy(10_000)
            runCurrent()

            // Then: the run is still held for it, and it holds its client's SDK clients open
            engine.coordinator.snapshot().hold.runs.map { it.id } shouldBe listOf(run)
            context.userCount shouldBe 1
            verify(exactly = 0) { root.close() }

            // When: it is cancelled
            saved.operation.cancel()
            runCurrent()

            // Then: delivered, it gave its user back, the last, so the root copy closed once
            context.userCount shouldBe 0
            verify(exactly = 1) { root.close() }

            // When: 5 s pass with nothing runnable
            advanceTimeBy(5_000)
            runCurrent()

            // Then: the run was let go
            engine.coordinator.snapshot().hold.runs.shouldBeEmpty()
        }

    @Test
    fun `a hold run that attaches once the scope's only client is closed offers its context to no rebuilt transfer`() =
        engineTest(holds = true) { engine ->
            // Given: the scope's coordinator, and its one registered client's context, closed
            val coordinator = engine.coordinator
            val closed = testContext()
            engine.runtime.registry.register(closed, setOf(photos))
            closed.close() shouldBe true

            // When: the scope's hold work, which an earlier process left enqueued, runs and attaches, which loads the
            // store
            val holds = checkNotNull(engine.holds)
            holds.work.enqueue(photos, ExistingWorkPolicy.REPLACE, expedited = false)
            val run = holds.start()
            runCurrent()

            // Then: attached, it loaded the store and offers no context, the closed one still registered
            coordinator.snapshot().run {
                hold.runs.map { it.id } shouldBe listOf(run)
                contexts.shouldBeEmpty()
                boundContexts.shouldBeEmpty()
            }
            engine.store.log shouldBe listOf("open", "load")
            engine.runtime.registry.contexts(photos) shouldContain closed

            // When: 5 s pass with nothing runnable
            advanceTimeBy(5_000)
            runCurrent()

            // Then: the run was let go
            coordinator.snapshot().hold.runs.shouldBeEmpty()
        }

    @Test
    fun `a rebuilt transfer's submit binds its context, so a collected client's fails closed`() = engineTest { engine ->
        // Given: a context whose client the GC collected, and an open one
        val collected = ServiceContext(
            settings = ClientSettings.validate(testConfiguration, AmplifyS3ClientOptions.defaults()),
            identityIdProvider = null,
            clients = SdkClientCache(mockk(), testConfiguration.region),
            client = WeakReference<AmplifyS3Client>(null)
        )
        val open = testContext()

        // When: a transfer rebuilt from its record is submitted with each
        val refused = resubmit(engine, collected)
        val bound = resubmit(engine, open)

        // Then: the collected client's was refused closed, taking no user, its machine never told; the open one's
        // took a user at its submit
        refused.handle.state shouldBe FAILED
        refused.operation.result().shouldBeFailure().error.message shouldBe CLOSED
        collected.userCount shouldBe 0
        open.userCount shouldBe 1

        // When: the bound one starts, and is cancelled
        advanceUntilIdle()
        bound.operation.cancel()
        advanceUntilIdle()

        // Then: it was given Bound, not Start, and gave its user back at its delivery
        engine.log.lines(bound.id) shouldBe listOf("other Bound", "cancel")
        bound.handle.state shouldBe CANCELLED
        open.userCount shouldBe 0
        engine.log.lines(refused.id).shouldBeEmpty()
    }

    @Test
    fun `close marks the context closed, and it stays registered, offered to no rebuilt transfer and bound to none`() =
        engineTest { engine ->
            // Given: two contexts registered for the scope while its coordinator runs
            val coordinator = engine.coordinator
            val closing = testContext()
            val open = testContext()
            engine.runtime.registry.register(closing, setOf(photos))
            engine.runtime.registry.register(open, setOf(photos))
            coordinator.snapshot().contexts shouldBe listOf(closing, open)

            // When: the first is closed, and a context closed before it registers is registered
            closing.close()
            val late = testContext().apply { close() }
            engine.runtime.registry.register(late, setOf(photos))

            // Then: both closed ones stay registered, but only the open one is offered or bound; the bind dropped the
            // closed one and never kept the late one
            engine.runtime.registry.contexts(photos) shouldBe listOf(closing, open, late)
            val snapshot = coordinator.snapshot()
            snapshot.contexts shouldBe listOf(open)
            snapshot.boundContexts shouldBe listOf(open)
        }

    @Test
    fun `in 2,000 seeded runs, transfers, calls and binds around a close are each admitted or fail closed`() =
        runTest(timeout = 50.seconds) {
            // Given: one engine whose uploads and aborts use their context's SDK client before and after a seeded
            // jitter, as the SDK transport will (§7 rule 5)
            val jitter = Jitter()
            val engine = EngineHarness(testScheduler, transports = { context -> JitteredTransport(context, jitter) })
            val appContext = mockk<Context>()
            var admitted = 0
            var refused = 0

            repeat(RUNS) { seed ->
                // Given: a new client whose root copy counts its closes, closing on the engine's lane
                val random = Random(seed)
                jitter.random = Random(random.nextInt())
                val root = CountingRoot()
                val context = countedContext(root, engine.dispatcher)
                val core =
                    ClientCore(appContext, context, ClientLifecycle(context), ClientDependencies(), engine.runtime)
                // Whether the client was open as each started, and whether it was admitted.
                val decided = mutableListOf<Pair<Boolean, Boolean>>()

                // When: at seeded virtual times, the client is closed, and it starts six uploads whose starts use its
                // SDK client, half persisted and taken later; a transfer that aborts an upload as it is cancelled;
                // three calls; and three binds as rebuilt transfers make
                repeat(UPLOADS) { index ->
                    val at = random.nextLong(JITTER_MS)
                    val takenAfter = random.nextLong(JITTER_MS)
                    launch {
                        delay(at)
                        val open = !context.isClosed
                        val upload = core.transfer {
                            jitter.use(context, "a transfer's start")
                            val machine = TestTransferMachine(engine.log, persists = index % 2 == 0)
                            engine.submit(machine, persisted = index % 2 == 0, context = context).operation
                        }
                        delay(takenAfter)
                        decided += open to jitter.decide(upload.result(), "an upload") { it is Result.Success }
                    }
                }
                val abortAt = random.nextLong(JITTER_MS)
                launch {
                    delay(abortAt)
                    val open = !context.isClosed
                    val machine = cancelledWithAbort("upload-$seed")
                    val result = engine.submit(machine, machine.id, context = context).operation.result()
                    decided += open to jitter.decide(result, "an aborting transfer") {
                        (it as? Result.Failure)?.error is AmplifyS3CancelledException
                    }
                }
                repeat(CALLS) {
                    val at = random.nextLong(JITTER_MS)
                    launch {
                        delay(at)
                        val open = !context.isClosed
                        val result = core.request {
                            jitter.use(context, "a call")
                            jitter.pause()
                            jitter.use(context, "a call")
                        }
                        decided += open to jitter.decide(result, "a call") { it is Result.Success }
                    }
                }
                repeat(BINDS) {
                    val at = random.nextLong(JITTER_MS)
                    launch {
                        delay(at)
                        val open = !context.isClosed
                        val took = context.acquireForBind()
                        if (took) {
                            jitter.use(context, "a bind")
                            jitter.pause()
                            jitter.use(context, "a bind")
                            context.release()
                        }
                        decided += open to took
                    }
                }
                val closeAt = random.nextLong(JITTER_MS)
                launch {
                    delay(closeAt)
                    core.lifecycle.close()
                }
                advanceUntilIdle()

                // Then: each was admitted if the client was open as it started, else refused closed; none met the SDK
                // clients closed; they closed once, after the last user went
                withClue("run $seed") {
                    decided.size shouldBe UPLOADS + 1 + CALLS + BINDS
                    decided.forEach { (open, took) -> took shouldBe open }
                    jitter.violations.shouldBeEmpty()
                    context.userCount shouldBe 0
                    root.closes.get() shouldBe 1
                }
                admitted += decided.count { it.second }
                refused += decided.count { !it.second }
            }

            // And: both outcomes occurred, the coordinator holds no transfer, and every machine call ran on its pump
            admitted shouldBeGreaterThan 0
            refused shouldBeGreaterThan 0
            engine.coordinator.snapshot().transfers.shouldBeEmpty()
            engine.runtime.shutdownForTests()
            engine.log.offPumpCount shouldBe 0
        }

    // A transfer that, at its start, aborts [uploadId], as a cancel does to a Create that came back late, and is
    // cancelled.
    private fun cancelledWithAbort(uploadId: String) = ScriptedMachine { event ->
        if (event == TransferEvent.Start) {
            listOf(
                TransferAction.AbortUpload(AbortRequest(target, uploadId)),
                TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled))
            )
        } else {
            emptyList()
        }
    }

    // A persisted transfer that saves its record with [uploadId], then at its start aborts that upload, its record
    // waiting for the abort (T4), and finishes cancelled.
    private fun cancelledWithOwnAbort(uploadId: String): ScriptedMachine {
        val id = TransferId.random()
        return ScriptedMachine(id) { event ->
            if (event != TransferEvent.Start) return@ScriptedMachine emptyList()
            listOf(
                TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS, uploadId), WriteReason.UPLOAD_ID),
                TransferAction.AbortUpload(AbortRequest(target, uploadId)),
                TransferAction.Persist(uploadRecord(id, TransferStatus.CANCELLED, uploadId), WriteReason.TERMINAL),
                TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled))
            )
        }
    }

    // Submits a test upload rebuilt from its in-progress record, bound to [context] at its submit, as the reattach
    // PR's bind will bind one: a handle and an operation of its own.
    private fun resubmit(engine: EngineHarness, context: ServiceContext): Submitted {
        val machine = TestTransferMachine(engine.log, persists = true, startsAttempt = false)
        val coordinator = engine.coordinator
        val handle =
            TransferHandle<S3UploadResult>(machine.id, EngineHarness.WAITING, coordinator.control, engine.delivery)
        val operation = S3Operation(handle)
        val record = uploadRecord(machine.id, TransferStatus.IN_PROGRESS).copy(revision = 2, createdAtMs = EPOCH_MS)
        coordinator.submit(
            TransferRequest(
                machine.id,
                TransferKind.UPLOAD_FILE,
                machine,
                HandleRef.upload(handle),
                operation,
                context,
                rebuilt = record
            )
        )
        return Submitted(machine.id, handle, operation)
    }

    // The jitter of the run under way and what its users found wrong; the test's one thread alone uses it.
    private class Jitter {
        var random = Random(0)
        val violations = mutableListOf<String>()

        suspend fun pause() = delay(random.nextLong(JITTER_MS))

        // A use of [context]'s SDK clients by a holder of one of its users: one is handed out, and it isn't closed.
        fun use(context: ServiceContext, by: String) {
            val client = try {
                context.clients.client(testConfiguration.region, accelerate = false)
            } catch (e: AmplifyS3ConfigurationException) {
                violations += "$by found the SDK clients closed."
                return
            }
            if ((client as CountingRoot).closes.get() > 0) violations += "$by used a closed SDK client."
        }

        // False for [result] refused with the closed error, else true; one that isn't [admitted] either is a violation.
        fun decide(
            result: Result<*, AmplifyS3Exception>,
            by: String,
            admitted: (Result<*, AmplifyS3Exception>) -> Boolean
        ): Boolean {
            val refused = result is Result.Failure && result.error.message == CLOSED
            if (!refused && !admitted(result)) violations += "$by ended neither admitted nor refused closed."
            return !refused
        }
    }

    // A transport whose PutObject and abort use their context's SDK client before and after a jitter, then succeed.
    private class JitteredTransport(private val context: ServiceContext, private val jitter: Jitter) :
        TransferTransport by FakeTransport() {
        override suspend fun putObject(request: PutRequest, body: UploadBody, counter: ProgressCounter): PutOutcome {
            jitter.use(context, "an upload's request")
            jitter.pause()
            jitter.use(context, "an upload's request")
            return PutOutcome("\"etag\"", null)
        }

        override suspend fun abortMultipartUpload(request: AbortRequest) {
            jitter.use(context, "an abort")
            jitter.pause()
            jitter.use(context, "an abort")
        }
    }

    // A root copy that counts its closes, over one shared mock, since a mock is slow to make and each run makes one.
    private class CountingRoot(delegate: S3Client = shared) : S3Client by delegate {
        val closes = AtomicInteger()

        override fun close() {
            closes.incrementAndGet()
        }

        private companion object {
            val shared: S3Client = mockk(relaxed = true)
        }
    }

    // A context with the test configuration and [identityIdProvider] whose root copy is [root], closing on [lane].
    private fun countedContext(
        root: S3Client,
        lane: CoroutineDispatcher,
        identityIdProvider: IdentityIdProvider? = null
    ) = ServiceContext(
        settings = ClientSettings.validate(testConfiguration, AmplifyS3ClientOptions.defaults()),
        identityIdProvider = identityIdProvider,
        clients = SdkClientCache(root, testConfiguration.region),
        closeOn = lane,
        logger = RecordingLogger()
    )

    private companion object {
        const val RUNS = 2_000
        const val UPLOADS = 6
        const val CALLS = 3
        const val BINDS = 3

        // The widest wait before a start, a request's or a call's second use, or a result's take, in virtual ms.
        const val JITTER_MS = 1_000L
        const val CLOSED = "This AmplifyS3Client is closed."
    }
}
