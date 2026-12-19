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

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.work.ExistingWorkPolicy.REPLACE
import androidx.work.WorkInfo.State.CANCELLED
import androidx.work.WorkInfo.State.ENQUEUED
import androidx.work.WorkInfo.State.RUNNING
import androidx.work.WorkInfo.State.SUCCEEDED
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.internal.coordinator.HoldControl.Mode.CANCELLED_BY_APP
import com.amplifyframework.storage.s3.client.internal.coordinator.HoldControl.Mode.IDLE
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.store.SQLiteTransferStore
import com.amplifyframework.storage.s3.client.internal.store.TransferRecord
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus
import com.amplifyframework.storage.s3.client.internal.work.HoldOutcome
import com.amplifyframework.storage.s3.client.internal.work.HoldResult
import com.amplifyframework.storage.s3.client.internal.work.HoldRun
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeHoldScheduler
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.RecordingTransferStore
import com.amplifyframework.storage.s3.client.support.SAVED_UPLOAD_KEY
import com.amplifyframework.storage.s3.client.support.days
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.leftHoldWork
import com.amplifyframework.storage.s3.client.support.location
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.puts
import com.amplifyframework.storage.s3.client.support.register
import com.amplifyframework.storage.s3.client.support.savedDownload
import com.amplifyframework.storage.s3.client.support.savedUpload
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.waitsFor
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/**
 * The bind wait (§5.10 steps 6-7) and the hold rows PR 20 left to recovery (§5.9), on the coordinator with the fake
 * WorkManager, whose runs are the worker's own `runHold`, on virtual time: a rebuilt transfer waiting for a client's
 * context counts as runnable only in a run's first 10 s; at the wait's end, with nothing else runnable, the run is let
 * go to retry, or idle once every such transfer was last saved more than 7 days ago, by startup cleanup's rule, which
 * fails the others it ages as their records are applied; a client registered later binds them and replaces the
 * backed-off work, however close to the let-go, as it does after a stop in the wait, which leaves the backoff
 * standing, as any stop that leaves nothing runnable does, whatever was asked before it, while it respects the app's
 * cancel; and a run whose store file can't be read retries at once, while one with no store file, or one let go after
 * the 5 s debounce, ends idle.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferBindWaitTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @get:Rule
    val folder = TemporaryFolder()

    private val files = AtomicInteger()

    private val EngineHarness.fake: FakeHoldScheduler
        get() = checkNotNull(holds)

    private fun EngineHarness.enqueued() = fake.enqueues.map { it.policy to it.expedited }

    // A file of 100 bytes, as an app saved one to upload.
    private fun source(): File = folder.newFile("photo-${files.incrementAndGet()}.jpg").apply {
        writeBytes(ByteArray(100) { it.toByte() })
    }

    // A download an earlier process saved moving, last saved at [savedAt]: startup cleanup never ages one.
    private fun movingDownload(id: String, savedAt: Long): TransferRecord =
        savedDownload(File(folder.newFolder(), "video.mp4"), id = id, status = TransferStatus.MOVING, kept = 1_000)
            .copy(updatedAtMs = savedAt)

    /**
     * A run WorkManager starts in a process with no client of the bucket holds it while its rebuilt upload waits for a
     * context, for 10 s from its attach; then it is let go to retry, so WorkManager backs its work off 30 s.
     *
     * - Given: hold work an earlier process left, and an upload it saved in progress; no client of the bucket
     * - When:
     *    - WorkManager starts the run, 9.999 s pass, then 1 ms more
     * - Then:
     *    - at 9.999 s the run holds, the upload waiting with no context, counted for the bind wait, whose end the wake
     *      sleeps until; at 10 s the run retried: its work is ENQUEUED, one attempt counted, due 30 s later, and
     *      nothing was asked of WorkManager, written or sent, the hold machine idle so the next rise asks; the end was
     *      logged at info, naming no bucket or key
     */
    @Test
    fun `a headless run holds a transfer that waits for a client for 10 s, then retries, its work backing off`() =
        engineTest(holds = true) { engine ->
            // Given
            val work = engine.leftHoldWork()
            val saved = savedUpload(source())
            engine.store.seed(saved)

            // When
            engine.fake.start()
            runCurrent()
            advanceTimeBy(9_999)
            runCurrent()
            val waiting = engine.coordinator.snapshot()
            advanceTimeBy(1)
            runCurrent()

            // Then
            waiting.hold.runs shouldHaveSize 1
            waiting.hold.finishing.shouldBeEmpty()
            waiting.transferContexts[saved.id].shouldBeNull()
            waiting.waitingForContext shouldBe 1
            waiting.bindWaitEnds shouldBe 10_000_000_000L
            waiting.wakeDeadline shouldBe 10_000_000_000L
            engine.fake.runningIds.shouldBeEmpty()
            engine.fake.work.infos(photos).single().run {
                id shouldBe work
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 1
                nextRunInMs shouldBe 30_000L
            }
            engine.coordinator.snapshot().run {
                hold.runs.shouldBeEmpty()
                hold.mode shouldBe IDLE
                transferContexts[saved.id].shouldBeNull()
                waitingForContext shouldBe 1
            }
            engine.fake.queries.shouldBeEmpty()
            engine.fake.enqueues.shouldBeEmpty()
            engine.store.writes.shouldBeEmpty()
            engine.transport.calls.shouldBeEmpty()
            val logged = engine.logger.messages.filter { "hold run" in it.second }
            logged shouldBe listOf(
                LogLevel.Info to "Transfer coordinator ${photos.hash16}: 1 saved transfer waited 10 s for a client " +
                    "of the bucket, so its hold run retries; build a client with this bucket as its default bucket " +
                    "or in its buckets, in Application.onCreate, and keep a reference to it."
            )
            ("my-photos" in logged.single().second || SAVED_UPLOAD_KEY in logged.single().second) shouldBe false
        }

    /**
     * A client registered during the bind wait binds the waiting upload, which then counts as any persisted transfer
     * does: the run holds it past the wait's end, and ends idle 5 s after it completes.
     *
     * - Given: hold work an earlier process left, an upload it saved in progress, and a PutObject that waits
     * - When:
     *    - WorkManager starts the run, a client registers 5 s in, 10 s more pass, and then the PutObject succeeds
     * - Then:
     *    - at 15 s the upload has the client's context, its PutObject sent with it, and the run holds; once the upload
     *      completed, the run ended idle and its work SUCCEEDED
     */
    @Test
    fun `a client registered during the bind wait binds the waiting transfer, which the run holds past the wait`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            val saved = savedUpload(source())
            engine.store.seed(saved)
            val put = CompletableDeferred<Unit>()
            engine.transport.script(PUT, waitsFor(put, putSucceeds()))

            // When
            engine.fake.start()
            runCurrent()
            advanceTimeBy(5_000)
            val client = testContext()
            engine.register(client)
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            val holding = engine.coordinator.snapshot()
            put.complete(Unit)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()

            // Then
            holding.transferContexts[saved.id] shouldBeSameInstanceAs client
            holding.waitingForContext shouldBe 0
            holding.hold.runs shouldHaveSize 1
            holding.hold.finishing.shouldBeEmpty()
            engine.transport.puts() shouldHaveSize 1
            engine.transportContexts.single() shouldBeSameInstanceAs client
            engine.coordinator.snapshot().keptResults.getValue(saved.id).shouldBeInstanceOf<Result.Success<*>>()
            engine.fake.work.infos(photos).map { it.state } shouldBe listOf(SUCCEEDED)
        }

    /**
     * A transfer that waits for a context beside a closed client's running one (PR 27): past the bind wait's end the
     * run holds while that one is runnable, and is let go to retry at the 5 s fall after it ends, as D44 says.
     *
     * - Given: an upload an earlier process saved, and a client of the bucket whose persisted transfer runs; the client
     *   closes before the store's load answers, so the rebuilt upload finds no context to take
     * - When:
     *    - WorkManager starts the run, 10 s pass, the running transfer ends, and 5 s more pass
     * - Then:
     *    - at 10 s the run still holds, the upload waiting; 5 s after the end it retried, its work backing off 30 s
     */
    @Test
    fun `a run past its bind wait holds while a closed client's transfer runs, then retries at the 5 s fall`() =
        engineTest(holds = true) { engine ->
            // Given
            val saved = savedUpload(source())
            engine.store.seed(saved)
            val load = CompletableDeferred<Unit>()
            engine.store.holding = { line -> load.takeIf { line == "load" } }
            val first = testContext()
            engine.register(first)
            val running = engine.submit(engine.machine(persists = true, startsAttempt = false), true, first)
            runCurrent()
            first.close()
            load.complete(Unit)
            runCurrent()

            // When
            engine.fake.start()
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            val pastTheWait = engine.coordinator.snapshot()
            running.operation.cancel()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()

            // Then
            pastTheWait.transferContexts[saved.id].shouldBeNull()
            pastTheWait.waitingForContext shouldBe 1
            pastTheWait.hold.runs shouldHaveSize 1
            pastTheWait.hold.finishing.shouldBeEmpty()
            engine.coordinator.snapshot().run {
                hold.runs.shouldBeEmpty()
                waitingForContext shouldBe 1
            }
            engine.fake.work.infos(photos).single().run {
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 1
                nextRunInMs shouldBe 30_000L
            }
        }

    /**
     * A client registered after a headless run retried binds the waiting upload; the bind is a runnable transition,
     * whose query finds the work backing off and replaces it, expedited, so the next run comes now, not 30 s on
     * (§5.10 step 7).
     *
     * - Given: a headless run that retried at the end of its bind wait, its work backing off 30 s
     * - When:
     *    - 5 s later a client registers, and WorkManager then starts the work that is due
     * - Then:
     *    - the query replaced the work, expedited, with one due now and no attempt counted; the upload was sent with
     *      the client's context and completed, and the new run attached and ended idle
     */
    @Test
    fun `a client registered after the retry binds the transfer and replaces the backed-off work, expedited`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            val saved = savedUpload(source())
            engine.store.seed(saved)
            engine.fake.start()
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            val retried = engine.fake.work.infos(photos).single()

            // When
            advanceTimeBy(5_000)
            engine.transport.script(PUT, putSucceeds())
            val client = testContext()
            engine.register(client)
            runCurrent()
            val replaced = engine.fake.work.infos(photos).single()
            engine.fake.start()
            advanceUntilIdle()

            // Then
            retried.state shouldBe ENQUEUED
            engine.enqueued() shouldBe listOf(REPLACE to true)
            replaced.id shouldNotBe retried.id
            replaced.state shouldBe ENQUEUED
            replaced.runAttemptCount shouldBe 0
            replaced.nextRunInMs shouldBe 0L
            engine.transportContexts.single() shouldBeSameInstanceAs client
            engine.coordinator.snapshot().keptResults.getValue(saved.id).shouldBeInstanceOf<Result.Success<*>>()
            engine.fake.work.infos(photos).single().run {
                id shouldBe replaced.id
                state shouldBe SUCCEEDED
            }
        }

    /**
     * A client that registers after the bind wait let its run go to retry, before the run's worker returns, makes the
     * hold rise again; its query waits for the run's detach, which asks it, and reads the work RUNNING at the run's
     * count, before WorkManager resets it: it replaces the work, expedited, rather than append a run behind a backoff.
     *
     * - Given: a run of hold work an earlier process left, attached by hand so the test says when its worker returns,
     *   and an upload saved in progress with no client
     * - When:
     *    - the bind wait ends, a client registers, and then the worker returns retry and detaches
     * - Then:
     *    - the run was let go to retry and nothing was asked while it was attached; after its detach one query replaced
     *      the work, expedited, with one due now
     */
    @Test
    fun `a client registered between the let-go and the run's detach has the detach replace the work, not append`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            engine.store.seed(savedUpload(source()))
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val started = checkNotNull(engine.fake.work.startDue(photos))
            val run = HoldRun(started.id, photos, attempt = 0)
            engine.coordinator.attachHold(run) shouldBe true
            runCurrent()

            // When
            advanceTimeBy(10_000)
            runCurrent()
            val outcome = run.outcome.await()
            engine.register(testContext())
            runCurrent()
            val beforeTheDetach = engine.coordinator.snapshot().hold
            val queriedBeforeTheDetach = engine.fake.queries.size
            engine.coordinator.detachHold(run, stopped = false, retried = true, stopReason = null)
            runCurrent()

            // Then
            outcome shouldBe HoldOutcome.RETRY
            beforeTheDetach.retrying shouldBe listOf(run)
            beforeTheDetach.wanted shouldBe true
            queriedBeforeTheDetach shouldBe 0
            engine.fake.queries shouldHaveSize 1
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.work.infos(photos).single().run {
                id shouldNotBe started.id
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 0
            }
        }

    /**
     * At the bind wait's end a run is let go idle, not to retry, once every transfer that waits for a client was last
     * saved more than 7 days before, by startup cleanup's stale rule, Swift's age (strictly more); one saved exactly 7
     * days before keeps the retries going. The cleanup fails a stale transfer as its record is applied unless it is
     * paused, moving or has an upload ID, so the transfers that wait that long here are downloads saved moving, the
     * only ones of this base it never ages. A paused transfer, saved however lately, isn't one that waits runnable, so
     * it counts for none. Each end is logged word for word for the transfers that wait, naming no bucket or key.
     *
     * - Given: for each of two ages, a headless run of hold work an earlier process left, and three transfers with no
     *   client: a download saved moving that long before the wait's end, one 8 days before, and an upload paused 1 ms
     *   before
     * - When:
     *    - WorkManager starts the run, and 10 s pass
     * - Then:
     *    - at 7 days and 1 ms the run ended idle, so its work SUCCEEDED, and logged so; at exactly 7 days it retried,
     *      and logged that; two transfers waited for a context each time
     */
    @Test
    fun `waiting transfers all saved over 7 days ago end the run idle at the bind wait's end, and 7 days retries`() =
        runTest(timeout = 20.seconds) {
            val stale = "Transfer coordinator ${photos.hash16}: the 2 saved transfers that wait for a client of the " +
                "bucket were last saved more than 7 days ago, so its hold run ends."
            val retries = "Transfer coordinator ${photos.hash16}: 2 saved transfers waited 10 s for a client of the " +
                "bucket, so its hold run retries; build a client with this bucket as its default bucket or in its " +
                "buckets, in Application.onCreate, and keep a reference to it."
            listOf(days(7) + 1 to SUCCEEDED, days(7) to ENQUEUED).forEach { (age, state) ->
                val engine = EngineHarness(testScheduler, holds = true)
                engine.running {
                    // Given
                    val endsAt = engine.clock.wallNow() + 10_000
                    engine.leftHoldWork()
                    engine.store.seed(
                        movingDownload("a-download", savedAt = endsAt - age),
                        movingDownload("b-download", savedAt = endsAt - days(8)),
                        savedUpload(source(), id = "c-upload", status = TransferStatus.PAUSED)
                            .copy(updatedAtMs = endsAt - 1)
                    )

                    // When
                    engine.fake.start()
                    runCurrent()
                    advanceTimeBy(10_000)
                    runCurrent()

                    // Then
                    withClue(age) {
                        engine.fake.work.infos(photos).single().state shouldBe state
                        engine.coordinator.snapshot().waitingForContext shouldBe 2
                        val ended = engine.logger.messages.single { "hold run" in it.second }
                        ended shouldBe (LogLevel.Info to if (state == SUCCEEDED) stale else retries)
                        ("my-photos" in ended.second || SAVED_UPLOAD_KEY in ended.second) shouldBe false
                    }
                }
            }
        }

    /**
     * One transfer that waits for a client, last saved more than 7 days before the bind wait's end, ends the run idle,
     * its end logged word for word for the one transfer, naming no bucket or key.
     *
     * - Given: a headless run of hold work an earlier process left, and a download saved moving with no client, last
     *   saved 8 days before the wait's end
     * - When:
     *    - WorkManager starts the run, and 10 s pass
     * - Then:
     *    - the run ended idle, so its work SUCCEEDED, and its end was logged at info
     */
    @Test
    fun `one waiting transfer saved over 7 days ago ends the run idle at the bind wait's end, logged for it`() =
        engineTest(holds = true) { engine ->
            // Given
            val endsAt = engine.clock.wallNow() + 10_000
            engine.leftHoldWork()
            engine.store.seed(movingDownload("download-1", savedAt = endsAt - days(8)))

            // When
            engine.fake.start()
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            // Then
            engine.fake.work.infos(photos).single().state shouldBe SUCCEEDED
            val logged = engine.logger.messages.filter { "hold run" in it.second }
            logged shouldBe listOf(
                LogLevel.Info to "Transfer coordinator ${photos.hash16}: the saved transfer that waits for a client " +
                    "of the bucket was last saved more than 7 days ago, so its hold run ends."
            )
            ("my-photos" in logged.single().second || SAVED_UPLOAD_KEY in logged.single().second) shouldBe false
        }

    /**
     * Startup cleanup's stale rule comes first: an upload last saved more than 7 days before the load fails as its
     * record is applied, kept failed for a list, so it never waits for a client's context, and the headless run that
     * loaded it ends idle 5 s after the load, as for nothing runnable, logging no bind wait's end.
     *
     * - Given: hold work an earlier process left, and an upload it saved in progress 7 days and 1 ms before the load
     * - When:
     *    - WorkManager starts the run, and 4.999 s pass, then 1 ms more
     * - Then:
     *    - the upload was kept failed, nothing waited for a context, and the run held at 4.999 s and ended idle at 5 s:
     *      its work SUCCEEDED, with nothing logged of a hold run's end
     */
    @Test
    fun `an upload not run for 7 days fails as its record is applied, so a headless run ends idle after 5 s`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            val saved = savedUpload(source()).copy(updatedAtMs = engine.clock.wallNow() - days(7) - 1)
            engine.store.seed(saved)

            // When
            engine.fake.start()
            runCurrent()
            advanceTimeBy(4_999)
            runCurrent()
            val holding = engine.coordinator.snapshot()
            val stateBefore = engine.fake.work.infos(photos).single().state
            advanceTimeBy(1)
            runCurrent()

            // Then
            holding.undelivered.single().record.run {
                id shouldBe saved.id
                status shouldBe TransferStatus.FAILED
            }
            holding.waitingForContext shouldBe 0
            stateBefore shouldBe RUNNING
            engine.fake.work.infos(photos).single().state shouldBe SUCCEEDED
            engine.logger.messages.filter { "hold run" in it.second }.shouldBeEmpty()
        }

    /**
     * A paused transfer that waits for a client isn't runnable, so it counts for no bind wait: the run that loaded it
     * is let go idle 5 s after the load, as for nothing runnable.
     *
     * - Given: hold work an earlier process left, and an upload it saved paused; no client
     * - When:
     *    - WorkManager starts the run, and 4.999 s pass, then 1 ms more
     * - Then:
     *    - the work still ran at 4.999 s and SUCCEEDED at 5 s; nothing waited for a context as runnable
     */
    @Test
    fun `a paused transfer that waits for a client counts for nothing, so a headless run ends idle after 5 s`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            engine.store.seed(savedUpload(source(), status = TransferStatus.PAUSED))

            // When
            engine.fake.start()
            runCurrent()
            advanceTimeBy(4_999)
            runCurrent()
            val stateBefore = engine.fake.work.infos(photos).single().state
            advanceTimeBy(1)
            runCurrent()

            // Then
            stateBefore shouldBe RUNNING
            engine.fake.work.infos(photos).single().state shouldBe SUCCEEDED
            engine.coordinator.snapshot().waitingForContext shouldBe 0
        }

    /**
     * A rebuilt transfer that waits for a client wants no hold outside a run's bind wait: a warm start whose client
     * went after it ran, before its load answered, rebuilds it with no context, and nothing is asked of WorkManager; a
     * run WorkManager then starts itself holds it for its 10 s, then retries, with nothing enqueued.
     *
     * - Given: an upload saved in progress, and no client registered
     * - When:
     *    - a warm start loads it and a minute passes; then WorkManager starts hold work an earlier process left, and
     *      10 s pass
     * - Then:
     *    - the upload waited, runnable, wanting no hold, and nothing was queried or enqueued; the run then retried at
     *      the end of its bind wait, still with nothing queried or enqueued
     */
    @Test
    fun `a transfer that waits for a client wants no hold outside a run's bind wait`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.store.seed(savedUpload(source()))

            // When
            engine.coordinator.warmStart()
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()
            val afterTheWarmStart = engine.coordinator.snapshot()
            engine.leftHoldWork()
            engine.fake.start()
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            // Then
            afterTheWarmStart.waitingForContext shouldBe 1
            afterTheWarmStart.hold.wanted shouldBe false
            engine.fake.queries.shouldBeEmpty()
            engine.fake.enqueues.shouldBeEmpty()
            engine.fake.work.infos(photos).single().run {
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 1
            }
        }

    /**
     * The bind wait counts from the run's attach, the store's load it triggers included, as Swift's background-events
     * bound counts from the call's start: a load that answers after 10 s finds the wait over, and the run, which the
     * load held, is let go to retry at once.
     *
     * - Given: hold work an earlier process left, and a store holding an upload saved in progress, whose load waits
     * - When:
     *    - WorkManager starts the run, 12 s pass, and the load then answers
     * - Then:
     *    - the run held while the load was out; once it answered with the waiting upload, the run retried at once
     */
    @Test
    fun `a run's bind wait counts from its attach, so a load that answers after it lets the run retry at once`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            engine.store.seed(savedUpload(source()))
            val loading = CompletableDeferred<Unit>()
            engine.store.holding = { line -> loading.takeIf { line == "load" } }

            // When
            engine.fake.start()
            runCurrent()
            advanceTimeBy(12_000)
            runCurrent()
            val whileLoading = engine.coordinator.snapshot()
            loading.complete(Unit)
            runCurrent()

            // Then
            whileLoading.reattach.shouldBeInstanceOf<Reattach.Loading>()
            whileLoading.hold.runs shouldHaveSize 1
            whileLoading.hold.finishing.shouldBeEmpty()
            engine.fake.work.infos(photos).single().run {
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 1
                nextRunInMs shouldBe 30_000L
            }
        }

    /**
     * Each run's attach starts a bind wait of its own: WorkManager's re-run of a retried work, 30 s after the retry,
     * holds for 10 s from its own attach, then retries again, and WorkManager doubles its backoff; the second end is
     * logged at debug.
     *
     * - Given: a headless run that retried at the end of its bind wait, its work due 30 s later
     * - When:
     *    - WorkManager starts it again then, and 9.999 s pass, then 1 ms more
     * - Then:
     *    - the second run's wait ends 10 s after its attach; it held at 9.999 s and retried at 10 s, its work then
     *      backing off 60 s with two attempts counted; the first end was logged at info, the second at debug
     */
    @Test
    fun `each run's attach starts a bind wait of its own`() = engineTest(holds = true) { engine ->
        // Given
        engine.leftHoldWork()
        engine.store.seed(savedUpload(source()))
        engine.fake.start()
        runCurrent()
        advanceTimeBy(10_000)
        runCurrent()

        // When
        advanceTimeBy(30_000)
        engine.fake.start()
        runCurrent()
        val attached = engine.coordinator.snapshot()
        advanceTimeBy(9_999)
        runCurrent()
        val holding = engine.coordinator.snapshot().hold
        advanceTimeBy(1)
        runCurrent()

        // Then
        attached.bindWaitEnds shouldBe 50_000_000_000L
        holding.runs shouldHaveSize 1
        holding.finishing.shouldBeEmpty()
        engine.fake.work.infos(photos).single().run {
            state shouldBe ENQUEUED
            runAttemptCount shouldBe 2
            nextRunInMs shouldBe 60_000L
        }
        engine.logger.messages.filter { "hold run" in it.second }.map { it.first } shouldBe
            listOf(LogLevel.Info, LogLevel.Debug)
    }

    /**
     * A run's bind wait starts at its own attach, though an earlier run's wait, which nothing waited through, is still
     * set: a store out of reach at the first run's attach lets that run retry at once, and the second run, 30 s later,
     * whose load then reads an upload that waits for a client, holds it for 10 s from its own attach.
     *
     * - Given: hold work an earlier process left, and a store whose file can't be opened at first
     * - When:
     *    - WorkManager starts the run; 30 s later, the store readable and holding an upload saved in progress, it
     *      starts the work again, and 9.999 s pass, then 1 ms more
     * - Then:
     *    - the first run retried at once; the second's wait ends 10 s after its own attach: it held at 9.999 s and
     *      retried at 10 s, two attempts counted
     */
    @Test
    fun `a run's bind wait starts at its own attach, though an earlier run's was never ended`() = engineTest(
        store = RecordingTransferStore(failing = { it == "open" }),
        holds = true,
        storeExists = { true }
    ) { engine ->
        // Given
        engine.leftHoldWork()

        // When
        engine.fake.start()
        runCurrent()
        val afterTheFirst = engine.fake.work.infos(photos).single()
        advanceTimeBy(30_000)
        engine.store.failing = { false }
        engine.store.seed(savedUpload(source()))
        engine.fake.start()
        runCurrent()
        val attached = engine.coordinator.snapshot()
        advanceTimeBy(9_999)
        runCurrent()
        val holding = engine.coordinator.snapshot().hold
        advanceTimeBy(1)
        runCurrent()

        // Then
        afterTheFirst.state shouldBe ENQUEUED
        afterTheFirst.runAttemptCount shouldBe 1
        attached.bindWaitEnds shouldBe 40_000_000_000L
        attached.waitingForContext shouldBe 1
        holding.runs shouldHaveSize 1
        holding.finishing.shouldBeEmpty()
        engine.fake.work.infos(photos).single().run {
            state shouldBe ENQUEUED
            runAttemptCount shouldBe 2
        }
    }

    /**
     * A store out of reach doesn't let a run go while a transfer of this process is runnable, as Swift's call handles
     * its session's events while this launch's transfers keep the session open; once nothing is runnable for 5 s the
     * run ends idle, as §5.9's table has the debounce's fall, the store still out of reach: so a foreground session on
     * a device whose store can't be read never starts WorkManager's retries.
     *
     * - Given: a store whose file can't be opened, and a persisted transfer of this process that waits, runnable,
     *   whose hold work WorkManager starts
     * - When:
     *    - the run's reattach finds the store out of reach; then the transfer is cancelled, and 5 s pass
     * - Then:
     *    - the run held while the transfer was runnable, then ended idle: its work SUCCEEDED
     */
    @Test
    fun `a store out of reach keeps the run while this process's transfer is runnable, and the run then ends idle`() =
        engineTest(
            store = RecordingTransferStore(failing = { it == "open" }),
            holds = true,
            storeExists = { true }
        ) { engine ->
            // Given
            val transfer = engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
            runCurrent()

            // When
            engine.fake.start()
            runCurrent()
            val holding = engine.coordinator.snapshot()
            transfer.operation.cancel()
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()

            // Then
            holding.reattach.shouldBeInstanceOf<Reattach.OutOfReach>()
            holding.hold.runs shouldHaveSize 1
            holding.hold.finishing.shouldBeEmpty()
            engine.coordinator.snapshot().reattach.shouldBeInstanceOf<Reattach.OutOfReach>()
            engine.fake.work.infos(photos).single().state shouldBe SUCCEEDED
        }

    /**
     * A wall clock that moved back between the save and the bind wait's end leaves an age below zero, which is no
     * stale transfer: the run retries.
     *
     * - Given: a headless run of hold work an earlier process left, and an upload last saved a day after the wall
     *   clock's time at the wait's end
     * - When:
     *    - WorkManager starts the run, and 10 s pass
     * - Then:
     *    - the run retried
     */
    @Test
    fun `a transfer saved after the wall clock's now is no stale one, so the run retries`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            val savedAt = EPOCH_MS + 10_000 + days(1)
            engine.store.seed(savedUpload(source()).copy(updatedAtMs = savedAt))

            // When
            engine.fake.start()
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            // Then
            engine.fake.work.infos(photos).single().state shouldBe ENQUEUED
        }

    /**
     * A run let go to retry that WorkManager stops before its worker returns, as a network loss then does, holds back
     * no later query: the stop takes it off the runs let go to retry, so a client registered once WorkManager has reset
     * the work binds the waiting upload, and its query replaces the work, expedited.
     *
     * - Given: a run of hold work an earlier process left, attached by hand so the test says how it ends, and an
     *   upload saved in progress with no client
     * - When:
     *    - the bind wait ends, WorkManager stops the run before its worker returns and resets its work, and a client
     *      then registers
     * - Then:
     *    - the run was let go to retry, and after the stop none was left let go to retry; the bind's one query replaced
     *      the work, expedited
     */
    @Test
    fun `a run let go to retry that WorkManager stops holds back no query, so a client's bind replaces the work`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            engine.store.seed(savedUpload(source()))
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val started = checkNotNull(engine.fake.work.startDue(photos))
            val run = HoldRun(started.id, photos, attempt = 0)
            engine.coordinator.attachHold(run) shouldBe true
            runCurrent()

            // When
            advanceTimeBy(10_000)
            runCurrent()
            val outcome = run.outcome.await()
            engine.coordinator.detachHold(run, stopped = true, retried = false, stopReason = null)
            runCurrent()
            val afterTheStop = engine.coordinator.snapshot().hold
            engine.fake.work.ended(started, null)
            engine.register(testContext())
            runCurrent()

            // Then
            outcome shouldBe HoldOutcome.RETRY
            afterTheStop.retrying.shouldBeEmpty()
            afterTheStop.mode shouldBe IDLE
            engine.fake.queries shouldHaveSize 1
            engine.enqueued() shouldBe listOf(REPLACE to true)
        }

    /**
     * A client registered after WorkManager stopped a run let go to retry, but before WorkManager has reset the run's
     * work, which then still reads RUNNING at the run's count: the stop asked nothing, the hold unwanted, and kept that
     * count for the next query, so the bind's query replaces the work, expedited, rather than append a run behind it.
     *
     * - Given: a run of hold work an earlier process left, attached by hand, its work never reset, and an upload saved
     *   in progress with no client
     * - When:
     *    - the bind wait ends, WorkManager stops the run before its worker returns, and a client then registers
     * - Then:
     *    - the stop asked nothing; the bind's one query replaced the work, expedited, with one due now and no attempt
     *      counted
     */
    @Test
    fun `a client registered after a stop of a run let go to retry, before WorkManager resets the work, replaces it`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            engine.store.seed(savedUpload(source()))
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val started = checkNotNull(engine.fake.work.startDue(photos))
            val run = HoldRun(started.id, photos, attempt = 0)
            engine.coordinator.attachHold(run) shouldBe true
            runCurrent()

            // When
            advanceTimeBy(10_000)
            runCurrent()
            run.outcome.await() shouldBe HoldOutcome.RETRY
            engine.coordinator.detachHold(run, stopped = true, retried = false, stopReason = null)
            runCurrent()
            val queriedAtTheStop = engine.fake.queries.size
            engine.register(testContext())
            runCurrent()

            // Then
            queriedAtTheStop shouldBe 0
            engine.fake.queries shouldHaveSize 1
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.work.infos(photos).single().run {
                id shouldNotBe started.id
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 0
            }
        }

    /**
     * A client registered after a run let go to retry was cancelled, not stopped, as by a bug or a collected future
     * (spike S14), but before WorkManager has reset the run's work, which then still reads RUNNING at the run's count:
     * the cancellation asked nothing, the hold unwanted, and kept that count for the next query, as a stop does, so the
     * bind's query replaces the work, expedited, rather than append a run behind it.
     *
     * - Given: a run of hold work an earlier process left, attached by hand, its work never reset, and an upload saved
     *   in progress with no client
     * - When:
     *    - the bind wait ends, the run is cancelled, not stopped, before its worker returns, then a client registers
     * - Then:
     *    - the cancellation asked nothing; the bind's one query replaced the work, expedited, with one due now and no
     *      attempt counted
     */
    @Test
    fun `a client registered after a cancellation of a run let go to retry, before the work's reset, replaces it`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            engine.store.seed(savedUpload(source()))
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val started = checkNotNull(engine.fake.work.startDue(photos))
            val run = HoldRun(started.id, photos, attempt = 0)
            engine.coordinator.attachHold(run) shouldBe true
            runCurrent()

            // When
            advanceTimeBy(10_000)
            runCurrent()
            run.outcome.await() shouldBe HoldOutcome.RETRY
            engine.coordinator.detachHold(run, stopped = false, retried = false, stopReason = null, cancelled = true)
            runCurrent()
            val queriedAtTheCancellation = engine.fake.queries.size
            engine.register(testContext())
            runCurrent()

            // Then
            queriedAtTheCancellation shouldBe 0
            engine.fake.queries shouldHaveSize 1
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.work.infos(photos).single().run {
                id shouldNotBe started.id
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 0
            }
        }

    /**
     * A client registered after a run was let go to retry, which WorkManager then stops before its worker returns:
     * the stop's query replaces the work, not expedited, as after any stop, and the run let go to retry holds back no
     * later query, so a persisted submit then asks again.
     *
     * - Given: a run of hold work an earlier process left, attached by hand, and an upload saved in progress with no
     *   client
     * - When:
     *    - the bind wait ends, a client registers, WorkManager stops the run, and a persisted transfer is submitted
     * - Then:
     *    - nothing was asked before the stop; the stop's query replaced the work, not expedited, with none left let go
     *      to retry, and the submit asked once more, finding the new work due
     */
    @Test
    fun `a client bound before a stop of a run let go to retry has the stop replace the work, then a submit asks`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            engine.store.seed(savedUpload(source()))
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val started = checkNotNull(engine.fake.work.startDue(photos))
            val run = HoldRun(started.id, photos, attempt = 0)
            engine.coordinator.attachHold(run) shouldBe true
            runCurrent()

            // When
            advanceTimeBy(10_000)
            runCurrent()
            run.outcome.await() shouldBe HoldOutcome.RETRY
            engine.register(testContext())
            runCurrent()
            val queriedBeforeTheStop = engine.fake.queries.size
            engine.coordinator.detachHold(run, stopped = true, retried = false, stopReason = null)
            runCurrent()
            val afterTheStop = engine.coordinator.snapshot().hold
            val enqueuedByTheStop = engine.enqueued()
            engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
            runCurrent()

            // Then
            queriedBeforeTheStop shouldBe 0
            afterTheStop.retrying.shouldBeEmpty()
            enqueuedByTheStop shouldBe listOf(REPLACE to false)
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to false)
        }

    /**
     * A client registered just after a run let go to retry detached, before WorkManager has reset the run's work,
     * which then still reads RUNNING at the run's count: the bind's query takes the run's count from its detach, so it
     * replaces the work, expedited, rather than append a run behind the backoff.
     *
     * - Given: a run of hold work an earlier process left, attached by hand, its work never reset, and an upload saved
     *   in progress with no client
     * - When:
     *    - the bind wait ends, the worker returns retry and detaches, and a client then registers
     * - Then:
     *    - the detach asked nothing and left the machine idle; the bind's one query replaced the work, expedited, with
     *      one due now and no attempt counted
     */
    @Test
    fun `a client registered after a retried run's detach, before WorkManager resets the work, replaces it`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            engine.store.seed(savedUpload(source()))
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val started = checkNotNull(engine.fake.work.startDue(photos))
            val run = HoldRun(started.id, photos, attempt = 0)
            engine.coordinator.attachHold(run) shouldBe true
            runCurrent()

            // When
            advanceTimeBy(10_000)
            runCurrent()
            run.outcome.await() shouldBe HoldOutcome.RETRY
            engine.coordinator.detachHold(run, stopped = false, retried = true, stopReason = null)
            runCurrent()
            val afterTheDetach = engine.coordinator.snapshot().hold
            val queriedAtTheDetach = engine.fake.queries.size
            engine.register(testContext())
            runCurrent()

            // Then
            queriedAtTheDetach shouldBe 0
            afterTheDetach.mode shouldBe IDLE
            afterTheDetach.wanted shouldBe false
            engine.fake.queries shouldHaveSize 1
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.work.infos(photos).single().run {
                id shouldNotBe started.id
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 0
            }
        }

    /**
     * A persisted submit after a run retried for a store out of reach: its reload of the store holds the hold back
     * until the load answers, and then the hold rises with no transition of its own; the machine, idle since the
     * retried run detached, asks, and the query replaces the backed-off work, expedited, so the transfer isn't left
     * behind the backoff once the app is hidden.
     *
     * - Given: a store whose file can't be opened, and hold work WorkManager kept, whose run retried at once
     * - When:
     *    - 1 s later a persisted transfer is submitted, its store still out of reach
     * - Then:
     *    - the retried run left the machine idle; one query replaced the work, expedited, with one due now
     */
    @Test
    fun `a persisted submit after a retry for a store out of reach asks once its reload answers, replacing the work`() =
        engineTest(
            store = RecordingTransferStore(failing = { it == "open" }),
            holds = true,
            storeExists = { true }
        ) { engine ->
            // Given
            val work = engine.fake.work.enqueue(photos, REPLACE, expedited = false)
            engine.fake.start()
            runCurrent()
            val afterTheRetry = engine.coordinator.snapshot().hold

            // When
            advanceTimeBy(1_000)
            engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
            runCurrent()

            // Then
            afterTheRetry.runs.shouldBeEmpty()
            afterTheRetry.mode shouldBe IDLE
            engine.coordinator.snapshot().reattach.shouldBeInstanceOf<Reattach.OutOfReach>()
            engine.fake.queries shouldHaveSize 1
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.work.infos(photos).single().run {
                id shouldNotBe work.id
                nextRunInMs shouldBe 0L
            }
        }

    /**
     * A store whose native library can't load is out of reach at every open, but with no store file nothing an
     * earlier launch saved can wait in it: its run isn't let go to retry, and ends idle once nothing has been runnable
     * for 5 s, so WorkManager doesn't restart the app for it for ever. With a store file, which may hold saved
     * transfers, the run retries at once (§5.9).
     *
     * - Given: for each, hold work WorkManager kept, and a real SQLite store whose driver can't load, with no store
     *   file, then with one
     * - When:
     *    - WorkManager starts the run, and 5 s pass
     * - Then:
     *    - with no file, the work SUCCEEDED; with one, the run retried at once, its work backing off
     */
    @Test
    fun `a store whose native library can't load ends the run idle with no store file, and retries with one`() =
        runTest(timeout = 20.seconds) {
            val noLibrary = object : SQLiteDriver {
                override fun open(fileName: String): SQLiteConnection =
                    throw UnsatisfiedLinkError("no sqliteJni in java.library.path")
            }
            listOf(false to SUCCEEDED, true to ENQUEUED).forEach { (filed, state) ->
                // Given
                val directory = folder.newFolder()
                if (filed) location(directory).storeFile.writeBytes(ByteArray(0))
                val engine = EngineHarness(
                    testScheduler,
                    stores = { scope, lane ->
                        SQLiteTransferStore(scope, { directory }, lane, clock, environment.logger, driver = noLibrary)
                    },
                    holds = true,
                    storeExists = { scope -> location(directory, scope).storeFile.isFile }
                )
                engine.running {
                    engine.leftHoldWork()

                    // When
                    engine.fake.start()
                    runCurrent()
                    advanceTimeBy(5_000)
                    runCurrent()

                    // Then
                    withClue(filed) {
                        engine.coordinator.snapshot().reattach.shouldBeInstanceOf<Reattach.OutOfReach>()
                        engine.fake.work.infos(photos).single().state shouldBe state
                    }
                }
            }
        }

    /**
     * A transfer that waits for a client counts for the hold only while a run is in its bind wait, so a stop 3 s into
     * the wait leaves nothing runnable: the stop's query leaves the work's backoff standing, as §5.10 step 6's ladder
     * needs, where a REPLACE would restart it, and the hold falls at its answer. The wait ends with no run, so no end
     * is logged. A client registered later binds the transfer, and its query replaces the work, expedited.
     *
     * - Given: hold work an earlier process left, which WorkManager starts, and an upload saved in progress with no
     *   client
     * - When:
     *    - WorkManager stops the run 3 s in, and a client registers 8 s later, past the wait's end
     * - Then:
     *    - right after the stop the hold had fallen, its query had enqueued nothing, and the work was ENQUEUED,
     *      backing off; the wait's end logged nothing; the bind's query replaced the work, expedited
     */
    @Test
    fun `a stop in the bind wait leaves the work's backoff, and the hold falls, until a client's bind replaces it`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            engine.store.seed(savedUpload(source()))
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val run = engine.fake.start()
            runCurrent()

            // When
            advanceTimeBy(3_000)
            engine.fake.stop(run)
            runCurrent()
            val afterTheStop = engine.coordinator.snapshot().hold
            val queriedAtTheStop = engine.fake.queries.size
            val backingOff = engine.fake.work.infos(photos).single()
            advanceTimeBy(7_000)
            runCurrent()
            advanceTimeBy(1_000)
            engine.register(testContext())
            runCurrent()

            // Then
            afterTheStop.runs.shouldBeEmpty()
            afterTheStop.wanted shouldBe false
            afterTheStop.mode shouldBe IDLE
            queriedAtTheStop shouldBe 1
            backingOff.state shouldBe ENQUEUED
            backingOff.nextRunInMs shouldBe 27_000L
            engine.logger.messages.none { "so its hold run" in it.second } shouldBe true
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to true)
        }

    /**
     * A client registered just after a stop in the bind wait, before WorkManager has reset the stopped run's work,
     * which still reads RUNNING at the run's count: the stop's query left the work and kept that count, so the bind's
     * query replaces the work, expedited, rather than append a run behind it.
     *
     * - Given: a run of hold work an earlier process left, attached by hand, its work never reset, and an upload saved
     *   in progress with no client
     * - When:
     *    - WorkManager stops the run 3 s in, and a client then registers
     * - Then:
     *    - the stop's query enqueued nothing; the bind's replaced the work, expedited, with no attempt counted
     */
    @Test
    fun `a client registered just after a stop in the bind wait, before WorkManager resets the work, replaces it`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.leftHoldWork()
            engine.store.seed(savedUpload(source()))
            engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
            val started = checkNotNull(engine.fake.work.startDue(photos))
            val run = HoldRun(started.id, photos, attempt = 0)
            engine.coordinator.attachHold(run) shouldBe true
            runCurrent()

            // When
            advanceTimeBy(3_000)
            runCurrent()
            engine.coordinator.detachHold(run, stopped = true, retried = false, stopReason = null)
            runCurrent()
            val enqueuedAtTheStop = engine.enqueued()
            engine.register(testContext())
            runCurrent()

            // Then
            enqueuedAtTheStop.shouldBeEmpty()
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.work.infos(photos).single().run {
                id shouldNotBe started.id
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 0
            }
        }

    /**
     * A stop that leaves nothing runnable keeps its query for the app's cancel (D53): the app's cancelAllWork stops a
     * run attached while a visible process's transfer, which isn't persisted, wants no hold, and the query finds the
     * work cancelled, so the hold falls with the cancel respected. Going hidden then raises the hold with no runnable
     * transition, which asks nothing; a client's bind is one, and its query replaces the work.
     *
     * - Given: a visible process with a waiting transfer that isn't persisted, and a run of hold work an earlier
     *   process left, attached with nothing else runnable
     * - When:
     *    - 3 s in, within the 5 s debounce, the app cancels all work, which stops the run; the process is then hidden,
     *      and a client registers
     * - Then:
     *    - the stop's query found the work cancelled: the hold fell, the cancel respected and nothing enqueued; hidden,
     *      the hold rose and asked nothing; the bind's query replaced the work, expedited
     */
    @Test
    fun `the app's cancel at a stop that leaves nothing runnable is respected until a runnable transition`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 1))
            engine.submit(engine.machine(startsAttempt = false))
            engine.leftHoldWork()
            engine.fake.start()
            runCurrent()

            // When
            advanceTimeBy(3_000)
            engine.fake.cancelByApp()
            runCurrent()
            val afterTheCancel = engine.coordinator.snapshot().hold
            val cancelled = engine.fake.work.infos(photos).single().state
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            runCurrent()
            val hidden = engine.coordinator.snapshot().hold
            val queriedWhileHidden = engine.fake.queries.size
            val enqueuedWhileHidden = engine.enqueued()
            engine.register(testContext())
            runCurrent()

            // Then
            cancelled shouldBe CANCELLED
            afterTheCancel.mode shouldBe CANCELLED_BY_APP
            afterTheCancel.wanted shouldBe false
            hidden.mode shouldBe CANCELLED_BY_APP
            hidden.wanted shouldBe true
            queriedWhileHidden shouldBe 1
            enqueuedWhileHidden.shouldBeEmpty()
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.work.infos(photos).single().state shouldBe ENQUEUED
        }

    /**
     * The app's cancel then prune at such a stop is respected too: the stop's query finds no work at all, which after
     * a stop only the app's cancel and prune leave (the gate 0c follow-up's row), until a runnable transition.
     *
     * - Given: as above
     * - When:
     *    - 3 s in the app cancels all work, which stops the run, and prunes it before the stop's query reads; the
     *      process is then hidden, and a client registers
     * - Then:
     *    - the hold fell with the cancel respected; hidden, it asked nothing; the bind's query enqueued the work anew
     */
    @Test
    fun `the app's cancel and prune at a stop that leaves nothing runnable is respected until a runnable transition`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 1))
            engine.submit(engine.machine(startsAttempt = false))
            engine.leftHoldWork()
            engine.fake.start()
            runCurrent()

            // When
            advanceTimeBy(3_000)
            engine.fake.cancelByApp()
            engine.fake.work.prune()
            runCurrent()
            val afterTheCancel = engine.coordinator.snapshot().hold
            val pruned = engine.fake.work.infos(photos)
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            runCurrent()
            val hidden = engine.coordinator.snapshot().hold
            val queriedWhileHidden = engine.fake.queries.size
            engine.register(testContext())
            runCurrent()

            // Then
            pruned.shouldBeEmpty()
            afterTheCancel.mode shouldBe CANCELLED_BY_APP
            afterTheCancel.wanted shouldBe false
            hidden.mode shouldBe CANCELLED_BY_APP
            queriedWhileHidden shouldBe 1
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.work.infos(photos).single().state shouldBe ENQUEUED
        }

    /**
     * A query in flight across a whole run, read before WorkManager started it, answers only once the run, let go to
     * retry for a store out of reach, has detached with the hold risen again: the detach asks as a detach, so that
     * answer is dropped, and a new query, with the run's count, finds the work backing off and replaces it, expedited.
     *
     * - Given: a hidden process whose store file can't be opened, hold work an earlier process left, and a hidden
     *   transfer that isn't persisted, whose query is held
     * - When:
     *    - that transfer is cancelled; WorkManager starts the work, whose run attaches and is let go to retry once its
     *      load can't reach the store; another such transfer starts; the run's worker returns retry and it detaches;
     *      then the held query answers
     * - Then:
     *    - the run was let go to retry and nothing else was asked meanwhile; after the answer a second query replaced
     *      the work, expedited
     */
    @Test
    fun `a retried run's detach during a query drops the query's answer, so the next one replaces the work`() =
        engineTest(
            store = RecordingTransferStore(failing = { it == "open" }),
            holds = true,
            storeExists = { true }
        ) { engine ->
            // Given
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            engine.leftHoldWork()
            val answer = CompletableDeferred<Unit>()
            engine.fake.queryGate = answer
            val first = engine.submit(engine.machine(startsAttempt = false))
            runCurrent()

            // When
            first.operation.cancel()
            runCurrent()
            val started = checkNotNull(engine.fake.work.startDue(photos))
            val run = HoldRun(started.id, photos, attempt = 0)
            engine.coordinator.attachHold(run) shouldBe true
            runCurrent()
            val outcome = run.outcome.await()
            engine.submit(engine.machine(startsAttempt = false))
            runCurrent()
            engine.fake.work.ended(started, HoldResult.RETRY)
            engine.coordinator.detachHold(run, stopped = false, retried = true, stopReason = null)
            runCurrent()
            val queriedBeforeTheAnswer = engine.fake.queries.size
            engine.fake.queryGate = null
            answer.complete(Unit)
            runCurrent()

            // Then
            outcome shouldBe HoldOutcome.RETRY
            queriedBeforeTheAnswer shouldBe 1
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to true)
        }

    /**
     * The same race with the rise after the detach: the run's let-go dropped the hold, so the detach asks nothing, but
     * it still marks the query in flight, whose answer, read before the run ended, the rise then drops; a new query,
     * with the run's count, finds the work backing off and replaces it, expedited, whether the held answer read the
     * work due or RUNNING.
     *
     * - Given: for each of the two reads, a hidden process whose store file can't be opened, hold work an earlier
     *   process left, which WorkManager starts before the query when it reads RUNNING, and a hidden transfer that
     *   isn't persisted, whose query is held
     * - When:
     *    - that transfer is cancelled; the work's run attaches and is let go to retry once its load can't reach the
     *      store; its worker returns retry and it detaches, the hold unwanted; another such transfer starts; then the
     *      held query answers
     * - Then:
     *    - the detach found the hold unwanted, and nothing else was asked before the answer; after it a second query
     *      replaced the work, expedited
     */
    @Test
    fun `a retried run's unwanted detach during a query has a rise after it drop the query's answer, too`() =
        runTest(timeout = 20.seconds) {
            listOf("due" to false, "running" to true).forEach { (read, startedFirst) ->
                val engine = EngineHarness(
                    testScheduler,
                    RecordingTransferStore(failing = { it == "open" }),
                    holds = true,
                    storeExists = { true }
                )
                engine.running {
                    // Given
                    engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
                    engine.leftHoldWork()
                    val startedBefore = if (startedFirst) engine.fake.work.startDue(photos) else null
                    val answer = CompletableDeferred<Unit>()
                    engine.fake.queryGate = answer
                    val first = engine.submit(engine.machine(startsAttempt = false))
                    runCurrent()

                    // When
                    first.operation.cancel()
                    runCurrent()
                    val started = startedBefore ?: checkNotNull(engine.fake.work.startDue(photos))
                    val run = HoldRun(started.id, photos, attempt = 0)
                    engine.coordinator.attachHold(run) shouldBe true
                    runCurrent()
                    val outcome = run.outcome.await()
                    engine.fake.work.ended(started, HoldResult.RETRY)
                    engine.coordinator.detachHold(run, stopped = false, retried = true, stopReason = null)
                    runCurrent()
                    val atTheDetach = engine.coordinator.snapshot().hold
                    engine.submit(engine.machine(startsAttempt = false))
                    runCurrent()
                    val queriedBeforeTheAnswer = engine.fake.queries.size
                    engine.fake.queryGate = null
                    answer.complete(Unit)
                    runCurrent()

                    // Then
                    withClue(read) {
                        outcome shouldBe HoldOutcome.RETRY
                        atTheDetach.wanted shouldBe false
                        queriedBeforeTheAnswer shouldBe 1
                        engine.fake.queries shouldHaveSize 2
                        engine.enqueued() shouldBe listOf(REPLACE to true)
                    }
                }
            }
        }

    /**
     * WorkManager's stop of a run let go to retry, the hold unwanted, during a query read before the run: the stop
     * asks nothing and keeps its count, and marks the query, so a rise before its answer drops it, and a new query
     * replaces the work backing off, expedited, as after a stop while unwanted.
     *
     * - Given: a hidden process whose store file can't be opened, hold work an earlier process left, and a hidden
     *   transfer that isn't persisted, whose query is held
     * - When:
     *    - that transfer is cancelled; WorkManager starts the work, whose run attaches and is let go to retry; it
     *      stops the run before its worker returns, and resets its work; another such transfer starts; then the held
     *      query answers
     * - Then:
     *    - the stop asked nothing; after the answer a second query replaced the work, expedited
     */
    @Test
    fun `a stop of a run let go to retry during a query, the hold unwanted, has a later rise drop the answer`() =
        engineTest(
            store = RecordingTransferStore(failing = { it == "open" }),
            holds = true,
            storeExists = { true }
        ) { engine ->
            // Given
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            engine.leftHoldWork()
            val answer = CompletableDeferred<Unit>()
            engine.fake.queryGate = answer
            val first = engine.submit(engine.machine(startsAttempt = false))
            runCurrent()

            // When
            first.operation.cancel()
            runCurrent()
            val started = checkNotNull(engine.fake.work.startDue(photos))
            val run = HoldRun(started.id, photos, attempt = 0)
            engine.coordinator.attachHold(run) shouldBe true
            runCurrent()
            val outcome = run.outcome.await()
            engine.fake.work.ended(started, null)
            engine.coordinator.detachHold(run, stopped = true, retried = false, stopReason = null)
            runCurrent()
            val queriedAtTheStop = engine.fake.queries.size
            engine.submit(engine.machine(startsAttempt = false))
            runCurrent()
            engine.fake.queryGate = null
            answer.complete(Unit)
            runCurrent()

            // Then
            outcome shouldBe HoldOutcome.RETRY
            queriedAtTheStop shouldBe 1
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to true)
        }

    /**
     * A query in flight at a retried run's detach while the hold is unwanted, which answers with no rise since: the
     * answer is dropped and nothing is asked again, so the run's count waits for the next rise, whose query replaces
     * the work, expedited, though WorkManager hasn't reset it.
     *
     * - Given: a hidden process whose store file can't be opened, hold work an earlier process left, which WorkManager
     *   starts and never resets, and a hidden transfer that isn't persisted, whose query is held
     * - When:
     *    - that transfer is cancelled; the work's run attaches, is let go to retry and detaches; the held query
     *      answers; then another such transfer starts
     * - Then:
     *    - the answer asked nothing and left the machine idle; the rise's query, the second, replaced the work,
     *      expedited, with no attempt counted
     */
    @Test
    fun `a query answering after a retried run's unwanted detach asks nothing, so a rise asks with the run's count`() =
        engineTest(
            store = RecordingTransferStore(failing = { it == "open" }),
            holds = true,
            storeExists = { true }
        ) { engine ->
            // Given
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            engine.leftHoldWork()
            val started = checkNotNull(engine.fake.work.startDue(photos))
            val answer = CompletableDeferred<Unit>()
            engine.fake.queryGate = answer
            val first = engine.submit(engine.machine(startsAttempt = false))
            runCurrent()

            // When
            first.operation.cancel()
            runCurrent()
            val run = HoldRun(started.id, photos, attempt = 0)
            engine.coordinator.attachHold(run) shouldBe true
            runCurrent()
            run.outcome.await() shouldBe HoldOutcome.RETRY
            engine.coordinator.detachHold(run, stopped = false, retried = true, stopReason = null)
            runCurrent()
            engine.fake.queryGate = null
            answer.complete(Unit)
            runCurrent()
            val afterTheAnswer = engine.coordinator.snapshot().hold
            val queriedAfterTheAnswer = engine.fake.queries.size
            engine.submit(engine.machine(startsAttempt = false))
            runCurrent()

            // Then
            queriedAfterTheAnswer shouldBe 1
            afterTheAnswer.mode shouldBe IDLE
            afterTheAnswer.wanted shouldBe false
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to true)
            engine.fake.work.infos(photos).single().run {
                id shouldNotBe started.id
                state shouldBe ENQUEUED
                runAttemptCount shouldBe 0
            }
        }

    /**
     * A stop that leaves nothing runnable while a query asked before its run is in flight: the stop drops that query's
     * answer and asks again for both, and its word that nothing is runnable stands over the earlier ask, so the work's
     * backoff is left standing and the hold falls, as with no query in flight.
     *
     * - Given: a hidden process, hold work an earlier process left, and a hidden transfer that isn't persisted, whose
     *   query is held
     * - When:
     *    - the transfer is cancelled; WorkManager starts the work, whose run attaches, and stops it 3 s later, within
     *      the 5 s debounce; then the held query answers
     * - Then:
     *    - a second query found the work backing off and left it; the hold fell, and nothing was enqueued
     */
    @Test
    fun `a stop that leaves nothing runnable during a query asked before its run leaves the work's backoff`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            engine.leftHoldWork()
            val answer = CompletableDeferred<Unit>()
            engine.fake.queryGate = answer
            val first = engine.submit(engine.machine(startsAttempt = false))
            runCurrent()

            // When
            first.operation.cancel()
            runCurrent()
            val run = engine.fake.start()
            runCurrent()
            advanceTimeBy(3_000)
            engine.fake.stop(run)
            runCurrent()
            val queriedBeforeTheAnswer = engine.fake.queries.size
            engine.fake.queryGate = null
            answer.complete(Unit)
            runCurrent()

            // Then
            queriedBeforeTheAnswer shouldBe 1
            engine.fake.queries shouldHaveSize 2
            engine.fake.enqueues.shouldBeEmpty()
            engine.coordinator.snapshot().hold.run {
                mode shouldBe IDLE
                wanted shouldBe false
            }
            engine.fake.work.infos(photos).single().run {
                state shouldBe ENQUEUED
                nextRunInMs shouldBe 27_000L
            }
        }

    /**
     * A stop that leaves nothing runnable while a failed query's re-query is owed: the stop's query takes the owed
     * reasons with it, and the stop's word that nothing is runnable stands over them, so the work's backoff is left
     * standing and the hold falls.
     *
     * - Given: a hidden process, hold work an earlier process left, and a hidden transfer that isn't persisted, whose
     *   query fails, so a re-query is owed in 30 s
     * - When:
     *    - the transfer is cancelled; WorkManager starts the work, whose run attaches, and stops it 3 s later
     * - Then:
     *    - the stop's query, the second, found the work backing off and left it, owing no re-query; the hold fell, and
     *      nothing was enqueued
     */
    @Test
    fun `a stop that leaves nothing runnable while a failed query's re-query is owed leaves the work's backoff`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            engine.leftHoldWork()
            engine.fake.queryFailure = IllegalStateException("The work database is damaged.")
            val first = engine.submit(engine.machine(startsAttempt = false))
            runCurrent()
            val owed = engine.coordinator.snapshot().hold.retryAt

            // When
            first.operation.cancel()
            runCurrent()
            val run = engine.fake.start()
            runCurrent()
            advanceTimeBy(3_000)
            engine.fake.stop(run)
            runCurrent()

            // Then
            owed shouldBe 30_000_000_000L
            engine.fake.queries shouldHaveSize 2
            engine.fake.enqueues.shouldBeEmpty()
            engine.coordinator.snapshot().hold.run {
                wanted shouldBe false
                retryAt.shouldBeNull()
            }
            engine.fake.work.infos(photos).single().run {
                state shouldBe ENQUEUED
                nextRunInMs shouldBe 27_000L
            }
        }

    /**
     * A runnable transition during the query of a stop that left nothing runnable, asked after the stop, says
     * something may run again: the answer stands for both, as for any transition during a query, so the stop's
     * REPLACE of the backed-off work, not expedited, is made at once.
     *
     * - Given: a hidden process, hold work an earlier process left, and a hidden transfer that isn't persisted, which
     *   is cancelled once its query has found the work due
     * - When:
     *    - WorkManager starts the work, whose run attaches, and stops it 3 s later, its query held; another hidden
     *      transfer is submitted, then the query answers
     * - Then:
     *    - the submit's ask waited for the answer, which replaced the work, not expedited, with no other query
     */
    @Test
    fun `a transition during the query of a stop that leaves nothing runnable lets the answer stand for both`() =
        engineTest(holds = true) { engine ->
            // Given
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            engine.leftHoldWork()
            val first = engine.submit(engine.machine(startsAttempt = false))
            runCurrent()
            first.operation.cancel()
            runCurrent()

            // When
            val run = engine.fake.start()
            runCurrent()
            advanceTimeBy(3_000)
            val answer = CompletableDeferred<Unit>()
            engine.fake.queryGate = answer
            engine.fake.stop(run)
            runCurrent()
            engine.submit(engine.machine(startsAttempt = false))
            runCurrent()
            val waited = engine.coordinator.snapshot().hold.recheck
            engine.fake.queryGate = null
            answer.complete(Unit)
            runCurrent()

            // Then
            waited shouldBe true
            engine.fake.queries shouldHaveSize 2
            engine.enqueued() shouldBe listOf(REPLACE to false)
        }

    /**
     * A load that can't reach the store, whose check for the store's file then throws, as one the platform refuses:
     * the file counts as there, since something saved may wait in it, so the run retries at once (§5.9).
     *
     * - Given: hold work WorkManager kept, a store whose file can't be opened, and a check for that file that throws
     * - When:
     *    - WorkManager starts the run
     * - Then:
     *    - its load found the store out of reach, and the run retried at once, its work backing off 30 s
     */
    @Test
    fun `a run whose load can't reach the store retries at once, though its check for the store's file throws`() =
        engineTest(
            store = RecordingTransferStore(failing = { it == "open" }),
            holds = true,
            storeExists = { throw SecurityException("/data/user/0/com.example/no_backup is denied") }
        ) { engine ->
            // Given
            engine.leftHoldWork()

            // When
            engine.fake.start()
            runCurrent()

            // Then
            engine.coordinator.snapshot().reattach.shouldBeInstanceOf<Reattach.OutOfReach>()
            engine.fake.runningIds.shouldBeEmpty()
            engine.fake.work.infos(photos).single().run {
                state shouldBe ENQUEUED
                nextRunInMs shouldBe 30_000L
            }
        }
}
