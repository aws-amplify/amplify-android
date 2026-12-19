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

import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3ConfigurationException
import com.amplifyframework.storage.s3.client.AmplifyS3Exception
import com.amplifyframework.storage.s3.client.AmplifyS3TransferException
import com.amplifyframework.storage.s3.client.AmplifyS3UnknownException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3Transfer
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.FAILED
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferDelivery
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.ServiceContext
import com.amplifyframework.storage.s3.client.internal.errors.RedactedCause
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.support.CountingMonitors
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.Submitted
import com.amplifyframework.storage.s3.client.support.aborted
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.uploadRecord
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * The coordinator's side of listTransfers (D35, D37, §5.17): the 1,000 results it keeps and the ones past them a
 * result() call can still take, a call's offers or an abort in flight still holds, what a kept one holds, one whose
 * terminal record is still being saved, the two phases of a hand-out against a cancelled caller, a result() call and a
 * second call, an owed abort and a failed one, settled by closeRecord, a stopped coordinator, a bug in a listing or in
 * a call's input, and the bind and the monitors' start. The client's side is ListTransfersTest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferListingTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private val target = ObjectTarget(photos, "public/test.txt", accelerate = false)

    // A persisted transfer's machine that saves its record, then completes, at its start, sending nothing.
    private fun finishing(id: TransferId) = ScriptedMachine(id) { event ->
        if (event != TransferEvent.Start) return@ScriptedMachine emptyList()
        listOf(
            TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
            TransferAction.Persist(uploadRecord(id, TransferStatus.COMPLETED), WriteReason.TERMINAL),
            TransferAction.Finish(Result.Success(TransferValue.Upload(S3UploadResult(S3Item("public/test.txt")))))
        )
    }

    // A persisted transfer that completes at once, its result untaken, as one whose operation nobody awaits.
    private fun EngineHarness.finished(): Submitted {
        val id = TransferId.random()
        return submit(finishing(id), id, persisted = true)
    }

    // A persisted multipart upload's machine that saves its record with its upload ID, then at its start fails and asks
    // for that upload's abort, its record waiting for the abort (T4); it sends nothing else.
    private fun failingWithItsAbort(id: TransferId) = ScriptedMachine(id) { event ->
        if (event != TransferEvent.Start) return@ScriptedMachine emptyList()
        listOf(
            TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
            TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS, UPLOAD_ID), WriteReason.UPLOAD_ID),
            TransferAction.AbortUpload(AbortRequest(target, UPLOAD_ID)),
            TransferAction.Persist(uploadRecord(id, TransferStatus.FAILED, UPLOAD_ID), WriteReason.TERMINAL),
            TransferAction.Finish(Result.Failure(AmplifyS3TransferException("It failed.", "Retry.")))
        )
    }

    // A persisted transfer that completes once the app has let go of its operation, and the coordinator has heard so,
    // its terminal record held unsaved until then, so no result() call can take its result: Swift's test releases the
    // operation so too.
    private suspend fun TestScope.finishedOnceReleased(engine: EngineHarness): Submitted {
        val id = TransferId.random()
        return endedOnceReleased(engine, id, finishing(id), terminal = "upsert ${id.value} 2 completed")
    }

    // Submits [machine]'s persisted transfer [id], whose terminal record, written as [terminal], is held unsaved until
    // the coordinator has heard that the app let go of its operation, so it ends with no operation.
    private suspend fun TestScope.endedOnceReleased(
        engine: EngineHarness,
        id: TransferId,
        machine: ScriptedMachine,
        terminal: String
    ): Submitted {
        val saved = CompletableDeferred<Unit>()
        engine.store.holding = { line -> saved.takeIf { line == terminal } }
        val submitted = engine.submit(machine, id, persisted = true)
        advanceUntilIdle()
        engine.release(id)
        // An input, so the pump polls the release before the transfer completes.
        engine.coordinator.snapshot()
        engine.store.holding = { null }
        saved.complete(Unit)
        advanceUntilIdle()
        return submitted
    }

    private suspend fun EngineHarness.list(): Result<List<S3Transfer>, AmplifyS3Exception> =
        coordinator.listTransfers(context)

    private fun Result<List<S3Transfer>, AmplifyS3Exception>.ids(): List<String> =
        shouldBeSuccess().data.map { it.transferId }

    // The debug note of a result past the cap, left in the store alone.
    private fun storeOnly(transfer: Submitted) =
        "keeps transfer ${transfer.id.value}'s result in its store only: it holds 1000 that no call has taken."

    // A caller's lane the test holds, as a busy main thread: what is dispatched to it runs only at drain().
    private class HeldLane : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(queue) { queue.addLast(block) }
        }

        fun drain() {
            while (true) {
                val next = synchronized(queue) { queue.removeFirstOrNull() } ?: return
                next.run()
            }
        }
    }

    @Test
    fun `at most 1,000 finished results are kept for a list, and a newer one's record waits in the store alone`() =
        engineTest(timeout = 60.seconds) { engine ->
            // Given: 1,000 persisted transfers that completed with no result() call, then one more, which completed
            // once the app let go of its operation
            val kept = (1..TransferCoordinator.UNDELIVERED_LIMIT).map { engine.finished() }
            advanceUntilIdle()
            val newer = finishedOnceReleased(engine)

            // When: the transfers are listed
            val listed = engine.list().ids()
            advanceUntilIdle()

            // Then: the 1,000 are listed, oldest first, and their records deleted; the newer one isn't listed, and its
            // completed record is kept, undelivered, for a later process, as Swift's keepUndelivered leaves it
            listed shouldBe kept.map { it.id.value }
            engine.store.stored.map { it.record.id } shouldBe listOf(newer.id)
            engine.store.stored.single().record.run {
                status shouldBe TransferStatus.COMPLETED
                delivered.shouldBeFalse()
            }
            engine.store.writes.count { it.startsWith("delete") } shouldBe TransferCoordinator.UNDELIVERED_LIMIT
            engine.coordinator.snapshot().run {
                transfers.shouldBeEmpty()
                untakenResults.shouldBeEmpty()
            }
            engine.logger.messages.count { (_, message) -> message.endsWith(storeOnly(newer)) } shouldBe 1

            // And: with room again, a transfer finishing now is kept for the next call
            val later = engine.finished()
            advanceUntilIdle()
            engine.list().ids() shouldBe listOf(later.id.value)
        }

    @Test
    fun `past the 1,000, a result the app holds stays until its own result() settles it, or its operation goes`() =
        engineTest(timeout = 60.seconds) { engine ->
            // Given: 1,000 persisted transfers that completed with no result() call
            val kept = (1..TransferCoordinator.UNDELIVERED_LIMIT).map { engine.finished() }
            advanceUntilIdle()

            // When: two more complete while the app holds their operations, as one whose result() it awaits (G8)
            val awaited = engine.finished()
            val dropped = engine.finished()
            advanceUntilIdle()

            // Then: both are kept past the 1,000, since a result() call can still take each
            engine.coordinator.snapshot().untakenResults shouldBe kept.map { it.id } + awaited.id + dropped.id

            // When: the first one's result() returns its result
            awaited.operation.result().shouldBeSuccess()
            advanceUntilIdle()

            // Then: its record was deleted, not left undelivered for a later launch to hand out again (D35)
            engine.store.writes.count { it == "delete ${awaited.id.value}" } shouldBe 1
            engine.store.stored.none { it.record.id == awaited.id }.shouldBeTrue()

            // When: the app lets go of the second one's operation, then of the oldest one's, which the GC collects
            engine.release(dropped.id)
            engine.release(kept.first().id)
            engine.coordinator.quiesce()
            advanceUntilIdle()

            // Then: no result() call can take the second one now, so it waits in the store alone, undelivered, as at
            // the cap; the oldest, one of the 1,000, stays kept, and the next call lists the 1,000
            engine.coordinator.snapshot().run {
                transfers shouldBe kept.map { it.id }
                untakenResults shouldBe kept.map { it.id }
            }
            engine.store.stored.single { it.record.id == dropped.id }.record.delivered.shouldBeFalse()
            engine.store.writes.none { it == "delete ${dropped.id.value}" }.shouldBeTrue()
            engine.logger.messages.count { (_, message) -> message.endsWith(storeOnly(dropped)) } shouldBe 1
            engine.list().ids() shouldBe kept.map { it.id.value }
        }

    @Test
    fun `results that finish while a call's offers wait for its settle are kept past them for the next call`() =
        engineTest(timeout = 60.seconds) { engine ->
            // Given: 1,000 persisted transfers that completed with no result() call, and a call whose reply offers
            // them, its caller's lane held
            val kept = (1..TransferCoordinator.UNDELIVERED_LIMIT).map { engine.finished() }
            advanceUntilIdle()
            val lane = HeldLane()
            var outcome: Result<List<S3Transfer>, AmplifyS3Exception>? = null
            launch(lane, start = CoroutineStart.UNDISPATCHED) { outcome = engine.list() }
            advanceUntilIdle()
            val offered = engine.coordinator.snapshot().listOffers.values.single()

            // When: meanwhile one transfer completes once the app let go of its operation, and another while the app
            // holds its operation, which it then lets go of; the caller then returns
            val released = finishedOnceReleased(engine)
            val held = engine.finished()
            advanceUntilIdle()
            engine.release(held.id)
            engine.coordinator.quiesce()
            lane.drain()
            advanceUntilIdle()

            // Then: the call handed the 1,000 out; the two were kept, since offers hold no place, as Swift's list input
            // frees its results' places at once, and the next call hands them out, none left in the store alone
            offered shouldBe kept.map { it.id }
            outcome.shouldNotBeNull().ids() shouldBe kept.map { it.id.value }
            engine.coordinator.snapshot().untakenResults shouldBe listOf(released.id, held.id)
            engine.list().ids() shouldBe listOf(released.id.value, held.id.value)
            engine.logger.messages.none { (_, message) -> "in its store only" in message }.shouldBeTrue()
        }

    @Test
    fun `past the 1,000, a result whose abort is in flight stays until it ends, then waits in the store alone`() =
        engineTest(timeout = 60.seconds) { engine ->
            // Given: 1,000 persisted transfers that completed with no result() call, and S3 holding an abort
            val kept = (1..TransferCoordinator.UNDELIVERED_LIMIT).map { engine.finished() }
            advanceUntilIdle()
            val abort = CompletableDeferred<Unit>()
            engine.transport.script(ABORT, waitsFor(abort, aborted))

            // When: a multipart upload fails once the app has let go of its operation, its own abort held, and the
            // abort then clears
            val id = TransferId.random()
            val failed =
                endedOnceReleased(engine, id, failingWithItsAbort(id), terminal = "upsert ${id.value} 3 failed")
            val whileAborting = engine.coordinator.snapshot()
            abort.complete(Unit)
            advanceUntilIdle()

            // Then: while its abort was in flight it stayed, its record waiting, and counted toward nothing, as Swift's
            // closeRecord returns before its keepUndelivered then; once the abort cleared its record lost the upload ID
            // and, no result() call able to take it past the 1,000, waits in the store alone, undelivered
            whileAborting.transfers shouldBe kept.map { it.id } + failed.id
            whileAborting.untakenResults shouldBe kept.map { it.id }
            whileAborting.abortsInFlight shouldBe setOf(UPLOAD_ID)
            engine.coordinator.snapshot().transfers shouldBe kept.map { it.id }
            engine.store.writes.last { failed.id.value in it } shouldBe "upsert ${failed.id.value} 4 failed"
            engine.store.stored.single { it.record.id == failed.id }.record.run {
                uploadId.shouldBeNull()
                delivered.shouldBeFalse()
            }
            engine.logger.messages.count { (_, message) -> message.endsWith(storeOnly(failed)) } shouldBe 1
            engine.list().ids() shouldBe kept.map { it.id.value }
        }

    @Test
    fun `an offered result whose abort ends past the 1,000 after its caller returned is handed out by that call`() =
        engineTest(timeout = 60.seconds) { engine ->
            // Given: a multipart upload that failed once the app let go of its operation, its own abort held; a call
            // whose reply offers it, its caller's lane held; then 1,000 transfers that completed with no result() call
            val abort = CompletableDeferred<Unit>()
            engine.transport.script(ABORT, waitsFor(abort, aborted))
            val id = TransferId.random()
            val failed =
                endedOnceReleased(engine, id, failingWithItsAbort(id), terminal = "upsert ${id.value} 3 failed")
            val lane = HeldLane()
            var outcome: Result<List<S3Transfer>, AmplifyS3Exception>? = null
            launch(lane, start = CoroutineStart.UNDISPATCHED) { outcome = engine.list() }
            advanceUntilIdle()
            val kept = (1..TransferCoordinator.UNDELIVERED_LIMIT).map { engine.finished() }
            advanceUntilIdle()

            // When: S3 answers the abort, then the caller returns, its settle queued behind the abort's end; the app
            // drops the list, and the GC collects its new operation before the pump applies the abort's end
            abort.complete(Unit)
            var listed: List<String>? = null
            launch(engine.dispatcher) {
                lane.drain()
                listed = outcome?.ids()
                outcome = null
                engine.release(failed.id)
            }
            advanceUntilIdle()

            // Then: the call listed it, and its settle handed it out: its record, rid of the upload ID, then went, and
            // isn't left undelivered for a later launch to hand out again (D35); the 1,000 stay for the next call
            listed shouldBe listOf(failed.id.value)
            engine.store.writes.filter { failed.id.value in it }.takeLast(2) shouldBe
                listOf("upsert ${failed.id.value} 4 failed", "delete ${failed.id.value}")
            engine.logger.messages.none { (_, message) -> message.endsWith(storeOnly(failed)) }.shouldBeTrue()
            engine.coordinator.snapshot().untakenResults shouldBe kept.map { it.id }
            engine.list().ids() shouldBe kept.map { it.id.value }
        }

    @Test
    fun `a result whose abort failed is handed out once, its record kept delivered for cleanup, and let go`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a persisted multipart upload that failed with its own upload ID, whose abort S3 answers with 500
            // each time, so the policy gives up on it, and whose result no result() call took
            engine.transport.script(ABORT, *Array(4) { throwing(s3Failure(500, "InternalError")) })
            val id = TransferId.random()
            engine.submit(failingWithItsAbort(id), id, persisted = true)
            advanceTimeBy(60_000)
            runCurrent()
            val beforeTheList = engine.coordinator.snapshot()

            // When: the transfers are listed twice
            val first = engine.list().shouldBeSuccess().data
            advanceUntilIdle()
            val second = engine.list().ids()

            // Then: once its abort failed it was kept, untaken, its record keeping the upload ID; the first call hands it
            // out, failed, and its record is rewritten delivered with the upload ID, for startup cleanup's abort, while
            // the coordinator lets it go, as closeRecord settles a failed abort's taken record; the second lists nothing
            beforeTheList.untakenResults shouldBe listOf(id)
            beforeTheList.abortsInFlight.shouldBeEmpty()
            first.map { it.transferId } shouldBe listOf(id.value)
            (first.single().kind as S3Transfer.Kind.Upload).operation.state shouldBe FAILED
            engine.store.stored.single().record.run {
                delivered.shouldBeTrue()
                uploadId shouldBe UPLOAD_ID
            }
            engine.coordinator.snapshot().run {
                transfers.shouldBeEmpty()
                untakenResults.shouldBeEmpty()
            }
            second.shouldBeEmpty()
        }

    @Test
    fun `a result() call that takes a result as it is delivered settles its record, and nothing is kept for a list`() =
        runTest(timeout = 10.seconds) {
            // Given: a persisted transfer whose result() the app awaits, on a delivery lane that resumes the waiter at
            // once, as an app thread's result() can take a result between its handle's latch and the close of its
            // record
            val engine = EngineHarness(testScheduler, delivery = TransferDelivery(Dispatchers.Unconfined))
            engine.running {
                val upload = engine.finished()
                var result: Result<S3UploadResult, AmplifyS3Exception>? = null
                launch(Dispatchers.Unconfined) { result = upload.operation.result() }

                // When: it completes
                advanceUntilIdle()

                // Then: the result() call took it as it was delivered, and its record was deleted then, as a taken
                // one's is; the coordinator let it go, keeping nothing for a list, and the next call lists nothing
                result.shouldNotBeNull().shouldBeSuccess()
                engine.store.writes.last() shouldBe "delete ${upload.id.value}"
                engine.coordinator.snapshot().run {
                    transfers.shouldBeEmpty()
                    untakenResults.shouldBeEmpty()
                }
                engine.list().ids().shouldBeEmpty()
            }
        }

    @Test
    fun `a kept result holds no context of its client, which the GC then collects`() =
        engineTest(timeout = 30.seconds) { engine ->
            // Given: a persisted transfer of a client's context nothing else holds, which completed with no result()
            // call, sending nothing
            val (upload, context) = submitOfItsOwnContext(engine)
            advanceUntilIdle()

            // When: the GC runs
            var collections = 0
            while (context.get() != null && collections < 50) {
                System.gc()
                Thread.sleep(10)
                collections += 1
            }

            // Then: kept for a list, it gave its user back at its delivery and let go of the context, so the context is
            // gone, as Swift's UndeliveredTransfer holds none, while its result is still listed once
            context.get().shouldBeNull()
            engine.coordinator.snapshot().run {
                untakenResults shouldBe listOf(upload.id)
                transferContexts[upload.id].shouldBeNull()
            }
            engine.list().ids() shouldBe listOf(upload.id.value)
        }

    // Submits a finishing transfer of a new client's context, returning a weak reference to that context, so nothing in
    // the test holds it.
    private fun submitOfItsOwnContext(engine: EngineHarness): Pair<Submitted, WeakReference<ServiceContext>> {
        val id = TransferId.random()
        val context = testContext()
        return engine.submit(finishing(id), id, persisted = true, context = context) to WeakReference(context)
    }

    @Test
    fun `a kept result holds no machine, which the GC then collects, and is still listed completed`() =
        engineTest(timeout = 30.seconds) { engine ->
            // Given: a persisted transfer that completed with no result() call, whose machine the test holds weakly
            val (upload, machine) = submitWatched(engine)
            advanceUntilIdle()

            // When: the GC runs
            var collections = 0
            while (machine.get() != null && collections < 50) {
                System.gc()
                Thread.sleep(10)
                collections += 1
            }

            // Then: the machine is gone, as Swift's UndeliveredTransfer keeps none, while the result is kept, and listed
            // completed (desc 17 open question 4)
            machine.get().shouldBeNull()
            engine.coordinator.snapshot().untakenResults shouldBe listOf(upload.id)
            val listed = engine.list().shouldBeSuccess().data.single()
            (listed.kind as S3Transfer.Kind.Upload).operation.state shouldBe COMPLETED
        }

    // Submits a finishing transfer, returning a weak reference to its machine, so nothing in the test holds it.
    private fun submitWatched(engine: EngineHarness): Pair<Submitted, WeakReference<ScriptedMachine>> {
        val id = TransferId.random()
        val machine = finishing(id)
        return engine.submit(machine, id, persisted = true) to WeakReference(machine)
    }

    @Test
    fun `a transfer whose terminal record is still being saved is listed unfinished, then handed out once saved`() =
        engineTest { engine ->
            // Given: a persisted transfer that completed, whose terminal record the store holds unsaved, so its handle
            // doesn't have its result yet (T3)
            val terminal = CompletableDeferred<Unit>()
            engine.store.holding = { line -> terminal.takeIf { line.endsWith(" completed") } }
            val upload = engine.finished()
            advanceUntilIdle()

            // When: the transfers are listed, and the record is then saved
            val listed = engine.list().shouldBeSuccess().data
            advanceUntilIdle()
            val whileSaving = engine.coordinator.snapshot()
            val stateWhileSaving = upload.operation.state
            terminal.complete(Unit)
            advanceUntilIdle()

            // Then: the call listed it with its own operation, unfinished, and took nothing of it; once saved, its
            // handle has the result, which stays for the next call, which hands it out once, and its record then goes
            listed.map { it.transferId } shouldBe listOf(upload.id.value)
            (listed.single().kind as S3Transfer.Kind.Upload).operation shouldBeSameInstanceAs upload.operation
            stateWhileSaving shouldBe WAITING
            whileSaving.transfers shouldBe listOf(upload.id)
            whileSaving.untakenResults.shouldBeEmpty()
            upload.handle.state shouldBe COMPLETED
            engine.coordinator.snapshot().untakenResults shouldBe listOf(upload.id)
            engine.list().ids() shouldBe listOf(upload.id.value)
            advanceUntilIdle()
            engine.store.writes.last() shouldBe "delete ${upload.id.value}"
            engine.list().ids().shouldBeEmpty()
        }

    @Test
    fun `a call whose caller is cancelled once its reply is built hands out nothing, and the next call does`() =
        engineTest { engine ->
            // Given: a finished transfer no result() call took
            val upload = engine.finished()
            advanceUntilIdle()
            val writes = engine.store.writes

            // When: a call is made, and its caller is cancelled once its reply is built, before it resumes: a barrier
            // queued after the call is released after the reply completes and before the caller runs again, so
            // select's prompt cancellation ends the call (the next test pins the check for a reply select has at once)
            var outcome: Result<List<S3Transfer>, AmplifyS3Exception>? = null
            val caller = launch(start = CoroutineStart.UNDISPATCHED) { outcome = engine.list() }
            launch(Dispatchers.Unconfined) {
                engine.coordinator.quiesce()
                caller.cancel()
            }
            advanceUntilIdle()

            // Then: the caller ended cancelled, without its list; nothing was written and nothing stays offered; the
            // next call hands the transfer out, and its record then goes (§5.17)
            caller.isCancelled.shouldBeTrue()
            outcome.shouldBeNull()
            engine.store.writes shouldBe writes
            engine.coordinator.snapshot().listOffers shouldBe emptyMap()
            engine.list().ids() shouldBe listOf(upload.id.value)
            advanceUntilIdle()
            engine.store.writes.last() shouldBe "delete ${upload.id.value}"
        }

    @Test
    fun `a caller cancelled with its reply already complete gives its offers back, though select returns it`() =
        runTest(timeout = 10.seconds) {
            // Given: a call's reply already complete, as the pump and the delivery lane can complete it on their
            // threads before the call's select registers, where select returns it without checking for a cancel
            val reply = CompletableDeferred(1)
            val settles = mutableListOf<Boolean>()
            var returned: Int? = null

            // When: its caller, cancelled meanwhile, awaits it
            val caller = launch {
                cancel()
                returned = awaitAndSettle(reply, Job(), nothing = 0) { taken -> settles += taken }
            }
            caller.join()

            // Then: the caller's own check gave the offers back, and it ended cancelled, without the list
            settles shouldBe listOf(false)
            returned.shouldBeNull()
            caller.isCancelled.shouldBeTrue()
        }

    @Test
    fun `a result() call while its result is offered to a call settles it once`() = engineTest { engine ->
        // Given: a finished transfer no result() call took, whose operation the app holds
        val upload = engine.finished()
        advanceUntilIdle()

        // When: a call is made, and the app's result() takes the result once the reply offers it, before the caller
        // resumes and settles it
        var listed: List<String>? = null
        launch(start = CoroutineStart.UNDISPATCHED) { listed = engine.list().ids() }
        launch(Dispatchers.Unconfined) {
            engine.coordinator.quiesce()
            upload.operation.result().shouldBeSuccess()
        }
        advanceUntilIdle()

        // Then: the call listed it, and its record was deleted once, by whichever came first; nothing is kept for it
        listed shouldBe listOf(upload.id.value)
        engine.store.writes.count { it == "delete ${upload.id.value}" } shouldBe 1
        engine.coordinator.snapshot().run {
            transfers.shouldBeEmpty()
            listOffers shouldBe emptyMap()
            untakenResults.shouldBeEmpty()
        }
    }

    @Test
    fun `of two calls at once, a finished result goes to the first alone, and only once`() = engineTest { engine ->
        // Given: a finished transfer no result() call took
        val upload = engine.finished()
        advanceUntilIdle()

        // When: two calls are made at once
        val first = async { engine.list() }
        val second = async { engine.list() }
        val lists = listOf(first.await().ids(), second.await().ids())
        advanceUntilIdle()

        // Then: the first call has it, offered to it alone, and the second doesn't; its record was deleted once
        lists shouldContainExactly listOf(listOf(upload.id.value), emptyList())
        engine.store.writes.count { it == "delete ${upload.id.value}" } shouldBe 1
    }

    @Test
    fun `a finished upload kept for its owed abort is handed out once, then marked delivered`() = engineTest { engine ->
        // Given: a persisted multipart upload that failed with its upload ID, so its abort is owed, and whose result
        // no result() call took
        val id = TransferId.random()
        val machine = ScriptedMachine(id) { event ->
            when (event) {
                TransferEvent.Start -> listOf(
                    TransferAction.Persist(uploadRecord(id, TransferStatus.IN_PROGRESS), WriteReason.KEY_RESOLVED),
                    TransferAction.Persist(
                        uploadRecord(id, TransferStatus.IN_PROGRESS, "upload-1"),
                        WriteReason.UPLOAD_ID
                    ),
                    TransferAction.Persist(
                        uploadRecord(id, TransferStatus.FAILED, "upload-1"),
                        WriteReason.TERMINAL
                    ),
                    TransferAction.Finish(Result.Failure(AmplifyS3TransferException("It failed.", "Retry.")))
                )
                else -> emptyList()
            }
        }
        engine.submit(machine, id, persisted = true)
        advanceUntilIdle()

        // When: the transfers are listed twice
        val first = engine.list().shouldBeSuccess().data
        advanceUntilIdle()
        val second = engine.list().ids()
        advanceUntilIdle()

        // Then: the first call hands it out, failed; its record is rewritten delivered at the next revision, its
        // upload ID kept for the abort; the second call doesn't list it, as its result is taken (Swift's
        // handOutWhileAborting)
        first.map { it.transferId } shouldBe listOf(id.value)
        (first.single().kind as S3Transfer.Kind.Upload).operation.state shouldBe FAILED
        engine.store.writes.last() shouldBe "upsert ${id.value} 4 failed"
        engine.store.stored.single().record.run {
            delivered.shouldBeTrue()
            uploadId shouldBe "upload-1"
        }
        second.shouldBeEmpty()
    }

    @Test
    fun `a call lists nothing once its coordinator has stopped, whether it was waiting or came after`() =
        engineTest(holds = true) { engine ->
            // Given: a call that waits for WorkManager's answer
            checkNotNull(engine.holds).probeGate = CompletableDeferred()
            val waiting = async { engine.list() }
            runCurrent()

            // When: the coordinator halts, as a process death does, and another call is made
            engine.coordinator.halt()
            engine.coordinator.awaitHalt()
            val after = engine.list()

            // Then: both list nothing, as Swift's does once its coordinator's inbox is done
            waiting.await().ids().shouldBeEmpty()
            after.ids().shouldBeEmpty()
        }

    @Test
    fun `a bug in a listing fails that call alone, offers nothing, and the next call lists`() = engineTest { engine ->
        // Given: a finished persisted transfer no result() call took, then a running one whose operation was released,
        // so a listing makes it a new one once it has passed the finished one, and a release queue whose next track
        // throws
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
        val finished = engine.finished()
        val running = engine.submit(engine.machine(persists = true), persisted = true)
        advanceUntilIdle()
        engine.release(running.id)
        engine.releaseQueues.single().trackFailure = { IllegalStateException("No room for the operation.") }

        // When: the transfers are listed twice
        val failed = engine.list()
        advanceUntilIdle()
        val afterFailure = engine.coordinator.snapshot()
        val listed = engine.list().ids()

        // Then: the first call fails as the coordinator's bug, its cause redacted, having offered nothing, not even
        // the finished transfer it had passed; the pump went on, and the second call lists both
        val error = failed.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3UnknownException>()
        error.message shouldBe "The transfers could not be listed because of an internal error."
        error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.lang.IllegalStateException"
        afterFailure.listOffers shouldBe emptyMap()
        afterFailure.untakenResults shouldBe listOf(finished.id)
        listed shouldBe listOf(finished.id.value, running.id.value)
        engine.logger.messages.map { it.second }.any {
            it.endsWith("could not list its transfers: java.lang.IllegalStateException.")
        }.shouldBeTrue()
    }

    // Monitors whose first start throws, as a bug in a call's own input would.
    private class ThrowingMonitors : GateMonitors by GateMonitors.fixed({ RunGate.UNMONITORED }) {
        private val throwNext = AtomicBoolean(true)

        override fun start() {
            if (throwNext.getAndSet(false)) throw IllegalStateException("No monitors.")
        }
    }

    @Test
    fun `a throw while a call's input is applied fails that call, which waits no more, and the next call lists`() =
        engineTest(monitors = ThrowingMonitors()) { engine ->
            // Given: a coordinator whose monitors throw at their first start, which the first call's need for the store
            // makes

            // When: the transfers are listed twice
            val failed = engine.list()
            val waiting = engine.coordinator.snapshot().waitingLists
            val listed = engine.list()

            // Then: the first call fails as the coordinator's bug, its cause redacted, through the input's defect, and
            // waits no more; the pump went on, and the second call lists
            val error = failed.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3UnknownException>()
            error.message shouldBe "The transfers could not be listed because of an internal error."
            error.cause.shouldBeInstanceOf<RedactedCause>().className shouldBe "java.lang.IllegalStateException"
            waiting.shouldBeEmpty()
            listed.ids().shouldBeEmpty()
            engine.logger.messages.map { it.second }.any {
                it.endsWith("hit an internal error: java.lang.IllegalStateException.")
            }.shouldBeTrue()
        }

    @Test
    fun `a call binds its client first, and its need for the store starts the gate's monitors`() =
        runTest(timeout = 10.seconds) {
            // Given: a coordinator that has had no transfer, whose monitors count their starts, in a process whose
            // WorkManager can't be had yet
            val monitors = CountingMonitors()
            val engine = EngineHarness(testScheduler, monitors = monitors, holds = true)
            engine.running {
                val holds = checkNotNull(engine.holds)
                holds.unavailable = IllegalStateException("WorkManager is not initialized properly.")

                // When: its transfers are listed
                val refused = engine.list()

                // Then: WorkManager refused the call, which bound its client's context all the same, first (§4.7),
                // and needed no store
                refused.shouldBeFailure().error.shouldBeInstanceOf<AmplifyS3ConfigurationException>()
                engine.coordinator.snapshot().boundContexts shouldBe listOf(engine.context)
                monitors.starts.get() shouldBe 0

                // When: WorkManager can be had, and they are listed again
                holds.unavailable = null
                engine.list().ids().shouldBeEmpty()

                // Then: that call's store load started the monitors, as every need for the store does (PR 20)
                monitors.starts.get() shouldBe 1
                engine.coordinator.snapshot().reattach.shouldBeInstanceOf<Reattach.Done>()
            }
        }

    private companion object {
        const val UPLOAD_ID = "mpu-1"
    }
}
