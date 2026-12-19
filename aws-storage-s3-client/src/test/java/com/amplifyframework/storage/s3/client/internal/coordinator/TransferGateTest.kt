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

import aws.smithy.kotlin.runtime.collections.emptyAttributes
import com.amplifyframework.foundation.credentials.AwsCredentialsProvider
import com.amplifyframework.foundation.logging.LogLevel
import com.amplifyframework.foundation.result.Result
import com.amplifyframework.storage.s3.client.AmplifyS3CredentialsException
import com.amplifyframework.storage.s3.client.S3Item
import com.amplifyframework.storage.s3.client.S3TransferProgress
import com.amplifyframework.storage.s3.client.S3TransferState.COMPLETED
import com.amplifyframework.storage.s3.client.S3TransferState.IN_PROGRESS
import com.amplifyframework.storage.s3.client.S3TransferState.WAITING
import com.amplifyframework.storage.s3.client.S3UploadResult
import com.amplifyframework.storage.s3.client.internal.TransferCommand
import com.amplifyframework.storage.s3.client.internal.TransferId
import com.amplifyframework.storage.s3.client.internal.client.RecordingCredentialsProvider
import com.amplifyframework.storage.s3.client.internal.machines.AttemptInterruption
import com.amplifyframework.storage.s3.client.internal.machines.AttemptOutcome
import com.amplifyframework.storage.s3.client.internal.machines.AttemptRequest
import com.amplifyframework.storage.s3.client.internal.machines.AttemptTag
import com.amplifyframework.storage.s3.client.internal.machines.MachineContext
import com.amplifyframework.storage.s3.client.internal.machines.TransferAction
import com.amplifyframework.storage.s3.client.internal.machines.TransferEvent
import com.amplifyframework.storage.s3.client.internal.machines.TransferMachine
import com.amplifyframework.storage.s3.client.internal.machines.TransferValue
import com.amplifyframework.storage.s3.client.internal.policy.GrantState
import com.amplifyframework.storage.s3.client.internal.policy.NetworkState
import com.amplifyframework.storage.s3.client.internal.policy.RunGate
import com.amplifyframework.storage.s3.client.internal.transport.AbortRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompleteOutcome
import com.amplifyframework.storage.s3.client.internal.transport.CompleteRequest
import com.amplifyframework.storage.s3.client.internal.transport.CompletedPart
import com.amplifyframework.storage.s3.client.internal.transport.HeadOutcome
import com.amplifyframework.storage.s3.client.internal.transport.HeadRequest
import com.amplifyframework.storage.s3.client.internal.transport.ObjectTarget
import com.amplifyframework.storage.s3.client.internal.transport.PartRequest
import com.amplifyframework.storage.s3.client.internal.transport.UploadBody
import com.amplifyframework.storage.s3.client.support.Answer
import com.amplifyframework.storage.s3.client.support.EngineHarness
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.ABORT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.COMPLETE
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.HEAD
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.PUT
import com.amplifyframework.storage.s3.client.support.FakeTransport.Operation.UPLOAD_PART
import com.amplifyframework.storage.s3.client.support.PartsMachine
import com.amplifyframework.storage.s3.client.support.ScriptedMachine
import com.amplifyframework.storage.s3.client.support.TestTransferMachine
import com.amplifyframework.storage.s3.client.support.droppedConnection
import com.amplifyframework.storage.s3.client.support.engineTest
import com.amplifyframework.storage.s3.client.support.fixedRandom
import com.amplifyframework.storage.s3.client.support.okHttpFailure
import com.amplifyframework.storage.s3.client.support.photos
import com.amplifyframework.storage.s3.client.support.putSucceeds
import com.amplifyframework.storage.s3.client.support.requestTimeout
import com.amplifyframework.storage.s3.client.support.returning
import com.amplifyframework.storage.s3.client.support.s3Failure
import com.amplifyframework.storage.s3.client.support.socketTimeout
import com.amplifyframework.storage.s3.client.support.throwing
import com.amplifyframework.storage.s3.client.support.unknownHost
import com.amplifyframework.storage.s3.client.support.waitsFor
import com.amplifyframework.testutils.assertions.shouldBeFailure
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.File
import java.net.SocketException
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** The run gate (§5.8): no request starts while it is closed (G1), and an attempt's epochs decide its count (G2). */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferGateTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val usable = NetworkState(available = true, validated = true, blocked = false, epoch = 0)
    private val hidden = RunGate(GrantState(visible = false, holdAttached = false, epoch = 0), usable)
    private val held = RunGate(GrantState(visible = false, holdAttached = true, epoch = 0), usable)
    private val head = AttemptRequest.Head(HeadRequest(ObjectTarget(photos, "a.txt", accelerate = false)))
    private val uploaded = TransferValue.Upload(S3UploadResult(S3Item("a.txt")))

    // A transfer that sends one HeadObject, a control request, and ends with it; a pause stops it and a cancel
    // cancels it.
    private fun EngineHarness.control(): Pair<ScriptedMachine, TransferId> {
        val id = TransferId.random()
        val tag = AttemptTag(id, 0, 1)
        val machine = ScriptedMachine(id) { event ->
            when (event) {
                TransferEvent.Start -> listOf(TransferAction.StartAttempt(tag, head))
                TransferEvent.Command(TransferCommand.PAUSE) -> listOf(TransferAction.StopAttempt(tag))
                TransferEvent.Command(TransferCommand.CANCEL) ->
                    listOf(
                        TransferAction.CancelAttempt(tag),
                        TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled))
                    )
                is TransferEvent.AttemptEnded -> listOf(TransferAction.Finish(Result.Success(uploaded)))
                else -> emptyList()
            }
        }
        submit(machine, id)
        return machine to id
    }

    // A transfer that aborts multipart upload [uploadId], the coordinator's own action (T4), and ends at once.
    private fun EngineHarness.aborting(uploadId: String = "upload-1"): TransferId {
        val id = TransferId.random()
        val abort = AbortRequest(ObjectTarget(photos, "b.txt", accelerate = false), uploadId)
        submit(
            ScriptedMachine(id) { event ->
                if (event == TransferEvent.Start) {
                    listOf(TransferAction.AbortUpload(abort), TransferAction.Finish(Result.Success(uploaded)))
                } else {
                    emptyList()
                }
            },
            id
        )
        return id
    }

    // How many times the coordinator logged an uncounted failure with no response, or a request timeout.
    private fun EngineHarness.uncountedLogs() =
        logger.messages.count { (level, message) -> level == LogLevel.Info && "got no response" in message }

    // Whether one HeadObject attempt's failure with no response was countable, the gate changing by [during] while it
    // ran.
    private fun TestScope.countable(engine: EngineHarness, during: () -> Unit = {}): Boolean {
        val failing = CompletableDeferred<Unit>()
        engine.transport.script(HEAD, waitsFor(failing, throwing(socketTimeout())))
        val (machine, _) = engine.control()
        runCurrent()
        during()
        runCurrent()
        failing.complete(Unit)
        runCurrent()
        return machine.events.filterIsInstance<TransferEvent.AttemptEnded>().single().countable
    }

    @Test
    fun `no request starts while the gate is closed, and each starts once it opens`() = engineTest(
        gate = { hidden }
    ) { engine ->
        // Given: a closed gate, a hidden process with no hold run; an upload, a transfer's HeadObject and an abort
        engine.transport.script(PUT, putSucceeds())
        engine.transport.script(HEAD, returning(HeadOutcome(100, "\"etag\"", null, null)))
        engine.transport.script(ABORT, returning(Unit))
        val upload = engine.submit(engine.machine())
        val (_, controlId) = engine.control()
        engine.aborting()
        advanceUntilIdle()

        // Then: nothing was sent (G1): the upload waits for a slot, the HeadObject and the abort for the gate
        engine.transport.calls.shouldBeEmpty()
        upload.handle.state shouldBe WAITING
        engine.coordinator.snapshot().run {
            slotWants[upload.id] shouldBe listOf(upload.tag())
            parked[controlId] shouldBe listOf(AttemptTag(controlId, 0, 1))
            parkedAborts shouldBe 1
            slotsInUse shouldBe 0
        }

        // When: the process becomes visible
        engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
        advanceUntilIdle()

        // Then: each started, what waited for the gate first, then the data request with its slot
        engine.transport.calls.map { it.operation } shouldContainExactly listOf(HEAD, ABORT, PUT)
        upload.handle.state shouldBe COMPLETED
    }

    @Test
    fun `a control request or an abort that waits alone for the gate starts once it opens`() = engineTest(
        gate = { hidden }
    ) { engine ->
        // Given: a closed gate, and only a transfer's HeadObject waiting for it
        engine.transport.script(HEAD, returning(HeadOutcome(100, "\"etag\"", null, null)))
        engine.transport.script(ABORT, returning(Unit))
        val (_, controlId) = engine.control()
        advanceUntilIdle()
        engine.coordinator.snapshot().parked[controlId] shouldBe listOf(AttemptTag(controlId, 0, 1))

        // When: the process becomes visible
        engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
        advanceUntilIdle()

        // Then: the HeadObject was sent
        engine.transport.calls.map { it.operation } shouldBe listOf(HEAD)

        // When: the gate closes again, and only an abort waits for it, and then it opens
        engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
        engine.aborting()
        advanceUntilIdle()
        engine.coordinator.snapshot().run {
            parkedAborts shouldBe 1
            abortsInFlight shouldBe setOf("upload-1")
        }
        engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 1))
        advanceUntilIdle()

        // Then: the abort was sent, and once it ended its upload ID was free for another abort (T4)
        engine.transport.calls.map { it.operation } shouldBe listOf(HEAD, ABORT)
        engine.coordinator.snapshot().run {
            parkedAborts shouldBe 0
            abortsInFlight.shouldBeEmpty()
        }
    }

    @Test
    fun `an abort's failures with no response count only as an attempt's would, so a held run's abort goes on`() =
        engineTest(gate = { held }, random = fixedRandom(0.5)) { engine ->
            // Given: a gate open for a hold run while the process is hidden, so no attempt is countable (G2), and an
            // abort that gets no response five times, then is taken
            engine.transport.script(ABORT, *Array(5) { throwing(socketTimeout()) }, returning(Unit))

            // When
            engine.aborting()
            advanceUntilIdle()

            // Then: none of the failures spent the abort's budget, so it went six times, past the transient tier's
            // four, and cleared; nothing warned
            engine.transport.calls.count { it.operation == ABORT } shouldBe 6
            engine.coordinator.snapshot().abortsInFlight.shouldBeEmpty()
            engine.logger.messages.none { (level, _) -> level == LogLevel.Warn } shouldBe true
        }

    @Test
    fun `an abort that waited for the gate counts its failures by the gate it was sent under`() = engineTest(
        gate = { hidden },
        random = fixedRandom(0.5)
    ) { engine ->
        // Given: a closed gate, and an abort that waits for it, and gets no response each time it is sent
        engine.transport.script(ABORT, *Array(4) { throwing(socketTimeout()) })
        engine.aborting()
        advanceUntilIdle()

        // When: the process becomes visible, so the abort is sent, and fails each time
        engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
        advanceUntilIdle()

        // Then: each attempt ran wholly visible on a usable network, so each counted (G2): 1 + 3, then one warning
        engine.transport.calls.count { it.operation == ABORT } shouldBe 4
        engine.coordinator.snapshot().abortsInFlight.shouldBeEmpty()
        engine.logger.messages.count { (level, _) -> level == LogLevel.Warn } shouldBe 1
    }

    @Test
    fun `a transfer whose control request waits for the gate shows WAITING, and its machine's state once it is sent`() =
        engineTest { engine ->
            // Given: a transfer shaped like a multipart upload's end, whose one part runs, so it shows IN_PROGRESS
            val part = CompletableDeferred<Unit>()
            val complete = CompletableDeferred<Unit>()
            engine.transport.script(UPLOAD_PART, waitsFor(part, returning("\"etag-1\"")))
            engine.transport.script(COMPLETE, waitsFor(complete, returning(CompleteOutcome("\"etag\"", null))))
            val id = TransferId.random()
            val upload = engine.submit(CompletingMachine(id), id)
            runCurrent()
            upload.handle.state shouldBe IN_PROGRESS

            // When: the process is hidden with no hold run, which closes the gate, and then the part returns, so the
            // machine starts CompleteMultipartUpload and still shows IN_PROGRESS
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            runCurrent()
            part.complete(Unit)
            runCurrent()

            // Then: the Complete waits for the gate, and the transfer shows WAITING, at its bytes (§5.8 rule 1)
            engine.coordinator.snapshot().parked[id] shouldBe listOf(AttemptTag(id, 0, 1))
            upload.handle.snapshot shouldBe S3TransferProgress(PartsMachine.PART_SIZE, PartsMachine.PART_SIZE, WAITING)

            // When: the process is visible again
            engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 1))
            runCurrent()

            // Then: the Complete was sent, the transfer shows its machine's IN_PROGRESS again, and it completes
            engine.transport.calls.map { it.operation } shouldBe listOf(UPLOAD_PART, COMPLETE)
            upload.handle.state shouldBe IN_PROGRESS
            complete.complete(Unit)
            runCurrent()
            upload.handle.state shouldBe COMPLETED
        }

    @Test
    fun `a waiting control request that its transfer cancels, or leaves behind when it finishes, is never sent`() =
        engineTest(gate = { hidden }) { engine ->
            // Given: two transfers' HeadObjects waiting for the gate: one whose machine cancels its request at a pause
            // and runs on, and a persisted one whose machine finishes at a cancel, leaving its request to the
            // coordinator
            val runningId = TransferId.random()
            val runningTag = AttemptTag(runningId, 0, 1)
            val running = ScriptedMachine(runningId) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(TransferAction.StartAttempt(runningTag, head))
                    TransferEvent.Command(TransferCommand.PAUSE) -> listOf(TransferAction.CancelAttempt(runningTag))
                    else -> emptyList()
                }
            }
            engine.submit(running, runningId)
            val finishedId = TransferId.random()
            val finished = ScriptedMachine(finishedId) { event ->
                when (event) {
                    TransferEvent.Start -> listOf(TransferAction.StartAttempt(AttemptTag(finishedId, 0, 1), head))
                    TransferEvent.Command(TransferCommand.CANCEL) ->
                        listOf(TransferAction.Finish(Result.Failure(TestTransferMachine.cancelled)))
                    else -> emptyList()
                }
            }
            engine.submit(finished, finishedId, persisted = true)
            advanceUntilIdle()

            // When: the first is paused and the second cancelled, and then the gate opens
            engine.coordinator.control.send(runningId, TransferCommand.PAUSE)
            engine.coordinator.control.send(finishedId, TransferCommand.CANCEL)
            advanceUntilIdle()
            engine.coordinator.snapshot().parked.values.flatten().shouldBeEmpty()
            engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
            advanceUntilIdle()

            // Then: neither was sent, and the transfer still running heard of no attempt (T5)
            engine.transport.calls.shouldBeEmpty()
            running.events.filterIsInstance<TransferEvent.AttemptEnded>().shouldBeEmpty()
            engine.coordinator.snapshot().effects shouldBe 0
        }

    @Test
    fun `each closed condition holds a request back, and an unvalidated network still lets it start`() =
        engineTest { engine ->
            // Given: an open gate, and uploads whose requests wait
            engine.transport.script(PUT, *Array(4) { waitsFor(CompletableDeferred(), putSucceeds()) })
            fun sendsWith(change: () -> Unit, restore: () -> Unit) {
                val before = engine.transport.calls.size
                change()
                val upload = engine.submit(engine.machine())
                runCurrent()
                // Held back while closed, and sent once it opened again
                engine.transport.calls.size shouldBe before
                upload.handle.state shouldBe WAITING
                restore()
                runCurrent()
                engine.transport.calls.size shouldBe before + 1
                upload.handle.state shouldBe IN_PROGRESS
            }

            // When / Then: a blocked network, no network, and no grant each hold a request back until they end
            sendsWith(
                { engine.coordinator.network(usable.copy(blocked = true, epoch = 1)) },
                { engine.coordinator.network(usable.copy(epoch = 1)) }
            )
            sendsWith(
                { engine.coordinator.network(usable.copy(available = false, validated = false, epoch = 2)) },
                { engine.coordinator.network(usable.copy(epoch = 2)) }
            )
            sendsWith(
                { engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1)) },
                { engine.coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1)) }
            )

            // And: a network that isn't validated still lets a request start: rule 1 needs INTERNET, not VALIDATED
            engine.coordinator.network(usable.copy(validated = false, epoch = 3))
            engine.submit(engine.machine())
            runCurrent()
            engine.transport.calls.size shouldBe 4
        }

    @Test
    fun `a gate that closes leaves attempts in flight running`() = engineTest { engine ->
        // Given: a running upload
        val gate = CompletableDeferred<Unit>()
        engine.transport.script(PUT, waitsFor(gate, putSucceeds()))
        val upload = engine.submit(engine.machine())
        runCurrent()

        // When: the process is hidden and loses its network
        engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
        engine.coordinator.network(usable.copy(available = false, validated = false, epoch = 1))
        runCurrent()

        // Then: its request wasn't cancelled (rule 2), and it completes
        engine.transport.calls.single().cancelled shouldBe false
        gate.complete(Unit)
        advanceUntilIdle()
        upload.handle.state shouldBe COMPLETED
    }

    @Test
    fun `a control request stopped while it waits for the gate ends interrupted unsent, and a cancelled one is gone`() =
        engineTest(gate = { hidden }) { engine ->
            // Given: two transfers' HeadObjects waiting for the gate
            val (stopped, stoppedId) = engine.control()
            val (cancelled, cancelledId) = engine.control()
            runCurrent()

            // When: the first is paused, which stops its request, and the second cancelled; then the gate opens
            engine.coordinator.control.send(stoppedId, TransferCommand.PAUSE)
            engine.coordinator.control.send(cancelledId, TransferCommand.CANCEL)
            advanceUntilIdle()
            engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 0))
            advanceUntilIdle()

            // Then: neither was sent; the stopped one's result came, interrupted and uncounted, as a stopped attempt's
            // does (T6); the cancelled one reports nothing (T5)
            engine.transport.calls.shouldBeEmpty()
            stopped.events.filterIsInstance<TransferEvent.AttemptEnded>() shouldBe
                listOf(TransferEvent.AttemptEnded(AttemptTag(stoppedId, 0, 1), AttemptOutcome.Interrupted, false))
            cancelled.events.filterIsInstance<TransferEvent.AttemptEnded>().shouldBeEmpty()
            engine.coordinator.snapshot().effects shouldBe 0
        }

    @Test
    fun `a failure with no response counts only if its attempt ran wholly visible on a usable network`() =
        engineTest { engine ->
            // Given: an open gate, a visible process on a usable network, and attempts that fail with a read timeout
            var grantEpoch = 0L
            var networkEpoch = 0L
            fun grant(visible: Boolean, holdAttached: Boolean = false) =
                engine.coordinator.grant(GrantState(visible, holdAttached, grantEpoch))
            fun network(available: Boolean, validated: Boolean = available) =
                engine.coordinator.network(NetworkState(available, validated, blocked = false, epoch = networkEpoch))

            // When / Then: a visible, usable, unchanged one counts (G2)
            countable(engine) shouldBe true

            // A visibility loss during the attempt, though it was regained, makes it uncounted
            countable(engine) {
                grantEpoch += 1
                grant(visible = false)
                grant(visible = true)
            } shouldBe false

            // So does a network lost and regained during it
            countable(engine) {
                networkEpoch += 1
                network(available = false)
                network(available = true)
            } shouldBe false

            // And one started with only a hold run attached, as in the background (D43)
            grantEpoch += 1
            grant(visible = false, holdAttached = true)
            runCurrent()
            countable(engine) shouldBe false

            // Even when the app became visible during it: a gain grows no epoch, but the attempt didn't run wholly
            // visible
            countable(engine) { grant(visible = true, holdAttached = true) } shouldBe false

            // And one started on a network that isn't validated
            grant(visible = true)
            networkEpoch += 1
            network(available = true, validated = false)
            runCurrent()
            countable(engine) shouldBe false

            // Even when the network was validated during it
            countable(engine) { network(available = true) } shouldBe false

            // Back on a usable network, visible, an attempt counts again
            network(available = true)
            runCurrent()
            countable(engine) shouldBe true
        }

    @Test
    fun `airplane mode racing the constraint stop never fails a background transfer`() = engineTest(
        gate = { held },
        random = fixedRandom(0.5)
    ) { engine ->
        // Given: two background uploads under a hold run, the process not visible (V2-D17), whose requests have each
        // failed three times with no response, as many as a counted budget lets a request retry, and whose fourth
        // attempts run once the three uncounted backoffs, 0.375, 0.75 and 1.5 s at a jitter of one half, have passed
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        engine.transport.script(
            PUT,
            *Array(6) { throwing(socketTimeout()) },
            waitsFor(first, throwing(socketTimeout())),
            waitsFor(second, throwing(socketTimeout())),
            putSucceeds(),
            putSucceeds()
        )
        val failsFirst = engine.submit(engine.machine(retries = true))
        val failsAfter = engine.submit(engine.machine(retries = true))
        runCurrent()
        advanceTimeBy(2_625)
        runCurrent()
        engine.transport.calls.size shouldBe 8

        // When: one fourth attempt fails before airplane mode and the hold's stop reach the coordinator, the other
        // after
        first.complete(Unit)
        runCurrent()
        engine.coordinator.network(usable.copy(available = false, validated = false, epoch = 1))
        engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
        runCurrent()
        second.complete(Unit)
        runCurrent()

        // Then: whichever came first, neither failure counted, where a counted fourth would fail its upload: both wait
        // for the gate, for an hour if need be, and each transfer logged its uncounted failures once
        advanceTimeBy(3_600_000)
        runCurrent()
        listOf(failsFirst, failsAfter).forEach { it.handle.state shouldBe WAITING }
        engine.transport.calls.size shouldBe 8
        engine.uncountedLogs() shouldBe 2

        // When: the next hold run attaches, on a network again
        engine.coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))
        engine.coordinator.network(usable.copy(epoch = 1))
        advanceUntilIdle()

        // Then: both retried and completed
        listOf(failsFirst, failsAfter).forEach { it.handle.state shouldBe COMPLETED }
    }

    @Test
    fun `S3's request timeout at the thaw of an upload that started visible counts nothing, and the upload resumes`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: a visible upload whose request S3 has failed three times with a 500, counted, as many as a budget
            // lets a request retry, after 0.25, 0.5 and 1 s at a jitter of one half; its fourth attempt is in flight
            val thawed = CompletableDeferred<Unit>()
            engine.transport.script(
                PUT,
                *Array(3) { throwing(s3Failure(500)) },
                waitsFor(thawed, throwing(requestTimeout())),
                putSucceeds()
            )
            val upload = engine.submit(engine.machine(retries = true))
            runCurrent()
            advanceTimeBy(2_000)
            runCurrent()
            engine.transport.calls.size shouldBe 4

            // When: the app goes HOME with no hold run, which closes the gate but, on Android 14, blocks no network;
            // the process freezes a minute mid-attempt; and at the thaw S3's 400 RequestTimeout, sent once the
            // upload's bytes stopped coming, ends the attempt (spike S8; S6's rare-bucket window end)
            engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
            advanceTimeBy(60_000)
            runCurrent()
            thawed.complete(Unit)
            runCurrent()

            // Then: it counted nothing, where a counted fourth failure would fail the upload, and was logged once: the
            // upload waits, for an hour if need be, sending nothing behind the closed gate
            upload.handle.state shouldBe WAITING
            engine.uncountedLogs() shouldBe 1
            advanceTimeBy(3_600_000)
            runCurrent()
            upload.handle.state shouldBe WAITING
            engine.transport.calls.size shouldBe 4

            // When: the app is visible again
            engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 1))
            advanceUntilIdle()

            // Then: the upload resumed, and completed
            engine.transport.calls.size shouldBe 5
            upload.handle.state shouldBe COMPLETED
        }

    @Test
    fun `a failure is uncounted in each order the devices showed it beside the block`() = engineTest { engine ->
        // Given: a hidden process under a hold run, on a usable network
        engine.coordinator.grant(GrantState(visible = false, holdAttached = true, epoch = 1))
        runCurrent()

        // When / Then: the platform aborts a HeadObject's socket up to 9 ms before onBlockedStatusChanged(true), as
        // S6 saw under Doze and battery saver, and its attempt ends before the block reaches the gate: uncounted
        val abortedFirst = CompletableDeferred<Unit>()
        val aborted = okHttpFailure(SocketException("Software caused connection abort"))
        engine.transport.script(HEAD, waitsFor(abortedFirst, throwing(aborted)))
        val (first, _) = engine.control()
        runCurrent()
        abortedFirst.complete(Unit)
        runCurrent()
        engine.coordinator.network(usable.copy(blocked = true, epoch = 1))
        runCurrent()
        first.events.filterIsInstance<TransferEvent.AttemptEnded>().single().countable shouldBe false

        // Given: the process visible again, its hold run detached, on a usable network
        engine.coordinator.network(usable.copy(epoch = 1))
        engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 2))
        runCurrent()

        // When: a HeadObject starts visible, and at HOME the block comes 52 ms before the activity stop, as in S6's
        // HOME runs under battery saver and Data Saver, and the failure 5 s later
        engine.transport.script(HEAD, waitsFor(CompletableDeferred(), throwing(aborted)))
        val (second, _) = engine.control()
        runCurrent()
        engine.coordinator.network(usable.copy(blocked = true, epoch = 2))
        advanceTimeBy(52)
        engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 3))
        advanceTimeBy(5_000)
        runCurrent()

        // Then: uncounted too; the block had lasted 2 s by then, so the attempt ended cut short, before its failure
        val ended = second.events.filterIsInstance<TransferEvent.AttemptEnded>().single()
        ended.countable shouldBe false
        (ended.outcome as AttemptOutcome.Failed).error.shouldBeInstanceOf<AttemptInterruption>()
        engine.transport.calls.last().cancelled shouldBe true
    }

    @Test
    fun `a transfer outlasts a network drop`() = engineTest(gate = { held }, random = fixedRandom(0.5)) { engine ->
        // Given: a background upload under a hold run, so none of its attempts is countable, with a jitter of one half;
        // its first attempt loses its connection, the next eight find no network, and the tenth succeeds
        engine.transport.script(
            PUT,
            throwing(droppedConnection()),
            *Array(8) { throwing(unknownHost()) },
            putSucceeds()
        )
        val upload = engine.submit(engine.machine(retries = true))
        runCurrent()

        // When / Then: each attempt is retried after 0.375, 0.75, 1.5, 3, 6, 12, 15, 15 and 15 s, three quarters of
        // bounds that double from 0.5 s to the 20 s cap, as Swift's connectivity tier waits, each uncounted
        listOf(0.375, 0.75, 1.5, 3.0, 6.0, 12.0, 15.0, 15.0, 15.0).forEachIndexed { index, backoff ->
            withClue("after attempt ${index + 1}") {
                engine.coordinator.snapshot().wakeDeadline shouldBe engine.clock.now() + (backoff * 1e9).toLong()
                advanceTimeBy((backoff * 1_000).toLong())
                runCurrent()
                engine.transport.calls.size shouldBe index + 2
            }
        }

        // And: the tenth attempt completed the upload, as in Swift, and the transfer's uncounted failures were logged
        // once (D43)
        upload.handle.state shouldBe COMPLETED
        engine.uncountedLogs() shouldBe 1
    }

    @Test
    fun `a state older than the gate's changes nothing`() = engineTest { engine ->
        // Given: a gate whose grant and network have epoch 2
        engine.coordinator.grant(GrantState(visible = true, holdAttached = false, epoch = 2))
        engine.coordinator.network(usable.copy(epoch = 2))
        runCurrent()
        val before = engine.coordinator.snapshot().gate

        // When: states of an older epoch come late, as a reordered callback's would
        engine.coordinator.grant(GrantState(visible = false, holdAttached = false, epoch = 1))
        engine.coordinator.network(usable.copy(available = false, validated = false, epoch = 1))
        runCurrent()

        // Then: the gate is as it was, so no attempt's epochs go back
        engine.coordinator.snapshot().gate shouldBe before
        before.isOpen shouldBe true
    }

    @Test
    fun `a credentials provider that can't reach its service fails credentials once its budget is spent`() =
        engineTest(random = fixedRandom(0.5)) { engine ->
            // Given: the client's credentials provider failing because it can't reach its service, which each request
            // calls, inside the attempt's effect, as the SDK does
            val unreachable = IllegalStateException("Cognito is unreachable.", UnknownHostException("cognito-identity"))
            val provider = RecordingCredentialsProvider(AwsCredentialsProvider { throw unreachable })
            val resolving: Answer = {
                provider.resolve(emptyAttributes())
                error("The provider was expected to fail.")
            }
            engine.transport.script(PUT, *Array(4) { resolving })

            // When: a visible upload retries by the policy
            val upload = engine.submit(engine.machine(retries = true))
            advanceUntilIdle()

            // Then: each attempt's failure carried the provider's; three were retried like requests with no response,
            // and the fourth failed the upload as credentials, the provider's throwable its cause (§5.7 step 2, D6)
            engine.transport.calls.size shouldBe 4
            val error = upload.operation.result().shouldBeFailure().error
            error.shouldBeInstanceOf<AmplifyS3CredentialsException>()
            error.cause shouldBeSameInstanceAs unreachable
        }

    @Test
    fun `in the background, a credentials provider that can't reach its service spends no budget`() = engineTest(
        gate = { held },
        random = fixedRandom(0.5)
    ) { engine ->
        // Given: the same provider, for an upload under a hold run; its sixth attempt finds the provider reachable
        val unreachable = IllegalStateException("Cognito is unreachable.", UnknownHostException("cognito-identity"))
        val provider = RecordingCredentialsProvider(AwsCredentialsProvider { throw unreachable })
        val resolving: Answer = {
            provider.resolve(emptyAttributes())
            error("The provider was expected to fail.")
        }
        engine.transport.script(PUT, *Array(5) { resolving }, putSucceeds())

        // When
        val upload = engine.submit(engine.machine(retries = true))
        advanceUntilIdle()

        // Then: five failures, more than a counted budget allows, and the upload completed; the first was logged, once
        engine.transport.calls.size shouldBe 6
        upload.handle.state shouldBe COMPLETED
        engine.uncountedLogs() shouldBe 1
    }

    @Test
    fun `only a failure with no response, or a request timeout, is logged as uncounted, and once per transfer`() =
        engineTest(gate = { held }, random = fixedRandom(0.5)) { engine ->
            // Given: an upload under a hold run, whose first attempt S3 throttles, and whose next two get no response
            engine.transport.script(
                PUT,
                throwing(s3Failure(503, "SlowDown")),
                throwing(socketTimeout()),
                throwing(socketTimeout()),
                putSucceeds()
            )

            // When: the throttled attempt fails
            val upload = engine.submit(engine.machine(retries = true))
            runCurrent()

            // Then: throttling is S3's answer, so it isn't logged, though its attempt wasn't countable
            engine.transport.calls.size shouldBe 1
            engine.uncountedLogs() shouldBe 0

            // When: the two with no response fail, and the next attempt completes
            advanceUntilIdle()

            // Then: the first of them was logged, once
            upload.handle.state shouldBe COMPLETED
            engine.transport.calls.size shouldBe 4
            engine.uncountedLogs() shouldBe 1
        }

    // A transfer shaped like a multipart upload's end: one part, sent with its slot, then CompleteMultipartUpload, a
    // control request. It shows IN_PROGRESS from the part's start to its end, as Swift's completing phase does, and
    // checks that it runs on its coordinator's pump.
    private class CompletingMachine(id: TransferId) : TransferMachine {
        private val part = AttemptTag(id, 1, 1)
        private val complete = AttemptTag(id, 0, 1)
        private val target = ObjectTarget(photos, "a.mov", accelerate = false)
        private var state = WAITING
        private var bytes = 0L

        override val progress: S3TransferProgress
            get() {
                PumpDispatcher.checkCurrent()
                return S3TransferProgress(bytes, PartsMachine.PART_SIZE, state)
            }

        override val deadline: Long?
            get() {
                PumpDispatcher.checkCurrent()
                return null
            }

        override fun transition(event: TransferEvent, context: MachineContext): List<TransferAction> {
            PumpDispatcher.checkCurrent()
            return when (event) {
                TransferEvent.Start -> listOf(TransferAction.WantSlot(part))
                TransferEvent.SlotGranted(part) -> {
                    state = IN_PROGRESS
                    val size = PartsMachine.PART_SIZE
                    val request = PartRequest(target, "upload-1", 1, size)
                    val body = UploadBody.FileRegion(File("/dev/null"), 0, size - 1)
                    listOf(TransferAction.StartAttempt(part, AttemptRequest.UploadPart(request, body)))
                }
                is TransferEvent.AttemptEnded -> when (val outcome = event.outcome) {
                    is AttemptOutcome.UploadPart -> {
                        bytes = PartsMachine.PART_SIZE
                        val parts = listOf(CompletedPart(1, outcome.eTag))
                        listOf(
                            TransferAction.StartAttempt(
                                complete,
                                AttemptRequest.Complete(CompleteRequest(target, "upload-1", parts))
                            )
                        )
                    }
                    is AttemptOutcome.Completed -> {
                        state = COMPLETED
                        val result = S3UploadResult(S3Item("a.mov"))
                        listOf(TransferAction.Finish(Result.Success(TransferValue.Upload(result))))
                    }
                    else -> emptyList()
                }
                else -> emptyList()
            }
        }

        // Slot and gate tests ask no what-if question, so its copy is itself, as ScriptedMachine's is.
        override fun deepCopy(): TransferMachine = this
    }
}
