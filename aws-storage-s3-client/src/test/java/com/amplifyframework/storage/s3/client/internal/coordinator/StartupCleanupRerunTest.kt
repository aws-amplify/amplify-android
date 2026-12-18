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

import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.S3StallTimeout
import com.amplifyframework.storage.s3.client.S3TransferState
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.CANCELLED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.COMPLETED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.FAILED
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.IN_PROGRESS
import com.amplifyframework.storage.s3.client.internal.store.TransferStatus.PAUSED
import com.amplifyframework.storage.s3.client.support.DAY_NANOS
import com.amplifyframework.storage.s3.client.support.EPOCH_MS
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.TestTransferMachine
import com.amplifyframework.storage.s3.client.support.abortsSent
import com.amplifyframework.storage.s3.client.support.days
import com.amplifyframework.storage.s3.client.support.earlierRecord
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.record
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.startCleanup
import com.amplifyframework.storage.s3.client.support.testContext
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.uploadRecord
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeSuccess
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Startup cleanup's re-runs (§5.18, §5.19): every 24 h of process life while the store has records, on the one wake,
 * each from a new read of the store, with the 7-day rules by the wall clock (D52). Virtual time, a settable wall
 * offset.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartupCleanupRerunTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    // Moves virtual time on by [nanos], and runs what is due then.
    private fun TestScope.advanceNanos(nanos: Long) {
        advanceTimeBy(nanos / 1_000_000)
        runCurrent()
    }

    @Test
    fun `the cleanup runs again 24 h of process life later, from a new read, by the wall clock`() = engineTest(
        cleanupInterval = DAY_NANOS
    ) { engine ->
        // Given: results no list had, 6 and 4 days old
        engine.store.seed(
            earlierRecord("six", status = COMPLETED, ageMs = days(6)),
            earlierRecord("four", status = COMPLETED, ageMs = days(4))
        )

        // When: the first run, then a clock set 2 days ahead, and a day of process life less a millisecond
        engine.startCleanup()
        runCurrent()
        val first = engine.coordinator.snapshot()
        engine.clock.wallOffsetMs = days(2)
        advanceNanos(DAY_NANOS - 1_000_000)

        // Then: the first run kept both and set the next for 24 h on, which the coordinator's wake sleeps for; nothing
        // ran since, the clock change included
        first.cleanup.nextRunAt shouldBe DAY_NANOS
        first.wakeDeadline shouldBe DAY_NANOS
        engine.store.writes.shouldBeEmpty()
        engine.store.log.count { it == "load" } shouldBe 1

        // When: the day is up
        advanceNanos(1_000_000)

        // Then: a second read, which found the first result 9 days old by the wall clock and deleted it, and the second
        // exactly 7 days old, which stays; the next run is a day on
        engine.store.log.count { it == "load" } shouldBe 2
        engine.store.writes shouldBe listOf("delete-all six")
        engine.store.record("four").shouldNotBeNull()
        engine.coordinator.snapshot().cleanup.nextRunAt shouldBe 2 * DAY_NANOS
    }

    @Test
    fun `a re-run sends a failed abort again, and gives it up once it has failed for 7 days`() = engineTest(
        cleanupInterval = DAY_NANOS
    ) { engine ->
        // Given: a delivered record of a multipart upload last written six and a half days ago, whose aborts fail
        engine.store.seed(
            earlierRecord(
                "failed",
                status = FAILED,
                delivered = true,
                ageMs = days(6) + days(1) / 2,
                uploadId = "mpu-1"
            )
        )
        engine.transport.script(
            ABORT,
            throwing(s3Failure(403, "InvalidAccessKeyId")),
            throwing(s3Failure(403, "InvalidAccessKeyId"))
        )

        // When: the first run, and a day later the second
        engine.startCleanup()
        runCurrent()
        val afterFirst = engine.store.record("failed")
        advanceNanos(DAY_NANOS)

        // Then: the first kept it for a later run; the second sent the abort again and, its record now 7 and a half
        // days old, gave it up
        afterFirst.shouldNotBeNull().uploadId shouldBe "mpu-1"
        engine.transport.abortsSent shouldBe listOf("mpu-1", "mpu-1")
        engine.store.record("failed").shouldBeNull()
    }

    @Test
    fun `a result whose abort cleared still ages from its terminal write`() = engineTest(
        cleanupInterval = DAY_NANOS
    ) { engine ->
        // Given: a cancelled multipart upload's result, no list had it, last written six and a half days ago, whose
        // abort S3 clears
        engine.store.seed(
            earlierRecord("cancelled", status = CANCELLED, ageMs = days(6) + days(1) / 2, uploadId = "mpu-1")
        )
        engine.transport.script(ABORT, returning(Unit))

        // When: the first run, and a day later the second
        engine.startCleanup()
        runCurrent()
        val afterFirst = engine.store.record("cancelled")
        advanceNanos(DAY_NANOS)

        // Then: the first dropped its upload ID and kept its date; the second found it 7 and a half days old
        afterFirst.shouldNotBeNull().run {
            uploadId.shouldBeNull()
            updatedAtMs shouldBe EPOCH_MS - days(6) - days(1) / 2
        }
        engine.store.record("cancelled").shouldBeNull()
        engine.store.writes shouldBe listOf("upsert cancelled 4 cancelled", "delete-all cancelled")
    }

    @Test
    fun `an abort that waited behind the gate across a re-run goes with its record once stale, not kept`() = engineTest(
        cleanupInterval = DAY_NANOS,
        gate = { RunGate(GrantState(visible = false, holdAttached = false, epoch = 0), usable) }
    ) { engine ->
        // Given: a hidden process with no hold run, and a cancelled multipart upload's result no list had, last
        // written six and a half days ago, whose abort S3 clears
        engine.store.seed(
            earlierRecord("cancelled", status = CANCELLED, ageMs = days(6) + days(1) / 2, uploadId = "mpu-1")
        )
        engine.transport.script(ABORT, returning(Unit))

        // When: the cleanup starts, a day of process life goes by, and then the process becomes visible
        engine.startCleanup()
        runCurrent()
        advanceNanos(DAY_NANOS)
        val waited = engine.coordinator.snapshot().cleanup
        engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
        runCurrent()

        // Then: the re-run read the record 7 and a half days old while its abort still waited (G1); once S3 cleared
        // it, the record went, as a stale result does, rather than lose its upload ID and stay a day more
        engine.store.log.count { it == "load" } shouldBe 2
        waited.queuedAborts shouldBe listOf("mpu-1")
        engine.transport.abortsSent shouldBe listOf("mpu-1")
        engine.store.writes shouldBe listOf("delete-all cancelled")
    }

    @Test
    fun `an abort that ends while a re-run's read is out isn't sent again from that read`() = engineTest(
        cleanupInterval = DAY_NANOS,
        gate = { RunGate(GrantState(visible = false, holdAttached = false, epoch = 0), usable) }
    ) { engine ->
        // Given: a hidden process with no hold run, and a cancelled multipart upload's result no list had, 3 days old,
        // whose abort waits behind the gate; S3 answers it only once the test lets it, and would refuse a second
        engine.store.seed(earlierRecord("cancelled", status = CANCELLED, ageMs = days(3), uploadId = "mpu-1"))
        val answered = CompletableDeferred<Unit>()
        engine.transport.script(ABORT, waitsFor(answered, returning(Unit)), throwing(s3Failure(403, "AccessDenied")))
        engine.startCleanup()
        runCurrent()

        // When: just before the re-run the process becomes visible, so the abort goes, and the re-run's read is held
        advanceNanos(DAY_NANOS - 1_000_000)
        engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
        runCurrent()
        val read = CompletableDeferred<Unit>()
        engine.store.holding = { line -> read.takeIf { line == "load" } }
        advanceNanos(1_000_000)

        // And: S3 clears the abort while the read is out, and the read then returns the record as it was before
        answered.complete(Unit)
        runCurrent()
        read.complete(Unit)
        runCurrent()

        // Then: the abort went once: the read, older than the settle's write, sent none again, and nothing warned
        engine.store.log.count { it == "load" } shouldBe 2
        engine.transport.abortsSent shouldBe listOf("mpu-1")
        engine.logger.messages.filter { it.first == LogLevel.Warn }.shouldBeEmpty()
        engine.store.record("cancelled").shouldNotBeNull().uploadId.shouldBeNull()
    }

    @Test
    fun `an abort that ends while a re-run waits for a context isn't sent again when a client binds`() = engineTest(
        cleanupInterval = DAY_NANOS
    ) { engine ->
        // Given: a cancelled multipart upload's result no list had, 3 days old, cleaned up with a client's context that
        // closes while the abort runs; S3 answers it only once the test lets it, and would refuse a second
        engine.store.seed(earlierRecord("cancelled", status = CANCELLED, ageMs = days(3), uploadId = "mpu-1"))
        val answered = CompletableDeferred<Unit>()
        engine.transport.script(ABORT, waitsFor(answered, returning(Unit)), throwing(s3Failure(403, "AccessDenied")))
        engine.coordinator.warmStart()
        runCurrent()
        val client = testContext()
        engine.coordinator.bind(client)
        runCurrent()
        val sent = engine.transport.abortsSent
        // Its abort holds a user of it, but no run takes a closed context.
        client.close()

        // When: the re-run reads the store with no context available; then S3 clears the abort, and a client binds
        advanceNanos(DAY_NANOS)
        val waiting = engine.coordinator.snapshot().cleanup.phase
        answered.complete(Unit)
        runCurrent()
        engine.coordinator.bind(engine.context)
        runCurrent()

        // Then: the run the bind started went from the read, older than the settle's write, and sent no abort again,
        // and nothing warned
        sent shouldBe listOf("mpu-1")
        waiting shouldBe "Due"
        engine.transport.abortsSent shouldBe listOf("mpu-1")
        engine.logger.messages.filter { it.first == LogLevel.Warn }.shouldBeEmpty()
        engine.store.record("cancelled").shouldNotBeNull().uploadId.shouldBeNull()
        engine.coordinator.snapshot().cleanup.phase shouldBe "Done"
    }

    @Test
    fun `a delivered record's abort that ends while a re-run's read is out isn't sent again from that read`() =
        engineTest(
            cleanupInterval = DAY_NANOS,
            gate = { RunGate(GrantState(visible = false, holdAttached = false, epoch = 0), usable) }
        ) { engine ->
            // Given: a hidden process with no hold run, and a cancelled multipart upload's record, 3 days old and
            // delivered, so no list keeps it, whose abort waits behind the gate; S3 answers it only once the test lets
            // it, and would refuse a second
            engine.store.seed(
                earlierRecord("cancelled", status = CANCELLED, ageMs = days(3), delivered = true, uploadId = "mpu-1")
            )
            val answered = CompletableDeferred<Unit>()
            engine.transport.script(
                ABORT,
                waitsFor(answered, returning(Unit)),
                throwing(s3Failure(403, "AccessDenied"))
            )
            engine.startCleanup()
            runCurrent()

            // When: just before the re-run the process becomes visible, so the abort goes, and the re-run's read is
            // held; S3 clears the abort while the read is out, and the read then returns the record as it was before
            advanceNanos(DAY_NANOS - 1_000_000)
            engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
            runCurrent()
            val read = CompletableDeferred<Unit>()
            engine.store.holding = { line -> read.takeIf { line == "load" } }
            advanceNanos(1_000_000)
            answered.complete(Unit)
            runCurrent()
            read.complete(Unit)
            runCurrent()

            // Then: the abort went once and its settle deleted the record once: the read, older than that delete, sent
            // none again, and nothing warned
            engine.store.log.count { it == "load" } shouldBe 2
            engine.transport.abortsSent shouldBe listOf("mpu-1")
            engine.store.writes shouldBe listOf("delete-all cancelled")
            engine.logger.messages.filter { it.first == LogLevel.Warn }.shouldBeEmpty()
        }

    @Test
    fun `a delivered record's abort that ends while a re-run waits for a context isn't sent again at a bind`() =
        engineTest(cleanupInterval = DAY_NANOS) { engine ->
            // Given: a cancelled multipart upload's record, 3 days old and delivered, so no list keeps it, cleaned up
            // with a client's context that closes while the abort runs; S3 answers it only once the test lets it, and
            // would refuse a second
            engine.store.seed(
                earlierRecord("cancelled", status = CANCELLED, ageMs = days(3), delivered = true, uploadId = "mpu-1")
            )
            val answered = CompletableDeferred<Unit>()
            engine.transport.script(
                ABORT,
                waitsFor(answered, returning(Unit)),
                throwing(s3Failure(403, "AccessDenied"))
            )
            engine.coordinator.warmStart()
            runCurrent()
            val client = testContext()
            engine.coordinator.bind(client)
            runCurrent()
            val sent = engine.transport.abortsSent
            client.close()

            // When: the re-run reads the store with no context available; then S3 clears the abort, and a client binds
            advanceNanos(DAY_NANOS)
            val waiting = engine.coordinator.snapshot().cleanup.phase
            answered.complete(Unit)
            runCurrent()
            engine.coordinator.bind(engine.context)
            runCurrent()

            // Then: the run the bind started went from the read, older than the settle's delete, and sent no abort
            // again, and nothing warned
            sent shouldBe listOf("mpu-1")
            waiting shouldBe "Due"
            engine.transport.abortsSent shouldBe listOf("mpu-1")
            engine.store.writes shouldBe listOf("delete-all cancelled")
            engine.logger.messages.filter { it.first == LogLevel.Warn }.shouldBeEmpty()
            engine.coordinator.snapshot().cleanup.phase shouldBe "Done"
        }

    @Test
    fun `a result of this process no one took for 7 days is forgotten at a re-run`() = engineTest(
        cleanupInterval = DAY_NANOS
    ) { engine ->
        // Given: a persisted transfer of this process that completed, and one that failed still owing its abort, their
        // results not taken
        engine.transport.script(PUT, putSucceeds())
        val upload = engine.submit(engine.machine(persists = true), persisted = true)
        val owing = TransferId.random()
        val record = uploadRecord(owing, IN_PROGRESS)
        engine.submit(
            ScriptedMachine(owing) { event ->
                if (event != TransferEvent.Start) return@ScriptedMachine emptyList()
                listOf(
                    TransferAction.Persist(record, WriteReason.KEY_RESOLVED),
                    TransferAction.Persist(record.copy(status = FAILED, uploadId = "mpu-1"), WriteReason.TERMINAL),
                    TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled))
                )
            },
            owing,
            persisted = true
        )
        runCurrent()
        upload.handle.state shouldBe S3TransferState.COMPLETED

        // When: a day of process life, with the clock 6 days ahead, then another
        engine.clock.wallOffsetMs = days(6)
        advanceNanos(DAY_NANOS)
        val afterSevenDays = engine.coordinator.snapshot().transfers
        advanceNanos(DAY_NANOS)

        // Then: at exactly 7 days both were kept; a day later the completed one's record went in one write, and the
        // coordinator forgot it, though its handle still has the result; the one owing its abort is the multipart
        // PRs' to settle
        afterSevenDays shouldBe listOf(upload.id, owing)
        engine.store.writes.filter { it.startsWith("delete") } shouldBe listOf("delete-all ${upload.id.value}")
        engine.coordinator.snapshot().run {
            transfers shouldBe listOf(owing)
            untakenResults shouldBe listOf(owing)
        }
        upload.operation.result().shouldBeSuccess()
    }

    @Test
    fun `a result forgotten at a re-run frees its place under the list's limit`() = engineTest(
        cleanupInterval = DAY_NANOS,
        timeout = 60.seconds
    ) { engine ->
        // Given: 999 completed results an earlier process saved, kept for a list, and one of this process that
        // completed while the clock was set 8 days back, its result untaken: 1,000 kept in all
        val limit = TransferCoordinator.UNDELIVERED_LIMIT
        engine.store.seed(
            *(1 until limit).map { earlierRecord("kept-$it", status = COMPLETED).copy(createdAtMs = EPOCH_MS - it) }
                .toTypedArray()
        )
        engine.startCleanup()
        runCurrent()
        engine.clock.wallOffsetMs = -days(8)
        engine.transport.script(PUT, putSucceeds())
        val forgotten = engine.submit(engine.machine(persists = true), persisted = true)
        runCurrent()
        engine.clock.wallOffsetMs = 0
        val before = engine.coordinator.snapshot().run { undelivered.size + untakenResults.size }

        // When: a day later the re-run forgets that result, then a transfer completes whose operation the app let go
        // of
        advanceNanos(DAY_NANOS)
        val answered = CompletableDeferred<Unit>()
        engine.transport.script(PUT, waitsFor(answered, putSucceeds()))
        val next = engine.submit(engine.machine(persists = true), persisted = true)
        runCurrent()
        engine.release(next.id)
        runCurrent()
        answered.complete(Unit)
        runCurrent()

        // Then: the forgotten result left the limit's count, so the next one is kept for a list, not left in the store
        before shouldBe limit
        engine.coordinator.snapshot().untakenResults shouldBe listOf(next.id)
        engine.store.record(forgotten.id.value).shouldBeNull()
    }

    @Test
    fun `a result past 7 days between re-runs is still listed once, as the hand-out checks no age`() = engineTest(
        cleanupInterval = DAY_NANOS
    ) { engine ->
        // Given: a completed upload's result no handle got, 6 days old, which the first run kept
        engine.store.seed(earlierRecord("result", status = COMPLETED, ageMs = days(6)))
        engine.startCleanup()
        runCurrent()

        // When: with the clock set 2 days ahead, before the next re-run, the transfers are listed
        engine.clock.wallOffsetMs = days(2)
        val listed = engine.coordinator.listTransfers(engine.context).shouldBeSuccess().data
        runCurrent()

        // Then: it is handed out once, 8 days old by then, and its record deleted; the store was read only once
        listed.map { it.transferId } shouldBe listOf("result")
        engine.store.writes shouldBe listOf("delete result")
        engine.store.log.count { it == "load" } shouldBe 1
    }

    @Test
    fun `a re-run past 7 days forgets no unfinished transfer of this process, and a paused one still resumes`() =
        engineTest(cleanupInterval = DAY_NANOS) { engine ->
            // Given: an empty store, cleaned up; then two persisted transfers of this process that write their records:
            // one paused, and one that waits for nothing it asks
            engine.startCleanup()
            runCurrent()
            engine.transport.script(
                PUT,
                waitsFor(CompletableDeferred(), putSucceeds()),
                waitsFor(CompletableDeferred(), putSucceeds())
            )
            val paused = engine.submit(engine.machine(persists = true), persisted = true)
            val waiting = engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
            runCurrent()
            paused.operation.pause()
            runCurrent()

            // When: their records are 9 days old by the wall clock at the re-run a day later
            engine.clock.wallOffsetMs = days(8)
            advanceNanos(DAY_NANOS)

            // Then: the re-run read the store again, and forgot neither transfer nor deleted its record
            engine.store.log.count { it == "load" } shouldBe 2
            engine.coordinator.snapshot().transfers shouldBe listOf(paused.id, waiting.id)
            engine.store.record(paused.id.value).shouldNotBeNull().status shouldBe PAUSED
            engine.store.record(waiting.id.value).shouldNotBeNull().status shouldBe IN_PROGRESS
            engine.store.writes.filter { it.startsWith("delete") }.shouldBeEmpty()

            // When: the paused one is resumed
            paused.operation.resume()
            runCurrent()

            // Then: it runs again
            paused.handle.state shouldBe S3TransferState.IN_PROGRESS
        }

    @Test
    fun `a first record write keeps an armed re-run where it is`() = engineTest(
        cleanupInterval = DAY_NANOS
    ) { engine ->
        // Given: a result a day old, cleaned up, so the next run is due in 24 h
        engine.store.seed(earlierRecord("result", status = COMPLETED, ageMs = days(1)))
        engine.startCleanup()
        runCurrent()
        val armed = engine.coordinator.snapshot().cleanup.nextRunAt

        // When: half a day later, a persisted transfer writes its first record
        advanceNanos(DAY_NANOS / 2)
        engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
        runCurrent()
        val afterWrite = engine.coordinator.snapshot().cleanup.nextRunAt
        advanceNanos(DAY_NANOS / 2)

        // Then: the write left the deadline at 24 h, and the store was read again then
        armed shouldBe DAY_NANOS
        afterWrite shouldBe DAY_NANOS
        engine.store.log.count { it == "load" } shouldBe 2
    }

    @Test
    fun `the re-run comes when due though an earlier deadline took the wake first`() = engineTest(
        cleanupInterval = DAY_NANOS
    ) { engine ->
        // Given: a result a day old, and an upload with a 15 s stall timeout whose PutObject never answers, so the
        // wake sleeps for its watchdog, not for the re-run, until the stall fails it
        engine.store.seed(earlierRecord("result", status = COMPLETED, ageMs = days(1)))
        engine.transport.script(PUT, waitsFor(CompletableDeferred(), putSucceeds()))
        engine.startCleanup()
        val upload = engine.submit(engine.machine(stallTimeout = S3StallTimeout.Interval(15.seconds)))
        runCurrent()
        val armed = engine.coordinator.snapshot()

        // When: the day goes by
        advanceNanos(DAY_NANOS)

        // Then: the watchdog's ticks came first and failed the upload; the last of them armed the wake for the re-run
        // again, which read the store at 24 h
        armed.cleanup.nextRunAt shouldBe DAY_NANOS
        checkNotNull(armed.wakeDeadline) shouldBeLessThan DAY_NANOS
        upload.handle.state shouldBe S3TransferState.FAILED
        engine.store.log.count { it == "load" } shouldBe 2
        engine.coordinator.snapshot().cleanup.nextRunAt shouldBe 2 * DAY_NANOS
    }

    @Test
    fun `the re-runs stop while the store has no records, and start again with the next record`() = engineTest(
        cleanupInterval = DAY_NANOS
    ) { engine ->
        // Given: an empty store, cleaned up
        engine.startCleanup()
        runCurrent()
        val empty = engine.coordinator.snapshot().cleanup

        // When: a day later, a persisted transfer writes its first record
        advanceNanos(DAY_NANOS)
        engine.submit(engine.machine(persists = true, startsAttempt = false), persisted = true)
        runCurrent()

        // Then: no run was due while the store was empty; the next is due a day after the record
        empty.phase shouldBe "Done"
        empty.nextRunAt.shouldBeNull()
        engine.store.log.count { it == "load" } shouldBe 1
        engine.coordinator.snapshot().cleanup.nextRunAt shouldBe 2 * DAY_NANOS
    }

    @Test
    fun `a re-run whose read fails ends, and the next comes a day later`() = engineTest(
        cleanupInterval = DAY_NANOS
    ) { engine ->
        // Given: a result a day old, cleaned up once, and a store whose reads then fail
        engine.store.seed(earlierRecord("result", status = COMPLETED, ageMs = days(1)))
        engine.startCleanup()
        runCurrent()
        engine.store.failing = { it == "load" }

        // When: a day of process life
        advanceNanos(DAY_NANOS)

        // Then: the read failed, the run ended, and the next is a day on
        engine.store.log.count { it == "load" } shouldBe 2
        engine.coordinator.snapshot().cleanup.run {
            phase shouldBe "Done"
            nextRunAt shouldBe 2 * DAY_NANOS
        }
        engine.store.failing = { false }
    }

    @Test
    fun `a test engine without a re-run interval arms no cleanup deadline, on the wake or off it`() =
        engineTest { engine ->
            // Given: a store with a result, on an engine with no re-run interval
            engine.store.seed(earlierRecord("result", status = COMPLETED, ageMs = days(1)))

            // When
            engine.startCleanup()
            runCurrent()

            // Then: the run ended, and nothing is armed
            engine.coordinator.snapshot().run {
                cleanup.phase shouldBe "Done"
                cleanup.nextRunAt.shouldBeNull()
                wakeDeadline.shouldBeNull()
            }
        }

    private companion object {
        val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)
    }
}
